package com.btplayer.app.engine.source

import java.text.Normalizer
import java.util.Locale

// Titles may mix punctuation and spaces between the date and the three-digit part.
private const val partSeparator = """[ \t_.-]+"""
private const val mediaTag = """(?:[0-9]{3,4}[PI]|[248]K|[0-9]{1,3}(?:BIT|FPS))(?![A-Z0-9])"""
// Never fall back to the date for a malformed part. A media tag or another code can follow it.
private const val multipartCode = """1PONDO[\s_.-]*([0-9]{2,9})""" +
    """(?:$partSeparator([0-9]{3})|(?!$partSeparator(?!$mediaTag|1PONDO)[0-9]))"""

private val codeToken = Regex(
    """(?<![A-Z0-9])(?:FC2[\s_-]*(?:PPV[\s_-]*)?([0-9]{3,9})|([A-Z]{2,12}|T28)[\s_-]*([0-9]{2,9})|$multipartCode)(?![A-Z0-9])""",
)
private val unicodeDash = Regex("[‐‑‒–—−]")

internal fun normalizeWorkCode(input: String): String? =
    codeToken.matchEntire(codeText(input).trim())?.normalizedCode()

/** Free text is only used at search entry. Metadata must still match the complete code. */
internal fun searchWorkCode(input: String): String? = extractWorkCodes(input).singleOrNull()

/** Bounded fallbacks. Keep multipart suffixes intact and never relax the result matcher. */
internal fun workCodeQueries(code: String): List<String> {
    val prefix = code.substringBeforeLast('-')
    val number = code.substringAfterLast('-')
    return when (prefix) {
        "FC2-PPV" -> listOf(code, "FC2PPV$number", "FC2 PPV $number", "FC2-$number")
        "1PONDO" -> listOf(code, "1PONDO " + number, code.replace('_', '-'), "1PONDO_" + number)
        else -> listOf(code, prefix + number, "$prefix $number", "${prefix}_$number")
    }.distinct()
}

// Keep explicit codes like CD-02 and direct input like CD02. Only suppress labels in a title.
private val embeddedMediaLabel = Regex("""HDR10|(?:CD|DISC|DISK)[ \t_]*[0-9]{2}""")

/** Walk all complete tokens so matching is independent of which code a rule extracts first. */
internal fun extractWorkCodes(title: String): Set<String> {
    val text = codeText(title).trim()
    return codeToken.findAll(text)
        .filterNot { it.value.length < text.length && embeddedMediaLabel.matches(it.value) }
        .mapTo(linkedSetOf()) { it.normalizedCode() }
}

private fun codeText(input: String): String =
    Normalizer.normalize(input, Normalizer.Form.NFKC).uppercase(Locale.ROOT).replace(unicodeDash, "-")

private fun MatchResult.normalizedCode(): String {
    val (fc2, prefix, number, date, part) = destructured
    return when {
        fc2.isNotEmpty() -> "FC2-PPV-$fc2"
        date.isNotEmpty() -> "1PONDO-$date" + if (part.isEmpty()) "" else "_$part"
        else -> "$prefix-$number"
    }
}
