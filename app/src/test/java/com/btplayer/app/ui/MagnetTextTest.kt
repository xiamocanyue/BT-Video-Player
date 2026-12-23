package com.btplayer.app.ui

import com.btplayer.app.engine.assertEquals
import com.btplayer.app.ui.home.extractMagnetInputs

class MagnetTextTest {
    fun extractsMixedNamesAndDeduplicatesEquivalentHashes() {
        val hash = "ab".repeat(20)
        val second = "cd".repeat(20)
        val base32 = "VOV2XK5LVOV2XK5LVOV2XK5LVOV2XK5L"
        val rows = extractMagnetInputs(listOf("第一个名称", hash, "xt=urn:btih:$base32", "第二个名称： urn:btih:$second").joinToString("\n"))
        assertEquals(listOf("第一个名称", "第二个名称"), rows.map { it.temporaryTitle })
        assertEquals(listOf("magnet:?xt=urn:btih:$hash", "magnet:?xt=urn:btih:$second"), rows.map { it.uri })
    }

    fun unreadableNamesFallBackToPastedTitlesWithoutChangingLinks() {
        val link = "magnet:?xt=urn:btih:" + "ab".repeat(20) + "&dn=%E4%B8&tr=https%3A%2F%2Ftracker.example%2Fa"
        val row = extractMagnetInputs("混排片名： $link").single()
        assertEquals("混排片名", row.temporaryTitle)
        assertEquals(link, row.uri)
        assertEquals(null, extractMagnetInputs(link).single().temporaryTitle)
    }

    fun keepsOriginalMagnetOptionsAndAcceptsV2Topics() {
        val v2 = "c".repeat(64)
        val hash = "d".repeat(40)
        val link = "magnet:?xt=urn:btih:$hash&dn=Real%20Title&tr=udp%3A%2F%2Fexample.org"
        val rows = extractMagnetInputs(listOf("其他名字 $link", "V2 urn:btmh:1220$v2").joinToString("\n"))
        assertEquals(listOf(link, "magnet:?xt=urn:btmh:1220$v2"), rows.map { it.uri })
        val original = "magnet:?xt=urn:btih:$hash&dn=Name,part"
        assertEquals(original, extractMagnetInputs(original).single().uri)
        assertEquals(listOf("Real Title", "V2"), rows.map { it.temporaryTitle })
        check(extractMagnetInputs("prefix123" + "a".repeat(40) + "extra").isEmpty())
    }
}
