package com.btplayer.app.engine.preview

import android.graphics.Bitmap
import android.media.MediaCodecInfo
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

internal class UnsupportedPreviewFormat(message: String) : IOException(message)

interface PreviewBackend : AutoCloseable {
    fun open(source: PreviewDataSource)
    fun open(file: File)
    val durationUs: Long?
    fun frameAt(positionUs: Long): DecodedPreviewFrame?
    override fun close()
}

class PlatformPreviewBackend : PreviewBackend {
    private var extractor: MediaExtractor? = null
    private lateinit var extractorSource: (MediaExtractor) -> Unit
    private lateinit var videoFormat: MediaFormat
    private val retriever = MediaMetadataRetriever()
    private var width = 480
    private var height = 270
    private var probeFailure: Exception? = null
    override var durationUs: Long? = null
        private set

    override fun open(source: PreviewDataSource) {
        // Android may close a decoder's data source on release. The preview job owns the shared range input.
        val input = object : MediaDataSource() {
            override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int) =
                source.readAt(position, buffer, offset, size)
            override fun getSize() = source.size
            override fun close() = Unit
        }
        open(
            setRetrieverSource = { retriever.setDataSource(input) },
            setExtractorSource = { it.setDataSource(input) },
        )
    }

    override fun open(file: File) = open(
        setRetrieverSource = { retriever.setDataSource(file.absolutePath) },
        setExtractorSource = { it.setDataSource(file.absolutePath) },
    )

    private fun open(setRetrieverSource: () -> Unit, setExtractorSource: (MediaExtractor) -> Unit) {
        setRetrieverSource()
        extractorSource = setExtractorSource
        durationUs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
            ?.toLongOrNull()?.takeIf { it in 1..(Long.MAX_VALUE / 1000) }?.times(1000)
        if (durationUs == null) {
            videoExtractor()
            if (videoFormat.containsKey(MediaFormat.KEY_DURATION)) {
                durationUs = videoFormat.getLong(MediaFormat.KEY_DURATION).takeIf { it > 0 }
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

    private fun videoExtractor(): MediaExtractor {
        extractor?.let { return it }
        // A failed probe (no usable video track, unreadable header) is a property of this source: remember it instead of re-probing per frame.
        probeFailure?.let { throw it }
        val probe = MediaExtractor()
        try {
            extractorSource(probe)
            val track = (0 until probe.trackCount).firstOrNull { index ->
                probe.getTrackFormat(index).getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true
            } ?: throw UnsupportedPreviewFormat(NO_VIDEO_TRACK)
            videoFormat = probe.getTrackFormat(track)
            probe.selectTrack(track)
            extractor = probe
            return probe
        } catch (error: Exception) {
            probe.release()
            probeFailure = error
            throw error
        }
    }

    override fun frameAt(positionUs: Long): DecodedPreviewFrame? {
        val probe = videoExtractor()
        probe.seekTo(positionUs, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
        val pts = probe.sampleTime.takeIf { it >= 0 } ?: return null
        val bitmap = retriever.getScaledFrameAtTime(pts, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, width, height)
        if (bitmap == null) {
            if (videoFormat.getString(MediaFormat.KEY_MIME) == MediaFormat.MIMETYPE_VIDEO_HEVC &&
                videoFormat.containsKey(MediaFormat.KEY_PROFILE) &&
                videoFormat.getInteger(MediaFormat.KEY_PROFILE) in HEVC_10_BIT_PROFILES
            ) throw UnsupportedPreviewFormat("The system retriever could not decode a 10-bit HEVC frame")
            return null
        }
        return DecodedPreviewFrame(pts, bitmap)
    }

    override fun close() {
        try { retriever.release() } finally { extractor?.release() }
    }

    private companion object {
        const val NO_VIDEO_TRACK = "No video track recognized by the system extractor"
        val HEVC_10_BIT_PROFILES = setOf(
            MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10,
            MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10,
            MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10Plus,
        )
    }
}
