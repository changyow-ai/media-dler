package com.changyow.mediadler.ui.transcribe

import android.content.Context
import android.net.Uri
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.changyow.mediadler.TranscribeActivity
import com.changyow.mediadler.appContainer
import com.changyow.mediadler.core.model.AppSettings
import com.changyow.mediadler.core.model.TranscribeEngine
import com.changyow.mediadler.core.model.VideoQuality
import com.changyow.mediadler.data.post.PostArchive
import com.changyow.mediadler.data.post.PostArchiveMediaDownloader
import com.changyow.mediadler.data.post.PostMedia
import com.changyow.mediadler.data.post.PostMediaKind
import com.changyow.mediadler.data.post.SocialPost
import com.changyow.mediadler.data.post.completedTranscript
import com.changyow.mediadler.data.post.videoFingerprint
import com.changyow.mediadler.transcribe.TranscriptJob
import com.changyow.mediadler.transcribe.TranscriptStatus
import com.changyow.mediadler.transcribe.TranscriptionRoute
import com.changyow.mediadler.transcribe.TranscriptionService
import java.io.File
import java.io.IOException
import java.nio.file.Files
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun PostVideoTranscriptButton(
    post: SocialPost,
    media: PostMedia,
    name: String,
    enabled: Boolean,
    archives: List<PostArchive>,
) {
    val context = LocalContext.current
    val fingerprint = remember(media.url) { videoFingerprint(media.url) }
    var resolved by remember(archives, media.url) { mutableStateOf<Pair<Uri, Uri?>?>(null) }
    LaunchedEffect(archives, media.url) {
        resolved = withContext(Dispatchers.IO) {
            archives.firstNotNullOfOrNull { archive ->
                archive.media.firstOrNull { it.isVideo && it.fingerprint == fingerprint }?.let { attachment ->
                    context.appContainer.postArchives.mediaFile(archive.id, attachment.relativePath)?.let { file ->
                        val published = context.appContainer.postArchivePublisher.publishedVideos(archive)
                        Uri.fromFile(file) to published[attachment.relativePath]
                    }
                }
            } ?: (Uri.parse(media.url) to null)
        }
    }
    val selected = resolved
    VideoTranscriptButton(
        uri = selected?.first ?: Uri.parse(media.url),
        label = listOfNotNull(post.author, name).joinToString(" · "),
        sourceUrl = post.sourceUrl,
        uniqueVideo = post.media.count { it.kind == PostMediaKind.VIDEO } == 1,
        fingerprint = fingerprint,
        publishedUri = selected?.second,
        remote = media.takeIf { selected?.first?.toString() == media.url },
        enabled = enabled && selected != null,
    )
}

@Composable
internal fun VideoTranscriptButton(
    uri: Uri,
    label: String,
    sourceUrl: String?,
    uniqueVideo: Boolean,
    fingerprint: String? = null,
    publishedUri: Uri? = null,
    remote: PostMedia? = null,
    enabled: Boolean = true,
) {
    val context = LocalContext.current
    val container = context.appContainer
    val manager = container.transcriptionManager
    val jobs by manager.jobs.collectAsStateWithLifecycle()
    val hydrated by manager.hydrated.collectAsStateWithLifecycle()
    val completed = remember(jobs) { jobs.filter { it.status == TranscriptStatus.COMPLETED } }
    var existing by remember(completed, uri, sourceUrl, uniqueVideo, fingerprint, publishedUri) {
        mutableStateOf<TranscriptJob?>(null)
    }
    var ready by remember(completed, uri, sourceUrl, uniqueVideo, fingerprint, publishedUri) {
        mutableStateOf(false)
    }
    LaunchedEffect(completed, uri, sourceUrl, uniqueVideo, fingerprint, publishedUri) {
        existing = withContext(Dispatchers.IO) {
            completed.completedTranscript(uri, sourceUrl, uniqueVideo, fingerprint, publishedUri)
        }
        ready = true
    }
    var show by remember(uri) { mutableStateOf(false) }
    TextButton(
        enabled = enabled && hydrated && ready,
        onClick = {
            val job = existing
            if (job == null) show = true
            else TranscribeActivity.start(context, job.id, uri.takeIf { remote == null }, openHighlights = true)
        },
    ) { Text("看重點") }
    if (show) ConfirmTranscription(label, remote != null, onDismiss = { show = false }) { selected ->
        val identity = if (remote == null) uri.toString() else "video:${requireNotNull(fingerprint)}"
        val id = if (remote == null) TranscriptJob.idFor(identity) else "tx-$fingerprint"
        if (existing == null && manager.job(id)?.isTerminal != false) {
            val input = if (remote == null) uri else context.cacheVideo(remote, id, selected.defaultVideoQuality)
            manager.enqueue(
                id, input.toString(), false, label, System.currentTimeMillis(),
                originalUri = identity,
                confirmedRoute = TranscriptionRoute.from(selected),
            )
            TranscriptionService.start(context)
        }
        TranscribeActivity.start(context, existing?.id ?: id, uri.takeIf { remote == null })
    }
}

@Composable
internal fun RetryTranscriptionButton(job: TranscriptJob) {
    val context = LocalContext.current
    val readable by produceState(job.isUrl, job.sourceUri) {
        if (!job.isUrl) value = withContext(Dispatchers.IO) {
            val uri = Uri.parse(job.sourceUri)
            try {
                context.contentResolver.openInputStream(uri)?.use { true } ?: false
            } catch (_: IOException) {
                false
            } catch (_: SecurityException) {
                false
            }
        }
    }
    if (!readable) return
    var show by remember { mutableStateOf(false) }
    TextButton(onClick = { show = true }) { Text("重試") }
    if (show) ConfirmTranscription(job.label, false, onDismiss = { show = false }) { settings ->
        context.appContainer.transcriptionManager.enqueue(
            job.id, job.sourceUri, job.isUrl, job.label, System.currentTimeMillis(),
            originalUri = job.mediaUri,
            confirmedRoute = TranscriptionRoute.from(settings),
        )
        TranscriptionService.start(context)
    }
}

@Composable
private fun ConfirmTranscription(
    label: String,
    cacheVideo: Boolean,
    onDismiss: () -> Unit,
    start: suspend (AppSettings) -> Unit,
) {
    val container = LocalContext.current.appContainer
    val settings by container.settingsRepository.settings.collectAsStateWithLifecycle(initialValue = null)
    val selected = settings ?: return
    val cloud = selected.transcribeEngine == TranscribeEngine.CLOUD
    val profile = selected.cloudProfile
    val scope = rememberCoroutineScope()
    var preparing by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (preparing) "正在讀取影片" else "取得逐字稿？") },
        text = {
            if (preparing) CircularProgressIndicator()
            else Text(buildString {
                error?.let { appendLine(it) }
                appendLine(label)
                if (cacheVideo) append("將暫存這部影片。")
                when {
                    !cloud -> append("使用手機上的 ${selected.transcribeModel.label} 轉錄。")
                    profile == null -> append("請先在 API 管理中設定雲端轉錄，或改用裝置端。")
                    else -> append("音訊會傳到 ${profile.name}，用 ${selected.transcriptionModel} 轉錄，可能產生費用。")
                }
            })
        },
        confirmButton = {
            if (!preparing && (!cloud || profile != null)) TextButton(onClick = {
                preparing = true
                scope.launch {
                    try {
                        start(selected)
                        onDismiss()
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        error = failure.message ?: "無法讀取影片"
                        preparing = false
                    }
                }
            }) { Text(if (error == null) "開始轉錄" else "重試") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}

private suspend fun Context.cacheVideo(media: PostMedia, id: String, quality: VideoQuality): Uri =
    withContext(Dispatchers.IO) {
        val directory = File(cacheDir, "transcribe/input").apply { mkdirs() }
        val input = File(directory, id)
        if (!input.isFile) {
            val stage = Files.createTempDirectory(directory.toPath(), "video-").toFile()
            try {
                PostArchiveMediaDownloader(appContainer.engine).save(media, stage, "video", quality)
                check(File(stage, "video.mp4").renameTo(input)) { "無法暫存影片" }
            } finally {
                stage.deleteRecursively()
            }
        }
        Uri.fromFile(input)
    }
