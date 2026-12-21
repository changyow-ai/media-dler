package com.changyow.mediadler.data.post

import android.media.MediaExtractor
import android.media.MediaFormat
import com.changyow.mediadler.core.download.FormatSelector
import com.changyow.mediadler.core.model.FormatSelection
import com.changyow.mediadler.core.model.VideoQuality
import com.changyow.mediadler.data.ytdlp.EngineInitializer
import com.changyow.mediadler.data.ytdlp.EngineState
import com.changyow.mediadler.util.MimeTypes
import com.yausername.youtubedl_android.YoutubeDLRequest
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.nio.file.Files
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal class PostArchiveMediaDownloader(private val engine: EngineInitializer) {
    suspend fun save(media: PostMedia, directory: File, name: String, videoQuality: VideoQuality): PostArchiveMedia = when (media.kind) {
        PostMediaKind.IMAGE -> saveImage(media, directory, name)
        PostMediaKind.VIDEO -> saveVideo(media, directory, name, videoQuality)
    }

    private suspend fun saveImage(media: PostMedia, directory: File, name: String): PostArchiveMedia {
        val pending = File(directory, ".$name.part")
        try {
            download(media, pending)
            val extension = MimeTypes.imageExtensionFromContent(pending) ?: when (val brand = pending.fileTypeBrand()) {
                "avif", "avis" -> "avif"
                in HEIF_BRANDS -> "heic"
                else -> error("下載的內容不是支援的圖片（${brand.orEmpty().ifBlank { "無法識別格式" }}）")
            }
            val destination = File(directory, "$name.$extension")
            check(pending.renameTo(destination)) { "無法儲存貼文圖片" }
            val mime = if (extension == "avif") "image/avif" else MimeTypes.fromExtension(extension)
            return PostArchiveMedia("media/${destination.name}", mime)
        } finally {
            pending.delete()
        }
    }

    private suspend fun saveVideo(media: PostMedia, directory: File, name: String, videoQuality: VideoQuality): PostArchiveMedia {
        val destination = File(directory, "$name.mp4")
        val stream = media.downloadWithYtDlp || media.mimeType?.substringBefore(';') in STREAM_MIME_TYPES
        try {
            if (stream) {
                downloadVideoWithYtDlp(media, destination, videoQuality)
            } else {
                try {
                    download(media, destination)
                    check(destination.isMp4Video()) { "來源沒有可播放的 MP4 影片" }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (directError: Exception) {
                    destination.delete()
                    try {
                        downloadVideoWithYtDlp(media, destination, videoQuality)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (fallbackError: Exception) {
                        directError.addSuppressed(fallbackError)
                        throw directError
                    }
                }
            }
            engine.capVideoResolution(destination, videoQuality)
            return PostArchiveMedia("media/${destination.name}", "video/mp4", videoFingerprint(media.url))
        } catch (error: Exception) {
            destination.delete()
            throw error
        }
    }

    private suspend fun download(media: PostMedia, destination: File) {
        val context = currentCoroutineContext()
        val initialUri = URI(media.url)
        var target = initialUri
        repeat(6) {
            context.ensureActive()
            requireHttps(target)
            val sameOrigin = target.host.equals(initialUri.host, true) && target.port == initialUri.port
            val connection = (target.toURL().openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                connectTimeout = 15_000
                readTimeout = 20_000
                media.headers.forEach { (name, value) ->
                    if (sameOrigin || name.lowercase() in REDIRECT_HEADERS) setRequestProperty(name, value)
                }
                setRequestProperty("Accept-Encoding", "identity")
            }
            try {
                val status = connection.responseCode
                if (status in REDIRECT_CODES) {
                    val location = connection.getHeaderField("Location") ?: error("貼文媒體轉址缺少目的地")
                    target = target.resolve(location)
                } else {
                    check(status == HttpURLConnection.HTTP_OK) { "無法下載貼文媒體（HTTP $status）" }
                    val expected = connection.contentLengthLong
                    var copied = 0L
                    connection.inputStream.use { input ->
                        destination.outputStream().use { output ->
                            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                            while (true) {
                                context.ensureActive()
                                val count = input.read(buffer)
                                if (count < 0) break
                                output.write(buffer, 0, count)
                                copied += count
                            }
                            output.fd.sync()
                        }
                    }
                    check(copied > 0 && (expected < 0 || copied == expected)) { "貼文媒體下載不完整" }
                    return
                }
            } finally {
                connection.disconnect()
            }
        }
        error("貼文媒體轉址過多")
    }

    private suspend fun downloadVideoWithYtDlp(media: PostMedia, destination: File, videoQuality: VideoQuality) {
        requireHttps(URI(media.url))
        val state = engine.ensureInit()
        if (state is EngineState.Failed) error(state.message)
        val working = Files.createTempDirectory(destination.toPath().parent, ".video-").toFile()
        try {
            val request = YoutubeDLRequest(media.url).apply {
                addOption("--no-playlist")
                addOption("--playlist-items", "1")
                addOption("--socket-timeout", "20")
                addOption("--no-progress")
                addOption("--no-warnings")
                addCommands(FormatSelector.args(FormatSelection.PostVideo(videoQuality)))
                addOption("--output", File(working, "video.%(ext)s").absolutePath)
                addCommands(media.headers.flatMap { (name, value) -> listOf("--add-headers", "$name:$value") })
            }
            engine.executeDownload(request) { }
            val downloaded = File(working, "video.mp4")
            check(downloaded.isMp4Video()) { "來源沒有可播放的 MP4 影片" }
            check(downloaded.renameTo(destination)) { "無法儲存貼文影片" }
        } finally {
            working.deleteRecursively()
        }
    }

    private fun File.isMp4Video(): Boolean {
        if (!isFile) return false
        val brand = fileTypeBrand() ?: return false
        if (brand in HEIF_BRANDS || brand in NON_VIDEO_BRANDS) return false
        val extractor = MediaExtractor()
        return try {
            extractor.setDataSource(absolutePath)
            (0 until extractor.trackCount).any { index ->
                extractor.getTrackFormat(index).getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true
            }
        } catch (_: IOException) {
            false
        } finally {
            extractor.release()
        }
    }

    private fun File.fileTypeBrand(): String? = inputStream().use { input ->
        val header = ByteArray(12)
        if (input.read(header) == header.size && String(header, 4, 4, Charsets.US_ASCII) == "ftyp") {
            String(header, 8, 4, Charsets.US_ASCII)
        } else null
    }

    private fun requireHttps(uri: URI) {
        require(uri.scheme.equals("https", true) && uri.host != null && uri.rawUserInfo == null) {
            "貼文媒體網址無效"
        }
    }

    private companion object {
        val HEIF_BRANDS = setOf("heic", "heix", "hevc", "hevx", "mif1", "msf1")
        val NON_VIDEO_BRANDS = setOf("avif", "avis", "M4A ", "M4B ")
        val STREAM_MIME_TYPES = setOf("application/dash+xml", "application/vnd.apple.mpegurl", "application/x-mpegurl")
        val REDIRECT_HEADERS = setOf("accept", "accept-language", "origin", "referer", "user-agent")
        val REDIRECT_CODES = setOf(301, 302, 303, 307, 308)
    }
}
