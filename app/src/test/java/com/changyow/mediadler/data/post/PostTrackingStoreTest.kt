package com.changyow.mediadler.data.post

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import java.io.File
import java.time.ZonedDateTime
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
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
        assertEquals(sent + 86_400_000L, before.later.getValue(before.today.keys.single()).expiresAt)
        assertTrue(midnight.today.isEmpty())
        assertEquals(before.later, midnight.later)
        assertEquals(other.sourceUrl, firstExpiry.later.values.single().link.sourceUrl)
        assertTrue(lastExpiry.later.isEmpty())
        assertEquals(604_800_000L, testScheduler.currentTime)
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
