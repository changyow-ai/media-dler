package com.changyow.mediadler.transcribe

import android.content.Context
import android.net.Uri
import com.changyow.mediadler.core.model.ApiProvider
import com.changyow.mediadler.core.model.AppSettings
import com.changyow.mediadler.core.transcribe.BoundedAudioWindows
import com.changyow.mediadler.core.transcribe.PcmSignal
import com.changyow.mediadler.core.transcribe.SegmentMerge
import com.changyow.mediadler.core.transcribe.Transcript
import com.changyow.mediadler.core.transcribe.WindowPlanner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

class CloudTranscriptionEngine(
    private val context: Context,
    settings: AppSettings,
) : StreamingEngine {

    private val model = settings.transcriptionModel
    private val compressAudio = settings.cloud.compressAudio
    private val profile = requireNotNull(settings.cloudProfile) { "請先在語音轉文字設定雲端 API 與模型" }
    private val windowMs = if (compressAudio) COMPRESSED_WINDOW_MS else WAV_WINDOW_MS
    override val id = when (profile.provider) {
        ApiProvider.OPENROUTER -> "cloud"
        ApiProvider.OPENAI -> "openai-$windowMs"
    }

    override suspend fun transcribeStreaming(
        audioUri: String,
        startWindow: Int,
        priorText: String,
        knownLanguage: String?,
        isCancelled: () -> Boolean,
        onProgress: (Float) -> Unit,
        onPartial: (String) -> Unit,
        onCheckpoint: (Int, Int, String, String?) -> Unit,
    ): StreamResult = withContext(Dispatchers.IO) {
        val uri = Uri.parse(audioUri)

        val durationMs = AudioToPcm.durationMs(context, uri)
        val windows = BoundedAudioWindows(durationMs, windowMs, OVERLAP_MS, AudioToPcm.TARGET_SAMPLE_RATE)
        // A failed all-blank run has no transcript worth preserving. Restart it even when the
        // source duration is unknown, otherwise an old checkpoint can keep skipping the only audio.
        val effectiveStart = if (priorText.isBlank()) 0 else startWindow.coerceAtLeast(0)
        var total = windows.totalAt(effectiveStart)

        val parts = ArrayList<String>()
        if (priorText.isNotBlank()) parts.add(priorText)
        var detected: String? = knownLanguage
        var lastCompleted = effectiveStart

        val scratch = File(context.cacheDir, "transcribe/cloud").apply { mkdirs() }
        try {
            var index = effectiveStart
            while (true) {
                if (isCancelled()) {
                    return@withContext result(parts, detected, lastCompleted, total, cancelled = true)
                }
                onProgress(fractionAt(index, total))
                val window = windows.windowAt(index)
                // A full estimated tail is followed by another bounded window, not treated as EOF.
                val pcm = AudioToPcm.decodeRange(context, uri, window.startMs, window.endMs)
                val decision = windows.afterDecode(index, pcm.size)
                check(decision.action != BoundedAudioWindows.Action.MISSING_EXPECTED_AUDIO) {
                    "音訊解碼為空（視窗 $index），未跳過此段，請確認來源音軌後重試。"
                }
                // Do not infer or checkpoint a duplicate overlap-only tail / confirmed out-of-range EOF.
                if (decision.action == BoundedAudioWindows.Action.END_OF_INPUT) break
                total = decision.totalWindows
                if (PcmSignal.isDigitalSilence(pcm)) {
                    // SenseVoice/Whisper may hallucinate text on all-zero PCM. Do not use an
                    // energy threshold here: arbitrarily quiet real speech must still be decoded.
                    lastCompleted = index + 1
                    onCheckpoint(lastCompleted, total, render(parts, detected), detected)
                    if (!decision.hasNext) break
                    index++
                    continue
                }
                val format = if (compressAudio) "m4a" else "wav"
                val chunk = File(scratch, "chunk-$index.$format")
                try {
                    if (compressAudio) AudioEncoder.encodeM4a(chunk, pcm) else writeWav(chunk, pcm)
                    val response = postTranscription(profile, model, chunk, knownLanguage)
                    if (isCancelled()) {
                        return@withContext result(parts, detected, lastCompleted, total, cancelled = true)
                    }
                    if (detected == null) detected = response.detectedLanguage?.ifBlank { null }
                    parts.add(response.text.trim())
                } finally {
                    chunk.delete()
                }
                lastCompleted = index + 1
                val merged = render(parts, detected)
                onProgress(fractionAt(index + 1, total))
                onPartial(merged)
                onCheckpoint(lastCompleted, total, merged, detected)
                if (!decision.hasNext) break
                index++
            }
            check(render(parts, detected).isNotBlank()) {
                "音訊已解碼，但未辨識到語音。請確認人聲或選擇正確語言／其他模型後重試。"
            }
            onProgress(1f)
            result(parts, detected, lastCompleted, maxOf(total, lastCompleted), cancelled = false)
        } finally {
            scratch.deleteRecursively()
        }
    }

    /**
     * Global progress fraction at window [index]. With a known [total] it is linear; with an unknown
     * total (0) it asymptotes toward 1 so the bar advances without ever falsely reading complete.
     */
    private fun fractionAt(index: Int, total: Int): Float =
        if (total > 0) (index.toFloat() / total).coerceIn(0f, 1f) else 1f - 1f / (index + 1f)

    private fun result(
        parts: List<String>,
        language: String?,
        completed: Int,
        total: Int,
        cancelled: Boolean,
    ): StreamResult = StreamResult(
        transcript = Transcript(text = render(parts, language).trim(), detectedLanguage = language),
        completedWindows = completed,
        totalWindows = total,
        cancelled = cancelled,
    )

    /** Merges window parts, then normalises Chinese to 正體 (same post-processing as on-device). */
    private fun render(parts: List<String>, language: String?): String =
        OpenCcConverter.normalize(SegmentMerge.merge(parts), language)

    /** Writes mono 16 kHz [samples] as a 16-bit PCM WAV (the universally accepted upload format). */
    private fun writeWav(file: File, samples: FloatArray) {
        val sampleRate = AudioToPcm.TARGET_SAMPLE_RATE
        val dataSize = samples.size * 2
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        header.put("RIFF".toByteArray())
        header.putInt(36 + dataSize)
        header.put("WAVE".toByteArray())
        header.put("fmt ".toByteArray())
        header.putInt(16)                 // PCM fmt chunk size
        header.putShort(1)                // audio format = PCM
        header.putShort(1)                // channels = mono
        header.putInt(sampleRate)
        header.putInt(sampleRate * 2)     // byte rate = rate * channels * bytesPerSample
        header.putShort(2)                // block align = channels * bytesPerSample
        header.putShort(16)               // bits per sample
        header.put("data".toByteArray())
        header.putInt(dataSize)

        file.outputStream().buffered().use { out ->
            out.write(header.array())
            val buf = ByteBuffer.allocate(dataSize).order(ByteOrder.LITTLE_ENDIAN)
            for (s in samples) {
                val v = (s.coerceIn(-1f, 1f) * 32767f).toInt().toShort()
                buf.putShort(v)
            }
            out.write(buf.array())
        }
    }

    private companion object {
        // WAV: 5 min @ 16 kHz mono 16-bit ≈ 9.5 MB → ~12.5 MB once base64'd, safely under limits and
        // the upstream ~60 s timeout. Compressed (m4a) windows are ~1/5 the size, so they can run the
        // full default length without bloating the request body.
        const val WAV_WINDOW_MS = 5 * 60_000L
        const val COMPRESSED_WINDOW_MS = WindowPlanner.DEFAULT_WINDOW_MS
        const val OVERLAP_MS = WindowPlanner.DEFAULT_OVERLAP_MS
    }
}
