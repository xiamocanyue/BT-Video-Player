package com.btplayer.app.engine.preview

import android.net.Uri
import com.btplayer.app.core.model.PreviewFrameItem
import com.btplayer.app.core.model.PreviewSlotStatus
import com.btplayer.app.engine.assertEquals
import com.btplayer.app.engine.player.ContainerMediaIndex
import com.btplayer.app.engine.player.ContainerTrackIndex
import com.btplayer.app.engine.player.ContainerTrackType
import com.btplayer.app.engine.player.IndexedContainer
import com.btplayer.app.ui.preview.mapPreviewFramesToSlots
import kotlinx.coroutines.runBlocking

internal fun restoredSamplesSkipDownloadsAndDuplicateFrames() = runBlocking {
    val selection = PreviewFrameSelection()
    selection.restore(200, 42)
    check(!selection.accept(200) { 43 })
    check(!selection.accept(201) { 42 })
    check(selection.accept(202) { 43 })
    for (size in listOf(null, 1000L)) {
        val decoded = mutableListOf<Int>()
        check(takePreviewSamples(
            4, size, 2_000_000,
            plan = { assertEquals(listOf(250L, 750L), it) },
            readBuffer = { offsets, _ -> PreviewSampleBuffer(offsets.toSet(), false, false) },
            onReady = {}, awaitMore = { error("no waiting") },
            decode = { i, _, _ -> decoded.add(i) },
            cachedIndices = setOf(0, 2),
        ))
        assertEquals(listOf(1, 3), decoded)
    }
}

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

internal fun previewSlotSchedulerSkipsBlockedSlot370AndAutoFillsWhenVerified() = runBlocking {
    val pieceLen = 2 * 1024 * 1024
    val fileSize = 1_945_890_842L
    val expectedPieces = listOf(0, 92, 185, 277, 370, 462, 555, 647, 740, 833)
    val durationMs = 5_629_600L
    // Slot 5 spans two pieces (462..463) to verify multi-piece keyframe mapping & non-zero offset handling.
    val syncTimes = LongArray(10) { i -> (durationMs * i) / 10L + 42L }
    val syncOffsets = LongArray(10) { i ->
        if (i == 5) expectedPieces[i].toLong() * pieceLen + pieceLen - 1024L
        else expectedPieces[i].toLong() * pieceLen + 2048L
    }
    val syncLengths = IntArray(10) { i -> if (i == 4) 21_388 else if (i == 5) 4096 else 16_384 }
    val media = ContainerMediaIndex(
        container = IndexedContainer.MP4,
        durationMs = durationMs,
        videoTracks = listOf(
            ContainerTrackIndex(
                trackId = 1, type = ContainerTrackType.VIDEO, durationMs = durationMs,
                syncTimesMs = syncTimes, syncOffsets = syncOffsets, syncLengths = syncLengths,
                segStartMs = syncTimes, segEndMs = syncTimes, segOffsets = syncOffsets, segLengths = syncLengths,
            ),
        ),
        audioTracks = emptyList(),
        exact = true,
    )

    val plans = planPreviewSlots(10, fileOffset = 0L, fileSize = fileSize, pieceLength = pieceLen,
        durationUs = durationMs * 1_000L, mediaIndex = media, cachedIndices = emptySet())
    assertEquals(expectedPieces, plans.map { it.plannedPieces.first() })
    assertEquals(listOf(462, 463), plans[5].plannedPieces) // multi-piece spanning keyframe!

    // Non-zero fileOffset shifts piece index cleanly.
    val shiftedPlans = planPreviewSlots(10, fileOffset = pieceLen.toLong(), fileSize = fileSize,
        pieceLength = pieceLen, durationUs = durationMs * 1_000L, mediaIndex = media)
    assertEquals(expectedPieces.map { it + 1 }, shiftedPlans.map { it.plannedPieces.first() })

    // Simulate piece 370 (slot 4) blocked initially while all other slots are verified.
    val verified = (expectedPieces.toSet() + 463) - 370
    val liveVerified = verified.toMutableSet()
    val decodedOrder = mutableListOf<Int>()
    var clock = 1_000L
    var waits = 0
    val result = runPreviewSlotScheduler(
        targetCount = 10,
        slotPlans = plans,
        cachedIndices = emptySet(),
        updatePlan = {},
        readBuffer = { req, _ ->
            PreviewSlotsBufferState(req.filterTo(mutableSetOf()) { it in liveVerified }, false, liveVerified.size < 11)
        },
        onStatesChanged = {},
        onReady = {},
        awaitMore = {
            waits++
            clock += 500L
            if (waits == 2) liveVerified.add(370) // piece 370 arrives after other slots already rendered!
        },
        decode = { slot ->
            decodedOrder.add(slot.slotIndex)
            PreviewSlotOutcome.Succeeded(slot.plannedPieces)
        },
        nowMs = { clock },
    )
    check(result.allAttempted && !result.budgetExhausted && result.terminalFailures == 0)
    // All 9 ready slots decoded BEFORE slot 4; slot 4 filled automatically once 370 verified!
    assertEquals(listOf(0, 1, 2, 3, 5, 6, 7, 8, 9, 4), decodedOrder)
    assertEquals(PreviewSlotStatus.SUCCEEDED, result.finalStates[4].status)
}

internal fun previewDecoderFailuresRetryOnlyMissingSlots() = runBlocking {
    for (local in listOf(true, false)) {
        val plans = (0..4).map { index ->
            PreviewSlotPlan(index, index * 1_000_000L, 0L, if (local) emptyList() else listOf(index))
        }
        var clock = 0L
        val order = mutableListOf<Int>()
        val result = runPreviewSlotScheduler(
            targetCount = 5, slotPlans = plans, cachedIndices = setOf(2),
            updatePlan = { slots -> check(slots.none { it.slotIndex == 2 }) },
            readBuffer = { req, _ -> PreviewSlotsBufferState(req, false, false) },
            onStatesChanged = { states -> check(states[2].status == PreviewSlotStatus.SUCCEEDED) },
            onReady = {}, awaitMore = { clock += 500L }, nowMs = { clock },
            decode = { slot ->
                order.add(slot.slotIndex)
                clock += 600L // Even if the backoff has elapsed, try untouched ready slots first.
                when {
                    slot.slotIndex == 0 -> PreviewSlotOutcome.RetryableError("broken frame")
                    slot.slotIndex == 3 && order.count { it == 3 } == 1 -> PreviewSlotOutcome.RetryableError("empty frame")
                    else -> PreviewSlotOutcome.Succeeded()
                }
            },
        )
        assertEquals(listOf(0, 1, 3, 4, 0, 3), order)
        assertEquals(listOf(2, 1, 0, 2, 1), result.finalStates.map { it.attempts })
        check(result.allAttempted && result.terminalFailures == 1)
        check(result.finalStates.first().status == PreviewSlotStatus.TERMINAL)
        check(result.finalStates.drop(1).all { it.status == PreviewSlotStatus.SUCCEEDED })
    }
}

internal fun previewSlotYieldRetryCapIndependentAndFixedSlotMapping() = runBlocking {
    // Slot 0 yields on unexpected missing piece 99; slots 1 & 2 succeed; slot 0's own retry cap must NOT be reset!
    val plans = listOf(
        PreviewSlotPlan(0, 0L, 0L, listOf(0)),
        PreviewSlotPlan(1, 1_000_000L, 100L, listOf(1)),
        PreviewSlotPlan(2, 2_000_000L, 200L, listOf(2)),
    )
    var clock = 0L
    var slot0Attempts = 0
    val result = runPreviewSlotScheduler(
        targetCount = 3,
        slotPlans = plans,
        cachedIndices = emptySet(),
        updatePlan = {},
        readBuffer = { req, _ -> PreviewSlotsBufferState(req, false, false) },
        onStatesChanged = {},
        onReady = {},
        awaitMore = { clock += 1_000L },
        decode = { slot ->
            if (slot.slotIndex == 0) {
                slot0Attempts++
                PreviewSlotOutcome.YieldedMissing(listOf(99))
            } else PreviewSlotOutcome.Succeeded(slot.plannedPieces)
        },
        nowMs = { clock },
        maxSlotRetries = 3,
        backoffMs = longArrayOf(100L, 200L, 400L),
    )
    assertEquals(3, slot0Attempts)
    assertEquals(PreviewSlotStatus.TERMINAL, result.finalStates[0].status)
    assertEquals(PreviewSlotStatus.SUCCEEDED, result.finalStates[1].status)
    assertEquals(PreviewSlotStatus.SUCCEEDED, result.finalStates[2].status)

    // Pinned 10-slot mapping keeps slot 4 empty while slots 0, 1, 2, 5 are populated, and supports legacy manifests.
    val frame0 = PreviewFrameItem(0L, Uri.EMPTY, sampleIndex = 0)
    val frame5 = PreviewFrameItem(5000L, Uri.EMPTY, sampleIndex = 5)
    val legacy = PreviewFrameItem(1000L, Uri.EMPTY, sampleIndex = null)
    val mapped = mapPreviewFramesToSlots(listOf(frame5, frame0), 10)
    assertEquals(frame0, mapped[0])
    assertEquals(null, mapped[1])
    assertEquals(null, mapped[4])
    assertEquals(frame5, mapped[5])
    val mixed = mapPreviewFramesToSlots(listOf(frame5, legacy), 10)
    assertEquals(legacy, mixed[0])
    assertEquals(frame5, mixed[5])
}
