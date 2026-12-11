package com.btplayer.app.engine.bt

/** One periodic transfer sample across all active handles. */
internal class DownloadLogSampler {
    private var lastNs: Long? = null
    private var cursor = 0

    fun <T> next(active: List<T>, nowNs: Long): T? {
        if (active.isEmpty() || lastNs?.let { nowNs - it < 5_000_000_000L } == true) return null
        cursor %= active.size
        lastNs = nowNs
        return active[cursor++]
    }
}
