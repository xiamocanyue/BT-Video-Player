package com.btplayer.app.engine.source

import com.btplayer.app.domain.MagnetCandidate
import com.btplayer.app.engine.assertEquals
import com.btplayer.app.core.model.normalizeInfoHash

class CodeMagnetTest {
    fun multipartTitlesMatchOnlyTheRequestedPart() {
        val item = MagnetCandidate("", title = "[1pondo 123456 002] title", code = "1PONDO-123456_001")
        check(item.matchesWorkCode("1PONDO-123456_002"))
        check(!item.matchesWorkCode("1PONDO-123456_001"))
        check(!item.matchesWorkCode("1PONDO-123456"))
        check(item.copy(title = "1pondo.123456.002.mp4").matchesWorkCode("1PONDO-123456_002"))
        val spaced = item.copy(title = "[1pondo-123456 - 002].mkv")
        check(spaced.matchesWorkCode("1PONDO-123456_002"))
        check(!spaced.matchesWorkCode("1PONDO-123456_001"))
        check(!spaced.matchesWorkCode("1PONDO-123456"))
    }

    fun matchesAllTitleTokensAndMergesHashAliases() {
        val tagged = MagnetCandidate("", title = "[ABC-123] HDR10+ CD02", code = "HDR-10")
        check(tagged.matchesWorkCode("ABC-123"))
        check(!tagged.matchesWorkCode("HDR-10"))
        check(!tagged.matchesWorkCode("CD-02"))
        check(tagged.copy(title = "CD-02 HDR10").matchesWorkCode("CD-02"))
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
