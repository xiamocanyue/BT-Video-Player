package com.btplayer.app.engine.bt

import com.btplayer.app.core.model.PieceRequestRange
import org.libtorrent4j.Priority

/** Coordinator-owned demand state for one native handle. */
internal class PieceScheduler(private val pieceLength: Int) {
    private data class PlaybackWindow(val first: Int, val last: Int, val bookends: List<IntRange>) {
        var startup: List<IntRange>? = null
        var generation = 0L
        var hint: Int? = null
        var keyframe: Int? = null
        var head: IntRange? = null
        var bitrate: Long? = null
        var firstGap: Int? = null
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
    private var focusUntilNs: Long? = null
    var focused = false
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
        budget.waitingForPlan = false
        budget.exhausted = false
        return expanded
    }

    fun extendPreviewPlan(ref: Long, actual: Int, last: Int, sizeOf: (Int) -> Int) {
        val budget = previewJobs[ref] ?: return
        if (!budget.sampling || actual in budget.planned) return
        val ahead = ((actual.toLong() + 1)..minOf(actual.toLong() + 2, last.toLong()))
            .associate { piece -> piece.toInt() to sizeOf(piece.toInt()) }
        budget.planned = budget.planned + (actual to sizeOf(actual)) + ahead
    }

    val hasPlaybackSession: Boolean get() = playbackWindows.isNotEmpty()

    fun openPlayback(ref: Long, first: Int, last: Int, bookends: List<IntRange>) {
        playbackWindows[ref] = PlaybackWindow(first, last, bookends)
    }

    fun updatePlaybackStartup(ref: Long, ranges: List<IntRange>) {
        playbackWindows[ref]?.startup = ranges
    }

    fun hintPlayback(ref: Long, seek: Int, generation: Long, indexedKeyframe: Boolean = false) {
        val window = playbackWindows[ref] ?: return
        if (generation < window.generation) return
        window.generation = generation
        window.head = null
        window.firstGap = null
        window.hint = seek.coerceIn(window.first, window.last)
        window.keyframe = window.hint.takeIf { indexedKeyframe }
    }

    fun observePlaybackRead(ref: Long, piece: Int, generation: Long, use: PieceUse, bitrate: Long?) {
        if (use == PieceUse.PREVIEW) return
        val window = playbackWindows[ref] ?: return
        if (generation < window.generation) return
        if (generation > window.generation) {
            window.head = null
            window.firstGap = null
            window.keyframe = null
        }
        window.generation = generation
        if (use == PieceUse.PLAYBACK) {
            // A playback read that is not the indexed keyframe piece means the keyframe hint is stale.
            if (piece != window.keyframe) window.keyframe = null
            // Probe reads (header/moov/Cues) must not clear the resume or seek hint.
            window.hint = null
            if (window.head?.first?.let { piece < it } == true) window.firstGap = null
            window.bitrate = bitrate
            val count = playbackWindowPieces(pieceLength, bitrate)
            window.head = piece..minOf(window.last.toLong(), piece.toLong() + count - 1).toInt()
        }
    }

    fun demand(waiter: PieceWaiter, pieceSize: Int, havePiece: Boolean) {
        val piece = waiter.key.index
        val budget = when (waiter.use) {
            PieceUse.PLAYBACK, PieceUse.VERIFIED_ONLY -> null
            PieceUse.PROBE -> {
                if (!havePiece) {
                    val charged = probePieces.getOrPut(waiter.ref.probeBudgetId) { mutableSetOf() }
                    if (piece !in charged && charged.size >= maxProbePieces) {
                        throw PieceUnavailable("Probe piece budget exhausted", PieceFailure.BUDGET)
                    }
                    charged.add(piece)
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
        val verified = mutableMapOf<Int, Boolean>()
        val uses = mutableSetOf<PieceUse>()
        fun missing(piece: Int) = piece <= lastMissingPiece && !verified.getOrPut(piece) { isVerified(piece) }
        fun prefer(piece: Int) {
            if (missing(piece)) preferred.add(piece)
        }
        fun add(piece: Int, delay: Int, use: PieceUse) {
            if (missing(piece)) {
                preferred.add(piece)
                next.merge(piece, delay, ::minOf)
                uses.add(use)
            }
        }
        if (allowNetwork) {
            for (window in playbackWindows.values) {
                val last = minOf(window.last, lastMissingPiece)
                for (range in window.startup ?: window.bookends) {
                    for (piece in range) prefer(piece)
                    if (window.startup != null && window.head == null && window.hint == null) {
                        range.firstOrNull(::missing)?.let { add(it, 0, PieceUse.PROBE) }
                    }
                }
                window.keyframe?.let {
                    if (missing(it)) add(it, 0, PieceUse.PLAYBACK) else window.keyframe = null
                }
                window.hint?.let { hint ->
                    val miss = (hint..last).firstOrNull(::missing)
                    if (miss != null) {
                        val near = maxOf(window.first, hint - 1)..minOf(last.toLong(), hint.toLong() + 1).toInt()
                        if (miss in near) near.forEach(::prefer)
                        add(miss, playbackDeadlineMs(miss - hint, pieceLength, window.bitrate), PieceUse.PLAYBACK)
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
                            add(piece, playbackDeadlineMs(piece - head.first, pieceLength, window.bitrate), PieceUse.PLAYBACK)
                        } else prefer(piece)
                    }
                }
            }
            for (waiter in demands) {
                if (waiter.use == PieceUse.PREVIEW || waiter.use == PieceUse.VERIFIED_ONLY) continue
                val window = playbackWindows[waiter.ref.probeBudgetId]
                if (window != null && waiter.seekGeneration < window.generation) continue
                if (window != null && waiter.use == PieceUse.PLAYBACK) {
                    prefer(waiter.key.index)
                } else add(waiter.key.index, if (waiter.use == PieceUse.PLAYBACK) 1_000 else 0, waiter.use)
            }
            for ((id, budget) in previewJobs) {
                budget.waitingForPlan = false
                budget.exhausted = false
                if (nowNs - budget.expiresNs >= 0) continue
                val reads = demands.filter { it.use == PieceUse.PREVIEW && it.ref.probeBudgetId == id }
                    .map { it.key.index }.filter(::missing)
                val planned = budget.planned.filterKeys(::missing)
                val single = budget.limit != null && pieceLength >= 8 * 1024 * 1024
                if (budget.outstanding?.let { it !in planned && it !in reads } == true) budget.outstanding = null
                for (piece in reads) {
                    if (single && budget.outstanding != null && budget.outstanding != piece) continue
                    if (single) budget.outstanding = piece
                    add(piece, 0, PieceUse.PREVIEW)
                }
                for ((index, entry) in planned.entries.withIndex()) {
                    val (piece, size) = entry
                    if (single && budget.outstanding != null && budget.outstanding != piece) continue
                    if (!budget.charge(piece, size)) {
                        budget.exhausted = true
                        continue
                    }
                    if (single) budget.outstanding = piece
                    budget.waitingForPlan = true
                    add(piece, deadline(index), PieceUse.PREVIEW)
                }
            }
        } else {
            previewJobs.values.forEach { it.waitingForPlan = false }
        }
        focusUntilNs = when {
            !allowNetwork || next.isNotEmpty() -> null
            active.isNotEmpty() -> nowNs + 2_500_000_000L
            focusGraceExpired(nowNs) -> null
            else -> focusUntilNs
        }
        focused = allowNetwork && (next.isNotEmpty() || focusUntilNs != null)
        focusUses = uses
        for (piece in active.keys - next.keys) update(piece, null)
        applyPriorities(focused, preferred, force)
        for ((piece, delay) in next) {
            if (force || active[piece] != delay) update(piece, delay)
        }
        active = next
        prioritized = preferred
    }

    private fun deadline(index: Int) = when (index) {
        0 -> 0
        1 -> 100
        2 -> 200
        3 -> 350
        else -> 500
    }
}

/** Each distinct missing piece is charged at its full size, including the last torrent piece. */
internal fun expandedHeadTailBudget(limit: Long?, missingSizes: Collection<Int>): Long? =
    limit?.let { missingSizes.sumOf(Int::toLong).takeIf { bytes -> bytes > limit } }
