package com.btplayer.app.ui

import com.btplayer.app.engine.assertEquals
import com.btplayer.app.ui.settings.SettingsLayout

class SettingsLayoutTest {
    fun portraitSettingsReserveTheFloatingBarAndAdaptToTextScale() {
        // 360 x 640 dp, excluding the status and three-button navigation bars.
        assertEquals(SettingsLayout.COMPACT, SettingsLayout.forHeight(560f, 1f))
        assertEquals(SettingsLayout.REGULAR, SettingsLayout.forHeight(660f, 1f))
        assertEquals(SettingsLayout.TALL, SettingsLayout.forHeight(760f, 1f))
        assertEquals(SettingsLayout.COMPACT, SettingsLayout.forHeight(760f, 1.3f))
        assertEquals(SettingsLayout.COMPACT, SettingsLayout.forHeight(320f, 1f))
        for (height in 552..900) {
            val layout = SettingsLayout.forHeight(height.toFloat(), 1f)
            check(layout.shortcutDp >= 64 && layout.sectionDp >= 48)
            val bottom = 28 + layout.gapDp * 8 + layout.shortcutDp * 2 + layout.sectionDp * 5
            check(bottom <= height - 96)
        }
    }
}
