package com.changyow.mediadler

import android.app.NotificationManager
import android.net.Uri
import android.os.Build
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.workDataOf
import com.changyow.mediadler.core.model.StorageMode
import com.changyow.mediadler.core.model.VideoQuality
import com.changyow.mediadler.data.post.PostArchiveMedia
import com.changyow.mediadler.data.post.PostArchiveStore
import com.changyow.mediadler.data.post.PostMedia
import com.changyow.mediadler.data.post.PostMediaKind
import com.changyow.mediadler.data.post.SocialPost
import com.changyow.mediadler.download.PostBackupWorker
import java.io.File
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PostRepairWorkerTest {
    @Test fun interruptedRepairOnlyRepublishesAndRetriesWithTheOriginalId() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("disposablePostFixture") == "true")
        assumeTrue(Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val container = context.appContainer
        check(container.settingsRepository.settings.first().storageMode == StorageMode.DOWNLOADS)
        val publisher = container.postArchivePublisher
        val manager = WorkManager.getInstance(context)
        val id = UUID.randomUUID()
        val source = "https://x.com/fixture/status/${id.mostSignificantBits.toULong()}"
        val workName = "${PostBackupWorker.TAG}:$source"
        check(manager.getWorkInfosForUniqueWork(workName).get().isEmpty())
        val request = OneTimeWorkRequestBuilder<PostBackupWorker>().setInputData(workDataOf(
            PostBackupWorker.URL to source,
            PostBackupWorker.ARCHIVE_ID to id.toString(),
            PostBackupWorker.VIDEO_QUALITY to VideoQuality.P720.name,
            PostBackupWorker.REPAIR to true,
        )).addTag(PostBackupWorker.TAG).addTag(workName).build()
        val jobs = mutableSetOf(request.id)
        suspend fun awaitFinished(previous: UUID? = null): WorkInfo = withTimeout(30_000) {
            manager.getWorkInfosForUniqueWorkFlow(workName).first { rows ->
                rows.any { it.id != previous && it.state.isFinished }
            }.single { it.id != previous }.also { jobs += it.id }
        }
        val image = PostMedia("https://example.invalid/first", PostMediaKind.IMAGE)
        val post = SocialPost(source, "Worker repair fixture", media = listOf(
            image, PostMedia("https://example.invalid/second", PostMediaKind.IMAGE),
        ))
        var firstAvailable = false
        val root = File(context.filesDir, "post-archives").canonicalFile
        check(!File(root, id.toString()).exists())
        val store = PostArchiveStore(root) { item, directory, name, _ ->
            if (!firstAvailable || item != image) throw IOException("Fixture unavailable")
            val file = File(directory, "$name.png")
            file.writeText("first")
            PostArchiveMedia("media/${file.name}", "image/png")
        }
        val resolver = context.contentResolver
        fun read(uri: Uri) = checkNotNull(resolver.openInputStream(uri)).bufferedReader().use { it.readText() }
        fun write(uri: Uri, text: String) = checkNotNull(resolver.openOutputStream(uri, "wt")).use {
            it.write(text.toByteArray())
        }
        try {
            val original = store.save(post, "keep note", id.toString(), VideoQuality.P720)
            val uri = Uri.parse(publisher.publish(original).uri)
            val published = read(uri)
            check("keep note" in published && "2 張圖片未能儲存" in published)
            firstAvailable = true
            val repaired = store.repair(original.id, post, request.id.toString())
            check(repaired.canRepair && repaired.missingImages == 1)
            val failed = try {
                write(uri, published.replace("keep note", "edit note"))
                manager.enqueueUniqueWork(workName, ExistingWorkPolicy.KEEP, request).result.get()
                awaitFinished()
            } finally {
                write(uri, published)
            }
            check(failed.state == WorkInfo.State.FAILED)
            check(failed.outputData.getString(PostBackupWorker.ARCHIVE_ID) == original.id)
            check(!failed.outputData.getBoolean(PostBackupWorker.REPAIR, true))
            check(failed.outputData.getString(PostBackupWorker.VIDEO_QUALITY) == VideoQuality.P720.name)
            check(PostBackupWorker.retry(context, failed))
            check(awaitFinished(failed.id).state == WorkInfo.State.SUCCEEDED)
            val current = container.postArchives.list(refresh = true).single { it.sourceUrl == source }
            check(current.id == original.id && current.createdAt == original.createdAt && current.note == "keep note")
            check(current.missingImages == 1 && current.media == repaired.media)
            check(requireNotNull(publisher.publishedFiles(current.id)).markdown == uri)
            val updated = read(uri)
            check("1 張圖片未能儲存" in updated && "data:image/png;base64,Zmlyc3Q=" in updated)
            check(updated == requireNotNull(store.markdownFile(current.id)).readText())
        } finally {
            manager.cancelUniqueWork(workName).result.get()
            for (job in jobs) context.getSystemService(NotificationManager::class.java).cancel(job.hashCode() xor Int.MIN_VALUE)
            check(publisher.delete(id.toString()))
        }
    }
}
