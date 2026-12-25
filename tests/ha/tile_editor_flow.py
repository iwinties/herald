"""Configure → Edit a tile changes one tile's overrides with a form (PLAN-20261224-quick-controls-more)."""

from fake_herald import pair, run, until

TILES = ["light.den", "lock.front", "sensor.temp", "script.cameras"]
STYLE = {"icon_color": "#112233"}


def fields(flow):
    return {str(marker): (marker, value) for marker, value in flow["data_schema"].schema.items()}


def suggested(flow):
    """What the frontend sends back when nothing is touched."""
    out = {}
    for marker in flow["data_schema"].schema:
        value = (marker.description or {}).get("suggested_value")
        if value is not None:
            out[str(marker)] = value
    return out


async def exercise(hass, a, b, root):
    from custom_components.herald.panels import COLLECTION
    from homeassistant.data_entry_flow import InvalidData

    hass.states.async_set("light.den", "on", {"friendly_name": "Den"})
    hass.states.async_set("lock.front", "locked", {"friendly_name": "Front"})
    hass.states.async_set("sensor.temp", "20", {"friendly_name": "Temperature"})
    hass.states.async_set("script.cameras", "off", {"friendly_name": "Cameras"})
    a.flags["viewing_v1"] = True
    entry = await pair(hass, a)
    box = entry.runtime_data
    quick = box.quick_controls
    manager = hass.config_entries.options

    # (1) The menu offers the editor only with tiles.
    flow = await manager.async_init(entry.entry_id)
    assert "quick_controls_tiles" not in flow["menu_options"], flow["menu_options"]
    manager.async_abort(flow["flow_id"])
    hass.config_entries.async_update_entry(entry, options={
        **entry.options, "quick_controls": list(TILES),
        "quick_controls_overrides": {"light.den": {"style": dict(STYLE)},
                                     "sensor.temp": {"tap_service": "script.turn_on",
                                                     "tap_data": {"entity_id": "script.cameras"}}},
    })
    await hass.async_block_till_done()
    await until(lambda: quick._entities == TILES)

    async def open_tile(entity_id):
        flow = await manager.async_init(entry.entry_id)
        assert flow["menu_options"].index("quick_controls_tiles") == flow["menu_options"].index("quick_controls_labels") + 1
        flow = await manager.async_configure(flow["flow_id"], {"next_step_id": "quick_controls_tiles"})
        assert flow["step_id"] == "quick_controls_tiles", flow
        options = [o["value"] for o in fields(flow)["tile"][1].config["options"]]
        assert options == TILES, options
        flow = await manager.async_configure(flow["flow_id"], {"tile": entity_id})
        assert flow["step_id"] == "quick_controls_tile", flow
        return flow

    print("PASS Edit a tile shows in the menu only when there are tiles, right after the labels")

    # (2) A few fields; the style the form does not show stays.
    flow = await open_tile("light.den")
    assert set(fields(flow)) == {"name", "icon", "icon_on", "icon_off", "color", "on_color", "tile_size",
                                 "icon_animation", "picture", "picture_fit", "picture_shape", "confirm", "step",
                                 "ok_action", "tap_label"}, set(fields(flow))
    flow = await manager.async_configure(flow["flow_id"], {
        **suggested(flow), "name": "Desk", "color": [255, 0, 0], "confirm": "always", "step": 5,
    })
    assert flow["type"] == "create_entry", flow
    assert entry.options["quick_controls_overrides"]["light.den"] == {
        "style": STYLE, "name": "Desk", "color": "#FF0000", "confirm": True, "step": 5,
    }, entry.options["quick_controls_overrides"]["light.den"]
    den = quick._chip_id("light.den")
    await until(lambda: den in a.chips and a.chips[den]["text"] == "Desk")
    print("PASS a name, a colour, confirmation and a step are saved next to the style override")

    # (3) Fields follow the kind of tile.
    flow = await open_tile("lock.front")
    assert "step" not in fields(flow) and "confirm" in fields(flow)
    manager.async_abort(flow["flow_id"])
    flow = await open_tile("sensor.temp")
    assert "confirm" not in fields(flow) and "icon_on" not in fields(flow)
    print("PASS a lock tile has no arrow step and a sensor tile no confirmation")

    # (6) A YAML custom action is kept.
    actions = [o["value"] for o in fields(flow)["ok_action"][1].config["options"]]
    assert actions == ["default", "entity", "herald", "custom"], actions
    assert suggested(flow)["ok_action"] == "custom"
    flow = await manager.async_configure(flow["flow_id"], {**suggested(flow), "name": "Temp"})
    assert flow["type"] == "create_entry", flow
    assert entry.options["quick_controls_overrides"]["sensor.temp"] == {
        "name": "Temp", "tap_service": "script.turn_on", "tap_data": {"entity_id": "script.cameras"},
    }, entry.options["quick_controls_overrides"]["sensor.temp"]
    print("PASS a custom action from YAML stays when another field changes")

    # (4) OK runs a Home Assistant action.
    scripts = []

    async def script_on(call):
        scripts.append(dict(call.data))

    hass.services.async_register("script", "turn_on", script_on)
    flow = await open_tile("lock.front")
    flow = await manager.async_configure(flow["flow_id"], {**suggested(flow), "ok_action": "entity"})
    assert flow["step_id"] == "quick_controls_tile_action", flow
    try:
        await manager.async_configure(flow["flow_id"], {"target": "lock.front"})
    except InvalidData:
        pass
    else:
        raise AssertionError("a lock was accepted as an action target")
    flow = await manager.async_configure(flow["flow_id"], {"target": "script.cameras"})
    assert flow["type"] == "create_entry", flow
    assert entry.options["quick_controls_overrides"]["lock.front"] == {
        "tap_service": "script.turn_on", "tap_target": "script.cameras",
    }, entry.options["quick_controls_overrides"]["lock.front"]
    front = quick._chip_id("lock.front")
    await until(lambda: (a.chips.get(front, {}).get("button") or {}).get("id") == "tap")
    assert a.chips[front]["button"].get("confirm") is True
    flow = await open_tile("lock.front")
    assert suggested(flow)["ok_action"] == "entity"
    flow = await manager.async_configure(flow["flow_id"], {**suggested(flow), "confirm": "never"})
    flow = await manager.async_configure(flow["flow_id"], suggested(flow))
    assert flow["type"] == "create_entry", flow
    await until(lambda: "confirm" not in (a.chips.get(front, {}).get("button") or {"confirm": 1}))
    a.emit("chip.button", id=front, button="tap")
    await until(lambda: scripts == [{"entity_id": "script.cameras"}])
    print("PASS OK on a lock tile can run a script; a lock is refused as an action target")

    # (5) OK runs a Herald action, and the form reads it back.
    flow = await open_tile("script.cameras")
    flow = await manager.async_configure(flow["flow_id"], {**suggested(flow), "ok_action": "herald"})
    assert flow["step_id"] == "quick_controls_tile_action", flow
    values = [o["value"] for o in fields(flow)["target"][1].config["options"]]
    assert "set_viewing_mode:cinema" in values and "focus_monitor" in values, values
    flow = await manager.async_configure(flow["flow_id"], {"target": "set_viewing_mode:cinema"})
    assert flow["type"] == "create_entry", flow
    assert entry.options["quick_controls_overrides"]["script.cameras"] == {
        "tap_service": "herald.set_viewing_mode", "tap_data": {"mode": "cinema", "device_id": [box.device_id]},
        "tap_label": "Viewing mode: Cinema",
    }, entry.options["quick_controls_overrides"]["script.cameras"]
    flow = await open_tile("script.cameras")
    assert suggested(flow)["ok_action"] == "herald" and suggested(flow)["tap_label"] == "Viewing mode: Cinema"
    flow = await manager.async_configure(flow["flow_id"], suggested(flow))
    assert suggested(flow) == {"target": "set_viewing_mode:cinema"}, suggested(flow)
    flow = await manager.async_configure(flow["flow_id"], {"target": "focus_monitor"})
    assert entry.options["quick_controls_overrides"]["script.cameras"]["tap_label"] == "Focus the camera monitor"
    flow = await open_tile("script.cameras")
    flow = await manager.async_configure(flow["flow_id"], {**suggested(flow), "tap_label": "Movie night"})
    flow = await manager.async_configure(flow["flow_id"], {"target": "set_viewing_mode:cinema"})
    assert entry.options["quick_controls_overrides"]["script.cameras"]["tap_label"] == "Movie night"
    print("PASS OK can run a Herald action; the form shows it again and a new action gets its own label")

    # A colour that is not one keeps the form open with everything that was typed.
    before = dict(entry.options)
    flow = await open_tile("light.den")
    flow = await manager.async_configure(flow["flow_id"], {**suggested(flow), "name": "Typed", "on_color": "blueish"})
    assert flow["type"] == "form" and flow["errors"] == {"on_color": "invalid_color"}, flow
    assert suggested(flow)["name"] == "Typed" and dict(entry.options) == before
    manager.async_abort(flow["flow_id"])

    # The color picker can't be emptied, so a saved color has its own way back to the default.
    assert "reset_color" not in fields(await open_tile("lock.front"))
    flow = await open_tile("light.den")
    flow = await manager.async_configure(flow["flow_id"], {**suggested(flow), "reset_color": True, "on_color": "Auto"})
    assert flow["type"] == "create_entry", flow
    assert "color" not in entry.options["quick_controls_overrides"]["light.den"], entry.options
    print("PASS a tile's color goes back to the default")

    # (7) An untouched form changes nothing.
    before = dict(entry.options)
    flow = await open_tile("light.den")
    flow = await manager.async_configure(flow["flow_id"], suggested(flow))
    assert flow["type"] == "create_entry" and dict(entry.options) == before, (entry.options, before)
    print("PASS saving an untouched form leaves the options equal")

    # (8) Pictures and graphs: every source, its own question, and back to none.
    saved = lambda entity_id: entry.options["quick_controls_overrides"].get(entity_id, {})  # noqa: E731
    before = dict(saved("light.den"))

    async def answer(entity_id, *steps, **values):
        flow = await open_tile(entity_id)
        flow = await manager.async_configure(flow["flow_id"], {**suggested(flow), **values})
        for step_id, reply in steps:
            assert flow["step_id"] == step_id, flow
            flow = await manager.async_configure(flow["flow_id"], reply if reply is not None else suggested(flow))
        assert flow["type"] == "create_entry", flow

    await answer("light.den", picture="entity", picture_fit="background", picture_shape="square")
    assert saved("light.den") == {**before, "picture": {"source": "entity", "fit": "background", "shape": "square"}}
    await answer("light.den", ("quick_controls_tile_camera", {"camera": "camera.door"}), picture="camera",
                 picture_fit="icon", picture_shape="auto")
    camera = {"source": "camera", "fit": "icon", "camera": "camera.door"}
    assert saved("light.den") == {**before, "picture": camera}, saved("light.den")
    await answer("light.den", ("quick_controls_tile_camera", None), name="Lamp")
    assert saved("light.den") == {**before, "name": "Lamp", "picture": camera}, saved("light.den")
    await answer("light.den", ("quick_controls_tile_camera", None),
                 ("quick_controls_tile_action", {"target": "script.cameras"}), name="Desk", ok_action="entity")
    assert saved("light.den")["tap_target"] == "script.cameras" and saved("light.den")["picture"] == camera
    flow = await open_tile("light.den")
    flow = await manager.async_configure(flow["flow_id"], {**suggested(flow), "ok_action": "default", "picture": "url"})
    assert flow["step_id"] == "quick_controls_tile_url" and suggested(flow) == {}, flow
    for bad in ("not an address", "ftp://example.com/a.png", "http://me:secret@example.com/a.png"):
        flow = await manager.async_configure(flow["flow_id"], {"url": bad})
        assert flow["type"] == "form" and flow["errors"] == {"base": "picture_url_invalid"}, flow
        assert suggested(flow) == {"url": bad}, "an error must keep what was typed"
    flow = await manager.async_configure(flow["flow_id"], {"url": "https://example.com/a.png"})
    assert saved("light.den") == {**before, "picture": {
        "source": "url", "fit": "icon", "url": "https://example.com/a.png"}}, saved("light.den")
    await answer("light.den", picture="none")
    assert saved("light.den") == before
    await answer("sensor.temp", graph="24h")
    assert saved("sensor.temp")["graph"] == "24h" and saved("sensor.temp")["name"] == "Temp"
    await answer("sensor.temp", graph="off")
    assert "graph" not in saved("sensor.temp")
    print("PASS a picture from the entity, a camera or a URL and a sensor graph are saved, changed and removed")

    # (9) The Pro mark on each choice follows the TV's license and app.
    async def labels(entity_id="sensor.temp"):
        await box.async_refresh()
        flow = await open_tile(entity_id)
        out = {key: {o["value"]: o["label"] for o in fields(flow)[key][1].config["options"]}
               for key in ("picture", "graph") if key in fields(flow)}
        manager.async_abort(flow["flow_id"])
        return out

    shown = await labels()
    assert shown["picture"] == {"none": "None", "entity": "Entity picture", "camera": "Camera snapshot",
                                "url": "Image from a URL"}, shown
    assert shown["graph"]["24h"] == "24 hours", shown
    a.flags["chip_graph_v1"] = False
    shown = await labels()
    assert shown["graph"]["1h"] == "1 hour (needs a TV app update)" and shown["picture"]["url"] == "Image from a URL"
    a.flags["pro"] = False
    shown = await labels()
    assert shown["graph"]["off"] == "Off" and shown["graph"]["7d"] == "7 days (Pro, needs a TV app update)", shown
    assert shown["picture"]["none"] == "None" and shown["picture"]["camera"] == "Camera snapshot (Pro)", shown
    await answer("light.den", picture="entity")
    await until(lambda: a.chips[den].get("badge") == "Pro")
    a.flags.update(pro=True, chip_graph_v1=True)
    await box.async_refresh()
    await answer("light.den", picture="none")
    await until(lambda: "badge" not in a.chips[den])
    print("PASS choices say when they need Pro or a TV app update, and can be tried on Free")

    # (10) A panel that changed while the form was open is not overwritten.
    flow = await open_tile("light.den")
    book = {"v": 1, "revision": 4, "active": "default", "panels": [
        {"id": "default", "name": "Everyday", "options": {"quick_controls": list(TILES)}}]}
    hass.config_entries.async_update_entry(entry, options={**entry.options, COLLECTION: book})
    await hass.async_block_till_done()
    before = dict(entry.options)
    flow = await manager.async_configure(flow["flow_id"], {**suggested(flow), "name": "Late"})
    assert flow["type"] == "form" and flow["errors"]["base"].startswith("panel_"), flow
    assert flow["step_id"] == "quick_controls_tile" and suggested(flow)["name"] == "Late"
    assert dict(entry.options) == before
    manager.async_abort(flow["flow_id"])
    print("PASS a panel change during the edit shows the panel error and keeps the options")


if __name__ == "__main__":
    run(exercise)
