package com.printeragentapp.config

import android.content.Context
import android.os.Build
import android.provider.Settings
import com.printeragentapp.model.PrinterTarget
import org.json.JSONArray
import org.json.JSONObject

data class AgentConfigData(
    var token: String = "",
    var agentId: Int = 0,
    var agentName: String = "",
    var apiUrl: String = AgentConfigStore.DEFAULT_API_URL,
    var printerIp: String = "",
    var zplPrinters: List<String> = emptyList(),
    var port: String = AgentConfigStore.DEFAULT_PORT,
    var localAddr: String = "127.0.0.1:${AgentConfigStore.DEFAULT_PORT}",
    var clientSerial: String = "",
    var clientModel: String = ""
) {
    fun activePrinters(): List<String> = when {
        zplPrinters.isNotEmpty() -> ArrayList(zplPrinters)
        printerIp.isNotEmpty() -> listOf(printerIp)
        else -> emptyList()
    }

    fun endpoint(subpath: String): String {
        val domain = AgentConfigStore.cleanApiUrl(apiUrl)
        val cleanSubpath = subpath
            .trim()
            .removePrefix("/")
            .removePrefix("api/agent/")
            .removePrefix("api/agent")
            .removePrefix("/")

        return if (cleanSubpath.isEmpty()) {
            "$domain${AgentConfigStore.AGENT_BASE_PATH}"
        } else {
            "$domain${AgentConfigStore.AGENT_BASE_PATH}/$cleanSubpath"
        }
    }

    fun toJson(): JSONObject = JSONObject().apply {
        put("api_url", apiUrl)
        put("printer_ip", printerIp)
        put("zpl_printers", JSONArray(zplPrinters))
        put("port", port)
        put("token", token)
        put("local_addr", localAddr)
        put("name", agentName)
        put("agent_id", agentId)
    }
}

object AgentConfigStore {
    const val AGENT_VERSION = "1"
    const val AGENT_BASE_PATH = "/api/agent"
    const val DEFAULT_API_URL = "https://dash.quixpos.com"
    const val DEFAULT_PORT = "41783"
    private const val PREFS_NAME = "ZebraAgentPrefs"

    fun cleanApiUrl(raw: String): String {
        var url = raw.trim().trimEnd('/')
        if (url.endsWith(AGENT_BASE_PATH)) {
            url = url.removeSuffix(AGENT_BASE_PATH).trimEnd('/')
        }
        if (url.isNotEmpty() && !url.startsWith("http://") && !url.startsWith("https://")) {
            val scheme = if (isLocalNetworkHost(url)) "http://" else "https://"
            url = "$scheme$url"
        }
        return url
    }

    private fun isLocalNetworkHost(url: String): Boolean {
        return url.startsWith("localhost") ||
            url.startsWith("127.0.0.1") ||
            url.startsWith("10.") ||
            url.startsWith("192.168.")
    }

    private fun parsePrinterTargets(rawPrinters: String, validate: Boolean): MutableList<String> {
        return rawPrinters
            .split(',', ';', '\n', '\r')
            .map { it.trim() }
            .filter { it.isNotEmpty() && (!validate || PrinterTarget.isValid(it)) }
            .toMutableList()
    }

    private fun resolveClientSerial(context: Context): String {
        return try {
            Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID) ?: "android-agent"
        } catch (_: Exception) {
            "android-agent"
        }
    }

    fun load(context: Context): AgentConfigData {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val rawApi = prefs.getString("ApiUrl", DEFAULT_API_URL) ?: DEFAULT_API_URL
        val apiUrl = cleanApiUrl(rawApi).ifEmpty { DEFAULT_API_URL }
        val token = (prefs.getString("Token", "") ?: "").trim()
        val name = (prefs.getString("Name", "") ?: "").trim()
        val agentId = prefs.getInt("AgentId", 0)
        val port = (prefs.getString("Port", DEFAULT_PORT) ?: DEFAULT_PORT).trim().ifEmpty { DEFAULT_PORT }
        val rawPrinters = prefs.getString("ZplPrinters", "") ?: ""
        var printerIp = (prefs.getString("PrinterIp", "") ?: "").trim()

        val zplPrinters = parsePrinterTargets(rawPrinters, validate = true)
        if (zplPrinters.isEmpty() && printerIp.isNotEmpty() && PrinterTarget.isValid(printerIp)) {
            zplPrinters.add(printerIp)
        } else if (printerIp.isEmpty() && zplPrinters.isNotEmpty()) {
            printerIp = zplPrinters[0]
        }

        return AgentConfigData(
            token = token,
            agentId = agentId,
            agentName = name,
            apiUrl = apiUrl,
            printerIp = printerIp,
            zplPrinters = zplPrinters,
            port = port,
            localAddr = "127.0.0.1:$port",
            clientSerial = resolveClientSerial(context),
            clientModel = "${Build.MANUFACTURER} ${Build.MODEL}".trim()
        )
    }

    fun saveConfig(context: Context, apiUrl: String, zplPrinters: List<String>, port: String? = null) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val cleanApi = cleanApiUrl(apiUrl).ifEmpty { DEFAULT_API_URL }
        val cleanList = zplPrinters.map { it.trim() }.filter { it.isNotEmpty() }
        val primaryIp = cleanList.firstOrNull() ?: ""
        prefs.edit().apply {
            putString("ApiUrl", cleanApi)
            putString("ZplPrinters", cleanList.joinToString(","))
            putString("PrinterIp", primaryIp)
            if (!port.isNullOrBlank()) {
                putString("Port", port.trim())
            }
            apply()
        }
    }

    fun saveApiUrl(context: Context, apiUrl: String) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putString("ApiUrl", cleanApiUrl(apiUrl)).apply()
    }

    fun savePrinterIp(context: Context, ip: String) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val clean = ip.trim()
        val existing = parsePrinterTargets(prefs.getString("ZplPrinters", "") ?: "", validate = false)
        if (clean.isNotEmpty() && !existing.contains(clean)) {
            existing.add(0, clean)
        }
        prefs.edit()
            .putString("PrinterIp", clean)
            .putString("ZplPrinters", existing.joinToString(","))
            .apply()
    }

    fun savePairing(context: Context, token: String, name: String, agentId: Int) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit()
            .putString("Token", token.trim())
            .putString("Name", name.trim())
            .putInt("AgentId", agentId)
            .apply()
    }
}
