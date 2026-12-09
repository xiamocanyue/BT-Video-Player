package com.btplayer.app.engine.preview

import com.btplayer.app.engine.assertEquals
import com.btplayer.app.engine.assertThrows
import java.io.IOException

class PreviewBlockCacheTest {
    fun alignsReadsAndServesNearbyDecoderReadsFromCache() {
        val cache = PreviewBlockCache(3L * MIB, 2L * MIB, 0)
        val loads = mutableListOf<Pair<Long, Int>>()
        val output = ByteArray(8)
        fun load(at: Long, count: Int, bytes: ByteArray, offset: Int): Int {
            loads.add(at to count)
            bytes.fill(7, offset, offset + count)
            return count
        }
        assertEquals(8, cache.read(MIB + 51L, output, 0, output.size, ::load))
        assertEquals(8, cache.read(MIB + 100L, output, 0, output.size, ::load))
        assertEquals(listOf(MIB.toLong() to MIB), loads)
        assertEquals(7, output.last().toInt())
    }

    fun honorsTorrentPieceBoundariesAndFileTail() {
        val cache = PreviewBlockCache(10, 8, 3)
        val loads = mutableListOf<Pair<Long, Int>>()
        val output = ByteArray(8)
        fun load(at: Long, count: Int, bytes: ByteArray, offset: Int): Int {
            loads.add(at to count)
            repeat(count) { bytes[offset + it] = (at + it).toByte() }
            return count
        }
        assertEquals(2, cache.read(3, output, 1, 7, ::load))
        assertEquals(listOf<Byte>(3, 4), output.slice(1..2))
        assertEquals(4, cache.read(6, output, 0, 8, ::load))
        assertEquals(listOf(0L to 5, 5L to 5), loads)
        assertEquals(-1, cache.read(10, output, 0, 8, ::load))
    }

    fun evictsLeastRecentlyUsedBlockAndRetriesIncompleteLoads() {
        val cache = PreviewBlockCache(13L * MIB, MIB.toLong(), 0)
        val output = ByteArray(1)
        val loads = mutableListOf<Long>()
        fun read(block: Int) = cache.read(block.toLong() * MIB, output, 0, 1) { at, count, _, _ ->
            loads.add(at / MIB)
            count
        }
        repeat(12) { read(it) }
        read(0)
        read(12)
        read(0)
        read(1)
        assertEquals((0L..12L).toList() + 1L, loads)
        assertThrows<IOException> { cache.read(2L * MIB, output, 0, 1) { _, _, _, _ -> 0 } }
        assertEquals(1, read(2))
    }

    private companion object { const val MIB = 1024 * 1024 }
}
