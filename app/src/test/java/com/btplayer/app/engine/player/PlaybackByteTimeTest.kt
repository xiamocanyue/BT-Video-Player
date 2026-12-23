package com.btplayer.app.engine.player

import com.btplayer.app.core.model.PieceTrackRole
import com.btplayer.app.domain.CachedRangeSegment
import com.btplayer.app.engine.assertEquals
import com.btplayer.app.engine.bt.videoBookends
import com.btplayer.app.engine.bt.videoStartupRanges
import java.nio.ByteBuffer
import kotlinx.coroutines.runBlocking

/** R-PLAY-01: sparse 64-bit mdat, extended free box and a real stsz crossing a read boundary. */
internal fun largeTailMoovUsesBoundedReadsAndExactOffsets() = runBlocking {
    val start = 8_900_898_488L
    val piece = 8 * 1024 * 1024
    val samples = 262_145
    val chunk = 5_000_000_000L
    val track = ByteBuffer.allocate(samples * 4 + 512)
    fun box(id: String, body: ByteBuffer.() -> Unit) {
        val at = track.position()
        track.putInt(0).put(id.encodeToByteArray())
        track.body()
        track.putInt(at, track.position() - at)
    }
    box("trak") {
        box("mdia") {
            box("hdlr") { putLong(0).put("vide".encodeToByteArray()) }
            box("mdhd") { putLong(0).putInt(0).putInt(1000).putInt(samples * 40) }
            box("minf") {
                box("stbl") {
                    box("stts") { putInt(0).putInt(1).putInt(samples).putInt(40) }
                    box("stsc") { putInt(0).putInt(1).putInt(1).putInt(samples).putInt(1) }
                    box("co64") { putInt(0).putInt(1).putLong(chunk) }
                    box("stsz") {
                        putLong(0).putInt(samples)
                        repeat(samples - 1) { putInt(1024) }
                        putInt(317)
                    }
                    box("stss") { putInt(0).putInt(2).putInt(1).putInt(samples) }
                }
            }
        }
    }
    val mdat = ByteBuffer.allocate(16).putInt(1).put("mdat".encodeToByteArray()).putLong(start).array()
    val mp4 = IndexedContainer.MP4
    for (length in listOf(8_922_325_700L - start + 1, 40L * 1024 * 1024, ContainerSeekIndex.MAX_MP4_MOOV + 1L)) {
        val size = start + length
        val trackStart = size - track.position()
        val header = ByteBuffer.allocate(24).putInt(length.toInt()).put("moov".encodeToByteArray())
            .putInt(1).put("free".encodeToByteArray()).putLong(trackStart - start - 8).array()
        var largestRead = 0
        val parser = ContainerSeekIndex(size) { offset, count ->
            check(count in 1..1024 * 1024)
            largestRead = maxOf(count, largestRead)
            when {
                offset < 16 -> mdat.copyOfRange(offset.toInt(), offset.toInt() + count)
                offset in start until start + 24 -> header.copyOfRange((offset - start).toInt(), (offset - start).toInt() + count)
                offset >= trackStart -> track.array().copyOfRange((offset - trackStart).toInt(), (offset - trackStart).toInt() + count)
                else -> error("Read media or padding at $offset")
            }
        }
        val index = requireNotNull(parser.locate(mp4))
        assertEquals(start until size, index)
        val fallback = videoBookends(0, size, piece)
        assertEquals(fallback, videoStartupRanges(0, size, piece, probe = index, container = mp4))
        assertEquals(fallback, videoStartupRanges(0, size, piece, index, container = IndexedContainer.MATROSKA))
        val startup = videoStartupRanges(0, size, piece, index, container = mp4)
        val media = parser.loadMedia("mp4")
        if (length > ContainerSeekIndex.MAX_MP4_MOOV) {
            assertEquals(fallback, startup)
            check(media == null && largestRead == 8)
            continue
        }
        assertEquals(listOf(0..0, (start / piece).toInt()..((size - 1) / piece).toInt()), startup)
        check(media != null && media.exact && largestRead == 1024 * 1024)
        val sync = requireNotNull(media.primaryVideo?.seekKeyframeAtOrBefore((samples - 1) * 40L))
        assertEquals(chunk + (samples - 1) * 1024L, sync.byteOffset)
        assertEquals(317L, sync.byteLength)
    }
}

internal fun playbackInterpolationIsMonotonic() {
    val mapping = PlaybackByteTime()
    val input = listOf(CachedRangeSegment(.2f, .4f), CachedRangeSegment(.6f, .8f))
    mapping.addSample(200, 4_000)
    assertEquals(input, mapping.ranges(input, 1000, 10_000).segments)
    mapping.addSample(800, 7_000)
    mapping.addSample(300, 3_000) // Out of order in time and byte position.
    val samples = mapping.ranges(input, 1000, 10_000)
    check(samples.estimated && samples.segments != input)
    check(samples.segments.zipWithNext().all { (a, b) -> a.endFraction <= b.startFraction })
    mapping.installIndex(listOf(ByteTimePoint(200, 2_000), ByteTimePoint(800, 8_000)))
    check(!mapping.ranges(input, 1000, 10_000).estimated)
    assertEquals(ByteTimePoint(200, 2_000), mapping.keyframeAt(3_000))
}

internal fun readsContainerKeyframePositions() = runBlocking {
    fun ints(vararg values: Int): ByteArray =
        ByteBuffer.allocate(values.size * 4).apply { values.forEach(::putInt) }.array()
    fun box(id: String, vararg parts: ByteArray): ByteArray =
        ints(8 + parts.sumOf { it.size }) + id.toByteArray(Charsets.US_ASCII) + parts.reduce(ByteArray::plus)
    val sampleTable = box("stbl",
        box("stco", ints(0, 2, 24, 100)),
        box("stsc", ints(0, 1, 1, 2, 1)),
        box("stsz", ints(0, 4, 4)),
        box("stts", ints(0, 1, 4, 1000)),
        box("stss", ints(0, 2, 2, 3)),
    )
    val mp4 = box("mdat", ByteArray(120)) + box("moov", box("trak", box("mdia",
        box("mdhd", ints(0, 0, 0, 1000, 4000)),
        box("hdlr", ints(0, 0), "vide".toByteArray()),
        box("minf", sampleTable),
    )))
    fun element(id: String, vararg parts: ByteArray): ByteArray {
        val bytes = parts.fold(ByteArray(0), ByteArray::plus)
        check(bytes.size < 127)
        return id.chunked(2).map { it.toInt(16).toByte() }.toByteArray() +
            byteArrayOf((128 + bytes.size).toByte()) + bytes
    }
    fun uint(id: String, value: Int) = element(id, byteArrayOf(value.toByte()))
    fun cue(ticks: Int, cluster: Int) =
        element("bb", uint("b3", ticks), element("b7", uint("f7", 1), uint("f1", cluster)))
    val mkv = element("1a45dfa3") + element("18538067",
        element("1549a966"),
        element("1654ae6b", element("ae", uint("d7", 1), uint("83", 1))),
        element("1c53bb6b", cue(5, 5), cue(75, 20)),
    )
    fun index(input: ByteArray) = ContainerSeekIndex(input.size.toLong()) { offset, length ->
        input.copyOfRange(offset.toInt(), offset.toInt() + length)
    }
    assertEquals(listOf(ByteTimePoint(28, 1_000), ByteTimePoint(100, 2_000)), index(mp4).load("mp4"))
    assertEquals(listOf(ByteTimePoint(15, 5), ByteTimePoint(30, 75)), index(mkv).load("mkv"))

    val video = requireNotNull(index(mp4).loadMedia("mp4")?.primaryVideo)
    assertEquals(28L, video.byteRangesForWindow(1_999, 1_999, true).single().byteOffset)
    assertEquals(100L, video.byteRangesForWindow(2_000, 2_000, true).single().byteOffset)
    // The final MKV cue has no duration. It is still needed at its own start.
    val clusters = requireNotNull(index(mkv).loadMedia("mkv")?.primaryVideo)
    assertEquals(30L, clusters.byteRangesForWindow(75, 75, true).single().byteOffset)
}

internal fun seekBoundarySkipsFinishedSegmentsButKeepsTheRequiredKeyframe() {
    val piece = 16 * 1024
    val video = ContainerTrackIndex(
        trackId = 1, type = ContainerTrackType.VIDEO, durationMs = 3_000,
        syncTimesMs = longArrayOf(0, 1_000), syncOffsets = longArrayOf(0, piece.toLong()),
        syncLengths = intArrayOf(100, 100),
        segStartMs = longArrayOf(0, 1_000, 2_000), segEndMs = longArrayOf(1_000, 2_000, 3_000),
        segOffsets = longArrayOf(0, piece.toLong(), 2L * piece), segLengths = intArrayOf(piece, piece, piece),
    )
    val audio = ContainerTrackIndex(
        trackId = 2, type = ContainerTrackType.AUDIO, durationMs = 3_000,
        syncTimesMs = longArrayOf(), syncOffsets = longArrayOf(), syncLengths = intArrayOf(),
        segStartMs = longArrayOf(0, 1_000, 2_000), segEndMs = longArrayOf(1_000, 2_000, 3_000),
        segOffsets = longArrayOf(3L * piece, 4L * piece, 5L * piece), segLengths = intArrayOf(piece, piece, piece),
    )
    val media = ContainerMediaIndex(
        container = IndexedContainer.MP4, durationMs = 3_000, videoTracks = listOf(video),
        audioTracks = listOf(audio), exact = true,
    )
    fun seek(position: Long, missing: Set<Int>) = computeContinuousPlayable(
        position, 3_000, media, 0, 6L * piece, piece, { it !in missing }, requireLeadingKeyframe = true,
    )

    val cached = seek(1_000, setOf(0, 3))
    assertEquals(2_000L, cached.playableMs)
    check(cached.blockingPiece == null && cached.blockingRole == null)
    assertEquals(0L, seek(999, setOf(0, 3)).playableMs)
    // A seek between keyframes still needs video piece 1, but not audio that ended at 2s.
    assertEquals(1_000L, seek(2_000, setOf(0, 3, 4)).playableMs)
    val missingKeyframe = seek(2_000, setOf(1))
    assertEquals(0L, missingKeyframe.playableMs)
    assertEquals(PieceTrackRole.VIDEO, missingKeyframe.blockingRole)
    assertEquals(1, missingKeyframe.blockingPiece)
    val missingAudio = seek(1_000, setOf(0, 3, 4))
    assertEquals(PieceTrackRole.AUDIO, missingAudio.blockingRole)
    assertEquals(4, missingAudio.blockingPiece)
}

internal fun thinsDenseKeyframeIndexEvenly() = runBlocking {
    val total = 60_000
    fun ints(vararg values: Int): ByteArray =
        ByteBuffer.allocate(values.size * 4).apply { values.forEach(::putInt) }.array()
    fun box(id: String, vararg parts: ByteArray): ByteArray =
        ints(8 + parts.sumOf { it.size }) + id.toByteArray(Charsets.US_ASCII) + parts.reduce(ByteArray::plus)
    val sampleTable = box("stbl",
        box("stco", ints(0, 1, 8)),
        box("stsc", ints(0, 1, 1, total, 1)),
        box("stsz", ints(0, 1, total)),
        box("stts", ints(0, 1, total, 1000)),
        box("stss", ints(0, total, *IntArray(total) { it + 1 })),
    )
    val mp4 = box("mdat", ByteArray(total)) + box("moov", box("trak", box("mdia",
        box("mdhd", ints(0, 0, 0, 1000, 4000)),
        box("hdlr", ints(0, 0), "vide".toByteArray()),
        box("minf", sampleTable),
    )))
    val points = ContainerSeekIndex(mp4.size.toLong()) { offset, length ->
        mp4.copyOfRange(offset.toInt(), offset.toInt() + length)
    }.load("mp4")
    check(points.size in 2..24_000) { "points=${points.size}" }
    assertEquals(ByteTimePoint(8, 0), points.first())
    assertEquals(ByteTimePoint(8L + total - 1, (total - 1) * 1000L), points.last())
    check(points.zipWithNext().all { (a, b) -> a.offset < b.offset && a.timeMs < b.timeMs })
}

internal fun samplingKeepsBothAxesStrictlyMonotonic() {
    val mapping = PlaybackByteTime()
    for (i in 0 until 2_000) mapping.addSample(10L * (i + 1), 600L * (i + 1))
    val samples = mapping.sampleSnapshot()
    check(samples.size in 2..512) { "size=${samples.size}" }
    check(samples.zipWithNext().all { (a, b) -> a.offset < b.offset && a.timeMs < b.timeMs })
    assertEquals(ByteTimePoint(20_000, 1_200_000), samples.last())
    val sparse = PlaybackByteTime()
    sparse.addSample(10, 1_000, 5_120_000)
    sparse.addSample(20, 5_000, 5_120_000) // Closer than duration / 512 = 10 s.
    sparse.addSample(30, 12_000, 5_120_000)
    assertEquals(listOf(ByteTimePoint(10, 1_000), ByteTimePoint(30, 12_000)), sparse.sampleSnapshot())
}

internal fun snapSegmentsTrimPieceAndUseKeyframe() {
    fun near(a: Float, b: Float) = kotlin.math.abs(a - b) < 1e-4f
    val indexed = PlaybackByteTime()
    indexed.installIndex(listOf(ByteTimePoint(200, 2_000), ByteTimePoint(500, 5_000), ByteTimePoint(800, 8_000)))
    val inner = indexed.ranges(listOf(CachedRangeSegment(.2f, .6f)), 1000, 10_000, pieceBytes = 50)
    check(!inner.estimated && inner.snapSegments?.size == 1)
    check(near(inner.snapSegments!![0].startFraction, .2f) && near(inner.snapSegments!![0].endFraction, .55f))
    val toEnd = indexed.ranges(listOf(CachedRangeSegment(.75f, 1f)), 1000, 10_000, pieceBytes = 50)
    check(toEnd.snapSegments?.size == 1)
    check(near(toEnd.snapSegments!![0].startFraction, .8f) && near(toEnd.snapSegments!![0].endFraction, 1f))
    val noKeyframe = indexed.ranges(listOf(CachedRangeSegment(.85f, .95f)), 1000, 10_000, pieceBytes = 50)
    check(noKeyframe.segments.size == 1 && noKeyframe.snapSegments?.isEmpty() == true)
    val tiny = indexed.ranges(listOf(CachedRangeSegment(.2f, .22f)), 1000, 10_000, pieceBytes = 50)
    check(tiny.segments.size == 1 && tiny.snapSegments?.isEmpty() == true)
    // Unknown piece length is "unknown" (null), not "known, nothing safe" (empty list).
    check(indexed.ranges(listOf(CachedRangeSegment(.2f, .6f)), 1000, 10_000).snapSegments == null)
    check(PlaybackByteTime().ranges(listOf(CachedRangeSegment(.2f, .6f)), 1000, 10_000).snapSegments == null)
    check(PlaybackByteTime().ranges(listOf(CachedRangeSegment(.2f, .6f)), 1000, null).snapSegments == null)
    check(PlaybackByteTime().ranges(listOf(CachedRangeSegment(.2f, .6f)), 1000, null, pieceBytes = 50).snapSegments?.size == 1)

    val sampled = PlaybackByteTime()
    sampled.addSample(200, 2_000)
    sampled.addSample(800, 8_000)
    val fromSamples = sampled.ranges(listOf(CachedRangeSegment(.2f, .6f)), 1000, 10_000, pieceBytes = 50)
    check(fromSamples.estimated && fromSamples.snapSegments?.size == 1)
    check(near(fromSamples.snapSegments!![0].startFraction, .25f) && near(fromSamples.snapSegments!![0].endFraction, .55f))

    val bare = PlaybackByteTime().ranges(listOf(CachedRangeSegment(.2f, .6f)), 1000, 10_000, pieceBytes = 50)
    check(bare.estimated && bare.snapSegments?.size == 1)
    check(near(bare.snapSegments!![0].startFraction, .25f) && near(bare.snapSegments!![0].endFraction, .55f))
}

internal fun offsetAtInvertsTimeInterpolation() {
    val mapping = PlaybackByteTime()
    check(mapping.offsetAt(5_000, 1_000, null) == null)
    check(mapping.offsetAt(2_500, 1_000, 10_000) == 250L)
    mapping.installIndex(listOf(ByteTimePoint(200, 2_000), ByteTimePoint(800, 8_000)))
    check(mapping.offsetAt(2_000, 1_000, 10_000) == 200L)
    check(mapping.offsetAt(5_000, 1_000, 10_000) == 500L)
    var previous = -1L
    for (t in 0..10_000L step 250) {
        val offset = mapping.offsetAt(t, 1_000, 10_000) ?: error("offset missing at $t")
        check(offset >= previous && offset in 0..999) { "offset=$offset at $t" }
        previous = offset
    }
    val forward = mapping.ranges(listOf(CachedRangeSegment(.5f, .9f)), 1000, 10_000)
    val timeMs = (forward.segments[0].startFraction * 10_000).toLong()
    check(mapping.offsetAt(timeMs, 1_000, 10_000) == 500L)
    val sampled = PlaybackByteTime()
    sampled.addSample(200, 2_000)
    check(sampled.offsetAt(1_000, 1_000, null) == 100L)
    check(sampled.offsetAt(9_000, 1_000, null) == 200L)
}

/**
 * Synthetic MP4 fixture reproducing Sample A (1,945,890,842 B, 2 MiB pieces, 2-entry elst with 42 ms empty edit,
 * tail moov, and 10 nearest sync samples landing on pieces [0, 92, 185, 277, 370, 462, 555, 647, 740, 833]),
 * plus VBR, multi-piece spanning, corrupt elst fallback, and MKV cluster fallback.
 */
internal fun containerIndexHandlesTwoEntryElstSampleAAndFallbacks() = runBlocking {
    fun ints(vararg values: Int): ByteArray =
        ByteBuffer.allocate(values.size * 4).apply { values.forEach(::putInt) }.array()
    fun longs(vararg values: Long): ByteArray =
        ByteBuffer.allocate(values.size * 8).apply { values.forEach(::putLong) }.array()
    fun box(id: String, vararg parts: ByteArray): ByteArray {
        val body = parts.fold(ByteArray(0), ByteArray::plus)
        return ints(8 + body.size) + id.toByteArray(Charsets.US_ASCII) + body
    }

    val pieceSize = 2L * 1024 * 1024 // 2 MiB
    val fileSize = 1_945_890_842L
    val expectedPieces = intArrayOf(0, 92, 185, 277, 370, 462, 555, 647, 740, 833)
    val durationMs = 5_629_600L // slot 4 = 0.4 * 5629.6s = 2251.840s
    // Place 10 keyframes right at expectedPieces; slot 4 is 2252.292s with size 21,388 B in piece 370.
    val syncTimesMs = longArrayOf(
        42L, 563_000L, 1_126_000L, 1_689_000L, 2_252_292L,
        2_815_000L, 3_378_000L, 3_941_000L, 4_504_000L, 5_067_000L,
    )
    // Durations in mdhd timescale=1000 (after subtracting 42ms empty edit in mvhd timescale=1000).
    val mediaTimes = syncTimesMs.map { (it - 42L).coerceAtLeast(0L) }
    val sttsEntries = IntArray(mediaTimes.size * 2).apply {
        for (i in mediaTimes.indices) {
            val dur = if (i + 1 < mediaTimes.size) (mediaTimes[i + 1] - mediaTimes[i]).toInt() else 562_600
            this[i * 2] = 1
            this[i * 2 + 1] = dur
        }
    }
    val chunkOffsets = LongArray(expectedPieces.size) { i ->
        if (i == 0) 1024L else expectedPieces[i] * pieceSize + 4096L
    }
    val sampleSizes = IntArray(expectedPieces.size) { i -> if (i == 4) 21_388 else 32_768 }

    val videoStbl = box(
        "stbl",
        box("co64", ints(0, chunkOffsets.size), longs(*chunkOffsets)),
        box("stsc", ints(0, 1, 1, 1, 1)),
        box("stsz", ints(0, 0, sampleSizes.size, *sampleSizes)),
        box("stts", ints(0, mediaTimes.size, *sttsEntries)),
        box("stss", ints(0, expectedPieces.size, *IntArray(expectedPieces.size) { it + 1 })),
    )
    // 2-entry elst: entry 0 = empty edit 42ms in mvhd timescale (1000); entry 1 = normal play from media_time=0.
    val twoEntryElst = box(
        "elst",
        ints(0, 2, 42, -1, 0x10000, durationMs.toInt(), 0, 0x10000),
    )
    val moov = box(
        "moov",
        box("mvhd", ints(0, 0, 0, 1000, durationMs.toInt())),
        box(
            "trak",
            box("tkhd", ints(0, 0, 0, 1, 0, durationMs.toInt())),
            box("edts", twoEntryElst),
            box(
                "mdia",
                box("mdhd", ints(0, 0, 0, 1000, durationMs.toInt())),
                box("hdlr", ints(0, 0), "vide".toByteArray()),
                box("minf", videoStbl),
            ),
        ),
    )
    val moovStart = fileSize - moov.size
    val ftyp = box("ftyp", "isom".toByteArray(), ints(0))
    val mdatHeader = ints(1) + "mdat".toByteArray() + longs(moovStart - ftyp.size)
    val sparseReader: suspend (Long, Int) -> ByteArray = { offset, count ->
        val out = ByteArray(count)
        fun overlay(base: Long, src: ByteArray) {
            val start = maxOf(offset, base)
            val end = minOf(offset + count, base + src.size)
            if (start < end) {
                src.copyInto(out, (start - offset).toInt(), (start - base).toInt(), (end - base).toInt())
            }
        }
        overlay(0L, ftyp)
        overlay(ftyp.size.toLong(), mdatHeader)
        overlay(moovStart, moov)
        out
    }

    val index = ContainerSeekIndex(fileSize, sparseReader).loadMedia("mp4")
    check(index != null && index.exact && index.primaryVideo != null)
    val video = index.primaryVideo!!
    assertEquals(10, video.syncCount)
    val actualPieces = (0 until 10).map { slot ->
        val targetMs = (durationMs * slot) / 10L
        val sync = requireNotNull(video.nearestSync(targetMs))
        (sync.byteOffset / pieceSize).toInt()
    }
    assertEquals(expectedPieces.toList(), actualPieces)
    // Slot 4 nearest sync sample is 2252.292s, size 21,388 B, in piece 370.
    val slot4 = requireNotNull(video.nearestSync(2_251_840L))
    assertEquals(2_252_292L, slot4.timeRangeMs.first)
    assertEquals(21_388L, slot4.byteLength)
    assertEquals(370, (slot4.byteOffset / pieceSize).toInt())
    // Playback seek picks keyframe at or before target (<= 2251.840s -> slot 3 at 1689s).
    val seekBefore = requireNotNull(video.seekKeyframeAtOrBefore(2_251_840L))
    assertEquals(1_689_000L, seekBefore.timeRangeMs.first)

    // Complex/unknown-rate elst must fall back explicitly (null).
    val badRateElst = box("elst", ints(0, 1, 1000, 0, 0x20000))
    val badMoov = box(
        "moov",
        box("mvhd", ints(0, 0, 0, 1000, 4000)),
        box(
            "trak",
            box("edts", badRateElst),
            box(
                "mdia",
                box("mdhd", ints(0, 0, 0, 1000, 4000)),
                box("hdlr", ints(0, 0), "vide".toByteArray()),
                box("minf", box("stbl", box("stco", ints(0, 1, 8)), box("stsc", ints(0, 1, 1, 1, 1)),
                    box("stsz", ints(0, 4, 1)), box("stts", ints(0, 1, 1, 1000)))),
            ),
        ),
    )
    val badMp4 = box("mdat", ByteArray(16)) + badMoov
    val badIndex = ContainerSeekIndex(badMp4.size.toLong()) { off, len ->
        badMp4.copyOfRange(off.toInt(), off.toInt() + len)
    }.loadMedia("mp4")
    assertEquals(null, badIndex)

    // MKV Cues cluster fallback: exact == false, isClusterOnly == true.
    fun element(id: String, vararg parts: ByteArray): ByteArray {
        val bytes = parts.fold(ByteArray(0), ByteArray::plus)
        return id.chunked(2).map { it.toInt(16).toByte() }.toByteArray() + byteArrayOf((128 + bytes.size).toByte()) + bytes
    }
    fun uint(id: String, value: Int) = element(id, byteArrayOf(value.toByte()))
    fun cue(ticks: Int, cluster: Int) = element("bb", uint("b3", ticks), element("b7", uint("f7", 1), uint("f1", cluster)))
    val mkv = element("1a45dfa3") + element("18538067",
        element("1549a966"),
        element("1654ae6b", element("ae", uint("d7", 1), uint("83", 1))),
        element("1c53bb6b", cue(5, 5), cue(75, 20)),
    )
    val mkvIndex = ContainerSeekIndex(mkv.size.toLong()) { off, len ->
        mkv.copyOfRange(off.toInt(), off.toInt() + len)
    }.loadMedia("mkv")
    check(mkvIndex != null && !mkvIndex.exact && mkvIndex.primaryVideo?.isClusterOnly == true)
}

internal fun verifiedTailNeedsExactCoverageOfRemainingPlayback() {
    val tail = ContinuousPlayableResult(2_000, false, 60_000, 60_000, null, null)
    check(tail.coversEnd(58_000, 60_000))
    check(!tail.coversEnd(57_999, 60_000))
    check(!tail.coversEnd(58_000, null))
    check(!tail.coversEnd(58_000, 0))
    check(!tail.copy(estimated = true).coversEnd(58_000, 60_000))
    check(!tail.copy(playableMs = null).coversEnd(58_000, 60_000))
    check(!tail.copy(blockingRole = PieceTrackRole.AUDIO, blockingPiece = 17).coversEnd(58_000, 60_000))
}

internal fun continuousPlayableTruncatesAtAudioGapAndCoversKeyframeOnSeek() {
    val mib = 1024 * 1024
    val fileSize = 600L * mib
    // Synthetic Sample B style layout: video in pieces 334..341, audio in pieces 474..483 over 546s..556s.
    val videoTrack = ContainerTrackIndex(
        trackId = 1,
        type = ContainerTrackType.VIDEO,
        durationMs = 600_000L,
        syncTimesMs = longArrayOf(544_000L, 548_000L, 552_000L, 556_000L),
        syncOffsets = longArrayOf(333L * mib, 335L * mib, 338L * mib, 341L * mib),
        syncLengths = intArrayOf(64_000, 64_000, 64_000, 64_000),
        segStartMs = longArrayOf(544_000L, 546_000L, 548_000L, 550_000L, 552_000L, 554_000L),
        segEndMs = longArrayOf(546_000L, 548_000L, 550_000L, 552_000L, 554_000L, 556_000L),
        segOffsets = longArrayOf(333L * mib, 334L * mib, 335L * mib, 336L * mib, 338L * mib, 340L * mib),
        segLengths = intArrayOf(mib, mib, mib, mib, mib, mib),
    )
    val audioTrack = ContainerTrackIndex(
        trackId = 2,
        type = ContainerTrackType.AUDIO,
        durationMs = 600_000L,
        syncTimesMs = LongArray(0),
        syncOffsets = LongArray(0),
        syncLengths = IntArray(0),
        segStartMs = longArrayOf(546_000L, 548_000L, 550_000L, 552_000L, 554_000L),
        segEndMs = longArrayOf(548_000L, 550_000L, 552_000L, 554_000L, 556_000L),
        segOffsets = longArrayOf(474L * mib, 475L * mib, 477L * mib, 479L * mib, 481L * mib),
        segLengths = intArrayOf(48_000, 48_000, 48_000, 48_000, 48_000),
    )
    val media = ContainerMediaIndex(
        container = IndexedContainer.MP4,
        durationMs = 600_000L,
        videoTracks = listOf(videoTrack),
        audioTracks = listOf(audioTrack),
        exact = true,
    )

    // Video pieces 333..341 ALL verified, but audio piece 477 (at 550s) is missing!
    val verifiedMissing477 = ((333..341).toSet() + setOf(474, 475, 479, 481))
    val res = computeContinuousPlayable(
        positionMs = 547_000L,
        durationMs = 600_000L,
        mediaIndex = media,
        fileOffset = 0L,
        fileSize = fileSize,
        pieceLength = mib,
        isVerified = { it in verifiedMissing477 },
    )
    assertEquals(3_000L, res.playableMs) // truncated at 550s audio gap, NOT 556s video end!
    assertEquals(PieceTrackRole.AUDIO, res.blockingRole)
    assertEquals(477, res.blockingPiece)
    check(!res.estimated)

    // Video-only (no audio track): uses full video contiguous range through 556s.
    val videoOnly = media.copy(audioTracks = emptyList())
    val voRes = computeContinuousPlayable(
        positionMs = 547_000L,
        durationMs = 600_000L,
        mediaIndex = videoOnly,
        fileOffset = 0L,
        fileSize = fileSize,
        pieceLength = mib,
        isVerified = { it in (333..341) },
    )
    check((voRes.playableMs ?: 0L) >= 9_000L)

    // On seek (requireLeadingKeyframe = true), missing preceding keyframe piece 333 truncates to 0!
    val seekMissingKf = computeContinuousPlayable(
        positionMs = 547_000L,
        durationMs = 600_000L,
        mediaIndex = media,
        fileOffset = 0L,
        fileSize = fileSize,
        pieceLength = mib,
        isVerified = { it in ((334..341).toSet() + setOf(474, 475, 477, 479, 481)) },
        requireLeadingKeyframe = true,
    )
    assertEquals(0L, seekMissingKf.playableMs)
    assertEquals(PieceTrackRole.VIDEO, seekMissingKf.blockingRole)
    assertEquals(333, seekMissingKf.blockingPiece)

    // Snap segment filtering excludes the 550s..552s audio gap even when video is cached!
    val filteredSnap = filterSnapSegmentsByAudio(
        snapSegments = listOf(CachedRangeSegment(546f / 600f, 556f / 600f)),
        durationMs = 600_000L,
        mediaIndex = media,
        fileOffset = 0L,
        fileSize = fileSize,
        pieceLength = mib,
        isVerified = { it in verifiedMissing477 },
    )
    check(filteredSnap != null && filteredSnap.size == 2)
    check(filteredSnap[0].endFraction <= 550f / 600f + 1e-4f)
    check(filteredSnap[1].startFraction >= 552f / 600f - 1e-4f)
}
