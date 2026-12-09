"""Colour values: #RRGGBB, or #AARRGGBB with the alpha first (TV app style_v5)."""

import re

ALPHA_COLOR = re.compile(r"^#[0-9a-fA-F]{8}\Z")


def is_color_key(key) -> bool:
    return isinstance(key, str) and (
        key in ("accent", "background", "color", "on_color")
        or key.endswith("_color")
        or key.endswith("_background")
    )


def _walk(value, change):
    """Yield or replace every colour value under a colour key; chip_dock_colors maps position to colour."""
    if isinstance(value, list):
        return [_walk(item, change) for item in value]
    if not isinstance(value, dict):
        return value
    result = {}
    for key, item in value.items():
        if key == "chip_dock_colors" and isinstance(item, dict):
            result[key] = {pos: change(colour) for pos, colour in item.items()}
        elif is_color_key(key) and isinstance(item, str):
            result[key] = change(item)
        else:
            result[key] = _walk(item, change)
    return result


def uses_alpha_color(value) -> bool:
    """True when any colour value in a service payload has an alpha (8 hex digits)."""
    found = []

    def note(colour):
        if isinstance(colour, str) and ALPHA_COLOR.match(colour):
            found.append(colour)
        return colour

    _walk(value, note)
    return bool(found)


def without_alpha(value):
    """A copy with every #AARRGGBB colour cut to its #RRGGBB part, for a TV without style_v5."""
    return _walk(value, lambda c: "#" + c[3:] if isinstance(c, str) and ALPHA_COLOR.match(c) else c)
