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
        // With multiple deadlines, only interrupt prefetch after a productive retry stalls near the end.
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
