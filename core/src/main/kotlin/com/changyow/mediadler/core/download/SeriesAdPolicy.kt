package com.changyow.mediadler.core.download

enum class SeriesAdPolicy(val hlsAsset: String?, val mp4Asset: String?, val orderedTs: Boolean = false) {
    NONE(null, null),
    NAIFLY("hls_ts_fingerprints.json", null, orderedTs = true),
    GIMY_TV("hls_ads_gimy_tv.json", null),
    GIMY_AI("hls_ads_gimy_ai.json", null),
    MOMOVOD("hls_ads_momovod.json", null),
    MOVIEFFM("hls_ads_movieffm.json", null),
    EIGHT_MAPLE("hls_ad_fingerprints.json", "known_ads.json"),
}
