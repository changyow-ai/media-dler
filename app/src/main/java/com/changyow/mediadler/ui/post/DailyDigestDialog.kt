package com.changyow.mediadler.ui.post

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.changyow.mediadler.appContainer
import com.changyow.mediadler.core.model.ApiProfile
import com.changyow.mediadler.core.model.PostAiConfig
import com.changyow.mediadler.data.post.PostTrackingStore
import com.changyow.mediadler.data.post.SharedPost
import com.changyow.mediadler.ui.picker.PickerDialog
import com.changyow.mediadler.ui.picker.PickerHeader
import java.io.IOException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

private sealed interface DigestState {
    data object Confirm : DigestState
    data object Loading : DigestState
    data object Failed : DigestState
    data class Complete(val topics: List<DigestTopic>) : DigestState
}

@Composable
internal fun DailyDigestDialog(
    tracking: PostTrackingStore,
    today: Map<String, SharedPost>,
    readable: List<SharedPost>,
    generate: suspend (ApiProfile, PostAiConfig, String, String) -> String,
    close: () -> Unit,
) {
    val settings by LocalContext.current.appContainer.settingsRepository.settings.collectAsStateWithLifecycle(initialValue = null)
    val selected = settings ?: return
    val profile = selected.postProfile
    val scope = rememberCoroutineScope()
    var state by remember { mutableStateOf<DigestState>(DigestState.Confirm) }
    val skipped = today.size - readable.size
    val skippedText = if (skipped == 0) null else "略過 ${skipped} 篇沒有文字的分享"
    val completed = state as? DigestState.Complete
    if (completed != null) {
        PickerDialog(close) {
            Column(Modifier.padding(start = 20.dp, top = 16.dp, end = 12.dp, bottom = 8.dp)) {
                PickerHeader("今日摘要", skippedText, close)
            }
            HorizontalDivider()
            LazyColumn(
                modifier = Modifier.weight(1f, fill = false),
                contentPadding = PaddingValues(20.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                for ((index, topic) in completed.topics.withIndex()) {
                    item {
                        if (index > 0) HorizontalDivider(Modifier.padding(vertical = 12.dp))
                        Text("${topic.title} · ${topic.sources.size} 篇", style = MaterialTheme.typography.titleMedium)
                        Text(topic.summary, Modifier.padding(top = 6.dp))
                    }
                    items(topic.sources) { TrackedPostRow(it) }
                }
            }
        }
        return
    }
    val loading = state == DigestState.Loading
    AlertDialog(
        onDismissRequest = close,
        title = { Text(if (loading) "正在整理今日分享…" else "整理今日分享？") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                when {
                    loading -> LinearProgressIndicator(Modifier.fillMaxWidth())
                    profile == null -> Text("請在「設定 → API 管理 → 貼文整理」選擇 OpenAI 金鑰與文字模型。")
                    else -> {
                        Text("只傳送今天 ${readable.size} 篇分享的文字節錄到 ${profile.name}（${selected.postAi.model}），可能產生費用。")
                        skippedText?.let { Text(it) }
                        if (state == DigestState.Failed) Text("無法整理今日分享，請稍後再試。", color = MaterialTheme.colorScheme.error)
                    }
                }
            }
        },
        confirmButton = {
            if (!loading && profile != null) TextButton(onClick = {
                if (state == DigestState.Loading) return@TextButton
                state = DigestState.Loading
                scope.launch {
                    try {
                        if (tracking.posts.first().today != today) return@launch close()
                        val topics = summarizeToday(readable) { text, instructions ->
                            generate(profile, selected.postAi, text, instructions)
                        }
                        if (tracking.posts.first().today != today) return@launch close()
                        state = DigestState.Complete(topics)
                    } catch (_: IOException) {
                        state = DigestState.Failed
                    }
                }
            }) { Text(if (state == DigestState.Failed) "重試" else "開始整理") }
        },
        dismissButton = { TextButton(onClick = close) { Text(if (profile == null) "關閉" else "取消") } },
    )
}
