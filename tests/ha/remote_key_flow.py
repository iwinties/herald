"""Configure → TV settings → Remote keys binds a gesture to a Quick Controls tile or a Home Assistant action
(PLAN-20261224-remote-key-actions)."""

import sys

from fake_herald import pair, run, until

TILES = ["light.den", "lock.front", "sensor.temp"]
TILE_DEN = {"type": "tile", "entity_id": "light.den"}
CAMERAS = {"type": "action", "entity_id": "script.cameras"}
GREEN = {"ok": True, "key_code": 186, "key_name": "Green", "device": "dev-1", "device_name": "G20"}


def fields(flow):
    return {str(marker): (marker, value) for marker, value in flow["data_schema"].schema.items()}


def default(flow, name):
    import voluptuous as vol  # after Home Assistant, which installs its validation module on import

    marker = fields(flow)[name][0]
    return None if marker.default is vol.UNDEFINED else marker.default()


async def exercise(hass, a, b, root):
    from custom_components.herald import remote_actions

    hass.states.async_set("light.den", "on", {"friendly_name": "Den"})
    hass.states.async_set("lock.front", "locked", {"friendly_name": "Front"})
    hass.states.async_set("script.cameras", "off", {"friendly_name": "Cameras"})
    hass.states.async_set("sensor.temp", "20", {"friendly_name": "Temperature"})
    a.flags["viewing_v1"] = True
    entry = await pair(hass, a)
    box = entry.runtime_data
    hass.config_entries.async_update_entry(entry, options={**entry.options, "quick_controls": list(TILES)})
    await hass.async_block_till_done()
    a.flags["remote_keys_v1"] = True
    await box.async_refresh()
    await until(lambda: box.remote_keys is not None)
    manager = hass.config_entries.options

    async def remote_keys(step):
        flow = await manager.async_init(entry.entry_id)
        for next_step in ("tv_settings", "remote_keys", step):
            flow = await manager.async_configure(flow["flow_id"], {"next_step_id": next_step})
        return flow

    async def learned():
        a.next["POST", "remote_keys/learn"] = (200, dict(GREEN))
        flow = await remote_keys("remote_keys_add")
        flow = await manager.async_configure(flow["flow_id"], {})
        assert flow["step_id"] == "remote_keys_name", flow
        return flow

    # (10) Add a key whose press runs a tile and whose hold runs a script.
    flow = await learned()
    flow = await manager.async_configure(flow["flow_id"], {
        "name": "Green", "press": "tile", "hold": "action", "double": "none",
        "keep_normal": False, "only_this_remote": False,
    })
    assert flow["type"] == "form" and flow["step_id"] == "remote_keys_actions", flow
    assert set(fields(flow)) == {"press", "hold"}, fields(flow)
    press_options = [o["value"] for o in fields(flow)["press"][1].config["options"]]
    assert press_options == ["light.den", "lock.front"], press_options
    assert not a.seen("PUT", "remote_keys")
    flow = await manager.async_configure(flow["flow_id"], {"press": "light.den", "hold": "script.cameras"})
    assert flow["type"] == "create_entry", flow
    sent = a.seen("PUT", "remote_keys")[-1]["keys"][-1]
    assert (sent["id"], sent["press"], sent["hold"], sent["double"]) == ("green", "event", "event", "none"), sent
    assert entry.options[remote_actions.OPTION] == {
        "green": {"key_code": 186, "device": None, "press": TILE_DEN, "hold": CAMERAS},
    }, entry.options[remote_actions.OPTION]
    print("PASS adding a key saves its tile and action and sends both gestures to Home Assistant")

    # (11) Editing shows the saved choices; switching the hold back to an event drops its action.
    flow = await remote_keys("remote_keys_edit")
    flow = await manager.async_configure(flow["flow_id"], {"key": "green"})
    assert flow["step_id"] == "remote_keys_edit", flow
    assert (default(flow, "press"), default(flow, "hold"), default(flow, "double")) == ("tile", "action", "none")
    flow = await manager.async_configure(flow["flow_id"], {
        "name": "Green", "press": "tile", "hold": "event", "double": "none", "keep_normal": False,
    })
    assert flow["step_id"] == "remote_keys_actions" and set(fields(flow)) == {"press"}, flow
    assert default(flow, "press") == "light.den"
    flow = await manager.async_configure(flow["flow_id"], {"press": "light.den"})
    assert flow["type"] == "create_entry", flow
    assert entry.options[remote_actions.OPTION] == {"green": {"key_code": 186, "device": None, "press": TILE_DEN}}
    assert a.seen("PUT", "remote_keys")[-1]["keys"][-1]["hold"] == "event"
    print("PASS editing shows the saved choices and drops an action the key no longer runs")

    # (12) A TV that refuses the list keeps the saved binding.
    before = dict(entry.options)
    flow = await remote_keys("remote_keys_edit")
    flow = await manager.async_configure(flow["flow_id"], {"key": "green"})
    flow = await manager.async_configure(flow["flow_id"], {
        "name": "Green", "press": "action", "hold": "none", "double": "none", "keep_normal": False,
    })
    assert flow["step_id"] == "remote_keys_actions", flow
    a.next["PUT", "remote_keys"] = (402, {"ok": False, "error": "Herald Pro required for remote key triggers"})
    flow = await manager.async_configure(flow["flow_id"], {"press": "script.cameras"})
    assert flow["type"] == "form" and flow["errors"] == {"base": "pro_required"}, flow
    assert dict(entry.options) == before
    print("PASS a refused list keeps the saved binding")

    # (13) Without Quick Controls tiles the tile choice asks for some first.
    hass.config_entries.async_update_entry(entry, options={**entry.options, "quick_controls": []})
    await hass.async_block_till_done()
    assert remote_actions.tile_choices(hass, entry.options) == []
    flow = await learned()
    flow = await manager.async_configure(flow["flow_id"], {
        "name": "Blue", "press": "tile", "hold": "none", "double": "none",
        "keep_normal": False, "only_this_remote": False,
    })
    assert flow["type"] == "form" and flow["step_id"] == "remote_keys_name", flow
    assert flow["errors"] == {"base": "no_tiles"}, flow
    hass.config_entries.async_update_entry(entry, options={**entry.options, "quick_controls": list(TILES)})
    await hass.async_block_till_done()
    print("PASS choosing a tile without Quick Controls tiles asks for some first")

    # (14) Removing the key removes its binding, and the option with the last one.
    flow = await remote_keys("remote_keys_remove")
    flow = await manager.async_configure(flow["flow_id"], {"key": "green"})
    assert flow["type"] == "create_entry", flow
    assert remote_actions.OPTION not in entry.options, entry.options
    print("PASS removing a key removes its binding")

    # (15) A key without a tile or action leaves the options alone.
    before = dict(entry.options)
    flow = await learned()
    flow = await manager.async_configure(flow["flow_id"], {
        "name": "Green", "press": "hud", "hold": "event", "double": "none",
        "keep_normal": False, "only_this_remote": False,
    })
    assert flow["type"] == "create_entry", flow
    assert dict(entry.options) == before
    assert a.seen("PUT", "remote_keys")[-1]["keys"][-1]["press"] == "hud"
    print("PASS a key without a tile or action leaves the options unchanged")

    # (16) A gesture can run a Herald action (PLAN-20261224-quick-controls-more).
    a.remote_keys = []
    a.remote_keys_revision += 1
    await box.async_refresh_remote_keys()
    flow = await learned()
    flow = await manager.async_configure(flow["flow_id"], {
        "name": "Green", "press": "herald", "hold": "none", "double": "none",
        "keep_normal": False, "only_this_remote": False,
    })
    assert flow["step_id"] == "remote_keys_actions" and set(fields(flow)) == {"press"}, flow
    values = [o["value"] for o in fields(flow)["press"][1].config["options"]]
    assert "focus_monitor" in values and "set_viewing_mode:night" in values, values
    flow = await manager.async_configure(flow["flow_id"], {"press": "focus_monitor"})
    assert flow["type"] == "create_entry", flow
    assert a.seen("PUT", "remote_keys")[-1]["keys"][-1]["press"] == "event"
    assert entry.options[remote_actions.OPTION]["green"]["press"] == {"type": "herald", "action": "focus_monitor"}
    print("PASS a key's press can run a Herald action")

    # (17) An app the TV doesn't list now stays chosen, so another gesture can be changed.
    launch = {"type": "herald", "action": "launch_app:com.example.gone"}
    hass.config_entries.async_update_entry(entry, options={**entry.options, remote_actions.OPTION: {
        "green": {"key_code": 186, "device": None, "press": launch}}})
    await hass.async_block_till_done()
    flow = await remote_keys("remote_keys_edit")
    flow = await manager.async_configure(flow["flow_id"], {"key": "green"})
    flow = await manager.async_configure(flow["flow_id"], {
        "name": "Green", "press": "herald", "hold": "action", "double": "none", "keep_normal": False,
    })
    assert default(flow, "press") == "launch_app:com.example.gone", flow
    flow = await manager.async_configure(flow["flow_id"], {"press": default(flow, "press"), "hold": "script.cameras"})
    assert flow["type"] == "create_entry", flow
    assert entry.options[remote_actions.OPTION]["green"] == {
        "key_code": 186, "device": None, "press": launch, "hold": CAMERAS}, entry.options[remote_actions.OPTION]

    # A tile that is no longer on any panel is not offered as the answer.
    hass.config_entries.async_update_entry(entry, options={**entry.options, remote_actions.OPTION: {
        "green": {"key_code": 186, "device": None, "press": {"type": "tile", "entity_id": "light.gone"}}}})
    await hass.async_block_till_done()
    flow = await remote_keys("remote_keys_edit")
    flow = await manager.async_configure(flow["flow_id"], {"key": "green"})
    flow = await manager.async_configure(flow["flow_id"], {
        "name": "Green", "press": "tile", "hold": "none", "double": "none", "keep_normal": False,
    })
    assert flow["step_id"] == "remote_keys_actions" and default(flow, "press") is None, flow
    manager.async_abort(flow["flow_id"])
    print("PASS an app the TV doesn't list stays chosen, and a removed tile is asked for again")


if __name__ == "__main__":
    run(exercise)
    sys.stdout.flush()
    sys.stderr.flush()
