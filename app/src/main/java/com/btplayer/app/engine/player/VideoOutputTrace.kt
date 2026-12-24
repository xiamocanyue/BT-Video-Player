package com.btplayer.app.engine.player

/** Owned by one backend. A new Surface or a backend retry starts a separate clock. */
internal class VideoOutputTrace(private val generation: Long, private val openedMs: Long) {
    private var nextProbeMs = openedMs
    var frameObserved = false
        private set

    fun stamp(nowMs: Long) = "generation=$generation elapsedMs=${nowMs - openedMs}"

    fun firstFrame(nowMs: Long): String? {
        if (frameObserved) return null
        frameObserved = true
        return stamp(nowMs)
    }

    fun pollMpv(nowMs: Long, property: (String) -> String?): String? {
        if (frameObserved || nowMs < nextProbeMs) return null
        // Keep checking after a long BT stall, but avoid frequent JNI calls on audio-only files.
        nextProbeMs = nowMs + if (nowMs - openedMs < 5_000L) 250L else 2_000L
        // Both yes and no describe a current frame. vo-configured alone can precede it.
        return when (property("video-frame-info/interlaced")) {
            "yes", "no" -> firstFrame(nowMs)
            else -> null
        }
    }
}
