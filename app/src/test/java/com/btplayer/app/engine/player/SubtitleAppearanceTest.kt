package com.btplayer.app.engine.player

import com.btplayer.app.data.settings.SubtitleAppearance
import com.btplayer.app.data.settings.SubtitleColor
import com.btplayer.app.data.settings.SubtitlePosition
import com.btplayer.app.engine.assertEquals

class SubtitleAppearanceTest {
    fun storedStyleDefaultsAndValuesRoundTrip() {
        assertEquals(SubtitleAppearance(), SubtitleAppearance.decode(null, null, null))
        assertEquals(SubtitleAppearance(darkBackground = true), SubtitleAppearance.decode("invalid", "999", true))
        for (color in SubtitleColor.entries) for (position in SubtitlePosition.entries) {
            for (background in listOf(true, false)) {
                val appearance = SubtitleAppearance(color, position, background)
                assertEquals(appearance, SubtitleAppearance.decode(color.name, position.name, background))
                val options = appearance.mpvStyleOptions()
                check(options.getValue("sub-color").matches(Regex("#[0-9a-f]{6}")))
                check(options.getValue("sub-pos").toInt() in 70..100)
            }
        }
    }

    fun mpvStylesAreReversibleWithoutOverridingAss() {
        val preset = SubtitleAppearance(SubtitleColor.YELLOW, SubtitlePosition.RAISED, true).mpvStyleOptions()
        assertEquals("#ffdf70", preset["sub-color"])
        assertEquals("85", preset["sub-pos"])
        assertEquals("background-box", preset["sub-border-style"])
        val defaults = SubtitleAppearance().mpvStyleOptions()
        assertEquals(preset.keys, defaults.keys)
        assertEquals("#ffffff", defaults["sub-color"])
        assertEquals("100", defaults["sub-pos"])
        assertEquals("outline-and-shadow", defaults["sub-border-style"])
        assertEquals("0", defaults["sub-shadow-offset"])
        check(preset.keys.none { "ass" in it || "font" in it || it == "sub-delay" || it == "sub-scale" })
    }
}
