package com.btplayer.app.ui.player

import com.btplayer.app.domain.CachedRangeSegment
import com.btplayer.app.engine.assertEquals

// 10 000 s video, cached 30%-50%, safe part 31%-49%.
private const val DURATION_MS = 10_000_000L
private val drawn = listOf(CachedRangeSegment(0.30f, 0.50f))
private val safe = listOf(CachedRangeSegment(0.31f, 0.49f))

private fun jump(position: Long, delta: Long) = snapQuickJumpTarget(position, delta, DURATION_MS, drawn, safe)

/** V7-38: the +/-10 s buttons reuse the scrub snapping, limited by direction and by one step from the raw target. */
internal fun quickJumpSnapKeepsDirectionAndStepLimit() {
    // Raw target already inside the safe region: unchanged, no hint.
    assertEquals(QuickJumpTarget(4_010_000L, false), jump(4_000_000L, QUICK_JUMP_STEP_MS))
    // Forward: raw target just past the safe right edge snaps back to it, still ahead of the current position.
    assertEquals(QuickJumpTarget(4_900_000L, true), jump(4_895_000L, QUICK_JUMP_STEP_MS))
    // Backward: raw target just before the safe left edge snaps forward to it, still behind the current position.
    assertEquals(QuickJumpTarget(3_100_000L, true), jump(3_105_000L, -QUICK_JUMP_STEP_MS))
    // Hint threshold: raw 4 900 500 still snaps to the safe edge 4 900 000, but the 500 ms move is below
    // QUICK_JUMP_HINT_MIN_MS, so the target is used without the hint.
    assertEquals(QuickJumpTarget(4_900_000L, false), jump(4_890_500L, QUICK_JUMP_STEP_MS))
    // Direction constraint: the snapped position (4 900 000) would be behind the current position for a forward jump.
    assertEquals(QuickJumpTarget(4_903_000L, false), jump(4_902_000L, 1_000L))
    // Step constraint: direction is fine, but the safe edge is 140 s away from the raw target.
    assertEquals(QuickJumpTarget(2_960_000L, false), jump(2_950_000L, QUICK_JUMP_STEP_MS))
    // Both constraints fail for a backward jump toward a safe edge that lies ahead of the position.
    assertEquals(QuickJumpTarget(2_990_000L, false), jump(3_000_000L, -QUICK_JUMP_STEP_MS))
    // Nothing cached: plain jump, clamped to the file.
    assertEquals(QuickJumpTarget(1_010_000L, false),
        snapQuickJumpTarget(1_000_000L, QUICK_JUMP_STEP_MS, DURATION_MS, emptyList(), null))
    assertEquals(QuickJumpTarget(DURATION_MS, false),
        snapQuickJumpTarget(9_995_000L, QUICK_JUMP_STEP_MS, DURATION_MS, emptyList(), null))
    assertEquals(QuickJumpTarget(0L, false),
        snapQuickJumpTarget(4_000L, -QUICK_JUMP_STEP_MS, DURATION_MS, emptyList(), null))
}
