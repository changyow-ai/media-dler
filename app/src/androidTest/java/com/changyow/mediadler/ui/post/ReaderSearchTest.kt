package com.changyow.mediadler.ui.post

import android.content.Intent
import android.database.sqlite.SQLiteDatabase
import android.graphics.Bitmap
import android.graphics.RectF
import android.os.Bundle
import android.view.accessibility.AccessibilityNodeInfo
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.AnnotatedString
import androidx.core.content.FileProvider
import androidx.core.os.BundleCompat
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import com.changyow.mediadler.PostMarkdownActivity
import com.changyow.mediadler.appContainer
import com.changyow.mediadler.awaitPostNode
import com.changyow.mediadler.captureCollection
import com.changyow.mediadler.clickPostNode
import com.changyow.mediadler.data.post.PostArchive
import com.changyow.mediadler.data.post.PostArticle
import com.changyow.mediadler.data.post.PostArticleBlock
import com.changyow.mediadler.data.post.PostEntry
import com.changyow.mediadler.data.post.PostQuote
import com.changyow.mediadler.data.post.SocialPost
import com.changyow.mediadler.data.post.threadPost
import com.changyow.mediadler.data.semantic.E5Encoder
import com.changyow.mediadler.data.semantic.SemanticIndex
import com.changyow.mediadler.enterPostText
import com.changyow.mediadler.postNode
import com.changyow.mediadler.visiblePostNodes
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.util.Base64
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 29)
class ReaderSearchTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val store = context.appContainer.postArchives
    private val route = "沿著海岸步道，經過漁港和觀景台。\n".repeat(70)

    @Before fun disposable() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("disposablePostFixture") == "true")
    }

    @Test fun relatedResultsOpenExactReplyAndArticle() = runBlocking<Unit> {
        check(store.list(refresh = true).isEmpty())
        val file = File(context.noBackupFilesDir, "post-vectors.db")
        val original = File(context.cacheDir, "reader-original.db")
        check(!original.exists())
        if (file.exists()) check(file.renameTo(original))
        val saved = mutableListOf<PostArchive>()
        suspend fun save(post: SocialPost) = store.save(post).also(saved::add)
        try {
            val reply = "潮間帶的入口"
            val excerpt = "日落前抵達燈塔"
            val source = save(SocialPost("https://x.com/i/status/921", "北海岸之旅"))
            val first = "先確認${reply}在哪裡。\n$route".trimEnd()
            val thread = save(threadPost(listOf(
                PostEntry("922", "https://x.com/i/status/922", first),
                PostEntry("923", "https://x.com/i/status/923", reply, replyTo = "922"),
            )))
            val title = "海岸一日遊"
            val text = "[地圖](https://example.invalid/燈塔)\n\n能在${excerpt}嗎？\n\n$route\n**$excerpt**"
            save(SocialPost("https://x.com/i/status/924", "沿海漫步", article = PostArticle(
                "https://x.com/i/article/925", title, listOf(PostArticleBlock.Text(text)),
            )))
            val passages = context.postPassages(saved.map { ArchiveLocation.Managed(it.id) }, saved)
            SemanticIndex(file, E5Encoder.MODEL, E5Encoder.DIMENSION).index(passages, { value, _ ->
                val axis = if (value in setOf(reply, excerpt, source.text)) 0 else 1
                FloatArray(E5Encoder.DIMENSION).apply { this[axis] = 1f }
            })
            ActivityScenario.launch<PostMarkdownActivity>(PostMarkdownActivity.intent(context, source.id)).use {
                openRelated(reply) {
                    visible(reply, reply)
                    assertEquals(reply.indices, marked(reply).single())
                    captureCollection("reader-related-reply")
                }
                openRelated(excerpt) {
                    postNode(title)
                    visible(text, excerpt, text.lastIndexOf(excerpt))
                    val start = text.lastIndexOf(excerpt)
                    assertEquals(start until start + excerpt.length, marked(text).single())
                    captureCollection("reader-related-article")
                    clickPostNode("篇內搜尋")
                    enterPostText("燈塔")
                    postNode("1/2")
                    clickPostNode("下一筆")
                    postNode("2/2")
                    visible(text, "燈塔", text.lastIndexOf("燈塔"))
                    captureCollection("reader-article-term")
                }
            }
            ActivityScenario.launch<PostMarkdownActivity>(PostMarkdownActivity.intent(context, thread.id)).use {
                visible(first, "先確認")
                assertTrue(marked(first).isEmpty())
            }
        } finally {
            saved.forEach { check(store.delete(it.id)) }
            SQLiteDatabase.deleteDatabase(file)
            if (original.exists()) check(original.renameTo(file))
        }
    }

    @Test fun findMovesThroughRepeatedWordsAndAcrossReplies() = runBlocking<Unit> {
        val first = "燈塔在這邊，燈塔在那邊。\n${route}山上的燈塔。"
        val quoted = "遠方的燈塔。"
        val last = "第 4 站的燈塔。"
        val entries = listOf(PostEntry("941", "https://x.com/i/status/941", first, quote = PostQuote(null, quoted))) +
            (1..4).map { PostEntry("${941 + it}", "https://x.com/i/status/${941 + it}", "第 ${it} 站的燈塔。") }
        val saved = store.save(threadPost(entries))
        try {
            ActivityScenario.launch<PostMarkdownActivity>(PostMarkdownActivity.intent(context, saved.id)).use {
                clickPostNode("篇內搜尋")
                enterPostText("燈塔")
                postNode("1/8")
                visible(first, "燈塔")
                val start = rendered(first).spanStyles.associate { it.start to it.item.background }
                assertNotEquals(start.getValue(0), start.getValue(first.indexOf("燈塔", 1)))
                clickPostNode("下一筆")
                postNode("2/8")
                val next = rendered(first).spanStyles.associate { it.start to it.item.background }
                assertEquals(start.getValue(0), next.getValue(first.indexOf("燈塔", 1)))
                assertEquals(start.getValue(first.indexOf("燈塔", 1)), next.getValue(0))
                captureCollection("reader-repeat")
                clickPostNode("下一筆")
                postNode("3/8")
                visible(first, "燈塔", first.lastIndexOf("燈塔"))
                captureCollection("reader-late")
                clickPostNode("下一筆")
                postNode("4/8")
                visible(quoted, "燈塔")
                repeat(3) { index ->
                    clickPostNode("上一筆")
                    postNode("${3 - index}/8")
                }
                visible(first, "燈塔")
                clickPostNode("上一筆")
                postNode("8/8")
                visible(last, "燈塔")
                captureCollection("reader-reply")
                clickPostNode("下一筆")
                postNode("1/8")
                visible(first, "燈塔")
                enterPostText("山頂")
                postNode("0/0")
                assertTrue(marked(first).isEmpty())
                captureCollection("reader-empty")
                enterPostText("燈塔")
                postNode("1/8")
                val input = instrumentation.awaitPostNode("篇內搜尋") { it.isEditable }
                check(input.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
                    putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, "")
                }))
                instrumentation.awaitPostNode("清空搜尋後停用下一筆") { node ->
                    node.contentDescription?.toString() == "下一筆" &&
                        generateSequence(node) { it.parent }.any { !it.isEnabled }
                }
                assertTrue(marked(first).isEmpty())
                captureCollection("reader-cleared")
                clickPostNode("關閉篇內搜尋")
                postNode("篇內搜尋")
            }
        } finally {
            check(store.delete(saved.id))
        }
    }

    @Test fun keepsFinalHitVisibleAfterInlineImagesLoad() = runBlocking<Unit> {
        val root = File(context.cacheDir, "post-shares").apply { mkdirs() }
        val folder = Files.createTempDirectory(root.toPath(), "reader-").toFile()
        try {
            val photo = Bitmap.createBitmap(800, 1600, Bitmap.Config.ARGB_8888)
            photo.eraseColor(0xff15827f.toInt())
            val bytes = ByteArrayOutputStream()
            check(photo.compress(Bitmap.CompressFormat.PNG, 100, bytes))
            photo.recycle()
            val encoded = Base64.getEncoder().encodeToString(bytes.toByteArray())
            val file = File(folder, "article.md")
            val tail = "圖片後的段落 List<String>"
            file.writeText("# 相簿\n\n兩張照片\n\n![圖片 1](data:image/png;base64,$encoded)\n\n" +
                "![圖片 2](data:image/png;base64,$encoded)\n\n圖片後的段落 List&lt;String&gt;")
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.post-share", file)
            val intent = Intent(context, PostMarkdownActivity::class.java).setDataAndType(uri, "text/markdown")
            ActivityScenario.launch<PostMarkdownActivity>(PostMarkdownActivity.atMatch(intent, null, listOf("段落"))).use {
                postNode("相簿")
                instrumentation.uiAutomation.waitForIdle(800, 5_000)
                captureCollection("reader-after-images")
                visible("圖片後的段落", "段落")
                clickPostNode("篇內搜尋")
                enterPostText("String")
                postNode("1/1")
                visible(tail, "String")
                captureCollection("reader-code")
            }
        } finally {
            check(folder.deleteRecursively())
        }
    }

    private suspend fun openRelated(label: String, verify: suspend () -> Unit) {
        clickPostNode("相似貼文")
        val monitor = instrumentation.addMonitor(PostMarkdownActivity::class.java.name, null, false)
        val card = instrumentation.awaitPostNode(label) { it.text?.contains(label) == true }
        val action = generateSequence(card) { it.parent }.first { it.isClickable }
        check(action.performAction(AccessibilityNodeInfo.ACTION_CLICK))
        val activity = checkNotNull(instrumentation.waitForMonitorWithTimeout(monitor, 5_000))
        try {
            verify()
        } finally {
            instrumentation.runOnMainSync { activity.finish() }
        }
    }

    private fun rendered(source: String): AnnotatedString {
        var result: AnnotatedString? = null
        instrumentation.runOnMainSync {
            result = visiblePostNodes().flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty() }
                .single { it.text == source }
        }
        return checkNotNull(result)
    }

    private fun marked(source: String) = rendered(source).spanStyles.map { it.start until it.end }

    private suspend fun visible(text: String, term: String, start: Int = text.indexOf(term)) {
        val key = AccessibilityNodeInfo.EXTRA_DATA_TEXT_CHARACTER_LOCATION_KEY
        val args = Bundle().apply {
            putInt(AccessibilityNodeInfo.EXTRA_DATA_TEXT_CHARACTER_LOCATION_ARG_START_INDEX, start)
            putInt(AccessibilityNodeInfo.EXTRA_DATA_TEXT_CHARACTER_LOCATION_ARG_LENGTH, term.length)
        }
        instrumentation.awaitPostNode("畫面上的$term") { node ->
            if (node.text?.startsWith(text) != true || !node.refreshWithExtraData(key, args)) return@awaitPostNode false
            val bounds = BundleCompat.getParcelableArray(node.extras, key, RectF::class.java)
            bounds?.size == term.length && bounds.all { it is RectF && !it.isEmpty }
        }
    }
}
