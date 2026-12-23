package com.changyow.mediadler.core.model

import com.changyow.mediadler.core.extract.SiteId
import java.util.Base64
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

@Serializable data class EmbeddedEpisodeId(
    val site: SiteId,
    val workId: String,
    val lineId: String,
    val episodeId: String,
) {
    @Transient val key: String = Base64.getUrlEncoder().withoutPadding().encodeToString(
        Json.encodeToString(listOf(site.name, workId, lineId, episodeId)).toByteArray()
    )
}

/** A durable episode reference; temporary stream URLs are deliberately absent. */
@Serializable data class EpisodePage(
    val playbackUrl: String,
    val kind: SourceKind,
    val originalUrl: String = playbackUrl,
    val catalogUrl: String? = null,
    val lineId: String? = null,
    val lineName: String? = null,
    val title: String? = null,
    val seriesTitle: String? = null,
    val seasonNumber: Int? = null,
    val episodeNumber: Int? = null,
    val thumbnailUrl: String? = null,
    val metadataOverride: EpisodeMetadata? = null,
    val embedded: EmbeddedEpisodeId? = null,
) {
    val selectionKey: String get() = embedded?.key ?: playbackUrl
}

@Serializable sealed interface QueuedSpec {
    @Serializable data class Page(val page: EpisodePage, val selection: FormatSelection, val splitVideo: Boolean = false) : QueuedSpec
    @Serializable data class Playback(val url: String, val selection: FormatSelection, val splitVideo: Boolean = false) : QueuedSpec
    @Serializable data class Resolved(val request: DownloadRequest) : QueuedSpec
}

/** Continuation and item resume reuse this checkpoint; failed/canceled retries resolve the page again. */
@Serializable data class QueuedDownload(
    val task: DownloadTask,
    val spec: QueuedSpec,
    val attempt: Int = 0,
    val resolvedRequest: DownloadRequest? = null,
    val deleteRequested: Boolean = false,
    val reuseResolvedRequest: Boolean = false,
    /** Null denotes a legacy record that must be migrated before execution. */
    val adRemovalPolicy: AdRemovalPolicy? = null,
)

data class DownloadClaim(
    val id: String,
    val attempt: Int,
    val spec: QueuedSpec,
    val resolvedRequest: DownloadRequest? = null,
    val adRemovalPolicy: AdRemovalPolicy = AdRemovalPolicy.CONFIRMED_ONLY,
    val skipAdAnalysis: Boolean = false,
)
