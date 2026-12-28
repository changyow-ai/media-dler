package com.changyow.mediadler.core.transcribe

/**
 * Joins per-window transcripts back into one text. Because [WindowPlanner] windows overlap, the
 * tail of one window and the head of the next transcribe the same speech; we drop the longest
 * matching seam so it is not duplicated. When no seam is found the parts are joined — with a space
 * for spaced scripts (Latin, digits) but with nothing between two CJK characters, since Chinese /
 * Japanese have no inter-word spacing and a wedged space corrupts the primary-language output.
 */
object SegmentMerge {
    private const val MIN_SEAM = 4     // Latin: ignore trivially short coincidental matches
    private const val MIN_SEAM_CJK = 2 // CJK has no word spacing, so a 2-char overlap is meaningful
    private const val MAX_SEAM = 400   // cap the suffix/prefix scan for cost

    fun append(prior: Transcript, next: Transcript): Transcript {
        if (next.text.isBlank()) return prior
        if (prior.text.isBlank()) return next
        val end = prior.segments.lastOrNull()?.endMs
        val start = next.segments.firstOrNull()?.startMs
        val language = next.detectedLanguage ?: prior.detectedLanguage
        if (end != null && start != null && start < end) {
            val left = prior.segments.takeLastWhile { it.endMs != null && it.endMs > start }
            val right = next.segments.takeWhile { it.startMs != null && it.startMs < end }
            val from = prior.text.startOfTail(left.sumOf { cue -> cue.text.count { !it.isWhitespace() } })
            var remaining = right.sumOf { cue -> cue.text.count { !it.isWhitespace() } }
            var until = 0
            while (remaining > 0) {
                if (!next.text[until++].isWhitespace()) remaining--
            }
            val tail = prior.text.substring(from)
            val head = next.text.take(until)
            val words = tail.trimEnd { it in "。，、！？,.!?" }
            val overlap = longestSeam(words, head)
            val text = if (overlap == 0) merge(listOf(tail, head)) else words.dropLast(overlap) + head
            val original = if (overlap == 0) merge(listOf(left.original(), right.original())) else {
                val removed = tail.substring(words.length - overlap).count { !it.isWhitespace() }
                val raw = left.original()
                raw.take(raw.startOfTail(removed)) + right.original()
            }
            val cue = TranscriptSegment(
                left.first().id, text, minOf(requireNotNull(left.first().startMs), start),
                maxOf(end, requireNotNull(right.last().endMs)), original.takeIf { it != text },
            )
            return Transcript(
                prior.text.take(from) + text + next.text.substring(until),
                language,
                prior.segments.dropLast(left.size) + cue + next.segments.drop(right.size),
            )
        }
        val overlap = if (end != null && start != null) 0 else longestSeam(prior.text, next.text)
        val separator = if (overlap == 0 && needsSpace(prior.text.last(), next.text.first())) " " else ""
        var skip = next.text.take(overlap).count { !it.isWhitespace() }
        val added = next.segments.mapNotNull { segment ->
            if (skip == 0) return@mapNotNull segment
            var cut = 0
            while (cut < segment.text.length && skip > 0) {
                if (!segment.text[cut++].isWhitespace()) skip--
            }
            val remainder = segment.text.drop(cut).trimStart()
            if (remainder.isEmpty()) null else segment.copy(
                text = remainder,
                originalText = segment.originalText?.drop(cut)?.trimStart(),
            )
        }
        return Transcript(
            prior.text + separator + next.text.drop(overlap),
            language,
            prior.segments + added,
        )
    }

    private fun List<TranscriptSegment>.original(): String = buildString {
        for (segment in this@original) {
            val text = segment.originalText ?: segment.text
            if (isNotEmpty() && needsSpace(last(), text.first())) append(' ')
            append(text)
        }
    }

    private fun String.startOfTail(characters: Int): Int {
        var offset = length
        var remaining = characters
        while (remaining > 0) {
            if (!this[--offset].isWhitespace()) remaining--
        }
        return offset
    }

    fun merge(parts: List<String>): String {
        val cleaned = parts.map { it.trim() }.filter { it.isNotEmpty() }
        if (cleaned.isEmpty()) return ""
        val sb = StringBuilder(cleaned.first())
        for (i in 1 until cleaned.size) {
            val next = cleaned[i]
            val seam = longestSeam(sb, next)
            if (seam == 0) {
                if (sb.isNotEmpty() && needsSpace(sb.last(), next.first())) sb.append(' ')
                sb.append(next)
            } else {
                sb.append(next, seam, next.length)
            }
        }
        return sb.toString()
    }

    /** Length of the longest suffix of [acc] that is also a prefix of [next], within the cap. */
    private fun longestSeam(acc: CharSequence, next: String): Int {
        val max = minOf(acc.length, next.length, MAX_SEAM)
        // CJK overlaps are short (no word boundaries), so allow a shorter seam when the join is CJK.
        val min = if (acc.isNotEmpty() && isCjk(acc.last())) MIN_SEAM_CJK else MIN_SEAM
        for (len in max downTo min) {
            if (suffixMatchesPrefix(acc, next, len)) return len
        }
        return 0
    }

    private fun suffixMatchesPrefix(acc: CharSequence, next: String, len: Int): Boolean {
        val offset = acc.length - len
        for (k in 0 until len) {
            if (acc[offset + k] != next[k]) return false
        }
        return true
    }

    /** A word-separating space belongs between two spaced-script chars, not between CJK characters. */
    private fun needsSpace(left: Char, right: Char): Boolean = !(isCjk(left) && isCjk(right))

    /** True for scripts written without inter-word spaces (CJK ideographs, kana, Hangul, CJK punctuation). */
    private fun isCjk(c: Char): Boolean = when (Character.UnicodeBlock.of(c)) {
        Character.UnicodeBlock.CJK_UNIFIED_IDEOGRAPHS,
        Character.UnicodeBlock.CJK_UNIFIED_IDEOGRAPHS_EXTENSION_A,
        Character.UnicodeBlock.CJK_COMPATIBILITY_IDEOGRAPHS,
        Character.UnicodeBlock.CJK_SYMBOLS_AND_PUNCTUATION,
        Character.UnicodeBlock.HALFWIDTH_AND_FULLWIDTH_FORMS,
        Character.UnicodeBlock.HIRAGANA,
        Character.UnicodeBlock.KATAKANA,
        Character.UnicodeBlock.HANGUL_SYLLABLES,
        -> true
        else -> false
    }
}
