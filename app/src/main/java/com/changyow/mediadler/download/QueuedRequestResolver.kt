package com.changyow.mediadler.download

import com.changyow.mediadler.core.extract.SpecialSources
import com.changyow.mediadler.core.model.DownloadRequest
import com.changyow.mediadler.core.model.QueuedSpec
import com.changyow.mediadler.core.repo.MediaExtractor

/** Resolve only the claimed episode. Manual retries and expired background URLs return to its page. */
class QueuedRequestResolver(private val extractor: MediaExtractor) {
    suspend fun resolve(spec: QueuedSpec): DownloadRequest = when (spec) {
        is QueuedSpec.Resolved -> spec.request
        is QueuedSpec.Playback -> DownloadRequest(extractor.extract(spec.url).getOrThrow().single(), spec.selection, splitVideo = spec.splitVideo)
        is QueuedSpec.Page -> {
            val target = SpecialSources.episodeTarget(spec.page) ?: error("無法辨識影片來源，請重新選擇單集")
            val item = extractor.extract(target).getOrThrow().singleOrNull()?.takeIf(target::matchesVideo)
                ?: error("這個播放頁未提供唯一的影片，請重新選擇單集")
            val enriched = item.copy(
                source = item.source.copy(originalUrl = spec.page.originalUrl),
                seriesTitle = item.seriesTitle ?: spec.page.seriesTitle,
                seasonNumber = item.seasonNumber ?: spec.page.seasonNumber,
                episodeNumber = item.episodeNumber ?: spec.page.episodeNumber,
                thumbnailUrl = item.thumbnailUrl ?: spec.page.thumbnailUrl,
            )
            DownloadRequest(spec.page.metadataOverride?.applyTo(enriched) ?: enriched, spec.selection, splitVideo = spec.splitVideo)
        }
    }
}
