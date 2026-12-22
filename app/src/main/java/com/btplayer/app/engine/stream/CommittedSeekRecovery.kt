package com.btplayer.app.engine.stream

internal enum class StaleCommittedReadMode { OFF, CUT, REOPEN }

internal fun shouldRecoverCommittedRead(
    generation: Long,
    responseGeneration: Long?,
    latestGetGeneration: Long,
    playbackReady: Boolean,
    elapsedNs: Long,
): Boolean = responseGeneration != null && responseGeneration < generation &&
    latestGetGeneration < generation && !playbackReady && elapsedNs >= STALE_BLOCKED_READ_GRACE_NS

/** A later seek can legitimately request the same offset before the reconnect window expires. */
internal data class StaleReconnect(val offset: Long, val generation: Long, val cutAtNs: Long) {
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
