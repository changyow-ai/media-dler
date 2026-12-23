package com.changyow.mediadler.data.ytdlp

import android.content.ContentUris
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.Bundle
import android.provider.MediaStore
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import com.changyow.mediadler.appContainer
import com.changyow.mediadler.core.model.DownloadRequest
import com.changyow.mediadler.core.model.DownloadTarget
import com.changyow.mediadler.core.model.FormatSelection
import com.changyow.mediadler.core.model.MediaItem
import com.changyow.mediadler.core.model.StorageMode
import com.changyow.mediadler.data.storage.CompletedArtifactPublication
import com.yausername.youtubedl_android.YoutubeDL
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketException
import java.util.UUID
import kotlin.concurrent.thread
import kotlin.math.abs
import kotlin.math.roundToLong
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

private fun ffmpeg(vararg args: String) {
    val context = InstrumentationRegistry.getInstrumentation().targetContext
    val binary = File(context.applicationInfo.nativeLibraryDir, "libffmpeg.so")
    val packages = File(context.noBackupFilesDir, "${YoutubeDL.baseName}/packages")
    val process = ProcessBuilder(binary.path, "-nostdin", "-v", "error", *args)
        .redirectErrorStream(true).apply {
            environment()["LD_LIBRARY_PATH"] = listOf("python", "ffmpeg", "aria2c")
                .joinToString(":") { File(packages, "$it/usr/lib").path }
        }.start()
    val log = process.inputStream.bufferedReader().use { it.readText() }
    check(process.waitFor() == 0) { log }
}

internal suspend fun createVideoFixture(file: File, seconds: Int = 610) {
    val container = InstrumentationRegistry.getInstrumentation().targetContext.appContainer
    check(container.engine.ensureInit() is EngineState.Ready)
    ffmpeg("-f", "lavfi", "-i", "color=blue:s=160x96:r=2", "-f", "lavfi", "-i", "anullsrc=r=16000:cl=mono",
        "-t", seconds.toString(), "-c:v", "libx264", "-preset", "ultrafast", "-threads:v", "1",
        "-g", "4", "-c:a", "aac", "-movflags", "+faststart", "-n", file.absolutePath)
}

@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 29)
class VideoSplitDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val resolver = context.contentResolver
    private val container = context.appContainer

    @Test fun splitAndSingleOutput() = exercise(610, false)

    @Test fun twoHourHls() = exercise(7200, true)

    private fun exercise(seconds: Int, hls: Boolean) = runBlocking {
        assumeTrue("Requires Downloads", container.settingsRepository.settings.first().storageMode == StorageMode.DOWNLOADS)
        val directory = File(context.cacheDir, "qa-video-${UUID.randomUUID()}").apply { check(mkdir()) }
        try {
            val video = File(directory, "source.mp4")
            createVideoFixture(video, seconds)
            if (hls) ffmpeg("-i", video.path, "-c", "copy", "-f", "hls", "-hls_time", "120",
                "-hls_list_size", "0", File(directory, "vod.m3u8").path)
            val files = checkNotNull(directory.listFiles()).associateBy(File::getName)
            val server = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
            val worker = thread(isDaemon = true) {
                while (!server.isClosed) {
                    try {
                        server.accept().use { socket ->
                            socket.soTimeout = 5_000
                            val input = socket.getInputStream().bufferedReader()
                            val request = input.readLine() ?: return@use
                            while (!input.readLine().isNullOrEmpty()) Unit
                            val output = socket.getOutputStream()
                            val source = files[request.substringAfter(" /").substringBefore(' ')]
                            if (source == null) {
                                output.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\n\r\n".toByteArray())
                                return@use
                            }
                            val mime = when (source.extension) {
                                "m3u8" -> "application/vnd.apple.mpegurl"
                                "ts" -> "video/mp2t"
                                else -> "video/mp4"
                            }
                            output.write(("HTTP/1.1 200 OK\r\nContent-Type: $mime\r\n" +
                                "Content-Length: ${source.length()}\r\nConnection: close\r\n\r\n").toByteArray())
                            if (request.startsWith("GET ")) source.inputStream().use { it.copyTo(output) }
                        }
                    } catch (closed: SocketException) {
                        if (server.isClosed) break
                    }
                }
            }
            try {
                val url = "http://127.0.0.1:${server.localPort}/" + if (hls) "vod.m3u8" else "source.mp4"
                verifyDownload(url, true, directory, seconds)
                if (!hls) verifyDownload(url, false, directory, seconds)
            } finally {
                server.close()
                worker.join(6_000)
                check(!worker.isAlive)
            }
        } finally {
            check(directory.deleteRecursively())
        }
    }

    private suspend fun verifyDownload(url: String, split: Boolean, directory: File, seconds: Int) {
        val id = "qa-video-${UUID.randomUUID()}"
        val work = container.downloadQueue.workDirectory(id)
        check(work.mkdirs())
        try {
            val item = MediaItem(url, null, id, id, null, null, false, emptyList(), downloadTarget = DownloadTarget.DIRECT)
            val request = DownloadRequest(item, FormatSelection.BestVideo, splitVideo = split)
            val output = withTimeout(120_000) { container.downloader.download(request, id) {}.getOrThrow() }
            val uris = listOf(output.uri) + output.videoParts.map { it.uri }
            check(uris.distinct().size == uris.size)
            check(container.downloader.recover(id) {}.getOrThrow() == output)
            val files = ownedFiles(id, work, includePending = false)
            check(files.keys == uris.toSet()) { "Expected ${uris.size} outputs after recovery, found ${files.size}" }
            val names = uris.map { files.getValue(it) }
            if (split) {
                check(output.videoParts.size == (seconds + 599) / 600 && output.displayName == "playlist.m3u") { output.toString() }
                check(output.mimeType == "audio/x-mpegurl")
                check(names.map { it.substringBeforeLast('/') }.distinct().size == 1)
                val lines = requireNotNull(resolver.openInputStream(Uri.parse(output.uri))).bufferedReader()
                    .use { it.readLines() }.filter { it.isNotBlank() }
                check(lines.first() == "#EXTM3U")
                val entries = lines.filterNot { it.startsWith('#') }
                check(entries == names.drop(1).map { it.substringAfterLast('/') })
                check(entries.all { it.endsWith(".mp4") })
                val durations = lines.filter { it.startsWith("#EXTINF:") }
                    .map { (it.substringAfter(':').substringBefore(',').toDouble() * 1000).roundToLong() }
                instrumentation.sendStatus(0, Bundle().apply { putString("stream", "parts=$durations expectedSeconds=$seconds\n") })
                check(durations == output.videoParts.map { it.durationMs })
                check(abs(durations.sum() - seconds * 1_000L) < 1_000) { durations.toString() }
                check(abs(durations.first() - 600_000L) < 1_000) { "Unexpected first duration: $durations" }
                val frames = output.videoParts.sumOf { verifyTracks(Uri.parse(it.uri), it.durationMs, directory) }
                check(frames == seconds * 2) { "Expected ${seconds * 2} frames, got $frames" }
                instrumentation.sendStatus(0, Bundle().apply { putString("stream", "videoFrames=$frames\n") })
            } else {
                check(output.videoParts.isEmpty() && output.mimeType == "video/mp4")
                check(names.single().endsWith("/$id.mp4"))
                check(verifyTracks(Uri.parse(output.uri), 610_000L, directory) == seconds * 2)
            }
            instrumentation.sendStatus(0, Bundle().apply {
                putString("stream", "\nVIDEO_SPLIT enabled=$split outputs=${uris.size} durationsMs=${output.videoParts.map { it.durationMs }} recovered=true decoded=true\n")
            })
        } finally {
            val removed = ownedFiles(id, work, includePending = true).keys.map { resolver.delete(Uri.parse(it), null, null) }
            check(work.deleteRecursively())
            check(removed.all { it == 1 })
        }
    }

    private fun verifyTracks(uri: Uri, expectedMs: Long, directory: File): Int {
        val copy = File(directory, "verify.mp4")
        requireNotNull(resolver.openInputStream(uri)).use { input -> copy.outputStream().use { input.copyTo(it) } }
        val reader = MediaExtractor()
        var frames = 0
        try {
            reader.setDataSource(copy.path)
            val tracks = (0 until reader.trackCount).map(reader::getTrackFormat)
            for (mime in listOf("video/avc", "audio/mp4a-latm")) {
                val format = tracks.single { it.getString(MediaFormat.KEY_MIME) == mime }
                check(abs(format.getLong(MediaFormat.KEY_DURATION) / 1000 - expectedMs) < 500) { "Unexpected $mime duration for $expectedMs: $format" }
            }
            reader.selectTrack(tracks.indexOfFirst { it.getString(MediaFormat.KEY_MIME) == "video/avc" })
            check(reader.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0)
            while (reader.sampleTime >= 0L) {
                frames++
                if (!reader.advance()) break
            }
        } finally {
            reader.release()
        }
        ffmpeg("-xerror", "-i", copy.path, "-map", "0:v", "-map", "0:a", "-f", "null", "-")
        return frames
    }

    @Suppress("DEPRECATION")
    private fun ownedFiles(id: String, work: File, includePending: Boolean): Map<String, String> {
        val collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI
        val token = CompletedArtifactPublication(requireNotNull(work.parentFile)).read(id)?.token
        val columns = arrayOf(MediaStore.Downloads._ID, MediaStore.Downloads.RELATIVE_PATH,
            MediaStore.Downloads.DISPLAY_NAME, MediaStore.Downloads.OWNER_PACKAGE_NAME, MediaStore.Downloads.IS_PENDING)
        val root = "Download/media-dler/"
        return requireNotNull(resolver.query(MediaStore.setIncludePending(collection), columns,
            "${columns[1]} LIKE ? OR ${columns[2]} = ? OR ${columns[2]} = ?",
            arrayOf("$root$id %", "$id.mp4", "media-dler-$token.partial.mp4"), null)).use { rows ->
            buildMap {
                while (rows.moveToNext()) {
                    val path = rows.getString(1)
                    val name = rows.getString(2)
                    check(rows.getString(3) == context.packageName)
                    if (!includePending) check(rows.getInt(4) == 0)
                    check(path.startsWith("$root$id ") || path == root &&
                        (name == "$id.mp4" || token != null && name == "media-dler-$token.partial.mp4"))
                    put(ContentUris.withAppendedId(collection, rows.getLong(0)).toString(), path + name)
                }
            }
        }
    }
}
