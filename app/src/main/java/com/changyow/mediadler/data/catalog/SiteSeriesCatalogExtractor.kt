package com.changyow.mediadler.data.catalog

import com.changyow.mediadler.core.extract.MacCmsMediaParser
import com.changyow.mediadler.core.extract.SeriesCatalogParser
import com.changyow.mediadler.core.extract.SpecialSources
import com.changyow.mediadler.core.model.SeriesCatalog
import com.changyow.mediadler.core.repo.SeriesCatalogExtractor
import com.changyow.mediadler.data.web.SitePageClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** A catalog request reads one homepage only, never any of its episode players. */
class SiteSeriesCatalogExtractor(private val client: SitePageClient = SitePageClient()) : SeriesCatalogExtractor {
    override suspend fun extractCatalog(url: String): Result<SeriesCatalog> = withContext(Dispatchers.IO) {
        try {
            val (site, id) = SpecialSources.catalogPageOrNull(url)
                ?: error("請分享 Gimy、8maple 或奈飛工廠的影片首頁網址")
            val page = client.read(url, site.kind.displayName, MacCmsMediaParser.USER_AGENT,
                allowed = { site.allowsRedirect(id, site.catalogId(it)) })
            Result.success(SeriesCatalogParser.parse(page.html, page.url, url))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Result.failure(error)
        }
    }
}
