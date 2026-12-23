package com.btplayer.app.engine.source

import com.btplayer.app.engine.assertEquals

class WorkCodeTest {
    fun searchAcceptsOneUniqueCodeAndKeepsMultipartNumbers() {
        for (input in listOf("abc123.mp4", "[ABC-123]", "ABC-123 title", "abc123 [ABC_123]")) {
            assertEquals("ABC-123", searchWorkCode(input))
        }
        assertEquals(null, searchWorkCode("ABC-123 DEF-456"))
        assertEquals(null, searchWorkCode("ABC-123X"))
        assertEquals("1PONDO-123456_001", normalizeWorkCode("1pondo-123456-001"))
        assertEquals("1PONDO-123456_001", searchWorkCode("[1pondo-123456_001_1080p].mp4"))
        assertEquals(setOf("1PONDO-123456_002"), extractWorkCodes("1pondo-123456_002"))
        assertEquals(emptySet<String>(), extractWorkCodes("1pondo-123456_0012"))
    }

    fun mediaLabelsDoNotBecomeCodesInsideTitles() {
        for (tag in listOf("HDR10", "hdr10+", "ＣＤ０２", "Disc 02", "disk_01")) {
            assertEquals(null, searchWorkCode("Movie.[$tag].mp4"))
            assertEquals("ABC-123", searchWorkCode("abc123.[$tag].mkv"))
            assertEquals(null, searchWorkCode("ABC-123 [$tag] DEF456"))
        }
        assertEquals("1PONDO-123456_001", searchWorkCode("1pondo-123456_001 [CD02].mkv"))
        assertEquals("CD-02", searchWorkCode(" CD02 "))
        assertEquals("HDR-10", normalizeWorkCode("hdr10"))
        assertEquals("HDR-10", searchWorkCode("[HDR-10] title"))
        assertEquals("CD-123", searchWorkCode("title CD123"))
        assertEquals(null, searchWorkCode("ABC-123 CD-02"))
    }

    fun pastedMultipartFilenamesKeepDistinctParts() {
        val first = "1PONDO-123456_001"
        val second = "1PONDO-123456_002"
        assertEquals(first, searchWorkCode("[1pondo-123456.001.1080p].mkv"))
        assertEquals(first, normalizeWorkCode("１ＰＯＮＤＯ　１２３４５６　００１"))
        assertEquals(second, normalizeWorkCode("1pondo.123456.002"))
        assertEquals(first, searchWorkCode("1pondo 123456  001 [1pondo-123456_001]"))
        val both = "1pondo-123456.001.mp4 1pondo-123456 002.mp4"
        assertEquals(setOf(first, second), extractWorkCodes(both))
        assertEquals(null, searchWorkCode(both))
        for (bad in listOf("1pondo-123456.0012", "1pondo 123456 01", "1pondo-123456_0012")) {
            assertEquals(emptySet<String>(), extractWorkCodes(bad))
        }
        assertEquals("1PONDO-123456", searchWorkCode("1pondo-123456.720p.mp4"))
        assertEquals("1PONDO-123456", searchWorkCode("1pondo-123456 1080p"))
        assertEquals(null, normalizeWorkCode("ABC.123"))
    }

    fun spacedMultipartSeparatorsPreserveSuffixes() {
        val first = "1PONDO-123456_001"
        val second = "1PONDO-123456_002"
        assertEquals(first, normalizeWorkCode("1pondo-123456 - 001"))
        assertEquals(second, normalizeWorkCode("１ＰＯＮＤＯ－１２３４５６　＿　００２"))
        assertEquals(second, searchWorkCode("[1pondo.123456 . 002.720p].mkv"))
        val both = "1pondo-123456 - 001.mkv 1pondo-123456 - 002.mkv"
        assertEquals(setOf(first, second), extractWorkCodes(both))
        assertEquals(null, searchWorkCode(both))
        assertEquals(null, searchWorkCode("1pondo-123456 1pondo-123456 - 002"))
        for (tail in listOf(" - 01", "_ 0012", " . 001x")) {
            assertEquals(emptySet<String>(), extractWorkCodes("1pondo-123456$tail.mkv"))
        }
        for (tag in listOf("_720p", " - 1080i", ".4K", " 10bit", "_60fps")) {
            assertEquals("1PONDO-123456", searchWorkCode("1pondo-123456$tag.mp4"))
        }
    }

    fun normalizesCommonNumberForms() {
        assertEquals("ABC-123", normalizeWorkCode("abc123"))
        assertEquals("ABC-00123", normalizeWorkCode(" ＡＢＣ　－　００１２３ "))
        assertEquals("DEF-043", normalizeWorkCode("def_043"))
        assertEquals("T28-358", normalizeWorkCode("T28-358"))
        for (input in listOf("fc2ppv123456", "FC2-123456", "ＦＣ２＿ＰＰＶ　１２３４５６")) {
            assertEquals("FC2-PPV-123456", normalizeWorkCode(input))
        }
        for (input in listOf("", "123456", "林晓", "x9", "ABC-123 title", "ABC-123x", "ABC-123 DEF-456")) {
            assertEquals(null, normalizeWorkCode(input))
        }
    }

    fun extractsEveryCompleteNumberWithoutMatchingPrefixes() {
        val title = "林晓 ABC123 [DEF_045] ＦＣ２ＰＰＶ１２３４５６ ABC-123 ABC1234 ABC-123X"
        assertEquals(listOf("ABC-123", "DEF-045", "FC2-PPV-123456", "ABC-1234"),
            extractWorkCodes(title).toList())
        check("DEF-045" in extractWorkCodes(title))
        check("ABC-123" !in extractWorkCodes("ABC-1234"))
        check("ABC-123" !in extractWorkCodes("ABC-0123"))
    }
}
