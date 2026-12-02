package com.printeragentapp.agent

import com.printeragentapp.backend.BackendApiClient
import com.printeragentapp.model.JobReport
import com.printeragentapp.model.PrinterInfo
import com.printeragentapp.printer.PrinterManager
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean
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

    private val pollMu = ReentrantLock()
    private val stateMu = ReentrantLock()
    private val pollSignal = Object()
    private val forceNextReport = AtomicBoolean(true)

    @Volatile private var lastPostedBody = ""
    @Volatile private var lastPostedTime = 0L

    fun wake() {
        synchronized(pollSignal) {
            pollSignal.notifyAll()
        }
    }

    fun onPrintersReconnected() {
        forceNextReport.set(true)
        wake()
    }

    fun start() {
        Thread({ pollerLoop() }, "ZebraPrinterPoller").apply {
            isDaemon = true
            start()
        }
    }

    fun sendPrinterStateUpstream() {
        val printers = engine.getPrinters()
        if (printers.isEmpty()) return

        lastPostedBody = ""
        ensurePrintersPolled(printers)

        engine.logf("Sending printer state upstream after SSE connection...")
        postStatePayload(jobId = "", jobState = "", detail = "", force = false)
    }

    private fun ensurePrintersPolled(printers: List<String>) {
        pollMu.lock()
        try {
            printers.forEachIndexed { index, target ->
                val existing = engine.getPrinterInfo(target)
                if (existing == null || !existing.isPolled) {
                    val info = PrinterManager.queryPrinterInfo(target)
                    if (index == 0) {
                        engine.updatePrimaryPrinterInfo(info)
                        engine.setLastFault(info.errors.toFaultDescription())
                    } else {
                        engine.updateSecondaryPrinterInfo(target, info)
                    }
                    engine.broadcastEvent("printer", info.toJson())
                }
            }
        } finally {
            pollMu.unlock()
        }
    }

    fun postStatePayload(jobId: String, jobState: String, detail: String, force: Boolean) {
        stateMu.lock()
        try {
            val cfgSnap = engine.getConfigSnapshot()
            if (cfgSnap.token.isEmpty() || !engine.isBackendConnected()) return

            val primaryInfo = engine.getPrimaryPrinterInfo()
            val printers = engine.getPrinters()
            val bodyStr = buildUpstreamStatePayload(
                printers = printers,
                printerLookup = engine::getPrinterInfo,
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
                val postResult = apiClient.postPrinterState(cfgSnap, bodyStr)
                if (postResult.statusCode < 300) {
                    engine.applyAssignedPrinterIds(postResult.assignedPrinters)
                    val labelLenStr = primaryInfo.labelLength?.toString() ?: "null"
                    val pType = primaryInfo.type.ifEmpty { "zpl" }
                    engine.logf(
                        "Posted printer state upstream: HTTP ${postResult.statusCode} " +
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
                    val updated = pollConfiguredPrinters(lastPrimaryInfo)
                    if (updated != null) {
                        lastPrimaryInfo = updated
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

    private fun pollConfiguredPrinters(lastPrimaryInfo: PrinterInfo): PrinterInfo? {
        if (shouldPausePolling()) return null
        val printers = engine.getPrinters()
        if (printers.isEmpty()) {
            if (forceNextReport.compareAndSet(true, false) && engine.isPaired() && engine.isBackendConnected()) {
                Thread { postStatePayload("", "", "", force = true) }.start()
            }
            return null
        }

        val primaryInfo: PrinterInfo
        val secondaryChanged: Boolean
        pollMu.lock()
        try {
            if (shouldPausePolling()) return null
            val primaryTarget = printers[0]
            val (queriedPrimary, primaryOk) = PrinterManager.tryQueryPrinterInfo(primaryTarget)
            if (!primaryOk) return null

            primaryInfo = engine.updatePrimaryPrinterInfo(queriedPrimary)
            secondaryChanged = pollSecondaryPrinters(printers.drop(1))
            engine.setLastFault(primaryInfo.errors.toFaultDescription())
        } finally {
            pollMu.unlock()
        }

        val forceReport = forceNextReport.compareAndSet(true, false)
        if (!forceReport && !secondaryChanged && lastPrimaryInfo == primaryInfo) {
            return primaryInfo
        }

        engine.broadcastEvent("printer", primaryInfo.toJson())
        logPrinterStatus(primaryInfo)

        if (engine.isPaired() && engine.isBackendConnected()) {
            Thread { postStatePayload("", "", "", force = false) }.start()
        }
        return primaryInfo
    }

    private fun pollSecondaryPrinters(secondaries: List<String>): Boolean {
        var anyChanged = false
        for (target in secondaries) {
            if (shouldPausePolling()) break
            val (secInfo, secOk) = PrinterManager.tryQueryPrinterInfo(target)
            if (secOk && engine.updateSecondaryPrinterInfo(target, secInfo)) {
                anyChanged = true
                engine.broadcastEvent("printer", secInfo.toJson())
            }
        }
        return anyChanged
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

    internal fun buildUpstreamStatePayload(
        printers: List<String>,
        printerLookup: (String) -> PrinterInfo?,
        fault: String,
        jobId: String,
        jobState: String,
        detail: String,
        fallbackJob: JobReport?
    ): String {
        val anyTargetPolled = printers.any { printerLookup(it)?.isPolled == true }
        val includePrinters = printers.isEmpty() || anyTargetPolled || jobId.isEmpty()

        val printersJson = JSONArray()
        for (target in printers) {
            val pInfo = printerLookup(target) ?: continue
            if (!pInfo.isPolled || !pInfo.hasIdentity) continue
            printersJson.put(pInfo.toUpstreamJson())
        }

        val stateObj = JSONObject().apply {
            if (includePrinters) {
                put("printers", printersJson)
            }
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
