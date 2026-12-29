package com.changyow.mediadler.ui.picker

import com.changyow.mediadler.core.model.ApiProfile
import com.changyow.mediadler.core.model.ApiProvider
import com.changyow.mediadler.core.model.PostAiConfig
import com.changyow.mediadler.data.api.ApiClient
import com.changyow.mediadler.data.api.ApiTestServer
import com.changyow.mediadler.data.post.PostArticle
import com.changyow.mediadler.data.post.PostArticleBlock
import com.changyow.mediadler.data.post.PostEntry
import com.changyow.mediadler.data.post.PostMedia
import com.changyow.mediadler.data.post.PostMediaKind
import com.changyow.mediadler.data.post.PostQuote
import com.changyow.mediadler.data.post.SocialPost
import com.changyow.mediadler.data.post.threadPost
import java.io.IOException
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Test

class PostTranslationTest {
    @Test fun longImageKeepsSpacesAndBlankLinesAcrossTranslationBatches() {
        val sentence = "A".repeat(1795) + "New York"
        val body = "$sentence\n\n${"海".repeat(1801)}"
        val post = threadPost(listOf(
            PostEntry("1", "https://x.com/i/status/1", body),
            PostEntry("2", "https://x.com/i/status/2", "New York"),
        ))
        val content = ThreadImageContent(post, intArrayOf())
        val translations = mapOf(1 to "到達 New", 2 to "York", 3 to "海", 4 to "邊", 5 to "紐約")
        assertEquals(body, content.entries.first().body.display(null))
        assertEquals("到達 New York\n\n海邊", content.entries.first().body.display(translations))
        assertEquals("紐約", content.entries.last().body.display(translations))
    }

    @Test fun repeatedImagesKeepTheirEntryAndArticlePositionsWithoutRenumberingText() {
        val image = PostMedia("same", PostMediaKind.IMAGE)
        val video = PostMedia("clip", PostMediaKind.VIDEO)
        val post = threadPost(listOf(
            PostEntry("1", "https://x.com/i/status/1", "", media = listOf(image)),
            PostEntry(
                "2", "https://x.com/i/status/2", "Again", replyTo = "1", media = listOf(video, image),
                article = PostArticle("article", "Title", listOf(
                    PostArticleBlock.Media(video.url),
                    PostArticleBlock.Text("Before"),
                    PostArticleBlock.Media(image.url),
                    PostArticleBlock.Text("After"),
                )),
                articleMedia = listOf(video, image),
            ),
        ))
        assertEquals(listOf(
            PostReadingImage(image, 0),
            PostParagraph(1, "Again", false, 1),
            PostReadingImage(image, 1),
            PostParagraph(2, "Title", true, 1),
            PostParagraph(3, "Before", false, 1),
            PostReadingImage(image, 1),
            PostParagraph(4, "After", false, 1),
        ), post.readingItems())
        assertEquals(listOf("Again", "Title", "Before", "After"), post.readingParagraphs().map { it.text })
    }

    @Test fun threadKeepsEachArticleWithItsEntryAndRetriesOnlyMissingSelectedLines() = runBlocking {
        val post = threadPost(listOf(
            PostEntry(
                "1", "https://x.com/i/status/1", "Hello\nUnselected", "@sample",
                quote = PostQuote(null, "Quoted"),
                article = PostArticle("first", "Morning", listOf(PostArticleBlock.Text("Hello"))),
            ),
            PostEntry(
                "2", "https://x.com/i/status/2", "Hello", "@sample", replyTo = "1",
                article = PostArticle("second", "Evening", listOf(PostArticleBlock.Text("Goodnight"))),
            ),
        ))
        val paragraphs = post.readingParagraphs()
        assertEquals(listOf(
            PostParagraph(1, "Hello", false, 0),
            PostParagraph(2, "Unselected", false, 0),
            PostParagraph(3, "Morning", true, 0),
            PostParagraph(4, "Hello", false, 0),
            PostParagraph(5, "Hello", false, 1),
            PostParagraph(6, "Evening", true, 1),
            PostParagraph(7, "Goodnight", false, 1),
        ), paragraphs)
        val selected = paragraphs.filterNot { it.id == 2 }
        val inputs = mutableListOf<String>()
        val translated = mutableMapOf<Int, String>()
        assertFailsWith<IOException> {
            translatePost(selected, translated) { input, _ ->
                inputs.add(input)
                if (inputs.size == 1) """[{"id":4,"text":"早安"},{"id":3,"text":"早晨"},{"id":1,"text":"你好"}]"""
                else """[{"id":7,"text":"晚安"},{"id":1,"text":"錯置"},{"id":5,"text":"嗨"}]"""
            }
        }
        assertEquals(listOf(
            """{"1":"Hello","3":"Morning","4":"Hello"}""",
            """{"5":"Hello","6":"Evening","7":"Goodnight"}""",
        ), inputs)
        assertEquals(mapOf(1 to "你好", 3 to "早晨", 4 to "早安", 5 to "嗨", 7 to "晚安"), translated)
        translatePost(selected, translated) { input, _ ->
            assertEquals("""{"6":"Evening"}""", input)
            """[{"id":6,"text":"傍晚"}]"""
        }
        assertEquals(listOf("你好", "早晨", "早安", "嗨", "傍晚", "晚安"), selected.map { translated.getValue(it.id) })
    }

    @Test fun onlySelectedTextReachesTheConfiguredServiceAndRepeatedLinesKeepTheirOwnTranslations() = runBlocking {
        val server = ApiTestServer()
        val profile = ApiProfile("chosen", "fixture", ApiProvider.OPENAI, server.baseUrl, "private-key")
        val config = PostAiConfig(profile.id, "selected-model", "medium")
        val post = SocialPost(
            "https://x.com/private", "Hello\n\nprivate paragraph", "private author",
            listOf(PostMedia("private media", PostMediaKind.IMAGE, mapOf("Cookie" to "private cookie"))),
            PostArticle("private article URL", "A & B", listOf(
                PostArticleBlock.Media("private media"),
                PostArticleBlock.Text("![圖][a]\n\n[a]: data:image/png;base64,QUJDREVGRw=="),
                PostArticleBlock.Text("[Hello][b]\n\n[b]: https://example.invalid/private"),
                PostArticleBlock.Text(
                    "[You](<https://example.invalid/private>) &amp; I ![photo](data:image/png;base64,${"A".repeat(4000)})",
                ),
            )),
        )
        val paragraphs = post.readingParagraphs().filterNot { it.id == 2 }
        val translations = mutableMapOf<Int, String>()
        val response = JsonPrimitive("""[{"id":4,"text":"哈囉"},{"id":3,"text":"甲與乙"},{"id":5,"text":"你和我"},{"id":1,"text":"你好"}]""")
        server.start {
            ApiTestServer.Reply(200, """{"status":"completed","output":[
                {"type":"message","content":[{"type":"output_text","text":$response}]}
            ]}""")
        }
        try {
            translatePost(paragraphs, translations) { input, instructions ->
                ApiClient.generateText(profile, config, input, instructions)
            }
            val request = server.requests.single()
            assertEquals("POST /v1/responses", request.route)
            assertEquals("Bearer private-key", request.headers["authorization"])
            val body = Json.parseToJsonElement(request.body.decodeToString()).jsonObject
            assertEquals(JsonPrimitive(config.model), body["model"])
            assertEquals(JsonPrimitive(config.effort), body.getValue("reasoning").jsonObject["effort"])
            assertEquals("""{"1":"Hello","3":"A & B","4":"Hello","5":"You & I"}""", body.getValue("input").jsonPrimitive.content)
            assertFalse(body.toString().contains("private"))
            assertEquals(listOf("你好", "甲與乙", "哈囉", "你和我"), paragraphs.map { translations.getValue(it.id) })
        } finally {
            server.stop()
        }
    }

    @Test fun retriesOnlyMissingUnambiguousIdsAfterAnInterruptedSecondBatch() = runBlocking {
        val paragraphs = SocialPost("url", "A".repeat(1799) + "\nTwo\nThree\nFour\nFive").readingParagraphs()
        val translations = mutableMapOf<Int, String>()
        assertFailsWith<IOException> {
            translatePost(paragraphs, translations) { input, _ ->
                if (input.contains("Two")) throw IOException("斷線")
                """[{"id":1,"text":"一"}]"""
            }
        }
        assertEquals(mapOf(1 to "一"), translations)
        assertFailsWith<IOException> {
            translatePost(paragraphs, translations) { input, _ ->
                assertEquals("""{"2":"Two","3":"Three","4":"Four","5":"Five"}""", input)
                """[{"id":1,"text":"錯誤覆寫"},{"id":2,"text":"二"},{"id":99,"text":"未知"},
                    {"id":3,"text":" "},{"id":4,"text":"甲"},{"id":4,"text":"乙"}]"""
            }
        }
        assertEquals(mapOf(1 to "一", 2 to "二"), translations)
        translatePost(paragraphs, translations) { input, _ ->
            assertEquals("""{"3":"Three","4":"Four","5":"Five"}""", input)
            """[{"id":5,"text":"五"},{"id":3,"text":"三"},{"id":4,"text":"四"}]"""
        }
        assertEquals(listOf("一", "二", "三", "四", "五"), paragraphs.map { translations.getValue(it.id) })
        translatePost(paragraphs, translations) { _, _ -> error("再次傳送已完成的段落") }
    }

    @Test fun incompleteImageRepliesKeepValidSiblingsAndLaterBatches() = runBlocking {
        val lines = SocialPost("url", "Hello\nMissing\nMissing\n" + "X".repeat(1800)).readingParagraphs()
        val translated = mutableMapOf<Int, String>()
        assertFailsWith<IOException> {
            translatePost(lines, translated) { input, _ ->
                if ("Hello" in input) """[{"id":1,"text":"你好"},{"id":2,"text":null},{"id":3}]"""
                else """[{"id":4,"text":"末行"}]"""
            }
        }
        assertEquals(mapOf(1 to "你好", 4 to "末行"), translated)
        translatePost(lines, translated) { input, _ ->
            assertEquals("""{"2":"Missing","3":"Missing"}""", input)
            """[{"id":3,"text":"缺漏"},{"id":2,"text":"缺少"}]"""
        }
        assertEquals(4, translated.size)
    }

    @Test fun aLongUnbrokenLineKeepsSupplementaryCharactersIntact() {
        val line = "A".repeat(1799) + "🐈" + "B".repeat(1700)
        val paragraphs = SocialPost("url", line).readingParagraphs()
        assertTrue(paragraphs.size > 1)
        assertEquals(line, paragraphs.joinToString("") { it.text.encodeToByteArray().decodeToString() })
    }
}
