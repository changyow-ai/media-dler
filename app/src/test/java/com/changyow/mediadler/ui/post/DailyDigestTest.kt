package com.changyow.mediadler.ui.post

import com.changyow.mediadler.core.model.ApiProfile
import com.changyow.mediadler.core.model.ApiProvider
import com.changyow.mediadler.core.model.PostAiConfig
import com.changyow.mediadler.data.api.ApiClient
import com.changyow.mediadler.data.api.ApiTestServer
import com.changyow.mediadler.data.post.PostLink
import com.changyow.mediadler.data.post.SharedPost
import java.io.IOException
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.After
import org.junit.Test

class DailyDigestTest {
    private val server = ApiTestServer()
    private val posts = listOf(
        SharedPost(PostLink("https://x.com/i/status/3", "X", "私密標題甲"), 30001, "公車改道"),
        SharedPost(PostLink("https://x.com/i/status/2", "X", "私密標題乙"), 20001, "週日有雨"),
        SharedPost(PostLink("https://x.com/i/status/1", "X", "私密標題丙"), 10001, "取消\n「車站」站牌"),
    )

    @After fun stop() = server.stop()

    @Test fun onlyNumberedExcerptsAreSentAndOnlyOriginalLinksAreReturned() = runBlocking {
        val profile = ApiProfile("main", "測試", ApiProvider.OPENAI, server.baseUrl, "test-key")
        val config = PostAiConfig(profile.id, "gpt-6.1-terra", "low")
        val reply = JsonPrimitive("""[
            {"title":"交通","summary":"公車改道，取消車站站牌。","sources":[3,1,1,99],"url":"https://fake.invalid"},
            {"title":"虛構","summary":"沒有來源","sources":[0,99]},
            {"title":"天氣","summary":"週日有雨。","sources":[2]}
        ]""")
        server.start {
            ApiTestServer.Reply(200, """{"status":"completed","output":[
                {"type":"message","content":[{"type":"output_text","text":$reply}]}
            ]}""")
        }
        val topics = summarizeToday(posts) { input, instructions ->
            ApiClient.generateText(profile, config, input, instructions)
        }
        val body = Json.parseToJsonElement(server.requests.single().body.decodeToString()).jsonObject
        assertEquals(JsonPrimitive("""{"1":"公車改道","2":"週日有雨","3":"取消\n「車站」站牌"}"""), body["input"])
        for (privateValue in listOf("x.com", "私密標題", "30001", profile.apiKey)) {
            assertFalse(body.toString().contains(privateValue))
        }
        assertEquals(listOf(
            DigestTopic("交通", "公車改道，取消車站站牌。", listOf(posts[0].link, posts[2].link)),
            DigestTopic("天氣", "週日有雨。", listOf(posts[1].link)),
        ), topics)
    }

    @Test fun malformedOrIncompleteGroupsFailInsteadOfShowingPartialResults() = runBlocking {
        for (reply in listOf(
            "無法整理", "[]",
            """[{"title":"交通","summary":"公車改道","sources":[1,99]}]""",
            """[{"title":"交通","summary":" ","sources":[1,2,3]}]""",
            """[{"title":"交通","summary":"改道","sources":[1,3]},{"title":"天氣","summary":"有雨","sources":[2,3]}]""",
        )) {
            assertFailsWith<IOException> { summarizeToday(posts) { _, _ -> reply } }
        }
    }
}
