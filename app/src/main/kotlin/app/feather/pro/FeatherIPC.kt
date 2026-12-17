package app.feather.pro

import android.content.ContentValues
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Base64
import android.util.Log
import android.webkit.JavascriptInterface
import android.widget.Toast
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream

class FeatherIPC(private val activity: MainActivity) {

    companion object {
        private const val TAG = "FeatherIPC"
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
                "fs.export", "fs.import" -> throw IllegalStateException("Import/export is not available on Android yet")
                "open.gallery" -> { handleOpenUrl(JSONObject().put("url", json.optString("origin", "https://gallery.feather.art"))); null }
                "system_ui" -> { sendCallback("system_ui", true, null); null }
                "loaded" -> { sendCallback("loaded", true, null); null }
                else -> { Log.d(TAG, "Unhandled cmd: $cmd"); null }
            }
            reply(id, true, result ?: JSONObject())
        } catch (e: Exception) {
            Log.e(TAG, "IPC error: ${e.message}", e)
            reply(id, false, JSONObject().put("error", e.message ?: "error"))
        }
    }

    private fun reply(id: String?, ok: Boolean, data: Any) {
        if (id == null) return
        activity.evaluateJs("window.__featherReply && window.__featherReply(${JSONObject.quote(id)}, $ok, $data);")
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
