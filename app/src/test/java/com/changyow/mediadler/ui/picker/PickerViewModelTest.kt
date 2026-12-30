package com.changyow.mediadler.ui.picker

import com.changyow.mediadler.core.model.AppSettings
import com.changyow.mediadler.core.model.DownloadRequest
import com.changyow.mediadler.core.model.FormatSelection
import com.changyow.mediadler.core.model.MediaItem
import com.changyow.mediadler.core.model.QueuedDownload
import com.changyow.mediadler.core.model.QueuedSpec
import com.changyow.mediadler.core.model.ShareMode
import com.changyow.mediadler.core.repo.DownloadQueueStore
import com.changyow.mediadler.core.repo.MediaExtractor
import com.changyow.mediadler.core.repo.SettingsRepository
import com.changyow.mediadler.data.web.SitePageClient
import com.changyow.mediadler.download.DownloadQueue
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class PickerViewModelTest {
    @get:Rule val temporary = TemporaryFolder()
    @Before fun mainDispatcher() { Dispatchers.setMain(UnconfinedTestDispatcher()) }
    @After fun resetDispatcher() { Dispatchers.resetMain() }
    private val items = listOf("A", "B").map { MediaItem("https://example.com/$it", null, it, it, null, null, false, emptyList()) }

    @Test fun stalledSourceTimesOutAndALateResultDoesNotReplaceTheRetry() = runTest {
        val queue = DownloadQueue(Store(), temporary.newFolder())
        val stalled = CompletableDeferred<List<MediaItem>>()
        val extractor = object : MediaExtractor {
            var first = true
            override suspend fun extract(url: String): Result<List<MediaItem>> {
                if (first) {
                    first = false
                    return Result.success(withContext(NonCancellable) { stalled.await() })
                }
                delay(20_000)
                return Result.success(items)
            }
        }
        val vm = PickerViewModel("https://example.com/media", extractor, settings(ShareMode.ASK), queue)
        advanceTimeBy(90_000)
        runCurrent()
        assertIs<PickerViewModel.UiState.Error>(vm.state.value)
        vm.retry()
        advanceTimeBy(15_000)
        assertIs<PickerViewModel.UiState.Resolving>(vm.state.value)
        advanceTimeBy(5_000)
        runCurrent()
        assertEquals(items, assertIs<PickerViewModel.UiState.Picker>(vm.state.value).items)
        stalled.complete(emptyList())
        runCurrent()
        assertEquals(items, assertIs<PickerViewModel.UiState.Picker>(vm.state.value).items)
        assertTrue(queue.tasks.value.isEmpty())
    }

    @Test fun oneTapCommitsTheWholeBatchBeforeReportingSubmitted() = runBlocking {
        val store = Store()
        val queue = DownloadQueue(store, File(temporary.newFolder(), "work"))
        val initialTransactions = store.transactions
        val commit = CountDownLatch(1)
        store.commit = commit
        val vm = model(queue, ShareMode.ONE_TAP)
        assertEquals(PickerViewModel.UiState.Queuing, vm.state.value)
        commit.countDown()
        assertEquals(PickerViewModel.UiState.Submitted(2), withTimeout(5_000) { vm.state.first { it is PickerViewModel.UiState.Submitted } })
        assertEquals(initialTransactions + 1, store.transactions)
        assertEquals(listOf("A", "B"), queue.tasks.value.map { it.title })
    }

    @Test fun oneTapCommitFailureIsVisibleWithoutSavingAPartialBatch() = runBlocking {
        val store = Store()
        val queue = DownloadQueue(store, temporary.newFolder())
        store.fail = true
        val vm = model(queue, ShareMode.ONE_TAP)
        val error = withTimeout(5_000) { vm.state.first { it is PickerViewModel.UiState.Error } }
        assertEquals("無法保存任務", assertIs<PickerViewModel.UiState.Error>(error).message)
        assertTrue(queue.tasks.value.isEmpty())
        assertTrue(store.records.isEmpty())
    }

    @Test fun manualSubmissionCommitFailureUsesTheSameVisibleError() = runBlocking {
        val store = Store()
        val queue = DownloadQueue(store, temporary.newFolder())
        val vm = model(queue, ShareMode.ASK)
        withTimeout(5_000) { vm.state.first { it is PickerViewModel.UiState.Picker } }
        store.fail = true
        vm.submit(items.map { DownloadRequest(it, FormatSelection.BestVideo) })
        assertIs<PickerViewModel.UiState.Error>(withTimeout(5_000) { vm.state.first { it is PickerViewModel.UiState.Error } })
        assertTrue(store.records.isEmpty())
        assertTrue(queue.tasks.value.isEmpty())
    }

    @Test fun specialEpisodeLandsUnresolvedWithoutCallingTheExtractor() = runBlocking {
        val store = Store()
        val queue = DownloadQueue(store, temporary.newFolder())
        val page = "https://play.8maple.st/play/test-2-4.html"
        val commit = CountDownLatch(1)
        store.commit = commit
        val vm = PickerViewModel(page, object : MediaExtractor {
            override suspend fun extract(url: String): Result<List<MediaItem>> = error("入列時不能解析串流")
        }, settings(ShareMode.ASK), queue)
        assertEquals(PickerViewModel.UiState.Queuing, vm.state.value)
        commit.countDown()
        assertEquals(PickerViewModel.UiState.Submitted(1), withTimeout(5_000) { vm.state.first { it is PickerViewModel.UiState.Submitted } })
        assertEquals(page, assertIs<QueuedSpec.Page>(store.records.single().spec).page.playbackUrl)
        assertEquals(null, store.records.single().resolvedRequest)
    }

    @Test fun oneTapDefersPlaybackAndManualVerificationPreservesTheSharedLink() = runBlocking {
        val url = "https://jable.tv/videos/demo-123/?shared=1"
        val queue = DownloadQueue(Store(), temporary.newFolder())
        val blocked = object : MediaExtractor {
            override suspend fun extract(url: String) = Result.failure<List<MediaItem>>(SitePageClient.VerificationRequired())
        }
        val settings = settings(ShareMode.ONE_TAP)
        val quick = PickerViewModel(url, blocked, settings, queue)
        withTimeout(5_000) { quick.state.first { it is PickerViewModel.UiState.Submitted } }
        val first = checkNotNull(queue.claimNext())
        assertEquals(url, assertIs<QueuedSpec.Playback>(first.spec).url)
        assertEquals(null, first.resolvedRequest)
        queue.fail(first, "expired")

        val manual = PickerViewModel(url, blocked, settings, queue, forcePicker = true)
        val challenge = assertIs<PickerViewModel.UiState.Verification>(manual.state.value)
        val item = challenge.page.parse("<script>var hlsUrl='https://cdn.example/new.m3u8'</script>")
        manual.verified(item)
        val picked = assertIs<PickerViewModel.UiState.Picker>(manual.state.value).items.single()
        assertEquals(url, picked.source.originalUrl)
        assertEquals(challenge.page.url, picked.source.pageUrl)
        assertEquals(item.sourceUrl, picked.sourceUrl)
    }

    private fun model(queue: DownloadQueue, mode: ShareMode) = PickerViewModel("https://example.com/post", object : MediaExtractor {
        override suspend fun extract(url: String) = Result.success(items)
    }, settings(mode), queue)

    private fun settings(mode: ShareMode) = object : SettingsRepository {
        override val settings = MutableStateFlow(AppSettings(shareMode = mode))
        override suspend fun update(transform: (AppSettings) -> AppSettings) { settings.value = transform(settings.value) }
    }

    private class Store : DownloadQueueStore {
        var records = emptyList<QueuedDownload>()
        var transactions = 0
        var fail = false
        var commit: CountDownLatch? = null
        override fun read() = records
        override fun transact(change: (List<QueuedDownload>) -> List<QueuedDownload>): List<QueuedDownload> {
            val updated = change(records)
            commit?.let { check(it.await(5, TimeUnit.SECONDS)) }
            if (fail) error("無法保存任務")
            transactions++
            records = updated
            return records
        }
    }
}
