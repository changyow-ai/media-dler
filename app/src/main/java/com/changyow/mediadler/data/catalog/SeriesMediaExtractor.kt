package com.changyow.mediadler.data.catalog

import com.changyow.mediadler.core.extract.DPlayerMediaParser
import com.changyow.mediadler.core.extract.EpisodeTarget
import com.changyow.mediadler.core.extract.MacCmsMediaParser
import com.changyow.mediadler.core.extract.PlayerFormat
import com.changyow.mediadler.core.extract.SpecialSources
import com.changyow.mediadler.core.extract.VideoUrlsParser
import com.changyow.mediadler.core.model.MediaItem
import com.changyow.mediadler.core.repo.MediaExtractor
import com.changyow.mediadler.data.web.SitePageClient
import com.changyow.mediadler.data.web.siteRequest

class SeriesMediaExtractor(private val client: SitePageClient) : MediaExtractor {
    override suspend fun extract(url: String): Result<List<MediaItem>> {
        val episode = SpecialSources.episodeTarget(url)
            ?: return Result.failure(IllegalStateException("請分享支援的單集播放頁網址"))
        return extract(episode)
    }

    override suspend fun extract(target: EpisodeTarget): Result<List<MediaItem>> = siteRequest {
        val url = target.episode.originalUrl
        val response = client.readPage(target.page)
        val item = when (target.page.site.player) {
            PlayerFormat.VIDEO_URLS -> VideoUrlsParser.resolve(response.html, response.url, target)
            PlayerFormat.MAC_CMS, PlayerFormat.MAC_CMS_DATA -> MacCmsMediaParser.parse(response.html, response.url, url)
            PlayerFormat.DPLAYER -> {
                val player = DPlayerMediaParser.playerFrame(response.html, response.url)
                val frame = client.readPage(player, referer = response.url)
                DPlayerMediaParser.parse(response.html, frame.html, response.url, frame.url, url)
            }
        }
        listOf(item)
    }
}
