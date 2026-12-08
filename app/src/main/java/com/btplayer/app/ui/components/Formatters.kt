package com.btplayer.app.ui.components

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

fun formatBytes(bytes: Long?): String {
    if (bytes == null || bytes < 0L) return "—"
    if (bytes < 1024L) return "$bytes B"
    val kb = bytes / 1024.0
    if (kb < 1024.0) return String.format(Locale.US, "%.1f KiB", kb)
    val mb = kb / 1024.0
    if (mb < 1024.0) return String.format(Locale.US, "%.1f MiB", mb)
    val gb = mb / 1024.0
    return String.format(Locale.US, "%.2f GiB", gb)
}

fun formatSpeed(bytesPerSec: Long): String {
    val mbPerSec = bytesPerSec.coerceAtLeast(0L) / (1024.0 * 1024.0)
    return String.format(Locale.US, "%.2f MB/s", mbPerSec)
}

fun formatDuration(ms: Long?): String {
    if (ms == null || ms < 0L) return "--:--"
    val totalSec = ms / 1000L
    val hours = totalSec / 3600L
    val minutes = (totalSec % 3600L) / 60L
    val seconds = totalSec % 60L
    return if (hours > 0L) {
        String.format(Locale.US, "%d:%02d:%02d", hours, minutes, seconds)
    } else {
        String.format(Locale.US, "%02d:%02d", minutes, seconds)
    }
}

fun formatRelativeTime(epochMs: Long?): String {
    if (epochMs == null || epochMs <= 0L) return "从未"
    val diff = System.currentTimeMillis() - epochMs
    return when {
        diff < 60_000L -> "刚刚"
        diff < 3_600_000L -> "${diff / 60_000L} 分钟前"
        diff < 86_400_000L -> "${diff / 3_600_000L} 小时前"
        else -> SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date(epochMs))
    }
}

fun progressFraction(verified: Long?, total: Long?): Float {
    if (verified == null || total == null || total <= 0L) return 0f
    return (verified.toDouble() / total.toDouble()).toFloat().coerceIn(0f, 1f)
}
