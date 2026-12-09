package com.btplayer.app.engine.bt

import com.btplayer.app.engine.assertEquals

class PlaybackPieceWindowTest {
    fun previewExpandsOnlyForMissingBookends() {
        val piece = 32 * 1024 * 1024
        assertEquals(null, expandedHeadTailBudget(null, listOf(piece, piece)))
        assertEquals(null, expandedHeadTailBudget(piece.toLong(), listOf(piece)))
        assertEquals(piece.toLong() + 13, expandedHeadTailBudget(piece.toLong(), listOf(piece, 13)))
    }

    fun bookendsCoverFourMiBEvenWhenFileIsUnaligned() {
        assertEquals(listOf(0..4, 12..16), videoBookends(MIB / 2L, 16L * MIB, MIB))
        assertEquals(listOf(0..1, 3..4), videoBookends(MIB / 2L, 32L * MIB, 8 * MIB))
        assertEquals(listOf(0..2), videoBookends(MIB / 2L, 2L * MIB, MIB))
        assertEquals(emptyList<IntRange>(), videoBookends(0, 0, MIB))
    }

    fun playbackWindowUsesBitrateWithinByteBoundsAndAtLeastThreePieces() {
        assertEquals(16, playbackWindowPieces(MIB, null))
        assertEquals(8, playbackWindowPieces(MIB, 128_000))
        assertEquals(24, playbackWindowPieces(MIB, 8_000_000))
        assertEquals(64, playbackWindowPieces(MIB, Long.MAX_VALUE))
        assertEquals(3, playbackWindowPieces(32 * MIB, Long.MAX_VALUE))
    }

    fun realRangeClearsTheSeekHintAndIgnoresOlderGenerations() {
        val scheduler = PieceScheduler(MIB)
        scheduler.openPlayback(1, 0, 100, listOf(0..0, 100..100))
        scheduler.hintPlayback(1, 40, 1)
        var urgent = emptySet<Int>()
        fun refresh() = scheduler.apply(true, false, { false }, { _, pieces, _ -> urgent = pieces }, { _, _ -> })
        refresh()
        assertEquals(setOf(0, 39, 40, 41, 100), urgent)
        scheduler.observePlaybackRead(1, 20, 1, PieceUse.PLAYBACK, 1_000_000)
        scheduler.observePlaybackRead(1, 60, 0, PieceUse.PLAYBACK, 1_000_000)
        refresh()
        assertEquals((20..27).toSet() + setOf(0, 100), urgent)
    }

    fun cachedRunStillPrefetchesPastTheBoundaryAndLimitsTimedPieces() {
        assertEquals(listOf(41, 42, 43), missingPlaybackPieces(35, 100, 3) { it <= 40 })
        val scheduler = PieceScheduler(MIB)
        scheduler.openPlayback(1, 1, 100, listOf(1..1, 100..100))
        scheduler.observePlaybackRead(1, 35, 0, PieceUse.PLAYBACK, 8_388_608)
        var prioritized = emptySet<Int>()
        val deadlines = mutableMapOf<Int, Int>()
        scheduler.apply(true, false, { it <= 40 }, { _, pieces, _ -> prioritized = pieces }, { piece, delay ->
            if (delay != null) deadlines[piece] = delay
        })
        assertEquals((41..59).toSet() + 100, prioritized)
        assertEquals(mapOf(41 to 6_000, 42 to 7_000, 43 to 8_000), deadlines)
        assertEquals(1_000, playbackDeadlineMs(0, MIB, 8_388_608))
        scheduler.hintPlayback(1, 35, 1)
        scheduler.apply(true, false, { it in 35..40 }, { _, pieces, _ -> prioritized = pieces }, { piece, delay ->
            if (delay != null) deadlines[piece] = delay else deadlines.remove(piece)
        })
        assertEquals(setOf(1, 41, 100), prioritized)
        assertEquals(mapOf(41 to 6_000), deadlines)
    }

    private companion object { const val MIB = 1024 * 1024 }
}
