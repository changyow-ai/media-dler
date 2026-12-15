package com.changyow.mediadler.data.ytdlp

import com.changyow.mediadler.core.model.SourceContext
import com.changyow.mediadler.core.model.SourceKind

internal fun adFixtureSource(url: String, kind: SourceKind): SourceContext {
    val page = when (kind) {
        SourceKind.GENERAL -> url
        SourceKind.GIMY -> "https://gimytv.io/eps/12345-1-2.html"
        SourceKind.EIGHT_MAPLE -> "https://play.8maple.st/play/QA123-1-2.html"
    }
    return SourceContext(page, page, kind)
}
