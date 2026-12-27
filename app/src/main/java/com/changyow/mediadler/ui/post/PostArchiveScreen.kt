package com.changyow.mediadler.ui.post

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Notes
import androidx.compose.material.icons.outlined.PlayCircleOutline
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.getSystemService
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.work.WorkInfo
import com.changyow.mediadler.PostMarkdownActivity
import com.changyow.mediadler.ShareReceiverActivity
import com.changyow.mediadler.appContainer
import com.changyow.mediadler.data.post.ExternalPostStatus
import com.changyow.mediadler.data.post.IndexedPostArchive
import com.changyow.mediadler.data.post.PostArchive
import com.changyow.mediadler.data.post.PostArchiveMedia
import com.changyow.mediadler.data.post.SocialPostPlatform
import com.changyow.mediadler.data.post.isWebLink
import com.changyow.mediadler.download.PostBackupWorker
import com.changyow.mediadler.ui.common.LibraryHeader
import com.changyow.mediadler.ui.common.LibraryMenu
import com.changyow.mediadler.ui.common.LibrarySearch
import com.changyow.mediadler.ui.common.LibrarySelection
import com.changyow.mediadler.ui.common.LibrarySelectionHeader
import com.changyow.mediadler.ui.common.MediaPreviewDialog
import com.changyow.mediadler.ui.common.matchesSearch
import com.changyow.mediadler.ui.common.searchTerms
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.DateFormat
import java.util.Date

@Composable
internal fun PostArchiveScreen() {
    val context = LocalContext.current
    val model: PostArchiveViewModel = viewModel(factory = viewModelFactory {
        initializer { PostArchiveViewModel(context.applicationContext) }
    })
    val state by model.state.collectAsStateWithLifecycle()
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { model.checkLibraryAccess() }
    val messages = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    val focus = LocalFocusManager.current
    LaunchedEffect(model) {
        model.messages.collect { messages.showSnackbar(it) }
    }

    var query by rememberSaveable { mutableStateOf("") }
    var filters by rememberSaveable { mutableStateOf(PostFilters()) }
    var postList by rememberSaveable { mutableStateOf(PostList.SAVED) }
    var previewUri by rememberSaveable { mutableStateOf<Uri?>(null) }
    var previewTitle by rememberSaveable { mutableStateOf("") }
    var selectionMode by rememberSaveable { mutableStateOf(false) }
    var selectedKeys by rememberSaveable { mutableStateOf(arrayListOf<String>()) }
    var pendingDeleteKeys by rememberSaveable { mutableStateOf(arrayListOf<String>()) }
    val listState = rememberLazyListState()
    val dateFormat = remember { DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT) }
    val pickFolder = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) model.selectFolder(uri)
    }
    val pickZip = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) model.importZip(uri)
    }
    val library = state.libraryIndex?.takeIf { it.treeUri == state.folder }
    val archiveRows = remember(state.archives, library, state.externalStatus) {
        val managed = state.archives.orEmpty()
        val indexed = library?.let { index ->
            index.archives.mapNotNull { it.toListItem(index.treeUri, state.externalStatus[it.markdownUri]) }
        }.orEmpty()
        (managed.map(PostArchive::toListItem) + indexed)
            .sortedWith(compareByDescending(ArchiveListItem::createdAt).thenBy { it.location.key })
    }
    val visibleJobs = remember(state.jobs, state.archives) {
        val managedIds = state.archives?.map(PostArchive::id)?.toSet()
        state.jobs.filter { job ->
            !job.state.isFinished || job.state == WorkInfo.State.FAILED &&
                (managedIds == null || job.outputData.getString(PostBackupWorker.ARCHIVE_ID)?.let(managedIds::contains) != false)
        }
    }
    val searchTerms = remember(query, postList) {
        if (postList == PostList.SAVED) searchTerms(query) else emptyList()
    }
    val indexed by remember(model, searchTerms) {
        model.mediaIndex.hits(searchTerms).map { searchTerms to it }
    }.collectAsStateWithLifecycle(initialValue = null)
    val hits = indexed?.takeIf { it.first == searchTerms }?.second
    val semantic by model.semantic.state.collectAsStateWithLifecycle()
    val filtered = remember(archiveRows, filters) { archiveRows.filter(filters::includes) }
    val visibleArchives = remember(filtered, searchTerms, hits, semantic.hits) {
        if (searchTerms.isEmpty()) filtered
        else {
            val local = filtered.filter { hits?.containsKey(it.location.key) == true || it.matches(searchTerms) }
            if (semantic.hits.isEmpty()) local else {
                val remaining = filtered.associateBy { it.location.key } - local.map { it.location.key }.toSet()
                local + semantic.hits.filter { it.key in remaining }.relatedPassages()
                    .map { hit -> remaining.getValue(hit.key).copy(passage = hit.text) }
            }
        }
    }
    val selectableKeys = remember(visibleArchives) {
        visibleArchives.filter { it.location.canDelete }.map { it.location.key }.toSet()
    }
    val results by rememberUpdatedState(visibleArchives)
    val selectedSet = remember(selectedKeys, selectableKeys) { selectedKeys.intersect(selectableKeys) }
    val pendingDeleteSet = remember(pendingDeleteKeys) { pendingDeleteKeys.toHashSet() }
    val deleteTargets = remember(visibleArchives, pendingDeleteSet) {
        visibleArchives.filter { it.location.canDelete && it.location.key in pendingDeleteSet }
    }
    val hasReadOnlyArchives = archiveRows.any { !it.location.canDelete }
    val loading = state.archives == null || state.scanning || state.folder != null && library == null ||
        (state.indexing || hits == null) && searchTerms.isNotEmpty() || state.indexing && filters.video != null

    fun applyFilters(updated: PostFilters) {
        filters = updated
        listState.requestScrollToItem(0)
    }

    fun clearSelection() {
        selectedKeys = arrayListOf()
        selectionMode = false
    }

    fun toggleSelection(archive: ArchiveListItem) {
        val key = archive.location.key
        focus.clearFocus()
        selectionMode = true
        selectedKeys = ArrayList(if (key in selectedKeys) selectedKeys - key else selectedKeys + key)
    }

    BackHandler(enabled = selectionMode) { clearSelection() }

    Scaffold(
        topBar = {
            Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
                if (selectionMode) {
                    LibrarySelectionHeader(
                        library = LibrarySelection.POSTS,
                        selected = selectedSet,
                        selectable = selectableKeys,
                        onSelectionChange = { selectedKeys = it },
                        onClose = ::clearSelection,
                        onDelete = { pendingDeleteKeys = ArrayList(selectedSet) },
                        deleteEnabled = !state.deleting,
                    )
                } else {
                    LibraryHeader(
                        title = "貼文",
                        options = listOfNotNull(
                            if (postList == PostList.SAVED && selectableKeys.isNotEmpty() && !state.deleting) "選取貼文" to {
                                focus.clearFocus()
                                selectionMode = true
                            } else null,
                            if (postList == PostList.SAVED && !state.importing) "匯入貼文 ZIP" to {
                                pickZip.launch(arrayOf("application/zip", "application/x-zip-compressed"))
                            } else null,
                            "重新掃描" to model::refresh,
                            "選擇備份資料夾" to { pickFolder.launch(state.folder) },
                        ),
                    )
                    PostListPicker(postList) {
                        if (postList != it) {
                            focus.clearFocus()
                            model.semantic.clear()
                            postList = it
                        }
                    }
                    if (postList == PostList.SAVED) {
                        Row(
                            Modifier.widthIn(max = 760.dp).fillMaxWidth().padding(end = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Box(Modifier.weight(1f)) {
                                LibrarySearch(query, "搜尋貼文、媒體文字或備註", onSubmit = {
                                    val locations = buildList {
                                        state.archives.orEmpty().forEach { add(ArchiveLocation.Managed(it.id)) }
                                        library?.archives?.forEach { add(ArchiveLocation.Library(library.treeUri, it)) }
                                    }
                                    model.semantic.submit(
                                        query, locations, state.archives.orEmpty(),
                                        complete = state.archives != null && !state.scanning &&
                                            (state.folder == null || library?.let { !it.unavailable && !it.incomplete } == true),
                                    )
                                    listState.requestScrollToItem(0)
                                }) {
                                    model.semantic.clear()
                                    query = it
                                    listState.requestScrollToItem(0)
                                }
                            }
                            PostFilterButton(filters, ::applyFilters)
                        }
                        ActivePostFilters(filters, ::applyFilters)
                    }
                }
            }
        },
        snackbarHost = { SnackbarHost(messages) },
    ) { padding ->
        Box(Modifier.padding(padding).fillMaxSize(), contentAlignment = Alignment.TopCenter) {
            if (postList != PostList.SAVED) {
                val backups = remember(archiveRows) {
                    archiveRows.mapNotNull { row -> row.sourceUrl?.let { it to row.location } }
                }
                TrackedPostList(postList, model.tracking, backups)
                return@Box
            }
            if (state.archives != null) {
                LazyColumn(
                    state = listState,
                    modifier = Modifier.widthIn(max = 760.dp).fillMaxSize(),
                    contentPadding = PaddingValues(start = 16.dp, top = 12.dp, end = 16.dp, bottom = 24.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    if (library?.unavailable == true) item(key = "library-unavailable") {
                        Text("無法讀取備份資料夾，請重新選擇。", color = MaterialTheme.colorScheme.error)
                    } else if (library?.incomplete == true) item(key = "library-incomplete") {
                        Text("部分檔案內容未能加入搜尋。", color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    if (hasReadOnlyArchives) item(key = "library-read-only") {
                        Text(
                            "部分備份只能閱讀。若需要刪除，請重新選擇具有寫入權限的資料夾。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    items(visibleJobs, key = { "job-${it.id}" }) { job ->
                        PostBackupStatus(job) {
                            scope.launch {
                                try {
                                    if (!PostBackupWorker.retry(context, job)) {
                                        messages.showSnackbar("這則貼文已在備份佇列中")
                                    }
                                } catch (cancelled: CancellationException) {
                                    throw cancelled
                                } catch (_: Exception) {
                                    messages.showSnackbar("無法重新加入貼文備份")
                                }
                            }
                        }
                    }
                    semantic.progress?.let { progress -> item(key = "semantic-progress") { Text(progress) } }
                    if (!loading && !semantic.loading && results.isEmpty() && library?.unavailable != true && library?.incomplete != true) {
                        if (query.isNotBlank() || filters != PostFilters()) item(key = "no-results") { Text("找不到符合搜尋的備份") }
                        else if (visibleJobs.isEmpty()) item(key = "no-archives") {
                            Text("從 Threads、Instagram、X 或 Reddit 分享到 media-dler，即可備份貼文。")
                        }
                    }
                    items(results, key = { it.location.key }) { archive ->
                        val location = archive.location
                        val source = archive.sourceUrl?.takeIf(::isWebLink)
                        val hit = hits?.get(location.key)
                        PostArchiveRow(
                            archive = archive,
                            match = hit?.let { "${it.label} · ${it.snippet}" } ?: archive.passage?.let { "相關段落 · $it" },
                            dateLabel = archive.createdAt.takeIf { it > 0 }?.let { dateFormat.format(Date(it)) },
                            selectionMode = selectionMode,
                            selected = location.key in selectedSet,
                            onOpen = {
                                val intent = location.intent(context)
                                context.startActivity(if (hit == null) intent else PostMarkdownActivity.atMatch(intent, hit))
                            },
                            onPlayVideo = if (location is ArchiveLocation.Managed && archive.videos.isNotEmpty()) ({ index ->
                                scope.launch {
                                    val file = withContext(Dispatchers.IO) {
                                        context.appContainer.postArchives.mediaFile(location.id, archive.videos[index].relativePath)
                                    }
                                    if (file == null) {
                                        messages.showSnackbar("找不到貼文備份的影片")
                                    } else {
                                        previewTitle = "影片 ${index + 1} · ${archive.title}"
                                        previewUri = Uri.fromFile(file)
                                    }
                                }
                            }) else null,
                            onChooseMedia = source?.takeIf { archive.platform != null }?.let { url ->
                                { context.startActivity(ShareReceiverActivity.forLink(context, url)) }
                            },
                            onSelect = if (location.canDelete && !state.deleting) ({ toggleSelection(archive) }) else null,
                            onDelete = if (location.canDelete && !state.deleting) ({
                                pendingDeleteKeys = arrayListOf(location.key)
                            }) else null,
                            onCopySource = source?.let { uri ->
                                {
                                    context.getSystemService<ClipboardManager>()?.setPrimaryClip(
                                        ClipData.newPlainText("原始連結", uri),
                                    )
                                    scope.launch { messages.showSnackbar("已複製原始連結") }
                                    Unit
                                }
                            },
                            onOpenSource = source?.let { uri ->
                                {
                                    try {
                                        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(uri).normalizeScheme()))
                                    } catch (_: ActivityNotFoundException) {
                                        scope.launch { messages.showSnackbar("無法開啟原始網頁") }
                                    }
                                    Unit
                                }
                            },
                            onShareSource = source?.let { uri ->
                                {
                                    val share = Intent(Intent.ACTION_SEND).setType("text/plain")
                                        .putExtra(Intent.EXTRA_TEXT, uri)
                                    context.startActivity(Intent.createChooser(share, "分享原始連結"))
                                }
                            },
                        )
                    }
                }
            }
            if (loading || state.deleting || state.importing || semantic.loading) {
                LinearProgressIndicator(Modifier.widthIn(max = 720.dp).fillMaxWidth())
            }
        }
    }

    SemanticConsent(model.semantic, semantic)
    previewUri?.let { uri ->
        MediaPreviewDialog(uri, previewTitle, isVideo = true, onDismiss = { previewUri = null })
    }
    if (deleteTargets.isNotEmpty()) {
        AlertDialog(
            onDismissRequest = { pendingDeleteKeys = arrayListOf() },
            title = { Text("刪除 ${deleteTargets.size} 則貼文備份？") },
            text = { Text("會一併刪除這些備份的 Markdown、圖片與影片檔案。") },
            dismissButton = {
                TextButton(onClick = { pendingDeleteKeys = arrayListOf() }) { Text("取消") }
            },
            confirmButton = {
                TextButton(onClick = {
                    model.delete(deleteTargets.map { it.location })
                    pendingDeleteKeys = arrayListOf()
                    clearSelection()
                }) { Text("刪除檔案") }
            },
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun PostArchiveRow(
    archive: ArchiveListItem,
    match: String?,
    dateLabel: String?,
    selectionMode: Boolean,
    selected: Boolean,
    onOpen: () -> Unit,
    onPlayVideo: ((Int) -> Unit)?,
    onChooseMedia: (() -> Unit)?,
    onSelect: (() -> Unit)?,
    onDelete: (() -> Unit)?,
    onCopySource: (() -> Unit)?,
    onOpenSource: (() -> Unit)?,
    onShareSource: (() -> Unit)?,
) {
    val options = listOfNotNull(
        onChooseMedia?.let { "選擇媒體／重新備份" to it },
        onCopySource?.let { "複製原始連結" to it },
        onOpenSource?.let { "開啟原始網頁" to it },
        onShareSource?.let { "分享原始連結" to it },
        onSelect?.let { "選取貼文" to it },
        onDelete?.let { "刪除貼文備份" to it },
    )
    val author = archive.author?.takeIf(String::isNotBlank)
    val metadata = listOfNotNull(
        author.takeIf { archive.articleTitle != null },
        archive.platform.takeIf { archive.articleTitle != null || author != null },
        archive.category,
        if (archive.location is ArchiveLocation.Library) "外部" else null,
        dateLabel,
    ).joinToString(" · ")
    val selection = if (selectionMode && onSelect != null) Modifier.semantics { this.selected = selected } else Modifier
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = if (selected) CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer)
        else CardDefaults.cardColors(),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().then(selection).combinedClickable(
                enabled = !selectionMode || onSelect != null,
                onLongClickLabel = if (!selectionMode && onSelect != null) "選取貼文" else null,
                onLongClick = if (!selectionMode) onSelect else null,
                onClick = if (selectionMode) onSelect ?: {} else onOpen,
            ).padding(start = 16.dp, end = if (options.isNotEmpty() && !selectionMode) 4.dp else 16.dp, top = 12.dp, bottom = 12.dp),
        ) {
            if (selectionMode && onSelect != null) {
                Checkbox(checked = selected, onCheckedChange = null, modifier = Modifier.padding(end = 12.dp, top = 3.dp))
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(archive.title, maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleMedium)
                if (metadata.isNotEmpty()) {
                    Text(metadata, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall)
                }
                if (match != null) {
                    Text(
                        match, maxLines = 4, overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.primary,
                    )
                } else if (archive.text.isNotBlank()) {
                    Text(
                        archive.text,
                        maxLines = 5,
                        overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
                archive.note?.let { note ->
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Icon(Icons.AutoMirrored.Outlined.Notes, contentDescription = "我的備註", tint = MaterialTheme.colorScheme.primary)
                        Text(
                            note, maxLines = 2, overflow = TextOverflow.Ellipsis,
                            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.primary,
                        )
                    }
                }
                archive.mediaWarning?.let {
                    Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                }
                if (!selectionMode && onPlayVideo != null) {
                    val count = archive.videos.size
                    var choosing by remember { mutableStateOf(false) }
                    Box {
                        TextButton(onClick = { if (count == 1) onPlayVideo(0) else choosing = true }) {
                            Icon(Icons.Outlined.PlayCircleOutline, contentDescription = null)
                            Text(if (count == 1) "播放影片" else "選擇影片（$count）", Modifier.padding(start = 8.dp))
                        }
                        DropdownMenu(expanded = choosing, onDismissRequest = { choosing = false }) {
                            repeat(count) { index ->
                                DropdownMenuItem(
                                    text = { Text("播放影片 ${index + 1}") },
                                    onClick = {
                                        choosing = false
                                        onPlayVideo(index)
                                    },
                                )
                            }
                        }
                    }
                }
            }
            if (options.isNotEmpty() && !selectionMode) {
                LibraryMenu("這則貼文的選項", options)
            }
        }
    }
}

internal data class ArchiveListItem(
    val location: ArchiveLocation,
    val text: String,
    val author: String?,
    val note: String?,
    val sourceUrl: String?,
    val platform: String?,
    val createdAt: Long,
    val articleTitle: String?,
    val mediaWarning: String?,
    val category: String?,
    val videos: List<PostArchiveMedia> = emptyList(),
    val hasVideo: Boolean? = videos.isNotEmpty(),
    val searchFileName: String? = null,
    val passage: String? = null,
) {
    val title: String get() = articleTitle ?: author?.takeIf(String::isNotBlank) ?: platform ?: "貼文"

    fun matches(terms: List<String>): Boolean =
        matchesSearch(terms, text, articleTitle, author, note, category, sourceUrl, platform, searchFileName)
}

internal fun PostArchive.toListItem(): ArchiveListItem = ArchiveListItem(
    ArchiveLocation.Managed(id), text, author, note, sourceUrl,
    SocialPostPlatform.fromUrl(sourceUrl)?.label, createdAt, article?.title, mediaWarning, category,
    videos = media.filter(PostArchiveMedia::isVideo),
)

internal fun IndexedPostArchive.toListItem(treeUri: Uri, status: ExternalPostStatus?): ArchiveListItem? {
    if (status == ExternalPostStatus.MANAGED_COPY) return null
    return ArchiveListItem(
        ArchiveLocation.Library(treeUri, this), text, author, note, sourceUrl,
        sourceUrl?.let { SocialPostPlatform.fromUrl(it)?.label }, modifiedAt, articleTitle, mediaWarning, category,
        hasVideo = status?.let { it == ExternalPostStatus.WITH_VIDEO }, searchFileName = title,
    )
}

@Composable
private fun PostBackupStatus(job: WorkInfo, onRetry: () -> Unit) {
    val failed = job.state == WorkInfo.State.FAILED
    val details = if (failed) job.outputData else job.progress
    val platform = details.getString(PostBackupWorker.PLATFORM)?.let { "$it " }.orEmpty()
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            when (job.state) {
                WorkInfo.State.FAILED -> {
                    val title = if (details.getString(PostBackupWorker.ARCHIVE_ID) != null) {
                        "已存於 App，無法寫入備份資料夾"
                    } else "${platform}貼文備份失敗"
                    Text(title, style = MaterialTheme.typography.titleMedium)
                    val url = details.getString(PostBackupWorker.URL)
                    if (url != null) {
                        Text(url, maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall)
                    }
                    details.getString(PostBackupWorker.FAILURE)?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                    if (url != null) {
                        TextButton(onClick = onRetry) { Text("重試") }
                    }
                }
                WorkInfo.State.RUNNING -> {
                    val title = if (details.getBoolean(PostBackupWorker.PUBLISHING, false)) {
                        "正在寫入備份資料夾"
                    } else "正在備份 ${platform}貼文"
                    Text(title, style = MaterialTheme.typography.titleMedium)
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                }
                else -> Text("貼文備份等待中", style = MaterialTheme.typography.titleMedium)
            }
        }
    }
}
