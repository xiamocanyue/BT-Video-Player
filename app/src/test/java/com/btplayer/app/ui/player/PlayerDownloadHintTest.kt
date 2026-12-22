package com.btplayer.app.ui.player

import com.btplayer.app.domain.PlaybackPhase
import com.btplayer.app.engine.assertEquals

internal fun downloadHintStaysWithTitleUntilFadeEnds() {
    fun placement(visible: Boolean, height: Int, locked: Boolean = false) =
        downloadHintPlacement(true, PlaybackPhase.PLAYING, null, visible, locked, height)

    assertEquals(DownloadHintPlacement.BELOW_TITLE, placement(true, 0))
    assertEquals(DownloadHintPlacement.BELOW_TITLE, placement(true, 188))
    assertEquals(DownloadHintPlacement.BELOW_TITLE, placement(false, 188))
    assertEquals(DownloadHintPlacement.FLOATING, placement(false, 0))
    assertEquals(DownloadHintPlacement.FLOATING, placement(true, 188, locked = true))
}

internal fun downloadHintYieldsToGesturesAndRequiresActivePlayback() {
    for (visible in listOf(false, true)) {
        val height = if (visible) 128 else 0
        for (phase in PlaybackPhase.entries) {
            if (phase != PlaybackPhase.PLAYING) {
                assertEquals(null, downloadHintPlacement(true, phase, null, visible, false, height))
            }
        }
        assertEquals(null, downloadHintPlacement(false, PlaybackPhase.PLAYING, null, visible, false, height))
        assertEquals(null, downloadHintPlacement(true, PlaybackPhase.PLAYING, "2.0x", visible, false, height))
    }
}
