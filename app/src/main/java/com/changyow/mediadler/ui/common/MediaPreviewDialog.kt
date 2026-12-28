package com.changyow.mediadler.ui.common

import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeContent
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.ZoomIn
import androidx.compose.material.icons.filled.ZoomOut
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.layout.positionOnScreen
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import coil.compose.AsyncImage
import coil.request.CachePolicy
import coil.request.ImageRequest
import coil.size.Precision
import coil.size.Scale
import com.changyow.mediadler.core.model.VideoPart
import com.changyow.mediadler.core.transcribe.TranscriptSegment
import kotlinx.coroutines.delay

@Composable
internal fun MediaPreviewDialog(
    uri: Uri,
    label: String,
    isVideo: Boolean,
    startMs: Int = 0,
    subtitles: List<TranscriptSegment> = emptyList(),
    videoParts: List<VideoPart> = emptyList(),
    onDismiss: () -> Unit,
) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val density = LocalDensity.current
    val host = LocalView.current.rootView
    val hostInsets = if (isVideo) WindowInsets.safeContent else WindowInsets.safeDrawing
    var dialogBottomOffset by remember(host, isVideo) { mutableFloatStateOf(0f) }
    val bottomInset = with(density) { (hostInsets.getBottom(this) + dialogBottomOffset).coerceAtLeast(0f).toDp() }
    val zoom = remember(uri) { MediaPreviewZoom() }
    var failed by remember(uri) { mutableStateOf(false) }
    var video by remember(uri) { mutableStateOf<PreviewVideoView?>(null) }
    var duration by remember(uri) { mutableIntStateOf(0) }
    var position by remember(uri, startMs) { mutableIntStateOf(startMs) }
    var playing by remember(uri) { mutableStateOf(false) }
    val mediaLabel = if (isVideo) "影片" else "圖片"

    DisposableEffect(video, lifecycle) {
        val player = video
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_STOP) player?.pause() }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    LaunchedEffect(video, playing) {
        val player = video ?: return@LaunchedEffect
        if (playing) {
            while (true) {
                position = player.position
                delay(250)
            }
        }
    }
    LaunchedEffect(zoom.viewport, zoom.contentSize) { zoom.transform(zoom.scale) }

    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(
        usePlatformDefaultWidth = false,
        decorFitsSystemWindows = false,
    )) {
        Surface(modifier = Modifier.fillMaxSize(), color = Color.Black, contentColor = Color.White) {
            Column(
                Modifier.fillMaxSize()
                    .onGloballyPositioned { dialog ->
                        if (isVideo) {
                            val location = IntArray(2)
                            host.getLocationOnScreen(location)
                            val hostBottom = location[1] + host.height
                            dialogBottomOffset = dialog.positionOnScreen().y + dialog.size.height - hostBottom
                        }
                    }
                    .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal))
                    .padding(bottom = bottomInset),
            ) {
                Row(
                    Modifier.fillMaxWidth().padding(start = 20.dp, end = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        label,
                        modifier = Modifier.weight(1f),
                        style = MaterialTheme.typography.titleMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    IconButton(onClick = { zoom.transform(zoom.scale / 2f) }, enabled = zoom.ready && zoom.scale > 1f) {
                        Icon(Icons.Filled.ZoomOut, contentDescription = "縮小$mediaLabel")
                    }
                    IconButton(onClick = { zoom.transform(zoom.scale * 2f) }, enabled = zoom.ready && zoom.scale < MAX_PREVIEW_ZOOM) {
                        Icon(Icons.Filled.ZoomIn, contentDescription = "放大$mediaLabel")
                    }
                    IconButton(onClick = onDismiss) { Icon(Icons.Filled.Close, contentDescription = "關閉$mediaLabel") }
                }
                Box(
                    Modifier.weight(1f).fillMaxWidth().clipToBounds().onSizeChanged { zoom.viewport = it },
                    contentAlignment = Alignment.Center,
                ) {
                    if (isVideo) {
                        key(uri, videoParts, startMs) {
                            val videoLayout = if (zoom.ready) with(density) {
                                Modifier.size((zoom.contentSize.width * zoom.fitScale).toDp(), (zoom.contentSize.height * zoom.fitScale).toDp())
                            } else Modifier.fillMaxSize()
                            AndroidView(
                                modifier = videoLayout.previewTransform(zoom),
                                factory = { context ->
                                    PreviewVideoView(
                                        context,
                                        uri,
                                        videoParts,
                                        startMs = startMs,
                                        canPlay = { lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) },
                                        onSize = { zoom.contentSize = it },
                                        onDuration = { duration = it },
                                        onPosition = { position = it },
                                        onPlaying = { playing = it },
                                        onFailure = { failed = true },
                                    ).also { video = it }
                                },
                                onRelease = PreviewVideoView::release,
                            )
                        }
                    } else {
                        PreviewImage(uri, label, zoom, onFailure = { failed = true })
                    }
                    when {
                        failed -> Text(if (isVideo) "無法播放這個影片" else "無法顯示這張圖片")
                        !zoom.ready && (!isVideo || duration == 0) -> CircularProgressIndicator(color = Color.White)
                    }
                    if (!failed && subtitles.isNotEmpty()) {
                        val cue = subtitles.lastOrNull { cue ->
                            val start = cue.startMs ?: return@lastOrNull false
                            position >= start && position < requireNotNull(cue.endMs)
                        }
                        if (cue != null) Text(
                            cue.originalText ?: cue.text,
                            modifier = Modifier.align(Alignment.BottomCenter).padding(12.dp)
                                .background(Color.Black.copy(alpha = 0.75f)).padding(8.dp),
                            color = Color.White,
                        )
                    }
                    Box(Modifier.matchParentSize()
                        .pointerInput(zoom) {
                            detectTransformGestures { centroid, pan, scale, _ -> zoom.transform(zoom.scale * scale, centroid, pan) }
                        }
                        .pointerInput(zoom) {
                            detectTapGestures(onDoubleTap = { anchor -> zoom.transform(if (zoom.scale > 1f) 1f else 2f, anchor) })
                        })
                }
                if (isVideo && video != null && !failed && duration > 0) {
                    PlaybackControls(
                        playing = playing,
                        position = position,
                        duration = duration,
                        onToggle = { if (playing) video?.pause() else video?.play() },
                        onSeek = { video?.seek(it) },
                    )
                }
            }
        }
    }
}

@Composable
private fun PreviewImage(uri: Uri, label: String, zoom: MediaPreviewZoom, onFailure: () -> Unit) {
    val context = LocalContext.current
    val request = remember(uri, context) {
        ImageRequest.Builder(context)
            .data(uri)
            .size(PREVIEW_MAX_PIXELS)
            .precision(Precision.EXACT)
            .scale(Scale.FIT)
            .diskCachePolicy(CachePolicy.DISABLED)
            .build()
    }
    AsyncImage(
        model = request,
        contentDescription = label,
        contentScale = ContentScale.Fit,
        onSuccess = { image ->
            val drawable = image.result.drawable
            zoom.contentSize = IntSize(drawable.intrinsicWidth.coerceAtLeast(1), drawable.intrinsicHeight.coerceAtLeast(1))
        },
        onError = { onFailure() },
        modifier = Modifier.fillMaxSize().previewTransform(zoom),
    )
}

private fun Modifier.previewTransform(zoom: MediaPreviewZoom): Modifier = graphicsLayer {
    scaleX = zoom.scale
    scaleY = zoom.scale
    translationX = zoom.offset.x
    translationY = zoom.offset.y
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun PlaybackControls(playing: Boolean, position: Int, duration: Int, onToggle: () -> Unit, onSeek: (Int) -> Unit) {
    var scrubPosition by remember { mutableStateOf<Float?>(null) }
    var trackWidth by remember { mutableIntStateOf(0) }
    val direction = LocalLayoutDirection.current
    val displayPosition = scrubPosition ?: position.coerceIn(0, duration).toFloat()
    Row(
        Modifier.fillMaxWidth().padding(start = 4.dp, end = 20.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconButton(onClick = onToggle) {
            Icon(
                if (playing) Icons.Filled.Pause else Icons.Filled.PlayArrow,
                contentDescription = if (playing) "暫停" else "播放",
            )
        }
        Slider(
            value = displayPosition,
            onValueChange = { scrubPosition = it },
            onValueChangeFinished = {
                scrubPosition?.let { onSeek(it.toInt()) }
                scrubPosition = null
            },
            valueRange = 0f..duration.toFloat(),
            track = { SliderDefaults.Track(it, Modifier.onSizeChanged { size -> trackWidth = size.width }) },
            modifier = Modifier.weight(1f).semantics { contentDescription = "播放進度" }
                .pointerInput(duration, direction, onSeek) {
                    awaitEachGesture {
                        awaitFirstDown(pass = PointerEventPass.Initial)
                        val up = waitForUpOrCancellation(PointerEventPass.Initial) ?: return@awaitEachGesture
                        val width = trackWidth
                        if (width == 0) return@awaitEachGesture
                        up.consume()
                        val x = if (direction == LayoutDirection.Rtl) size.width - up.position.x else up.position.x
                        val fraction = ((x - (size.width - width) / 2f) / width).coerceIn(0f, 1f)
                        onSeek((fraction * duration).toInt())
                    }
                },
        )
        Text(
            "${playbackTime(displayPosition.toInt(), duration)} / ${playbackTime(duration, duration)}",
            modifier = Modifier.padding(start = 12.dp),
            style = MaterialTheme.typography.labelMedium,
        )
    }
}

internal fun playbackTime(milliseconds: Int, duration: Int): String {
    val seconds = milliseconds / 1000
    val durationHours = duration / 3_600_000
    val hours = (seconds / 3600).toString().padStart(durationHours.toString().length, '0')
    val minutes = ((seconds / 60) % 60).toString().padStart(if (duration >= 600_000) 2 else 1, '0')
    val remainder = (seconds % 60).toString().padStart(2, '0')
    return if (durationHours == 0) "$minutes:$remainder" else "$hours:$minutes:$remainder"
}

private class MediaPreviewZoom {
    var viewport by mutableStateOf(IntSize.Zero)
    var contentSize by mutableStateOf(IntSize.Zero)
    var scale by mutableFloatStateOf(1f)
        private set
    var offset by mutableStateOf(Offset.Zero)
        private set

    val ready: Boolean
        get() = viewport.width > 0 && viewport.height > 0 && contentSize.width > 0 && contentSize.height > 0
    val fitScale: Float
        get() = if (ready) minOf(viewport.width.toFloat() / contentSize.width, viewport.height.toFloat() / contentSize.height) else 1f
    private val center: Offset
        get() = Offset(viewport.width / 2f, viewport.height / 2f)

    fun transform(newScale: Float, anchor: Offset = center, pan: Offset = Offset.Zero) {
        if (!ready) return
        val clamped = newScale.coerceIn(1f, MAX_PREVIEW_ZOOM)
        val ratio = clamped / scale
        val fittedZoom = fitScale * clamped
        val maxX = ((contentSize.width * fittedZoom - viewport.width) / 2f).coerceAtLeast(0f)
        val maxY = ((contentSize.height * fittedZoom - viewport.height) / 2f).coerceAtLeast(0f)
        val target = offset * ratio + (anchor - center) * (1f - ratio) + pan
        offset = Offset(target.x.coerceIn(-maxX, maxX), target.y.coerceIn(-maxY, maxY))
        scale = clamped
    }
}

private const val MAX_PREVIEW_ZOOM = 5f
private const val PREVIEW_MAX_PIXELS = 3072
