package com.btplayer.app.engine.player

import com.btplayer.app.domain.CachedRangeSegment
import com.btplayer.app.engine.assertEquals
import java.nio.ByteBuffer
import kotlinx.coroutines.runBlocking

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
    suspend fun read(input: ByteArray, extension: String) =
        ContainerSeekIndex(input.size.toLong()) { offset, length ->
            input.copyOfRange(offset.toInt(), offset.toInt() + length)
        }.load(extension)
    assertEquals(listOf(ByteTimePoint(28, 1_000), ByteTimePoint(100, 2_000)), read(mp4, "mp4"))
    assertEquals(listOf(ByteTimePoint(15, 5), ByteTimePoint(30, 75)), read(mkv, "mkv"))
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
