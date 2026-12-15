package com.changyow.mediadler.core.extract

import com.changyow.mediadler.core.model.SearchCursor
import com.changyow.mediadler.core.model.SearchFailure
import com.changyow.mediadler.core.model.SearchItem
import com.changyow.mediadler.core.model.SearchPage
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.jsoup.nodes.TextNode
import org.jsoup.parser.Parser

enum class SearchFormat(val queryKey: String, val cards: String) {
    DETAILS("q", "#content .details-info-min"),
    POSTERS("wd", "main article.poster"),
    MYUI("wd", "#searchList > li"),
    MYUI_SIMPLIFIED("wd", "#searchList > li"),
    RESULT_ITEMS("q", ".search-page .result-item"),
}

sealed class SearchRule(val endpoint: String, val queryKey: String) {
    class Html(endpoint: String, val format: SearchFormat) : SearchRule(endpoint, format.queryKey)
    class Suggestions(endpoint: String, val catalogPath: (Int) -> String) : SearchRule(endpoint, "wd")
}

private const val SUGGESTION_LIMIT = 50
private val suggestionJson = Json { ignoreUnknownKeys = true }

@Serializable
private data class SuggestionPage(val code: Int, val total: Int, val list: List<Suggestion>)

@Serializable
private data class Suggestion(val id: Int, val name: String, val pic: String? = null)

class SeriesSearchRequest(
    private val site: SeriesSite,
    keyword: String,
    private val cursor: SearchCursor? = null,
) {
    private val term = keyword.trim().also { require(it.isNotEmpty()) }
    private val rule = requireNotNull(site.search)
    private val endpoint = rule.endpoint.toHttpUrl()
    private val page = cursor?.page ?: 1
    private val first = endpoint.newBuilder().addQueryParameter(rule.queryKey, term).apply {
        if (rule is SearchRule.Suggestions) addQueryParameter("limit", SUGGESTION_LIMIT.toString())
    }.build()
    val url = cursor?.url ?: first.toString()

    fun matches(candidate: String): Boolean = matchesPage(candidate, page)

    private fun matchesPage(candidate: String, number: Int): Boolean {
        if (SpecialSources.siteOrNull(candidate) != site) return false
        val target = candidate.toHttpUrlOrNull() ?: return false
        if (rule is SearchRule.Suggestions || rule is SearchRule.Html && rule.format == SearchFormat.MYUI_SIMPLIFIED) {
            return number == 1 && target == first
        }
        if (target.encodedPath == endpoint.encodedPath) {
            if (target.queryParameterValues(rule.queryKey) != listOf(term)) return false
            if (number == 1 && target.querySize == 1) return true
            if (rule is SearchRule.Html && rule.format == SearchFormat.RESULT_ITEMS) {
                return target.querySize == 3 && target.queryParameter("f") == "_all" &&
                    target.queryParameter("p") == number.toString()
            }
            return target.querySize == 2 && target.queryParameter("page") == number.toString()
        }
        if (endpoint.pathSegments.last() != "-------------.html" || target.query != null) return false
        return target.pathSegments == endpoint.pathSegments.dropLast(1) + "$term----------$number---.html"
    }

    fun parse(body: String, finalUrl: String): SearchPage = when (rule) {
        is SearchRule.Suggestions -> suggestions(body, finalUrl, rule)
        is SearchRule.Html -> htmlPage(body, finalUrl, rule.format)
    }

    private fun suggestions(body: String, finalUrl: String, rule: SearchRule.Suggestions): SearchPage {
        val response = try {
            suggestionJson.decodeFromString<SuggestionPage>(body)
        } catch (error: SerializationException) {
            throw SearchFailure(SearchFailure.Reason.STRUCTURE, error)
        }
        if (response.code != 1 || response.total < response.list.size ||
            response.list.isEmpty() && response.total != 0) invalidPage()
        val items = response.list.take(SUGGESTION_LIMIT).distinctBy { it.id }.map { card ->
            if (card.id <= 0 || card.name.isBlank()) invalidPage()
            val target = resolveHttpUrl(finalUrl, rule.catalogPath(card.id))?.let(SpecialSources::catalogOrNull)
            if (target == null || target.site != site || target.id != card.id.toString()) invalidPage()
            val thumbnail = card.pic?.takeIf { it.isNotBlank() }?.let { resolveHttpUrl(finalUrl, it) }
            SearchItem(site.id, target.id, card.name.trim(), target.url, thumbnail)
        }
        return SearchPage(items.sortedByDescending { it.title == term }, total = response.total)
    }

    private fun htmlPage(html: String, finalUrl: String, format: SearchFormat): SearchPage {
        val document = Jsoup.parse(html, Parser.htmlParser().setTrackPosition(format == SearchFormat.MYUI_SIMPLIFIED))
        val cards = document.select(format.cards)
        val read = (cursor?.read ?: 0) + cards.size
        val next: String?
        var total: Int? = null
        val items = when (format) {
            SearchFormat.DETAILS -> {
                total = document.selectFirst("#total")?.text()?.toIntOrNull()?.takeIf { it >= 0 } ?: invalidPage()
                if (cards.isEmpty()) return emptyPage(total == 0 && document.getElementById("content") != null, total)
                if (total == 0) invalidPage()
                next = if (read < total) {
                    finalUrl.toHttpUrl().newBuilder().setQueryParameter("page", (page + 1).toString()).build().toString()
                } else null
                cards.mapNotNull { card ->
                    val link = card.selectFirst("a.video-pic[href]") ?: return@mapNotNull null
                    val fields = card.select(".details-info .info > li")
                    val title = fields.first()?.selectFirst("a")?.text() ?: return@mapNotNull null
                    fun field(label: String) = fields.firstOrNull { it.firstElementChild()?.text() == label }
                        ?.text()?.removePrefix(label)?.trim()
                    item(finalUrl, link, title, link.attr("data-original"), field("年代："), field("類型："), field("狀態："))
                }
            }
            SearchFormat.MYUI, SearchFormat.MYUI_SIMPLIFIED -> {
                val simplified = format == SearchFormat.MYUI_SIMPLIFIED
                if (cards.isEmpty()) {
                    return emptyPage(if (simplified) {
                        val list = document.select("#searchList").singleOrNull()
                        list != null && list.`is`("ul.myui-vodlist__media") && !list.endSourceRange().isImplicit &&
                            list.childrenSize() == 0 && list.text().isEmpty() &&
                            document.select("h3.title").any { it.wholeText() == "与 “$term” 相关的搜索结果" }
                    } else {
                        document.getElementById("searchList") != null && document.select("h4").any { it.text().startsWith("沒有找到您想要的結果") }
                    })
                }
                next = if (simplified) null else nextLink(document, finalUrl)
                cards.mapNotNull { card ->
                    val link = card.selectFirst("a.myui-vodlist__thumb[href]") ?: return@mapNotNull null
                    val labels = card.select(".detail p span")
                    fun field(label: String) = (labels.firstOrNull { it.text() == label }?.nextSibling() as? TextNode)
                        ?.text()?.trim()
                    item(finalUrl, link, link.attr("title").trim(), link.attr("data-original"),
                        field("年份："), field(if (simplified) "分类：" else "分類："), link.selectFirst(".pic-text")?.text())
                }
            }
            SearchFormat.RESULT_ITEMS -> {
                if (cards.isEmpty()) return emptyPage(document.select(".search-page .no-result h2")
                    .any { it.text().startsWith("找不到相應內容") })
                next = document.selectFirst(".pagination")
                    ?.takeIf { it.selectFirst(".current")?.text()?.toIntOrNull() == page }
                    ?.select("a.inactive[href]")?.singleOrNull { it.text().toIntOrNull() == page + 1 }
                    ?.let { resolveHttpUrl(finalUrl, it.attr("href")) }
                cards.mapNotNull { card ->
                    val link = card.selectFirst(".details .title a[href]") ?: return@mapNotNull null
                    val year = card.select(".meta .dbl").firstOrNull { it.text().matches(Regex("\\d{4}")) }?.text()
                    item(finalUrl, link, link.text(), card.selectFirst(".thumbnail img")?.attr("src"),
                        year, card.selectFirst(".thumbnail span")?.text(), null)
                }
            }
            SearchFormat.POSTERS -> {
                if (!Regex("搜[尋索]").containsMatchIn(document.select("title, main h1").text())) invalidPage()
                if (cards.isEmpty()) return emptyPage(document.select("main .page-empty, main .empty-state").any {
                    it.text().contains("沒有找到") || it.text().contains("找不到")
                })
                next = document.selectFirst(".pager a[rel=next]")?.attr("href")?.let { resolveHttpUrl(finalUrl, it) }
                cards.mapNotNull { card ->
                    val link = card.selectFirst(".poster__title a[href]") ?: return@mapNotNull null
                    val meta = card.selectFirst(".poster__meta")?.text()?.split(" · ")
                    val year = meta?.getOrNull(1)?.takeIf { it.matches(Regex("\\d{4}")) }
                    item(finalUrl, link, link.text(), card.selectFirst(".poster__thumb img")?.attr("src"),
                        year, if (year == null) null else meta.first(), card.selectFirst(".poster__status")?.text())
                }
            }
        }.distinctBy { it.id }
        if (items.isEmpty()) invalidPage()
        val nextCursor = next?.takeIf { matchesPage(it, page + 1) }?.let { SearchCursor(it, page + 1, read) }
        return SearchPage(items, nextCursor, total)
    }

    private fun emptyPage(confirmed: Boolean, total: Int? = null): SearchPage {
        if (!confirmed) invalidPage()
        return SearchPage(emptyList(), total = total)
    }

    private fun nextLink(document: Document, base: String): String? {
        val pager = document.selectFirst(".myui-page") ?: return null
        val position = pager.selectFirst("select option")?.text()
        if (position != null) {
            val current = position.substringBefore('/').toIntOrNull()
            val last = position.substringAfter('/').toIntOrNull() ?: return null
            if (current != page || page >= last) return null
        }
        val link = pager.select("a[href]").singleOrNull { it.text() == "下一頁" } ?: return null
        return resolveHttpUrl(base, link.attr("href"))
    }

    private fun item(
        base: String, link: Element, title: String, thumbnail: String?,
        year: String?, genre: String?, progress: String?,
    ): SearchItem? {
        if (title.isBlank()) return null
        val target = resolveHttpUrl(base, link.attr("href"))?.let(SpecialSources::catalogOrNull) ?: return null
        if (target.site != site) return null
        return SearchItem(
            site.id, target.id, title, target.url,
            thumbnail?.takeIf { it.isNotBlank() }?.let { resolveHttpUrl(base, it) },
            year?.ifBlank { null }, genre?.ifBlank { null }, progress?.ifBlank { null },
        )
    }

    private fun invalidPage(): Nothing = throw SearchFailure(SearchFailure.Reason.STRUCTURE)
}
