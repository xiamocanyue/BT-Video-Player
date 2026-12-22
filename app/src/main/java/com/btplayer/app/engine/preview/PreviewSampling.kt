package com.btplayer.app.engine.preview

import com.btplayer.app.core.model.PreviewSlotState
import com.btplayer.app.core.model.PreviewSlotStatus
import com.btplayer.app.engine.bt.PieceLocation
import com.btplayer.app.engine.player.ContainerMediaIndex

internal fun previewSamplePoint(length: Long, index: Int, count: Int) =
    (length / count) * index + (length % count) * index / count

internal data class PreviewSampleBuffer(
    val ready: Set<Long>,
    val budgetExhausted: Boolean,
    val waitingForPlan: Boolean,
)

/** Per-slot planned pieces mapped from container keyframe index (or proportional fallback). */
internal data class PreviewSlotPlan(
    val slotIndex: Int,
    val requestUs: Long,
    val plannedOffset: Long,
    val plannedPieces: List<Int>,
    val speculativePieces: List<Int> = emptyList(),
    val exact: Boolean = false,
)

internal sealed interface PreviewSlotOutcome {
    data class Succeeded(val actualPieces: List<Int> = emptyList()) : PreviewSlotOutcome
    data class YieldedMissing(val missingPieces: List<Int>, val actualPieces: List<Int> = emptyList()) : PreviewSlotOutcome
    data class RetryableError(val detail: String, val actualPieces: List<Int> = emptyList()) : PreviewSlotOutcome
    data class TerminalError(val detail: String, val actualPieces: List<Int> = emptyList()) : PreviewSlotOutcome
    data object BudgetExhausted : PreviewSlotOutcome
}

internal data class PreviewSlotsBufferState(
    val verifiedPieces: Set<Int>,
    val budgetExhausted: Boolean,
    val waitingForPlan: Boolean,
)

internal data class PreviewSlotsRunResult(
    val allAttempted: Boolean,
    val budgetExhausted: Boolean,
    val finalStates: List<PreviewSlotState>,
    val terminalFailures: Int,
)

/**
 * Builds 10-slot piece plans from [mediaIndex] when available, otherwise falls back to proportional
 * byte estimation. Maps `fileOffset + sampleOffset .. fileOffset + sampleOffset + length - 1` into
 * deduplicated torrent pieces so multi-piece keyframes require all spanning pieces before marking ready.
 */
internal fun planPreviewSlots(
    count: Int,
    fileOffset: Long,
    fileSize: Long,
    pieceLength: Int,
    durationUs: Long?,
    mediaIndex: ContainerMediaIndex?,
    cachedIndices: Set<Int> = emptySet(),
): List<PreviewSlotPlan> {
    if (count <= 0 || fileSize <= 0L || pieceLength <= 0) return emptyList()
    val lastFilePiece = PieceLocation.map(fileOffset, fileSize - 1L, pieceLength).index
    val video = mediaIndex?.primaryVideo
    val effectiveDurationUs = durationUs?.takeIf { it > 0L }
        ?: mediaIndex?.durationMs?.takeIf { it > 0L }?.times(1_000L)
    return (0 until count).map { slot ->
        val requestUs = effectiveDurationUs?.let { previewSamplePoint(it, slot, count) } ?: (slot * 1_000_000L)
        val sync = if (effectiveDurationUs != null) video?.nearestSync(requestUs / 1_000L) else null
        if (sync != null) {
            val startOff = sync.byteOffset.coerceIn(0L, fileSize - 1L)
            val endOff = (startOff + sync.byteLength.coerceAtLeast(1L) - 1L).coerceIn(startOff, fileSize - 1L)
            val firstPiece = PieceLocation.map(fileOffset, startOff, pieceLength).index
            val lastPiece = PieceLocation.map(fileOffset, endOff, pieceLength).index
            val exactPieces = (firstPiece..lastPiece).toList()
            PreviewSlotPlan(
                slotIndex = slot,
                requestUs = requestUs,
                plannedOffset = startOff,
                plannedPieces = exactPieces,
                speculativePieces = emptyList(),
                exact = mediaIndex?.exact == true,
            )
        } else {
            val approxOff = previewSamplePoint(fileSize, slot, count).coerceIn(0L, fileSize - 1L)
            val mainPiece = PieceLocation.map(fileOffset, approxOff, pieceLength).index
            val neighbor = if (mainPiece < lastFilePiece) listOf(mainPiece + 1) else emptyList()
            PreviewSlotPlan(
                slotIndex = slot,
                requestUs = requestUs,
                plannedOffset = approxOff,
                plannedPieces = listOf(mainPiece),
                speculativePieces = neighbor,
                exact = false,
            )
        }
    }.filterNot { it.slotIndex in cachedIndices }
}

/**
 * Ready-order per-slot preview scheduler.
 *
 * - Keeps every slot in an explicit state machine (`PENDING_PIECES -> READY -> DECODING -> SUCCEEDED / RETRYABLE / TERMINAL`).
 * - Only removes a slot from the active set on `SUCCEEDED` or `TERMINAL`.
 * - Ready slots always jump ahead of blocked/missing slots.
 * - A slot that yields on unverified pieces merges the true missing pieces, backs off independently,
 *   and has its own retry cap that progress on other slots cannot reset.
 */
internal suspend fun runPreviewSlotScheduler(
    targetCount: Int,
    slotPlans: List<PreviewSlotPlan>,
    cachedIndices: Set<Int>,
    updatePlan: suspend (activeSlots: List<PreviewSlotPlan>) -> Unit,
    readBuffer: suspend (requiredPieces: Set<Int>, publish: Boolean) -> PreviewSlotsBufferState,
    onStatesChanged: (List<PreviewSlotState>) -> Unit,
    onReady: () -> Unit,
    awaitMore: suspend () -> Unit,
    decode: suspend (slot: PreviewSlotPlan) -> PreviewSlotOutcome,
    nowMs: () -> Long = System::currentTimeMillis,
    maxSlotRetries: Int = DEFAULT_MAX_SLOT_RETRIES,
    backoffMs: LongArray = DEFAULT_RETRY_BACKOFF_MS,
): PreviewSlotsRunResult {
    class MutableSlot(
        val slotIndex: Int,
        val requestUs: Long,
        var plannedOffset: Long,
        val requiredPieces: LinkedHashSet<Int>,
        val speculativePieces: List<Int>,
        val exact: Boolean,
        var status: PreviewSlotStatus,
    ) {
        var attempts: Int = 0
        var decodeFailures: Int = 0
        var yieldCount: Int = 0
        var nextRetryAtMs: Long = 0L

        fun toPlan() = PreviewSlotPlan(
            slotIndex = slotIndex,
            requestUs = requestUs,
            plannedOffset = plannedOffset,
            plannedPieces = requiredPieces.toList(),
            speculativePieces = speculativePieces,
            exact = exact,
        )

        fun toState(verified: Set<Int>) = PreviewSlotState(
            slotIndex = slotIndex,
            status = status,
            targetMs = requestUs / 1_000L,
            plannedPieces = requiredPieces.toList(),
            missingPieces = if (status == PreviewSlotStatus.SUCCEEDED) emptyList()
            else requiredPieces.filter { it !in verified },
            attempts = attempts,
            yieldCount = yieldCount,
        )
    }

    val planByIndex = slotPlans.associateBy { it.slotIndex }
    val allSlots = (0 until targetCount).map { idx ->
        val plan = planByIndex[idx]
        val isCached = idx in cachedIndices
        MutableSlot(
            slotIndex = idx,
            requestUs = plan?.requestUs ?: (idx * 1_000_000L),
            plannedOffset = plan?.plannedOffset ?: 0L,
            requiredPieces = LinkedHashSet(plan?.plannedPieces.orEmpty()),
            speculativePieces = plan?.speculativePieces.orEmpty(),
            exact = plan?.exact == true,
            status = when {
                isCached -> PreviewSlotStatus.SUCCEEDED
                plan == null -> PreviewSlotStatus.TERMINAL
                else -> PreviewSlotStatus.PENDING_PIECES
            },
        )
    }

    fun activeSlots(): List<MutableSlot> = allSlots.filter {
        it.status != PreviewSlotStatus.SUCCEEDED && it.status != PreviewSlotStatus.TERMINAL
    }

    fun requiredPieceSet(): Set<Int> = buildSet {
        for (slot in activeSlots()) addAll(slot.requiredPieces)
    }

    var latestVerified = emptySet<Int>()
    fun publishStates() = onStatesChanged(allSlots.map { it.toState(latestVerified) })

    if (activeSlots().isEmpty()) {
        publishStates()
        return PreviewSlotsRunResult(
            allAttempted = true,
            budgetExhausted = false,
            finalStates = allSlots.map { it.toState(latestVerified) },
            terminalFailures = 0,
        )
    }

    updatePlan(activeSlots().map { it.toPlan() })
    var firstCheck = true
    var budgetExhausted = false

    while (activeSlots().isNotEmpty()) {
        val active = activeSlots()
        val buffer = readBuffer(requiredPieceSet(), !firstCheck)
        firstCheck = false
        latestVerified = buffer.verifiedPieces
        val now = nowMs()

        // Refresh READY / PENDING_PIECES / RETRYABLE transitions.
        for (slot in active) {
            val allPiecesReady = slot.requiredPieces.all { it in latestVerified }
            when (slot.status) {
                PreviewSlotStatus.PENDING_PIECES -> {
                    if (allPiecesReady) slot.status = PreviewSlotStatus.READY
                }
                PreviewSlotStatus.RETRYABLE -> {
                    if (allPiecesReady && now >= slot.nextRetryAtMs) {
                        slot.status = PreviewSlotStatus.READY
                    }
                }
                PreviewSlotStatus.READY -> {
                    if (!allPiecesReady) slot.status = PreviewSlotStatus.PENDING_PIECES
                }
                else -> Unit
            }
        }
        publishStates()

        // Give untouched ready slots a chance before spending more time on a failed decode.
        val nextReady = active.firstOrNull { it.status == PreviewSlotStatus.READY && it.decodeFailures == 0 }
            ?: active.firstOrNull { it.status == PreviewSlotStatus.READY }
        if (nextReady != null) {
            onReady()
            nextReady.status = PreviewSlotStatus.DECODING
            nextReady.attempts++
            publishStates()
            when (val outcome = decode(nextReady.toPlan())) {
                is PreviewSlotOutcome.Succeeded -> {
                    nextReady.status = PreviewSlotStatus.SUCCEEDED
                    // Update rolling piece plan so newly freed budget/deadlines move to next pending slots.
                    updatePlan(activeSlots().map { it.toPlan() })
                }
                is PreviewSlotOutcome.YieldedMissing -> {
                    nextReady.yieldCount++
                    val realMissing = outcome.missingPieces.filter { it >= 0 }
                    if (realMissing.isNotEmpty()) {
                        nextReady.requiredPieces.addAll(realMissing)
                    }
                    if (nextReady.attempts >= maxSlotRetries) {
                        nextReady.status = PreviewSlotStatus.TERMINAL
                    } else {
                        val delay = backoffMs[minOf(nextReady.attempts - 1, backoffMs.lastIndex)]
                        nextReady.nextRetryAtMs = nowMs() + delay
                        nextReady.status = PreviewSlotStatus.RETRYABLE
                    }
                    // Immediately push newly discovered real missing pieces to the scheduler.
                    updatePlan(activeSlots().map { it.toPlan() })
                }
                is PreviewSlotOutcome.RetryableError -> {
                    // Give a failed frame one more try. Missing-piece yields have their own longer backoff.
                    nextReady.decodeFailures++
                    if (nextReady.decodeFailures >= 2 || nextReady.attempts >= maxSlotRetries) {
                        nextReady.status = PreviewSlotStatus.TERMINAL
                    } else {
                        val delay = backoffMs[minOf(nextReady.attempts - 1, backoffMs.lastIndex)]
                        nextReady.nextRetryAtMs = nowMs() + delay
                        nextReady.status = PreviewSlotStatus.RETRYABLE
                    }
                    updatePlan(activeSlots().map { it.toPlan() })
                }
                is PreviewSlotOutcome.TerminalError -> {
                    nextReady.status = PreviewSlotStatus.TERMINAL
                    updatePlan(activeSlots().map { it.toPlan() })
                }
                PreviewSlotOutcome.BudgetExhausted -> {
                    budgetExhausted = true
                    nextReady.status = PreviewSlotStatus.TERMINAL
                    for (other in activeSlots()) {
                        if (other.requiredPieces.any { it !in latestVerified }) {
                            other.status = PreviewSlotStatus.TERMINAL
                        }
                    }
                    publishStates()
                    break
                }
            }
            publishStates()
            continue
        }

        // No slot is currently READY. Check if all remaining pending slots are blocked by budget exhaustion.
        val hasRunnableRetry = active.any {
            it.status == PreviewSlotStatus.RETRYABLE && it.requiredPieces.all { p -> p in latestVerified }
        }
        if (buffer.budgetExhausted && !buffer.waitingForPlan && !hasRunnableRetry) {
            budgetExhausted = true
            break
        }
        awaitMore()
    }

    val finalStates = allSlots.map { it.toState(latestVerified) }
    onStatesChanged(finalStates)
    val terminalFailures = allSlots.count { it.status == PreviewSlotStatus.TERMINAL && it.slotIndex !in cachedIndices }
    return PreviewSlotsRunResult(
        allAttempted = !budgetExhausted && activeSlots().isEmpty(),
        budgetExhausted = budgetExhausted,
        finalStates = finalStates,
        terminalFailures = terminalFailures,
    )
}

internal const val DEFAULT_MAX_SLOT_RETRIES = 6
internal val DEFAULT_RETRY_BACKOFF_MS = longArrayOf(500L, 1_000L, 2_000L, 4_000L, 5_000L)

/** Returns whether every sample was attempted. A false result means the byte budget ended sampling. */
internal suspend fun takePreviewSamples(
    count: Int,
    fileSize: Long?,
    durationUs: Long?,
    plan: suspend (List<Long>) -> Unit,
    readBuffer: suspend (Collection<Long>, Boolean) -> PreviewSampleBuffer,
    onReady: () -> Unit,
    awaitMore: suspend () -> Unit,
    decode: suspend (index: Int, requestUs: Long, offset: Long?) -> Unit,
    cachedIndices: Set<Int> = emptySet(),
): Boolean {
    suspend fun take(index: Int, offset: Long?) {
        val request = durationUs?.let { previewSamplePoint(it, index, count) } ?: index * 1_000_000L
        decode(index, request, offset)
    }
    val remaining = (0 until count).filterNot(cachedIndices::contains)
    if (remaining.isEmpty()) return true
    if (fileSize == null || durationUs == null) {
        for (index in remaining) take(index, fileSize?.let { previewSamplePoint(it, index, count) })
        return true
    }
    val pending = remaining.associateWith { previewSamplePoint(fileSize, it, count) }.toMutableMap()
    suspend fun decodeReady(ready: Set<Long>) {
        for ((index, offset) in pending.toList()) {
            if (offset in ready) {
                pending.remove(index)
                take(index, offset)
            }
        }
    }
    plan(pending.values.toList())
    decodeReady(readBuffer(pending.values, false).ready)
    while (pending.isNotEmpty()) {
        val buffer = readBuffer(pending.values, true)
        if (buffer.ready.isNotEmpty()) {
            onReady()
            decodeReady(buffer.ready)
        } else if (buffer.budgetExhausted && !buffer.waitingForPlan) {
            return false
        } else {
            awaitMore()
        }
    }
    return true
}

internal fun previewSamplesComplete(
    frames: Int, target: Int, allAttempted: Boolean, frameFailed: Boolean, missed: Int, readFailed: Boolean,
) = frames == target || (allAttempted && frames > 0 && !frameFailed && missed == 0 && !readFailed)

internal class PreviewFrameSelection {
    private val timestamps = mutableSetOf<Long>()
    private val signatures = mutableSetOf<Long>()

    fun restore(timestamp: Long, signature: Long?) {
        timestamps.add(timestamp)
        if (signature != null) signatures.add(signature)
    }

    fun accept(timestamp: Long, signature: () -> Long): Boolean =
        timestamps.add(timestamp) && signatures.add(signature())
}
