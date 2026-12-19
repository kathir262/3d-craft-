package app.feather.pro

import android.annotation.SuppressLint
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.view.WindowManager
import android.webkit.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.webkit.WebViewAssetLoader
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.File

class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private lateinit var assetLoader: WebViewAssetLoader
    val fs: FeatherFs by lazy { FeatherFs(File(filesDir, "feather")) }

    private var pendingExport: ((Uri?) -> Unit)? = null
    private var pendingImport: ((List<Uri>) -> Unit)? = null

    private val exportLauncher =
        registerForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
            pendingExport?.invoke(uri)
            pendingExport = null
        }

    private val importLauncher =
        registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
            pendingImport?.invoke(uris)
            pendingImport = null
        }

    // The page imports images and models through <input type="file">, which a WebView only honours
    // when the host app answers onShowFileChooser.
    private var fileChooserCallback: ValueCallback<Array<Uri>>? = null

    private val fileChooserLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            fileChooserCallback?.onReceiveValue(
                WebChromeClient.FileChooserParams.parseResult(result.resultCode, result.data)
            )
            fileChooserCallback = null
        }

    fun pickExportTarget(suggestedName: String, onResult: (Uri?) -> Unit) {
        runOnUiThread {
            pendingExport = onResult
            exportLauncher.launch(suggestedName)
        }
    }

    fun pickImportSources(onResult: (List<Uri>) -> Unit) {
        runOnUiThread {
            pendingImport = onResult
            importLauncher.launch(arrayOf("*/*"))
        }
    }

    private fun brightenButtons(d: androidx.appcompat.app.AlertDialog) {
        listOf(
            androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE,
            androidx.appcompat.app.AlertDialog.BUTTON_NEGATIVE
        ).forEach { d.getButton(it)?.setTextColor(android.graphics.Color.WHITE) }
    }

    // Raw Android-level pen/touch diagnostics, debuggable builds only. Shows what the system
    // delivers (tool type, button state, pressure) before the WebView turns it into pointer events.
    private val inputDebug by lazy {
        (applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0
    }
    private var rawMoves = 0

    private fun logRaw(src: String, ev: android.view.MotionEvent) {
        if (!inputDebug) return
        val action = ev.actionMasked
        if ((action == android.view.MotionEvent.ACTION_MOVE || action == android.view.MotionEvent.ACTION_HOVER_MOVE) &&
            ++rawMoves % 15 != 0) return
        val tools = (0 until ev.pointerCount).joinToString(",") {
            when (ev.getToolType(it)) {
                android.view.MotionEvent.TOOL_TYPE_FINGER -> "finger"
                android.view.MotionEvent.TOOL_TYPE_STYLUS -> "stylus"
                android.view.MotionEvent.TOOL_TYPE_ERASER -> "eraser"
                android.view.MotionEvent.TOOL_TYPE_MOUSE -> "mouse"
                else -> "other"
            }
        }
        android.util.Log.d(
            "FeatherRaw",
            "$src ${android.view.MotionEvent.actionToString(action)} n=${ev.pointerCount} tool=$tools " +
                "btn=${ev.buttonState} p=${"%.2f".format(ev.pressure)} size=${"%.2f".format(ev.size)} " +
                "xy=${ev.x.toInt()},${ev.y.toInt()} flags=${ev.flags}"
        )
    }

    // Stylus buttons (S Pen side button, Wacom / XP-Pen / Huion barrel buttons that use Android's
    // standard flags). Chrome does not expose them on pointer events, so they are read from the raw
    // MotionEvent and handed to the page, which maps them to its Squeeze / Double-tap actions.
    private val penHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private var penButtons = 0
    private val penReleaseAll = Runnable { applyPenButtons(0) }

    private fun penButtonBits(ev: android.view.MotionEvent): Int {
        val state = ev.buttonState
        var bits = 0
        if (state and android.view.MotionEvent.BUTTON_STYLUS_PRIMARY != 0) bits = bits or PEN_PRIMARY
        if (state and (android.view.MotionEvent.BUTTON_STYLUS_SECONDARY or android.view.MotionEvent.BUTTON_SECONDARY) != 0)
            bits = bits or PEN_SECONDARY
        return bits
    }

    private fun trackStylus(ev: android.view.MotionEvent) {
        val tool = ev.getToolType(0)
        if (tool != android.view.MotionEvent.TOOL_TYPE_STYLUS && tool != android.view.MotionEvent.TOOL_TYPE_ERASER) return
        if (ev.actionMasked == android.view.MotionEvent.ACTION_HOVER_EXIT) {
            // The pen going from hover to touch sends EXIT then DOWN; only release if nothing follows.
            penHandler.postDelayed(penReleaseAll, 200)
            return
        }
        penHandler.removeCallbacks(penReleaseAll)
        applyPenButtons(penButtonBits(ev))
    }

    private fun applyPenButtons(now: Int) {
        val changed = now xor penButtons
        if (changed == 0) return
        penButtons = now
        fun send(bit: Int, kind: String) {
            if (changed and bit == 0) return
            val down = now and bit != 0
            if (inputDebug) android.util.Log.d("FeatherRaw", "pen button $kind ${if (down) "down" else "up"}")
            webView.evaluateJavascript("window.__featherPen && window.__featherPen('$kind', $down)", null)
        }
        send(PEN_PRIMARY, "primary")
        send(PEN_SECONDARY, "secondary")
    }

    override fun dispatchTouchEvent(ev: android.view.MotionEvent): Boolean {
        logRaw("touch", ev)
        trackStylus(ev)
        return super.dispatchTouchEvent(ev)
    }

    override fun dispatchGenericMotionEvent(ev: android.view.MotionEvent): Boolean {
        logRaw("hover", ev)
        trackStylus(ev)
        return super.dispatchGenericMotionEvent(ev)
    }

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
                    if (url.host == ASSET_HOST && (url.path ?: "").startsWith("/fs/")) {
                        return serveFs(url)
                    }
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
                    if (url.host == ASSET_HOST) return false
                    if (url.scheme == "feather") return false
                    startActivity(Intent(Intent.ACTION_VIEW, url))
                    return true
                }
            }

            webChromeClient = object : WebChromeClient() {
                override fun onShowFileChooser(
                    view: WebView,
                    callback: ValueCallback<Array<Uri>>,
                    params: FileChooserParams
                ): Boolean {
                    fileChooserCallback?.onReceiveValue(null)
                    fileChooserCallback = callback
                    return try {
                        fileChooserLauncher.launch(params.createIntent())
                        true
                    } catch (e: Exception) {
                        fileChooserCallback = null
                        callback.onReceiveValue(null)
                        false
                    }
                }

                // The page renames groups, shots and resources with window.prompt(). The stock WebView
                // dialog ("The page at ... says:", cramped, no focus) is replaced with a normal dialog.
                override fun onJsPrompt(
                    view: WebView, url: String?, message: String?, defaultValue: String?, result: JsPromptResult
                ): Boolean {
                    val pad = (20 * resources.displayMetrics.density).toInt()
                    val input = android.widget.EditText(this@MainActivity).apply {
                        setText(defaultValue ?: "")
                        setSingleLine()
                        setSelectAllOnFocus(true)
                        imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_DONE
                    }
                    val box = android.widget.FrameLayout(this@MainActivity).apply {
                        setPadding(pad, pad / 2, pad, 0)
                        addView(input)
                    }
                    val dialog = androidx.appcompat.app.AlertDialog.Builder(this@MainActivity)
                        .setTitle(message ?: "")
                        .setView(box)
                        .setPositiveButton(android.R.string.ok) { _, _ -> result.confirm(input.text.toString()) }
                        .setNegativeButton(android.R.string.cancel) { _, _ -> result.cancel() }
                        .setOnCancelListener { result.cancel() }
                        .create()
                    input.setOnEditorActionListener { _, _, _ ->
                        dialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE).performClick()
                        true
                    }
                    dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE)
                    dialog.show()
                    brightenButtons(dialog)
                    input.requestFocus()
                    return true
                }

                override fun onJsAlert(view: WebView, url: String?, message: String?, result: JsResult): Boolean {
                    androidx.appcompat.app.AlertDialog.Builder(this@MainActivity)
                        .setMessage(message ?: "")
                        .setPositiveButton(android.R.string.ok) { _, _ -> result.confirm() }
                        .setOnCancelListener { result.cancel() }
                        .create().also { it.show(); brightenButtons(it) }
                    return true
                }

                override fun onJsConfirm(view: WebView, url: String?, message: String?, result: JsResult): Boolean {
                    androidx.appcompat.app.AlertDialog.Builder(this@MainActivity)
                        .setMessage(message ?: "")
                        .setPositiveButton(android.R.string.ok) { _, _ -> result.confirm() }
                        .setNegativeButton(android.R.string.cancel) { _, _ -> result.cancel() }
                        .setOnCancelListener { result.cancel() }
                        .create().also { it.show(); brightenButtons(it) }
                    return true
                }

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
        runOnUiThread { webView.loadUrl("https://$ASSET_HOST/home/recents") }
    }

    fun loadNote(path: String? = null) {
        val url = if (path != null) {
            "https://$ASSET_HOST/note/index.html?path=${Uri.encode(path)}"
        } else {
            "https://$ASSET_HOST/note/index.html"
        }
        runOnUiThread { webView.loadUrl(url) }
    }

    private fun serveFs(url: Uri): WebResourceResponse {
        fun q(k: String) = url.getQueryParameter(k) ?: ""
        fun json(o: JSONObject) = fsResponse(200, "application/json", o.toString().toByteArray())
        return try {
            when (url.path?.removePrefix("/fs/")) {
                "ls" -> json(fs.ls(q("path"), q("all") == "true", q("simple") == "true"))
                "head" -> json(fs.head(q("path")))
                "stats" -> json(fs.stats(q("path").ifEmpty { "/" }))
                "get" -> fs.read(q("path")).let { b ->
                    fsResponse(200, "application/octet-stream", b.bytes, b.title?.let { mapOf("x-title" to it) })
                }
                "thumbnail" -> fsResponse(200, "image/png", fs.thumbnail(q("path")))
                "mkdir" -> { fs.mkdir(q("path"), q("name")); json(JSONObject()) }
                "rm" -> { fs.rm(q("path")); json(JSONObject()) }
                "mv" -> { fs.mv(q("src"), q("dst")); json(JSONObject()) }
                "cp" -> { fs.cp(q("src"), q("dst")); json(JSONObject()) }
                "title" -> { fs.setTitle(q("path"), q("title")); json(JSONObject()) }
                else -> fsError(404, "Not found")
            }
        } catch (e: FeatherFs.FsException) {
            fsError(e.status, e.message ?: "error")
        } catch (e: Exception) {
            android.util.Log.e("FeatherFs", "fs error: ${url.path}", e)
            fsError(500, e.message ?: "error")
        }
    }

    private fun fsError(status: Int, message: String) =
        fsResponse(status, "application/json", JSONObject().put("error", message).toString().toByteArray())

    private fun fsResponse(
        status: Int,
        mime: String,
        body: ByteArray,
        extra: Map<String, String>? = null
    ): WebResourceResponse {
        val headers = mutableMapOf("Cache-Control" to "no-store")
        extra?.let { headers.putAll(it) }
        val reason = if (status == 200) "OK" else "Error"
        return WebResourceResponse(mime, null, status, reason, headers, ByteArrayInputStream(body))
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
        private const val PEN_PRIMARY = 1
        private const val PEN_SECONDARY = 2
        private const val ASSET_HOST = "appassets.androidplatform.net"
        private val ENTRY_PAGES = setOf("note", "home", "index")
        private const val BRIDGE_SCRIPT = """
            (function() {
                if (window.__featherBridgeReady) return;
                window.__featherBridgeReady = true;

                var pending = {};
                var seq = 0;

                window.__featherReply = function(id, ok, data) {
                    var p = pending[id];
                    if (!p) return;
                    delete pending[id];
                    if (ok) p.resolve(data);
                    else p.reject(data && data.error !== undefined ? data.error : 'Job failed');
                };

                function touchRecent(path) {
                    try {
                        if (typeof path !== 'string' || path.charAt(0) !== '/' || path.slice(-8) !== '.feather') return;
                        var key = 'home-recents';
                        var list = JSON.parse(localStorage.getItem(key) || '[]');
                        if (!Array.isArray(list)) list = [];
                        if (list[0] === path) return;
                        list = [path].concat(list.filter(function(p) { return p !== path; })).slice(0, 100);
                        localStorage.setItem(key, JSON.stringify(list));
                    } catch (e) {}
                }

                // iOS replies to every message; IPC.post() returns that reply, so the shim must too.
                window.webkit = {
                    messageHandlers: {
                        FeatherIPC: {
                            postMessage: function(msg) {
                                return new Promise(function(resolve, reject) {
                                    try {
                                        var obj = typeof msg === 'string' ? JSON.parse(msg) : Object.assign({}, msg);
                                        var id = 'm' + (++seq);
                                        obj._id = id;
                                        pending[id] = { resolve: resolve, reject: reject };
                                        if (obj.cmd === 'fs.write' || (obj.cmd === 'note' && (obj.fun === 'open' || obj.fun === 'close'))) {
                                            touchRecent(obj.path);
                                        }
                                        window.FeatherIPCAndroid.postMessage(JSON.stringify(obj));
                                    } catch (e) {
                                        console.log('[FeatherBridge] post error: ' + e.message);
                                        reject(e);
                                    }
                                });
                            }
                        }
                    }
                };

                if (!window.FeatherIPC) {
                    window.FeatherIPC = window.webkit.messageHandlers.FeatherIPC;
                }

                if (!window.onAppMessageReceive) {
                    window.onAppMessageReceive = function(id, success, data) {
                        console.log('[FeatherBridge] receive: ' + id);
                    };
                }

                // shouldInterceptRequest cannot read POST bodies, so FormData mutations to /fs/*
                // are re-sent as GET requests with the fields in the query string.
                var xOpen = XMLHttpRequest.prototype.open;
                var xSend = XMLHttpRequest.prototype.send;
                var MUTATIONS = /^\/fs\/(mkdir|rm|mv|cp|title)${'$'}/;
                XMLHttpRequest.prototype.open = function(method, url) {
                    this.__featherUrl = url;
                    return xOpen.apply(this, arguments);
                };
                XMLHttpRequest.prototype.send = function(body) {
                    if (this.__featherUrl && typeof FormData !== 'undefined' && body instanceof FormData) {
                        var u;
                        try { u = new URL(this.__featherUrl, location.href); } catch (e) {}
                        if (u && MUTATIONS.test(u.pathname)) {
                            var parts = [];
                            body.forEach(function(v, k) {
                                parts.push(encodeURIComponent(k) + '=' + encodeURIComponent(String(v)));
                            });
                            xOpen.call(this, 'GET', u.pathname + '?' + parts.join('&'), true);
                            return xSend.call(this, null);
                        }
                    }
                    return xSend.apply(this, arguments);
                };

                // A WebView ignores <a download href="blob:..."> clicks, which is how the page saves
                // MP4/GIF/GLTF/OBJ exports. Remember each blob and hand it to native instead.
                var blobs = {};
                var makeUrl = URL.createObjectURL.bind(URL);
                URL.createObjectURL = function(obj) {
                    var url = makeUrl(obj);
                    if (obj instanceof Blob) {
                        blobs[url] = obj;
                        setTimeout(function() { delete blobs[url]; }, 120000);
                    }
                    return url;
                };
                function sendDownload(blob, name) {
                    var r = new FileReader();
                    r.onload = function() {
                        var s = String(r.result);
                        var i = s.indexOf('base64,');
                        if (i === -1) return;
                        window.webkit.messageHandlers.FeatherIPC.postMessage({
                            cmd: 'download', content: s.substring(i + 7), filename: name,
                            mimeType: blob.type, encoded: true
                        }).catch(function(e) { console.log('[FeatherBridge] download failed: ' + e); });
                    };
                    r.readAsDataURL(blob);
                }
                function interceptAnchor(a) {
                    if (!a || !a.hasAttribute || !a.hasAttribute('download')) return false;
                    var href = a.href || '';
                    if (href.indexOf('data:') === 0) {
                        // The quick PNG export saves a canvas data URL instead of a blob.
                        var comma = href.indexOf(',');
                        var head = href.substring(5, comma);
                        if (comma === -1 || head.indexOf(';base64') === -1) return false;
                        window.webkit.messageHandlers.FeatherIPC.postMessage({
                            cmd: 'download', content: href.substring(comma + 1),
                            filename: a.getAttribute('download') || 'download',
                            mimeType: head.split(';')[0], encoded: true
                        }).catch(function(e) { console.log('[FeatherBridge] download failed: ' + e); });
                        return true;
                    }
                    var blob = blobs[href];
                    if (!blob) return false;
                    sendDownload(blob, a.getAttribute('download') || 'download');
                    return true;
                }
                var anchorClick = HTMLAnchorElement.prototype.click;
                HTMLAnchorElement.prototype.click = function() {
                    if (interceptAnchor(this)) return;
                    return anchorClick.apply(this, arguments);
                };
                HTMLAnchorElement.prototype.dispatchEvent = function(e) {
                    if (e && e.type === 'click' && interceptAnchor(this)) return true;
                    return EventTarget.prototype.dispatchEvent.call(this, e);
                };
                document.addEventListener('click', function(e) {
                    var a = e.target && e.target.closest && e.target.closest('a[download]');
                    if (a && interceptAnchor(a)) e.preventDefault();
                }, true);

                // The editor's sliders (guide opacity on the bottom button, brush size/opacity) track a
                // finger with pointer events. Android Chrome claims such a touch as a pan and sends
                // pointercancel after the first move, which the button treats as a tap (it closed the
                // guide instead of changing its opacity). The effective touch-action stops at the nearest
                // scroll container, so this leaves scrollable panels alone.
                (function() {
                    if (location.pathname.indexOf('/note') !== 0) return;
                    var s = document.createElement('style');
                    s.textContent = 'html, body { touch-action: none; }';
                    (document.head || document.documentElement).appendChild(s);
                })();

                // Stylus buttons -> the page's own pencil hooks (the ones the iOS shell calls).
                // primary = S Pen side button: press+release runs the "Pen button" action; holding it
                // while the tip touches down swaps the pen/eraser mode like an Apple Pencil squeeze.
                // A quick double-click, or the secondary button, runs the "Double-click" action.
                (function() {
                    var held = false, began = false, pending = null, dbl = false;
                    function hooks() {
                        return (window.appPencilSqueeze && window.appPencilTap)
                            ? { sq: window.appPencilSqueeze, tap: window.appPencilTap } : null;
                    }
                    window.addEventListener('pointerdown', function(e) {
                        if (e.pointerType !== 'pen' || !held || began) return;
                        var h = hooks();
                        if (h) { began = true; h.sq('began'); }
                    }, true);
                    window.__featherPen = function(kind, down) {
                        var h = hooks();
                        if (!h) return;
                        if (kind === 'secondary') { if (down) h.tap(); return; }
                        if (kind !== 'primary') return;
                        if (down) {
                            held = true;
                            if (pending) { clearTimeout(pending); pending = null; dbl = true; h.tap(); }
                            return;
                        }
                        held = false;
                        if (dbl) { dbl = false; return; }
                        if (began) { began = false; h.sq('ended'); return; }
                        var fire = function() { pending = null; h.sq('began'); h.sq('ended'); };
                        // Only delay a single press when a double-click action is set.
                        if (localStorage.getItem('doubleTapOption') !== 'off') pending = setTimeout(fire, 300);
                        else fire();
                    };
                })();

                // Opt-in pen/touch diagnostics: localStorage['feather-input-debug'] = '1' makes every
                // pointer down/up/cancel (and every 15th move) show up in logcat under FeatherWeb.
                (function() {
                    var moves = 0;
                    function log(e) {
                        if (localStorage.getItem('feather-input-debug') !== '1') return;
                        if (e.type === 'pointermove' && (++moves % 15) !== 0) return;
                        var t = e.target && e.target.tagName ? e.target.tagName.toLowerCase() : '?';
                        console.log('[input] ' + e.type + ' ' + e.pointerType + ' id=' + e.pointerId +
                            ' btn=' + e.buttons + ' p=' + (e.pressure != null ? e.pressure.toFixed(2) : '-') +
                            ' tilt=' + e.tiltX + ',' + e.tiltY + ' w=' + Math.round(e.width) + ' tgt=' + t +
                            ' xy=' + Math.round(e.clientX) + ',' + Math.round(e.clientY) +
                            ' trusted=' + e.isTrusted);
                    }
                    ['pointerdown', 'pointerup', 'pointercancel', 'pointermove', 'pointerover', 'pointerleave', 'gotpointercapture', 'lostpointercapture']
                        .forEach(function(n) { window.addEventListener(n, log, true); });
                })();

                // Recording at this tablet's native pixel density (about 4.9 MP) only manages ~13 fps and
                // 3.2 MP only ~15; the H.264 encoder holds ~29 fps up to about 2 MP (roughly 1080p). The
                // page's recorder calls this around a recording to cap the canvas size, then restore it.
                var nativeDprDesc = Object.getOwnPropertyDescriptor(window, 'devicePixelRatio');
                var REC_MAX_PIXELS = 2000000;
                window.__featherRecScale = function(on) {
                    if (!nativeDprDesc || !nativeDprDesc.get) return Promise.resolve();
                    var native = nativeDprDesc.get.call(window);
                    var cap = Math.sqrt(REC_MAX_PIXELS / (window.innerWidth * window.innerHeight));
                    if (on && cap < native) {
                        Object.defineProperty(window, 'devicePixelRatio', { configurable: true, get: function() { return cap; } });
                    } else {
                        Object.defineProperty(window, 'devicePixelRatio', nativeDprDesc);
                    }
                    window.dispatchEvent(new Event('resize'));
                    return new Promise(function(r) { setTimeout(r, on ? 600 : 0); });
                };

                console.log('[FeatherBridge] Android bridge ready');
            })();
        """
    }
}
