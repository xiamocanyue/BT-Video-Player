package com.btplayer.app.ui.home

import com.btplayer.app.core.model.TorrentHashAlias
import com.btplayer.app.core.storage.HashNormalizer

internal class MagnetInput(val uri: String, val temporaryTitle: String?) {
    override fun toString() = "MagnetInput(<redacted>)"
}

private val links = Regex(
    """(?<![A-Za-z0-9])(?:magnet:[?][^\s<>"'，；。、,;]+|(?:xt=)?urn:btmh:1220[0-9a-f]{64}|(?:xt=)?urn:btih:(?:[0-9a-f]{40}|[a-z2-7]{32})|[0-9a-f]{40}|[a-z2-7]{32})(?![A-Za-z0-9])""",
    RegexOption.IGNORE_CASE,
)
private val delimiters = charArrayOf(':', '：', '-', '–', '—', ',', '，', ';', '；')

internal fun extractMagnetInputs(text: String): List<MagnetInput> {
    val trimmed = text.trim()
    if (trimmed.startsWith("magnet:?", true) && trimmed.none(Char::isWhitespace) &&
        links.findAll(trimmed).take(2).count() == 1
    ) {
        val parsed = runCatching { HashNormalizer.parseMagnet(trimmed) }.getOrNull()
        if (parsed != null) return listOf(MagnetInput(trimmed, parsed.displayName))
    }
    return scanMagnetInputs(text)
}

private fun scanMagnetInputs(text: String): List<MagnetInput> = buildList {
    val seen = hashSetOf<Set<TorrentHashAlias>>()
    var previousTitle: String? = null
    for (line in text.lineSequence()) {
        val matches = links.findAll(line).iterator()
        if (!matches.hasNext()) {
            if (line.isNotBlank()) previousTitle = plainTitle(line)
            continue
        }
        var preceding = 0
        while (matches.hasNext()) {
            val match = matches.next()
            val raw = match.value.trimEnd(')', ']', '}', '）')
            val uri = when {
                raw.startsWith("magnet:?", true) -> raw
                raw.startsWith("xt=", true) -> "magnet:?$raw"
                raw.startsWith("urn:", true) -> "magnet:?xt=$raw"
                else -> "magnet:?xt=urn:btih:$raw"
            }
            val parsed = runCatching { HashNormalizer.parseMagnet(uri) }.getOrNull()
            val title = plainTitle(line.substring(preceding, match.range.first)) ?: previousTitle
            if (parsed != null && seen.add(parsed.aliases.toSet())) add(MagnetInput(uri, parsed.displayName ?: title))
            preceding = match.range.last + 1
            previousTitle = null
        }
    }
}

private fun plainTitle(text: String): String? = text.trim().trim(*delimiters).trim().take(160)
    .takeIf { it.isNotBlank() && "://" !in it && !it.startsWith("magnet:", true) }
