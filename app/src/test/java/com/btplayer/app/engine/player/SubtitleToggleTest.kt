package com.btplayer.app.engine.player

import com.btplayer.app.core.model.SubtitleTrackInfo
import com.btplayer.app.engine.assertEquals
import com.btplayer.app.ui.player.subtitleTextSizeSp
import java.io.File
import java.io.IOException

internal fun quickVisibilityOnlyChangesTheAttachedSubtitleLayers() {
    val visibility = MpvSubtitleVisibility()
    val writes = mutableListOf<String>()
    fun write(name: String, value: String) { writes += "$name=$value" }
    visibility.change(true, true, ::write)
    visibility.change(true, true, ::write)
    check(visibility.hidden)
    // A reset may remove the secondary track before re-enabling its layer.
    visibility.change(false, false, ::write)
    check(!visibility.hidden)
    visibility.change(true, false, ::write)
    visibility.change(false, false, ::write)
    assertEquals(listOf(
        "sub-visibility=no", "secondary-sub-visibility=no",
        "sub-visibility=yes", "secondary-sub-visibility=yes",
        "sub-visibility=no", "sub-visibility=yes",
    ), writes)
}

internal fun quickVisibilityRollsBackIfTheSecondLayerFails() {
    val visibility = MpvSubtitleVisibility()
    for (hide in listOf(true, false)) {
        val writes = mutableListOf<String>()
        try {
            visibility.change(hide, true) { name, value ->
                if (name == "secondary-sub-visibility") throw IOException("unavailable")
                writes.add(value)
            }
            error("Expected a failed visibility update")
        } catch (_: IOException) {
            assertEquals(!hide, visibility.hidden)
            assertEquals(if (hide) listOf("no", "yes") else listOf("yes", "no"), writes)
        }
        visibility.change(hide, true) { _, _ -> }
    }
}

internal fun hiddenTrackPollDoesNotReenableThePair() {
    val main = SubtitleTrackInfo(1L, "中文", isSelected = true, isExternal = true, isBtCompanion = true)
    val second = SubtitleTrackInfo(2L, "English", isSecondary = true)
    val tracks = listOf(main, second)
    val hidden = tracks.showSelection(null)
    check(hidden.none { it.isSelected || it.isSecondary })
    check(hidden.secondaryChoices().isEmpty())
    assertEquals(tracks, hidden.showSelection(SubtitleSelection(1L, 2L)))
    assertEquals(main, hidden.first().copy(isSelected = true))
}

internal fun previewUsesThePlatformSubtitleSizeAcrossSliderSteps() {
    assertEquals(18f, subtitleTextSizeSp(1f))
    assertEquals(subtitleTextSizeSp(0.6f), subtitleTextSizeSp(0f))
    assertEquals(subtitleTextSizeSp(1.8f), subtitleTextSizeSp(2f))
    for (step in 61..180) check(subtitleTextSizeSp(step / 100f) > subtitleTextSizeSp((step - 1) / 100f))
}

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
