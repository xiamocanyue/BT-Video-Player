package com.btplayer.app.engine.source

import com.btplayer.app.core.model.CoverRef
import com.btplayer.app.domain.MediaDetail
import com.btplayer.app.engine.assertEquals

class WorkProfileTest {
    fun keepsTheFirstProfileAndFillsOnlyMissingFields() {
        val first = MediaDetail("one/source", "1", "First", "ABC-123", actorNames = listOf("First actor"))
        val cover = CoverRef("two/source", "https://fixture.example/p.jpg")
        val later = MediaDetail("two/source", "2", "Later", "ABC-123", cover,
            releaseDate = "2026-12-01", actorNames = listOf("Later actor"))
        val profile = mergeWorkProfile(first, later)
        assertEquals("First", profile.title)
        assertEquals("one/source", profile.sourceId)
        assertEquals(cover, profile.coverRef)
        assertEquals("2026-12-01", profile.releaseDate)
        assertEquals(listOf("First actor"), profile.actorNames)
    }
}
