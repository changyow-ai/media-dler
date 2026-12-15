package com.changyow.mediadler.data.web

import com.changyow.mediadler.core.extract.SitePage
import com.changyow.mediadler.core.extract.SpecialSources
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

class SitePageClient(
    private val maxChars: Int = 2 * 1024 * 1024,
    private val maxRequests: Int = 5,
) {
    init {
        require(maxChars > 0)
        require(maxRequests > 0)
    }

    data class Page(val url: String, val html: String)

    class VerificationRequired : IllegalStateException("網站要求驗證")
    class HttpError(siteName: String, status: Int) :
        IllegalStateException("$siteName 頁面回應 HTTP $status，請稍後重試")

    suspend fun readPage(target: SitePage, referer: String? = null): Page =
        read(target.url, target.site.displayName, SpecialSources.USER_AGENT, target::matches, referer)

    suspend fun read(
        url: String,
        siteName: String,
        userAgent: String,
        allowed: (String) -> Boolean,
        referer: String? = null,
        accept: String = "text/html,application/xhtml+xml",
        headers: Map<String, String> = emptyMap(),
    ): Page = withContext(Dispatchers.IO) {
        var current = url.substringBefore('#')
        val visited = mutableSetOf<String>()
        repeat(maxRequests) {
            check(allowed(current)) { "$siteName 未導向支援的頁面，請重新分享網址" }
            check(visited.add(current)) { "$siteName 頁面發生循環轉址，請重新分享網址" }
            val request = Request.Builder().url(current)
                .header("User-Agent", userAgent)
                .header("Accept", accept)
            referer?.let { request.header("Referer", it) }
            headers.forEach { (name, value) -> request.header(name, value) }
            val page = fetch(request.build()) { response ->
                if (response.header("cf-mitigated") == "challenge") throw VerificationRequired()
                if (response.code in 300..399) {
                    val location = response.header("Location")?.takeIf { it.isNotBlank() }
                        ?: error("$siteName 轉址缺少目的地，請稍後重試")
                    current = response.request.url.resolve(location)?.toString()?.substringBefore('#')
                        ?: error("$siteName 轉址目的地無效，請稍後重試")
                    return@fetch null
                }
                val reader = checkNotNull(response.body).byteStream().bufferedReader(Charsets.UTF_8)
                val text = StringBuilder()
                val buffer = CharArray(8192)
                while (true) {
                    val count = reader.read(buffer)
                    if (count < 0) break
                    check(count <= maxChars - text.length) { "$siteName 頁面資料過大，無法解析" }
                    text.append(buffer, 0, count)
                }
                if (text.contains("/cdn-cgi/challenge-platform/") && text.contains("_cf_chl_opt")) {
                    throw VerificationRequired()
                }
                if (!response.isSuccessful) throw HttpError(siteName, response.code)
                Page(current, text.toString())
            }
            if (page != null) return@withContext page
        }
        error("$siteName 頁面轉址過多，請重新分享網址")
    }

    private suspend fun <T> fetch(request: Request, read: (Response) -> T): T =
        suspendCancellableCoroutine { continuation ->
            val call = http.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            continuation.resumeWith(runCatching { call.execute().use(read) })
        }

    private companion object {
        val http = OkHttpClient.Builder()
            .followRedirects(false)
            .retryOnConnectionFailure(false)
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .build()
    }
}

internal suspend fun <T> siteRequest(block: suspend () -> T): Result<T> = withContext(Dispatchers.IO) {
    try {
        Result.success(block())
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        Result.failure(error)
    }
}
