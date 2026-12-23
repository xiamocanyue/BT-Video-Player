package com.btplayer.app.engine.stream

import com.btplayer.app.engine.bt.PieceSlice
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking

private const val SECOND_NS = 1_000_000_000L

internal fun verifiedReadsLeaveTheNetworkWaitWithoutCancellingDelivery() = runBlocking {
    val pending = CompletableDeferred<PieceSlice>()
    val blocked = LocalRangeServer.BlockedRead(24, pending)
    check(blocked.waiting)
    check(blocked.stillMissing { it == 24 })
    check(!blocked.stillMissing { false })
    check(!blocked.waiting && pending.isActive)
    check(!blocked.stillMissing { error("verified piece queried again") })
    check(pending.complete(PieceSlice(byteArrayOf(24), 0, 1)))
    check(pending.await().bytes.single().toInt() == 24)
}

internal fun completedReadsAreNotCutDuringASeekRecheck() = runBlocking {
    val pending = CompletableDeferred<PieceSlice>()
    val blocked = LocalRangeServer.BlockedRead(23, pending)
    check(!blocked.stillMissing {
        pending.complete(PieceSlice(byteArrayOf(23), 0, 1))
        true
    })
    check(!blocked.waiting && !pending.isCancelled)
    check(!blocked.stillMissing { error("completed read queried again") })
}

/** V7-37: decision function that cancels a stale response whose mpv stream thread is stuck waiting for a piece. */
internal fun staleBlockedReadCancelsOnlyWhenWaitingPastGrace() {
    // Older generation, waiting since t=0, newer generation published at t=0: cancelled once the grace period is up.
    check(!shouldCancelStaleBlockedRead(1, 0L, 2, 0L, SECOND_NS - 1))
    check(shouldCancelStaleBlockedRead(1, 0L, 2, 0L, SECOND_NS))
    // Already waiting 20 s when the new generation appears: the grace period still counts from the new generation.
    check(!shouldCancelStaleBlockedRead(1, -20 * SECOND_NS, 2, 5 * SECOND_NS, 5 * SECOND_NS + SECOND_NS / 2))
    check(shouldCancelStaleBlockedRead(1, -20 * SECOND_NS, 2, 5 * SECOND_NS, 6 * SECOND_NS))
    // A new wait that starts after the new generation counts from its own start.
    check(!shouldCancelStaleBlockedRead(1, 3 * SECOND_NS, 2, 0L, 3 * SECOND_NS + SECOND_NS / 2))
    check(shouldCancelStaleBlockedRead(1, 3 * SECOND_NS, 2, 0L, 4 * SECOND_NS))
    // Writing cached data (not waiting for a piece) is never cancelled here.
    check(!shouldCancelStaleBlockedRead(1, null, 2, 0L, 100 * SECOND_NS))
    // A response of the same or a newer generation is not stale.
    check(!shouldCancelStaleBlockedRead(2, 0L, 2, 0L, 100 * SECOND_NS))
    check(!shouldCancelStaleBlockedRead(3, 0L, 2, 0L, 100 * SECOND_NS))
}
