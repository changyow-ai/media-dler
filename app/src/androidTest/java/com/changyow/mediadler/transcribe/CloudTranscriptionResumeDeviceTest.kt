package com.changyow.mediadler.transcribe

import android.net.Uri
import android.os.Bundle
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.changyow.mediadler.appContainer
import com.changyow.mediadler.core.model.ApiProfile
import com.changyow.mediadler.core.model.ApiProvider
import com.changyow.mediadler.core.model.AppSettings
import com.changyow.mediadler.core.model.CloudTranscribeConfig
import com.changyow.mediadler.core.model.TranscribeEngine
import com.changyow.mediadler.core.transcribe.Transcript
import java.io.File
import java.io.IOException
import kotlin.math.abs
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CloudTranscriptionResumeDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val manager = context.appContainer.transcriptionManager
    private val store = context.appContainer.transcriptStore
    private val clip = Uri.fromFile(File(context.cacheDir, "asr-fixtures/cloud-resume.wav"))
    private val id = TranscriptJob.idFor(clip.toString())
    private val markers = mapOf(
        60 to "Blue skies over the harbor.",
        330 to "Green apples in the basket.",
        540 to "Red lanterns on the bridge.",
    )

    @Test fun reshareAfterSecondUploadFails() = runBlocking<Unit> {
        assumeTrue(InstrumentationRegistry.getArguments().getString("cloudResume") == "true")
        manager.awaitHydrated()
        check(manager.jobs.value.none { !it.isTerminal || it.id == id })
        val starts = mapOf("wav" to listOf(0, 295, 590), "m4a" to listOf(0, 595))
        for (before in starts.keys) for (after in starts.keys) {
            try {
                val (failed, first) = share(before, interrupt = true)
                assertEquals(starts.getValue(before).take(2), first)
                assertEquals(TranscriptStatus.FAILED, failed.status)
                assertEquals(1, failed.completedWindows)
                val fullText = markers.values.joinToString(" ")
                assertEquals(if (before == "wav") markers.getValue(60) else fullText, failed.text)

                val (completed, resumed) = share(after, interrupt = false)
                assertEquals(starts.getValue(after).drop(if (before == after) 1 else 0), resumed)
                assertEquals(TranscriptStatus.COMPLETED, completed.status)
                assertEquals(fullText, completed.text)
                assertEquals(fullText, completed.segments.joinToString(" ") { it.text })
                instrumentation.sendStatus(0, Bundle().apply {
                    putString("stream", "$before → $after: uploaded at $first, retried at $resumed, all three markers once\n")
                })
            } finally {
                manager.cancel(id)
                awaitStored(null)
            }
        }
    }

    private suspend fun share(format: String, interrupt: Boolean): Pair<TranscriptJob, List<Int>> {
        val profile = ApiProfile("fixture", "Fixture", ApiProvider.OPENROUTER, "https://test.invalid", "test")
        val settings = AppSettings(transcribeEngine = TranscribeEngine.CLOUD, apiProfiles = listOf(profile),
            cloud = CloudTranscribeConfig(profile.id, "fixture", compressAudio = format == "m4a"))
        val uploads = mutableListOf<Int>()
        val engine = CloudTranscriptionEngine(context, settings) { _, _, chunk, _ ->
            assertEquals(format, chunk.extension)
            val uri = Uri.fromFile(chunk)
            suspend fun audible(second: Int): Boolean {
                val ms = second * 1_000L
                return AudioToPcm.decodeRange(context, uri, ms, ms + 2_000).any { abs(it) > 0.02f }
            }
            val start = when {
                audible(60) -> 0
                audible(35) -> 295
                audible(65) -> 595
                audible(70) -> 590
                else -> error("Missing reference audio in ${chunk.name}")
            }
            uploads += start
            if (interrupt && uploads.size == 2) throw IOException("Interrupted upload")
            val duration = checkNotNull(AudioToPcm.durationMs(context, uri)) / 1_000
            val detected = markers.filterKeys { it - start in 0 until duration && audible(it - start) }
            Transcript(detected.values.joinToString(" "), "en")
        }
        val source = Uri.fromFile(manager.copyInput(clip, id)).toString()
        manager.enqueue(id, source, false, "cloud-resume.wav", System.currentTimeMillis(),
            originalUri = clip.toString(), confirmedRoute = TranscriptionRoute.from(settings))
        assertEquals(id, manager.claimNext()?.id)
        val job = checkNotNull(manager.beginRun(id, engine.id, "OpenRouter · fixture（$format）"))
        try {
            val result = engine.transcribeStreaming(job.sourceUri, job.completedWindows, job.text, job.segments,
                job.language, onCheckpoint = { done, total, transcript ->
                    manager.checkpoint(id, done, total, transcript.text, transcript.detectedLanguage, transcript.segments)
                }).transcript
            manager.complete(id, result.text, result.detectedLanguage, result.segments)
        } catch (e: IOException) {
            if (!interrupt || uploads.size != 2) throw e
            manager.fail(id, e.toString())
        }
        return awaitStored(checkNotNull(manager.job(id))).single() to uploads
    }

    private suspend fun awaitStored(expected: TranscriptJob?): List<TranscriptJob> {
        val target = listOfNotNull(expected)
        var saved = store.load().filter { it.id == id }
        withTimeoutOrNull(10_000) {
            while (saved != target) {
                delay(50)
                saved = store.load().filter { it.id == id }
            }
        }
        assertEquals(target, saved)
        return saved
    }
}
