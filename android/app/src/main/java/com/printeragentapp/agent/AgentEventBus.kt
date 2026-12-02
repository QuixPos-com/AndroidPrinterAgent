package com.printeragentapp.agent

import android.util.Log
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.CopyOnWriteArrayList

interface AgentListener {
    fun onLog(line: String)
    fun onStateChanged(snapshot: JSONObject)
    fun onEvent(type: String, data: Any?)
}

object AgentTimestamps {
    fun logNow(): String {
        val sdf = SimpleDateFormat("yyyy/MM/dd HH:mm:ss", Locale.US)
        return sdf.format(Date())
    }

    fun isoUtcNow(): String {
        val sdf = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }
        return sdf.format(Date())
    }
}

internal class AgentEventBus(private val maxLogEntries: Int = 1000) {

    private val logs = ArrayDeque<String>(maxLogEntries)
    private val listeners = CopyOnWriteArrayList<AgentListener>()

    fun addListener(listener: AgentListener) {
        listeners.addIfAbsent(listener)
    }

    fun removeListener(listener: AgentListener) {
        listeners.remove(listener)
    }

    fun log(msg: String) {
        val line = "${AgentTimestamps.logNow()} $msg"
        println(line)
        Log.i("ZebraAgent", msg)

        synchronized(logs) {
            if (logs.size >= maxLogEntries) {
                logs.removeFirst()
            }
            logs.addLast(line)
        }

        for (listener in listeners) {
            try {
                listener.onLog(line)
            } catch (_: Exception) {
            }
        }
    }

    fun getLogs(): List<String> = synchronized(logs) { logs.toList() }

    fun clearLogs() = synchronized(logs) { logs.clear() }

    fun emitEvent(
        type: String,
        data: Any?,
        snapshotProvider: () -> JSONObject,
        onMonitorBroadcast: ((String, Any?) -> Unit)? = null
    ) {
        onMonitorBroadcast?.invoke(type, data)
        val snapshot = snapshotProvider()
        for (listener in listeners) {
            try {
                listener.onEvent(type, data)
                listener.onStateChanged(snapshot)
            } catch (_: Exception) {
            }
        }
    }

    fun emitStateChanged(snapshotProvider: () -> JSONObject) {
        val snapshot = snapshotProvider()
        for (listener in listeners) {
            try {
                listener.onStateChanged(snapshot)
            } catch (_: Exception) {
            }
        }
    }
}
