package com.changyow.mediadler.core

import com.changyow.mediadler.core.transcribe.SegmentMerge
import com.changyow.mediadler.core.transcribe.Transcript
import com.changyow.mediadler.core.transcribe.TranscriptSegment
import kotlin.test.Test
import kotlin.test.assertEquals

class SegmentMergeTest {
    @Test fun emptyAndBlankParts() {
        assertEquals("", SegmentMerge.merge(emptyList()))
        assertEquals("", SegmentMerge.merge(listOf("", "   ", "\n")))
    }

    @Test fun singlePartTrimmed() {
        assertEquals("hello world", SegmentMerge.merge(listOf("  hello world  ")))
    }

    @Test fun dropsOverlappingSeam() {
        // window A ends with "...the quick brown fox", window B starts with the same overlap
        val a = "the quick brown fox"
        val b = "brown fox jumps over"
        assertEquals("the quick brown fox jumps over", SegmentMerge.merge(listOf(a, b)))
    }

    @Test fun joinsWithSpaceWhenNoSeam() {
        assertEquals("first part second part", SegmentMerge.merge(listOf("first part", "second part")))
    }

    @Test fun mergesChineseOverlap() {
        val a = "今天天氣很好我們去公園"
        val b = "我們去公園散步順便買咖啡"
        assertEquals("今天天氣很好我們去公園散步順便買咖啡", SegmentMerge.merge(listOf(a, b)))
    }

    @Test fun noSpaceWedgedBetweenChineseWindows() {
        // Whisper transcribed the overlap differently, so no seam is found; the boundary is between
        // two Han characters and must NOT get a wedged space.
        val a = "今天天氣很好"
        val b = "我們去公園散步"
        assertEquals("今天天氣很好我們去公園散步", SegmentMerge.merge(listOf(a, b)))
    }

    @Test fun mergesShortChineseOverlap() {
        // A 2-character Chinese overlap ("公園") is meaningful even though it is below the Latin floor.
        val a = "我們去公園"
        val b = "公園很大"
        assertEquals("我們去公園很大", SegmentMerge.merge(listOf(a, b)))
    }

    @Test fun keepsSpaceAtLatinBoundary() {
        assertEquals("看 Android", SegmentMerge.merge(listOf("看", "Android")))
    }

    @Test fun mergesThreeWindows() {
        val parts = listOf(
            "alpha beta gamma",
            "gamma delta epsilon",
            "epsilon zeta eta",
        )
        assertEquals("alpha beta gamma delta epsilon zeta eta", SegmentMerge.merge(parts))
    }

    private fun timed(text: String, start: Long, end: Long) =
        Transcript(text, "zh", listOf(TranscriptSegment(start.toString(), text, start, end)))

    @Test fun disjointSpeechMayRepeat() {
        val merged = SegmentMerge.append(timed("謝謝", 49000, 51000), timed("謝謝大家", 61000, 62000))
        assertEquals("謝謝謝謝大家", merged.text)
        assertEquals(listOf(49000L, 61000L), merged.segments.map { it.startMs })
    }

    @Test fun overlappingSpeechKeepsTheCompleteCueWhenPunctuationDiffers() {
        val prior = timed("記得定期備份你的照片。", 57540, 59880)
        val later = timed("記得定期備份你的照片，避免資料遺失。", 57480, 61320)
        val merged = SegmentMerge.append(prior, later)
        assertEquals(later.text, merged.text)
        assertEquals(later.text, merged.segments.single().text)
        assertEquals(57480L, merged.segments.single().startMs)
        assertEquals(61320L, merged.segments.single().endMs)
    }

    @Test fun earlierStartOfNextWindowDoesNotReverseCueOrder() {
        val prior = SegmentMerge.append(timed("開始", 51000, 53000), timed("謝謝", 59000, 60000))
        val merged = SegmentMerge.append(prior, timed("謝謝大家", 57000, 62000))
        assertEquals("開始謝謝大家", merged.text)
        assertEquals(listOf(51000L, 57000L), merged.segments.map { it.startMs })
        assertEquals(listOf(53000L, 62000L), merged.segments.map { it.endMs })
    }
}
