package com.btplayer.app.engine.bt

import com.btplayer.app.core.model.PieceTrackRole
import com.btplayer.app.core.model.TorrentFileRef
import com.btplayer.app.engine.assertEquals
import com.btplayer.app.engine.player.ContainerMediaIndex
import com.btplayer.app.engine.player.ContainerTrackIndex
import com.btplayer.app.engine.player.ContainerTrackType
import com.btplayer.app.engine.player.IndexedContainer
import com.btplayer.app.engine.preview.PreviewSlotPlan
import kotlinx.coroutines.Job
import org.libtorrent4j.Priority

class PlaybackPieceWindowTest {
    fun missingTailAndBlockedReadsStayUrgentAcrossBitfieldBoundaries() {
        val size = 8 * MIB
        for (count in listOf(16, 31, 32, 33, 48, 64, 1064)) {
            val last = count - 1
            val scheduler = PieceScheduler(size)
            TorrentReadRef(TorrentFileRef("fixture", 0), count.toLong() * size, 1, 1, Job(), release = {}).use { ref ->
                val bookends = listOf(0..0, last..last)
                scheduler.openPlayback(ref.id, 0, last, bookends)
                scheduler.updatePlaybackStartup(ref.id, bookends)
                scheduler.apply(true, false, { false }, { _, _, _ -> }, { _, _ -> })
                val waiter = PieceWaiter(ref, PieceUse.PLAYBACK, 0, null, 4L * size, 1)
                waiter.key = PieceKey("fixture", 1, 4)
                scheduler.demand(waiter, size, false)
                var targets = emptySet<Int>()
                var replayed = false
                val deadlines = mutableMapOf<Int, Int>()
                fun refresh(snapshotSize: Int, allSet: Boolean, verified: (Int) -> Boolean) {
                    scheduler.apply(
                        true, false, { it < snapshotSize && verified(it) },
                        { _, pieces, replay -> targets = pieces; replayed = replay },
                        { piece, delay -> if (delay == null) deadlines.remove(piece) else deadlines[piece] = delay },
                        lastMissingPiece = playbackScanEnd(count, snapshotSize, allSet),
                    )
                }

                refresh(count, false) { false }
                assertEquals(setOf(0, 4, 5, 6, last), targets)
                assertEquals(0, deadlines[4])
                check(replayed) // The head and tail lost startup deadlines but still need top priority.
                refresh(count, false) { false }
                check(!replayed)
                refresh(count, false) { it != last }
                assertEquals(setOf(last), targets)
                check(4 !in deadlines)
                refresh(last, true) { true }
                assertEquals(setOf(last), targets)
                refresh(count, true) { error("complete snapshot should skip per-piece checks") }
                check(targets.isEmpty() && deadlines.isEmpty())
            }
        }
    }

    fun previewExpandsOnlyForMissingBookends() {
        val piece = 32 * 1024 * 1024
        assertEquals(null, expandedHeadTailBudget(null, listOf(piece, piece)))
        assertEquals(null, expandedHeadTailBudget(piece.toLong(), listOf(piece)))
        assertEquals(piece.toLong() + 13, expandedHeadTailBudget(piece.toLong(), listOf(piece, 13)))
    }

    fun bookendsCoverFourMiBEvenWhenFileIsUnaligned() {
        assertEquals(listOf(0..4, 12..16), videoBookends(MIB / 2L, 16L * MIB, MIB))
        assertEquals(listOf(0..1, 3..4), videoBookends(MIB / 2L, 32L * MIB, 8 * MIB))
        assertEquals(listOf(0..2), videoBookends(MIB / 2L, 2L * MIB, MIB))
        assertEquals(emptyList<IntRange>(), videoBookends(0, 0, MIB))
    }

    fun interleavedTracksShareDeadlineSlotsAndRefillVerifiedPieces() {
        val scheduler = PieceScheduler(MIB)
        scheduler.openPlayback(1L, 0, 47, emptyList())
        fun shared(role: PieceTrackRole) = (18..29).map {
            TrackPieceNeed(it, role, (it - 18) * 800, urgent = true)
        }
        scheduler.updatePlaybackPlan(1L, DualTrackPlan(
            0, 1, 0, shared(PieceTrackRole.VIDEO), shared(PieceTrackRole.AUDIO),
        ))
        val deadlines = mutableMapOf<Int, Int>()
        fun apply(firstMissing: Int) {
            scheduler.apply(true, false, { it < firstMissing }, { _, pieces, _ ->
                assertEquals((firstMissing..29).toSet(), pieces)
            }, { piece, delay ->
                if (delay == null) deadlines.remove(piece) else deadlines[piece] = delay
            })
            assertEquals((firstMissing..firstMissing + 9).toSet(), deadlines.keys)
        }
        apply(18)
        assertEquals(7_000, deadlines[27])
        apply(19)
        assertEquals(8_000, deadlines[28])
    }

    fun mixedTracksKeepBothQuotasAndTheEarlierSharedDeadline() {
        val scheduler = PieceScheduler(MIB)
        scheduler.openPlayback(1L, 0, 63, emptyList())
        val video = (1..8).map { TrackPieceNeed(it, PieceTrackRole.VIDEO, (it - 1) * 1_000, true) }
        val audio = (41..45).map { TrackPieceNeed(it, PieceTrackRole.AUDIO, (it - 41) * 500, true) } +
            TrackPieceNeed(5, PieceTrackRole.AUDIO, 2_500, true)
        scheduler.updatePlaybackPlan(1L, DualTrackPlan(0, 1, 0, video, audio))
        val deadlines = mutableMapOf<Int, Int>()
        scheduler.apply(true, false, { false }, { _, pieces, _ ->
            assertEquals((1..8).toSet() + (41..45), pieces)
        }, { piece, delay -> deadlines[piece] = checkNotNull(delay) })
        assertEquals((1..5).toSet() + (41..45), deadlines.keys)
        // The sixth audio entry also needs a timed video piece, but 1.5 s sooner.
        assertEquals(2_500, deadlines[5])
    }

    fun sharedPrefetchCountsDistinctBytesAndStopsWhenPaused() {
        val scheduler = PieceScheduler(8 * MIB)
        scheduler.openPlayback(1L, 0, 31, emptyList())
        fun needs(role: PieceTrackRole) = (2..6).map {
            TrackPieceNeed(it, role, if (it == 2) 0 else 12_000 + it * 2_000, it == 2)
        }
        val plan = DualTrackPlan(0, 1, 0, needs(PieceTrackRole.VIDEO), needs(PieceTrackRole.AUDIO))
        val deadlines = mutableMapOf<Int, Int>()
        fun apply(paused: Boolean, expected: Set<Int>) {
            scheduler.updatePlaybackPlan(1L, plan.copy(paused = paused))
            scheduler.apply(true, false, { false }, { _, pieces, _ -> assertEquals(expected, pieces) },
                { piece, delay -> deadlines[piece] = checkNotNull(delay) })
            assertEquals(mapOf(2 to 0), deadlines)
        }
        apply(false, setOf(2, 3, 4, 5))
        apply(true, setOf(2))
        apply(false, setOf(2, 3, 4, 5))
    }

    fun playbackWindowUsesBitrateWithinByteBoundsAndAtLeastThreePieces() {
        assertEquals(16, playbackWindowPieces(MIB, null))
        assertEquals(8, playbackWindowPieces(MIB, 128_000))
        assertEquals(24, playbackWindowPieces(MIB, 8_000_000))
        assertEquals(64, playbackWindowPieces(MIB, Long.MAX_VALUE))
        assertEquals(3, playbackWindowPieces(32 * MIB, Long.MAX_VALUE))
    }

    fun realRangeClearsTheSeekHintAndIgnoresOlderGenerations() {
        val scheduler = PieceScheduler(MIB)
        scheduler.openPlayback(1, 0, 100, listOf(0..0, 100..100))
        scheduler.hintPlayback(1, 40, 1)
        var urgent = emptySet<Int>()
        fun refresh() = scheduler.apply(true, false, { false }, { _, pieces, _ -> urgent = pieces }, { _, _ -> })
        refresh()
        assertEquals(setOf(0, 39, 40, 41, 100), urgent)
        scheduler.observePlaybackRead(1, 20, 1, PieceUse.PLAYBACK, 1_000_000)
        scheduler.observePlaybackRead(1, 60, 0, PieceUse.PLAYBACK, 1_000_000)
        refresh()
        assertEquals((20..27).toSet() + setOf(0, 100), urgent)
    }

    fun startupProbeKeepsTheSeedUntilTheDownloadSelectionIsRestored() {
        val size = 8 * MIB
        val scheduler = PieceScheduler(size)
        val baseline = Array(24) { Priority.DEFAULT }
        val plan = PiecePriorityPlan(baseline, setOf(0, 23), baseline.indices.toSet())
        val picker = baseline.copyOf()
        var closes = true
        val updates = mutableListOf<Boolean>()
        val retention = PlaybackSeedRetention({ closes }) { value ->
            if (value) check(picker[1] != Priority.IGNORE)
            closes = value
            updates.add(value)
        }
        val verified = mutableSetOf(23)
        fun apply() = scheduler.apply(true, false, verified::contains, { focused, urgent, force ->
            plan.applyChanges(1, retention, focused, urgent, force, scheduler.restrictToPlayback) { changes ->
                if (scheduler.restrictToPlayback) check(!closes)
                changes.forEach { (piece, priority) -> picker[piece] = priority }
            }
        }, { _, _ -> })

        TorrentReadRef(TorrentFileRef("seed", 0), 24L * size, 1, 1, Job(), release = {}).use { ref ->
            scheduler.openPlayback(ref.id, 0, 23, listOf(0..0, 23..23))
            val probe = PieceWaiter(ref, PieceUse.PROBE, 0, null, 0L, 1)
            probe.key = PieceKey("seed", 1, 0)
            scheduler.demand(probe, size, false)
            apply()
            apply()
            check(!closes)
            assertEquals(listOf(0), picker.indices.filter { picker[it] != Priority.IGNORE })
            verified.add(0)
            apply()
            check(closes && picker.none { it == Priority.IGNORE })
            assertEquals(listOf(false, true), updates)
            scheduler.remove(probe)
            scheduler.closeRef(ref.id)
        }
    }

    fun blockedReadsIsolatePinnedPiecesAndRestoreSelection() {
        val size = 8 * MIB
        val scheduler = PieceScheduler(size)
        val baseline = Array(1068) { Priority.DEFAULT }
        baseline[1066] = Priority.TOP_PRIORITY
        baseline[1067] = Priority.IGNORE
        val playing = (0..1063).toSet()
        val plan = PiecePriorityPlan(baseline, setOf(0, 1063), playing, companionPieces = setOf(1066))
        val picker = baseline.copyOf()
        fun apply(force: Boolean = false, allowed: Boolean = true): Int {
            var writes = 0
            scheduler.apply(allowed, force, { false }, { focus, urgent, replay ->
                val changes = plan.changes(focus, urgent, replay, scheduler.restrictToPlayback)
                changes.forEach { (piece, priority) -> picker[piece] = priority }
                writes = changes.size
            }, { _, _ -> })
            return writes
        }
        TorrentReadRef(TorrentFileRef("fixture", 0), 1064L * size, 1, 1, Job(), release = {}).use { ref ->
            scheduler.openPlayback(ref.id, 0, 1063, emptyList())
            fun waitFor(piece: Int, use: PieceUse): PieceWaiter {
                val waiter = PieceWaiter(ref, use, 0, null, piece.toLong() * size, 1)
                waiter.key = PieceKey("fixture", 1, piece)
                scheduler.demand(waiter, size, false)
                return waiter
            }
            val probe = waitFor(1, PieceUse.PROBE)
            apply()
            assertEquals(listOf(1), picker.indices.filter { picker[it] != Priority.IGNORE })
            val blocked = waitFor(4, PieceUse.PLAYBACK)
            apply()
            assertEquals(listOf(1, 4, 5, 6), picker.indices.filter { picker[it] != Priority.IGNORE })
            assertEquals(0, apply())
            scheduler.remove(probe)
            assertEquals(1, apply())
            assertEquals(Priority.IGNORE, picker[1])
            // Native FILE_PRIO can restore the entire file selection while the read is still blocked.
            baseline.copyInto(picker)
            apply(force = true)
            assertEquals(listOf(4, 5, 6), picker.indices.filter { picker[it] != Priority.IGNORE })
            check((4..6).all { picker[it] == Priority.TOP_PRIORITY })
            apply(allowed = false)
            check(!scheduler.restrictToPlayback)
            apply()
            check(scheduler.restrictToPlayback)
            scheduler.hintPlayback(ref.id, 700, 1)
            apply()
            check(!scheduler.restrictToPlayback)
            assertEquals(Priority.TWO, picker[4])
            assertEquals(Priority.LOW, picker[1065])
            assertEquals(Priority.TWO, picker[1066])
            assertEquals(Priority.IGNORE, picker[1067])
            scheduler.remove(blocked)
            scheduler.closeRef(ref.id)
        }
    }

    fun lowBufferKeepsBothTracksAndReleasesWithoutTimedWork() {
        val scheduler = PieceScheduler(8 * MIB)
        val plan = PiecePriorityPlan(Array(80) { Priority.DEFAULT }, emptySet(), (0..79).toSet())
        val picker = Array(80) { Priority.DEFAULT }
        var verified = false
        fun apply() {
            scheduler.apply(true, false, { verified }, { focus, urgent, replay ->
                plan.changes(focus, urgent, replay, scheduler.restrictToPlayback)
                    .forEach { (piece, priority) -> picker[piece] = priority }
            }, { _, _ -> })
        }
        scheduler.openPlayback(1, 0, 79, emptyList())
        scheduler.updatePlaybackPlan(1, DualTrackPlan(0, 1, 0,
            listOf(TrackPieceNeed(2, PieceTrackRole.VIDEO, 0, true)),
            listOf(TrackPieceNeed(67, PieceTrackRole.AUDIO, 500, true))))
        fun pressure(ms: Long?, paused: Boolean = false, blocked: Boolean = false): Boolean {
            scheduler.updatePlaybackPressure(1, paused, ms, blocked)
            apply()
            return scheduler.restrictToPlayback
        }
        check(!pressure(null) && !pressure(5_000))
        check(pressure(4_999) && pressure(11_999))
        assertEquals(listOf(2, 67), picker.indices.filter { picker[it] != Priority.IGNORE })
        check(!pressure(12_000))
        check(pressure(20_000, blocked = true))
        check(!pressure(0, paused = true))
        check(pressure(0))
        verified = true
        apply()
        check(!scheduler.restrictToPlayback && picker.none { it == Priority.IGNORE })
        verified = false
        apply()
        check(scheduler.restrictToPlayback)
        scheduler.closeRef(1)
        apply()
        check(!scheduler.restrictToPlayback && picker.none { it == Priority.IGNORE })
        check(!scheduler.updatePlaybackPressure(1, false, 0, true))
    }

    fun blockedPlaybackReadsRetainImmediateDeadlinesAcrossFallbackWindows() {
        val size = 8 * MIB
        val scheduler = PieceScheduler(size)
        TorrentReadRef(TorrentFileRef("fixture", 0), 1064L * size, 1, 1, Job(), release = {}).use { ref ->
            scheduler.openPlayback(ref.id, 0, 1063, emptyList())
            val deadlines = mutableMapOf<Int, Int>()
            val updates = mutableListOf<Int>()
            val verified = mutableSetOf<Int>()
            fun apply() {
                updates.clear()
                scheduler.apply(true, false, verified::contains, { _, _, _ -> }, { piece, delay ->
                    updates.add(piece)
                    if (delay == null) deadlines.remove(piece) else deadlines[piece] = delay
                })
            }
            fun block(piece: Int): PieceWaiter {
                val waiter = PieceWaiter(ref, PieceUse.PLAYBACK, 0, null, piece.toLong() * size, 1)
                waiter.key = PieceKey("fixture", 1, piece)
                scheduler.demand(waiter, size, false)
                return waiter
            }

            val first = block(579)
            apply()
            assertEquals(0, deadlines[579])
            check(deadlines.getValue(580) > 0)
            val duplicate = block(579)
            val second = block(607)
            apply()
            assertEquals(0, deadlines[579])
            assertEquals(0, deadlines[607])
            check(579 !in updates && 580 !in deadlines)
            scheduler.remove(first)
            apply()
            check(updates.isEmpty())
            scheduler.remove(duplicate)
            apply()
            check(579 !in deadlines && deadlines[607] == 0)
            verified.add(607)
            apply()
            check(607 !in deadlines)
            verified.clear()
            scheduler.invalidatePlaybackGaps()
            scheduler.hintPlayback(ref.id, 700, 1)
            apply()
            check(607 !in deadlines && deadlines.getValue(700) > 0)
            scheduler.remove(second)
            scheduler.closeRef(ref.id)
            apply()
            check(deadlines.isEmpty())
        }
    }

    fun cachedRunStillPrefetchesPastTheBoundaryAndLimitsTimedPieces() {
        assertEquals(listOf(41, 42, 43), missingPlaybackPieces(35, 100, 3) { it <= 40 })
        val scheduler = PieceScheduler(MIB)
        scheduler.openPlayback(1, 1, 100, listOf(1..1, 100..100))
        scheduler.observePlaybackRead(1, 35, 0, PieceUse.PLAYBACK, 8_388_608)
        var prioritized = emptySet<Int>()
        val deadlines = mutableMapOf<Int, Int>()
        scheduler.apply(true, false, { it <= 40 }, { _, pieces, _ -> prioritized = pieces }, { piece, delay ->
            if (delay != null) deadlines[piece] = delay
        })
        assertEquals((41..59).toSet() + 100, prioritized)
        assertEquals(mapOf(41 to 6_000, 42 to 7_000, 43 to 8_000), deadlines)
        assertEquals(1_000, playbackDeadlineMs(0, MIB, 8_388_608))
        scheduler.hintPlayback(1, 35, 1)
        scheduler.apply(true, false, { it in 35..40 }, { _, pieces, _ -> prioritized = pieces }, { piece, delay ->
            if (delay != null) deadlines[piece] = delay else deadlines.remove(piece)
        })
        assertEquals(setOf(1, 41, 100), prioritized)
        assertEquals(mapOf(41 to 6_000), deadlines)
    }

    fun unregisteredDualTrackReadsNeverClaimDeadlines() {
        val scheduler = PieceScheduler(8 * MIB)
        val video = TrackPieceNeed(18, PieceTrackRole.VIDEO, 0, true)
        val audio = TrackPieceNeed(29, PieceTrackRole.AUDIO, 5_500, true)
        scheduler.openPlayback(1, 0, 47, emptyList())
        scheduler.updatePlaybackPlan(1, DualTrackPlan(0, 1, 15_000, listOf(video), listOf(audio)))

        // advanceSeek can be followed by a disconnect or a rejected read before demand().
        scheduler.observePlaybackRead(1, 23, 0, PieceUse.PLAYBACK, null)
        scheduler.observePlaybackRead(1, 29, 0, PieceUse.PLAYBACK, null)
        val deadlines = mutableMapOf<Int, Int?>()
        scheduler.apply(true, false, { false }, { _, pieces, _ ->
            assertEquals(setOf(18, 29), pieces)
        }, { piece, delay -> deadlines[piece] = delay })
        assertEquals(mapOf(18 to 0, 29 to 5_500), deadlines)
    }

    fun cancelledDualTrackReadsReleaseOnlyTheirExtraDeadlines() {
        val size = 8 * MIB
        val scheduler = PieceScheduler(size)
        val video = TrackPieceNeed(18, PieceTrackRole.VIDEO, 0, true)
        val future = TrackPieceNeed(19, PieceTrackRole.VIDEO, 5_500, true)
        val audio = TrackPieceNeed(29, PieceTrackRole.AUDIO, 0, true)
        val plan = DualTrackPlan(0, 1, 15_000, listOf(video, future), listOf(audio))
        val deadlines = mutableMapOf<Int, Int>()
        var preferred = emptySet<Int>()
        fun apply() = scheduler.apply(true, false, { false }, { _, pieces, _ -> preferred = pieces },
            { piece, delay -> if (delay == null) deadlines.remove(piece) else deadlines[piece] = delay })

        // Each Range response borrows its parent playback session's window.
        val session = 1L
        scheduler.openPlayback(session, 0, 47, emptyList())
        scheduler.updatePlaybackPlan(session, plan)
        TorrentReadRef(TorrentFileRef("fixture", 0), 48L * size, 2, 1, Job(), probeBudgetId = session, release = {}).use { ref ->
            fun block(piece: Int): PieceWaiter {
                val waiter = PieceWaiter(ref, PieceUse.PLAYBACK, 0, null, piece.toLong() * size, 1)
                waiter.key = PieceKey("fixture", 1, piece)
                scheduler.demand(waiter, size, false)
                return waiter
            }

            val first = block(23)
            val duplicate = block(23)
            val prefetch = block(19)
            apply()
            check(deadlines[23] == 0 && deadlines[19] == 0)
            scheduler.remove(first)
            apply()
            check(deadlines[23] == 0 && 23 in preferred)
            scheduler.remove(duplicate)
            scheduler.remove(prefetch)
            apply()
            check(23 !in preferred && 23 !in deadlines)
            assertEquals(mapOf(18 to 0, 19 to 5_500, 29 to 0), deadlines)

            // A new audio selection can arrive without a seek or backend replacement.
            val oldAudio = block(29)
            apply()
            assertEquals(PieceTrackRole.AUDIO, scheduler.roleForPiece(29))
            scheduler.updatePlaybackPlan(session, plan.copy(audioPieces = listOf(audio.copy(piece = 30))))
            apply()
            check(deadlines[29] == 0 && deadlines[30] == 0)
            scheduler.remove(oldAudio)
            apply()
            check(29 !in preferred)
            assertEquals(mapOf(18 to 0, 19 to 5_500, 30 to 0), deadlines)
        }
    }

    /**
     * Reproduces Sample B (4966160 at 546.9..556.9s): video pieces 334..341, audio pieces 474..483,
     * verifying both 336 & 477 stay prioritized at 550s, alternating GETs never evict the other track,
     * and gap pieces 342..473 are NEVER promoted.
     */
    fun dualTrackSampleBKeepsVideo336AndAudio477WithoutPromotingGap() {
        val videoTrack = ContainerTrackIndex(
            trackId = 1, type = ContainerTrackType.VIDEO, durationMs = 4_876_701L,
            syncTimesMs = longArrayOf(546_000L, 550_000L, 556_000L),
            syncOffsets = longArrayOf(334L * MIB, 336L * MIB, 341L * MIB),
            syncLengths = intArrayOf(64_000, 64_000, 64_000),
            segStartMs = longArrayOf(546_900L, 548_000L, 550_000L, 552_000L, 554_000L, 556_000L, 562_000L),
            segEndMs = longArrayOf(548_000L, 550_000L, 552_000L, 554_000L, 556_000L, 558_000L, 565_000L),
            segOffsets = longArrayOf(334L * MIB, 335L * MIB, 336L * MIB, 338L * MIB, 340L * MIB, 341L * MIB, 345L * MIB),
            segLengths = intArrayOf(MIB, MIB, MIB, MIB, MIB, MIB, MIB),
        )
        val audioTrack1 = ContainerTrackIndex(
            trackId = 2, type = ContainerTrackType.AUDIO, durationMs = 4_876_701L,
            syncTimesMs = LongArray(0), syncOffsets = LongArray(0), syncLengths = IntArray(0),
            segStartMs = longArrayOf(546_900L, 548_000L, 550_000L, 552_000L, 554_000L, 556_000L, 562_000L),
            segEndMs = longArrayOf(548_000L, 550_000L, 552_000L, 554_000L, 556_000L, 558_000L, 565_000L),
            segOffsets = longArrayOf(474L * MIB, 475L * MIB, 477L * MIB, 479L * MIB, 481L * MIB, 483L * MIB, 488L * MIB),
            segLengths = intArrayOf(48_000, 48_000, 48_000, 48_000, 48_000, 48_000, 48_000),
        )
        val audioTrack2 = ContainerTrackIndex(
            trackId = 3, type = ContainerTrackType.AUDIO, durationMs = 4_876_701L,
            syncTimesMs = LongArray(0), syncOffsets = LongArray(0), syncLengths = IntArray(0),
            segStartMs = longArrayOf(550_000L), segEndMs = longArrayOf(556_000L),
            segOffsets = longArrayOf(520L * MIB), segLengths = intArrayOf(48_000),
        )
        val media = ContainerMediaIndex(
            container = IndexedContainer.MP4, durationMs = 4_876_701L,
            videoTracks = listOf(videoTrack), audioTracks = listOf(audioTrack1, audioTrack2), exact = true,
        )
        val fileSize = 3_165_502_998L
        val plan550 = requireNotNull(
            buildDualTrackPlan(media, 0L, fileSize, MIB, positionMs = 550_000L, generation = 1L, epoch = 1L, audioTrackId = 2),
        )
        val scheduler = PieceScheduler(MIB)
        scheduler.openPlayback(1L, 0, 3018, listOf(0..0, 3018..3018))
        scheduler.updatePlaybackPlan(1L, plan550)

        var prioritized = emptySet<Int>()
        val deadlines = mutableMapOf<Int, Int>()
        fun apply(verified: Set<Int> = emptySet()) = scheduler.apply(
            true, false, { it in verified }, { _, pieces, _ -> prioritized = pieces },
            { piece, dl -> if (dl == null) deadlines.remove(piece) else deadlines[piece] = dl },
        )
        apply()
        // At exactly 550s neither track should prefetch the segment that just ended.
        assertEquals(336, plan550.videoPieces.first().piece)
        assertEquals(477, plan550.audioPieces.first().piece)
        check(335 !in prioritized && 335 !in deadlines && 475 !in prioritized && 475 !in deadlines)
        // Both video 336 and audio 477 MUST be prioritized and timed!
        check(336 in prioritized && 336 in deadlines) { "video 336 missing: $prioritized" }
        check(477 in prioritized && 477 in deadlines) { "audio 477 missing: $prioritized" }
        assertEquals(PieceTrackRole.VIDEO, scheduler.roleForPiece(336))
        assertEquals(PieceTrackRole.AUDIO, scheduler.roleForPiece(477))
        // Gap pieces 346..473 between video and audio must NEVER be promoted!
        check((346..473).none { it in prioritized }) { "gap promoted: ${prioritized.filter { it in 346..473 }}" }

        // Alternating GET reads on 336 and 477 must NOT evict each other!
        scheduler.observePlaybackRead(1L, 336, 1L, PieceUse.PLAYBACK, 5_000_000L)
        apply()
        check(336 in deadlines && 477 in deadlines)
        scheduler.observePlaybackRead(1L, 477, 1L, PieceUse.PLAYBACK, 5_000_000L)
        apply()
        check(336 in deadlines && 477 in deadlines)

        // Stale generation/epoch plan must be ignored!
        val stalePlan = requireNotNull(
            buildDualTrackPlan(media, 0L, fileSize, MIB, positionMs = 546_900L, generation = 0L, epoch = 1L, audioTrackId = 2),
        )
        scheduler.updatePlaybackPlan(1L, stalePlan)
        apply()
        check(336 in deadlines && 477 in deadlines)

        // Switching to audio track 3 shifts audio demand to piece 520 and revokes 477!
        val switchedPlan = requireNotNull(
            buildDualTrackPlan(media, 0L, fileSize, MIB, positionMs = 550_000L, generation = 2L, epoch = 1L, audioTrackId = 3),
        )
        scheduler.updatePlaybackPlan(1L, switchedPlan)
        apply()
        check(520 in deadlines && 477 !in deadlines && 336 in deadlines)

        // Second session using 336 keeps 336 alive even when session 1 closes; closing session 2 revokes all deadlines!
        scheduler.openPlayback(2L, 0, 3018, listOf(0..0, 3018..3018))
        scheduler.updatePlaybackPlan(2L, plan550)
        scheduler.closeRef(1L)
        apply()
        check(336 in deadlines && 477 in deadlines && 520 !in deadlines)
        scheduler.closeRef(2L)
        apply()
        check(deadlines.isEmpty())
    }

    fun playbackTakesOverBeforePreviewRevocationRechecksDemand() {
        val scheduler = PieceScheduler(MIB)
        val deadlines = mutableSetOf<Int>()
        fun apply() {
            scheduler.apply(true, false, { false }, { _, _, _ -> }, { piece, delay ->
                if (delay == null) deadlines.remove(piece) else deadlines.add(piece)
            })
        }
        scheduler.registerPreview(1L, null, Long.MAX_VALUE)
        scheduler.planPreview(1L, mapOf(90 to MIB))
        apply()
        check(scheduler.hasMissingDemand && 90 in deadlines)
        var revocations = 0
        scheduler.openPlayback(2L, 0, 100, emptyList()) {
            revocations++
            scheduler.closeRef(1L)
            apply()
            check(90 !in deadlines)
            check(scheduler.hasPlaybackSession)
        }
        assertEquals(1, revocations)
        scheduler.closeRef(2L)
        apply()
        check(!scheduler.hasPlaybackSession && !scheduler.hasMissingDemand)
    }

    fun playbackIgnoresPreviewReadsAndRollingPlansUntilTheLastSessionCloses() {
        val scheduler = PieceScheduler(MIB)
        val deadlines = mutableMapOf<Int, Int>()
        val changes = mutableListOf<Int>()
        var preferred = emptySet<Int>()
        fun apply() {
            changes.clear()
            scheduler.apply(true, false, { false }, { _, pieces, _ -> preferred = pieces }, { piece, delay ->
                changes.add(piece)
                if (delay == null) deadlines.remove(piece) else deadlines[piece] = delay
            })
        }
        scheduler.registerPreview(3L, null, Long.MAX_VALUE)
        scheduler.planPreview(3L, mapOf(90 to MIB))
        apply()
        check(90 in deadlines && scheduler.previewWaitingForPlan(3L))
        val charged = scheduler.previewChargedBytes(3L)
        scheduler.openPlayback(1L, 0, 100, emptyList())
        scheduler.openPlayback(2L, 0, 100, emptyList())
        scheduler.observePlaybackRead(2L, 10, 0, PieceUse.PLAYBACK, 1_000_000)
        apply()
        check(90 !in deadlines && 90 !in preferred && !scheduler.previewWaitingForPlan(3L))
        check(deadlines.getValue(11) > 0)
        val before = deadlines.toMap()
        val playbackPieces = preferred.toSet()
        scheduler.planPreviewSlots(3L, listOf(PreviewSlotPlan(0, 0, 0, listOf(80)))) { MIB }
        // Simulate a preview HTTP response still draining while its owner is being revoked.
        TorrentReadRef(TorrentFileRef("demo", 0), 101L * MIB, 4, 1, Job(), probeBudgetId = 3, release = {}).use { ref ->
            val overlap = PieceWaiter(ref, PieceUse.PREVIEW, 0, null, 11L * MIB, 1)
            overlap.key = PieceKey("demo", 1, 11)
            val rejected = runCatching { scheduler.demand(overlap, MIB, false) }.exceptionOrNull()
            check(rejected is PreviewBlockedByPlayback)
            scheduler.closeRef(1L)
            apply()
            check(changes.isEmpty())
            assertEquals(before, deadlines)
            assertEquals(playbackPieces, preferred)
            assertEquals(setOf(PieceUse.PLAYBACK), scheduler.focusUses)
            assertEquals(charged, scheduler.previewChargedBytes(3L))
        }
        scheduler.closeRef(3L)
        scheduler.closeRef(2L)
        apply()
        check(deadlines.isEmpty())
        scheduler.registerPreview(5L, null, Long.MAX_VALUE)
        scheduler.planPreview(5L, mapOf(80 to MIB))
        apply()
        assertEquals(setOf(80), deadlines.keys)
    }

    fun blockedPreviewDropsDeadlinesAndResumesOnlyMissingPiecesWithinBudget() {
        val scheduler = PieceScheduler(MIB)
        val deadlines = mutableSetOf<Int>()
        val verified = mutableSetOf<Int>()
        fun apply(allowed: Boolean, expected: Set<Int>) {
            scheduler.apply(allowed, false, verified::contains, { focused, pieces, _ ->
                assertEquals(expected, pieces)
                assertEquals(expected.isNotEmpty(), focused)
            }, { piece, delay ->
                if (delay == null) deadlines.remove(piece) else deadlines.add(piece)
            })
            assertEquals(expected, deadlines)
            assertEquals(expected.isNotEmpty(), scheduler.hasMissingDemand)
            assertEquals(expected.isNotEmpty(), scheduler.previewWaitingForPlan(1L))
        }

        scheduler.registerPreview(1L, 2L * MIB, Long.MAX_VALUE)
        scheduler.planPreviewSlots(1L, listOf(PreviewSlotPlan(0, 0, 0, listOf(3, 4)))) { MIB }
        apply(false, emptySet())
        assertEquals(0L, scheduler.previewChargedBytes(1L))
        apply(true, setOf(3, 4))
        apply(false, emptySet())
        assertEquals(2L * MIB, scheduler.previewChargedBytes(1L))

        // A piece already in flight may finish verification while the network is blocked.
        verified.add(3)
        apply(true, setOf(4))
        check(!scheduler.previewBudgetExhausted(1L))
        assertEquals(2L * MIB, scheduler.previewChargedBytes(1L))
    }

    fun previewClosedOfflineCannotRestartFromALateResponse() {
        val scheduler = PieceScheduler(MIB)
        val deadlines = mutableSetOf<Int>()
        fun apply(allowed: Boolean) {
            scheduler.apply(allowed, false, { false }, { _, _, _ -> }, { piece, delay ->
                if (delay == null) deadlines.remove(piece) else deadlines.add(piece)
            })
        }

        scheduler.registerPreview(1L, null, Long.MAX_VALUE)
        scheduler.planPreview(1L, mapOf(5 to MIB))
        apply(true)
        assertEquals(setOf(5), deadlines)
        apply(false)
        scheduler.closeRef(1L)
        // An HTTP response owns a separate reference but shares the preview's budget ID.
        TorrentReadRef(TorrentFileRef("demo", 0), 10L * MIB, 2, 1, Job(), probeBudgetId = 1, release = {}).use { ref ->
            val late = PieceWaiter(ref, PieceUse.PREVIEW, 0, null, 6L * MIB, 1)
            late.key = PieceKey("demo", 1, 6)
            apply(true)
            check(deadlines.isEmpty() && !scheduler.hasMissingDemand)
            scheduler.registerPreview(3L, null, Long.MAX_VALUE)
            scheduler.planPreview(3L, mapOf(8 to MIB))
            val failure = runCatching { scheduler.demand(late, MIB, false) }.exceptionOrNull()
            check(failure is PieceUnavailable)
            apply(true)
            assertEquals(setOf(8), deadlines)
        }
    }

    fun rollingPreviewCapsActiveMissingTargetsInsteadOfFloodingAll() {
        val scheduler = PieceScheduler(MIB)
        scheduler.registerPreview(1L, null, Long.MAX_VALUE)
        val slots = (0 until 10).map { i -> PreviewSlotPlan(i, i * 1_000_000L, i.toLong() * 10 * MIB, listOf(i * 10)) }
        scheduler.planPreviewSlots(1L, slots) { MIB }
        val deadlines = mutableMapOf<Int, Int>()
        scheduler.apply(true, false, { false }, { _, _, _ -> }, { piece, dl ->
            if (dl == null) deadlines.remove(piece) else deadlines[piece] = dl
        })
        assertEquals(setOf(0, 10, 20), deadlines.keys)
    }

    private companion object { const val MIB = 1024 * 1024 }
}
