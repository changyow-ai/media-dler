package com.changyow.mediadler.data.catalog

import com.changyow.mediadler.core.extract.SeriesCatalogParser
import com.changyow.mediadler.core.extract.SitePageException
import com.changyow.mediadler.core.extract.SpecialSources
import com.changyow.mediadler.core.model.SeriesCatalog
import com.changyow.mediadler.core.repo.SeriesCatalogExtractor
import com.changyow.mediadler.data.web.SitePageClient
import com.changyow.mediadler.data.web.siteRequest

class SiteSeriesCatalogExtractor(private val client: SitePageClient) : SeriesCatalogExtractor {
    override suspend fun extractCatalog(url: String): Result<SeriesCatalog> = siteRequest {
        val target = SpecialSources.catalogOrNull(url) ?: throw SitePageException("請分享支援的影片首頁網址")
        val (page, html) = client.readPage(target)
        SeriesCatalogParser.parse(html, page, url)
    }
}
