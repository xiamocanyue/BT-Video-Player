package com.btplayer.app.engine.player

import com.btplayer.app.core.model.SubtitleTrackInfo
import com.btplayer.app.engine.assertEquals
import java.io.File

internal fun quickSubtitleToggleRestoresThePrimaryOrOpensThePicker() {
    val first = SubtitleTrackInfo(1L, "英文")
    val last = SubtitleTrackInfo(2L, "简中", isSelected = true)
    val hidden = HiddenSubtitles(last, null, emptyMap())
    val other = last.copy(trackId = 3L, isSelected = false)
    assertEquals(null, emptyList<SubtitleTrackInfo>().tracksToEnable(null, emptyMap()))
    assertEquals(SubtitleSelection(1L), listOf(first, other).tracksToEnable(null, emptyMap()))
    assertEquals(SubtitleSelection(2L), hidden.resolve(listOf(first, other, last.copy(isSelected = false)), emptyMap()))
    assertEquals(SubtitleSelection(3L), hidden.resolve(listOf(first, other), emptyMap()))
    assertEquals(null, hidden.resolve(listOf(first.copy(trackId = 2L)), emptyMap()))
    assertEquals(null, hidden.resolve(listOf(other, other.copy(trackId = 4L)), emptyMap()))
    assertEquals(null, hidden.resolve(listOf(other.copy(isExternal = true)), emptyMap()))
}

internal fun quickSubtitleToggleRestoresBothFilesAcrossTrackIdChanges() {
    val main = File("main.srt")
    val second = File("second.srt")
    val a = SubtitleTrackInfo(1L, "same.srt", isExternal = true)
    val b = a.copy(trackId = 2L)
    val pair = HiddenSubtitles(a, b, mapOf(1L to main, 2L to second))
    val tracks = listOf(a, b)
    assertEquals(SubtitleSelection(2L, 1L), tracks.tracksToEnable(pair, mapOf(1L to second, 2L to main)))
    assertEquals(SubtitleSelection(2L), pair.resolve(tracks, mapOf(1L to File("other.srt"), 2L to main)))
    assertEquals(null, pair.resolve(tracks, mapOf(1L to second)))
    assertEquals(null, pair.resolve(tracks, mapOf(1L to main, 2L to main)))
    assertEquals(null, pair.resolve(listOf(a.copy(isBtCompanion = true)), mapOf(1L to main)))
    val platform = a.copy(trackId = 4294967296L)
    assertEquals(SubtitleSelection(platform.trackId), pair.resolve(listOf(platform), mapOf(platform.trackId to main)))
}

internal fun quickSubtitleToggleNeverAssignsTheSameTrackTwice() {
    val main = SubtitleTrackInfo(1L, "English", language = "en")
    val second = main.copy(trackId = 2L)
    val pair = HiddenSubtitles(main, second, emptyMap())
    assertEquals(SubtitleSelection(1L, 2L), pair.resolve(listOf(main, second), emptyMap()))
    assertEquals(SubtitleSelection(1L), pair.resolve(listOf(main), emptyMap()))
    assertEquals(SubtitleSelection(1L), pair.resolve(listOf(main, second.copy(language = "fr")), emptyMap()))
    val single = HiddenSubtitles(main, null, emptyMap())
    assertEquals(SubtitleSelection(1L), single.resolve(listOf(main, second), emptyMap()))
}
