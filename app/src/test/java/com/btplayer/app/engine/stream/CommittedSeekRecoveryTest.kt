package com.btplayer.app.engine.stream

import com.btplayer.app.core.model.TorrentFileRef
import com.btplayer.app.engine.bt.TorrentReadRef
import kotlinx.coroutines.Job

internal fun samePieceSeekRetainsCommittedRead() {
    val ref = TorrentReadRef(TorrentFileRef("fixture", 1), 1000, 1, 1, Job(),
        fileOffset = 240, pieceLength = 256, release = {})
    ref.use {
        check(it.seekPiece(null) == null && it.seekPiece(-1) == null && it.seekPiece(1000) == null)
        check(it.seekPiece(15) == 0 && it.seekPiece(16) == 1 && it.seekPiece(271) == 1)
        val second = 1_000_000_000L
        check(!shouldRecoverCommittedRead(5, 3, 3, false, 10 * second, it.seekPiece(271), 1))
        check(shouldRecoverCommittedRead(6, 3, 3, false, second, it.seekPiece(272), 1))
    }
}

internal fun committedSeekInsideDeliveredBytesKeepsTheWaitingResponse() {
    // The 29 s keyframe was sent but decoding at 29.9 s still needs the next piece.
    val target = 255_774L
    val blocked = 262_144L
    val delivered = deliveredSeekTarget(target, 13_344L, blocked)
    check(delivered)
    check(!shouldRecoverCommittedRead(2, 0, 0, false, 1_500_000_000L, 0, 1, delivered))
    check(canContinueSeek(0, 2, 1, 2, 0, true, delivered))
    check(!canContinueSeek(0, 2, 1, 2, 2, true, delivered))
    check(!canContinueSeek(0, 2, 1, 2, 0, false, delivered))
    // A different GET starting after the keyframe cannot claim to have delivered it.
    val unrelated = deliveredSeekTarget(target, target + 1, blocked)
    check(!unrelated)
    check(shouldRecoverCommittedRead(2, 0, 0, false, 1_500_000_000L, 0, 1, unrelated))
}

internal fun deliveredSeekRangeIsHalfOpenAndResponseRelative() {
    val start = 1L shl 33
    val end = start + 8192
    check(!deliveredSeekTarget(null, start, end))
    check(!deliveredSeekTarget(start - 1, start, end))
    check(!deliveredSeekTarget(start, start, start))
    check(deliveredSeekTarget(start, start, end))
    check(deliveredSeekTarget(end - 1, start, end))
    check(!deliveredSeekTarget(end, start, end))
    check(!deliveredSeekTarget(end + 1, start, end))
}

internal fun continuationStopsAtReplacementOrEpochChange() {
    check(canContinueSeek(3, 3, 2, 5, 4, true))
    check(canContinueSeek(3, 4, 3, 5, 4, true))
    check(!canContinueSeek(3, 4, 3, 5, 5, true))
    check(!canContinueSeek(3, 3, 2, 5, 4, false))
    check(!canContinueSeek(null, null, null, 5, 4, true))
    check(!canContinueSeek(2, 4, 3, 5, 4, true))
}

internal fun committedReadRecoveryRequiresAllConditions() {
    val second = 1_000_000_000L
    check(shouldRecoverCommittedRead(8, 7, 7, false, second))
    check(!shouldRecoverCommittedRead(8, 8, 7, false, second))
    check(!shouldRecoverCommittedRead(8, 7, 8, false, second))
    check(!shouldRecoverCommittedRead(8, 7, 7, false, second - 1))
    check(!shouldRecoverCommittedRead(8, 7, 7, true, second)) // Small in-buffer seek.
    check(!shouldRecoverCommittedRead(8, null, 7, false, second)) // Old response is not waiting.
}

internal fun rejectedReconnectWithoutTargetGetInterruptsOnlyItsSeek() {
    val stale = StaleReconnect(327_680, generation = 5, cutAtNs = 100)
    check(!stale.interruptedSeek(5, 4))
    check(stale.rejectIfStale(327_680, 5, 101))
    check(stale.interruptedSeek(5, 4))
    check(!stale.interruptedSeek(6, 4))
    check(!stale.interruptedSeek(5, 5))
    check(!stale.interruptedSeek(5, 6))
    // A delayed second reconnect must not invalidate a successful replacement GET.
    check(stale.rejectIfStale(327_680, 5, 102))
    check(!stale.interruptedSeek(5, 5))
}

internal fun unrelatedRequestsDoNotSignalAnInterruptedSeek() {
    val stale = StaleReconnect(393_216, generation = 3, cutAtNs = 100)
    check(!stale.rejectIfStale(null, 3, 101))
    check(!stale.rejectIfStale(485_730, 3, 101))
    check(!stale.rejectIfStale(393_216, 4, 101))
    check(!stale.rejectIfStale(393_216, 3, 2_000_000_100))
    check(!stale.interruptedSeek(3, 2))
}

internal fun staleReconnectRequiresSameOffsetWithinWindow() {
    val cutAt = 100L
    val rejected = StaleReconnect(4100, generation = 8, cutAtNs = cutAt)
    check(rejected.matches(4100, 8, cutAt))
    check(rejected.matches(4100, 8, cutAt + 1_999_999_999))
    check(!rejected.matches(4101, 8, cutAt))
    check(!rejected.matches(null, 8, cutAt))
    check(!rejected.matches(4100, 8, cutAt + 2_000_000_000))
    // Dragging right back to the interrupted offset is a new request, even within two seconds.
    check(!rejected.matches(4100, 9, cutAt + 126_000_000))
}

internal fun reopensAtMostOncePerSeek() {
    val recovery = OncePerSeekGeneration()
    check(recovery.claim(3))
    check(!recovery.claim(3))
    check(recovery.claim(4))
    check(!recovery.claim(3))
    check(!recovery.claim(4))
}
