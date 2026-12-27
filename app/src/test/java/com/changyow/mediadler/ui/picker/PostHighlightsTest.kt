package com.changyow.mediadler.ui.picker

import com.changyow.mediadler.data.post.SocialPost
import java.io.IOException
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlinx.coroutines.runBlocking
import org.junit.Test

class PostHighlightsTest {
    private val source = SocialPost("url", "The bus leaves at six.\nRain tomorrow.\nDeparture is at 6.").readingParagraphs()

    @Test fun mergeRepeatedSourcesInReadingOrderAndOmitUnsupportedClaims() = runBlocking {
        val points = postHighlights(source) { _, _ ->
            """[
                {"title":"六點發車。","paragraphs":[3,3]},
                {"title":"票價十元","paragraphs":[1,5]},
                {"title":"六點發車","paragraphs":[1]},
                {"title":"明天有雨。","paragraphs":[2]},
                {"title":" ","paragraphs":[2]},
                {"title":"沒有依據"}
            ]"""
        }
        assertEquals(listOf("六點發車。", "明天有雨。"), points.map { it.title })
        assertEquals(listOf("The bus leaves at six.", "Departure is at 6."), points.first().sources.map { it.text })
        assertEquals("Rain tomorrow.", points.last().sources.single().text)
    }

    @Test fun noSupportedPointsIsAnError() = runBlocking {
        for (reply in listOf(
            "[]", "無法整理", """[{"title":"無","paragraphs":[]}]""", """[{"title":"缺段","paragraphs":[0]}]""",
            """[{"paragraphs":[1]}]""", """[{"title":" \n ","paragraphs":[2]}]""",
        )) {
            assertFailsWith<IOException> { postHighlights(source) { _, _ -> reply } }
        }
    }
}
