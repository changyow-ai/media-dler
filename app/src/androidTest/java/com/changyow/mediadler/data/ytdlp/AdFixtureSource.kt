package com.changyow.mediadler.data.ytdlp

import androidx.test.platform.app.InstrumentationRegistry
import com.changyow.mediadler.core.extract.SpecialSources
import com.changyow.mediadler.core.model.SourceContext
import com.changyow.mediadler.core.model.SourceKind

internal fun adFixtureSource(url: String, kind: SourceKind): SourceContext {
    val page = InstrumentationRegistry.getArguments().getString("qaFixturePage")?.also {
        requireNotNull(SpecialSources.sourceSite(kind, it))
    } ?: when (kind) {
        SourceKind.GENERAL -> url
        SourceKind.GIMY -> "https://gimytv.io/eps/12345-1-2.html"
        SourceKind.EIGHT_MAPLE -> "https://play.8maple.st/play/QA123-1-2.html"
        SourceKind.MOVIEFFM -> "https://www.mvffm.net/drama/12345/"
        SourceKind.MOMOVOD -> "https://momovod.app/play/12345-1-2.html"
        SourceKind.NAIFLY -> "https://www.naifly.cc/flykan/12345-1-2.html"
        SourceKind.DBKU -> "https://www.dbku.tv/vodplay/12345-1-2.html"
    }
    return SourceContext(page, page, kind)
}
