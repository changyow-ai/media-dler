package com.changyow.mediadler.data.post

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import java.io.File
import java.time.ZonedDateTime
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.runCurrent
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

@OptIn(ExperimentalCoroutinesApi::class)
class PostTrackingStoreTest {
    @get:Rule val folder = TemporaryFolder()

    private val start = ZonedDateTime.parse("2026-12-21T23:59:59+08:00[Asia/Taipei]")
    private val post = SocialPost("https://www.threads.com/@user/post/abc", "故事")
    private val alias = post.copy(sourceUrl = "https://threads.net/@user/post/abc/?ref=x")
    private val other = SocialPost("https://x.com/xyz/status/123", "第二篇")

    private fun TestScope.store() = PostTrackingStore(
        PreferenceDataStoreFactory.create(scope = backgroundScope) { File(folder.root, "lists.preferences_pb") },
    ) { start.plusNanos(testScheduler.currentTime * 1_000_000) }

    @Test fun midnightRemovesOnlyTodaysSharesAndExpirationHonorsTheFullDuration() = runTest {
        val tracking = store()
        val sent = start.toInstant().toEpochMilli()
        tracking.setEnabled(true)
        tracking.recordShare(post, "Threads", sent)
        tracking.recordShare(alias, "Threads", sent)
        tracking.save(alias, "Threads", PostLifetime.DAY)
        tracking.save(other, "X", PostLifetime.WEEK)
        val (before, midnight, firstExpiry, lastExpiry) = tracking.posts.take(4).toList()
        assertEquals(post.sourceUrl, before.today.values.single().link.sourceUrl)
        assertEquals("故事", before.today.values.single().excerpt)
        assertEquals(sent + 86_400_000L, before.later.getValue(before.today.keys.single()).expiresAt)
        assertTrue(midnight.today.isEmpty())
        assertEquals(before.later, midnight.later)
        assertEquals(other.sourceUrl, firstExpiry.later.values.single().link.sourceUrl)
        assertTrue(lastExpiry.later.isEmpty())
        assertEquals(604_800_000L, testScheduler.currentTime)
    }

    @Test fun aLateResultCannotSupplyYesterdayTextToTodaysMediaOnlyShare() = runTest {
        val tracking = store()
        val sent = start.toInstant().toEpochMilli()
        tracking.setEnabled(true)
        advanceTimeBy(1_000L)
        tracking.recordShare(post.copy(text = ""), "Threads", sent + 1_000L)
        tracking.recordShare(alias.copy(text = "昨天"), "Threads", sent)
        assertEquals("", tracking.posts.first().today.values.single().excerpt)
        advanceTimeBy(1L)
        tracking.recordShare(alias.copy(text = "今天"), "Threads", sent + 1_001L)
        val share = tracking.posts.first().today.values.single()
        assertEquals("今天", share.excerpt)
        assertEquals(post.sourceUrl, share.link.sourceUrl)
    }

    @Test fun applicationCollectionPrunesExcerptsWithoutOpeningTheTodayList() = runTest {
        val storage = PreferenceDataStoreFactory.create(scope = backgroundScope) { File(folder.root, "active.preferences_pb") }
        val tracking = PostTrackingStore(storage) { start.plusNanos(testScheduler.currentTime * 1_000_000) }
        val key = stringPreferencesKey("posts")
        tracking.posts.launchIn(backgroundScope)
        tracking.setEnabled(true)
        tracking.recordShare(post, "Threads", start.toInstant().toEpochMilli())
        assertTrue("故事" in storage.data.first()[key].orEmpty())
        advanceTimeBy(1_000)
        runCurrent()
        assertTrue("故事" !in storage.data.first()[key].orEmpty())
    }

    @Test fun onlyReadableTextIsKeptForTheDigestAndTurningTrackingOffPurgesIt() = runTest {
        val storage = PreferenceDataStoreFactory.create(scope = backgroundScope) { File(folder.root, "tracking.preferences_pb") }
        val tracking = PostTrackingStore(storage) { start }
        val sent = start.toInstant().toEpochMilli()
        val token = "private-marker"
        val media = PostMedia("https://example.test/$token", PostMediaKind.IMAGE, mapOf("Cookie" to token))
        val article = PostArticle("https://x.com/i/article/301", "週末活動", listOf(
            PostArticleBlock.Media(media.url),
            PostArticleBlock.Text("**賞花** [會場](https://example.test/$token)"),
        ))
        tracking.setEnabled(true)
        tracking.recordShare(other.copy(text = "交通 https://example.test/?auth=$token",
            author = "私人作者", media = listOf(media), article = article), "X", sent)
        assertEquals("交通\n週末活動\n賞花 會場", tracking.posts.first().today.values.single().excerpt)
        tracking.setEnabled(false)
        assertTrue(tracking.posts.first().today.isEmpty())
        val raw = storage.data.first()[stringPreferencesKey("posts")].orEmpty()
        assertTrue("賞花" !in raw && token !in raw)
    }

    @Test fun olderRowsRemainLinksWithoutSendingTheirDisplayTitleAsContent() = runTest {
        val storage = PreferenceDataStoreFactory.create(scope = backgroundScope) { File(folder.root, "legacy.preferences_pb") }
        val tracking = PostTrackingStore(storage) { start }
        val sent = start.toInstant().toEpochMilli()
        val link = PostLink(post.sourceUrl, "Threads", "只有舊版標題")
        val legacy = Json.encodeToString(PostTracking(sent, mapOf(postSourceKey(post.sourceUrl) to SharedPost(link, sent))))
        assertTrue("excerpt" !in legacy)
        storage.edit { it[stringPreferencesKey("posts")] = legacy }
        val restored = tracking.posts.first().today.values.single()
        assertEquals(link, restored.link)
        assertEquals("", restored.excerpt)
        tracking.recordShare(alias.copy(text = "文".repeat(1199) + "🌷"), "Threads", sent)
        val refreshed = tracking.posts.first().today.values.single()
        assertEquals("文".repeat(1199), refreshed.excerpt)
    }

    @Test fun disabledSharingAndLateResultsDoNotLeakAcrossDaysOrChangeTemporarySaves() = runTest {
        val tracking = store()
        val sent = start.toInstant().toEpochMilli()
        tracking.recordShare(post, "Threads", sent)
        assertNull(tracking.posts.first().enabledSince)
        advanceTimeBy(100)
        tracking.setEnabled(true)
        tracking.recordShare(post, "Threads", sent)
        assertTrue(tracking.posts.first().today.isEmpty())
        advanceTimeBy(900)
        tracking.recordShare(post, "Threads", sent + 500)
        tracking.recordShare(other, "X", sent + 1_000)
        assertEquals(other.sourceUrl, tracking.posts.first().today.values.single().link.sourceUrl)
        tracking.save(other, "X", PostLifetime.DAY)
        tracking.setEnabled(false)
        val disabled = tracking.posts.first()
        assertTrue(disabled.today.isEmpty())
        assertEquals(other.sourceUrl, disabled.later.values.single().link.sourceUrl)
    }

    @Test fun renewalReplacesOneSourceAndResumingAtTheExactDeadlinePrunesExpiredRows() = runTest {
        val tracking = store()
        tracking.save(post, "Threads", PostLifetime.WEEK)
        advanceTimeBy(2_000)
        tracking.save(alias, "Threads", PostLifetime.THREE_DAYS)
        assertEquals(start.toInstant().toEpochMilli() + 2_000L + 259_200_000L, tracking.posts.first().later.values.single().expiresAt)
        advanceTimeBy(259_199_999L)
        assertEquals(1, tracking.posts.first().later.size)
        advanceTimeBy(1L)
        assertTrue(tracking.posts.first().later.isEmpty())
    }
}
