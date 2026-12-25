"""herald.set_quick_controls: change a TV's Quick Controls panel from an automation.

The action writes the same entry options as Configure → Quick Controls, so the options
screen shows what an automation set. Only the fields in the call change.
"""

import voluptuous as vol

from . import pro
from .quick_controls import (
    ON_COLOR_PRESETS,
    VALID_APPEARANCES,
    VALID_DOCKS,
    VALID_GRID_ROWS,
    VALID_LAYOUTS,
    VALID_TRANSITIONS,
    _valid_color,
    normalize_look_id,
)

POSITIONS = ("top_left", "top", "top_right", "bottom_left", "bottom", "bottom_right")
FIELDS = {
    "appearance": vol.In(VALID_APPEARANCES),
    "position": vol.In(POSITIONS),
    "layout": vol.In(VALID_LAYOUTS),
    "dock": vol.In(VALID_DOCKS),
    "look": vol.All(str, vol.Length(max=64)),
    "title": vol.All(str, vol.Length(max=40)),
    "show_clock": bool,
    "on_color": vol.All(str, vol.Length(max=16)),
    "dock_color": vol.All(str, vol.Length(max=16)),
    "dock_opacity": vol.Any(vol.In(["auto"]), vol.All(vol.Coerce(float), vol.Range(min=0, max=100))),
    "transition": vol.In(VALID_TRANSITIONS),
    "grid_rows": vol.In(VALID_GRID_ROWS),
}
_PLAIN = ("appearance", "position", "layout", "dock", "transition", "grid_rows")
_LINE_BREAKS = (0x7F, 0x2028, 0x2029)


def merged_options(old, data, custom_looks=frozenset()):
    """Return the entry options with the call's fields applied, normalized as the options flow does."""
    if not data:
        raise ValueError("choose at least one Quick Controls setting")
    new = dict(old)
    for key in _PLAIN:
        if key in data:
            new[f"quick_controls_{key}"] = data[key]
    if "look" in data:
        raw = data["look"].strip()
        new["quick_controls_look"] = "" if raw in ("", "inherit") else (normalize_look_id(raw, custom_looks) or raw)
    if "title" in data:
        title = data["title"].strip()
        if any(ord(ch) < 32 or ord(ch) in _LINE_BREAKS for ch in title):
            raise ValueError("title must be one line of up to 40 characters")
        new["quick_controls_title"] = title
    if "show_clock" in data:
        new["quick_controls_show_clock"] = bool(data["show_clock"])
    if "on_color" in data:
        raw = data["on_color"].strip()
        if raw.lower() in ("", "auto"):
            new["quick_controls_on_color"] = "auto"
        elif raw.lower() in ON_COLOR_PRESETS:
            new["quick_controls_on_color"] = raw.lower()
        elif _valid_color(raw):
            new["quick_controls_on_color"] = _valid_color(raw)
        else:
            raise ValueError("on_color must be auto, a preset, #RRGGBB or #AARRGGBB")
    if "dock_color" in data:
        raw = data["dock_color"].strip()
        if raw.lower() in ("", "auto"):
            new["quick_controls_dock_color"] = ""
        elif _valid_color(raw):
            new["quick_controls_dock_color"] = _valid_color(raw)
        else:
            raise ValueError("dock_color must be auto, #RRGGBB or #AARRGGBB")
    if "dock_opacity" in data:
        if data["dock_opacity"] == "auto":
            new.pop("quick_controls_dock_opacity", None)
        else:
            new["quick_controls_dock_opacity"] = max(0, min(100, int(round(data["dock_opacity"] / 5.0)) * 5))
    return new


NOT_DELIVERED = (
    "the TV did not take the new Quick Controls panel. Home Assistant saved it and sends it again when the TV "
    "is back"
)


async def apply(hass, box, data):
    """Save the panel settings for one TV and wait until the TV shows them."""
    from .services import Failure, require_style_v3

    # Only a TV that reports Herald Pro: one whose status hasn't loaded yet is refused too.
    if (box.data or {}).get("pro") is not True:
        raise Failure("prepare", pro.pro_required_message(box, "Quick Controls automation"), 402)
    await require_style_v3(box, "Quick Controls")
    panel = getattr(box, "quick_controls", None)
    apply_lock = getattr(panel, "_apply_lock", None) if panel is not None else None

    async def _run():
        old = dict(box.entry.options)
        try:
            new = merged_options(old, data, getattr(box, "custom_look_ids", frozenset()))
        except ValueError as exc:
            raise Failure("prepare", str(exc)) from None
        changed = sorted(key for key in old.keys() | new.keys() if old.get(key) != new.get(key))
        manager = getattr(panel, "panels", None)
        if manager and manager.managed:
            from .panels import PanelError

            try:
                async with panel._reload_lock:
                    await manager.update_active(new)
            except PanelError as exc:
                raise Failure("request", str(exc), exc.status) from None
            return {"ok": True, "stage": "request", "status": 200, "changed": changed}
        if changed:
            started = getattr(panel, "_reload_gen", None)
            # The entry's update listener reloads the panel. It starts at once, so waiting for the
            # reload lock means the TV has the new panel when the action returns.
            hass.config_entries.async_update_entry(box.entry, options=new)
            if panel is not None:
                if panel._reload_gen == started:
                    # The listener hasn't started its reload yet: run this call's own.
                    await panel.async_reload()
                else:
                    await panel.async_wait_idle()
        elif panel is not None:
            # Wait for any in-flight reload first so overlapping identical calls observe its dirty state.
            await panel.async_wait_idle()
            if panel.has_dirty():
                # The same call after the TV missed the panel saves nothing new, but the TV still needs it.
                await panel.async_retry_dirty()
        if panel is not None and panel.has_dirty():
            failure = Failure("request", NOT_DELIVERED, 503)
            failure.reply["changed"] = changed
            raise failure
        return {"ok": True, "stage": "request", "status": 200, "changed": changed}

    if apply_lock is not None:
        async with apply_lock:
            return await _run()
    return await _run()
