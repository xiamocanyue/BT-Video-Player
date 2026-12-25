package com.btplayer.app.engine.player

private val cueTime = Regex("""(?:([0-9]{1,3}):)?([0-5][0-9]):([0-5][0-9])(?:[.,]([0-9]{1,3}))?""")
private val cueRange = Regex("""([0-9:.,]+)[ \t]*-->[ \t]*([0-9:.,]+)([ \t]+.*)?""")
private val vttMetadata = Regex("""NOTE(?:[ \t].*)?|STYLE|REGION""")

private val srtRange = Regex("""$SRT_SPACE*([0-9:.,]+)$SRT_SPACE*-->$SRT_SPACE*([0-9:.,]+)(?:$SRT_SPACE+.*)?""")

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

/** A time range alone may be an empty lead-in. Keep looking until a cue has a body. */
internal fun hasTimedCue(text: String, webVtt: Boolean): Boolean {
    val timing = if (webVtt) cueRange else srtRange
    var skipBlock = false
    var timed = false
    for (raw in text.lineSequence()) {
        val line = raw.trim()
        if (line.isEmpty()) {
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
    val lines = text.trimStart().lineSequence().iterator()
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
            val line = raw.trim()
            // Only repair the timing line. Preserve cue IDs, metadata and dialogue verbatim.
            if (!skipBlock && vttMetadata.matches(line)) skipBlock = true
            val range = if (!skipBlock && "-->" in line) cueRange.matchEntire(line) else null
            if (range == null || !increasing(range.groupValues[1], range.groupValues[2])) {
                append(raw)
                continue
            }
            if (inHeader) append('\n')
            val (start, end, settings) = range.destructured
            append(webVttTime(start)).append(" --> ").append(webVttTime(end)).append(settings)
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
