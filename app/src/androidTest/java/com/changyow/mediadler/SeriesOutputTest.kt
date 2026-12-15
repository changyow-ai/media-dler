package com.changyow.mediadler

import android.content.ContentUris
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.provider.MediaStore
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import com.changyow.mediadler.core.extract.SpecialSources
import com.changyow.mediadler.core.model.DownloadStatus
import com.changyow.mediadler.data.queue.SqliteDownloadQueueStore
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.nio.ByteOrder
import java.util.UUID
import kotlin.math.abs

@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 29)
class SeriesOutputTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    @Test
    fun inspectSavedOutput() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.containsKey("seriesTaskId"))
        val id = UUID.fromString(args.getString("seriesTaskId")).toString()
        val joins = args.getString("joinsMs")?.split(',')?.map { Math.multiplyExact(it.toLong(), 1000L) }.orEmpty()
        require(joins.size <= 64 && joins.zipWithNext().all { (a, b) -> a < b })
        val context = instrumentation.targetContext
        val record = SqliteDownloadQueueStore(context).read().single { it.task.id == id }
        val task = record.task
        check(task.status == DownloadStatus.COMPLETED && task.mimeType?.startsWith("video/") == true)
        val site = requireNotNull(SpecialSources.sourceSite(task.sourceKind, task.pageUrl))
        val uri = Uri.parse(requireNotNull(task.outputUri))
        check(uri == ContentUris.withAppendedId(MediaStore.Downloads.EXTERNAL_CONTENT_URI, ContentUris.parseId(uri)))
        val extractor = MediaExtractor()
        try {
            requireNotNull(context.contentResolver.openFileDescriptor(uri, "r")).use { file ->
                report("id=$id site=${site.id} episode=${task.episodeNumber} line=${task.lineId} " +
                    "policy=${record.adRemovalPolicy} skipped=${task.skipAdAnalysis} uri=$uri bytes=${file.statSize}")
                extractor.setDataSource(file.fileDescriptor)
            }
            val formats = (0 until extractor.trackCount).map(extractor::getTrackFormat)
            for (type in listOf("video", "audio")) {
                val index = formats.indices.single { formats[it].getString(MediaFormat.KEY_MIME)!!.startsWith("$type/") }
                val format = formats[index]
                val durationUs = format.getLong(MediaFormat.KEY_DURATION)
                val mime = format.getString(MediaFormat.KEY_MIME)!!
                report("track=$index mime=$mime durationUs=$durationUs")
                require(durationUs > 1_000_000 && joins.all { it in 1 until durationUs })
                extractor.selectTrack(index)
                for (center in listOf(500_000L) + joins + (durationUs - 500_000L)) {
                    val codec = MediaCodec.createDecoderByType(mime)
                    try {
                        codec.configure(format, null, null, 0)
                        codec.start()
                        decodeWindow(extractor, codec, type, center)
                    } finally {
                        codec.release()
                    }
                }
                extractor.unselectTrack(index)
            }
        } finally {
            extractor.release()
        }
    }

    private fun decodeWindow(extractor: MediaExtractor, codec: MediaCodec, type: String, center: Long) {
        val start = (center - 500_000L).coerceAtLeast(0L)
        val end = center + 500_000L
        extractor.seekTo(start, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
        val seek = extractor.sampleTime
        val pts = mutableListOf<Long>()
        val info = MediaCodec.BufferInfo()
        val deadline = SystemClock.elapsedRealtime() + 30_000
        var inputEnded = false
        var peak: Int? = null
        while (true) {
            check(SystemClock.elapsedRealtime() < deadline) { "Timeout decoding $type at $center us" }
            if (!inputEnded) {
                val input = codec.dequeueInputBuffer(5_000)
                if (input >= 0) {
                    val time = extractor.sampleTime
                    val size = extractor.readSampleData(codec.getInputBuffer(input)!!, 0)
                    check(size > 0) { "Missing $type input at $time us" }
                    inputEnded = !extractor.advance()
                    val flags = if (inputEnded) MediaCodec.BUFFER_FLAG_END_OF_STREAM else 0
                    codec.queueInputBuffer(input, 0, size, time, flags)
                }
            }
            val output = codec.dequeueOutputBuffer(info, 5_000)
            if (output < 0) continue
            val time = info.presentationTimeUs
            if (info.size > 0 && time in start until end && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                pts += time
                if (type == "audio") {
                    val format = codec.getOutputFormat(output)
                    if (!format.containsKey(MediaFormat.KEY_PCM_ENCODING) ||
                        format.getInteger(MediaFormat.KEY_PCM_ENCODING) == AudioFormat.ENCODING_PCM_16BIT) {
                        val pcm = codec.getOutputBuffer(output)!!.order(ByteOrder.nativeOrder()).asShortBuffer()
                        while (pcm.hasRemaining()) peak = maxOf(peak ?: 0, abs(pcm.get().toInt()))
                    }
                }
            }
            codec.releaseOutputBuffer(output, false)
            if (time >= end || info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
        }
        val before = pts.lastOrNull { it < center }
        val after = pts.firstOrNull { it >= center }
        val steps = pts.zipWithNext { a, b -> b - a }
        report("$type centerUs=$center seekUs=$seek decoded=${pts.size} firstUs=${pts.firstOrNull()} " +
            "beforeUs=$before afterUs=$after lastUs=${pts.lastOrNull()} minStepUs=${steps.minOrNull()} " +
            "maxStepUs=${steps.maxOrNull()} pcm16Peak=$peak")
        check(before != null && after != null && steps.all { it > 0 }) { "Invalid $type timestamps at $center us" }
    }

    private fun report(message: String) {
        instrumentation.sendStatus(0, Bundle().apply { putString("stream", "QA_SERIES_OUTPUT $message\n") })
    }
}
