package com.changyow.mediadler.core

import com.changyow.mediadler.core.extract.SeriesSearchRequest
import com.changyow.mediadler.core.extract.SiteId
import com.changyow.mediadler.core.extract.SpecialSources
import com.changyow.mediadler.core.model.SearchCursor
import com.changyow.mediadler.core.model.SearchFailure
import com.changyow.mediadler.core.model.SearchItem
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SeriesSearchTest {
    private val tv = SpecialSources.sites.single { it.id == SiteId.GIMY_TV }
    private val maple = SpecialSources.sites.single { it.id == SiteId.EIGHT_MAPLE }
    private val momo = SpecialSources.sites.single { it.id == SiteId.MOMOVOD }

    @Test fun redirectsStayOnTheSameSearchAndPage() {
        val request = SeriesSearchRequest(tv, "  風  风 &+?  ")
        val query = "q=%E9%A2%A8%20%20%E9%A3%8E%20%26%2B%3F"
        assertEquals("https://gimytw.cc/search?$query", request.url)
        assertTrue(request.matches("https://gimytv.io/search?$query"))
        listOf(
            "https://gimyai.tw/search?$query",
            "http://gimytw.cc/search?$query",
            "https://gimytw.cc:8080/search?$query",
            "https://user@gimytw.cc/search?$query",
            "https://gimytw.cc/voddetail2/2.html?$query",
            "https://gimytw.cc/search?q=other",
            "https://gimytw.cc/search?$query&q=other",
            "https://gimytw.cc/search?$query&page=2",
        ).forEach { assertFalse(request.matches(it), it) }
    }

    @Test fun filtersNonCatalogLinksAndUsesFinalAliasForRelativeLinksAndPagination() {
        val request = SeriesSearchRequest(tv, "Doctor")
        val final = "https://gimytv.io/search?q=Doctor"
        fun card(href: String) = """
            <div class="details-info-min">
              <a class="video-pic" href="$href" title="alternate" data-original="/a.jpg"></a>
              <div class="details-info"><ul class="info">
                <li><a href="$href">A &amp; B</a></li>
                <li><span>類型：</span><a>劇</a></li><li><span>年代：</span>2026</li>
                <li><span>狀態：</span>HD</li>
              </ul></div>
            </div>
        """
        val html = """
            <span id="total">7</span>
            <div id="content">
                ${card("/voddetail2/1.html")}
                ${card("/voddetail2/1.html#copy")}
                ${card("/eps/1-2.html")}
                ${card("https://gimyai.tw/detail/1.html")}
                ${card("/voddetail2/2.html")}
            </div>
            ${card("/voddetail2/3.html")}
        """
        val result = request.parse(html, final)
        assertEquals(listOf("1", "2"), result.items.map { it.id })
        assertEquals(
            SearchItem(tv.id, "1", "A & B", "https://gimytv.io/voddetail2/1.html", "https://gimytv.io/a.jpg", "2026", "劇", "HD"),
            result.items.first(),
        )
        val next = SearchCursor("$final&page=2", 2, 5)
        assertEquals(next, result.next)
        assertEquals(7, result.total)
        val second = SeriesSearchRequest(tv, "Doctor", next)
        assertFalse(second.matches(final))
        assertNull(second.parse(html, next.url).next)
    }

    @Test fun nextMustAdvanceExactlyOnePageWithinTheSameKeywordAndTotal() {
        val request = SeriesSearchRequest(maple, "愛")
        val nextPath = "/search/%E6%84%9B----------2---.html"
        fun page(next: String, position: String) = request.parse("""
            <ul id="searchList"><li><a class="myui-vodlist__thumb" title="A" href="/video/aB.html"></a></li></ul>
            <ul class="myui-page"><li><select><option>$position</option></select></li>
            <li><a href="$next">下一頁</a></li></ul>
        """, request.url)
        assertEquals(SearchCursor("https://8maple.st$nextPath", 2, 1), page(nextPath, "1/2").next)
        assertNull(page(nextPath, "1/1").next)
        listOf(
            "https://gimyai.tw$nextPath", "/video/aB.html", request.url,
            "/search/X----------2---.html", nextPath.replace("2---", "3---"),
        ).forEach { assertNull(page(it, "1/2").next, it) }
    }

    @Test fun suggestionsRejectOtherQueriesAndUnverifiedPaging() {
        val request = SeriesSearchRequest(momo, "  A & B  ")
        assertEquals("https://momovod.app/index.php/ajax/suggest?mid=1&wd=A%20%26%20B&limit=50", request.url)
        assertTrue(request.matches(request.url))
        assertFalse(request.matches(request.url.replace("mid=1", "mid=2")))
        assertFalse(request.matches(request.url.replace("limit=50", "limit=20")))
        assertFalse(request.matches(request.url + "&page=2"))
        assertFalse(request.matches(request.url + "&wd=other"))
    }

    @Test fun suggestionsPreserveExactNameTiesAndTheFirstCardPerIdWithoutOfferingPageTwo() {
        val request = SeriesSearchRequest(momo, "海賊王")
        val page = request.parse("""
            {"code":1,"total":950,"pagecount":19,"list":[
                {"id":529613,"name":"海賊王劇場版"},
                {"id":329817,"name":"海賊王","pic":"/first.jpg"},
                {"id":525285,"name":"海賊王特別篇"},
                {"id":68055,"name":"海賊王","pic":"//img.example/second.jpg"},
                {"id":329817,"name":"重複"}
            ]}
        """, request.url)
        assertEquals(listOf("329817", "68055", "529613", "525285"), page.items.map { it.id })
        assertEquals("https://momovod.app/first.jpg", page.items.first().thumbnailUrl)
        assertEquals("https://img.example/second.jpg", page.items[1].thumbnailUrl)
        assertEquals("https://momovod.app/vod/68055.html", page.items[1].catalogUrl)
        assertEquals(950, page.total)
        assertNull(page.next)
    }

    @Test fun suggestionsRequireSuccessfulExplicitZeroAndAnEmptyListForNoResults() {
        val request = SeriesSearchRequest(momo, "test")
        val empty = """{"code":1,"total":0,"list":[]}"""
        assertEquals(emptyList(), request.parse(empty, request.url).items)
        listOf(
            """{"code":0,"total":0,"list":[]}""",
            """{"code":1,"total":1,"list":[]}""",
            """{"code":1,"total":0,"list":[{"id":1,"name":"A"}]}""",
            """{"code":1,"total":1,"list":[{"id":0,"name":"A"}]}""",
            """{"code":1,"list":[]}""", """{"code":1,"total":0}""", "<html></html>",
        ).forEach {
            assertEquals(SearchFailure.Reason.STRUCTURE, assertFailsWith<SearchFailure> { request.parse(it, request.url) }.reason)
        }
    }

    @Test fun categoryPostersCannotBeReportedAsSearchResults() {
        val ai = SpecialSources.sites.single { it.id == SiteId.GIMY_AI }
        val request = SeriesSearchRequest(ai, "Doctor")
        assertEquals("https://gimyai.tw/find/-------------.html?wd=Doctor", request.url)
        assertFalse(request.matches("https://gimyai.tw/explore/2-----------.html"))
        val category = """
            <title>電視劇線上看</title>
            <main><article class="poster">
              <h3 class="poster__title"><a href="/detail/1.html">劇名</a></h3>
            </article></main>
        """
        assertFailsWith<SearchFailure> { request.parse(category, request.url) }
    }

    @Test fun missingOrInvalidCardsAreNotEvidenceOfNoMatches() {
        val request = SeriesSearchRequest(maple, "test")
        val empty = "<ul id='searchList'></ul>"
        val message = "<h4>沒有找到您想要的結果哦！</h4>"
        assertEquals(emptyList(), request.parse(empty + message, request.url).items)
        listOf(empty, message, "<ul id='searchList'><li>broken</li></ul>$message").forEach {
            assertEquals(SearchFailure.Reason.STRUCTURE, assertFailsWith<SearchFailure> { request.parse(it, request.url) }.reason)
        }
    }
}
