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
    return runCatching { HashNormalizer.parseMagnet(uri).shortMagnet }.getOrNull()
}
