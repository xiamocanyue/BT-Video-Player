package com.btplayer.app.engine.player

import com.btplayer.app.domain.CachedRangeSegment
import com.btplayer.app.domain.CachedTimeRanges

internal data class ByteTimePoint(val offset: Long, val timeMs: Long)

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

    /**
     * Right edge: one piece back from the cached end, then mapped to time (segments reaching EOF keep their end).
     * Left edge: the first cached keyframe at or after the segment start when an index exists, otherwise one piece
     * in from the start. Segments that become empty are dropped.
     */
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

    /**
     * Fallback when no time mapping exists: shrink the byte fractions by one piece on each side. Null when the piece
     * length or the file size is unknown.
     */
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
