package com.changyow.mediadler.ui.search

import androidx.compose.foundation.lazy.LazyListState
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.changyow.mediadler.core.extract.SeriesSite
import com.changyow.mediadler.core.extract.SiteId
import com.changyow.mediadler.core.extract.SpecialSources
import com.changyow.mediadler.core.model.SearchFailure
import com.changyow.mediadler.core.model.SearchPage
import com.changyow.mediadler.core.repo.SeriesSearch
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

internal class SeriesSearchViewModel(private val search: SeriesSearch) : ViewModel() {
    data class UiState(
        val input: String = "",
        val site: SeriesSite = SpecialSources.searchableSites.first(),
        val results: Results? = null,
        val loading: Boolean = false,
    )

    data class Results(
        val page: SearchPage? = null,
        val error: SearchFailure.Reason? = null,
        val scroll: LazyListState = LazyListState(),
    )

    private val current = MutableStateFlow(UiState())
    val state = current.asStateFlow()
    private var keyword = ""
    private val cache = mutableMapOf<SiteId, Results>()
    private var request: Job? = null

    fun edit(input: String) {
        if (input == current.value.input) return
        request?.cancel()
        if (input.isBlank()) {
            keyword = ""
            cache.clear()
        }
        current.value = UiState(input, current.value.site)
    }

    fun selectSite(site: SeriesSite) {
        if (site != current.value.site) start(site, refresh = false)
    }

    fun submit() = start(current.value.site, refresh = true)

    private fun start(site: SeriesSite, refresh: Boolean) {
        request?.cancel()
        val input = current.value.input
        val term = input.trim()
        if (term != keyword) {
            keyword = term
            cache.clear()
        }
        if (refresh) cache.remove(site.id)
        val cached = cache[site.id]
        current.value = UiState(input, site, cached)
        if (term.isNotEmpty() && cached == null) load(Results())
    }

    fun loadMoreOrRetry() {
        val state = current.value
        val results = state.results ?: return
        if (state.loading || (results.error == null && results.page?.next == null)) return
        load(results.copy(error = null))
    }

    private fun load(previous: Results) {
        val loading = current.value.copy(results = previous, loading = true)
        current.value = loading
        request = viewModelScope.launch {
            val response = search.search(loading.site, keyword, previous.page?.next)
            ensureActive()
            val result = response.fold(
                onSuccess = { page ->
                    val first = previous.page
                    val combined = if (first == null) page else page.copy(
                        items = (first.items + page.items).distinctBy { it.id },
                        total = page.total ?: first.total,
                    )
                    previous.copy(page = combined)
                },
                onFailure = { error ->
                    if (error !is SearchFailure) throw error
                    previous.copy(error = error.reason)
                },
            )
            cache[loading.site.id] = result
            current.value = loading.copy(results = result, loading = false)
        }
    }
}
