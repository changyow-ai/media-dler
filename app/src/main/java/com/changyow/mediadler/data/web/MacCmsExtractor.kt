package com.changyow.mediadler.data.web

import com.changyow.mediadler.core.extract.MacCmsMediaParser
import com.changyow.mediadler.core.extract.SeriesSite
import com.changyow.mediadler.core.model.MediaItem
import com.changyow.mediadler.core.repo.MediaExtractor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class MacCmsExtractor(
    private val site: SeriesSite,
    private val client: SitePageClient = SitePageClient(),
) : MediaExtractor {
    override suspend fun extract(url: String): Result<List<MediaItem>> = withContext(Dispatchers.IO) {
        try {
            val name = site.kind.displayName
            val expected = site.playbackOrNull(url) ?: error("請分享 $name 的單集播放頁網址")
            val page = client.read(url, name, MacCmsMediaParser.USER_AGENT,
                allowed = { site.allowsRedirect(expected, site.playbackOrNull(it)) })
            Result.success(listOf(MacCmsMediaParser.parse(page.html, page.url, url, site)))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Result.failure(error)
        }
    }
}
