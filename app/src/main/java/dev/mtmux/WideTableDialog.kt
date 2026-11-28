package dev.mtmux

import android.annotation.SuppressLint
import android.view.MotionEvent
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.webkit.WebViewAssetLoader
import dev.mtmux.core.WideTable
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream

@SuppressLint("SetJavaScriptEnabled")
@Composable
fun WideTableDialog(table: WideTable, fontSize: Int, dark: Boolean, palette: AppPalette, onClose: () -> Unit) {
    val title = stringResource(R.string.wide_table_title)
    val invalid = stringResource(R.string.wide_table_unavailable)
    val close = stringResource(R.string.common_close)
    val theme = terminalTheme(dark, palette)
    val maxHeight = (LocalConfiguration.current.screenHeightDp * 0.58f).coerceAtLeast(100f)
    val height = (table.lines.size * fontSize * 1.65f + 12).coerceIn(100f, maxHeight)
    AppDialog(
        onDismiss = onClose,
        title = title,
        headerEnd = { AppIconButton(UiSymbol.CLOSE, close, onClose, Modifier.testTag("close-wide-table"), tone = IconTone.PLAIN) }
    ) {
        AndroidView(
            factory = { context ->
                val loader = WebViewAssetLoader.Builder()
                    .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(context)).build()
                val script = "renderWideTable(${JSONArray(table.lines)},${table.columns},$fontSize,$theme," +
                    "${JSONObject.quote(invalid)},${JSONObject.quote(title)})"
                val page = "https://appassets.androidplatform.net/assets/terminal/wide-table.html"
                object : WebView(context) {
                    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
                        if (event.actionMasked == MotionEvent.ACTION_DOWN) parent?.requestDisallowInterceptTouchEvent(true)
                        val handled = super.dispatchTouchEvent(event)
                        if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) {
                            parent?.requestDisallowInterceptTouchEvent(false)
                        }
                        return handled
                    }
                }.apply {
                    tag = "wide-table-webview"
                    setBackgroundColor(appColors(dark, palette).background.toArgb())
                    settings.javaScriptEnabled = true
                    settings.allowFileAccess = false
                    settings.allowContentAccess = false
                    webViewClient = object : WebViewClient() {
                        override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                            onClose()
                            return true
                        }

                        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) = true
                        override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse =
                            loader.shouldInterceptRequest(request.url)
                                ?: WebResourceResponse("text/plain", "UTF-8", 403, "Blocked", emptyMap(), ByteArrayInputStream(byteArrayOf()))

                        override fun onPageFinished(view: WebView, url: String) {
                            if (url == page) view.evaluateJavascript(script, null)
                        }
                    }
                    loadUrl(page)
                }
            },
            onRelease = { it.destroy() },
            modifier = Modifier.fillMaxWidth().height(height.dp).clip(RoundedCornerShape(12.dp)).testTag("wide-table-content")
        )
    }
}
