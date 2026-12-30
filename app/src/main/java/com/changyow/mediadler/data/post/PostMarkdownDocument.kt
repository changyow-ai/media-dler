package com.changyow.mediadler.data.post

import android.net.Uri
import java.io.File
import java.io.InputStream
import java.net.URI
import java.time.DateTimeException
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
    val uniqueVideo: Boolean,
    val category: String? = null,
    val archiveVersion: String? = null,
    val entries: List<PostArchiveEntry> = emptyList(),
    val threadInterrupted: Boolean = false,
    val labels: PostLabels = PostLabels(),
    val sourceVideoCount: Int? = null,
) {
    val attachments: List<PostMarkdownAttachment> get() = sections.filterIsInstance<PostMarkdownAttachment>()

    fun article(number: Int): PostMarkdownDocument? {
        val headings = sections.indices.filter { (sections[it] as? PostMarkdownSection.Paragraph)?.articleSource != null }
        val end = headings.getOrNull(number - 1) ?: sections.size
        if (number == 1) return copy(sections = sections.take(end))
        val index = headings.getOrNull(number - 2) ?: return null
        val heading = sections[index] as PostMarkdownSection.Paragraph
        return copy(title = heading.text, sourceUrl = heading.articleSource, sections = sections.subList(index + 1, end))
    }
}

internal sealed interface PostMarkdownSection {
    data class Paragraph(val markdown: String, val articleSource: String? = null) : PostMarkdownSection {
        val text = markdown.unescapePostMarkdown()
    }
}

internal data class PostMarkdownAttachment(
    val label: String,
    val uri: Uri?,
    val videoName: String? = null,
    val fingerprint: String? = null,
    val publishedUri: Uri? = null,
    val imageMimeType: String? = null,
) : PostMarkdownSection {
    val isVideo: Boolean get() = videoName != null
}

internal fun PostArchive.toDocument(store: PostArchiveStore, publisher: PostArchivePublisher): PostMarkdownDocument {
    val published = publisher.publishedVideos(this)
    var images = 0
    var videos = 0
    return PostMarkdownDocument(
        title = "貼文備份",
        text = text,
        sourceUrl = sourceUrl,
        author = author,
        note = note,
        category = category,
        labels = labels,
        mediaWarning = mediaWarning,
        articleTitle = article?.title,
        entries = entries,
        threadInterrupted = threadInterrupted,
        sourceVideoCount = sourceVideoCount,
        uniqueVideo = sourceVideoCount == 1 && media.count(PostArchiveMedia::isVideo) == 1,
        sections = mainMedia.map { item ->
            val uri = store.mediaFile(id, item.relativePath)?.let(Uri::fromFile)
            if (item.isVideo) {
                PostMarkdownAttachment(
                    "影片 ${++videos}", uri, item.relativePath.substringAfterLast('/'),
                    item.fingerprint, published[item.relativePath],
                )
            } else {
                PostMarkdownAttachment("圖片 ${++images}", uri)
            }
        },
    )
}

internal suspend fun PostArchive.readArticle(
    store: PostArchiveStore,
    publisher: PostArchivePublisher,
    images: File,
): PostMarkdownDocument {
    val file = checkNotNull(store.articleMarkdownFile(id)) { "找不到文章 Markdown" }
    val published = publisher.publishedVideos(this)
    val document = readPostMarkdown(file.inputStream(), file.name, images) { name ->
        store.mediaFile(id, "media/$name")?.let(Uri::fromFile)
    }
    return document.copy(
        uniqueVideo = sourceVideoCount == 1 && media.count(PostArchiveMedia::isVideo) == 1,
        sections = document.sections.map { item ->
            if (item !is PostMarkdownAttachment || !item.isVideo) item else {
                val path = "media/${item.videoName}"
                val video = media.firstOrNull { it.relativePath == path }
                item.copy(fingerprint = video?.fingerprint, publishedUri = published[path])
            }
        },
    )
}

internal suspend fun readPostMarkdown(
    input: InputStream,
    name: String,
    images: File?,
    findVideo: (String) -> Uri?,
): PostMarkdownDocument {
    val isArticle = name == POST_ARTICLE_MARKDOWN_NAME
    val attachments = mutableListOf<PostMarkdownAttachment>()
    val body = mutableListOf(mutableListOf<String>())
    val note = mutableListOf<String>()
    var inNote = false
    var warning: String? = null
    var articleTitle: String? = null
    var sourceVideoCount: Int? = null
    var archiveVersion: String? = null
    var thread: ThreadMarkdown? = null

    input.bufferedReader().use { reader ->
        reader.lineSequence().forEachIndexed { index, line ->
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
                    val decoded = images?.let {
                        decodeInlineImage(line, image.range.last + 1, File(it, "image-${attachments.size}"))
                    }
                    attachments += PostMarkdownAttachment(
                        image.groupValues[1], decoded?.let(Uri::fromFile),
                        imageMimeType = image.value.substringAfter("data:").substringBefore(';'),
                    )
                    if (isArticle) body.add(mutableListOf())
                }
                article != null -> {
                    val title = article.groupValues[1].unescapePostMarkdown()
                    if (articleTitle == null) articleTitle = title
                    thread?.articleTitle = title
                }
                !isArticle && line.startsWith(ARCHIVE_VERSION_PREFIX) -> {
                    archiveVersion = line.removePrefix(ARCHIVE_VERSION_PREFIX)
                    if (index == 0) thread = ThreadMarkdown()
                }
                !isArticle && line.startsWith("[media-dler-video-count]: ") ->
                    sourceVideoCount = line.substringAfter(": ").toIntOrNull()
                line == "> **我的備註**" -> inNote = true
                inNote && line.startsWith('>') -> note += line.removePrefix(">").removePrefix(" ").removeSuffix("  ")
                inNote && line.isBlank() -> inNote = false
                MEDIA_WARNING.matches(line) -> warning = line.removePrefix("> ")
                else -> {
                    inNote = false
                    thread?.readLine(line, attachments.size) ?: body.last().add(line)
                }
            }
        }
    }
    val entries = thread?.finish(attachments.size).orEmpty()
    val (source, author) = if (entries.isNotEmpty()) entries.first().let { it.sourceUrl to it.author }
        else body.first().removePostAttribution(isArticle)
    val articleHeading = if (isArticle) {
        body.first().firstOrNull(String::isNotBlank)?.takeIf { it.startsWith("# ") }?.also { body.first().remove(it) }
            ?.removePrefix("# ")?.unescapePostMarkdown()
    } else null
    val textBlocks = body.map { lines -> lines.joinToString("\n", transform = String::trimEnd).trim() }
    return PostMarkdownDocument(
        title = articleHeading ?: name.substringBeforeLast('.'),
        text = when {
            isArticle -> ""
            entries.isNotEmpty() -> entries.threadText()
            else -> textBlocks.single().unescapePostMarkdown()
        },
        sourceUrl = source,
        author = author,
        note = note.joinToString("\n").trim().takeIf(String::isNotEmpty)?.unescapePostMarkdown(),
        archiveVersion = archiveVersion,
        entries = entries,
        threadInterrupted = thread?.interrupted == true,
        sections = if (isArticle) buildList {
            var nextArticle = 2
            fun paragraph(text: String) {
                if (text.isNotBlank()) add(PostMarkdownSection.Paragraph(text.trim()))
            }
            textBlocks.forEachIndexed { index, text ->
                var start = 0
                for (anchor in ARTICLE_ANCHOR.findAll(text)) {
                    val (number, title, source) = anchor.destructured
                    if (number.toIntOrNull() != nextArticle || !isWebLink(source)) continue
                    paragraph(text.substring(start, anchor.range.first))
                    add(PostMarkdownSection.Paragraph(title, source))
                    start = anchor.range.last + 1
                    nextArticle++
                }
                paragraph(text.substring(start))
                attachments.getOrNull(index)?.let(::add)
            }
        } else attachments,
        mediaWarning = warning,
        articleTitle = articleTitle,
        sourceVideoCount = sourceVideoCount,
        uniqueVideo = sourceVideoCount == 1 && attachments.count(PostMarkdownAttachment::isVideo) == 1,
    )
}

private val ARTICLE_ANCHOR = Regex("""(?m)^<a id="article-(\d+)"></a>\n\n# (.+)\n\n來源：<([^>\n]+)>$""")

internal fun List<PostArchiveEntry>.threadText() =
    map(PostArchiveEntry::text).filter(String::isNotBlank).joinToString("\n\n")

internal class ThreadMarkdown {
    private val entries = mutableListOf<PostArchiveEntry>()
    private var id: String? = null
    private var start = 0
    private val lines = mutableListOf<String>()
    var articleTitle: String? = null
    var interrupted = false
        private set

    fun readLine(line: String, attachmentCount: Int) {
        val heading = THREAD_HEADING.matchEntire(line)
        when {
            heading != null -> {
                finish(attachmentCount)
                id = heading.groupValues[1]
                start = attachmentCount
            }
            line == "> ${interruptionLabel(entries.size + 1)}" -> interrupted = true
            id != null -> lines += line
        }
    }

    fun finish(attachmentCount: Int): List<PostArchiveEntry> {
        val entryId = id ?: return entries
        val quoteStart = lines.indexOf("> **引用**")
        val quote = if (quoteStart < 0) null else {
            val quoted = lines.subList(quoteStart, lines.size)
            val content = quoted.drop(1).map { it.removePrefix(">").removePrefix(" ") }
            quoted.clear()
            content.readContent()
        }
        val reply = lines.firstOrNull()?.takeIf { it.startsWith("回覆：") }
            ?.substringAfterLast('[')?.substringBefore(']')
        val post = lines.readContent()
        entries += PostArchiveEntry(entryId, post.sourceUrl, post.text, post.author, post.publishedAt, reply,
            quote, attachmentCount - start, articleTitle)
        lines.clear()
        articleTitle = null
        id = null
        return entries
    }

    private fun List<String>.readContent(): PostQuote {
        val header = takeWhile(String::isNotBlank).map(String::trimEnd)
        val author = header.firstOrNull { it.startsWith("作者：") }?.removePrefix("作者：")?.unescapePostMarkdown()
        val time = header.firstOrNull { it.startsWith("時間：") }?.removePrefix("時間：")?.let {
            try {
                it.postDateLabel()
                it
            } catch (_: DateTimeException) {
                null
            }
        }
        val text = drop(header.size).joinToString("\n", transform = String::trimEnd).trim().unescapePostMarkdown()
        return PostQuote(header.firstNotNullOfOrNull(::postMarkdownSourceLink), text, author, time)
    }
}

private val THREAD_HEADING = Regex("""^## (?:主貼|第 \d+ 則) \[([a-zA-Z0-9_-]+)]$""")

internal fun postMarkdownSourceLink(line: String): String? = line.trimEnd().takeIf {
    it.startsWith("來源：<") && it.endsWith('>')
}?.removePrefix("來源：<")?.dropLast(1)?.takeIf(::isWebLink)

internal fun MutableList<String>.removePostAttribution(isArticle: Boolean = false): Pair<String?, String?> {
    val sourceIndex = if (isArticle) indexOfFirst { postMarkdownSourceLink(it) != null }
        else indexOfLast { postMarkdownSourceLink(it) != null }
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

internal const val MAX_INLINE_IMAGE_CHARS = 48_000_000

private fun decodeInlineImage(line: String, start: Int, file: File): File? {
    val end = line.lastIndex
    if (end - start !in 1..MAX_INLINE_IMAGE_CHARS) return null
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

internal const val ARCHIVE_VERSION_PREFIX = "[media-dler-archive]: "
internal val POST_VIDEO_LINK = Regex("""^\[(影片 \d+)\]\(media/(video-\d{2,}\.mp4)\)$""")
internal val POST_INLINE_IMAGE = Regex("""^!\[(圖片 \d+)\]\(data:image/[a-zA-Z0-9.+-]+;base64,""")
private val MARKDOWN_ESCAPE = Regex("""\\([\\`*_{}\[\]()#+.!|>~\-])""")
private const val MEDIA_FAILURE =
    """(?:\d+ 張圖片(?:、\d+ 部影片)?|\d+ 部影片)未能儲存(?:，請重新分享貼文以重試)?。"""
private const val MEDIA_STATUS = """(?:\d+ 個附件未勾選。|$MEDIA_FAILURE|原文附件已變更，未補齊缺件。)"""
internal val MEDIA_WARNING = Regex("""^> $MEDIA_STATUS(?: $MEDIA_STATUS){0,2}$""")
