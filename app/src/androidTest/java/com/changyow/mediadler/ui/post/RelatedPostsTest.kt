package com.changyow.mediadler.ui.post

import android.database.sqlite.SQLiteDatabase
import android.graphics.Bitmap
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.changyow.mediadler.PostMarkdownActivity
import com.changyow.mediadler.appContainer
import com.changyow.mediadler.awaitPostNode
import com.changyow.mediadler.data.post.PostArchive
import com.changyow.mediadler.data.post.PostArticle
import com.changyow.mediadler.data.post.PostArticleBlock
import com.changyow.mediadler.data.post.SocialPost
import com.changyow.mediadler.data.semantic.E5Encoder
import com.changyow.mediadler.data.semantic.SemanticIndex
import com.changyow.mediadler.data.semantic.semanticPassages
import java.io.File
import java.nio.ByteBuffer
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class RelatedPostsTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext

    @Test
    fun addingOnePostPreservesTheExistingDigestOnlyIndex() = runBlocking {
        val root = Files.createTempDirectory(context.cacheDir.toPath(), "related-upgrade").toFile()
        val database = root.resolve("vectors.db")
        val old = semanticPassages("a", "京都紅葉") + semanticPassages("b", "秋天的嵐山")
        val added = semanticPassages("c", "賞楓地圖")
        try {
            SQLiteDatabase.openOrCreateDatabase(database, null).use { db ->
                db.execSQL("CREATE TABLE vectors (version TEXT, digest TEXT, vector BLOB, PRIMARY KEY(version, digest))")
                val vector = ByteBuffer.allocate(8).putFloat(1f).putFloat(0f).array()
                for (passage in old) {
                    db.execSQL("INSERT INTO vectors VALUES (?, ?, ?)", arrayOf("old/2", passage.digest, vector))
                }
            }
            val index = SemanticIndex(database, "old", 2)
            assertEquals("b", index.related("a", old)?.single()?.key)
            index.index(added, { _, _ -> floatArrayOf(1f, 0f) })
            assertEquals(listOf("b", "c"), index.related("a", old + added)?.map { it.key })
            assertEquals(listOf("a", "b"), index.related("c", old + added)?.map { it.key })
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun reusesEverySourcePassageAndOnlyIndexesMissingTextOnRequest() = runBlocking {
        val root = Files.createTempDirectory(context.cacheDir.toPath(), "related-test").toFile()
        val database = root.resolve("vectors.db")
        val source = semanticPassages("source", "長文".repeat(600) + "\n最後談京都賞楓")
        val match = semanticPassages("match", "春天\n京都紅葉\n京都紅葉")
        val other = semanticPassages("other", "京都紅葉")
        val index = SemanticIndex(database, "current", 2)
        val passages = source + match + other
        try {
            index.index(match, { text, query ->
                check(!query)
                if (text == "京都紅葉") floatArrayOf(1f, 0f) else floatArrayOf(-1f, 0f)
            })
            SemanticIndex(database, "other", 2).index(other, { _, _ -> floatArrayOf(1f, 0f) })
            assertNull(index.related("source", passages))
            index.index(source, { text, query ->
                check(!query)
                if (text == "最後談京都賞楓") floatArrayOf(1f, 0f) else floatArrayOf(0f, 1f)
            })
            val hits = checkNotNull(SemanticIndex(database, "current", 2).related("source", passages))
            assertEquals(listOf("match"), hits.map { it.key })
            assertEquals("京都紅葉", hits.single().text)
            assertNull(index.related("source", passages + semanticPassages("source", "新增段落")))
            assertNull(SemanticIndex(database, "current", 3).related("source", passages))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun opensRelatedArchiveFromArticleAndOffersToIndexMissingPost() = runBlocking<Unit> {
        assumeTrue(InstrumentationRegistry.getArguments().getString("disposablePostFixture") == "true")
        val archives = context.appContainer.postArchives
        check(archives.list(refresh = true).isEmpty())
        val file = File(context.noBackupFilesDir, "post-vectors.db")
        val original = File(context.cacheDir, "related-original.db")
        check(!original.exists())
        if (file.exists()) check(file.renameTo(original))
        val saved = mutableListOf<PostArchive>()
        suspend fun save(post: SocialPost) = archives.save(post).also(saved::add)
        try {
            val title = "關西旅行筆記"
            val article = PostArticle("https://x.com/i/article/107", title, listOf(
                PostArticleBlock.Text("大阪的早晨。".repeat(120)), PostArticleBlock.Text("最後一站在嵐山賞楓。"),
            ))
            val source = save(SocialPost("https://x.com/i/status/101", "五日行程", article = article))
            val target = save(SocialPost("https://x.com/i/status/102", "京都紅葉地圖\n京都紅葉地圖", "京都散步"))
            save(SocialPost("https://x.com/i/status/101?lang=zh", "同一來源的副本", "副本"))
            val other = save(SocialPost("https://x.com/i/status/103", "另一個模型的貼文", "其他模型"))
            val missing = save(SocialPost("https://x.com/i/status/104", "新收藏尚未建庫"))
            val indexed = saved - setOf(other, missing)
            val passages = context.postPassages(indexed.map { ArchiveLocation.Managed(it.id) }, indexed)
            val index = SemanticIndex(file, E5Encoder.MODEL, E5Encoder.DIMENSION)
            index.index(passages, { text, _ ->
                val axis = if (text.contains("嵐山") || text == "京都紅葉地圖" || text == "同一來源的副本") 0 else 1
                FloatArray(E5Encoder.DIMENSION).apply { this[axis] = 1f }
            })
            SemanticIndex(file, "another-model", E5Encoder.DIMENSION).index(
                semanticPassages(ArchiveLocation.Managed(other.id).key, other.text),
                { _, _ -> FloatArray(E5Encoder.DIMENSION).apply { this[0] = 1f } },
            )
            ActivityScenario.launch<PostMarkdownActivity>(PostMarkdownActivity.intent(context, source.id)).use {
                click("X 文章：$title")
                node("大阪的早晨")
                click("相似貼文")
                node("京都紅葉地圖")
                screenshot("matches")
                val root = instrumentation.uiAutomation.rootInActiveWindow
                check(root.findAccessibilityNodeInfosByText("副本").isEmpty())
                check(root.findAccessibilityNodeInfosByText("其他模型").isEmpty())
                val monitor = instrumentation.addMonitor(PostMarkdownActivity::class.java.name, null, false)
                click("京都紅葉地圖")
                val activity = checkNotNull(instrumentation.waitForMonitorWithTimeout(monitor, 5_000))
                try {
                    node(target.text)
                } finally {
                    instrumentation.runOnMainSync { activity.finish() }
                }
            }
            ActivityScenario.launch<PostMarkdownActivity>(PostMarkdownActivity.intent(context, missing.id)).use {
                click("相似貼文")
                val installed = E5Encoder.installed(context)
                node(if (installed) "這篇貼文還沒有離線索引" else "需先下載離線搜尋模型（約 124 MB）")
                node("建立索引")
                screenshot("missing")
                click("建立索引")
                if (installed) {
                    node("已建立索引的收藏中沒有相似貼文")
                    val key = ArchiveLocation.Managed(missing.id).key
                    check(index.related(key, passages + semanticPassages(key, missing.text)) != null)
                } else {
                    node("下載離線搜尋模型？")
                    click("取消")
                    node(missing.text)
                }
            }
        } finally {
            saved.forEach { check(archives.delete(it.id)) }
            SQLiteDatabase.deleteDatabase(file)
            if (original.exists()) check(original.renameTo(file))
        }
    }

    private suspend fun node(label: String) = instrumentation.awaitPostNode(label) {
        it.text?.contains(label) == true || it.contentDescription?.toString() == label
    }

    private suspend fun click(label: String) {
        val target = generateSequence(node(label)) { it.parent }.first { it.isClickable }
        check(target.performAction(AccessibilityNodeInfo.ACTION_CLICK))
    }

    private fun screenshot(name: String) {
        instrumentation.uiAutomation.waitForIdle(400, 5_000)
        val image = checkNotNull(instrumentation.uiAutomation.takeScreenshot())
        File(context.cacheDir, "related-$name.png").outputStream().use {
            check(image.compress(Bitmap.CompressFormat.PNG, 100, it))
        }
        image.recycle()
    }
}
