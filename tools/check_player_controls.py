"""R-PLAY-04 regression check. Pause a video with the controls visible, then run
adb exec-out uiautomator dump /dev/tty | python tools/check_player_controls.py
in both portrait and landscape, with the speed picker closed.
"""

import re
import sys
from xml.etree import ElementTree


def check_controls(root):
    controls = {}
    for node in root.iter("node"):
        if node.get("package") != "com.btplayer.app":
            continue
        label = node.get("content-desc") or node.get("text", "")
        if label in {"适应", "裁剪铺满", "拉伸铺满"}:
            raise AssertionError(f"Unexpected aspect control: {label}")
        if re.fullmatch(r"\d+(?:\.\d+)?x", label):
            label = "倍速"
        if label in {"字幕", "倍速", "快进 10 秒", "横竖屏切换"}:
            if label in controls:
                raise AssertionError(f"Duplicate player control: {label}")
            left, top, right, bottom = map(int, re.findall(r"-?\d+", node.get("bounds", "")))
            if right <= left or bottom <= top:
                raise AssertionError(f"Empty player control: {label}")
            controls[label] = (left, top, right, bottom)

    missing = {"字幕", "倍速", "快进 10 秒", "横竖屏切换"} - controls.keys()
    if missing:
        raise AssertionError(f"Missing player controls: {sorted(missing)}")
    jump, subtitle, speed = (controls[key] for key in ("快进 10 秒", "字幕", "倍速"))
    if not (jump[2] <= subtitle[0] and subtitle[2] <= speed[0]):
        raise AssertionError(f"Incorrect order or overlapping controls: {controls}")
    if max(jump[1], subtitle[1], speed[1]) >= min(jump[3], subtitle[3], speed[3]):
        raise AssertionError(f"Subtitle and speed must share the playback row: {controls}")
    if controls["横竖屏切换"][3] > subtitle[1]:
        raise AssertionError("Subtitle control must be below the orientation button")


if __name__ == "__main__":
    # Some Android versions append a status message after the XML.
    data, end, _ = sys.stdin.buffer.read().partition(b"</hierarchy>")
    check_controls(ElementTree.fromstring(data + end))
    print("PASS player subtitle and speed controls")
