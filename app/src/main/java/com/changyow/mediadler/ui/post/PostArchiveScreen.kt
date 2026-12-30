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
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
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
import androidx.compose.material3.FilterChip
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
import androidx.compose.runtime.rememberUpdatedState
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
import com.changyow.mediadler.data.post.PostArchive
import com.changyow.mediadler.data.post.PostArchiveMedia
import com.changyow.mediadler.data.post.PostBackupLocation
import com.changyow.mediadler.data.post.PostLabels
import com.changyow.mediadler.data.post.PostMediaHit
import com.changyow.mediadler.data.post.SocialPostPlatform
import com.changyow.mediadler.data.post.isNote
import com.changyow.mediadler.data.post.isSeparate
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
    val transferState by model.transfer.state.collectAsStateWithLifecycle()
    val canModify = transferState == LibraryTransferState.Idle && !state.deleting && state.labelProgress == null
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { model.checkLibraryAccess() }
    val messages = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    val focus = LocalFocusManager.current
    LaunchedEffect(model) {
        model.messages.collect { messages.showSnackbar(it) }
    }

    var query by rememberSaveable { mutableStateOf("") }
    var filters by rememberSaveable { mutableStateOf(PostFilters()) }
    var askLibrary by remember { mutableStateOf(false) }
    var confirmLabels by rememberSaveable { mutableStateOf(false) }
    var export by rememberSaveable { mutableStateOf<LibraryExport?>(null) }
    var postList by rememberSaveable { mutableStateOf(PostList.SAVED) }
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
    val pickZip = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) model.transfer.open(uri)
    }
    val library = state.libraryIndex?.takeIf { it.treeUri == state.folder }
    val archivesReady = state.archives != null && !state.scanning && !state.indexing && (state.folder == null || library != null)
    val archiveRows = remember(state.archives, state.locations, library, state.externalStatus) {
        val separate = state.separateCopies
        val managed = state.archives.orEmpty().map { archive ->
            archive.toListItem(state.locations[archive.id]?.takeUnless { it.isSeparate(archive.id, separate) })
        }
        val external = externalLocations(state.locations, library).mapNotNull {
            it.toListItem(state.externalStatus[it.document.markdownUri])
        }
        (managed + external)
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
                    .map { hit ->
                        remaining.getValue(hit.key).copy(passage = hit.passageHit())
                    }
            }
        }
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
    val results by rememberUpdatedState(visibleArchives)
    val selectedSet = remember(selectedKeys, selectableKeys) { selectedKeys.intersect(selectableKeys) }
    val pendingDeleteSet = remember(pendingDeleteKeys) { pendingDeleteKeys.toHashSet() }
    val deleteTargets = remember(visibleArchives, pendingDeleteSet, selectableKeys) {
        visibleArchives.filter { it.location.key in selectableKeys && it.location.key in pendingDeleteSet }
    }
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
                        onDelete = {
                            pendingDeleteKeys = ArrayList(selectedSet)
                            removal = if (visibleArchives.any { it.location.key in selectedSet && it.location.canRemoveLocal }) {
                                ArchiveRemoval.LOCAL
                            } else ArchiveRemoval.ALL
                        },
                        enabled = canModify,
                    )
                } else {
                    val savedActions = postList == PostList.SAVED && canModify
                    LibraryHeader(
                        title = "貼文",
                        options = listOfNotNull(
                            if (savedActions && archivesReady && archiveRows.isNotEmpty()) "向收藏庫提問" to {
                                focus.clearFocus()
                                askLibrary = true
                            } else null,
                            if (savedActions && selectableKeys.isNotEmpty()) "選取貼文" to {
                                focus.clearFocus()
                                selectionMode = true
                            } else null,
                            if (savedActions) "匯入貼文 ZIP" to {
                                pickZip.launch(arrayOf("application/zip", "application/x-zip-compressed"))
                            } else null,
                            if (savedActions) "匯出整庫 ZIP" to {
                                focus.clearFocus()
                                export = LibraryExport()
                            } else null,
                            if (savedActions) "批次補標" to {
                                focus.clearFocus()
                                confirmLabels = true
                            } else null,
                            "重新掃描" to model::refresh,
                            "選擇外部掃描資料夾" to { pickFolder.launch(state.folder) },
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
                                    model.semantic.submit(
                                        query, archiveRows.map(ArchiveListItem::location), state.archives.orEmpty(),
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
                state.labelProgress?.let { (done, total) ->
                    Row(
                        Modifier.widthIn(max = 760.dp).fillMaxWidth().padding(horizontal = 16.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text("補標中　$done / $total", Modifier.weight(1f))
                        TextButton(onClick = { model.cancelLabels() }) { Text("取消補標") }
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
                        val editable = location.key in selectableKeys && canModify
                        val hit = hits?.get(location.key) ?: archive.passage
                        PostArchiveRow(
                            archive = archive,
                            match = hit,
                            dateLabel = archive.createdAt.takeIf { it > 0 }?.let { dateFormat.format(Date(it)) },
                            selectionMode = selectionMode,
                            selected = location.key in selectedSet,
                            activeTag = filters.tag,
                            onTagChange = {
                                focus.clearFocus()
                                applyFilters(filters.copy(tag = it))
                            },
                            onOpen = {
                                val intent = location.intent(context)
                                context.startActivity(PostMarkdownActivity.atMatch(intent, hit, searchTerms))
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
                            onRepair = if (editable && archive.repairable != null) ({
                                model.repair(archive.repairable)
                            }) else null,
                            onSelect = if (editable) ({ toggleSelection(archive) }) else null,
                            onExport = if (canModify) ({
                                focus.clearFocus()
                                export = LibraryExport(location.key)
                            }) else null,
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
            if (loading || state.deleting || semantic.loading) {
                LinearProgressIndicator(Modifier.widthIn(max = 720.dp).fillMaxWidth())
            }
        }
    }

    SemanticConsent(semantic) { model.semantic.clear() }
    PostLibraryTransferDialog(model.transfer, transferState)
    export?.let { request ->
        PostLibraryExportDialog(request, if (archivesReady) archiveRows else null, model.transfer) { export = null }
    }
    if (askLibrary) {
        LibraryQuestionDialog(archiveRows, state.archives.orEmpty(), model.semantic) { askLibrary = false }
    }
    if (confirmLabels) {
        BatchLabelDialog(
            count = if (archivesReady && canModify) archiveRows.count { it.labels.needsLabels } else null,
            onDismiss = { confirmLabels = false },
            onConfirm = {
                confirmLabels = false
                model.fillLabels(archiveRows)
            },
        )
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
private fun BatchLabelDialog(count: Int?, onDismiss: () -> Unit, onConfirm: () -> Unit) {
    val settings by LocalContext.current.appContainer.settingsRepository.settings.collectAsStateWithLifecycle(initialValue = null)
    val selected = settings ?: return
    val profile = selected.postProfile
    val canStart = count != null && count > 0 && profile != null
    val message = when {
        count == null -> "正在確認待補標的收藏…"
        count == 0 -> "目前沒有需要補標的收藏。"
        profile == null -> "全部收藏中有 $count 則待補標。請在「設定 → API 管理 → 貼文整理」選擇 OpenAI 金鑰與文字模型。"
        else -> "全部收藏中有 $count 則待補標。只補缺少的短標題與標籤，保留手動編輯的欄位。\n\n" +
            "逐篇只傳送貼文正文、引用文章文字與既有標籤名稱到 ${profile.name}，使用 ${selected.postAi.model}，可能產生費用。"
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("批次補標") },
        text = { Text(message, Modifier.verticalScroll(rememberScrollState())) },
        confirmButton = {
            if (canStart) TextButton(onClick = onConfirm) { Text("開始補標") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(if (canStart) "取消" else "關閉") }
        },
    )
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
    val appOnly = scope == ArchiveRemoval.ALL && targets.all(ArchiveLocation::appOnly)
    val label = if (appOnly) "刪除貼文備份" else scope.label
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (chooseScope) "已選取 ${rows.size} 則備份" else "$label？") },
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
                    val repairable = rows.count { it.location.canRemoveLocal && it.repairable != null }
                    if (repairable > 0) {
                        Text("其中 $repairable 則仍有缺件，移除後將無法補齊。", color = MaterialTheme.colorScheme.error)
                    }
                    if (local.size < rows.size) Text("另 ${rows.size - local.size} 則沒有可安全移除的副本，維持原狀。")
                } else if (appOnly) {
                    Text("將永久刪除 App 內的 $appCount 則備份。外部檔案會保留。", color = MaterialTheme.colorScheme.error)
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
                Text(if (appOnly) "刪除檔案" else scope.label, color = MaterialTheme.colorScheme.error)
            }
        },
    )
}

@OptIn(ExperimentalFoundationApi::class, ExperimentalLayoutApi::class)
@Composable
private fun PostArchiveRow(
    archive: ArchiveListItem,
    match: PostMediaHit?,
    dateLabel: String?,
    selectionMode: Boolean,
    selected: Boolean,
    activeTag: String?,
    onTagChange: (String?) -> Unit,
    onOpen: () -> Unit,
    onPlayVideo: ((Int) -> Unit)?,
    onChooseMedia: (() -> Unit)?,
    onRepair: (() -> Unit)?,
    onSelect: (() -> Unit)?,
    onExport: (() -> Unit)?,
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
        onExport?.let { "匯出貼文 ZIP" to it },
        onSelect?.let { "選取貼文" to it },
        onDelete?.takeIf { archive.location.canRemoveLocal }?.let { ArchiveRemoval.LOCAL.label to { it(ArchiveRemoval.LOCAL) } },
        onDelete?.let {
            val label = if (archive.location.appOnly) "刪除貼文備份" else ArchiveRemoval.ALL.label
            label to { it(ArchiveRemoval.ALL) }
        },
    )
    val author = archive.author?.takeIf(String::isNotBlank)
    val titled = archive.labels.shortTitle != null || archive.articleTitle != null
    val metadata = listOfNotNull(
        author.takeIf { titled },
        archive.platform.takeIf { titled || author != null },
        archive.category,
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
                if (match != null) {
                    Text(
                        "${match.label} · ${match.snippet}", maxLines = 4, overflow = TextOverflow.Ellipsis,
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
                if (!selectionMode && archive.labels.tags.isNotEmpty()) {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        for (tag in archive.labels.tags) {
                            FilterChip(
                                selected = activeTag == tag,
                                onClick = { onTagChange(if (activeTag == tag) null else tag) },
                                label = { Text("#$tag") },
                            )
                        }
                    }
                }
                if (archive.note != null && match?.isNote != true) {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Icon(Icons.AutoMirrored.Outlined.Notes, contentDescription = "我的備註", tint = MaterialTheme.colorScheme.primary)
                        Text(
                            archive.note, maxLines = 2, overflow = TextOverflow.Ellipsis,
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
    val passage: PostMediaHit? = null,
    val repairable: PostArchive? = null,
    val labels: PostLabels = PostLabels(),
) {
    val title: String get() = labels.shortTitle ?: articleTitle ?: author?.takeIf(String::isNotBlank) ?: platform ?: "貼文"
    val storageLabel: String get() = when (location) {
        is ArchiveLocation.Managed -> when {
            location.backup == null -> "僅存於 App"
            location.backup.published -> "App 內及 ${location.backup.path}"
            else -> "App 內 · 外部寫入未完成　${location.backup.path}"
        }
        else -> if (location.canDelete) "僅外部　${location.path}" else "外部唯讀　${location.path}"
    }

    fun matches(terms: List<String>): Boolean =
        matchesSearch(
            terms, text, articleTitle, author, note, category, sourceUrl, platform, searchFileName,
            labels.shortTitle, *labels.tags.toTypedArray(),
        )
}

internal fun PostArchive.toListItem(backup: PostBackupLocation? = null): ArchiveListItem = ArchiveListItem(
    ArchiveLocation.Managed(id, backup), text, author, note, sourceUrl,
    SocialPostPlatform.fromUrl(sourceUrl)?.label, createdAt, article?.title, mediaWarning, category,
    videos = media.filter(PostArchiveMedia::isVideo),
    repairable = takeIf { canRepair },
    labels = labels,
)

internal fun ArchiveLocation.External.toListItem(status: ExternalPostStatus?): ArchiveListItem? {
    if (status == ExternalPostStatus.MANAGED_COPY) return null
    val location = this
    return with(document) {
        ArchiveListItem(
            location, text, author, note, sourceUrl,
            sourceUrl?.let { SocialPostPlatform.fromUrl(it)?.label }, modifiedAt, articleTitle, mediaWarning, category,
            hasVideo = status?.let { it == ExternalPostStatus.WITH_VIDEO }, searchFileName = title,
            labels = labels,
        )
    }
}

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
