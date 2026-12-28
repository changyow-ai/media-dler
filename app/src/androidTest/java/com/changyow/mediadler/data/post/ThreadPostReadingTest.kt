package com.changyow.mediadler.data.post

import android.net.Uri
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.changyow.mediadler.PostMarkdownActivity
import com.changyow.mediadler.appContainer
import com.changyow.mediadler.captureCollection
import com.changyow.mediadler.clickPostNode
import com.changyow.mediadler.postNode
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipFile
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ThreadPostReadingTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val first = PostEntry("101", "https://x.com/i/status/101", "沿海散步", "@海風", "2025-01-01T00:00:00Z")
    private val next = PostEntry(
        "102", "https://x.com/i/status/102", "到燈塔了", "@海風", "2025-01-01T01:00:00Z", replyTo = "101",
        quote = PostQuote("https://x.com/i/status/99", "退潮時才能通行", "@旅人", "2024-12-31T22:00:00Z"),
    )

    @Test fun reopenSavedAndExportedThreadWithMixedMediaAndArticle() = runBlocking<Unit> {
        val root = Files.createTempDirectory(context.cacheDir.toPath(), "thread-reading-").toFile()
        try {
            val store = PostArchiveStore(root) { item, directory, name, _ ->
                val video = item.kind == PostMediaKind.VIDEO
                val file = File(directory, if (video) "$name.mp4" else "$name.png")
                file.writeText(item.url.substringAfterLast('/'))
                PostArchiveMedia("media/${file.name}", if (video) "video/mp4" else "image/png")
            }
            val image = PostMedia("https://example.invalid/coast", PostMediaKind.IMAGE)
            val video = PostMedia("https://example.invalid/waves", PostMediaKind.VIDEO)
            val last = PostMedia("https://example.invalid/lighthouse", PostMediaKind.IMAGE)
            val article = PostArticle("https://x.com/i/article/123", "路線 [A]", listOf(
                PostArticleBlock.Media(image.url), PostArticleBlock.Text("海岸線"), PostArticleBlock.Media(image.url),
            ))
            val post = threadPost(listOf(
                first.copy(media = listOf(image, last)),
                next.copy(
                    text = "到燈塔了\n## 主貼 [101]\n> **引用**",
                    quote = next.quote!!.copy(text = "漲潮 <退潮>\n\n作者：海風 & 旅人"),
                    media = listOf(image, video, last), article = article, articleMedia = listOf(image, image),
                ),
            ), interrupted = true)
            val saved = store.save(post, "下次再去", selection = post.mediaSelection(intArrayOf(0, 5)))
            val reopened = PostArchiveStore(root, context.appContainer.engine)
            val archive = requireNotNull(reopened.load(saved.id))
            fun verify(document: PostMarkdownDocument) {
                assertEquals(post.sourceUrl, document.sourceUrl)
                assertEquals(post.text, document.text)
                assertEquals("下次再去", document.note)
                assertTrue(document.threadInterrupted)
                assertEquals(post.entries.mapIndexed { index, entry ->
                    PostArchiveEntry(entry.id, entry.sourceUrl, entry.text, entry.author, entry.publishedAt,
                        entry.replyTo, entry.quote, if (index == 0) 1 else 3, entry.article?.title)
                }, document.entries)
                assertEquals(listOf("lighthouse", "coast", "waves", "lighthouse"), document.attachments.map {
                    File(requireNotNull(it.uri?.path)).readText()
                })
            }
            verify(archive.toDocument(reopened, context.appContainer.postArchivePublisher))
            val zip = File(root, "thread.zip")
            zip.outputStream().use { reopened.exportZip(saved.id, it) }
            ZipFile(zip).use { files ->
                val clip = files.entries().asSequence().single { it.name.endsWith(".mp4") }
                val local = File(root, clip.name.substringAfterLast('/'))
                files.getInputStream(clip).use { input -> local.outputStream().use { input.copyTo(it) } }
                verify(readPostMarkdown(files.getInputStream(files.getEntry("posts/1/post.md")), "post.md", root) {
                    Uri.fromFile(File(root, it))
                })
                val linked = readPostMarkdown(files.getInputStream(files.getEntry("posts/1/article.md")), "article.md", root) { null }
                assertEquals("路線 [A]", linked.title)
                assertEquals(PostMarkdownSection.Paragraph("海岸線"), linked.sections.first())
                assertEquals("coast", File(requireNotNull(linked.attachments.single().uri?.path)).readText())
            }
        } finally {
            check(root.deleteRecursively())
        }
    }

    @Test fun articleLinksOpenTheArticleBelongingToEachEntry() = runBlocking<Unit> {
        assumeTrue(InstrumentationRegistry.getArguments().getString("disposablePostFixture") == "true")
        val store = context.appContainer.postArchives
        val coast = PostArticle("https://x.com/i/article/111", "海岸", listOf(PostArticleBlock.Text("海岸線步道")))
        val light = PostArticle("https://x.com/i/article/222", "燈塔", listOf(PostArticleBlock.Text("燈塔開放時間")))
        val saved = store.save(threadPost(listOf(first.copy(article = coast), next.copy(quote = null, article = light))))
        try {
            val markdown = requireNotNull(store.markdownFile(saved.id))
            assertTrue("[X 文章：燈塔](article.md#article-2)" in markdown.readText())
            val document = readPostMarkdown(markdown.inputStream(), markdown.name, null) { null }
            assertEquals(listOf("海岸", "燈塔"), document.entries.map { it.articleTitle })
            ActivityScenario.launch<PostMarkdownActivity>(PostMarkdownActivity.intent(context, saved.id)).use {
                clickPostNode("X 文章：燈塔")
                postNode("燈塔")
                postNode("燈塔開放時間")
                clickPostNode("返回")
                clickPostNode("X 文章：海岸")
                postNode("海岸")
                postNode("海岸線步道")
            }
        } finally {
            check(store.delete(saved.id))
        }
    }

    @Test fun readerShowsReplyAndQuoteInOrder() = runBlocking<Unit> {
        assumeTrue(InstrumentationRegistry.getArguments().getString("disposablePostFixture") == "true")
        val store = context.appContainer.postArchives
        val saved = store.save(threadPost(listOf(first, next), interrupted = true))
        try {
            ActivityScenario.launch<PostMarkdownActivity>(PostMarkdownActivity.intent(context, saved.id)).use {
                postNode("主貼")
                postNode("沿海散步")
                postNode("第 2 則 · 回覆主貼")
                postNode(requireNotNull(next.sourceUrl))
                postNode("到燈塔了")
                postNode("引用")
                postNode("@旅人")
                postNode("退潮時才能通行")
                captureCollection("thread-reader")
            }
        } finally {
            check(store.delete(saved.id))
        }
    }
}
