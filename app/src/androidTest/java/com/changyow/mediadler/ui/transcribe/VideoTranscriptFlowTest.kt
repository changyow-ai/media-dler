package com.changyow.mediadler.ui.transcribe

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Rect
import android.net.Uri
import android.os.Bundle
import android.view.accessibility.AccessibilityNodeInfo
import androidx.core.content.FileProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.changyow.mediadler.MainActivity
import com.changyow.mediadler.PostMarkdownActivity
import com.changyow.mediadler.TranscribeActivity
import com.changyow.mediadler.appContainer
import com.changyow.mediadler.awaitPostNode
import com.changyow.mediadler.core.model.TranscribeEngine
import com.changyow.mediadler.core.model.TranscribeModel
import com.changyow.mediadler.core.transcribe.SubtitleVtt
import com.changyow.mediadler.data.post.PostArchive
import com.changyow.mediadler.data.post.PostArchiveMarkdown
import com.changyow.mediadler.data.post.PostArchiveMedia
import com.changyow.mediadler.transcribe.SherpaModel
import com.changyow.mediadler.transcribe.TranscriptJob
import com.changyow.mediadler.transcribe.TranscriptStatus
import java.io.File
import java.util.UUID
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class VideoTranscriptFlowTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val container = context.appContainer
    private val manager = container.transcriptionManager

    @Test fun archiveSelectionInferenceAndHistoryExport() = runBlocking<Unit> {
        assumeTrue(InstrumentationRegistry.getArguments().getString("disposablePostFixture") == "true")
        manager.awaitHydrated()
        check(manager.jobs.value.isEmpty() && !manager.hasPending())
        val settings = container.settingsRepository.settings.first()
        check(settings.postProfile == null && settings.transcribeEngine == TranscribeEngine.ON_DEVICE)
        check(settings.transcribeModel == TranscribeModel.SENSE_VOICE)
        check(container.sherpaModelManager.isDownloaded(SherpaModel.SENSE_VOICE))
        val id = UUID.randomUUID().toString()
        val directory = File(context.filesDir, "post-archives/$id")
        val archive = PostArchive(id, "https://x.com/i/status/123456", "散步與旅行", null, null,
            System.currentTimeMillis(), listOf(
                PostArchiveMedia("media/video-01.mp4", "video/mp4"),
                PostArchiveMedia("media/video-02.mp4", "video/mp4"),
            ), sourceVideoCount = 2)
        val created = mutableSetOf<String>()
        check(File(directory, "media").mkdirs())
        try {
            listOf("garden", "ocean").forEachIndexed { index, name ->
                File(context.cacheDir, "asr-fixtures/$name.mp4").copyTo(File(directory, archive.media[index].relativePath))
            }
            File(directory, "archive.json").writeText(Json.encodeToString(archive))
            File(directory, "post.md").outputStream().use { PostArchiveMarkdown.write(archive, directory, it) }
            val sources = archive.media.map { item ->
                Uri.fromFile(checkNotNull(container.postArchives.mediaFile(id, item.relativePath))).toString()
            }
            val garden = "garden-$id"
            val ocean = TranscriptJob.idFor(sources[1])
            created += garden
            created += ocean
            val cue = SubtitleVtt.parse("WEBVTT\n\n00:00:05.000 --> 00:00:09.000\n花園裡有三朵玫瑰。\n")
            manager.enqueue(garden, sources.first(), false, "影片 1", System.currentTimeMillis())
            check(manager.claimNext()?.id == garden)
            manager.complete(garden, cue.single().text, "zh", cue)
            manager.markSeen(garden)
            val original = checkNotNull(manager.job(garden))
            withTimeout(10_000) { container.transcriptStore.jobs.first { it.singleOrNull() == original } }
            ActivityScenario.launch<PostMarkdownActivity>(PostMarkdownActivity.intent(context, id)).use {
                screenshotAfter("播放影片 2", "archive")
                openResult({ selectVideo(1) }) {
                    awaitText("貼文整理")
                    tap("關閉")
                    awaitText("玫瑰")
                    check(manager.jobs.value.single() == original && !manager.hasPending())
                    report("Video 1 reused its existing transcript, no new job or request")
                }
                selectVideo(2)
                awaitText("SenseVoice")
                tap("取消")
                awaitText("播放影片 2")
                check(manager.jobs.value.single() == original)
                selectVideo(2)
                screenshotAfter("SenseVoice", "confirm")
                openResult({ tap("開始轉錄") }) {
                    val saved = withTimeout(180_000) {
                        container.transcriptStore.jobs.first { jobs -> jobs.any { it.id == ocean && it.isTerminal } }
                            .single { it.id == ocean }
                    }
                    check(saved.status == TranscriptStatus.COMPLETED && saved.completedWindows == 1)
                    check(saved.engineId == "sherpa-onnx" && saved.mediaUri == sources[1])
                    check("螃蟹" in saved.text && "玫瑰" !in saved.text)
                    check(saved.segments.any { "螃蟹" in it.text && it.startMs?.let { ms -> ms in 4500L..5500L } == true })
                    screenshotAfter("螃蟹", "result")
                    check(manager.job(garden) == original && manager.jobs.value.size == 2)
                    report("Video 2 completed after confirmation: ${saved.method}, timestamps=${saved.segments.map { it.startMs }}")
                }
            }
            val recorded = checkNotNull(manager.job(ocean))
            ActivityScenario.launch(MainActivity::class.java).use {
                tap("轉錄記錄")
                screenshotAfter("影片 2", "history")
                openResult({ tap("影片 2") }) {
                    awaitText("螃蟹")
                    tap("原文字幕")
                    screenshotAfter("匯出 WebVTT", "subtitles")
                    awaitText("螃蟹")
                    verifyExport(recorded)
                    check(manager.job(ocean) == recorded && manager.job(garden) == original)
                    check(!manager.hasPending() && manager.jobs.value.size == 2)
                }
            }
        } finally {
            created.forEach(manager::cancel)
            withTimeout(10_000) { container.transcriptStore.jobs.first { jobs -> jobs.none { it.id in created } } }
            directory.deleteRecursively()
            container.postArchives.list(refresh = true)
        }
    }

    private suspend fun verifyExport(job: TranscriptJob) {
        val folder = File(context.cacheDir, "post-shares").apply { mkdirs() }
        val destination = File.createTempFile("export-", ".vtt", folder)
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.post-share", destination)
        val monitor = object : Instrumentation.ActivityMonitor() {
            override fun onStartActivity(intent: Intent): Instrumentation.ActivityResult? {
                if (intent.action != Intent.ACTION_CREATE_DOCUMENT) return null
                check(intent.type == "text/vtt")
                return Instrumentation.ActivityResult(Activity.RESULT_OK, Intent().setData(uri))
            }
        }
        instrumentation.addMonitor(monitor)
        try {
            tap("匯出 WebVTT")
            withTimeout(8_000) { while (destination.length() == 0L) delay(100) }
            val exported = SubtitleVtt.parse(destination.readText())
            check(exported.map { Triple(it.startMs, it.endMs, it.text) } ==
                job.segments.map { Triple(it.startMs, it.endMs, it.originalText ?: it.text) })
            report("History reopened video 2, exported ${exported.size} matching original WebVTT cues via CreateDocument")
        } finally {
            instrumentation.removeMonitor(monitor)
            destination.delete()
        }
    }

    private suspend fun openResult(start: suspend () -> Unit, verify: suspend () -> Unit) {
        val monitor = instrumentation.addMonitor(TranscribeActivity::class.java.name, null, false)
        start()
        val activity = checkNotNull(instrumentation.waitForMonitorWithTimeout(monitor, 8_000))
        try {
            verify()
        } finally {
            instrumentation.runOnMainSync { activity.finish() }
        }
    }

    private suspend fun selectVideo(number: Int) {
        val anchor = awaitText("播放影片 $number")
        val center = Rect().apply { anchor.getBoundsInScreen(this) }.centerY()
        val action = instrumentation.awaitPostNode("看重點 $number") { node ->
            node.text?.toString() == "看重點" && Rect().apply { node.getBoundsInScreen(this) }.let {
                center in it.top..it.bottom
            } && generateSequence(node) { it.parent }.any { it.isClickable && it.isEnabled }
        }
        click(action)
    }

    private suspend fun awaitText(text: String) =
        instrumentation.awaitPostNode(text) { it.text?.contains(text) == true }

    private suspend fun tap(text: String) = click(instrumentation.awaitPostNode(text) { it.text?.toString() == text })

    private fun click(node: AccessibilityNodeInfo) {
        val target = generateSequence(node) { it.parent }.first { it.isClickable && it.isEnabled }
        check(target.performAction(AccessibilityNodeInfo.ACTION_CLICK))
    }

    private suspend fun screenshotAfter(label: String, name: String) {
        awaitText(label)
        delay(350)
        val screen = checkNotNull(instrumentation.uiAutomation.takeScreenshot())
        File(context.cacheDir, "video-flow-$name.png").outputStream().use {
            check(screen.compress(Bitmap.CompressFormat.PNG, 100, it))
        }
        screen.recycle()
    }

    private fun report(message: String) {
        instrumentation.sendStatus(0, Bundle().apply { putString("stream", "$message\n") })
    }
}
