package com.changyow.mediadler.core.extract

import com.changyow.mediadler.core.model.SearchCursor
import com.changyow.mediadler.core.model.SearchFailure
import com.changyow.mediadler.core.model.SearchItem
import com.changyow.mediadler.core.model.SearchPage
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.jsoup.nodes.TextNode

enum class SearchFormat(val queryKey: String, val cards: String) {
    DETAILS("q", "#content .details-info-min"),
    POSTERS("wd", "main article.poster"),
    MYUI("wd", "#searchList > li"),
}

class SearchRule(val endpoint: String, val format: SearchFormat)

class SeriesSearchRequest(
    private val site: SeriesSite,
    keyword: String,
    private val cursor: SearchCursor? = null,
) {
    private val term = keyword.trim().also { require(it.isNotEmpty()) }
    private val endpoint = site.search.endpoint.toHttpUrl()
    private val format = site.search.format
    private val page = cursor?.page ?: 1
    val url = cursor?.url ?: endpoint.newBuilder().addQueryParameter(format.queryKey, term).build().toString()

    fun matches(candidate: String): Boolean = matchesPage(candidate, page)

    private fun matchesPage(candidate: String, number: Int): Boolean {
        if (SpecialSources.siteOrNull(candidate) != site) return false
        val target = candidate.toHttpUrlOrNull() ?: return false
        if (target.encodedPath == endpoint.encodedPath) {
            if (target.queryParameterValues(format.queryKey) != listOf(term)) return false
            if (number == 1 && target.querySize == 1) return true
            return target.querySize == 2 && target.queryParameter("page") == number.toString()
        }
        if (endpoint.pathSegments.last() != "-------------.html" || target.query != null) return false
        return target.pathSegments == endpoint.pathSegments.dropLast(1) + "$term----------$number---.html"
    }

    fun parse(html: String, finalUrl: String): SearchPage {
        val document = Jsoup.parse(html)
        val cards = document.select(format.cards)
        val total = if (format == SearchFormat.DETAILS) {
            document.selectFirst("#total")?.text()?.toIntOrNull()?.takeIf { it >= 0 } ?: invalidPage()
        } else null
        if (format == SearchFormat.POSTERS && !Regex("搜[尋索]").containsMatchIn(document.select("title, main h1").text())) {
            invalidPage()
        }
        if (cards.isEmpty()) {
            val empty = when (format) {
                SearchFormat.DETAILS -> total == 0 && document.getElementById("content") != null
                SearchFormat.MYUI -> document.getElementById("searchList") != null &&
                    document.select("h4").any { it.text().startsWith("沒有找到您想要的結果") }
                SearchFormat.POSTERS -> document.select("main .page-empty, main .empty-state").any {
                    it.text().contains("沒有找到") || it.text().contains("找不到")
                }
            }
            if (!empty) invalidPage()
            return SearchPage(emptyList(), total = total)
        }
        val items = cards.mapNotNull { item(it, finalUrl) }.distinctBy { it.id }
        if (items.isEmpty() || total == 0) invalidPage()
        val read = (cursor?.read ?: 0) + cards.size
        val next = when (format) {
            SearchFormat.DETAILS -> if (read < checkNotNull(total)) {
                finalUrl.toHttpUrl().newBuilder().setQueryParameter("page", (page + 1).toString()).build().toString()
            } else null
            SearchFormat.MYUI -> nextLink(document, finalUrl)
            SearchFormat.POSTERS -> document.selectFirst(".pager a[rel=next]")?.attr("href")
                ?.let { resolveHttpUrl(finalUrl, it) }
        }
        val nextCursor = next?.takeIf { matchesPage(it, page + 1) }?.let { SearchCursor(it, page + 1, read) }
        return SearchPage(items, nextCursor, total)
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

    private fun item(card: Element, base: String): SearchItem? {
        val link: Element
        val title: String
        val thumbnail: String?
        val year: String?
        val genre: String?
        val progress: String?
        when (format) {
            SearchFormat.DETAILS -> {
                link = card.selectFirst("a.video-pic[href]") ?: return null
                val fields = card.select(".details-info .info > li")
                title = fields.first()?.selectFirst("a")?.text() ?: return null
                thumbnail = link.attr("data-original")
                fun field(label: String) = fields.firstOrNull { it.firstElementChild()?.text() == label }
                    ?.text()?.removePrefix(label)?.trim()
                year = field("年代：")
                genre = field("類型：")
                progress = field("狀態：")
            }
            SearchFormat.MYUI -> {
                link = card.selectFirst("a.myui-vodlist__thumb[href]") ?: return null
                title = link.attr("title").trim()
                thumbnail = link.attr("data-original")
                val labels = card.select(".detail p span")
                fun field(label: String) = (labels.firstOrNull { it.text() == label }?.nextSibling() as? TextNode)
                    ?.text()?.trim()
                year = field("年份：")
                genre = field("分類：")
                progress = link.selectFirst(".pic-text")?.text()
            }
            SearchFormat.POSTERS -> {
                link = card.selectFirst(".poster__title a[href]") ?: return null
                title = link.text()
                thumbnail = card.selectFirst(".poster__thumb img")?.attr("src")
                val meta = card.selectFirst(".poster__meta")?.text()?.split(" · ")
                year = meta?.getOrNull(1)?.takeIf { it.matches(Regex("\\d{4}")) }
                genre = if (year == null) null else meta.first()
                progress = card.selectFirst(".poster__status")?.text()
            }
        }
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
