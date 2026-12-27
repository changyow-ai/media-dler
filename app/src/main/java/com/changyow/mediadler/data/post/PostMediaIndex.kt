package com.changyow.mediadler.data.post

import android.content.Context
import android.database.sqlite.SQLiteDatabase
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
            val textHits = PostFullText.find(database, terms, rows.keys)
            val results = mutableMapOf<String, PostMediaHit>()
            for ((key, row) in rows) {
                currentCoroutineContext().ensureActive()
                val text = textHits[key].orEmpty()
                val remaining = terms.filterNot(text::containsKey)
                if (remaining.isEmpty()) results[key] = text.values.first()
                else row.match(remaining, completed)?.let { results[key] = it }
            }
            results.toMap()
        }.flowOn(Dispatchers.IO)
    }

    suspend fun refresh(archives: List<PostArchive>, library: PostArchiveLibraryIndex?) = withContext(Dispatchers.IO) {
        SQLiteDatabase.openOrCreateDatabase(database, null).use { db ->
            PostImageText(db).use { ocr -> refresh(archives, library, PostFullText(db), ocr) }
        }
    }

    private suspend fun refresh(
        archives: List<PostArchive>,
        library: PostArchiveLibraryIndex?,
        text: PostFullText,
        ocr: PostImageText,
    ) {
        val active = mutableMapOf<String, IndexedMedia>()
        val ids = archives.mapTo(mutableSetOf(), PostArchive::id)
        val context = currentCoroutineContext()
        suspend fun collect(key: String, name: String, main: PostMarkdownDocument, article: PostMarkdownDocument?) {
            val entries = mutableListOf<IndexedAttachment>()
            for ((index, document) in listOfNotNull(main, article).withIndex()) {
                for ((section, item) in document.sections.withIndex()) {
                    context.ensureActive()
                    if (item !is PostMarkdownAttachment || item.uri == null) continue
                    val imageText = if (item.isVideo) null else {
                        readable { ocr.read(File(checkNotNull(item.uri.path))) }?.takeIf(String::isNotBlank) ?: continue
                    }
                    val fileKey = if (item.isVideo) item.uri.videoFileKey() else null
                    entries += IndexedAttachment(section, index > 0, item, document.sourceUrl, document.uniqueVideo, imageText, fileKey)
                }
            }
            active[key] = IndexedMedia(text.update(key, name, main, article), entries)
        }
        val staging = Files.createTempDirectory(this.context.cacheDir.toPath(), "index-images-").toFile()
        try {
            for (archive in archives) {
                context.ensureActive()
                val main = archive.toDocument(store, publisher)
                val article = archive.article?.let { readable { archive.readArticle(store, publisher, staging) } }
                collect("archive-${archive.id}", "post.md", main, article)
            }
            for (document in library?.archives.orEmpty()) {
                context.ensureActive()
                if (document.managedId in ids || document.title == "article") continue
                val videos by lazy {
                    readable {
                        resolver.requireSafChildren(document.parentUri).singleOrNull { it.isDirectory && it.name == "media" }
                            ?.let { resolver.requireSafChildren(it.uri) }
                    }.orEmpty()
                }
                suspend fun parse(uri: Uri, name: String, directory: File) =
                    readPostMarkdown(checkNotNull(resolver.openInputStream(uri)), name, directory) { filename ->
                        videos.singleOrNull { !it.isDirectory && it.name == filename }?.uri
                    }
                val name = "${document.title}.md"
                val main = readable { parse(document.markdownUri, name, staging) } ?: continue
                val platform = main.sourceUrl?.let(SocialPostPlatform::fromUrl) ?: continue
                val article = if (platform == SocialPostPlatform.X && main.articleTitle != null && document.articleUri != null) {
                    readable {
                        val directory = File(staging, "article").apply { mkdirs() }
                        parse(document.articleUri, POST_ARTICLE_MARKDOWN_NAME, directory)
                    }?.takeIf { it.title == main.articleTitle && it.sourceUrl?.let(SocialPostPlatform::fromUrl) == platform }
                } else null
                collect("document-${document.markdownUri}", name, main, article)
            }
            context.ensureActive()
            posts.value = active
            if (library?.incomplete != true) {
                text.prune()
                ocr.prune()
            }
        } finally {
            staging.deleteRecursively()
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

private data class IndexedMedia(val version: String, val attachments: List<IndexedAttachment>) {
    fun match(terms: List<String>, completed: PostVideoTranscripts): PostMediaHit? {
        val remaining = terms.toMutableList()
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
