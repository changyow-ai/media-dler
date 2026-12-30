package com.changyow.mediadler.ui.post

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.changyow.mediadler.PostMarkdownActivity
import com.changyow.mediadler.appContainer
import com.changyow.mediadler.core.model.ApiProfile
import com.changyow.mediadler.core.model.PostAiConfig
import com.changyow.mediadler.data.api.ApiClient
import com.changyow.mediadler.data.post.PostArchive
import com.changyow.mediadler.data.semantic.SemanticHit
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

private sealed interface QuestionStep {
    data class Editing(val message: String? = null) : QuestionStep
    data object Searching : QuestionStep
    data class Review(
        val matches: List<SemanticHit>,
        val selected: Set<SemanticHit> = emptySet(),
        val error: String? = null,
    ) : QuestionStep
    data object Asking : QuestionStep
    data class Answered(val items: List<LibraryAnswer>) : QuestionStep
}

@Composable
internal fun LibraryQuestionDialog(
    rows: List<ArchiveListItem>,
    archives: List<PostArchive>,
    search: SemanticSearch,
    generate: suspend (ApiProfile, PostAiConfig, String, String) -> String = ApiClient::generateText,
    close: () -> Unit,
) {
    val context = LocalContext.current
    val settings by context.appContainer.settingsRepository.settings.collectAsStateWithLifecycle(initialValue = null)
    val config = settings ?: return
    val profile = config.postProfile
    val scope = rememberCoroutineScope()
    val saved = remember { rows.associateBy { it.location.key } }
    val managed = remember { archives }
    var question by remember { mutableStateOf("") }
    var step by remember { mutableStateOf<QuestionStep>(QuestionStep.Editing()) }
    val current = step
    AlertDialog(
        onDismissRequest = close,
        title = { Text(when (current) {
            is QuestionStep.Editing -> "向收藏庫提問"
            QuestionStep.Searching -> "正在搜尋收藏…"
            is QuestionStep.Review -> "請至少選一段原文"
            QuestionStep.Asking -> "正在整理回答…"
            is QuestionStep.Answered -> "收藏庫回答"
        }) },
        text = {
            if (profile == null) {
                Text("請在「設定 → API 管理 → 貼文整理」選擇 OpenAI 金鑰與文字模型。")
                return@AlertDialog
            }
            key(current::class) {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    if (current !is QuestionStep.Editing) Text(question, style = MaterialTheme.typography.titleMedium)
                    when (current) {
                        is QuestionStep.Editing -> {
                            OutlinedTextField(
                                question, { question = it; step = QuestionStep.Editing() },
                                modifier = Modifier.fillMaxWidth(),
                                label = { Text("想問什麼？") },
                                placeholder = { Text("之前收藏過哪些自架相簿方案？") },
                                maxLines = 4,
                            )
                            Text("先在手機搜尋所有可讀的貼文與 X 文章。確認段落後才會送出問題和原文，不含備註。")
                            current.message?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                        }
                        QuestionStep.Searching, QuestionStep.Asking -> LinearProgressIndicator(Modifier.fillMaxWidth())
                        is QuestionStep.Review -> {
                            Text("只將問題和勾選的段落傳送到 ${profile.name}（${config.postAi.model}），可能產生費用。")
                            current.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                            for (hit in current.matches) {
                                val checked = hit in current.selected
                                Row(
                                    Modifier.fillMaxWidth().toggleable(checked, role = Role.Checkbox) {
                                        val review = step as? QuestionStep.Review ?: return@toggleable
                                        val selected = review.selected
                                        val updated = if (hit in selected) selected - hit else selected + hit
                                        step = review.copy(selected = updated, error = null)
                                    },
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                                ) {
                                    Checkbox(checked, onCheckedChange = null)
                                    Text(hit.text, Modifier.padding(vertical = 12.dp))
                                }
                            }
                        }
                        is QuestionStep.Answered -> {
                            if (current.items.isEmpty()) Text("所選原文資訊不足，無法回答這個問題。")
                            for (item in current.items) {
                                HorizontalDivider()
                                SelectionContainer { Text(item.text, style = MaterialTheme.typography.bodyLarge) }
                                for (hit in item.sources) {
                                    val row = saved.getValue(hit.key)
                                    Row(
                                        Modifier.fillMaxWidth().clickable(onClickLabel = "查看原文") {
                                            val intent = row.location.intent(context)
                                            context.startActivity(PostMarkdownActivity.atMatch(intent, hit.passageHit(), emptyList()))
                                        },
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Column(Modifier.weight(1f)) {
                                            Text(row.title, color = MaterialTheme.colorScheme.primary)
                                            Text(hit.text)
                                        }
                                        Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = null)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            if (profile != null) when (current) {
                is QuestionStep.Editing -> TextButton(enabled = question.isNotBlank(), onClick = {
                    if (step != current) return@TextButton
                    step = QuestionStep.Searching
                    scope.launch {
                        step = try {
                            val matches = search.questionPassages(question.trim(), saved.values.map { it.location }, managed)
                            if (matches.isEmpty()) QuestionStep.Editing("找不到相關原文，請換個關鍵字。")
                            else QuestionStep.Review(matches)
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: Exception) {
                            QuestionStep.Editing("無法搜尋收藏，請稍後再試。")
                        }
                    }
                }) { Text("找出相關段落") }
                is QuestionStep.Review -> TextButton(enabled = current.selected.isNotEmpty(), onClick = {
                    val review = step as? QuestionStep.Review ?: return@TextButton
                    if (review.selected.isEmpty()) return@TextButton
                    step = QuestionStep.Asking
                    scope.launch {
                        step = try {
                            val selected = review.matches.filter { it in review.selected }
                            val answer = askLibrary(question, selected) { input, instructions ->
                                generate(profile, config.postAi, input, instructions)
                            }
                            QuestionStep.Answered(answer)
                        } catch (error: IOException) {
                            review.copy(error = error.message ?: "提問失敗")
                        }
                    }
                }) { Text(if (current.error == null) "送出" else "重試") }
                is QuestionStep.Answered -> TextButton(onClick = close) { Text("關閉") }
                else -> Unit
            }
        },
        dismissButton = {
            when {
                profile == null -> TextButton(onClick = close) { Text("關閉") }
                current is QuestionStep.Answered -> TextButton(onClick = {
                    question = ""
                    step = QuestionStep.Editing()
                }) { Text("再問一題") }
                current is QuestionStep.Review -> TextButton(onClick = { step = QuestionStep.Editing() }) { Text("修改問題") }
                else -> TextButton(onClick = close) { Text("取消") }
            }
        },
    )
}
