package com.changyow.mediadler.data.post

import android.net.Uri
import android.os.Build
import android.provider.DocumentsContract
import com.changyow.mediadler.core.model.StorageMode
import com.changyow.mediadler.core.repo.DownloadOutput
import com.changyow.mediadler.core.repo.SettingsRepository
import com.changyow.mediadler.data.storage.CompletedArtifact
import com.changyow.mediadler.data.storage.CompletedArtifactPublication
import com.changyow.mediadler.data.storage.MediaStoreStorage
import com.changyow.mediadler.data.storage.PublicationTarget
import com.changyow.mediadler.data.storage.SafStorage
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Publishes the completed archive into the chosen public destination using stable file names. */
internal class PostArchivePublisher(
    private val settings: SettingsRepository,
    private val mediaStore: MediaStoreStorage,
    private val saf: SafStorage,
    private val archiveRoot: File,
    private val archives: PostArchiveStore,
) {
    private val mutex = Mutex()

    /** Publish attachments first. The public Markdown only appears after its relative paths work. */
    suspend fun publish(archive: PostArchive): DownloadOutput = withContext(Dispatchers.IO) {
        mutex.withLock {
            val id = UUID.fromString(archive.id).toString()
            require(id == archive.id) { "貼文備份識別碼無效" }
            val markdown = requireNotNull(archives.markdownFile(id)) { "找不到貼文備份的 Markdown" }
            val videos = archive.media.filter(PostArchiveMedia::isVideo)
            val title = archiveDisplayName(archive)
            val grouped = videos.isNotEmpty() || archive.article != null
            val folders = if (grouped) listOf(SOCIAL_POSTS, title) else listOf(SOCIAL_POSTS)
            val article = archive.article?.let {
                val source = requireNotNull(archives.articleMarkdownFile(id)) { "找不到 X 文章的 Markdown" }
                Artifact(source, folders, POST_ARTICLE_MARKDOWN_NAME, MARKDOWN_MIME)
            }
            val files = videos.map { video ->
                val source = requireNotNull(archives.mediaFile(id, video.relativePath)) { "找不到貼文備份的影片" }
                Artifact(source, folders + "media", source.name, video.mimeType)
            } + listOfNotNull(article, Artifact(markdown, folders, if (grouped) "post.md" else "$title.md", MARKDOWN_MIME))

            // The first file's durable record also pins the destination for the full archive.
            // A settings change cannot split a recovering archive across public directories.
            val first = journal(0).read(id)
            val (mode, tree) = if (first == null) {
                val selected = settings.settings.first()
                when (selected.storageMode) {
                    StorageMode.DOWNLOADS -> check(Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        "Android 9 請到設定選擇儲存資料夾後重試"
                    }
                    StorageMode.SAF -> saf.requireWritableTree(selected.safTreeUri)
                }
                selected.storageMode to selected.safTreeUri
            } else first.mode to first.treeUri

            suspend fun publishFile(index: Int, item: Artifact): DownloadOutput {
                val record = journal(index)
                val previous = record.read(id)
                if (previous == null) {
                    require(item.source.isFile && item.source.length() > 0) { "貼文備份檔案無效" }
                    val token = "${id.replace("-", "")}-${index + 1}"
                    record.write(id, CompletedArtifact(
                        item.source.canonicalPath, item.source.length(), mode, tree,
                        item.folders, item.name, item.mimeType, token,
                    ))
                } else if (!previous.copied && index == files.lastIndex && previous.sourcePath != item.source.canonicalPath) {
                    record.write(id, previous.copy(sourcePath = item.source.canonicalPath, size = item.source.length()))
                }
                return requireNotNull(record.recover(id, ::target))
            }
            for (index in 0 until files.lastIndex) publishFile(index, files[index])
            archives.withPublicationMarkdown(archive) { source ->
                publishFile(files.lastIndex, files.last().copy(source = source))
            }
        }
    }

    suspend fun delete(id: String, separateCopies: List<IndexedPostArchive>): Boolean = withContext(Dispatchers.IO) {
        mutex.withLock {
            if (!ARCHIVE_ID.matches(id)) return@withLock false
            val directory = File(archiveRoot, id).canonicalFile
            if (directory.parentFile != archiveRoot.canonicalFile) return@withLock false
            val archive = archives.load(id) ?: return@withLock !directory.exists()

            try {
                val fileCount = archive.media.count(PostArchiveMedia::isVideo) + if (archive.article == null) 1 else 2
                val artifacts = List(fileCount) { journal(it).read(id) }
                val publication = artifacts.last()?.uri?.let(Uri::parse)
                val separate = if (publication != null && DocumentsContract.isTreeUri(publication)) {
                    separateCopies.any {
                        it.markdownUri.authority == publication.authority &&
                            DocumentsContract.getDocumentId(it.markdownUri) == DocumentsContract.getDocumentId(publication)
                    }
                } else separateCopies.any { it.managedId == id }
                if (separate) return@withLock archives.delete(id)
                for (artifact in artifacts.filterNotNull()) {
                    val removed = when (artifact.mode) {
                        StorageMode.DOWNLOADS -> Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
                            mediaStore.removeArchiveArtifact(artifact)
                        StorageMode.SAF -> {
                            val source = File(artifact.sourcePath).canonicalFile
                            check(source.toPath().startsWith(directory.toPath()))
                            saf.removeArchiveArtifact(artifact, source)
                        }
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
        archive.media.filter(PostArchiveMedia::isVideo).forEachIndexed { index, video ->
            val record = journal(index).read(archive.id) ?: return@forEachIndexed
            val expected = archives.mediaFile(archive.id, video.relativePath)
            if (record.published && record.uri != null && record.sourcePath == expected?.canonicalPath) {
                put(video.relativePath, Uri.parse(record.uri))
            }
        }
    }

    private fun journal(index: Int) = CompletedArtifactPublication(archiveRoot, "public-${index + 1}.json")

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
        val unsafeNameCharacters = Regex("""[\p{Cc}\p{Cf}\\/:*?"<>|]""")
        val nameWhitespace = Regex("""\s+""")

        fun archiveDisplayName(archive: PostArchive): String {
            val summary = archive.text.lineSequence().firstOrNull(String::isNotBlank) ?: archive.article?.title
            val title = listOfNotNull(archive.author, summary).joinToString(" ")
                .replace(unsafeNameCharacters, " ").replace(nameWhitespace, " ")
                .trim().take(64).trimEnd { it.isHighSurrogate() || it == ' ' || it == '.' }.trimStart('.')
                .ifBlank { "貼文備份" }
            return "$title [${archive.id}]"
        }
    }
}
