package com.btplayer.app.engine.player

import com.btplayer.app.engine.assertEquals
import java.io.IOException

class MpvOptionsTest {
    fun subtitleSlidersOnlyWriteChangedPropertiesAndNeverLogSpeed() {
        val state = MpvOptionState()
        val writes = mutableListOf<String>()
        var options = MpvOptions()
        fun apply() = state.apply(options, secondary = true, reload = false) { key, _ -> writes.add(key) }
        apply()
        assertEquals(options, state.takeLog(0))
        writes.clear()
        repeat(150) { i ->
            options = options.copy(scale = 0.7f + i * 0.006f)
            apply()
            apply()
            check(state.takeLog(1_000L * (i + 1)) == null)
        }
        assertEquals(List(150) { "sub-scale" }, writes)
        writes.clear()
        options = options.copy(delayMs = 125)
        apply()
        assertEquals(listOf("sub-delay", "secondary-sub-delay"), writes)
        check(state.takeLog(151_000) == null)
    }

    fun playbackLogCoalescesBurstsAndReportsTheLastValue() {
        val state = MpvOptionState()
        fun set(speed: Float, aspect: AspectMode = AspectMode.FIT) {
            state.apply(MpvOptions(speed, aspect), secondary = false, reload = false) { _, _ -> }
        }
        check(state.takeLog(0) == null)
        set(1f)
        assertEquals(1f, state.takeLog(50)?.speed)
        set(1.25f)
        check(state.takeLog(100) == null)
        set(1.75f)
        check(state.takeLog(1_049) == null)
        assertEquals(1.75f, state.takeLog(1_050)?.speed)
        set(2f)
        set(1.75f)
        check(state.takeLog(2_100) == null)
        set(1.75f, AspectMode.FILL)
        assertEquals(AspectMode.FILL, state.takeLog(2_100)?.aspect)
        check(state.takeLog(5_000) == null)
    }

    fun reloadAndPartialFailureReplayAllPlaybackOptions() {
        val state = MpvOptionState()
        val options = MpvOptions(1.5f, AspectMode.RATIO_4_3, -125, 1.2f)
        val expected = mapOf("speed" to "1.5", "keepaspect" to "yes", "panscan" to "0",
            "video-aspect-override" to "4:3", "sub-delay" to "-0.125", "sub-scale" to "1.2")
        fun apply(reload: Boolean) = buildMap<String, String> {
            state.apply(options, secondary = false, reload = reload) { key, value -> put(key, value) }
        }
        assertEquals(expected, apply(false))
        check(apply(false).isEmpty())
        assertEquals(expected, apply(true))
        val failure = runCatching {
            state.apply(options.copy(speed = 2f, scale = 1f), false, false) { key, _ ->
                if (key == "sub-scale") throw IOException("unavailable")
            }
        }
        check(failure.exceptionOrNull() is IOException && state.takeLog(1_000) == null)
        assertEquals(expected, apply(false))
    }
}
