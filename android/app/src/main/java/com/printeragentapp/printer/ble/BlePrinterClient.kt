package com.printeragentapp.printer.ble

import android.annotation.SuppressLint
import android.content.Context
import com.printeragentapp.model.HostStatus
import com.printeragentapp.model.PrinterErrors
import com.printeragentapp.model.PrinterInfo
import com.printeragentapp.model.PrinterTarget
import com.printeragentapp.printer.ZplParser
import java.util.concurrent.locks.ReentrantLock

@SuppressLint("MissingPermission")
object BlePrinterClient {

    private const val FAST_POLL_CMD = "~HQES\r\n~HS\r\n"
    private const val FULL_POLL_CMD =
        "~HQES\r\n~HS\r\n" +
            "! U1 getvar \"zpl.label_length\"\r\n" +
            "! U1 getvar \"head.latch\"\r\n" +
            "! U1 getvar \"device.pause\"\r\n" +
            "! U1 getvar \"device.unique_id\"\r\n" +
            "! U1 getvar \"device.product_name\"\r\n"
    private const val STATUS_QUERY_CMD =
        "~HS~HQES\r\n! U1 getvar \"head.latch\"\r\n! U1 getvar \"device.pause\"\r\n"
    private const val HH_CONFIG_CMD = "^XA^HH^XZ\r\n"
    private const val FULL_POLL_TTL_MS = 60_000L

    @Volatile private var appContext: Context? = null
    @Volatile private var logSink: (String) -> Unit = {}
    @Volatile private var activeSession: BleGattSession? = null

    private val mu = ReentrantLock(true)
    private var lastAddress: String = ""
    private var resolvedName: String = ""
    private var deviceModel: String = ""
    private var deviceSerial: String = ""
    private var cachedLabelLength: Int? = null
    private var hhLabelLengthQueried: Boolean = false
    private var lastFullBlePollMs: Long = 0L

    fun init(context: Context, logger: (String) -> Unit = {}) {
        appContext = context.applicationContext
        logSink = logger
    }

    fun hasPermissions(context: Context? = appContext): Boolean {
        return BleScanner.hasPermissions(context)
    }

    fun abortActiveQuery() {
        activeSession?.abortActiveQuery()
    }

    fun disconnect() {
        mu.lock()
        try {
            disconnectLocked()
        } finally {
            mu.unlock()
        }
    }

    fun queryPrinterInfoLocked(target: String, isPrintBusy: () -> Boolean): PrinterInfo {
        val offlineInfo = PrinterInfo.offline(target)
        if (isPrintBusy()) return offlineInfo

        mu.lock()
        try {
            if (isPrintBusy()) return offlineInfo
            val session = ensureConnectedLocked(target)
            if (isPrintBusy()) return offlineInfo

            val response = pollPrinterResponseLocked(session, isPrintBusy)
            val parsed = if (response.isNotBlank()) {
                ZplParser.parsePrinterData(target, response)
            } else {
                PrinterInfo(
                    ip = target,
                    type = "zpl",
                    status = "online",
                    ready = true,
                    errors = PrinterErrors(unreachable = false)
                )
            }

            val labelLength = resolveLabelLengthLocked(session, target, parsed.labelLength, isPrintBusy)
            updateCachedIdentity(parsed)

            return parsed.copy(
                model = selectBestModel(parsed.model),
                serial = deviceSerial.ifEmpty { parsed.serial },
                labelLength = labelLength
            )
        } catch (e: Exception) {
            logSink("BLE connect/status check failed for $target: ${e.message}")
            disconnectLocked()
            return offlineInfo
        } finally {
            mu.unlock()
        }
    }

    fun sendZplLocked(target: String, zpl: String) {
        mu.lock()
        try {
            val session = ensureConnectedLocked(target)
            session.requestHighPriority()
            session.writeChunks(zpl.toByteArray(Charsets.UTF_8))
        } finally {
            mu.unlock()
        }
    }

    fun queryStatusLocked(target: String, isPrintBusy: () -> Boolean): HostStatus {
        if (isPrintBusy()) {
            return HostStatus(printingFormat = true)
        }
        mu.lock()
        try {
            val session = ensureConnectedLocked(target)
            val resp = session.queryResponse(
                cmd = STATUS_QUERY_CMD,
                timeoutMs = 1000L,
                expectSgd = true,
                shouldAbort = isPrintBusy
            )
            return if (resp.isBlank()) HostStatus() else ZplParser.parseHostStatus(resp)
        } catch (e: Exception) {
            logSink("BLE queryStatus failed for $target: ${e.message}")
            return HostStatus()
        } finally {
            mu.unlock()
        }
    }

    fun scanPrinters(): List<PrinterInfo> {
        val snapshot = mu.lock().let {
            try {
                val sess = activeSession
                if (sess != null && sess.isConnected && lastAddress.isNotEmpty()) {
                    ActiveBlePrinterSnapshot(
                        address = lastAddress,
                        model = deviceModel,
                        serial = deviceSerial
                    )
                } else {
                    null
                }
            } finally {
                mu.unlock()
            }
        }
        return BleScanner.scanPrinters(appContext, snapshot)
    }

    private fun pollPrinterResponseLocked(
        session: BleGattSession,
        isPrintBusy: () -> Boolean
    ): String {
        val now = System.currentTimeMillis()
        val hasFreshStaticInfo = deviceModel.isNotEmpty() &&
            deviceSerial.isNotEmpty() &&
            (cachedLabelLength != null || hhLabelLengthQueried) &&
            (now - lastFullBlePollMs) < FULL_POLL_TTL_MS

        return if (hasFreshStaticInfo) {
            session.queryResponse(FAST_POLL_CMD, timeoutMs = 600L, expectSgd = false, shouldAbort = isPrintBusy)
        } else {
            lastFullBlePollMs = now
            session.queryResponse(FULL_POLL_CMD, timeoutMs = 1500L, expectSgd = true, shouldAbort = isPrintBusy)
        }
    }

    private fun resolveLabelLengthLocked(
        session: BleGattSession,
        target: String,
        parsedLength: Int?,
        isPrintBusy: () -> Boolean
    ): Int? {
        if (parsedLength != null) {
            cachedLabelLength = parsedLength
            return parsedLength
        }
        if (cachedLabelLength != null) {
            return cachedLabelLength
        }
        if (session.isConnected && !hhLabelLengthQueried && !isPrintBusy()) {
            hhLabelLengthQueried = true
            val hhResp = session.queryResponse(
                cmd = HH_CONFIG_CMD,
                timeoutMs = 1200L,
                expectSgd = false,
                shouldAbort = isPrintBusy
            )
            if (hhResp.isNotBlank()) {
                val hhLength = ZplParser.parsePrinterData(target, hhResp).labelLength
                if (hhLength != null) {
                    cachedLabelLength = hhLength
                    return hhLength
                }
            }
        }
        return null
    }

    private fun updateCachedIdentity(parsed: PrinterInfo) {
        if (deviceModel.isEmpty() && ZplParser.isValidModelName(parsed.model)) {
            deviceModel = parsed.model
        }
        if (deviceSerial.isEmpty() && parsed.serial.isNotEmpty()) {
            deviceSerial = parsed.serial
        }
    }

    private fun selectBestModel(parsedModel: String): String = when {
        ZplParser.isValidModelName(deviceModel) -> deviceModel
        ZplParser.isValidModelName(parsedModel) -> parsedModel
        ZplParser.isValidModelName(resolvedName) -> resolvedName
        else -> "Zebra BLE Printer"
    }

    private fun ensureConnectedLocked(target: String): BleGattSession {
        val current = activeSession
        if (current != null && current.target == target && current.isReady) {
            return current
        }

        disconnectLocked()
        val ctx = appContext ?: throw IllegalStateException("BlePrinterClient context not initialized")

        var resolved = BleScanner.resolveDevice(ctx, target, forceScan = false)
        var lastError = tryOpenSessionLocked(ctx, resolved, target)
        if (lastError != null && PrinterTarget.normalizeMac(target) != null) {
            resolved = BleScanner.resolveDevice(ctx, target, forceScan = true)
            lastError = tryOpenSessionLocked(ctx, resolved, target)
        }

        if (lastError != null) throw lastError
        return activeSession ?: throw IllegalStateException("BLE session unavailable after connect")
    }

    private fun tryOpenSessionLocked(
        context: Context,
        resolved: ResolvedBleDevice,
        target: String
    ): Exception? {
        val newAddress = resolved.device.address ?: ""
        if (!lastAddress.equals(newAddress, ignoreCase = true)) {
            lastAddress = newAddress
            deviceModel = ""
            deviceSerial = ""
            cachedLabelLength = null
            hhLabelLengthQueried = false
            lastFullBlePollMs = 0L
        }

        val initialName = resolved.advertisedName.ifEmpty {
            try { resolved.device.name ?: "" } catch (_: Exception) { "" }
        }
        if (initialName.isNotEmpty()) {
            resolvedName = initialName
        }

        val session = BleGattSession(target = target, address = newAddress, logger = logSink)
        activeSession = session
        return try {
            val identity = session.connect(
                context = context,
                device = resolved.device,
                seedModel = deviceModel,
                seedSerial = deviceSerial,
                seedName = resolvedName
            )
            deviceModel = identity.model
            deviceSerial = identity.serial
            resolvedName = identity.resolvedName
            null
        } catch (e: Exception) {
            session.close()
            activeSession = null
            e
        }
    }

    private fun disconnectLocked() {
        activeSession?.close()
        activeSession = null
    }
}
