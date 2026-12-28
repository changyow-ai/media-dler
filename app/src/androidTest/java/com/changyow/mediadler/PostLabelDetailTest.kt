package com.changyow.mediadler

import androidx.activity.compose.setContent
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.changyow.mediadler.core.model.ApiProfile
import com.changyow.mediadler.core.model.ApiProvider
import com.changyow.mediadler.core.model.PostAiConfig
import com.changyow.mediadler.data.post.PostLabels
import com.changyow.mediadler.data.post.PostMarkdownDocument
import com.changyow.mediadler.data.post.PostMetadata
import com.changyow.mediadler.data.post.SocialPost
import com.changyow.mediadler.ui.post.EditPostButton
import com.changyow.mediadler.ui.theme.MediaDlerTheme
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PostLabelDetailTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val container = context.appContainer

    @Test
    fun validateAndReopenEachEdit() = runBlocking<Unit> {
        assumeTrue(InstrumentationRegistry.getArguments().getString("disposablePostFixture") == "true")
        val store = container.postArchives
        val post = store.save(SocialPost("https://x.com/i/status/8727401", "京都紅葉見頃"), "私人筆記")
        val intent = PostMarkdownActivity.intent(context, post.id)
        try {
            val initial = PostLabels("秋日", listOf("日本", "旅遊"))
            container.postEdits.save(post.id, PostMetadata(post.note, "行程", initial))
            ActivityScenario.launch<PostMarkdownActivity>(intent).use {
                clickPostNode("編輯備註與分類")
                val long = "京都".repeat(8)
                enterPostText(long) { it.text?.contains("秋日") == true }
                clickPostNode("儲存")
                postNode("短標題請勿超過 15 個字")
                assertEquals(initial, store.load(post.id)?.labels)
                enterPostText("京都賞楓") { it.text?.contains(long) == true }
                clickPostNode("儲存")
                postNode("京都賞楓")
            }
            val edited = initial.copy(shortTitle = "京都賞楓", titleEdited = true)
            assertEquals(edited, store.load(post.id)?.labels)
            ActivityScenario.launch<PostMarkdownActivity>(intent).use {
                postNode("京都賞楓")
                postNode("#日本  #旅遊")
                clickPostNode("編輯備註與分類")
                enterPostText("京都、京都") { it.text?.contains("日本") == true }
                clickPostNode("儲存")
                postNode("請輸入 2～5 個不同的繁中標籤")
                enterPostText("京都,楓葉") { it.text?.contains("京都、京都") == true }
                captureCollection("label-edit")
                clickPostNode("儲存")
                postNode("#京都  #楓葉")
            }
            assertEquals(edited.copy(tags = listOf("京都", "楓葉"), tagsEdited = true), store.load(post.id)?.labels)
            ActivityScenario.launch<PostMarkdownActivity>(intent).use {
                postNode("京都賞楓")
                postNode("#京都  #楓葉")
                postNode("私人筆記")
                postNode("行程")
                captureCollection("label-reader")
            }
        } finally {
            store.delete(post.id)
        }
    }

    @Test
    fun noteDraftKeepsConcurrentLabelsAndCategoryAfterRecreation() = runBlocking<Unit> {
        assumeTrue(InstrumentationRegistry.getArguments().getString("disposablePostFixture") == "true")
        val store = container.postArchives
        val post = store.save(SocialPost("https://x.com/i/status/8727402", "京都紅葉見頃"), "原始備註")
        val labels = PostLabels("京都賞楓", listOf("京都", "楓葉"))
        try {
            ActivityScenario.launch<PostMarkdownActivity>(PostMarkdownActivity.intent(context, post.id)).use { scenario ->
                clickPostNode("編輯備註與分類")
                enterPostText("更新備註") { it.text?.contains("原始備註") == true }
                container.postEdits.save(post.id, PostMetadata(post.note, "行程", labels))
                scenario.recreate()
                instrumentation.awaitPostNode("備註草稿") { it.isEditable && it.text?.contains("更新備註") == true }
                clickPostNode("儲存")
                postNode("更新備註")
                postNode("行程")
                postNode("京都賞楓")
                postNode("#京都  #楓葉")
            }
            assertEquals(labels, store.load(post.id)?.labels)
        } finally {
            store.delete(post.id)
        }
    }

    @Test
    fun confirmCancelAndSaveOnlyRequestedSuggestion() = runBlocking<Unit> {
        assumeTrue(InstrumentationRegistry.getArguments().getString("disposablePostFixture") == "true")
        val settings = container.settingsRepository
        val original = settings.settings.first()
        check(original.postProfile == null)
        val profile = ApiProfile("labels", "標籤測試", ApiProvider.OPENAI, "https://example.invalid", "fixture")
        val config = PostAiConfig(profile.id, "fixture-model", "medium")
        val requests = AtomicInteger()
        val cancelled = CompletableDeferred<Unit>()
        val saved = CompletableDeferred<PostMetadata>()
        val document = PostMarkdownDocument("貼文備份", "京都賞楓", uniqueVideo = false, labels = PostLabels(tagsEdited = true))
        try {
            settings.update { it.copy(apiProfiles = it.apiProfiles + profile, postAi = config) }
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                scenario.onActivity { activity ->
                    activity.setContent {
                        MediaDlerTheme {
                            EditPostButton(document, suggest = { request ->
                                if (requests.incrementAndGet() == 1) {
                                    try {
                                        awaitCancellation()
                                    } finally {
                                        cancelled.complete(Unit)
                                    }
                                }
                                assertFalse(request.needsTitle)
                                assertTrue(request.needsTags)
                                PostLabels(tags = listOf("京都", "楓葉"))
                            }) { updated, _ -> saved.complete(updated) }
                        }
                    }
                }
                clickPostNode("編輯備註與分類")
                clickPostNode("自動補標")
                postNode("送出")
                captureCollection("label-confirm")
                assertEquals(0, requests.get())
                clickPostNode("送出")
                postNode("產生中…")
                clickPostNode("取消")
                withTimeout(5000) { cancelled.await() }
                clickPostNode("編輯備註與分類")
                clickPostNode("自動補標")
                clickPostNode("短標題")
                clickPostNode("送出")
                instrumentation.awaitPostNode("建議標籤") { it.isEditable && it.text?.contains("京都、楓葉") == true }
                assertFalse(saved.isCompleted)
                clickPostNode("儲存")
                assertEquals(PostLabels(tags = listOf("京都", "楓葉")), withTimeout(5000) { saved.await() }.labels)
                assertEquals(2, requests.get())
            }
        } finally {
            settings.update { it.copy(apiProfiles = original.apiProfiles, postAi = original.postAi) }
        }
    }
}
