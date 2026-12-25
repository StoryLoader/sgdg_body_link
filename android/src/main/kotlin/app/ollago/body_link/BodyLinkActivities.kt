package app.ollago.body_link

import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.health.connect.client.PermissionController
import androidx.health.connect.client.contracts.ExerciseRouteRequestContract
import androidx.health.connect.client.records.ExerciseRoute
import java.io.File

/**
 * A clear activity that shows the two Health Connect sheets. The host activity of a Flutter app is often a plain
 * Activity, which cannot run the androidx result contracts by itself.
 */
class BodyLinkAskActivity : ComponentActivity() {
    private val permissions =
        registerForActivityResult(PermissionController.createRequestPermissionResultContract()) { finishWith(it) }
    private val route = registerForActivityResult(ExerciseRouteRequestContract()) { finishWith(it) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState != null) return // re-created while the sheet is up: its result still arrives
        try {
            val id = intent.getStringExtra(ROUTE)
            if (id != null) route.launch(id) else permissions.launch(HealthStore.PERMISSIONS)
        } catch (e: Exception) {
            finishWith(null)
        }
    }

    /** Answers only the request this sheet was opened for: a closing sheet must not answer the next one. */
    private fun answer(value: Any?) {
        if (intent.getIntExtra(TICKET, 0) != ticket) return
        val done = waiting
        waiting = null
        done?.invoke(value)
    }

    private fun finishWith(value: Any?) {
        finish()
        answer(value)
    }

    override fun onDestroy() {
        super.onDestroy()
        if (isFinishing) answer(null)
    }

    companion object {
        private const val ROUTE = "route"
        private const val TICKET = "ticket"
        private var ticket = 0
        private var waiting: ((Any?) -> Unit)? = null

        fun askPermissions(from: Activity, done: () -> Unit) = start(from, null) { done() }

        fun askRoute(from: Activity, id: String, done: (ExerciseRoute?) -> Unit) =
            start(from, id) { done(it as? ExerciseRoute) }

        private fun start(from: Activity, id: String?, done: (Any?) -> Unit) {
            waiting?.invoke(null) // only one sheet at a time
            waiting = done
            val intent = Intent(from, BodyLinkAskActivity::class.java).putExtra(TICKET, ++ticket)
            if (id != null) intent.putExtra(ROUTE, id)
            try {
                from.startActivity(intent)
            } catch (e: Exception) {
                waiting = null
                done(null)
            }
        }
    }
}

/** Health Connect opens this from "why does this app need it?". */
class BodyLinkPrivacyActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        try {
            val meta = packageManager.getApplicationInfo(packageName, PackageManager.GET_META_DATA).metaData
            val url = meta?.getString("app.ollago.body_link.PRIVACY_URL").orEmpty()
            if (url.startsWith("https://")) startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
            else packageManager.getLaunchIntentForPackage(packageName)?.let { startActivity(it) }
        } catch (e: Exception) {
            // nothing to show
        }
        finish()
    }
}

/**
 * Receives a GPX/TCX file that another app shares ("Share → this app"). The file is copied to the cache and the app is
 * opened; Dart picks it up with [take]. Off until Dart calls acceptFiles(true).
 */
class BodyLinkFileActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val uri = if (savedInstanceState == null) shared() else null
        if (uri == null) return finish()
        Thread {
            val file = File(File(cacheDir, "body_link").apply { mkdirs() }, "shared_track")
            try {
                var total = 0L
                contentResolver.openInputStream(uri)?.use { from ->
                    file.outputStream().use { to ->
                        val buffer = ByteArray(64 * 1024)
                        while (total <= MAX) {
                            val n = from.read(buffer)
                            if (n < 0) break
                            to.write(buffer, 0, n)
                            total += n
                        }
                    }
                }
                waiting = file.path // too big files are handed over cut, Dart says so by the size
            } catch (e: Exception) {
                // An empty file tells the app that something was shared but could not be read, so it can say so.
                waiting = try {
                    file.writeBytes(ByteArray(0))
                    file.path
                } catch (e: Exception) {
                    null
                }
            }
            runOnUiThread {
                packageManager.getLaunchIntentForPackage(packageName)?.let {
                    startActivity(it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                }
                finish()
            }
        }.start()
    }

    private fun shared(): Uri? {
        val uri = if (intent?.action == Intent.ACTION_SEND) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra(Intent.EXTRA_STREAM) as? Uri
            }
        } else {
            intent?.data
        }
        // only files another app hands over, never a path inside this app
        return uri?.takeIf { it.scheme == "content" && it.authority?.startsWith(packageName) != true }
    }

    companion object {
        private const val MAX = 26L * 1024 * 1024

        @Volatile
        private var waiting: String? = null

        fun take(): String? {
            val path = waiting
            waiting = null
            return path
        }
    }
}
