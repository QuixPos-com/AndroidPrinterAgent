package com.printeragentapp.model

import org.json.JSONObject

data class PrinterErrors(
    val headOpen: Boolean = false,
    val pause: Boolean = false,
    val other: Boolean = false,
    val unreachable: Boolean = false
) {
    fun toFaultDescription(): String = when {
        headOpen -> "head open"
        pause -> "paused"
        other -> "printer error"
        unreachable -> "unreachable"
        else -> ""
    }

    fun toJson(): JSONObject = JSONObject().apply {
        put("headOpen", headOpen)
        put("pause", pause)
        put("other", other)
        put("unreachable", unreachable)
    }
}

fun normalizePrinterType(raw: String?): String {
    val cleaned = raw?.trim()?.lowercase().orEmpty()
    return when (cleaned) {
        "esc/pos", "esc-pos", "epos" -> "escpos"
        "zpl2", "zplii" -> "zpl"
        else -> cleaned
    }
}

data class PrinterInfo(
    val ip: String,
    val serial: String = "",
    val model: String = "",
    val type: String = "zpl",
    val labelLength: Int? = null,
    val errors: PrinterErrors = PrinterErrors(),
    val ready: Boolean = false,
    val status: String = "unpolled",
    val agentPrinterId: Int = 0
) {
    val hasIdentity: Boolean
        get() = serial.isNotBlank() || model.isNotBlank()

    val isPolled: Boolean
        get() = status != "unpolled" && status != "connecting"

    fun toJson(): JSONObject = JSONObject().apply {
        put("ip", ip)
        put("serial", serial)
        put("model", model)
        put("type", type)
        put("labelLength", labelLength ?: JSONObject.NULL)
        put("errors", errors.toJson())
        put("ready", ready)
        put("status", status)
        if (agentPrinterId > 0) {
            put("agentprinterId", agentPrinterId)
        }
    }

    fun toUpstreamJson(): JSONObject = JSONObject().apply {
        put("serial", serial)
        put("model", model)
        put("type", type.ifEmpty { "zpl" })
        put("labelLength", labelLength ?: JSONObject.NULL)
        put("errors", errors.toJson())
    }

    companion object {
        fun offline(ip: String, type: String = "zpl"): PrinterInfo = PrinterInfo(
            ip = ip,
            type = type,
            status = "offline",
            ready = false,
            errors = PrinterErrors(unreachable = true)
        )

        fun printing(
            ip: String,
            model: String = "",
            serial: String = "",
            labelLength: Int? = null,
            type: String = "zpl"
        ): PrinterInfo = PrinterInfo(
            ip = ip,
            model = model,
            serial = serial,
            labelLength = labelLength,
            type = type,
            status = "printing",
            ready = true
        )
    }
}

data class HostStatus(
    val paperOut: Boolean = false,
    val paused: Boolean = false,
    val headUp: Boolean = false,
    val ribbonOut: Boolean = false,
    val formatsInBuffer: Int = 0,
    val labelsRemaining: Int = 0,
    val printingFormat: Boolean = false
) {
    fun busy(): Boolean = formatsInBuffer > 0 || labelsRemaining > 0 || printingFormat

    fun fault(): String = when {
        paperOut -> "paper out"
        headUp -> "head open"
        ribbonOut -> "ribbon out"
        paused -> "paused"
        else -> ""
    }
}

object PrinterTarget {
    const val DEFAULT_TCP_PORT = 9100

    fun isValid(target: String): Boolean {
        val clean = target.trim()
        if (clean.isEmpty()) return false
        if (isBluetooth(clean)) return true
        val lower = clean.lowercase()
        if (lower == "usb" || lower.startsWith("usb:")) return true

        val parts = clean.split(".")
        if (parts.size == 4 && parts.all { it.toIntOrNull() in 0..255 }) {
            return true
        }
        return clean.none { it.isWhitespace() }
    }

    fun isBluetooth(target: String): Boolean {
        val clean = target.trim().lowercase()
        if (clean.isEmpty()) return false
        if (clean == "ble" || clean == "bluetooth" || clean == "auto") return true
        if (
            clean.startsWith("ble://") || clean.startsWith("ble:") ||
            clean.startsWith("bt://") || clean.startsWith("bt:")
        ) {
            return true
        }
        if (isMacAddress(clean)) return true
        if (clean.length == 12 && isHexString(clean)) return true
        return false
    }

    fun parseHostPort(target: String, defaultPort: Int = DEFAULT_TCP_PORT): Pair<String, Int> {
        val trimmed = target.trim()
        val lower = trimmed.lowercase()
        val colonIdx = trimmed.lastIndexOf(':')
        if (colonIdx > 0 && !lower.startsWith("ble") && !lower.startsWith("bt") && !lower.startsWith("usb")) {
            val host = trimmed.substring(0, colonIdx)
            val port = trimmed.substring(colonIdx + 1).toIntOrNull() ?: defaultPort
            return Pair(host, port)
        }
        return Pair(trimmed, defaultPort)
    }

    fun stripBluetoothPrefix(target: String): String {
        var s = target.trim()
        val lower = s.lowercase()
        when {
            lower.startsWith("ble://") -> s = s.substring(6)
            lower.startsWith("ble:") -> s = s.substring(4)
            lower.startsWith("bt://") -> s = s.substring(5)
            lower.startsWith("bt:") -> s = s.substring(3)
        }
        return s.trim()
    }

    fun isMacAddress(raw: String): Boolean {
        val s = stripBluetoothPrefix(raw).replace('-', ':').uppercase()
        val parts = s.split(":")
        if (parts.size != 6) return false
        return parts.all { it.length == 2 && isHexString(it) }
    }

    fun normalizeMac(raw: String): String? {
        val clean = stripBluetoothPrefix(raw)
        val withColons = clean.replace('-', ':').uppercase()
        if (isMacAddress(withColons)) {
            return withColons
        }
        if (clean.length == 12 && isHexString(clean)) {
            return (0 until 6).joinToString(":") { i ->
                clean.substring(i * 2, i * 2 + 2).uppercase()
            }
        }
        return null
    }

    fun isHexString(s: String): Boolean {
        if (s.isEmpty()) return false
        return s.all { c -> (c in '0'..'9') || (c in 'a'..'f') || (c in 'A'..'F') }
    }
}
