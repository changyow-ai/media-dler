package com.changyow.mediadler.core.extract

import com.changyow.mediadler.core.model.EpisodePage

/** Explicit product scope; arbitrary media CDNs never become special sources. */
object SpecialSources {
    val sites = listOf(EightMapleUrl, GimyUrl, NaiflyUrl)

    data class CatalogPage(val site: SeriesSite, val id: String)

    fun catalogPageOrNull(url: String): CatalogPage? = sites.firstNotNullOfOrNull { site ->
        site.catalogId(url)?.let { CatalogPage(site, it) }
    }

    fun episodePageOrNull(url: String): EpisodePage? = sites.firstNotNullOfOrNull { it.episodePageOrNull(url) }
}
