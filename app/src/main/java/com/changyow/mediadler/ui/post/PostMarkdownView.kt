package com.changyow.mediadler.ui.post

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.PlayCircleOutline
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import com.changyow.mediadler.data.post.PostMarkdownAttachment
import com.changyow.mediadler.data.post.PostMarkdownDocument
import com.changyow.mediadler.data.post.PostMarkdownSection
import com.changyow.mediadler.data.post.PostMetadata
import com.changyow.mediadler.data.post.isWebLink
import com.changyow.mediadler.ui.common.MediaPreviewDialog
import com.changyow.mediadler.ui.transcribe.VideoTranscriptButton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
internal fun EditPostButton(document: PostMarkdownDocument, save: suspend (PostMetadata) -> Unit) {
    var editing by rememberSaveable { mutableStateOf(false) }
    IconButton(onClick = { editing = true }) {
        Icon(Icons.Outlined.Edit, contentDescription = "編輯備註與分類")
    }
    if (!editing) return
    val scope = rememberCoroutineScope()
    var note by rememberSaveable { mutableStateOf(document.note.orEmpty()) }
    var category by rememberSaveable { mutableStateOf(document.category.orEmpty()) }
    var saving by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    val updated = PostMetadata(note.trim().ifEmpty { null }, category.trim().ifEmpty { null })
    AlertDialog(
        onDismissRequest = { if (!saving) editing = false },
        title = { Text("編輯備註與分類") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedTextField(
                    note, { note = it }, label = { Text("我的備註") }, modifier = Modifier.fillMaxWidth(),
                    minLines = 3, maxLines = 6, enabled = !saving,
                )
                OutlinedTextField(
                    category, { category = it }, label = { Text("分類") }, modifier = Modifier.fillMaxWidth(),
                    singleLine = true, enabled = !saving,
                )
                if (failed) Text("無法儲存，請再試一次", color = MaterialTheme.colorScheme.error)
            }
        },
        confirmButton = {
            TextButton(
                enabled = !saving && (updated.note != document.note || updated.category != document.category),
                onClick = {
                    saving = true
                    failed = false
                    scope.launch {
                        try {
                            save(updated)
                            editing = false
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: Exception) {
                            failed = true
                        } finally {
                            saving = false
                        }
                    }
                },
            ) { Text(if (saving) "儲存中…" else "儲存") }
        },
        dismissButton = { TextButton(onClick = { editing = false }, enabled = !saving) { Text("取消") } },
    )
}

@Composable
internal fun PostMarkdownView(
    document: PostMarkdownDocument,
    onOpenArticle: () -> Unit,
    initialSection: Int,
    startMs: Int,
) {
    val uriHandler = LocalUriHandler.current
    var previewIndex by rememberSaveable(document.sections) { mutableStateOf(initialSection.takeIf { it >= 0 }) }
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
        LazyColumn(
            modifier = Modifier.widthIn(max = 760.dp).fillMaxSize(),
            contentPadding = PaddingValues(20.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            item {
                SelectionContainer {
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        document.text.takeIf(String::isNotBlank)?.let { Text(it, style = MaterialTheme.typography.bodyLarge) }
                        document.category?.let { Text(it, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary) }
                        document.note?.let { note ->
                            Surface(color = MaterialTheme.colorScheme.secondaryContainer, shape = MaterialTheme.shapes.medium) {
                                Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    Text("我的備註", style = MaterialTheme.typography.labelLarge)
                                    Text(note)
                                }
                            }
                        }
                        document.author?.let { Text("作者：$it", style = MaterialTheme.typography.bodyMedium) }
                    }
                }
                document.articleTitle?.let { title ->
                    TextButton(onClick = onOpenArticle) { Text("X 文章：$title") }
                }
                document.sourceUrl?.takeIf(::isWebLink)?.let { url ->
                    var openError by remember(url) { mutableStateOf(false) }
                    TextButton(onClick = { openError = runCatching { uriHandler.openUri(url) }.isFailure }) {
                        Text("開啟原始貼文")
                    }
                    if (openError) Text("無法開啟原始連結", color = MaterialTheme.colorScheme.error)
                }
                document.mediaWarning?.let { warning ->
                    Text(warning, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
                }
            }
            itemsIndexed(document.sections) { index, section ->
                when (section) {
                    is PostMarkdownSection.Paragraph -> SelectionContainer {
                        Text(section.text, style = MaterialTheme.typography.bodyLarge)
                    }
                    is PostMarkdownAttachment -> {
                        val uri = section.uri
                        when {
                            uri == null -> Text("${section.label}無法開啟", color = MaterialTheme.colorScheme.error)
                            section.isVideo -> Row(verticalAlignment = Alignment.CenterVertically) {
                                OutlinedButton(onClick = { previewIndex = index }, modifier = Modifier.weight(1f)) {
                                    Icon(Icons.Outlined.PlayCircleOutline, contentDescription = null)
                                    Text("播放${section.label}", modifier = Modifier.padding(start = 8.dp))
                                }
                                VideoTranscriptButton(uri, section.label, document.sourceUrl, document.uniqueVideo,
                                    section.fingerprint, section.publishedUri)
                            }
                            else -> AsyncImage(
                                model = uri,
                                contentDescription = section.label,
                                modifier = Modifier.fillMaxWidth().heightIn(max = 640.dp)
                                    .clickable(onClickLabel = "放大") { previewIndex = index },
                                contentScale = ContentScale.Fit,
                            )
                        }
                    }
                }
            }
        }
    }
    (previewIndex?.let(document.sections::getOrNull) as? PostMarkdownAttachment)?.let { attachment ->
        attachment.uri?.let { uri ->
            MediaPreviewDialog(uri, attachment.label, attachment.isVideo,
                startMs = if (previewIndex == initialSection) startMs else 0,
                onDismiss = { previewIndex = null })
        }
    }
}
