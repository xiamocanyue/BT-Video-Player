package com.btplayer.app.engine.player

private val cueTime = Regex("""(?:([0-9]{1,3}):)?([0-5][0-9]):([0-5][0-9])(?:[.,]([0-9]{1,3}))?""")
private val cueRange = Regex("""([0-9:.,]+)[ \t]*-->[ \t]*([0-9:.,]+)(?:[ \t]+.*)?""")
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
            timed = false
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
        } else if (timed) return true
    }
    return false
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
