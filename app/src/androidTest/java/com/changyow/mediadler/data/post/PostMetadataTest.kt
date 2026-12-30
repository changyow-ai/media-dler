package com.changyow.mediadler.data.post

import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.workDataOf
import com.changyow.mediadler.MainActivity
import com.changyow.mediadler.PostMarkdownActivity
import com.changyow.mediadler.appContainer
import com.changyow.mediadler.captureCollection
import com.changyow.mediadler.clickPostNode
import com.changyow.mediadler.core.model.StorageMode
import com.changyow.mediadler.data.storage.CompletedArtifact
import com.changyow.mediadler.data.storage.CompletedArtifactPublication
import com.changyow.mediadler.download.PostBackupWorker
import com.changyow.mediadler.enterPostText
import com.changyow.mediadler.postNode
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
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PostMetadataTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val container = context.appContainer
    private val args = InstrumentationRegistry.getArguments()

    @Test
    fun editAndReopenFromSearch() = runBlocking<Unit> {
        assumeTrue(args.getString("disposablePostFixture") == "true")
        assertNull(container.settingsRepository.settings.first().postProfile)
        val store = container.postArchives
        val post = store.save(SocialPost("https://x.com/i/status/8727201", "午後書店散步"), "西門集合")
        val intent = Intent(context, MainActivity::class.java).putExtra(MainActivity.EXTRA_OPEN_POST_ARCHIVES, true)
        try {
            ActivityScenario.launch<MainActivity>(intent).use {
                enterPostText("書店")
                postNode("正文 · 午後書店散步")
                postNode("西門集合")
                clickPostNode("清除搜尋")
                postNode("午後書店散步")
                postNode("西門集合")
                enterPostText("西門")
                postNode("備註 · 西門集合")
                captureCollection("note-search-result")
                val notes = buildList<String> {
                    fun visit(node: AccessibilityNodeInfo) {
                        node.text?.toString()?.takeIf { "西門集合" in it }?.let { add(it) }
                        repeat(node.childCount) { node.getChild(it)?.let(::visit) }
                    }
                    visit(checkNotNull(InstrumentationRegistry.getInstrumentation().uiAutomation.rootInActiveWindow))
                }
                assertEquals(listOf("備註 · 西門集合"), notes)
                clickPostNode("備註 · 西門集合")
                edit("西門集合", "東門集合", "讀書會")
                clickPostNode("返回")
                postNode("找不到符合搜尋的備份")
                enterPostText("東門集合 讀書會")
                clickPostNode("備註 · 東門集合")
                postNode("東門集合")
                postNode("讀書會")
                clickPostNode("返回")
            }
            val saved = store.list(refresh = true).single { it.id == post.id }
            assertEquals(post.copy(note = "東門集合", category = "讀書會"), saved)
            val markdown = checkNotNull(store.markdownFile(post.id))
            val decoded = readPostMarkdown(markdown.inputStream(), markdown.name, null) { null }
            assertEquals("東門集合", decoded.note)
            assertEquals(post.text, decoded.text)
            assertFalse(markdown.readText().contains("西門集合"))
        } finally {
            store.delete(post.id)
        }
    }

    @Test
    fun pendingPublicationUsesTheQueuedNote() = runBlocking<Unit> {
        assumeTrue(args.getString("disposablePostFixture") == "true" && args.getString("treeUri") != null)
        val tree = checkNotNull(args.getString("treeUri"))
        val settings = container.settingsRepository
        val initial = settings.settings.first()
        val store = container.postArchives
        val manager = WorkManager.getInstance(context)
        try {
            settings.update { it.copy(storageMode = StorageMode.SAF, safTreeUri = tree) }
            for ((original, local) in listOf("初稿" to "私密", "初稿" to "很長的私密備註", null to "未公開", "升級前" to "後來的備註")) {
                val post = store.save(SocialPost("https://x.com/i/status/8727203", "待發布備份"), original)
                val markdown = checkNotNull(store.markdownFile(post.id))
                val expected = markdown.readText()
                val record = CompletedArtifactPublication(File(context.filesDir, "post-archives"), "public-1.json")
                try {
                    if (original != null) {
                        record.write(post.id, CompletedArtifact(
                            markdown.canonicalPath, markdown.length(), StorageMode.SAF, tree,
                            listOf("Social Posts"), "待發布備份 [${post.id}].md",
                            "text/markdown", "${post.id.replace("-", "")}-1",
                        ))
                    }
                    container.postEdits.save(post.id, PostMetadata(local, "我的分類"))
                    if (original == "升級前") {
                        val metadata = File(markdown.parentFile, "archive.json")
                        val fields = Json.parseToJsonElement(metadata.readText()).jsonObject
                        metadata.writeText(JsonObject(fields - "publicationNote" - "fingerprint").toString())
                    }
                    val request = OneTimeWorkRequestBuilder<PostBackupWorker>().setInputData(workDataOf(
                        PostBackupWorker.URL to post.sourceUrl,
                        PostBackupWorker.NOTE to original,
                        PostBackupWorker.ARCHIVE_ID to post.id,
                    )).build()
                    manager.enqueue(request).result.get()
                    val finished = withTimeout(30_000) {
                        manager.getWorkInfoByIdFlow(request.id).first { it?.state?.isFinished == true }
                    }
                    assertEquals(WorkInfo.State.SUCCEEDED, finished?.state)
                    val uri = Uri.parse(checkNotNull(record.read(post.id)?.uri))
                    assertEquals(expected, checkNotNull(context.contentResolver.openInputStream(uri)).bufferedReader().use { it.readText() })
                    assertEquals(local, store.load(post.id)?.note)
                    check(markdown.readText().contains(local))
                } finally {
                    record.read(post.id)?.uri?.let { DocumentsContract.deleteDocument(context.contentResolver, Uri.parse(it)) }
                    store.delete(post.id)
                }
            }
        } finally {
            settings.update { it.copy(storageMode = initial.storageMode, safTreeUri = initial.safTreeUri) }
        }
    }

    @Test
    fun editsStayLocalAcrossRescansWithAndWithoutWriteAccess() = runBlocking<Unit> {
        assumeTrue(args.getString("disposablePostFixture") == "true" && args.getString("releaseTestTreeWrite") == "true")
        val tree = Uri.parse(checkNotNull(args.getString("treeUri")))
        val resolver = context.contentResolver
        val library = PostArchiveLibrary(context)
        val root = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
        val folder = checkNotNull(DocumentsContract.createDocument(
            resolver, root, DocumentsContract.Document.MIME_TYPE_DIR, "notes-${UUID.randomUUID()}",
        ))
        val original = "河濱路線\n\n> **我的備註**\n>\n> 北岸入口  \n\n來源：<https://x.com/i/status/8727202>\n"
        fun create(name: String): Uri {
            val file = checkNotNull(DocumentsContract.createDocument(resolver, folder, "text/markdown", name))
            checkNotNull(resolver.openOutputStream(file)).use { it.write(original.toByteArray()) }
            return file
        }
        val writable = create("writable.md")
        val readOnly = create("readonly.md")
        val other = create("other.md")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val scratch = Files.createTempDirectory(context.cacheDir.toPath(), "notes-").toFile()
        try {
            suspend fun editDocument(file: Uri, canWrite: Boolean, note: String, category: String) {
                val permission = resolver.persistedUriPermissions.single { it.uri == tree }
                assertEquals(canWrite, permission.isWritePermission)
                val intent = PostMarkdownActivity.documentIntent(context, tree, folder, file)
                ActivityScenario.launch<PostMarkdownActivity>(intent).use {
                    edit("北岸入口", note, category)
                }
                val scanned = library.scan(tree).archives.single { it.markdownUri == file }
                assertEquals(note, scanned.note)
                assertEquals(category, scanned.category)
                ActivityScenario.launch<PostMarkdownActivity>(intent).use {
                    postNode(note)
                    postNode(category)
                    clickPostNode("分享貼文備份")
                    postNode("分享外部原檔？")
                    clickPostNode("取消")
                    postNode(note)
                }
            }
            editDocument(writable, true, "東岸日出", "騎車")
            resolver.releasePersistableUriPermission(tree, Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            editDocument(readOnly, false, "西岸夕陽", "慢跑")
            val index = PostMediaIndex(context, scope, flowOf(emptyList()), File(scratch, "search.db"))
            index.refresh(emptyList(), library.scan(tree))
            suspend fun find(vararg terms: String) = index.hits(terms.toList()).first().keys
            assertEquals(setOf("document-$writable"), find("東岸日出", "騎車"))
            assertEquals(setOf("document-$readOnly"), find("西岸夕陽", "慢跑"))
            assertEquals(setOf("document-$other"), find("北岸入口"))
            container.postEdits.save(readOnly, PostMetadata(null, null))
            index.refresh(emptyList(), library.scan(tree))
            assertEquals(setOf("document-$other"), find("北岸入口"))
            assertEquals(emptySet<String>(), find("西岸夕陽"))
            for (file in listOf(writable, readOnly, other)) {
                assertEquals(original, checkNotNull(resolver.openInputStream(file)).bufferedReader().use { it.readText() })
            }
        } finally {
            container.postEdits.forget(writable)
            container.postEdits.forget(readOnly)
            scope.cancel()
            scratch.deleteRecursively()
            if (resolver.persistedUriPermissions.any { it.uri == tree && it.isWritePermission }) {
                DocumentsContract.deleteDocument(resolver, folder)
            }
        }
    }

    private suspend fun edit(previous: String, note: String, category: String) {
        postNode(previous)
        clickPostNode("編輯備註與分類")
        enterPostText(note) { it.text?.contains(previous) == true }
        enterPostText(category) { it.text?.contains(note) != true }
        captureCollection("edit")
        clickPostNode("儲存")
        postNode(note)
        postNode(category)
        captureCollection("edited")
    }
}
