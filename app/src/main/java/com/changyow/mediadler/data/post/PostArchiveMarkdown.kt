package com.changyow.mediadler.data.post

import java.io.File
import java.io.FilterOutputStream
import java.io.OutputStream
import java.net.URI
import java.util.Base64
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal const val POST_ARTICLE_MARKDOWN_NAME = "article.md"
internal val POST_ARTICLE_MARKDOWN_LINK = Regex("""^\[X 文章：(.+)]\(${Regex.escape(POST_ARTICLE_MARKDOWN_NAME)}(?:#article-\d+)?\)$""")

internal fun String.articleHeading(): String = lineSequence().joinToString(" ").trim()

internal object PostArchiveMarkdown {
    suspend fun write(archive: PostArchive, directory: File, output: OutputStream) {
        val threaded = archive.entries.isNotEmpty()
        val version = "$ARCHIVE_VERSION_PREFIX${archive.originalId ?: archive.id}/${archive.createdAt}\n\n"
        if (threaded) output.text(version) else {
            archive.text.takeIf(String::isNotBlank)?.let { output.text("${plain(it)}\n\n") }
            archive.article?.let { output.writeArticleLink(it.title) }
        }
        archive.note?.let { note ->
            output.text("> **我的備註**\n>\n")
            note.lineSequence().forEach { line ->
                output.text(if (line.isBlank()) ">\n" else "> ${plain(line)}  \n")
            }
            output.text("\n")
        }
        if (!threaded) {
            output.writeAttribution(archive.author, null, archive.sourceUrl)
            output.text(version)
        }
        archive.mediaWarning?.let { output.text("> ${plain(it)}\n\n") }
        var images = 0
        var videos = 0
        val media = archive.mainMedia.iterator()
        suspend fun writeNext() {
            val item = media.next()
            val index = if (item.isVideo) ++videos else ++images
            output.writeMedia(item, directory, index)
        }
        if (!threaded) while (media.hasNext()) writeNext()
        val labels = archive.entries.mapIndexed { index, entry -> entry.id to postEntryLabel(index) }.toMap()
        var articles = 0
        for ((index, entry) in archive.entries.withIndex()) {
            output.text("## ${postEntryLabel(index)} [${entry.id}]\n")
            entry.replyTo?.let { id -> output.text("回覆：${labels[id].orEmpty()}[$id]  \n") }
            output.writeAttribution(entry.author, entry.publishedAt, entry.sourceUrl)
            if (entry.text.isNotBlank()) output.text("${plain(entry.text)}\n\n")
            entry.quote?.let { quote ->
                output.text("> **引用**\n")
                output.writeAttribution(quote.author, quote.publishedAt, quote.sourceUrl, "> ")
                quote.text.lineSequence().forEach { output.text("> ${plain(it)}  \n") }
                output.text("\n")
            }
            repeat(entry.mediaCount) { writeNext() }
            entry.articleTitle?.let { output.writeArticleLink(it, ++articles) }
        }
        check(!media.hasNext())
        if (archive.threadInterrupted) output.text("> ${interruptionLabel(archive.entries.size)}\n\n")
        if (videos > 0 && archive.sourceVideoCount != null) {
            output.text("[media-dler-video-count]: ${archive.sourceVideoCount}\n")
        }
    }

    suspend fun writeArticle(article: PostArticle, media: List<PostArchiveMedia?>, directory: File, output: OutputStream) {
        output.text("# ${title(article.title)}\n\n")
        output.writeAttribution(null, null, article.sourceUrl)
        var images = 0
        var videos = 0
        val inline = media.iterator()
        for (block in article.blocks) {
            when (block) {
                is PostArticleBlock.Text -> output.text("${block.markdown}\n\n")
                is PostArticleBlock.Media -> {
                    val item = inline.next() ?: continue
                    val index = if (item.isVideo) ++videos else ++images
                    output.writeMedia(item, directory, index)
                }
            }
        }
        check(!inline.hasNext())
    }

    private fun OutputStream.writeArticleLink(value: String, number: Int = 1) {
        val anchor = if (number == 1) "" else "#article-$number"
        text("[X 文章：${title(value)}]($POST_ARTICLE_MARKDOWN_NAME$anchor)\n\n")
    }

    private fun OutputStream.writeAttribution(author: String?, time: String?, url: String?, prefix: String = "") {
        author?.takeIf(String::isNotBlank)?.let {
            text("${prefix}作者：${plain(it.lineSequence().joinToString(" "))}  \n")
        }
        time?.let { text("${prefix}時間：$it  \n") }
        url?.let {
            require(isWebLink(it)) { "貼文來源網址無效" }
            text("${prefix}來源：<${URI(it).toASCIIString()}>\n")
        }
        text("${prefix.trimEnd()}\n")
    }

    fun imagePrefix(media: PostArchiveMedia, index: Int) = "![圖片 $index](data:${media.mimeType};base64,"

    private suspend fun OutputStream.writeMedia(media: PostArchiveMedia, directory: File, index: Int) {
        if (media.isVideo) {
            text("[影片 $index](${media.relativePath})\n\n")
            return
        }
        val context = currentCoroutineContext()
        text(imagePrefix(media, index))
        val leaveOpen = object : FilterOutputStream(this) {
            override fun close() = flush()
            override fun write(bytes: ByteArray, offset: Int, count: Int) = out.write(bytes, offset, count)
        }
        Base64.getEncoder().wrap(leaveOpen).use { encoded ->
            File(directory, media.relativePath).inputStream().use { input ->
                val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                while (true) {
                    context.ensureActive()
                    val bytes = input.read(buffer)
                    if (bytes < 0) break
                    encoded.write(buffer, 0, bytes)
                }
            }
        }
        text(")\n\n")
    }

    private fun title(value: String): String = plain(value.articleHeading())
        .replace("*", "\\*").replace("_", "\\_").replace("`", "\\`")

    private fun plain(value: String): String = value.replace("\\", "\\\\")
        .replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
        .replace("[", "\\[").replace("]", "\\]")

    private fun OutputStream.text(value: String) = write(value.toByteArray(Charsets.UTF_8))
}
