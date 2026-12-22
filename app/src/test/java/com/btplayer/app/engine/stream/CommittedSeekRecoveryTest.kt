package com.btplayer.app.engine.stream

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
