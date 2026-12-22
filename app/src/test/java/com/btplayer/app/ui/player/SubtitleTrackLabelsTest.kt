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
