package com.btplayer.app.engine.bt

import com.btplayer.app.core.model.MAX_TEXT_SUBTITLE_BYTES
import com.btplayer.app.core.model.TorrentFileLayout
import com.btplayer.app.core.model.textSubtitleExtensions
import org.libtorrent4j.Priority

internal val videoExtensions = setOf(
    "mp4", "mkv", "avi", "mov", "wmv", "ts", "m2ts", "flv", "webm", "m4v",
    "mpg", "mpeg", "vob", "3gp", "ogv", "rm", "rmvb", "mxf", "asf",
)
internal val coverExtensions = setOf("jpg", "jpeg", "png", "webp")
private val otherCompanionExtensions = coverExtensions + setOf("gif", "bmp", "sub", "sup")

private fun isCompanion(extension: String, sizeBytes: Long): Boolean =
    extension in otherCompanionExtensions ||
        (extension in textSubtitleExtensions && sizeBytes in 1L..MAX_TEXT_SUBTITLE_BYTES.toLong())

internal fun baselinePriority(file: TorrentFileLayout): Priority {
    if (file.isPadding) return Priority.IGNORE
    val extension = file.relativePath.substringAfterLast('.', "").lowercase()
    return when {
        extension in videoExtensions -> Priority.DEFAULT
        isCompanion(extension, file.sizeBytes) || file.sizeBytes <= 2L * 1024 * 1024 -> Priority.TOP_PRIORITY
        else -> Priority.DEFAULT
    }
}

/** Share exactly the same file selection between preview downloads and playback. */
internal fun sameStemCompanions(files: List<TorrentFileLayout>, index: Int): List<Int> {
    val video = files.getOrNull(index) ?: return emptyList()
    val stem = video.relativePath.substringBeforeLast('.')
    val directory = stem.substringBeforeLast('/', "")
    val prefix = "$stem."
    // Episode.alt.zh.srt belongs to Episode.alt.mkv if present, otherwise it can
    // accompany Episode.mkv. Match complete dot-delimited stems, not partial words.
    val otherStems = files.asSequence().filter {
        !it.isPadding && it.sizeBytes > 0 && it.relativePath.startsWith(prefix, ignoreCase = true) &&
            it.relativePath.substringBeforeLast('/', "") == directory &&
            it.relativePath.substringAfterLast('.', "").lowercase() in videoExtensions
    }.map { it.relativePath.substringBeforeLast('.') }.filter { it != stem }.toHashSet()

    fun matcher(siblings: Set<String>, ignoreCase: Boolean) = fun(name: String): Boolean {
        if (name.equals(stem, ignoreCase)) return true
        if (!name.startsWith(prefix, ignoreCase)) return false
        if (siblings.isEmpty()) return true
        var candidate = name
        while (candidate.length > stem.length) {
            if (candidate in siblings) return false
            candidate = candidate.substringBeforeLast('.')
        }
        return true
    }

    // A sibling differing only in case requires exact spelling. Longer stems still
    // reserve their subtitles even if their case is ambiguous.
    val subtitleStems = otherStems.toSortedSet(String.CASE_INSENSITIVE_ORDER)
    val subtitleMatches = matcher(subtitleStems, ignoreCase = stem !in subtitleStems)
    val exactMatches = matcher(otherStems, ignoreCase = false)
    return files.filter {
        if (!it.relativePath.startsWith(prefix, ignoreCase = true)) return@filter false
        val matches = when (it.relativePath.substringAfterLast('.', "").lowercase()) {
            "srt", "ass", "ssa", "vtt" -> subtitleMatches
            else -> exactMatches
        }
        val name = it.relativePath.substringBeforeLast('.')
        !it.isPadding && isCompanion(it.relativePath.substringAfterLast('.', "").lowercase(), it.sizeBytes) &&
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
    private var windowOnly = false
    private var urgent = emptySet<Int>()
    private val normalOverrides = baseline.indices.filter {
        priority(it, baseline[it], false, emptySet()) != fileBaseline[it]
    }

    // Keep full seeds connected while the picker is hiding other wanted pieces.
    // Completing this window alone must not end the user's download.
    fun applyChanges(
        id: Long, seeds: PlaybackSeedRetention, nextFocus: Boolean, nextUrgent: Set<Int>,
        force: Boolean, restrictToPlayback: Boolean, apply: (Map<Int, Priority>) -> Unit,
    ) {
        val patch = changes(nextFocus, nextUrgent, force, restrictToPlayback)
        seeds.applyPriorities(id, windowOnly, PlaybackSeedRetention.Reason.PLAYBACK_WINDOW) {
            apply(patch)
        }
    }

    fun changes(
        nextFocus: Boolean, nextUrgent: Set<Int>, force: Boolean = false, restrictToPlayback: Boolean = false,
    ): Map<Int, Priority> {
        val nextWindowOnly = restrictToPlayback && playback.isNotEmpty() && nextFocus && nextUrgent.isNotEmpty()
        val previous = previousPlan
        if (previous == null && !force && focused == nextFocus && windowOnly == nextWindowOnly &&
            urgent == nextUrgent
        ) return emptyMap()
        val changes = linkedMapOf<Int, Priority>()
        fun consider(piece: Int) {
            val base = baseline[piece]
            val before = previous?.current(piece) ?: current(piece)
            val after = priority(piece, base, nextFocus, nextUrgent, nextWindowOnly)
            if (before != after || (force && after != fileBaseline[piece])) changes[piece] = after
        }
        if (previous != null || windowOnly != nextWindowOnly || focused != nextFocus || (force && nextFocus)) {
            for (piece in baseline.indices) consider(piece)
        } else {
            if (force) normalOverrides.forEach(::consider)
            urgent.forEach(::consider)
            nextUrgent.forEach(::consider)
        }
        windowOnly = nextWindowOnly
        focused = nextFocus
        urgent = nextUrgent
        previousPlan = null
        return changes
    }

    private fun current(piece: Int) = priority(piece, baseline[piece], focused, urgent, windowOnly)

    private fun priority(
        piece: Int, base: Priority, focus: Boolean, urgentPieces: Set<Int>, onlyWindow: Boolean = false,
    ): Priority = when {
        piece in urgentPieces -> Priority.TOP_PRIORITY
        // LOW still allows a peer to start unrelated pieces. Leave file priorities and user selection intact.
        onlyWindow -> Priority.IGNORE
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
