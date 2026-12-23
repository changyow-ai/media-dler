package com.changyow.mediadler.download

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.app.NotificationCompat
import androidx.core.content.getSystemService
import com.changyow.mediadler.R
import com.changyow.mediadler.MainActivity
import com.changyow.mediadler.core.model.DownloadStatus
import com.changyow.mediadler.core.model.DownloadPhase
import com.changyow.mediadler.core.model.DownloadTask
import com.changyow.mediadler.core.model.ItemInterruption

object Notifications {
    const val CHANNEL_PROGRESS = "downloads_progress"
    const val CHANNEL_STATUS = "downloads_status"
    const val CHANNEL_TX_PROGRESS = "transcribe_progress"
    const val CHANNEL_TX_STATUS = "transcribe_status"
    const val SUMMARY_ID = 1
    private const val PAUSED_ID = -10
    // Far above the download per-job counter (which starts at SUMMARY_ID+1 and climbs) so the two
    // services' notification IDs can never collide within a session.
    const val TX_SUMMARY_ID = 100_000

    fun createChannels(context: Context) {
        val manager = context.getSystemService<NotificationManager>() ?: return
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_PROGRESS, "下載進度", NotificationManager.IMPORTANCE_LOW),
        )
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_STATUS, "下載狀態", NotificationManager.IMPORTANCE_DEFAULT),
        )
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_TX_PROGRESS, "轉錄進度", NotificationManager.IMPORTANCE_LOW),
        )
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_TX_STATUS, "轉錄狀態", NotificationManager.IMPORTANCE_DEFAULT),
        )
    }

    fun txSummary(context: Context): Notification =
        NotificationCompat.Builder(context, CHANNEL_TX_PROGRESS)
            .setSmallIcon(R.drawable.ic_stat_download)
            .setContentTitle("media-dler")
            .setContentText("轉文字中…")
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()

    fun txProgress(context: Context, id: Int, title: String, progress: Float, open: PendingIntent?) {
        val builder = NotificationCompat.Builder(context, CHANNEL_TX_PROGRESS)
            .setSmallIcon(R.drawable.ic_stat_download)
            .setContentTitle(title)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
        if (progress in 0f..1f) {
            builder.setContentText("處理中… ${(progress * 100).toInt()}%")
            builder.setProgress(100, (progress * 100).toInt(), false)
        } else {
            builder.setContentText("處理中…")
            builder.setProgress(0, 0, true)
        }
        open?.let { builder.setContentIntent(it) }
        notify(context, id, builder.build())
    }

    fun txCompleted(context: Context, id: Int, title: String, open: PendingIntent?) {
        val builder = NotificationCompat.Builder(context, CHANNEL_TX_STATUS)
            .setSmallIcon(R.drawable.ic_stat_download)
            .setContentTitle(title)
            .setContentText("轉文字完成，點擊查看")
            .setAutoCancel(true)
        open?.let { builder.setContentIntent(it) }
        notify(context, id, builder.build())
    }

    fun txFailed(context: Context, id: Int, title: String, message: String?) {
        val builder = NotificationCompat.Builder(context, CHANNEL_TX_STATUS)
            .setSmallIcon(R.drawable.ic_stat_download)
            .setContentTitle(title)
            .setContentText("轉文字失敗：${message ?: "未知錯誤"}")
            .setStyle(NotificationCompat.BigTextStyle().bigText("轉文字失敗：${message ?: "未知錯誤"}"))
            .setAutoCancel(true)
        notify(context, id, builder.build())
    }

    /** Ongoing foreground notification for the audio-extraction service. */
    fun extractSummary(context: Context): Notification =
        NotificationCompat.Builder(context, CHANNEL_PROGRESS)
            .setSmallIcon(R.drawable.ic_stat_download)
            .setContentTitle("media-dler")
            .setContentText("取出聲音中…")
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()

    /** Terminal notification when an extracted audio file has been saved; tap to play. */
    fun extracted(context: Context, id: Int, title: String, uri: String, mime: String) {
        val builder = NotificationCompat.Builder(context, CHANNEL_STATUS)
            .setSmallIcon(R.drawable.ic_stat_download)
            .setContentTitle(title)
            .setContentText("聲音已儲存，點擊播放")
            .setAutoCancel(true)
        openIntent(context, uri, mime)?.let { builder.setContentIntent(it) }
        notify(context, id, builder.build())
    }

    fun extractFailed(context: Context, id: Int, title: String, message: String?) {
        val builder = NotificationCompat.Builder(context, CHANNEL_STATUS)
            .setSmallIcon(R.drawable.ic_stat_download)
            .setContentTitle(title)
            .setContentText("取出聲音失敗：${message ?: "未知錯誤"}")
            .setStyle(NotificationCompat.BigTextStyle().bigText("取出聲音失敗：${message ?: "未知錯誤"}"))
            .setAutoCancel(true)
        notify(context, id, builder.build())
    }

    fun summary(context: Context, active: Int): Notification =
        NotificationCompat.Builder(context, CHANNEL_PROGRESS)
            .setSmallIcon(R.drawable.ic_stat_download)
            .setContentTitle("media-dler")
            .setContentText(if (active > 0) "下載中（$active）" else "等待中")
            .setContentIntent(downloadsIntent(context))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()

    fun downloadProgress(context: Context, task: DownloadTask) {
        cancel(context, PAUSED_ID)
        val paused = task.status == DownloadStatus.PAUSED
        val known = task.status in setOf(DownloadStatus.DOWNLOADING, DownloadStatus.PAUSED) && task.progress in 0f..1f &&
            !(task.status == DownloadStatus.DOWNLOADING && task.progressPhase == DownloadPhase.AD_ANALYSIS)
        val text = downloadProgressText(task)
        val cancel = PendingIntent.getBroadcast(context, 0,
            Intent(context, DownloadActionReceiver::class.java).apply {
                action = DownloadActionReceiver.ACTION_CANCEL
                data = Uri.parse("media-dler://download/cancel/${task.id}")
                putExtra(DownloadActionReceiver.EXTRA_TASK, task.id)
            }, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        notify(context, SUMMARY_ID, NotificationCompat.Builder(context, CHANNEL_PROGRESS)
            .setSmallIcon(R.drawable.ic_stat_download)
            .setContentTitle(task.title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(downloadsIntent(context))
            .setProgress(if (known) 100 else 0, if (known) (task.progress * 100).toInt() else 0, !known && !paused)
            .setOngoing(!paused).setOnlyAlertOnce(true)
            .addAction(0, "取消", cancel).build())
    }

    fun downloadFailed(context: Context, id: Int, task: DownloadTask) {
        val text = "下載失敗：${task.errorMessage ?: "請重試"}"
        notify(context, id, NotificationCompat.Builder(context, CHANNEL_STATUS)
            .setSmallIcon(R.drawable.ic_stat_download).setContentTitle(task.title)
            .setContentText(text).setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(downloadsIntent(context)).setAutoCancel(true)
            .apply {
                if (!task.verificationRequired) addAction(0, "重試", downloadsIntent(context, task.id))
            }.build())
    }

    fun downloadPaused(context: Context, message: String) {
        notify(context, PAUSED_ID, NotificationCompat.Builder(context, CHANNEL_STATUS)
            .setSmallIcon(R.drawable.ic_stat_download).setContentTitle("下載排程已暫停")
            .setContentText(message).setStyle(NotificationCompat.BigTextStyle().bigText(message))
            .setContentIntent(downloadsIntent(context)).setAutoCancel(true).build())
    }

    private fun downloadsIntent(context: Context, retryId: String? = null): PendingIntent =
        PendingIntent.getActivity(context, 0, Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            data = Uri.parse("media-dler://downloads/${retryId ?: "home"}")
            retryId?.let { putExtra(MainActivity.EXTRA_RETRY_DOWNLOAD, it) }
        }, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

    fun progress(context: Context, id: Int, title: String, progress: Float) {
        val builder = NotificationCompat.Builder(context, CHANNEL_PROGRESS)
            .setSmallIcon(R.drawable.ic_stat_download)
            .setContentTitle(title)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
        if (progress in 0f..1f) {
            builder.setContentText("${(progress * 100).toInt()}%")
            builder.setProgress(100, (progress * 100).toInt(), false)
        } else {
            builder.setContentText("處理中…")
            builder.setProgress(0, 0, true)
        }
        notify(context, id, builder.build())
    }

    fun completed(context: Context, id: Int, title: String, uri: String, mime: String, openDownloads: Boolean = false) {
        val builder = NotificationCompat.Builder(context, CHANNEL_STATUS)
            .setSmallIcon(R.drawable.ic_stat_download)
            .setContentTitle(title)
            .setContentText("下載完成")
            .setAutoCancel(true)
        val intent = if (openDownloads) downloadsIntent(context) else openIntent(context, uri, mime)
        intent?.let { builder.setContentIntent(it) }
        notify(context, id, builder.build())
    }

    fun failed(context: Context, id: Int, title: String, message: String?) {
        val builder = NotificationCompat.Builder(context, CHANNEL_STATUS)
            .setSmallIcon(R.drawable.ic_stat_download)
            .setContentTitle(title)
            .setContentText("下載失敗：${message ?: "未知錯誤"}")
            .setStyle(NotificationCompat.BigTextStyle().bigText("下載失敗：${message ?: "未知錯誤"}"))
            .setAutoCancel(true)
        notify(context, id, builder.build())
    }

    fun cancel(context: Context, id: Int) {
        context.getSystemService<NotificationManager>()?.cancel(id)
    }

    private fun openIntent(context: Context, uri: String, mime: String): PendingIntent? = runCatching {
        val view = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(Uri.parse(uri), mime)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        PendingIntent.getActivity(
            context,
            uri.hashCode(),
            view,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
    }.getOrNull()

    private fun notify(context: Context, id: Int, notification: Notification) {
        // On API 33+ this silently no-ops if POST_NOTIFICATIONS is not granted.
        context.getSystemService<NotificationManager>()?.notify(id, notification)
    }
}

internal fun downloadProgressText(task: DownloadTask): String {
    if (task.cancelRequested) return "正在取消…"
    when (task.interruption) {
        ItemInterruption.MANUAL_PAUSE -> return "正在暫停…"
        ItemInterruption.PRIORITY_REQUEUE -> return "正在切換下載…"
        ItemInterruption.SKIP_AD_ANALYSIS -> return "正在略過廣告分析…"
        null -> Unit
    }
    val analyzingAds = task.status == DownloadStatus.DOWNLOADING && task.progressPhase == DownloadPhase.AD_ANALYSIS
    val phase = when (task.status) {
        DownloadStatus.QUEUED -> "排隊中"
        DownloadStatus.PAUSED -> "已暫停"
        DownloadStatus.EXTRACTING -> "解析影片中"
        DownloadStatus.PROCESSING -> "處理中"
        else -> if (analyzingAds) "廣告分析中" else "下載中"
    }
    val known = task.status in setOf(DownloadStatus.DOWNLOADING, DownloadStatus.PAUSED) &&
        task.progress in 0f..1f && !analyzingAds
    val label = if (known) "$phase ${(task.progress * 100).toInt()}%" else phase
    val detail = if (task.status == DownloadStatus.PAUSED) {
        task.progressDetail?.takeIf { "候選已處理 " in it }?.let { "暫停前進度：\n$it" }
    } else task.progressDetail
    return listOfNotNull(label, detail?.takeUnless { it == label }).joinToString("\n")
}
