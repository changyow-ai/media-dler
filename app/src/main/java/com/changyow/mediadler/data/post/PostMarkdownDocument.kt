package com.changyow.mediadler.data.post

import android.net.Uri
import java.io.File
import java.io.InputStream
import java.net.URI
import java.util.Base64
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal data class PostMarkdownDocument(
    val title: String,
    val text: String,
    val sourceUrl: String? = null,
    val author: String? = null,
    val note: String? = null,
    val sections: List<PostMarkdownSection> = emptyList(),
    val mediaWarning: String? = null,
    val articleTitle: String? = null,
) {
    val attachments: List<PostMarkdownAttachment> get() = sections.filterIsInstance<PostMarkdownAttachment>()
}

internal sealed interface PostMarkdownSection {
    data class Paragraph(val text: String) : PostMarkdownSection
}

internal data class PostMarkdownAttachment(val label: String, val uri: Uri?, val videoName: String? = null) : PostMarkdownSection {
    val isVideo: Boolean get() = videoName != null
}

internal fun PostArchive.toDocument(store: PostArchiveStore): PostMarkdownDocument {
    var images = 0
    var videos = 0
    return PostMarkdownDocument(
        title = "貼文備份",
        text = text,
        sourceUrl = sourceUrl,
        author = author,
        note = note,
        mediaWarning = mediaWarning,
        articleTitle = article?.title,
        sections = mainMedia.map { item ->
            val uri = store.mediaFile(id, item.relativePath)?.let(Uri::fromFile)
            if (item.isVideo) {
                PostMarkdownAttachment("影片 ${++videos}", uri, item.relativePath.substringAfterLast('/'))
            } else {
                PostMarkdownAttachment("圖片 ${++images}", uri)
            }
        },
    )
}

internal suspend fun readPostMarkdown(
    input: InputStream,
    name: String,
    images: File,
    findVideo: (String) -> Uri?,
): PostMarkdownDocument {
    val isArticle = name == POST_ARTICLE_MARKDOWN_NAME
    val attachments = mutableListOf<PostMarkdownAttachment>()
    val body = mutableListOf(mutableListOf<String>())
    val note = mutableListOf<String>()
    var inNote = false
    var warning: String? = null
    var articleTitle: String? = null

    input.bufferedReader().use { reader ->
        reader.lineSequence().forEach { line ->
            currentCoroutineContext().ensureActive()
            val video = POST_VIDEO_LINK.matchEntire(line)
            val image = POST_INLINE_IMAGE.find(line)
            val article = if (isArticle) null else POST_ARTICLE_MARKDOWN_LINK.matchEntire(line)
            when {
                video != null -> {
                    val (label, filename) = video.destructured
                    attachments += PostMarkdownAttachment(label, findVideo(filename), filename)
                    if (isArticle) body.add(mutableListOf())
                }
                image != null && line.endsWith(')') -> {
                    val output = File(images, "image-${attachments.size}")
                    val decoded = decodeInlineImage(line, image.range.last + 1, output)
                    attachments += PostMarkdownAttachment(image.groupValues[1], decoded?.let(Uri::fromFile))
                    if (isArticle) body.add(mutableListOf())
                }
                article != null -> articleTitle = article.groupValues[1].unescapePostMarkdown()
                line == "> **我的備註**" -> inNote = true
                inNote && line.startsWith('>') -> note += line.removePrefix(">").removePrefix(" ")
                inNote && line.isBlank() -> inNote = false
                MEDIA_WARNING.matches(line) -> warning = line.removePrefix("> ")
                else -> {
                    inNote = false
                    body.last() += line
                }
            }
        }
    }
    val (source, author) = body.lastOrNull { lines -> lines.any { postMarkdownSourceLink(it) != null } }
        ?.removePostAttribution() ?: (null to null)
    val articleHeading = if (isArticle) {
        body.first().firstOrNull(String::isNotBlank)?.takeIf { it.startsWith("# ") }?.also { body.first().remove(it) }
            ?.removePrefix("# ")?.unescapePostMarkdown()
    } else null
    val textBlocks = body.map { lines -> lines.joinToString("\n", transform = String::trimEnd).trim().unescapePostMarkdown() }
    return PostMarkdownDocument(
        title = articleHeading ?: name.substringBeforeLast('.'),
        text = if (isArticle) "" else textBlocks.single(),
        sourceUrl = source,
        author = author,
        note = note.joinToString("\n").trim().takeIf(String::isNotEmpty)?.unescapePostMarkdown(),
        sections = if (isArticle) buildList {
            textBlocks.forEachIndexed { index, text ->
                if (text.isNotEmpty()) add(PostMarkdownSection.Paragraph(text))
                attachments.getOrNull(index)?.let(::add)
            }
        } else attachments,
        mediaWarning = warning,
        articleTitle = articleTitle,
    )
}

internal fun postMarkdownSourceLink(line: String): String? = line.trimEnd().takeIf {
    it.startsWith("來源：<") && it.endsWith('>')
}?.removePrefix("來源：<")?.dropLast(1)?.takeIf(::isWebLink)

internal fun MutableList<String>.removePostAttribution(): Pair<String?, String?> {
    val sourceIndex = indexOfLast { postMarkdownSourceLink(it) != null }
    if (sourceIndex < 0) return null to null
    val source = postMarkdownSourceLink(removeAt(sourceIndex))
    val authorIndex = (sourceIndex - 1 downTo 0).firstOrNull { this[it].isNotBlank() }
    val author = authorIndex?.takeIf { this[it].startsWith("作者：") }?.let { index ->
        removeAt(index).removePrefix("作者：").trim().unescapePostMarkdown()
    }
    return source to author
}

internal fun isWebLink(url: String): Boolean = runCatching { URI(url) }.getOrNull()?.let { uri ->
    (uri.scheme.equals("https", true) || uri.scheme.equals("http", true)) && uri.host != null && uri.rawUserInfo == null
} ?: false

private fun decodeInlineImage(line: String, start: Int, file: File): File? {
    val end = line.lastIndex
    if (end - start !in 1..48_000_000) return null
    val encoded = object : InputStream() {
        private var offset = start
        override fun read(): Int = if (offset < end) line[offset++].code else -1
    }
    return try {
        Base64.getDecoder().wrap(encoded).use { input ->
            file.outputStream().buffered().use { input.copyTo(it) }
        }
        file
    } catch (_: java.io.IOException) {
        file.delete()
        null
    } catch (_: IllegalArgumentException) {
        file.delete()
        null
    }
}

internal fun String.unescapePostMarkdown() = replace("&lt;", "<").replace("&gt;", ">")
    .replace("&amp;", "&").replace(MARKDOWN_ESCAPE) { it.groupValues[1] }

internal val POST_VIDEO_LINK = Regex("""^\[(影片 \d+)\]\(media/(video-\d{2,}\.mp4)\)$""")
internal val POST_INLINE_IMAGE = Regex("""^!\[(圖片 \d+)\]\(data:image/[a-zA-Z0-9.+-]+;base64,""")
private val MARKDOWN_ESCAPE = Regex("""\\([\\`*_{}\[\]()#+.!|>~\-])""")
private const val MEDIA_FAILURE =
    """(?:\d+ 張圖片(?:、\d+ 部影片)?|\d+ 部影片)未能儲存(?:，請重新分享貼文以重試)?。"""
private const val MEDIA_STATUS = """(?:\d+ 個附件未勾選。|$MEDIA_FAILURE|原文附件已變更，未補齊缺件。)"""
internal val MEDIA_WARNING = Regex("""^> $MEDIA_STATUS(?: $MEDIA_STATUS){0,2}$""")
