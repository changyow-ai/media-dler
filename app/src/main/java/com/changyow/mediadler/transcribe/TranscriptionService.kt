package com.changyow.mediadler.transcribe

import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.IBinder
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.changyow.mediadler.MediaDlerApp
import com.changyow.mediadler.TranscribeActivity
import com.changyow.mediadler.core.model.AppSettings
import com.changyow.mediadler.core.model.TranscribeEngine
import com.changyow.mediadler.core.repo.SettingsRepository
import com.changyow.mediadler.download.Notifications
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.coroutineContext

/**
 * Foreground service that drains the [TranscriptionManager] queue sequentially. For each job it
 * resolves links (captions shortcut or audio download), runs the streaming whisper engine while
 * pushing live progress/text into the manager + a notification, and persists checkpoints so the job
 * survives the app being backgrounded or killed. Cancellation ("放棄") is observed mid-run.
 */
class TranscriptionService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val working = AtomicBoolean(false)

    // Guards the (set latestStartId + ensureWorker) of onStartCommand against the (check idle +
    // stopSelf) of stopIfIdle, so a job enqueued just as the worker drains the queue can't be
    // acked away and have its service torn down mid-run.
    private val lifecycleLock = Any()

    @Volatile
    private var latestStartId = 0

    // False if we never managed to promote to a foreground service (background-start restriction).
    private var foregrounded = false

    private val notifyIds = ConcurrentHashMap<String, Int>()
    private val notifyCounter = AtomicInteger(Notifications.TX_SUMMARY_ID + 1)

    private lateinit var container: com.changyow.mediadler.di.AppContainer
    private lateinit var manager: TranscriptionManager
    private lateinit var resolver: LinkAudioResolver
    private lateinit var settings: SettingsRepository

    override fun onCreate() {
        super.onCreate()
        container = (application as MediaDlerApp).container
        manager = container.transcriptionManager
        resolver = container.linkAudioResolver
        settings = container.settingsRepository
        // Promoting to foreground can be refused (background-start limits on Android 12+); catch it
        // and bail cleanly rather than letting the service crash. The launch-time resume path will
        // try again next time the app is in the foreground.
        foregrounded = runCatching {
            ServiceCompat.startForeground(
                this,
                Notifications.TX_SUMMARY_ID,
                Notifications.txSummary(this),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
            )
        }.isSuccess
        if (!foregrounded) stopSelf()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!foregrounded) {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        synchronized(lifecycleLock) {
            latestStartId = startId
            ensureWorker()
        }
        return START_NOT_STICKY
    }

    private fun ensureWorker() {
        if (!working.compareAndSet(false, true)) return
        scope.launch {
            try {
                drainQueue()
            } finally {
                stopIfIdle()
            }
        }
    }

    /** Processes jobs until the queue is empty; records each job's own failure and keeps draining. */
    private suspend fun drainQueue() {
        while (coroutineContext.isActive) {
            val job = manager.claimNext() ?: break
            try {
                process(job)
            } catch (c: CancellationException) {
                throw c // service teardown: stop draining, leave the job checkpointed for resume
            } catch (_: Throwable) {
                // process() already recorded the failure on the job; keep draining the queue.
            }
        }
    }

    /**
     * Releases the worker and stops the service only if nothing raced in. A job enqueued in the gap
     * is re-claimed; and the idle check + stopSelf run under [lifecycleLock] (paired with
     * onStartCommand) so a concurrent start either keeps the worker alive or is acked by a newer id.
     */
    private fun stopIfIdle() {
        working.set(false)
        if (manager.hasPending() && working.compareAndSet(false, true)) {
            scope.launch {
                try {
                    drainQueue()
                } finally {
                    stopIfIdle()
                }
            }
            return
        }
        synchronized(lifecycleLock) {
            if (!working.get() && !manager.hasPending()) {
                ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
                stopSelf(latestStartId)
            }
        }
    }

    private suspend fun process(job: TranscriptJob) {
        val id = job.id
        val notifyId = notifyIds.getOrPut(id) { notifyCounter.getAndIncrement() }
        val open = TranscribeActivity.contentIntent(this, id)
        Notifications.txProgress(this, notifyId, job.label, -1f, open)

        var audioToDelete: java.io.File? = null
        var inputCopy: java.io.File? = null
        // The private input copy is the only readable source once the share grant expires, so keep it
        // unless the job reached a non-resumable terminal state (completed, or user-cancelled). On a
        // plain failure or service teardown it is preserved so the job can resume next launch.
        var inputCopyDisposable = false
        try {
            // Resolve a link to captions (instant) or a downloaded audio file before transcribing.
            val audioUri: String = if (job.isUrl) {
                when (val r = resolver.resolve(job.sourceUri) { p -> manager.setProgress(id, p * 0.3f) }) {
                    is LinkAudioResolver.Resolved.Captions -> {
                        if (manager.isCancelRequested(id)) return finishCancelled(notifyId)
                        manager.setMethod(id, "內嵌字幕（未經辨識）")
                        val text = OpenCcConverter.normalize(r.text, r.language).trim()
                        manager.complete(id, text, r.language)
                        Notifications.txCompleted(this, notifyId, job.label, open)
                        return
                    }
                    is LinkAudioResolver.Resolved.Audio -> {
                        audioToDelete = r.file
                        Uri.fromFile(r.file).toString()
                    }
                }
            } else if (job.sourceUri.startsWith("content://")) {
                // Copy the shared file into private storage: the content-URI grant doesn't outlive
                // the share activity, and a private copy lets an interrupted job resume after death.
                val copy = ensurePrivateCopy(id, job.sourceUri)
                inputCopy = copy
                manager.updateSource(id, Uri.fromFile(copy).toString())
                Uri.fromFile(copy).toString()
            } else {
                inputCopy = runCatching { Uri.parse(job.sourceUri).path?.let { java.io.File(it) } }.getOrNull()
                job.sourceUri
            }

            if (manager.isCancelRequested(id)) {
                inputCopyDisposable = true
                return finishCancelled(notifyId)
            }

            // A forced language (settings) wins over auto-detect; else keep the resumed/detected one.
            val snapshot = settings.settings.first()
            val forced = snapshot.transcribeLanguage.code
            val engine = container.streamingEngine(snapshot)
            manager.setMethod(id, transcriptionMethod(snapshot))
            // Bind to the engine; a switch since the last run discards an incompatible checkpoint.
            val current = manager.beginRun(id, engine.id) ?: manager.job(id) ?: job
            val result = engine.transcribeStreaming(
                audioUri = audioUri,
                startWindow = current.completedWindows,
                priorText = current.text,
                knownLanguage = forced ?: current.language,
                isCancelled = { manager.isCancelRequested(id) },
                onProgress = { p ->
                    manager.setProgress(id, p)
                    Notifications.txProgress(this, notifyId, job.label, p, open)
                },
                onPartial = { text -> manager.setLiveText(id, text) },
                onCheckpoint = { done, total, text, lang -> manager.checkpoint(id, done, total, text, lang) },
            )

            when {
                result.cancelled || manager.isCancelRequested(id) -> {
                    finishCancelled(notifyId)
                    inputCopyDisposable = true
                }
                else -> {
                    manager.complete(id, result.transcript.text, result.transcript.detectedLanguage)
                    Notifications.txCompleted(this, notifyId, job.label, open)
                    inputCopyDisposable = true
                }
            }
        } catch (c: CancellationException) {
            // Service teardown (scope.cancel): leave the job RUNNING/checkpointed and keep its input
            // copy so it resumes next launch. Do NOT mark it FAILED or delete the copy.
            throw c
        } catch (t: Throwable) {
            if (manager.isCancelRequested(id)) {
                finishCancelled(notifyId)
                inputCopyDisposable = true
            } else {
                // FAILED resumes from its checkpoint, so the input copy must survive.
                manager.fail(id, t.message ?: "轉文字失敗")
                Notifications.txFailed(this, notifyId, job.label, t.message)
            }
        } finally {
            // The downloaded audio is always disposable (URL jobs re-download on resume); remove its
            // whole scratch dir. The private input copy is only dropped once the job no longer needs
            // it to resume — see inputCopyDisposable.
            (audioToDelete?.parentFile ?: audioToDelete)?.deleteRecursively()
            if (inputCopyDisposable) inputCopy?.delete()
        }
    }

    /** Human-readable "engine · model" actually used, shown on the result screen. */
    private fun transcriptionMethod(s: AppSettings): String = when (s.transcribeEngine) {
        TranscribeEngine.CLOUD -> {
            val fmt = if (s.cloud.compressAudio) "m4a" else "WAV"
            "${requireNotNull(s.cloudProfile).provider.label} · ${s.transcriptionModel}（$fmt）"
        }
        // Strip the parenthetical qualifier from the label (e.g. "SenseVoice（中文快又準）" → "SenseVoice").
        TranscribeEngine.ON_DEVICE -> "裝置端 · ${s.transcribeModel.label.substringBefore("（")}"
    }

    /** Copies a shared content:// file into private cache (idempotent), returning the local file. */
    private fun ensurePrivateCopy(id: String, contentUri: String): java.io.File {
        val dir = java.io.File(cacheDir, "transcribe/input").apply { mkdirs() }
        val dest = java.io.File(dir, id)
        if (dest.exists() && dest.length() > 0) return dest
        contentResolver.openInputStream(Uri.parse(contentUri)).use { input ->
            requireNotNull(input) { "無法讀取分享的檔案" }
            dest.outputStream().use { input.copyTo(it) }
        }
        return dest
    }

    private fun finishCancelled(notifyId: Int) {
        Notifications.cancel(this, notifyId)
    }

    override fun onDestroy() {
        scope.cancel()
        // Clear any in-flight per-job progress notifications (setOngoing) so a job interrupted by
        // teardown doesn't leave an undismissable notification behind.
        notifyIds.values.forEach { runCatching { Notifications.cancel(this, it) } }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        /**
         * Starts the service. [grantUri] (a shared content:// file) is forwarded with a read grant so
         * the service can copy it into private storage before the share's grant expires.
         */
        fun start(context: Context, grantUri: Uri? = null) {
            runCatching {
                val intent = Intent(context, TranscriptionService::class.java)
                if (grantUri != null) {
                    intent.data = grantUri
                    intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                ContextCompat.startForegroundService(context, intent)
            }
        }
    }
}
