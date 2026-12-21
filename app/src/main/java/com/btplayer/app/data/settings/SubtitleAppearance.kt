package com.btplayer.app.data.settings

enum class SubtitleColor(val label: String, val argb: Long) {
    WHITE("白色", 0xFFFFFFFF),
    YELLOW("暖黄", 0xFFFFDF70),
    CYAN("浅蓝", 0xFF91E6FF),
}

enum class SubtitlePosition(val label: String, val percent: Int) {
    BOTTOM("默认", 100), RAISED("上移", 85), HIGH("较高", 70),
}

/** Shared across videos, independent of the current track, delay and text scale. */
data class SubtitleAppearance(
    val color: SubtitleColor = SubtitleColor.WHITE,
    val position: SubtitlePosition = SubtitlePosition.BOTTOM,
    val darkBackground: Boolean = false,
) {
    companion object {
        internal fun decode(color: String?, position: String?, background: Boolean?) = SubtitleAppearance(
            color = SubtitleColor.entries.firstOrNull { it.name == color } ?: SubtitleColor.WHITE,
            position = SubtitlePosition.entries.firstOrNull { it.name == position } ?: SubtitlePosition.BOTTOM,
            darkBackground = background ?: false,
        )
    }
}
