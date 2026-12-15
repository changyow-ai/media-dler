package com.changyow.mediadler.core.repo

import com.changyow.mediadler.core.extract.SeriesSite
import com.changyow.mediadler.core.model.SearchCursor
import com.changyow.mediadler.core.model.SearchPage

fun interface SeriesSearch {
    suspend fun search(site: SeriesSite, keyword: String, next: SearchCursor?): Result<SearchPage>
}
