package com.btplayer.app.engine.bt

import com.btplayer.app.core.model.TorrentFileLayout
import org.libtorrent4j.Priority

internal val videoExtensions = setOf(
    "mp4", "mkv", "avi", "mov", "wmv", "ts", "m2ts", "flv", "webm", "m4v",
    "mpg", "mpeg", "vob", "3gp", "ogv", "rm", "rmvb", "mxf", "asf",
)
internal val coverExtensions = setOf("jpg", "jpeg", "png", "webp")
internal val companionExtensions = coverExtensions + setOf("gif", "bmp", "srt", "ass", "ssa", "vtt", "sub", "sup")

/** Share exactly the same file selection between preview downloads and playback. */
internal fun sameStemCompanions(files: List<TorrentFileLayout>, index: Int): List<Int> {
    val video = files.getOrNull(index) ?: return emptyList()
    val stem = video.relativePath.substringBeforeLast('.')
    val directory = stem.substringBeforeLast('/', "")
    val prefix = "$stem."
    // Episode.alt.zh.srt belongs to Episode.alt.mkv if present, otherwise it can
    // accompany Episode.mkv. Match complete dot-delimited stems, not partial words.
    val otherStems = files.asSequence().filter {
        !it.isPadding && it.sizeBytes > 0 && it.relativePath.startsWith(prefix) &&
            it.relativePath.substringAfterLast('.', "").lowercase() in videoExtensions
    }.map { it.relativePath.substringBeforeLast('.') }.filter { it != stem }.toHashSet()

    fun matches(name: String): Boolean {
        if (name == stem) return true
        if (!name.startsWith(prefix)) return false
        if (otherStems.isEmpty()) return true
        var candidate = name
        while (candidate.length > stem.length) {
            if (candidate in otherStems) return false
            candidate = candidate.substringBeforeLast('.')
        }
        return true
    }
    return files.filter {
        val name = it.relativePath.substringBeforeLast('.')
        !it.isPadding && it.relativePath.substringAfterLast('.', "").lowercase() in companionExtensions &&
            name.substringBeforeLast('/', "") == directory && matches(name)
    }.map { it.fileIndex }
}

/** A null selection means pause while preserving the last selected file. */
internal fun changeFileSelection(current: Set<Int>, index: Int, selected: Boolean): Set<Int>? =
    if (selected) current + index else if (current == setOf(index)) null else current - index

internal fun Array<Priority>.raiseFilePieces(pieces: IntRange, priority: Priority) {
    for (piece in pieces) this[piece] = maxOf(this[piece], priority)
}

/** Diffs the requested picker priorities against the last applied window. */
internal class PiecePriorityPlan(
    private val baseline: Array<Priority>,
    private val bookends: Set<Int>,
    private val playback: Set<Int> = emptySet(),
    private val fileBaseline: Array<Priority> = baseline,
    previous: PiecePriorityPlan? = null,
    /** Same-stem subtitles and the automatic cover image: ranked like playback pieces while a playback session exists. */
    private val companionPieces: Set<Int> = emptySet(),
) {
    private var previousPlan = previous
    private var focused = false
    private var urgent = emptySet<Int>()
    private val normalOverrides = baseline.indices.filter {
        priority(it, baseline[it], false, emptySet()) != fileBaseline[it]
    }

    fun changes(nextFocus: Boolean, nextUrgent: Set<Int>, force: Boolean = false): Map<Int, Priority> {
        val previous = previousPlan
        if (previous == null && !force && focused == nextFocus && urgent == nextUrgent) return emptyMap()
        val changes = linkedMapOf<Int, Priority>()
        fun consider(piece: Int) {
            val base = baseline[piece]
            val before = previous?.current(piece) ?: priority(piece, base, focused, urgent)
            val after = priority(piece, base, nextFocus, nextUrgent)
            if (before != after || (force && after != fileBaseline[piece])) changes[piece] = after
        }
        if (previous != null || ((focused || nextFocus) && (focused != nextFocus || force))) {
            for (piece in baseline.indices) consider(piece)
        } else {
            if (force) normalOverrides.forEach(::consider)
            urgent.forEach(::consider)
            nextUrgent.forEach(::consider)
        }
        focused = nextFocus
        urgent = nextUrgent
        previousPlan = null
        return changes
    }

    private fun current(piece: Int) = priority(piece, baseline[piece], focused, urgent)

    private fun priority(piece: Int, base: Priority, focus: Boolean, urgentPieces: Set<Int>): Priority = when {
        piece in urgentPieces -> Priority.TOP_PRIORITY
        piece in playback -> if (focus) Priority.TWO else Priority.SIX
        playback.isNotEmpty() && piece in companionPieces -> if (focus) Priority.TWO else Priority.SIX
        focus && base != Priority.IGNORE -> Priority.LOW
        piece in bookends && !focus -> if (playback.isEmpty()) Priority.TOP_PRIORITY else Priority.FIVE
        else -> if (playback.isEmpty()) base else minOf(base, Priority.FIVE)
    }

    private var tailPiece: Int? = previous?.tailPiece
    private var verifiedAtTail = 0

    /** Applied after changes(). Restore the latest file selection and prefetch window on exit. */
    fun tailTransition(only: Int?, verifiedCount: Int = 0, verified: (Int) -> Boolean = { false }): Array<Priority>? {
        if (tailPiece == only && (only == null || verifiedAtTail == verifiedCount)) return null
        tailPiece = only
        verifiedAtTail = verifiedCount
        return Array(baseline.size) { piece ->
            when {
                only == null -> current(piece)
                piece == only -> Priority.TOP_PRIORITY
                // Ignored, already verified pieces can still count against the native end-game
                // threshold. Keep their priority nonzero without requesting any missing data.
                verified(piece) -> Priority.LOW
                else -> Priority.IGNORE
            }
        }
    }
}
