package com.changyow.mediadler.ui.transcribe

import com.changyow.mediadler.core.model.ApiProfile
import com.changyow.mediadler.core.model.ApiProvider
import com.changyow.mediadler.core.model.PostAiConfig
import com.changyow.mediadler.core.transcribe.TranscriptSegment
import com.changyow.mediadler.data.api.ApiClient
import com.changyow.mediadler.data.api.ApiTestServer
import com.changyow.mediadler.transcribe.TranscriptJob
import com.changyow.mediadler.transcribe.TranscriptStatus
import java.io.IOException
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Test

class VideoHighlightsTest {
    private val job = TranscriptJob(
        "a", "file:///private.mp4", false, "private-label", TranscriptStatus.COMPLETED,
        text = "一、下載。二、安裝。三、啟動。",
        segments = listOf(
            TranscriptSegment("a", "一、下載。", 1200, 2100),
            TranscriptSegment("b", "二、安裝。", 2333, 3050),
            TranscriptSegment("c", "三、啟動。", 5233, 6021),
        ),
    )

    @Test fun sendsOnlyNumberedTextAndMapsUnorderedReferencesToFirstCue() = runBlocking {
        val server = ApiTestServer()
        val profile = ApiProfile("test", "fixture", ApiProvider.OPENAI, server.baseUrl, "test-key")
        val message = JsonPrimitive("""[{"title":"執行程式","paragraphs":[3,2]}]""")
        server.start {
            ApiTestServer.Reply(200, """{"status":"completed","output":[
                {"type":"message","content":[{"type":"output_text","text":$message}]}
            ]}""")
        }
        try {
            val result = videoHighlights(job) { input, instructions ->
                ApiClient.generateText(profile, PostAiConfig(profile.id), input, instructions)
            }
            val request = server.requests.single()
            assertEquals("POST /v1/responses", request.route)
            val body = Json.parseToJsonElement(request.body.decodeToString()).jsonObject
            val input = body.getValue("input").jsonPrimitive.content
            assertEquals("""{"1":"一、下載。","2":"二、安裝。","3":"三、啟動。"}""", input)
            assertFalse(body.toString().contains("private"))
            assertEquals(2333L, result.single().source.first().startMs)
            assertEquals(listOf("b", "c"), result.single().source.map { it.id })
        } finally {
            server.stop()
        }
    }

    @Test fun refusesUnknownSourcesAndModelTimestamps() = runBlocking {
        for (bad in listOf(
            """[{"title":"時間","paragraphs":[1],"startMs":10000}]""",
            """[{"title":"來源","paragraphs":[1,999]}]""",
            """[{"title":"缺少來源","paragraphs":[]}]""",
        )) {
            assertFailsWith<IOException> { videoHighlights(job) { _, _ -> bad } }
        }
    }

    @Test fun legacyTextHasNoJumpTarget() = runBlocking {
        val result = videoHighlights(job.copy(segments = emptyList())) { _, _ ->
            """[{"title":"下載與安裝","paragraphs":[1]}]"""
        }
        assertNull(result.single().source.first().startMs)
    }
}
