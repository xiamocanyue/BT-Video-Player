package com.btplayer.app.engine.source

import com.btplayer.app.core.model.CoverRef
import com.btplayer.app.engine.assertEquals

class SourceCoverTest {
    fun coverCacheKeyIsStableIsolatedAndRedacted() {
        val ref = CoverRef("fixture/site", "https://example.com/image?private=value")
        val key = sourceCoverCacheKey(ref, "r1")
        assertEquals(key, sourceCoverCacheKey(ref, "r1"))
        check(key != sourceCoverCacheKey(ref.copy(sourceId = "other/site"), "r1"))
        check(key != sourceCoverCacheKey(ref, "r2"))
        check("private" !in key && "example.com" !in key && "fixture/site" !in key)
    }
}
