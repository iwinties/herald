"""A tile's OK runs a Herald action on its own TV; Pro ones are previews on Free (PLAN-20261224-quick-controls-more)."""

import asyncio

from fake_herald import pair, run, until


async def exercise(hass, a, b, root):
    from custom_components.herald import herald_actions as ha

    # (1) Values, overrides and their round trip.
    box_stub = type("Box", (), {"device_id": "dev1", "tv_apps": [], "entry": type("E", (), {"options": {}})()})()
    for value, service, data in (
        ("launch_app:com.example.stream", "launch_app", {"package": "com.example.stream"}),
        ("run_camera_tour:porch-tour", "run_camera_tour", {"tour_id": "porch-tour", "action": "start"}),
        ("set_viewing_mode:cinema", "set_viewing_mode", {"mode": "cinema"}),
        ("focus_monitor", "focus_monitor", {}),
        ("move_camera:" + "0a" * 16, "move_camera", {"to_device_id": "0a" * 16}),
    ):
        assert ha.parse(value) == (service, data), value
        override = ha.tap_override(box_stub, value, "Go")
        assert override == {"tap_service": f"herald.{service}", "tap_data": {**data, "device_id": ["dev1"]},
                            "tap_label": "Go"}, override
        assert ha.value_of(override) == value
    for bad in ("launch_app:", "launch_app:a b", "run_camera_tour:.bad", "set_viewing_mode:party",
                "select_quick_controls_panel:x", "focus_monitor:x", "move_camera", "move_camera:den", 42, None, "launch_app:" + "a" * 199):
        assert ha.parse(bad) is None, bad
    assert ha.value_of({"tap_service": "script.turn_on", "tap_target": "script.x"}) is None
    assert ha.value_of({"tap_service": "herald.set_hud", "tap_data": {"state": "open"}}) is None
    assert ha.is_pro("launch_app:x") and ha.is_pro("run_camera_tour:t") and ha.is_pro("move_camera:" + "0" * 32) and not ha.is_pro("focus_monitor")
    assert ha.is_pro("set_viewing_mode:cinema") and not ha.is_pro("set_viewing_mode:normal")
    print("PASS Herald action values parse, become tile overrides and read back; anything else is refused")

    # (2) What a TV offers.
    a.flags["tv_control_v1"] = True
    hass.states.async_set("light.den", "on", {"friendly_name": "Den"})
    hass.states.async_set("script.cameras", "off", {"friendly_name": "Cameras"})
    entry = await pair(hass, a)
    box = entry.runtime_data
    quick = box.quick_controls
    apps = [{"package": "com.example.stream", "label": "Stream"}, {"package": "bad package", "label": "Bad"},
            {"package": "com.example.alpha", "label": "alpha"}]
    box.tv_apps = apps
    offered = ha.choices(box)
    values = [value for value, _ in offered]
    assert not any(value.startswith("set_viewing_mode") for value in values), "this TV has no viewing modes"
    a.flags["viewing_v1"] = True
    await box.async_refresh()
    box.tv_apps = apps
    offered = ha.choices(box)
    values = [value for value, _ in offered]
    assert values[:2] == ["launch_app:com.example.alpha", "launch_app:com.example.stream"], values
    assert "set_viewing_mode:cinema" in values and values[-1] == "focus_monitor"
    pro = [label for value, label in offered if label.endswith(" (Pro)")]
    assert pro[:2] == ["Open alpha (Pro)", "Open Stream (Pro)"] and "Viewing mode: Cinema (Pro)" in pro, pro
    assert "Viewing mode: Normal" in [label for _, label in offered]
    assert ha.label_of(box, "launch_app:com.example.stream") == "Open Stream"
    # A saved app that the TV does not list now stays in the list and keeps a readable name.
    assert ha.choices(box, "launch_app:com.example.gone")[-1] == (
        "launch_app:com.example.gone", "Open com.example.gone (Pro)")
    assert ha.choices(box, "focus_monitor") == offered and ha.choices(box, "party") == offered
    assert ha.label_of(box, "launch_app:com.example.gone") == "Open com.example.gone" and ha.label_of(box, "party") is None
    print("PASS a TV offers its apps (Pro), viewing modes and the camera monitor")

    # (3) OK runs the action on this TV, in the background.
    overrides = {
        "light.den": ha.tap_override(box, "focus_monitor"),
        "script.cameras": {"tap_service": "script.turn_on", "tap_target": "script.cameras"},
    }
    tiles = ["light.den", "script.cameras"]
    hass.config_entries.async_update_entry(entry, options={**entry.options, "quick_controls": tiles,
                                                           "quick_controls_overrides": overrides})
    await hass.async_block_till_done()
    den = quick._chip_id("light.den")
    await until(lambda: quick._entities == tiles and den in a.chips)
    assert a.chips[den]["button"]["id"] == "tap" and a.chips[den]["button"]["label"] == "Focus the camera monitor"
    focused = len(a.seen("POST", "monitors/focus"))
    a.emit("chip.button", id=den, button="tap")
    await until(lambda: len(a.seen("POST", "monitors/focus")) == focused + 1)

    gate, runs = asyncio.Event(), []

    async def held(call):
        runs.append(dict(call.data))
        await gate.wait()

    hass.services.async_register("herald", "focus_monitor", held)
    a.emit("chip.button", id=den, button="tap")
    a.emit("chip.button", id=den, button="tap")
    await until(lambda: len(runs) == 2)
    assert runs[0] == {"device_id": [box.device_id]}, runs
    gate.set()
    await hass.async_block_till_done()
    print("PASS OK focuses the camera monitor on this TV and a second press runs while the first still waits")

    # (4) and (5): Free previews only what is Pro; other custom actions keep working on both tiers.
    scripts = []

    async def script_on(call):
        scripts.append(dict(call.data))

    hass.services.async_register("script", "turn_on", script_on)
    cams = quick._chip_id("script.cameras")
    a.emit("chip.button", id=cams, button="tap")
    await until(lambda: scripts == [{"entity_id": "script.cameras"}])
    overrides = {**overrides, "light.den": ha.tap_override(box, "launch_app:com.example.stream")}
    hass.config_entries.async_update_entry(entry, options={**entry.options, "quick_controls_overrides": overrides})
    await hass.async_block_till_done()
    a.flags["pro"] = False
    await box.async_refresh()
    await hass.async_block_till_done()
    den = quick._chip_id("light.den")
    await until(lambda: den in a.chips and a.chips[den].get("badge") == "Pro")
    assert "button" not in a.chips[den] and a.chips[den]["kind"] == "status", a.chips[den]
    launches = len(a.seen("POST", "tv/launch"))
    a.emit("chip.button", id=den, button="tap")
    await hass.async_block_till_done()
    await asyncio.sleep(0.3)
    assert len(a.seen("POST", "tv/launch")) == launches
    print("PASS on Free a tile that opens a TV app is a Pro preview and OK sends nothing")

    overrides = {**overrides, "light.den": ha.tap_override(box, "set_viewing_mode:night")}
    hass.config_entries.async_update_entry(entry, options={**entry.options, "quick_controls_overrides": overrides})
    await hass.async_block_till_done()
    await until(lambda: a.chips.get(den, {}).get("badge") == "Pro")
    assert not {"button", "indicator"} & a.chips[den].keys(), a.chips[den]
    overrides = {**overrides, "light.den": ha.tap_override(box, "set_viewing_mode:normal")}
    hass.config_entries.async_update_entry(entry, options={**entry.options, "quick_controls_overrides": overrides})
    await hass.async_block_till_done()
    await until(lambda: den in a.chips and (a.chips[den].get("button") or {}).get("id") == "tap")
    assert "badge" not in a.chips[den], a.chips[den]
    cams = quick._chip_id("script.cameras")
    a.emit("chip.button", id=cams, button="tap")
    await until(lambda: len(scripts) == 2)
    print("PASS on Free only the Normal viewing mode keeps OK, others are Pro previews, and a YAML custom action still runs its script")


if __name__ == "__main__":
    run(exercise)
