package com.changyow.mediadler.data.post

import com.changyow.mediadler.core.model.ApiProfile
import com.changyow.mediadler.core.model.ApiProvider
import com.changyow.mediadler.core.model.PostAiConfig
import com.changyow.mediadler.data.api.ApiTestServer
import java.io.IOException
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.After
import org.junit.Test

class PostLabelsTest {
    private val server = ApiTestServer()
    private val profile = ApiProfile("post", "貼文整理", ApiProvider.OPENAI, server.baseUrl, "fixture-key")
    private val config = PostAiConfig(profile.id, "label-model", "medium")
    private val generated = PostLabels("京都賞楓", listOf("京都", "紅葉"))

    @After fun stop() = server.stop()

    private fun reply(text: String) = ApiTestServer.Reply(200, """
        {"status":"completed","output":[{"type":"message","content":[
            {"type":"output_text","text":${Json.encodeToString(text)}}
        ]}]}
    """.trimIndent())

    @Test fun sendsOnlySourceTextAndTagOptionsAndCollapsesKnownSynonyms() = runBlocking {
        val post = readPostMarkdown("""
            京都行程

            [X 文章：楓葉前線](article.md)

            > **我的備註**
            > 私人備註

            作者：私人作者
            來源：<https://x.com/user/status/127?token=private>

            ![圖片 1](data:image/png;base64,PRIVATE)
            [影片 1](media/video-01.mp4)
        """.trimIndent().byteInputStream(), "私人檔名.md", null) { null }.copy(category = "私人分類")
        val article = readPostMarkdown("""
            # 楓葉前線

            來源：<https://x.com/i/article/128>

            **嵐山** [地圖](https://example.test/map?token=private)

            ![圖片 1](data:image/png;base64,PRIVATE)

            > **我的備註**
            > 私人筆記

            清水寺 https://example.test/image?token=private

            <a id="article-2"></a>

            # 未引用

            來源：<https://x.com/i/article/129>

            私人段落
        """.trimIndent().byteInputStream(), "article.md", null) { null }
        server.start {
            reply("""{"shortTitle":"京都賞楓","tags":["紅葉","京都市"," 京都 "],"synonyms":{"京都市":"京都"}}""")
        }
        val suggestion = suggestPostLabels(profile, config, postLabelText(post, article), listOf("京都"), PostLabels())
        assertEquals(generated, suggestion)
        val request = server.requests.single()
        assertEquals("POST /v1/responses", request.route)
        assertEquals("Bearer fixture-key", request.headers["authorization"])
        val body = request.body.decodeToString()
        val json = Json.parseToJsonElement(body).jsonObject
        assertEquals(JsonPrimitive(config.model), json["model"])
        assertEquals(JsonPrimitive(config.effort), json.getValue("reasoning").jsonObject["effort"])
        assertEquals(JsonPrimitive(false), json["store"])
        for (source in listOf("京都行程", "楓葉前線", "嵐山", "地圖", "清水寺", "京都")) {
            assertTrue(source in json.getValue("input").toString())
        }
        for (excluded in listOf("私人", "未引用", "PRIVATE", "data:", "video-01", "https://", "fixture-key", "**")) {
            assertFalse(excluded in body, excluded)
        }
    }

    @Test fun ignoresUnreferencedAndUnverifiedSiblingsAndRejectsMediaOnlyInput() = runBlocking<Unit> {
        val article = PostMarkdownDocument("文章", "", "https://x.com/i/article/128", uniqueVideo = false,
            sections = listOf(PostMarkdownSection.Paragraph("無關筆記")))
        val post = PostMarkdownDocument("備份", "正文", "https://x.com/i/status/127", uniqueVideo = false)
        val linked = post.copy(articleTitle = article.title)
        val unrelated = listOf(
            post to article,
            linked to article.copy(title = "其他"),
            linked to article.copy(sourceUrl = null),
            linked to article.copy(sourceUrl = "https://example.test/i/article/128"),
            linked.copy(sourceUrl = "https://example.test/") to article,
        )
        server.start { reply("""{"shortTitle":"京都賞楓","tags":["京都","紅葉"]}""") }
        for ((main, sibling) in unrelated) {
            suggestPostLabels(profile, config, postLabelText(main, sibling), emptyList(), PostLabels())
        }
        assertEquals(unrelated.size, server.requests.size)
        for (request in server.requests) {
            val body = request.body.decodeToString()
            assertTrue("正文" in body)
            assertFalse("無關筆記" in body)
        }
        assertFailsWith<IllegalArgumentException> {
            postLabelText(post.copy(text = "![附件](data:image/png;base64,PRIVATE)", note = "備註"), article)
        }
    }

    @Test fun fillsOnlyMissingFieldsEvenIfTheServiceOffersBoth() = runBlocking {
        server.start { reply("""{"shortTitle":"京都賞楓","tags":["京都","紅葉"]}""") }
        val manualTitle = editedPostLabels(PostLabels(), "私人標題", "")
        val manualTags = editedPostLabels(PostLabels(), "", "台灣、社群媒體")
        val options = listOf("大阪")
        val tags = suggestPostLabels(profile, config, "正文", options, manualTitle)
        val title = suggestPostLabels(profile, config, "正文", options, manualTags)
        assertEquals(PostLabels(tags = generated.tags), tags)
        assertEquals(PostLabels(shortTitle = generated.shortTitle), title)
        assertEquals(manualTitle.copy(tags = generated.tags), manualTitle.fillMissing(tags))
        assertEquals(manualTags.copy(shortTitle = generated.shortTitle), manualTags.fillMissing(title))
        assertEquals(PostLabels(), suggestPostLabels(profile, config, "正文", options, generated))
        val bodies = server.requests.map { it.body.decodeToString() }
        assertEquals(2, bodies.size)
        assertFalse("私人標題" in bodies.first())
        assertTrue("大阪" in bodies.first())
        assertFalse("大阪" in bodies.last() || "社群媒體" in bodies.last())
    }

    @Test fun refusesInvalidResponsesBeforeMergingAnyField() = runBlocking {
        val invalid = listOf(
            """{"shortTitle":"${"京".repeat(16)}","tags":["京都","紅葉"]}""",
            """{"shortTitle":123,"tags":["京都","紅葉"]}""",
            """{"shortTitle":"京都","tags":["京都"," 京都 "]}""",
            """{"shortTitle":"京都","tags":["京都","旅游"]}""",
            """{"shortTitle":"京都","tags":["京都","Kyoto"]}""",
            """{"shortTitle":"京都","tags":["京都","紅葉","風景","日本","旅遊","散步"]}""",
            """{"shortTitle":"京都"}""",
            """{"tags":["京都","紅葉"]}""",
            "格式錯誤",
        )
        server.start { reply(invalid[server.requests.size - 1]) }
        for (response in invalid) {
            assertFailsWith<IOException>(response) {
                suggestPostLabels(profile, config, "正文", emptyList(), PostLabels())
            }
        }
        assertEquals(invalid.size, server.requests.size)
    }

    @Test fun editsCountGraphemesAndRememberIndependentClearsAcrossReloads() {
        val title = "京".repeat(13) + "👩🏽‍💻e\u0301"
        val original = editedPostLabels(generated, title, "京都, 紅葉，京都")
        assertEquals(generated.copy(shortTitle = title, titleEdited = true), original)
        assertFailsWith<IllegalArgumentException> { editedPostLabels(original, title + "外", "京都、紅葉") }
        assertFailsWith<IllegalArgumentException> { editedPostLabels(original, title, "京都、京都") }
        val cleared = editedPostLabels(original, "", "")
        val loaded = Json.decodeFromString<PostLabels>(Json.encodeToString(cleared))
        assertFalse(loaded.needsLabels)
        assertEquals(PostLabels(titleEdited = true, tagsEdited = true), loaded.fillMissing(generated))
        val emptyTitle = editedPostLabels(PostLabels("手動"), "", "")
        assertEquals(PostLabels(tags = generated.tags, titleEdited = true), emptyTitle.fillMissing(generated))
        val emptyTags = editedPostLabels(PostLabels(tags = generated.tags), "", "")
        assertEquals(PostLabels(generated.shortTitle, tagsEdited = true), emptyTags.fillMissing(generated))
    }
}
