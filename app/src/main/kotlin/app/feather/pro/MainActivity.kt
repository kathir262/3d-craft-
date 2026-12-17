package app.feather.pro

import android.annotation.SuppressLint
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.view.WindowManager
import android.webkit.*
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.webkit.WebViewAssetLoader

class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private lateinit var assetLoader: WebViewAssetLoader

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        WebView.setWebContentsDebuggingEnabled(true)

        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).let { controller ->
            controller.hide(WindowInsetsCompat.Type.systemBars())
            controller.systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        assetLoader = WebViewAssetLoader.Builder()
            .setDomain(ASSET_HOST)
            .addPathHandler("/", WebViewAssetLoader.AssetsPathHandler(this))
            .build()

        webView = WebView(this).apply {
            setBackgroundColor(0xFF222222.toInt())

            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                databaseEnabled = true
                allowFileAccess = false
                allowContentAccess = false
                mediaPlaybackRequiresUserGesture = false
                mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                cacheMode = WebSettings.LOAD_DEFAULT
                useWideViewPort = true
                loadWithOverviewMode = true
                setSupportZoom(false)
                builtInZoomControls = false
                displayZoomControls = false
                textZoom = 100
            }

            addJavascriptInterface(FeatherIPC(this@MainActivity), "FeatherIPCAndroid")

            webViewClient = object : WebViewClient() {
                override fun shouldInterceptRequest(
                    view: WebView,
                    request: WebResourceRequest
                ): WebResourceResponse? {
                    val url = request.url
                    if (url.host == ASSET_HOST) {
                        val path = url.path ?: "/"
                        // Directory-style paths like /note, /home, /index → serve index.html
                        if (!path.contains('.') || path.endsWith(".feather")) {
                            val cleanPath = path.trimStart('/')
                            val segment = cleanPath.split("?")[0].split("/")[0]
                            if (segment in ENTRY_PAGES) {
                                val newUri = url.buildUpon()
                                    .path("/$segment/index.html")
                                    .build()
                                return assetLoader.shouldInterceptRequest(newUri)
                            }
                        }
                    }
                    return assetLoader.shouldInterceptRequest(request.url)
                }

                override fun onPageStarted(view: WebView, url: String?, favicon: android.graphics.Bitmap?) {
                    super.onPageStarted(view, url, favicon)
                    view.evaluateJavascript(BRIDGE_SCRIPT, null)
                }

                override fun shouldOverrideUrlLoading(
                    view: WebView,
                    request: WebResourceRequest
                ): Boolean {
                    val url = request.url
                    if (url.host == ASSET_HOST) {
                        val path = url.path ?: "/"
                        // Rewrite directory paths to index.html before loading
                        if (!path.contains('.') || path.endsWith(".feather")) {
                            val segment = path.trimStart('/').split("/")[0]
                            if (segment in ENTRY_PAGES) {
                                val query = url.query
                                val newUrl = "https://$ASSET_HOST/$segment/index.html" +
                                    if (query != null) "?$query" else ""
                                view.loadUrl(newUrl)
                                return true
                            }
                        }
                        return false
                    }
                    if (url.scheme == "feather") return false
                    startActivity(Intent(Intent.ACTION_VIEW, url))
                    return true
                }
            }

            webChromeClient = object : WebChromeClient() {
                override fun onConsoleMessage(consoleMessage: ConsoleMessage?): Boolean {
                    consoleMessage?.let {
                        android.util.Log.d("FeatherWeb", "${it.messageLevel()}: ${it.message()} [${it.sourceId()}:${it.lineNumber()}]")
                    }
                    return true
                }
            }
        }

        setContentView(webView)
        loadHome()
    }

    fun loadHome() {
        runOnUiThread { webView.loadUrl("https://$ASSET_HOST/home/index.html") }
    }

    fun loadNote(path: String? = null) {
        val url = if (path != null) {
            "https://$ASSET_HOST/note/index.html?path=${Uri.encode(path)}"
        } else {
            "https://$ASSET_HOST/note/index.html"
        }
        webView.loadUrl(url)
    }

    fun evaluateJs(script: String) {
        runOnUiThread {
            webView.evaluateJavascript(script, null)
        }
    }

    override fun onBackPressed() {
        if (webView.canGoBack()) {
            webView.goBack()
        } else {
            super.onBackPressed()
        }
    }

    override fun onResume() {
        super.onResume()
        webView.onResume()
    }

    override fun onPause() {
        webView.onPause()
        super.onPause()
    }

    override fun onDestroy() {
        webView.destroy()
        super.onDestroy()
    }

    companion object {
        private const val ASSET_HOST = "appassets.androidplatform.net"
        private val ENTRY_PAGES = setOf("note", "home", "index")
        private const val BRIDGE_SCRIPT = """
            (function() {
                if (window.__featherBridgeReady) return;
                window.__featherBridgeReady = true;

                // Shim the iOS webkit bridge so the existing JS code works unchanged
                window.webkit = {
                    messageHandlers: {
                        FeatherIPC: {
                            postMessage: function(msg) {
                                try {
                                    var str = typeof msg === 'string' ? msg : JSON.stringify(msg);
                                    window.FeatherIPCAndroid.postMessage(str);
                                    return Promise.resolve();
                                } catch(e) {
                                    console.log('[FeatherBridge] post error: ' + e.message);
                                    return Promise.reject(e);
                                }
                            }
                        }
                    }
                };

                // Also set the Android interface so environment check passes
                if (!window.FeatherIPC) {
                    window.FeatherIPC = window.webkit.messageHandlers.FeatherIPC;
                }

                // Stub for onAppMessageReceive if not set
                if (!window.onAppMessageReceive) {
                    window.onAppMessageReceive = function(id, success, data) {
                        console.log('[FeatherBridge] receive: ' + id);
                    };
                }

                console.log('[FeatherBridge] Android bridge ready');
            })();
        """
    }
}
