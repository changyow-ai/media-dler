package com.changyow.mediadler.transcribe

import com.changyow.mediadler.core.transcribe.TranscriptSegment
import com.k2fsa.sherpa.onnx.OfflineRecognizerResult
import kotlin.math.roundToLong

internal fun OfflineRecognizerResult.speechSegments(durationMs: Long): List<TranscriptSegment> {
    if (timestamps.isEmpty() || timestamps.size != tokens.size || text.isBlank()) return emptyList()
    val times = LongArray(timestamps.size) { index ->
        val time = timestamps[index]
        if (!time.isFinite() || time < 0) return emptyList()
        (time * 1000.0).roundToLong()
    }
    if (times.last() > durationMs || times.indices.drop(1).any { times[it] < times[it - 1] }) return emptyList()
    if (times.first() == times.last()) return emptyList()

    val segments = ArrayList<TranscriptSegment>()
    var start = 0
    var offset = 0
    var segmentOffset = 0
    var speechEnd = times.first()
    for (index in tokens.indices) {
        val token = tokens[index].replace('▁', ' ').trim()
        if (token.isEmpty()) continue
        while (offset < text.length && text[offset].isWhitespace()) offset++
        if (!text.startsWith(token, offset)) {
            return listOf(TranscriptSegment("0", text, times.first(), times.last()))
        }
        val endOffset = offset + token.length
        val end = times[index]
        if (token.any { it.isLetterOrDigit() }) speechEnd = end
        val next = times.getOrNull(index + 1)
        val boundary = endOffset == text.length || text[endOffset].isWhitespace() ||
            Character.UnicodeScript.of(token.last().code) == Character.UnicodeScript.HAN
        val terminal = token.last() in "。！？!?；" || token.last() == '.' && boundary
        val pause = next != null && next - end >= 700 && tokens[index + 1].any { it.isLetterOrDigit() }
        val long = end - times[start] >= 8000 && boundary
        if (end > times[start] && (terminal || pause || long) && next != null && next < times.last()) {
            segments.add(TranscriptSegment(start.toString(), text.substring(segmentOffset, endOffset).trim(), times[start], end))
            segmentOffset = endOffset
            start = index + 1
        }
        offset = endOffset
    }
    val remainder = text.substring(segmentOffset).trim()
    if (remainder.isNotBlank()) {
        val end = if (speechEnd > times[start] && times.last() - speechEnd >= 700) speechEnd else times.last()
        segments.add(TranscriptSegment(start.toString(), remainder, times[start], end))
    }
    return segments
}
