package com.btplayer.app.engine.bt

internal fun trackerTiersFor(isPrivate: Boolean?, trackerCount: Int, original: List<Int>): List<Int> =
    if (isPrivate == true) original else List(trackerCount) { 0 }

/**
 * announce_to_all_trackers/tiers are session-wide. Only a private torrent with several trackers needs the
 * BEP 12 one-at-a-time order; a single passkey tracker is announced the same way either way, so it must not
 * slow down every public magnet in the session.
 */
internal fun requiresSequentialAnnounce(isPrivate: Boolean, trackerCount: Int): Boolean =
    isPrivate && trackerCount >= 2
