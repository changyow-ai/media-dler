package com.changyow.mediadler.data.post

import android.net.Uri
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.changyow.mediadler.appContainer
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.UUID
import java.util.zip.ZipFile
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ExternalPostBackupTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    @Test fun readerShareRequiresTheLinkedArticleAndRedactsNotes() = runBlocking<Unit> {
        val root = Files.createTempDirectory(context.cacheDir.toPath(), "reader-share").toFile()
        try {
            val main = File(root, "post.md")
            main.writeText("正文\n\n[X 文章：食譜](article.md)\n\n> **我的備註**\n>\n> 私人主文備註  \n\n來源：<https://x.com/i/status/42>\n\n")
            val article = File(root, "article.md")
            val zip = File(root, "shared.zip")
            suspend fun share() = zip.outputStream().use {
                context.writeExternalPostZip(Uri.fromFile(main), Uri.fromFile(article), emptyMap(), it, includeNotes = false)
            }
            article.writeText("# 日記\n\n來源：<https://x.com/i/article/12>\n\n私人日記\n")
            assertTrue(runCatching { share() }.exceptionOrNull() is IllegalArgumentException)
            assertEquals(0L, zip.length())
            article.writeText("# 食譜\n\n來源：<https://x.com/i/article/12>\n\n雞蛋\n\n> **我的備註**\n>\n> 私人文章備註  \n\n")
            share()
            ZipFile(zip).use { file ->
                val item = PostArchiveZip.inspect(file).items.single()
                assertNull(item.archive.note)
                for (entry in file.entries()) {
                    val text = file.getInputStream(entry).bufferedReader().use { it.readText() }
                    assertFalse("私人" in text)
                    if (entry.name.endsWith("article.md")) assertTrue("雞蛋" in text)
                }
            }
            assertTrue("私人主文備註" in main.readText())
            assertTrue("私人文章備註" in article.readText())
        } finally {
            check(root.deleteRecursively())
        }
    }

    @Test fun externalThreadKeepsItsVersionMediaAndEditsWhenRestored() = runBlocking<Unit> {
        val root = Files.createTempDirectory(context.cacheDir.toPath(), "external-thread").toFile()
        val store = PostArchiveStore(root) { media, directory, name, _ ->
            val extension = if (media.kind == PostMediaKind.IMAGE) "png" else "mp4"
            val file = File(directory, "$name.$extension")
            file.writeText(media.url.substringAfterLast('/'))
            PostArchiveMedia("media/${file.name}", if (extension == "png") "image/png" else "video/mp4")
        }
        val id = UUID.randomUUID().toString()
        val directory = File(root, id)
        val markdown = File(directory, "post.md")
        val article = File(directory, "article.md")
        val uri = Uri.fromFile(markdown)
        val edits = context.appContainer.postEdits
        try {
            val cover = PostMedia("https://example.invalid/cover", PostMediaKind.IMAGE)
            val clip = PostMedia("https://example.invalid/clip", PostMediaKind.VIDEO)
            val inline = PostMedia("https://example.invalid/inline", PostMediaKind.IMAGE)
            val movie = PostMedia("https://example.invalid/movie", PostMediaKind.VIDEO)
            val first = PostArticle("https://x.com/i/article/5", "午餐", listOf(PostArticleBlock.Media(inline.url)))
            val next = PostArticle("https://x.com/i/article/6", "甜點", listOf(PostArticleBlock.Media(movie.url)))
            val saved = store.save(threadPost(listOf(
                PostEntry("1", "https://x.com/i/status/1", "散步", author = "作者", media = listOf(cover, clip),
                    article = first, articleMedia = listOf(inline)),
                PostEntry("2", "https://x.com/i/status/2", "回家", replyTo = "1", article = next,
                    articleMedia = listOf(movie), quote = PostQuote("https://x.com/i/status/3", "晚安")),
            ), interrupted = true), "備註第一行\n備註第二行", id)
            val videos = saved.media.filter { it.isVideo }.associate {
                it.relativePath.substringAfterLast('/') to Uri.fromFile(File(directory, it.relativePath))
            }
            val source = IndexedPostArchive(
                uri, Uri.fromFile(directory), "post", "截斷", first.title, null, saved.author, "截斷",
                saved.sourceUrl, 42L, false, UUID.randomUUID().toString(), Uri.fromFile(article),
                publishedVideos = videos + ("video-99.mp4" to uri),
            )
            val original = markdown.readText()
            val initial = File(root, "initial").apply { mkdir() }
            val captured = captureExternalPost(context, source, initial, true)
            assertEquals(id, captured.originalId)
            assertEquals("$id/${saved.createdAt}", captured.version)
            assertEquals(saved.note, captured.archive.note)
            assertEquals(saved.entries, captured.archive.entries)
            assertTrue(captured.archive.threadInterrupted)
            assertEquals(original, File(initial, "post.md").readText())
            assertEquals(article.readText(), File(initial, "article.md").readText())
            assertEquals(PostArchiveZip.hashes(saved, directory), PostArchiveZip.hashes(captured.archive, initial))
            assertFalse(File(initial, "media/video-99.mp4").exists())
            val copies = listOf(
                PostArchiveZip.Source(saved, directory, "App 內"),
                PostArchiveZip.Source(captured.archive, initial, "外部", captured.originalId, captured.version),
            )
            val manifest = File(root, "identical.zip").outputStream().use { PostArchiveZip.writeLibrary(copies, it) }
            assertEquals(1, manifest.count)

            val labels = PostLabels("海邊", listOf("旅行", "美食"))
            edits.save(uri, PostMetadata("個人紀錄", "收藏夾", labels))
            article.appendText("[影片 2](media/video-01.mp4)\n\n")
            article.appendText("> **我的備註**\n>\n> 文章備註  \n\n")
            val edited = File(root, "edited").apply { mkdir() }
            val copy = captureExternalPost(context, source, edited, true)
            assertEquals("個人紀錄", copy.archive.note)
            assertEquals("收藏夾", copy.archive.category)
            assertEquals(labels, copy.archive.labels)
            assertEquals(captured.version, copy.version)
            assertTrue("個人紀錄" in File(edited, "post.md").readText())
            assertFalse("備註第一行" in File(edited, "post.md").readText())
            val clean = File(root, "clean").apply { mkdir() }
            val privateCopy = captureExternalPost(context, source, clean, false)
            assertNull(privateCopy.archive.note)
            assertNull(privateCopy.archive.publicationNote)
            assertFalse("我的備註" in File(clean, "article.md").readText())
            assertTrue("#article-2" in File(clean, "post.md").readText())
            val zip = File(root, "clean.zip")
            zip.outputStream().use { PostArchiveZip.write(privateCopy.archive, clean, it) }
            val restored = File(root, "restored").apply { mkdir() }
            ZipFile(zip).use { input ->
                for (entry in input.entries()) {
                    val text = input.getInputStream(entry).bufferedReader().use { it.readText() }
                    assertFalse("個人紀錄" in text || "文章備註" in text || "備註第一行" in text)
                }
                val item = PostArchiveZip.inspect(input).items.single()
                val post = PostArchiveZip.restore(input, item, restored)
                assertEquals(saved.entries, post.entries)
                assertEquals(labels, post.labels)
                assertEquals("cover", File(restored, post.mainMedia.first().relativePath).readText())
                assertEquals("clip", File(restored, post.mainMedia.last().relativePath).readText())
                assertEquals("movie", File(restored, checkNotNull(post.article).mediaPaths.single()).readText())
                val linked = File(restored, "article.md")
                val read = readPostMarkdown(linked.inputStream(), linked.name, null) {
                    Uri.fromFile(File(restored, "media/$it"))
                }
                assertEquals(listOf("movie", "clip"), read.attachments.filter { it.isVideo }.map {
                    File(requireNotNull(it.uri?.path)).readText()
                })
            }
            edits.save(uri, PostMetadata(null, "收藏夾", labels))
            val cleared = captureExternalPost(context, source, File(root, "cleared").apply { mkdir() }, true)
            assertNull(cleared.archive.note)
            assertEquals(original, markdown.readText())
            assertTrue("文章備註" in article.readText())
        } finally {
            edits.forget(uri)
            check(root.deleteRecursively())
        }
    }

    @Test fun unverifiedSourcesStaySeparateAndUnrelatedFilesAreExcluded() = runBlocking<Unit> {
        val root = Files.createTempDirectory(context.cacheDir.toPath(), "external-legacy").toFile()
        try {
            val id = UUID.randomUUID().toString()
            val source = "正文\n\n來源：<https://x.com/i/status/42>\n\n"
            val opened = mutableListOf<String>()
            val copies = (1..2).map { index ->
                val stage = File(root, "post-$index").apply { mkdir() }
                val post = capturePostFiles(stage, 123L, id) { path ->
                    opened += path
                    source.byteInputStream()
                }
                assertNull(post.version)
                assertEquals(id, post.originalId)
                assertEquals("正文", post.archive.text)
                PostArchiveZip.Source(post.archive, stage, "外部", post.originalId, post.version)
            }
            assertEquals(listOf("post.md", "post.md"), opened)
            val manifest = File(root, "legacy.zip").outputStream().use { PostArchiveZip.writeLibrary(copies, it) }
            assertEquals(2, manifest.count)
            val custom = source + "[media-dler-archive]: $id/456\n\n\n"
            val changed = capturePostFiles(File(root, "changed").apply { mkdir() }, 123L) { custom.byteInputStream() }
            assertNull(changed.version)
            assertEquals(id, changed.archive.id)
            assertEquals(456L, changed.archive.createdAt)
            val mismatch = runCatching {
                capturePostFiles(File(root, "collision").apply { mkdir() }, 123L) { path ->
                    when (path) {
                        "post.md" -> ("[X 文章：食譜](article.md)\n\n" + source).byteInputStream()
                        "article.md" -> "# 私人日記\n\n來源：<https://x.com/i/article/42>\n\n".byteInputStream()
                        else -> error(path)
                    }
                }
            }.exceptionOrNull()
            assertTrue(mismatch is IllegalArgumentException)
            val missing = runCatching {
                capturePostFiles(File(root, "missing").apply { mkdir() }, 123L) { path ->
                    if (path != "post.md") throw SecurityException("content://private/secret")
                    (source + "[影片 1](media/video-12.mp4)\n").byteInputStream()
                }
            }.exceptionOrNull()
            assertTrue(missing is IOException)
            assertTrue("media/video-12.mp4" in missing?.message.orEmpty())
            assertFalse("private" in missing?.message.orEmpty())
        } finally {
            check(root.deleteRecursively())
        }
    }
}
