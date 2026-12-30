package com.changyow.mediadler.transcribe

import android.net.Uri
import android.os.Bundle
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.changyow.mediadler.appContainer
import com.changyow.mediadler.core.model.TranscribeEngine
import com.changyow.mediadler.core.model.TranscribeLanguage
import com.changyow.mediadler.core.model.TranscribeModel
import com.changyow.mediadler.core.transcribe.FfmpegPcm
import com.changyow.mediadler.core.transcribe.SubtitleVtt
import com.changyow.mediadler.core.transcribe.TranscriptFormatter
import com.changyow.mediadler.ui.transcribe.verifySpeechPlayback
import java.io.File
import kotlin.math.abs
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ShortAudioDeviceTest {
    @Test
    fun transcribeFreshVideos() = runBlocking<Unit> {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("shortAudio") == "true")
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val container = context.appContainer
        val manager = container.transcriptionManager
        manager.awaitHydrated()
        check(manager.jobs.value.isEmpty()) { "Use a clean test installation" }
        val settings = container.settingsRepository.settings.first()
        check(settings.transcribeEngine == TranscribeEngine.ON_DEVICE)
        check(settings.transcribeModel == TranscribeModel.SENSE_VOICE)
        check(settings.transcribeLanguage == TranscribeLanguage.AUTO)
        check(container.sherpaModelManager.isDownloaded(SherpaModel.SENSE_VOICE))
        val directory = File(context.cacheDir, "asr-fixtures")
        val controls = setOf("silence.mp4", "video-only.mp4")
        val cases = listOf(
            "one.mp4", "cropped.mp4", "clean.mp4", "english.webm", "last.mp4",
            "first.mp4", "mixed.mp4", "quiet.mp4", "music.mp4", "garden.mp4",
            "ocean.mp4", "offset.mp4",
        ) + controls + "window.mp4"
        val selection = args.getString("clips")?.split(",") ?: cases
        require(selection.all { File(it).name == it && File(directory, it).isFile })
        val failures = mutableListOf<String>()
        for (name in selection) {
            if (name == "offset.mp4" && !verifyDelayedTrack(File(directory, name))) failures.add("$name PCM")
            val attempts = if (name in setOf("one.mp4", "last.mp4", "quiet.mp4", "english.webm")) 3 else 1
            repeat(attempts) { attempt ->
                val file = File.createTempFile("short-qa-", name, context.cacheDir)
                File(directory, name).copyTo(file, overwrite = true)
                val source = Uri.fromFile(file).toString()
                val id = TranscriptJob.idFor(source)
                check(manager.job(id) == null && container.transcriptStore.load().none { it.id == id })
                try {
                    manager.enqueue(id, source, false, name, System.currentTimeMillis())
                    TranscriptionService.start(context)
                    val result = withTimeout(180_000) {
                        manager.jobs.first { jobs -> jobs.any { it.id == id && it.isTerminal } }
                            .single { it.id == id }
                    }
                    val stored = withTimeoutOrNull(10_000) {
                        var current = container.transcriptStore.load().singleOrNull { it.id == id }
                        while (current != result) {
                            delay(50)
                            current = container.transcriptStore.load().singleOrNull { it.id == id }
                        }
                        current
                    } ?: error("$name: state=${result.status}, stored=${container.transcriptStore.load().find { it.id == id }?.status}")
                    val ok = if (name in controls) {
                        stored.status == TranscriptStatus.FAILED && stored.text.isBlank() && file.exists()
                    } else {
                        stored.status == TranscriptStatus.COMPLETED && stored.text.isNotBlank() &&
                            stored.completedWindows == (if (name == "window.mp4") 2 else 1)
                    }
                    val aligned = name != "offset.mp4" ||
                        stored.segments.firstOrNull()?.startMs?.let { it in 4_800L..5_400L } == true
                    val passed = ok && aligned && stored.engineId == "sherpa-onnx"
                    val report = JSONObject().put("clip", name).put("attempt", attempt + 1)
                        .put("id", id).put("status", stored.status.name).put("passed", passed)
                        .put("windows", stored.completedWindows).put("method", stored.method)
                        .put("text", stored.text).put("language", stored.language).put("error", stored.error)
                        .put("formatted", TranscriptFormatter.format(stored.text, stored.segments))
                        .put("cues", JSONArray(stored.segments.map { "${it.startMs}-${it.endMs} ${it.text}" }))
                    instrumentation.sendStatus(0, Bundle().apply { putString("stream", "ASR_FIXTURE=$report\n") })
                    if (!passed) failures.add("$name #${attempt + 1}")
                    if (passed && name == "window.mp4") {
                        verifyResume(container.streamingEngine(settings), Uri.fromFile(File(directory, name)), stored)
                        instrumentation.sendStatus(0, Bundle().apply {
                            putString("stream", "ASR_RESUME=matched timed=${stored.segments.count { it.startMs != null }}\n")
                        })
                    }
                } finally {
                    manager.cancel(id)
                    withTimeout(10_000) {
                        while (container.transcriptStore.load().any { it.id == id }) delay(50)
                    }
                    file.delete()
                }
            }
        }
        check(failures.isEmpty()) { "Unexpected ASR results: $failures" }
    }

    private suspend fun verifyDelayedTrack(clip: File): Boolean {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val stats = AudioToPcm.DecodeStats()
        val samples = AudioToPcm.decodeRange(context, Uri.fromFile(clip), 0, 60_000, stats)
        val first = samples.indexOfFirst { abs(it) > 0.02f }
        val pcm = File.createTempFile("short-qa-", ".pcm", context.cacheDir)
        val fallback = try {
            context.appContainer.engine.decodeAudioRange(clip, pcm, 0, 60_000)
            FfmpegPcm.read(pcm, 960_000).indexOfFirst { abs(it) > 0.02f }
        } finally {
            pcm.delete()
        }
        instrumentation.sendStatus(0, Bundle().apply {
            putString("stream", "DELAYED_TRACK firstSpeechMs=${first / 16.0} ffmpegMs=${fallback / 16.0} ${stats.summary()}\n")
        })
        return !stats.fallbackUsed && first / 16.0 in 4800.0..5400.0 && fallback / 16.0 in 4800.0..5400.0
    }

    private suspend fun verifyResume(engine: StreamingEngine, uri: Uri, stored: TranscriptJob) {
        val video = uri.toString()
        var stop = false
        val interrupted = engine.transcribeStreaming(video, isCancelled = { stop },
            onCheckpoint = { done, _, _ -> stop = done == 1 })
        check(interrupted.cancelled && interrupted.completedWindows == 1)
        val checkpoint = interrupted.transcript
        val resumed = engine.transcribeStreaming(video, startWindow = interrupted.completedWindows,
            priorText = checkpoint.text, priorSegments = checkpoint.segments,
            knownLanguage = checkpoint.detectedLanguage)
        check(!resumed.cancelled && resumed.completedWindows == 2)
        check(resumed.transcript.text == stored.text && resumed.transcript.segments == stored.segments)
        check(Regex("定期備份").findAll(stored.text).count() == 1)
        check("避免資料遺失" in stored.text)
        val cues = SubtitleVtt.parse(SubtitleVtt.encode(stored.segments))
        check(cues.map { Triple(it.startMs, it.endMs, it.text) } ==
            stored.segments.map { Triple(it.startMs, it.endMs, it.originalText ?: it.text) })
        if (InstrumentationRegistry.getArguments().getString("verifySpeechPlayback") == "true") {
            verifySpeechPlayback(uri, stored.id, cues)
        }
    }
}
