package com.changyow.mediadler.core.extract

import com.changyow.mediadler.core.model.DownloadTarget
import com.changyow.mediadler.core.model.MediaFormat
import com.changyow.mediadler.core.model.MediaItem
import com.changyow.mediadler.core.model.MediaResource
import com.changyow.mediadler.core.model.SourceContext
import java.net.URI
import org.jsoup.Jsoup

class PlaybackPage private constructor(
    val url: String,
    private val site: Site,
    val slug: String,
) {
    private enum class Site(val host: String, val path: Regex, val assignment: Regex) {
        MISSAV(
            "missav.ai",
            Regex("""/(?:dm\d+/)?(?:[a-z]{2}(?:-[a-z]{2})?/)?((?=[a-zA-Z0-9_-]*\d)[a-zA-Z0-9_-]+)/?"""),
            Regex("""\bsource\s*=\s*['"]([^'"]+)['"]"""),
        ),
        JABLE(
            "jable.tv",
            Regex("""/(?:[a-z]{2}/)?videos/([a-zA-Z0-9_-]+)/?"""),
            Regex("""\bhlsUrl\s*=\s*['"]([^'"]+)['"]"""),
        ),
    }

    companion object {
        fun from(url: String): PlaybackPage? {
            val uri = runCatching { URI(url) }.getOrNull() ?: return null
            if (!uri.scheme.equals("https", true) || uri.rawUserInfo != null || (uri.port != -1 && uri.port != 443)) return null
            val host = uri.host?.lowercase()?.removePrefix("www.") ?: return null
            val site = Site.entries.firstOrNull { it.host == host } ?: return null
            val slug = site.path.matchEntire(uri.rawPath)?.groupValues?.get(1) ?: return null
            return PlaybackPage("https://$host" + uri.rawPath, site, slug)
        }
    }

    fun matchingPage(url: String): PlaybackPage? =
        if (url == this.url) this else from(url)?.takeIf { site == it.site && slug == it.slug }

    fun matches(url: String): Boolean = matchingPage(url) != null

    fun parse(html: String): MediaItem {
        val document = Jsoup.parse(html, url)
        val stream = document.select("script").asSequence().map { it.data() }
            .filter { "m3u8" in it }
            .mapNotNull { if (site == Site.MISSAV) unpackPlayerScript(it) else it }
            .mapNotNull { site.assignment.find(it)?.groupValues?.get(1) }
            .mapNotNull { directVideoUri(it) }
            .firstOrNull { it.scheme == "https" && it.path.endsWith(".m3u8", true) }
            ?.toASCIIString() ?: throw SitePageException("這個播放頁未提供可下載的影片")
        val title = document.selectFirst("meta[property=og:title]")?.attr("content")?.trim()
            .takeUnless { it.isNullOrEmpty() } ?: document.title().ifBlank { slug }
        val thumbnail = document.selectFirst("meta[property=og:image]")?.absUrl("content")
            ?.takeIf { it.startsWith("https://") }
        val headers = mapOf("Referer" to url, "User-Agent" to SpecialSources.USER_AGENT)
        return MediaItem(
            sourceUrl = stream,
            playlistIndex = null,
            id = "${site.host}_$slug",
            title = title,
            thumbnailUrl = thumbnail,
            durationSeconds = document.selectFirst("meta[property=og:video:duration]")?.attr("content")?.toLongOrNull(),
            isImage = false,
            formats = listOf(MediaFormat("best", "mp4", "最佳畫質", null, true, true, false, null, MediaResource(stream, headers))),
            source = SourceContext(url, url),
            downloadTarget = DownloadTarget.DIRECT,
            httpHeaders = headers,
        )
    }
}
