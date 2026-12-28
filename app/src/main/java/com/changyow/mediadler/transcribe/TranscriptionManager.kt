package com.changyow.mediadler.transcribe

import android.content.Context
import android.net.Uri
import android.util.Log
import com.changyow.mediadler.core.transcribe.TranscriptSegment
import com.changyow.mediadler.data.transcribe.TranscriptStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Collections

/**
 * Single source of truth for transcription jobs. Holds the live in-memory state the UI observes,
 * persists checkpoints/terminal states via [TranscriptStore] (so jobs resume and survive process
 * death), runs the claim queue the foreground service drains, and owns the cancel + temp-cleanup
 * ("放棄") logic. High-frequency live updates (progress/partial text) stay in memory; only
 * checkpoints and terminal transitions are persisted.
 */
class TranscriptionManager(
    private val context: Context,
    private val store: TranscriptStore,
    // True when the app is in the foreground. A job that finishes while the user is still in the app
    // is marked seen on completion (they were watching it stream), so it won't auto-open on next
    // launch; one that finishes after they left stays unseen and surfaces next launch as a reminder.
    private val isAppForeground: () -> Boolean = { false },
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _jobs = MutableStateFlow<List<TranscriptJob>>(emptyList())
    val jobs: StateFlow<List<TranscriptJob>> = _jobs.asStateFlow()

    private val queue = ArrayDeque<String>()
    private val cancelRequested = Collections.synchronizedSet(HashSet<String>())

    // Serialises persistence so a late upsert can't interleave with a remove and resurrect a job.
    private val persistMutex = Mutex()

    // Flips true once persisted jobs are loaded; launch-time resume/auto-open must await this so they
    // don't read empty state before hydrate() (which reads DataStore off the main thread) has run.
    private val _hydrated = MutableStateFlow(false)
    val hydrated: StateFlow<Boolean> = _hydrated.asStateFlow()

    init {
        scope.launch { hydrate() }
    }

    /** Suspends until the persisted jobs/queue have been loaded. */
    suspend fun awaitHydrated() {
        hydrated.first { it }
    }

    /** Loads persisted jobs, requeuing any left RUNNING by a previous process (resume on launch). */
    private suspend fun hydrate() {
        val loaded = store.load().map {
            if (it.status == TranscriptStatus.RUNNING) it.copy(status = TranscriptStatus.QUEUED) else it
        }
        _jobs.update { current ->
            val ids = current.mapTo(HashSet()) { it.id }
            (current + loaded.filter { it.id !in ids }).sortedByDescending { it.createdAt }
        }
        synchronized(queue) {
            loaded.filter { it.status == TranscriptStatus.QUEUED && it.id !in queue }
                .forEach { queue.add(it.id) }
        }
        val keep = _jobs.value.filter { !it.isUrl && it.status != TranscriptStatus.CANCELLED }
            .mapTo(HashSet()) { it.id }
        pruneOrphanInputs(keep)
        _hydrated.value = true
    }

    fun job(id: String): TranscriptJob? = _jobs.value.firstOrNull { it.id == id }

    /**
     * Creates or resumes a job. [id] is stable across re-shares (derived from the original source);
     * [sourceUri] is what the engine reads (a private file copy for local shares). Returns the id.
     */
    fun enqueue(
        id: String,
        sourceUri: String,
        isUrl: Boolean,
        label: String,
        now: Long,
        originalUri: String = sourceUri,
        confirmedRoute: TranscriptionRoute = TranscriptionRoute.onDevice(),
    ): String {
        val existing = job(id)
        val job = when {
            existing == null || existing.status == TranscriptStatus.CANCELLED ||
                existing.status == TranscriptStatus.COMPLETED && existing.text.isBlank() -> TranscriptJob(
                id = id, sourceUri = sourceUri, isUrl = isUrl, label = label, originalUri = originalUri,
                status = TranscriptStatus.QUEUED, createdAt = now, confirmedRoute = confirmedRoute,
            )
            existing.status == TranscriptStatus.FAILED -> existing.copy(
                sourceUri = sourceUri, originalUri = originalUri, status = TranscriptStatus.QUEUED,
                error = null, seen = false, confirmedRoute = confirmedRoute,
            )
            else -> return id
        }
        cancelRequested.remove(id)
        put(job)
        persistUpsert(job)
        synchronized(queue) { if (id !in queue) queue.add(id) }
        return id
    }

    /** Claims the next pending job, marking it RUNNING. Returns null when the queue is empty. */
    fun claimNext(): TranscriptJob? {
        val id = synchronized(queue) { queue.removeFirstOrNull() } ?: return null
        val job = job(id) ?: return claimNext()
        if (job.isTerminal && job.status != TranscriptStatus.FAILED) return claimNext()
        val running = job.copy(status = TranscriptStatus.RUNNING, error = null)
        put(running)
        persistUpsert(running)
        return running
    }

    fun hasPending(): Boolean = synchronized(queue) { queue.isNotEmpty() }

    /**
     * Binds the job to the engine about to run it, returning the job to resume from. If the engine
     * differs from the one that wrote the checkpoint (different window scheme), the checkpoint is
     * discarded so the job re-transcribes cleanly instead of stitching incompatible windows.
     */
    fun beginRun(id: String, engineId: String, method: String): TranscriptJob? {
        val job = mutate(id) { it.forEngine(engineId, method) } ?: return null
        persistUpsert(job)
        return job
    }

    // --- live, in-memory only (high frequency) ---

    fun setProgress(id: String, progress: Float) =
        mutate(id) { it.copy(progress = progress.coerceIn(0f, 1f)) }

    fun setLiveText(id: String, text: String) = mutate(id) { it.copy(text = text) }

    suspend fun copyInput(uri: Uri, id: String): File = withContext(Dispatchers.IO) {
        val dir = File(context.cacheDir, "transcribe/input").apply { mkdirs() }
        val dest = File(dir, id)
        val pending = File.createTempFile("input-", ".part", dir)
        try {
            checkNotNull(context.contentResolver.openInputStream(uri)) { "無法讀取分享的檔案" }.use { input ->
                pending.outputStream().use { input.copyTo(it) }
            }
            check(pending.length() > 0 && pending.renameTo(dest)) { "無法暫存分享的檔案" }
        } finally {
            pending.delete()
        }
        dest
    }

    /** Repoints a job at a private-storage copy (so it survives the share grant / process death). */
    fun updateSource(id: String, sourceUri: String) {
        val job = mutate(id) { it.copy(sourceUri = sourceUri) } ?: return
        persistUpsert(job)
    }

    // --- persisted ---

    fun checkpoint(
        id: String,
        completedWindows: Int,
        totalWindows: Int,
        text: String,
        language: String?,
        segments: List<TranscriptSegment> = emptyList(),
    ) {
        val job = mutate(id) {
            it.copy(completedWindows = completedWindows, totalWindows = totalWindows,
                text = text, language = language, segments = segments)
        } ?: return
        persistUpsert(job)
    }

    fun complete(
        id: String,
        text: String,
        language: String?,
        segments: List<TranscriptSegment> = emptyList(),
    ) {
        // All paths, including embedded captions, must preserve the input on an empty result.
        check(text.isNotBlank()) { "未辨識到語音，已保留輸入檔案供重試。" }
        // Finished in the foreground ⇒ the user was watching it stream, so treat it as already seen
        // and don't auto-open it next launch. Finished in the background ⇒ leave it unseen so launch
        // surfaces it as a reminder.
        val seen = isAppForeground()
        val job = mutate(id) {
            it.copy(status = TranscriptStatus.COMPLETED, progress = 1f, text = text,
                language = language, segments = segments, seen = seen, error = null)
        } ?: return
        persistUpsert(job)
    }

    fun fail(id: String, message: String) {
        val job = mutate(id) { it.copy(status = TranscriptStatus.FAILED, error = message) } ?: return
        persistUpsert(job)
    }

    fun markSeen(id: String) {
        val job = job(id) ?: return
        if (job.seen) return
        val updated = mutate(id) { it.copy(seen = true) } ?: return
        persistUpsert(updated)
    }

    /** Requests cancellation ("放棄"): aborts the running window, drops the job, cleans its temp. */
    fun cancel(id: String) {
        cancelRequested.add(id)
        synchronized(queue) { queue.remove(id) }
        _jobs.update { list -> list.filterNot { it.id == id } }
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            persistMutex.withLock { store.remove(id) }
            // Only this job's scratch; a running job's downloaded audio is freed by the service.
            deleteInputCopy(id)
        }
    }

    fun isCancelRequested(id: String): Boolean = id in cancelRequested

    fun delete(id: String) {
        synchronized(queue) { queue.remove(id) }
        cancelRequested.remove(id)
        _jobs.update { list -> list.filterNot { it.id == id } }
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            persistMutex.withLock { store.remove(id) }
            deleteInputCopy(id)
        }
    }

    fun clearAll() {
        synchronized(queue) { queue.clear() }
        _jobs.value = emptyList()
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            persistMutex.withLock { store.clear() }
            clearTempFiles()
        }
    }

    fun firstUnseenCompleted(): TranscriptJob? =
        _jobs.value.firstOrNull { it.status == TranscriptStatus.COMPLETED && !it.seen }

    /** Deletes all transcription scratch files (downloaded audio, fetched subtitles, file copies). */
    fun clearTempFiles() {
        runCatching { File(context.cacheDir, "transcribe").deleteRecursively() }
    }

    /** Deletes one job's private input copy (no-op if it was never copied / already gone). */
    private fun deleteInputCopy(id: String) {
        runCatching { File(File(context.cacheDir, "transcribe/input"), id).delete() }
    }

    /** Drops input copies whose id isn't in [keep] (orphans left by a crash or older build). */
    private fun pruneOrphanInputs(keep: Set<String>) {
        runCatching {
            File(context.cacheDir, "transcribe/input").listFiles()?.forEach { file ->
                if (file.name !in keep) file.delete()
            }
        }
    }

    /**
     * Persists [job], serialised with removals. A job cancelled while this write was queued is not
     * re-created: the cancelled-id guard makes a late upsert a no-op regardless of which order it and
     * the cancel's removal reach the store.
     */
    private fun persistUpsert(job: TranscriptJob) {
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            persistMutex.withLock {
                if (job.id in cancelRequested) return@withLock
                store.upsert(job)
                if (job.isTerminal) {
                    Log.d("Transcription", "stage=store status=${job.status} windows=${job.completedWindows} chars=${job.text.length}")
                }
            }
        }
    }

    private fun put(job: TranscriptJob) {
        _jobs.update { list ->
            (listOf(job) + list.filterNot { it.id == job.id }).sortedByDescending { it.createdAt }
        }
    }

    /** Applies [transform] to the job and returns the new value (null if the job is gone). */
    private fun mutate(id: String, transform: (TranscriptJob) -> TranscriptJob): TranscriptJob? {
        var updated: TranscriptJob? = null
        _jobs.update { list ->
            list.map { if (it.id == id) transform(it).also { u -> updated = u } else it }
        }
        return updated
    }
}
