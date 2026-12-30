package com.changyow.mediadler

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.net.Uri
import androidx.core.content.IntentCompat
import androidx.core.content.FileProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.changyow.mediadler.data.post.PostArchiveMedia
import com.changyow.mediadler.data.post.PostArchiveStore
import com.changyow.mediadler.data.post.PostArticle
import com.changyow.mediadler.data.post.PostArticleBlock
import com.changyow.mediadler.data.post.PostEntry
import com.changyow.mediadler.data.post.PostMedia
import com.changyow.mediadler.data.post.PostMediaKind
import com.changyow.mediadler.data.post.PostQuote
import com.changyow.mediadler.data.post.threadPost
import java.io.File
import java.nio.file.Files
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SavedThreadImageTest {
    @Test fun shareRestoredAndStandaloneThreadsWithoutOriginalsOrPrivateNotes() = runBlocking<Unit> {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("disposablePostFixture") == "true")
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val store = context.appContainer.postArchives
        val colors = listOf(Color.rgb(24, 147, 159), Color.rgb(243, 149, 62), Color.rgb(94, 65, 184))
        val photos = colors.indices.map { PostMedia("https://example.invalid/$it", PostMediaKind.IMAGE) }
        val post = threadPost(listOf(
            PostEntry("101", "https://x.com/i/status/101", "沿海散步", "@海風", "2025-01-01T00:00:00Z",
                media = listOf(photos[0])),
            PostEntry("102", "https://x.com/i/status/102", "到燈塔了", "@海風", replyTo = "101",
                quote = PostQuote("https://x.com/i/status/99", "退潮時才能通行", "@旅人"),
                media = listOf(photos[1]),
                article = PostArticle("https://x.com/i/article/123", "  路線\n筆記  ", listOf(
                    PostArticleBlock.Text("沿著**海岸線**走 List&lt;String&gt;"), PostArticleBlock.Media(photos[2].url),
                )),
                articleMedia = listOf(photos[2])),
        ), interrupted = true)
        val outgoing = LinkedBlockingQueue<Intent>()
        val monitor = object : Instrumentation.ActivityMonitor() {
            override fun onStartActivity(intent: Intent): Instrumentation.ActivityResult? {
                if (intent.action != Intent.ACTION_CHOOSER) return null
                outgoing.add(intent)
                return Instrumentation.ActivityResult(Activity.RESULT_CANCELED, null)
            }
        }
        suspend fun share(intent: Intent, standalone: Boolean = false, preview: suspend () -> Unit): Bitmap {
            ActivityScenario.launch<PostMarkdownActivity>(intent).use {
                preview()
                postNode("看全圖")
                postNode("儲存長圖")
                check(outgoing.isEmpty())
                clickPostNode("分享長圖")
                val chooser = checkNotNull(outgoing.poll(10, TimeUnit.SECONDS))
                val send = checkNotNull(IntentCompat.getParcelableExtra(chooser, Intent.EXTRA_INTENT, Intent::class.java))
                assertEquals(Intent.ACTION_SEND, send.action)
                assertEquals("image/png", send.type)
                check(send.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
                check(send.flags and Intent.FLAG_GRANT_WRITE_URI_PERMISSION == 0 && !send.hasExtra(Intent.EXTRA_TEXT))
                val uri = checkNotNull(IntentCompat.getParcelableExtra(send, Intent.EXTRA_STREAM, Uri::class.java))
                val clip = checkNotNull(send.clipData)
                assertEquals(1, clip.itemCount)
                assertEquals(uri, clip.getItemAt(0).uri)
                val bytes = checkNotNull(context.contentResolver.openInputStream(uri)).use { it.readBytes() }
                if (!standalone && args.getString("collectionScreenshots") == "true") {
                    File(context.filesDir, "collection-saved-thread-output.png").writeBytes(bytes)
                }
                val options = BitmapFactory.Options()
                val bitmap = checkNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options))
                assertEquals("image/png", options.outMimeType)
                val bands = (0 until bitmap.height step 8).map { bitmap.getPixel(bitmap.width / 2, it) }
                assertEquals(if (standalone) colors.take(2) else colors, bands.filter { it in colors }.distinct())
                return bitmap
            }
        }

        val root = File(context.cacheDir, "post-shares").apply { mkdirs() }
        val directory = Files.createTempDirectory(root.toPath(), "saved-thread-").toFile()
        instrumentation.addMonitor(monitor)
        try {
            val fixture = PostArchiveStore(directory) { photo, folder, name, _ ->
                val image = Bitmap.createBitmap(400, 160, Bitmap.Config.ARGB_8888)
                image.eraseColor(colors[photos.indexOf(photo)])
                val file = File(folder, "$name.png")
                file.outputStream().use { check(image.compress(Bitmap.CompressFormat.PNG, 100, it)) }
                image.recycle()
                PostArchiveMedia("media/${file.name}", "image/png")
            }
            val archive = fixture.save(post)
            val zip = File(directory, "saved.zip")
            zip.outputStream().use { fixture.exportZip(archive.id, it) }
            assertTrue(zip.inputStream().use { store.importZip(it, context.cacheDir) })
            try {
                val clean = share(PostMarkdownActivity.intent(context, archive.id)) {
                    clickPostNode("分享")
                    postNode("分享貼文備份")
                    clickPostNode("分享長圖")
                }
                store.updateMetadata(archive.id) { it.copy(note = "私人備註，請勿公開", category = "私密分類") }
                val edited = share(PostMarkdownActivity.intent(context, archive.id)) {
                    postNode("分享")
                    clickPostNode("匯出")
                    postNode("匯出 ZIP")
                    clickPostNode("匯出長圖 PNG")
                }
                assertTrue(clean.sameAs(edited))
                clean.recycle()
                edited.recycle()
            } finally {
                check(store.delete(archive.id))
            }
            val markdown = checkNotNull(fixture.markdownFile(archive.id))
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.post-share", markdown)
            val open = Intent(context, OpenPostMarkdownActivity::class.java).setAction(Intent.ACTION_VIEW)
                .setDataAndType(uri, "text/markdown")
            share(open, standalone = true) { clickPostNode("分享長圖") }.recycle()
        } finally {
            instrumentation.removeMonitor(monitor)
            check(directory.deleteRecursively())
        }
    }
}
