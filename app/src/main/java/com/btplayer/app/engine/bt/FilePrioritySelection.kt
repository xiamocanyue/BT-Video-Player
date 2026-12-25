package com.btplayer.app.engine.bt

/** File selection is per handle. Playing a selected video changes its piece window, not its storage. */
internal class FilePrioritySelection(
    selected: Set<Int>,
    private val playing: Set<Int>,
    downloading: Boolean,
    cover: Int?,
    unavailableSubtitles: Set<Int> = emptySet(),
) {
    // Keep the saved selection intact. Native promotion would export missing .parts data.
    private val requested = if (downloading) selected + playing + listOfNotNull(cover) else playing
    val storage = if (unavailableSubtitles.isEmpty()) requested else requested - unavailableSubtitles
    val wanted = if (downloading) storage else emptySet()

    enum class Change { NONE, PIECES, FILES_AND_PIECES }

    fun changeFrom(previous: FilePrioritySelection?, force: Boolean = false): Change = when {
        force || previous == null || storage != previous.storage -> Change.FILES_AND_PIECES
        wanted != previous.wanted || playing != previous.playing -> Change.PIECES
        else -> Change.NONE
    }
}
