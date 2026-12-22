package com.btplayer.app.ui.player

import com.btplayer.app.core.model.SubtitleTrackInfo

// A backend ID is a selection key, not a display number. The platform player can
// assign external tracks IDs above Int.MAX_VALUE, and mpv can leave gaps on reload.
internal fun subtitleTrackLabels(tracks: List<SubtitleTrackInfo>): Map<Long, String> {
    val names = tracks.mapIndexed { index, track ->
        track.title?.trim()?.takeIf { it.isNotEmpty() }?.compactTrackTitle()
            ?: track.language?.trim()?.takeUnless { it.isEmpty() || it.equals("und", ignoreCase = true) }
            ?: "轨道 ${index + 1}"
    }
    val counts = names.groupingBy { it }.eachCount()
    return buildMap {
        tracks.forEachIndexed { index, track ->
            val name = names[index]
            put(track.trackId, if (counts.getValue(name) > 1) "${index + 1} · $name" else name)
        }
    }
}

// Shorten before numbering duplicates. The suffix often carries the language and format.
private fun String.compactTrackTitle(): String {
    val title = replace(Regex("[\\r\\n\\t]+"), " ")
    if (title.codePointCount(0, title.length) <= 20) return title
    return title.substring(0, title.offsetByCodePoints(0, 8)) + "…" +
        title.substring(title.offsetByCodePoints(title.length, -11))
}

// Track IDs can change or be reused after a player restart. Ask the user if a match is ambiguous.
internal fun List<SubtitleTrackInfo>.trackToEnable(previous: SubtitleTrackInfo?): Long? {
    if (previous == null) return firstOrNull()?.trackId
    val matches = filter {
        it.title == previous.title && it.language == previous.language &&
            it.isExternal == previous.isExternal && it.isBtCompanion == previous.isBtCompanion
    }
    return (matches.firstOrNull { it.trackId == previous.trackId } ?: matches.singleOrNull())?.trackId
}
