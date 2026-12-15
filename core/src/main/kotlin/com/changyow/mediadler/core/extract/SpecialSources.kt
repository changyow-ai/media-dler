package com.changyow.mediadler.core.extract

import com.changyow.mediadler.core.download.SeriesAdPolicy
import com.changyow.mediadler.core.model.EpisodePage
import com.changyow.mediadler.core.model.MediaItem
import com.changyow.mediadler.core.model.SourceContext
import com.changyow.mediadler.core.model.SourceKind
import java.net.URI

enum class SiteId { GIMY_TV, GIMY_AI, EIGHT_MAPLE, MOMOVOD, MOVIEFFM, DBKU, NAIFLY }
enum class CatalogFormat { SINGLE_LIST, ROUTE_SID, PLAYLIST_TABS, PLAYLIST_BLOCKS, VIDEO_URLS, EWAVE }
enum class PlayerFormat { DPLAYER, MAC_CMS, MAC_CMS_DATA, VIDEO_URLS }
enum class PageType { CATALOG, PLAYBACK, PLAYER }

class SeriesSite(
    val id: SiteId,
    val displayName: String,
    val kind: SourceKind,
    val hosts: Set<String>,
    val catalogPath: Regex,
    val playbackPath: Regex?,
    val search: SearchRule?,
    val catalog: CatalogFormat,
    val player: PlayerFormat,
    val mediaPrefix: String,
    val playerPath: Regex? = null,
    val directShareLine: Boolean = false,
    val downloadFolder: String = "drama",
    val ads: SeriesAdPolicy,
    val preferredLines: List<String> = emptyList(),
)

class SitePage internal constructor(
    val url: String,
    val site: SeriesSite,
    val type: PageType,
    val id: String,
    val path: String,
    val line: Int? = null,
    val index: Int? = null,
) {
    val playbackLineId: String get() = line?.toString() ?: SpecialSources.DEFAULT_LINE
    val directLineId: String? get() = if (site.directShareLine) line?.toString() else null

    internal fun qualifiedMediaId(id: String) = "${site.mediaPrefix}_$id"

    internal fun matchesEpisode(number: Int?): Boolean =
        site.catalog != CatalogFormat.EWAVE || number == null || number == index

    internal fun acceptsThumbnail(property: String?): Boolean =
        property.equals("og:image", true) || site.catalog == CatalogFormat.EWAVE && property == "og:video:image"

    fun matchesVideo(item: MediaItem): Boolean =
        !item.isImage && item.source.kind == site.kind && matches(item.source.pageUrl)

    fun matchingPage(url: String): SitePage? {
        if (url == this.url) return this
        return SpecialSources.pageOrNull(url)?.takeIf { site == it.site && type == it.type && path == it.path }
    }

    fun matches(url: String): Boolean = matchingPage(url) != null
}

class EpisodeTarget internal constructor(val page: SitePage, val episode: EpisodePage) {
    data class Key(val site: SiteId, val work: String, val line: String, val episode: String?)

    val key: Key get() = Key(page.site.id, episode.embedded?.workId ?: page.path,
        episode.lineId ?: page.playbackLineId, episode.embedded?.episodeId)

    fun matchesVideo(item: MediaItem): Boolean {
        if (!page.matchesVideo(item)) return false
        val id = episode.embedded ?: return true
        return item.id == page.qualifiedMediaId(id.key)
    }
}

object SpecialSources {
    internal const val DEFAULT_LINE = "default"
    const val USER_AGENT = "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0 Mobile Safari/537.36"

    val sites = listOf(
        SeriesSite(
            SiteId.GIMY_TV, "Gimy TV", SourceKind.GIMY,
            hosts = setOf("gimytw.cc", "www.gimytw.cc", "gimytv.io", "www.gimytv.io"),
            catalogPath = Regex("""/voddetail2/(\d+)\.html"""),
            playbackPath = Regex("""/eps/(\d+)-([A-Za-z0-9-]+)\.html"""),
            search = SearchRule.Html("https://gimytw.cc/search", SearchFormat.DETAILS),
            catalog = CatalogFormat.SINGLE_LIST,
            player = PlayerFormat.DPLAYER,
            mediaPrefix = "gimy",
            ads = SeriesAdPolicy.GIMY_TV,
            playerPath = Regex("""/_watch/(\d+)/?"""),
        ),
        SeriesSite(
            SiteId.GIMY_AI, "Gimy AI", SourceKind.GIMY,
            hosts = setOf("gimyai.tw", "www.gimyai.tw"),
            catalogPath = Regex("""/detail/(\d+)\.html"""),
            playbackPath = Regex("""/play/(\d+)-(\d+)-(\d+)\.html"""),
            search = SearchRule.Html("https://gimyai.tw/find/-------------.html", SearchFormat.POSTERS),
            catalog = CatalogFormat.ROUTE_SID,
            player = PlayerFormat.MAC_CMS,
            mediaPrefix = "gimy",
            ads = SeriesAdPolicy.GIMY_AI,
        ),
        SeriesSite(
            SiteId.EIGHT_MAPLE, "8maple", SourceKind.EIGHT_MAPLE,
            hosts = setOf("8maple.st", "www.8maple.st", "play.8maple.st"),
            catalogPath = Regex("""/video/([A-Za-z0-9]+)\.html"""),
            playbackPath = Regex("""/play/([A-Za-z0-9]+)-(\d+)-(\d+)\.html"""),
            search = SearchRule.Html("https://8maple.st/search/-------------.html", SearchFormat.MYUI),
            catalog = CatalogFormat.PLAYLIST_TABS,
            player = PlayerFormat.MAC_CMS,
            mediaPrefix = "8maple",
            directShareLine = true,
            ads = SeriesAdPolicy.EIGHT_MAPLE,
        ),
        SeriesSite(
            SiteId.MOMOVOD, "MoMoVOD", SourceKind.MOMOVOD,
            hosts = setOf("momovod.app"),
            catalogPath = Regex("""/vod/(\d+)\.html"""),
            playbackPath = Regex("""/play/(\d+)-(\d+)-(\d+)\.html"""),
            search = SearchRule.Suggestions("https://momovod.app/index.php/ajax/suggest?mid=1") { "/vod/$it.html" },
            catalog = CatalogFormat.PLAYLIST_TABS,
            player = PlayerFormat.MAC_CMS,
            mediaPrefix = "momovod",
            ads = SeriesAdPolicy.MOMOVOD,
        ),
        SeriesSite(
            SiteId.MOVIEFFM, "MovieFFM", SourceKind.MOVIEFFM,
            hosts = setOf("www.mvffm.net"),
            catalogPath = Regex("""/(drama/\d+|movies/[A-Za-z0-9][A-Za-z0-9-]*)/"""),
            playbackPath = null,
            search = SearchRule.Html("https://www.mvffm.net/xssearch", SearchFormat.RESULT_ITEMS),
            catalog = CatalogFormat.VIDEO_URLS,
            player = PlayerFormat.VIDEO_URLS,
            mediaPrefix = "movieffm",
            ads = SeriesAdPolicy.MOVIEFFM,
        ),
        SeriesSite(
            SiteId.DBKU, "獨播庫", SourceKind.DBKU,
            hosts = setOf("www.dbku.tv"),
            catalogPath = Regex("""/voddetail/(\d+)\.html"""),
            playbackPath = Regex("""/vodplay/(\d+)-(\d+)-(\d+)\.html"""),
            search = SearchRule.Html("https://www.dbku.tv/vodsearch/-------------.html", SearchFormat.MYUI_SIMPLIFIED),
            catalog = CatalogFormat.PLAYLIST_BLOCKS,
            player = PlayerFormat.MAC_CMS_DATA,
            mediaPrefix = "dbku",
            ads = SeriesAdPolicy.NONE,
        ),
        SeriesSite(
            SiteId.NAIFLY, "奈飛工廠", SourceKind.NAIFLY,
            hosts = setOf("naifly.cc", "www.naifly.cc"),
            catalogPath = Regex("""/flytv/([1-9]\d*)\.html"""),
            playbackPath = Regex("""/flykan/([1-9]\d*)-([1-9]\d*)-([1-9]\d*)\.html"""),
            search = null,
            catalog = CatalogFormat.EWAVE,
            player = PlayerFormat.MAC_CMS,
            mediaPrefix = "naifly",
            directShareLine = true,
            ads = SeriesAdPolicy.NAIFLY,
            preferredLines = listOf("FF", "YZ"),
        ),
    )

    val searchableSites = sites.filter { it.search != null }

    private val authority = Regex("""^[^:/?#]+://([^/?#]+)""")
    private val byHost = sites.flatMap { site -> site.hosts.map { it to site } }.toMap()

    private fun URI.site(): SeriesSite? = byHost[host?.lowercase()]
    private fun secureUri(url: String): URI? = runCatching { URI(url) }.getOrNull()?.takeIf {
        it.scheme.equals("https", ignoreCase = true) && it.rawUserInfo == null && (it.port == -1 || it.port == 443)
    }

    fun isRegistered(url: String): Boolean {
        val host = authority.find(url)?.groupValues?.get(1)?.substringAfterLast('@')?.substringBefore(':')
        return host?.lowercase() in byHost
    }

    fun siteOrNull(url: String): SeriesSite? = secureUri(url)?.site()

    fun sourceSite(kind: SourceKind, pageUrl: String): SeriesSite? =
        if (kind == SourceKind.GENERAL) null else pageOrNull(pageUrl)?.site?.takeIf { it.kind == kind }

    fun downloadSite(source: SourceContext): SeriesSite? {
        if (source.kind == SourceKind.GENERAL) return null
        return requireNotNull(sourceSite(source.kind, source.pageUrl)) { "無法辨識影片來源，請重新選擇單集" }
    }

    fun pageOrNull(url: String): SitePage? {
        val uri = secureUri(url) ?: return null
        val site = uri.site() ?: return null
        val path = uri.rawPath
        site.catalogPath.matchEntire(path)?.let {
            return SitePage(url, site, PageType.CATALOG, it.groupValues[1], path)
        }
        site.playerPath?.matchEntire(path)?.let {
            return SitePage(url, site, PageType.PLAYER, it.groupValues[1], path.trimEnd('/'))
        }
        val match = site.playbackPath?.matchEntire(path)?.groupValues ?: return null
        if (match.size == 3) {
            return SitePage(url, site, PageType.PLAYBACK, match[1], path, index = match[2].toIntOrNull())
        }
        val line = match[2].toIntOrNull()?.takeIf { it > 0 } ?: return null
        val index = match[3].toIntOrNull()?.takeIf { it > 0 } ?: return null
        return SitePage(url, site, PageType.PLAYBACK, match[1], path, line, index)
    }

    fun catalogOrNull(url: String): SitePage? = pageOrNull(url)?.takeIf { it.type == PageType.CATALOG }
    fun playbackOrNull(url: String): SitePage? = pageOrNull(url)?.takeIf { it.type == PageType.PLAYBACK }
    fun playerOrNull(url: String): SitePage? = pageOrNull(url)?.takeIf { it.type == PageType.PLAYER }

    fun episodeTarget(episode: EpisodePage): EpisodeTarget? {
        val page = pageOrNull(episode.playbackUrl)?.takeIf { it.site.kind == episode.kind } ?: return null
        val id = episode.embedded
        if (id == null) {
            if (page.type != PageType.PLAYBACK) return null
        } else {
            if (page.type != PageType.CATALOG || page.site.player != PlayerFormat.VIDEO_URLS ||
                page.site.id != id.site || episode.lineId != id.lineId || episode.catalogUrl?.let(page::matches) != true ||
                !page.matches(episode.originalUrl) || !VideoUrlsParser.matches(page, id)) return null
        }
        return EpisodeTarget(page, episode)
    }

    fun episodeTarget(url: String): EpisodeTarget? = playbackOrNull(url)?.let {
        EpisodeTarget(it, EpisodePage(url, it.site.kind, lineId = it.directLineId))
    }

    fun episodePageOrNull(url: String): EpisodePage? = episodeTarget(url)?.episode
}
