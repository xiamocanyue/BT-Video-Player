package com.btplayer.app.engine.source

import java.text.Normalizer
import java.util.Locale

private val codeToken = Regex(
    """(?<![A-Z0-9])(?:FC2[\s_-]*(?:PPV[\s_-]*)?([0-9]{3,9})|([A-Z]{2,12}|T28|1PONDO)[\s_-]*([0-9]{2,9}))(?![A-Z0-9])""",
)
private val unicodeDash = Regex("[‐‑‒–—−]")

internal fun normalizeWorkCode(input: String): String? =
    codeToken.matchEntire(codeText(input).trim())?.normalizedCode()

/** Walk all complete tokens so matching is independent of which code a rule extracts first. */
internal fun extractWorkCodes(title: String): Set<String> =
    codeToken.findAll(codeText(title)).map { it.normalizedCode() }.toCollection(linkedSetOf())

private fun codeText(input: String): String =
    Normalizer.normalize(input, Normalizer.Form.NFKC).uppercase(Locale.ROOT).replace(unicodeDash, "-")

private fun MatchResult.normalizedCode(): String {
    val (fc2, prefix, number) = destructured
    return if (fc2.isNotEmpty()) "FC2-PPV-$fc2" else "$prefix-$number"
}
