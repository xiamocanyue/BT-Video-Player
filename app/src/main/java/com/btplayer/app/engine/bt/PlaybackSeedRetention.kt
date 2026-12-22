package com.btplayer.app.engine.bt

/**
 * Temporarily narrowing the wanted pieces can make an unfinished torrent look complete.
 * The session-wide setting must stay disabled until every task has restored its picker.
 * All calls run on the torrent coordinator's serial dispatcher.
 */
internal class PlaybackSeedRetention(
    private val closesRedundant: () -> Boolean,
    private val setCloseRedundant: (Boolean) -> Unit,
) {
    enum class Reason { PLAYBACK_WINDOW, TAIL_RETRY }

    private data class Hold(val id: Long, val reason: Reason)

    private val held = mutableSetOf<Hold>()
    private var restore = false

    fun applyPriorities(id: Long, recovering: Boolean, reason: Reason = Reason.TAIL_RETRY, update: () -> Unit) {
        if (!recovering && held.isEmpty()) return update()
        val key = Hold(id, reason)
        if (recovering) {
            if (held.isEmpty()) {
                restore = closesRedundant()
                if (restore) setCloseRedundant(false)
            }
            held.add(key)
        }
        var applied = false
        try {
            update()
            applied = true
        } finally {
            // Restoring priorities can itself overlap the end of a different restriction.
            if (!recovering || !applied) release(key)
        }
    }

    private fun release(key: Hold) {
        if (key !in held) return
        if (held.size == 1 && restore) setCloseRedundant(true)
        held.remove(key)
    }

    fun release(id: Long) {
        for (reason in Reason.entries) release(Hold(id, reason))
    }

    fun reset() {
        if (held.isNotEmpty() && restore) setCloseRedundant(true)
        held.clear()
    }
}
