package com.btplayer.app.core.storage

import com.btplayer.app.core.model.HashKind
import com.btplayer.app.core.model.TorrentHashAlias
import java.net.URI
import java.net.URLDecoder

data class MagnetPeer(val host: String, val port: Int)

class ParsedMagnet internal constructor(
    val aliases: List<TorrentHashAlias>,
    val displayName: String?,
    val trackers: List<String>,
    val webSeeds: List<String>,
    val peerHints: List<MagnetPeer>,
) {
    val shortMagnet: String get() = HashNormalizer.shortMagnet(aliases)
}

object HashNormalizer {
    private const val V1_PREFIX = "urn:btih:"
    private const val V2_PREFIX = "urn:btmh:"
    private const val SHA256_MULTIHASH = "1220"
    private const val BASE32 = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567"
    private const val HEX = "0123456789abcdef"
    private const val MAX_WEB_SEEDS = 8
    internal const val MAX_PEER_HINTS = 16

    /** Parsed aliases describe a request. Only verified metadata can establish hybrid identity. */
    fun parseMagnet(input: String): ParsedMagnet {
        val magnet = input.trim()
        require(magnet.startsWith("magnet:?", ignoreCase = true)) { "Expected a magnet URI" }
        val aliases = linkedMapOf<HashKind, TorrentHashAlias>()
        val trackers = linkedSetOf<String>()
        val webSeeds = linkedSetOf<String>()
        val peerHints = linkedSetOf<MagnetPeer>()
        var displayName: String? = null

        for (parameter in magnet.substring(8).substringBefore('#').split('&')) {
            val key = decode(parameter.substringBefore('='))
            val value = parameter.substringAfter('=', "")
            when (key.lowercase()) {
                "xt" -> {
                    val alias = parseExactTopic(decode(value)) ?: continue
                    val previous = aliases.put(alias.hashKind, alias)
                    require(previous == null || previous == alias) { "Conflicting magnet hashes" }
                }
                "dn" -> if (displayName == null) displayName = parseDisplayName(value)
                "tr" -> decode(value).takeIf { it.isNotBlank() }?.let(trackers::add)
                "ws" -> if (webSeeds.size < MAX_WEB_SEEDS) parseWebSeed(value)?.let(webSeeds::add)
                "x.pe" -> if (peerHints.size < MAX_PEER_HINTS) parsePeer(value)?.let(peerHints::add)
            }
        }
        require(aliases.isNotEmpty()) { "No supported magnet hash" }
        return ParsedMagnet(
            aliases.values.sortedBy { it.hashKind }, displayName, trackers.toList(), webSeeds.toList(), peerHints.toList(),
        )
    }

    private fun parseDisplayName(value: String): String? = try {
        // URLDecoder substitutes U+FFFD for malformed UTF-8 even when all percent escapes are valid.
        val name = decode(value, spacesForPlus = true)
        name.takeIf {
            it.none { c -> c == '\uFFFD' || c.isISOControl() } &&
                it.any { c -> !c.isWhitespace() && c.category != CharCategory.FORMAT }
        }
    } catch (_: IllegalArgumentException) {
        null // A broken optional name must not discard the swarm or its trackers.
    }

    private fun parseWebSeed(value: String): String? = try {
        val decoded = decode(value)
        val uri = URI.create(decoded)
        val scheme = uri.scheme?.lowercase()
        if (uri.host != null && (scheme == "https" || scheme == "http")) {
            scheme + decoded.substring(uri.scheme.length)
        } else null
    } catch (_: IllegalArgumentException) {
        null
    }

    private fun parsePeer(value: String): MagnetPeer? = try {
        val uri = URI.create("tcp://${decode(value)}")
        val host = uri.host?.removeSurrounding("[", "]")?.lowercase()
        if (host == null || uri.port !in 1..65535 || uri.rawUserInfo != null ||
            !uri.rawPath.isNullOrEmpty() || uri.rawQuery != null || uri.rawFragment != null
        ) null else MagnetPeer(host, uri.port)
    } catch (_: IllegalArgumentException) {
        null
    }

    fun shortMagnet(aliases: Collection<TorrentHashAlias>): String {
        val distinct = aliases.distinct()
        require(distinct.isNotEmpty() && distinct.map { it.hashKind }.distinct().size == distinct.size)
        return distinct.sortedBy { it.hashKind }.joinToString("&", prefix = "magnet:?") { alias ->
            val prefix = when (alias.hashKind) {
                HashKind.V1 -> V1_PREFIX
                HashKind.V2 -> V2_PREFIX + SHA256_MULTIHASH
            }
            "xt=$prefix" + encodeHex(alias.hashBytes)
        }
    }

    private fun parseExactTopic(topic: String): TorrentHashAlias? = when {
        topic.startsWith(V1_PREFIX, ignoreCase = true) -> {
            val value = topic.substring(V1_PREFIX.length)
            val bytes = when (value.length) {
                40 -> decodeHex(value, HashKind.V1.byteCount)
                32 -> decodeBase32(value)
                else -> throw IllegalArgumentException("Invalid v1 hash length")
            }
            TorrentHashAlias(HashKind.V1, bytes)
        }
        topic.startsWith(V2_PREFIX, ignoreCase = true) -> {
            val value = topic.substring(V2_PREFIX.length)
            require(value.startsWith(SHA256_MULTIHASH)) { "Expected a SHA-256 multihash" }
            TorrentHashAlias(
                HashKind.V2,
                decodeHex(value.substring(SHA256_MULTIHASH.length), HashKind.V2.byteCount),
            )
        }
        else -> null
    }

    private fun decode(value: String, spacesForPlus: Boolean = false): String = try {
        URLDecoder.decode(if (spacesForPlus) value else value.replace("+", "%2B"), "UTF-8")
    } catch (_: IllegalArgumentException) {
        throw IllegalArgumentException("Invalid percent encoding in magnet URI")
    }

    private fun decodeHex(value: String, byteCount: Int): ByteArray {
        require(value.length == byteCount * 2) { "Invalid hash length" }
        return ByteArray(byteCount) { index ->
            val high = HEX.indexOf(value[index * 2].lowercaseChar())
            val low = HEX.indexOf(value[index * 2 + 1].lowercaseChar())
            require(high >= 0 && low >= 0) { "Invalid hexadecimal hash" }
            ((high shl 4) or low).toByte()
        }
    }

    private fun decodeBase32(value: String): ByteArray {
        val result = ByteArray(HashKind.V1.byteCount)
        var pending = 0
        var bitCount = 0
        var offset = 0
        for (char in value) {
            val digit = when (char) {
                in 'a'..'z' -> BASE32.indexOf(char.uppercaseChar())
                else -> BASE32.indexOf(char)
            }
            require(digit >= 0) { "Invalid Base32 hash" }
            pending = (pending shl 5) or digit
            bitCount += 5
            if (bitCount >= 8) {
                bitCount -= 8
                result[offset++] = (pending shr bitCount).toByte()
                pending = pending and ((1 shl bitCount) - 1)
            }
        }
        return result
    }

    private fun encodeHex(bytes: ByteArray) = buildString(bytes.size * 2) {
        for (byte in bytes) {
            val value = byte.toInt() and 0xff
            append(HEX[value shr 4])
            append(HEX[value and 0xf])
        }
    }
}
