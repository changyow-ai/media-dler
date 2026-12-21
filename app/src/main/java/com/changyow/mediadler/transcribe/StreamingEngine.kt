package com.changyow.mediadler.transcribe

import com.changyow.mediadler.core.transcribe.Transcript
import com.changyow.mediadler.core.transcribe.TranscriptSegment

data class StreamResult(
    val transcript: Transcript,
    val completedWindows: Int,
    val totalWindows: Int,
    val cancelled: Boolean,
)

interface StreamingEngine {
    val id: String

    suspend fun transcribeStreaming(
        audioUri: String,
        startWindow: Int = 0,
        priorText: String = "",
        priorSegments: List<TranscriptSegment> = emptyList(),
        knownLanguage: String? = null,
        isCancelled: () -> Boolean = { false },
        onProgress: (Float) -> Unit = {},
        onPartial: (String) -> Unit = {},
        onCheckpoint: (Int, Int, Transcript) -> Unit = { _, _, _ -> },
    ): StreamResult
}

internal fun resumeTranscript(text: String, language: String?, segments: List<TranscriptSegment>) =
    Transcript(text, language, if (text.isNotBlank() && segments.isEmpty()) {
        listOf(TranscriptSegment("legacy", text))
    } else segments)

internal fun Transcript.normalizedWindow(id: String, offsetMs: Long): Transcript {
    val raw = text.trim()
    if (raw.isEmpty()) return Transcript("", detectedLanguage)
    val aligned = segments.isNotEmpty() && segments.joinToString("") { it.text }.filterNot(Char::isWhitespace) ==
        raw.filterNot(Char::isWhitespace)
    val cues = if (aligned) segments else listOf(TranscriptSegment("0", raw))
    val normalized = cues.map { cue ->
        val original = cue.text.trim()
        val converted = OpenCcConverter.normalize(original, detectedLanguage)
        cue.copy(
            id = "$id-${cue.id}",
            text = converted,
            originalText = cue.originalText ?: original.takeIf { it != converted },
            startMs = cue.startMs?.plus(offsetMs),
            endMs = cue.endMs?.plus(offsetMs),
        )
    }
    return Transcript(OpenCcConverter.normalize(raw, detectedLanguage), detectedLanguage, normalized)
}
