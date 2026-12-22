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

class PlaybackPieceWindowTest {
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
