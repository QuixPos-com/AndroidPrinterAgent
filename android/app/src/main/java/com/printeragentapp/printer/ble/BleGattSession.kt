package com.printeragentapp.printer.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.os.Build
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

internal data class BleDeviceIdentity(
    val model: String,
    val serial: String,
    val resolvedName: String
)

/**
 * Encapsulates a single synchronous BLE GATT connection to a Zebra Link-OS printer,
 * handling MTU negotiation, service discovery, CCCD notifications, DIS/GAP reads,
 * and chunked writes.
 */
@SuppressLint("MissingPermission")
internal class BleGattSession(
    val target: String,
    val address: String,
    private val logger: (String) -> Unit
) {
    private var gatt: BluetoothGatt? = null
    private var writeChar: BluetoothGattCharacteristic? = null
    private var fromPrinterChar: BluetoothGattCharacteristic? = null
    private val responseCollector = BleResponseCollector()

    @Volatile
    var isConnected: Boolean = false
        private set

    @Volatile
    var negotiatedMtu: Int = ZebraBleSpec.DEFAULT_MTU
        private set

    @Volatile private var connectLatch: CountDownLatch? = null
    @Volatile private var connectStatus: Int = BluetoothGatt.GATT_FAILURE
    @Volatile private var mtuLatch: CountDownLatch? = null
    @Volatile private var discoverLatch: CountDownLatch? = null
    @Volatile private var discoverStatus: Int = BluetoothGatt.GATT_FAILURE
    @Volatile private var descriptorLatch: CountDownLatch? = null
    @Volatile private var readLatch: CountDownLatch? = null
    @Volatile private var lastReadBytes: ByteArray? = null
    @Volatile private var writeLatch: CountDownLatch? = null
    @Volatile private var lastWriteStatus: Int = BluetoothGatt.GATT_FAILURE

    val isReady: Boolean
        get() = isConnected && gatt != null && writeChar != null

    fun connect(
        context: Context,
        device: BluetoothDevice,
        seedModel: String,
        seedSerial: String,
        seedName: String
    ): BleDeviceIdentity {
        val g = openGattConnection(context, device)
        negotiateMtu(g)
        discoverCharacteristics(g, device.address)
        fromPrinterChar?.let { enableNotificationsOrIndications(g, it) }

        val identity = readDeviceIdentity(g, seedModel, seedSerial, seedName)
        logger("BLE connected to ${device.address} (model=\"${identity.model}\" serial=\"${identity.serial}\" mtu=$negotiatedMtu)")
        return identity
    }

    fun requestHighPriority() {
        try {
            gatt?.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH)
        } catch (_: Exception) {
        }
    }

    fun abortActiveQuery() = responseCollector.abort()

    fun close() {
        isConnected = false
        writeChar = null
        fromPrinterChar = null
        descriptorLatch?.countDown()
        descriptorLatch = null
        responseCollector.reset()

        negotiatedMtu = ZebraBleSpec.DEFAULT_MTU
        val currentGatt = gatt
        gatt = null
        if (currentGatt != null) {
            try { currentGatt.disconnect() } catch (_: Exception) {}
            try { currentGatt.close() } catch (_: Exception) {}
        }
    }

    fun writeChunks(data: ByteArray) {
        val g = gatt ?: throw IllegalStateException("BLE GATT not connected")
        val wc = writeChar ?: throw IllegalStateException("BLE write characteristic not initialized")

        var chunkSize = (negotiatedMtu - 3).coerceIn(1, 512)
        var offset = 0

        while (offset < data.size) {
            val end = (offset + chunkSize).coerceAtMost(data.size)
            val slice = data.copyOfRange(offset, end)

            val status = writeSingleChunk(g, wc, slice)
            if (status != BluetoothGatt.GATT_SUCCESS) {
                if (chunkSize > 20) {
                    logger("BLE write chunk ($chunkSize bytes) returned status=$status; falling back to 20-byte chunks")
                    negotiatedMtu = ZebraBleSpec.DEFAULT_MTU
                    chunkSize = 20
                    continue
                }
                close()
                throw IllegalStateException("BLE writeCharacteristic failed (status=$status)")
            }
            offset = end
        }
    }

    fun queryResponse(
        cmd: String,
        timeoutMs: Long = 1800L,
        expectSgd: Boolean = false,
        shouldAbort: () -> Boolean
    ): String {
        if (shouldAbort()) return ""
        if (gatt == null) throw IllegalStateException("BLE not connected")

        val queryLatch = responseCollector.prepare(expectSgd)
        try {
            writeChunks(cmd.toByteArray(Charsets.UTF_8))
        } catch (e: Exception) {
            logger("BLE write query failed: ${e.message}")
            responseCollector.reset()
            return ""
        }

        return responseCollector.awaitAndDrain(queryLatch, timeoutMs, expectSgd, shouldAbort)
    }

    private fun openGattConnection(context: Context, device: BluetoothDevice): BluetoothGatt {
        val cLatch = CountDownLatch(1)
        connectLatch = cLatch
        connectStatus = BluetoothGatt.GATT_FAILURE
        negotiatedMtu = ZebraBleSpec.DEFAULT_MTU

        val callback = createGattCallback()
        @Suppress("DEPRECATION")
        val opened = device.connectGatt(context, false, callback, BluetoothDevice.TRANSPORT_LE)
            ?: throw IllegalStateException("connectGatt returned null")

        gatt = opened

        val ok = cLatch.await(10_000, TimeUnit.MILLISECONDS) &&
            isConnected &&
            connectStatus == BluetoothGatt.GATT_SUCCESS
        if (!ok) {
            close()
            throw IllegalStateException("BLE connection to ${device.address} failed (status=$connectStatus)")
        }
        return opened
    }

    private fun negotiateMtu(g: BluetoothGatt) {
        val mLatch = CountDownLatch(1)
        mtuLatch = mLatch
        try {
            if (g.requestMtu(512)) {
                mLatch.await(3000, TimeUnit.MILLISECONDS)
            }
        } catch (_: Exception) {
        } finally {
            mtuLatch = null
        }

        if (!isConnected) {
            close()
            throw IllegalStateException("BLE disconnected during MTU negotiation")
        }
    }

    private fun discoverCharacteristics(g: BluetoothGatt, deviceAddr: String) {
        val dLatch = CountDownLatch(1)
        discoverLatch = dLatch
        discoverStatus = BluetoothGatt.GATT_FAILURE

        val started = try { g.discoverServices() } catch (_: Exception) { false }
        val discovered = started &&
            dLatch.await(8000, TimeUnit.MILLISECONDS) &&
            discoverStatus == BluetoothGatt.GATT_SUCCESS
        discoverLatch = null

        if (!discovered) {
            close()
            throw IllegalStateException("BLE service discovery failed on $deviceAddr (status=$discoverStatus)")
        }

        var foundWrite: BluetoothGattCharacteristic? = null
        var foundRead: BluetoothGattCharacteristic? = null
        val writableMask = BluetoothGattCharacteristic.PROPERTY_WRITE or
            BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE
        val readableMask = BluetoothGattCharacteristic.PROPERTY_NOTIFY or
            BluetoothGattCharacteristic.PROPERTY_INDICATE or
            BluetoothGattCharacteristic.PROPERTY_READ

        for (svc in g.services) {
            for (c in svc.characteristics) {
                if (c.uuid == ZebraBleSpec.TO_PRINTER_UUID && (c.properties and writableMask) != 0) {
                    foundWrite = c
                }
                if (c.uuid == ZebraBleSpec.FROM_PRINTER_UUID && (c.properties and readableMask) != 0) {
                    foundRead = c
                }
            }
            if (foundWrite != null && foundRead != null) break
        }

        if (foundWrite == null) {
            close()
            throw IllegalStateException("Zebra print characteristic (38eb4a82) not found on $deviceAddr")
        }

        writeChar = foundWrite
        fromPrinterChar = foundRead
    }

    private fun enableNotificationsOrIndications(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
        try {
            g.setCharacteristicNotification(characteristic, true)
            val cccd = characteristic.getDescriptor(ZebraBleSpec.CCCD_UUID) ?: return
            val isIndicate = (characteristic.properties and BluetoothGattCharacteristic.PROPERTY_INDICATE) != 0
            val cccdValue = if (isIndicate) {
                BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
            } else {
                BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
            }

            val dLatch = CountDownLatch(1)
            descriptorLatch = dLatch
            val writeOk = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                g.writeDescriptor(cccd, cccdValue) == BluetoothGatt.GATT_SUCCESS
            } else {
                @Suppress("DEPRECATION")
                cccd.value = cccdValue
                @Suppress("DEPRECATION")
                g.writeDescriptor(cccd)
            }
            if (writeOk) {
                dLatch.await(3000, TimeUnit.MILLISECONDS)
            }
        } catch (e: Exception) {
            logger("Warning: Failed to enable CCCD on 38eb4a81: ${e.message}")
        } finally {
            descriptorLatch = null
        }
    }

    private fun readDeviceIdentity(
        g: BluetoothGatt,
        seedModel: String,
        seedSerial: String,
        seedName: String
    ): BleDeviceIdentity {
        var model = seedModel
        var serial = seedSerial
        var name = seedName

        val disService = g.getService(ZebraBleSpec.DIS_SERVICE_UUID)
        if (disService != null) {
            if (model.isEmpty()) {
                disService.getCharacteristic(ZebraBleSpec.DIS_MODEL_CHAR_UUID)?.let { char ->
                    readCharacteristicString(g, char)?.takeIf { it.isNotEmpty() }?.let { model = it }
                }
            }
            if (serial.isEmpty()) {
                disService.getCharacteristic(ZebraBleSpec.DIS_SERIAL_CHAR_UUID)?.let { char ->
                    readCharacteristicString(g, char)?.takeIf { it.isNotEmpty() }?.let { serial = it }
                }
            }
        }

        if (serial.isEmpty()) {
            val nameChar = g.getService(ZebraBleSpec.GAP_SERVICE_UUID)
                ?.getCharacteristic(ZebraBleSpec.GAP_DEVICE_NAME_UUID)
            if (nameChar != null) {
                readCharacteristicString(g, nameChar)?.takeIf { it.isNotEmpty() }?.let { name = it }
            }
        }

        if (serial.isEmpty()) {
            serial = if (name.length in 6..24 && !name.contains(" ")) name else address.replace(":", "")
        }
        if (model.isEmpty()) {
            model = if (name.isNotEmpty() && !name.equals(serial, ignoreCase = true)) name else "Zebra BLE Printer"
        }

        return BleDeviceIdentity(model = model, serial = serial, resolvedName = name)
    }

    private fun readCharacteristicString(
        g: BluetoothGatt,
        characteristic: BluetoothGattCharacteristic
    ): String? {
        if ((characteristic.properties and BluetoothGattCharacteristic.PROPERTY_READ) == 0) return null
        val rLatch = CountDownLatch(1)
        readLatch = rLatch
        lastReadBytes = null
        return try {
            if (!g.readCharacteristic(characteristic)) return null
            if (!rLatch.await(2500, TimeUnit.MILLISECONDS)) return null
            val bytes = lastReadBytes ?: return null
            String(bytes, Charsets.UTF_8).trim { it <= ' ' || it == '\u0000' }
        } catch (_: Exception) {
            null
        } finally {
            readLatch = null
        }
    }

    private fun writeSingleChunk(
        g: BluetoothGatt,
        wc: BluetoothGattCharacteristic,
        slice: ByteArray
    ): Int {
        val latch = CountDownLatch(1)
        writeLatch = latch
        lastWriteStatus = BluetoothGatt.GATT_FAILURE

        val writeType = if ((wc.properties and BluetoothGattCharacteristic.PROPERTY_WRITE) != 0) {
            BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
        } else {
            BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
        }

        val initiated = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                g.writeCharacteristic(wc, slice, writeType) == BluetoothGatt.GATT_SUCCESS
            } else {
                @Suppress("DEPRECATION")
                wc.value = slice
                @Suppress("DEPRECATION")
                wc.writeType = writeType
                @Suppress("DEPRECATION")
                g.writeCharacteristic(wc)
            }
        } catch (_: Exception) {
            false
        }

        if (!initiated) {
            writeLatch = null
            return BluetoothGatt.GATT_FAILURE
        }

        val completed = latch.await(15_000, TimeUnit.MILLISECONDS)
        writeLatch = null
        return if (completed) lastWriteStatus else -1
    }

    private fun createGattCallback(): BluetoothGattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                connectStatus = BluetoothGatt.GATT_SUCCESS
                isConnected = true
                try { g.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH) } catch (_: Exception) {}
                connectLatch?.countDown()
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                isConnected = false
                connectStatus = if (status == BluetoothGatt.GATT_SUCCESS) -1 else status
                connectLatch?.countDown()
                mtuLatch?.countDown()
                discoverLatch?.countDown()
                readLatch?.countDown()
                writeLatch?.countDown()
                if (gatt === g) {
                    try { g.close() } catch (_: Exception) {}
                    gatt = null
                    writeChar = null
                }
            }
        }

        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
            if (status == BluetoothGatt.GATT_SUCCESS && mtu >= ZebraBleSpec.DEFAULT_MTU) {
                negotiatedMtu = mtu
            }
            mtuLatch?.countDown()
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            discoverStatus = status
            discoverLatch?.countDown()
        }

        override fun onCharacteristicRead(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray,
            status: Int
        ) {
            lastReadBytes = if (status == BluetoothGatt.GATT_SUCCESS) value else null
            readLatch?.countDown()
        }

        @Deprecated("Deprecated in API 33")
        override fun onCharacteristicRead(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int
        ) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                @Suppress("DEPRECATION")
                lastReadBytes = if (status == BluetoothGatt.GATT_SUCCESS) characteristic.value else null
                readLatch?.countDown()
            }
        }

        override fun onCharacteristicWrite(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int
        ) {
            lastWriteStatus = status
            writeLatch?.countDown()
        }

        override fun onDescriptorWrite(
            g: BluetoothGatt,
            descriptor: BluetoothGattDescriptor,
            status: Int
        ) {
            descriptorLatch?.countDown()
        }

        override fun onCharacteristicChanged(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray
        ) {
            if (characteristic.uuid == ZebraBleSpec.FROM_PRINTER_UUID) {
                responseCollector.onBytesReceived(value)
            }
        }

        @Deprecated("Deprecated in API 33")
        override fun onCharacteristicChanged(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic
        ) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                if (characteristic.uuid == ZebraBleSpec.FROM_PRINTER_UUID) {
                    @Suppress("DEPRECATION")
                    characteristic.value?.let { responseCollector.onBytesReceived(it) }
                }
            }
        }
    }
}
