package com.changyow.mediadler.data.ytdlp

import com.changyow.mediadler.core.extract.SeriesSite
import com.changyow.mediadler.core.model.AdRemovalPolicy

internal class SeriesAdRuntime(
    site: SeriesSite,
    mode: AdRemovalPolicy,
    skip: Boolean,
    readAsset: (String) -> ByteArray,
) {
    private val enabled = !skip && mode != AdRemovalPolicy.OFF
    val weighted = enabled && mode == AdRemovalPolicy.WEIGHTED
    val mp4Asset = site.ads.mp4Asset.takeIf { enabled }
    val confirmedPolicy = if (site.ads.orderedTs) ConfirmedHlsAds.TS_POLICY else ConfirmedHlsAds.POLICY
    val catalog = site.ads.hlsAsset?.takeIf { enabled }?.let(readAsset)
    val modules = if (weighted || catalog != null) WeightedHlsAds.MODULES.associateWith(readAsset) else emptyMap()
    val hlsPolicy = if (weighted) WeightedHlsAds.policyBytes(modules, catalog) else catalog

    val identity = if (!enabled) "$mode\nno-hls-analysis" else buildList {
        add(mode.name)
        add(site.id.name)
        if (weighted) {
            add(WeightedHlsAds.identity(requireNotNull(hlsPolicy)))
        } else if (catalog != null) {
            add(ConfirmedHlsAds.policyIdentity(catalog, confirmedPolicy))
            add(ConfirmedHlsAds.digest(modules.getValue("hls_ad_filter.py")))
        }
        if (mp4Asset != null) {
            add(ConfirmedHlsAds.digest(readAsset(mp4Asset)))
            add(ConfirmedHlsAds.digest(readAsset("ad_cleanup.py")))
        }
    }.joinToString("\n")
}
