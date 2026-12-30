package com.changyow.mediadler.transcribe

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.OpenableColumns
import android.view.accessibility.AccessibilityNodeInfo
import androidx.core.content.FileProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import com.changyow.mediadler.MainActivity
import com.changyow.mediadler.ShareReceiverActivity
import com.changyow.mediadler.appContainer
import com.changyow.mediadler.awaitPostNode
import com.changyow.mediadler.clickPostNode
import com.changyow.mediadler.core.model.DownloadStatus
import com.changyow.mediadler.core.model.DownloadTask
import com.changyow.mediadler.core.model.StorageMode
import com.changyow.mediadler.postNode
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 29)
class AudioExtractionDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val history = context.appContainer.historyStore

    @Test fun audioHistoryOpensTheSavedCopyAndExplainsMissingTracks() = runBlocking<Unit> {
        val fixtures = File(context.cacheDir, "asr-fixtures")
        val video = File(fixtures, "one.mp4")
        val silent = File(fixtures, "video-only.mp4")
        assumeTrue("Stage scripts/make-short-videos.py clips in cache/asr-fixtures", video.isFile && silent.isFile)
        assumeTrue(context.appContainer.settingsRepository.settings.first().storageMode == StorageMode.DOWNLOADS)
        assumeTrue(history.history.first().size <= 197)
        val suffix = UUID.randomUUID().toString().take(8)
        val shares = File(context.cacheDir, "post-shares").apply { mkdirs() }
        val source = File(shares, "club-$suffix.mp4")
        val muted = File(shares, "muted-$suffix.mp4")
        val records = mutableListOf<DownloadTask>()
        suspend fun extract(file: File): DownloadTask {
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.post-share", file)
            val intent = Intent(Intent.ACTION_SEND).setPackage(context.packageName)
                .setType("video/mp4").putExtra(Intent.EXTRA_STREAM, uri)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            ActivityScenario.launch<ShareReceiverActivity>(intent).use {
                clickPostNode("取出聲音（存成音檔）")
                return withTimeout(15_000) {
                    history.history.first { tasks ->
                        tasks.any { it.originalTitle == file.name && it !in records }
                    }.single { it.originalTitle == file.name && it !in records }
                }.also(records::add)
            }
        }
        val opened = CompletableDeferred<Intent>()
        val monitor = object : Instrumentation.ActivityMonitor() {
            override fun onStartActivity(intent: Intent): Instrumentation.ActivityResult? {
                if (intent.action != Intent.ACTION_VIEW) return null
                opened.complete(intent)
                return Instrumentation.ActivityResult(Activity.RESULT_CANCELED, null)
            }
        }
        instrumentation.addMonitor(monitor)
        try {
            video.copyTo(source)
            silent.copyTo(muted)
            val first = extract(source)
            check(first.title == "club-$suffix.m4a")
            val copy = extract(source)
            check(copy.status == DownloadStatus.COMPLETED && copy.title != first.title && copy.outputUri != first.outputUri)
            val uri = Uri.parse(requireNotNull(copy.outputUri))
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)!!.use {
                check(it.moveToFirst() && it.getString(0) == copy.title)
            }
            val failed = extract(muted)
            check(failed.status == DownloadStatus.FAILED && failed.outputUri == null)
            check("音軌" in requireNotNull(failed.errorMessage))
            ActivityScenario.launch(MainActivity::class.java).use {
                clickPostNode("音訊")
                postNode(muted.name)
                postNode("取出聲音失敗")
                postNode(requireNotNull(failed.errorMessage))
                instrumentation.awaitPostNode(source.name) { it.text?.contains(source.name) == true }
                val row = instrumentation.awaitPostNode(copy.title) { it.text?.contains(copy.title) == true }
                val button = generateSequence(row) { it.parent }.first { it.isClickable }
                check(button.performAction(AccessibilityNodeInfo.ACTION_CLICK))
                val view = withTimeout(5_000) { opened.await() }
                check(view.data == uri && view.type == "audio/mp4")
                check(view.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
                val media = MediaMetadataRetriever()
                try {
                    media.setDataSource(context, uri)
                    check(media.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO) == "yes")
                    check(media.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO) == null)
                } finally {
                    media.release()
                }
            }
        } finally {
            instrumentation.removeMonitor(monitor)
            history.remove(records.map { it.id }.toSet())
            records.mapNotNull { it.outputUri }.forEach { context.contentResolver.delete(Uri.parse(it), null, null) }
            source.delete()
            muted.delete()
        }
    }
}
