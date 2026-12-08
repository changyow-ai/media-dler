package com.changyow.mediadler.ui.post

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.work.WorkInfo
import androidx.work.WorkManager
import com.changyow.mediadler.PostMarkdownActivity
import com.changyow.mediadler.appContainer
import com.changyow.mediadler.data.post.IndexedPostArchive
import com.changyow.mediadler.data.post.PostArchive
import com.changyow.mediadler.data.post.PostArchiveLibrary
import com.changyow.mediadler.data.post.PostArchiveLibraryIndex
import com.changyow.mediadler.data.post.SocialPostPlatform
import com.changyow.mediadler.download.PostBackupWorker
import com.changyow.mediadler.ui.common.ScreenHeader
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun PostArchiveScreen() {
    val context = LocalContext.current
    val store = remember { context.appContainer.postArchives }
    val library = remember(context) { PostArchiveLibrary(context) }
    val work = remember { WorkManager.getInstance(context).getWorkInfosByTagFlow(PostBackupWorker.TAG) }
    val jobs by work.collectAsStateWithLifecycle(initialValue = emptyList())
    val finishedBackups = jobs.filter { it.state.isFinished }.map { it.id }
    val completedBackups = jobs.filter { it.state == WorkInfo.State.SUCCEEDED }.map { it.id }
    var refresh by remember { mutableIntStateOf(0) }
    var query by rememberSaveable { mutableStateOf("") }
    val archives by produceState<List<PostArchive>?>(null, finishedBackups, refresh) { value = store.list() }
    var folder by remember(library) { mutableStateOf(library.selectedFolder()) }
    val libraryIndex by produceState<PostArchiveLibraryIndex?>(null, folder, completedBackups, refresh) {
        value = null
        value = folder?.let { library.scan(it) }
    }
    val selectedLibrary = libraryIndex?.takeIf { it.treeUri == folder }
    val messages = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    val dateFormat = remember { DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT) }
    var pendingDeletion by remember { mutableStateOf<String?>(null) }
    val pickFolder = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) scope.launch {
            try {
                library.selectFolder(uri)
                folder = uri
                refresh++
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                messages.showSnackbar("無法保留備份資料夾的讀取權限，請重新選擇")
            }
        }
    }
    val visibleJobs = jobs.filter { !it.state.isFinished || it.state == WorkInfo.State.FAILED }
    val searchTerms = remember(query) { query.trim().split(SearchWhitespace).filter(String::isNotEmpty) }
    val archiveRows = remember(archives, selectedLibrary) {
        val managedRows = archives.orEmpty().map(PostArchive::toListItem)
        val libraryRows = selectedLibrary?.let { index -> index.archives.map { it.toListItem(index.treeUri) } }.orEmpty()
        (managedRows + libraryRows).sortedByDescending(ArchiveListItem::createdAt)
    }
    val visibleArchives = remember(archiveRows, searchTerms) {
        if (searchTerms.isEmpty()) archiveRows else archiveRows.filter { archive -> archive.matches(searchTerms) }
    }
    val scanning = archives == null || folder != null && selectedLibrary == null

    Scaffold(
        topBar = {
            ScreenHeader(title = "貼文備份") {
                IconButton(onClick = { refresh++ }) {
                    Icon(Icons.Filled.Refresh, contentDescription = "重新掃描")
                }
            }
        },
        snackbarHost = { SnackbarHost(messages) },
    ) { padding ->
        Box(Modifier.padding(padding).fillMaxSize(), contentAlignment = Alignment.TopCenter) {
            LazyColumn(
                modifier = Modifier.widthIn(max = 760.dp).fillMaxSize(),
                contentPadding = PaddingValues(20.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                item(key = "search") { PostArchiveSearch(query, onQueryChange = { query = it }) }
                item(key = "library-folder") {
                    TextButton(onClick = { pickFolder.launch(folder) }) {
                        Icon(Icons.Outlined.FolderOpen, contentDescription = null)
                        Text("選擇備份資料夾", modifier = Modifier.padding(start = 8.dp))
                    }
                }
                if (scanning) item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
                if (selectedLibrary?.unavailable == true) item {
                    Text("無法讀取備份資料夾，請重新選擇。", color = MaterialTheme.colorScheme.error)
                } else if (selectedLibrary?.incomplete == true) item {
                    Text("部分檔案內容未能加入搜尋。", color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                items(visibleJobs, key = { "job-${it.id}" }) { job ->
                    PostBackupStatus(job) { url, note, selection, retryArchiveId ->
                        scope.launch {
                            try {
                                val operation = PostBackupWorker.enqueue(context, url, note, selection, retryArchiveId)
                                withContext(Dispatchers.IO) { operation.result.get() }
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (_: Exception) {
                                messages.showSnackbar("無法重新加入貼文備份")
                            }
                        }
                    }
                }
                if (!scanning && visibleArchives.isEmpty()) {
                    if (searchTerms.isNotEmpty()) item { Text("找不到符合搜尋的備份") }
                    else if (visibleJobs.isEmpty()) item {
                        Text("從 Threads、Instagram、X 或 Reddit 分享到 media-dler，即可備份貼文。")
                    }
                }
                items(visibleArchives, key = { it.location.key }) { archive ->
                    val location = archive.location
                    Card {
                        Column(Modifier.clickable {
                            val intent = when (location) {
                                is ArchiveLocation.Managed -> PostMarkdownActivity.intent(context, location.id)
                                is ArchiveLocation.Library -> PostMarkdownActivity.documentIntent(
                                    context, location.treeUri, location.parentUri, location.markdownUri,
                                )
                            }
                            context.startActivity(intent)
                        }.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp)) {
                            Text(archive.title, maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleMedium)
                            Text(
                                listOfNotNull(archive.platform, archive.author,
                                    archive.createdAt.takeIf { it > 0 }?.let { dateFormat.format(Date(it)) }).joinToString(" · "),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                style = MaterialTheme.typography.bodySmall,
                            )
                            if (archive.text.isNotBlank() && archive.text.trim() != archive.title) {
                                Text(
                                    archive.text,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    style = MaterialTheme.typography.bodyMedium,
                                )
                            }
                            if (location is ArchiveLocation.Managed) {
                                IconButton(onClick = { pendingDeletion = location.id }, modifier = Modifier.align(Alignment.End)) {
                                    Icon(Icons.Outlined.DeleteOutline, contentDescription = "刪除備份")
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    pendingDeletion?.let { id ->
        AlertDialog(
            onDismissRequest = { pendingDeletion = null },
            title = { Text("刪除這份貼文備份？") },
            text = { Text("這會移除 App 裡的 Markdown、圖片和影片。") },
            dismissButton = { TextButton(onClick = { pendingDeletion = null }) { Text("取消") } },
            confirmButton = {
                TextButton(onClick = {
                    pendingDeletion = null
                    scope.launch {
                        val removed = store.delete(id)
                        refresh++
                        if (!removed) messages.showSnackbar("無法刪除這份備份")
                    }
                }) { Text("刪除") }
            },
        )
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

private sealed interface ArchiveLocation {
    val key: String

    data class Managed(val id: String) : ArchiveLocation {
        override val key: String get() = "archive-$id"
    }

    data class Library(val treeUri: Uri, val parentUri: Uri, val markdownUri: Uri) : ArchiveLocation {
        override val key: String get() = "document-$markdownUri"
    }
}

private data class ArchiveListItem(
    val location: ArchiveLocation,
    val title: String,
    val text: String,
    val author: String?,
    val note: String?,
    val sourceUrl: String?,
    val platform: String?,
    val createdAt: Long,
) {
    fun matches(terms: List<String>): Boolean = matchesArchiveSearch(terms, title, text, author, note, sourceUrl, platform)
}

private fun PostArchive.toListItem(): ArchiveListItem {
    val platform = SocialPostPlatform.fromUrl(sourceUrl)?.label
    val title = text.lineSequence().firstOrNull(String::isNotBlank) ?: platform ?: "貼文"
    return ArchiveListItem(ArchiveLocation.Managed(id), title, text, author, note, sourceUrl, platform, createdAt)
}

private fun IndexedPostArchive.toListItem(treeUri: Uri): ArchiveListItem = ArchiveListItem(
    ArchiveLocation.Library(treeUri, parentUri, markdownUri), title, text, author, note, sourceUrl,
    sourceUrl?.let { SocialPostPlatform.fromUrl(it)?.label }, modifiedAt,
)

@Composable
private fun PostBackupStatus(job: WorkInfo, onRetry: (String, String?, String?, String?) -> Unit) {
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
                            onRetry(url, details.getString(PostBackupWorker.NOTE),
                                details.getString(PostBackupWorker.SELECTION), details.getString(PostBackupWorker.ARCHIVE_ID))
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
