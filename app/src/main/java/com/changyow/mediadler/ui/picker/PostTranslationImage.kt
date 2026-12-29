package com.changyow.mediadler.ui.picker

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.drawable.BitmapDrawable
import android.net.Uri
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.changyow.mediadler.data.post.postHttpsUri
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal data class TranslationImage(
    val preview: Bitmap?,
    val boxes: List<RectF>,
    val paragraphs: List<PostParagraph>,
    val error: String?,
)

internal suspend fun Context.readTranslationImage(source: PostReadingImage, firstId: Int): TranslationImage {
    val media = source.media
    val drawable = postHttpsUri(media.url)?.let { loadPostImage(Uri.parse(media.url), media.headers).drawable }
    val image = (drawable as? BitmapDrawable)?.bitmap
        ?: return TranslationImage(null, emptyList(), emptyList(), "無法讀取圖片")
    val lines = image.readImageLines().getOrNull()
    return withContext(Dispatchers.Default) {
        val scale = minOf(1f, 720f / image.width, 1280f / image.height)
        val preview = Bitmap.createScaledBitmap(
            image, (image.width * scale).roundToInt().coerceAtLeast(1), (image.height * scale).roundToInt().coerceAtLeast(1), true,
        )
        val error = when {
            lines == null -> "無法辨識圖片"
            lines.isEmpty() -> "未辨識到文字"
            else -> null
        }
        val boxes = lines.orEmpty().map { line ->
            val box = line.bounds
            RectF(box.left.toFloat() / image.width, box.top.toFloat() / image.height,
                box.right.toFloat() / image.width, box.bottom.toFloat() / image.height)
        }
        val paragraphs = lines.orEmpty().mapIndexed { index, line ->
            PostParagraph(firstId + index, line.text, false, source.entryIndex)
        }
        TranslationImage(preview, boxes, paragraphs, error)
    }
}

@Composable
internal fun TranslationImageHeader(number: Int, image: TranslationImage) {
    val label = "圖片 $number"
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(label, style = MaterialTheme.typography.titleMedium)
        image.preview?.let { bitmap ->
            val outline = MaterialTheme.colorScheme.primary
            val contrast = MaterialTheme.colorScheme.onPrimary
            val paint = remember(contrast) {
                Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = contrast.toArgb()
                    textAlign = Paint.Align.CENTER
                }
            }
            Image(
                bitmap.asImageBitmap(), contentDescription = "$label 原圖", contentScale = ContentScale.FillBounds,
                modifier = Modifier.fillMaxWidth().aspectRatio(bitmap.width.toFloat() / bitmap.height)
                    .drawWithContent {
                        drawContent()
                        image.boxes.forEachIndexed { index, box ->
                            val topLeft = Offset(box.left * size.width, box.top * size.height)
                            drawRect(outline, topLeft, Size(box.width() * size.width, box.height() * size.height),
                                style = Stroke(1.dp.toPx()))
                            val radius = minOf(9.dp.toPx(), box.height() * size.height / 2)
                            val center = Offset(maxOf(radius, topLeft.x - radius), box.centerY() * size.height)
                            val number = (index + 1).toString()
                            paint.textSize = minOf(11.sp.toPx(), radius * 1.25f)
                            paint.textSize *= minOf(1f, radius * 1.7f / paint.measureText(number))
                            drawCircle(outline, radius, center)
                            drawContext.canvas.nativeCanvas.drawText(
                                number, center.x, center.y - (paint.descent() + paint.ascent()) / 2, paint,
                            )
                        }
                    },
            )
        }
        image.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
    }
}
