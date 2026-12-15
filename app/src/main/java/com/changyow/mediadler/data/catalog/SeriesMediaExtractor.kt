package com.changyow.mediadler.data.catalog

import com.changyow.mediadler.core.extract.DPlayerMediaParser
import com.changyow.mediadler.core.extract.MacCmsMediaParser
import com.changyow.mediadler.core.extract.PlayerFormat
import com.changyow.mediadler.core.extract.SpecialSources
import com.changyow.mediadler.core.model.MediaItem
import com.changyow.mediadler.core.repo.MediaExtractor
import com.changyow.mediadler.data.web.SitePageClient
import com.changyow.mediadler.data.web.siteRequest

class SeriesMediaExtractor(private val client: SitePageClient) : MediaExtractor {
    override suspend fun extract(url: String): Result<List<MediaItem>> = siteRequest {
        val target = SpecialSources.playbackOrNull(url) ?: error("請分享支援的單集播放頁網址")
        val page = client.readPage(target)
        val item = when (target.site.player) {
            PlayerFormat.MAC_CMS -> MacCmsMediaParser.parse(page.html, page.url, url)
            PlayerFormat.DPLAYER -> {
                val player = DPlayerMediaParser.playerFrame(page.html, page.url)
                val frame = client.readPage(player, referer = page.url)
                DPlayerMediaParser.parse(page.html, frame.html, page.url, frame.url, url)
            }
        }
        listOf(item)
    }
}
