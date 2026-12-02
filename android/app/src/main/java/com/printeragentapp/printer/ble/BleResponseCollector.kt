package com.printeragentapp.printer.ble

import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Accumulates incoming BLE notification/indication chunks from Zebra's "From Printer Data"
 * characteristic (38eb4a81) until a complete ~HQES, ~HS, ^HH, or SGD response frame arrives.
 */
internal class BleResponseCollector {

    private val lock = Any()
    private val buffer = ByteArrayOutputStream()

    @Volatile private var latch: CountDownLatch? = null
    @Volatile private var lastPacketTimeMs: Long = 0L
    @Volatile private var expectSgd: Boolean = false

    fun prepare(expectSgdResponse: Boolean): CountDownLatch {
        val newLatch = CountDownLatch(1)
        synchronized(lock) {
            buffer.reset()
            lastPacketTimeMs = 0L
            expectSgd = expectSgdResponse
            latch = newLatch
        }
        return newLatch
    }

    fun onBytesReceived(bytes: ByteArray) {
        synchronized(lock) {
            buffer.write(bytes)
            lastPacketTimeMs = System.currentTimeMillis()
            val text = buffer.toString(Charsets.UTF_8.name())
            if (isFrameComplete(text, expectSgd)) {
                latch?.countDown()
            }
        }
    }

    fun awaitAndDrain(
        queryLatch: CountDownLatch,
        timeoutMs: Long,
        expectSgdResponse: Boolean,
        shouldAbort: () -> Boolean
    ): String {
        val matched = queryLatch.await(timeoutMs, TimeUnit.MILLISECONDS)
        if (!shouldAbort() && (expectSgdResponse || !matched)) {
            awaitTrailingPackets(matched, shouldAbort)
        }
        return synchronized(lock) {
            latch = null
            val text = buffer.toString(Charsets.UTF_8.name())
            buffer.reset()
            text
        }
    }

    fun abort() {
        synchronized(lock) {
            latch?.countDown()
        }
    }

    fun reset() {
        synchronized(lock) {
            latch?.countDown()
            latch = null
            buffer.reset()
        }
    }

    private fun awaitTrailingPackets(matched: Boolean, shouldAbort: () -> Boolean) {
        val graceDeadline = System.currentTimeMillis() + if (matched) 40L else 80L
        while (System.currentTimeMillis() < graceDeadline && !shouldAbort()) {
            try {
                Thread.sleep(20L)
            } catch (_: InterruptedException) {
                break
            }
            val lastPacket = lastPacketTimeMs
            if (lastPacket > 0 && System.currentTimeMillis() - lastPacket > 45L) {
                break
            }
        }
    }

    private fun isFrameComplete(text: String, requireSgd: Boolean): Boolean {
        val hasHqes = text.contains("WARNINGS:") && text.contains("\u0003")
        val hasHs = text.contains("\n") && text.split(",").size >= 12
        val hasHh = text.contains("LABEL LENGTH") && text.contains("\u0003")
        val hasSgd = text.count { it == '"' } >= 2

        return if (requireSgd) {
            (hasHqes || hasHs) && hasSgd
        } else {
            hasHqes || hasHs || hasHh
        }
    }
}
