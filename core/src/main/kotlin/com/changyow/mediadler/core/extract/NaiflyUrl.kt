package com.changyow.mediadler.core.extract

import com.changyow.mediadler.core.model.EpisodePage
import com.changyow.mediadler.core.model.SourceKind
import java.net.URI

object NaiflyUrl : SeriesSite(
    kind = SourceKind.NAIFLY,
    idPrefix = "naifly",
    hosts = setOf("naifly.cc", "www.naifly.cc"),
    catalogPath = Regex("""/flytv/([1-9]\d*)\.html"""),
    playbackPath = Regex("""/flykan/([1-9]\d*)-([1-9]\d*)-([1-9]\d*)\.html"""),
    indexIsEpisodeNumber = true,
) {
    override fun episodePageOrNull(url: String): EpisodePage? =
        playbackOrNull(url)?.let { EpisodePage(url, kind, lineId = it.line.toString()) }

    override fun <T : Any> allowsRedirect(expected: T, target: T?): Boolean = expected == target

    override fun isThumbnail(property: String?, ignoreCase: Boolean): Boolean =
        super.isThumbnail(property, ignoreCase) || property == "og:video:image"

    override fun mediaUrl(uri: URI): String? = uri.takeIf { it.path.endsWith(".m3u8", true) }?.toASCIIString()
}
