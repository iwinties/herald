"""Vacuum, valve, timer, automation, humidifier, water heater and person tiles, Pro with Free previews (PLAN-20261224-quick-controls-more)."""

import asyncio

from fake_herald import pair, run, until

STATES = {
    "vacuum.robo": ("cleaning", {"friendly_name": "Robo", "supported_features": 4 | 16 | 8192}),
    "vacuum.dock": ("docked", {"friendly_name": "Dock", "supported_features": 8192}),
    "valve.water": ("open", {"friendly_name": "Water", "supported_features": 1 | 2 | 4 | 8, "current_position": 40}),
    "timer.tea": ("active", {"friendly_name": "Tea", "duration": "0:05:00", "remaining": "0:05:00",
                             "finishes_at": "2026-12-24T18:05:00+00:00"}),
    "automation.porch": ("on", {"friendly_name": "Porch"}),
    "humidifier.bed": ("on", {"friendly_name": "Bed", "humidity": 45, "current_humidity": 52,
                              "min_humidity": 30, "max_humidity": 80}),
    "water_heater.tank": ("eco", {"friendly_name": "Tank", "supported_features": 1 | 8, "temperature": 50,
                                  "current_temperature": 48, "min_temp": 40, "max_temp": 65,
                                  "target_temp_step": 1}),
    "water_heater.boiler": ("eco", {"friendly_name": "Boiler", "supported_features": 8}),
    "person.ann": ("home", {"friendly_name": "Ann"}),
}
SERVICES = [
    ("vacuum", "pause"), ("vacuum", "start"), ("vacuum", "return_to_base"), ("valve", "close_valve"),
    ("valve", "open_valve"), ("valve", "set_valve_position"), ("timer", "pause"), ("timer", "start"),
    ("homeassistant", "toggle"), ("humidifier", "set_humidity"), ("water_heater", "turn_off"),
    ("water_heater", "turn_on"), ("water_heater", "set_temperature"),
]


async def exercise(hass, a, b, root):
    from homeassistant.core import State

    from custom_components.herald import panels
    from custom_components.herald import quick_controls as qc

    def tile(entity_id, state, attrs):
        return qc.build_chip_payload(entity_id, State(entity_id, state, attrs), "bottom_right",
                                     appearance="quick_control", temperature_unit="°C")

    # (1) The tile each state draws.
    def check(entity_id, state, attrs, icon, sublabel, chip_state, button, **extra):
        payload = tile(entity_id, state, attrs)
        got = (payload["icon"], payload.get("sublabel"), payload.get("state"), (payload.get("button") or {}).get("id"))
        assert got == (icon, sublabel, chip_state, button), (entity_id, state, got)
        for key, value in extra.items():
            assert payload.get(key) == value, (entity_id, state, key, payload.get(key))
        return payload

    vac = {"supported_features": 4 | 16 | 8 | 8192}
    check("vacuum.robo", "cleaning", vac, "mdi:robot-vacuum", "Cleaning", "on", "toggle", icon_animation="pulse")
    assert tile("vacuum.robo", "cleaning", vac)["button"]["label"] == "Pause Robo"
    assert tile("vacuum.robo", "cleaning", {"supported_features": 16})["button"]["label"] == "Send Robo home"
    check("vacuum.robo", "docked", vac, "mdi:robot-vacuum", "Docked", "off", "toggle")
    check("vacuum.robo", "returning", vac, "mdi:robot-vacuum", "Returning", "on", "toggle")
    check("vacuum.robo", "error", vac, "mdi:robot-vacuum", "Error", "off", "toggle", color="#E57373")
    check("vacuum.robo", "docked", {"supported_features": 4}, "mdi:robot-vacuum", "Docked", "off", None)
    valve = {"supported_features": 1 | 2 | 8}
    check("valve.water", "open", valve, "mdi:valve-open", "Open", "on", "close")
    check("valve.water", "closed", valve, "mdi:valve-closed", "Closed", "off", "open")
    check("valve.water", "opening", valve, "mdi:valve", "Opening…", "on", "stop")
    check("valve.water", "closed", {"supported_features": 2}, "mdi:valve-closed", "Closed", "off", None)
    positioned = check("valve.water", "open", {"supported_features": 1 | 2 | 4, "current_position": 40},
                       "mdi:valve-open", "Open", "on", "close", indicator="level")
    assert positioned["meter"]["value"] == 40 and positioned["button"]["step"] is True
    only = check("valve.water", "closed", {"supported_features": 4, "current_position": 0},
                 "mdi:valve-closed", "Closed", "off", "open", indicator="level")
    assert only["button"]["step"] is True, "a valve that only takes a position still opens and steps"
    for entity_id, state, attrs, text in (
        ("timer.tea", "paused", {"remaining": "0:04:12"}, "Tea · Paused · 4:12 left"),
        ("vacuum.robo", "cleaning", vac, "Robo · Cleaning"),
        ("automation.porch", "off", {}, "Porch · Off"),
    ):
        chip = qc.build_chip_payload(entity_id, State(entity_id, state, attrs), "bottom_right", appearance="chip")
        assert chip["text"] == text, chip["text"]
    ends = qc._timer_end("2026-12-24T18:05:00+00:00")
    check("timer.tea", "active", {"finishes_at": "2026-12-24T18:05:00+00:00"}, "mdi:timer-sand", f"Until {ends}",
          "on", "toggle")
    check("timer.tea", "paused", {"remaining": "0:04:12"}, "mdi:timer-pause-outline", "Paused · 4:12 left",
          "on", "toggle")
    check("timer.tea", "idle", {"duration": "1:30:00"}, "mdi:timer-outline", "Idle · 1:30:00", "off", "toggle")
    check("automation.porch", "on", {}, "mdi:robot", "On", "on", "toggle")
    check("automation.porch", "off", {}, "mdi:robot-off", "Off", "off", "toggle")
    hum = check("humidifier.bed", "on", STATES["humidifier.bed"][1], "mdi:air-humidifier", "On", "on", "toggle",
                badge="52%", indicator="level")
    assert hum["meter"]["value"] == 45 and hum["meter"]["min"] == 30 and hum["meter"]["max"] == 80
    check("humidifier.bed", "off", STATES["humidifier.bed"][1], "mdi:air-humidifier-off", "Off", "off", "toggle")
    tank = check("water_heater.tank", "eco", STATES["water_heater.tank"][1], "mdi:water-boiler", "Eco", "on",
                 "adjust", badge="48°")
    assert tank["meter"]["value"] == 50 and tank["meter"]["min"] == 40
    boiler = check("water_heater.boiler", "eco", STATES["water_heater.boiler"][1], "mdi:water-boiler", "Eco", "on",
                   "toggle")
    assert boiler["button"]["confirm"] is True
    check("water_heater.boiler", "off", STATES["water_heater.boiler"][1], "mdi:water-boiler-off", "Off", "off",
          "toggle")
    check("water_heater.boiler", "eco", {}, "mdi:water-boiler", "Eco", "on", None)
    for state, icon, sublabel, chip_state in (("home", "mdi:account", "Home", "on"),
                                              ("not_home", "mdi:account-outline", "Away", "off"),
                                              ("Grandma's house", "mdi:account-outline", "Grandma's house", "off")):
        assert check("person.ann", state, {}, icon, sublabel, chip_state, None)["kind"] == "status"
    unavailable = tile("vacuum.robo", "unavailable", {})
    assert unavailable["icon"] == "mdi:robot-vacuum-off" and "button" not in unavailable
    print("PASS each new tile kind draws the icon, state line and OK of its state")

    # (2) OK on a paired Pro TV.
    for entity_id, (state, attrs) in STATES.items():
        hass.states.async_set(entity_id, state, attrs)
    calls = []

    async def called(call):
        calls.append((call.domain, call.service, dict(call.data)))

    for domain, service in SERVICES:
        hass.services.async_register(domain, service, called)
    entry = await pair(hass, a)
    box = entry.runtime_data
    quick = box.quick_controls
    tiles = list(STATES)
    hass.config_entries.async_update_entry(entry, options={
        **entry.options, "quick_controls": tiles, "quick_controls_appearance": "quick_control",
        "quick_controls_overrides": {"humidifier.bed": {"step": 5}},
    })
    await hass.async_block_till_done()
    await until(lambda: quick._entities == tiles and all(quick._chip_id(e) in a.chips for e in tiles))

    async def press(entity_id, button):
        before = len(calls)
        a.emit("chip.button", id=quick._chip_id(entity_id), button=button)
        await until(lambda: len(calls) > before)
        await hass.async_block_till_done()
        return calls[before:]

    async def press_nothing(entity_id, button):
        before = len(calls)
        a.emit("chip.button", id=quick._chip_id(entity_id), button=button)
        await hass.async_block_till_done()
        await asyncio.sleep(0.3)
        assert calls[before:] == [], calls[before:]

    assert await press("vacuum.robo", "toggle") == [("vacuum", "pause", {"entity_id": "vacuum.robo"})]
    assert await press("vacuum.dock", "toggle") == [("vacuum", "start", {"entity_id": "vacuum.dock"})]
    assert await press("valve.water", "close") == [("valve", "close_valve", {"entity_id": "valve.water"})]
    assert await press("timer.tea", "toggle") == [("timer", "pause", {"entity_id": "timer.tea"})]
    assert await press("automation.porch", "toggle") == [("homeassistant", "toggle", {"entity_id": "automation.porch"})]
    assert await press("humidifier.bed", "toggle") == [("homeassistant", "toggle", {"entity_id": "humidifier.bed"})]
    assert await press("water_heater.boiler", "toggle") == [
        ("water_heater", "turn_off", {"entity_id": "water_heater.boiler"})]
    await press_nothing("valve.water", "open")
    await press_nothing("person.ann", "toggle")
    print("PASS OK pauses a cleaning vacuum, starts a docked one, closes a valve, pauses a timer and toggles the rest")

    # (3) The arrows.
    assert await press("valve.water", "step_up") == [
        ("valve", "set_valve_position", {"entity_id": "valve.water", "position": 50})]
    assert await press("humidifier.bed", "step_up") == [
        ("humidifier", "set_humidity", {"entity_id": "humidifier.bed", "humidity": 50})]
    assert await press("water_heater.tank", "step_up") == [
        ("water_heater", "set_temperature", {"entity_id": "water_heater.tank", "temperature": 51})]
    print("PASS the arrows move a valve, a humidifier target and a water heater target")

    # (4) On Free the new kinds are previews with a Pro badge; a light keeps its OK.
    hass.states.async_set("light.den", "on", {"friendly_name": "Den"})
    hass.config_entries.async_update_entry(entry, options={**entry.options, "quick_controls": ["light.den", "vacuum.robo"]})
    await hass.async_block_till_done()
    a.flags["pro"] = False
    await box.async_refresh()
    await hass.async_block_till_done()
    robo, den = quick._chip_id("vacuum.robo"), quick._chip_id("light.den")
    await until(lambda: robo in a.chips and den in a.chips and a.chips[robo].get("badge") == "Pro")
    assert a.chips[robo]["kind"] == "status" and not {"button", "indicator"} & a.chips[robo].keys(), a.chips[robo]
    assert a.chips[den]["button"]["id"] == "toggle" and "badge" not in a.chips[den], a.chips[den]
    await press_nothing("vacuum.robo", "toggle")
    assert await press("light.den", "toggle") == [("homeassistant", "toggle", {"entity_id": "light.den"})]
    print("PASS on Free a vacuum tile shows its state with a Pro badge and OK does nothing, a light still toggles")

    # (5) Saved panels take every new kind.
    book = {"v": 1, "revision": 1, "active": "everyday", "panels": [
        {"id": "everyday", "name": "Everyday", "options": {"quick_controls": tiles}}]}
    assert panels.validate(book)["panels"][0]["options"]["quick_controls"] == tiles
    assert all(domain in qc.QUICK_CONTROL_DOMAINS
               and (domain in qc.AUTO_CLOSE_ELIGIBLE_DOMAINS) == (domain not in qc.READONLY_DOMAINS)
               for domain in qc.PRO_TILE_DOMAINS)
    print("PASS saved panels accept the new kinds, and auto-close those with an OK")

    # (6) Herald 0.12.0 refuses a saved panel with an option it doesn't know. The default rows are no reason for that.
    options = {"quick_controls": tiles, "quick_controls_layout": "grid", "quick_controls_grid_rows": "staggered"}
    assert "quick_controls_grid_rows" not in panels.collection(options)["panels"][0]["options"]
    options["quick_controls_grid_rows"] = "even"
    assert panels.collection(options)["panels"][0]["options"]["quick_controls_grid_rows"] == "even"
    print("PASS a saved panel names its grid rows only when they are not the default")


if __name__ == "__main__":
    run(exercise)
