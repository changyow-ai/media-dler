package com.changyow.mediadler.ui.picker

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.Videocam
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import com.changyow.mediadler.core.model.VideoQuality
import com.changyow.mediadler.data.post.PostMediaKind
import com.changyow.mediadler.data.post.SocialPost
import com.changyow.mediadler.data.post.mediaSelection
import com.changyow.mediadler.data.post.postHttpsUri
import com.changyow.mediadler.download.PostBackupWorker
import com.changyow.mediadler.ui.common.RequestNotificationPermission
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
internal fun SocialPostShareSheet(
    platform: String,
    loadPost: suspend () -> SocialPost,
    onBackup: suspend (String?, String?, VideoQuality) -> String?,
    onDownloadVideos: suspend (SocialPost, VideoQuality) -> String?,
    onDownload: () -> Unit,
    onTranscribe: () -> Unit,
    onClose: () -> Unit,
) {
    var note by rememberSaveable { mutableStateOf("") }
    var showNote by rememberSaveable { mutableStateOf(false) }
    var excluded by rememberSaveable { mutableStateOf(intArrayOf()) }
    var videoQuality by rememberSaveable { mutableStateOf(VideoQuality.BEST) }
    var attempt by remember { mutableIntStateOf(0) }
    var busy by remember { mutableStateOf(false) }
    var enqueueError by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    val result by produceState<Result<SocialPost>?>(null, attempt) {
        value = null
        value = try {
            Result.success(loadPost())
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Result.failure(error)
        }
    }
    val post = result?.getOrNull()
    val picked = post?.media?.indices?.count { it !in excluded } ?: 0
    val videos = post?.media.orEmpty().filterIndexed { index, media ->
        index !in excluded && media.kind == PostMediaKind.VIDEO
    }

    fun submit(action: suspend () -> String?) {
        busy = true
        enqueueError = null
        scope.launch {
            enqueueError = action()
            busy = false
        }
    }

    RequestNotificationPermission()

    PickerDialog(onClose = { if (!busy) onClose() }) {
        LazyColumn(
            modifier = Modifier.weight(1f, fill = false),
            contentPadding = PaddingValues(20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item { PickerHeader("$platform 貼文", onClose = { if (!busy) onClose() }) }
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
                post.author?.let { author -> item { Text(author, style = MaterialTheme.typography.titleMedium) } }
                if (post.text.isNotBlank()) item { Text(post.text, style = MaterialTheme.typography.bodyMedium) }
                post.article?.let { article -> item { Text(article.title, style = MaterialTheme.typography.titleMedium) } }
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
                itemsIndexed(post.media) { index, media ->
                    val checked = index !in excluded
                    val isImage = media.kind == PostMediaKind.IMAGE
                    val previewUrl = media.thumbnailUrl ?: media.url.takeIf { isImage }
                    val fallbackIcon = if (isImage) Icons.Filled.Image else Icons.Filled.Videocam
                    val earlier = post.media.subList(0, index).count { it.kind == media.kind }
                    val name = "${if (isImage) "圖片" else "影片"} ${earlier + 1}"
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
                        Column {
                            Text(name, style = MaterialTheme.typography.titleSmall)
                            Text(
                                if (isImage) "內嵌至 Markdown" else "另存為 MP4",
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                    }
                }
            }
        }
        HorizontalDivider()
        Column(Modifier.padding(horizontal = 20.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            if (videos.isNotEmpty()) {
                OptionDropdown(
                    options = VideoQuality.entries.map { quality -> quality.maxHeight?.let { "${it}p" } ?: "最佳畫質" },
                    chosen = videoQuality.ordinal,
                    onChoose = { videoQuality = VideoQuality.entries[it] },
                    enabled = !busy,
                )
            }
            if (post != null) {
                if (showNote) {
                    OutlinedTextField(
                        value = note,
                        onValueChange = { if (it.length <= PostBackupWorker.NOTE_LIMIT) note = it },
                        label = { Text("我的備註") },
                        maxLines = 3,
                        enabled = !busy,
                        modifier = Modifier.fillMaxWidth(),
                    )
                } else {
                    TextButton(onClick = { showNote = true }, enabled = !busy) { Text("加入備註") }
                }
            }
            enqueueError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    onClick = {
                        val ready = checkNotNull(post)
                        submit {
                            onBackup(note.takeIf(String::isNotBlank), ready.mediaSelection(excluded), videoQuality)
                        }
                    },
                    enabled = !busy && post != null && (post.text.isNotBlank() || post.article != null || picked > 0),
                    modifier = Modifier.weight(1f),
                ) { Text(if (busy) "排程中…" else "儲存貼文") }
                if (videos.isNotEmpty()) {
                    OutlinedButton(
                        onClick = {
                            val selected = checkNotNull(post).copy(media = videos)
                            submit { onDownloadVideos(selected, videoQuality) }
                        },
                        enabled = !busy,
                        modifier = Modifier.weight(1f),
                    ) { Text("只下載影片") }
                }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = onDownload, enabled = !busy, modifier = Modifier.weight(1f)) { Text("下載媒體") }
                OutlinedButton(onClick = onTranscribe, enabled = !busy, modifier = Modifier.weight(1f)) { Text("轉文字") }
            }
        }
    }
}
