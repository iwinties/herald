"""Named tours through real HA entries, users, actions, HTTPS TV clients and stream brokers."""

import asyncio
from copy import deepcopy
from unittest.mock import AsyncMock, patch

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

    # LG webOS saved tours share prepare_monitor playback policy, adaptive recovery and per-page wall capacity.
    from custom_components.herald import const as herald_const, webos_playback

    box = east.runtime_data
    hass.states.async_set("camera.yard", "idle")
    push_transports = ["direct", "webrtc", "whep", "push", "mjpeg", "snapshot", "fallback"]
    b.flags.update(b.policy(license="pro"), edition="webos", tours_v1=True, viewing_mode="normal",
                   stream_push_v1=True, video_transports=list(push_transports))
    await other.async_refresh()
    wall_four = {**sample, "id": "yard_four", "mode": "wall", "max": 4, "preload": "on_demand"}
    webos_items = [sample, wall_four, {**wall_four, "id": "yard_paged", "max": 2},
                   {**wall_four, "id": "yard_two", "feeds": feeds[:2]},
                   {**wall_four, "id": "yard_mixed", "feeds": ["camera.front", "camera.back", "camera.yard"]}]
    await box.tours.save(box.tours.snapshot()["revision"], webos_items)
    await other.tours.save(other.tours.snapshot()["revision"], webos_items)

    def counts():
        return len(a.seen("POST", "tours/run")), len(b.seen("POST", "tours/run"))

    def set_webos(entry, mode, adaptive=False):
        hass.config_entries.async_update_entry(
            entry, options={**entry.options, "webos_playback": mode, "webos_adaptive_recovery": adaptive}
        )

    async def stop_all(key):
        for target, tv in ((x, a), (y, b)):
            if tv.tours["active"]:
                assert (await send("stop", target, key=key))[target]["ok"]
        assert not box.webrtc and not push_stream.ensure(box) and not other.webrtc and not push_stream.ensure(other)

    # Non-LG ignores webOS options; LG Protect selects push, enforces per-page wall capacity and refuses missing push.
    set_webos(east, "protect")
    set_webos(west, "protect")
    with patch("homeassistant.components.camera.async_get_stream_source", new=AsyncMock(return_value="rtsp://fixture.invalid/cam")):
        res = await send(targets=[x, y], key="watch_three", actor=owner.id)
        assert res[x]["ok"] and res[y]["ok"], res
        assert all(s.get("url") == "rtsp://fixture.invalid/cam" and "push" not in s for s in a.seen("POST", "tours/run")[-1]["monitor"]["streams"])
        assert all("push" in s and "url" not in s and "webrtc" not in s for s in b.seen("POST", "tours/run")[-1]["monitor"]["streams"])
        assert "camera." not in repr(b.seen("POST", "tours/run")[-1]) and len(other.push_streams) == 3 and not box.push_streams
        await stop_all("watch_three")

        before_counts = counts()
        for targets in (y, [x, y], [y, x]):
            rej = await send(targets=targets, key="yard_four")
            assert rej[y]["ok"] is False and "Wall page 1" in rej[y]["error"] and "max: 2" in rej[y]["error"], rej
            assert not isinstance(targets, list) or rej[x]["ok"] is False
        assert counts() == before_counts

        assert (await send(targets=x, key="yard_four"))[x]["ok"]
        await stop_all("yard_four")
        assert (await send(targets=[x, y], key="yard_paged"))[y]["ok"] and len(other.push_streams) == 3
        assert b.seen("POST", "tours/run")[-1]["monitor"]["max"] == 2
        await stop_all("yard_paged")
        assert (await send(targets=y, key="yard_two"))[y]["ok"] and len(other.push_streams) == 2
        # Each restart gets a new wire ID. Its two live feeds belong to the tour being replaced.
        async def hold_feed(*args):
            await asyncio.Event().wait()

        with patch.object(push_stream, "_pump_stream", hold_feed):
            previous = list(other.push_streams)
            for token in previous:
                push_stream.start_opened(other, {"token": token, "attempt": 1})
            assert (await send(targets=y, key="yard_two"))[y]["ok"]
            assert not set(previous).intersection(other.push_streams)
        await stop_all("yard_two")

        # Another alert fills a slot during preparation. Neither TV should start.
        before_counts = counts()
        with patch.object(push_stream, "used_slots", side_effect=[0, 1]):
            raced = await send(targets=[y, x], key="yard_two")
        assert "active push" in raced[y]["error"] and not raced[x]["ok"]
        assert counts() == before_counts

        before_counts = counts()
        b.flags["video_transports"] = [t for t in push_transports if t != "push"]
        await other.async_refresh()
        no_push = await send(targets=[x, y], key="watch_three")
        assert no_push[y]["ok"] is False and "push" in no_push[y]["error"].lower() and no_push[x]["ok"] is False, no_push
        b.flags.update(video_transports=list(push_transports), stream_push_v1=False)
        await other.async_refresh()
        assert (await send(targets=y, key="watch_three"))[y]["ok"] is False and counts() == before_counts
        b.flags["stream_push_v1"] = True
        await other.async_refresh()

        # Opt-in adaptive recovery (OFF by default, ON per TV, read-only, bypassed by Quality).
        history = webos_playback.PlaybackHistory(clock=lambda: 1000.0)
        for ent in feeds:
            for idx in range(herald_const.WEBOS_ADAPTIVE_FAILURES):
                cid = f"tour-adapt-{ent}-{idx}"
                history.remember_attempt(cid, ent, primary_kind="direct", has_image_backup=True, now=1000.0)
                history.on_card_media({"id": cid, "kind": "video", "state": "failed", "failure": "timeout"}, now=1000.0)
                history.on_card_media({"id": cid, "kind": "video", "state": "playing", "fallback": "timeout"}, now=1000.0)
                history.on_card_terminal({"type": "card.ended", "id": cid}, now=1000.0)
        other.webos_playback, hist_before = history, history.summary()

        set_webos(west, "auto", False)
        assert (await send(targets=y, key="yard_four"))[y]["ok"] and not other.push_streams
        await stop_all("yard_four")
        set_webos(west, "auto", True)
        before_counts = counts()
        adapt_rej = await send(targets=[x, y], key="yard_four")
        assert adapt_rej[y]["ok"] is False and "Wall page 1" in adapt_rej[y]["error"] and adapt_rej[x]["ok"] is False, adapt_rej
        assert counts() == before_counts
        for key, expected_push in (("yard_paged", 3), ("watch_three", 3), ("yard_mixed", 2)):
            assert (await send(targets=y, key=key))[y]["ok"] and len(other.push_streams) == expected_push
            if key == "yard_mixed":
                ms = b.seen("POST", "tours/run")[-1]["monitor"]["streams"]
                assert "push" in ms[0] and "push" in ms[1] and ms[2].get("url") == "rtsp://fixture.invalid/cam", ms
            await stop_all(key)
        assert history.summary() == hist_before
        set_webos(west, "quality", True)
        assert (await send(targets=y, key="yard_four"))[y]["ok"] and not other.push_streams
        await stop_all("yard_four")

    # Mid-flight webOS playback setting change aborts all targets before any POST /v1/tours/run.
    set_webos(west, "auto", False)
    flipped = [False]
    async def flip_to_protect(hass_arg, entity_id):
        if not flipped[0] and entity_id == "camera.back":
            flipped[0] = True
            set_webos(west, "protect", False)
        return "rtsp://fixture.invalid/cam"
    before_counts = counts()
    with patch("homeassistant.components.camera.async_get_stream_source", side_effect=flip_to_protect):
        raced = await send(targets=[y, x], key="yard_four")
    assert raced[y]["status"] == 409 and "Tour settings changed" in raced[y]["error"] and raced[x]["ok"] is False, raced
    assert counts() == before_counts
    print("PASS webOS saved tours honor Protect, adaptive recovery, Quality, per-page capacity and settings-race guards")


run(exercise)
