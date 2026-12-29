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
import com.changyow.mediadler.core.model.ApiProfile
import com.changyow.mediadler.core.model.ApiProvider
import com.changyow.mediadler.core.model.PostAiConfig
import com.changyow.mediadler.core.model.VideoQuality
import com.changyow.mediadler.data.post.PostArticle
import com.changyow.mediadler.data.post.PostArticleBlock
import com.changyow.mediadler.data.post.PostEntry
import com.changyow.mediadler.data.post.PostMedia
import com.changyow.mediadler.data.post.PostMediaKind
import com.changyow.mediadler.data.post.PostQuote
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
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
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
    fun longImageSharesSelectedPicturesWithOriginalOrTranslatedText() = runBlocking<Unit> {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("disposablePostFixture") == "true")
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val settings = context.appContainer.settingsRepository
        val original = settings.settings.first()
        check(original.postProfile == null)
        val profile = ApiProfile("long-image", "長圖測試", ApiProvider.OPENAI, "https://example.invalid", "fixture")
        val config = PostAiConfig(profile.id, "fixture-model", "medium")
        val requests = CopyOnWriteArrayList<String>()
        val cache = checkNotNull(context.imageLoader.diskCache)
        val colors = listOf(Color.rgb(24, 147, 159), Color.MAGENTA, Color.rgb(243, 149, 62))
        val photos = colors.map { PostMedia("https://example.org/${UUID.randomUUID()}.png", PostMediaKind.IMAGE) }
        val source = "https://www.threads.com/@paper.colors/post/"
        val post = threadPost(listOf(
            PostEntry("101", source + "First", "First swatch.\nLet it dry.", "@paper.colors",
                "2026-01-01T06:26:00Z", media = photos.take(2)),
            PostEntry("102", source + "Second", "Let it dry.", "@paper.colors",
                "2026-01-01T06:31:00Z", replyTo = "101", media = photos.takeLast(1),
                quote = PostQuote("https://www.threads.com/@press/post/Quote", "Orange soda.", "@press")),
            PostEntry("103", source + "Last", "Final print.", "@paper.colors", replyTo = "102",
                article = PostArticle("https://x.com/i/article/300", "Printing notes",
                    listOf(PostArticleBlock.Text("Keep the **last line**.")))),
        ))
        val outgoing = LinkedBlockingQueue<Intent>()
        val openChooser = AtomicBoolean()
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
                if (openChooser.getAndSet(false)) return null
                return Instrumentation.ActivityResult(Activity.RESULT_CANCELED, null)
            }
        }
        suspend fun share(label: String, deliver: Boolean = false): Bitmap {
            postNode("看全圖")
            captureCollection("thread-long-$label")
            clickPostNode("看全圖")
            postNode("閱讀大小")
            captureCollection("thread-long-$label-fit")
            val external = deliver && args.getString("pngReceiver") == "true"
            openChooser.set(external)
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
            if (external) {
                clickPostNode("PNG Check 11")
                instrumentation.awaitPostNode("PNG OK") {
                    it.packageName == "com.changyow.pngcheck11" && it.text?.startsWith("PNG OK") == true
                }
                postNode("分享長圖")
            }
            if (label == "first" || label == "translated") {
                clickPostNode("儲存長圖")
                withTimeout(8_000) { while (saved.length() != bytes.size.toLong()) delay(100) }
                check(saved.readBytes().contentEquals(bytes))
            }
            if (args.getString("collectionScreenshots") == "true") {
                File(context.filesDir, "collection-thread-long-$label-output.png").writeBytes(bytes)
            }
            val options = BitmapFactory.Options()
            val result = checkNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options))
            assertEquals("image/png", options.outMimeType)
            val bands = (0 until result.height step 8).map { result.getPixel(result.width / 2, it) }
            assertEquals(listOf(colors.first(), colors.last()), bands.filter { it in colors }.distinct())
            clickPostNode("閱讀大小")
            postNode("看全圖")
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
            preview("Threads", post, generateText = { selected, ai, input, _ ->
                check(selected == profile && ai == config)
                requests.add(input)
                when (requests.size) {
                    1 -> """[{"id":2,"text":"讓湖水綠自然風乾。"},{"id":1,"text":"第一張色票。"}]"""
                    2 -> """[{"id":3,"text":"讓橘色自然風乾。"}]"""
                    3 -> """[{"id":5,"text":"最後一次試印。"},{"id":6,"text":"印刷筆記"},
                        {"id":7,"text":"排版時請保留最後一行，務必確認換行後的每一個字都能完整讀取，直到這段文字的末尾。"}]"""
                    4 -> """[{"id":4,"text":"橘子汽水。"}]"""
                    else -> error("已完成的段落再次送出")
                }
            }) {
                find("主貼 · 圖片 2", ToggleableState.On, click = true)
                find("主貼 · 圖片 2", ToggleableState.Off)
                clickPostNode("更多操作")
                clickPostNode("串文轉長圖")
                val first = share("first")
                clickPostNode("繁中")
                instrumentation.awaitPostNode("API 管理") { it.text?.contains("API 管理") == true }
                captureCollection("thread-long-missing-profile")
                clickPostNode("關閉")
                postNode("看全圖")
                clickPostNode("關閉")
                settings.update { it.copy(apiProfiles = it.apiProfiles + profile, postAi = config) }
                find(source + "Last")
                clickPostNode("加入備註")
                enterPostText("私人備註，請勿公開")
                clickPostNode("更多操作")
                clickPostNode("串文轉長圖")
                val last = share("last", deliver = true)
                check(first.sameAs(last)) { "Changing the scroll position or private note changed the shared image" }
                last.recycle()
                clickPostNode("繁中")
                postNode("送出")
                captureCollection("thread-long-confirm")
                clickPostNode("取消")
                postNode("看全圖")
                clickPostNode("繁中")
                postNode("送出")
                check(requests.isEmpty())
                clickPostNode("送出")
                postNode("重試")
                captureCollection("thread-long-retry")
                clickPostNode("重試")
                val translated = share("translated", deliver = true)
                check(translated.height > first.height)
                clickPostNode("原文")
                postNode("PNG · ${first.width} × ${first.height}")
                val back = share("original-again")
                check(first.sameAs(back))
                first.recycle()
                back.recycle()
                clickPostNode("繁中")
                postNode("PNG · ${translated.width} × ${translated.height}")
                val repeated = share("translated-again")
                check(translated.sameAs(repeated))
                translated.recycle()
                repeated.recycle()
                assertEquals(listOf(
                    """{"1":"First swatch.","2":"Let it dry."}""",
                    """{"3":"Let it dry.","4":"Orange soda."}""",
                    """{"5":"Final print.","6":"Printing notes","7":"Keep the last line."}""",
                    """{"4":"Orange soda."}""",
                ), requests)
            }
        } finally {
            instrumentation.removeMonitor(monitor)
            saved.delete()
            photos.forEach { cache.remove(it.url) }
            settings.update { it.copy(apiProfiles = original.apiProfiles, postAi = original.postAi) }
        }
    }

    private suspend fun preview(
        platform: String,
        post: SocialPost,
        generateText: suspend (ApiProfile, PostAiConfig, String, String) -> String = { _, _, _, _ -> error("Unexpected API call") },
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
                            generateText = generateText,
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
