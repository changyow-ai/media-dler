package com.changyow.mediadler.data.ytdlp

import android.app.Application
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import com.changyow.mediadler.core.download.VideoSplitPlan
import com.changyow.mediadler.core.extract.SeriesSite
import com.changyow.mediadler.core.model.AdRemovalPolicy
import com.changyow.mediadler.core.model.VideoQuality
import com.changyow.mediadler.core.transcribe.FfmpegPcm
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import com.yausername.youtubedl_android.YoutubeDLResponse
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull

sealed interface EngineState {
    data object Initializing : EngineState
    data object Ready : EngineState
    data class Failed(val message: String) : EngineState
}

/** Initializes and keeps the bundled yt-dlp + ffmpeg runtimes up to date. */
class EngineInitializer(private val application: Application) {

    private val _state = MutableStateFlow<EngineState>(EngineState.Initializing)
    val state: StateFlow<EngineState> = _state.asStateFlow()

    private val mutex = Mutex()
    private val runtime = EngineRuntimeAccess()

    suspend fun ensureInit(): EngineState = mutex.withLock {
        if (_state.value is EngineState.Ready) return EngineState.Ready
        try {
            withContext(Dispatchers.IO) {
                YoutubeDL.getInstance().init(application)
                FFmpeg.getInstance().init(application)
            }
            _state.value = EngineState.Ready
        } catch (t: Throwable) {
            _state.value = EngineState.Failed(t.message ?: "yt-dlp 初始化失敗")
        }
        _state.value
    }

    /** Current bundled yt-dlp version (null if not yet initialized). */
    fun version(): String? = runCatching { YoutubeDL.getInstance().version(application) }.getOrNull()

    /** Blocking call; callers use runInterruptible so waiting/running work can be cancelled. */
    fun execute(
        request: YoutubeDLRequest,
        processId: String = UUID.randomUUID().toString(),
        callback: (Float, Long, String) -> Unit = { _, _, _ -> },
    ): YoutubeDLResponse = runtime.execute {
        try {
            YoutubeDL.getInstance().execute(request, processId, callback)
        } catch (error: Throwable) {
            // Clean up before releasing access to the archive. The SDK also destroys
            // its native process when execute is interrupted.
            runCatching { YoutubeDL.getInstance().destroyProcessById(processId) }
            throw error
        }
    }

    /** Download-only supervision; archive access lasts through native exit and output-reader cleanup. */
    suspend fun executeDownload(
        request: YoutubeDLRequest,
        hlsResumeSession: File? = null,
        onLine: (String) -> Unit,
    ) {
        executeNative { paths, process ->
            if (!request.hasOption("--cache-dir") || request.getOption("--cache-dir") == null) {
                request.addOption("--no-cache-dir")
            }
            request.addOption("--ffmpeg-location", paths.ffmpeg.absolutePath)
            request.addOption("--js-runtimes", "quickjs:${paths.quickJs.absolutePath}")
            if ("libaria2c.so" in request.buildCommand()) {
                request.addOption("--external-downloader-args", "aria2c:--summary-interval=1")
                request.addOption("--external-downloader-args", "aria2c:--ca-certificate=${paths.certificate.absolutePath}")
            }
            val entry = if (hlsResumeSession == null) listOf(paths.ytdlp.absolutePath) else {
                val adapter = File(hlsResumeSession.parentFile, "runner.py")
                application.assets.open("hls_resume.py").use { input ->
                    adapter.outputStream().use { output -> input.copyTo(output) }
                }
                application.assets.open("hls_media_validation.py").use { input ->
                    File(hlsResumeSession.parentFile, "hls_media_validation.py").outputStream().use { output ->
                        input.copyTo(output)
                    }
                }
                listOf(adapter.absolutePath, "--spec", hlsResumeSession.absolutePath,
                    "--ytdlp", paths.ytdlp.absolutePath, "--validation-ffmpeg", paths.ffmpeg.absolutePath)
            }
            process.execute(entry + request.buildCommand(), onLine)
        }
    }

    internal fun adRuntime(site: SeriesSite, mode: AdRemovalPolicy, skip: Boolean) =
        SeriesAdRuntime(site, mode, skip) { name -> application.assets.open(name).use { it.readBytes() } }

    internal suspend fun prepareHlsAds(
        workDir: File,
        original: PreparedHlsResume,
        rateLimit: Long?,
        ads: SeriesAdRuntime,
        onStage: (String) -> Unit,
    ): PreparedHlsResume = withContext(Dispatchers.IO) {
        val files = if (ads.weighted) WeightedHlsAds.files(workDir) else ConfirmedHlsAds.files(workDir, ads.confirmedPolicy)
        files.writeInput(original, requireNotNull(ads.hlsPolicy), rateLimit, (ads.catalog != null).takeIf { ads.weighted })
        ads.modules.forEach { (name, bytes) -> File(files.directory, name).writeBytes(bytes) }
        executeNative { paths, process ->
            check(paths.ffprobe.isFile && paths.ffprobe.canExecute()) { "影片檢查引擎不完整" }
            if (!ads.weighted) {
                process.execute(listOf(files.script.absolutePath, "--input", files.input.absolutePath,
                    "--catalog", files.catalog.absolutePath, "--plan", files.plan.absolutePath,
                    "--ffmpeg", paths.ffmpeg.absolutePath, "--ffprobe", paths.ffprobe.absolutePath)) { line ->
                    if (line.startsWith("HLS_AD_")) onStage(line)
                }
            } else AndroidAdOcr(files.directory).use { ocr ->
                val catalogArgs = if (ads.catalog == null) emptyList() else {
                    val catalog = File(files.directory, WeightedHlsAds.CATALOG_FILE)
                    catalog.writeBytes(ads.catalog)
                    listOf("--catalog", catalog.absolutePath)
                }
                process.execute(listOf(File(files.directory, "weighted_hls_ads.py").absolutePath,
                    "--input", files.input.absolutePath,
                    "--policy", files.catalog.absolutePath, "--plan", files.plan.absolutePath,
                    "--ffmpeg", paths.ffmpeg.absolutePath, "--ffprobe", paths.ffprobe.absolutePath) + catalogArgs) { line ->
                    if (!ocr.handle(line) && (line.startsWith("HLS_AD_STAGE ") ||
                        line.startsWith("HLS_AD_CANDIDATE ") || line.startsWith("HLS_AD_PROGRESS "))) onStage(line)
                }
            }
            files.readResult(original)
        }
    }

    /** A filtered playlist is not a completed, playable publication until this succeeds. */
    internal suspend fun validateHlsMedia(source: File, hls: PreparedHlsResume, audioOnly: Boolean) = executeNative { paths, process ->
        val directory = requireNotNull(hls.adPlan).parentFile
        val validation = File(directory, "media-validation.json")
        val expected = Regex("(?m)^#EXTINF:([0-9.]+),").findAll(hls.manifest)
            .sumOf { it.groupValues[1].toDouble() }
        process.execute(listOf(File(directory, "weighted_hls_ads.py").absolutePath,
            "--validate-media", source.absolutePath, "--expected-duration", expected.toString(),
            "--validation-result", validation.absolutePath,
            "--validation-session", File(directory, "session.json").absolutePath,
            "--ffmpeg", paths.ffmpeg.absolutePath, "--ffprobe", paths.ffprobe.absolutePath) +
            if (audioOnly) listOf("--audio-only") else emptyList()) {}
        check(validation.isFile && validation.length() in 1..65_536) { "去廣告影片驗證未完成" }
        val value = Json.parseToJsonElement(validation.readText()).jsonObject
        check(value["status"]?.jsonPrimitive?.content == "valid" &&
            value["media_size"]?.jsonPrimitive?.longOrNull == source.length() &&
            value["media_mode"]?.jsonPrimitive?.content == (if (audioOnly) "audio" else "video") &&
            value["full_av_decode"]?.jsonPrimitive?.booleanOrNull == true &&
            value["packet_dts_monotonic"]?.jsonPrimitive?.booleanOrNull == true) { "去廣告影片驗證未通過" }
    }

    /** Native children share download cancellation and finish before a result can be published. */
    suspend fun cleanKnownAds(source: File, mp4Asset: String, onStage: (String) -> Unit): AdCleanupResult = withContext(Dispatchers.IO) {
        val files = AdCleanupFiles.create(source)
        try {
            val result = executeNative { paths, process ->
                check(paths.ffprobe.isFile && paths.ffprobe.canExecute()) { "影片檢查引擎不完整" }
                application.assets.open("ad_cleanup.py").use { input ->
                    files.script.outputStream().use { output -> input.copyTo(output) }
                }
                application.assets.open(mp4Asset).use { input ->
                    files.signatures.outputStream().use { output -> input.copyTo(output) }
                }
                process.execute(listOf(files.script.absolutePath,
                    "--input", source.absolutePath, "--output", files.output.absolutePath,
                    "--result", files.result.absolutePath, "--signatures", files.signatures.absolutePath,
                    "--ffmpeg", paths.ffmpeg.absolutePath, "--ffprobe", paths.ffprobe.absolutePath)) { line ->
                    if (line.startsWith("AD_CLEANUP_STAGE ")) {
                        val stage = line.removePrefix("AD_CLEANUP_STAGE ")
                        if (stage in setOf("scan", "probe", "remux", "validate")) onStage(stage)
                    }
                }
                files.readResult()
            }
            // A cleaned artifact stays with the task's durable publication journal.
            if (result.removedAds == 0) files.directory.deleteRecursively()
            result
        } catch (error: Throwable) {
            // executeNative has acknowledged native exit before any staged files are removed.
            files.directory.deleteRecursively()
            throw error
        }
    }

    /**
     * Decodes a local audio window with the already-bundled FFmpeg, bypassing platform extractor and
     * codec bugs. The caller owns the temporary output, timeout, and bounded PCM read. Native process
     * supervision retains ownership until cancellation has stopped FFmpeg and its output readers.
     */
    suspend fun decodeAudioRange(input: File, output: File, startMs: Long, endMs: Long) {
        require(input.isFile && input.canRead()) { "無法讀取轉錄音訊" }
        require(output.parentFile?.isDirectory == true) { "PCM 暫存目錄不存在" }
        executeFfmpeg(FfmpegPcm.arguments(input, output, startMs, endMs))
    }

    private fun videoShortSide(file: File): Int? {
        val extractor = MediaExtractor()
        return try {
            extractor.setDataSource(file.absolutePath)
            val video = (0 until extractor.trackCount).asSequence().map(extractor::getTrackFormat)
                .firstOrNull { it.getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true }
                ?: return null
            minOf(video.getInteger(MediaFormat.KEY_WIDTH), video.getInteger(MediaFormat.KEY_HEIGHT))
        } catch (_: IOException) {
            null
        } finally {
            extractor.release()
        }
    }

    internal suspend fun requirePostVideo(file: File, remuxIfNeeded: Boolean) {
        if (videoShortSide(file) != null) return
        check(remuxIfNeeded) { "來源沒有可播放的 MP4 影片" }
        val output = File.createTempFile(".remux-", ".mp4", file.parentFile)
        try {
            executeFfmpeg(listOf("-nostdin", "-v", "error", "-y", "-f", "mov", "-i", file.absolutePath,
                "-map", "0:V:0", "-map", "0:a?", "-c", "copy", "-movflags", "+faststart", output.absolutePath))
            checkNotNull(videoShortSide(output)) { "來源沒有可播放的 MP4 影片" }
            currentCoroutineContext().ensureActive()
            Files.move(output.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            output.delete()
        }
    }

    internal suspend fun capVideoResolution(file: File, quality: VideoQuality, onResizing: () -> Unit = {}) {
        val limit = quality.maxHeight ?: return
        val resolution = checkNotNull(videoShortSide(file)) { "無法讀取影片解析度" }
        if (resolution <= limit) return
        onResizing()
        val output = File.createTempFile(".quality-", ".mp4", file.parentFile)
        try {
            val scale = "scale=w='if(lte(iw,ih),$limit,-2)':h='if(lte(iw,ih),-2,$limit)'"
            executeFfmpeg(listOf("-nostdin", "-v", "error", "-y", "-i", file.absolutePath,
                "-map", "0:V:0", "-map", "0:a?", "-vf", scale, "-c:v", "libx264", "-preset", "veryfast",
                "-pix_fmt", "yuv420p", "-c:a", "copy", "-movflags", "+faststart", output.absolutePath))
            check(output.length() > 0) { "無法調整影片解析度" }
            currentCoroutineContext().ensureActive()
            Files.move(output.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            output.delete()
        }
    }

    internal suspend fun splitVideo(file: File): List<Pair<File, Long>> {
        val directory = File(file.parentFile, "video-parts")
        if (directory.exists()) check(directory.deleteRecursively()) { "無法清除上次分檔暫存" }
        check(directory.mkdir()) { "無法建立分檔暫存" }
        val metadata = MediaMetadataRetriever()
        fun durationMs(input: File): Long? {
            metadata.setDataSource(input.absolutePath)
            return metadata.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()
                ?.takeIf { it > 0 }
        }
        try {
            val duration = try { durationMs(file) } catch (_: RuntimeException) { null }
            val cuts = VideoSplitPlan.cutSeconds(duration?.let { (it + 999) / 1000 })
            if (duration != null && cuts.isEmpty() && file.extension.equals("mp4", true)) return listOf(file to duration)
            val arguments = listOf("-nostdin", "-v", "error", "-xerror", "-i", file.absolutePath,
                "-map", "0:V:0", "-map", "0:a?", "-c", "copy")
            val output = if (cuts.isEmpty()) listOf(File(directory, "part_001.mp4").absolutePath)
            else listOf("-f", "segment", "-segment_times", cuts.joinToString(","), "-segment_time_delta", "0.001",
                "-segment_start_number", "1",
                "-reset_timestamps", "1", File(directory, "part_%03d.mp4").absolutePath)
            executeFfmpeg(arguments + output)
            val parts = checkNotNull(directory.listFiles()).sortedBy { it.name }
            check(parts.size in 1..VideoSplitPlan.MAX_PARTS) { "分檔影片數量異常" }
            return parts.map {
                currentCoroutineContext().ensureActive()
                it to checkNotNull(durationMs(it)) { "無法讀取分檔影片的片長" }
            }
        } catch (error: Throwable) {
            directory.deleteRecursively()
            throw error
        } finally {
            metadata.release()
        }
    }

    private suspend fun executeFfmpeg(arguments: List<String>) {
        executeNative { paths, process ->
            check(paths.ffmpeg.canExecute()) { "FFmpeg 引擎不完整" }
            process.execute(listOf("-c", "import os, sys; os.execv(sys.argv[1], sys.argv[1:])",
                paths.ffmpeg.absolutePath) + arguments) {}
        }
    }

    private data class NativePaths(
        val python: File,
        val pythonHome: File,
        val certificate: File,
        val ffmpeg: File,
        val ffprobe: File,
        val quickJs: File,
        val ytdlp: File,
        val environment: Map<String, String>,
    )

    private fun nativePaths(): NativePaths {
        // Pinned SDK 0.18.1 layout, derived from public constants and Android context dirs.
        val base = File(application.noBackupFilesDir, YoutubeDL.baseName)
        val packages = File(base, "packages")
        val binaries = File(application.applicationInfo.nativeLibraryDir)
        val pythonHome = File(packages, "python/usr")
        val certificate = File(pythonHome, "etc/tls/cert.pem")
        return NativePaths(
            File(binaries, "libpython.so"), pythonHome, certificate,
            File(binaries, "libffmpeg.so"), File(binaries, "libffprobe.so"),
            File(binaries, "libqjs.so"), File(File(base, YoutubeDL.ytdlpDirName), YoutubeDL.ytdlpBin),
            mapOf(
                "LD_LIBRARY_PATH" to listOf("python", "ffmpeg", "aria2c")
                    .joinToString(":") { File(packages, "$it/usr/lib").absolutePath },
                "SSL_CERT_FILE" to certificate.absolutePath,
                "PATH" to listOfNotNull(System.getenv("PATH"), binaries.absolutePath).joinToString(":"),
                "PYTHONHOME" to pythonHome.absolutePath,
                "HOME" to pythonHome.absolutePath,
                "TMPDIR" to application.cacheDir.absolutePath,
            ),
        )
    }

    private suspend fun <T> executeNative(work: (NativePaths, NativeDownloadProcess) -> T): T {
        val initialized = ensureInit()
        currentCoroutineContext().ensureActive()
        check(initialized is EngineState.Ready) {
            "引擎初始化失敗：${(initialized as? EngineState.Failed)?.message.orEmpty()}"
        }
        val paths = nativePaths()
        val process = NativeDownloadProcess(paths.python, paths.environment)
        // A caller's canceled job must not release the archive while its native writers survive.
        val workerScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val execution = workerScope.async {
            runtime.execute {
                check(paths.python.isFile && paths.python.canExecute() && paths.ytdlp.isFile && paths.pythonHome.isDirectory &&
                    paths.certificate.isFile && paths.ffmpeg.isFile && paths.quickJs.isFile) {
                    "下載引擎檔案不完整，請重新啟動 App 初始化引擎"
                }
                work(paths, process)
            }
        }
        try {
            return execution.await()
        } catch (cancelled: CancellationException) {
            process.cancel()
            withContext(NonCancellable) {
                try { execution.await() } catch (_: Throwable) { /* Preserve caller cancellation after native cleanup. */ }
            }
            throw cancelled
        } finally {
            workerScope.cancel()
        }
    }

    /**
     * Updates the bundled yt-dlp. The shipped copy goes stale quickly (YouTube in
     * particular breaks yt-dlp often), so refreshing it is what keeps downloads working.
     */
    suspend fun update(
        channel: YoutubeDL.UpdateChannel = YoutubeDL.UpdateChannel._STABLE,
    ): Result<String> = withContext(Dispatchers.IO) {
        val state = ensureInit()
        if (state is EngineState.Failed) {
            return@withContext Result.failure(IllegalStateException("引擎初始化失敗：${state.message}"))
        }
        val context = currentCoroutineContext()
        try {
            Result.success(runtime.update {
                context.ensureActive()
                when (YoutubeDL.getInstance().updateYoutubeDL(application, channel)) {
                    YoutubeDL.UpdateStatus.DONE -> "已更新 yt-dlp 至 ${version() ?: "最新版"}"
                    YoutubeDL.UpdateStatus.ALREADY_UP_TO_DATE -> "已是最新（yt-dlp ${version() ?: "?"}）"
                    else -> "yt-dlp ${version() ?: ""}"
                }
            })
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Result.failure(error)
        }
    }
}
