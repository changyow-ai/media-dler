package com.changyow.mediadler

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.changyow.mediadler.data.post.PostExtractor
import com.changyow.mediadler.data.post.PostLifetime
import com.changyow.mediadler.data.post.PostTracking
import com.changyow.mediadler.data.post.PostTrackingStore
import com.changyow.mediadler.data.post.SocialPost
import com.changyow.mediadler.data.post.SocialPostPlatform
import com.changyow.mediadler.ui.post.ArchiveLocation
import com.changyow.mediadler.ui.post.PostList
import com.changyow.mediadler.ui.post.TrackedPostList
import com.changyow.mediadler.ui.theme.MediaDlerTheme
import java.io.File
import java.time.ZonedDateTime
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PostTrackingTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val nonce = UUID.randomUUID().mostSignificantBits.toULong()
    private val post = SocialPost("https://x.com/i/status/$nonce", "測試分享 $nonce")
    private val library = Intent(context, MainActivity::class.java).putExtra(MainActivity.EXTRA_OPEN_POST_ARCHIVES, true)

    @Test
    fun onlySuccessfulExternalSharesAreRecordedAndOpenTheirOriginalAndBackup() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("disposablePostFixture") == "true")
        val tracking = PostTrackingStore(context)
        check(tracking.posts.first() == PostTracking())
        val archives = context.appContainer.postArchives
        val backup = archives.save(post, "正式備份測試")
        val extractors = context.appContainer.postExtractors as MutableMap<SocialPostPlatform, PostExtractor>
        val original = extractors.getValue(SocialPostPlatform.X)
        val opened = CompletableDeferred<String?>()
        val monitor = object : Instrumentation.ActivityMonitor() {
            override fun onStartActivity(intent: Intent): Instrumentation.ActivityResult? {
                if (intent.action != Intent.ACTION_VIEW) return null
                opened.complete(intent.dataString)
                return Instrumentation.ActivityResult(Activity.RESULT_OK, null)
            }
        }
        instrumentation.addMonitor(monitor)
        try {
            val share = ShareReceiverActivity.forLink(context, post.sourceUrl).setAction(Intent.ACTION_SEND).setType("text/plain")
            extractors[SocialPostPlatform.X] = PostExtractor { post }
            ActivityScenario.launch<ShareReceiverActivity>(share).use { node(post.text) }
            check(tracking.posts.first().today.isEmpty())
            tracking.setEnabled(true)
            ActivityScenario.launch<ShareReceiverActivity>(ShareReceiverActivity.forLink(context, post.sourceUrl)).use { node(post.text) }
            check(tracking.posts.first().today.isEmpty())
            extractors[SocialPostPlatform.X] = PostExtractor { error("測試讀取失敗") }
            ActivityScenario.launch<ShareReceiverActivity>(share).use { node("重試") }
            check(tracking.posts.first().today.isEmpty())
            extractors[SocialPostPlatform.X] = PostExtractor { post }
            repeat(2) {
                ActivityScenario.launch<ShareReceiverActivity>(share).use { scenario ->
                    node(post.text)
                    scenario.recreate()
                    node(post.text)
                    click("更多操作")
                    for (duration in PostLifetime.entries) node(duration.label)
                }
            }
            check(tracking.posts.first().today.values.single().link.sourceUrl == post.sourceUrl)
            ActivityScenario.launch<MainActivity>(library).use {
                click("今日分享")
                node("記錄今日分享")
                click(post.text)
                check(withTimeout(5_000) { opened.await() } == post.sourceUrl)
                val reader = instrumentation.addMonitor(PostMarkdownActivity::class.java.name, null, false)
                click("開啟備份")
                val activity = checkNotNull(instrumentation.waitForMonitorWithTimeout(reader, 5_000))
                try {
                    node("正式備份測試")
                } finally {
                    instrumentation.runOnMainSync { activity.finish() }
                }
            }
        } finally {
            instrumentation.removeMonitor(monitor)
            extractors[SocialPostPlatform.X] = original
            tracking.setEnabled(false)
            check(archives.delete(backup.id))
        }
        Unit
    }

    @Test
    fun temporaryRowExpiresInTheForegroundWhileItsBackupRemains() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("disposablePostFixture") == "true")
        val archive = context.appContainer.postArchives.save(post)
        val scope = CoroutineScope(Dispatchers.IO)
        val file = File(context.cacheDir, "temporary-$nonce.preferences_pb")
        try {
            val storage = PreferenceDataStoreFactory.create(scope = scope) { file }
            PostTrackingStore(storage) { ZonedDateTime.now().minusHours(24).plusSeconds(8) }
                .save(post, "X", PostLifetime.DAY)
            val tracking = PostTrackingStore(storage)
            val saved = listOf(post.sourceUrl to ArchiveLocation.Managed(archive.id))
            ActivityScenario.launch<MainActivity>(library).use { scenario ->
                scenario.onActivity { activity ->
                    activity.setContent { MediaDlerTheme { TrackedPostList(PostList.LATER, tracking, saved) } }
                }
                node(post.text)
                node("開啟備份")
                node("目前沒有暫存的貼文")
                check(tracking.posts.first().later.isEmpty())
                check(context.appContainer.postArchives.load(archive.id)?.text == post.text)
            }
        } finally {
            scope.coroutineContext.job.cancelAndJoin()
            file.delete()
            check(context.appContainer.postArchives.delete(archive.id))
        }
    }

    private suspend fun click(label: String) {
        val target = generateSequence(node(label)) { it.parent }.first { it.isClickable }
        check(target.performAction(AccessibilityNodeInfo.ACTION_CLICK)) { "Cannot click $label" }
    }

    private suspend fun node(label: String) = instrumentation.awaitPostNode(label) {
        it.text?.toString() == label || it.contentDescription?.toString() == label
    }
}
