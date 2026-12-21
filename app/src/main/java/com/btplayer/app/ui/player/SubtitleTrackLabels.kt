package com.btplayer.app.ui.player

import com.btplayer.app.core.model.SubtitleTrackInfo

// A backend ID is a selection key, not a display number. The platform player can
// assign external tracks IDs above Int.MAX_VALUE, and mpv can leave gaps on reload.
internal fun subtitleTrackLabels(tracks: List<SubtitleTrackInfo>): Map<Long, String> {
    val names = tracks.mapIndexed { index, track ->
        track.title?.trim()?.takeIf { it.isNotEmpty() }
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
