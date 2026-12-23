package com.btplayer.app.engine.bt

import com.btplayer.app.engine.assertEquals

class VerifiedTargetRateTest {
    fun countsEachFinishedTargetOnceAcrossWindowUpdates() {
        val size = 8 * 1024 * 1024
        val scheduler = PieceScheduler(size)
        val verified = mutableSetOf(0)
        scheduler.openPlayback(1, 0, 47, listOf(0..0, 47..47))
        scheduler.observePlaybackRead(1, 4, 0, PieceUse.PLAYBACK, null)
        fun refresh() = scheduler.apply(true, false, verified::contains, { _, _, _ -> }, { _, _ -> })
        refresh()
        verified.add(12)
        refresh()
        assertEquals(0L, scheduler.sampleVerifiedTargetBytesPerSec(1_000) { size })
        verified.add(4)
        refresh()
        verified.add(5)
        refresh()
        refresh()
        assertEquals(size.toLong(), scheduler.sampleVerifiedTargetBytesPerSec(2_000) { size })
        assertEquals(0L, scheduler.sampleVerifiedTargetBytesPerSec(1_000) { size })
    }

    fun scanLimitAndPausedNetworkDoNotImplyCompletion() {
        val scheduler = PieceScheduler(1024)
        scheduler.openPlayback(1, 0, 47, listOf(47..47))
        fun refresh(allowed: Boolean, last: Int) = scheduler.apply(
            allowed, false, { false }, { _, _, _ -> }, { _, _ -> }, lastMissingPiece = last,
        )
        refresh(true, 47)
        refresh(true, 33)
        refresh(true, 47)
        refresh(false, 47)
        assertEquals(0L, scheduler.sampleVerifiedTargetBytesPerSec(1_000) { 1024 })
    }

    fun previewCompletionsAreIsolatedAndDeduplicatedWithinASample() {
        val scheduler = PieceScheduler(1024)
        val other = PieceScheduler(1024)
        scheduler.registerPreview(1, null, Long.MAX_VALUE)
        scheduler.planPreview(1, mapOf(2 to 1024))
        fun refresh(complete: Boolean) = scheduler.apply(
            true, false, { complete }, { _, _, _ -> }, { _, _ -> }, nowNs = 0L,
        )
        repeat(2) {
            refresh(false)
            check(scheduler.hasMissingDemand)
            refresh(true)
        }
        assertEquals(0L, other.sampleVerifiedTargetBytesPerSec(1_000) { 1024 })
        assertEquals(512L, scheduler.sampleVerifiedTargetBytesPerSec(2_000) { 1024 })
        assertEquals(0L, scheduler.sampleVerifiedTargetBytesPerSec(1_000) { 1024 })
    }

    fun preservesFinalShortPieceAndExcludesAbandonedTargets() {
        val scheduler = PieceScheduler(1024)
        val verified = mutableSetOf<Int>()
        fun refresh() = scheduler.apply(true, false, verified::contains, { _, _, _ -> }, { _, _ -> })
        scheduler.openPlayback(1, 0, 47, listOf(0..0))
        refresh()
        scheduler.closeRef(1)
        refresh()
        verified.add(0)
        scheduler.openPlayback(2, 0, 47, listOf(0..0, 47..47))
        refresh()
        assertEquals(0L, scheduler.sampleVerifiedTargetBytesPerSec(1_000) { 1024 })
        verified.add(47)
        refresh()
        check(scheduler.targetPieceSnapshots().isEmpty())
        assertEquals(123L, scheduler.sampleVerifiedTargetBytesPerSec(1_000) { if (it == 47) 123 else 1024 })
        assertEquals(0L, scheduler.sampleVerifiedTargetBytesPerSec(1_000) { 1024 })
    }
}
