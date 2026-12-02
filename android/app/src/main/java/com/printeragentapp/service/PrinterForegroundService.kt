package com.printeragentapp.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import com.printeragentapp.MainActivity
import com.printeragentapp.R
import com.printeragentapp.agent.AgentEngine
import com.printeragentapp.agent.AgentListener
import com.printeragentapp.printer.ble.BlePrinterClient
import org.json.JSONArray
import org.json.JSONObject

class PrinterForegroundService : Service(), AgentListener {

    companion object {
        const val CHANNEL_ID = "zebra_agent_status_channel"
        const val NOTIFICATION_ID = 41783
        const val ACTION_START = "com.printeragentapp.ACTION_START"
        const val ACTION_STOP = "com.printeragentapp.ACTION_STOP"
        const val ACTION_RELOAD = "com.printeragentapp.ACTION_RELOAD"

        @Volatile
        var isForegroundRunning: Boolean = false
            private set

        fun startService(context: Context) {
            val intent = Intent(context, PrinterForegroundService::class.java).apply {
                action = ACTION_START
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stopService(context: Context) {
            val intent = Intent(context, PrinterForegroundService::class.java).apply {
                action = ACTION_STOP
            }
            context.startService(intent)
        }
    }

    private lateinit var engine: AgentEngine
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        engine = AgentEngine.getInstance(applicationContext)
        engine.addListener(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopAgentService()
                return START_NOT_STICKY
            }
            ACTION_RELOAD -> {
                Thread { engine.reloadFromStorage() }.start()
            }
            else -> {
                startAgentForeground()
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        isForegroundRunning = false
        releaseLocks()
        engine.removeListener(this)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onLog(line: String) {
        // Notification only needs to update on state changes
    }

    override fun onStateChanged(snapshot: JSONObject) = updateNotification()

    override fun onEvent(type: String, data: Any?) = updateNotification()

    private fun startAgentForeground() {
        isForegroundRunning = true
        acquireLocks()
        val notification = buildStatusNotification(engine.getSnapshot())

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val fgsType = if (BlePrinterClient.hasPermissions(applicationContext)) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC or ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
            } else {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            }
            try {
                startForeground(NOTIFICATION_ID, notification, fgsType)
            } catch (_: Exception) {
                startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            }
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }

        engine.start()
        updateNotification()
    }

    private fun stopAgentService() {
        isForegroundRunning = false
        releaseLocks()
        engine.removeListener(this)
        engine.stop()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
        stopSelf()
    }

    private fun acquireLocks() {
        try {
            if (wakeLock == null) {
                val pm = applicationContext.getSystemService(Context.POWER_SERVICE) as? PowerManager
                wakeLock = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "PrinterAgentApp::AgentWakeLock")?.apply {
                    setReferenceCounted(false)
                }
            }
            if (wakeLock?.isHeld == false) {
                wakeLock?.acquire()
            }
        } catch (_: Exception) {
        }

        try {
            if (wifiLock == null) {
                val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
                val lockMode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                } else {
                    @Suppress("DEPRECATION")
                    WifiManager.WIFI_MODE_FULL_HIGH_PERF
                }
                wifiLock = wm?.createWifiLock(lockMode, "PrinterAgentApp::AgentWifiLock")?.apply {
                    setReferenceCounted(false)
                }
            }
            if (wifiLock?.isHeld == false) {
                wifiLock?.acquire()
            }
        } catch (_: Exception) {
        }
    }

    private fun releaseLocks() {
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (_: Exception) {
        }
        try {
            if (wifiLock?.isHeld == true) wifiLock?.release()
        } catch (_: Exception) {
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "QuixPos Drucker-Agent Status",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Zeigt den Echtzeit-Verbindungsstatus und verbundene Drucker in der Benachrichtigungsleiste an"
                setShowBadge(false)
            }
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(channel)
        }
    }

    private fun buildStatusNotification(snapshot: JSONObject): Notification {
        val (title, body) = formatNotificationSummary(snapshot)

        val openAppIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pendingOpen = PendingIntent.getActivity(
            this,
            0,
            openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val pendingReload = serviceActionPendingIntent(requestCode = 1, action = ACTION_RELOAD)
        val pendingStop = serviceActionPendingIntent(requestCode = 2, action = ACTION_STOP)

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setContentIntent(pendingOpen)
            .addAction(0, "Neu verbinden", pendingReload)
            .addAction(0, "Agent stoppen", pendingStop)
            .build()
    }

    private fun serviceActionPendingIntent(requestCode: Int, action: String): PendingIntent {
        val intent = Intent(this, PrinterForegroundService::class.java).apply {
            this.action = action
        }
        return PendingIntent.getService(
            this,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun formatNotificationSummary(snap: JSONObject): Pair<String, String> {
        val isPairedNow = snap.optBoolean("paired", false)
        val isBackendConn = snap.optBoolean("backendConnected", false)
        val agentLabel = snap.optString("agentName", "").ifEmpty { "Nicht gekoppelt" }
        val printersArr = snap.optJSONArray("printers") ?: JSONArray()

        val title = when {
            !isPairedNow -> "QuixPos Agent • Nicht gekoppelt"
            isBackendConn -> "QuixPos Agent • Verbunden ($agentLabel)"
            else -> "QuixPos Agent • Verbindungsaufbau ($agentLabel)"
        }

        if (printersArr.length() == 0) {
            return Pair(title, "Keine Drucker konfiguriert")
        }

        val lines = ArrayList<String>(printersArr.length())
        for (i in 0 until printersArr.length()) {
            val printer = printersArr.optJSONObject(i) ?: continue
            val ip = printer.optString("ip", "")
            val model = printer.optString("model", "")
            val status = printer.optString("status", "unpolled")
            val label = if (model.isNotEmpty()) "$model ($ip)" else ip
            lines.add("$label: ${status.uppercase()}")
        }

        return Pair(title, lines.joinToString("\n"))
    }

    private fun updateNotification() {
        if (!isForegroundRunning) return
        try {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.notify(NOTIFICATION_ID, buildStatusNotification(engine.getSnapshot()))
        } catch (_: Exception) {
        }
    }
}
