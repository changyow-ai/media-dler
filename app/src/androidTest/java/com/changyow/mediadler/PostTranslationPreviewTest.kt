package com.changyow.mediadler

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.os.Bundle
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import coil.annotation.ExperimentalCoilApi
import coil.imageLoader
import com.changyow.mediadler.core.model.ApiProfile
import com.changyow.mediadler.core.model.ApiProvider
import com.changyow.mediadler.core.model.PostAiConfig
import com.changyow.mediadler.core.model.VideoQuality
import com.changyow.mediadler.data.post.PostArticle
import com.changyow.mediadler.data.post.PostArticleBlock
import com.changyow.mediadler.data.post.PostMedia
import com.changyow.mediadler.data.post.PostMediaKind
import com.changyow.mediadler.data.post.SocialPost
import com.changyow.mediadler.data.post.withMediaSelection
import com.changyow.mediadler.ui.picker.SocialPostShareSheet
import com.changyow.mediadler.ui.theme.MediaDlerTheme
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PostTranslationPreviewTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val profile = ApiProfile("translation", "翻譯測試", ApiProvider.OPENAI, "https://example.invalid", "fixture")
    private val config = PostAiConfig(profile.id, "fixture-model", "medium")
    private val longParagraph = (1..40).joinToString(" ") { "A coastal path follows cliff $it." }
    private val videos = listOf("first", "second").map { PostMedia("https://example.invalid/private/$it", PostMediaKind.VIDEO) }
    private val post = SocialPost(
        "https://x.com/i/status/123456789", "The tide is low.\n\nDo not send.", "Private author",
        videos,
        PostArticle("https://x.com/i/article/98765", "A walk by the sea", buildList {
            add(PostArticleBlock.Text("The tide is low."))
            add(PostArticleBlock.Media(videos.first().url))
            add(PostArticleBlock.Text("A heron steps out."))
            add(PostArticleBlock.Text(longParagraph))
            for (mile in 1..20) add(PostArticleBlock.Text("Mile $mile."))
        }),
    )

    @Test fun compareRetryAndCancelInTheSharePreview() = runBlocking<Unit> {
        assumeTrue(InstrumentationRegistry.getArguments().getString("disposablePostFixture") == "true")
        val settings = context.appContainer.settingsRepository
        val original = settings.settings.first()
        check(original.postProfile == null)
        val requests = AtomicInteger()
        val waiting = CompletableDeferred<Unit>()
        val cancelled = CompletableDeferred<Unit>()
        val saved = CompletableDeferred<Unit>()
        val downloaded = CompletableDeferred<Unit>()
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                scenario.onActivity { activity ->
                    activity.setContent {
                        MediaDlerTheme {
                            SocialPostShareSheet(
                                platform = "X", sharedUrl = post.sourceUrl,
                                loadQuality = { VideoQuality.BEST }, loadPost = { post },
                                onSaveLater = { _, _ -> error("Unexpected save") },
                                onBackup = { source, note, selection, _ ->
                                    check(note == "private note")
                                    check(source.withMediaSelection(selection).media == post.media.drop(1))
                                    saved.complete(Unit)
                                    null
                                },
                                onDownloadVideos = { source, _ ->
                                    check(source.media == post.media.drop(1))
                                    downloaded.complete(Unit)
                                    null
                                },
                                onDownload = {}, onTranscribe = {}, onClose = {},
                                generateText = { selected, ai, input, _ ->
                                    check(selected == profile && ai == config && "private" !in input.lowercase())
                                    val batch = Json.parseToJsonElement(input).jsonObject
                                    when (requests.incrementAndGet()) {
                                        1 -> {
                                            waiting.complete(Unit)
                                            try {
                                                awaitCancellation()
                                            } finally {
                                                cancelled.complete(Unit)
                                            }
                                        }
                                        2 -> {
                                            check("2" !in batch && batch.size == 25)
                                            check(batch.getValue("1") == batch.getValue("4"))
                                            check(batch.getValue("3").jsonPrimitive.content == "A walk by the sea")
                                            val lines = (7..26).map { """{"id":$it,"text":"海岸步道第 ${it - 6} 英里。"}""" }
                                            """[{"id":4,"text":"潮水退了。"},{"id":3,"text":"海邊漫步"},
                                                {"id":1,"text":"現在是低潮。"},{"id":99,"text":"不是原文"},
                                                {"id":6,"text":"一條海岸小徑沿著峭壁延伸。"},${lines.joinToString()}]"""
                                        }
                                        else -> {
                                            check(batch.keys == setOf("5"))
                                            """[{"id":5,"text":"一隻蒼鷺踱了出來。"}]"""
                                        }
                                    }
                                },
                            )
                        }
                    }
                }
                click("影片 1")
                node("媒體 · 已選 1 / 2")
                openTranslation()
                node("請在「設定 → API 管理 → 貼文整理」選擇 OpenAI 金鑰與文字模型。")
                click("關閉")
                node("媒體 · 已選 1 / 2")
                settings.update { it.copy(apiProfiles = it.apiProfiles + profile, postAi = config) }
                click("加入備註")
                enterText("private note")
                openTranslation()
                node("送出")
                check(requests.get() == 0)
                click("送出")
                withTimeout(5_000) { waiting.await() }
                node("0 / 26 段")
                click("取消")
                withTimeout(5_000) { cancelled.await() }
                node("只下載影片")
                openTranslation()
                click("Do not send.")
                node("已選 25 / 26 段")
                click("送出")
                node("補譯缺段")
                node("現在是低潮。")
                node("海邊漫步")
                node("潮水退了。")
                node("A heron steps out.")
                screenshot("partial")
                click("補譯缺段")
                node("一隻蒼鷺踱了出來。")
                node("25 / 25 段")
                screenshot("complete")
                val list = instrumentation.awaitPostNode("scroll") { it.isScrollable }
                check(list.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD))
                node("Mile 1.")
                val anchor = paragraphBounds()
                screenshot("scrolled")
                click("只看原文")
                node("顯示對照")
                screenshot("original")
                check(paragraphBounds() == anchor) { "原文位置 ${paragraphBounds()}，預期 $anchor" }
                click("顯示對照")
                node("只看原文")
                check(paragraphBounds() == anchor) { "對照位置 ${paragraphBounds()}，預期 $anchor" }
                check(requests.get() == 3)
                click("關閉")
                click("儲存貼文")
                withTimeout(5_000) { saved.await() }
                click("只下載影片")
                withTimeout(5_000) { downloaded.await() }
                click("更多操作")
                node("用 OpenAI 整理貼文")
            }
        } finally {
            settings.update { it.copy(apiProfiles = original.apiProfiles, postAi = original.postAi) }
        }
    }

    @Test fun askFromPreviewWithEvidenceAndHandleMissingAnswers() = runBlocking<Unit> {
        assumeTrue(InstrumentationRegistry.getArguments().getString("disposablePostFixture") == "true")
        val settings = context.appContainer.settingsRepository
        val original = settings.settings.first()
        check(original.postProfile == null)
        val requests = AtomicInteger()
        val waiting = CompletableDeferred<Unit>()
        val cancelled = CompletableDeferred<Unit>()
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                scenario.onActivity { activity ->
                    activity.setContent {
                        MediaDlerTheme {
                            SocialPostShareSheet(
                                platform = "X", sharedUrl = post.sourceUrl,
                                loadQuality = { VideoQuality.BEST }, loadPost = { post },
                                onSaveLater = { _, _ -> error("Unexpected save") },
                                onBackup = { _, _, _, _ -> error("Unexpected backup") },
                                onDownloadVideos = { _, _ -> error("Unexpected download") },
                                onDownload = {}, onTranscribe = {}, onClose = {},
                                generateText = { selected, ai, input, _ ->
                                    check(selected == profile && ai == config && "private" !in input.lowercase())
                                    check("https://" !in input)
                                    val request = Json.parseToJsonElement(input).jsonObject
                                    val paragraphs = request.getValue("paragraphs").jsonObject
                                    check(paragraphs.size == 26)
                                    check(paragraphs.getValue("1").jsonPrimitive.content == "The tide is low.")
                                    check(paragraphs.getValue("3").jsonPrimitive.content == "A walk by the sea")
                                    check(paragraphs.getValue("26").jsonPrimitive.content == "Mile 20.")
                                    val n = requests.incrementAndGet()
                                    check(request.getValue("question").jsonPrimitive.content == if (n < 4) "什麼鳥？" else "氣溫呢？")
                                    when (n) {
                                        1 -> try {
                                            waiting.complete(Unit)
                                            awaitCancellation()
                                        } finally {
                                            cancelled.complete(Unit)
                                        }
                                        2 -> """{"answer":"無效引用","paragraphs":[1,99]}"""
                                        3 -> """{"answer":"蒼鷺。","paragraphs":[5]}"""
                                        else -> """{"answer":null,"paragraphs":[]}"""
                                    }
                                },
                            )
                        }
                    }
                }
                click("更多操作")
                click("直接提問")
                node("請在「設定 → API 管理 → 貼文整理」選擇 OpenAI 金鑰與文字模型。")
                click("關閉")
                settings.update { it.copy(apiProfiles = it.apiProfiles + profile, postAi = config) }
                click("加入備註")
                enterText("private note")
                repeat(2) { attempt ->
                    click("更多操作")
                    click("直接提問")
                    node("送出")
                    enterText("什麼鳥？")
                    check(requests.get() == attempt)
                    click("送出")
                    if (attempt == 0) {
                        withTimeout(5_000) { waiting.await() }
                        click("取消")
                        withTimeout(5_000) { cancelled.await() }
                    }
                }
                node("無法將回答對應到原文段落")
                click("重試")
                node("蒼鷺。")
                node("原文第 5 段")
                node("A heron steps out.")
                screenshot("answer")
                click("再問一題")
                node("送出")
                enterText("氣溫呢？")
                click("送出")
                node("原文資訊不足，無法回答這個問題。")
                click("關閉")
                node("儲存貼文")
                check(requests.get() == 4)
            }
        } finally {
            settings.update { it.copy(apiProfiles = original.apiProfiles, postAi = original.postAi) }
        }
    }

    @Test fun postHighlightsOnlyCiteTheSelectedDiscussion() = runBlocking<Unit> {
        val calls = AtomicInteger()
        val waiting = CompletableDeferred<Unit>()
        val cancelled = CompletableDeferred<Unit>()
        withPreview(post, reply = { paragraphs ->
            check(paragraphs.size == 26 && paragraphs["1"] == paragraphs["4"])
            check(paragraphs.getValue("3").jsonPrimitive.content == "A walk by the sea")
            check(paragraphs.getValue("26").jsonPrimitive.content == "Mile 20.")
            when (calls.incrementAndGet()) {
                1 -> try {
                    waiting.complete(Unit)
                    awaitCancellation()
                } finally {
                    cancelled.complete(Unit)
                }
                2 -> """[{"title":"無效引用","paragraphs":[4,27]},{"title":" ","paragraphs":[1]},{"title":"缺段"}]"""
                else -> """[{"title":"現在是低潮。","paragraphs":[4]},{"title":"現在是低潮。","paragraphs":[1]}]"""
            }
        }) {
            click("影片 1")
            click("更多操作")
            click("貼文重點")
            node("請在「設定 → API 管理 → 貼文整理」選擇 OpenAI 金鑰與文字模型。")
            click("關閉")
            node("媒體 · 已選 1 / 2")
            enableProfile()
            click("加入備註")
            enterText("private note")
            repeat(2) { attempt ->
                click("更多操作")
                click("貼文重點")
                node("送出")
                check(calls.get() == attempt)
                click("送出")
                if (attempt == 0) {
                    withTimeout(5_000) { waiting.await() }
                    click("取消")
                    withTimeout(5_000) { cancelled.await() }
                    node("媒體 · 已選 1 / 2")
                }
            }
            node("沒有可對照原文的重點")
            click("重試")
            node("現在是低潮。")
            click("查看原文（2 段）")
            node("原文第 1 段")
            node("原文第 4 段")
            node("The tide is low.")
            screenshot("highlights")
            click("收合原文")
            click("關閉")
            node("媒體 · 已選 1 / 2")
            node("儲存貼文")
            click("更多操作")
            node("用 OpenAI 整理貼文")
            check(calls.get() == 3)
        }
    }

    @Test @OptIn(ExperimentalCoilApi::class)
    fun translateImageOnlyAndRepeatedImageTextInAMixedPost() = runBlocking<Unit> {
        assumeTrue(InstrumentationRegistry.getArguments().getString("disposablePostFixture") == "true")
        val cache = checkNotNull(context.imageLoader.diskCache)
        val images = List(3) { PostMedia("https://example.org/${UUID.randomUUID()}.png", PostMediaKind.IMAGE) }
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLACK; textSize = 144f }
        try {
            images.forEachIndexed { index, media ->
                val image = Bitmap.createBitmap(1280, 300, Bitmap.Config.ARGB_8888).apply {
                    eraseColor(Color.WHITE)
                    if (index < 2) Canvas(this).drawText("Hello World", 50f + index * 250f, 218f, paint)
                }
                val editor = checkNotNull(cache.openEditor(media.url))
                editor.data.toFile().outputStream().use { check(image.compress(Bitmap.CompressFormat.PNG, 100, it)) }
                editor.commit()
                image.recycle()
            }
            val calls = AtomicInteger()
            withPreview(SocialPost(post.sourceUrl, "", media = listOf(images[0], images[2])), reply = { batch ->
                check(batch.toString() == """{"1":"Hello World"}""")
                calls.incrementAndGet()
                """[{"id":1,"text":"你好，世界。"}]"""
            }) {
                enableProfile()
                openTranslation()
                node("圖片 1 原圖")
                node("圖片 2 原圖")
                node("未辨識到文字")
                node("Hello World")
                node("已選 1 / 1 段")
                check(calls.get() == 0)
                click("送出")
                node("你好，世界。")
                node("未辨識到文字")
                screenshot("image-only")
                click("關閉")
                node("媒體 · 已選 2 / 2")
            }
            withPreview(SocialPost(post.sourceUrl, "Skip this.", media = images.take(2)), reply = { batch ->
                if (calls.incrementAndGet() == 2) {
                    check(batch.toString() == """{"2":"Hello World","3":"Hello World"}""")
                    """[{"id":3,"text":"第二張圖的問候。"}]"""
                } else {
                    check(batch.toString() == """{"2":"Hello World"}""")
                    """[{"id":2,"text":"第一張圖的問候。"}]"""
                }
            }) {
                enableProfile()
                openTranslation()
                click("Skip this.")
                click("加入圖片文字")
                node("已選 2 / 3 段")
                node("圖片 1 · 第 1 框")
                node("圖片 2 · 第 1 框")
                screenshot("image-select")
                check(calls.get() == 1)
                click("送出")
                node("補譯缺段")
                node("第二張圖的問候。")
                node("圖片 1 原圖")
                click("補譯缺段")
                node("2 / 2 段")
                val positions = listOf("圖片 1 · 第 1 框", "第一張圖的問候。", "圖片 2 · 第 1 框", "第二張圖的問候。").map { label ->
                    val target = node(label)
                    Rect().apply { target.getBoundsInScreen(this) }.top
                }
                check(positions.zipWithNext().all { (a, b) -> a < b }) { positions }
                screenshot("image-compare")
                click("只看原文")
                node("顯示對照")
                node("圖片 2 原圖")
                click("顯示對照")
                node("第二張圖的問候。")
                check(calls.get() == 3)
                click("關閉")
                node("媒體 · 已選 2 / 2")
            }
        } finally {
            images.forEach { cache.remove(it.url) }
        }
    }

    private suspend fun enableProfile() {
        context.appContainer.settingsRepository.update { it.copy(apiProfiles = it.apiProfiles + profile, postAi = config) }
    }

    private suspend fun withPreview(sample: SocialPost, reply: suspend (JsonObject) -> String, test: suspend () -> Unit) {
        assumeTrue(InstrumentationRegistry.getArguments().getString("disposablePostFixture") == "true")
        val settings = context.appContainer.settingsRepository
        val original = settings.settings.first()
        check(original.postProfile == null)
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                scenario.onActivity { activity ->
                    activity.setContent {
                        MediaDlerTheme {
                            SocialPostShareSheet(
                                platform = "X", sharedUrl = sample.sourceUrl,
                                loadQuality = { VideoQuality.BEST }, loadPost = { sample },
                                onSaveLater = { _, _ -> error("Unexpected save") },
                                onBackup = { _, _, _, _ -> error("Unexpected backup") },
                                onDownloadVideos = { _, _ -> error("Unexpected download") },
                                onDownload = {}, onTranscribe = {}, onClose = {},
                                generateText = { selected, ai, input, _ ->
                                    check(selected == profile && ai == config)
                                    check("private" !in input.lowercase() && "https://" !in input)
                                    reply(Json.parseToJsonElement(input).jsonObject)
                                },
                            )
                        }
                    }
                }
                test()
            }
        } finally {
            settings.update { it.copy(apiProfiles = original.apiProfiles, postAi = original.postAi) }
        }
    }

    private suspend fun enterText(text: String) {
        val field = instrumentation.awaitPostNode("text field") { it.isEditable }
        check(field.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }))
        instrumentation.awaitPostNode("entered text") { it.isEditable && it.text?.contains(text) == true }
    }

    private suspend fun openTranslation() {
        click("更多操作")
        click("翻譯整篇")
    }

    private suspend fun paragraphBounds(): Rect {
        instrumentation.uiAutomation.waitForIdle(250, 5_000)
        val paragraph = node(longParagraph)
        check(paragraph.refresh())
        return Rect().apply { paragraph.getBoundsInScreen(this) }
    }

    private suspend fun node(label: String) = instrumentation.awaitPostNode(label) {
        it.text?.toString() == label || it.contentDescription?.toString() == label
    }

    private suspend fun click(label: String) {
        val target = generateSequence(node(label)) { it.parent }.first { it.isEnabled && it.isClickable }
        check(target.performAction(AccessibilityNodeInfo.ACTION_CLICK)) { "Cannot click $label" }
    }

    private suspend fun screenshot(name: String) {
        if (InstrumentationRegistry.getArguments().getString("translationScreenshots") != "true") return
        delay(350)
        val image = checkNotNull(instrumentation.uiAutomation.takeScreenshot())
        File(context.filesDir, "translation-$name.png").outputStream().use {
            check(image.compress(Bitmap.CompressFormat.PNG, 100, it))
        }
        image.recycle()
    }
}
