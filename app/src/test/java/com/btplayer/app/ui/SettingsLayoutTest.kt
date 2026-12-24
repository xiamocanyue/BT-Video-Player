package com.btplayer.app.ui

import com.btplayer.app.engine.assertEquals
import com.btplayer.app.ui.settings.SettingsLayout

class SettingsLayoutTest {
    fun groupedRowsIncludeDividersAndOnlyPromoteWhenBothGroupsFit() {
        for (layout in SettingsLayout.entries) {
            val height = 30 + 5 * layout.gapDp + layout.shortcutDp * 2 +
                (3 * layout.sectionDp + 2) + (2 * layout.sectionDp + 1)
            assertEquals(height, layout.collapsedHeightDp)
            val available = height + SettingsLayout.BOTTOM_BAR_DP
            assertEquals(layout, SettingsLayout.forHeight(available.toFloat(), 1f))
            if (layout != SettingsLayout.COMPACT) {
                val smaller = SettingsLayout.entries[layout.ordinal - 1]
                assertEquals(smaller, SettingsLayout.forHeight(available - 1f, 1f))
            }
        }
    }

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
            check(layout.collapsedHeightDp <= height - 96)
        }
    }
}
