package com.btplayer.app.core.model

import java.util.Locale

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
    val download: DownloadDiagnostics = DownloadDiagnostics(),
)

data class PieceRequestRange(
    val pieces: IntRange,
    val priority: Int,
    val deadlineMs: IntRange?,
) {
    override fun toString(): String {
        val range = if (pieces.first == pieces.last) "${pieces.first}" else "${pieces.first}-${pieces.last}"
        val deadline = deadlineMs?.let { if (it.first == it.last) "${it.first}ms" else "${it.first}-${it.last}ms" }
        return "$range:p$priority@${deadline ?: "-"}"
    }
}

enum class PieceTrackRole { VIDEO, AUDIO, PREVIEW, PROBE, UNKNOWN }

enum class PieceWaitResult { WAITING, READY, CANCELLED, TIMEOUT, MISSING, BUDGET }

data class PieceWaitReport(
    val fileIndex: Int,
    val piece: Int,
    val waitedMs: Long,
    val result: PieceWaitResult,
    val role: PieceTrackRole = PieceTrackRole.UNKNOWN,
)

data class TargetPieceDiagnostics(
    val piece: Int,
    val role: PieceTrackRole,
    val priority: Int,
    val deadlineMs: Int?,
    val waitedMs: Long,
    val receivedBlocks: Int,
    val totalBlocks: Int,
    val verified: Boolean,
    /** From libtorrent pieceAvailability(); null means unknown and is never faked with peer/seed counts. */
    val availablePeers: Int? = null,
)

data class DownloadCounters(
    val localWaits: Long = 0,
    val readFailures: Long = 0,
    val slotFullCount: Long = 0,
    val seekCancellations: Long = 0,
)

data class DownloadDiagnostics(
    val verifiedBytes: Long = 0,
    val totalBytes: Long = 0,
    val verifiedPieces: Int = 0,
    val totalPieces: Int = 0,
    val requested: List<PieceRequestRange> = emptyList(),
    val recentWait: PieceWaitReport? = null,
    val waitingFiles: Set<Int> = emptySet(),
    val zeroSpeedMs: Long = 0,
    val targetPieces: List<TargetPieceDiagnostics> = emptyList(),
    val newlyVerifiedTargetBytesPerSec: Long = 0,
    val playableDeltaMsPerSec: Long? = null,
    val counters: DownloadCounters = DownloadCounters(),
    val backgroundThrottleActive: Boolean = false,
    val backgroundThrottleLimitBps: Int? = null,
)

fun TorrentRuntimeDiagnostics?.downloadReport(): String {
    val snapshot = this ?: return "下载诊断\n暂无活动种子数据"
    val transfer = snapshot.transfer
    val download = snapshot.download
    val downMb = String.format(Locale.ROOT, "%.2f", transfer.downloadBytesPerSecond / (1024.0 * 1024.0))
    val targetMb = String.format(Locale.ROOT, "%.2f", download.newlyVerifiedTargetBytesPerSec / (1024.0 * 1024.0))
    return buildString {
        appendLine("下载诊断")
        appendLine("下载 ${transfer.downloadBytesPerSecond} B/s ($downMb MB/s) · 目标校验 $targetMb MB/s · 上传 ${transfer.uploadBytesPerSecond} B/s")
        appendLine("peer ${transfer.connectedPeers} · seed ${snapshot.connectedSeeds}")
        appendLine("已校验 ${download.verifiedBytes}/${download.totalBytes} 字节 · 分片 ${download.verifiedPieces}/${download.totalPieces}")
        appendLine("请求分片 ${download.requested.joinToString().ifEmpty { "无" }}")
        if (download.targetPieces.isNotEmpty()) {
            val summary = download.targetPieces.take(12).joinToString("; ") { t ->
                val roleLabel = when (t.role) {
                    PieceTrackRole.VIDEO -> "视频"
                    PieceTrackRole.AUDIO -> "音频"
                    PieceTrackRole.PREVIEW -> "预览"
                    PieceTrackRole.PROBE -> "索引"
                    PieceTrackRole.UNKNOWN -> "未知"
                }
                val avail = t.availablePeers?.toString() ?: "未知"
                val dl = t.deadlineMs?.let { "${it}ms" } ?: "-"
                val state = if (t.verified) "已校验" else "${t.receivedBlocks}/${t.totalBlocks}块"
                "$roleLabel#${t.piece}:p${t.priority}@$dl($state,等${t.waitedMs}ms,可用$avail)"
            }
            appendLine("目标分片 $summary")
        }
        val c = download.counters
        if (c.localWaits > 0 || c.readFailures > 0 || c.slotFullCount > 0 || c.seekCancellations > 0) {
            appendLine("统计 等待=${c.localWaits} 失败=${c.readFailures} 槽满=${c.slotFullCount} 拖动取消=${c.seekCancellations}")
        }
        if (download.backgroundThrottleActive) {
            val lim = download.backgroundThrottleLimitBps?.let {
                String.format(Locale.ROOT, "%.2f MB/s", it / (1024.0 * 1024.0))
            } ?: "-"
            appendLine("后台协调 限速 $lim")
        }
        val wait = download.recentWait
        if (wait == null) append("最近等待 无") else {
            val result = when (wait.result) {
                PieceWaitResult.WAITING -> "等待中"
                PieceWaitResult.READY -> "已就绪"
                PieceWaitResult.CANCELLED -> "已取消"
                PieceWaitResult.TIMEOUT -> "超时"
                PieceWaitResult.MISSING -> "分片不可用"
                PieceWaitResult.BUDGET -> "预算耗尽"
            }
            val rolePrefix = when (wait.role) {
                PieceTrackRole.VIDEO -> "视频"
                PieceTrackRole.AUDIO -> "音频"
                PieceTrackRole.PREVIEW -> "预览"
                PieceTrackRole.PROBE -> "索引"
                PieceTrackRole.UNKNOWN -> ""
            }
            append("最近等待 文件 ${wait.fileIndex} · ${rolePrefix}分片 ${wait.piece} · ${wait.waitedMs} ms · $result")
        }
    }
}

enum class TorrentFocusReason { PLAYBACK, PROBE, PREVIEW, SETTLING }

enum class TorrentPauseReason { NETWORK_POLICY, USER_PAUSED, COMPLETE, NATIVE_ERROR, NO_DEMAND }

private val managedSegment = Regex("[A-Za-z0-9_-]{1,128}")

internal fun requireManagedSegment(value: String) {
    require(managedSegment.matches(value)) { "Invalid managed path segment" }
}
