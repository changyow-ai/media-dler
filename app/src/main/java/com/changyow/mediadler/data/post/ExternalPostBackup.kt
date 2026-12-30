package com.changyow.mediadler.data.post

import android.content.Context
import android.net.Uri
import com.changyow.mediadler.appContainer
import com.changyow.mediadler.data.post.PostArchiveStore.Companion.MARKDOWN_NAME
import com.changyow.mediadler.data.storage.requireSafChildren
import com.changyow.mediadler.data.storage.sha256
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.util.Base64
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal data class CapturedExternalPost(
    val archive: PostArchive,
    val version: String?,
    val originalId: String?,
)

internal suspend fun captureExternalPost(
    context: Context,
    source: IndexedPostArchive,
    directory: File,
    includeNotes: Boolean,
): CapturedExternalPost {
    val resolver = context.contentResolver
    val videos by lazy {
        val folder = resolver.requireSafChildren(source.parentUri).single { it.isDirectory && it.name == "media" }
        resolver.requireSafChildren(folder.uri)
    }
    val edit = context.appContainer.postEdits.external(source.markdownUri) ?: source.metadata.takeIf {
        source.note != source.originalNote || source.category != null || source.labels != PostLabels()
    }
    return capturePostFiles(directory, source.modifiedAt, source.managedId, edit, includeNotes) { path ->
        val uri = when (path) {
            MARKDOWN_NAME -> source.markdownUri
            POST_ARTICLE_MARKDOWN_NAME -> source.articleUri
            else -> {
                val name = path.substringAfter('/')
                if (source.publishedVideos != null) source.publishedVideos[name]
                else videos.singleOrNull { !it.isDirectory && it.name == name }?.uri
            }
        }
        uri?.let(resolver::openInputStream)
    }
}

internal suspend fun Context.writeExternalPostZip(
    markdown: Uri,
    article: Uri?,
    videos: Map<String, Uri>,
    output: OutputStream,
    includeNotes: Boolean,
) {
    val directory = Files.createTempDirectory(cacheDir.toPath(), "post-zip-").toFile()
    try {
        val captured = capturePostFiles(directory, modifiedAt = 0) { path ->
            val uri = when (path) {
                MARKDOWN_NAME -> markdown
                POST_ARTICLE_MARKDOWN_NAME -> article
                else -> videos[path.substringAfter('/')]
            }
            uri?.let(contentResolver::openInputStream)
        }
        val source = PostArchiveZip.Source(captured.archive, directory, "外部副本", captured.originalId, captured.version)
        val result = PostArchiveZip.writeLibrary(listOf(source), output, includeNotes = includeNotes)
        check(result.count == 1) { result.unreadable.single().reason }
    } finally {
        directory.deleteRecursively()
    }
}

internal val archiveUuid = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")

internal suspend fun capturePostFiles(
    directory: File,
    modifiedAt: Long,
    managedId: String? = null,
    metadata: PostMetadata? = null,
    includeNotes: Boolean = true,
    open: (String) -> InputStream?,
): CapturedExternalPost {
    val context = currentCoroutineContext()
    val buffer = ByteArray(64 * 1024)
    return readStagedPost(directory, modifiedAt, managedId, metadata, includeNotes) { path ->
        val file = File(directory, path)
        try {
            checkNotNull(open(path)).use { input ->
                file.outputStream().use { output ->
                    while (true) {
                        context.ensureActive()
                        val count = input.read(buffer)
                        if (count < 0) break
                        output.write(buffer, 0, count)
                    }
                }
            }
            check(file.length() > 0)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            throw IOException("無法讀取備份檔案 $path")
        }
        file
    }
}

internal suspend fun readStagedPost(
    directory: File,
    modifiedAt: Long,
    managedId: String? = null,
    metadata: PostMetadata? = null,
    includeNotes: Boolean = true,
    stage: suspend (String) -> File,
): CapturedExternalPost {
    val context = currentCoroutineContext()
    val file = stage(MARKDOWN_NAME)
    val main = readPostMarkdown(file.inputStream(), MARKDOWN_NAME, directory) { null }
    val source = requireNotNull(main.sourceUrl?.takeIf { SocialPostPlatform.fromUrl(it) != null }) {
        "無法辨識 post.md 的來源"
    }
    val digest = file.inputStream().use { it.sha256() }
    val embedded = main.archiveVersion?.substringBefore('/')?.takeIf(archiveUuid::matches)
    val originalId = embedded ?: managedId?.takeIf(archiveUuid::matches)
    val time = main.archiveVersion?.substringAfter('/')?.toLongOrNull()?.takeIf { it >= 0 && embedded != null }
    val media = mutableListOf<PostArchiveMedia>()
    val mediaDir = File(directory, "media")
    if (main.attachments.isNotEmpty() || main.articleTitle != null) {
        check(mediaDir.mkdir()) { "無法建立附件資料夾" }
    }
    val videos = mutableSetOf<String>()
    var images = 0
    suspend fun collect(document: PostMarkdownDocument, article: Boolean): List<String> {
        val articleVideos = mutableListOf<String>()
        for (item in document.attachments) {
            context.ensureActive()
            val video = item.videoName
            if (video != null) {
                val path = "media/$video"
                if (!videos.add(path)) {
                    require(article) { "備份重複引用 $path" }
                    continue
                }
                if (article) articleVideos += path
                stage(path)
                media += PostArchiveMedia(path, "video/mp4")
            } else {
                val decoded = item.uri?.path?.let(::File)
                val name = if (article) POST_ARTICLE_MARKDOWN_NAME else MARKDOWN_NAME
                require(decoded != null && decoded.length() > 0) {
                    "無法讀取 $name 的${item.label}，每張圖片的 Base64 上限為 $MAX_INLINE_IMAGE_CHARS 字元"
                }
                if (article) {
                    check(decoded.delete())
                    continue
                }
                val type = checkNotNull(item.imageMimeType)
                val ext = when (type) {
                    "image/jpeg" -> "jpg"
                    "image/png", "image/gif", "image/bmp", "image/webp", "image/avif", "image/heic" -> type.substringAfter('/')
                    else -> error("post.md 的圖片格式不支援")
                }
                val path = "media/image-${(++images).toString().padStart(2, '0')}.$ext"
                check(decoded.renameTo(File(directory, path))) { "無法儲存 $path" }
                media += PostArchiveMedia(path, type)
            }
        }
        return articleVideos
    }
    collect(main, article = false)
    val article = main.articleTitle?.let { title ->
        val linked = stage(POST_ARTICLE_MARKDOWN_NAME)
        val header = readIndexedArchiveHeader(linked.inputStream(), 256_000)
        require(XPostExtractor.isSupported(source) && header.articleHeading == title) { "文章與貼文不符 article.md" }
        val document = readPostMarkdown(linked.inputStream(), linked.name, directory) { null }
        val titles = if (main.entries.isEmpty()) listOf(title) else main.entries.mapNotNull(PostArchiveEntry::articleTitle)
        require(titles.isNotEmpty() && document.article(titles.size + 1) == null &&
            titles.withIndex().all { (index, expected) ->
                val part = document.article(index + 1)
                part?.title == expected && part.sourceUrl?.let(XPostExtractor::isSupported) == true
            }
        ) { "文章與貼文不符 article.md" }
        if (!includeNotes && document.note != null) {
            val clean = File(directory, ".article")
            clean.outputStream().use { writeMarkdownWithoutNotes(linked.inputStream(), it) }
            check(clean.renameTo(linked)) { "無法儲存 article.md" }
        }
        PostArchiveArticle(title, collect(document, article = true))
    }
    val original = PostArchive(
        id = originalId ?: UUID.nameUUIDFromBytes(digest).toString(),
        sourceUrl = source,
        text = main.text,
        author = main.author,
        note = main.note,
        createdAt = time ?: modifiedAt.coerceAtLeast(0),
        media = media,
        article = article,
        sourceVideoCount = main.sourceVideoCount,
        category = metadata?.category,
        labels = metadata?.labels ?: main.labels,
        entries = main.entries,
        threadInterrupted = main.threadInterrupted,
        importedMediaWarning = main.mediaWarning,
    )
    with(PostArchiveZip) { original.validateThread() }
    val version = main.archiveVersion?.takeIf {
        time != null && it == "$embedded/$time" && Base64.getEncoder().encodeToString(digest) ==
            PostArchiveZip.generatedHash(null) { output -> PostArchiveMarkdown.write(original, directory, output) }
    }
    val note = when {
        !includeNotes -> null
        metadata != null -> metadata.note
        else -> main.note
    }
    val archive = original.copy(note = note, publicationNote = note)
    if (note != main.note || version == null && (main.entries.isNotEmpty() || images > 0)) {
        file.outputStream().buffered().use { PostArchiveMarkdown.write(archive, directory, it) }
    }
    return CapturedExternalPost(archive, version, originalId)
}

internal suspend fun writeMarkdownWithoutNotes(source: InputStream, output: OutputStream) {
    val context = currentCoroutineContext()
    val writer = output.bufferedWriter()
    source.bufferedReader().useLines { lines ->
        var inNote = false
        for (line in lines) {
            context.ensureActive()
            when {
                line == "> **我的備註**" -> inNote = true
                inNote && line.startsWith('>') -> continue
                inNote && line.isBlank() -> inNote = false
                else -> {
                    inNote = false
                    writer.appendLine(line)
                }
            }
        }
    }
    writer.flush()
}
