package com.changyow.mediadler

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.core.content.IntentCompat
import androidx.lifecycle.lifecycleScope
import androidx.work.WorkManager
import com.changyow.mediadler.core.extract.UrlExtractor
import com.changyow.mediadler.core.extract.SpecialSources
import com.changyow.mediadler.core.model.DownloadRequest
import com.changyow.mediadler.core.model.DownloadTarget
import com.changyow.mediadler.core.model.FormatSelection
import com.changyow.mediadler.core.model.MediaItem
import com.changyow.mediadler.core.model.SourceContext
import com.changyow.mediadler.core.model.VideoQuality
import com.changyow.mediadler.data.post.PostTrackingStore
import com.changyow.mediadler.data.post.SocialPost
import com.changyow.mediadler.data.post.SocialPostPlatform
import com.changyow.mediadler.data.post.XPostExtractor
import com.changyow.mediadler.download.DownloadService
import com.changyow.mediadler.download.PostBackupWorker
import com.changyow.mediadler.transcribe.AudioExtractionService
import com.changyow.mediadler.transcribe.TranscriptJob
import com.changyow.mediadler.transcribe.TranscriptStatus
import com.changyow.mediadler.transcribe.TranscriptionRoute
import com.changyow.mediadler.transcribe.TranscriptionService
import com.changyow.mediadler.ui.picker.ImageTextDialog
import com.changyow.mediadler.ui.picker.LocalMediaSheet
import com.changyow.mediadler.ui.picker.PostBackupSheet
import com.changyow.mediadler.ui.picker.ShareSheet
import com.changyow.mediadler.ui.picker.SocialPostShareSheet
import com.changyow.mediadler.ui.series.SeriesPickerScreen
import com.changyow.mediadler.ui.theme.MediaDlerTheme
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
import java.util.UUID

/** Transparent entry point for shared links/media and ACTION_PROCESS_TEXT selections. */
open class ShareReceiverActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // The exported share entry always retains the normal chooser. Only our
        // non-exported Activity may use the explicit in-app transcription shortcut.
        val directTranscribe = this is TaskTranscribeActivity && intent.getBooleanExtra(EXTRA_TRANSCRIBE_ONLY, false)

        if (intent.action == Intent.ACTION_SEND && intent.type?.startsWith("image/") == true) {
            val image = IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)
                ?: intent.clipData?.takeIf { it.itemCount == 1 }?.getItemAt(0)?.uri
            if (image?.scheme != "content" || image.authority.isNullOrBlank()) {
                Toast.makeText(this, "無法讀取分享的圖片", Toast.LENGTH_SHORT).show()
                finish()
                return
            }
            setContent { MediaDlerTheme { ImageTextDialog(image) { finish() } } }
            return
        }

        // A shared local media file: ask what to do. Video → 轉文字 or 取出聲音; audio → 轉文字 only.
        val mediaStream = extractMediaStream(intent)
        if (mediaStream != null) {
            if (directTranscribe) {
                transcribeLocalFile(mediaStream)
                return
            }
            val isVideo = intent.type?.startsWith("video/") == true
            setContent {
                MediaDlerTheme {
                    LocalMediaSheet(
                        isVideo = isVideo,
                        onText = { transcribeLocalFile(mediaStream) },
                        onAudio = {
                            lifecycleScope.launch {
                                val message = AudioExtractionService.start(this@ShareReceiverActivity, mediaStream)
                                Toast.makeText(this@ShareReceiverActivity, message, Toast.LENGTH_LONG).show()
                                finish()
                            }
                        },
                        onClose = { finish() },
                    )
                }
            }
            return
        }

        val url = extractUrl(intent)
        if (url == null) {
            Toast.makeText(this, "找不到可下載或轉錄的內容", Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        if (XPostExtractor.hasInvalidStatusId(url)) {
            Toast.makeText(this, "X 貼文連結無效，請重新複製完整連結", Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        if (directTranscribe) {
            transcribeUrl(url)
            return
        }
        if (SpecialSources.catalogOrNull(url) != null) {
            enableEdgeToEdge()
            setContent {
                MediaDlerTheme {
                    SeriesPickerScreen(url = url, onSubmitted = { count ->
                        DownloadService.start(this)
                        Toast.makeText(this, "已加入 $count 個下載", Toast.LENGTH_SHORT).show()
                        finish()
                    }, onClose = { finish() })
                }
            }
            return
        }
        val forcePicker = intent.getBooleanExtra(EXTRA_MANUAL_PICKER, false)
        val socialPlatform = SocialPostPlatform.fromUrl(url)
        val tracking = PostTrackingStore(applicationContext)
        setContent {
            MediaDlerTheme {
                var download by rememberSaveable { mutableStateOf(forcePicker) }
                var backupId by rememberSaveable { mutableStateOf<UUID?>(null) }
                var sharedAt by rememberSaveable {
                    mutableStateOf(if (intent.action == Intent.ACTION_SEND) System.currentTimeMillis() else null)
                }
                val transcribe = { transcribeUrl(url) }
                val jobId = backupId
                if (jobId != null) {
                    val work = remember(jobId) { WorkManager.getInstance(this).getWorkInfoByIdFlow(jobId) }
                    PostBackupSheet(work, onClose = { finish() })
                } else if (!download && socialPlatform != null) {
                    SocialPostShareSheet(
                        platform = socialPlatform.label,
                        sharedUrl = url,
                        loadQuality = { appContainer.settingsRepository.settings.first().defaultVideoQuality },
                        loadPost = {
                            val post = appContainer.postExtractors.getValue(socialPlatform).extract(url)
                            sharedAt?.let { received ->
                                try {
                                    tracking.recordShare(post, socialPlatform.label, received)
                                } catch (_: IOException) {
                                    Toast.makeText(this, "無法記錄今日分享", Toast.LENGTH_SHORT).show()
                                }
                                sharedAt = null
                            }
                            post
                        },
                        onSaveLater = { post, lifetime ->
                            try {
                                tracking.save(post, socialPlatform.label, lifetime)
                                Toast.makeText(this, "已${lifetime.label}", Toast.LENGTH_SHORT).show()
                                finish()
                                null
                            } catch (_: IOException) {
                                "無法暫存貼文，請再試一次"
                            }
                        },
                        onBackup = { post, note, selection, quality ->
                            val backup = PostBackupWorker.Request(url, note, selection, quality)
                            try {
                                backupId = PostBackupWorker.enqueue(this, backup, preview = post)
                                if (backupId == null) "這則貼文正在備份，這次的選擇與備註尚未儲存" else null
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (_: Exception) {
                                "無法開始貼文備份，請再試一次"
                            }
                        },
                        onDownloadVideos = { post, quality -> enqueuePostVideos(post, quality, socialPlatform) },
                        onDownload = { download = true },
                        onTranscribe = transcribe,
                        onClose = { finish() },
                    )
                } else {
                    ShareSheet(
                        url = url,
                        forcePicker = download,
                        onSubmitted = { DownloadService.start(this) },
                        onTranscribe = transcribe,
                        onClose = { finish() },
                    )
                }
            }
        }
    }

    private suspend fun enqueuePostVideos(post: SocialPost, quality: VideoQuality, platform: SocialPostPlatform): String? {
        val headline = post.article?.title ?: post.text.lineSequence().firstOrNull(String::isNotBlank)?.trim()
        val title = listOfNotNull(post.author, headline).joinToString(" · ").take(100).ifBlank { "${platform.label} 貼文" }
        val selection = FormatSelection.PostVideo(quality)
        val source = SourceContext(post.sourceUrl, post.sourceUrl)
        val requests = post.media.mapIndexed { index, video ->
            val item = MediaItem(
                sourceUrl = video.url,
                playlistIndex = 1.takeIf { video.downloadWithYtDlp },
                id = (index + 1).toString(),
                title = if (post.media.size == 1) title else "$title - 影片 ${index + 1}",
                thumbnailUrl = video.thumbnailUrl,
                durationSeconds = null,
                isImage = false,
                formats = emptyList(),
                source = source,
                downloadTarget = if (video.downloadWithYtDlp) DownloadTarget.PAGE else DownloadTarget.DIRECT,
                httpHeaders = video.headers,
            )
            DownloadRequest(item, selection)
        }
        return try {
            val ids = withContext(Dispatchers.IO) { appContainer.downloadQueue.submitRequests(requests) }
            DownloadService.start(this)
            Toast.makeText(this, "已加入 ${ids.size} 個下載", Toast.LENGTH_SHORT).show()
            finish()
            null
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            "無法保存下載任務"
        }
    }

    private fun transcribeUrl(url: String) {
        lifecycleScope.launch {
            val route = TranscriptionRoute.from(appContainer.settingsRepository.settings.first())
            appContainer.transcriptionManager.awaitHydrated()
            startTranscribe(TranscriptJob.idFor(url), url, isUrl = true, label = url, route = route)
            finish()
        }
    }

    private fun transcribeLocalFile(uri: Uri) {
        val label = TranscribeActivity.displayName(this, uri)
        val id = TranscriptJob.idFor(uri.toString())
        lifecycleScope.launch {
            val route = TranscriptionRoute.from(appContainer.settingsRepository.settings.first())
            val manager = appContainer.transcriptionManager
            manager.awaitHydrated()
            val existing = manager.job(id)
            if (existing != null && (!existing.isTerminal ||
                    existing.status == TranscriptStatus.COMPLETED && existing.text.isNotBlank())) {
                if (!existing.isTerminal) TranscriptionService.start(this@ShareReceiverActivity)
                TranscribeActivity.start(this@ShareReceiverActivity, id, uri)
                finish()
                return@launch
            }
            val copied = try {
                manager.copyInput(uri, id)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                Toast.makeText(this@ShareReceiverActivity, "無法讀取分享的檔案", Toast.LENGTH_SHORT).show()
                finish()
                return@launch
            }
            startTranscribe(id, Uri.fromFile(copied).toString(), isUrl = false, label = label,
                route = route, originalUri = uri.toString())
            finish()
        }
    }

    /** Enqueues a transcription job, starts the foreground service, and opens its result page. */
    private fun startTranscribe(
        id: String,
        sourceUri: String,
        isUrl: Boolean,
        label: String,
        route: TranscriptionRoute,
        originalUri: String = sourceUri,
    ) {
        appContainer.transcriptionManager.enqueue(
            id = id,
            sourceUri = sourceUri,
            isUrl = isUrl,
            label = label,
            originalUri = originalUri,
            confirmedRoute = route,
            now = System.currentTimeMillis(),
        )
        TranscriptionService.start(this)
        TranscribeActivity.start(this, id)
    }

    /** A shared local video/voice file, if this is a media ACTION_SEND intent. */
    private fun extractMediaStream(intent: Intent?): Uri? {
        intent ?: return null
        if (intent.action != Intent.ACTION_SEND) return null
        val type = intent.type ?: return null
        if (!type.startsWith("video/") && !type.startsWith("audio/")) return null
        return IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)
    }

    private fun extractUrl(intent: Intent?): String? {
        intent ?: return null
        val candidates = listOfNotNull(
            intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString(),
            intent.getCharSequenceExtra(Intent.EXTRA_PROCESS_TEXT)?.toString(),
            intent.dataString,
        )
        for (candidate in candidates) {
            UrlExtractor.firstUrl(candidate)?.let { return it }
        }
        return null
    }

    companion object {
        fun forLink(context: Context, url: String): Intent =
            Intent(context, ShareReceiverActivity::class.java).putExtra(Intent.EXTRA_TEXT, url)

        const val EXTRA_MANUAL_PICKER = "extra_manual_picker"
        const val EXTRA_TRANSCRIBE_ONLY = "extra_transcribe_only"
    }
}

/** Private entry for an explicit action on an existing task. */
class TaskTranscribeActivity : ShareReceiverActivity()
