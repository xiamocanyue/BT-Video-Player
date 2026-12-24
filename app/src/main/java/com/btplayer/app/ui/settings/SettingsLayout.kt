package com.btplayer.app.ui.settings

/** Minimum heights only. Wrapped labels and expanded sections can grow and scroll. */
internal enum class SettingsLayout(val gapDp: Int, val shortcutDp: Int, val sectionDp: Int) {
    COMPACT(8, 70, 48),
    REGULAR(12, 84, 56),
    TALL(16, 96, 64);

    // Top inset, header bottom, shortcut row gap and the two group insets.
    // The three internal row dividers occupy one dp each.
    val collapsedHeightDp: Int
        get() = HEADER_DP + 5 * gapDp + 2 * shortcutDp + 5 * sectionDp + 3

    companion object {
        const val BOTTOM_BAR_DP = 96

        const val HEADER_DP = 30

        // Available height excludes system bars. Keep system text scaling intact.
        fun forHeight(heightDp: Float, fontScale: Float): SettingsLayout {
            val budget = heightDp / fontScale.coerceAtLeast(1f) - BOTTOM_BAR_DP
            return entries.lastOrNull { it.collapsedHeightDp <= budget } ?: COMPACT
        }
    }
}
