package com.changyow.mediadler.transcribe

import com.changyow.mediadler.core.transcribe.SegmentMerge
import com.changyow.mediadler.core.transcribe.Transcript
import com.changyow.mediadler.core.transcribe.TranscriptSegment
import com.k2fsa.sherpa.onnx.OfflineRecognizerResult
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals

class SherpaTranscriptMergeTest {
    @Test fun innerSliceOverlapMatchesAcrossChineseScripts() {
        assertEquals("介紹軟件使用方法",
            merge(listOf("介绍软件", "軟件使用方法"), "zh"))
        assertEquals("介紹軟件使用方法",
            merge(listOf("介紹軟件", "软件使用方法"), "zh"))
    }

    @Test fun automaticLanguageDoesNotConvertHanOutputWithoutChineseDetection() {
        assertEquals("日本の软件使用方法",
            merge(listOf("日本の软件", "软件使用方法"), null))
    }

    private fun merge(parts: List<String>, language: String?) =
        parts.mapIndexed { index, part -> Transcript(part, language).normalizedWindow(index.toString(), 0) }
            .reduce(SegmentMerge::append).text

    @Test fun checkpointsKeepCueIdsAndUseAbsoluteTokenTimesAfterRestart() {
        val first = Transcript("先介紹安裝", "zh", listOf(TranscriptSegment("0", "先介紹安裝", 55000, 59100)))
            .normalizedWindow("0-0", 0)
        val job = TranscriptJob("tx-1", "file:///copy", false, "教學", TranscriptStatus.RUNNING,
            text = first.text, language = "zh", completedWindows = 1, originalUri = "content://movie",
            segments = first.segments)
        val loaded = Json.decodeFromString<TranscriptJob>(Json.encodeToString(job))
        val resumed = resumeTranscript(loaded.text, loaded.language, loaded.segments)
        val result = OfflineRecognizerResult("安装工具。然后测试。",
            arrayOf("安", "装", "工", "具", "。", "然", "后", "测", "试", "。"),
            floatArrayOf(1f, 1.5f, 2f, 2.5f, 3f, 4f, 4.5f, 5f, 5.5f, 6f),
            "zh", "", "", floatArrayOf())
        val second = Transcript(result.text, "zh", result.speechSegments(6200))
            .normalizedWindow("1-0", 57000)
        val merged = SegmentMerge.append(resumed, second)
        assertEquals("content://movie", loaded.mediaUri)
        assertEquals("先介紹安裝工具。然後測試。", merged.text)
        assertEquals(merged.text, merged.segments.joinToString("") { it.text })
        assertEquals(listOf("0-0-0", "1-0-5"), merged.segments.map { it.id })
        assertEquals(61000L, merged.segments.last().startMs)
        assertEquals(63000L, merged.segments.last().endMs)
        assertEquals("先介紹安装工具。", merged.segments.first().originalText)
        assertEquals("然后测试。", merged.segments.last().originalText)
    }

    @Test fun oldPlainTextAndMissingOrInvalidTimingRemainUntimed() {
        val old = Json.decodeFromString<TranscriptJob>(
            """{"id":"one","sourceUri":"file:///old","isUrl":false,"label":"舊資料","status":"COMPLETED","text":"保留原文"}""")
        assertEquals("file:///old", old.mediaUri)
        assertEquals(emptyList(), old.segments)
        val result = OfflineRecognizerResult("no time", arrayOf("no", " time"), floatArrayOf(), "en", "", "", floatArrayOf())
        assertEquals(emptyList(), result.speechSegments(1000))
        assertEquals(emptyList(), result.copy(timestamps = floatArrayOf(0.7f, 0.5f)).speechSegments(1000))
        val merged = SegmentMerge.append(resumeTranscript(old.text, old.language, old.segments),
            Transcript(result.text, "en").normalizedWindow("1", 57000))
        assertEquals(listOf("保留原文", "no time"), merged.segments.map { it.text })
        assertEquals(listOf(null, null), merged.segments.map { it.startMs })
    }

    @Test fun legacyCloudCheckpointsSurviveOnlyMatchingWindowSchemes() {
        val method = "雲端 · 測試模型（WAV）"
        val old = TranscriptJob("old", "file:///video", false, "示範", TranscriptStatus.RUNNING,
            text = "上半段", completedWindows = 1, engineId = "cloud", method = method)
        val continued = old.forEngine("cloud-300000", method)
        assertEquals(1, continued.completedWindows)
        assertEquals("上半段", continued.text)
        val changed = continued.forEngine("cloud-600000", method.replace("WAV", "m4a"))
        assertEquals(0, changed.completedWindows)
        assertEquals("", changed.text)
    }
}
