"""Visual editor contract. Run this file to refresh the static website module."""

import json
import re


def valid_stops(value):
    """One atomic, ordered set of three stops, or the TV preset."""
    if value == "auto":
        return True
    if not isinstance(value, str) or len(value) > 64:
        return False
    parts = value.split(",")
    if len(parts) != 3:
        return False
    last = -1
    for part in parts:
        match = re.fullmatch(r"(?:auto|#[0-9a-fA-F]{6}(?:[0-9a-fA-F]{2})?)@(0|[1-9][0-9]?|100)", part)
        if not match or int(match[1]) <= last:
            return False
        last = int(match[1])
    return True


def valid_width(value):
    """An exact card width: auto, 20-100 percent of the screen or 384px-1920px on a 1920-pixel-wide screen."""
    if isinstance(value, str):
        return value == "auto" or bool(re.fullmatch(r"[1-9][0-9]{2,3}px", value)) and 384 <= int(value[:-2]) <= 1920
    return type(value) is int and 20 <= value <= 100


FONT = "sans condensed serif mono light thin"
WEIGHT = "thin extralight light normal medium semibold bold extrabold black"
TYPOGRAPHY = {}
for role in ("title", "body", "button", "chip"):
    TYPOGRAPHY.update({
        f"{role}_font": ["inherit", "inherit " + FONT],
        f"{role}_font_weight": ["inherit", "inherit " + WEIGHT],
        f"{role}_text_scale": [100, [85, 125, 5]],
    })
CHIP_TYPOGRAPHY = tuple(k for k in TYPOGRAPHY if k.startswith("chip_"))


BUTTONS = "solid outline underline raised"
PRO_BUTTONS = ("glass", "neon", "cut", "keycap", "ticket")
EFFECTS = {
    "background_effect": ["none", "none aurora chase prism rain bokeh landscape equalizer contours orbit weave aurora_glass ripples fluted bloom liquid layers"],
    "effect_motion": ["still", "still slow normal"],
    "effect_strength": [80, [20, 100, 10]],
    "effect_color": ["auto", "auto-color"],
    "effect_highlight_color": ["auto", "auto-color"],
    "effect_scale": [100, [40, 600, 10]],
    "effect_x": [-1, [-1, 100, 1]],
    "effect_y": [-1, [-1, 100, 1]],
}


MOTIFS = {
    "motif": ["none", "none fanfare porcelain index canopy whisper stereo odeon koi departures aperture bonbon extra_life cutout louver form_club thread sidecar proof lowlight bookmark selvedge mist terrazzo reserve cove sprint cobalt halftone fringe satsuma monument matcha signal_box postcard deep_sea lilac_press speedway rosewater nocturne ink_wash"],
    "motif_color": ["auto", "auto-color"],
    "motif_secondary_color": ["auto", "auto-color"],
    "motif_surface_color": ["auto", "auto-color"],
    "motif_motion": ["auto", "auto still normal"],
    "motif_navigation": ["default", "default look radial paged"],
}
MOTIF_KEYS = tuple(MOTIFS)
NAV_LAYOUTS = ("look", "radial", "paged")


def uses_card_effects(style):
    return bool(EFFECTS.keys() & style.keys()) or style.get("button_style") in PRO_BUTTONS


def uses_motifs(style):
    return any(
        key in style and style[key] != MOTIFS[key][0]
        for key in MOTIFS
    )


DETAILS = {
    "pattern": ["none", "none dots grid diagonal rings custom"],
    "pattern_tile": ["auto", "mask"],
    "pattern_spacing": ["normal", "fine normal wide"],
    "pattern_mode": ["repeat", "repeat single"],
    "pattern_scale": [100, [40, 600, 10]],
    "pattern_x": [-1, [-1, 100, 1]],
    "pattern_y": [-1, [-1, 100, 1]],
    "pattern_color": ["auto", "auto-color"],
    "pattern_opacity": [15, [5, 35, 5]],
    "stripe": ["none", "none left right top bottom"],
    "stripe_color": ["auto", "auto-color"],
    "stripe_width": ["normal", "fine normal bold double"],
}


def valid_detail(key, value):
    """Validate TV and Home Assistant settings. Studio uses six-digit colors."""
    _, rule = EFFECTS[key] if key in EFFECTS else MOTIFS[key] if key in MOTIFS else DETAILS[key]
    if isinstance(rule, list):
        lo, hi, step = rule
        return type(value) is int and lo <= value <= hi and (value - lo) % step == 0
    if not isinstance(value, str):
        return False
    if rule == "mask":
        return value == "auto" or bool(
            re.fullmatch(r"pt1:[0-9a-f]{288}", value) and not re.fullmatch(r"pt1:([05af])\1+", value)
        )
    if rule == "auto-color":
        return value == "auto" or bool(re.fullmatch(r"#[0-9a-fA-F]{6}(?:[0-9a-fA-F]{2})?", value))
    return value in rule.split()


def valid_named_font(value):
    """Studio and Quick Controls keep the complete font key within 64 characters."""
    return isinstance(value, str) and len(value) <= 64 and bool(re.fullmatch(
        r"(?:system:[a-z0-9][a-z0-9-]{0,55}|google:[A-Za-z0-9][A-Za-z0-9 ]{0,56}(?::[1-9]00)?)", value
    ))


def valid_typography(key, value):
    _, rule = TYPOGRAPHY[key]
    if isinstance(rule, list):
        lo, hi, step = rule
        return type(value) is int and lo <= value <= hi and (value - lo) % step == 0
    return isinstance(value, str) and (
        value in rule.split() or key.endswith("_font") and valid_named_font(value)
    )


PADDING = "compact normal roomy"
RADIUS = "none small medium large pill"
BORDER = "none thin medium thick"
SHADOW = "none soft strong"
MOTION = (
    "none fade slide_auto slide_left slide_right slide_top slide_bottom "
    "slide_auto_fade slide_left_fade slide_right_fade slide_top_fade slide_bottom_fade "
    "grow shrink grow_fade shrink_fade"
)
# Each entry is a default plus an enum, a color, a width, or [min, max, step].
GROUPS = {
    "Layout": {
        "layout": ["card", "card text strip pill edge_glow"],
        "placement": ["top_right", "top_left top top_right left center right bottom_left bottom bottom_right fullscreen"],
        "size": ["medium", "small medium large full"],
        "width": ["auto", "width"],
        "padding": ["normal", PADDING],
        "edge_margin": [3, [0, 10, 1]],
        "corner": ["small", RADIUS],
        "image_position": ["bottom", "bottom left right"],
        "progress_bar": ["none", "none bottom"],
    },
    "Colors & frame": {
        "background": ["#000000", "color"],
        "opacity": [90, [0, 100, 5]],
        "border": ["none", BORDER],
        "border_color": ["#FFFFFF", "color"],
        "shadow": ["none", SHADOW],
        "accent_style": ["bar", "bar badge dot underline none"],
        "glow": ["none", "none accent border"],
        "backdrop_color": ["#000000", "color"],
        "backdrop_opacity": [0, [0, 60, 5]],
        "blur": ["none", SHADOW],
        "surface": ["flat", "flat tinted gradient sweep radial"],
        "gradient_stops": ["auto", "stops"],
        **DETAILS,
        **EFFECTS,
        **MOTIFS,
        "frame_accent": ["none", "none brackets"],
        "edge_glow": ["none", "none top edges frame"],
    },
    "Type & icon": {
        "text_size": ["medium", "small medium large xlarge"],
        "title_color": ["#FFFFFF", "color"],
        "text_color": ["#FFFFFF", "color"],
        "title_weight": ["bold", "bold normal"],
        "font": ["sans", FONT],
        "font_weight": ["normal", WEIGHT],
        **TYPOGRAPHY,
        "text_align": ["start", "start center"],
        "max_lines": [0, [0, 10, 1]],
        "label": ["none", "none category"],
        "icon": ["info", "none info bell door camera alarm warning home media megaphone person package tv timer check"],
        "icon_color": ["auto", "auto-color"],
    },
    "Buttons": {
        "button_shape": ["rounded", "square rounded pill"],
        "button_spacing": ["normal", PADDING],
        "button_style": ["solid", BUTTONS + " " + " ".join(PRO_BUTTONS)],
        "button_background": ["#303A46", "color"],
        "button_text_color": ["#DCE3EA", "color"],
        "button_focus_background": ["#526579", "color"],
        "button_focus_text_color": ["#F3F6F8", "color"],
        "button_border": ["none", BORDER],
        "button_border_color": ["auto", "auto-color"],
        "button_focus_border_color": ["auto", "auto-color"],
        "focus_ring": ["normal", "normal strong large"],
    },
    "Cameras": {
        "camera_header": ["bar", "bar overlay brief none"],
        "live_badge": ["show", "show dot dot_live hide"],
        "live_badge_color": ["auto", "auto-color"],
        "camera_buttons": ["always", "always on_focus floating"],
        "camera_icon_buttons": ["bottom_end", "bottom_end bottom_start top_end bar"],
        "camera_icon_opacity": [65, [0, 100, 1]],
        "wall_labels": ["show", "show top hide"],
        "media_fit": ["fit", "fit crop"],
    },
    "Chips & focus": {
        "chip_shape": ["auto", "auto pill rounded rectangle circle"],
        "chip_size": ["medium", "small medium large"],
        "chip_padding": ["normal", PADDING],
        "chip_gap": ["normal", PADDING],
        "chip_focus_background": ["#283B4A", "color"],
        "chip_focus_text_color": ["#F3F8FF", "color"],
        "chip_focus_border_color": ["#C7EAFF", "color"],
    },
    "Tooltip": {
        "chip_tooltip_font": ["sans", FONT],
        "chip_tooltip_font_weight": ["normal", WEIGHT],
        "chip_tooltip_size": ["small", "small medium large"],
        "chip_tooltip_text_color": ["#EBEBEB", "color"],
        "chip_tooltip_background": ["#27292C", "color"],
        "chip_tooltip_opacity": [95, [0, 100, 5]],
        "chip_tooltip_corner": ["small", RADIUS],
        "chip_tooltip_border": ["none", BORDER],
        "chip_tooltip_border_color": ["#667078", "color"],
        "chip_tooltip_padding": ["normal", PADDING],
        "chip_tooltip_shadow": ["soft", SHADOW],
    },
    "Motion": {
        "animation": ["slide", "slide fade none"],
        "transition_in": ["slide_auto", MOTION],
        "transition_out": ["fade", MOTION],
        "attention_animation": ["none", "none pulse double_pulse glow nudge"],
        "transition_expand": ["morph", "morph morph_fade fade none"],
        "transition_minimize": ["morph", "morph morph_fade fade none"],
        "transition_stream": ["slide", "slide fade none"],
        "text_animation": ["none", "none ticker"],
        "ticker_speed": ["normal", "slow normal fast"],
    },
}
VISUAL = {key: spec for group in GROUPS.values() for key, spec in group.items()}
HUD_KEYS = (
    "icon_color text_color background opacity border border_color chip_shape chip_size chip_padding "
    "transition_in transition_out font font_weight blur surface gradient_stops focus_ring"
).split() + list(DETAILS) + list(MOTIFS) + list(CHIP_TYPOGRAPHY) + [k for k in VISUAL if k.startswith(("chip_focus_", "chip_tooltip_"))]
HUD = {
    "position": ["bottom_right", "top_left top top_right bottom_left bottom bottom_right"],
    "layout": ["row", "row column grid look radial paged"],
    "appearance": ["square", "square tile icon chip compact quick_control"],
    "dock": ["scrim", "scrim none panel"],
    "on_color": ["#FFB74D", "color"],
    "dock_color": ["#101B29", "color"],
    "dock_opacity": [90, [0, 100, 5]],
    "transition": ["auto", "auto slide fade none"],
    "grid_rows": ["staggered", "staggered even"],
    "show_clock": [False, "boolean"],
    "auto_close": ["unchanged", "unchanged 0 15 30 60 120 300"],
    "meter_style": ["bar", "bar ticks segmented"],
    "meter_color": ["#80C9FF", "color"],
}
TILES = {
    "surface": ["inherit", "inherit flat tinted gradient sweep radial"],
    "gradient_stops": ["inherit", "tile-stops"],
    "pattern_tile": ["inherit", "tile-mask"],
    **{k: ["inherit", "inherit " + DETAILS[k][1]]
       for k in ("pattern", "pattern_spacing", "pattern_mode", "stripe", "stripe_width")},
    **{k: DETAILS[k] for k in ("pattern_x", "pattern_y", "pattern_scale")},
    "variant": ["inherit", "inherit square tile icon chip compact quick_control"],
    "tile_size": ["auto", "auto compact medium tall"],
    "icon": ["inherit", "inherit info bell door camera alarm warning home media megaphone person package tv timer check"],
    "icon_on": ["inherit", "inherit info bell door camera alarm warning home media megaphone person package tv timer check"],
    "icon_off": ["inherit", "inherit info bell door camera alarm warning home media megaphone person package tv timer check"],
    "icon_animation": ["none", "none spin pulse"],
    "color": ["auto", "auto-color"],
    "on_color": ["auto", "auto-color"],
    "meter_style": ["inherit", "inherit bar ticks segmented"],
    "meter_color": ["auto", "auto-color"],
    "show_room_temp": [False, "boolean"],
    "picture": ["none", "none entity"],
    "picture_fit": ["icon", "icon background"],
    "picture_shape": ["auto", "auto circle rounded square"],
    "graph": ["off", "off 1h 6h 24h 7d"],
    "chip_padding": ["inherit", "inherit compact normal roomy"],
    "chip_size": ["inherit", "inherit small medium large"],
    "chip_shape": ["inherit", "inherit auto pill rounded rectangle circle"],
    "text_color": ["auto", "auto-color"],
    "background": ["auto", "auto-color"],
}
if __name__ == "__main__":
    from pathlib import Path

    target = Path(__file__).resolve().parents[2] / "pro-worker/public/editor-fields.mjs"
    source = "// Generated by custom_components/herald/editor_fields.py\n"
    for name, data in (("groups", GROUPS), ("typographyKeys", list(TYPOGRAPHY)), ("detailKeys", list(DETAILS)), ("effectKeys", list(EFFECTS)), ("motifKeys", list(MOTIFS)), ("proButtons", PRO_BUTTONS), ("hudKeys", HUD_KEYS), ("panel", HUD), ("tiles", TILES)):
        source += "export const " + name + " = " + json.dumps(data) + ";\n"
    target.write_text(source)

    # Mirror the same licensed offline catalog used by the TV, without a remote CDN.
    import shutil

    app = target.parents[2] / "app"
    index = (app / "src/co/tbrkr/herald/MdiIndex.java").read_text()
    icons = dict(re.findall(r"([a-z0-9-]+)=([0-9A-F]+)", index))
    assert len(icons) > 7000
    target.with_name("editor-icons.mjs").write_text(
        "// From MdiIndex.java. See mdi_license.txt.\nexport default " + json.dumps(icons) + ";\n"
    )
    for asset in ("font/mdi.ttf", "raw/mdi_license.txt"):
        shutil.copyfile(app / "res" / asset, target.parent / Path(asset).name)
