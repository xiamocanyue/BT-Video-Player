package com.btplayer.app.engine.bt

import com.btplayer.app.core.model.UserRunIntent

internal fun trackerTiersFor(isPrivate: Boolean?, trackerCount: Int, original: List<Int>): List<Int> =
    if (isPrivate == true) original else List(trackerCount) { 0 }

/**
 * announce_to_all_trackers/tiers are session-wide. Only a private torrent with several trackers needs the
 * BEP 12 one-at-a-time order; a single passkey tracker is announced the same way either way, so it must not
 * slow down every public magnet in the session.
 */
internal fun requiresSequentialAnnounce(isPrivate: Boolean, trackerCount: Int): Boolean =
    isPrivate && trackerCount >= 2

/** One opportunity per restored download. Never re-arm on a screen change or ordinary resume. */
internal class RestoreAnnounce {
    var pending = false
        private set

    fun onRestore(isPrivate: Boolean?, intent: UserRunIntent) {
        pending = isPrivate == false && intent == UserRunIntent.RUN
    }

    fun cancel() {
        pending = false
    }

    fun takeIfReady(running: Boolean, downloading: Boolean, finished: Boolean, peers: Int): Boolean {
        if (!pending) return false
        if (finished || peers > 0) {
            cancel()
            return false
        }
        // Network policy may still block the task, or libtorrent may be checking the resume data.
        if (!running || !downloading) return false
        cancel()
        return true
    }
}
