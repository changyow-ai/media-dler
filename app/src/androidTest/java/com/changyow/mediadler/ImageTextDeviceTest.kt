package com.changyow.mediadler

import android.content.ClipboardManager
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.media.ExifInterface
import android.os.Bundle
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.EditText
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.TextLayoutResult
import androidx.core.content.FileProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import coil.annotation.ExperimentalCoilApi
import coil.imageLoader
import com.changyow.mediadler.data.post.PostExtractor
import com.changyow.mediadler.data.post.PostMedia
import com.changyow.mediadler.data.post.PostMediaKind
import com.changyow.mediadler.data.post.SocialPost
import com.changyow.mediadler.data.post.SocialPostPlatform
import com.changyow.mediadler.data.recognizeImageText
import java.io.File
import java.nio.file.Files
import java.util.UUID
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ImageTextDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLACK }

    @Test
    @OptIn(ExperimentalCoilApi::class)
    fun copyFromSharedImageAndPostPreview() = runBlocking<Unit> {
        assumeTrue(InstrumentationRegistry.getArguments().getString("disposablePostFixture") == "true")
        suspend fun checkedColumns(road: String): Bitmap {
            val sample = image(1400, 640) {
                paint.textSize = 96f
                drawText("自由旅行的第一天", 310f, 145f, paint)
                drawText("自由旅行", 60f, 340f, paint)
                drawText("海上日出", 60f, 535f, paint)
                drawText(road, 840f, 340f, paint)
                drawText("城市公園", 840f, 535f, paint)
            }
            val lines = recognizeImageText(sample)
            report("跨欄標題與閱讀順序，右欄首行原圖「$road」 $lines")
            check(lines.size == 5 && lines.first().bounds.contains(700, 110))
            lines.drop(1).forEachIndexed { index, line ->
                val x = if (index < 2) 250 else 1030
                val y = if (index % 2 == 0) 305 else 500
                check(line.bounds.contains(x, y)) { line }
            }
            return sample
        }
        checkedColumns("高速公路").recycle()
        val sample = checkedColumns("高山公路")
        val fixture = File(context.cacheDir, "ocr-fixture.png")
        fixture.outputStream().use { check(sample.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        val expected = listOf("自由旅行的第一天", "自由旅行", "海上日出", "高山公路", "城市公園")
        val source = "https://x.com/example/status/1901010111222333444"
        val url = "https://example.org/${UUID.randomUUID()}.png"
        val post = SocialPost(source, "取字測試", media = listOf(PostMedia(url, PostMediaKind.IMAGE)))
        val cache = checkNotNull(context.imageLoader.diskCache)
        val extractors = context.appContainer.postExtractors as MutableMap<SocialPostPlatform, PostExtractor>
        val original = extractors.getValue(SocialPostPlatform.X)
        try {
            share(sample) { copy("share", expected) }
            val editor = checkNotNull(cache.openEditor(url))
            fixture.copyTo(editor.data.toFile(), overwrite = true)
            editor.commit()
            extractors[SocialPostPlatform.X] = PostExtractor { post }
            ActivityScenario.launch<ShareReceiverActivity>(ShareReceiverActivity.forLink(context, source)).use {
                click("取字")
                copy("preview", expected)
                click("關閉")
                node("媒體 · 已選 1 / 1")
            }
        } finally {
            extractors[SocialPostPlatform.X] = original
            cache.remove(url)
            sample.recycle()
        }
    }

    @Test
    fun orientationAndEmptyImage() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("disposablePostFixture") == "true")
        val image = image(1000, 280) {
            paint.textSize = 160f
            drawText("自由旅行", 80f, 207f, paint)
        }
        val side = Bitmap.createBitmap(image, 0, 0, image.width, image.height, Matrix().apply { setRotate(-90f) }, true)
        share(side, rotated = true) { copy("rotated", listOf("自由旅行")) }
        side.recycle()
        image.eraseColor(Color.WHITE)
        share(image) {
            node("未辨識到文字")
            node("原圖")
            screenshot("empty")
        }
        image.recycle()
    }

    @Test
    @SdkSuppress(minSdkVersion = 29)
    fun copyFromLongSharedImage() = runBlocking<Unit> {
        assumeTrue(InstrumentationRegistry.getArguments().getString("disposablePostFixture") == "true")
        val sample = longScreenshot()
        share(sample) { scenario ->
            fun SemanticsNode.text() = config.getOrNull(SemanticsProperties.Text)?.singleOrNull()?.text
            suspend fun awaitResult(inspect: (SemanticsNode, List<SemanticsNode>) -> Boolean) = withTimeout(30_000) {
                var ready = false
                while (!ready) {
                    scenario.onActivity {
                        val nodes = visiblePostNodes()
                        val result = nodes.firstOrNull { it.text()?.contains('\n') == true } ?: return@onActivity
                        ready = inspect(result, nodes)
                    }
                    if (!ready) delay(100)
                }
            }
            lateinit var expected: List<String>
            awaitResult { result, _ ->
                expected = checkNotNull(result.text()).lines()
                true
            }
            screenshot("long-initial") { screen ->
                check(expected.size == 72 && expected.last() == "海上日出") { expected }
                scenario.onActivity { activity ->
                    val nodes = visiblePostNodes()
                    val density = activity.resources.displayMetrics.density
                    val button = checkNotNull(nodes.firstOrNull { it.text() == "複製文字" }) { "Missing 複製文字" }
                    val bounds = button.boundsInWindow
                    check(bounds.height >= 40 * density - 1 && bounds.height >= button.size.height - 1 &&
                        bounds.width >= button.size.width - 1) { "Clipped 複製文字: $bounds, ${button.size}" }
                    val image = checkNotNull(nodes.firstOrNull {
                        it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("原圖") == true
                    }) { "Missing 原圖" }.boundsInWindow
                    val row = IntArray(image.width.toInt())
                    check((image.top.toInt() until image.bottom.toInt()).any { y ->
                        screen.getPixels(row, 0, row.size, image.left.toInt(), y, row.size, 1)
                        row.count { Color.green(it) - Color.red(it) > 40 } > row.size / 5
                    }) { "Missing OCR outlines in $image" }
                    report("原圖 $image，複製文字 $bounds")
                }
            }
            fun viewport(result: SemanticsNode) = generateSequence(result) { it.parent }
                .first { it.config.contains(SemanticsActions.ScrollBy) }
            awaitResult { result, _ ->
                val scroll = viewport(result)
                val distance = scroll.config[SemanticsProperties.VerticalScrollAxisRange].maxValue()
                check(distance > 0)
                check(scroll.config[SemanticsActions.ScrollBy].action!!.invoke(0f, distance))
                true
            }
            awaitResult { result, nodes ->
                val layouts = mutableListOf<TextLayoutResult>()
                check(result.config[SemanticsActions.GetTextLayoutResult].action!!.invoke(layouts))
                val layout = layouts.single()
                val line = layout.lineCount - 1
                val top = result.positionInWindow.y + layout.getLineTop(line)
                val bottom = result.positionInWindow.y + layout.getLineBottom(line)
                val visible = viewport(result).boundsInWindow
                val button = nodes.first { it.text() == "複製文字" }.boundsInWindow
                if (top < visible.top - 1 || bottom > visible.bottom + 1 || bottom > button.top) return@awaitResult false
                check(layout.layoutInput.text.text.substring(layout.getLineStart(line)) == expected.last())
                report("末行 海上日出 $top–$bottom，文字區 $visible")
                true
            }
            copy("long-scrolled", expected)
            scenario.onActivity { activity ->
                val field = EditText(activity).apply {
                    showSoftInputOnFocus = false
                    setBackgroundColor(Color.WHITE)
                }
                activity.setContentView(field)
                check(field.requestFocus())
                check(field.onTextContextMenuItem(android.R.id.paste))
                check(field.text.toString().lines() == expected)
            }
            screenshot("long-paste")
            report("已貼上 ${expected.size} 行，末行 ${expected.last()}")
        }
        sample.recycle()
    }

    @Test
    fun longScreenshotAndScripts() = runBlocking {
        val long = longScreenshot()
        val lines = recognizeImageText(long)
        report("長圖 ${lines.size} 行，末行 ${lines.lastOrNull()}")
        check(lines.size == 72 && lines.last().text == "海上日出" && lines.last().bounds.contains(190, 7310)) {
            lines.joinToString("\n")
        }
        long.recycle()
        for (source in listOf("Hello World", "こんにちは", "안녕하세요")) {
            val bitmap = image(1280, 300) {
                paint.textSize = 144f
                drawText(source, 50f, 218f, paint)
            }
            val result = recognizeImageText(bitmap).joinToString(" ") { it.text }
            check(!bitmap.isRecycled)
            report("原圖 $source，辨識「$result」")
            bitmap.recycle()
        }
    }

    private fun longScreenshot() = image(820, 7400) {
        paint.textSize = 68f
        repeat(71) { row -> drawText("自由旅行 ${row + 1}", 60f, 88f + row * 102f, paint) }
        drawText("海上日出", 60f, 7340f, paint)
    }

    private fun image(width: Int, height: Int, draw: Canvas.() -> Unit): Bitmap =
        Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.WHITE)
            Canvas(this).draw()
        }

    private suspend fun share(
        image: Bitmap,
        rotated: Boolean = false,
        verify: suspend (ActivityScenario<ShareReceiverActivity>) -> Unit,
    ) {
        val directory = File(context.cacheDir, "post-shares").apply { mkdirs() }
        val file = Files.createTempFile(directory.toPath(), "ocr-", if (rotated) ".jpg" else ".png").toFile()
        try {
            file.outputStream().use {
                check(image.compress(if (rotated) Bitmap.CompressFormat.JPEG else Bitmap.CompressFormat.PNG, 100, it))
            }
            if (rotated) ExifInterface(file.path).apply {
                setAttribute(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_ROTATE_90.toString())
                saveAttributes()
            }
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.post-share", file)
            val intent = Intent(Intent.ACTION_SEND).setPackage(context.packageName)
                .setType(if (rotated) "image/jpeg" else "image/png").putExtra(Intent.EXTRA_STREAM, uri)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            check(intent.resolveActivity(context.packageManager)?.className == ShareReceiverActivity::class.java.name)
            ActivityScenario.launch<ShareReceiverActivity>(intent).use { verify(it) }
        } finally {
            file.delete()
        }
    }

    private suspend fun copy(name: String, expected: List<String>) {
        val clipboard = checkNotNull(context.getSystemService(ClipboardManager::class.java))
        node("複製文字")
        screenshot(name)
        clipboard.clearPrimaryClip()
        click("複製文字")
        val copied = withTimeout(5_000) {
            while (!clipboard.hasPrimaryClip()) delay(50)
            checkNotNull(clipboard.primaryClip).getItemAt(0).text.toString()
        }
        check(copied.lines() == expected) { copied }
        report("$name 複製成功 $copied")
    }

    private suspend fun click(label: String) {
        val target = generateSequence(node(label)) { it.parent }.first { it.isClickable }
        check(target.performAction(AccessibilityNodeInfo.ACTION_CLICK))
    }

    private suspend fun node(label: String) = instrumentation.awaitPostNode(label) {
        it.text?.toString() == label || it.contentDescription?.toString() == label
    }

    private suspend fun screenshot(name: String, inspect: (Bitmap) -> Unit = {}) {
        delay(350)
        val screen = checkNotNull(instrumentation.uiAutomation.takeScreenshot())
        File(context.cacheDir, "ocr-$name.png").outputStream().use { check(screen.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        try {
            inspect(screen)
        } finally {
            screen.recycle()
        }
    }

    private fun report(message: String) {
        instrumentation.sendStatus(0, Bundle().apply { putString("stream", "\n$message\n") })
    }
}
