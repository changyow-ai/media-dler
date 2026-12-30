package com.changyow.mediadler.ui.picker

import android.app.NotificationManager
import android.content.Intent
import androidx.activity.compose.setContent
import androidx.test.core.app.ActivityScenario
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import androidx.work.WorkInfo
import androidx.work.WorkManager
import com.changyow.mediadler.MainActivity
import com.changyow.mediadler.ShareReceiverActivity
import com.changyow.mediadler.appContainer
import com.changyow.mediadler.awaitPostNode
import com.changyow.mediadler.clickPostNode
import com.changyow.mediadler.core.model.StorageMode
import com.changyow.mediadler.core.model.VideoQuality
import com.changyow.mediadler.data.post.PostMedia
import com.changyow.mediadler.data.post.PostMediaKind
import com.changyow.mediadler.data.post.SocialPost
import com.changyow.mediadler.data.ytdlp.createVideoFixture
import com.changyow.mediadler.download.PostBackupWorker
import com.changyow.mediadler.postNode
import com.changyow.mediadler.ui.theme.MediaDlerTheme
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue
import org.junit.Test

@SdkSuppress(minSdkVersion = 29)
class ShareStatusDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val container = context.appContainer

    @Test fun slowLinkReachesPicker() = runBlocking<Unit> {
        val video = File(context.cacheDir, "${UUID.randomUUID()}.mp4")
        try {
            createVideoFixture(video, 4)
            ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
                server.soTimeout = 80_000
                val response = async(Dispatchers.IO) {
                    server.accept().use { socket ->
                        socket.soTimeout = 5_000
                        val reader = socket.getInputStream().bufferedReader()
                        check(reader.readLine().startsWith("GET /slow.mp4 "))
                        while (!reader.readLine().isNullOrEmpty()) Unit
                        delay(3_000)
                        val output = socket.getOutputStream()
                        output.write(("HTTP/1.1 200 OK\r\nContent-Type: video/mp4\r\n" +
                            "Content-Length: ${video.length()}\r\nConnection: close\r\n\r\n").toByteArray())
                        video.inputStream().use { it.copyTo(output) }
                    }
                }
                val intent = Intent(context, ShareReceiverActivity::class.java).apply {
                    action = Intent.ACTION_SEND
                    type = "text/plain"
                    putExtra(Intent.EXTRA_TEXT, "http://127.0.0.1:${server.localPort}/slow.mp4")
                    putExtra(ShareReceiverActivity.EXTRA_MANUAL_PICKER, true)
                }
                ActivityScenario.launch<ShareReceiverActivity>(intent).use {
                    postNode("關閉會停止解析。")
                    instrumentation.awaitPostNode("elapsed time") {
                        it.text?.toString()?.matches(Regex("正在讀取媒體資訊 · [1-9][0-9]* 秒")) == true
                    }
                    response.await()
                    postNode("選擇下載項目")
                    postNode("下載（1）")
                }
            }
        } finally {
            video.delete()
        }
    }

    @Test fun backupStatusOpensExactPost() = runBlocking<Unit> {
        val id = UUID.randomUUID()
        val job = MutableStateFlow(WorkInfo(id, WorkInfo.State.ENQUEUED, emptySet()))
        val post = SocialPost("https://x.com/fixture/status/234", "Share result", media = listOf(
            PostMedia("fixture:///missing", PostMediaKind.IMAGE),
        ))
        val saved = container.postArchives.save(post, id = id.toString())
        try {
            val previous = container.postArchives.save(post.copy(text = "Other copy", media = emptyList()))
            try {
                showStatus(job) {
                    postNode("貼文備份排隊中")
                    postNode("關閉後仍會在背景備份。")
                    job.value = WorkInfo(id, WorkInfo.State.RUNNING, emptySet())
                    postNode("正在備份貼文")
                    job.value = WorkInfo(id, WorkInfo.State.SUCCEEDED, emptySet())
                    postNode("貼文已備份")
                    postNode("1 張圖片未能儲存。")
                    clickPostNode("開啟貼文")
                    postNode("Share result")
                    clickPostNode("返回")
                }
            } finally {
                check(container.postArchives.delete(previous.id))
            }
        } finally {
            check(container.postArchives.delete(saved.id))
        }
    }

    @Test fun realBackupOpensSavedPost() = runBlocking<Unit> {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("disposablePostFixture") == "true" && args.getString("runQueuedBackup") == "true")
        check(container.settingsRepository.settings.first().storageMode == StorageMode.DOWNLOADS)
        val url = "https://x.com/fixture/status/${UUID.randomUUID().mostSignificantBits.toULong()}"
        val post = SocialPost(url, "Queued share result")
        val request = PostBackupWorker.Request(url, null, null, VideoQuality.BEST)
        val manager = WorkManager.getInstance(context)
        val id = checkNotNull(PostBackupWorker.enqueue(context, request, post))
        try {
            showStatus(manager.getWorkInfoByIdFlow(id)) {
                postNode("貼文已備份")
                clickPostNode("開啟貼文")
                postNode("Queued share result")
                clickPostNode("返回")
            }
        } finally {
            if (!manager.getWorkInfoById(id).get()!!.state.isFinished) manager.cancelWorkById(id).result.get()
            context.getSystemService(NotificationManager::class.java).cancel(id.hashCode() xor Int.MIN_VALUE)
            check(container.postArchivePublisher.delete(id.toString()))
        }
    }

    private suspend fun showStatus(work: Flow<WorkInfo?>, verify: suspend () -> Unit) {
        ActivityScenario.launch(MainActivity::class.java).use { scene ->
            scene.onActivity { activity ->
                activity.setContent { MediaDlerTheme { PostBackupSheet(work, onClose = {}) } }
            }
            verify()
        }
    }
}
