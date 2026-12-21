package com.changyow.mediadler.core.transcribe

import kotlinx.serialization.Serializable

data class AudioRef(
    val uri: String,
    val durationMs: Long?,
)

@Serializable
data class TranscriptSegment(
    val id: String,
    val text: String,
    val startMs: Long? = null,
    val endMs: Long? = null,
    val originalText: String? = null,
) {
    init {
        require(startMs == null && endMs == null || startMs != null && startMs >= 0 &&
            endMs != null && endMs > startMs)
    }
}

data class Transcript(
    val text: String,
    val detectedLanguage: String?,
    val segments: List<TranscriptSegment> = emptyList(),
)
