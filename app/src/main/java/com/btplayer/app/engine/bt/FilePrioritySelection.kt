package com.btplayer.app.engine.bt

/** File selection is per handle. Playing a selected video changes its piece window, not its storage. */
internal class FilePrioritySelection(
    selected: Set<Int>,
    private val playing: Set<Int>,
    downloading: Boolean,
    cover: Int?,
) {
    val wanted = if (downloading) selected + playing + listOfNotNull(cover) else emptySet()
    // A paused download still needs backing files for the active playback window.
    val storage = if (downloading) wanted else playing

    enum class Change { NONE, PIECES, FILES_AND_PIECES }

    fun changeFrom(previous: FilePrioritySelection?, force: Boolean = false): Change = when {
        force || previous == null || storage != previous.storage -> Change.FILES_AND_PIECES
        wanted != previous.wanted || playing != previous.playing -> Change.PIECES
        else -> Change.NONE
    }
}
