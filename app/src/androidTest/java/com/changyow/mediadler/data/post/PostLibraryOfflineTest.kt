package com.changyow.mediadler.data.post

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.net.ConnectivityManager
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import com.changyow.mediadler.PostMarkdownActivity
import com.changyow.mediadler.appContainer
import com.changyow.mediadler.awaitPostNode
import com.changyow.mediadler.captureCollection
import com.changyow.mediadler.clickPostNode
import com.changyow.mediadler.data.ytdlp.createVideoFixture
import com.changyow.mediadler.postNode
import com.changyow.mediadler.visiblePostNodes
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipFile
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 29)
class PostLibraryOfflineTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val container = context.appContainer
    private val store = container.postArchives
    private val publisher = container.postArchivePublisher

    @Test fun readAndPlayEachVersionAfterRemovingTheSourceAndZip() = runBlocking<Unit> {
        assumeTrue(InstrumentationRegistry.getArguments().getString("disposablePostFixture") == "true")
        val network = checkNotNull(context.getSystemService(ConnectivityManager::class.java))
        assertNull(network.activeNetwork)
        assertTrue(store.list(refresh = true).isEmpty())
        assertTrue(publisher.locations().isEmpty())
        val temp = Files.createTempDirectory(context.cacheDir.toPath(), "library-offline-").toFile()
        val url = "https://x.com/i/status/801"
        val root = PostEntry("901", "https://x.com/i/status/901", "沿著溪谷往上走")
        val reply = PostEntry("902", "https://x.com/i/status/902", "到觀景臺了", replyTo = root.id,
            quote = PostQuote("https://x.com/i/status/899", "過橋後左轉", "@山友"))
        try {
            val previous = File(temp, "previous")
            val old = PostArchiveStore(previous, container.engine).save(SocialPost(url, "步道尚未開放"))
            val clip = File(temp, "trail.mp4")
            createVideoFixture(clip, seconds = 15)
            val local = File(temp, "local")
            val originals = PostArchiveStore(local) { item, directory, name, _ ->
                if (item.kind == PostMediaKind.VIDEO) {
                    clip.copyTo(File(directory, "$name.mp4"))
                    PostArchiveMedia("media/$name.mp4", "video/mp4", videoFingerprint(item.url))
                } else {
                    val bitmap = Bitmap.createBitmap(320, 96, Bitmap.Config.ARGB_8888)
                    bitmap.eraseColor(Color.CYAN)
                    File(directory, "$name.png").outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
                    bitmap.recycle()
                    PostArchiveMedia("media/$name.png", "image/png")
                }
            }
            val image = PostMedia("https://example.invalid/river.png", PostMediaKind.IMAGE)
            val video = PostMedia("https://example.invalid/trail.mp4", PostMediaKind.VIDEO)
            val trail = (1..100).joinToString("\n\n") { "路標 $it 旁有一座涼亭，可以停下來看山谷的景色。" }
            val article = PostArticle("https://x.com/i/article/802", "溪谷步道指南", listOf(
                PostArticleBlock.Text("從河畔出發"), PostArticleBlock.Media(image.url),
                PostArticleBlock.Media(video.url), PostArticleBlock.Text(trail),
            ))
            val post = SocialPost(url, "春天的溪谷", media = listOf(image, video), article = article)
            val current = originals.save(post, "帶望遠鏡", id = old.id)
            assertNull(current.mediaWarning)
            val labels = PostLabels("山林散步", listOf("旅行", "登山"), titleEdited = true, tagsEdited = true)
            originals.updateMetadata(old.id) { it.copy(category = "週末行程", labels = labels) }
            val source = checkNotNull(originals.load(old.id))
            val thread = originals.save(threadPost(listOf(root, reply)))
            val identical = File(temp, "identical")
            val edited = File(temp, "edited")
            check(File(local, old.id).copyRecursively(identical))
            check(identical.copyRecursively(File(edited, old.id)))
            val other = PostArchiveStore(edited, container.engine)
            other.updateMetadata(old.id) { it.copy(note = "記得帶水") }
            val external = listOf(
                PostArchiveZip.Source(source, identical, "相同副本"),
                PostArchiveZip.Source(checkNotNull(other.load(old.id)), File(edited, old.id), "不同備註"),
                PostArchiveZip.Source(old, File(previous, old.id), "舊版"),
            )
            val backup = File(temp, "library.zip")
            backup.outputStream().use { originals.exportLibrary(it, external) }
            for (directory in listOf(previous, local, identical, edited, clip)) check(directory.deleteRecursively())
            assertNull(network.activeNetwork)
            ZipFile(backup).use { zip ->
                val manifest = PostArchiveZip.openBackup(zip)
                assertTrue(manifest.unreadable.isEmpty())
                assertEquals(4, manifest.items.size)
                val versions = manifest.items.filter { it.originalId == old.id }.map { it.version }
                assertEquals(2, versions.count { it == "${old.id}/${current.createdAt}" })
                assertEquals(1, versions.count { it == "${old.id}/${old.createdAt}" })
                for (item in manifest.items) assertTrue(store.restoreItem(manifest, item, temp) { true })
                for (item in manifest.items) assertFalse(store.restoreItem(manifest, item, temp) { error("Duplicate") })
            }
            check(temp.deleteRecursively())
            val restored = store.list(refresh = true)
            assertEquals(4, restored.size)
            assertEquals(thread, restored.single { it.id == thread.id })
            ActivityScenario.launch<PostMarkdownActivity>(PostMarkdownActivity.intent(context, thread.id)).use {
                postNode(root.text)
                postNode("第 2 則 · 回覆主貼")
                postNode(reply.text)
                postNode("過橋後左轉")
                captureCollection("offline-thread")
            }
            val copies = restored.filter { (it.originalId ?: it.id) == old.id }
            val previousCopy = copies.single { it.createdAt == old.createdAt }
            assertEquals(old.text, previousCopy.text)
            ActivityScenario.launch<PostMarkdownActivity>(PostMarkdownActivity.intent(context, previousCopy.id)).use {
                postNode(old.text)
            }
            for (note in listOf("帶望遠鏡", "記得帶水")) {
                val copy = copies.single { it.note == note }
                assertEquals(current.createdAt, copy.createdAt)
                assertEquals(url, copy.sourceUrl)
                assertEquals(labels, copy.labels)
                assertEquals("週末行程", copy.category)
                verifyArticle(copy, trail, if (note == "帶望遠鏡") "original" else "edited")
            }
            assertTrue(publisher.locations().isEmpty())
            assertNull(network.activeNetwork)
        } finally {
            temp.deleteRecursively()
            for (archive in store.list(refresh = true)) {
                if (archive.sourceUrl == url || archive.sourceUrl == root.sourceUrl) check(store.delete(archive.id))
            }
        }
    }

    private suspend fun verifyArticle(copy: PostArchive, trail: String, suffix: String) {
        val images = Files.createTempDirectory(context.cacheDir.toPath(), "offline-images-").toFile()
        try {
            val article = copy.readArticle(store, publisher, images)
            assertEquals("https://x.com/i/article/802", article.sourceUrl)
            assertEquals(PostMarkdownSection.Paragraph(trail), article.sections.last())
            val image = article.attachments.single { !it.isVideo }
            val bitmap = checkNotNull(BitmapFactory.decodeFile(checkNotNull(image.uri?.path)))
            assertEquals(Color.CYAN, bitmap.getPixel(0, 0))
            bitmap.recycle()
        } finally {
            check(images.deleteRecursively())
        }
        ActivityScenario.launch<PostMarkdownActivity>(PostMarkdownActivity.intent(context, copy.id)).use { scenario ->
            postNode("山林散步")
            postNode("#旅行  #登山")
            postNode("春天的溪谷")
            postNode("週末行程")
            postNode(checkNotNull(copy.note))
            captureCollection("offline-post-$suffix")
            clickPostNode("X 文章：溪谷步道指南")
            postNode("從河畔出發")
            postNode("圖片 1")
            postNode("播放影片 1")
            captureCollection("offline-article-$suffix")
            clickPostNode("播放影片 1")
            postNode("暫停")
            val clock = instrumentation.awaitPostNode("restored video duration") { it.text?.endsWith(" / 0:15") == true }
            val start = clock.text.toString().substringBefore(" /").substringAfter(':').toInt()
            instrumentation.awaitPostNode("advancing video position") {
                val time = it.text?.toString() ?: return@awaitPostNode false
                time.endsWith(" / 0:15") && time.substringBefore(" /").substringAfter(':').toInt() >= start + 2
            }
            suspend fun control(label: String, click: Boolean) = withTimeout(10_000) {
                var found = false
                while (!found) {
                    scenario.onActivity {
                        val button = visiblePostNodes().firstOrNull { node ->
                            node.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(label) == true
                        } ?: return@onActivity
                        if (click) check(button.config[SemanticsActions.OnClick].action!!.invoke())
                        found = true
                    }
                    if (!found) delay(100)
                }
            }
            control("暫停", click = true)
            control("播放", click = false)
            captureCollection("offline-video-$suffix")
        }
    }
}
