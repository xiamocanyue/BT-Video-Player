package com.btplayer.app.engine.preview

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import com.btplayer.app.engine.bt.PieceReader
import com.btplayer.app.engine.bt.PieceUse
import com.btplayer.app.engine.bt.TorrentReadRef
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull

internal object PosterCover {
    fun fromPreview(directory: File?): Bitmap? {
        val frames = directory?.let(PreviewFrameCache::read)?.frames.orEmpty()
        for (frame in frames) {
            val bitmap = frame.imageUri.path?.let { BitmapFactory.decodeFile(it) } ?: continue
            if (hasPicture(bitmap)) return bitmap
            bitmap.recycle()
        }
        return null
    }

    /**
     * Reads at or after [tailFrom] (the verified tail run) are also served. A read in the unverified gap sets
     * [onExceededPrefix] so the caller stops retrying on prefix growth alone.
     */
    fun fromVerifiedPrefix(
        reader: PieceReader, ref: TorrentReadRef, prefix: Long,
        tailFrom: Long = Long.MAX_VALUE, onExceededPrefix: () -> Unit = {},
    ): Bitmap? {
        if (prefix <= 0) return null
        val source = object : PreviewDataSource() {
            private var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
            override fun setReadDeadline(deadlineNs: Long) { deadline = deadlineNs }
            override fun getSize() = ref.sizeBytes
            override fun close() = Unit

            override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
                if (!ref.lifetime.isActive || position < 0) throw IOException("Cover source closed")
                if (position >= ref.sizeBytes) return -1
                if (size == 0) return 0
                val inTail = position >= tailFrom
                if (position >= prefix && !inTail) {
                    onExceededPrefix()
                    throw IOException("Cover sample exceeds the verified prefix")
                }
                val remainingMs = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())
                return runBlocking {
                    withTimeoutOrNull(remainingMs.coerceAtMost(2_000L)) {
                        reader.withPiece(ref, position, minOf(size.toLong(), (if (inTail) ref.sizeBytes else prefix) - position), PieceUse.VERIFIED_ONLY) {
                            it.copyInto(buffer, offset)
                        }
                    } ?: throw IOException("Verified cover read timed out")
                }
            }
        }
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(source)
            val durationUs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                ?.toLongOrNull()?.takeIf { it in 1..Long.MAX_VALUE / 1000 }?.times(1000) ?: return null
            val prefixDuration = (durationUs * (prefix.toDouble() / ref.sizeBytes)).toLong()
            for (time in listOf(0L, prefixDuration / 4, prefixDuration / 2, prefixDuration / 4 * 3).distinct()) {
                val bitmap = retriever.getScaledFrameAtTime(time, MediaMetadataRetriever.OPTION_PREVIOUS_SYNC, 384, 216)
                    ?: continue
                if (hasPicture(bitmap)) return bitmap
                bitmap.recycle()
            }
            return null
        } finally {
            retriever.release()
        }
    }

    fun save(directory: File, suffix: String, write: (File) -> Unit): File {
        Files.createDirectories(directory.toPath())
        val temporary = Files.createTempFile(directory.toPath(), "poster-", ".tmp").toFile()
        try {
            write(temporary)
            return Files.move(temporary.toPath(), File(directory, "poster.$suffix").toPath(),
                StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING).toFile()
        } finally {
            temporary.delete()
        }
    }

    private fun hasPicture(bitmap: Bitmap): Boolean = coverLuminanceHasPicture(IntArray(256) {
        val pixel = bitmap.getPixel((it % 16) * bitmap.width / 16, (it / 16) * bitmap.height / 16)
        (54 * (pixel shr 16 and 255) + 183 * (pixel shr 8 and 255) + 19 * (pixel and 255)) / 256
    })
}

internal fun coverLuminanceHasPicture(samples: IntArray): Boolean {
    if (samples.isEmpty()) return false
    val average = samples.average()
    return average >= 12 && samples.sumOf {
        val difference = it - average
        difference * difference
    } / samples.size >= 64
}
