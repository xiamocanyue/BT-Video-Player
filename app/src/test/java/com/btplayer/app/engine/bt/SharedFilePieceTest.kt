package com.btplayer.app.engine.bt

import com.btplayer.app.core.model.TorrentFileLayout
import com.btplayer.app.engine.assertEquals
import java.io.DataOutputStream
import java.io.EOFException
import java.io.RandomAccessFile
import java.nio.file.Files

class SharedFilePieceTest {
    private fun file(index: Int, offset: Long, size: Long, padding: Boolean = false) =
        NativeFile(TorrentFileLayout(index, "file$index.mp4", size, padding), offset)

    fun snapshotsFlushOnlyWhenFilesCanUsePartStorage() {
        val files = listOf(file(0, 0, 7), file(1, 7, 12), file(2, 19, 0), file(3, 19, 5, true))
        check(needsPartFileFlush(files, setOf(1)))
        check(needsPartFileFlush(files, emptySet()))
        check(!needsPartFileFlush(files, setOf(0, 1)))
    }

    fun onlyVerifiedSharedBoundariesWithBackingFilesQualify() {
        val files = listOf(file(0, 0, 2_001_226), file(1, 2_001_226, 6_387_382))
        val selected = setOf(1)
        fun boundaries(have: Boolean, backed: Set<Int>) =
            restoredFileBoundaries(files, 2_097_152, selected, backed::contains) { have }
        assertEquals(mapOf(0 to RestoredBoundary(selected, 2_001_226)), boundaries(true, selected))
        check(boundaries(false, selected).isEmpty())
        check(boundaries(true, emptySet()).isEmpty())
        check(boundaries(true, setOf(0, 1)).isEmpty())
        val mixed = listOf(file(0, 0, 12), file(1, 12, 2), file(2, 14, 7), file(3, 21, 3, true))
        val active = setOf(0, 2)
        val shared = restoredFileBoundaries(mixed, 8, active, active::contains) { true }
        assertEquals(mapOf(1 to RestoredBoundary(active, 6)), shared)
    }

    fun pausedSnapshotUsesOnlyAvailableBytesAtVerifiedBoundaries() {
        val dir = Files.createTempDirectory("paused-payload").toFile()
        try {
            // Both priorities were IGNORE at pause. Video starts in piece 0 and ends in piece 2.
            val video = file(1, 6, 13)
            val files = listOf(file(0, 0, 6), video, file(2, 19, 5))
            val payload = dir.resolve(video.layout.relativePath)
            val selected = setOf(1)
            fun boundaries(vararg have: Int) = restoredFileBoundaries(
                files, 8, selected, backed = { false },
                payloadLength = { boundaryPayloadLength(dir, it) },
                verified = { it in have },
            )

            check(boundaries(0, 2).isEmpty())
            payload.writeBytes(ByteArray(1))
            check(boundaries(0, 2).isEmpty())
            payload.writeBytes(ByteArray(2))
            assertEquals(mapOf(0 to RestoredBoundary(selected, 6)), boundaries(0, 2))
            payload.writeBytes(ByteArray(13))
            assertEquals(mapOf(2 to RestoredBoundary(selected, 8)), boundaries(2))
            check(boundaries(1).isEmpty())
        } finally {
            dir.deleteRecursively()
        }
    }

    fun pausedSnapshotProbesOnlySelectedFilesSharingVerifiedPieces() {
        val files = listOf(file(0, 0, 2), file(1, 2, 6), file(2, 8, 8), file(3, 16, 3), file(4, 19, 5))
        val probes = mutableListOf<Int>()
        val shared = restoredFileBoundaries(
            files, 8, setOf(1, 2, 3), backed = { false },
            payloadLength = { layout ->
                probes.add(layout.fileIndex)
                layout.sizeBytes
            },
            verified = { it != 2 },
        )
        assertEquals(listOf(1), probes)
        assertEquals(mapOf(0 to RestoredBoundary(setOf(1), 2)), shared)
    }

    fun pausedPlaybackPinsSubtitlesWithoutChangingTheirStorage() {
        val files = listOf(
            NativeFile(TorrentFileLayout(0, "film.zh-CN.SRT", 2, false), 0),
            file(1, 2, 17),
            NativeFile(TorrentFileLayout(2, "film.zh-TW.ass", 5, false), 19),
        )
        val selected = setOf(0, 1, 2)
        fun storage(backed: Set<Int>, have: Set<Int>): Set<Int> {
            val boundaries = restoredFileBoundaries(
                files, 8, selected, backed::contains,
                payloadLength = { if (it.fileIndex == 1) it.sizeBytes else 0L },
                verified = have::contains,
            )
            return resumeStorageFiles(files, 8, selected, boundaries)
        }
        assertEquals(setOf(1), storage(emptySet(), setOf(0, 2)))
        assertEquals(setOf(0, 1), storage(setOf(0), setOf(0, 2)))
        assertEquals(setOf(1, 2), storage(emptySet(), setOf(0)))
        assertEquals(setOf(0, 1, 2), selected)
    }

    fun resumingSkipsOnlyThePinnedSubtitleWithIncompletePartData() {
        val files = listOf(
            NativeFile(TorrentFileLayout(0, "film.zh-CN.srt", 2, false), 0),
            file(1, 2, 17),
            NativeFile(TorrentFileLayout(2, "film.zh-TW.ass", 5, false), 19),
        )
        val selected = setOf(0, 1, 2)
        val restored = restoredFileBoundaries(
            files, 8, selected, backed = { false },
            payloadLength = { if (it.fileIndex == 1) it.sizeBytes else 0L }, verified = { true },
        )
        val storage = resumeStorageFiles(files, 8, selected, restored)
        val dir = Files.createTempDirectory("resume-pinned").toFile()
        try {
            val parts = dir.resolve(".fixture.parts")
            fun resume(lastSlot: Int, length: Long): FilePrioritySelection {
                RandomAccessFile(parts, "rw").use {
                    for (value in listOf(3, 8, 0, -1, lastSlot)) it.writeInt(value)
                    it.setLength(length)
                }
                val unavailable = unavailableRestoredSubtitles(selected, storage) { index ->
                    check(index != 1)
                    val piece = PieceLocation.map(files[index].offset, 0, 8).index
                    restoredPartSlotsAvailable(parts, 3, 8, piece..piece, restored)
                }
                val paused = FilePrioritySelection(selected, setOf(1), false, null, unavailable)
                assertEquals(setOf(1), paused.storage)
                check(paused.wanted.isEmpty())
                return FilePrioritySelection(selected, emptySet(), true, null, unavailable)
            }
            val complete = resume(1, 1040)
            assertEquals(selected, complete.storage)
            for (damaged in listOf(resume(1, 1039), resume(-1, 1040))) {
                assertEquals(setOf(0, 1), damaged.storage)
                assertEquals(damaged.storage, damaged.wanted)
                assertEquals(FilePrioritySelection.Change.FILES_AND_PIECES, damaged.changeFrom(complete))
            }
            assertEquals(setOf(0, 1, 2), selected)
        } finally {
            dir.deleteRecursively()
        }
    }

    fun resumeStillChecksStandaloneAndPartiallyBackedFiles() {
        val files = listOf(
            file(0, 0, 6),
            NativeFile(TorrentFileLayout(1, "film.vtt", 4, false), 6),
            file(2, 10, 6),
        )
        val selected = setOf(0, 1, 2)
        val first = RestoredBoundary(setOf(0), 8)
        val last = RestoredBoundary(setOf(2), 2)
        fun storage(vararg entries: Pair<Int, RestoredBoundary>) =
            resumeStorageFiles(files, 8, selected, mapOf(*entries))
        assertEquals(setOf(0, 2), storage(0 to first, 1 to last))
        assertEquals(selected, storage(0 to first))
        assertEquals(selected, storage(0 to first.copy(backedFiles = setOf(1)), 1 to last))
        assertEquals(selected, storage())
    }

    fun restoredSlotsIncludeAllIgnoredRangesButNotPadding() {
        val files = listOf(
            file(0, 0, 1), file(1, 1, 2), file(2, 3, 8), file(3, 11, 1), file(4, 12, 2), file(5, 14, 2, true),
        )
        val selected = setOf(0, 3)
        val boundaries = restoredFileBoundaries(files, 8, selected, selected::contains) { true }
        assertEquals(mapOf(0 to RestoredBoundary(setOf(0), 8), 1 to RestoredBoundary(setOf(3), 6)), boundaries)
    }

    fun restoredSubtitleChecksOnlyPersistedSharedSlots() {
        val dir = Files.createTempDirectory("subtitle-index").toFile()
        try {
            val parts = dir.resolve(".fixture.parts")
            fun write(vararg values: Int) {
                DataOutputStream(parts.outputStream()).use { out -> values.forEach(out::writeInt) }
                if (values.size == 6) RandomAccessFile(parts, "rw").use { it.setLength(1024L + 3 * 2_097_152) }
            }
            fun available(vararg restored: Int) =
                restoredPartSlotsAvailable(parts, 4, 2_097_152, 1..2, restored.associateWith {
                    RestoredBoundary(setOf(0), 2_001_226)
                })

            check(available() && available(0, 3)) // A live download need not have flushed yet.
            check(!available(1))
            write(0, 0, 0, 0, 0, 0)
            check(!available(1))
            write(4, 2_097_152, -1, 0, -1, 1)
            check(available(1, 3) && !available(1, 2))
            write(4, 2_097_152, -1, 0)
            check(!available(2))
            write(4, 2_097_152, -1, 0, 4, 1)
            check(!available(2))
            write(4, 1_048_576, -1, 0, 2, 1)
            check(!available(1))
            write(4, 2_097_152, -1, 0, 2, 1)
            check(available(1, 2))
        } finally {
            dir.deleteRecursively()
        }
    }

    fun restoredSubtitleRequiresItsLastByteAtTheMappedSlot() {
        val dir = Files.createTempDirectory("subtitle-truncated").toFile()
        try {
            val parts = dir.resolve(".fixture.parts")
            val length = 2_097_152
            val restored = mapOf(0 to RestoredBoundary(setOf(1), 2_001_226))
            // 254 entries fit exactly in a 1 KiB header. The next entry needs a second KiB.
            for ((count, slot, header) in listOf(Triple(4, 0, 1024), Triple(254, 2, 1024), Triple(255, 2, 2048))) {
                val end = header + slot.toLong() * length + 2_001_226
                RandomAccessFile(parts, "rw").use {
                    it.writeInt(count)
                    it.writeInt(length)
                    it.writeInt(slot)
                    repeat(count - 1) { _ -> it.writeInt(-1) }
                    it.setLength(end - 1)
                }
                check(!restoredPartSlotsAvailable(parts, count, length, 0..0, restored))
                RandomAccessFile(parts, "rw").use { it.setLength(end) }
                check(restoredPartSlotsAvailable(parts, count, length, 0..0, restored))
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    fun readOnlyTargetBytesAndRejectTruncation() {
        val dir = Files.createTempDirectory("shared-piece").toFile()
        try {
            val file = file(1, 6, 5)
            val payload = dir.resolve(file.layout.relativePath)
            payload.writeBytes(byteArrayOf(10, 11, 12, 13, 14))
            val first = ByteArray(8) { -1 }
            readFileBoundary(dir, file, 0, first)
            check(first.contentEquals(byteArrayOf(-1, -1, -1, -1, -1, -1, 10, 11)))
            val last = ByteArray(8) { -1 }
            readFileBoundary(dir, file, 8, last)
            check(last.contentEquals(byteArrayOf(12, 13, 14, -1, -1, -1, -1, -1)))
            payload.writeBytes(byteArrayOf(10, 11, 12))
            check(runCatching { readFileBoundary(dir, file, 8, last) }.exceptionOrNull() is EOFException)
        } finally {
            dir.deleteRecursively()
        }
    }

    fun partialBuffersCannotSatisfyAnotherFileOrCaptureNativeAlerts() {
        val pool = PiecePool()
        val key = PieceKey("fixture", 1, 3)
        val native = NativeReadKey(1, 3)
        val full = checkNotNull(pool.reserve(key, native, 32, PieceUse.PLAYBACK))
        val partial = checkNotNull(pool.reserve(key.copy(boundaryFile = 0), native, 32, PieceUse.PLAYBACK))
        check(full.bytes !== partial.bytes && pool.slots[key.copy(boundaryFile = 1)] == null)
        check(pool.takeAlertTarget(native) === full.bytes)
        check(pool.takeAlertTarget(native) == null)
    }

    fun interleavedNativeErrorsAreRateLimitedIndependently() {
        val log = NativeErrorLog()
        repeat(123) {
            check(log.allow("FILE_ERROR", "PARTFILE_READ", "first", it.toLong()) == (it == 0))
            check(log.allow("TORRENT_ERROR", "2", null, it.toLong()) == (it == 0))
        }
        check(log.allow("FILE_ERROR", "PARTFILE_READ", "second", 200))
        check(log.allow("FILE_ERROR", "FILE_READ", "second", 201))
        check(log.allow("TORRENT_ERROR", "2", null, 5_000))
    }
}
