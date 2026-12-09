package com.btplayer.app.engine.stream

private const val SECOND_NS = 1_000_000_000L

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
