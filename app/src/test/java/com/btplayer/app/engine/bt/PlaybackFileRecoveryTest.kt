package com.btplayer.app.engine.bt

class PlaybackFileRecoveryTest {
    fun manualRetryRecognizesPausedNativeHandleWithoutErrorCode() {
        check(needsNativeRestart(nativePaused = true, currentError = 0))
        check(needsNativeRestart(nativePaused = false, currentError = 2))
        check(!needsNativeRestart(nativePaused = false, currentError = 0))
    }

    fun fileAndTorrentSignalsShareOneBoundedRetry() {
        val recovery = PlaybackFileRecovery()
        recovery.signal(false, 2, 0)
        check(!recovery.due(5_000))
        recovery.signal(true, 2, 6_000)
        recovery.signal(false, 2, 6_010)
        recovery.signal(true, 11, 6_500)
        check(!recovery.take(6_999, true, true, 2, RecoveryPlayback.ACTIVE))
        check(recovery.take(7_000, true, true, 2, RecoveryPlayback.ACTIVE))
        check(!recovery.take(7_001, true, true, 2, RecoveryPlayback.ACTIVE))
        recovery.signal(true, 11, 8_000)
        check(!recovery.take(12_999, true, true, 11, RecoveryPlayback.ACTIVE))
        check(recovery.take(13_000, true, true, 0, RecoveryPlayback.ACTIVE))
        repeat(20) {
            recovery.signal(true, 11, 14_000L + it)
            check(!recovery.due(20_000))
        }
        check(recovery.attempts == 2)
        recovery.manualRun()
        recovery.signal(true, 2, 21_000)
        check(recovery.take(22_000, true, false, 2, RecoveryPlayback.ACTIVE))
        check(recovery.attempts == 1)
    }

    fun previewHandoffWaitsForPlaybackWithoutMovingTheDeadline() {
        val recovery = PlaybackFileRecovery()
        recovery.signal(true, 2, 0)
        for (time in listOf(1_000L, 2_000L, 3_000L)) {
            check(!recovery.take(time, true, true, 0, RecoveryPlayback.ABSENT))
            check(recovery.due(time) && recovery.attempts == 0)
        }
        recovery.signal(true, 11, 4_000)
        check(recovery.take(6_000, true, true, 0, RecoveryPlayback.ACTIVE))
        check(recovery.attempts == 1 && !recovery.due(6_001))

        recovery.signal(true, 11, 7_000)
        check(!recovery.due(11_999))
        check(!recovery.take(12_000, true, true, 11, RecoveryPlayback.ABSENT))
        recovery.signal(true, 2, 16_000)
        check(!recovery.take(17_001, true, true, 11, RecoveryPlayback.ACTIVE))
        check(!recovery.due(17_002) && recovery.attempts == 1)
    }

    fun handoffCancelsOnPausePolicyChangeOrNativeRecovery() {
        val recovery = PlaybackFileRecovery()
        fun checkCancelled(allowed: Boolean, paused: Boolean, error: Int, playback: RecoveryPlayback) {
            recovery.signal(true, 2, 0)
            check(!recovery.take(1_000, true, true, 2, RecoveryPlayback.ABSENT))
            check(!recovery.take(2_000, allowed, paused, error, playback))
            check(!recovery.take(2_100, true, true, 2, RecoveryPlayback.ACTIVE))
            check(recovery.attempts == 0)
        }
        checkCancelled(true, true, 0, RecoveryPlayback.PAUSED)
        checkCancelled(false, true, 2, RecoveryPlayback.ABSENT)
        checkCancelled(true, false, 0, RecoveryPlayback.ABSENT)
        checkCancelled(true, true, 13, RecoveryPlayback.ABSENT)
    }

    fun playbackRecoverySkipsPermanentErrorsAndStaleAlerts() {
        val recovery = PlaybackFileRecovery()
        for (code in listOf(null, 0, 5, 13, 28, 30)) {
            recovery.signal(true, code, 0)
            check(!recovery.due(1_000))
            recovery.signal(true, 2, 0)
            recovery.signal(false, code, 10)
            check(!recovery.due(1_000))
        }
        recovery.signal(true, 11, 0)
        check(!recovery.take(1_000, true, true, 28, RecoveryPlayback.ACTIVE))
        recovery.signal(true, 2, 0)
        check(!recovery.take(1_000, false, true, 2, RecoveryPlayback.ACTIVE))
        check(!recovery.take(1_001, true, true, 2, RecoveryPlayback.ACTIVE))
        recovery.signal(true, 2, 0)
        check(!recovery.take(1_000, true, false, 0, RecoveryPlayback.ACTIVE))
        recovery.signal(true, 2, 0)
        recovery.cancel()
        check(!recovery.due(1_000))
        recovery.signal(true, 2, 0)
        check(!recovery.take(6_001, true, true, 2, RecoveryPlayback.ACTIVE))
        check(recovery.attempts == 0)
    }
}
