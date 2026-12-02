package com.printeragentapp.printer

import com.printeragentapp.model.HostStatus
import com.printeragentapp.model.PrinterInfo
import com.printeragentapp.model.PrinterTarget
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetSocketAddress
import java.net.Socket

object ZplTcpClient {

    private const val FAST_POLL_CMD = "~HQES\r\n"
    private const val FULL_POLL_CMD = "^XA^HH^XZ~HI~HQES! U1 getvar \"device.unique_id\"\r\n"
    private const val PROBE_CMD = "~HI~HQES! U1 getvar \"device.unique_id\"\r\n! U1 getvar \"zpl.label_length\"\r\n"
    private const val HOST_STATUS_CMD = "~HS~HQES"

    fun queryInfo(
        ip: String,
        host: String,
        port: Int,
        useFastPoll: Boolean,
        shouldAbort: () -> Boolean
    ): PrinterInfo? {
        return try {
            Socket().use { socket ->
                socket.tcpNoDelay = true
                socket.connect(InetSocketAddress(host, port), 1800)
                socket.soTimeout = if (useFastPoll) 300 else 500

                val command = if (useFastPoll) FAST_POLL_CMD else FULL_POLL_CMD
                socket.getOutputStream().apply {
                    write(command.toByteArray(Charsets.UTF_8))
                    flush()
                }

                val timeoutMs = if (useFastPoll) 900L else 2500L
                val raw = readUntilComplete(socket, timeoutMs, shouldAbort) { text ->
                    if (useFastPoll) {
                        hasCompleteHqes(text)
                    } else {
                        text.contains("LABEL LENGTH") && hasCompleteHqes(text) && hasQuotedSgdAfterWarnings(text)
                    }
                }

                if (raw.isEmpty()) null else ZplParser.parsePrinterData(ip, raw)
            }
        } catch (_: Exception) {
            null
        }
    }

    fun probe(ip: String): PrinterInfo? {
        return try {
            Socket().use { socket ->
                socket.connect(InetSocketAddress(ip, PrinterTarget.DEFAULT_TCP_PORT), 350)
                socket.soTimeout = 400
                socket.getOutputStream().apply {
                    write(PROBE_CMD.toByteArray(Charsets.UTF_8))
                    flush()
                }

                val raw = readUntilComplete(socket, timeoutMs = 1800L, shouldAbort = { false }) { text ->
                    hasCompleteHqes(text) && hasQuotedSgdAfterWarnings(text)
                }
                if (raw.isBlank()) return null

                val info = ZplParser.parsePrinterData(ip, raw)
                val looksLikeZpl = info.model.isNotEmpty() ||
                    info.serial.isNotEmpty() ||
                    raw.contains("ERRORS:") ||
                    raw.contains("PRINTER STATUS")
                if (looksLikeZpl) info else null
            }
        } catch (_: Exception) {
            null
        }
    }

    fun queryHostStatus(host: String, port: Int): HostStatus {
        Socket().use { socket ->
            socket.connect(InetSocketAddress(host, port), 5000)
            socket.soTimeout = 5000
            socket.getOutputStream().apply {
                write(HOST_STATUS_CMD.toByteArray(Charsets.UTF_8))
                flush()
            }

            val reader = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.UTF_8))
            val sb = StringBuilder()
            val buf = CharArray(1024)
            val deadline = System.currentTimeMillis() + 3000L

            while (System.currentTimeMillis() < deadline) {
                val n = try { reader.read(buf) } catch (_: Exception) { -1 }
                if (n <= 0) break
                sb.append(buf, 0, n)
                if (sb.toString().split(",").size >= 12) break
            }

            val raw = sb.toString()
            if (raw.isBlank()) throw IllegalStateException("empty status response")
            return ZplParser.parseHostStatus(raw)
        }
    }

    fun sendRaw(host: String, port: Int, payload: String) {
        Socket().use { socket ->
            socket.tcpNoDelay = true
            socket.connect(InetSocketAddress(host, port), 4000)
            socket.soTimeout = 10_000
            socket.getOutputStream().apply {
                write(payload.toByteArray(Charsets.UTF_8))
                flush()
            }
        }
    }

    private fun readUntilComplete(
        socket: Socket,
        timeoutMs: Long,
        shouldAbort: () -> Boolean,
        isComplete: (String) -> Boolean
    ): String {
        val received = StringBuilder()
        val buf = ByteArray(4096)
        val input = socket.getInputStream()
        val deadline = System.currentTimeMillis() + timeoutMs

        while (System.currentTimeMillis() < deadline && !shouldAbort()) {
            val readCount = try {
                input.read(buf)
            } catch (_: Exception) {
                break
            }
            if (readCount <= 0) break
            received.append(String(buf, 0, readCount, Charsets.UTF_8))
            if (isComplete(received.toString())) break
        }
        return received.toString()
    }

    private fun hasCompleteHqes(text: String): Boolean {
        val warningsIdx = text.indexOf("WARNINGS:")
        return warningsIdx != -1 && text.substring(warningsIdx).contains("\u0003")
    }

    private fun hasQuotedSgdAfterWarnings(text: String): Boolean {
        val warningsIdx = text.indexOf("WARNINGS:")
        return warningsIdx != -1 && text.substring(warningsIdx).count { it == '"' } >= 2
    }
}
