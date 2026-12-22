package com.btplayer.app.engine.player

import com.btplayer.app.domain.PlaybackPhase

internal fun playbackPhaseForSnapshot(
    snapshot: BackendSnapshot, userPaused: Boolean, focusPaused: Boolean, waitingForPiece: Boolean,
): PlaybackPhase = when {
    snapshot.ended -> PlaybackPhase.ENDED
    userPaused || focusPaused -> PlaybackPhase.PAUSED
    snapshot.reopening || !snapshot.loaded || snapshot.buffering || waitingForPiece -> PlaybackPhase.BUFFERING
    else -> PlaybackPhase.PLAYING
}

internal enum class PlaybackProblem { OPEN_TIMEOUT, REOPEN_TIMEOUT, BACKEND_ERROR, INTERRUPTED_STREAM }

internal fun interruptedEnd(positionMs: Long, durationMs: Long?, readFailed: Boolean): Boolean =
    readFailed && durationMs != null && durationMs - positionMs > 5_000L

/** A stalled position matters only while an actual stream read is waiting for data. */
internal class PlaybackClock {
    private var position = -1L
    private var since = 0L

    fun stalled(now: Long, positionMs: Long): Boolean {
        if (positionMs != position) {
            position = positionMs
            since = now
        }
        return now - since >= 1_000L
    }
}

/** A terminal event clears mpv's loaded flag. Only a pending open owns a startup timer. */
internal fun playbackProblem(
    snapshot: BackendSnapshot, loadedOnce: Boolean, elapsedMs: Long,
): PlaybackProblem? = when {
    snapshot.ended -> null
    snapshot.failed -> PlaybackProblem.BACKEND_ERROR
    elapsedMs <= 30_000L -> null
    snapshot.reopening -> PlaybackProblem.REOPEN_TIMEOUT
    !loadedOnce && !snapshot.loaded -> PlaybackProblem.OPEN_TIMEOUT
    else -> null
}

internal fun shouldRetryStream(
    problem: PlaybackProblem,
    nativeError: Int?,
    recentReadFailure: Boolean,
    waitingForPiece: Boolean = false,
): Boolean =
    waitingForPiece || problem != PlaybackProblem.BACKEND_ERROR || recentReadFailure ||
        nativeError == -13 || nativeError == -17 // mpv loading failed / unrecognized input

/**
 * Ordinary missing BT pieces must keep BUFFERING and the current Surface, never triggering
 * software or system MediaPlayer fallback.
 */
internal fun shouldResumeAfterPieceReady(
    wasWaitingForPiece: Boolean,
    pieceNowVerified: Boolean,
    userPaused: Boolean,
    focusPaused: Boolean,
): Boolean = wasWaitingForPiece && pieceNowVerified && !userPaused && !focusPaused

internal fun fallbackEngine(engine: PlaybackEngine?, streaming: Boolean): PlaybackEngine? = when {
    engine == PlaybackEngine.LIBMPV_HARDWARE -> PlaybackEngine.LIBMPV_SOFTWARE
    engine == PlaybackEngine.LIBMPV_SOFTWARE && !streaming -> PlaybackEngine.ANDROID_MEDIA_PLAYER
    else -> null
}

internal class StreamRetries {
    private var attempt = 0
    private var nextMs: Long? = null
    private var resumedAt: Long? = null

    /** Delays are checked from the monitor. Never sleep while holding the controller lock. */
    fun schedule(now: Long): Long? {
        resumedAt = null
        val pending = nextMs
        if (pending != null) return pending
        val delay = delays.getOrNull(attempt) ?: return null
        attempt++
        return (now + delay).also { nextMs = it }
    }

    fun started() { nextMs = null }

    fun observe(positionMs: Long, playing: Boolean) {
        nextMs = null
        if (!playing) {
            resumedAt = null
            return
        }
        val start = resumedAt ?: positionMs.also { resumedAt = it }
        if (positionMs - start >= 10_000L) attempt = 0
    }

    private companion object { val delays = longArrayOf(1_000L, 2_000L, 4_000L) }
}
