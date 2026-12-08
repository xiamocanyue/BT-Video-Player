package com.btplayer.app.engine.bt

/** Coordinator-owned demand state for one native handle. */
internal class PieceScheduler(private val pieceLength: Int) {
    private data class Demand(val first: Int, val last: Int)
    private class Budget(val limit: Long?, val expiresNs: Long) {
        val charged = mutableSetOf<Int>()
        var used = 0L
        var outstanding: Int? = null
        var rejectedRead = false
        var exhausted = false
        var planned = emptyMap<Int, Int>()
        var waitingForPlan = false

        fun charge(piece: Int, size: Int): Boolean {
            if (piece in charged) return true
            if (limit != null && size > limit - used) return false
            charged.add(piece)
            used += size
            return true
        }
    }

    private val demands = mutableMapOf<PieceWaiter, Demand>()
    private val playbackHints = mutableMapOf<Long, Map<Int, Int>>()
    private val previewJobs = mutableMapOf<Long, Budget>()
    private val probeBudgets = mutableMapOf<Long, Budget>()
    private var active = emptyMap<Int, Int>()

    fun registerPreview(ref: Long, maxBytes: Long?, expiresNs: Long) {
        previewJobs[ref] = Budget(maxBytes, expiresNs)
    }

    /** Store required reads. A queued piece only spends budget when it is scheduled. */
    fun planPreview(ref: Long, pieces: Map<Int, Int>) {
        previewJobs[ref]?.let {
            it.planned = pieces
            it.waitingForPlan = false
            it.exhausted = false
        }
    }

    fun hintPlayback(ref: Long, seek: Int, first: Int, last: Int, bookends: List<Int>) {
        val pieces = mutableMapOf<Int, Int>()
        for (delta in -1..5) {
            val piece = seek.toLong() + delta
            if (piece in first.toLong()..last.toLong()) {
                pieces[piece.toInt()] = if (delta == -1) 100 else deadline(delta)
            }
        }
        for (piece in bookends) pieces.putIfAbsent(piece, 500)
        playbackHints[ref] = pieces
    }

    fun demand(waiter: PieceWaiter, pieceSize: Int, lastFilePiece: Int, havePiece: Boolean) {
        val piece = waiter.key.index
        val budget = when (waiter.use) {
            PieceUse.PLAYBACK -> null
            PieceUse.PROBE -> probeBudgets.getOrPut(waiter.ref.probeBudgetId) {
                Budget(maxOf(pieceLength.toLong(), 4L * 1024 * 1024), Long.MAX_VALUE)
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
        val forward = if (waiter.use == PieceUse.PLAYBACK) {
            val bytes = waiter.bitrate?.coerceIn(0, 1_000_000_000)?.let { it * 10 / 8 } ?: 4L * pieceLength
            (bytes / pieceLength).coerceIn(3, 5)
        } else 0
        demands[waiter] = Demand(piece, minOf(lastFilePiece.toLong(), piece + forward).toInt())
    }

    fun remove(waiter: PieceWaiter) { demands.remove(waiter) }

    fun closeRef(id: Long) {
        playbackHints.remove(id)
        previewJobs.remove(id)
        probeBudgets.remove(id)
    }

    val focused: Boolean get() = active.isNotEmpty()
    fun previewChargedBytes(id: Long): Long = previewJobs[id]?.used ?: 0L
    fun previewBudgetExhausted(id: Long): Boolean = previewJobs[id]?.let { it.exhausted || it.rejectedRead } == true
    fun previewWaitingForPlan(id: Long): Boolean = previewJobs[id]?.waitingForPlan == true

    fun apply(
        allowNetwork: Boolean,
        force: Boolean,
        isVerified: (Int) -> Boolean,
        resetPriorities: (Boolean, Set<Int>) -> Unit,
        update: (Int, Int?) -> Unit,
    ) {
        val next = mutableMapOf<Int, Int>()
        val verified = mutableMapOf<Int, Boolean>()
        fun missing(piece: Int) = !verified.getOrPut(piece) { isVerified(piece) }
        fun add(piece: Int, delay: Int) {
            if (missing(piece)) next.merge(piece, delay, ::minOf)
        }
        if (allowNetwork) {
            for (hint in playbackHints.values) hint.forEach(::add)
            for ((waiter, demand) in demands) {
                if (waiter.use == PieceUse.PREVIEW) continue
                for (piece in demand.first..demand.last) add(piece, deadline(piece - demand.first))
            }
            val now = System.nanoTime()
            for ((id, budget) in previewJobs) {
                budget.waitingForPlan = false
                budget.exhausted = false
                if (now - budget.expiresNs >= 0) continue
                val reads = demands.keys.filter { it.use == PieceUse.PREVIEW && it.ref.probeBudgetId == id }
                    .map { it.key.index }.filter(::missing)
                val planned = budget.planned.filterKeys(::missing)
                val single = budget.limit != null && pieceLength >= 8 * 1024 * 1024
                if (budget.outstanding?.let { it !in planned && it !in reads } == true) budget.outstanding = null
                for (piece in reads) {
                    if (single && budget.outstanding != null && budget.outstanding != piece) continue
                    if (single) budget.outstanding = piece
                    add(piece, 0)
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
                    add(piece, deadline(index))
                }
            }
        } else {
            previewJobs.values.forEach { it.waitingForPlan = false }
        }
        val focused = next.isNotEmpty()
        val reset = focused != this.focused || (force && focused)
        if (reset) resetPriorities(focused, next.keys)
        for ((piece, delay) in next) {
            if (reset || force || active[piece] != delay) update(piece, delay)
        }
        for (piece in active.keys - next.keys) update(piece, null)
        active = next
    }

    private fun deadline(index: Int) = when (index) {
        0 -> 0
        1 -> 100
        2 -> 200
        3 -> 350
        else -> 500
    }
}
