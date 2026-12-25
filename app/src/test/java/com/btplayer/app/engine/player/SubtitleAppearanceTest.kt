package com.btplayer.app.engine.player

import com.btplayer.app.data.settings.PlatformSubtitleArea
import com.btplayer.app.data.settings.SubtitleAppearance
import com.btplayer.app.data.settings.SubtitleBarInsets
import com.btplayer.app.data.settings.SubtitleColor
import com.btplayer.app.data.settings.SubtitleLockBounds
import com.btplayer.app.data.settings.SubtitlePosition
import com.btplayer.app.engine.assertEquals
import com.btplayer.app.ui.player.subtitleScalePercent
import com.btplayer.app.ui.settings.sourceSummary
import com.btplayer.app.ui.settings.styleSummary
import com.btplayer.app.domain.XUNLEI

class SubtitleAppearanceTest {
    fun managementSummaryReflectsStoredStyleAndConfiguredSources() {
        assertEquals("白色 · 默认 · 无底色", SubtitleAppearance().styleSummary())
        assertEquals("暖黄 · 较高 · 半透明黑底", SubtitleAppearance.decode("YELLOW", "HIGH", true).styleSummary())
        assertEquals("正在读取字幕源…", sourceSummary(emptyMap()))
        val providers = mapOf(XUNLEI to "迅雷字幕", "demo" to "订阅")
        assertEquals("2 个可用源", sourceSummary(providers))
    }

    fun scalePercentRoundsLegacyValuesAndPreservesEverySliderStep() {
        for (percent in 60..180) {
            assertEquals(percent, subtitleScalePercent(percent / 100f))
        }
        assertEquals(60, subtitleScalePercent(0.5f))
        assertEquals(100, subtitleScalePercent(0.999f))
        assertEquals(101, subtitleScalePercent(1.006f))
        assertEquals(180, subtitleScalePercent(1.81f))
    }

    fun onlyCaptionsCrossingTheLockNeedAnInset() {
        // Portrait 720 x 1184, 180% text. The button covers y=544..640, caption ends at 943.
        val lock = SubtitleLockBounds(124, 544 - 943, 640 - 943)
        assertEquals(92, lock.sideInset(353, 32, 576, 624))
        assertEquals(0, lock.sideInset(303, 32, 576, 624))
        assertEquals(0, lock.sideInset(353, 32, 440, 624))
        assertEquals(0, lock.copy(top = 0, bottom = 96).sideInset(353, 32, 576, 624))
        assertEquals(0, lock.sideInset(353, 130, 576, 624))
        assertEquals(20, lock.sideInset(353, 32, 40, 40))
    }

    fun landscapeControlsLeaveBothMpvTracksAndPlatformCaptionsInPlace() {
        val picture = MpvSubtitleArea(720, 27, 27)
        for (preset in SubtitlePosition.entries) {
            val saved = SubtitleAppearance(position = preset)
            val hidden = saved.platformArea(720, 666, 0, 0, 16)
            for (panel in listOf(0, 210, 310, 600, 0)) {
                val bars = SubtitleBarInsets.forPlayer(1184, 720, if (panel == 0) 0 else 188, panel)
                val style = saved.renderStyle(720, bars.bottom)
                assertEquals(saved.renderStyle(), style)
                assertEquals(preset.percent, picture.primary(style))
                assertEquals(SECONDARY_POSITION, picture.secondary(secondarySubtitlePosition(720, bars.top)))
                assertEquals(hidden, saved.platformArea(720, 666, bars.top, bars.bottom, 16))
            }
        }
    }

    fun landscapeLongCaptionsKeepTheirLockInsetWhenControlsFade() {
        val area = SubtitleAppearance(position = SubtitlePosition.HIGH).platformArea(720, 666, 0, 0, 16)
        for (shown in listOf(false, true, false)) {
            val lock = checkNotNull(area.lockBounds(1184, 720, 1184, 124, 96, shown))
            assertEquals(92, lock.sideInset(150, 32, 1044, 1088))
            assertEquals(0, lock.sideInset(150, 32, 600, 1088))
            assertEquals(0, lock.sideInset(40, 32, 1044, 1088))
            // A narrow video leaves the button entirely in the side bar.
            assertEquals(null, area.lockBounds(1184, 720, 900, 124, 96, shown))
        }
        assertEquals(null, area.lockBounds(1184, 720, 1184, 0, 0, false))
        val portrait = PlatformSubtitleArea(188, 755)
        assertEquals(null, portrait.lockBounds(720, 1184, 720, 124, 96, false))
        assertEquals(SubtitleLockBounds(124, -399, -303), portrait.lockBounds(720, 1184, 720, 124, 96, true))
    }

    fun returningToPortraitRestoresControlAvoidanceInsideThePicture() {
        val saved = SubtitleAppearance()
        val visible = SubtitleBarInsets.forPlayer(720, 1184, 188, 216)
        val hidden = SubtitleBarInsets.forPlayer(720, 1184, 0, 0)
        assertEquals(81, saved.renderStyle(1184, visible.bottom).positionPercent)
        assertEquals(31, secondarySubtitlePosition(1184, visible.top))
        assertEquals(PlatformSubtitleArea(188, 764), saved.platformArea(1184, 1184, visible.top, visible.bottom, 16))
        assertEquals(100, saved.renderStyle(1184, hidden.bottom).positionPercent)
        assertEquals(SECONDARY_POSITION, secondarySubtitlePosition(1184, hidden.top))
        assertEquals(visible, SubtitleBarInsets.forPlayer(720, 720, 188, 216))
    }

    fun platformTextFitsBetweenTheTitleAndPlaybackControls() {
        val saved = SubtitleAppearance()
        fun available(top: Int, bottom: Int) = saved.renderStyle(720, bottom).platformHeightPx(720, top, bottom)
        assertEquals(720, available(0, 0))
        assertEquals(316, available(188, 210))
        assertEquals(215, available(188, 310))
        assertEquals(132, available(188, 400))
        assertEquals(0, available(188, 600))
        val high = saved.copy(position = SubtitlePosition.HIGH).renderStyle(1184, 210)
        assertEquals(640, high.platformHeightPx(1184, 188, 210))
        assertEquals(0, high.platformHeightPx(0, 188, 210))
    }

    fun platformCaptionsFollowThePictureThroughRotation() {
        fun area(player: Int, video: Int, position: SubtitlePosition = SubtitlePosition.BOTTOM,
                 title: Int = 0, controls: Int = 0) =
            SubtitleAppearance(position = position).platformArea(player, video, title, controls, 16)

        // 16:9 video in a 720 x 1184 portrait window. Bars outside the picture do not move the text.
        assertEquals(PlatformSubtitleArea(390, 381), area(1184, 405))
        assertEquals(area(1184, 405), area(1184, 405, title = 188, controls = 210))
        assertEquals(PlatformSubtitleArea(390, 320), area(1184, 405, SubtitlePosition.RAISED))
        assertEquals(PlatformSubtitleArea(390, 259), area(1184, 405, SubtitlePosition.HIGH))
        // The same video in landscape. Respect partial overlaps and a panel covering most of the image.
        assertEquals(PlatformSubtitleArea(27, 627), area(720, 666))
        assertEquals(PlatformSubtitleArea(188, 306), area(720, 666, title = 188, controls = 210))
        assertEquals(0, area(720, 666, title = 188, controls = 600).height)
        assertEquals(PlatformSubtitleArea(0, 677), area(720, 720))
        assertEquals(0, area(0, 405).height)
        assertEquals(0, area(720, 0).height)
    }

    fun storedStyleDefaultsAndValuesRoundTrip() {
        assertEquals(SubtitleAppearance(), SubtitleAppearance.decode(null, null, null))
        assertEquals(SubtitleAppearance(darkBackground = true), SubtitleAppearance.decode("invalid", "999", true))
        for (color in SubtitleColor.entries) for (position in SubtitlePosition.entries) {
            for (background in listOf(true, false)) {
                val appearance = SubtitleAppearance(color, position, background)
                assertEquals(appearance, SubtitleAppearance.decode(color.name, position.name, background))
                val options = appearance.renderStyle().mpvStyleOptions()
                check(options.getValue("sub-color").matches(Regex("#[0-9a-f]{6}")))
                check(options.getValue("sub-pos").toInt() in 70..100)
            }
        }
    }

    fun mpvCaptionsStayRelativeToVideoAcrossRotationAndControls() {
        val appearance = SubtitleAppearance(position = SubtitlePosition.RAISED)
        fun checkPosition(height: Int, controls: Int, expected: String) {
            val options = appearance.renderStyle(height, controls).mpvStyleOptions()
            assertEquals("no", options["sub-use-margins"])
            assertEquals("no", options["sub-scale-with-window"])
            assertEquals(expected, options["sub-pos"])
        }
        checkPosition(1184, 0, "85")
        checkPosition(720, 216, "70")
        checkPosition(720, 0, "85")
        checkPosition(1184, 0, "85")
    }

    fun letterboxingOnlyMovesCaptionsForControlsInsideThePicture() {
        val portrait = MpvSubtitleArea(1184, 389, 390)
        for (preset in SubtitlePosition.entries) {
            val style = SubtitleAppearance(position = preset).renderStyle(1184, 216)
            assertEquals(preset.percent.toString(), style.mpvStyleOptions(portrait)["sub-pos"])
        }
        assertEquals(15, portrait.secondary(31))
        val wide = MpvSubtitleArea(720, 27, 27)
        val controls = SubtitleAppearance().renderStyle(720, 216)
        assertEquals(71, wide.primary(controls))
        assertEquals(41, wide.secondary(42))
        assertEquals(100, wide.primary(SubtitleAppearance().renderStyle()))
        assertEquals(15, wide.secondary(SECONDARY_POSITION))
        assertEquals(70, wide.primary(SubtitleAppearance(position = SubtitlePosition.HIGH).renderStyle(720, 216)))
        assertEquals(85, portrait.primary(SubtitleAppearance(position = SubtitlePosition.RAISED).renderStyle(1184, 216)))
    }

    fun croppedOrUnknownPictureKeepsTheSurfaceLimits() {
        val style = SubtitleAppearance().renderStyle(720, 216)
        for (area in listOf(
            MpvSubtitleArea(720, 0, 0), MpvSubtitleArea(720, -60, -60),
            MpvSubtitleArea(0, 0, 0), MpvSubtitleArea(720, 370, 350), MpvSubtitleArea(720, -1, 27),
        )) {
            assertEquals(70, area.primary(style))
            assertEquals(42, area.secondary(42))
        }
    }

    fun mpvStylesAreReversibleWithoutOverridingAss() {
        val preset = SubtitleAppearance(SubtitleColor.YELLOW, SubtitlePosition.RAISED, true).renderStyle().mpvStyleOptions()
        assertEquals("#ffdf70", preset["sub-color"])
        assertEquals("85", preset["sub-pos"])
        assertEquals("background-box", preset["sub-border-style"])
        val defaults = SubtitleAppearance().renderStyle().mpvStyleOptions()
        assertEquals(preset.keys, defaults.keys)
        assertEquals("#ffffff", defaults["sub-color"])
        assertEquals("100", defaults["sub-pos"])
        assertEquals("outline-and-shadow", defaults["sub-border-style"])
        assertEquals("0", defaults["sub-shadow-offset"])
        check(preset.keys.none { "ass" in it || "font" in it || it == "sub-delay" || it == "sub-scale" })
    }

    fun controlsOnlyLiftSubtitlesWhenTheyOverlap() {
        val saved = SubtitleAppearance(SubtitleColor.CYAN, SubtitlePosition.RAISED, true)
        val original = saved.renderStyle()
        assertEquals(original, saved.renderStyle(0, 200))
        assertEquals(original, saved.renderStyle(1200, 120))
        assertEquals(original.copy(positionPercent = 82), saved.renderStyle(1184, 210))
        assertEquals("70", saved.renderStyle(720, 216).mpvStyleOptions()["sub-pos"])
        assertEquals(original.copy(positionPercent = 50), saved.renderStyle(360, 450))
        assertEquals(original, saved.renderStyle(720, 0))
        assertEquals(SubtitlePosition.RAISED, saved.position)
    }
}
