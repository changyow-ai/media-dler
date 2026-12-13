package com.changyow.mediadler.core.extract

import com.changyow.mediadler.core.model.SourceKind

object EightMapleUrl : SeriesSite(
    kind = SourceKind.EIGHT_MAPLE,
    idPrefix = "8maple",
    hosts = setOf("8maple.st", "www.8maple.st", "play.8maple.st"),
    catalogPath = Regex("""^/video/([A-Za-z0-9]+)\.html$"""),
    playbackPath = Regex("""^/play/([A-Za-z0-9]+)-(\d+)-(\d+)\.html$"""),
)
