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
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.outlined.Checklist
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.FolderOpen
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
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.getSystemService
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.work.WorkInfo
import com.changyow.mediadler.PostMarkdownActivity
import com.changyow.mediadler.core.model.VideoQuality
import com.changyow.mediadler.data.post.IndexedPostArchive
import com.changyow.mediadler.data.post.PostArchive
import com.changyow.mediadler.data.post.SocialPostPlatform
import com.changyow.mediadler.data.post.isWebLink
import com.changyow.mediadler.download.PostBackupWorker
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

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
    var selectionMode by rememberSaveable { mutableStateOf(false) }
    var selectedKeys by rememberSaveable { mutableStateOf(arrayListOf<String>()) }
    var pendingDeleteKeys by rememberSaveable { mutableStateOf(arrayListOf<String>()) }
    val listState = rememberLazyListState()
    val dateFormat = remember { DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT) }
    val pickFolder = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) model.selectFolder(uri)
    }
    val library = state.libraryIndex?.takeIf { it.treeUri == state.folder }
    val archiveRows = remember(state.archives, library) {
        val managed = state.archives.orEmpty()
        val managedIds = managed.map(PostArchive::id).toSet()
        val indexed = library?.let { index ->
            index.archives.filterNot { it.managedId in managedIds }.map { it.toListItem(index.treeUri) }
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
    val searchTerms = remember(query) { query.trim().split(SearchWhitespace).filter(String::isNotEmpty) }
    val visibleArchives = remember(archiveRows, searchTerms) {
        if (searchTerms.isEmpty()) archiveRows else archiveRows.filter { it.matches(searchTerms) }
    }
    val selectableKeys = remember(visibleArchives) {
        visibleArchives.filter { it.location.canDelete }.map { it.location.key }.toSet()
    }
    val selectedSet = remember(selectedKeys) { selectedKeys.toHashSet() }
    val pendingDeleteSet = remember(pendingDeleteKeys) { pendingDeleteKeys.toHashSet() }
    val selectedTargets = remember(archiveRows, selectedSet) {
        archiveRows.filter { it.location.canDelete && it.location.key in selectedSet }
    }
    val deleteTargets = remember(archiveRows, pendingDeleteSet) {
        archiveRows.filter { it.location.canDelete && it.location.key in pendingDeleteSet }
    }
    val allVisibleSelected = selectableKeys.isNotEmpty() && selectedSet.containsAll(selectableKeys)
    val hasReadOnlyArchives = archiveRows.any { !it.location.canDelete }
    val initialLoading = state.archives == null || state.folder != null && state.libraryIndex == null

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

    val actions: @Composable RowScope.() -> Unit = {
        if (selectionMode) {
            TextButton(
                onClick = {
                    selectedKeys = ArrayList(
                        if (allVisibleSelected) selectedKeys - selectableKeys else (selectedKeys + selectableKeys).distinct(),
                    )
                },
                enabled = selectableKeys.isNotEmpty(),
            ) { Text(if (allVisibleSelected) "取消全選" else "全選") }
            IconButton(
                onClick = { pendingDeleteKeys = ArrayList(selectedTargets.map { it.location.key }) },
                enabled = selectedTargets.isNotEmpty() && !state.deleting,
            ) {
                Icon(Icons.Outlined.DeleteOutline, contentDescription = "刪除所選貼文")
            }
        } else {
            IconButton(onClick = model::refresh) {
                Icon(Icons.Filled.Refresh, contentDescription = "重新掃描")
            }
            IconButton(
                onClick = {
                    focus.clearFocus()
                    selectionMode = true
                },
                enabled = selectableKeys.isNotEmpty() && !state.deleting,
            ) {
                Icon(Icons.Outlined.Checklist, contentDescription = "選取貼文")
            }
        }
    }
    Scaffold(
        topBar = {
            Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.TopCenter) {
                Row(
                    Modifier.widthIn(max = 760.dp).fillMaxWidth().padding(horizontal = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (selectionMode) {
                        IconButton(onClick = ::clearSelection) {
                            Icon(Icons.Filled.Close, contentDescription = "離開選取")
                        }
                        Text(
                            "已選取 ${selectedTargets.size} 則",
                            modifier = Modifier.weight(1f),
                            style = MaterialTheme.typography.titleMedium,
                        )
                    } else {
                        Box(Modifier.weight(1f)) {
                            PostArchiveFolderButton { pickFolder.launch(state.folder) }
                        }
                    }
                    actions()
                }
            }
        },
        snackbarHost = { SnackbarHost(messages) },
    ) { padding ->
        Box(Modifier.padding(padding).fillMaxSize(), contentAlignment = Alignment.TopCenter) {
            if (!initialLoading) {
                LazyColumn(
                    state = listState,
                    modifier = Modifier.widthIn(max = 760.dp).fillMaxSize(),
                    contentPadding = PaddingValues(20.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    item(key = "search") { PostArchiveSearch(query, onQueryChange = { query = it }) }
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
                        PostBackupStatus(job) { url, note, selection, retryArchiveId, videoQuality ->
                            scope.launch {
                                try {
                                    val operation = PostBackupWorker.enqueue(context, url, note, selection, retryArchiveId, videoQuality)
                                    withContext(Dispatchers.IO) { operation.result.get() }
                                } catch (cancelled: CancellationException) {
                                    throw cancelled
                                } catch (_: Exception) {
                                    messages.showSnackbar("無法重新加入貼文備份")
                                }
                            }
                        }
                    }
                    if (!state.scanning && visibleArchives.isEmpty()) {
                        if (searchTerms.isNotEmpty()) item(key = "no-results") { Text("找不到符合搜尋的備份") }
                        else if (visibleJobs.isEmpty()) item(key = "no-archives") {
                            Text("從 Threads、Instagram、X 或 Reddit 分享到 media-dler，即可備份貼文。")
                        }
                    }
                    items(visibleArchives, key = { it.location.key }) { archive ->
                        val location = archive.location
                        val source = archive.sourceUrl?.takeIf(::isWebLink)
                        PostArchiveRow(
                            archive = archive,
                            dateLabel = archive.createdAt.takeIf { it > 0 }?.let { dateFormat.format(Date(it)) },
                            selectionMode = selectionMode,
                            selected = location.key in selectedSet,
                            onOpen = {
                                val intent = when (location) {
                                    is ArchiveLocation.Managed -> PostMarkdownActivity.intent(context, location.id)
                                    is ArchiveLocation.Library -> PostMarkdownActivity.documentIntent(
                                        context, location.treeUri, location.document.parentUri, location.document.markdownUri,
                                    )
                                }
                                context.startActivity(intent)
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
            if (initialLoading || state.scanning || state.deleting) {
                LinearProgressIndicator(Modifier.widthIn(max = 720.dp).fillMaxWidth())
            }
        }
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

@Composable
private fun PostArchiveFolderButton(onClick: () -> Unit) {
    TextButton(onClick = onClick) {
        Icon(Icons.Outlined.FolderOpen, contentDescription = null)
        Text("選擇備份資料夾", modifier = Modifier.padding(start = 8.dp), maxLines = 1)
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun PostArchiveRow(
    archive: ArchiveListItem,
    dateLabel: String?,
    selectionMode: Boolean,
    selected: Boolean,
    onOpen: () -> Unit,
    onSelect: (() -> Unit)?,
    onDelete: (() -> Unit)?,
    onCopySource: (() -> Unit)?,
    onOpenSource: (() -> Unit)?,
    onShareSource: (() -> Unit)?,
) {
    val options = listOfNotNull(
        onCopySource?.let { "複製原始連結" to it },
        onOpenSource?.let { "開啟原始網頁" to it },
        onShareSource?.let { "分享原始連結" to it },
        onSelect?.let { "選取貼文" to it },
        onDelete?.let { "刪除貼文備份" to it },
    )
    val author = archive.author?.takeIf(String::isNotBlank)
    val title = author ?: archive.platform ?: "貼文"
    val metadata = listOfNotNull(archive.platform.takeIf { author != null }, dateLabel).joinToString(" · ")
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
                Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleMedium)
                if (metadata.isNotEmpty()) {
                    Text(metadata, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall)
                }
                if (archive.text.isNotBlank()) {
                    Text(
                        archive.text,
                        maxLines = 5,
                        overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
            }
            if (options.isNotEmpty() && !selectionMode) {
                PostArchiveMenu(options)
            }
        }
    }
}

@Composable
private fun PostArchiveMenu(options: List<Pair<String, () -> Unit>>) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        IconButton(onClick = { expanded = true }) {
            Icon(Icons.Filled.MoreVert, contentDescription = "貼文選項")
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            options.forEach { (label, action) ->
                DropdownMenuItem(
                    text = { Text(label) },
                    onClick = {
                        expanded = false
                        action()
                    },
                )
            }
        }
    }
}

@Composable
private fun PostArchiveSearch(query: String, onQueryChange: (String) -> Unit) {
    val focus = LocalFocusManager.current
    OutlinedTextField(
        value = query,
        onValueChange = onQueryChange,
        modifier = Modifier.fillMaxWidth(),
        placeholder = { Text("搜尋備份") },
        singleLine = true,
        leadingIcon = { Icon(Icons.Filled.Search, contentDescription = null) },
        trailingIcon = if (query.isNotEmpty()) {
            {
                IconButton(onClick = { onQueryChange("") }) {
                    Icon(Icons.Filled.Close, contentDescription = "清除搜尋")
                }
            }
        } else null,
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
        keyboardActions = KeyboardActions(onSearch = { focus.clearFocus() }),
    )
}

private val SearchWhitespace = Regex("\\s+")

private fun matchesArchiveSearch(terms: List<String>, vararg fields: String?): Boolean =
    terms.all { term -> fields.any { field -> field?.contains(term, ignoreCase = true) == true } }

private data class ArchiveListItem(
    val location: ArchiveLocation,
    val text: String,
    val author: String?,
    val note: String?,
    val sourceUrl: String?,
    val platform: String?,
    val createdAt: Long,
    val searchFileName: String? = null,
) {
    fun matches(terms: List<String>): Boolean =
        matchesArchiveSearch(terms, text, author, note, sourceUrl, platform, searchFileName)
}

private fun PostArchive.toListItem(): ArchiveListItem = ArchiveListItem(
    ArchiveLocation.Managed(id), text, author, note, sourceUrl,
    SocialPostPlatform.fromUrl(sourceUrl)?.label, createdAt,
)

private fun IndexedPostArchive.toListItem(treeUri: Uri): ArchiveListItem = ArchiveListItem(
    ArchiveLocation.Library(treeUri, this), text, author, note, sourceUrl,
    sourceUrl?.let { SocialPostPlatform.fromUrl(it)?.label }, modifiedAt, searchFileName = title,
)

@Composable
private fun PostBackupStatus(job: WorkInfo, onRetry: (String, String?, String?, String?, VideoQuality) -> Unit) {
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
                    details.getString(PostBackupWorker.FAILURE)?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                    details.getString(PostBackupWorker.URL)?.let { url ->
                        TextButton(onClick = {
                            val videoQuality = details.getString(PostBackupWorker.VIDEO_QUALITY)
                                ?.let(VideoQuality::valueOf) ?: VideoQuality.BEST
                            onRetry(
                                url,
                                details.getString(PostBackupWorker.NOTE),
                                details.getString(PostBackupWorker.SELECTION),
                                details.getString(PostBackupWorker.ARCHIVE_ID),
                                videoQuality,
                            )
                        }) { Text("重試") }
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
