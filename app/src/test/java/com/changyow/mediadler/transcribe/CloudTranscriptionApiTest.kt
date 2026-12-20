package com.changyow.mediadler.transcribe

import com.changyow.mediadler.core.model.ApiProfile
import com.changyow.mediadler.core.model.ApiProvider
import com.changyow.mediadler.core.transcribe.Transcript
import com.changyow.mediadler.data.api.ApiTestServer
import kotlinx.coroutines.runBlocking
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
}
