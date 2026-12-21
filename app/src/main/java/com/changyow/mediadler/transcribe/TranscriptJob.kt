package com.changyow.mediadler.transcribe

import com.changyow.mediadler.core.model.AppSettings
import com.changyow.mediadler.core.model.TranscribeEngine
import com.changyow.mediadler.core.transcribe.TranscriptSegment
import java.security.MessageDigest
import java.util.Base64
import kotlinx.serialization.Serializable

enum class TranscriptStatus { QUEUED, RUNNING, COMPLETED, FAILED, CANCELLED }

/**
 * One transcription job — the single source of truth shared by the foreground service (writer),
 * the result UI, the notification, and the history list (readers). Persisted by [com.changyow
 * .mediadler.data.transcribe.TranscriptStore] so an interrupted job can resume from
 * [completedWindows] and a finished-but-unseen one can be surfaced on next launch.
 */
@Serializable
data class TranscriptJob(
    val id: String,
    /** Source: a `content://` file URI or a web URL (see [isUrl]). */
    val sourceUri: String,
    val isUrl: Boolean,
    val label: String,
    val status: TranscriptStatus,
    val progress: Float = 0f,
    /** Text decoded so far (partial while RUNNING, full when COMPLETED). */
    val text: String = "",
    val language: String? = null,
    /** Checkpoint: windows fully transcribed (resume starts here). */
    val completedWindows: Int = 0,
    val totalWindows: Int = 0,
    /** Engine that produced the checkpoint; a switch invalidates it (different window scheme). */
    val engineId: String? = null,
    /** Human-readable engine+model actually used, for display (e.g. "雲端 · …" / "裝置端 · base"). */
    val method: String? = null,
    val error: String? = null,
    /** Whether the user has already opened the finished result (drives the auto-jump). */
    val seen: Boolean = false,
    val createdAt: Long = 0L,
    val originalUri: String? = null,
    val segments: List<TranscriptSegment> = emptyList(),
    val confirmedRoute: TranscriptionRoute? = null,
) {
    val mediaUri: String get() = originalUri ?: sourceUri

    internal fun forEngine(engine: String, description: String): TranscriptJob {
        val compatible = engineId == null || engineId == engine ||
            engineId == "cloud" && engine.startsWith("cloud-") && method == description
        return if (compatible) copy(engineId = engine, method = description)
        else copy(engineId = engine, method = description, completedWindows = 0, totalWindows = 0,
            text = "", segments = emptyList(), language = null)
    }

    val isTerminal: Boolean
        get() = status == TranscriptStatus.COMPLETED ||
            status == TranscriptStatus.FAILED ||
            status == TranscriptStatus.CANCELLED

    companion object {
        /** Stable id from the source, so re-sharing the same input resumes instead of duplicating. */
        fun idFor(sourceUri: String): String = "tx-${sourceUri.hashCode()}"
    }
}

@Serializable
@ConsistentCopyVisibility
data class TranscriptionRoute private constructor(private val fingerprint: String?) {
    fun verify(settings: AppSettings) {
        if (fingerprint == null && settings.transcribeEngine == TranscribeEngine.ON_DEVICE) return
        check(this == from(settings)) { "轉錄設定已變更，請重新選擇影片並確認轉錄方式。" }
    }

    companion object {
        fun onDevice() = TranscriptionRoute(null)

        fun from(settings: AppSettings): TranscriptionRoute {
            if (settings.transcribeEngine == TranscribeEngine.ON_DEVICE) {
                return TranscriptionRoute(settings.transcribeModel.name)
            }
            val profile = settings.cloudProfile ?: return onDevice()
            val route = listOf(profile.id, profile.provider.name, profile.baseUrl, settings.transcriptionModel,
                settings.cloud.compressAudio.toString()).joinToString("\u0000")
            val digest = MessageDigest.getInstance("SHA-256").digest(route.toByteArray())
            return TranscriptionRoute(Base64.getEncoder().encodeToString(digest))
        }
    }
}
