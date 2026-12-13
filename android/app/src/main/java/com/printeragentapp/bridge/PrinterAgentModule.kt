package com.printeragentapp.bridge

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.facebook.react.ReactPackage
import com.facebook.react.bridge.Arguments
import com.facebook.react.bridge.NativeModule
import com.facebook.react.bridge.Promise
import com.facebook.react.bridge.ReactApplicationContext
import com.facebook.react.bridge.ReactContextBaseJavaModule
import com.facebook.react.bridge.ReactMethod
import com.facebook.react.bridge.ReadableArray
import com.facebook.react.modules.core.DeviceEventManagerModule
import com.facebook.react.uimanager.ViewManager
import com.printeragentapp.agent.AgentEngine
import com.printeragentapp.agent.AgentListener
import com.printeragentapp.config.AgentConfigStore
import com.printeragentapp.model.PrintJob
import com.printeragentapp.service.PrinterForegroundService
import org.json.JSONObject

class PrinterAgentPackage : ReactPackage {
    @Suppress("OVERRIDE_DEPRECATION")
    override fun createNativeModules(reactContext: ReactApplicationContext): List<NativeModule> {
        return listOf(PrinterAgentModule(reactContext))
    }

    override fun createViewManagers(reactContext: ReactApplicationContext): List<ViewManager<*, *>> {
        return emptyList()
    }
}

class PrinterAgentModule(private val reactContext: ReactApplicationContext) :
    ReactContextBaseJavaModule(reactContext), AgentListener {

    companion object {
        private const val REQ_CODE_NOTIFICATIONS_AND_BLE = 1001
        private const val REQ_CODE_BLE_ONLY = 1002
    }

    private val engine = AgentEngine.getInstance(reactContext.applicationContext)

    init {
        engine.addListener(this)
    }

    override fun getName(): String = "PrinterAgentModule"

    override fun getConstants(): Map<String, Any?> {
        val versionName = try {
            val pkgInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                reactContext.packageManager.getPackageInfo(
                    reactContext.packageName,
                    PackageManager.PackageInfoFlags.of(0)
                )
            } else {
                @Suppress("DEPRECATION")
                reactContext.packageManager.getPackageInfo(reactContext.packageName, 0)
            }
            pkgInfo.versionName ?: ""
        } catch (_: Exception) {
            ""
        }
        return mapOf("appVersion" to versionName)
    }

    override fun invalidate() {
        engine.removeListener(this)
        super.invalidate()
    }

    // --- AgentListener -> JS Event Emitter ---

    override fun onLog(line: String) {
        emitJsEvent("agent-log", line)
    }

    override fun onStateChanged(snapshot: JSONObject) {
        emitJsEvent("agent-state", ReactJsonConverter.toWritableMap(snapshot))
    }

    override fun onEvent(type: String, data: Any?) {
        emitJsEvent("agent-event", ReactJsonConverter.buildAgentEventPayload(type, data))
    }

    private fun emitJsEvent(eventName: String, payload: Any?) {
        if (!reactContext.hasActiveReactInstance()) return
        reactContext
            .getJSModule(DeviceEventManagerModule.RCTDeviceEventEmitter::class.java)
            .emit(eventName, payload)
    }

    @ReactMethod
    fun addListener(eventName: String) {
        // Required for React Native NativeEventEmitter
    }

    @ReactMethod
    fun removeListeners(count: Int) {
        // Required for React Native NativeEventEmitter
    }

    // --- Runtime Permissions ---

    @ReactMethod
    fun requestNotificationPermission(promise: Promise) {
        val needed = ArrayList<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            !isPermissionGranted(reactContext, Manifest.permission.POST_NOTIFICATIONS)
        ) {
            needed.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        needed.addAll(missingBluetoothPermissions(reactContext))
        requestPermissionsIfNeeded(needed, REQ_CODE_NOTIFICATIONS_AND_BLE, promise)
    }

    @ReactMethod
    fun requestBluetoothPermissions(promise: Promise) {
        val needed = missingBluetoothPermissions(reactContext)
        requestPermissionsIfNeeded(needed, REQ_CODE_BLE_ONLY, promise)
    }

    private fun missingBluetoothPermissions(context: Context): List<String> {
        val needed = ArrayList<String>(2)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (!isPermissionGranted(context, Manifest.permission.BLUETOOTH_SCAN)) {
                needed.add(Manifest.permission.BLUETOOTH_SCAN)
            }
            if (!isPermissionGranted(context, Manifest.permission.BLUETOOTH_CONNECT)) {
                needed.add(Manifest.permission.BLUETOOTH_CONNECT)
            }
        } else if (!isPermissionGranted(context, Manifest.permission.ACCESS_FINE_LOCATION)) {
            needed.add(Manifest.permission.ACCESS_FINE_LOCATION)
        }
        return needed
    }

    private fun isPermissionGranted(context: Context, permission: String): Boolean {
        return ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED
    }

    private fun requestPermissionsIfNeeded(needed: List<String>, requestCode: Int, promise: Promise) {
        val activity = reactContext.currentActivity
        if (needed.isNotEmpty() && activity != null) {
            ActivityCompat.requestPermissions(activity, needed.toTypedArray(), requestCode)
            promise.resolve(false)
        } else {
            promise.resolve(needed.isEmpty())
        }
    }

    // --- Service & Agent Methods ---

    @ReactMethod
    fun startForegroundService(promise: Promise) {
        try {
            PrinterForegroundService.startService(reactContext.applicationContext)
            promise.resolve("Started foreground notification service")
        } catch (e: Exception) {
            promise.reject("START_SERVICE_ERR", e.message, e)
        }
    }

    @ReactMethod
    fun stopForegroundService(promise: Promise) {
        try {
            PrinterForegroundService.stopService(reactContext.applicationContext)
            promise.resolve("Stopped foreground notification service")
        } catch (e: Exception) {
            promise.reject("STOP_SERVICE_ERR", e.message, e)
        }
    }

    @ReactMethod
    fun getServiceStatus(promise: Promise) {
        val map = Arguments.createMap().apply {
            putBoolean("running", engine.isRunning())
            putBoolean("background", PrinterForegroundService.isForegroundRunning)
        }
        promise.resolve(map)
    }

    @ReactMethod
    fun getConfig(promise: Promise) = runAsync(promise, "GET_CONFIG_ERR") {
        val cfg = AgentConfigStore.load(reactContext.applicationContext)
        ReactJsonConverter.toWritableMap(cfg.toJson())
    }

    @ReactMethod
    fun saveConfig(apiUrl: String, zplPrinters: ReadableArray, port: String?, promise: Promise) {
        val printersList = ReactJsonConverter.toTrimmedStringList(zplPrinters)
        runAsync(promise, "SAVE_CONFIG_ERR") {
            engine.saveAndReloadConfig(apiUrl, printersList, port)
            ReactJsonConverter.toWritableMap(engine.getSnapshot())
        }
    }

    @ReactMethod
    fun pairAgent(pin: String, apiUrl: String?, promise: Promise) = runAsync(promise, "PAIR_ERR") {
        ReactJsonConverter.toWritableMap(engine.pair(pin, apiUrl))
    }

    @ReactMethod
    fun unpairAgent(promise: Promise) = runAsync(promise, "UNPAIR_ERR") {
        engine.unpair()
        true
    }

    @ReactMethod
    fun scanLocalPrinters(promise: Promise) = runAsync(promise, "SCAN_ERR") {
        val printers = engine.scanPrinters()
        Arguments.createArray().apply {
            for (printer in printers) {
                pushMap(ReactJsonConverter.toWritableMap(printer.toJson()))
            }
        }
    }

    @ReactMethod
    fun getSnapshot(promise: Promise) = runAsync(promise, "SNAP_ERR") {
        ReactJsonConverter.toWritableMap(engine.getSnapshot())
    }

    @ReactMethod
    fun getLogs(promise: Promise) {
        val arr = Arguments.createArray().apply {
            for (line in engine.getLogs()) {
                pushString(line)
            }
        }
        promise.resolve(arr)
    }

    @ReactMethod
    fun clearLogs(promise: Promise) {
        engine.clearLogs()
        promise.resolve(true)
    }

    @ReactMethod
    fun sendTestPrint(zpl: String, promise: Promise) = runAsync(promise, "PRINT_ERR") {
        val jobId = "test-${System.currentTimeMillis() / 1000}"
        engine.enqueueJob(PrintJob(id = jobId, zpl = zpl))
        jobId
    }

    @ReactMethod
    fun closeApp(promise: Promise) {
        try {
            reactContext.currentActivity?.finish()
            promise.resolve(true)
        } catch (e: Exception) {
            promise.reject("CLOSE_APP_ERR", e.message, e)
        }
    }

    private inline fun runAsync(promise: Promise, errorCode: String, crossinline task: () -> Any?) {
        Thread {
            try {
                promise.resolve(task())
            } catch (e: Exception) {
                promise.reject(errorCode, e.message, e)
            }
        }.start()
    }
}
