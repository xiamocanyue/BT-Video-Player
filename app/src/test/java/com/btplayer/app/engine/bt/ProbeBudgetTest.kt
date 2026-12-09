package com.btplayer.app.engine.bt

import com.btplayer.app.core.model.TorrentFileRef
import com.btplayer.app.engine.assertEquals
import com.btplayer.app.engine.assertThrows
import kotlinx.coroutines.Job

class ProbeBudgetTest {
    fun headAndTailPiecesDoNotConsumeTheSamplingBudget() {
        val piece = 16 * 1024 * 1024
        val scheduler = PieceScheduler(piece)
        scheduler.registerPreview(1, 32L * 1024 * 1024, Long.MAX_VALUE)
        val done = mutableSetOf<Int>()
        fun step() = scheduler.apply(true, false, { it in done }, { _, _, _ -> }, { _, _ -> }, 1_000_000_000L)
        // Missing head + tail total exactly the limit: no UI expansion, but they must still be charged separately.
        val headTail = linkedMapOf(0 to piece, 9 to piece)
        assertEquals(null, scheduler.planPreview(1, headTail, headTail = true))
        for (index in headTail.keys) {
            step()
            done.add(index)
        }
        step()
        assertEquals(2L * piece, scheduler.previewChargedBytes(1))
        scheduler.planPreview(1, mapOf(3 to piece, 4 to piece))
        step()
        done.add(3)
        step()
        done.add(4)
        step()
        check(!scheduler.previewBudgetExhausted(1))
        assertEquals(4L * piece, scheduler.previewChargedBytes(1))
        scheduler.planPreview(1, mapOf(5 to piece))
        step()
        check(scheduler.previewBudgetExhausted(1))
    }

    fun largePiecesAllowHeadAndTailAndCountEachMissingPieceOnce() {
        val size = 32 * 1024 * 1024
        val scheduler = PieceScheduler(size)
        TorrentReadRef(TorrentFileRef("torrent", 0), 10L * size, 1, 1, Job(), release = {}).use { ref ->
            fun demand(piece: Int, verified: Boolean = false) {
                val waiter = PieceWaiter(ref, PieceUse.PROBE, 0, null, piece.toLong() * size, 1)
                waiter.key = PieceKey("torrent", 1, piece)
                scheduler.demand(waiter, size, verified)
                scheduler.remove(waiter)
            }
            demand(0)
            demand(9)
            demand(0)
            demand(1, verified = true)
            val error = assertThrows<PieceUnavailable> { demand(2) }
            assertEquals(PieceFailure.BUDGET, error.reason)
            scheduler.closeRef(ref.id)
            demand(2)
        }
    }
}
