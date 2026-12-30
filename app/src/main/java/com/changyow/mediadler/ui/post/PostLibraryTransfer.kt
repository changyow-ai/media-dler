package com.changyow.mediadler.ui.post

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import com.changyow.mediadler.appContainer
import com.changyow.mediadler.data.post.IndexedPostArchive
import com.changyow.mediadler.data.post.PostArchive
import com.changyow.mediadler.data.post.PostArchiveLibrary
import com.changyow.mediadler.data.post.PostArchiveLibraryIndex
import com.changyow.mediadler.data.post.PostArchiveZip
import com.changyow.mediadler.data.post.PostBackupLocation
import com.changyow.mediadler.data.post.captureExternalPost
import com.changyow.mediadler.data.post.withPostZip
import java.io.IOException
import java.io.OutputStream
import java.nio.file.Files
import java.util.zip.ZipException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException

internal sealed interface LibraryTransferState {
    data object Idle : LibraryTransferState
    data class Busy(val message: String) : LibraryTransferState
    data class Choose(val choices: List<String>, val unreadable: List<String>) : LibraryTransferState
    data class Conflict(val title: String) : LibraryTransferState
    data class Summary(val message: String, val errors: List<String>) : LibraryTransferState
}

internal class PostLibraryTransfer(
    private val context: Context,
    private val scope: CoroutineScope,
    private val library: PostArchiveLibrary,
    private val previous: () -> PostArchiveLibraryIndex?,
    private val refresh: () -> Unit,
    private val notify: suspend (String) -> Unit,
) {
    private val mutableState = MutableStateFlow<LibraryTransferState>(LibraryTransferState.Idle)
    val state = mutableState.asStateFlow()
    private var task: Job? = null
    private var choice: CompletableDeferred<Int?>? = null
    private var conflict: CompletableDeferred<Boolean>? = null

    fun cancel() {
        if (task?.isActive == true) task?.cancel()
        else mutableState.value = LibraryTransferState.Idle
    }

    fun restore(index: Int?) {
        choice?.complete(index)
    }

    fun resolve(keepBoth: Boolean) {
        conflict?.complete(keepBoth)
    }

    private fun runTransfer(label: String, block: suspend () -> LibraryTransferState) {
        if (task?.isCompleted == false) return
        mutableState.value = LibraryTransferState.Busy(label)
        task = scope.launch {
            try {
                mutableState.value = withContext(Dispatchers.IO) { block() }
            } catch (cancelled: CancellationException) {
                mutableState.value = LibraryTransferState.Idle
                throw cancelled
            } catch (error: Exception) {
                val message = when (error) {
                    is SerializationException -> "無法辨識貼文備份清單"
                    is ZipException -> "無法讀取貼文 ZIP，請確認檔案完整"
                    is IllegalArgumentException, is IllegalStateException -> error.message ?: "貼文備份格式錯誤"
                    is SecurityException -> "無法存取檔案，請重新選擇"
                    else -> "無法完成備份作業，請檢查檔案與可用空間"
                }
                mutableState.value = LibraryTransferState.Idle
                notify(message)
            } finally {
                choice = null
                conflict = null
                refresh()
            }
        }
    }

    fun export(uri: Uri, includeNotes: Boolean, single: ArchiveLocation? = null) {
        runTransfer("正在匯出備份…") {
            var complete = false
            try {
                val output = checkNotNull(context.contentResolver.openOutputStream(uri)) { "無法建立備份檔案" }
                val manifest = output.use { context.exportPosts(it, single, includeNotes, library, previous()) }
                complete = true
                LibraryTransferState.Summary("已匯出 ${manifest.count} 篇", manifest.unreadable.map { it.description() })
            } finally {
                if (!complete) withContext(NonCancellable) {
                    runCatching { DocumentsContract.deleteDocument(context.contentResolver, uri) }
                }
            }
        }
    }

    fun open(uri: Uri) {
        runTransfer("正在檢查貼文 ZIP…") {
            val input = checkNotNull(context.contentResolver.openInputStream(uri)) { "無法開啟 ZIP" }
            input.use {
                withPostZip(it, context.cacheDir) { backup ->
                    val errors = backup.unreadable.mapTo(mutableListOf()) { it.description() }
                    val items = backup.items
                    val names = items.mapIndexed { index, item -> "${index + 1}. ${item.archive.displayTitle()}" }
                    val selected = if (items.size > 1) {
                        val request = CompletableDeferred<Int?>()
                        choice = request
                        mutableState.value = LibraryTransferState.Choose(names, errors.toList())
                        request.await()
                    } else null
                    val indices = selected?.let { it..it } ?: items.indices
                    val published = context.appContainer.postArchivePublisher.locations()
                    val scanned = previous()?.archives.orEmpty()
                    var restored = 0
                    var skipped = 0
                    for ((position, index) in indices.withIndex()) {
                        val item = items[index]
                        mutableState.value = LibraryTransferState.Busy("正在還原 ${position + 1} / ${indices.count()}")
                        try {
                            val separate = context.hasExternalConflict(item, published[item.archive.id], scanned)
                            val added = context.appContainer.postArchives.restoreItem(backup, item, context.cacheDir, separate) {
                                val request = CompletableDeferred<Boolean>()
                                conflict = request
                                mutableState.value = LibraryTransferState.Conflict(names[index])
                                request.await()
                            }
                            if (added) restored++ else skipped++
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (error: Exception) {
                            errors += "${names[index]} · ${error.message ?: "無法還原"}"
                        }
                    }
                    if (items.size == 1 && errors.isEmpty()) {
                        notify(if (restored == 1) "已匯入貼文" else "這份備份已在收藏中")
                        LibraryTransferState.Idle
                    } else LibraryTransferState.Summary("已還原 ${restored} 篇，已略過 ${skipped} 篇", errors)
                }
            }
        }
    }
}

private fun PostArchive.displayTitle() = labels.shortTitle ?: text.lineSequence().firstOrNull(String::isNotBlank)?.take(64)
    ?: article?.title ?: author ?: sourceUrl

private fun PostArchiveZip.Failure.description() = listOfNotNull(source, originalId, reason).joinToString(" · ")

internal suspend fun Context.hasExternalConflict(
    item: PostArchiveZip.Item,
    published: PostBackupLocation?,
    scanned: List<IndexedPostArchive>,
): Boolean {
    val id = item.archive.id
    if (published == null && scanned.none { it.managedId == id }) return false
    if (appContainer.postArchives.load(id) != null) return false
    if (published != null && published.external == null) return true
    val sources = (listOfNotNull(published?.external) + scanned.filter { it.managedId == id }).distinctBy { it.markdownUri }
    for (document in sources) {
        val temp = Files.createTempDirectory(cacheDir.toPath(), "compare-post-").toFile()
        try {
            val source = captureExternalPost(this, document, temp, includeNotes = true)
            if (source.version == null || !item.matches(source.archive, PostArchiveZip.hashes(source.archive, temp))) return true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            return true
        } finally {
            temp.deleteRecursively()
        }
    }
    return false
}

internal suspend fun Context.exportPosts(
    output: OutputStream,
    single: ArchiveLocation?,
    includeNotes: Boolean,
    library: PostArchiveLibrary,
    previous: PostArchiveLibraryIndex?,
): PostArchiveZip.Manifest = withContext(Dispatchers.IO) {
    val store = appContainer.postArchives
    if (single is ArchiveLocation.Managed) {
        return@withContext store.exportLibrary(output, includeNotes = includeNotes, singleId = single.id)
    }
    val unreadable = mutableListOf<PostArchiveZip.Failure>()
    val documents: List<IndexedPostArchive> = if (single is ArchiveLocation.External) listOf(single.document) else {
        val locations = appContainer.postArchivePublisher.locations(includeLocalCopies = true)
        for ((id, location) in locations) if (location.external == null) {
            unreadable += PostArchiveZip.Failure("已發布副本", id, "無法讀取外部備份")
        }
        val scanned = library.selectedFolder()?.let { library.scan(it, previous) }
        if (scanned != null) {
            for ((index, id) in scanned.unreadable.withIndex()) {
                unreadable += PostArchiveZip.Failure("外部掃描 ${index + 1}", id, "無法讀取 post.md")
            }
            if (scanned.unavailable || scanned.incomplete && scanned.unreadable.isEmpty()) {
                unreadable += PostArchiveZip.Failure("外部掃描", null, "無法完整列出掃描資料夾")
            }
        }
        (locations.values.mapNotNull { it.external } + scanned?.archives.orEmpty()).distinctBy { it.markdownUri }
    }
    val stage = Files.createTempDirectory(cacheDir.toPath(), "library-export-").toFile()
    try {
        val sources = mutableListOf<PostArchiveZip.Source>()
        for ((index, document) in documents.withIndex()) {
            ensureActive()
            val name = "外部副本 ${index + 1}"
            val directory = Files.createTempDirectory(stage.toPath(), "post-").toFile()
            try {
                val source = captureExternalPost(this@exportPosts, document, directory, includeNotes = true)
                sources += PostArchiveZip.Source(source.archive, directory, name, source.originalId, source.version)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                val reason = if (error is IOException || error is IllegalArgumentException) error.message else null
                unreadable += PostArchiveZip.Failure(name, document.managedId, reason ?: "無法讀取備份")
            }
        }
        store.exportLibrary(output, sources, unreadable, includeNotes, includeLocal = single == null)
    } finally {
        stage.deleteRecursively()
    }
}
