"""Named tours through real HA entries, users, actions, HTTPS TV clients and stream brokers."""

import asyncio
from copy import deepcopy
from unittest.mock import patch

from homeassistant.core import Context
from homeassistant.exceptions import ServiceValidationError, Unauthorized
from homeassistant.helpers import entity_registry as er

from fake_herald import action, pair, run


async def exercise(hass, a, b, root):
    import voluptuous as vol
    from custom_components.herald import push_stream, webrtc
    from custom_components.herald.tour_catalog import COLLECTION, TourError

    for tv in a, b:
        tv.flags.update(tv.policy(license="pro"), tours_v1=True, viewing_mode="normal")
    east, west = await pair(hass, a), await pair(hass, b)
    box, other = east.runtime_data, west.runtime_data
    x, y = box.device_id, other.device_id
    tv_entity = next(e.entity_id for e in er.async_entries_for_config_entry(
        er.async_get(hass), east.entry_id) if e.domain == "notify")
    owner = await hass.auth.async_create_user("Owner")
    user = await hass.auth.async_create_user("Limited", group_ids=[])
    feeds = ["camera.front", "camera.back", "camera.side"]
    for entity in feeds:
        hass.states.async_set(entity, "idle")
    sample = {"id": "watch_three", "name": "Perimeter", "mode": "rotate", "feeds": feeds,
              "interval": 15, "preload": "next", "start": "minimized"}
    wall = {**sample, "id": "yard", "mode": "wall", "max": 2, "preload": "on_demand"}
    service = "run_camera_tour"
    start = {"tour_id": "watch_three", "action": "start"}
    manager = box.tours
    assert manager.snapshot() == {"v": 1, "revision": 0, "items": []}
    assert "tours" not in repr(east.options)
    for body in ({}, start, {**start, "device_id": []}, {**start, "device_id": [x, "lost"]},
                 {**start, "device_id": x, "source": "auto"}, {**start, "device_id": x, "action": "play"},
                 {**start, "device_id": x, "tour_id": "a/b"}, {"device_id": x, "action": "start"},
                 {"device_id": x, "tour_id": "watch_three"}):
        try:
            await action(hass, service, **body)
        except (ServiceValidationError, vol.Invalid):
            continue
        raise AssertionError(body)
    assert not a.seen("GET", "tours") and not b.seen("GET", "tours")
    print("PASS tour action rejects implicit broadcasts, unknown targets, malformed source and missing fields")

    async def reject(revision, items, expected):
        before = deepcopy(dict(east.options))
        try:
            await manager.save(revision, items)
        except TourError as exc:
            assert exc.translation_key == expected, (exc.translation_key, expected)
        else:
            raise AssertionError(expected)
        assert before == dict(east.options)

    await reject(0, [{**sample, "feeds": ["camera.gone"]}], "tour_missing")
    await reject(0, [{**sample, "feeds": ["rtsp://example.invalid/"]}], "tour_invalid")
    await reject(0, [{**sample, "token": "not-a-camera"}], "tour_invalid")
    hass.config_entries.async_update_entry(east, options={**east.options, "offline_warnings": False})
    saved = await manager.save(0, [sample, wall])
    assert not east.options["offline_warnings"] and east.options[COLLECTION]["items"] == [sample, wall]
    saved["items"].clear()
    assert manager.snapshot()["items"] == [sample, wall]
    await reject(0, [], "tour_conflict")
    # Exercise the production OptionsFlow and its durable manager together on the other TV.
    flow = hass.config_entries.options
    menu = await flow.async_init(west.entry_id, context={"user_id": owner.id})
    for selection in ("camera_tours", "tours_starter"):
        menu = await flow.async_configure(menu["flow_id"], {"next_step_id": selection})
    form = {k: value for k, value in sample.items() if k != "id"}
    menu = await flow.async_configure(menu["flow_id"], {**form, "tour_id": sample["id"], "max": 4})
    assert menu["step_id"] == "camera_tours", menu
    flow.async_abort(menu["flow_id"])
    assert other.tours.snapshot()["items"] == [sample]
    assert (await manager.save(1, [sample, wall]))["revision"] == 1
    assert not a.seen("POST", "tours/run")
    print("PASS revision checks, missing references, catalog isolation and preservation of unrelated settings")

    async def send(operation="start", targets=x, key="watch_three", source="home_assistant", actor=None):
        return await hass.services.async_call(
            "herald", service, {"device_id": targets, "action": operation, "tour_id": key, "source": source},
            context=Context(user_id=actor), blocking=True, return_response=True)

    reads = []

    async def resolve(hass, entity, *args, **kwargs):
        assert kwargs["allow_ephemeral"] is False
        reads.append(entity)
        return {"webrtc": {"camera": entity}, "fallback": {"push": {"camera": entity}}}

    def empty():
        assert not box.webrtc and not push_stream.ensure(box)
        assert webrtc._table(box) == {"tokens": {}}

    with patch.object(webrtc, "resolve", resolve):
        try:
            await send(actor=user.id)
        except Unauthorized:
            pass
        else:
            raise AssertionError("no TV control")
        with patch.object(type(user.permissions), "check_entity", lambda self, entity, policy: entity != feeds[-1]):
            try:
                await send(targets=[x, y], actor=user.id)
            except Unauthorized:
                pass
            else:
                raise AssertionError("one camera denied")
        b.flags["tours_v1"] = False
        result = await send(targets=[x, y])
        assert not result[x]["ok"] and not result[y]["ok"], result
        b.flags["tours_v1"] = True
        await other.async_refresh_allowances()
        b.flags.update(b.policy(baseline="existing"))
        result = await send(targets=[y, x])
        assert result[y]["status"] == 402 and not result[x]["ok"], result
        b.flags.update(b.policy(license="pro"))
        await other.async_refresh_allowances()
        a.flags.update(viewing_mode="guest")
        result = await send()
        assert result[x]["error"] == "privacy" and manager.snapshot()["items"] == [], result
        a.flags.update(viewing_mode="normal")
        await box.async_refresh_allowances()
        hass.states.async_remove(feeds[-1])
        assert (await send())[x]["error"] == "camera missing"
        hass.states.async_set(feeds[-1], "idle")
        assert not reads and not a.seen("POST", "tours/run") and not b.seen("POST", "tours/run")
        empty()
        print("PASS all TV and camera permissions, mixed targets, original Free, missing feed and Guest before resolve")

        for status, error in ((409, "tour conflict"), (409, "camera missing"), (402, "herald pro required")):
            a.next["POST", "tours/run"] = (status, {"ok": False, "error": error})
            result = await send()
            assert result[x]["status"] == status and result[x]["error"].lower().startswith(error), result
            empty()
        a.next["POST", "tours/run"] = (200, {"ok": True, "state": "running", "active": "wrong"})
        assert not (await send())[x]["ok"]
        empty()
        with patch.object(push_stream, "MAX_TOKENS", 1):
            assert not (await send())[x]["ok"]
        empty()
        with patch.object(webrtc, "MAX_TOKENS", 1):
            assert not (await send())[x]["ok"]
        empty()
        wire = box.request

        async def interrupted(method, path, *args, **kwargs):
            if path == "tours/run":
                assert len(box.webrtc) == len(box.push_streams) == 3
                assert webrtc._table(box) == {"tokens": {}}
                raise asyncio.CancelledError
            return await wire(method, path, *args, **kwargs)

        with patch.object(box, "request", interrupted):
            try:
                await send()
            except asyncio.CancelledError:
                pass
            else:
                raise AssertionError("missing cancellation")
        empty()
        print("PASS failed and cancelled starts release WebRTC and fallback push handles, including partial allocation")

        reads.clear()
        result = await send(targets=[x, y], actor=owner.id)
        assert result[x]["ok"] and result[y]["ok"] and reads == feeds * 2, result
        sent = a.seen("POST", "tours/run")[-1]
        assert sent["monitor"]["title"] == sample["name"] and sent["monitor"]["id"] == sent["id"]
        assert len(sent["monitor"]["streams"]) == 3 and "camera." not in repr(sent)
        assert a.tours["active"] != b.tours["active"]
        assert len(box.webrtc) == len(box.push_streams) == 3
        assert webrtc._table(box) == {"tokens": {}} and "token" not in repr(east.options)
        assert (await send("stop", y))[y]["ok"] and not other.webrtc and not other.push_streams
        assert (await send("pause"))[x]["state"] == "paused"
        assert (await send("pause"))[x]["status"] == 409
        assert (await send("resume"))[x]["state"] == "running"
        assert (await send("previous"))[x]["ok"]
        prior = set(box.webrtc) | set(box.push_streams)
        assert (await send(key="yard"))[x]["ok"]
        assert not (prior & (set(box.webrtc) | set(box.push_streams)))
        assert len(box.webrtc) == len(box.push_streams) == 3
        wall_body = a.seen("POST", "tours/run")[-1]["monitor"]
        assert wall_body["max"] == 2 and wall_body["mode"] == "wall"
        assert (await send("stop"))[x]["status"] == 409
        assert not (await send(key="yard", source="tv"))[x]["ok"]
        a.flags.update(a.policy())
        a.tours["state"] = "manual"
        assert (await send(key="yard"))[x]["status"] == 402
        assert (await send("next", key="yard"))[x]["state"] == "manual"
        await reject(1, [wall, sample], "tour_locked")
        await manager.save(1, [sample])
        empty()
        assert a.tours["state"] == "idle"
        print("PASS per-TV fresh binding, step, pause, resume, wall replacement, expiry, manual fallback and delete")

        a.flags.update(a.policy(license="pro"))
        a.tours["items"] = [{**sample, "feeds": ["entrance"]}]
        result = await action(hass, service, entity_id=tv_entity, source="tv", **start)
        assert result[x]["ok"] and a.seen("POST", "tours/run")[-1] == {"action": "start", "id": "watch_three"}
        assert (await send("stop"))[x]["status"] == 409 and a.tours["state"] == "running"
        assert (await send("stop", source="tv"))[x]["ok"]
        before = len(a.seen("POST", "tours/run"))
        a.drops.add(("POST", "tours/run"))
        assert not (await send())[x]["ok"]
        attempts = a.seen("POST", "tours/run")[before:]
        assert [c["action"] for c in attempts] == ["start", "stop"]
        assert attempts[0]["id"] == attempts[1]["id"] and not a.tours["active"]
        empty()
        assert (await send())[x]["ok"]
        assert await hass.config_entries.async_unload(east.entry_id)
        empty()
        assert a.tours["state"] == "idle"
        print("PASS explicit TV catalog, no cross-control, no duplicate lost starts and clean shutdown")
    before = len(a.seen("POST", "tours/run"))
    assert await hass.config_entries.async_setup(east.entry_id)
    await hass.async_block_till_done()
    assert east.runtime_data.tours.snapshot()["items"] == [sample]
    assert before == len(a.seen("POST", "tours/run"))
    print("PASS reload restores camera references without opening streams or restarting a tour")


run(exercise)
