import unittest
from xml.etree import ElementTree as ET

from check_player_controls import check_controls


def button(root, label, bounds):
    return ET.SubElement(root, "node", {
        "package": "com.btplayer.app", "clickable": "true",
        "enabled": "true", "bounds": bounds, "text": label,
    })


class PlayerControlsTest(unittest.TestCase):
    def setUp(self):
        self.root = ET.Element("hierarchy")
        self.orientation = button(self.root, "横竖屏切换", "[300,0][396,96]")
        button(self.root, "快进 10 秒", "[0,100][96,196]")
        self.cc = button(self.root, "", "[100,100][196,196]")
        self.icon = ET.SubElement(self.cc, "node", {
            "package": "com.btplayer.app", "content-desc": "开启字幕",
            "clickable": "false", "bounds": "[124,124][172,172]",
        })
        button(self.root, "字幕", "[200,100][296,196]")
        button(self.root, "1.25x", "[296,100][392,196]")

    def test_action_reflects_current_visibility(self):
        for action, state, wrong in [("开启字幕", "off", "on"), ("关闭字幕", "on", "off")]:
            with self.subTest(action=action):
                self.icon.set("content-desc", action)
                check_controls(self.root)
                check_controls(self.root, state)
                with self.assertRaisesRegex(AssertionError, "Expected CC"):
                    check_controls(self.root, wrong)

    def test_missing_or_duplicate_toggle(self):
        # A cue containing "CC" is neither the button nor a duplicate of it.
        ET.SubElement(self.root, "node", {"package": "com.btplayer.app", "text": "CC"})
        check_controls(self.root)
        self.root.remove(self.cc)
        other = button(self.root, "开启字幕", "[100,100][196,196]")
        other.set("package", "other.app")
        with self.assertRaisesRegex(AssertionError, "Missing.*CC"):
            check_controls(self.root)
        self.root.append(self.cc)
        button(self.root, "关闭字幕", "[100,100][196,196]")
        with self.assertRaisesRegex(AssertionError, "Duplicate.*CC"):
            check_controls(self.root)

    def test_caption_or_title_can_match_a_control(self):
        text = ET.SubElement(self.root, "node", {
            "package": "com.btplayer.app", "class": "android.widget.TextView", "clickable": "false",
        })
        for label in ("字幕", "开启字幕", "关闭字幕", "快进 10 秒", "横竖屏切换", "适应", "裁剪铺满", "拉伸铺满", "1.0x", "倍速"):
            with self.subTest(label=label):
                text.set("text", label)
                check_controls(self.root, "off")
        self.root.remove(self.cc)
        text.set("text", "开启字幕")
        with self.assertRaisesRegex(AssertionError, "Missing.*CC"):
            check_controls(self.root, "off")

    def test_text_inside_a_clickable_button_is_still_checked(self):
        button_node = button(self.root, "", "[400,100][496,196]")
        label = ET.SubElement(button_node, "node", {
            "package": "com.btplayer.app", "text": "字幕", "clickable": "false",
        })
        with self.assertRaisesRegex(AssertionError, "Duplicate.*字幕"):
            check_controls(self.root)
        label.set("text", "适应")
        with self.assertRaisesRegex(AssertionError, "aspect"):
            check_controls(self.root)

    def test_button_bounds_override_the_smaller_icon(self):
        for bounds, error in [
            ("[95,100][196,196]", "overlapping"),
            ("[100,100][201,196]", "overlapping"),
            ("[100,196][196,292]", "playback row"),
            ("[100,100][100,196]", "Empty"),
            ("bad", "Invalid bounds"),
        ]:
            with self.subTest(bounds=bounds), self.assertRaisesRegex(AssertionError, error):
                self.cc.set("bounds", bounds)
                check_controls(self.root)

    def test_toggle_must_be_enabled_and_clickable(self):
        self.cc.set("enabled", "false")
        with self.assertRaisesRegex(AssertionError, "Disabled.*CC"):
            check_controls(self.root)
        self.cc.set("clickable", "false")
        with self.assertRaisesRegex(AssertionError, "No clickable.*CC"):
            check_controls(self.root)

    def test_orientation_and_aspect_constraints(self):
        self.orientation.set("bounds", "[300,0][396,101]")
        with self.assertRaisesRegex(AssertionError, "orientation"):
            check_controls(self.root)
        button(self.root, "适应", "[500,0][596,96]")
        with self.assertRaisesRegex(AssertionError, "aspect"):
            check_controls(self.root)


if __name__ == "__main__":
    unittest.main()
