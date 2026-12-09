package com.btplayer.app.engine.bt

internal fun videoBookends(fileOffset: Long, size: Long, pieceLength: Int): List<IntRange> {
    if (size == 0L) return emptyList()
    val bytes = minOf(size, maxOf(pieceLength.toLong(), 4L * 1024 * 1024))
    fun piece(offset: Long) = PieceLocation.map(fileOffset, offset, pieceLength).index
    val head = piece(0)..piece(bytes - 1)
    val tail = piece(size - bytes)..piece(size - 1)
    return if (head.last.toLong() + 1 >= tail.first) listOf(head.first..tail.last) else listOf(head, tail)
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
