package com.printeragentapp.agent

import com.printeragentapp.backend.BackendApiClient
import com.printeragentapp.model.JobReport
import com.printeragentapp.model.PrinterInfo
import com.printeragentapp.printer.PrinterManager
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.locks.ReentrantLock

internal class PrinterStatusPoller(
    private val engine: AgentEngine,
    private val apiClient: BackendApiClient
) {

    companion object {
        private const val IDLE_POLL_INTERVAL_MS = 5000L
        private const val PRINTING_WAIT_INTERVAL_MS = 2000L
        private const val PRINT_COOLDOWN_MS = 5000L
        private const val STATE_DEDUPE_WINDOW_MS = 3000L
    }

    private val stateMu = ReentrantLock()
    private val pollSignal = Object()

    @Volatile private var lastPostedBody = ""
    @Volatile private var lastPostedTime = 0L

    fun wake() {
        synchronized(pollSignal) {
            pollSignal.notifyAll()
        }
    }

    fun start() {
        Thread({ pollerLoop() }, "ZebraPrinterPoller").apply {
            isDaemon = true
            start()
        }
    }

    fun sendPrinterStateUpstream() {
        val primaryTarget = engine.getPrinters().firstOrNull() ?: return
        if (engine.getPrimaryPrinterInfo().ip.isEmpty()) {
            val info = PrinterManager.queryPrinterInfo(primaryTarget)
            engine.updatePrimaryPrinterInfo(info)
        }
        engine.logf("Sending printer state upstream after SSE connection...")
        postStatePayload(jobId = "", jobState = "", detail = "", force = true)
    }

    fun postStatePayload(jobId: String, jobState: String, detail: String, force: Boolean) {
        stateMu.lock()
        try {
            val cfgSnap = engine.getConfigSnapshot()
            if (cfgSnap.token.isEmpty() || !engine.isBackendConnected()) return

            val primaryInfo = engine.getPrimaryPrinterInfo()
            val bodyStr = buildUpstreamStatePayload(
                printers = engine.getPrinters(),
                primaryInfo = primaryInfo,
                fault = engine.getLastFault(),
                jobId = jobId,
                jobState = jobState,
                detail = detail,
                fallbackJob = engine.getLastJob()
            )

            val now = System.currentTimeMillis()
            if (!force && bodyStr == lastPostedBody && (now - lastPostedTime) < STATE_DEDUPE_WINDOW_MS) {
                return
            }
            lastPostedBody = bodyStr
            lastPostedTime = now

            try {
                val code = apiClient.postPrinterState(cfgSnap, bodyStr)
                if (code < 300) {
                    val labelLenStr = primaryInfo.labelLength?.toString() ?: "null"
                    val pType = primaryInfo.type.ifEmpty { "zpl" }
                    engine.logf(
                        "Posted printer state upstream: HTTP $code " +
                            "(model=\"${primaryInfo.model}\" serial=\"${primaryInfo.serial}\" type=\"$pType\" labelLength=$labelLenStr)"
                    )
                }
            } catch (e: Exception) {
                engine.logf("postState failed: ${e.message}")
            }
        } finally {
            stateMu.unlock()
        }
    }

    private fun pollerLoop() {
        var lastPrimaryInfo = PrinterInfo(ip = "")
        var hasPolledOnce = false
        var wasPrinting = false

        while (engine.isRunning()) {
            try {
                if (engine.isPrinting()) {
                    if (!wasPrinting) {
                        wasPrinting = true
                        engine.logf("Printer is printing; status polling paused.")
                    }
                } else {
                    if (wasPrinting) {
                        wasPrinting = false
                        engine.logf("Printing finished; resuming status polling.")
                    }
                    val updated = pollConfiguredPrinters(lastPrimaryInfo, hasPolledOnce)
                    if (updated != null) {
                        lastPrimaryInfo = updated
                        hasPolledOnce = true
                    }
                }
            } catch (e: Exception) {
                engine.logf("Printer poller error: ${e.message}")
            }

            synchronized(pollSignal) {
                try {
                    val waitMs = if (engine.isPrinting()) PRINTING_WAIT_INTERVAL_MS else IDLE_POLL_INTERVAL_MS
                    pollSignal.wait(waitMs)
                } catch (_: InterruptedException) {
                }
            }
        }
    }

    private fun shouldPausePolling(): Boolean {
        return engine.isPrinting() ||
            engine.hasPendingOrActiveJobs() ||
            PrinterManager.isPrintBusy() ||
            (System.currentTimeMillis() - engine.getLastPrintActivityMs() < PRINT_COOLDOWN_MS)
    }

    private fun pollConfiguredPrinters(lastPrimaryInfo: PrinterInfo, hasPolledOnce: Boolean): PrinterInfo? {
        if (shouldPausePolling()) return null
        val printers = engine.getPrinters()
        if (printers.isEmpty()) return null

        val primaryTarget = printers[0]
        val (primaryInfo, primaryOk) = PrinterManager.tryQueryPrinterInfo(primaryTarget)
        if (!primaryOk) return null

        engine.updatePrimaryPrinterInfo(primaryInfo)
        pollSecondaryPrinters(printers.drop(1))

        engine.setLastFault(primaryInfo.errors.toFaultDescription())

        val isInitialPoll = !hasPolledOnce
        if (!isInitialPoll && lastPrimaryInfo == primaryInfo) {
            return primaryInfo
        }

        engine.broadcastEvent("printer", primaryInfo.toJson())
        logPrinterStatus(primaryInfo)

        if (engine.isPaired() && engine.isBackendConnected()) {
            Thread { postStatePayload("", "", "", force = isInitialPoll) }.start()
        }
        return primaryInfo
    }

    private fun pollSecondaryPrinters(secondaries: List<String>) {
        for (target in secondaries) {
            if (shouldPausePolling()) break
            val (secInfo, secOk) = PrinterManager.tryQueryPrinterInfo(target)
            if (secOk && engine.updateSecondaryPrinterInfo(target, secInfo)) {
                engine.broadcastEvent("printer", secInfo.toJson())
            }
        }
    }

    private fun logPrinterStatus(info: PrinterInfo) {
        val labelLenStr = info.labelLength?.toString() ?: "null"
        val err = info.errors
        engine.logf(
            "Printer [${info.ip}] status: ${info.status} " +
                "(model=\"${info.model}\" serial=\"${info.serial}\" labelLength=$labelLenStr " +
                "headOpen=${err.headOpen} pause=${err.pause} other=${err.other} unreachable=${err.unreachable})"
        )
    }

    private fun buildUpstreamStatePayload(
        printers: List<String>,
        primaryInfo: PrinterInfo,
        fault: String,
        jobId: String,
        jobState: String,
        detail: String,
        fallbackJob: JobReport?
    ): String {
        val printersJson = JSONArray()
        if (printers.isNotEmpty()) {
            for (target in printers) {
                val pInfo = engine.getPrinterInfo(target) ?: primaryInfo
                printersJson.put(pInfo.toUpstreamJson())
            }
        } else {
            printersJson.put(primaryInfo.toUpstreamJson())
        }

        val stateObj = JSONObject().apply {
            put("printers", printersJson)
            if (fault.isNotEmpty()) {
                put("fault", fault)
            }
            when {
                jobId.isNotEmpty() -> put(
                    "job",
                    JSONObject().put("id", jobId).put("state", jobState).put("detail", detail)
                )
                fallbackJob != null -> put(
                    "job",
                    JSONObject().put("id", fallbackJob.id).put("state", fallbackJob.state).put("detail", fallbackJob.detail)
                )
            }
        }

        return JSONObject().put("state", stateObj).toString()
    }
}
