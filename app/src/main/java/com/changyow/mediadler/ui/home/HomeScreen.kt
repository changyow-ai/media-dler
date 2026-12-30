package com.changyow.mediadler.ui.home

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.text.format.DateUtils
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.AudioFile
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.VideoFile
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.getSystemService
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import coil.compose.AsyncImage
import com.changyow.mediadler.ShareReceiverActivity
import com.changyow.mediadler.TaskTranscribeActivity
import com.changyow.mediadler.appContainer
import com.changyow.mediadler.core.extract.PlaybackPage
import com.changyow.mediadler.core.extract.SpecialSources
import com.changyow.mediadler.core.model.DownloadStatus
import com.changyow.mediadler.core.model.DownloadTask
import com.changyow.mediadler.core.model.EpisodeMetadata
import com.changyow.mediadler.core.model.ItemInterruption
import com.changyow.mediadler.core.model.SourceKind
import com.changyow.mediadler.core.model.isActive
import com.changyow.mediadler.core.model.isTerminal
import com.changyow.mediadler.data.history.DownloadHistoryFiles
import com.changyow.mediadler.data.post.SocialPostPlatform
import com.changyow.mediadler.download.DownloadNowResult
import com.changyow.mediadler.download.DownloadService
import com.changyow.mediadler.ui.common.LibraryHeader
import com.changyow.mediadler.ui.common.LibrarySearch
import com.changyow.mediadler.ui.common.LibrarySelection
import com.changyow.mediadler.ui.common.LibrarySelectionHeader
import com.changyow.mediadler.ui.common.MediaPreviewDialog
import com.changyow.mediadler.ui.common.matchesSearch
import com.changyow.mediadler.ui.common.searchTerms
import com.changyow.mediadler.ui.picker.PlaybackVerification
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import java.io.File

private enum class DownloadFilter(val label: String) {
    ALL("所有狀態"), ACTIVE("進行中"), PAUSED("已暫停"), COMPLETED("已完成"), FAILED("失敗"), CANCELED("已取消");

    fun includes(task: DownloadTask): Boolean = when (this) {
        ALL -> true
        ACTIVE -> !task.status.isTerminal && task.status != DownloadStatus.PAUSED
        PAUSED -> task.status == DownloadStatus.PAUSED
        CANCELED -> task.status == DownloadStatus.CANCELED
        COMPLETED -> task.status == DownloadStatus.COMPLETED
        FAILED -> task.status == DownloadStatus.FAILED
    }
}

@Composable
internal fun HomeScreen() {
    val context = LocalContext.current
    val container = remember { context.appContainer }
    val viewModel: HomeViewModel = viewModel(
        factory = viewModelFactory {
            initializer {
                HomeViewModel(container.downloadQueue, container.historyStore, container.previewStore,
                    DownloadHistoryFiles(context.applicationContext))
            }
        },
    )
    val tasks by viewModel.tasks.collectAsStateWithLifecycle()
    val retryableFailedCount by viewModel.retryableFailedCount.collectAsStateWithLifecycle()
    var query by rememberSaveable { mutableStateOf("") }
    var content by rememberSaveable { mutableStateOf(DownloadContent.ALL) }
    var filter by rememberSaveable(content) { mutableStateOf(DownloadFilter.ALL) }
    var editingId by rememberSaveable { mutableStateOf<String?>(null) }
    var verifyingId by rememberSaveable { mutableStateOf<String?>(null) }
    var previewId by rememberSaveable { mutableStateOf<String?>(null) }
    var selecting by rememberSaveable(content, filter) { mutableStateOf(false) }
    var selected by rememberSaveable(content, filter) { mutableStateOf(arrayListOf<String>()) }
    var pendingDeletion by rememberSaveable { mutableStateOf<ArrayList<String>?>(null) }
    var deleting by remember { mutableStateOf(false) }
    var confirmClear by rememberSaveable { mutableStateOf(false) }
    val listState = rememberLazyListState()
    val scope = rememberCoroutineScope()
    val pending = scheduledHomeTasks(tasks)
    var pendingCommands by remember { mutableStateOf<Map<String, HomeTaskCommand>>(emptyMap()) }

    fun submitTaskCommand(task: DownloadTask, command: HomeTaskCommand) {
        if (task.id in pendingCommands) return
        android.util.Log.i("DownloadAction", "UI command=$command id=${task.id} time=${System.currentTimeMillis()} nano=${System.nanoTime()}")
        pendingCommands = pendingCommands + (task.id to command)
        scope.launch {
            try {
                when (command) {
                    HomeTaskCommand.SKIP_AD_ANALYSIS -> {
                        if (!container.downloadRunner.skipAdAnalysis(task.id)) {
                            Toast.makeText(context, "廣告分析可能已結束，目前無法略過", Toast.LENGTH_SHORT).show()
                        }
                    }
                    HomeTaskCommand.PAUSE -> {
                        if (!container.downloadRunner.pauseTask(task.id)) {
                            Toast.makeText(context, "目前無法暫停此項目", Toast.LENGTH_SHORT).show()
                        }
                    }
                    HomeTaskCommand.RESUME -> {
                        if (container.downloadRunner.resumeTask(task.id)) DownloadService.start(context)
                        else Toast.makeText(context, "目前無法繼續此項目", Toast.LENGTH_SHORT).show()
                    }
                    HomeTaskCommand.DOWNLOAD_NOW -> {
                        val result = container.downloadRunner.downloadNow(task.id)
                        if (result != DownloadNowResult.REJECTED) DownloadService.start(context)
                        val message = when (result) {
                            DownloadNowResult.READY -> "已安排立即下載"
                            DownloadNowResult.PREEMPTING -> "正在切換下載"
                            DownloadNowResult.AFTER_PROCESSING -> "目前檔案處理／儲存完成後開始下載"
                            DownloadNowResult.REJECTED -> "目前無法立即下載此項目"
                        }
                        Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                Toast.makeText(context, "操作未完成，請重試", Toast.LENGTH_SHORT).show()
            } finally {
                pendingCommands = pendingCommands - task.id
            }
        }
    }
    val terms = remember(query) { searchTerms(query) }
    val contentTasks = remember(content, terms, tasks) {
        tasks.filter { task ->
            content.includes(task) && (terms.isEmpty() || matchesSearch(
                terms, task.title, task.originalTitle, task.seriesTitle, task.sourceUrl, task.pageUrl, task.formatLabel,
            ))
        }
    }
    val visibleTasks = contentTasks.filter(filter::includes)
    val selectableIds = visibleTasks.filter(DownloadTask::hasDownloadedFile).map(DownloadTask::id)
    val pause = tasks.firstNotNullOfOrNull { it.queuePause }

    fun clearSelection() {
        selecting = false
        selected = arrayListOf()
    }

    fun toggleSelected(id: String) {
        if (deleting) return
        selecting = true
        selected = ArrayList(if (id in selected) selected - id else selected + id)
    }

    fun openTask(task: DownloadTask) {
        if (!task.hasDownloadedFile) return
        if (task.contentType == DownloadContent.IMAGE || task.contentType == DownloadContent.VIDEO) previewId = task.id
        else openFile(context, task)
    }

    LaunchedEffect(tasks) {
        if (tasks.isNotEmpty()) selected = ArrayList(selected.filter { id -> tasks.any { it.id == id && it.hasDownloadedFile } })
    }
    BackHandler(enabled = selecting && !deleting) { clearSelection() }

    Scaffold(
        topBar = {
            Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.TopCenter) {
                if (selecting) {
                    LibrarySelectionHeader(
                        library = LibrarySelection.DOWNLOADS,
                        selected = selected,
                        selectable = selectableIds,
                        onSelectionChange = { selected = it },
                        onClose = ::clearSelection,
                        onDelete = { pendingDeletion = ArrayList(selected) },
                        enabled = !deleting,
                    )
                } else {
                    Column(Modifier.widthIn(max = 760.dp).fillMaxWidth()) {
                        LibraryHeader("下載", buildList {
                            if (selectableIds.isNotEmpty() && !deleting) add("選取下載檔案" to { selecting = true })
                            if (tasks.any { it.status.isTerminal }) add("清除所有已結束記錄" to { confirmClear = true })
                        })
                        if (tasks.isNotEmpty() || query.isNotEmpty()) {
                            LibrarySearch(query, "搜尋標題、劇名或來源") {
                                query = it
                                listState.requestScrollToItem(0)
                            }
                        }
                        DownloadFilters(
                            content, filter, contentTasks,
                            onContentChange = {
                                content = it
                                listState.requestScrollToItem(0)
                            },
                            onFilterChange = {
                                filter = it
                                listState.requestScrollToItem(0)
                            },
                        )
                    }
                }
            }
        },
    ) { padding ->
        Box(Modifier.padding(padding).fillMaxSize(), contentAlignment = Alignment.TopCenter) {
            LazyColumn(
                state = listState,
                modifier = Modifier.widthIn(max = 760.dp).fillMaxSize(),
                contentPadding = PaddingValues(start = 16.dp, top = 12.dp, end = 16.dp, bottom = 24.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                if (!selecting && pause != null) {
                    item(key = "paused") {
                        Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer)) {
                            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text(if (pause.kind == com.changyow.mediadler.core.model.QueuePauseKind.NETWORK)
                                    "等待網路恢復" else "排程已暫停", style = MaterialTheme.typography.titleSmall)
                                Text(pause.message, style = MaterialTheme.typography.bodyMedium)
                                TextButton(onClick = { DownloadService.start(context, resumeAll = true) }) { Text("繼續排程") }
                            }
                        }
                    }
                }
                if (!selecting && terms.isEmpty() && content == DownloadContent.ALL && retryableFailedCount > 0 &&
                    (filter == DownloadFilter.ALL || filter == DownloadFilter.FAILED)
                ) {
                    item(key = "retry_all_failed") {
                        OutlinedButton(
                            onClick = { if (viewModel.retryAllFailed() > 0) DownloadService.start(context) },
                            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                        ) {
                            Icon(Icons.Filled.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
                            Text("重試全部失敗（$retryableFailedCount）", modifier = Modifier.padding(start = 8.dp))
                        }
                    }
                }
                if (visibleTasks.isEmpty()) {
                    item(key = "empty") {
                        EmptyState(content, filter, terms.isNotEmpty()) {
                            query = ""
                            content = DownloadContent.ALL
                            filter = DownloadFilter.ALL
                        }
                    }
                }
                items(visibleTasks, key = { it.id }) { task ->
                    TaskRow(
                        task = task,
                        onOpen = { openTask(task) },
                        onOpenExternally = { openFile(context, task) },
                        onRetry = {
                            if (task.verificationRequired && container.downloadQueue.get(task.id) != null) verifyingId = task.id
                            else if (viewModel.retry(task.id)) DownloadService.start(context)
                            else if (container.downloadQueue.get(task.id) == null) {
                                context.startActivity(ShareReceiverActivity.forLink(context, task.pageUrl)
                                    .putExtra(ShareReceiverActivity.EXTRA_MANUAL_PICKER, true))
                            }
                        },
                        onCancel = { viewModel.cancel(task.id) },
                        onPause = { submitTaskCommand(task, HomeTaskCommand.PAUSE) },
                        onResume = { submitTaskCommand(task, HomeTaskCommand.RESUME) },
                        onDownloadNow = { submitTaskCommand(task, HomeTaskCommand.DOWNLOAD_NOW) },
                        onSkipAdAnalysis = { submitTaskCommand(task, HomeTaskCommand.SKIP_AD_ANALYSIS) },
                        pendingCommand = pendingCommands[task.id],
                        onRemove = { viewModel.remove(task.id) },
                        onDeleteFile = { pendingDeletion = arrayListOf(task.id) },
                        selecting = selecting,
                        selected = task.id in selected,
                        onToggleSelection = { toggleSelected(task.id) },
                        onEdit = { editingId = task.id },
                        queueNumber = pending.indexOfFirst { it.id == task.id }.takeIf { it >= 0 }?.plus(1),
                    )
                }
            }
        }
    }
    val verifying = tasks.firstOrNull { it.id == verifyingId && it.verificationRequired }
    if (verifying != null) {
        PlaybackVerification(requireNotNull(PlaybackPage.from(verifying.pageUrl)), onVerified = { item ->
            verifyingId = null
            if (viewModel.retry(verifying.id, item)) DownloadService.start(context)
        }, onClose = { verifyingId = null })
    }
    if (confirmClear) {
        AlertDialog(
            onDismissRequest = { confirmClear = false },
            title = { Text("清除所有已結束記錄？") },
            text = { Text("會清除所有分類中已完成、失敗和已取消的下載記錄。裝置上的檔案會保留。") },
            dismissButton = { TextButton(onClick = { confirmClear = false }) { Text("取消") } },
            confirmButton = {
                TextButton(onClick = {
                    confirmClear = false
                    viewModel.clearFinished()
                }) { Text("清除記錄", color = MaterialTheme.colorScheme.error) }
            },
        )
    }
    pendingDeletion?.let { ids ->
        AlertDialog(
            onDismissRequest = { pendingDeletion = null },
            title = { Text("刪除 ${ids.size} 個下載檔案？") },
            text = { Text("會一併刪除裝置上的檔案和下載記錄。") },
            dismissButton = { TextButton(onClick = { pendingDeletion = null }) { Text("取消") } },
            confirmButton = {
                TextButton(onClick = {
                    pendingDeletion = null
                    deleting = true
                    scope.launch {
                        try {
                            val removed = viewModel.deleteDownloadsWithFiles(ids.toSet()).await()
                            selected = ArrayList(selected.filterNot(removed::contains))
                            if (selected.isEmpty()) clearSelection()
                            if (removed.size != ids.size) {
                                Toast.makeText(context, "有 ${ids.size - removed.size} 個檔案無法刪除", Toast.LENGTH_LONG).show()
                            }
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: Exception) {
                            Toast.makeText(context, "無法完成刪除，請重試", Toast.LENGTH_LONG).show()
                        } finally {
                            deleting = false
                        }
                    }
                }) { Text("刪除檔案", color = MaterialTheme.colorScheme.error) }
            },
        )
    }
    tasks.firstOrNull { it.id == previewId && it.hasDownloadedFile }?.let { task ->
        MediaPreviewDialog(Uri.parse(task.outputUri), task.title, isVideo = task.contentType == DownloadContent.VIDEO,
            videoParts = task.videoParts, onDismiss = { previewId = null })
    }
    tasks.firstOrNull { it.id == editingId }?.let { task ->
        MetadataDialog(task, onDismiss = { editingId = null }, onSave = { metadata, done ->
            scope.launch {
                try {
                    viewModel.editMetadata(task, metadata)
                    done(null)
                    editingId = null
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    done(error.message ?: "無法保存修改，請重試")
                }
            }
        })
    }
}

@Composable
private fun DownloadFilters(
    content: DownloadContent,
    filter: DownloadFilter,
    tasks: List<DownloadTask>,
    onContentChange: (DownloadContent) -> Unit,
    onFilterChange: (DownloadFilter) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        TabRow(
            selectedTabIndex = content.ordinal,
            modifier = Modifier.weight(1f),
            containerColor = MaterialTheme.colorScheme.background,
        ) {
            DownloadContent.entries.forEach { type ->
                Tab(
                    selected = content == type,
                    onClick = { onContentChange(type) },
                    modifier = Modifier.heightIn(min = 48.dp),
                    selectedContentColor = MaterialTheme.colorScheme.primary,
                    unselectedContentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                ) { Text(type.label, style = MaterialTheme.typography.labelLarge) }
            }
        }
        Box {
            TextButton(onClick = { expanded = true }, modifier = Modifier.widthIn(min = 104.dp)) {
                Text(filter.label)
                Icon(Icons.Filled.ArrowDropDown, contentDescription = null)
            }
            DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                DownloadFilter.entries.forEach { option ->
                    DropdownMenuItem(
                        text = { Text("${option.label}（${tasks.count(option::includes)}）") },
                        trailingIcon = {
                            if (filter == option) Icon(Icons.Filled.Check, contentDescription = "已選取")
                        },
                        onClick = {
                            expanded = false
                            onFilterChange(option)
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun EmptyState(content: DownloadContent, filter: DownloadFilter, searching: Boolean, onReset: () -> Unit) {
    Column(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Icon(Icons.Filled.Download, contentDescription = null, modifier = Modifier.size(32.dp),
            tint = MaterialTheme.colorScheme.primary)
        val type = if (content == DownloadContent.ALL) "下載項目" else content.label
        val status = if (filter == DownloadFilter.ALL) "" else "${filter.label}的"
        Text(if (searching) "找不到符合的$type" else "目前沒有$status$type", style = MaterialTheme.typography.titleMedium)
        if (searching || content != DownloadContent.ALL || filter != DownloadFilter.ALL) {
            TextButton(onClick = onReset) { Text("查看全部下載") }
        }
    }
}

@Composable
@OptIn(ExperimentalFoundationApi::class)
private fun TaskRow(task: DownloadTask, onOpen: () -> Unit, onOpenExternally: () -> Unit,
    onRetry: () -> Unit, onCancel: () -> Unit,
    onPause: () -> Unit, onResume: () -> Unit, onDownloadNow: () -> Unit, onSkipAdAnalysis: () -> Unit,
    pendingCommand: HomeTaskCommand?,
    onRemove: () -> Unit, onDeleteFile: () -> Unit, onEdit: () -> Unit, queueNumber: Int?,
    selecting: Boolean, selected: Boolean, onToggleSelection: () -> Unit) {
    val context = LocalContext.current
    var showMenu by remember { mutableStateOf(false) }
    var menuTask by remember(task.id) { mutableStateOf(task) }
    var showError by remember(task.id) { mutableStateOf(false) }
    val busy = pendingCommand != null || task.interruption != null
    val failed = task.status == DownloadStatus.FAILED
    val active = !task.status.isTerminal
    val statusColor = when {
        failed -> MaterialTheme.colorScheme.error
        task.status == DownloadStatus.COMPLETED || active -> MaterialTheme.colorScheme.primary
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    val content = task.contentType
    val previewable = content == DownloadContent.IMAGE || content == DownloadContent.VIDEO
    val showPlay = task.hasDownloadedFile && content == DownloadContent.VIDEO && !selecting
    val mediaIcon = when (content) {
        DownloadContent.IMAGE -> Icons.Filled.Image
        DownloadContent.AUDIO -> Icons.Filled.AudioFile
        else -> Icons.Filled.VideoFile
    }
    val rowInteraction = if (task.hasDownloadedFile) Modifier.combinedClickable(
        onClick = if (selecting) onToggleSelection else onOpen,
        onClickLabel = when {
            selecting -> if (selected) "取消選取" else "選取下載"
            previewable -> "預覽檔案"
            else -> "開啟檔案"
        },
        onLongClickLabel = "選取下載",
        onLongClick = onToggleSelection,
    ) else Modifier
    val rowColor = if (selected) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surface
    Card(colors = CardDefaults.cardColors(containerColor = rowColor)) {
        Column(rowInteraction.fillMaxWidth().padding(if (task.hasDownloadedFile) 10.dp else 14.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(verticalAlignment = if (task.hasDownloadedFile) Alignment.CenterVertically else Alignment.Top,
                horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Box(
                    modifier = Modifier.size(64.dp).clip(MaterialTheme.shapes.small)
                        .background(MaterialTheme.colorScheme.surfaceContainer),
                    contentAlignment = Alignment.Center,
                ) {
                    if (!showPlay) Icon(mediaIcon, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    AsyncImage(
                        model = task.previewPath?.let(::File)
                            ?: task.outputUri?.takeIf { content == DownloadContent.IMAGE }
                            ?: task.thumbnailUrl,
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize(),
                    )
                    if (showPlay) {
                        Icon(Icons.Filled.PlayArrow, contentDescription = null, tint = Color.White,
                            modifier = Modifier.size(30.dp).background(Color.Black.copy(alpha = 0.55f), CircleShape).padding(4.dp))
                    }
                }
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(task.title, style = MaterialTheme.typography.titleSmall,
                        maxLines = 2, overflow = TextOverflow.Ellipsis)
                    sourceMetadata(task)?.let { metadata ->
                        Text(metadata, style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = if (task.hasDownloadedFile) 1 else 3, overflow = TextOverflow.Ellipsis)
                    }
                    val format = when (task.formatLabel) {
                        "Best" -> "最佳畫質"
                        "Image" -> "圖片原檔"
                        else -> task.formatLabel
                    }
                    val summary = if (task.hasDownloadedFile) {
                        val date = remember(task.createdAt) {
                            DateUtils.formatDateTime(context, task.createdAt,
                                DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_NUMERIC_DATE or DateUtils.FORMAT_SHOW_TIME)
                        }
                        if (task.videoParts.isEmpty()) "$format · $date" else "$format · ${task.videoParts.size} 段 · $date"
                    } else format
                    Text(summary,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
                if (selecting) {
                    if (task.hasDownloadedFile) Checkbox(checked = selected, onCheckedChange = { onToggleSelection() })
                } else Box {
                    IconButton(onClick = { menuTask = task; showMenu = true }) {
                        Icon(Icons.Filled.MoreVert, contentDescription = "下載項目選單")
                    }
                    DropdownMenu(expanded = showMenu, onDismissRequest = { showMenu = false }) {
                        // Keep an open menu's positions stable as live tasks change state.
                        if (canSkipAdAnalysis(menuTask)) {
                            DropdownMenuItem(text = { Text("略過分析") }, enabled = !busy && canSkipAdAnalysis(task),
                                onClick = { showMenu = false; onSkipAdAnalysis() })
                        } else if (canPauseTask(menuTask)) {
                            DropdownMenuItem(text = { Text("暫停下載") }, enabled = !busy && canPauseTask(task),
                                leadingIcon = { Icon(Icons.Filled.Pause, contentDescription = null) },
                                onClick = { showMenu = false; onPause() })
                        } else if (canResumeTask(menuTask)) {
                            DropdownMenuItem(text = { Text("繼續下載") }, enabled = !busy && canResumeTask(task),
                                leadingIcon = { Icon(Icons.Filled.PlayArrow, contentDescription = null) },
                                onClick = { showMenu = false; onResume() })
                        }
                        if (menuTask.status == DownloadStatus.QUEUED || menuTask.status == DownloadStatus.PAUSED) {
                            DropdownMenuItem(text = { Text("立即下載") }, enabled = !busy && canDownloadTaskNow(task),
                                leadingIcon = { Icon(Icons.Filled.Download, contentDescription = null) },
                                onClick = { showMenu = false; onDownloadNow() })
                        }
                        if (menuTask.status == DownloadStatus.FAILED) {
                            DropdownMenuItem(text = { Text("查看完整失敗原因") }, enabled = failed,
                                onClick = { showMenu = false; showError = true })
                        }
                        if (menuTask.hasDownloadedFile) {
                            val uri = Uri.parse(requireNotNull(menuTask.outputUri))
                            if (uri.scheme == "content") {
                                DropdownMenuItem(text = { Text("分享檔案") },
                                    leadingIcon = { Icon(Icons.Filled.Share, contentDescription = null) },
                                    onClick = {
                                        showMenu = false
                                        shareDownload(context, menuTask, uri)
                                    })
                            }
                        }
                        val reselect = SpecialSources.catalogOrNull(menuTask.pageUrl) != null
                        if (!menuTask.isAudioExtraction) {
                            if (remember(menuTask.sourceUrl) { SocialPostPlatform.fromUrl(menuTask.sourceUrl) != null }) {
                                DropdownMenuItem(text = { Text("儲存貼文") }, onClick = {
                                    showMenu = false
                                    context.startActivity(ShareReceiverActivity.forLink(context, menuTask.sourceUrl))
                                })
                            }
                            DropdownMenuItem(text = { Text("複製原始連結") }, onClick = {
                                showMenu = false
                                context.getSystemService<ClipboardManager>()?.setPrimaryClip(ClipData.newPlainText("原始連結", task.sourceUrl))
                                Toast.makeText(context, "已複製原始連結", Toast.LENGTH_SHORT).show()
                            })
                            DropdownMenuItem(text = { Text("開啟原始網頁") }, onClick = {
                                showMenu = false
                                runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(task.sourceUrl))) }
                                    .onFailure { Toast.makeText(context, "無法開啟原始網頁", Toast.LENGTH_SHORT).show() }
                            })
                            DropdownMenuItem(text = { Text(if (reselect) "重新選集" else "手動選擇格式") }, enabled = !busy, onClick = {
                                showMenu = false
                                context.startActivity(ShareReceiverActivity.forLink(context, menuTask.pageUrl)
                                    .putExtra(ShareReceiverActivity.EXTRA_MANUAL_PICKER, !reselect))
                            })
                        }
                        if (menuTask.hasDownloadedFile || !menuTask.isAudioExtraction && !reselect) {
                            DropdownMenuItem(text = { Text("轉文字") }, enabled = !busy && transcriptSourceFor(task) != null, onClick = {
                                showMenu = false
                                transcribeTask(context, task)
                            })
                        }
                        if (menuTask.sourceKind != SourceKind.GENERAL) {
                            DropdownMenuItem(text = { Text("修正劇集資料") }, enabled = !busy && !task.status.isActive,
                                onClick = { showMenu = false; onEdit() })
                        }
                        if (!menuTask.status.isTerminal) {
                            DropdownMenuItem(text = { Text("取消下載") }, enabled = active && !task.cancelRequested,
                                onClick = { showMenu = false; onCancel() })
                        }
                        if (menuTask.hasDownloadedFile) {
                            if (previewable) {
                                DropdownMenuItem(text = { Text("用其他 App 開啟") }, onClick = {
                                    showMenu = false
                                    onOpenExternally()
                                })
                            }
                            DropdownMenuItem(text = { Text("選取") }, onClick = {
                                showMenu = false
                                onToggleSelection()
                            })
                            DropdownMenuItem(text = { Text("刪除檔案與紀錄") }, onClick = {
                                showMenu = false
                                onDeleteFile()
                            })
                        }
                        DropdownMenuItem(
                            text = { Text("移除紀錄") },
                            leadingIcon = { Icon(Icons.Filled.DeleteOutline, contentDescription = null) },
                            enabled = !busy,
                            onClick = { showMenu = false; onRemove() },
                        )
                    }
                }
            }
            if (!task.hasDownloadedFile) Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(
                    when {
                        failed -> Icons.Filled.ErrorOutline
                        task.status == DownloadStatus.COMPLETED -> Icons.Filled.CheckCircle
                        else -> Icons.Filled.Schedule
                    },
                    contentDescription = null, tint = statusColor, modifier = Modifier.size(18.dp),
                )
                Column(Modifier.weight(1f)) {
                    Text(taskStatusText(task, queueNumber, pendingCommand), style = MaterialTheme.typography.labelLarge, color = statusColor)
                    if (failed) {
                        Text(task.errorMessage ?: "未知錯誤", style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }
                }
                if (!selecting) {
                    if (task.adPolicyMigrationRequired) {
                        TextButton(onClick = {
                            context.startActivity(ShareReceiverActivity.forLink(context, task.pageUrl)
                                .putExtra(ShareReceiverActivity.EXTRA_MANUAL_PICKER, true))
                        }, enabled = !busy) { Text("重新建立下載") }
                    } else if (task.status == DownloadStatus.PAUSED) {
                        TextButton(onClick = onResume, enabled = !busy && canResumeTask(task)) {
                            Icon(Icons.Filled.PlayArrow, contentDescription = null, modifier = Modifier.size(18.dp))
                            Text("繼續下載", modifier = Modifier.padding(start = 4.dp))
                        }
                    } else if (isAdAnalysisTask(task) || pendingCommand == HomeTaskCommand.SKIP_AD_ANALYSIS ||
                        task.interruption == ItemInterruption.SKIP_AD_ANALYSIS) {
                        TextButton(onClick = onSkipAdAnalysis, enabled = !busy && canSkipAdAnalysis(task)) {
                            Text("略過分析")
                        }
                    } else if (task.status in setOf(DownloadStatus.QUEUED, DownloadStatus.EXTRACTING, DownloadStatus.DOWNLOADING)) {
                        IconButton(onClick = onPause, enabled = !busy && canPauseTask(task)) {
                            Icon(Icons.Filled.Pause, contentDescription = "暫停下載", modifier = Modifier.size(22.dp))
                        }
                    } else if (!task.isAudioExtraction && (failed || task.status == DownloadStatus.CANCELED)) {
                        TextButton(onClick = onRetry) {
                            Icon(Icons.Filled.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
                            Text(if (task.verificationRequired) "前往驗證" else "重試", modifier = Modifier.padding(start = 4.dp))
                        }
                    }
                }
            }
            if (!failed) {
                taskProgressDetail(task)?.let { detail ->
                    Text(detail, modifier = Modifier.fillMaxWidth(), style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            if (active && (task.status != DownloadStatus.PAUSED || task.progress in 0f..1f)) {
                if (task.status in setOf(DownloadStatus.DOWNLOADING, DownloadStatus.PAUSED) && task.progress in 0f..1f) {
                    LinearProgressIndicator(progress = { task.progress }, modifier = Modifier.fillMaxWidth().height(4.dp))
                } else {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth().height(4.dp))
                }
            }
        }
    }
    if (showError) {
        AlertDialog(
            onDismissRequest = { showError = false },
            title = { Text(taskStatusText(task, queueNumber)) },
            text = {
                Text(task.errorMessage ?: "未知錯誤", modifier = Modifier.verticalScroll(rememberScrollState()))
            },
            confirmButton = { TextButton(onClick = { showError = false }) { Text("關閉") } },
        )
    }
}

private fun shareDownload(context: Context, task: DownloadTask, uri: Uri) {
    try {
        val multiple = task.videoParts.isNotEmpty()
        val send = Intent(if (multiple) Intent.ACTION_SEND_MULTIPLE else Intent.ACTION_SEND).apply {
            if (multiple) {
                type = "*/*"
                putParcelableArrayListExtra(Intent.EXTRA_STREAM, arrayListOf(uri).apply {
                    task.videoParts.mapTo(this) { Uri.parse(it.uri) }
                })
            } else {
                type = task.mimeType ?: context.contentResolver.getType(uri) ?: "*/*"
                putExtra(Intent.EXTRA_STREAM, uri)
            }
            clipData = task.mediaClip(uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(Intent.createChooser(send, "分享檔案"))
    } catch (_: SecurityException) {
        Toast.makeText(context, "無法分享，請確認檔案存取權限", Toast.LENGTH_SHORT).show()
    }
}

private fun DownloadTask.mediaClip(uri: Uri) = ClipData.newRawUri(title, uri).apply {
    videoParts.forEach { addItem(ClipData.Item(Uri.parse(it.uri))) }
}

private fun sourceMetadata(task: DownloadTask): String? {
    if (task.isAudioExtraction && task.hasDownloadedFile) return "取自 ${requireNotNull(task.originalTitle)}"
    val source = SpecialSources.sourceSite(task.sourceKind, task.pageUrl)?.displayName ?: return null
    return listOfNotNull(source, task.seriesTitle, task.seasonNumber?.let { "第 $it 季" },
        task.episodeNumber?.let { "第 $it 集" }, task.lineName ?: task.lineId?.let { "線路 $it" }).joinToString(" · ")
}

@Composable
private fun MetadataDialog(task: DownloadTask, onDismiss: () -> Unit,
    onSave: (EpisodeMetadata, (String?) -> Unit) -> Unit) {
    var title by rememberSaveable(task.id) { mutableStateOf(task.title) }
    var series by rememberSaveable(task.id) { mutableStateOf(task.seriesTitle.orEmpty()) }
    var season by rememberSaveable(task.id) { mutableStateOf(task.seasonNumber?.toString().orEmpty()) }
    var episode by rememberSaveable(task.id) { mutableStateOf(task.episodeNumber?.toString().orEmpty()) }
    var saving by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    fun validNumber(text: String) = text.isBlank() || text.trim().toIntOrNull()?.let { it > 0 } == true
    AlertDialog(
        onDismissRequest = { if (!saving) onDismiss() },
        title = { Text("修正劇集資料") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("更新記錄資訊；已建立的檔案不會搬動。留空的季數、集數表示未知。",
                    style = MaterialTheme.typography.bodyMedium)
                OutlinedTextField(title, { title = it }, label = { Text("標題") }, enabled = !saving,
                    modifier = Modifier.fillMaxWidth(), singleLine = true, isError = title.isBlank())
                OutlinedTextField(series, { series = it }, label = { Text("影集名稱（選填）") }, enabled = !saving,
                    modifier = Modifier.fillMaxWidth(), singleLine = true)
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    OutlinedTextField(season, { season = it }, label = { Text("季數（選填）") }, enabled = !saving,
                        modifier = Modifier.weight(1f), singleLine = true, isError = !validNumber(season),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
                    OutlinedTextField(episode, { episode = it }, label = { Text("集數（選填）") }, enabled = !saving,
                        modifier = Modifier.weight(1f), singleLine = true, isError = !validNumber(episode),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
                }
                if (!validNumber(season) || !validNumber(episode)) {
                    Text("季數與集數請輸入正整數，或留空表示未知。", color = MaterialTheme.colorScheme.error)
                }
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = {
            TextButton(enabled = !saving && !task.status.isActive && task.interruption == null && title.isNotBlank() && validNumber(season) && validNumber(episode),
                modifier = Modifier.heightIn(min = 48.dp), onClick = {
                    saving = true
                    error = null
                    onSave(EpisodeMetadata(title.trim(), series.trim().ifBlank { null },
                        season.trim().toIntOrNull(), episode.trim().toIntOrNull())) { message ->
                        saving = false
                        error = message
                    }
                }) { Text(if (saving) "儲存中…" else "儲存") }
        },
        dismissButton = { TextButton(onClick = onDismiss, enabled = !saving, modifier = Modifier.heightIn(min = 48.dp)) { Text("取消") } },
    )
}

private fun transcribeTask(context: Context, task: DownloadTask) {
    val source = transcriptSourceFor(task) ?: return
    val intent = Intent(context, TaskTranscribeActivity::class.java)
        .putExtra(ShareReceiverActivity.EXTRA_TRANSCRIBE_ONLY, true)
    if (source.isUrl) intent.putExtra(Intent.EXTRA_TEXT, source.uri) else {
        intent.action = Intent.ACTION_SEND
        intent.type = task.mimeType
        intent.putExtra(Intent.EXTRA_STREAM, Uri.parse(source.uri))
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    context.startActivity(intent)
}

private fun openFile(context: Context, task: DownloadTask) {
    val uri = task.outputUri ?: return
    val intent = Intent(Intent.ACTION_VIEW).apply {
        setDataAndType(Uri.parse(uri), task.mimeType ?: "*/*")
        if (task.videoParts.isNotEmpty()) clipData = task.mediaClip(Uri.parse(uri))
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
    }
    runCatching { context.startActivity(intent) }
}
