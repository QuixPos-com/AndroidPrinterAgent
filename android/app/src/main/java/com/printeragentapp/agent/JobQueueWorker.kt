package com.printeragentapp.agent

import com.printeragentapp.backend.BackendApiClient
import com.printeragentapp.model.PrintJob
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

    fun handleJobCreated(jobId: Int, agentPrinterId: Int, inlineData: String) {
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
                { apiClient.fetchJobPayload(engine.getConfigSnapshot(), jobId) },
                prefetchExecutor
            )
        } else null

        val job = PrintJob(
            id = jobId.toString(),
            backendJobId = jobId,
            agentPrinterId = agentPrinterId,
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
        val target = engine.getPrinters().firstOrNull().orEmpty()
        if (target.isEmpty()) {
            engine.reportJobState(job.id, "error", "no printer IP configured")
            return
        }

        if (!transmitZpl(job.id, target, job.zpl)) return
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

        val zpl = resolveBackendPayload(job) ?: run {
            finishJob(jobId)
            return
        }

        if (cancelledJobs.containsKey(jobId)) {
            engine.logf("Job $jobId was cancelled during fetch, discarding.")
            finishJob(jobId)
            return
        }

        val target = engine.getPrinters().firstOrNull().orEmpty()
        if (target.isEmpty()) {
            engine.logf("Failed to execute job $jobId: no printer IP configured")
            jobStatusExecutor.execute { apiClient.patchJobFailed(engine.getConfigSnapshot(), jobId) }
            engine.reportJobState(job.id, "error", "no printer IP configured")
            finishJob(jobId)
            return
        }

        jobStatusExecutor.execute { apiClient.markJobProcessing(engine.getConfigSnapshot(), jobId) }
        engine.reportJobState(job.id, "processing", "")

        if (!transmitZpl(job.id, target, zpl)) {
            jobStatusExecutor.execute { apiClient.patchJobFailed(engine.getConfigSnapshot(), jobId) }
            finishJob(jobId)
            return
        }

        jobStatusExecutor.execute { apiClient.markJobCompleted(engine.getConfigSnapshot(), jobId) }
        engine.reportJobState(job.id, "completed", "")
        engine.logf("Job $jobId successfully completed.")
        finishJob(jobId)
    }

    private fun resolveBackendPayload(job: PrintJob): String? {
        if (job.zpl.isNotEmpty()) return job.zpl
        val jobId = job.backendJobId
        return try {
            val prefetched = job.payloadFuture
            if (prefetched != null) {
                try {
                    prefetched.get(10, TimeUnit.SECONDS)
                } catch (e: Exception) {
                    throw (e.cause ?: e)
                }
            } else {
                apiClient.fetchJobPayload(engine.getConfigSnapshot(), jobId)
            }
        } catch (e: Throwable) {
            engine.logf("Failed to fetch payload for job $jobId: ${e.message}")
            jobStatusExecutor.execute { apiClient.patchJobFailed(engine.getConfigSnapshot(), jobId) }
            engine.reportJobState(job.id, "error", "fetch failed: ${e.message}")
            null
        }
    }

    private fun transmitZpl(jobLabel: String, target: String, zpl: String): Boolean {
        engine.logf("Writing print job $jobLabel (${zpl.length} bytes) to printer $target...")
        val startTime = System.currentTimeMillis()
        return try {
            PrinterManager.sendZpl(target, zpl)
            val elapsed = System.currentTimeMillis() - startTime
            engine.logf("Time spent sending job $jobLabel to printer $target: ${elapsed}ms")
            true
        } catch (e: Exception) {
            val elapsed = System.currentTimeMillis() - startTime
            engine.logf("Failed to send job $jobLabel to printer $target after ${elapsed}ms: ${e.message}")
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
