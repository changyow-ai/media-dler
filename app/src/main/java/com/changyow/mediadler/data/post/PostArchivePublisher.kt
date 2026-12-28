package com.changyow.mediadler.data.post

import android.content.Context
import android.net.Uri
import android.os.Build
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.provider.OpenableColumns
import com.changyow.mediadler.appContainer
import com.changyow.mediadler.core.model.StorageMode
import com.changyow.mediadler.core.repo.DownloadOutput
import com.changyow.mediadler.core.repo.SettingsRepository
import com.changyow.mediadler.data.storage.CompletedArtifact
import com.changyow.mediadler.data.storage.CompletedArtifactPublication
import com.changyow.mediadler.data.storage.MediaStoreStorage
import com.changyow.mediadler.data.storage.PublicationTarget
import com.changyow.mediadler.data.storage.SafStorage
import com.changyow.mediadler.data.storage.sha256
import java.io.File
import java.io.InputStream
import java.util.Base64
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal data class PostBackupLocation(
    val path: String,
    val published: Boolean,
    val external: IndexedPostArchive?,
    val markdownUri: Uri? = null,
)

internal fun Uri.samePostDocument(other: Uri): Boolean =
    this == other || authority == other.authority && DocumentsContract.isTreeUri(this) &&
        DocumentsContract.isTreeUri(other) && DocumentsContract.getDocumentId(this) == DocumentsContract.getDocumentId(other)

private fun Uri.hasSeparateCopy(id: String, copies: List<IndexedPostArchive>): Boolean =
    if (DocumentsContract.isTreeUri(this)) copies.any { samePostDocument(it.markdownUri) }
    else copies.any { it.managedId == id }

internal fun PostBackupLocation.isSeparate(id: String, separateCopies: List<IndexedPostArchive>): Boolean =
    markdownUri?.hasSeparateCopy(id, separateCopies) == true

internal data class PublishedPostFiles(val markdown: Uri, val article: Uri?, val videos: Map<String, Uri>)

internal class PostArchivePublisher(
    private val context: Context,
    private val settings: SettingsRepository,
    private val mediaStore: MediaStoreStorage,
    private val saf: SafStorage,
    private val archiveRoot: File,
    private val archives: PostArchiveStore,
) {
    private val resolver = context.contentResolver
    private val mutex = Mutex()

    fun writeLocation(): Flow<String> = settings.settings.map { path(it.storageMode, it.safTreeUri) }

    private fun path(mode: StorageMode, tree: String?): String = when (mode) {
        StorageMode.DOWNLOADS -> "Download/media-dler/$SOCIAL_POSTS"
        StorageMode.SAF -> tree?.let { "${Uri.parse(it).lastPathSegment}/$SOCIAL_POSTS" } ?: "尚未選擇寫入資料夾"
    }

    private fun records(id: String): Map<Int, CompletedArtifact> {
        require(ARCHIVE_ID.matches(id))
        return File(archiveRoot, id).list().orEmpty().mapNotNull { name ->
            RECORD.matchEntire(name)?.groupValues?.get(1)?.toInt()
        }.sorted().associateWith { index ->
            val record = checkNotNull(journal(index).read(id))
            if (File(record.sourcePath).name == ".queued.md") {
                record.copy(sourcePath = File(archiveRoot, "$id/post.md").canonicalPath)
            } else record
        }
    }

    suspend fun repair(id: String, post: SocialPost, repairJobId: String? = null): PostArchive = withContext(Dispatchers.IO) {
        mutex.withLock {
            val current = checkNotNull(archives.load(id)) { "找不到貼文備份" }
            val previous = records(id).values
            if (previous.any { it.postDigest == null || it.copied && !it.published || it.replacingDigest != null }) {
                publishLocked(current)
            }
            archives.repair(id, post, repairJobId)
        }
    }

    suspend fun publish(archive: PostArchive, note: String? = archive.publicationNote): DownloadOutput =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                val current = checkNotNull(archives.load(archive.id)) { "找不到貼文備份" }
                publishLocked(current.copy(publicationNote = note))
            }
        }

    suspend fun publishRepair(id: String) = withContext(Dispatchers.IO) {
        mutex.withLock {
            if (records(id).isEmpty()) return@withLock
            publishLocked(checkNotNull(archives.load(id)) { "找不到貼文備份" })
        }
    }

    private suspend fun publishLocked(archive: PostArchive): DownloadOutput {
        val id = archive.id
        require(UUID.fromString(id).toString() == id) { "貼文備份識別碼無效" }
        val existing = records(id)
        val pinned = existing.values.firstOrNull()
        val (mode, tree) = if (pinned == null) {
            val selected = settings.settings.first()
            when (selected.storageMode) {
                StorageMode.DOWNLOADS -> check(Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    "Android 9 請到設定選擇儲存資料夾後重試"
                }
                StorageMode.SAF -> saf.requireWritableTree(selected.safTreeUri)
            }
            selected.storageMode to selected.safTreeUri
        } else pinned.mode to pinned.treeUri
        val title = archiveDisplayName(id, archive.author, archive.text, archive.article?.title)
        val videos = archive.media.filter(PostArchiveMedia::isVideo)
        val grouped = videos.isNotEmpty() || archive.missingVideos > 0 || archive.article != null
        val folders = if (grouped) listOf(SOCIAL_POSTS, title) else listOf(SOCIAL_POSTS)
        val files = buildList {
            for (video in videos) {
                val source = checkNotNull(archives.mediaFile(id, video.relativePath)) { "找不到貼文備份的影片" }
                add(Artifact(source, folders + "media", source.name, video.mimeType))
            }
            if (archive.article != null) {
                val source = checkNotNull(archives.articleMarkdownFile(id)) { "找不到 X 文章的 Markdown" }
                add(Artifact(source, folders, POST_ARTICLE_MARKDOWN_NAME, MARKDOWN_MIME))
            }
            val markdown = checkNotNull(archives.markdownFile(id)) { "找不到貼文備份的 Markdown" }
            add(Artifact(markdown, folders, if (grouped) "post.md" else "$title.md", MARKDOWN_MIME))
        }
        val bySource = existing.entries.associateBy { it.value.sourcePath }
        var next = (existing.keys.maxOrNull() ?: 0) + 1
        suspend fun publishFile(item: Artifact, source: File): DownloadOutput {
            val previous = bySource[item.source.canonicalPath]
            val number = previous?.key ?: next++
            val journal = journal(number)
            val old = previous?.value
            val digest = if (old?.postDigest != null && item.mimeType != MARKDOWN_MIME) old.postDigest
                else source.inputStream().use { it.postDigest() }
            if (old?.published == true) {
                if (old.postDigest != null && (old.postDigest != digest || old.replacingDigest != null)) {
                    check(item.mimeType == MARKDOWN_MIME)
                    replaceMarkdown(id, journal, old, source, digest)
                } else {
                    check(remoteDigest(old) == digest) { "外部備份已變更，無法更新" }
                    if (old.postDigest == null) journal.write(id, old.copy(postDigest = digest))
                }
                return DownloadOutput(checkNotNull(old.uri), old.displayName, old.mimeType)
            }
            if (old == null || !old.copied) {
                check(source.length() > 0) { "貼文備份檔案無效" }
                val record = old ?: CompletedArtifact(
                    source.canonicalPath, source.length(), mode, tree,
                    item.folders, item.name, item.mimeType, "${id.replace("-", "")}-$number",
                )
                journal.write(id, record.copy(sourcePath = source.canonicalPath, size = source.length(), postDigest = digest))
            }
            val output = checkNotNull(journal.recover(id, ::target))
            if (old?.copied == true) {
                val published = checkNotNull(journal.read(id))
                check(remoteDigest(published) == digest) { "外部備份已變更，無法更新" }
                if (old.postDigest == null) journal.write(id, published.copy(postDigest = digest))
            }
            return output
        }
        for (index in 0 until files.lastIndex) publishFile(files[index], files[index].source)
        return archives.withPublicationMarkdown(archive.copy(note = archive.publicationNote)) { source ->
            publishFile(files.last(), source)
        }
    }

    private suspend fun replaceMarkdown(
        id: String, journal: CompletedArtifactPublication, old: CompletedArtifact, source: File, digest: String,
    ) {
        val uri = Uri.parse(checkNotNull(old.uri))
        val current = checkNotNull(remoteDigest(old)) { "找不到外部備份" }
        if (current != digest) {
            check(current == old.postDigest || old.replacingDigest == digest && isPartialCopy(uri, source)) {
                "外部備份已被修改，已保留原檔"
            }
            journal.write(id, old.copy(replacingDigest = digest))
            checkNotNull(resolver.openOutputStream(uri, "wt")).use { output ->
                source.inputStream().use { it.copyTo(output) }
            }
            check(remoteDigest(old) == digest) { "外部備份未完整寫入，請重試" }
        }
        journal.write(id, old.copy(size = source.length(), postDigest = digest, replacingDigest = null))
    }

    private suspend fun isPartialCopy(uri: Uri, source: File): Boolean {
        checkNotNull(resolver.openInputStream(uri)).use { input ->
            source.inputStream().buffered().use { original ->
                val bytes = ByteArray(DEFAULT_BUFFER_SIZE)
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val count = input.read(bytes)
                    if (count < 0) return original.read() != -1
                    for (i in 0 until count) if (original.read() != (bytes[i].toInt() and 255)) return false
                }
            }
        }
    }

    private suspend fun InputStream.postDigest() = Base64.getEncoder().encodeToString(sha256())

    private suspend fun remoteDigest(record: CompletedArtifact): String? {
        val uri = Uri.parse(checkNotNull(record.uri))
        val columns = if (record.mode == StorageMode.DOWNLOADS) arrayOf(
            OpenableColumns.DISPLAY_NAME, MediaStore.Downloads.RELATIVE_PATH, MediaStore.Downloads.OWNER_PACKAGE_NAME,
        ) else arrayOf(OpenableColumns.DISPLAY_NAME)
        checkNotNull(resolver.query(uri, columns, null, null, null)).use { row ->
            if (!row.moveToFirst()) return null
            check(row.getString(0) == record.displayName) { "外部備份檔名已變更" }
            if (record.mode == StorageMode.DOWNLOADS) {
                check(row.getString(1).trimEnd('/') == "Download/media-dler/" + record.folders.joinToString("/") &&
                    row.getString(2) == context.packageName) { "外部備份位置已變更" }
            }
        }
        return checkNotNull(resolver.openInputStream(uri)).use { it.postDigest() }
    }

    suspend fun locations(includeLocalCopies: Boolean = false): Map<String, PostBackupLocation> = withContext(Dispatchers.IO) {
        mutex.withLock {
            buildMap {
                for (directory in archiveRoot.listFiles().orEmpty()) {
                    val id = directory.name
                    if (!directory.isDirectory || !ARCHIVE_ID.matches(id)) continue
                    try {
                        val entries = records(id).values
                        val first = entries.firstOrNull() ?: continue
                        val file = entries.singleOrNull { File(it.sourcePath).name == "post.md" }
                        val complete = file != null && entries.all { it.published && it.replacingDigest == null }
                        val external = if (complete && (includeLocalCopies || !File(directory, "archive.json").exists())) {
                            val main = checkNotNull(file)
                            val uri = Uri.parse(checkNotNull(main.uri))
                            val header = readIndexedArchiveHeader(checkNotNull(resolver.openInputStream(uri)), 256_000)
                            if (!header.isPostBackup && !(header.truncated && remoteDigest(main) == main.postDigest)) {
                                put(id, PostBackupLocation("無法辨識外部備份", false, null))
                                continue
                            }
                            val files = publishedFiles(entries)
                            IndexedPostArchive(uri, uri, main.displayName.removeSuffix(".md"), header.text,
                                header.articleTitle, header.mediaWarning, header.author, header.note, header.sourceUrl,
                                directory.lastModified(), canDelete = true, managedId = id, articleUri = files.article,
                                textTruncated = header.textTruncated, publishedVideos = files.videos)
                        } else null
                        val destination = path(first.mode, first.treeUri)
                        put(id, PostBackupLocation(destination, complete, external, file?.uri?.let(Uri::parse)))
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        put(id, PostBackupLocation("無法讀取原寫入位置", false, null))
                    }
                }
            }
        }
    }

    suspend fun publishedFiles(id: String): PublishedPostFiles = withContext(Dispatchers.IO) {
        mutex.withLock { publishedFiles(records(id).values) }
    }

    private fun publishedFiles(entries: Collection<CompletedArtifact>): PublishedPostFiles {
        val files = entries.associate { record ->
            check(record.published && record.replacingDigest == null) { "外部備份未完整寫入" }
            File(record.sourcePath).name to Uri.parse(checkNotNull(record.uri))
        }
        return PublishedPostFiles(files.getValue("post.md"), files[POST_ARTICLE_MARKDOWN_NAME],
            files.filterKeys { it.endsWith(".mp4") })
    }

    suspend fun removeLocal(id: String): Boolean = withContext(Dispatchers.IO) {
        mutex.withLock {
            val archive = archives.load(id) ?: return@withLock false
            val entries = records(id)
            val count = archive.media.count(PostArchiveMedia::isVideo) + if (archive.article == null) 1 else 2
            if (entries.size != count || entries.values.any { !it.published || it.replacingDigest != null }) return@withLock false
            for ((number, record) in entries) {
                val digest = File(record.sourcePath).inputStream().use { it.postDigest() }
                if (remoteDigest(record) != digest) return@withLock false
                if (File(record.sourcePath).name == "post.md") {
                    val header = readIndexedArchiveHeader(File(record.sourcePath).inputStream(), 256_000)
                    if (!header.isPostBackup && !header.truncated) return@withLock false
                }
                if (record.postDigest == null) journal(number).write(id, record.copy(postDigest = digest))
            }
            if (archive.category != null || archive.labels != PostLabels()) {
                val markdown = publishedFiles(entries.values).markdown
                val edits = context.appContainer.postEdits
                val current = edits.external(markdown)
                val metadata = PostMetadata(archive.note, archive.category, archive.labels)
                if (current != null && current != metadata) return@withLock false
                edits.save(markdown, metadata)
            }
            archives.removeLocal(id)
        }
    }

    suspend fun delete(id: String, separateCopies: List<IndexedPostArchive> = emptyList()): Boolean = withContext(Dispatchers.IO) {
        mutex.withLock {
            if (!ARCHIVE_ID.matches(id)) return@withLock false
            val directory = File(archiveRoot, id).canonicalFile
            if (directory.parentFile != archiveRoot.canonicalFile) return@withLock false
            if (!directory.exists()) return@withLock true
            try {
                val entries = records(id).values.sortedBy { File(it.sourcePath).name == "post.md" }
                val publication = entries.singleOrNull { File(it.sourcePath).name == "post.md" }?.uri?.let(Uri::parse)
                if (publication?.hasSeparateCopy(id, separateCopies) == true) return@withLock archives.delete(id)
                for (record in entries.filter { it.published }) {
                    val current = remoteDigest(record) ?: continue
                    val digest = record.postDigest ?: File(record.sourcePath).inputStream().use { it.postDigest() }
                    if (current != digest) return@withLock false
                }
                for (artifact in entries) {
                    val removed = when (artifact.mode) {
                        StorageMode.DOWNLOADS -> Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
                            mediaStore.removeArchiveArtifact(artifact)
                        StorageMode.SAF -> saf.removeArchiveArtifact(artifact, File(artifact.sourcePath))
                    }
                    if (!removed) return@withLock false
                }
                archives.delete(id)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                false
            }
        }
    }

    fun publishedVideos(archive: PostArchive): Map<String, Uri> = buildMap {
        val videos = archive.media.filter(PostArchiveMedia::isVideo)
        if (videos.isEmpty()) return@buildMap
        val published = records(archive.id).values.filter { it.published }.associateBy { it.sourcePath }
        for (video in videos) {
            val file = archives.mediaFile(archive.id, video.relativePath) ?: continue
            val record = published[file.canonicalPath] ?: continue
            put(video.relativePath, Uri.parse(checkNotNull(record.uri)))
        }
    }

    private fun journal(number: Int) = CompletedArtifactPublication(archiveRoot, "public-$number.json")

    private fun target(mode: StorageMode): PublicationTarget = when (mode) {
        StorageMode.DOWNLOADS -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            mediaStore.publicationTarget(exactDisplayName = true)
        } else error("目前 Android 版本無法發布至 Downloads")
        StorageMode.SAF -> saf.publicationTarget
    }

    private data class Artifact(val source: File, val folders: List<String>, val name: String, val mimeType: String)

    private companion object {
        const val SOCIAL_POSTS = "Social Posts"
        const val MARKDOWN_MIME = "text/markdown"
        val ARCHIVE_ID = Regex("[A-Za-z0-9_-]{1,128}")
        val RECORD = Regex("""public-([1-9][0-9]*)\.json""")
    }
}

private val unsafeNameCharacters = Regex("""[\p{Cc}\p{Cf}\\/:*?"<>|]""")
private val nameWhitespace = Regex("""\s+""")

internal fun archiveDisplayName(id: String, author: String?, text: String, articleTitle: String?): String {
    val summary = text.lineSequence().firstOrNull(String::isNotBlank) ?: articleTitle
    val title = listOfNotNull(author, summary).joinToString(" ")
        .replace(unsafeNameCharacters, " ").replace(nameWhitespace, " ")
        .trim().take(64).trimEnd { it.isHighSurrogate() || it == ' ' || it == '.' }.trimStart('.')
        .ifBlank { "貼文備份" }
    return "$title [$id]"
}
