package com.changyow.mediadler.data.catalog

import com.changyow.mediadler.core.extract.SeriesSearchRequest
import com.changyow.mediadler.core.extract.SeriesSite
import com.changyow.mediadler.core.extract.SpecialSources
import com.changyow.mediadler.core.model.SearchCursor
import com.changyow.mediadler.core.model.SearchFailure
import com.changyow.mediadler.core.model.SearchPage
import com.changyow.mediadler.core.repo.SeriesSearch
import com.changyow.mediadler.data.web.SitePageClient
import com.changyow.mediadler.data.web.siteRequest
import java.io.IOException
import kotlinx.coroutines.CancellationException

class SiteSeriesSearch(private val client: SitePageClient) : SeriesSearch {
    override suspend fun search(site: SeriesSite, keyword: String, next: SearchCursor?): Result<SearchPage> = siteRequest {
        val request = SeriesSearchRequest(site, keyword, next)
        val page = try {
            client.read(request.url, site.displayName, SpecialSources.USER_AGENT, request::matches)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: IOException) {
            throw SearchFailure(SearchFailure.Reason.NETWORK, error)
        } catch (error: IllegalStateException) {
            val reason = when (error) {
                is SitePageClient.VerificationRequired -> SearchFailure.Reason.VERIFICATION
                is SitePageClient.HttpError -> SearchFailure.Reason.HTTP
                else -> SearchFailure.Reason.STRUCTURE
            }
            throw SearchFailure(reason, error)
        }
        request.parse(page.html, page.url)
    }
}
