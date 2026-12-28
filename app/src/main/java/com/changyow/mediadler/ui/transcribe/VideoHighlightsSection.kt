package com.changyow.mediadler.ui.transcribe

import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.changyow.mediadler.appContainer
import com.changyow.mediadler.core.model.ApiProfile
import com.changyow.mediadler.core.model.PostAiConfig
import com.changyow.mediadler.transcribe.TranscriptJob
import com.changyow.mediadler.ui.common.MediaPreviewDialog
import com.changyow.mediadler.ui.common.playbackTime
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
internal fun VideoHighlightsSection(
    job: TranscriptJob,
    video: Uri?,
    openHighlights: Boolean,
    summary: SummaryState?,
    onSummarize: (ApiProfile, PostAiConfig) -> Unit,
    onCancelSummary: () -> Unit,
) {
    var confirm by rememberSaveable(job.id) { mutableStateOf(openHighlights && summary == null) }
    if (confirm) {
        val settings by LocalContext.current.appContainer.settingsRepository.settings.collectAsStateWithLifecycle(initialValue = null)
        settings?.let { selected ->
            val profile = selected.postProfile
            AlertDialog(
                onDismissRequest = { confirm = false },
                title = { Text("看重點") },
                text = {
                    if (profile == null) {
                        Text("請在「設定 → API 管理 → 貼文整理」選擇 OpenAI 金鑰與文字模型。")
                    } else {
                        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            Text(job.label, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            Text(job.text, maxLines = 3, overflow = TextOverflow.Ellipsis)
                            Text("只傳送這份逐字稿的文字（${job.text.length} 字）到 ${profile.name}，使用 ${selected.postAi.model} 整理，可能產生費用。")
                        }
                    }
                },
                confirmButton = {
                    if (profile != null) TextButton(onClick = {
                        confirm = false
                        onSummarize(profile, selected.postAi)
                    }) { Text("送出") }
                },
                dismissButton = {
                    TextButton(onClick = { confirm = false }) { Text(if (profile == null) "關閉" else "取消") }
                },
            )
        }
    }
    when (summary) {
        SummaryState.Loading -> Column {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("整理重點中…", modifier = Modifier.weight(1f))
                TextButton(onClick = onCancelSummary) { Text("取消") }
            }
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        }
        is SummaryState.Ready -> HighlightList(job, video, summary.points)
        else -> {
            if (summary is SummaryState.Failed) Text(summary.reason, color = MaterialTheme.colorScheme.error)
            OutlinedButton(onClick = { confirm = true }) { Text("看重點") }
        }
    }
}

private data class PlayableVideo(val uri: Uri, val duration: Int)

@Composable
private fun HighlightList(job: TranscriptJob, preferred: Uri?, points: List<VideoHighlight>) {
    val context = LocalContext.current
    val video by produceState<PlayableVideo?>(null, job, preferred) {
        if (points.none { it.source.first().startMs != null }) return@produceState
        value = withContext(Dispatchers.IO) {
            listOfNotNull(preferred, Uri.parse(job.sourceUri), Uri.parse(job.mediaUri)).distinct()
                .filter { it.scheme == "content" || it.scheme == "file" }
                .firstNotNullOfOrNull { context.playableVideo(it) }
        }
    }
    var playing by remember(job.id) { mutableStateOf<Int?>(null) }
    val media = video
    if (media != null) playing?.let { start ->
        MediaPreviewDialog(media.uri, job.label, isVideo = true, startMs = start, subtitles = job.segments) {
            playing = null
        }
    }
    Column {
        Text("重點", style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.primary)
        for (point in points) {
            val start = point.source.first().startMs
            if (media == null || start == null || start >= media.duration) {
                Text(point.title, modifier = Modifier.padding(vertical = 8.dp))
                continue
            }
            Row(
                modifier = Modifier.fillMaxWidth().clickable { playing = start.toInt() }
                    .padding(vertical = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(Icons.Filled.PlayArrow, contentDescription = "播放", tint = MaterialTheme.colorScheme.primary)
                Text(playbackTime(start.toInt(), media.duration), color = MaterialTheme.colorScheme.primary)
                Text(point.title)
            }
        }
    }
}

private fun Context.playableVideo(uri: Uri): PlayableVideo? {
    val reader = MediaMetadataRetriever()
    return try {
        reader.setDataSource(this, uri)
        if (reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO) != "yes") return null
        val duration = reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toIntOrNull() ?: return null
        PlayableVideo(uri, duration)
    } catch (_: RuntimeException) {
        null
    } catch (_: IOException) {
        null
    } finally {
        reader.release()
    }
}
