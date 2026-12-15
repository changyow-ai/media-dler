package com.changyow.mediadler.core.download

import com.changyow.mediadler.core.model.EpisodePage
import com.changyow.mediadler.core.model.PlaybackLine
import com.changyow.mediadler.core.model.SeriesCatalog

/** Unsubmitted choices belong to one line; merely viewing a different line never mutates them. */
object EpisodeSelectionPolicy {
    data class Selection(val lineId: String? = null, val keys: Set<String> = emptySet())

    fun validate(catalog: SeriesCatalog, selection: Selection): Selection {
        val line = catalog.lines.firstOrNull { it.id == selection.lineId } ?: return Selection()
        val available = line.episodes.map { it.page.selectionKey }.toSet()
        val keys = selection.keys.intersect(available)
        return if (keys.isEmpty()) Selection() else Selection(line.id, keys)
    }

    fun toggle(selection: Selection, line: PlaybackLine, key: String): Selection {
        if (line.episodes.none { it.page.selectionKey == key }) return selection
        if (selection.lineId != line.id) return Selection(line.id, setOf(key))
        val keys = if (key in selection.keys) selection.keys - key else selection.keys + key
        return if (keys.isEmpty()) Selection() else Selection(line.id, keys)
    }

    fun selectAll(line: PlaybackLine): Selection {
        val keys = line.episodes.map { it.page.selectionKey }.toSet()
        return if (keys.isEmpty()) Selection() else Selection(line.id, keys)
    }

    fun clearLine(selection: Selection, lineId: String): Selection =
        if (selection.lineId == lineId) Selection() else selection

    fun orderedPages(catalog: SeriesCatalog, selection: Selection): List<EpisodePage> {
        val valid = validate(catalog, selection)
        val line = catalog.lines.firstOrNull { it.id == valid.lineId } ?: return emptyList()
        return line.episodes.filter { it.page.selectionKey in valid.keys }
            .sortedWith(compareBy({ it.page.episodeNumber?.takeIf { number -> number > 0 } == null },
                { it.page.episodeNumber?.takeIf { number -> number > 0 } ?: 0 },
                { it.sourceOrder }))
            .distinctBy { it.page.selectionKey }
            .map { episode -> episode.page.copy(
                catalogUrl = catalog.pageUrl, lineId = line.id, lineName = line.name,
            ) }
    }
}
