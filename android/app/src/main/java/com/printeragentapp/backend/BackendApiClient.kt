package com.printeragentapp.backend

import com.printeragentapp.config.AgentConfigData
import com.printeragentapp.config.AgentConfigStore
import com.printeragentapp.model.PairingResult
import com.printeragentapp.model.PendingBackendJob
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

internal class BackendApiClient(private val logger: (String) -> Unit) {

    companion object {
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private val EMPTY_BODY: RequestBody = ByteArray(0).toRequestBody(null)
    }

    private val sharedConnectionPool = ConnectionPool(8, 5, TimeUnit.MINUTES)

    val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectionPool(sharedConnectionPool)
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .writeTimeout(10, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    /**
     * Dedicated HTTP/1.1 client so each SSE stream (and 200s handover stream) uses its own
     * TCP/TLS socket instead of multiplexing onto an aging HTTP/2 connection.
     */
    fun createSseHttpClient(): OkHttpClient {
        val ssePool = ConnectionPool(4, 1, TimeUnit.MINUTES)
        val sseDispatcher = Dispatcher().apply {
            maxRequests = 16
            maxRequestsPerHost = 8
        }
        return httpClient.newBuilder()
            .connectionPool(ssePool)
            .dispatcher(sseDispatcher)
            .protocols(listOf(Protocol.HTTP_1_1))
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(35, TimeUnit.SECONDS)
            .retryOnConnectionFailure(false)
            .build()
    }

    fun pair(cfg: AgentConfigData, cleanPin: String): PairingResult {
        val reqUrl = cfg.endpoint("/pair")
        val reqBody = JSONObject().apply {
            put("pairingpin", cleanPin)
            put("clientserial", cfg.clientSerial)
            put("clientmodel", cfg.clientModel)
            put("clienttype", "zpl")
            put("agentversion", AgentConfigStore.AGENT_VERSION)
        }

        val request = Request.Builder()
            .url(reqUrl)
            .post(reqBody.toString().toRequestBody(JSON_MEDIA_TYPE))
            .build()

        httpClient.newCall(request).execute().use { resp ->
            val code = resp.code
            val respText = resp.body?.string() ?: ""
            if (code != 200) {
                throw IllegalStateException("pairing failed (HTTP $code): ${respText.trim()}")
            }

            val json = JSONObject(respText)
            val token = json.optString("token", "")
            if (token.isEmpty()) {
                throw IllegalStateException("pairing response did not contain token")
            }

            return PairingResult(
                token = token,
                agentId = json.optInt("id", 0),
                name = json.optString("name", "android-agent"),
                companyId = json.optInt("companyId", 0)
            )
        }
    }

    fun postPrinterState(cfg: AgentConfigData, bodyJson: String): Int {
        val reqUrl = cfg.endpoint("/state") + "?agentversion=${AgentConfigStore.AGENT_VERSION}"
        val request = authorizedRequest(cfg, reqUrl)
            .post(bodyJson.toRequestBody(JSON_MEDIA_TYPE))
            .build()

        httpClient.newCall(request).execute().use { resp ->
            val code = resp.code
            if (code >= 300) {
                val errText = resp.body?.string() ?: ""
                logger("postState HTTP $code: ${errText.trim()}")
            }
            return code
        }
    }

    fun fetchJobPayload(cfg: AgentConfigData, jobId: Int): String {
        if (cfg.token.isEmpty()) throw IOException("no auth token")
        val request = authorizedRequest(cfg, cfg.endpoint("jobs/$jobId"))
            .get()
            .build()

        httpClient.newCall(request).execute().use { resp ->
            val code = resp.code
            val text = resp.body?.string() ?: ""
            if (code != 200) {
                throw IOException("HTTP $code: ${text.trim()}")
            }
            val json = JSONObject(text)
            return json.optJSONObject("job")?.optString("data", "") ?: ""
        }
    }

    fun fetchPendingJobs(cfg: AgentConfigData): List<PendingBackendJob> {
        if (cfg.token.isEmpty()) return emptyList()
        val request = authorizedRequest(cfg, cfg.endpoint("jobs?state=pending"))
            .get()
            .build()

        httpClient.newCall(request).execute().use { resp ->
            val code = resp.code
            val body = resp.body?.string() ?: ""
            if (code != 200) {
                logger("drainBacklog HTTP $code: ${body.trim()}")
                return emptyList()
            }
            val jobsArr = JSONObject(body).optJSONArray("jobs") ?: return emptyList()
            val pending = ArrayList<PendingBackendJob>(jobsArr.length())
            for (i in 0 until jobsArr.length()) {
                val item = jobsArr.optJSONObject(i) ?: continue
                pending.add(
                    PendingBackendJob(
                        id = item.optInt("id", 0),
                        agentPrinterId = item.optInt("agentprinterId", 0),
                        data = item.optString("data", "")
                    )
                )
            }
            return pending
        }
    }

    fun markJobProcessing(cfg: AgentConfigData, jobId: Int) {
        sendJobMutation(cfg, "jobs/$jobId/processing", "POST", null)
    }

    fun markJobCompleted(cfg: AgentConfigData, jobId: Int) {
        sendJobMutation(cfg, "jobs/$jobId/completed", "POST", null)
    }

    fun patchJobFailed(cfg: AgentConfigData, jobId: Int) {
        val body = JSONObject().put("state", "failed").toString()
        sendJobMutation(cfg, "jobs/$jobId", "PATCH", body)
    }

    private fun sendJobMutation(cfg: AgentConfigData, subpath: String, method: String, jsonBody: String?) {
        if (cfg.token.isEmpty()) return
        val reqBody = jsonBody?.toRequestBody(JSON_MEDIA_TYPE) ?: EMPTY_BODY
        val builder = authorizedRequest(cfg, cfg.endpoint(subpath))
        if (method == "PATCH") {
            builder.patch(reqBody)
        } else {
            builder.method(method, reqBody)
        }

        try {
            httpClient.newCall(builder.build()).execute().use { resp ->
                if (resp.code >= 300) {
                    val err = resp.body?.string() ?: ""
                    logger("$subpath HTTP ${resp.code}: ${err.trim()}")
                }
            }
        } catch (e: Exception) {
            logger("$subpath error: ${e.message}")
        }
    }

    private fun authorizedRequest(cfg: AgentConfigData, url: String): Request.Builder {
        return Request.Builder()
            .url(url)
            .header("Authorization", "Bearer ${cfg.token}")
            .header("agentversion", AgentConfigStore.AGENT_VERSION)
    }
}
