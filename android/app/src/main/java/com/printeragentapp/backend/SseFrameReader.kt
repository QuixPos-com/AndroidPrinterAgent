package com.printeragentapp.backend

import com.printeragentapp.config.AgentConfigData
import com.printeragentapp.config.AgentConfigStore
import com.printeragentapp.model.SseEvent
import okhttp3.Request
import java.io.BufferedReader
import java.io.InputStream
import java.io.InputStreamReader
import java.net.URLEncoder

internal class UnauthorizedSseException(message: String) : Exception(message)

internal object SseFrameReader {

    fun buildStreamRequest(
        cfg: AgentConfigData,
        initialLastEventId: String
    ): Pair<String, Request> {
        val base = cfg.endpoint("/events")
        val sep = if (base.contains("?")) "&" else "?"
        val encodedToken = URLEncoder.encode(cfg.token, "UTF-8")
        val fullUrl = "${base}${sep}token=$encodedToken&agentversion=${AgentConfigStore.AGENT_VERSION}"

        val builder = Request.Builder()
            .url(fullUrl)
            .get()
            .header("Authorization", "Bearer ${cfg.token}")
            .header("agentversion", AgentConfigStore.AGENT_VERSION)
            .header("Accept", "text/event-stream")
            .header("Cache-Control", "no-cache")

        if (initialLastEventId.isNotEmpty()) {
            builder.header("Last-Event-ID", initialLastEventId)
        }

        return Pair(base, builder.build())
    }

    fun readStream(
        inputStream: InputStream,
        shouldContinue: () -> Boolean,
        onFrame: (SseEvent) -> Unit
    ) {
        val reader = BufferedReader(InputStreamReader(inputStream, Charsets.UTF_8), 1024)
        var eventId = ""
        var eventType = ""
        val dataLines = ArrayList<String>()

        while (shouldContinue()) {
            val rawLine = reader.readLine() ?: break
            val line = rawLine.trimEnd('\r', '\n')

            when {
                line.isEmpty() -> {
                    if (dataLines.isNotEmpty() || eventType.isNotEmpty()) {
                        onFrame(
                            SseEvent(
                                id = eventId,
                                event = eventType,
                                data = dataLines.joinToString("\n")
                            )
                        )
                    }
                    eventId = ""
                    eventType = ""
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
                        "id" -> eventId = value
                        "event" -> eventType = value
                    }
                }
            }
        }
    }
}
