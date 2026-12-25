package com.btplayer.app.engine.stream

import com.btplayer.app.engine.bt.TorrentReadRef

/** File-relative offsets must include the torrent file's (possibly unaligned) starting byte. */
internal fun TorrentReadRef.seekPiece(offset: Long?): Int? =
    offset?.takeIf { it in 0 until sizeBytes }?.let(::pieceAt)

/** [next] is the first byte still missing from this particular HTTP response. */
internal fun deliveredSeekTarget(target: Long?, start: Long, next: Long): Boolean =
    target != null && target >= start && target < next

/** Only continue a response across a seek while the same URL is live and no replacement GET has arrived. */
internal fun canContinueSeek(
    targetPiece: Int?, readingPiece: Int?, deliveredPiece: Int?,
    generation: Long, latestGetGeneration: Long, sameEpoch: Boolean, targetDelivered: Boolean = false,
): Boolean = sameEpoch && latestGetGeneration < generation && targetPiece != null &&
    (targetDelivered || targetPiece == readingPiece || targetPiece == deliveredPiece)

internal enum class StaleCommittedReadMode { OFF, CUT, REOPEN }

internal fun shouldRecoverCommittedRead(
    generation: Long,
    responseGeneration: Long?,
    latestGetGeneration: Long,
    playbackReady: Boolean,
    elapsedNs: Long,
    targetPiece: Int? = null,
    blockedPiece: Int? = null,
    targetDelivered: Boolean = false,
): Boolean = !targetDelivered && (targetPiece == null || targetPiece != blockedPiece) &&
    responseGeneration != null && responseGeneration < generation &&
    latestGetGeneration < generation && !playbackReady && elapsedNs >= STALE_BLOCKED_READ_GRACE_NS

/** A later seek can legitimately request the same offset before the reconnect window expires. */
internal class StaleReconnect(val offset: Long, val generation: Long, val cutAtNs: Long) {
    private var rejected = false

    // Called under ticketsLock. A cut alone is not a failure: mpv normally requests
    // the target range immediately after the obsolete reconnect receives 410.
    fun rejectIfStale(start: Long?, currentGeneration: Long, nowNs: Long): Boolean {
        if (!matches(start, currentGeneration, nowNs)) return false
        rejected = true
        return true
    }

    fun interruptedSeek(pendingGeneration: Long, latestGetGeneration: Long): Boolean =
        rejected && generation == pendingGeneration && latestGetGeneration < generation

    fun matches(start: Long?, currentGeneration: Long, nowNs: Long): Boolean =
        currentGeneration == generation && start == offset && nowNs - cutAtNs in 0 until 2_000_000_000L
}

/** Calls are serialized by the session owner (ticketsLock). */
internal class OncePerSeekGeneration {
    private var handled = -1L
    fun claim(generation: Long): Boolean {
        if (generation <= handled) return false
        handled = generation
        return true
    }
}
