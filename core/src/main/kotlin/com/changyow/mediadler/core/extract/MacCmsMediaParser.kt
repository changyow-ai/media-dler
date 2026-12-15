package com.changyow.mediadler.core.extract

import com.changyow.mediadler.core.model.MediaItem
import java.util.Base64
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull

object MacCmsMediaParser {
    private val assignment = Regex("""\b(?:var\s+)?player_aaaa\s*=\s*""")
    private val metaTag = Regex("""<meta\b[^>]*>""", RegexOption.IGNORE_CASE)

    fun parse(html: String, pageUrl: String, originalUrl: String = pageUrl): MediaItem {
        val page = SpecialSources.playbackOrNull(pageUrl)?.takeIf { it.site.player == PlayerFormat.MAC_CMS }
            ?: error("請分享支援的單集播放頁網址")
        val siteName = page.site.displayName
        val blocks = playerScripts.findAll(html).flatMap { script ->
            val body = script.groupValues[1]
            assignment.findAll(body).map { jsonObjectAt(body, it.range.last + 1) }
        }.toList()
        val block = blocks.singleOrNull() ?: error("$siteName 播放資料缺失或不明確，請重新選擇集數")
        val data = runCatching { Json.parseToJsonElement(block) as? JsonObject }.getOrNull()
            ?: error("$siteName 播放資料格式已變更，請稍後重試")
        check(data.text("id") == page.id && data.number("sid") == page.line && data.number("nid") == page.index) {
            "$siteName 播放資料與這一集不符，請重新選擇集數"
        }

        val rawUrl = data.text("url")?.takeIf { it.isNotBlank() }
            ?: error("$siteName 沒有提供可下載的影片網址")
        val decoded = when (val encoding = data.number("encrypt")) {
            0 -> rawUrl
            1 -> unescape(rawUrl)
            2 -> runCatching { unescape(String(Base64.getDecoder().decode(rawUrl), Charsets.ISO_8859_1)) }
                .getOrElse { error("$siteName 影片網址編碼無法解析，請重試或選擇其他播放線路") }
            else -> error("尚未支援這個 $siteName 網址編碼（$encoding），請選擇其他播放線路")
        }
        val series = (data["vod_data"] as? JsonObject)?.text("vod_name")?.trim()?.takeIf { it.isNotBlank() }
        val originalTitle = pageTitle(html)
        val thumbnail = metaTag.findAll(html).mapNotNull { tag ->
            val attrs = htmlAttributes(tag.value)
            attrs["content"]?.takeIf { attrs["property"].equals("og:image", ignoreCase = true) }
        }.firstOrNull()?.let { resolveHttpUrl(pageUrl, it) }
        return page.directVideo(
            mediaUrl = decoded,
            mediaId = "${page.id}_${page.line}_${page.index}",
            pageUrl = pageUrl,
            originalUrl = originalUrl,
            referer = pageUrl,
            originalTitle = originalTitle,
            series = series,
            episode = originalTitle?.let { episodeLabel.find(it)?.groupValues?.get(1)?.toIntOrNull() },
            fallbackTitle = "${page.site.mediaPrefix}_${page.id}",
            thumbnail = thumbnail,
        )
    }

    private fun JsonObject.text(name: String): String? = (get(name) as? JsonPrimitive)?.contentOrNull
    private fun JsonObject.number(name: String): Int? = (get(name) as? JsonPrimitive)?.intOrNull

    private fun jsonObjectAt(text: String, offset: Int): String? {
        val start = text.indexOfFirstFrom(offset) { !it.isWhitespace() }
        if (start < 0 || text[start] != '{') return null
        var depth = 0
        var quoted = false
        var escaped = false
        for (i in start until text.length) {
            val c = text[i]
            if (quoted) {
                if (escaped) escaped = false else if (c == '\\') escaped = true else if (c == '"') quoted = false
            } else when (c) {
                '"' -> quoted = true
                '{' -> depth++
                '}' -> if (--depth == 0) return text.substring(start, i + 1)
            }
        }
        return null
    }

    private inline fun String.indexOfFirstFrom(offset: Int, predicate: (Char) -> Boolean): Int {
        for (i in offset until length) if (predicate(this[i])) return i
        return -1
    }

    /** MacCMS uses JavaScript unescape, which preserves '+' (unlike form URL decoding). */
    private fun unescape(value: String): String = Regex("""%(?:u([0-9a-fA-F]{4})|([0-9a-fA-F]{2}))""")
        .replace(value) { (it.groupValues[1].ifEmpty { it.groupValues[2] }).toInt(16).toChar().toString() }
}
