package com.btplayer.app.ui.player

import com.btplayer.app.core.model.SubtitleTrackInfo
import com.btplayer.app.engine.assertEquals

internal fun subtitleLabelsKeepLongSelectionKeysOutOfTheDisplay() {
    val tracks = listOf(
        SubtitleTrackInfo(2147483648L, "same.srt", isExternal = true),
        SubtitleTrackInfo(7L, "English"),
        SubtitleTrackInfo(4294967296L, " same.srt ", isExternal = true, isSelected = true),
    )
    val labels = subtitleTrackLabels(tracks)
    assertEquals("1 · same.srt", labels[2147483648L])
    assertEquals("English", labels[7L])
    assertEquals("3 · same.srt", labels[4294967296L])
    assertEquals(labels, subtitleTrackLabels(tracks.map { it.copy(isSelected = it.trackId == 7L) }))
    assertEquals("same.srt", subtitleTrackLabels(tracks.drop(1))[4294967296L])
}

internal fun subtitleLabelsDisambiguateLanguageAndMissingMetadata() {
    val tracks = listOf(
        SubtitleTrackInfo(92L, " ", language = " en "),
        SubtitleTrackInfo(18L, "en"),
        SubtitleTrackInfo(63L, language = "UND"),
        SubtitleTrackInfo(27L, language = ""),
        SubtitleTrackInfo(123L, language = "zh-Hant"),
    )
    val labels = subtitleTrackLabels(tracks)
    assertEquals(listOf("1 · en", "2 · en", "轨道 3", "轨道 4", "zh-Hant"), tracks.map { labels.getValue(it.trackId) })
    check(subtitleTrackLabels(emptyList()).isEmpty())
}

internal fun compactTrackLabelsKeepSuffixAndDistinguishCollisions() {
    val tracks = listOf(
        SubtitleTrackInfo(1L, "1234567🎞-long-original-A-episode.chs.srt", isExternal = true),
        SubtitleTrackInfo(2L, "1234567🎞-long-original-B-episode.chs.srt", isExternal = true),
        SubtitleTrackInfo(3L, "简体\n中文"),
    )
    val labels = subtitleTrackLabels(tracks)
    assertEquals("1 · 1234567🎞…ode.chs.srt", labels[1L])
    assertEquals("2 · 1234567🎞…ode.chs.srt", labels[2L])
    assertEquals("简体 中文", labels[3L])
}

internal fun quickSubtitleToggleRestoresThePrimaryOrOpensThePicker() {
    val first = SubtitleTrackInfo(1L, "英文")
    val last = SubtitleTrackInfo(2L, "简中", isExternal = true, isSelected = true)
    val other = last.copy(trackId = 3L, isSelected = false)
    assertEquals(null, emptyList<SubtitleTrackInfo>().trackToEnable(null))
    assertEquals(1L, listOf(first, other).trackToEnable(null))
    assertEquals(2L, listOf(first, other, last.copy(isSelected = false)).trackToEnable(last))
    assertEquals(3L, listOf(first, other).trackToEnable(last))
    assertEquals(null, listOf(first.copy(trackId = 2L)).trackToEnable(last))
    assertEquals(null, listOf(other, other.copy(trackId = 4L)).trackToEnable(last))
    assertEquals(null, listOf(other.copy(isBtCompanion = true)).trackToEnable(last))
}
