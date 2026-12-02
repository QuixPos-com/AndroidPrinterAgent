package com.printeragentapp.backend

import com.printeragentapp.agent.AgentEngine
import com.printeragentapp.model.CancelCommand
import com.printeragentapp.model.PrintJob
import com.printeragentapp.model.SseEvent
import com.printeragentapp.model.normalizePrinterType
import com.printeragentapp.printer.PrinterManager
import org.json.JSONObject
import java.net.URLDecoder

internal class SseEventDispatcher(private val engine: AgentEngine) {

    private val whitespaceRegex = Regex("\\s+")

    fun dispatch(ev: SseEvent, nextLocalSeq: () -> Int) {
        parseCancelCommand(ev)?.let { cmd ->
            engine.logf("Backend SSE event: cancel (model=\"${cmd.model}\" serial=\"${cmd.serial}\" type=\"${cmd.type}\")")
            Thread { executeCancel(cmd) }.start()
            return
        }

        parseJobEvent(ev)?.let { jobJson ->
            handleJobAction(jobJson)
            return
        }

        val trimmed = ev.data.trim()
        if (trimmed.isEmpty()) return

        val spaceIdx = trimmed.indexOf(' ')
        val command = if (spaceIdx != -1) trimmed.substring(0, spaceIdx) else trimmed
        val argument = if (spaceIdx != -1) trimmed.substring(spaceIdx + 1) else ""

        if (command.equals("print", ignoreCase = true)) {
            val jobId = ev.id.ifEmpty {
                "local-${System.currentTimeMillis() / 1000}-${nextLocalSeq()}"
            }
            engine.enqueueJob(PrintJob(id = jobId, zpl = argument))
            return
        }

        engine.logf("unknown message: ${ev.data.take(80)}")
    }

    private fun handleJobAction(jobJson: JSONObject) {
        val action = jobJson.optCleanString("action")
        val jobId = jobJson.optInt("jobId", 0)
        val agentPrinterId = jobJson.optInt("agentprinterId", 0)
        val jobType = normalizePrinterType(jobJson.optCleanString("type"))
        val printerType = normalizePrinterType(jobJson.optCleanString("printerType"))
        val printerModel = jobJson.optCleanString("printerModel")
        val printerSerial = jobJson.optCleanString("printerSerial")

        when {
            action.equals("cancelled", ignoreCase = true) -> {
                engine.logf("Backend SSE event: job cancelled (jobId=$jobId agentprinterId=$agentPrinterId)")
                engine.cancelJob(jobId)
            }
            action.equals("created", ignoreCase = true) -> {
                val inlineData = jobJson.optRawPayload("data").ifEmpty { jobJson.optRawPayload("zpl") }
                engine.logf(
                    "Backend SSE event: job created (jobId=$jobId agentprinterId=$agentPrinterId " +
                        "type=\"$jobType\" serial=\"$printerSerial\" model=\"$printerModel\")"
                )
                engine.handleJobCreated(
                    jobId = jobId,
                    agentPrinterId = agentPrinterId,
                    jobType = jobType,
                    printerType = printerType,
                    printerModel = printerModel,
                    printerSerial = printerSerial,
                    data = inlineData
                )
            }
        }
    }

    internal fun parseJobEvent(ev: SseEvent): JSONObject? {
        val isJobEvent = ev.event.equals("job", ignoreCase = true) ||
            ev.event.equals("printerjob", ignoreCase = true)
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

    internal fun parseCancelCommand(ev: SseEvent): CancelCommand? {
        val isCancelEvent = ev.event.equals("cancel", ignoreCase = true)
        val trimmed = ev.data.trim()
        if (!isCancelEvent && !trimmed.lowercase().startsWith("cancel")) {
            return null
        }

        val payload = if (trimmed.lowercase().startsWith("cancel")) {
            trimmed.substring(6).trim()
        } else {
            trimmed
        }
        if (payload.isEmpty()) return CancelCommand()

        tryParseCancelJson(payload)?.let { return it }
        tryParseCancelQueryParams(payload)?.let { return it }
        return parseCancelTokens(payload)
    }

    private fun tryParseCancelJson(payload: String): CancelCommand? {
        return try {
            val obj = JSONObject(payload)
            val agentPrinterId = obj.optInt("agentprinterId", obj.optInt("agentPrinterId", 0))
            val model = obj.optCleanString("model")
                .ifEmpty { obj.optCleanString("clientmodel") }
                .ifEmpty { obj.optCleanString("printerModel") }
            val serial = obj.optCleanString("serial")
                .ifEmpty { obj.optCleanString("clientserial") }
                .ifEmpty { obj.optCleanString("printerSerial") }
            val type = obj.optCleanString("type")
                .ifEmpty { obj.optCleanString("clienttype") }
                .ifEmpty { obj.optCleanString("printerType") }
            CancelCommand(agentPrinterId = agentPrinterId, model = model, serial = serial, type = type)
        } catch (_: Exception) {
            null
        }
    }

    private fun tryParseCancelQueryParams(payload: String): CancelCommand? {
        if (!payload.contains("=")) return null
        val params = HashMap<String, String>()
        for (pair in payload.split("&")) {
            val kv = pair.split("=", limit = 2)
            if (kv.size == 2) {
                params[URLDecoder.decode(kv[0], "UTF-8")] = URLDecoder.decode(kv[1], "UTF-8")
            }
        }
        if (!params.containsKey("model") && !params.containsKey("serial") && !params.containsKey("type")) {
            return null
        }
        return CancelCommand(
            model = params["model"] ?: "",
            serial = params["serial"] ?: "",
            type = params["type"] ?: ""
        )
    }

    private fun parseCancelTokens(payload: String): CancelCommand {
        val parts = payload.split(whitespaceRegex)
        return when {
            parts.size >= 3 -> CancelCommand(model = parts[0], serial = parts[1], type = parts[2])
            parts.size == 2 -> CancelCommand(model = parts[0], serial = parts[1])
            parts.size == 1 -> CancelCommand(serial = parts[0])
            else -> CancelCommand()
        }
    }

    private fun executeCancel(cmd: CancelCommand) {
        val normRequestedType = normalizePrinterType(cmd.type)
        if (normRequestedType.isNotEmpty() && normRequestedType != "zpl") {
            engine.logf("Cancel (~JP) skipped for non-ZPL printer type \"${cmd.type}\"")
            return
        }

        val hasSelector = cmd.agentPrinterId > 0 || cmd.serial.isNotEmpty() || cmd.model.isNotEmpty()
        val resolved = engine.resolveTargetForJob(
            agentPrinterId = cmd.agentPrinterId,
            serial = cmd.serial,
            model = cmd.model,
            expectedType = "zpl",
            isBackendJob = hasSelector
        )
        if (resolved == null || resolved.target.isEmpty()) {
            engine.logf(
                "Cancel ignored: no matching ZPL printer found " +
                    "(agentprinterId=${cmd.agentPrinterId} serial=\"${cmd.serial}\" model=\"${cmd.model}\")"
            )
            return
        }

        val target = resolved.target
        val targetInfo = resolved.info
        if (targetInfo != null && targetInfo.isPolled && normalizePrinterType(targetInfo.type).ifEmpty { "zpl" } != "zpl") {
            engine.logf("Cancel ignored: target printer $target is \"${targetInfo.type}\", not ZPL")
            return
        }

        engine.logf("Executing cancel (model=\"${cmd.model}\" serial=\"${cmd.serial}\" type=\"zpl\"): sending ~JP to printer $target")
        try {
            val startTime = System.currentTimeMillis()
            PrinterManager.sendZpl(target, "~JP")
            val elapsed = System.currentTimeMillis() - startTime
            engine.logf("Successfully sent ~JP to printer $target in ${elapsed}ms")
            engine.broadcastEvent(
                "cancel",
                JSONObject().apply {
                    put("model", cmd.model.ifEmpty { targetInfo?.model.orEmpty() })
                    put("serial", cmd.serial.ifEmpty { targetInfo?.serial.orEmpty() })
                    put("type", "zpl")
                    put("status", "cancelled")
                }
            )
        } catch (e: Exception) {
            engine.logf("Failed to send ~JP to printer $target: ${e.message}")
        }
    }

    private fun JSONObject.optCleanString(key: String): String {
        return if (isNull(key)) "" else optString(key, "").trim()
    }

    private fun JSONObject.optRawPayload(key: String): String {
        return if (isNull(key)) "" else optString(key, "")
    }
}
