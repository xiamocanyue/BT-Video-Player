package com.btplayer.app.domain

import android.net.Uri
import com.btplayer.app.core.model.ParseDiagnostics
import com.btplayer.app.core.model.RetentionIntent
import com.btplayer.app.core.model.RunBlockReason
import com.btplayer.app.core.model.TorrentEngineDiagnostics
import com.btplayer.app.core.model.TorrentFileLayout
import com.btplayer.app.core.model.TorrentFileRef
import com.btplayer.app.core.model.TorrentLifecycle
import com.btplayer.app.core.model.UserRunIntent
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

data class EngineError(val code: String, val message: String?)
data class HistoryTorrentPlayback(val file: TorrentFileRef, val positionMs: Long)

data class TorrentFileProgressItem(
    val fileIndex: Int,
    val relativePath: String,
    val sizeBytes: Long,
    val isPadding: Boolean,
    val selectedForDownload: Boolean,
    val downloadedBytes: Long,
    val localFilePath: String?,
    val isComplete: Boolean,
)

data class TorrentCardUiModel(
    val torrentId: String,
    val title: String,
    val code: String?,
    val coverPath: String?,
    val lifecycle: TorrentLifecycle,
    val retention: RetentionIntent,
    val userRunIntent: UserRunIntent,
    val selectedBytes: Long?,
    val verifiedSelectedBytes: Long?,
    val downloadedSelectedBytes: Long? = null,
    val downloadBytesPerSecond: Long = 0,
    val runBlock: RunBlockReason? = null,
    val error: EngineError? = null,
    val downloadingForPlaybackWhilePaused: Boolean = false,
    /** True when the task has a selected file, or was cleaned and can be restored. Parse-only records are false. */
    val inDownloadList: Boolean = true,
)

sealed interface TorrentInput {
    data class Magnet(val uri: Uri) : TorrentInput
    data class TorrentDocument(val uri: Uri) : TorrentInput
}

sealed interface TorrentParseState {
    data class Resolving(val diagnostics: ParseDiagnostics) : TorrentParseState
    data class Ready(
        val torrentId: String,
        val files: List<TorrentFileLayout>,
        val isPrivate: Boolean,
        val diagnostics: ParseDiagnostics,
    ) : TorrentParseState
    data class Failed(val error: EngineError, val diagnostics: ParseDiagnostics) : TorrentParseState
}

interface TorrentCoordinatorApi {
    val cards: StateFlow<List<TorrentCardUiModel>>
    val engineDiagnostics: StateFlow<TorrentEngineDiagnostics>

    /** Collecting holds a metadata waiter. Cancelling this collection releases that waiter. */
    fun parse(input: TorrentInput): Flow<TorrentParseState>
    suspend fun stopParse(torrentId: String)
    fun observeFileCachedRanges(file: TorrentFileRef): Flow<List<CachedRangeSegment>>

    suspend fun pinDownload(torrentId: String, selectedFileIndices: Set<Int>)
    suspend fun setFileSelected(torrentId: String, fileIndex: Int, selected: Boolean)
    suspend fun setRunIntent(torrentId: String, intent: UserRunIntent)
    suspend fun pauseAllDownloads()
    suspend fun resumeAllDownloads()
    suspend fun listFiles(torrentId: String): List<TorrentFileProgressItem>
    suspend fun setNetworkStopped(torrentId: String, stopped: Boolean)
    suspend fun cleanVideoData(torrentId: String)
    suspend fun forgetTorrent(torrentId: String)

    /** Deletes only covers no torrent or history row references, and preview frames whose torrent no longer exists. */
    suspend fun clearPreviewAndCoverCache()
    suspend fun readdFromHistory(mediaKey: String): HistoryTorrentPlayback
}
