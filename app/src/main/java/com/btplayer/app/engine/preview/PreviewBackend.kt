package com.btplayer.app.engine.preview

import android.graphics.Bitmap
import android.media.MediaDataSource
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import java.io.File
import java.io.IOException
import kotlin.math.roundToInt

/** Seekable, deadline-bounded input shared by platform decoders and a future FFmpeg AVIO adapter. */
abstract class PreviewDataSource : MediaDataSource() {
    abstract fun setReadDeadline(deadlineNs: Long)
}

class DecodedPreviewFrame(val presentationTimeUs: Long, val bitmap: Bitmap)

interface PreviewBackend : AutoCloseable {
    fun open(source: PreviewDataSource)
    fun open(file: File)
    val durationUs: Long?
    fun frameAt(positionUs: Long): DecodedPreviewFrame?
    override fun close()
}

class PlatformPreviewBackend : PreviewBackend {
    private var extractor: MediaExtractor? = null
    private val retriever = MediaMetadataRetriever()
    private var width = 480
    private var height = 270
    override var durationUs: Long? = null
        private set

    override fun open(source: PreviewDataSource) = open(
        setRetrieverSource = { retriever.setDataSource(source) },
        setExtractorSource = { it.setDataSource(source) },
    )

    override fun open(file: File) = open(
        setRetrieverSource = { retriever.setDataSource(file.absolutePath) },
        setExtractorSource = { it.setDataSource(file.absolutePath) },
    )

    private fun open(setRetrieverSource: () -> Unit, setExtractorSource: (MediaExtractor) -> Unit) {
        setRetrieverSource()
        durationUs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
            ?.toLongOrNull()?.takeIf { it in 1..(Long.MAX_VALUE / 1000) }?.times(1000)
        if (durationUs == null) {
            val probe = MediaExtractor().also { extractor = it }
            setExtractorSource(probe)
            val track = (0 until probe.trackCount).firstOrNull { index ->
                probe.getTrackFormat(index).getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true
            } ?: throw IOException("No video track")
            val format = probe.getTrackFormat(track)
            probe.selectTrack(track)
            if (format.containsKey(MediaFormat.KEY_DURATION)) {
                durationUs = format.getLong(MediaFormat.KEY_DURATION).takeIf { it > 0 }
            }
        }
        val originalWidth = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 480
        val originalHeight = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 270
        if (originalWidth > 0 && originalHeight > 0) {
            val ratio = minOf(1.0, 512.0 / maxOf(originalWidth, originalHeight))
            width = (originalWidth * ratio).roundToInt().coerceAtLeast(1)
            height = (originalHeight * ratio).roundToInt().coerceAtLeast(1)
        }
    }

    override fun frameAt(positionUs: Long): DecodedPreviewFrame? {
        // The retriever exposes only the requested position. The engine also deduplicates bitmap contents.
        val pts = extractor?.let {
            it.seekTo(positionUs, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
            it.sampleTime.takeIf { time -> time >= 0 } ?: return null
        } ?: positionUs
        val bitmap = retriever.getScaledFrameAtTime(pts, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, width, height)
            ?: return null
        return DecodedPreviewFrame(pts, bitmap)
    }

    override fun close() {
        try { retriever.release() } finally { extractor?.release() }
    }
}
