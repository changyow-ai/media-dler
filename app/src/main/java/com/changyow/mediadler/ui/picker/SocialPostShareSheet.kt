package com.changyow.mediadler.ui.picker

import android.net.Uri
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.Videocam
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.work.WorkInfo
import coil.compose.AsyncImage
import com.changyow.mediadler.PostMarkdownActivity
import com.changyow.mediadler.appContainer
import com.changyow.mediadler.core.model.ApiProfile
import com.changyow.mediadler.core.model.AppSettings
import com.changyow.mediadler.core.model.DownloadTask
import com.changyow.mediadler.core.model.PostAiConfig
import com.changyow.mediadler.core.model.VideoQuality
import com.changyow.mediadler.core.model.isTerminal
import com.changyow.mediadler.data.api.ApiClient
import com.changyow.mediadler.data.post.PostArchive
import com.changyow.mediadler.data.post.PostLifetime
import com.changyow.mediadler.data.post.PostMedia
import com.changyow.mediadler.data.post.PostMediaKind
import com.changyow.mediadler.data.post.SocialPost
import com.changyow.mediadler.data.post.hasContent
import com.changyow.mediadler.data.post.interruptionLabel
import com.changyow.mediadler.data.post.mediaSelection
import com.changyow.mediadler.data.post.postDateLabel
import com.changyow.mediadler.data.post.postEntryLabel
import com.changyow.mediadler.data.post.postHttpsUri
import com.changyow.mediadler.download.PostBackupWorker
import com.changyow.mediadler.ui.common.LibraryMenu
import com.changyow.mediadler.ui.common.MediaPreviewDialog
import com.changyow.mediadler.ui.common.RequestNotificationPermission
import com.changyow.mediadler.ui.home.DownloadContent
import com.changyow.mediadler.ui.home.contentType
import com.changyow.mediadler.ui.home.hasDownloadedFile
import com.changyow.mediadler.ui.transcribe.PostVideoTranscriptButton
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

private enum class PostAction { BACKUP, DOWNLOAD, SAVE_LATER }
private enum class ReadingAction(val label: String) {
    TRANSLATE("翻譯整篇"), ASK("直接提問"), HIGHLIGHTS("貼文重點"), SUMMARY("用 OpenAI 整理貼文")
}

@Composable
internal fun PostBackupSheet(work: Flow<WorkInfo?>, onClose: () -> Unit) {
    val context = LocalContext.current
    val status by remember(work) {
        work.map { job ->
            val archive = if (job != null && job.state.isFinished) {
                context.appContainer.postArchives.load(job.id.toString())
            } else null
            job to archive
        }
    }.collectAsStateWithLifecycle(initialValue = null)
    val job = status?.first
    val archive = status?.second
    val title = when (job?.state) {
        null -> if (status == null) "正在查詢備份…" else "找不到這筆備份紀錄"
        WorkInfo.State.ENQUEUED, WorkInfo.State.BLOCKED -> "貼文備份排隊中"
        WorkInfo.State.RUNNING -> if (job.progress.getBoolean(PostBackupWorker.PUBLISHING, false)) {
            "正在寫入備份資料夾"
        } else "正在備份貼文"
        WorkInfo.State.SUCCEEDED -> if (archive != null) "貼文已備份" else "找不到貼文備份"
        WorkInfo.State.FAILED -> if (archive != null) "已存於 App，無法寫入備份資料夾" else "貼文備份失敗"
        WorkInfo.State.CANCELLED -> "貼文備份已取消"
    }
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text(title) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (job != null && !job.state.isFinished) Text("關閉後仍會在背景備份。")
                if (archive != null && archive.media.isNotEmpty()) Text("已儲存 ${archive.media.size} 個附件")
                archive?.mediaWarning?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                job?.outputData?.getString(PostBackupWorker.FAILURE)?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = {
            if (archive != null) {
                TextButton(onClick = {
                    context.startActivity(PostMarkdownActivity.intent(context, archive.id))
                    onClose()
                }) { Text("開啟貼文") }
            }
        },
        dismissButton = { TextButton(onClick = onClose) { Text("關閉") } },
    )
}

@Composable
internal fun SocialPostShareSheet(
    platform: String,
    sharedUrl: String,
    loadQuality: suspend () -> VideoQuality,
    loadPost: suspend () -> SocialPost,
    onSaveLater: suspend (SocialPost, PostLifetime) -> String?,
    onBackup: suspend (SocialPost, String?, String?, VideoQuality) -> String?,
    onDownloadVideos: suspend (SocialPost, VideoQuality) -> String?,
    onDownload: () -> Unit,
    onTranscribe: () -> Unit,
    generateText: suspend (ApiProfile, PostAiConfig, String, String) -> String = ApiClient::generateText,
    onClose: () -> Unit,
) {
    var note by rememberSaveable { mutableStateOf("") }
    var showNote by rememberSaveable { mutableStateOf(false) }
    var excluded by rememberSaveable { mutableStateOf(intArrayOf()) }
    var chosenQuality by rememberSaveable { mutableStateOf<VideoQuality?>(null) }
    var attempt by remember { mutableIntStateOf(0) }
    var pendingAction by remember { mutableStateOf<PostAction?>(null) }
    val busy = pendingAction != null
    var enqueueError by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    val result by produceState<Result<SocialPost>?>(null, attempt) {
        value = null
        value = try {
            if (chosenQuality == null) chosenQuality = loadQuality()
            Result.success(loadPost())
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Result.failure(error)
        }
    }
    val context = LocalContext.current
    val container = context.appContainer
    val archives by produceState<List<PostArchive>>(emptyList()) { value = container.postArchives.list() }
    val tasks by container.downloadQueue.tasks.collectAsStateWithLifecycle()
    val settings by container.settingsRepository.settings.collectAsStateWithLifecycle(initialValue = AppSettings())
    val post = result?.getOrNull()
    var longImage by rememberSaveable { mutableStateOf(false) }
    var reading by remember(post) { mutableStateOf<ReadingAction?>(null) }
    val profile = settings.postProfile
    val sources = remember(post, sharedUrl) { setOfNotNull(sharedUrl, post?.sourceUrl) }
    val previous = remember(archives, sources) { archives.firstOrNull { it.sourceUrl in sources } }
    val relatedVideos = remember(tasks, sources) {
        tasks.filter { it.sourceUrl in sources && it.contentType == DownloadContent.VIDEO }
    }
    val downloaded = relatedVideos.lastOrNull(DownloadTask::hasDownloadedFile)
    val downloading = relatedVideos.any { !it.status.isTerminal }
    var playing by remember { mutableStateOf<DownloadTask?>(null) }
    val picked = post?.media?.indices?.count { it !in excluded } ?: 0
    val videos = post?.media.orEmpty().filterIndexed { index, media ->
        index !in excluded && media.kind == PostMediaKind.VIDEO
    }

    fun submit(target: PostAction, action: suspend () -> String?) {
        pendingAction = target
        enqueueError = null
        scope.launch {
            enqueueError = action()
            pendingAction = null
        }
    }

    RequestNotificationPermission()

    if (longImage) {
        ThreadImageDialog(platform, post, excluded, profile, settings.postAi, generateText) { longImage = false }
    }

    playing?.let { video ->
        MediaPreviewDialog(Uri.parse(video.outputUri), video.title, isVideo = true,
            videoParts = video.videoParts, onDismiss = { playing = null })
    }
    if (post != null) reading?.let { action ->
        val close = { reading = null }
        if (profile == null) {
            AlertDialog(
                onDismissRequest = close,
                title = { Text(action.label) },
                text = { Text("請在「設定 → API 管理 → 貼文整理」選擇 OpenAI 金鑰與文字模型。") },
                confirmButton = { TextButton(onClick = close) { Text("關閉") } },
            )
        } else when (action) {
            ReadingAction.SUMMARY -> PostSummaryDialog(post, profile, settings.postAi, close)
            ReadingAction.TRANSLATE -> PostTranslationDialog(post, profile, settings.postAi, generateText, close)
            ReadingAction.ASK -> PostQuestionDialog(post, profile, settings.postAi, generateText, close)
            ReadingAction.HIGHLIGHTS -> PostHighlightsDialog(post, profile, settings.postAi, generateText, close)
        }
    }
    PickerDialog(onClose = { if (!busy) onClose() }) {
        LazyColumn(
            modifier = Modifier.weight(1f, fill = false),
            contentPadding = PaddingValues(20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item { PickerHeader("$platform 貼文", onClose = { if (!busy) onClose() }) }
            if (previous != null || downloaded != null || downloading) item {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    if (previous != null) {
                        TextButton(onClick = { context.startActivity(PostMarkdownActivity.intent(context, previous.id)) }) {
                            Text("開啟上次備份")
                        }
                    }
                    if (downloaded != null) {
                        TextButton(onClick = { playing = downloaded }) { Text("播放最近下載") }
                    } else if (downloading) {
                        Text("已有影片在佇列中", style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
            if (result == null) item {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp)
                    Text("正在讀取貼文…")
                }
            }
            result?.exceptionOrNull()?.let {
                item {
                    Text(it.localizedMessage?.take(350) ?: "無法讀取貼文", color = MaterialTheme.colorScheme.error)
                    TextButton(onClick = {
                        excluded = intArrayOf()
                        attempt++
                    }) { Text("重試") }
                }
            }
            if (post != null) {
                val threaded = post.entries.size > 1
                if (post.entries.isEmpty()) {
                    post.author?.let { author -> item { Text(author, style = MaterialTheme.typography.titleMedium) } }
                    if (post.text.isNotBlank()) item { PreviewBody(post.text) }
                    post.article?.let { article -> item { Text(article.title, style = MaterialTheme.typography.titleMedium) } }
                }
                post.interruptionLabel?.let { warning -> item { Text(warning, color = MaterialTheme.colorScheme.error) } }
                if (post.media.isNotEmpty()) item {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text("媒體 · 已選 $picked / ${post.media.size}", modifier = Modifier.weight(1f))
                        TextButton(
                            onClick = {
                                excluded = if (picked < post.media.size) intArrayOf() else post.media.indices.toList().toIntArray()
                            },
                            enabled = !busy,
                        ) { Text(if (picked < post.media.size) "全選" else "取消全選") }
                    }
                }
                fun LazyListScope.mediaRows(items: List<PostMedia>, offset: Int, prefix: String) {
                    itemsIndexed(items) { position, media ->
                        val index = offset + position
                        val checked = index !in excluded
                        val isImage = media.kind == PostMediaKind.IMAGE
                        val previewUrl = media.thumbnailUrl ?: media.url.takeIf { isImage }
                        val fallbackIcon = if (isImage) Icons.Filled.Image else Icons.Filled.Videocam
                        val earlier = items.subList(0, position).count { it.kind == media.kind }
                        val name = "$prefix${if (isImage) "圖片" else "影片"} ${earlier + 1}"
                        Row(
                            Modifier.fillMaxWidth()
                                .toggleable(checked, enabled = !busy, role = Role.Checkbox) {
                                    excluded = if (it) excluded.filter { item -> item != index }.toIntArray() else excluded + index
                                }.padding(vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Checkbox(checked, onCheckedChange = null)
                            if (previewUrl != null && postHttpsUri(previewUrl) != null) {
                                AsyncImage(
                                    model = previewUrl,
                                    contentDescription = null,
                                    contentScale = ContentScale.Crop,
                                    modifier = Modifier.size(48.dp).clip(RoundedCornerShape(6.dp)),
                                    placeholder = rememberVectorPainter(fallbackIcon),
                                    error = rememberVectorPainter(fallbackIcon),
                                )
                            } else {
                                Icon(fallbackIcon, null, Modifier.size(48.dp))
                            }
                            Text(name, modifier = Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
                            if (isImage) PostImageTextButton(media, name, !busy)
                            else PostVideoTranscriptButton(post, media, name, !busy, archives)
                        }
                    }
                }
                if (post.entries.isEmpty()) mediaRows(post.media, 0, "")
                val labels = post.entries.mapIndexed { index, entry -> entry.id to postEntryLabel(index) }.toMap()
                var offset = 0
                post.entries.forEachIndexed { index, entry ->
                    val label = labels.getValue(entry.id)
                    item(key = entry.id) {
                        if (index > 0) HorizontalDivider(Modifier.padding(bottom = 12.dp))
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            val parent = entry.replyTo?.let { labels[it] ?: it }
                            if (threaded || parent != null) {
                                Text(
                                    if (parent == null) label else "$label · 回覆$parent",
                                    style = MaterialTheme.typography.labelLarge,
                                    color = MaterialTheme.colorScheme.primary,
                                )
                            }
                            PreviewByline(entry.author, entry.publishedAt, entry.sourceUrl)
                            if (entry.text.isNotBlank()) PreviewBody(entry.text)
                            entry.quote?.let { quote ->
                                Surface(shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.surfaceContainerHigh) {
                                    Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                        Text("引用", style = MaterialTheme.typography.labelLarge)
                                        PreviewByline(quote.author, quote.publishedAt, quote.sourceUrl)
                                        if (quote.text.isNotBlank()) PreviewBody(quote.text)
                                    }
                                }
                            }
                        }
                    }
                    val prefix = if (threaded) "$label · " else ""
                    mediaRows(entry.media, offset, prefix)
                    offset += entry.media.size
                    entry.article?.let { article ->
                        item { Text(article.title, style = MaterialTheme.typography.titleMedium) }
                        mediaRows(entry.articleMedia, offset, "${prefix}文章")
                        offset += entry.articleMedia.size
                    }
                }
            }
        }
        HorizontalDivider()
        Column(Modifier.padding(horizontal = 20.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            if (post == null) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = onDownload, modifier = Modifier.weight(1f)) { Text("選擇下載格式") }
                    OutlinedButton(onClick = onTranscribe, modifier = Modifier.weight(1f)) { Text("轉文字") }
                }
                return@Column
            }
            val quality = checkNotNull(chosenQuality)
            if (showNote) {
                val focus = remember { FocusRequester() }
                OutlinedTextField(
                    value = note,
                    onValueChange = { if (it.length <= PostBackupWorker.NOTE_LIMIT) note = it },
                    label = { Text("我的備註") },
                    maxLines = 3,
                    enabled = !busy,
                    modifier = Modifier.fillMaxWidth().focusRequester(focus),
                )
                LaunchedEffect(focus) { focus.requestFocus() }
            }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.weight(1f)) {
                    if (videos.isNotEmpty()) {
                        OptionDropdown(
                            options = VideoQuality.entries.map { it.maxHeight?.let { height -> "${height}p" } ?: "最佳畫質" },
                            chosen = quality.ordinal,
                            onChoose = { chosenQuality = VideoQuality.entries[it] },
                            enabled = !busy,
                        )
                    } else if (post.media.isNotEmpty() && picked == 0) {
                        Text("不含附件", style = MaterialTheme.typography.labelLarge)
                    }
                }
                if (!showNote) {
                    TextButton(onClick = { showNote = true }, enabled = !busy) { Text("加入備註") }
                }
                if (!busy) {
                    val focus = LocalFocusManager.current
                    LibraryMenu("更多操作", buildList {
                        if (post.entries.size > 1) add("串文轉長圖" to {
                            focus.clearFocus()
                            longImage = true
                        })
                        PostLifetime.entries.forEach { lifetime ->
                            add(lifetime.label to {
                                submit(PostAction.SAVE_LATER) { onSaveLater(post, lifetime) }
                            })
                        }
                        val hasText = post.text.isNotBlank() || post.article != null
                        for (action in ReadingAction.entries) {
                            val available = when (action) {
                                ReadingAction.TRANSLATE -> hasText || post.media.any { it.kind == PostMediaKind.IMAGE }
                                ReadingAction.SUMMARY -> hasText && profile != null
                                ReadingAction.ASK, ReadingAction.HIGHLIGHTS -> hasText
                            }
                            if (available) add(action.label to { reading = action })
                        }
                        add("選擇其他下載格式" to onDownload)
                        if (post.media.none { it.kind == PostMediaKind.VIDEO }) add("轉文字" to onTranscribe)
                    })
                }
            }
            enqueueError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    onClick = {
                        submit(PostAction.BACKUP) { onBackup(post, note.takeIf(String::isNotBlank), post.mediaSelection(excluded), quality) }
                    },
                    enabled = !busy && (post.hasContent || picked > 0),
                    modifier = Modifier.weight(1f).heightIn(min = 52.dp),
                    contentPadding = PaddingValues(horizontal = 8.dp),
                ) {
                    Text(when {
                        pendingAction == PostAction.BACKUP -> "排程中…"
                        previous != null -> "另存一份"
                        else -> "儲存貼文"
                    })
                }
                if (videos.isNotEmpty()) {
                    OutlinedButton(
                        onClick = { submit(PostAction.DOWNLOAD) { onDownloadVideos(post.copy(media = videos), quality) } },
                        enabled = !busy,
                        modifier = Modifier.weight(1f).heightIn(min = 52.dp),
                        contentPadding = PaddingValues(horizontal = 8.dp),
                    ) {
                        Text(when {
                            pendingAction == PostAction.DOWNLOAD -> "排程中…"
                            videos.size == 1 -> "只下載影片"
                            else -> "只下載 ${videos.size} 部影片"
                        })
                    }
                }
            }
        }
    }
}

@Composable
private fun PreviewByline(author: String?, publishedAt: String?, source: String?) {
    author?.let { Text(it, style = MaterialTheme.typography.titleMedium) }
    publishedAt?.let { Text(it.postDateLabel(), style = MaterialTheme.typography.bodySmall) }
    source?.let {
        SelectionContainer { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
    }
}

@Composable
private fun PreviewBody(text: String) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    var truncated by remember { mutableStateOf(false) }
    Column {
        Text(
            text,
            style = MaterialTheme.typography.bodyMedium,
            maxLines = if (expanded) Int.MAX_VALUE else 4,
            overflow = TextOverflow.Ellipsis,
            onTextLayout = { truncated = it.hasVisualOverflow },
        )
        if (truncated || expanded) {
            TextButton(onClick = { expanded = !expanded }) {
                Text(if (expanded) "收合" else "展開全文")
            }
        }
    }
}

@Composable
private fun PostSummaryDialog(post: SocialPost, profile: ApiProfile, config: PostAiConfig, close: () -> Unit) {
    var attempt by remember { mutableIntStateOf(0) }
    val result by produceState<Result<String>?>(null, attempt) {
        value = null
        val text = post.readingParagraphs().joinToString("\n\n") { it.text }
        value = try {
            Result.success(ApiClient.summarizePost(profile, config, text))
        } catch (e: IOException) {
            Result.failure(e)
        }
    }
    AlertDialog(
        onDismissRequest = close,
        title = { Text("貼文整理") },
        text = {
            val summary = result
            if (summary == null) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp)
                    Text("整理中…")
                }
            } else {
                summary.fold(
                    onSuccess = { SelectionContainer { Text(it, modifier = Modifier.verticalScroll(rememberScrollState())) } },
                    onFailure = { Text(it.message ?: "無法整理貼文", color = MaterialTheme.colorScheme.error) },
                )
            }
        },
        confirmButton = { TextButton(onClick = close) { Text(if (result == null) "取消" else "關閉") } },
        dismissButton = {
            if (result?.isFailure == true) TextButton(onClick = { attempt++ }) { Text("重試") }
        },
    )
}
