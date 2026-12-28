package com.changyow.mediadler.core

import com.changyow.mediadler.core.transcribe.SubtitleVtt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import com.changyow.mediadler.core.transcribe.TranscriptSegment

class SubtitleVttTest {
    @Test fun stripsHeaderTimestampsAndTags() {
        val vtt = """
            WEBVTT
            Kind: captions
            Language: en

            1
            00:00:01.000 --> 00:00:03.000
            Hello <c>everyone</c>

            2
            00:00:03.000 --> 00:00:05.000
            welcome to the show
        """.trimIndent()
        assertEquals("Hello everyone\nwelcome to the show", SubtitleVtt.toPlainText(vtt))
    }

    @Test fun collapsesConsecutiveDuplicateRollingLines() {
        val vtt = """
            WEBVTT

            00:00:00.000 --> 00:00:02.000
            今天天氣很好

            00:00:02.000 --> 00:00:04.000
            今天天氣很好

            00:00:04.000 --> 00:00:06.000
            我們去公園
        """.trimIndent()
        assertEquals("今天天氣很好\n我們去公園", SubtitleVtt.toPlainText(vtt))
    }

    @Test fun stripsInlineTimestampTags() {
        val vtt = """
            WEBVTT

            00:00:00.000 --> 00:00:02.000
            hello<00:00:01.000><c> world</c>
        """.trimIndent()
        assertEquals("hello world", SubtitleVtt.toPlainText(vtt))
    }

    @Test fun ignoresNoteBlocks() {
        val vtt = """
            WEBVTT

            NOTE this is a comment

            00:00:00.000 --> 00:00:02.000
            real line
        """.trimIndent()
        assertEquals("real line", SubtitleVtt.toPlainText(vtt))
    }

    @Test fun emptyInputYieldsEmpty() {
        assertEquals("", SubtitleVtt.toPlainText("WEBVTT\n\n"))
    }

    @Test fun keepsNumericCaptionLines() {
        // A caption whose text is a bare number must not be mistaken for a cue index. Here the
        // standalone "2024" is the cue's text (followed by a blank/next cue), and "100" is mid-line.
        val vtt = """
            WEBVTT

            00:00:00.000 --> 00:00:02.000
            2024

            00:00:02.000 --> 00:00:04.000
            100
        """.trimIndent()
        assertEquals("2024\n100", SubtitleVtt.toPlainText(vtt))
    }

    @Test fun dropsNumericCueIndexBeforeTimestamp() {
        val vtt = """
            WEBVTT

            7
            00:00:00.000 --> 00:00:02.000
            hello
        """.trimIndent()
        assertEquals("hello", SubtitleVtt.toPlainText(vtt))
    }

    @Test fun keepsCaptionStartingWithHeaderKeywordAfterFirstCue() {
        val vtt = """
            WEBVTT

            00:00:00.000 --> 00:00:02.000
            Language: a barrier we crossed
        """.trimIndent()
        assertEquals("Language: a barrier we crossed", SubtitleVtt.toPlainText(vtt))
    }

    @Test fun rollingCuesKeepOriginalTextAndStartEndTimesAcrossExport() {
        val vtt = """
            WEBVTT

            NOTE internal note
            ignored

            cue-a
            00:01.150 --> 00:02.725 align:start
            <b>第一段</b>

            00:02.725 --> 00:04.000
            第一段
            A &amp; B &lt;tag&gt;

            01:02:03.456 --> 01:02:04.789
            2026
        """.trimIndent()
        val transcript = SubtitleVtt.transcript(vtt.replace("\n", "\r\n"), "zh")
        assertEquals("第一段\nA & B <tag>\n2026", transcript.text)
        val restored = SubtitleVtt.parse(SubtitleVtt.encode(transcript.segments))
        assertEquals(listOf(1150L, 2725L, 3723456L), restored.map { it.startMs })
        assertEquals(listOf(2725L, 4000L, 3724789L), restored.map { it.endMs })
        assertEquals("第一段\nA & B <tag>", restored[1].text)
    }

    @Test fun invalidTimesCannotBecomeSeekableCues() {
        assertEquals(emptyList(), SubtitleVtt.parse("WEBVTT\n\n02:00.000 --> 00:00.100\nhello"))
        assertFailsWith<IllegalArgumentException> { SubtitleVtt.encode(listOf(TranscriptSegment("old", "hello"))) }
    }
}
