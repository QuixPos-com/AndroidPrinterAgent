package com.printeragentapp.model

import org.json.JSONObject
import java.util.concurrent.CompletableFuture

data class BackendJobDetail(
    val id: Int,
    val agentPrinterId: Int = 0,
    val type: String = "",
    val printerType: String = "",
    val printerModel: String = "",
    val printerSerial: String = "",
    val data: String = ""
)

data class PrintJob(
    val id: String,
    val backendJobId: Int = 0,
    val agentPrinterId: Int = 0,
    val target: String = "",
    val type: String = "",
    val printerType: String = "",
    val printerModel: String = "",
    val printerSerial: String = "",
    val zpl: String = "",
    val payloadFuture: CompletableFuture<BackendJobDetail>? = null
) {
    val isBackendJob: Boolean
        get() = backendJobId > 0
}

data class JobReport(
    val id: String,
    val state: String,
    val detail: String = "",
    val updatedAt: String = ""
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("state", state)
        if (detail.isNotEmpty()) put("detail", detail)
        if (updatedAt.isNotEmpty()) put("updatedAt", updatedAt)
    }
}

data class SseEvent(
    val id: String = "",
    val event: String = "",
    val data: String = ""
)

data class CancelCommand(
    val agentPrinterId: Int = 0,
    val model: String = "",
    val serial: String = "",
    val type: String = ""
)

data class PairingResult(
    val token: String,
    val agentId: Int,
    val name: String,
    val companyId: Int
) {
    fun toResultJson(): JSONObject = JSONObject().apply {
        put("success", true)
        put("agentId", agentId)
        put("name", name)
        put("companyId", companyId)
    }
}

data class AssignedAgentPrinter(
    val agentPrinterId: Int,
    val type: String = "",
    val model: String = "",
    val serial: String = ""
)

data class ResolvedPrinterTarget(
    val target: String,
    val info: PrinterInfo? = null
)
