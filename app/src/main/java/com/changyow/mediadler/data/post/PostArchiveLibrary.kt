package com.changyow.mediadler.data.post

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import com.changyow.mediadler.appContainer
import com.changyow.mediadler.data.storage.SafChildDocument
import com.changyow.mediadler.data.storage.requireSafChildren
import java.io.InputStream
import java.util.ArrayDeque
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

private const val MAX_HEADER_CHARS = 256_000

internal data class IndexedPostArchive(
    val markdownUri: Uri,
    val parentUri: Uri,
    val title: String,
    val text: String,
    val articleTitle: String?,
    val mediaWarning: String?,
    val author: String?,
    val note: String?,
    val sourceUrl: String?,
    val modifiedAt: Long,
    val canDelete: Boolean,
    val managedId: String?,
    val articleUri: Uri? = null,
    val textTruncated: Boolean = false,
    val category: String? = null,
    val originalNote: String? = note,
    val publishedVideos: Map<String, Uri>? = null,
    val labels: PostLabels = PostLabels(),
)

internal data class PostArchiveLibraryIndex(
    val treeUri: Uri,
    val archives: List<IndexedPostArchive> = emptyList(),
    val unavailable: Boolean = false,
    val incomplete: Boolean = false,
    val unreadable: List<String?> = emptyList(),
)

internal class PostArchiveLibrary(
    context: Context,
    private val maxDocuments: Int = 5_000,
    private val edits: PostEdits = context.appContainer.postEdits,
) {
    private val resolver = context.applicationContext.contentResolver
    private val preferences = context.applicationContext.getSharedPreferences("post_archive_library", Context.MODE_PRIVATE)

    fun selectedFolder(): Uri? = preferences.getString(FOLDER, null)?.let(Uri::parse)

    suspend fun selectFolder(uri: Uri) = withContext(Dispatchers.IO) {
        require(DocumentsContract.isTreeUri(uri))
        val read = Intent.FLAG_GRANT_READ_URI_PERMISSION
        try {
            resolver.takePersistableUriPermission(uri, read or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        } catch (_: SecurityException) {
            resolver.takePersistableUriPermission(uri, read)
        }
        check(preferences.edit().putString(FOLDER, uri.toString()).commit())
    }

    fun canRead(treeUri: Uri): Boolean = persistedAccess(treeUri)?.isReadPermission == true

    suspend fun scan(treeUri: Uri, previous: PostArchiveLibraryIndex? = null): PostArchiveLibraryIndex = withContext(Dispatchers.IO) {
        val permission = persistedAccess(treeUri)
        if (!DocumentsContract.isTreeUri(treeUri) || permission?.isReadPermission != true) {
            return@withContext PostArchiveLibraryIndex(treeUri, unavailable = true)
        }
        val root = DocumentsContract.getTreeDocumentId(treeUri)
        val rootUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, root)
        val pending = ArrayDeque<Pair<String, String?>>().apply { add(root to documentName(rootUri)) }
        val visited = mutableSetOf(root)
        val archives = mutableListOf<IndexedPostArchive>()
        val unreadable = mutableListOf<String?>()
        val known = previous?.takeIf { it.treeUri == treeUri }?.archives.orEmpty().associateBy { it.markdownUri }
        val articles = mutableMapOf<Uri, MutableList<Uri>>()
        var remainingEntries = maxDocuments
        var remainingCharacters = MAX_INDEX_CHARS
        var incomplete = false
        suspend fun readHeader(uri: Uri, candidate: String?): IndexedArchiveHeader? {
            val header = try {
                val limit = minOf(remainingCharacters, MAX_HEADER_CHARS)
                readIndexedArchiveHeader(checkNotNull(resolver.openInputStream(uri)), limit)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                incomplete = true
                if (candidate != null || uri in known) unreadable += candidate ?: known.getValue(uri).managedId
                return null
            }
            if (!header.isPostBackup) {
                if (candidate != null || uri in known) unreadable += candidate ?: known.getValue(uri).managedId
                return null
            }
            remainingCharacters -= header.text.length + header.note.orEmpty().length
            return header
        }

        while (pending.isNotEmpty() && remainingEntries > 0) {
            ensureActive()
            val (directory, directoryName) = pending.removeFirst()
            val parentUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, directory)
            val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, directory)
            try {
                checkNotNull(resolver.query(childrenUri, COLUMNS, null, null, null)).use { cursor ->
                    val idColumn = cursor.getColumnIndexOrThrow(Document.COLUMN_DOCUMENT_ID)
                    val nameColumn = cursor.getColumnIndexOrThrow(Document.COLUMN_DISPLAY_NAME)
                    val mimeColumn = cursor.getColumnIndexOrThrow(Document.COLUMN_MIME_TYPE)
                    val modifiedColumn = cursor.getColumnIndex(Document.COLUMN_LAST_MODIFIED)
                    val flagsColumn = cursor.getColumnIndex(Document.COLUMN_FLAGS)
                    while (remainingEntries > 0 && cursor.moveToNext()) {
                        ensureActive()
                        remainingEntries--
                        val id = cursor.getString(idColumn) ?: continue
                        if (!visited.add(id)) continue
                        val name = cursor.getString(nameColumn).orEmpty()
                        val mime = cursor.getString(mimeColumn)
                        if (mime == Document.MIME_TYPE_DIR) {
                            if (!name.equals("media", ignoreCase = true)) pending.add(id to name)
                        } else if (name.endsWith(".md", ignoreCase = true)) {
                            val uri = DocumentsContract.buildDocumentUriUsingTree(treeUri, id)
                            if (name == POST_ARTICLE_MARKDOWN_NAME) {
                                articles.getOrPut(parentUri) { mutableListOf() } += uri
                                continue
                            }
                            val header = readHeader(uri, managedArchiveId(name, directoryName)) ?: continue
                            archives += IndexedPostArchive(
                                markdownUri = uri,
                                parentUri = parentUri,
                                title = name.dropLast(3),
                                text = header.text,
                                articleTitle = header.articleTitle,
                                mediaWarning = header.mediaWarning,
                                author = header.author,
                                note = header.note,
                                sourceUrl = header.sourceUrl,
                                modifiedAt = if (modifiedColumn >= 0) cursor.getLong(modifiedColumn) else 0L,
                                canDelete = permission.isWritePermission && flagsColumn >= 0 &&
                                    cursor.getInt(flagsColumn) and Document.FLAG_SUPPORTS_DELETE != 0 &&
                                    header.ownedArchiveId(name, directoryName) != null,
                                managedId = managedArchiveId(name, directoryName),
                                textTruncated = header.textTruncated,
                            )
                        }
                    }
                    if (remainingEntries == 0 && cursor.moveToNext()) incomplete = true
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                if (directory == root) return@withContext PostArchiveLibraryIndex(treeUri, unavailable = true)
                incomplete = true
            }
        }
        if (!canRead(treeUri)) return@withContext PostArchiveLibraryIndex(treeUri, unavailable = true)
        incomplete = incomplete || pending.isNotEmpty()
        val prior = previous?.takeIf { incomplete && it.treeUri == treeUri }
            ?.archives?.associateBy { it.markdownUri }.orEmpty()
        for (archive in prior.values) {
            ensureActive()
            if (DocumentsContract.getDocumentId(archive.markdownUri) in visited) continue
            val header = readHeader(archive.markdownUri, archive.managedId) ?: continue
            if (header.sourceUrl != archive.sourceUrl) continue
            archives += archive.copy(
                text = header.text, textTruncated = header.textTruncated, author = header.author,
                articleTitle = header.articleTitle, note = header.note, originalNote = header.note,
                mediaWarning = header.mediaWarning, canDelete = false,
            )
        }
        val indexed = archives.map { scanned ->
            val edit = edits.external(scanned.markdownUri)
            val archive = if (edit == null) scanned else scanned.copy(note = edit.note, category = edit.category, labels = edit.labels)
            val title = archive.articleTitle
            if (title == null) return@map archive.copy(articleUri = null)
            val siblings = articles[archive.parentUri]
            val uri = if (siblings != null) siblings.singleOrNull() else {
                val old = prior[archive.markdownUri]
                old?.articleUri?.takeIf {
                    old.parentUri == archive.parentUri && old.sourceUrl == archive.sourceUrl && old.articleTitle == title &&
                        DocumentsContract.getDocumentId(it) !in visited && documentName(it) == POST_ARTICLE_MARKDOWN_NAME
                }
            }
            archive.copy(articleUri = uri)
        }
        PostArchiveLibraryIndex(treeUri, indexed, incomplete = incomplete, unreadable = unreadable)
    }

    suspend fun delete(treeUri: Uri, archive: IndexedPostArchive): Boolean = withContext(Dispatchers.IO) {
        try {
            val permission = persistedAccess(treeUri)
            if (selectedFolder() != treeUri || !archive.canDelete || archive.managedId == null ||
                permission?.isReadPermission != true || !permission.isWritePermission
            ) return@withContext false
            val treeId = DocumentsContract.getTreeDocumentId(treeUri)
            if (listOf(archive.parentUri, archive.markdownUri).any {
                    it.authority != treeUri.authority || DocumentsContract.getTreeDocumentId(it) != treeId
                }
            ) return@withContext false

            val siblings = resolver.requireSafChildren(archive.parentUri)
            val markdown = siblings.firstOrNull { it.uri == archive.markdownUri } ?: return@withContext true
            if (markdown.isDirectory || !markdown.canDelete || markdown.name != "${archive.title}.md") {
                return@withContext false
            }
            val header = readIndexedArchiveHeader(checkNotNull(resolver.openInputStream(markdown.uri)), MAX_HEADER_CHARS)
            if (header.ownedArchiveId(markdown.name, documentName(archive.parentUri)) != archive.managedId ||
                header.sourceUrl != archive.sourceUrl || header.author != archive.author || header.text != archive.text ||
                header.note != archive.originalNote || header.articleTitle != archive.articleTitle || header.mediaWarning != archive.mediaWarning
            ) return@withContext false
            if (markdown.name != "post.md") return@withContext DocumentsContract.deleteDocument(resolver, markdown.uri)
            val article = header.articleTitle?.let { title ->
                siblings.singleOrNull { it.name == POST_ARTICLE_MARKDOWN_NAME && !it.isDirectory }?.takeIf { file ->
                    val linked = readIndexedArchiveHeader(checkNotNull(resolver.openInputStream(file.uri)), MAX_HEADER_CHARS)
                    linked.articleHeading == title && siblings.none { sibling ->
                        sibling != markdown && sibling != file && !sibling.isDirectory &&
                            sibling.name.endsWith(".md", ignoreCase = true) &&
                            referencedFiles(checkNotNull(resolver.openInputStream(sibling.uri)), setOf(file.name)).isNotEmpty()
                    }
                }
            }
            if (article?.canDelete == false) return@withContext false
            val documents = listOfNotNull(markdown, article)
            val videos = documents.flatMapTo(mutableSetOf()) {
                readOwnedPostVideoNames(checkNotNull(resolver.openInputStream(it.uri)))
            }
            val attachments = deletableVideos(siblings, documents, videos)
            (attachments + listOfNotNull(article, markdown)).all { DocumentsContract.deleteDocument(resolver, it.uri) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            false
        }
    }

    private suspend fun deletableVideos(
        siblings: List<SafChildDocument>,
        documents: List<SafChildDocument>,
        linkedVideos: Set<String>,
    ): List<SafChildDocument> {
        if (linkedVideos.isEmpty()) return emptyList()
        val folders = siblings.filter { it.name == "media" && it.isDirectory }
        if (folders.isEmpty()) return emptyList()
        val media = resolver.requireSafChildren(folders.single().uri)
        val remaining = linkedVideos.toMutableSet()
        for (sibling in siblings) {
            if (remaining.isEmpty()) return emptyList()
            if (sibling !in documents && !sibling.isDirectory && sibling.name.endsWith(".md", ignoreCase = true)) {
                remaining -= sharedPostVideoNames(checkNotNull(resolver.openInputStream(sibling.uri)), remaining)
            }
        }
        return remaining.mapNotNull { name ->
            val matching = media.filter { it.name == name && !it.isDirectory }
            if (matching.isEmpty()) null else matching.single().also { check(it.canDelete) }
        }
    }

    private fun documentName(uri: Uri): String? = runCatching {
        resolver.query(uri, arrayOf(Document.COLUMN_DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0) else null
        }
    }.getOrNull()

    private fun persistedAccess(uri: Uri) = runCatching {
        resolver.persistedUriPermissions.firstOrNull { it.uri == uri }
    }.getOrNull()

    private companion object {
        const val FOLDER = "folder_uri"
        const val MAX_INDEX_CHARS = 8_000_000
        val COLUMNS = arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME,
            Document.COLUMN_MIME_TYPE, Document.COLUMN_LAST_MODIFIED, Document.COLUMN_FLAGS)
    }
}

private val managedArchiveSuffix = Regex(
    """ \[([0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12})]$""",
)

internal fun managedArchiveId(name: String, directoryName: String?): String? {
    if (!name.endsWith(".md")) return null
    val archiveName = if (name == "post.md") directoryName else name.dropLast(3)
    return archiveName?.let(managedArchiveSuffix::find)?.groupValues?.get(1)
}

internal suspend fun readOwnedPostVideoNames(input: InputStream): Set<String> {
    val context = currentCoroutineContext()
    val names = mutableSetOf<String>()
    val line = StringBuilder()
    val buffer = CharArray(4_096)
    var skipLine = false
    var isPostArchive = false

    fun finishLine() {
        if (!skipLine) {
            val value = line.toString().removeSuffix("\r")
            if (postMarkdownSourceLink(value)?.let(SocialPostPlatform::fromUrl) != null) isPostArchive = true
            if (isPostArchive) POST_VIDEO_LINK.matchEntire(value)?.let { names += it.groupValues[2] }
        }
        line.clear()
        skipLine = false
    }

    input.reader(Charsets.UTF_8).use { reader ->
        while (true) {
            context.ensureActive()
            val count = reader.read(buffer)
            if (count < 0) break
            for (index in 0 until count) {
                val character = buffer[index]
                if (character == '\n') finishLine()
                else if (line.length >= 8_192) skipLine = true
                else if (!skipLine) line.append(character)
            }
        }
    }
    finishLine()
    return names
}

internal suspend fun sharedPostVideoNames(input: InputStream, candidates: Set<String>): Set<String> =
    referencedFiles(input, candidates, prefix = "media/")

private suspend fun referencedFiles(input: InputStream, candidates: Set<String>, prefix: String = ""): Set<String> {
    val context = currentCoroutineContext()
    val remaining = candidates.associateWith { "$prefix$it" }.toMutableMap()
    val overlap = remaining.values.maxOfOrNull(String::length)?.minus(1) ?: 0
    val buffer = CharArray(4_096)
    var tail = ""
    input.reader(Charsets.UTF_8).use { reader ->
        while (remaining.isNotEmpty()) {
            context.ensureActive()
            val count = reader.read(buffer)
            if (count < 0) break
            val window = tail + buffer.concatToString(0, count)
            remaining.values.removeAll { it in window }
            tail = window.takeLast(overlap)
        }
    }
    return candidates - remaining.keys
}

internal data class IndexedArchiveHeader(
    val text: String,
    val author: String?,
    val note: String?,
    val sourceUrl: String?,
    val textTruncated: Boolean,
    val truncated: Boolean,
    val articleTitle: String?,
    val mediaWarning: String?,
    val isPostBackup: Boolean,
    val articleHeading: String?,
) {
    fun ownedArchiveId(name: String, directoryName: String?): String? {
        if (!isPostBackup || truncated) return null
        val id = managedArchiveId(name, directoryName) ?: return null
        val title = if (name == "post.md") directoryName else name.removeSuffix(".md")
        return id.takeIf { title == archiveDisplayName(id, author, text, articleTitle) }
    }
}

internal suspend fun readIndexedArchiveHeader(input: InputStream, limit: Int): IndexedArchiveHeader {
    require(limit >= 0)
    val context = currentCoroutineContext()
    val body = mutableListOf<String>()
    val attribution = ArrayDeque<String>()
    var bodyChars = 0
    var textTruncated = false
    var previousBlank = false
    var separated = false
    val note = StringBuilder()
    val line = StringBuilder()
    var inNote = false
    var scanned = 0
    var hasMedia = false
    var articleTitle: String? = null
    var mediaWarning: String? = null
    var thread: ThreadMarkdown? = null
    var firstLine = true
    var skipImage = false

    fun readLine(value: String) {
        when {
            value.startsWith(ARCHIVE_VERSION_PREFIX) -> if (firstLine) thread = ThreadMarkdown()
            value.startsWith("[media-dler-video-count]: ") -> Unit
            value == "> **我的備註**" -> inNote = true
            inNote && value.startsWith('>') -> {
                if (note.length < limit) note.appendLine(value.removePrefix(">").removePrefix(" ").trimEnd())
            }
            inNote && value.isBlank() -> inNote = false
            MEDIA_WARNING.matches(value) -> mediaWarning = value.removePrefix("> ")
            POST_ARTICLE_MARKDOWN_LINK.matches(value) -> {
                if (articleTitle == null) {
                    articleTitle = POST_ARTICLE_MARKDOWN_LINK.find(value)?.groupValues?.get(1)?.unescapePostMarkdown()
                }
                inNote = false
            }
            thread != null -> thread?.readLine(value, 0)
            else -> {
                inNote = false
                val blank = value.isBlank()
                if (!blank) separated = previousBlank
                previousBlank = blank
                if (bodyChars < limit) {
                    body += value
                    bodyChars += value.length + 1
                } else if (!blank) {
                    if (attribution.size == 3) {
                        attribution.removeFirst()
                        textTruncated = true
                    }
                    attribution += value
                }
            }
        }
        firstLine = false
    }

    input.reader(Charsets.UTF_8).use { reader ->
        val buffer = CharArray(4_096)
        read@ while (true) {
            context.ensureActive()
            val count = reader.read(buffer)
            if (count < 0) break
            for (index in 0 until count) {
                val character = buffer[index]
                if (skipImage) {
                    if (character == '\n') skipImage = false
                    continue
                }
                scanned++
                if (thread != null && scanned > MAX_HEADER_CHARS) {
                    textTruncated = true
                    break@read
                }
                if (character == '\n') {
                    val value = line.toString().removeSuffix("\r")
                    if (POST_VIDEO_LINK.matches(value)) {
                        line.clear()
                        hasMedia = true
                        if (thread == null) break@read
                        continue
                    }
                    readLine(value)
                    line.clear()
                } else if (line.length >= MAX_HEADER_CHARS) {
                    textTruncated = true
                } else {
                    line.append(character)
                    if (character == ',' && POST_INLINE_IMAGE.matches(line)) {
                        line.clear()
                        hasMedia = true
                        if (thread == null) break@read
                        skipImage = true
                    }
                }
            }
        }
    }
    if (line.isNotEmpty()) readLine(line.toString().removeSuffix("\r"))
    val entries = thread?.finish(0).orEmpty()
    body.addAll(attribution)
    val last = body.indexOfLast(String::isNotBlank)
    val attributionAtEnd = last >= 0 && postMarkdownSourceLink(body[last]) != null
    val articleHeading = body.firstOrNull()?.takeIf {
        it.startsWith("# ") && body.getOrNull(1) == "" &&
            body.getOrNull(2)?.let(::postMarkdownSourceLink)?.let(XPostExtractor::isSupported) == true
    }?.removePrefix("# ")?.unescapePostMarkdown()
    val (sourceUrl, author) = if (entries.isEmpty()) body.removePostAttribution()
        else entries.first().let { it.sourceUrl to it.author }
    val text = if (entries.isEmpty()) body.joinToString("\n", transform = String::trimEnd).trim().unescapePostMarkdown()
        else entries.threadText()
    val hasContent = hasMedia || mediaWarning != null || articleTitle != null ||
        entries.any { it.quote != null } ||
        (text.isNotBlank() && (entries.isNotEmpty() || author != null || separated || note.isNotEmpty()))
    val preview = text.take(limit)
    return IndexedArchiveHeader(
        text = preview,
        textTruncated = textTruncated || text.length > limit,
        truncated = scanned > limit,
        author = author,
        note = note.toString().trim().take(limit - preview.length).takeIf(String::isNotEmpty)?.unescapePostMarkdown(),
        sourceUrl = sourceUrl,
        articleTitle = articleTitle,
        mediaWarning = mediaWarning,
        isPostBackup = (attributionAtEnd || entries.isNotEmpty()) && hasContent &&
            sourceUrl?.let(SocialPostPlatform::fromUrl) != null,
        articleHeading = articleHeading,
    )
}
