package com.btplayer.app.engine.bt

import com.btplayer.app.core.model.TorrentFileLayout
import com.btplayer.app.engine.assertEquals
import org.libtorrent4j.Priority

class PiecePriorityPlanTest {
    fun singleVideoKeepsOnlyItsOwnCompanions() {
        val files = listOf("clip.mp4", "clip.zh.SRT", "clip.jpg", "clip2.srt", "extras.png",
            "clip.extras/other.srt", "clip.ass", "clip.mkv", "sub/clip.srt").mapIndexed { index, path ->
            TorrentFileLayout(index, path, 1024, isPadding = index == 6)
        }
        assertEquals(listOf(1, 2), sameStemCompanions(files, 0))
    }

    fun automaticTextSubtitlesRespectThePlaybackSizeLimit() {
        val limit = 4L * 1024 * 1024
        for (extension in listOf("SRT", "Ass", "sSa", "vtt")) {
            val files = listOf(
                TorrentFileLayout(0, "video.mkv", 1024),
                TorrentFileLayout(1, "video.$extension", 1),
                TorrentFileLayout(2, "video.zh.$extension", limit),
                TorrentFileLayout(3, "video.en.$extension", limit + 1),
                TorrentFileLayout(4, "video.empty.$extension", 0),
                TorrentFileLayout(5, "video.pad.$extension", 1024, isPadding = true),
            )
            assertEquals(listOf(1, 2), sameStemCompanions(files, 0))
            assertEquals(Priority.TOP_PRIORITY, baselinePriority(files[2]))
            assertEquals(Priority.DEFAULT, baselinePriority(files[3]))
            assertEquals(Priority.IGNORE, baselinePriority(files[5]))
            val manual = changeFileSelection(setOf(0), 3, selected = true)
            assertEquals(setOf(0, 3), manual)
            assertEquals(setOf(0, 1, 2, 3), requireNotNull(manual) + sameStemCompanions(files, 0))
        }
    }

    fun textSubtitleLimitDoesNotChangeOtherCompanionsOrSmallFiles() {
        val files = listOf("episode.mkv", "episode.jpg", "episode.sup", "episode.sub", "notes.txt")
            .mapIndexed { index, name -> TorrentFileLayout(index, name, 8L * 1024 * 1024) }
        assertEquals(listOf(1, 2, 3), sameStemCompanions(files, 0))
        assertEquals(Priority.TOP_PRIORITY, baselinePriority(files[2]))
        assertEquals(Priority.DEFAULT, baselinePriority(files[4]))
        assertEquals(Priority.TOP_PRIORITY, baselinePriority(TorrentFileLayout(5, "notes.txt", 256)))
        assertEquals(Priority.DEFAULT, baselinePriority(TorrentFileLayout(6, "short.mp4", 256)))
    }

    fun companionsPreferTheLongestMatchingVideoStem() {
        val files = listOf(
            "S.1/剧名.mp4", "S.1/剧名.en.srt", "S.1/剧名.01.zh-CN.ass", "S.1/剧名.01.MKV",
            "S.1/剧名.01.jpg", "S.1/剧名.010.srt", "S.1/剧名.01.cut.mp4", "S.1/剧名.01.cut.en.srt",
            "S.1/剧名.01.cut.vtt", "S.1/剧名.01.alt.srt", "S.1/剧名.01.alt.txt", "S.2/剧名.01.alt.mp4",
        ).mapIndexed { index, path -> TorrentFileLayout(index, path, 1024) }
        assertEquals(listOf(1, 5), sameStemCompanions(files, 0))
        assertEquals(listOf(2, 4, 9), sameStemCompanions(files, 3))
        assertEquals(listOf(7, 8), sameStemCompanions(files, 6))
    }

    fun missingOrUnplayableSiblingDoesNotHideSubtitles() {
        val files = listOf(
            TorrentFileLayout(0, "clip.mkv", 1024),
            TorrentFileLayout(1, "clip.alt.zh.srt", 32),
            TorrentFileLayout(2, "clip.alt.mp4", 1024, isPadding = true),
            TorrentFileLayout(3, "clip.alt.zh.webm", 0),
            TorrentFileLayout(4, "clip.mp4", 4096),
        )
        assertEquals(listOf(1), sameStemCompanions(files, 0))
        assertEquals(listOf(1), sameStemCompanions(files, 4))
    }

    fun mixedCaseSubtitlesUseTheMostSpecificUnambiguousVideo() {
        val files = listOf(
            "S/Clip.mkv", "S/clip.srt", "S/CLIP.01.mp4", "S/Clip.01.zh.srt", "S/clip.01.en.ass",
            "S/clip.jpg", "S/clip.sup", "s/clip.mp4", "S/Clip.01.jpg", "S/clip.mp4",
            "S/Clip.srt", "S/CLIP.srt", "S/clip.01.mkv", "S/CLIP.01.srt",
        ).mapIndexed { index, path -> TorrentFileLayout(index, path, 1024) }
        // Without a same-directory case collision, only text subtitles get the fallback.
        val unique = files.take(9)
        assertEquals(listOf(1, 8), sameStemCompanions(unique, 0))
        assertEquals(listOf(3, 4), sameStemCompanions(unique, 2))
        // A third spelling belongs to neither sibling, nor to the shorter video.
        assertEquals(listOf(8, 10), sameStemCompanions(files, 0))
        assertEquals(listOf(1, 5, 6), sameStemCompanions(files, 9))
        assertEquals(listOf(13), sameStemCompanions(files, 2))
        assertEquals(listOf(4), sameStemCompanions(files, 12))
    }

    fun playbackFileOutranksOtherFilesAndRestoresAfterPlayback() {
        val priorities = arrayOf(Priority.DEFAULT, Priority.DEFAULT, Priority.TOP_PRIORITY)
        val plan = PiecePriorityPlan(priorities, emptySet(), setOf(0, 1))
        assertEquals(mapOf(0 to Priority.SIX, 1 to Priority.SIX, 2 to Priority.FIVE),
            plan.changes(false, emptySet(), force = true))
        assertEquals(mapOf(0 to Priority.TOP_PRIORITY, 1 to Priority.TWO, 2 to Priority.LOW),
            plan.changes(true, setOf(0)))
        val restored = PiecePriorityPlan(priorities, emptySet(), previous = plan)
        assertEquals(mapOf(0 to Priority.DEFAULT, 1 to Priority.DEFAULT, 2 to Priority.TOP_PRIORITY),
            restored.changes(false, emptySet(), force = true))
        val paused = PiecePriorityPlan(Array(3) { Priority.IGNORE }, emptySet(), fileBaseline = priorities)
        assertEquals(mapOf(0 to Priority.TOP_PRIORITY, 1 to Priority.IGNORE, 2 to Priority.IGNORE),
            paused.changes(true, setOf(0), force = true))
    }

    fun legacyMigrationSelectsOnlyFilesOverlappingVerifiedPieces() {
        val files = mapOf(0 to 0..1, 1 to 1..2, 3 to 3..4)
        assertEquals(setOf(0, 1), verifiedLegacySelection(files) { it == 1 })
        assertEquals(emptySet<Int>(), verifiedLegacySelection(files) { false })
    }
    fun removingSelectionRetainsSharedBoundaryAndPausesLastFile() {
        val remaining = requireNotNull(changeFileSelection(setOf(0, 1), 0, false))
        assertEquals(setOf(1), remaining)
        val priorities = Array(3) { Priority.IGNORE }
        remaining.forEach { if (it == 1) priorities.raiseFilePieces(1..2, Priority.DEFAULT) }
        assertEquals(listOf(Priority.IGNORE, Priority.DEFAULT, Priority.DEFAULT), priorities.toList())
        assertEquals(null, changeFileSelection(remaining, 1, false))
        assertEquals(setOf(0, 1), changeFileSelection(remaining, 0, true))
    }
    fun pinnedFocusUsesLowAndRestoresBookendsAndDefaultPriorities() {
        val plan = PiecePriorityPlan(arrayOf(Priority.DEFAULT, Priority.DEFAULT, Priority.IGNORE, Priority.TOP_PRIORITY), setOf(0))
        assertEquals(mapOf(0 to Priority.TOP_PRIORITY), plan.changes(false, emptySet(), force = true))
        assertEquals(mapOf(0 to Priority.LOW, 1 to Priority.TOP_PRIORITY, 3 to Priority.LOW), plan.changes(true, setOf(1)))
        assertEquals(emptyMap<Int, Priority>(), plan.changes(true, setOf(1)))
        assertEquals(mapOf(1 to Priority.LOW, 2 to Priority.TOP_PRIORITY), plan.changes(true, setOf(2)))
        assertEquals(mapOf(0 to Priority.TOP_PRIORITY, 1 to Priority.DEFAULT, 2 to Priority.IGNORE, 3 to Priority.TOP_PRIORITY),
            plan.changes(false, emptySet()))
    }

    fun companionPiecesKeepPlaybackRankInsteadOfFive() {
        val priorities = arrayOf(Priority.DEFAULT, Priority.TOP_PRIORITY, Priority.TOP_PRIORITY)
        val plan = PiecePriorityPlan(priorities, emptySet(), setOf(0), companionPieces = setOf(1))
        assertEquals(mapOf(0 to Priority.SIX, 1 to Priority.SIX, 2 to Priority.FIVE),
            plan.changes(false, emptySet(), force = true))
        assertEquals(mapOf(0 to Priority.TWO, 1 to Priority.TWO, 2 to Priority.LOW), plan.changes(true, emptySet()))
        // Without a playback session companions keep their own baseline priority.
        val idle = PiecePriorityPlan(priorities, emptySet(), emptySet(), companionPieces = setOf(1))
        assertEquals(emptyMap<Int, Priority>(), idle.changes(false, emptySet(), force = true))
    }

    fun temporaryFocusOnlyChangesUrgentPieces() {
        val plan = PiecePriorityPlan(Array(5) { Priority.IGNORE }, emptySet())
        assertEquals(mapOf(4 to Priority.TOP_PRIORITY), plan.changes(true, setOf(4)))
        assertEquals(mapOf(4 to Priority.IGNORE, 1 to Priority.TOP_PRIORITY), plan.changes(true, setOf(1)))
        assertEquals(mapOf(1 to Priority.IGNORE), plan.changes(false, emptySet()))
    }

    fun focusLingersForTwoAndAHalfSecondsAfterPiecesAreVerified() {
        val scheduler = PieceScheduler(1024 * 1024)
        scheduler.registerPreview(1, null, 20_000_000_000L)
        scheduler.planPreview(1, mapOf(0 to 1024))
        fun update(nowNs: Long, verified: Boolean) {
            scheduler.apply(true, false, { verified }, { _, _, _ -> }, { _, _ -> }, nowNs)
        }
        update(1_000_000_000L, false)
        check(scheduler.hasMissingDemand && scheduler.focused)
        update(2_000_000_000L, true)
        check(!scheduler.hasMissingDemand && scheduler.focused)
        update(4_499_999_999L, true)
        check(scheduler.focused)
        update(4_500_000_000L, true)
        check(!scheduler.focused)
    }
}
