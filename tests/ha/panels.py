"""Two independently paired TVs with real Home Assistant entries and local HTTPS receivers."""

import asyncio
from copy import deepcopy
import json
from pathlib import Path
from uuid import uuid4

from homeassistant.core import Context
from homeassistant.exceptions import ServiceValidationError, Unauthorized

from fake_herald import action, pair, run, until


async def exercise(hass, a, b, root):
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
    await asyncio.wait_for(in_flight.wait(), timeout=5)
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
