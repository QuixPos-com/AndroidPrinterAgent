package com.printeragentapp.agent

import com.printeragentapp.config.AgentConfigData
import com.printeragentapp.config.AgentConfigStore
import com.printeragentapp.model.JobReport
import com.printeragentapp.model.PairingResult
import com.printeragentapp.model.PrinterInfo
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantLock

/**
 * Thread-safe store for mutable runtime agent state (configuration, pairing, printer statuses,
 * last fault/job) and JSON snapshot assembly.
 */
internal class AgentStateStore(initialCfg: AgentConfigData) {

    private val mu = ReentrantLock()

    private var cfg: AgentConfigData = initialCfg
    private var paired: Boolean = initialCfg.token.isNotEmpty()
    private var agentId: Int = initialCfg.agentId
    private var agentName: String = initialCfg.agentName
    private var backendConnected: Boolean = false
    private var lastJob: JobReport? = null
    private var lastFault: String = ""
    private var printerReady: Boolean = false
    private var lastPrinterInfo: PrinterInfo = PrinterInfo(ip = initialCfg.printerIp)

    private val printersInfo = ConcurrentHashMap<String, PrinterInfo>()

    fun applyLoadedConfigOnStart(loadedCfg: AgentConfigData) {
        mu.lock()
        try {
            cfg = loadedCfg
            paired = loadedCfg.token.isNotEmpty()
            agentId = loadedCfg.agentId
            agentName = loadedCfg.agentName
        } finally {
            mu.unlock()
        }
    }

    fun applyReloadedConfig(newCfg: AgentConfigData): Boolean {
        mu.lock()
        return try {
            val apiChanged = cfg.apiUrl != newCfg.apiUrl
            cfg.apiUrl = newCfg.apiUrl
            cfg.printerIp = newCfg.printerIp
            cfg.zplPrinters = newCfg.zplPrinters
            cfg.port = newCfg.port
            if (newCfg.token.isNotEmpty()) {
                cfg.token = newCfg.token
                paired = true
            }
            if (newCfg.agentName.isNotEmpty()) {
                cfg.agentName = newCfg.agentName
                agentName = newCfg.agentName
            }
            apiChanged
        } finally {
            mu.unlock()
        }
    }

    fun getConfigSnapshot(): AgentConfigData {
        mu.lock()
        return try {
            cfg.copy(zplPrinters = ArrayList(cfg.zplPrinters))
        } finally {
            mu.unlock()
        }
    }

    fun getActivePrinters(): List<String> {
        mu.lock()
        return try { cfg.activePrinters() } finally { mu.unlock() }
    }

    fun updateApiUrl(cleanUrl: String): Boolean {
        mu.lock()
        return try {
            val changed = cfg.apiUrl != cleanUrl
            cfg.apiUrl = cleanUrl
            changed
        } finally {
            mu.unlock()
        }
    }

    fun updatePrimaryPrinterIp(cleanIp: String) {
        mu.lock()
        try {
            cfg.printerIp = cleanIp
            if (cleanIp.isNotEmpty() && !cfg.zplPrinters.contains(cleanIp)) {
                cfg.zplPrinters = listOf(cleanIp) + cfg.zplPrinters
            }
        } finally {
            mu.unlock()
        }
    }

    fun markPrintersReconnecting(): PrinterInfo {
        mu.lock()
        return try {
            val existingPrimary = printersInfo[cfg.printerIp]
            lastPrinterInfo = PrinterInfo(
                ip = cfg.printerIp,
                model = existingPrimary?.model ?: "",
                serial = existingPrimary?.serial ?: "",
                type = existingPrimary?.type?.ifEmpty { "zpl" } ?: "zpl",
                status = "connecting"
            )
            printerReady = false
            lastFault = ""
            lastPrinterInfo
        } finally {
            mu.unlock()
        }
    }

    fun isPaired(): Boolean {
        mu.lock()
        return try { paired && cfg.token.isNotEmpty() } finally { mu.unlock() }
    }

    fun isBackendConnected(): Boolean {
        mu.lock()
        return try { backendConnected } finally { mu.unlock() }
    }

    fun setBackendConnected(connected: Boolean) {
        mu.lock()
        backendConnected = connected
        mu.unlock()
    }

    fun applyPairedIdentity(res: PairingResult) {
        mu.lock()
        try {
            cfg.token = res.token
            cfg.agentName = res.name
            cfg.agentId = res.agentId
            paired = true
            agentId = res.agentId
            agentName = res.name
        } finally {
            mu.unlock()
        }
    }

    fun clearPairing() {
        mu.lock()
        try {
            paired = false
            cfg.token = ""
            cfg.agentName = ""
            cfg.agentId = 0
            agentId = 0
            agentName = ""
            backendConnected = false
        } finally {
            mu.unlock()
        }
    }

    fun updateAgentIdentity(newAgentId: Int, newAgentName: String): Triple<String, String, Int> {
        mu.lock()
        return try {
            if (newAgentId != 0) {
                agentId = newAgentId
                cfg.agentId = newAgentId
            }
            if (newAgentName.isNotEmpty()) {
                agentName = newAgentName
                cfg.agentName = newAgentName
            }
            Triple(cfg.token, agentName, agentId)
        } finally {
            mu.unlock()
        }
    }

    fun getPrimaryPrinterInfo(): PrinterInfo {
        mu.lock()
        return try { lastPrinterInfo } finally { mu.unlock() }
    }

    fun updatePrimaryPrinterInfo(info: PrinterInfo) {
        mu.lock()
        lastPrinterInfo = info
        printerReady = info.ready
        printersInfo[info.ip] = info
        mu.unlock()
    }

    fun updateSecondaryPrinterInfo(ip: String, info: PrinterInfo): Boolean {
        val prev = printersInfo.put(ip, info)
        return prev == null || prev != info
    }

    fun putDiscoveredPrinters(discovered: Collection<PrinterInfo>) {
        for (printer in discovered) {
            printersInfo[printer.ip] = printer
        }
    }

    fun getPrinterInfo(ip: String): PrinterInfo? = printersInfo[ip]

    fun setLastFault(fault: String) {
        mu.lock()
        lastFault = fault
        mu.unlock()
    }

    fun getLastFault(): String {
        mu.lock()
        return try { lastFault } finally { mu.unlock() }
    }

    fun recordJobReport(report: JobReport) {
        mu.lock()
        lastJob = report
        mu.unlock()
    }

    fun getLastJob(): JobReport? {
        mu.lock()
        return try { lastJob } finally { mu.unlock() }
    }

    fun buildSnapshot(isRunning: Boolean): JSONObject {
        val cfgSnap: AgentConfigData
        val isPairedNow: Boolean
        val idNow: Int
        val nameNow: String
        val connectedNow: Boolean
        val primaryInfo: PrinterInfo
        val readyNow: Boolean
        val faultNow: String
        val jobNow: JobReport?

        mu.lock()
        try {
            cfgSnap = cfg.copy(zplPrinters = ArrayList(cfg.zplPrinters))
            isPairedNow = paired && cfg.token.isNotEmpty()
            idNow = agentId
            nameNow = agentName
            connectedNow = backendConnected
            primaryInfo = lastPrinterInfo
            readyNow = printerReady
            faultNow = lastFault
            jobNow = lastJob
        } finally {
            mu.unlock()
        }

        val printersArr = JSONArray()
        for (target in cfgSnap.activePrinters()) {
            val info = printersInfo[target]
                ?: if (target == primaryInfo.ip && primaryInfo.ip.isNotEmpty()) primaryInfo
                else PrinterInfo(ip = target, type = "zpl", status = "unpolled")
            printersArr.put(info.toJson())
        }

        return JSONObject().apply {
            put("running", isRunning)
            put("agentVersion", AgentConfigStore.AGENT_VERSION)
            put("apiUrl", cfgSnap.apiUrl)
            put("port", cfgSnap.port)
            put("paired", isPairedNow)
            put("agentId", idNow)
            put("agentName", nameNow)
            put("backendConnected", connectedNow)
            put("printerIp", cfgSnap.printerIp)
            put("printerSerial", primaryInfo.serial)
            put("printerModel", primaryInfo.model)
            put("printerType", primaryInfo.type.ifEmpty { "zpl" })
            put("printerReady", readyNow)
            put("printerStatus", primaryInfo.status.ifEmpty { "unpolled" })
            put("labelLength", primaryInfo.labelLength ?: JSONObject.NULL)
            put("errors", primaryInfo.errors.toJson())
            put("fault", faultNow)
            if (jobNow != null) {
                put("lastJob", jobNow.toJson())
            }
            put("printers", printersArr)
        }
    }
}
