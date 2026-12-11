package com.btplayer.app.engine.bt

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
): List<IntRange> {
    val fallback = videoBookends(fileOffset, size, pieceLength)
    if (fallback.isEmpty()) return fallback
    val bytes = index ?: probe
    if (bytes == null) return fallback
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
