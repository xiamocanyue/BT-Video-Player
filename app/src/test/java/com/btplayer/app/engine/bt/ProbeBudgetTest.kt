package com.btplayer.app.engine.bt

import com.btplayer.app.core.model.TorrentFileRef
import com.btplayer.app.engine.assertEquals
import com.btplayer.app.engine.assertThrows
import com.btplayer.app.engine.player.IndexedContainer
import kotlinx.coroutines.Job

class ProbeBudgetTest {
    fun probeAllowsLocatedIndexButBoundsOtherReads() = kotlinx.coroutines.runBlocking {
        val size = 256 * 1024
        val fileSize = size * 256L
        assertEquals(videoBookends(0, fileSize, size), videoStartupRanges(0, fileSize, size, 0L until fileSize))
        for (indexBytes in listOf(5_946_010, 512 * 1024, 40 * 1024 * 1024)) {
            val index = com.btplayer.app.engine.player.ContainerSeekIndex(fileSize) { offset, count ->
                check(count == 8)
                java.nio.ByteBuffer.allocate(8).apply {
                    if (offset == 0L) putInt(32).put("ftyp".encodeToByteArray())
                    else putInt(indexBytes).put("moov".encodeToByteArray())
                }.array()
            }.locate(IndexedContainer.MP4)!!
            val scheduler = PieceScheduler(size)
            TorrentReadRef(TorrentFileRef("torrent", 0), fileSize, 1, 1, Job(), release = {}).use { ref ->
                scheduler.openPlayback(1, 0, 255, videoBookends(0, fileSize, size))
                scheduler.updatePlaybackStartup(1, videoStartupRanges(0, fileSize, size, index, container = IndexedContainer.MP4))
                fun read(piece: Int) {
                    val waiter = PieceWaiter(ref, PieceUse.PROBE, 0, null, piece.toLong() * size, 1)
                    waiter.key = PieceKey("torrent", 1, piece)
                    scheduler.demand(waiter, size, false)
                    scheduler.remove(waiter)
                }
                for (piece in 0..(index.last / size).toInt()) read(piece)
                for (piece in 200..215) read(piece)
                val failure = assertThrows<PieceUnavailable> { read(216) }
                assertEquals(PieceFailure.BUDGET, failure.reason)
            }
        }
    }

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
