package com.changyow.mediadler.data.post

import java.io.File
import java.io.FilterOutputStream
import java.io.OutputStream
import java.net.URI
import java.util.Base64
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal const val POST_ARTICLE_MARKDOWN_NAME = "article.md"
internal val POST_ARTICLE_MARKDOWN_LINK = Regex("""^\[X 文章：(.+)]\(${Regex.escape(POST_ARTICLE_MARKDOWN_NAME)}\)$""")

internal object PostArchiveMarkdown {
    suspend fun write(archive: PostArchive, directory: File, output: OutputStream) {
        archive.text.takeIf(String::isNotBlank)?.let { output.text("${plain(it)}\n\n") }
        archive.article?.let { article ->
            output.text("[X 文章：${title(article.title)}]($POST_ARTICLE_MARKDOWN_NAME)\n\n")
        }
        archive.note?.let { note ->
            output.text("> **我的備註**\n>\n")
            note.lineSequence().forEach { line ->
                output.text(if (line.isBlank()) ">\n" else "> ${plain(line)}  \n")
            }
            output.text("\n")
        }
        archive.author?.takeIf(String::isNotBlank)?.let { author ->
            output.text("作者：${plain(author.lineSequence().joinToString(" "))}  \n")
        }
        output.writeSource(archive.sourceUrl)
        output.text("$ARCHIVE_VERSION_PREFIX${archive.id}/${archive.createdAt}\n\n")
        archive.mediaWarning?.let { output.text("> ${plain(it)}\n\n") }
        val (videos, images) = archive.mainMedia.partition(PostArchiveMedia::isVideo)
        images.forEachIndexed { index, image ->
            output.writeMedia(image, directory, index + 1)
        }
        videos.forEachIndexed { index, video ->
            output.writeMedia(video, directory, index + 1)
        }
        if (videos.isNotEmpty() && archive.sourceVideoCount != null) {
            output.text("[media-dler-video-count]: ${archive.sourceVideoCount}\n")
        }
    }

    suspend fun writeArticle(article: PostArticle, media: Map<String, PostArchiveMedia>, directory: File, output: OutputStream) {
        output.text("# ${title(article.title)}\n\n")
        output.writeSource(article.sourceUrl)
        var images = 0
        var videos = 0
        for (block in article.blocks) {
            when (block) {
                is PostArticleBlock.Text -> output.text("${block.markdown}\n\n")
                is PostArticleBlock.Media -> {
                    val item = media[block.url] ?: continue
                    val index = if (item.isVideo) ++videos else ++images
                    output.writeMedia(item, directory, index)
                }
            }
        }
    }

    private fun OutputStream.writeSource(url: String) {
        val source = URI(url)
        require(source.host != null && source.rawUserInfo == null &&
            (source.scheme.equals("https", true) || source.scheme.equals("http", true))) {
            "貼文來源網址無效"
        }
        text("來源：<${source.toASCIIString()}>\n\n")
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

    private fun title(value: String): String = plain(value.lineSequence().joinToString(" ").trim())
        .replace("*", "\\*").replace("_", "\\_").replace("`", "\\`")

    private fun plain(value: String): String = value.replace("\\", "\\\\")
        .replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
        .replace("[", "\\[").replace("]", "\\]")

    private fun OutputStream.text(value: String) = write(value.toByteArray(Charsets.UTF_8))
}
