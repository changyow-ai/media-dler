package com.changyow.mediadler.ui.post

import android.content.Context
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.work.WorkInfo
import androidx.work.WorkManager
import com.changyow.mediadler.appContainer
import com.changyow.mediadler.data.post.IndexedPostArchive
import com.changyow.mediadler.data.post.PostArchive
import com.changyow.mediadler.data.post.PostArchiveLibrary
import com.changyow.mediadler.data.post.PostArchiveLibraryIndex
import com.changyow.mediadler.download.PostBackupWorker
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

internal sealed interface ArchiveLocation {
    val key: String
    val canDelete: Boolean

    data class Managed(val id: String) : ArchiveLocation {
        override val key: String get() = "archive-$id"
        override val canDelete: Boolean get() = true
    }

    data class Library(val treeUri: Uri, val document: IndexedPostArchive) : ArchiveLocation {
        override val key: String get() = "document-${document.markdownUri}"
        override val canDelete: Boolean get() = document.canDelete
    }
}

internal data class PostArchiveState(
    val folder: Uri?,
    val archives: List<PostArchive>? = null,
    val libraryIndex: PostArchiveLibraryIndex? = null,
    val jobs: List<WorkInfo> = emptyList(),
    val scanning: Boolean = false,
    val deleting: Boolean = false,
)

internal class PostArchiveViewModel(context: Context) : ViewModel() {
    private val container = context.applicationContext.appContainer
    private val library = PostArchiveLibrary(context.applicationContext)
    private val mutableState = MutableStateFlow(PostArchiveState(folder = library.selectedFolder()))
    val state = mutableState.asStateFlow()
    private val mutableMessages = MutableSharedFlow<String>()
    val messages = mutableMessages.asSharedFlow()
    private var managedLoad: Job? = null
    private var libraryLoad: Job? = null

    init {
        viewModelScope.launch {
            var knownTerminal: Set<Pair<UUID, WorkInfo.State>>? = null
            WorkManager.getInstance(context.applicationContext).getWorkInfosByTagFlow(PostBackupWorker.TAG).collect { jobs ->
                mutableState.update { it.copy(jobs = jobs) }
                val terminal = jobs.filter { it.state.isFinished }.map { it.id to it.state }.toSet()
                val newTerminal = terminal - knownTerminal.orEmpty()
                if (knownTerminal == null || newTerminal.isNotEmpty()) loadManaged()
                if (knownTerminal == null || newTerminal.any { (_, state) -> state == WorkInfo.State.SUCCEEDED }) loadLibrary()
                knownTerminal = terminal
            }
        }
    }

    fun refresh() {
        loadManaged(refresh = true)
        loadLibrary()
    }

    fun selectFolder(uri: Uri) = viewModelScope.launch {
        try {
            library.selectFolder(uri)
            mutableState.update { it.copy(folder = uri) }
            loadLibrary()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            mutableMessages.emit("無法保留備份資料夾的讀取權限，請重新選擇")
        }
    }

    fun delete(locations: List<ArchiveLocation>) {
        if (mutableState.value.deleting || locations.isEmpty()) return
        mutableState.update { it.copy(deleting = true) }
        viewModelScope.launch {
            val deleted = mutableSetOf<ArchiveLocation>()
            try {
                for (location in locations) {
                    val removed = try {
                        when (location) {
                            is ArchiveLocation.Managed -> container.postArchivePublisher.delete(location.id)
                            is ArchiveLocation.Library -> library.delete(location.treeUri, location.document)
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        false
                    }
                    if (removed) deleted += location
                }
            } finally {
                removeDeletedRows(deleted)
                mutableState.update { it.copy(deleting = false) }
                refresh()
            }
            val failedCount = locations.size - deleted.size
            mutableMessages.emit(when {
                failedCount == 0 -> "已刪除 ${deleted.size} 則貼文備份"
                deleted.isEmpty() -> "無法完整刪除所選的貼文備份"
                else -> "已刪除 ${deleted.size} 則，有 $failedCount 則未能完整刪除"
            })
        }
    }

    private fun removeDeletedRows(deleted: Set<ArchiveLocation>) {
        val ids = deleted.filterIsInstance<ArchiveLocation.Managed>().map { it.id }.toSet()
        val documents = deleted.filterIsInstance<ArchiveLocation.Library>().map { it.document.markdownUri }.toSet()
        mutableState.update { current ->
            current.copy(
                archives = current.archives?.filterNot { it.id in ids },
                libraryIndex = current.libraryIndex?.let { index ->
                    index.copy(archives = index.archives.filterNot { it.markdownUri in documents || it.managedId in ids })
                },
            )
        }
    }

    private fun loadManaged(refresh: Boolean = false) {
        managedLoad?.cancel()
        managedLoad = viewModelScope.launch {
            val archives = container.postArchives.list(refresh)
            mutableState.update { it.copy(archives = archives) }
        }
    }

    private fun loadLibrary() {
        libraryLoad?.cancel()
        val folder = mutableState.value.folder ?: return
        mutableState.update { it.copy(scanning = true) }
        libraryLoad = viewModelScope.launch {
            val index = library.scan(folder)
            mutableState.update { it.copy(libraryIndex = index, scanning = false) }
        }
    }
}
