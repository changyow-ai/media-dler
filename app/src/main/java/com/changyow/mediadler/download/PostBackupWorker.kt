package com.changyow.mediadler.download

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.util.LruCache
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.changyow.mediadler.MainActivity
import com.changyow.mediadler.PostMarkdownActivity
import com.changyow.mediadler.R
import com.changyow.mediadler.appContainer
import com.changyow.mediadler.core.model.VideoQuality
import com.changyow.mediadler.data.post.PostArchive
import com.changyow.mediadler.data.post.SocialPost
import com.changyow.mediadler.data.post.SocialPostPlatform
import java.util.UUID
import kotlin.time.Duration.Companion.minutes
import kotlin.time.TimeSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

class PostBackupWorker(context: Context, parameters: WorkerParameters) : CoroutineWorker(context, parameters) {
    class Request(
        val url: String,
        val note: String?,
        val selection: String?,
        val videoQuality: VideoQuality,
        val retryArchiveId: String? = null,
        val repair: Boolean = false,
    )

    override suspend fun doWork(): Result {
        val backup = inputData.backupRequest() ?: return Result.failure()
        if (backup.repair && backup.retryArchiveId == null) return Result.failure()
        val platform = SocialPostPlatform.fromUrl(backup.url) ?: return Result.failure()
        val container = applicationContext.appContainer
        val notificationId = id.hashCode()
        val archivesIntent = Intent(applicationContext, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            .putExtra(MainActivity.EXTRA_OPEN_POST_ARCHIVES, true)
        val jobId = id.toString()
        val archiveId = backup.retryArchiveId ?: jobId
        var publishing = false

        try {
            try {
                val title = if (backup.repair) "正在補齊 ${platform.label} 貼文缺件" else "正在備份 ${platform.label} 貼文"
                val progress = notification(Notifications.CHANNEL_PROGRESS, title, archivesIntent)
                    .setOngoing(true)
                    .setProgress(0, 0, true)
                    .build()
                setForeground(ForegroundInfo(notificationId, progress, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC))
            } catch (_: IllegalStateException) {
                // A scheduled job may run while Android disallows foreground-service starts.
            } catch (_: SecurityException) {
                // An ordinary worker can still complete inside its system-assigned window.
            }

            val existing = container.postArchives.load(archiveId)
            val archive = when {
                existing == null && backup.retryArchiveId != null -> return Result.success()
                existing == null -> {
                    setProgress(workDataOf(PLATFORM to platform.label))
                    val preview = previews.remove(id)?.takeIf { it.created.elapsedNow() < 1.minutes }
                    val post = preview?.post ?: container.postExtractors.getValue(platform).extract(backup.url)
                    container.postArchives.save(post, backup.note, archiveId, backup.videoQuality, selection = backup.selection)
                }
                backup.repair && existing.canRepair && existing.repairJobId != jobId -> {
                    setProgress(workDataOf(PLATFORM to platform.label, ARCHIVE_ID to archiveId, REPAIR to true))
                    val post = container.postExtractors.getValue(platform).extract(existing.sourceUrl)
                    container.postArchivePublisher.repair(archiveId, post, jobId)
                }
                else -> existing
            }
            publishing = true
            setProgress(workDataOf(PLATFORM to platform.label, ARCHIVE_ID to archiveId, PUBLISHING to true))
            if (backup.repair) {
                container.postArchivePublisher.publishRepair(archiveId)
            } else {
                val note = if (archive.repairJobId != null) archive.publicationNote else backup.note?.trim()?.ifEmpty { null }
                container.postArchivePublisher.publish(archive, note)
            }
            val title = if (backup.repair) "${platform.label} 貼文備份已更新" else "${platform.label} 貼文已備份"
            report(notificationId, title, PostMarkdownActivity.intent(applicationContext, archiveId), archive.mediaWarning)
            return Result.success()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            val retryId = if (publishing) archiveId else backup.retryArchiveId
            if (retryId != null && container.postArchives.load(retryId) == null) return Result.success()
            val message = error.localizedMessage?.take(400) ?: "無法讀取或儲存貼文"
            val title = when {
                publishing -> "貼文已存於 App，無法寫入備份資料夾"
                backup.repair -> "${platform.label} 貼文補件失敗"
                else -> "${platform.label} 貼文備份失敗"
            }
            report(notificationId, title, archivesIntent, message)
            val failure = Data.Builder().putAll(inputData)
                .putString(FAILURE, message)
                .putString(PLATFORM, platform.label)
                .putString(ARCHIVE_ID, retryId)
                .putBoolean(REPAIR, backup.repair && !publishing)
                .putString(VIDEO_QUALITY, backup.videoQuality.name)
                .build()
            return Result.failure(failure)
        }
    }

    private fun notification(channel: String, title: String, target: Intent) =
        NotificationCompat.Builder(applicationContext, channel)
            .setSmallIcon(R.drawable.ic_stat_download)
            .setContentTitle(title)
            .setContentIntent(PendingIntent.getActivity(applicationContext, id.hashCode(), target,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE))

    private fun report(id: Int, title: String, target: Intent, message: String? = null) {
        val status = notification(Notifications.CHANNEL_STATUS, title, target).setAutoCancel(true)
        message?.let { status.setContentText(it).setStyle(NotificationCompat.BigTextStyle().bigText(it)) }
        try {
            // A different ID keeps WorkManager from removing this when the progress notification ends.
            NotificationManagerCompat.from(applicationContext).notify(id xor Int.MIN_VALUE, status.build())
        } catch (_: SecurityException) {
            // The archive and worker result are still available in the app without notifications.
        }
    }

    private class Preview(val post: SocialPost) {
        val created = TimeSource.Monotonic.markNow()
    }

    companion object {
        private val previews = LruCache<UUID, Preview>(4)
        private val scheduling = Mutex()

        const val TAG = "social-post-backup"
        const val URL = "postUrl"
        const val NOTE = "postNote"
        const val FAILURE = "postFailure"
        const val PLATFORM = "postPlatform"
        const val SELECTION = "postMediaSelection"
        const val ARCHIVE_ID = "postArchiveId"
        const val REPAIR = "postRepair"
        const val PUBLISHING = "postPublishing"
        const val VIDEO_QUALITY = "postVideoQuality"
        const val NOTE_LIMIT = 500

        private fun Data.backupRequest(): Request? {
            val url = getString(URL) ?: return null
            return Request(
                url = url,
                note = getString(NOTE),
                selection = getString(SELECTION),
                videoQuality = getString(VIDEO_QUALITY)?.let(VideoQuality::valueOf) ?: VideoQuality.BEST,
                retryArchiveId = getString(ARCHIVE_ID),
                repair = getBoolean(REPAIR, false),
            )
        }

        suspend fun repair(context: Context, archive: PostArchive): Boolean {
            if (!archive.canRepair) return false
            return enqueue(context, Request(
                url = archive.sourceUrl,
                note = null,
                selection = null,
                videoQuality = archive.videoQuality,
                retryArchiveId = archive.id,
                repair = true,
            )) != null
        }

        suspend fun retry(context: Context, job: WorkInfo): Boolean {
            val backup = requireNotNull(job.outputData.backupRequest())
            return enqueue(
                context, backup,
                workName = job.tags.firstOrNull { it.startsWith("$TAG:") } ?: "$TAG:${backup.url}",
            ) != null
        }

        suspend fun enqueue(
            context: Context,
            backup: Request,
            preview: SocialPost? = null,
            workName: String = "$TAG:${preview?.sourceUrl ?: backup.url}",
        ): UUID? = withContext(Dispatchers.IO) {
            requireNotNull(SocialPostPlatform.fromUrl(backup.url)) { "不支援這個貼文連結" }
            require(backup.selection == null || backup.selection.length <= 1_024) { "貼文媒體項目過多" }
            val originalName = "$TAG:${backup.url}"
            val originalTag = "$TAG-original:${backup.url}"
            val request = OneTimeWorkRequestBuilder<PostBackupWorker>()
                .setInputData(workDataOf(
                    URL to backup.url,
                    NOTE to backup.note?.trim()?.take(NOTE_LIMIT),
                    SELECTION to backup.selection,
                    ARCHIVE_ID to backup.retryArchiveId,
                    REPAIR to backup.repair,
                    VIDEO_QUALITY to backup.videoQuality.name,
                ))
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .addTag(TAG)
                .addTag(workName)
                .apply {
                    if (workName != originalName) addTag(originalTag)
                    backup.retryArchiveId?.let { addTag("$ARCHIVE_ID:$it") }
                }
                .build()
            val manager = WorkManager.getInstance(context)
            scheduling.withLock {
                val alternate = if (workName == originalName) {
                    manager.getWorkInfosByTag(originalTag)
                } else {
                    manager.getWorkInfosForUniqueWork(originalName)
                }
                if (alternate.get().any { !it.state.isFinished }) return@withLock null
                if (preview != null) previews.put(request.id, Preview(preview))
                manager.enqueueUniqueWork(workName, ExistingWorkPolicy.KEEP, request).result.get()
                val accepted = manager.getWorkInfoById(request.id).get()
                if (accepted == null) previews.remove(request.id)
                accepted?.id
            }
        }
    }
}
