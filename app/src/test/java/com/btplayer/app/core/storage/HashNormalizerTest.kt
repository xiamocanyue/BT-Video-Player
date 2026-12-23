package com.btplayer.app.core.storage

import com.btplayer.app.engine.assertEquals

class HashNormalizerTest {
    fun brokenDisplayNameDoesNotDiscardTrackersOrWeakenHashChecks() {
        val result = parse("dn=unfinished%", "tr=https%3A%2F%2Ftracker.example%2Fa")
        assertEquals(MAGNET, result.shortMagnet)
        assertEquals(null, result.displayName)
        assertEquals(listOf("https://tracker.example/a"), result.trackers)
        check(runCatching { parse("dn=unfinished%", "xt=urn:btih:broken") }.isFailure)
    }

    fun skipsUnreadableNamesAndKeepsTheFirstUsableOne() {
        for (name in listOf("%E4%B8", "%FF", "%00", "bad%0Aname", "%E2%80%8B+%EF%BB%BF")) {
            val result = parse("dn=$name", "tr=https%3A%2F%2Ftracker.example%2Fa")
            assertEquals(null, result.displayName)
            assertEquals(MAGNET, result.shortMagnet)
            assertEquals(listOf("https://tracker.example/a"), result.trackers)
            assertEquals("中文 + 🎬", parse("dn=$name", "dn=中文+%2B+%F0%9F%8E%AC", "dn=other").displayName)
        }
        assertEquals("👩‍💻", parse("dn=👩‍💻").displayName)
    }

    fun decodesAndDeduplicatesHttpWebSeeds() {
        val parsed = parse(
            "ws=https%3A%2F%2Fcdn.example%2Fmovie%2520name%3Fa%3D1%26b%3Da%2Bb",
            "ws=https://cdn.example/movie%2520name%3Fa%3D1%26b%3Da+b",
            "ws=HTTP%3A%2F%2Fmirror.example%2F",
            "ws=http://mirror.example/",
            "ws=ftp%3A%2F%2Ffiles.example%2F",
            "ws=file%3A%2F%2F%2Ftmp%2Ffile",
            "ws=https%3A%2F%2F",
            "ws=https%3A%2F%2Fbad.example%2F%GG",
        )
        assertEquals(listOf("https://cdn.example/movie%20name?a=1&b=a+b", "http://mirror.example/"), parsed.webSeeds)
    }

    fun acceptsEncodedHostsAndIpv6AndRejectsInvalidPeers() {
        val parsed = parse(
            "x.pe=Peer.Example%3A6881",
            "X.PE=peer.example:6881",
            "x.pe=%5B2001%3Adb8%3A%3A2%5D%3A51413",
            "x.pe=192.0.2.1:65535",
            "x.pe=2001:db8::2:51413",
            "x.pe=[2001:db8::wrong]:51413",
            "x.pe=peer.example:0",
            "x.pe=peer.example:65536",
            "x.pe=peer.example:abc",
            "x.pe=peer.example:6881/path",
            "x.pe=user@peer.example:6881",
            "x.pe=%GG",
        )
        assertEquals(
            listOf(MagnetPeer("peer.example", 6881), MagnetPeer("2001:db8::2", 51413), MagnetPeer("192.0.2.1", 65535)),
            parsed.peerHints,
        )
    }

    fun capsUniqueHintsAfterValidation() {
        val options = listOf("ws=ftp://invalid.example/", "x.pe=peer.example:0") +
            (1..20).flatMap {
                listOf("ws=https://cdn.example/$it", "ws=https://cdn.example/$it", "x.pe=peer.example:$it")
            }
        val parsed = parse(*options.toTypedArray())
        assertEquals((1..8).map { "https://cdn.example/$it" }, parsed.webSeeds)
        assertEquals((1..16).map { MagnetPeer("peer.example", it) }, parsed.peerHints)
        assertEquals(MAGNET, parsed.shortMagnet)
    }

    private fun parse(vararg options: String) = HashNormalizer.parseMagnet(
        options.joinToString("&", prefix = "$MAGNET&"),
    )

    private companion object {
        const val MAGNET = "magnet:?xt=urn:btih:00112233445566778899aabbccddeeff00112233"
    }
}
