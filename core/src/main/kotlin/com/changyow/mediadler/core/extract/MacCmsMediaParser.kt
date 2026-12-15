package com.changyow.mediadler.core.extract

import com.changyow.mediadler.core.model.MediaItem
import java.util.Base64
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull

object MacCmsMediaParser {
    private val escapedUnicode = Regex("""/u(?=[0-9a-fA-F]{4})""")
    private val metaTag = Regex("""<meta\b[^>]*>""", RegexOption.IGNORE_CASE)

    fun parse(html: String, page: SitePage, originalUrl: String = page.url): MediaItem {
        require(page.type == PageType.PLAYBACK)
        val variable = when (page.site.player) {
            PlayerFormat.MAC_CMS -> "player_aaaa"
            PlayerFormat.MAC_CMS_DATA -> "player_data"
            else -> error("不支援的播放器 ${page.site.player}")
        }
        val assignment = Regex("""\b(?:var\s+)?$variable\s*=\s*""")
        val siteName = page.site.displayName
        val blocks = playerScripts.findAll(html).flatMap { script ->
            val body = script.groupValues[1]
            assignment.findAll(body).map { jsonBlockAt(body, it.range.last + 1, '{', '}') }
        }.toList()
        val block = blocks.singleOrNull() ?: throw SitePageException("$siteName 播放資料缺失或不明確，請重新選擇集數")
        val data = try {
            Json.parseToJsonElement(block) as? JsonObject ?: throw SitePageException("$siteName 播放資料格式已變更，請稍後重試")
        } catch (error: SerializationException) {
            throw SitePageException("$siteName 播放資料格式已變更，請稍後重試", error)
        }
        checkPage(data.text("id") == page.id && data.number("sid") == page.line && data.number("nid") == page.index) {
            "$siteName 播放資料與這一集不符，請重新選擇集數"
        }

        val rawUrl = data.text("url")?.takeIf { it.isNotBlank() }
            ?: throw SitePageException("$siteName 沒有提供可下載的影片網址")
        val decoded = when (val encoding = data.number("encrypt")) {
            0 -> rawUrl
            1 -> unescape(rawUrl)
            2 -> try {
                unescape(String(Base64.getDecoder().decode(rawUrl), Charsets.ISO_8859_1))
            } catch (error: IllegalArgumentException) {
                throw SitePageException("$siteName 影片網址編碼無法解析，請重試或選擇其他播放線路", error)
            }
            else -> throw SitePageException("尚未支援這個 $siteName 網址編碼（$encoding），請選擇其他播放線路")
        }
        val series = (data["vod_data"] as? JsonObject)?.text("vod_name")?.trim()?.takeIf { it.isNotBlank() }
            ?.let { if (page.site.player == PlayerFormat.MAC_CMS_DATA) unescape(it.replace(escapedUnicode, "%u")) else it }
        val originalTitle = pageTitle(html)
        val episode = originalTitle?.let { episodeLabel.find(it) }
        val number = episode?.groupValues?.get(1)?.toIntOrNull()
        checkPage(page.matchesEpisode(number)) { "$siteName 標題與這一集不符，請重新分享播放頁" }
        val thumbnail = metaTag.findAll(html).mapNotNull { tag ->
            val attrs = htmlAttributes(tag.value)
            attrs["content"]?.takeIf { page.acceptsThumbnail(attrs["property"]) }
        }.firstOrNull()?.let { resolveHttpUrl(page.url, it) }
        return page.directVideo(
            mediaUrl = decoded,
            mediaId = "${page.id}_${page.line}_${page.index}",
            originalUrl = originalUrl,
            referer = page.url,
            originalTitle = originalTitle,
            series = series,
            episode = number,
            title = if (page.site.catalog == CatalogFormat.EWAVE && series != null) {
                listOfNotNull(series, episode?.value).joinToString(" ")
            } else originalTitle ?: series,
            fallbackTitle = "${page.site.mediaPrefix}_${page.id}",
            thumbnail = thumbnail,
        )
    }

    private fun JsonObject.text(name: String): String? = (get(name) as? JsonPrimitive)?.contentOrNull
    private fun JsonObject.number(name: String): Int? = (get(name) as? JsonPrimitive)?.intOrNull

    /** MacCMS uses JavaScript unescape, which preserves '+' (unlike form URL decoding). */
    private fun unescape(value: String): String = Regex("""%(?:u([0-9a-fA-F]{4})|([0-9a-fA-F]{2}))""")
        .replace(value) { (it.groupValues[1].ifEmpty { it.groupValues[2] }).toInt(16).toChar().toString() }
}
