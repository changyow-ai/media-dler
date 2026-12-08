package com.changyow.mediadler.data.history

import android.content.Context
import android.net.Uri
import android.os.Build
import android.provider.DocumentsContract
import android.provider.MediaStore
import java.io.FileNotFoundException

internal class DownloadHistoryFiles(private val context: Context) {
    private val resolver get() = context.contentResolver

    fun delete(outputUri: String): Boolean {
        val uri = Uri.parse(outputUri)
        if (uri.scheme != "content" || uri.query != null || uri.fragment != null) return false
        return when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && uri.authority == MediaStore.AUTHORITY -> {
                val path = uri.pathSegments
                if (path.size != 3 || path[1] != "downloads" || path[2].toLongOrNull() == null) return false
                val owned = resolver.query(uri, arrayOf(MediaStore.Downloads.OWNER_PACKAGE_NAME),
                    null, null, null)?.use { cursor ->
                    if (!cursor.moveToFirst()) return true
                    cursor.getString(0) == context.packageName
                } ?: return false
                owned && resolver.delete(uri, null, null) == 1
            }
            DocumentsContract.isDocumentUri(context, uri) -> deleteDocument(uri)
            else -> false
        }
    }

    private fun deleteDocument(uri: Uri): Boolean {
        return try {
            val canDelete = resolver.query(uri, arrayOf(DocumentsContract.Document.COLUMN_MIME_TYPE,
                DocumentsContract.Document.COLUMN_FLAGS), null, null, null)?.use { cursor ->
                if (!cursor.moveToFirst()) return true
                cursor.getString(0) != DocumentsContract.Document.MIME_TYPE_DIR &&
                    cursor.getInt(1) and DocumentsContract.Document.FLAG_SUPPORTS_DELETE != 0
            } ?: return false
            canDelete && DocumentsContract.deleteDocument(resolver, uri)
        } catch (_: FileNotFoundException) {
            true
        }
    }
}
