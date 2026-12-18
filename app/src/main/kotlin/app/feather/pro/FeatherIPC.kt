package app.feather.pro

import android.content.ContentValues
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.util.Base64
import android.util.Log
import android.webkit.JavascriptInterface
import android.widget.Toast
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

class FeatherIPC(private val activity: MainActivity) {

    companion object {
        private const val TAG = "FeatherIPC"
        private val Deferred = Any()
    }

    // The page's IPC.post() returns this call's reply (iOS uses WKScriptMessageHandlerWithReply),
    // so every message gets exactly one reply, keyed by the `_id` the JS shim attaches.
    @JavascriptInterface
    fun postMessage(message: String) {
        var id: String? = null
        try {
            val json = JSONObject(message)
            id = json.optString("_id", "").ifEmpty { null }
            val cmd = json.optString("cmd", "")
            if (cmd != "logevent") Log.d(TAG, "IPC cmd: $cmd")

            val result: Any? = when (cmd) {
                "logevent" -> { handleLogEvent(json); null }
                "navigate" -> { handleNavigate(json); null }
                "share" -> { handleShare(json); null }
                "saveimage" -> { handleSaveImage(json); null }
                "haptic" -> { handleHaptic(json); null }
                "openurl" -> { handleOpenUrl(json); null }
                "toast" -> { handleToast(json); null }
                "token" -> { handleToken(json); null }
                "update.latest" -> { handleUpdateCheck(); JSONObject.NULL }
                "note" -> { handleNote(json); null }
                "fs.write" -> handleFsWrite(json)
                "fs.export" -> handleExport(id, json)
                "fs.import" -> handleImport(id, json)
                "download" -> handleDownload(json)
                "app_info" -> handleAppInfo()
                // No Android counterpart: Apple Pencil haptics, the App Store rating prompt, and ARKit.
                "feedback", "review.request", "ar" -> JSONObject()
                "open.gallery" -> { handleOpenUrl(JSONObject().put("url", json.optString("origin", "https://gallery.feather.art"))); null }
                "system_ui" -> { sendCallback("system_ui", true, null); null }
                "loaded" -> { sendCallback("loaded", true, null); null }
                else -> { Log.d(TAG, "Unhandled cmd: $cmd"); null }
            }
            if (result !== Deferred) reply(id, true, result ?: JSONObject())
        } catch (e: Exception) {
            Log.e(TAG, "IPC error: ${e.message}", e)
            reply(id, false, JSONObject().put("error", e.message ?: "error"))
        }
    }

    private fun reply(id: String?, ok: Boolean, data: Any) {
        if (id == null) return
        activity.evaluateJs("window.__featherReply && window.__featherReply(${JSONObject.quote(id)}, $ok, $data);")
    }

    private fun pathsOf(arr: org.json.JSONArray?, into: MutableList<String>) {
        if (arr == null) return
        for (i in 0 until arr.length()) {
            when (val o = arr.get(i)) {
                is String -> into.add(o)
                is JSONObject -> into.add(
                    o.optString("path").ifEmpty { o.optString("relpath", "/").trimEnd('/') + "/" + o.optString("name") }
                )
            }
        }
    }

    private fun handleExport(id: String?, json: JSONObject): Any {
        val files = mutableListOf<String>()
        val dirs = mutableListOf<String>()
        val payload = json.optString("payload", "")
        if (payload.isNotEmpty()) {
            val p = JSONObject(payload)
            pathsOf(p.optJSONArray("files"), files)
            pathsOf(p.optJSONArray("dirs"), dirs)
        } else {
            dirs.add(json.optString("path", "/").ifEmpty { "/" })
        }
        Thread {
            try {
                val entries = activity.fs.exportEntries(files, dirs)
                if (entries.isEmpty()) throw IllegalStateException("Nothing to export")
                val single = entries.size == 1 && dirs.isEmpty()
                val name = if (single) {
                    val title = activity.fs.head("/" + entries[0].first).getJSONObject("file").optString("title")
                    title.replace(Regex("[\\\\/:*?\"<>|]"), "_").trim().ifEmpty { "Untitled" } + ".feather"
                } else {
                    "Feather Export.zip"
                }
                activity.pickExportTarget(name) { uri ->
                    if (uri == null) {
                        reply(id, false, JSONObject().put("error", "Cancelled"))
                        return@pickExportTarget
                    }
                    Thread {
                        try {
                            activity.contentResolver.openOutputStream(uri, "wt")!!.use { out ->
                                if (single) {
                                    out.write(entries[0].second.readBytes())
                                } else {
                                    ZipOutputStream(out).use { zip ->
                                        entries.forEach { (entryName, file) ->
                                            zip.putNextEntry(ZipEntry(entryName))
                                            file.inputStream().use { it.copyTo(zip) }
                                            zip.closeEntry()
                                        }
                                    }
                                }
                            }
                            activity.runOnUiThread { Toast.makeText(activity, "Exported ${entries.size} file(s)", Toast.LENGTH_SHORT).show() }
                            reply(id, true, JSONObject().put("count", entries.size))
                        } catch (e: Exception) {
                            Log.e(TAG, "Export write failed", e)
                            reply(id, false, JSONObject().put("error", e.message ?: "Export failed"))
                        }
                    }.start()
                }
            } catch (e: Exception) {
                Log.e(TAG, "Export failed", e)
                reply(id, false, JSONObject().put("error", e.message ?: "Export failed"))
            }
        }.start()
        return Deferred
    }

    private fun displayName(uri: Uri): String =
        activity.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0) else null
        } ?: uri.lastPathSegment.orEmpty()

    private fun handleImport(id: String?, json: JSONObject): Any {
        val dir = json.optString("path", "/").ifEmpty { "/" }
        activity.pickImportSources { uris ->
            if (uris.isEmpty()) {
                reply(id, false, JSONObject().put("error", "Cancelled"))
                return@pickImportSources
            }
            Thread {
                try {
                    val fs = activity.fs
                    var count = 0
                    for (uri in uris) {
                        val name = displayName(uri)
                        val bytes = activity.contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: continue
                        if (name.endsWith(".zip", ignoreCase = true)) {
                            ZipInputStream(bytes.inputStream()).use { zip ->
                                while (true) {
                                    val entry = zip.nextEntry ?: break
                                    if (entry.isDirectory) continue
                                    val data = zip.readBytes()
                                    if (!fs.isFeather(data)) continue
                                    val parent = entry.name.substringBeforeLast('/', "")
                                    val target = if (parent.isEmpty()) dir else dir.trimEnd('/') + "/" + parent
                                    fs.importFile(target, entry.name.substringAfterLast('/'), data)
                                    count++
                                }
                            }
                        } else if (fs.isFeather(bytes)) {
                            val fileName = name.ifEmpty { "Imported" }.let { if (it.endsWith(".feather")) it else "$it.feather" }
                            fs.importFile(dir, fileName, bytes)
                            count++
                        }
                    }
                    if (count == 0) throw IllegalStateException("No Feather files found")
                    activity.runOnUiThread { Toast.makeText(activity, "Imported $count file(s)", Toast.LENGTH_SHORT).show() }
                    reply(id, true, JSONObject().put("count", count))
                } catch (e: Exception) {
                    Log.e(TAG, "Import failed", e)
                    reply(id, false, JSONObject().put("error", e.message ?: "Import failed"))
                }
            }.start()
        }
        return Deferred
    }

    private fun handleLogEvent(json: JSONObject) {
        val name = json.optString("name", "")
        Log.d(TAG, "Event: $name")
    }

    private fun handleFsWrite(json: JSONObject): JSONObject {
        val path = json.optString("path", "")
        val file = json.optString("file", "")
        if (path.isEmpty() || file.isEmpty()) throw IllegalArgumentException("Missing path or file")
        val saved = activity.fs.write(path, Base64.decode(file, Base64.DEFAULT))
        Log.d(TAG, "fs.write $saved")
        return JSONObject().put("path", saved)
    }

    private fun handleNote(json: JSONObject) {
        val path = json.optString("path", "")
        when (json.optString("fun", "")) {
            "close" -> activity.loadHome()
            "loading", "box" -> {}
            else -> activity.loadNote(if (path == "/" || path.isEmpty()) null else path)
        }
    }

    private fun handleNavigate(json: JSONObject) {
        val page = json.optString("page", "")
        val path = json.optString("path", "")
        activity.runOnUiThread {
            when (page) {
                "home" -> activity.loadHome()
                "note" -> activity.loadNote(path.ifEmpty { null })
                else -> Log.d(TAG, "Navigate to unknown page: $page")
            }
        }
    }

    private fun handleShare(json: JSONObject) {
        val text = json.optString("text", "")
        val url = json.optString("url", "")
        activity.runOnUiThread {
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_TEXT, if (url.isNotEmpty()) url else text)
            }
            activity.startActivity(Intent.createChooser(intent, "Share"))
        }
    }

    private fun handleAppInfo(): Any {
        val prefs = activity.getSharedPreferences("feather", android.content.Context.MODE_PRIVATE)
        val uuid = prefs.getString("uuid", null) ?: java.util.UUID.randomUUID().toString().also {
            prefs.edit().putString("uuid", it).apply()
        }
        val version = activity.packageManager.getPackageInfo(activity.packageName, 0).versionName ?: ""
        return JSONObject()
            .put("uuid", uuid)
            .put("osVersion", "Android ${Build.VERSION.RELEASE}")
            .put("build", version)
            .put("env", "release")
    }

    // Receives files the page builds in memory (MP4, GIF, GLTF, OBJ...) and files them in the
    // public media folders so the gallery and file manager can see them.
    private fun handleDownload(json: JSONObject): Any {
        val content = json.optString("content", "")
        if (content.isEmpty()) throw IllegalArgumentException("Nothing to save")
        val bytes = Base64.decode(content, Base64.DEFAULT)
        val mime = json.optString("mimeType", "").ifEmpty { "application/octet-stream" }
        var name = json.optString("filename", "").replace(Regex("[\\\\/:*?\"<>|]"), "_").trim()
        if (name.isEmpty() || name.startsWith("download.")) {
            val ext = name.substringAfterLast('.', "").ifEmpty { "bin" }
            name = "Feather_${System.currentTimeMillis()}.$ext"
        }
        val (collection, folder) = when {
            mime.startsWith("video/") -> MediaStore.Video.Media.EXTERNAL_CONTENT_URI to Environment.DIRECTORY_MOVIES
            mime.startsWith("image/") -> MediaStore.Images.Media.EXTERNAL_CONTENT_URI to Environment.DIRECTORY_PICTURES
            else -> (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) MediaStore.Downloads.EXTERNAL_CONTENT_URI else MediaStore.Files.getContentUri("external")) to Environment.DIRECTORY_DOWNLOADS
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                put(MediaStore.MediaColumns.MIME_TYPE, mime)
                put(MediaStore.MediaColumns.RELATIVE_PATH, "$folder/Feather")
            }
            val uri = activity.contentResolver.insert(collection, values) ?: throw IllegalStateException("Could not create $name")
            activity.contentResolver.openOutputStream(uri)!!.use { it.write(bytes) }
        } else {
            val dir = File(Environment.getExternalStoragePublicDirectory(folder), "Feather")
            dir.mkdirs()
            File(dir, name).writeBytes(bytes)
        }
        activity.runOnUiThread { Toast.makeText(activity, "Saved to $folder/Feather/$name", Toast.LENGTH_LONG).show() }
        return JSONObject().put("filename", name)
    }

    private fun handleSaveImage(json: JSONObject) {
        val dataUrl = json.optString("data", "")
        if (dataUrl.isEmpty()) return

        try {
            val base64Data = dataUrl.substringAfter("base64,")
            val bytes = Base64.decode(base64Data, Base64.DEFAULT)
            val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)

            val filename = "feather_${System.currentTimeMillis()}.png"

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.Images.Media.DISPLAY_NAME, filename)
                    put(MediaStore.Images.Media.MIME_TYPE, "image/png")
                    put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/Feather")
                }
                val uri = activity.contentResolver.insert(
                    MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values
                )
                uri?.let {
                    activity.contentResolver.openOutputStream(it)?.use { out ->
                        bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
                    }
                }
            } else {
                val dir = File(
                    Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES),
                    "Feather"
                )
                dir.mkdirs()
                val file = File(dir, filename)
                FileOutputStream(file).use { out ->
                    bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
                }
            }

            activity.runOnUiThread {
                Toast.makeText(activity, "Saved to Pictures/Feather", Toast.LENGTH_SHORT).show()
            }
            sendCallback("saveimage", true, JSONObject().put("filename", filename))

        } catch (e: Exception) {
            Log.e(TAG, "Save image error: ${e.message}", e)
            sendCallback("saveimage", false, JSONObject().put("error", e.message))
        }
    }

    private fun handleHaptic(json: JSONObject) {
        // Light haptic feedback
        @Suppress("DEPRECATION")
        activity.runOnUiThread {
            activity.window.decorView.performHapticFeedback(
                android.view.HapticFeedbackConstants.VIRTUAL_KEY
            )
        }
    }

    private fun handleOpenUrl(json: JSONObject) {
        val url = json.optString("url", "")
        if (url.isNotEmpty()) {
            activity.runOnUiThread {
                activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
            }
        }
    }

    private fun handleToast(json: JSONObject) {
        val text = json.optString("text", "")
        if (text.isNotEmpty()) {
            activity.runOnUiThread {
                Toast.makeText(activity, text, Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun handleToken(json: JSONObject) {
        sendCallback("token", true, JSONObject().put("token", ""))
    }

    private fun handleUpdateCheck() {
        sendCallback("update.latest", true, JSONObject().put("update", false))
    }

    private fun sendCallback(id: String, success: Boolean, data: JSONObject?) {
        val dataStr = data?.toString() ?: "null"
        activity.evaluateJs(
            "if(window.onAppMessageReceive) window.onAppMessageReceive('$id', $success, $dataStr);"
        )
    }
}
