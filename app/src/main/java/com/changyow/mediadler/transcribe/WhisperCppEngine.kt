package com.changyow.mediadler.transcribe

import android.content.Context
import android.net.Uri
import com.changyow.mediadler.core.model.TranscribeModel
import com.changyow.mediadler.core.transcribe.AudioRef
import com.changyow.mediadler.core.transcribe.BoundedAudioWindows
import com.changyow.mediadler.core.transcribe.SegmentMerge
import com.changyow.mediadler.core.transcribe.PcmSignal
import com.changyow.mediadler.core.transcribe.Transcript
import com.changyow.mediadler.core.transcribe.TranscriptSegment
import com.changyow.mediadler.core.transcribe.TranscriptionEngine
import com.changyow.mediadler.util.NetworkStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * On-device [TranscriptionEngine]/[StreamingEngine] backed by whisper.cpp (JNI). Pipeline: ensure
 * model → decode to 16 kHz mono PCM → window the PCM (~60 s windows = resume checkpoints) → run
 * whisper per window with live segment/progress callbacks → merge → normalise Chinese to traditional.
 */
class WhisperCppEngine(
    private val context: Context,
    private val models: WhisperModelManager,
    choice: TranscribeModel,
) : TranscriptionEngine, StreamingEngine {

    private val model = WhisperModel.of(choice)
    override val id = "whisper-cpp"

    override suspend fun transcribe(audio: AudioRef, onProgress: (Float) -> Unit): Transcript =
        transcribeStreaming(audio.uri, onProgress = onProgress).transcript

    override suspend fun transcribeStreaming(
        audioUri: String,
        startWindow: Int,
        priorText: String,
        priorSegments: List<TranscriptSegment>,
        knownLanguage: String?,
        isCancelled: () -> Boolean,
        onProgress: (Float) -> Unit,
        onPartial: (String) -> Unit,
        onCheckpoint: (Int, Int, Transcript) -> Unit,
    ): StreamResult = withContext(Dispatchers.Default) {
        // Don't silently pull a model over mobile data; fail with an actionable message (FAILED keeps
        // the input copy, so it resumes once the model is downloaded on Wi-Fi / via Settings).
        if (!models.isDownloaded(model) && NetworkStatus.isMetered(context)) {
            error("模型「${model.id}」尚未下載，且目前為行動數據。請連 Wi-Fi，或到設定頁先下載模型再轉錄。")
        }
        val modelFile = models.ensure(model) { onProgress(it * 0.05f) }
        val uri = Uri.parse(audioUri)
        val threads = Runtime.getRuntime().availableProcessors().coerceIn(2, 8)

        // Plan windows from container duration so PCM is decoded one window at a time (bounded
        // memory). When the duration is unknown we can't pre-plan, so we stream open-ended windows
        // and stop at the first that decodes to nothing — never loading the whole file at once.
        val durationMs = AudioToPcm.durationMs(context, uri)
        val windows = BoundedAudioWindows(durationMs, WINDOW_MS, OVERLAP_MS, AudioToPcm.TARGET_SAMPLE_RATE)
        // A failed all-blank run has no transcript worth preserving. Restart it even when the
        // source duration is unknown, otherwise an old checkpoint can keep skipping the only audio.
        val effectiveStart = if (priorText.isBlank()) 0 else startWindow.coerceAtLeast(0)
        var total = windows.totalAt(effectiveStart)

        val ctx = WhisperNative.nativeInit(modelFile.absolutePath)
        require(ctx != 0L) { "whisper model load failed: ${modelFile.name}" }
        try {
            var committed = resumeTranscript(priorText, knownLanguage, priorSegments)
            var detected: String? = knownLanguage
            var lastCompleted = effectiveStart

            var index = effectiveStart
            while (true) {
                if (isCancelled()) {
                    return@withContext StreamResult(committed, lastCompleted, total, cancelled = true)
                }
                val window = windows.windowAt(index)
                // Decode just this window's PCM, then drop it before the next window is decoded.
                // A full estimated tail is followed by another bounded window, not treated as EOF.
                val slice = AudioToPcm.decodeRange(context, uri, window.startMs, window.endMs)
                val decision = windows.afterDecode(index, slice.size)
                check(decision.action != BoundedAudioWindows.Action.MISSING_EXPECTED_AUDIO) {
                    "音訊解碼為空（視窗 $index），未跳過此段，請確認來源音軌後重試。"
                }
                // Do not infer or checkpoint a duplicate overlap-only tail / confirmed out-of-range EOF.
                if (decision.action == BoundedAudioWindows.Action.END_OF_INPUT) break
                total = decision.totalWindows
                if (PcmSignal.isDigitalSilence(slice)) {
                    // SenseVoice/Whisper may hallucinate text on all-zero PCM. Do not use an
                    // energy threshold here: arbitrarily quiet real speech must still be decoded.
                    lastCompleted = index + 1
                    onCheckpoint(lastCompleted, total, committed)
                    if (!decision.hasNext) break
                    index++
                    continue
                }

                val segments = ArrayList<TranscriptSegment>()
                val live = StringBuilder()
                val callback = object : WhisperNative.WhisperCallback {
                    override fun onProgress(percent: Int) {
                        onProgress(0.05f + 0.93f * windowFraction(index, percent / 100f, total))
                    }
                    override fun onSegment(text: String, startMs: Long, endMs: Long) {
                        if (text.isNotBlank()) {
                            val segmentId = segments.size.toString()
                            segments += if (startMs >= 0 && endMs > startMs) {
                                TranscriptSegment(segmentId, text, startMs, endMs)
                            } else TranscriptSegment(segmentId, text)
                        }
                        live.append(text)
                        onPartial(joinLive(committed.text, OpenCcConverter.normalize(live.toString(), detected)))
                    }
                    override fun isCancelled(): Boolean = isCancelled()
                }

                val text = try {
                    WhisperNative.nativeFullTranscribe(ctx, slice, detected ?: "auto", threads, callback)
                } catch (t: Throwable) {
                    // fail() persists the current live text with the last completed window index.
                    // Roll back previews from this failed window so a retry does not append it twice.
                    onPartial(committed.text)
                    throw t
                }
                if (isCancelled()) {
                    return@withContext StreamResult(committed, lastCompleted, total, cancelled = true)
                }
                if (detected == null) {
                    detected = WhisperNative.nativeDetectedLanguage(ctx).ifBlank { null }
                }
                val part = Transcript(text, detected, segments).normalizedWindow(index.toString(), window.startMs)
                committed = SegmentMerge.append(committed, part)
                lastCompleted = index + 1
                onPartial(committed.text)
                onCheckpoint(lastCompleted, total, committed)
                if (!decision.hasNext) break
                index++
            }
            check(committed.text.isNotBlank()) {
                "音訊已解碼，但未辨識到語音。請確認人聲或選擇正確語言／其他模型後重試。"
            }
            onProgress(1f)
            StreamResult(committed, lastCompleted, maxOf(total, lastCompleted), cancelled = false)
        } finally {
            WhisperNative.nativeFree(ctx)
        }
    }

    /** Appends the in-flight (already-converted) live text to the committed text for a live preview. */
    private fun joinLive(committed: String, live: String): String =
        if (committed.isBlank()) live else if (live.isBlank()) committed else "$committed$live"

    /**
     * Global progress fraction for window [index] at [withinWindow] (0..1) of its own work. With a
     * known [total] it is linear; with an unknown total (0) it asymptotes toward 1 so the bar still
     * advances without ever falsely reading complete.
     */
    private fun windowFraction(index: Int, withinWindow: Float, total: Int): Float =
        if (total > 0) ((index + withinWindow) / total).coerceIn(0f, 1f)
        else 1f - 1f / (index + 1f + withinWindow)

    private companion object {
        const val WINDOW_MS = 60_000L  // checkpoint/resume granularity
        const val OVERLAP_MS = 3_000L  // de-duplicated by SegmentMerge
    }
}
