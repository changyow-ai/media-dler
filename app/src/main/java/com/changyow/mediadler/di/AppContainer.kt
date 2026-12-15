package com.changyow.mediadler.di

import android.app.Application
import com.changyow.mediadler.core.repo.Downloader
import com.changyow.mediadler.core.repo.MediaExtractor
import com.changyow.mediadler.core.repo.SeriesSearch
import com.changyow.mediadler.core.repo.SettingsRepository
import com.changyow.mediadler.data.history.HistoryStore
import com.changyow.mediadler.data.post.InstagramPostExtractor
import com.changyow.mediadler.data.post.PostArchivePublisher
import com.changyow.mediadler.data.post.PostArchiveStore
import com.changyow.mediadler.data.post.RedditPostExtractor
import com.changyow.mediadler.data.post.SocialPostPlatform
import com.changyow.mediadler.data.post.ThreadsPostExtractor
import com.changyow.mediadler.data.post.XPostExtractor
import com.changyow.mediadler.data.queue.SqliteDownloadQueueStore
import com.changyow.mediadler.data.catalog.SiteSeriesCatalogExtractor
import com.changyow.mediadler.data.catalog.SiteSeriesSearch
import com.changyow.mediadler.data.settings.DataStoreSettingsRepository
import com.changyow.mediadler.data.storage.MediaStoreStorage
import com.changyow.mediadler.data.storage.SafStorage
import com.changyow.mediadler.data.storage.DownloadPublisher
import com.changyow.mediadler.data.ytdlp.EngineInitializer
import com.changyow.mediadler.data.ytdlp.YtDlpDownloader
import com.changyow.mediadler.data.RoutingMediaExtractor
import com.changyow.mediadler.data.catalog.SeriesMediaExtractor
import com.changyow.mediadler.data.web.SitePageClient
import com.changyow.mediadler.data.threads.ThreadsExtractor
import com.changyow.mediadler.data.shopee.ShopeeExtractor
import com.changyow.mediadler.data.ytdlp.YtDlpMediaExtractor
import com.changyow.mediadler.download.DownloadQueue
import com.changyow.mediadler.download.PreviewStore
import com.changyow.mediadler.download.DownloadRunner
import com.changyow.mediadler.download.DownloadNetworkMonitor
import com.changyow.mediadler.download.DownloadRecovery
import com.changyow.mediadler.download.DownloadObserver
import com.changyow.mediadler.download.QueuedRequestResolver
import com.changyow.mediadler.core.model.AppSettings
import com.changyow.mediadler.core.model.OnDeviceBackend
import com.changyow.mediadler.core.model.TranscribeEngine
import com.changyow.mediadler.data.transcribe.TranscriptStore
import com.changyow.mediadler.transcribe.CloudTranscriptionEngine
import com.changyow.mediadler.transcribe.LinkAudioResolver
import com.changyow.mediadler.transcribe.SherpaModelManager
import com.changyow.mediadler.transcribe.SherpaOnnxEngine
import com.changyow.mediadler.transcribe.StreamingEngine
import com.changyow.mediadler.transcribe.TranscriptionManager
import com.changyow.mediadler.transcribe.WhisperCppEngine
import com.changyow.mediadler.transcribe.WhisperModelManager
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

/** Lightweight manual dependency container — wiring is explicit, no annotation processing. */
class AppContainer(application: Application, isAppForeground: () -> Boolean = { false }) {

    val engine = EngineInitializer(application)
    val settingsRepository: SettingsRepository = DataStoreSettingsRepository(application)
    val sharingController = com.changyow.mediadler.sharing.SharingController(application)
    val historyStore = HistoryStore(application)
    // Android 9 exposes /data/user/0 as a framework symlink; canonicalize the
    // trusted base so task-local checkpoint paths can still reject symlinks.
    private val downloadWorkRoot = File(application.noBackupFilesDir.canonicalFile, "download-work")
    val mediaStoreStorage = MediaStoreStorage(application)
    val safStorage = SafStorage(application)
    private val downloadPublisher = DownloadPublisher(settingsRepository, mediaStoreStorage, safStorage, downloadWorkRoot)
    val downloadQueue = DownloadQueue(SqliteDownloadQueueStore(application), downloadWorkRoot, downloadPublisher::discard)
    val previewStore = PreviewStore(application)

    // Transcription engines, all implementing StreamingEngine: on-device whisper.cpp (ggml) and
    // sherpa-onnx (ONNX: SenseVoice/Paraformer/Qwen3), plus a cloud OpenRouter backend (opt-in,
    // user-supplied key). The service picks per the transcribeEngine + (for on-device) model backend.
    val whisperModelManager = WhisperModelManager(application)
    val sherpaModelManager = SherpaModelManager(application)
    val whisperCppEngine = WhisperCppEngine(application, whisperModelManager, settingsRepository)
    val sherpaOnnxEngine = SherpaOnnxEngine(application, sherpaModelManager, settingsRepository)
    val cloudTranscriptionEngine = CloudTranscriptionEngine(application, settingsRepository)

    /** On-device routes to whisper.cpp or sherpa-onnx by the chosen model's backend; cloud is cloud. */
    fun streamingEngine(settings: AppSettings): StreamingEngine = when (settings.transcribeEngine) {
        TranscribeEngine.CLOUD -> cloudTranscriptionEngine
        TranscribeEngine.ON_DEVICE -> when (settings.transcribeModel.backend) {
            OnDeviceBackend.WHISPER_CPP -> whisperCppEngine
            OnDeviceBackend.SHERPA -> sherpaOnnxEngine
        }
    }

    private val threads = ThreadsExtractor()
    private val ytDlp = YtDlpMediaExtractor(engine)
    private val sitePages = SitePageClient()
    val mediaExtractor: MediaExtractor = RoutingMediaExtractor(
        threads = threads,
        fallback = ytDlp,
        shopee = ShopeeExtractor(application),
        series = SeriesMediaExtractor(sitePages),
    )
    private val postArchiveRoot = File(application.filesDir, "post-archives").canonicalFile
    val postArchives = PostArchiveStore(postArchiveRoot, engine)
    internal val postArchivePublisher = PostArchivePublisher(
        settingsRepository, mediaStoreStorage, safStorage, postArchiveRoot, postArchives,
    )
    internal val postExtractors = mapOf(
        SocialPostPlatform.THREADS to ThreadsPostExtractor(threads = threads),
        SocialPostPlatform.INSTAGRAM to InstagramPostExtractor(fetchInfo = ytDlp::extractInfo),
        SocialPostPlatform.X to XPostExtractor(fetchInfo = ytDlp::extractInfo),
        SocialPostPlatform.REDDIT to RedditPostExtractor(),
    )
    val seriesSearch: SeriesSearch = SiteSeriesSearch(sitePages)
    val seriesCatalogExtractor = SiteSeriesCatalogExtractor(sitePages)

    // Resolves a shared link to captions (CC shortcut) or a downloaded audio file (milestone 2).
    // Threads links are routed through mediaExtractor first (yt-dlp can't extract Threads).
    val linkAudioResolver = LinkAudioResolver(application, engine, mediaExtractor)

    // Background transcription: persisted jobs, live state, queue, resume + cancel (milestone 2b).
    val transcriptStore = TranscriptStore(application)
    val transcriptionManager = TranscriptionManager(application, transcriptStore, isAppForeground)

    val downloader: Downloader = YtDlpDownloader(
        engine = engine,
        publisher = downloadPublisher,
        workRoot = downloadWorkRoot,
        settingsRepository = settingsRepository,
    )
    private val downloadScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val downloadNetwork = DownloadNetworkMonitor(application)
    val downloadRunner = DownloadRunner(downloadQueue, QueuedRequestResolver(mediaExtractor), downloader, downloadScope,
        DownloadObserver(application, downloadQueue, historyStore, previewStore), downloadNetwork.available)
    val downloadRecovery = DownloadRecovery(application, downloadQueue, downloadNetwork, downloadScope)
}
