package com.changyow.mediadler.data.storage

import android.content.ContentResolver
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document

internal data class SafChildDocument(
    val uri: Uri,
    val name: String,
    val mimeType: String?,
    val flags: Int,
) {
    val isDirectory: Boolean get() = mimeType == Document.MIME_TYPE_DIR
    val canDelete: Boolean get() = flags and Document.FLAG_SUPPORTS_DELETE != 0
}

internal fun ContentResolver.requireSafChildren(parent: Uri): List<SafChildDocument> {
    val children = DocumentsContract.buildChildDocumentsUriUsingTree(parent, DocumentsContract.getDocumentId(parent))
    val columns = arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE, Document.COLUMN_FLAGS)
    return checkNotNull(query(children, columns, null, null, null)).use { rows ->
        buildList {
            while (rows.moveToNext()) {
                val id = checkNotNull(rows.getString(0))
                val name = checkNotNull(rows.getString(1))
                val uri = DocumentsContract.buildDocumentUriUsingTree(parent, id)
                add(SafChildDocument(uri, name, rows.getString(2), rows.getInt(3)))
            }
        }
    }
}
