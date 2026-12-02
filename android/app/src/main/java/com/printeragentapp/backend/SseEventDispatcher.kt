package com.printeragentapp.backend

import com.printeragentapp.agent.AgentEngine
import com.printeragentapp.model.CancelCommand
import com.printeragentapp.model.PrintJob
import com.printeragentapp.model.SseEvent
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
        val action = jobJson.optString("action", "")
        val jobId = jobJson.optInt("jobId", 0)
        val agentPrinterId = jobJson.optInt("agentprinterId", 0)
        val jobType = jobJson.optString("type", "")

        when {
            action.equals("cancelled", ignoreCase = true) -> {
                engine.logf("Backend SSE event: job cancelled (jobId=$jobId agentprinterId=$agentPrinterId)")
                engine.cancelJob(jobId)
            }
            action.equals("created", ignoreCase = true) -> {
                val inlineData = jobJson.optString("data", "").ifEmpty { jobJson.optString("zpl", "") }
                engine.logf("Backend SSE event: job created (jobId=$jobId agentprinterId=$agentPrinterId type=\"$jobType\")")
                engine.handleJobCreated(jobId, agentPrinterId, inlineData)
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
            val model = obj.optString("model")
                .ifEmpty { obj.optString("clientmodel") }
                .ifEmpty { obj.optString("printerModel") }
            val serial = obj.optString("serial")
                .ifEmpty { obj.optString("clientserial") }
                .ifEmpty { obj.optString("printerSerial") }
            val type = obj.optString("type")
                .ifEmpty { obj.optString("clienttype") }
                .ifEmpty { obj.optString("printerType") }
            CancelCommand(model = model, serial = serial, type = type)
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
        val target = engine.getPrinters().firstOrNull().orEmpty()
        if (target.isEmpty()) {
            engine.logf("Cancel ignored: no printer IP configured")
            return
        }

        val primaryInfo = engine.getPrimaryPrinterInfo()
        var currentModel = primaryInfo.model
        var currentSerial = primaryInfo.serial

        if (currentModel.isEmpty() && currentSerial.isEmpty()) {
            val info = PrinterManager.queryPrinterInfo(target)
            engine.updatePrimaryPrinterInfo(info)
            currentModel = info.model
            currentSerial = info.serial
        }

        if (cmd.type.isNotEmpty() && !cmd.type.equals("zpl", ignoreCase = true)) {
            engine.logf("Cancel ignored: type mismatch (event requested \"${cmd.type}\", printer has \"zpl\")")
            return
        }
        if (cmd.serial.isNotEmpty() && currentSerial.isNotEmpty() && !cmd.serial.equals(currentSerial, ignoreCase = true)) {
            engine.logf("Cancel ignored: serial mismatch (event requested \"${cmd.serial}\", printer has \"$currentSerial\")")
            return
        }
        if (cmd.model.isNotEmpty() && currentModel.isNotEmpty() && !cmd.model.equals(currentModel, ignoreCase = true)) {
            engine.logf("Cancel ignored: model mismatch (event requested \"${cmd.model}\", printer has \"$currentModel\")")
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
                    put("model", cmd.model)
                    put("serial", cmd.serial)
                    put("type", "zpl")
                    put("status", "cancelled")
                }
            )
        } catch (e: Exception) {
            engine.logf("Failed to send ~JP to printer $target: ${e.message}")
        }
    }
}
