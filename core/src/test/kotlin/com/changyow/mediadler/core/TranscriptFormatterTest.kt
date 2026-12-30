package com.changyow.mediadler.core

import com.changyow.mediadler.core.transcribe.TranscriptFormatter
import com.changyow.mediadler.core.transcribe.TranscriptParagraph
import com.changyow.mediadler.core.transcribe.TranscriptSegment
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class TranscriptFormatterTest {
    @Test fun keepsShortSentencesAndTheirClosingQuotesTogether() {
        assertEquals(
            "今天天氣很好。他說「真的嗎？！」然後就走了。",
            TranscriptFormatter.format("今天天氣很好。   他說「真的嗎？！」\n然後就走了。"),
        )
        assertEquals("Hello world. How are you?", TranscriptFormatter.format("Hello world.\nHow are you?"))
    }

    @Test fun preservesNamesVersionsNumbersAndLongLinksWithinMixedSpeech() {
        val url = "https://example.com/教學/v1.2.3?lang=zh-TW&token=abc123"
        assertEquals(
            "請聯絡 Ada Lovelace 或 Dr. Chen，用 C++ 處理 3.14 與 v1.2.3。網址是 $url",
            TranscriptFormatter.format("請聯絡Ada Lovelace或Dr. Chen，用C++處理 3.14 與v1.2.3。網址是$url"),
        )
    }

    @Test fun spacesEnglishHoursWithoutSplittingProductNamesOrLinks() {
        val cues = listOf(
            TranscriptSegment("time", "Meet on Sunday at9,", 0, 1400),
            TranscriptSegment("file", "play MP4 at10:30. At8pm visit https://example.com/at9.", 1400, 4600),
        )
        val raw = cues.joinToString(" ") { it.text }
        val expected = "Meet on Sunday at 9, play MP4 at 10:30. At 8pm visit https://example.com/at9."
        assertEquals(expected, TranscriptFormatter.spaceEnglishTimes(raw))
        assertEquals(listOf(TranscriptParagraph(expected, listOf("time", "file"))), TranscriptFormatter.paragraphs(raw, cues))
    }

    @Test fun onlySpacesCompleteClockTimes() {
        val raw = "Contact at9@example.org or visit at9.com at9:30 to read the at99-X manual. " +
            "Start at23:59. Keep at24 and at7:60."
        val expected = "Contact at9@example.org or visit at9.com at 9:30 to read the at99-X manual. " +
            "Start at 23:59. Keep at24 and at7:60."
        assertEquals(expected, TranscriptFormatter.spaceEnglishTimes(raw))
        assertEquals(expected, TranscriptFormatter.format(raw))
    }

    @Test fun usesConnectivesWhenPlainTextHasNoTimings() {
        val raw = "今天我們會介紹Android Studio然後打開專案看一下Gradle的設定接下來我們檢查版本最後記得關閉"
        val expected = "今天我們會介紹 Android Studio，然後打開專案看一下 Gradle 的設定。接下來我們檢查版本，最後記得關閉。"
        assertEquals(listOf(TranscriptParagraph(expected, emptyList())), TranscriptFormatter.paragraphs(raw))
    }

    @Test fun joinsShortCuesAcrossPausesEvenWhenTheLastSentenceStartsLate() {
        val cues = listOf(
            TranscriptSegment("open", "先打開", 0, 800),
            TranscriptSegment("setup", "API設定", 810, 1500),
            TranscriptSegment("save", "再儲存變更", 2100, 3000),
            TranscriptSegment("check", "現在看到結果了嗎", 5100, 7000),
        )
        val raw = cues.joinToString("\n") { it.text }
        val expected = TranscriptParagraph(
            "先打開 API 設定，再儲存變更。現在看到結果了嗎？",
            listOf("open", "setup", "save", "check"),
        )
        assertEquals(listOf(expected), TranscriptFormatter.paragraphs(raw, cues))
        assertEquals(expected.text, TranscriptFormatter.format(raw, cues))
    }

    @Test fun breaksAtSentenceEndsAndKeepsRelatedCueIdsTogether() {
        val first = "作業系統更新完成後會重新啟動，請先儲存所有檔案，並確認應用程式已經完全關閉，"
        val second = "再開始進行更新。"
        val next = "重新啟動後就可以登入帳號，查看更新後的版本。完成後，記得備份重要的資料。"
        val cues = listOf(
            TranscriptSegment("a", first, 0, 9900),
            TranscriptSegment("b", second, 13000, 14600),
            TranscriptSegment("c", next, 17000, 25000),
        )
        assertEquals(
            listOf(TranscriptParagraph(first + second, listOf("a", "b")), TranscriptParagraph(next, listOf("c"))),
            TranscriptFormatter.paragraphs(first + second + next, cues),
        )
    }

    @Test fun retainsEveryWordWhenOneSegmentSpansMultipleParagraphs() {
        val raw = "The tribal chieftain called for the boy and presented him with fifty pieces of gold. ".repeat(8).trim()
        val cue = TranscriptSegment("single", raw)
        val paragraphs = TranscriptFormatter.paragraphs(raw, listOf(cue))
        assertTrue(paragraphs.size > 1)
        assertTrue(paragraphs.all { it.segmentIds == listOf("single") && it.text.endsWith("gold.") })
        assertEquals(raw, paragraphs.joinToString(" ") { it.text })
    }

    @Test fun preservesParagraphsAndDoesNotAddBlankOnes() {
        assertEquals("", TranscriptFormatter.format("   \n  "))
        assertEquals("第一段。\n\n第二段。", TranscriptFormatter.format("第一段。\n\n\n第二段。"))
    }
}
