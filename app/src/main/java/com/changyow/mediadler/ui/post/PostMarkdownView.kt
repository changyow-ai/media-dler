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
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.PlayCircleOutline
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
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
import com.changyow.mediadler.data.post.isWebLink
import com.changyow.mediadler.ui.common.MediaPreviewDialog
import com.changyow.mediadler.ui.transcribe.VideoTranscriptButton

@Composable
internal fun PostMarkdownView(
    document: PostMarkdownDocument,
    onOpenArticle: () -> Unit,
    initialSection: Int,
    startMs: Int,
) {
    val uriHandler = LocalUriHandler.current
    var previewIndex by rememberSaveable(document) { mutableStateOf(initialSection.takeIf { it >= 0 }) }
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
