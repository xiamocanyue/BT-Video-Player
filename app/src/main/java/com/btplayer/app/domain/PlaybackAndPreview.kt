package com.btplayer.app.domain

import android.net.Uri
import android.view.Surface
import com.btplayer.app.core.model.PlaybackTarget
import com.btplayer.app.core.model.PreviewJobState
import com.btplayer.app.core.model.TorrentFileRef
import kotlinx.coroutines.flow.StateFlow

data class CachedRangeSegment(
    val startFraction: Float,
    val endFraction: Float,
)

enum class PlaybackPhase { IDLE, OPENING, BUFFERING, PLAYING, PAUSED, ENDED, FAILED }

data class PlaybackState(
    val phase: PlaybackPhase = PlaybackPhase.IDLE,
    val target: PlaybackTarget? = null,
    val positionMs: Long = 0,
    val durationMs: Long? = null,
    val error: EngineError? = null,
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
