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
