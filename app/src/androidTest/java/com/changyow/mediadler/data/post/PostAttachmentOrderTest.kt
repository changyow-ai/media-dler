package com.changyow.mediadler.data.post

import android.net.Uri
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.changyow.mediadler.appContainer
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.util.UUID
import java.util.zip.ZipInputStream
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PostAttachmentOrderTest {
    @Test fun mixedCarouselKeepsItsOrderOnReopenAndInTheZip() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val root = Files.createTempDirectory(context.cacheDir.toPath(), "post-order-").toFile()
        val post = SocialPost("https://example.invalid/post", "Carousel", media = listOf(
            PostMedia("https://example.invalid/image-01.png", PostMediaKind.IMAGE, mimeType = "image/png"),
            PostMedia("https://example.invalid/video-01.mp4", PostMediaKind.VIDEO, mimeType = "video/mp4"),
            PostMedia("https://example.invalid/image-02.png", PostMediaKind.IMAGE, mimeType = "image/png"),
        ))
        try {
            val scenarios = listOf(
                intArrayOf() to listOf("圖片 1" to "first", "影片 1" to "middle", "圖片 2" to "last"),
                intArrayOf(0) to listOf("影片 1" to "middle", "圖片 1" to "last"),
            )
            for ((excluded, expected) in scenarios) {
                val id = UUID.randomUUID().toString()
                val directory = File(root, id)
                val media = File(directory, "media").apply { check(mkdirs()) }
                File(media, "image-01.png").writeText("first")
                File(media, "video-01.mp4").writeText("middle")
                File(media, "image-02.png").writeText("last")
                val selected = post.withMediaSelection(post.mediaSelection(excluded))
                val items = selected.media.map {
                    PostArchiveMedia("media/${it.url.substringAfterLast('/')}", requireNotNull(it.mimeType))
                }
                val archive = PostArchive(id, post.sourceUrl, post.text, null, null, 1L, items)
                File(directory, "post.md").outputStream().use { PostArchiveMarkdown.write(archive, directory, it) }
                val entries = items.joinToString { """{"relativePath":"${it.relativePath}","mimeType":"${it.mimeType}"}""" }
                File(directory, "archive.json").writeText("""
                    {"id":"$id","sourceUrl":"${post.sourceUrl}","text":"Carousel","createdAt":1,
                     "author":null,"note":null,"media":[$entries]}
                """.trimIndent())
                val store = PostArchiveStore(root, context.appContainer.engine)
                fun assertOrder(document: PostMarkdownDocument) {
                    assertEquals(expected, document.attachments.map { item ->
                        item.label to File(requireNotNull(item.uri?.path)).readText()
                    })
                }
                assertOrder(requireNotNull(store.load(id)).toDocument(store, context.appContainer.postArchivePublisher))
                val output = ByteArrayOutputStream()
                store.exportZip(id, output)
                val unpacked = Files.createTempDirectory(root.toPath(), "zip-").toFile()
                ZipInputStream(output.toByteArray().inputStream()).use { zip ->
                    val expectedFiles = mutableSetOf("posts/1/post.md", "posts/1/media/video-01.mp4", "archive.json")
                    while (true) {
                        val entry = zip.nextEntry ?: break
                        check(expectedFiles.remove(entry.name))
                        val file = File(unpacked, entry.name)
                        file.parentFile!!.mkdirs()
                        file.outputStream().use { zip.copyTo(it) }
                    }
                    assertEquals(emptySet<String>(), expectedFiles)
                }
                val markdown = File(unpacked, "posts/1/post.md")
                assertOrder(readPostMarkdown(markdown.inputStream(), markdown.name, unpacked) {
                    Uri.fromFile(File(unpacked, "posts/1/media/$it"))
                })
            }
        } finally {
            check(root.deleteRecursively())
        }
    }
}
