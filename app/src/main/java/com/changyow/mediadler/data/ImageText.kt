package com.changyow.mediadler.data

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Rect
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

internal data class ImageTextLine(val text: String, val bounds: Rect)

private const val STRIP_HEIGHT = 1536
private const val STRIP_MARGIN = 128

internal suspend fun recognizeImageText(bitmap: Bitmap): List<ImageTextLine> = withContext(Dispatchers.IO) {
    val lines = mutableListOf<ImageTextLine>()
    val image = Rect(0, 0, bitmap.width, bitmap.height)
    LocalTextRecognizer().use { recognizer ->
        for (start in 0 until image.height() step STRIP_HEIGHT) {
            currentCoroutineContext().ensureActive()
            val end = minOf(start + STRIP_HEIGHT, image.height())
            val top = maxOf(0, start - STRIP_MARGIN)
            val bottom = minOf(end + STRIP_MARGIN, image.height())
            val region = Rect(0, top, image.width(), bottom)
            val strip = Bitmap.createBitmap(region.width(), region.height(), Bitmap.Config.ARGB_8888)
            Canvas(strip).drawBitmap(bitmap, region, Rect(0, 0, strip.width, strip.height), null)
            for (block in recognizer.recognize(strip).textBlocks) {
                for (line in block.lines) {
                    val bounds = line.boundingBox ?: continue
                    bounds.offset(0, top)
                    if (bounds.centerY() in start until end && bounds.intersect(image) && line.text.isNotBlank()) {
                        lines += ImageTextLine(line.text, bounds)
                    }
                }
            }
        }
    }
    lines.inReadingOrder()
}

private fun List<ImageTextLine>.inReadingOrder(): List<ImageTextLine> {
    val lines = sortedBy { it.bounds.centerY() }
    val ordered = ArrayList<ImageTextLine>(size)
    var start = 0
    while (start < size) {
        var end = start + 1
        while (end < size && lines[end].bounds.centerY() < lines[start].bounds.bottom) end++
        val row = lines.subList(start, end).sortedBy { it.bounds.left }
        val gutters = row.zipWithNext { left, right ->
            val gap = right.bounds.left - left.bounds.right
            if (gap > left.bounds.height() / 2) left.bounds.right + gap / 2 else null
        }.filterNotNull()
        if (gutters.isEmpty()) {
            ordered += row
        } else {
            while (end < size && gutters.none { it in lines[end].bounds.left..lines[end].bounds.right }) end++
            ordered += lines.subList(start, end).sortedBy { line -> gutters.count { it < line.bounds.left } }
        }
        start = end
    }
    return ordered
}
