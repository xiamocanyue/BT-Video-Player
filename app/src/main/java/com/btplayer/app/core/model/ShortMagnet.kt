package com.btplayer.app.core.model

import com.btplayer.app.core.storage.HashNormalizer

/** Canonical v1 key for cross-source deduplication. */
fun normalizeInfoHash(value: String): String? {
    if ((value.length != 32 && value.length != 40) || value.any { !it.isLetterOrDigit() || it.code > 127 }) return null
    return shortMagnet("magnet:?xt=urn:btih:$value")?.substringAfterLast(':')?.uppercase()
}

/** Uses the same v1/v2 identity and serialization as the torrent parser. */
fun shortMagnet(value: String): String? {
    val uri = value.trim()
    if (!uri.startsWith("magnet:?", ignoreCase = true) || '#' in uri) return null
    val parsed = runCatching { HashNormalizer.parseMagnet(uri).shortMagnet }.getOrNull()
    if (parsed != null) return parsed
    // A malformed display name must not hide an otherwise valid swarm identity.
    val withoutName = uri.drop(8).split('&').filterNot { it.substringBefore('=').equals("dn", true) }
    return runCatching { HashNormalizer.parseMagnet(withoutName.joinToString("&", prefix = "magnet:?")).shortMagnet }
        .getOrNull()
}
