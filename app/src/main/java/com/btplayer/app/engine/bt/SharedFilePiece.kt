package com.btplayer.app.engine.bt

import com.btplayer.app.core.model.TorrentFileLayout
import com.btplayer.app.core.model.textSubtitleExtensions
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

internal data class RestoredBoundary(val backedFiles: Set<Int>, val partEnd: Int)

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
    payloadLength: (TorrentFileLayout) -> Long = { 0L },
    verified: (Int) -> Boolean,
): Map<Int, RestoredBoundary> {
    if (files.size < 2 || selected.isEmpty()) return emptyMap()
    val partEnds = mutableMapOf<Int, Int>()
    val candidates = mutableMapOf<Int, MutableSet<Int>>()
    for ((layout, offset) in files) {
        if (layout.isPadding || layout.sizeBytes == 0L) continue
        val index = layout.fileIndex
        val first = PieceLocation.map(offset, 0, pieceLength)
        val last = PieceLocation.map(offset, layout.sizeBytes - 1, pieceLength)
        val leading = first.offset > 0 && verified(first.index)
        val trailing = last.offset + 1 < pieceLength && index < files.lastIndex && verified(last.index)
        if (!leading && !trailing) continue

        // Pausing can save IGNORE for every file, even a partially downloaded video.
        // Only probe selected files at verified boundaries, before priorities change.
        val bytes = when {
            backed(index) -> layout.sizeBytes
            index in selected -> payloadLength(layout)
            else -> 0L
        }
        fun include(piece: Int, end: Int, requiredBytes: Long) {
            if (bytes < requiredBytes) {
                // A native whole-piece read also visits other ignored files in this slot.
                partEnds[piece] = maxOf(partEnds[piece] ?: 0, end)
            } else if (index in selected) {
                candidates.getOrPut(piece) { mutableSetOf() }.add(index)
            }
        }
        if (first.index == last.index) {
            include(first.index, last.offset + 1, layout.sizeBytes)
        } else {
            if (leading) include(first.index, pieceLength, (pieceLength - first.offset).toLong())
            if (trailing) include(last.index, last.offset + 1, layout.sizeBytes)
        }
    }
    return candidates.filterKeys { it in partEnds }.mapValues { (piece, files) ->
        RestoredBoundary(files, partEnds.getValue(piece))
    }
}

/**
 * Playback can pin a subtitle while a paused torrent still stores it entirely in .parts.
 * Asking libtorrent to stat a separate file at add time would reject the whole snapshot.
 * Only defer a subtitle if every piece is a verified boundary backed by another file.
 */
internal fun resumeStorageFiles(
    files: List<NativeFile>,
    pieceLength: Int,
    selected: Set<Int>,
    boundaries: Map<Int, RestoredBoundary>,
): Set<Int> {
    if (boundaries.isEmpty()) return selected
    return selected.filterNotTo(mutableSetOf()) { index ->
        val (layout, offset) = files[index]
        if (layout.isPadding || layout.sizeBytes == 0L ||
            layout.relativePath.substringAfterLast('.', "").lowercase() !in textSubtitleExtensions
        ) return@filterNotTo false
        val first = PieceLocation.map(offset, 0, pieceLength).index
        val last = PieceLocation.map(offset, layout.sizeBytes - 1, pieceLength).index
        (first..last).all { piece ->
            val boundary = boundaries[piece] ?: return@all false
            index !in boundary.backedFiles
        }
    }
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
    restored: Map<Int, RestoredBoundary>,
): Boolean {
    if (restored.isEmpty() || pieces.none { it in restored }) return true
    return try {
        if (!Files.isRegularFile(partFile.toPath(), LinkOption.NOFOLLOW_LINKS)) return false
        RandomAccessFile(partFile, "r").use { input ->
            if (input.readInt() != pieceCount || input.readInt() != pieceLength) return false
            // libtorrent rounds the slot table up to 1 KiB. Only ignored ranges are
            // written, so the final slot can legitimately be shorter than a full piece.
            val headerSize = (8L + 4L * pieceCount + 1023) / 1024 * 1024
            val length = input.length()
            for (piece in pieces) {
                val boundary = restored[piece] ?: continue
                input.seek(8L + 4L * piece)
                val slot = input.readInt()
                if (slot !in 0 until pieceCount) return false
                if (length < headerSize + slot.toLong() * pieceLength + boundary.partEnd) return false
            }
            true
        }
    } catch (_: IOException) {
        false
    } catch (_: SecurityException) {
        false
    }
}

private fun boundaryPayload(root: File, layout: TorrentFileLayout): File {
    val base = root.toPath().toRealPath()
    val path = base.resolve(layout.relativePath).toRealPath()
    if (!path.startsWith(base) || !Files.isRegularFile(path) || !Files.isReadable(path)) {
        throw IOException("Invalid payload file")
    }
    return path.toFile()
}

internal fun boundaryPayloadLength(root: File, layout: TorrentFileLayout): Long = try {
    boundaryPayload(root, layout).length()
} catch (_: IOException) {
    0L
} catch (_: SecurityException) {
    0L
}

/** Only subtitles deferred by resumeStorageFiles depend entirely on restored slots. */
internal inline fun unavailableRestoredSubtitles(
    selected: Set<Int>, storage: Set<Int>, available: (Int) -> Boolean,
): Set<Int> {
    if (selected.size == storage.size) return emptySet()
    return selected.filterTo(mutableSetOf()) { it !in storage && !available(it) }
}

/** Fill only the requested file's intersection with the piece, at the usual piece-relative offset. */
internal fun readFileBoundary(root: File, file: NativeFile, pieceStart: Long, destination: ByteArray) {
    val start = maxOf(pieceStart, file.offset)
    val end = minOf(pieceStart + destination.size, file.offset + file.layout.sizeBytes)
    require(start < end && !file.layout.isPadding)
    RandomAccessFile(boundaryPayload(root, file.layout), "r").use {
        it.seek(start - file.offset)
        it.readFully(destination, (start - pieceStart).toInt(), (end - start).toInt())
    }
}
