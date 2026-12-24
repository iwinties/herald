#!/usr/bin/env python3
"""Reference rules for look_fields_r1.json (PLAN-20261223-pipup-ideas): exact card width and button borders.

Android, Samsung, LG and Home Assistant each implement these. This checks the fixture itself.
"""
import json
import re
from pathlib import Path

COLOR = re.compile(r"#(?:[0-9A-Fa-f]{6}|[0-9A-Fa-f]{8})")
LINES = {"none": 0, "thin": 2, "medium": 4, "thick": 6}
DEFAULTS = {"border": "none", "button_border": "none", "button_border_color": "auto",
            "button_focus_border_color": "auto", "button_text_color": "#DCE3EA"}
# Built-in Looks that set a border colour and leave the border off on purpose.
QUIET_LOOKS = {"sidecar", "satsuma"}


def color(value):
    return isinstance(value, str) and bool(COLOR.fullmatch(value))


def valid(field, value):
    if field == "width":
        if isinstance(value, str):
            return value == "auto" or bool(re.fullmatch(r"[1-9][0-9]{2,3}px", value)) and 384 <= int(value[:-2]) <= 1920
        return isinstance(value, (int, float)) and not isinstance(value, bool) and value == int(value) and 20 <= value <= 100
    if field == "button_border":
        return isinstance(value, str) and value in LINES
    return value == "auto" or color(value)


def valid_button(field, value):
    return field in ("border_color", "focus_border_color") and color(value)


def reference_px(width):
    """The width on a 1920-wide screen."""
    return int(width[:-2]) if isinstance(width, str) else (1920 * width + 50) // 100


def card_width(width, layout, screen, fullscreen=False):
    """Pixels on this screen, or None where the card's size applies."""
    if width == "auto" or fullscreen or layout not in ("card", "text"):
        return None
    if isinstance(width, str):
        return (screen * int(width[:-2]) + 960) // 1920
    return (screen * width + 50) // 100


def smaller(width):
    """Night, gaming and cinema: three quarters of the width, never under a fifth of the screen."""
    return width if width == "auto" else f"{max(384, (3 * reference_px(width) + 2) // 4)}px"


def line(border, height):
    return max(1, (height * LINES[border] + 540) // 1080) if LINES[border] else 0


def implied(look, request):
    """A colour in the request is enough for a thin border, unless the request or the Look decides."""
    style = {**DEFAULTS, **look, **request}
    if "border_color" in request and "border" not in request and style["border"] == "none":
        style["border"] = "thin"
    if request.get("button_border_color", "auto") != "auto" and "button_border" not in request and style["button_border"] == "none":
        style["button_border"] = "thin"
    return style


def argb(value):
    return "#" + ("FF" + value[1:] if len(value) == 7 else value[1:]).upper()


def button(look, request, own):
    style = implied(look, request)
    border = style["button_border"]
    if border == "none" and "border_color" in own and "button_border" not in request:
        border = "thin"
    rest = own.get("border_color", style["button_border_color"])
    if rest == "auto":
        text = argb(own.get("text_color", style["button_text_color"]))
        rest = f"#{round(int(text[1:3], 16) * 153 / 255):02X}{text[3:]}"
    focus = own.get("focus_border_color", style["button_focus_border_color"])
    return border, argb(rest), None if focus == "auto" else argb(focus)


def main():
    doc = json.loads((Path(__file__).parent / "look_fields_r1.json").read_text(encoding="utf-8"))
    count = 0
    for case in doc["parse"]:
        assert valid(case["field"], case["value"]) is case["ok"], case
        count += 1
    for case in doc["parse_button"]:
        assert valid_button(case["field"], case["value"]) is case["ok"], case
        count += 1
    for case in doc["width"]:
        assert card_width(case["width"], case["layout"], case["screen"], case.get("fullscreen", False)) == case["px"], case
        count += 1
    for case in doc["smaller"]:
        assert smaller(case["width"]) == case["to"] and valid("width", case["to"]), case
        count += 1
    for case in doc["line"]:
        assert line(case["border"], case["height"]) == case["px"], case
        count += 1
    for case in doc["card"]:
        assert "look_id" not in case or case["look_id"] in QUIET_LOOKS, case
        assert implied(case.get("look", {}), case["request"])["border"] == case["border"], case
        count += 1
    for case in doc["button"]:
        assert button(case["look"], case["request"], case["button"]) == (case["border"], case["color"], case["focus_color"]), case
        count += 1
    assert {c.get("look_id") for c in doc["card"]} >= QUIET_LOOKS and count >= 60, count
    print(f"PASS look fields: {count} cases for exact width, button borders and one colour being enough")


if __name__ == "__main__":
    main()
