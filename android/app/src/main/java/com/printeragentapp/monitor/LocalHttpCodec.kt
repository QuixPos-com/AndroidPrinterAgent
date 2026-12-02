package com.printeragentapp.monitor

import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.Socket
import java.net.URLDecoder

internal data class LocalHttpRequest(
    val method: String,
    val path: String,
    val queryParams: Map<String, String>,
    val body: String
) {
    val bodyJson: JSONObject? by lazy {
        if (body.isEmpty()) null
        else try { JSONObject(body) } catch (_: Exception) { null }
    }

    fun resolveStringParam(key: String): String {
        val fromQuery = queryParams[key].orEmpty()
        val json = bodyJson
        return if (json != null && json.has(key)) {
            json.optString(key, fromQuery)
        } else {
            fromQuery
        }
    }
}

internal object LocalHttpCodec {

    private const val MAX_BODY_CHARS = 65_536

    fun readRequest(socket: Socket): LocalHttpRequest? {
        val reader = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.UTF_8))
        val requestLine = reader.readLine() ?: return null
        val parts = requestLine.split(" ")
        if (parts.size < 2) return null

        val method = parts[0].uppercase()
        val fullPath = parts[1]
        val queryIdx = fullPath.indexOf('?')
        val path = if (queryIdx != -1) fullPath.substring(0, queryIdx) else fullPath
        val queryStr = if (queryIdx != -1) fullPath.substring(queryIdx + 1) else ""

        var contentLength = 0
        while (true) {
            val header = reader.readLine() ?: break
            if (header.isEmpty()) break
            if (header.lowercase().startsWith("content-length:")) {
                contentLength = header.substringAfter(":").trim().toIntOrNull() ?: 0
            }
        }

        val body = if (contentLength > 0) {
            val buf = CharArray(contentLength.coerceAtMost(MAX_BODY_CHARS))
            var readTotal = 0
            while (readTotal < buf.size) {
                val readCount = reader.read(buf, readTotal, buf.size - readTotal)
                if (readCount == -1) break
                readTotal += readCount
            }
            String(buf, 0, readTotal)
        } else ""

        return LocalHttpRequest(
            method = method,
            path = path,
            queryParams = parseQuery(queryStr),
            body = body
        )
    }

    fun writeJsonResponse(out: OutputStream, status: Int, body: String) {
        val statusText = when (status) {
            200 -> "OK"
            204 -> "No Content"
            400 -> "Bad Request"
            404 -> "Not Found"
            else -> "Server Error"
        }
        val bytes = body.toByteArray(Charsets.UTF_8)
        val headers = buildString {
            append("HTTP/1.1 $status $statusText\r\n")
            append("Content-Type: application/json\r\n")
            append("Access-Control-Allow-Origin: *\r\n")
            append("Access-Control-Allow-Methods: GET, POST, PUT, OPTIONS\r\n")
            append("Access-Control-Allow-Headers: Content-Type, Authorization, agentversion\r\n")
            append("Content-Length: ${bytes.size}\r\n")
            append("Connection: close\r\n\r\n")
        }
        out.write(headers.toByteArray(Charsets.UTF_8))
        if (bytes.isNotEmpty()) {
            out.write(bytes)
        }
        out.flush()
    }

    fun writeSseHeaders(out: OutputStream) {
        val headers = buildString {
            append("HTTP/1.1 200 OK\r\n")
            append("Content-Type: text/event-stream\r\n")
            append("Cache-Control: no-cache\r\n")
            append("Connection: keep-alive\r\n")
            append("Access-Control-Allow-Origin: *\r\n\r\n")
        }
        out.write(headers.toByteArray(Charsets.UTF_8))
        out.flush()
    }

    fun writeSseData(out: OutputStream, jsonMessage: String) {
        out.write("data: $jsonMessage\n\n".toByteArray(Charsets.UTF_8))
        out.flush()
    }

    fun writeSseHeartbeat(out: OutputStream) {
        out.write(": heartbeat\n\n".toByteArray(Charsets.UTF_8))
        out.flush()
    }

    private fun parseQuery(queryStr: String): Map<String, String> {
        if (queryStr.isEmpty()) return emptyMap()
        val map = HashMap<String, String>()
        for (pair in queryStr.split("&")) {
            val kv = pair.split("=", limit = 2)
            if (kv.size == 2) {
                map[URLDecoder.decode(kv[0], "UTF-8")] = URLDecoder.decode(kv[1], "UTF-8")
            }
        }
        return map
    }
}
