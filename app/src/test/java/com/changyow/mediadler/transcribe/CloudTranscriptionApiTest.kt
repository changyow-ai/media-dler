package com.changyow.mediadler.transcribe

import com.changyow.mediadler.core.model.AppSettings
import com.changyow.mediadler.core.model.CloudTranscribeConfig
import com.changyow.mediadler.core.model.TranscribeEngine
import com.changyow.mediadler.core.model.ApiProfile
import com.changyow.mediadler.core.model.ApiProvider
import com.changyow.mediadler.core.transcribe.Transcript
import com.changyow.mediadler.data.api.ApiTestServer
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.Base64
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CloudTranscriptionApiTest {
    @get:Rule val folder = TemporaryFolder()
    private val server = ApiTestServer()
    private val profile = ApiProfile("id", "測試", ApiProvider.OPENAI, server.baseUrl, "test-key")

    private fun readUpload(): Pair<String, ByteArray> {
        val request = server.requests.remove()
        assertEquals("POST /v1/audio/transcriptions", request.route)
        assertEquals("Bearer test-key", request.headers["authorization"])
        return request.headers.getValue("content-type") to request.body
    }

    @After fun stop() = server.stop()

    @Test fun openAiSendsBinaryWithOptionalLanguageHintAndReadsDetectedLanguage() = runBlocking {
        server.start { ApiTestServer.Reply(200, """{"text":"測試","languages":[{"code":"zh-tw"}],"usage":{}}""") }
        val binary = byteArrayOf(0, 1, -1, 2)
        for ((format, hint) in listOf("m4a" to "zh", "wav" to null)) {
            val audio = folder.newFile("chunk.$format").apply { writeBytes(binary) }
            val result = postTranscription(profile, "gpt-transcribe", audio, hint)
            assertEquals(Transcript("測試", "zh-tw"), result)
            val (type, bytes) = readUpload()
            assertTrue(type.startsWith("multipart/form-data; boundary="))
            val body = bytes.toString(Charsets.ISO_8859_1)
            assertContains(body, "name=\"model\"")
            assertContains(body, "\r\n\r\ngpt-transcribe\r\n")
            assertContains(body, "name=\"file\"; filename=\"chunk.$format\"")
            assertContains(body, if (format == "m4a") "audio/mp4" else "audio/wav")
            assertContains(body, "\r\n\r\n${binary.toString(Charsets.ISO_8859_1)}\r\n")
            assertFalse("name=\"language\"" in body)
            assertEquals(hint != null, "name=\"languages[]\"" in body)
            if (hint != null) assertContains(body, "\r\n\r\n$hint\r\n")
        }
    }

    @Test fun openRouterPreservesTheLastBytesOfAMultiBlockUpload() = runBlocking {
        server.start { ApiTestServer.Reply(200, """{"text":"result","usage":{}}""") }
        val audio = folder.newFile("chunk.wav").apply { writeBytes(ByteArray(65_537) { it.toByte() }) }
        val model = "openai/whisper-large-v3-turbo"
        val result = postTranscription(profile.copy(provider = ApiProvider.OPENROUTER), model, audio, "en")
        assertEquals(Transcript("result", null), result)
        val (type, bytes) = readUpload()
        assertEquals("application/json", type)
        val payload = Json.parseToJsonElement(bytes.decodeToString()).jsonObject
        assertEquals(JsonPrimitive(model), payload["model"])
        assertEquals(JsonPrimitive("en"), payload["language"])
        val input = payload.getValue("input_audio").jsonObject
        assertEquals(JsonPrimitive("wav"), input["format"])
        assertEquals(JsonPrimitive(Base64.getEncoder().encodeToString(audio.readBytes())), input["data"])
    }

    @Test fun verboseSegmentsRetainObservedTimeOnlyWhenAligned() = runBlocking {
        server.start {
            ApiTestServer.Reply(200,
                """{"text":"First. Second.","segments":[{"text":"First.","start":0.125,"end":1.5},{"text":" Second.","start":2,"end":2.54}]}""")
        }
        val result = postTranscription(profile, "gpt-transcribe", folder.newFile("clip.wav"), null)
        val actual = result.normalizedWindow("1", 300000)
        assertEquals(listOf(300125L, 302000L), actual.segments.map { it.startMs })
        assertEquals(listOf(301500L, 302540L), actual.segments.map { it.endMs })
        val misaligned = result.copy(text = "Another recording.").normalizedWindow("2", 600000)
        assertEquals("Another recording.", misaligned.segments.single().text)
        assertEquals(null, misaligned.segments.single().startMs)
    }

    @Test fun queuedVideoCannotSwitchToAnotherDestinationAfterConfirmation() {
        val local = AppSettings()
        val selected = profile.copy(baseUrl = "https://example.com/v1")
        val cloud = local.copy(transcribeEngine = TranscribeEngine.CLOUD, apiProfiles = listOf(selected),
            cloud = CloudTranscribeConfig(selected.id))
        assertFailsWith<IllegalStateException> { TranscriptionRoute.onDevice().verify(cloud) }
        assertFailsWith<IllegalStateException> { TranscriptionRoute.from(local).verify(cloud) }
        val unconfigured = local.copy(transcribeEngine = TranscribeEngine.CLOUD)
        assertFailsWith<IllegalStateException> { TranscriptionRoute.from(unconfigured).verify(cloud) }
        val encoded = Json.encodeToString(TranscriptionRoute.from(cloud))
        assertFalse(selected.apiKey in encoded || selected.name in encoded || selected.baseUrl in encoded)
        val approved = Json.decodeFromString<TranscriptionRoute>(encoded)
        approved.verify(cloud)
        assertFailsWith<IllegalStateException> {
            approved.verify(cloud.copy(apiProfiles = listOf(selected.copy(baseUrl = "https://other.example/v1"))))
        }
        assertFailsWith<IllegalStateException> {
            approved.verify(cloud.copy(apiProfiles = listOf(selected.copy(id = "alternate")),
                cloud = CloudTranscribeConfig("alternate")))
        }
        assertFailsWith<IllegalStateException> {
            approved.verify(cloud.copy(cloud = cloud.cloud.copy(compressAudio = true)))
        }
    }
}
