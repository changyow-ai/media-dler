package com.changyow.mediadler.data.post

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.media.MediaMetadataRetriever
import android.view.accessibility.AccessibilityNodeInfo
import androidx.core.content.FileProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.changyow.mediadler.MainActivity
import com.changyow.mediadler.PostMarkdownActivity
import com.changyow.mediadler.appContainer
import com.changyow.mediadler.awaitPostNode
import com.changyow.mediadler.data.ytdlp.EngineState
import com.yausername.youtubedl_android.YoutubeDL
import java.io.File
import java.nio.file.Files
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PostZipRestoreTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val container = context.appContainer

    @Test
    fun restoreOriginal036ShareAfterRemovingTheZipAndReopeningTheLibrary() = runBlocking<Unit> {
        val fixture = InstrumentationRegistry.getArguments().getString("legacyPostZip")
        assumeTrue(fixture != null)
        val temp = Files.createTempDirectory(context.cacheDir.toPath(), "legacy-").toFile()
        try {
            val share = File(context.cacheDir, requireNotNull(fixture)).copyTo(File(temp, "share.zip"))
            val originals = ZipFile(share).use { source ->
                assertEquals(2, source.size())
                listOf("post.md", "article.md").map { name ->
                    val images = Files.createTempDirectory(temp.toPath(), "original-images-").toFile()
                    val input = source.getInputStream(checkNotNull(source.getEntry(name)))
                    readPostMarkdown(input, name, images) { null }
                }
            }
            val directory = File(temp, "library")
            val store = PostArchiveStore(directory, container.engine)
            assertTrue(share.inputStream().use { store.importZip(it, temp) })
            assertFalse(share.inputStream().use { store.importZip(it, temp) })
            check(share.delete())
            val reopened = PostArchiveStore(directory, container.engine)
            val saved = reopened.list().single()
            val post = saved.toDocument(reopened, container.postArchivePublisher)
            val article = saved.readArticle(reopened, container.postArchivePublisher, temp)
            assertTrue(post.sourceUrl != null && post.sourceUrl == originals[0].sourceUrl)
            assertTrue(post.text.isNotBlank() && post.text == originals[0].text)
            assertTrue(post.note?.lines()?.size == 2 && post.note == originals[0].note)
            assertTrue(post.articleTitle == article.title && article.title == originals[1].title)
            assertTrue(article.sourceUrl != null && article.sourceUrl == originals[1].sourceUrl)
            assertTrue(article.sections.filterIsInstance<PostMarkdownSection.Paragraph>() ==
                originals[1].sections.filterIsInstance<PostMarkdownSection.Paragraph>())
            for ((original, restored) in originals.zip(listOf(post, article))) {
                val file = File(checkNotNull(restored.attachments.single().uri?.path))
                val expected = File(checkNotNull(original.attachments.single().uri?.path))
                assertTrue(expected.readBytes().contentEquals(file.readBytes()))
                checkNotNull(BitmapFactory.decodeFile(file.path)).recycle()
            }
        } finally {
            check(temp.deleteRecursively())
        }
    }

    @Test
    fun legacyShareRequiresItsVideoAndPlaysOfflineWithoutTheZip() = runBlocking<Unit> {
        val temp = Files.createTempDirectory(context.cacheDir.toPath(), "legacy-video-").toFile()
        try {
            val directory = File(temp, "library")
            val store = PostArchiveStore(directory, container.engine)
            val clip = File(temp, "video.mp4")
            val share = File(temp, "share.zip")
            val path = "media/video-01.mp4"
            val markdown = "海邊\n\n來源：<https://x.com/i/status/543>\n\n[影片 1]($path)\n\n"
            fun writeShare() = ZipOutputStream(share.outputStream()).use { zip ->
                zip.putNextEntry(ZipEntry("post.md"))
                zip.write(markdown.toByteArray())
                if (clip.exists()) {
                    zip.putNextEntry(ZipEntry(path))
                    clip.inputStream().use { it.copyTo(zip) }
                }
            }
            suspend fun restore() = share.inputStream().use { store.importZip(it, temp) }
            createVideo(clip)
            writeShare()
            assertTrue(restore())
            assertFalse(restore())
            check(clip.delete())
            writeShare()
            val failure = runCatching { restore() }.exceptionOrNull()
            assertTrue(failure is IllegalArgumentException && failure.message.orEmpty().contains(path))
            check(share.delete())
            val reopened = PostArchiveStore(directory, container.engine)
            val post = reopened.list().single().toDocument(reopened, container.postArchivePublisher)
            assertEquals("海邊", post.text)
            val retriever = MediaMetadataRetriever()
            try {
                retriever.setDataSource(checkNotNull(post.attachments.single().uri?.path))
                assertEquals("yes", retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO))
                checkNotNull(retriever.getFrameAtTime(0)).recycle()
            } finally {
                retriever.release()
            }
        } finally {
            check(temp.deleteRecursively())
        }
    }

    @Test
    fun exportAndReimportFromTheLibraryWithDocumentPickerResults() = runBlocking<Unit> {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val folder = File(context.cacheDir, "post-shares").apply { mkdirs() }
        val zip = File.createTempFile("post-", ".zip", folder)
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.post-share", zip)
        val monitor = object : Instrumentation.ActivityMonitor() {
            override fun onStartActivity(intent: Intent): Instrumentation.ActivityResult? {
                if (intent.action != Intent.ACTION_CREATE_DOCUMENT && intent.action != Intent.ACTION_OPEN_DOCUMENT) return null
                return Instrumentation.ActivityResult(Activity.RESULT_OK, Intent().setData(uri))
            }
        }
        suspend fun node(label: String) = instrumentation.awaitPostNode(label) {
            it.text?.toString() == label || it.contentDescription?.toString() == label
        }
        suspend fun click(label: String) {
            val button = generateSequence(node(label)) { it.parent }.first { it.isClickable }
            check(button.performAction(AccessibilityNodeInfo.ACTION_CLICK))
        }
        val store = container.postArchives
        val archive = store.save(SocialPost("https://x.com/example/status/12468", "離線閱讀測試"))
        instrumentation.addMonitor(monitor)
        try {
            ActivityScenario.launch<PostMarkdownActivity>(PostMarkdownActivity.intent(context, archive.id)).use {
                node(archive.text)
                click("匯出")
                click("匯出 ZIP")
                node("已匯出備份")
            }
            check(store.delete(archive.id))
            val library = Intent(context, MainActivity::class.java).putExtra(MainActivity.EXTRA_OPEN_POST_ARCHIVES, true)
            ActivityScenario.launch<MainActivity>(library).use {
                click("貼文選項")
                click("匯入貼文 ZIP")
                node(archive.text)
                assertEquals(archive, store.load(archive.id))
                click("貼文選項")
                click("匯入貼文 ZIP")
                node("這份備份已在收藏中")
                assertEquals(1, store.list().count { it.id == archive.id })
            }
        } finally {
            instrumentation.removeMonitor(monitor)
            store.delete(archive.id)
            zip.delete()
        }
    }

    @Test
    fun offlineRestorePreservesContentAndDistinguishesCopiesById() = runBlocking<Unit> {
        val temp = Files.createTempDirectory(context.cacheDir.toPath(), "restore-").toFile()
        val source = File(temp, "originals")
        val originals = PostArchiveStore(source, container.engine)
        val store = container.postArchives
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val id = UUID.randomUUID().toString()
        val copyId = UUID.randomUUID().toString()
        val url = "https://x.com/example/status/${System.currentTimeMillis()}"
        try {
            val directory = File(source, id)
            check(File(directory, "media").mkdirs())
            val image = PostArchiveMedia("media/image-01.png", "image/png")
            val videoUrl = "https://example.org/video.mp4"
            val video = PostArchiveMedia("media/video-01.mp4", "video/mp4", videoFingerprint(videoUrl))
            val bitmap = Bitmap.createBitmap(96, 96, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.CYAN) }
            File(directory, image.relativePath).outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
            bitmap.recycle()
            createVideo(File(directory, video.relativePath))
            val article = PostArticle("https://x.com/i/article/123456", "小旅行", listOf(
                PostArticleBlock.Text("清晨的登山步道"), PostArticleBlock.Media(videoUrl),
            ))
            val post = PostArchive(id, url, "花蓮遊記", "旅人", "記得帶水", 123456789L, listOf(image, video),
                article = PostArchiveArticle(article.title, listOf(video.relativePath)), sourceVideoCount = 1)
            File(directory, "archive.json").writeText(Json.encodeToString(post))
            File(directory, "post.md").outputStream().use { PostArchiveMarkdown.write(post, directory, it) }
            File(directory, "article.md").outputStream().use {
                PostArchiveMarkdown.writeArticle(article, listOf(video), directory, it)
            }
            originals.save(SocialPost(url, "另存版本"), id = copyId)
            for (key in listOf(id, copyId)) {
                File(temp, "$key.zip").outputStream().use { originals.exportZip(key, it) }
            }
            check(source.deleteRecursively())
            suspend fun restore(key: String) = File(temp, "$key.zip").inputStream().use { store.importZip(it, temp) }
            assertTrue(restore(id))
            assertFalse(restore(id))
            assertTrue(restore(copyId))
            val saved = store.list(refresh = true).filter { it.sourceUrl == url }
            assertEquals(listOf(id, copyId).sorted(), saved.map { it.id }.sorted())
            val restored = saved.single { it.id == id }
            assertEquals(post, restored)
            assertEquals("另存版本", saved.single { it.id == copyId }.text)
            val main = restored.toDocument(store, container.postArchivePublisher)
            val png = checkNotNull(main.attachments.single().uri?.path)
            val decoded = checkNotNull(BitmapFactory.decodeFile(png))
            assertEquals(Color.CYAN, decoded.getPixel(0, 0))
            decoded.recycle()
            val linked = restored.readArticle(store, container.postArchivePublisher, temp)
            val retriever = MediaMetadataRetriever()
            try {
                retriever.setDataSource(checkNotNull(linked.attachments.single().uri?.path))
                assertEquals("yes", retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO))
                assertNotNull(retriever.getFrameAtTime(0))
            } finally {
                retriever.release()
            }
            val index = PostMediaIndex(context, scope, flowOf(emptyList()), File(temp, "index.db"))
            index.refresh(saved, null)
            val hits = index.hits(listOf("花蓮", "帶水", "登山步道")).first()
            assertEquals(setOf("archive-$id"), hits.keys)
            assertTrue(index.hits(listOf("登山步道")).first().getValue("archive-$id").article)
        } finally {
            scope.cancel()
            store.delete(id)
            store.delete(copyId)
            temp.deleteRecursively()
        }
    }

    private suspend fun createVideo(output: File) {
        check(container.engine.ensureInit() is EngineState.Ready)
        val packages = File(context.noBackupFilesDir, "${YoutubeDL.baseName}/packages")
        val ffmpeg = File(context.applicationInfo.nativeLibraryDir, "libffmpeg.so")
        val process = ProcessBuilder(ffmpeg.path, "-nostdin", "-v", "error", "-f", "lavfi",
            "-i", "color=c=green:s=160x90:r=12:d=1", "-c:v", "libx264", output.path).apply {
            environment()["LD_LIBRARY_PATH"] = listOf("python", "ffmpeg", "aria2c").joinToString(":") {
                File(packages, "$it/usr/lib").path
            }
        }.redirectErrorStream(true).start()
        val errors = process.inputStream.bufferedReader().use { it.readText() }
        check(process.waitFor() == 0) { errors }
    }
}
