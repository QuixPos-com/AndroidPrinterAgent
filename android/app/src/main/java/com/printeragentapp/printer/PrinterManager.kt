package com.printeragentapp.printer

import com.printeragentapp.model.HostStatus
import com.printeragentapp.model.PrinterInfo
import com.printeragentapp.model.PrinterTarget
import com.printeragentapp.printer.ble.BlePrinterClient
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.ReentrantLock

/**
 * Coordinates thread-safe printer queries and print jobs across TCP ZPL, TCP ESC/POS,
 * and Zebra BLE transports, giving urgent print jobs preemption over background status polls.
 */
object PrinterManager {

    private data class CachedPrinterMeta(
        val model: String,
        val serial: String,
        val labelLength: Int?,
        val updatedAtMs: Long,
        val type: String = "zpl"
    )

    private const val FAST_POLL_CACHE_TTL_MS = 60_000L

    private val printerLock = ReentrantLock(true)
    private val urgentPrintCount = AtomicInteger(0)
    private val printing = AtomicBoolean(false)
    private val cachedMeta = ConcurrentHashMap<String, CachedPrinterMeta>()

    fun isPrinting(): Boolean = printing.get()

    fun setPrinting(active: Boolean) {
        printing.set(active)
        if (active) {
            BlePrinterClient.abortActiveQuery()
        }
    }

    fun isPrintPending(): Boolean = urgentPrintCount.get() > 0 || printing.get()

    fun isPrintBusy(): Boolean = isPrinting() || isPrintPending()

    fun clearCache() {
        cachedMeta.clear()
    }

    fun retainCacheFor(activeTargets: Collection<String>) {
        val activeSet = activeTargets.map { it.trim() }.filter { it.isNotEmpty() }.toSet()
        cachedMeta.keys.retainAll(activeSet)
        for ((target, meta) in cachedMeta) {
            cachedMeta[target] = meta.copy(updatedAtMs = 0L)
        }
    }

    internal fun cacheMetadata(target: String, info: PrinterInfo, updatedAtMs: Long = System.currentTimeMillis()) {
        cachedMeta[target] = CachedPrinterMeta(
            model = info.model,
            serial = info.serial,
            labelLength = info.labelLength,
            updatedAtMs = updatedAtMs,
            type = info.type.ifEmpty { "zpl" }
        )
    }

    fun tryQueryPrinterInfo(target: String): Pair<PrinterInfo, Boolean> {
        if (isPrintBusy() || !printerLock.tryLock()) {
            return Pair(PrinterInfo(ip = target), false)
        }
        return try {
            if (isPrintBusy()) {
                Pair(PrinterInfo(ip = target), false)
            } else {
                Pair(queryPrinterInfoLocked(target), true)
            }
        } finally {
            printerLock.unlock()
        }
    }

    fun queryPrinterInfo(target: String): PrinterInfo {
        if (isPrintBusy()) {
            val cached = cachedMeta[target]
            return PrinterInfo.printing(
                ip = target,
                model = cached?.model ?: "",
                serial = cached?.serial ?: "",
                labelLength = cached?.labelLength,
                type = cached?.type ?: "zpl"
            )
        }
        printerLock.lock()
        return try {
            queryPrinterInfoLocked(target)
        } finally {
            printerLock.unlock()
        }
    }

    /**
     * Queries an unpolled printer's identity on demand during job target resolution,
     * even when the job worker has already marked printing active.
     */
    fun queryPrinterInfoForRouting(target: String): PrinterInfo {
        BlePrinterClient.abortActiveQuery()
        printerLock.lock()
        return try {
            queryPrinterInfoLocked(target)
        } finally {
            printerLock.unlock()
        }
    }

    fun queryStatus(target: String): HostStatus {
        if (isPrintBusy()) {
            return HostStatus(printingFormat = true)
        }
        printerLock.lock()
        return try {
            if (PrinterTarget.isBluetooth(target)) {
                BlePrinterClient.queryStatusLocked(target, ::isPrintBusy)
            } else {
                val (host, port) = PrinterTarget.parseHostPort(target)
                ZplTcpClient.queryHostStatus(host, port)
            }
        } finally {
            printerLock.unlock()
        }
    }

    fun sendZpl(target: String, zpl: String) {
        urgentPrintCount.incrementAndGet()
        BlePrinterClient.abortActiveQuery()
        printerLock.lock()
        try {
            if (PrinterTarget.isBluetooth(target)) {
                BlePrinterClient.sendZplLocked(target, zpl)
            } else {
                val (host, port) = PrinterTarget.parseHostPort(target)
                ZplTcpClient.sendRaw(host, port, zpl)
            }
        } finally {
            urgentPrintCount.decrementAndGet()
            printerLock.unlock()
        }
    }

    fun sendEscPos(target: String, payload: ByteArray) {
        if (PrinterTarget.isBluetooth(target)) {
            throw IllegalArgumentException("ESC/POS is not supported over Zebra BLE target $target")
        }
        urgentPrintCount.incrementAndGet()
        BlePrinterClient.abortActiveQuery()
        printerLock.lock()
        try {
            val (host, port) = PrinterTarget.parseHostPort(target)
            EscPosProtocol.sendRaw(host, port, payload)
        } finally {
            urgentPrintCount.decrementAndGet()
            printerLock.unlock()
        }
    }

    fun scanLocalPrinters(): List<PrinterInfo> = PrinterDiscovery.scanAll()

    private fun queryPrinterInfoLocked(target: String): PrinterInfo {
        if (target.isBlank()) return PrinterInfo.offline(target)
        if (PrinterTarget.isBluetooth(target)) {
            return BlePrinterClient.queryPrinterInfoLocked(target, ::isPrintBusy)
        }

        val (host, port) = PrinterTarget.parseHostPort(target)
        val cached = cachedMeta[target]

        if (cached?.type == "escpos") {
            return queryKnownEscPos(target, cached)
        }
        if (cached?.type == "zpl" && cached.model.isNotEmpty()) {
            return queryKnownZpl(target, host, port, cached)
        }

        // Unknown printer type: probe ESC/POS first because ESC/POS GS I bytes are ignored by ZPL
        // printers, whereas sending ZPL text to an Epson ESC/POS printer pollutes its buffer.
        val escRes = EscPosProtocol.queryInternal(target, connectTimeoutMs = 1200, readTimeoutMs = 800)
        if (escRes.info != null) {
            cacheMetadata(target, escRes.info)
            return escRes.info
        }
        if (!escRes.connected) {
            return PrinterInfo.offline(target)
        }

        return queryAndMergeZpl(target, host, port, cached)
    }

    private fun queryKnownEscPos(target: String, cached: CachedPrinterMeta): PrinterInfo {
        val escInfo = EscPosProtocol.query(target, connectTimeoutMs = 1500, readTimeoutMs = 1200)
        if (escInfo != null) {
            cacheMetadata(target, escInfo)
            return escInfo
        }
        return PrinterInfo.offline(target, type = "escpos").copy(
            model = cached.model,
            serial = cached.serial
        )
    }

    private fun queryKnownZpl(
        target: String,
        host: String,
        port: Int,
        cached: CachedPrinterMeta
    ): PrinterInfo {
        val info = queryAndMergeZpl(target, host, port, cached)
        return if (info.errors.unreachable) {
            info.copy(model = cached.model, serial = cached.serial)
        } else {
            info
        }
    }

    private fun queryAndMergeZpl(
        target: String,
        host: String,
        port: Int,
        cached: CachedPrinterMeta?
    ): PrinterInfo {
        val now = System.currentTimeMillis()
        val useFastPoll = cached != null &&
            cached.model.isNotEmpty() &&
            cached.serial.isNotEmpty() &&
            (now - cached.updatedAtMs) < FAST_POLL_CACHE_TTL_MS

        val parsed = ZplTcpClient.queryInfo(target, host, port, useFastPoll, ::isPrintPending)
            ?: return PrinterInfo.offline(target)

        val merged = parsed.copy(
            model = parsed.model.ifEmpty { cached?.model ?: "" },
            serial = parsed.serial.ifEmpty { cached?.serial ?: "" },
            labelLength = parsed.labelLength ?: cached?.labelLength
        )
        if (merged.model.isNotEmpty() || merged.serial.isNotEmpty()) {
            val timestamp = if (useFastPoll) (cached?.updatedAtMs ?: now) else now
            cacheMetadata(target, merged, updatedAtMs = timestamp)
        }
        return merged
    }
}
