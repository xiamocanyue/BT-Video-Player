package com.btplayer.app.engine.bt

import com.btplayer.app.core.model.PieceTrackRole
import com.btplayer.app.engine.player.ContainerMediaIndex
import com.btplayer.app.engine.player.ContainerSeekIndex
import com.btplayer.app.engine.player.ContainerTrackIndex
import com.btplayer.app.engine.player.IndexedContainer

internal data class TrackPieceNeed(
    val piece: Int,
    val role: PieceTrackRole,
    val neededInMs: Int,
    val urgent: Boolean,
)

internal data class DualTrackPlan(
    val generation: Long,
    val epoch: Long,
    val positionMs: Long,
    val videoPieces: List<TrackPieceNeed>,
    val audioPieces: List<TrackPieceNeed>,
    val estimated: Boolean = false,
    val paused: Boolean = false,
)

internal fun videoBookends(fileOffset: Long, size: Long, pieceLength: Int): List<IntRange> {
    if (size == 0L) return emptyList()
    val bytes = minOf(size, maxOf(pieceLength.toLong(), 4L * 1024 * 1024))
    fun piece(offset: Long) = PieceLocation.map(fileOffset, offset, pieceLength).index
    val head = piece(0)..piece(bytes - 1)
    val tail = piece(size - bytes)..piece(size - 1)
    return if (head.last.toLong() + 1 >= tail.first) listOf(head.first..tail.last) else listOf(head, tail)
}

internal fun videoStartupRanges(
    fileOffset: Long, size: Long, pieceLength: Int, index: LongRange? = null, probe: LongRange? = null,
    container: IndexedContainer? = null,
): List<IntRange> {
    val fallback = videoBookends(fileOffset, size, pieceLength)
    if (fallback.isEmpty()) return fallback
    val bytes = index ?: probe
    if (bytes == null) return fallback
    // Bound speculative scheduling before allocating a list of every missing piece.
    val limit = if (index != null && container == IndexedContainer.MP4) {
        ContainerSeekIndex.MAX_MP4_MOOV
    } else 12 * 1024 * 1024
    if (bytes.isEmpty() || bytes.first < 0 || bytes.last >= size || bytes.last - bytes.first >= limit) return fallback
    val required = PieceLocation.map(fileOffset, bytes.first, pieceLength).index..
        PieceLocation.map(fileOffset, bytes.last, pieceLength).index
    val base = if (index == null) fallback else listOf(fallback.first())
    return (base + listOf(required)).sortedBy { it.first }.fold(mutableListOf()) { ranges, range ->
        val last = ranges.lastOrNull()
        if (last != null && range.first.toLong() <= last.last.toLong() + 1) {
            ranges[ranges.lastIndex] = last.first..maxOf(last.last, range.last)
        } else ranges.add(range)
        ranges
    }
}

internal fun playbackWindowPieces(pieceLength: Int, bitrateBitsPerSecond: Long?): Int {
    val mebibyte = 1024L * 1024
    val bytes = bitrateBitsPerSecond?.takeIf { it > 0 }?.let {
        (it / 8).coerceAtMost(64 * mebibyte) * 25
    } ?: 16 * mebibyte
    val bounded = bytes.coerceIn(8 * mebibyte, 64 * mebibyte)
    return ((bounded + pieceLength - 1) / pieceLength).coerceAtLeast(3).toInt()
}

// libtorrent4j 2.1.0-39 can report findLastClear() == -31 for 32 missing pieces.
// Only a complete, fully verified snapshot can rule out the tail without testing its bits.
internal fun playbackScanEnd(pieceCount: Int, snapshotSize: Int, allSet: Boolean): Int =
    if (snapshotSize == pieceCount && allSet) -1 else pieceCount - 1

/** Cached bytes still occupy the window. Extend it only enough to find the first three gaps. */
internal fun missingPlaybackPieces(
    head: Int, last: Int, windowPieces: Int, isVerified: (Int) -> Boolean,
): List<Int> = buildList {
    val windowEnd = head.toLong() + windowPieces - 1
    for (piece in head..last) {
        if (piece > windowEnd && size >= 3) break
        if (!isVerified(piece)) add(piece)
    }
}

internal fun playbackDeadlineMs(piecesAhead: Int, pieceLength: Int, bitrateBitsPerSecond: Long?): Int {
    val bitrate = bitrateBitsPerSecond?.takeIf { it > 0 } ?: (16L * 1024 * 1024 * 8 / 25)
    return (piecesAhead.toDouble() * pieceLength * 8_000 / bitrate)
        .coerceIn(1_000.0, Int.MAX_VALUE.toDouble()).toInt()
}

/**
 * Builds a dual-track (video + selected audio) time-based prefetch plan from [mediaIndex].
 *
 * - Urgent horizon (`[positionMs, positionMs + urgentHorizonMs]`): prioritized with tight deadlines for BOTH tracks.
 * - Prefetch horizon (`(urgentHorizonMs, prefetchHorizonMs]`): prefetched without flooding urgent deadlines;
 *   skipped when [paused] is true to stop remote expansion.
 * - Never includes gap pieces between video and audio byte regions.
 */
internal fun buildDualTrackPlan(
    mediaIndex: ContainerMediaIndex,
    fileOffset: Long,
    fileSize: Long,
    pieceLength: Int,
    positionMs: Long,
    generation: Long,
    epoch: Long,
    audioTrackId: Int? = null,
    audioTrackOrdinal: Int = 0,
    audioConfirmed: Boolean = true,
    paused: Boolean = false,
    urgentHorizonMs: Long = DUAL_URGENT_HORIZON_MS,
    prefetchHorizonMs: Long = DUAL_PREFETCH_HORIZON_MS,
    maxPrefetchBytes: Long = DUAL_MAX_PREFETCH_BYTES,
): DualTrackPlan? {
    val video = mediaIndex.primaryVideo ?: return null
    if (fileSize <= 0L || pieceLength <= 0) return null
    val clampedPos = positionMs.coerceAtLeast(0L)
    val horizonMs = if (paused) minOf(urgentHorizonMs, PAUSED_HORIZON_MS) else prefetchHorizonMs
    val maxPieces = maxOf(6, (maxPrefetchBytes / pieceLength).toInt())

    fun collectTrackNeeds(
        track: ContainerTrackIndex,
        role: PieceTrackRole,
        includeLeadingKeyframe: Boolean,
        pieceBudget: Int,
    ): List<TrackPieceNeed> {
        val windows = track.byteRangesForWindow(clampedPos, clampedPos + horizonMs, includeLeadingKeyframe)
        if (windows.isEmpty()) return emptyList()
        val earliestByPiece = linkedMapOf<Int, Pair<Int, Boolean>>()
        for (w in windows) {
            val startOff = w.byteOffset.coerceIn(0L, fileSize - 1L)
            val endOff = (startOff + w.byteLength.coerceAtLeast(1L) - 1L).coerceIn(startOff, fileSize - 1L)
            val firstPiece = PieceLocation.map(fileOffset, startOff, pieceLength).index
            val lastPiece = PieceLocation.map(fileOffset, endOff, pieceLength).index
            val relMs = (w.timeRangeMs.first - clampedPos).coerceIn(0L, 60_000L).toInt()
            val isUrgent = relMs <= urgentHorizonMs
            for (p in firstPiece..lastPiece) {
                val existing = earliestByPiece[p]
                if (existing == null) {
                    if (earliestByPiece.size >= pieceBudget) break
                    earliestByPiece[p] = relMs to isUrgent
                } else {
                    val bestMs = minOf(existing.first, relMs)
                    earliestByPiece[p] = bestMs to (existing.second || isUrgent)
                }
            }
            if (earliestByPiece.size >= pieceBudget) break
        }
        return earliestByPiece.entries.map { (piece, info) ->
            TrackPieceNeed(piece, role, info.first, info.second)
        }
    }

    val audio = mediaIndex.audioTrack(audioTrackId, audioTrackOrdinal)
    // Reserve enough piece slots for audio even when video is large so audio never gets squeezed out.
    val audioBudget = if (audio != null) maxOf(6, maxPieces / 3) else 0
    val videoBudget = (maxPieces - audioBudget).coerceAtLeast(4)
    val videoNeeds = collectTrackNeeds(video, PieceTrackRole.VIDEO, includeLeadingKeyframe = true, pieceBudget = videoBudget)
    val audioNeeds = audio?.let {
        collectTrackNeeds(it, PieceTrackRole.AUDIO, includeLeadingKeyframe = false, pieceBudget = audioBudget)
    }.orEmpty()
    if (videoNeeds.isEmpty() && audioNeeds.isEmpty()) return null
    val estimated = !mediaIndex.exact || (audio != null && !audioConfirmed)
    return DualTrackPlan(
        generation = generation,
        epoch = epoch,
        positionMs = clampedPos,
        videoPieces = videoNeeds,
        audioPieces = audioNeeds,
        estimated = estimated,
        paused = paused,
    )
}

internal const val DUAL_URGENT_HORIZON_MS = 10_000L
internal const val DUAL_PREFETCH_HORIZON_MS = 30_000L
internal const val PAUSED_HORIZON_MS = 3_000L
internal const val DUAL_MAX_PREFETCH_BYTES = 32L * 1024 * 1024
