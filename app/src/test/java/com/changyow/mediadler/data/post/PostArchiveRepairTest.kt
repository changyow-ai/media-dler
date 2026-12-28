package com.changyow.mediadler.data.post

import com.changyow.mediadler.core.model.VideoQuality
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.rules.TemporaryFolder

class PostArchiveRepairTest {
    @get:Rule val root = TemporaryFolder()
    private val first = PostMedia("https://example.test/first.mp4", PostMediaKind.VIDEO)
    private val photo = PostMedia("https://example.test/picture.png", PostMediaKind.IMAGE)
    private val last = PostMedia("https://example.test/last.mp4", PostMediaKind.VIDEO)
    private val post = SocialPost("https://x.com/i/status/123", "Original", media = listOf(first, photo, last))
    private val failures = mutableSetOf<String>()
    private val requests = mutableListOf<Pair<String, VideoQuality>>()

    private fun openStore() = PostArchiveStore(root.root) { media, directory, name, quality ->
        requests += media.url to quality
        if (media.url in failures) throw IOException("Offline")
        val image = media.kind == PostMediaKind.IMAGE
        val file = File(directory, name + if (image) ".png" else ".mp4")
        file.writeText(media.url.substringAfterLast('/').substringBefore('?'))
        PostArchiveMedia("media/${file.name}", if (image) "image/png" else "video/mp4")
    }

    @Test fun fillsOnlySelectedFailuresInPlaceAfterRestartAndSignatureRotation() = runBlocking {
        failures += first.url
        val saved = openStore().save(post, "Keep me", videoQuality = VideoQuality.P480,
            selection = post.mediaSelection(intArrayOf(1)))
        assertEquals(listOf(first.url, last.url), requests.map { it.first })
        val existing = saved.media.single().relativePath
        assertTrue(saved.canRepair)
        assertTrue("未勾選" in assertNotNull(saved.mediaWarning))
        assertTrue("未能儲存" in assertNotNull(saved.mediaWarning))
        requests.clear()

        val refreshed = first.copy(url = "${first.url}?signature=renewed")
        openStore().repair(saved.id, post.copy(media = listOf(refreshed, photo, last)))
        val store = openStore()
        val repaired = store.list().single()
        assertEquals(listOf(refreshed.url to VideoQuality.P480), requests)
        assertEquals(saved.id, repaired.id)
        assertEquals(saved.createdAt, repaired.createdAt)
        assertEquals("Keep me", repaired.note)
        assertEquals(VideoQuality.P480, repaired.videoQuality)
        assertEquals(existing, repaired.media.last().relativePath)
        assertEquals(listOf("first.mp4", "last.mp4"), repaired.media.map {
            assertNotNull(store.mediaFile(saved.id, it.relativePath)).readText()
        })
        assertFalse(repaired.canRepair)
        assertEquals(0, repaired.missingVideos)
        assertTrue("未勾選" in assertNotNull(repaired.mediaWarning))
        assertFalse("未能儲存" in assertNotNull(repaired.mediaWarning))
        assertEquals(repaired.mediaWarning, readIndexedArchiveHeader(
            assertNotNull(store.markdownFile(saved.id)).inputStream(), 4096,
        ).mediaWarning)
    }

    @Test fun mediaOnlyPostSurvivesTotalFailureAndRedeliveryOfAPartialRepair() = runBlocking {
        failures += listOf(first.url, photo.url)
        val original = post.copy(text = "", media = listOf(first, photo))
        val saved = openStore().save(original)
        assertTrue(saved.canRepair)
        assertTrue(saved.media.isEmpty())
        failures -= first.url
        val job = UUID.randomUUID().toString()
        val partial = openStore().repair(saved.id, original, job)
        assertEquals(1, partial.missingImages)
        assertEquals(0, partial.missingVideos)
        assertTrue(partial.media.single().isVideo)
        requests.clear()
        failures.clear()
        openStore().repair(saved.id, original, job)
        assertTrue(requests.isEmpty())
        openStore().repair(saved.id, original, UUID.randomUUID().toString())
        assertEquals(listOf(photo.url), requests.map { it.first })
        val complete = openStore().list().single()
        assertEquals(listOf(true, false), complete.media.map { it.isVideo })
        assertNull(complete.mediaWarning)
        assertFalse(complete.canRepair)
    }

    @Test fun changedSourceDoesNotOverwriteTheOriginalOrDownloadReplacementMedia() = runBlocking {
        failures += first.url
        for (changed in listOf(
            post.copy(sourceUrl = "https://x.com/i/status/456"),
            post.copy(text = "Edited"),
            post.copy(media = listOf(last, photo, first)),
            post.copy(media = listOf(first.copy(url = "https://example.test/new.mp4"), photo, last)),
            post.copy(media = listOf(first.copy(url = "${first.url}?id=other"), photo, last)),
        )) {
            val saved = openStore().save(post)
            requests.clear()
            openStore().repair(saved.id, changed)
            assertTrue(requests.isEmpty())
            val store = openStore()
            val current = assertNotNull(store.load(saved.id))
            assertTrue(current.sourceChanged)
            assertEquals(post.text, current.text)
            assertEquals(post.sourceUrl, current.sourceUrl)
            assertEquals(saved.media, current.media)
            assertTrue("原文附件已變更" in assertNotNull(store.markdownFile(saved.id)).readText())
        }
    }

    @Test fun delayedSaveWithAllItemsSelectedRejectsChangesSincePreview() = runBlocking {
        val selection = post.mediaSelection(intArrayOf())
        val store = openStore()
        assertFailsWith<IllegalStateException> {
            store.save(post.copy(media = listOf(last, photo, first)), selection = selection)
        }
        assertTrue(requests.isEmpty())
        assertTrue(store.list().isEmpty())
    }

    @Test fun preservesInlineArticleImagesWhileInsertingTheMissingVideoBetweenThem() = runBlocking {
        val cover = PostMedia("https://example.test/cover.png", PostMediaKind.IMAGE)
        val article = PostArticle("https://x.com/i/article/77", "Story", listOf(
            PostArticleBlock.Media(cover.url), PostArticleBlock.Text("Before"),
            PostArticleBlock.Media(first.url), PostArticleBlock.Text("After"), PostArticleBlock.Media(photo.url),
        ))
        val original = post.copy(media = listOf(cover, first, photo), article = article)
        failures += first.url
        val saved = openStore().save(original)
        requests.clear()
        failures.clear()
        openStore().repair(saved.id, original)
        assertEquals(listOf(first.url), requests.map { it.first })
        val store = openStore()
        val repaired = assertNotNull(store.load(saved.id))
        assertTrue(repaired.mainMedia.isEmpty())
        val video = assertNotNull(repaired.article).mediaPaths.single()
        val text = assertNotNull(store.articleMarkdownFile(saved.id)).readText()
        assertEquals(listOf(
            "![圖片 1](data:image/png;base64,Y292ZXIucG5n)", "Before",
            "[影片 1]($video)", "After", "![圖片 2](data:image/png;base64,cGljdHVyZS5wbmc=)",
        ), text.lineSequence().filter(String::isNotBlank).drop(2).toList())
        assertFalse("media/video-" in assertNotNull(store.markdownFile(saved.id)).readText())
    }

    @Test fun reimportAfterLocalRemovalPreservesPublicationAndRepairsInlineArticle() = runBlocking {
        val article = PostArticle("https://x.com/i/article/77", "Story",
            listOf(PostArticleBlock.Media(photo.url), PostArticleBlock.Media(first.url)))
        val original = post.copy(media = listOf(photo, first), article = article)
        failures += first.url
        val store = openStore()
        val saved = store.save(original, "original")
        val receipt = File(root.root, "${saved.id}/public-1.json").apply { writeText("retained") }
        val zip = ByteArrayOutputStream()
        store.exportZip(saved.id, zip)
        assertTrue(store.removeLocal(saved.id))
        assertTrue(store.importZip(zip.toByteArray().inputStream(), root.root))
        assertFalse(store.importZip(zip.toByteArray().inputStream(), root.root))
        assertEquals(saved, store.list().single())
        assertEquals("retained", receipt.readText())
        store.updateMetadata(saved.id) { PostMetadata("private", "category") }
        failures.clear()
        requests.clear()
        val repaired = openStore().repair(saved.id, original)
        assertEquals(listOf(first.url), requests.map { it.first })
        assertEquals("private", repaired.note)
        assertEquals("original", repaired.publicationNote)
        assertEquals("category", repaired.category)
        val text = assertNotNull(store.articleMarkdownFile(saved.id)).readText()
        assertTrue("cGljdHVyZS5wbmc=" in text && "media/video-01.mp4" in text)
    }

    @Test fun legacyMissingCountsRemainReadableWithoutGuessingWhichAttachmentFailed() = runBlocking {
        val id = UUID.randomUUID().toString()
        val directory = root.newFolder(id)
        File(directory, "post.md").writeText("Original\n\n來源：<https://x.com/i/status/123>\n")
        File(directory, "archive.json").writeText("""
            {"id":"$id","sourceUrl":"https://x.com/i/status/123","text":"Original","author":null,
             "note":"Legacy","createdAt":1,"media":[],"missingVideos":1}
        """.trimIndent())
        val saved = assertNotNull(openStore().load(id))
        assertEquals("Legacy", saved.note)
        assertFalse(saved.canRepair)
        assertTrue("未能儲存" in assertNotNull(saved.mediaWarning))
    }
}
