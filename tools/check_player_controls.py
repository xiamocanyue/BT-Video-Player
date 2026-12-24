"""R-PLAY-04 / R-SUB-06. Pause with controls visible and the speed picker closed.
Run in portrait and landscape. Use --expect-cc on when subtitles are showing.
adb exec-out uiautomator dump /dev/tty | python tools/check_player_controls.py
"""

import argparse
import re
import sys
from xml.etree import ElementTree


PACKAGE = "com.btplayer.app"
ROW = ("快进 10 秒", "CC", "字幕", "倍速")
# The accessibility label names the action, not the current state.
CC_STATE = {"开启字幕": "off", "关闭字幕": "on"}


def clickable_button(node, parents):
    # Compose often puts the label on a small icon inside a larger clickable button.
    while node is not None and node.get("package") == PACKAGE:
        if node.get("clickable") == "true":
            return node
        node = parents.get(node)
    return None


def button_bounds(node, label):
    if node is None:
        raise AssertionError(f"No clickable button: {label}")
    if node.get("enabled") == "false":
        raise AssertionError(f"Disabled player control: {label}")
    rect = re.fullmatch(r"\[(-?\d+),(-?\d+)\]\[(-?\d+),(-?\d+)\]", node.get("bounds", ""))
    if not rect:
        raise AssertionError(f"Invalid bounds: {label}")
    left, top, right, bottom = map(int, rect.groups())
    if right <= left or bottom <= top:
        raise AssertionError(f"Empty player control: {label}")
    return left, top, right, bottom


def check_controls(root, expected_cc=None):
    parents = {child: parent for parent in root.iter() for child in parent}
    controls = {}
    for node in root.iter("node"):
        if node.get("package") != PACKAGE:
            continue
        description = node.get("content-desc")
        label = description or node.get("text", "")
        if not label:
            continue
        button = clickable_button(node, parents)
        # Captions and video titles can contain the exact text of a control.
        if button is None and not description:
            continue
        if label in {"适应", "裁剪铺满", "拉伸铺满"}:
            raise AssertionError(f"Unexpected aspect control: {label}")
        if re.fullmatch(r"\d+(?:\.\d+)?x", label):
            label = "倍速"
        if label in CC_STATE:
            if expected_cc is not None and CC_STATE[label] != expected_cc:
                raise AssertionError(f"Expected CC {expected_cc}, got {label}")
            label = "CC"
        elif label == "CC":
            continue  # Plain caption text is not a toggle action.
        if label in ROW or label == "横竖屏切换":
            if label in controls:
                raise AssertionError(f"Duplicate player control: {label}")
            controls[label] = button_bounds(button, label)

    missing = {*ROW, "横竖屏切换"} - controls.keys()
    if missing:
        raise AssertionError(f"Missing player controls: {sorted(missing)}")
    row = [controls[key] for key in ROW]
    if any(a[2] > b[0] for a, b in zip(row, row[1:])):
        raise AssertionError(f"Incorrect order or overlapping controls: {controls}")
    if max(rect[1] for rect in row) >= min(rect[3] for rect in row):
        raise AssertionError(f"Controls must share the playback row: {controls}")
    if controls["横竖屏切换"][3] > min(controls[key][1] for key in ("CC", "字幕")):
        raise AssertionError("Subtitle controls must be below the orientation button")


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--expect-cc", choices=("on", "off"), help="Current subtitle visibility")
    args = parser.parse_args()
    # Some Android versions append a status message after the XML.
    data, end, _ = sys.stdin.buffer.read().partition(b"</hierarchy>")
    check_controls(ElementTree.fromstring(data + end), args.expect_cc)
    print("PASS player CC, subtitle and speed controls")
