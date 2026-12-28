package com.changyow.mediadler

import androidx.activity.compose.setContent
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.state.ToggleableState
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import com.changyow.mediadler.core.model.VideoQuality
import com.changyow.mediadler.data.post.PostArticle
import com.changyow.mediadler.data.post.PostArticleBlock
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
