package com.btplayer.app.engine.bt

import com.btplayer.app.engine.assertEquals

class TrackerTiersTest {
    fun flattensPublicAndUnknownButPreservesPrivateTiers() {
        val original = listOf(0, 1, 1, 3)
        assertEquals(listOf(0, 0, 0, 0), trackerTiersFor(false, 4, original))
        assertEquals(listOf(0, 0, 0, 0), trackerTiersFor(null, 4, original))
        assertEquals(original, trackerTiersFor(true, 4, original))
    }

    fun onlyMultiTrackerPrivateTorrentsRequireSequentialAnnounce() {
        assertEquals(false, requiresSequentialAnnounce(false, 40))
        assertEquals(false, requiresSequentialAnnounce(true, 0))
        assertEquals(false, requiresSequentialAnnounce(true, 1))
        assertEquals(true, requiresSequentialAnnounce(true, 2))
    }
}
