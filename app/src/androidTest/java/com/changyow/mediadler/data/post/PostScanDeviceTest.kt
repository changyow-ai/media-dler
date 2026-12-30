package com.changyow.mediadler.data.post

import android.content.Context
import android.content.ContextWrapper
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.changyow.mediadler.appContainer
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PostScanDeviceTest {
    @Test fun scanAndDeleteOnlyRecognizedBackups() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        val tree = args.getString("treeUri")?.let(Uri::parse)
        assumeTrue(tree != null && args.getString("disposablePostFixture") == "true")
        requireNotNull(tree)
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val resolver = context.contentResolver
        check(resolver.persistedUriPermissions.any { it.uri == tree && it.isReadPermission && it.isWritePermission })
        val root = checkNotNull(DocumentFile.fromTreeUri(context, tree))
        val run = "post-scan-${UUID.randomUUID()}"
        val isolated = object : ContextWrapper(context) {
            override fun getApplicationContext(): Context = this
            override fun getSharedPreferences(name: String, mode: Int) = context.getSharedPreferences(run, mode)
        }
        val library = PostArchiveLibrary(isolated, edits = context.appContainer.postEdits)
        check(root.findFile(run) == null)
        val directory = checkNotNull(root.createDirectory(run))

        fun DocumentFile.write(text: String) {
            checkNotNull(resolver.openOutputStream(uri, "wt")).bufferedWriter().use { it.write(text) }
        }

        fun DocumentFile.add(name: String, text: String): DocumentFile {
            val mime = if (name.endsWith(".md")) "text/markdown" else "video/mp4"
            return checkNotNull(createFile(mime, name)).also { it.write(text) }
        }

        fun DocumentFile.read() = checkNotNull(resolver.openInputStream(uri)).bufferedReader().use { it.readText() }

        try {
            library.selectFolder(tree)
            val source = "來源：<https://x.com/example/status/1>"
            val plain = directory.add("普通筆記.md", "私人筆記")
            val bare = directory.add("貼文備份 [${UUID.randomUUID()}].md", "$source\n\n")
            val legacy = directory.add("舊備份.md", "舊文\n\n作者：Alice\n\n$source\n\n")
            val stale = directory.add("舊文 [${UUID.randomUUID()}].md", "舊文\n\n$source\n\n")
            val old = directory.add("Alice 散步 [${UUID.randomUUID()}].md", "散步\n\n作者：Alice\n\n$source\n\n")
            val currentId = UUID.randomUUID()
            val flat = directory.add("Bob 日出 [$currentId].md",
                "日出\n\n作者：Bob  \n$source\n\n[media-dler-archive]: $currentId/123\n\n")
            val group = checkNotNull(directory.createDirectory("相簿 [${UUID.randomUUID()}]"))
            val grouped = group.add("post.md", "相簿\n\n[X 文章：遊記](article.md)\n\n$source\n\n" +
                "[影片 1](media/video-01.mp4)\n\n[影片 2](media/video-02.mp4)\n\n")
            val article = group.add("article.md", "# 我的筆記\n\n不要刪")
            val sibling = group.add("參考.md", "[保留](media/video-02.mp4)")
            val media = checkNotNull(group.createDirectory("media"))
            val owned = media.add("video-01.mp4", "first")
            val shared = media.add("video-02.mp4", "second")
            val other = media.add("video-03.mp4", "third")
            val reopened = PostArchiveLibrary(isolated, edits = context.appContainer.postEdits)
            assertEquals(tree, reopened.selectedFolder())
            val index = reopened.scan(tree)
            assertFalse(index.unavailable)
            assertFalse(index.incomplete)
            val docs = index.archives.filter { it.parentUri == directory.uri || it.parentUri == group.uri }
                .associateBy(IndexedPostArchive::markdownUri)
            assertEquals(setOf(legacy.uri, stale.uri, old.uri, flat.uri, grouped.uri), docs.keys)
            assertEquals(setOf(stale.uri, old.uri, flat.uri, grouped.uri), docs.filterValues { it.canDelete }.keys)
            for (document in listOf(old, flat)) {
                val opened = readPostMarkdown(checkNotNull(resolver.openInputStream(document.uri)),
                    checkNotNull(document.name), null) { null }
                assertEquals(if (document == old) "散步" else "日出", opened.text)
                assertEquals("https://x.com/example/status/1", opened.sourceUrl)
            }
            assertFalse(docs.getValue(legacy.uri).canDelete)
            assertFalse(reopened.delete(tree, docs.getValue(legacy.uri)))
            val changed = docs.getValue(stale.uri)
            assertTrue(changed.canDelete)
            stale.write("替換後的普通筆記\n\n$source\n\n")
            assertFalse(reopened.delete(tree, changed))
            assertTrue(reopened.delete(tree, docs.getValue(old.uri)))
            assertTrue(reopened.delete(tree, docs.getValue(flat.uri)))
            assertTrue(reopened.delete(tree, docs.getValue(grouped.uri)))
            assertFalse(owned.exists())
            assertFalse(old.exists())
            assertFalse(flat.exists())
            assertFalse(grouped.exists())
            assertEquals("私人筆記", plain.read())
            assertEquals("$source\n\n", bare.read())
            assertEquals("替換後的普通筆記\n\n$source\n\n", stale.read())
            assertEquals("# 我的筆記\n\n不要刪", article.read())
            assertEquals("[保留](media/video-02.mp4)", sibling.read())
            assertEquals("second", shared.read())
            assertEquals("third", other.read())
            val refreshed = PostArchiveLibrary(isolated, edits = context.appContainer.postEdits).scan(tree)
            assertNotNull(refreshed.archives.singleOrNull { it.markdownUri == legacy.uri && it.text == "舊文" })
        } finally {
            context.deleteSharedPreferences(run)
            check(directory.delete())
        }
    }
}
