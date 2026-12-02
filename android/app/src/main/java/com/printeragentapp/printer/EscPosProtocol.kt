package com.printeragentapp.printer

import com.printeragentapp.model.PrinterErrors
import com.printeragentapp.model.PrinterInfo
import com.printeragentapp.model.PrinterTarget
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

data class EscPosQueryResult(
    val info: PrinterInfo?,
    val connected: Boolean
)

object EscPosProtocol {

    // ESC/POS GS I commands: 66 = Manufacturer, 67 = Printer Name/Model, 68 = Serial ID
    private val IDENTIFY_CMD = byteArrayOf(
        0x1D.toByte(), 0x49.toByte(), 66.toByte(),
        0x1D.toByte(), 0x49.toByte(), 67.toByte(),
        0x1D.toByte(), 0x49.toByte(), 68.toByte()
    )

    private val KNOWN_MAKERS = setOf("EPSON", "STAR", "CITIZEN")
    private val BASE64_REGEX = Regex("^[A-Za-z0-9+/]+={0,2}$")

    /**
     * Decodes an ESC/POS job payload into raw bytes for transmission over TCP 9100.
     * Backend `/api/escposjob` stores canonical base64 so binary bytes (0x00, cuts, QR, raster,
     * drawer kicks, codepages) survive JSON transport intact; raw ESC/POS strings containing
     * ESC (0x1B) or GS (0x1D) control bytes are also supported for direct/local jobs.
     */
    @OptIn(ExperimentalEncodingApi::class)
    fun decodePayload(raw: String): ByteArray {
        if (raw.isEmpty()) return ByteArray(0)
        if (raw.indexOf('\u001b') >= 0 || raw.indexOf('\u001d') >= 0) {
            return raw.toByteArray(Charsets.UTF_8)
        }
        val cleaned = raw.filterNot { it.isWhitespace() }
        if (cleaned.isNotEmpty() && cleaned.length % 4 == 0 && BASE64_REGEX.matches(cleaned)) {
            try {
                val decoded = Base64.decode(cleaned)
                if (decoded.isNotEmpty()) return decoded
            } catch (_: IllegalArgumentException) {
            }
        }
        return raw.toByteArray(Charsets.UTF_8)
    }

    fun sendRaw(host: String, port: Int, payload: ByteArray) {
        Socket().use { socket ->
            socket.tcpNoDelay = true
            socket.connect(InetSocketAddress(host, port), 4000)
            socket.soTimeout = 10_000
            socket.getOutputStream().apply {
                write(payload)
                flush()
            }
        }
    }

    fun queryInternal(
        target: String,
        connectTimeoutMs: Int = 1000,
        readTimeoutMs: Int = 500
    ): EscPosQueryResult {
        val (host, port) = PrinterTarget.parseHostPort(target)
        var connected = false
        return try {
            Socket().use { socket ->
                socket.tcpNoDelay = true
                socket.connect(InetSocketAddress(host, port), connectTimeoutMs)
                connected = true
                socket.soTimeout = readTimeoutMs.coerceAtMost(500)

                socket.getOutputStream().apply {
                    write(IDENTIFY_CMD)
                    flush()
                }

                val rawBytes = readIdentityBytes(socket, readTimeoutMs)
                val chunks = parseChunks(rawBytes)
                if (chunks.isNotEmpty()) {
                    EscPosQueryResult(info = buildPrinterInfo(target, chunks), connected = true)
                } else {
                    EscPosQueryResult(info = null, connected = true)
                }
            }
        } catch (_: Exception) {
            EscPosQueryResult(info = null, connected = connected)
        }
    }

    fun query(
        target: String,
        connectTimeoutMs: Int = 1000,
        readTimeoutMs: Int = 500
    ): PrinterInfo? = queryInternal(target, connectTimeoutMs, readTimeoutMs).info

    fun probe(target: String): PrinterInfo? = query(target, connectTimeoutMs = 350, readTimeoutMs = 500)

    fun parseChunks(bytes: ByteArray): List<String> {
        val chunks = ArrayList<String>()
        var inString = false
        val sb = StringBuilder()

        for (b in bytes) {
            val ub = b.toInt() and 0xFF
            when {
                ub == 0x5F && !inString -> {
                    inString = true
                    sb.setLength(0)
                }
                ub == 0x00 && inString -> {
                    inString = false
                    val chunk = sb.toString().trim()
                    if (chunk.isNotEmpty()) {
                        chunks.add(chunk)
                    }
                }
                inString && ub in 0x20..0x7E -> {
                    sb.append(ub.toChar())
                }
            }
        }
        return chunks
    }

    fun buildPrinterInfo(ip: String, chunks: List<String>): PrinterInfo {
        var maker = ""
        var model = ""
        var serial = ""

        when (chunks.size) {
            0 -> Unit
            1 -> model = chunks[0]
            2 -> {
                val first = chunks[0]
                val second = chunks[1]
                if (KNOWN_MAKERS.any { it.equals(first, ignoreCase = true) }) {
                    maker = first
                    model = second
                } else {
                    model = first
                    serial = second
                }
            }
            else -> {
                maker = chunks[0]
                model = chunks[1]
                serial = chunks[2]
            }
        }

        val fullModel = if (maker.isNotEmpty() && !model.contains(maker, ignoreCase = true)) {
            "$maker $model"
        } else {
            model.ifEmpty { maker.ifEmpty { "ESC/POS Printer" } }
        }

        return PrinterInfo(
            ip = ip,
            serial = serial,
            model = fullModel,
            type = "escpos",
            labelLength = null,
            errors = PrinterErrors(unreachable = false),
            ready = true,
            status = "online"
        )
    }

    private fun readIdentityBytes(socket: Socket, readTimeoutMs: Int): ByteArray {
        val collected = ArrayList<Byte>()
        val buffer = ByteArray(1024)
        val deadline = System.currentTimeMillis() + readTimeoutMs.toLong()
        val input = socket.getInputStream()

        while (System.currentTimeMillis() < deadline) {
            val readCount = try {
                input.read(buffer)
            } catch (_: SocketTimeoutException) {
                if (collected.isNotEmpty()) break else continue
            } catch (_: Exception) {
                break
            }

            if (readCount <= 0) break
            for (i in 0 until readCount) {
                collected.add(buffer[i])
            }
            if (collected.count { it == 0x00.toByte() } >= 3) {
                break
            }
        }
        return collected.toByteArray()
    }
}
