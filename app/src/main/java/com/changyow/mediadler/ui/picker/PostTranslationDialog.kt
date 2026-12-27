package com.changyow.mediadler.ui.picker

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.changyow.mediadler.core.model.ApiProfile
import com.changyow.mediadler.core.model.PostAiConfig
import com.changyow.mediadler.data.post.SocialPost
import java.io.IOException

@Composable
internal fun PostTranslationDialog(
    post: SocialPost,
    profile: ApiProfile?,
    config: PostAiConfig,
    generate: suspend (ApiProfile, PostAiConfig, String, String) -> String,
    close: () -> Unit,
) {
    if (profile == null) {
        AlertDialog(
            onDismissRequest = close,
            title = { Text("翻譯整篇") },
            text = { Text("請在「設定 → API 管理 → 貼文整理」選擇 OpenAI 金鑰與文字模型。") },
            confirmButton = { TextButton(onClick = close) { Text("關閉") } },
        )
        return
    }
    val paragraphs = remember(post) { post.translationParagraphs() }
    var excluded by remember { mutableStateOf(emptySet<Int>()) }
    val selected = remember(paragraphs, excluded) { paragraphs.filterNot { it.id in excluded } }
    val translated = remember { mutableStateMapOf<Int, String>() }
    var attempt by remember { mutableIntStateOf(0) }
    var error by remember(attempt) { mutableStateOf<String?>(null) }
    var compare by remember { mutableStateOf(true) }
    val list = rememberLazyListState()
    val lastSourceLine = remember { mutableMapOf<Int, Int>() }
    val selecting = attempt == 0
    val loading = !selecting && error == null && translated.size < selected.size
    LaunchedEffect(attempt) {
        if (selecting) return@LaunchedEffect
        try {
            translatePost(selected, translated) { input, instructions -> generate(profile, config, input, instructions) }
        } catch (failure: IOException) {
            error = failure.message ?: "翻譯失敗"
        }
    }
    PickerDialog(onClose = close) {
        Column(Modifier.padding(start = 20.dp, top = 16.dp, end = 12.dp, bottom = 8.dp)) {
            PickerHeader(if (selecting) "翻譯整篇" else if (compare) "繁中對照" else "原文", onClose = close)
        }
        HorizontalDivider()
        LazyColumn(
            modifier = Modifier.weight(1f, fill = false),
            state = list,
            contentPadding = PaddingValues(horizontal = 20.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            items(paragraphs, key = { it.id }) { paragraph ->
                val style = if (paragraph.isTitle) MaterialTheme.typography.titleMedium else MaterialTheme.typography.bodyLarge
                if (selecting) {
                    val included = paragraph.id !in excluded
                    Row(
                        Modifier.fillMaxWidth().toggleable(included, role = Role.Checkbox) {
                            excluded = if (it) excluded - paragraph.id else excluded + paragraph.id
                        }.padding(vertical = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Checkbox(included, onCheckedChange = null)
                        Text(paragraph.text, style = style)
                    }
                } else {
                    val translation = translated[paragraph.id].takeIf { compare }
                    SelectionContainer {
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(
                                paragraph.text, style = style,
                                onTextLayout = { lastSourceLine[paragraph.id] = it.getLineTop(it.lineCount - 1).toInt() },
                                color = if (translation == null) MaterialTheme.colorScheme.onSurface
                                else MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            if (translation != null) Text(translation, style = style)
                        }
                    }
                }
            }
        }
        if (loading) LinearProgressIndicator(modifier = Modifier.fillMaxWidth()) else HorizontalDivider()
        Column(Modifier.padding(horizontal = 20.dp, vertical = 12.dp)) {
            if (selecting) {
                Text("只傳送所選文字到 ${profile.name}（${config.model}），可能產生費用。", style = MaterialTheme.typography.bodyMedium)
            }
            error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                if (selecting) {
                    Text("已選 ${selected.size} / ${paragraphs.size} 段", Modifier.weight(1f))
                    TextButton(onClick = close) { Text("取消") }
                    Button(onClick = { attempt++ }, enabled = selected.isNotEmpty()) { Text("送出") }
                } else {
                    Text("${translated.size} / ${selected.size} 段", Modifier.weight(1f))
                    if (translated.isNotEmpty()) TextButton(onClick = {
                        val index = list.firstVisibleItemIndex
                        val offset = list.firstVisibleItemScrollOffset
                        val lastLine = lastSourceLine.getValue(paragraphs[index].id)
                        list.requestScrollToItem(index, if (compare) minOf(offset, lastLine) else offset)
                        compare = !compare
                    }) { Text(if (compare) "只看原文" else "顯示對照") }
                    if (loading) TextButton(onClick = close) { Text("取消") }
                    if (error != null) Button(onClick = { attempt++ }) { Text("補譯缺段") }
                }
            }
        }
    }
}
