package com.changyow.mediadler.core.extract

import com.changyow.mediadler.core.model.CatalogEpisode
import com.changyow.mediadler.core.model.EpisodePage
import com.changyow.mediadler.core.model.PlaybackLine
import com.changyow.mediadler.core.model.SeriesCatalog
import org.jsoup.Jsoup
import org.jsoup.nodes.Document

object SeriesCatalogParser {
    private val flags = setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
    private val anchors = Regex("""<a\b([^>]*)>(.*?)</a\s*>""", flags)
    private val playlistBlocks = Regex("""<div\b([^>]*)>\s*<ul\b([^>]*)>(.*?)</ul\s*>\s*</div\s*>""", flags)
    private val nonEpisodeLabels = setOf("立即播放", "立即觀看", "播放", "下載", "廣告", "广告", "推薦影片", "推荐影片", "更多好片")

    private data class Line(val id: String, val name: String, val body: String)

    fun parse(html: String, page: SitePage, originalUrl: String = page.url): SeriesCatalog {
        require(page.type == PageType.CATALOG)
        val pageUrl = page.url
        val clean = html.replace(Regex("""<!--.*?-->""", flags), "")
            .replace(Regex("""<(script|style)\b[^>]*>.*?</\1\s*>""", flags), "")
        val ewave = if (page.site.catalog == CatalogFormat.EWAVE) Jsoup.parse(clean) else null
        val series = if (ewave != null) {
            ewave.select("h3 a[href]").firstOrNull { link ->
                resolveHttpUrl(pageUrl, link.attr("href"))?.let(page::matches) == true
            }?.text()?.takeIf { it.isNotBlank() }
        } else Regex("""<h1\b[^>]*>(.*?)</h1\s*>""", flags).find(clean)?.groupValues?.get(1)
            ?.let(::htmlText)?.takeIf { it.isNotBlank() }
        val title = series ?: "未命名影片 ${page.id}"
        val kind = page.site.kind
        var thumbnail = thumbnail(clean, page)
        val season = series?.let { Regex("""第\s*(\d+)\s*季""").find(it)?.groupValues?.get(1)?.toIntOrNull() }

        val rawLines = when (page.site.catalog) {
            CatalogFormat.PLAYLIST_TABS, CatalogFormat.PLAYLIST_BLOCKS -> {
                val document = Jsoup.parse(clean)
                if (thumbnail == null) {
                    thumbnail = document.selectFirst(".myui-content__thumb a.picture img[data-original]")
                        ?.attr("data-original")?.takeIf { it.isNotBlank() }?.let { resolveHttpUrl(pageUrl, it) }
                }
                playlists(document, page.site)
            }
            CatalogFormat.EWAVE -> ewavePlaylists(requireNotNull(ewave), page.site.displayName)
            CatalogFormat.ROUTE_SID -> routes(clean, page.site.displayName)
            CatalogFormat.SINGLE_LIST -> singleList(clean, page.site.displayName)
            CatalogFormat.VIDEO_URLS -> {
                val template = EpisodePage(pageUrl, kind, originalUrl, pageUrl, seriesTitle = series,
                    seasonNumber = season, thumbnailUrl = thumbnail)
                val lines = VideoUrlsParser.lines(html, page, template, title)
                return SeriesCatalog(originalUrl, pageUrl, kind, title, thumbnail, lines)
            }
        }
        val lines = rawLines.mapIndexed { lineOrder, (lineId, lineName, body) ->
            checkPage(!Regex("""<ul\b""", RegexOption.IGNORE_CASE).containsMatchIn(body)) { "播放清單結構已變更，請稍後重試" }
            val result = linkedMapOf<String, CatalogEpisode>()
            val numbers = mutableSetOf<Int>()
            anchors.findAll(body).forEachIndexed { order, link ->
                val href = htmlAttributes(link.groupValues[1])["href"] ?: return@forEachIndexed
                val url = resolveHttpUrl(pageUrl, href) ?: return@forEachIndexed
                val target = SpecialSources.playbackOrNull(url) ?: return@forEachIndexed
                if (target.site != page.site || target.id != page.id) return@forEachIndexed
                if (target.line != null && target.line.toString() != lineId) return@forEachIndexed
                val label = htmlText(link.groupValues[2]).takeIf { it.isNotBlank() } ?: return@forEachIndexed
                if (label in nonEpisodeLabels) return@forEachIndexed
                val episode = if (ewave != null) label.removeSuffix("完结") else label
                val number = episodeLabel.matchEntire(episode)?.groupValues?.get(1)?.toIntOrNull()
                    ?: label.takeIf { page.site.catalog == CatalogFormat.ROUTE_SID && it.matches(Regex("\\d+")) }?.toIntOrNull()
                if (!target.matchesEpisode(number)) return@forEachIndexed
                val key = target.path
                val previous = result[key]
                if (previous != null) {
                    checkPage(previous.label == label || number != null && previous.page.episodeNumber == number) { "播放清單有重複且不一致的集數，請重新整理首頁" }
                    return@forEachIndexed
                }
                checkPage(number == null || numbers.add(number)) { "同一線路有不明確的重複集數，請選擇其他線路" }
                result[key] = CatalogEpisode(label, EpisodePage(
                    playbackUrl = url, kind = kind, originalUrl = url, catalogUrl = pageUrl,
                    lineId = lineId, lineName = lineName, title = "$title $label", seriesTitle = series,
                    seasonNumber = season, episodeNumber = number, thumbnailUrl = thumbnail,
                ), order)
            }
            PlaybackLine(lineId, lineName, lineOrder, result.values.toList())
        }

        checkPage(lines.any { it.episodes.isNotEmpty() }) { "這個影片首頁目前沒有可選集數，請稍後重試" }
        return SeriesCatalog(originalUrl, pageUrl, kind, title, thumbnail, lines)
    }

    private fun ewavePlaylists(document: Document, site: String): List<Line> {
        val blocks = document.select("ul.ewave-playlist-content[id]").groupBy { it.id() }
        val target = Regex("""#ewave-playlist-([1-9]\d*)""")
        val seen = mutableSetOf<String>()
        return document.select("li.ewave-tab[data-target]").mapNotNull { tab ->
            val id = target.matchEntire(tab.attr("data-target"))?.groupValues?.get(1) ?: return@mapNotNull null
            checkPage(id.toIntOrNull() != null && seen.add(id)) { "$site 播放線路資料不明確" }
            val name = tab.text().ifBlank { "線路 $id" }
            val block = blocks["ewave-playlist-$id"]?.singleOrNull()
                ?: throw SitePageException("$site 的 $name 清單缺失或重複")
            Line(id, name, block.html())
        }
    }

    private fun playlists(document: Document, source: SeriesSite): List<Line> {
        val site = source.displayName
        val byId = document.select("div[id~=^playlist\\d+$]").groupBy { it.id().removePrefix("playlist") }
        val lines = linkedMapOf<String, String>()
        if (source.catalog == CatalogFormat.PLAYLIST_BLOCKS) {
            byId.keys.associateWithTo(lines) { "線路 $it" }
        } else {
            document.select("a[data-toggle=tab]").forEach { link ->
                val id = Regex("""#playlist(\d+)""").matchEntire(link.attr("href"))?.groupValues?.get(1) ?: return@forEach
                val name = link.text().ifBlank { "線路 $id" }
                checkPage(lines[id] == null || lines[id] == name) { "$site 線路名稱重複且不一致" }
                lines[id] = name
            }
        }
        checkPage(lines.isNotEmpty() && byId.values.all { it.size == 1 }) { "$site 播放線路資料缺失或不明確" }
        return lines.entries.map { (id, name) ->
            checkPage(id.toIntOrNull()?.let { it > 0 } == true) { "$site 線路編號無法辨識" }
            val block = byId[id]?.singleOrNull() ?: throw SitePageException("$site 的 $name 清單缺失，請重新整理首頁")
            val list = block.children().dropWhile { it.normalName() == "p" }.singleOrNull()
            if (list == null || !list.`is`("ul.myui-content__list")) throw SitePageException("$site 播放清單結構已變更")
            Line(id, name, list.html())
        }
    }

    private fun routes(clean: String, site: String): List<Line> {
        val routes = Regex("""<(div|h3)\b[^>]*class=["']route-title["'][^>]*>(.*?)</\1\s*>\s*<div\b([^>]*)>(.*?)</div\s*>""", flags)
            .findAll(clean).toList()
        val seen = mutableSetOf<String>()
        checkPage(routes.isNotEmpty()) { "$site 首頁播放清單缺失，請稍後重試" }
        return routes.map { route ->
            val attributes = htmlAttributes(route.groupValues[3])
            val id = attributes["data-route-sid"]?.takeIf { it.toIntOrNull()?.let { n -> n > 0 } == true }
                ?: throw SitePageException("$site 線路編號無法辨識")
            checkPage("episodes-route" in attributes["class"].orEmpty().split(Regex("\\s+")) && seen.add(id)) {
                "$site 播放線路資料缺失或不明確"
            }
            val name = htmlText(route.groupValues[2].replace(Regex("""<span\b[^>]*class=["']hd["'][^>]*>.*?</span\s*>""", flags), ""))
                .ifBlank { "線路 $id" }
            Line(id, name, route.groupValues[4])
        }
    }

    private fun singleList(clean: String, site: String): List<Line> {
        val blocks = playlistBlocks.findAll(clean).filter {
            "playlist" in htmlAttributes(it.groupValues[1])["class"].orEmpty().split(Regex("\\s+")) &&
                htmlAttributes(it.groupValues[2])["id"]?.matches(Regex("con_playlist_\\d+")) == true
        }.toList()
        checkPage(blocks.size == 1) { "$site 首頁播放清單缺失或線路結構已變更，請分享單集播放頁" }
        val header = Regex("""<div\b[^>]*class=["'][^"']*details-play-title[^"']*["'][^>]*>(.*?)</div\s*>""", flags)
            .find(clean)?.groupValues?.get(1)
        val name = header?.let { anchors.find(it)?.groupValues?.get(2)?.let(::htmlText) }?.takeIf { it.isNotBlank() } ?: "在線播放"
        return listOf(Line(SpecialSources.DEFAULT_LINE, name, blocks.single().groupValues[3]))
    }

    private fun thumbnail(html: String, page: SitePage): String? {
        val og = Regex("""<meta\b[^>]*>""", flags).findAll(html).map { htmlAttributes(it.value) }
            .firstOrNull { page.acceptsThumbnail(it["property"]) }?.get("content")
        val poster = Regex("""<(?:span|div)\b[^>]*>""", flags).findAll(html).map { htmlAttributes(it.value) }
            .firstOrNull { "video-pic" in it["class"].orEmpty().split(Regex("\\s+")) }?.get("style")
            ?.let { Regex("""url\(\s*['"]?([^)'"\s]+)['"]?\s*\)""").find(it)?.groupValues?.get(1) }
        return (og ?: poster)?.let { resolveHttpUrl(page.url, it) }
    }
}
