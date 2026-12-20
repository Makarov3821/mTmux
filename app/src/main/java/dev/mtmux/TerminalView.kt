package dev.mtmux

import androidx.compose.ui.graphics.toArgb

import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.view.MotionEvent
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.webkit.WebResourceError
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.ConsoleMessage
import androidx.webkit.WebViewAssetLoader
import dev.mtmux.core.TerminalRowSelection
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

// Constructed only by Compose AndroidView; never inflated by XML layout tools.
@SuppressLint("SetJavaScriptEnabled", "ViewConstructor")
class TerminalView(
    context: Context,
    private val onReady: (Int, Int) -> Unit,
    private val onResize: (Int, Int) -> Unit,
    private val onInput: (String, String) -> Unit,
    private val onDraftInput: (String, String, String) -> Unit,
    private val onRendered: (Int) -> Unit,
    private val onFailure: (TerminalView, UiText) -> Unit,
    private val onPasteFinished: (String) -> Unit,
    private val onNotice: (TerminalStatus) -> Unit,
    private val onReading: (Boolean) -> Unit = {},
    private val onBinaryInput: (String, ByteArray) -> Unit = { _, _ -> },
    private val onFocusInput: () -> Unit = {},
    private val onOpenLink: (String, String) -> Unit = { _, _ -> },
    private val onSelectWideTable: (String, TerminalRowSelection?) -> Unit = { _, _ -> }
) : WebView(context) {
    private val acknowledgements = ConcurrentHashMap<String, CountDownLatch>()
    private val parseCallbacks = ConcurrentHashMap<String, () -> Unit>()
    private val sequence = AtomicLong()
    @Volatile private var disposed = false
    @Volatile private var failed = false
    @Volatile private var activeToken = ""
    private var pageReady = false
    private val pendingScripts = mutableListOf<String>()
    private val main = Handler(Looper.getMainLooper())
    private val startupTimeout = Runnable {
        if (usable() && !pageReady) {
            DebugLog.event(DebugLog.Event.WEB_INIT_TIMEOUT)
            failPage(R.string.web_init_incomplete)
        }
    }

    private fun usable() = !disposed && !failed

    init {
        setBackgroundColor(0xFF111916.toInt())
        settings.javaScriptEnabled = true
        settings.allowFileAccess = false
        settings.allowContentAccess = false
        settings.domStorageEnabled = false
        settings.setSupportMultipleWindows(false)
        val loader = WebViewAssetLoader.Builder()
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(context)).build()
        webViewClient = object : WebViewClient() {
            override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                DebugLog.event(DebugLog.Event.WEB_LOAD_FAILED,error.errorCode)
                if (request.isForMainFrame) failPage(R.string.web_load_failed)
            }
            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                DebugLog.event(DebugLog.Event.WEB_RENDERER_GONE, if (detail.didCrash()) 1 else 0)
                failPage(R.string.web_renderer_gone)
                return true
            }
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) = true
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse {
                return loader.shouldInterceptRequest(request.url)
                    ?: WebResourceResponse("text/plain", "UTF-8", 403, "Blocked", emptyMap(), ByteArrayInputStream(byteArrayOf()))
            }
        }
        webChromeClient = object : WebChromeClient() {
            override fun onConsoleMessage(message: ConsoleMessage): Boolean {
                if (usable() && message.messageLevel() == ConsoleMessage.MessageLevel.ERROR) {
                    val asset = when (message.sourceId()) {
                        "${ASSET_ROOT}terminal.js" -> 1
                        "${ASSET_ROOT}xterm.js" -> 2
                        "${ASSET_ROOT}addon-fit.js" -> 3
                        "${ASSET_ROOT}index.html" -> 4
                        else -> 0
                    }
                    DebugLog.event(DebugLog.Event.WEB_SCRIPT_FAILED, message.lineNumber(), asset)
                }
                return true // Never log terminal output or JavaScript payloads.
            }
        }
        addJavascriptInterface(Bridge(), "NativeTerminal")
        main.postDelayed(startupTimeout, 15_000)
        loadUrl("${ASSET_ROOT}index.html")
    }

    private fun failPage(message: Int) {
        if (!usable()) return
        failed = true
        activeToken = ""
        main.removeCallbacks(startupTimeout)
        acknowledgements.values.forEach { it.countDown() }
        parseCallbacks.clear()
        pendingScripts.clear()
        onFailure(this, uiText(message))
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        // Keep Compose's outer workspace scroll from stealing terminal gestures.
        if (event.actionMasked == MotionEvent.ACTION_DOWN) parent?.requestDisallowInterceptTouchEvent(true)
        val handled = super.dispatchTouchEvent(event)
        if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL)
            parent?.requestDisallowInterceptTouchEvent(false)
        return handled
    }

    fun connection(token: String, wideTablesAvailable: Boolean = false) {
        activeToken = token
        if (token.isEmpty()) parseCallbacks.clear()
        js("setConnection(${JSONObject.quote(token)},$wideTablesAvailable)")
    }
    fun viewOnly(enabled: Boolean) = js("setViewOnly($enabled)")
    fun resetScreen() = js("resetTerminal()")
    fun fixedGeometry(cols: Int, rows: Int, fitWidth: Boolean = false) =
        js("if(typeof setFixedGeometry==='function') setFixedGeometry($cols,$rows,$fitWidth)")
    fun paste(text: String, token: String) = js("pasteDraft(${JSONObject.quote(text)},${JSONObject.quote(token)})")
    fun sendDraft(text: String, token: String, id: String, enter: Boolean) =
        js("sendDraft(${JSONObject.quote(text)},${JSONObject.quote(token)},${JSONObject.quote(id)},$enter)")
    private var darkAppearance: Boolean? = null
    private var paletteAppearance: AppPalette? = null
    fun appearance(dark: Boolean, force: Boolean = false, palette: AppPalette = AppPalette.EMERALD) {
        if (!force && darkAppearance == dark && paletteAppearance == palette) return
        darkAppearance=dark; paletteAppearance=palette
        setBackgroundColor(appColors(dark,palette).background.toArgb())
        js("if(typeof setTerminalAppearance==='function') setTerminalAppearance($dark,${terminalTheme(dark,palette)})")
    }
    fun font(size: Int) = js("setFont($size)")
    fun copySelection() = js("copySelection()")
    fun snapshot(onResult: (TerminalSnapshot) -> Unit) {
        if (!usable()) return
        val token = activeToken
        evaluateJavascript("terminalSnapshot()") { result ->
            if (!usable() || activeToken != token) return@evaluateJavascript
            runCatching {
                val value = JSONObject(result)
                TerminalSnapshot(value.getString("text"),value.getBoolean("clipped"),value.getInt("viewportOffset"))
            }.onSuccess(onResult).onFailure { onNotice(TerminalStatus(uiText(R.string.web_snapshot_failed), alert = true)) }
        }
    }
    private var loggedViewport = -1
    fun viewport(height: Float) {
        if(height.toInt()!=loggedViewport) { loggedViewport=height.toInt();DebugLog.event(DebugLog.Event.VIEWPORT,loggedViewport) }
        js("if(typeof setVisibleHeight === 'function') setVisibleHeight($height)")
    }
    fun latest() = js("scrollLatest()")
    fun composition(text: String) = js("showComposition(${JSONObject.quote(text)})")
    fun revealInput() = js("revealInputCursor()")
    fun inputFocus(focused: Boolean) = js("setInputFocus($focused)")
    fun remoteTouch(enabled: Boolean) = js("setRemoteTouch($enabled)")
    fun scrollSensitivity(value: Float) = js("setScrollSensitivity(${ScrollSpeed.normalize(value)})")
    private fun js(code: String) {
        if(!usable()) return
        if(pageReady) evaluateJavascript(code,null)
        else if(pendingScripts.size<128) pendingScripts.add(code)
        else failPage(R.string.web_init_incomplete)
    }

    /** Non-blocking render for Orca streams: invokes [onParsed] only after xterm.js parses this chunk. */
    fun renderAsync(bytes: ByteArray, token: String, snapshot: Boolean = false, onParsed: (() -> Unit)? = null) {
        if (!usable() || activeToken != token) return
        val id = sequence.incrementAndGet().toString()
        parseCallbacks[id] = {
            if (usable() && activeToken == token) {
                onRendered(bytes.size)
                onParsed?.invoke()
            }
        }
        val encoded = Base64.getEncoder().encodeToString(bytes)
        val fn = if (snapshot) "receiveSnapshot" else "receive"
        main.post {
            if (usable() && activeToken == token) {
                js("$fn(${JSONObject.quote(encoded)},${JSONObject.quote(id)},${JSONObject.quote(token)})")
            } else {
                parseCallbacks.remove(id)
            }
        }
    }

    /** One SSH chunk is outstanding at a time; xterm acknowledges after parsing it. */
    fun render(bytes: ByteArray, token: String) {
        if (!usable()) throw dev.mtmux.core.MtmuxException(dev.mtmux.core.ErrorCode.TERMINAL_CLOSED)
        if (activeToken != token) return
        val id = sequence.incrementAndGet().toString()
        val latch = CountDownLatch(1)
        acknowledgements[id] = latch
        val encoded = Base64.getEncoder().encodeToString(bytes)
        main.post {
            if (usable() && activeToken == token) js("receive(${JSONObject.quote(encoded)},${JSONObject.quote(id)},${JSONObject.quote(token)})")
            else latch.countDown()
        }
        try {
            if (!latch.await(10, TimeUnit.SECONDS)) {
                main.post {
                    if (usable() && activeToken == token) {
                        DebugLog.event(DebugLog.Event.WEB_RENDER_TIMEOUT)
                        failPage(R.string.err_render_timeout)
                    }
                }
                throw AppError(R.string.err_render_timeout)
            }
            if (!usable()) throw dev.mtmux.core.MtmuxException(dev.mtmux.core.ErrorCode.TERMINAL_CLOSED)
            post { if (usable() && activeToken == token) onRendered(bytes.size) }
        }
        finally { acknowledgements.remove(id) }
    }

    fun dispose() {
        if (disposed) return
        disposed = true
        activeToken = ""
        main.removeCallbacks(startupTimeout)
        acknowledgements.values.forEach { it.countDown() }
        acknowledgements.clear()
        parseCallbacks.clear()
        pendingScripts.clear()
        removeJavascriptInterface("NativeTerminal")
        destroy()
    }

    private companion object {
        const val ASSET_ROOT = "https://appassets.androidplatform.net/assets/terminal/"
    }

    private inner class Bridge {
        @JavascriptInterface fun selectWideTable(token: String, payload: String) {
            if (payload.length > 96_000) return
            post {
                if (disposed || token.isEmpty() || token != activeToken) return@post
                val selection = if (payload.isEmpty()) null else runCatching {
                    val data = JSONObject(payload)
                    val columns = data.getInt("columns")
                    val row = data.getInt("row")
                    val column = data.getInt("column")
                    val firstRow = data.getInt("firstRow")
                    val rows = data.getJSONArray("cells")
                    require(columns in 2..300 && row in 0..999 && column in 0 until columns &&
                        firstRow in 0..row && rows.length() in 1..21 && row - firstRow < rows.length())
                    TerminalRowSelection(columns, row, column, firstRow, List(rows.length()) { index ->
                        val cells = rows.getJSONArray(index)
                        require(cells.length() == columns)
                        List(columns) { cells.getString(it) }
                    })
                }.getOrNull()
                onSelectWideTable(token, selection)
            }
        }

        @JavascriptInterface fun openLink(token: String, uri: String) {
            if(uri.length>8192 || uri.any { it.isISOControl() }) return
            post { if(!disposed && token==activeToken && token.isNotEmpty()) onOpenLink(token,uri) }
        }
        @JavascriptInterface fun focusInput() { post { if (!disposed && activeToken.isNotEmpty()) onFocusInput() } }
        @JavascriptInterface fun binaryInput(token: String, encoded: String) {
            if (encoded.length > 131072) return
            val data = runCatching { Base64.getDecoder().decode(encoded) }.getOrNull() ?: return
            post { onBinaryInput(token, data) }
        }
        @JavascriptInterface fun reading(reading: Boolean) { post { onReading(reading) } }
        @JavascriptInterface fun ready(cols: Int, rows: Int) { post {
            if(usable() && !pageReady) {
                main.removeCallbacks(startupTimeout)
                DebugLog.event(DebugLog.Event.WEB_READY,cols,rows)
                pageReady=true
                pendingScripts.toList().also {pendingScripts.clear()}.forEach {evaluateJavascript(it,null)}
                onReady(cols,rows)
            }
        } }
        @JavascriptInterface fun resize(cols: Int, rows: Int) { post {
            if (usable()) { DebugLog.event(DebugLog.Event.WEB_RESIZE, cols, rows); onResize(cols, rows) }
        } }
        @JavascriptInterface fun input(token: String, data: String) { post { onInput(token, data) } }
        @JavascriptInterface fun draftInput(token: String, id: String, data: String) { post { onDraftInput(token, id, data) } }
        @JavascriptInterface fun pasteFinished(token: String) { post { onPasteFinished(token) } }
        @JavascriptInterface fun notice(code: String) { post { onNotice(webNotice(code)) } }
        @JavascriptInterface fun ack(id: String) {
            acknowledgements[id]?.countDown()
            parseCallbacks.remove(id)?.let { cb -> post { cb() } }
        }
        @JavascriptInterface fun copy(text: String) {
            if (text.isNotEmpty()) post {
                (context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager)
                    .setPrimaryClip(ClipData.newPlainText(context.getString(R.string.clip_terminal_selection), text))
                onNotice(TerminalStatus(uiText(R.string.web_selection_copied)))
            }
        }
    }
}

/** The web page reports fixed codes only; unknown codes never pass page text through. */
internal fun webNotice(code: String): TerminalStatus = TerminalStatus(uiText(when (code) {
    "CONNECTION_CHANGED" -> R.string.status_text_stale
    "PASTE_TOO_LONG" -> R.string.web_paste_too_long
    "PASTE_CONTROL" -> R.string.web_paste_control
    "PASTE_MULTILINE_UNSUPPORTED" -> R.string.web_paste_multiline
    else -> R.string.web_paste_rejected
}), alert = true)
