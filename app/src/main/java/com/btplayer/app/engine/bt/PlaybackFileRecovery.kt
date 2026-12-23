package com.btplayer.app.engine.bt

// A native disk failure may leave the handle paused after its error code has cleared.
internal fun needsNativeRestart(nativePaused: Boolean, currentError: Int) = nativePaused || currentError != 0

internal enum class RecoveryPlayback { ABSENT, PAUSED, ACTIVE }

/** Owned by one native handle. Android ENOENT/EAGAIN are considered only after a FILE_ERROR. */
internal class PlaybackFileRecovery {
    private var retryAtMs: Long? = null
    var attempts = 0
        private set

    fun signal(fileError: Boolean, code: Int?, nowMs: Long) {
        if (!transient(code)) {
            cancel()
        } else if (fileError && attempts < 2 && retryAtMs == null) {
            // A FILE_ERROR and TORRENT_ERROR pair must not trigger two retries or postpone the first.
            retryAtMs = nowMs + if (attempts == 0) 1_000L else 5_000L
        }
    }

    fun cancel() {
        retryAtMs = null
    }

    fun manualRun() {
        cancel()
        attempts = 0
    }

    fun due(nowMs: Long): Boolean = retryAtMs?.let { nowMs >= it } == true

    fun take(
        nowMs: Long, allowed: Boolean, nativePaused: Boolean, currentError: Int, playback: RecoveryPlayback,
    ): Boolean {
        val deadline = retryAtMs ?: return false
        if (nowMs < deadline) return false
        val retryable = allowed && nowMs - deadline <= 5_000L &&
            needsNativeRestart(nativePaused, currentError) && (currentError == 0 || transient(currentError))
        // Preview can close before playback registers its reference. Keep the original
        // deadline while waiting so maintenance ticks cannot extend the retry window.
        if (retryable && playback == RecoveryPlayback.ABSENT) return false
        cancel()
        if (!retryable || playback != RecoveryPlayback.ACTIVE) return false
        attempts++
        return true
    }

    private fun transient(code: Int?) = code == 2 || code == 11
}
