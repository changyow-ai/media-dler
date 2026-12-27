package com.changyow.mediadler.data.post

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

class PostArchiveZipTest {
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
            val entries = mutableMapOf<String, ByteArray>()
            ZipInputStream(bytes.toByteArray().inputStream()).use { zip ->
                while (true) {
                    val entry = zip.nextEntry ?: break
                    entries[entry.name] = zip.readBytes()
                }
            }
            assertEquals(setOf("archive.json", "post.md", video.relativePath), entries.keys)
            val metadata = entries.getValue("archive.json").decodeToString()
            assertTrue(id in metadata)
            suspend fun reject(files: Map<String, ByteArray>) {
                val zip = ByteArrayOutputStream()
                ZipOutputStream(zip).use { output ->
                    for ((name, content) in files) {
                        output.putNextEntry(ZipEntry(name))
                        output.write(content)
                        output.closeEntry()
                    }
                }
                val staging = Files.createTempDirectory(root.toPath(), "restore-").toFile()
                assertFailsWith<IllegalArgumentException> {
                    PostArchiveZip.restore(zip.toByteArray().inputStream(), staging)
                }
                assertFalse(File(root, "outside").exists())
            }
            reject(entries - "archive.json")
            reject(entries - video.relativePath)
            reject(entries + (video.relativePath to "other".toByteArray()))
            reject(entries + ("post.md" to "其他內容".toByteArray()))
            reject(entries + ("../outside" to "unexpected".toByteArray()))
            reject(entries + ("archive.json" to metadata.replace(video.relativePath, "../outside").toByteArray()))
            reject(entries + ("archive.json" to metadata.replace(id, "../outside").toByteArray()))
        } finally {
            root.deleteRecursively()
        }
    }
}
