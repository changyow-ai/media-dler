package com.changyow.mediadler

import android.content.ClipData
import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider
import java.io.File
import java.io.OutputStream
import java.nio.file.Files

private const val SHARE_CACHE_AGE_MS = 24 * 60 * 60 * 1000L
private val UNSAFE_SHARE_FILENAME = Regex("""[\\/:*?\"<>|\p{Cc}]""")

internal suspend fun Context.stagePostShare(
    name: String,
    extension: String,
    write: suspend (OutputStream) -> Unit,
): File {
    val root = Files.createDirectories(cacheDir.toPath().resolve("post-shares")).toFile()
    val staleBefore = System.currentTimeMillis() - SHARE_CACHE_AGE_MS
    root.listFiles().orEmpty().filter { it.name.startsWith("share-") && it.lastModified() < staleBefore }
        .forEach(File::deleteRecursively)
    val directory = Files.createTempDirectory(root.toPath(), "share-").toFile()
    val safeName = name.replace(UNSAFE_SHARE_FILENAME, "_").trim().take(80).ifBlank { "貼文備份" }
    val destination = File(directory, "$safeName.$extension")
    var complete = false
    try {
        destination.outputStream().buffered().use { write(it) }
        complete = true
        return destination
    } finally {
        if (!complete) directory.deleteRecursively()
    }
}

internal fun Context.sharePostFile(file: File, mimeType: String, title: String) {
    val uri = FileProvider.getUriForFile(this, "$packageName.post-share", file)
    val send = Intent(Intent.ACTION_SEND).apply {
        type = mimeType
        putExtra(Intent.EXTRA_STREAM, uri)
        clipData = ClipData.newRawUri(file.name, uri)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    startActivity(Intent.createChooser(send, title))
}
