package com.changyow.mediadler.core.extract

import com.changyow.mediadler.core.model.MediaItem
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonPrimitive

object DPlayerMediaParser {
    private val variable = Regex("""\b(?:var|let|const)\s+url\s*=\s*("(?:\\.|[^"\\])*"|'(?:\\.|[^'\\])*')\s*;""")

    fun playerFrame(html: String, page: SitePage): SitePage {
        require(page.type == PageType.PLAYBACK && page.site.player == PlayerFormat.DPLAYER)
        val frame = Regex("""<iframe\b[^>]*>""", RegexOption.IGNORE_CASE).findAll(html)
            .map { htmlAttributes(it.value) }.singleOrNull { it["name"] == "p-frame" }
        return frame?.get("src")?.let { resolveHttpUrl(page.url, it) }
            ?.let(SpecialSources::playerOrNull)?.takeIf { it.site == page.site }
            ?: throw SitePageException("${page.site.displayName} 播放器資料缺失或已變更，請重新選擇集數")
    }

    fun parse(html: String, playerHtml: String, page: SitePage, player: SitePage, originalUrl: String = page.url): MediaItem {
        require(player.type == PageType.PLAYER && player.site == page.site)
        val urls = playerScripts.findAll(playerHtml).map { it.groupValues[1] }.filter {
            Regex("""new\s+DPlayer\s*\(""").containsMatchIn(it) &&
                Regex("""video\s*:\s*\{\s*url\s*:\s*url\s*[,}]""").containsMatchIn(it)
        }.flatMap { variable.findAll(it).map { match -> decodeLiteral(match.groupValues[1]) } }.toList()
        checkPage(urls.size == 1) { "${page.site.displayName} 沒有提供明確的影片網址，請重試或選擇其他播放線路" }
        val heading = Regex("""<h1\b[^>]*>(.*?)</h1\s*>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
            .find(html)?.groupValues?.get(1)
        val detail = heading?.let {
            Regex("""<a\b([^>]*)>(.*?)</a\s*>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
                .findAll(it).firstOrNull { link ->
                    val href = htmlAttributes(link.groupValues[1])["href"] ?: return@firstOrNull false
                    val target = resolveHttpUrl(page.url, href)?.let(SpecialSources::catalogOrNull) ?: return@firstOrNull false
                    checkPage(target.site == page.site && target.id == page.id) { "播放資料與這部作品不符，請重新選擇集數" }
                    true
                }
        }
        val series = detail?.groupValues?.get(2)?.let(::htmlText)?.removeSuffix("線上看")?.trim()?.takeIf { it.isNotBlank() }
        return page.directVideo(
            mediaUrl = urls.single(),
            mediaId = page.path.substringAfterLast('/').removeSuffix(".html"),
            originalUrl = originalUrl,
            referer = player.url,
            originalTitle = pageTitle(html),
            series = series,
            episode = heading?.let(::htmlText)?.let { episodeLabel.find(it)?.groupValues?.get(1)?.toIntOrNull() },
            fallbackTitle = "Gimy_${page.id}",
        )
    }

    private fun decodeLiteral(literal: String): String {
        if (literal.startsWith('"')) return try {
            Json.parseToJsonElement(literal).jsonPrimitive.content
        } catch (error: SerializationException) {
            throw SitePageException("影片網址編碼無法解析", error)
        }
        val value = literal.substring(1, literal.length - 1)
        val decoded = StringBuilder()
        var index = 0
        while (index < value.length) {
            val c = value[index++]
            if (c != '\\') { decoded.append(c); continue }
            checkPage(index < value.length) { "影片網址格式已變更" }
            when (val escaped = value[index++]) {
                '\\', '/', '\'', '"' -> decoded.append(escaped)
                'u', 'x' -> {
                    val count = if (escaped == 'u') 4 else 2
                    val code = value.substring(index, (index + count).coerceAtMost(value.length)).takeIf { it.length == count }?.toIntOrNull(16)
                        ?: throw SitePageException("影片網址編碼無法解析")
                    decoded.append(code.toChar()); index += count
                }
                else -> throw SitePageException("影片網址編碼尚未支援，請選擇其他播放線路")
            }
        }
        return decoded.toString()
    }
}
