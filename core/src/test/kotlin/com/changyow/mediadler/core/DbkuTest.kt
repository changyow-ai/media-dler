package com.changyow.mediadler.core

import com.changyow.mediadler.core.extract.MacCmsMediaParser
import com.changyow.mediadler.core.extract.SeriesCatalogParser
import com.changyow.mediadler.core.extract.SeriesSearchRequest
import com.changyow.mediadler.core.extract.SpecialSources
import com.changyow.mediadler.core.model.SearchFailure
import com.changyow.mediadler.core.model.SearchItem
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DbkuTest {
    private val host = "https://www.dbku.tv"
    private val play = checkNotNull(SpecialSources.playbackOrNull("$host/vodplay/152177-1-2.html"))

    @Test fun emptyListNeedsTheMatchingSearchHeadingAndNoUnrecognizedContent() {
        val site = assertNotNull(SpecialSources.siteOrNull(host))
        val request = SeriesSearchRequest(site, " 雲初令 ")
        assertEquals("$host/vodsearch/-------------.html?wd=%E4%BA%91%E5%88%9D%E4%BB%A4", request.url)
        assertTrue(request.matches(SeriesSearchRequest(site, "云初令").url))
        assertFalse(request.matches("$host/vodsearch/-------------.html?wd=%E9%9B%B2%E5%88%9D%E4%BB%A4"))
        assertFalse(request.matches(request.url + "&page=2"))
        val heading = """<h3 class="title">与 <span class="text-red">“云初令”</span> 相关的搜索结果</h3>"""
        val list = """<ul class="myui-vodlist__media clearfix" id="searchList"></ul>"""
        assertEquals(emptyList(), request.parse(heading + list, request.url).items)
        for (invalid in listOf(heading, list, heading.replace("云", "雲") + list,
            heading + list.replace("</ul>", "<div>載入失敗</div></ul>"), heading + list.removeSuffix("</ul>"))) {
            assertEquals(SearchFailure.Reason.STRUCTURE,
                assertFailsWith<SearchFailure> { request.parse(invalid, request.url) }.reason)
        }
    }

    @Test fun simplifiedResultsDisplayTraditionalTextAndKeepCatalogAndThumbnailLinks() {
        val site = assertNotNull(SpecialSources.siteOrNull(host))
        val request = SeriesSearchRequest(site, "云初令")
        val page = request.parse("""
            <ul id="searchList"><li>
              <a class="myui-vodlist__thumb" href="/voddetail/152336.html" title="云初令" data-original="/poster.jpg">
                <span class="pic-text">已完结</span>
              </a>
              <div class="detail"><p><span>分类：</span>陆剧<span>年份：</span>2026</p>
                <a href="/vodplay/152336-1-1.html">立即播放</a></div>
            </li><li><a class="myui-vodlist__thumb" href="https://8maple.st/video/1.html" title="其他"></a></li></ul>
            <div class="myui-page"><a href="/vodtype/2.html">下一页</a></div>
        """, request.url)
        assertEquals(SearchItem(site.id, "152336", "雲初令", "$host/voddetail/152336.html",
            "$host/poster.jpg", "2026", "陸劇", "已完結"), page.items.single())
        assertNull(page.next)
        assertNull(page.total)
    }

    @Test fun untabbedPlaylistRequiresUniqueNumbersAndMatchingWorkAndLine() {
        val page = assertNotNull(SpecialSources.catalogOrNull("$host/voddetail/152177.html"))
        val html = """
            <div class="myui-content__thumb"><a class="myui-vodlist__thumb picture">
              <img src="/loading.png" data-original="/poster.jpg"></a></div>
            <h1 class="title">此刻的生活</h1>
            <div id="playlist1"><ul class="myui-content__list">
              <li><a href="/vodplay/152177-2-1.html">第1集</a></li>
              <li><a href="/vodplay/152178-1-1.html">第1集</a></li>
              <li><a href="/vodplay/152177-1-2.html">正片</a></li>
            </ul></div>
        """
        val catalog = SeriesCatalogParser.parse(html, page)
        assertEquals("$host/poster.jpg", catalog.thumbnailUrl)
        val line = catalog.lines.single()
        assertEquals("1", line.id)
        val episode = line.episodes.single()
        assertEquals(play.url, episode.page.playbackUrl)
        assertNull(episode.page.episodeNumber)
        assertFailsWith<IllegalStateException> { SeriesCatalogParser.parse(html + html, page) }
        assertFailsWith<IllegalStateException> { SeriesCatalogParser.parse(html, assertNotNull(SpecialSources.catalogOrNull("https://momovod.app/vod/152177.html"))) }
    }

    @Test fun stringPlayerIdsMustMatchAndOnlyTheCurrentUrlIsDecoded() {
        val encoded = Base64.getEncoder().encodeToString("https%3A//media.example/2.mp4/chunklist.m3u8".toByteArray())
        val html = """
            <title>反诈·猎蜂者1994 第2集 线上看-独播库</title>
            <script>var player_data = {"encrypt":2,"id":"152177","sid":"1","nid":"2",
              "vod_data":{"vod_name":"/u53CD/u8BC8%B7/u730E/u8702/u80051994"},
              "url":"$encoded","url_next":"ignored"}</script>
            <script>load(player_data.url)</script>
        """
        val item = MacCmsMediaParser.parse(html, play)
        assertEquals("反诈·猎蜂者1994", item.seriesTitle)
        assertEquals(2, item.episodeNumber)
        assertEquals("https://media.example/2.mp4/chunklist.m3u8", item.sourceUrl)
        assertEquals(play.url, item.httpHeaders["Referer"])
        for (invalid in listOf(html + html, html.replace("player_data", "player_aaaa"),
            html.replace("152177", "152178"), html.replace("\"1\"", "\"3\""), html.replace("\"2\"", "\"1\""))) {
            assertFailsWith<IllegalStateException> { MacCmsMediaParser.parse(invalid, play) }
        }
    }
}
