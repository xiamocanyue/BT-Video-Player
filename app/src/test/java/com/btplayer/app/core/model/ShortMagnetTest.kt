package com.btplayer.app.core.model

import com.btplayer.app.engine.assertEquals

class ShortMagnetTest {
    private val hex = "0123456789ABCDEF0123456789ABCDEF01234567"
    private val expected = "magnet:?xt=urn:btih:${hex.lowercase()}"
    private val v2 = "urn:btmh:1220${"ab".repeat(32)}"

    fun dropsTrackersPasskeysAndOtherParameters() {
        assertEquals(expected, shortMagnet(
            "magnet:?dn=Example&tr=https%3A%2F%2Ftracker.example%2Fannounce%3Fpasskey%3Dsecret" +
                "&xt=urn%3Abtih%3A$hex&tr=udp%3A%2F%2Ftracker.example%3A1234" +
                "&ws=https://seed.example&xs=https://file.example&passkey=another-secret",
        ))
    }

    fun canonicalizesBase32AndMixedCase() {
        val base32 = "AERUKZ4JVPG66AJDIVTYTK6N54ASGRLH"
        assertEquals(hex, normalizeInfoHash(base32.lowercase()))
        assertEquals(hex, normalizeInfoHash(hex.lowercase()))
        assertEquals(expected, shortMagnet("MAGNET:?XT=URN:BTIH:${base32.lowercase()}"))
        assertEquals(expected, shortMagnet("magnet:?xt=urn:btih:${hex.lowercase()}"))
    }

    fun rejectsInvalidOrAmbiguousMagnets() {
        for (input in listOf("", "https://example.invalid", "magnet:?dn=Only",
            "magnet:?xt=urn:btih:foo", "magnet:?xt=urn:btih:${"0".repeat(32)}",
            "magnet:?xt=urn:btih:$hex&tr=%ZZ", "magnet:?xt=urn:btih:$hex#fragment",
            "magnet:?xt=urn:btih:$hex&xt=urn:btih:${"1".repeat(40)}")) {
            assertEquals(null, shortMagnet(input))
        }
    }

    fun ignoresUnencodedOrIncompleteDisplayNames() {
        for (name in listOf("contains space", "[demo]", "a|b", "a\"b", "unfinished%")) {
            assertEquals(expected, shortMagnet("magnet:?dn=$name&xt=urn:btih:$hex"))
        }
    }

    fun preservesV2Only() {
        assertEquals("magnet:?xt=$v2", shortMagnet("magnet:?xt=${v2.uppercase()}&dn=demo"))
    }

    fun preservesHybridSwarmAliases() {
        assertEquals("$expected&xt=$v2", shortMagnet("magnet:?xt=$v2&xt=urn:btih:$hex&tr=udp://test"))
    }
}
