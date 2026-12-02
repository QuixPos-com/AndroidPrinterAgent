package com.printeragentapp.model

import org.json.JSONObject
import java.util.concurrent.CompletableFuture

data class PrintJob(
    val id: String,
    val backendJobId: Int = 0,
    val agentPrinterId: Int = 0,
    val zpl: String = "",
    val payloadFuture: CompletableFuture<String>? = null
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

data class PendingBackendJob(
    val id: Int,
    val agentPrinterId: Int,
    val data: String
)
