package com.changyow.mediadler.core.transcribe

import org.jsoup.parser.Parser
import java.util.Locale

object SubtitleVtt {
    private val tag = Regex("<[^>]*>")
    private val blocks = Regex("\\n[ \\t]*\\n+")
    private val time = Regex("(?:(\\d{2,}):)?([0-5]\\d):([0-5]\\d)\\.(\\d{3})")

    fun parse(vtt: String): List<TranscriptSegment> = vtt.removePrefix("\uFEFF")
        .replace("\r\n", "\n").replace('\r', '\n').split(blocks)
        .mapIndexedNotNull { index, block ->
            val lines = block.trim().lines()
            val first = lines.first()
            if (first == "NOTE" || first.startsWith("NOTE ") || first.startsWith("NOTE\t") ||
                first == "STYLE" || first == "REGION") return@mapIndexedNotNull null
            val timing = lines.indexOfFirst { "-->" in it }
            if (timing < 0) return@mapIndexedNotNull null
            val stamp = lines[timing]
            val start = milliseconds(stamp.substringBefore("-->").trim()) ?: return@mapIndexedNotNull null
            val end = milliseconds(stamp.substringAfter("-->").trim().takeWhile { !it.isWhitespace() })
                ?: return@mapIndexedNotNull null
            if (end <= start) return@mapIndexedNotNull null
            val text = lines.drop(timing + 1).map { Parser.unescapeEntities(tag.replace(it, ""), false).trim() }
                .filter(String::isNotEmpty).joinToString("\n")
            if (text.isEmpty()) null else TranscriptSegment("cc-$index", text, start, end)
        }

    fun transcript(vtt: String, language: String?): Transcript {
        var lastLine: String? = null
        var lastEnd = 0L
        val segments = parse(vtt).map { cue ->
            if (requireNotNull(cue.startMs) > lastEnd) lastLine = null
            val text = cue.text.lines().filter { line ->
                val repeated = lastLine == line
                lastLine = line
                !repeated
            }.joinToString("\n")
            lastEnd = requireNotNull(cue.endMs)
            if (text == cue.text) cue else cue.copy(text = text, originalText = cue.text)
        }
        return Transcript(segments.map { it.text }.filter(String::isNotBlank).joinToString("\n"), language, segments)
    }

    fun toPlainText(vtt: String): String = transcript(vtt, null).text

    fun encode(segments: List<TranscriptSegment>): String = buildString {
        require(segments.isNotEmpty())
        append("WEBVTT\n\n")
        for (segment in segments) {
            append(timestamp(requireNotNull(segment.startMs)))
            append(" --> ")
            append(timestamp(requireNotNull(segment.endMs)))
            append('\n')
            append((segment.originalText ?: segment.text).replace("&", "&amp;")
                .replace("<", "&lt;").replace(">", "&gt;"))
            append("\n\n")
        }
    }

    private fun milliseconds(stamp: String): Long? {
        val groups = time.matchEntire(stamp)?.groupValues ?: return null
        val hours = groups[1].ifEmpty { "0" }.toIntOrNull() ?: return null
        return hours * 3_600_000L + groups[2].toInt() * 60_000L +
            groups[3].toInt() * 1_000L + groups[4].toInt()
    }

    private fun timestamp(ms: Long): String = String.format(
        Locale.ROOT, "%02d:%02d:%02d.%03d", ms / 3_600_000, ms / 60_000 % 60, ms / 1_000 % 60, ms % 1_000,
    )
}
