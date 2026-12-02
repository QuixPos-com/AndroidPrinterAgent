package com.printeragentapp.printer.ble

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.ParcelUuid
import androidx.core.content.ContextCompat
import com.printeragentapp.model.PrinterErrors
import com.printeragentapp.model.PrinterInfo
import com.printeragentapp.model.PrinterTarget
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

object ZebraBleSpec {
    val PARSER_SERVICE_UUID: UUID = UUID.fromString("38eb4a80-c570-11e3-9507-0002a5d5c51b")
    val FROM_PRINTER_UUID: UUID = UUID.fromString("38eb4a81-c570-11e3-9507-0002a5d5c51b")
    val TO_PRINTER_UUID: UUID = UUID.fromString("38eb4a82-c570-11e3-9507-0002a5d5c51b")
    val ADVERTISED_SERVICE_UUID: UUID = UUID.fromString("0000fe79-0000-1000-8000-00805f9b34fb")

    val DIS_SERVICE_UUID: UUID = UUID.fromString("0000180a-0000-1000-8000-00805f9b34fb")
    val DIS_MODEL_CHAR_UUID: UUID = UUID.fromString("00002a24-0000-1000-8000-00805f9b34fb")
    val DIS_SERIAL_CHAR_UUID: UUID = UUID.fromString("00002a25-0000-1000-8000-00805f9b34fb")
    val GAP_SERVICE_UUID: UUID = UUID.fromString("00001800-0000-1000-8000-00805f9b34fb")
    val GAP_DEVICE_NAME_UUID: UUID = UUID.fromString("00002a00-0000-1000-8000-00805f9b34fb")
    val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

    const val DEFAULT_MTU = 23

    val MAC_OUI_PREFIXES = listOf(
        "34:14:B5",
        "AC:3F:A4",
        "00:07:4D",
        "D4:F5:47",
        "48:A4:93",
        "F0:5C:19"
    )
}

internal data class ResolvedBleDevice(
    val device: BluetoothDevice,
    val advertisedName: String
)

internal data class ActiveBlePrinterSnapshot(
    val address: String,
    val model: String,
    val serial: String
)

@SuppressLint("MissingPermission")
internal object BleScanner {

    fun hasPermissions(context: Context?): Boolean {
        val ctx = context ?: return false
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val scanGranted = ContextCompat.checkSelfPermission(ctx, Manifest.permission.BLUETOOTH_SCAN) ==
                PackageManager.PERMISSION_GRANTED
            val connectGranted = ContextCompat.checkSelfPermission(ctx, Manifest.permission.BLUETOOTH_CONNECT) ==
                PackageManager.PERMISSION_GRANTED
            scanGranted && connectGranted
        } else {
            true
        }
    }

    fun looksLikeZebra(
        name: String?,
        address: String,
        serviceUuids: List<ParcelUuid>? = null
    ): Boolean {
        if (serviceUuids != null) {
            val hasZebraUuid = serviceUuids.any {
                it.uuid == ZebraBleSpec.PARSER_SERVICE_UUID || it.uuid == ZebraBleSpec.ADVERTISED_SERVICE_UUID
            }
            if (hasZebraUuid) return true
        }

        val upperAddr = address.uppercase()
        if (ZebraBleSpec.MAC_OUI_PREFIXES.any { upperAddr.startsWith(it) }) {
            return true
        }

        val lowerName = (name ?: "").trim().lowercase()
        if (lowerName.isEmpty()) return false
        return lowerName.contains("zebra") ||
            lowerName.startsWith("zd") ||
            lowerName.startsWith("zq") ||
            lowerName.startsWith("zt") ||
            lowerName.startsWith("gk") ||
            lowerName.startsWith("gx") ||
            lowerName.startsWith("ql") ||
            lowerName.startsWith("imz") ||
            lowerName.startsWith("xx") ||
            (lowerName.length >= 10 && lowerName.startsWith("50j"))
    }

    fun resolveDevice(context: Context?, target: String, forceScan: Boolean = false): ResolvedBleDevice {
        val adapter = getBluetoothAdapter(context)
            ?: throw IllegalStateException("Bluetooth adapter not available")
        if (!adapter.isEnabled) {
            throw IllegalStateException("Bluetooth is turned off")
        }
        if (!hasPermissions(context)) {
            throw IllegalStateException("Bluetooth permissions not granted")
        }

        val clean = PrinterTarget.stripBluetoothPrefix(target)
        val lower = clean.lowercase()
        val mac = PrinterTarget.normalizeMac(clean)

        // 1. Direct MAC address resolution
        if (mac != null && BluetoothAdapter.checkBluetoothAddress(mac)) {
            if (forceScan) {
                val scanned = scanUntilMatch(adapter, 4000L) { dev, _, _ ->
                    dev.address.equals(mac, ignoreCase = true)
                }
                if (scanned != null) return scanned
            }
            return ResolvedBleDevice(adapter.getRemoteDevice(mac), "")
        }

        val isAuto = lower.isEmpty() || lower == "ble" || lower == "bluetooth" || lower == "auto"

        // 2. Check already-connected GATT devices and bonded devices
        findKnownCandidate(context, adapter, clean, isAuto)?.let { return it }

        // 3. Scan live BLE advertisements
        val scanned = scanUntilMatch(adapter, 5000L) { dev, scanName, uuids ->
            val addr = dev.address ?: ""
            if (isAuto) {
                looksLikeZebra(scanName, addr, uuids)
            } else {
                scanName.equals(clean, ignoreCase = true) ||
                    addr.equals(clean, ignoreCase = true) ||
                    (scanName.isNotEmpty() && scanName.lowercase().contains(lower))
            }
        }
        if (scanned != null) return scanned

        throw IllegalStateException("No Zebra BLE printer found matching \"$target\"")
    }

    fun scanPrinters(context: Context?, activeSnapshot: ActiveBlePrinterSnapshot?): List<PrinterInfo> {
        val adapter = getBluetoothAdapter(context) ?: return emptyList()
        if (!adapter.isEnabled || !hasPermissions(context)) {
            return emptyList()
        }

        val discoveredByMac = LinkedHashMap<String, String>()
        if (activeSnapshot != null && activeSnapshot.address.isNotEmpty()) {
            discoveredByMac[activeSnapshot.address] = activeSnapshot.model.ifEmpty { activeSnapshot.serial }
        }

        collectKnownZebraDevices(context, adapter, discoveredByMac)
        collectScannedZebraDevices(adapter, discoveredByMac)

        return discoveredByMac.map { (mac, advName) ->
            toDiscoveredPrinterInfo(mac, advName, activeSnapshot)
        }
    }

    private fun findKnownCandidate(
        context: Context?,
        adapter: BluetoothAdapter,
        cleanTarget: String,
        isAuto: Boolean
    ): ResolvedBleDevice? {
        val candidates = collectConnectedAndBondedDevices(context, adapter)
        for (dev in candidates) {
            val devName = safeDeviceName(dev)
            val devAddr = dev.address ?: ""
            val matched = if (isAuto) {
                looksLikeZebra(devName, devAddr)
            } else {
                devName.equals(cleanTarget, ignoreCase = true) || devAddr.equals(cleanTarget, ignoreCase = true)
            }
            if (matched) {
                return ResolvedBleDevice(dev, devName)
            }
        }
        return null
    }

    private fun collectKnownZebraDevices(
        context: Context?,
        adapter: BluetoothAdapter,
        discoveredByMac: MutableMap<String, String>
    ) {
        for (dev in collectConnectedAndBondedDevices(context, adapter)) {
            val addr = dev.address ?: continue
            val name = safeDeviceName(dev)
            if (looksLikeZebra(name, addr) && !discoveredByMac.containsKey(addr)) {
                discoveredByMac[addr] = name
            }
        }
    }

    private fun collectConnectedAndBondedDevices(
        context: Context?,
        adapter: BluetoothAdapter
    ): List<BluetoothDevice> {
        val devices = ArrayList<BluetoothDevice>()
        try {
            getBluetoothManager(context)?.getConnectedDevices(BluetoothProfile.GATT)?.let { devices.addAll(it) }
        } catch (_: Exception) {
        }
        try {
            adapter.bondedDevices?.let { devices.addAll(it) }
        } catch (_: Exception) {
        }
        return devices
    }

    private fun collectScannedZebraDevices(
        adapter: BluetoothAdapter,
        discoveredByMac: MutableMap<String, String>
    ) {
        val scanner = adapter.bluetoothLeScanner ?: return
        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                val dev = result.device ?: return
                val addr = dev.address ?: return
                val name = extractScanName(result, dev)
                val uuids = result.scanRecord?.serviceUuids
                if (looksLikeZebra(name, addr, uuids)) {
                    synchronized(discoveredByMac) {
                        if (!discoveredByMac.containsKey(addr) || discoveredByMac[addr].isNullOrEmpty()) {
                            discoveredByMac[addr] = name
                        }
                    }
                }
            }
        }

        try {
            scanner.startScan(null, buildLowLatencyScanSettings(), callback)
            Thread.sleep(4000)
        } catch (_: Exception) {
        } finally {
            try {
                scanner.stopScan(callback)
            } catch (_: Exception) {
            }
        }
    }

    private fun scanUntilMatch(
        adapter: BluetoothAdapter,
        timeoutMs: Long,
        matcher: (BluetoothDevice, String, List<ParcelUuid>?) -> Boolean
    ): ResolvedBleDevice? {
        val scanner = adapter.bluetoothLeScanner ?: return null
        var found: ResolvedBleDevice? = null
        val latch = CountDownLatch(1)

        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                val dev = result.device ?: return
                val scanName = extractScanName(result, dev)
                val uuids = result.scanRecord?.serviceUuids
                if (found == null && matcher(dev, scanName, uuids)) {
                    found = ResolvedBleDevice(dev, scanName)
                    latch.countDown()
                }
            }
        }

        try {
            scanner.startScan(null, buildLowLatencyScanSettings(), callback)
            latch.await(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (_: Exception) {
        } finally {
            try {
                scanner.stopScan(callback)
            } catch (_: Exception) {
            }
        }
        return found
    }

    private fun buildLowLatencyScanSettings(): ScanSettings {
        val builder = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
        if (Build.VERSION.SDK_INT >= 26) {
            builder.setPhy(ScanSettings.PHY_LE_ALL_SUPPORTED)
            builder.setLegacy(false)
        }
        return builder.build()
    }

    private fun toDiscoveredPrinterInfo(
        mac: String,
        advName: String,
        activeSnapshot: ActiveBlePrinterSnapshot?
    ): PrinterInfo {
        val bleTarget = "ble:$mac"
        if (
            activeSnapshot != null &&
            mac.equals(activeSnapshot.address, ignoreCase = true) &&
            activeSnapshot.serial.isNotEmpty()
        ) {
            return PrinterInfo(
                ip = bleTarget,
                serial = activeSnapshot.serial,
                model = activeSnapshot.model.ifEmpty { "Zebra BLE Printer" },
                type = "zpl",
                ready = true,
                status = "online",
                errors = PrinterErrors(unreachable = false)
            )
        }

        val serialGuess = if (advName.length in 6..24 && !advName.contains(" ")) advName else ""
        return PrinterInfo(
            ip = bleTarget,
            serial = serialGuess,
            model = advName.ifEmpty { "Zebra BLE Printer" },
            type = "zpl",
            ready = true,
            status = "online",
            errors = PrinterErrors(unreachable = false)
        )
    }

    private fun extractScanName(result: ScanResult, dev: BluetoothDevice): String {
        return result.scanRecord?.deviceName?.takeIf { it.isNotBlank() } ?: safeDeviceName(dev)
    }

    private fun safeDeviceName(dev: BluetoothDevice): String {
        return try { dev.name ?: "" } catch (_: Exception) { "" }
    }

    private fun getBluetoothManager(context: Context?): BluetoothManager? {
        return context?.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
    }

    private fun getBluetoothAdapter(context: Context?): BluetoothAdapter? {
        return getBluetoothManager(context)?.adapter
    }
}
