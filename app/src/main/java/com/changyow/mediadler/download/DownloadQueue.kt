package com.changyow.mediadler.download

import com.changyow.mediadler.core.download.DownloadFailurePolicy
import com.changyow.mediadler.core.extract.EpisodeTarget
import com.changyow.mediadler.core.extract.PlaybackPage
import com.changyow.mediadler.core.extract.SitePage
import com.changyow.mediadler.core.extract.SpecialSources
import com.changyow.mediadler.core.model.*
import com.changyow.mediadler.core.repo.DownloadQueueStore
import java.io.File
import java.util.UUID
import java.util.logging.Logger
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class DownloadNowResult { READY, PREEMPTING, AFTER_PROCESSING, REJECTED }

/** Durable FIFO. The database transaction is the authority; flows are its UI projection. */
class DownloadQueue(
    private val store: DownloadQueueStore,
    private val workRoot: File,
    private val beforeDelete: (String) -> Boolean = { true },
) {
    private val lock = Any()
    private val _tasks = MutableStateFlow<List<DownloadTask>>(emptyList())
    val tasks: StateFlow<List<DownloadTask>> = _tasks.asStateFlow()

    init {
        // Once per process/container, never on every service start.
        val deleted = mutableListOf<String>()
        val completed = mutableListOf<String>()
        mutate { records -> records.map { it.copy(task = it.task.copy(progressPhase = null)) }
            .map(::migrateAdPolicy).mapNotNull { record ->
            when {
                record.deleteRequested -> {
                    deleted += record.task.id
                    record.copy(task = record.task.copy(status = DownloadStatus.CANCELED, cancelRequested = false, interruption = null))
                }
                record.task.status == DownloadStatus.COMPLETED -> { completed += record.task.id; record }
                record.task.cancelRequested -> record.copy(task = record.task.copy(status = DownloadStatus.CANCELED, cancelRequested = false, interruption = null))
                record.task.interruption != null -> record.copy(
                    task = record.task.copy(
                        status = if (record.task.interruption == ItemInterruption.MANUAL_PAUSE)
                            DownloadStatus.PAUSED else DownloadStatus.QUEUED,
                        interruption = null,
                    ),
                    reuseResolvedRequest = true, attempt = record.attempt + 1,
                )
                record.task.status.isActive -> record.copy(task = record.task.copy(status = DownloadStatus.QUEUED, progress = -1f, progressDetail = "等待恢復下載"), attempt = record.attempt + 1, reuseResolvedRequest = true)
                else -> record
            }
        } }
        deleted.forEach(::finishDeletion)
        completed.forEach(::deleteScratch)
    }

    fun submit(request: DownloadRequest): String =
        submitBatch(listOf(specFor(request)), adRemovalPolicy = request.adRemovalPolicy).single()
    fun submitRequests(requests: List<DownloadRequest>, allowPageDuplicates: Boolean = false,
                       adRemovalPolicy: AdRemovalPolicy = AdRemovalPolicy.CONFIRMED_ONLY): List<String> =
        submitBatch(requests.map(::specFor), allowPageDuplicates, adRemovalPolicy)

    fun submitPages(pages: List<EpisodePage>, selection: FormatSelection,
                    adRemovalPolicy: AdRemovalPolicy = AdRemovalPolicy.CONFIRMED_ONLY, splitVideo: Boolean = false): List<String> =
        submitBatch(pages.map { QueuedSpec.Page(it, selection, splitVideo) }, adRemovalPolicy = adRemovalPolicy)

    /** All pages land in one transaction before any extraction or service wake-up. */
    fun submitBatch(specs: List<QueuedSpec>, allowPageDuplicates: Boolean = false,
                    adRemovalPolicy: AdRemovalPolicy = AdRemovalPolicy.CONFIRMED_ONLY): List<String> {
        val ids = mutableListOf<String>()
        mutate { before ->
            val records = before.toMutableList()
            var position = (records.maxOfOrNull { it.task.queuePosition } ?: 0L) + 1
            val active = mutableMapOf<EpisodeTarget.Key, String>()
            if (!allowPageDuplicates && specs.any { it is QueuedSpec.Page }) {
                for (record in before) {
                    val page = (record.spec as? QueuedSpec.Page)?.page ?: continue
                    if (record.deleteRequested || record.adRemovalPolicy == null || record.task.status.isTerminal) continue
                    val target = SpecialSources.episodeTarget(page) ?: continue
                    active.putIfAbsent(target.key, record.task.id)
                }
            }
            for (spec in specs) {
                val page = (spec as? QueuedSpec.Page)?.page
                val target = page?.let {
                    requireNotNull(SpecialSources.episodeTarget(it)) { "這個網址不是支援的單集播放頁，請重新選擇單集" }
                }
                val key = if (allowPageDuplicates) null else target?.key
                val duplicate = key?.let(active::get)
                if (duplicate != null) { ids += duplicate; continue }
                val id = UUID.randomUUID().toString()
                if (key != null) active[key] = id
                val task = taskFor(id, position++, spec, target?.page)
                val preview = (spec as? QueuedSpec.Resolved)?.request?.takeIf {
                    it.item.downloadTarget == DownloadTarget.DIRECT && PlaybackPage.from(task.sourceUrl)?.matches(task.pageUrl) == true
                }
                records += if (preview != null) {
                    QueuedDownload(task, QueuedSpec.Playback(task.sourceUrl, preview.selection, preview.splitVideo),
                        resolvedRequest = preview, reuseResolvedRequest = true, adRemovalPolicy = adRemovalPolicy)
                } else QueuedDownload(task, spec, adRemovalPolicy = adRemovalPolicy)
                ids += id
            }
            records
        }
        return ids
    }

    /** Automatic continuation and explicit item resume preserve HLS checkpoint identity. */
    fun claimNext(preferResolved: Boolean = false): DownloadClaim? {
        var claim: DownloadClaim? = null
        mutate { records ->
            if (records.any { it.task.status.isActive || it.task.queuePause != null }) return@mutate records
            val next = records.filter { it.task.status == DownloadStatus.QUEUED }.minByOrNull { it.task.queuePosition }
                ?: return@mutate records
            val attempt = next.attempt + 1
            claim = DownloadClaim(next.task.id, attempt, next.spec,
                resolvedRequest = next.resolvedRequest.takeIf { preferResolved || next.reuseResolvedRequest },
                adRemovalPolicy = requireNotNull(next.adRemovalPolicy), skipAdAnalysis = next.task.skipAdAnalysis)
            records.map { if (it.task.id != next.task.id) it else it.copy(attempt = attempt, reuseResolvedRequest = false,
                task = it.task.copy(status = if (it.spec is QueuedSpec.Resolved) DownloadStatus.DOWNLOADING else DownloadStatus.EXTRACTING,
                    progress = if (next.reuseResolvedRequest) it.task.progress else -1f,
                    progressDetail = null, progressPhase = null, errorMessage = null)) }
        }
        return claim
    }

    fun hasQueued(): Boolean = _tasks.value.any { it.status == DownloadStatus.QUEUED }
    fun pauseReason(): QueuePause? = _tasks.value.firstNotNullOfOrNull { it.queuePause }
    fun activeCount(): Int = _tasks.value.count { it.status.isActive }
    fun get(id: String): DownloadTask? = _tasks.value.firstOrNull { it.id == id }

    /** Persist one task's full-content intent before its current native attempt is canceled. */
    fun skipAdAnalysis(id: String): Boolean {
        var accepted = false
        mutate { records -> records.map { record ->
            val task = record.task
            if (task.id != id || record.deleteRequested || task.cancelRequested ||
                task.status != DownloadStatus.DOWNLOADING || task.progressPhase != DownloadPhase.AD_ANALYSIS ||
                task.interruption !in setOf(null, ItemInterruption.SKIP_AD_ANALYSIS)) record
            else if (task.interruption == ItemInterruption.SKIP_AD_ANALYSIS) {
                accepted = true
                record
            } else if (task.skipAdAnalysis) record else {
                accepted = true
                record.copy(task = task.copy(skipAdAnalysis = true, interruption = ItemInterruption.SKIP_AD_ANALYSIS))
            }
        } }
        return accepted
    }

    /** Active work changes state only after its native process acknowledges the stop. */
    fun pauseTask(id: String): Boolean {
        var accepted = false
        mutate { records -> records.map { record ->
            if (record.task.id != id || record.deleteRequested || record.task.cancelRequested ||
                record.task.status !in setOf(DownloadStatus.QUEUED, DownloadStatus.PAUSED,
                    DownloadStatus.EXTRACTING, DownloadStatus.DOWNLOADING)) record else {
                accepted = true
                record.copy(reuseResolvedRequest = true, task = record.task.copy(
                    status = if (record.task.status.isActive) record.task.status else DownloadStatus.PAUSED,
                    interruption = ItemInterruption.MANUAL_PAUSE.takeIf { record.task.status.isActive },
                ))
            }
        } }
        return accepted
    }

    fun resumeTask(id: String): Boolean {
        var resumed = false
        mutate { records -> records.map { record ->
            if (record.task.id != id || record.deleteRequested || record.task.cancelRequested ||
                record.task.status != DownloadStatus.PAUSED || record.adRemovalPolicy == null) record else {
                resumed = true
                record.copy(reuseResolvedRequest = true, task = record.task.copy(
                    status = DownloadStatus.QUEUED, interruption = null,
                ))
            }
        } }
        return resumed
    }

    /** Prioritize one item atomically; the running item retains its claim until native exit. */
    fun downloadNow(id: String): DownloadNowResult {
        var result = DownloadNowResult.REJECTED
        mutate { records ->
            val target = records.firstOrNull { it.task.id == id && !it.deleteRequested && !it.task.cancelRequested &&
                it.adRemovalPolicy != null }
                ?: return@mutate records
            if (target.task.status.isActive) {
                result = DownloadNowResult.READY
                return@mutate records
            }
            if (target.task.status !in setOf(DownloadStatus.QUEUED, DownloadStatus.PAUSED)) return@mutate records
            val active = records.firstOrNull { it.task.status.isActive }
            result = when (active?.task?.status) {
                null -> DownloadNowResult.READY
                DownloadStatus.PROCESSING -> DownloadNowResult.AFTER_PROCESSING
                else -> DownloadNowResult.PREEMPTING
            }
            val pending = records.filter { !it.task.status.isTerminal && !it.deleteRequested }
                .sortedBy { it.task.queuePosition }
            val order = listOfNotNull(target, active?.takeIf { !it.deleteRequested }) +
                pending.filter { it.task.id != id && it.task.id != active?.task?.id }
            // Fresh ordinals avoid collisions with SQLite's immediate UNIQUE constraint.
            val start = (records.maxOfOrNull { it.task.queuePosition } ?: 0L) + 1
            val positions = order.mapIndexed { index, record -> record.task.id to start + index }.toMap()
            records.map { record ->
                val position = positions[record.task.id] ?: return@map record
                when (record.task.id) {
                    id -> record.copy(reuseResolvedRequest = true, task = record.task.copy(
                        queuePosition = position, status = DownloadStatus.QUEUED, interruption = null))
                    active?.task?.id -> record.copy(
                        reuseResolvedRequest = true,
                        task = record.task.copy(queuePosition = position,
                            interruption = if (record.task.status == DownloadStatus.PROCESSING || record.task.cancelRequested)
                                record.task.interruption else record.task.interruption ?: ItemInterruption.PRIORITY_REQUEUE),
                    )
                    else -> record.copy(task = record.task.copy(queuePosition = position))
                }
            }.sortedBy { it.task.queuePosition }
        }
        return result
    }

    /** Record metadata never changes an already selected output destination or existing public file. */
    fun editMetadata(id: String, metadata: EpisodeMetadata): Boolean {
        var edited = false
        mutate { records -> records.map { record ->
            if (record.task.id != id || record.task.sourceKind == SourceKind.GENERAL ||
                record.task.status.isActive || record.deleteRequested) record else {
                edited = true
                record.copy(
                    task = metadata.applyTo(record.task),
                    spec = when (val spec = record.spec) {
                        is QueuedSpec.Page -> spec.copy(page = spec.page.copy(
                            title = metadata.title, seriesTitle = metadata.seriesTitle,
                            seasonNumber = metadata.seasonNumber, episodeNumber = metadata.episodeNumber,
                            metadataOverride = metadata,
                        ))
                        is QueuedSpec.Resolved -> spec.copy(request = spec.request.copy(item = metadata.applyTo(spec.request.item)))
                        is QueuedSpec.Playback -> error("一般影片不支援編輯劇集資料")
                    },
                    resolvedRequest = record.resolvedRequest?.let { it.copy(item = metadata.applyTo(it.item)) },
                )
            }
        } }
        return edited
    }

    fun resolved(claim: DownloadClaim, request: DownloadRequest) = update(claim) { record ->
        val item = request.item
        val checkpoint = request.takeUnless { (record.spec as? QueuedSpec.Page)?.page?.embedded != null }
        record.copy(resolvedRequest = checkpoint, task = record.task.copy(
            title = item.title, thumbnailUrl = item.thumbnailUrl ?: record.task.thumbnailUrl,
            pageUrl = item.source.pageUrl, sourceKind = item.source.kind, originalTitle = item.originalTitle,
            seriesTitle = item.seriesTitle ?: record.task.seriesTitle,
            seasonNumber = item.seasonNumber ?: record.task.seasonNumber,
            episodeNumber = item.episodeNumber ?: record.task.episodeNumber,
            status = DownloadStatus.DOWNLOADING, progress = -1f, progressPhase = null))
    }
    fun extracting(claim: DownloadClaim, detail: String? = null) = update(claim) {
        it.copy(task = it.task.copy(status = DownloadStatus.EXTRACTING, progress = -1f, progressDetail = detail, progressPhase = null))
    }

    fun setProgress(claim: DownloadClaim, progress: Float, detail: String? = null) = update(claim) {
        it.copy(task = it.task.copy(status = DownloadStatus.DOWNLOADING, progress = progress, progressDetail = detail,
            progressPhase = DownloadPhase.DOWNLOADING))
    }
    fun setProgress(claim: DownloadClaim, progress: DownloadProgress) = update(claim) {
        it.copy(task = it.task.copy(
            status = if (progress.phase in setOf(DownloadPhase.AD_ANALYSIS, DownloadPhase.DOWNLOADING))
                DownloadStatus.DOWNLOADING else DownloadStatus.PROCESSING,
            progress = progress.fraction, progressDetail = progress.detail,
            progressPhase = progress.phase,
            canResume = progress.canResume ?: it.task.canResume,
        ))
    }

    /** A global condition is anchored in a durable task until the user can resume the queue. */
    fun pause(reason: QueuePause, taskId: String? = null): QueuePause? {
        var applied: QueuePause? = null
        mutate { records ->
            val existing = records.filter { it.task.queuePause != null }.maxByOrNull { pausePriority(it.task.queuePause!!) }
            val retained = existing?.takeIf { pausePriority(it.task.queuePause!!) >= pausePriority(reason) }
            val effective = retained?.task?.queuePause ?: reason
            val target = retained
                ?: records.firstOrNull { it.task.id == taskId && it.task.status != DownloadStatus.COMPLETED }
                ?: records.firstOrNull { !it.task.status.isTerminal }
                ?: return@mutate records
            applied = effective
            records.map { record -> record.copy(task = record.task.copy(
                queuePause = effective.takeIf { record.task.id == target.task.id })) }
        }
        return applied
    }

    /** Atomically retain the claim/checkpoint as queued and close the whole FIFO's claim gate. */
    fun parkNetwork(claim: DownloadClaim): Boolean {
        var parked = false
        mutate { records ->
            val stronger = records.any { it.task.queuePause?.kind in setOf(QueuePauseKind.SYSTEM, QueuePauseKind.STORAGE) }
            records.map {
                if (it.task.id != claim.id || it.attempt != claim.attempt || !it.task.status.isActive || it.task.cancelRequested ||
                    it.task.interruption != null || it.deleteRequested) it
                else {
                    parked = true
                    it.copy(task = it.task.copy(status = DownloadStatus.QUEUED, progressPhase = null,
                        progressDetail = DownloadFailurePolicy.networkPause.message, errorMessage = null,
                        queuePause = if (stronger) it.task.queuePause else DownloadFailurePolicy.networkPause))
                }
            }
        }
        return parked
    }

    fun resumeNetwork() = clearPauses { it.kind == QueuePauseKind.NETWORK }

    fun resume(systemOnly: Boolean = false) = clearPauses { !systemOnly || it.kind != QueuePauseKind.STORAGE }

    private fun clearPauses(matches: (QueuePause) -> Boolean) = mutate { records -> records.map {
        val pause = it.task.queuePause
        if (pause == null || !matches(pause)) it else it.copy(task = it.task.copy(
            queuePause = null, errorMessage = null,
            progressDetail = if (pause.kind == QueuePauseKind.NETWORK) null else it.task.progressDetail,
            status = if (pause.kind != QueuePauseKind.NETWORK && it.task.status == DownloadStatus.FAILED)
                DownloadStatus.QUEUED else it.task.status,
        ))
    } }
    fun processing(claim: DownloadClaim, detail: String = "正在封裝與儲存") = update(claim) {
        it.copy(task = it.task.copy(status = DownloadStatus.PROCESSING, progress = -1f, progressDetail = detail,
            progressPhase = DownloadPhase.PROCESSING))
    }
    fun complete(claim: DownloadClaim, outputUri: String, mimeType: String, videoParts: List<VideoPart> = emptyList()): Boolean {
        var committed = false
        update(claim) {
            committed = true
            it.copy(task = it.task.copy(status = DownloadStatus.COMPLETED, progress = 1f,
                outputUri = outputUri, mimeType = mimeType, videoParts = videoParts,
                errorMessage = null, progressDetail = null, progressPhase = null))
        }
        if (committed) deleteScratch(claim.id)
        return committed
    }
    fun setPreview(id: String, path: String) = mutate { records -> records.map {
        if (it.task.id == id) it.copy(task = it.task.copy(previewPath = path)) else it
    } }
    fun fail(claim: DownloadClaim, message: String, verificationRequired: Boolean = false) = update(claim) {
        it.copy(task = it.task.copy(status = DownloadStatus.FAILED, errorMessage = message,
            verificationRequired = verificationRequired, progressDetail = null, progressPhase = null))
    }

    /** Cancellation retains resumable bytes; explicit deletion removes them after native exit. */
    fun cancel(id: String) = mutate { records -> records.map { record ->
        if (record.task.id != id || record.task.status.isTerminal) record else record.copy(task = record.task.copy(
            cancelRequested = record.task.status.isActive,
            status = if (record.task.status.isActive) record.task.status else DownloadStatus.CANCELED))
    } }
    fun acknowledgeStop(claim: DownloadClaim, interrupted: Boolean = false) {
        var delete = false
        mutate { records -> records.mapNotNull { record ->
            if (record.task.id != claim.id || record.attempt != claim.attempt || !record.task.status.isActive) record
            else if (record.deleteRequested) {
                delete = true
                record.copy(task = record.task.copy(status = DownloadStatus.CANCELED, cancelRequested = false, interruption = null))
            }
            else {
                val intent = record.task.interruption
                record.copy(
                    reuseResolvedRequest = record.reuseResolvedRequest || intent != null,
                    task = record.task.copy(
                        status = when {
                            record.task.cancelRequested -> DownloadStatus.CANCELED
                            intent == ItemInterruption.MANUAL_PAUSE -> DownloadStatus.PAUSED
                            intent in setOf(ItemInterruption.PRIORITY_REQUEUE, ItemInterruption.SKIP_AD_ANALYSIS) -> DownloadStatus.QUEUED
                            interrupted -> DownloadStatus.QUEUED
                            else -> DownloadStatus.FAILED
                        },
                        cancelRequested = false, interruption = null, progressPhase = null,
                        progressDetail = if (intent == ItemInterruption.SKIP_AD_ANALYSIS)
                            "略過廣告分析，準備下載完整內容（含廣告）"
                            else if (intent != null) record.task.progressDetail
                            else if (interrupted) record.task.queuePause?.message ?: "等待恢復下載" else null,
                    ),
                )
            }
        } }
        if (delete) finishDeletion(claim.id)
    }
    fun retry(id: String, verified: MediaItem? = null): Boolean = retryMatching(verified) {
        it.id == id && it.status in setOf(DownloadStatus.FAILED, DownloadStatus.CANCELED)
    } > 0

    /** Reset the current failed set atomically; repeated taps cannot enqueue duplicates. */
    fun retryAllFailed(): Int = retryMatching(matches = DownloadTask::retryableFailure)

    private fun retryMatching(verified: MediaItem? = null, matches: (DownloadTask) -> Boolean): Int {
        var retried = 0
        mutate { records -> records.map {
            if (it.deleteRequested || it.adRemovalPolicy == null || !matches(it.task)) it else {
                val replacement = verified?.let { item ->
                    val spec = it.spec as? QueuedSpec.Playback ?: return@map it
                    if (!it.task.verificationRequired || PlaybackPage.from(spec.url)?.matches(item.source.pageUrl) != true) return@map it
                    DownloadRequest(item.copy(source = item.source.copy(originalUrl = spec.url)), spec.selection, splitVideo = spec.splitVideo)
                }
                retried++
                // Invalidate before any worker can claim the manual retry with preferResolved.
                it.copy(resolvedRequest = if (it.spec is QueuedSpec.Resolved) it.resolvedRequest else replacement,
                    reuseResolvedRequest = replacement != null,
                    task = it.task.copy(status = DownloadStatus.QUEUED, progress = -1f, errorMessage = null, verificationRequired = false,
                    progressDetail = null, progressPhase = null, cancelRequested = false, queuePause = null, interruption = null))
            }
        } }
        return retried
    }
    fun remove(id: String) {
        var deleted = false
        mutate { records -> records.mapNotNull {
            when {
                it.task.id != id -> it
                it.task.status.isActive -> it.copy(deleteRequested = true, task = it.task.copy(cancelRequested = true))
                else -> { deleted = true; it.copy(deleteRequested = true) }
            }
        } }
        if (deleted) finishDeletion(id)
    }
    fun clearFinished() { _tasks.value.filter { it.status.isTerminal }.forEach { remove(it.id) } }
    fun workDirectory(id: String): File {
        require(id.matches(Regex("[A-Za-z0-9_-]+")))
        return File(workRoot, id)
    }
    private fun deleteScratch(id: String): Boolean = runCatching {
        val directory = workDirectory(id)
        beforeDelete(id) && (!directory.exists() || directory.deleteRecursively())
    }.getOrDefault(false)

    /** Keep the deletion intent durable until native exit and successful private-file cleanup. */
    private fun finishDeletion(id: String) = synchronized(lock) {
        val record = store.read().firstOrNull { it.task.id == id } ?: return@synchronized
        if (!record.deleteRequested || record.task.status.isActive || !deleteScratch(id)) return@synchronized
        mutate { records -> records.filterNot { it.task.id == id && it.deleteRequested && !it.task.status.isActive } }
    }
    private fun update(claim: DownloadClaim, change: (QueuedDownload) -> QueuedDownload) = mutate { records -> records.map {
        if (it.task.id == claim.id && it.attempt == claim.attempt && it.task.status.isActive && !it.task.cancelRequested &&
            it.task.interruption == null && !it.deleteRequested) change(it) else it
    } }
    private fun mutate(change: (List<QueuedDownload>) -> List<QueuedDownload>) = synchronized(lock) {
        var resumed = emptyList<Pair<QueuedDownload, QueuedDownload>>()
        _tasks.value = store.transact { before ->
            val after = transferDeletedPause(change(before))
            resumed = before.filter { it.task.status == DownloadStatus.PAUSED }.mapNotNull { old ->
                after.firstOrNull { it.task.id == old.task.id && it.task.status == DownloadStatus.QUEUED }
                    ?.let { old to it }
            }
            after
        }
            .filterNot { it.deleteRequested && !it.task.status.isActive }.map { it.task }
        // Sparse command diagnostics: no media URLs, titles or routine progress payloads.
        // Log only after a committed transition; diagnostics must never change queue outcomes.
        if (resumed.isNotEmpty()) {
            try {
                val caller = Throwable().stackTrace.drop(1).take(8).joinToString(" <- ") {
                    "${it.className}.${it.methodName}:${it.lineNumber}"
                }
                resumed.forEach { (old, next) ->
                    Logger.getLogger("DownloadQueue").info("PAUSED->QUEUED id=${old.task.id} " +
                        "attempt=${old.attempt}->${next.attempt} position=${old.task.queuePosition}->${next.task.queuePosition} " +
                        "queue=${System.identityHashCode(this)} time=${System.currentTimeMillis()} nano=${System.nanoTime()} caller=$caller")
                }
            } catch (_: Exception) { /* A committed user action does not depend on diagnostic output. */ }
        }
    }

    /** Deletion tombstones and canceled network waits cannot be the only owner of a global pause. */
    private fun transferDeletedPause(records: List<QueuedDownload>): List<QueuedDownload> {
        fun hidden(record: QueuedDownload) = record.deleteRequested && !record.task.status.isActive
        fun relinquish(record: QueuedDownload) = hidden(record) ||
            record.task.status.isTerminal && record.task.queuePause?.kind == QueuePauseKind.NETWORK
        val removed = records.filter(::relinquish).mapNotNull { it.task.queuePause }
        if (removed.isEmpty()) return records
        val visible = records.filterNot(::relinquish)
        val target = visible.firstOrNull { it.task.queuePause != null }
            ?: visible.firstOrNull { !it.task.status.isTerminal }
        val reason = (removed + visible.mapNotNull { it.task.queuePause }).maxByOrNull(::pausePriority)!!
        return records.map { record -> when {
            relinquish(record) -> record.copy(task = record.task.copy(queuePause = null))
            record.task.id == target?.task?.id -> record.copy(task = record.task.copy(queuePause = reason))
            else -> record
        } }
    }

    private fun pausePriority(reason: QueuePause): Int = when (reason.kind) {
        QueuePauseKind.NETWORK -> 0
        QueuePauseKind.SYSTEM -> 1
        QueuePauseKind.STORAGE -> 2
    }

    private fun specFor(request: DownloadRequest): QueuedSpec {
        val item = request.item
        if (item.source.kind == SourceKind.GENERAL) return QueuedSpec.Resolved(request)
        val selection = when (val s = request.selection) {
            is FormatSelection.SpecificFormat -> s.format.height?.let { FormatSelection.CappedVideo(it) } ?: FormatSelection.BestVideo
            else -> s
        }
        return QueuedSpec.Page(EpisodePage(item.source.pageUrl, item.source.kind, item.source.originalUrl,
            title = item.title, seriesTitle = item.seriesTitle, seasonNumber = item.seasonNumber,
            episodeNumber = item.episodeNumber, thumbnailUrl = item.thumbnailUrl), selection, request.splitVideo)
    }

    private fun migrateAdPolicy(record: QueuedDownload): QueuedDownload {
        if (record.adRemovalPolicy != null || record.task.status == DownloadStatus.COMPLETED ||
            record.deleteRequested) return record
        // A failed extraction or an empty directory has no ad decisions to preserve.
        val hasWork = record.task.sourceKind != SourceKind.GENERAL &&
            workDirectory(record.task.id).walkTopDown().any { it.isFile && it.length() > 0 }
        if (!hasWork) return record.copy(adRemovalPolicy = AdRemovalPolicy.CONFIRMED_ONLY)
        val detail = "舊任務的去 AD 策略無法確認，已保留暫存；請重新建立下載，原任務可保留或刪除"
        return record.copy(task = record.task.copy(status = if (record.task.status.isTerminal) record.task.status else DownloadStatus.PAUSED,
            cancelRequested = false, interruption = null, progressDetail = detail, errorMessage = detail,
            adPolicyMigrationRequired = true))
    }
    private fun taskFor(id: String, position: Long, spec: QueuedSpec, target: SitePage?): DownloadTask {
        if (spec is QueuedSpec.Playback) {
            val page = requireNotNull(PlaybackPage.from(spec.url))
            return DownloadTask(id = id, title = page.slug, sourceUrl = spec.url, pageUrl = page.url,
                thumbnailUrl = null, formatLabel = labelFor(spec.selection), status = DownloadStatus.QUEUED,
                progress = -1f, outputUri = null, mimeType = null, errorMessage = null,
                createdAt = System.currentTimeMillis(), queuePosition = position)
        }
        val page = (spec as? QueuedSpec.Page)?.page
        val request = (spec as? QueuedSpec.Resolved)?.request
        val item = request?.item
        val selection = (spec as? QueuedSpec.Page)?.selection ?: requireNotNull(request).selection
        val task = DownloadTask(id = id, title = page?.title ?: item?.title ?: "等待解析劇集",
            sourceUrl = page?.originalUrl ?: requireNotNull(item).source.originalUrl,
            thumbnailUrl = page?.thumbnailUrl ?: item?.thumbnailUrl, formatLabel = labelFor(selection),
            status = DownloadStatus.QUEUED, progress = -1f, outputUri = null, mimeType = null, errorMessage = null,
            createdAt = System.currentTimeMillis(), sourceKind = page?.kind ?: requireNotNull(item).source.kind,
            pageUrl = page?.playbackUrl ?: requireNotNull(item).source.pageUrl,
            seriesTitle = page?.seriesTitle ?: item?.seriesTitle, seasonNumber = page?.seasonNumber ?: item?.seasonNumber,
            episodeNumber = page?.episodeNumber ?: item?.episodeNumber, originalTitle = item?.originalTitle, queuePosition = position,
            lineId = page?.lineId ?: target?.directLineId,
            lineName = page?.lineName)
        return page?.metadataOverride?.applyTo(task) ?: task
    }

    private fun labelFor(selection: FormatSelection): String = when (selection) {
        FormatSelection.BestVideo -> "Best"
        is FormatSelection.CappedVideo -> "${selection.maxHeight}p"
        is FormatSelection.PostVideo -> selection.quality.maxHeight?.let { "${it}p" } ?: "Best"
        is FormatSelection.Audio -> selection.audioFormat.ext.uppercase()
        is FormatSelection.SpecificFormat -> selection.format.label
        FormatSelection.ImageOriginal -> "Image"
    }
}
