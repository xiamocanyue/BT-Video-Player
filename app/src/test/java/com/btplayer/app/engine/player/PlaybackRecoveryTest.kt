package com.btplayer.app.engine.player

import com.btplayer.app.domain.PlaybackPhase
import com.btplayer.app.engine.stream.matchesPlaybackPath
import java.io.File
import java.io.IOException

class PlaybackRecoveryTest {
    private val opening = BackendSnapshot(0L, null, false, false, false, false)

    fun losingPlatformSurfaceReleasesBeforeSavingTheFinalPosition() {
        val ready = opening.copy(loaded = true, positionMs = 32_100L, durationMs = 90_000L)
        for (snapshot in listOf(ready, ready.copy(ended = true, positionMs = 90_000L))) {
            val calls = mutableListOf<String>()
            val final = finalPlatformSnapshot(
                read = {
                    calls += "clock"
                    snapshot
                },
                release = { calls += "release" },
            )
            check(final == snapshot)
            check(calls == listOf("clock", "release"))
        }
    }

    fun losingPlatformSurfaceKeepsLastProgressIfTheClockIsUnavailable() {
        for (snapshot in listOf(opening, opening.copy(loaded = true, failed = true), null)) {
            var releases = 0
            val final = finalPlatformSnapshot(
                read = { snapshot ?: throw IllegalStateException("decoder already stopped") },
                release = { releases++ },
            )
            check(final == null && releases == 1)
        }
    }

    fun seekBufferingKeepsPauseActionUntilActuallyPaused() {
        val playing = opening.copy(loaded = true, positionMs = 10_000L)
        fun phase(snapshot: BackendSnapshot, user: Boolean = false, focus: Boolean = false, waiting: Boolean = false) =
            playbackPhaseForSnapshot(snapshot, user, focus, waiting)

        check(phase(playing) == PlaybackPhase.PLAYING && phase(playing).offersPauseAction)
        for ((snapshot, waiting) in listOf(
            opening to false,
            playing.copy(reopening = true) to false,
            playing.copy(buffering = true) to false,
            playing to true,
        )) {
            val buffering = phase(snapshot, waiting = waiting)
            check(buffering == PlaybackPhase.BUFFERING && buffering.offersPauseAction)
            check(phase(snapshot, user = true, waiting = waiting) == PlaybackPhase.PAUSED)
            check(phase(snapshot, focus = true, waiting = waiting) == PlaybackPhase.PAUSED)
        }
        val ready = playing.copy(seekCompleted = true)
        check(phase(ready).offersPauseAction)
        check(!phase(ready, user = true).offersPauseAction)
        check(!phase(ready, focus = true).offersPauseAction)
        check(!phase(playing.copy(ended = true)).offersPauseAction)
    }

    fun terminalEventsDoNotBecomeStartupTimeouts() {
        for (elapsed in listOf(10_000L, 30_000L, 30_250L, 3_600_000L)) {
            check(playbackProblem(opening.copy(ended = true), true, elapsed) == null)
            check(playbackProblem(opening.copy(failed = true), true, elapsed) == PlaybackProblem.BACKEND_ERROR)
            check(playbackProblem(opening.copy(loaded = true, buffering = true), true, elapsed) == null)
        }
    }

    fun streamReopenSkipsMissingSubtitlesAndFindsTheNewTrackId() {
        val files = listOf(File("first.srt"), File("missing.srt"), File("last.ass"))
        val loaded = mutableListOf<File>()
        val id = restoreStreamSubtitles(
            files, "3", files.last().absolutePath,
            add = {
                if (it == files[1]) throw IOException("Unavailable")
                loaded.add(it)
            },
            findId = { path -> (loaded.indexOfFirst { it.absolutePath == path } + 1).toString() },
        )
        check(loaded == listOf(files.first(), files.last()))
        check(id == "2")
    }

    fun seekRestoresReencodedSubtitleAfterMpvDropsTheTrackList() {
        val english = File("new-en.srt")
        val chinese = File("zh-CN.srt")
        val selected = SeekSubtitlePath()
        // Replacing track 1 for an encoding change left 2 and 3. A new load assigns 1 and 2.
        selected.capture("3") { if (it == 3L) english.absolutePath else null }
        selected.capture("3") { error("repeated seek should keep the known path") }
        val path = selected.forReopen("3") { null }
        selected.clear()
        val tracks = mutableListOf<File>()
        val restored = restoreStreamSubtitles(
            listOf(english, chinese), "3", path, add = { tracks.add(it) },
            findId = { name -> (tracks.indexOfFirst { it.absolutePath == name } + 1).toString() },
        )
        check(restored == "1")
        check(selected.forReopen("3") { null } == null)
    }

    fun seekSubtitleFallbackRespectsOffAndTrackChanges() {
        val selected = SeekSubtitlePath()
        selected.capture("3") { "old.srt" }
        check(selected.forReopen("no") { error("off") } == null)
        check(selected.forReopen(null) { error("unavailable") } == null)
        check(selected.forReopen("2") { null } == null)
        check(selected.forReopen("3") { "live.srt" } == "live.srt")
        selected.capture("2") { null }
        check(selected.forReopen("3") { null } == null)
        check(selected.forReopen("2") { null } == null)
    }

    fun streamReopenNeverReusesAMissingExternalSubtitleId() {
        val missing = File("missing.srt")
        val other = File("other.srt")
        fun restore(id: String?, path: String?) = restoreStreamSubtitles(
            listOf(missing, other), id, path,
            add = { if (it == missing) throw IOException("Unavailable") },
            findId = { if (it == other.absolutePath) "1" else null },
        )
        check(restore("1", missing.absolutePath) == "no")
        check(restore("no", null) == "no")
        check(restore("2", null) == "2")
        check(restore(null, null) == null)
    }

    fun openAndReopenHaveIndependentTimeouts() {
        check(playbackProblem(opening, false, 30_000L) == null)
        check(playbackProblem(opening, false, 30_001L) == PlaybackProblem.OPEN_TIMEOUT)
        check(playbackProblem(opening, true, 30_001L) == null)
        val reopening = opening.copy(reopening = true)
        check(playbackProblem(reopening, true, 5_000L) == null)
        check(playbackProblem(reopening, true, 30_001L) == PlaybackProblem.REOPEN_TIMEOUT)
    }

    fun missingDataDoesNotChoosePlatform() {
        check(shouldRetryStream(PlaybackProblem.BACKEND_ERROR, -17, false))
        check(shouldRetryStream(PlaybackProblem.BACKEND_ERROR, -1, true))
        check(shouldRetryStream(PlaybackProblem.OPEN_TIMEOUT, null, false))
        check(!shouldRetryStream(PlaybackProblem.BACKEND_ERROR, -15, false))
        check(fallbackEngine(PlaybackEngine.LIBMPV_HARDWARE, true) == PlaybackEngine.LIBMPV_SOFTWARE)
        check(fallbackEngine(PlaybackEngine.LIBMPV_SOFTWARE, true) == null)
        check(fallbackEngine(PlaybackEngine.LIBMPV_SOFTWARE, false) == PlaybackEngine.ANDROID_MEDIA_PLAYER)
    }

    fun retriesTruncatedEofOnlyWithTransportEvidence() {
        check(interruptedEnd(485_218L, 3_000_000L, true))
        check(!interruptedEnd(485_218L, 3_000_000L, false))
        check(!interruptedEnd(485_218L, 485_800L, true))
        check(!interruptedEnd(485_218L, null, true))
    }

    fun prefetchDoesNotStallAnAdvancingClock() {
        val clock = PlaybackClock()
        check(!clock.stalled(5000L, 546671L))
        check(!clock.stalled(5500L, 546671L))
        check(clock.stalled(6000L, 546671L))
        check(!clock.stalled(6500L, 547000L))
        check(!clock.stalled(8000L, 547010L))
    }

    fun retriesAreBoundedUntilPlaybackAdvances() {
        val retries = StreamRetries()
        for (delay in listOf(1_000L, 2_000L, 4_000L)) {
            check(retries.schedule(100L) == 100L + delay)
            check(retries.schedule(350L) == 100L + delay)
            retries.started()
            retries.observe(1_000L, true)
            retries.observe(1_200L, true)
        }
        check(retries.schedule(100_000L) == null)
        retries.observe(2_000L, true)
        retries.observe(12_000L, true)
        check(retries.schedule(101_000L) == 102_000L)
    }

    fun oldPathsCannotReattachToNewBackend() {
        check(matchesPlaybackPath("ticket", "ticket", 0))
        check(!matchesPlaybackPath("ticket", "ticket", 1))
        check(!matchesPlaybackPath("ticket/1", "ticket", 2))
        check(matchesPlaybackPath("ticket/2", "ticket", 2))
        check(!matchesPlaybackPath("ticket/2/3", "ticket", 2))
    }

    fun missingPieceArrivalAutoResumesOnlyWhenUnpausedAndForbidsFallback() {
        check(shouldRetryStream(PlaybackProblem.BACKEND_ERROR, -15, recentReadFailure = false, waitingForPiece = true))
        check(shouldResumeAfterPieceReady(wasWaitingForPiece = true, pieceNowVerified = true, userPaused = false, focusPaused = false))
        check(!shouldResumeAfterPieceReady(wasWaitingForPiece = true, pieceNowVerified = true, userPaused = true, focusPaused = false))
        check(!shouldResumeAfterPieceReady(wasWaitingForPiece = true, pieceNowVerified = true, userPaused = false, focusPaused = true))
        check(!shouldResumeAfterPieceReady(wasWaitingForPiece = false, pieceNowVerified = true, userPaused = false, focusPaused = false))
        check(fallbackEngine(PlaybackEngine.LIBMPV_SOFTWARE, streaming = true) == null)
    }
}
