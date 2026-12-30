package com.changyow.mediadler.data.post

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files
import java.security.MessageDigest
import java.util.Base64
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.rules.TemporaryFolder

internal fun unpackPostZip(bytes: ByteArray): Map<String, ByteArray> = buildMap {
    ZipInputStream(bytes.inputStream()).use { zip ->
        while (true) {
            val entry = zip.nextEntry ?: break
            put(entry.name, zip.readBytes())
        }
    }
}

internal fun packPostZip(files: Map<String, ByteArray>): ByteArray {
    val zip = ByteArrayOutputStream()
    ZipOutputStream(zip).use { output ->
        for ((name, content) in files) {
            output.putNextEntry(ZipEntry(name))
            output.write(content)
            output.closeEntry()
        }
    }
    return zip.toByteArray()
}

class PostArchiveZipTest {
    @get:Rule val folder = TemporaryFolder()

    private val id = UUID.randomUUID().toString()
    private val video = PostArchiveMedia("media/video-01.mp4", "video/mp4")
    private val post = PostArchive(id, "https://x.com/example/status/1", "內文", "作者", "私人備註", 1, listOf(video),
        article = PostArchiveArticle("旅行", emptyList()), category = "遊記", labels = PostLabels("旅遊清單"))

    private suspend fun source(
        archive: PostArchive = post, article: String = "文章", clip: String = "影片",
    ): PostArchiveZip.Source {
        val directory = folder.newFolder()
        check(File(directory, "media").mkdir())
        File(directory, video.relativePath).writeText(clip)
        File(directory, "article.md").writeText("# 旅行\n\n來源：<https://x.com/i/article/9>\n\n$article\n")
        File(directory, "post.md").outputStream().use { PostArchiveMarkdown.write(archive, directory, it) }
        return PostArchiveZip.Source(archive, directory, "App 內")
    }

    @Test fun preservesDivergentCopiesAndReportsUnreadableSourcesWithoutExportingUnrelatedFiles() = runBlocking<Unit> {
        val original = source()
        File(original.directory, "private.db").writeText("private")
        File(original.directory, "media/video-02.mp4").writeText("unlinked")
        val unreadable = source()
        check(File(unreadable.directory, video.relativePath).delete())
        val unverified = original.copy(source = "未核實", version = null)
        val sources = listOf(original, original.copy(source = "掃描"), source(post.copy(note = "其他備註")),
            source(post.copy(createdAt = 2)), source(article = "另一篇文章"), source(clip = "其他影片"),
            source(post.copy(category = "戶外")), source(post.copy(labels = PostLabels("其他標題"))),
            unverified, unverified, unreadable, original.copy(archive = post.copy(createdAt = -1), source = "日期異常"))
        val output = ByteArrayOutputStream()
        val failure = PostArchiveZip.Failure("外部", null, "無法讀取")
        val saved = PostArchiveZip.writeLibrary(sources, output, listOf(failure))
        assertEquals(2, saved.version)
        assertEquals(9, saved.count)
        assertEquals(9, saved.items.size)
        assertEquals(3, saved.unreadable.size)
        assertEquals(failure, saved.unreadable.first())
        assertTrue(video.relativePath in saved.unreadable[1].reason)
        assertEquals("日期異常", saved.unreadable.last().source)
        assertEquals("App 內", saved.items.first().source)
        assertEquals(id, saved.items.first().originalId)
        assertEquals("$id/1", saved.items.first().version)
        assertEquals(2, saved.items.count { it.version == null })
        val zip = folder.newFile().apply { writeBytes(output.toByteArray()) }
        ZipFile(zip).use { files ->
            val read = PostArchiveZip.inspect(files)
            assertEquals(saved, read)
            assertEquals(28, files.size())
            val first = read.items.first()
            assertEquals(setOf("post.md", "article.md", video.relativePath), first.sha256.keys)
            val rekeyed = post.copy(id = UUID.randomUUID().toString(), originalId = id)
            assertTrue(first.matches(rekeyed, PostArchiveZip.hashes(post, original.directory)))
            assertFalse(first.matches(post.copy(category = null), first.sha256))
            assertFalse(first.matches(post.copy(labels = PostLabels()), first.sha256))
            assertFalse(first.matches(post, read.items[3].sha256))
            val target = folder.newFolder()
            assertEquals(post, PostArchiveZip.restore(files, first, target))
            assertEquals("影片", File(target, video.relativePath).readText())
            assertTrue("文章" in File(target, "article.md").readText())
        }
        val single = folder.newFile()
        PostArchiveZip.write(post, original.directory, single.outputStream())
        ZipFile(single).use { files ->
            val read = PostArchiveZip.inspect(files)
            assertTrue(saved.backupId != read.backupId)
            assertEquals(saved.items.first(), read.items.single())
        }
    }

    @Test fun redactsNotesFromMarkdownAndManifestWithoutChangingTheOriginal() = runBlocking<Unit> {
        val source = source(post.copy(publicationNote = "舊備註", repairJobId = "private-id"),
            article = "> **我的備註**\n>\n> 文章筆記  \n\n公開段落")
        val output = ByteArrayOutputStream()
        val result = PostArchiveZip.writeLibrary(listOf(source), output, includeNotes = false)
        val files = unpackPostZip(output.toByteArray())
        for (content in files.values) {
            for (secret in listOf("私人備註", "舊備註", "文章筆記", "private-id")) {
                assertFalse(secret in content.decodeToString())
            }
        }
        assertTrue("公開段落" in files.getValue("posts/1/article.md").decodeToString())
        assertEquals(post.copy(note = null, publicationNote = null), result.items.single().archive)
        assertEquals(result.items.single().archive, PostArchiveZip.restore(output.toByteArray().inputStream(), folder.newFolder()))
        assertTrue("私人備註" in File(source.directory, "post.md").readText())
        assertTrue("文章筆記" in File(source.directory, "article.md").readText())
    }

    @Test fun missingAndDamagedPostsLeaveOtherSelectionsRestorable() = runBlocking<Unit> {
        val output = ByteArrayOutputStream()
        PostArchiveZip.writeLibrary(listOf(source(), source(article = "另一篇"), source(clip = "不同影片")), output)
        val changed = unpackPostZip(output.toByteArray()) - "posts/1/media/video-01.mp4" +
            ("posts/2/article.md" to "壞了".toByteArray())
        val zip = folder.newFile().apply { writeBytes(packPostZip(changed)) }
        ZipFile(zip).use { files ->
            val (missing, corrupt, complete) = PostArchiveZip.inspect(files).items
            val missingError = assertFailsWith<IllegalArgumentException> {
                PostArchiveZip.restore(files, missing, folder.newFolder())
            }
            assertTrue(video.relativePath in missingError.message!!)
            val corruptError = assertFailsWith<IllegalArgumentException> {
                PostArchiveZip.restore(files, corrupt, folder.newFolder())
            }
            assertTrue("article.md" in corruptError.message!!)
            val target = folder.newFolder()
            assertEquals(post, PostArchiveZip.restore(files, complete, target))
            assertEquals("不同影片", File(target, video.relativePath).readText())
        }
    }

    @Test fun cancellingSelectionRemovesTheTemporaryZip() = runBlocking<Unit> {
        val output = ByteArrayOutputStream()
        PostArchiveZip.writeLibrary(listOf(source()), output)
        val cache = folder.newFolder()
        assertFailsWith<CancellationException> {
            withPostZip(output.toByteArray().inputStream(), cache) { backup ->
                assertEquals(id, backup.items.single().originalId)
                throw CancellationException()
            }
        }
        assertTrue(checkNotNull(cache.list()).isEmpty())
    }

    @Test fun readsVersionOneAndChecksItsOriginalRootLevelFileDigest() = runBlocking<Unit> {
        val markdown = "舊貼文\n\n來源：<https://x.com/example/status/1>\n".toByteArray()
        val hash = Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-256").digest(markdown))
        val metadata = """
            {"version":1,"archive":{"id":"$id","sourceUrl":"https://x.com/example/status/1",
            "text":"舊貼文","author":null,"note":null,"createdAt":1,"media":[]},"sha256":{"post.md":"$hash"}}
        """.trimIndent()
        val files = mapOf("archive.json" to metadata.toByteArray(), "post.md" to markdown)
        val target = folder.newFolder()
        val saved = PostArchiveZip.restore(packPostZip(files).inputStream(), target)
        assertEquals(id, saved.id)
        assertEquals("舊貼文", saved.text)
        assertContentEquals(markdown, File(target, "post.md").readBytes())
        assertFailsWith<IllegalArgumentException> {
            PostArchiveZip.restore(packPostZip(files + ("post.md" to "changed".toByteArray())).inputStream(), folder.newFolder())
        }
    }

    @Test fun restoresAnUnlistedShareOnlyWhenAllReferencedFilesArePresent() = runBlocking<Unit> {
        val source = "來源：<https://x.com/example/status/1>"
        val post = "內文\n\n[X 文章：旅行](article.md)\n\n> **我的備註**\n>\n> 記得帶水  \n\n作者：旅人  \n$source\n\n"
        val article = "# 旅行\n\n來源：<https://x.com/i/article/9>\n\n步道\n\n[影片 1](media/video-01.mp4)\n\n"
        val files = mapOf("post.md" to post.toByteArray(), "article.md" to article.toByteArray(),
            video.relativePath to "video".toByteArray())
        val storage = folder.newFolder()
        val cache = folder.newFolder()
        val store = PostArchiveStore(storage) { _, _, _, _ -> error("離線還原不應下載影片") }
        suspend fun restore(bytes: ByteArray) = store.importZip(bytes.inputStream(), cache)
        val share = packPostZip(files)
        assertTrue(restore(share))
        assertFalse(restore(share))
        val saved = store.list(refresh = true).single()
        assertEquals("內文", saved.text)
        assertEquals("記得帶水", saved.note)
        assertEquals("旅人", saved.author)
        assertEquals("https://x.com/example/status/1", saved.sourceUrl)
        assertEquals(PostArchiveArticle("旅行", listOf(video.relativePath)), saved.article)
        suspend fun reject(bytes: ByteArray) {
            assertFailsWith<IllegalArgumentException> { restore(bytes) }
            assertEquals(listOf(saved), store.list(refresh = true))
            assertEquals(article, store.articleMarkdownFile(saved.id)?.readText())
            assertEquals("video", store.mediaFile(saved.id, video.relativePath)?.readText())
            assertTrue(checkNotNull(cache.list()).isEmpty())
        }
        reject(packPostZip(files - "post.md"))
        reject(packPostZip(files - "article.md"))
        reject(packPostZip(files - video.relativePath))
        reject(packPostZip(files + ("archive.json" to "{".toByteArray())))
        reject(packPostZip(files + ("../other" to "extra".toByteArray())))
        reject(packPostZip(files + ("media/video-02.mp4" to "extra".toByteArray())))
        reject(packPostZip(mapOf("post.md" to "筆記\n$source\n".toByteArray())))
        reject(packPostZip(mapOf("post.md" to "$source\n\n".toByteArray())))
        val duplicate = packPostZip(files + ("pozt.md" to post.toByteArray())).toString(Charsets.ISO_8859_1)
            .replace("pozt.md", "post.md").toByteArray(Charsets.ISO_8859_1)
        reject(duplicate)
    }

    @Test fun restoresImagesLargerThanTheMarkdownPreviewLimitAndBothPaddingLengths() = runBlocking<Unit> {
        val root = Files.createTempDirectory("post-images-").toFile()
        try {
            val media = (1..3).map { PostArchiveMedia("media/image-0$it.png", "image/png") }
            val archive = PostArchive(UUID.randomUUID().toString(), "https://x.com/example/status/1",
                "原文", null, null, 1, media)
            check(File(root, "media").mkdir())
            RandomAccessFile(File(root, media[0].relativePath), "rw").use { file ->
                file.seek(36_000_002)
                file.write(42)
            }
            File(root, media[1].relativePath).writeBytes(byteArrayOf(17))
            File(root, media[2].relativePath).writeBytes(byteArrayOf(13, 14))
            File(root, "post.md").outputStream().buffered().use { PostArchiveMarkdown.write(archive, root, it) }
            val zip = File(root, "images.zip")
            zip.outputStream().use { PostArchiveZip.write(archive, root, it) }
            val target = File(root, "restored").apply { mkdir() }
            assertEquals(archive, zip.inputStream().use { PostArchiveZip.restore(it, target) })
            for (image in media) {
                assertContentEquals(File(root, image.relativePath).readBytes(), File(target, image.relativePath).readBytes())
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun rejectsMissingChangedOrUnexpectedFilesBeforePublishing() = runBlocking<Unit> {
        val root = Files.createTempDirectory("post-zip-").toFile()
        try {
            val id = UUID.randomUUID().toString()
            val video = PostArchiveMedia("media/video-01.mp4", "video/mp4")
            val archive = PostArchive(id, "https://x.com/example/status/1", "內文", "作者", "備註", 1, listOf(video))
            val source = File(root, "original")
            check(File(source, "media").mkdirs())
            File(source, video.relativePath).writeText("video")
            File(source, "post.md").outputStream().use { PostArchiveMarkdown.write(archive, source, it) }
            val bytes = ByteArrayOutputStream()
            PostArchiveZip.write(archive, source, bytes)
            val entries = unpackPostZip(bytes.toByteArray())
            val videoPath = "posts/1/${video.relativePath}"
            assertEquals(setOf("archive.json", "posts/1/post.md", videoPath), entries.keys)
            val metadata = entries.getValue("archive.json").decodeToString()
            assertTrue(id in metadata)
            suspend fun reject(files: Map<String, ByteArray>) {
                val staging = Files.createTempDirectory(root.toPath(), "restore-").toFile()
                assertFailsWith<IllegalArgumentException> {
                    PostArchiveZip.restore(packPostZip(files).inputStream(), staging)
                }
                assertFalse(File(root, "outside").exists())
            }
            reject(entries - "archive.json")
            reject(entries + ("archive.json" to metadata.replace("\"version\":2", "\"version\":99").toByteArray()))
            reject(entries + ("archive.json" to metadata.replace("\"count\":1", "\"count\":2").toByteArray()))
            reject(entries + ("archive.json" to metadata.replace("\"createdAt\":1,", "\"createdAt\":-1,").toByteArray()))
            reject(entries + ("archive.json" to metadata.replace("\"media\":[", "\"labels\":{\"tags\":[\"單一\"]},\"media\":[").toByteArray()))
            reject(entries + ("archive.json" to metadata.replace("posts/1", "../outside").toByteArray()))
            val duplicate = packPostZip(entries + ("posts/1/pozt.md" to "duplicate".toByteArray()))
                .toString(Charsets.ISO_8859_1).replace("pozt.md", "post.md").toByteArray(Charsets.ISO_8859_1)
            assertFailsWith<IllegalArgumentException> {
                PostArchiveZip.restore(duplicate.inputStream(), folder.newFolder())
            }
            reject(entries - videoPath)
            reject(entries + (videoPath to "other".toByteArray()))
            reject(entries + ("posts/1/post.md" to "其他內容".toByteArray()))
            reject(entries + ("../outside" to "unexpected".toByteArray()))
            reject(entries + ("archive.json" to metadata.replace(video.relativePath, "../outside").toByteArray()))
            reject(entries + ("archive.json" to metadata.replace(id, "../outside").toByteArray()))
        } finally {
            root.deleteRecursively()
        }
    }
}
