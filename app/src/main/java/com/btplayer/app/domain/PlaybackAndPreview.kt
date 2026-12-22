package com.btplayer.app.domain

import android.net.Uri
import android.view.Surface
import com.btplayer.app.core.model.PieceTrackRole
import com.btplayer.app.core.model.PlaybackTarget
import com.btplayer.app.core.model.PreviewJobState
import com.btplayer.app.core.model.TorrentFileRef
import kotlinx.coroutines.flow.StateFlow

data class CachedRangeSegment(
    val startFraction: Float,
    val endFraction: Float,
)

/**
 * [segments] are drawn on the seek bar. [snapSegments] are the sub-ranges (same time-fraction scale) that are safe to
 * seek into: the right edge is trimmed by one piece and the left edge starts at the first cached keyframe (or one
 * piece in when no keyframe index exists). null means "unknown" (e.g. piece length not known yet): the UI falls back
 * to its own margin. An empty list means "known, but no part of the cached ranges is safe": the UI must not snap.
 */
data class CachedTimeRanges(
    val segments: List<CachedRangeSegment>,
    val estimated: Boolean,
    val snapSegments: List<CachedRangeSegment>? = null,
)

data class PlaybackWaitingReason(
    val role: PieceTrackRole,
    val piece: Int,
    val waitedMs: Long,
)

enum class PlaybackPhase {
    IDLE, OPENING, BUFFERING, PLAYING, PAUSED, ENDED, FAILED;

    // A seek can stall playback without changing what the next play/pause tap should do.
    val offersPauseAction: Boolean get() = this == PLAYING || this == BUFFERING
}

data class PlaybackState(
    val phase: PlaybackPhase = PlaybackPhase.IDLE,
    val target: PlaybackTarget? = null,
    val positionMs: Long = 0,
    val durationMs: Long? = null,
    val error: EngineError? = null,
    val cachedTimeRanges: CachedTimeRanges? = null,
    /** Contiguous verified disk playable duration ahead of [positionMs] across both video & audio (null = unknown). */
    val continuousPlayableMs: Long? = null,
    val continuousPlayableEstimated: Boolean = false,
    /** Separate decoded/demuxer buffer reported by mpv; never summed with [continuousPlayableMs]. */
    val decodedBufferMs: Long? = null,
    val requiredBytesPerSecond: Long? = null,
    val waitingReason: PlaybackWaitingReason? = null,
)

interface PlaybackSessionController {
    val state: StateFlow<PlaybackState>
    suspend fun open(target: PlaybackTarget, resumeAtMs: Long = 0)
    suspend fun attachSurface(surface: Surface, generation: Long)
    suspend fun detachSurface(generation: Long)
    suspend fun setPaused(paused: Boolean)
    suspend fun seekTo(positionMs: Long)
    suspend fun loadSubtitle(uri: Uri)
    suspend fun close()
}

sealed interface PreviewState {
    data object Idle : PreviewState
    data class Running(val job: PreviewJobState) : PreviewState
    data class Finished(val job: PreviewJobState) : PreviewState
    data class Failed(val file: TorrentFileRef, val error: EngineError) : PreviewState
}

interface PreviewEngineApi {
    val state: StateFlow<PreviewState>

    /** Starts one job with at most ten frames. */
    suspend fun start(file: TorrentFileRef, relaxBudget: Boolean = false)

    /** Returns after the native work exits and the preview's runtime reference is released. */
    suspend fun cancel()
}
