package com.btplayer.app.engine.bt

import com.btplayer.app.core.model.PieceTrackRole
import com.btplayer.app.core.model.TorrentFileRef
import com.btplayer.app.engine.assertEquals
import kotlinx.coroutines.Job
import org.libtorrent4j.Priority

class PlaybackBlockRetryTest {
    fun onlySlowFullyRequestedLargePiecesRetryWithAnotherSource() {
        fun retries(
            total: Int = 512, peers: Int? = 2, free: Int = 0, gain: Int = 1,
        ): List<Int> {
            val retry = PlaybackBlockRetry()
            return (0..30).filter { second ->
                val received = total / 2 + gain * second
                retry.shouldRetry(0L, second * SECOND_NS, received, total, total - received - free, peers)
            }
        }
        assertEquals(listOf(6, 14), retries())
        assertEquals(listOf(6, 14), retries(gain = 0, total = 1024))
        check(retries(total = 256).isEmpty())
        check(retries(peers = null).isEmpty())
        check(retries(peers = 1).isEmpty())
        check(retries(free = 1).isEmpty())
        check(retries(gain = 6).isEmpty())
    }

    fun progressAndNewReadsRestartObservationWithoutBypassingCooldown() {
        val retry = PlaybackBlockRetry()
        fun sample(second: Long, blocks: Int, started: Long = 0L) =
            retry.shouldRetry(started * SECOND_NS, second * SECOND_NS, blocks, 512, 512 - blocks, 3)
        for (s in 0L..5L) check(!sample(s, 200))
        check(!sample(6, 300))
        check(!sample(7, 302))
        check(!sample(8, 304))
        check(sample(9, 305))
        for (s in 10L..16L) check(!sample(s, 310, 10))
        check(sample(17, 310, 10))
        check(!sample(25, 320, 10)) // missing samples
        check(!sample(26, 110, 10)) // progress rolled back
        check(!sample(27, 112, 10))
        check(!sample(28, 114, 10))
        check(sample(29, 116, 10))
    }

    fun smallReservedTailDoesNotWaitForAProductiveRetry() {
        val retry = PlaybackBlockRetry()
        fun sample(second: Long, received: Int, started: Long = 0, peers: Int? = 2, free: Int = 0) =
            retry.shouldRetry(started * SECOND_NS, second * SECOND_NS, received, 512, 512 - received - free, peers)
        check(!sample(0, 200))
        check(!sample(1, 495))
        check(!sample(2, 496))
        check(!sample(3, 497))
        check(sample(4, 498) && retry.retryTailOnly)
        for (second in 5L..11L) check(!sample(second, 498))
        check(sample(12, 498) && retry.retryTailOnly)
        for (second in 13L..23L) check(!sample(second, 498))

        // A second blocked read must build its own observation, even with a single block left.
        check(!sample(24, 511, 24, peers = null))
        check(!sample(25, 511, 24, peers = 1))
        check(!sample(26, 511, 24, free = 1))
        check(!sample(27, 511, 24))
        check(!sample(28, 511, 24))
        check(sample(29, 511, 24) && retry.retryTailOnly)
        check(!sample(30, 511, 30))
        check(!sample(31, 511, 30))
        check(sample(32, 511, 30) && retry.retryTailOnly)
    }

    fun releasedReservationDoesNotHideAnUnchangedTail() {
        val retry = PlaybackBlockRetry()
        fun sample(s: Long, requested: Int, received: Int = 511) =
            retry.shouldRetry(0, s * SECOND_NS, received, 512, requested, 2)
        for (s in 0L..6L) check(!sample(s, 0)) // never reserved
        check(!sample(7, 2, 510))
        check(!sample(8, 0)) // new progress while unreserved
        check(!sample(9, 0))
        check(!sample(10, 1))
        check(!sample(11, 1))
        check(sample(12, 0) && retry.retryTailOnly)
    }

    fun tailObservationResetsOnGapsAndHealthyTransfers() {
        val retry = PlaybackBlockRetry()
        fun sample(second: Long, received: Int) =
            retry.shouldRetry(0, second * SECOND_NS, received, 512, 512 - received, 2)
        check(!sample(0, 496))
        check(!sample(1, 497))
        check(!sample(2, 506))
        check(!sample(3, 507))
        check(!sample(6, 509))
        check(!sample(7, 508))
        check(!sample(8, 508))
        check(sample(9, 508) && retry.retryTailOnly)
        // Crossing into the tail at the normal 6 s threshold must not consume a retry on a
        // deadline refresh, otherwise the tail is locked out for another 8 s.
        val crossing = PlaybackBlockRetry()
        for (s in 0L..8L) {
            val remaining = if (s < 6) 17 else 16
            val fired = crossing.shouldRetry(0, s * SECOND_NS, 512 - remaining, 512, remaining, 2)
            check(fired == (s == 8L))
        }
        check(crossing.retryTailOnly)
        val late = PlaybackBlockRetry()
        for (s in 22L..30L) check(!late.shouldRetry(0, s * SECOND_NS, 511, 512, 1, 2))
    }

    fun largerTailsRequireASecondStallAfterRealProgress() {
        fun secondAttempt(initial: Int, after: Int): Boolean {
            val retry = PlaybackBlockRetry()
            for (s in 0L..14L) {
                val blocks = if (s < 7) initial else after
                val attempt = retry.shouldRetry(0L, s * SECOND_NS, blocks, 512, 512 - blocks, 2)
                check(attempt == (s == 6L || s == 14L))
                if (s == 6L) check(!retry.retryTailOnly)
            }
            return retry.retryTailOnly
        }
        check(secondAttempt(295, 474))
        check(!secondAttempt(200, 370)) // most of the tail remains
        check(!secondAttempt(442, 474)) // still at most four blocks per second
        check(!secondAttempt(474, 474)) // no response to the first attempt
    }

    fun seedRetentionKeepsOverlappingWindowsAndRetriesIndependent() {
        var closes = true
        val changes = mutableListOf<Boolean>()
        val retention = PlaybackSeedRetention({ closes }) { value ->
            closes = value
            changes.add(value)
        }
        val window = PlaybackSeedRetention.Reason.PLAYBACK_WINDOW
        retention.applyPriorities(1, true, window) {
            retention.applyPriorities(1, true) { check(!closes) }
        }
        retention.applyPriorities(1, false) { check(!closes) }
        check(!closes)
        retention.applyPriorities(1, true) { check(!closes) }
        retention.applyPriorities(1, false, window) { check(!closes) }
        check(!closes)
        retention.applyPriorities(1, true, window) { check(!closes) }
        retention.release(1)
        assertEquals(listOf(false, true), changes)

        retention.applyPriorities(2, true) { check(!closes) }
        check(runCatching { retention.applyPriorities(2, true, window) { error("picker failed") } }.isFailure)
        check(!closes)
        retention.applyPriorities(2, false) { check(!closes) }
        check(closes)
    }

    fun seedRetentionRestoresTheSessionAfterTheLastRecovery() {
        var closes = true
        val updates = mutableListOf<Boolean>()
        val retention = PlaybackSeedRetention({ closes }) { value ->
            closes = value
            updates.add(value)
        }
        retention.applyPriorities(1, true) { check(!closes) }
        retention.applyPriorities(1, true) { check(!closes) }
        retention.applyPriorities(2, true) { check(!closes) }
        retention.release(1)
        retention.release(1)
        check(!closes)
        retention.applyPriorities(2, false) { check(!closes) }
        check(closes)
        assertEquals(listOf(false, true), updates)
        retention.applyPriorities(3, true) { check(!closes) }
        retention.reset()
        retention.release(3)
        assertEquals(listOf(false, true, false, true), updates)
        val failed = runCatching { retention.applyPriorities(6, true) { error("picker failed") } }
        check(failed.isFailure && closes)
        // Honor an already disabled session setting, including on shutdown.
        closes = false
        retention.applyPriorities(4, true) { check(!closes) }
        retention.release(4)
        retention.applyPriorities(5, true) { check(!closes) }
        retention.reset()
        check(!closes)
        assertEquals(6, updates.size)
    }

    fun tailRecoveryReleasesDeadlinesAndRestoresTheLatestPriorities() {
        val size = 8 * 1024 * 1024
        val scheduler = PieceScheduler(size)
        TorrentReadRef(TorrentFileRef("fixture", 0), 10L * size, 1, 1, Job(), release = {}).use { ref ->
            scheduler.openPlayback(ref.id, 0, 9, listOf(0..0, 9..9))
            fun demand(piece: Int) = PieceWaiter(ref, PieceUse.PLAYBACK, 0, null, piece.toLong() * size, 1).also {
                it.key = PieceKey("fixture", 1, piece)
                scheduler.demand(it, size, false)
            }
            val read = demand(2)
            val verified = mutableSetOf<Int>()
            val deadlines = mutableMapOf<Int, Int>()
            val priorities = Array(12) { if (it < 11) Priority.DEFAULT else Priority.IGNORE }
            var plan = PiecePriorityPlan(priorities.copyOf(), emptySet(), (0..9).toSet())
            fun apply(second: Long, force: Boolean = false) {
                scheduler.apply(true, force, verified::contains, { focused, urgent, replay ->
                    val changes = plan.changes(focused, urgent, replay)
                    val replacement = plan.tailTransition(scheduler.tailPiece, verified.size, verified::contains)
                    if (replacement != null) replacement.copyInto(priorities)
                    else changes.forEach { (piece, priority) -> priorities[piece] = priority }
                }, { piece, delay ->
                    if (delay == null) deadlines.remove(piece) else deadlines[piece] = delay
                }, nowNs = second * SECOND_NS)
            }
            fun begin(second: Long) {
                check(!scheduler.beginTailRecovery(read, second * SECOND_NS, stalledTail = false))
                check(scheduler.beginTailRecovery(read, second * SECOND_NS, stalledTail = true))
                apply(second)
                assertEquals(mapOf(2 to 0), deadlines)
                assertEquals(listOf(2), priorities.indices.filter { priorities[it] != Priority.IGNORE })
            }
            apply(0)
            val original = priorities.toList()
            val originalDeadlines = deadlines.toMap()
            begin(1)
            // A previously requested background piece can finish during recovery.
            verified.add(8)
            apply(7)
            assertEquals(Priority.LOW, priorities[8])
            assertEquals(listOf(2, 8), priorities.indices.filter { priorities[it] != Priority.IGNORE })
            assertEquals(2, scheduler.tailPiece)
            apply(8)
            assertEquals(original, priorities.toList())
            assertEquals(originalDeadlines, deadlines)
            verified.clear()
            begin(9)
            plan = PiecePriorityPlan(Array(12) { if (it < 10) Priority.DEFAULT else Priority.IGNORE },
                emptySet(), (0..9).toSet(), previous = plan)
            apply(10, force = true)
            assertEquals(Priority.IGNORE, priorities[10])
            assertEquals(originalDeadlines, deadlines)
            begin(11)
            val competing = demand(6)
            apply(12)
            check(scheduler.tailPiece == null && deadlines[6] == 0 && deadlines[2] == 0)
            scheduler.remove(competing)
            scheduler.observePlaybackRead(ref.id, 2, 0, PieceUse.PLAYBACK, null)
            apply(13)
            begin(14)
            verified.add(2)
            apply(15)
            check(scheduler.tailPiece == null && 2 !in deadlines && 3 in deadlines)
            verified.clear()
            scheduler.invalidatePlaybackGaps()
            apply(16)
            begin(17)
            scheduler.hintPlayback(ref.id, 6, 1, indexedKeyframe = true)
            apply(18)
            check(scheduler.tailPiece == null && deadlines[6] == 0 && 2 !in deadlines)
        }
    }

    fun tailRecoveryRearmsWhenDroppingAnotherDeadline() {
        checkTailRearm(audio = 2)
        checkTailRearm(audio = 3)
    }

    fun tailRecoveryRearmsOnceForUnfinishedUntimedPrefetch() {
        checkTailRearm(audio = 2, prefetch = true)
        checkTailRearm(audio = 2, prefetch = true, completesBeforeRecovery = true)
    }

    private fun checkTailRearm(audio: Int, prefetch: Boolean = false, completesBeforeRecovery: Boolean = false) {
        val size = 8 * 1024 * 1024
        val scheduler = PieceScheduler(size)
        TorrentReadRef(TorrentFileRef("fixture", 0), 10L * size, 1, 1, Job(), release = {}).use { ref ->
            scheduler.openPlayback(ref.id, 0, 9, emptyList())
            val video = buildList {
                add(TrackPieceNeed(2, PieceTrackRole.VIDEO, 0, true))
                if (prefetch) add(TrackPieceNeed(3, PieceTrackRole.VIDEO, 15_000, false))
            }
            scheduler.updatePlaybackPlan(ref.id, DualTrackPlan(
                0, 1, 0, video, listOf(TrackPieceNeed(audio, PieceTrackRole.AUDIO, 0, true)),
            ))
            val read = PieceWaiter(ref, PieceUse.PLAYBACK, 0, null, 2L * size, 1).also {
                it.key = PieceKey("fixture", 1, 2)
                scheduler.demand(it, size, false)
            }
            // The final map alone cannot distinguish retained from reinstalled deadlines.
            val events = mutableListOf<Pair<Int, Int?>>()
            var priorities = emptySet<Int>()
            fun apply(second: Long) {
                events.clear()
                scheduler.apply(true, false, { completesBeforeRecovery && second > 0 && it == 3 },
                    { _, pieces, _ -> priorities = pieces.toSet() },
                    { piece, delay -> events.add(piece to delay) }, nowNs = second * SECOND_NS)
            }
            apply(0)
            assertEquals(setOf(2, audio), events.map { it.first }.toSet())
            assertEquals(if (prefetch || audio == 3) setOf(2, 3) else setOf(2), priorities)
            check(scheduler.beginTailRecovery(read, SECOND_NS, stalledTail = true))
            apply(1)
            assertEquals(setOf(2), priorities)
            when {
                audio == 3 -> assertEquals(listOf(3 to null, 2 to null, 2 to 0), events)
                prefetch && !completesBeforeRecovery -> assertEquals(listOf(2 to null, 2 to 0), events)
                else -> check(events.isEmpty())
            }
            apply(2)
            check(events.isEmpty())
            apply(8)
            if (audio == 2) check(events.isEmpty())
            else assertEquals(listOf(3 to 0), events)
            if (prefetch) assertEquals(if (completesBeforeRecovery) setOf(2) else setOf(2, 3), priorities)
        }
    }

    fun zeroDeadlinePrefetchYieldsToTheReaderButCompetingReadsDoNot() {
        val size = 8 * 1024 * 1024
        val scheduler = PieceScheduler(size)
        TorrentReadRef(TorrentFileRef("fixture", 0), 10L * size, 1, 1, Job(), release = {}).use { ref ->
            scheduler.openPlayback(ref.id, 0, 9, emptyList())
            fun demand(piece: Int) = PieceWaiter(ref, PieceUse.PLAYBACK, 0, null, piece.toLong() * size, 1).also {
                it.key = PieceKey("fixture", 1, piece)
                scheduler.demand(it, size, false)
            }
            val read = demand(2)
            fun plan(audio: Int) = scheduler.updatePlaybackPlan(ref.id, DualTrackPlan(
                0, 1, 0, listOf(TrackPieceNeed(2, PieceTrackRole.VIDEO, 0, true)),
                listOf(TrackPieceNeed(audio, PieceTrackRole.AUDIO, 0, true)),
            ))
            val deadlines = mutableMapOf<Int, Int>()
            val verified = mutableSetOf<Int>()
            fun apply(second: Long) = scheduler.apply(true, false, verified::contains, { _, _, _ -> },
                { piece, delay -> if (delay == null) deadlines.remove(piece) else deadlines[piece] = delay },
                nowNs = second * SECOND_NS)
            plan(3)
            apply(0)
            assertEquals(mapOf(2 to 0, 3 to 0), deadlines)
            check(!scheduler.beginTailRecovery(read, SECOND_NS, stalledTail = false))
            check(scheduler.beginTailRecovery(read, 2 * SECOND_NS, stalledTail = true))
            apply(2)
            assertEquals(mapOf(2 to 0), deadlines)
            val other = demand(3)
            apply(3)
            assertEquals(mapOf(2 to 0, 3 to 0), deadlines)
            check(scheduler.tailPiece == null && !scheduler.canRetryPlayback(read))
            check(!scheduler.beginTailRecovery(read, 3 * SECOND_NS, stalledTail = true))
            scheduler.remove(other)
            apply(4)
            check(scheduler.beginTailRecovery(read, 4 * SECOND_NS, stalledTail = true))
            plan(4)
            apply(5)
            assertEquals(mapOf(2 to 0), deadlines)
            verified.add(2)
            apply(6)
            check(scheduler.tailPiece == null)
            assertEquals(mapOf(4 to 0), deadlines)
        }
    }

    fun singleDeadlineStallCanRecoverWithoutDiscardingPlaybackDemand() {
        val size = 8 * 1024 * 1024
        val scheduler = PieceScheduler(size)
        TorrentReadRef(TorrentFileRef("fixture", 0), 10L * size, 1, 1, Job(), release = {}).use { ref ->
            scheduler.openPlayback(ref.id, 0, 9, listOf(0..0, 9..9))
            scheduler.updatePlaybackPlan(ref.id, DualTrackPlan(
                0, 1, 0,
                videoPieces = listOf(
                    TrackPieceNeed(2, PieceTrackRole.VIDEO, 0, true),
                    TrackPieceNeed(3, PieceTrackRole.VIDEO, 15_000, false),
                ),
                audioPieces = listOf(TrackPieceNeed(2, PieceTrackRole.AUDIO, 0, true)),
            ))
            val read = PieceWaiter(ref, PieceUse.PLAYBACK, 0, null, 2L * size, 1).also {
                it.key = PieceKey("fixture", 1, 2)
                scheduler.demand(it, size, false)
            }
            val deadlines = mutableMapOf<Int, Int>()
            var priorities = emptySet<Int>()
            fun apply(second: Long) {
                scheduler.apply(true, false, { false }, { _, pieces, _ -> priorities = pieces.toSet() },
                    { piece, delay ->
                        if (delay == null) deadlines.remove(piece) else deadlines[piece] = delay
                    }, nowNs = second * SECOND_NS)
            }
            apply(0)
            assertEquals(mapOf(2 to 0), deadlines)
            val initial = priorities
            check(3 in initial && 9 in initial)
            check(scheduler.canRetryPlayback(read))
            check(!scheduler.retryPlaybackBlocks(read, { false }, { error("sole deadline cleared") },
                { _, _ -> error("sole deadline requeued") }))
            check(scheduler.beginTailRecovery(read, 6 * SECOND_NS, stalledTail = false))
            apply(6)
            check(!scheduler.canRetryPlayback(read))
            assertEquals(setOf(2), priorities)
            assertEquals(mapOf(2 to 0), deadlines)
            apply(13)
            check(scheduler.tailPiece == null)
            assertEquals(initial, priorities)
            check(scheduler.beginTailRecovery(read, 17 * SECOND_NS, stalledTail = false))
            scheduler.openPlayback(99L, 0, 9, emptyList())
            apply(18)
            check(scheduler.tailPiece == null && !scheduler.canRetryPlayback(read))
            assertEquals(initial, priorities)
            assertEquals(mapOf(2 to 0), deadlines)
        }
    }

    fun refreshPreservesWindowAndSkipsSupersededOrCompetingReads() {
        val size = 8 * 1024 * 1024
        val scheduler = PieceScheduler(size)
        TorrentReadRef(TorrentFileRef("fixture", 0), 120L * size, 1, 1, Job(), release = {}).use { ref ->
            scheduler.openPlayback(ref.id, 0, 119, listOf(0..0, 119..119))
            val deadlines = linkedMapOf<Int, Int>()
            val verified = mutableSetOf<Int>()
            fun apply() = scheduler.apply(true, false, verified::contains, { _, _, _ -> }, { piece, delay ->
                if (delay == null) deadlines.remove(piece) else deadlines[piece] = delay
            })
            fun demand(piece: Int, use: PieceUse = PieceUse.PLAYBACK): PieceWaiter {
                val waiter = PieceWaiter(ref, use, 0, null, piece.toLong() * size, 1)
                waiter.key = PieceKey("fixture", 1, piece)
                scheduler.demand(waiter, size, false)
                apply()
                return waiter
            }
            val read = demand(4)
            val original = deadlines.toMap()
            var clears = 0
            fun refresh(finish: Boolean = false) = scheduler.retryPlaybackBlocks(read, verified::contains, {
                deadlines.clear()
                clears++
                if (finish) verified.add(4)
            }, { piece, delay -> deadlines[piece] = delay })
            check(refresh())
            assertEquals(original, deadlines)
            assertEquals(4, deadlines.keys.last())
            assertEquals(0, deadlines[4])
            check(0 !in deadlines && 119 !in deadlines)
            verified.addAll(original.keys - 4)
            check(!refresh())
            verified.clear()
            check(refresh(finish = true))
            check(4 !in deadlines)
            check(!refresh())
            verified.clear()

            val probe = demand(0, PieceUse.PROBE)
            check(!scheduler.canRetryPlayback(probe))
            check(!refresh())
            scheduler.remove(probe)
            val competing = demand(12)
            check(!refresh())
            scheduler.remove(competing)
            scheduler.hintPlayback(ref.id, 4, 1, indexedKeyframe = true)
            apply()
            check(scheduler.canRetryPlayback(read))
            scheduler.hintPlayback(ref.id, 7, 2, indexedKeyframe = true)
            apply()
            check(!refresh())
            scheduler.remove(read)
            check(!refresh())
            assertEquals(2, clears)
        }
    }

    fun onlyRetainedMpvProbeCanRecoverAfterSeek() {
        val size = 8 * 1024 * 1024
        val scheduler = PieceScheduler(size)
        TorrentReadRef(TorrentFileRef("fixture", 0), 10L * size, 1, 1, Job(), release = {}).use { ref ->
            scheduler.openPlayback(ref.id, 0, 9, emptyList())
            fun probe(committed: Boolean) = PieceWaiter(
                ref, PieceUse.PROBE, 0, null, size.toLong(), 1, committedMpvResponse = committed,
            ).also {
                it.key = PieceKey("fixture", 1, 1)
                scheduler.demand(it, size, false)
            }
            fun apply(second: Long) {
                scheduler.apply(true, false, { false }, { _, _, _ -> }, { _, _ -> }, nowNs = second * SECOND_NS)
            }

            val header = probe(false)
            val body = probe(true)
            apply(0)
            check(!scheduler.canRetryPlayback(body))
            scheduler.hintPlayback(ref.id, 1, 1, indexedKeyframe = true)
            apply(1)
            check(!scheduler.canRetryPlayback(header))
            check(scheduler.canRetryPlayback(body))
            check(scheduler.beginTailRecovery(body, 2 * SECOND_NS, stalledTail = true))
            apply(2)
            assertEquals(1, scheduler.tailPiece)
            scheduler.hintPlayback(ref.id, 3, 2, indexedKeyframe = true)
            apply(3)
            check(scheduler.tailPiece == null && !scheduler.canRetryPlayback(body))
            scheduler.hintPlayback(ref.id, 1, 3, indexedKeyframe = true)
            apply(4)
            check(scheduler.canRetryPlayback(body))
            scheduler.observePlaybackRead(ref.id, 1, 3, PieceUse.PLAYBACK, null)
            apply(5)
            check(!scheduler.canRetryPlayback(body))
        }
    }

    fun samePieceSeeksKeepTailRecoveryWithoutExtendingIt() {
        val size = 8 * 1024 * 1024
        val scheduler = PieceScheduler(size)
        TorrentReadRef(TorrentFileRef("fixture", 0), 10L * size, 1, 1, Job(), release = {}).use { ref ->
            scheduler.openPlayback(ref.id, 0, 9, emptyList())
            val read = PieceWaiter(ref, PieceUse.PLAYBACK, 0, null, 2L * size, 1).also {
                it.key = PieceKey("fixture", 1, 2)
                scheduler.demand(it, size, false)
            }
            val deadlines = mutableMapOf<Int, Int>()
            var priorities = emptySet<Int>()
            fun apply(second: Long) {
                scheduler.apply(true, false, { false }, { _, pieces, _ -> priorities = pieces.toSet() },
                    { piece, delay ->
                        if (delay == null) deadlines.remove(piece) else deadlines[piece] = delay
                    }, nowNs = second * SECOND_NS)
            }

            apply(0)
            scheduler.hintPlayback(ref.id, 2, 1, indexedKeyframe = true)
            apply(1)
            check(scheduler.beginTailRecovery(read, 2 * SECOND_NS, stalledTail = true))
            apply(2)
            // mpv is still using the original GET when the user seeks forward again.
            scheduler.hintPlayback(ref.id, 2, 2, indexedKeyframe = true)
            apply(8)
            assertEquals(2, scheduler.tailPiece)
            assertEquals(setOf(2), priorities)
            assertEquals(mapOf(2 to 0), deadlines)
            apply(9)
            check(scheduler.tailPiece == null && 3 in priorities)
            check(scheduler.canRetryPlayback(read))

            // A replacement GET targeting even the same piece retires the old waiter.
            scheduler.observePlaybackRead(ref.id, 2, 2, PieceUse.PLAYBACK, null)
            apply(10)
            check(!scheduler.canRetryPlayback(read))
            assertEquals(0, deadlines[2])
        }
    }

    private companion object { const val SECOND_NS = 1_000_000_000L }
}
