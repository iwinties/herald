#!/usr/bin/env python3
"""Reference rules for live_text_r1.json (PLAN-20261223-pipup-ideas): a clock and a countdown in card text.

Android, Samsung, LG and Home Assistant each implement these. This checks the fixture itself.
The receiver supplies the clock text with the format its own on-screen clock uses.
"""
import json
import re
from pathlib import Path

MAX_UNTIL = 4102444800


def error(card):
    if "live_text" in card and not isinstance(card["live_text"], bool):
        return "bad live_text"
    if "countdown_until" in card:
        until = card["countdown_until"]
        if card.get("live_text") is not True or type(until) is not int or not 0 <= until <= MAX_UNTIL:
            return "bad countdown_until"
    return None


def seconds(now_ms, countdown_until, closes_ms):
    """Whole seconds left, rounded up. None for a card that stays open without its own end."""
    end = countdown_until * 1000 if countdown_until is not None else closes_ms
    return None if end is None else max(0, -((now_ms - end) // 1000))


def countdown(left):
    """The chip format `auto`."""
    hours, minutes, secs = left // 3600, left % 3600 // 60, left % 60
    if hours >= 24:
        return f"{hours // 24}d {hours % 24}h"
    return f"{hours}:{minutes:02}:{secs:02}" if hours else f"{minutes}:{secs:02}"


def render(text, clock, left):
    return text.replace("{clock}", clock).replace("{remaining}", "" if left is None else countdown(left))


def widest(text, clock, left, digit):
    """What to measure once, so that the text never needs more room later."""
    wide = re.sub(r"\d", digit, clock)
    if re.match(r"\d\D", clock):
        wide = digit + wide  # 9:59 becomes 10:00
    rest = "" if left is None else re.sub(r"\d", digit, countdown(left))
    if left is not None and left >= 86400 and len(rest) < 8:
        rest = ":".join([digit * 2] * 3)  # Below a day it counts in hours, minutes and seconds.
    return text.replace("{clock}", wide).replace("{remaining}", rest)


def spoken(text):
    """Spoken text and stored history leave the tokens out."""
    if "{clock}" not in text and "{remaining}" not in text:
        return text
    return re.sub(r" {2,}", " ", text.replace("{clock}", "").replace("{remaining}", "")).strip()


def main():
    doc = json.loads((Path(__file__).parent / "live_text_r1.json").read_text(encoding="utf-8"))
    count = 0
    for case in doc["parse"]:
        assert error(case["card"]) == case.get("error") and case["ok"] == ("error" not in case), case
        count += 1
    for case in doc["remaining"]:
        assert seconds(case["now_ms"], case["countdown_until"], case["closes_ms"]) == case["seconds"], case
        count += 1
    for case in doc["render"]:
        assert render(case["text"], case["clock"], case["remaining"]) == case["out"], case
        count += 1
    for case in doc["widest"]:
        assert widest(case["text"], case["clock"], case["remaining"], case["digit"]) == case["out"], case
        assert len(render(case["text"], case["clock"], case["remaining"])) <= len(case["out"]), case
        count += 1
    for case in doc["spoken"]:
        assert spoken(case["text"]) == case["out"], case
        count += 1
    print(f"PASS live text: {count} cases for the clock, the time left, the reserved room and spoken text")


if __name__ == "__main__":
    main()
