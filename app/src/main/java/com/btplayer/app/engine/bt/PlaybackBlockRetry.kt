package com.btplayer.app.engine.bt

/** One per torrent. A few blocks arriving from a slow peer can keep a fully reserved piece stuck. */
internal class PlaybackBlockRetry {
    private var readNs: Long? = null
    private var previousNs = 0L
    private var previousBlocks = 0
    private var slowSinceNs = 0L
    private var tailSinceNs: Long? = null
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
        ) {
            slowSinceNs = nowNs
            tailSinceNs = null
        }

        // libtorrent can release a slow peer's reservation before a busy alternative picks it up.
        // Keep timing an already observed tail through that gap only while no blocks have arrived.
        val remaining = total - received
        val releasedTail = tailSinceNs != null && gain == 0 && remaining in 1..MAX_TAIL_BLOCKS &&
            requested in 0 until remaining
        if (total < MIN_BLOCKS || received !in 1 until total || (availablePeers ?: 0) < 2 ||
            (requested != remaining && !releasedTail)
        ) {
            slowSinceNs = nowNs
            tailSinceNs = null
            return false
        }
        // Near completion, requeueing deadlines alone leaves the last reservations with a slow peer.
        // Require consecutive eligible samples so a late second source cannot trigger instant isolation.
        val age = nowNs - startedNs
        if (age !in 0L..23 * SECOND_NS || attempts >= 2) return false
        val stalledTail = remaining <= MAX_TAIL_BLOCKS
        if (stalledTail) {
            val since = tailSinceNs ?: nowNs
            tailSinceNs = since
            if (nowNs - since < 2 * SECOND_NS) return false
        } else {
            tailSinceNs = null
            if (age < 6 * SECOND_NS || nowNs - slowSinceNs < 3 * SECOND_NS) return false
        }

        // The next blocked piece can follow immediately after a successful recovery. Keep the
        // full cooldown for repeated attempts on this read and for normal deadline refreshes.
        val cooldown = if (stalledTail && attempts == 0) 3 * SECOND_NS else 8 * SECOND_NS
        if (lastRetryNs?.let { nowNs - it < cooldown } == true) return false
        retryTailOnly = stalledTail || (attempts == 1 && total - received <= total / 4 &&
            (received - blocksAtRetry).toLong() * SECOND_NS > SLOW_BLOCKS_PER_SECOND * (nowNs - checkNotNull(lastRetryNs)))
        blocksAtRetry = received
        attempts++
        lastRetryNs = nowNs
        return true
    }

    private companion object {
        const val SECOND_NS = 1_000_000_000L
        const val MAX_TAIL_BLOCKS = 16 // 256 KiB with 16 KiB blocks
        const val MIN_BLOCKS = 512 // 8 MiB with 16 KiB blocks
        const val SLOW_BLOCKS_PER_SECOND = 4 // 64 KiB/s
    }
}
