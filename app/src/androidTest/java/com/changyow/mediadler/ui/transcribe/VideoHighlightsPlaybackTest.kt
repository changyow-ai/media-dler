package com.changyow.mediadler.ui.transcribe

import android.app.Activity
import android.app.Instrumentation
import android.content.ClipboardManager
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.core.content.IntentCompat
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.changyow.mediadler.TranscribeActivity
import com.changyow.mediadler.core.transcribe.SubtitleVtt
import com.changyow.mediadler.core.transcribe.TranscriptSegment
import com.changyow.mediadler.data.post.completedTranscript
import com.changyow.mediadler.transcribe.TranscriptJob
import com.changyow.mediadler.transcribe.TranscriptStatus
import com.changyow.mediadler.ui.common.MediaPreviewDialog
import com.changyow.mediadler.ui.theme.MediaDlerTheme
import java.io.File
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class VideoHighlightsPlaybackTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val automation = instrumentation.uiAutomation

    @Test fun selectedHighlightsPlayBothVideosWithExportedCues() = runBlocking {
        val sources = mapOf(
            "garden" to listOf("今天去公園散步。", "花園裡有三朵玫瑰。", "最後回家吃晚餐。"),
            "ocean" to listOf("我們到了海邊。", "沙灘上有一隻螃蟹。", "傍晚坐火車回去。"),
        )
        val jobs = sources.map { (name, lines) ->
            val file = File(context.cacheDir, "asr-fixtures/$name.mp4")
            assumeTrue("Run scripts/make-short-videos.py and stage videos in cache/asr-fixtures", file.isFile)
            val vtt = """WEBVTT

                00:00:00.000 --> 00:00:04.000
                ${lines[0]}

                00:00:05.000 --> 00:00:09.000
                ${lines[1]}

                00:00:10.000 --> 00:00:14.000
                ${lines[2]}

            """.trimIndent()
            val job = TranscriptJob(
                id = name, sourceUri = Uri.fromFile(file).toString(), isUrl = false, label = name,
                status = TranscriptStatus.COMPLETED, text = lines.joinToString("\n"), segments = SubtitleVtt.parse(vtt),
            )
            Json.decodeFromString<TranscriptJob>(Json.encodeToString(job))
        }
        for (video in jobs) {
            val uri = Uri.parse(video.sourceUri)
            val post = "https://x.com/i/status/112233"
            val transcript = checkNotNull(jobs.completedTranscript(uri, post, uniqueVideo = false))
            check(transcript.id == video.id)
            val cues = SubtitleVtt.parse(SubtitleVtt.encode(transcript.segments))
            val job = transcript.copy(segments = cues)
            val points = videoHighlights(job) { input, _ ->
                check(sources.getValue(job.id).all { it in input })
                """[{"title":"抵達","paragraphs":[1]},{"title":"探索","paragraphs":[3,2]},{"title":"回程","paragraphs":[3]}]"""
            }
            ActivityScenario.launch<TranscribeActivity>(TranscribeActivity.intentFor(context, job.id)).use { scenario ->
                scenario.onActivity { activity ->
                    activity.setContent {
                        MediaDlerTheme {
                            TranscribeScreen(job, null, false, SummaryState.Ready(points), { _, _ -> error("unexpected request") }, {}, {}, {})
                        }
                    }
                }
                awaitNode("播放")
                listOf("抵達", "探索", "回程").forEachIndexed { index, title ->
                    tap(title)
                    awaitNode("暫停")
                    awaitNode(sources.getValue(job.id)[index])
                    val expected = index * 5
                    val first = awaitNode(" / 0:15").text.toString().substringBefore(" /").substringAfter(':').toInt()
                    check(first in expected..expected + 1) { "${job.id} $title expected $expected s, played $first s" }
                    val next = (first + 1).toString().padStart(2, '0')
                    awaitNode("0:$next / 0:15")
                    verifyFrame(job.id, index, sources.getValue(job.id)[index])
                    Log.i("VideoHighlightsTest", "${job.id} $title started=$first advanced=$next cue=$index")
                    tap("關閉影片")
                    awaitNode("播放")
                }
                verifyCopyShare(sources.getValue(job.id).joinToString(""))
            }
        }
    }

    private fun verifyFrame(video: String, index: Int, cue: String) {
        val deadline = SystemClock.uptimeMillis() + 1_700
        var attempt = 0
        do {
            val screen = checkNotNull(automation.takeScreenshot())
            val current = automation.rootInActiveWindow
            val clock = current?.findLabel(" / 0:15")?.text
            val showCue = current?.findLabel(cue) != null
            var green = 0
            var blue = 0
            for (y in 8..12) for (x in 8..12) {
                val color = screen.getPixel(screen.width * x / 20, screen.height * y / 20)
                val difference = Color.green(color) - Color.blue(color)
                if (difference > 50) green++
                if (difference < -50) blue++
            }
            val matches = if (video == "garden") green else blue
            val wrong = if (video == "garden") blue else green
            val report = "$video cue=$index clock=$clock subtitle=$showCue green=$green blue=$blue frame=$attempt"
            Log.i("VideoHighlightsTest", report)
            val destination = File(context.cacheDir, "highlights-$video-$index-$attempt.png")
            destination.outputStream().use { check(screen.compress(Bitmap.CompressFormat.PNG, 100, it)) }
            screen.recycle()
            check(wrong == 0 && showCue) { report }
            if (matches >= 20) return
            attempt++
            SystemClock.sleep(100)
        } while (SystemClock.uptimeMillis() < deadline)
        error("$video cue=$index never rendered its frame during the selected cue")
    }

    private fun verifyCopyShare(expected: String) {
        val outgoing = LinkedBlockingQueue<Intent>()
        val monitor = object : Instrumentation.ActivityMonitor() {
            override fun onStartActivity(intent: Intent): Instrumentation.ActivityResult? {
                if (intent.action != Intent.ACTION_CHOOSER) return null
                outgoing.add(intent)
                return Instrumentation.ActivityResult(Activity.RESULT_CANCELED, null)
            }
        }
        instrumentation.addMonitor(monitor)
        try {
            tap("分享")
            val chooser = checkNotNull(outgoing.poll(4, TimeUnit.SECONDS))
            val send = checkNotNull(IntentCompat.getParcelableExtra(chooser, Intent.EXTRA_INTENT, Intent::class.java))
            check(send.action == Intent.ACTION_SEND && send.getStringExtra(Intent.EXTRA_TEXT) == expected)
        } finally {
            instrumentation.removeMonitor(monitor)
        }
        tap("複製")
        instrumentation.waitForIdleSync()
        val clipboard = context.getSystemService(ClipboardManager::class.java)
        check(clipboard.primaryClip?.getItemAt(0)?.text?.toString() == expected)
        Log.i("VideoHighlightsTest", "Formatted copy + chooser text verified")
    }

    private fun tap(label: String) {
        val node = generateSequence(awaitNode(label)) { it.parent }.first { it.isClickable }
        check(node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) { "Cannot tap $label" }
    }
}

internal fun verifySpeechPlayback(uri: Uri, jobId: String, cues: List<TranscriptSegment>) {
    val instrumentation = InstrumentationRegistry.getInstrumentation()
    val context = instrumentation.targetContext
    val crossing = cues.single { requireNotNull(it.startMs) < 60_000 && requireNotNull(it.endMs) > 60_000 }
    val samples = listOf(0L to cues.first(), 57_600L to crossing, 63_400L to cues.last())
    for ((onset, cue) in samples) {
        val start = requireNotNull(cue.startMs)
        check(kotlin.math.abs(start - onset) < 500)
        ActivityScenario.launch<TranscribeActivity>(TranscribeActivity.intentFor(context, jobId)).use { scenario ->
            scenario.onActivity { activity ->
                activity.setContent {
                    MediaDlerTheme {
                        MediaPreviewDialog(uri, "window.mp4", true, start.toInt(), cues) { activity.finish() }
                    }
                }
            }
            awaitNode("暫停")
            awaitNode(cue.text)
            val clock = awaitNode(" / 1:08").text.toString().substringBefore(" /")
            val seconds = clock.substringBefore(':').toInt() * 60 + clock.substringAfter(':').toInt()
            check(seconds.toLong() in start / 1000..start / 1000 + 1)
            val next = if (cue == crossing) 60 else seconds + 1
            val advanced = "${next / 60}:${(next % 60).toString().padStart(2, '0')}"
            awaitNode("$advanced / 1:08")
            awaitNode(cue.text)
            instrumentation.sendStatus(0, Bundle().apply {
                putString("stream", "ASR_PLAY startMs=$start clock=$clock advanced=$advanced subtitle=${cue.text}\n")
            })
        }
    }
}

private fun awaitNode(label: String): AccessibilityNodeInfo {
    val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
    val limit = SystemClock.uptimeMillis() + 8_000
    while (SystemClock.uptimeMillis() < limit) {
        automation.rootInActiveWindow?.findLabel(label)?.let { return it }
        SystemClock.sleep(80)
    }
    error("Missing $label")
}

private fun AccessibilityNodeInfo.findLabel(label: String): AccessibilityNodeInfo? {
    if (text?.contains(label) == true || contentDescription?.contains(label) == true) return this
    for (index in 0 until childCount) {
        getChild(index)?.findLabel(label)?.let { return it }
    }
    return null
}
