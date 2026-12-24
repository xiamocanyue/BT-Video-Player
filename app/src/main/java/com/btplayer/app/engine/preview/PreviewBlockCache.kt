package com.btplayer.app.engine.preview

import java.io.IOException

/** Decoder reads are serialized by the data source. Fill only the requested piece's part of a block. */
internal class PreviewBlockCache(
    private val sizeBytes: Long,
    private val pieceLength: Long,
    private val fileOffsetInPiece: Long,
) {
    private class Block(val bytes: ByteArray) {
        val loaded = mutableSetOf<Int>()
    }

    private val blocks = LinkedHashMap<Long, Block>(16, 0.75f, true)

    init {
        require(sizeBytes > 0 && pieceLength > 0 && fileOffsetInPiece in 0 until pieceLength)
    }

    fun read(
        position: Long, destination: ByteArray, offset: Int, size: Int,
        load: (position: Long, count: Int, destination: ByteArray, offset: Int) -> Int,
    ): Int {
        require(position >= 0)
        if (position >= sizeBytes) return -1
        if (size == 0) return 0
        val blockStart = position / BLOCK_BYTES * BLOCK_BYTES
        val blockSize = minOf(BLOCK_BYTES.toLong(), sizeBytes - blockStart).toInt()
        val inPiece = (position % pieceLength + fileOffsetInPiece) % pieceLength
        val segmentStart = maxOf(blockStart, position - inPiece)
        val startInBlock = (segmentStart - blockStart).toInt()
        val inBlock = (position - blockStart).toInt()
        val segmentEnd = minOf(blockSize.toLong(), inBlock + (pieceLength - inPiece)).toInt()
        val block = blocks.getOrPut(blockStart) {
            val evicted = if (blocks.size == MAX_BLOCKS) blocks.remove(blocks.keys.first()) else null
            // Reads are serialized. Reuse the storage, but no segment is valid at its new offset yet.
            // A short file-tail buffer may be too small for the next full block.
            if (evicted != null && evicted.bytes.size >= blockSize) {
                evicted.loaded.clear()
                evicted
            } else {
                Block(ByteArray(blockSize))
            }
        }
        if (startInBlock !in block.loaded) {
            val length = segmentEnd - startInBlock
            if (load(segmentStart, length, block.bytes, startInBlock) != length) {
                throw IOException("Incomplete preview cache segment")
            }
            block.loaded.add(startInBlock)
        }
        val copied = minOf(size, segmentEnd - inBlock)
        block.bytes.copyInto(destination, offset, inBlock, inBlock + copied)
        return copied
    }

    private companion object {
        const val BLOCK_BYTES = 1024 * 1024
        const val MAX_BLOCKS = 12
    }
}
