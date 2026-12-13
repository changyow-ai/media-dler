package com.changyow.mediadler.core.extract

import com.changyow.mediadler.core.model.EpisodePage
import com.changyow.mediadler.core.model.SourceKind

object GimyUrl : SeriesSite(
    kind = SourceKind.GIMY,
    idPrefix = "gimy",
    hosts = setOf("gimyai.tw", "www.gimyai.tw"),
    catalogPath = Regex("""^/detail/(\d+)\.html$"""),
    playbackPath = Regex("""^/play/(\d+)-(\d+)-(\d+)\.html$"""),
) {
    private val legacyHosts = setOf("gimytv.io", "www.gimytv.io", "gimytw.cc", "www.gimytw.cc")
    private val playback = Regex("""^/eps/(\d+)-([A-Za-z0-9-]+)\.html$""")
    private val player = Regex("""^/_watch/\d+/?$""")
    private val catalog = Regex("""^/voddetail2/(\d+)\.html$""")

    override fun isSupported(url: String): Boolean = super.isSupported(url) || uri(url, legacyHosts) != null
    fun isGimyAi(url: String): Boolean = super.isSupported(url)
    override fun catalogId(url: String): String? = super.catalogId(url)
        ?: uri(url, legacyHosts)?.rawPath?.let { catalog.matchEntire(it)?.groupValues?.get(1) }
    fun playbackId(url: String): String? = playbackOrNull(url)?.id
        ?: uri(url, legacyHosts)?.rawPath?.let { playback.matchEntire(it)?.groupValues?.get(1) }
    fun isPlayer(url: String): Boolean = uri(url, legacyHosts)?.rawPath?.let(player::matches) == true

    override fun episodePageOrNull(url: String): EpisodePage? = playbackId(url)?.let { EpisodePage(url, kind) }

    override fun matchesEpisode(url: String, id: String, lineId: String, number: Int?): Boolean =
        if (lineId == "default") playbackId(url) == id else super.matchesEpisode(url, id, lineId, number)
}
