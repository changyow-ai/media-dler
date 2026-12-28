package com.changyow.mediadler.data.post

import android.content.ContentUris
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import androidx.documentfile.provider.DocumentFile
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.changyow.mediadler.core.model.AppSettings
import com.changyow.mediadler.core.model.StorageMode
import com.changyow.mediadler.core.model.VideoQuality
import com.changyow.mediadler.core.repo.SettingsRepository
import com.changyow.mediadler.data.storage.MediaStoreStorage
import com.changyow.mediadler.data.storage.SafStorage
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PostRepairPublicationTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val resolver = context.contentResolver
    private val id = UUID.randomUUID().toString()
    private val title = "Repair test"
    private val folder = "$title [$id]"
    private val treeUri = InstrumentationRegistry.getArguments().getString("treeUri")
    private val settings = object : SettingsRepository {
        override val settings = MutableStateFlow(AppSettings(
            storageMode = if (treeUri == null) StorageMode.DOWNLOADS else StorageMode.SAF,
            safTreeUri = treeUri,
        ))

        override suspend fun update(transform: (AppSettings) -> AppSettings) {
            settings.value = transform(settings.value)
        }
    }
    private val fetched = mutableListOf<String>()
    private val failures = mutableSetOf<String>()
    private val first = PostMedia("https://example.invalid/first", PostMediaKind.IMAGE)
    private val last = PostMedia("https://example.invalid/last", PostMediaKind.IMAGE)
    private val clip = PostMedia("https://example.invalid/clip.mp4", PostMediaKind.VIDEO)
    private val post = SocialPost("https://x.com/example/status/123456789", title)
    private lateinit var root: File
    private lateinit var store: PostArchiveStore
    private lateinit var publisher: PostArchivePublisher

    @Before fun setUp() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("disposablePostFixture") == "true")
        assumeTrue(Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
        root = Files.createTempDirectory(context.cacheDir.toPath(), "repair-test-").toFile()
        reopen()
    }

    private fun reopen() {
        store = PostArchiveStore(root) { item, directory, name, quality ->
            fetched += item.url
            assertEquals(VideoQuality.P720, quality)
            if (item.url in failures) throw IOException("Fixture download unavailable")
            val video = item.kind == PostMediaKind.VIDEO
            val file = File(directory, if (video) "$name.mp4" else "$name.png")
            file.writeText(item.url.substringAfterLast('/'))
            PostArchiveMedia("media/${file.name}", if (video) "video/mp4" else "image/png")
        }
        publisher = PostArchivePublisher(context, settings, MediaStoreStorage(context), SafStorage(context), root, store)
    }

    private fun safDirectory(): DocumentFile? = treeUri?.let {
        requireNotNull(DocumentFile.fromTreeUri(context, Uri.parse(it))).findFile("Social Posts")?.findFile(folder)
    }

    @Suppress("DEPRECATION")
    private fun downloads(): List<Uri> {
        val path = "Download/media-dler/Social Posts/$folder/"
        val collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI
        val where = "${MediaStore.Downloads.OWNER_PACKAGE_NAME}=? AND ${MediaStore.Downloads.RELATIVE_PATH} IN (?,?)"
        return checkNotNull(resolver.query(
            MediaStore.setIncludePending(collection), arrayOf(MediaStore.Downloads._ID), where,
            arrayOf(context.packageName, path, "${path}media/"), null,
        )).use { rows ->
            buildList {
                while (rows.moveToNext()) add(ContentUris.withAppendedId(collection, rows.getLong(0)))
            }
        }
    }

    private fun publishedCount(): Int {
        if (treeUri == null) return downloads().size
        return safDirectory()?.listFiles()?.sumOf { if (it.isDirectory) it.listFiles().size else 1 } ?: 0
    }

    @After fun tearDown() {
        if (!::root.isInitialized) return
        try {
            if (treeUri != null) safDirectory()?.let { check(it.delete()) }
            else for (uri in downloads()) resolver.delete(uri, null, null)
        } finally {
            check(root.deleteRecursively())
        }
    }

    private fun read(uri: Uri): String = checkNotNull(resolver.openInputStream(uri)).bufferedReader().use { it.readText() }

    private suspend fun open(uri: Uri, name: String, videos: Map<String, Uri>): PostMarkdownDocument {
        val directory = Files.createTempDirectory(root.toPath(), "decoded-").toFile()
        return readPostMarkdown(checkNotNull(resolver.openInputStream(uri)), name, directory, videos::get)
    }

    @Test fun firstSuccessfulVideoReusesLegacyPublicationAndOriginalFolder() = runBlocking {
        val skipped = PostMedia("https://example.invalid/skip", PostMediaKind.IMAGE)
        val original = post.copy(media = listOf(first, clip, skipped, last))
        failures += clip.url
        val saved = store.save(original, "keep me", id, VideoQuality.P720, selection = original.mediaSelection(intArrayOf(2)))
        val markdown = Uri.parse(publisher.publish(saved).uri)
        assertEquals(1, publishedCount())
        assertEquals(listOf(first.url, clip.url, last.url), fetched)
        assertTrue(read(markdown).contains("1 部影片未能儲存"))
        assertTrue(read(markdown).contains("1 個附件未勾選"))
        val journal = File(root, "$id/public-1.json")
        val previous = Json.parseToJsonElement(journal.readText()).jsonObject
        journal.writeText(JsonObject(previous - "postDigest" - "replacingDigest").toString())
        settings.update { it.copy(storageMode = StorageMode.SAF, safTreeUri = null) }
        failures.clear()
        reopen()
        val repaired = publisher.repair(id, original)
        assertEquals(saved.id, repaired.id)
        assertEquals(saved.createdAt, repaired.createdAt)
        assertEquals(saved.note, repaired.note)
        assertFalse(repaired.canRepair)
        reopen()
        assertEquals(markdown, Uri.parse(publisher.publish(saved).uri))
        assertEquals(markdown, Uri.parse(publisher.publish(repaired).uri))
        assertEquals(2, publishedCount())
        assertEquals(listOf(first.url, clip.url, last.url, clip.url), fetched)
        val files = requireNotNull(publisher.publishedFiles(id))
        assertEquals(markdown, files.markdown)
        val doc = open(markdown, "post.md", files.videos)
        assertEquals("keep me", doc.note)
        assertEquals("1 個附件未勾選。", doc.mediaWarning)
        assertEquals(listOf("first", "clip.mp4", "last"), doc.attachments.map { item ->
            val uri = requireNotNull(item.uri)
            if (item.isVideo) read(uri) else File(requireNotNull(uri.path)).readText()
        })
        assertEquals(read(markdown), requireNotNull(store.markdownFile(id)).readText())
        assertTrue(publisher.delete(id))
        assertEquals(0, publishedCount())
    }

    @Test fun externalOnlyArticleAndVideoReopenAfterRepairAndDeleteByReceipt() = runBlocking {
        val article = PostArticle("https://x.com/i/article/234567890", "Example", listOf(
            PostArticleBlock.Text("Before"), PostArticleBlock.Media(first.url),
            PostArticleBlock.Media(clip.url), PostArticleBlock.Text("After"),
        ))
        val original = post.copy(media = listOf(first, clip), article = article)
        failures += first.url
        val saved = store.save(original, "original note", id, VideoQuality.P720)
        publisher.publish(saved)
        val before = requireNotNull(publisher.publishedFiles(id))
        assertEquals("clip.mp4", read(before.videos.values.single()))
        failures.clear()
        val repaired = publisher.repair(id, original)
        publisher.publish(repaired)
        assertEquals(listOf(first.url, clip.url, first.url), fetched)
        assertTrue(publisher.removeLocal(id))
        reopen()
        assertNull(store.load(id))
        assertTrue(store.list().isEmpty())
        assertNull(store.markdownFile(id))
        assertNull(store.articleMarkdownFile(id))
        assertNull(store.mediaFile(id, saved.media.single { it.isVideo }.relativePath))
        assertEquals(3, publishedCount())
        val indexed = requireNotNull(publisher.locations().getValue(id).external)
        assertEquals("original note", indexed.note)
        val files = requireNotNull(publisher.publishedFiles(id))
        assertEquals(before.markdown, files.markdown)
        assertEquals(before.article, files.article)
        assertEquals(before.videos, files.videos)
        val main = open(files.markdown, "post.md", files.videos)
        assertEquals("Example", main.articleTitle)
        assertNull(main.mediaWarning)
        val body = open(requireNotNull(files.article), "article.md", files.videos)
        assertEquals(listOf("Before", "first", "clip.mp4", "After"), body.sections.map { section ->
            when (section) {
                is PostMarkdownSection.Paragraph -> section.text
                is PostMarkdownAttachment -> {
                    val uri = requireNotNull(section.uri)
                    if (section.isVideo) read(uri) else File(requireNotNull(uri.path)).readText()
                }
            }
        })
        assertTrue(publisher.delete(id))
        reopen()
        assertFalse(id in publisher.locations())
        assertEquals(0, publishedCount())
    }

    @Test fun localRepairDoesNotPublishAnImportedArchiveOrLaterNoteEdits() = runBlocking {
        val original = post.copy(media = listOf(clip))
        failures += clip.url
        val saved = store.save(original, "initial", id, VideoQuality.P720)
        val zip = File(root, "local.zip")
        zip.outputStream().use { store.exportZip(saved.id, it) }
        assertTrue(store.delete(id))
        assertTrue(zip.inputStream().use { store.importZip(it, root) })
        failures.clear()
        val repaired = publisher.repair(id, original)
        publisher.publishRepair(id)
        assertEquals(0, publishedCount())
        assertFalse(id in publisher.locations())
        val markdown = Uri.parse(publisher.publish(repaired).uri)
        store.updateMetadata(id) { PostMetadata("private", "reading") }
        publisher.publishRepair(id)
        assertTrue("initial" in read(markdown))
        assertFalse("private" in read(markdown))
        assertEquals("private", requireNotNull(store.load(id)).note)
        assertTrue(publisher.delete(id))
    }

    @Test fun externalEditBlocksOverwriteAndDeleteEvenAtSameLength() = runBlocking {
        val original = post.copy(media = listOf(clip))
        failures += clip.url
        val archive = store.save(original, "keep me", id, VideoQuality.P720)
        val markdown = Uri.parse(publisher.publish(archive).uri)
        failures.clear()
        val repaired = publisher.repair(id, original)
        val initial = read(markdown)
        val replacement = initial.replace("keep me", "my note")
        assertTrue(replacement.contains("my note"))
        checkNotNull(resolver.openOutputStream(markdown, "wt")).use { it.write(replacement.toByteArray()) }
        assertTrue(runCatching { publisher.publish(repaired) }.isFailure)
        assertEquals(replacement, read(markdown))
        checkNotNull(resolver.openOutputStream(markdown, "wt")).use { it.write(initial.toByteArray()) }
        reopen()
        assertEquals(markdown, Uri.parse(publisher.publish(repaired).uri))
        assertEquals(2, publishedCount())
        assertEquals(listOf(clip.url, clip.url), fetched)
        val updated = read(markdown)
        assertEquals(requireNotNull(store.markdownFile(id)).readText(), updated)
        val edited = updated.replace("keep me", "my note")
        checkNotNull(resolver.openOutputStream(markdown, "wt")).use { it.write(edited.toByteArray()) }
        assertFalse(publisher.delete(id))
        assertEquals(edited, read(markdown))
        assertEquals("keep me", requireNotNull(store.load(id)).note)
    }

    @Test fun changedPostPreservesThePublishedFilesUntilTheOriginalReturns() = runBlocking {
        val original = post.copy(media = listOf(clip, first))
        failures += first.url
        val saved = store.save(original, "keep me", id, VideoQuality.P720)
        publisher.publish(saved)
        val before = publisher.publishedFiles(id)
        fetched.clear()
        failures.clear()
        val changed = publisher.repair(id, original.copy(media = listOf(first, clip)))
        publisher.publish(changed)
        assertTrue(fetched.isEmpty())
        assertTrue(read(before.markdown).contains("原文附件已變更"))
        assertEquals(before, publisher.publishedFiles(id))
        val repaired = publisher.repair(id, original)
        assertEquals(listOf(first.url), fetched)
        val video = before.videos.values.single()
        checkNotNull(resolver.openOutputStream(video, "wt")).use { it.write("edit.mp4".toByteArray()) }
        assertTrue(runCatching { publisher.publish(repaired) }.isFailure)
        assertFalse(publisher.delete(id))
        assertEquals("edit.mp4", read(video))
        assertTrue(read(before.markdown).contains("原文附件已變更"))
        checkNotNull(resolver.openOutputStream(video, "wt")).use { it.write("clip.mp4".toByteArray()) }
        publisher.publish(repaired)
        assertFalse(read(before.markdown).contains("原文附件已變更"))
        assertEquals(before, publisher.publishedFiles(id))
        assertTrue(publisher.delete(id))
    }

    @Test fun conflictingVideoNameDoesNotGrantOwnershipOnFailedPublication() = runBlocking {
        val original = post.copy(media = listOf(clip))
        failures += clip.url
        val saved = store.save(original, "keep me", id, VideoQuality.P720)
        publisher.publish(saved)
        failures.clear()
        val repaired = publisher.repair(id, original)
        val uri = if (treeUri != null) {
            val media = checkNotNull(safDirectory()?.createDirectory("media"))
            checkNotNull(media.createFile("video/mp4", "video-01.mp4")).uri
        } else {
            checkNotNull(resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, android.content.ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, "video-01.mp4")
                put(MediaStore.Downloads.MIME_TYPE, "video/mp4")
                put(MediaStore.Downloads.RELATIVE_PATH, "Download/media-dler/Social Posts/$folder/media/")
            }))
        }
        checkNotNull(resolver.openOutputStream(uri, "wt")).use { it.write("mine.mp4".toByteArray()) }
        assertTrue(runCatching { publisher.publish(repaired) }.isFailure)
        assertTrue(publisher.delete(id))
        assertEquals("mine.mp4", read(uri))
    }
}
