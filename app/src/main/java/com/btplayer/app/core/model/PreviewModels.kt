package com.btplayer.app.core.model

import android.net.Uri

data class PreviewFrameItem(
    val timestampMs: Long,
    val imageUri: Uri,
    val sampleIndex: Int? = null,
    val contentSignature: Long? = null,
)

enum class PreviewSlotStatus {
    PENDING_PIECES,
    READY,
    DECODING,
    SUCCEEDED,
    RETRYABLE,
    TERMINAL,
}

data class PreviewSlotState(
    val slotIndex: Int,
    val status: PreviewSlotStatus = PreviewSlotStatus.PENDING_PIECES,
    val targetMs: Long? = null,
    val plannedPieces: List<Int> = emptyList(),
    val missingPieces: List<Int> = emptyList(),
    val attempts: Int = 0,
    val yieldCount: Int = 0,
)

data class PreviewSlotTelemetry(
    val slotIndex: Int,
    val requestedAtMs: Long,
    val plannedPieces: List<Int> = emptyList(),
    val actualPieces: List<Int> = emptyList(),
    val hit: Boolean = false,
    val yieldCount: Int = 0,
    val firstPublishedAtMs: Long? = null,
    val uiDisplayedAtMs: Long? = null,
    val uiLoadFailed: Boolean = false,
)

enum class PreviewEndReason {
    COMPLETE, BYTE_BUDGET, DEADLINE, PIECE_UNAVAILABLE, CANCELLED, ERROR, PLAYBACK_ACTIVE;

    companion object {
        val BUDGET_EXHAUSTED: PreviewEndReason = BYTE_BUDGET
        val PIECES_UNAVAILABLE_OR_TIMEOUT: PreviewEndReason = PIECE_UNAVAILABLE
    }
}

data class PreviewJobState(
    val file: TorrentFileRef,
    val frames: List<PreviewFrameItem> = emptyList(),
    val targetCount: Int = 10,
    val budgetBytesUsed: Long = 0,
    val budgetBytesLimit: Long = 32L * 1024 * 1024,
    val endReason: PreviewEndReason? = null,
    val statusHint: String? = null,
    val pieceLengthBytes: Long? = null,
    val unlimitedBudget: Boolean = false,
    val downloadBytesPerSecond: Long = 0L,
    val expandedHeadTailBudgetBytes: Long? = null,
    val waitingForData: Boolean = false,
    val slotStates: List<PreviewSlotState> = emptyList(),
    val slotTelemetry: List<PreviewSlotTelemetry> = emptyList(),
)
