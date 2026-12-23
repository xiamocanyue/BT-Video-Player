package com.btplayer.app.ui.player

import androidx.compose.ui.unit.IntSize
import com.btplayer.app.engine.assertEquals

internal fun playerControlsWrapBeforeClippingSpeed() {
    val transport = IntSize(148, 48)
    val captionsAndSpeed = IntSize(172, 56)
    assertEquals(PlayerActionPlacement(56, 4, 0), playerActionPlacement(322, transport, captionsAndSpeed, 2))
    assertEquals(PlayerActionPlacement(106, 0, 50), playerActionPlacement(321, transport, captionsAndSpeed, 2))
    assertEquals(PlayerActionPlacement(106, 0, 50), playerActionPlacement(292, transport, captionsAndSpeed, 2))
}

internal fun subtitleHeadingsKeepRoomForLargeActions() {
    val title = IntSize(124, 42)
    val actions = IntSize(260, 38)
    assertEquals(PlayerActionPlacement(88, 0, 50), playerActionPlacement(288, title, actions, 8))
    assertEquals(PlayerActionPlacement(42, 0, 2), playerActionPlacement(520, title, actions, 8))
    assertEquals(PlayerActionPlacement(134, 0, 50), playerActionPlacement(256, title, IntSize(232, 84), 8))
}
