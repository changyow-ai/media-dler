package com.changyow.mediadler.core

import com.changyow.mediadler.core.extract.MacCmsMediaParser
import com.changyow.mediadler.core.extract.SeriesCatalogParser
import com.changyow.mediadler.core.extract.SpecialSources
import com.changyow.mediadler.core.model.SourceKind
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class NaiflyMediaParserTest {
    private val site = "https://www.naifly.cc"
    private val page = "$site/flykan/8471-4-8.html"

    @Test fun tabsMatchByIdRatherThanPositionAndIgnoreMismatchedEpisodes() {
        val html = """
            <h3><a href="/flytv/8471.html">影集</a></h3>
            <li class="ewave-tab active" data-target="#ewave-playlist-4">FF<em></em></li>
            <li class="ewave-tab" data-target="#ewave-playlist-2">DYTT<em></em></li>
            <ul id="ewave-playlist-2" class="row ewave-playlist-content">
              <a href="/flykan/8471-2-1.html">第01集</a>
            </ul>
            <ul class="ewave-playlist-content" id="ewave-playlist-4">
              <a href="/flykan/8461-4-1.html">第01集</a>
              <a href="/flykan/8471-2-2.html">第02集</a>
              <a href="/flykan/8471-4-4.html">第03集</a>
              <a href="https://other.example/flykan/8471-4-7.html">第07集</a>
              <a href="/flykan/8471-4-8.html">第08集完结</a>
            </ul>
        """
        val catalog = SeriesCatalogParser.parse(html, requireNotNull(SpecialSources.catalogOrNull("$site/flytv/8471.html")))
        assertEquals(SourceKind.NAIFLY, catalog.kind)
        assertEquals("影集", catalog.title)
        assertEquals(listOf("FF", "DYTT"), catalog.lines.map { it.name })
        val episode = catalog.lines.first().episodes.single().page
        assertEquals(page, episode.playbackUrl)
        assertEquals(8, episode.episodeNumber)
        assertEquals(episode.lineId, SpecialSources.episodePageOrNull(page)?.lineId)
        assertFailsWith<IllegalStateException> { SeriesCatalogParser.parse(html + html, requireNotNull(SpecialSources.catalogOrNull("$site/flytv/8471.html"))) }
    }

    @Test fun playerUrlMustBelongToThisSeriesLineAndEpisode() {
        val html = """<script>var player_aaaa={"encrypt":0,"link":"/flykan/8471-1-1.html",
            "id":"8471","sid":4,"nid":8,"url":"https://cdn.example/index.m3u8",
            "url_next":"https://cdn.example/next.m3u8"}</script>"""
        val item = MacCmsMediaParser.parse(html, requireNotNull(SpecialSources.playbackOrNull(page)))
        assertEquals("https://cdn.example/index.m3u8", item.sourceUrl)
        assertEquals(SourceKind.NAIFLY, item.source.kind)
        for (key in listOf("8472-4-8", "8471-3-8", "8471-4-9")) {
            val other = "$site/flykan/$key.html"
            assertFailsWith<IllegalStateException> { MacCmsMediaParser.parse(html, requireNotNull(SpecialSources.playbackOrNull(other))) }
        }
        assertFailsWith<IllegalStateException> {
            MacCmsMediaParser.parse(html.replace("index.m3u8", "watch.html"), requireNotNull(SpecialSources.playbackOrNull(page)))
        }
    }

    @Test fun unsupportedOriginsAndMalformedIdsCannotEnterTheEpisodeQueue() {
        for (origin in listOf("http://www.naifly.cc", "https://user@www.naifly.cc", "$site.evil.example", "$site:444")) {
            assertNull(SpecialSources.catalogOrNull("$origin/flytv/8471.html"))
            assertNull(SpecialSources.episodePageOrNull("$origin/flykan/8471-4-8.html"))
        }
        for (key in listOf("0-1-1", "8471-0-1", "8471-4-0", "8471-4-99999999999", "8471-4-%38")) {
            assertNull(SpecialSources.episodePageOrNull("$site/flykan/$key.html"))
        }
    }
}
