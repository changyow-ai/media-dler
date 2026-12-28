package com.changyow.mediadler.data.post

import com.changyow.mediadler.core.model.VideoQuality
import com.changyow.mediadler.data.ytdlp.EngineInitializer
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID
import java.util.zip.ZipFile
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
data class PostArchiveEntry(
    val id: String,
    val sourceUrl: String?,
    val text: String,
    val author: String?,
    val publishedAt: String?,
    val replyTo: String?,
    val quote: PostQuote?,
    val mediaCount: Int,
    val articleTitle: String?,
)

@Serializable
data class PostAttachment(
    val key: String,
    val kind: PostMediaKind,
    val selected: Boolean,
    val file: PostArchiveMedia? = null,
) {
    val missing: Boolean get() = selected && file == null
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
    val article: PostArchiveArticle? = null,
    val attachments: List<PostAttachment> = emptyList(),
    val fingerprint: String? = null,
    val videoQuality: VideoQuality = VideoQuality.BEST,
    val sourceChanged: Boolean = false,
    val repairJobId: String? = null,
    val sourceVideoCount: Int? = null,
    val category: String? = null,
    val publicationNote: String? = note,
    val entries: List<PostArchiveEntry> = emptyList(),
    val threadInterrupted: Boolean = false,
    val labels: PostLabels = PostLabels(),
    val originalId: String? = null,
    val importedMediaWarning: String? = null,
) {
    internal fun forExport() = copy(id = originalId ?: id, publicationNote = note, repairJobId = null, originalId = null)

    val mainMedia: List<PostArchiveMedia>
        get() = if (article == null) media else media.filter { it.relativePath !in article.mediaPaths }

    val canRepair: Boolean get() = fingerprint != null && attachments.any(PostAttachment::missing)

    val mediaWarning: String?
        get() {
            if (importedMediaWarning != null) return importedMediaWarning
            val excluded = attachments.count { !it.selected }
            val missing = listOfNotNull(
                "${missingImages} 張圖片".takeIf { missingImages > 0 },
                "${missingVideos} 部影片".takeIf { missingVideos > 0 },
            ).joinToString("、")
            return listOfNotNull(
                "$excluded 個附件未勾選。".takeIf { excluded > 0 },
                if (missing.isBlank()) null else if (canRepair) "${missing}未能儲存。"
                    else "${missing}未能儲存，請重新分享貼文以重試。",
                "原文附件已變更，未補齊缺件。".takeIf { sourceChanged },
            ).joinToString(" ").takeIf(String::isNotEmpty)
        }
}

class PostArchiveStore internal constructor(
    private val root: File,
    private val saveMedia: suspend (PostMedia, File, String, VideoQuality) -> PostArchiveMedia,
) {
    constructor(root: File, engine: EngineInitializer) : this(root, PostArchiveMediaDownloader(engine)::save)

    private val mutations = Mutex()
    private var index: List<PostArchive>? = null
    private val json = Json { ignoreUnknownKeys = true }

    suspend fun save(
        post: SocialPost,
        note: String? = null,
        id: String = UUID.randomUUID().toString(),
        videoQuality: VideoQuality = VideoQuality.BEST,
        selection: String? = null,
    ): PostArchive = withContext(Dispatchers.IO) {
        require(ID.matches(id))
        val destination = File(root, id)
        load(id)?.let { return@withContext it }
        val selected = post.selectedAttachments(selection)
        check(post.hasContent || selected.any { it }) { "找不到可備份的貼文內容" }
        val original = PostArchive(
            id, post.sourceUrl, post.text, post.author, note?.trim()?.ifEmpty { null },
            System.currentTimeMillis(), emptyList(), videoQuality = videoQuality, fingerprint = post.postFingerprint(),
            sourceVideoCount = post.media.count { it.kind == PostMediaKind.VIDEO },
            attachments = post.media.mapIndexed { index, item -> PostAttachment(item.assetKey(), item.kind, selected[index]) },
            entries = post.entries.map { entry ->
                PostArchiveEntry(
                    entry.id, entry.sourceUrl, entry.text, entry.author, entry.publishedAt,
                    entry.replyTo, entry.quote, 0, entry.article?.title,
                )
            },
            threadInterrupted = post.threadInterrupted,
        )
        check(root.mkdirs() || root.isDirectory) { "無法建立貼文備份資料夾" }
        val staged = Files.createTempDirectory(root.toPath(), ".pending-").toFile()
        try {
            val archive = saveMissing(original, post, staged, staged)
            writeArchive(archive, staged, staged)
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

    internal suspend fun repair(id: String, post: SocialPost, repairJobId: String? = null): PostArchive =
        withContext(Dispatchers.IO) {
            require(ID.matches(id))
            mutations.withLock {
                val directory = File(root, id)
                val existing = checkNotNull(readArchive(directory)) { "找不到貼文備份" }
                if (!existing.canRepair || repairJobId != null && existing.repairJobId == repairJobId) return@withLock existing
                val staged = Files.createTempDirectory(root.toPath(), ".pending-").toFile()
                try {
                    val changed = existing.fingerprint != post.postFingerprint()
                    val updated = existing.copy(sourceChanged = changed, repairJobId = repairJobId)
                    val result = if (changed) updated else saveMissing(updated, post, directory, staged)
                    writeArchive(result, directory, staged)
                    ensureActive()
                    check(staged.renameTo(File(directory, ".repair"))) { "無法更新貼文備份" }
                    finishRepair(directory)
                    result
                } finally {
                    staged.deleteRecursively()
                }
            }
        }

    private suspend fun saveMissing(
        archive: PostArchive, post: SocialPost, directory: File, staged: File,
    ): PostArchive {
        val mediaDir = File(directory, "media")
        if (archive.attachments.any(PostAttachment::missing)) {
            check(mediaDir.isDirectory || mediaDir.mkdir()) { "無法建立媒體資料夾" }
        }
        var images = 0
        var videos = 0
        val slots = archive.attachments.mapIndexed { index, slot ->
            currentCoroutineContext().ensureActive()
            if (!slot.selected) return@mapIndexed slot
            val name = when (slot.kind) {
                PostMediaKind.IMAGE -> "image-${(++images).toString().padStart(2, '0')}"
                PostMediaKind.VIDEO -> "video-${(++videos).toString().padStart(2, '0')}"
            }
            if (!slot.missing) return@mapIndexed slot
            try {
                slot.copy(file = saveMedia(post.media[index], mediaDir, name, archive.videoQuality))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                slot
            }
        }
        val article = post.article
        val inline = mutableListOf<PostArchiveMedia?>()
        var position = 0
        val entries = archive.entries.mapIndexed { index, original ->
            val entry = post.entries[index]
            val end = position + entry.media.size
            val saved = slots.subList(position, end).count { it.file != null }
            position = end + entry.articleMedia.size
            for (index in end until position) inline += slots[index].file
            original.copy(mediaCount = saved)
        }
        if (entries.isEmpty() && article != null) {
            val byUrl = post.media.indices.associate { post.media[it].url to slots[it].file }
            for (block in article.blocks) if (block is PostArticleBlock.Media) inline += byUrl.getValue(block.url)
        }
        val articleFiles = inline.filterNotNull().toSet()
        val media = slots.mapNotNull { slot -> slot.file?.takeIf { it.isVideo || it !in articleFiles } }
        if (article != null) {
            File(staged, POST_ARTICLE_MARKDOWN_NAME).writeMarkdown { output ->
                PostArchiveMarkdown.writeArticle(article, inline, directory, output)
            }
        }
        return archive.copy(
            attachments = slots,
            media = media,
            missingImages = slots.count { it.missing && it.kind == PostMediaKind.IMAGE },
            missingVideos = slots.count { it.missing && it.kind == PostMediaKind.VIDEO },
            article = article?.let {
                PostArchiveArticle(it.title, articleFiles.filter(PostArchiveMedia::isVideo).map(PostArchiveMedia::relativePath))
            },
            entries = entries,
        )
    }

    private suspend fun writeArchive(archive: PostArchive, directory: File, staged: File) {
        File(staged, MARKDOWN_NAME).writeMarkdown { PostArchiveMarkdown.write(archive, directory, it) }
        writeMetadata(staged, archive)
    }

    private fun finishRepair(directory: File) {
        val pending = File(directory, ".repair")
        if (!pending.isDirectory) return
        index = null
        for (name in listOf("media", POST_ARTICLE_MARKDOWN_NAME, MARKDOWN_NAME, METADATA_NAME)) {
            val file = File(pending, name)
            if (file.exists()) Files.move(file.toPath(), File(directory, name).toPath(),
                StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        }
        check(pending.delete()) { "無法完成貼文備份更新" }
    }

    suspend fun list(refresh: Boolean = false): List<PostArchive> = withContext(Dispatchers.IO) {
        mutations.withLock {
            if (refresh) index = null
            archives()
        }
    }

    private fun archives(): List<PostArchive> = index ?: root.listFiles().orEmpty().asSequence()
        .filter { it.isDirectory && ID.matches(it.name) }
        .mapNotNull(::readArchive)
        .sortedByDescending(PostArchive::createdAt)
        .toList().also { index = it }

    suspend fun load(id: String): PostArchive? = withContext(Dispatchers.IO) {
        mutations.withLock { if (ID.matches(id)) readArchive(File(root, id)) else null }
    }

    internal suspend fun updateMetadata(id: String, edit: (PostMetadata) -> PostMetadata): PostMetadata = withContext(Dispatchers.IO) {
        require(ID.matches(id))
        mutations.withLock {
            val directory = File(root, id)
            val current = checkNotNull(readArchive(directory)) { "找不到貼文備份" }
            val metadata = edit(PostMetadata(current.note, current.category, current.labels))
            val updated = current.copy(note = metadata.note, category = metadata.category, labels = metadata.labels)
            if (updated == current) return@withLock metadata
            val staged = Files.createTempDirectory(directory.toPath(), ".editing-").toFile()
            try {
                if (updated.note != current.note) {
                    File(staged, MARKDOWN_NAME).writeMarkdown { PostArchiveMarkdown.write(updated, directory, it) }
                }
                writeMetadata(staged, updated)
                ensureActive()
                check(staged.renameTo(File(directory, EDIT_DIRECTORY))) { "無法儲存編輯" }
                index = null
                finishEdit(directory)
                metadata
            } finally {
                staged.deleteRecursively()
            }
        }
    }

    private fun finishEdit(directory: File) {
        val pending = File(directory, EDIT_DIRECTORY)
        if (!pending.isDirectory) return
        for (name in listOf(MARKDOWN_NAME, METADATA_NAME)) {
            val file = File(pending, name)
            if (file.exists()) check(file.renameTo(File(directory, name))) { "無法更新 $name" }
        }
        check(pending.delete()) { "無法移除編輯暫存" }
    }

    private fun writeMetadata(directory: File, archive: PostArchive) {
        File(directory, METADATA_NAME).outputStream().use { output ->
            output.write(json.encodeToString(archive).toByteArray(Charsets.UTF_8))
            output.fd.sync()
        }
    }

    internal suspend fun <T> withPublicationMarkdown(archive: PostArchive, publish: suspend (File) -> T): T =
        mutations.withLock {
            val directory = File(root, archive.id)
            val local = checkNotNull(readArchive(directory)) { "找不到貼文備份" }
            if (local.note == archive.note) return@withLock publish(File(directory, MARKDOWN_NAME))
            val queued = File(directory, ".queued.md")
            try {
                queued.writeMarkdown { PostArchiveMarkdown.write(archive, directory, it) }
                publish(queued)
            } finally {
                queued.delete()
            }
        }

    fun markdownFile(id: String): File? =
        if (ID.matches(id)) File(File(root, id), MARKDOWN_NAME).takeIf(File::isFile) else null

    fun articleMarkdownFile(id: String): File? =
        if (ID.matches(id)) File(File(root, id), POST_ARTICLE_MARKDOWN_NAME).takeIf(File::isFile) else null

    fun mediaFile(id: String, relativePath: String): File? =
        if (ID.matches(id) && MEDIA_PATH.matches(relativePath)) {
            File(File(root, id), relativePath).takeIf(File::isFile)
        } else null

    suspend fun exportZip(id: String, output: OutputStream, includeNotes: Boolean = true) = withContext(Dispatchers.IO) {
        mutations.withLock {
            val archive = if (ID.matches(id)) readArchive(File(root, id)) else null
            checkNotNull(archive) { "找不到貼文備份" }
            val source = PostArchiveZip.Source(archive, File(root, id), "App 內")
            val result = PostArchiveZip.writeLibrary(listOf(source), output, includeNotes = includeNotes)
            check(result.count == 1) { result.unreadable.single().reason }
        }
    }

    internal suspend fun exportLibrary(
        output: OutputStream,
        external: List<PostArchiveZip.Source> = emptyList(),
        unreadable: List<PostArchiveZip.Failure> = emptyList(),
        includeNotes: Boolean = true,
        includeLocal: Boolean = true,
        singleId: String? = null,
    ): PostArchiveZip.Manifest = withContext(Dispatchers.IO) {
        mutations.withLock {
            val failures = unreadable.toMutableList()
            val sources = mutableListOf<PostArchiveZip.Source>()
            if (includeLocal) {
                val directories = if (singleId == null) root.listFiles().orEmpty()
                    .filter { it.isDirectory && ID.matches(it.name) &&
                        (File(it, METADATA_NAME).exists() || File(it, MARKDOWN_NAME).exists()) }
                    .sortedBy { it.name }
                else listOf(File(root, singleId.also { require(ID.matches(it)) }))
                for (directory in directories) {
                    ensureActive()
                    val archive = readArchive(directory)
                    if (archive == null) {
                        failures += PostArchiveZip.Failure("App 內", directory.name.takeIf(archiveUuid::matches), "無法讀取貼文")
                    } else {
                        sources += PostArchiveZip.Source(archive, directory, "App 內")
                    }
                }
            }
            PostArchiveZip.writeLibrary(sources + external, output, failures, includeNotes)
        }
    }

    suspend fun importZip(input: InputStream, cache: File): Boolean = withContext(Dispatchers.IO) {
        withPostZip(input, cache) { zip, manifest ->
            require(manifest.items.size == 1) { "請選擇單篇貼文備份" }
            restoreItem(zip, manifest.items.single(), cache) {
                throw IllegalArgumentException("相同識別碼已有不同的貼文，已保留原本的收藏")
            }
        }
    }

    internal suspend fun restoreItem(
        zip: ZipFile,
        item: PostArchiveZip.Item,
        cache: File,
        preservePublished: Boolean = false,
        confirm: suspend () -> Boolean,
    ): Boolean = withContext(Dispatchers.IO) {
        check(root.mkdirs() || root.isDirectory) { "無法建立貼文備份資料夾" }
        val staged = Files.createTempDirectory(cache.toPath(), "post-import-").toFile()
        try {
            val incoming = PostArchiveZip.restore(zip, item, staged)
            suspend fun install(allowCopy: Boolean): Boolean? = mutations.withLock {
                ensureActive()
                val versions = archives().filter { it.id == incoming.id || it.originalId == incoming.id }
                for (existing in versions) {
                    val hashes = try {
                        PostArchiveZip.hashes(existing, File(root, existing.id))
                    } catch (_: java.io.IOException) {
                        continue
                    }
                    if (item.matches(existing, hashes)) return@withLock false
                }
                val separate = preservePublished || versions.isNotEmpty()
                if (separate && !allowCopy) return@withLock null
                val archive = if (!separate) incoming else
                    incoming.copy(id = UUID.randomUUID().toString(), originalId = incoming.id)
                val destination = File(root, archive.id)
                writeMetadata(staged, archive)
                ensureActive()
                if (destination.exists()) {
                    require(destination.isDirectory && listOf("media", POST_ARTICLE_MARKDOWN_NAME, MARKDOWN_NAME, METADATA_NAME)
                        .none { File(destination, it).exists() }) { "相同識別碼的備份仍有檔案，已保留原本的收藏" }
                    check(staged.renameTo(File(destination, ".repair"))) { "無法儲存貼文備份" }
                    finishRepair(destination)
                } else {
                    check(staged.renameTo(destination)) { "無法儲存貼文備份" }
                }
                index = index?.let { (it + archive).sortedByDescending(PostArchive::createdAt) }
                true
            }
            install(false) ?: (confirm() && checkNotNull(install(true)))
        } finally {
            staged.deleteRecursively()
        }
    }

    internal suspend fun removeLocal(id: String): Boolean = withContext(Dispatchers.IO) {
        mutations.withLock {
            require(ID.matches(id))
            val directory = File(root, id)
            if (readArchive(directory) == null) return@withLock false
            index = null
            val content = listOf("media", POST_ARTICLE_MARKDOWN_NAME, MARKDOWN_NAME, METADATA_NAME)
            content.map { File(directory, it) }.all { !it.exists() || it.deleteRecursively() }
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

    private fun readArchive(directory: File): PostArchive? {
        finishRepair(directory)
        finishEdit(directory)
        return decodeArchive(directory)
    }

    private fun decodeArchive(directory: File): PostArchive? = runCatching {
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

    internal companion object {
        private const val EDIT_DIRECTORY = ".pending-edit"
        const val MARKDOWN_NAME = "post.md"
        const val METADATA_NAME = "archive.json"
        val ID = Regex("[A-Za-z0-9_-]{1,128}")
        val MEDIA_PATH = Regex("media/(?:image|video)-[0-9]{2,}\\.[a-z0-9]+")
    }
}
