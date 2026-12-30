package com.changyow.mediadler.transcribe

import com.changyow.mediadler.core.transcribe.TranscriptSegment
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals

class CloudTranscriptionResumeTest {
    private val checkpoint = Json.decodeFromString<TranscriptJob>(
        """{"id":"old","sourceUri":"file:///clip","isUrl":false,"label":"clip","status":"RUNNING",
            "progress":0.5,"completedWindows":1,"totalWindows":2,"language":"en","text":"First.",
            "segments":[{"id":"0","text":"First.","startMs":60000,"endMs":61000}]}"""
    )

    @Test fun unknownWindowSchemeCannotSkipAudio() {
        assertEquals(listOf(TranscriptSegment("0", "First.", 60000, 61000)), checkpoint.segments)
        for (id in listOf(null, "cloud")) {
            val job = checkpoint.copy(engineId = id).forEngine("cloud-600000", "OpenRouter · model（m4a）")
            assertRestarted(job)
        }
    }

    @Test fun formatSwitchDiscardsProgressAlongWithTranscript() {
        val job = checkpoint.copy(engineId = "openai-600000").forEngine("openai-300000", "OpenAI · model（WAV）")
        assertRestarted(job)
    }

    @Test fun legacyCloudNeedsAnExactMatchBeforeResuming() {
        val wav = "OpenRouter · model（WAV）"
        val m4a = "OpenRouter · model（m4a）"
        val job = checkpoint.copy(engineId = "cloud", method = wav)
        assertEquals(job.copy(engineId = "cloud-300000"), job.forEngine("cloud-300000", wav))
        assertRestarted(job.forEngine("cloud-600000", m4a))
        assertRestarted(job.copy(method = m4a).forEngine("cloud-300000", wav))
    }

    private fun assertRestarted(job: TranscriptJob) {
        assertEquals(0, job.completedWindows)
        assertEquals(0, job.totalWindows)
        assertEquals(0f, job.progress)
        assertEquals("", job.text)
        assertEquals(null, job.language)
        assertEquals(emptyList(), job.segments)
    }
}
