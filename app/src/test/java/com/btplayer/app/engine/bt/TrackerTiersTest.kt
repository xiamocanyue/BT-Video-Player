package com.btplayer.app.engine.bt

import com.btplayer.app.core.model.UserRunIntent
import com.btplayer.app.engine.assertEquals

class TrackerTiersTest {
    fun flattensPublicAndUnknownButPreservesPrivateTiers() {
        val original = listOf(0, 1, 1, 3)
        assertEquals(listOf(0, 0, 0, 0), trackerTiersFor(false, 4, original))
        assertEquals(listOf(0, 0, 0, 0), trackerTiersFor(null, 4, original))
        assertEquals(original, trackerTiersFor(true, 4, original))
    }

    fun restoreWaitsForPolicyAndFileChecksThenAnnouncesOnce() {
        val announce = RestoreAnnounce()
        check(!announce.takeIfReady(true, true, false, 0))
        announce.onRestore(false, UserRunIntent.RUN)
        check(!announce.takeIfReady(running = false, downloading = true, finished = false, peers = 0))
        check(!announce.takeIfReady(running = true, downloading = false, finished = false, peers = 0))
        check(announce.takeIfReady(true, true, false, 0))
        check(!announce.takeIfReady(true, true, false, 0))
    }

    fun restoreSkipsPrivatePausedCompleteAndConnectedTasks() {
        for (privacy in listOf(true, false, null)) {
            for (intent in UserRunIntent.entries) {
                val announce = RestoreAnnounce()
                announce.onRestore(privacy, intent)
                assertEquals(privacy == false && intent == UserRunIntent.RUN, announce.pending)
            }
        }
        val announce = RestoreAnnounce()
        announce.onRestore(false, UserRunIntent.RUN)
        check(!announce.takeIfReady(true, true, true, 0) && !announce.pending)
        announce.onRestore(false, UserRunIntent.RUN)
        check(!announce.takeIfReady(true, true, false, 1) && !announce.pending)
        announce.onRestore(false, UserRunIntent.RUN)
        announce.cancel()
        check(!announce.takeIfReady(true, true, false, 0))
    }

    fun onlyMultiTrackerPrivateTorrentsRequireSequentialAnnounce() {
        assertEquals(false, requiresSequentialAnnounce(false, 40))
        assertEquals(false, requiresSequentialAnnounce(true, 0))
        assertEquals(false, requiresSequentialAnnounce(true, 1))
        assertEquals(true, requiresSequentialAnnounce(true, 2))
    }
}
