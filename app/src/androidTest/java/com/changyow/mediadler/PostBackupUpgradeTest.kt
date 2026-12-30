package com.changyow.mediadler

import android.app.NotificationManager
import android.content.Intent
import android.os.Bundle
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.workDataOf
import com.changyow.mediadler.core.model.VideoQuality
import com.changyow.mediadler.data.post.PostArchiveLibrary
import com.changyow.mediadler.data.post.PostMedia
import com.changyow.mediadler.data.post.PostMediaKind
import com.changyow.mediadler.data.post.SocialPost
import com.changyow.mediadler.data.post.mediaSelection
import com.changyow.mediadler.download.PostBackupWorker
import com.changyow.mediadler.download.PostBackupWorker.Companion.TAG
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PostBackupUpgradeTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val manager get() = WorkManager.getInstance(context)
    private val archives get() = context.appContainer.postArchives
    private val nonce = UUID.randomUUID().mostSignificantBits.toULong()
    private val raw = "https://x.com/fixture/status/$nonce"
    private val canonical = "https://x.com/i/status/$nonce"
    private val preview = SocialPost(canonical, "M1 synthetic post", media = listOf(
        PostMedia("https://example.invalid/image", PostMediaKind.IMAGE),
        PostMedia("https://example.invalid/video", PostMediaKind.VIDEO),
    ))
    private val archiveId = "fixture_$nonce"
    private val backup = PostBackupWorker.Request(raw, "M1 note", preview.mediaSelection(intArrayOf(0, 1)),
        VideoQuality.P720, archiveId)
    private val input = workDataOf(
        PostBackupWorker.URL to raw,
        PostBackupWorker.NOTE to backup.note,
        PostBackupWorker.SELECTION to backup.selection,
        PostBackupWorker.VIDEO_QUALITY to "P720",
        PostBackupWorker.ARCHIVE_ID to archiveId,
    )
    private val names = mutableSetOf("$TAG:$raw", "$TAG:$canonical")
    private val saved = mutableListOf<String>()
    private val jobs = mutableSetOf<UUID>()
    private var isolated = false

    @Before
    fun requireDisposableEmulator() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("disposablePostFixture") == "true")
        check(!context.appContainer.downloadQueue.hasQueued() && context.appContainer.downloadQueue.activeCount() == 0)
        check(archives.list(refresh = true).isEmpty() && PostArchiveLibrary(context).selectedFolder() == null)
        check(manager.getWorkInfosByTag(TAG).get().all { it.state.isFinished })
        check(work().isEmpty())
        isolated = true
    }

    @After
    fun cleanFixtures() = runBlocking {
        if (!isolated) return@runBlocking
        for (job in work()) {
            if (!job.state.isFinished) manager.cancelWorkById(job.id).result.get()
        }
        check(work().all { it.state.isFinished })
        for (id in jobs) context.getSystemService(NotificationManager::class.java).cancel(id.hashCode() xor Int.MIN_VALUE)
        for (id in saved) check(archives.delete(id))
        check(archives.list(refresh = true).isEmpty())
        report("cleaned jobs=$jobs archives=$saved")
    }

    @Test
    fun legacyBeforePreview() = runBlocking {
        val old = delayedWork(normalized = false)
        check(PostBackupWorker.enqueue(context, backup, preview) == null) { "Preview duplicated legacy work $old" }
        check(work().single().id == old)
        manager.cancelWorkById(old).result.get()
        val id = checkNotNull(PostBackupWorker.enqueue(context, backup, preview))
        val current = work().single { it.id != old }
        check(current.id == id)
        check("$TAG:$canonical" in current.tags && "$TAG-original:$raw" in current.tags)
    }

    @Test
    fun previewBeforeLegacyRetry() = runBlocking {
        val current = delayedWork(normalized = true)
        val old = WorkInfo(UUID.randomUUID(), WorkInfo.State.FAILED, setOf(TAG), input)
        check(!PostBackupWorker.retry(context, old)) { "Legacy retry duplicated preview $current" }
        check(work().single().id == current)
        manager.cancelWorkById(current).result.get()
        check(PostBackupWorker.retry(context, old))
        check("$TAG:$raw" in work().single { it.id != current }.tags)
    }

    @Test
    fun sameNameAndDifferentPosts() = runBlocking {
        val old = delayedWork(normalized = false)
        check(PostBackupWorker.enqueue(context, backup) == null)
        check(work().single().id == old)
        val other = "https://x.com/i/article/$nonce"
        val another = PostBackupWorker.Request(other, null, null, VideoQuality.BEST, archiveId)
        val name = "$TAG:$other"
        check(manager.getWorkInfosForUniqueWork(name).get().isEmpty())
        names += name
        checkNotNull(PostBackupWorker.enqueue(context, another, SocialPost(other, "other")))
        check(work().single { it.id != old }.tags.contains(name))
    }

    @Test
    fun retrySavedArchive() = runBlocking {
        archives.save(preview.copy(media = emptyList()), backup.note, archiveId)
        saved += archiveId
        checkNotNull(PostBackupWorker.enqueue(context, backup, preview))
        val first = failedWork()
        check(PostBackupWorker.retry(context, first))
        val second = failedWork()
        check(first.id != second.id)
        check(archives.list(refresh = true).single().id == archiveId)
    }

    @Test
    fun showPostLibrary() = runBlocking {
        val seconds = InstrumentationRegistry.getArguments().getString("holdSeconds", "120").toLong()
        require(seconds in 1..300)
        for ((author, text, note) in listOf(Triple("Orion", "Canyon", "Amber"), Triple("Lyra", "Ocean", "Cobalt"))) {
            val id = "${archiveId}_$author"
            archives.save(SocialPost("https://example.invalid/$text", "M1 $text journal", author), note, id)
            saved += id
        }
        val intent = Intent(context, MainActivity::class.java).putExtra(MainActivity.EXTRA_OPEN_POST_ARCHIVES, true)
        ActivityScenario.launch<MainActivity>(intent).use {
            report("library=$saved holdSeconds=$seconds")
            delay(seconds * 1_000)
        }
        check(archives.list(refresh = true).map { it.id }.toSet() == saved.toSet())
    }

    private fun delayedWork(normalized: Boolean): UUID {
        val name = "$TAG:${if (normalized) canonical else raw}"
        val builder = OneTimeWorkRequestBuilder<PostBackupWorker>()
            .setInputData(input)
            .setInitialDelay(1, TimeUnit.DAYS)
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .addTag(TAG)
        if (normalized) builder.addTag(name).addTag("$TAG-original:$raw")
        val request = builder.build()
        manager.enqueueUniqueWork(name, ExistingWorkPolicy.KEEP, request).result.get()
        val job = work().single()
        check(job.id == request.id && job.state == WorkInfo.State.ENQUEUED)
        return job.id
    }

    private suspend fun failedWork(): WorkInfo {
        val job = withTimeout(30_000) {
            manager.getWorkInfosForUniqueWorkFlow("$TAG:$canonical").first { it.single().state.isFinished }.single()
        }
        work()
        check(job.state == WorkInfo.State.FAILED && "$TAG:$canonical" in job.tags && "$TAG-original:$raw" in job.tags)
        for ((key, value) in input.keyValueMap) check(job.outputData.getString(key) == value)
        report("failure=${job.id} archive=$archiveId note=${backup.note} selection=${backup.selection} quality=P720")
        return job
    }

    private fun work(): List<WorkInfo> = names.flatMap { name ->
        manager.getWorkInfosForUniqueWork(name).get().also { rows ->
            jobs.addAll(rows.map { it.id })
            report("$name active=${rows.count { !it.state.isFinished }} ${rows.map { it.id to it.state }}")
        }
    }

    private fun report(line: String) {
        instrumentation.sendStatus(0, Bundle().apply { putString("stream", "QA_POST $line\n") })
    }
}
