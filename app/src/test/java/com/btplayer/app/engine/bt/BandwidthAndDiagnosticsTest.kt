package com.btplayer.app.engine.bt

import com.btplayer.app.core.model.DownloadCounters
import com.btplayer.app.core.model.DownloadDiagnostics
import com.btplayer.app.core.model.PieceTrackRole
import com.btplayer.app.core.model.PieceWaitReport
import com.btplayer.app.core.model.PieceWaitResult
import com.btplayer.app.core.model.RuntimeTransferStats
import com.btplayer.app.core.model.TargetPieceDiagnostics
import com.btplayer.app.core.model.TorrentRuntimeDiagnostics
import com.btplayer.app.core.model.downloadReport
import com.btplayer.app.engine.assertEquals
import com.btplayer.app.ui.formatMegabytesPerSecond

class BandwidthAndDiagnosticsTest {
    fun verifiedTailReleasesBandwidthWithoutMaskingOtherPlaybackOrBlockedReads() {
        val coordinator = BandwidthCoordinator()
        var limit = 0
        val task = BandwidthCoordinator.TaskLimitAccessor("background", true, { limit }, { limit = it })
        val gap = BandwidthCoordinator.PlaybackDemandSnapshot("film", true, false, 2_000L, false)
        val tail = gap.copy(verifiedToEnd = true)
        fun apply(now: Long, vararg sessions: BandwidthCoordinator.PlaybackDemandSnapshot) =
            coordinator.evaluate(true, now, sessions.toList(), listOf(task))

        apply(0, gap)
        assertEquals(64 * 1024, limit)
        assertEquals(setOf("film"), apply(1, tail).activePlaybackIds)
        assertEquals(0, limit)
        apply(2, tail.copy(blockedOnMissingPiece = true))
        assertEquals(64 * 1024, limit)
        apply(3, tail.copy(continuousPlayableMs = null))
        assertEquals(0, limit)
        apply(10_000, tail, gap.copy(torrentId = "other"))
        assertEquals(64 * 1024, limit)
        apply(10_001, tail, gap.copy(torrentId = "other", paused = true))
        assertEquals(0, limit)
    }

    fun bandwidthCoordinatorHysteresisRestoreAndUserOverrideSafety() {
        val coordinator = BandwidthCoordinator(
            urgentBufferMs = 5_000L,
            moderateBufferMs = 12_000L,
            relaxBufferMs = 20_000L,
            minAdjustIntervalMs = 4_000L,
            sustainedRelaxMs = 6_000L,
            tightFloorBps = 64 * 1024,
            moderateLimitBps = 256 * 1024,
        )
        val limits = mutableMapOf("play" to 0, "bg1" to 0, "bg2" to 500_000)
        fun accessors() = listOf(
            BandwidthCoordinator.TaskLimitAccessor("play", true, { limits.getValue("play") }, { limits["play"] = it }),
            BandwidthCoordinator.TaskLimitAccessor("bg1", true, { limits.getValue("bg1") }, { limits["bg1"] = it }),
            BandwidthCoordinator.TaskLimitAccessor("bg2", true, { limits.getValue("bg2") }, { limits["bg2"] = it }),
        )

        // Unknown buffer (null) without blocked read must NOT be treated as 0 (no throttling!).
        var status = coordinator.evaluate(
            enabled = true, nowMs = 1_000L,
            playbacks = listOf(BandwidthCoordinator.PlaybackDemandSnapshot("play", true, false, null, false)),
            tasks = accessors(),
        )
        assertEquals(BandwidthCoordinator.ThrottleLevel.UNRESTRICTED, status.level)
        assertEquals(0, limits["bg1"])
        assertEquals(500_000, limits["bg2"])

        // Buffer drops below 5s -> tightens bg1 & bg2 (never touches play).
        status = coordinator.evaluate(
            enabled = true, nowMs = 2_000L,
            playbacks = listOf(BandwidthCoordinator.PlaybackDemandSnapshot("play", true, false, 3_000L, false)),
            tasks = accessors(),
        )
        assertEquals(BandwidthCoordinator.ThrottleLevel.TIGHT, status.level)
        assertEquals(0, limits["play"])
        assertEquals(64 * 1024, limits["bg1"])
        assertEquals(64 * 1024, limits["bg2"])

        // Brief recovery above 12s within minAdjustIntervalMs must NOT flap!
        status = coordinator.evaluate(
            enabled = true, nowMs = 4_000L,
            playbacks = listOf(BandwidthCoordinator.PlaybackDemandSnapshot("play", true, false, 15_000L, false)),
            tasks = accessors(),
        )
        assertEquals(BandwidthCoordinator.ThrottleLevel.TIGHT, status.level)

        // Sustained above 12s past minAdjustIntervalMs -> relaxes to MODERATE.
        status = coordinator.evaluate(
            enabled = true, nowMs = 9_000L,
            playbacks = listOf(BandwidthCoordinator.PlaybackDemandSnapshot("play", true, false, 15_000L, false)),
            tasks = accessors(),
        )
        assertEquals(BandwidthCoordinator.ThrottleLevel.MODERATE, status.level)
        assertEquals(256 * 1024, limits["bg1"])

        // User changes bg2 limit externally to 100_000 mid-session -> coordinator must preserve user's new value!
        limits["bg2"] = 100_000
        status = coordinator.evaluate(
            enabled = true, nowMs = 10_000L,
            playbacks = listOf(BandwidthCoordinator.PlaybackDemandSnapshot("play", true, false, 15_000L, false)),
            tasks = accessors(),
        )
        assertEquals(100_000, limits["bg2"])

        // Sustained > 20s -> restores UNRESTRICTED (bg1 back to 0, bg2 stays at user's 100_000!).
        coordinator.evaluate(
            enabled = true, nowMs = 15_000L,
            playbacks = listOf(BandwidthCoordinator.PlaybackDemandSnapshot("play", true, false, 25_000L, false)),
            tasks = accessors(),
        )
        status = coordinator.evaluate(
            enabled = true, nowMs = 22_000L,
            playbacks = listOf(BandwidthCoordinator.PlaybackDemandSnapshot("play", true, false, 25_000L, false)),
            tasks = accessors(),
        )
        assertEquals(BandwidthCoordinator.ThrottleLevel.UNRESTRICTED, status.level)
        assertEquals(0, limits["bg1"])
        assertEquals(100_000, limits["bg2"])

        // Blocked read tightens immediately; pausing playback or disabling toggle immediately restores!
        coordinator.evaluate(
            enabled = true, nowMs = 23_000L,
            playbacks = listOf(BandwidthCoordinator.PlaybackDemandSnapshot("play", true, false, null, true)),
            tasks = accessors(),
        )
        assertEquals(BandwidthCoordinator.ThrottleLevel.TIGHT, coordinator.currentLevel)
        assertEquals(64 * 1024, limits["bg1"])

        coordinator.evaluate(
            enabled = true, nowMs = 23_500L,
            playbacks = listOf(BandwidthCoordinator.PlaybackDemandSnapshot("play", true, paused = true, null, false)),
            tasks = accessors(),
        )
        assertEquals(BandwidthCoordinator.ThrottleLevel.UNRESTRICTED, coordinator.currentLevel)
        assertEquals(0, limits["bg1"])

        // Re-tighten then disable independent switch -> restores immediately.
        coordinator.evaluate(
            enabled = true, nowMs = 24_000L,
            playbacks = listOf(BandwidthCoordinator.PlaybackDemandSnapshot("play", true, false, 1_000L, true)),
            tasks = accessors(),
        )
        assertEquals(64 * 1024, limits["bg1"])
        coordinator.evaluate(
            enabled = false, nowMs = 24_100L,
            playbacks = listOf(BandwidthCoordinator.PlaybackDemandSnapshot("play", true, false, 1_000L, true)),
            tasks = accessors(),
        )
        assertEquals(BandwidthCoordinator.ThrottleLevel.UNRESTRICTED, coordinator.currentLevel)
        assertEquals(0, limits["bg1"])
    }

    fun relaxingPlaybackRestoresIntermediateLimitsBeforeDroppingTheOverride() {
        val coordinator = BandwidthCoordinator(minAdjustIntervalMs = 0L)
        val initial = mapOf("unlimited" to 0, "low" to 32, "equal" to 64, "mid" to 128, "moderate" to 256)
            .mapValues { it.value * 1024 }
        val limits = initial.toMutableMap()
        val tasks = initial.keys.map { id ->
            BandwidthCoordinator.TaskLimitAccessor(id, true, { limits.getValue(id) }, { limits[id] = it })
        }
        fun evaluate(now: Long, buffer: Long) = coordinator.evaluate(
            true, now, listOf(BandwidthCoordinator.PlaybackDemandSnapshot("play", true, false, buffer, false)), tasks,
        )

        val tight = evaluate(0, 1_000)
        assertEquals(setOf("unlimited", "mid", "moderate"), tight.throttledTaskLimits.keys)
        assertEquals(64 * 1024, limits["mid"])
        assertEquals(32 * 1024, limits["low"])
        val moderate = evaluate(1, 15_000)
        assertEquals(mapOf("unlimited" to 256 * 1024), moderate.throttledTaskLimits)
        assertEquals(128 * 1024, limits["mid"])
        assertEquals(256 * 1024, limits["moderate"])
        assertEquals(null, coordinator.activeOverride("mid"))
        evaluate(2, 15_000)
        coordinator.evaluate(true, 3, emptyList(), tasks)
        assertEquals(initial, limits)
    }

    fun resumeRequestKeepsTheOriginalLimitAcrossLateCallbacks() {
        val coordinator = BandwidthCoordinator(minAdjustIntervalMs = 0L)
        var limit = -1
        val task = BandwidthCoordinator.TaskLimitAccessor("bg", true, { limit }, { limit = it })
        fun evaluate(now: Long, buffer: Long) = coordinator.evaluate(
            true, now, listOf(BandwidthCoordinator.PlaybackDemandSnapshot("play", true, false, buffer, false)),
            listOf(task),
        )

        evaluate(0, 1_000)
        val tight = requireNotNull(coordinator.activeOverride("bg"))
        evaluate(1, 15_000)
        val moderate = requireNotNull(coordinator.activeOverride("bg"))
        assertEquals(256 * 1024, limit)
        limit = 400_000 // External change while the temporary cap is active.
        evaluate(2, 1_000)
        val changed = requireNotNull(coordinator.activeOverride("bg"))
        coordinator.onTaskRemoved("bg")
        assertEquals(null, coordinator.activeOverride("bg"))

        // Native snapshots can complete after a transition or removal. Never read live policy here.
        assertEquals(0, tight.originalOrCurrent(64 * 1024))
        assertEquals(0, moderate.originalOrCurrent(256 * 1024))
        assertEquals(400_000, changed.originalOrCurrent(64 * 1024))
        assertEquals(90_000, changed.originalOrCurrent(90_000))
        assertEquals(64 * 1024, limit)
    }

    fun diagnosticsNeverFabricatePeerAvailabilityAndKeepBackgroundIsolated() {
        val unknownAvailPiece = TargetPieceDiagnostics(
            piece = 477,
            role = PieceTrackRole.AUDIO,
            priority = 7,
            deadlineMs = 0,
            waitedMs = 7_800L,
            receivedBlocks = 12,
            totalBlocks = 64,
            verified = false,
            availablePeers = null, // missing availability must render as "未知", never numPeers/numSeeds!
        )
        val diag = TorrentRuntimeDiagnostics(
            torrentId = "task-b",
            transfer = RuntimeTransferStats(downloadBytesPerSecond = 131_072L, uploadBytesPerSecond = 8_192L, connectedPeers = 21),
            connectedSeeds = 16,
            swarmPeers = null,
            swarmSeeds = null,
            hasIncoming = false,
            trackerSuccesses = 2,
            trackerFailures = 0,
            focusReasons = emptySet(),
            pauseReason = null,
            networkBlock = null,
            pendingPieceReads = 1,
            webSeedCount = 0,
            download = DownloadDiagnostics(
                verifiedBytes = 10_000_000L,
                totalBytes = 100_000_000L,
                verifiedPieces = 10,
                totalPieces = 100,
                recentWait = PieceWaitReport(0, 477, 7_800L, PieceWaitResult.WAITING, PieceTrackRole.AUDIO),
                targetPieces = listOf(unknownAvailPiece),
                newlyVerifiedTargetBytesPerSec = 0L,
                counters = DownloadCounters(localWaits = 3, readFailures = 1, slotFullCount = 0, seekCancellations = 2),
                backgroundThrottleActive = true,
                backgroundThrottleLimitBps = 64 * 1024,
            ),
        )
        val report = diag.downloadReport()
        check("音频#477" in report && "可用未知" in report && "12/64块" in report) { report }
        check("可用21" !in report && "可用16" !in report) { "Must not fake availability with peers/seeds: $report" }
        check("0.13 MB/s" in report && "目标校验 0.00 MB/s" in report) { report }
        check("等待=3 失败=1 槽满=0 拖动取消=2" in report) { report }
        assertEquals("0.65 MB/s", formatMegabytesPerSecond((0.65 * 1024 * 1024).toLong()))

        // PreviewProgress ignores pieces belonging to unrelated/background targets.
        val progress = PreviewProgress()
        progress.update(setOf(336, 477), { false }, mapOf(999 to 64))
        assertEquals(0L, progress.revision)
    }
}
