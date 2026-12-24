package com.btplayer.app.engine.bt

import com.btplayer.app.core.model.TorrentFileLayout
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.LinkOption

internal data class NativeFile(val layout: TorrentFileLayout, val offset: Long)

/** Ignored data, including preview-only pieces, can live in libtorrent's part file. Its
 * piece-to-slot index must be flushed alongside the fastresume bitfield. */
internal fun needsPartFileFlush(files: List<NativeFile>, storage: Set<Int>): Boolean =
    files.any { !it.layout.isPadding && it.layout.sizeBytes > 0 && it.layout.fileIndex !in storage }

/**
 * Older snapshots can mark a shared piece complete while the part file contains data but
 * no slot index. Only a selected file that already had its own backing store can bypass
 * the whole-piece read. Keep the piece and file identities separate in the buffer pool.
 */
internal fun restoredFileBoundaries(
    files: List<NativeFile>,
    pieceLength: Int,
    selected: Set<Int>,
    backed: (Int) -> Boolean,
    verified: (Int) -> Boolean,
): Map<Int, Set<Int>> {
    if (files.size < 2 || selected.isEmpty()) return emptyMap()
    val skipped = mutableSetOf<Int>()
    val candidates = mutableMapOf<Int, MutableSet<Int>>()
    for ((layout, offset) in files) {
        if (layout.isPadding || layout.sizeBytes == 0L) continue
        val index = layout.fileIndex
        val first = PieceLocation.map(offset, 0, pieceLength).index
        val last = PieceLocation.map(offset, layout.sizeBytes - 1, pieceLength).index
        if (!backed(index)) {
            skipped.add(first)
            skipped.add(last)
        } else if (index in selected) {
            candidates.getOrPut(first) { mutableSetOf() }.add(index)
            if (last != first) candidates.getOrPut(last) { mutableSetOf() }.add(index)
        }
    }
    return candidates.filterKeys { it in skipped && verified(it) }
}

/**
 * libtorrent 2.1 stores a big-endian piece count, piece length and one slot per piece
 * (-1 for absent). A restored have-bit alone does not make an ignored subtitle readable.
 * Check only shared pieces from the snapshot. New slots may still be in memory.
 */
internal fun restoredPartSlotsAvailable(
    partFile: File,
    pieceCount: Int,
    pieceLength: Int,
    pieces: IntRange,
    restored: Set<Int>,
): Boolean {
    if (restored.isEmpty() || pieces.none { it in restored }) return true
    return try {
        if (!Files.isRegularFile(partFile.toPath(), LinkOption.NOFOLLOW_LINKS)) return false
        RandomAccessFile(partFile, "r").use { input ->
            if (input.readInt() != pieceCount || input.readInt() != pieceLength) return false
            for (piece in pieces) {
                if (piece !in restored) continue
                input.seek(8L + 4L * piece)
                if (input.readInt() !in 0 until pieceCount) return false
            }
            true
        }
    } catch (_: IOException) {
        false
    } catch (_: SecurityException) {
        false
    }
}

/** Fill only the requested file's intersection with the piece, at the usual piece-relative offset. */
internal fun readFileBoundary(root: File, file: NativeFile, pieceStart: Long, destination: ByteArray) {
    val start = maxOf(pieceStart, file.offset)
    val end = minOf(pieceStart + destination.size, file.offset + file.layout.sizeBytes)
    require(start < end && !file.layout.isPadding)
    val base = root.toPath().toRealPath()
    val path = base.resolve(file.layout.relativePath).toRealPath()
    if (!path.startsWith(base) || !Files.isRegularFile(path)) throw IOException("Invalid payload file")
    RandomAccessFile(path.toFile(), "r").use {
        it.seek(start - file.offset)
        it.readFully(destination, (start - pieceStart).toInt(), (end - start).toInt())
    }
}
