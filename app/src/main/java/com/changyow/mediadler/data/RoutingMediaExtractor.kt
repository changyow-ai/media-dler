package com.changyow.mediadler.data

import com.changyow.mediadler.core.extract.EpisodeTarget
import com.changyow.mediadler.core.extract.PlaybackPage
import com.changyow.mediadler.core.extract.ShopeeUrl
import com.changyow.mediadler.core.extract.SpecialSources
import com.changyow.mediadler.core.extract.ThreadsUrl
import com.changyow.mediadler.core.model.MediaItem
import com.changyow.mediadler.core.repo.MediaExtractor
import com.changyow.mediadler.data.web.SitePageClient
import com.changyow.mediadler.data.web.siteRequest

class RoutingMediaExtractor(
    private val threads: MediaExtractor,
    private val fallback: MediaExtractor,
    private val shopee: MediaExtractor,
    private val series: MediaExtractor,
    private val pages: SitePageClient = SitePageClient(),
) : MediaExtractor {
    override suspend fun extract(target: EpisodeTarget) = series.extract(target)

    override suspend fun extract(url: String): Result<List<MediaItem>> {
        val playback = PlaybackPage.from(url)
        val result = when {
            playback != null -> siteRequest {
                val (page, html) = pages.readPage(playback)
                listOf(page.parse(html))
            }
            SpecialSources.isRegistered(url) -> series.extract(url)
            ShopeeUrl.isSupported(url) -> shopee.extract(url)
            ThreadsUrl.isSupported(url) -> threads.extract(url).fold(
                onSuccess = { resolveLinkedReels(it) },
                onFailure = { Result.failure(it) },
            )
            else -> fallback.extract(url)
        }
        return result.map { items ->
            items.map { item -> item.copy(source = item.source.copy(originalUrl = url)) }
        }
    }

    private suspend fun resolveLinkedReels(items: List<MediaItem>): Result<List<MediaItem>> {
        val resolvedItems = ArrayList<MediaItem>()
        for (placeholder in items) {
            if (!INSTAGRAM_REEL.matches(placeholder.sourceUrl)) {
                resolvedItems += placeholder
                continue
            }

            val resolved = fallback.extract(placeholder.sourceUrl)
                .getOrElse { return Result.failure(it) }
            resolved.forEachIndexed { index, item ->
                val suffix = if (resolved.size > 1) "_${index + 1}" else ""
                resolvedItems += item.copy(
                    id = placeholder.id + suffix,
                    title = placeholder.title + suffix,
                    thumbnailUrl = item.thumbnailUrl ?: placeholder.thumbnailUrl,
                )
            }
        }
        return Result.success(resolvedItems)
    }

    private companion object {
        val INSTAGRAM_REEL = Regex(
            """^https?://(?:www\.)?instagram\.com/reel/[^/?#]+/?(?:[?#].*)?$""",
            RegexOption.IGNORE_CASE,
        )
    }
}
