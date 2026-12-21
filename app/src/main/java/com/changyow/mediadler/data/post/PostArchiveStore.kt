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
data class PostArchiveMedia(val relativePath: String, val mimeType: String, val fingerprint: String? = null) {
    val isVideo: Boolean get() = mimeType.startsWith("video/")
}

@Serializable
data class PostArchiveArticle(val title: String, val mediaPaths: List<String>)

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
    val article: PostArchiveArticle? = null,
    val sourceVideoCount: Int? = null,
) {
    val mainMedia: List<PostArchiveMedia>
        get() = if (article == null) media else media.filter { it.relativePath !in article.mediaPaths }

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
    private var index: List<PostArchive>? = null
    private val json = Json { ignoreUnknownKeys = true }

    suspend fun save(
        post: SocialPost,
        note: String? = null,
        id: String = UUID.randomUUID().toString(),
        videoQuality: VideoQuality = VideoQuality.BEST,
        sourceVideoCount: Int = post.media.count { it.kind == PostMediaKind.VIDEO },
    ): PostArchive =
        withContext(Dispatchers.IO) {
            require(ID.matches(id))
            val destination = File(root, id)
            readArchive(destination)?.let { return@withContext it }
            check(post.text.isNotBlank() || post.media.isNotEmpty() || post.article != null) { "找不到可備份的貼文內容" }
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
                        media.url to downloader.save(media, mediaDir, name, videoQuality)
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
                val article = post.article
                if (post.text.isBlank() && attachments.isEmpty() && article == null) {
                    throw mediaError ?: error("找不到可備份的貼文內容")
                }
                val articleUrls = article?.blocks.orEmpty().filterIsInstance<PostArticleBlock.Media>()
                    .mapTo(mutableSetOf(), PostArticleBlock.Media::url)
                val (articleMedia, mainMedia) = attachments.partition { (url, _) -> url in articleUrls }
                val articleVideos = articleMedia.map { it.second }.filter(PostArchiveMedia::isVideo)
                val archiveArticle = article?.let { PostArchiveArticle(it.title, articleVideos.map(PostArchiveMedia::relativePath)) }
                val archive = PostArchive(id, post.sourceUrl, post.text, post.author, note?.trim()?.ifEmpty { null },
                    System.currentTimeMillis(), mainMedia.map { it.second } + articleVideos, missingImages, missingVideos, archiveArticle,
                    sourceVideoCount)
                if (article != null) {
                    File(staged, POST_ARTICLE_MARKDOWN_NAME).writeMarkdown { output ->
                        PostArchiveMarkdown.writeArticle(article, articleMedia.toMap(), staged, output)
                    }
                    articleMedia.map { it.second }.filterNot(PostArchiveMedia::isVideo).forEach { image ->
                        check(File(staged, image.relativePath).delete()) { "無法清除文章圖片暫存" }
                    }
                    if (archive.media.isEmpty() && mediaDir.isDirectory) {
                        check(mediaDir.delete()) { "無法清除空的媒體資料夾" }
                    }
                }
                File(staged, MARKDOWN_NAME).writeMarkdown { output -> PostArchiveMarkdown.write(archive, staged, output) }
                File(staged, METADATA_NAME).outputStream().use { output ->
                    output.write(json.encodeToString(archive).toByteArray(Charsets.UTF_8))
                    output.fd.sync()
                }
                mutations.withLock {
                    ensureActive()
                    readArchive(destination)?.let { return@withLock it }
                    check(!destination.exists() && staged.renameTo(destination)) { "無法儲存貼文備份" }
                    index = index?.let { listOf(archive) + it }
                    archive
                }
            } finally {
                staged.deleteRecursively()
            }
        }

    suspend fun list(refresh: Boolean = false): List<PostArchive> = withContext(Dispatchers.IO) {
        mutations.withLock {
            if (!refresh) index?.let { return@withLock it }
            root.listFiles().orEmpty().asSequence()
                .filter { it.isDirectory && ID.matches(it.name) }
                .mapNotNull(::readArchive)
                .sortedByDescending(PostArchive::createdAt)
                .toList().also { index = it }
        }
    }

    suspend fun load(id: String): PostArchive? = withContext(Dispatchers.IO) {
        if (ID.matches(id)) readArchive(File(root, id)) else null
    }

    fun markdownFile(id: String): File? =
        if (ID.matches(id)) File(File(root, id), MARKDOWN_NAME).takeIf(File::isFile) else null

    fun articleMarkdownFile(id: String): File? =
        if (ID.matches(id)) File(File(root, id), POST_ARTICLE_MARKDOWN_NAME).takeIf(File::isFile) else null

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
                if (archive.article != null) {
                    val article = checkNotNull(articleMarkdownFile(id)) { "找不到文章的 Markdown" }
                    zip.copyFile(POST_ARTICLE_MARKDOWN_NAME, article)
                }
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
            if (!directory.renameTo(removed)) return@withLock false
            index = index?.filterNot { it.id == id }
            removed.deleteRecursively()
        }
    }

    private fun readArchive(directory: File): PostArchive? = runCatching {
        if (!File(directory, MARKDOWN_NAME).isFile) return@runCatching null
        json.decodeFromString<PostArchive>(File(directory, METADATA_NAME).readText())
            .takeIf { it.id == directory.name && (it.article == null || File(directory, POST_ARTICLE_MARKDOWN_NAME).isFile) }
    }.getOrNull()

    private suspend fun File.writeMarkdown(write: suspend (OutputStream) -> Unit) = outputStream().use { output ->
        val buffered = output.buffered()
        write(buffered)
        buffered.flush()
        output.fd.sync()
    }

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
