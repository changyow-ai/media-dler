package com.changyow.mediadler.ui.post

import android.content.Context
import android.database.sqlite.SQLiteException
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.work.WorkInfo
import androidx.work.WorkManager
import com.changyow.mediadler.appContainer
import com.changyow.mediadler.data.post.ExternalPostStatus
import com.changyow.mediadler.data.post.IndexedPostArchive
import com.changyow.mediadler.data.post.PostArchive
import com.changyow.mediadler.data.post.PostArchiveLibrary
import com.changyow.mediadler.data.post.PostArchiveLibraryIndex
import com.changyow.mediadler.data.post.PostBackupLocation
import com.changyow.mediadler.data.post.PostMediaIndex
import com.changyow.mediadler.data.post.PostTrackingStore
import com.changyow.mediadler.data.post.samePostDocument
import com.changyow.mediadler.download.PostBackupWorker
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException

internal sealed interface ArchiveLocation {
    val key: String
    val canDelete: Boolean
    val path: String?
    val canRemoveLocal: Boolean get() = this is Managed && backup?.published == true
    val appOnly: Boolean get() = this is Managed && backup == null

    sealed interface Tracked : ArchiveLocation {
        val id: String
    }

    sealed interface External : ArchiveLocation {
        val document: IndexedPostArchive
        override val key: String get() = "document-${document.markdownUri}"
        override val canDelete: Boolean get() = document.canDelete
    }

    data class Managed(override val id: String, val backup: PostBackupLocation? = null) : Tracked {
        override val key: String get() = "archive-$id"
        override val canDelete: Boolean get() = true
        override val path: String? get() = backup?.path
    }

    data class Published(override val id: String, override val path: String, override val document: IndexedPostArchive) :
        Tracked, External

    data class Library(val treeUri: Uri, override val document: IndexedPostArchive) : External {
        override val path: String get() = document.markdownUri.lastPathSegment ?: document.markdownUri.toString()
    }
}

internal fun externalLocations(
    locations: Map<String, PostBackupLocation>,
    library: PostArchiveLibraryIndex?,
): List<ArchiveLocation.External> = buildList {
    val published = locations.mapNotNull { (id, location) ->
        location.external?.let { ArchiveLocation.Published(id, location.path, it) }
    }
    addAll(published)
    if (library != null) for (document in library.archives) {
        if (published.none { it.document.markdownUri.samePostDocument(document.markdownUri) }) {
            add(ArchiveLocation.Library(library.treeUri, document))
        }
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
    val externalStatus: Map<Uri, ExternalPostStatus> = emptyMap(),
    val jobs: List<WorkInfo> = emptyList(),
    val scanning: Boolean = false,
    val indexing: Boolean = false,
    val deleting: Boolean = false,
    val importing: Boolean = false,
) {
    val separateCopies: List<IndexedPostArchive>
        get() = libraryIndex?.archives.orEmpty().filter { externalStatus[it.markdownUri] != ExternalPostStatus.MANAGED_COPY }
}

internal class PostArchiveViewModel(context: Context) : ViewModel() {
    private val app = context.applicationContext
    private val container = app.appContainer
    private val library = PostArchiveLibrary(app)
    private val mutableState = MutableStateFlow(PostArchiveState(folder = library.selectedFolder()))
    val state = mutableState.asStateFlow()
    private val mutableMessages = MutableSharedFlow<String>()
    val messages = mutableMessages.asSharedFlow()
    val tracking = PostTrackingStore(app)
    val semantic = SemanticSearch(app, viewModelScope, mutableMessages::emit)
    val mediaIndex = PostMediaIndex(app, viewModelScope)
    private var managedLoad: Job? = null
    private var libraryLoad: Job? = null
    private val indexRequests = MutableSharedFlow<PostArchiveState>(
        extraBufferCapacity = 1,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    init {
        viewModelScope.launch { indexRequests.collectLatest(::updateIndex) }
        viewModelScope.launch { container.postEdits.changes.collect { refresh() } }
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

    fun checkLibraryAccess() {
        val folder = mutableState.value.folder ?: return
        if (!library.canRead(folder)) {
            libraryLoad?.cancel()
            mutableState.update {
                it.copy(libraryIndex = PostArchiveLibraryIndex(folder, unavailable = true), scanning = false, externalStatus = emptyMap())
            }
            indexRequests.tryEmit(mutableState.value)
        }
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

    fun importZip(uri: Uri) {
        if (mutableState.value.importing) return
        mutableState.update { it.copy(importing = true) }
        viewModelScope.launch {
            val message = try {
                val added = withContext(Dispatchers.IO) {
                    checkNotNull(app.contentResolver.openInputStream(uri)) { "無法開啟 ZIP" }
                        .use { container.postArchives.importZip(it, app.cacheDir) }
                }
                loadManaged()
                if (added) "已匯入貼文" else "這份備份已在收藏中"
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: SerializationException) {
                "無法辨識貼文備份清單"
            } catch (error: IllegalArgumentException) {
                error.message ?: "貼文備份格式錯誤"
            } catch (error: IllegalStateException) {
                error.message ?: "無法儲存貼文備份"
            } catch (_: SecurityException) {
                "無法讀取 ZIP，請重新選擇檔案"
            } catch (_: IOException) {
                "無法讀取完整備份，請檢查 ZIP 和儲存空間"
            } finally {
                mutableState.update { it.copy(importing = false) }
            }
            mutableMessages.emit(message)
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
        val separateCopies = mutableState.value.separateCopies
        mutableState.update { it.copy(deleting = true) }
        viewModelScope.launch {
            val deleted = mutableSetOf<ArchiveLocation>()
            try {
                for (location in locations) {
                    val removed = try {
                        when (location) {
                            is ArchiveLocation.Managed -> when (scope) {
                                ArchiveRemoval.LOCAL -> container.postArchivePublisher.removeLocal(location.id)
                                ArchiveRemoval.ALL -> container.postArchivePublisher.delete(location.id, separateCopies)
                            }
                            is ArchiveLocation.Published -> container.postArchivePublisher.delete(location.id)
                            is ArchiveLocation.Library -> library.delete(location.treeUri, location.document)
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        false
                    }
                    if (removed) {
                        deleted += location
                        if (location is ArchiveLocation.External) container.postEdits.forget(location.document.markdownUri)
                    }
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
        val documents = deleted.filterIsInstance<ArchiveLocation.External>().map { it.document.markdownUri }.toSet()
        mutableState.update { current ->
            current.copy(
                archives = current.archives?.filterNot { it.id in ids },
                locations = current.locations - ids,
                libraryIndex = current.libraryIndex?.let { index ->
                    index.copy(archives = index.archives.filterNot { it.markdownUri in documents })
                },
            )
        }
    }

    private fun loadManaged(refresh: Boolean = false) {
        managedLoad?.cancel()
        managedLoad = viewModelScope.launch {
            val archives = container.postArchives.list(refresh)
            val locations = container.postArchivePublisher.locations().mapValues { (_, location) ->
                val document = location.external ?: return@mapValues location
                val edit = container.postEdits.external(document.markdownUri) ?: return@mapValues location
                location.copy(external = document.copy(note = edit.note, category = edit.category))
            }
            mutableState.update { it.copy(archives = archives, locations = locations, externalStatus = emptyMap()) }
            indexRequests.emit(mutableState.value)
        }
    }

    private fun loadLibrary() {
        libraryLoad?.cancel()
        val folder = mutableState.value.folder ?: return
        mutableState.update { it.copy(scanning = true) }
        libraryLoad = viewModelScope.launch {
            val index = library.scan(folder, mutableState.value.libraryIndex)
            mutableState.update { it.copy(libraryIndex = index, scanning = false, externalStatus = emptyMap()) }
            indexRequests.emit(mutableState.value)
        }
    }

    private suspend fun updateIndex(current: PostArchiveState) {
        semantic.clear(invalidate = true)
        val archives = current.archives ?: return
        if (current.scanning || current.folder != current.libraryIndex?.treeUri) return
        mutableState.update { it.copy(indexing = true, externalStatus = emptyMap()) }
        try {
            val external = externalLocations(current.locations, current.libraryIndex)
            val scanned = current.libraryIndex?.copy(archives = external.filterIsInstance<ArchiveLocation.Library>().map { it.document })
            val published = external.filterIsInstance<ArchiveLocation.Published>().map { it.document }
            val status = mediaIndex.refresh(archives, scanned, published)
            mutableState.update { it.copy(externalStatus = status) }
        } catch (_: SQLiteException) {
            mutableMessages.emit("無法更新媒體搜尋索引，仍可搜尋貼文")
        } catch (_: IOException) {
            mutableMessages.emit("無法讀取部分媒體，請確認儲存空間後重新掃描")
        } finally {
            mutableState.update { it.copy(indexing = false) }
        }
    }
}
