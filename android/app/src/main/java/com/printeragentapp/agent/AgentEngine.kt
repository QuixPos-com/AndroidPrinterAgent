package com.printeragentapp.agent

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import com.printeragentapp.backend.BackendApiClient
import com.printeragentapp.backend.SseStreamManager
import com.printeragentapp.config.AgentConfigData
import com.printeragentapp.config.AgentConfigStore
import com.printeragentapp.model.AssignedAgentPrinter
import com.printeragentapp.model.JobReport
import com.printeragentapp.model.PrintJob
import com.printeragentapp.model.PrinterInfo
import com.printeragentapp.model.PrinterTarget
import com.printeragentapp.model.ResolvedPrinterTarget
import com.printeragentapp.monitor.LocalMonitorServer
import com.printeragentapp.printer.PrinterManager
import com.printeragentapp.printer.ble.BlePrinterClient
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock

class AgentEngine private constructor(internal val appContext: Context) {

    companion object {
        private const val DEFAULT_MONITOR_PORT = 41783
        private const val RELOAD_DEBOUNCE_MS = 150L
        private const val PRINT_ACTIVITY_COOLDOWN_MS = 5000L

        @Volatile
        private var instance: AgentEngine? = null

        fun getInstance(context: Context): AgentEngine {
            return instance ?: synchronized(this) {
                instance ?: AgentEngine(context.applicationContext).also { instance = it }
            }
        }
    }

    private val reloadMu = ReentrantLock()
    private val stateStore = AgentStateStore(AgentConfigStore.load(appContext))
    private val eventBus = AgentEventBus()
    private val apiClient = BackendApiClient(
        appContext = appContext,
        initialApiUrl = stateStore.getConfigSnapshot().apiUrl,
        logger = ::logf
    )
    private val jobWorker = JobQueueWorker(this, apiClient)
    private val sseManager = SseStreamManager(this, apiClient)
    private val printerPoller = PrinterStatusPoller(this, apiClient)

    private val running = AtomicBoolean(false)
    private val lastPrintActivityMs = AtomicLong(0L)
    private val printing = AtomicBoolean(false)
    private var lastReloadMs = 0L

    private var monitorServer: LocalMonitorServer? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    init {
        BlePrinterClient.init(appContext, ::logf)
    }

    // --- Listeners & Logging ---

    fun addListener(listener: AgentListener) = eventBus.addListener(listener)

    fun removeListener(listener: AgentListener) = eventBus.removeListener(listener)

    fun logf(msg: String) = eventBus.log(msg)

    fun getLogs(): List<String> = eventBus.getLogs()

    fun clearLogs() = eventBus.clearLogs()

    internal fun broadcastEvent(type: String, data: Any?) {
        eventBus.emitEvent(
            type = type,
            data = data,
            snapshotProvider = ::getSnapshot,
            onMonitorBroadcast = { evType, evData -> monitorServer?.broadcast(evType, evData) }
        )
    }

    internal fun notifyStateChanged() {
        eventBus.emitStateChanged(::getSnapshot)
    }

    // --- Lifecycle ---

    fun isRunning(): Boolean = running.get()

    fun start() {
        if (!running.compareAndSet(false, true)) return

        val loadedCfg = AgentConfigStore.load(appContext)
        stateStore.applyLoadedConfigOnStart(loadedCfg)

        logf(
            "ZebraAgent starting on Android " +
                "(ApiUrl=\"${loadedCfg.apiUrl}\", ZplPrinters=${loadedCfg.zplPrinters}, Port=\"${loadedCfg.port}\")"
        )

        registerNetworkCallback()

        val portNum = loadedCfg.port.toIntOrNull() ?: DEFAULT_MONITOR_PORT
        monitorServer = LocalMonitorServer(portNum, this).also { it.start() }

        printerPoller.start()
        jobWorker.start()
        sseManager.start()

        notifyStateChanged()
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return

        logf("ZebraAgent shutting down...")
        unregisterNetworkCallback()
        sseManager.stop()
        BlePrinterClient.disconnect()
        printerPoller.wake()
        monitorServer?.stop()
        monitorServer = null
        stateStore.setBackendConnected(false)

        notifyStateChanged()
    }

    // --- Configuration & Printer Targets ---

    fun getConfigSnapshot(): AgentConfigData = stateStore.getConfigSnapshot()

    fun getPrinters(): List<String> = stateStore.getActivePrinters()

    fun setApiUrl(rawUrl: String) {
        val clean = AgentConfigStore.cleanApiUrl(rawUrl)
        if (clean.isEmpty()) throw IllegalArgumentException("empty apiUrl")

        val changed = stateStore.updateApiUrl(clean)
        AgentConfigStore.saveApiUrl(appContext, clean)
        logf("Updated ApiUrl: $clean")
        broadcastEvent("config", JSONObject().put("apiUrl", clean))

        if (changed) {
            sseManager.wake()
        }
    }

    fun setPrinterIp(ip: String) {
        val clean = ip.trim()
        if (clean.isNotEmpty() && !PrinterTarget.isValid(clean)) {
            throw IllegalArgumentException("invalid printer IP or target")
        }

        stateStore.updatePrimaryPrinterIp(clean)
        AgentConfigStore.savePrinterIp(appContext, clean)
        logf("Updated PrinterIp: $clean")
        broadcastEvent("config", JSONObject().put("printerIp", clean))
        reconnectPrinters()
    }

    fun saveAndReloadConfig(apiUrl: String, zplPrinters: List<String>, port: String?) {
        AgentConfigStore.saveConfig(appContext, apiUrl, zplPrinters, port)
        reloadFromStorage()
    }

    fun reloadFromStorage() {
        reloadMu.lock()
        try {
            val now = System.currentTimeMillis()
            if (now - lastReloadMs < RELOAD_DEBOUNCE_MS) return
            lastReloadMs = now

            logf("Reload signal received; reloading configuration...")
            val newCfg = AgentConfigStore.load(appContext)
            val apiChanged = stateStore.applyReloadedConfig(newCfg)

            logf(
                "Reloaded configuration: ApiUrl=\"${newCfg.apiUrl}\", " +
                    "PrinterIp=\"${newCfg.printerIp}\", ZplPrinters=${newCfg.zplPrinters}"
            )

            if (apiChanged) {
                logf("ApiUrl changed; reconnecting backend stream...")
                sseManager.wake()
            }

            logf("Reconnecting to printers: ${newCfg.zplPrinters}...")
            reconnectPrinters()

            broadcastEvent(
                "config",
                JSONObject().apply {
                    put("apiUrl", newCfg.apiUrl)
                    put("printerIp", newCfg.printerIp)
                    put("zplPrinters", JSONArray(newCfg.zplPrinters))
                }
            )
        } finally {
            reloadMu.unlock()
        }
    }

    fun reconnectPrinters() {
        PrinterManager.retainCacheFor(getPrinters())
        BlePrinterClient.disconnect()
        val infoSnap = stateStore.markPrintersReconnecting()
        broadcastEvent("printer", infoSnap.toJson())
        printerPoller.onPrintersReconnected()
    }

    // --- Pairing & Backend State ---

    fun isPaired(): Boolean = stateStore.isPaired()

    fun isBackendConnected(): Boolean = stateStore.isBackendConnected()

    internal fun setBackendConnected(connected: Boolean) = stateStore.setBackendConnected(connected)

    fun pair(pin: String, optionalApiUrl: String? = null): JSONObject {
        val cleanPin = pin.trim()
        if (cleanPin.isEmpty()) throw IllegalArgumentException("missing pairingpin")
        if (!optionalApiUrl.isNullOrBlank()) {
            setApiUrl(optionalApiUrl)
        }

        val cfgSnap = getConfigSnapshot()
        if (cfgSnap.apiUrl.isEmpty()) {
            throw IllegalStateException("cannot pair: ApiUrl is not configured")
        }

        logf("Pairing with provided pairingpin: $cleanPin at ${cfgSnap.endpoint("/pair")}...")
        val pairedRes = apiClient.pair(cfgSnap, cleanPin)

        AgentConfigStore.savePairing(appContext, pairedRes.token, pairedRes.name, pairedRes.agentId)
        stateStore.applyPairedIdentity(pairedRes)
        sseManager.wake()

        broadcastEvent("paired", JSONObject().put("agentId", pairedRes.agentId).put("name", pairedRes.name))
        logf("Successfully paired: Agent \"${pairedRes.name}\" (ID: ${pairedRes.agentId})")
        return pairedRes.toResultJson()
    }

    fun unpair() {
        stateStore.clearPairing()
        AgentConfigStore.savePairing(appContext, "", "", 0)
        sseManager.wake()

        broadcastEvent("unpaired", JSONObject().put("reason", "unauthorized"))
        logf("Agent unpaired (token cleared). Waiting for pairing PIN...")
    }

    internal fun updateAgentIdentity(newAgentId: Int, newAgentName: String) {
        val (tokenToSave, nameToSave, idToSave) = stateStore.updateAgentIdentity(newAgentId, newAgentName)
        if (nameToSave.isNotEmpty()) {
            AgentConfigStore.savePairing(appContext, tokenToSave, nameToSave, idToSave)
        }
    }

    // --- Printing, Discovery & Runtime State ---

    fun isPrinting(): Boolean {
        if (printing.get()) return true
        if (jobWorker.hasPendingOrActiveJobs()) return true
        if (PrinterManager.isPrintBusy()) return true
        return System.currentTimeMillis() - lastPrintActivityMs.get() < PRINT_ACTIVITY_COOLDOWN_MS
    }

    internal fun setPrinting(active: Boolean) = printing.set(active)

    internal fun markPrintActivity() = lastPrintActivityMs.set(System.currentTimeMillis())

    internal fun getLastPrintActivityMs(): Long = lastPrintActivityMs.get()

    internal fun hasPendingOrActiveJobs(): Boolean = jobWorker.hasPendingOrActiveJobs()

    fun scanPrinters(): List<PrinterInfo> {
        logf("Scanning for printers (Zebra ZPL, Epson ESC/POS & BLE)...")
        val found = PrinterManager.scanLocalPrinters()
        stateStore.putDiscoveredPrinters(found)
        logf("Scan complete: found ${found.size} printer(s)")
        notifyStateChanged()
        return found
    }

    fun enqueueJob(job: PrintJob) = jobWorker.enqueueJob(job)

    internal fun handleJobCreated(
        jobId: Int,
        agentPrinterId: Int,
        jobType: String = "",
        printerType: String = "",
        printerModel: String = "",
        printerSerial: String = "",
        data: String = ""
    ) {
        jobWorker.handleJobCreated(
            jobId = jobId,
            agentPrinterId = agentPrinterId,
            jobType = jobType,
            printerType = printerType,
            printerModel = printerModel,
            printerSerial = printerSerial,
            inlineData = data
        )
    }

    internal fun cancelJob(jobId: Int) = jobWorker.cancelJob(jobId)

    internal fun drainBacklog() = jobWorker.drainBacklog()

    internal fun sendPrinterStateUpstream() = printerPoller.sendPrinterStateUpstream()

    internal fun getPrimaryPrinterInfo(): PrinterInfo = stateStore.getPrimaryPrinterInfo()

    internal fun updatePrimaryPrinterInfo(info: PrinterInfo): PrinterInfo = stateStore.updatePrimaryPrinterInfo(info)

    internal fun updateSecondaryPrinterInfo(ip: String, info: PrinterInfo): Boolean {
        return stateStore.updateSecondaryPrinterInfo(ip, info)
    }

    internal fun applyAssignedPrinterIds(assigned: List<AssignedAgentPrinter>) {
        stateStore.applyAssignedPrinterIds(assigned)
    }

    internal fun getPrinterInfo(ip: String): PrinterInfo? = stateStore.getPrinterInfo(ip)

    internal fun resolveTargetForJob(
        explicitTarget: String = "",
        agentPrinterId: Int = 0,
        serial: String = "",
        model: String = "",
        expectedType: String = "",
        isBackendJob: Boolean = false
    ): ResolvedPrinterTarget? {
        stateStore.resolvePrinterTarget(
            explicitTarget = explicitTarget,
            agentPrinterId = agentPrinterId,
            serial = serial,
            model = model,
            expectedType = expectedType,
            isBackendJob = isBackendJob
        )?.let { return it }

        val unpolled = stateStore.unpolledActivePrinters()
        if (unpolled.isEmpty()) return null

        val allActive = getPrinters()
        for (target in unpolled) {
            val queried = PrinterManager.queryPrinterInfoForRouting(target)
            if (allActive.firstOrNull() == target) {
                stateStore.updatePrimaryPrinterInfo(queried)
            } else {
                stateStore.updateSecondaryPrinterInfo(target, queried)
            }
        }

        return stateStore.resolvePrinterTarget(
            explicitTarget = explicitTarget,
            agentPrinterId = agentPrinterId,
            serial = serial,
            model = model,
            expectedType = expectedType,
            isBackendJob = isBackendJob
        )
    }

    internal fun setLastFault(fault: String) = stateStore.setLastFault(fault)

    internal fun getLastFault(): String = stateStore.getLastFault()

    internal fun getLastJob(): JobReport? = stateStore.getLastJob()

    internal fun reportJobState(jobId: String, jobState: String, detail: String) {
        logf("job $jobId: $jobState $detail")
        stateStore.recordJobReport(
            JobReport(id = jobId, state = jobState, detail = detail, updatedAt = AgentTimestamps.isoUtcNow())
        )

        broadcastEvent(
            "job",
            JSONObject().apply {
                put("jobId", jobId)
                put("state", jobState)
                put("detail", detail)
            }
        )

        Thread { printerPoller.postStatePayload(jobId, jobState, detail, force = true) }.start()
    }

    fun getSnapshot(): JSONObject = stateStore.buildSnapshot(isRunning = running.get())

    // --- Network Connectivity Callback ---

    private fun registerNetworkCallback() {
        try {
            val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
            if (networkCallback != null) return
            val cb = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    if (running.get() && isPaired() && !isBackendConnected()) {
                        sseManager.wake()
                    }
                }
            }
            val req = NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .build()
            cm.registerNetworkCallback(req, cb)
            networkCallback = cb
        } catch (_: Exception) {
        }
    }

    private fun unregisterNetworkCallback() {
        try {
            val cb = networkCallback ?: return
            networkCallback = null
            val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            cm?.unregisterNetworkCallback(cb)
        } catch (_: Exception) {
        }
    }
}
