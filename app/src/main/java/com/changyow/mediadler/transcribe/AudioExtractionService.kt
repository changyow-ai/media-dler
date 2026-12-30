package com.changyow.mediadler.transcribe

import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.widget.Toast
import androidx.core.app.ServiceCompat
import com.changyow.mediadler.TranscribeActivity
import com.changyow.mediadler.appContainer
import com.changyow.mediadler.core.model.DownloadStatus
import com.changyow.mediadler.core.model.DownloadTask
import com.changyow.mediadler.core.model.StorageMode
import com.changyow.mediadler.core.repo.DownloadOutput
import com.changyow.mediadler.download.Notifications
import com.changyow.mediadler.util.FileNames
import com.changyow.mediadler.util.MimeTypes
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/**
 * Foreground service that extracts the audio track of a shared video into a standalone `.m4a`
 * (lossless container remux via [AudioTrackRemuxer]) and saves it to the user's storage location —
 * the "取出聲音" share option. Independent of the download queue: it remuxes to a cache file, hands
 * that to the same [com.changyow.mediadler.data.storage.MediaStoreStorage]/SafStorage the downloader
 * uses, then notifies. Each share starts one extraction; the service stops when all finish.
 */
class AudioExtractionService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val active = AtomicInteger(0)
    private val notifyCounter = AtomicInteger(EXTRACT_SUMMARY_ID + 1)
    private var foregroundFailure: RuntimeException? = null

    override fun onCreate() {
        super.onCreate()
        try {
            ServiceCompat.startForeground(
                this,
                EXTRACT_SUMMARY_ID,
                Notifications.extractSummary(this),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
            )
        } catch (failure: RuntimeException) {
            foregroundFailure = failure
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val uri = intent?.data
        if (uri == null) {
            stopIfIdle()
            return START_NOT_STICKY
        }
        active.incrementAndGet()
        scope.launch {
            try {
                extract(uri)
            } finally {
                if (active.decrementAndGet() == 0) stopIfIdle()
            }
        }
        return START_NOT_STICKY
    }

    private suspend fun extract(uri: Uri) {
        val notifyId = notifyCounter.getAndIncrement()
        val source = TranscribeActivity.displayName(this, uri)
        val title = source.substringBeforeLast('.', source)
        val scratch = File(cacheDir, "extract")
        val temp = File(scratch, "$notifyId.m4a")
        val result: Result<DownloadOutput> = try {
            foregroundFailure?.let { throw it }
            Notifications.progress(this, notifyId, title, -1f)
            scratch.mkdirs()
            AudioTrackRemuxer.remuxToM4a(this, uri, temp)
            val displayName = "${FileNames.sanitize(title)}.m4a"
            val snapshot = appContainer.settingsRepository.settings.first()
            val saved = if (snapshot.storageMode == StorageMode.SAF) {
                appContainer.safStorage.save(temp, displayName, mime, snapshot.safTreeUri)
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                appContainer.mediaStoreStorage.save(temp, displayName, mime)
            } else error("Android 9 請到設定選擇儲存資料夾後重試")
            Result.success(DownloadOutput(saved.toString(), TranscribeActivity.displayName(this, saved), mime))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            Result.failure(failure)
        } finally {
            temp.delete()
        }
        val warning = recordExtraction(source, result) { appContainer.historyStore.add(it) }
        result.fold(
            onSuccess = { Notifications.extracted(this, notifyId, title, it.uri, it.mimeType) },
            onFailure = { Notifications.extractFailed(this, notifyId, title, it.message) },
        )
        if (warning != null) withContext(Dispatchers.Main) {
            Toast.makeText(this@AudioExtractionService, warning, Toast.LENGTH_LONG).show()
        }
    }

    private fun stopIfIdle() {
        if (active.get() == 0) {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private const val EXTRACT_SUMMARY_ID = 200_000
        private val mime = MimeTypes.fromExtension("m4a")

        internal suspend fun recordExtraction(
            source: String,
            result: Result<DownloadOutput>,
            add: suspend (DownloadTask) -> Unit,
        ): String? {
            val saved = result.getOrNull()
            val task = DownloadTask(
                id = UUID.randomUUID().toString(),
                title = saved?.displayName ?: source,
                originalTitle = source,
                sourceUrl = "",
                thumbnailUrl = null,
                formatLabel = "M4A",
                status = if (saved == null) DownloadStatus.FAILED else DownloadStatus.COMPLETED,
                progress = if (saved == null) 0f else 1f,
                outputUri = saved?.uri,
                mimeType = mime,
                errorMessage = result.exceptionOrNull()?.let { it.message?.takeIf(String::isNotBlank) ?: "無法讀取影片或儲存音檔" },
                createdAt = System.currentTimeMillis(),
            )
            return try {
                add(task)
                null
            } catch (_: IOException) {
                val outcome = if (saved == null) "取出聲音失敗：${task.errorMessage}" else "已儲存 ${task.title}"
                "$outcome（無法寫入下載紀錄）"
            }
        }

        suspend fun start(context: Context, uri: Uri): String {
            val intent = Intent(context, AudioExtractionService::class.java).apply {
                data = uri
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            return try {
                checkNotNull(context.startForegroundService(intent)) { "無法啟動取音服務" }
                "取音結果請到「下載」查看"
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: RuntimeException) {
                withContext(Dispatchers.IO) {
                    recordExtraction(TranscribeActivity.displayName(context, uri), Result.failure(failure)) {
                        context.appContainer.historyStore.add(it)
                    }
                } ?: "無法開始取音，請到「下載」查看原因"
            }
        }
    }
}
