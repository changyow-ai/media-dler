package com.changyow.mediadler.ui.post

import android.net.Uri
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ZoomIn
import androidx.compose.material.icons.filled.ZoomOut
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import coil.compose.AsyncImage
import coil.request.CachePolicy
import coil.request.ImageRequest
import coil.size.Precision
import coil.size.Scale

@Composable
internal fun PostImagePreview(uri: Uri, label: String, onDismiss: () -> Unit) {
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
    var viewport by remember(uri) { mutableStateOf(IntSize.Zero) }
    var imageSize by remember(uri) { mutableStateOf(IntSize.Zero) }
    var scale by remember(uri) { mutableFloatStateOf(1f) }
    var offset by remember(uri) { mutableStateOf(Offset.Zero) }
    var failed by remember(uri) { mutableStateOf(false) }
    val ready = viewport != IntSize.Zero && imageSize.width > 0 && imageSize.height > 0
    val center = Offset(viewport.width / 2f, viewport.height / 2f)

    fun transform(newScale: Float, anchor: Offset = center, pan: Offset = Offset.Zero) {
        if (!ready) return
        val clampedScale = newScale.coerceIn(1f, MAX_PREVIEW_ZOOM)
        val ratio = clampedScale / scale
        val fittedZoom = minOf(viewport.width.toFloat() / imageSize.width, viewport.height.toFloat() / imageSize.height)
        val maxX = ((imageSize.width * fittedZoom * clampedScale - viewport.width) / 2f).coerceAtLeast(0f)
        val maxY = ((imageSize.height * fittedZoom * clampedScale - viewport.height) / 2f).coerceAtLeast(0f)
        val target = offset * ratio + (anchor - center) * (1f - ratio) + pan
        offset = Offset(target.x.coerceIn(-maxX, maxX), target.y.coerceIn(-maxY, maxY))
        scale = clampedScale
    }

    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(modifier = Modifier.fillMaxSize(), color = Color.Black, contentColor = Color.White) {
            Column(Modifier.fillMaxSize()) {
                Row(Modifier.fillMaxWidth().padding(start = 20.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(label, modifier = Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                    IconButton(onClick = { transform(scale / 2f) }, enabled = ready && scale > 1f) {
                        Icon(Icons.Filled.ZoomOut, contentDescription = "縮小圖片")
                    }
                    IconButton(onClick = { transform(scale * 2f) }, enabled = ready && scale < MAX_PREVIEW_ZOOM) {
                        Icon(Icons.Filled.ZoomIn, contentDescription = "放大圖片")
                    }
                    IconButton(onClick = onDismiss) { Icon(Icons.Filled.Close, contentDescription = "關閉圖片") }
                }
                Box(
                    Modifier.weight(1f).fillMaxWidth().clipToBounds().onSizeChanged { viewport = it }
                        .pointerInput(uri, imageSize, viewport) {
                            detectTransformGestures { centroid, pan, zoom, _ -> transform(scale * zoom, centroid, pan) }
                        }
                        .pointerInput(uri, imageSize, viewport) {
                            detectTapGestures(onDoubleTap = { anchor -> transform(if (scale > 1f) 1f else 2f, anchor) })
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    AsyncImage(
                        model = request,
                        contentDescription = label,
                        contentScale = ContentScale.Fit,
                        onSuccess = { image ->
                            failed = false
                            val drawable = image.result.drawable
                            imageSize = IntSize(drawable.intrinsicWidth.coerceAtLeast(1), drawable.intrinsicHeight.coerceAtLeast(1))
                        },
                        onError = {
                            failed = true
                            imageSize = IntSize.Zero
                        },
                        modifier = Modifier.fillMaxSize().graphicsLayer {
                            scaleX = scale
                            scaleY = scale
                            translationX = offset.x
                            translationY = offset.y
                        },
                    )
                    if (failed) Text("無法顯示$label")
                    else if (!ready) CircularProgressIndicator(color = Color.White)
                }
            }
        }
    }
}

private const val MAX_PREVIEW_ZOOM = 5f
private const val PREVIEW_MAX_PIXELS = 3072
