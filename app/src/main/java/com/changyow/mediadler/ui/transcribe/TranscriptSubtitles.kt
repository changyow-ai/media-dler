package com.changyow.mediadler.ui.transcribe

import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.changyow.mediadler.TranscribeActivity
import com.changyow.mediadler.appContainer
import com.changyow.mediadler.core.model.TranscribeEngine
import com.changyow.mediadler.core.transcribe.SubtitleVtt
import com.changyow.mediadler.transcribe.TranscriptJob
import com.changyow.mediadler.transcribe.TranscriptionRoute
import com.changyow.mediadler.transcribe.TranscriptionService
import com.changyow.mediadler.ui.common.playbackTime
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun TranscriptSubtitles(job: TranscriptJob) {
    if (job.segments.isEmpty() || job.segments.any { it.startMs == null }) {
        ChooseTimedSource()
        return
    }
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var preview by rememberSaveable(job.id) { mutableStateOf(false) }
    TextButton(onClick = { preview = true }) { Text("原文字幕") }
    if (!preview) return
    val export = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/vtt")) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val result = try {
                withContext(Dispatchers.IO) {
                    val output = context.contentResolver.openOutputStream(uri) ?: throw IOException()
                    output.bufferedWriter().use { it.write(SubtitleVtt.encode(job.segments)) }
                }
                "已匯出原文字幕"
            } catch (_: IOException) {
                "無法寫入字幕檔"
            } catch (_: SecurityException) {
                "沒有權限寫入這個位置"
            }
            Toast.makeText(context, result, Toast.LENGTH_SHORT).show()
        }
    }
    AlertDialog(
        onDismissRequest = { preview = false },
        title = { Text("原文字幕") },
        text = {
            val duration = requireNotNull(job.segments.last().endMs).toInt()
            LazyColumn(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                items(job.segments, key = { it.id }) { cue ->
                    Column {
                        val start = playbackTime(requireNotNull(cue.startMs).toInt(), duration)
                        val end = playbackTime(requireNotNull(cue.endMs).toInt(), duration)
                        Text("$start – $end", style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.primary)
                        Text(cue.originalText ?: cue.text)
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { export.launch("字幕-${job.createdAt}.vtt") }) { Text("匯出 WebVTT") }
        },
        dismissButton = { TextButton(onClick = { preview = false }) { Text("關閉") } },
    )
}

@Composable
private fun ChooseTimedSource() {
    val context = LocalContext.current
    var confirm by rememberSaveable { mutableStateOf(false) }
    val choose = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        val id = context.appContainer.transcriptionManager.enqueue(
            id = "tx-${UUID.randomUUID()}",
            sourceUri = uri.toString(),
            isUrl = false,
            label = TranscribeActivity.displayName(context, uri),
            now = System.currentTimeMillis(),
            confirmedRoute = TranscriptionRoute.onDevice(),
        )
        TranscriptionService.start(context)
        TranscribeActivity.start(context, id)
    }
    TextButton(onClick = { confirm = true }) { Text("重新轉錄") }
    if (!confirm) return
    val settings by context.appContainer.settingsRepository.settings.collectAsStateWithLifecycle(initialValue = null)
    val selected = settings ?: return
    val local = selected.transcribeEngine == TranscribeEngine.ON_DEVICE
    AlertDialog(
        onDismissRequest = { confirm = false },
        title = { Text("選擇影片重新轉錄") },
        text = {
            Text(if (local) "將用 ${selected.transcribeModel.label} 建立新記錄，保留原有逐字稿。模型提供時間碼時可匯出字幕。"
            else "請先在設定改用支援時間碼的裝置端模型，例如 Whisper。")
        },
        confirmButton = {
            if (local) TextButton(onClick = {
                confirm = false
                choose.launch(arrayOf("video/*"))
            }) { Text("選擇影片") }
        },
        dismissButton = { TextButton(onClick = { confirm = false }) { Text("取消") } },
    )
}
