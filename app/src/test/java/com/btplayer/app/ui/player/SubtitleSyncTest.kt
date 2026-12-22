package com.btplayer.app.ui.player

import com.btplayer.app.core.model.SubtitleTrackInfo
import com.btplayer.app.engine.assertEquals

internal fun platformSyncRequiresASelectedAppTimedTrack() {
    val native = SubtitleTrackInfo(1, isSelected = true)
    val external = SubtitleTrackInfo(2, "en.srt", "en", true, isSelected = true)
    val appTimed = external.copy(trackId = Int.MAX_VALUE + 1L)
    check(external.isExternal && external.isSelected)
    check(supportsSubtitleSync(false, emptyList()))
    check(supportsSubtitleSync(false, listOf(native)))
    check(!supportsSubtitleSync(true, emptyList()))
    check(!supportsSubtitleSync(true, listOf(external)))
    check(!supportsSubtitleSync(true, listOf(external.copy(trackId = Int.MAX_VALUE.toLong()))))
    check(!supportsSubtitleSync(true, listOf(appTimed.copy(isExternal = false))))
    check(!supportsSubtitleSync(true, listOf(native, appTimed.copy(isSelected = false))))
    check(supportsSubtitleSync(true, listOf(appTimed)))
}

internal fun preciseSubtitleTimingAcceptsOnlyBoundedMilliseconds() {
    assertEquals(-125L, parseSubtitleDelayMs("125", early = true))
    assertEquals(1L, parseSubtitleDelayMs("0001", early = false))
    assertEquals(0L, parseSubtitleDelayMs("0", early = true))
    assertEquals(60_000L, parseSubtitleDelayMs("60000", early = false))
    assertEquals(-60_000L, parseSubtitleDelayMs("60000", early = true))
    for (invalid in listOf("", "-1", "+1", " 25", "1.5", "1e2", "60001", "9".repeat(40))) {
        check(parseSubtitleDelayMs(invalid, early = false) == null)
    }
}

internal fun queuedSubtitleStepsUseThePreviousResult() {
    fun apply(initial: Long, vararg steps: Int): Long {
        val pending = steps.map(::subtitleDelayStep)
        return pending.fold(initial) { current, change -> change(current) }
    }
    assertEquals(500L, apply(0L, 100, 100, 100, 100, 100))
    assertEquals(275L, apply(-125L, 500, -100))
    assertEquals(100L, apply(-125L, 500, 0, 100))
    assertEquals(59_900L, apply(59_960L, 500, 100, -100))
    assertEquals(-59_500L, apply(-59_960L, -100, 500))
}

internal fun subtitleNudgesPreservePrecisionAndStopAtBothLimits() {
    assertEquals(-25L, nudgeSubtitleDelayMs(-125, 100))
    assertEquals(375L, nudgeSubtitleDelayMs(-125, 500))
    assertEquals(-375L, nudgeSubtitleDelayMs(125, -500))
    assertEquals(60_000L, nudgeSubtitleDelayMs(59_960, 100))
    assertEquals(-60_000L, nudgeSubtitleDelayMs(-59_999, -500))
    assertEquals(60_000L, nudgeSubtitleDelayMs(60_000, 500))
    assertEquals(-60_000L, nudgeSubtitleDelayMs(-60_000, -100))
    assertEquals(-59_900L, nudgeSubtitleDelayMs(-60_000, 100))
}
