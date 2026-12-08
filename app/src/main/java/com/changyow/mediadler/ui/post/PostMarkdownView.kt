package com.changyow.mediadler.ui.post

import android.net.Uri
import android.widget.MediaController
import android.widget.VideoView
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material.icons.outlined.PlayCircleOutline
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.documentfile.provider.DocumentFile
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import coil.compose.AsyncImage
import com.changyow.mediadler.data.post.PostMarkdownDocument
import com.changyow.mediadler.data.post.isWebLink

@Composable
internal fun PostMarkdownView(document: PostMarkdownDocument) {
    val uriHandler = LocalUriHandler.current
    var videoUri by rememberSaveable(document) { mutableStateOf<String?>(null) }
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
                document.sourceUrl?.takeIf(::isWebLink)?.let { url ->
                    var openError by remember(url) { mutableStateOf(false) }
                    TextButton(onClick = { openError = runCatching { uriHandler.openUri(url) }.isFailure }) {
                        Text("開啟原始貼文")
                    }
                    if (openError) Text("無法開啟原始連結", color = MaterialTheme.colorScheme.error)
                }
            }
            items(document.attachments) { attachment ->
                val uri = attachment.uri
                when {
                    uri == null -> Text("${attachment.label}無法開啟", color = MaterialTheme.colorScheme.error)
                    attachment.isVideo -> OutlinedButton(onClick = { videoUri = uri.toString() }, modifier = Modifier.fillMaxWidth()) {
                        Icon(Icons.Outlined.PlayCircleOutline, contentDescription = null)
                        Text("播放${attachment.label}", modifier = Modifier.padding(start = 8.dp))
                    }
                    else -> AsyncImage(
                        model = uri,
                        contentDescription = attachment.label,
                        modifier = Modifier.fillMaxWidth().heightIn(max = 640.dp),
                        contentScale = ContentScale.Fit,
                    )
                }
            }
        }
    }
    videoUri?.let { VideoDialog(Uri.parse(it), onClose = { videoUri = null }) }
}

@Composable
internal fun PostArchiveFolderView(entries: List<DocumentFile>, onOpen: (DocumentFile) -> Unit) {
    if (entries.isEmpty()) {
        Box(Modifier.fillMaxSize().padding(20.dp), contentAlignment = Alignment.Center) { Text("這個資料夾沒有 Markdown 備份") }
        return
    }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp)) {
        items(entries, key = { it.uri.toString() }) { entry ->
            ListItem(
                headlineContent = { Text(entry.name.orEmpty()) },
                leadingContent = {
                    Icon(if (entry.isDirectory) Icons.Outlined.FolderOpen else Icons.Outlined.Description, contentDescription = null)
                },
                modifier = Modifier.clickable { onOpen(entry) },
            )
        }
    }
}

@Composable
private fun VideoDialog(uri: Uri, onClose: () -> Unit) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var player by remember(uri) { mutableStateOf<VideoView?>(null) }
    var failed by remember(uri) { mutableStateOf(false) }
    var videoAspect by remember(uri) { mutableFloatStateOf(16f / 9f) }
    DisposableEffect(lifecycle, player) {
        val video = player
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_STOP) video?.pause() }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    Dialog(onDismissRequest = onClose) {
        BoxWithConstraints {
            val playerHeight = minOf(maxHeight * 0.75f, 480.dp)
            Surface(shape = MaterialTheme.shapes.large) {
                Column(Modifier.fillMaxWidth().padding(12.dp), horizontalAlignment = Alignment.End) {
                    AndroidView(
                        modifier = Modifier.align(Alignment.CenterHorizontally)
                            .heightIn(max = playerHeight).aspectRatio(videoAspect),
                        factory = { context ->
                            VideoView(context).apply {
                                setMediaController(MediaController(context).also { it.setAnchorView(this) })
                                setOnErrorListener { _, _, _ ->
                                    failed = true
                                    true
                                }
                                setOnPreparedListener { media ->
                                    if (media.videoWidth > 0 && media.videoHeight > 0) {
                                        videoAspect = media.videoWidth.toFloat() / media.videoHeight
                                    }
                                    if (lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) start()
                                }
                                setVideoURI(uri)
                            }.also { player = it }
                        },
                        onRelease = { it.stopPlayback() },
                    )
                    if (failed) Text("無法播放這個影片", color = MaterialTheme.colorScheme.error)
                    TextButton(onClick = onClose) { Text("關閉") }
                }
            }
        }
    }
}
