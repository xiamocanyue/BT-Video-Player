package com.btplayer.app.engine.player

import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.ZipEntry
import okio.Buffer

internal class IncompleteSubtitleZip(cause: IOException? = null) :
    IOException("字幕 ZIP 不完整或已损坏，请重新获取完整文件", cause)

// ZipInputStream can finish successfully between episodes. Capture read-ahead as well as
// the remaining directory bytes, even for document providers that cannot seek or reset.
internal class SubtitleZipInput(input: InputStream, private val limit: Int) : FilterInputStream(input) {
    private val tail = Buffer()
    private var total = 0

    override fun read(): Int {
        val result = super.read()
        if (result >= 0) {
            tail.writeByte(result)
            account(1)
        }
        return result
    }

    override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
        val result = super.read(bytes, offset, minOf(length, limit - total + 1))
        if (result > 0) {
            tail.write(bytes, offset, result)
            account(result)
        }
        return result
    }

    private fun account(count: Int) {
        total += count
        if (total > limit) throw IOException("Subtitle archive exceeds size limit")
        val excess = tail.size - (ZipEntry.ENDHDR + 0xffff)
        if (excess > 0) tail.skip(excess)
    }

    fun checkEnd(entries: Int) {
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        while (read(buffer, 0, buffer.size) != -1) Unit
        val bytes = tail.readByteArray()
        if (!hasZipEnd(bytes, total - bytes.size, entries)) throw IncompleteSubtitleZip()
    }
}

// Downloads supply the whole file. With a rolling tail the directory may precede the buffer.
internal fun hasZipEnd(bytes: ByteArray, offset: Int = 0, entries: Int? = null): Boolean {
    val data = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
    val last = bytes.size - ZipEntry.ENDHDR
    for (end in last downTo maxOf(0, last - 0xffff)) {
        if (data.getInt(end).toLong() != ZipEntry.ENDSIG) continue
        val commentSize = data.getShort(end + ZipEntry.ENDCOM).toInt() and 0xffff
        if (commentSize != last - end) continue
        val count = data.getShort(end + ZipEntry.ENDTOT).toInt() and 0xffff
        if (entries != null && entries != count) continue
        val absoluteEnd = offset + end
        val directory = data.getInt(end + ZipEntry.ENDOFF)
        val size = data.getInt(end + ZipEntry.ENDSIZ)
        if (directory in ZipEntry.LOCHDR..(absoluteEnd - ZipEntry.CENHDR) &&
            size in ZipEntry.CENHDR..(absoluteEnd - directory) &&
            (directory < offset || data.getInt(directory - offset).toLong() == ZipEntry.CENSIG)
        ) return true
    }
    return false
}
