package com.changyow.mediadler.ui.picker

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.changyow.mediadler.core.model.ApiProfile
import com.changyow.mediadler.core.model.PostAiConfig
import com.changyow.mediadler.data.post.SocialPost
import com.changyow.mediadler.data.post.interruptionLabel
import com.changyow.mediadler.data.post.postEntryLabel
import java.io.IOException

@Composable
internal fun PostHighlightsDialog(
    post: SocialPost,
    profile: ApiProfile,
    config: PostAiConfig,
    generate: suspend (ApiProfile, PostAiConfig, String, String) -> String,
    close: () -> Unit,
) {
    val paragraphs = remember(post) { post.readingParagraphs() }
    var attempt by remember { mutableIntStateOf(0) }
    val result by produceState<Result<List<PostHighlight>>?>(null, attempt) {
        if (attempt == 0) return@produceState
        value = null
        value = try {
            Result.success(postHighlights(paragraphs) { input, instructions -> generate(profile, config, input, instructions) })
        } catch (failure: IOException) {
            Result.failure(failure)
        }
    }
    val points = result?.getOrNull()
    val loading = attempt > 0 && result == null
    AlertDialog(
        onDismissRequest = close,
        title = { Text("貼文重點") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                post.interruptionLabel?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                when {
                    loading -> LinearProgressIndicator(Modifier.fillMaxWidth())
                    points != null -> {
                        var expanded by remember { mutableIntStateOf(-1) }
                        val firstIds = remember(paragraphs) {
                            paragraphs.distinctBy { it.entryIndex }.associate { it.entryIndex to it.id }
                        }
                        points.forEachIndexed { index, point ->
                            if (index > 0) HorizontalDivider()
                            Text(point.title, style = MaterialTheme.typography.bodyLarge)
                            if (post.entries.size > 1 || post.threadInterrupted) {
                                ThreadHighlightSources(post, point.sources, firstIds)
                                return@forEachIndexed
                            }
                            val show = expanded == index
                            TextButton(onClick = { expanded = if (show) -1 else index }) {
                                Text(if (show) "收合原文" else "查看原文（${point.sources.size} 段）")
                            }
                            if (show) SelectionContainer {
                                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    for (source in point.sources) {
                                        Text("原文第 ${source.id} 段", color = MaterialTheme.colorScheme.primary)
                                        Text(source.text)
                                    }
                                }
                            }
                        }
                    }
                    else -> {
                        val content = if (post.article == null) "貼文" else "貼文與 X 文章"
                        Text("只傳送${content}文字（共 ${paragraphs.size} 段）到 ${profile.name}（${config.model}），可能產生費用。")
                        result?.exceptionOrNull()?.let { Text(it.message ?: "整理失敗", color = MaterialTheme.colorScheme.error) }
                    }
                }
            }
        },
        confirmButton = {
            if (points != null) TextButton(onClick = close) { Text("關閉") }
            else if (!loading) TextButton(onClick = { attempt++ }, enabled = paragraphs.isNotEmpty()) {
                Text(if (attempt == 0) "送出" else "重試")
            }
        },
        dismissButton = {
            if (points == null) TextButton(onClick = close) { Text("取消") }
        },
    )
}

@Composable
private fun ThreadHighlightSources(post: SocialPost, sources: List<PostParagraph>, firstIds: Map<Int?, Int>) {
    var expanded by remember { mutableIntStateOf(-1) }
    for (source in sources) {
        val index = checkNotNull(source.entryIndex)
        val entry = post.entries[index]
        val number = source.id - firstIds.getValue(index) + 1
        val show = expanded == source.id
        TextButton(onClick = { expanded = if (show) -1 else source.id }) {
            Text("${postEntryLabel(index)} · 第 $number 段")
        }
        if (show) {
            SelectionContainer { Text(source.text) }
            if (entry.sourceUrl != null) PostEntrySource(entry, "開啟原始貼文")
        }
    }
}
