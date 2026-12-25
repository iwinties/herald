"""A remote key gesture runs the Quick Controls tile or Home Assistant action it is bound to (PLAN-20261224-remote-key-actions)."""

import asyncio
import sys
import time

from fake_herald import pair, run, until

TILES = ["light.den", "lock.front", "sensor.temp"]
RED = {"id": "red", "name": "Red", "key_code": 183, "device": None, "device_name": None,
       "press": "event", "hold": "event", "double": "none", "keep_normal": False}
TILE_DEN = {"type": "tile", "entity_id": "light.den"}
CAMERAS = {"type": "action", "entity_id": "script.cameras"}


async def exercise(hass, a, b, root):
    from custom_components.herald import remote_actions

    hass.states.async_set("light.den", "on", {"friendly_name": "Den", "brightness": 128,
                                              "supported_color_modes": ["brightness"], "color_mode": "brightness"})
    hass.states.async_set("lock.front", "locked", {"friendly_name": "Front"})
    hass.states.async_set("script.cameras", "off", {"friendly_name": "Cameras"})
    hass.states.async_set("sensor.temp", "20", {"friendly_name": "Temperature", "unit_of_measurement": "°C"})
    entry = await pair(hass, a)
    box = entry.runtime_data
    qc = box.quick_controls
    hass.config_entries.async_update_entry(entry, options={**entry.options, "quick_controls": list(TILES)})
    await hass.async_block_till_done()
    await until(lambda: qc._entities == TILES)

    calls = []

    async def called(call):
        calls.append((call.domain, call.service, dict(call.data)))

    for domain, service in (("homeassistant", "toggle"), ("lock", "lock"), ("lock", "unlock"), ("script", "turn_on")):
        hass.services.async_register(domain, service, called)

    a.flags["remote_keys_v1"] = True
    a.remote_keys = [dict(RED)]
    await box.async_refresh()
    await until(lambda: box.remote_keys_ready and box.remote_keys and len(box.remote_keys["keys"]) == 1)
    await until(lambda: hass.states.get("event.east_red") is not None)

    async def bind(press=None, hold=None, double=None):
        binding = {"key_code": 183, "device": None}
        for slot, target in (("press", press), ("hold", hold), ("double", double)):
            if target:
                binding[slot] = target
        hass.config_entries.async_update_entry(entry, options=remote_actions.updated(entry.options, "red", binding))
        await hass.async_block_till_done()
        assert remote_actions.bindings(entry.options)["red"] == binding

    marker = [bool((box.data or {}).get("hud_open"))]

    async def settle():
        """Every event emitted earlier has been handled once this marker arrives."""
        marker[0] = not marker[0]
        a.emit("hud", open=marker[0])
        await until(lambda: bool((box.data or {}).get("hud_open")) == marker[0])
        await hass.async_block_till_done()
        await asyncio.sleep(0.3)

    def press(gesture, **fields):
        a.emit("remote.key", key="red", name="Red", gesture=gesture, **fields)

    # (1) Press runs the tile, a hold runs the action once, its end runs nothing; the event entity still fires.
    await bind(press=TILE_DEN, hold=CAMERAS)
    press("single_press")
    await until(lambda: len(calls) == 1)
    assert calls[-1] == ("homeassistant", "toggle", {"entity_id": "light.den"}), calls
    await until(lambda: hass.states.get("event.east_red").attributes.get("event_type") == "single_press")
    press("long_press_start")
    await until(lambda: len(calls) == 2)
    assert calls[-1] == ("script", "turn_on", {"entity_id": "script.cameras"}), calls
    press("long_press_end")
    await until(lambda: hass.states.get("event.east_red").attributes.get("event_type") == "long_press_end")
    await settle()
    assert len(calls) == 2, calls
    print("PASS a press runs its tile, a hold runs its action once and the event entity still fires")

    # (2) A press older than 30 seconds runs nothing.
    press("single_press", time=int(time.time() * 1000) - 31000)
    await settle()
    assert len(calls) == 2, calls
    print("PASS a stale press runs nothing")

    # (3) A press replayed after an outage runs nothing.
    await box.process_event({"seq": 10_000, "time": int(time.time() * 1000), "type": "remote.key",
                             "key": "red", "name": "Red", "gesture": "single_press"}, recovering=True)
    await settle()
    assert len(calls) == 2, calls
    print("PASS a press replayed after an outage runs nothing")

    # (4) Guest runs neither a tile nor an action.
    before_mode = (box.data or {}).get("viewing_mode")
    box.data = {**box.data, "viewing_mode": "guest"}
    press("single_press")
    press("long_press_start")
    await settle()
    assert len(calls) == 2, calls
    restored = dict(box.data)
    if before_mode is None:
        restored.pop("viewing_mode", None)
    else:
        restored["viewing_mode"] = before_mode
    box.data = restored
    print("PASS Guest runs no bound tile or action")

    # (5) Another button behind the same key ID runs nothing.
    async def tv_key_code(code):
        a.remote_keys[0]["key_code"] = code
        a.remote_keys_revision += 1
        a.emit("remote_keys.changed", revision=a.remote_keys_revision)
        await until(lambda: box.remote_keys and box.remote_keys["keys"][0]["key_code"] == code)

    await tv_key_code(184)
    press("single_press")
    await settle()
    assert len(calls) == 2, calls
    await tv_key_code(183)
    press("single_press")
    await until(lambda: len(calls) == 3)
    print("PASS a binding runs only for the button it was saved for")

    # (6) A tile that asks for a second OK does nothing; the same tile runs once OK needs no confirmation.
    await bind(press={"type": "tile", "entity_id": "lock.front"})
    press("single_press")
    await settle()
    assert len(calls) == 3, calls
    hass.states.async_set("lock.front", "unlocked", {"friendly_name": "Front"})
    await hass.async_block_till_done()
    press("single_press")
    await until(lambda: len(calls) == 4)
    assert calls[-1] == ("lock", "lock", {"entity_id": "lock.front"}), calls
    print("PASS an unlock that needs a second OK does not run, locking does")

    # (7) A tile that is not on the current Quick Controls does nothing.
    await bind(press=TILE_DEN)
    hass.config_entries.async_update_entry(entry, options={**entry.options, "quick_controls": ["lock.front"]})
    await hass.async_block_till_done()
    await until(lambda: qc._entities == ["lock.front"])
    press("single_press")
    await settle()
    assert len(calls) == 4, calls
    hass.config_entries.async_update_entry(entry, options={**entry.options, "quick_controls": list(TILES)})
    await hass.async_block_till_done()
    await until(lambda: qc._entities == TILES)
    print("PASS a tile that left Quick Controls does nothing")

    # (8) Saved bindings are checked before use.
    def keys(raw):
        return remote_actions.bindings({remote_actions.OPTION: raw})

    good = {"key_code": 183, "device": None, "press": TILE_DEN}
    assert keys("red") == {} and keys(["red"]) == {}
    assert keys({"Red": good, "red": good}) == {"red": good}
    for key_code in (0, 401, True, "183"):
        assert keys({"red": {**good, "key_code": key_code}}) == {}, key_code
    assert keys({"red": {**good, "device": ""}}) == {}
    assert keys({"red": {"key_code": 183, "device": None, "press": {"type": "action", "entity_id": "lock.front"}}}) == {}
    assert keys({"red": {"key_code": 183, "device": None, "press": {**TILE_DEN, "extra": 1}}}) == {}
    assert keys({"red": {**good, "hold": {"type": "macro", "entity_id": "script.cameras"}}}) == {"red": good}
    many = {f"k{n}": dict(good) for n in range(17)}
    assert list(keys(many)) == [f"k{n}" for n in range(16)]
    only_red = {"quick_controls": ["light.den"], remote_actions.OPTION: {"red": good}}
    assert remote_actions.updated(only_red, "red", None) == {"quick_controls": ["light.den"]}
    assert remote_actions.updated({}, "red", None) == {}
    print("PASS malformed bindings are dropped and removing the last one drops the option")

    # (9) Tile choices leave out read-only tiles without a custom action.
    def choices(options):
        return [eid for eid, _label in remote_actions.tile_choices(hass, options)]

    assert choices(entry.options) == ["light.den", "lock.front"], choices(entry.options)
    assert remote_actions.tile_choices(hass, entry.options)[0] == ("light.den", "Den (light.den)")
    tapped = {**entry.options, "quick_controls_overrides": {"sensor.temp": {"tap_service": "script.turn_on"}}}
    assert choices(tapped) == TILES, choices(tapped)
    print("PASS tile choices skip sensors unless they have a custom action")

    # (10) A Herald action runs on this TV (PLAN-20261224-quick-controls-more); unknown actions are dropped.
    focus = {"type": "herald", "action": "focus_monitor"}
    await bind(press=focus)
    focused = len(a.seen("POST", "monitors/focus"))
    press("single_press")
    await until(lambda: len(a.seen("POST", "monitors/focus")) == focused + 1)
    assert keys({"red": {"key_code": 183, "device": None,
                         "press": {"type": "herald", "action": "select_quick_controls_panel:x"}}}) == {}
    assert keys({"red": {"key_code": 183, "device": None, "press": {**focus, "entity_id": "x.y"}}}) == {}
    assert remote_actions.slot_value(focus) == "focus_monitor"
    assert remote_actions.slot_target("herald", "focus_monitor") == focus
    print("PASS a key bound to a Herald action focuses the camera monitor; unknown Herald actions are dropped")


if __name__ == "__main__":
    run(exercise)
    sys.stdout.flush()
    sys.stderr.flush()
