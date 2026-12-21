package com.changyow.mediadler.data.post

import android.content.Context
import android.database.sqlite.SQLiteException
import android.net.Uri
import android.text.format.DateUtils
import com.changyow.mediadler.appContainer
import com.changyow.mediadler.data.storage.requireSafChildren
import com.changyow.mediadler.transcribe.TranscriptJob
import com.changyow.mediadler.transcribe.TranscriptStatus
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.withContext

internal data class PostMediaHit(
    val section: Int,
    val article: Boolean,
    val label: String,
    val snippet: String,
    val startMs: Long?,
)

internal class PostMediaIndex(
    private val context: Context,
    scope: CoroutineScope,
    jobs: Flow<List<TranscriptJob>> = context.appContainer.transcriptionManager.jobs,
    private val database: File = File(context.noBackupFilesDir, "post-images.db"),
) {
    private val store = context.appContainer.postArchives
    private val publisher = context.appContainer.postArchivePublisher
    private val resolver = context.contentResolver
    private val posts = MutableStateFlow<Map<String, IndexedMedia>>(emptyMap())
    private val transcripts = jobs.map { list -> list.filter { it.status == TranscriptStatus.COMPLETED } }
        .distinctUntilChanged().map(::PostVideoTranscripts).flowOn(Dispatchers.IO)
        .stateIn(scope, SharingStarted.Lazily, PostVideoTranscripts(emptyList()))

    fun hits(terms: List<String>): Flow<Map<String, PostMediaHit>> {
        if (terms.isEmpty()) return flowOf(emptyMap())
        return combine(posts, transcripts) { rows, completed ->
            val results = mutableMapOf<String, PostMediaHit>()
            for ((key, row) in rows) {
                currentCoroutineContext().ensureActive()
                row.match(terms, completed)?.let { results[key] = it }
            }
            results.toMap()
        }.flowOn(Dispatchers.Default)
    }

    suspend fun refresh(archives: List<PostArchive>, library: PostArchiveLibraryIndex?) = withContext(Dispatchers.IO) {
        val active = mutableMapOf<String, IndexedMedia>()
        val ids = archives.mapTo(mutableSetOf(), PostArchive::id)
        PostImageText(database).use { ocr ->
            suspend fun collect(key: String, title: String?, read: suspend (File) -> List<PostMarkdownDocument>) {
                ensureActive()
                val staging = Files.createTempDirectory(context.cacheDir.toPath(), "index-images-").toFile()
                try {
                    val documents = readable { read(staging) } ?: return
                    val entries = mutableListOf<IndexedAttachment>()
                    val main = documents.first()
                    for ((index, document) in documents.withIndex()) {
                        for ((section, item) in document.sections.withIndex()) {
                            ensureActive()
                            if (item !is PostMarkdownAttachment || item.uri == null) continue
                            val text = if (item.isVideo) null else {
                                readable { ocr.read(File(checkNotNull(item.uri.path))) }?.takeIf(String::isNotBlank) ?: continue
                            }
                            val fileKey = if (item.isVideo) item.uri.videoFileKey() else null
                            entries += IndexedAttachment(section, index > 0, item, document.sourceUrl, document.uniqueVideo, text, fileKey)
                        }
                    }
                    if (entries.isNotEmpty()) {
                        active[key] = IndexedMedia(
                            listOfNotNull(main.text, main.articleTitle, main.author, main.note, main.sourceUrl, title,
                                main.sourceUrl?.let { SocialPostPlatform.fromUrl(it)?.label }),
                            entries,
                        )
                        if (active.size == 1 || active.size % 20 == 0) posts.value = active.toMap()
                    }
                } finally {
                    staging.deleteRecursively()
                }
            }
            for (archive in archives) {
                if (archive.media.isEmpty() && archive.article == null) continue
                collect("archive-${archive.id}", null) { staging ->
                    val main = archive.toDocument(store, publisher)
                    val article = archive.article?.let { readable { archive.readArticle(store, publisher, staging) } }
                    listOfNotNull(main, article)
                }
            }
            for (document in library?.archives.orEmpty()) {
                if (document.managedId in ids) continue
                collect("document-${document.markdownUri}", document.title) { staging ->
                    val siblings by lazy { resolver.requireSafChildren(document.parentUri) }
                    val videos by lazy {
                        readable {
                            siblings.singleOrNull { it.isDirectory && it.name == "media" }
                                ?.let { resolver.requireSafChildren(it.uri) }
                        }.orEmpty()
                    }
                    suspend fun parse(uri: Uri, name: String, images: File) =
                        readPostMarkdown(checkNotNull(resolver.openInputStream(uri)), name, images) { filename ->
                            videos.singleOrNull { !it.isDirectory && it.name == filename }?.uri
                        }
                    val main = parse(document.markdownUri, "${document.title}.md", staging)
                    val article = main.articleTitle?.let {
                        readable {
                            val uri = siblings.single { !it.isDirectory && it.name == POST_ARTICLE_MARKDOWN_NAME }.uri
                            val directory = File(staging, "article").apply { check(mkdir()) }
                            parse(uri, POST_ARTICLE_MARKDOWN_NAME, directory)
                        }
                    }
                    listOfNotNull(main, article)
                }
            }
            ensureActive()
            posts.value = active
            if (library?.incomplete != true) ocr.prune()
        }
    }

    private inline fun <T> readable(block: () -> T): T? = try {
        block()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (storage: SQLiteException) {
        throw storage
    } catch (_: Exception) {
        null
    }
}

private data class IndexedAttachment(
    val section: Int,
    val article: Boolean,
    val item: PostMarkdownAttachment,
    val sourceUrl: String?,
    val uniqueVideo: Boolean,
    val imageText: String?,
    val fileKey: VideoFileKey?,
)

private data class IndexedMedia(val fields: List<String>, val attachments: List<IndexedAttachment>) {
    fun match(terms: List<String>, completed: PostVideoTranscripts): PostMediaHit? {
        val remaining = terms.filterNot { term -> fields.any { it.contains(term, ignoreCase = true) } }.toMutableList()
        if (remaining.isEmpty()) remaining += terms
        var hit: PostMediaHit? = null
        for (attachment in attachments) {
            val item = attachment.item
            val job = if (item.isVideo) completed.find(
                checkNotNull(item.uri), attachment.sourceUrl, attachment.uniqueVideo, item.fingerprint, item.publishedUri, attachment.fileKey,
            ) else null
            val text = attachment.imageText ?: job?.text ?: continue
            val term = remaining.firstOrNull { text.contains(it, ignoreCase = true) } ?: continue
            remaining.removeAll { text.contains(it, ignoreCase = true) }
            if (hit == null) {
                val segment = job?.segments?.firstOrNull { it.text.contains(term, ignoreCase = true) }
                val start = segment?.startMs
                val label = buildString {
                    if (attachment.article) append("文章 · ")
                    append(item.label)
                    if (item.isVideo) append(" 逐字稿")
                    if (start != null) append(" · ").append(DateUtils.formatElapsedTime(start / 1000))
                }
                val excerpt = segment?.text ?: text
                val from = (excerpt.indexOf(term, ignoreCase = true) - 30).coerceAtLeast(0)
                val to = minOf(from + term.length + 90, excerpt.length)
                val snippet = (if (from > 0) "…" else "") + excerpt.substring(from, to).trim().replace('\n', ' ') +
                    (if (to < excerpt.length) "…" else "")
                hit = PostMediaHit(attachment.section, attachment.article, label, snippet, start)
            }
            if (remaining.isEmpty()) return hit
        }
        return null
    }
}
