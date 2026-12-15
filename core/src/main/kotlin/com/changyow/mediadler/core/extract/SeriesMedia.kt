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

internal fun SitePage.directVideo(
    mediaUrl: String,
    mediaId: String,
    pageUrl: String,
    originalUrl: String,
    referer: String,
    originalTitle: String?,
    series: String?,
    episode: Int?,
    fallbackTitle: String,
    thumbnail: String? = null,
): MediaItem {
    val uri = runCatching { URI(mediaUrl) }.getOrNull()
    check(uri != null && uri.scheme in setOf("http", "https") && uri.host != null && uri.rawUserInfo == null &&
        (uri.path.endsWith(".m3u8", true) || uri.path.endsWith(".mp4", true))) {
        "${site.displayName} 這條線路未提供直接 HTTP 影片，請選擇其他播放線路"
    }
    val headers = mapOf("Referer" to referer, "User-Agent" to SpecialSources.USER_AGENT)
    val resource = MediaResource(mediaUrl, headers)
    return MediaItem(
        sourceUrl = mediaUrl,
        playlistIndex = null,
        id = "${site.mediaPrefix}_$mediaId",
        title = originalTitle ?: series ?: fallbackTitle,
        thumbnailUrl = thumbnail,
        durationSeconds = null,
        isImage = false,
        formats = listOf(MediaFormat("best", "mp4", "最佳畫質", null, true, true, false, null, resource)),
        source = SourceContext(originalUrl, pageUrl, site.kind),
        downloadTarget = DownloadTarget.DIRECT,
        httpHeaders = headers,
        originalTitle = originalTitle,
        seriesTitle = series,
        episodeNumber = episode,
    )
}
