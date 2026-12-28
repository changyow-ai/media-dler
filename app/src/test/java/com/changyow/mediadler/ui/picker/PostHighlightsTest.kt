package com.changyow.mediadler.ui.picker

import com.changyow.mediadler.data.post.PostArticle
import com.changyow.mediadler.data.post.PostArticleBlock
import com.changyow.mediadler.data.post.PostEntry
import com.changyow.mediadler.data.post.SocialPost
import com.changyow.mediadler.data.post.interruptionLabel
import com.changyow.mediadler.data.post.threadPost
import java.io.IOException
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Test

class PostHighlightsTest {
    private val source = SocialPost("url", "The bus leaves at six.\nRain tomorrow.\nDeparture is at 6.").readingParagraphs()

    @Test fun eachReadParagraphIsSentOnceAndRepeatedEvidenceKeepsItsOriginalPost() = runBlocking {
        val stops = (1..50).map { "Stop $it" }
        val entries = listOf(
            PostEntry("1", "https://x.com/i/status/1", "Depart at six.\nRoute", "driver"),
            PostEntry("2", "https://x.com/i/status/2", "Timetable", "driver", replyTo = "1",
                article = PostArticle("https://x.com/i/article/9", "Stops", listOf(
                    PostArticleBlock.Text(stops.joinToString("\n")), PostArticleBlock.Text("Depart at six."),
                ))),
            PostEntry("3", "https://x.com/i/status/3", "New bus.\nDepart at six.", "driver", replyTo = "2"),
        )
        val read = listOf("Depart at six.", "Route", "Timetable", "Stops") + stops + "Depart at six."
        val requests = mutableListOf<List<String>>()
        for (interrupted in listOf(false, true)) {
            val post = threadPost(if (interrupted) entries.take(2) else entries, interrupted)
            assertEquals(if (interrupted) "串文讀取中斷，最後讀到第 2 則" else null, post.interruptionLabel)
            val points = postHighlights(post.readingParagraphs()) { input, _ ->
                requests.add(Json.parseToJsonElement(input).jsonObject.values.map { it.jsonPrimitive.content })
                """[
                    {"title":"六點發車。","paragraphs":[55,55]},
                    {"title":"六點發車","paragraphs":[57]},
                    {"title":"六點發車","paragraphs":[1]},
                    {"title":"新車","paragraphs":[56]}
                ]"""
            }
            assertEquals(if (interrupted) listOf("六點發車。") else listOf("六點發車。", "新車"), points.map { it.title })
            val evidence = points.first().sources
            assertEquals(if (interrupted) listOf(0, 1) else listOf(0, 1, 2), evidence.map { checkNotNull(it.entryIndex) })
            assertEquals(List(evidence.size) { "Depart at six." }, evidence.map { it.text })
        }
        assertEquals(listOf(read + listOf("New bus.", "Depart at six."), read), requests)
    }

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
