package com.changyow.mediadler.core.transcribe

data class TranscriptParagraph(val text: String, val segmentIds: List<String>)

object TranscriptFormatter {
    private val tokens = Regex("""(?:https?://|www\.)[^\s\p{Z}。，、！？；「」]+|[!-~]+|[。！？…]+[」』”’）】》]*|[^\s\p{Z}]""")
    private val transition = Regex("然[後后]|但是|所以|接下[來来]|另外|[換换]句[話话][說说]|也就是[說说]|[舉举]例[來来][說说]|最[後后](?=[我你再請请要記记]|一[個个])")
    private val abbreviation = Regex("""(?i)(?:mr|mrs|ms|dr|prof|jr|sr|vs|st|(?:[a-z]\.)*[a-z])\.""")
    private const val CLOSERS = "」』”’）】》)]\"'"
    private const val TERMINALS = "。！？…!?."
    private const val PUNCTUATION = TERMINALS + "，、；：,;:"
    private val joinedHour = Regex(
        """(?<!\S)[Aa]t(?=(?:[01]?[0-9]|2[0-3])(?::[0-5][0-9])?(?:[aApP]\.?[mM])?""" +
            """[$PUNCTUATION\p{Pe}\p{Pf}"']*(?!\S))""",
    )

    fun format(raw: String, segments: List<TranscriptSegment> = emptyList()): String =
        paragraphs(raw, segments).joinToString("\n\n") { it.text }

    fun spaceEnglishTimes(text: String): String = joinedHour.replace(text, "$0 ")

    fun paragraphs(raw: String, segments: List<TranscriptSegment> = emptyList()): List<TranscriptParagraph> {
        val segmentStarts = buildMap {
            var offset = 0
            for (segment in segments) {
                put(offset, segment)
                offset += segment.text.count { !it.isWhitespace() }
            }
        }

        val paragraphs = mutableListOf<TranscriptParagraph>()
        val text = StringBuilder()
        val ids = linkedSetOf<String>()
        var current: TranscriptSegment? = null
        var offset = 0
        var previous = ""
        var previousEnd = 0
        var sentenceStart = 0
        var clauseStart = 0
        var hasHan = false

        fun finishParagraph() {
            if (text.isEmpty()) return
            paragraphs.add(TranscriptParagraph(spaceEnglishTimes(text.toString()), ids.toList()))
            text.clear()
            ids.clear()
            sentenceStart = 0
            clauseStart = 0
            hasHan = false
        }

        fun finishSentence() {
            if (text.length == sentenceStart || !text.last().isLetterOrDigit()) return
            if (previous.contains("://") || previous.startsWith("www.")) return
            when {
                text.last() in "嗎吗呢" -> text.append('？')
                hasHan -> text.append('。')
                previous.all { it.isLatin() } && text.length - sentenceStart >= 16 &&
                    text.indexOf(' ', sentenceStart) != -1 -> text.append('.')
            }
        }

        for (match in tokens.findAll(raw)) {
            val word = match.value
            val start = match.range.first
            val whitespace = raw.substring(previousEnd, start)
            val blankLine = whitespace.count { it == '\n' } >= 2
            val nextStartMs = segmentStarts[offset]?.startMs
            val lastEndMs = current?.endMs
            val pause = if (lastEndMs != null && nextStartMs != null) nextStartMs - lastEndMs else 0L
            val han = word.first().isHan()
            val clauseLength = text.length - clauseStart
            val sentenceLength = text.length - sentenceStart
            val continuing = word.first() !in CLOSERS &&
                (word.first() !in PUNCTUATION || word.startsWith('.') && word.getOrNull(1)?.isLatin() == true)
            if (blankLine) {
                finishSentence()
                finishParagraph()
            } else if (continuing && clauseLength > 0 && text.last().isLetterOrDigit()) {
                val connective = han && clauseLength >= 6 && transition.matchesAt(raw, start)
                when {
                    pause >= 1100 || connective && sentenceLength >= 24 -> finishSentence()
                    pause >= 500 && clauseLength >= 5 || connective -> text.append(if (hasHan || han) '，' else ',')
                }
            }

            val target = if (han || hasHan) 90 else 220
            val sentenceEnd = endsSentence(text, previous)
            if (sentenceEnd) {
                sentenceStart = text.length
                hasHan = false
            }
            if (sentenceEnd || text.isNotEmpty() && text.last() in PUNCTUATION) clauseStart = text.length

            val newTopic = sentenceEnd && text.length >= target / 2 &&
                (pause >= 2000 || han && transition.matchesAt(raw, start))
            val full = sentenceEnd && text.length >= target
            val runOn = text.length >= target * 2 && text.last().isLetterOrDigit() &&
                (whitespace.isNotEmpty() || han)
            if (continuing && raw.length - start >= target / 3 && (newTopic || full || runOn)) finishParagraph()

            if (text.isNotEmpty() && continuing && text.last() !in "。！？…，、；：「『（【《") {
                val mixed = han && previous.any { it.isLatin() } ||
                    text.last().isHan() && word.any { it.isLatin() }
                val subtitleJoin = han && (text.last().isHan() || text.last() in "」』）】》") && '\n' in whitespace
                if (mixed || whitespace.isNotEmpty() && !subtitleJoin) text.append(' ')
            }

            text.append(word)
            hasHan = hasHan || han
            for (char in word) {
                segmentStarts[offset++]?.let { current = it }
                current?.let { ids.add(it.id) }
            }
            previousEnd = match.range.last + 1
            previous = word
        }
        finishSentence()
        finishParagraph()
        return paragraphs
    }

    private fun endsSentence(text: CharSequence, previous: String): Boolean {
        val last = text.lastOrNull() ?: return false
        if (last in CLOSERS) return previous.trimEnd { it in CLOSERS }.lastOrNull()?.let { it in TERMINALS } == true
        return last in TERMINALS && (last != '.' || !abbreviation.matches(previous))
    }

    private fun Char.isHan() = Character.UnicodeScript.of(code) == Character.UnicodeScript.HAN
    private fun Char.isLatin() = this in 'a'..'z' || this in 'A'..'Z'
}
