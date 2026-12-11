package com.btplayer.app.ui

import com.btplayer.app.core.model.TorrentRuntimeDiagnostics
import java.util.Locale

internal fun waitingForDataText(
    diagnostics: TorrentRuntimeDiagnostics?, fallbackBytesPerSecond: Long = 0,
): String {
    val speed = diagnostics?.transfer?.downloadBytesPerSecond ?: fallbackBytesPerSecond
    val kbps = String.format(Locale.ROOT, "%.1f", speed / 1024.0)
    return "等待数据 · 速度 $kbps KB/s · peer ${diagnostics?.transfer?.connectedPeers ?: 0}"
}

internal fun waitingForDataHint(diagnostics: TorrentRuntimeDiagnostics?): String? = when {
    diagnostics == null -> "正在连接下载节点…"
    diagnostics.transfer.connectedPeers == 0 -> "暂无可连接的节点，正在等待节点加入。"
    diagnostics.download.zeroSpeedMs >= 10_000L -> "已有节点连接，连续 10 秒没有收到下载数据。"
    else -> null
}
