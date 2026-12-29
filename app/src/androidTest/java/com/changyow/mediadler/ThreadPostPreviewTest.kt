package com.changyow.mediadler

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.net.Uri
import androidx.activity.compose.setContent
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.state.ToggleableState
import androidx.core.content.IntentCompat
import androidx.core.content.FileProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import coil.annotation.ExperimentalCoilApi
import coil.imageLoader
import com.changyow.mediadler.core.model.VideoQuality
import com.changyow.mediadler.data.post.PostArticle
import com.changyow.mediadler.data.post.PostArticleBlock
import com.changyow.mediadler.data.post.PostEntry
import com.changyow.mediadler.data.post.PostMedia
import com.changyow.mediadler.data.post.PostMediaKind
import com.changyow.mediadler.data.post.SocialPost
import com.changyow.mediadler.data.post.parseThreadsPost
import com.changyow.mediadler.data.post.parseXPost
import com.changyow.mediadler.data.post.postDateLabel
import com.changyow.mediadler.data.post.selectedAttachments
import com.changyow.mediadler.data.post.threadPost
import com.changyow.mediadler.ui.picker.SocialPostShareSheet
import com.changyow.mediadler.ui.theme.MediaDlerTheme
import java.io.File
import java.util.UUID
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 29)
class ThreadPostPreviewTest {
    @Test fun threadsPreviewShowsTheAuthorChain() = runBlocking {
        val source = "https://www.threads.com/@sample/post/Target"
        val page = """
            <script type="application/json">{"data":{"media":{
              "code":"Target","pk":"101","user":{"id":"7","username":"sample"},
              "caption":{"text":"First"},"taken_at":1704067200,
              "text_post_app_info":{"self_thread":{"posts":{"edges":[
                {"node":{"code":"Second","pk":"102","user":{"id":"7","username":"sample"},
                  "caption":{"text":"Next"},"text_post_app_info":{"reply_to_post_id":"101",
                    "share_info":{"quoted_post":{"code":"Quote","user":{"username":"speaker"},"caption":{"text":"Quoted"}}}}}},
                {"node":{"code":"Other","pk":"103","user":{"id":"8","username":"other"},
                  "caption":{"text":"Unrelated"},"text_post_app_info":{"reply_to_post_id":"101"}}}
              ]}}}
            }}}</script>
        """.trimIndent()
        val post = requireNotNull(parseThreadsPost(page, source)).post
        assertEquals(listOf("101", "102"), post.entries.map { it.id })
        assertEquals(null, post.entries.last().publishedAt)
        preview("Threads", post) {
            find("主貼")
            find("@sample")
            find("2024-01-01T00:00:00Z".postDateLabel())
            find(source)
            find("First")
            find("第 2 則 · 回覆主貼")
            find("https://www.threads.com/@sample/post/Second")
            find("Next")
            find("引用")
            find("@speaker")
            find("https://www.threads.com/@speaker/post/Quote")
            find("Quoted")
            captureCollection("thread-preview-quote")
        }
    }

    @Test fun xPreviewKeepsTheSameImageInEachPosition() = runBlocking {
        val source = "https://x.com/i/status/89101"
        val page = """
            <script type="application/json">{"items":[
              {"rest_id":"89101","legacy":{"full_text":"First","user_id_str":"7"}},
              {"display_type":"SelfThread","tweet_results":{"result":{
                "rest_id":"89102","legacy":{"full_text":"Next","user_id_str":"7","in_reply_to_status_id_str":"89101"}
              }}}
            ]}</script>
        """.trimIndent()
        val entries = requireNotNull(parseXPost(page, source, "89101")).toSocialPost().entries
        assertEquals(listOf("89101", "89102"), entries.map { it.id })
        val image = PostMedia("fixture:///same.png", PostMediaKind.IMAGE)
        val article = PostArticle("https://x.com/i/article/300", "Article", listOf(PostArticleBlock.Media(image.url)))
        val post = threadPost(listOf(
            entries.first().copy(media = listOf(image), article = article, articleMedia = listOf(image)),
            entries.last().copy(media = listOf(image)),
        ))
        preview("X", post) { saved ->
            find("First")
            find("主貼 · 圖片 1", ToggleableState.On, click = true)
            find("主貼 · 圖片 1", ToggleableState.Off)
            find("Article")
            find("主貼 · 文章圖片 1", ToggleableState.On)
            find("第 2 則 · 回覆主貼")
            find("https://x.com/i/status/89102")
            find("Next")
            find("第 2 則 · 圖片 1", ToggleableState.On)
            captureCollection("thread-preview-selection")
            find("儲存貼文", click = true)
            assertEquals(listOf(false, true, true), withTimeout(5_000L) { saved.await() })
        }
    }

    @Test @OptIn(ExperimentalCoilApi::class)
    fun longImageSharesOnlyTheSelectedPicturesAndOriginalThread() = runBlocking<Unit> {
        assumeTrue(InstrumentationRegistry.getArguments().getString("disposablePostFixture") == "true")
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val cache = checkNotNull(context.imageLoader.diskCache)
        val colors = listOf(Color.rgb(24, 147, 159), Color.MAGENTA, Color.rgb(243, 149, 62))
        val photos = colors.map { PostMedia("https://example.org/${UUID.randomUUID()}.png", PostMediaKind.IMAGE) }
        val source = "https://www.threads.com/@paper.colors/post/"
        val post = threadPost(listOf(
            PostEntry("101", source + "First", "第一張色票。\n雨後的湖水綠。", "@paper.colors",
                "2026-01-01T06:26:00Z", media = photos.take(2)),
            PostEntry("102", source + "Second", "第二張色票。\n午後的橘子汽水。", "@paper.colors",
                "2026-01-01T06:31:00Z", replyTo = "101", media = photos.takeLast(1)),
            PostEntry("103", source + "Last", "試印筆記\n\n先印湖水綠。\n等紙乾了，\n再印橘色。\n最後一行也要保留。", "@paper.colors",
                replyTo = "102"),
        ))
        val outgoing = LinkedBlockingQueue<Intent>()
        val folder = File(context.cacheDir, "post-shares").apply { mkdirs() }
        val saved = File.createTempFile("export-", ".png", folder)
        val monitor = object : Instrumentation.ActivityMonitor() {
            override fun onStartActivity(intent: Intent): Instrumentation.ActivityResult? {
                if (intent.action == Intent.ACTION_CREATE_DOCUMENT) {
                    assertEquals("image/png", intent.type)
                    val uri = FileProvider.getUriForFile(context, "${context.packageName}.post-share", saved)
                    return Instrumentation.ActivityResult(Activity.RESULT_OK, Intent().setData(uri))
                }
                if (intent.action != Intent.ACTION_CHOOSER) return null
                outgoing.add(intent)
                return Instrumentation.ActivityResult(Activity.RESULT_CANCELED, null)
            }
        }
        suspend fun share(label: String): Bitmap {
            clickPostNode("更多操作")
            clickPostNode("串文轉長圖")
            postNode("看全圖")
            captureCollection("thread-long-$label")
            clickPostNode("看全圖")
            postNode("閱讀大小")
            captureCollection("thread-long-$label-fit")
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
            if (label == "first") {
                clickPostNode("儲存長圖")
                withTimeout(8_000) { while (saved.length() != bytes.size.toLong()) delay(100) }
                check(saved.readBytes().contentEquals(bytes))
            }
            if (InstrumentationRegistry.getArguments().getString("collectionScreenshots") == "true") {
                File(context.filesDir, "collection-thread-long-$label-output.png").writeBytes(bytes)
            }
            val options = BitmapFactory.Options()
            val result = checkNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options))
            assertEquals("image/png", options.outMimeType)
            return result
        }
        instrumentation.addMonitor(monitor)
        try {
            photos.forEachIndexed { index, photo ->
                val image = Bitmap.createBitmap(720, 860, Bitmap.Config.ARGB_8888).apply { eraseColor(colors[index]) }
                val editor = checkNotNull(cache.openEditor(photo.url))
                editor.data.toFile().outputStream().use { check(image.compress(Bitmap.CompressFormat.PNG, 100, it)) }
                editor.commit()
                image.recycle()
            }
            preview("Threads", post) {
                find("主貼 · 圖片 2", ToggleableState.On, click = true)
                find("主貼 · 圖片 2", ToggleableState.Off)
                val first = share("first")
                val bands = (0 until first.height step 8).map { first.getPixel(first.width / 2, it) }
                assertEquals(listOf(colors.first(), colors.last()), bands.filter { it in colors }.distinct())
                clickPostNode("關閉")
                find(source + "Last")
                clickPostNode("加入備註")
                enterPostText("私人備註，請勿公開")
                val last = share("last")
                check(first.sameAs(last)) { "Changing the scroll position or private note changed the shared image" }
                first.recycle()
                last.recycle()
            }
        } finally {
            instrumentation.removeMonitor(monitor)
            saved.delete()
            photos.forEach { cache.remove(it.url) }
        }
    }

    private suspend fun preview(
        platform: String,
        post: SocialPost,
        verify: suspend ActivityScenario<MainActivity>.(CompletableDeferred<List<Boolean>>) -> Unit,
    ) {
        assumeTrue(InstrumentationRegistry.getArguments().getString("disposablePostFixture") == "true")
        val saved = CompletableDeferred<List<Boolean>>()
        ActivityScenario.launch(MainActivity::class.java).use { scene ->
            scene.onActivity { activity ->
                activity.setContent {
                    MediaDlerTheme {
                        SocialPostShareSheet(
                            platform = platform,
                            sharedUrl = post.sourceUrl,
                            loadQuality = { VideoQuality.BEST },
                            loadPost = { post },
                            onSaveLater = { _, _ -> error("Unexpected temporary save") },
                            onBackup = { preview, _, selection, _ ->
                                saved.complete(preview.selectedAttachments(selection))
                                null
                            },
                            onDownloadVideos = { _, _ -> error("Unexpected download") },
                            onDownload = {}, onTranscribe = {}, onClose = {},
                        )
                    }
                }
            }
            scene.verify(saved)
        }
    }

    private suspend fun ActivityScenario<MainActivity>.find(label: String, state: ToggleableState? = null, click: Boolean = false) {
        repeat(100) {
            var found = false
            onActivity {
                val nodes = visiblePostNodes()
                val target = nodes.firstOrNull { node ->
                    node.config.getOrNull(SemanticsProperties.Text)?.any { it.text == label } == true
                }
                if (target != null) {
                    if (state != null && target.config[SemanticsProperties.ToggleableState] != state) return@onActivity
                    if (click) check(target.config[SemanticsActions.OnClick].action!!.invoke())
                    found = true
                } else {
                    val list = nodes.firstOrNull { it.config.contains(SemanticsActions.ScrollBy) } ?: return@onActivity
                    list.config[SemanticsActions.ScrollBy].action!!.invoke(0f, list.boundsInWindow.height / 3)
                }
            }
            if (found) return
            delay(100)
        }
        error("Missing $label ($state)")
    }
}
