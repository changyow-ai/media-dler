package com.changyow.mediadler.data.post

import com.changyow.mediadler.core.model.VideoQuality
import com.changyow.mediadler.data.ytdlp.EngineInitializer
import java.io.File
import java.io.OutputStream
import java.nio.file.Files
import java.util.UUID
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

@Serializable
data class PostArchiveMedia(val relativePath: String, val mimeType: String) {
    val isVideo: Boolean get() = mimeType.startsWith("video/")
}

@Serializable
data class PostArchive(
    val id: String,
    val sourceUrl: String,
    val text: String,
    val author: String?,
    val note: String?,
    val createdAt: Long,
    val media: List<PostArchiveMedia>,
    val missingImages: Int = 0,
    val missingVideos: Int = 0,
) {
    val mediaWarning: String?
        get() = listOfNotNull(
            "${missingImages} 張圖片".takeIf { missingImages > 0 },
            "${missingVideos} 部影片".takeIf { missingVideos > 0 },
        ).takeIf(List<String>::isNotEmpty)?.joinToString("、", postfix = "未能儲存，請重新分享貼文以重試。")
}

/** Publishes each archive as a directory once its Markdown and media are complete. */
class PostArchiveStore(private val root: File, engine: EngineInitializer) {
    private val downloader = PostArchiveMediaDownloader(engine)
    private val mutations = Mutex()
    private val json = Json { ignoreUnknownKeys = true }

    suspend fun save(
        post: SocialPost,
        note: String? = null,
        id: String = UUID.randomUUID().toString(),
        videoQuality: VideoQuality = VideoQuality.BEST,
    ): PostArchive =
        withContext(Dispatchers.IO) {
            require(ID.matches(id))
            val destination = File(root, id)
            readArchive(destination)?.let { return@withContext it }
            check(post.text.isNotBlank() || post.media.isNotEmpty()) { "找不到可備份的貼文內容" }
            check(root.mkdirs() || root.isDirectory) { "無法建立貼文備份資料夾" }
            val staged = Files.createTempDirectory(root.toPath(), ".pending-").toFile()
            try {
                val mediaDir = File(staged, "media")
                if (post.media.isNotEmpty()) check(mediaDir.mkdir()) { "無法建立媒體資料夾" }
                var imageCount = 0
                var videoCount = 0
                var missingImages = 0
                var missingVideos = 0
                var mediaError: Exception? = null
                val attachments = post.media.mapNotNull { media ->
                    ensureActive()
                    val name = when (media.kind) {
                        PostMediaKind.IMAGE -> "image-${(++imageCount).toString().padStart(2, '0')}"
                        PostMediaKind.VIDEO -> "video-${(++videoCount).toString().padStart(2, '0')}"
                    }
                    try {
                        downloader.save(media, mediaDir, name, videoQuality)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        mediaError = mediaError ?: error
                        when (media.kind) {
                            PostMediaKind.IMAGE -> missingImages++
                            PostMediaKind.VIDEO -> missingVideos++
                        }
                        null
                    }
                }
                if (post.text.isBlank() && attachments.isEmpty()) throw mediaError ?: error("找不到可備份的貼文內容")
                val archive = PostArchive(id, post.sourceUrl, post.text, post.author, note?.trim()?.ifEmpty { null },
                    System.currentTimeMillis(), attachments, missingImages, missingVideos)
                File(staged, MARKDOWN_NAME).outputStream().use { output ->
                    val buffered = output.buffered()
                    PostArchiveMarkdown.write(archive, staged, buffered)
                    buffered.flush()
                    output.fd.sync()
                }
                File(staged, METADATA_NAME).outputStream().use { output ->
                    output.write(json.encodeToString(archive).toByteArray(Charsets.UTF_8))
                    output.fd.sync()
                }
                mutations.withLock {
                    ensureActive()
                    readArchive(destination)?.let { return@withLock it }
                    check(!destination.exists() && staged.renameTo(destination)) { "無法儲存貼文備份" }
                    archive
                }
            } finally {
                staged.deleteRecursively()
            }
        }

    suspend fun list(): List<PostArchive> = withContext(Dispatchers.IO) {
        root.listFiles().orEmpty().asSequence()
            .filter { it.isDirectory && ID.matches(it.name) }
            .mapNotNull(::readArchive)
            .sortedByDescending(PostArchive::createdAt)
            .toList()
    }

    suspend fun load(id: String): PostArchive? = withContext(Dispatchers.IO) {
        if (ID.matches(id)) readArchive(File(root, id)) else null
    }

    fun markdownFile(id: String): File? =
        if (ID.matches(id)) File(File(root, id), MARKDOWN_NAME).takeIf(File::isFile) else null

    fun mediaFile(id: String, relativePath: String): File? =
        if (ID.matches(id) && MEDIA_PATH.matches(relativePath)) {
            File(File(root, id), relativePath).takeIf(File::isFile)
        } else null

    /** Export the Markdown and its relative video paths together. Images are in the Markdown. */
    suspend fun exportZip(id: String, output: OutputStream) = withContext(Dispatchers.IO) {
        mutations.withLock {
            val archive = if (ID.matches(id)) readArchive(File(root, id)) else null
            checkNotNull(archive) { "找不到貼文備份" }
            val source = checkNotNull(markdownFile(id)) { "找不到貼文備份的 Markdown" }
            ZipOutputStream(output.buffered()).use { zip ->
                zip.copyFile(MARKDOWN_NAME, source)
                zip.setLevel(Deflater.NO_COMPRESSION)
                archive.media.filter(PostArchiveMedia::isVideo).forEach { media ->
                    val file = checkNotNull(mediaFile(id, media.relativePath)) { "找不到貼文備份的影片" }
                    zip.copyFile(media.relativePath, file)
                }
            }
        }
    }

    suspend fun delete(id: String): Boolean = withContext(Dispatchers.IO) {
        mutations.withLock {
            if (!ID.matches(id)) return@withLock false
            val directory = File(root, id)
            if (!directory.isDirectory) return@withLock false
            val removed = File(root, ".deleted-${UUID.randomUUID()}")
            directory.renameTo(removed) && removed.deleteRecursively()
        }
    }

    private fun readArchive(directory: File): PostArchive? = runCatching {
        if (!File(directory, MARKDOWN_NAME).isFile) return@runCatching null
        json.decodeFromString<PostArchive>(File(directory, METADATA_NAME).readText())
            .takeIf { it.id == directory.name }
    }.getOrNull()

    private suspend fun ZipOutputStream.copyFile(path: String, file: File) {
        putNextEntry(ZipEntry(path))
        file.inputStream().use { input ->
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            while (true) {
                currentCoroutineContext().ensureActive()
                val bytes = input.read(buffer)
                if (bytes < 0) break
                write(buffer, 0, bytes)
            }
        }
        closeEntry()
    }

    private companion object {
        const val MARKDOWN_NAME = "post.md"
        const val METADATA_NAME = "archive.json"
        val ID = Regex("[A-Za-z0-9_-]{1,128}")
        val MEDIA_PATH = Regex("media/(?:image|video)-[0-9]{2,}\\.[a-z0-9]+")
    }
}
