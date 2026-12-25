"""Climate, media player and cover Quick Controls against real Home Assistant entities.

The entities go through Home Assistant's own services, so a tile that offers an action the
entity does not support fails here with ServiceNotSupported instead of passing on a stub.
"""

import asyncio
import os
import sys
from types import SimpleNamespace
from unittest.mock import AsyncMock, patch

from fake_herald import pair, run, until

BUTTON_KEYS = {"id", "label", "keep", "step", "step_hint", "alt", "alt_hint", "confirm", "confirm_label"}


def check_tv_limits(payload):
    """The limits ChipSpec enforces on the TV, which answers 400 for anything else."""
    units = lambda text: len(text.encode("utf-16-le")) // 2
    assert 0 < units(payload["text"]) <= 40, payload
    for key, limit in (("sublabel", 40), ("badge", 16)):
        if key in payload:
            assert payload[key].strip() and len(payload[key]) <= limit and payload[key].isprintable(), payload
    button = payload.get("button")
    if button is not None:
        assert set(button) <= BUTTON_KEYS and button["keep"] is True and len(button["label"]) <= 40, button
        assert "step_hint" not in button or button["step"] is True and len(button["step_hint"]) <= 24, button
        assert "alt_hint" not in button or button["alt"] is True and len(button["alt_hint"]) <= 24, button
    meter = payload.get("meter")
    if meter is not None:
        assert meter["min"] < meter["max"] and 0.01 <= meter["step"] <= meter["max"] - meter["min"], meter
        assert payload["indicator"] == "level", payload


def tiles():
    from custom_components.herald.quick_controls import build_chip_payload

    def tile(entity_id, state, attributes, override=None, **kw):
        kw.setdefault("appearance", "quick_control")
        kw.setdefault("allow_alt", True)
        payload = build_chip_payload(
            entity_id,
            SimpleNamespace(state=state, attributes={"friendly_name": "Tile", **attributes}),
            "bottom_right", override, **kw,
        )
        check_tv_limits(payload)
        return payload

    return tile


def climate_tiles(tile):
    us = {"current_temperature": 68, "temperature": 70, "min_temp": 45, "max_temp": 95, "target_temp_step": 1,
          "hvac_modes": ["off", "heat", "cool", "heat_cool"], "supported_features": 1 | 2 | 128 | 256}
    heat = tile("climate.a", "heat", {**us, "hvac_action": "heating"}, temperature_unit="°F")
    assert heat["badge"] == "68°" and heat["sublabel"] == "Heating" and heat["icon_animation"] == "pulse", heat
    assert heat["meter"] == {"value": 70.0, "min": 45.0, "max": 95.0, "step": 1.0, "unit": "°F", "style": "ticks"}, heat
    assert heat["button"] == {"id": "adjust", "label": "Adjust Tile temp", "keep": True, "step": True, "step_hint": "Temp",
                              "alt": True, "alt_hint": "Mode: Heat"}, heat
    idle = tile("climate.a", "heat", {**us, "hvac_action": "idle"}, temperature_unit="°F")
    assert idle["sublabel"] == "Heat · Idle" and "icon_animation" not in idle, idle
    auto = tile("climate.a", "auto", {**us, "hvac_action": "cooling"}, temperature_unit="°F")
    assert auto["sublabel"] == "Auto · Cooling", auto
    # A target without a slider (Free, or step: false) is written out beside the room temperature.
    free = tile("climate.a", "heat", us, appearance="square", allow_step=False, allow_alt=False, temperature_unit="°F")
    assert free["sublabel"] == "Heat 70° · now 68°" and "meter" not in free, free
    assert free["button"]["id"] == "toggle" and free["button"]["confirm"] is True and "alt" not in free["button"], free
    plain = tile("climate.a", "heat", us, appearance="chip", temperature_unit="°F")
    assert plain["text"] == "Tile 68→70°" and tile("climate.a", "off", us, appearance="chip")["text"] == "Tile 68°", plain

    metric = {"current_temperature": 21.54, "temperature": 21.5, "hvac_modes": ["off", "heat"], "supported_features": 385}
    c = tile("climate.a", "heat", {**metric, "min_temp": 7, "max_temp": 30, "target_temp_step": 0.5}, temperature_unit="°C")
    assert c["badge"] == "21.5°" and c["meter"]["step"] == 0.5 and c["meter"]["unit"] == "°C", c
    c = tile("climate.a", "heat", metric, temperature_unit="°C")
    assert (c["meter"]["min"], c["meter"]["max"], c["meter"]["step"]) == (7.0, 35.0, 1.0), c
    f = tile("climate.a", "heat", {**metric, "temperature": 70}, temperature_unit="°F")
    assert (f["meter"]["min"], f["meter"]["max"], f["meter"]["step"]) == (50.0, 90.0, 1.0), f
    fine = tile("climate.a", "heat", {**metric, "target_temp_step": 0.1}, temperature_unit="°C")
    assert fine["meter"]["step"] == 0.1, fine

    dual = {"current_temperature": 71, "temperature": None, "target_temp_low": 68, "target_temp_high": 74.5,
            "hvac_modes": ["off", "heat_cool", "auto"], "supported_features": 2 | 128 | 256}
    d = tile("climate.a", "heat_cool", dual, temperature_unit="°F")
    assert d["sublabel"] == "Heat/Cool · 68–74.5°" and d["badge"] == "71°" and "meter" not in d, d
    assert "step" not in d["button"] and d["button"]["alt_hint"] == "Mode: Heat/Cool" and d["button"]["confirm"] is True, d
    square = tile("climate.a", "heat_cool", {**dual, "hvac_modes": ["off", "heat_cool"]}, appearance="square")
    assert square["sublabel"] == "Auto 68–74.5° · now 71°", square

    # Modes come from the entity. One mode, `step: false` or an older TV offers no second pair of arrows.
    for kw in ({"override": {"step": False}}, {"allow_alt": False}):
        assert "alt" not in tile("climate.a", "heat", us, **kw)["button"], kw
    single = tile("climate.a", "heat", {**us, "hvac_modes": ["heat"], "supported_features": 1})
    assert "alt" not in single["button"] and single["button"]["id"] == "adjust", single
    # Nothing to switch off and no target: a heat-only valve with a schedule only reports.
    report = tile("climate.a", "auto", {"hvac_modes": ["auto"], "current_temperature": 20, "supported_features": 0})
    assert "button" not in report and report["sublabel"] == "Auto", report
    # confirm: true keeps power on the confirmed OK press.
    assert "alt" not in tile("climate.a", "off", us, {"confirm": True})["button"]
    running = tile("climate.a", "heat", us, {"confirm": True})["button"]
    assert running["alt"] is True and running["id"] == "adjust" and "confirm" not in running, running
    assert "alt" not in tile("climate.a", "heat", {**us, "hvac_modes": ["off", "heat"]}, {"confirm": True})["button"]
    off = tile("climate.a", "off", us)
    assert off["button"]["alt"] is True and "step" not in off["button"] and off["button"]["confirm"] is True, off
    browse = tile("climate.a", "heat", us, pending_mode="off")
    assert browse["sublabel"] == "Off…" and browse["button"]["alt_hint"] == "Mode: Off" and browse["state"] == "on", browse
    print("PASS climate tiles show room, target, mode and action in °F and °C, with a range for heat_cool")


def unlit_and_room_tiles(tile):
    cool = {"current_temperature": 73, "temperature": 72, "min_temp": 60, "max_temp": 85, "target_temp_step": 1,
            "hvac_modes": ["off", "cool", "fan_only"], "supported_features": 1 | 128 | 256}

    def climate(state, action=None, override=None, **kw):
        kw.setdefault("allow_unlit", True)
        return tile("climate.a", state, {**cool, **({"hvac_action": action} if action else {})}, override, **kw)

    # A thermostat that is on but not running keeps its state and slider, without the lit fill.
    for action in ("idle", "off"):
        waiting = climate("cool", action)
        assert waiting["lit"] is False and waiting["state"] == "on", waiting
        assert waiting["meter"]["value"] == 72 and waiting["button"]["step"] is True, waiting
    for action in ("cooling", "fan", "drying", None):
        assert "lit" not in climate("cool", action), action
    assert "lit" not in climate("off", "off") and climate("off", "off")["state"] == "off"
    # The owner's color belongs to a running thermostat too.
    assert climate("cool", "idle", {"on_color": "#2C5877"})["lit"] is False
    # Older TVs refuse a saved panel with an unknown field, and only Quick Controls tiles have a lit fill.
    assert "lit" not in climate("cool", "idle", allow_unlit=False)
    assert "lit" not in climate("cool", "idle", appearance="square")

    # show_room_temp: false hides the reading everywhere, not only in the badge.
    hidden = {"show_room_temp": False}
    for kw in ({}, {"appearance": "square"}, {"appearance": "square", "allow_step": False}, {"appearance": "chip"}):
        for state, action in (("cool", "cooling"), ("off", None)):
            assert "73" in str(climate(state, action, **kw)), (kw, state)
            got = climate(state, action, hidden, **kw)
            assert "badge" not in got and "73" not in str(got), got
    assert climate("cool", "idle", hidden)["sublabel"] == "Cool · Idle"
    print("PASS an idle thermostat is not lit, and show_room_temp: false hides the room temperature everywhere")


def light_tiles(tile):
    def stepped(state, attrs, override=None, **kw):
        got = tile("light.a", state, attrs, override, **kw)
        assert ("meter" in got) == ("step" in got["button"]) == (got.get("indicator") == "level"), got
        return "meter" in got

    remote = {"supported_color_modes": ["color_temp"], "brightness": None, "color_temp_kelvin": 3000}
    assert not stepped("on", remote), "a light that reports no brightness while on cannot be dimmed"
    assert stepped("off", remote), "every light reports no brightness while off"
    assert not stepped("off", remote, light_reports_brightness=False)
    assert stepped("off", remote, light_reports_brightness=True)
    assert stepped("on", {**remote, "brightness": 128}, light_reports_brightness=False)
    assert stepped("on", remote, {"step": 5}), "a step size chosen by the owner wins"
    assert "meter" not in tile("light.a", "on", {**remote, "brightness": 128}, {"step": False})
    # A light that lists brightness may report it late. One that lists only on and off never dims.
    assert stepped("on", {"supported_color_modes": ["brightness"], "brightness": None})
    assert not stepped("on", {"supported_color_modes": ["onoff"]}, {"step": 5})
    print("PASS brightness arrows appear only on lights that can dim")


def media_tiles(tile):
    full = 1 | 4 | 8 | 16 | 32 | 128 | 256 | 16384
    song = {"media_title": "So What", "media_artist": "Miles Davis", "volume_level": 0.4, "supported_features": full}
    play = tile("media_player.a", "playing", song)
    assert play["sublabel"] == "So What · Miles Davis" and play["icon"] == "mdi:play-circle" and play["tile_size"] == "tall", play
    assert play["button"] == {"id": "toggle", "label": "Pause Tile", "keep": True, "step": True, "step_hint": "Volume",
                              "alt": True, "alt_hint": "Track"}, play
    paused = tile("media_player.a", "paused", song)
    assert paused["sublabel"] == "Paused · So What · Miles Davis" and paused["button"]["label"] == "Play Tile", paused
    assert paused["icon"] == "mdi:pause-circle", paused
    muted = tile("media_player.a", "playing", {**song, "is_volume_muted": True})
    assert muted["sublabel"] == "Muted · So What · Miles Davis" and muted["icon"] == "mdi:volume-off", muted
    assert muted["meter"]["value"] == 40, muted
    both = tile("media_player.a", "paused", {**song, "is_volume_muted": True})
    assert both["sublabel"].startswith("Paused · So What") and both["icon"] == "mdi:volume-off", both
    assert tile("media_player.a", "playing", {**song, "is_volume_muted": True}, appearance="chip")["text"] == "Tile Muted"
    episode = tile("media_player.a", "playing", {"media_title": "Pilot", "media_series_title": "Show", "supported_features": full})
    assert episode["sublabel"] == "Pilot · Show", episode
    assert tile("media_player.a", "playing", {"media_title": " \n ", "supported_features": full})["sublabel"] == "Playing"

    # Untrusted metadata: long, astral, multi-line and wrong types all stay inside the TV's 40-unit line.
    for title, artist in (("T" * 300, "A" * 300), ("🎷" * 60, "🎺" * 60), ("a b\x00c\n" * 20, None), (["x"], 7), (None, "Solo")):
        for state in ("playing", "paused"):
            for mute in (False, True):
                got = tile("media_player.a", state, {"media_title": title, "media_artist": artist, "is_volume_muted": mute,
                                                     "volume_level": 0.5, "supported_features": full})
                assert len(got["sublabel"].encode("utf-16-le")) // 2 <= 40, got
    long = tile("media_player.a", "paused", {**song, "media_title": "T" * 300})
    assert long["sublabel"].startswith("Paused · TTT") and long["sublabel"].endswith("…"), long

    def buttons(state, features, **attrs):
        return tile("media_player.a", state, {"supported_features": features, **attrs}).get("button") or {}

    assert buttons("playing", 4096)["label"] == "Stop Tile" and buttons("playing", 256)["label"] == "Turn off Tile"
    assert buttons("on", 256)["label"] == "Turn off Tile" and buttons("idle", 16384 | 256)["label"] == "Play Tile"
    assert buttons("off", 128)["label"] == "Turn on Tile" and buttons("off", 4 | 32) == {}
    assert buttons("playing", 512) == {}, "a player with no supported control only reports"
    assert all(buttons(state, 0, volume_level=0.5) == {} for state in ("playing", "paused", "on", "off")), "0 supports nothing"
    silent = tile("media_player.a", "playing", {"volume_level": 0.5})["button"]  # a player that does not say
    assert silent["label"] == "Pause Tile" and silent["step_hint"] == "Volume", silent
    volume_only = buttons("playing", 1024)
    assert volume_only["id"] == "adjust" and volume_only["step_hint"] == "Volume" and "alt" not in volume_only, volume_only
    mute_only = tile("media_player.a", "on", {"supported_features": 8 | 256})
    assert mute_only["button"]["step_hint"] == "Mute" and "meter" not in mute_only and "alt" not in mute_only["button"], mute_only
    assert buttons("on", 4 | 8, volume_level=0.2)["alt_hint"] == "Mute"
    assert buttons("playing", 1 | 32)["alt_hint"] == "Next track" and buttons("playing", 1 | 16)["alt_hint"] == "Previous track"
    assert "step" not in buttons("off", full) and "alt" not in buttons("off", full)
    # An advertised feature set without volume wins over a reported level.
    assert "step" not in buttons("playing", 1 | 16384, volume_level=0.3)
    source = tile("media_player.a", "on", {"source": "PS5", "source_list": ["TV", "PS5"], "supported_features": 8 | 256 | 2048},
                  {"step": "source"})
    assert source["sublabel"] == "PS5" and source["button"]["step_hint"] == "Source" and source["button"]["alt_hint"] == "Mute", source
    assert "alt" not in tile("media_player.a", "playing", song, allow_alt=False)["button"]
    print("PASS media tiles trim metadata, mark paused and muted, and only offer supported controls")


def cover_tiles(tile):
    blind = {"device_class": "blind", "supported_features": 15}
    half = tile("cover.a", "open", {**blind, "current_position": 45})
    assert half["sublabel"] == "Open" and half["meter"]["value"] == 45 and half["tile_size"] == "tall", half
    assert half["button"] == {"id": "close", "label": "Close Tile", "keep": True, "step": True, "step_hint": "Position",
                              "alt": True, "alt_hint": "Open / close"}, half
    # Stopped on the way down, OK reverses as cover.toggle does, and the label says so.
    assert tile("cover.a", "open", {**blind, "current_position": 45}, cover_last_closing=True)["button"]["id"] == "open"
    assert tile("cover.a", "open", {**blind, "current_position": 100}, cover_last_closing=True)["button"]["id"] == "close"
    assert tile("cover.a", "closed", {**blind, "current_position": 0})["button"]["label"] == "Open Tile"
    for state in ("opening", "closing"):
        moving = tile("cover.a", state, {**blind, "current_position": 30})
        assert moving["button"]["id"] == "stop" and moving["icon_animation"] == "pulse", moving
        assert moving["sublabel"] == f"{state.title()}…" and moving["state"] == "on", moving
    assert tile("cover.a", "opening", {**blind, "supported_features": 7})["button"]["id"] == "close"
    assert tile("cover.a", "closing", {**blind, "supported_features": 7})["button"]["id"] == "open"

    # Open/close covers without a position: the arrows do both, and the state line has the reported position.
    simple = tile("cover.a", "open", {"device_class": "shutter", "supported_features": 11, "current_position": 60})
    assert simple["sublabel"] == "Open · 60%" and simple["button"]["step_hint"] == "Open / close" and "meter" not in simple, simple
    assert "step" not in tile("cover.a", "open", {"device_class": "shutter", "supported_features": 2})["button"]
    assert "button" not in tile("cover.a", "closed", {"device_class": "shutter", "supported_features": 2})
    assert tile("cover.a", "closed", {"device_class": "shade", "supported_features": 4})["button"]["id"] == "open"
    assert "button" not in tile("cover.a", "closed", {"device_class": "shade", "supported_features": 0})
    assert tile("cover.a", "closed", {"device_class": "shade"})["button"]["id"] == "open", "a cover that does not say"

    for device_class in ("garage", "gate"):
        door = {"device_class": device_class, "supported_features": 15, "current_position": 0}
        for state, action in (("closed", "open"), ("open", "close")):
            guarded = tile("cover.a", state, door)
            assert guarded["button"]["id"] == action and guarded["button"]["confirm"] is True, guarded
            assert "step" not in guarded["button"] and "alt" not in guarded["button"] and "meter" not in guarded, guarded
        # Stop is immediate, even when the tile asks for confirmation explicitly.
        for override in (None, {"confirm": True}):
            stop = tile("cover.a", "closing", {**door, "current_position": 45}, override)
            assert stop["button"] == {"id": "stop", "label": "Stop Tile", "keep": True}, stop
            assert stop["sublabel"] == "Closing… 45%", stop
        opted_out = tile("cover.a", "closed", door, {"confirm": False})
        assert "confirm" not in opted_out["button"] and opted_out["button"]["step"] is True, opted_out
    confirmed = tile("cover.a", "closed", blind, {"confirm": True})
    assert confirmed["button"]["confirm"] is True and "step" not in confirmed["button"], confirmed
    custom = tile("cover.a", "opening", {"device_class": "garage", "supported_features": 15}, {"tap_service": "script.door"})
    assert custom["button"]["id"] == "tap" and custom["button"]["confirm"] is True, custom

    icons = {
        "garage": ("mdi:garage-open", "mdi:garage"), "gate": ("mdi:gate-open", "mdi:gate"),
        "blind": ("mdi:blinds-open", "mdi:blinds"), "shade": ("mdi:roller-shade", "mdi:roller-shade-closed"),
        "curtain": ("mdi:curtains", "mdi:curtains-closed"), "shutter": ("mdi:window-shutter-open", "mdi:window-shutter"),
        "door": ("mdi:door-open", "mdi:door-closed"), "window": ("mdi:window-open", "mdi:window-closed"),
        "awning": ("mdi:awning-outline", "mdi:awning"), "damper": ("mdi:valve-open", "mdi:valve-closed"),
    }
    from homeassistant.components.cover import CoverDeviceClass

    assert {str(c.value) for c in CoverDeviceClass} <= set(icons), "a new cover class needs its own icons"
    with open("/fixture/app/src/co/tbrkr/herald/MdiIndex.java", encoding="utf-8") as index:
        glyphs = index.read()
    for device_class, (opened, closed) in icons.items():
        assert tile("cover.a", "open", {"device_class": device_class})["icon"] == opened
        assert tile("cover.a", "closed", {"device_class": device_class})["icon"] == closed
        for icon in (opened, closed):
            assert f"{icon[4:]}=F" in glyphs, f"the TV has no {icon}"
    assert "mdi:volume-off"[4:] + "=F" in glyphs
    assert tile("cover.a", "closed", {}, appearance="chip")["text"] == "Tile · Closed"
    assert tile("cover.a", "open", {"current_position": 45}, appearance="chip")["text"] == "Tile 45%"
    print("PASS cover tiles show state, position and device-class icons, and offer open, close or an immediate stop")


async def closed_hud(hass, tv):
    """Nobody sees a tile while the HUD is closed: a busy one is sent less often, and is current when the HUD opens."""
    from custom_components.herald import quick_controls as qc

    entry = await pair(hass, tv)
    box, controls = entry.runtime_data, entry.runtime_data.quick_controls
    power, water, hall = "sensor.power", "sensor.water", "climate.guest"
    modes = {"hvac_modes": ["off", "heat", "cool"], "supported_features": 1, "temperature": 20, "current_temperature": 19}

    def change(entity_id, value):
        hass.states.async_set(entity_id, str(value), modes if entity_id == hall else {"unit_of_measurement": "W"})

    def sent(entity_id):
        return [body["sublabel"] for body in tv.seen("PUT", f"chips/{qc.chip_id_for(entity_id)}")]

    async def shows(entity_id, value):
        await until(lambda: tv.chips.get(qc.chip_id_for(entity_id), {}).get("sublabel") == value)

    change(power, 1)
    change(water, 1)
    change(hall, "heat")
    hass.config_entries.async_update_entry(entry, options={
        "quick_controls": [power, water, hall], "quick_controls_appearance": "quick_control"})
    await shows(hall, "Heat")
    await controls.async_wait_idle()
    assert box.data["hud_open"] is False

    # An interval no test waits for: whatever arrives was sent for another reason.
    with patch.object(qc, "_CLOSED_PUSH_SEC", 300, create=True):
        tv.calls.clear()
        change(power, 2)
        await shows(power, "2 W")  # the first change goes out at once
        for value in (3, 4, 5):
            change(power, value)
            await asyncio.sleep(0.05)
        change(water, 2)
        await shows(water, "2 W")  # and so does another tile's
        assert sent(power) == ["2 W"], sent(power)
        tv.flags["hud_open"] = True
        tv.emit("hud", open=True)
        await shows(power, "5 W")
        assert sent(power) == ["2 W", "5 W"] and sent(water) == ["2 W"], tv.calls
        for value in (6, 7):
            change(power, value)
            await shows(power, f"{value} W")
        # A status read that left the TV before the HUD opened says closed. The event is newer.
        box.async_set_updated_data({**box.data, "hud_open": False})
        for value in (8, 9):
            change(power, value)
            await shows(power, f"{value} W")
        # A TV that doesn't report its HUD gets every change.
        tv.flags.pop("hud_open")
        await box.async_refresh()
        for value in (10, 11):
            change(power, value)
            await shows(power, f"{value} W")

        # A thermostat that passes through a mode while its tile waits still turns back on in that mode.
        tv.flags["hud_open"] = False
        tv.emit("hud", open=False)
        await until(lambda: (box.data or {}).get("hud_open") is False)
        change(hall, "off")
        await shows(hall, "Off")
        for mode in ("cool", "off"):
            change(hall, mode)
            await asyncio.sleep(0.05)
        with patch.object(controls, "_call_service", AsyncMock(return_value=True)) as call:
            await controls.async_handle_chip_button({"id": qc.chip_id_for(hall), "button": "toggle"})
        assert call.await_args.args == ("climate", "set_hvac_mode", {"entity_id": hall, "hvac_mode": "cool"}), call.await_args
        # Removing the tile drops what it still had to send.
        change(water, 3)
        change(water, 4)
        hass.config_entries.async_update_entry(entry, options={**entry.options, "quick_controls": [power, hall]})
        await until(lambda: qc.chip_id_for(water) not in tv.chips)

    # Without the HUD the newest state still arrives, and nothing is sent for a removed tile or after unloading.
    with patch.object(qc, "_CLOSED_PUSH_SEC", 0.2, create=True):
        for value in (12, 13, 14):
            change(power, value)
        await shows(power, "14 W")
        assert qc.chip_id_for(water) not in tv.chips
        change(power, 15)
        change(power, 16)
        assert await hass.config_entries.async_unload(entry.entry_id)
        tv.calls.clear()
        await asyncio.sleep(0.4)
        assert not sent(power), tv.calls
    print("PASS a closed HUD gets a busy tile's newest state per interval, and an open or unknown HUD gets every change")


async def exercise(hass, a, b, root):
    from homeassistant.components.climate import ClimateEntity, ClimateEntityFeature, HVACMode
    from homeassistant.components.cover import CoverEntity, CoverEntityFeature
    from homeassistant.components.media_player import MediaPlayerEntity, MediaPlayerEntityFeature, MediaPlayerState
    from homeassistant.setup import async_setup_component
    from homeassistant.util.unit_system import METRIC_SYSTEM, US_CUSTOMARY_SYSTEM
    from custom_components.herald import quick_controls as qc

    tile = tiles()
    climate_tiles(tile)
    unlit_and_room_tiles(tile)
    light_tiles(tile)
    media_tiles(tile)
    cover_tiles(tile)

    hass.config.units = US_CUSTOMARY_SYSTEM
    calls = []

    class Thermostat(ClimateEntity):
        _attr_should_poll = False
        _attr_name = "Hall"
        _attr_temperature_unit = "°F"
        _attr_hvac_modes = [HVACMode.OFF, HVACMode.HEAT, HVACMode.COOL, HVACMode.HEAT_COOL]
        _attr_hvac_mode = HVACMode.HEAT
        _attr_current_temperature = 68
        _attr_target_temperature = 70
        _attr_target_temperature_low = None
        _attr_target_temperature_high = None
        _attr_target_temperature_step = 1
        _attr_min_temp = 60
        _attr_max_temp = 72
        _attr_supported_features = (ClimateEntityFeature.TARGET_TEMPERATURE | ClimateEntityFeature.TARGET_TEMPERATURE_RANGE
                                    | ClimateEntityFeature.TURN_ON | ClimateEntityFeature.TURN_OFF)
        fail = silent = False

        async def async_set_temperature(self, **kw):
            calls.append(("temperature", kw.get("temperature")))
            self._attr_target_temperature = kw.get("temperature")
            self.async_write_ha_state()

        async def async_set_hvac_mode(self, hvac_mode):
            calls.append(("mode", str(hvac_mode.value)))
            if self.fail:
                raise RuntimeError("offline")
            if not self.silent:
                self._attr_hvac_mode = hvac_mode
                self.async_write_ha_state()

    class Speaker(MediaPlayerEntity):
        _attr_should_poll = False
        _attr_name = "Den"
        _attr_state = MediaPlayerState.PLAYING
        _attr_volume_level = 0.4
        _attr_is_volume_muted = False
        _attr_media_title = "So What"
        _attr_media_artist = "Miles Davis"
        F = MediaPlayerEntityFeature
        _attr_supported_features = (F.PLAY | F.PAUSE | F.NEXT_TRACK | F.PREVIOUS_TRACK | F.VOLUME_SET | F.VOLUME_MUTE)

        def _set(self, name, **attrs):
            calls.append(name)
            for key, value in attrs.items():
                setattr(self, f"_attr_{key}", value)
            self.async_write_ha_state()

        async def async_media_play(self):
            self._set("play", state=MediaPlayerState.PLAYING)

        async def async_media_pause(self):
            self._set("pause", state=MediaPlayerState.PAUSED)

        async def async_media_next_track(self):
            self._set("next", media_title="Blue in Green")

        async def async_media_previous_track(self):
            self._set("previous", media_title="So What")

        async def async_set_volume_level(self, volume):
            self._set(("volume", round(volume, 2)), volume_level=volume)

        async def async_mute_volume(self, mute):
            self._set(("mute", mute), is_volume_muted=mute)

    class Door(CoverEntity):
        _attr_should_poll = False
        _attr_is_closed = True
        _attr_is_opening = _attr_is_closing = False
        F = CoverEntityFeature

        def __init__(self, name, device_class, features, position=None):
            self._attr_name = name
            self._attr_device_class = device_class
            self._attr_supported_features = features
            self._attr_current_cover_position = position
            self.hold = None

        def move(self, name, **attrs):
            calls.append((self._attr_name, name))
            for key, value in {"is_opening": False, "is_closing": False, **attrs}.items():
                setattr(self, f"_attr_{key}", value)
            self.async_write_ha_state()

        async def async_open_cover(self, **kw):
            self.move("open", is_opening=True, is_closed=False)
            if self.hold is not None:
                await self.hold.wait()

        async def async_close_cover(self, **kw):
            self.move("close", is_closing=True, is_closed=False)

        async def async_stop_cover(self, **kw):
            self.move("stop", is_closed=False)

        async def async_set_cover_position(self, **kw):
            self.move(("position", kw["position"]), is_closed=kw["position"] == 0, current_cover_position=kw["position"])

    for domain in ("climate", "cover", "media_player"):
        assert await async_setup_component(hass, domain, {})
    parts = hass.data["entity_components"]
    thermostat, speaker = Thermostat(), Speaker()
    simple = Door.F.OPEN | Door.F.CLOSE | Door.F.STOP
    garage = Door("Garage", "garage", simple)
    blind = Door("Blind", "blind", simple | Door.F.SET_POSITION, 0)
    shutter = Door("Shutter", "shutter", simple)
    await parts["climate"].async_add_entities([thermostat])
    await parts["media_player"].async_add_entities([speaker])
    await parts["cover"].async_add_entities([garage, blind, shutter])

    entry = await pair(hass, a)
    box = entry.runtime_data
    controls = box.quick_controls
    entities = ["climate.hall", "media_player.den", "cover.garage", "cover.blind", "cover.shutter"]
    options = {"quick_controls": entities, "quick_controls_appearance": "quick_control", "quick_controls_layout": "grid"}
    hass.config_entries.async_update_entry(entry, options=options)
    await until(lambda: all(qc.chip_id_for(e) in a.chips for e in entities))
    chip = lambda entity_id: a.chips[qc.chip_id_for(entity_id)]
    press = lambda entity_id, button: controls.async_handle_chip_button({"id": qc.chip_id_for(entity_id), "button": button})
    for entity_id in entities:
        check_tv_limits(chip(entity_id))
        assert "alt" in chip(entity_id)["button"] or entity_id in ("cover.garage", "cover.shutter"), chip(entity_id)

    # --- Climate: whole steps clamped to the thermostat's own range.
    assert chip("climate.hall")["meter"]["unit"] == "°F" and chip("climate.hall")["badge"] == "68°", chip("climate.hall")
    for _ in range(5):
        a.emit("chip.button", id="qc_climate_hall", button="step_up")
    await until(lambda: ("temperature", 72) in calls)
    await asyncio.sleep(0.4)
    assert calls[0] == ("temperature", 71) and all(v <= 72 for _, v in calls) and len(calls) <= 3, calls
    sent = len(calls)
    assert await press("climate.hall", "step_up") is True
    await asyncio.sleep(0.4)
    assert len(calls) == sent, f"a press at the limit must not call the thermostat again: {calls}"
    controls._cancel_pending_steps()
    thermostat._attr_target_temperature = 55  # an away target below the range the arrows may use
    thermostat.async_write_ha_state()
    await until(lambda: chip("climate.hall")["meter"]["value"] == 55)
    await press("climate.hall", "step_down")
    await asyncio.sleep(0.1)
    assert len(calls) == sent, "stepping down from below the range must never raise the target"
    await press("climate.hall", "step_up")
    await until(lambda: calls[-1] == ("temperature", 60))
    print("PASS thermostat steps stay inside min_temp and max_temp and stop calling at the limit")

    # --- Climate: browsing shows each mode at once and sends only the one that stays.
    calls.clear()
    with_settle = qc._MODE_SETTLE_SEC
    qc._MODE_SETTLE_SEC = 0.3
    try:
        assert await press("climate.hall", "alt_up") is True
        assert chip("climate.hall")["sublabel"] == "Cool…" and chip("climate.hall")["button"]["alt_hint"] == "Mode: Cool"
        await press("climate.hall", "alt_down")
        assert chip("climate.hall")["sublabel"] == "Heat" and not controls._mode_pending, "back on the running mode"
        await press("climate.hall", "alt_down")
        assert chip("climate.hall")["sublabel"] == "Off…", chip("climate.hall")
        await press("climate.hall", "alt_down")
        assert chip("climate.hall")["button"]["alt_hint"] == "Mode: Auto", chip("climate.hall")
        await press("climate.hall", "alt_down")
        assert not calls, f"passing Off must not reach the equipment: {calls}"
        await until(lambda: calls == [("mode", "cool")])
        await until(lambda: chip("climate.hall")["sublabel"] == "Cool" and not controls._mode_pending)
        # Off is one of the modes, and a thermostat can start in a chosen mode from there.
        await press("climate.hall", "alt_down")
        await press("climate.hall", "alt_down")
        await until(lambda: calls[-1] == ("mode", "off"))
        await until(lambda: chip("climate.hall")["state"] == "off" and chip("climate.hall")["sublabel"] == "Off")
        assert chip("climate.hall")["button"]["id"] == "toggle" and chip("climate.hall")["button"]["alt"] is True
        assert await press("climate.hall", "step_up") is False
        await press("climate.hall", "alt_up")
        await until(lambda: calls[-1] == ("mode", "heat"))
        await until(lambda: chip("climate.hall")["button"]["id"] == "adjust")
        # A thermostat that refuses the mode goes back to showing what it really runs.
        thermostat.fail = True
        await press("climate.hall", "alt_up")
        await until(lambda: calls[-1] == ("mode", "cool") and chip("climate.hall")["sublabel"] == "Heat")
        thermostat.fail = False
        # One that answers late keeps the picked mode on the tile, then gives up.
        thermostat.silent, report = True, qc._MODE_REPORT_SEC
        qc._MODE_REPORT_SEC = 0.5
        await press("climate.hall", "alt_up")
        await asyncio.sleep(0.45)
        assert chip("climate.hall")["sublabel"] == "Cool…" and controls._mode_pending["climate.hall"]["sent"] is True
        await until(lambda: chip("climate.hall")["sublabel"] == "Heat")
        thermostat.silent, qc._MODE_REPORT_SEC = False, report
        # OK on the off tile, after its confirmation, resumes the last mode.
        calls.clear()
        await hass.services.async_call("climate", "turn_off", {"entity_id": "climate.hall"}, blocking=True)
        await until(lambda: chip("climate.hall")["state"] == "off")
        assert chip("climate.hall")["button"]["confirm"] is True
        assert await press("climate.hall", "toggle") is True and calls[-1] == ("mode", "heat"), calls
        # Unloading or reconfiguring drops a mode that was only being browsed.
        calls.clear()
        await until(lambda: chip("climate.hall")["state"] == "on")
        await press("climate.hall", "alt_up")
        await controls.async_reload()
        await asyncio.sleep(0.4)
        assert not calls and not controls._mode_pending, calls
        # Another controller turning the thermostat off drops a browsed mode at once.
        await press("climate.hall", "alt_up")
        assert controls._mode_pending
        thermostat._attr_hvac_mode = HVACMode.OFF
        thermostat.async_write_ha_state()
        await until(lambda: not controls._mode_pending)
        await asyncio.sleep(0.4)
        assert not calls, f"a mode browsed before someone else turned it off must not be sent: {calls}"
        thermostat._attr_hvac_mode = HVACMode.HEAT
        thermostat.async_write_ha_state()
        await until(lambda: chip("climate.hall")["sublabel"] == "Heat")
        # Herald Pro and the thermostat's own modes are checked again right before sending.
        await press("climate.hall", "alt_up")
        a.flags["pro"] = False
        box.data = {**box.data, "pro": False}
        await asyncio.sleep(0.4)
        assert not calls and not controls._mode_pending, calls
        a.flags["pro"] = True
        box.data = {**box.data, "pro": True}
        await press("climate.hall", "alt_up")
        thermostat._attr_hvac_modes = [HVACMode.OFF, HVACMode.HEAT, HVACMode.HEAT_COOL]
        thermostat.async_write_ha_state()
        await asyncio.sleep(0.4)
        assert not calls and not controls._mode_pending, f"Cool is gone from the thermostat: {calls}"
        thermostat._attr_hvac_modes = [HVACMode.OFF, HVACMode.HEAT, HVACMode.COOL, HVACMode.HEAT_COOL]
        thermostat.async_write_ha_state()
        # A mode this panel already sent can still arrive while the next one is browsed. That keeps the new pick.
        thermostat.silent = True
        await press("climate.hall", "alt_up")
        await until(lambda: calls == [("mode", "cool")])
        await press("climate.hall", "alt_up")
        thermostat.silent = False
        thermostat._attr_hvac_mode = HVACMode.COOL
        thermostat.async_write_ha_state()
        await until(lambda: calls[-1] == ("mode", "heat_cool"))
        await until(lambda: not controls._mode_pending)
        # Heat, Cool sent, Off browsed, Cool arrives, then another controller restores Heat. Off is never sent.
        qc._MODE_SETTLE_SEC = 1.0  # room for the steps below inside one settle period
        thermostat._attr_hvac_mode = HVACMode.HEAT
        thermostat.async_write_ha_state()
        await until(lambda: chip("climate.hall")["sublabel"] == "Heat" and not controls._mode_pending)
        calls.clear()
        thermostat.silent = True
        await press("climate.hall", "alt_up")
        await until(lambda: calls == [("mode", "cool")])
        await press("climate.hall", "alt_down")
        await press("climate.hall", "alt_down")
        picked = controls._mode_pending["climate.hall"]
        assert picked["mode"] == "off" and picked["sent"] is False, picked
        thermostat.silent = False
        thermostat._attr_hvac_mode = HVACMode.COOL
        thermostat.async_write_ha_state()
        await asyncio.sleep(0.05)
        assert controls._mode_pending.get("climate.hall") is picked, "Cool was sent from this panel, so Off stays picked"
        thermostat._attr_hvac_mode = HVACMode.HEAT
        thermostat.async_write_ha_state()
        await until(lambda: not controls._mode_pending)
        await asyncio.sleep(qc._MODE_SETTLE_SEC + 0.3)
        assert calls == [("mode", "cool")], f"Off must not follow a Heat restored by another controller: {calls}"
        await until(lambda: chip("climate.hall")["sublabel"] == "Heat")
    finally:
        qc._MODE_SETTLE_SEC = with_settle
    print("PASS thermostat mode arrows preview each mode, send only the final pick and recover from a refusal")
    print("PASS a browsed mode is dropped when the thermostat, its modes or Herald Pro change before it is sent")

    # --- Climate: a heat_cool range is shown, not stepped, and OK switches it off and on.
    thermostat._attr_hvac_mode = HVACMode.HEAT_COOL
    thermostat._attr_target_temperature = None
    thermostat._attr_target_temperature_low, thermostat._attr_target_temperature_high = 66, 72
    thermostat.async_write_ha_state()
    await until(lambda: chip("climate.hall")["sublabel"] == "Auto · 66–72°")
    assert "step" not in chip("climate.hall")["button"] and "meter" not in chip("climate.hall"), chip("climate.hall")
    calls.clear()
    assert await press("climate.hall", "step_up") is False and not calls
    # Without TURN_OFF the same press uses the Off mode, as Home Assistant requires.
    thermostat._attr_supported_features = ClimateEntityFeature.TARGET_TEMPERATURE | ClimateEntityFeature.TARGET_TEMPERATURE_RANGE
    thermostat.async_write_ha_state()
    assert await press("climate.hall", "toggle") is True and calls == [("mode", "off")], calls
    assert await press("climate.hall", "toggle") is True and calls[-1] == ("mode", "heat_cool"), calls
    print("PASS heat_cool thermostats show the range, refuse steps and keep confirmed power")

    # --- Climate in Celsius: Home Assistant converts the attributes; halves stay halves.
    hass.config.units = METRIC_SYSTEM
    thermostat._attr_temperature_unit = "°C"
    thermostat._attr_hvac_mode = HVACMode.HEAT
    thermostat._attr_target_temperature_low = thermostat._attr_target_temperature_high = None
    thermostat._attr_target_temperature, thermostat._attr_current_temperature = 21.5, 20.5
    thermostat._attr_target_temperature_step, thermostat._attr_min_temp, thermostat._attr_max_temp = 0.5, 7, 22
    thermostat.async_write_ha_state()
    await until(lambda: chip("climate.hall").get("meter", {}).get("unit") == "°C")
    assert chip("climate.hall")["badge"] == "20.5°" and chip("climate.hall")["meter"]["step"] == 0.5, chip("climate.hall")
    calls.clear()
    await press("climate.hall", "step_down")
    await until(lambda: calls == [("temperature", 21)])
    hass.config.units = US_CUSTOMARY_SYSTEM
    print("PASS Celsius thermostats step and display half degrees")

    # --- Media player.
    calls.clear()
    assert chip("media_player.den")["sublabel"] == "So What · Miles Davis", chip("media_player.den")
    await press("media_player.den", "toggle")
    await until(lambda: chip("media_player.den")["sublabel"].startswith("Paused · "))
    await press("media_player.den", "toggle")
    assert calls == ["pause", "play"], calls
    await press("media_player.den", "alt_up")
    await until(lambda: chip("media_player.den")["sublabel"] == "Blue in Green · Miles Davis")
    await press("media_player.den", "alt_down")
    await until(lambda: calls[-1] == "previous")
    await press("media_player.den", "step_up")
    await until(lambda: calls[-1] == ("volume", 0.45))
    speaker._set("muted elsewhere", is_volume_muted=True)
    await until(lambda: chip("media_player.den")["sublabel"].startswith("Muted · "))
    await asyncio.sleep(0.3)
    controls._cancel_pending_steps()
    calls.clear()
    await press("media_player.den", "step_up")
    await until(lambda: ("mute", False) in calls and ("volume", 0.5) in calls)
    await until(lambda: chip("media_player.den")["meter"]["value"] == 50 and "Muted" not in chip("media_player.den")["sublabel"])
    # Only Pause: Home Assistant refuses media_play_pause, so the tile falls back to media_pause.
    speaker._attr_supported_features = Speaker.F.PAUSE | Speaker.F.VOLUME_MUTE
    speaker._set("limited")
    await until(lambda: chip("media_player.den")["button"].get("step_hint") == "Mute")
    calls.clear()
    assert await press("media_player.den", "toggle") is True and calls == ["pause"], calls
    assert await press("media_player.den", "alt_down") is True  # no tracks, so this axis mutes
    await until(lambda: calls[-1] == ("mute", True))
    await until(lambda: chip("media_player.den")["icon"] == "mdi:volume-off")
    await press("media_player.den", "step_down")
    await asyncio.sleep(0.05)
    assert calls.count(("mute", True)) == 1, "muting a muted player again does nothing"
    await press("media_player.den", "step_up")
    await until(lambda: calls[-1] == ("mute", False))
    # Nothing supported: stale presses are refused without a service call.
    speaker._attr_supported_features = Speaker.F.PLAY_MEDIA
    speaker._set("bare")
    await until(lambda: "button" not in chip("media_player.den"))
    calls.clear()
    for button in ("toggle", "step_up", "step_down", "alt_up", "alt_down"):
        assert await press("media_player.den", button) is False, button
    assert not calls, calls
    print("PASS media player presses run real services, gated by supported_features")

    # --- Covers.
    calls.clear()
    assert chip("cover.garage")["button"] == {"id": "open", "label": "Open Garage", "keep": True, "confirm": True}, chip("cover.garage")
    for button in ("close", "stop", "step_up", "alt_up"):
        assert await press("cover.garage", button) is False, button
    assert not calls, f"a stale or unguarded press moved the garage door: {calls}"
    # A slow open must not hold back Stop.
    garage.hold = asyncio.Event()
    a.emit("chip.button", id="qc_cover_garage", button="open")
    await until(lambda: chip("cover.garage")["button"]["id"] == "stop")
    assert "confirm" not in chip("cover.garage")["button"] and chip("cover.garage")["sublabel"] == "Opening…"
    a.emit("chip.button", id="qc_cover_garage", button="open")  # the earlier press again: already moving
    a.emit("chip.button", id="qc_cover_garage", button="stop")
    await until(lambda: ("Garage", "stop") in calls)
    garage.hold.set()
    assert calls == [("Garage", "open"), ("Garage", "stop")], calls
    await until(lambda: chip("cover.garage")["button"]["id"] == "close")
    assert chip("cover.garage")["button"]["confirm"] is True and chip("cover.garage")["sublabel"] == "Open"
    await press("cover.garage", "close")
    await until(lambda: chip("cover.garage")["sublabel"] == "Closing…")
    await press("cover.garage", "stop")
    await until(lambda: chip("cover.garage")["button"]["id"] == "open")  # stopped while closing, so OK reverses

    calls.clear()
    assert chip("cover.blind")["sublabel"] == "Closed" and chip("cover.blind")["meter"]["value"] == 0, chip("cover.blind")
    await press("cover.blind", "step_up")
    await until(lambda: calls == [("Blind", ("position", 10))])
    await until(lambda: chip("cover.blind")["meter"]["value"] == 10)
    await press("cover.blind", "alt_up")
    await until(lambda: calls[-1] == ("Blind", "open"))
    await until(lambda: chip("cover.blind")["button"]["id"] == "stop")
    await press("cover.blind", "alt_down")
    await until(lambda: calls[-1] == ("Blind", "close"))
    await press("cover.shutter", "step_up")
    await until(lambda: calls[-1] == ("Shutter", "open"))
    await press("cover.shutter", "step_down")
    await until(lambda: calls[-1] == ("Shutter", "close"))
    print("PASS covers open, close and stop through Home Assistant, and a garage door never moves without its own press")

    # --- An idle thermostat is sent unlit to TVs that support it.
    from homeassistant.components.climate import HVACAction

    thermostat._attr_hvac_action = HVACAction.IDLE
    thermostat.async_write_ha_state()
    await until(lambda: chip("climate.hall").get("lit") is False)
    a.flags["chip_lit_v1"] = False
    await box.async_refresh()
    await controls.async_sync_all(force=True)
    assert "lit" not in chip("climate.hall") and chip("climate.hall")["state"] == "on", chip("climate.hall")
    a.flags["chip_lit_v1"] = True
    await box.async_refresh()
    await controls.async_sync_all(force=True)
    assert chip("climate.hall")["lit"] is False
    thermostat._attr_hvac_action = None
    thermostat.async_write_ha_state()
    await until(lambda: "lit" not in chip("climate.hall"))

    # --- A light that never reports a brightness loses its arrows once it has been on, also while off.
    remote = {"supported_color_modes": ["color_temp"], "brightness": None}
    hass.states.async_set("light.sconces", "off", remote)
    saved = dict(entry.options)
    hass.config_entries.async_update_entry(entry, options={**saved, "quick_controls": [*entities, "light.sconces", "camera.porch"]})
    await until(lambda: qc.chip_id_for("light.sconces") in a.chips and qc.chip_id_for("camera.porch") in a.chips)
    assert chip("light.sconces")["button"]["step"] is True
    hass.states.async_set("light.sconces", "on", remote)
    await until(lambda: "step" not in chip("light.sconces")["button"])
    assert await press("light.sconces", "step_up") is False and "light.sconces" not in controls._step_pending
    hass.states.async_set("light.sconces", "off", remote)
    await until(lambda: chip("light.sconces")["state"] == "off")
    assert "step" not in chip("light.sconces")["button"] and "meter" not in chip("light.sconces"), chip("light.sconces")
    print("PASS idle thermostats and lights without brightness reach the TV with honest tiles")

    # --- A camera tile opens in the owner's Look and for the owner's time.
    hass.states.async_set("camera.porch", "idle", {})
    await until(lambda: chip("camera.porch").get("button", {}).get("id") == "show")

    async def opened(override, pro=True):
        reply = (True, {box.device_id: {"ok": True, "state": "showing"}})
        controls._overrides = {**controls._overrides, "camera.porch": qc.normalize_overrides({"camera.porch": override}).get("camera.porch", {})}
        with patch.object(controls, "_call_service_response", AsyncMock(return_value=reply)) as show, \
             patch.object(controls, "_qc_camera_showing", AsyncMock(return_value=False)), \
             patch.object(controls, "_is_pro", return_value=pro):
            assert await press("camera.porch", "show") is True
        assert show.await_args.args[:2] == ("herald", "show_monitor")
        return show.await_args.args[2]

    plain = await opened({})
    assert plain["look"] == "viewport" and "style" not in plain, plain
    # The tile's own Look stays on the tile.
    assert (await opened({"look": "ember"}))["look"] == "viewport"
    chosen = await opened({"camera_look": "ember", "camera_close_after": 120})
    assert chosen["look"] == "ember" and chosen["style"] == {"sticky_cap": 120}, chosen
    assert (await opened({"camera_look": "glass"}, pro=False))["look"] == "glass"
    assert (await opened({"camera_look": "ember"}, pro=False))["look"] == "viewport", "a Pro Look must not stop the camera on Free"
    for bad in (59, 86401, 90.5, -1, "120", True, None):
        assert "style" not in await opened({"camera_close_after": bad}), bad
    assert "style" not in await opened({"camera_close_after": 0})
    assert not qc.find_unknown_override_keys({"camera.porch": {"camera_look": "ember", "camera_close_after": 60}})

    # A Look that was deleted on the TV falls back once. An unreachable TV gets no second try.
    for showing, tried in ((False, ["my-look", "viewport"]), (None, ["my-look"])):
        looks = []

        async def monitor(_domain, _service, data):
            looks.append(data["look"])
            return data["look"] == "viewport", {box.device_id: {"ok": True, "state": "showing"}}

        controls._open_camera = controls._open_camera_state = None
        controls._overrides = {**controls._overrides, "camera.porch": {"camera_look": "my-look"}}
        with patch.object(controls, "_call_service_response", monitor), \
             patch.object(controls, "_qc_camera_showing", AsyncMock(return_value=showing)):
            assert await press("camera.porch", "show") is (showing is False)
        assert looks == tried, looks
    controls._open_camera = controls._open_camera_state = None
    hass.config_entries.async_update_entry(entry, options=saved)
    await until(lambda: qc.chip_id_for("camera.porch") not in a.chips)
    print("PASS camera tiles open in the chosen Look and close after the chosen time")

    # --- Older TVs and Free keep working without the second pair of arrows.
    speaker._attr_supported_features = Speaker.F.PLAY | Speaker.F.PAUSE | Speaker.F.NEXT_TRACK | Speaker.F.VOLUME_SET
    speaker._set("full")
    await until(lambda: chip("media_player.den").get("button", {}).get("alt") is True)
    a.flags["chip_alt_v1"] = False
    await box.async_refresh()
    await controls.async_sync_all(force=True)
    for entity_id in entities:
        assert not {"alt", "alt_hint"} & set(chip(entity_id).get("button") or {}), chip(entity_id)
    assert chip("media_player.den")["button"]["step"] is True, chip("media_player.den")
    a.flags["chip_alt_v1"] = True
    saved_chips = set(a.chips)
    saved_options = dict(entry.options)
    initial_flags = dict(a.flags)
    for kind, count in (("current", 2), ("existing", 3)):
        a.flags.update(a.policy(kind))
        await box.async_refresh()
        await controls.async_reload()
        assert controls._entities == entities[:count]
        assert entry.options == saved_options and set(a.chips) == saved_chips
        assert await press(entities[count], "open") is False
        assert controls._retained_chips == {qc.chip_id_for(e) for e in entities[count:]}
    a.flags["allowances_v1"] = {}
    await box.async_refresh()
    await controls.async_reload()
    assert not await press(entities[0], "toggle")
    assert set(a.chips) == saved_chips and dict(entry.options) == saved_options
    a.flags.update(a.policy(license="pro"))
    await box.async_refresh()
    await controls.async_reload()
    assert controls._entities == entities and not controls._retained_chips
    print("PASS mixed Free baselines, disabled hidden actions and reversible panel downgrade survive failed refresh")
    a.flags.clear()
    a.flags.update(initial_flags, pro=False)
    await box.async_refresh()
    await controls.async_reload()
    for entity_id in entities[:3]:
        assert not {"alt", "alt_hint", "step", "step_hint"} & set(chip(entity_id).get("button") or {}), chip(entity_id)
        check_tv_limits(chip(entity_id))
    calls.clear()
    for button in ("alt_up", "step_up"):
        assert await press("climate.hall", button) is False and await press("media_player.den", button) is False
    assert not calls, calls
    print("PASS older TVs and Free TVs never receive the second pair of arrows")

    await closed_hud(hass, b)


if __name__ == "__main__":
    run(exercise)
    sys.stdout.flush()
    sys.stderr.flush()
    # CPython 3.14 segfaults in GC at interpreter shutdown after the HA fixtures stop.
    os._exit(0)
