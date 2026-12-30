package com.changyow.mediadler.data.post

import android.net.Uri
import android.os.Build
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.changyow.mediadler.appContainer
import com.changyow.mediadler.core.model.StorageMode
import com.changyow.mediadler.ui.post.exportPosts
import com.changyow.mediadler.ui.post.hasExternalConflict
import java.io.File
import java.nio.file.Files
import java.util.UUID
import java.util.zip.ZipFile
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PostPublishedLibraryTest {
    @Test fun exportAndRestoreConflictingDownloadsCopy() = runBlocking<Unit> {
        assumeTrue(InstrumentationRegistry.getArguments().getString("disposablePostFixture") == "true")
        assumeTrue(Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val library = PostArchiveLibrary(context)
        assumeTrue("需要未設定掃描資料夾的測試環境", library.selectedFolder() == null)
        val container = context.appContainer
        val store = container.postArchives
        val publisher = container.postArchivePublisher
        val edits = container.postEdits
        val settings = container.settingsRepository
        val previous = settings.settings.first()
        val root = Files.createTempDirectory(context.cacheDir.toPath(), "published-library-").toFile()
        val id = UUID.randomUUID().toString()
        val localNote = "local-note-$id"
        val externalNote = "published-note-$id"
        val warning = "1 個附件未勾選。"
        val skipped = PostMedia("https://example.invalid/unchecked.png", PostMediaKind.IMAGE)
        val thread = threadPost(listOf(
            PostEntry("60718", "https://x.com/i/status/60718", "午後散步", media = listOf(skipped)),
        ))
        var published: Uri? = null
        suspend fun export(name: String, includeNotes: Boolean = true): File {
            val file = File(root, "$name.zip")
            file.outputStream().use { context.exportPosts(it, null, includeNotes, library, null) }
            return file
        }
        fun ZipFile.copies(): List<PostArchiveZip.Item> {
            val manifest = PostArchiveZip.inspect(this)
            assertTrue(manifest.unreadable.none { it.originalId == id })
            return manifest.items.filter { it.originalId == id }
        }
        fun ZipFile.text(path: String) = getInputStream(requireNotNull(getEntry(path))).bufferedReader().use { it.readText() }

        try {
            settings.update { it.copy(storageMode = StorageMode.DOWNLOADS, safTreeUri = null) }
            val saved = store.save(thread, localNote, id, selection = thread.mediaSelection(intArrayOf(0)))
            val uri = Uri.parse(publisher.publish(saved).uri)
            published = uri
            fun readPublication() = checkNotNull(context.contentResolver.openInputStream(uri))
                .bufferedReader().use { it.readText() }
            assertEquals(uri, publisher.publishedFiles(id).markdown)
            val original = readPublication()
            assertTrue(localNote in original && warning in original)
            val identical = ZipFile(export("identical")).use { zip ->
                val item = zip.copies().single()
                assertEquals(localNote, item.archive.note)
                assertEquals("$id/${saved.createdAt}", item.version)
                assertEquals(original, zip.text(item.path("post.md")))
                item
            }

            edits.save(uri, PostMetadata(externalNote, null))
            val divergent = export("divergent")
            ZipFile(export("redacted", includeNotes = false)).use { zip ->
                val copies = zip.copies()
                assertEquals(2, copies.size)
                val manifest = zip.text("archive.json")
                assertFalse(localNote in manifest || externalNote in manifest)
                for (item in copies) {
                    assertNull(item.archive.note)
                    assertNull(item.archive.publicationNote)
                    val markdown = zip.text(item.path("post.md"))
                    assertTrue(warning in markdown)
                    assertFalse(localNote in markdown || externalNote in markdown || "我的備註" in markdown)
                }
            }
            assertEquals(original, checkNotNull(store.markdownFile(id)).readText())
            assertEquals(original, readPublication())
            assertEquals(externalNote, edits.external(uri)?.note)
            edits.forget(uri)
            assertTrue(publisher.removeLocal(id))
            assertNull(store.load(id))
            val location = publisher.locations().getValue(id)
            assertEquals(uri, location.external?.markdownUri)
            assertFalse(context.hasExternalConflict(identical, location, emptyList()))
            try {
                checkNotNull(context.contentResolver.openOutputStream(uri, "wt")).use { it.write("不是貼文".toByteArray()) }
                val unreadable = publisher.locations().getValue(id)
                assertNull(unreadable.external)
                assertTrue(context.hasExternalConflict(identical, unreadable, emptyList()))
                ZipFile(export("damaged")).use { zip ->
                    assertTrue(PostArchiveZip.inspect(zip).unreadable.any { it.originalId == id })
                }
            } finally {
                checkNotNull(context.contentResolver.openOutputStream(uri, "wt")).use { it.write(original.toByteArray()) }
            }
            ZipFile(divergent).use { zip ->
                val copies = zip.copies()
                assertEquals(2, copies.size)
                val local = copies.single { it.archive.note == localNote }
                val edited = copies.single { it.archive.note == externalNote }
                assertEquals(identical.sha256, local.sha256)
                assertNotEquals(local.sha256, edited.sha256)
                assertEquals(local.version, edited.version)
                assertEquals(warning, edited.archive.mediaWarning)
                val markdown = zip.text(edited.path("post.md"))
                assertTrue(externalNote in markdown && warning in markdown)
                assertFalse(localNote in markdown)
                val conflict = context.hasExternalConflict(edited, location, emptyList())
                assertTrue(conflict)
                var prompts = 0
                val backup = PostArchiveZip.openBackup(zip)
                assertFalse(store.restoreItem(backup, edited, root, preservePublished = conflict) {
                    prompts++
                    false
                })
                assertEquals(1, prompts)
                assertTrue(store.list(refresh = true).none { it.id == id || it.originalId == id })
                assertEquals(original, readPublication())
                assertTrue(store.restoreItem(backup, edited, root, preservePublished = conflict) {
                    prompts++
                    true
                })
                assertEquals(2, prompts)
                assertFalse(store.restoreItem(backup, edited, root, preservePublished = conflict) {
                    error("重複還原不應再次詢問")
                })
                val alternate = store.list(refresh = true).single { it.originalId == id }
                assertNotEquals(id, alternate.id)
                assertEquals(externalNote, alternate.note)
                assertEquals(warning, alternate.mediaWarning)
                assertEquals(markdown, checkNotNull(store.markdownFile(alternate.id)).readText())
                assertNull(store.load(id))
                assertEquals(uri, publisher.publishedFiles(id).markdown)
                assertEquals(original, readPublication())
            }
        } finally {
            try {
                published?.let(edits::forget)
                for (copy in store.list(refresh = true).filter { it.originalId == id }) check(store.delete(copy.id))
                check(publisher.delete(id))
            } finally {
                settings.update { it.copy(storageMode = previous.storageMode, safTreeUri = previous.safTreeUri) }
                check(root.deleteRecursively())
            }
        }
    }
}
