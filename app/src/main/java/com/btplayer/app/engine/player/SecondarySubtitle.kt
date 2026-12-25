package com.btplayer.app.engine.player

import com.btplayer.app.core.model.SubtitleTrackInfo
import java.io.File
import java.io.IOException

// Keep the original choice through repeated load failures. A partially rebuilt
// track list cannot identify an external subtitle by its old numeric ID.
internal class SecondarySubtitleRestore {
    private var pending: SecondarySubtitle? = null
    private var resetPending = false

    fun capture(active: SecondarySubtitle?) {
        if (!resetPending && pending == null) pending = active
    }

    // A reset supersedes even a track still visible on the outgoing backend.
    fun requestReset() {
        pending = null
        resetPending = true
    }

    fun takeResetIfReady(ready: Boolean): Boolean {
        if (!ready || !resetPending) return false
        resetPending = false
        return true
    }

    fun clear() {
        pending = null
        resetPending = false
    }

    fun takeIfReady(ready: Boolean): SecondarySubtitle? {
        if (!ready) return null
        return pending.also { clear() }
    }
}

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

// mpv places the bottom of the secondary text at this percentage of the video area.
// Reserve two lines below the toolbar, keeping the lower half for the primary track.
internal const val SECONDARY_POSITION = 15

internal fun secondarySubtitlePosition(playerHeight: Int, topBarHeight: Int): Int {
    if (playerHeight <= 0 || topBarHeight <= 0) return SECONDARY_POSITION
    val toolbarPercent = (topBarHeight * 100L + playerHeight - 1) / playerHeight
    return (SECONDARY_POSITION + toolbarPercent).coerceAtMost(45).toInt()
}

internal fun List<SubtitleTrackInfo>.secondaryChoices(): List<SubtitleTrackInfo> =
    if (none { it.isSelected }) emptyList() else filterNot { it.isSelected }

// Leave the hidden pair attached until sub-add accepts the file. A failed import must
// not turn the next quick toggle into a full track reload.
internal inline fun MpvSubtitleVisibility.installSubtitleTrack(
    replaceId: Long?,
    secondary: SecondarySubtitle?,
    select: Boolean,
    currentSid: () -> String,
    add: () -> Unit,
    remove: (Long) -> Unit,
    addedId: () -> Long?,
    noinline set: (String, String) -> Unit,
): SecondarySubtitle? {
    val reveal = select && hidden
    // The replaced track may be secondary or unselected. Preserve the actual primary.
    val previousSid = if (replaceId != null || reveal) currentSid() else null
    add()
    try {
        if (reveal) {
            // sub-add already selected the new primary. Only detach the old secondary.
            if (secondary != null) set("secondary-sid", "no")
            change(false, secondary != null, set)
        }
        // Remove the old track last so every preceding step can still be rolled back.
        if (replaceId != null) remove(replaceId)
    } catch (failure: IOException) {
        if (reveal) runCatching { change(true, secondary != null, set) }.onFailure(failure::addSuppressed)
        runCatching { addedId()?.let(remove) }.onFailure(failure::addSuppressed)
        if (previousSid != null) runCatching { set("sid", previousSid) }.onFailure(failure::addSuppressed)
        if (reveal && secondary != null) {
            runCatching { set("secondary-sid", secondary.id.toString()) }.onFailure(failure::addSuppressed)
        }
        throw failure
    }
    return secondary?.takeUnless { reveal || it.id == replaceId }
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
