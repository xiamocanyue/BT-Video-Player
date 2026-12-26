package com.btplayer.app.engine.player

private val cueTime = Regex("""(?:([0-9]{1,3}):)?([0-5][0-9]):([0-5][0-9])(?:[.,]([0-9]{1,3}))?""")
// Include ideographic spaces from CJK editors, but keep non-breaking spaces inside cues.
private const val VTT_SPACING = " \t\u3000\uFEFF\u200B"
private val cueRange = Regex("""([0-9:.,]+)[$VTT_SPACING]*-->[$VTT_SPACING]*([0-9:.,]+)([$VTT_SPACING]+.*)?""")
private val vttMetadata = Regex("""NOTE(?:[ \t].*)?|STYLE|REGION""")

private val srtRange = Regex("""$SRT_SPACE*([0-9:.,]+)$SRT_SPACE*-->$SRT_SPACE*([0-9:.,]+)(?:$SRT_SPACE+.*)?""")

// Editors may leave a BOM or a zero-width space at a block boundary.
// Trim the parser's view only. Keep the original dialogue and metadata for playback.
internal fun isSubtitlePadding(ch: Char) = ch.isWhitespace() || ch == '\uFEFF' || ch == '\u200B'

private fun timestampMs(value: String): Long? {
    val (hours, minutes, seconds, fraction) = cueTime.matchEntire(value.trim())?.destructured ?: return null
    if (hours.isEmpty() && fraction.isEmpty()) return null
    val totalSeconds = (hours.toIntOrNull() ?: 0) * 3600 + minutes.toInt() * 60 + seconds.toInt()
    return totalSeconds * 1000L + fraction.padEnd(3, '0').toInt()
}

internal fun increasing(start: String, end: String): Boolean {
    val from = timestampMs(start) ?: return false
    val to = timestampMs(end) ?: return false
    return to > from
}

// Spaces and tabs can be layout inside a cue. Buffer only those lines until
// the next block is identifiable, including a possible ID before its timestamp.
private fun paddedWebVttLines(text: String): Sequence<String> = sequence {
    val padding = StringBuilder()
    val lines = text.lineSequence().iterator()
    var raw = lines.next()
    while (true) {
        val next = if (lines.hasNext()) lines.next() else null
        if (raw.isNotEmpty() && raw.all { it in VTT_SPACING }) {
            if (padding.isNotEmpty()) padding.append('\n')
            padding.append(raw)
        } else {
            if (padding.isNotEmpty()) {
                val newBlock = vttMetadata.matches(raw.trim(::isSubtitlePadding)) || isWebVttTiming(raw) ||
                    (next != null && isWebVttTiming(next))
                when {
                    raw.isEmpty() -> Unit // Already followed by a real separator.
                    newBlock -> yield("")
                    else -> yieldAll(padding.lineSequence())
                }
                padding.clear()
            }
            yield(raw)
        }
        raw = next ?: break
    }
    if (padding.isNotEmpty()) yieldAll(padding.lineSequence())
}

// A missing blank line otherwise makes libmpv display the next clock as dialogue.
// Only split at a forward, non-overlapping range followed by another caption.
internal fun webVttLines(text: String): Sequence<String> = sequence {
    val lines = paddedWebVttLines(text).iterator()
    var raw = lines.next()
    var metadata = false
    var previousEnd: Long? = null
    var number: Int? = null
    var hasText = false
    var pendingId: String? = null
    while (true) {
        val next = if (lines.hasNext()) lines.next() else null
        val end = previousEnd
        val line = raw.trim(::isSubtitlePadding)
        if (end == null && vttMetadata.matches(line)) metadata = true
        val range = if (metadata) null else webVttRange(raw)
        val split = end != null && range != null && range.first >= end &&
            next != null && next.any { !isSubtitlePadding(it) } && !isWebVttTiming(next)

        if (split) yield("")
        pendingId?.let { yield(it) }
        val id = line.toIntOrNull()?.takeIf { it >= 0 && line.all { ch -> ch in '0'..'9' } }
        // A standalone number may be dialogue. Only move consecutive IDs after text.
        val hold = hasText && id != null && number == id - 1 && next != null && isWebVttTiming(next)
        when {
            raw.isEmpty() -> {
                metadata = false
                previousEnd = null
                number = null
                hasText = false
            }
            range != null && (end == null || split) -> {
                if (split) number = pendingId?.trim(::isSubtitlePadding)?.toIntOrNull()
                previousEnd = range.last
                hasText = false
            }
            end == null -> number = id
            line.isNotEmpty() -> hasText = true
        }
        pendingId = if (hold) raw else null
        if (!hold) yield(raw)
        raw = next ?: break
    }
}

private fun isWebVttTiming(raw: String) = webVttRange(raw) != null

private fun webVttRange(raw: String): LongRange? {
    if ("-->" !in raw) return null
    val range = cueRange.matchEntire(raw.trim(::isSubtitlePadding)) ?: return null
    val start = timestampMs(range.groupValues[1]) ?: return null
    val end = timestampMs(range.groupValues[2]) ?: return null
    return (start..end).takeIf { start < end }
}

/** A time range alone may be an empty lead-in. Keep looking until a cue has a body. */
internal fun hasTimedCue(text: String, webVtt: Boolean): Boolean {
    val timing = if (webVtt) cueRange else srtRange
    var skipBlock = false
    var timed = false
    val lines = if (webVtt) webVttLines(text) else text.lineSequence()
    for (raw in lines) {
        val line = if (webVtt) raw.trim(::isSubtitlePadding) else raw.trim()
        if (line.isEmpty()) {
            if (webVtt && raw.isNotEmpty()) continue
            skipBlock = false
            if (webVtt || raw.isEmpty()) timed = false
            continue
        }
        if (skipBlock) continue
        if (webVtt && !timed && vttMetadata.matches(line)) {
            skipBlock = true
            continue
        }
        val range = if ("-->" in line) timing.matchEntire(line) else null
        if (range != null) {
            timed = if (webVtt) increasing(range.groupValues[1], range.groupValues[2]) else increasingSrt(line)
        } else if (timed && (webVtt || !line.isSrtBlank())) {
            return true
        }
    }
    return false
}

private fun webVttTime(value: String): String {
    val time = value.replace(',', '.')
    return time.substringBefore('.') + "." + time.substringAfter('.', "").padEnd(3, '0')
}

// libmpv probes the signature at byte zero and can silently skip cues with no
// fractional seconds, comma decimals, or a missing blank line after the header.
internal fun playbackWebVtt(text: String): String {
    val lines = webVttLines(text.trimStart(::isSubtitlePadding)).iterator()
    val signature = lines.next()
    if (!signature.startsWith("WEBVTT", ignoreCase = true) ||
        (signature.length > 6 && signature[6] !in " \t")
    ) return text

    return buildString(text.length) {
        append("WEBVTT").append(signature.substring(6))
        var inHeader = true
        var skipBlock = false
        for (raw in lines) {
            append('\n')
            // A non-breaking space on its own line is still part of the caption.
            if (raw.isEmpty()) {
                inHeader = false
                skipBlock = false
                continue
            }
            val line = raw.trim(::isSubtitlePadding)
            // Only repair the timing line. Preserve cue IDs, metadata and dialogue verbatim.
            if (!skipBlock && vttMetadata.matches(line)) skipBlock = true
            val range = if (!skipBlock && "-->" in line) cueRange.matchEntire(line) else null
            if (range == null || !increasing(range.groupValues[1], range.groupValues[2])) {
                append(raw)
                continue
            }
            if (inHeader) append('\n')
            val (start, end, settings) = range.destructured
            append(webVttTime(start)).append(" --> ").append(webVttTime(end))
            val spacing = settings.takeWhile { it in VTT_SPACING }
            if (spacing.any { it !in " \t" }) append(' ').append(settings, spacing.length, settings.length)
            else append(settings)
            skipBlock = true
        }
    }
}

internal fun hasAssDialogue(text: String): Boolean {
    var inEvents = false
    // ASS and SSA both use fields 1, 2 and 9 by default. Text may itself contain commas.
    var start = 1
    var end = 2
    var body = 9
    for (raw in text.lineSequence()) {
        val line = raw.trim()
        if (line.startsWith('[') && line.endsWith(']')) inEvents = line.equals("[Events]", true)
        if (!inEvents) continue
        if (line.startsWith("Format:", true)) {
            val fields = line.substringAfter(':').split(',').map { it.trim() }
            start = fields.indexOfFirst { it.equals("Start", true) }
            end = fields.indexOfFirst { it.equals("End", true) }
            body = fields.indexOfFirst { it.equals("Text", true) }
        } else if (line.startsWith("Dialogue:", true) && start >= 0 && end >= 0 && body > maxOf(start, end)) {
            val fields = line.substringAfter(':').split(',', limit = body + 1)
            if (fields.size > body && fields[body].isNotBlank() && increasing(fields[start], fields[end])) return true
        }
    }
    return false
}
