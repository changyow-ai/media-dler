package com.changyow.mediadler.core.extract

import com.changyow.mediadler.core.model.EpisodePage
import com.changyow.mediadler.core.model.SourceKind
import java.net.URI

enum class SiteId { GIMY_TV, GIMY_AI, EIGHT_MAPLE }
enum class CatalogFormat { SINGLE_LIST, ROUTE_SID, PLAYLIST_TABS }
enum class PlayerFormat { DPLAYER, MAC_CMS }
enum class PageType { CATALOG, PLAYBACK, PLAYER }

class SeriesSite(
    val id: SiteId,
    val displayName: String,
    val kind: SourceKind,
    val hosts: Set<String>,
    val catalogPath: Regex,
    val playbackPath: Regex,
    val catalog: CatalogFormat,
    val player: PlayerFormat,
    val mediaPrefix: String,
    val playerPath: Regex? = null,
    val directShareLine: Boolean = false,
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
    val directLineId: String? get() = if (site.directShareLine) line?.toString() else null

    fun matches(url: String): Boolean {
        val other = SpecialSources.pageOrNull(url) ?: return false
        return site == other.site && type == other.type && path == other.path
    }
}

object SpecialSources {
    const val USER_AGENT = "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0 Mobile Safari/537.36"

    val sites = listOf(
        SeriesSite(
            SiteId.GIMY_TV, "Gimy TV", SourceKind.GIMY,
            hosts = setOf("gimytw.cc", "www.gimytw.cc", "gimytv.io", "www.gimytv.io"),
            catalogPath = Regex("""/voddetail2/(\d+)\.html"""),
            playbackPath = Regex("""/eps/(\d+)-([A-Za-z0-9-]+)\.html"""),
            catalog = CatalogFormat.SINGLE_LIST,
            player = PlayerFormat.DPLAYER,
            mediaPrefix = "gimy",
            playerPath = Regex("""/_watch/(\d+)/?"""),
        ),
        SeriesSite(
            SiteId.GIMY_AI, "Gimy AI", SourceKind.GIMY,
            hosts = setOf("gimyai.tw", "www.gimyai.tw"),
            catalogPath = Regex("""/detail/(\d+)\.html"""),
            playbackPath = Regex("""/play/(\d+)-(\d+)-(\d+)\.html"""),
            catalog = CatalogFormat.ROUTE_SID,
            player = PlayerFormat.MAC_CMS,
            mediaPrefix = "gimy",
        ),
        SeriesSite(
            SiteId.EIGHT_MAPLE, "8maple", SourceKind.EIGHT_MAPLE,
            hosts = setOf("8maple.st", "www.8maple.st", "play.8maple.st"),
            catalogPath = Regex("""/video/([A-Za-z0-9]+)\.html"""),
            playbackPath = Regex("""/play/([A-Za-z0-9]+)-(\d+)-(\d+)\.html"""),
            catalog = CatalogFormat.PLAYLIST_TABS,
            player = PlayerFormat.MAC_CMS,
            mediaPrefix = "8maple",
            directShareLine = true,
        ),
    )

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
        val match = site.playbackPath.matchEntire(path)?.groupValues ?: return null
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

    fun episodePageOrNull(url: String): EpisodePage? = playbackOrNull(url)?.let { EpisodePage(url, it.site.kind) }
}
