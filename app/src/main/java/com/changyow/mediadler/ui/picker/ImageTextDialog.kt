package com.changyow.mediadler.ui.picker

import android.content.Context
import android.graphics.Bitmap
import android.graphics.drawable.BitmapDrawable
import android.net.Uri
import android.os.Build
import android.widget.Toast
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import coil.imageLoader
import coil.request.CachePolicy
import coil.request.ImageRequest
import coil.request.ImageResult
import coil.size.Precision
import coil.size.Scale
import com.changyow.mediadler.data.ImageTextLine
import com.changyow.mediadler.data.post.PostMedia
import com.changyow.mediadler.data.post.postHttpsUri
import com.changyow.mediadler.data.recognizeImageText
import kotlinx.coroutines.CancellationException

@Composable
internal fun PostImageTextButton(media: PostMedia, name: String, enabled: Boolean) {
    if (postHttpsUri(media.url) == null) return
    var open by rememberSaveable(media.url) { mutableStateOf(false) }
    TextButton(onClick = { open = true }, enabled = enabled) { Text("取字") }
    if (open) ImageTextDialog(Uri.parse(media.url), "$name 取字", media.headers) { open = false }
}

internal suspend fun Context.loadPostImage(
    uri: Uri,
    headers: Map<String, String>,
    width: Int = 2048,
    height: Int = 8192,
    precision: Precision = Precision.INEXACT,
): ImageResult {
    val request = ImageRequest.Builder(this)
        .data(uri)
        .size(width, height)
        .scale(Scale.FIT)
        .precision(precision)
        .allowHardware(false)
        .memoryCachePolicy(CachePolicy.DISABLED)
        .apply { headers.forEach { (key, value) -> setHeader(key, value) } }
        .build()
    return imageLoader.execute(request)
}

internal suspend fun Bitmap.readImageLines(): Result<List<ImageTextLine>> = try {
    Result.success(recognizeImageText(this))
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (error: Exception) {
    Result.failure(error)
}

@Composable
internal fun ImageTextDialog(
    uri: Uri,
    title: String = "圖片取字",
    headers: Map<String, String> = emptyMap(),
    onClose: () -> Unit,
) {
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val image by produceState<ImageResult?>(null, uri, headers) {
        value = context.loadPostImage(uri, headers)
    }
    val bitmap = (image?.drawable as? BitmapDrawable)?.bitmap
    val result by produceState<Result<List<ImageTextLine>>?>(null, bitmap) {
        if (bitmap != null) value = bitmap.readImageLines()
    }
    val lines = result?.getOrNull()
    val text = remember(lines) { lines?.joinToString("\n") { it.text } }
    PickerDialog(onClose) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            PickerHeader(title, onClose = onClose)
            if (bitmap != null) {
                val outline = MaterialTheme.colorScheme.primary
                Image(
                    bitmap.asImageBitmap(), contentDescription = "原圖", contentScale = ContentScale.FillBounds,
                    modifier = Modifier.weight(0.45f, fill = false).verticalScroll(rememberScrollState())
                        .fillMaxWidth().aspectRatio(bitmap.width.toFloat() / bitmap.height)
                        .drawWithContent {
                            drawContent()
                            val x = size.width / bitmap.width
                            val y = size.height / bitmap.height
                            lines?.forEach { line ->
                                val box = line.bounds
                                drawRect(outline, Offset(box.left * x, box.top * y),
                                    Size(box.width() * x, box.height() * y), style = Stroke(1.dp.toPx()))
                            }
                        },
                )
            }
            when {
                image != null && bitmap == null -> Text("無法讀取圖片", color = MaterialTheme.colorScheme.error)
                result == null -> LinearProgressIndicator(Modifier.fillMaxWidth())
                text == null -> Text("無法辨識圖片", color = MaterialTheme.colorScheme.error)
                text.isEmpty() -> Text("未辨識到文字")
                else -> {
                    Box(Modifier.weight(0.55f, fill = false).fillMaxWidth().verticalScroll(rememberScrollState())) {
                        SelectionContainer { Text(text) }
                    }
                    Button(onClick = {
                        clipboard.setText(AnnotatedString(text))
                        if (Build.VERSION.SDK_INT < 33) Toast.makeText(context, "已複製", Toast.LENGTH_SHORT).show()
                    }, modifier = Modifier.fillMaxWidth()) { Text("複製文字") }
                }
            }
        }
    }
}
