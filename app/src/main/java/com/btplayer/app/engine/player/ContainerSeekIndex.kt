package com.btplayer.app.engine.player

import java.io.IOException
import java.nio.ByteBuffer
import kotlin.math.abs

internal enum class ContainerTrackType { VIDEO, AUDIO }

internal data class TrackSampleWindow(
    val trackId: Int,
    val type: ContainerTrackType,
    val timeRangeMs: LongRange,
    val byteOffset: Long,
    val byteLength: Long,
    val isSync: Boolean,
)

internal data class TrackContiguousResult(
    val endMs: Long,
    val blockingPiece: Int?,
)

/**
 * Compact primitive-array representation of one container track.
 *
 * - [syncTimesMs] / [syncOffsets] / [syncLengths] store sync samples (keyframes for video, or sync points).
 * - [segStartMs] / [segEndMs] / [segOffsets] / [segLengths] store compact chunk/bucket byte ranges so audio
 *   tracks with hundreds of thousands of samples require only a few kilobytes and zero per-sample objects.
 */
internal class ContainerTrackIndex(
    val trackId: Int,
    val type: ContainerTrackType,
    val durationMs: Long,
    val isClusterOnly: Boolean = false,
    internal val syncTimesMs: LongArray,
    internal val syncOffsets: LongArray,
    internal val syncLengths: IntArray,
    internal val segStartMs: LongArray,
    internal val segEndMs: LongArray,
    internal val segOffsets: LongArray,
    internal val segLengths: IntArray,
) {
    val syncCount: Int get() = syncTimesMs.size
    val segmentCount: Int get() = segStartMs.size

    /** Nearest sync sample to [targetMs] (used by preview frame extraction). */
    fun nearestSync(targetMs: Long): TrackSampleWindow? {
        if (syncTimesMs.isEmpty()) return null
        val found = binarySearchLong(syncTimesMs, targetMs)
        val index = if (found >= 0) {
            found
        } else {
            val right = -found - 1
            when {
                right <= 0 -> 0
                right >= syncTimesMs.size -> syncTimesMs.lastIndex
                else -> {
                    val left = right - 1
                    val leftDiff = abs(targetMs - syncTimesMs[left])
                    val rightDiff = abs(syncTimesMs[right] - targetMs)
                    if (leftDiff <= rightDiff) left else right
                }
            }
        }
        val t = syncTimesMs[index]
        val end = if (index + 1 < syncTimesMs.size) syncTimesMs[index + 1].coerceAtLeast(t) else durationMs.coerceAtLeast(t)
        return TrackSampleWindow(
            trackId = trackId,
            type = type,
            timeRangeMs = t..end,
            byteOffset = syncOffsets[index],
            byteLength = syncLengths[index].toLong().coerceAtLeast(1L),
            isSync = true,
        )
    }

    /** Last decodable sync sample at or before [targetMs] (used by playback seek). */
    fun seekKeyframeAtOrBefore(targetMs: Long): TrackSampleWindow? {
        if (syncTimesMs.isEmpty()) return null
        val found = binarySearchLong(syncTimesMs, targetMs)
        val index = if (found >= 0) found else (-found - 2).coerceAtLeast(0)
        val t = syncTimesMs[index]
        val end = if (index + 1 < syncTimesMs.size) syncTimesMs[index + 1].coerceAtLeast(t) else durationMs.coerceAtLeast(t)
        return TrackSampleWindow(
            trackId = trackId,
            type = type,
            timeRangeMs = t..end,
            byteOffset = syncOffsets[index],
            byteLength = syncLengths[index].toLong().coerceAtLeast(1L),
            isSync = true,
        )
    }

    /**
     * Returns compact byte windows needed to decode `[startMs, endMs]`.
     * When [includeLeadingKeyframe] is true and this is a video track with sync samples,
     * the range begins at the sync sample at or before [startMs].
     */
    fun byteRangesForWindow(
        startMs: Long,
        endMs: Long,
        includeLeadingKeyframe: Boolean = false,
    ): List<TrackSampleWindow> {
        if (segStartMs.isEmpty() || endMs < startMs) return emptyList()
        val effectiveStart = if (includeLeadingKeyframe && type == ContainerTrackType.VIDEO && syncTimesMs.isNotEmpty()) {
            val kf = seekKeyframeAtOrBefore(startMs)
            minOf(startMs, kf?.timeRangeMs?.first ?: startMs)
        } else startMs

        val firstIndex = firstSegmentCovering(effectiveStart)
        if (firstIndex >= segStartMs.size) return emptyList()
        val result = ArrayList<TrackSampleWindow>()
        for (i in firstIndex until segStartMs.size) {
            val sStart = segStartMs[i]
            val sEnd = segEndMs[i]
            if (sStart > endMs) break
            if (endedBy(i, effectiveStart)) continue
            result.add(
                TrackSampleWindow(
                    trackId = trackId,
                    type = type,
                    timeRangeMs = sStart..sEnd,
                    byteOffset = segOffsets[i],
                    byteLength = segLengths[i].toLong().coerceAtLeast(1L),
                    isSync = type == ContainerTrackType.AUDIO || isClusterOnly,
                ),
            )
        }
        return result
    }

    /**
     * Walks verified pieces forward from [fromMs] across this track's segments, stopping at the first missing piece.
     * When [requireLeadingKeyframe] is true on video, missing pieces between the preceding keyframe and [fromMs]
     * truncate contiguous end immediately at [fromMs].
     */
    fun contiguousEndMs(
        fromMs: Long,
        fileOffset: Long,
        fileSize: Long,
        pieceLength: Int,
        isVerified: (Int) -> Boolean,
        requireLeadingKeyframe: Boolean = false,
    ): TrackContiguousResult {
        if (segStartMs.isEmpty() || pieceLength <= 0 || fileSize <= 0L) {
            return TrackContiguousResult(fromMs, null)
        }
        val effectiveStart = if (requireLeadingKeyframe && type == ContainerTrackType.VIDEO && syncTimesMs.isNotEmpty()) {
            val kf = seekKeyframeAtOrBefore(fromMs)
            minOf(fromMs, kf?.timeRangeMs?.first ?: fromMs)
        } else fromMs

        val firstIndex = firstSegmentCovering(effectiveStart)
        if (firstIndex >= segStartMs.size) {
            return TrackContiguousResult(maxOf(fromMs, durationMs), null)
        }

        var reachedMs = fromMs
        for (i in firstIndex until segStartMs.size) {
            if (endedBy(i, effectiveStart)) continue
            val offset = segOffsets[i]
            val len = segLengths[i].toLong().coerceAtLeast(1L)
            val clampedEnd = (offset + len - 1L).coerceIn(offset, fileSize - 1L)
            val firstPiece = ((fileOffset + offset) / pieceLength).toInt()
            val lastPiece = ((fileOffset + clampedEnd) / pieceLength).toInt()
            for (p in firstPiece..lastPiece) {
                if (!isVerified(p)) {
                    // If missing piece is before fromMs (e.g., leading keyframe), we cannot play at all from fromMs.
                    val endAtGap = if (segStartMs[i] <= fromMs) fromMs else maxOf(reachedMs, segStartMs[i])
                    return TrackContiguousResult(endAtGap, p)
                }
            }
            if (segEndMs[i] > reachedMs) reachedMs = segEndMs[i]
        }
        return TrackContiguousResult(maxOf(reachedMs, durationMs), null)
    }

    // MP4 ends are PTS + duration, MKV cluster ends are the next cue time. At that instant
    // the previous segment is over. Keep a point at its own timestamp when duration is unknown
    // (e.g. the last MKV cue) or rounds to zero milliseconds.
    private fun endedBy(index: Int, timeMs: Long): Boolean =
        segEndMs[index] < timeMs || (segEndMs[index] == timeMs && segStartMs[index] < timeMs)

    private fun firstSegmentCovering(timeMs: Long): Int {
        var low = 0
        var high = segEndMs.size
        while (low < high) {
            val mid = (low + high) ushr 1
            if (endedBy(mid, timeMs)) low = mid + 1 else high = mid
        }
        // Step back slightly in case of minor composition-time reordering near chunk boundaries.
        var idx = low
        while (idx > 0 && segStartMs[idx - 1] > timeMs) idx--
        return idx
    }

    private companion object {
        fun binarySearchLong(array: LongArray, target: Long): Int {
            var low = 0
            var high = array.size - 1
            while (low <= high) {
                val mid = (low + high) ushr 1
                val value = array[mid]
                when {
                    value < target -> low = mid + 1
                    value > target -> high = mid - 1
                    else -> return mid
                }
            }
            return -(low + 1)
        }
    }
}

internal data class ContainerMediaIndex(
    val version: Int = ContainerSeekIndex.INDEX_VERSION,
    val container: IndexedContainer,
    val durationMs: Long,
    val videoTracks: List<ContainerTrackIndex>,
    val audioTracks: List<ContainerTrackIndex>,
    val exact: Boolean,
) {
    val primaryVideo: ContainerTrackIndex? get() = videoTracks.firstOrNull()

    fun audioTrack(trackId: Int? = null, ordinal: Int = 0): ContainerTrackIndex? =
        trackId?.let { id -> audioTracks.firstOrNull { it.trackId == id } }
            ?: audioTracks.getOrNull(ordinal)
            ?: audioTracks.firstOrNull()

    fun videoKeyframes(maxPoints: Int = ContainerSeekIndex.MAX_POINTS): List<ByteTimePoint> {
        val video = primaryVideo ?: return emptyList()
        val total = video.syncCount
        if (total == 0) return emptyList()
        val points = ArrayList<ByteTimePoint>(minOf(total, maxPoints))
        if (total <= maxPoints) {
            for (i in 0 until total) points.add(ByteTimePoint(video.syncOffsets[i], video.syncTimesMs[i]))
            return points
        }
        val stride = (total + maxPoints - 2) / (maxPoints - 1)
        for (i in 0 until total step stride) {
            points.add(ByteTimePoint(video.syncOffsets[i], video.syncTimesMs[i]))
        }
        val lastOffset = video.syncOffsets[total - 1]
        val lastTime = video.syncTimesMs[total - 1]
        if (points.last().offset != lastOffset || points.last().timeMs != lastTime) {
            if (points.size >= maxPoints) points[points.lastIndex] = ByteTimePoint(lastOffset, lastTime)
            else points.add(ByteTimePoint(lastOffset, lastTime))
        }
        return points
    }
}

/** Reads only bounded container metadata. The caller can deny access to any unverified byte. */
internal class ContainerSeekIndex(
    private val size: Long,
    private val read: suspend (offset: Long, count: Int) -> ByteArray,
) {
    suspend fun load(extension: String): List<ByteTimePoint> =
        loadMedia(extension)?.videoKeyframes(MAX_POINTS).orEmpty()

    /** Full track-level container index (video + audio) for preview planning, dual-track prefetch, and playable duration. */
    suspend fun loadMedia(extension: String): ContainerMediaIndex? = when (extension.lowercase()) {
        "mp4", "m4v", "mov" -> mp4Media()
        "mkv", "webm" -> matroskaMedia()
        else -> null
    }

    /** Locate the index without reading its payload or decoding keyframe tables. */
    suspend fun locate(container: IndexedContainer): LongRange? = when (container) {
        IndexedContainer.MP4 -> mp4Index()?.let { it.offset until it.end }
        IndexedContainer.MATROSKA -> matroskaSegment()?.let { segment ->
            val entries = segmentEntries(segment, setOf(CUES))
            entries.find(CUES, segment.end)?.let { it.offset until it.end }
        }
    }

    private suspend fun bytes(offset: Long, count: Int): ByteBuffer {
        if (count < 0 || count > MAX_METADATA || offset < 0 || offset > size - count) {
            throw IOException("Seek index exceeds file bounds")
        }
        return ByteBuffer.wrap(read(offset, count)).also { require(it.limit() == count) }
    }

    private suspend fun mp4Media(): ContainerMediaIndex? {
        val index = mp4Index() ?: return null
        if (index.end - index.offset > MAX_MP4_MOOV) return null
        val cached = if (index.end - index.start in 1L..MAX_METADATA.toLong()) {
            bytes(index.start, (index.end - index.start).toInt())
        } else null
        return parseMp4Moov(Mp4Reader(index.start, cached), index)
    }

    private suspend fun mp4Index(): Mp4Box? {
        val reader = Mp4Reader()
        var offset = 0L
        repeat(128) {
            val box = reader.header(offset, size) ?: return null
            if (box.type == "moov") return box
            offset = box.end
        }
        return null
    }

    private data class Mp4Box(val type: String, val offset: Long, val start: Long, val end: Long)

    // Keep the single-read path for small movies. For large ones walk headers by file offset,
    // skipping padding, artwork and unrelated tracks without allocating a whole moov buffer.
    private inner class Mp4Reader(private val base: Long = 0, private val cached: ByteBuffer? = null) {
        private suspend fun range(offset: Long, count: Int): ByteBuffer {
            if (count == 0) return ByteBuffer.allocate(0)
            if (cached != null) {
                val start = (offset - base).toInt()
                return cached.duplicate().apply { position(start); limit(start + count) }.slice()
            }
            if (count <= MP4_READ_BLOCK) return bytes(offset, count)
            val result = ByteBuffer.allocate(count)
            while (result.hasRemaining()) {
                result.put(bytes(offset + result.position(), minOf(result.remaining(), MP4_READ_BLOCK)))
            }
            result.flip()
            return result
        }

        suspend fun header(offset: Long, end: Long): Mp4Box? {
            if (end - offset < 8) return null
            val header = range(offset, 8)
            val length = header.uint(0)
            val headerSize = if (length == 1L) 16 else 8
            if (end - offset < headerSize) return null
            val boxLength = when (length) {
                0L -> end - offset
                1L -> range(offset + 8, 8).getLong(0)
                else -> length
            }
            if (boxLength < headerSize || boxLength > end - offset) return null
            return Mp4Box(header.id(4), offset, offset + headerSize, offset + boxLength)
        }

        private var remainingHeaders = 4096

        suspend fun children(parent: Mp4Box): List<Mp4Box> {
            val boxes = mutableListOf<Mp4Box>()
            var offset = parent.start
            while (parent.end - offset >= 8) {
                require(remainingHeaders-- > 0) { "Too many MP4 boxes" }
                val child = requireNotNull(header(offset, parent.end)) { "Invalid MP4 child size" }
                boxes.add(child)
                offset = child.end
            }
            return boxes
        }

        suspend fun prefix(boxes: List<Mp4Box>, id: String, limit: Int): ByteBuffer? {
            val box = boxes.firstOrNull { it.type == id } ?: return null
            return range(box.start, minOf(limit, (box.end - box.start).toInt()))
        }

        suspend fun sampleTables(stbl: Mp4Box): Map<String, ByteBuffer> {
            val tables = mutableMapOf<String, ByteBuffer>()
            for (box in children(stbl)) {
                val width = when (box.type) {
                    "stco", "stss", "stsz" -> 4
                    "co64", "stts", "ctts" -> 8
                    "stsc" -> 12
                    else -> continue
                }
                if (box.type in tables) continue
                val length = (box.end - box.start).toInt()
                require(length <= 12 + width * MAX_SAMPLES) { "Oversized MP4 sample table" }
                tables[box.type] = range(box.start, length)
            }
            return tables
        }
    }

    private data class EditOffset(val emptyOffsetMs: Double, val mediaStartTick: Long)

    private suspend fun parseMp4Moov(reader: Mp4Reader, moov: Mp4Box): ContainerMediaIndex? {
        val movie = reader.children(moov)
        val mvhd = reader.prefix(movie, "mvhd", 32)
        val movieTimescale = mvhd?.let { parseMvhdTimescale(it) }
        val movieDurationMs = mvhd?.let { parseMvhdDurationMs(it, movieTimescale) } ?: 0L
        val videoTracks = mutableListOf<ContainerTrackIndex>()
        val audioTracks = mutableListOf<ContainerTrackIndex>()
        var ordinal = 0
        for (trak in movie.filter { it.type == "trak" }) {
            ordinal++
            val track = reader.children(trak)
            val media = reader.children(track.find { it.type == "mdia" } ?: continue)
            val handler = reader.prefix(media, "hdlr", 12)?.takeIf { it.limit() >= 12 }?.id(8) ?: continue
            val trackType = when (handler) {
                "vide" -> ContainerTrackType.VIDEO
                "soun" -> ContainerTrackType.AUDIO
                else -> continue
            }
            val trackId = reader.prefix(track, "tkhd", 24)?.let(::parseTkhdTrackId) ?: ordinal
            val edits = track.find { it.type == "edts" }?.let { reader.prefix(reader.children(it), "elst", 48) }
            val mdhd = reader.prefix(media, "mdhd", 32) ?: continue
            val mdhdVersion = mdhd.get(0).toInt()
            val timescale = if (mdhdVersion == 1) {
                if (mdhd.limit() < 32) continue else mdhd.uint(20)
            } else {
                if (mdhd.limit() < 20) continue else mdhd.uint(12)
            }
            if (timescale == 0L) continue
            val mediaDurationTicks = if (mdhdVersion == 1) mdhd.getLong(24) else mdhd.uint(16)
            val edit = if (edits == null) EditOffset(0.0, 0L) else parseSupportedEdit(edits, movieTimescale) ?: continue
            val minf = reader.children(media.find { it.type == "minf" } ?: continue)
            val stbl = minf.find { it.type == "stbl" } ?: continue
            val built = parseMp4TrackTables(
                trackId = trackId,
                type = trackType,
                tables = reader.sampleTables(stbl),
                mediaTimescale = timescale,
                mediaDurationTicks = mediaDurationTicks,
                edit = edit,
            ) ?: continue
            if (trackType == ContainerTrackType.VIDEO) videoTracks.add(built) else audioTracks.add(built)
        }
        if (videoTracks.isEmpty()) return null
        val durationMs = maxOf(
            movieDurationMs,
            videoTracks.maxOfOrNull { it.durationMs } ?: 0L,
            audioTracks.maxOfOrNull { it.durationMs } ?: 0L,
        )
        return ContainerMediaIndex(
            version = INDEX_VERSION,
            container = IndexedContainer.MP4,
            durationMs = durationMs,
            videoTracks = videoTracks,
            audioTracks = audioTracks,
            exact = true,
        )
    }

    private fun parseMvhdTimescale(mvhd: ByteBuffer): Long? {
        if (mvhd.limit() < 20) return null
        val version = mvhd.get(0).toInt()
        val scale = if (version == 1) {
            if (mvhd.limit() < 32) return null else mvhd.uint(20)
        } else {
            mvhd.uint(12)
        }
        return scale.takeIf { it > 0L }
    }

    private fun parseMvhdDurationMs(mvhd: ByteBuffer, timescale: Long?): Long? {
        if (timescale == null || timescale <= 0L) return null
        val version = mvhd.get(0).toInt()
        val ticks = if (version == 1) {
            if (mvhd.limit() < 32) return null else mvhd.getLong(24)
        } else {
            if (mvhd.limit() < 20) return null else mvhd.uint(16)
        }
        if (ticks < 0L) return null
        return (ticks * (1000.0 / timescale)).toLong()
    }

    private fun parseTkhdTrackId(tkhd: ByteBuffer): Int? {
        if (tkhd.limit() < 16) return null
        val version = tkhd.get(0).toInt()
        val id = if (version == 1) {
            if (tkhd.limit() < 24) return null else tkhd.uint(20)
        } else {
            tkhd.uint(12)
        }
        return id.takeIf { it in 1L..Int.MAX_VALUE.toLong() }?.toInt()
    }

    /**
     * Supports:
     * - 0 entries (identity)
     * - 1 normal entry: media_time >= 0, rate == 0x10000
     * - 2 entries: leading empty edit (media_time == -1, duration in movie timescale) followed by
     *   1 normal entry (media_time >= 0, rate == 0x10000, media_time in media timescale).
     * Rejects complex edits, unknown rates, or corrupt tables.
     */
    private fun parseSupportedEdit(edits: ByteBuffer, movieTimescale: Long?): EditOffset? {
        if (edits.limit() < 8) return null
        val version = edits.get(0).toInt()
        if (version != 0 && version != 1) return null
        val entryWidth = if (version == 1) 20 else 12
        val count = edits.entries(8, entryWidth)
        if (count == 0) return EditOffset(0.0, 0L)
        if (count > 2) return null

        fun readEntry(index: Int): Triple<Long, Long, Int> {
            val base = 8 + index * entryWidth
            return if (version == 1) {
                Triple(edits.getLong(base), edits.getLong(base + 8), edits.getInt(base + 16))
            } else {
                Triple(edits.uint(base), edits.getInt(base + 4).toLong(), edits.getInt(base + 8))
            }
        }

        if (count == 1) {
            val (_, mediaTime, rate) = readEntry(0)
            if (mediaTime < 0L || rate != NORMAL_RATE) return null
            return EditOffset(0.0, mediaTime)
        }

        val (emptyDuration, emptyMediaTime, emptyRate) = readEntry(0)
        val (_, playMediaTime, playRate) = readEntry(1)
        if (emptyMediaTime != -1L || emptyDuration < 0L) return null
        if (emptyRate != NORMAL_RATE && emptyRate != 0) return null
        if (playMediaTime < 0L || playRate != NORMAL_RATE) return null
        val scale = movieTimescale?.takeIf { it > 0L } ?: return null
        return EditOffset(emptyDuration * 1000.0 / scale, playMediaTime)
    }

    private fun parseMp4TrackTables(
        trackId: Int,
        type: ContainerTrackType,
        tables: Map<String, ByteBuffer>,
        mediaTimescale: Long,
        mediaDurationTicks: Long,
        edit: EditOffset,
    ): ContainerTrackIndex? {
        val stco = tables["stco"]
        val chunks = stco ?: tables["co64"] ?: return null
        val extended = stco == null
        val chunkWidth = if (extended) 8 else 4
        val chunkCount = chunks.entries(8, chunkWidth)
        val grouping = tables["stsc"] ?: return null
        val groups = grouping.entries(8, 12)
        val sizes = tables["stsz"] ?: return null
        val constantSize = sizes.uint(4)
        val count = if (constantSize == 0L) {
            sizes.entries(12, 4, countAt = 8)
        } else {
            val raw = sizes.uint(8)
            if (raw > MAX_SAMPLES) return null
            raw.toInt()
        }
        if (count !in 1..MAX_SAMPLES || chunkCount !in 1..MAX_SAMPLES || groups < 1 || grouping.uint(8) != 1L) {
            return null
        }
        val durations = tables["stts"]?.let { Timing(it, signed = false) } ?: return null
        val composition = tables["ctts"]?.let { Timing(it, signed = it.get(0).toInt() == 1) }
        val sync = tables["stss"]
        val syncCount = sync?.entries(8, 4) ?: 0

        val msPerTick = 1000.0 / mediaTimescale
        fun ticksToMs(ptsTick: Long): Long = (edit.emptyOffsetMs + (ptsTick - edit.mediaStartTick) * msPerTick).toLong()

        val isVideo = type == ContainerTrackType.VIDEO
        val syncTimes = LongList()
        val syncOffsets = LongList()
        val syncLengths = IntList()

        val segStarts = LongList()
        val segEnds = LongList()
        val segOffsets = LongList()
        val segLengths = IntList()

        // Cap video sync samples when no stss box exists (all-intra video) to avoid excessive memory.
        val allIntraStride = if (isVideo && sync == null && count > MAX_POINTS) {
            (count + MAX_POINTS - 1) / MAX_POINTS
        } else 1

        var syncIndex = 0
        var sample = 0
        var group = 0
        var time = 0L
        var maxPtsMs = 0L

        for (chunk in 0 until chunkCount) {
            if (group + 1 < groups && grouping.uint(8 + (group + 1) * 12) == chunk + 1L) group++
            val perChunk = grouping.uint(12 + group * 12)
            if (perChunk !in 1..(count - sample).toLong()) return null
            var offset = if (extended) chunks.getLong(8 + chunk * 8) else chunks.uint(8 + chunk * 4)

            var segOpen = false
            var curSegStartMs = 0L
            var curSegEndMs = 0L
            var curSegOffset = offset
            var curSegBytes = 0L

            fun flushSegment() {
                if (!segOpen || curSegBytes <= 0L) return
                segStarts.add(curSegStartMs)
                segEnds.add(maxOf(curSegStartMs, curSegEndMs))
                segOffsets.add(curSegOffset)
                segLengths.add(curSegBytes.coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
                segOpen = false
                curSegBytes = 0L
            }

            repeat(perChunk.toInt()) {
                val length = if (constantSize > 0) constantSize else sizes.uint(12 + sample * 4)
                if (offset < 0 || length > size || offset > size - length) return null
                val dur = durations.next()
                val comp = composition?.next() ?: 0L
                val ptsTick = Math.addExact(time, comp)
                val ptsMs = ticksToMs(ptsTick)
                val sampleEndMs = ticksToMs(Math.addExact(ptsTick, dur))
                if (sampleEndMs > maxPtsMs) maxPtsMs = sampleEndMs

                val isSync = if (isVideo) {
                    sync == null || (syncIndex < syncCount && sync.uint(8 + syncIndex * 4) == sample + 1L)
                } else false

                if (isSync) {
                    val ordinal = syncIndex++
                    val keep = sync != null || ordinal % allIntraStride == 0 || sample == count - 1
                    if (ptsTick >= edit.mediaStartTick && keep) {
                        syncTimes.add(ptsMs.coerceAtLeast(0L))
                        syncOffsets.add(offset)
                        syncLengths.add(length.coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
                    }
                }

                // Split very long chunks (e.g., 1-chunk MP4) so time-to-byte queries remain accurate and bounded.
                if (segOpen && (isSync || (ptsMs - curSegStartMs >= SEGMENT_SPLIT_MS && curSegBytes >= SEGMENT_SPLIT_BYTES)) &&
                    segStarts.size < MAX_SEGMENTS - 1
                ) {
                    flushSegment()
                }
                if (!segOpen) {
                    segOpen = true
                    curSegStartMs = ptsMs.coerceAtLeast(0L)
                    curSegEndMs = sampleEndMs.coerceAtLeast(curSegStartMs)
                    curSegOffset = offset
                    curSegBytes = length
                } else {
                    if (ptsMs >= 0L && ptsMs < curSegStartMs) curSegStartMs = ptsMs
                    if (sampleEndMs > curSegEndMs) curSegEndMs = sampleEndMs
                    curSegBytes += length
                }

                time = Math.addExact(time, dur)
                offset += length
                sample++
            }
            flushSegment()
        }
        if (sample != count) return null
        if (isVideo && syncTimes.size == 0) return null
        if (segStarts.size == 0) return null

        val computedDuration = maxOf(
            maxPtsMs,
            if (mediaDurationTicks > 0L) (edit.emptyOffsetMs + mediaDurationTicks * msPerTick).toLong() else 0L,
        ).coerceAtLeast(0L)

        // Coalesce segments if a track had unusually many tiny chunks (> MAX_SEGMENTS).
        val (sStarts, sEnds, sOffsets, sLengths) = compactSegments(
            segStarts.toArray(), segEnds.toArray(), segOffsets.toArray(), segLengths.toArray(), MAX_SEGMENTS,
        )

        return ContainerTrackIndex(
            trackId = trackId,
            type = type,
            durationMs = computedDuration,
            isClusterOnly = false,
            syncTimesMs = syncTimes.toArray(),
            syncOffsets = syncOffsets.toArray(),
            syncLengths = syncLengths.toArray(),
            segStartMs = sStarts,
            segEndMs = sEnds,
            segOffsets = sOffsets,
            segLengths = sLengths,
        )
    }

    private class Timing(private val data: ByteBuffer, private val signed: Boolean) {
        private val count = data.entries(8, 8)
        private var position = 0
        private var remaining = 0L
        private var value = 0L

        fun next(): Long {
            if (remaining == 0L) {
                require(position < count)
                remaining = data.uint(8 + position * 8)
                require(remaining > 0)
                val offset = 12 + position * 8
                value = if (signed) data.getInt(offset).toLong() else data.uint(offset)
                position++
            }
            remaining--
            return value
        }
    }

    private suspend fun matroskaMedia(): ContainerMediaIndex? = matroskaSegment()?.let { cuesMedia(it) }

    private suspend fun matroskaSegment(): Element? {
        val header = elementAt(0, size)
        if (header.id != 0x1a45dfa3L) return null
        var offset = header.end
        repeat(16) {
            if (offset >= size) return null
            val element = elementAt(offset, size)
            if (element.id == 0x18538067L) return element
            offset = element.end
        }
        return null
    }

    private data class SegmentEntries(val elements: Map<Long, Element>, val advertised: Map<Long, Long>)

    private suspend fun SegmentEntries.find(id: Long, end: Long): Element? =
        (elements[id] ?: advertised[id]?.let { elementAt(it, end) })?.takeIf { it.id == id }

    private suspend fun segmentEntries(segment: Element, wanted: Set<Long>): SegmentEntries {
        val found = mutableMapOf<Long, Element>()
        val advertised = mutableMapOf<Long, Long>()
        var offset = segment.start
        for (index in 0 until 128) {
            if (offset >= segment.end || wanted.all { it in found || it in advertised }) break
            val element = elementAt(offset, segment.end)
            if (element.id in wanted) found[element.id] = element
            if (element.id == 0x114d9b74L) {
                for (seek in children(content(element)).filter { it.id == 0x4dbbL }) {
                    val fields = children(seek.contents)
                    val id = fields.firstOrNull { it.id == 0x53abL }?.contents?.number() ?: continue
                    val relative = fields.firstOrNull { it.id == 0x53acL }?.contents?.number() ?: continue
                    if (relative in 0 until segment.end - segment.start) advertised[id] = segment.start + relative
                }
            }
            offset = element.end
        }
        return SegmentEntries(found, advertised)
    }

    private suspend fun cuesMedia(segment: Element): ContainerMediaIndex? {
        val entries = segmentEntries(segment, setOf(0x1549a966L, 0x1654ae6bL, CUES))
        suspend fun find(id: Long): ByteBuffer? = entries.find(id, segment.end)?.let { content(it) }
        val info = find(0x1549a966L) ?: return null
        val infoFields = children(info).toList()
        val scale = infoFields.firstOrNull { it.id == 0x2ad7b1L }?.contents?.number() ?: 1_000_000L
        val infoDurationMs = infoFields.firstOrNull { it.id == 0x4489L }?.contents?.ebmlFloat()
            ?.takeIf { it.isFinite() && it > 0.0 }?.let { (it * (scale / 1_000_000.0)).toLong() } ?: 0L
        val tracks = find(0x1654ae6bL) ?: return null
        var videoTrackNum: Long? = null
        val audioTrackNums = mutableListOf<Long>()
        for (entry in children(tracks).filter { it.id == 0xaeL }) {
            val fields = children(entry.contents).toList()
            val num = fields.firstOrNull { it.id == 0xd7L }?.contents?.number() ?: continue
            val trackType = fields.firstOrNull { it.id == 0x83L }?.contents?.number() ?: continue
            if (trackType == 1L && videoTrackNum == null) videoTrackNum = num
            else if (trackType == 2L) audioTrackNums.add(num)
        }
        val videoNum = videoTrackNum ?: return null
        val data = find(CUES) ?: return null

        val videoTimes = LongList()
        val videoOffsets = LongList()
        val audioCues = audioTrackNums.associateWith { LongList() to LongList() }

        for (cue in children(data).filter { it.id == 0xbbL }) {
            val fields = children(cue.contents).toList()
            val ticks = fields.firstOrNull { it.id == 0xb3L }?.contents?.number() ?: continue
            val timeMs = (ticks * (scale / 1_000_000.0)).toLong()
            for (entry in fields.filter { it.id == 0xb7L }) {
                val positions = children(entry.contents).toList()
                val track = positions.firstOrNull { it.id == 0xf7L }?.contents?.number() ?: continue
                val position = positions.firstOrNull { it.id == 0xf1L }?.contents?.number() ?: continue
                if (position >= segment.end - segment.start) continue
                val absPos = segment.start + position
                if (track == videoNum) {
                    videoTimes.add(timeMs)
                    videoOffsets.add(absPos)
                } else {
                    audioCues[track]?.let { (times, offsets) ->
                        times.add(timeMs)
                        offsets.add(absPos)
                    }
                }
            }
        }
        if (videoTimes.size == 0) return null

        fun buildClusterTrack(id: Int, type: ContainerTrackType, times: LongList, offsets: LongList): ContainerTrackIndex {
            val tArr = times.toArray()
            val oArr = offsets.toArray()
            val n = tArr.size
            val lenArr = IntArray(n)
            val endArr = LongArray(n)
            for (i in 0 until n) {
                val nextOff = if (i + 1 < n) oArr[i + 1] else segment.end
                // Conservative cluster estimate: cap each cue cluster length so missing length never over-requests.
                val estLen = (nextOff - oArr[i]).coerceIn(1L, MKV_MAX_CLUSTER_ESTIMATE_BYTES)
                lenArr[i] = estLen.toInt()
                endArr[i] = if (i + 1 < n) maxOf(tArr[i], tArr[i + 1]) else maxOf(tArr[i], infoDurationMs)
            }
            val dur = maxOf(infoDurationMs, endArr.lastOrNull() ?: 0L)
            return ContainerTrackIndex(
                trackId = id,
                type = type,
                durationMs = dur,
                isClusterOnly = true,
                syncTimesMs = tArr,
                syncOffsets = oArr,
                syncLengths = lenArr,
                segStartMs = tArr,
                segEndMs = endArr,
                segOffsets = oArr,
                segLengths = lenArr,
            )
        }

        val videoTrack = buildClusterTrack(videoNum.toInt(), ContainerTrackType.VIDEO, videoTimes, videoOffsets)
        val builtAudio = audioCues.entries.mapNotNull { (num, pair) ->
            if (pair.first.size == 0) null
            else buildClusterTrack(num.toInt(), ContainerTrackType.AUDIO, pair.first, pair.second)
        }
        val durationMs = maxOf(infoDurationMs, videoTrack.durationMs)
        return ContainerMediaIndex(
            version = INDEX_VERSION,
            container = IndexedContainer.MATROSKA,
            durationMs = durationMs,
            videoTracks = listOf(videoTrack),
            audioTracks = builtAudio,
            exact = false,
        )
    }

    private suspend fun content(element: Element): ByteBuffer {
        val length = element.end - element.start
        if (length > MAX_METADATA) throw IOException("Oversized seek index")
        return bytes(element.start, length.toInt())
    }

    private data class Element(val id: Long, val offset: Long, val start: Long, val end: Long)

    private suspend fun elementAt(offset: Long, limit: Long): Element {
        val header = bytes(offset, minOf(12L, limit - offset).toInt())
        val id = vint(header, keepMarker = true)
        val length = vint(header, keepMarker = false)
        val start = offset + header.position()
        val end = if (length == UNKNOWN) limit else Math.addExact(start, length)
        require(end in start..limit)
        return Element(id, offset, start, end)
    }

    private data class Child(val id: Long, val contents: ByteBuffer)
    private fun children(parent: ByteBuffer) = sequence {
        val buffer = parent.duplicate()
        while (buffer.hasRemaining()) {
            val id = vint(buffer, keepMarker = true)
            val length = vint(buffer, keepMarker = false)
            require(length in 0..buffer.remaining().toLong())
            val end = buffer.position() + length.toInt()
            yield(Child(id, buffer.slice().apply { limit(length.toInt()) }))
            buffer.position(end)
        }
    }

    private class LongList(initialCapacity: Int = 64) {
        private var data = LongArray(initialCapacity)
        var size = 0
            private set

        fun add(value: Long) {
            if (size == data.size) data = data.copyOf(data.size * 2)
            data[size++] = value
        }

        fun toArray(): LongArray = data.copyOf(size)
    }

    private class IntList(initialCapacity: Int = 64) {
        private var data = IntArray(initialCapacity)
        var size = 0
            private set

        fun add(value: Int) {
            if (size == data.size) data = data.copyOf(data.size * 2)
            data[size++] = value
        }

        fun toArray(): IntArray = data.copyOf(size)
    }

    private data class CompactedSegments(
        val starts: LongArray,
        val ends: LongArray,
        val offsets: LongArray,
        val lengths: IntArray,
    )

    internal companion object {
        const val INDEX_VERSION = 2
        const val MAX_METADATA = 8 * 1024 * 1024
        const val MAX_MP4_MOOV = 48 * 1024 * 1024
        private const val MP4_READ_BLOCK = 1024 * 1024
        const val MAX_POINTS = 24_000
        const val MAX_SAMPLES = 2_000_000
        const val MAX_SEGMENTS = 65_536
        const val SEGMENT_SPLIT_MS = 500L
        const val SEGMENT_SPLIT_BYTES = 64L * 1024
        const val MKV_MAX_CLUSTER_ESTIMATE_BYTES = 2L * 1024 * 1024
        private const val NORMAL_RATE = 0x10000
        private const val UNKNOWN = -1L
        private const val CUES = 0x1c53bb6bL

        private fun compactSegments(
            starts: LongArray,
            ends: LongArray,
            offsets: LongArray,
            lengths: IntArray,
            limit: Int,
        ): CompactedSegments {
            if (starts.size <= limit) return CompactedSegments(starts, ends, offsets, lengths)
            val stride = (starts.size + limit - 1) / limit
            val outSize = (starts.size + stride - 1) / stride
            val outStarts = LongArray(outSize)
            val outEnds = LongArray(outSize)
            val outOffsets = LongArray(outSize)
            val outLengths = IntArray(outSize)
            var outIdx = 0
            var i = 0
            while (i < starts.size) {
                val endI = minOf(starts.size, i + stride)
                var minStart = starts[i]
                var maxEnd = ends[i]
                var minOff = offsets[i]
                var maxOffEnd = offsets[i] + lengths[i].toLong()
                for (j in i + 1 until endI) {
                    if (starts[j] < minStart) minStart = starts[j]
                    if (ends[j] > maxEnd) maxEnd = ends[j]
                    if (offsets[j] < minOff) minOff = offsets[j]
                    val oe = offsets[j] + lengths[j].toLong()
                    if (oe > maxOffEnd) maxOffEnd = oe
                }
                outStarts[outIdx] = minStart
                outEnds[outIdx] = maxEnd
                outOffsets[outIdx] = minOff
                outLengths[outIdx] = (maxOffEnd - minOff).coerceIn(1L, Int.MAX_VALUE.toLong()).toInt()
                outIdx++
                i = endI
            }
            return CompactedSegments(outStarts, outEnds, outOffsets, outLengths)
        }

        fun ByteBuffer.uint(index: Int) = getInt(index).toLong() and 0xffffffffL
        fun ByteBuffer.id(index: Int) = (0..3).map { get(index + it).toInt().toChar() }.joinToString("")
        fun ByteBuffer.entries(dataAt: Int, stride: Int, countAt: Int = 4): Int {
            require(limit() >= dataAt && countAt + 4 <= limit())
            val count = uint(countAt)
            require(count <= (limit() - dataAt) / stride)
            return count.toInt()
        }
        fun ByteBuffer.number(): Long {
            require(remaining() in 1..8)
            var value = 0L
            for (index in position() until limit()) value = (value shl 8) or (get(index).toLong() and 255)
            require(value >= 0)
            return value
        }
        fun ByteBuffer.ebmlFloat(): Double? = when (remaining()) {
            4 -> getFloat(position()).toDouble()
            8 -> getDouble(position())
            else -> null
        }
        fun vint(buffer: ByteBuffer, keepMarker: Boolean): Long {
            val first = buffer.get().toInt() and 255
            require(first != 0)
            val width = Integer.numberOfLeadingZeros(first) - 23
            require(width <= if (keepMarker) 4 else 8)
            var result = (if (keepMarker) first else first and (255 shr width)).toLong()
            repeat(width - 1) { result = (result shl 8) or (buffer.get().toLong() and 255) }
            return if (!keepMarker && result == (1L shl (width * 7)) - 1) UNKNOWN else result
        }
    }
}

internal enum class IndexedContainer(val indexName: String) {
    MP4("moov"), MATROSKA("Cues");

    companion object {
        fun fromExtension(extension: String): IndexedContainer? = when (extension.lowercase()) {
            "mp4", "m4v", "mov" -> MP4
            "mkv", "webm" -> MATROSKA
            else -> null
        }

        fun fromHeader(bytes: ByteArray): IndexedContainer? {
            if (bytes.size < 8) return null
            val header = ByteBuffer.wrap(bytes)
            if (header.getInt(0) == 0x1a45dfa3) return MATROSKA
            return when (header.getInt(4)) {
                0x66747970, 0x6d6f6f76, 0x6d646174, 0x77696465 -> MP4 // ftyp, moov, mdat, wide
                else -> null
            }
        }
    }
}
