package com.btplayer.app.engine.bt

import com.btplayer.app.engine.assertEquals
import com.btplayer.app.engine.bt.FilePrioritySelection.Change

class FilePrioritySelectionTest {
    fun playingAnAlreadySelectedFileOnlyChangesThePieceWindow() {
        val chosen = setOf(0, 1)
        val idle = FilePrioritySelection(chosen, emptySet(), true, null)
        val first = FilePrioritySelection(chosen, setOf(0), true, null)
        val both = FilePrioritySelection(chosen, setOf(1, 0), true, null)
        assertEquals(Change.FILES_AND_PIECES, idle.changeFrom(null))
        assertEquals(Change.NONE, idle.changeFrom(idle))
        assertEquals(Change.PIECES, first.changeFrom(idle))
        assertEquals(Change.PIECES, both.changeFrom(first))
        assertEquals(Change.PIECES, idle.changeFrom(both))
        assertEquals(Change.FILES_AND_PIECES, first.changeFrom(idle, force = true))
    }

    fun pausingKeepsOnlyThePlayingFileAndDisablesBackgroundPieces() {
        val video = setOf(0)
        val running = FilePrioritySelection(video, video, true, null)
        val paused = FilePrioritySelection(video, video, false, null)
        val closed = FilePrioritySelection(video, emptySet(), false, null)
        assertEquals(video, paused.storage)
        check(paused.wanted.isEmpty())
        assertEquals(Change.PIECES, paused.changeFrom(running))
        assertEquals(Change.PIECES, running.changeFrom(paused))
        assertEquals(Change.FILES_AND_PIECES, closed.changeFrom(paused))
        assertEquals(Change.FILES_AND_PIECES, paused.changeFrom(closed))
    }

    fun addingPlaybackSubtitlesOrCoverStillUpdatesNativeFiles() {
        val selected = setOf(0)
        val idle = FilePrioritySelection(selected, emptySet(), true, null)
        val playing = FilePrioritySelection(selected, setOf(1), true, null)
        val subtitle = FilePrioritySelection(setOf(0, 1, 2), setOf(1), true, null)
        val cover = FilePrioritySelection(setOf(0, 1, 2), setOf(1), true, 3)
        assertEquals(setOf(0, 1), playing.storage)
        assertEquals(Change.FILES_AND_PIECES, playing.changeFrom(idle))
        assertEquals(Change.FILES_AND_PIECES, subtitle.changeFrom(playing))
        assertEquals(Change.FILES_AND_PIECES, cover.changeFrom(subtitle))
        assertEquals(Change.FILES_AND_PIECES, subtitle.changeFrom(cover))
    }
}
