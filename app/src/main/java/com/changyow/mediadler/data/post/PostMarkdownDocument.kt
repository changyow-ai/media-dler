package com.changyow.mediadler.data.post

import android.content.ContentResolver
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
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
    file: DocumentFile,
    images: File,
): PostMarkdownDocument {
    val attachments = mutableListOf<PostMarkdownAttachment>()
    val body = mutableListOf<String>()
    val note = mutableListOf<String>()
    var inNote = false
    val localVideos by lazy {
        file.parentFile?.findFile("media")?.takeIf(DocumentFile::isDirectory)?.listFiles()
            ?.filter(DocumentFile::isFile)?.associateBy(DocumentFile::getName).orEmpty()
    }

    checkNotNull(resolver.openInputStream(file.uri)) { "無法開啟 Markdown" }.bufferedReader().use { reader ->
        reader.lineSequence().forEach { line ->
            currentCoroutineContext().ensureActive()
            val video = VIDEO_LINK.matchEntire(line)
            val image = INLINE_IMAGE.find(line)
            when {
                video != null -> {
                    val (label, name) = video.destructured
                    attachments += PostMarkdownAttachment(label, localVideos[name]?.uri, isVideo = true)
                }
                image != null && line.endsWith(')') -> {
                    val output = File(images, "image-${attachments.size}")
                    val decoded = decodeInlineImage(line, image.range.last + 1, output)
                    attachments += PostMarkdownAttachment(image.groupValues[1], decoded?.let(Uri::fromFile), isVideo = false)
                }
                line == "> **我的備註**" -> inNote = true
                inNote && line.startsWith('>') -> note += line.removePrefix(">").removePrefix(" ")
                inNote && line.isBlank() -> inNote = false
                else -> {
                    inNote = false
                    body += line
                }
            }
        }
    }
    val sourceIndex = body.indexOfLast { sourceLink(it) != null }
    val source = if (sourceIndex >= 0) sourceLink(body.removeAt(sourceIndex)) else null
    val author = body.getOrNull(sourceIndex - 1)?.takeIf { it.startsWith("作者：") }?.let {
        body.removeAt(sourceIndex - 1).removePrefix("作者：").trim().unescapePostMarkdown()
    }
    return PostMarkdownDocument(
        title = file.name?.substringBeforeLast('.') ?: "貼文備份",
        text = body.joinToString("\n").trim().unescapePostMarkdown(),
        sourceUrl = source,
        author = author,
        note = note.joinToString("\n").trim().takeIf(String::isNotEmpty)?.unescapePostMarkdown(),
        attachments = attachments,
    )
}

private fun sourceLink(line: String): String? = line.trimEnd().takeIf {
    it.startsWith("來源：<") && it.endsWith('>')
}?.removePrefix("來源：<")?.dropLast(1)?.takeIf(::isWebLink)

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

private fun String.unescapePostMarkdown() = replace("&lt;", "<").replace("&gt;", ">")
    .replace("&amp;", "&").replace("\\[", "[").replace("\\]", "]").replace("\\\\", "\\")

private val VIDEO_LINK = Regex("""^\[(影片 \d+)\]\(media/(video-\d{2,}\.mp4)\)$""")
private val INLINE_IMAGE = Regex("""^!\[(圖片 \d+)\]\(data:image/[a-zA-Z0-9.+-]+;base64,""")
