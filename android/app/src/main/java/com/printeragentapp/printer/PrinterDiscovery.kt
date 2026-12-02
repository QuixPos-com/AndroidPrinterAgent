package com.printeragentapp.printer

import com.printeragentapp.model.PrinterInfo
import com.printeragentapp.printer.ble.BlePrinterClient
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.Collections
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit

object PrinterDiscovery {

    private const val LAN_SCAN_CONCURRENCY = 64
    private const val LAN_SCAN_TIMEOUT_SEC = 15L
    private const val BLE_JOIN_TIMEOUT_MS = 10_000L

    fun scanAll(): List<PrinterInfo> {
        val bleResults = Collections.synchronizedList(ArrayList<PrinterInfo>())
        val bleThread = Thread({
            try {
                bleResults.addAll(BlePrinterClient.scanPrinters())
            } catch (_: Exception) {
            }
        }, "ZebraBleScan").apply {
            isDaemon = true
            start()
        }

        val lanResults = scanLanSubnets()

        try {
            bleThread.join(BLE_JOIN_TIMEOUT_MS)
        } catch (_: InterruptedException) {
        }

        return bleResults + lanResults.sortedBy { it.ip }
    }

    fun probeNetworkPrinter(ip: String): PrinterInfo? {
        EscPosProtocol.probe(ip)?.let { info ->
            PrinterManager.cacheMetadata(ip, info)
            return info
        }
        ZplTcpClient.probe(ip)?.let { info ->
            PrinterManager.cacheMetadata(ip, info)
            return info
        }
        return null
    }

    fun localIPv4Prefixes(): List<String> {
        val prefixes = LinkedHashSet<String>()
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return emptyList()
            for (iface in Collections.list(interfaces)) {
                if (!iface.isUp || iface.isLoopback) continue
                for (addr in Collections.list(iface.inetAddresses)) {
                    if (addr is Inet4Address && !addr.isLoopbackAddress && !addr.isLinkLocalAddress) {
                        val octets = addr.address
                        val p0 = octets[0].toInt() and 0xFF
                        val p1 = octets[1].toInt() and 0xFF
                        val p2 = octets[2].toInt() and 0xFF
                        if (p0 != 127) {
                            prefixes.add("$p0.$p1.$p2")
                        }
                    }
                }
            }
        } catch (_: Exception) {
        }
        return prefixes.toList()
    }

    private fun scanLanSubnets(): List<PrinterInfo> {
        val prefixes = localIPv4Prefixes()
        if (prefixes.isEmpty()) return emptyList()

        val candidateIps = ArrayList<String>(prefixes.size * 254)
        for (prefix in prefixes) {
            for (host in 1..254) {
                candidateIps.add("$prefix.$host")
            }
        }

        val found = Collections.synchronizedList(ArrayList<PrinterInfo>())
        val semaphore = Semaphore(LAN_SCAN_CONCURRENCY)
        val pool = Executors.newFixedThreadPool(LAN_SCAN_CONCURRENCY)

        try {
            val tasks = candidateIps.map { ip ->
                Callable {
                    semaphore.acquire()
                    try {
                        probeNetworkPrinter(ip)?.let { found.add(it) }
                    } finally {
                        semaphore.release()
                    }
                }
            }
            pool.invokeAll(tasks, LAN_SCAN_TIMEOUT_SEC, TimeUnit.SECONDS)
        } catch (_: Exception) {
        } finally {
            pool.shutdownNow()
        }

        return found
    }
}
