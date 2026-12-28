package com.changyow.mediadler.data.post

import android.content.Context
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

@Serializable
internal data class PostMetadata(
    val note: String?,
    val category: String?,
    val labels: PostLabels = PostLabels(),
)

internal val PostMarkdownDocument.metadata get() = PostMetadata(note, category, labels)
internal val IndexedPostArchive.metadata get() = PostMetadata(note, category, labels)

private fun PostMetadata.applyChanges(original: PostMetadata?, edited: PostMetadata): PostMetadata {
    if (original == null || this == original) return edited
    val titleChanged = original.labels.shortTitle != edited.labels.shortTitle ||
        original.labels.titleEdited != edited.labels.titleEdited
    val tagsChanged = original.labels.tags != edited.labels.tags || original.labels.tagsEdited != edited.labels.tagsEdited
    return PostMetadata(
        if (edited.note == original.note) note else edited.note,
        if (edited.category == original.category) category else edited.category,
        PostLabels(
            if (titleChanged) edited.labels.shortTitle else labels.shortTitle,
            if (tagsChanged) edited.labels.tags else labels.tags,
            if (titleChanged) edited.labels.titleEdited else labels.titleEdited,
            if (tagsChanged) edited.labels.tagsEdited else labels.tagsEdited,
        ),
    )
}

internal class PostEdits(context: Context, private val archives: PostArchiveStore) {
    private val documents = context.getSharedPreferences("post_edits", Context.MODE_PRIVATE)
    private val writes = Mutex()
    private val updates = MutableSharedFlow<Unit>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val changes = updates.asSharedFlow()

    fun external(markdown: Uri): PostMetadata? =
        documents.getString(markdown.toString(), null)?.let { Json.decodeFromString<PostMetadata>(it) }

    suspend fun vocabulary(): List<String> = withContext(Dispatchers.IO) {
        val local = archives.list().flatMap { it.labels.tags }
        val external = documents.all.values.flatMap { Json.decodeFromString<PostMetadata>(it as String).labels.tags }
        (local + external).distinct()
    }

    suspend fun save(id: String, metadata: PostMetadata, original: PostMetadata? = null): PostMetadata =
        archives.updateMetadata(id) { it.applyChanges(original, metadata) }.also { updates.tryEmit(Unit) }

    suspend fun save(markdown: Uri, metadata: PostMetadata, original: PostMetadata? = null): PostMetadata =
        updateExternal(markdown, original ?: metadata) { it.applyChanges(original, metadata) }.also { updates.tryEmit(Unit) }

    suspend fun updateExternal(markdown: Uri, initial: PostMetadata, edit: (PostMetadata) -> PostMetadata): PostMetadata =
        withContext(Dispatchers.IO) {
            writes.withLock {
                val current = external(markdown)
                val updated = edit(current ?: initial)
                if (current != updated) {
                    check(documents.edit().putString(markdown.toString(), Json.encodeToString(updated)).commit()) {
                        "無法儲存編輯"
                    }
                }
                updated
            }
        }

    fun forget(markdown: Uri) {
        documents.edit().remove(markdown.toString()).apply()
    }
}
