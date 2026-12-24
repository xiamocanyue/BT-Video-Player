package com.btplayer.app.engine.player

import com.btplayer.app.core.model.SubtitleTrackInfo
import java.io.File
import java.io.IOException

internal data class SubtitleSelection(val primary: Long, val secondary: Long? = null)

// A quick toggle leaves sid and secondary-sid attached. Neither the picker nor the
// periodic track refresh should advertise a hidden track as currently displayed.
internal fun List<SubtitleTrackInfo>.showSelection(selection: SubtitleSelection?): List<SubtitleTrackInfo> =
    map { it.copy(isSelected = it.trackId == selection?.primary, isSecondary = it.trackId == selection?.secondary) }

internal class MpvSubtitleVisibility {
    var hidden = false
        private set

    private var hidSecondary = false

    fun change(hide: Boolean, dual: Boolean, set: (String, String) -> Unit) {
        if (hidden == hide) return
        val value = if (hide) "no" else "yes"
        set("sub-visibility", value)
        val changeSecondary = if (hide) dual else hidSecondary
        if (changeSecondary) {
            try {
                set("secondary-sub-visibility", value)
            } catch (error: IOException) {
                // Do not publish a half-applied toggle or overwrite the saved choice.
                set("sub-visibility", if (hide) "yes" else "no")
                throw error
            }
        }
        hidSecondary = hide && dual
        hidden = hide
    }
}

// Scoped to one media session. External IDs can be reassigned after a surface
// change, and two different files can share a display name.
internal class HiddenSubtitles(
    private val primary: SubtitleTrackInfo,
    private val secondary: SubtitleTrackInfo?,
    private val files: Map<Long, File>,
) {
    fun resolve(tracks: List<SubtitleTrackInfo>, external: Map<Long, File>): SubtitleSelection? {
        fun match(previous: SubtitleTrackInfo): Long? {
            if (previous.isExternal) {
                val file = files[previous.trackId] ?: return null
                return tracks.singleOrNull {
                    it.isExternal && it.isBtCompanion == previous.isBtCompanion && external[it.trackId] == file
                }?.trackId
            }
            val matches = tracks.filter {
                !it.isExternal && it.title == previous.title && it.language == previous.language
            }
            return (matches.firstOrNull { it.trackId == previous.trackId } ?: matches.singleOrNull())?.trackId
        }

        val first = match(primary) ?: return null
        return SubtitleSelection(first, secondary?.let(::match)?.takeUnless { it == first })
    }
}

internal fun List<SubtitleTrackInfo>.tracksToEnable(
    hidden: HiddenSubtitles?,
    external: Map<Long, File>,
): SubtitleSelection? = if (hidden == null) {
    firstOrNull()?.let { SubtitleSelection(it.trackId) }
} else {
    hidden.resolve(this, external)
}
