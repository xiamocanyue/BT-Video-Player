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
        check(!recovery.take(6_999, true, true, 2))
        check(recovery.take(7_000, true, true, 2))
        check(!recovery.take(7_001, true, true, 2))
        recovery.signal(true, 11, 8_000)
        check(!recovery.take(12_999, true, true, 11))
        check(recovery.take(13_000, true, true, 0))
        repeat(20) {
            recovery.signal(true, 11, 14_000L + it)
            check(!recovery.due(20_000))
        }
        check(recovery.attempts == 2)
        recovery.manualRun()
        recovery.signal(true, 2, 21_000)
        check(recovery.take(22_000, true, false, 2))
        check(recovery.attempts == 1)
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
        check(!recovery.take(1_000, true, true, 28))
        recovery.signal(true, 2, 0)
        check(!recovery.take(1_000, false, true, 2))
        check(!recovery.take(1_001, true, true, 2))
        recovery.signal(true, 2, 0)
        check(!recovery.take(1_000, true, false, 0))
        recovery.signal(true, 2, 0)
        recovery.cancel()
        check(!recovery.due(1_000))
        recovery.signal(true, 2, 0)
        check(!recovery.take(6_001, true, true, 2))
        check(recovery.attempts == 0)
    }
}
