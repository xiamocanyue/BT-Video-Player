package com.btplayer.app.data.settings

enum class SubtitleColor(val label: String, val argb: Long) {
    WHITE("白色", 0xFFFFFFFF),
    YELLOW("暖黄", 0xFFFFDF70),
    CYAN("浅蓝", 0xFF91E6FF),
}

enum class SubtitlePosition(val label: String, val percent: Int) {
    BOTTOM("默认", 100), RAISED("上移", 85), HIGH("较高", 70),
}

/** In landscape, controls overlay the picture without moving either caption track. */
internal data class SubtitleBarInsets(val top: Int, val bottom: Int) {
    companion object {
        private val none = SubtitleBarInsets(0, 0)

        fun forPlayer(width: Int, height: Int, title: Int, controls: Int): SubtitleBarInsets =
            if (width > height) none else SubtitleBarInsets(title, controls)
    }
}

/** Shared across videos, independent of the current track, delay and text scale. */
data class SubtitleAppearance(
    val color: SubtitleColor = SubtitleColor.WHITE,
    val position: SubtitlePosition = SubtitlePosition.BOTTOM,
    val darkBackground: Boolean = false,
) {
    // Limit the lift when a tall control panel occupies most of the player.
    internal fun renderStyle(playerHeight: Int = 0, controlsHeight: Int = 0): SubtitleRenderStyle {
        val limit = if (playerHeight > 0 && controlsHeight > 0) {
            ((playerHeight - controlsHeight) * 100L / playerHeight).toInt().coerceIn(50, 100)
        } else 100
        return SubtitleRenderStyle(color, minOf(position.percent, limit), darkBackground, position.percent)
    }

    // The title and controls use screen coordinates. Only their overlap with the
    // centered picture reduces the space available for platform captions.
    internal fun platformArea(
        playerHeight: Int, videoHeight: Int, titleHeight: Int, controlsHeight: Int, controlsGap: Int,
    ): PlatformSubtitleArea {
        val height = videoHeight.coerceIn(0, playerHeight)
        val videoTop = (playerHeight - height + 1) / 2
        val top = maxOf(videoTop, titleHeight)
        val below = playerHeight - videoTop - height
        val overlap = if (controlsHeight > 0) (controlsHeight + controlsGap - below).coerceAtLeast(0) else 0
        val available = renderStyle().platformHeightPx(height, top - videoTop, overlap, bottomGap = height * 6 / 100)
        return PlatformSubtitleArea(top, available)
    }

    companion object {
        internal fun decode(color: String?, position: String?, background: Boolean?) = SubtitleAppearance(
            color = SubtitleColor.entries.firstOrNull { it.name == color } ?: SubtitleColor.WHITE,
            position = SubtitlePosition.entries.firstOrNull { it.name == position } ?: SubtitlePosition.BOTTOM,
            darkBackground = background ?: false,
        )
    }
}

internal data class PlatformSubtitleArea(val top: Int, val height: Int) {
    // In landscape use the same space for long captions with or without the HUD.
    fun lockBounds(
        playerWidth: Int, playerHeight: Int, videoWidth: Int,
        lockWidth: Int, lockHeight: Int, lockInLayout: Boolean,
    ): SubtitleLockBounds? {
        if (playerWidth <= playerHeight && !lockInLayout) return null
        val overlap = lockWidth - (playerWidth - videoWidth) / 2
        if (overlap <= 0 || lockHeight <= 0) return null
        val lockTop = (playerHeight - lockHeight) / 2 - (top + height)
        return SubtitleLockBounds(overlap, lockTop, lockTop + lockHeight)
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
    fun platformHeightPx(playerHeight: Int, topHeight: Int, controlsHeight: Int, bottomGap: Int = 0): Int {
        val anchor = (playerHeight * positionPercent.toLong() / 100).toInt() - bottomGap
        return (minOf(anchor, playerHeight - controlsHeight) - topHeight).coerceAtLeast(0)
    }
}
