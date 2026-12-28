package com.changyow.mediadler.data.post

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.DocumentsContract
import android.view.accessibility.AccessibilityNodeInfo
import androidx.core.content.FileProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.changyow.mediadler.MainActivity
import com.changyow.mediadler.appContainer
import com.changyow.mediadler.awaitPostNode
import com.changyow.mediadler.ui.common.searchTerms
import com.changyow.mediadler.ui.post.ArchiveLocation
import com.changyow.mediadler.ui.post.postPassages
import java.io.File
import java.nio.file.Files
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PostFullTextTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val store = context.appContainer.postArchives

    @Test
    fun fullTextAcrossArchivesAndLinkedArticles() = runBlocking<Unit> {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val root = File(context.cacheDir, "post-shares").apply { mkdirs() }
        val dir = Files.createTempDirectory(root.toPath(), "fulltext-").toFile()
        val tail = "內文".repeat(35_000) + "末段櫻花預報"
        val articleText = "開頭".repeat(35_000) + "\n\n## 夜間賞櫻路線\n\n**京都之旅**"
        val article = PostArticle(
            "https://x.com/i/article/567891", "春遊", listOf(PostArticleBlock.Text(articleText)),
        )
        val post = store.save(
            SocialPost("https://x.com/i/status/964580", tail, "小旅人", article = article),
            note = "記得提早出發",
        )
        val key = "archive-${post.id}"
        fun File.uri(): Uri = FileProvider.getUriForFile(context, "${context.packageName}.post-share", this)
        val database = File(dir, "test.db")
        fun index() = PostMediaIndex(context, scope, flowOf(emptyList()), database)
        try {
            val main = checkNotNull(store.markdownFile(post.id)).copyTo(File(dir, "external.md"))
            val linked = checkNotNull(store.articleMarkdownFile(post.id)).copyTo(File(dir, "article.md"))
            linked.appendText("\n![圖片 1](data:image/png;base64,QUJDREVGRw==)\n\n[X 貼文](https://x.com/i/status/13452)\n")
            linked.appendText("\n![圖][a]\n\n[a]: data:image/png;base64,Zm9vYmFy\n")
            val header = readIndexedArchiveHeader(main.inputStream(), 64_000)
            assertFalse(header.text.contains("櫻花"))
            assertEquals("春遊", header.articleTitle)
            assertEquals(post.sourceUrl, header.sourceUrl)
            val external = IndexedPostArchive(
                main.uri(), main.uri(), "external", header.text, header.articleTitle, null,
                header.author, header.note, header.sourceUrl, 0L, false, null, linked.uri(), header.textTruncated,
            )
            val passages = context.postPassages(listOf(ArchiveLocation.Library(main.uri(), external)), emptyList())
                .joinToString("") { it.text }
            assertTrue(passages.contains("末段櫻花預報"))
            assertTrue(passages.contains("夜間賞櫻路線"))
            assertFalse(passages.contains("提早"))
            assertFalse(passages.contains("base64"))
            assertFalse(passages.contains("##"))
            val externalKey = "document-${main.uri()}"
            val library = PostArchiveLibraryIndex(main.uri(), listOf(external))
            val both = setOf(key, externalKey)
            suspend fun PostMediaIndex.find(query: String) = hits(searchTerms(query)).first()
            suspend fun verify(search: PostMediaIndex) {
                search.refresh(listOf(post), library)
                val body = search.find("櫻花")
                assertEquals(both, body.keys)
                assertTrue(body.values.all { it.label == "正文" && it.snippet.contains("末段櫻花預報") })
                val articles = search.find("賞櫻")
                assertEquals(both, articles.keys)
                assertTrue(articles.values.all { it.article && it.snippet == "夜間賞櫻路線" })
                assertEquals(both, search.find("提早").keys)
                assertTrue(search.find("提早").values.all { it.label == "備註" && it.snippet.contains("記得提早出發") })
                assertEquals(both, search.find("櫻花   賞櫻 春遊 旅人 提早 964580 X .md").keys)
                assertEquals(setOf(externalKey), search.find("EXTERNAL 旅人  京都之旅").keys)
                assertTrue(search.find("櫻花 旅人 沖繩").isEmpty())
                for (token in listOf("##", "**", "QUJDREVGRw", "Zm9vYmFy", "base64", "](https", "我的備註", "article.md")) {
                    assertTrue(token, search.find(token).isEmpty())
                }
            }
            verify(index())
            verify(index())
            check(database.delete())
            val refreshed = index()
            verify(refreshed)
            linked.writeText(linked.readText().replace("夜間賞櫻路線", "全新行程"))
            refreshed.refresh(listOf(post), library)
            assertEquals(setOf(key), refreshed.find("賞櫻").keys)
            assertEquals(setOf(externalKey), refreshed.find("全新行程").keys)
            main.writeText("新主文\n\n來源：<${post.sourceUrl}>\n")
            refreshed.refresh(listOf(post), library)
            assertTrue(refreshed.find("全新行程").isEmpty())
            assertEquals(setOf(key), refreshed.find("櫻花").keys)
            assertEquals(setOf(externalKey), refreshed.find("新主文").keys)
            refreshed.refresh(listOf(post), library.copy(archives = emptyList(), unavailable = true))
            assertTrue(refreshed.find("新主文").isEmpty())
            assertEquals(setOf(key), refreshed.find("賞櫻").keys)
            refreshed.refresh(emptyList(), null)
            assertTrue(refreshed.find("賞櫻").isEmpty())
        } finally {
            scope.cancel()
            store.delete(post.id)
            dir.deleteRecursively()
        }
    }

    @Test
    fun rescanDocumentsAndRevoke() = runBlocking<Unit> {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("treeUri") != null && args.getString("disposablePostFixture") == "true")
        val tree = Uri.parse(args.getString("treeUri"))
        val library = PostArchiveLibrary(context)
        check(library.canRead(tree))
        val resolver = context.contentResolver
        val root = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
        val folder = checkNotNull(DocumentsContract.createDocument(
            resolver, root, DocumentsContract.Document.MIME_TYPE_DIR, "fulltext-${UUID.randomUUID()}",
        ))
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val temp = Files.createTempDirectory(context.cacheDir.toPath(), "saf-search-").toFile()
        val index = PostMediaIndex(context, scope, flowOf(emptyList()), File(temp, "index.db"))
        fun create(name: String) = checkNotNull(DocumentsContract.createDocument(resolver, folder, "text/markdown", name))
        fun Uri.write(text: String) = checkNotNull(resolver.openOutputStream(this, "wt")).bufferedWriter().use { it.write(text) }
        try {
            val main = create("post.md")
            val article = create("article.md")
            val source = "來源：<https://x.com/i/status/451231>"
            val linked = "[X 文章：核對](article.md)"
            main.write("春".repeat(70_000) + "主文結尾\n\n$linked\n\n作者：遠山\n$source\n")
            article.write("# 核對\n來源：<https://x.com/i/article/56454>\n\n文章原版")
            create("notebook.md").write("無關筆記")
            val first = library.scan(tree)
            index.refresh(emptyList(), first)
            suspend fun find(text: String) = index.hits(searchTerms(text)).first().keys
            val expected = setOf("document-$main")
            assertEquals(expected, find("主文結尾 遠山 文章原版 post.md"))
            assertTrue(find("無關筆記").isEmpty())
            for (limit in 1..3) {
                val interrupted = PostArchiveLibrary(context, maxDocuments = limit).scan(tree, first)
                assertTrue(interrupted.incomplete)
                index.refresh(emptyList(), interrupted)
                assertEquals(expected, find("文章原版"))
            }
            article.write("# 核對\n來源：<https://x.com/i/article/56454>\n\n文章修改版")
            val second = library.scan(tree, first)
            index.refresh(emptyList(), second)
            assertTrue(find("文章原版").isEmpty())
            assertEquals(expected, find("文章修改版"))
            main.write("保留主文\n\n$source\n")
            index.refresh(emptyList(), library.scan(tree, second))
            assertTrue(find("文章修改版").isEmpty())
            assertEquals(expected, find("保留主文"))
            main.write("改為一般筆記")
            index.refresh(emptyList(), PostArchiveLibrary(context, maxDocuments = 1).scan(tree, second))
            assertTrue(find("保留主文").isEmpty())
            assertTrue(find("改為一般筆記").isEmpty())
            check(DocumentsContract.deleteDocument(resolver, main))
            index.refresh(emptyList(), library.scan(tree))
            assertTrue(find("保留主文").isEmpty())
            create("fresh.md").write("新增備份\n\n$source\n")
            index.refresh(emptyList(), library.scan(tree))
            assertEquals(1, find("新增備份").size)
        } finally {
            check(DocumentsContract.deleteDocument(resolver, folder))
            resolver.releasePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            scope.cancel()
            temp.deleteRecursively()
        }
        val revoked = library.scan(tree)
        assertTrue(revoked.unavailable)
        assertTrue(revoked.archives.isEmpty())
    }

    @Test
    fun searchResultOpensTheLinkedArticle() = runBlocking<Unit> {
        val article = PostArticle(
            "https://x.com/i/article/567892", "裝置測試文章", listOf(PostArticleBlock.Text("安平路線和府城小吃")),
        )
        val post = store.save(
            SocialPost("https://x.com/i/status/964581", "美食地圖", "散步筆記", article = article),
            note = "三月行程",
        )
        try {
            val intent = Intent(context, MainActivity::class.java).putExtra(MainActivity.EXTRA_OPEN_POST_ARCHIVES, true)
            ActivityScenario.launch<MainActivity>(intent).use {
                val input = instrumentation.awaitPostNode("搜尋") { it.isEditable }
                check(input.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
                    putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, "府城 三月 美食")
                }))
                val result = instrumentation.awaitPostNode("文章片段") { it.text?.contains("X 文章 · 安平路線和府城小吃") == true }
                check(generateSequence(result) { it.parent }.first { it.isClickable }.performAction(AccessibilityNodeInfo.ACTION_CLICK))
                instrumentation.awaitPostNode("文章正文") { it.text?.toString() == "安平路線和府城小吃" }
            }
        } finally {
            store.delete(post.id)
        }
    }
}
