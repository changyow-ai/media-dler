package com.changyow.mediadler.data.post

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.net.Uri
import android.os.Bundle
import android.view.accessibility.AccessibilityNodeInfo
import androidx.core.content.FileProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.changyow.mediadler.MainActivity
import com.changyow.mediadler.PostMarkdownActivity
import com.changyow.mediadler.appContainer
import com.changyow.mediadler.awaitPostNode
import com.changyow.mediadler.core.transcribe.TranscriptSegment
import com.changyow.mediadler.data.semantic.E5Encoder
import com.changyow.mediadler.transcribe.TranscriptJob
import com.changyow.mediadler.transcribe.TranscriptStatus
import java.io.File
import java.nio.file.Files
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PostMediaIndexTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext

    @Test
    fun imagesAndCompletedVideos() = runBlocking {
        val id = UUID.randomUUID().toString()
        val directory = File(context.filesDir, "post-archives/$id")
        val media = File(directory, "media").apply { check(mkdirs()) }
        val temp = Files.createTempDirectory(File(context.cacheDir, "post-shares").apply { mkdirs() }.toPath(), "search-").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val source = "https://x.com/example/status/1901010111222333444"
            val files = listOf(
                PostArchiveMedia("media/image-01.png", "image/png"),
                PostArchiveMedia("media/image-02.png", "image/png"),
                PostArchiveMedia("media/video-01.mp4", "video/mp4"),
                PostArchiveMedia("media/video-02.mp4", "video/mp4", videoFingerprint("https://example.org/video-2.mp4")),
            )
            val archive = PostArchive(id, source, "臺北", "旅行社", null, 1L, files)
            writeImage(File(media, "image-01.png"), "")
            val image = File(media, "image-02.png")
            writeImage(image, "自由旅行")
            val first = File(media, "video-01.mp4").apply { createNewFile() }
            File(media, "video-02.mp4").createNewFile()
            val markdown = File(temp, "fixture.md")
            markdown.outputStream().use { PostArchiveMarkdown.write(archive.copy(media = files.take(2)), directory, it) }
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.post-share", markdown)
            val external = IndexedPostArchive(uri, uri, "fixture", archive.text, null, null, archive.author, null,
                source, 0L, false, null)
            val library = PostArchiveLibraryIndex(uri, listOf(external))
            val jobs = MutableStateFlow<List<TranscriptJob>>(emptyList())
            val database = File(temp, "ocr.db")
            val index = PostMediaIndex(context, scope, jobs, database)
            index.refresh(listOf(archive), library)
            val key = "archive-$id"
            val externalKey = "document-$uri"
            val hits = index.hits(listOf("自由旅行")).first()
            check(hits.keys == setOf(key, externalKey)) { "OCR hits: $hits" }
            check(hits.values.all { it.section == 1 && it.label == "圖片 2" && it.snippet.contains("自由旅行") })
            check(index.hits(listOf("旅行社", "自由旅行")).first() == hits)
            report("內部、外部內嵌圖各命中一次：${hits.getValue(key).label} ${hits.getValue(key).snippet}")
            val legacy = TranscriptJob("legacy", Uri.fromFile(first).toString(), false, "fixture",
                TranscriptStatus.COMPLETED, text = "瀑布步道")
            val shared = TranscriptJob("post", source, true, "fixture", TranscriptStatus.COMPLETED, text = "共同網址")
            val timed = TranscriptJob("second", "cache-file", false, "fixture", TranscriptStatus.RUNNING, text = "圓山茶館",
                originalUri = "video:${files.last().fingerprint}",
                segments = listOf(TranscriptSegment("two", "圓山茶館", 2350, 3120)))
            jobs.value = listOf(legacy, shared, timed)
            verifyBinding(archive, 0, legacy)
            val one = withTimeout(5_000) { index.hits(listOf("瀑布")).first { key in it }.getValue(key) }
            check(one.label == "影片 1 逐字稿" && one.startMs == null && one.section == 2)
            report("第一部影片依舊版檔案位置命中：${one.snippet}")
            check(index.hits(listOf("共同網址")).first().isEmpty())
            check(index.hits(listOf("圓山")).first().isEmpty())
            jobs.value = listOf(legacy, shared, timed.copy(status = TranscriptStatus.COMPLETED))
            verifyBinding(archive, 1, jobs.value.last())
            val two = withTimeout(5_000) { index.hits(listOf("圓山")).first { key in it }.getValue(key) }
            check(two.label.startsWith("影片 2 逐字稿") && two.startMs == 2350L && two.section == 3)
            report("${one.label} ${one.snippet} 無時間；${two.label} ${two.snippet} ${two.startMs} ms")
            jobs.value = listOf(shared)
            withTimeout(5_000) { index.hits(listOf("圓山")).first { it.isEmpty() } }
            for (originalCount in listOf(null, 2, 1)) {
                val subset = archive.copy(media = listOf(files.last()), sourceVideoCount = originalCount)
                index.refresh(listOf(subset), null)
                check((key in index.hits(listOf("共同網址")).first()) == (originalCount == 1))
                markdown.outputStream().use { PostArchiveMarkdown.write(subset, directory, it) }
                val parsed = readPostMarkdown(markdown.inputStream(), "fixture.md", null) { Uri.fromFile(File(media, it)) }
                check(parsed.uniqueVideo == (originalCount == 1))
                check(parsed.text == archive.text)
            }
            jobs.value = emptyList()
            markdown.outputStream().use { PostArchiveMarkdown.write(archive.copy(media = files.take(2)), directory, it) }
            check(image.delete())
            index.refresh(listOf(archive), library)
            check(index.hits(listOf("自由旅行")).first().keys == setOf(externalKey))
            writeImage(image, "海上日出")
            markdown.outputStream().use { PostArchiveMarkdown.write(archive.copy(media = files.take(2)), directory, it) }
            index.refresh(listOf(archive), library)
            check(index.hits(listOf("自由旅行")).first().isEmpty())
            check(index.hits(listOf("海上日出")).first().keys == setOf(key, externalKey))
            index.refresh(emptyList(), null)
            check(index.hits(listOf("海上日出")).first().isEmpty())
            report("無字圖片、跨欄、刪除、補件、同位置替換、重掃、移除、未完成、共用網址排除正常")
        } finally {
            scope.cancel()
            temp.deleteRecursively()
            directory.deleteRecursively()
        }
    }

    @Test
    fun openSecondImageAndTimedVideoFromSearch() = runBlocking {
        val arguments = InstrumentationRegistry.getArguments()
        assumeTrue(arguments.getString("disposablePostFixture") == "true")
        val archives = context.appContainer.postArchives
        val manager = context.appContainer.transcriptionManager
        manager.awaitHydrated()
        check(!manager.hasPending() && manager.jobs.value.none { !it.isTerminal })
        check(archives.list(refresh = true).isEmpty() && PostArchiveLibrary(context).selectedFolder() == null)
        val id = UUID.randomUUID().toString()
        val directory = File(context.filesDir, "post-archives/$id")
        val media = File(directory, "media").apply { check(mkdirs()) }
        val files = listOf(
            PostArchiveMedia("media/image-01.png", "image/png"),
            PostArchiveMedia("media/image-02.png", "image/png"),
            PostArchiveMedia("media/video-01.mp4", "video/mp4"),
            PostArchiveMedia("media/video-02.mp4", "video/mp4"),
        )
        val post = PostArchive(id, "https://x.com/i/status/123456", "How to self-host Google Photos alternatives",
            "海邊", null, System.currentTimeMillis(), files, sourceVideoCount = 2)
        try {
            writeImage(File(media, "image-01.png"), "")
            writeImage(File(media, "image-02.png"), "自由旅行")
            File(context.cacheDir, "asr-fixtures/garden.mp4").copyTo(File(media, "video-01.mp4"))
            val video = File(context.cacheDir, "asr-fixtures/ocean.mp4").copyTo(File(media, "video-02.mp4"))
            File(directory, "archive.json").writeText(Json.encodeToString(post))
            File(directory, "post.md").outputStream().use { PostArchiveMarkdown.write(post, directory, it) }
            archives.list(refresh = true)
            manager.enqueue(id, Uri.fromFile(video).toString(), false, "ocean", System.currentTimeMillis())
            check(manager.claimNext()?.id == id)
            val line = "沙灘上有一隻螃蟹。"
            manager.complete(id, line, "zh", listOf(TranscriptSegment("sand", line, 5_000, 9_000)))
            manager.markSeen(id)
            verifyBinding(checkNotNull(archives.load(id)), 1, checkNotNull(manager.job(id)))
            val library = Intent(context, MainActivity::class.java).putExtra(MainActivity.EXTRA_OPEN_POST_ARCHIVES, true)
            ActivityScenario.launch<MainActivity>(library).use {
                openMatch("自由旅行", "圖片 2 · 自由旅行") {
                    instrumentation.awaitPostNode("圖片 2") { it.text?.toString() == "圖片 2" }
                    instrumentation.awaitPostNode("放大圖片") { it.contentDescription?.toString() == "放大圖片" && it.isEnabled }
                    screenshot("image")
                }
                openMatch("螃蟹", "影片 2 逐字稿") {
                    instrumentation.awaitPostNode("暫停") { it.contentDescription?.toString() == "暫停" }
                    val clock = instrumentation.awaitPostNode("duration") { it.text?.contains(" / 0:15") == true }
                    val second = clock.text.toString().substringBefore(" /").substringAfter(':').toInt()
                    check(second in 5..7) { "Unexpected playhead ${clock.text}" }
                    screenshot("video")
                    report("影片 2 起播 ${clock.text}")
                }
                check(!manager.hasPending())
            }
        } finally {
            manager.cancel(id)
            check(archives.delete(id))
        }
    }

    @Test
    fun submittedSearchAppendsSemanticMatches() = runBlocking<Unit> {
        val arguments = InstrumentationRegistry.getArguments()
        assumeTrue(arguments.getString("disposablePostFixture") == "true" && arguments.getString("evaluateE5") == "true")
        check(E5Encoder.installed(context))
        val archives = context.appContainer.postArchives
        check(archives.list(refresh = true).isEmpty() && PostArchiveLibrary(context).selectedFolder() == null)
        val english = archives.save(SocialPost("https://x.com/i/status/123456", "How to self-host Google Photos alternatives"))
        val literal = archives.save(SocialPost("https://x.com/i/status/234567", "自架相簿實作筆記"))
        try {
            val library = Intent(context, MainActivity::class.java).putExtra(MainActivity.EXTRA_OPEN_POST_ARCHIVES, true)
            ActivityScenario.launch<MainActivity>(library).use {
                instrumentation.awaitPostNode("已儲存") { it.text?.contains(english.text) == true }
                val input = instrumentation.awaitPostNode("搜尋") { it.isEditable }
                check(input.performAction(AccessibilityNodeInfo.ACTION_CLICK))
                instrumentation.awaitPostNode("輸入焦點") { it.isEditable && it.isFocused }
                instrumentation.uiAutomation.waitForIdle(500, 5_000)
                query("自架相簿無此字")
                screenshot("empty")
                instrumentation.awaitPostNode("entered query") { it.isEditable && it.text?.contains("自架相簿無此字") == true }
                instrumentation.awaitPostNode("local only") { it.text?.contains("找不到符合搜尋的備份") == true }
                query("自架相簿")
                instrumentation.awaitPostNode("literal") { it.text?.contains(literal.text) == true }
                screenshot("keyword")
                val focused = instrumentation.awaitPostNode("輸入焦點") { it.isEditable && it.isFocused }
                if (focused.actionList.contains(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER)) {
                    check(focused.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id))
                } else {
                    instrumentation.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_ENTER)
                }
                screenshot("submitted")
                val result = instrumentation.awaitPostNode("semantic") { it.text?.contains("相關段落 · ${english.text}") == true }
                instrumentation.awaitPostNode("literal retained") { it.text?.contains(literal.text) == true }
                report("自架相簿 → ${result.text}")
                screenshot("semantic")
                openResult(result) {
                    instrumentation.awaitPostNode("相關原文") { it.text?.toString() == english.text }
                    screenshot("semantic-reader")
                }
                query("自架相簿無此字")
                instrumentation.awaitPostNode("clear stale matches") { it.text?.contains("找不到符合搜尋的備份") == true }
                query("")
                instrumentation.awaitPostNode("cleared") { it.text?.contains(english.text) == true }
                instrumentation.awaitPostNode("restored") { it.text?.contains(literal.text) == true }
                screenshot("cleared")
            }
        } finally {
            check(archives.delete(english.id))
            check(archives.delete(literal.id))
        }
    }

    private fun verifyBinding(archive: PostArchive, index: Int, job: TranscriptJob) {
        val container = context.appContainer
        val document = archive.toDocument(container.postArchives, container.postArchivePublisher)
        val item = document.attachments.filter { it.isVideo }[index]
        val uri = checkNotNull(item.uri) { "Missing file for ${item.label}" }
        val direct = uri.toString() == job.mediaUri
        val identity = item.fingerprint?.let { "video:$it" == job.mediaUri }
        val sameFile = if (job.mediaUri.startsWith("file:")) {
            Files.isSameFile(File(checkNotNull(uri.path)).toPath(), File(checkNotNull(Uri.parse(job.mediaUri).path)).toPath())
        } else false
        report("${item.label} direct=$direct sameFile=$sameFile fingerprint=$identity status=${job.status}")
        check(listOf(job).completedTranscript(uri, document.sourceUrl, document.uniqueVideo, item.fingerprint) == job)
    }

    private suspend fun query(text: String) {
        val input = instrumentation.awaitPostNode("搜尋") { it.isEditable }
        check(input.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }))
    }

    private suspend fun openMatch(query: String, match: String, verify: suspend () -> Unit) {
        query(query)
        val hit = instrumentation.awaitPostNode(match) { it.text?.contains(match) == true }
        screenshot("results-$query")
        openResult(hit, verify)
    }

    private suspend fun openResult(hit: AccessibilityNodeInfo, verify: suspend () -> Unit) {
        val target = generateSequence(hit) { it.parent }.first { it.isClickable }
        val reader = instrumentation.addMonitor(PostMarkdownActivity::class.java.name, null, false)
        check(target.performAction(AccessibilityNodeInfo.ACTION_CLICK))
        val activity = checkNotNull(instrumentation.waitForMonitorWithTimeout(reader, 5_000))
        try {
            verify()
        } finally {
            instrumentation.runOnMainSync { activity.finish() }
        }
    }

    private suspend fun screenshot(name: String) {
        delay(350)
        val screen = checkNotNull(instrumentation.uiAutomation.takeScreenshot())
        val out = File(context.cacheDir, "post-search-$name.png")
        out.outputStream().use { check(screen.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        screen.recycle()
    }

    private fun writeImage(file: File, text: String) {
        val bitmap = Bitmap.createBitmap(1000, 280, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(Color.WHITE)
        canvas.drawText(text, 80f, 207f, Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.BLACK
            textSize = 160f
        })
        file.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        bitmap.recycle()
    }

    private fun report(message: String) {
        instrumentation.sendStatus(0, Bundle().apply { putString("stream", "\n$message\n") })
    }
}
