package com.btplayer.app.ui.player

import com.btplayer.app.domain.CachedRangeSegment
import kotlin.math.abs
import kotlin.math.roundToLong

// Seek snapping, moved verbatim out of PlayerScreen.kt (V7-38) so it has no Compose dependency and can be JVM-tested.
// The snapping algorithm itself is unchanged.

internal data class SeekSnapResult(
    val fraction: Float,
    val snapped: Boolean,
)

private const val SEEK_SNAP_OUTER_THRESHOLD = 0.035f

private const val SEEK_SNAP_EPSILON = 1e-4f
private const val SEEK_SNAP_FALLBACK_MARGIN = 0.015f

/** Margin on both sides of each drawn segment; used only when the engine supplied no safe ranges. */
private fun fallbackSafeRanges(cachedRanges: List<CachedRangeSegment>): List<CachedRangeSegment> =
    cachedRanges.mapNotNull { seg ->
        val start = seg.startFraction.coerceIn(0f, 1f)
        val end = seg.endFraction.coerceIn(start, 1f)
        val safeStart = if (start <= 0.001f) start else start + SEEK_SNAP_FALLBACK_MARGIN
        val safeEnd = if (end >= 0.999f) end else end - SEEK_SNAP_FALLBACK_MARGIN
        if (safeEnd > safeStart) CachedRangeSegment(safeStart, safeEnd) else null
    }

/**
 * Pulls a seek target into a region that is safe to seek into. [snapRanges] are computed by the engine (right edge one
 * piece back, left edge at the first cached keyframe); [cachedRanges] are the drawn segments. When the engine could not
 * compute them (null), a fixed margin on both sides of each drawn segment is used instead. An empty list means the
 * engine found nothing safe: the target is kept as is and not reported as snapped.
 */
internal fun snapSeekFractionToCached(
    rawFraction: Float,
    cachedRanges: List<CachedRangeSegment>,
    snapRanges: List<CachedRangeSegment>? = null,
): SeekSnapResult {
    val raw = rawFraction.coerceIn(0f, 1f)
    if (cachedRanges.isEmpty()) return SeekSnapResult(raw, snapped = false)
    val fullCached = cachedRanges.any { it.startFraction <= 0.001f && it.endFraction >= 0.999f }
    if (fullCached) return SeekSnapResult(raw, snapped = false)

    val safe = snapRanges ?: fallbackSafeRanges(cachedRanges)
    if (safe.any { raw >= it.startFraction && raw <= it.endFraction }) return SeekSnapResult(raw, snapped = false)

    // A target inside a drawn segment but outside its safe part snaps to that segment's nearest safe edge, at any
    // distance. Otherwise snap to the nearest safe edge within the outer threshold.
    val enclosing = cachedRanges.firstOrNull { raw >= it.startFraction && raw <= it.endFraction }
    val inside = if (enclosing == null) {
        emptyList<CachedRangeSegment>()
    } else {
        safe.filter {
            it.startFraction >= enclosing.startFraction - SEEK_SNAP_EPSILON &&
                it.endFraction <= enclosing.endFraction + SEEK_SNAP_EPSILON
        }
    }
    val candidates = if (inside.isNotEmpty()) inside else safe
    val limit = if (inside.isNotEmpty()) Float.MAX_VALUE else SEEK_SNAP_OUTER_THRESHOLD

    var bestTarget: Float? = null
    var bestDist = Float.MAX_VALUE
    for (seg in candidates) {
        val target = if (raw < seg.startFraction) seg.startFraction else seg.endFraction
        val dist = abs(raw - target)
        if (dist <= limit && dist < bestDist) {
            bestDist = dist
            bestTarget = target
        }
    }
    // Always land inside the safe region; only report "snapped" (the hint text) when the move is noticeable.
    return if (bestTarget != null) {
        SeekSnapResult(bestTarget, snapped = bestDist >= 0.001f)
    } else {
        SeekSnapResult(raw, snapped = false)
    }
}

/** Step of the player HUD's rewind / fast-forward buttons. */
internal const val QUICK_JUMP_STEP_MS = 10_000L

/** A snap that moves the target by less than this still applies, but is not worth a HUD hint. */
internal const val QUICK_JUMP_HINT_MIN_MS = 1_000L

internal data class QuickJumpTarget(val targetMs: Long, val snapped: Boolean)

/**
 * V7-38: target of a +/-[deltaMs] button jump from [positionMs]. Uses the same [snapSeekFractionToCached] as scrubbing,
 * but the snapped position is only taken when it still moves in the button's direction (a forward jump must end after
 * [positionMs], a backward one before it) and lies within [maxSnapDistanceMs] (one step) of the unsnapped target.
 * Otherwise the unsnapped target is used. [QuickJumpTarget.snapped] is true only when the snapped position differs
 * from the unsnapped target by at least [QUICK_JUMP_HINT_MIN_MS], which is what the HUD hint is shown for; a smaller
 * move is still applied but does not raise the hint.
 */
internal fun snapQuickJumpTarget(
    positionMs: Long,
    deltaMs: Long,
    durationMs: Long,
    cachedRanges: List<CachedRangeSegment>,
    snapRanges: List<CachedRangeSegment>? = null,
    maxSnapDistanceMs: Long = QUICK_JUMP_STEP_MS,
): QuickJumpTarget {
    if (durationMs <= 0L) return QuickJumpTarget((positionMs + deltaMs).coerceAtLeast(0L), snapped = false)
    val raw = (positionMs + deltaMs).coerceIn(0L, durationMs)
    val rawFraction = (raw.toFloat() / durationMs).coerceIn(0f, 1f)
    val snap = snapSeekFractionToCached(rawFraction, cachedRanges, snapRanges)
    if (snap.fraction == rawFraction) return QuickJumpTarget(raw, snapped = false)
    val candidate = (snap.fraction * durationMs).roundToLong().coerceIn(0L, durationMs)
    val keepsDirection = if (deltaMs >= 0L) candidate > positionMs else candidate < positionMs
    val closeEnough = abs(candidate - raw) <= maxSnapDistanceMs
    return if (candidate != raw && keepsDirection && closeEnough) {
        QuickJumpTarget(candidate, snapped = abs(candidate - raw) >= QUICK_JUMP_HINT_MIN_MS)
    } else {
        QuickJumpTarget(raw, snapped = false)
    }
}
