package com.changyow.mediadler.data.post

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.zip.ZipInputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Rule
import org.junit.rules.TemporaryFolder

class ThreadPostArchiveTest {
    @get:Rule val root = TemporaryFolder()
    private val repeated = PostMedia("https://example.test/hidden.png?token=secret", PostMediaKind.IMAGE,
        headers = mapOf("Authorization" to "private-header"))
    private val video = PostMedia("https://example.test/movie.mp4", PostMediaKind.VIDEO)
    private val photo = PostMedia("https://example.test/photo.png", PostMediaKind.IMAGE)
    private val first = PostEntry("10", xStatusUrl("10"), "First", "@author", "2026-03-01T09:00:00Z",
        media = listOf(repeated))
    private val second = PostEntry("11", xStatusUrl("11"), "Next", "@author", replyTo = "10",
        quote = PostQuote(xStatusUrl("80"), "Quoted", "@speaker", "2026-02-27T16:00:00Z"),
        media = listOf(repeated, video, photo),
        article = PostArticle("https://x.com/i/article/99", "Story", listOf(
            PostArticleBlock.Text("Before"), PostArticleBlock.Media(repeated.url),
            PostArticleBlock.Text("Between"), PostArticleBlock.Media(repeated.url), PostArticleBlock.Text("End"),
        )), articleMedia = listOf(repeated, repeated))
    private val third = PostEntry("12", xStatusUrl("12"), "Last", "@author", replyTo = "11")
    private val thread = threadPost(listOf(first, second, third), interrupted = true)
    private val requested = mutableListOf<PostMedia>()
    private var offline = false

    private fun store() = PostArchiveStore(root.root) { media, directory, name, _ ->
        requested.add(media)
        if (offline && media == video) throw IOException("Offline")
        val movie = media.kind == PostMediaKind.VIDEO
        val file = File(directory, name + if (movie) ".mp4" else ".png")
        file.writeText(if (movie) name else name.repeat(1500))
        PostArchiveMedia("media/${file.name}", if (movie) "video/mp4" else "image/png")
    }

    @Test fun roundTripKeepsSelectedPositionsAndAllowsOnlyTheMissingClipToBeRepaired() = runBlocking<Unit> {
        val local = store()
        offline = true
        val saved = local.save(thread, "Memo", selection = thread.mediaSelection(intArrayOf(0, 4)))
        assertEquals(listOf(repeated, video, photo, repeated), requested)
        assertEquals(listOf(0, 2, 0), saved.entries.map { it.mediaCount })
        val bytes = ByteArrayOutputStream()
        local.exportZip(saved.id, bytes)
        ZipInputStream(bytes.toByteArray().inputStream()).use { zip ->
            while (zip.nextEntry != null) {
                val content = zip.readBytes().decodeToString()
                for (privateValue in listOf("private-header", "Authorization", "hidden.png", "token=secret")) {
                    assertFalse(privateValue in content)
                }
            }
        }
        assertTrue(local.delete(saved.id))
        val restored = store()
        assertTrue(restored.importZip(bytes.toByteArray().inputStream(), root.root))
        assertFalse(restored.importZip(bytes.toByteArray().inputStream(), root.root))
        assertEquals(saved, store().load(saved.id))
        offline = false
        requested.clear()
        val refreshed = threadPost(listOf(first.copy(author = "New name (@author)"), second, third), interrupted = true)
        val repaired = restored.repair(saved.id, refreshed)
        assertEquals(listOf(video), requested)
        assertEquals(first.author, repaired.entries.first().author)
        assertEquals(listOf("10", "11", "12"), repaired.entries.map { it.id })
        assertEquals(listOf(0, 3, 0), repaired.entries.map { it.mediaCount })
        assertEquals(second.quote, repaired.entries[1].quote)
        assertEquals(listOf(null, "10", "11"), repaired.entries.map { it.replyTo })
        assertTrue(repaired.threadInterrupted)
        val markdown = assertNotNull(restored.markdownFile(saved.id))
        val lines = markdown.readLines().filter { it.startsWith("![") || it.startsWith("[影片") ||
            it in listOf("First", "Next", "Last") }
        assertEquals(listOf("First", "Next", "![圖片 1]", "[影片 1]", "![圖片 2]", "Last"),
            lines.map { it.substringBefore("(") })
        val article = assertNotNull(restored.articleMarkdownFile(saved.id)).readText()
        assertTrue("Before\n\nBetween\n\n![圖片 1]" in article && "圖片 2" !in article)
        val header = readIndexedArchiveHeader(markdown.inputStream(), 4096)
        assertEquals("First\n\nNext\n\nLast", header.text)
        assertEquals(first.sourceUrl, header.sourceUrl)
        assertEquals(first.author, header.author)
        assertEquals("Story", header.articleTitle)
        assertEquals("Memo", header.note)
        assertTrue(header.isPostBackup)
        assertEquals(saved.id, header.ownedArchiveId("post.md", "@author First [${saved.id}]"))
        val complete = ByteArrayOutputStream()
        restored.exportZip(saved.id, complete)
        val target = root.newFolder()
        assertEquals(repaired, PostArchiveZip.restore(complete.toByteArray().inputStream(), target))
        assertEquals(markdown.readText(), File(target, "post.md").readText())
        assertEquals(article, File(target, "article.md").readText())
        for (item in repaired.mainMedia) {
            assertEquals(File(root.root, "${saved.id}/${item.relativePath}").readText(),
                File(target, item.relativePath).readText())
        }
    }

    @Test fun selectionCannotMoveToAnotherEntryOrAChangedQuote() = runBlocking<Unit> {
        val one = threadPost(listOf(first.copy(quote = second.quote)))
        val changed = threadPost(listOf(first.copy(quote = second.quote!!.copy(text = "Edited"))))
        assertFailsWith<IllegalStateException> {
            store().save(changed, selection = one.mediaSelection(intArrayOf()))
        }
        val moved = threadPost(listOf(first.copy(media = emptyList()),
            second.copy(media = listOf(repeated) + second.media), third), interrupted = true)
        assertFailsWith<IllegalStateException> {
            store().save(moved, selection = thread.mediaSelection(intArrayOf(0)))
        }
        assertTrue(requested.isEmpty())
    }

    @Test fun undatedReplyKeepsItsParentOnReopen() = runBlocking<Unit> {
        val reply = first.copy(replyTo = "9", publishedAt = null)
        val saved = store().save(threadPost(listOf(reply)))
        val entry = assertNotNull(store().load(saved.id)).entries.single()
        assertEquals("9", entry.replyTo)
        assertEquals(null, entry.publishedAt)
        assertFalse("時間：" in assertNotNull(store().markdownFile(saved.id)).readText())
    }

    @Test fun untrustedEntryCountsAndParentsAreRejectedBeforeImport() = runBlocking<Unit> {
        val saved = store().save(thread)
        val (rootEntry, reply, last) = saved.entries
        val original = ByteArrayOutputStream()
        PostArchiveZip.write(saved, File(root.root, saved.id), original)
        val files = unpackPostZip(original.toByteArray())
        val metadata = Json.decodeFromString<PostArchiveZip.Manifest>(files.getValue("archive.json").decodeToString())
        for (broken in listOf(
            listOf(rootEntry.copy(mediaCount = 9), reply, last),
            listOf(rootEntry.copy(id = "15"), reply, last),
            listOf(rootEntry.copy(mediaCount = 0), reply.copy(mediaCount = 4), last),
        )) {
            val item = metadata.items.single().copy(archive = saved.copy(entries = broken))
            val invalid = Json.encodeToString(metadata.copy(items = listOf(item))).toByteArray()
            assertFailsWith<IllegalArgumentException> {
                PostArchiveZip.restore(packPostZip(files + ("archive.json" to invalid)).inputStream(), root.newFolder())
            }
        }
    }
}
