package com.btplayer.app.engine.player

import com.btplayer.app.core.model.SubtitleTrackInfo
import com.btplayer.app.core.model.isPlatformSrt
import java.io.File
import java.io.IOException
import java.nio.file.Files

class PlatformSrtTest {
    fun normalSpeedAfterPauseResetsTheVideoAndSubtitleClock() {
        val srt = PlatformSrt("1\n00:00:14,000 --> 00:00:18,000\n下一站".lineSequence())
        val remaining = checkNotNull(srt.frameAt(11_000).nextChangeMs) - 11_000
        for (initial in listOf(2f, 0.75f)) {
            val speed = PlatformPlaybackSpeed()
            var actual = 1f
            speed.target = initial
            speed.sync(actual) { actual = it }
            check(actual == initial)
            check(speed.subtitleWaitMs(remaining) == if (initial == 2f) 1_500L else 4_000L)

            // The picker changes while paused. The player retains its old rate until resume.
            speed.target = 1f
            check(actual == initial)
            speed.sync(actual) { actual = it }
            check(actual == 1f && speed.subtitleWaitMs(remaining) == 3_000L)
        }
    }

    fun longWaitRechecksTheMediaClockBeforeChangingTheCue() {
        val speed = PlatformPlaybackSpeed()
        val srt = PlatformSrt("1\n00:00:14,000 --> 00:00:18,000\n下一站".lineSequence())
        fun waitAt(position: Long): Long {
            val frame = srt.frameAt(position)
            check(frame.text == null)
            return speed.nextSubtitleCheckMs(checkNotNull(frame.nextChangeMs) - position)
        }
        check(waitAt(11_000L) == 2_500L)
        // Re-read the clock after a forward or backward correction, without advancing the cue early.
        check(waitAt(13_850L) == 150L)
        check(waitAt(13_200L) == 800L)
        check(srt.frameAt(14_000L).text == "下一站")
        speed.target = 2f
        check(waitAt(11_000L) == 1_000L)
        check(waitAt(13_000L) == 500L)
    }

    fun speedSyncUsesTheCurrentDecoderRateAndSkipsRedundantWrites() {
        val speed = PlatformPlaybackSpeed()
        speed.sync(1f) { error("Already playing at normal speed") }
        speed.target = 1.25f
        val writes = mutableListOf<Float>()
        speed.sync(2f) { writes.add(it) }
        speed.sync(1.25f) { writes.add(it) }
        // A decoder may reset to its default after a seek.
        speed.sync(1f) { writes.add(it) }
        check(writes == listOf(1.25f, 1.25f))
        check(speed.subtitleWaitMs(2_500L) == 2_000L)
        check(speed.subtitleWaitMs(1L) == 10L)
    }

    fun cuesClearInGapsAndFollowSeeksInBothDirections() {
        val srt = PlatformSrt((
            "\uFEFF1\r\n00:00:20,010 --> 00:03:40,000\r\n下一站\r\n\r\n" +
                "2\r\n0:00:00.5 --> 0:00:20,000 X1:100\r\n傍晚的列车\r\nEvening train"
            ).lineSequence())
        check(srt.frameAt(499) == PlatformSrt.Frame(null, 500))
        check(srt.frameAt(500) == PlatformSrt.Frame("傍晚的列车\nEvening train", 20_000))
        check(srt.frameAt(20_000) == PlatformSrt.Frame(null, 20_010))
        check(srt.frameAt(20_010) == PlatformSrt.Frame("下一站", 220_000))
        check(srt.frameAt(220_000) == PlatformSrt.Frame(null, null))
        check(srt.frameAt(41_000).text == "下一站")
        check(srt.frameAt(10_000).text == "傍晚的列车\nEvening train")
    }

    fun missingBlankLinesDoNotLeakSequenceNumbersOrFollowingCues() {
        val srt = PlatformSrt((
            "\uFEFF17\r\n00:00:00,000 --> 00:00:10,000\r\n站台\r\n2026\r\n" +
                " 018 \r\n00:00:11,000 --> 00:00:15,000\r\n下一站\r\nNext stop\r\n" +
                "19\r\n00:00:15,000 --> 00:00:20,000\r\n终点"
            ).lineSequence())
        check(srt.frameAt(0) == PlatformSrt.Frame("站台\n2026", 10_000))
        check(srt.frameAt(10_000) == PlatformSrt.Frame(null, 11_000))
        check(srt.frameAt(11_000) == PlatformSrt.Frame("下一站\nNext stop", 15_000))
        check(srt.frameAt(15_000).text == "终点")
        check(srt.frameAt(11_125, 125).text == "下一站\nNext stop")
        check(srt.frameAt(9_999).text == "站台\n2026")
    }

    fun consecutiveNumberAsOnlyDialogueSurvivesMissingSeparator() {
        val srt = PlatformSrt((
            "1\r\n00:00:00,000 --> 00:00:20,000\r\n2\r\n" +
                "00:00:21,000 --> 00:00:45,000\r\n3\r\n" +
                "00:00:45,000 --> 00:03:40,000\r\n4"
            ).lineSequence())
        check(srt.frameAt(0) == PlatformSrt.Frame("2", 20_000))
        check(srt.frameAt(20_000) == PlatformSrt.Frame(null, 21_000))
        check(srt.frameAt(21_000) == PlatformSrt.Frame("3", 45_000))
        check(srt.frameAt(45_000) == PlatformSrt.Frame("4", 220_000))
        check(srt.frameAt(20_250, 500) == PlatformSrt.Frame("2", 20_500))

        // Two identical numbers can be dialogue followed by the next real index.
        val numbered = PlatformSrt((
            "1\n00:00:00,000 --> 00:00:20,000\n2\n2\n" +
                "00:00:21,000 --> 00:00:45,000\n3\n3\n00:00:45,000 --> 00:03:40,000\n4"
            ).lineSequence())
        for (position in listOf(0L, 20_000L, 21_000L, 45_000L)) {
            check(numbered.frameAt(position) == srt.frameAt(position))
        }
    }

    fun unnumberedCuesKeepNumericDialogueAndArrows() {
        val srt = PlatformSrt("""
            00:00:01,000 --> 00:00:04,000
            出口 --> 右侧
            42
            00:00:04,000 --> 00:00:06,000
            7
            00:00:06,000 --> 00:00:07,000
            8

            1
            00:00:07,000 --> 00:00:08,000
            2

            2
            00:00:08,000 --> 00:00:09,000
            3
        """.trimIndent().lineSequence())
        check(srt.frameAt(1_000).text == "出口 --> 右侧\n42")
        check(srt.frameAt(4_000).text == "7")
        check(srt.frameAt(6_000).text == "8")
        check(srt.frameAt(7_000).text == "2")
        check(srt.frameAt(8_000).text == "3")
    }

    fun delayMovesBothCueBoundariesAndResetUsesTheSamePosition() {
        val srt = PlatformSrt("""
            00:00:00,000 --> 00:00:20,000
            傍晚的列车

            00:00:20,010 --> 00:03:40,000
            下一站
        """.trimIndent().lineSequence())
        check(srt.frameAt(0, 60_000) == PlatformSrt.Frame(null, 60_000))
        check(srt.frameAt(20_250, 500) == PlatformSrt.Frame("傍晚的列车", 20_500))
        check(srt.frameAt(20_500, 500) == PlatformSrt.Frame(null, 20_510))
        check(srt.frameAt(20_250, 0) == PlatformSrt.Frame("下一站", 220_000))
        check(srt.frameAt(19_750, -500) == PlatformSrt.Frame("下一站", 219_500))
        check(srt.frameAt(19_750, 0) == PlatformSrt.Frame("傍晚的列车", 20_000))
        check(srt.frameAt(19_885, -125) == PlatformSrt.Frame("下一站", 219_875))
        check(srt.frameAt(160_000, -60_000) == PlatformSrt.Frame(null, null))
    }

    fun overlapsSurviveShortCuesAndInvalidBlocks() {
        val srt = PlatformSrt("""
            00:00:00 --> 00:00:10
            长句

            00:00:01,000 --> 00:00:02,000
            短句

            00:00:08 --> 00:00:02
            倒置

            00:60:00 --> 00:61:00
            无效

            00:00:01,500 --> 00:00:03,000
            同时显示
        """.trimIndent().lineSequence())
        check(srt.frameAt(1_500) == PlatformSrt.Frame("长句\n短句\n同时显示", 2_000))
        check(srt.frameAt(2_500) == PlatformSrt.Frame("长句\n同时显示", 3_000))
        check(srt.frameAt(3_000) == PlatformSrt.Frame("长句", 10_000))
        check(srt.frameAt(10_000) == PlatformSrt.Frame(null, null))
    }

    fun switchingAtTheSamePositionAndLateImportsRespectSelection() = withFiles { first, second ->
        val tracks = PlatformSrtTracks()
        var deselections = 0
        val disable = { deselections += 1 }
        tracks.install(first, null, true, disable)
        tracks.install(second, null, false, disable)
        val (a, b) = tracks.tracks()
        check(a.isPlatformSrt && b.isPlatformSrt)
        val mpv = SubtitleTrackInfo(1, "en.srt", "en", true, isSelected = true)
        check(mpv.isExternal && mpv.isSelected && !mpv.isPlatformSrt)
        check(!mpv.copy(trackId = Int.MAX_VALUE.toLong()).isPlatformSrt)
        check(a.trackId > Int.MAX_VALUE && a.isExternal && a.isSelected && !b.isSelected)
        check(deselections == 1 && tracks.timeline?.frameAt(42_000)?.text == "Next stop")
        for (track in listOf(b, b, a, b)) {
            tracks.select(track.trackId, disable)
            check(tracks.tracks().single { it.isSelected }.trackId == track.trackId)
            check(tracks.timeline?.frameAt(42_000)?.text == if (track == b) "下一站" else "Next stop")
        }
        check(deselections == 4)
        tracks.clearSelection()
        tracks.install(first, null, false, disable)
        check(tracks.timeline == null && tracks.tracks().none { it.isSelected })
        tracks.select(a.trackId, disable)
        check(tracks.timeline?.frameAt(42_000)?.text == "Next stop")
    }

    fun replacementKeepsThePreviousCueAndFileOnFailure() = withFiles { first, second ->
        val tracks = PlatformSrtTracks()
        tracks.install(first, null, true) {}
        val id = tracks.files().keys.single()
        val valid = second.readText()
        second.writeText("1\n00:00:10 --> 00:00:10\n空\n")
        val error = runCatching { tracks.install(second, id, true) { error("Must not switch") } }
        check(error.exceptionOrNull() is IOException)
        check(tracks.files() == mapOf(id to first) && tracks.timeline?.frameAt(42_000)?.text == "Next stop")
        second.writeText(valid)
        tracks.install(second, id, true) {}
        check(tracks.files() == mapOf(id to second) && tracks.timeline?.frameAt(42_000)?.text == "下一站")
    }

    private fun withFiles(test: (File, File) -> Unit) {
        val directory = Files.createTempDirectory("platform-srt").toFile()
        try {
            val header = "1\n00:00:20,010 --> 00:03:40,000\n"
            val first = File(directory, "en.srt").apply { writeText(header + "Next stop") }
            val second = File(directory, "zh.srt").apply { writeText(header + "下一站") }
            test(first, second)
        } finally {
            directory.deleteRecursively()
        }
    }
}
