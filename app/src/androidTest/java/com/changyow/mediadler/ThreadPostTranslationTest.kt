package com.changyow.mediadler

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inspector.WindowInspector
import androidx.activity.compose.setContent
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.test.core.app.ActivityScenario
import androidx.test.filters.SdkSuppress
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import coil.annotation.ExperimentalCoilApi
import coil.imageLoader
import com.changyow.mediadler.core.model.ApiProfile
import com.changyow.mediadler.core.model.ApiProvider
import com.changyow.mediadler.core.model.PostAiConfig
import com.changyow.mediadler.data.post.PostEntry
import com.changyow.mediadler.data.post.PostMedia
import com.changyow.mediadler.data.post.PostMediaKind
import com.changyow.mediadler.data.post.SocialPost
import com.changyow.mediadler.data.post.threadPost
import com.changyow.mediadler.ui.picker.PostTranslationDialog
import com.changyow.mediadler.ui.theme.MediaDlerTheme
import java.io.IOException
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 29)
class ThreadPostTranslationTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val profile = ApiProfile("chosen", "測試", ApiProvider.OPENAI, "https://example.invalid", "fixture")
    private val config = PostAiConfig(profile.id, "fixture-model", "medium")
    private val first = "https://x.com/i/status/101"
    private val next = "https://x.com/i/status/102"
    private val last = "https://x.com/i/status/103"

    @Test fun repeatedSentencesStayWithTheirSourcesAcrossRetryAndOriginalToggle() = runBlocking<Unit> {
        assumeTrue(InstrumentationRegistry.getArguments().getString("disposablePostFixture") == "true")
        val steps = (1..30).map { "Step $it" }
        val post = threadPost(listOf(
            PostEntry("101", first, "Again.\nSkip.", "@sample"),
            PostEntry("102", next, "Again.", "@sample", replyTo = "101"),
            PostEntry("103", last, steps.joinToString("\n"), "@sample", replyTo = "102"),
        ))
        val inputs = CopyOnWriteArrayList<String>()
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.showTranslation(post) { input ->
                inputs.add(input)
                when (inputs.size) {
                    1 -> """[{"id":1,"text":"再來。"}]"""
                    2 -> throw IOException("斷線")
                    3 -> """[{"id":3,"text":"又一次。"}]"""
                    else -> {
                        val lines = (1..30).map { """{"id":${it + 3},"text":"第 ${it} 步"}""" }
                        """[${lines.joinToString()}]"""
                    }
                }
            }
            clickPostNode("Skip.")
            postNode("已選 32 / 33 段")
            check(inputs.isEmpty())
            clickPostNode("送出")
            postNode("補譯缺段")
            postNode("再來。")
            postNode("1 / 32 段")
            assertEquals("""{"1":"Again."}""", inputs.first())
            assertEquals("""{"3":"Again."}""", inputs[1])
            clickPostNode("補譯缺段")
            postNode("32 / 32 段")
            assertEquals(4, inputs.size)
            assertEquals(inputs[1], inputs[2])
            val third = Json.parseToJsonElement(inputs[3]).jsonObject.mapValues { it.value.jsonPrimitive.content }
            assertEquals(steps.mapIndexed { index, text -> (index + 4).toString() to text }.toMap(), third)
            instrumentation.uiAutomation.waitForIdle(250, 5_000)
            val sources = listOf("主貼", first, "第 2 則", next).map { sourceBounds(it) }
            val repeated = listOf("再來。", "又一次。").map { postNode(it).bounds() }
            check(repeated.first().top < sources[2].top)
            for (i in repeated.indices) {
                val start = maxOf(sources[2 * i].bottom, sources[2 * i + 1].bottom)
                instrumentation.awaitPostNode("Again. in entry $i") {
                    it.isVisibleToUser && it.text?.toString() == "Again." && it.bounds().top in start until repeated[i].top
                }
            }
            captureCollection("thread-translation")
            scenario.scrollToRow(15)
            suspend fun readPosition(compare: Boolean, toggle: Boolean): Float = scenario.awaitVisible { visible ->
                val button = visible.label(if (compare) "只看原文" else "顯示對照") ?: return@awaitVisible null
                val anchor = visible.label("Step 10") ?: return@awaitVisible null
                if ((visible.label("第 10 步") != null) != compare) return@awaitVisible null
                val top = anchor.boundsInWindow.top
                if (toggle) check(button.config[SemanticsActions.OnClick].action!!.invoke())
                top
            }
            val top = readPosition(compare = true, toggle = true)
            assertEquals(top, readPosition(compare = false, toggle = false))
            captureCollection("thread-original")
            assertEquals(top, readPosition(compare = false, toggle = true))
            assertEquals(top, readPosition(compare = true, toggle = false))
            captureCollection("thread-compare")
            assertEquals(4, inputs.size)
        }
    }

    @Test @OptIn(ExperimentalCoilApi::class)
    fun repeatedOcrLinesStayWithBothImagesWhenSecondEntryIsRetried() = runBlocking<Unit> {
        assumeTrue(InstrumentationRegistry.getArguments().getString("disposablePostFixture") == "true")
        val cache = checkNotNull(instrumentation.targetContext.imageLoader.diskCache)
        val images = List(2) { PostMedia("https://example.org/${UUID.randomUUID()}.png", PostMediaKind.IMAGE) }
        val post = threadPost(listOf(
            PostEntry("101", first, "Again.", "@sample", media = listOf(images.first())),
            PostEntry("102", next, "Again.\nSkip.", "@sample", replyTo = "101", media = listOf(images.last())),
            PostEntry("103", last, "Again.", "@sample", replyTo = "102"),
        ))
        val inputs = CopyOnWriteArrayList<String>()
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLACK; textSize = 144f }
        try {
            images.forEachIndexed { index, media ->
                val image = Bitmap.createBitmap(1280, 300, Bitmap.Config.ARGB_8888).apply {
                    eraseColor(Color.WHITE)
                    Canvas(this).drawText("Hello World", 50f + index * 250f, 218f, paint)
                }
                val editor = checkNotNull(cache.openEditor(media.url))
                editor.data.toFile().outputStream().use { check(image.compress(Bitmap.CompressFormat.PNG, 100, it)) }
                editor.commit()
                image.recycle()
            }
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                scenario.showTranslation(post) { input ->
                    inputs.add(input)
                    when (inputs.size) {
                        1 -> """[{"id":5,"text":"第一張的問候。"},{"id":1,"text":"再來。"}]"""
                        2 -> throw IOException("斷線")
                        3 -> """[{"id":6,"text":"第二張的問候。"},{"id":2,"text":"又一次。"}]"""
                        else -> """[{"id":4,"text":"再一次。"}]"""
                    }
                }
                clickPostNode("Skip.")
                clickPostNode("加入圖片文字")
                postNode("已選 5 / 6 段")
                check(inputs.isEmpty())
                clickPostNode("送出")
                postNode("補譯缺段")
                postNode("2 / 5 段")
                postNode("第一張的問候。")
                postNode("再來。")
                clickPostNode("補譯缺段")
                postNode("5 / 5 段")
                assertEquals(listOf(
                    """{"1":"Again.","5":"Hello World"}""",
                    """{"2":"Again.","6":"Hello World"}""",
                    """{"2":"Again.","6":"Hello World"}""",
                    """{"4":"Again."}""",
                ), inputs)
                instrumentation.uiAutomation.waitForIdle(250, 5_000)
                scenario.verifyImage(1, first, "再來。", "第一張的問候。")
                captureCollection("thread-ocr")
                scenario.scrollToRow(9)
                scenario.awaitVisible { visible ->
                    val source = visible.label(last)?.boundsInWindow ?: return@awaitVisible null
                    val text = visible.label("再一次。")?.boundsInWindow ?: return@awaitVisible null
                    val footer = visible.label("5 / 5 段")?.boundsInWindow ?: return@awaitVisible null
                    if (source.bottom < text.top && text.bottom < footer.top) Unit else null
                }
                scenario.verifyImage(2, next, "又一次。", "第二張的問候。")
                if (InstrumentationRegistry.getArguments().getString("collectionScreenshots") == "true") {
                    val rendered = CompletableDeferred<Unit>()
                    scenario.onActivity {
                        val window = WindowInspector.getGlobalWindowViews().first { it.hasWindowFocus() }
                        window.postOnAnimation { window.postOnAnimation { rendered.complete(Unit) } }
                    }
                    withTimeout(5_000) { rendered.await() }
                    captureCollection("thread-ocr-final")
                }
            }
        } finally {
            images.forEach { cache.remove(it.url) }
        }
    }

    private fun List<SemanticsNode>.label(label: String) = firstOrNull { item ->
        item.config.getOrNull(SemanticsProperties.Text)?.any { it.text == label } == true
    }

    private suspend fun <T : Any> ActivityScenario<MainActivity>.awaitVisible(
        inspect: (List<SemanticsNode>) -> T?,
    ): T = withTimeout(10_000) {
        var result: T? = null
        while (result == null) {
            onActivity { result = inspect(visiblePostNodes()) }
            if (result == null) delay(100)
        }
        checkNotNull(result)
    }

    private suspend fun ActivityScenario<MainActivity>.scrollToRow(index: Int) = awaitVisible { nodes ->
        val list = nodes.firstOrNull { it.config.contains(SemanticsActions.ScrollToIndex) } ?: return@awaitVisible null
        check(list.config[SemanticsActions.ScrollToIndex].action!!.invoke(index))
    }

    private fun ActivityScenario<MainActivity>.showTranslation(post: SocialPost, reply: (String) -> String) {
        onActivity { activity ->
            activity.setContent {
                MediaDlerTheme {
                    PostTranslationDialog(post, profile, config, generate = { selected, ai, input, _ ->
                        check(selected == profile && ai == config)
                        reply(input)
                    }, close = {})
                }
            }
        }
    }

    private suspend fun ActivityScenario<MainActivity>.verifyImage(
        number: Int, source: String, text: String, translation: String,
    ) = awaitVisible { visible ->
        val start = visible.label(source)?.boundsInWindow?.bottom ?: return@awaitVisible null
        val body = visible.label(text)?.boundsInWindow?.top ?: return@awaitVisible null
        val image = visible.firstOrNull { node ->
            node.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("圖片 $number 原圖") == true
        }?.boundsInWindow?.top ?: return@awaitVisible null
        val box = visible.label("圖片 $number · 第 1 框")?.boundsInWindow?.top ?: return@awaitVisible null
        val end = visible.label(translation)?.boundsInWindow?.top ?: return@awaitVisible null
        check(start < body && body < image && image < box && box < end)
        check(visible.any { item ->
            item.config.getOrNull(SemanticsProperties.Text)?.any { it.text == "Hello World" } == true &&
                item.boundsInWindow.top > box && item.boundsInWindow.top < end
        }) { "Missing Hello World in image $number" }
    }

    private suspend fun sourceBounds(label: String) = instrumentation.awaitPostNode(label) {
        it.isVisibleToUser && it.text?.contains(label) == true
    }.bounds()

    private fun AccessibilityNodeInfo.bounds() = Rect().also { getBoundsInScreen(it) }
}
