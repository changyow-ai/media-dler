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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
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
import androidx.compose.material3.RadioButton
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
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.getSystemService
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.work.WorkInfo
import com.changyow.mediadler.PostMarkdownActivity
import com.changyow.mediadler.ShareReceiverActivity
import com.changyow.mediadler.appContainer
import com.changyow.mediadler.data.post.IndexedPostArchive
import com.changyow.mediadler.data.post.PostArchive
import com.changyow.mediadler.data.post.PostArchiveMedia
import com.changyow.mediadler.data.post.PostBackupLocation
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
    val messages = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    val focus = LocalFocusManager.current
    LaunchedEffect(model) {
        model.messages.collect { messages.showSnackbar(it) }
    }

    var query by rememberSaveable { mutableStateOf("") }
    var previewUri by rememberSaveable { mutableStateOf<Uri?>(null) }
    var previewTitle by rememberSaveable { mutableStateOf("") }
    var selectionMode by rememberSaveable { mutableStateOf(false) }
    var selectedKeys by rememberSaveable { mutableStateOf(arrayListOf<String>()) }
    var pendingDeleteKeys by rememberSaveable { mutableStateOf(arrayListOf<String>()) }
    var removal by rememberSaveable { mutableStateOf(ArchiveRemoval.ALL) }
    val listState = rememberLazyListState()
    val dateFormat = remember { DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT) }
    val pickFolder = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) model.selectFolder(uri)
    }
    val library = state.libraryIndex?.takeIf { it.treeUri == state.folder }
    val archiveRows = remember(state.archives, state.locations, library) {
        val managed = state.archives.orEmpty()
        val tracked = managed.mapTo(mutableSetOf(), PostArchive::id)
        val external = state.locations.mapNotNull { (id, location) ->
            val document = location.external ?: return@mapNotNull null
            if (!tracked.add(id)) return@mapNotNull null
            document.toListItem(ArchiveLocation.Published(id, location.path, document.canDelete))
        }
        val indexed = library?.let { index ->
            index.archives.filterNot { it.managedId in tracked }.map { it.toListItem(ArchiveLocation.Library(index.treeUri, it)) }
        }.orEmpty()
        (managed.map { it.toListItem(state.locations[it.id]) } + external + indexed)
            .sortedWith(compareByDescending(ArchiveListItem::createdAt).thenBy { it.location.key })
    }
    val visibleJobs = remember(state.jobs, state.archives) {
        val managedIds = state.archives?.map(PostArchive::id)?.toSet()
        state.jobs.filter { job ->
            !job.state.isFinished || job.state == WorkInfo.State.FAILED &&
                (managedIds == null || job.outputData.getString(PostBackupWorker.ARCHIVE_ID)?.let(managedIds::contains) != false)
        }
    }
    val searchTerms = remember(query) { searchTerms(query) }
    val visibleArchives = remember(archiveRows, searchTerms) {
        if (searchTerms.isEmpty()) archiveRows else archiveRows.filter { it.matches(searchTerms) }
    }
    val selectableKeys = remember(visibleArchives, visibleJobs) {
        val active = visibleJobs.filterNot { it.state.isFinished }
        visibleArchives.mapNotNull { archive ->
            val location = archive.location
            val busy = location is ArchiveLocation.Tracked && active.any {
                it.id.toString() == location.id || "${PostBackupWorker.ARCHIVE_ID}:${location.id}" in it.tags
            }
            location.key.takeIf { location.canDelete && !busy }
        }.toSet()
    }
    val selectedSet = remember(selectedKeys, selectableKeys) { selectedKeys.intersect(selectableKeys) }
    val pendingDeleteSet = remember(pendingDeleteKeys) { pendingDeleteKeys.toHashSet() }
    val deleteTargets = remember(visibleArchives, pendingDeleteSet, selectableKeys) {
        visibleArchives.filter { it.location.key in selectableKeys && it.location.key in pendingDeleteSet }
    }
    val loading = state.archives == null || state.scanning || state.folder != null && library == null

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
                        onDelete = {
                            pendingDeleteKeys = ArrayList(selectedSet)
                            removal = if (visibleArchives.any { it.location.key in selectedSet && it.location.canRemoveLocal }) {
                                ArchiveRemoval.LOCAL
                            } else ArchiveRemoval.ALL
                        },
                        deleteEnabled = !state.deleting,
                    )
                } else {
                    LibraryHeader(
                        title = "貼文",
                        options = listOfNotNull(
                            if (selectableKeys.isNotEmpty() && !state.deleting) "選取貼文" to {
                                focus.clearFocus()
                                selectionMode = true
                            } else null,
                            "重新掃描" to model::refresh,
                            "選擇外部掃描資料夾" to { pickFolder.launch(state.folder) },
                        ),
                    )
                    LibrarySearch(query, "搜尋貼文、作者或備註") {
                        query = it
                        listState.requestScrollToItem(0)
                    }
                }
            }
        },
        snackbarHost = { SnackbarHost(messages) },
    ) { padding ->
        Box(Modifier.padding(padding).fillMaxSize(), contentAlignment = Alignment.TopCenter) {
            if (state.archives != null) {
                LazyColumn(
                    state = listState,
                    modifier = Modifier.widthIn(max = 760.dp).fillMaxSize(),
                    contentPadding = PaddingValues(start = 16.dp, top = 12.dp, end = 16.dp, bottom = 24.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    item(key = "locations") {
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            state.writeLocation?.let { Text("新備份寫入　$it", style = MaterialTheme.typography.bodyMedium) }
                            Text("外部掃描　${state.folder?.lastPathSegment ?: "未選擇"}",
                                style = MaterialTheme.typography.bodyMedium)
                        }
                    }
                    if (library?.unavailable == true) item(key = "library-unavailable") {
                        Text("無法讀取外部掃描資料夾，請重新選擇。", color = MaterialTheme.colorScheme.error)
                    } else if (library?.incomplete == true) item(key = "library-incomplete") {
                        Text("部分檔案內容未能加入搜尋。", color = MaterialTheme.colorScheme.onSurfaceVariant)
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
                    if (!loading && visibleArchives.isEmpty() && library?.unavailable != true && library?.incomplete != true) {
                        if (searchTerms.isNotEmpty()) item(key = "no-results") { Text("找不到符合搜尋的備份") }
                        else if (visibleJobs.isEmpty()) item(key = "no-archives") {
                            Text("從 Threads、Instagram、X 或 Reddit 分享到 media-dler，即可備份貼文。")
                        }
                    }
                    items(visibleArchives, key = { it.location.key }) { archive ->
                        val location = archive.location
                        val source = archive.sourceUrl?.takeIf(::isWebLink)
                        val editable = location.key in selectableKeys && !state.deleting
                        PostArchiveRow(
                            archive = archive,
                            dateLabel = archive.createdAt.takeIf { it > 0 }?.let { dateFormat.format(Date(it)) },
                            selectionMode = selectionMode,
                            selected = location.key in selectedSet,
                            onOpen = {
                                val intent = when (location) {
                                    is ArchiveLocation.Managed -> PostMarkdownActivity.intent(context, location.id)
                                    is ArchiveLocation.Published -> PostMarkdownActivity.publishedIntent(context, location.id)
                                    is ArchiveLocation.Library -> PostMarkdownActivity.documentIntent(
                                        context, location.treeUri, location.document.parentUri, location.document.markdownUri,
                                    )
                                }
                                context.startActivity(intent)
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
                            onRepair = if (editable && location is ArchiveLocation.Managed && location.archive.canRepair) ({
                                model.repair(location.archive)
                            }) else null,
                            onSelect = if (editable) ({ toggleSelection(archive) }) else null,
                            onDelete = if (editable) ({ action ->
                                removal = action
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
            if (loading || state.deleting) {
                LinearProgressIndicator(Modifier.widthIn(max = 720.dp).fillMaxWidth())
            }
        }
    }

    previewUri?.let { uri ->
        MediaPreviewDialog(uri, previewTitle, isVideo = true, onDismiss = { previewUri = null })
    }
    if (deleteTargets.isNotEmpty()) {
        ArchiveRemovalDialog(
            deleteTargets, removal, selectionMode,
            onScopeChange = { removal = it },
            onDismiss = { pendingDeleteKeys = arrayListOf() },
            onConfirm = { locations ->
                model.delete(locations, removal)
                pendingDeleteKeys = arrayListOf()
                clearSelection()
            },
        )
    }
}

@Composable
private fun ArchiveRemovalDialog(
    rows: List<ArchiveListItem>,
    scope: ArchiveRemoval,
    selectionMode: Boolean,
    onScopeChange: (ArchiveRemoval) -> Unit,
    onDismiss: () -> Unit,
    onConfirm: (List<ArchiveLocation>) -> Unit,
) {
    val locations = rows.map(ArchiveListItem::location)
    val local = locations.filterIsInstance<ArchiveLocation.Managed>().filter(ArchiveLocation::canRemoveLocal)
    val targets = if (scope == ArchiveRemoval.LOCAL) local else locations
    val paths = targets.mapNotNull(ArchiveLocation::path).groupingBy { it }.eachCount()
    val appCount = targets.count { it is ArchiveLocation.Managed }
    val chooseScope = selectionMode && local.isNotEmpty()
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (chooseScope) "已選取 ${rows.size} 則備份" else "${scope.label}？") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                rows.singleOrNull()?.let { Text(it.title, style = MaterialTheme.typography.titleMedium) }
                if (chooseScope) {
                    Column(Modifier.selectableGroup()) {
                        ArchiveRemoval.entries.forEach { action ->
                            Row(
                                Modifier.fillMaxWidth().selectable(
                                    selected = action == scope, onClick = { onScopeChange(action) }, role = Role.RadioButton,
                                ).padding(vertical = 12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                RadioButton(selected = action == scope, onClick = null)
                                Text(action.label)
                            }
                        }
                    }
                }
                if (scope == ArchiveRemoval.LOCAL) {
                    Text("只移除 App 內的 $appCount 則副本。外部 Markdown、圖片與影片都會保留。")
                    val repairable = local.count { it.archive.canRepair }
                    if (repairable > 0) {
                        Text("其中 $repairable 則仍有缺件，移除後將無法補齊。", color = MaterialTheme.colorScheme.error)
                    }
                    if (local.size < rows.size) Text("另 ${rows.size - local.size} 則沒有可安全移除的副本，維持原狀。")
                } else {
                    Text("將永久刪除所選備份的 Markdown、圖片與影片。", color = MaterialTheme.colorScheme.error)
                    Text("App 內 $appCount 則，外部 ${paths.values.sum()} 則")
                }
                paths.forEach { (path, count) -> Text("$path（$count 則）") }
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
        confirmButton = {
            TextButton(onClick = { onConfirm(targets) }, enabled = targets.isNotEmpty()) {
                Text(scope.label, color = MaterialTheme.colorScheme.error)
            }
        },
    )
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun PostArchiveRow(
    archive: ArchiveListItem,
    dateLabel: String?,
    selectionMode: Boolean,
    selected: Boolean,
    onOpen: () -> Unit,
    onPlayVideo: ((Int) -> Unit)?,
    onChooseMedia: (() -> Unit)?,
    onRepair: (() -> Unit)?,
    onSelect: (() -> Unit)?,
    onDelete: ((ArchiveRemoval) -> Unit)?,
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
        onDelete?.takeIf { archive.location.canRemoveLocal }?.let { ArchiveRemoval.LOCAL.label to { it(ArchiveRemoval.LOCAL) } },
        onDelete?.let { ArchiveRemoval.ALL.label to { it(ArchiveRemoval.ALL) } },
    )
    val author = archive.author?.takeIf(String::isNotBlank)
    val metadata = listOfNotNull(
        author.takeIf { archive.articleTitle != null },
        archive.platform.takeIf { archive.articleTitle != null || author != null },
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
                Text(
                    archive.storageLabel,
                    maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (archive.text.isNotBlank()) {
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
                    Text(it, style = MaterialTheme.typography.bodySmall)
                }
                if (!selectionMode && onRepair != null) {
                    TextButton(onClick = onRepair) { Text("補齊缺件") }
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

private data class ArchiveListItem(
    val location: ArchiveLocation,
    val text: String,
    val author: String?,
    val note: String?,
    val sourceUrl: String?,
    val platform: String?,
    val createdAt: Long,
    val articleTitle: String?,
    val mediaWarning: String?,
    val videos: List<PostArchiveMedia> = emptyList(),
    val searchFileName: String? = null,
) {
    val title: String get() = articleTitle ?: author?.takeIf(String::isNotBlank) ?: platform ?: "貼文"
    val storageLabel: String get() = when (location) {
        is ArchiveLocation.Managed -> when {
            location.backup == null -> "僅存於 App"
            location.backup.published -> "App 內及 ${location.backup.path}"
            else -> "App 內 · 外部寫入未完成　${location.backup.path}"
        }
        else -> if (location.canDelete) "僅外部　${location.path}" else "外部唯讀　${location.path}"
    }

    fun matches(terms: List<String>): Boolean =
        matchesSearch(terms, text, articleTitle, author, note, sourceUrl, platform, searchFileName)
}

private fun PostArchive.toListItem(backup: PostBackupLocation?): ArchiveListItem = ArchiveListItem(
    ArchiveLocation.Managed(this, backup), text, author, note, sourceUrl,
    SocialPostPlatform.fromUrl(sourceUrl)?.label, createdAt, article?.title, mediaWarning,
    videos = media.filter(PostArchiveMedia::isVideo),
)

private fun IndexedPostArchive.toListItem(location: ArchiveLocation): ArchiveListItem = ArchiveListItem(
    location, text, author, note, sourceUrl,
    sourceUrl?.let { SocialPostPlatform.fromUrl(it)?.label }, modifiedAt, articleTitle, mediaWarning, searchFileName = title,
)

@Composable
private fun PostBackupStatus(job: WorkInfo, onRetry: () -> Unit) {
    val failed = job.state == WorkInfo.State.FAILED
    val details = if (failed) job.outputData else job.progress
    val platform = details.getString(PostBackupWorker.PLATFORM)?.let { "$it " }.orEmpty()
    val repairing = details.getBoolean(PostBackupWorker.REPAIR, false)
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            when (job.state) {
                WorkInfo.State.FAILED -> {
                    val title = when {
                        repairing -> "${platform}貼文補件失敗"
                        details.getString(PostBackupWorker.ARCHIVE_ID) != null -> "已存於 App，無法寫入外部備份"
                        else -> "${platform}貼文備份失敗"
                    }
                    Text(title, style = MaterialTheme.typography.titleMedium)
                    val url = details.getString(PostBackupWorker.URL)
                    if (url != null) {
                        Text(url, maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall)
                    }
                    details.getString(PostBackupWorker.FAILURE)?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                    if (url != null) {
                        TextButton(onClick = onRetry) { Text(if (repairing) "重試補件" else "重試") }
                    }
                }
                WorkInfo.State.RUNNING -> {
                    val title = when {
                        repairing -> "正在補齊 ${platform}貼文缺件"
                        details.getBoolean(PostBackupWorker.PUBLISHING, false) -> "正在寫入外部備份"
                        else -> "正在備份 ${platform}貼文"
                    }
                    Text(title, style = MaterialTheme.typography.titleMedium)
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                }
                else -> Text("貼文備份等待中", style = MaterialTheme.typography.titleMedium)
            }
        }
    }
}
