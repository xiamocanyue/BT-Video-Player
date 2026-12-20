package com.btplayer.app.ui

import com.btplayer.app.core.model.PieceTrackRole
import com.btplayer.app.core.model.PieceWaitResult
import com.btplayer.app.core.model.TorrentRuntimeDiagnostics
import com.btplayer.app.domain.PlaybackState
import java.util.Locale

internal fun formatMegabytesPerSecond(bytesPerSecond: Long): String =
    String.format(Locale.ROOT, "%.2f MB/s", bytesPerSecond.coerceAtLeast(0L) / (1024.0 * 1024.0))

internal fun waitingForDataText(
    diagnostics: TorrentRuntimeDiagnostics?, fallbackBytesPerSecond: Long = 0,
): String {
    val speed = diagnostics?.transfer?.downloadBytesPerSecond ?: fallbackBytesPerSecond
    val mbps = formatMegabytesPerSecond(speed)
    return "等待数据 · 速度 $mbps · peer ${diagnostics?.transfer?.connectedPeers ?: 0}"
}

internal fun waitingForDataHint(diagnostics: TorrentRuntimeDiagnostics?): String? = when {
    diagnostics == null -> "正在连接下载节点…"
    diagnostics.transfer.connectedPeers == 0 -> "暂无可连接的节点，正在等待节点加入。"
    diagnostics.download.zeroSpeedMs >= 10_000L -> "已有节点连接，连续 10 秒没有收到下载数据。"
    else -> null
}

internal fun trackRoleLabel(role: PieceTrackRole): String = when (role) {
    PieceTrackRole.VIDEO -> "视频"
    PieceTrackRole.AUDIO -> "音频"
    PieceTrackRole.PREVIEW -> "预览"
    PieceTrackRole.PROBE -> "索引"
    PieceTrackRole.UNKNOWN -> ""
}

internal fun playbackWaitingTitle(
    state: PlaybackState,
    diagnostics: TorrentRuntimeDiagnostics?,
): String {
    val reason = state.waitingReason
    if (reason != null) {
        val role = trackRoleLabel(reason.role)
        val waitedSec = (reason.waitedMs / 1_000L).coerceAtLeast(0L)
        return if (waitedSec > 0L) "缺${role}片 ${reason.piece} · 已等 $waitedSec 秒"
        else "缺${role}片 ${reason.piece} · 正在拉取"
    }
    val wait = diagnostics?.download?.recentWait?.takeIf { it.result == PieceWaitResult.WAITING }
    if (wait != null) {
        val role = trackRoleLabel(wait.role)
        val waitedSec = (wait.waitedMs / 1_000L).coerceAtLeast(0L)
        return if (waitedSec > 0L) "缺${role}片 ${wait.piece} · 已等 $waitedSec 秒"
        else "缺${role}片 ${wait.piece} · 正在拉取"
    }
    return waitingForDataText(diagnostics)
}

internal fun playbackPlayableLabel(
    continuousPlayableMs: Long?,
    estimated: Boolean,
): String {
    if (continuousPlayableMs == null) return if (estimated) "可连续播放 未知（估算）" else "可连续播放 未知"
    val sec = String.format(Locale.ROOT, "%.1f", continuousPlayableMs.coerceAtLeast(0L) / 1_000.0)
    return if (estimated) "可连续播放 约 $sec 秒" else "可连续播放 $sec 秒"
}

internal fun playbackBufferDetail(
    state: PlaybackState,
    diagnostics: TorrentRuntimeDiagnostics?,
): String {
    val playable = playbackPlayableLabel(state.continuousPlayableMs, state.continuousPlayableEstimated)
    val currentBps = diagnostics?.transfer?.downloadBytesPerSecond ?: 0L
    val currentText = formatMegabytesPerSecond(currentBps)
    val reqText = state.requiredBytesPerSecond?.let { "需 ${formatMegabytesPerSecond(it)}" } ?: "码率未知"
    val peers = diagnostics?.transfer?.connectedPeers ?: 0
    return "$playable · 当前 $currentText / $reqText · peer $peers"
}
