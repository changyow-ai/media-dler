package com.changyow.mediadler.core.download

enum class SeriesAdPolicy(val hlsAsset: String?, val mp4Asset: String?) {
    NONE(null, null),
    EIGHT_MAPLE("hls_ad_fingerprints.json", "known_ads.json"),
}
