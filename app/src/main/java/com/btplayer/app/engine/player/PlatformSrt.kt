package com.btplayer.app.engine.player

import com.btplayer.app.core.model.FIRST_PLATFORM_SRT_ID
import com.btplayer.app.core.model.SubtitleTrackInfo
import java.io.File
import java.io.IOException

/** MediaPlayer may not resend the current cue on a switch or clear it at its end.
 * Keep only the selected UTF-8 sidecar in memory and follow the playback clock. */
internal class PlatformSrtTracks {
    private var nextId = FIRST_PLATFORM_SRT_ID
    private val files = mutableMapOf<Long, File>()
    private var selected: Long? = null
    var timeline: PlatformSrt? = null
        private set

    fun files(): Map<Long, File> = files.toMap()

    fun tracks() = files.map { (id, file) ->
        SubtitleTrackInfo(id, title = file.name, isExternal = true, isSelected = id == selected)
    }

    fun install(file: File, replaceId: Long?, select: Boolean, disableEmbedded: () -> Unit) {
        if (replaceId != null && replaceId !in files) throw IOException("Subtitle track changed")
        val id = replaceId ?: nextId++
        if (select || id == selected) activate(id, file, disableEmbedded)
        files[id] = file
    }

    fun select(id: Long, disableEmbedded: () -> Unit) {
        val file = files[id] ?: throw IOException("Subtitle track changed")
        if (id != selected) activate(id, file, disableEmbedded)
    }

    private fun activate(id: Long, file: File, disableEmbedded: () -> Unit) {
        // Parse before touching the previous selection, including on an encoding change.
        val parsed = file.useLines { PlatformSrt(it) }
        disableEmbedded()
        selected = id
        timeline = parsed
    }

    fun clearSelection() {
        selected = null
        timeline = null
    }
}

internal class PlatformSrt(lines: Sequence<String>) {
    data class Frame(val text: String?, val nextChangeMs: Long?)
    private class Cue(val start: Long, val end: Long, val text: String)
    private val cues = mutableListOf<Cue>()
    private val latestEnd: LongArray

    init {
        var header: MatchResult? = null
        var number: Int? = null
        var pending: String? = null
        val text = StringBuilder()
        // A timing line also starts a cue when the usual blank separator is missing.
        for (line in lines + "") {
            val next = if ("-->" in line) timing.matchEntire(line.trim().removePrefix("\uFEFF")) else null
            // Hold one line back to distinguish dialogue from the next index.
            // Even a consecutive number can be the cue's only line of dialogue.
            val index = if (next == null) null else pending?.trim()?.removePrefix("\uFEFF")
                ?.takeIf { it.all(Char::isDigit) }?.toIntOrNull()
                ?.takeIf { header == null || (text.isNotEmpty() && number == it - 1) }
            if (header != null && pending != null && index == null) {
                if (text.isNotEmpty()) text.append('\n')
                text.append(pending)
            }
            if (next == null && line.isNotBlank()) {
                pending = line
                continue
            }
            if (header != null && text.isNotEmpty()) {
                val start = timeMs(header, 1)
                val end = timeMs(header, 5)
                if (end > start) cues.add(Cue(start, end, text.toString()))
            }
            text.setLength(0)
            pending = null
            header = next
            number = index
        }
        if (cues.isEmpty()) throw IOException("No playable SRT cues")
        cues.sortBy { it.start }
        // Stop looking backwards as soon as all earlier cues have ended, even with overlaps.
        var latest = 0L
        latestEnd = LongArray(cues.size) { i ->
            latest = maxOf(latest, cues[i].end)
            latest
        }
    }

    fun frameAt(positionMs: Long, delayMs: Long = 0L): Frame {
        // A positive delay moves cues later. Before the first delayed cue the subtitle clock is negative.
        val subtitleMs = positionMs - delayMs
        var low = 0
        var high = cues.size
        while (low < high) {
            val mid = (low + high) ushr 1
            if (cues[mid].start <= subtitleMs) low = mid + 1 else high = mid
        }
        var next = cues.getOrNull(low)?.start ?: Long.MAX_VALUE
        val active = mutableListOf<String>()
        var i = low - 1
        while (i >= 0 && latestEnd[i] > subtitleMs) {
            val cue = cues[i--]
            if (cue.end > subtitleMs) {
                active.add(cue.text)
                next = minOf(next, cue.end)
            }
        }
        val text = if (active.isEmpty()) null else active.asReversed().joinToString("\n")
        // The backend schedules the next refresh against the video clock.
        return Frame(text, next.takeUnless { it == Long.MAX_VALUE }?.plus(delayMs))
    }

    private companion object {
        const val TIME = """(\d{1,3}):([0-5]\d):([0-5]\d)(?:[,.](\d{1,3}))?"""
        val timing = Regex("""$TIME\s*-->\s*$TIME(?:\s+.*)?""")

        fun timeMs(match: MatchResult, offset: Int): Long {
            val values = match.groupValues
            return values[offset].toLong() * 3_600_000 + values[offset + 1].toLong() * 60_000 +
                values[offset + 2].toLong() * 1_000 + values[offset + 3].padEnd(3, '0').toLong()
        }
    }
}
