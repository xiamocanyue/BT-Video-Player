package com.btplayer.app.engine.source

import com.btplayer.app.domain.MagnetCandidate
import com.btplayer.app.engine.assertEquals
import com.btplayer.app.core.model.normalizeInfoHash

class CodeMagnetTest {
    fun matchesAllTitleTokensAndMergesHashAliases() {
        val hash = "ab".repeat(20)
        val candidate = MagnetCandidate("magnet:?xt=urn:btih:$hash", infoHash = hash, title = "XYZ-900 + ABC-123",
            sourceIds = setOf("one/source"), seeders = 5, code = "XYZ-900")
        val base32 = "VOV2XK5LVOV2XK5LVOV2XK5LVOV2XK5L"
        assertEquals(hash.uppercase(), normalizeInfoHash(base32))
        val duplicate = candidate.copy(infoHash = base32, sourceIds = setOf("two/source"), seeders = 12)
        check(candidate.matchesWorkCode("ABC-123"))
        check(!candidate.copy(title = "ABC-1234", code = "ABC-123").matchesWorkCode("ABC-123"))
        val result = mergeMagnetCandidates(listOf(candidate, duplicate)).single()
        assertEquals(hash.uppercase(), result.infoHash)
        assertEquals(setOf("one/source", "two/source"), result.sourceIds)
        assertEquals(12, result.seeders)
    }
}
