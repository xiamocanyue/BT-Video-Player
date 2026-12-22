package com.btplayer.app.engine.bt

/**
 * Runtime-only cross-task bandwidth coordinator for active streaming playback.
 *
 * Uses per-torrent rate limits (never global session limits and never mutating persisted settings,
 * RUN/PAUSE intent, file selection, or Wi-Fi policy). Saves and restores existing per-torrent limits
 * and respects mid-session user/external modifications to a task's limit.
 */
internal class BandwidthCoordinator(
    private val urgentBufferMs: Long = DEFAULT_URGENT_BUFFER_MS,
    private val moderateBufferMs: Long = DEFAULT_MODERATE_BUFFER_MS,
    private val relaxBufferMs: Long = DEFAULT_RELAX_BUFFER_MS,
    private val minAdjustIntervalMs: Long = DEFAULT_MIN_ADJUST_INTERVAL_MS,
    private val sustainedRelaxMs: Long = DEFAULT_SUSTAINED_RELAX_MS,
    private val tightFloorBps: Int = DEFAULT_TIGHT_FLOOR_BPS,
    private val moderateLimitBps: Int = DEFAULT_MODERATE_LIMIT_BPS,
) {
    enum class ThrottleLevel { UNRESTRICTED, MODERATE, TIGHT }

    data class PlaybackDemandSnapshot(
        val torrentId: String,
        val activeStreaming: Boolean,
        val paused: Boolean,
        val continuousPlayableMs: Long?,
        val blockedOnMissingPiece: Boolean,
        val verifiedToEnd: Boolean = false,
    )

    data class TaskLimitAccessor(
        val torrentId: String,
        val running: Boolean,
        val readLimitBps: () -> Int,
        val writeLimitBps: (Int) -> Unit,
    )

    data class PolicyStatus(
        val level: ThrottleLevel,
        val activePlaybackIds: Set<String>,
        val throttledTaskLimits: Map<String, Int>,
    )

    private var level: ThrottleLevel = ThrottleLevel.UNRESTRICTED
    private var lastTransitionMs: Long = Long.MIN_VALUE
    private var healthySinceMs: Long? = null

    /** Saved original per-torrent download limits (normalized: 0 = unlimited). */
    private val savedLimits = mutableMapOf<String, Int>()
    /** Last temporary limit written by this coordinator for each task. */
    private val appliedLimits = mutableMapOf<String, Int>()

    val currentLevel: ThrottleLevel get() = level

    fun evaluate(
        enabled: Boolean,
        nowMs: Long,
        playbacks: Collection<PlaybackDemandSnapshot>,
        tasks: Collection<TaskLimitAccessor>,
    ): PolicyStatus {
        // A few verified seconds can be the entire rest of the film. Keep that task exempt
        // from throttling, but don't restrict other tasks for it unless a read actually blocks.
        val playing = playbacks.filter { it.activeStreaming && !it.paused }
        val activeIds = playing.mapTo(mutableSetOf()) { it.torrentId }
        val activePlaybacks = playing.filter { !it.verifiedToEnd || it.blockedOnMissingPiece }
        val liveTaskIds = tasks.mapTo(mutableSetOf()) { it.torrentId }

        // Drop state for removed/rebuilt tasks.
        savedLimits.keys.retainAll(liveTaskIds)
        appliedLimits.keys.retainAll(liveTaskIds)

        // Restore immediately when no playing session needs the network.
        if (!enabled || activePlaybacks.isEmpty()) {
            level = ThrottleLevel.UNRESTRICTED
            healthySinceMs = null
            lastTransitionMs = nowMs
            restoreAll(tasks)
            return PolicyStatus(level, activeIds, emptyMap())
        }

        // Compute worst-case urgency across active unpaused playback sessions.
        // Unknown buffer (null) is NEVER treated as 0; only real blocked reads or known < urgentBufferMs trigger urgent.
        val anyBlocked = activePlaybacks.any { it.blockedOnMissingPiece }
        val knownBuffers = activePlaybacks.mapNotNull { it.continuousPlayableMs }
        val minKnownBuffer = knownBuffers.minOrNull()

        val urgentNeeded = anyBlocked || (minKnownBuffer != null && minKnownBuffer < urgentBufferMs)
        val canRelaxToModerate = !anyBlocked && (minKnownBuffer != null && minKnownBuffer >= moderateBufferMs)
        val canRelaxToUnrestricted = !anyBlocked && (minKnownBuffer != null && minKnownBuffer >= relaxBufferMs)

        val nextLevel = when {
            urgentNeeded -> {
                healthySinceMs = null
                // Real blocked read tightens immediately; threshold crossing respects hysteresis interval.
                if (anyBlocked || level == ThrottleLevel.TIGHT || elapsedSinceTransition(nowMs) >= minAdjustIntervalMs) {
                    ThrottleLevel.TIGHT
                } else level
            }
            level == ThrottleLevel.TIGHT -> {
                if (canRelaxToModerate) {
                    val since = healthySinceMs ?: nowMs.also { healthySinceMs = it }
                    if (elapsedSinceTransition(nowMs) >= minAdjustIntervalMs && nowMs - since >= minAdjustIntervalMs) {
                        ThrottleLevel.MODERATE
                    } else ThrottleLevel.TIGHT
                } else {
                    healthySinceMs = null
                    ThrottleLevel.TIGHT
                }
            }
            level == ThrottleLevel.MODERATE -> {
                if (canRelaxToUnrestricted) {
                    val since = healthySinceMs ?: nowMs.also { healthySinceMs = it }
                    if (elapsedSinceTransition(nowMs) >= minAdjustIntervalMs && nowMs - since >= sustainedRelaxMs) {
                        ThrottleLevel.UNRESTRICTED
                    } else ThrottleLevel.MODERATE
                } else {
                    healthySinceMs = null
                    ThrottleLevel.MODERATE
                }
            }
            else -> {
                healthySinceMs = null
                ThrottleLevel.UNRESTRICTED
            }
        }

        if (nextLevel != level) {
            level = nextLevel
            lastTransitionMs = nowMs
            if (level == ThrottleLevel.MODERATE) healthySinceMs = nowMs
            if (level == ThrottleLevel.UNRESTRICTED) healthySinceMs = null
        }

        val targetLimit = when (level) {
            ThrottleLevel.UNRESTRICTED -> null
            ThrottleLevel.MODERATE -> moderateLimitBps
            ThrottleLevel.TIGHT -> tightFloorBps
        }

        val throttled = linkedMapOf<String, Int>()
        for (task in tasks) {
            val isBackgroundTarget = task.running && task.torrentId !in activeIds
            if (targetLimit != null && isBackgroundTarget) {
                applyTemporaryLimit(task, targetLimit)?.let { throttled[task.torrentId] = it }
            } else {
                restoreTask(task)
            }
        }
        return PolicyStatus(level, activeIds, throttled)
    }

    /** Explicitly forgets tracking for a removed/rebuilt handle. */
    fun onTaskRemoved(torrentId: String) {
        savedLimits.remove(torrentId)
        appliedLimits.remove(torrentId)
    }

    /** Restores every overridden task immediately (e.g., on shutdown or network change). */
    fun reset(tasks: Collection<TaskLimitAccessor>) {
        level = ThrottleLevel.UNRESTRICTED
        healthySinceMs = null
        lastTransitionMs = Long.MIN_VALUE
        restoreAll(tasks)
        savedLimits.clear()
        appliedLimits.clear()
    }

    private fun elapsedSinceTransition(nowMs: Long): Long =
        if (lastTransitionMs == Long.MIN_VALUE) Long.MAX_VALUE else (nowMs - lastTransitionMs).coerceAtLeast(0L)

    private fun applyTemporaryLimit(task: TaskLimitAccessor, targetLimit: Int): Int? {
        val current = normalizeLimit(task.readLimitBps())
        val previousApplied = appliedLimits[task.torrentId]
        // If no override was active, or an external/user change modified the task limit mid-session,
        // capture the new baseline so we never clobber the user's explicit setting.
        if (previousApplied == null || current != previousApplied) {
            savedLimits[task.torrentId] = current
        }
        val baseline = savedLimits[task.torrentId] ?: 0
        // Never raise a stricter user-configured per-torrent cap.
        val effective = if (baseline in 1 until targetLimit) baseline else targetLimit
        if (effective == baseline && baseline > 0) {
            // Baseline is already tighter than temporary limit; no temporary override needed.
            appliedLimits.remove(task.torrentId)
            return effective
        }
        if (current != effective) {
            task.writeLimitBps(effective)
        }
        appliedLimits[task.torrentId] = effective
        return effective
    }

    private fun restoreAll(tasks: Collection<TaskLimitAccessor>) {
        for (task in tasks) restoreTask(task)
    }

    private fun restoreTask(task: TaskLimitAccessor) {
        val applied = appliedLimits.remove(task.torrentId) ?: return
        val saved = savedLimits.remove(task.torrentId) ?: 0
        val current = normalizeLimit(task.readLimitBps())
        // Only restore if nobody externally changed the limit while our override was active.
        if (current == applied && current != saved) {
            task.writeLimitBps(saved)
        }
    }

    companion object {
        const val DEFAULT_URGENT_BUFFER_MS = 5_000L
        const val DEFAULT_MODERATE_BUFFER_MS = 12_000L
        const val DEFAULT_RELAX_BUFFER_MS = 20_000L
        const val DEFAULT_MIN_ADJUST_INTERVAL_MS = 4_000L
        const val DEFAULT_SUSTAINED_RELAX_MS = 6_000L
        const val DEFAULT_TIGHT_FLOOR_BPS = 64 * 1024 // 64 KiB/s background floor
        const val DEFAULT_MODERATE_LIMIT_BPS = 256 * 1024 // 256 KiB/s moderate cap

        fun normalizeLimit(raw: Int): Int = if (raw <= 0) 0 else raw
    }
}
