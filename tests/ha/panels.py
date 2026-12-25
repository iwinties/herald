"""Two independently paired TVs with real Home Assistant entries and local HTTPS receivers."""

import asyncio
from copy import deepcopy
import json
from pathlib import Path
from uuid import uuid4

from homeassistant.core import Context
from homeassistant.exceptions import ServiceValidationError, Unauthorized

from fake_herald import action, pair, run, until


def studio_tile_media():
    """A Studio design's tile pictures and graphs become tile options, and only Pro may import them."""
    from custom_components.herald.layout_import import bind_controls, parse_design

    def design(*tiles):
        return json.dumps({"v": 1, "kind": "controls", "name": "Hall", "style": {}, "panel": {},
                           "labels": ["One", "Two"], "tiles": list(tiles)})

    entities = ["media_player.den", "sensor.porch"]
    picture = {"picture": "entity", "picture_fit": "background"}

    def bind(old, *tiles):
        options = bind_controls(parse_design(design(*tiles), True), entities, {"quick_controls_overrides": old})
        return [options["quick_controls_overrides"][entity] for entity in entities]

    den, porch = bind({}, picture, {"graph": "7d", "variant": "tile"})
    assert den == {"name": "One", "picture": {"source": "entity", "fit": "background"}}, den
    assert porch == {"name": "Two", "graph": "7d", "variant": "tile"}, porch
    den, porch = bind({}, {"picture": "entity", "picture_shape": "square"}, {})
    assert den["picture"] == {"source": "entity", "fit": "icon", "shape": "square"} and "graph" not in porch

    # Studio can't choose these two sources. An import keeps them, unless the design asks for the entity's picture.
    for source in ({"source": "camera", "camera": "camera.porch"}, {"source": "url", "url": "https://example.com/a.png"}):
        old = {entities[0]: {"picture": source}, entities[1]: {"picture": {"source": "entity"}, "graph": "1h"}}
        den, porch = bind(old, {}, {"picture": "none", "graph": "off"})
        assert den["picture"] == source and "picture" not in porch and "graph" not in porch
        assert bind(old, picture, {})[0]["picture"]["source"] == "entity"
        assert old[entities[1]] == {"picture": {"source": "entity"}, "graph": "1h"}

    for tile in (picture, {"graph": "1h"}):
        try:
            parse_design(design(tile, {}), False)
        except PermissionError:
            pass
        else:
            raise AssertionError(tile)
    for tile in ({"picture": "camera"}, {"picture_shape": "star"}, {"graph": "2h"}):
        try:
            parse_design(design(tile, {}), True)
        except ValueError:
            pass
        else:
            raise AssertionError(tile)
    # A design from before these fields, and one that spells out their defaults, stay Free.
    plain = [{"name": "One"}, {"name": "Two"}]
    for tile in ({}, {"picture": "none", "picture_fit": "icon", "picture_shape": "auto", "graph": "off"}):
        parsed = parse_design(design(tile, {}), False)
        overrides = bind_controls(parsed, entities, {})["quick_controls_overrides"]
        assert list(overrides.values()) == plain, overrides
    print("PASS Studio tile pictures and graphs import on Pro only and keep a camera or URL picture")


async def slow_action(hass, tv, entry, other_tv, other, slow, fast):
    """An action that takes its time holds up its own tile only (`other` has no saved panels)."""
    from custom_components.herald import panels, quick_controls

    camera = "camera.porch"
    hass.states.async_set(camera, "idle", {"friendly_name": "Porch"})
    box = entry.runtime_data
    qc = box.quick_controls
    p = qc.panels
    order, bus = [], []
    gate, during = asyncio.Event(), None

    async def act(call):
        entity = call.data["entity_id"]
        order.append(f"{entity} starts")
        try:
            if entity == slow:
                await (during() if during else gate.wait())
        except asyncio.CancelledError:
            order.append(f"{entity} is cut short")
            raise
        order.append(f"{entity} ends")

    hass.services.async_register("lock", "unlock", act)
    hass.services.async_register("homeassistant", "toggle", act)
    starts, ends = [f"{slow} starts"], [f"{slow} ends"]
    quick = [f"{fast} starts", f"{fast} ends"]
    detach = hass.bus.async_listen("herald_event", lambda e: bus.append(e.data["type"]))

    def press(entity, *, controls=qc, target=tv, **fields):
        if controls._panel_generation:
            fields = {"generation": controls._panel_generation, **fields}
        target.emit("chip.button", **{"id": controls._chip_id(entity),
                                      "button": "unlock" if entity == slow else "toggle", **fields})

    async def edit(operation, **fields):
        return await p.edit(operation, p.describe()["revision"], **fields)

    def idle(controls=qc):
        return not any(q._unfinished_tasks for q in controls._chip_queues.values())

    def again():
        order.clear()
        gate.clear()
        hass.states.async_set(slow, "locked", {"friendly_name": "Door"})

    # Another tile runs at once. A second press on the slow one waits, and then acts on what the tile is by then.
    hass.config_entries.async_update_entry(other, options={"quick_controls": [slow, fast]})
    await until(lambda: quick_controls.chip_id_for(fast) in other_tv.chips)
    for controls, target in ((qc, tv), (other.runtime_data.quick_controls, other_tv)):
        again()
        press(slow, controls=controls, target=target)
        await until(lambda: order == starts)
        press(slow, controls=controls, target=target)
        press(fast, controls=controls, target=target)
        await until(lambda: order == starts + quick)
        hass.states.async_set(slow, "unlocked", {"friendly_name": "Door"})
        gate.set()
        await until(lambda: idle(controls))
        assert order == starts + quick + ends, order
    print("PASS a slow action holds up only its own tile, with and without saved panels")

    # A panel change and the events behind it don't wait either. The action still finishes, before the same tile's
    # next press, and a press from the panel that left never runs.
    options = {**entry.options, "quick_controls_auto_close_domains": ["lock"]}
    hass.config_entries.async_update_entry(entry, options=options)
    await until(lambda: qc._auto_close_domains == {"lock"})
    await qc.async_wait_idle()
    await edit("duplicate", source="default", panel_id="slow", name="Slow")
    await edit("link_mode", mode="cinema", panel_id="slow")
    again()
    old = {"id": qc._chip_id(slow), "generation": qc._panel_generation}
    old_fast = {"id": qc._chip_id(fast), "generation": qc._panel_generation}
    closed = len(tv.seen("PUT", "hud"))
    press(slow)
    await until(lambda: order == starts)
    tv.flags["viewing_mode"] = "cinema"
    tv.emit("viewing.changed", mode="cinema", revision=1)
    tv.emit("card.button", id="doorbell", button="open")
    await until(lambda: "card.button" in bus)
    assert p.describe()["active"] == "slow" and order == starts, order
    press(slow, **old)
    press(fast, **old_fast)
    press(slow)
    press(fast)
    await until(lambda: order == starts + quick)
    gate.set()
    await until(lambda: len(order) == 6)
    assert order == starts + quick + ends + starts + ends, order
    await until(idle)
    assert len(tv.seen("PUT", "hud")) == closed + 1, tv.seen("PUT", "hud")
    print("PASS a panel change passes a running action, which finishes in order and leaves the new panel's HUD open")

    # A reconnect installs the same panel again: the running action survives, and a press that waited too long expires.
    again()
    press(slow)
    await until(lambda: order == starts)
    await asyncio.wait_for(p.reconnect(), timeout=5)
    press(slow)
    press(fast)
    await until(lambda: order == starts + quick)
    gate.set()
    await until(lambda: len(order) == 6)
    assert order == starts + quick + ends + starts + ends, order
    again()
    press(slow)
    await until(lambda: order == starts)
    await asyncio.wait_for(p.reconnect(), timeout=5)
    age, quick_controls._PRESS_MAX_AGE_SEC = quick_controls._PRESS_MAX_AGE_SEC, 0.3
    try:
        press(slow)
        await until(lambda: qc._chip_queues.get(qc._chip_id(slow)))
        await until(lambda: not qc._chip_queues[qc._chip_id(slow)]._unfinished_tasks)
    finally:
        quick_controls._PRESS_MAX_AGE_SEC = age
    gate.set()
    await until(lambda: order == starts + ends)
    print("PASS a reconnect doesn't cut an action short or repeat a press")

    # An action that restyles its own panel used to wait for itself.
    again()
    before = qc._panel_generation

    async def during():
        reply = await action(hass, "set_quick_controls", device_id=box.device_id, title="Unlocking")
        assert reply[box.device_id]["ok"], reply

    press(slow)
    await until(lambda: order == starts + ends)
    assert qc._panel_generation == before + 1 and qc._title == "Unlocking"
    during = None
    print("PASS a tile's action can restyle the panel it runs from")

    # A camera that opens while the panel changes shows as open on the new panel.
    await edit("link_mode", mode="cinema", panel_id="")
    hass.config_entries.async_update_entry(entry, options={**entry.options, "quick_controls": [slow, camera]})
    await until(lambda: camera in qc._entities)
    await qc.async_wait_idle()
    await edit("duplicate", source="slow", panel_id="cameras", name="Cameras")
    wire, show = box.request, qc._show_camera
    showing, opened, activating, activate = (asyncio.Event() for _ in range(4))

    async def held_show(data):
        showing.set()
        await opened.wait()
        return True, {"ok": True, "state": "showing"}

    async def held_wire(method, path, *args, **kwargs):
        if path == "panels/active":
            activating.set()
            await activate.wait()
        return await wire(method, path, *args, **kwargs)

    qc._show_camera, box.request = held_show, held_wire
    try:
        press(camera, button="show")
        await asyncio.wait_for(showing.wait(), timeout=5)
        changing = asyncio.create_task(edit("choose", panel_id="cameras"))
        await asyncio.wait_for(activating.wait(), timeout=5)
        opened.set()
        await until(lambda: qc._open_camera == camera)
        activate.set()
        await asyncio.wait_for(changing, timeout=5)
        await until(lambda: tv.chips[qc._chip_id(camera)]["sublabel"] == "Showing")
    finally:
        qc._show_camera, box.request = show, wire
    qc._open_camera = qc._open_camera_state = None
    print("PASS a camera that opens during a panel change shows as open on the new panel")

    tv.flags["viewing_mode"] = "normal"
    await box.process_event({"type": "viewing.changed", "mode": "normal", "seq": len(tv.events), "revision": 1})
    await edit("choose", panel_id="default")
    hass.config_entries.async_update_entry(
        entry, options={k: v for k, v in entry.options.items() if k != "quick_controls_auto_close_domains"})
    await until(lambda: not qc._auto_close_domains)
    await qc.async_wait_idle()
    for ident in ("slow", "cameras"):
        await edit("delete", panel_id=ident)
    await edit("link_mode", mode="cinema", panel_id="movie")
    detach()


async def unwaited_action(hass, tv, entry, lamp):
    """An action that the tile's queue doesn't wait for finishes as well, whatever happens to its panel."""
    from custom_components.herald import panels

    box = entry.runtime_data
    qc = box.quick_controls
    p = qc.panels
    cover, valve, radio, heat = "cover.blind", "valve.water", "media_player.radio", "climate.hall"
    hass.states.async_set(cover, "closed", {"supported_features": 15, "current_position": 0})
    hass.states.async_set(valve, "closed", {"supported_features": 3})
    hass.states.async_set(radio, "playing", {"supported_features": 1 | 16 | 32 | 16384})
    hass.states.async_set(heat, "heat", {"hvac_modes": ["heat", "cool"], "supported_features": 1, "temperature": 20})
    order, gate = [], asyncio.Event()

    async def act(call):
        order.append(f"{call.service} starts")
        try:
            await gate.wait()
        except asyncio.CancelledError:
            order.append(f"{call.service} is cut short")
            raise
        order.append(f"{call.service} ends")

    for service in ("cover.open_cover", "valve.open_valve", "media_player.media_next_track", "climate.set_hvac_mode"):
        hass.services.async_register(*service.split("."), act)
    saved = dict(entry.options)
    hass.config_entries.async_update_entry(entry, options={
        **saved, "quick_controls": [lamp, cover, valve, radio, heat], "quick_controls_auto_close_domains": ["cover"],
        "quick_controls_overrides": {lamp: {"tap_service": "herald.set_quick_controls",
                                            "tap_data": {"device_id": [box.device_id], "title": "By itself"}}}})
    await until(lambda: heat in qc._entities)
    await qc.async_wait_idle()

    def press(entity, button):
        tv.emit("chip.button", id=qc._chip_id(entity), button=button, generation=qc._panel_generation)

    async def edit(operation, **fields):
        return await p.edit(operation, p.describe()["revision"], **fields)

    await edit("duplicate", source=p.describe()["active"], panel_id="copy", name="Copy")
    first = p.describe()["active"]
    for change in (p.reconnect, lambda: edit("choose", panel_id="copy")):
        for entity, button, service in ((cover, "open", "open_cover"), (valve, "open", "open_valve"),
                                        (radio, "alt_up", "media_next_track"), (heat, "alt_up", "set_hvac_mode")):
            order.clear()
            gate.clear()
            closed = len(tv.seen("PUT", "hud"))
            press(entity, button)
            await until(lambda: order == [f"{service} starts"])
            await asyncio.wait_for(change(), timeout=5)
            gate.set()
            await until(lambda: len(order) == 2)
            assert order[1] == f"{service} ends", order
            if p.describe()["active"] == "copy":
                await edit("choose", panel_id=first)
                assert len(tv.seen("PUT", "hud")) == closed, "it closed the HUD of a panel it doesn't belong to"
    print("PASS a cover, valve, track or thermostat action outlives a panel change and a reconnect")

    # Herald's own action changes the panel its tile is on. It used to cancel itself halfway, and every tile stopped.
    before = qc._panel_generation
    press(lamp, "tap")
    await until(lambda: qc._panel_generation == before + 1 and qc._title == "By itself")
    await until(lambda: not p.pending)
    order.clear()
    press(valve, "open")
    await until(lambda: len(order) == 2)
    print("PASS a tile whose Herald action changes its own panel leaves the panel working")

    await edit("delete", panel_id="copy")
    hass.config_entries.async_update_entry(
        entry, options={**{k: v for k, v in entry.options.items() if k not in panels.CONTROL_KEYS},
                        **{k: v for k, v in saved.items() if k in panels.CONTROL_KEYS}})
    await until(lambda: qc._entities == saved["quick_controls"])
    await qc.async_wait_idle()


async def after_an_outage(hass, tv, entry, lamp):
    """Presses made during an outage never run. The first one after it does, however soon it comes."""
    from unittest.mock import patch

    from custom_components.herald import coordinator
    from custom_components.herald.client import ApiError

    box = entry.runtime_data
    qc, real = box.quick_controls, box.client.request
    polls, toggled, down = [], [], False

    async def request(method, path, *args, **kwargs):
        if path == "events":
            polls.append(kwargs["wait"])
            if down:
                raise ApiError(error="connection refused")
        return await real(method, path, *args, **kwargs)

    async def toggle(call):
        toggled.append(call.data["entity_id"])

    def press():
        tv.emit("chip.button", id=qc._chip_id(lamp), button="toggle", generation=qc._panel_generation)

    hass.services.async_register("homeassistant", "toggle", toggle)
    with patch.object(box.client, "request", request), patch.object(coordinator, "LOST_RETRY_S", (0.01, 0.01)):
        for missed in (0, 1):
            toggled.clear()
            down = True
            tv.emit("screen", on=True)  # ends the poll that is still open
            await until(lambda: box.health.backoff)
            for _ in range(missed):
                press()
            tried = len(polls)
            down = False
            await until(lambda: any(polls[tried:]))  # it listens for new events again
            press()
            await until(lambda: toggled)
            press()
            await until(lambda: len(toggled) > 1)
            assert len(toggled) == 2, toggled
    print("PASS the first press after an outage runs, and one made during it doesn't")


# good-test: caught a real mistake, 2026-12-24
async def exercise(hass, a, b, root):
    studio_tile_media()
    from custom_components.herald import layout_import, panels, quick_controls, studio
    from custom_components.herald.client import ApiError

    for tv in a, b:
        tv.flags.update(tv.policy(license="pro"), panels_v1=True, viewing_v1=True, viewing_mode="normal")
        tv.chips["outdoor"] = {"id": "outdoor", "text": "Weather"}
    lamp, door, absent = "light.sample", "lock.sample", "switch.missing"
    for entity in (lamp, "light.other"):
        hass.states.async_set(entity, "on", {"friendly_name": "Lamp", "brightness": 112,
                                           "supported_color_modes": ["brightness"], "color_mode": "brightness"})
    hass.states.async_set(door, "locked", {"friendly_name": "Door"})
    east, west = await pair(hass, a), await pair(hass, b)
    box = east.runtime_data
    x, y = box.device_id, west.runtime_data.device_id
    qc = box.quick_controls
    p = qc.panels
    original = {"quick_controls": [lamp, door, absent], "quick_controls_title": "Everyday",
                "quick_controls_position": "bottom_left", "quick_controls_layout": "grid",
                "quick_controls_overrides": {door: {"name": "Entry", "confirm": True}},
                "speakers": ["media_player.speaker"]}
    hass.config_entries.async_update_entry(east, options=deepcopy(original))
    await until(lambda: quick_controls.chip_id_for(door) in a.chips)
    await qc.async_wait_idle()
    assert not a.seen("PUT", "panels")
    assert p.describe()["active"] == "default"
    assert panels.item(east.options[panels.COLLECTION])["options"] == panels.controls(original)
    assert "speakers" not in repr(east.options[panels.COLLECTION])
    assert not b.seen("PUT", "panels")
    select = "select_quick_controls_panel"

    async def edit(operation, **fields):
        return await p.edit(operation, p.describe()["revision"], **fields)

    async def reject(operation, status, **fields):
        before = deepcopy(dict(east.options))
        try:
            await edit(operation, **fields)
        except panels.PanelError as exc:
            assert exc.status == status, (exc.status, status, exc.translation_key)
        else:
            raise AssertionError(operation)
        assert before == dict(east.options)

    for payload in ({"panel_id": "default"}, {"device_id": [], "panel_id": "default"},
                    {"device_id": [x, "not_loaded"], "panel_id": "default"}):
        try:
            await action(hass, select, **payload)
        except ServiceValidationError:
            continue
        raise AssertionError("implicit broadcasts must fail")
    # A failed first activation must withdraw the just-published chooser. Interrupt the
    # same transaction after publish to simulate HA shutting down before the receipt.
    a.next["PUT", "panels/active"] = (500, {"ok": False, "error": "store failed"})
    await reject("save_as", 500, panel_id="failed", name="Failed")
    assert a.panels["publisher"] == "none" and not p.pending
    assert quick_controls.chip_id_for(door) in a.chips
    wire = box.request

    async def interrupted(method, path, *args, **kwargs):
        if path == "panels/active":
            raise asyncio.CancelledError
        return await wire(method, path, *args, **kwargs)

    box.request = interrupted
    try:
        await edit("save_as", panel_id="interrupted", name="Interrupted")
    except asyncio.CancelledError:
        pass
    else:
        raise AssertionError("fault did not fire")
    assert p.pending and a.panels["publisher"] == "self" and not p.current({})
    box.request = wire
    await p.reconnect()
    assert a.panels["publisher"] == "none" and p.describe()["active"] == "default" and not p.pending
    assert quick_controls.chip_id_for(door) in a.chips
    print("PASS first activation refusal and interrupted catalog restored without losing control")
    await reject("delete", 409, panel_id="default")
    await reject("choose", 409, panel_id="default")
    await reject("save_as", 409, panel_id="default", name="Duplicate")
    await reject("save_as", 400, panel_id="bad", name="<mark>")
    await reject("save_as", 400, panel_id="bad", name="🎥" * 21)
    await reject("save_as", 400, panel_id="bad", name="https://invalid.example")
    stamp = p.describe()["revision"]
    flow = hass.config_entries.options
    menu = await flow.async_init(east.entry_id)
    async def step(previous, **data):
        return await flow.async_configure(previous["flow_id"], data)

    saved = await step(menu, next_step_id="quick_controls_panels")
    form = await step(saved, next_step_id="panels_save_as")
    result = await step(form, panel_id="movie", name="Movie")
    assert result["type"] == "menu" and "panels_choose" in result["menu_options"]
    flow.async_abort(result["flow_id"])
    assert p.describe()["active"] == "movie" and p.describe()["linked"]
    assert east.options["speakers"] == original["speakers"]
    assert list(a.chips)[0] == "outdoor" and len(a.chips) == 4
    body = a.seen("PUT", "panels/active")[-1]
    example = json.loads((Path(__file__).parents[1] / "fixtures" / "panel_ha_r1.json").read_text())
    assert a.seen("PUT", "panels")[-1] == {**example["catalog"], "revision": body["revision"] - 1}
    assert body == {**example["activation"], "revision": body["revision"]}
    assert not any(e in json.dumps(body) for e in (lamp, door, absent, "tap_service", "tap_data"))
    assert [r["order"] for r in body["chips"]] == [0, 1, 2]
    assert body["chips"][2]["sublabel"] == "Unavailable" and "button" not in body["chips"][2]
    assert body["chips"][1]["button"]["confirm"]
    assert body["display"]["chip_layouts"] == {"bottom_left": "grid"}
    assert not a.seen("PUT", "chips")
    try:
        await p.edit("rename", stamp, panel_id="movie", name="Stale")
    except panels.PanelError as exc:
        assert exc.status == 409
    else:
        raise AssertionError("stale editor")
    print("PASS copy-on-write migration, new panel, preserved unrelated options, redacted TV, unavailable binding")

    form = await step(await flow.async_init(east.entry_id), next_step_id="quick_controls_labels")
    a.next["PUT", "panels/active"] = (500, {"ok": False, "error": "store failed"})
    refused = await step(form, **{lamp: "Refused"})
    assert refused["errors"]["base"] == "panel_unavailable" and "Refused" not in repr(east.options)
    await edit("duplicate", source="default", panel_id="evening", name="Evening")
    stale = await step(refused, **{lamp: "Outdated"})
    assert stale["errors"]["base"] == "panel_conflict" and "Outdated" not in repr(east.options)
    flow.async_abort(stale["flow_id"])
    fresh = await step(await flow.async_init(east.entry_id), next_step_id="quick_controls_labels")
    assert (await step(fresh, **{lamp: "Cinema", door: "Entry"}))["type"] == "create_entry"
    assert east.options["quick_controls_overrides"][lamp]["name"] == "Cinema"
    assert panels.item(east.options[panels.COLLECTION], "default")["options"] == panels.controls(original)
    # Interrupt a switch after a new catalog is visible while a previous generation is live.
    previous_items = deepcopy(a.panels["items"])
    box.request = interrupted
    try:
        await edit("save_as", panel_id="partial", name="Unconfirmed")
    except asyncio.CancelledError:
        pass
    else:
        raise AssertionError("fault did not fire")
    box.request = wire
    assert p.pending and a.panels["items"] != previous_items
    await p.reconnect()
    assert p.linked and not p.pending and a.panels["items"] == previous_items
    assert qc._accepts(qc._chip_id(lamp)) and p.describe()["active"] == "movie"
    print("PASS real options UI activates, handles rejection and detects stale label drafts")
    await edit("rename", panel_id="evening", name="Late")
    assert a.panels["active"] == "movie" and a.panels["items"][-1]["name"] == "Late"
    await reject("delete", 409, panel_id="movie")
    await edit("delete", panel_id="evening")
    await reject("rename", 404, panel_id="evening", name="No longer present")
    for i in range(6):
        await edit("duplicate", panel_id=f"extra_{i}", source="movie", name=f"Room {i}")
    await reject("duplicate", 409, panel_id="ninth", source="default", name="Ninth")
    assert len(a.panels["items"]) == 8
    for i in range(6):
        await edit("delete", panel_id=f"extra_{i}")
    style = (await action(hass, "set_quick_controls", device_id=x, title="Movie panel", dock="panel"))[x]
    assert style["ok"], style
    assert panels.item(east.options[panels.COLLECTION], "default")["options"]["quick_controls_title"] == "Everyday"
    assert a.seen("PUT", "panels/active")[-1]["display"]["chip_dock_titles"]["bottom_left"] == "Movie panel"
    hass.config_entries.async_update_entry(east, options={**east.options, "quick_controls": ["light.other"]})
    await until(lambda: qc._entities == ["light.other"])
    await qc.async_wait_idle()
    assert panels.item(east.options[panels.COLLECTION])["options"]["quick_controls"] == ["light.other"]
    assert len(a.chips) == 2 and "outdoor" in a.chips
    print("PASS rename, duplicate, protected delete, capacity, live-only style action and options edits")

    async def choose(ident, target=x):
        return await action(hass, select, device_id=target, panel_id=ident)

    other = await hass.auth.async_create_user("Owner")
    denied = await hass.auth.async_create_user("No grants", group_ids=[])
    assert other.is_admin and not denied.is_admin
    try:
        await hass.services.async_call("herald", select, {"device_id": x, "panel_id": "default"},
                                       context=Context(user_id=denied.id), blocking=True, return_response=True)
    except Unauthorized:
        pass
    else:
        raise AssertionError("actor without TV permission")
    await reject("choose", 403, panel_id="default", actor=denied.id)
    both = await choose("default", [x, y])
    assert both[x]["ok"] and not both[y]["ok"], both
    assert a.panels["active"] == "default" and qc._entities == original["quick_controls"]
    assert not b.seen("PUT", "panels") and not b.seen("PUT", "panels/active")
    before = deepcopy(a.chips)
    a.next["PUT", "panels/active"] = (500, {"ok": False, "error": "store failed"})
    assert (await choose("movie"))[x]["status"] == 500
    assert a.chips == before, (a.chips, before)
    assert p.describe()["active"] == "default" and not p.pending, p.describe()
    a.drops.add(("PUT", "panels/active"))
    assert (await choose("movie"))[x]["ok"] and p.describe()["active"] == a.panels["active"] == "movie"
    print("PASS explicit target permissions, partial multi-TV result, refusal and confirmed readback after response loss")

    bus = []
    detach = hass.bus.async_listen("herald_event", lambda e: bus.append(e.data))
    # Observe the whole flow, including the private select request relayed by the TV.
    entity_services = []
    stop_observing = hass.bus.async_listen(
        "call_service", lambda event: entity_services.append(event.data["domain"])
        if event.data["domain"] in ("light", "switch", "lock") else None)
    other_state = deepcopy(b.panels)

    def activations():
        return len(a.seen("PUT", "panels/active"))

    before_request = activations()
    pkey = uuid4().hex
    a.panels.update(pending=True, requested="default", request_id=pkey)
    request = dict(id="default", request_id=pkey, revision=a.panels["revision"])
    a.emit("panel.requested", **request)
    await until(lambda: not p.pending and p.describe()["active"] == "default")
    assert activations() == before_request + 1
    generation = a.panels["generation"]
    await p.requested(request)
    assert a.panels["generation"] == generation and not any(pkey in repr(e) for e in bus)
    await p.requested({**request, "request_id": uuid4().hex})
    assert a.panels["generation"] == generation and activations() == before_request + 1
    await edit("link_mode", mode="cinema", panel_id="movie")
    await edit("link_mode", mode="normal", panel_id="default")

    async def change(mode):
        a.flags["viewing_mode"] = mode
        await box.process_event({"type": "viewing.changed", "mode": mode, "seq": len(a.events), "revision": 1})

    before_link = activations()
    await change("cinema")
    assert a.panels["active"] == "movie"
    await change("cinema")
    assert a.panels["generation"] == generation + 1 and activations() == before_link + 1
    assert (await choose("default"))[x]["ok"]
    # A delayed previous-mode event cannot break the manual hold.
    await p.changed_mode("normal")
    await change("cinema")
    assert p.describe()["active"] == "default" and activations() == before_link + 2
    assert a.panels["generation"] == generation + 2
    await change("normal")
    await change("cinema")
    assert p.describe()["active"] == "movie"
    await change("normal")
    assert p.describe()["active"] == "default"
    # A failed publisher read must leave the old panel active, even on a duplicate event.
    before_failure = activations()
    a.next["GET", "panels"] = (503, {"ok": False, "error": "unavailable"})
    await change("cinema")
    assert ("GET", "panels") not in a.next
    await change("cinema")
    assert not p.pending and p.describe()["active"] == a.panels["active"] == "default"
    assert activations() == before_failure
    await change("normal")
    await hass.async_block_till_done()
    stop_observing()
    assert not entity_services
    assert b.panels == other_state and not b.seen("PUT", "panels/active")
    print("PASS private select once, manual hold in Cinema, publisher outage and no entity or other TV changes")

    calls = []

    async def called(call):
        calls.append((call.domain, call.service, dict(call.data)))

    hass.services.async_register("lock", "unlock", called)
    hass.services.async_register("light", "turn_on", called)
    lock = {"id": qc._chip_id(door), "button": "unlock", "generation": qc._panel_generation}
    slider = {"id": qc._chip_id(lamp), "button": "step_up", "generation": qc._panel_generation}
    assert not await qc.async_handle_chip_button({**lock, "generation": True})
    assert not await qc.async_handle_chip_button({"id": lock["id"], "button": "unlock"})
    assert not await qc.async_handle_chip_button({**lock, "generation": 0})
    assert not calls
    assert await qc.async_handle_chip_button(lock)
    assert calls[-1][1] == "unlock"
    assert await qc.async_handle_chip_button(slider)
    assert await qc.async_handle_chip_button(slider)
    await until(lambda: len(calls) == 2)
    in_flight = asyncio.Event()
    complete = asyncio.Event()

    async def slow(method, path, *args, **kwargs):
        if path == "panels/active":
            in_flight.set()
            await complete.wait()
        return await wire(method, path, *args, **kwargs)

    box.request = slow
    changing = asyncio.create_task(edit("choose", panel_id="movie"))
    await asyncio.wait_for(in_flight.wait(), timeout=30)
    assert p.pending and p.describe()["active"] == "default" and not qc._step_pending
    assert not await qc.async_handle_chip_button(lock)
    qc.enqueue_chip_button(slider)
    assert not qc._chip_queues
    hass.states.async_set("light.other", "off", {"friendly_name": "Changed in flight"})
    await hass.async_block_till_done()
    complete.set()
    await changing
    box.request = wire
    await until(lambda: a.chips[qc._chip_id("light.other")]["text"] == "Changed in flight")
    assert not await qc.async_handle_chip_button(lock)
    assert not await qc.async_handle_chip_button(slider)
    await asyncio.sleep(0.35)
    assert len(calls) == 2 and not qc._step_pending, calls
    detach()
    print("PASS current lock dispatch, stale press rejection and held dimmer cancellation")

    await edit("choose", panel_id="default")
    await slow_action(hass, a, east, b, west, door, lamp)
    await unwaited_action(hass, a, east, lamp)
    await after_an_outage(hass, a, east, lamp)
    before = deepcopy(dict(east.options))
    a.flags.update(a.policy("current"))
    await box.async_refresh()
    await qc.async_reload()
    assert qc._entities == [lamp, door] and east.options == before and len(a.chips) == 4
    assert (await choose("movie"))[x]["status"] == 402
    a.flags.update(a.policy(license="pro"))
    await box.async_refresh()
    await qc.async_reload()
    assert qc._entities == [lamp, door, absent] and east.options == before
    assert not p.pending
    await change("guest")
    await box.async_refresh()
    assert not p.describe()["items"] and not p.describe()["active"]
    assert not (await choose("movie"))[x]["ok"]
    await change("normal")
    await box.async_refresh()
    assert p.describe()["active"] == "default"
    print("PASS downgrade, disabled excess rows, preserved saved originals, restoration and Guest")

    # Losing the acknowledgement and the immediate read-back suspends dispatch.
    wire = box.request
    read_lost = False

    async def uncertain(method, path, *args, **kwargs):
        nonlocal read_lost
        if method == "GET" and path == "panels" and read_lost:
            raise ApiError()
        result = await wire(method, path, *args, **kwargs)
        if path == "panels/active":
            read_lost = True
            raise ApiError(lost=True)
        return result

    box.request = uncertain
    assert not (await choose("movie"))[x]["ok"]
    assert p.pending and p.describe()["active"] == "default" and a.panels["active"] == "movie"
    assert not await qc.async_handle_chip_button(lock)
    box.request = wire
    await p.reconnect()
    assert not p.pending and p.describe()["active"] == "movie" and qc._entities == ["light.other"]
    a.panels.update(pending=True, requested="default", request_id=uuid4().hex)
    await p.reconnect()
    assert not a.panels["pending"] and a.panels["active"] == "movie"
    assert not a.seen("PUT", "chips")
    print("PASS ambiguous activation held until confirmed, reconnect revokes stale chooser")

    await hass.config_entries.async_reload(east.entry_id)
    qc = east.runtime_data.quick_controls
    p = qc.panels
    box = east.runtime_data
    assert p.describe()["active"] == "movie" and qc._entities == ["light.other"]
    await box.request("DELETE", "panels", {"revision": a.panels["revision"]})
    await p.reconnect()
    assert not p.linked and not qc._accepts(qc._chip_id("light.other"))
    await reject("choose", 409, panel_id="default")
    assert a.panels["publisher"] == "none"
    await edit("connect")
    assert p.linked and a.panels["active"] == "movie" and qc._accepts(qc._chip_id("light.other"))
    print("PASS explicit TV unlink disables controls and requires explicit reconnect")
    a.flags.update(a.policy("current"))
    await box.async_refresh()
    await qc.async_reload()
    original_count = len(p.describe()["items"])
    counter = studio.allowance(hass)
    target, fingerprint = studio.digest(["example"]), studio.digest(["example", lamp])

    async def free():
        return False

    async def save_studio():
        await layout_import.async_apply_controls(
            east, {**east.options, "quick_controls": [lamp]}, layout_import.panel_revision(east)
        )

    a.next["DELETE", "panels"] = (500, {"ok": False, "error": "store failed"})
    try:
        await counter.apply(target, fingerprint, "new", free, save_studio)
    except panels.PanelError:
        pass
    else:
        raise AssertionError("failed unbind did not block receipt")
    assert counter.check(target, fingerprint)[0] == "new" and p.linked
    assert not await counter.apply(target, fingerprint, "new", free, save_studio)
    assert counter.check(target, fingerprint)[0] == "adjust" and not p.linked
    assert counter.check(studio.digest(["other"]), fingerprint)[0] == "limit"
    assert len(counter.rows) == 1
    counter.rows[0]["until"] = 1
    assert counter.check(target, fingerprint)[0] == "retry"
    assert len(p.describe()["items"]) == original_count and panels.BINDING not in east.options
    assert quick_controls.chip_id_for(lamp) in a.chips
    print("PASS refused Studio edit preserves import receipt, successful Free edit keeps saved alternatives")
    a.flags.update(a.policy(license="pro"))
    await box.async_refresh()
    await qc.async_reload()
    await edit("connect")
    await hass.config_entries.async_remove(east.entry_id)
    assert a.panels["publisher"] == "none" and set(a.chips) == {"outdoor"}
    print("PASS restart, listener disposal and controller-only cleanup")


run(exercise)
