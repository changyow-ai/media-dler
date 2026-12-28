package com.changyow.mediadler

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.os.Bundle
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import com.changyow.mediadler.core.model.ApiProfile
import com.changyow.mediadler.core.model.ApiProvider
import com.changyow.mediadler.core.model.PostAiConfig
import com.changyow.mediadler.data.post.PostMedia
import com.changyow.mediadler.data.post.PostMediaKind
import com.changyow.mediadler.data.post.PostTrackingStore
import com.changyow.mediadler.data.post.SocialPost
import com.changyow.mediadler.ui.post.ArchiveLocation
import com.changyow.mediadler.ui.post.PostList
import com.changyow.mediadler.ui.post.TrackedPostList
import com.changyow.mediadler.ui.theme.MediaDlerTheme
import java.io.File
import java.io.IOException
import java.time.ZonedDateTime
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 29)
class PostDigestTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val profile = ApiProfile("digest", "摘要測試", ApiProvider.OPENAI, "https://example.invalid", "fixture-key")
    private val config = PostAiConfig(profile.id, "fixture-model", "medium")
    private val noon = ZonedDateTime.parse("2026-12-28T12:00:00+08:00")
    private val train = SocialPost("https://x.com/i/status/101", "列車加開", "@車站")
    private val bus = SocialPost("https://x.com/i/status/102", "公車改道")
    private val rain = SocialPost("https://x.com/i/status/103", "午後有雨")
    private val photo = SocialPost(
        "https://x.com/i/status/104", "", "@攝影",
        listOf(PostMedia("https://example.invalid/photo.jpg", PostMediaKind.IMAGE, mapOf("Authorization" to "fixture-session"))),
    )
    private val opened = Channel<String?>(Channel.UNLIMITED)

    @Test fun emptyDaysAndUnavailableDigestsKeepSourcesReadable() = runBlocking<Unit> {
        val requests = AtomicInteger()
        val started = CompletableDeferred<Unit>()
        val cancelled = CompletableDeferred<Unit>()
        withToday(generate = {
            if (requests.incrementAndGet() == 1) {
                started.complete(Unit)
                try {
                    awaitCancellation()
                } finally {
                    cancelled.complete(Unit)
                }
            }
            throw IOException()
        }) { tracking ->
            postNode("在手機保留當天的連結和文字節錄，換日或關閉時清除。")
            postNode("今天還沒有分享貼文")
            check("今日摘要" !in labels())
            tracking.recordShare(photo, "X", noon.minusMinutes(1).toInstant().toEpochMilli())
            postNode("今天的分享沒有可整理的文字")
            check("今日摘要" !in labels())
            captureCollection("digest-no-text")
            openOriginal("@攝影", photo)
            tracking.recordShare(bus, "X", noon.toInstant().toEpochMilli())
            assertToday(tracking, listOf(photo, bus), "digest-second-share")
            clickPostNode("今日摘要")
            postNode("請在「設定 → API 管理 → 貼文整理」選擇 OpenAI 金鑰與文字模型。")
            captureCollection("digest-no-profile")
            clickPostNode("關閉")
            openOriginal(bus.text, bus)
            enableProfile()
            clickPostNode("今日摘要")
            postNode("開始整理")
            clickPostNode("取消")
            openOriginal(bus.text, bus)
            clickPostNode("今日摘要")
            postNode("開始整理")
            assertEquals(0, requests.get())
            clickPostNode("開始整理")
            withTimeout(5_000) { started.await() }
            postNode("正在整理今日分享…")
            clickPostNode("取消")
            withTimeout(5_000) { cancelled.await() }
            openOriginal(bus.text, bus)
            clickPostNode("今日摘要")
            clickPostNode("開始整理")
            postNode("無法整理今日分享，請稍後再試。")
            captureCollection("digest-failure")
            clickPostNode("取消")
            openOriginal(bus.text, bus)
            openOriginal("@攝影", photo)
            assertEquals(2, requests.get())
        }
    }

    @Test fun retryGroupsOnlyTodaysTextAndOpensTheOriginals() = runBlocking<Unit> {
        val requests = CopyOnWriteArrayList<String>()
        withToday(generate = { input ->
            requests.add(input)
            if (requests.size == 1) throw IOException()
            """[{"title":"交通","summary":"列車與公車異動。","sources":[1,2,2,99],"url":"https://example.invalid/fake"},
                {"title":"天氣","summary":"下午記得帶傘。","sources":[3]}]"""
        }) { tracking ->
            postNode("今天還沒有分享貼文")
            enableProfile()
            val duplicate = train.copy(sourceUrl = "https://twitter.com/station/status/101", text = "重複分享")
            listOf(photo, rain, bus, train, duplicate).forEachIndexed { index, post ->
                tracking.recordShare(post, "X", noon.minusMinutes(4L - index).toInstant().toEpochMilli())
            }
            assertToday(tracking, listOf(photo, rain, bus, train), "digest-today")
            postNode("開啟備份")
            clickPostNode("今日摘要")
            postNode("整理今日分享？")
            postNode("略過 1 篇沒有文字的分享")
            postNode("開始整理")
            captureCollection("digest-confirm")
            check(requests.isEmpty())
            clickPostNode("開始整理")
            postNode("無法整理今日分享，請稍後再試。")
            assertEquals(1, requests.size)
            clickPostNode("重試")
            postNode("今日摘要")
            val topics = listOf(
                "交通 · 2 篇", "列車與公車異動。", "@車站 · 列車加開", bus.text,
                "天氣 · 1 篇", "下午記得帶傘。", rain.text,
            )
            for (label in topics) postNode(label)
            val expected = Json.parseToJsonElement("""{"1":"列車加開","2":"公車改道","3":"午後有雨"}""")
            assertEquals(listOf(expected, expected), requests.map { Json.parseToJsonElement(it) })
            val labels = labels()
            assertEquals(topics, labels.filter { it in topics })
            assertEquals(3, labels.count { it == "開啟原文" })
            check(labels.none { "example.invalid" in it || "昨天" in it || "重複分享" in it || "@攝影" in it })
            captureCollection("digest-topics")
            openOriginal("@車站 · 列車加開", train)
            openOriginal(bus.text, bus)
            openOriginal(rain.text, rain)
            clickPostNode("關閉")
            postNode("記錄今日分享")
        }
    }

    private suspend fun assertToday(tracking: PostTrackingStore, expected: List<SocialPost>, name: String) {
        val records = tracking.posts.first().today.values
        assertEquals(expected.associate { it.sourceUrl to it.text }, records.associate { it.link.sourceUrl to it.excerpt })
        val wanted = records.map { it.link.title } + "今日摘要"
        var visible = emptyList<String>()
        val ready = withTimeoutOrNull(10_000) {
            do {
                instrumentation.runOnMainSync {
                    visible = visiblePostNodes().flatMap { node ->
                        node.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text }
                    }
                }
                if (!visible.containsAll(wanted)) delay(100)
            } while (!visible.containsAll(wanted))
            true
        }
        captureCollection(name)
        instrumentation.sendStatus(0, Bundle().apply {
            putString("stream", "\n$name persisted=${records.size} visible=${visible.intersect(wanted.toSet())}\n")
        })
        check(ready == true) { "Missing visible rows: ${wanted - visible.toSet()}" }
        wanted.forEach { postNode(it) }
    }

    private suspend fun enableProfile() {
        context.appContainer.settingsRepository.update { it.copy(apiProfiles = it.apiProfiles + profile, postAi = config) }
    }

    private fun labels() = buildList<String> {
        fun visit(node: AccessibilityNodeInfo) {
            node.text?.let { add(it.toString()) }
            node.contentDescription?.let { add(it.toString()) }
            repeat(node.childCount) { node.getChild(it)?.let(::visit) }
        }
        visit(checkNotNull(instrumentation.uiAutomation.rootInActiveWindow))
    }

    private suspend fun openOriginal(label: String, post: SocialPost) {
        clickPostNode(label)
        assertEquals(post.sourceUrl, withTimeout(5_000) { opened.receive() })
        instrumentation.waitForIdleSync()
    }

    private suspend fun withToday(generate: suspend (String) -> String, test: suspend (PostTrackingStore) -> Unit) {
        assumeTrue(InstrumentationRegistry.getArguments().getString("disposablePostFixture") == "true")
        val settings = context.appContainer.settingsRepository
        val original = settings.settings.first()
        check(original.postProfile == null)
        val archives = context.appContainer.postArchives
        val backup = archives.save(train, "私人備註")
        val locations = listOf(train.sourceUrl to ArchiveLocation.Managed(backup.id))
        val scope = CoroutineScope(Dispatchers.IO)
        val file = File(context.cacheDir, "digest-${UUID.randomUUID()}.preferences_pb")
        val monitor = object : Instrumentation.ActivityMonitor() {
            override fun onStartActivity(intent: Intent): Instrumentation.ActivityResult? {
                if (intent.action != Intent.ACTION_VIEW) return null
                opened.trySend(intent.dataString)
                return Instrumentation.ActivityResult(Activity.RESULT_OK, null)
            }
        }
        instrumentation.addMonitor(monitor)
        try {
            val storage = PreferenceDataStoreFactory.create(scope = scope) { file }
            val yesterday = noon.minusDays(1)
            val previous = PostTrackingStore(storage) { yesterday }
            previous.setEnabled(true)
            previous.recordShare(SocialPost("https://x.com/i/status/100", "昨天"), "X", yesterday.toInstant().toEpochMilli())
            val tracking = PostTrackingStore(storage) { noon }
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                scenario.onActivity { activity ->
                    activity.setContent {
                        MediaDlerTheme {
                            Surface(Modifier.safeDrawingPadding()) {
                                TrackedPostList(PostList.TODAY, tracking, locations) { selected, ai, input, instructions ->
                                    assertEquals(profile, selected)
                                    assertEquals(config, ai)
                                    val excluded = listOf(profile.apiKey, "fixture-session", "私人備註", "@車站", "昨天", "https://")
                                    check(excluded.none { it in input || it in instructions })
                                    generate(input)
                                }
                            }
                        }
                    }
                }
                test(tracking)
            }
        } finally {
            instrumentation.removeMonitor(monitor)
            scope.coroutineContext.job.cancelAndJoin()
            file.delete()
            settings.update { it.copy(apiProfiles = original.apiProfiles, postAi = original.postAi) }
            check(archives.delete(backup.id))
        }
    }
}
