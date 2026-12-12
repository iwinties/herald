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


FONT = "sans condensed serif mono light thin"
WEIGHT = "thin extralight light normal medium semibold bold extrabold black"
PADDING = "compact normal roomy"
RADIUS = "none small medium large pill"
BORDER = "none thin medium thick"
SHADOW = "none soft strong"
MOTION = (
    "none fade slide_auto slide_left slide_right slide_top slide_bottom "
    "slide_auto_fade slide_left_fade slide_right_fade slide_top_fade slide_bottom_fade "
    "grow shrink grow_fade shrink_fade"
)
# Each entry is a default plus an enum, a color, or [min, max, step].
GROUPS = {
    "Layout": {
        "layout": ["card", "card text strip pill edge_glow"],
        "placement": ["top_right", "top_left top top_right left center right bottom_left bottom bottom_right fullscreen"],
        "size": ["medium", "small medium large full"],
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
        "text_align": ["start", "start center"],
        "max_lines": [0, [0, 10, 1]],
        "label": ["none", "none category"],
        "icon": ["info", "none info bell door camera alarm warning home media megaphone person package tv timer check"],
        "icon_color": ["auto", "auto-color"],
    },
    "Buttons": {
        "button_shape": ["rounded", "square rounded pill"],
        "button_spacing": ["normal", PADDING],
        "button_style": ["solid", "solid outline underline raised"],
        "button_background": ["#303A46", "color"],
        "button_text_color": ["#DCE3EA", "color"],
        "button_focus_background": ["#526579", "color"],
        "button_focus_text_color": ["#F3F6F8", "color"],
        "focus_ring": ["normal", "normal strong large"],
    },
    "Cameras": {
        "camera_header": ["bar", "bar overlay brief none"],
        "live_badge": ["show", "show dot dot_live hide"],
        "live_badge_color": ["auto", "auto-color"],
        "camera_buttons": ["always", "always on_focus"],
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
).split() + [k for k in VISUAL if k.startswith(("chip_focus_", "chip_tooltip_"))]
HUD = {
    "position": ["bottom_right", "top_left top top_right bottom_left bottom bottom_right"],
    "layout": ["row", "row column grid"],
    "appearance": ["square", "square tile icon chip compact quick_control"],
    "dock": ["scrim", "scrim none panel"],
    "on_color": ["#FFB74D", "color"],
    "dock_color": ["#101B29", "color"],
    "dock_opacity": [90, [0, 100, 5]],
    "transition": ["auto", "auto slide fade none"],
    "show_clock": [False, "boolean"],
    "auto_close": ["unchanged", "unchanged 0 15 30 60 120 300"],
    "meter_style": ["bar", "bar ticks segmented"],
    "meter_color": ["#80C9FF", "color"],
}
TILES = {
    "surface": ["inherit", "inherit flat tinted gradient sweep radial"],
    "gradient_stops": ["inherit", "tile-stops"],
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
    for name, data in (("groups", GROUPS), ("hudKeys", HUD_KEYS), ("panel", HUD), ("tiles", TILES)):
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
