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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.PlayCircleOutline
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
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
import com.changyow.mediadler.data.post.PostArchiveEntry
import com.changyow.mediadler.data.post.PostMarkdownAttachment
import com.changyow.mediadler.data.post.PostMarkdownDocument
import com.changyow.mediadler.data.post.PostMarkdownSection
import com.changyow.mediadler.data.post.PostMetadata
import com.changyow.mediadler.data.post.interruptionLabel
import com.changyow.mediadler.data.post.isWebLink
import com.changyow.mediadler.data.post.postDateLabel
import com.changyow.mediadler.data.post.postEntryLabel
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
    onOpenArticle: (Int) -> Unit,
    initialSection: Int,
    startMs: Int,
) {
    val threaded = document.entries.isNotEmpty()
    var previewIndex by rememberSaveable(document.sections) { mutableStateOf(initialSection.takeIf { it >= 0 }) }
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
        LazyColumn(
            modifier = Modifier.widthIn(max = 760.dp).fillMaxSize(),
            contentPadding = PaddingValues(20.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            if (!threaded || document.category != null || document.note != null || document.mediaWarning != null) item {
                SelectionContainer {
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        if (!threaded && document.text.isNotBlank()) Text(document.text, style = MaterialTheme.typography.bodyLarge)
                        document.category?.let { Text(it, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary) }
                        document.note?.let { note ->
                            Surface(color = MaterialTheme.colorScheme.secondaryContainer, shape = MaterialTheme.shapes.medium) {
                                Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    Text("我的備註", style = MaterialTheme.typography.labelLarge)
                                    Text(note)
                                }
                            }
                        }
                        if (!threaded) document.author?.let { Text("作者：$it", style = MaterialTheme.typography.bodyMedium) }
                    }
                }
                if (!threaded) {
                    document.articleTitle?.let { title ->
                        TextButton(onClick = { onOpenArticle(1) }) { Text("X 文章：$title") }
                    }
                    document.sourceUrl?.takeIf(::isWebLink)?.let { SourceLink(it, "開啟原始貼文") }
                }
                document.mediaWarning?.let { warning ->
                    Text(warning, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
                }
            }
            val labels = document.entries.mapIndexed { index, entry -> entry.id to postEntryLabel(index) }.toMap()
            var offset = 0
            var articles = 0
            document.entries.forEachIndexed { index, entry ->
                item {
                    if (index > 0) HorizontalDivider(Modifier.padding(bottom = 12.dp))
                    ThreadEntry(entry, postEntryLabel(index), entry.replyTo?.let { labels[it] ?: it })
                }
                val start = offset
                items(entry.mediaCount) { position ->
                    val indexInDocument = start + position
                    DocumentSection(document, indexInDocument) { previewIndex = indexInDocument }
                }
                offset += entry.mediaCount
                entry.articleTitle?.let { title ->
                    val number = ++articles
                    item { TextButton(onClick = { onOpenArticle(number) }) { Text("X 文章：$title") } }
                }
            }
            if (document.threadInterrupted) item {
                Text(interruptionLabel(document.entries.size), color = MaterialTheme.colorScheme.error)
            }
            if (!threaded) items(document.sections.size) { index ->
                DocumentSection(document, index) { previewIndex = index }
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

@Composable
private fun ThreadEntry(entry: PostArchiveEntry, label: String, parent: String?) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(
            if (parent == null) label else "$label · 回覆$parent",
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.primary,
        )
        PostContent(entry.author, entry.publishedAt, entry.sourceUrl, entry.text)
        entry.quote?.let { quote ->
            Surface(shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.surfaceContainerHigh) {
                Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("引用", style = MaterialTheme.typography.labelLarge)
                    PostContent(quote.author, quote.publishedAt, quote.sourceUrl, quote.text)
                }
            }
        }
    }
}

@Composable
private fun PostContent(author: String?, publishedAt: String?, source: String?, text: String) {
    author?.let { Text(it, style = MaterialTheme.typography.titleMedium) }
    publishedAt?.let { Text(it.postDateLabel(), style = MaterialTheme.typography.bodySmall) }
    source?.let { SourceLink(it, it) }
    if (text.isNotBlank()) SelectionContainer { Text(text, style = MaterialTheme.typography.bodyLarge) }
}

@Composable
private fun SourceLink(url: String, label: String) {
    val uriHandler = LocalUriHandler.current
    var openError by remember(url) { mutableStateOf(false) }
    TextButton(onClick = { openError = runCatching { uriHandler.openUri(url) }.isFailure }) { Text(label) }
    if (openError) Text("無法開啟原始連結", color = MaterialTheme.colorScheme.error)
}

@Composable
private fun DocumentSection(document: PostMarkdownDocument, index: Int, preview: () -> Unit) {
    when (val section = document.sections[index]) {
        is PostMarkdownSection.Paragraph -> if (section.articleSource == null) SelectionContainer {
            Text(section.text, style = MaterialTheme.typography.bodyLarge)
        } else {
            Text(section.text, style = MaterialTheme.typography.titleLarge)
            SourceLink(section.articleSource, "開啟原始貼文")
        }
        is PostMarkdownAttachment -> {
            val uri = section.uri
            when {
                uri == null -> Text("${section.label}無法開啟", color = MaterialTheme.colorScheme.error)
                section.isVideo -> Row(verticalAlignment = Alignment.CenterVertically) {
                    OutlinedButton(onClick = preview, modifier = Modifier.weight(1f)) {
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
                        .clickable(onClickLabel = "放大", onClick = preview),
                    contentScale = ContentScale.Fit,
                )
            }
        }
    }
}
