package com.changyow.mediadler.data.post

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import java.io.InputStream
import java.util.ArrayDeque
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

internal data class IndexedPostArchive(
    val markdownUri: Uri,
    val parentUri: Uri,
    val title: String,
    val text: String,
    val author: String?,
    val note: String?,
    val sourceUrl: String?,
    val modifiedAt: Long,
)

internal data class PostArchiveLibraryIndex(
    val treeUri: Uri,
    val archives: List<IndexedPostArchive> = emptyList(),
    val unavailable: Boolean = false,
    val incomplete: Boolean = false,
)

/** An independently selected, read-only SAF library of portable Markdown archives. */
internal class PostArchiveLibrary(context: Context) {
    private val resolver = context.applicationContext.contentResolver
    private val preferences = context.applicationContext.getSharedPreferences("post_archive_library", Context.MODE_PRIVATE)

    fun selectedFolder(): Uri? = preferences.getString(FOLDER, null)?.let(Uri::parse)

    suspend fun selectFolder(uri: Uri) = withContext(Dispatchers.IO) {
        require(DocumentsContract.isTreeUri(uri))
        resolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        check(preferences.edit().putString(FOLDER, uri.toString()).commit())
    }

    suspend fun scan(treeUri: Uri): PostArchiveLibraryIndex = withContext(Dispatchers.IO) {
        if (!DocumentsContract.isTreeUri(treeUri) || !hasReadAccess(treeUri)) {
            return@withContext PostArchiveLibraryIndex(treeUri, unavailable = true)
        }
        val root = DocumentsContract.getTreeDocumentId(treeUri)
        val pending = ArrayDeque<String>().apply { add(root) }
        val visited = mutableSetOf(root)
        val archives = mutableListOf<IndexedPostArchive>()
        var remainingEntries = MAX_DOCUMENTS
        var remainingCharacters = MAX_INDEX_CHARS
        var incomplete = false
        while (pending.isNotEmpty() && remainingEntries > 0) {
            ensureActive()
            val directory = pending.removeFirst()
            val parentUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, directory)
            val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, directory)
            try {
                checkNotNull(resolver.query(childrenUri, COLUMNS, null, null, null)).use { cursor ->
                    val idColumn = cursor.getColumnIndexOrThrow(Document.COLUMN_DOCUMENT_ID)
                    val nameColumn = cursor.getColumnIndexOrThrow(Document.COLUMN_DISPLAY_NAME)
                    val mimeColumn = cursor.getColumnIndexOrThrow(Document.COLUMN_MIME_TYPE)
                    val modifiedColumn = cursor.getColumnIndex(Document.COLUMN_LAST_MODIFIED)
                    while (remainingEntries > 0 && cursor.moveToNext()) {
                        ensureActive()
                        remainingEntries--
                        val id = cursor.getString(idColumn) ?: continue
                        if (!visited.add(id)) continue
                        val name = cursor.getString(nameColumn).orEmpty()
                        val mime = cursor.getString(mimeColumn)
                        if (mime == Document.MIME_TYPE_DIR) {
                            if (!name.equals("media", ignoreCase = true)) pending.add(id)
                        } else if (name.endsWith(".md", ignoreCase = true)) {
                            val uri = DocumentsContract.buildDocumentUriUsingTree(treeUri, id)
                            val header = if (remainingCharacters == 0) {
                                incomplete = true
                                null
                            } else try {
                                val limit = minOf(remainingCharacters, MAX_HEADER_CHARS)
                                readIndexedArchiveHeader(checkNotNull(resolver.openInputStream(uri)), limit).also {
                                    remainingCharacters -= it.scannedCharacters
                                    incomplete = incomplete || it.truncated
                                }
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (_: Exception) {
                                incomplete = true
                                null
                            }
                            archives += IndexedPostArchive(
                                markdownUri = uri,
                                parentUri = parentUri,
                                title = name.dropLast(3),
                                text = header?.text.orEmpty(),
                                author = header?.author,
                                note = header?.note,
                                sourceUrl = header?.sourceUrl,
                                modifiedAt = if (modifiedColumn >= 0) cursor.getLong(modifiedColumn) else 0L,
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
        PostArchiveLibraryIndex(treeUri, archives, incomplete = incomplete || pending.isNotEmpty())
    }

    private fun hasReadAccess(uri: Uri): Boolean = runCatching {
        resolver.persistedUriPermissions.any { it.uri == uri && it.isReadPermission }
    }.getOrDefault(false)

    private companion object {
        const val FOLDER = "folder_uri"
        const val MAX_DOCUMENTS = 5_000
        const val MAX_HEADER_CHARS = 64_000
        const val MAX_INDEX_CHARS = 8_000_000
        val COLUMNS = arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME,
            Document.COLUMN_MIME_TYPE, Document.COLUMN_LAST_MODIFIED)
    }
}

internal data class IndexedArchiveHeader(
    val text: String,
    val author: String?,
    val note: String?,
    val sourceUrl: String?,
    val scannedCharacters: Int,
    val truncated: Boolean,
)

/** Older and newer archives write their searchable content before any inline media. */
internal suspend fun readIndexedArchiveHeader(input: InputStream, limit: Int): IndexedArchiveHeader {
    require(limit > 0)
    val context = currentCoroutineContext()
    val body = mutableListOf<String>()
    val note = mutableListOf<String>()
    val line = StringBuilder()
    var inNote = false
    var scanned = 0
    var complete = false

    fun readLine(value: String) {
        when {
            value == "> **我的備註**" -> inNote = true
            inNote && value.startsWith('>') -> note += value.removePrefix(">").removePrefix(" ").trimEnd()
            inNote && value.isBlank() -> inNote = false
            else -> {
                inNote = false
                body += value
            }
        }
    }

    input.reader(Charsets.UTF_8).use { reader ->
        val buffer = CharArray(4_096)
        read@ while (scanned < limit) {
            context.ensureActive()
            val count = reader.read(buffer, 0, minOf(buffer.size, limit - scanned))
            if (count < 0) {
                complete = true
                break
            }
            for (index in 0 until count) {
                val character = buffer[index]
                scanned++
                if (character == '\n') {
                    val value = line.toString().removeSuffix("\r")
                    if (POST_VIDEO_LINK.matches(value)) {
                        line.clear()
                        complete = true
                        break@read
                    }
                    readLine(value)
                    line.clear()
                } else {
                    line.append(character)
                    if (character == ',' && POST_INLINE_IMAGE.matches(line)) {
                        line.clear()
                        complete = true
                        break@read
                    }
                }
            }
        }
    }
    if (line.isNotEmpty()) readLine(line.toString().removeSuffix("\r"))
    val (sourceUrl, author) = body.removePostAttribution()
    return IndexedArchiveHeader(
        text = body.joinToString("\n", transform = String::trimEnd).trim().unescapePostMarkdown(),
        author = author,
        note = note.joinToString("\n").trim().takeIf(String::isNotEmpty)?.unescapePostMarkdown(),
        sourceUrl = sourceUrl,
        scannedCharacters = scanned,
        truncated = !complete,
    )
}
