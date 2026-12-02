package com.printeragentapp.backend

import com.printeragentapp.config.AgentConfigData
import okhttp3.Call
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

internal class SseConnection(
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
    private var connectTimer: ScheduledFuture<*>? = null
    private var watchdogTimer: ScheduledFuture<*>? = null
    private var handoverTimer: ScheduledFuture<*>? = null
    private var maxAgeTimer: ScheduledFuture<*>? = null

    fun armInitialTimers(
        scheduler: ScheduledExecutorService,
        connectTimeoutMs: Long,
        maxAgeMs: Long,
        onConnectTimeout: (SseConnection) -> Unit,
        onMaxAgeReached: (SseConnection) -> Unit
    ) {
        if (connectTimeoutMs > 0L) {
            connectTimer = scheduler.schedule({ onConnectTimeout(this) }, connectTimeoutMs, TimeUnit.MILLISECONDS)
        }
        if (maxAgeMs > 0L) {
            maxAgeTimer = scheduler.schedule({ onMaxAgeReached(this) }, maxAgeMs, TimeUnit.MILLISECONDS)
        }
    }

    fun clearConnectTimer() {
        connectTimer?.cancel(false)
        connectTimer = null
    }

    fun armWatchdog(
        scheduler: ScheduledExecutorService,
        nowMs: Long,
        watchdogTimeoutMs: Long,
        onOverdue: (SseConnection) -> Unit
    ) {
        if (closed) return
        lastHeartbeatAtMs = nowMs
        watchdogTimer?.cancel(false)
        watchdogTimer = if (watchdogTimeoutMs > 0L) {
            scheduler.schedule({ onOverdue(this) }, watchdogTimeoutMs, TimeUnit.MILLISECONDS)
        } else null
    }

    fun rescheduleWatchdog(
        scheduler: ScheduledExecutorService,
        remainingMs: Long,
        onOverdue: (SseConnection) -> Unit
    ) {
        watchdogTimer?.cancel(false)
        watchdogTimer = scheduler.schedule({ onOverdue(this) }, remainingMs, TimeUnit.MILLISECONDS)
    }

    fun armHandover(
        scheduler: ScheduledExecutorService,
        nowMs: Long,
        maxAgeMs: Long,
        leadMs: Long,
        handoverAgeMs: Long,
        onHandoverDue: (SseConnection) -> Unit
    ) {
        if (closed || handoverStarted || maxAgeMs <= 0L || leadMs <= 0L) return
        handoverTimer?.cancel(false)
        val elapsed = (nowMs - openedAtMs).coerceAtLeast(0L)
        val delay = (handoverAgeMs - elapsed).coerceAtLeast(0L)
        handoverTimer = scheduler.schedule({ onHandoverDue(this) }, delay, TimeUnit.MILLISECONDS)
    }

    fun markHandoverStarted() {
        handoverStarted = true
        handoverTimer?.cancel(false)
        handoverTimer = null
    }

    fun closeAndDetachCall(): Call? {
        closed = true
        connectTimer?.cancel(false); connectTimer = null
        watchdogTimer?.cancel(false); watchdogTimer = null
        handoverTimer?.cancel(false); handoverTimer = null
        maxAgeTimer?.cancel(false); maxAgeTimer = null
        val activeCall = call
        call = null
        return activeCall
    }
}

internal class CrossConnDeduplicator(
    private val windowMs: Long = 2_000L,
    private val maxEntries: Int = 32
) {
    private data class Entry(val connId: Long, val atMs: Long)
    private val recent = LinkedHashMap<String, Entry>()

    fun isDuplicate(connId: Long, eventName: String, rawData: String, nowMs: Long): Boolean {
        if (rawData.isEmpty()) return false
        val iter = recent.entries.iterator()
        while (iter.hasNext()) {
            if (nowMs - iter.next().value.atMs > windowMs) {
                iter.remove()
            }
        }
        val key = "${eventName.lowercase()}:$rawData"
        val existing = recent[key]
        if (existing != null && existing.connId != connId && nowMs - existing.atMs <= windowMs) {
            return true
        }
        recent[key] = Entry(connId = connId, atMs = nowMs)
        if (recent.size > maxEntries) {
            recent.keys.firstOrNull()?.let { recent.remove(it) }
        }
        return false
    }

    fun clear() = recent.clear()
}
