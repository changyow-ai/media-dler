package com.changyow.mediadler.data.web

import com.changyow.mediadler.core.extract.PlaybackPage
import com.changyow.mediadler.core.extract.SitePage
import com.changyow.mediadler.core.extract.SitePageException
import com.changyow.mediadler.core.extract.SpecialSources
import com.changyow.mediadler.core.model.SearchFailure
import java.io.IOException
import java.util.concurrent.TimeUnit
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

    data class Page<T>(val url: T, val html: String)

    class VerificationRequired : SitePageException("網站要求驗證")
    class HttpError(siteName: String, status: Int) :
        SitePageException("$siteName 頁面回應 HTTP $status，請稍後重試")

    suspend fun readPage(target: SitePage, referer: String? = null): Page<SitePage> =
        readChecked(target.url, target.site.displayName, SpecialSources.USER_AGENT, target::matchingPage, referer)

    suspend fun readPage(target: PlaybackPage): Page<PlaybackPage> =
        readChecked(target.url, "影片", SpecialSources.USER_AGENT, target::matchingPage, null)

    suspend fun read(
        url: String,
        siteName: String,
        userAgent: String,
        allowed: (String) -> Boolean,
        referer: String? = null,
        accept: String = ACCEPT_HTML,
        headers: Map<String, String> = emptyMap(),
    ): Page<String> = readChecked(url, siteName, userAgent, { it.takeIf(allowed) }, referer, accept, headers)

    private suspend fun <T : Any> readChecked(
        url: String,
        siteName: String,
        userAgent: String,
        validate: (String) -> T?,
        referer: String?,
        accept: String = ACCEPT_HTML,
        headers: Map<String, String> = emptyMap(),
    ): Page<T> = withContext(Dispatchers.IO) {
        var current = url.substringBefore('#')
        val visited = mutableSetOf<String>()
        repeat(maxRequests) {
            val destination = validate(current) ?: throw SitePageException("$siteName 未導向支援的頁面，請重新分享網址")
            if (!visited.add(current)) throw SitePageException("$siteName 頁面發生循環轉址，請重新分享網址")
            val request = Request.Builder().url(current)
                .header("User-Agent", userAgent)
                .header("Accept", accept)
            referer?.let { request.header("Referer", it) }
            headers.forEach { (name, value) -> request.header(name, value) }
            val page = fetch(request.build()) { response ->
                if (response.header("cf-mitigated") == "challenge") throw VerificationRequired()
                if (response.code in 300..399) {
                    val location = response.header("Location")?.takeIf { it.isNotBlank() }
                        ?: throw SitePageException("$siteName 轉址缺少目的地，請稍後重試")
                    current = response.request.url.resolve(location)?.toString()?.substringBefore('#')
                        ?: throw SitePageException("$siteName 轉址目的地無效，請稍後重試")
                    return@fetch null
                }
                val reader = checkNotNull(response.body).byteStream().bufferedReader(Charsets.UTF_8)
                val text = StringBuilder()
                val buffer = CharArray(8192)
                while (true) {
                    val count = reader.read(buffer)
                    if (count < 0) break
                    if (count > maxChars - text.length) throw SitePageException("$siteName 頁面資料過大，無法解析")
                    text.append(buffer, 0, count)
                }
                if (text.contains("/cdn-cgi/challenge-platform/") && text.contains("_cf_chl_opt")) {
                    throw VerificationRequired()
                }
                if (!response.isSuccessful) throw HttpError(siteName, response.code)
                Page(destination, text.toString())
            }
            if (page != null) return@withContext page
        }
        throw SitePageException("$siteName 頁面轉址過多，請重新分享網址")
    }

    private suspend fun <T> fetch(request: Request, read: (Response) -> T): T =
        suspendCancellableCoroutine { continuation ->
            val call = http.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            continuation.resumeWith(runCatching { call.execute().use(read) })
        }

    private companion object {
        const val ACCEPT_HTML = "text/html,application/xhtml+xml"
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
    } catch (error: IOException) {
        Result.failure(error)
    } catch (error: SitePageException) {
        Result.failure(error)
    } catch (error: SearchFailure) {
        Result.failure(error)
    }
}
