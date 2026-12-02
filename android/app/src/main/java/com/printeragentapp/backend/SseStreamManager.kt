package com.printeragentapp.backend

import android.os.SystemClock
import com.printeragentapp.agent.AgentEngine
import com.printeragentapp.model.SseEvent
import okhttp3.Call
import okhttp3.OkHttpClient
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

internal class SseStreamManager(
    private val engine: AgentEngine,
    apiClient: BackendApiClient
) {

    companion object {
        const val HEARTBEAT_INTERVAL_MS = 15_000L
        const val HEARTBEAT_WATCHDOG_MS = 30_000L
        const val MAX_CONNECTION_AGE_MS = 200_000L
        const val HANDOVER_LEAD_MS = 5_000L
        const val CONNECT_TIMEOUT_MS = 10_000L
        const val HEALTH_CHECK_INTERVAL_MS = 5_000L

        private const val MAX_BACKOFF_MS = 30_000L
    }

    private data class TransitionSideEffects(
        val callsToCancel: List<Call> = emptyList(),
        val toOpen: SseConnection? = null,
        val logMsg: String? = null,
        val waitMsg: String? = null,
        val syncConnectedState: Boolean = false,
        val triggerUnpair: Boolean = false
    )

    private val sseHttpClient: OkHttpClient = apiClient.createSseHttpClient()
    private val eventDispatcher = SseEventDispatcher(engine)
    private val deduplicator = CrossConnDeduplicator()

    private val lock = Any()
    private val publishLock = Any()

    private val scheduler: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "ZebraSseScheduler").apply { isDaemon = true }
    }

    private var running = false
    private var nextConnId = 0L
    private val connections = LinkedHashSet<SseConnection>()
    private var activeConn: SseConnection? = null
    private var handoverConn: SseConnection? = null
    private var reconnectTimer: ScheduledFuture<*>? = null
    private var healthCheckTimer: ScheduledFuture<*>? = null

    private var lastEventId = ""
    private var reconnectAttempt = 0
    private var everConnected = false
    private var lastKnownAgentId = 0
    private var waitingStateLogged = ""
    private var localSeq = 0
    private var lastPublishedConnected: Boolean? = null

    private fun nowMs(): Long = SystemClock.elapsedRealtime()

    private fun handoverAgeMs(): Long {
        if (MAX_CONNECTION_AGE_MS <= 0L) return 0L
        val lead = HANDOVER_LEAD_MS.coerceIn(0L, MAX_CONNECTION_AGE_MS / 2L)
        return (MAX_CONNECTION_AGE_MS - lead).coerceAtLeast(1L)
    }

    fun start() {
        val effects = synchronized(lock) {
            if (running) return
            running = true
            reconnectAttempt = 0
            waitingStateLogged = ""
            ensureHealthCheckTimerLocked()
            val (conn, waitMsg) = prepareConnectionIfReadyLocked(isHandover = false)
            TransitionSideEffects(toOpen = conn, waitMsg = waitMsg)
        }
        applySideEffects(effects)
    }

    fun stop() {
        val effects = synchronized(lock) {
            running = false
            reconnectAttempt = 0
            waitingStateLogged = ""
            cancelGlobalTimersLocked()
            val calls = terminateAllConnectionsLocked()
            deduplicator.clear()
            TransitionSideEffects(callsToCancel = calls, syncConnectedState = true)
        }
        applySideEffects(effects)
    }

    fun wake() {
        val effects = synchronized(lock) {
            reconnectTimer?.cancel(false)
            reconnectTimer = null
            val calls = terminateAllConnectionsLocked()
            deduplicator.clear()
            reconnectAttempt = 0
            waitingStateLogged = ""

            var toOpen: SseConnection? = null
            var waitMsg: String? = null
            if (running && engine.isRunning()) {
                ensureHealthCheckTimerLocked()
                val pair = prepareConnectionIfReadyLocked(isHandover = false)
                toOpen = pair.first
                waitMsg = pair.second
            }
            TransitionSideEffects(
                callsToCancel = calls,
                toOpen = toOpen,
                waitMsg = waitMsg,
                syncConnectedState = true
            )
        }
        applySideEffects(effects)
    }

    private fun applySideEffects(effects: TransitionSideEffects) {
        effects.callsToCancel.forEach { it.cancel() }
        effects.logMsg?.let { engine.logf(it) }
        if (effects.triggerUnpair) {
            engine.unpair()
        }
        if (effects.syncConnectedState) {
            syncBackendConnectedState()
        }
        effects.waitMsg?.let { engine.logf(it) }
        effects.toOpen?.let { spawnReaderThread(it) }
    }

    private fun ensureHealthCheckTimerLocked() {
        if (healthCheckTimer != null || !running) return
        healthCheckTimer = scheduler.scheduleWithFixedDelay(
            { enforceDeadlines() },
            HEALTH_CHECK_INTERVAL_MS,
            HEALTH_CHECK_INTERVAL_MS,
            TimeUnit.MILLISECONDS
        )
    }

    private fun cancelGlobalTimersLocked() {
        reconnectTimer?.cancel(false); reconnectTimer = null
        healthCheckTimer?.cancel(false); healthCheckTimer = null
    }

    private fun terminateConnectionLocked(conn: SseConnection?): Call? {
        if (conn == null || conn.closed) return null
        val call = conn.closeAndDetachCall()
        connections.remove(conn)
        if (activeConn === conn) activeConn = null
        if (handoverConn === conn) handoverConn = null
        return call
    }

    private fun terminateAllConnectionsLocked(): List<Call> {
        val calls = ArrayList<Call>(connections.size)
        for (conn in connections.toList()) {
            terminateConnectionLocked(conn)?.let { calls.add(it) }
        }
        activeConn = null
        handoverConn = null
        return calls
    }

    private fun prepareConnectionIfReadyLocked(isHandover: Boolean): Pair<SseConnection?, String?> {
        if (!running || !engine.isRunning()) return Pair(null, null)

        val cfgSnap = engine.getConfigSnapshot()
        if (cfgSnap.apiUrl.isEmpty()) {
            val msg = if (waitingStateLogged != "no_api_url") {
                waitingStateLogged = "no_api_url"
                "ApiUrl not set. Waiting for ApiUrl configuration..."
            } else null
            return Pair(null, msg)
        }
        if (!engine.isPaired() || cfgSnap.token.isEmpty()) {
            val msg = if (waitingStateLogged != "unpaired") {
                waitingStateLogged = "unpaired"
                "ZebraAgent waiting for pairing PIN..."
            } else null
            return Pair(null, msg)
        }

        waitingStateLogged = ""
        val conn = SseConnection(
            id = ++nextConnId,
            cfgSnap = cfgSnap,
            initialLastEventId = lastEventId,
            openedAtMs = nowMs(),
            isHandover = isHandover
        )
        connections.add(conn)
        if (isHandover) handoverConn = conn else activeConn = conn

        conn.armInitialTimers(
            scheduler = scheduler,
            connectTimeoutMs = CONNECT_TIMEOUT_MS,
            maxAgeMs = MAX_CONNECTION_AGE_MS,
            onConnectTimeout = ::onConnectTimeout,
            onMaxAgeReached = ::onMaxAgeReached
        )
        ensureHealthCheckTimerLocked()
        return Pair(conn, null)
    }

    private fun spawnReaderThread(conn: SseConnection) {
        Thread({ runConnectionReader(conn) }, "ZebraSseStream-${conn.id}").apply {
            isDaemon = true
            priority = Thread.MAX_PRIORITY
            start()
        }
    }

    private fun promoteConnectionLocked(conn: SseConnection, now: Long): Pair<Boolean, List<Call>> {
        val currentActive = activeConn
        val hadLiveActive = currentActive != null &&
            currentActive !== conn &&
            !currentActive.closed &&
            currentActive.established

        conn.established = true
        conn.isHandover = false
        if (conn.establishedAtMs == 0L) conn.establishedAtMs = now
        if (handoverConn === conn) handoverConn = null
        activeConn = conn

        val callsToCancel = ArrayList<Call>()
        for (other in connections.toList()) {
            if (other !== conn) {
                terminateConnectionLocked(other)?.let { callsToCancel.add(it) }
            }
        }

        reconnectTimer?.cancel(false)
        reconnectTimer = null
        reconnectAttempt = 0
        everConnected = true
        return Pair(hadLiveActive, callsToCancel)
    }

    private fun enforceDeadlines() {
        val now = nowMs()
        val snapshot: List<SseConnection>
        var idleEffects: TransitionSideEffects? = null

        synchronized(lock) {
            if (!running || !engine.isRunning()) {
                cancelGlobalTimersLocked()
                return
            }
            snapshot = connections.toList()
            if (snapshot.isEmpty() && reconnectTimer == null) {
                val (conn, waitMsg) = prepareConnectionIfReadyLocked(isHandover = false)
                idleEffects = TransitionSideEffects(toOpen = conn, waitMsg = waitMsg)
            }
        }

        if (idleEffects != null) {
            applySideEffects(idleEffects!!)
            if (idleEffects!!.toOpen != null) return
        }

        for (conn in snapshot) {
            if (conn.closed) continue
            val age = now - conn.openedAtMs
            val lastHb = conn.lastHeartbeatAtMs

            when {
                !conn.established && CONNECT_TIMEOUT_MS > 0L && age >= CONNECT_TIMEOUT_MS -> onConnectTimeout(conn)
                lastHb > 0L && HEARTBEAT_WATCHDOG_MS > 0L && now - lastHb >= HEARTBEAT_WATCHDOG_MS -> onHeartbeatOverdue(conn)
                MAX_CONNECTION_AGE_MS > 0L && age >= MAX_CONNECTION_AGE_MS -> onMaxAgeReached(conn)
                conn.established && !conn.handoverStarted && MAX_CONNECTION_AGE_MS > 0L &&
                    HANDOVER_LEAD_MS > 0L && age >= handoverAgeMs() -> startHandover(conn)
            }
        }
    }

    private fun startHandover(conn: SseConnection) {
        val effects = synchronized(lock) {
            if (!running || !engine.isRunning() || conn.closed || !conn.established || conn.handoverStarted) {
                return
            }
            conn.markHandoverStarted()
            if (handoverConn != null && !handoverConn!!.closed) return

            val (toOpen, waitMsg) = prepareConnectionIfReadyLocked(isHandover = true)
            val logMsg = if (toOpen != null) {
                "SSE stream approaching ${MAX_CONNECTION_AGE_MS / 1000}s — opening fresh handover stream..."
            } else null
            TransitionSideEffects(toOpen = toOpen, logMsg = logMsg, waitMsg = waitMsg)
        }
        applySideEffects(effects)
    }

    private fun onConnectTimeout(conn: SseConnection) {
        synchronized(lock) {
            if (!running || conn.closed || conn.established) return
        }
        handleConnectionFailure(
            conn = conn,
            error = IOException("SSE connect timeout after ${CONNECT_TIMEOUT_MS / 1000}s"),
            isUnauthorized = false
        )
    }

    private fun onHeartbeatOverdue(conn: SseConnection) {
        val now = nowMs()
        val effects = synchronized(lock) {
            if (!running || conn.closed) return
            val lastHb = conn.lastHeartbeatAtMs
            if (lastHb > 0L && now - lastHb < HEARTBEAT_WATCHDOG_MS) {
                val remaining = (HEARTBEAT_WATCHDOG_MS - (now - lastHb)).coerceAtLeast(1L)
                conn.rescheduleWatchdog(scheduler, remaining, ::onHeartbeatOverdue)
                return
            }

            val overdueSec = if (lastHb > 0L) (now - lastHb) / 1000L else HEARTBEAT_WATCHDOG_MS / 1000L
            val wasActive = activeConn === conn
            val cancelled = listOfNotNull(terminateConnectionLocked(conn))
            var toOpen: SseConnection? = null
            var waitMsg: String? = null

            if (running && engine.isRunning() && (wasActive || activeConn == null || activeConn!!.closed)) {
                val next = promoteHandoverOrPrepareFreshLocked()
                toOpen = next.first
                waitMsg = next.second
            }

            TransitionSideEffects(
                callsToCancel = cancelled,
                toOpen = toOpen,
                logMsg = "SSE heartbeat missing for ${overdueSec}s — dropping connection and reconnecting...",
                waitMsg = waitMsg,
                syncConnectedState = true
            )
        }
        applySideEffects(effects)
    }

    private fun onMaxAgeReached(conn: SseConnection) {
        val effects = synchronized(lock) {
            if (!running || conn.closed) return
            val wasActive = activeConn === conn
            val cancelled = listOfNotNull(terminateConnectionLocked(conn))
            var toOpen: SseConnection? = null
            var waitMsg: String? = null

            val hasLiveReplacement = activeConn != null && !activeConn!!.closed && activeConn!!.established
            if (running && engine.isRunning() && !hasLiveReplacement) {
                val pendingHandover = handoverConn
                if (pendingHandover != null && !pendingHandover.closed) {
                    handoverConn = null
                    activeConn = pendingHandover
                    pendingHandover.isHandover = false
                    reconnectAttempt = 0
                } else if (wasActive || activeConn == null) {
                    val next = promoteHandoverOrPrepareFreshLocked()
                    toOpen = next.first
                    waitMsg = next.second
                }
            }

            TransitionSideEffects(
                callsToCancel = cancelled,
                toOpen = toOpen,
                logMsg = "SSE stream reached ${MAX_CONNECTION_AGE_MS / 1000}s max age — dropping outgoing connection.",
                waitMsg = waitMsg,
                syncConnectedState = true
            )
        }
        applySideEffects(effects)
    }

    private fun promoteHandoverOrPrepareFreshLocked(): Pair<SseConnection?, String?> {
        reconnectTimer?.cancel(false)
        reconnectTimer = null
        val pendingHandover = handoverConn
        return if (pendingHandover != null && !pendingHandover.closed) {
            handoverConn = null
            activeConn = pendingHandover
            pendingHandover.isHandover = false
            reconnectAttempt = 0
            Pair(null, null)
        } else {
            reconnectAttempt = 0
            prepareConnectionIfReadyLocked(isHandover = false)
        }
    }

    private fun runConnectionReader(conn: SseConnection) {
        try {
            streamSse(conn)
            handleConnectionFailure(conn, IOException("SSE stream closed by server (EOF)"), isUnauthorized = false)
        } catch (u: UnauthorizedSseException) {
            handleConnectionFailure(conn, u, isUnauthorized = true)
        } catch (e: Exception) {
            handleConnectionFailure(conn, e, isUnauthorized = false)
        }
    }

    private fun streamSse(conn: SseConnection) {
        val (base, request) = SseFrameReader.buildStreamRequest(conn.cfgSnap, conn.initialLastEventId)
        val isHandoverSnap = conn.isHandover
        val everConnectedSnap = synchronized(lock) { everConnected }

        if (!isHandoverSnap) {
            engine.logf(if (everConnectedSnap) "SSE reconnecting to $base..." else "SSE connecting to $base...")
        }

        val call = sseHttpClient.newCall(request)
        val shouldAbort = synchronized(lock) {
            if (conn.closed || !running || !engine.isRunning()) true
            else { conn.call = call; false }
        }
        if (shouldAbort) {
            call.cancel()
            return
        }

        call.execute().use { resp ->
            val code = resp.code
            if (code == 401) {
                val errBody = resp.body?.string() ?: ""
                throw UnauthorizedSseException("HTTP 401: ${errBody.trim()}")
            }
            if (code != 200) {
                val errBody = resp.body?.string() ?: ""
                throw IOException("HTTP $code: ${errBody.trim()}")
            }

            val body = resp.body ?: throw IOException("empty SSE response body")
            if (!isHandoverSnap) {
                engine.logf("SSE connected to $base")
            }

            SseFrameReader.readStream(
                inputStream = body.byteStream(),
                shouldContinue = { engine.isRunning() && !conn.closed },
                onFrame = { frame -> handleSseFrame(conn, frame) }
            )
        }
    }

    private fun handleConnectionFailure(conn: SseConnection, error: Exception, isUnauthorized: Boolean) {
        val effects = synchronized(lock) {
            if (conn.closed) return

            val wasHandoverWhileActiveHealthy = conn === handoverConn &&
                activeConn != null &&
                activeConn !== conn &&
                !activeConn!!.closed &&
                activeConn!!.established
            val wasEstablished = conn.established

            val cancelled = ArrayList<Call>()
            terminateConnectionLocked(conn)?.let { cancelled.add(it) }

            var toOpen: SseConnection? = null
            var waitMsg: String? = null
            var logMsg: String? = null
            var triggerUnpair = false

            when {
                isUnauthorized -> {
                    cancelled.addAll(terminateAllConnectionsLocked())
                    reconnectTimer?.cancel(false)
                    reconnectTimer = null
                    logMsg = "SSE authentication failed (${error.message}). Token invalid or revoked."
                    triggerUnpair = true
                }
                !running || !engine.isRunning() -> Unit
                wasHandoverWhileActiveHealthy -> {
                    logMsg = "SSE handover stream failed (${error.message}) — keeping active stream until max age."
                }
                handoverConn != null && !handoverConn!!.closed -> {
                    val promoted = handoverConn!!
                    handoverConn = null
                    activeConn = promoted
                    promoted.isHandover = false
                    reconnectAttempt = 0
                    logMsg = "SSE active stream dropped (${error.message}) — promoting in-flight handover stream."
                }
                wasEstablished -> {
                    reconnectTimer?.cancel(false)
                    reconnectTimer = null
                    reconnectAttempt = 0
                    logMsg = "SSE disconnected: ${error.message} (reconnecting immediately)"
                    val pair = prepareConnectionIfReadyLocked(isHandover = false)
                    toOpen = pair.first
                    waitMsg = pair.second
                }
                else -> {
                    reconnectTimer?.cancel(false)
                    val delayMs = (1000L shl reconnectAttempt.coerceAtMost(5)).coerceAtMost(MAX_BACKOFF_MS)
                    reconnectAttempt++
                    logMsg = if (!everConnected) {
                        "SSE initial connection failed: ${error.message} (retrying in ${delayMs / 1000}s)"
                    } else {
                        "SSE disconnected: ${error.message} (reconnecting in ${delayMs / 1000}s)"
                    }
                    reconnectTimer = scheduler.schedule({ onScheduledReconnect() }, delayMs, TimeUnit.MILLISECONDS)
                }
            }

            TransitionSideEffects(
                callsToCancel = cancelled,
                toOpen = toOpen,
                logMsg = logMsg,
                waitMsg = waitMsg,
                syncConnectedState = true,
                triggerUnpair = triggerUnpair
            )
        }
        applySideEffects(effects)
    }

    private fun onScheduledReconnect() {
        val effects = synchronized(lock) {
            reconnectTimer = null
            if (!running || !engine.isRunning()) return
            if (activeConn != null && !activeConn!!.closed) return
            val (toOpen, waitMsg) = prepareConnectionIfReadyLocked(isHandover = false)
            TransitionSideEffects(toOpen = toOpen, waitMsg = waitMsg)
        }
        applySideEffects(effects)
    }

    private fun syncBackendConnectedState() {
        synchronized(publishLock) {
            val isConnectedNow = synchronized(lock) {
                running && activeConn != null && !activeConn!!.closed && activeConn!!.established
            }
            engine.setBackendConnected(isConnectedNow)
            if (lastPublishedConnected != isConnectedNow) {
                lastPublishedConnected = isConnectedNow
                engine.broadcastEvent("connection", JSONObject().put("connected", isConnectedNow))
            }
        }
    }

    private fun handleSseFrame(conn: SseConnection, ev: SseEvent) {
        if (conn.closed || !engine.isRunning()) return
        val now = nowMs()

        when {
            ev.event.equals("connected", ignoreCase = true) -> handleConnectedFrame(conn, ev, now)
            ev.event.equals("heartbeat", ignoreCase = true) -> handleHeartbeatFrame(conn, ev, now)
            else -> handleBusinessFrame(conn, ev, now)
        }
    }

    private fun handleConnectedFrame(conn: SseConnection, ev: SseEvent, now: Long) {
        var agentId = 0
        var agentName = ""
        try {
            val obj = JSONObject(ev.data)
            agentId = obj.optInt("agentId", 0)
            agentName = obj.optString("name", "")
        } catch (_: Exception) {
        }

        val wasSeamlessHandover: Boolean
        val callsToCancel: List<Call>
        val agentIdentityChanged: Boolean

        synchronized(lock) {
            if (conn.closed || !running) return
            if (ev.id.isNotEmpty()) lastEventId = ev.id
            conn.clearConnectTimer()

            val promoted = promoteConnectionLocked(conn, now)
            wasSeamlessHandover = promoted.first
            callsToCancel = promoted.second

            conn.armWatchdog(scheduler, now, HEARTBEAT_WATCHDOG_MS, ::onHeartbeatOverdue)
            conn.armHandover(scheduler, now, MAX_CONNECTION_AGE_MS, HANDOVER_LEAD_MS, handoverAgeMs(), ::startHandover)

            agentIdentityChanged = agentId != 0 && lastKnownAgentId != 0 && lastKnownAgentId != agentId
            if (agentId != 0) lastKnownAgentId = agentId
        }

        callsToCancel.forEach { it.cancel() }
        if (agentId != 0 || agentName.isNotEmpty()) {
            engine.updateAgentIdentity(agentId, agentName)
        }
        syncBackendConnectedState()

        if (wasSeamlessHandover) {
            engine.logf("SSE handover complete — switched to fresh stream, dropped old stream (${ev.data})")
            if (agentIdentityChanged) {
                triggerUpstreamSyncAndBacklogDrain()
            }
        } else {
            engine.logf("Backend SSE event: connected, ${ev.data}")
            triggerUpstreamSyncAndBacklogDrain()
        }
        engine.notifyStateChanged()
    }

    private fun handleHeartbeatFrame(conn: SseConnection, ev: SseEvent, now: Long) {
        var callsToCancel: List<Call> = emptyList()
        var newlyPromotedCold = false
        var wasHandoverPromotion = false

        synchronized(lock) {
            if (conn.closed || !running) return
            if (ev.id.isNotEmpty()) lastEventId = ev.id
            conn.clearConnectTimer()

            if (!conn.established) {
                val promoted = promoteConnectionLocked(conn, now)
                wasHandoverPromotion = promoted.first
                callsToCancel = promoted.second
                newlyPromotedCold = !promoted.first
                conn.armHandover(scheduler, now, MAX_CONNECTION_AGE_MS, HANDOVER_LEAD_MS, handoverAgeMs(), ::startHandover)
            }
            conn.armWatchdog(scheduler, now, HEARTBEAT_WATCHDOG_MS, ::onHeartbeatOverdue)
            if (activeConn === conn) reconnectAttempt = 0
        }

        callsToCancel.forEach { it.cancel() }
        syncBackendConnectedState()

        if (wasHandoverPromotion) {
            engine.logf("SSE handover complete on heartbeat — switched to fresh stream, dropped old stream")
            engine.notifyStateChanged()
        } else if (newlyPromotedCold) {
            triggerUpstreamSyncAndBacklogDrain()
            engine.notifyStateChanged()
        }
    }

    private fun handleBusinessFrame(conn: SseConnection, ev: SseEvent, now: Long) {
        synchronized(lock) {
            if (conn.closed || !running) return
            if (ev.id.isNotEmpty()) lastEventId = ev.id
            conn.clearConnectTimer()
            if (conn.lastHeartbeatAtMs == 0L) {
                conn.armWatchdog(scheduler, now, HEARTBEAT_WATCHDOG_MS, ::onHeartbeatOverdue)
            }
            if (deduplicator.isDuplicate(conn.id, ev.event, ev.data, now)) {
                return
            }
        }

        eventDispatcher.dispatch(ev) {
            synchronized(lock) { ++localSeq }
        }
    }

    private fun triggerUpstreamSyncAndBacklogDrain() {
        Thread { engine.sendPrinterStateUpstream() }.start()
        Thread { engine.drainBacklog() }.start()
    }
}
