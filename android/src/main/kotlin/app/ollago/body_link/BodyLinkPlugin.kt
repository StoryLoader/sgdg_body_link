package app.ollago.body_link

import android.Manifest
import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import io.flutter.embedding.engine.plugins.FlutterPlugin
import io.flutter.embedding.engine.plugins.activity.ActivityAware
import io.flutter.embedding.engine.plugins.activity.ActivityPluginBinding
import io.flutter.plugin.common.EventChannel
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel
import io.flutter.plugin.common.MethodChannel.Result
import io.flutter.plugin.common.PluginRegistry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class BodyLinkPlugin : FlutterPlugin, ActivityAware, PluginRegistry.RequestPermissionsResultListener,
    PluginRegistry.ActivityResultListener {
    private lateinit var context: Context
    private lateinit var store: HealthStore
    private lateinit var folder: RouteFolder
    private lateinit var health: MethodChannel
    private lateinit var ble: MethodChannel
    private lateinit var events: EventChannel
    private var radio: HeartRadio? = null
    private var sink: EventChannel.EventSink? = null
    private var binding: ActivityPluginBinding? = null
    private var allowWaiting: Result? = null
    private var namesWaiting: Result? = null
    private var folderWaiting: Result? = null
    private var scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private val activity: Activity? get() = binding?.activity

    override fun onAttachedToEngine(b: FlutterPlugin.FlutterPluginBinding) {
        context = b.applicationContext
        store = HealthStore(context)
        folder = RouteFolder(context)
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        health = MethodChannel(b.binaryMessenger, "sgdg_body_link").apply { setMethodCallHandler(::onHealth) }
        ble = MethodChannel(b.binaryMessenger, "sgdg_body_link/ble").apply { setMethodCallHandler(::onBle) }
        events = EventChannel(b.binaryMessenger, "sgdg_body_link/ble_events").apply {
            setStreamHandler(object : EventChannel.StreamHandler {
                override fun onListen(args: Any?, s: EventChannel.EventSink?) { sink = s }
                override fun onCancel(args: Any?) { sink = null }
            })
        }
    }

    override fun onDetachedFromEngine(b: FlutterPlugin.FlutterPluginBinding) {
        health.setMethodCallHandler(null)
        ble.setMethodCallHandler(null)
        events.setStreamHandler(null)
        radio?.dispose()
        radio = null
        sink = null
        scope.cancel()
    }

    // ── Health Connect
    private fun onHealth(call: MethodCall, result: Result) {
        val status = runCatching { store.status() }.getOrDefault("none")
        when (call.method) {
            "status" -> return result.success(status)
            "openSamsungHealth" -> return result.success(open(context.packageManager.getLaunchIntentForPackage(SAMSUNG)))
            "openStore" -> return result.success(openStore(status))
            "acceptFiles" -> return result.success(acceptFiles(call.arguments == true))
            "takeFile" -> return result.success(BodyLinkFileActivity.take())
            "watches" -> return watches(call.arguments == true, result)
            "folder" -> return folder(call.arguments == true, result)
            "dropFolder" -> return result.success(runCatching { folder.drop() }.isSuccess)
            "folderFiles" -> return later(result) { folder.files() }
            "readFile" -> return later(result) { folder.read(call.argument<String>("id").orEmpty()) }
        }
        if (status != "ready" || Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            return result.success(if (call.method == "granted" || call.method == "request") false else emptyList<Any>())
        }
        scope.launch {
            try {
                when (call.method) {
                    "granted" -> result.success(store.granted())
                    "request" -> {
                        val a = activity
                        if (store.granted()) result.success(true)
                        else if (a == null) result.success(false)
                        else BodyLinkAskActivity.askPermissions(a) {
                            scope.launch { result.success(runCatching { store.granted() }.getOrDefault(false)) }
                        }
                    }
                    "workouts" -> result.success(withContext(Dispatchers.IO) { store.workouts(time(call, "from"), time(call, "to")) })
                    "heart" -> result.success(withContext(Dispatchers.IO) { store.heart(time(call, "from"), time(call, "to")) })
                    "latest" -> result.success(withContext(Dispatchers.IO) { store.latest(call.argument<String>("source").orEmpty()) })
                    "route" -> {
                        val id = call.argument<String>("id").orEmpty()
                        val (known, route) = withContext(Dispatchers.IO) { store.route(id) }
                        val a = activity
                        if (known || a == null) result.success(HealthStore.points(route))
                        else BodyLinkAskActivity.askRoute(a, id) { result.success(HealthStore.points(it)) }
                    }
                    else -> result.notImplemented()
                }
            } catch (e: Exception) {
                result.error(e.javaClass.simpleName, e.message, null)
            }
        }
    }

    private fun later(result: Result, work: () -> Any?) {
        scope.launch {
            try {
                result.success(withContext(Dispatchers.IO) { work() })
            } catch (e: Exception) {
                result.error(e.javaClass.simpleName, e.message, null)
            }
        }
    }

    /** "ok": a folder was chosen · "no": not chosen · "missing": Samsung Health has not saved a route on this phone yet. */
    private fun folder(ask: Boolean, result: Result) {
        if (runCatching { folder.saved() }.getOrNull() != null) return result.success("ok")
        val a = activity
        if (!ask || a == null) return result.success("no")
        val intent = folder.ask() ?: return result.success("missing")
        folderWaiting?.success("no")
        folderWaiting = result
        try {
            a.startActivityForResult(intent, ASK_FOLDER)
        } catch (e: Exception) {
            folderWaiting = null
            result.success("no")
        }
    }

    override fun onActivityResult(code: Int, resultCode: Int, data: Intent?): Boolean {
        if (code != ASK_FOLDER) return false
        val uri = data?.data
        val ok = resultCode == Activity.RESULT_OK && uri != null && runCatching { folder.keep(uri) }.isSuccess
        folderWaiting?.success(if (ok) "ok" else "no")
        folderWaiting = null
        return true
    }

    private fun time(call: MethodCall, key: String) = (call.argument<Number>(key) ?: 0).toLong()

    private fun open(intent: Intent?): Boolean {
        intent ?: return false
        return try {
            (activity ?: context).startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            true
        } catch (e: Exception) {
            false
        }
    }

    /** Puts the app in (or takes it out of) the share list for route files. */
    private fun acceptFiles(on: Boolean): Boolean {
        val state = if (on) PackageManager.COMPONENT_ENABLED_STATE_ENABLED else PackageManager.COMPONENT_ENABLED_STATE_DEFAULT
        val name = ComponentName(context, BodyLinkFileActivity::class.java)
        return try {
            val pm = context.packageManager
            if (pm.getComponentEnabledSetting(name) != state) pm.setComponentEnabledSetting(name, state, PackageManager.DONT_KILL_APP)
            true
        } catch (e: Exception) {
            false
        }
    }

    private fun openStore(status: String): Boolean {
        if (status == "update") {
            return open(Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=com.google.android.apps.healthdata&url=healthconnect%3A%2F%2Fonboarding")))
        }
        // From Android 14 the per-app permission screen (MANAGE_HEALTH_PERMISSIONS) only opens for system apps.
        return open(Intent("android.health.connect.action.HEALTH_HOME_SETTINGS")) ||
            open(Intent("androidx.health.ACTION_HEALTH_CONNECT_SETTINGS"))
    }

    // ── Names of the paired watches
    private fun watches(ask: Boolean, result: Result) {
        val need = Manifest.permission.BLUETOOTH_CONNECT
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S || context.checkSelfPermission(need) == PackageManager.PERMISSION_GRANTED) {
            return result.success(runCatching { HeartRadio.paired(context) }.getOrDefault(emptyList()))
        }
        val a = activity
        if (!ask || a == null) return result.success(null)
        namesWaiting?.success(null)
        namesWaiting = result
        a.requestPermissions(arrayOf(need), ASK_NAMES)
    }

    // ── Bluetooth heart rate
    private fun onBle(call: MethodCall, result: Result) {
        if (call.method == "allow") return allow(result)
        if (missing().isNotEmpty()) {
            sink?.success(mapOf("e" to "state", "v" to "denied"))
            return result.success(null)
        }
        val r = radio ?: HeartRadio(context) { sink?.success(it) }.also { radio = it }
        try {
            when (call.method) {
                "scan" -> r.scan()
                "stopScan" -> r.stopScan()
                "connect" -> r.connect(call.argument<String>("id").orEmpty())
                "disconnect" -> r.disconnect()
                else -> return result.notImplemented()
            }
            result.success(null)
        } catch (e: Exception) {
            result.error(e.javaClass.simpleName, e.message, null)
        }
    }

    private fun missing(): List<String> {
        val need = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            listOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        } else {
            listOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }
        return need.filter { context.checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
    }

    private fun allow(result: Result) {
        val need = missing()
        val a = activity
        if (need.isEmpty()) return result.success(true)
        if (a == null) return result.success(false)
        allowWaiting?.success(false)
        allowWaiting = result
        a.requestPermissions(need.toTypedArray(), ASK)
    }

    override fun onRequestPermissionsResult(code: Int, names: Array<out String>, grants: IntArray): Boolean {
        if (code == ASK_NAMES) {
            namesWaiting?.let { watches(false, it) }
            namesWaiting = null
            return true
        }
        if (code != ASK) return false
        allowWaiting?.success(missing().isEmpty())
        allowWaiting = null
        return true
    }

    override fun onAttachedToActivity(b: ActivityPluginBinding) {
        binding = b
        b.addRequestPermissionsResultListener(this)
        b.addActivityResultListener(this)
    }

    override fun onDetachedFromActivity() {
        binding?.removeRequestPermissionsResultListener(this)
        binding?.removeActivityResultListener(this)
        binding = null
    }

    override fun onReattachedToActivityForConfigChanges(b: ActivityPluginBinding) = onAttachedToActivity(b)
    override fun onDetachedFromActivityForConfigChanges() = onDetachedFromActivity()

    companion object {
        private const val SAMSUNG = "com.sec.android.app.shealth"
        private const val ASK = 41037
        private const val ASK_NAMES = 41038
        private const val ASK_FOLDER = 41039
    }
}
