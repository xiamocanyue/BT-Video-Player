package com.btplayer.app.engine.player

import com.btplayer.app.core.model.PieceTrackRole
import com.btplayer.app.domain.CachedRangeSegment
import com.btplayer.app.domain.CachedTimeRanges

internal data class ByteTimePoint(val offset: Long, val timeMs: Long)

internal data class ContinuousPlayableResult(
    val playableMs: Long?,
    val estimated: Boolean,
    val videoEndMs: Long?,
    val audioEndMs: Long?,
    val blockingRole: PieceTrackRole?,
    val blockingPiece: Int?,
) {
    fun coversEnd(positionMs: Long, durationMs: Long?): Boolean =
        !estimated && blockingPiece == null && playableMs != null && durationMs != null &&
            durationMs > 0 && positionMs in 0L..durationMs && playableMs >= durationMs - positionMs
}

/**
 * Computes contiguous verified playable duration from [positionMs] using track sample tables and verified bitmap.
 *
 * - Finds the first required missing piece per track (video + selected audio).
 * - Takes `min(videoEndMs, audioEndMs) - positionMs`, clamped to `[0, remainingDuration]`.
 * - When no audio track exists, uses video only.
 * - On seek ([requireLeadingKeyframe] = true), missing pieces of the preceding keyframe truncate to 0.
 * - Never sums mpv's decoded buffer with BT verified disk data.
 */
internal fun computeContinuousPlayable(
    positionMs: Long,
    durationMs: Long?,
    mediaIndex: ContainerMediaIndex?,
    fileOffset: Long,
    fileSize: Long,
    pieceLength: Int,
    isVerified: (Int) -> Boolean,
    audioTrackId: Int? = null,
    audioTrackOrdinal: Int = 0,
    audioConfirmed: Boolean = true,
    requireLeadingKeyframe: Boolean = false,
): ContinuousPlayableResult {
    val pos = positionMs.coerceAtLeast(0L)
    if (fileSize <= 0L || pieceLength <= 0) {
        return ContinuousPlayableResult(null, estimated = true, null, null, null, null)
    }
    val video = mediaIndex?.primaryVideo
    if (mediaIndex == null || video == null) {
        return ContinuousPlayableResult(null, estimated = true, null, null, null, null)
    }
    val totalDuration = durationMs?.takeIf { it > 0L } ?: mediaIndex.durationMs.takeIf { it > 0L }
    val remaining = totalDuration?.let { (it - pos).coerceAtLeast(0L) } ?: Long.MAX_VALUE

    val videoRes = video.contiguousEndMs(
        fromMs = pos,
        fileOffset = fileOffset,
        fileSize = fileSize,
        pieceLength = pieceLength,
        isVerified = isVerified,
        requireLeadingKeyframe = requireLeadingKeyframe,
    )
    val audio = mediaIndex.audioTrack(audioTrackId, audioTrackOrdinal)
    if (audio == null) {
        val playable = (videoRes.endMs - pos).coerceIn(0L, remaining)
        val role = if (videoRes.blockingPiece != null) PieceTrackRole.VIDEO else null
        return ContinuousPlayableResult(
            playableMs = playable,
            estimated = !mediaIndex.exact,
            videoEndMs = videoRes.endMs,
            audioEndMs = null,
            blockingRole = role,
            blockingPiece = videoRes.blockingPiece,
        )
    }

    val audioRes = audio.contiguousEndMs(
        fromMs = pos,
        fileOffset = fileOffset,
        fileSize = fileSize,
        pieceLength = pieceLength,
        isVerified = isVerified,
        requireLeadingKeyframe = false,
    )
    val effectiveEnd = minOf(videoRes.endMs, audioRes.endMs)
    val playable = (effectiveEnd - pos).coerceIn(0L, remaining)
    val (blockingRole, blockingPiece) = when {
        audioRes.blockingPiece != null && (videoRes.blockingPiece == null || audioRes.endMs <= videoRes.endMs) ->
            PieceTrackRole.AUDIO to audioRes.blockingPiece
        videoRes.blockingPiece != null ->
            PieceTrackRole.VIDEO to videoRes.blockingPiece
        else -> null to null
    }
    return ContinuousPlayableResult(
        playableMs = playable,
        estimated = !mediaIndex.exact || !audioConfirmed,
        videoEndMs = videoRes.endMs,
        audioEndMs = audioRes.endMs,
        blockingRole = blockingRole,
        blockingPiece = blockingPiece,
    )
}

/**
 * Filters [snapSegments] so quick-jump & scrub snapping avoid time ranges whose audio track is missing pieces.
 * Preserves [snapSegments] unchanged when there is no audio track or no verified bitmap.
 */
internal fun filterSnapSegmentsByAudio(
    snapSegments: List<CachedRangeSegment>?,
    durationMs: Long?,
    mediaIndex: ContainerMediaIndex?,
    fileOffset: Long,
    fileSize: Long,
    pieceLength: Int,
    isVerified: (Int) -> Boolean,
    audioTrackId: Int? = null,
    audioTrackOrdinal: Int = 0,
): List<CachedRangeSegment>? {
    if (snapSegments.isNullOrEmpty() || durationMs == null || durationMs <= 0L ||
        mediaIndex == null || fileSize <= 0L || pieceLength <= 0
    ) return snapSegments
    val audio = mediaIndex.audioTrack(audioTrackId, audioTrackOrdinal) ?: return snapSegments
    val safe = mutableListOf<CachedRangeSegment>()
    for (seg in snapSegments) {
        val segStartMs = (seg.startFraction.toDouble() * durationMs).toLong().coerceIn(0L, durationMs)
        val segEndMs = (seg.endFraction.toDouble() * durationMs).toLong().coerceIn(segStartMs, durationMs)
        if (segEndMs <= segStartMs) continue
        val windows = audio.byteRangesForWindow(segStartMs, segEndMs, includeLeadingKeyframe = false)
        if (windows.isEmpty()) {
            safe.add(seg)
            continue
        }
        var runStartMs: Long? = null
        var runEndMs = segStartMs
        for (w in windows) {
            val startOff = w.byteOffset.coerceIn(0L, fileSize - 1L)
            val endOff = (startOff + w.byteLength.coerceAtLeast(1L) - 1L).coerceIn(startOff, fileSize - 1L)
            val firstPiece = ((fileOffset + startOff) / pieceLength).toInt()
            val lastPiece = ((fileOffset + endOff) / pieceLength).toInt()
            val ok = (firstPiece..lastPiece).all(isVerified)
            val wStart = maxOf(segStartMs, w.timeRangeMs.first)
            val wEnd = minOf(segEndMs, w.timeRangeMs.last)
            if (ok) {
                if (runStartMs == null) runStartMs = wStart
                if (wEnd > runEndMs) runEndMs = wEnd
            } else if (runStartMs != null) {
                if (runEndMs > runStartMs) {
                    safe.add(CachedRangeSegment((runStartMs.toDouble() / durationMs).toFloat(), (runEndMs.toDouble() / durationMs).toFloat()))
                }
                runStartMs = null
                runEndMs = wEnd
            }
        }
        if (runStartMs != null && runEndMs > runStartMs) {
            safe.add(CachedRangeSegment((runStartMs.toDouble() / durationMs).toFloat(), (runEndMs.toDouble() / durationMs).toFloat()))
        }
    }
    return safe
}

internal class PlaybackByteTime {
    private val samples = arrayListOf<ByteTimePoint>()
    var keyframes: List<ByteTimePoint> = emptyList()
        private set

    /** Copy of the observed (offset, time) samples, sorted by offset and strictly monotonic in both axes. */
    fun sampleSnapshot(): List<ByteTimePoint> = samples.toList()

    fun installIndex(points: List<ByteTimePoint>) {
        keyframes = buildList {
            for (point in points.sortedBy { it.offset }) {
                val previous = lastOrNull()
                if (previous == null || (previous.offset < point.offset && previous.timeMs < point.timeMs)) add(point)
            }
        }
    }

    /**
     * Records one (stream byte offset, playback time) observation. Samples closer than the minimum time gap to a
     * neighbour are ignored, which keeps both axes strictly monotonic. When the list is full the most redundant
     * interior sample is dropped instead of refusing new ones.
     */
    fun addSample(offset: Long, timeMs: Long, durationMs: Long? = null) {
        if (offset <= 0 || timeMs <= 0) return
        val gap = maxOf(MIN_SAMPLE_GAP_MS, (durationMs ?: 0L) / MAX_SAMPLES)
        val result = samples.binarySearchBy(offset) { it.offset }
        if (result >= 0) return
        val at = -result - 1
        if (samples.getOrNull(at - 1)?.let { timeMs - it.timeMs < gap } == true ||
            samples.getOrNull(at)?.let { it.timeMs - timeMs < gap } == true
        ) return
        samples.add(at, ByteTimePoint(offset, timeMs))
        if (samples.size > MAX_SAMPLES) dropMostRedundantSample()
    }

    private fun dropMostRedundantSample() {
        var best = -1
        var bestSpan = Long.MAX_VALUE
        for (index in 1 until samples.size - 1) {
            val span = samples[index + 1].timeMs - samples[index - 1].timeMs
            if (span < bestSpan) {
                bestSpan = span
                best = index
            }
        }
        if (best >= 0) samples.removeAt(best)
    }

    fun keyframeAt(timeMs: Long): ByteTimePoint? {
        val index = keyframes.binarySearchBy(timeMs) { it.timeMs }
        return keyframes.getOrNull(if (index >= 0) index else -index - 2)
    }

    private class Anchors(val points: List<ByteTimePoint>, val indexed: List<ByteTimePoint>, val hasIndex: Boolean)

    /** The shared (offset, time) polyline used by both [ranges] and [offsetAt]; null when fewer than 2 observations. */
    private fun anchors(size: Long, duration: Long): Anchors? {
        val valid: (ByteTimePoint) -> Boolean = { it.offset in 0 until size && it.timeMs in 0 until duration }
        val indexed = keyframes.filter(valid)
        val observed = if (indexed.size >= 2) indexed else samples.filter(valid)
        if (observed.size < 2) return null
        val points = listOf(ByteTimePoint(0, 0)) +
            observed.filter { it.offset > 0 && it.timeMs > 0 } + ByteTimePoint(size, duration)
        return Anchors(points, indexed, indexed.size >= 2)
    }

    /** Byte offset (0..size) to time in milliseconds. */
    private fun timeAt(points: List<ByteTimePoint>, byte: Long): Double {
        val index = points.binarySearchBy(byte) { it.offset }
        if (index >= 0) return points[index].timeMs.toDouble()
        val right = points[-index - 1]
        val left = points[-index - 2]
        val weight = (byte - left.offset).toDouble() / (right.offset - left.offset)
        return left.timeMs + weight * (right.timeMs - left.timeMs)
    }

    /** Time in milliseconds to byte offset; the inverse of [timeAt], clamped to the first and last point. */
    private fun byteAt(points: List<ByteTimePoint>, timeMs: Long): Long {
        val index = points.binarySearchBy(timeMs) { it.timeMs }
        if (index >= 0) return points[index].offset
        val insert = -index - 1
        if (insert <= 0) return points.first().offset
        if (insert >= points.size) return points.last().offset
        val left = points[insert - 1]
        val right = points[insert]
        val weight = (timeMs - left.timeMs).toDouble() / (right.timeMs - left.timeMs)
        return (left.offset + weight * (right.offset - left.offset)).toLong()
    }

    /**
     * Estimated byte offset for a playback time, or null when neither the duration nor any sample is known.
     * With no keyframe index it uses the same observed points as [ranges]; with fewer than two observations it
     * degrades to the linear time / duration * size estimate.
     */
    fun offsetAt(timeMs: Long, size: Long, durationMs: Long?): Long? {
        if (size <= 0) return null
        val duration = durationMs?.takeIf { it > 0 }
        if (duration == null) {
            val observed = samples.filter { it.offset in 1 until size }
            if (observed.isEmpty()) return null
            return byteAt(listOf(ByteTimePoint(0, 0)) + observed, timeMs.coerceAtLeast(0)).coerceIn(0, size - 1)
        }
        val points = anchors(size, duration)?.points ?: listOf(ByteTimePoint(0, 0), ByteTimePoint(size, duration))
        return byteAt(points, timeMs.coerceIn(0, duration)).coerceIn(0, size - 1)
    }

    /**
     * Maps cached byte ranges to time fractions. [pieceBytes] is the torrent piece length (0 when unknown); it is
     * only used to build [CachedTimeRanges.snapSegments]: null when it is unknown, otherwise the computed list (which
     * is empty when nothing in the cached ranges is safe to seek into).
     */
    fun ranges(
        bytes: List<CachedRangeSegment>,
        size: Long,
        durationMs: Long?,
        pieceBytes: Long = 0L,
    ): CachedTimeRanges {
        if (bytes.isEmpty() || bytes == listOf(CachedRangeSegment(0f, 1f))) return CachedTimeRanges(bytes, false)
        val duration = durationMs?.takeIf { it > 0 }
            ?: return CachedTimeRanges(bytes, true, marginSegments(bytes, size, pieceBytes))
        val found = anchors(size, duration)
            ?: return CachedTimeRanges(bytes, true, marginSegments(bytes, size, pieceBytes))
        val points = found.points
        fun fraction(byteFraction: Float): Float {
            val byte = (byteFraction.toDouble() * size).toLong().coerceIn(0, size)
            return (timeAt(points, byte) / duration).toFloat()
        }
        val segments = bytes.map { CachedRangeSegment(fraction(it.startFraction), fraction(it.endFraction)) }
        val snap = if (pieceBytes > 0 && size > 0) safeSegments(bytes, size, duration, pieceBytes, found) else null
        return CachedTimeRanges(segments, estimated = !found.hasIndex, snapSegments = snap)
    }

    private fun safeSegments(
        bytes: List<CachedRangeSegment>,
        size: Long,
        duration: Long,
        pieceBytes: Long,
        anchors: Anchors,
    ): List<CachedRangeSegment> = bytes.mapNotNull { seg ->
        val startByte = (seg.startFraction.toDouble() * size).toLong().coerceIn(0, size)
        val endByte = (seg.endFraction.toDouble() * size).toLong().coerceIn(0, size)
        val rightByte = if (seg.endFraction >= 1f || endByte >= size) size else endByte - pieceBytes
        if (rightByte <= startByte) return@mapNotNull null
        val right = (timeAt(anchors.points, rightByte) / duration).toFloat()
        val left = when {
            startByte <= 0L -> 0f
            anchors.hasIndex -> {
                val found = anchors.indexed.binarySearchBy(startByte) { it.offset }
                val frame = anchors.indexed.getOrNull(if (found >= 0) found else -found - 1)
                    ?: return@mapNotNull null
                (frame.timeMs.toDouble() / duration).toFloat()
            }
            else -> (timeAt(anchors.points, (startByte + pieceBytes).coerceAtMost(size)) / duration).toFloat()
        }
        if (right > left) CachedRangeSegment(left, right) else null
    }

    private fun marginSegments(bytes: List<CachedRangeSegment>, size: Long, pieceBytes: Long): List<CachedRangeSegment>? {
        if (pieceBytes <= 0 || size <= 0) return null
        val margin = (pieceBytes.toDouble() / size).toFloat()
        return bytes.mapNotNull { seg ->
            val start = if (seg.startFraction <= 0f) 0f else seg.startFraction + margin
            val end = if (seg.endFraction >= 1f) 1f else seg.endFraction - margin
            if (end > start) CachedRangeSegment(start, end) else null
        }
    }

    private companion object {
        const val MAX_SAMPLES = 512
        const val MIN_SAMPLE_GAP_MS = 500L
    }
}
