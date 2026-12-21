package com.btplayer.app.engine.player

import com.btplayer.app.core.model.SubtitleTrackInfo
import java.io.File

// External track IDs can change when mpv reopens a stream or recreates its surface.
internal data class SecondarySubtitle(val id: Long, val file: File?) {
    fun resolve(tracks: List<SubtitleTrackInfo>, external: Map<Long, File>): Long? {
        val candidate = if (file != null) {
            external.entries.singleOrNull { it.value == file }?.key
        } else id
        return tracks.secondaryChoices().singleOrNull {
            it.trackId == candidate && it.isExternal == (file != null)
        }?.trackId
    }
}

internal fun List<SubtitleTrackInfo>.secondaryChoices(): List<SubtitleTrackInfo> =
    if (none { it.isSelected }) emptyList() else filterNot { it.isSelected }
