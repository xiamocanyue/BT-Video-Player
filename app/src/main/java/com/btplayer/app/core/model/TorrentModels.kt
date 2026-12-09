package com.btplayer.app.core.model

enum class TorrentLifecycle { ADDING, METADATA_PENDING, READY, DELETING, DELETED }
enum class RetentionIntent { EPHEMERAL, PINNED }
enum class UserRunIntent { RUN, PAUSE }
enum class RunBlockReason {
    STORAGE_UNAVAILABLE, INSUFFICIENT_SPACE, WIFI_REQUIRED, FOREGROUND_LIMIT, NETWORK_STOPPED,
}

enum class HashKind(val byteCount: Int) { V1(20), V2(32) }

class TorrentHashAlias(val hashKind: HashKind, hashBytes: ByteArray) {
    private val bytes = hashBytes.copyOf()
    val hashBytes: ByteArray get() = bytes.copyOf()

    init {
        require(bytes.size == hashKind.byteCount)
    }

    override fun equals(other: Any?): Boolean =
        other is TorrentHashAlias && hashKind == other.hashKind && bytes.contentEquals(other.bytes)

    override fun hashCode(): Int = 31 * hashKind.hashCode() + bytes.contentHashCode()
}

data class TorrentRecordSummary(
    val torrentId: String,
    val title: String,
    val lifecycle: TorrentLifecycle,
    val retention: RetentionIntent,
    val userRunIntent: UserRunIntent,
    val storageVolumeId: String,
    val storageGeneration: Long,
    val code: String? = null,
    val coverPath: String? = null,
    val isPrivate: Boolean? = null,
    val runBlockReason: RunBlockReason? = null,
    val errorCode: String? = null,
    val transfer: RuntimeTransferStats? = null,
)

data class TorrentFileRef(val torrentId: String, val fileIndex: Int) {
    init {
        requireManagedSegment(torrentId)
        require(fileIndex >= 0)
    }
}

data class TorrentFileLayout(
    val fileIndex: Int,
    val relativePath: String,
    val sizeBytes: Long,
    val isPadding: Boolean = false,
) {
    init {
        require(fileIndex >= 0 && sizeBytes >= 0)
        require('\\' !in relativePath && '\u0000' !in relativePath)
        require(relativePath.split('/').none { it.isEmpty() || it == "." || it == ".." })
    }
}

data class TorrentFileItem(
    val file: TorrentFileRef,
    val relativePath: String,
    val sizeBytes: Long,
    val isPadding: Boolean,
    val selectedForDownload: Boolean,
    val verifiedBytes: Long? = null,
)

data class ParseDiagnostics(
    val elapsedMs: Long,
    val dhtNodes: Int?,
    val trackerSuccesses: Int,
    val trackerFailures: Int,
    val discoveredPeers: Int,
    val fromPublicCache: Boolean = false,
    val hint: String? = null,
    val connectedPeers: Int = 0,
    val torrentId: String? = null,
    val stillSearching: Boolean = false,
    val canStop: Boolean = false,
)

/** Current engine measurements. Rebuilt in memory after a process restart. */
data class RuntimeTransferStats(
    val selectedBytes: Long? = null,
    val verifiedSelectedBytes: Long? = null,
    val downloadBytesPerSecond: Long = 0,
    val uploadBytesPerSecond: Long = 0,
    val connectedPeers: Int = 0,
)

data class TorrentEngineDiagnostics(
    val incomingConnections: Long = 0,
    val dhtNodes: Int? = null,
    val listenPort: Int? = null,
    val systemAssignedListenPort: Boolean = false,
    val torrents: List<TorrentRuntimeDiagnostics> = emptyList(),
)

data class TorrentRuntimeDiagnostics(
    val torrentId: String,
    val transfer: RuntimeTransferStats,
    val connectedSeeds: Int,
    val swarmPeers: Int?,
    val swarmSeeds: Int?,
    val hasIncoming: Boolean,
    val trackerSuccesses: Int,
    val trackerFailures: Int,
    val focusReasons: Set<TorrentFocusReason>,
    val pauseReason: TorrentPauseReason?,
    val networkBlock: RunBlockReason?,
    val pendingPieceReads: Int,
    val webSeedCount: Int,
)

enum class TorrentFocusReason { PLAYBACK, PROBE, PREVIEW, SETTLING }

enum class TorrentPauseReason { NETWORK_POLICY, USER_PAUSED, COMPLETE, NATIVE_ERROR, NO_DEMAND }

private val managedSegment = Regex("[A-Za-z0-9_-]{1,128}")

internal fun requireManagedSegment(value: String) {
    require(managedSegment.matches(value)) { "Invalid managed path segment" }
}
