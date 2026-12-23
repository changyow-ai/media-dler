package com.changyow.mediadler.ui.series

import androidx.lifecycle.SavedStateHandle
import com.changyow.mediadler.core.extract.SiteId
import com.changyow.mediadler.core.model.AdRemovalPolicy
import com.changyow.mediadler.core.model.AppSettings
import com.changyow.mediadler.core.model.CatalogEpisode
import com.changyow.mediadler.core.model.EmbeddedEpisodeId
import com.changyow.mediadler.core.model.EpisodePage
import com.changyow.mediadler.core.model.FormatSelection
import com.changyow.mediadler.core.model.PlaybackLine
import com.changyow.mediadler.core.model.QueuedDownload
import com.changyow.mediadler.core.model.QueuedSpec
import com.changyow.mediadler.core.model.SeriesCatalog
import com.changyow.mediadler.core.model.SourceKind
import com.changyow.mediadler.core.model.VideoQuality
import com.changyow.mediadler.core.repo.DownloadQueueStore
import com.changyow.mediadler.core.repo.SeriesCatalogExtractor
import com.changyow.mediadler.core.repo.SettingsRepository
import com.changyow.mediadler.download.DownloadQueue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class SeriesPickerViewModelTest {
    @get:Rule val temporary = TemporaryFolder()
    @Before fun mainDispatcher() { Dispatchers.setMain(UnconfinedTestDispatcher()) }
    @After fun resetDispatcher() { Dispatchers.resetMain() }
    private fun episode(line: Int, number: Int) = CatalogEpisode("第${number}集", EpisodePage(
        "https://play.8maple.st/play/series-$line-$number.html", SourceKind.EIGHT_MAPLE,
        title = "劇名 第${number}集", episodeNumber = number), number)
    private val a = PlaybackLine("A", "速通線路", 0, listOf(episode(1, 10), episode(1, 2), episode(1, 1)))
    private val b = PlaybackLine("B", "愛看線路", 1, listOf(episode(2, 1), episode(2, 2)))
    private val catalog = SeriesCatalog("share", "https://8maple.st/video/show.html", SourceKind.EIGHT_MAPLE,
        "劇名", null, listOf(a, b))
    private val settings = object : SettingsRepository {
        override val settings = MutableStateFlow(AppSettings(defaultVideoQuality = VideoQuality.P720))
        override suspend fun update(transform: (AppSettings) -> AppSettings) { settings.value = transform(settings.value) }
    }

    @Test fun catalogNeverAutoqueuesAndSwipingPreservesAUntilSelectingB() = runBlocking {
        val store = Store()
        val queue = queue(store)
        var calls = 0
        val model = model(queue, extractor = { calls++; Result.success(catalog) })
        ready(model)
        assertTrue(queue.tasks.value.isEmpty())
        assertEquals(1, calls)
        model.toggleEpisode(a.id, a.episodes[0].page.playbackUrl)
        model.toggleEpisode(a.id, a.episodes[1].page.playbackUrl)
        model.showLine(b.id)
        val swiped = ready(model)
        assertEquals(b.id, swiped.visibleLineId)
        assertEquals(a.id, swiped.selection.lineId)
        assertEquals(2, swiped.selection.keys.size)
        model.clearLine(b.id)
        assertEquals(swiped.selection, ready(model).selection)
        model.toggleEpisode(b.id, b.episodes[0].page.playbackUrl)
        assertEquals(setOf(b.episodes[0].page.playbackUrl), ready(model).selection.keys)
        assertEquals(b.id, ready(model).selection.lineId)
        assertTrue(queue.tasks.value.isEmpty())
    }

    @Test fun submitCommitsOneNaturallyOrderedUnresolvedBatchWithActualLineAndQuality() = runBlocking {
        val store = Store()
        val queue = queue(store)
        val handle = SavedStateHandle()
        val model = model(queue, handle)
        assertFalse(ready(model).splitVideo)
        model.chooseSplitVideo(true)
        val before = store.calls
        a.episodes.forEach { model.toggleEpisode(a.id, it.page.playbackUrl) }
        settings.update { it.copy(weightedAdAnalysisEnabled = true) }
        model.submit()
        assertEquals(3, submitted(model).count)
        model.submit()
        assertEquals(before + 1, store.calls)
        val specs = store.records.map { assertIs<QueuedSpec.Page>(it.spec) }
        assertEquals(listOf(1, 2, 10), specs.map { it.page.episodeNumber })
        assertTrue(specs.all { it.page.lineId == a.id && it.page.lineName == a.name && it.page.catalogUrl == catalog.pageUrl })
        assertTrue(specs.all { it.selection == FormatSelection.CappedVideo(720) })
        assertTrue(specs.all { it.splitVideo })
        assertTrue(store.records.all { it.resolvedRequest == null })
        assertTrue(store.records.all { it.adRemovalPolicy == AdRemovalPolicy.WEIGHTED })
        assertTrue(handle.get<ArrayList<String>>("series.selectedUrls").isNullOrEmpty())
    }

    @Test fun emptyAndInFlightRepeatedSubmitAreGuardedAndExistingQueueIsUntouchedByPickerEdits() = runBlocking {
        val store = Store()
        val queue = queue(store)
        queue.submitPages(listOf(b.episodes[1].page), FormatSelection.BestVideo)
        val original = store.records.single()
        val model = model(queue)
        ready(model)
        val before = store.calls
        model.submit()
        assertEquals(before, store.calls)
        model.selectAll(a.id)
        assertEquals(original, store.records.single())
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        store.entered = entered
        store.release = release
        try {
            model.submit()
            assertTrue(withContext(Dispatchers.IO) { entered.await(5, TimeUnit.SECONDS) })
            assertTrue(ready(model).submitting)
            model.submit()
            model.selectAll(b.id)
            assertEquals(a.id, ready(model).selection.lineId)
            assertEquals(before + 1, store.calls)
        } finally { release.countDown() }
        submitted(model)
        assertEquals(original, store.records.first())
        assertEquals(4, store.records.size)
    }

    @Test fun queueFailureKeepsSelectionAndQualityForRetryThenClearsOnlyAfterSuccess() = runBlocking {
        val store = Store()
        val queue = queue(store)
        val model = model(queue)
        ready(model)
        model.selectAll(a.id)
        model.chooseQuality(VideoQuality.P1080)
        store.fail = true
        model.submit()
        val failed = withTimeout(5_000) { model.state.first {
            it is SeriesPickerViewModel.UiState.Ready && it.submitError != null
        } } as SeriesPickerViewModel.UiState.Ready
        assertFalse(failed.submitting)
        assertEquals(a.id, failed.selection.lineId)
        assertEquals(3, failed.selection.keys.size)
        assertEquals(VideoQuality.P1080, failed.quality)
        assertTrue(store.records.isEmpty())
        store.fail = false
        model.submit()
        assertEquals(3, submitted(model).count)
    }

    @Test fun savedSelectionVisibleLineAndQualityRestoreAndRemovedChoicesAreDropped() = runBlocking {
        val queue = queue(Store())
        val handle = SavedStateHandle()
        val original = model(queue, handle)
        ready(original)
        original.toggleEpisode(a.id, a.episodes[0].page.playbackUrl)
        original.toggleEpisode(a.id, a.episodes[1].page.playbackUrl)
        original.showLine(b.id)
        original.chooseQuality(VideoQuality.P480)
        val restored = ready(model(queue, handle))
        assertEquals(b.id, restored.visibleLineId)
        assertEquals(a.id, restored.selection.lineId)
        assertEquals(2, restored.selection.keys.size)
        assertEquals(VideoQuality.P480, restored.quality)
        val changed = catalog.copy(lines = listOf(a.copy(episodes = a.episodes.drop(1))))
        val refreshed = ready(model(queue, handle) { Result.success(changed) })
        assertEquals(a.id, refreshed.visibleLineId)
        assertEquals(setOf(a.episodes[1].page.playbackUrl), refreshed.selection.keys)
    }

    @Test fun sharedPageChoicesSurviveLineAndEpisodeReorderingButNeverMoveToAReplacementWork() = runBlocking {
        val url = "https://www.mvffm.net/drama/123/"
        fun catalogFor(work: String, reversed: Boolean): SeriesCatalog {
            val lines = listOf("推薦3", "推薦9").mapIndexed { index, name ->
                val episodes = listOf("01", "02", "03").mapIndexed { order, label ->
                    CatalogEpisode(label, EpisodePage(url, SourceKind.MOVIEFFM, catalogUrl = url, lineId = name,
                        episodeNumber = label.toInt(), embedded = EmbeddedEpisodeId(SiteId.MOVIEFFM, work, name, label)), order)
                }
                PlaybackLine(name, name, index, if (reversed) episodes.reversed() else episodes)
            }
            return SeriesCatalog(url, url, SourceKind.MOVIEFFM, "測試", null, if (reversed) lines.reversed() else lines)
        }
        val store = Store()
        val queue = queue(store)
        val handle = SavedStateHandle()
        val first = model(queue, handle) { Result.success(catalogFor("123", false)) }
        val line = ready(first).catalog.lines.first()
        for (episode in line.episodes.take(2)) first.toggleEpisode(line.id, episode.page.selectionKey)
        first.showLine("推薦9")
        first.chooseQuality(VideoQuality.P480)
        val second = model(queue, handle) { Result.success(catalogFor("123", true)) }
        val restored = ready(second)
        assertEquals("推薦9", restored.visibleLineId)
        assertEquals("推薦3", restored.selection.lineId)
        assertEquals(2, restored.selection.keys.size)
        assertEquals(VideoQuality.P480, restored.quality)
        val replacement = model(queue, handle) { Result.success(catalogFor("456", true)) }
        val changed = ready(replacement)
        assertTrue(changed.selection.keys.isEmpty())
        assertTrue(changed.submitError.orEmpty().contains("重新選擇"))
        second.submit()
        assertEquals(2, submitted(second).count)
        assertEquals(listOf("01", "02"), store.records.map { (it.spec as QueuedSpec.Page).page.embedded?.episodeId })
    }

    @Test fun retryAfterMissingLinesOrEpisodesRestoresChoicesOnlyWhenSelectable() = runBlocking {
        val store = Store()
        val queue = queue(store)
        val handle = SavedStateHandle()
        val original = model(queue, handle)
        ready(original)
        original.selectAll(a.id)
        original.chooseQuality(VideoQuality.P480)
        val responses = listOf(
            Result.failure(IllegalStateException("讀取失敗")),
            Result.success(catalog.copy(lines = emptyList())),
            Result.success(catalog.copy(lines = catalog.lines.map { it.copy(episodes = emptyList()) })),
            Result.success(catalog),
        ).iterator()
        val model = model(queue, handle) { responses.next() }
        val before = store.calls
        repeat(3) {
            val state = withTimeout(5_000) { model.state.first { it !is SeriesPickerViewModel.UiState.Loading } }
            assertIs<SeriesPickerViewModel.UiState.Error>(state)
            model.submit()
            assertEquals(before, store.calls)
            model.retry()
        }
        val restored = ready(model)
        assertEquals(a.episodes.map { it.page.playbackUrl }.toSet(), restored.selection.keys)
        assertEquals(VideoQuality.P480, restored.quality)
        assertTrue(store.records.isEmpty())
    }

    private fun queue(store: Store) = DownloadQueue(store, temporary.newFolder())
    private fun model(queue: DownloadQueue, handle: SavedStateHandle = SavedStateHandle(),
        extractor: suspend () -> Result<SeriesCatalog> = { Result.success(catalog) }) =
        SeriesPickerViewModel(catalog.pageUrl, object : SeriesCatalogExtractor {
            override suspend fun extractCatalog(url: String) = extractor()
        }, settings, queue, handle)
    private suspend fun ready(model: SeriesPickerViewModel) = withTimeout(5_000) {
        model.state.first { it is SeriesPickerViewModel.UiState.Ready } as SeriesPickerViewModel.UiState.Ready
    }
    private suspend fun submitted(model: SeriesPickerViewModel) = withTimeout(5_000) {
        model.state.first { it is SeriesPickerViewModel.UiState.Submitted } as SeriesPickerViewModel.UiState.Submitted
    }
    private class Store : DownloadQueueStore {
        @Volatile var records = emptyList<QueuedDownload>()
        @Volatile var calls = 0
        @Volatile var fail = false
        var entered: CountDownLatch? = null
        var release: CountDownLatch? = null
        override fun read() = records
        override fun transact(change: (List<QueuedDownload>) -> List<QueuedDownload>): List<QueuedDownload> {
            calls++
            entered?.countDown()
            check(release?.await(5, TimeUnit.SECONDS) != false) { "測試提交未釋放" }
            if (fail) error("無法保存任務")
            records = change(records)
            return records
        }
    }
}
