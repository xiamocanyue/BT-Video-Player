package com.btplayer.app.engine.bt

/** One per torrent. A few blocks arriving from a slow peer can keep a fully reserved piece stuck. */
internal class PlaybackBlockRetry {
    private var readNs: Long? = null
    private var previousNs = 0L
    private var previousBlocks = 0
    private var slowSinceNs = 0L
    private var attempts = 0
    private var blocksAtRetry = 0
    var retryTailOnly = false
        private set
    private var lastRetryNs: Long? = null

    fun shouldRetry(
        startedNs: Long, nowNs: Long, received: Int, total: Int, requested: Int, availablePeers: Int?,
    ): Boolean {
        val newRead = readNs != startedNs
        if (newRead) {
            readNs = startedNs
            attempts = 0
        }
        val elapsedNs = nowNs - previousNs
        val gain = received - previousBlocks
        previousNs = nowNs
        previousBlocks = received
        // A new read, gaps in sampling, failed verification or a healthy transfer restart observation.
        if (newRead || elapsedNs !in 1L..2_500_000_000L || gain < 0 ||
            gain.toLong() * SECOND_NS > SLOW_BLOCKS_PER_SECOND * elapsedNs
        ) slowSinceNs = nowNs

        // Reassignment can only help when every remaining block has been requested and an alternative exists.
        if (total < MIN_BLOCKS || received !in 1 until total || requested != total - received ||
            (availablePeers ?: 0) < 2
        ) {
            slowSinceNs = nowNs
            return false
        }
        if (nowNs - startedNs !in 6 * SECOND_NS..23 * SECOND_NS ||
            nowNs - slowSinceNs < 3 * SECOND_NS || attempts >= 2 ||
            lastRetryNs?.let { nowNs - it < 8 * SECOND_NS } == true
        ) return false
        // Only interrupt prefetch if the first retry beat the slow rate but left a stalled tail.
        retryTailOnly = attempts == 1 && total - received <= total / 4 &&
            (received - blocksAtRetry).toLong() * SECOND_NS > SLOW_BLOCKS_PER_SECOND * (nowNs - checkNotNull(lastRetryNs))
        blocksAtRetry = received
        attempts++
        lastRetryNs = nowNs
        return true
    }

    private companion object {
        const val SECOND_NS = 1_000_000_000L
        const val MIN_BLOCKS = 512 // 8 MiB with 16 KiB blocks
        const val SLOW_BLOCKS_PER_SECOND = 4 // 64 KiB/s
    }
}

/**
 * Closing redundant connections is a session-wide setting. The coordinator serializes updates
 * and restores the previous value after the last temporary single-piece window ends.
 */
internal class PlaybackSeedRetention(
    private val closesRedundant: () -> Boolean,
    private val setCloseRedundant: (Boolean) -> Unit,
) {
    private val held = mutableSetOf<Long>()
    private var restore = false

    fun applyPriorities(id: Long, recovering: Boolean, update: () -> Unit) {
        if (recovering) hold(id)
        var applied = false
        try {
            update()
            applied = true
        } finally {
            // Restore normal priorities before allowing libtorrent to close full seeds again.
            if (!recovering || !applied) release(id)
        }
    }

    private fun hold(id: Long) {
        if (held.isEmpty()) {
            restore = closesRedundant()
            if (restore) setCloseRedundant(false)
        }
        held.add(id)
    }

    fun release(id: Long) {
        if (id !in held) return
        if (held.size == 1 && restore) setCloseRedundant(true)
        held.remove(id)
    }

    fun reset() {
        if (held.isNotEmpty() && restore) setCloseRedundant(true)
        held.clear()
    }
}
