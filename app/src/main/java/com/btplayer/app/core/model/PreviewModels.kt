package com.btplayer.app.core.model

import android.net.Uri

data class PreviewFrameItem(val timestampMs: Long, val imageUri: Uri)

enum class PreviewEndReason {
    COMPLETE, BYTE_BUDGET, DEADLINE, PIECE_UNAVAILABLE, CANCELLED, ERROR;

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
)
