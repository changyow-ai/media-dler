package com.changyow.mediadler.data.post

import android.content.Context
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

@Serializable
internal data class PostMetadata(val note: String?, val category: String?)

internal class PostEdits(context: Context, private val archives: PostArchiveStore) {
    private val documents = context.getSharedPreferences("post_edits", Context.MODE_PRIVATE)
    private val updates = MutableSharedFlow<Unit>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val changes = updates.asSharedFlow()

    fun external(markdown: Uri): PostMetadata? =
        documents.getString(markdown.toString(), null)?.let { Json.decodeFromString<PostMetadata>(it) }

    suspend fun save(id: String, metadata: PostMetadata) = withContext(Dispatchers.IO) {
        archives.edit(id, metadata)
        updates.emit(Unit)
    }

    suspend fun save(markdown: Uri, metadata: PostMetadata) = withContext(Dispatchers.IO) {
        check(documents.edit().putString(markdown.toString(), Json.encodeToString(metadata)).commit()) {
            "無法儲存編輯"
        }
        updates.emit(Unit)
    }

    fun forget(markdown: Uri) {
        documents.edit().remove(markdown.toString()).apply()
    }
}
