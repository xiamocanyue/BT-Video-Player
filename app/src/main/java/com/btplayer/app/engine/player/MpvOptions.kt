package com.btplayer.app.engine.player

internal data class MpvOptions(
    val speed: Float = 1f,
    val aspect: AspectMode = AspectMode.FIT,
    val delayMs: Long = 0L,
    val scale: Float = 1f,
)

/** Per backend, serialized with playback operations. Only diagnostics wait for the next poll. */
internal class MpvOptionState {
    private var applied: MpvOptions? = null
    private var logged: MpvOptions? = null
    private var loggedAtMs = 0L

    fun apply(options: MpvOptions, secondary: Boolean, reload: Boolean, set: (String, String) -> Unit) {
        val previous = if (reload) null else applied
        if (previous == options) return
        // A failed native call may have applied only part of the change. Retry from scratch next time.
        applied = null
        val (speed, aspect, delayMs, scale) = options
        if (previous?.speed != speed) set("speed", speed.toString())
        if (previous?.aspect != aspect) {
            set("keepaspect", if (aspect == AspectMode.STRETCH) "no" else "yes")
            set("panscan", if (aspect == AspectMode.FILL) "1" else "0")
            set("video-aspect-override", when (aspect) {
                AspectMode.RATIO_16_9 -> "16:9"
                AspectMode.RATIO_4_3 -> "4:3"
                else -> "-1"
            })
        }
        // Enabling a second track also synchronizes its delay in selectSecondary.
        if (previous?.delayMs != delayMs) applySubtitleDelay(delayMs, secondary, set)
        if (previous?.scale != scale) set("sub-scale", scale.toString())
        applied = options
    }

    fun takeLog(nowMs: Long): MpvOptions? {
        val current = applied ?: return null
        val last = logged
        if (last != null) {
            if (current.speed == last.speed && current.aspect == last.aspect) return null
            if (nowMs - loggedAtMs < 1_000L) return null
        }
        logged = current
        loggedAtMs = nowMs
        return current
    }
}
