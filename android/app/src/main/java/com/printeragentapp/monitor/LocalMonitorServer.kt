package com.printeragentapp.monitor

import com.printeragentapp.agent.AgentEngine
import com.printeragentapp.agent.AgentTimestamps
import com.printeragentapp.model.PrintJob
import org.json.JSONArray
import org.json.JSONObject
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class LocalMonitorServer(
    private val preferredPort: Int,
    private val engine: AgentEngine
) {

    companion object {
        private val FALLBACK_PORT_RANGE = 41782..41799
        private const val SUBSCRIBER_QUEUE_CAPACITY = 32
        private const val SSE_HEARTBEAT_SEC = 15L
    }

    private val running = AtomicBoolean(false)
    private var serverSocket: ServerSocket? = null
    private val subscribers = CopyOnWriteArrayList<LinkedBlockingQueue<String>>()

    var boundPort: Int = preferredPort
        private set

    fun start() {
        if (!running.compareAndSet(false, true)) return

        Thread({ acceptLoop() }, "LocalMonitorHttp").apply {
            isDaemon = true
            start()
        }
    }

    fun stop() {
        running.set(false)
        try { serverSocket?.close() } catch (_: Exception) {}
        serverSocket = null
        subscribers.clear()
    }

    fun broadcast(type: String, data: Any?) {
        val msg = JSONObject().apply {
            put("type", type)
            put("timestamp", AgentTimestamps.isoUtcNow())
            if (data != null) put("data", data)
        }.toString()

        for (queue in subscribers) {
            queue.offer(msg)
        }
    }

    private fun acceptLoop() {
        val sock = bindServerSocket() ?: return
        serverSocket = sock
        engine.logf("Local monitor listening on http://127.0.0.1:$boundPort")

        while (running.get()) {
            try {
                val client = sock.accept()
                Thread({ handleClient(client) }, "LocalMonitorClient").apply {
                    isDaemon = true
                    start()
                }
            } catch (_: Exception) {
                if (!running.get()) break
            }
        }
    }

    private fun bindServerSocket(): ServerSocket? {
        val loopback = InetAddress.getByName("127.0.0.1")
        try {
            return ServerSocket(preferredPort, 50, loopback).also { boundPort = preferredPort }
        } catch (_: Exception) {
        }

        for (port in FALLBACK_PORT_RANGE) {
            try {
                return ServerSocket(port, 50, loopback).also { boundPort = port }
            } catch (_: Exception) {
            }
        }

        return try {
            ServerSocket(0, 50, loopback).also { boundPort = it.localPort }
        } catch (e: Exception) {
            engine.logf("Local monitor server failed to bind: ${e.message}")
            null
        }
    }

    private fun handleClient(socket: Socket) {
        try {
            socket.soTimeout = 10_000
            val req = LocalHttpCodec.readRequest(socket) ?: return
            val out = socket.getOutputStream()

            if (req.method == "OPTIONS") {
                LocalHttpCodec.writeJsonResponse(out, 204, "")
                return
            }

            routeRequest(socket, req, out)
        } catch (_: Exception) {
        } finally {
            try { socket.close() } catch (_: Exception) {}
        }
    }

    private fun routeRequest(socket: Socket, req: LocalHttpRequest, out: OutputStream) {
        when (req.path) {
            "/events" -> handleSseClient(socket, out)
            "/state" -> LocalHttpCodec.writeJsonResponse(out, 200, engine.getSnapshot().toString())
            "/pair" -> handlePair(req, out)
            "/unpair" -> handleUnpair(out)
            "/config" -> handleConfig(req, out)
            "/reload" -> handleReload(out)
            "/print" -> handlePrint(req, out)
            "/scan" -> handleScan(out)
            else -> LocalHttpCodec.writeJsonResponse(out, 404, JSONObject().put("error", "not found").toString())
        }
    }

    private fun handlePair(req: LocalHttpRequest, out: OutputStream) {
        val pin = req.resolveStringParam("pairingpin")
        val apiUrl = req.resolveStringParam("apiurl")
        try {
            val res = engine.pair(pin, apiUrl.ifEmpty { null })
            LocalHttpCodec.writeJsonResponse(out, 200, res.toString())
        } catch (e: Exception) {
            val err = JSONObject().put("success", false).put("error", e.message).toString()
            LocalHttpCodec.writeJsonResponse(out, 400, err)
        }
    }

    private fun handleUnpair(out: OutputStream) {
        engine.unpair()
        val body = JSONObject().put("success", true).put("paired", false).toString()
        LocalHttpCodec.writeJsonResponse(out, 200, body)
    }

    private fun handleConfig(req: LocalHttpRequest, out: OutputStream) {
        val apiUrl = req.resolveStringParam("apiurl")
        val printerIp = req.resolveStringParam("printerip")
        try {
            if (apiUrl.isNotEmpty()) engine.setApiUrl(apiUrl)
            if (printerIp.isNotEmpty()) engine.setPrinterIp(printerIp)
            val snap = engine.getSnapshot()
            val resp = JSONObject()
                .put("success", true)
                .put("apiUrl", snap.optString("apiUrl"))
                .put("printerIp", snap.optString("printerIp"))
                .toString()
            LocalHttpCodec.writeJsonResponse(out, 200, resp)
        } catch (e: Exception) {
            val err = JSONObject().put("success", false).put("error", e.message).toString()
            LocalHttpCodec.writeJsonResponse(out, 400, err)
        }
    }

    private fun handleReload(out: OutputStream) {
        engine.reloadFromStorage()
        val snap = engine.getSnapshot()
        val resp = JSONObject()
            .put("success", true)
            .put("apiUrl", snap.optString("apiUrl"))
            .put("printerIp", snap.optString("printerIp"))
            .put("zplPrinters", JSONArray(engine.getPrinters()))
            .toString()
        LocalHttpCodec.writeJsonResponse(out, 200, resp)
    }

    private fun handlePrint(req: LocalHttpRequest, out: OutputStream) {
        try {
            val bodyJson = JSONObject(req.body)
            val rawZpl = if (bodyJson.isNull("zpl")) "" else bodyJson.optString("zpl", "")
            val rawEscPos = when {
                !bodyJson.isNull("escpos") && bodyJson.optString("escpos", "").isNotEmpty() -> bodyJson.optString("escpos", "")
                !bodyJson.isNull("base64") && bodyJson.optString("base64", "").isNotEmpty() -> bodyJson.optString("base64", "")
                else -> ""
            }
            val rawData = if (bodyJson.isNull("data")) "" else bodyJson.optString("data", "")
            val payload = when {
                rawZpl.isNotEmpty() -> rawZpl
                rawEscPos.isNotEmpty() -> rawEscPos
                else -> rawData
            }
            if (payload.isEmpty()) {
                LocalHttpCodec.writeJsonResponse(out, 400, JSONObject().put("error", "missing print payload").toString())
                return
            }
            val requestedType = when {
                !bodyJson.isNull("type") && bodyJson.optString("type", "").isNotBlank() -> bodyJson.optString("type", "")
                rawEscPos.isNotEmpty() -> "escpos"
                else -> "zpl"
            }
            val target = if (bodyJson.isNull("target")) {
                if (bodyJson.isNull("ip")) "" else bodyJson.optString("ip", "")
            } else {
                bodyJson.optString("target", "")
            }
            val agentPrinterId = bodyJson.optInt("agentprinterId", 0)
            val serial = if (bodyJson.isNull("serial")) "" else bodyJson.optString("serial", "")
            val model = if (bodyJson.isNull("model")) "" else bodyJson.optString("model", "")

            val jobId = "test-${System.currentTimeMillis() / 1000}"
            engine.enqueueJob(
                PrintJob(
                    id = jobId,
                    agentPrinterId = agentPrinterId,
                    target = target,
                    type = requestedType,
                    printerSerial = serial,
                    printerModel = model,
                    zpl = payload
                )
            )
            val resp = JSONObject().put("success", true).put("jobId", jobId).toString()
            LocalHttpCodec.writeJsonResponse(out, 200, resp)
        } catch (e: Exception) {
            LocalHttpCodec.writeJsonResponse(out, 400, JSONObject().put("error", e.message).toString())
        }
    }

    private fun handleScan(out: OutputStream) {
        val found = engine.scanPrinters()
        val arr = JSONArray().apply { found.forEach { put(it.toJson()) } }
        val resp = JSONObject().put("success", true).put("printers", arr).toString()
        LocalHttpCodec.writeJsonResponse(out, 200, resp)
    }

    private fun handleSseClient(socket: Socket, out: OutputStream) {
        socket.soTimeout = 0
        LocalHttpCodec.writeSseHeaders(out)

        val queue = LinkedBlockingQueue<String>(SUBSCRIBER_QUEUE_CAPACITY)
        subscribers.add(queue)

        try {
            val initMsg = JSONObject().apply {
                put("type", "snapshot")
                put("timestamp", AgentTimestamps.isoUtcNow())
                put("data", engine.getSnapshot())
            }.toString()
            LocalHttpCodec.writeSseData(out, initMsg)

            while (running.get() && !socket.isClosed) {
                val msg = queue.poll(SSE_HEARTBEAT_SEC, TimeUnit.SECONDS)
                if (msg != null) {
                    LocalHttpCodec.writeSseData(out, msg)
                } else {
                    LocalHttpCodec.writeSseHeartbeat(out)
                }
            }
        } catch (_: Exception) {
        } finally {
            subscribers.remove(queue)
        }
    }
}
