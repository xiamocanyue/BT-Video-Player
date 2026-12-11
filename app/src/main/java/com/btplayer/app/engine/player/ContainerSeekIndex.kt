package com.btplayer.app.engine.player

import java.io.IOException
import java.nio.ByteBuffer

/** Reads only bounded container metadata. The caller can deny access to any unverified byte. */
internal class ContainerSeekIndex(
    private val size: Long,
    private val read: suspend (offset: Long, count: Int) -> ByteArray,
) {
    suspend fun load(extension: String): List<ByteTimePoint> = when (extension) {
        "mp4", "m4v", "mov" -> mp4()
        "mkv", "webm" -> matroska()
        else -> emptyList()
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

    private suspend fun mp4(): List<ByteTimePoint> {
        val index = mp4Index() ?: return emptyList()
        if (index.end - index.start > MAX_METADATA) return emptyList()
        return mp4Tracks(content(index))
    }

    private suspend fun mp4Index(): Element? {
        var offset = 0L
        repeat(128) {
            if (size - offset < 8) return null
            val header = bytes(offset, 8)
            val length = header.uint(0)
            val extended = length == 1L
            val data = offset + if (extended) 16 else 8
            val boxLength = when (length) {
                0L -> size - offset
                1L -> bytes(offset + 8, 8).getLong(0)
                else -> length
            }
            if (boxLength < data - offset || boxLength > size - offset) return null
            if (header.id(4) == "moov") {
                return Element(0, offset, data, offset + boxLength)
            }
            offset += boxLength
        }
        return null
    }

    private fun mp4Tracks(moov: ByteBuffer): List<ByteTimePoint> {
        for ((_, track) in boxes(moov).filter { it.first == "trak" }) {
            // Nontrivial movie edits can change the media-to-playback timeline.
            val edits = boxes(track).find { it.first == "edts" }?.second?.box("elst")
            val media = track.box("mdia") ?: continue
            if (media.box("hdlr")?.id(8) != "vide") continue
            val header = media.box("mdhd") ?: continue
            val timescale = header.uint(if (header.get(0).toInt() == 1) 20 else 12)
            if (timescale == 0L) continue
            val startTick = if (edits == null) 0L else simpleEdit(edits) ?: continue
            val tables = media.box("minf")?.box("stbl") ?: continue
            return mp4Samples(tables, timescale, startTick)
        }
        return emptyList()
    }

    private fun simpleEdit(edits: ByteBuffer): Long? {
        if (edits.uint(4) != 1L) return null
        val versionOne = edits.get(0).toInt() == 1
        val mediaTime = if (versionOne) edits.getLong(16) else edits.getInt(12).toLong()
        val rate = edits.getInt(if (versionOne) 24 else 16)
        return mediaTime.takeIf { it >= 0 && rate == 0x10000 }
    }

    private fun mp4Samples(tables: ByteBuffer, scale: Long, startTick: Long): List<ByteTimePoint> {
        val chunks = tables.box("stco") ?: tables.box("co64") ?: return emptyList()
        val extended = tables.box("stco") == null
        val chunkWidth = if (extended) 8 else 4
        val chunkCount = chunks.entries(8, chunkWidth)
        val grouping = tables.box("stsc") ?: return emptyList()
        val groups = grouping.entries(8, 12)
        val sizes = tables.box("stsz") ?: return emptyList()
        val constantSize = sizes.uint(4)
        val count = if (constantSize == 0L) sizes.entries(12, 4, countAt = 8) else sizes.uint(8).toInt()
        if (count !in 1..MAX_SAMPLES || groups < 1 || grouping.uint(8) != 1L) return emptyList()
        val durations = tables.box("stts")?.let { Timing(it, signed = false) } ?: return emptyList()
        val composition = tables.box("ctts")?.let { Timing(it, signed = it.get(0).toInt() == 1) }
        val sync = tables.box("stss")
        val syncCount = sync?.entries(8, 4) ?: 0
        val stride = (count + MAX_POINTS - 1) / MAX_POINTS
        // With an stss table, pre-thin the sync samples so that at most MAX_POINTS - 1 are collected, plus the last one.
        val syncStride = if (syncCount > MAX_POINTS) (syncCount + MAX_POINTS - 2) / (MAX_POINTS - 1) else 1
        var syncIndex = 0
        var sample = 0
        var group = 0
        var time = 0L
        val points = arrayListOf<ByteTimePoint>()
        for (chunk in 0 until chunkCount) {
            if (group + 1 < groups && grouping.uint(8 + (group + 1) * 12) == chunk + 1L) group++
            val perChunk = grouping.uint(12 + group * 12)
            if (perChunk !in 1..(count - sample).toLong()) return emptyList()
            var offset = if (extended) chunks.getLong(8 + chunk * 8) else chunks.uint(8 + chunk * 4)
            repeat(perChunk.toInt()) {
                val length = if (constantSize > 0) constantSize else sizes.uint(12 + sample * 4)
                if (offset < 0 || length > size || offset > size - length) return emptyList()
                val pts = Math.addExact(time, composition?.next() ?: 0L) - startTick
                val isSync = sync == null || (syncIndex < syncCount && sync.uint(8 + syncIndex * 4) == sample + 1L)
                if (isSync) {
                    val ordinal = syncIndex++
                    val keep = if (sync != null) ordinal % syncStride == 0 || ordinal == syncCount - 1 else sample % stride == 0
                    if (pts >= 0 && keep) {
                        points.add(ByteTimePoint(offset, (pts * (1000.0 / scale)).toLong()))
                    }
                }
                time = Math.addExact(time, durations.next())
                offset += length
                sample++
            }
        }
        return if (sample == count) thin(points) else emptyList()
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

    private suspend fun matroska(): List<ByteTimePoint> = matroskaSegment()?.let { cues(it) }.orEmpty()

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

    private suspend fun cues(segment: Element): List<ByteTimePoint> {
        val entries = segmentEntries(segment, setOf(0x1549a966L, 0x1654ae6bL, CUES))
        suspend fun find(id: Long): ByteBuffer? = entries.find(id, segment.end)?.let { content(it) }
        val info = find(0x1549a966L) ?: return emptyList()
        val scale = children(info).firstOrNull { it.id == 0x2ad7b1L }?.contents?.number() ?: 1_000_000L
        val tracks = find(0x1654ae6bL) ?: return emptyList()
        val videoTrack = children(tracks).filter { it.id == 0xaeL }.firstNotNullOfOrNull { entry ->
            val fields = children(entry.contents)
            if (fields.firstOrNull { it.id == 0x83L }?.contents?.number() != 1L) null
            else fields.firstOrNull { it.id == 0xd7L }?.contents?.number()
        } ?: return emptyList()
        val data = find(CUES) ?: return emptyList()
        return children(data).filter { it.id == 0xbbL }.mapNotNull { cue ->
            val fields = children(cue.contents)
            val ticks = fields.firstOrNull { it.id == 0xb3L }?.contents?.number() ?: return@mapNotNull null
            val position = fields.filter { it.id == 0xb7L }.firstNotNullOfOrNull { entry ->
                val positions = children(entry.contents)
                if (positions.firstOrNull { it.id == 0xf7L }?.contents?.number() != videoTrack) null
                else positions.firstOrNull { it.id == 0xf1L }?.contents?.number()
            } ?: return@mapNotNull null
            if (position >= segment.end - segment.start) null
            else ByteTimePoint(segment.start + position, (ticks * (scale / 1_000_000.0)).toLong())
        }.toList().let { thin(it) }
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

    private companion object {
        const val MAX_METADATA = 8 * 1024 * 1024
        const val MAX_POINTS = 24_000
        const val MAX_SAMPLES = 2_000_000
        const val UNKNOWN = -1L
        const val CUES = 0x1c53bb6bL

        /** Evenly thins points down to at most MAX_POINTS, always keeping the first and the last one. */
        fun thin(points: List<ByteTimePoint>): List<ByteTimePoint> {
            if (points.size <= MAX_POINTS) return points
            val stride = (points.size + MAX_POINTS - 1) / MAX_POINTS
            val kept = ArrayList<ByteTimePoint>(MAX_POINTS)
            for (index in points.indices step stride) kept.add(points[index])
            val last = points.last()
            if (kept.last() !== last) {
                if (kept.size >= MAX_POINTS) kept[kept.lastIndex] = last else kept.add(last)
            }
            return kept
        }

        fun ByteBuffer.uint(index: Int) = getInt(index).toLong() and 0xffffffffL
        fun ByteBuffer.id(index: Int) = (0..3).map { get(index + it).toInt().toChar() }.joinToString("")
        fun ByteBuffer.entries(dataAt: Int, stride: Int, countAt: Int = 4): Int {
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
        fun vint(buffer: ByteBuffer, keepMarker: Boolean): Long {
            val first = buffer.get().toInt() and 255
            require(first != 0)
            val width = Integer.numberOfLeadingZeros(first) - 23
            require(width <= if (keepMarker) 4 else 8)
            var result = (if (keepMarker) first else first and (255 shr width)).toLong()
            repeat(width - 1) { result = (result shl 8) or (buffer.get().toLong() and 255) }
            return if (!keepMarker && result == (1L shl (width * 7)) - 1) UNKNOWN else result
        }
        fun boxes(parent: ByteBuffer) = sequence {
            val buffer = parent.duplicate()
            while (buffer.remaining() >= 8) {
                val start = buffer.position()
                val length = buffer.int.toLong() and 0xffffffffL
                val id = buffer.id(buffer.position())
                buffer.position(start + 8)
                val total = when (length) {
                    0L -> (buffer.limit() - start).toLong()
                    1L -> buffer.long
                    else -> length
                }
                require(total in (buffer.position() - start).toLong()..(buffer.limit() - start).toLong())
                val end = start + total.toInt()
                yield(id to buffer.slice().apply { limit(end - buffer.position()) })
                buffer.position(end)
            }
        }
        fun ByteBuffer.box(id: String): ByteBuffer? = boxes(this).firstOrNull { it.first == id }?.second
    }
}

internal enum class IndexedContainer(val indexName: String) {
    MP4("moov"), MATROSKA("Cues");

    companion object {
        fun fromExtension(extension: String): IndexedContainer? = when (extension) {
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
