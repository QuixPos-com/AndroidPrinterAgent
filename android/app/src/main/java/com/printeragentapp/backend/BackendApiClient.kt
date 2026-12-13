package com.printeragentapp.backend

import android.content.Context
import com.google.net.cronet.okhttptransport.CronetInterceptor
import com.printeragentapp.config.AgentConfigData
import com.printeragentapp.config.AgentConfigStore
import com.printeragentapp.model.AssignedAgentPrinter
import com.printeragentapp.model.BackendJobDetail
import com.printeragentapp.model.PairingResult
import com.printeragentapp.model.normalizePrinterType
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import org.chromium.net.CronetEngine
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

internal data class PostStateResult(
    val statusCode: Int,
    val assignedPrinters: List<AssignedAgentPrinter> = emptyList()
)

internal class BackendApiClient(
    appContext: Context,
    initialApiUrl: String = AgentConfigStore.DEFAULT_API_URL,
    private val logger: (String) -> Unit
) {

    companion object {
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private val EMPTY_BODY: RequestBody = ByteArray(0).toRequestBody(null)
        private const val CRONET_CACHE_SIZE_BYTES = 1024L * 1024L

        fun formatProtocol(protocol: Protocol): String = when (protocol) {
            Protocol.QUIC -> "HTTP/3"
            Protocol.HTTP_2 -> "HTTP/2"
            Protocol.HTTP_1_1 -> "HTTP/1.1"
            else -> protocol.toString()
        }

        private fun extractHttpsHostPort(rawUrl: String): Pair<String, Int>? {
            val clean = AgentConfigStore.cleanApiUrl(rawUrl)
            val parsed = clean.toHttpUrlOrNull() ?: return null
            if (!parsed.isHttps) return null
            return parsed.host to parsed.port
        }
    }

    private val sharedConnectionPool = ConnectionPool(8, 5, TimeUnit.MINUTES)

    private val cronetEngine: CronetEngine? = buildCronetEngine(appContext.applicationContext, initialApiUrl)
    private val cronetInterceptor: CronetInterceptor? = cronetEngine?.let {
        CronetInterceptor.newBuilder(it).build()
    }

    val isHttp3Enabled: Boolean
        get() = cronetInterceptor != null

    val httpClient: OkHttpClient = OkHttpClient.Builder().apply {
        connectionPool(sharedConnectionPool)
        connectTimeout(5, TimeUnit.SECONDS)
        readTimeout(10, TimeUnit.SECONDS)
        writeTimeout(10, TimeUnit.SECONDS)
        callTimeout(15, TimeUnit.SECONDS)
        retryOnConnectionFailure(true)
        cronetInterceptor?.let { addInterceptor(it) }
    }.build()

    /**
     * SSE client backed by OkHttp 5.5.1 + Cronet HTTP/3 (QUIC) with an extended read timeout
     * matching the 15s server heartbeat / 30s watchdog and no overall call timeout.
     * Falls back to dedicated HTTP/1.1 sockets if Cronet is unavailable.
     */
    fun createSseHttpClient(): OkHttpClient {
        val ssePool = ConnectionPool(4, 1, TimeUnit.MINUTES)
        val sseDispatcher = Dispatcher().apply {
            maxRequests = 16
            maxRequestsPerHost = 8
        }
        return httpClient.newBuilder().apply {
            connectionPool(ssePool)
            dispatcher(sseDispatcher)
            connectTimeout(8, TimeUnit.SECONDS)
            readTimeout(35, TimeUnit.SECONDS)
            callTimeout(0, TimeUnit.MILLISECONDS)
            retryOnConnectionFailure(false)
            if (cronetInterceptor == null) {
                protocols(listOf(Protocol.HTTP_1_1))
            }
        }.build()
    }

    private fun buildCronetEngine(context: Context, initialApiUrl: String): CronetEngine? {
        return try {
            val builder = CronetEngine.Builder(context)
                .enableQuic(true)
                .enableHttp2(true)
                .enableBrotli(true)

            val cacheDir = File(context.cacheDir, "cronet_http3")
            if (cacheDir.exists() || cacheDir.mkdirs()) {
                builder
                    .setStoragePath(cacheDir.absolutePath)
                    .enableHttpCache(CronetEngine.Builder.HTTP_CACHE_DISK_NO_HTTP, CRONET_CACHE_SIZE_BYTES)
            } else {
                builder.enableHttpCache(CronetEngine.Builder.HTTP_CACHE_DISABLED, 0L)
            }

            val quicHints = linkedSetOf<Pair<String, Int>>()
            extractHttpsHostPort(AgentConfigStore.DEFAULT_API_URL)?.let { quicHints.add(it) }
            extractHttpsHostPort(initialApiUrl)?.let { quicHints.add(it) }
            for ((host, port) in quicHints) {
                builder.addQuicHint(host, port, port)
            }

            val engine = builder.build()
            val hintsLabel = quicHints.joinToString(", ") { "${it.first}:${it.second}" }
            logger("HTTP/3 transport ready (OkHttp 5.5.1 + ${engine.versionString}, QUIC hints: [$hintsLabel])")
            engine
        } catch (t: Throwable) {
            logger("Cronet HTTP/3 init failed (${t.message}); falling back to OkHttp 5.5.1 (HTTP/2 / HTTP/1.1)")
            null
        }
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
            val respText = resp.body.string()
            val proto = formatProtocol(resp.protocol)
            if (code != 200) {
                throw IllegalStateException("pairing failed (HTTP $code via $proto): ${respText.trim()}")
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

    fun postPrinterState(cfg: AgentConfigData, bodyJson: String): PostStateResult {
        val reqUrl = cfg.endpoint("/state") + "?agentversion=${AgentConfigStore.AGENT_VERSION}"
        val request = authorizedRequest(cfg, reqUrl)
            .post(bodyJson.toRequestBody(JSON_MEDIA_TYPE))
            .build()

        httpClient.newCall(request).execute().use { resp ->
            val code = resp.code
            val respText = resp.body.string()
            if (code >= 300) {
                logger("postState HTTP $code: ${respText.trim()}")
                return PostStateResult(statusCode = code)
            }
            return PostStateResult(
                statusCode = code,
                assignedPrinters = parseAssignedPrinters(respText)
            )
        }
    }

    fun fetchBackendJob(cfg: AgentConfigData, jobId: Int): BackendJobDetail {
        if (cfg.token.isEmpty()) throw IOException("no auth token")
        val request = authorizedRequest(cfg, cfg.endpoint("jobs/$jobId"))
            .get()
            .build()

        httpClient.newCall(request).execute().use { resp ->
            val code = resp.code
            val text = resp.body.string()
            if (code != 200) {
                throw IOException("HTTP $code: ${text.trim()}")
            }
            val jobObj = JSONObject(text).optJSONObject("job")
                ?: throw IOException("missing job in response")
            return parseBackendJobDetail(jobObj, fallbackId = jobId)
        }
    }

    fun fetchPendingJobs(cfg: AgentConfigData): List<BackendJobDetail> {
        if (cfg.token.isEmpty()) return emptyList()
        val request = authorizedRequest(cfg, cfg.endpoint("jobs?state=pending"))
            .get()
            .build()

        httpClient.newCall(request).execute().use { resp ->
            val code = resp.code
            val body = resp.body.string()
            if (code != 200) {
                logger("drainBacklog HTTP $code: ${body.trim()}")
                return emptyList()
            }
            val jobsArr = JSONObject(body).optJSONArray("jobs") ?: return emptyList()
            val pending = ArrayList<BackendJobDetail>(jobsArr.length())
            for (i in 0 until jobsArr.length()) {
                val item = jobsArr.optJSONObject(i) ?: continue
                pending.add(parseBackendJobDetail(item))
            }
            return pending
        }
    }

    private fun parseBackendJobDetail(item: JSONObject, fallbackId: Int = 0): BackendJobDetail {
        return BackendJobDetail(
            id = item.optInt("id", fallbackId),
            agentPrinterId = item.optInt("agentprinterId", 0),
            type = normalizePrinterType(item.optCleanString("type")),
            printerType = normalizePrinterType(item.optCleanString("printerType")),
            printerModel = item.optCleanString("printerModel"),
            printerSerial = item.optCleanString("printerSerial"),
            data = if (item.isNull("data")) "" else item.optString("data", "")
        )
    }

    private fun parseAssignedPrinters(respText: String): List<AssignedAgentPrinter> {
        if (respText.isBlank()) return emptyList()
        return try {
            val printersArr = JSONObject(respText)
                .optJSONObject("agent")
                ?.optJSONObject("state")
                ?.optJSONArray("printers")
                ?: return emptyList()
            val result = ArrayList<AssignedAgentPrinter>(printersArr.length())
            for (i in 0 until printersArr.length()) {
                val p = printersArr.optJSONObject(i) ?: continue
                val apId = p.optInt("agentprinterId", 0)
                if (apId <= 0) continue
                result.add(
                    AssignedAgentPrinter(
                        agentPrinterId = apId,
                        type = normalizePrinterType(p.optCleanString("type")),
                        model = p.optCleanString("model"),
                        serial = p.optCleanString("serial")
                    )
                )
            }
            result
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun JSONObject.optCleanString(key: String): String {
        return if (isNull(key)) "" else optString(key, "").trim()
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
                    val err = resp.body.string()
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
