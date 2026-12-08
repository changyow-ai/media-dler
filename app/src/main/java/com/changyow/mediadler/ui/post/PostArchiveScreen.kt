package com.changyow.mediadler.ui.post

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
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.work.WorkInfo
import androidx.work.WorkManager
import com.changyow.mediadler.PostMarkdownActivity
import com.changyow.mediadler.appContainer
import com.changyow.mediadler.data.post.PostArchive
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
    val work = remember { WorkManager.getInstance(context).getWorkInfosByTagFlow(PostBackupWorker.TAG) }
    val jobs by work.collectAsStateWithLifecycle(initialValue = emptyList())
    var refresh by remember { mutableIntStateOf(0) }
    val archives by produceState<List<PostArchive>?>(null, jobs, refresh) { value = store.list() }
    val messages = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    val dateFormat = remember { DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT) }
    var pendingDeletion by remember { mutableStateOf<PostArchive?>(null) }
    val pickFolder = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) context.startActivity(PostMarkdownActivity.folderIntent(context, uri))
    }
    val visibleJobs = jobs.filter { !it.state.isFinished || it.state == WorkInfo.State.FAILED }

    Scaffold(
        topBar = {
            ScreenHeader(title = "貼文備份") {
                TextButton(onClick = { pickFolder.launch(null) }) { Text("開啟資料夾") }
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
                items(visibleJobs, key = { "job-${it.id}" }) { job ->
                    PostBackupStatus(job) { url, note ->
                        scope.launch {
                            try {
                                val operation = PostBackupWorker.enqueue(context, url, note)
                                withContext(Dispatchers.IO) { operation.result.get() }
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (_: Exception) {
                                messages.showSnackbar("無法重新加入貼文備份")
                            }
                        }
                    }
                }
                if (archives == null) item { CircularProgressIndicator() }
                if (archives?.isEmpty() == true && visibleJobs.isEmpty()) item {
                    Text("從 Threads、Instagram、X 或 Reddit 分享到 media-dler，即可備份貼文。")
                }
                items(archives.orEmpty(), key = PostArchive::id) { archive ->
                    val platform = SocialPostPlatform.fromUrl(archive.sourceUrl)?.label
                    val title = archive.text.lineSequence().firstOrNull(String::isNotBlank) ?: platform ?: "貼文"
                    Card {
                        Column(Modifier.clickable {
                            context.startActivity(PostMarkdownActivity.intent(context, archive.id))
                        }.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp)) {
                            Text(title, maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleMedium)
                            Text(
                                listOfNotNull(platform, archive.author, dateFormat.format(Date(archive.createdAt))).joinToString(" · "),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                style = MaterialTheme.typography.bodySmall,
                            )
                            IconButton(onClick = { pendingDeletion = archive }, modifier = Modifier.align(Alignment.End)) {
                                Icon(Icons.Outlined.DeleteOutline, contentDescription = "刪除備份")
                            }
                        }
                    }
                }
            }
        }
    }

    pendingDeletion?.let { archive ->
        AlertDialog(
            onDismissRequest = { pendingDeletion = null },
            title = { Text("刪除這份貼文備份？") },
            text = { Text("這會移除 App 裡的 Markdown、圖片和影片。") },
            dismissButton = { TextButton(onClick = { pendingDeletion = null }) { Text("取消") } },
            confirmButton = {
                TextButton(onClick = {
                    pendingDeletion = null
                    scope.launch {
                        val removed = store.delete(archive.id)
                        refresh++
                        if (!removed) messages.showSnackbar("無法刪除這份備份")
                    }
                }) { Text("刪除") }
            },
        )
    }
}

@Composable
private fun PostBackupStatus(job: WorkInfo, onRetry: (String, String?) -> Unit) {
    val failed = job.state == WorkInfo.State.FAILED
    val details = if (failed) job.outputData else job.progress
    val platform = details.getString(PostBackupWorker.PLATFORM)?.let { "$it " }.orEmpty()
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            when (job.state) {
                WorkInfo.State.FAILED -> {
                    Text("${platform}貼文備份失敗", style = MaterialTheme.typography.titleMedium)
                    details.getString(PostBackupWorker.FAILURE)?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                    details.getString(PostBackupWorker.URL)?.let { url ->
                        TextButton(onClick = { onRetry(url, details.getString(PostBackupWorker.NOTE)) }) { Text("重試") }
                    }
                }
                WorkInfo.State.RUNNING -> {
                    Text("正在備份 ${platform}貼文", style = MaterialTheme.typography.titleMedium)
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                }
                else -> Text("貼文備份等待中", style = MaterialTheme.typography.titleMedium)
            }
        }
    }
}
