package com.btplayer.app.engine.bt

import com.btplayer.app.engine.assertEquals

class PiecePoolTest {
    private val pool = PiecePool()

    fun recyclesOnlyEvictedMatchingIdleBuffer() {
        val first = complete(0)
        val busy = reserve(1, MIB)
        val next = reserve(2, MIB)
        check(first.bytes === next.bytes && busy.bytes !== next.bytes)
        check(next.actualSize == null && key(0) !in pool.slots)
        check(pool.takeAlertTarget(first.readKey) == null)
        check(pool.takeAlertTarget(next.readKey) === next.bytes)
    }

    fun reusesMostRecentlyReleasedPiece() {
        val recent = complete(0)
        complete(1)
        // Serving piece 0 again returns the same buffer, with no new native alert target.
        check(recent === pool.slots[key(0)])
        check(pool.takeAlertTarget(recent.readKey) == null)
        pool.retainIdle(key(0), recent)
        complete(2)
        assertEquals(setOf(key(0), key(2)), pool.slots.keys)
        check(recent === pool.slots[key(0)])
    }

    fun evictsOnlyWhenNewBufferFitsWithinByteLimit() {
        val reading = reserve(0, 16 * MIB)
        complete(1, 16 * MIB)
        check(pool.reserve(key(2), nativeKey(2), 24 * MIB, PieceUse.PLAYBACK) == null)
        assertEquals(setOf(key(0), key(1)), pool.slots.keys)
        val replacement = reserve(2, MIB)
        check(reading === pool.slots[key(0)])
        check(replacement === pool.slots[key(2)])
        check(key(1) !in pool.slots)
    }

    fun idlePreviewSlotDoesNotBlockAnotherPreviewAndFailedReadsAreDiscarded() {
        val failed = requireNotNull(pool.reserve(key(0), nativeKey(0), MIB, PieceUse.PREVIEW))
        check(!pool.canAttachPreview(key(1)))
        pool.takeAlertTarget(failed.readKey)
        failed.actualSize = 0
        pool.retainIdle(key(0), failed)
        check(key(0) !in pool.slots)
        val cached = requireNotNull(pool.reserve(key(1), nativeKey(1), MIB, PieceUse.PREVIEW))
        pool.takeAlertTarget(cached.readKey)
        cached.actualSize = cached.bytes.size
        pool.retainIdle(key(1), cached)
        check(cached === pool.slots[key(1)])
        requireNotNull(pool.reserve(key(2), nativeKey(2), MIB, PieceUse.PREVIEW))
    }

    private fun complete(piece: Int, size: Int = MIB): PiecePool.Slot = reserve(piece, size).also {
        check(it.bytes === pool.takeAlertTarget(it.readKey))
        it.actualSize = size
        pool.retainIdle(key(piece), it)
    }

    private fun reserve(piece: Int, size: Int) =
        requireNotNull(pool.reserve(key(piece), nativeKey(piece), size, PieceUse.PLAYBACK))

    private fun key(index: Int) = PieceKey("torrent", 1, index)
    private fun nativeKey(index: Int) = NativeReadKey(1, index)

    private companion object { const val MIB = 1024 * 1024 }
}
