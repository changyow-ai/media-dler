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
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.changyow.mediadler.core.model.ApiProfile
import com.changyow.mediadler.core.model.PostAiConfig
import com.changyow.mediadler.data.post.SocialPost
import java.io.IOException

private sealed interface QuestionState {
    data object Editing : QuestionState
    data object Asking : QuestionState
    data class Failed(val reason: String) : QuestionState
    data class Answered(val answer: PostAnswer) : QuestionState
}

@Composable
internal fun PostQuestionDialog(
    post: SocialPost,
    profile: ApiProfile,
    config: PostAiConfig,
    generate: suspend (ApiProfile, PostAiConfig, String, String) -> String,
    close: () -> Unit,
) {
    val paragraphs = remember(post) { post.readingParagraphs() }
    var question by remember { mutableStateOf("") }
    var state by remember { mutableStateOf<QuestionState>(QuestionState.Editing) }
    val current = state
    if (current == QuestionState.Asking) LaunchedEffect(Unit) {
        state = try {
            val answer = askPost(question, paragraphs) { input, instructions -> generate(profile, config, input, instructions) }
            QuestionState.Answered(answer)
        } catch (error: IOException) {
            QuestionState.Failed(error.message ?: "提問失敗")
        }
    }
    AlertDialog(
        onDismissRequest = close,
        title = { Text("直接提問") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                when (current) {
                    QuestionState.Asking -> {
                        Text(question)
                        LinearProgressIndicator(Modifier.fillMaxWidth())
                    }
                    is QuestionState.Answered -> SelectionContainer {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(question, style = MaterialTheme.typography.titleMedium)
                            Text(current.answer.text, style = MaterialTheme.typography.bodyLarge)
                            for ((id, text) in current.answer.sources) {
                                HorizontalDivider()
                                Text("原文第 $id 段", color = MaterialTheme.colorScheme.primary)
                                Text(text)
                            }
                        }
                    }
                    else -> {
                        OutlinedTextField(
                            value = question,
                            onValueChange = {
                                question = it
                                state = QuestionState.Editing
                            },
                            modifier = Modifier.fillMaxWidth(),
                            label = { Text("想問什麼？") },
                            maxLines = 4,
                        )
                        val content = if (post.article == null) "貼文" else "貼文與 X 文章"
                        Text("將問題與${content}全文（共 ${paragraphs.size} 段）傳送到 ${profile.name}（${config.model}），可能產生費用。")
                        if (current is QuestionState.Failed) Text(current.reason, color = MaterialTheme.colorScheme.error)
                    }
                }
            }
        },
        confirmButton = {
            when (current) {
                QuestionState.Asking -> TextButton(onClick = close) { Text("取消") }
                is QuestionState.Answered -> TextButton(onClick = close) { Text("關閉") }
                else -> TextButton(
                    onClick = { state = QuestionState.Asking },
                    enabled = question.isNotBlank() && paragraphs.isNotEmpty(),
                ) { Text(if (current is QuestionState.Failed) "重試" else "送出") }
            }
        },
        dismissButton = {
            if (current is QuestionState.Answered) {
                TextButton(onClick = {
                    question = ""
                    state = QuestionState.Editing
                }) { Text("再問一題") }
            } else if (current != QuestionState.Asking) {
                TextButton(onClick = close) { Text("取消") }
            }
        },
    )
}
