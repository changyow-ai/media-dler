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
import com.changyow.mediadler.data.post.PostBackupLocation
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
    val path: String?
    val canRemoveLocal: Boolean get() = this is Managed && backup?.published == true

    sealed interface Tracked : ArchiveLocation {
        val id: String
    }

    data class Managed(val archive: PostArchive, val backup: PostBackupLocation?) : Tracked {
        override val id: String get() = archive.id
        override val key: String get() = "archive-$id"
        override val canDelete: Boolean get() = true
        override val path: String? get() = backup?.path
    }

    data class Published(override val id: String, override val path: String, override val canDelete: Boolean) : Tracked {
        override val key: String get() = "published-$id"
    }

    data class Library(val treeUri: Uri, val document: IndexedPostArchive) : ArchiveLocation {
        override val key: String get() = "document-${document.markdownUri}"
        override val canDelete: Boolean get() = document.canDelete
        override val path: String get() = document.markdownUri.lastPathSegment ?: document.markdownUri.toString()
    }
}

internal enum class ArchiveRemoval(val label: String) {
    LOCAL("移除 App 內副本"),
    ALL("刪除所有備份檔案"),
}

internal data class PostArchiveState(
    val folder: Uri?,
    val archives: List<PostArchive>? = null,
    val locations: Map<String, PostBackupLocation> = emptyMap(),
    val writeLocation: String? = null,
    val libraryIndex: PostArchiveLibraryIndex? = null,
    val jobs: List<WorkInfo> = emptyList(),
    val scanning: Boolean = false,
    val deleting: Boolean = false,
)

internal class PostArchiveViewModel(context: Context) : ViewModel() {
    private val app = context.applicationContext
    private val container = app.appContainer
    private val library = PostArchiveLibrary(app)
    private val mutableState = MutableStateFlow(PostArchiveState(folder = library.selectedFolder()))
    val state = mutableState.asStateFlow()
    private val mutableMessages = MutableSharedFlow<String>()
    val messages = mutableMessages.asSharedFlow()
    private var managedLoad: Job? = null
    private var libraryLoad: Job? = null

    init {
        viewModelScope.launch {
            container.postArchivePublisher.writeLocation().collect { path ->
                mutableState.update { it.copy(writeLocation = path) }
            }
        }
        viewModelScope.launch {
            var knownTerminal: Set<Pair<UUID, WorkInfo.State>>? = null
            WorkManager.getInstance(app).getWorkInfosByTagFlow(PostBackupWorker.TAG).collect { jobs ->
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
            mutableMessages.emit("無法保留掃描資料夾的讀取權限，請重新選擇")
        }
    }

    fun repair(archive: PostArchive) = viewModelScope.launch {
        try {
            if (!PostBackupWorker.repair(app, archive)) mutableMessages.emit("這則貼文已在備份佇列中或沒有待補附件")
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            mutableMessages.emit("無法加入補齊缺件任務，請稍後再試")
        }
    }

    fun delete(locations: List<ArchiveLocation>, scope: ArchiveRemoval) {
        if (mutableState.value.deleting || locations.isEmpty()) return
        require(locations.all { it.canDelete })
        if (scope == ArchiveRemoval.LOCAL) require(locations.all(ArchiveLocation::canRemoveLocal))
        mutableState.update { it.copy(deleting = true) }
        viewModelScope.launch {
            val deleted = mutableSetOf<ArchiveLocation>()
            try {
                for (location in locations) {
                    val removed = try {
                        when (location) {
                            is ArchiveLocation.Tracked -> when (scope) {
                                ArchiveRemoval.LOCAL -> container.postArchivePublisher.removeLocal(location.id)
                                ArchiveRemoval.ALL -> container.postArchivePublisher.delete(location.id)
                            }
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
                scope == ArchiveRemoval.LOCAL && failedCount == 0 -> "已移除 ${deleted.size} 則 App 內副本，外部檔案已保留"
                scope == ArchiveRemoval.LOCAL -> "$failedCount 則未能移除，請確認外部備份完整且可讀"
                failedCount == 0 -> "已刪除 ${deleted.size} 則貼文備份"
                else -> "$failedCount 則未能完整刪除，請確認檔案及存取權限"
            })
        }
    }

    private fun removeDeletedRows(deleted: Set<ArchiveLocation>) {
        val ids = deleted.filterIsInstance<ArchiveLocation.Tracked>().map { it.id }.toSet()
        val documents = deleted.filterIsInstance<ArchiveLocation.Library>().map { it.document.markdownUri }.toSet()
        mutableState.update { current ->
            current.copy(
                archives = current.archives?.filterNot { it.id in ids },
                locations = current.locations - ids,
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
            val locations = container.postArchivePublisher.locations()
            mutableState.update { it.copy(archives = archives, locations = locations) }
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
