package app.ollago.body_link

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import java.io.File

/** Read-only access to the one folder the person chose for route files. Nothing outside that folder can be read. */
class RouteFolder(private val context: Context) {
    private val prefs = context.getSharedPreferences("sgdg_body_link", Context.MODE_PRIVATE)

    /** The chosen folder, or null when none was chosen or the permission was taken away. */
    fun saved(): Uri? {
        val uri = Uri.parse(prefs.getString(KEY, null) ?: return null)
        return uri.takeIf { u -> context.contentResolver.persistedUriPermissions.any { it.uri == u && it.isReadPermission } }
    }

    /** Where Samsung Health saves its routes; null when nothing was saved there yet. */
    private fun samsung(): String? {
        val root = Environment.getExternalStorageDirectory()
        return PLACES.firstOrNull { runCatching { File(root, it).isDirectory }.getOrDefault(false) }
    }

    /** The system folder screen, opened at the Samsung Health folder; null when that folder does not exist yet. */
    fun ask(): Intent? {
        val place = samsung() ?: return null
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            intent.putExtra(DocumentsContract.EXTRA_INITIAL_URI, DocumentsContract.buildDocumentUri(STORAGE, "primary:$place"))
        }
        return intent
    }

    fun keep(uri: Uri) {
        val old = saved()
        context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        prefs.edit().putString(KEY, uri.toString()).apply()
        if (old != null && old != uri) release(old)
    }

    fun drop() {
        saved()?.let(::release)
        prefs.edit().remove(KEY).apply()
    }

    private fun release(uri: Uri) {
        runCatching { context.contentResolver.releasePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
    }

    /** GPX/TCX files in the folder and one level below it. */
    fun files(): List<Map<String, Any>> {
        val tree = saved() ?: return emptyList()
        val out = mutableListOf<Map<String, Any>>()
        fun walk(parent: String, depth: Int) {
            val below = mutableListOf<String>()
            context.contentResolver.query(
                DocumentsContract.buildChildDocumentsUriUsingTree(tree, parent),
                arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE, Document.COLUMN_SIZE, Document.COLUMN_LAST_MODIFIED),
                null, null, null,
            )?.use { c ->
                while (c.moveToNext() && out.size < 2000) {
                    val id = c.getString(0) ?: continue
                    val name = c.getString(1).orEmpty()
                    if (c.getString(2) == Document.MIME_TYPE_DIR) below += id
                    else if (name.endsWith(".gpx", true) || name.endsWith(".tcx", true)) {
                        out += mapOf("id" to id, "name" to name, "size" to c.getLong(3), "time" to c.getLong(4))
                    }
                }
            }
            if (depth > 0) below.forEach { walk(it, depth - 1) }
        }
        walk(DocumentsContract.getTreeDocumentId(tree), 1)
        return out
    }

    fun read(id: String): ByteArray? {
        val tree = saved() ?: return null
        return context.contentResolver.openInputStream(DocumentsContract.buildDocumentUriUsingTree(tree, id))?.use { it.readBytes() }
    }

    companion object {
        private const val KEY = "route_folder"
        private const val STORAGE = "com.android.externalstorage.documents"
        private val PLACES = listOf("삼성 헬스", "Samsung Health").flatMap { listOf("Download/$it/GPX", "Download/$it") }
    }
}
