package com.btplayer.app.engine.preview

import com.btplayer.app.engine.assertEquals
import kotlinx.coroutines.runBlocking

internal fun splitPreviewSamplingPreservesPreviousOutput() = runBlocking {
    val count = 4
    val size = 1003L
    val duration = 4_000_003L
    data class Scenario(val size: Long?, val duration: Long?, val exhaust: Boolean)
    data class Output(
        val requests: List<Triple<Int, Long, Long?>>,
        val planned: List<Long>,
        val frames: List<Long>,
        val pauses: Int,
        val complete: Boolean,
    )

    suspend fun sample(scenario: Scenario, beforeSplit: Boolean): Output {
        val requests = mutableListOf<Triple<Int, Long, Long?>>()
        var planned = emptyList<Long>()
        val frames = mutableListOf<Long>()
        val selection = PreviewFrameSelection()
        val oldPts = mutableSetOf<Long>()
        val oldSignatures = mutableSetOf<Long>()
        var polls = 0
        var pauses = 0
        var misses = 0
        val framePts = listOf(5000L, 5000L, 3000L, 9000L)
        val frameSignatures = listOf(1L, 2L, 1L, 4L)
        fun decode(index: Int, time: Long, offset: Long?) {
            requests.add(Triple(index, time, offset))
            if (index == 3 && scenario.duration == null) {
                misses++
                return
            }
            val pts = framePts[index]
            val signature = frameSignatures[index]
            val accepted = if (beforeSplit) oldPts.add(pts) && oldSignatures.add(signature)
                else selection.accept(pts) { signature }
            if (accepted) {
                frames.add(pts / 1000)
                frames.sort()
            }
        }
        fun buffer(offsets: Collection<Long>): PreviewSampleBuffer = when (polls++) {
            0 -> PreviewSampleBuffer(offsets.filterTo(mutableSetOf()) { it == 501L }, false, true)
            1 -> PreviewSampleBuffer(emptySet(), scenario.exhaust, !scenario.exhaust)
            else -> PreviewSampleBuffer(offsets.toSet(), false, false)
        }
        val allAttempted: Boolean
        if (beforeSplit) {
            // FramePreviewEngine.run before the split, with deterministic I/O and decoder callbacks.
            fun point(length: Long, index: Int) = (length / count) * index + (length % count) * index / count
            fun decodeAt(index: Int) = decode(index, scenario.duration?.let { point(it, index) } ?: index * 1_000_000L,
                scenario.size?.let { point(it, index) })
            if (scenario.size == null || scenario.duration == null) {
                for (index in 0 until count) decodeAt(index)
                allAttempted = true
            } else {
                val pending = (0 until count).associateWith { point(scenario.size, it) }.toMutableMap()
                fun decodeReady(ready: Set<Long>) {
                    for ((index, offset) in pending.toList()) {
                        if (offset in ready) {
                            pending.remove(index)
                            decodeAt(index)
                        }
                    }
                }
                planned = pending.values.toList()
                decodeReady(buffer(pending.values).ready)
                while (pending.isNotEmpty()) {
                    val state = buffer(pending.values)
                    if (state.ready.isNotEmpty()) decodeReady(state.ready)
                    else if (state.budgetExhausted && !state.waitingForPlan) break
                    else pauses++
                }
                allAttempted = pending.isEmpty()
            }
        } else {
            allAttempted = takePreviewSamples(
                count, scenario.size, scenario.duration, { planned = it }, { offsets, _ -> buffer(offsets) },
                onReady = {}, awaitMore = { pauses++ }, decode = ::decode,
            )
        }
        val complete = if (beforeSplit) frames.size == count || (allAttempted && frames.isNotEmpty() && misses == 0)
            else previewSamplesComplete(frames.size, count, allAttempted, frameFailed = false, misses, readFailed = false)
        return Output(requests, planned, frames, pauses, complete)
    }

    for (scenario in listOf(Scenario(null, duration, false), Scenario(size, null, false),
        Scenario(size, duration, false), Scenario(size, duration, true))
    ) {
        assertEquals(sample(scenario, beforeSplit = true), sample(scenario, beforeSplit = false))
    }
    val progressive = sample(Scenario(size, duration, false), beforeSplit = false)
    assertEquals(listOf(2, 0, 1, 3), progressive.requests.map { it.first })
    assertEquals(listOf(3L, 9L), progressive.frames)
    check(progressive.complete && progressive.pauses == 1)
    val budget = sample(Scenario(size, duration, true), beforeSplit = false)
    assertEquals(listOf(3L), budget.frames)
    check(!budget.complete)
}
