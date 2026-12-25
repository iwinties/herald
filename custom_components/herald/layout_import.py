"""Validate an untrusted, presentation-only layout before binding it to one TV."""

import hashlib
import json
import re

from .editor_fields import DETAILS, HUD, HUD_KEYS, MOTIFS, NAV_LAYOUTS, TILES, TYPOGRAPHY, VISUAL, uses_card_effects, uses_motifs, valid_detail, valid_named_font, valid_stops, valid_typography, valid_width
from .allowances import LEGACY_CONTROLS
from .pro import is_pro_style_override
from .quick_controls import MAX_QUICK_CONTROLS, QUICK_CONTROL_DOMAINS


class UnsupportedDesign(ValueError):
    """A validated Studio design needs a capability this receiver does not advertise."""


class UnsupportedIcons(UnsupportedDesign):
    """The TV cannot keep floating camera buttons on screen."""

    error = "design_update_icons"


class UnsupportedStops(UnsupportedDesign):
    """A design requires a newer receiver."""

    error = "design_update_stops"


BUTTON_BORDERS = {"button_border", "button_border_color", "button_focus_border_color"}


class UnsupportedLookFields(UnsupportedDesign):
    """The TV cannot draw an exact card width or button borders yet."""

    error = "design_update_look"


class UnsupportedDetails(UnsupportedDesign):
    """The TV needs an update for the selected surface or buttons."""

    error = "design_update_detail"


def uses_details(design):
    return uses_card_effects(design["style"]) or bool(DETAILS.keys() & design["style"].keys()) or any(
        t.get(k, "inherit") != "inherit" for t in design.get("tiles", []) for k in DETAILS
    )


class UnsupportedTypography(UnsupportedDesign):
    """The TV cannot read individual text settings yet."""

    error = "design_update_typography"


class UnsupportedMotifs(UnsupportedDesign):
    """The TV needs an update for sculpted Look motifs or Look navigation."""

    error = "design_update_motifs"


def uses_design_motifs(design):
    return (
        uses_motifs(design["style"])
        or any(
            t.get(k, "inherit") not in ("inherit", MOTIFS[k][0])
            for t in design.get("tiles", [])
            for k in MOTIFS
        )
        or design.get("panel", {}).get("layout") in NAV_LAYOUTS
    )


def _unique(pairs):
    result = dict(pairs)
    if len(result) != len(pairs):
        raise ValueError
    return result


def _label(value, limit):
    if not isinstance(value, str) or not value.strip() or value != value.strip():
        raise ValueError
    if not value.isprintable() or any(c in value for c in "<>[]{}*`") or len(value.encode("utf-16-le")) > limit * 2:
        raise ValueError


def _fields(values, specs):
    if not isinstance(values, dict) or values.keys() - specs.keys():
        raise ValueError
    for key, value in values.items():
        _, rule = specs[key]
        if key in TYPOGRAPHY:
            valid = valid_typography(key, value)
        elif isinstance(rule, list):
            lo, hi, step = rule
            valid = type(value) is int and lo <= value <= hi and (value - lo) % step == 0
        elif rule in ("mask", "tile-mask"):
            valid = (rule == "tile-mask" and value == "inherit") or valid_detail(key, value)
        elif rule in ("stops", "tile-stops"):
            valid = (rule == "tile-stops" and value == "inherit") or valid_stops(value)
        elif rule == "width":
            valid = valid_width(value)
        elif rule == "boolean":
            valid = type(value) is bool
        elif key in ("icon", "icon_on", "icon_off") and isinstance(value, str) and value.startswith("mdi:"):
            valid = re.fullmatch(r"mdi:[a-z0-9-]{1,60}", value)
        elif key in ("font", "chip_tooltip_font") and isinstance(value, str) and ":" in value:
            valid = valid_named_font(value)
        elif rule in ("color", "auto-color"):
            valid = isinstance(value, str) and (
                rule == "auto-color" and value == "auto"
                or re.fullmatch(r"#[0-9a-fA-F]{6}", value)
            )
        else:
            valid = isinstance(value, str) and value in rule.split()
        if not valid:
            raise ValueError


def parse_design(raw, is_pro, control_limit=LEGACY_CONTROLS):
    if not isinstance(raw, str) or len(raw) > 8192:
        raise ValueError
    try:
        data = json.loads(raw, object_pairs_hook=_unique)
    except RecursionError as err:
        raise ValueError from err
    if not isinstance(data, dict) or type(data.get("v")) is not int or data["v"] != 1:
        raise ValueError
    _label(data.get("name"), 40)
    keys = {"v", "kind", "name", "style"}
    if data.get("kind") == "look" and set(data) == keys:
        _fields(data["style"], VISUAL)
        if not data["style"]:
            raise ValueError
        premium = False
    elif data.get("kind") == "controls" and set(data) in (keys | {"labels", "panel"}, keys | {"labels", "panel", "tiles"}):
        _fields(data["style"], {k: VISUAL[k] for k in HUD_KEYS})
        panel = data["panel"]
        _fields(panel, HUD)
        panel = data["panel"] = {k: panel.get(k, spec[0]) for k, spec in HUD.items()}
        labels = data["labels"]
        if not isinstance(labels, list) or not 1 <= len(labels) <= MAX_QUICK_CONTROLS:
            raise ValueError
        for label in labels:
            _label(label, 24)
        tiles = data.get("tiles", [{} for _ in labels])
        if not isinstance(tiles, list) or len(tiles) != len(labels):
            raise ValueError
        for tile in tiles:
            _fields(tile, TILES)
        data["tiles"] = tiles
        premium = (
            any(t.get("variant") == "quick_control" for t in tiles)
            or any(v != "inherit" and is_pro_style_override(k, v) for t in tiles for k, v in t.items())
            or any(t.get("picture", "none") != "none" or t.get("graph", "off") != "off" for t in tiles)
            or len(labels) > control_limit or panel["layout"] in ("grid", *NAV_LAYOUTS)
            or panel["appearance"] == "quick_control" or panel["dock"] == "panel"
            or panel["transition"] == "slide" or panel["auto_close"] != "unchanged"
            or panel["show_clock"] or panel["dock_color"] != HUD["dock_color"][0]
            or panel["dock_opacity"] != HUD["dock_opacity"][0]
        )
    else:
        raise ValueError
    if not is_pro and (premium or any(is_pro_style_override(k, v) for k, v in data["style"].items())):
        raise PermissionError
    return data


def look_id(name):
    return "web_" + hashlib.sha256(name.encode()).hexdigest()[:16]


def _bind_media(tile, options):
    """Move a tile's picture and graph into its options, and return its other fields."""
    media = {k: tile.get(k, TILES[k][0]) for k in ("picture", "picture_fit", "picture_shape", "graph")}
    old = options.get("picture")
    if media["picture"] == "entity":
        options["picture"] = {"source": "entity", "fit": media["picture_fit"]}
        if media["picture_shape"] != "auto":
            options["picture"]["shape"] = media["picture_shape"]
    # Studio can't choose a camera or a URL, so it leaves one that was chosen in Home Assistant alone.
    elif not isinstance(old, dict) or old.get("source") not in ("camera", "url"):
        options.pop("picture", None)
    if media["graph"] != "off":
        options["graph"] = media["graph"]
    else:
        options.pop("graph", None)
    return {k: v for k, v in tile.items() if k not in media}


def bind_controls(design, entities, old):
    """Only local selections supply entity IDs. Import no service calls or targets."""
    if (not isinstance(entities, list) or len(entities) != len(design["labels"])
            or any(not isinstance(e, str) or e.partition(".")[0] not in QUICK_CONTROL_DOMAINS
                   or not re.fullmatch(r"[a-z0-9_]+\.[a-z0-9_]+", e) for e in entities)
            or len(set(entities)) != len(entities)):
        raise ValueError
    options = dict(old)
    panel = dict(design["panel"])
    style = dict(design["style"])
    for key in ("meter_style", "meter_color"):
        style[key] = panel.pop(key)
    options["quick_controls_style"] = style
    options["quick_controls"] = entities
    options["quick_controls_look"] = ""
    options["quick_controls_title"] = design["name"] if panel["dock"] == "panel" else ""
    close = panel.pop("auto_close")
    if close != "unchanged":
        options["quick_controls_auto_close"] = int(close)
    if panel["dock"] != "panel":
        panel.pop("dock_color")
        panel.pop("dock_opacity")
        options.pop("quick_controls_dock_color", None)
        options.pop("quick_controls_dock_opacity", None)
    options.update({"quick_controls_" + k: v for k, v in panel.items()})
    overrides = dict(old.get("quick_controls_overrides") or {})
    for entity, label, tile in zip(entities, design["labels"], design["tiles"], strict=True):
        options_for_tile = {**overrides.get(entity, {}), "name": label}
        per_tile = dict(options_for_tile.get("style") or {})
        # A new design must not resurrect an image from an older panel.
        if per_tile.get("pattern") == "custom":
            for key in DETAILS:
                if key == "pattern" or key.startswith("pattern_"):
                    per_tile.pop(key, None)
        else:
            per_tile.pop("pattern_tile", None)
        # Numeric tile fields inherit by omission, including in older designs.
        for key in ("pattern_mode", "pattern_x", "pattern_y", "pattern_scale"):
            per_tile.pop(key, None)
        for key, value in _bind_media(tile, options_for_tile).items():
            target = per_tile if key in HUD_KEYS else options_for_tile
            if value == "inherit" or (value == "auto" and key not in ("chip_shape", "gradient_stops", "pattern_tile")):
                target.pop(key, None)
            else:
                target[key] = value
        if per_tile:
            options_for_tile["style"] = per_tile
        else:
            options_for_tile.pop("style", None)
        overrides[entity] = options_for_tile
    options["quick_controls_overrides"] = overrides
    return options


def panel_revision(entry):
    """Snapshot the active selection when a controls form first opens."""
    from .panels import COLLECTION

    stored = entry.options.get(COLLECTION)
    return stored.get("revision") if isinstance(stored, dict) else None


async def async_apply_controls(entry, options, revision):
    """A Studio import or Quick Controls form may race a TV or mode switch."""
    from .panels import BINDING, PanelError

    if panel_revision(entry) != revision:
        raise PanelError("conflict", 409)
    manager = getattr(getattr(getattr(entry, "runtime_data", None), "quick_controls", None), "panels", None)
    if getattr(manager, "managed", False):
        return await manager.apply_options(options, revision)
    if entry.options.get(BINDING) or options.get(BINDING):
        raise PanelError()
    return options
