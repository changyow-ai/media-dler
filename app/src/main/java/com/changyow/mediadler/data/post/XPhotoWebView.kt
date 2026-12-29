package com.changyow.mediadler.data.post

import android.app.Application
import android.view.View.MeasureSpec
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import kotlin.coroutines.resume
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject

internal suspend fun Application.recoverXPhotos(
    id: String,
    media: List<PostMedia>,
    expected: Int,
): List<PostMedia>? = withContext(Dispatchers.Main.immediate) {
    val script = """
        (() => {
            const photos = {};
            let ready = false;
            for (const link of document.querySelectorAll('article a[href*="/status/$id"]')) {
                if (link.origin !== 'https://x.com') continue;
                if (link.pathname.endsWith('/status/$id') && link.querySelector('time')) ready = true;
                const match = link.pathname.match(/^\/\w+\/status\/$id\/photo\/([1-9]\d*)\/?$/);
                if (!match) continue;
                const image = link.querySelector('img');
                photos[match[1]] = (image && (image.currentSrc || image.src)) || photos[match[1]] || null;
            }
            return ready || Object.keys(photos).length ? photos : null;
        })()
    """.trimIndent()
    val view = WebView(this@recoverXPhotos)
    try {
        view.settings.apply {
            javaScriptEnabled = true
            loadsImagesAutomatically = false
            allowContentAccess = false
            allowFileAccess = false
            setSupportMultipleWindows(true)
        }
        val client = XPhotoClient(id)
        view.webViewClient = client
        val display = resources.displayMetrics
        view.measure(
            MeasureSpec.makeMeasureSpec(display.widthPixels, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(display.heightPixels, MeasureSpec.EXACTLY),
        )
        view.layout(0, 0, view.measuredWidth, view.measuredHeight)
        view.loadUrl(xStatusUrl(id))
        withTimeoutOrNull(20_000L) {
            var previous: JsonObject? = null
            while (!client.failed) {
                val snapshot = suspendCancellableCoroutine<String?> { continuation ->
                    view.evaluateJavascript(script) { continuation.resume(it) }
                }
                val links = snapshot?.let(::postJsonObject)
                if (links != null && links == previous) {
                    if (links.isEmpty() && expected == 0) break
                    val restored = restoreXPhotos(media, links)
                    if (restored != null && restored.size >= expected) return@withTimeoutOrNull restored
                }
                previous = links
                delay(if (links?.isEmpty() == true) 1_500L else 350L)
            }
            null
        }
    } finally {
        view.destroy()
    }
}

internal fun restoreXPhotos(media: List<PostMedia>, links: JsonObject): List<PostMedia>? {
    val videos = media.filter { it.kind == PostMediaKind.VIDEO }
    val size = links.size + videos.size
    if (size <= media.size) return null
    var video = 0
    val restored = (1..size).map { index ->
        val key = index.toString()
        if (key in links) xPhoto(links.postString(key)) ?: return null
        else videos.getOrNull(video++) ?: return null
    }
    return mergeXMedia(restored, media).takeIf { it.size == size }
}

private class XPhotoClient(private val id: String) : WebViewClient() {
    private val resourceHosts = setOf("x.com", "api.x.com", "abs.twimg.com")
    var failed = false
        private set

    private fun allowed(request: WebResourceRequest): Boolean {
        val url = request.url
        if (url.scheme != "https") return false
        if (request.isForMainFrame) return url.host == "x.com" && xPostId(url.toString()) == id
        return url.host in resourceHosts
    }

    override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
        if (allowed(request)) return false
        if (request.isForMainFrame) failed = true
        return true
    }

    override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? =
        if (allowed(request)) null else WebResourceResponse("text/plain", "UTF-8", null)

    override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
        if (request.isForMainFrame) failed = true
    }

    override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, response: WebResourceResponse) {
        if (request.isForMainFrame) failed = true
    }

    override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
        failed = true
        return true
    }
}
