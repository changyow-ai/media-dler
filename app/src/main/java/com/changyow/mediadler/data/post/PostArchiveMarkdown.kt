package com.changyow.mediadler.data.post

import java.io.File
import java.io.FilterOutputStream
import java.io.OutputStream
import java.net.URI
import java.util.Base64
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal object PostArchiveMarkdown {
    suspend fun write(archive: PostArchive, directory: File, output: OutputStream) {
        val source = URI(archive.sourceUrl)
        require(source.host != null && source.rawUserInfo == null &&
            (source.scheme.equals("https", true) || source.scheme.equals("http", true))) {
            "貼文來源網址無效"
        }
        archive.text.takeIf(String::isNotBlank)?.let { output.text("${plain(it)}\n\n") }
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
        output.text("來源：<${source.toASCIIString()}>\n\n")
        archive.mediaWarning?.let { output.text("> ${plain(it)}\n\n") }
        val (videos, images) = archive.media.partition(PostArchiveMedia::isVideo)
        val context = currentCoroutineContext()
        images.forEachIndexed { index, image ->
            output.text("![圖片 ${index + 1}](data:${image.mimeType};base64,")
            val leaveOpen = object : FilterOutputStream(output) {
                override fun close() = flush()
                override fun write(bytes: ByteArray, offset: Int, count: Int) = out.write(bytes, offset, count)
            }
            Base64.getEncoder().wrap(leaveOpen).use { encoded ->
                File(directory, image.relativePath).inputStream().use { input ->
                    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                    while (true) {
                        context.ensureActive()
                        val bytes = input.read(buffer)
                        if (bytes < 0) break
                        encoded.write(buffer, 0, bytes)
                    }
                }
            }
            output.text(")\n\n")
        }
        videos.forEachIndexed { index, video ->
            output.text("[影片 ${index + 1}](${video.relativePath})\n\n")
        }
    }

    private fun plain(value: String): String = value.replace("\\", "\\\\")
        .replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
        .replace("[", "\\[").replace("]", "\\]")

    private fun OutputStream.text(value: String) = write(value.toByteArray(Charsets.UTF_8))
}
