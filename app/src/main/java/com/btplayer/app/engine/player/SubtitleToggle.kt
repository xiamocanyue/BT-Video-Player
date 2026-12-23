package com.btplayer.app.engine.player

import com.btplayer.app.core.model.SubtitleTrackInfo
import java.io.File

internal data class SubtitleSelection(val primary: Long, val secondary: Long? = null)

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
