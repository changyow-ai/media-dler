package com.changyow.mediadler.data.post

import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

class PostArchiveFormatTest {
    @Test
    fun `embeds images and links to local MP4 files in the v0_2_4 format`() = runBlocking {
        val root = Files.createTempDirectory("post-archive-test").toFile()
        try {
            val image = byteArrayOf(0, 6, 2, -1)
            File(root, "media").mkdir()
            File(root, "media/image-01.png").writeBytes(image)
            val archive = PostArchive(
                id = "post1",
                sourceUrl = "https://www.threads.com/@example/post/abc",
                text = "第一段\n\n第二段 <img>",
                author = "example",
                note = "保留備註",
                createdAt = 0L,
                media = listOf(PostArchiveMedia("media/image-01.png", "image/png"), PostArchiveMedia("media/video-01.mp4", "video/mp4")),
            )
            val output = ByteArrayOutputStream()
            PostArchiveMarkdown.write(archive, root, output)
            val markdown = output.toString(Charsets.UTF_8.name())
            assertTrue(markdown.contains("第一段\n\n第二段 &lt;img&gt;"))
            assertTrue(markdown.contains("作者：example  \n來源：<${archive.sourceUrl}>"))
            assertTrue(markdown.contains("> **我的備註**\n>\n> 保留備註"))
            assertTrue(markdown.contains("![圖片 1](data:image/png;base64,${Base64.getEncoder().encodeToString(image)})"))
            assertTrue(markdown.contains("[影片 1](media/video-01.mp4)"))
            assertFalse(markdown.contains(root.path))
        } finally {
            root.deleteRecursively()
        }
        Unit
    }

    @Test
    fun `recognizes post and short share links on the supported platforms`() {
        val shares = mapOf(
            "https://www.threads.com/@user/post/DYSW033-7qn" to SocialPostPlatform.THREADS,
            "https://www.threads.net/share/example" to SocialPostPlatform.THREADS,
            "https://www.instagram.com/share/reel/example" to SocialPostPlatform.INSTAGRAM,
            "https://www.instagram.com/p/example/" to SocialPostPlatform.INSTAGRAM,
            "https://twitter.com/user/status/1870000000000000000?s=20" to SocialPostPlatform.X,
            "https://www.reddit.com/r/example/s/example" to SocialPostPlatform.REDDIT,
            "https://redd.it/1abcdef" to SocialPostPlatform.REDDIT,
        )
        for ((url, platform) in shares) assertEquals(platform, SocialPostPlatform.fromUrl(url), url)
        assertEquals(null, SocialPostPlatform.fromUrl("https://reddit.com.example.net/comments/1abcdef/"))
        assertEquals(null, SocialPostPlatform.fromUrl("https://x.com/example"))
    }

    @Test
    fun `filters background attachments using the selection made in the preview`() {
        val image = PostMedia("https://example.test/image.jpg", PostMediaKind.IMAGE)
        val video = PostMedia("https://example.test/video.mp4", PostMediaKind.VIDEO)
        val post = SocialPost("https://x.com/example/status/1", "貼文", media = listOf(image, video))
        val selection = post.mediaSelection(intArrayOf(1))

        assertEquals(listOf(image), post.withMediaSelection(selection).media)
        assertEquals(listOf(image), post.copy(media = listOf(image, video.copy(url = "${video.url}?signature=new")))
            .withMediaSelection(selection).media)
        assertEquals(emptyList(), post.withMediaSelection(post.mediaSelection(intArrayOf(0, 1))).media)
        assertFailsWith<IllegalStateException> {
            post.copy(media = listOf(video, image)).withMediaSelection(selection)
        }
        assertFailsWith<IllegalStateException> {
            post.copy(media = listOf(image.copy(url = "https://example.test/new-image.jpg"), video)).withMediaSelection(selection)
        }
    }

    @Test
    fun `records missing media without creating broken Markdown links`() = runBlocking {
        val archive = PostArchive("post1", "https://x.com/example/status/1", "貼文", null, null, 0L,
            emptyList(), missingImages = 2, missingVideos = 1, article = PostArchiveArticle("旅行 [A_B] & 景點", emptyList()))
        val output = ByteArrayOutputStream()
        PostArchiveMarkdown.write(archive, File("."), output)
        val markdown = output.toString(Charsets.UTF_8.name())

        assertTrue(markdown.contains("貼文"))
        assertTrue(markdown.contains("> 2 張圖片、1 部影片未能儲存"))
        assertFalse(markdown.contains("media/video-"))
        val header = readIndexedArchiveHeader(markdown.byteInputStream(), limit = 1_000)
        assertEquals(archive.mediaWarning, header.mediaWarning)
        assertEquals(archive.article?.title, header.articleTitle)
        assertEquals(archive.text, header.text)
    }

    @Test
    fun `indexes original v0_2_4 attribution separated by blank lines`() = runBlocking {
        val source = "https://www.instagram.com/p/example/"
        val markdown = "貼文\n\n\\#hashtag\n\n> **我的備註**\n>\n> 測試  \n\n作者：作者名\n\n來源：<$source>\n\n"
        val header = readIndexedArchiveHeader(markdown.byteInputStream(), limit = 1_000)

        assertEquals("貼文\n\n#hashtag", header.text)
        assertEquals("作者名", header.author)
        assertEquals("測試", header.note)
        assertEquals(source, header.sourceUrl)
    }

    @Test
    fun `legacy deletion recognizes only generated relative video links after inline images`() = runBlocking {
        val image = "![圖片 1](data:image/png;base64," + "A".repeat(160_000) + ")"
        val markdown = listOf(
            "來源：<https://www.instagram.com/p/example/>",
            image,
            "[影片 1](media/video-01.mp4)",
            "[影片 2](../media/video-02.mp4)",
            "[影片 3](media/other.mp4)",
            "[影片 4](media/video-04.mp4)",
        ).joinToString("\r\n")

        assertEquals(setOf("video-01.mp4", "video-04.mp4"), readOwnedPostVideoNames(markdown.byteInputStream()))
        assertEquals(emptySet(), readOwnedPostVideoNames(markdown.substringAfter("\r\n").byteInputStream()))
    }

    @Test
    fun `legacy deletion keeps videos linked by sibling archives across reader chunk boundaries`() = runBlocking {
        val sibling = "A".repeat(4_083) + """<video src="./media/video-01.mp4"></video>"""
        val candidates = setOf("video-01.mp4", "video-02.mp4")

        assertEquals(setOf("video-01.mp4"), sharedPostVideoNames(sibling.byteInputStream(), candidates))
    }

    @Test
    fun `finds the managed post ID in either generated archive layout`() {
        val id = "56f8f86d-0a9d-4879-8de8-25cfd7d02b32"
        val title = "貼文作者 貼文摘要 [$id]"

        assertEquals(id, managedArchiveId("$title.md", "Social Posts"))
        assertEquals(id, managedArchiveId("post.md", title))
        assertEquals(null, managedArchiveId("貼文作者 貼文摘要.md", title))
    }
}
