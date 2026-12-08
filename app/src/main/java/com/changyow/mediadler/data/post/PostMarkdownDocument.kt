package com.changyow.mediadler.data.post

import android.content.ContentResolver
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
    val attachments: List<PostMarkdownAttachment> = emptyList(),
    val mediaWarning: String? = null,
)

internal data class PostMarkdownAttachment(val label: String, val uri: Uri?, val isVideo: Boolean)

internal fun PostArchive.toDocument(store: PostArchiveStore): PostMarkdownDocument {
    val (videos, images) = media.partition(PostArchiveMedia::isVideo)
    return PostMarkdownDocument(
        title = "貼文備份",
        text = text,
        sourceUrl = sourceUrl,
        author = author,
        note = note,
        mediaWarning = mediaWarning,
        attachments = images.mapIndexed { index, item ->
            PostMarkdownAttachment("圖片 ${index + 1}", store.mediaFile(id, item.relativePath)?.let(Uri::fromFile), false)
        } + videos.mapIndexed { index, item ->
            PostMarkdownAttachment("影片 ${index + 1}", store.mediaFile(id, item.relativePath)?.let(Uri::fromFile), true)
        },
    )
}

/** Reads the standalone Markdown produced by v0.2.4 and resolves video paths in its own folder. */
internal suspend fun readPostMarkdown(
    resolver: ContentResolver,
    uri: Uri,
    name: String,
    images: File,
    findVideos: () -> Map<String, Uri>,
): PostMarkdownDocument {
    val attachments = mutableListOf<PostMarkdownAttachment>()
    val body = mutableListOf<String>()
    val note = mutableListOf<String>()
    var inNote = false
    var warning: String? = null
    val localVideos by lazy(findVideos)

    checkNotNull(resolver.openInputStream(uri)) { "無法開啟 Markdown" }.bufferedReader().use { reader ->
        reader.lineSequence().forEach { line ->
            currentCoroutineContext().ensureActive()
            val video = POST_VIDEO_LINK.matchEntire(line)
            val image = POST_INLINE_IMAGE.find(line)
            when {
                video != null -> {
                    val (label, name) = video.destructured
                    attachments += PostMarkdownAttachment(label, localVideos[name], isVideo = true)
                }
                image != null && line.endsWith(')') -> {
                    val output = File(images, "image-${attachments.size}")
                    val decoded = decodeInlineImage(line, image.range.last + 1, output)
                    attachments += PostMarkdownAttachment(image.groupValues[1], decoded?.let(Uri::fromFile), isVideo = false)
                }
                line == "> **我的備註**" -> inNote = true
                inNote && line.startsWith('>') -> note += line.removePrefix(">").removePrefix(" ")
                inNote && line.isBlank() -> inNote = false
                MEDIA_WARNING.matches(line) -> warning = line.removePrefix("> ")
                else -> {
                    inNote = false
                    body += line
                }
            }
        }
    }
    val (source, author) = body.removePostAttribution()
    return PostMarkdownDocument(
        title = name.substringBeforeLast('.'),
        text = body.joinToString("\n", transform = String::trimEnd).trim().unescapePostMarkdown(),
        sourceUrl = source,
        author = author,
        note = note.joinToString("\n").trim().takeIf(String::isNotEmpty)?.unescapePostMarkdown(),
        attachments = attachments,
        mediaWarning = warning,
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
private val MEDIA_WARNING = Regex("""^> (?:\d+ 張圖片(?:、\d+ 部影片)?|\d+ 部影片)未能儲存，請重新分享貼文以重試。$""")
