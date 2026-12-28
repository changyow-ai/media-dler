package com.changyow.mediadler.ui.post

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import androidx.core.content.FileProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.changyow.mediadler.MainActivity
import com.changyow.mediadler.appContainer
import com.changyow.mediadler.captureCollection
import com.changyow.mediadler.clickPostNode
import com.changyow.mediadler.data.post.PostArchiveLibrary
import com.changyow.mediadler.data.post.PostArchiveZip
import com.changyow.mediadler.data.post.PostMetadata
import com.changyow.mediadler.data.post.SocialPost
import com.changyow.mediadler.enterPostText
import com.changyow.mediadler.postNode
import java.io.File
import java.util.zip.ZipFile
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PostLibraryTransferTest {
    @Test
    fun exportAndRestoreOneThenAllAndKeepConflictingNotes() = runBlocking<Unit> {
        assumeTrue(InstrumentationRegistry.getArguments().getString("disposablePostFixture") == "true")
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val container = context.appContainer
        val store = container.postArchives
        val library = PostArchiveLibrary(context)
        check(store.list(refresh = true).isEmpty())
        check(container.postArchivePublisher.locations().values.none { it.external != null })
        library.selectedFolder()?.let { check(library.scan(it).archives.isEmpty()) }
        val folder = File(context.cacheDir, "post-shares").apply { mkdirs() }
        val zip = File.createTempFile("library-", ".zip", folder)
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.post-share", zip)
        val monitor = object : Instrumentation.ActivityMonitor() {
            override fun onStartActivity(intent: Intent): Instrumentation.ActivityResult? {
                when (intent.action) {
                    Intent.ACTION_CREATE_DOCUMENT -> check(intent.type == "application/zip")
                    Intent.ACTION_OPEN_DOCUMENT -> Unit
                    else -> return null
                }
                return Instrumentation.ActivityResult(Activity.RESULT_OK, Intent().setData(uri))
            }
        }
        fun openLibrary() = ActivityScenario.launch<MainActivity>(
            Intent(context, MainActivity::class.java).putExtra(MainActivity.EXTRA_OPEN_POST_ARCHIVES, true),
        )
        suspend fun exportCopy(includeNotes: Boolean) {
            clickPostNode("這則貼文的選項")
            clickPostNode("匯出貼文 ZIP")
            clickPostNode("分享副本")
            postNode("包含個人備註")
            if (includeNotes) clickPostNode("包含個人備註") else captureCollection("zip-share")
            clickPostNode("選擇儲存位置")
            postNode("已匯出 1 篇")
            clickPostNode("完成")
        }
        suspend fun chooseRestore() {
            clickPostNode("貼文選項")
            clickPostNode("匯入貼文 ZIP")
            postNode("全部還原")
        }
        suspend fun summary(added: Int, skipped: Int) {
            postNode("已還原 $added 篇，已略過 $skipped 篇")
            clickPostNode("完成")
        }
        val originals = mutableSetOf<String>()
        instrumentation.addMonitor(monitor)
        try {
            val first = store.save(SocialPost("https://x.com/i/status/70351", "橋畔散步"), "私人集合時間")
            originals += first.id
            val second = store.save(SocialPost("https://x.com/i/status/70352", "海邊日出"), "私房路線")
            originals += second.id
            openLibrary().use {
                enterPostText("私人集合時間")
                postNode("備註 · 私人集合時間")
                exportCopy(includeNotes = false)
                ZipFile(zip).use { file ->
                    assertEquals(first.id, PostArchiveZip.inspect(file).items.single().archive.id)
                    for (entry in file.entries()) {
                        val contents = file.getInputStream(entry).bufferedReader().use { it.readText() }
                        assertFalse(contents.contains("私人集合時間"))
                    }
                }
                assertEquals(first, store.load(first.id))
                exportCopy(includeNotes = true)
                ZipFile(zip).use { file ->
                    assertEquals(first.note, PostArchiveZip.inspect(file).items.single().archive.note)
                }
                clickPostNode("貼文選項")
                clickPostNode("匯出整庫 ZIP")
                postNode("本機備份（含備註）")
                captureCollection("zip-export")
                clickPostNode("選擇儲存位置")
                postNode("已匯出 2 篇")
                clickPostNode("完成")
            }
            val entries = ZipFile(zip).use { file -> PostArchiveZip.inspect(file).items.map { it.archive } }
            assertEquals(setOf(first, second), entries.toSet())
            originals.forEach { check(store.delete(it)) }
            openLibrary().use { scenario ->
                chooseRestore()
                clickPostNode("2. ${entries[1].text}")
                captureCollection("zip-choose")
                instrumentation.waitForIdleSync()
                scenario.recreate()
                clickPostNode("還原")
                summary(1, 0)
                assertEquals(entries[1], store.list(refresh = true).single())
                chooseRestore()
                clickPostNode("還原")
                summary(1, 1)
                assertEquals(setOf(first, second), store.list(refresh = true).toSet())
                container.postEdits.save(first.id, PostMetadata("新集合時間", null))
                chooseRestore()
                clickPostNode("還原")
                postNode("要另存一份嗎？")
                captureCollection("zip-conflict")
                clickPostNode("略過")
                summary(0, 2)
                assertEquals("新集合時間", store.load(first.id)?.note)
                chooseRestore()
                clickPostNode("還原")
                clickPostNode("另存")
                summary(1, 1)
                chooseRestore()
                clickPostNode("還原")
                summary(0, 2)
                val restored = store.list(refresh = true)
                assertEquals(3, restored.size)
                assertEquals("新集合時間", restored.single { it.id == first.id }.note)
                assertEquals(first.note, restored.single { it.originalId == first.id }.note)
                assertEquals(second, restored.single { it.id == second.id })
            }
        } finally {
            instrumentation.removeMonitor(monitor)
            zip.delete()
            for (row in store.list(refresh = true)) {
                if ((row.originalId ?: row.id) in originals) check(store.delete(row.id))
            }
        }
    }
}
