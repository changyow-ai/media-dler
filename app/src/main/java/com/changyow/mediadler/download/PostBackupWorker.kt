package com.changyow.mediadler.download

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.Operation
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.changyow.mediadler.MainActivity
import com.changyow.mediadler.PostMarkdownActivity
import com.changyow.mediadler.R
import com.changyow.mediadler.appContainer
import com.changyow.mediadler.core.model.VideoQuality
import com.changyow.mediadler.data.post.SocialPostPlatform
import com.changyow.mediadler.data.post.withMediaSelection
import kotlinx.coroutines.CancellationException

class PostBackupWorker(context: Context, parameters: WorkerParameters) : CoroutineWorker(context, parameters) {
    override suspend fun doWork(): Result {
        val url = inputData.getString(URL) ?: return Result.failure()
        val note = inputData.getString(NOTE)
        val selection = inputData.getString(SELECTION)
        val videoQuality = inputData.getString(VIDEO_QUALITY)?.let(VideoQuality::valueOf) ?: VideoQuality.BEST
        val platform = SocialPostPlatform.fromUrl(url) ?: return Result.failure()
        val container = applicationContext.appContainer
        val notificationId = id.hashCode()
        val archivesIntent = Intent(applicationContext, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            .putExtra(MainActivity.EXTRA_OPEN_POST_ARCHIVES, true)
        val retryArchiveId = inputData.getString(ARCHIVE_ID)
        val archiveId = retryArchiveId ?: id.toString()
        var saved = false

        try {
            try {
                val progress = notification(Notifications.CHANNEL_PROGRESS, "正在備份 ${platform.label} 貼文", archivesIntent)
                    .setOngoing(true)
                    .setProgress(0, 0, true)
                    .build()
                setForeground(ForegroundInfo(notificationId, progress, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC))
            } catch (_: IllegalStateException) {
                // A scheduled job may run while Android disallows foreground-service starts.
            } catch (_: SecurityException) {
                // An ordinary worker can still complete inside its system-assigned window.
            }

            val archive = container.postArchives.load(archiveId) ?: run {
                if (retryArchiveId != null) return Result.success()
                setProgress(workDataOf(PLATFORM to platform.label))
                val post = container.postExtractors.getValue(platform).extract(url).withMediaSelection(selection)
                container.postArchives.save(post, note, archiveId, videoQuality)
            }
            saved = true
            setProgress(workDataOf(PLATFORM to platform.label, PUBLISHING to true))
            container.postArchivePublisher.publish(archive)
            report(notificationId, "${platform.label} 貼文已備份", PostMarkdownActivity.intent(applicationContext, archiveId),
                archive.mediaWarning)
            return Result.success()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            if (saved && container.postArchives.load(archiveId) == null) return Result.success()
            val message = error.localizedMessage?.take(400) ?: "無法讀取或儲存貼文"
            val title = if (saved) "貼文已存於 App，無法寫入備份資料夾" else "${platform.label} 貼文備份失敗"
            report(notificationId, title, archivesIntent, message)
            return Result.failure(workDataOf(URL to url, NOTE to note, SELECTION to selection, FAILURE to message,
                PLATFORM to platform.label, ARCHIVE_ID to archiveId.takeIf { saved }, VIDEO_QUALITY to videoQuality.name))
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

    companion object {
        const val TAG = "social-post-backup"
        const val URL = "postUrl"
        const val NOTE = "postNote"
        const val FAILURE = "postFailure"
        const val PLATFORM = "postPlatform"
        const val SELECTION = "postMediaSelection"
        const val ARCHIVE_ID = "postArchiveId"
        const val PUBLISHING = "postPublishing"
        const val VIDEO_QUALITY = "postVideoQuality"
        const val NOTE_LIMIT = 500

        fun enqueue(
            context: Context,
            url: String,
            note: String?,
            selection: String? = null,
            retryArchiveId: String? = null,
            videoQuality: VideoQuality = VideoQuality.BEST,
        ): Operation {
            requireNotNull(SocialPostPlatform.fromUrl(url)) { "不支援這個貼文連結" }
            require(selection == null || selection.length <= 1_024) { "貼文媒體項目過多" }
            val request = OneTimeWorkRequestBuilder<PostBackupWorker>()
                .setInputData(workDataOf(URL to url, NOTE to note?.trim()?.take(NOTE_LIMIT), SELECTION to selection,
                    ARCHIVE_ID to retryArchiveId, VIDEO_QUALITY to videoQuality.name))
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .addTag(TAG)
                .build()
            return WorkManager.getInstance(context).enqueueUniqueWork("$TAG:$url", ExistingWorkPolicy.KEEP, request)
        }
    }
}
