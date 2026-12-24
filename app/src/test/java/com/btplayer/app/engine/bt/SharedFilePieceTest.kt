package com.btplayer.app.engine.bt

import com.btplayer.app.core.model.TorrentFileLayout
import com.btplayer.app.engine.assertEquals
import java.io.DataOutputStream
import java.io.EOFException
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
        assertEquals(mapOf(0 to selected), boundaries(true, selected))
        check(boundaries(false, selected).isEmpty())
        check(boundaries(true, emptySet()).isEmpty())
        check(boundaries(true, setOf(0, 1)).isEmpty())
        val mixed = listOf(file(0, 0, 12), file(1, 12, 2), file(2, 14, 7), file(3, 21, 3, true))
        val active = setOf(0, 2)
        assertEquals(mapOf(1 to active), restoredFileBoundaries(mixed, 8, active, active::contains) { true })
    }

    fun restoredSubtitleChecksOnlyPersistedSharedSlots() {
        val dir = Files.createTempDirectory("subtitle-index").toFile()
        try {
            val parts = dir.resolve(".fixture.parts")
            fun write(vararg values: Int) {
                DataOutputStream(parts.outputStream()).use { out -> values.forEach(out::writeInt) }
            }
            fun available(vararg restored: Int) =
                restoredPartSlotsAvailable(parts, 4, 2_097_152, 1..2, restored.toSet())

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
