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
    // Use the measured player area (excluding system navigation). A very tall panel can
    // consume most of the screen in landscape, so keep captions below the top controls.
    internal fun renderStyle(playerHeight: Int = 0, controlsHeight: Int = 0): SubtitleRenderStyle {
        val limit = if (playerHeight > 0 && controlsHeight > 0) {
            ((playerHeight - controlsHeight) * 100L / playerHeight).toInt().coerceIn(50, 100)
        } else 100
        return SubtitleRenderStyle(color, minOf(position.percent, limit), darkBackground, position.percent)
    }

    companion object {
        internal fun decode(color: String?, position: String?, background: Boolean?) = SubtitleAppearance(
            color = SubtitleColor.entries.firstOrNull { it.name == color } ?: SubtitleColor.WHITE,
            position = SubtitlePosition.entries.firstOrNull { it.name == position } ?: SubtitlePosition.BOTTOM,
            darkBackground = background ?: false,
        )
    }
}

/** Start edge occupied by the lock, relative to the bottom of the caption area. */
internal data class SubtitleLockBounds(val width: Int, val top: Int, val bottom: Int) {
    fun sideInset(textHeight: Int, margin: Int, textWidth: Int, availableWidth: Int): Int {
        if (top >= 0 || bottom <= -textHeight) return 0
        val inset = (width - margin).coerceIn(0, availableWidth / 2)
        return if (textWidth > availableWidth - 2 * inset) inset else 0
    }
}

/** Transient layout. Only the user's original SubtitleAppearance is persisted. */
internal data class SubtitleRenderStyle @JvmOverloads constructor(
    val color: SubtitleColor,
    val positionPercent: Int,
    val darkBackground: Boolean,
    val preferredPositionPercent: Int = positionPercent,
) {
    // Unlike mpv's percentage, the platform text box can respect both bars even if the
    // speed picker takes more than half the screen. A resize may briefly leave no room.
    fun platformHeightPx(playerHeight: Int, topHeight: Int, controlsHeight: Int): Int {
        val anchor = (playerHeight * positionPercent.toLong() / 100).toInt()
        return (minOf(anchor, playerHeight - controlsHeight) - topHeight).coerceAtLeast(0)
    }
}
