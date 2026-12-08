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
import com.changyow.mediadler.data.post.SocialPostPlatform
import kotlinx.coroutines.CancellationException

class PostBackupWorker(context: Context, parameters: WorkerParameters) : CoroutineWorker(context, parameters) {
    override suspend fun doWork(): Result {
        val url = inputData.getString(URL) ?: return Result.failure()
        val note = inputData.getString(NOTE)
        val platform = SocialPostPlatform.fromUrl(url) ?: return Result.failure()
        val container = applicationContext.appContainer
        val notificationId = id.hashCode()
        val archivesIntent = Intent(applicationContext, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            .putExtra(MainActivity.EXTRA_OPEN_POST_ARCHIVES, true)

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

            val archiveId = id.toString()
            if (container.postArchives.load(archiveId) == null) {
                setProgress(workDataOf(PLATFORM to platform.label))
                val post = container.postExtractors.getValue(platform).extract(url)
                container.postArchives.save(post, note, archiveId)
            }
            report(notificationId, "${platform.label} 貼文已備份", PostMarkdownActivity.intent(applicationContext, archiveId))
            return Result.success()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            val message = error.localizedMessage?.take(500) ?: "無法讀取或儲存貼文"
            report(notificationId, "${platform.label} 貼文備份失敗", archivesIntent, message)
            return Result.failure(workDataOf(URL to url, NOTE to note, FAILURE to message, PLATFORM to platform.label))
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
        const val NOTE_LIMIT = 500

        fun enqueue(context: Context, url: String, note: String?): Operation {
            requireNotNull(SocialPostPlatform.fromUrl(url)) { "不支援這個貼文連結" }
            val request = OneTimeWorkRequestBuilder<PostBackupWorker>()
                .setInputData(workDataOf(URL to url, NOTE to note?.trim()?.take(NOTE_LIMIT)))
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .addTag(TAG)
                .build()
            return WorkManager.getInstance(context).enqueueUniqueWork("$TAG:$url", ExistingWorkPolicy.KEEP, request)
        }
    }
}
