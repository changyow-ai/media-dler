package com.changyow.mediadler.ui.picker

import android.graphics.Bitmap
import android.webkit.PermissionRequest
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.changyow.mediadler.core.extract.PlaybackPage
import com.changyow.mediadler.core.extract.SitePageException
import com.changyow.mediadler.core.model.MediaItem
import java.net.URI
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

private enum class VerificationState { READY, READING, INCOMPLETE, FAILED }

@Composable
internal fun PlaybackVerification(page: PlaybackPage, onVerified: (MediaItem) -> Unit, onClose: () -> Unit) {
    key(page.url) {
        val scope = rememberCoroutineScope()
        var browser by remember { mutableStateOf<WebView?>(null) }
        var state by remember { mutableStateOf(VerificationState.READY) }

        fun readPlayer() {
            val view = browser ?: return
            if (state == VerificationState.READING) return
            state = VerificationState.READING
            view.evaluateJavascript(PLAYER_SNAPSHOT) { encoded ->
                scope.launch {
                    val item = withContext(Dispatchers.Default) { page.readSnapshot(encoded) }
                    if (browser !== view || state != VerificationState.READING) return@launch
                    if (item != null && view.url?.let(page::matches) == true) onVerified(item)
                    else state = VerificationState.INCOMPLETE
                }
            }
        }

        PickerDialog(onClose) {
            Column(Modifier.padding(horizontal = 20.dp, vertical = 12.dp)) {
                PickerHeader("${URI(page.url).host} 驗證", onClose = onClose)
                if (state == VerificationState.FAILED) {
                    Text("無法載入驗證頁面", color = MaterialTheme.colorScheme.error)
                    Button(onClick = { state = VerificationState.READY }, modifier = Modifier.fillMaxWidth()) {
                        Text("重新載入")
                    }
                } else {
                    AndroidView(
                        modifier = Modifier.fillMaxWidth().weight(1f),
                        factory = { context ->
                            WebView(context).apply {
                                settings.apply {
                                    javaScriptEnabled = true
                                    domStorageEnabled = true
                                    allowFileAccess = false
                                    allowContentAccess = false
                                    mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                                    javaScriptCanOpenWindowsAutomatically = false
                                    setSupportMultipleWindows(true)
                                }
                                webChromeClient = object : WebChromeClient() {
                                    override fun onPermissionRequest(request: PermissionRequest) = request.deny()
                                }
                                webViewClient = VerificationClient(page) { state = VerificationState.FAILED }
                                browser = this
                                loadUrl(page.url)
                            }
                        },
                        onRelease = { view ->
                            browser = null
                            view.destroy()
                        },
                    )
                    if (state == VerificationState.INCOMPLETE) {
                        Text("尚未讀到影片，請完成驗證後再試。", color = MaterialTheme.colorScheme.error)
                    }
                    Button(onClick = ::readPlayer, modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                        enabled = state != VerificationState.READING) {
                        Text(if (state == VerificationState.READING) "讀取中…" else "繼續")
                    }
                }
            }
        }
    }
}

private class VerificationClient(private val page: PlaybackPage, private val failed: () -> Unit) : WebViewClient() {
    private fun allowed(request: WebResourceRequest): Boolean = with(request.url) {
        scheme == "https" && host != null && userInfo == null && (port == -1 || port == 443) &&
            (!request.isForMainFrame || page.matches(toString()))
    }

    override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) = !allowed(request)

    override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? =
        if (allowed(request)) null else WebResourceResponse("text/plain", "UTF-8", null)

    override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
        if (!page.matches(url)) {
            view.stopLoading()
            failed()
        }
    }

    override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
        if (request.isForMainFrame) failed()
    }

    override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
        failed()
        return true
    }
}

private const val PLAYER_SNAPSHOT = """
    (() => {
        const fields = document.querySelectorAll('head > title,meta[property="og:title"],meta[property="og:image"],meta[property="og:video:duration"],script:not([src])');
        const html = Array.from(fields)
            .filter(node => node.tagName !== 'SCRIPT' || node.textContent.includes('m3u8'))
            .map(node => node.outerHTML).join('\n');
        return html.length <= 2 * 1024 * 1024 ? [location.origin + location.pathname, html] : null;
    })()
"""

private fun PlaybackPage.readSnapshot(encoded: String?): MediaItem? {
    if (encoded == null) return null
    val snapshot = try {
        Json.decodeFromString<List<String>>(encoded)
    } catch (_: SerializationException) {
        return null
    }
    if (snapshot.size != 2 || !matches(snapshot[0])) return null
    return try {
        parse(snapshot[1])
    } catch (_: SitePageException) {
        null
    }
}
