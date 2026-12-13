package com.changyow.mediadler.core.extract

import com.changyow.mediadler.core.model.EpisodePage
import com.changyow.mediadler.core.model.SourceKind
import java.net.URI

sealed class SeriesSite(
    val kind: SourceKind,
    val idPrefix: String,
    private val hosts: Set<String>,
    private val catalogPath: Regex,
    private val playbackPath: Regex,
    private val indexIsEpisodeNumber: Boolean = false,
) {
    data class PlaybackPage(val id: String, val line: Int, val index: Int)

    protected fun uri(url: String, allowedHosts: Set<String> = hosts): URI? =
        runCatching { URI(url) }.getOrNull()?.takeIf {
            it.scheme.equals("https", ignoreCase = true) && it.rawUserInfo == null &&
                (it.port == -1 || it.port == 443) && it.host?.lowercase() in allowedHosts
        }

    open fun isSupported(url: String): Boolean = uri(url) != null

    open fun catalogId(url: String): String? =
        uri(url)?.rawPath?.let { catalogPath.matchEntire(it)?.groupValues?.get(1) }

    fun playbackOrNull(url: String): PlaybackPage? {
        val match = playbackPath.matchEntire(uri(url)?.rawPath ?: return null) ?: return null
        val line = match.groupValues[2].toIntOrNull()?.takeIf { it > 0 } ?: return null
        val index = match.groupValues[3].toIntOrNull()?.takeIf { it > 0 } ?: return null
        return PlaybackPage(match.groupValues[1], line, index)
    }

    internal open fun episodePageOrNull(url: String): EpisodePage? =
        playbackOrNull(url)?.let { EpisodePage(url, kind) }

    internal open fun mediaUrl(uri: URI): String? =
        uri.takeIf { it.path.endsWith(".m3u8", true) || it.path.endsWith(".mp4", true) }?.toString()

    internal open fun isThumbnail(property: String?, ignoreCase: Boolean = false): Boolean =
        property.equals("og:image", ignoreCase)

    open fun <T : Any> allowsRedirect(expected: T, target: T?): Boolean = target != null

    internal fun matchesEpisodeNumber(page: PlaybackPage, number: Int?): Boolean =
        !indexIsEpisodeNumber || number == null || page.index == number

    internal open fun matchesEpisode(url: String, id: String, lineId: String, number: Int?): Boolean {
        val page = playbackOrNull(url) ?: return false
        return page.id == id && page.line.toString() == lineId && matchesEpisodeNumber(page, number)
    }
}
