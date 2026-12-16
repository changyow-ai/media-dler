package com.changyow.mediadler.ui.search

import com.changyow.mediadler.core.extract.SiteId
import com.changyow.mediadler.core.extract.SpecialSources
import com.changyow.mediadler.core.model.SearchCursor
import com.changyow.mediadler.core.model.SearchFailure
import com.changyow.mediadler.core.model.SearchItem
import com.changyow.mediadler.core.model.SearchPage
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Before
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class SeriesSearchViewModelTest {
    @Before fun mainDispatcher() { Dispatchers.setMain(UnconfinedTestDispatcher()) }
    @After fun resetDispatcher() { Dispatchers.resetMain() }

    private val tv = SpecialSources.searchableSites.first()
    private val dbku = SpecialSources.searchableSites.single { it.id == SiteId.DBKU }
    private val doctor = SearchItem(tv.id, "1", "Doctor", "https://gimytw.cc/voddetail2/1.html")

    @Test fun cancelledRepliesCannotReplaceTheLatestRefreshEvenWithTheSameSiteAndKeyword() {
        val stale = CompletableDeferred<SearchPage>()
        val terms = mutableListOf<String>()
        val model = SeriesSearchViewModel { site, keyword, _ ->
            terms.add(keyword)
            when {
                site == dbku -> Result.failure(SearchFailure(SearchFailure.Reason.VERIFICATION))
                terms.size == 1 -> Result.success(withContext(NonCancellable) { stale.await() })
                else -> Result.success(SearchPage(listOf(doctor)))
            }
        }
        model.edit("  醫生  & 医生 ")
        model.submit()
        assertTrue(model.state.value.loading)
        model.selectSite(dbku)
        assertEquals(SearchFailure.Reason.VERIFICATION, model.state.value.results?.error)
        model.selectSite(tv)
        stale.complete(SearchPage(emptyList()))
        assertFalse(model.state.value.loading)
        assertEquals(listOf(doctor), model.state.value.results?.page?.items)
        model.edit("新")
        assertNull(model.state.value.results)
        model.selectSite(dbku)
        assertEquals(List(3) { "醫生  & 医生" } + "新", terms)
    }

    @Test fun repeatedNextAndRetryKeepFirstOccurrencesAndUseTheOriginalPageCursorAfterSiteSwitches() {
        val next = SearchCursor("https://gimytw.cc/search?q=Doctor&page=2", 2, 24)
        val first = SearchPage(listOf(doctor), next, total = 26)
        val pending = CompletableDeferred<Result<SearchPage>>()
        val sequel = doctor.copy(id = "2", catalogUrl = "https://gimytw.cc/voddetail2/2.html")
        val cursors = mutableListOf<SearchCursor?>()
        val model = SeriesSearchViewModel { site, _, cursor ->
            if (site == dbku) return@SeriesSearchViewModel Result.failure(SearchFailure(SearchFailure.Reason.VERIFICATION))
            cursors.add(cursor)
            when (cursors.size) {
                1 -> Result.success(first)
                2 -> pending.await()
                else -> Result.success(SearchPage(listOf(doctor.copy(title = "重複"), sequel)))
            }
        }
        model.edit("Doctor")
        model.submit()
        val scroll = model.state.value.results!!.scroll
        model.loadMoreOrRetry()
        model.loadMoreOrRetry()
        assertTrue(model.state.value.loading)
        pending.complete(Result.failure(SearchFailure(SearchFailure.Reason.NETWORK)))
        model.selectSite(dbku)
        model.selectSite(tv)
        assertEquals(SearchFailure.Reason.NETWORK, model.state.value.results?.error)
        assertEquals(first, model.state.value.results?.page)
        model.loadMoreOrRetry()
        model.loadMoreOrRetry()
        assertEquals(listOf(null, next, next), cursors)
        val result = model.state.value.results!!
        assertSame(scroll, result.scroll)
        assertNull(result.error)
        assertEquals(SearchPage(listOf(doctor, sequel), total = 26), result.page)
    }
}
