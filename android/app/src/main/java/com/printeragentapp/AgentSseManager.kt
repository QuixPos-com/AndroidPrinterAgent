package com.printeragentapp

import android.os.SystemClock
import okhttp3.Call
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import org.json.JSONObject
import java.io.BufferedReader
import java.io.IOException
import java.io.InputStreamReader
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

internal class AgentSseManager(private val engine: AgentEngine) {

    companion object {
        const val HEARTBEAT_INTERVAL_MS = 15_000L
        const val HEARTBEAT_WATCHDOG_MS = 30_000L
        const val MAX_CONNECTION_AGE_MS = 200_000L
        const val HANDOVER_LEAD_MS = 5_000L
        const val CONNECT_TIMEOUT_MS = 10_000L
        const val HEALTH_CHECK_INTERVAL_MS = 5_000L

        private const val MAX_BACKOFF_MS = 30_000L
        private const val DEDUPE_WINDOW_MS = 2_000L
        private const val DEDUPE_MAX_ENTRIES = 32
    }

    private class UnauthorizedException(msg: String) : Exception(msg)

    private class SseConnection(
        val id: Long,
        val cfgSnap: AgentConfigData,
        val initialLastEventId: String,
        val openedAtMs: Long,
        @Volatile var isHandover: Boolean
    ) {
        @Volatile var established: Boolean = false
        @Volatile var establishedAtMs: Long = 0L
        @Volatile var lastHeartbeatAtMs: Long = 0L
        @Volatile var handoverStarted: Boolean = false
        @Volatile var closed: Boolean = false

        var call: Call? = null
        var connectTimer: ScheduledFuture<*>? = null
        var watchdogTimer: ScheduledFuture<*>? = null
        var handoverTimer: ScheduledFuture<*>? = null
        var maxAgeTimer: ScheduledFuture<*>? = null
    }

    private data class DedupeEntry(
        val connId: Long,
        val atMs: Long
    )

    // Dedicated HTTP/1.1 pool ensures each SSE stream (and 200s handover stream)
    // uses its own TCP/TLS socket without multiplexing onto an aging HTTP/2 connection.
    private val sseConnectionPool = ConnectionPool(4, 1, TimeUnit.MINUTES)
    private val sseDispatcher = Dispatcher().apply {
        maxRequests = 16
        maxRequestsPerHost = 8
    }

    private val sseHttpClient: OkHttpClient = engine.httpClient.newBuilder()
        .connectionPool(sseConnectionPool)
        .dispatcher(sseDispatcher)
        .protocols(listOf(Protocol.HTTP_1_1))
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(35, TimeUnit.SECONDS)
        .retryOnConnectionFailure(false)
        .build()

    private val lock = Any()
    private val publishLock = Any()

    private val scheduler: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "ZebraSseScheduler").apply {
            isDaemon = true
        }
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
    private var seq = 0

    private val recentEvents = LinkedHashMap<String, DedupeEntry>()
    private var lastPublishedConnected: Boolean? = null

    private fun nowMs(): Long = SystemClock.elapsedRealtime()

    private fun handoverAgeMs(): Long {
        if (MAX_CONNECTION_AGE_MS <= 0L) return 0L
        val lead = HANDOVER_LEAD_MS.coerceIn(0L, MAX_CONNECTION_AGE_MS / 2L)
        return (MAX_CONNECTION_AGE_MS - lead).coerceAtLeast(1L)
    }

    fun start() {
        var toOpen: SseConnection? = null
        var waitMsg: String? = null
        synchronized(lock) {
            if (running) return
            running = true
            reconnectAttempt = 0
            waitingStateLogged = ""
            ensureHealthCheckTimerLocked()
            val pair = prepareConnectionIfReadyLocked(isHandover = false)
            toOpen = pair.first
            waitMsg = pair.second
        }
        if (waitMsg != null) {
            engine.logf(waitMsg!!)
        }
        if (toOpen != null) {
            spawnReaderThread(toOpen!!)
        }
    }

    fun stop() {
        val callsToCancel: List<Call>
        synchronized(lock) {
            running = false
            reconnectAttempt = 0
            waitingStateLogged = ""
            cancelTimersLocked()
            callsToCancel = terminateAllConnectionsLocked()
            recentEvents.clear()
        }
        callsToCancel.forEach { it.cancel() }
        syncBackendConnectedState()
    }

    fun wake() {
        val callsToCancel: List<Call>
        var toOpen: SseConnection? = null
        var waitMsg: String? = null
        synchronized(lock) {
            reconnectTimer?.cancel(false)
            reconnectTimer = null
            callsToCancel = terminateAllConnectionsLocked()
            recentEvents.clear()
            reconnectAttempt = 0
            waitingStateLogged = ""
            if (running && engine.isRunning()) {
                ensureHealthCheckTimerLocked()
                val pair = prepareConnectionIfReadyLocked(isHandover = false)
                toOpen = pair.first
                waitMsg = pair.second
            }
        }
        callsToCancel.forEach { it.cancel() }
        syncBackendConnectedState()
        if (waitMsg != null) {
            engine.logf(waitMsg!!)
        }
        if (toOpen != null) {
            spawnReaderThread(toOpen!!)
        }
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

    private fun cancelTimersLocked() {
        reconnectTimer?.cancel(false)
        reconnectTimer = null
        healthCheckTimer?.cancel(false)
        healthCheckTimer = null
    }

    private fun cancelConnectionTimersLocked(conn: SseConnection) {
        conn.connectTimer?.cancel(false)
        conn.connectTimer = null
        conn.watchdogTimer?.cancel(false)
        conn.watchdogTimer = null
        conn.handoverTimer?.cancel(false)
        conn.handoverTimer = null
        conn.maxAgeTimer?.cancel(false)
        conn.maxAgeTimer = null
    }

    private fun terminateConnectionLocked(conn: SseConnection?): Call? {
        if (conn == null || conn.closed) return null
        conn.closed = true
        cancelConnectionTimersLocked(conn)
        connections.remove(conn)
        if (activeConn === conn) {
            activeConn = null
        }
        if (handoverConn === conn) {
            handoverConn = null
        }
        val call = conn.call
        conn.call = null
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
        if (!running || !engine.isRunning()) {
            return Pair(null, null)
        }
        val cfgSnap = engine.getConfigSnapshot()
        if (cfgSnap.apiUrl.isEmpty()) {
            val msg = if (waitingStateLogged != "no_api_url") {
                waitingStateLogged = "no_api_url"
                "ApiUrl not set. Waiting for ApiUrl configuration..."
            } else {
                null
            }
            return Pair(null, msg)
        }
        if (!engine.isPaired() || cfgSnap.token.isEmpty()) {
            val msg = if (waitingStateLogged != "unpaired") {
                waitingStateLogged = "unpaired"
                "ZebraAgent waiting for pairing PIN..."
            } else {
                null
            }
            return Pair(null, msg)
        }

        waitingStateLogged = ""
        val now = nowMs()
        val conn = SseConnection(
            id = ++nextConnId,
            cfgSnap = cfgSnap,
            initialLastEventId = lastEventId,
            openedAtMs = now,
            isHandover = isHandover
        )
        connections.add(conn)
        if (isHandover) {
            handoverConn = conn
        } else {
            activeConn = conn
        }

        if (CONNECT_TIMEOUT_MS > 0L) {
            conn.connectTimer = scheduler.schedule(
                { onConnectTimeout(conn) },
                CONNECT_TIMEOUT_MS,
                TimeUnit.MILLISECONDS
            )
        }
        if (MAX_CONNECTION_AGE_MS > 0L) {
            conn.maxAgeTimer = scheduler.schedule(
                { onMaxAgeReached(conn) },
                MAX_CONNECTION_AGE_MS,
                TimeUnit.MILLISECONDS
            )
        }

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

    private fun armHeartbeatWatchdogLocked(conn: SseConnection, now: Long) {
        if (conn.closed) return
        conn.lastHeartbeatAtMs = now
        conn.watchdogTimer?.cancel(false)
        conn.watchdogTimer = null
        if (HEARTBEAT_WATCHDOG_MS > 0L) {
            conn.watchdogTimer = scheduler.schedule(
                { onHeartbeatOverdue(conn) },
                HEARTBEAT_WATCHDOG_MS,
                TimeUnit.MILLISECONDS
            )
        }
    }

    private fun armHandoverLocked(conn: SseConnection, now: Long) {
        if (conn.closed || conn.handoverStarted || MAX_CONNECTION_AGE_MS <= 0L || HANDOVER_LEAD_MS <= 0L) {
            return
        }
        conn.handoverTimer?.cancel(false)
        conn.handoverTimer = null
        val elapsed = (now - conn.openedAtMs).coerceAtLeast(0L)
        val delay = (handoverAgeMs() - elapsed).coerceAtLeast(0L)
        conn.handoverTimer = scheduler.schedule(
            { startHandover(conn) },
            delay,
            TimeUnit.MILLISECONDS
        )
    }

    private fun promoteConnectionLocked(conn: SseConnection, now: Long): Pair<Boolean, List<Call>> {
        val hadLiveActive = activeConn != null &&
            activeConn !== conn &&
            !activeConn!!.closed &&
            activeConn!!.established

        conn.established = true
        conn.isHandover = false
        if (conn.establishedAtMs == 0L) {
            conn.establishedAtMs = now
        }
        if (handoverConn === conn) {
            handoverConn = null
        }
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
        var idleOpen: SseConnection? = null
        var waitMsg: String? = null

        synchronized(lock) {
            if (!running || !engine.isRunning()) {
                cancelTimersLocked()
                return
            }
            snapshot = connections.toList()
            if (snapshot.isEmpty() && reconnectTimer == null) {
                val pair = prepareConnectionIfReadyLocked(isHandover = false)
                idleOpen = pair.first
                waitMsg = pair.second
            }
        }

        if (waitMsg != null) {
            engine.logf(waitMsg!!)
        }
        if (idleOpen != null) {
            spawnReaderThread(idleOpen!!)
            return
        }

        for (conn in snapshot) {
            if (conn.closed) continue
            if (!conn.established && CONNECT_TIMEOUT_MS > 0L && now - conn.openedAtMs >= CONNECT_TIMEOUT_MS) {
                onConnectTimeout(conn)
                continue
            }
            val lastHb = conn.lastHeartbeatAtMs
            if (lastHb > 0L && HEARTBEAT_WATCHDOG_MS > 0L && now - lastHb >= HEARTBEAT_WATCHDOG_MS) {
                onHeartbeatOverdue(conn)
                continue
            }
            if (MAX_CONNECTION_AGE_MS > 0L && now - conn.openedAtMs >= MAX_CONNECTION_AGE_MS) {
                onMaxAgeReached(conn)
                continue
            }
            if (
                conn.established &&
                !conn.handoverStarted &&
                MAX_CONNECTION_AGE_MS > 0L &&
                HANDOVER_LEAD_MS > 0L &&
                now - conn.openedAtMs >= handoverAgeMs()
            ) {
                startHandover(conn)
            }
        }
    }

    private fun startHandover(conn: SseConnection) {
        var toOpen: SseConnection? = null
        var waitMsg: String? = null
        synchronized(lock) {
            if (!running || !engine.isRunning() || conn.closed || !conn.established || conn.handoverStarted) {
                return
            }
            conn.handoverStarted = true
            conn.handoverTimer?.cancel(false)
            conn.handoverTimer = null
            if (handoverConn != null && !handoverConn!!.closed) {
                return
            }
            val pair = prepareConnectionIfReadyLocked(isHandover = true)
            toOpen = pair.first
            waitMsg = pair.second
        }

        if (waitMsg != null) {
            engine.logf(waitMsg!!)
        }
        if (toOpen != null) {
            engine.logf("SSE stream approaching ${MAX_CONNECTION_AGE_MS / 1000}s — opening fresh handover stream...")
            spawnReaderThread(toOpen!!)
        }
    }

    private fun onConnectTimeout(conn: SseConnection) {
        synchronized(lock) {
            if (!running || conn.closed || conn.established) return
        }
        handleConnectionFailure(conn, IOException("SSE connect timeout after ${CONNECT_TIMEOUT_MS / 1000}s"), isUnauthorized = false)
    }

    private fun onHeartbeatOverdue(conn: SseConnection) {
        val now = nowMs()
        var callToCancel: Call? = null
        var toOpen: SseConnection? = null
        var waitMsg: String? = null
        var overdueSec = HEARTBEAT_WATCHDOG_MS / 1000L
        var shouldLogDrop = false

        synchronized(lock) {
            if (!running || conn.closed) return
            val lastHb = conn.lastHeartbeatAtMs
            if (lastHb > 0L && now - lastHb < HEARTBEAT_WATCHDOG_MS) {
                // Watchdog was refreshed concurrently; re-arm for remaining time.
                val remaining = (HEARTBEAT_WATCHDOG_MS - (now - lastHb)).coerceAtLeast(1L)
                conn.watchdogTimer?.cancel(false)
                conn.watchdogTimer = scheduler.schedule({ onHeartbeatOverdue(conn) }, remaining, TimeUnit.MILLISECONDS)
                return
            }
            if (lastHb > 0L) {
                overdueSec = (now - lastHb) / 1000L
            }
            shouldLogDrop = true
            val wasActive = activeConn === conn
            callToCancel = terminateConnectionLocked(conn)

            if (!running || !engine.isRunning()) {
                // Shutting down
            } else if (!wasActive && activeConn != null && !activeConn!!.closed) {
                // Handover connection timed out while primary active connection is still alive
            } else {
                reconnectTimer?.cancel(false)
                reconnectTimer = null

                val pendingHandover = handoverConn
                if (pendingHandover != null && !pendingHandover.closed) {
                    handoverConn = null
                    activeConn = pendingHandover
                    pendingHandover.isHandover = false
                    reconnectAttempt = 0
                } else {
                    reconnectAttempt = 0
                    val pair = prepareConnectionIfReadyLocked(isHandover = false)
                    toOpen = pair.first
                    waitMsg = pair.second
                }
            }
        }

        callToCancel?.cancel()
        if (shouldLogDrop) {
            engine.logf("SSE heartbeat missing for ${overdueSec}s — dropping connection and reconnecting...")
        }
        syncBackendConnectedState()
        if (waitMsg != null) {
            engine.logf(waitMsg!!)
        }
        if (toOpen != null) {
            spawnReaderThread(toOpen!!)
        }
    }

    private fun onMaxAgeReached(conn: SseConnection) {
        var callToCancel: Call? = null
        var toOpen: SseConnection? = null
        var waitMsg: String? = null
        var shouldLogMaxAge = false

        synchronized(lock) {
            if (!running || conn.closed) return
            shouldLogMaxAge = true
            val wasActive = activeConn === conn
            callToCancel = terminateConnectionLocked(conn)

            if (!running || !engine.isRunning()) {
                // Shutting down
            } else if (activeConn != null && !activeConn!!.closed && activeConn!!.established) {
                // Replacement active stream is already live
            } else {
                reconnectTimer?.cancel(false)
                reconnectTimer = null

                val pendingHandover = handoverConn
                if (pendingHandover != null && !pendingHandover.closed) {
                    handoverConn = null
                    activeConn = pendingHandover
                    pendingHandover.isHandover = false
                    reconnectAttempt = 0
                } else if (wasActive || activeConn == null) {
                    reconnectAttempt = 0
                    val pair = prepareConnectionIfReadyLocked(isHandover = false)
                    toOpen = pair.first
                    waitMsg = pair.second
                }
            }
        }

        callToCancel?.cancel()
        if (shouldLogMaxAge) {
            engine.logf("SSE stream reached ${MAX_CONNECTION_AGE_MS / 1000}s max age — dropping outgoing connection.")
        }
        syncBackendConnectedState()
        if (waitMsg != null) {
            engine.logf(waitMsg!!)
        }
        if (toOpen != null) {
            spawnReaderThread(toOpen!!)
        }
    }

    private fun runConnectionReader(conn: SseConnection) {
        try {
            streamSse(conn)
            handleConnectionFailure(conn, IOException("SSE stream closed by server (EOF)"), isUnauthorized = false)
        } catch (u: UnauthorizedException) {
            handleConnectionFailure(conn, u, isUnauthorized = true)
        } catch (e: Exception) {
            handleConnectionFailure(conn, e, isUnauthorized = false)
        }
    }

    private fun streamSse(conn: SseConnection) {
        val cfgSnap = conn.cfgSnap
        val base = cfgSnap.endpoint("/events")
        val sep = if (base.contains("?")) "&" else "?"
        val fullUrl = "${base}${sep}token=${URLEncoder.encode(cfgSnap.token, "UTF-8")}&agentversion=${AgentConfigStore.AGENT_VERSION}"

        val isHandoverSnap = conn.isHandover
        val everConnSnap = synchronized(lock) { everConnected }
        if (!isHandoverSnap) {
            if (everConnSnap) {
                engine.logf("SSE reconnecting to $base...")
            } else {
                engine.logf("SSE connecting to $base...")
            }
        }

        val reqBuilder = Request.Builder()
            .url(fullUrl)
            .get()
            .header("Authorization", "Bearer ${cfgSnap.token}")
            .header("agentversion", AgentConfigStore.AGENT_VERSION)
            .header("Accept", "text/event-stream")
            .header("Cache-Control", "no-cache")

        if (conn.initialLastEventId.isNotEmpty()) {
            reqBuilder.header("Last-Event-ID", conn.initialLastEventId)
        }

        val call = sseHttpClient.newCall(reqBuilder.build())
        var cancelImmediately = false
        synchronized(lock) {
            if (conn.closed || !running || !engine.isRunning()) {
                cancelImmediately = true
            } else {
                conn.call = call
            }
        }
        if (cancelImmediately) {
            call.cancel()
            return
        }

        call.execute().use { resp ->
            val code = resp.code
            if (code == 401) {
                val errBody = resp.body?.string() ?: ""
                throw UnauthorizedException("HTTP 401: ${errBody.trim()}")
            }
            if (code != 200) {
                val errBody = resp.body?.string() ?: ""
                throw IOException("HTTP $code: ${errBody.trim()}")
            }

            val body = resp.body ?: throw IOException("empty SSE response body")
            if (!isHandoverSnap) {
                engine.logf("SSE connected to $base")
            }

            val reader = BufferedReader(InputStreamReader(body.byteStream(), Charsets.UTF_8), 1024)
            var evId = ""
            var evType = ""
            val dataLines = ArrayList<String>()

            while (engine.isRunning() && !conn.closed) {
                val rawLine = reader.readLine() ?: break
                val line = rawLine.trimEnd('\r', '\n')

                when {
                    line.isEmpty() -> {
                        if (dataLines.isNotEmpty() || evType.isNotEmpty()) {
                            val dataStr = dataLines.joinToString("\n")
                            handleSseFrame(conn, SseEvent(id = evId, event = evType, data = dataStr))
                        }
                        evId = ""
                        evType = ""
                        dataLines.clear()
                    }
                    line.startsWith(":") -> {
                        // Comment keep-alive ignored; named `event: heartbeat` resets watchdog.
                    }
                    else -> {
                        val colonIdx = line.indexOf(':')
                        val field = if (colonIdx != -1) line.substring(0, colonIdx) else line
                        var value = if (colonIdx != -1) line.substring(colonIdx + 1) else ""
                        if (value.startsWith(" ")) {
                            value = value.substring(1)
                        }
                        when (field) {
                            "data" -> dataLines.add(value)
                            "id" -> evId = value
                            "event" -> evType = value
                        }
                    }
                }
            }
        }
    }

    private fun handleConnectionFailure(conn: SseConnection, error: Exception, isUnauthorized: Boolean) {
        var callsToCancel: List<Call> = emptyList()
        var singleCallToCancel: Call? = null
        var toOpen: SseConnection? = null
        var waitMsg: String? = null
        var logMsg: String? = null
        var triggerUnpair = false

        synchronized(lock) {
            if (conn.closed) return

            val wasHandoverWhileActiveHealthy = conn === handoverConn &&
                activeConn != null &&
                activeConn !== conn &&
                !activeConn!!.closed &&
                activeConn!!.established
            val wasEstablished = conn.established

            singleCallToCancel = terminateConnectionLocked(conn)

            if (isUnauthorized) {
                callsToCancel = terminateAllConnectionsLocked()
                reconnectTimer?.cancel(false)
                reconnectTimer = null
                logMsg = "SSE authentication failed (${error.message}). Token invalid or revoked."
                triggerUnpair = true
            } else if (!running || !engine.isRunning()) {
                // Stopping; nothing more to schedule.
            } else if (wasHandoverWhileActiveHealthy) {
                logMsg = "SSE handover stream failed (${error.message}) — keeping active stream until max age."
            } else if (handoverConn != null && !handoverConn!!.closed) {
                val promoted = handoverConn!!
                handoverConn = null
                activeConn = promoted
                promoted.isHandover = false
                reconnectAttempt = 0
                logMsg = "SSE active stream dropped (${error.message}) — promoting in-flight handover stream."
            } else {
                reconnectTimer?.cancel(false)
                reconnectTimer = null

                if (wasEstablished) {
                    reconnectAttempt = 0
                    logMsg = "SSE disconnected: ${error.message} (reconnecting immediately)"
                    val pair = prepareConnectionIfReadyLocked(isHandover = false)
                    toOpen = pair.first
                    waitMsg = pair.second
                } else {
                    val delayMs = (1000L shl reconnectAttempt.coerceAtMost(5)).coerceAtMost(MAX_BACKOFF_MS)
                    reconnectAttempt++
                    logMsg = if (!everConnected) {
                        "SSE initial connection failed: ${error.message} (retrying in ${delayMs / 1000}s)"
                    } else {
                        "SSE disconnected: ${error.message} (reconnecting in ${delayMs / 1000}s)"
                    }
                    reconnectTimer = scheduler.schedule(
                        { onScheduledReconnect() },
                        delayMs,
                        TimeUnit.MILLISECONDS
                    )
                }
            }
        }

        singleCallToCancel?.cancel()
        callsToCancel.forEach { it.cancel() }

        if (logMsg != null) {
            engine.logf(logMsg!!)
        }
        if (triggerUnpair) {
            engine.unpair()
        }
        syncBackendConnectedState()
        if (waitMsg != null) {
            engine.logf(waitMsg!!)
        }
        if (toOpen != null) {
            spawnReaderThread(toOpen!!)
        }
    }

    private fun onScheduledReconnect() {
        var toOpen: SseConnection? = null
        var waitMsg: String? = null
        synchronized(lock) {
            reconnectTimer = null
            if (!running || !engine.isRunning()) return
            if (activeConn != null && !activeConn!!.closed) return
            val pair = prepareConnectionIfReadyLocked(isHandover = false)
            toOpen = pair.first
            waitMsg = pair.second
        }
        if (waitMsg != null) {
            engine.logf(waitMsg!!)
        }
        if (toOpen != null) {
            spawnReaderThread(toOpen!!)
        }
    }

    private fun isDuplicateCrossConnEventLocked(connId: Long, eventName: String, rawData: String, now: Long): Boolean {
        if (rawData.isEmpty()) return false
        val iter = recentEvents.entries.iterator()
        while (iter.hasNext()) {
            val entry = iter.next()
            if (now - entry.value.atMs > DEDUPE_WINDOW_MS) {
                iter.remove()
            }
        }
        val key = "${eventName.lowercase()}:$rawData"
        val existing = recentEvents[key]
        if (existing != null && existing.connId != connId && now - existing.atMs <= DEDUPE_WINDOW_MS) {
            return true
        }
        recentEvents[key] = DedupeEntry(connId = connId, atMs = now)
        if (recentEvents.size > DEDUPE_MAX_ENTRIES) {
            val oldestKey = recentEvents.keys.firstOrNull()
            if (oldestKey != null) {
                recentEvents.remove(oldestKey)
            }
        }
        return false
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

        if (ev.event.equals("connected", ignoreCase = true)) {
            var aid = 0
            var aname = ""
            try {
                val obj = JSONObject(ev.data)
                aid = obj.optInt("agentId", 0)
                aname = obj.optString("name", "")
            } catch (_: Exception) {
            }

            val wasSeamlessHandover: Boolean
            val callsToCancel: List<Call>
            val agentIdentityChanged: Boolean
            synchronized(lock) {
                if (conn.closed || !running) return
                if (ev.id.isNotEmpty()) {
                    lastEventId = ev.id
                }
                conn.connectTimer?.cancel(false)
                conn.connectTimer = null

                val promoted = promoteConnectionLocked(conn, now)
                wasSeamlessHandover = promoted.first
                callsToCancel = promoted.second

                armHeartbeatWatchdogLocked(conn, now)
                armHandoverLocked(conn, now)

                agentIdentityChanged = aid != 0 && lastKnownAgentId != 0 && lastKnownAgentId != aid
                if (aid != 0) {
                    lastKnownAgentId = aid
                }
            }

            callsToCancel.forEach { it.cancel() }
            if (aid != 0 || aname.isNotEmpty()) {
                engine.updateAgentIdentity(aid, aname)
            }
            syncBackendConnectedState()

            if (wasSeamlessHandover) {
                engine.logf("SSE handover complete — switched to fresh stream, dropped old stream (${ev.data})")
                if (agentIdentityChanged) {
                    Thread { engine.sendPrinterStateUpstream() }.start()
                    Thread { engine.drainBacklog() }.start()
                }
                engine.notifyStateChanged()
            } else {
                engine.logf("Backend SSE event: connected, ${ev.data}")
                Thread { engine.sendPrinterStateUpstream() }.start()
                Thread { engine.drainBacklog() }.start()
                engine.notifyStateChanged()
            }
            return
        }

        if (ev.event.equals("heartbeat", ignoreCase = true)) {
            var callsToCancel: List<Call> = emptyList()
            var newlyPromotedCold = false
            var wasHandoverPromotion = false

            synchronized(lock) {
                if (conn.closed || !running) return
                if (ev.id.isNotEmpty()) {
                    lastEventId = ev.id
                }
                conn.connectTimer?.cancel(false)
                conn.connectTimer = null

                if (!conn.established) {
                    val promoted = promoteConnectionLocked(conn, now)
                    wasHandoverPromotion = promoted.first
                    callsToCancel = promoted.second
                    newlyPromotedCold = !promoted.first
                    armHandoverLocked(conn, now)
                }
                armHeartbeatWatchdogLocked(conn, now)
                if (activeConn === conn) {
                    reconnectAttempt = 0
                }
            }

            callsToCancel.forEach { it.cancel() }
            syncBackendConnectedState()

            if (wasHandoverPromotion) {
                engine.logf("SSE handover complete on heartbeat — switched to fresh stream, dropped old stream")
                engine.notifyStateChanged()
            } else if (newlyPromotedCold) {
                Thread { engine.sendPrinterStateUpstream() }.start()
                Thread { engine.drainBacklog() }.start()
                engine.notifyStateChanged()
            }
            return
        }

        synchronized(lock) {
            if (conn.closed || !running) return
            if (ev.id.isNotEmpty()) {
                lastEventId = ev.id
            }
            conn.connectTimer?.cancel(false)
            conn.connectTimer = null
            if (conn.lastHeartbeatAtMs == 0L) {
                armHeartbeatWatchdogLocked(conn, now)
            }
            if (isDuplicateCrossConnEventLocked(conn.id, ev.event, ev.data, now)) {
                return
            }
        }

        dispatchBusinessEvent(ev)
    }

    private fun dispatchBusinessEvent(ev: SseEvent) {
        val cancelParsed = parseCancelEvent(ev)
        if (cancelParsed != null) {
            val (model, serial, pType) = cancelParsed
            engine.logf("Backend SSE event: cancel (model=\"$model\" serial=\"$serial\" type=\"$pType\")")
            Thread { handleCancel(model, serial, pType) }.start()
            return
        }

        val jobEv = parseJobEvent(ev)
        if (jobEv != null) {
            val action = jobEv.optString("action", "")
            val jobId = jobEv.optInt("jobId", 0)
            val agentPrinterId = jobEv.optInt("agentprinterId", 0)
            val jobType = jobEv.optString("type", "")

            if (action.equals("cancelled", ignoreCase = true)) {
                engine.logf("Backend SSE event: job cancelled (jobId=$jobId agentprinterId=$agentPrinterId)")
                engine.cancelJob(jobId)
                return
            }
            if (action.equals("created", ignoreCase = true)) {
                val inlineData = jobEv.optString("data", "").ifEmpty { jobEv.optString("zpl", "") }
                engine.logf("Backend SSE event: job created (jobId=$jobId agentprinterId=$agentPrinterId type=\"$jobType\")")
                engine.handleJobCreated(jobId, agentPrinterId, inlineData)
                return
            }
        }

        val trimmed = ev.data.trim()
        if (trimmed.isEmpty()) return

        val spaceIdx = trimmed.indexOf(' ')
        val cmd = if (spaceIdx != -1) trimmed.substring(0, spaceIdx) else trimmed
        val arg = if (spaceIdx != -1) trimmed.substring(spaceIdx + 1) else ""
        if (cmd.equals("print", ignoreCase = true)) {
            val id = ev.id.ifEmpty {
                val nextSeq = synchronized(lock) { ++seq }
                "local-${System.currentTimeMillis() / 1000}-$nextSeq"
            }
            engine.enqueueJob(PrintJob(id = id, zpl = arg))
            return
        }

        engine.logf("unknown message: ${ev.data.take(80)}")
    }

    private fun parseJobEvent(ev: SseEvent): JSONObject? {
        val isJobEvent = ev.event.equals("job", ignoreCase = true) || ev.event.equals("printerjob", ignoreCase = true)
        val trimmed = ev.data.trim()
        if (!isJobEvent && !trimmed.contains("\"action\"")) {
            return null
        }
        return try {
            val obj = JSONObject(trimmed)
            if (obj.optString("action", "").isNotEmpty() && obj.optInt("jobId", 0) > 0) obj else null
        } catch (_: Exception) {
            null
        }
    }

    private fun parseCancelEvent(ev: SseEvent): Triple<String, String, String>? {
        val isCancelEvent = ev.event.equals("cancel", ignoreCase = true)
        val trimmed = ev.data.trim()
        if (!isCancelEvent && !trimmed.lowercase().startsWith("cancel")) {
            return null
        }
        var payload = trimmed
        if (payload.lowercase().startsWith("cancel")) {
            payload = payload.substring(6).trim()
        }
        if (payload.isEmpty()) {
            return Triple("", "", "")
        }

        try {
            val obj = JSONObject(payload)
            val m = obj.optString("model").ifEmpty { obj.optString("clientmodel").ifEmpty { obj.optString("printerModel") } }
            val s = obj.optString("serial").ifEmpty { obj.optString("clientserial").ifEmpty { obj.optString("printerSerial") } }
            val t = obj.optString("type").ifEmpty { obj.optString("clienttype").ifEmpty { obj.optString("printerType") } }
            return Triple(m, s, t)
        } catch (_: Exception) {
        }

        if (payload.contains("=")) {
            val map = HashMap<String, String>()
            for (pair in payload.split("&")) {
                val kv = pair.split("=", limit = 2)
                if (kv.size == 2) {
                    map[URLDecoder.decode(kv[0], "UTF-8")] = URLDecoder.decode(kv[1], "UTF-8")
                }
            }
            if (map.containsKey("model") || map.containsKey("serial") || map.containsKey("type")) {
                return Triple(map["model"] ?: "", map["serial"] ?: "", map["type"] ?: "")
            }
        }

        val parts = payload.split(Regex("\\s+"))
        return when {
            parts.size >= 3 -> Triple(parts[0], parts[1], parts[2])
            parts.size == 2 -> Triple(parts[0], parts[1], "")
            parts.size == 1 -> Triple("", parts[0], "")
            else -> Triple("", "", "")
        }
    }

    private fun handleCancel(reqModel: String, reqSerial: String, reqType: String) {
        val printers = engine.getPrinters()
        val ip = printers.firstOrNull() ?: ""
        if (ip.isEmpty()) {
            engine.logf("Cancel ignored: no printer IP configured")
            return
        }

        val primaryInfo = engine.getPrimaryPrinterInfo()
        var currentModel = primaryInfo.model
        var currentSerial = primaryInfo.serial

        if (currentModel.isEmpty() && currentSerial.isEmpty()) {
            val info = PrinterProtocol.queryPrinterInfo(ip)
            engine.updatePrimaryPrinterInfo(info)
            currentModel = info.model
            currentSerial = info.serial
        }

        if (reqType.isNotEmpty() && !reqType.equals("zpl", ignoreCase = true)) {
            engine.logf("Cancel ignored: type mismatch (event requested \"$reqType\", printer has \"zpl\")")
            return
        }
        if (reqSerial.isNotEmpty() && currentSerial.isNotEmpty() && !reqSerial.equals(currentSerial, ignoreCase = true)) {
            engine.logf("Cancel ignored: serial mismatch (event requested \"$reqSerial\", printer has \"$currentSerial\")")
            return
        }
        if (reqModel.isNotEmpty() && currentModel.isNotEmpty() && !reqModel.equals(currentModel, ignoreCase = true)) {
            engine.logf("Cancel ignored: model mismatch (event requested \"$reqModel\", printer has \"$currentModel\")")
            return
        }

        engine.logf("Executing cancel (model=\"$reqModel\" serial=\"$reqSerial\" type=\"zpl\"): sending ~JP to printer $ip")
        try {
            val startTime = System.currentTimeMillis()
            PrinterProtocol.sendZPL(ip, "~JP")
            val elapsed = System.currentTimeMillis() - startTime
            engine.logf("Successfully sent ~JP to printer $ip in ${elapsed}ms")
            engine.broadcastEvent(
                "cancel",
                JSONObject().apply {
                    put("model", reqModel)
                    put("serial", reqSerial)
                    put("type", "zpl")
                    put("status", "cancelled")
                }
            )
        } catch (e: Exception) {
            engine.logf("Failed to send ~JP to printer $ip: ${e.message}")
        }
    }
}
