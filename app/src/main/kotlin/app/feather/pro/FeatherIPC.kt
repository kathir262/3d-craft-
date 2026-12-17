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

    @JavascriptInterface
    fun postMessage(message: String) {
        try {
            val json = JSONObject(message)
            val cmd = json.optString("cmd", "")
            Log.d(TAG, "IPC cmd: $cmd")

            when (cmd) {
                "logevent" -> handleLogEvent(json)
                "navigate" -> handleNavigate(json)
                "share" -> handleShare(json)
                "saveimage" -> handleSaveImage(json)
                "haptic" -> handleHaptic(json)
                "openurl" -> handleOpenUrl(json)
                "toast" -> handleToast(json)
                "token" -> handleToken(json)
                "update.latest" -> handleUpdateCheck()
                "note" -> handleNote(json)
                "open.gallery" -> handleOpenUrl(JSONObject().put("url", json.optString("origin", "https://gallery.feather.art")))
                "system_ui" -> sendCallback("system_ui", true, null)
                "loaded" -> sendCallback("loaded", true, null)
                else -> Log.d(TAG, "Unhandled cmd: $cmd — $message")
            }
        } catch (e: Exception) {
            Log.e(TAG, "IPC error: ${e.message}", e)
        }
    }

    private fun handleLogEvent(json: JSONObject) {
        val name = json.optString("name", "")
        Log.d(TAG, "Event: $name")
    }

    private fun handleNote(json: JSONObject) {
        val fun_ = json.optString("fun", "")
        val path = json.optString("path", "")
        when (fun_) {
            "open" -> activity.runOnUiThread {
                activity.loadNote(if (path == "/" || path.isEmpty()) null else path)
            }
            "create" -> activity.runOnUiThread {
                activity.loadNote(null)
            }
            else -> activity.runOnUiThread {
                activity.loadNote(if (path == "/" || path.isEmpty()) null else path)
            }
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
