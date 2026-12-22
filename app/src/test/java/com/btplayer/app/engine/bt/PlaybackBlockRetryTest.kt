package com.btplayer.app.engine.bt

import com.btplayer.app.core.model.TorrentFileRef
import com.btplayer.app.engine.assertEquals
import kotlinx.coroutines.Job

class PlaybackBlockRetryTest {
    fun onlySlowFullyRequestedLargePiecesRetryWithAnotherSource() {
        fun retries(
            total: Int = 512, peers: Int? = 2, free: Int = 0, gain: Int = 1,
        ): List<Int> {
            val retry = PlaybackBlockRetry()
            return (0..30).filter { second ->
                val received = total / 2 + gain * second
                retry.shouldRetry(0L, second * SECOND_NS, received, total, total - received - free, peers)
            }
        }
        assertEquals(listOf(6, 14), retries())
        assertEquals(listOf(6, 14), retries(gain = 0, total = 1024))
        check(retries(total = 256).isEmpty())
        check(retries(peers = null).isEmpty())
        check(retries(peers = 1).isEmpty())
        check(retries(free = 1).isEmpty())
        check(retries(gain = 6).isEmpty())
    }

    fun progressAndNewReadsRestartObservationWithoutBypassingCooldown() {
        val retry = PlaybackBlockRetry()
        fun sample(second: Long, blocks: Int, started: Long = 0L) =
            retry.shouldRetry(started * SECOND_NS, second * SECOND_NS, blocks, 512, 512 - blocks, 3)
        for (s in 0L..5L) check(!sample(s, 200))
        check(!sample(6, 300))
        check(!sample(7, 302))
        check(!sample(8, 304))
        check(sample(9, 305))
        for (s in 10L..16L) check(!sample(s, 310, 10))
        check(sample(17, 310, 10))
        check(!sample(25, 320, 10)) // missing samples
        check(!sample(26, 110, 10)) // progress rolled back
        check(!sample(27, 112, 10))
        check(!sample(28, 114, 10))
        check(sample(29, 116, 10))
    }

    fun refreshPreservesWindowAndSkipsSupersededOrCompetingReads() {
        val size = 8 * 1024 * 1024
        val scheduler = PieceScheduler(size)
        TorrentReadRef(TorrentFileRef("fixture", 0), 120L * size, 1, 1, Job(), release = {}).use { ref ->
            scheduler.openPlayback(ref.id, 0, 119, listOf(0..0, 119..119))
            val deadlines = linkedMapOf<Int, Int>()
            val verified = mutableSetOf<Int>()
            fun apply() = scheduler.apply(true, false, verified::contains, { _, _, _ -> }, { piece, delay ->
                if (delay == null) deadlines.remove(piece) else deadlines[piece] = delay
            })
            fun demand(piece: Int, use: PieceUse = PieceUse.PLAYBACK): PieceWaiter {
                val waiter = PieceWaiter(ref, use, 0, null, piece.toLong() * size, 1)
                waiter.key = PieceKey("fixture", 1, piece)
                scheduler.demand(waiter, size, false)
                apply()
                return waiter
            }
            val read = demand(4)
            val original = deadlines.toMap()
            var clears = 0
            fun refresh(finish: Boolean = false) = scheduler.retryPlaybackBlocks(read, verified::contains, {
                deadlines.clear()
                clears++
                if (finish) verified.add(4)
            }, { piece, delay -> deadlines[piece] = delay })
            check(refresh())
            assertEquals(original, deadlines)
            assertEquals(4, deadlines.keys.last())
            assertEquals(0, deadlines[4])
            check(0 !in deadlines && 119 !in deadlines)
            verified.addAll(original.keys - 4)
            check(!refresh())
            verified.clear()
            check(refresh(finish = true))
            check(4 !in deadlines)
            check(!refresh())
            verified.clear()

            val probe = demand(0, PieceUse.PROBE)
            check(!scheduler.canRetryPlayback(probe))
            check(!refresh())
            scheduler.remove(probe)
            val competing = demand(12)
            check(!refresh())
            scheduler.remove(competing)
            scheduler.hintPlayback(ref.id, 4, 1, indexedKeyframe = true)
            apply()
            check(!refresh())
            scheduler.remove(read)
            check(!refresh())
            assertEquals(2, clears)
        }
    }

    private companion object { const val SECOND_NS = 1_000_000_000L }
}
