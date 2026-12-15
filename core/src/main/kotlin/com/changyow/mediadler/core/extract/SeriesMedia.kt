package com.changyow.mediadler.core.extract

import com.changyow.mediadler.core.model.DownloadTarget
import com.changyow.mediadler.core.model.MediaFormat
import com.changyow.mediadler.core.model.MediaItem
import com.changyow.mediadler.core.model.MediaResource
import com.changyow.mediadler.core.model.SourceContext
import java.net.URI

internal val playerScripts = Regex("""<script\b[^>]*>(.*?)</script\s*>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
internal val episodeLabel = Regex("""第\s*(\d+)\s*[集話]""")
private val titleTag = Regex("""<title\b[^>]*>(.*?)</title\s*>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))

internal fun pageTitle(html: String): String? =
    titleTag.find(html)?.groupValues?.get(1)?.let(::htmlText)?.takeIf { it.isNotBlank() }

internal fun jsonBlockAt(text: String, offset: Int, open: Char, close: Char): String? {
    val start = text.indexOfFirstFrom(offset) { !it.isWhitespace() }
    if (start < 0 || text[start] != open) return null
    var depth = 0
    var quoted = false
    var escaped = false
    for (i in start until text.length) {
        val c = text[i]
        if (quoted) {
            if (escaped) escaped = false else if (c == '\\') escaped = true else if (c == '"') quoted = false
        } else when (c) {
            '"' -> quoted = true
            open -> depth++
            close -> if (--depth == 0) return text.substring(start, i + 1)
        }
    }
    return null
}

private inline fun String.indexOfFirstFrom(offset: Int, predicate: (Char) -> Boolean): Int {
    for (i in offset until length) if (predicate(this[i])) return i
    return -1
}

internal fun directVideoUri(mediaUrl: String): URI? =
    runCatching { URI(mediaUrl) }.getOrNull()?.takeIf {
        it.scheme in setOf("http", "https") && it.host != null && it.rawUserInfo == null &&
            (it.path.endsWith(".m3u8", true) || it.path.endsWith(".mp4", true))
    }

internal fun SitePage.directVideo(
    mediaUrl: String,
    mediaId: String,
    originalUrl: String,
    referer: String,
    originalTitle: String?,
    series: String?,
    episode: Int?,
    fallbackTitle: String,
    thumbnail: String? = null,
    title: String? = originalTitle ?: series,
): MediaItem {
    val uri = directVideoUri(mediaUrl)
        ?: throw SitePageException("${site.displayName} 這條線路未提供直接 HTTP 影片，請選擇其他播放線路")
    val resourceUrl = if (site.catalog == CatalogFormat.EWAVE) {
        checkPage(uri.path.endsWith(".m3u8", true)) { "這條線路未提供直接 HLS 影片，請選擇其他播放線路" }
        uri.toASCIIString()
    } else mediaUrl
    val headers = mapOf("Referer" to referer, "User-Agent" to SpecialSources.USER_AGENT)
    val resource = MediaResource(resourceUrl, headers)
    return MediaItem(
        sourceUrl = resourceUrl,
        playlistIndex = null,
        id = qualifiedMediaId(mediaId),
        title = title ?: fallbackTitle,
        thumbnailUrl = thumbnail,
        durationSeconds = null,
        isImage = false,
        formats = listOf(MediaFormat("best", "mp4", "最佳畫質", null, true, true, false, null, resource)),
        source = SourceContext(originalUrl, url, site.kind),
        downloadTarget = DownloadTarget.DIRECT,
        httpHeaders = headers,
        originalTitle = originalTitle,
        seriesTitle = series,
        episodeNumber = episode,
    )
}
