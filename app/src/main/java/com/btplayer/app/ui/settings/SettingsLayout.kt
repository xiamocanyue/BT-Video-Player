package com.btplayer.app.ui.settings

/** Minimum heights only. Wrapped labels and expanded sections can grow and scroll. */
internal enum class SettingsLayout(val gapDp: Int, val shortcutDp: Int, val sectionDp: Int) {
    COMPACT(6, 64, 48),
    REGULAR(9, 76, 56),
    TALL(12, 88, 64);

    companion object {
        const val BOTTOM_BAR_DP = 96

        // Available height excludes system bars. Reserve the title, top padding and seven gaps
        // across two shortcut rows and five sections. Keep system text scaling intact.
        fun forHeight(heightDp: Float, fontScale: Float): SettingsLayout {
            val budget = heightDp / fontScale.coerceAtLeast(1f) - BOTTOM_BAR_DP
            return entries.lastOrNull {
                28 + 8 * it.gapDp + 2 * it.shortcutDp + 5 * it.sectionDp <= budget
            } ?: COMPACT
        }
    }
}
