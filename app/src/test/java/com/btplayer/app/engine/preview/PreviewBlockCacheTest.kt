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

    fun reusesEvictedBuffersWithoutCarryingOverLoadedSegments() {
        val cache = PreviewBlockCache(32L * MIB, MIB / 2L, 17)
        val buffers = mutableSetOf<ByteArray>()
        val out = ByteArray(2)
        var loads = 0
        repeat(32) { index ->
            val block = index.toLong() * MIB
            for (offset in listOf(0, MIB / 2, 0)) {
                val expected = (index * 2 + if (offset == 0) 0 else 1).toByte()
                val count = cache.read(block + offset, out, 0, out.size) { _, length, bytes, start ->
                    buffers.add(bytes)
                    loads++
                    bytes.fill(expected, start, start + length)
                    length
                }
                assertEquals(2, count)
                check(out.all { it == expected })
            }
        }
        assertEquals(64, loads)
        assertEquals(12, buffers.size)
    }

    fun recycledBlockRetriesIncompleteReadsAndClipsTheFileTail() {
        val end = 12L * MIB
        val cache = PreviewBlockCache(end + 3, MIB.toLong(), 0)
        val out = ByteArray(4)
        var first: ByteArray? = null
        repeat(12) { index ->
            cache.read(index.toLong() * MIB, out, 0, 1) { _, length, bytes, _ ->
                if (index == 0) first = bytes
                bytes.fill(9)
                length
            }
        }
        out.fill(0)
        assertThrows<IOException> {
            cache.read(end, out, 0, 4) { _, length, bytes, _ ->
                check(bytes === first)
                assertEquals(3, length)
                bytes[0] = 5
                1
            }
        }
        check(out.all { it == 0.toByte() })
        assertEquals(3, cache.read(end, out, 0, 4) { _, length, bytes, start ->
            bytes.fill(7, start, start + length)
            length
        })
        check(out.contentEquals(byteArrayOf(7, 7, 7, 0)))
    }

    fun shortTailBufferCannotBackAnEvictedFullBlock() {
        val cache = PreviewBlockCache(12L * MIB + 3, MIB.toLong(), 0)
        val out = ByteArray(1)
        fun read(at: Long) = cache.read(at, out, 0, 1) { _, count, bytes, offset ->
            bytes.fill(4, offset, offset + count)
            count
        }
        read(12L * MIB)
        repeat(11) { read(it.toLong() * MIB) }
        assertEquals(1, read(12L * MIB - 1))
        assertEquals(4.toByte(), out[0])
    }

    private companion object { const val MIB = 1024 * 1024 }
}
