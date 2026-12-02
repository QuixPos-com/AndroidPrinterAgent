package com.printeragentapp.printer

import com.printeragentapp.model.HostStatus
import com.printeragentapp.model.PrinterErrors
import com.printeragentapp.model.PrinterInfo

object ZplParser {

    private const val ERROR_MASK_HEAD_OPEN = 0x04UL
    private const val ERROR_MASK_PAUSED = 0x10000UL
    private val KNOWN_ERROR_MASK = ERROR_MASK_HEAD_OPEN or ERROR_MASK_PAUSED

    private val ZEBRA_MODEL_PREFIXES = listOf("ZD", "ZQ", "ZT", "GK", "GX", "QL", "iMZ")
    private val OPEN_QUOTED_REGEX = Regex("\"open\"", RegexOption.IGNORE_CASE)
    private val OK_QUOTED_REGEX = Regex("\"ok\"", RegexOption.IGNORE_CASE)
    private val PAUSE_ON_REGEX = Regex("\"(yes|on)\"", RegexOption.IGNORE_CASE)
    private val WHITESPACE_REGEX = Regex("\\s+")

    private data class ErrorAccumulator(
        var errorsParsed: Boolean = false,
        var hasError: Boolean = false,
        var headOpen: Boolean = false,
        var pause: Boolean = false,
        var other: Boolean = false
    )

    fun isValidModelName(name: String?): Boolean {
        if (name.isNullOrBlank()) return false
        val clean = name.trim().removeSurrounding("\"").trim()
        if (clean.length !in 2..50) return false
        if (!clean.any { it.isLetter() }) return false
        return !clean.equals("unbekannt", ignoreCase = true) &&
            !clean.equals("unknown", ignoreCase = true) &&
            !clean.equals("Zebra BLE Printer", ignoreCase = true)
    }

    fun parsePrinterData(ip: String, data: String): PrinterInfo {
        val normalized = normalizeNewlines(data)
        val lines = normalized.split("\n")

        var serial = extractSgdSerial(normalized)
        val (hiModel, hiSerial) = extractHostIdModelAndSerial(data)
        var model = hiModel
        if (serial.isEmpty()) serial = hiSerial

        if (model.isEmpty()) model = extractSgdProductName(normalized)
        val labelLength = extractLabelLength(lines, normalized)
        if (serial.isEmpty()) serial = extractHhSerial(lines)
        if (model.isEmpty()) model = extractHhModel(lines)

        val hasIdentity = serial.isNotEmpty() || model.isNotEmpty() || labelLength != null
        val errState = parseErrors(lines, normalized, hasIdentity)
        val (ready, status) = resolveReadinessAndStatus(errState)

        return PrinterInfo(
            ip = ip,
            serial = serial,
            model = model,
            type = "zpl",
            labelLength = labelLength,
            errors = PrinterErrors(
                headOpen = errState.headOpen,
                pause = errState.pause,
                other = errState.other,
                unreachable = false
            ),
            ready = ready,
            status = status
        )
    }

    fun parseHostStatus(data: String): HostStatus {
        val lines = normalizeNewlines(data)
            .split("\n")
            .map { trimFrameControlChars(it) }

        var status = parseHsFramePair(lines) ?: HostStatus()
        status = applyHqesErrorsToHostStatus(lines, status)

        if (OPEN_QUOTED_REGEX.containsMatchIn(data) || data.contains("head.latch: open", ignoreCase = true)) {
            status = status.copy(headUp = true)
        }
        if (PAUSE_ON_REGEX.containsMatchIn(data)) {
            status = status.copy(paused = true)
        }

        return status
    }

    private fun normalizeNewlines(raw: String): String {
        return raw.replace("\r\n", "\n").replace("\r", "\n")
    }

    private fun trimFrameControlChars(raw: String): String {
        return raw.trim { c -> c == '\u0002' || c == '\u0003' || c == '\r' || c == '\n' || c == ' ' }
    }

    private fun extractSgdSerial(normalized: String): String {
        for (chunk in normalized.split("\"")) {
            val candidate = chunk.trim()
            if (candidate.length in 6..24 && !candidate.contains(" ") && !candidate.contains("device.")) {
                return candidate
            }
        }
        return ""
    }

    private fun extractHostIdModelAndSerial(data: String): Pair<String, String> {
        var model = ""
        var serial = ""
        val tokens = data.split('\u0002', '\u0003', '\r', '\n')

        for (rawToken in tokens) {
            val token = rawToken.trim()
            if (!token.contains(",") || token.contains("ERRORS:") || token.contains("WARNINGS:")) {
                continue
            }
            val parts = token.split(",")
            val isNumericStatusLine = parts.size >= 5 &&
                parts[0].trim().all { it.isDigit() } &&
                parts[1].trim().all { it.isDigit() }
            if (isNumericStatusLine) continue

            if (parts.isNotEmpty() && model.isEmpty()) {
                var candidate = parts[0].trim().removeSurrounding("\"").trim()
                val quoteIdx = candidate.lastIndexOf('"')
                if (quoteIdx != -1) {
                    candidate = candidate.substring(quoteIdx + 1).trim()
                }
                if (isValidModelName(candidate)) {
                    model = candidate
                }
            }

            if (parts.size >= 7 && serial.isEmpty()) {
                val candidate = parts[6].trim().removePrefix("+")
                val upper = candidate.uppercase()
                val isMemoryToken = upper.endsWith("KB") || upper.endsWith("MB") || upper == "NONE"
                if (!isMemoryToken && candidate.length in 6..24) {
                    serial = candidate
                }
            }
        }
        return Pair(model, serial)
    }

    private fun extractSgdProductName(normalized: String): String {
        for (chunk in normalized.split("\"")) {
            val candidate = chunk.trim()
            if (!isValidModelName(candidate)) continue
            if (candidate.contains("device.") || candidate.contains("zpl.") || candidate.contains("head.")) continue

            val matchesZebraFamily = ZEBRA_MODEL_PREFIXES.any { candidate.startsWith(it, ignoreCase = true) } ||
                candidate.contains("ZTC", ignoreCase = true) ||
                candidate.contains("Zebra", ignoreCase = true)
            if (matchesZebraFamily) {
                return candidate
            }
        }
        return ""
    }

    private fun extractLabelLength(lines: List<String>, normalized: String): Int? {
        for (line in lines) {
            if (line.contains("LABEL LENGTH")) {
                val firstToken = line.trim().split(WHITESPACE_REGEX).firstOrNull()
                val parsed = firstToken?.toIntOrNull()
                if (parsed != null) return parsed
            }
        }
        for (chunk in normalized.split("\"")) {
            val parsed = chunk.trim().toIntOrNull()
            if (parsed != null && parsed in 1..99999) {
                return parsed
            }
        }
        return null
    }

    private fun extractHhSerial(lines: List<String>): String {
        for (line in lines) {
            val trimmed = line.trim()
            val upper = trimmed.uppercase()
            if (upper.endsWith("SERIAL NUMBER")) {
                val parts = trimmed.split(WHITESPACE_REGEX)
                if (parts.size >= 3) {
                    return parts[0].removePrefix("+")
                }
            } else if (upper.startsWith("SERIAL NUMBER")) {
                val colonIdx = trimmed.indexOf(':')
                if (colonIdx != -1) {
                    return trimmed.substring(colonIdx + 1).trim().removePrefix("+")
                }
                val parts = trimmed.split(WHITESPACE_REGEX)
                if (parts.size >= 3) {
                    return parts[2].removePrefix("+")
                }
            }
        }
        return ""
    }

    private fun extractHhModel(lines: List<String>): String {
        for (line in lines) {
            val trimmed = line.trim()
            val upper = trimmed.uppercase()
            if (!upper.contains("MODEL") || upper.contains("CLIENTMODEL")) continue

            if (trimmed.contains(":")) {
                val candidate = trimmed.substringAfter(":").trim()
                if (isValidModelName(candidate)) return candidate
            }

            val parts = trimmed.split(WHITESPACE_REGEX)
            val modelIdx = parts.indexOfFirst { it.equals("MODEL", ignoreCase = true) }
            if (modelIdx > 0) {
                val candidate = parts.subList(0, modelIdx).joinToString(" ")
                if (isValidModelName(candidate)) return candidate
            }
        }

        for (line in lines) {
            val trimmed = line.trim()
            if ((trimmed.startsWith("ZTC ") || trimmed.startsWith("Zebra ")) && isValidModelName(trimmed)) {
                return trimmed
            }
        }
        return ""
    }

    private fun parseErrors(lines: List<String>, normalized: String, hasIdentity: Boolean): ErrorAccumulator {
        val acc = ErrorAccumulator()
        applyHqesErrors(lines, acc)
        applyHsErrors(lines, acc)
        applySgdErrors(normalized, acc)

        if (!acc.errorsParsed && hasIdentity) {
            acc.errorsParsed = true
            acc.hasError = false
        }
        return acc
    }

    private fun applyHqesErrors(lines: List<String>, acc: ErrorAccumulator) {
        for (line in lines) {
            if (!line.contains("ERRORS:")) continue
            val parts = line.trim().split(WHITESPACE_REGEX)
            if (parts.size < 2) continue

            var combinedMask = 0UL
            var parsedGroups = 0

            for (i in 1 until parts.size) {
                val clean = trimFrameControlChars(parts[i])
                if (clean.length == 8) {
                    val value = clean.toULongOrNull(16)
                    if (value != null) {
                        combinedMask = combinedMask or value
                        parsedGroups++
                    }
                }
            }

            if (parsedGroups == 0) {
                val fallback = trimFrameControlChars(parts.last()).toULongOrNull(16)
                if (fallback != null) {
                    combinedMask = fallback
                    parsedGroups = 1
                }
            }

            if (parsedGroups > 0) {
                acc.errorsParsed = true
                if (combinedMask != 0UL) {
                    acc.hasError = true
                    if ((combinedMask and ERROR_MASK_HEAD_OPEN) != 0UL) acc.headOpen = true
                    if ((combinedMask and ERROR_MASK_PAUSED) != 0UL) acc.pause = true
                    if ((combinedMask and KNOWN_ERROR_MASK.inv()) != 0UL) acc.other = true
                }
            }
        }
    }

    private fun applyHsErrors(lines: List<String>, acc: ErrorAccumulator) {
        val hsTokens = lines.map { trimFrameControlChars(it) }
        val status = parseHsFramePair(hsTokens) ?: return
        acc.errorsParsed = true
        if (status.paperOut || status.ribbonOut) {
            acc.other = true
            acc.hasError = true
        }
        if (status.paused) {
            acc.pause = true
            acc.hasError = true
        }
        if (status.headUp) {
            acc.headOpen = true
            acc.hasError = true
        }
    }

    private fun applySgdErrors(normalized: String, acc: ErrorAccumulator) {
        if (OPEN_QUOTED_REGEX.containsMatchIn(normalized) || normalized.contains("head.latch: open", ignoreCase = true)) {
            acc.headOpen = true
            acc.hasError = true
            acc.errorsParsed = true
        } else if (OK_QUOTED_REGEX.containsMatchIn(normalized) || normalized.contains("head.latch: ok", ignoreCase = true)) {
            if (!acc.errorsParsed) {
                acc.errorsParsed = true
            }
        }

        if (PAUSE_ON_REGEX.containsMatchIn(normalized)) {
            acc.pause = true
            acc.hasError = true
            acc.errorsParsed = true
        }
    }

    private fun resolveReadinessAndStatus(acc: ErrorAccumulator): Pair<Boolean, String> {
        if (!acc.errorsParsed) {
            acc.other = true
            return Pair(false, "unknown")
        }
        if (acc.hasError) {
            val status = when {
                acc.headOpen -> "headOpen"
                acc.pause -> "pause"
                else -> "error"
            }
            return Pair(false, status)
        }
        return Pair(true, "online")
    }

    private fun parseHsFramePair(trimmedLines: List<String>): HostStatus? {
        for (i in 0 until trimmedLines.size - 1) {
            val f1 = trimmedLines[i].split(",")
            val f2 = trimmedLines[i + 1].split(",")
            val isValidPair = f1.size >= 5 &&
                f2.size >= 10 &&
                f1[0].isNotEmpty() && f1[0].all { it.isDigit() } &&
                f2[0].isNotEmpty() && f2[0].all { it.isDigit() }
            if (isValidPair) {
                return HostStatus(
                    paperOut = f1[1].trim() == "1",
                    paused = f1[2].trim() == "1",
                    formatsInBuffer = f1[4].trim().toIntOrNull() ?: 0,
                    headUp = f2[2].trim() == "1",
                    ribbonOut = f2[3].trim() == "1",
                    labelsRemaining = f2[8].trim().toIntOrNull() ?: 0,
                    printingFormat = f2[9].trim() == "1"
                )
            }
        }
        return null
    }

    private fun applyHqesErrorsToHostStatus(trimmedLines: List<String>, base: HostStatus): HostStatus {
        var paperOut = base.paperOut
        var paused = base.paused
        var headUp = base.headUp

        for (line in trimmedLines) {
            if (!line.contains("ERRORS:")) continue
            val parts = line.split(WHITESPACE_REGEX)
            for (part in parts.drop(1)) {
                val mask = trimFrameControlChars(part).toULongOrNull(16) ?: continue
                if (mask != 0UL) {
                    if ((mask and ERROR_MASK_HEAD_OPEN) != 0UL) headUp = true
                    if ((mask and ERROR_MASK_PAUSED) != 0UL) paused = true
                    if ((mask and KNOWN_ERROR_MASK.inv()) != 0UL) paperOut = true
                }
            }
        }

        return base.copy(paperOut = paperOut, paused = paused, headUp = headUp)
    }
}
