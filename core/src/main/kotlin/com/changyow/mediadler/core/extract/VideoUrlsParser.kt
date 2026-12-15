package com.changyow.mediadler.core.extract

import com.changyow.mediadler.core.model.CatalogEpisode
import com.changyow.mediadler.core.model.EmbeddedEpisodeId
import com.changyow.mediadler.core.model.EpisodePage
import com.changyow.mediadler.core.model.MediaItem
import com.changyow.mediadler.core.model.PlaybackLine
import java.net.URLDecoder
import java.util.Base64
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import org.jsoup.Jsoup

object VideoUrlsParser {
    private const val RESELECT = "影片來源缺失或不明確，請重新選擇集數"
    private val videos = Regex("""\bvideourls\s*:\s*""")
    private val tables = Regex("""\btables\s*:\s*""")
    private val postId = Regex("""\bpostid\s*:\s*(\d+)\s*,""")
    private val watch = Regex("""\bwatch\s*:\s*\{\s*key\s*:\s*(\d+)\s*,[^}]*\blink\s*:\s*"([^"]+)"\s*\}""")
    private val alias = Regex("""片源\s*\d+\s+(.+)""")
    private val SitePage.isFilm get() = id.startsWith("movies/")

    internal fun matches(page: SitePage, id: EmbeddedEpisodeId): Boolean {
        if (id.workId.toLongOrNull()?.let { it > 0 } != true || id.lineId.isBlank() || id.episodeId.isBlank()) return false
        return if (page.isFilm) id.episodeId == "0" else page.id.substringAfter('/') == id.workId
    }

    internal fun lines(html: String, page: SitePage, template: EpisodePage, title: String): List<PlaybackLine> {
        val sources = sources(html, page)
        val unique = sources.entries.groupBy { it.key.episodeId to it.value }.values
            .mapTo(mutableSetOf()) { group -> group.minBy { it.key.lineId }.key }
        val byLine = sources.keys.filter { it in unique }.groupBy { it.lineId }
        return byLine.entries.mapIndexed { order, (line, ids) ->
            val episodes = ids.mapIndexed { index, id ->
                val label = if (page.isFilm) "正片" else id.episodeId
                val number = (episodeLabel.matchEntire(label)?.groupValues?.get(1) ?: label).toIntOrNull()?.takeIf { it > 0 }
                CatalogEpisode(label, template.copy(
                    lineId = line, lineName = line, title = "$title $label", episodeNumber = number, embedded = id,
                ), index)
            }
            PlaybackLine(line, line, order, episodes)
        }
    }

    fun resolve(html: String, page: SitePage, target: EpisodeTarget): MediaItem {
        val episode = target.episode
        val id = requireNotNull(episode.embedded)
        require(page.site == target.page.site && page.path == target.page.path)
        val media = sources(html, page)[id] ?: throw SitePageException(RESELECT)
        return page.directVideo(
            mediaUrl = media, mediaId = id.key, originalUrl = episode.originalUrl,
            referer = page.url, originalTitle = episode.title, series = episode.seriesTitle,
            episode = episode.episodeNumber, fallbackTitle = id.workId, thumbnail = episode.thumbnailUrl,
        )
    }

    private fun sources(html: String, page: SitePage): Map<EmbeddedEpisodeId, String> {
        val script = playerScripts.findAll(html).map { it.groupValues[1] }
            .singleOrNull { videos.containsMatchIn(it) } ?: throw SitePageException(RESELECT)
        val work = postId.findAll(script).singleOrNull()?.groupValues?.get(1) ?: throw SitePageException(RESELECT)
        val data = watch.findAll(script).singleOrNull()?.groupValues ?: throw SitePageException(RESELECT)
        checkPage(work.toLongOrNull()?.let { it > 0 } == true && data[1] == work && page.matches(data[2])) { RESELECT }
        val rows = array(script, videos)
        val sources = linkedMapOf<EmbeddedEpisodeId, String>()
        val lines = mutableSetOf<String>()
        val film = page.isFilm
        fun add(line: String, label: String, row: JsonElement) {
            val encoded = row.field("url") ?: return
            val url = try {
                val decoded = Base64.getDecoder().decode(encoded).toString(Charsets.UTF_8)
                if (film) URLDecoder.decode(decoded.replace("+", "%2B"), "UTF-8") else decoded
            } catch (_: IllegalArgumentException) {
                return
            }
            if (directVideoUri(url) == null) return
            val id = EmbeddedEpisodeId(page.site.id, work, line, label)
            val previous = sources.put(id, url)
            checkPage(previous == null || previous == url) { RESELECT }
        }
        if (film) {
            val buttons = Jsoup.parse(html).select("li[data-idx]").groupBy { it.attr("data-idx") }
            for (row in rows) {
                val source = row.field("source") ?: continue
                val button = buttons[source]?.singleOrNull() ?: throw SitePageException(RESELECT)
                val line = button.select("span.tuijian").singleOrNull()?.text() ?: throw SitePageException(RESELECT)
                checkPage(line.isNotBlank() && lines.add(line)) { RESELECT }
                val ep = row.field("ep") ?: continue
                if (ep == "0" && row.field("type") in setOf("hls", "mp4")) add(line, ep, row)
            }
        } else {
            checkPage(page.id.substringAfter('/') == work) { RESELECT }
            val labels = array(script, tables)
            checkPage(labels.size == rows.size) { RESELECT }
            for ((index, row) in rows.withIndex()) {
                val label = labels[index].field("ht")?.let(::htmlText) ?: throw SitePageException(RESELECT)
                val line = alias.matchEntire(label)?.groupValues?.get(1) ?: throw SitePageException(RESELECT)
                checkPage(line.isNotBlank() && lines.add(line)) { RESELECT }
                val episodes = when (row) {
                    is JsonArray -> row
                    is JsonObject -> {
                        checkPage(row.keys.all { it.toIntOrNull()?.let { n -> n >= 0 } == true }) { RESELECT }
                        row.values
                    }
                    else -> throw SitePageException(RESELECT)
                }
                for (episode in episodes) {
                    val name = episode.field("name") ?: continue
                    add(line, name, episode)
                }
            }
        }
        checkPage(sources.isNotEmpty()) { RESELECT }
        return sources
    }

    private fun JsonElement.field(key: String): String? =
        ((this as? JsonObject)?.get(key) as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }

    private fun array(script: String, field: Regex): JsonArray {
        val start = field.findAll(script).singleOrNull()?.range?.last ?: throw SitePageException(RESELECT)
        val block = jsonBlockAt(script, start + 1, '[', ']') ?: throw SitePageException(RESELECT)
        return try {
            Json.parseToJsonElement(block) as? JsonArray ?: throw SitePageException(RESELECT)
        } catch (error: SerializationException) {
            throw SitePageException(RESELECT, error)
        }
    }
}
