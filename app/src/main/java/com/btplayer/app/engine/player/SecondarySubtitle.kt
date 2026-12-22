package com.btplayer.app.engine.player

import com.btplayer.app.core.model.SubtitleTrackInfo
import java.io.File
import java.io.IOException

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

// mpv places the bottom of the secondary text at this percentage of the surface.
// Reserve two lines below the toolbar, keeping the lower half for the primary track.
internal const val SECONDARY_POSITION = 15

internal fun secondarySubtitlePosition(playerHeight: Int, topBarHeight: Int): Int {
    if (playerHeight <= 0 || topBarHeight <= 0) return SECONDARY_POSITION
    val toolbarPercent = (topBarHeight * 100L + playerHeight - 1) / playerHeight
    return (SECONDARY_POSITION + toolbarPercent).coerceAtMost(45).toInt()
}

internal fun List<SubtitleTrackInfo>.secondaryChoices(): List<SubtitleTrackInfo> =
    if (none { it.isSelected }) emptyList() else filterNot { it.isSelected }

// sub-add has already succeeded. Only forget an active secondary after mpv removes
// its old track. If removal fails, discard the new file's track and restore the pair.
internal inline fun finishSubtitleReplacement(
    replaceId: Long,
    secondary: SecondarySubtitle?,
    previousSid: String,
    remove: (Long) -> Unit,
    addedId: () -> Long?,
    selectPrimary: (String) -> Unit,
): SecondarySubtitle? {
    try {
        remove(replaceId)
    } catch (failure: IOException) {
        runCatching { addedId()?.let(remove) }.onFailure(failure::addSuppressed)
        runCatching { selectPrimary(previousSid) }.onFailure(failure::addSuppressed)
        throw failure
    }
    return secondary?.takeUnless { it.id == replaceId }
}

// mpv has separate clocks for the two tracks. The player exposes one shared offset.
internal inline fun applySubtitleDelay(delayMs: Long, includeSecondary: Boolean, set: (String, String) -> Unit) {
    val seconds = (delayMs / 1000.0).toString()
    set("sub-delay", seconds)
    if (includeSecondary) set("secondary-sub-delay", seconds)
}

// Only small local files fit entirely within the player's 32 MiB forward cache budget.
// Keep a shorter indexed look-back for larger files, and leave streams at mpv's defaults.
internal fun indexedSubtitleWindowSeconds(localBytes: Long?): Int? = when {
    localBytes == null || localBytes <= 0 -> null
    localBytes <= 32L * 1024 * 1024 -> 300
    else -> 60
}
