package com.changyow.mediadler.core

import com.changyow.mediadler.core.download.EpisodeSelectionPolicy
import com.changyow.mediadler.core.download.SeriesAdPolicy
import com.changyow.mediadler.core.extract.SeriesCatalogParser
import com.changyow.mediadler.core.extract.SeriesSearchRequest
import com.changyow.mediadler.core.extract.SpecialSources
import com.changyow.mediadler.core.extract.VideoUrlsParser
import com.changyow.mediadler.core.model.SearchFailure
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MovieFfmTest {
    private val drama = checkNotNull(SpecialSources.catalogOrNull("https://www.mvffm.net/drama/430401/"))
    private val film = checkNotNull(SpecialSources.catalogOrNull("https://www.mvffm.net/movies/hidden-murder/"))
    private fun fixture(name: String) = checkNotNull(javaClass.getResource("/catalog/movieffm/$name.html")).readText()

    @Test fun searchesOnlySupportedResultsAndFollowsOnlyTheNextPageOfTheSameQuery() {
        val site = SpecialSources.sites.single { it.displayName == "MovieFFM" }
        val request = SeriesSearchRequest(site, "  A & B  ")
        assertEquals("https://www.mvffm.net/xssearch?q=A%20%26%20B", request.url)
        val cards = listOf("/drama/42/", "/movies/42/", "/movies/a-b/", "/tvshows/a/", "/movies/a-b/#copy",
            "/drama/x/", "/movies/a/b/", "https://momovod.app/vod/42.html").joinToString("") {
            """
            <div class="result-item"><div class="thumbnail"><img src="/poster.jpg"><span>電影</span></div>
              <div class="details"><div class="title"><a href="$it">A &amp; B</a></div>
              <div class="meta"><div class="dbl">20022007-1970</div><div class="dbl">2026</div></div></div>
            </div>
            """
        }
        val html = """<div class="search-page">$cards</div>
            <div class="pagination"><span class="current">1</span>
              <a class="inactive" href="//www.mvffm.net/xssearch?q=A%20%26%20B&amp;f=_all&amp;p=2">2</a>
              <a class="inactive" href="/xssearch?q=A%20%26%20B&amp;f=_all&amp;p=3">3</a></div>"""
        val result = request.parse(html, request.url)
        assertEquals(listOf("drama/42", "movies/42", "movies/a-b"), result.items.map { it.id })
        assertTrue(result.items.all { it.title == "A & B" && it.thumbnailUrl == "https://www.mvffm.net/poster.jpg" &&
            it.year == "2026" && it.genre == "電影" && it.progress == null })
        assertNull(result.total)
        val next = checkNotNull(result.next)
        assertEquals("${request.url}&f=_all&p=2", next.url)
        val second = SeriesSearchRequest(site, "A & B", next)
        assertTrue(second.matches(next.url))
        listOf("p=1", "p=3", "p=2&p=2", "page=2").forEach { assertFalse(second.matches(next.url.replace("p=2", it))) }
        assertFalse(second.matches(next.url.replace("f=_all", "f=x")))
        assertFalse(second.matches(next.url.replace("A%", "B%")))
        assertNull(second.parse(html, next.url).next)
        assertNull(request.parse(html.replace("p=2", "p=1"), request.url).next)
        assertNull(request.parse(html.replace("www.mvffm.net", "wrong.example"), request.url).next)
        assertTrue(request.parse("""<div class="search-page"><div class="no-result"><h2>找不到相應內容</h2></div></div>""",
            request.url).items.isEmpty())
        assertFailsWith<SearchFailure> { request.parse(html.replace("/drama/", "/tvshows/").replace("/movies/", "/tvshows/"), request.url) }
    }

    @Test fun mergedSourcesKeepTheirAliasAcrossLineRenumberingAndSparseEpisodeReordering() {
        val first = SeriesCatalogParser.parse(fixture("drama-original"), drama)
        val second = SeriesCatalogParser.parse(fixture("drama-reorder"), drama)
        assertEquals(listOf("推薦3", "推薦9", "26"), first.lines.map { it.name })
        assertEquals(first.lines.map { it.id }.reversed(), second.lines.map { it.id })
        assertTrue(first.lines.all { it.episodes.map { ep -> ep.label } == listOf("01", "02") })
        val selection = EpisodeSelectionPolicy.selectAll(first.lines.first())
        val pages = EpisodeSelectionPolicy.orderedPages(second, selection)
        assertEquals(listOf(1, 2), pages.map { it.episodeNumber })
        assertTrue(pages.all { it.playbackUrl == drama.url && it.lineId == "推薦3" })
        assertEquals(SeriesAdPolicy.MOVIEFFM, SpecialSources.sourceSite(first.kind, drama.url)?.ads)
        assertNull(SpecialSources.episodePageOrNull(drama.url))
        for (line in first.lines) {
            for (entry in line.episodes) {
                val target = checkNotNull(SpecialSources.episodeTarget(entry.page))
                val original = VideoUrlsParser.resolve(fixture("drama-original"), drama, target)
                val reordered = VideoUrlsParser.resolve(fixture("drama-reorder"), drama, target)
                assertEquals(original, reordered)
                assertEquals(drama.url, reordered.httpHeaders["Referer"])
                assertEquals(entry.label, entry.page.embedded?.episodeId)
                assertEquals("430401", entry.page.embedded?.workId)
                assertEquals("https://media.example/${2 * line.sourceOrder + entry.sourceOrder + 1}.m3u8", reordered.sourceUrl)
            }
        }
    }

    @Test fun flatFilmSourcesUseButtonsAndExcludeDuplicateStreams() {
        val catalog = SeriesCatalogParser.parse(fixture("film"), film)
        assertEquals(listOf("推薦3", "推薦9"), catalog.lines.map { it.name })
        assertEquals(listOf("正片", "正片"), catalog.lines.map { it.episodes.single().label })
        assertTrue(catalog.lines.all { it.episodes.single().page.episodeNumber == null })
        val target = checkNotNull(SpecialSources.episodeTarget(catalog.lines.first().episodes.single().page))
        val fresh = Base64.getEncoder().encodeToString("https%3A%2F%2Fmedia.example%2Fnew.mp4%3Ftoken%3Da+b".toByteArray())
        val changed = fixture("film").replace("data-idx='0'", "data-idx='17'")
            .replace(""""source":0""", """"source":17""")
            .replace("aHR0cHMlM0ElMkYlMkZtZWRpYS5leGFtcGxlJTJGMS5tM3U4", fresh)
        assertEquals("https://media.example/new.mp4?token=a+b", VideoUrlsParser.resolve(changed, film, target).sourceUrl)
        assertFailsWith<IllegalStateException> { VideoUrlsParser.resolve(changed.replace("386872", "386873"), film, target) }
    }

    @Test fun vanishedRenamedAmbiguousOrMismatchedEpisodesRequireReselection() {
        val html = fixture("drama-original")
        val page = SeriesCatalogParser.parse(html, drama).lines.first().episodes.first().page
        val target = checkNotNull(SpecialSources.episodeTarget(page))
        val before = "\"name\":\"01\""
        val other = "\"name\":\"02\""
        for (bad in listOf(
            html.replaceFirst(before, "\"name\":\"1\""),
            html.replaceFirst(other, before),
            html.replaceFirst("推薦3", "推薦9"),
            html.replaceFirst("推薦3", "推薦4"),
            html.replaceFirst("<font>推薦3</font>", ""),
            html.replace("430401", "430402"),
            html.replaceFirst("watch:{key:430401", "watch:{key:99"),
            html.replaceFirst("aHR0cHM6", "!"),
            html.replaceFirst("tables:", "missing:"),
            html + html,
        )) {
            val error = assertFailsWith<IllegalStateException> { VideoUrlsParser.resolve(bad, drama, target) }
            assertTrue(error.message.orEmpty().contains("重新選擇"))
        }
        val malformed = html.replaceFirst("aHR0cHM6", "!")
        val remaining = SeriesCatalogParser.parse(malformed, drama).lines.first().episodes.single()
        assertEquals("02", remaining.label)
    }
}
