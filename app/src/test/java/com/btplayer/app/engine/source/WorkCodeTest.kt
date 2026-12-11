package com.btplayer.app.engine.source

import com.btplayer.app.engine.assertEquals

class WorkCodeTest {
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
