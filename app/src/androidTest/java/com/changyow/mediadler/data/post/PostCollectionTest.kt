package com.changyow.mediadler.data.post

import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.changyow.mediadler.MainActivity
import com.changyow.mediadler.appContainer
import com.changyow.mediadler.captureCollection
import com.changyow.mediadler.clickPostNode
import com.changyow.mediadler.core.model.StorageMode
import com.changyow.mediadler.enterPostText
import com.changyow.mediadler.postNode
import com.changyow.mediadler.ui.post.ArchiveLocation
import com.changyow.mediadler.ui.post.PostFilters
import com.changyow.mediadler.ui.post.toListItem
import java.io.File
import java.nio.file.Files
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PostCollectionTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val store = context.appContainer.postArchives
    private val args = InstrumentationRegistry.getArguments()

    @Test
    fun deletingOnlyManagedRowPreservesItsSeparatelyListedPublication() = runBlocking<Unit> {
        assumeTrue(args.getString("disposablePostFixture") == "true" && args.getString("treeUri") != null)
        val tree = Uri.parse(args.getString("treeUri"))
        val library = PostArchiveLibrary(context)
        check(library.canRead(tree) && library.selectedFolder() == tree)
        val container = context.appContainer
        val settings = container.settingsRepository
        val initial = settings.settings.first()
        val post = store.save(SocialPost("https://x.com/i/status/593205", "分列刪除驗收"), "已發布舊版")
        var published: Uri? = null
        try {
            settings.update { it.copy(storageMode = StorageMode.SAF, safTreeUri = tree.toString()) }
            val uri = Uri.parse(container.postArchivePublisher.publish(post).uri)
            published = uri
            fun contents() = checkNotNull(context.contentResolver.openInputStream(uri)).bufferedReader().use { it.readText() }
            val original = contents()
            container.postEdits.save(post.id, PostMetadata("選定副本新版", null))
            val intent = Intent(context, MainActivity::class.java).putExtra(MainActivity.EXTRA_OPEN_POST_ARCHIVES, true)
            ActivityScenario.launch<MainActivity>(intent).use {
                enterPostText("已發布舊版")
                postNode("備註 · 已發布舊版")
                enterPostText("選定副本新版")
                postNode("備註 · 選定副本新版")
                clickPostNode("這則貼文的選項")
                clickPostNode("刪除貼文備份")
                clickPostNode("刪除檔案")
                postNode("已刪除 1 則貼文備份")
                check(store.load(post.id) == null)
                assertEquals(original, contents())
                enterPostText("已發布舊版")
                clickPostNode("備註 · 已發布舊版")
                postNode("開啟原始貼文")
                postNode("已發布舊版")
                clickPostNode("返回")
            }
        } finally {
            settings.update { it.copy(storageMode = initial.storageMode, safTreeUri = initial.safTreeUri) }
            store.delete(post.id)
            published?.let { DocumentsContract.deleteDocument(context.contentResolver, it) }
        }
    }

    @Test
    fun scanDistinctVersionsAndOpenTheFilteredCopy() = runBlocking<Unit> {
        assumeTrue(args.getString("disposablePostFixture") == "true" && args.getString("treeUri") != null)
        val resolver = context.contentResolver
        val tree = Uri.parse(args.getString("treeUri"))
        val library = PostArchiveLibrary(context)
        check(library.canRead(tree) && library.selectedFolder() == tree)
        val id = UUID.randomUUID().toString()
        val root = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
        fun create(parent: Uri, name: String, mime: String) =
            checkNotNull(DocumentsContract.createDocument(resolver, parent, mime, name))
        fun Uri.write(value: String) =
            checkNotNull(resolver.openOutputStream(this, "wt")).use { it.write(value.toByteArray()) }
        val folder = create(root, "霧峰 [$id]", DocumentsContract.Document.MIME_TYPE_DIR)
        val directory = File(context.filesDir, "post-archives/$id")
        val temp = Files.createTempDirectory(context.cacheDir.toPath(), "post-collection-").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val search = PostMediaIndex(context, scope, flowOf(emptyList()), File(temp, "search.db"))
        try {
            val date = LocalDate.now()
            val lastWeek = date.minusWeeks(1).atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()
            val video = PostArchiveMedia("media/video-01.mp4", "video/mp4")
            val article = PostArticle("https://x.com/i/article/89123", "霧峰散步", listOf(
                PostArticleBlock.Text("樟樹步道"), PostArticleBlock.Media("clip"),
            ))
            val post = PostArchive(id, "https://x.com/i/status/895605", "亞洲大學", "安琪", "本機記事", lastWeek, listOf(video),
                article = PostArchiveArticle(article.title, listOf(video.relativePath)))
            check(File(directory, "media").mkdirs())
            File(directory, "archive.json").writeText(Json.encodeToString(post))
            File(directory, video.relativePath).writeText("01234")
            val main = File(directory, "post.md")
            main.outputStream().use { PostArchiveMarkdown.write(post, directory, it) }
            val linked = File(directory, "article.md")
            linked.outputStream().use { PostArchiveMarkdown.writeArticle(article, mapOf("clip" to video), directory, it) }
            val managed = store.list(refresh = true).single { it.id == id }
            val saved = create(folder, "post.md", "text/markdown")
            val savedArticle = create(folder, "article.md", "text/markdown")
            val media = create(folder, "media", DocumentsContract.Document.MIME_TYPE_DIR)
            val clip = create(media, "video-01.mp4", "video/mp4")
            create(media, "video-02.mp4", "video/mp4").write("unrelated")
            val local = "archive-$id"
            val external = "document-$saved"
            suspend fun rescan(merged: Boolean): ExternalPostStatus {
                val scanned = library.scan(tree)
                val status = search.refresh(listOf(managed), scanned).getValue(saved)
                val expected = if (merged) setOf(local) else setOf(local, external)
                assertEquals(expected, search.hits(listOf("霧峰")).first().keys)
                assertEquals(merged, status == ExternalPostStatus.MANAGED_COPY)
                return status
            }
            val original = main.readText()
            val originalArticle = linked.readText()
            saved.write(original)
            savedArticle.write(originalArticle)
            clip.write("01234")
            rescan(merged = true)
            saved.write(original.replace("/$lastWeek", "/1234"))
            rescan(merged = false)
            saved.write(original.lineSequence().filterNot { it.startsWith("[media-dler-archive]") }.joinToString("\n"))
            rescan(merged = false)
            saved.write(original.replace("亞洲大學", "光復新村"))
            rescan(merged = false)
            assertEquals(setOf(external), search.hits(listOf("光復新村")).first().keys)
            saved.write(original)
            savedArticle.write(originalArticle.replace("樟樹步道", "落羽松"))
            rescan(merged = false)
            assertEquals(setOf(external), search.hits(listOf("落羽松")).first().keys)
            savedArticle.write(originalArticle)
            clip.write("01235")
            rescan(merged = false)
            clip.write("01234")
            rescan(merged = true)
            savedArticle.write(originalArticle.substringBefore("[影片"))
            assertEquals(ExternalPostStatus.WITHOUT_VIDEO, rescan(merged = false))
            savedArticle.write(originalArticle)
            saved.write(original.replace("本機記事", "外部記事"))
            val status = rescan(merged = false)
            assertEquals(ExternalPostStatus.WITH_VIDEO, status)
            val row = library.scan(tree).archives.single { it.markdownUri == saved }
            val externalRow = checkNotNull(ArchiveLocation.Library(tree, row).toListItem(status))
            val filters = PostFilters("X", "安琪", date, date, true)
            assertTrue(filters.includes(externalRow))
            assertFalse(filters.includes(managed.toListItem()))
            assertTrue(filters.copy(start = date.minusWeeks(1)).includes(managed.toListItem()))
            assertFalse(filters.copy(platform = "Threads").includes(externalRow))
            assertFalse(filters.copy(author = "佳玲").includes(externalRow))
            assertFalse(filters.copy(video = false).includes(externalRow))
            assertEquals(setOf(external), search.hits(listOf("霧峰", "外部記事")).first().keys)
            val intent = Intent(context, MainActivity::class.java).putExtra(MainActivity.EXTRA_OPEN_POST_ARCHIVES, true)
            ActivityScenario.launch<MainActivity>(intent).use {
                enterPostText("外部記事")
                postNode("備註 · 外部記事")
                clickPostNode("篩選收藏")
                postNode("開始日期")
                clickPostNode("X")
                enterPostText("安琪")
                clickPostNode("無影片")
                captureCollection("dialog")
                clickPostNode("套用")
                postNode("找不到符合搜尋的備份")
                clickPostNode("無影片")
                postNode("備註 · 外部記事")
                postNode("安琪")
                postNode("X")
                captureCollection("matches")
                clickPostNode("備註 · 外部記事")
                postNode("開啟原始貼文")
                postNode("外部記事")
                clickPostNode("X 文章：霧峰散步")
                postNode("樟樹步道")
                captureCollection("article")
                clickPostNode("返回")
                postNode("開啟原始貼文")
                clickPostNode("返回")
            }
        } finally {
            scope.cancel()
            temp.deleteRecursively()
            store.delete(id)
            check(DocumentsContract.deleteDocument(resolver, folder))
        }
    }
}
