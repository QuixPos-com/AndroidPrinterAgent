package com.printeragentapp.agent

import com.printeragentapp.backend.BackendApiClient
import com.printeragentapp.model.BackendJobDetail
import com.printeragentapp.model.PrintJob
import com.printeragentapp.model.normalizePrinterType
import com.printeragentapp.printer.EscPosProtocol
import com.printeragentapp.printer.PrinterManager
import com.printeragentapp.printer.ble.BlePrinterClient
import org.json.JSONObject
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

internal class JobQueueWorker(
    private val engine: AgentEngine,
    private val apiClient: BackendApiClient
) {

    companion object {
        private const val QUEUE_CAPACITY = 256
        private const val JOB_HISTORY_EXPIRY_MS = 10 * 60 * 1000L
        private const val DIRECT_JOB_SETTLE_MS = 2000L
    }

    private val jobsQueue = LinkedBlockingQueue<PrintJob>(QUEUE_CAPACITY)
    private val activeJobs = ConcurrentHashMap<Int, Boolean>()
    private val cancelledJobs = ConcurrentHashMap<Int, Long>()
    private val completedJobs = ConcurrentHashMap<Int, Long>()

    private val prefetchExecutor = Executors.newCachedThreadPool { r ->
        Thread(r, "ZebraJobPrefetch").apply { isDaemon = true }
    }
    private val jobStatusExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "ZebraJobStatus").apply { isDaemon = true }
    }

    fun hasPendingOrActiveJobs(): Boolean {
        return jobsQueue.isNotEmpty() || activeJobs.isNotEmpty()
    }

    fun enqueueJob(job: PrintJob) {
        engine.reportJobState(job.id, "queued", "")
        if (!jobsQueue.offer(job)) {
            engine.reportJobState(job.id, "error", "agent queue full")
        }
    }

    fun start() {
        Thread({ workerLoop() }, "ZebraJobWorker").apply {
            isDaemon = true
            priority = Thread.MAX_PRIORITY
            start()
        }
    }

    fun handleJobCreated(
        jobId: Int,
        agentPrinterId: Int,
        jobType: String = "",
        printerType: String = "",
        printerModel: String = "",
        printerSerial: String = "",
        inlineData: String = ""
    ) {
        if (jobId <= 0) return
        if (activeJobs.containsKey(jobId) || completedJobs.containsKey(jobId)) return
        if (cancelledJobs.containsKey(jobId)) {
            engine.logf("Job $jobId was cancelled, skipping creation.")
            return
        }

        activeJobs[jobId] = true
        engine.markPrintActivity()
        BlePrinterClient.abortActiveQuery()

        val prefetchFuture = if (inlineData.isEmpty()) {
            CompletableFuture.supplyAsync(
                { apiClient.fetchBackendJob(engine.getConfigSnapshot(), jobId) },
                prefetchExecutor
            )
        } else null

        val job = PrintJob(
            id = jobId.toString(),
            backendJobId = jobId,
            agentPrinterId = agentPrinterId,
            type = normalizePrinterType(jobType),
            printerType = normalizePrinterType(printerType),
            printerModel = printerModel,
            printerSerial = printerSerial,
            zpl = inlineData,
            payloadFuture = prefetchFuture
        )
        if (!jobsQueue.offer(job)) {
            engine.logf("Agent job queue full, cannot enqueue job $jobId")
            prefetchFuture?.cancel(true)
            jobStatusExecutor.execute { apiClient.patchJobFailed(engine.getConfigSnapshot(), jobId) }
            finishJob(jobId)
        }
    }

    fun cancelJob(jobId: Int) {
        val now = System.currentTimeMillis()
        cancelledJobs[jobId] = now
        activeJobs.remove(jobId)
        pruneExpiredHistory(now)
        engine.logf("Job $jobId cancelled by user.")
        engine.broadcastEvent("job", JSONObject().put("id", jobId.toString()).put("state", "cancelled"))
    }

    fun drainBacklog() {
        try {
            val pending = apiClient.fetchPendingJobs(engine.getConfigSnapshot())
            if (pending.isNotEmpty()) {
                engine.logf("Processing ${pending.size} pending jobs from backlog...")
                for (job in pending) {
                    handleJobCreated(
                        jobId = job.id,
                        agentPrinterId = job.agentPrinterId,
                        jobType = job.type,
                        printerType = job.printerType,
                        printerModel = job.printerModel,
                        printerSerial = job.printerSerial,
                        inlineData = job.data
                    )
                }
            }
        } catch (e: Exception) {
            engine.logf("drainBacklog error: ${e.message}")
        }
    }

    private fun workerLoop() {
        while (engine.isRunning()) {
            val job = try {
                jobsQueue.poll(1, TimeUnit.SECONDS)
            } catch (_: InterruptedException) {
                null
            } ?: continue

            engine.setPrinting(true)
            PrinterManager.setPrinting(true)
            engine.markPrintActivity()
            try {
                if (job.isBackendJob) {
                    runBackendJob(job)
                } else {
                    runDirectJob(job)
                }
            } finally {
                engine.markPrintActivity()
                engine.setPrinting(false)
                PrinterManager.setPrinting(false)
            }
        }
    }

    private fun runDirectJob(job: PrintJob) {
        val effectiveType = normalizePrinterType(job.type)
            .ifEmpty { normalizePrinterType(job.printerType) }
            .ifEmpty { "zpl" }

        val resolved = engine.resolveTargetForJob(
            explicitTarget = job.target,
            agentPrinterId = job.agentPrinterId,
            serial = job.printerSerial,
            model = job.printerModel,
            expectedType = effectiveType,
            isBackendJob = false
        )
        if (resolved == null || resolved.target.isEmpty()) {
            engine.reportJobState(job.id, "error", "no matching $effectiveType printer configured")
            return
        }

        if (!transmitPayload(job.id, resolved.target, effectiveType, job.zpl)) return
        engine.reportJobState(job.id, "sent", "")

        try {
            Thread.sleep(DIRECT_JOB_SETTLE_MS)
        } catch (_: InterruptedException) {
            return
        }
        engine.reportJobState(job.id, "done", "")
    }

    private fun runBackendJob(job: PrintJob) {
        val jobId = job.backendJobId
        if (cancelledJobs.containsKey(jobId)) {
            engine.logf("Job $jobId was cancelled before execution, discarding.")
            finishJob(jobId)
            return
        }

        BlePrinterClient.abortActiveQuery()

        val detail = resolveBackendJobDetail(job) ?: run {
            finishJob(jobId)
            return
        }

        if (cancelledJobs.containsKey(jobId)) {
            engine.logf("Job $jobId was cancelled during fetch, discarding.")
            finishJob(jobId)
            return
        }

        val effectiveType = normalizePrinterType(detail.type)
            .ifEmpty { normalizePrinterType(detail.printerType) }
            .ifEmpty { "zpl" }

        val resolved = engine.resolveTargetForJob(
            explicitTarget = job.target,
            agentPrinterId = detail.agentPrinterId,
            serial = detail.printerSerial,
            model = detail.printerModel,
            expectedType = effectiveType,
            isBackendJob = true
        )
        if (resolved == null || resolved.target.isEmpty()) {
            val reason = "target printer not found " +
                "(agentprinterId=${detail.agentPrinterId}, serial=\"${detail.printerSerial}\", " +
                "model=\"${detail.printerModel}\", type=\"$effectiveType\")"
            engine.logf("Failed to execute job $jobId: $reason")
            jobStatusExecutor.execute { apiClient.patchJobFailed(engine.getConfigSnapshot(), jobId) }
            engine.reportJobState(job.id, "error", reason)
            finishJob(jobId)
            return
        }

        val targetInfo = resolved.info?.takeIf { it.isPolled }
            ?: PrinterManager.queryPrinterInfoForRouting(resolved.target).also { queried ->
                if (engine.getPrinters().firstOrNull() == resolved.target) {
                    engine.updatePrimaryPrinterInfo(queried)
                } else {
                    engine.updateSecondaryPrinterInfo(resolved.target, queried)
                }
            }

        val actualPrinterType = normalizePrinterType(targetInfo.type).ifEmpty { "zpl" }
        if (targetInfo.isPolled && !targetInfo.errors.unreachable && actualPrinterType != effectiveType) {
            val mismatch = "job type \"$effectiveType\" does not match printer ${resolved.target} type \"$actualPrinterType\""
            engine.logf("Failed to execute job $jobId: $mismatch")
            jobStatusExecutor.execute { apiClient.patchJobFailed(engine.getConfigSnapshot(), jobId) }
            engine.reportJobState(job.id, "error", mismatch)
            finishJob(jobId)
            return
        }

        jobStatusExecutor.execute { apiClient.markJobProcessing(engine.getConfigSnapshot(), jobId) }
        engine.reportJobState(job.id, "processing", "")

        if (!transmitPayload(job.id, resolved.target, effectiveType, detail.data)) {
            jobStatusExecutor.execute { apiClient.patchJobFailed(engine.getConfigSnapshot(), jobId) }
            finishJob(jobId)
            return
        }

        jobStatusExecutor.execute { apiClient.markJobCompleted(engine.getConfigSnapshot(), jobId) }
        engine.reportJobState(job.id, "completed", "")
        engine.logf("Job $jobId successfully completed on printer ${resolved.target} ($effectiveType).")
        finishJob(jobId)
    }

    private fun resolveBackendJobDetail(job: PrintJob): BackendJobDetail? {
        val jobId = job.backendJobId
        if (job.zpl.isNotEmpty()) {
            return BackendJobDetail(
                id = jobId,
                agentPrinterId = job.agentPrinterId,
                type = job.type,
                printerType = job.printerType,
                printerModel = job.printerModel,
                printerSerial = job.printerSerial,
                data = job.zpl
            )
        }
        return try {
            val fetched = if (job.payloadFuture != null) {
                try {
                    job.payloadFuture.get(10, TimeUnit.SECONDS)
                } catch (e: Exception) {
                    throw (e.cause ?: e)
                }
            } else {
                apiClient.fetchBackendJob(engine.getConfigSnapshot(), jobId)
            }
            fetched.copy(
                agentPrinterId = if (fetched.agentPrinterId > 0) fetched.agentPrinterId else job.agentPrinterId,
                type = fetched.type.ifEmpty { job.type },
                printerType = fetched.printerType.ifEmpty { job.printerType },
                printerModel = fetched.printerModel.ifEmpty { job.printerModel },
                printerSerial = fetched.printerSerial.ifEmpty { job.printerSerial }
            )
        } catch (e: Throwable) {
            engine.logf("Failed to fetch payload for job $jobId: ${e.message}")
            jobStatusExecutor.execute { apiClient.patchJobFailed(engine.getConfigSnapshot(), jobId) }
            engine.reportJobState(job.id, "error", "fetch failed: ${e.message}")
            null
        }
    }

    private fun transmitPayload(jobLabel: String, target: String, effectiveType: String, payload: String): Boolean {
        val startTime = System.currentTimeMillis()
        return try {
            when (effectiveType) {
                "escpos" -> {
                    val bytes = EscPosProtocol.decodePayload(payload)
                    if (bytes.isEmpty()) {
                        throw IllegalArgumentException("empty ESC/POS payload")
                    }
                    engine.logf("Writing ESC/POS job $jobLabel (${bytes.size} bytes) to printer $target...")
                    PrinterManager.sendEscPos(target, bytes)
                }
                "zpl" -> {
                    if (payload.isEmpty()) {
                        throw IllegalArgumentException("empty ZPL payload")
                    }
                    engine.logf("Writing ZPL job $jobLabel (${payload.length} chars) to printer $target...")
                    PrinterManager.sendZpl(target, payload)
                }
                else -> throw IllegalArgumentException("unsupported printerjob type \"$effectiveType\"")
            }
            val elapsed = System.currentTimeMillis() - startTime
            engine.logf("Time spent sending job $jobLabel ($effectiveType) to printer $target: ${elapsed}ms")
            true
        } catch (e: Exception) {
            val elapsed = System.currentTimeMillis() - startTime
            engine.logf("Failed to send job $jobLabel ($effectiveType) to printer $target after ${elapsed}ms: ${e.message}")
            engine.reportJobState(jobLabel, "error", "send failed: ${e.message}")
            false
        }
    }

    private fun finishJob(jobId: Int) {
        val now = System.currentTimeMillis()
        activeJobs.remove(jobId)
        completedJobs[jobId] = now
        pruneExpiredHistory(now)
    }

    private fun pruneExpiredHistory(now: Long) {
        cancelledJobs.entries.removeIf { now - it.value > JOB_HISTORY_EXPIRY_MS }
        completedJobs.entries.removeIf { now - it.value > JOB_HISTORY_EXPIRY_MS }
    }
}
