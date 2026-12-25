package com.btplayer.app.engine.bt

import com.btplayer.app.core.model.PieceRequestRange
import com.btplayer.app.core.model.PieceTrackRole
import com.btplayer.app.engine.preview.PreviewSlotPlan
import kotlin.math.abs
import org.libtorrent4j.Priority

/** Coordinator-owned demand state for one native handle. */
internal class PieceScheduler(private val pieceLength: Int) {
    private data class PlaybackWindow(val first: Int, val last: Int, val bookends: List<IntRange>) {
        var startup: List<IntRange>? = null
        var generation = 0L
        var epoch = 0L
        var hint: Int? = null
        var keyframe: Int? = null
        var head: IntRange? = null
        var bitrate: Long? = null
        var firstGap: Int? = null
        var dualPlan: DualTrackPlan? = null
        var paused = false
        var underPressure = false
        /** Recent actual GET read pieces kept alongside a dual-track plan without wiping either track. */
        fun supplementalReadRole(piece: Int): PieceTrackRole {
            val plan = dualPlan ?: return PieceTrackRole.UNKNOWN
            return when {
                plan.audioPieces.any { it.piece == piece } -> PieceTrackRole.AUDIO
                plan.videoPieces.any { it.piece == piece } -> PieceTrackRole.VIDEO
                else -> PieceTrackRole.UNKNOWN
            }
        }
    }

    private class Budget(val limit: Long?, val expiresNs: Long) {
        val charged = mutableSetOf<Int>()
        var used = 0L
        var headTailPieces = emptySet<Int>()
        private var samplingUsed = 0L
        var outstanding: Int? = null
        var rejectedRead = false
        var exhausted = false
        var planned = emptyMap<Int, Int>()
        /** Primary slot-ordered pieces (rolling 2-3 active targets) vs speculative fallback neighbors. */
        var slotPlans: List<PreviewSlotPlan> = emptyList()
        var pieceSizes: Map<Int, Int> = emptyMap()
        var sampling = false
        var waitingForPlan = false

        fun charge(piece: Int, size: Int): Boolean {
            if (piece in charged) return true
            if (piece !in headTailPieces) {
                if (limit != null && size > limit - samplingUsed) return false
                samplingUsed += size
            }
            charged.add(piece)
            used += size
            return true
        }
    }

    private val demands = mutableSetOf<PieceWaiter>()
    private val playbackWindows = mutableMapOf<Long, PlaybackWindow>()
    private val previewJobs = mutableMapOf<Long, Budget>()
    private val probePieces = mutableMapOf<Long, MutableSet<Int>>()
    private val maxProbePieces = maxOf(2, (4 * 1024 * 1024) / pieceLength)
    private var active = emptyMap<Int, Int>()
    private var prioritized = emptySet<Int>()
    private val completedTargets = mutableSetOf<Int>()
    private var pieceRoles = emptyMap<Int, PieceTrackRole>()
    private var focusUntilNs: Long? = null
    var focused = false
        private set
    var restrictToPlayback = false
        private set
    var focusUses: Set<PieceUse> = emptySet()
        private set

    fun registerPreview(ref: Long, maxBytes: Long?, expiresNs: Long) {
        previewJobs[ref] = Budget(maxBytes, expiresNs)
    }

    /** Store required reads. A queued piece only spends budget when it is scheduled. */
    fun planPreview(ref: Long, pieces: Map<Int, Int>, headTail: Boolean = false): Long? {
        val budget = previewJobs[ref] ?: return null
        // V7-17: head/tail pieces are always charged separately and never spend the sampling budget.
        // `expanded` only tells the UI that the missing head/tail bytes exceed the configured limit.
        if (headTail) budget.headTailPieces = pieces.keys.toSet()
        val expanded = if (headTail) expandedHeadTailBudget(budget.limit, pieces.values) else null
        budget.sampling = !headTail
        budget.planned = pieces
        budget.slotPlans = emptyList()
        budget.pieceSizes = pieces
        budget.waitingForPlan = false
        budget.exhausted = false
        return expanded
    }

    /**
     * Slot-aware preview planning: preserves exact per-slot piece groups so [apply] schedules
     * immediately-completable / rolling 2-3 missing targets instead of flooding 18 pieces at once.
     */
    fun planPreviewSlots(ref: Long, slots: List<PreviewSlotPlan>, sizeOf: (Int) -> Int) {
        val budget = previewJobs[ref] ?: return
        budget.sampling = true
        budget.slotPlans = slots
        val sizes = linkedMapOf<Int, Int>()
        for (slot in slots) {
            for (p in slot.plannedPieces) sizes[p] = sizeOf(p)
        }
        for (slot in slots) {
            for (p in slot.speculativePieces) sizes.putIfAbsent(p, sizeOf(p))
        }
        budget.planned = sizes
        budget.pieceSizes = sizes
        budget.waitingForPlan = false
        budget.exhausted = false
    }

    fun extendPreviewPlan(ref: Long, actual: Int, last: Int, sizeOf: (Int) -> Int) {
        val budget = previewJobs[ref] ?: return
        if (!budget.sampling || actual in budget.planned) return
        // Read-driven correction: add the actual missed piece (and at most +1 only if not using exact slot plans).
        val nextPieces = linkedMapOf<Int, Int>()
        nextPieces[actual] = sizeOf(actual)
        if (budget.slotPlans.isEmpty() && actual < last) {
            nextPieces[actual + 1] = sizeOf(actual + 1)
        }
        budget.planned = nextPieces + budget.planned
        budget.pieceSizes = budget.pieceSizes + nextPieces
    }

    val hasPlaybackSession: Boolean get() = playbackWindows.isNotEmpty()

    fun openPlayback(
        ref: Long, first: Int, last: Int, bookends: List<IntRange>, revokePreviews: () -> Unit = {},
    ) {
        // Revocation immediately re-evaluates whether the native handle should stay running.
        playbackWindows[ref] = PlaybackWindow(first, last, bookends)
        revokePreviews()
    }

    // Between the two thresholds keep the current mode, avoiding a full picker rewrite on every tick.
    fun updatePlaybackPressure(ref: Long, paused: Boolean, playableMs: Long?, blocked: Boolean): Boolean {
        val window = playbackWindows[ref] ?: return false
        val threshold = if (window.underPressure) BandwidthCoordinator.DEFAULT_MODERATE_BUFFER_MS
            else BandwidthCoordinator.DEFAULT_URGENT_BUFFER_MS
        val pressure = !paused && (blocked || (playableMs != null && playableMs < threshold))
        val changed = window.paused != paused || window.underPressure != pressure
        window.paused = paused
        window.underPressure = pressure
        return changed
    }

    fun updatePlaybackStartup(ref: Long, ranges: List<IntRange>) {
        playbackWindows[ref]?.startup = ranges
    }

    fun hintPlayback(ref: Long, seek: Int, generation: Long, indexedKeyframe: Boolean = false) {
        val window = playbackWindows[ref] ?: return
        if (generation < window.generation) return
        if (generation > window.generation) window.dualPlan = null
        window.generation = generation
        window.head = null
        window.firstGap = null
        window.hint = seek.coerceIn(window.first, window.last)
        window.keyframe = window.hint.takeIf { indexedKeyframe }
    }

    /**
     * Installs a dual-track (video + audio) playback plan for [ref].
     * Rejects stale `(generation, epoch)` updates so old callbacks never overwrite newer seeks or reopens.
     */
    fun updatePlaybackPlan(ref: Long, plan: DualTrackPlan) {
        val window = playbackWindows[ref] ?: return
        if (plan.generation < window.generation) return
        if (plan.generation == window.generation && plan.epoch < window.epoch) return
        if (plan.generation > window.generation || plan.epoch > window.epoch) {
            window.head = null
            window.firstGap = null
        }
        window.generation = plan.generation
        window.epoch = plan.epoch
        window.dualPlan = plan
        window.paused = plan.paused
        if (plan.paused) window.underPressure = false
        // First video piece serves as startup keyframe anchor until verified.
        window.keyframe = plan.videoPieces.firstOrNull()?.piece?.coerceIn(window.first, window.last)
    }

    fun clearPlaybackPlan(ref: Long) {
        playbackWindows[ref]?.dualPlan = null
    }

    fun observePlaybackRead(ref: Long, piece: Int, generation: Long, use: PieceUse, bitrate: Long?) {
        if (use == PieceUse.PREVIEW) return
        val window = playbackWindows[ref] ?: return
        if (generation < window.generation) return
        if (generation > window.generation) {
            window.head = null
            window.firstGap = null
            window.keyframe = null
            window.dualPlan = null
        }
        window.generation = generation
        if (use == PieceUse.PLAYBACK) {
            window.bitrate = bitrate
            window.hint = null
            // A GET can close before registerRead. For indexed playback, only live waiters
            // in apply() should add a deadline outside the audio/video plan.
            if (window.dualPlan != null) return
            // Fallback single-window path (unindexed containers).
            if (piece != window.keyframe) window.keyframe = null
            if (window.head?.first?.let { piece < it } == true) window.firstGap = null
            val count = playbackWindowPieces(pieceLength, bitrate)
            window.head = piece..minOf(window.last.toLong(), piece.toLong() + count - 1).toInt()
        }
    }

    fun demand(waiter: PieceWaiter, pieceSize: Int, havePiece: Boolean) {
        if (waiter.use == PieceUse.PREVIEW && !havePiece && hasPlaybackSession) throw PreviewBlockedByPlayback()
        val piece = waiter.key.index
        val budget = when (waiter.use) {
            PieceUse.PLAYBACK, PieceUse.VERIFIED_ONLY -> null
            PieceUse.PROBE -> {
                if (!havePiece) {
                    val id = waiter.ref.probeBudgetId
                    val charged = probePieces.getOrPut(id) { mutableSetOf() }
                    if (piece !in charged) {
                        val startup = playbackWindows[id]?.startup.orEmpty()
                        val inStartup = startup.any { piece in it }
                        // Located metadata may span more than 16 MiB. Reserve its mapped pieces
                        // without increasing the independent allowance for arbitrary probe reads.
                        val startupCount = startup.sumOf { it.last.toLong() - it.first + 1 }
                        val totalLimit = maxProbePieces + maxOf(4L, 16L * 1024 * 1024 / pieceLength, startupCount)
                        if (charged.size >= totalLimit || (!inStartup && charged.size >= maxProbePieces &&
                                charged.count { old -> startup.none { old in it } } >= maxProbePieces)
                        ) throw PieceUnavailable("Probe piece budget exhausted", PieceFailure.BUDGET)
                        charged.add(piece)
                    }
                }
                null
            }
            PieceUse.PREVIEW -> previewJobs[waiter.ref.probeBudgetId]
                ?: throw PieceUnavailable("Preview reference required")
        }
        if (budget != null) {
            if (budget.expiresNs != Long.MAX_VALUE && System.nanoTime() - budget.expiresNs >= 0) {
                throw PieceUnavailable("Preview deadline reached", PieceFailure.DEADLINE)
            }
            if (!havePiece && !budget.charge(piece, pieceSize)) {
                budget.rejectedRead = true
                throw PieceUnavailable("Piece byte budget exhausted", PieceFailure.BUDGET)
            }
        }
        observePlaybackRead(waiter.ref.probeBudgetId, piece, waiter.seekGeneration, waiter.use, waiter.bitrate)
        demands.add(waiter)
    }

    fun remove(waiter: PieceWaiter) { demands.remove(waiter) }

    fun closeRef(id: Long) {
        playbackWindows.remove(id)
        previewJobs.remove(id)
        probePieces.remove(id)
    }

    fun invalidatePlaybackGaps() {
        playbackWindows.values.forEach { it.firstGap = null }
    }

    val hasMissingDemand: Boolean get() = prioritized.isNotEmpty()

    fun previewTargets(id: Long): Set<Int> = buildSet {
        addAll(previewJobs[id]?.planned.orEmpty().keys)
        for (waiter in demands) if (waiter.use == PieceUse.PREVIEW && waiter.ref.probeBudgetId == id) {
            add(waiter.key.index)
        }
    }

    /** Multiple window updates can occur between two diagnostics samples. */
    fun sampleVerifiedTargetBytesPerSec(elapsedMs: Long, pieceSize: (Int) -> Int): Long {
        val bytes = completedTargets.sumOf { pieceSize(it).toLong() }
        completedTargets.clear()
        return bytes * 1_000L / elapsedMs
    }

    /** Current prioritized/timed target pieces with their track role and deadline, for diagnostics. */
    fun targetPieceSnapshots(): List<Triple<Int, PieceTrackRole, Int?>> =
        prioritized.sorted().map { piece ->
            Triple(piece, pieceRoles[piece] ?: PieceTrackRole.UNKNOWN, active[piece])
        }

    private var tailRead: PieceWaiter? = null
    private var tailUntilNs = 0L
    val tailPiece: Int? get() = tailRead?.key?.index

    fun beginTailRecovery(waiter: PieceWaiter, nowNs: Long, stalledTail: Boolean): Boolean {
        // Dual-track prefetch can have a zero deadline without a reader. Only a real competing
        // read must prevent isolation of a stalled tail.
        if (active.size > 1 && !stalledTail) return false
        if (!canRetryPlayback(waiter) || playbackWindows.size != 1) return false
        tailRead = waiter
        // Idle end-game peers wait at least five seconds before trying a busy block
        // again. Allow another tick and a short transfer before restoring prefetch.
        tailUntilNs = nowNs + 7_000_000_000L
        return true
    }

    fun stopTailRecovery() { tailRead = null }

    // mpv may consume the same HTTP response after a seek. Keep its pending piece urgent until
    // observePlaybackRead clears the hint on a replacement GET or the next slice.
    // A response that started during probing may already be feeding the decoder.
    // Promote just the retained slice for scheduling, keeping its original timeout and budget.
    private fun PlaybackWindow.retains(waiter: PieceWaiter): Boolean =
        waiter.seekGeneration < generation && hint == waiter.key.index &&
            (waiter.use == PieceUse.PLAYBACK || (waiter.use == PieceUse.PROBE && waiter.committedMpvResponse))

    private fun livePlaybackRead(waiter: PieceWaiter): Boolean {
        val window = playbackWindows[waiter.ref.probeBudgetId] ?: return false
        if (waiter !in demands || !waiter.ref.lifetime.isActive || waiter.result.isCompleted) return false
        return (waiter.use == PieceUse.PLAYBACK && waiter.seekGeneration == window.generation) || window.retains(waiter)
    }

    fun canRetryPlayback(waiter: PieceWaiter): Boolean {
        if (tailRead != null || !livePlaybackRead(waiter)) return false
        val piece = waiter.key.index
        return active[piece] == 0 && (active.size > 1 || playbackWindows.size == 1) &&
            !hasCompetingRead(piece, active)
    }

    private fun hasCompetingRead(piece: Int, deadlines: Map<Int, Int>): Boolean =
        demands.any { !it.result.isCompleted && it.key.index != piece && it.key.index in deadlines }

    /**
     * On the first deadline libtorrent cancels outstanding non-critical requests on this handle.
     * Reinstall the other timed pieces first, allowing peers to pick up the stalled blocks again.
     * Leave the logical window intact and restore the read immediately unless it just completed.
     */
    fun retryPlaybackBlocks(
        waiter: PieceWaiter,
        verified: (Int) -> Boolean,
        clearDeadlines: () -> Unit,
        setDeadline: (Int, Int) -> Unit,
    ): Boolean {
        if (!canRetryPlayback(waiter)) return false
        val piece = waiter.key.index
        val others = active.entries.filter { it.key != piece && !verified(it.key) }.sortedBy { it.value }
        if (others.isEmpty() || verified(piece)) return false
        clearDeadlines()
        try {
            for ((index, delay) in others) setDeadline(index, delay)
        } finally {
            if (!verified(piece)) setDeadline(piece, 0)
        }
        return true
    }

    fun roleForPiece(piece: Int): PieceTrackRole = pieceRoles[piece] ?: PieceTrackRole.UNKNOWN

    fun firstPreviewGap(ref: Long, isVerified: (Int) -> Boolean): Int? =
        previewJobs[ref]?.planned?.keys?.firstOrNull { !isVerified(it) }

    fun requestedRanges(): List<PieceRequestRange> = buildList {
        for (piece in prioritized.sorted()) {
            val deadline = active[piece]
            val previous = lastOrNull()
            val previousDeadline = previous?.deadlineMs
            val priority = Priority.TOP_PRIORITY.swig().toInt()
            if (previous != null && piece.toLong() == previous.pieces.last.toLong() + 1 &&
                (previousDeadline == null) == (deadline == null)
            ) {
                removeAt(lastIndex)
                add(PieceRequestRange(previous.pieces.first..piece, priority, deadline?.let {
                    minOf(previousDeadline!!.first, it)..maxOf(previousDeadline.last, it)
                }))
            } else add(PieceRequestRange(piece..piece, priority, deadline?.let { it..it }))
        }
    }

    fun focusGraceExpired(nowNs: Long) = focusUntilNs?.let { nowNs - it >= 0 } == true
    fun previewChargedBytes(id: Long): Long = previewJobs[id]?.used ?: 0L
    fun previewBudgetExhausted(id: Long): Boolean = previewJobs[id]?.let { it.exhausted || it.rejectedRead } == true
    fun previewWaitingForPlan(id: Long): Boolean = previewJobs[id]?.waitingForPlan == true

    fun apply(
        allowNetwork: Boolean,
        force: Boolean,
        isVerified: (Int) -> Boolean,
        applyPriorities: (Boolean, Set<Int>, Boolean) -> Unit,
        update: (Int, Int?) -> Unit,
        nowNs: Long = System.nanoTime(),
        lastMissingPiece: Int = Int.MAX_VALUE,
    ) {
        val next = mutableMapOf<Int, Int>()
        val preferred = mutableSetOf<Int>()
        val roles = mutableMapOf<Int, PieceTrackRole>()
        val verified = mutableMapOf<Int, Boolean>()
        val uses = mutableSetOf<PieceUse>()
        var blockedPlayback = false
        fun missing(piece: Int) = piece <= lastMissingPiece && !verified.getOrPut(piece) { isVerified(piece) }
        fun recordRole(piece: Int, role: PieceTrackRole) {
            val existing = roles[piece]
            if (existing == null || existing == PieceTrackRole.UNKNOWN ||
                (existing == PieceTrackRole.PROBE && role != PieceTrackRole.UNKNOWN)
            ) {
                roles[piece] = role
            }
        }
        fun prefer(piece: Int, role: PieceTrackRole = PieceTrackRole.UNKNOWN) {
            if (missing(piece)) {
                preferred.add(piece)
                recordRole(piece, role)
            }
        }
        fun add(piece: Int, delay: Int, use: PieceUse, role: PieceTrackRole = PieceTrackRole.UNKNOWN) {
            if (missing(piece)) {
                preferred.add(piece)
                next.merge(piece, delay, ::minOf)
                uses.add(use)
                recordRole(piece, role)
            }
        }
        if (allowNetwork) {
            // Tier 1: currently blocked read waiters first so they always hold urgent deadline 0.
            for (waiter in demands) {
                if (waiter.use == PieceUse.PREVIEW || waiter.use == PieceUse.VERIFIED_ONLY) continue
                val window = playbackWindows[waiter.ref.probeBudgetId]
                val use = if (window != null && waiter.seekGeneration < window.generation) {
                    if (!window.retains(waiter)) continue
                    PieceUse.PLAYBACK
                } else waiter.use
                val piece = waiter.key.index
                val role = if (use == PieceUse.PROBE) PieceTrackRole.PROBE
                else window?.supplementalReadRole(piece) ?: PieceTrackRole.UNKNOWN
                // Another Range read can move the fallback window while this request still waits.
                // Keep its deadline independent of prefetch and merge overlapping reads by minimum.
                add(piece, 0, use, role)
                // Startup probes can block before the player reports its first buffer measurement.
                if (window != null && !window.paused && missing(piece)) blockedPlayback = true
            }

            for (window in playbackWindows.values) {
                val last = minOf(window.last, lastMissingPiece)
                for (range in window.startup ?: window.bookends) {
                    for (piece in range) prefer(piece, PieceTrackRole.PROBE)
                    if (window.startup != null && window.head == null && window.hint == null && window.dualPlan == null) {
                        range.firstOrNull(::missing)?.let { add(it, 0, PieceUse.PROBE, PieceTrackRole.PROBE) }
                    }
                }
                window.keyframe?.let {
                    if (missing(it)) add(it, 0, PieceUse.PLAYBACK, PieceTrackRole.VIDEO) else window.keyframe = null
                }

                val dual = window.dualPlan
                if (dual != null) {
                    applyDualTrackWindow(window, dual, last, ::missing, ::prefer, ::add)
                    continue
                }

                window.hint?.let { hint ->
                    val miss = (hint..last).firstOrNull(::missing)
                    if (miss != null) {
                        val near = maxOf(window.first, hint - 1)..minOf(last.toLong(), hint.toLong() + 1).toInt()
                        if (miss in near) near.forEach { prefer(it, PieceTrackRole.VIDEO) }
                        add(miss, playbackDeadlineMs(miss - hint, pieceLength, window.bitrate), PieceUse.PLAYBACK, PieceTrackRole.VIDEO)
                    }
                }
                window.head?.let { head ->
                    val scanFrom = maxOf(head.first, window.firstGap ?: head.first)
                    val pieces = missingPlaybackPieces(scanFrom, last, (head.last - scanFrom + 1).coerceAtLeast(0)) {
                        !missing(it)
                    }
                    window.firstGap = pieces.firstOrNull() ?: (last.toLong() + 1).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                    pieces.forEachIndexed { index, piece ->
                        if (index < 3) {
                            add(piece, playbackDeadlineMs(piece - head.first, pieceLength, window.bitrate), PieceUse.PLAYBACK, PieceTrackRole.VIDEO)
                        } else prefer(piece, PieceTrackRole.VIDEO)
                    }
                }
            }
        }
        // A preview read also requests deadline zero. Never merge it into a live playback window,
        // even while cancellation of the previous preview is draining.
        if (allowNetwork && !hasPlaybackSession) {
            for ((id, budget) in previewJobs) {
                applyPreviewJob(id, budget, nowNs, ::missing, ::add)
            }
        } else {
            previewJobs.values.forEach { it.waitingForPlan = false }
        }
        // Temporarily make this the only wanted piece so even an idle peer can duplicate
        // outstanding blocks. Recompute the normal plan every time, including during recovery.
        tailRead?.let { read ->
            val piece = read.key.index
            if (force || nowNs - tailUntilNs >= 0 || !livePlaybackRead(read) || playbackWindows.size != 1 ||
                playbackWindows[read.ref.probeBudgetId]?.dualPlan?.paused == true || next[piece] != 0 ||
                hasCompetingRead(piece, next)
            ) {
                stopTailRecovery()
            } else {
                next.keys.retainAll(setOf(piece))
                preferred.retainAll(setOf(piece))
            }
        }
        focusUntilNs = when {
            !allowNetwork || next.isNotEmpty() -> null
            active.isNotEmpty() -> nowNs + 2_500_000_000L
            focusGraceExpired(nowNs) -> null
            else -> focusUntilNs
        }
        focused = allowNetwork && (next.isNotEmpty() || focusUntilNs != null)
        focusUses = uses
        // Never restrict a preview, the grace period, or a session with no timed work left.
        restrictToPlayback = next.isNotEmpty() && (blockedPlayback || playbackWindows.values.any { it.underPressure })
        for (piece in active.keys - next.keys) update(piece, null)
        // resetPieceDeadline lowers the native priority even when a startup piece
        // remains in the window. Replay the priority plan on that transition.
        val restorePriority = active.keys.any { it !in next && it in preferred }
        applyPriorities(focused, preferred, force || restorePriority)
        // Quantize / diff deadlines so minor polling drift does not reset libtorrent piece deadlines every tick.
        val committed = mutableMapOf<Int, Int>()
        for ((piece, rawDelay) in next) {
            // On the first deadline libtorrent cancels non-critical block requests.
            // Untimed prefetch can queue at a peer too. The previous priority set
            // includes both kinds of work and shrinks to the reader after this tick.
            val rearm = piece == tailPiece && prioritized.any { it != piece && missing(it) }
            if (rearm) update(piece, null)
            val prev = if (rearm) null else active[piece]
            val shouldUpdate = force || prev == null || rawDelay == 0 && prev != 0 ||
                (rawDelay > 0 && abs(rawDelay - prev) >= DEADLINE_DIFF_THRESHOLD_MS)
            val chosen = if (shouldUpdate) rawDelay else prev!!
            if (shouldUpdate) update(piece, chosen)
            committed[piece] = chosen
        }
        // A verified piece leaves the window before diagnostics run. A seek can also
        // drop a target, so only record departures confirmed by the piece snapshot.
        if (allowNetwork) {
            for (piece in prioritized) {
                if (piece in preferred) continue
                // A scan bound alone does not confirm an individual piece. Only -1
                // denotes an entirely verified snapshot.
                if (lastMissingPiece == -1 || (verified[piece] ?: isVerified(piece))) completedTargets.add(piece)
            }
        }
        active = committed
        prioritized = preferred
        pieceRoles = roles
    }

    private fun applyDualTrackWindow(
        window: PlaybackWindow,
        plan: DualTrackPlan,
        last: Int,
        missing: (Int) -> Boolean,
        prefer: (Int, PieceTrackRole) -> Unit,
        add: (Int, Int, PieceUse, PieceTrackRole) -> Unit,
    ) {
        val videoMissing = plan.videoPieces.filter { it.piece in window.first..last && missing(it.piece) }
        val audioMissing = plan.audioPieces.filter { it.piece in window.first..last && missing(it.piece) }
        val videoUrgent = videoMissing.filter { it.urgent }
        val audioUrgent = audioMissing.filter { it.urgent }

        // Interleaved audio and video often share a piece. Alternate tracks, counting
        // each missing piece once, and still merge earlier deadlines after the cap.
        val planned = mutableSetOf<Int>()
        fun scheduleUrgent(need: TrackPieceNeed) {
            if (planned.size < MAX_TIMED_DUAL_PIECES || need.piece in planned) {
                planned.add(need.piece)
                add(need.piece, quantizeDeadline(need.neededInMs), PieceUse.PLAYBACK, need.role)
            }
        }
        for (i in 0 until maxOf(videoUrgent.size, audioUrgent.size)) {
            videoUrgent.getOrNull(i)?.let(::scheduleUrgent)
            audioUrgent.getOrNull(i)?.let(::scheduleUrgent)
        }

        if (plan.paused) return
        val maxPrefetchPieces = maxOf(4, (DUAL_MAX_PREFETCH_BYTES / pieceLength).toInt())
        fun prefetch(need: TrackPieceNeed) {
            if (planned.size < maxPrefetchPieces && planned.add(need.piece)) {
                prefer(need.piece, need.role)
            }
        }
        // Keep untimed urgent pieces ahead of the 10..30 s prefetch window.
        videoUrgent.forEach(::prefetch)
        audioUrgent.forEach(::prefetch)
        if (planned.size >= maxPrefetchPieces) return
        val videoPrefetch = videoMissing.filterNot { it.urgent }
        val audioPrefetch = audioMissing.filterNot { it.urgent }
        for (i in 0 until maxOf(videoPrefetch.size, audioPrefetch.size)) {
            audioPrefetch.getOrNull(i)?.let(::prefetch)
            videoPrefetch.getOrNull(i)?.let(::prefetch)
            if (planned.size >= maxPrefetchPieces) break
        }
    }

    private fun applyPreviewJob(
        id: Long,
        budget: Budget,
        nowNs: Long,
        missing: (Int) -> Boolean,
        add: (Int, Int, PieceUse, PieceTrackRole) -> Unit,
    ) {
        budget.waitingForPlan = false
        budget.exhausted = false
        if (nowNs - budget.expiresNs >= 0) return
        val reads = demands.filter { it.use == PieceUse.PREVIEW && it.ref.probeBudgetId == id }
            .map { it.key.index }.filter(missing)
        val single = budget.limit != null && pieceLength >= 8 * 1024 * 1024
        val plannedKeys = budget.planned.keys.filterTo(linkedSetOf(), missing)
        if (budget.outstanding?.let { it !in plannedKeys && it !in reads } == true) budget.outstanding = null

        for (piece in reads) {
            if (single && budget.outstanding != null && budget.outstanding != piece) continue
            if (single) budget.outstanding = piece
            add(piece, 0, PieceUse.PREVIEW, PieceTrackRole.PREVIEW)
        }

        if (budget.slotPlans.isNotEmpty()) {
            // Slot-aware rolling scheduling: prioritize slot 0 and fewest-missing-piece slots,
            // keeping at most ROLLING_PREVIEW_SLOTS (3) missing slot targets active at once.
            val missingSlots = budget.slotPlans.mapNotNull { slot ->
                val missPrimary = slot.plannedPieces.filter(missing)
                if (missPrimary.isEmpty()) null else slot to missPrimary
            }.sortedWith(
                compareBy<Pair<PreviewSlotPlan, List<Int>>> { it.first.slotIndex != 0 }
                    .thenBy { it.second.size }
                    .thenBy { it.first.slotIndex },
            )

            val activeRolling = missingSlots.take(ROLLING_PREVIEW_SLOTS)
            var deadlineIdx = 0
            for ((_, missPieces) in activeRolling) {
                for (piece in missPieces) {
                    if (single && budget.outstanding != null && budget.outstanding != piece) continue
                    val size = budget.pieceSizes[piece] ?: pieceLength
                    if (!budget.charge(piece, size)) {
                        budget.exhausted = true
                        continue
                    }
                    if (single) budget.outstanding = piece
                    budget.waitingForPlan = true
                    add(piece, deadline(deadlineIdx++), PieceUse.PREVIEW, PieceTrackRole.PREVIEW)
                }
            }
            // Only schedule speculative fallback neighbors if NO primary missing pieces exist.
            if (activeRolling.isEmpty()) {
                val speculative = budget.slotPlans.flatMap { it.speculativePieces }.distinct().filter(missing).take(2)
                for (piece in speculative) {
                    if (single && budget.outstanding != null && budget.outstanding != piece) continue
                    val size = budget.pieceSizes[piece] ?: pieceLength
                    if (!budget.charge(piece, size)) {
                        budget.exhausted = true
                        continue
                    }
                    if (single) budget.outstanding = piece
                    budget.waitingForPlan = true
                    add(piece, deadline(deadlineIdx++), PieceUse.PREVIEW, PieceTrackRole.PREVIEW)
                }
            }
            return
        }

        // Legacy flat planPreview path (used for headTail startup ranges and existing tests).
        val planned = budget.planned.filterKeys(missing)
        for ((index, entry) in planned.entries.withIndex()) {
            val (piece, size) = entry
            if (single && budget.outstanding != null && budget.outstanding != piece) continue
            if (!budget.charge(piece, size)) {
                budget.exhausted = true
                continue
            }
            if (single) budget.outstanding = piece
            budget.waitingForPlan = true
            val role = if (piece in budget.headTailPieces) PieceTrackRole.PROBE else PieceTrackRole.PREVIEW
            add(piece, deadline(index), PieceUse.PREVIEW, role)
        }
    }

    private fun quantizeDeadline(rawMs: Int): Int {
        if (rawMs <= 0) return 0
        return ((rawMs + 250) / 500) * 500
    }

    private fun deadline(index: Int) = when (index) {
        0 -> 0
        1 -> 100
        2 -> 200
        3 -> 350
        else -> 500
    }

    internal companion object {
        const val ROLLING_PREVIEW_SLOTS = 3
        const val MAX_TIMED_DUAL_PIECES = 10
        const val DEADLINE_DIFF_THRESHOLD_MS = 500
    }
}

/** Each distinct missing piece is charged at its full size, including the last torrent piece. */
internal fun expandedHeadTailBudget(limit: Long?, missingSizes: Collection<Int>): Long? =
    limit?.let { missingSizes.sumOf(Int::toLong).takeIf { bytes -> bytes > limit } }
