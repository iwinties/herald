import asyncio
import hashlib
import json
import time
import os
import sys
import unittest
from types import SimpleNamespace
from unittest.mock import AsyncMock, patch

from fake_herald import action, away, pair, run, until
from homeassistant.exceptions import HomeAssistantError, ServiceValidationError, Unauthorized
from homeassistant.helpers import entity_registry as er


async def outlive(task, check):
    await task
    return check()


async def one_tv_away(hass, a, b, x, y):
    """A TV that is off holds up its own card and nobody else's, and still gets its own line in the answer."""
    from custom_components.herald import services as herald_services

    ids = [x.device_id, y.device_id]
    number = iter(range(1000))
    log = unittest.TestCase()

    def speech():
        return {"message": f"Dinner {next(number)}", "tts": hass.data["speech_fixture"].entity_id}

    def sent(tv, method, path):
        return [body for m, p, body in tv.calls if m == method and p.startswith(path)]

    async def first(route, service, **data):
        """The action, once the TV that is on has its card."""
        a.calls.clear()
        b.calls.clear()
        job = hass.async_create_task(action(hass, service, device_id=ids, **data))
        await until(lambda: sent(a, *route))
        return job

    cards, monitors, announce, chips = ("POST", "cards"), ("POST", "monitors"), ("POST", "announce"), ("PUT", "chips/")
    for route, service, fields in (
        (cards, "show_card", lambda: {"title": "Door"}),
        (cards, "show_card", lambda: {"title": "Door", "announce": True, **speech()}),
        (monitors, "show_monitor", lambda: {"id": "away", "streams": ["rtsp://fixture.invalid/live"]}),
        (announce, "announce", speech),
        (announce, "announce", lambda: {**speech(), "card": {"title": "Dinner"}}),
        (announce, "announce", lambda: {"message": "Plain text"}),
        (chips, "set_chip", lambda: {"id": "away", "text": "Away"}),
    ):
        for back in (False, True):
            with away(y) as gate:
                job = await first(route, service, **fields())
                assert gate.pending == 1 and not job.done(), (service, "waited for the TV that is off")
                assert not sent(b, *route)
                gate.back = back
                gate.open.set()
                reply = await job
            assert list(reply) == ids and reply[ids[0]]["ok"], reply
            assert len(sent(a, *route)) == 1 and len(sent(b, *route)) == back, (service, back)
            if back:
                assert reply[ids[1]]["ok"], reply
                spoken = [(body.get("announce") or body) for body in (*sent(a, *route), *sent(b, *route))]
                assert spoken[0].get("request_id") == spoken[1].get("request_id"), spoken
            else:
                failed = reply[ids[1]]
                assert failed["ok"] is False and failed["status"] == 0 and failed["error"], failed
    print("PASS a TV that is on gets its card, monitor, speech or chip while an unavailable one is still being asked")

    # It answers after all, but the card is over its limits. Its own card is cut to them (tests/ha/free_limits.py).
    five = [{"id": str(n), "text": str(n)} for n in range(5)]
    cut = [{"kind": "buttons", "left_out": 3}]
    free, pro = b.policy(), a.policy(license="pro")
    with patch.dict(a.flags, pro), patch.dict(b.flags, free), patch.object(x, "data", {**x.data, **pro}), \
            patch.object(y, "data", {**y.data, **free}):
        with away(y) as gate:
            job = await first(cards, "show_card", title="Five buttons", buttons=five)
            gate.back = True
            gate.open.set()
            reply = await job
        assert reply[ids[0]]["ok"] and "trimmed" not in reply[ids[0]] and reply[ids[1]]["trimmed"] == cut, reply
        assert [len(sent(tv, *cards)[0]["buttons"]) for tv in (a, b)] == [5, 2]
    # The TV that is on gets the short card, and the other one still gets all of it.
    with patch.dict(a.flags, free), patch.dict(b.flags, pro), patch.object(x, "data", {**x.data, **free}), \
            patch.object(y, "data", {**y.data, **pro}), away(y) as gate:
        gate.back = True
        gate.open.set()
        a.calls.clear()
        b.calls.clear()
        reply = await action(hass, "show_card", device_id=ids, title="Five buttons", buttons=five)
        assert reply[ids[0]]["trimmed"] == cut and reply[ids[1]]["ok"] and "trimmed" not in reply[ids[1]], reply
        assert [len(sent(tv, *cards)[0]["buttons"]) for tv in (a, b)] == [2, 5]
    await x.async_refresh()
    await y.async_refresh()

    # Without a response variable: a named TV that fails is logged, and an action that reached nobody fails.
    services_log = "custom_components.herald.services"
    with away(y) as gate:
        gate.open.set()
        with log.assertLogs(services_log, "WARNING") as warned:
            await hass.services.async_call("herald", "show_card", {"title": "Door", "device_id": ids}, blocking=True)
        assert y.entry.title in warned.output[0] and x.entry.title not in warned.output[0], warned.output
        with log.assertNoLogs(services_log, "WARNING"):
            await hass.services.async_call("herald", "show_card", {"title": "Door"}, blocking=True)
        with away(x) as other, patch("custom_components.herald.services.prepare_preview") as prepared:
            other.open.set()
            for service, fields in (("show_card", {"title": "Door"}), ("announce", {"message": "Nobody"})):
                with log.assertRaises(ServiceValidationError) as nobody:
                    await hass.services.async_call("herald", service, {"device_id": ids, **fields}, blocking=True)
                assert all(box.entry.title in str(nobody.exception) for box in (x, y)), nobody.exception
            prepared.assert_not_called()
    print("PASS its limits, partial failures and an action that reached nobody are reported as before")

    # A TV that has only just gone. The others wait SPEECH_GRACE for it, so rooms that answer speak together.
    with patch.object(herald_services, "SPEECH_GRACE", 0.1):
        with away(y, listed=False) as gate:
            job = await first(announce, "announce", **speech())
            assert gate.pending == 1 and not job.done() and not sent(b, *announce)
            gate.open.set()
            reply = await job
        assert reply[ids[0]]["ok"] and reply[ids[1]] == {
            "ok": False, "stage": "check", "error": "connection timed out", "status": 0}, reply
        upload, real = asyncio.Event(), y.request

        async def slow(method, path, *args, **kwargs):
            if method == "PUT":
                await upload.wait()
            return await real(method, path, *args, **kwargs)

        with patch.object(y, "request", slow):
            a.calls.clear()
            b.calls.clear()
            job = hass.async_create_task(action(hass, "announce", device_id=ids, **speech()))
            await until(lambda: sent(a, "PUT", "clips/"))
            await asyncio.sleep(0.5)
            assert not sent(a, *announce), "a TV that answers is worth waiting for"
            upload.set()
            reply = await job
        assert reply[ids[0]]["ok"] and reply[ids[1]]["ok"], reply
        assert sent(a, *announce)[0]["request_id"] == sent(b, *announce)[0]["request_id"]
    # An automation that is stopped leaves nothing behind, neither before nor after the first TV speaks.
    for grace in (30, 0.1):
        with patch.object(herald_services, "SPEECH_GRACE", grace), away(y, listed=False) as gate:
            a.calls.clear()
            job = hass.async_create_task(action(hass, "announce", device_id=ids, **speech()))
            await until(lambda: gate.pending and sent(a, *(announce if grace < 1 else ("GET", "clips/"))))
            job.cancel()
            await asyncio.wait([job])
            await asyncio.sleep(0.05)
            assert job.cancelled() and gate.pending == 0
    print("PASS rooms that answer speak together, without waiting long for a TV that has just gone")


async def exercise(hass, a, b, root):
    from pathlib import Path
    import yaml
    from homeassistant.helpers.selector import selector
    from homeassistant.helpers.service import _SERVICES_SCHEMA, async_get_all_descriptions
    from custom_components.herald.quick_controls import BUILTIN_LOOK_LABELS
    import voluptuous as vol

    # good-test: 2026-12-05 — action descriptions and icons must match the registered services.
    services = yaml.safe_load((Path(__file__).parents[2] / "custom_components/herald/services.yaml").read_text())
    _SERVICES_SCHEMA(services)
    icons = json.loads((Path(__file__).parents[2] / "custom_components/herald/icons.json").read_text())
    registered = hass.services.async_services_for_domain("herald")
    assert services.keys() == icons["services"].keys() == registered.keys()
    editor = {}
    for name, action_info in services.items():
        visible, grouped, flat = [], set(), {}
        for key, field in action_info["fields"].items():
            if "fields" in field:
                grouped.add(key)
                assert field["collapsed"] and field["name"] and field["fields"]
                assert not any(child.get("required") for child in field["fields"].values())
                assert flat.keys().isdisjoint(field["fields"])
                flat.update(field["fields"])
            else:
                assert key not in flat
                visible.append(key)
                flat[key] = field
        assert len(visible) <= 6 or name == "follow_motion", name
        if "entity_id" in flat:
            assert visible[:2] == ["device_id", "entity_id"], name
        assert icons["services"][name]["service"].startswith("mdi:")
        assert grouped == set(icons["services"][name].get("sections", {}))
        # Only the visual editor nests fields. Compare to the flat HA action schema.
        schema_keys = registered[name].schema.schema
        assert set(flat) == set(schema_keys), (name, set(flat) ^ set(schema_keys))
        assert {k for k, v in flat.items() if v.get("required")} == {
            str(k) for k in schema_keys if isinstance(k, vol.Required)
        }, name
        editor[name] = flat
    for name in ("show_card", "show_monitor", "save_look"):
        schema = editor[name]["style"]["selector"]
        selector(schema)
        fields = schema["object"]["fields"]
        assert all(key in fields for key in ("transition_in","transition_out","attention_animation","text_animation","transition_expand","transition_minimize","edge_margin","camera_header","live_badge","live_badge_color","padding","camera_buttons","wall_labels","media_fit","image_position","max_lines","text_align","progress_bar"))
        assert all((key in fields) == (name == "save_look") for key in ("chip_size", "chip_padding", "chip_gap"))
        speeds = fields["ticker_speed"]["selector"]["select"]["options"]
        assert [item["value"] for item in speeds] == ["slow", "normal", "fast"]
        assert ("duration" in fields) == (name != "save_look")
    for service in ("show_card", "show_monitor", "save_look", "set_chip"):
        fields = editor[service]["style"]["selector"]["object"]["fields"]
        for role in ("title", "body", "button", "chip"):
            applies = service == "save_look" or (service == "set_chip") == (role == "chip")
            for kind in ("font", "font_weight", "text_scale"):
                field = fields.get(f"{role}_{kind}")
                assert bool(field) is applies, (service, role, kind)
                if applies:
                    assert "(Pro)" in field["label"]
                    selector(field["selector"])
                    if kind == "text_scale":
                        limits = field["selector"]["number"]
                        assert (limits["min"], limits["max"], limits["step"]) == (85, 125, 5)
                    else:
                        assert "inherit" in field["selector"]["select"]["options"]
    chip_fields = editor["set_chip"]["style"]["selector"]["object"]["fields"]
    assert "chip_size" in chip_fields and "chip_padding" in chip_fields and "chip_gap" not in chip_fields
    x, y = [(await pair(hass, f)).runtime_data for f in (a, b)]
    descriptions = (await async_get_all_descriptions(hass))["herald"]
    for service in ("show_card", "set_chip", "show_monitor", "set_display"):
        group, field = ("chips", "chip_look") if service == "set_display" else ("appearance", "look")
        look = descriptions[service]["fields"][group]["fields"][field]["selector"]["select"]
        assert look["custom_value"] is True, service  # Allow names saved on this TV.
        options = look["options"]
        assert len(options) == len(set(options)), service
        assert set(options) == BUILTIN_LOOK_LABELS.keys(), (service, set(options) ^ BUILTIN_LOOK_LABELS.keys())
    print("PASS all 44 presets and editable selectors in HA card, chip, monitor and display forms")
    assert list(descriptions["restore_settings"]["fields"]) == ["device_id", "entity_id", "snapshot"]
    assert descriptions["restore_settings"]["fields"]["snapshot"]["selector"]["select"]["options"]
    assert descriptions["show_card"]["fields"]["controls"]["fields"]["buttons"]["name"] == "Buttons"
    print("PASS editor sections, required fields, target order and icons match every registered action")

    async def east(service, **kwargs):
        return (await action(hass, service, device_id=x.device_id, **kwargs))[
            x.device_id
        ]

    def last(fake, path="announce"):
        return fake.seen("POST", path)[-1]

    from homeassistant.helpers.aiohttp_client import async_get_clientsession

    # Exercise the real fan-out and admission path without changing either receiver's stored policy.
    ids = [x.device_id, y.device_id]
    fake_stream = "rtsp://fixture.invalid/front"
    rows = [{"id": f"r{i}", "label": str(i)} for i in range(3)]
    with patch.object(x, "data", {**x.data, **a.policy(), "edition": "play"}), \
         patch.object(y, "data", {**y.data, **b.policy("existing")}), \
         patch.object(x, "request", wraps=x.request) as first, patch.object(y, "request", wraps=y.request) as second:
        accepted = await action(hass, "show_monitor", device_id=ids, id="p1", streams=[fake_stream],
                                camera_controls=rows[:1])
        assert all(value["ok"] for value in accepted.values()), accepted
        assert [z["id"] for z in first.await_args.args[2]["buttons"]] == ["dismiss", "r0"]
        assert [z["id"] for z in second.await_args.args[2]["buttons"]] == ["r0", "expand", "dismiss"]
        first.reset_mock()
        split = await action(hass, "show_monitor", device_id=ids, id="p2", streams=[fake_stream],
                             camera_controls=rows)
        # The new Free TV shows Dismiss and the first reply. What Free limits cut is in tests/ha/free_limits.py.
        assert split[ids[1]]["ok"] and split[ids[0]]["trimmed"] == [{"kind": "buttons", "left_out": 2}], split
        assert [z["id"] for z in first.await_args.args[2]["buttons"]] == ["dismiss", "r0"]
        assert [z["id"] for z in second.await_args.args[2]["buttons"]] == ["r0", "r1", "r2", "dismiss"]
        first.reset_mock()
        with patch("custom_components.herald.webrtc.resolve") as resolve, \
             patch("custom_components.herald.webrtc.bind_monitor") as bind, \
             patch("custom_components.herald.services.prepare_for_tv") as media:
            # Preloading every camera has no Free fallback: refused before a camera is opened, and with no
            # web address for a TV from Google Play.
            failed = await east("show_monitor", id="p1", streams=["camera.fixture"] * 5, preload="all")
            assert failed["status"] == 402 and "https:" not in failed["error"], failed
            resolve.assert_not_awaited()
            bind.assert_not_called()
            media.assert_not_awaited()
            assert (await east("show_monitor", streams=[fake_stream], mode="wall", preload="all"))["status"] != 402
        first.assert_not_awaited()
        for opts, count in (({"mode": "wall", "max": 9}, 3), ({"mode": "wall", "max": 4}, 16),
                            ({"mode": "single", "preload": "next"}, 6)):
            assert (await east("show_monitor", streams=[fake_stream] * count, **opts))["ok"]
        with patch.object(a, "chips", {r["id"]: dict(r) for r in rows}):
            assert (await east("set_chip", id="four", text="No slot"))["skipped"] == "free_limit"
            assert "four" not in a.chips
            assert (await east("set_chip", id="r0", text="Same slot"))["ok"]
            a.chips["r2"]["expires_at"] = 1
            assert "skipped" not in await east("set_chip", id="four", text="Recovered") and "four" in a.chips
        with patch.dict(a.settings, looks=[dict(r) for r in rows]):
            assert (await east("save_look", id="four", style={"padding": "compact"}))["status"] == 402
            assert (await east("save_look", id="r1", style={"padding": "compact"}))["ok"]
            assert len(a.settings["looks"]) == 3 and all(r["id"] != "four" for r in a.settings["looks"])
        with patch.object(x, "data", {**x.data, "allowances_v1": None}), patch.object(x, "async_refresh_allowances") as refresh:
            first.reset_mock()
            failed = await east("set_chip", id="a", text="Unknown")
            assert "Refresh this TV" in failed["error"] and failed["status"] != 402
            refresh.assert_awaited_once()
            first.assert_not_awaited()
        for key in ("p1", "p2"):
            await action(hass, "clear_card", device_id=ids, id=key)
    print("PASS independent receiver budgets, chip expiry, Look replacement and preflight before media or payments")

    # Exercise the registered services, source normalization, TV selection and local focus route.
    stream = "rtsp://fixture.invalid/live"
    with patch.object(type(x), "request", new_callable=AsyncMock) as send:
        send.return_value = {"ok": True, "style_v2": True}
        assert (await east("show_monitor", streams=stream))["ok"]
        assert send.await_args.args == ("POST", "monitors", {"streams": [{"url": stream}]})
        # Stream URLs field avoids the HA visual editor unknown-entity warning while keeping
        # streams 100% backwards compatible and sending only the TV's existing streams payload.
        assert (await east("show_monitor", urls=stream))["ok"]
        assert send.await_args.args == ("POST", "monitors", {"streams": [{"url": stream}]})
        assert (await east("show_monitor", urls=f"  {stream} \n"))["ok"]
        assert send.await_args.args == ("POST", "monitors", {"streams": [{"url": stream}]})
        assert (await east("show_monitor", streams=[], urls=[stream]))["ok"]
        assert send.await_args.args == ("POST", "monitors", {"streams": [{"url": stream}]})
        with patch("homeassistant.components.camera.async_get_stream_source", return_value=stream):
            assert (await east("show_monitor", streams=["camera.fixture"], urls=[stream + "2"]))["ok"]
        assert send.await_args.args == ("POST", "monitors", {"streams": [{"url": stream}, {"url": stream + "2"}]})
        send.reset_mock()
        for bad_sources in (
            {},
            {"streams": []},
            {"urls": []},
            {"urls": ["   "]},
            {"urls": ["camera.fixture"]},
            {"urls": ["not-a-url"]},
            {"urls": ["  rtsps://fixture.invalid/live  "]},
            {"streams": [stream] * 10, "urls": [stream] * 7},
        ):
            try:
                await east("show_monitor", **bad_sources)
            except ServiceValidationError:
                pass
            else:
                raise AssertionError(f"accepted {bad_sources}")
        send.assert_not_awaited()
        with patch("homeassistant.components.camera.async_get_stream_source", return_value=stream):
            assert (await east("show_monitor", streams=["camera.fixture", {"url":stream, "name":"Porch"}]))["ok"]
        assert send.await_args.args[2]["streams"] == [{"url":stream},{"url":stream,"name":"Porch"}]
        for mode in ("on_demand", "next", "all"):
            assert (await east("show_monitor", streams=[stream, stream], preload=mode,
                               style={"transition_stream":"fade","camera_header":"brief","live_badge":"dot_live","live_badge_color":"#FF5252","padding":"compact","camera_buttons":"on_focus","wall_labels":"top","media_fit":"crop"}))["ok"]
            body = send.await_args.args[2]
            assert body["preload"] == mode and body["style"]["transition_stream"] == "fade"
            assert (body["style"]["camera_header"], body["style"]["live_badge"], body["style"]["live_badge_color"], body["style"]["padding"], body["style"]["camera_buttons"], body["style"]["wall_labels"], body["style"]["media_fit"]) == ("brief", "dot_live", "#FF5252", "compact", "on_focus", "top", "crop")
        assert (await east("show_monitor", streams=[stream, stream, stream], mode="wall", max=2,
                           start="expanded", interval=10))["ok"]
        body = send.await_args.args[2]
        assert (body["mode"], body["max"], body["start"], body["interval"]) == ("wall", 2, "expanded", 10)
        for bad in ({"mode": "grid"}, {"mode": "wall", "max": 10}):
            try:
                await east("show_monitor", streams=[stream, stream], **bad)
            except Exception as rejected:
                assert "invalid" in type(rejected).__name__.lower() or isinstance(rejected, ServiceValidationError)
            else:
                raise AssertionError(f"accepted {bad}")
        print("PASS show_monitor passes mode, interval, max and start")
        cycle = [{"id": "expand", "label": "Expand", "action": "expand"},
                 {"id": "dismiss", "label": "Dismiss", "action": "dismiss"},
                 {"id": "cycle_mode", "icon": "mdi:view-grid"}]
        assert (await east("show_monitor", streams=[stream, stream], buttons=cycle))["ok"]
        assert send.await_args.args[2]["buttons"] == cycle
        print("PASS show_monitor passes caller buttons")
        assert (await east("focus_monitor"))["ok"]
        assert send.await_args.args == ("POST","monitors/focus",{})
        assert (await east("focus_monitor", id="porch"))["ok"]
        assert send.await_args.args == ("POST","monitors/porch/focus",{})
        send.reset_mock()
        try:
            await east("show_monitor", streams=[stream, {"name":"Missing source"}])
        except ServiceValidationError:
            pass
        else:
            raise AssertionError("malformed playlist accepted")
        send.assert_not_awaited()

    entity = "camera.porch_snapshot"
    stamp = int(time.time())
    hass.states.async_set(entity, "idle", {"timestamp": stamp})
    live = {"url": "rtsp://fixture/live", "preview_camera": entity}
    client = async_get_clientsession(hass)
    reading, ready = asyncio.Event(), asyncio.Event()

    async def get_still(*args, **kwargs):
        reading.set()
        await ready.wait()
        return SimpleNamespace(content=b"cached snapshot")

    with patch("homeassistant.components.camera.async_get_image", side_effect=get_still) as read:
        assert (await east("show_card", id="preview-test", video=live))["ok"]
        from custom_components.herald.diagnostics import async_get_config_entry_diagnostics
        async def diagnostic():
            return await async_get_config_entry_diagnostics(hass, x.entry)
        preparation = (await diagnostic())["last_camera_preparation"]
        assert preparation["preview"] == "offered" and preparation["prepare_ms"] >= 0
        assert entity not in str(preparation) and live["url"] not in str(preparation)
        sent = last(a, "cards")["video"]
        assert sent["url"] == live["url"] and sent["preview"]["timestamp"] == stamp
        assert "preview_camera" not in sent
        read.assert_not_awaited()
        preview_url = sent["preview"]["url"]
        assert "authSig=" in preview_url
        async with client.get(preview_url.split("?")[0]) as reply:
            assert reply.status == 401
        pending = asyncio.create_task(client.get(preview_url))
        await asyncio.wait_for(reading.wait(), 5)
        ready.set()
        async with await pending as reply:
            assert reply.status == 200 and await reply.read() == b"cached snapshot"
            assert reply.headers["Cache-Control"] == "no-store"
        ready.clear()
        reading.clear()
        pending = asyncio.create_task(client.get(preview_url))
        await asyncio.wait_for(reading.wait(), 5)
        hass.states.async_set(entity, "idle", {"timestamp": stamp - 1})
        ready.set()
        async with await pending as reply:
            assert reply.status == 404
        for attrs in ({}, {"timestamp": stamp - 121}, {"timestamp": stamp + 20}):
            hass.states.async_set(entity, "idle", attrs)
            assert (await east("show_card", id="preview-test", video=live))["ok"]
            assert last(a, "cards")["video"] == {"url": live["url"]}
            expected = "missing_timestamp" if not attrs else (
                "stale_timestamp" if attrs["timestamp"] < stamp else "future_timestamp")
            assert (await diagnostic())["last_camera_preparation"]["preview"] == expected
        assert read.await_count == 2
    assert (await east("clear_card", id="preview-test"))["ok"]
    print("PASS video is posted before the optional signed still is fetched; stale and changed previews are skipped")

    fields = dict(
        id="full",
        category="general",
        title="title",
        message="message",
        image={"url": "https://fixture/image"},
        video={
            "url": "rtsp://fixture/path",
            "muted": True,
            "tcp": False,
            "timeout": 10,
        },
        icon="none",
        buttons=[{"id": "ok", "label": "OK", "style": {"background": "#305478"}}],
        priority="high",
        style={"duration": 3, "button_shape": "pill", "button_spacing": "roomy",
               "transition_in": "slide_right_fade", "transition_out": "none", "transition_minimize": "morph",
               "attention_animation": "double_pulse", "text_animation": "ticker", "ticker_speed": "slow", "edge_margin": 0},
    )
    fields["from"] = "test"
    assert (await east("show_card", **fields))["ok"] and last(a, "cards") == fields
    print("PASS show_card sends every field")
    with patch(
        "homeassistant.components.camera.async_get_image",
        new=AsyncMock(return_value=SimpleNamespace(content=b"image")),
    ):
        for _ in range(2):
            assert (await east("show_card", image={"camera": "camera.test"}))["ok"]
    key = last(a, "cards")["image"]["key"]
    assert a.images[key] == b"image" and len(a.seen("PUT", "images/" + key)) == 1
    print("PASS show_card pushes a camera image once by its hash")
    assert (await east("show_card", image={"path": "/outside-herald-test"}))[
        "error"
    ] == "path not allowed"
    print("PASS show_card refuses a path outside allowlist_external_dirs")
    with patch(
        "homeassistant.components.camera.async_get_stream_source",
        new=AsyncMock(return_value="rtsp://fixture/camera"),
    ):
        assert (
            await east("show_card", video={"camera": "camera.test", "muted": False})
        )["ok"]
    assert last(a, "cards")["video"] == {"url": "rtsp://fixture/camera", "muted": False}
    assert (await diagnostic())["last_camera_preparation"]["source"] == "camera"
    with patch("homeassistant.components.camera.async_get_stream_source", new=AsyncMock(return_value=None)):
        assert (await east("show_card", video={"camera": "camera.test"}))["error"] == (
            "camera.test has no live stream in Home Assistant: no stream URL and no WebRTC")
    assert (await diagnostic())["last_camera_preparation"]["state"] == "failed"
    print("PASS show_card video from a camera uses its stream source")
    import sys as _sys
    fixture = _sys.modules["custom_components.herald_test_camera.camera"]
    entity = "camera.herald_fixture_camera"
    from custom_components.herald import webrtc as reach
    for host, brokered in (("ccab4aaf-frigate:8554", True), ("localhost", True), ("127.0.0.1:8554", True),
                           ("[::1]:8554", True), ("172.30.33.4:8554", True), ("172.30.31.255", False),
                           ("172.30.34.1", False), ("192.0.2.10:8554", False), ("frigate.lan", False)):
        source = f"rtsp://user:secret@{host}/porch"
        with patch("homeassistant.components.camera.async_get_stream_source", new=AsyncMock(return_value=source)):
            got = await reach.resolve(hass, entity)
            assert (got["webrtc"]["camera"] == entity) if brokered else got == {"url": source}, (host, got)
            assert await reach.resolve(hass, entity, "stream") == {"url": source}, host
            assert await reach.resolve(hass, "camera.test") == {"url": source}, host
    assert not any(reach.home_only(s) for s in ("ffmpeg:porch#video=h264", "rtsp://[bad/x", "", "rtsp:///x"))
    print("PASS a camera address only Home Assistant can reach plays over WebRTC when the camera offers it")
    for source in ("rtsps://192.0.2.1:7441/porch", "rtmp://192.0.2.1/live/porch", "rtsp:///porch"):
        with patch("homeassistant.components.camera.async_get_stream_source", new=AsyncMock(return_value=source)):
            assert (await reach.resolve(hass, entity))["webrtc"]["camera"] == entity, source
            scheme = source.partition(":")[0]
            for camera_id, transport, want in (
                ("camera.test", "auto", f"The TV cannot play the {scheme} stream of camera.test, and Home Assistant offers no WebRTC for it"),
                (entity, "stream", f"The TV cannot play the {scheme} stream of {entity}; use transport auto or webrtc"),
            ):
                try:
                    await reach.resolve(hass, camera_id, transport)
                    raise AssertionError(f"expected a refusal for {camera_id} {transport} {source}")
                except ServiceValidationError as exc:
                    assert str(exc) == want, str(exc)
    with patch("homeassistant.components.camera.async_get_stream_source", new=AsyncMock(return_value=None)):
        for transport, want in (("stream", "camera.test has no stream source"),
                                ("webrtc", "camera.test does not support WebRTC in Home Assistant")):
            try:
                await reach.resolve(hass, "camera.test", transport)
                raise AssertionError("expected a refusal for " + transport)
            except ServiceValidationError as exc:
                assert str(exc) == want, str(exc)
    with patch("homeassistant.components.camera.async_get_stream_source",
               new=AsyncMock(return_value="rtsps://192.0.2.1:7441/porch")):
        try:
            await east("show_monitor", streams=["camera.test"])
            raise AssertionError("expected show_monitor to refuse an rtsps camera without WebRTC")
        except ServiceValidationError as exc:
            assert "The TV cannot play the rtsps stream of camera.test" in str(exc), str(exc)
    print("PASS a camera stream the TV cannot play is relayed or refused by name")

    # PLAN-20261204-rtsps-direct: TVs that list rtsps play it directly; an unverified camera certificate travels as its pin.
    import datetime
    import hashlib as _hashlib
    import ssl
    import tempfile
    from cryptography import x509
    from cryptography.hazmat.primitives import hashes, serialization
    from cryptography.hazmat.primitives.asymmetric import ec
    from cryptography.x509.oid import NameOID
    from homeassistant.components.camera.helper import get_camera_from_entity_id

    def camera_tls():
        key = ec.generate_private_key(ec.SECP256R1())
        name = x509.Name([x509.NameAttribute(NameOID.COMMON_NAME, "camera")])
        now = datetime.datetime.now(datetime.UTC)
        cert = (x509.CertificateBuilder().subject_name(name).issuer_name(name).public_key(key.public_key())
                .serial_number(x509.random_serial_number()).not_valid_before(now - datetime.timedelta(days=1))
                .not_valid_after(now + datetime.timedelta(days=1)).sign(key, hashes.SHA256()))
        folder = tempfile.mkdtemp()
        with open(f"{folder}/cert.pem", "wb") as out:
            out.write(cert.public_bytes(serialization.Encoding.PEM))
        with open(f"{folder}/key.pem", "wb") as out:
            out.write(key.private_bytes(serialization.Encoding.PEM, serialization.PrivateFormat.PKCS8,
                                        serialization.NoEncryption()))
        context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
        context.load_cert_chain(f"{folder}/cert.pem", f"{folder}/key.pem")
        return context, _hashlib.sha256(cert.public_bytes(serialization.Encoding.DER)).hexdigest()

    tls_context, pin = await hass.async_add_executor_job(camera_tls)

    async def hold(reader, writer):
        try:
            await reader.read(1)
        except (ConnectionError, ssl.SSLError):
            pass
        finally:
            writer.close()

    camera_server = await asyncio.start_server(hold, "127.0.0.1", 0, ssl=tls_context)
    port = camera_server.sockets[0].getsockname()[1]
    assert await reach.certificate(f"rtsps://127.0.0.1:{port}/porch") == pin
    try:
        await reach.certificate("rtsps://127.0.0.1:1/porch")
        raise AssertionError("read a certificate from a closed port")
    except reach.Unreadable as exc:
        assert str(exc) == "Home Assistant could not read the certificate of 127.0.0.1:1", str(exc)

    unifi = "rtsps://192.0.2.1:7441/porchalias"
    with_rtsps = (*reach.PLAYABLE, "rtsps")
    # The WebRTC fixture camera stands in for UniFi Protect, which sets verify_ssl false.
    options = get_camera_from_entity_id(hass, entity).stream_options
    read = AsyncMock(return_value=pin)
    with patch("homeassistant.components.camera.async_get_stream_source", new=AsyncMock(return_value=unifi)), \
            patch.object(reach, "certificate", new=read):
        for setting in (False, None):
            if setting is None:
                options.pop("verify_ssl", None)
            else:
                options["verify_ssl"] = setting
            assert await reach.resolve(hass, entity, "auto", with_rtsps) == {"url": unifi, "cert_sha256": pin}
        options["verify_ssl"] = True
        read.reset_mock()
        for transport in ("auto", "stream"):
            assert await reach.resolve(hass, entity, transport, with_rtsps) == {"url": unifi}
        assert not read.called, "a camera Home Assistant verifies is not probed"
        options["verify_ssl"] = False
        assert (await reach.resolve(hass, entity, "auto"))["webrtc"]["camera"] == entity
        read.side_effect = reach.Unreadable("Home Assistant could not read the certificate of 192.0.2.1:7441")
        assert (await reach.resolve(hass, entity, "auto", with_rtsps))["webrtc"]["camera"] == entity
        for camera_id, transport, want in (
            ("camera.test", "stream", "Home Assistant could not read the certificate of 192.0.2.1:7441 for camera.test"),
            ("camera.test", "auto", "Home Assistant could not read the certificate of 192.0.2.1:7441 for camera.test, "
                                    "and Home Assistant offers no WebRTC for it"),
        ):
            try:
                await reach.resolve(hass, camera_id, transport, with_rtsps)
                raise AssertionError(f"expected a refusal for {transport}")
            except ServiceValidationError as exc:
                assert str(exc) == want, str(exc)
        read.side_effect = None

        # Service calls: only TVs that list rtsps get it, and a monitor needs every target to list it.
        assert reach.schemes_of([x]) == reach.PLAYABLE
        a.flags["video_schemes"] = ["http", "https", "rtsp", "rtsps"]
        await x.async_refresh()
        assert reach.schemes_of([x]) == with_rtsps and reach.schemes_of([x, y]) == reach.PLAYABLE
        assert (await east("show_card", id="unifi", title="Porch", video={"camera": entity}))["ok"]
        assert last(a, "cards")["video"] == {"url": unifi, "cert_sha256": pin}
        assert (await east("show_monitor", streams=[entity, {"url": unifi, "verify_ssl": False},
                                                     {"url": unifi}]))["ok"]
        sent = [{k: v for k, v in stream.items() if k != "name"} for stream in last(a, "monitors")["streams"]]
        assert sent == [{"url": unifi, "cert_sha256": pin}, {"url": unifi, "cert_sha256": pin}, {"url": unifi}], sent
        from custom_components.herald.services import prepare_monitor
        shared = await prepare_monitor(hass, [entity], None, reach.schemes_of([x, y]))
        assert shared[0]["webrtc"]["camera"] == entity and "url" not in shared[0], shared
        for bad, want in (
            ({"url": unifi, "verify_ssl": "no"}, "verify_ssl must be true or false"),
            ({"url": "rtsp://192.0.2.1/x", "verify_ssl": False}, "verify_ssl false applies only to an rtsps stream URL"),
            ({"camera": entity, "verify_ssl": False}, "verify_ssl applies to a stream URL; a camera follows its Home Assistant stream settings"),
        ):
            try:
                await east("show_monitor", streams=[bad])
                raise AssertionError(f"accepted {bad}")
            except ServiceValidationError as exc:
                assert str(exc) == want, str(exc)
        try:
            await action(hass, "show_monitor", streams=[{"url": unifi}])
            raise AssertionError("sent rtsps to a TV that does not list it")
        except ServiceValidationError as exc:
            assert str(exc) == "Update the TV app to play rtsps streams", str(exc)
        replies = await action(hass, "show_card", id="unifi", title="Porch", video={"url": unifi, "verify_ssl": False})
        assert replies[x.device_id]["ok"] and last(a, "cards")["video"] == {"url": unifi, "cert_sha256": pin}
        assert replies[y.device_id]["error"] == "Update the TV app to play rtsps streams", replies
        await east("clear_card", id="unifi")
        del a.flags["video_schemes"]
        await x.async_refresh()
    options.pop("verify_ssl", None)
    camera_server.close()
    print("PASS an rtsps camera plays on TVs that list rtsps, with the pin of the certificate Home Assistant sees")
    assert (await east("show_card", id="ring", title="Ring", video={"camera": entity}))["ok"]
    assert x.camera_cards.get("ring") == entity, x.camera_cards
    webrtc = last(a, "cards")["video"]["webrtc"]
    token = webrtc["token"]
    assert len(token) >= 22 and isinstance(webrtc["ice_servers"], list) and "url" not in last(a, "cards")["video"]
    a.webrtc_offers[token] = "v=0 tv-offer"
    from custom_components.herald import webrtc as perf_broker
    import logging
    from unittest import TestCase
    case = TestCase()
    with case.assertNoLogs(perf_broker._PERF, logging.INFO):
        assert perf_broker.perf_start() is None
        perf_broker.prepare_span("resolve", None, 0)
    with case.assertLogs(perf_broker._PERF, logging.DEBUG) as captured:
        assert (await east("show_monitor", streams=[{"url": stream + "?signed=PRIVATE_SENTINEL",
                                                     "name": "PRIVATE_SENTINEL"}]))["ok"]
        a.emit("video.offer", id="ring", token=token, attempt=1)
        await until(lambda: len([p for p in a.webrtc_posts if p[0] == token]) >= 2)
        a.emit("video.offer", id="ring", token=token, attempt=1)
        await asyncio.sleep(.1)
    rows = [json.loads(record.getMessage()) for record in captured.records]
    assert rows[0]["stage"] == "prepare" and rows[0]["source"] == 0
    joined = [r for r in rows if "join" in r]
    assert set(r["stage"] for r in joined) == {
        "offer_fetch", "offer_fetched", "provider_call", "provider_return", "provider_answer", "answer_send", "answer_ack"}
    assert len(joined) == 7 and all(set(r) == {"schema","stage","ms","join","broker_attempt"} for r in joined)
    digest = hashlib.sha256(("herald.perf.v1/" + token).encode()).hexdigest()[:16]
    assert all(r["join"] == digest and r["broker_attempt"] == 1 and r["ms"] >= 0 for r in joined)
    assert not any(secret in str(rows) for secret in (token, entity, stream, "PRIVATE_SENTINEL", "v=0"))
    print("PASS opt-in camera spans join one attempt and exclude names, signed URLs, SDP and raw tokens")

    # A legacy monitor has no telemetry capability bit. Enabling the HA child logger
    # must preserve the request fields and values.
    compatible = {"streams": [{"url": stream}], "mode": "wall", "max": 1}
    assert (await east("show_monitor", streams=stream, mode="wall", max=1))["ok"]
    assert last(a, "monitors") == compatible
    with case.assertLogs(perf_broker._PERF, logging.DEBUG):
        assert (await east("show_monitor", streams=stream, mode="wall", max=1))["ok"]
    assert last(a, "monitors") == compatible
    a.emit("card.shown", id="fixture-wall", ms=9)
    a.emit("card.media", id="fixture-wall", kind="video", state="playing", ms=1234)
    await until(lambda: (x.camera_events.last or {}).get("first_frame_ms") == 1234)
    assert (await diagnostic())["status"]["last_camera"]["playback"] == "playing"
    assert all(set(e).isdisjoint({"cam_perf_v1","join","broker_attempt"}) for e in a.events)
    print("PASS legacy monitor requests and playing receipts work with HA camera logging off and on")

    posts = [body for key, body in a.webrtc_posts if key == token]
    assert posts[0] == {"answer": "v=0 fixture-answer"}
    assert posts[1]["candidate"].startswith("candidate:1") and posts[1]["sdpMLineIndex"] == 0
    assert fixture.OFFERS[-1][0] == "v=0 tv-offer"
    a.emit("video.closed", id="ring", token=token, attempt=1)
    await until(lambda: fixture.OFFERS[-1][1] in fixture.CLOSED)
    assert token in x.webrtc, "a closed player keeps its token until the TV retires it"
    a.emit("video.retired", tokens=[token])
    await until(lambda: token not in x.webrtc)
    print("PASS a retired token is forgotten")

    # A player that closes while its offer is in flight never opens the camera.
    assert (await east("show_card", id="race", title="Ring", video={"camera": entity}))["ok"]
    raced = last(a, "cards")["video"]["webrtc"]["token"]
    a.webrtc_offers[raced] = "v=0 raced"
    opened = len(fixture.OFFERS)
    a.delays["GET", "webrtc/" + raced] = 0.2
    a.emit("video.offer", id="race", token=raced, attempt=1)
    await until(lambda: a.seen("GET", "webrtc/" + raced))
    a.emit("video.closed", id="race", token=raced, attempt=1)
    await asyncio.sleep(0.6)
    assert len(fixture.OFFERS) == opened and not x.webrtc[raced]["session"]
    # A replay of the attempt already handled changes nothing.
    a.emit("video.offer", id="race", token=raced, attempt=1)
    await asyncio.sleep(0.3)
    assert len(a.seen("GET", "webrtc/" + raced)) == 1
    # Unloading cancels an offer still waiting for the TV.
    a.webrtc_attempts[raced] = 2
    a.emit("video.offer", id="race", token=raced, attempt=2)
    await until(lambda: len(a.seen("GET", "webrtc/" + raced)) >= 2)
    from custom_components.herald import webrtc as broker
    broker.close_all(x)
    await asyncio.sleep(0.6)
    assert len(fixture.OFFERS) == opened and not x.webrtc and not x.webrtc_tasks
    del a.delays["GET", "webrtc/" + raced]
    print("PASS an offer that outlives its player or entry opens no camera")

    # An answer is tied to the attempt the TV announced.
    assert (await east("show_card", id="again", title="Ring", video={"camera": entity}))["ok"]
    again = last(a, "cards")["video"]["webrtc"]["token"]
    a.webrtc_offers[again] = "v=0 again"
    a.webrtc_attempts[again] = 2
    a.emit("video.offer", id="again", token=again, attempt=1)
    await asyncio.sleep(0.3)
    assert not [p for p in a.webrtc_posts if p[0] == again], "a superseded attempt is not answered"
    a.emit("video.offer", id="again", token=again, attempt=2)
    await until(lambda: len([p for p in a.webrtc_posts if p[0] == again]) >= 2)
    session = x.webrtc[again]["session"]
    assert session and x.webrtc[again]["attempt"] == 2
    # After an event gap, sessions the TV no longer plays close; tokens stay until the TV retires them.
    a.webrtc_live = {again: None}
    await broker.reconcile(x)
    assert session in fixture.CLOSED and again in x.webrtc and not x.webrtc[again]["session"]
    a.webrtc_live = {}
    await broker.reconcile(x)
    assert again in x.webrtc
    print("PASS answers follow the TV's attempt and a gap closes sessions but keeps tokens")

    # A gap can hide a close: reconciling ends the attempt still fetching its offer, so it opens no camera.
    assert (await east("show_card", id="gap", title="Ring", video={"camera": entity}))["ok"]
    gap = last(a, "cards")["video"]["webrtc"]["token"]
    a.webrtc_offers[gap] = "v=0 gap"
    opened = len(fixture.OFFERS)
    a.delays["GET", "webrtc/" + gap] = 0.3
    a.emit("video.offer", id="gap", token=gap, attempt=1)
    await until(lambda: a.seen("GET", "webrtc/" + gap))
    a.webrtc_live = {token: None for token in x.webrtc}
    await broker.reconcile(x)
    await asyncio.sleep(0.6)
    assert len(fixture.OFFERS) == opened and not x.webrtc[gap]["session"] and x.webrtc[gap]["attempt"] is None
    del a.delays["GET", "webrtc/" + gap]
    # A gap can also hide an offer: reconciling starts the attempt the TV has ready (the next player, 2), once.
    a.webrtc_attempts[gap] = 2
    a.webrtc_live = {**{token: None for token in x.webrtc}, gap: 2}
    await broker.reconcile(x)
    await until(lambda: len([p for p in a.webrtc_posts if p[0] == gap]) >= 2)
    a.emit("video.offer", id="gap", token=gap, attempt=2)
    await broker.reconcile(x)
    await asyncio.sleep(0.3)
    assert len(fixture.OFFERS) == opened + 1 and x.webrtc[gap]["attempt"] == 2 and x.webrtc[gap]["session"]
    print("PASS a gap that hid an offer or a close reconciles the attempt")

    # Losing the pairing closes camera sessions: no answer, close or retirement can arrive any more.
    from custom_components.herald.client import ApiError
    from custom_components.herald.coordinator import Box

    class Unpaired:
        async def request(self, *args, **kwargs):
            raise ApiError(401, "unauthorized")

    session = x.webrtc[gap]["session"]
    from custom_components.herald.support import ConnectionHealth
    probe = SimpleNamespace(hass=hass, client=Unpaired(), health=ConnectionHealth(), auth_failed=False, event_task=None,
                            webrtc={gap: x.webrtc.pop(gap)}, webrtc_tasks=set(), clear_receiver_diagnostics=lambda: None)
    try:
        await Box.request(probe, "GET", "status")
        raise AssertionError("an unpaired request succeeded")
    except ApiError:
        pass
    assert probe.auth_failed and session in fixture.CLOSED and not probe.webrtc
    print("PASS losing the pairing closes camera sessions")

    # A request the TV refuses gives its tokens back.
    held = len(x.webrtc)
    a.next["POST", "cards"] = (409, {"ok": False, "error": "overlay not allowed"})
    refused = await east("show_card", id="refused", title="Ring", video={"camera": entity})
    assert refused["error"] == "overlay not allowed" and len(x.webrtc) == held, refused
    print("PASS a refused card forgets its camera token")

    # A lost reply may still have reached the TV: the token stays, also through a list that lacks it.
    a.drop_after_read.add(("POST", "cards"))
    lost = await east("show_card", id="lost", title="Ring", video={"camera": entity})
    lost_token = last(a, "cards")["video"]["webrtc"]["token"]
    assert not lost.get("ok") and lost_token in x.webrtc, lost
    a.webrtc_live = {token: None for token in x.webrtc}
    await broker.reconcile(x)
    assert lost_token in x.webrtc
    a.webrtc_live = {token: None for token in x.webrtc if token != lost_token}
    await broker.reconcile(x)
    assert lost_token in x.webrtc
    print("PASS a lost reply keeps the camera token")

    # A token bound while a reconcile waits for the TV's list is not judged by that older list.
    a.webrtc_live = {token: None for token in x.webrtc}
    a.delays["GET", "webrtc"] = 0.2
    listed = len(a.seen("GET", "webrtc"))
    pending = asyncio.create_task(broker.reconcile(x))
    await until(lambda: len(a.seen("GET", "webrtc")) > listed)
    assert (await east("show_card", id="during", title="Ring", video={"camera": entity}))["ok"]
    during = last(a, "cards")["video"]["webrtc"]["token"]
    await pending
    del a.delays["GET", "webrtc"]
    assert during in x.webrtc
    print("PASS a camera bound during a reconcile survives it")

    # Bindings outlive a Home Assistant restart: saved on change and at unload, restored loose at setup.
    assert x.webrtc_store.key == f"herald.webrtc.{x.entry.unique_id}"
    store = broker.store_for(hass, "restart-probe")
    before = SimpleNamespace(hass=hass, webrtc=broker.tokens(), webrtc_tasks=set(), webrtc_closed=False,
                             webrtc_store=store)
    video = broker.bind(before, {"webrtc": {"camera": entity, "ice_servers": []}})
    kept = video["webrtc"]["token"]
    await broker.shutdown(before)
    assert not before.webrtc
    after = SimpleNamespace(hass=hass, webrtc=broker.tokens(), webrtc_tasks=set(), webrtc_closed=False,
                            webrtc_store=broker.store_for(hass, "restart-probe"))
    await broker.restore(after)
    assert list(after.webrtc) == [kept] and after.webrtc[kept]["entity_id"] == entity, after.webrtc
    assert after.webrtc[kept]["state"] == "loose" and after.webrtc[kept]["session"] is None
    await broker.restore(after)
    assert len(after.webrtc) == 1, "restoring twice adds nothing"
    print("PASS camera bindings outlive a Home Assistant restart")

    # An older attempt replayed after a newer one changes nothing; a failed list closes nothing and raises.
    a.webrtc_offers[during] = "v=0 during"
    a.webrtc_attempts[during] = 2
    a.emit("video.offer", id="during", token=during, attempt=2)
    await until(lambda: len([p for p in a.webrtc_posts if p[0] == during]) >= 2)
    current = x.webrtc[during]["session"]
    a.emit("video.offer", id="during", token=during, attempt=1)
    await asyncio.sleep(0.3)
    assert x.webrtc[during]["session"] == current and x.webrtc[during]["attempt"] == 2 and current not in fixture.CLOSED
    a.next["GET", "webrtc"] = (500, {"ok": False, "error": "request failed"})
    try:
        await broker.reconcile(x)
        raise AssertionError("a failed list reconciled")
    except ApiError:
        pass
    assert x.webrtc[during]["session"] == current and current not in fixture.CLOSED
    print("PASS a replayed older offer and a failed list keep the current session")

    # A close reaches the camera object that opened the session, even if a lookup by ID now fails.
    with patch("custom_components.herald.webrtc.get_camera_from_entity_id", side_effect=HomeAssistantError("off")):
        a.emit("video.closed", id="during", token=during, attempt=2)
        await until(lambda: current in fixture.CLOSED)
    assert current not in fixture.OPEN
    # A provider that allocates its session late and then fails still gets the close.
    fixture.DELAY, fixture.RAISE = 0.3, True
    a.webrtc_attempts[during] = 3
    a.emit("video.offer", id="during", token=during, attempt=3)
    await until(lambda: len(fixture.OFFERS) and fixture.OFFERS[-1][0] == "v=0 during" and x.webrtc[during]["session"])
    late = x.webrtc[during]["session"]
    a.emit("video.closed", id="during", token=during, attempt=3)
    await asyncio.sleep(0.6)
    fixture.DELAY, fixture.RAISE = 0, False
    assert late not in fixture.OPEN
    print("PASS closes reach the opening camera, also after a late provider failure")

    # A list requested before a newer attempt opened cannot close that attempt.
    a.webrtc_attempts[during] = 4
    a.emit("video.offer", id="during", token=during, attempt=4)
    await until(lambda: x.webrtc[during]["attempt"] == 4 and x.webrtc[during]["session"])
    older = x.webrtc[during]["session"]
    a.webrtc_attempts[during] = 5
    a.webrtc_live = {during: 4}
    a.delays["GET", "webrtc"] = 0.2
    listed = len(a.seen("GET", "webrtc"))
    stale = asyncio.create_task(broker.reconcile(x))
    await until(lambda: len(a.seen("GET", "webrtc")) > listed)
    a.emit("video.offer", id="during", token=during, attempt=5)
    await until(lambda: x.webrtc[during]["attempt"] == 5 and x.webrtc[during]["session"])
    newer = x.webrtc[during]["session"]
    await stale
    del a.delays["GET", "webrtc"]
    assert older in fixture.CLOSED and x.webrtc[during]["session"] == newer and newer not in fixture.CLOSED
    print("PASS an older list cannot close a newer camera session")

    # A TV without the list route (older receiver) is skipped instead of stalling the event stream.
    a.next["GET", "webrtc"] = (404, {"ok": False, "error": "unknown path"})
    assert await broker.reconcile(x) is None and x.webrtc[during]["session"] == newer
    print("PASS an older TV without the token list skips reconcile")

    # A list from another receiver run (the TV restarted after the event poll) changes nothing and raises.
    a.webrtc_list_stream = "another-run"
    a.webrtc_live = {}
    try:
        await broker.reconcile(x)
        raise AssertionError("a list from another receiver run was used")
    except ValueError:
        pass
    a.webrtc_list_stream = None
    assert x.webrtc[during]["session"] == newer and x.webrtc[during]["state"] == "held"
    print("PASS a token list from another receiver run is not used")

    # A failed offer fetch frees the attempt for a reconcile; a failed answer POST is resent.
    a.emit("video.closed", id="during", token=during, attempt=5)
    await until(lambda: newer in fixture.CLOSED)
    a.webrtc_attempts[during] = 6
    a.next["GET", "webrtc/" + during] = (500, {"ok": False, "error": "request failed"})
    fetches = len(a.seen("GET", "webrtc/" + during))
    a.emit("video.offer", id="during", token=during, attempt=6)
    await until(lambda: len(a.seen("GET", "webrtc/" + during)) > fetches and x.webrtc[during]["attempt"] is None)
    posted = len([p for p in a.webrtc_posts if p[0] == during])
    a.next["POST", "webrtc/" + during] = (500, {"ok": False, "error": "request failed"})
    a.webrtc_live = {during: 6}
    await broker.reconcile(x)
    await until(lambda: len([p for p in a.webrtc_posts if p[0] == during]) >= posted + 2)
    assert x.webrtc[during]["attempt"] == 6 and x.webrtc[during]["session"]
    assert [p for p in a.webrtc_posts if p[0] == during][posted][1].get("answer")
    print("PASS a failed offer fetch is retried by reconcile and a failed answer POST is resent")

    # After unload no new camera is bound or sent.
    x.webrtc_closed = True
    try:
        unloaded = await east("show_card", id="unloaded", title="Ring", video={"camera": entity})
    finally:
        x.webrtc_closed = False
    assert unloaded["error"] == "TV unloaded", unloaded
    for card_id in ("lost", "during"):
        await east("clear_card", id=card_id)
    print("PASS an unloaded TV binds no new camera")

    from custom_components.herald import services as herald_services
    spoken = broker.bind(x, {"webrtc": {"camera": entity, "ice_servers": []}})
    spoken_token = spoken["webrtc"]["token"]

    async def lost_then_unloaded(*args, **kwargs):
        x.webrtc_closed = True
        raise ApiError(0, "cannot connect", lost=True)

    try:
        with patch.object(x, "request", side_effect=lost_then_unloaded):
            await herald_services.send_bound(x, "cards", {"title": "Ring", "announce": False, "video": spoken}, retry=True)
        raise AssertionError("a retry after unload was sent")
    except herald_services.Failure as exc:
        assert exc.reply["error"] == "TV unloaded" and spoken_token not in x.webrtc, exc.reply
    finally:
        x.webrtc_closed = False
    print("PASS a lost-reply retry after unload is refused")

    # A retry refused after a lost reply keeps the token: the first copy may be on screen.
    retried = broker.bind(x, {"webrtc": {"camera": entity, "ice_servers": []}})
    retried_token = retried["webrtc"]["token"]
    replies = [ApiError(0, "cannot connect", lost=True), ApiError(409, "overlay not allowed")]

    async def lost_then_refused(*args, **kwargs):
        raise replies.pop(0)

    try:
        with patch.object(x, "request", side_effect=lost_then_refused):
            await herald_services.send_bound(x, "cards", {"title": "Ring", "announce": False, "video": retried}, retry=True)
        raise AssertionError("a refused retry succeeded")
    except herald_services.Failure as exc:
        assert exc.reply["status"] == 409 and x.webrtc[retried_token]["state"] == "loose", exc.reply
    x.webrtc.pop(retried_token)
    print("PASS a retry refused after a lost reply keeps the camera token")

    # After a receiver restart an older offer still opening cannot close the new attempt's session.
    assert (await east("show_card", id="restart", title="Ring", video={"camera": entity}))["ok"]
    restart = last(a, "cards")["video"]["webrtc"]["token"]
    a.webrtc_offers[restart] = "v=0 restart"
    a.webrtc_attempts[restart] = 1
    fixture.PLAN[:] = [(0.4, True), (0, False)]
    a.emit("video.offer", id="restart", token=restart, attempt=1)
    await until(lambda: fixture.OFFERS[-1][0] == "v=0 restart" and x.webrtc[restart]["session"])
    old = x.webrtc[restart]["session"]
    broker.receiver_restarted(x)
    a.emit("video.offer", id="restart", token=restart, attempt=1)
    await until(lambda: x.webrtc[restart]["session"] not in (None, old))
    replacement = x.webrtc[restart]["session"]
    await asyncio.sleep(0.6)
    assert x.webrtc[restart]["session"] == replacement and replacement not in fixture.CLOSED and old not in fixture.OPEN
    fixture.PLAN.clear()
    await east("clear_card", id="restart")
    print("PASS an older offer finishing after a restart leaves the new session alone")

    # A failed answer POST waiting to retry stops when a restart ends its session.
    assert (await east("show_card", id="backoff", title="Ring", video={"camera": entity}))["ok"]
    backoff = last(a, "cards")["video"]["webrtc"]["token"]
    a.webrtc_offers[backoff] = "v=0 backoff"
    a.webrtc_attempts[backoff] = 1
    a.next["POST", "webrtc/" + backoff] = (500, {"ok": False, "error": "request failed"})
    tried = len(a.seen("POST", "webrtc/" + backoff))
    a.emit("video.offer", id="backoff", token=backoff, attempt=1)
    await until(lambda: len(a.seen("POST", "webrtc/" + backoff)) > tried)
    broker.receiver_restarted(x)
    await asyncio.sleep(1.8)
    assert not [p for p in a.webrtc_posts if p[0] == backoff], "a retry reached the TV after its session ended"
    await east("clear_card", id="backoff")
    print("PASS a retry waiting in backoff stops when its session ends")

    # Issue #3: a camera whose native WebRTC fails falls back to HA's registered WebRTC provider
    # (e.g. go2rtc via stream_source), and when no fallback works it fails fast with an error to the TV.
    from homeassistant.components.camera import WebRTCAnswer, WebRTCCandidate, WebRTCError
    from webrtc_models import RTCIceCandidateInit

    class FallbackProvider:
        domain = "go2rtc"

        def __init__(self, delay=0.0, fail=False):
            self.delay = delay
            self.fail = fail
            self.offers = []
            self.closed = []
            self.open = set()

        async def async_handle_async_webrtc_offer(self, cam, offer_sdp, session_id, send_message):
            self.offers.append((cam.entity_id, offer_sdp, session_id))
            if self.delay:
                await asyncio.sleep(self.delay)
            self.open.add(session_id)
            if self.fail:
                raise RuntimeError("fallback failed")
            send_message(WebRTCAnswer(answer="v=0 go2rtc-fallback-answer"))
            send_message(WebRTCCandidate(candidate=RTCIceCandidateInit(
                "candidate:2 1 udp 2122260223 192.0.2.2 9 typ host", sdp_mid="0", sdp_m_line_index=0
            )))

        def async_close_session(self, session_id):
            self.closed.append(session_id)
            self.open.discard(session_id)

    # 1) Native offer raises (like Frigate 404 ContentTypeError) -> fallback provider answers and owns close.
    fb = FallbackProvider()
    assert (await east("show_card", id="fb_exc", title="Street", video={"camera": entity}))["ok"]
    fb_tok = last(a, "cards")["video"]["webrtc"]["token"]
    a.webrtc_offers[fb_tok] = "v=0 fb-exc"
    a.webrtc_attempts[fb_tok] = 1
    fixture.PLAN[:] = [(0, True)]
    broker._FALLBACK_WARNED.clear()
    with patch("custom_components.herald.webrtc._fallback_provider", return_value=fb):
        a.emit("video.offer", id="fb_exc", token=fb_tok, attempt=1)
        await until(lambda: len([p for p in a.webrtc_posts if p[0] == fb_tok]) >= 2)
    fb_posts = [body for key, body in a.webrtc_posts if key == fb_tok]
    assert fb_posts[0]["answer"] == "v=0 go2rtc-fallback-answer", fb_posts
    assert len(fb.offers) == 1 and fb.offers[0][1] == "v=0 fb-exc"
    assert not fixture.OPEN, "failed native session must be closed before fallback opens"
    fb_session = x.webrtc[fb_tok]["session"]
    assert fb_session in fb.open and x.webrtc[fb_tok]["provider"] is fb
    a.emit("video.closed", id="fb_exc", token=fb_tok, attempt=1)
    await until(lambda: fb_session in fb.closed)
    assert not fb.open and x.webrtc[fb_tok]["provider"] is None

    # 2) Native offer reports WebRTCError via callback -> fallback provider still answers.
    fb_err = FallbackProvider()
    a.webrtc_attempts[fb_tok] = 2
    native_cam = broker.get_camera_from_entity_id(hass, entity)

    async def send_native_error(offer_sdp, session_id, send_message):
        fixture.OPEN.add(session_id)
        send_message(WebRTCError("webrtc_offer_failed", "404 Not Found"))

    with patch.object(native_cam, "async_handle_async_webrtc_offer", side_effect=send_native_error), \
         patch("custom_components.herald.webrtc._fallback_provider", return_value=fb_err):
        a.emit("video.offer", id="fb_exc", token=fb_tok, attempt=2)
        await until(lambda: len([p for p in a.webrtc_posts if p[0] == fb_tok]) >= 4)
    fb_posts2 = [body for key, body in a.webrtc_posts if key == fb_tok][2:]
    assert fb_posts2[0]["answer"] == "v=0 go2rtc-fallback-answer", fb_posts2
    assert not any("error" in p for p in fb_posts2), "held native error must not leak to TV when fallback succeeds"
    assert not fixture.OPEN
    a.emit("video.closed", id="fb_exc", token=fb_tok, attempt=2)
    await until(lambda: not fb_err.open)

    # 3) Close arriving while fallback provider is still opening closes the fallback session without leaking.
    fb_slow = FallbackProvider(delay=0.3)
    a.webrtc_attempts[fb_tok] = 3
    fixture.PLAN[:] = [(0, True)]
    with patch("custom_components.herald.webrtc._fallback_provider", return_value=fb_slow):
        a.emit("video.offer", id="fb_exc", token=fb_tok, attempt=3)
        await until(lambda: len(fb_slow.offers) == 1)
        a.emit("video.closed", id="fb_exc", token=fb_tok, attempt=3)
        await asyncio.sleep(0.5)
    assert not fb_slow.open and fb_slow.offers[0][2] in fb_slow.closed, (fb_slow.open, fb_slow.closed)

    # 4) Native offer raises with no fallback provider -> posts error to TV so it fails fast (no timeout hang).
    a.webrtc_attempts[fb_tok] = 4
    fixture.PLAN[:] = [(0, True)]
    before_err = len([p for p in a.webrtc_posts if p[0] == fb_tok])
    with patch("custom_components.herald.webrtc._fallback_provider", return_value=None):
        a.emit("video.offer", id="fb_exc", token=fb_tok, attempt=4)
        await until(lambda: len([p for p in a.webrtc_posts if p[0] == fb_tok]) > before_err)
    err_posts = [body for key, body in a.webrtc_posts if key == fb_tok][before_err:]
    assert err_posts == [{"error": "offer_failed"}], err_posts
    await until(lambda: x.webrtc[fb_tok]["session"] is None)
    assert not fixture.OPEN

    # 5) Fallback provider itself raising -> closes fallback session and posts offer_failed to TV.
    fb_fail = FallbackProvider(fail=True)
    a.webrtc_attempts[fb_tok] = 5
    fixture.PLAN[:] = [(0, True)]
    before_err2 = len([p for p in a.webrtc_posts if p[0] == fb_tok])
    with patch("custom_components.herald.webrtc._fallback_provider", return_value=fb_fail):
        a.emit("video.offer", id="fb_exc", token=fb_tok, attempt=5)
        await until(lambda: len([p for p in a.webrtc_posts if p[0] == fb_tok]) > before_err2)
    err_posts2 = [body for key, body in a.webrtc_posts if key == fb_tok][before_err2:]
    assert err_posts2 == [{"error": "offer_failed"}], err_posts2
    await until(lambda: x.webrtc[fb_tok]["session"] is None)
    assert not fb_fail.open and not fixture.OPEN

    # 6) Reconcile after offer_failed must not restart the same attempt (seen stays at attempt 5).
    a.webrtc_live = {fb_tok: 5}
    before_rec = len(a.seen("GET", "webrtc/" + fb_tok))
    await broker.reconcile(x)
    await asyncio.sleep(0.1)
    assert len(a.seen("GET", "webrtc/" + fb_tok)) == before_rec and x.webrtc[fb_tok]["seen"] == 5
    a.webrtc_live = {}

    # 7) Provider-backed camera (Camera.webrtc_provider set) errors -> forwarded directly with no fallback.
    a.webrtc_attempts[fb_tok] = 6
    before_prov = len([p for p in a.webrtc_posts if p[0] == fb_tok])
    fb_unused = FallbackProvider()

    async def provider_err(offer_sdp, session_id, send_message):
        send_message(WebRTCError("provider_boom", "upstream error"))

    with patch.object(native_cam, "_webrtc_provider", object()), \
         patch.object(native_cam, "async_handle_async_webrtc_offer", side_effect=provider_err), \
         patch("custom_components.herald.webrtc._fallback_provider", return_value=fb_unused) as fb_lookup:
        a.emit("video.offer", id="fb_exc", token=fb_tok, attempt=6)
        await until(lambda: len([p for p in a.webrtc_posts if p[0] == fb_tok]) > before_prov)
    assert [body for key, body in a.webrtc_posts if key == fb_tok][before_prov:] == [{"error": "provider_boom"}]
    assert fb_lookup.call_count == 0 and not fb_unused.offers

    # 8) Native error after an answer -> forwarded directly with no fallback.
    a.webrtc_attempts[fb_tok] = 7
    before_after = len([p for p in a.webrtc_posts if p[0] == fb_tok])

    async def answer_then_err(offer_sdp, session_id, send_message):
        send_message(WebRTCAnswer(answer="v=0 native-ok"))
        send_message(WebRTCError("late_err", "dropped"))

    with patch.object(native_cam, "async_handle_async_webrtc_offer", side_effect=answer_then_err), \
         patch("custom_components.herald.webrtc._fallback_provider", return_value=fb_unused) as fb_lookup2:
        a.emit("video.offer", id="fb_exc", token=fb_tok, attempt=7)
        await until(lambda: len([p for p in a.webrtc_posts if p[0] == fb_tok]) >= before_after + 2)
    after_posts = [body for key, body in a.webrtc_posts if key == fb_tok][before_after:]
    assert after_posts == [{"answer": "v=0 native-ok"}, {"error": "late_err"}], after_posts
    assert fb_lookup2.call_count == 0
    a.emit("video.closed", id="fb_exc", token=fb_tok, attempt=7)
    await until(lambda: x.webrtc[fb_tok]["session"] is None)

    # 9) Close arriving during _fallback_provider lookup -> no fallback opened, no WARNING logged.
    a.webrtc_attempts[fb_tok] = 8
    fixture.PLAN[:] = [(0, True)]
    fb_lookup_hit = asyncio.Event()
    fb_lookup_go = asyncio.Event()

    async def slow_lookup(h, ent):
        fb_lookup_hit.set()
        await fb_lookup_go.wait()
        return fb_unused

    warn_records = []

    class CaptureWarn(logging.Handler):
        def __init__(self, target):
            super().__init__()
            self.target = target
        def emit(self, record):
            if record.levelno >= logging.WARNING:
                self.target.append(record.getMessage())

    warn_handler = CaptureWarn(warn_records)
    broker._LOGGER.addHandler(warn_handler)
    try:
        with patch("custom_components.herald.webrtc._fallback_provider", side_effect=slow_lookup):
            a.emit("video.offer", id="fb_exc", token=fb_tok, attempt=8)
            await fb_lookup_hit.wait()
            a.emit("video.closed", id="fb_exc", token=fb_tok, attempt=8)
            await until(lambda: x.webrtc[fb_tok]["attempt"] is None)
            fb_lookup_go.set()
            await asyncio.sleep(0.1)
        assert not fb_unused.offers and not warn_records, (fb_unused.offers, warn_records)

        # 10) Offer-failure WARNING is de-duplicated and never leaks URLs.
        broker._OFFER_WARNED.clear()

        class FakeHttpErr(Exception):
            status = 404

        for att in (9, 10):
            a.webrtc_attempts[fb_tok] = att
            before_w = len([p for p in a.webrtc_posts if p[0] == fb_tok])
            with patch.object(native_cam, "async_handle_async_webrtc_offer",
                              side_effect=FakeHttpErr("url='http://ccab4aaf-frigate:5000/secret?src=x'")), \
                 patch("custom_components.herald.webrtc._fallback_provider", return_value=None):
                a.emit("video.offer", id="fb_exc", token=fb_tok, attempt=att)
                await until(lambda: len([p for p in a.webrtc_posts if p[0] == fb_tok]) > before_w)
            await until(lambda: x.webrtc[fb_tok]["session"] is None)
        assert len(warn_records) == 1, f"expected deduplicated single warning, got {warn_records}"
        assert "http://" not in warn_records[0] and "HTTP 404" in warn_records[0], warn_records[0]
    finally:
        broker._LOGGER.removeHandler(warn_handler)

    # 11) Real HA provider lookup via async_register_webrtc_provider + STREAM feature gate.
    from homeassistant.components.camera import CameraEntityFeature
    from homeassistant.components.camera.webrtc import CameraWebRTCProvider, async_register_webrtc_provider

    class RegisteredProvider(CameraWebRTCProvider):
        @property
        def domain(self):
            return "test_go2rtc"

        def async_is_supported(self, stream_source):
            return stream_source.startswith("rtsp://")

        async def async_handle_async_webrtc_offer(self, cam, offer_sdp, session_id, send_message):
            send_message(WebRTCAnswer(answer="v=0 real-provider"))

        async def async_on_webrtc_candidate(self, session_id, candidate):
            return None

    unreg = async_register_webrtc_provider(hass, RegisteredProvider())
    try:
        with patch.object(native_cam, "stream_source", return_value="rtsp://ccab4aaf-frigate:8554/street_main"):
            found = await broker._fallback_provider(hass, native_cam)
            assert found is not None and found.domain == "test_go2rtc", found
            # Camera turned off (STREAM feature cleared) must not be relayed.
            with patch.object(type(native_cam), "supported_features", property(lambda self: CameraEntityFeature(0))):
                assert await broker._fallback_provider(hass, native_cam) is None
    finally:
        unreg()

    # 12) Async pre-answer WebRTCError delivered via call_soon after handler returns still falls back.
    fb_async = FallbackProvider()
    a.webrtc_attempts[fb_tok] = 11
    before_async = len([p for p in a.webrtc_posts if p[0] == fb_tok])
    loop = asyncio.get_running_loop()

    async def async_error_later(offer_sdp, session_id, send_message):
        fixture.OPEN.add(session_id)
        loop.call_soon(send_message, WebRTCError("delayed_404", "not found"))

    with patch.object(native_cam, "async_handle_async_webrtc_offer", side_effect=async_error_later), \
         patch("custom_components.herald.webrtc._fallback_provider", return_value=fb_async):
        a.emit("video.offer", id="fb_exc", token=fb_tok, attempt=11)
        await until(lambda: len([p for p in a.webrtc_posts if p[0] == fb_tok]) >= before_async + 2)
    async_posts = [body for key, body in a.webrtc_posts if key == fb_tok][before_async:]
    assert async_posts[0]["answer"] == "v=0 go2rtc-fallback-answer", async_posts
    assert not any("error" in p for p in async_posts)
    assert not fixture.OPEN
    a.emit("video.closed", id="fb_exc", token=fb_tok, attempt=11)
    await until(lambda: not fb_async.open)

    # 13) Late native answer arriving while awaiting fallback lookup is dropped (cannot preempt fallback).
    fb_race = FallbackProvider()
    a.webrtc_attempts[fb_tok] = 12
    before_race = len([p for p in a.webrtc_posts if p[0] == fb_tok])
    race_sender = []

    async def err_then_capture_sender(offer_sdp, session_id, send_message):
        race_sender.append(send_message)
        send_message(WebRTCError("native_failed", "404"))

    async def lookup_while_native_answers(h, ent):
        race_sender[0](WebRTCAnswer(answer="v=0 stale-native-answer"))
        return fb_race

    with patch.object(native_cam, "async_handle_async_webrtc_offer", side_effect=err_then_capture_sender), \
         patch("custom_components.herald.webrtc._fallback_provider", side_effect=lookup_while_native_answers):
        a.emit("video.offer", id="fb_exc", token=fb_tok, attempt=12)
        await until(lambda: len([p for p in a.webrtc_posts if p[0] == fb_tok]) >= before_race + 2)
    race_posts = [body for key, body in a.webrtc_posts if key == fb_tok][before_race:]
    assert race_posts[0]["answer"] == "v=0 go2rtc-fallback-answer", race_posts
    assert not any(p.get("answer") == "v=0 stale-native-answer" for p in race_posts), race_posts
    a.emit("video.closed", id="fb_exc", token=fb_tok, attempt=12)
    await until(lambda: not fb_race.open)

    # 14) Transient failure delivering offer_failed frees seen so reconcile recovers the attempt.
    a.webrtc_attempts[fb_tok] = 13
    fixture.PLAN[:] = [(0, True)]
    before_post_13 = len(a.seen("POST", "webrtc/" + fb_tok))
    before_get_13 = len(a.seen("GET", "webrtc/" + fb_tok))
    a.next["POST", "webrtc/" + fb_tok] = (500, {"ok": False, "error": "temporary"})
    with patch("custom_components.herald.webrtc._fallback_provider", return_value=None):
        a.emit("video.offer", id="fb_exc", token=fb_tok, attempt=13)
        await until(lambda: len(a.seen("POST", "webrtc/" + fb_tok)) > before_post_13
                    and x.webrtc[fb_tok]["attempt"] is None)
    assert x.webrtc[fb_tok]["seen"] == 12, x.webrtc[fb_tok]
    a.webrtc_live = {fb_tok: 13}
    fixture.PLAN[:] = [(0, True)]
    before_err_13 = len([p for p in a.webrtc_posts if p[0] == fb_tok])
    with patch("custom_components.herald.webrtc._fallback_provider", return_value=None):
        await broker.reconcile(x)
        await until(lambda: len([p for p in a.webrtc_posts if p[0] == fb_tok]) > before_err_13)
    assert len(a.seen("GET", "webrtc/" + fb_tok)) >= before_get_13 + 2
    assert x.webrtc[fb_tok]["seen"] == 13
    a.webrtc_live = {}

    # 15) _error_summary never leaks message text (such as tokens) from HomeAssistantError.
    assert "SECRET_TOKEN" not in broker._error_summary(HomeAssistantError("login refused for token=SECRET_TOKEN"))

    # 16) Camera going offline during get_camera_from_entity_id posts offer_failed and cleans up cleanly.
    a.webrtc_attempts[fb_tok] = 14
    before_off = len([p for p in a.webrtc_posts if p[0] == fb_tok])
    with patch("custom_components.herald.webrtc.get_camera_from_entity_id",
               side_effect=HomeAssistantError("Camera is off")):
        a.emit("video.offer", id="fb_exc", token=fb_tok, attempt=14)
        await until(lambda: len([p for p in a.webrtc_posts if p[0] == fb_tok]) > before_off
                    and x.webrtc[fb_tok]["attempt"] is None)
    assert [body for key, body in a.webrtc_posts if key == fb_tok][before_off:] == [{"error": "offer_failed"}]

    # 17) Fallback provider sending an answer and then raising still delivers the answer and stays open.
    class AnswerThenRaiseProvider(FallbackProvider):
        async def async_handle_async_webrtc_offer(self, cam, offer_sdp, session_id, send_message):
            self.offers.append((cam.entity_id, offer_sdp, session_id))
            self.open.add(session_id)
            send_message(WebRTCAnswer(answer="v=0 fallback-survived"))
            raise RuntimeError("post-answer hiccup")

    fb_post_raise = AnswerThenRaiseProvider()
    a.webrtc_attempts[fb_tok] = 15
    fixture.PLAN[:] = [(0, True)]
    before_pr = len([p for p in a.webrtc_posts if p[0] == fb_tok])
    with patch("custom_components.herald.webrtc._fallback_provider", return_value=fb_post_raise):
        a.emit("video.offer", id="fb_exc", token=fb_tok, attempt=15)
        await until(lambda: len([p for p in a.webrtc_posts if p[0] == fb_tok]) > before_pr)
    assert [body for key, body in a.webrtc_posts if key == fb_tok][before_pr:] == [{"answer": "v=0 fallback-survived"}]
    assert len(fb_post_raise.open) == 1 and not fb_post_raise.closed
    a.emit("video.closed", id="fb_exc", token=fb_tok, attempt=15)
    await until(lambda: not fb_post_raise.open)

    # 18) Pre-answer native ICE candidate is discarded on fallback (never leaks into fallback connection),
    # and callback error code never leaks raw provider text into WARNING logs.
    fb_cand = FallbackProvider()
    a.webrtc_attempts[fb_tok] = 16
    before_cand = len([p for p in a.webrtc_posts if p[0] == fb_tok])
    broker._FALLBACK_WARNED.clear()
    fb_warn_records = []

    fb_warn_handler = CaptureWarn(fb_warn_records)
    broker._LOGGER.addHandler(fb_warn_handler)

    async def cand_then_error(offer_sdp, session_id, send_message):
        send_message(WebRTCCandidate(candidate=RTCIceCandidateInit(
            "candidate:99 1 udp 1 198.51.100.99 9 typ host", sdp_mid="0", sdp_m_line_index=0
        )))
        send_message(WebRTCError("PRIVATE_MARKER_XYZ", "secret"))

    try:
        with patch.object(native_cam, "async_handle_async_webrtc_offer", side_effect=cand_then_error), \
             patch("custom_components.herald.webrtc._fallback_provider", return_value=fb_cand):
            a.emit("video.offer", id="fb_exc", token=fb_tok, attempt=16)
            await until(lambda: len([p for p in a.webrtc_posts if p[0] == fb_tok]) >= before_cand + 2)
        cand_posts = [body for key, body in a.webrtc_posts if key == fb_tok][before_cand:]
        assert cand_posts[0]["answer"] == "v=0 go2rtc-fallback-answer", cand_posts
        assert not any("198.51.100.99" in str(p) for p in cand_posts), cand_posts
        assert len(fb_warn_records) == 1 and "WebRTCError" in fb_warn_records[0], fb_warn_records
        assert "PRIVATE_MARKER_XYZ" not in fb_warn_records[0] and "secret" not in fb_warn_records[0]
    finally:
        broker._LOGGER.removeHandler(fb_warn_handler)
    a.emit("video.closed", id="fb_exc", token=fb_tok, attempt=16)
    await until(lambda: not fb_cand.open)

    fixture.PLAN.clear()
    await east("clear_card", id="fb_exc")
    print("PASS failed native WebRTC falls back to HA provider or notifies TV immediately")

    # Muted audio SDP rewriting: go2rtc primary & fallback skip audio transcoding when TV reports muted=True,
    # while unmuted offers and native non-go2rtc cameras keep their untouched SDP.
    sample_sdp = (
        "v=0\r\n"
        "o=- 1 2 IN IP4 127.0.0.1\r\n"
        "m=video 9 UDP/TLS/RTP/SAVPF 96\r\n"
        "a=mid:0\r\n"
        "a=recvonly\r\n"
        "m=audio 9 UDP/TLS/RTP/SAVPF 111\r\n"
        "a=mid:1\r\n"
        "a=recvonly\r\n"
        "m=application 9 UDP/DTLS/SCTP webrtc-datachannel\r\n"
        "a=mid:2\r\n"
    )
    muted_sdp = broker._mute_audio_sdp(sample_sdp)
    assert "m=video 9 UDP/TLS/RTP/SAVPF 96\r\na=mid:0\r\na=recvonly\r\n" in muted_sdp, muted_sdp
    assert "m=audio 9 UDP/TLS/RTP/SAVPF 111\r\na=mid:1\r\na=inactive\r\n" in muted_sdp, muted_sdp
    assert "m=application 9 UDP/DTLS/SCTP webrtc-datachannel\r\na=mid:2\r\n" in muted_sdp, muted_sdp
    assert broker._mute_audio_sdp("v=0\r\nm=video 9 RTP/AVP 96\r\na=recvonly\r\n") == "v=0\r\nm=video 9 RTP/AVP 96\r\na=recvonly\r\n"

    # Fallback to go2rtc with muted=True sends inactive audio to go2rtc while native saw untouched recvonly.
    fb_muted = FallbackProvider()
    native_seen_sdps = []
    assert (await east("show_monitor", id="mute_mon", streams=[entity]))["ok"]
    mon_prep = (await diagnostic())["last_camera_preparation"]
    assert mon_prep["action"] == "show_monitor" and mon_prep["source"] == "camera", mon_prep
    assert mon_prep["transport"] == "webrtc" and mon_prep["streams"] == 1 and mon_prep["state"] == "prepared", mon_prep
    assert entity not in str(mon_prep)
    mt_tok = last(a, "monitors")["streams"][0]["webrtc"]["token"]
    a.webrtc_offers[mt_tok] = sample_sdp
    a.webrtc_attempts[mt_tok] = 1
    a.webrtc_muted[mt_tok] = True
    before_mt = len([p for p in a.webrtc_posts if p[0] == mt_tok])
    before_muted_cnt = x.webrtc_stats["muted_audio_sdps"]

    async def capture_native_then_fail(offer_sdp, session_id, send_message):
        native_seen_sdps.append(offer_sdp)
        raise RuntimeError("native 404")

    with patch.object(native_cam, "async_handle_async_webrtc_offer", side_effect=capture_native_then_fail), \
         patch("custom_components.herald.webrtc._fallback_provider", return_value=fb_muted):
        a.emit("video.offer", id="mute_mon", token=mt_tok, attempt=1)
        await until(lambda: len([p for p in a.webrtc_posts if p[0] == mt_tok]) >= before_mt + 2)
    assert len(native_seen_sdps) == 1 and "a=mid:1\r\na=recvonly\r\n" in native_seen_sdps[0]
    assert len(fb_muted.offers) == 1 and "a=mid:1\r\na=inactive\r\n" in fb_muted.offers[0][1]
    assert "a=mid:0\r\na=recvonly\r\n" in fb_muted.offers[0][1]
    assert x.webrtc_stats["muted_audio_sdps"] == before_muted_cnt + 1

    # T10 (PLAN-20261209): Frigate's native WebRTC relays to its go2rtc, so a muted offer marks audio
    # inactive there; an unmuted one keeps audio. The non-Frigate native case above stays recvonly.
    frigate_sdps = []

    async def capture_frigate(offer_sdp, session_id, send_message):
        frigate_sdps.append(offer_sdp)
        send_message(WebRTCAnswer(answer="v=0 frigate-answer"))

    frigate_platform = SimpleNamespace(platform_name="frigate")
    for attempt, muted, want in ((2, True, "a=mid:1\r\na=inactive\r\n"), (3, False, "a=mid:1\r\na=recvonly\r\n")):
        before = x.webrtc_stats["muted_audio_sdps"]
        a.webrtc_attempts[mt_tok] = attempt
        a.webrtc_muted[mt_tok] = muted
        with patch.object(native_cam, "platform", frigate_platform), \
             patch.object(native_cam, "async_handle_async_webrtc_offer", side_effect=capture_frigate):
            a.emit("video.offer", id="mute_mon", token=mt_tok, attempt=attempt)
            await until(lambda: len(frigate_sdps) == (1 if muted else 2))
        assert want in frigate_sdps[-1], frigate_sdps[-1]
        assert "a=mid:0\r\na=recvonly\r\n" in frigate_sdps[-1], frigate_sdps[-1]
        assert x.webrtc_stats["muted_audio_sdps"] == before + (1 if muted else 0)
    print("PASS Frigate native WebRTC: muted offers mark audio inactive, unmuted keep it")

    # Provider-backed go2rtc camera: muted=True strips audio, muted=False leaves audio recvonly.
    go2rtc_primary_sdps = []

    async def capture_go2rtc_primary(offer_sdp, session_id, send_message):
        go2rtc_primary_sdps.append(offer_sdp)
        send_message(WebRTCAnswer(answer="v=0 go2rtc-primary-answer"))

    fake_go2rtc = SimpleNamespace(domain="go2rtc")
    a.webrtc_attempts[mt_tok] = 4
    a.webrtc_muted[mt_tok] = True
    with patch.object(native_cam, "_webrtc_provider", fake_go2rtc), \
         patch.object(native_cam, "async_handle_async_webrtc_offer", side_effect=capture_go2rtc_primary):
        a.emit("video.offer", id="mute_mon", token=mt_tok, attempt=4)
        await until(lambda: len(go2rtc_primary_sdps) == 1)
    assert "a=mid:1\r\na=inactive\r\n" in go2rtc_primary_sdps[0]

    a.webrtc_attempts[mt_tok] = 5
    a.webrtc_muted[mt_tok] = False
    with patch.object(native_cam, "_webrtc_provider", fake_go2rtc), \
         patch.object(native_cam, "async_handle_async_webrtc_offer", side_effect=capture_go2rtc_primary):
        a.emit("video.offer", id="mute_mon", token=mt_tok, attempt=5)
        await until(lambda: len(go2rtc_primary_sdps) == 2)
    assert "a=mid:1\r\na=recvonly\r\n" in go2rtc_primary_sdps[1]

    # Diagnostics exposes safe WebRTC summary counters without leaking tokens, entities, or unsafe strings.
    diag_now = await diagnostic()
    wdiag = diag_now["webrtc"]
    assert wdiag["offers"] >= 3 and wdiag["answers"] >= 3 and wdiag["fallbacks"] >= 1, wdiag
    assert wdiag["muted_audio_sdps"] >= 2 and wdiag["last_path"] == "provider" and wdiag["last_provider"] == "go2rtc", wdiag
    assert entity not in str(wdiag) and mt_tok not in str(wdiag)
    from custom_components.herald.diagnostics import webrtc_summary
    sanitized = webrtc_summary(
        {"offers": 1, "last_path": "evil", "last_provider": "rtsp://secret@host", "last_error": "http://bad/url"},
        {},
    )
    assert sanitized["last_path"] == "other" and sanitized["last_provider"] == "other" and sanitized["last_error"] == "other", sanitized
    a.emit("video.closed", id="mute_mon", token=mt_tok, attempt=5)
    await until(lambda: x.webrtc[mt_tok]["session"] is None)
    await east("clear_card", id="mute_mon")
    a.webrtc_muted.pop(mt_tok, None)
    print("PASS muted go2rtc offers mark audio inactive and diagnostics summarize WebRTC safely")

    # Nest / data_channel WebRTC cameras (issue #25):
    # - Old TV apps send video before audio (normal / Tizen bridge) or omit audio (LG software mode).
    # - Integration reorders/synthesizes audio -> video -> application for data_channel cameras only,
    #   preserves a=mid values so sdes:mid matches the TV, restores the answer and carries over
    #   BUNDLE-tag candidates/transport lines, and passes already-ordered offers through untouched.
    from homeassistant.components.camera.webrtc import WebRTCClientConfiguration

    def _m_kinds(sdp):
        return [line[2:].split(" ", 1)[0] for line in sdp.splitlines() if line.startswith("m=")]

    def _section_lines(sdp, kind):
        out = []
        active = False
        for line in sdp.splitlines():
            if line.startswith("m="):
                active = line.startswith(f"m={kind} ")
            if active:
                out.append(line)
        return out

    nest_cfg = WebRTCClientConfiguration(data_channel="dataSendChannel")
    nest_seen_offers = []

    async def strict_nest_handler(offer_sdp, session_id, send_message):
        nest_seen_offers.append(offer_sdp)
        assert offer_sdp.endswith(("\r\n", "\n")), "Nest requires trailing newline"
        kinds = _m_kinds(offer_sdp)
        if kinds != ["audio", "video", "application"]:
            raise HomeAssistantError(
                "Nest API error: Bad Request response from API (400): INVALID_ARGUMENT (400): "
                "Invalid offer SDP: Offer must contain each of audio, video and application m lines in that order."
            )
        audio_lines = _section_lines(offer_sdp, "audio")
        assert "a=recvonly" in audio_lines, audio_lines
        assert any("opus/48000/2" in l for l in audio_lines), audio_lines
        assert any("draft-holmer-rmcat-transport-wide-cc-extensions-01" in l for l in audio_lines), audio_lines
        assert any(l.startswith("a=rtcp-fb:") and "transport-cc" in l for l in audio_lines), audio_lines
        # Echo answer in Nest's audio -> video -> application order with mids preserved and
        # ICE candidates placed ONLY on Nest's first bundled m-line (m=audio).
        a_mid = next(l[6:] for l in audio_lines if l.startswith("a=mid:"))
        v_mid = next(l[6:] for l in _section_lines(offer_sdp, "video") if l.startswith("a=mid:"))
        d_mid = next(l[6:] for l in _section_lines(offer_sdp, "application") if l.startswith("a=mid:"))
        ans = (
            "v=0\r\n"
            "o=- 99 2 IN IP4 127.0.0.1\r\n"
            "s=-\r\n"
            "t=0 0\r\n"
            f"a=group:BUNDLE {a_mid} {v_mid} {d_mid}\r\n"
            "m=audio 9 UDP/TLS/RTP/SAVPF 111\r\n"
            "c=IN IP4 198.51.100.7\r\n"
            "a=ice-ufrag:nestU\r\n"
            "a=ice-pwd:nestPassword123456789012\r\n"
            "a=fingerprint:sha-256 AA:BB\r\n"
            "a=setup:active\r\n"
            f"a=mid:{a_mid}\r\n"
            "a=sendonly\r\n"
            "a=rtpmap:111 opus/48000/2\r\n"
            "a=candidate:1 1 udp 2122260223 198.51.100.7 3478 typ host\r\n"
            "a=end-of-candidates\r\n"
            "m=video 9 UDP/TLS/RTP/SAVPF 102\r\n"
            "c=IN IP4 198.51.100.7\r\n"
            f"a=mid:{v_mid}\r\n"
            "a=sendonly\r\n"
            "a=rtpmap:102 H264/90000\r\n"
            "m=application 9 UDP/DTLS/SCTP webrtc-datachannel\r\n"
            "c=IN IP4 198.51.100.7\r\n"
            f"a=mid:{d_mid}\r\n"
            "a=sctp-port:5000\r\n"
        )
        send_message(WebRTCAnswer(answer=ans))

    old_normal_offer = (
        "v=0\r\n"
        "o=- 1 2 IN IP4 127.0.0.1\r\n"
        "s=-\r\n"
        "t=0 0\r\n"
        "a=group:BUNDLE 0 1 2\r\n"
        "m=video 9 UDP/TLS/RTP/SAVPF 102\r\n"
        "c=IN IP4 0.0.0.0\r\n"
        "a=ice-ufrag:tvU\r\n"
        "a=ice-pwd:tvPassword12345678901234\r\n"
        "a=fingerprint:sha-256 11:22\r\n"
        "a=setup:actpass\r\n"
        "a=mid:0\r\n"
        "a=extmap:4 http://www.ietf.org/id/draft-holmer-rmcat-transport-wide-cc-extensions-01\r\n"
        "a=extmap:9 urn:ietf:params:rtp-hdrext:sdes:mid\r\n"
        "a=recvonly\r\n"
        "a=rtpmap:102 H264/90000\r\n"
        "a=candidate:1 1 udp 1 192.0.2.50 50000 typ host\r\n"
        "m=audio 9 UDP/TLS/RTP/SAVPF 111\r\n"
        "c=IN IP4 0.0.0.0\r\n"
        "a=ice-ufrag:tvU\r\n"
        "a=ice-pwd:tvPassword12345678901234\r\n"
        "a=fingerprint:sha-256 11:22\r\n"
        "a=setup:actpass\r\n"
        "a=mid:1\r\n"
        "a=extmap:4 http://www.ietf.org/id/draft-holmer-rmcat-transport-wide-cc-extensions-01\r\n"
        "a=extmap:9 urn:ietf:params:rtp-hdrext:sdes:mid\r\n"
        "a=recvonly\r\n"
        "a=rtpmap:111 opus/48000/2\r\n"
        "a=rtcp-fb:111 transport-cc\r\n"
        "m=application 9 UDP/DTLS/SCTP webrtc-datachannel\r\n"
        "c=IN IP4 0.0.0.0\r\n"
        "a=mid:2\r\n"
        "a=sctp-port:5000\r\n"
    )
    old_soft_offer = (
        "v=0\r\n"
        "o=- 2 2 IN IP4 127.0.0.1\r\n"
        "s=-\r\n"
        "t=0 0\r\n"
        "a=group:BUNDLE 0 1\r\n"
        "m=video 9 UDP/TLS/RTP/SAVPF 102 111\r\n"
        "c=IN IP4 0.0.0.0\r\n"
        "a=rtcp:9 IN IP4 0.0.0.0\r\n"
        "a=ice-ufrag:tvU\r\n"
        "a=ice-pwd:tvPassword12345678901234\r\n"
        "a=ice-options:trickle\r\n"
        "a=fingerprint:sha-256 11:22\r\n"
        "a=setup:actpass\r\n"
        "a=mid:0\r\n"
        "a=extmap:2 http://www.webrtc.org/experiments/rtp-hdrext/abs-send-time\r\n"
        "a=extmap:4 http://www.ietf.org/id/draft-holmer-rmcat-transport-wide-cc-extensions-01\r\n"
        "a=extmap:9 urn:ietf:params:rtp-hdrext:sdes:mid\r\n"
        "a=recvonly\r\n"
        "a=rtcp-mux\r\n"
        "a=rtpmap:102 H264/90000\r\n"
        "a=rtpmap:111 rtx/90000\r\n"
        "a=candidate:1 1 udp 1 192.0.2.50 50001 typ host\r\n"
        "a=end-of-candidates\r\n"
        "m=application 9 UDP/DTLS/SCTP webrtc-datachannel\r\n"
        "c=IN IP4 0.0.0.0\r\n"
        "a=mid:1\r\n"
        "a=sctp-port:5000\r\n"
    )
    new_page_offer = (
        "v=0\r\n"
        "o=- 3 2 IN IP4 127.0.0.1\r\n"
        "s=-\r\n"
        "t=0 0\r\n"
        "a=group:BUNDLE 0 1 2\r\n"
        "m=audio 9 UDP/TLS/RTP/SAVPF 111\r\n"
        "c=IN IP4 0.0.0.0\r\n"
        "a=mid:0\r\n"
        "a=extmap:4 http://www.ietf.org/id/draft-holmer-rmcat-transport-wide-cc-extensions-01\r\n"
        "a=recvonly\r\n"
        "a=rtpmap:111 opus/48000/2\r\n"
        "a=rtcp-fb:111 transport-cc\r\n"
        "m=video 9 UDP/TLS/RTP/SAVPF 102\r\n"
        "c=IN IP4 0.0.0.0\r\n"
        "a=mid:1\r\n"
        "a=recvonly\r\n"
        "a=rtpmap:102 H264/90000\r\n"
        "m=application 9 UDP/DTLS/SCTP webrtc-datachannel\r\n"
        "c=IN IP4 0.0.0.0\r\n"
        "a=mid:2\r\n"
        "a=sctp-port:5000\r\n"
    )
    tizen_muted_offer = old_normal_offer.replace("a=mid:1\r\na=extmap:4 http://www.ietf.org/id/draft-holmer-rmcat-transport-wide-cc-extensions-01\r\na=extmap:9 urn:ietf:params:rtp-hdrext:sdes:mid\r\na=recvonly\r\n",
                                                 "a=mid:1\r\na=extmap:4 http://www.ietf.org/id/draft-holmer-rmcat-transport-wide-cc-extensions-01\r\na=extmap:9 urn:ietf:params:rtp-hdrext:sdes:mid\r\na=inactive\r\n")

    with patch.object(native_cam, "async_get_webrtc_client_configuration", return_value=nest_cfg):
        assert (await east("show_card", id="nest_card", title="Doorbell", video={"camera": entity}))["ok"]
        nest_webrtc = last(a, "cards")["video"]["webrtc"]
        assert nest_webrtc["data_channel"] == "dataSendChannel", nest_webrtc
        nest_tok = nest_webrtc["token"]
        a.webrtc_muted[nest_tok] = True

        # 1) Old TV normal offer (video, audio, application) -> reordered with mids preserved, answer restored with BUNDLE-tag transport/candidates.
        before_n = len([p for p in a.webrtc_posts if p[0] == nest_tok])
        before_muted_n = x.webrtc_stats["muted_audio_sdps"]
        a.webrtc_offers[nest_tok] = old_normal_offer
        a.webrtc_attempts[nest_tok] = 1
        with patch.object(native_cam, "async_handle_async_webrtc_offer", side_effect=strict_nest_handler):
            a.emit("video.offer", id="nest_card", token=nest_tok, attempt=1)
            await until(lambda: len([p for p in a.webrtc_posts if p[0] == nest_tok]) > before_n)
        assert _m_kinds(nest_seen_offers[-1]) == ["audio", "video", "application"]
        assert "a=group:BUNDLE 1 0 2\r\n" in nest_seen_offers[-1], nest_seen_offers[-1]
        assert "a=mid:1" in _section_lines(nest_seen_offers[-1], "audio")
        assert "a=mid:0" in _section_lines(nest_seen_offers[-1], "video")
        assert x.webrtc_stats["muted_audio_sdps"] == before_muted_n, "Nest audio must stay recvonly even when muted"
        ans_normal = [body for key, body in a.webrtc_posts if key == nest_tok][-1]["answer"]
        assert _m_kinds(ans_normal) == ["video", "audio", "application"], ans_normal
        assert "a=group:BUNDLE 0 1 2\r\n" in ans_normal, ans_normal
        v_ans_lines = _section_lines(ans_normal, "video")
        assert "a=mid:0" in v_ans_lines and "a=ice-ufrag:nestU" in v_ans_lines, v_ans_lines
        assert any(l.startswith("a=candidate:") for l in v_ans_lines), v_ans_lines

        # 2) Old LG software offer (video, application; video also uses PT 111!) -> synthetic audio gets unused PT,
        #    copies video's extmap:4 transport-wide-cc ID, and restored answer drops synthetic audio while keeping candidates.
        before_n2 = len([p for p in a.webrtc_posts if p[0] == nest_tok])
        a.webrtc_offers[nest_tok] = old_soft_offer
        a.webrtc_attempts[nest_tok] = 2
        with patch.object(native_cam, "async_handle_async_webrtc_offer", side_effect=strict_nest_handler):
            a.emit("video.offer", id="nest_card", token=nest_tok, attempt=2)
            await until(lambda: len([p for p in a.webrtc_posts if p[0] == nest_tok]) > before_n2)
        soft_sent = nest_seen_offers[-1]
        assert _m_kinds(soft_sent) == ["audio", "video", "application"]
        assert "a=group:BUNDLE 2 0 1\r\n" in soft_sent, soft_sent
        synth_audio = _section_lines(soft_sent, "audio")
        assert "a=mid:2" in synth_audio, synth_audio
        assert "a=extmap:4 http://www.ietf.org/id/draft-holmer-rmcat-transport-wide-cc-extensions-01" in synth_audio, synth_audio
        assert "a=rtpmap:109 opus/48000/2" in synth_audio and "a=rtcp-fb:109 transport-cc" in synth_audio, synth_audio
        assert any(l.startswith("a=candidate:") for l in synth_audio), synth_audio
        ans_soft = [body for key, body in a.webrtc_posts if key == nest_tok][-1]["answer"]
        assert _m_kinds(ans_soft) == ["video", "application"], ans_soft
        assert "a=group:BUNDLE 0 1\r\n" in ans_soft, ans_soft
        v_soft_ans = _section_lines(ans_soft, "video")
        assert "a=mid:0" in v_soft_ans and "a=ice-ufrag:nestU" in v_soft_ans and any(l.startswith("a=candidate:") for l in v_soft_ans), v_soft_ans

        # 3) Old Tizen 4.0 bridge muted offer (video, audio inactive, application) -> audio becomes recvonly to Nest,
        #    and answer restores audio to a=inactive for RFC 3264 compliance.
        before_n3 = len([p for p in a.webrtc_posts if p[0] == nest_tok])
        a.webrtc_offers[nest_tok] = tizen_muted_offer
        a.webrtc_attempts[nest_tok] = 3
        with patch.object(native_cam, "async_handle_async_webrtc_offer", side_effect=strict_nest_handler):
            a.emit("video.offer", id="nest_card", token=nest_tok, attempt=3)
            await until(lambda: len([p for p in a.webrtc_posts if p[0] == nest_tok]) > before_n3)
        assert "a=recvonly" in _section_lines(nest_seen_offers[-1], "audio")
        ans_tizen = [body for key, body in a.webrtc_posts if key == nest_tok][-1]["answer"]
        assert _m_kinds(ans_tizen) == ["video", "audio", "application"]
        assert "a=inactive" in _section_lines(ans_tizen, "audio"), ans_tizen

        # 4) New TV page offer (already audio recvonly, video, application) -> exact pass-through untouched!
        before_n4 = len([p for p in a.webrtc_posts if p[0] == nest_tok])
        a.webrtc_offers[nest_tok] = new_page_offer
        a.webrtc_attempts[nest_tok] = 4
        with patch.object(native_cam, "async_handle_async_webrtc_offer", side_effect=strict_nest_handler):
            a.emit("video.offer", id="nest_card", token=nest_tok, attempt=4)
            await until(lambda: len([p for p in a.webrtc_posts if p[0] == nest_tok]) > before_n4)
        assert nest_seen_offers[-1] == new_page_offer, "compliant offer must pass through untouched"
        ans_new = [body for key, body in a.webrtc_posts if key == nest_tok][-1]["answer"]
        assert _m_kinds(ans_new) == ["audio", "video", "application"] and "a=group:BUNDLE 0 1 2\r\n" in ans_new

        # 5) Trickle candidate remapping for synthetic audio mid and swapped video mline index.
        _, soft_plan = broker._adapt_data_channel_offer(old_soft_offer)
        assert broker._restore_data_channel_candidate({"candidate": "c", "sdpMid": "2", "sdpMLineIndex": 0}, soft_plan) == {
            "candidate": "c", "sdpMid": "0", "sdpMLineIndex": 0,
        }
        assert broker._restore_data_channel_candidate({"candidate": "c", "sdpMid": "0", "sdpMLineIndex": 1}, soft_plan) == {
            "candidate": "c", "sdpMid": "0", "sdpMLineIndex": 0,
        }

        # 6) Safe WARNING hint on upstream API error: explains known error without leaking URLs, tokens, project/device IDs.
        broker._OFFER_WARNED.clear()
        hint_warnings = []
        hint_handler = CaptureWarn(hint_warnings)
        broker._LOGGER.addHandler(hint_handler)
        try:
            for att, exc_msg, expected_hint in (
                (
                    5,
                    "Nest API error: https://user:secretpw@smartdevicemanagement.googleapis.com/v1/enterprises/"
                    "PROJ-SECRET-99/devices/DEV-SECRET-88?token=TOK777 Bad Request (400): INVALID_ARGUMENT (400): "
                    "Invalid offer SDP: Offer must contain each of audio, video and application m lines in that order.",
                    "camera rejected the SDP offer format",
                ),
                (
                    6,
                    "Nest API error: RESOURCE_EXHAUSTED (429) for enterprises/PROJ-SECRET-99/devices/DEV-SECRET-88",
                    "upstream API rate limit",
                ),
            ):
                a.webrtc_attempts[nest_tok] = att
                before_h = len([p for p in a.webrtc_posts if p[0] == nest_tok])
                with patch.object(native_cam, "async_handle_async_webrtc_offer", side_effect=HomeAssistantError(exc_msg)), \
                     patch("custom_components.herald.webrtc._fallback_provider", return_value=None):
                    a.emit("video.offer", id="nest_card", token=nest_tok, attempt=att)
                    await until(lambda: len([p for p in a.webrtc_posts if p[0] == nest_tok]) > before_h)
                await until(lambda: x.webrtc[nest_tok]["session"] is None)
                assert expected_hint in hint_warnings[-1], hint_warnings[-1]
                assert "HomeAssistantError" in hint_warnings[-1], hint_warnings[-1]
                for secret in ("secretpw", "https://", "PROJ-SECRET-99", "DEV-SECRET-88", "TOK777"):
                    assert secret not in hint_warnings[-1], hint_warnings[-1]
            # Diagnostics last_error must stay within diagnostics._SAFE_ERROR (no hint appended to tag).
            nest_diag = (await diagnostic())["webrtc"]
            assert nest_diag["last_error"] == "HomeAssistantError", nest_diag
        finally:
            broker._LOGGER.removeHandler(hint_handler)

        a.webrtc_muted.pop(nest_tok, None)
        await east("clear_card", id="nest_card")
    print("PASS Nest/data_channel WebRTC SDP adaptation (normal, LG soft, Tizen bridge, pass-through) and safe error hints")

    # A monitor that cannot bind every source releases the ones it bound.
    saved = dict(x.webrtc)
    x.webrtc.clear()
    for n in range(broker.MAX_TOKENS - 1):
        x.webrtc[f"held{n:018d}"] = {"entity_id": entity, "session": None, "queue": None, "attempt": None,
                                     "camera": None, "seen": 0, "opened": 0.0, "state": "held",
                                     "held_at": 0.0, "run": None, "bound_at": time.monotonic()}
    two = {"streams": [{"webrtc": {"camera": entity, "ice_servers": []}}, {"webrtc": {"camera": entity, "ice_servers": []}}]}
    try:
        broker.bind_monitor(x, two)
        raise AssertionError("a monitor bound past a full table")
    except broker.Full:
        pass
    assert len(x.webrtc) == broker.MAX_TOKENS - 1, len(x.webrtc)
    x.webrtc.clear()
    x.webrtc.update(saved)
    print("PASS a monitor that cannot bind every source releases the rest")

    # A restricted user cannot put a camera on a TV through a card or an announcement card.
    from homeassistant.core import Context
    # HA makes the first user created the owner, so create one before the restricted user.
    owner = await hass.auth.async_create_user("Herald owner")
    restricted = await hass.auth.async_create_user("Herald restricted", group_ids=[])
    assert owner.is_admin and not restricted.is_admin
    for service, fields in (("show_card", {"title": "Ring", "video": {"camera": entity}}),
                            ("show_card", {"title": "Ring", "image": {"camera": entity}}),
                            ("announce", {"message": "Door", "card": {"video": {"camera": entity}}}),
                            ("announce", {"message": "Door", "card": {"image": {"camera": entity}}})):
        try:
            await hass.services.async_call("herald", service, {"device_id": x.device_id, **fields},
                                           blocking=True, return_response=True, context=Context(user_id=restricted.id))
            raise AssertionError(service + " accepted a camera the user cannot read")
        except ServiceValidationError as err:
            assert "access denied" in str(err).lower(), err
    print("PASS card and announcement cameras, live or still, need read permission")

    # Every slot belongs to something that can still play: refuse instead of evicting it.
    saved = dict(x.webrtc)
    x.webrtc.clear()

    def filler(state):
        return {"entity_id": entity, "session": None, "queue": None, "attempt": None, "camera": None,
                "seen": 0, "opened": 0.0, "state": state, "held_at": 0.0, "run": None,
                "bound_at": time.monotonic()}

    # The oldest binding is a monitor's off-screen source the TV holds; the rest are leftovers.
    x.webrtc["monitorsource000000000"] = filler("held")
    for n in range(broker.MAX_TOKENS - 1):
        x.webrtc[f"fill{n:018d}"] = filler("loose")
    roomy = await east("show_card", id="full-ring", title="Ring", video={"camera": entity})
    assert roomy["ok"] and len(x.webrtc) == broker.MAX_TOKENS, roomy
    assert "monitorsource000000000" in x.webrtc and f"fill{0:018d}" not in x.webrtc
    print("PASS a full table evicts the oldest loose camera token, never one the TV holds")
    x.webrtc.clear()
    for n in range(broker.MAX_TOKENS):
        x.webrtc[f"busy{n:018d}"] = filler("held")
    full = await east("show_card", id="full-ring", title="Ring", video={"camera": entity})
    assert full["error"] == "too many cameras" and len(x.webrtc) == broker.MAX_TOKENS
    x.webrtc.clear()
    x.webrtc.update(saved)
    print("PASS a table full of camera tokens the TV holds refuses a new camera")
    await east("clear_card", id="full-ring")
    for card_id in ("race", "again", "gap"):
        assert (await east("clear_card", id=card_id))["found"]
    try:
        refused = await east("show_card", video={"camera": entity, "transport": "stream"})
    except ServiceValidationError:
        refused = {"error": "raised"}
    assert not refused.get("ok") and refused.get("error"), refused
    assert (await east("clear_card", id="ring"))["found"]
    print("PASS WebRTC cameras are brokered over the TV API in order and closed")
    assert (await east("clear_card", id="full"))["found"]
    assert (await east("clear_card", category="general"))["cleared"] == 3
    assert (await east("clear_card", all=True))["cleared"] == 0
    print("PASS clear_card by id, category and all")
    assert (await east("set_chip", id="door", text="Open"))["ok"] and a.chips["door"][
        "text"
    ] == "Open"
    assert (await east("clear_chip", id="door"))["found"] and not a.chips
    assert (await east("set_chip", id="styled", icon="mdi:doorbell", style={"chip_shape": "circle", "icon_color": "#0077CC"}))["ok"]
    assert a.chips["styled"]["style"]["chip_shape"] == "circle"
    await east("clear_chip", id="styled")
    assert (await east("set_chip", id="summary", text="All closed", visibility="on_demand"))["ok"]
    assert a.chips["summary"]["visibility"] == "on_demand"
    await east("clear_chip", id="summary")
    del b.settings["display"]["hud_close_visibility"]
    replies = await action(hass, "set_chip", id="summary", text="All closed", visibility="on_demand")
    assert replies[x.device_id]["ok"] and "update the TV app" in str(replies[y.device_id]) and "summary" not in b.chips
    b.settings["display"]["hud_close_visibility"] = "always"
    await east("clear_chip", id="summary")
    print("PASS set_chip passes a per-chip visibility where the TV app supports it")
    action_chip = {"text": "Unload", "occurrence": "load-203", "button": {"id": "done", "label": "Unloaded"},
                   "outside_until": 1797000000, "style": {"chip_focus_border_color": "#667078"}}
    del b.flags["chip_actions_v1"]
    replies = await action(hass, "set_chip", id="load", **action_chip)
    assert replies[x.device_id]["ok"] and {k: a.chips["load"][k] for k in action_chip} == action_chip
    assert replies[y.device_id]["error"] == "Update the TV app to use chip actions and reminder windows"
    assert not b.seen("PUT", "chips/load")
    for flag in (False, 1):
        b.flags["chip_actions_v1"] = flag
        result = await action(hass, "save_look", id="prompt", style={"chip_tooltip_font": "mono"})
        assert result[x.device_id]["ok"] and result[y.device_id]["stage"] == "prepare"
        assert not b.seen("PUT", "looks/prompt")
    assert (await action(hass,"set_chip", id="legacy", text="Ready"))[y.device_id]["ok"]
    b.flags["chip_actions_v1"] = True
    await east("set_chip", id="camera", text="Porch", button={"id":"watch","label":"View camera","keep":True})
    assert a.chips["camera"]["button"]["keep"] is True and "occurrence" not in a.chips["camera"]
    for invalid in ({"occurrence": "alone"}, {"button": {"id":"ok","label":"one\ntwo"}},
                    {"button":{"id":"ok","label":" "*5}}, {"outside_until":True}, {"outside_until":253402300800},
                    {"button":{"id":"ok","label":"OK","service":"bad"}}, {"style":{"chip_tooltip_opacity":True}},
                    {"button":{"id":"ok","label":"OK"},"occurrence":"a"*65},
                    {"button":{"id":"ok","label":"OK"},"occurrence":"2026-12-03T23:00:00+00:00"}):
        try:
            await east("set_chip", id="invalid", text="Ready", **invalid)
        except (vol.Invalid, ServiceValidationError):
            pass
        else:
            raise AssertionError(f"accepted invalid chip fields: {invalid}")
    assert not a.seen("PUT", "chips/invalid")
    for ident in ("camera","load","legacy"):
        await action(hass,"clear_chip",id=ident)
    await east("delete_look",id="prompt")
    print("PASS chip actions, windows and sparse focus styles gate each target and preserve legacy writes")
    assert (await east("show_card", id="art", image={"icon":"mdi:garage-open"}))["ok"]
    assert last(a,"cards")["image"] == {"icon":"mdi:garage-open"}
    await east("clear_card", id="art")
    speech = hass.data["speech_fixture"]
    args = {"message": "Fixture phrase", "tts": speech.entity_id}

    async def announce(**kw):
        result = await action(hass, "announce", **kw)
        return result

    # An announcement card with only a camera still gets the same image preparation as show_card.
    with patch(
        "homeassistant.components.camera.async_get_image",
        new=AsyncMock(return_value=SimpleNamespace(content=b"image")),
    ):
        still = await east("announce", message="Door", tts=speech.entity_id, card={"image": {"camera": "camera.test"}})
    assert still["ok"] and set(last(a, "announce")["card"]["image"]) == {"key"}, still
    print("PASS an announcement card with a camera still sends a cached image")
    speech.calls = 0  # later checks count TTS calls from here

    baseline = len(a.seen("POST", "announce"))
    a.delays["POST", "announce"] = 0.25
    a.next["POST", "announce"] = (200, {"ok": True, "job": "private-fast-job"})
    pending = asyncio.create_task(east("announce", message="private phrase"))
    await until(lambda: len(a.seen("POST", "announce")) > baseline)
    a.emit("announce.ended", job="private-fast-job", result="played")
    assert (await pending)["ok"]
    del a.delays["POST", "announce"]
    early = (await diagnostic())["last_announcement"]
    assert early["tv"]["accepted"] == 1 and early["tv"]["playback"] == {"played": 1}
    assert "private-" not in str(early)
    print("PASS a fast playback receipt is matched before the HTTP reply returns")
    a.next["POST", "announce"] = (409, {"ok": False, "error": "quiet hours"})
    assert not (await east("announce", message="private phrase"))["ok"]
    quiet = (await diagnostic())["last_announcement"]["tv"]
    assert quiet["skipped"] == 1 and quiet["reasons"] == {"request": {"quiet hours": 1}}

    res = await announce(**args)
    assert all(v["ok"] for v in res.values()), res
    key = last(a)["clip"]
    path = "clips/" + key
    assert speech.calls == 1 and a.clips[key] == b.clips[key]
    await hass.services.async_call("tts", "clear_cache", {}, blocking=True)
    b.clips.clear()
    res = await announce(**args)
    assert all(v["ok"] for v in res.values()) and speech.calls == 2
    assert len(a.seen("GET", path)) == len(b.seen("GET", path)) == 2
    assert len(a.seen("PUT", path)) == 1 and len(b.seen("PUT", path)) == 2
    await announce(**args)
    assert speech.calls == 2
    print(
        "PASS announce checks every box first, plays cached clips directly and generates once only for misses"
    )
    assert (await east("announce", message="Local"))["ok"] and last(a)[
        "text"
    ] == "Local"
    print("PASS announce without tts uses text")
    await hass.services.async_call(
        "herald_test_tts", "set_mode", {"mode": "fail"}, blocking=True
    )
    b.clips.clear()
    res = await announce(**args)
    assert (
        last(a)["clip"] == key
        and last(b)["text"] == args["message"]
        and all(v["ok"] for v in res.values())
    )
    print("PASS a tts failure sends text only to boxes that lack the clip")
    await hass.services.async_call(
        "herald_test_tts", "set_mode", {"mode": "ok"}, blocking=True
    )
    before = len(b.seen("POST", "announce"))
    b.next["PUT", path] = (500, {"ok": False, "error": "store failed"})
    res = await announce(**args)
    assert (
        res[y.device_id]["stage"] == "upload"
        and res[x.device_id]["ok"]
        and len(b.seen("POST", "announce")) == before
    )
    print("PASS a failed upload is reported per box and not converted to text")
    puts = sum(m == "PUT" for f in (a, b) for m, p, _ in f.calls)
    before = [len(f.seen("POST", "announce")) for f in (a, b)]
    await announce(audio="d m9pY2U=")
    assert all(
        last(f)["audio"] == "dm9pY2U=" and len(f.seen("POST", "announce")) == n + 1
        for f, n in zip((a, b), before)
    )
    assert puts == sum(m == "PUT" for f in (a, b) for m, p, _ in f.calls)
    print("PASS announce forwards a voice note once per box without a clip")
    options = dict(volume=27, output="tv", chime=False, urgent=True, duck=True)
    await east("announce", message="Options", **options)
    assert all(last(a)[k] == v for k, v in options.items())
    print("PASS announce passes volume, output, chime, urgent and duck")
    a.drops.add(("POST", "announce"))
    before = len(a.seen("POST", "announce"))
    result = await east("announce", message="Retry")
    posts = a.seen("POST", "announce")[before:]
    assert (
        result["duplicate"]
        and len(posts) == 2
        and posts[0]["request_id"] == posts[1]["request_id"]
    )
    print("PASS announce retries a lost reply once with the same request_id")
    a.drops.add(("POST", "announce"))
    await announce(message="House retry", request_id="house")
    assert all(
        p["request_id"] == "house" for p in a.seen("POST", "announce")[-2:] + [last(b)]
    )
    print("PASS a caller-supplied request_id is used for every retry")
    await east("announce", message="Hello", show=True, **{"from": "House"})
    assert last(a)["card"] == {
        "category": "announcement",
        "message": "Hello",
        "from": "House",
    }
    print("PASS announce with show builds a card")
    file = root / "media" / "bell.wav"
    file.write_bytes(b"sound")
    sound = dict(
        path=str(file), request_id="door", volume=43, output="speaker", urgent=True
    )
    await action(hass, "play_sound", **sound)
    skey = last(a)["clip"]
    b.clips.pop(skey)
    await action(hass, "play_sound", **sound)
    assert (
        len(a.seen("PUT", "clips/" + skey)) == 1
        and len(b.seen("PUT", "clips/" + skey)) == 2
    )
    assert last(b) == {
        "request_id": "door",
        "volume": 43,
        "output": "speaker",
        "urgent": True,
        "chime": False,
        "clip": skey,
    }
    print(
        "PASS play_sound checks every box first, uploads only to misses, and passes output, urgent, volume and request_id"
    )
    jobs = [dict(f.jobs) for f in (a, b)]
    assert all(
        v["duplicate"] for v in (await action(hass, "play_sound", **sound)).values()
    )
    assert jobs == [f.jobs for f in (a, b)]
    print("PASS a repeated play_sound call with the same request_id plays once per box")
    assert (await east("stop"))["ok"] and len(a.seen("POST", "stop")) == 1
    print("PASS stop")
    first = x.snapshots[0]["id"]
    a.settings["device"]["name"] = "Reset B"
    a.emit("settings.changed", revision=2)
    await until(lambda: len(x.snapshots) == 2)
    assert (await east("restore_settings", snapshot=first))["ok"]
    assert a.settings["device"]["name"] == "East" and a.password == "SENTINEL-MQTT"
    assert not any(
        k in json.dumps(a.seen("PUT", "settings")[-1])
        for k in ("password", "builtin", "revision")
    )
    print(
        "PASS restore_settings restores a chosen snapshot: A, then reset B, then restore A, keeping the MQTT password"
    )
    result = await action(hass, "show_card", title="Broadcast")
    assert set(result) == {x.device_id, y.device_id} and all(
        last(f, "cards")["title"] == "Broadcast" for f in (a, b)
    )
    print("PASS an action without device_id goes to every box")

    # A TV that is switched off neither holds up a call to every TV nor fills the log.
    from custom_components.herald import client as herald_client

    waits, client_timeout = [], herald_client.aiohttp.ClientTimeout

    def record(**kw):
        if kw["total"] != 35:  # the event loops poll on their own, with their own limit
            waits.append(kw.get("sock_connect"))
        return client_timeout(**kw)

    async def call(name, **data):
        waits.clear()
        await hass.services.async_call("herald", name, data, blocking=True)

    silent = await hass.loop.create_server(asyncio.Protocol, "127.0.0.1", 0)  # takes the connection, never answers
    services_log = "custom_components.herald.services"
    log = unittest.TestCase()
    with patch.object(y, "last_update_success", False), patch.object(herald_client.aiohttp, "ClientTimeout", side_effect=record), \
         patch.object(y.client, "base", y.client.base.with_port(silent.sockets[0].getsockname()[1])):
        for name, data in (("show_card", {"title": "One TV is off"}), ("set_chip", {"id": "one_off", "text": "Off"}),
                           ("clear_chip", {"id": "one_off"})):
            start = time.monotonic()
            with log.assertNoLogs(services_log, "WARNING"):
                await call(name, **data)
            assert time.monotonic() - start < 3, f"{name} waited {time.monotonic() - start:.1f} s for a TV that is off"
            assert herald_client.OFFLINE_CONNECT_SECONDS in waits and None in waits, waits
        assert last(a, "cards")["title"] == "One TV is off"
        reply = await action(hass, "clear_chip", id="one_off")
        assert reply[x.device_id]["ok"] and reply[y.device_id]["error"] == "connection timed out", reply
        # A failure on a TV that is on still shows in the log.
        a.next["DELETE", "chips/one_off"] = (500, {"ok": False})
        with log.assertRaises(ServiceValidationError):
            await call("clear_chip", id="one_off")
        # A call that names the TV waits as long as before, and so do tasks that outlive a call to every TV.
        silent.close()
        with log.assertRaises(ServiceValidationError):
            await call("clear_chip", id="one_off", device_id=[y.device_id])
        assert waits and set(waits) == {None}, waits
    b.next["DELETE", "chips/one_off"] = (500, {"ok": False})
    with log.assertLogs(services_log, "WARNING"):
        await call("clear_chip", id="one_off")
    with herald_client.CallToAll():
        assert herald_client.CallToAll.running()
        outlives = asyncio.create_task(asyncio.sleep(0.05, None))
        later = asyncio.create_task(outlive(outlives, herald_client.CallToAll.running))
    assert await later is False and not herald_client.CallToAll.running()
    print("PASS a TV that is off neither holds up a call to every TV nor fills the log")
    await one_tv_away(hass, a, b, x, y)
    for ids in ([], ["unknown"], [x.device_id, "unknown"]):
        try:
            await action(hass, "stop", device_id=ids)
        except ServiceValidationError:
            continue
        raise AssertionError("invalid targets accepted")
    print("PASS an explicit empty or unknown device is refused")
    b.next["POST", "announce"] = (409, {"ok": False, "error": "output not available"})
    res = await announce(message="partial")
    assert (
        res[x.device_id]["ok"]
        and res[y.device_id]["stage"] == "request"
        and res[y.device_id]["terminal"]
    )
    print(
        "PASS return_response answers per device and one failing box does not fail the other"
    )
    await east("set_chip", id="door", text="open")
    for collection, fields in {
        "cards": "id category state priority remaining_s",
        "chips": "id text icon color priority look position expires_at",
        "categories": "id name builtin look announce style effective",
        "clients": "client created last_used",
    }.items():
        data = await x.request("GET", collection)
        assert data["ok"] and set(data[collection][0]) == set(fields.split())
    print("PASS collection reads parse the documented example bodies")

    before = [len(f.seen("POST", "cards")) for f in (a, b)]
    result = await action(
        hass, "show_card", announce=True, title="Door", message="Open"
    )
    spoken = last(a, "cards")["announce"]
    assert spoken["text"] == "Door. Open" and spoken == last(b, "cards")["announce"]
    for box, fake, count in zip((x, y), (a, b), before):
        assert len(fake.seen("POST", "cards")) == count + 1
        assert result[box.device_id]["job"] == fake.jobs[spoken["request_id"]]
    print(
        "PASS show_card with announce sends one spoken card per box with the title then the message"
    )

    opts = {"volume": 7, "output": "tv", "chime": False, "urgent": True, "duck": True}
    await east(
        "show_card",
        title="Title",
        announce=True,
        announce_text=" Override ",
        announce_timing="now",
        look="banner",
        tts=speech.entity_id,
        language="en",
        options={},
        request_id="spoken-wire",
        **opts,
    )
    body = last(a, "cards")
    assert body == {
        "title": "Title",
        "look": "banner",
        "announce": {
            **opts,
            "timing": "now",
            "request_id": "spoken-wire",
            "clip": body["announce"]["clip"],
        },
    }
    assert body["announce"]["clip"] in a.clips
    print(
        "PASS show_card announce text, chime, timing and look are passed through and HA-only fields are stripped"
    )

    vectors = [
        (
            "Garage door open",
            "Open for 20 minutes after dark.",
            "Garage door open. Open for 20 minutes after dark.",
        ),
        ("Open!", "Check now", "Open! Check now"),
        ("  Front door  ", "\tunlocked \n", "Front door. unlocked"),
        ("", "Only message", "Only message"),
        ("Only title", "   ", "Only title"),
        ("a" * 121, "Rest", "a" * 120 + ". Rest"),
        ("\u00a0Hi\u00a0", "", "\u00a0Hi\u00a0"),
        ("", "b" * 499 + "😀", "b" * 499),
        ("T", "c" * 1001, "T. " + "c" * 497),
    ]
    for title, message, expected in vectors:
        assert (await east("show_card", announce=True, title=title, message=message))[
            "ok"
        ]
        assert last(a, "cards")["announce"]["text"] == expected
    for override, expected in [
        ("   padded\n", "padded"),
        ("b" * 499 + "😀", "b" * 499),
    ]:
        await east("show_card", announce=True, title="Title", announce_text=override)
        assert last(a, "cards")["announce"]["text"] == expected
    print(
        "PASS spoken text matches the box vectors and an explicit override is trimmed and cut the same way"
    )

    with patch.object(
        hass.data["herald"]["speakers"], "play", new_callable=AsyncMock
    ) as play:
        for toggle in ({}, {"announce": False}):
            await action(
                hass, "show_card", title="Quiet", tts=speech.entity_id, **toggle
            )
            assert all(last(f, "cards") == {"title": "Quiet", **toggle} for f in (a, b))
        play.assert_not_awaited()
    print(
        "PASS show_card without announce omits the key, false sends false, and neither plays on speakers"
    )

    def writes():
        return [
            (m, p)
            for f in (a, b)
            for m, p, _ in f.calls
            if p not in {"events", "status", "settings"}
        ]

    before = writes()
    for fields in (
        {"title": "Title", "announce_text": "  "},
        {"image": {"key": "photo"}},
    ):
        try:
            await action(
                hass, "show_card", announce=True, tts=speech.entity_id, **fields
            )
        except ServiceValidationError as exc:
            assert str(exc) == "text is empty"
        else:
            raise AssertionError("empty speech accepted")
    assert writes() == before
    print(
        "PASS a blank announce text or a media-only spoken card is refused as text is empty before any request"
    )

    fields = dict(announce=True, title="Retry upload", tts=speech.entity_id)
    await east("show_card", **fields)
    path = "clips/" + last(a, "cards")["announce"]["clip"]
    for method, stage in (("GET", "check"), ("PUT", "upload")):
        before = len(b.seen("POST", "cards"))
        b.next[method, path] = (500, {"ok": False, "error": "store failed"})
        result = await action(hass, "show_card", **fields)
        assert result[x.device_id]["ok"] and result[y.device_id]["stage"] == stage
        assert (
            result[y.device_id]["error"] == "store failed"
            and len(b.seen("POST", "cards")) == before
        )
    print(
        "PASS a failed clip check or upload reports that box's error and posts nothing to it"
    )

    a.drops.add(("POST", "cards"))
    before = len(a.seen("POST", "cards"))
    reply = await east("show_card", announce=True, title="Lost reply")
    attempts = a.seen("POST", "cards")[before:]
    assert len(attempts) == 2 and attempts[0] == attempts[1] and reply["duplicate"]
    assert reply["job"] == a.jobs[attempts[0]["announce"]["request_id"]]
    a.next["POST", "cards"] = (409, {"ok": False, "error": "too many cards"})
    assert (await east("show_card", announce=True, title="Full"))[
        "error"
    ] == "too many cards"
    print(
        "PASS a lost spoken card reply is retried once with the same body and request id, and too many cards reaches the caller"
    )

    card = {
        "title": "Custom",
        "from": "Card",
        "category": "alarm",
        "style": {"duration": 0},
    }
    await east("announce", message="Added", show=True, card=card, **{"from": "Outer"})
    assert last(a)["card"] == {**card, "message": "Added"}
    print("PASS announce show keeps the given card fields and adds the message")

    from fake_herald import step

    flow = await hass.config_entries.flow.async_init(
        "herald", context={"source": "user"}
    )
    entry = (await step(hass, flow, {"next_step_id": "speakers"}))["result"]
    hass.config_entries.async_update_entry(
        entry,
        options={
            "default_tts": speech.entity_id,
            "default_language": "fr",
            "default_tts_options": {"speed": 1, "tone": "low"},
        },
    )
    with (
        patch(
            "homeassistant.components.tts.generate_media_source_id",
            return_value="fixture",
        ) as gen,
        patch(
            "homeassistant.components.tts.async_get_media_source_audio",
            new=AsyncMock(return_value=("wav", b"speech")),
        ),
    ):
        await east("announce", message="One")
        gen.assert_called_with(
            hass, "One", speech.entity_id, "fr", {"speed": 1, "tone": "low"}, False
        )
        await east(
            "show_card",
            announce=True,
            title="Two",
            language="en",
            options={"tone": "high"},
        )
        gen.assert_called_with(
            hass, "Two", speech.entity_id, "en", {"speed": 1, "tone": "high"}, False
        )
        await east("announce", message="Three", tts="tts.other")
        gen.assert_called_with(hass, "Three", "tts.other", None, None, False)
    print(
        "PASS calls without tts use the default voice, explicit language and options win"
    )

    for fields in (
        {"name": "My look", "style": {"opacity": 50, "transition_expand": "fade", "animation": "none",
                                      "camera_header": "overlay", "live_badge": "dot", "live_badge_color": "#FF5252",
                                      "padding": "compact", "camera_buttons": "on_focus", "wall_labels": "hide",
                                      "media_fit": "crop", "image_position": "left", "max_lines": 3,
                                      "text_align": "center", "progress_bar": "bottom",
                                      "chip_size": "large", "chip_padding": "roomy", "chip_gap": "compact"}},
        {"style": {"corner": "small"}},
    ):
        reply = await east("save_look", id="custom", **fields)
        assert reply["look"] == {
            "id": "custom",
            "name": fields.get("name", "custom"),
            "builtin": False,
            "style": fields["style"],
        }
    # Friendly pre-check refuses new style/display options on an older TV app without style_v2, while legacy calls still work.
    b.flags["style_v2"] = False
    await y.async_refresh()
    for svc, kwargs in (
        ("show_card", {"title": "Hi", "style": {"padding": "compact"}}),
        ("show_card", {"title": "Hi", "announce": True, "style": {"padding": "compact"}}),
        ("announce", {"message": "Hi", "card": {"title": "Hi", "style": {"padding": "compact"}}}),
        ("show_monitor", {"streams": [stream], "style": {"camera_header": "none"}}),
        ("save_look", {"id": "old_tv", "style": {"camera_buttons": "on_focus"}}),
        ("set_chip", {"id": "c1", "text": "Hi", "style": {"chip_size": "large"}}),
        ("set_display", {"clock_pill": True}),
        ("set_display", {"hud_close_visibility": "never"}),
        ("set_display", {"hud_on_card": "keep"}),
    ):
        res = (await action(hass, svc, device_id=y.device_id, **kwargs))[y.device_id]
        assert not res["ok"] and res["error"] == "Update the TV app to use the new style and display options", (svc, res)
    assert (await action(hass, "show_card", device_id=y.device_id, title="Legacy OK"))[y.device_id]["ok"]
    assert (await action(hass, "set_display", device_id=y.device_id, hud_close_visibility="briefly"))[y.device_id]["ok"]
    assert (await action(hass, "set_display", device_id=y.device_id, night_start="23:00", night_end="06:30:00"))[y.device_id]["ok"]
    assert b.settings["display"]["night_start"] == "23:00" and b.settings["display"]["night_end"] == "06:30"
    assert (await action(hass, "set_display", device_id=y.device_id, night_start="00:00", night_end="00:00"))[y.device_id]["ok"]
    assert b.settings["display"]["night_start"] == "00:00" and b.settings["display"]["night_end"] == "00:00"
    for bad_time in ("25:00", "22:30:15", "9pm", ""):
        try:
            await action(hass, "set_display", device_id=y.device_id, night_start=bad_time)
            assert False, f"expected invalid night_start {bad_time!r} to be rejected"
        except vol.Invalid:
            pass
    b.flags["style_v2"] = True
    await y.async_refresh()
    # Cached style_v2=True avoids an extra GET /v1/status round-trip before styled cards.
    status_before = len(a.seen("GET", "status"))
    assert (await east("show_card", title="Fast styled", style={"padding": "compact"}))["ok"]
    assert len(a.seen("GET", "status")) == status_before, "cached style_v2 should skip extra status GET"
    assert (await east("set_display", clock_pill=True, clock_date="short", clock_seconds=True,
                       chip_max_visible=8, chip_layout="column", hud_close_visibility="never",
                       hud_on_card="keep"))["ok"]
    assert a.settings["display"]["hud_on_card"] == "keep"
    assert (await east("set_chip", id="styled_chip", text="Door",
                       style={"chip_size": "large", "chip_padding": "roomy"}))["ok"]
    print("PASS style_v2 pre-check protects older TVs (including spoken cards) and uses cached status on updated TVs")
    # Friendly pre-check for style_v3 visual primitives (blur, surface, frame_accent, edge_glow, layout=edge_glow).
    b.flags["style_v3"] = False
    await y.async_refresh()
    for svc, kwargs in (
        ("show_card", {"title": "Hi", "style": {"blur": "soft"}}),
        ("show_card", {"title": "Hi", "style": {"surface": "gradient"}}),
        ("show_card", {"title": "Hi", "style": {"frame_accent": "brackets"}}),
        ("show_card", {"title": "Hi", "style": {"edge_glow": "frame"}}),
        ("show_card", {"title": "Hi", "style": {"layout": "edge_glow"}}),
        ("show_card", {"title": "Hi", "announce": True, "style": {"blur": "strong"}}),
        ("save_look", {"id": "old_tv_v3", "style": {"surface": "tinted"}}),
        ("set_chip", {"id": "c_v3", "text": "Hi", "style": {"blur": "soft", "surface": "gradient"}}),
    ):
        res = (await action(hass, svc, device_id=y.device_id, **kwargs))[y.device_id]
        assert not res["ok"] and "blur, surface, frame accent, or edge glow" in res["error"], (svc, res)
    # SF10: explicit step=False / confirm=False are stripped so older TVs without style_v3 succeed without raw 400.
    assert (await action(hass, "set_chip", device_id=y.device_id, id="legacy_btn", text="Door",
                         button={"id": "ack", "label": "Ack", "step": False, "confirm": False}))[y.device_id]["ok"]
    legacy_put = b.seen("PUT", "chips/legacy_btn")[-1]
    assert "step" not in legacy_put["button"] and "confirm" not in legacy_put["button"], legacy_put
    b.flags["style_v3"] = True
    await y.async_refresh()
    # SF11: 40-char dock title accepted by set_display (matches TV 40-code-point limit).
    title_40 = "A" * 40
    assert (await east("set_display", chip_dock_titles={"bottom_left": title_40}))["ok"]
    assert a.settings["display"]["chip_dock_titles"]["bottom_left"] == title_40
    # SF8: restore_settings sends replace=True on style_v3 TVs so restoring an older snapshot clears newer position maps.
    await east("set_display", chip_dock_titles={"bottom_left": None})
    await x.snapshot()
    pre_snap = x.snapshots[-1]["id"]
    await east("set_display", chip_dock_titles={"bottom_left": "Temporary Panel"})
    assert a.settings["display"]["chip_dock_titles"].get("bottom_left") == "Temporary Panel"
    assert (await east("restore_settings", snapshot=pre_snap))["ok"]
    assert a.settings["display"]["chip_dock_titles"] == {}, a.settings["display"]["chip_dock_titles"]
    # An older TV app refuses the rows of a grid, so a snapshot of a newer one leaves an empty choice out.
    a.settings["display"]["chip_grid_rows"] = {}
    await x.snapshot()
    a.flags["chip_grid_rows_v1"] = False
    await x.async_refresh()
    assert (await east("restore_settings", snapshot=x.snapshots[-1]["id"]))["ok"]
    assert "chip_grid_rows" not in a.seen("PUT", "settings")[-1]["display"], a.seen("PUT", "settings")[-1]
    a.settings["display"]["chip_grid_rows"] = {"top": "even"}
    await x.snapshot()
    refused = await east("restore_settings", snapshot=x.snapshots[-1]["id"])
    assert not refused["ok"] and "rows of a grid" in refused["error"], refused
    a.settings["display"]["chip_grid_rows"] = {}
    a.flags["chip_grid_rows_v1"] = True
    await x.async_refresh()
    assert (await east("show_card", title="V3 card",
                       style={"blur": "soft", "surface": "gradient", "frame_accent": "brackets", "edge_glow": "top"}))["ok"]
    assert (await east("set_chip", id="c_v3_ok", text="Hi", style={"blur": "soft", "surface": "tinted"}))["ok"]
    print("PASS style_v3 pre-check protects older TVs and forwards all 4 visual primitives on updated TVs")
    card_type = {"title_font": "google:Rubik:300", "title_font_weight": "medium", "title_text_scale": 85,
                 "body_font": "system:serif", "body_text_scale": 125, "body_font_weight": "inherit",
                 "button_font": "mono", "button_font_weight": "black", "button_text_scale": 110}
    chip_type = {"chip_font": "inherit", "chip_font_weight": "light", "chip_text_scale": 95}
    for supported in (False, True):
        b.flags["typography_v1"] = supported
        await y.async_refresh()
        for svc, args, style in (
            ("show_card", {"title": "书籍", "message": "مكتبة"}, card_type),
            ("show_monitor", {"streams": [stream]}, {"title_font": "inherit"}),
            ("set_chip", {"id": "type", "text": "Café"}, chip_type),
            ("save_look", {"id": "type", "name": "Type"}, {**card_type, **chip_type}),
        ):
            res = (await action(hass, svc, device_id=y.device_id, style=style, **args))[y.device_id]
            assert res["ok"] is supported, (svc, res)
            if not supported:
                assert "individual typography" in res["error"], res
    assert b.seen("POST", "cards")[-1]["style"] == card_type
    assert b.seen("PUT", "chips/type")[-1]["style"] == chip_type
    assert b.seen("PUT", "looks/type")[-1]["style"] == {**card_type, **chip_type}
    for svc, args in (
        ("show_card", {"style": {"body_text_scale": True}}),
        ("show_monitor", {"streams": [stream], "style": {"button_text_scale": 124}}),
        ("set_chip", {"id": "bad", "text": "Bad", "style": {"title_font": "mono"}}),
        ("set_chip", {"id": "bad", "text": "Bad", "style": {"chip_font_weight": "heavy"}}),
        ("save_look", {"id": "bad", "style": {"title_font": "https://fixture.invalid/raw"}}),
        ("save_look", {"id": "bad", "style": {"button_text_scale": "110"}}),
        ("announce", {"message": "Test", "card": {"style": {"title_text_scale": 130}}}),
    ):
        try:
            await action(hass, svc, device_id=y.device_id, **args)
        except vol.Invalid:
            continue
        raise AssertionError((svc, args))
    print("PASS individual typography editors, strict validation and capability checks across actions")
    mask = "pt1:" + "1b" * 144
    details = {"pattern": "custom", "pattern_tile": mask, "pattern_color": "#FFFF92", "pattern_spacing": "wide",
               "pattern_opacity": 15, "stripe": "bottom", "stripe_color": "auto", "stripe_width": "double"}
    light = {"background_effect": "chase", "effect_motion": "slow", "effect_strength": 70, "button_style": "neon",
             "effect_color": "#FF4488", "effect_highlight_color": "#FFF2AD"}
    for supported in (False, True):
        b.flags["surface_detail_v1"] = supported
        await y.async_refresh()
        for svc, args in (
            ("show_card", {"title": "Visitor", "style": details}),
            ("show_card", {"title": "Visitor", "look": "lunar-tide"}),
            ("show_monitor", {"streams": [stream], "style": {"pattern": "grid"}}),
            ("set_chip", {"id": "paper", "text": "Mail", "style": details}),
            ("save_look", {"id": "paper", "name": "Paper", "style": details}),
            ("set_display", {"chip_look": "mint-grid"}),
            ("show_card", {"title": "Washer", "style": light}),
            ("show_card", {"title": "Washer", "style": {"effect_motion": "still"}}),
            ("show_monitor", {"streams": [stream], "style": {"button_style": "glass"}}),
            ("save_look", {"id": "lit", "name": "Lit", "style": light}),
            ("set_chip", {"id": "night", "text": "On", "look": "marquee"}),
            ("set_display", {"chip_look": "northern-lights"}),
            *(("show_card", {"title": "Light", "look": look})
              for look in ("prism", "golden-hour", "after-rain", "ridgeline", "soundcheck", "atlas", "orbit", "weave", "aurora-glass",
                           "tidal-glass", "fluted-glass", "glass-orchid", "liquid-pearl", "levitate")),
            *(("show_card", {"title": "Color", "style": {"background_effect": effect, "effect_color": "#11AA77"}})
              for effect in ("landscape", "equalizer", "contours", "orbit", "weave", "aurora_glass",
                             "ripples", "fluted", "bloom", "liquid", "layers")),
            *(("show_card", {"title": "Resize", "style": {"effect_scale": size}}) for size in (40, 110, 600)),
            ("show_card", {"title": "Centered", "look": "glass-orchid",
                           "style": {"effect_x": 50, "effect_y": 0, "effect_scale": 360}}),
            ("set_chip", {"id": "stamp", "text": "On", "style": {"pattern": "custom", "pattern_mode": "single",
                "pattern_scale": 600, "pattern_x": -1, "pattern_y": 100}}),
            ("show_card", {"title": "Reset", "style": {"effect_highlight_color": "auto"}}),
            ("show_card", {"title": "Tint", "style": {"effect_highlight_color": "#80FFF2AD"}}),
            *(("show_card", {"title": "Light", "style": {"button_style": face}})
              for face in ("glass", "neon", "cut", "keycap", "ticket")),
        ):
            res = (await action(hass, svc, device_id=y.device_id, **args))[y.device_id]
            assert res["ok"] is supported, (svc, res)
            if not supported:
                assert "patterns and stripes" in res["error"], res
        for face in ("solid", "raised", "outline", "underline"):
            result = await action(hass, "show_card", device_id=y.device_id, title="Plain", style={"button_style": face})
            assert result[y.device_id]["ok"], result
    assert b.seen("PUT", "looks/lit")[-1]["style"] == light
    print("PASS light and button capabilities, original Free styles on older receivers")
    assert b.seen("PUT", "chips/paper")[-1]["style"] == details
    assert b.seen("PUT", "looks/paper")[-1]["style"] == details
    # Exercise the public examples as copied, replacing only the local notify target.
    docs = (Path(__file__).parents[2] / "docs/EXAMPLES.md").read_text()
    section = docs.split("## Try the new Looks\n", 1)[1].split("\n## ", 1)[0]
    lights = docs.split("## Try moving light and buttons\n", 1)[1].split("\n## ", 1)[0]
    snippets = [yaml.safe_load(s.split("\n```", 1)[0])
                for group in (section, lights) for s in group.split("```yaml\n")[1:]]
    assert [s["action"] for s in snippets] == ["herald.show_card", "herald.set_chip"] + ["herald.show_card"] * 3
    notify = er.async_get(hass).async_get_entity_id("notify", "herald", f"{y.entry.unique_id}_notify")
    assert notify
    for sample in snippets:
        data = sample["data"]
        assert data.pop("entity_id") == "notify.living_room_tv"
        result = await action(hass, sample["action"].split(".")[1], entity_id=notify, **data)
        assert list(result) == [y.device_id] and result[y.device_id]["ok"], result
    assert b.seen("PUT", "chips/laundry")[-1]["style"] == snippets[1]["data"]["style"]
    example, aurora, panes = b.seen("POST", "cards")[-3:]
    assert panes["look"] == "levitate" and panes["style"] == snippets[4]["data"]["style"]
    assert panes["style"]["effect_scale"] == 110 and panes["style"]["effect_motion"] == "slow"
    assert aurora["look"] == "aurora-glass" and aurora["style"] == snippets[3]["data"]["style"]
    assert aurora["style"]["effect_highlight_color"] == "#AA98FF"
    assert example["look"] == "northern-lights" and example["style"] == snippets[2]["data"]["style"]
    assert [(btn["id"], btn["action"]) for btn in example["buttons"]] == [("done", "event"), ("dismiss", "dismiss")]
    placement = docs.split("## Move the artwork\n", 1)[1].split("\n## ", 1)[0]
    api = (Path(__file__).parents[2] / "docs/API.md").read_text()
    api_section = api.split("### Position effects and patterns\n", 1)[1].split("\n### ", 1)[0]
    bodies = [json.loads(block.split("\n```", 1)[0]) for block in api_section.split("```json\n")[1:]]
    samples = [yaml.safe_load(block.split("\n```", 1)[0]) for block in placement.split("```yaml\n")[1:]]
    assert len(samples) == 2 and [body["id"] for body in bodies] == ["movie", "ready", "parcel"]
    for doc, request in zip(samples, bodies[1:], strict=True):
        assert doc["action"] == "herald.show_card"
        data = doc["data"]
        assert data.pop("entity_id") == "notify.living_room_tv"
        assert data == {**request, "style": {**request["style"], "sound": "none", "audio_focus": "none"}}
        result = await action(hass, "show_card", entity_id=notify, **data)
        assert list(result) == [y.device_id] and result[y.device_id]["ok"], result
        assert b.seen("POST", "cards")[-1]["style"] == data["style"]
    print("PASS documented Look, chip and moving light examples reach only the chosen TV")
    print("PASS full-card light and single motif examples match the API and send the documented style")
    await y.snapshot()
    detail_snapshot = y.snapshots[-1]["id"]
    b.flags["surface_detail_v1"] = False
    await y.async_refresh()
    denied = (await action(hass, "restore_settings", device_id=y.device_id, snapshot=detail_snapshot))[y.device_id]
    assert not denied["ok"] and "patterns and stripes" in denied["error"], denied
    b.flags["surface_detail_v1"] = True
    await y.async_refresh()
    for bad in ({"pattern_tile": mask + "\n"}, {"pattern_tile": "pt1:" + "5" * 288},
                {"pattern_tile": True}, {"pattern_tile": mask[:-1]}, {"pattern": "zigzag"}, {"stripe_color": "bad"}, {"pattern_spacing": "narrow"},
                {"stripe_width": "wide"}, {"pattern_opacity": 7}, {"pattern_opacity": False},
                {"pattern_opacity": 10.2}, {"stripe": "center"}, {"effect_motion": "fast"},
                {"pattern_x": -2}, {"pattern_y": 101}, {"pattern_mode": "tile"}, {"pattern_scale": 75},
                {"effect_x": 0.5}, {"effect_y": False}, {"effect_scale": True}, {"effect_scale": 30}, {"effect_scale": 75}, {"effect_scale": 610},
                {"effect_color": "#FCE"}, {"effect_highlight_color": "red"}, {"effect_strength": 74}, {"effect_strength": True}, {"background_effect": "moon"},
                {"button_style": "other"}):
        try:
            await action(hass, "show_card", device_id=y.device_id, title="Invalid", style=bad)
        except vol.Invalid:
            continue
        raise AssertionError(bad)
    print("PASS patterns and stripes, named Look support, older TV guidance and strict validation")
    stops = {"surface": "radial", "gradient_stops": "#02456A@0,auto@42,#80211818@95"}
    for supported in (False, True):
        b.flags["gradient_stops_v1"] = supported
        await y.async_refresh()
        for svc, args in (("show_card", {"title": "Sky"}), ("show_monitor", {"streams": [stream]}),
                          ("set_chip", {"id": "grad", "text": "Sky"}), ("save_look", {"id": "sky", "name": "Sky"})):
            res = (await action(hass, svc, device_id=y.device_id, style=stops, **args))[y.device_id]
            assert res["ok"] is supported, (svc, res)
            if not supported:
                assert "Update the TV app to use custom gradient stops" in res["error"], res
    assert b.seen("POST", "cards")[-1]["style"] == stops
    for bad in ("auto@0,auto@0,auto@90", "red@0,auto@2,auto@100", "auto@0,auto@05,auto@99"):
        try:
            await action(hass, "set_chip", id="bad", text="Bad", style={"gradient_stops": bad})
            assert False, bad
        except vol.Invalid:
            pass
    # Second-set sculpted Looks, Cobalt #B73520 vermilion recolor, and look_motifs_v1 capability gating
    cobalt_vermilion = {"motif": "cobalt", "background": "#B73520"}
    for supported in (False, True):
        b.flags["look_motifs_v1"] = supported
        await y.async_refresh()
        for svc, args in (
            ("show_card", {"title": "Cobalt Vermilion", "look": "cobalt", "style": {"background": "#B73520"}}),
            ("set_chip", {"id": "cob", "text": "Cobalt", "style": cobalt_vermilion}),
            ("save_look", {"id": "cobalt_vermilion", "name": "Cobalt Vermilion", "style": cobalt_vermilion}),
            ("set_display", {"chip_layout": "look"}),
        ):
            res = (await action(hass, svc, device_id=y.device_id, **args))[y.device_id]
            assert res["ok"] is supported, (svc, supported, res)
            if not supported:
                assert "sculpted Look motifs" in res["error"], res
    assert b.seen("POST", "cards")[-1]["look"] == "cobalt"
    assert b.seen("POST", "cards")[-1]["style"]["background"] == "#B73520"
    for bad in ({"motif": "unknown"}, {"motif_color": "red"}, {"motif_motion": "fast"}, {"motif_navigation": "spin"}):
        try:
            await action(hass, "show_card", device_id=y.device_id, title="Bad Motif", style=bad)
            assert False, bad
        except vol.Invalid:
            pass
    print("PASS second-set sculpted Looks, Cobalt #B73520 recolor, look_motifs_v1 gating and validation")
    print("PASS custom gradient stops reach updated TVs and fail safely on old TVs")
    # Camera icon button options (PLAN-20261209-camera-icons-and-rtsp-setup T09) need style_v4.
    b.flags["style_v4"] = False
    await y.async_refresh()
    for svc, kwargs in (
        ("show_card", {"title": "Hi", "style": {"camera_icon_opacity": 40}}),
        ("show_card", {"title": "Hi", "style": {"camera_icon_buttons": "top_end"}}),
        ("show_monitor", {"streams": [stream], "style": {"camera_icon_buttons": "bar"}}),
        ("save_look", {"id": "old_tv_v4", "style": {"camera_icon_buttons": "bottom_start"}}),
    ):
        res = (await action(hass, svc, device_id=y.device_id, **kwargs))[y.device_id]
        assert not res["ok"] and res["error"] == "Update the TV app to use camera icon button options", (svc, res)
    b.flags["style_v4"] = True
    await y.async_refresh()
    assert (await action(hass, "show_card", device_id=y.device_id, title="Icons",
                         style={"camera_icon_buttons": "bottom_start", "camera_icon_opacity": 40}))[y.device_id]["ok"]
    sent = b.seen("POST", "cards")[-1]
    assert sent["style"]["camera_icon_buttons"] == "bottom_start" and sent["style"]["camera_icon_opacity"] == 40, sent
    for bad in ({"camera_icon_opacity": 101}, {"camera_icon_buttons": "left"}):
        try:
            await action(hass, "show_card", device_id=y.device_id, title="Bad", style=bad)
            assert False, f"expected invalid style {bad!r} to be rejected"
        except vol.Invalid:
            pass
    print("PASS style_v4 pre-check protects older TVs and forwards camera icon button options on updated TVs")
    # A mixed group receives one request each. Older TVs keep focus-only icons.
    b.flags.pop("floating_icons_v1")
    await y.async_refresh()
    floating = {"camera_buttons": "floating", "camera_icon_buttons": "bottom_start", "camera_icon_opacity": 0}
    icons = [{"id": "expand", "action": "expand", "icon": "mdi:fullscreen"},
             {"id": "dismiss", "action": "dismiss", "icon": "mdi:close"}]
    for svc, path, source in (("show_card", "cards", {"video": {"url": stream}}),
                              ("show_monitor", "monitors", {"streams": [stream]})):
        before = [len(fake.seen("POST", path)) for fake in (a, b)]
        replies = await action(hass, svc, id="mixed", style=floating, buttons=icons, **source)
        assert replies[x.device_id]["ok"] and replies[y.device_id]["ok"], replies
        for fake, visibility, old in zip((a, b), ("floating", "on_focus"), before):
            assert len(fake.seen("POST", path)) == old + 1
            assert fake.seen("POST", path)[-1]["style"] == dict(floating, camera_buttons=visibility)
    assert floating["camera_buttons"] == "floating"
    denied = (await action(hass, "save_look", device_id=y.device_id, style=floating,
                           name="Float", id="test_float"))[y.device_id]
    assert not denied["ok"] and "0.8.0" in denied["error"] and not b.seen("PUT", "looks/test_float")
    b.flags["floating_icons_v1"] = True
    await y.async_refresh()
    print("PASS floating camera icons adapt per TV without downgrading saved Looks")
    # Colours with alpha (PLAN-20261209-button-color-alpha T03) need style_v5.
    b.flags["style_v5"] = False
    await y.async_refresh()
    for svc, kwargs in (
        ("show_card", {"title": "Hi", "style": {"text_color": "#80FFFFFF"}}),
        ("show_card", {"title": "Hi", "buttons": [{"id": "x", "label": "X", "style": {"focus_background": "#4D000000"}}]}),
        ("show_card", {"title": "Hi", "metrics": [{"label": "Power", "value": 3, "color": "#CC00FF00"}]}),
        ("show_monitor", {"streams": [stream], "style": {"button_background": "#00000000"}}),
        ("set_chip", {"id": "pattern_alpha", "text": "A", "style": {"pattern_color": "#ABFFFF92"}}),
        ("save_look", {"id": "old_tv_v5", "style": {"background": "#80112233"}}),
        ("set_chip", {"id": "c_alpha", "text": "A", "color": "#80FF0000"}),
        ("set_display", {"tint_color": "#4D000000"}),
    ):
        res = (await action(hass, svc, device_id=y.device_id, **kwargs))[y.device_id]
        assert not res["ok"] and res["error"] == "Update the TV app to use colors with alpha", (svc, res)
    assert (await action(hass, "show_card", device_id=y.device_id, title="Solid",
                         style={"text_color": "#FFFFFF"}))[y.device_id]["ok"]
    assert (await action(hass, "show_card", device_id=y.device_id, title="Hash",
                         message="#DEADBEEF"))[y.device_id]["ok"], "message text is not a colour"
    b.flags["style_v5"] = True
    await y.async_refresh()
    assert (await action(hass, "show_card", device_id=y.device_id, title="Alpha",
                         style={"text_color": "#80FFFFFF", "button_focus_background": "#66FFFFFF"}))[y.device_id]["ok"]
    sent = b.seen("POST", "cards")[-1]
    assert sent["style"]["text_color"] == "#80FFFFFF" and sent["style"]["button_focus_background"] == "#66FFFFFF", sent
    assert (await action(hass, "set_display", device_id=y.device_id, tint_color="#4D000000"))[y.device_id]["ok"]
    for svc, bad in (("set_display", {"tint_color": "#FFFFFFF"}), ("set_chip", {"id": "c_bad", "text": "B", "on_color": "#GG000000"})):
        try:
            await action(hass, svc, device_id=y.device_id, **bad)
            assert False, f"expected invalid colour {bad!r} to be rejected"
        except vol.Invalid:
            pass
    print("PASS style_v5 pre-check protects older TVs and forwards colors with alpha on updated TVs")
    # restore_settings checks style_v5 too when the snapshot holds a colour with alpha.
    await y.snapshot()
    alpha_snap = y.snapshots[-1]
    assert alpha_snap["settings"]["display"]["tint_color"] == "#4D000000", alpha_snap["settings"]["display"]
    assert (await action(hass, "set_display", device_id=y.device_id, tint_color="#000000"))[y.device_id]["ok"]
    await y.snapshot()
    solid_snap = y.snapshots[-1]
    assert solid_snap["id"] != alpha_snap["id"] and solid_snap["settings"]["display"]["tint_color"] == "#000000"
    b.flags["style_v5"] = False
    await y.async_refresh()
    puts = len(b.seen("PUT", "settings"))
    res = (await action(hass, "restore_settings", device_id=y.device_id, snapshot=alpha_snap["id"]))[y.device_id]
    assert not res["ok"] and res["error"] == "Update the TV app to use colors with alpha", res
    assert len(b.seen("PUT", "settings")) == puts and b.settings["display"]["tint_color"] == "#000000"
    # good-test: 2026-12-13 — palette support must preserve settings on older TVs.
    assert (await action(hass, "restore_settings", device_id=y.device_id, snapshot=solid_snap["id"]))[y.device_id]["ok"]
    b.flags["style_v5"] = True
    await y.async_refresh()
    assert (await action(hass, "restore_settings", device_id=y.device_id, snapshot=alpha_snap["id"]))[y.device_id]["ok"]
    assert b.settings["display"]["tint_color"] == "#4D000000", b.settings["display"]
    print("PASS restore_settings refuses a snapshot with alpha colors on TVs without style_v5 and restores it on updated TVs")
    # Stored styles must survive a round trip. Never send a partial downgrade to an old TV.
    cases = (
        ("typography_v1", card_type, "individual typography"),
        ("floating_icons_v1", floating, "corner icons"),
        ("gradient_stops_v1", {"gradient_stops": "#001122@0,#334455@100"}, "gradient stops"),
        ("focus_ring_v1", {"focus_ring": "large"}, "focus_ring"),
        ("card_width_v1", {"width": 40}, "exact card width"),
        ("button_border_v1", {"button_border_color": "#4FC3F7"}, "button borders"),
        ("focus_hold_v1", {"focus_while_shown": True}, "pause playback"),
        ("style_v4", {"camera_icon_buttons": "top_end"}, "camera icon"),
        ("style_v3", {"surface": "sweep"}, "surface"),
        ("style_v2", {"chip_padding": "compact"}, "new style"),
        ("chip_actions_v1", {"chip_tooltip_size": "large"}, "chip actions"),
        ("surface_detail_v1", {"background_effect": "aurora_glass"}, "patterns"),
    )
    for group, (flag, style, reason) in (
        (group, case) for group in ("looks", "categories") for case in cases
    ):
        parts = solid_snap["settings"][group]
        parts.append({"id": "archived", "name": "Archived", "style": style})
        b.flags[flag] = False
        await y.async_refresh()
        puts = len(b.seen("PUT", "settings"))
        denied = (await action(hass, "restore_settings", device_id=y.device_id, snapshot=solid_snap["id"]))[y.device_id]
        assert not denied["ok"] and reason in denied["error"], denied
        assert len(b.seen("PUT", "settings")) == puts
        assert parts.pop()["style"] == style
        b.flags[flag] = True
        await y.async_refresh()
    print("PASS incompatible category and Look snapshots stop before writes for 12 TV capabilities")
    # Doorbell answer mode T03: focus_while_shown needs focus_hold_v1; select_monitor_feed needs monitor_select_v1.
    assert (await action(hass, "show_card", device_id=y.device_id, title="Door",
                         style={"audio_focus": "pause", "focus_while_shown": True}))[y.device_id]["ok"]
    assert b.seen("POST", "cards")[-1]["style"]["focus_while_shown"] is True, b.seen("POST", "cards")[-1]
    b.flags["focus_hold_v1"] = False
    await y.async_refresh()
    posts = len(b.seen("POST", "cards"))
    res = (await action(hass, "show_card", device_id=y.device_id, title="Door",
                        style={"audio_focus": "pause", "focus_while_shown": True}))[y.device_id]
    assert not res["ok"] and res["error"] == "update the TV app to pause playback while a card is shown", res
    assert len(b.seen("POST", "cards")) == posts
    monitors = len(b.seen("POST", "monitors"))
    res = (await action(hass, "show_monitor", device_id=y.device_id, id="front", urls=["rtsp://fixture.invalid/a"],
                        style={"focus_while_shown": True}))[y.device_id]
    assert not res["ok"] and res["error"] == "update the TV app to pause playback while a card is shown", res
    assert len(b.seen("POST", "monitors")) == monitors
    # An explicit false is refused the same way, so old TVs never answer 400 bad style.
    res = (await action(hass, "show_card", device_id=y.device_id, title="Door",
                        style={"focus_while_shown": False}))[y.device_id]
    assert not res["ok"] and res["error"] == "update the TV app to pause playback while a card is shown", res
    assert len(b.seen("POST", "cards")) == posts
    res = (await action(hass, "save_look", device_id=y.device_id, id="answer",
                        style={"focus_while_shown": True}))[y.device_id]
    assert not res["ok"] and res["error"] == "update the TV app to pause playback while a card is shown", res
    assert not b.seen("PUT", "looks/answer"), b.seen("PUT", "looks/answer")
    b.flags["focus_hold_v1"] = True
    await y.async_refresh()
    res = (await action(hass, "select_monitor_feed", device_id=y.device_id, id="front", index=1))[y.device_id]
    assert res["ok"] and res["stream_index"] == 1, res
    assert b.seen("POST", "monitors/front/select")[-1] == {"index": 1}, b.seen("POST", "monitors/front/select")
    assert (await action(hass, "select_monitor_feed", device_id=y.device_id, index=0))[y.device_id]["ok"]
    assert b.seen("POST", "monitors/monitor/select")[-1] == {"index": 0}
    try:
        await action(hass, "select_monitor_feed", device_id=y.device_id, id="front", index=16)
        assert False, "expected index 16 to be rejected"
    except vol.Invalid:
        pass
    b.flags["pro"] = False
    await y.async_refresh()
    selects = len(b.seen("POST", "monitors/front/select"))
    res = (await action(hass, "select_monitor_feed", device_id=y.device_id, id="front", index=1))[y.device_id]
    assert not res["ok"] and res["error"] == "Herald Pro required for switching monitor feeds", res
    assert len(b.seen("POST", "monitors/front/select")) == selects
    b.flags["pro"] = True
    await y.async_refresh()
    b.flags["monitor_select_v1"] = False
    await y.async_refresh()
    selects = len(b.seen("POST", "monitors/front/select"))
    res = (await action(hass, "select_monitor_feed", device_id=y.device_id, id="front", index=1))[y.device_id]
    assert not res["ok"] and res["error"] == "update the TV app to switch monitor feeds from Home Assistant", res
    assert len(b.seen("POST", "monitors/front/select")) == selects
    b.flags["monitor_select_v1"] = True
    await y.async_refresh()
    print("PASS focus_while_shown and select_monitor_feed (Pro)")
    # PLAN-20261209-reliability-pack T02: remote shortcut sensor and shortcut_off repair.
    from custom_components.herald import const as herald_const
    from custom_components.herald.binary_sensor import ShortcutFlag, async_setup_entry as setup_flags
    from homeassistant.helpers import issue_registry as ir

    async def flags_for():
        added = []
        await setup_flags(hass, x.entry, added.extend)
        return [e for e in added if isinstance(e, ShortcutFlag)]

    await x.async_refresh()
    assert await flags_for() == [], "no sensor without remote_shortcut"
    issue_id = x.shortcut_issue_id()
    shortcut = {"enabled": True, "bound": True, "mode": "hold_back", "target": "hud", "filtering": True}
    a.flags["remote_shortcut"] = dict(shortcut)
    herald_const.SHORTCUT_OFF_AFTER = 0
    try:
        await x.async_refresh()
        (flag,) = await flags_for()
        assert flag.available and flag.is_on is True
        assert flag.extra_state_attributes == {"mode": "hold_back", "target": "hud", "enabled": True,
                                               "bound": True, "filtering": True}
        assert ir.async_get(hass).async_get_issue("herald", issue_id) is None
        a.flags["remote_shortcut"] = {**shortcut, "bound": False, "filtering": False}
        await x.async_refresh()
        assert flag.is_on is False
        issue = ir.async_get(hass).async_get_issue("herald", issue_id)
        assert issue is not None and issue.translation_key == "shortcut_off" and issue.is_fixable is False
        # A provider-less shortcut on a Remote shortcut edition receiver is Herald's own service.
        assert issue.data == {"entry_id": x.entry.entry_id, "provider": "builtin"}
        a.flags["screen_on"] = False
        x.shortcut_off_since = None
        ir.async_delete_issue(hass, "herald", issue_id)
        await x.async_refresh()
        assert ir.async_get(hass).async_get_issue("herald", issue_id) is None, "screen off raises nothing"
        a.flags["screen_on"] = True
        a.flags["remote_shortcut"] = {**shortcut, "mode": "off", "bound": False}
        await x.async_refresh()
        assert not flag.available
        assert ir.async_get(hass).async_get_issue("herald", issue_id) is None
        # A learned key needs the service too, with the classic mode off (Free turns it off for the key).
        a.flags["remote_shortcut"] = {**shortcut, "mode": "off", "bound": False, "keys": 1, "active": 1}
        await x.async_refresh()
        assert flag.available and flag.is_on is False
        assert ir.async_get(hass).async_get_issue("herald", issue_id) is not None, "learned key raises the repair"
        a.flags["remote_shortcut"] = {**shortcut, "mode": "off", "bound": False, "keys": 1, "active": 0}
        await x.async_refresh()
        assert not flag.available, "a stored key that cannot run (Free event) does not need the service"
        assert ir.async_get(hass).async_get_issue("herald", issue_id) is None
        a.flags["remote_shortcut"] = {**shortcut, "enabled": False}
        await x.async_refresh()
        assert ir.async_get(hass).async_get_issue("herald", issue_id) is not None
        del a.flags["remote_shortcut"]
        await x.async_refresh()
        assert ir.async_get(hass).async_get_issue("herald", issue_id) is None, "field gone clears the repair"
    finally:
        herald_const.SHORTCUT_OFF_AFTER = 120
        a.flags.pop("remote_shortcut", None)
        a.flags["screen_on"] = True
    print("PASS remote shortcut sensor and shortcut_off repair")
    print("PASS shortcut_off repair and sensor also cover learned remote keys with the classic mode off")
    # PLAN-20261215-remote-keys-addon T06: provider attribute, add-on consent gating, Play repair-only recovery
    # and a shortcut repair that reads the TV first and confirms the service is bound before it succeeds.
    from custom_components.herald import adb_updater as shortcut_adb, repairs as herald_repairs
    from custom_components.herald.repairs import async_create_fix_flow as shortcut_fix_flow

    def shortcut_issue():
        return ir.async_get(hass).async_get_issue("herald", issue_id)

    addon_off = {"enabled": False, "bound": False, "mode": "hold_back", "target": "hud", "filtering": False,
                 "keys": 0, "active": 0, "provider": "addon"}
    addon_on = {**addon_off, "enabled": True, "bound": True, "filtering": True}
    saved_options = dict(x.entry.options or {})
    saved_edition = a.flags.get("edition")
    verify_delay = herald_repairs.SHORTCUT_VERIFY_DELAY_S
    assert (herald_repairs.SHORTCUT_VERIFY_ATTEMPTS, verify_delay) == (8, 1.0), "8 checks, 1 s apart"
    herald_const.SHORTCUT_OFF_AFTER = 0
    herald_repairs.SHORTCUT_VERIFY_DELAY_S = 0
    try:
        # Receivers from before the add-on report no provider: the attributes keep their exact shape.
        a.flags["remote_shortcut"] = dict(shortcut)
        await x.async_refresh()
        (flag,) = await flags_for()
        assert flag.extra_state_attributes == {"mode": "hold_back", "target": "hud", "enabled": True,
                                               "bound": True, "filtering": True}
        # A Play TV with a freshly installed add-on: provider shows, and its default mode raises nothing.
        a.flags["edition"] = "play"
        a.flags["remote_keys_v1"] = True
        a.flags["remote_shortcut"] = dict(addon_off)
        await x.async_refresh()
        assert flag.extra_state_attributes == {"mode": "hold_back", "target": "hud", "enabled": False,
                                               "bound": False, "filtering": False, "provider": "addon"}
        assert flag.available and flag.is_on is False
        await x.async_refresh()
        assert shortcut_issue() is None, "an add-on never turned on waits for the person's consent"
        # Seen on once, then off: due. Play ignores ADB update options, so it is not fixable yet.
        a.flags["remote_shortcut"] = dict(addon_on)
        await x.async_refresh()
        assert flag.is_on is True and shortcut_issue() is None
        hass.config_entries.async_update_entry(
            x.entry, options={**saved_options, "adb_update_enabled": True, "adb_restart_enabled": True}
        )
        await hass.async_block_till_done()
        a.flags["remote_shortcut"] = dict(addon_off)
        await x.async_refresh()
        issue = shortcut_issue()
        assert issue is not None and issue.translation_key == "shortcut_off" and issue.is_fixable is False
        # Repair-only recovery makes it fixable at once, without any APK update option.
        hass.config_entries.async_update_entry(
            x.entry, options={**saved_options, "adb_recovery_enabled": True, "adb_port": 5557}
        )
        await hass.async_block_till_done()
        issue = shortcut_issue()
        assert issue.is_fixable is True and issue.translation_key == "shortcut_off_fix"
        assert issue.data == {"entry_id": x.entry.entry_id, "provider": "addon"}, issue.data
        addon_issue_data = dict(issue.data)

        enabled, refreshed, bind_at = [], [], {"n": None, "to": addon_on}
        plain_refresh = x.async_refresh

        async def tracked_refresh():
            refreshed.append(len(enabled))
            if bind_at["n"] is not None and len(refreshed) == bind_at["n"]:
                a.flags["remote_shortcut"] = dict(bind_at["to"])  # Android binds the service a moment later
            await plain_refresh()

        async def enable_shortcut(*args, **kwargs):
            enabled.append((args[1:], kwargs))

        async def run_fix(data=None):
            enabled.clear()
            refreshed.clear()
            # Home Assistant hands the flow the issue's data as it was when the repair was opened.
            repair = await shortcut_fix_flow(hass, issue_id, dict(data or addon_issue_data))
            repair.hass = hass
            return await repair.async_step_init({})

        with patch.object(shortcut_adb, "ensure_adb_key", AsyncMock(return_value=("/tmp/adbkey", None))), \
                patch.object(shortcut_adb, "enable_shortcut_over_adb", AsyncMock(side_effect=enable_shortcut)), \
                patch.object(x, "async_refresh", tracked_refresh):
            # Live read first, then the add-on's service over ADB, then one poll still off, then bound.
            # Opening via RepairsFlowManager must render the form without refreshing or calling ADB.
            from homeassistant.components.repairs.issue_handler import RepairsFlowManager

            sc_mgr = RepairsFlowManager(hass)
            opened_sc = await sc_mgr.async_init("herald", context={"issue_id": issue_id})
            assert opened_sc["type"] == "form" and opened_sc["errors"] == {}, opened_sc
            assert refreshed == [] and enabled == [], (refreshed, enabled)
            sc_mgr.async_abort(opened_sc["flow_id"])

            bind_at["n"] = 3
            result = await run_fix()
            assert result["type"] == "create_entry", result
            assert refreshed == [0, 1, 1], refreshed
            assert enabled == [(("127.0.0.1", 5557, "/tmp/adbkey"), {"provider": "addon"})], enabled
            assert shortcut_issue() is None, "the bound status clears the repair"
            # Android never binds it: 8 more reads, then still_off.
            a.flags["remote_shortcut"] = dict(addon_off)
            await plain_refresh()
            assert shortcut_issue() is not None
            bind_at["n"] = None
            result = await run_fix()
            assert result["type"] == "form" and result["errors"] == {"base": "still_off"}, result
            assert refreshed == [0] + [1] * 8, refreshed
            assert [kw for _, kw in enabled] == [{"provider": "addon"}]
            # Unknown, or missing on a Play TV: refuse before any ADB.
            for unknown in ({**addon_off, "provider": "other"},
                            {k: v for k, v in addon_off.items() if k != "provider"}):
                a.flags["remote_shortcut"] = unknown
                result = await run_fix()
                assert result["type"] == "abort" and result["reason"] == "unknown_provider", result
                assert enabled == [] and refreshed == [0], (enabled, refreshed)
            # Remote shortcut edition receivers from before the add-on name none: Herald's own shortcut,
            # repaired under that edition's own ADB permission (updates with restarts).
            a.flags["edition"] = "remote_shortcut"
            hass.config_entries.async_update_entry(
                x.entry, options={**saved_options, "adb_update_enabled": True, "adb_restart_enabled": True,
                                  "adb_port": 5557}
            )
            await hass.async_block_till_done()
            builtin_issue_data = {"entry_id": x.entry.entry_id, "provider": "builtin"}
            bind_at.update(n=2, to=shortcut)
            result = await run_fix(builtin_issue_data)
            assert result["type"] == "create_entry", result
            assert [kw for _, kw in enabled] == [{"provider": "builtin"}], enabled
            hass.config_entries.async_update_entry(
                x.entry, options={**saved_options, "adb_recovery_enabled": True, "adb_port": 5557}
            )
            await hass.async_block_till_done()
            # Already back on when the repair runs: nothing to do over ADB.
            a.flags["edition"] = "play"
            a.flags["remote_shortcut"] = dict(addon_on)
            bind_at["n"] = None
            result = await run_fix()
            assert result["type"] == "create_entry" and enabled == [] and refreshed == [0], (result, enabled)
            # The TV doesn't answer: no stale provider is trusted.
            a.flags["remote_shortcut"] = dict(addon_off)
            a.next["GET", "status"] = (503, {"ok": False, "error": "busy"})
            result = await run_fix()
            assert result["type"] == "form" and result["errors"] == {"base": "no_status"}, result
            assert enabled == []

            # Review finding #1: an open repair acts only for the provider it was raised for, and only under the
            # recovery permission and consent rules that hold when it is submitted. Otherwise no ADB at all.
            ensure_key = shortcut_adb.ensure_adb_key
            updates_on = {**saved_options, "adb_update_enabled": True, "adb_restart_enabled": True, "adb_port": 5557}
            recovery_on = {**saved_options, "adb_recovery_enabled": True, "adb_port": 5557}

            async def set_options(options):
                hass.config_entries.async_update_entry(x.entry, options=options)
                await hass.async_block_till_done()

            async def open_repair(edition, on, off, options):
                """Raise shortcut_off for on/off and return the issue data a repair dialog opened with."""
                a.flags["edition"] = edition
                await set_options(options)
                a.flags["remote_shortcut"] = dict(on)
                await plain_refresh()
                a.flags["remote_shortcut"] = dict(off)
                await plain_refresh()
                issue = shortcut_issue()
                assert issue is not None and issue.is_fixable is True, issue
                return dict(issue.data)

            async def refused(data, reason):
                ensure_key.reset_mock()
                result = await run_fix(data)
                assert result["type"] == "abort" and result["reason"] == reason, result
                assert enabled == [], enabled
                ensure_key.assert_not_called()

            builtin_off = {**shortcut, "enabled": False, "bound": False, "filtering": False}
            # 1. A built-in repair; the TV then becomes a Play TV with a never-bound add-on, no learned keys and
            #    repair-only recovery off. Submitting the open repair must not touch ADB.
            opened = await open_repair("remote_shortcut", shortcut, builtin_off, updates_on)
            assert opened == {"entry_id": x.entry.entry_id, "provider": "builtin"}, opened
            a.flags["edition"] = "play"
            a.flags["remote_shortcut"] = dict(addon_off)
            await set_options({**updates_on, "adb_recovery_enabled": False})
            await refused(opened, "provider_changed")
            assert refreshed == [0], refreshed
            assert shortcut_issue() is None, "the never-enabled add-on still waits for the person's consent"
            print("PASS an open built-in shortcut repair refuses a TV now on a never-enabled Play add-on, no ADB")
            # 2. The reverse: an add-on repair, and the TV now reports Herald's own shortcut (ADB updates allowed).
            opened = await open_repair("play", addon_on, addon_off, recovery_on)
            assert opened == {"entry_id": x.entry.entry_id, "provider": "addon"}, opened
            a.flags["edition"] = "remote_shortcut"
            a.flags["remote_shortcut"] = dict(builtin_off)
            await set_options({**updates_on, "adb_recovery_enabled": True})
            await refused(opened, "provider_changed")
            print("PASS an open add-on shortcut repair refuses a TV now on the built-in shortcut, no ADB")
            # Same provider, but recovery was turned off while the dialog was open.
            opened = await open_repair("play", addon_on, addon_off, recovery_on)
            await set_options({**recovery_on, "adb_recovery_enabled": False})
            await refused(opened, "recovery_off")
            # Same provider, but the add-on was reinstalled and never turned on again: consent first.
            opened = await open_repair("play", addon_on, addon_off, recovery_on)
            a.flags.pop("remote_shortcut")
            await plain_refresh()
            a.flags["remote_shortcut"] = dict(addon_off)
            await refused(opened, "not_needed")
            # Recovery turned off while the ADB key loads: checked again right before ADB.
            opened = await open_repair("play", addon_on, addon_off, recovery_on)

            async def key_then_revoke(*args, **kwargs):
                hass.config_entries.async_update_entry(x.entry, options={**recovery_on, "adb_recovery_enabled": False})
                return ("/tmp/adbkey", None)

            with patch.object(shortcut_adb, "ensure_adb_key", AsyncMock(side_effect=key_then_revoke)) as slow_key:
                result = await run_fix(opened)
            assert result["type"] == "abort" and result["reason"] == "recovery_off", result
            assert enabled == [] and slow_key.await_count == 1, enabled
            # An issue raised without a known provider never runs ADB either.
            ensure_key.reset_mock()
            result = await run_fix({"entry_id": x.entry.entry_id})
            assert result["type"] == "abort" and result["reason"] == "unknown_provider" and enabled == [], result
            assert refreshed == [], "refused before reading the TV"
            print("PASS an open shortcut repair re-checks recovery permission and add-on consent before ADB")

            # A Google Play TV that can run the buttons itself (provider builtin). One where nobody turned that on
            # reports mode off and raises nothing, even if someone turned the service on without agreeing on the TV.
            own_on = {**addon_on, "provider": "builtin"}
            own_off = {**own_on, "enabled": False, "bound": False, "filtering": False}
            a.flags["edition"] = "play"
            await set_options(recovery_on)
            for enabled_over_adb in (False, True):
                a.flags["remote_shortcut"] = {**own_off, "mode": "off", "active": 0, "enabled": enabled_over_adb}
                await plain_refresh()
                await plain_refresh()
                assert shortcut_issue() is None, "a Play TV that never opted in raises no repair"
                await refused({"entry_id": x.entry.entry_id, "provider": "builtin"}, "not_needed")
            # Used once and then turned off: fixable with repair-only recovery, for Herald's own service.
            opened = await open_repair("play", own_on, own_off, recovery_on)
            assert opened == {"entry_id": x.entry.entry_id, "provider": "builtin"}, opened
            bind_at.update(n=2, to=own_on)
            result = await run_fix(opened)
            assert result["type"] == "create_entry", result
            assert [kw for _, kw in enabled] == [{"provider": "builtin"}], enabled
            bind_at["n"] = None
            print("PASS a Play TV with built-in remote buttons raises shortcut_off only after they were used, then ADB repairs them")

            # The issue keeps the provider it offers and follows a switch. Saved keys from a prior provider
            # raise an informational prompt for the never-bound add-on, never a fixable ADB repair.
            await open_repair("standard", {**addon_on, "provider": "builtin"},
                              {**addon_off, "provider": "builtin"}, updates_on)
            assert shortcut_issue().data["provider"] == "builtin"
            a.flags["remote_shortcut"] = {**addon_off, "keys": 1, "active": 1}
            await plain_refresh()
            issue = shortcut_issue()
            assert issue is not None and issue.data == {"entry_id": x.entry.entry_id, "provider": "addon"}, issue
            assert issue.is_fixable is False and issue.translation_key == "shortcut_off", issue
            await refused({"entry_id": x.entry.entry_id, "provider": "addon"}, "not_needed")
            # Reinstalling the add-on while Herald retains saved keys also drops ADB authorization until bound again.
            opened = await open_repair("play", addon_on, {**addon_off, "keys": 1, "active": 1}, recovery_on)
            a.flags.pop("remote_shortcut")
            await plain_refresh()
            a.flags["remote_shortcut"] = {**addon_off, "keys": 1, "active": 1}
            await plain_refresh()
            issue = shortcut_issue()
            assert issue is not None and issue.is_fixable is False and issue.translation_key == "shortcut_off", issue
            await refused(opened, "not_needed")
            # A healthy connection probe observing removal must also clear consent evidence before return.
            opened = await open_repair("play", addon_on, {**addon_off, "keys": 1, "active": 1}, recovery_on)
            assert x.last_update_success is True
            a.flags.pop("remote_shortcut")
            a.flags["remote_keys_v1"] = False
            await x.probe_connection()
            assert x._shortcut_seen_bound is False
            a.flags["remote_shortcut"] = {**addon_off, "keys": 1, "active": 1}
            a.flags["remote_keys_v1"] = True
            await plain_refresh()
            issue = shortcut_issue()
            assert issue is not None and issue.is_fixable is False and issue.translation_key == "shortcut_off", issue
            await refused(opened, "not_needed")
            # If the shortcut reconnects while the ADB key is loading, finish cleanly without calling ADB.
            opened = await open_repair("play", addon_on, addon_off, recovery_on)

            async def key_then_reconnect(*args, **kwargs):
                a.flags["remote_shortcut"] = dict(addon_on)
                await plain_refresh()
                return ("/tmp/adbkey", None)

            with patch.object(shortcut_adb, "ensure_adb_key", AsyncMock(side_effect=key_then_reconnect)) as slow_key:
                result = await run_fix(opened)
            assert result["type"] == "create_entry" and enabled == [] and slow_key.await_count == 1, (result, enabled)
            # Reversed-completion concurrent removal + unbound return (both poll/probe orders) must still
            # clear earlier bind consent, downgrade the open issue, and refuse ADB; a newer positive bind wins.
            plain_request = x.request
            for first_is_probe in (False, True):
                opened = await open_repair("play", addon_on, {**addon_off, "keys": 1, "active": 1}, recovery_on)
                a.flags["remote_keys_v1"] = True
                status_gates = []

                async def delayed_status(method, path, *args, **kwargs):
                    if (method, path) == ("GET", "status") and len(status_gates) < 2:
                        idx = len(status_gates)
                        gate = hass.loop.create_future()
                        status_gates.append(gate)
                        if idx == 0:
                            return await gate
                    return await plain_request(method, path, *args, **kwargs)

                with patch.object(x, "request", delayed_status):
                    # First status read (delayed) observes add-on removed.
                    removed_payload = {
                        k: v for k, v in (x.data or {}).items() if k not in ("remote_shortcut", "remote_keys_v1")
                    }
                    removed_payload["remote_keys_v1"] = False
                    first_task = hass.async_create_task(
                        x.probe_connection() if first_is_probe else plain_refresh()
                    )
                    await until(lambda: len(status_gates) == 1)
                    # Second status read completes FIRST with the returned, unbound add-on and saved keys.
                    a.flags["remote_shortcut"] = {**addon_off, "keys": 1, "active": 1}
                    a.flags["remote_keys_v1"] = True
                    if first_is_probe:
                        await plain_refresh()
                    else:
                        await x.probe_connection()
                    # Now release the earlier removal response.
                    status_gates[0].set_result(removed_payload)
                    await first_task
                assert x._shortcut_seen_bound is False, f"order={first_is_probe}: consent must clear on intervening removal"
                issue = shortcut_issue()
                assert issue is not None and issue.is_fixable is False and issue.translation_key == "shortcut_off", issue
                await refused(opened, "not_needed")

                # Same reversed-completion removal when the returned TV has screen_on=False: stale fixable issue must vanish.
                opened_off = await open_repair("play", addon_on, {**addon_off, "keys": 1, "active": 1}, recovery_on)
                status_gates.clear()
                with patch.object(x, "request", delayed_status):
                    removed_payload = {
                        k: v for k, v in (x.data or {}).items() if k not in ("remote_shortcut", "remote_keys_v1")
                    }
                    removed_payload["remote_keys_v1"] = False
                    first_task = hass.async_create_task(
                        x.probe_connection() if first_is_probe else plain_refresh()
                    )
                    await until(lambda: len(status_gates) == 1)
                    a.flags["remote_shortcut"] = {**addon_off, "keys": 1, "active": 1}
                    a.flags["remote_keys_v1"] = True
                    a.flags["screen_on"] = False
                    if first_is_probe:
                        await plain_refresh()
                    else:
                        await x.probe_connection()
                    status_gates[0].set_result(removed_payload)
                    await first_task
                a.flags["screen_on"] = True
                assert x._shortcut_seen_bound is False and shortcut_issue() is None
                await refused(opened_off, "not_needed")

                # Control: genuinely newer positive bind (second read observed bound) survives the earlier removal.
                await open_repair("play", addon_on, {**addon_off, "keys": 1, "active": 1}, recovery_on)
                status_gates.clear()
                with patch.object(x, "request", delayed_status):
                    removed_payload = {
                        k: v for k, v in (x.data or {}).items() if k not in ("remote_shortcut", "remote_keys_v1")
                    }
                    removed_payload["remote_keys_v1"] = False
                    first_task = hass.async_create_task(
                        x.probe_connection() if first_is_probe else plain_refresh()
                    )
                    await until(lambda: len(status_gates) == 1)
                    a.flags["remote_shortcut"] = dict(addon_on)
                    a.flags["remote_keys_v1"] = True
                    if first_is_probe:
                        await plain_refresh()
                    else:
                        await x.probe_connection()
                    status_gates[0].set_result(removed_payload)
                    await first_task
                assert x._shortcut_seen_bound is True, f"order={first_is_probe}: genuinely newer bind must survive"

            # Capability-only discontinuity (remote_keys_v1 omitted or False while remote_shortcut.provider stays
            # "addon"): both sequential and reversed-completion orders must clear consent, reset shortcut_off_since,
            # clear any stale fixable repair, and refuse ADB; incoherent bound status never restores consent.
            for cap_mode in ("false", "omit"):
                for screen_on in (True, False):
                    # Sequential capability loss with realistic 120s threshold: aged timer & fixable repair reset.
                    opened = await open_repair("play", addon_on, {**addon_off, "keys": 1, "active": 1}, recovery_on)
                    a.flags["remote_keys_v1"] = True
                    orig_after = herald_const.SHORTCUT_OFF_AFTER
                    herald_const.SHORTCUT_OFF_AFTER = 120
                    try:
                        aged = time.monotonic() - 180
                        x.shortcut_off_since = aged
                        if cap_mode == "false":
                            a.flags["remote_keys_v1"] = False
                        else:
                            a.flags.pop("remote_keys_v1", None)
                        a.flags["screen_on"] = screen_on
                        await plain_refresh()
                        assert x._shortcut_seen_bound is False and shortcut_issue() is None
                        assert x.shortcut_off_since is None
                        # Incoherent bound=True while remote_keys_v1 is still missing never restores consent.
                        a.flags["remote_shortcut"] = dict(addon_on)
                        await plain_refresh()
                        assert x._shortcut_seen_bound is False
                        # Capability returns, add-on unbound with saved key: fresh timer, no fixable repair, no ADB.
                        a.flags["remote_keys_v1"] = True
                        a.flags["remote_shortcut"] = {**addon_off, "keys": 1, "active": 1}
                        await plain_refresh()
                        assert x._shortcut_seen_bound is False and shortcut_issue() is None
                        if screen_on:
                            assert x.shortcut_off_since is not None and x.shortcut_off_since > aged + 100
                        else:
                            assert x.shortcut_off_since is None
                        assert x.shortcut_repair_refusal("addon") == "not_needed"
                        await refused(opened, "not_needed")
                    finally:
                        herald_const.SHORTCUT_OFF_AFTER = orig_after
                        a.flags["screen_on"] = True
                        a.flags["remote_keys_v1"] = True

                    # Reversed-completion concurrent capability-only loss (both poll/probe orders).
                    for first_is_probe in (False, True):
                        opened = await open_repair("play", addon_on, {**addon_off, "keys": 1, "active": 1}, recovery_on)
                        a.flags["remote_keys_v1"] = True
                        orig_after = herald_const.SHORTCUT_OFF_AFTER
                        herald_const.SHORTCUT_OFF_AFTER = 120
                        status_gates = []
                        try:
                            aged = time.monotonic() - 180
                            x.shortcut_off_since = aged
                            with patch.object(x, "request", delayed_status):
                                drop_payload = dict(x.data or {})
                                drop_payload["remote_shortcut"] = {**addon_off, "keys": 1, "active": 1}
                                if cap_mode == "false":
                                    drop_payload["remote_keys_v1"] = False
                                else:
                                    drop_payload.pop("remote_keys_v1", None)
                                first_task = hass.async_create_task(
                                    x.probe_connection() if first_is_probe else plain_refresh()
                                )
                                await until(lambda: len(status_gates) == 1)
                                a.flags["remote_shortcut"] = {**addon_off, "keys": 1, "active": 1}
                                a.flags["remote_keys_v1"] = True
                                a.flags["screen_on"] = screen_on
                                if first_is_probe:
                                    await plain_refresh()
                                else:
                                    await x.probe_connection()
                                status_gates[0].set_result(drop_payload)
                                await first_task
                            assert x._shortcut_seen_bound is False and shortcut_issue() is None
                            if screen_on:
                                assert x.shortcut_off_since is not None and x.shortcut_off_since > aged + 100
                            else:
                                assert x.shortcut_off_since is None
                            assert x.shortcut_repair_refusal("addon") == "not_needed"
                            await refused(opened, "not_needed")
                        finally:
                            herald_const.SHORTCUT_OFF_AFTER = orig_after
                            a.flags["screen_on"] = True
                            a.flags["remote_keys_v1"] = True

                # Control: genuinely newer coherent bind survives an earlier delayed capability-only drop.
                await open_repair("play", addon_on, {**addon_off, "keys": 1, "active": 1}, recovery_on)
                a.flags["remote_keys_v1"] = True
                status_gates = []
                with patch.object(x, "request", delayed_status):
                    drop_payload = dict(x.data or {})
                    drop_payload["remote_shortcut"] = {**addon_off, "keys": 1, "active": 1}
                    if cap_mode == "false":
                        drop_payload["remote_keys_v1"] = False
                    else:
                        drop_payload.pop("remote_keys_v1", None)
                    first_task = hass.async_create_task(plain_refresh())
                    await until(lambda: len(status_gates) == 1)
                    a.flags["remote_shortcut"] = dict(addon_on)
                    a.flags["remote_keys_v1"] = True
                    await x.probe_connection()
                    status_gates[0].set_result(drop_payload)
                    await first_task
                assert x._shortcut_seen_bound is True, f"cap_mode={cap_mode}: newer coherent bind must survive"

            # Older failed polling refresh completing after a newer successful probe must not clobber availability.
            status_gates = []

            async def fail_first_status(method, path, *args, **kwargs):
                if (method, path) == ("GET", "status") and not status_gates:
                    gate = hass.loop.create_future()
                    status_gates.append(gate)
                    return await gate
                return await plain_request(method, path, *args, **kwargs)

            with patch.object(x, "request", fail_first_status):
                old_poll = hass.async_create_task(plain_refresh())
                await until(lambda: len(status_gates) == 1)
                await x.probe_connection()
                status_gates[0].set_exception(ApiError(503, "busy"))
                await old_poll
            assert x.last_update_success is True and x.unreachable_since is None
            print("PASS the shortcut_off issue stores the provider it was raised for and requires observed add-on bind before ADB even with saved keys")

            # 3. A confirmation that names no provider never confirms an add-on repair.
            unnamed_on = {k: v for k, v in addon_on.items() if k != "provider"}
            opened = await open_repair("play", addon_on, addon_off, recovery_on)
            bind_at.update(n=2, to=unnamed_on)
            result = await run_fix(opened)
            assert result["type"] == "abort" and result["reason"] == "unknown_provider", result
            assert [kw for _, kw in enabled] == [{"provider": "addon"}] and refreshed == [0, 1], (enabled, refreshed)
            # Not on a Remote shortcut edition receiver either, where such a payload means Herald's own shortcut.
            opened = await open_repair("remote_shortcut", addon_on, addon_off, {**updates_on, **recovery_on})
            bind_at.update(n=2, to=unnamed_on)
            result = await run_fix(opened)
            assert result["type"] == "abort" and result["reason"] == "provider_changed", result
            assert herald_repairs._shortcut_on(x, "addon") is False
            assert herald_repairs._shortcut_on(x, "builtin") is True, "the legacy built-in payload still confirms"
            bind_at["n"] = None
            print("PASS a confirmation without a provider never counts as the add-on bound; legacy built-in still does")

            # 4. Confirmation ends by a monotonic 8 s deadline (shortened here), reads included.
            verify_timeout = herald_repairs.SHORTCUT_VERIFY_TIMEOUT_S
            assert verify_timeout == 8.0
            herald_repairs.SHORTCUT_VERIFY_TIMEOUT_S = 0.7
            herald_repairs.SHORTCUT_VERIFY_DELAY_S = 0.05
            try:
                for read_s, most_polls in ((0.2, 3), (1.5, 1)):
                    opened = await open_repair("play", addon_on, addon_off, recovery_on)
                    timing = {}

                    async def enable_then_slow(*args, **kwargs):
                        enabled.append((args[1:], kwargs))
                        timing["adb"] = time.monotonic()
                        a.delays[("GET", "status")] = read_s  # every status read is slow from here on

                    with patch.object(shortcut_adb, "enable_shortcut_over_adb", AsyncMock(side_effect=enable_then_slow)):
                        result = await run_fix(opened)
                    elapsed = time.monotonic() - timing["adb"]
                    a.delays.pop(("GET", "status"), None)
                    await hass.async_block_till_done()  # a read still running at the deadline finishes on its own
                    assert result["type"] == "form" and result["errors"] == {"base": "still_off"}, result
                    polls = refreshed.count(1)
                    # Without the deadline: 8 x (0.05 s + read) = 2.0 s and 12.4 s.
                    assert 0.65 <= elapsed < 0.95, (read_s, elapsed)
                    assert 1 <= polls <= most_polls, (read_s, refreshed)
            finally:
                herald_repairs.SHORTCUT_VERIFY_TIMEOUT_S = verify_timeout
                herald_repairs.SHORTCUT_VERIFY_DELAY_S = 0
                a.delays.pop(("GET", "status"), None)
            print("PASS shortcut repair confirmation stops at a monotonic deadline that includes slow status reads")
        await x.async_refresh()

        # The consent gate resets when the add-on goes away or the provider changes.
        a.flags.pop("remote_shortcut")
        a.flags["remote_keys_v1"] = False
        await x.async_refresh()
        assert shortcut_issue() is None
        a.flags["remote_keys_v1"] = True
        a.flags["remote_shortcut"] = dict(addon_off)
        await x.async_refresh()
        assert shortcut_issue() is None, "a reinstalled add-on waits for consent again"
        # Learned keys mean the person set it up: due even though this Home Assistant never saw it on.
        a.flags["remote_shortcut"] = {**addon_off, "keys": 1, "active": 1}
        await x.async_refresh()
        assert shortcut_issue() is not None
        a.flags["edition"] = "standard"
        a.flags["remote_shortcut"] = {**addon_on, "provider": "builtin"}
        await x.async_refresh()
        assert shortcut_issue() is None
        a.flags["remote_shortcut"] = dict(addon_off)
        await x.async_refresh()
        assert shortcut_issue() is None, "a switch to the add-on waits for it to be turned on"
    finally:
        herald_const.SHORTCUT_OFF_AFTER = 120
        herald_repairs.SHORTCUT_VERIFY_DELAY_S = verify_delay
        a.flags.pop("remote_shortcut", None)
        a.flags.pop("remote_keys_v1", None)
        if saved_edition is None:
            a.flags.pop("edition", None)
        else:
            a.flags["edition"] = saved_edition
        hass.config_entries.async_update_entry(x.entry, options=saved_options)
        await hass.async_block_till_done()
        await x.async_refresh()
    assert shortcut_issue() is None
    print("PASS remote_shortcut reports provider only when the TV does; a never-enabled add-on raises no shortcut_off")
    print("PASS Play repair-only ADB recovery fixes shortcut_off with a live read, the add-on provider and a bound check")
    # PLAN-20261209-fire-tv-support T03: overlay_missing repair, fixed over ADB.
    from custom_components.herald import adb_updater

    overlay_id = x.overlay_issue_id()
    original_options = dict(x.entry.options or {})
    try:
        a.flags["overlay_allowed"] = False
        await x.async_refresh()
        issue = ir.async_get(hass).async_get_issue("herald", overlay_id)
        assert issue is not None and issue.translation_key == "overlay_missing" and issue.is_fixable is False
        assert issue.data == {"entry_id": x.entry.entry_id}
        hass.config_entries.async_update_entry(
            x.entry, options={**original_options, "adb_update_enabled": True}
        )
        await hass.async_block_till_done()
        fixable_issue = ir.async_get(hass).async_get_issue("herald", overlay_id)
        assert fixable_issue.is_fixable is True
        # hassfest: a fix flow and a description cannot share a translation key.
        assert fixable_issue.translation_key == "overlay_missing_fix"

        async def grant(*_args, **_kwargs):
            a.flags["overlay_allowed"] = True

        ov_mgr = RepairsFlowManager(hass)
        with patch.object(adb_updater, "ensure_adb_key", AsyncMock(return_value=("/tmp/adbkey", None))) as ov_key, \
                patch.object(adb_updater, "grant_overlay_over_adb", AsyncMock(side_effect=grant)) as granted:
            opened_ov = await ov_mgr.async_init("herald", context={"issue_id": overlay_id})
            assert opened_ov["type"] == "form" and opened_ov["errors"] == {}, opened_ov
            assert ov_key.await_count == 0 and granted.await_count == 0
            done_ov = await ov_mgr.async_configure(opened_ov["flow_id"], {})
            assert done_ov["type"] == "create_entry", done_ov
            assert granted.await_count == 1
        await x.async_refresh()
        assert ir.async_get(hass).async_get_issue("herald", overlay_id) is None
    finally:
        a.flags["overlay_allowed"] = True
        hass.config_entries.async_update_entry(x.entry, options=original_options)
        await hass.async_block_till_done()
        await x.async_refresh()
    print("PASS overlay_missing repair raises immediately, becomes fixable with ADB enabled, and clears after grant")

    # PLAN-20261210-tv-control-v1 T07: media_player, sensors, actions, Free vs Pro 402, artwork, and ADB grant repairs.
    from copy import deepcopy as _tv_deepcopy

    await x.async_refresh_tv_apps(force=True)
    await hass.async_block_till_done()
    mp_id = "media_player.east"
    mp_state = hass.states.get(mp_id)
    assert mp_state is not None, hass.states.async_entity_ids("media_player")
    assert mp_state.attributes.get("source_list") == ["Stream", "Music"], mp_state.attributes

    # (1) media_player select_source, play_media, playback/volume commands, and artwork proxy.
    await hass.services.async_call(
        "media_player", "select_source", {"entity_id": mp_id, "source": "Stream"}, blocking=True
    )
    assert a.seen("POST", "tv/launch")[-1] == {"package": "com.example.stream"}

    await hass.services.async_call(
        "media_player",
        "play_media",
        {"entity_id": mp_id, "media_content_type": "app", "media_content_id": "com.example.music"},
        blocking=True,
    )
    assert a.seen("POST", "tv/launch")[-1] == {"package": "com.example.music"}

    await hass.services.async_call(
        "media_player",
        "play_media",
        {
            "entity_id": mp_id,
            "media_content_type": "url",
            "media_content_id": "https://example.com/watch?v=1",
            "extra": {"package": "com.example.stream"},
        },
        blocking=True,
    )
    assert a.seen("POST", "tv/launch")[-1] == {
        "uri": "https://example.com/watch?v=1",
        "package": "com.example.stream",
    }

    from homeassistant.components.media_player import MediaPlayerEntityFeature

    # Default media_player features exclude VOLUME_STEP and VOLUME_MUTE until tv_volume_enabled is turned on.
    vol_mask = MediaPlayerEntityFeature.VOLUME_STEP | MediaPlayerEntityFeature.VOLUME_MUTE
    assert (hass.states.get(mp_id).attributes.get("supported_features", 0) & vol_mask) == 0

    for svc, extra_data, expected_cmd in (
        ("media_play", {}, "play"),
        ("media_pause", {}, "pause"),
        ("media_play_pause", {}, "play_pause"),
        ("media_stop", {}, "stop"),
        ("media_next_track", {}, "next"),
        ("media_previous_track", {}, "previous"),
    ):
        await hass.services.async_call(
            "media_player", svc, {"entity_id": mp_id, **extra_data}, blocking=True
        )
        assert a.seen("POST", "tv/media")[-1] == {"command": expected_cmd}, (svc, a.seen("POST", "tv/media")[-1])

    # Enabling tv_volume_enabled adds VOLUME_STEP | VOLUME_MUTE immediately via the options listener when volume_fixed is False,
    # and volume_fixed=True suppresses them even with tv_volume_enabled=True.
    vol_saved_opts = dict(x.entry.options or {})
    try:
        hass.config_entries.async_update_entry(
            x.entry, options={**vol_saved_opts, "tv_volume_enabled": True}
        )
        await hass.async_block_till_done()
        assert (hass.states.get(mp_id).attributes.get("supported_features", 0) & vol_mask) == vol_mask

        for svc, extra_data, expected_cmd in (
            ("volume_up", {}, "volume_up"),
            ("volume_down", {}, "volume_down"),
            ("volume_mute", {"is_volume_muted": True}, "mute"),
        ):
            await hass.services.async_call(
                "media_player", svc, {"entity_id": mp_id, **extra_data}, blocking=True
            )
            assert a.seen("POST", "tv/media")[-1] == {"command": expected_cmd}, (svc, a.seen("POST", "tv/media")[-1])

        a.flags["tv"] = {**a.flags["tv"], "volume_fixed": True}
        await x.async_refresh()
        await hass.async_block_till_done()
        assert (hass.states.get(mp_id).attributes.get("supported_features", 0) & vol_mask) == 0
    finally:
        a.flags["tv"] = {**a.flags["tv"], "volume_fixed": False}
        hass.config_entries.async_update_entry(x.entry, options=vol_saved_opts)
        await hass.async_block_till_done()
        await x.async_refresh()

    mp_entity = hass.data["entity_components"]["media_player"].get_entity(mp_id)
    assert mp_entity is not None
    jpeg_bytes = b"\xff\xd8\xff\xe0\x00\x10JFIF\x00\xff\xd9"
    saved_tv_flag = _tv_deepcopy(a.flags["tv"])
    a.flags["tv"] = {
        **saved_tv_flag,
        "app": {"package": "com.example.stream", "label": "Stream"},
        "media": {
            "package": "com.example.stream",
            "label": "Stream",
            "state": "playing",
            "title": "Episode 1",
            "artist": "Show Name",
            "album": "Season 1",
            "duration_ms": 1800000,
            "position_ms": 60000,
            "updated_at_ms": 1733820000000,
            "playback_speed": 1.0,
            "artwork_hash": "a1b2c3d4e5f60718",
            "artwork_url": None,
        },
    }
    a.tv_artwork = jpeg_bytes
    await x.async_refresh()
    assert await mp_entity.async_get_media_image() == (jpeg_bytes, "image/jpeg")
    a.tv_artwork = None
    assert await mp_entity.async_get_media_image() == (None, None)

    # (1b) No TV artwork but an https artwork_url: Home Assistant hashes, proxies and fetches the URL itself.
    art_url = "https://cdn.example.com/art.jpg"
    a.flags["tv"]["media"] = {**a.flags["tv"]["media"], "artwork_hash": None, "artwork_url": art_url}
    await x.async_refresh()
    await hass.async_block_till_done()
    fetched = []
    artwork_gets = len(a.seen("GET", "tv/artwork"))

    async def fake_fetch(url):
        fetched.append(url)
        return b"remote-art", "image/jpeg"

    mp_entity._async_fetch_image_from_cache = fake_fetch
    assert mp_entity.media_image_url == art_url
    assert mp_entity.media_image_hash == hashlib.sha256(art_url.encode()).hexdigest()[:16], mp_entity.media_image_hash
    assert (hass.states.get(mp_id).attributes.get("entity_picture") or "").startswith(
        "/api/media_player_proxy/" + mp_id), hass.states.get(mp_id).attributes
    assert await mp_entity.async_get_media_image() == (b"remote-art", "image/jpeg")
    assert fetched == [art_url] and not a.seen("GET", "tv/artwork")[artwork_gets:], fetched
    del mp_entity._async_fetch_image_from_cache
    a.flags["tv"]["media"] = {**a.flags["tv"]["media"], "artwork_hash": "a1b2c3d4e5f60718", "artwork_url": None}
    await x.async_refresh()

    # (2) Free vs Pro enforcement: state & artwork stay Free; controls refuse locally without HTTP request.
    a.tv_artwork = jpeg_bytes
    a.flags["pro"] = False
    a.flags["edition"] = "remote_shortcut"
    await x.async_refresh()
    await hass.async_block_till_done()
    assert hass.states.get(mp_id).state == "playing"
    assert hass.states.get("sensor.east_current_app").state == "Stream"
    assert hass.states.get("sensor.east_now_playing").state == "playing"
    assert await mp_entity.async_get_media_image() == (jpeg_bytes, "image/jpeg")

    launches_before = len(a.seen("POST", "tv/launch"))
    media_before = len(a.seen("POST", "tv/media"))

    res_launch_free = await east("launch_app", package="com.example.stream")
    assert not res_launch_free["ok"] and res_launch_free["status"] == 402
    assert res_launch_free["error"] == "Herald Pro required for TV app launch (https://herald.tbrkr.co)", res_launch_free

    res_media_free = await east("media_command", command="play")
    assert not res_media_free["ok"] and res_media_free["status"] == 402
    assert res_media_free["error"] == "Herald Pro required for TV media control (https://herald.tbrkr.co)", res_media_free

    for svc, payload, want_feat in (
        ("media_play", {}, "TV media control"),
        ("select_source", {"source": "Stream"}, "TV app launch"),
    ):
        try:
            await hass.services.async_call(
                "media_player", svc, {"entity_id": mp_id, **payload}, blocking=True
            )
        except HomeAssistantError as exc:
            assert str(exc) == f"Herald Pro required for {want_feat} (https://herald.tbrkr.co)", str(exc)
        else:
            raise AssertionError(f"{svc} succeeded on Free tier")

    assert len(a.seen("POST", "tv/launch")) == launches_before
    assert len(a.seen("POST", "tv/media")) == media_before

    # Play edition omits https://herald.tbrkr.co in local Pro refusal message.
    a.flags["edition"] = "play"
    await x.async_refresh()
    res_play_free = await east("launch_app", package="com.example.stream")
    assert res_play_free["error"] == "Herald Pro required for TV app launch", res_play_free
    assert "herald.tbrkr.co" not in res_play_free["error"]
    assert len(a.seen("POST", "tv/launch")) == launches_before

    # TV-side 402 propagation when HA thought Pro was True but TV answers 402.
    a.flags["pro"] = True
    a.flags["edition"] = "remote_shortcut"
    await x.async_refresh()
    a.flags["pro"] = False
    res_tv_402 = await east("launch_app", package="com.example.stream")
    assert not res_tv_402["ok"] and res_tv_402["status"] == 402
    assert "Herald Pro required for TV app launch" in res_tv_402["error"], res_tv_402
    a.flags["pro"] = True
    await x.async_refresh()

    # (3) herald.launch_app and herald.media_command actions, validation, and tv_control_v1 gating.
    assert (await east("launch_app", package="com.example.stream"))["ok"]
    assert a.seen("POST", "tv/launch")[-1] == {"package": "com.example.stream"}
    assert (await east("launch_app", uri="https://example.com/show/2"))["ok"]
    assert a.seen("POST", "tv/launch")[-1] == {"uri": "https://example.com/show/2"}
    assert (await east("launch_app", package="com.example.stream", uri="https://example.com/show/3"))["ok"]
    assert a.seen("POST", "tv/launch")[-1] == {
        "package": "com.example.stream",
        "uri": "https://example.com/show/3",
    }
    try:
        await east("launch_app")
    except ServiceValidationError as exc:
        assert "Specify package, uri, or both" in str(exc), str(exc)
    else:
        raise AssertionError("launch_app without package or uri accepted")

    for nav in ("home", "back"):
        assert (await east("media_command", command=nav))["ok"]
        assert a.seen("POST", "tv/media")[-1] == {"command": nav}

    targeted = {"command": "pause", "package": "com.example.stream"}
    assert (await east("media_command", **targeted))["ok"]
    assert a.seen("POST", "tv/media")[-1] == targeted
    a.flags["media_target_v1"] = False
    await x.async_refresh()
    media_before = len(a.seen("POST", "tv/media"))
    blocked = await east("media_command", **targeted)
    assert not blocked["ok"] and "system media key" in blocked["error"]
    assert len(a.seen("POST", "tv/media")) == media_before
    assert (await east("media_command", command="pause"))["ok"]
    a.flags["media_target_v1"] = True

    # Android can only send a system key when no player is reachable. The action says so and still succeeds.
    unconfirmed = "sent the key but no player confirmed it"
    for told, warned in ((True, 0), (False, 1), (None, 0)):
        a.media_confirmed = told
        with patch("custom_components.herald.services._LOGGER.warning") as warning:
            reply = await east("media_command", command="pause")
            assert reply["ok"] and reply["confirmed"] is told, reply
            assert warning.call_count == warned and (not warned or unconfirmed in warning.call_args.args[0])
            await hass.services.async_call("media_player", "media_pause", {"entity_id": mp_id}, blocking=True)
            assert warning.call_count == 2 * warned
    a.media_confirmed = True
    a.flags["tv_control_v1"] = False
    await x.async_refresh()
    res_old_tv = await east("media_command", command="play")
    assert not res_old_tv["ok"] and "update the tv app" in res_old_tv["error"].lower(), res_old_tv
    a.flags["tv_control_v1"] = True
    await x.async_refresh()

    # (4) Opt-in ADB grant repairs: usage_stats_missing and media_listener_missing.
    usage_id = x.usage_stats_issue_id()
    listener_id = x.media_listener_issue_id()
    saved_tv_opts = dict(x.entry.options or {})
    try:
        a.flags["tv"] = {
            **saved_tv_flag,
            "usage_stats_supported": True,
            "usage_stats_allowed": False,
            "notification_listener_supported": True,
            "notification_listener_connected": False,
        }
        hass.config_entries.async_update_entry(
            x.entry, options={**saved_tv_opts, "adb_update_enabled": False}
        )
        await hass.async_block_till_done()
        await x.async_refresh()
        assert ir.async_get(hass).async_get_issue("herald", usage_id) is None
        assert ir.async_get(hass).async_get_issue("herald", listener_id) is None

        # No app and no listener is not positive evidence that the TV is idle.
        a.flags["tv"].update(app=None, media=None)
        a.flags["screen_on"] = True
        a.flags["edition"] = "remote_shortcut"
        a.flags["tv_state_v1"] = True
        for allowed in (None, False, True):
            if allowed is None:
                a.flags["tv"].pop("notification_listener_allowed", None)
            else:
                a.flags["tv"]["notification_listener_allowed"] = allowed
            await x.async_refresh()
            assert hass.states.get("sensor.east_current_app").state == "unknown"
            playing = hass.states.get("sensor.east_now_playing")
            assert playing.state == "unknown"
            assert playing.attributes["notification_listener_allowed"] is allowed
            assert playing.attributes["notification_listener_connected"] is False
            assert hass.states.get(mp_id).state == "on"
        a.flags["screen_on"] = False
        await x.async_refresh()
        assert hass.states.get(mp_id).state == "off"
        a.flags["screen_on"] = True
        a.flags["tv"]["notification_listener_connected"] = True
        await x.async_refresh()
        assert hass.states.get(mp_id).state == "idle"
        assert hass.states.get("sensor.east_now_playing").state == "idle"
        a.flags["tv"]["media"] = {"state": "playing", "title": "Fixture"}
        await x.async_refresh()
        assert hass.states.get(mp_id).state == "playing"
        assert hass.states.get("sensor.east_current_app").state == "unknown"
        a.flags["tv"].update(media=None, notification_listener_connected=False)
        a.flags["tv"].pop("notification_listener_allowed")
        await x.async_refresh()
        print("PASS unobservable playback reports on, connected idle and actual playback remain distinct")

        hass.config_entries.async_update_entry(
            x.entry, options={**saved_tv_opts, "adb_update_enabled": True}
        )
        await hass.async_block_till_done()
        u_issue = ir.async_get(hass).async_get_issue("herald", usage_id)
        l_issue = ir.async_get(hass).async_get_issue("herald", listener_id)
        assert u_issue is not None and u_issue.is_fixable is True
        assert l_issue is not None and l_issue.is_fixable is True

        # Don't ask for another grant when access is already allowed but Android is still binding.
        a.flags["tv"]["notification_listener_allowed"] = True
        await x.async_refresh()
        assert ir.async_get(hass).async_get_issue("herald", listener_id) is None
        a.flags["tv"]["notification_listener_allowed"] = False
        await x.async_refresh()
        assert ir.async_get(hass).async_get_issue("herald", listener_id) is not None
        a.flags["tv"].pop("notification_listener_allowed")

        # Suppressed on Play edition and when *_supported is False.
        a.flags["edition"] = "play"
        await x.async_refresh()
        assert ir.async_get(hass).async_get_issue("herald", usage_id) is None
        assert ir.async_get(hass).async_get_issue("herald", listener_id) is None

        # Standard edition omits UsageStats/NotificationListener (tv_state_v1=False) while keeping media_player & Pro controls.
        a.flags["edition"] = "standard"
        a.flags["tv_state_v1"] = False
        a.flags["tv_control_v1"] = True
        a.flags["tv"] = {
            **saved_tv_flag,
            "usage_stats_supported": False,
            "usage_stats_allowed": False,
            "notification_listener_supported": False,
            "notification_listener_connected": False,
            "navigation_supported": False,
            "app": None,
            "media": None,
        }
        a.flags["screen_on"] = True
        a.flags["pro"] = True
        await x.async_refresh()
        await hass.async_block_till_done()
        assert hass.states.get(mp_id).state == "on", hass.states.get(mp_id)
        assert "Stream" in (hass.states.get(mp_id).attributes.get("source_list") or [])
        assert hass.states.get("sensor.east_current_app").state == "unavailable"
        assert hass.states.get("sensor.east_now_playing").state == "unavailable"
        # Fresh sensor setup on standard or play editions (tv_state_v1=False) omits current_app and now_playing.
        from custom_components.herald.sensor import CurrentAppSensor, NowPlayingSensor, async_setup_entry as setup_sensors
        std_sensors = []
        await setup_sensors(hass, x.entry, std_sensors.extend)
        assert not any(isinstance(e, (CurrentAppSensor, NowPlayingSensor)) for e in std_sensors), std_sensors
        assert ir.async_get(hass).async_get_issue("herald", usage_id) is None
        assert ir.async_get(hass).async_get_issue("herald", listener_id) is None
        assert (await east("launch_app", package="com.example.stream"))["ok"]
        assert (await east("media_command", command="play_pause"))["ok"]
        a.flags["screen_on"] = False
        await x.async_refresh()
        await hass.async_block_till_done()
        assert hass.states.get(mp_id).state == "off", hass.states.get(mp_id)
        a.flags["screen_on"] = True
        a.flags["tv_state_v1"] = True
        a.flags["edition"] = "remote_shortcut"
        a.flags["tv"] = {
            **saved_tv_flag,
            "usage_stats_supported": False,
            "usage_stats_allowed": False,
            "notification_listener_supported": False,
            "notification_listener_connected": False,
        }
        await x.async_refresh()
        assert ir.async_get(hass).async_get_issue("herald", usage_id) is None
        assert ir.async_get(hass).async_get_issue("herald", listener_id) is None

        # Fix flows call grant_usage_stats_over_adb / grant_media_listener_over_adb and clear repairs.
        a.flags["tv"]["usage_stats_supported"] = True
        a.flags["tv"]["notification_listener_supported"] = True
        await x.async_refresh()
        u_issue = ir.async_get(hass).async_get_issue("herald", usage_id)
        l_issue = ir.async_get(hass).async_get_issue("herald", listener_id)
        assert u_issue is not None and l_issue is not None

        async def grant_usage(*_args, **_kwargs):
            a.flags["tv"]["usage_stats_allowed"] = True

        async def grant_listener(*_args, **_kwargs):
            a.flags["tv"]["notification_listener_connected"] = True

        grant_mgr = RepairsFlowManager(hass)
        with patch.object(adb_updater, "ensure_adb_key", AsyncMock(return_value=("/tmp/adbkey", None))) as g_key, \
                patch.object(adb_updater, "grant_usage_stats_over_adb", AsyncMock(side_effect=grant_usage)) as g_usage, \
                patch.object(adb_updater, "grant_media_listener_over_adb", AsyncMock(side_effect=grant_listener)) as g_list:
            opened_u = await grant_mgr.async_init("herald", context={"issue_id": usage_id})
            assert opened_u["type"] == "form" and opened_u["errors"] == {}, opened_u
            assert g_key.await_count == 0 and g_usage.await_count == 0
            assert (await grant_mgr.async_configure(opened_u["flow_id"], {}))["type"] == "create_entry"
            assert g_usage.await_count == 1

            opened_l = await grant_mgr.async_init("herald", context={"issue_id": listener_id})
            assert opened_l["type"] == "form" and opened_l["errors"] == {}, opened_l
            assert g_key.await_count == 1 and g_list.await_count == 0
            assert (await grant_mgr.async_configure(opened_l["flow_id"], {}))["type"] == "create_entry"
            assert g_list.await_count == 1

        await x.async_refresh()
        assert ir.async_get(hass).async_get_issue("herald", usage_id) is None
        assert ir.async_get(hass).async_get_issue("herald", listener_id) is None
    finally:
        a.tv_artwork = None
        a.flags["tv"] = saved_tv_flag
        a.flags["edition"] = "remote_shortcut"
        a.flags["pro"] = True
        a.flags["tv_state_v1"] = True
        a.flags["tv_control_v1"] = True
        a.flags["screen_on"] = True
        hass.config_entries.async_update_entry(x.entry, options=saved_tv_opts)
        await hass.async_block_till_done()
        await x.async_refresh()
    print("PASS tv control media_player, sensors, actions, Free vs Pro 402, artwork, and opt-in ADB grant repairs")

    # Power, seek, exact volume and the episode on the media player.
    from homeassistant.components.media_player import MediaPlayerEntityFeature as MpFeature
    from homeassistant.exceptions import HomeAssistantError as MpError
    from custom_components.herald import tv_power

    async def mp(service, **data):
        await hass.services.async_call("media_player", service, {"entity_id": mp_id, **data}, blocking=True)

    async def mp_error(service, **data):
        try:
            await mp(service, **data)
        except MpError as exc:
            return str(exc)
        raise AssertionError(service)

    async def mp_show(**tv):
        a.flags["tv"].update(tv)
        await x.async_refresh()
        await hass.async_block_till_done()
        return hass.states.get(mp_id)

    def mp_has(*wanted):
        features = hass.states.get(mp_id).attributes["supported_features"]
        return [bool(features & feature) for feature in wanted]

    power = (MpFeature.TURN_ON, MpFeature.TURN_OFF, MpFeature.SEEK, MpFeature.VOLUME_SET)
    saved_mp_flags, saved_mp_opts = _tv_deepcopy(a.flags), dict(x.entry.options or {})
    mp_calls = []

    # tv_power.py tests the call to the other integration itself.
    async def tv_switch(_power, entity_id, command):
        assert entity_id == "switch.tv"
        mp_calls.append(command)
        hass.states.async_set(entity_id, command.removeprefix("turn_"))
        a.broken.pop(("GET", "status"), None)
        a.screen(command == "turn_on")
        return True

    switch_patch = patch.object(tv_power.TvPower, "_command", tv_switch)
    switch_patch.start()
    try:
        # An older TV app reports none of the new fields.
        hass.config_entries.async_update_entry(x.entry, options={**saved_mp_opts, "tv_volume_enabled": True})
        shown = await mp_show()
        assert mp_has(*power) == [False] * 4 and mp_has(MpFeature.PLAY, MpFeature.VOLUME_STEP) == [True, True]
        assert not {"volume_level", "is_volume_muted", "media_series_title", "media_season",
                    "media_episode"} & shown.attributes.keys(), shown.attributes
        a.broken[("GET", "status")] = (503, {"ok": False, "error": "busy"})
        await x.async_refresh()
        assert hass.states.get(mp_id).state == "unavailable", "nothing can turn this TV on"
        a.broken.clear()

        a.flags["screen_wake_v1"] = True
        shown = await mp_show(can_seek=True, volume_set_supported=True, volume_level=35, muted=False)
        assert mp_has(*power) == [True, False, True, True]
        assert shown.attributes["volume_level"] == 0.35 and shown.attributes["is_volume_muted"] is False
        await mp("media_seek", seek_position=12.5)
        assert a.seen("POST", "tv/media")[-1] == {"command": "seek", "position_ms": 12500}
        await mp("volume_set", volume_level=0.29)
        assert a.seen("POST", "tv/media")[-1] == {"command": "volume_set", "level": 29}
        for service, data, error in (("volume_set", {"volume_level": 0.5}, "volume not changed"),
                                     ("media_seek", {"seek_position": 5}, "seek not supported")):
            a.next[("POST", "tv/media")] = (409, {"ok": False, "error": error})
            assert await mp_error(service, **data) == error
        await mp_show(volume_level=None, muted=None)
        assert hass.states.get(mp_id).attributes.get("volume_level") is None
        hass.config_entries.async_update_entry(x.entry, options=saved_mp_opts)
        await hass.async_block_till_done()
        assert mp_has(*power) == [True, False, True, False], "exact volume follows the volume setting"
        print("PASS media player seek and exact volume follow what the TV reports, and a refusal names the reason")

        # The TV sends no event for these, so the player must not wait for the next status check.
        hass.config_entries.async_update_entry(x.entry, options={**saved_mp_opts, "tv_volume_enabled": True})
        saved_media = a.flags["tv"].get("media")
        await mp_show(volume_level=35, muted=True, media={
            "state": "playing", "title": "Film", "package": "org.example.film",
            "position_ms": 1000, "duration_ms": 600000, "updated_at_ms": 1000})
        with patch.object(x, "async_request_refresh", AsyncMock()) as refresh:
            await mp("volume_set", volume_level=0.29)
            assert hass.states.get(mp_id).attributes["volume_level"] == 0.29
            await mp("volume_up")
            await mp("volume_mute", is_volume_muted=False)
            assert refresh.await_count == 3, "up, down and mute only show in the next status"
        sent = len(a.seen("POST", "tv/media"))
        await mp("volume_mute", is_volume_muted=True)
        assert len(a.seen("POST", "tv/media")) == sent, "the TV toggles, so a muted TV must not get another mute"
        before = time.time()
        await mp("media_seek", seek_position=300)
        moved = hass.states.get(mp_id).attributes
        assert moved["media_position"] == 300 and moved["media_title"] == "Film", moved
        assert abs(moved["media_position_updated_at"].timestamp() - before) < 5, moved
        await mp_show(volume_level=None, muted=None, media=saved_media)
        hass.config_entries.async_update_entry(x.entry, options=saved_mp_opts)
        await hass.async_block_till_done()
        print("PASS media player shows a new volume and position at once")

        # Without Pro all four say so, and nothing reaches the TV.
        hass.states.async_set("switch.tv", "on")
        hass.config_entries.async_update_entry(x.entry, options={
            **saved_mp_opts, "tv_volume_enabled": True, "tv_power_entity": "switch.tv"})
        a.flags["pro"] = False
        await mp_show(volume_level=35)
        assert mp_has(*power) == [True] * 4
        sent = len(a.seen("POST", "tv/media"))
        with patch("custom_components.herald.pro.box_has_pro", return_value=False):
            wanted = await mp_error("media_play")
            assert "Pro" in wanted
            for service, data in (("turn_on", {}), ("turn_off", {}), ("media_seek", {"seek_position": 5}),
                                  ("volume_set", {"volume_level": 0.5})):
                assert await mp_error(service, **data) == wanted, service
        assert len(a.seen("POST", "tv/media")) == sent and mp_calls == []
        a.flags["pro"] = True
        await x.async_refresh()
        print("PASS power, seek and exact volume on the media player need Pro and say so like the other controls")

        # Off and still answering, then off the network.
        a.screen(False)
        assert (await mp_show()).state == "off"
        await mp("turn_on")
        assert a.seen("POST", "tv/media")[-1] == {"command": "wake"} and mp_calls == []
        assert (await mp_show()).state != "off"
        await mp("turn_off")
        assert mp_calls == ["turn_off"]
        a.broken[("GET", "status")] = (503, {"ok": False, "error": "busy"})
        await x.async_refresh()
        shown = hass.states.get(mp_id)
        assert shown.state == "off" and hass.states.get("binary_sensor.east_screen_on").state == "unavailable"
        hass.states.async_set("switch.tv", "on")
        await hass.async_block_till_done()
        assert hass.states.get(mp_id).state == "unavailable", "the TV is on, only Herald does not answer"
        hass.states.async_set("switch.tv", "off")
        await hass.async_block_till_done()
        assert hass.states.get(mp_id).state == "off"
        with patch.object(tv_power, "POLL", 0.05):
            await mp("turn_on")
        assert mp_calls == ["turn_off", "turn_on"] and x.last_update_success
        assert (await mp_show()).state not in ("off", "unavailable")
        with patch.object(tv_power.TvPower, "_command", AsyncMock(return_value=False)):
            assert await mp_error("turn_off") == "The TV entity did not turn the TV off"
        print("PASS the media player stays available while the TV is off and turns it on and off")

        # A media player command is somebody using the TV.
        touched = x.power._turn
        await mp("media_pause")
        assert x.power._turn == touched + 1

        # Series, season and episode. The launcher's row fills gaps for the app in front only.
        front = {"package": "com.example.stream", "label": "Stream"}
        row = {"package": "com.example.stream", "title": "Pilot", "series": "Harbour", "season": 2, "episode": 5,
               "duration_ms": 1800000, "position_ms": 600000, "artwork_url": "https://example.com/row.jpg"}
        shown = await mp_show(app=front, watch_next=None, media={
            "state": "playing", "package": "com.example.stream", "title": "Own", "series": "Own series",
            "season": 0, "episode": "7", "duration_ms": 60000, "position_ms": 1000})
        read = lambda s: [s.attributes.get(k) for k in (
            "media_title", "media_series_title", "media_season", "media_episode", "media_duration", "media_position")]
        assert read(shown) == ["Own", "Own series", "0", "7", 60, 1], shown.attributes
        assert shown.attributes["media_content_type"] == "tvshow"
        shown = await mp_show(watch_next=row, media={
            "state": "paused", "package": "com.example.stream", "title": "", "duration_ms": 0})
        assert shown.state == "paused" and read(shown) == ["Pilot", "Harbour", "2", "5", 1800, None], shown.attributes
        assert mp_entity.media_image_url == "https://example.com/row.jpg"
        shown = await mp_show(media=None)
        assert shown.state == "idle" and read(shown) == ["Pilot", "Harbour", "2", "5", 1800, None]
        for changed in ({"app": {"package": "com.example.music"}}, {"app": None},
                        {"app": front, "media": {"state": "playing", "package": "com.example.music", "title": "Song"}}):
            shown = await mp_show(**changed)
            assert read(shown)[1:5] == [None] * 4 and read(shown)[0] in (None, "Song"), (changed, shown.attributes)
        await mp_show(app=front, media=None, usage_stats_allowed=False)
        assert read(hass.states.get(mp_id)) == [None] * 6, "no app access, no row"
        print("PASS the episode comes from the player and Watch Next only fills gaps for the app in front")
    finally:
        switch_patch.stop()
        hass.states.async_remove("switch.tv")
        a.broken.clear()
        a.flags.clear()
        a.flags.update(saved_mp_flags)
        hass.config_entries.async_update_entry(x.entry, options=saved_mp_opts)
        await hass.async_block_till_done()
        await x.async_refresh()
    # Phase 2: timer_entity active/paused/idle + explicit countdown_until/countdown_format.
    from datetime import datetime, timedelta, timezone
    future_iso = (datetime.now(timezone.utc) + timedelta(minutes=12)).isoformat()
    hass.states.async_set("timer.oven", "active", {"friendly_name": "Oven", "finishes_at": future_iso})
    assert (await east("set_chip", id="oven_t", timer_entity="timer.oven"))["ok"]
    oven_put = a.seen("PUT", "chips/oven_t")[-1]
    assert oven_put["text"] == "Oven" and oven_put["icon"] == "mdi:timer-outline" and oven_put["countdown_until"] > 0
    hass.states.async_set("timer.oven", "paused", {"friendly_name": "Oven", "remaining": "0:08:15"})
    assert (await east("set_chip", id="oven_t", timer_entity="timer.oven"))["ok"]
    oven_paused = a.seen("PUT", "chips/oven_t")[-1]
    assert "Paused" in oven_paused["text"] and "countdown_until" not in oven_paused
    hass.states.async_set("timer.oven", "idle", {"friendly_name": "Oven"})
    assert (await east("set_chip", id="oven_t", timer_entity="timer.oven"))["ok"]
    assert len(a.seen("DELETE", "chips/oven_t")) >= 1
    assert (await east("set_chip", id="cd_raw", text="Pizza", countdown_until=2000000000, countdown_format="short"))["ok"]
    assert a.seen("PUT", "chips/cd_raw")[-1]["countdown_format"] == "short"
    print("PASS timer countdown chips mirror HA timer states (active, paused, idle) and forward countdown fields")
    # Live text: a clock and the time left in a card, checked against the rules every TV app uses.
    from datetime import date
    from importlib.util import module_from_spec, spec_from_file_location
    from homeassistant.util import dt as dt_util
    from custom_components.herald.services import spoken_text
    fixtures = Path(__file__).parents[1] / "fixtures"
    spec = spec_from_file_location("check_live_text", fixtures / "check_live_text.py")
    live_rules = module_from_spec(spec)
    spec.loader.exec_module(live_rules)
    live_cases = json.loads((fixtures / "live_text_r1.json").read_text())
    zone = hass.config.time_zone
    await hass.config.async_set_time_zone("Europe/Amsterdam")
    summer = int(datetime(2027, 7, 1, 16, 0, tzinfo=timezone.utc).timestamp())
    finishes = datetime.now(timezone.utc).replace(microsecond=0) + timedelta(minutes=42)
    hass.states.async_set("timer.dishwasher", "active", {"finishes_at": finishes.isoformat()})
    for value, expected in (
        ("2027-07-01 18:00", summer), ("2027-07-01T18:00:00", summer), ("2027-07-01T18:00:00+01:00", summer + 3600),
        ("2027-07-01T16:00:00Z", summer), (datetime(2027, 7, 1, 18, 0), summer), (dt_util.utc_from_timestamp(summer), summer),
        ("2020-01-01 00:00:00", 1577833200), ("timer.dishwasher", int(finishes.timestamp())),
    ):
        assert (await east("show_card", title="Dishwasher", message="Done in {remaining}", live_text=True,
                           countdown_until=value))["ok"], value
        sent = last(a, "cards")
        assert sent["countdown_until"] == expected and type(sent["countdown_until"]) is int, (value, sent)
        assert sent["live_text"] is True and sent["message"] == "Done in {remaining}", sent
        assert live_rules.error(sent) is None, sent
    await hass.config.async_set_time_zone(zone)
    assert (await east("show_card", title="{clock}", live_text=True))["ok"]
    assert last(a, "cards")["title"] == "{clock}" and "countdown_until" not in last(a, "cards")
    assert (await east("show_card", title="Plain {clock}", live_text=False))["ok"]
    posts = len(a.seen("POST", "cards"))
    for bad in ("tomorrow", "18:00", "", "2026-13-45 10:00", "1798027200", 1798027200, True, None, date(2026, 12, 24),
                "2200-01-01 00:00", "timer.", "sensor.dishwasher"):
        try:
            await east("show_card", title="Bad", live_text=True, countdown_until=bad)
        except vol.Invalid:
            pass
        else:
            raise AssertionError(f"accepted countdown_until {bad!r}")
    for bad in ("yes", 1, None):
        try:
            await east("show_card", title="Bad", live_text=bad)
        except vol.Invalid:
            pass
        else:
            raise AssertionError(f"accepted live_text {bad!r}")

    async def refused(**fields):
        try:
            await east("show_card", title="Dishwasher", **fields)
        except ServiceValidationError as exc:
            return str(exc)
        raise AssertionError(f"accepted {fields}")

    for fields in ({}, {"live_text": False}):
        assert "live_text" in await refused(countdown_until="timer.dishwasher", **fields)
    for state, attributes in (("idle", {}), ("paused", {"remaining": "0:08:15"}), ("unavailable", {})):
        hass.states.async_set("timer.dishwasher", state, attributes)
        assert "timer.dishwasher is not running" in await refused(live_text=True, countdown_until="timer.dishwasher"), state
    assert "timer.missing is not running" in await refused(live_text=True, countdown_until="timer.missing")
    hass.states.async_set("timer.dishwasher", "active", {})
    assert "has no end time" in await refused(live_text=True, countdown_until="timer.dishwasher")
    assert len(a.seen("POST", "cards")) == posts
    # Speech leaves the tokens out. The card keeps them.
    for case in live_cases["spoken"]:
        if case["out"]:
            assert spoken_text({"message": case["text"], "live_text": True}) == case["out"], case
            assert spoken_text({"announce_text": case["text"], "live_text": True}) == case["out"], case
        assert spoken_text({"message": case["text"]}) == case["text"], case
    assert spoken_text({"title": "Laundry done at {clock}", "message": "Oven {remaining} left", "live_text": True}) \
        == "Laundry done at. Oven left"
    assert (await east("show_card", title="Oven {remaining} left", live_text=True, announce=True))["ok"]
    sent = last(a, "cards")
    assert sent["title"] == "Oven {remaining} left" and sent["live_text"] is True, sent
    assert sent["announce"]["text"] == "Oven left" and "live_text" not in sent["announce"], sent
    a.flags["live_text_v1"] = False
    await x.async_refresh()
    posts = len(a.seen("POST", "cards"))
    for live in (True, False):
        reply = await east("show_card", title="Old {clock}", live_text=live)
        assert not reply["ok"] and reply["error"] == "update the TV app to show live text", reply
    assert len(a.seen("POST", "cards")) == posts
    assert (await east("show_card", title="Old {clock}"))["ok"] and last(a, "cards")["title"] == "Old {clock}"
    a.flags["live_text_v1"] = True
    await x.async_refresh()
    print("PASS live text takes a date and time or a running timer, stays out of speech and needs a current TV app")
    # Phase 3 & 4: set_display.dnd and audio_focus (pause/duck).
    assert (await east("set_display", dnd=True))["ok"]
    assert a.settings["display"]["dnd"] is True
    assert (await east("set_display", dnd=False))["ok"]
    assert (await east("show_card", title="Doorbell", style={"audio_focus": "pause"}))["ok"]
    assert a.seen("POST", "cards")[-1]["style"]["audio_focus"] == "pause"
    assert (await east("announce", message="Dinner", audio_focus="pause"))["ok"]
    assert a.seen("POST", "announce")[-1]["audio_focus"] == "pause"
    print("PASS set_display dnd and audio_focus pause/duck forward cleanly")
    # Phase 5 & 6: stateful control chips, native metrics cards, and web/lovelace_path resolution.
    assert (await east("set_chip", id="lamp_ctrl", text="Lamp", state="on", kind="control",
                       button={"id": "toggle", "label": "Turn off Lamp", "keep": True}))["ok"]
    lamp_put = a.seen("PUT", "chips/lamp_ctrl")[-1]
    assert lamp_put["state"] == "on" and lamp_put["kind"] == "control"
    assert (await east("show_card", title="Laundry",
                       metrics=[{"label": "Washer", "value": "72%", "progress": 72, "color": "#4FC3F7"}]))["ok"]
    assert a.seen("POST", "cards")[-1]["metrics"][0]["progress"] == 72
    assert (await east("show_card", title="Weather",
                       web={"lovelace_path": "/lovelace/weather?kiosk", "height": 340, "zoom": 90}))["ok"]
    web_post = a.seen("POST", "cards")[-1]["web"]
    assert web_post["url"].endswith("/lovelace/weather?kiosk") and "lovelace_path" not in web_post
    assert web_post["height"] == 340 and web_post["zoom"] == 90
    bad_lp = await east("show_card", title="Bad", web={"lovelace_path": "no-slash"})
    assert not bad_lp["ok"] and "start with /" in bad_lp["error"]
    # A TV without a web engine gets a clear answer, and nothing is sent to it.
    web_posts = len(a.seen("POST", "cards"))
    x.data["webview_available"] = False
    no_web = await east("show_card", title="Weather", web={"url": "https://example.com/"})
    assert not no_web["ok"] and "can’t show web pages" in no_web["error"], no_web
    x.data["webview_available"] = True
    assert (await east("show_card", title="Weather", web={"url": "https://example.com/"}))["ok"]
    x.data.pop("webview_available")
    # Without a local address the cloud one is never used: it always ends at a sign-in page.
    from homeassistant.helpers.network import NoURLAvailableError
    with patch("custom_components.herald.services.get_url", side_effect=NoURLAvailableError) as local_url:
        no_url = await east("show_card", title="Weather", web={"lovelace_path": "/lovelace/weather"})
    assert not no_url["ok"] and "Home Assistant URL" in no_url["error"], no_url
    assert local_url.call_args.kwargs == {"prefer_external": False, "allow_cloud": False}, local_url.call_args
    assert len(a.seen("POST", "cards")) == web_posts + 1
    for surf in ("sweep", "radial"):
        assert (await east("show_card", title=f"Surf {surf}", style={"surface": surf}))["ok"]
        assert a.seen("POST", "cards")[-1]["style"]["surface"] == surf
    assert (await east("show_card", title="RelArt", image={"url": "/api/media_player_proxy/test?token=ok"}))["ok"]
    assert a.seen("POST", "cards")[-1]["image"]["url"].startswith("http") and a.seen("POST", "cards")[-1]["image"]["url"].endswith("/api/media_player_proxy/test?token=ok")
    print("PASS quick control chip fields, native metrics cards, lovelace_path, sweep/radial surfaces, and relative image URLs work")
    # Real Home Assistant blueprint loading and execution (every automation and script blueprint, default empty target_tvs and edge cases).
    import shutil
    from homeassistant.setup import async_setup_component

    cfg_dir = Path(hass.config.config_dir)
    for bp_domain in ("automation", "script"):
        bp_src = Path(__file__).parents[2] / f"blueprints/{bp_domain}/herald"
        bp_dst = cfg_dir / f"blueprints/{bp_domain}/herald"
        bp_dst.mkdir(parents=True, exist_ok=True)
        for bp_file in bp_src.glob("*.yaml"):
            shutil.copy2(bp_file, bp_dst / bp_file.name)
    hass.states.async_set("binary_sensor.bp_wall", "off")
    hass.states.async_set("camera.bp_drive", "idle")
    hass.states.async_set("binary_sensor.bp_doorbell", "off")
    hass.states.async_set("camera.bp_front", "idle")
    hass.states.async_set("timer.bp_kitchen", "idle", {"friendly_name": "Kitchen"})
    hass.states.async_set("media_player.bp_stereo", "paused", {"media_title": "Old", "media_artist": "Artist"})
    hass.states.async_set("sensor.bp_phone", "idle")
    hass.states.async_set("binary_sensor.bp_motion", "off")
    hass.states.async_set("input_boolean.bp_show_metrics", "off")
    hass.states.async_set("sensor.bp_washer", "72", {"friendly_name": "Washer", "unit_of_measurement": "%"})
    hass.states.async_set("sensor.bp_battery", "unavailable", {"friendly_name": "Battery", "unit_of_measurement": "%"})
    hass.states.async_set("sensor.bp_solar", "1234", {"friendly_name": "Solar", "unit_of_measurement": "W"})
    cfg_yaml = cfg_dir / "configuration.yaml"
    existing_cfg = yaml.safe_load(cfg_yaml.read_text()) if cfg_yaml.exists() else {}
    existing_cfg = existing_cfg if isinstance(existing_cfg, dict) else {}
    existing_cfg["automation"] = [
        {
            "id": "bp_wall_test", "alias": "BP Wall",
            "use_blueprint": {
                "path": "herald/doorbell_camera_wall.yaml",
                "input": {"trigger_entity": "binary_sensor.bp_wall",
                          "cameras": ["camera.bp_front", "camera.bp_drive"],
                          "target_tvs": [x.device_id],
                          "play_chime": True, "pause_playback": True},
            },
        },
        {
            "id": "bp_doorbell_test",
            "alias": "BP Doorbell",
            "use_blueprint": {
                "path": "herald/doorbell_camera_pip.yaml",
                "input": {
                    "trigger_entity": "binary_sensor.bp_doorbell",
                    "camera_entity": "camera.bp_front",
                },
            },
        },
        {
            "id": "bp_timer_test",
            "alias": "BP Timer",
            "use_blueprint": {
                "path": "herald/live_timer_chip.yaml",
                "input": {"timer_entity": "timer.bp_kitchen"},
            },
        },
        {
            "id": "bp_np_test",
            "alias": "BP Now Playing",
            "use_blueprint": {
                "path": "herald/now_playing_toast.yaml",
                "input": {"media_player": "media_player.bp_stereo"},
            },
        },
        {
            "id": "bp_phone_test",
            "alias": "BP Phone",
            "use_blueprint": {
                "path": "herald/phone_notification_mirror.yaml",
                "input": {"notification_sensor": "sensor.bp_phone"},
            },
        },
        {
            "id": "bp_motion_test",
            "alias": "BP Motion",
            "use_blueprint": {
                "path": "herald/doorbell_camera_pip.yaml",
                "input": {
                    "trigger_entity": "binary_sensor.bp_motion",
                    "camera_entity": "camera.bp_front",
                    "max_seconds": 0,
                    "play_chime": False,
                },
            },
        },
        {
            "id": "bp_metrics_test",
            "alias": "BP Metrics",
            "use_blueprint": {
                "path": "herald/live_metrics_card.yaml",
                "input": {
                    "show_while": "input_boolean.bp_show_metrics",
                    "sensors": ["sensor.bp_washer", "sensor.bp_battery", "sensor.bp_solar"],
                    "card_title": "Laundry",
                },
            },
        },
    ]
    existing_cfg["script"] = {
        "bp_frigate": {
            "use_blueprint": {
                "path": "herald/frigate_camera.yaml",
                "input": {"camera_entity": "camera.bp_drive", "seconds": 27,
                          "target_tvs": [x.device_id]},
            },
        },
        "bp_dash_test": {
            "use_blueprint": {
                "path": "herald/show_dashboard.yaml",
                "input": {"dashboard_path": " /lovelace/weather?kiosk ", "height": 50, "seconds": 0},
            },
        },
    }
    cfg_yaml.write_text(yaml.safe_dump(existing_cfg))
    await hass.services.async_call("automation", "reload", blocking=True)
    if "script" in hass.config.components:
        await hass.services.async_call("script", "reload", blocking=True)
    else:
        assert await async_setup_component(hass, "script", {"script": existing_cfg["script"]})
    await hass.async_block_till_done()
    assert len(hass.states.async_all("automation")) == 7
    assert hass.states.get("script.bp_dash_test") is not None
    cam_bp_id = "bp_cam_" + hashlib.sha256(b"bp_doorbell_test|camera.bp_front").hexdigest()[:24]
    timer_bp_id = f"bp_timer_timer_bp_kitchen_{hashlib.sha256(b'timer.bp_kitchen').hexdigest()[:8]}"
    np_bp_id = f"bp_np_media_player_bp_stereo_{hashlib.sha256(b'media_player.bp_stereo').hexdigest()[:8]}"
    with patch("homeassistant.components.camera.async_get_stream_source", return_value=stream):
        wall_id = None
        for _ in range(2):
            before_wall = len(a.seen("POST", "monitors"))
            hass.states.async_set("binary_sensor.bp_wall", "on")
            await until(lambda: len(a.seen("POST", "monitors")) > before_wall)
            wall = a.seen("POST", "monitors")[-1]
            assert wall["mode"] == "wall" and wall["max"] == len(wall["streams"]) == 2, wall
            assert wall["style"] == {"duration": 20, "sound": "chime", "audio_focus": "pause",
                                     "focus_while_shown": True}, wall
            assert wall["id"].startswith("wall_") and wall_id in (None, wall["id"])
            wall_id = wall["id"]
            hass.states.async_set("binary_sensor.bp_wall", "off")
            await hass.async_block_till_done()
        before_b = len(b.seen("POST", "cards"))
        await hass.services.async_call("script", "turn_on", {"entity_id": "script.bp_frigate"}, blocking=True)
        await hass.async_block_till_done()
        cam = a.seen("POST", "cards")[-1]
        assert cam["id"].startswith("frigate_") and cam["video"]["url"] == stream, cam
        assert cam["style"] == {"duration": 27, "sound": "none"} and cam["look"] == "viewport"
        assert len(b.seen("POST", "cards")) == before_b
    print("PASS timed camera wall refresh, optional audio and targeted Frigate companion")
    # 1. Doorbell blueprint with empty target_tvs sends video.camera to all TVs.
    cards_before = len(a.seen("POST", "cards"))
    with patch("homeassistant.components.camera.async_get_stream_source", return_value=stream):
        hass.states.async_set("binary_sensor.bp_doorbell", "on")
        await until(lambda: len(a.seen("POST", "cards")) > cards_before)
    doorbell_card = a.seen("POST", "cards")[-1]
    assert doorbell_card["id"] == cam_bp_id and len(doorbell_card["id"]) <= 60 and doorbell_card["look"] == "viewport", doorbell_card
    assert doorbell_card["video"]["url"] == stream
    # 2. Live timer blueprint with empty target_tvs puts countdown chip.
    hass.states.async_set("timer.bp_kitchen", "active", {"friendly_name": "Kitchen", "finishes_at": future_iso})
    await until(lambda: len(a.seen("PUT", f"chips/{timer_bp_id}")) >= 1)
    assert len(timer_bp_id) <= 60 and a.seen("PUT", f"chips/{timer_bp_id}")[-1]["countdown_until"] > 0
    # 3. Now-playing blueprint: relative entity_picture + missing album (no "None"), then missing entity_picture.
    cards_before = len(a.seen("POST", "cards"))
    hass.states.async_set(
        "media_player.bp_stereo",
        "playing",
        {
            "media_title": "Blue in Green",
            "media_artist": "Miles Davis",
            "media_album_name": None,
            "entity_picture": "/api/media_player_proxy/media_player.bp_stereo?token=tok1",
        },
    )
    await until(lambda: len(a.seen("POST", "cards")) > cards_before)
    np_rel = a.seen("POST", "cards")[-1]
    assert np_rel["id"] == np_bp_id and len(np_rel["id"]) <= 60, np_rel
    assert np_rel["look"] == "glass", f"Now Playing blueprint should default to Free look, got {np_rel.get('look')}"
    assert np_rel["title"] == "Blue in Green" and np_rel["message"] == "Miles Davis"
    assert np_rel["image"]["url"].startswith("http") and "tok1" in np_rel["image"]["url"]
    cards_before = len(a.seen("POST", "cards"))
    hass.states.async_set(
        "media_player.bp_stereo",
        "playing",
        {
            "media_title": "So What",
            "media_artist": "Miles Davis",
            "media_album_name": None,
            "entity_picture": None,
        },
    )
    await until(lambda: len(a.seen("POST", "cards")) > cards_before)
    np_no_art = a.seen("POST", "cards")[-1]
    assert np_no_art["title"] == "So What" and "image" not in np_no_art
    # 4. Phone notification mirror with missing android.title falls back to package without error.
    cards_before = len(a.seen("POST", "cards"))
    hass.states.async_set(
        "sensor.bp_phone",
        "Package delivered",
        {"package": "com.example.delivery", "is_ongoing": False, "android.title": None, "android.text": "At front door"},
    )
    await until(lambda: len(a.seen("POST", "cards")) > cards_before)
    phone_card = a.seen("POST", "cards")[-1]
    assert phone_card["title"] == "com.example.delivery" and phone_card["message"] == "At front door"
    # 5. Numeric and boolean-looking titles/messages stay strings instead of failing schema validation.
    cards_before = len(a.seen("POST", "cards"))
    hass.states.async_set(
        "media_player.bp_stereo",
        "playing",
        {"media_title": "1979", "media_artist": "True", "media_album_name": "42", "entity_picture": None},
    )
    await until(lambda: len(a.seen("POST", "cards")) > cards_before)
    np_num = a.seen("POST", "cards")[-1]
    assert np_num["title"] == "1979" and np_num["message"] == "True · 42", np_num
    cards_before = len(a.seen("POST", "cards"))
    hass.states.async_set(
        "sensor.bp_phone",
        "42",
        {"package": "com.example.num", "is_ongoing": False, "android.title": "True", "android.text": "123456"},
    )
    await until(lambda: len(a.seen("POST", "cards")) > cards_before)
    phone_num = a.seen("POST", "cards")[-1]
    assert phone_num["title"] == "True" and phone_num["message"] == "123456", phone_num
    # A restart restores the last notification: it is not shown again.
    cards_before = len(a.seen("POST", "cards"))
    phone = dict(hass.states.get("sensor.bp_phone").attributes)
    hass.states.async_set("sensor.bp_phone", "unavailable", {"restored": True})
    await hass.async_block_till_done()
    hass.states.async_set("sensor.bp_phone", "43", phone)
    await hass.async_block_till_done()
    assert len(a.seen("POST", "cards")) == cards_before
    # 6. Motion camera with "Longest time on screen" 0 posts a sticky card (no fixed duration, no chime).
    cards_before = len(a.seen("POST", "cards"))
    with patch("homeassistant.components.camera.async_get_stream_source", return_value=stream):
        hass.states.async_set("binary_sensor.bp_motion", "on")
        await until(lambda: len(a.seen("POST", "cards")) > cards_before)
    motion_card = a.seen("POST", "cards")[-1]
    assert motion_card["id"] != cam_bp_id and motion_card["id"].startswith("bp_cam_") and motion_card["style"]["duration"] == 0, motion_card
    assert motion_card["style"]["sound"] == "none" and motion_card["video"]["url"] == stream
    assert doorbell_card["style"]["duration"] == 120, doorbell_card
    # 7. Pro Live Metrics card: % sensors get a clamped progress bar, unavailable % sensors none; off clears by ID.
    metrics_bp_id = f"bp_metrics_{hashlib.sha256(b'automation.bp_metrics').hexdigest()[:12]}"
    cards_before = len(a.seen("POST", "cards"))
    hass.states.async_set("input_boolean.bp_show_metrics", "on")
    await until(lambda: len(a.seen("POST", "cards")) > cards_before)
    metrics_card = a.seen("POST", "cards")[-1]
    assert metrics_card["id"] == metrics_bp_id and metrics_card["title"] == "Laundry", metrics_card
    assert metrics_card["look"] == "blueprint" and metrics_card["style"]["duration"] == 45, metrics_card
    assert metrics_card["announce"] is False, metrics_card
    rows = metrics_card["metrics"]
    assert [r["label"] for r in rows] == ["Washer", "Battery", "Solar"], rows
    assert rows[0]["progress"] == 72 and "72" in rows[0]["value"] and "%" in rows[0]["value"], rows
    assert "progress" not in rows[1] and "progress" not in rows[2] and "W" in rows[2]["value"], rows
    deletes_before = len(a.seen("DELETE", f"cards/{metrics_bp_id}"))
    hass.states.async_set("input_boolean.bp_show_metrics", "off")
    await until(lambda: len(a.seen("DELETE", f"cards/{metrics_bp_id}")) > deletes_before)
    # 8. Pro dashboard script: trimmed path, small height raised to 120, 0 seconds is sticky, frameless without a title.
    cards_before = len(a.seen("POST", "cards"))
    await hass.services.async_call("script", "bp_dash_test", blocking=True)
    await until(lambda: len(a.seen("POST", "cards")) > cards_before)
    dash_card = a.seen("POST", "cards")[-1]
    assert dash_card["id"] == f"bp_dash_{hashlib.sha256(b'/lovelace/weather?kiosk').hexdigest()[:12]}", dash_card
    assert dash_card["web"]["url"].endswith("/lovelace/weather?kiosk") and dash_card["web"]["height"] == 120, dash_card
    assert dash_card["web"]["zoom"] == 100 and dash_card["style"]["duration"] == 0 and "title" not in dash_card, dash_card
    assert dash_card["buttons"] == [{"id": "close", "label": "Close", "action": "dismiss"}], dash_card
    print("PASS all automation and script blueprints load and fire cleanly in real Home Assistant across empty target_tvs and null-attribute edge cases")
    # Doorbell answer mode T04: default inputs send the base payload; answer inputs and follow-motion.
    assert doorbell_card["buttons"] == [
        {"id": "expand", "label": "Expand", "action": "expand"},
        {"id": "dismiss", "label": "Dismiss", "action": "dismiss"},
    ], doorbell_card
    assert doorbell_card["style"] == {"duration": 120, "sound": "chime", "audio_focus": "duck"}, doorbell_card
    assert "muted" not in doorbell_card["video"], doorbell_card
    assert set(doorbell_card) == {"id", "category", "look", "title", "video", "buttons", "style"}, doorbell_card
    hass.states.async_set("binary_sensor.bp_answer", "off")
    hass.states.async_set("camera.bp_side", "idle")
    hass.states.async_set("binary_sensor.bp_porch_ring", "off")
    hass.states.async_set("camera.bp_porch", "idle")
    hass.states.async_set("binary_sensor.bp_yard_a", "off")
    hass.states.async_set("binary_sensor.bp_yard_b", "off")
    spoken = []

    async def fake_speak(call):
        spoken.append(dict(call.data))

    # The suite loads tts for announcements; stand in for tts.speak and restore it after.
    real_speak = hass.services._services.get("tts", {}).get("speak")
    hass.services.async_register("tts", "speak", fake_speak)
    existing_cfg["automation"] += [
        {
            "id": "bp_answer_test",
            "alias": "BP Answer",
            "use_blueprint": {
                "path": "herald/doorbell_camera_pip.yaml",
                "input": {
                    "trigger_entity": "binary_sensor.bp_answer",
                    "camera_entity": "camera.bp_side",
                    "pause_playback": True,
                    "doorbell_audio": True,
                    "reply_speaker": "media_player.bp_stereo",
                    "reply_tts": "tts.bp_voice",
                    "reply_1": "Be right there",
                    "reply_2": "Please leave it at the door",
                },
            },
        },
        {
            # One reply, with the other left null by hand: no "None" button and a stale reply_2 press is ignored.
            "id": "bp_one_reply_test",
            "alias": "BP One Reply",
            "use_blueprint": {
                "path": "herald/doorbell_camera_pip.yaml",
                "input": {
                    "trigger_entity": "binary_sensor.bp_porch_ring",
                    "camera_entity": "camera.bp_porch",
                    "reply_speaker": "media_player.bp_stereo",
                    "reply_tts": "tts.bp_voice",
                    "reply_1": "On my way",
                    "reply_2": None,
                },
            },
        },
        {
            "id": "bp_follow_test",
            "alias": "BP Follow",
            "use_blueprint": {
                "path": "herald/monitor_follow_motion.yaml",
                "input": {
                    "monitor_id": "yard",
                    "motion_sensors": ["binary_sensor.bp_yard_a", "binary_sensor.bp_yard_b"],
                    "return_seconds": 10,
                },
            },
        },
    ]
    for behavior, mid in (("existing", ""), ("persistent", "porch"), ("motion_only", "gate")):
        motion_input = {
            "target_tvs": [x.device_id], "return_seconds": 10.0,
            "motion_sensors": ["binary_sensor.bp_yard_a", "binary_sensor.bp_yard_b"],
        }
        if mid:
            motion_input.update(behavior=behavior, monitor_id=mid, restore_on_start=True,
                                cameras=["camera.bp_side", "camera.bp_porch"])
        existing_cfg["automation"].append({
            "id": f"bp_{behavior}_test", "alias": f"BP Test {behavior}",
            "use_blueprint": {"path": "herald/monitor_follow_motion.yaml", "input": motion_input},
        })
    cfg_yaml.write_text(yaml.safe_dump(existing_cfg))
    await hass.services.async_call("automation", "reload", blocking=True)
    await hass.async_block_till_done()
    assert len(hass.states.async_all("automation")) == 13
    for auto in ("automation.bp_answer", "automation.bp_one_reply", "automation.bp_follow"):
        assert hass.states.get(auto).state == "on", hass.states.get(auto)
    side_id = "bp_cam_" + hashlib.sha256(b"bp_answer_test|camera.bp_side").hexdigest()[:24]
    cards_before = len(a.seen("POST", "cards"))
    with patch("homeassistant.components.camera.async_get_stream_source", return_value=stream):
        hass.states.async_set("binary_sensor.bp_answer", "on")
        await until(lambda: len(a.seen("POST", "cards")) > cards_before)
    answer_card = a.seen("POST", "cards")[-1]
    assert answer_card["id"] == side_id, answer_card
    assert answer_card["buttons"] == [
        {"id": "expand", "label": "Expand", "action": "expand"},
        {"id": "dismiss", "label": "Dismiss", "action": "dismiss"},
        {"id": "reply_1", "label": "Be right there", "action": "event", "keep": True},
        {"id": "reply_2", "label": "Please leave it at the d", "action": "event", "keep": True},
    ], answer_card
    assert answer_card["style"]["audio_focus"] == "pause" and answer_card["style"]["focus_while_shown"] is True, answer_card
    assert answer_card["video"]["muted"] is False and answer_card["video"]["url"] == stream, answer_card
    # A press on another card is ignored; the reply speaks its full text on the chosen speaker.
    async def press(card_id, button):
        await x.process_event({"type": "card.button", "id": card_id, "button": button,
                               "time": int(time.time() * 1000), "seq": time.monotonic_ns()})

    await press("other_card", "reply_1")
    await press(side_id, "reply_2")
    await until(lambda: len(spoken) >= 1)
    await hass.async_block_till_done()
    assert len(spoken) == 1, spoken
    assert spoken[0]["message"] == "Please leave it at the door", spoken
    assert spoken[0]["media_player_entity_id"] == "media_player.bp_stereo", spoken
    assert "tts.bp_voice" in str(spoken[0]["entity_id"]), spoken
    porch_id = "bp_cam_" + hashlib.sha256(b"bp_one_reply_test|camera.bp_porch").hexdigest()[:24]
    cards_before = len(a.seen("POST", "cards"))
    with patch("homeassistant.components.camera.async_get_stream_source", return_value=stream):
        hass.states.async_set("binary_sensor.bp_porch_ring", "on")
        await until(lambda: len(a.seen("POST", "cards")) > cards_before)
    porch_card = a.seen("POST", "cards")[-1]
    assert porch_card["id"] == porch_id, porch_card
    assert porch_card["buttons"] == [
        {"id": "expand", "label": "Expand", "action": "expand"},
        {"id": "dismiss", "label": "Dismiss", "action": "dismiss"},
        {"id": "reply_1", "label": "On my way", "action": "event", "keep": True},
    ], porch_card
    await press(porch_id, "reply_2")
    await press(porch_id, "reply_1")
    await until(lambda: len(spoken) >= 2)
    await hass.async_block_till_done()
    assert [s["message"] for s in spoken] == ["Please leave it at the door", "On my way"], spoken
    # Exercise a real, reloaded automation with the default ID and both managed modes.
    default_path = "monitors/monitor/select"
    managed_path = "monitors/gate/motion"
    persistent_path = "monitors/porch/motion"
    sensors = ["binary_sensor.bp_yard_a", "binary_sensor.bp_yard_b"]
    cameras = ["camera.bp_side", "camera.bp_porch"]

    def restarted(box):
        hass.bus.async_fire("herald_event", {"type": "receiver.started", "device_id": box.device_id})

    other_calls = len(b.seen("POST", default_path))
    with patch("homeassistant.components.camera.async_get_stream_source", return_value=stream):
        restarted(y)
        await hass.async_block_till_done()
        assert not a.seen("POST", managed_path) and not b.seen("POST", persistent_path)
        restarted(x)
        await until(lambda: "porch" in a.motion)
        assert a.motion["porch"]["index"] == 0 and "gate" not in a.motion
        assert not a.seen("POST", default_path)
        hass.states.async_set(sensors[1], "on")
        await until(lambda: "gate" in a.motion and a.motion["porch"]["index"] == 1)
        await until(lambda: len(a.seen("POST", default_path)) == 1)
        assert a.seen("POST", default_path) == [{"index": 1}]
        assert a.seen("POST", "monitors/yard/select")[-1] == {"index": 1}
        assert a.motion["gate"]["index"] == 1 and len(a.motion["gate"]["streams"]) == 2
        assert a.motion["gate"]["hold_seconds"] == 100 and "hold_seconds" not in a.motion["porch"]
        renewal = dict(automation="automation.bp_test_motion_only", behavior="motion_only",
                       phase="renew", index=0, sensors=sensors, cameras=cameras, quiet_seconds=10, id="gate")
        assert (await east("follow_motion", **renewal))["renewed"]
        assert "index" not in a.seen("POST", managed_path)[-1] and a.motion["gate"]["index"] == 1
        assert not b.seen("POST", managed_path) and len(b.seen("POST", default_path)) == other_calls
        assert len(a.seen("POST", persistent_path)) == 3  # select, create, switch
        # Simulate a receiver losing all its monitors while motion is still active.
        a.motion.clear()
        restarted(x)
        await until(lambda: "gate" in a.motion and "porch" in a.motion)
        assert a.motion["gate"]["index"] == a.motion["porch"]["index"] == 1
        hass.states.async_set(sensors[1], "off")
        await until(lambda: "gate" not in a.motion and a.motion["porch"]["index"] == 0)
        await until(lambda: len(a.seen("POST", default_path)) == 2)
        assert a.seen("POST", default_path)[-1] == {"index": 0}
        assert a.seen("POST", "monitors/yard/select")[-1] == {"index": 0}
        assert a.seen("POST", managed_path)[-1]["close"] is True
        assert not (await east("follow_motion", **renewal))["renewed"] and "gate" not in a.motion
        assert all("owner" in request for request in a.seen("POST", managed_path))
    print("PASS default monitor ID, explicit legacy configuration, managed motion and TV-specific restart and quiet")

    inputs = dict(automation="automation.bp_test", behavior="existing", phase="motion",
                  sensors=sensors, index=1)
    missing = (404, {"ok": False, "error": "unknown monitor"})
    a.next["POST", default_path] = missing
    assert (await east("follow_motion", **inputs))["id"] == "follow"
    a.next["POST", default_path] = missing
    with patch.dict(x.data, {"active_monitors": [{"id": "manual_view"}]}):
        reply = await east("follow_motion", **inputs, id="monitor")
        assert reply["last_polled_monitor_ids"] == ["manual_view"]
    assert reply["status"] == 404 and len(a.seen("POST", "monitors/follow/select")) == 1
    # An unavailable or unloaded device must not block a healthy target or start a camera.
    # A previous failed poll must not suppress the first motion after recovery.
    before_select = len(a.seen("POST", default_path))
    with patch.object(x, "last_update_success", False):
        assert (await east("follow_motion", **inputs))["ok"]
        assert x.last_update_success
    assert len(a.seen("POST", default_path)) == before_select + 1
    with patch.object(x, "last_update_success", False), patch.object(
        x, "request", side_effect=ApiError(error="connection refused")
    ) as offline:
        assert (await east("follow_motion", **inputs))["error"] == "connection refused"
        assert [call.args for call in offline.await_args_list] == [("GET", "status")] * 2
    with patch.object(x, "request", side_effect=ApiError(error="connection dropped")) as once:
        assert (await east("follow_motion", **inputs))["error"] == "connection dropped"
        assert once.await_count == 1 and once.await_args.args[0] == "POST"
    with patch.object(x.health, "interrupted", True), patch.object(x, "request", wraps=x.request) as after_failure:
        assert x.last_update_success
        assert (await east("follow_motion", **inputs))["ok"]
        assert [call.args[:2] for call in after_failure.await_args_list] == [("GET", "status"), ("POST", default_path)]
    with patch.object(x, "last_update_success", False), patch.object(x, "auth_failed", True), patch.object(x, "request") as no_request:
        assert (await east("follow_motion", **inputs))["error"] == "unauthorized"
        assert not no_request.called
    print("PASS motion probes stale availability, retries reads only and respects authentication")
    with patch.object(x, "request", side_effect=ApiError()) as offline:
        replies = await action(hass, "follow_motion", **inputs, device_id=[x.device_id, y.device_id, "gone"])
        assert replies[y.device_id]["ok"] and replies[x.device_id]["error"] == "cannot connect"
        assert replies["gone"]["error"] == "TV unloaded" and offline.await_count == 1
        assert x.last_motion["ok"] is False
    managed = {**inputs, "behavior": "persistent", "id": "private_test", "cameras": cameras}
    with patch.object(herald_services, "prepare_monitor") as prepare:
        for invalid in ({"device_id": []}, {"device_id": [x.device_id], "cameras": [cameras[0]]},
                        {"device_id": [x.device_id], "cameras": ["light.wrong", cameras[1]]},
                        {"device_id": [x.device_id], "cameras": [cameras[1]] * 2},
                        {"device_id": [x.device_id], "index": 2}):
            try:
                await action(hass, "follow_motion", **{**managed, **invalid})
            except ServiceValidationError:
                pass
            else:
                raise AssertionError(invalid)
        assert (await east("follow_motion", **{**managed, "phase": "quiet"}))["state"] == "absent"
        with patch.dict(x.data, {"pro": False}):
            assert "Pro required" in (await east("follow_motion", **managed))["error"]
        with patch.dict(x.data, {"monitor_motion_v1": False}), patch.dict(a.flags, {"monitor_motion_v1": False}):
            assert "update" in (await east("follow_motion", **managed))["error"]
        a.next["POST", "monitors/private_test/motion"] = (409, {"ok": False, "error": "monitor conflict"})
        assert (await east("follow_motion", **managed))["status"] == 409
        assert not prepare.called
    # Creating a motion monitor uses the same LG policy as creating a regular monitor.
    options = dict(x.entry.options)
    hass.config_entries.async_update_entry(x.entry, options={**options, "webos_playback": "protect"})
    try:
        with patch.dict(x.data, {"edition": "webos", "video_transports": ["direct", "push"], "stream_push_v1": True}):
            result = await east("follow_motion", **managed)
            assert result["ok"], result
            feeds = a.motion["private_test"]["streams"]
            assert all("push" in feed and "url" not in feed for feed in feeds), feeds
    finally:
        hass.config_entries.async_update_entry(x.entry, options=options)
    print("PASS implicit follow fallback, explicit ID isolation, unavailable TV, conflicts and creation guards")
    if real_speak is not None:
        hass.services._services["tts"]["speak"] = real_speak
    else:
        hass.services.async_remove("tts", "speak")
    print("PASS doorbell answer and follow-motion blueprints")
    assert (await east("delete_look", id="custom"))["ok"] and not a.settings["looks"]
    # A saved name may have a different ID in each room. Use the ID on the wire.
    original = [list(tv.settings["looks"]) for tv in (a, b)]
    for tv, key in ((a, "movie_east"), (b, "movie_west")):
        tv.settings["looks"] = [{"name": "Movie Night", "id": key, "style": {"padding": "compact"}}]
    for service, method, path, data in (
        ("show_card", "POST", "cards", {"title": "Hi"}),
        ("set_chip", "PUT", "chips/check_look", {"id": "check_look", "text": "On"}),
        ("show_monitor", "POST", "monitors", {"streams": ["rtsp://fixture.invalid/live"]}),
        ("set_display", "PUT", "settings", {}),
    ):
        field = "chip_look" if service == "set_display" else "look"
        result = await action(hass, service, device_id=[x.device_id, y.device_id], **data, **{field: "Movie Night"})
        assert all(result[key]["ok"] for key in (x.device_id, y.device_id)), (service, result)
        for tv, key in ((a, "movie_east"), (b, "movie_west")):
            sent = tv.seen(method, path)[-1]
            assert sent.get("display", sent)[field] == key, (service, sent)
    a.settings["looks"].extend([
        {"name": "Movie Night", "id": "second", "style": {}},
        {"name": "movie_east", "id": "other", "style": {}},
        {"name": "glass", "id": "third", "style": {}},
    ])
    for key in ("glass", "movie_east"):
        assert (await east("show_card", title="ID", look=key))["ok"]
        assert a.seen("POST", "cards")[-1]["look"] == key
    posts = len(a.seen("POST", "cards"))
    duplicate = await east("show_card", title="Ambiguous", look="Movie Night")
    assert not duplicate["ok"] and "movie_east" in duplicate["error"] and "second" in duplicate["error"]
    unknown = await east("show_card", title="Unknown", look="Not here")
    assert not unknown["ok"] and unknown["stage"] == "prepare"
    assert len(a.seen("POST", "cards")) == posts
    for tv, old in zip((a, b), original, strict=True):
        tv.settings["looks"] = old
        tv.settings["display"]["chip_look"] = "glass"
    print("PASS saved Look names resolve per TV, IDs win and ambiguous or unknown names cannot send")

    for service, fields in (("save_look", {"style": {}}), ("delete_look", {})):
        reply = await east(service, id="glass", **fields)
        assert reply["status"] == 409 and reply["error"] == "built-in look"
        before = writes()
        try:
            await east(service, id="bad/id", **fields)
        except Exception as exc:

            assert isinstance(exc, (vol.Invalid, ServiceValidationError))
        else:
            raise AssertionError("invalid look id accepted")
        assert writes() == before
    print(
        "PASS save_look creates and replaces, delete_look removes, and a built-in refusal keeps its error"
    )
    for icon in ("image:picture", "emoji:🔔"):
        assert (
            await east("set_chip", id="chip", look="pill", position="top", icon=icon)
        )["ok"]
        assert a.seen("PUT", "chips/chip")[-1] == {
            "look": "pill",
            "position": "top",
            "icon": icon,
        }
    print("PASS set_chip passes look, position and picture or emoji icons")
    b.announce_supported = False
    reply = await action(hass, "show_card", announce=True, title="Older box")
    assert (
        reply[x.device_id]["ok"]
        and not reply[y.device_id]["ok"]
        and reply[y.device_id]["error"] == "unsupported"
    )
    print(
        "PASS a spoken show_card to a box without announce support is reported unsupported"
    )

    entity = er.async_get(hass).async_get_entity_id(
        "notify", "herald", f"{x.entry.unique_id}_notify"
    )
    result = await action(hass, "stop", entity_id=entity, device_id=[x.device_id])
    assert list(result) == [x.device_id]
    # Herald's TV media_player targets the same TV as its notify entity; nothing else does.
    registry = er.async_get(hass)
    tv_player = registry.async_get("media_player.east")
    assert tv_player and tv_player.platform == "herald" and tv_player.device_id == x.device_id
    for targets in (
        {"entity_id": "media_player.east"},
        {"entity_id": "media_player.east", "device_id": [x.device_id]},
    ):
        result = await action(hass, "set_hud", state="open", **targets)
        assert list(result) == [x.device_id] and result[x.device_id]["open"], (targets, result)
    assert a.flags["hud_open"]
    await action(hass, "set_hud", entity_id="media_player.east", state="closed")
    assert not a.flags["hud_open"]
    unrelated = registry.async_get_or_create(
        "media_player", "demo", "herald-unrelated-player",
        suggested_object_id="unrelated", device_id=x.device_id,
    )
    other = next(
        e.entity_id for e in er.async_entries_for_device(registry, x.device_id)
        if e.platform == "herald" and e.domain in ("switch", "event")
    )
    try:
        assert unrelated.entity_id == "media_player.unrelated"
        for target in (unrelated.entity_id, other):
            try:
                await action(hass, "set_hud", entity_id=target, state="open")
                raise AssertionError(f"{target} accepted as a Herald TV target")
            except ServiceValidationError as exc:
                assert "media player entity from a connected Herald TV" in str(exc), exc
    finally:
        registry.async_remove(unrelated.entity_id)
    assert not a.flags["hud_open"]
    print(
        "PASS Herald media_player targets its TV alone or with device_id; other media players and Herald domains are refused"
    )
    try:
        await action(hass, "stop", entity_id="notify.unrelated")
        raise AssertionError("Unknown notification target accepted")
    except ServiceValidationError:
        pass

    async def stop_without_response(ids):
        await hass.services.async_call(
            "herald", "stop", {"device_id": ids}, blocking=True
        )

    a.next["POST", "stop"] = (409, {"error": "output not available"})
    try:
        await stop_without_response([x.device_id])
        raise AssertionError("Failed dashboard action returned success")
    except ServiceValidationError as exc:
        assert x.entry.title in str(exc) and "output not available" in str(exc)
    a.next["POST", "stop"] = (409, {"error": "output not available"})
    with patch("custom_components.herald.services._LOGGER.warning") as warning:
        await stop_without_response([x.device_id, y.device_id])
        warning.assert_called_once()
    print(
        "PASS notify entity targeting, dashboard failure and partial delivery feedback"
    )

    previous = await action(hass, "announce", message="first")
    current = await east("announce", message="second")
    a.emit("announce.ended", job=previous[x.device_id]["job"], result="played")
    a.emit("announce.ended", job=current["job"], result="stopped")
    await until(lambda: x.audio_receipts.latest.groups["tv"]["playback"]["stopped"] == 1)
    prior_report = (await async_get_config_entry_diagnostics(hass, y.entry))["last_announcement"]
    assert prior_report["tv"]["targeted"] == 2 and prior_report["tv"]["playback"] == {"played": 1}
    assert (await diagnostic())["last_announcement"]["tv"]["playback"] == {"stopped": 1}
    print("PASS overlapping target sets keep late playback receipts on the right action")

    a.settings["ntfy"] = {"token": a.token, "token_set": True, "topics": []}
    await x.snapshot()
    assert x.snapshots[-1]["settings"]["ntfy"] == {"topics": []}
    stored = await x.store.async_load()
    assert stored[-1]["settings"]["ntfy"] == {"topics": []}
    print("PASS settings snapshots drop the ntfy token")

    display_reply = await east("set_display", clock_enabled=True, clock_font="mono", clock_size="large", clock_stroke="thin", clock_shadow="none", status_edge_inset=24, tint_opacity=10)
    assert display_reply["ok"] and "mqtt" not in display_reply and "ntfy" not in display_reply
    assert a.settings["display"]["clock_font"] == "mono"
    for key, value in {"clock_size": "large", "clock_stroke": "thin", "clock_shadow": "none", "status_edge_inset": 24}.items():
        assert a.settings["display"][key] == value
    assert b.settings["display"]["clock_enabled"] is False
    await east("set_display", clock_enabled=False, tint_opacity=0)
    print("PASS targeted display settings, MDI artwork and styled status chips")

    from custom_components.herald.client import HeraldClient

    assert (await east("set_display", clock_visibility="on_demand", chip_visibility="with_cards"))["ok"]
    for visibility in ("hud", "independent"):
        assert (await east("show_monitor", streams=stream, visibility=visibility))["ok"]
        assert last(a, "monitors")["visibility"] == visibility
    prior_monitors = b.seen("POST", "monitors")
    del b.settings["display"]["clock_visibility"]
    for state in ("open", "closed", "closed"):
        reply = await action(hass, "set_hud", state=state)
        assert reply[x.device_id]["open"] == (state == "open")
        assert "update the TV app" in str(reply[y.device_id])
    assert not b.seen("PUT", "hud")
    for service, fields in (("show_monitor", {"streams": stream, "visibility": "hud"}),
                            ("set_display", {"chip_visibility": "on_demand"})):
        replies = await action(hass, service, **fields)
        assert replies[x.device_id]["ok"] and "update the TV app" in str(replies[y.device_id])
    assert b.seen("POST", "monitors") == prior_monitors
    with patch.object(type(x), "request", new_callable=AsyncMock) as send:
        send.side_effect = [a.settings, ApiError(409, "another card has focus")]
        denied = await east("set_hud", state="open")
        assert denied["status"] == 409 and denied["error"] == "another card has focus"
    b.settings["display"]["clock_visibility"] = "always"
    print("PASS per-TV HUD capability, visibility, open and repeatable close")
    assert (await east("set_display", clock_font="thin", clock_size="xlarge"))["ok"]
    assert (a.settings["display"]["clock_font"], a.settings["display"]["clock_size"]) == ("thin", "xlarge")
    assert (await east("set_display", clock_font="google:Rubik:500", clock_weight="medium"))["ok"]
    assert a.settings["display"]["clock_font"] == "google:Rubik:500" and a.settings["display"]["clock_weight"] == "medium"

    for bad in ("google:Rubik:450", "papyrus"):
        try:
            await east("set_display", clock_font=bad)
        except (vol.Invalid, ServiceValidationError):
            continue
        raise AssertionError(f"{bad} accepted")
    assert (await east("set_chip", id="font", text="Font", style={"font": "system:serif", "font_weight": "light"}))["ok"]
    assert a.chips["font"]["style"] == {"font": "system:serif", "font_weight": "light"}
    await east("clear_chip", id="font")
    print("PASS set_display and set_chip take fonts by name and weight")
    assert (await east("set_display", hud_close_visibility="briefly"))["ok"]
    assert a.settings["display"]["hud_close_visibility"] == "briefly"
    del b.settings["display"]["hud_close_visibility"]
    before = len(b.seen("PUT", "settings"))
    replies = await action(hass, "set_display", hud_close_visibility="always")
    assert replies[x.device_id]["ok"] and a.settings["display"]["hud_close_visibility"] == "always"
    assert "update the TV app" in str(replies[y.device_id]) and len(b.seen("PUT", "settings")) == before
    b.settings["display"]["hud_close_visibility"] = "always"
    print("PASS set_display changes the Close HUD hint where the TV app supports it")

    assert (await east("set_display", chip_layouts={"bottom_left": "grid"}, chip_docks={"bottom_left": "panel"}, hud_idle_timeout=45))["ok"]
    assert a.settings["display"]["chip_layouts"] == {"bottom_left": "grid"}
    assert a.settings["display"]["chip_docks"] == {"bottom_left": "panel"}
    assert a.settings["display"]["hud_idle_timeout"] == 45
    assert (await east("set_display", chip_layouts={"bottom_left": None}, chip_docks={"bottom_left": None}, hud_idle_timeout=0))["ok"]
    assert a.settings["display"]["chip_layouts"] == {} and a.settings["display"]["chip_docks"] == {}
    assert (await east(
        "set_chip",
        id="dimmer",
        text="Lamp",
        sublabel="On",
        variant="square",
        indicator="level",
        order=0,
        meter={"value": 60, "min": 0, "max": 100, "step": 10, "unit": "%", "style": "ticks"},
        button={"id": "toggle", "label": "Turn off Lamp", "keep": True, "step": True, "step_hint": "Brightness",
                "confirm": True, "confirm_label": "Press OK again"},
    ))["ok"]
    dimmer_chip = a.chips["dimmer"]
    assert dimmer_chip["button"]["step"] is True and dimmer_chip["button"]["step_hint"] == "Brightness"
    assert dimmer_chip["button"]["confirm"] is True and dimmer_chip["variant"] == "square"
    assert dimmer_chip["meter"]["style"] == "ticks" and dimmer_chip["order"] == 0
    assert (await east("set_chip", id="icon_only", text="Lamp", icon="mdi:lamp", variant="icon"))["ok"]
    assert a.chips["icon_only"]["variant"] == "icon"
    await east("clear_chip", id="icon_only")
    for bad_num in (float("nan"), float("inf")):
        try:
            await east("set_chip", id="bad_num", text="Bad", meter={"value": bad_num})
        except (vol.Invalid, ServiceValidationError):
            continue
        raise AssertionError(f"non-finite meter value {bad_num} accepted")
    await east("clear_chip", id="dimmer")
    b.flags["style_v3"] = False
    await y.async_refresh()
    layout_replies = await action(hass, "set_display", chip_layouts={"bottom_left": "grid"}, chip_docks={"bottom_left": "scrim"})
    assert layout_replies[x.device_id]["ok"] and "Update the TV app" in str(layout_replies[y.device_id])
    idle_replies = await action(hass, "set_display", hud_idle_timeout=30)
    assert idle_replies[x.device_id]["ok"] and "Update the TV app" in str(idle_replies[y.device_id])
    await east("set_display", chip_layouts={"bottom_left": None}, chip_docks={"bottom_left": None}, hud_idle_timeout=0)
    step_replies = await action(
        hass,
        "set_chip",
        id="step-v3",
        text="Lamp",
        variant="tile",
        meter={"value": 50, "unit": "%"},
        button={"id": "toggle", "label": "Toggle", "keep": True, "step": True, "step_hint": "Brightness"},
    )
    assert step_replies[x.device_id]["ok"] and "Update the TV app" in str(step_replies[y.device_id])
    await east("clear_chip", id="step-v3")
    b.flags["style_v3"] = True
    await y.async_refresh()
    print("PASS set_display chip_layouts/chip_docks and set_chip tile/meter/confirm buttons gate cleanly on style_v3")

    # A second pair of arrows needs keep, a short hint and a TV that reports chip_alt_v1.
    track = {"id": "toggle", "label": "Pause", "keep": True, "alt": True, "alt_hint": "Track"}
    b.flags["chip_alt_v1"] = False
    await y.async_refresh()
    sent = len(b.seen("PUT", "chips/alt"))
    alt_replies = await action(hass, "set_chip", id="alt", text="Speaker", button=track)
    assert alt_replies[x.device_id]["ok"] and a.chips["alt"]["button"] == track, alt_replies
    assert "second pair of arrows" in str(alt_replies[y.device_id]) and len(b.seen("PUT", "chips/alt")) == sent, alt_replies
    plain = {"id": "toggle", "label": "Pause", "keep": True}
    off_replies = await action(hass, "set_chip", id="alt", text="Speaker", button={**plain, "alt": False})
    assert off_replies[y.device_id]["ok"] and b.chips["alt"]["button"] == plain, off_replies
    b.flags["chip_alt_v1"] = True
    await y.async_refresh()
    assert (await action(hass, "set_chip", id="alt", text="Speaker", button=track))[y.device_id]["ok"]
    for bad_hint in ("x" * 25, "two\nlines"):
        try:
            await east("set_chip", id="alt", text="Speaker", button={**track, "alt_hint": bad_hint})
        except (vol.Invalid, ServiceValidationError):
            continue
        raise AssertionError(f"alt_hint {bad_hint!r} accepted")
    await action(hass, "clear_chip", id="alt")
    print("PASS set_chip alt and alt_hint gate on chip_alt_v1 and leave older TVs alone")

    # v0.7.1 camera transports (HLS, MJPEG, snapshot), capability gating, decoder/buffer_ms gating, and video_decoder select
    cam_entity = "camera.herald_fixture_camera"
    assert reach.transports_of([x]) == reach.BASE_TRANSPORTS
    a.flags["video_transports"] = ["direct", "webrtc", "whep", "mjpeg", "snapshot"]
    await x.async_refresh()
    assert "mjpeg" in reach.transports_of([x]) and "snapshot" in reach.transports_of([x])
    assert reach.transports_of([x, y]) == reach.BASE_TRANSPORTS
    # Explicit mjpeg/snapshot refused for older TV without video_transports
    try:
        await reach.resolve(hass, cam_entity, "mjpeg", reach.PLAYABLE, reach.BASE_TRANSPORTS)
        raise AssertionError("expected mjpeg refusal on 0.7.0 TV")
    except ServiceValidationError as exc:
        assert "Update the TV app" in str(exc), str(exc)
    # Explicit HLS, MJPEG, and snapshot on 0.7.1 TV for show_card (short-lived, use_content_user=True)
    with patch("homeassistant.components.camera.async_request_stream", new=AsyncMock(return_value="/api/hls/tok/master_playlist.m3u8")):
        hls_res = await reach.resolve(hass, cam_entity, "hls")
        assert hls_res["url"].endswith("/api/hls/tok/master_playlist.m3u8"), hls_res
    with patch("custom_components.herald.webrtc.async_sign_path", wraps=reach.async_sign_path) as sign_spy:
        mjpeg_res = await reach.resolve(hass, cam_entity, "mjpeg", reach.PLAYABLE, reach.transports_of([x]))
        assert "/api/camera_proxy_stream/" in mjpeg_res["mjpeg"] and "authSig=" in mjpeg_res["mjpeg"], mjpeg_res
        snap_res = await reach.resolve(hass, cam_entity, "snapshot", reach.PLAYABLE, reach.transports_of([x]))
        assert "/api/camera_proxy/" in snap_res["snapshot"] and "authSig=" in snap_res["snapshot"], snap_res
        assert sign_spy.call_count == 2
        for call in sign_spy.call_args_list:
            assert call.args[2] == reach.SIGNED_CAMERA_TTL and call.kwargs.get("use_content_user") is True, call
    # NEW-SF1: long timed/capped sticky cards scale signed-URL TTL to lifetime+margin; uncapped sticky disallows ephemeral transports
    with patch("custom_components.herald.webrtc.async_sign_path", wraps=reach.async_sign_path) as ttl_spy:
        assert (await east("show_card", id="long-snap", title="Long", style={"duration": 3600}, video={"camera": cam_entity, "transport": "snapshot"}))["ok"]
        assert ttl_spy.call_args_list[-1].args[2] == timedelta(seconds=3600) + reach.SIGNED_CAMERA_MARGIN
        assert ttl_spy.call_args_list[-1].kwargs.get("use_content_user") is True
        # Sticky card with default TV sticky_cap (3600) and explicit sticky_cap (7200)
        assert (await east("show_card", id="sticky-default", title="Sticky", style={"duration": 0}, video={"camera": cam_entity, "transport": "mjpeg"}))["ok"]
        assert ttl_spy.call_args_list[-1].args[2] == timedelta(seconds=3600) + reach.SIGNED_CAMERA_MARGIN
        assert (await east("show_card", id="sticky-2h", title="Sticky2h", style={"duration": 0, "sticky_cap": 7200}, video={"camera": cam_entity, "transport": "snapshot"}))["ok"]
        assert ttl_spy.call_args_list[-1].args[2] == timedelta(seconds=7200) + reach.SIGNED_CAMERA_MARGIN
        # 24h sticky_cap is bounded at MAX_SIGNED_CAMERA_TTL
        assert (await east("show_card", id="sticky-24h", title="Sticky24h", style={"duration": 0, "sticky_cap": 86400}, video={"camera": cam_entity, "transport": "snapshot"}))["ok"]
        assert ttl_spy.call_args_list[-1].args[2] == reach.MAX_SIGNED_CAMERA_TTL
    # Uncapped sticky card (explicit sticky_cap: 0 or TV display.sticky_cap: 0) refuses ephemeral transports like a monitor
    for bad_t in ("hls", "mjpeg", "snapshot"):
        uncapped = await east("show_card", id="sticky-uncapped", title="Uncapped", style={"duration": 0, "sticky_cap": 0}, video={"camera": cam_entity, "transport": bad_t})
        assert not uncapped["ok"] and "expire on idle or Home Assistant restart" in str(uncapped), uncapped
    prev_cap = a.settings["display"].get("sticky_cap", 3600)
    a.settings["display"]["sticky_cap"] = 0
    await x.snapshot()
    alarm_uncapped = await east("show_card", id="alarm-uncapped", title="Alarm", category="alarm", video={"camera": cam_entity, "transport": "snapshot"})
    assert not alarm_uncapped["ok"] and "expire on idle or Home Assistant restart" in str(alarm_uncapped), alarm_uncapped
    # Uncapped sticky card also skips HLS/MJPEG in auto fallback
    with (
        patch("homeassistant.components.camera.async_get_stream_source", new=AsyncMock(return_value=None)),
        patch.object(type(reach.get_camera_from_entity_id(hass, cam_entity)), "camera_capabilities", new=SimpleNamespace(frontend_stream_types={reach.StreamType.HLS})),
    ):
        auto_uncapped = await east("show_card", id="auto-uncapped", title="AutoUncapped", style={"duration": 0}, video={"camera": cam_entity})
        assert not auto_uncapped["ok"] and "no live stream" in str(auto_uncapped), auto_uncapped
    a.settings["display"]["sticky_cap"] = prev_cap
    await x.snapshot()
    for cid in ("long-snap", "sticky-default", "sticky-2h", "sticky-24h"):
        await east("clear_card", id=cid)
    # B3: Monitors disallow ephemeral HA camera HLS/MJPEG/snapshot (both explicit and auto fallback)
    for bad_t in ("hls", "mjpeg", "snapshot"):
        try:
            await east("show_monitor", streams=[{"camera": cam_entity, "transport": bad_t}])
            raise AssertionError(f"show_monitor accepted ephemeral camera transport {bad_t}")
        except ServiceValidationError as exc:
            assert "expire on idle or Home Assistant restart" in str(exc), str(exc)
    # Direct LAN mjpeg:/snapshot: URLs work in show_monitor on 0.7.1 TVs and are refused on 0.7.0 TVs
    assert (await east("show_monitor", streams=[{"mjpeg": "http://192.0.2.20/mjpg", "decoder": "software", "buffer_ms": 500}]))["ok"]
    assert last(a, "monitors")["streams"] == [{"mjpeg": "http://192.0.2.20/mjpg", "decoder": "software", "buffer_ms": 500}]
    try:
        await action(hass, "show_monitor", streams=[{"mjpeg": "http://192.0.2.20/mjpg"}])
        raise AssertionError("mixed show_monitor accepted mjpeg for 0.7.0 TV")
    except ServiceValidationError as exc:
        assert "Update the TV app" in str(exc), str(exc)
    # SF1: decoder and buffer_ms validate values and gate on 0.7.1+ in both show_card and show_monitor
    for bad_opt in (
        {"url": stream, "decoder": "gpu"},
        {"url": stream, "buffer_ms": 50},
        {"url": stream, "buffer_ms": 20000},
        {"url": stream, "buffer_ms": True},
    ):
        try:
            await east("show_monitor", streams=[bad_opt])
            raise AssertionError(f"show_monitor accepted invalid video option {bad_opt}")
        except ServiceValidationError:
            pass
    for gated in (
        {"url": stream, "decoder": "software"},
        {"url": stream, "buffer_ms": 400},
        {"camera": cam_entity, "decoder": "hardware"},
    ):
        try:
            await action(hass, "show_monitor", streams=[gated])
            raise AssertionError(f"mixed show_monitor accepted {gated} on 0.7.0 TV")
        except ServiceValidationError as exc:
            assert "Update the TV app" in str(exc), str(exc)
        card_replies = await action(hass, "show_card", id="opt-gate", title="Opt", video=gated)
        assert card_replies[x.device_id]["ok"], card_replies
        assert "Update the TV app" in str(card_replies[y.device_id].get("error")), card_replies
    await east("clear_card", id="opt-gate")
    # Auto fallback ladder for show_card: no stream_source, no WebRTC -> HLS first, then native MJPEG only
    cam_obj = reach.get_camera_from_entity_id(hass, cam_entity)
    orig_caps = cam_obj.camera_capabilities
    with (
        patch("homeassistant.components.camera.async_get_stream_source", new=AsyncMock(return_value=None)),
        patch("homeassistant.components.camera.async_request_stream", new=AsyncMock(return_value="/api/hls/auto1/master_playlist.m3u8")),
        patch.object(type(cam_obj), "camera_capabilities", new=SimpleNamespace(frontend_stream_types={reach.StreamType.HLS})),
    ):
        auto_hls = await reach.resolve(hass, cam_entity, "auto", reach.PLAYABLE, reach.transports_of([x]))
        assert auto_hls["url"].endswith("/api/hls/auto1/master_playlist.m3u8"), auto_hls
        # Monitors (allow_ephemeral=False) must NOT auto-fall back to HLS
        try:
            await east("show_monitor", streams=[cam_entity])
            raise AssertionError("show_monitor auto fell back to ephemeral HLS")
        except ServiceValidationError as exc:
            assert "no live stream" in str(exc), str(exc)
    # Still-only camera (does not override handle_async_mjpeg_stream) must NOT auto-poll at 2 Hz
    with (
        patch("homeassistant.components.camera.async_get_stream_source", new=AsyncMock(return_value=None)),
        patch.object(type(cam_obj), "camera_capabilities", new=SimpleNamespace(frontend_stream_types=set())),
    ):
        try:
            await reach.resolve(hass, cam_entity, "auto", reach.PLAYABLE, reach.transports_of([x]))
            raise AssertionError("auto polled still-only camera at 2 Hz")
        except ServiceValidationError:
            pass
    # Camera overriding handle_async_mjpeg_stream falls back to MJPEG in show_card, never in show_monitor
    async def native_mjpeg_stub(self, request):
        return None
    with (
        patch("homeassistant.components.camera.async_get_stream_source", new=AsyncMock(return_value=None)),
        patch("homeassistant.components.camera.async_request_stream", new=AsyncMock(side_effect=RuntimeError("hls boom"))),
        patch.object(type(cam_obj), "camera_capabilities", new=SimpleNamespace(frontend_stream_types={reach.StreamType.HLS})),
        patch.object(type(cam_obj), "handle_async_mjpeg_stream", new=native_mjpeg_stub),
    ):
        auto_mjpeg = await reach.resolve(hass, cam_entity, "auto", reach.PLAYABLE, reach.transports_of([x]))
        assert "/api/camera_proxy_stream/" in auto_mjpeg["mjpeg"], auto_mjpeg
        assert (await east("show_card", id="cam-mjpeg", title="ESP", video={"camera": cam_entity}))["ok"]
        assert "mjpeg" in last(a, "cards")["video"]
        diag_mjpeg = await diagnostic()
        assert diag_mjpeg["last_camera_preparation"]["transport"] == "mjpeg"
        assert "mjpeg" in diag_mjpeg["status"]["video_transports"]
        try:
            await east("show_monitor", streams=[cam_entity])
            raise AssertionError("show_monitor auto fell back to ephemeral signed MJPEG")
        except ServiceValidationError as exc:
            assert "no live stream" in str(exc), str(exc)
    await east("clear_card", id="cam-mjpeg")
    assert cam_obj.camera_capabilities == orig_caps
    # T06 (PLAN-20261209-camera-icons-and-rtsp-setup): a timed card's direct url gets a backup MJPEG view
    # (HA's camera_proxy_stream) on TVs that list fallback, for any camera, never for monitors.
    with_fallback = ("direct", "webrtc", "whep", "mjpeg", "snapshot", "fallback")
    direct = {"url": "rtsp://fixture.invalid/live"}
    backed = reach.add_fallback(hass, cam_entity, direct, "auto", with_fallback, timedelta(seconds=60))
    assert backed["url"] == direct["url"], backed
    assert "/api/camera_proxy_stream/" in backed["fallback"]["mjpeg"] and "authSig=" in backed["fallback"]["mjpeg"], backed
    assert reach.add_fallback(hass, cam_entity, direct, "auto", with_fallback[:-1], timedelta(seconds=60)) == direct  # 0.7.2 TV
    assert reach.add_fallback(hass, cam_entity, direct, "auto", with_fallback, None) == direct  # uncapped sticky
    assert reach.add_fallback(hass, cam_entity, direct, "stream", with_fallback, timedelta(seconds=60)) == direct  # explicit transport
    assert reach.add_fallback(hass, cam_entity, {"mjpeg": "x"}, "auto", with_fallback, timedelta(seconds=60)) == {"mjpeg": "x"}
    # LG webOS accepts fallback.mjpeg on auto WebRTC cards; Android/default and Tizen must not receive it.
    webrtc_src = {"webrtc": {"camera": cam_entity}}
    assert reach.add_fallback(hass, cam_entity, webrtc_src, "auto", with_fallback, timedelta(seconds=60)) == webrtc_src
    assert reach.add_fallback(hass, cam_entity, webrtc_src, "auto", with_fallback, timedelta(seconds=60), edition="tizen") == webrtc_src
    webos_backed = reach.add_fallback(hass, cam_entity, webrtc_src, "auto", with_fallback, timedelta(seconds=60), edition="webos")
    assert webos_backed["webrtc"] == webrtc_src["webrtc"], webos_backed
    assert "/api/camera_proxy_stream/" in webos_backed["fallback"]["mjpeg"] and "authSig=" in webos_backed["fallback"]["mjpeg"], webos_backed
    assert reach.add_fallback(hass, cam_entity, webrtc_src, "webrtc", with_fallback, timedelta(seconds=60), edition="webos") == webrtc_src
    assert reach.add_fallback(hass, cam_entity, webrtc_src, "auto", with_fallback, None, edition="webos") == webrtc_src
    assert reach.add_fallback(hass, cam_entity, webrtc_src, "auto", with_fallback[:-1], timedelta(seconds=60), edition="webos") == webrtc_src
    assert not reach._has_native_mjpeg(cam_obj) and "fallback" in backed  # still-only camera still gets a backup
    assert reach.transports_of([x]) == ("direct", "webrtc", "whep", "mjpeg", "snapshot")
    a.flags["video_transports"] = list(with_fallback)
    await x.async_refresh()
    assert reach.transports_of([x]) == with_fallback
    rtsp_source = patch("homeassistant.components.camera.async_get_stream_source",
                        new=AsyncMock(return_value="rtsp://fixture.invalid/live"))
    with rtsp_source:
        # (1) timed card on a fallback TV: url plus a signed backup view
        assert (await east("show_card", id="cam-fb", title="Porch", video={"camera": cam_entity}))["ok"]
        posted = last(a, "cards")["video"]
        assert posted["url"] == "rtsp://fixture.invalid/live", posted
        assert "/api/camera_proxy_stream/" in posted["fallback"]["mjpeg"] and "authSig=" in posted["fallback"]["mjpeg"], posted
        await east("clear_card", id="cam-fb")
        # (3) uncapped sticky card: no backup, its signed URL would outlive nothing
        assert (await east("show_card", id="cam-fb", title="Porch", style={"duration": 0, "sticky_cap": 0},
                           video={"camera": cam_entity}))["ok"]
        assert "fallback" not in last(a, "cards")["video"], last(a, "cards")["video"]
        await east("clear_card", id="cam-fb")
        # (4) explicit transport stream: no backup
        assert (await east("show_card", id="cam-fb", title="Porch", video={"camera": cam_entity, "transport": "stream"}))["ok"]
        assert "fallback" not in last(a, "cards")["video"], last(a, "cards")["video"]
        await east("clear_card", id="cam-fb")
    # (2) a 0.7.2 TV without fallback in video_transports never receives the key
    a.flags["video_transports"] = list(with_fallback[:-1])
    await x.async_refresh()
    with rtsp_source:
        assert (await east("show_card", id="cam-fb", title="Porch", video={"camera": cam_entity}))["ok"]
        assert "fallback" not in last(a, "cards")["video"], last(a, "cards")["video"]
        await east("clear_card", id="cam-fb")
    # (6) diagnostics keep fallback reasons; an unknown value reads as other
    a.flags["video_transports"] = list(with_fallback)
    a.flags["last_camera"] = {"playback": "playing", "fallback": "connect"}
    a.flags["last_card"] = {"state": "showing", "fallback": "sideways"}
    await x.async_refresh()
    diag_fb = await diagnostic()
    assert diag_fb["status"]["last_camera"]["fallback"] == "connect", diag_fb["status"]["last_camera"]
    assert diag_fb["status"]["last_card"]["fallback"] == "other", diag_fb["status"]["last_card"]
    assert "fallback" in diag_fb["status"]["video_transports"]
    a.flags.pop("last_camera")
    a.flags["last_card"] = {}
    a.flags["video_transports"] = ["direct", "webrtc", "whep", "mjpeg", "snapshot"]
    await x.async_refresh()
    print("PASS backup view: timed cards on fallback TVs get a signed camera_proxy_stream next to url, any camera; "
          "0.7.2 TVs, uncapped sticky and explicit stream do not; diagnostics keep fallback")
    # Video decoder select entity and set_display gating
    await x.snapshot()
    x.async_update_listeners()
    await hass.async_block_till_done()
    dec_entity = next(e for e in hass.states.async_entity_ids("select") if "video_decoder" in e and "east" in e)
    assert hass.states.get(dec_entity).state == "auto"
    await hass.services.async_call("select", "select_option", {"entity_id": dec_entity, "option": "software"}, blocking=True)
    assert a.settings["display"]["video_decoder"] == "software"
    assert (await east("set_display", video_decoder="hardware"))["ok"]
    assert a.settings["display"]["video_decoder"] == "hardware"
    b.settings["display"].pop("video_decoder", None)
    dec_replies = await action(hass, "set_display", video_decoder="auto")
    assert dec_replies[x.device_id]["ok"] and "update the TV app" in str(dec_replies[y.device_id])
    b.settings["display"]["video_decoder"] = "auto"
    await x.snapshot()
    diag_dec = await diagnostic()
    assert diag_dec["snapshots"][-1]["display"]["video_decoder"] == "auto"
    print("PASS v0.7.1 HLS/MJPEG/snapshot transports, monitor ephemeral guard, decoder/buffer_ms gating, video_decoder select and diagnostics")

    # PLAN-20261210-media-gaps T04: custom headers, focus_ring gating, HA camera_proxy independence, diagnostics
    # (a) show_card image+headers, video.mjpeg+headers, and show_monitor snapshot+headers forward headers when media_headers_v1 is true.
    assert (await east(
        "show_card",
        id="hdr-img",
        title="HdrImg",
        image={"url": "http://cam.invalid/pic.jpg", "headers": {"Authorization": "Bearer tok-secret-1"}},
    ))["ok"]
    assert last(a, "cards")["image"]["headers"] == {"Authorization": "Bearer tok-secret-1"}
    assert (await east(
        "show_card",
        id="hdr-vid",
        title="HdrVid",
        video={"mjpeg": "http://cam.invalid/stream", "headers": {"X-API-Key": "k-secret-2"}},
    ))["ok"]
    assert last(a, "cards")["video"]["headers"] == {"X-API-Key": "k-secret-2"}
    assert (await east(
        "show_monitor",
        id="hdr-mon",
        streams=[{"snapshot": "http://cam.invalid/snap.jpg", "headers": {"X-API-Key": "k-secret-2"}}],
    ))["ok"]
    assert last(a, "monitors")["streams"][0]["headers"] == {"X-API-Key": "k-secret-2"}

    # (b) With media_headers_v1 off, all three fail with MEDIA_HEADERS_MESSAGE and send nothing.
    a.flags["media_headers_v1"] = False
    await x.async_refresh()
    cards_before = len(a.seen("POST", "cards"))
    mons_before = len(a.seen("POST", "monitors"))
    r_img = await east(
        "show_card",
        id="hdr-img-off",
        title="Off",
        image={"url": "http://cam.invalid/pic.jpg", "headers": {"Authorization": "Bearer tok-secret-1"}},
    )
    assert not r_img["ok"] and "custom headers" in str(r_img) and "tok-secret-1" not in str(r_img), r_img
    r_vid = await east(
        "show_card",
        id="hdr-vid-off",
        title="Off",
        video={"mjpeg": "http://cam.invalid/stream", "headers": {"X-API-Key": "k-secret-2"}},
    )
    assert not r_vid["ok"] and "custom headers" in str(r_vid) and "k-secret-2" not in str(r_vid), r_vid
    r_mon = await east(
        "show_monitor",
        id="hdr-mon-off",
        streams=[{"snapshot": "http://cam.invalid/snap.jpg", "headers": {"X-API-Key": "k-secret-2"}}],
    )
    assert not r_mon["ok"] and "custom headers" in str(r_mon) and "k-secret-2" not in str(r_mon), r_mon
    assert len(a.seen("POST", "cards")) == cards_before
    assert len(a.seen("POST", "monitors")) == mons_before

    # (d) HA camera_proxy_stream stays untouched and works even when media_headers_v1 is off.
    assert (await east("show_card", id="cam-proxy-indep", title="Cam", video={"camera": cam_entity, "transport": "mjpeg"}))["ok"]
    proxy_vid = last(a, "cards")["video"]
    assert "/api/camera_proxy_stream/" in proxy_vid["mjpeg"] and "authSig=" in proxy_vid["mjpeg"], proxy_vid
    assert "headers" not in proxy_vid, proxy_vid
    await east("clear_card", id="cam-proxy-indep")

    a.flags["media_headers_v1"] = True
    await x.async_refresh()

    # (c) Forbidden header Host, CR/LF value, >8 headers, headers on image.camera and video.camera fail without echoing secrets.
    bad_cases = [
        ("show_card", {"id": "b1", "title": "B", "image": {"url": "http://cam.invalid/a.jpg", "headers": {"Host": "tok-secret-1"}}}),
        ("show_card", {"id": "b2", "title": "B", "image": {"url": "http://cam.invalid/a.jpg", "headers": {"X-Bad": "tok-secret-1\r\nX-Inj: 1"}}}),
        ("show_card", {"id": "b3", "title": "B", "image": {"url": "http://cam.invalid/a.jpg", "headers": {f"X-H{i}": "tok-secret-1" for i in range(9)}}}),
        ("show_card", {"id": "b4", "title": "B", "image": {"camera": cam_entity, "headers": {"Authorization": "Bearer tok-secret-1"}}}),
        ("show_card", {"id": "b5", "title": "B", "video": {"camera": cam_entity, "headers": {"X-API-Key": "k-secret-2"}}}),
    ]
    for svc_name, payload in bad_cases:
        try:
            reply = await east(svc_name, **payload)
        except Exception as exc:
            assert "tok-secret-1" not in str(exc) and "k-secret-2" not in str(exc), exc
        else:
            assert not reply["ok"], (svc_name, payload, reply)
            assert "tok-secret-1" not in str(reply) and "k-secret-2" not in str(reply), reply

    # (e) focus_ring works on show_card, show_monitor, save_look, set_chip when focus_ring_v1 is true and fails when off (even for normal).
    assert (await east("show_card", id="fr-card", title="FR", style={"focus_ring": "large"}))["ok"]
    assert last(a, "cards")["style"]["focus_ring"] == "large"
    assert (await east("show_monitor", id="fr-mon", streams=["rtsp://fixture.invalid/live"], style={"focus_ring": "large"}))["ok"]
    assert last(a, "monitors")["style"]["focus_ring"] == "large"
    assert (await east("save_look", id="fr_look", name="FR Look", style={"focus_ring": "large"}))["ok"]
    assert a.seen("PUT", "looks/fr_look")[-1]["style"]["focus_ring"] == "large"
    assert (await east("set_chip", id="fr_chip", text="FR", style={"focus_ring": "large"}))["ok"]
    assert a.seen("PUT", "chips/fr_chip")[-1]["style"]["focus_ring"] == "large"

    a.flags["focus_ring_v1"] = False
    await x.async_refresh()
    for svc_name, payload in (
        ("show_card", {"id": "fr-c-off", "title": "FR", "style": {"focus_ring": "normal"}}),
        ("show_monitor", {"id": "fr-m-off", "streams": ["rtsp://fixture.invalid/live"], "style": {"focus_ring": "normal"}}),
        ("save_look", {"id": "fr_l_off", "name": "FR", "style": {"focus_ring": "normal"}}),
        ("set_chip", {"id": "fr_ch_off", "text": "FR", "style": {"focus_ring": "normal"}}),
    ):
        res = await east(svc_name, **payload)
        assert not res["ok"] and "focus_ring" in str(res), (svc_name, res)
    a.flags["focus_ring_v1"] = True
    await x.async_refresh()

    # (e2) Exact card width and button borders follow the cases every TV app uses.
    contract = json.loads((Path(__file__).parents[1] / "fixtures/look_fields_r1.json").read_text())
    base = {"show_card": {}, "show_monitor": {}, "save_look": {"id": "contract"}}

    def accepts(service, data):
        try:
            return registered[service].schema({**base[service], **data})
        except vol.Invalid:
            return None

    for case in contract["parse"]:
        for service in base:
            parsed = accepts(service, {"style": {case["field"]: case["value"]}})
            assert (parsed is not None) is case["ok"], (service, case)
            if parsed:
                assert parsed["style"] == {case["field"]: case["value"]}, (service, parsed)
    for case in contract["parse_button"]:
        if case["field"] == "border":
            continue  # The TV checks the other fields of a button's style, as before.
        for service in ("show_card", "show_monitor"):
            button = {"id": "ok", "label": "OK", "style": {case["field"]: case["value"]}}
            parsed = accepts(service, {"buttons": [button]})
            assert (parsed is not None) is case["ok"], (service, case)
            if parsed:
                assert parsed["buttons"] == [button], (service, parsed)
    assert (await east("show_card", id="lf-card", title="Wide", style={"width": "40", "button_border": "medium"},
                       buttons=[{"id": "ok", "label": "OK", "style": {"border_color": "#2ECC71"}}]))["ok"]
    sent = last(a, "cards")
    assert sent["style"] == {"width": 40, "button_border": "medium"} and type(sent["style"]["width"]) is int, sent
    assert sent["buttons"][0]["style"] == {"border_color": "#2ECC71"}, sent
    # The TV decides about a thin border when only a color is given.
    assert (await east("show_card", id="lf-color", title="Color", style={"border_color": "#2ECC71"}))["ok"]
    assert last(a, "cards")["style"] == {"border_color": "#2ECC71"}, last(a, "cards")
    assert (await east("save_look", id="lf_look", name="LF", style={"width": "720px", "button_focus_border_color": "auto"}))["ok"]
    assert a.seen("PUT", "looks/lf_look")[-1]["style"] == {"width": "720px", "button_focus_border_color": "auto"}
    assert (await east("announce", message="Hi", show=True, card={"title": "Hi", "style": {"width": "33"}}))["ok"]
    assert last(a)["card"]["style"] == {"width": 33}, last(a)
    own = [{"id": "ok", "label": "OK", "style": {"focus_border_color": "#FFFFFF"}}, {"id": "dismiss", "label": "Close", "action": "dismiss"}]
    feeds = [{"url": "rtsp://fixture.invalid/1", "buttons": own}, {"url": "rtsp://fixture.invalid/2"}]
    for flag, message, refused in (
        ("card_width_v1", "update the TV app to use an exact card width", (
            ("show_card", {"title": "W", "style": {"width": "auto"}}),
            ("show_monitor", {"streams": ["rtsp://fixture.invalid/live"], "style": {"width": 50}}),
            ("save_look", {"id": "lf_off", "style": {"width": "720px"}}),
            ("announce", {"message": "W", "show": True, "card": {"title": "W", "style": {"width": 50}}}),
        )),
        ("button_border_v1", "update the TV app to use button borders", (
            ("show_card", {"title": "B", "style": {"button_border": "none"}}),
            ("show_card", {"title": "B", "buttons": own}),
            ("show_monitor", {"streams": ["rtsp://fixture.invalid/live"], "buttons": own}),
            ("show_monitor", {"streams": feeds}),
            ("save_look", {"id": "lf_off", "style": {"button_border_color": "#4FC3F7"}}),
        )),
    ):
        a.flags[flag] = False
        await x.async_refresh()
        for service, payload in refused:
            reply = await east(service, **payload)
            assert not reply["ok"] and reply["error"] == message, (service, payload, reply)
        assert not a.seen("PUT", "looks/lf_off")
        assert (await east("show_card", title="Plain", style={"border_color": "#2ECC71"},
                           buttons=[{"id": "ok", "label": "OK", "style": {"background": "#305478"}}]))["ok"], flag
        a.flags[flag] = True
        await x.async_refresh()
        for service, payload in refused:
            if service != "save_look":
                assert (await east(service, **payload))["ok"], (service, payload)
    print(f"PASS exact card width and button borders match {len(contract['parse'])} shared cases and need a current TV app")

    # (f) diagnostics output includes animated_gif_v1 and leaks neither secret token.
    diag_mg = await diagnostic()
    assert diag_mg["status"].get("animated_gif_v1") is True, diag_mg["status"]
    diag_text = json.dumps(diag_mg)
    assert "tok-secret-1" not in diag_text and "k-secret-2" not in diag_text
    print("PASS media headers, focus_ring gating, and HA proxy independence")

    # Remote pairing invite services: create_pairing_invite (SupportsResponse.ONLY) & revoke_pairing_invites
    inv_res = await hass.services.async_call(
        "herald",
        "create_pairing_invite",
        {"device_id": [x.device_id], "role": "household", "client": "Phone App", "ttl": 180},
        blocking=True,
        return_response=True,
    )
    assert list(inv_res) == [x.device_id], inv_res
    inv_payload = inv_res[x.device_id]
    assert inv_payload["ok"] is True and inv_payload["role"] == "household"
    assert inv_payload["invite"].startswith("hi_") and len(inv_payload["invite"]) == 46
    assert inv_payload["client"] == "Phone App" and inv_payload["expires_in"] == 180
    assert inv_payload["cert_sha256"] == a.cert_sha256
    inv_id = inv_payload["id"]

    # Creating invite targeting >1 TV fails validation
    try:
        await hass.services.async_call(
            "herald",
            "create_pairing_invite",
            {"device_id": [x.device_id, y.device_id], "role": "sender"},
            blocking=True,
            return_response=True,
        )
    except ServiceValidationError:
        pass
    else:
        raise AssertionError("create_pairing_invite must reject multiple TVs")

    # Revoke single invite by ID, then mint another and revoke all
    rev_one = await east("revoke_pairing_invites", invite_id=inv_id)
    assert rev_one["ok"] is True and inv_id not in a.invites, rev_one
    inv2 = await hass.services.async_call(
        "herald",
        "create_pairing_invite",
        {"device_id": [x.device_id], "role": "sender"},
        blocking=True,
        return_response=True,
    )
    assert inv2[x.device_id]["ok"] is True and len(a.invites) == 1
    rev_all = await east("revoke_pairing_invites")
    assert rev_all["ok"] is True and rev_all["revoked"] == 1 and not a.invites, rev_all

    # Non-escalation error from TV (403 access denied) surfaces cleanly
    a.next["POST", "clients/invite"] = (403, {"ok": False, "error": "access denied"})
    denied_res = await hass.services.async_call(
        "herald",
        "create_pairing_invite",
        {"device_id": [x.device_id], "role": "admin"},
        blocking=True,
        return_response=True,
    )
    assert denied_res[x.device_id]["ok"] is False and denied_res[x.device_id]["status"] == 403, denied_res

    # Older TV without remote_pairing_v1 fails closed at prepare stage
    a.flags.pop("remote_pairing_v1", None)
    await x.async_refresh()
    old_inv = await hass.services.async_call(
        "herald",
        "create_pairing_invite",
        {"device_id": [x.device_id], "role": "sender"},
        blocking=True,
        return_response=True,
    )
    assert old_inv[x.device_id]["ok"] is False and "update the TV app" in old_inv[x.device_id]["error"], old_inv
    a.flags["remote_pairing_v1"] = True
    await x.async_refresh()
    print("PASS remote pairing invite creation, revocation, non-escalation surfacing, and capability gating")

    # herald.collect_diagnostics (SupportsResponse.ONLY, admin-only, target/probe validation & probe_status enum)
    # 1. SupportsResponse.ONLY rejects calls without return_response=True.
    try:
        await hass.services.async_call(
            "herald",
            "collect_diagnostics",
            {"device_id": [x.device_id]},
            blocking=True,
            return_response=False,
        )
    except (HomeAssistantError, ServiceValidationError):
        pass
    else:
        raise AssertionError("collect_diagnostics must require return_response=True")

    # 2. Restricted non-admin user is denied with Unauthorized BEFORE target validation (even with invalid/empty targets).
    for bad_call in (
        {"device_id": [x.device_id]},
        {"device_id": ["nonexistent_device"]},
        {"run_probe": True},
    ):
        try:
            await hass.services.async_call(
                "herald",
                "collect_diagnostics",
                bad_call,
                blocking=True,
                return_response=True,
                context=Context(user_id=restricted.id),
            )
        except Unauthorized:
            pass
        else:
            raise AssertionError(f"restricted user must get Unauthorized for {bad_call}")

    # 3. Admin user is allowed.
    admin_res = await hass.services.async_call(
        "herald",
        "collect_diagnostics",
        {"device_id": [x.device_id], "run_probe": False},
        blocking=True,
        return_response=True,
        context=Context(user_id=owner.id),
    )
    assert list(admin_res) == [x.device_id] and admin_res[x.device_id]["ok"] is True, admin_res
    assert "probe_status" not in admin_res[x.device_id] and "probe" not in admin_res[x.device_id]
    assert admin_res[x.device_id]["diagnostics"]["receiver_diagnostics"]["schema"] == "herald_diag_v1"

    # 4. Omitted target with run_probe=True rejected; empty/unloaded targets rejected before return_response early return.
    for invalid_target in (
        {"run_probe": True},
        {"device_id": []},
        {"entity_id": []},
        {"device_id": ["unloaded_box_id"]},
        {"entity_id": ["notify.unloaded_tv"]},
    ):
        try:
            await hass.services.async_call(
                "herald",
                "collect_diagnostics",
                invalid_target,
                blocking=True,
                return_response=True,
                context=Context(user_id=owner.id),
            )
        except ServiceValidationError:
            pass
        else:
            raise AssertionError(f"collect_diagnostics must reject {invalid_target}")

    with patch.dict(hass.data["herald"], boxes={}):
        try:
            await hass.services.async_call(
                "herald",
                "collect_diagnostics",
                {"run_probe": False},
                blocking=True,
                return_response=True,
                context=Context(user_id=owner.id),
            )
        except ServiceValidationError:
            pass
        else:
            raise AssertionError("collect_diagnostics must reject when 0 boxes are loaded")

    # 5. Duplicate mixed selectors (device_id + notify entity_id for same TV) deduplicate to 1 probe & 1 response.
    probes_before = len(a.seen("POST", "diagnostics/probe"))
    dedup = await hass.services.async_call(
        "herald",
        "collect_diagnostics",
        {"device_id": [x.device_id, x.device_id], "entity_id": ["notify.east_notify"], "run_probe": True},
        blocking=True,
        return_response=True,
        context=Context(user_id=owner.id),
    )
    assert list(dedup) == [x.device_id] and len(a.seen("POST", "diagnostics/probe")) == probes_before + 1, dedup
    assert dedup[x.device_id]["probe_status"] == "ok" and dedup[x.device_id]["probe"]["ok"] is True

    # 6. 2 TVs with 1 offline (run_probe=False, no targets): returns both TVs — online live, offline local + safe error.
    y.clear_receiver_diagnostics()
    b.next["GET", "diagnostics"] = (503, {"ok": False, "error": "try later"})
    both_diag = await hass.services.async_call(
        "herald",
        "collect_diagnostics",
        {"run_probe": False},
        blocking=True,
        return_response=True,
        context=Context(user_id=owner.id),
    )
    assert set(both_diag) == {x.device_id, y.device_id}, both_diag
    assert both_diag[x.device_id]["diagnostics"]["receiver_diagnostics_meta"] == {"source": "live"}
    assert both_diag[y.device_id]["ok"] is True
    assert "receiver_diagnostics" not in both_diag[y.device_id]["diagnostics"]
    assert both_diag[y.device_id]["diagnostics"]["receiver_diagnostics_error"] == "try later"

    # 7. All 6 probe_status enum outcomes: ok, failed, skipped, busy, unsupported (flag + 404), error (500 + 403 + oversized).
    for mode, expected_status, expect_probe in (
        ("ok", "ok", True),
        ("failed", "failed", True),
        ("skipped", "skipped", True),
        ("busy", "busy", False),
        ("oversized", "error", False),
    ):
        a.diagnostics_probe_mode = mode
        res_p = await hass.services.async_call(
            "herald",
            "collect_diagnostics",
            {"device_id": [x.device_id], "run_probe": True},
            blocking=True,
            return_response=True,
            context=Context(user_id=owner.id),
        )
        row = res_p[x.device_id]
        assert row["ok"] is True and row["probe_status"] == expected_status, (mode, row)
        assert ("probe" in row) is expect_probe, (mode, row)
    a.diagnostics_probe_mode = "ok"

    # 403 access denied -> probe_status='error', 404 -> 'unsupported', 500 -> 'error'.
    for http_status, http_err, expected_status in (
        (403, "access denied", "error"),
        (404, "unknown path", "unsupported"),
        (500, "request failed", "error"),
    ):
        a.next["POST", "diagnostics/probe"] = (http_status, {"ok": False, "error": http_err})
        res_err = await hass.services.async_call(
            "herald",
            "collect_diagnostics",
            {"device_id": [x.device_id], "run_probe": True},
            blocking=True,
            return_response=True,
            context=Context(user_id=owner.id),
        )
        assert res_err[x.device_id]["probe_status"] == expected_status, (http_status, res_err)

    # Legacy TV without diagnostics_v1 -> probe_status='unsupported' without calling POST /v1/diagnostics/probe.
    a.flags["diagnostics_v1"] = False
    await x.async_refresh()
    probes_legacy = len(a.seen("POST", "diagnostics/probe"))
    res_legacy = await hass.services.async_call(
        "herald",
        "collect_diagnostics",
        {"device_id": [x.device_id], "run_probe": True},
        blocking=True,
        return_response=True,
        context=Context(user_id=owner.id),
    )
    assert res_legacy[x.device_id]["probe_status"] == "unsupported"
    assert len(a.seen("POST", "diagnostics/probe")) == probes_legacy
    a.flags["diagnostics_v1"] = True
    await x.async_refresh()

    # 8. Reauth invalidation: 401 on probe triggers auth_failed, clears cache, returns error + unauthorized diag error.
    await hass.services.async_call(
        "herald",
        "collect_diagnostics",
        {"device_id": [x.device_id], "run_probe": False},
        blocking=True,
        return_response=True,
        context=Context(user_id=owner.id),
    )
    assert x.last_receiver_diagnostics is not None
    a.next["POST", "diagnostics/probe"] = (401, {"ok": False, "error": "unauthorized"})
    res_401 = await hass.services.async_call(
        "herald",
        "collect_diagnostics",
        {"device_id": [x.device_id], "run_probe": True},
        blocking=True,
        return_response=True,
        context=Context(user_id=owner.id),
    )
    assert x.auth_failed is True and x.last_receiver_diagnostics is None
    assert res_401[x.device_id]["probe_status"] == "error"
    assert "receiver_diagnostics" not in res_401[x.device_id]["diagnostics"]
    assert res_401[x.device_id]["diagnostics"]["receiver_diagnostics_error"] == "unauthorized"
    assert await hass.config_entries.async_reload(x.entry.entry_id) is True
    x = x.entry.runtime_data
    print("PASS herald.collect_diagnostics admin gating, target/probe validation, probe_status enum, and reauth invalidation")

    # Tizen-style announce.ended with "outcome" (no "result") updates last_audio & audio_receipts without SSE crash.
    tizen_res = await east("announce", message="Tizen outcome check")
    assert tizen_res["ok"] is True and isinstance(tizen_res.get("job"), str), tizen_res
    a.emit("announce.ended", job=tizen_res["job"], outcome="played", output="tv")
    await until(
        lambda: hass.data["herald"]["last_announcement"].groups["tv"]["playback"].get("played") == 1
        and x.data.get("last_audio") == "played"
    )
    assert hass.states.get("sensor.east_last_audio").state == "played"
    assert (await diagnostic())["last_announcement"]["tv"]["playback"] == {"played": 1}
    # Malformed announce.ended (neither result nor outcome) must not kill the SSE stream.
    a.emit("announce.ended", job="missing-outcome", output="tv")
    tizen_res2 = await east("announce", message="Post malformed SSE check")
    a.emit("announce.ended", job=tizen_res2["job"], outcome="stopped", output="tv")
    await until(
        lambda: hass.data["herald"]["last_announcement"].groups["tv"]["playback"].get("stopped") == 1
        and x.data.get("last_audio") == "stopped"
    )
    assert (await diagnostic())["last_announcement"]["tv"]["playback"] == {"stopped": 1}
    print("PASS Tizen-style announce.ended with outcome updates last_audio and audio_receipts without SSE crash")

    # Silenced spoken cards return announce: {ok: true, skipped: reason} (never "unsupported") and record skipped.
    for skip_reason in ("quiet", "dnd", "privacy"):
        a.next["POST", "cards"] = (
            200,
            {
                "ok": True,
                "id": f"silenced-{skip_reason}",
                "category": "general",
                "state": "showing",
                "reason": None,
                "announce": {"ok": True, "skipped": skip_reason},
            },
        )
        sc_res = await east("show_card", title="Silenced spoken", announce=True)
        assert sc_res["ok"] is True and sc_res["skipped"] == skip_reason and sc_res["error"] is None, sc_res
        sc_diag = (await diagnostic())["last_announcement"]["tv"]
        assert (
            sc_diag["skipped"] == 1
            and sc_diag["accepted"] == 0
            and sc_diag["failed"] == 0
            and sc_diag["reasons"] == {"request": {skip_reason: 1}}
        ), sc_diag
    a.next["POST", "cards"] = (
        200,
        {
            "ok": True,
            "id": "silenced-dup",
            "category": "general",
            "state": "showing",
            "reason": None,
            "announce": {"ok": True, "duplicate": True, "skipped": "quiet"},
        },
    )
    dup_sc = await east("show_card", title="Silenced duplicate", announce=True, request_id="dup-skip-1")
    assert dup_sc["ok"] is True and dup_sc["duplicate"] is True and dup_sc["skipped"] == "quiet", dup_sc
    dup_diag = (await diagnostic())["last_announcement"]["tv"]
    assert dup_diag["skipped"] == 1 and dup_diag["reasons"] == {"request": {"duplicate": 1}}, dup_diag
    # Legacy receiver omitting "announce" still fails closed as "unsupported".
    a.next["POST", "cards"] = (
        200,
        {"ok": True, "id": "legacy-no-ann", "category": "general", "state": "showing", "reason": None},
    )
    legacy_sc = await east("show_card", title="Legacy spoken", announce=True)
    assert legacy_sc["ok"] is False and legacy_sc["error"] == "unsupported", legacy_sc
    print("PASS silenced spoken cards succeed as skipped in diagnostics while missing announce stays unsupported")

    # 409 "quiet", "dnd", and "privacy" on POST /v1/announce count as skipped in diagnostics.
    for policy_reason in ("quiet", "dnd", "privacy"):
        a.next["POST", "announce"] = (409, {"ok": False, "error": policy_reason})
        pol_res = await east("announce", message=f"Policy {policy_reason}")
        assert pol_res["ok"] is False and pol_res["status"] == 409 and pol_res["error"] == policy_reason, pol_res
        pol_diag = (await diagnostic())["last_announcement"]["tv"]
        assert (
            pol_diag["skipped"] == 1
            and pol_diag["failed"] == 0
            and pol_diag["accepted"] == 0
            and pol_diag["reasons"] == {"request": {policy_reason: 1}}
        ), pol_diag
    print("PASS 409 quiet, dnd, and privacy on POST /v1/announce count as skipped in diagnostics")

    # Full speaking-category matrix (known category, general fallback, excluded visual paths, no-retry, partitioning).
    from unittest.mock import PropertyMock

    orig_cats_a = json.loads(json.dumps(a.settings["categories"]))
    orig_cats_b = json.loads(json.dumps(b.settings["categories"]))
    prev_v1_a = a.flags.get("viewing_v1")
    prev_v1_b = b.flags.get("viewing_v1")
    prev_ann_b = b.announce_supported
    b.announce_supported = True
    a.flags["viewing_v1"] = True
    b.flags["viewing_v1"] = True
    await x.async_refresh()
    await y.async_refresh()
    hass.states.async_set("media_player.mock_cast_speaker", "idle", {"volume_level": 0.3})
    mock_speaker_opts = {
        "speakers": ["media_player.mock_cast_speaker"],
        "default_tts": speech.entity_id,
    }
    gen_quiet = {
        "id": "general",
        "name": "General",
        "builtin": True,
        "style": {},
        "look": "glass",
        "announce": False,
    }
    gen_loud = {**gen_quiet, "announce": True}
    door_loud = {
        "id": "doorbell",
        "name": "Doorbell",
        "builtin": False,
        "style": {},
        "look": "glass",
        "announce": True,
    }
    door_quiet = {**door_loud, "announce": False}

    with (
        patch.object(
            type(hass.data["herald"]["speakers"]),
            "options",
            new_callable=PropertyMock,
            return_value=mock_speaker_opts,
        ),
        patch.object(
            hass.data["herald"]["speakers"],
            "play",
            new_callable=AsyncMock,
            return_value={"ok": True, "stage": "request"},
        ) as mock_cast_play,
    ):
        # 1. Known speaking category + omitted announce + text -> HA TTS & Cast.
        await x.request("PUT", "settings", {"categories": [gen_quiet, door_loud]})
        await y.request("PUT", "settings", {"categories": [gen_quiet, door_loud]})
        await until(
            lambda: x.categories.get("doorbell", {}).get("announce") is True
            and y.categories.get("doorbell", {}).get("announce") is True
        )
        a.clips.clear()
        b.clips.clear()
        await hass.services.async_call("tts", "clear_cache", {}, blocking=True)
        tts_before = speech.calls
        res_known = await action(
            hass, "show_card", category="doorbell", title="Front door", message="Visitor"
        )
        assert set(res_known) == {x.device_id, y.device_id, "media_player.mock_cast_speaker"}, res_known
        assert all(v["ok"] is True for v in res_known.values()), res_known
        assert speech.calls == tts_before + 1
        assert last(a, "cards")["announce"]["clip"].startswith("tts-")
        assert last(b, "cards")["announce"]["clip"] == last(a, "cards")["announce"]["clip"]
        assert mock_cast_play.await_count == 1
        assert mock_cast_play.await_args.args[0] == "media_player.mock_cast_speaker"

        # 2. Unknown valid category falling back to general.announce=True -> HA TTS & Cast.
        await x.request("PUT", "settings", {"categories": [gen_loud, door_loud]})
        await y.request("PUT", "settings", {"categories": [gen_loud, door_loud]})
        await until(
            lambda: x.categories.get("general", {}).get("announce") is True
            and y.categories.get("general", {}).get("announce") is True
        )
        mock_cast_play.reset_mock()
        tts_before = speech.calls
        res_fallback = await action(
            hass, "show_card", category="unlisted_cat", title="Fallback", message="General speaks"
        )
        assert set(res_fallback) == {x.device_id, y.device_id, "media_player.mock_cast_speaker"}, res_fallback
        assert all(v["ok"] is True for v in res_fallback.values()), res_fallback
        assert speech.calls == tts_before + 1
        assert last(a, "cards")["announce"]["clip"].startswith("tts-")
        assert last(b, "cards")["announce"]["clip"].startswith("tts-")
        assert mock_cast_play.await_count == 1

        # 3. Excluded visual paths (on_pause, next_available, camera_toggle, camera_controls, media-only)
        #    with known speaking category, unknown fallback category, AND uncached/empty box.categories ->
        #    explicit announce: False on outbound card, succeeds against FakeHerald's 400 checks, keeps style.sound.
        excluded_cases = [
            ("on_pause", {"delivery": "on_pause", "wait_s": 30, "title": "Wait pause", "style": {"sound": "chime"}}),
            ("next_available", {"delivery": "next_available", "wait_s": 30, "title": "Wait next", "style": {"sound": "chime"}}),
            ("camera_toggle", {"camera_toggle": True, "id": "cat-tog", "video": {"url": "rtsp://fixture.invalid/cam"}, "title": "Cam", "style": {"sound": "chime"}}),
            ("toggle", {"toggle": True, "id": "cat-card-tog", "title": "Chart", "style": {"sound": "chime"}}),
            ("camera_controls", {"id": "cat-ctl", "video": {"url": "rtsp://fixture.invalid/cam"}, "camera_controls": [{"id": "unlock", "label": "Unlock"}], "title": "Porch", "style": {"sound": "chime"}}),
            ("media_only", {"image": {"icon": "mdi:door"}, "style": {"sound": "chime"}}),
        ]
        for label, payload in excluded_cases:
            for mode_name, cat_name, clear_cache in (
                ("known", "doorbell", False),
                ("fallback", "mystery_cat", False),
                ("uncached", "mystery_cat", True),
            ):
                if clear_cache:
                    x._live_categories = {}
                else:
                    await x.snapshot()
                a.cards.pop("cat-tog", None)
                a.cards.pop("cat-card-tog", None)
                mock_cast_play.reset_mock()
                res_ex = await east("show_card", category=cat_name, **payload)
                assert res_ex["ok"] is True, (label, mode_name, res_ex)
                sent = last(a, "cards")
                assert sent.get("announce") is False, (label, mode_name, sent)
                assert sent.get("style", {}).get("sound") == "chime", (label, mode_name, sent)
                mock_cast_play.assert_not_awaited()
            await x.snapshot()
        await east("clear_card", id="cat-tog")
        await east("clear_card", id="cat-card-tog")
        await east("clear_card", id="cat-ctl")

        # 4. Lost visual reply with announce: False makes strictly ONE POST (no retry).
        for drop_label, drop_kwargs in (
            ("injected-false", {"category": "doorbell", "image": {"icon": "mdi:bell"}}),
            ("explicit-false", {"category": "doorbell", "title": "Silent drop", "announce": False}),
        ):
            before_drop = len(a.seen("POST", "cards"))
            a.drops.add(("POST", "cards"))
            drop_res = await east("show_card", **drop_kwargs)
            a.drops.discard(("POST", "cards"))
            assert drop_res["ok"] is False, (drop_label, drop_res)
            assert len(a.seen("POST", "cards")) == before_drop + 1, (drop_label, len(a.seen("POST", "cards")) - before_drop)
            assert last(a, "cards").get("announce") is False, (drop_label, last(a, "cards"))

        # 5. Explicit announce: False on speaking category -> silent on TV & Cast.
        mock_cast_play.reset_mock()
        res_silent = await action(
            hass, "show_card", category="doorbell", title="Explicit silent", message="No audio", announce=False
        )
        assert set(res_silent) == {x.device_id, y.device_id} and all(v["ok"] is True for v in res_silent.values())
        assert last(a, "cards").get("announce") is False and last(b, "cards").get("announce") is False
        mock_cast_play.assert_not_awaited()

        # 6. TV-only target -> no Cast.
        mock_cast_play.reset_mock()
        b_cards_before = len(b.seen("POST", "cards"))
        res_tv_only = await action(
            hass, "show_card", device_id=x.device_id, category="doorbell", title="East only", message="No cast"
        )
        assert set(res_tv_only) == {x.device_id} and res_tv_only[x.device_id]["ok"] is True
        assert isinstance(last(a, "cards").get("announce"), dict) and "clip" in last(a, "cards")["announce"]
        assert len(b.seen("POST", "cards")) == b_cards_before
        mock_cast_play.assert_not_awaited()

        # 7. Speaker-only target -> no category inference.
        mock_cast_play.reset_mock()
        a_cards_before, b_cards_before = len(a.seen("POST", "cards")), len(b.seen("POST", "cards"))
        res_sp_only = await action(
            hass,
            "show_card",
            speakers=["media_player.mock_cast_speaker"],
            category="doorbell",
            title="Speaker only",
            message="No infer",
        )
        assert res_sp_only == {}, res_sp_only
        assert len(a.seen("POST", "cards")) == a_cards_before and len(b.seen("POST", "cards")) == b_cards_before
        mock_cast_play.assert_not_awaited()

        # 8. Mixed speaking/quiet TVs -> partitioned cleanly (East speaks via HA TTS, West gets visual card).
        await x.request("PUT", "settings", {"categories": [gen_quiet, door_loud]})
        await y.request("PUT", "settings", {"categories": [gen_quiet, door_quiet]})
        await until(
            lambda: x.categories.get("doorbell", {}).get("announce") is True
            and y.categories.get("doorbell", {}).get("announce") is False
            and x.categories.get("general", {}).get("announce") is False
        )
        mock_cast_play.reset_mock()
        b_viewing_before = len(b.seen("GET", "viewing"))
        res_mixed = await action(
            hass, "show_card", category="doorbell", title="Mixed TVs", message="Partitioned"
        )
        assert list(res_mixed) == [*hass.data["herald"]["boxes"], "media_player.mock_cast_speaker"], res_mixed
        assert all(v["ok"] is True for v in res_mixed.values()), res_mixed
        assert isinstance(last(a, "cards").get("announce"), dict) and "clip" in last(a, "cards")["announce"]
        assert "announce" not in last(b, "cards")
        assert mock_cast_play.await_count == 1
        assert len(b.seen("GET", "viewing")) == b_viewing_before == 0

    # Restore categories & viewing_v1 flags cleanly.
    await x.request("PUT", "settings", {"categories": orig_cats_a})
    await y.request("PUT", "settings", {"categories": orig_cats_b})
    await x.snapshot()
    await y.snapshot()
    if prev_v1_a is None:
        a.flags.pop("viewing_v1", None)
    else:
        a.flags["viewing_v1"] = prev_v1_a
    if prev_v1_b is None:
        b.flags.pop("viewing_v1", None)
    else:
        b.flags["viewing_v1"] = prev_v1_b
    b.announce_supported = prev_ann_b
    await x.async_refresh()
    await y.async_refresh()
    print("PASS speaking-category matrix, fallback, excluded announce:False, no-retry, and mixed partitioning")

    # herald.set_audio: auth (admin, POLICY_CONTROL non-admin, unauthorized, mixed), validation, 0/False, outputs, entities.
    from homeassistant.auth.models import Group
    from homeassistant.auth.permissions.const import POLICY_CONTROL

    reg = er.async_get(hass)
    east_notify = next(
        e.entity_id for e in er.async_entries_for_config_entry(reg, x.entry.entry_id) if e.domain == "notify"
    )
    west_notify = next(
        e.entity_id for e in er.async_entries_for_config_entry(reg, y.entry.entry_id) if e.domain == "notify"
    )
    east_grp = Group(
        id="herald_set_audio_east",
        name="East Audio Control",
        policy={"entities": {"entity_ids": {east_notify: {POLICY_CONTROL: True}}}},
    )
    hass.auth._store._groups[east_grp.id] = east_grp
    east_user = await hass.auth.async_create_user("East audio user", group_ids=[east_grp.id])
    assert not east_user.is_admin

    a_puts_before, b_puts_before = len(a.seen("PUT", "settings")), len(b.seen("PUT", "settings"))
    # Reject implicit broadcast & empty targets.
    for bad_audio in (
        {"volume_tv": 50},
        {"device_id": [], "volume_tv": 50},
        {"entity_id": [], "volume_tv": 50},
        {"device_id": [x.device_id]},  # empty patch
    ):
        try:
            await hass.services.async_call(
                "herald",
                "set_audio",
                bad_audio,
                blocking=True,
                return_response=True,
                context=Context(user_id=owner.id),
            )
        except ServiceValidationError:
            pass
        else:
            raise AssertionError(f"set_audio must reject {bad_audio}")

    # Reject bool for int, non-bool for bool, out-of-range ints.
    for bad_typed in (
        {"device_id": [x.device_id], "volume_tv": True},
        {"device_id": [x.device_id], "volume_tv": False},
        {"device_id": [x.device_id], "volume_speaker": True},
        {"device_id": [x.device_id], "volume_tv": -1},
        {"device_id": [x.device_id], "volume_tv": 101},
        {"device_id": [x.device_id], "chime": 1},
        {"device_id": [x.device_id], "dnd": "no"},
    ):
        try:
            await hass.services.async_call(
                "herald",
                "set_audio",
                bad_typed,
                blocking=True,
                return_response=True,
                context=Context(user_id=owner.id),
            )
        except (vol.Invalid, ServiceValidationError):
            pass
        else:
            raise AssertionError(f"set_audio must reject bad typed {bad_typed}")

    # Reject unauthorized non-admin AND mixed authorized/unauthorized targets before any network write.
    for actor_id, targets in (
        (restricted.id, {"device_id": [x.device_id]}),
        (restricted.id, {"entity_id": [east_notify]}),
        (east_user.id, {"device_id": [x.device_id, y.device_id]}),
        (east_user.id, {"entity_id": [east_notify, west_notify]}),
        (east_user.id, {"device_id": [y.device_id]}),
    ):
        try:
            await hass.services.async_call(
                "herald",
                "set_audio",
                {**targets, "volume_tv": 45},
                blocking=True,
                return_response=True,
                context=Context(user_id=actor_id),
            )
        except Unauthorized:
            pass
        else:
            raise AssertionError(f"set_audio must reject unauthorized actor {actor_id} for {targets}")
    assert len(a.seen("PUT", "settings")) == a_puts_before
    assert len(b.seen("PUT", "settings")) == b_puts_before

    # Admin succeeds and refreshes all audio + DND entities.
    admin_audio = await hass.services.async_call(
        "herald",
        "set_audio",
        {
            "device_id": [x.device_id],
            "volume_tv": 55,
            "chime": True,
            "dnd": True,
            "volume_speaker": 40,
            "speaker_at_night": "always",
        },
        blocking=True,
        return_response=True,
        context=Context(user_id=owner.id),
    )
    assert admin_audio[x.device_id]["ok"] is True, admin_audio
    assert a.seen("PUT", "settings")[-1] == {
        "audio": {"volume_tv": 55, "chime": True, "volume_speaker": 40, "speaker_at_night": "always"},
        "display": {"dnd": True},
    }
    assert float(hass.states.get("number.east_announcement_volume").state) == 55.0
    assert hass.states.get("switch.east_announcement_chime").state == "on"
    assert float(hass.states.get("number.east_speaker_volume").state) == 40.0
    assert hass.states.get("select.east_speaker_at_night").state == "always"
    assert hass.states.get("switch.east_do_not_disturb").state == "on"

    # Authorized non-admin user with POLICY_CONTROL succeeds (by entity_id and device_id) preserving 0 and False.
    user_audio = await hass.services.async_call(
        "herald",
        "set_audio",
        {
            "entity_id": [east_notify],
            "volume_tv": 0,
            "chime": False,
            "dnd": False,
            "volume_speaker": 0,
            "speaker_at_night": "never",
        },
        blocking=True,
        return_response=True,
        context=Context(user_id=east_user.id),
    )
    assert user_audio[x.device_id]["ok"] is True, user_audio
    assert a.seen("PUT", "settings")[-1] == {
        "audio": {"volume_tv": 0, "chime": False, "volume_speaker": 0, "speaker_at_night": "never"},
        "display": {"dnd": False},
    }
    assert float(hass.states.get("number.east_announcement_volume").state) == 0.0
    assert hass.states.get("switch.east_announcement_chime").state == "off"
    assert float(hass.states.get("number.east_speaker_volume").state) == 0.0
    assert hass.states.get("select.east_speaker_at_night").state == "never"
    assert hass.states.get("switch.east_do_not_disturb").state == "off"

    # Authorized non-admin also succeeds when targeting by device_id.
    user_audio_dev = await hass.services.async_call(
        "herald",
        "set_audio",
        {"device_id": [x.device_id], "volume_tv": 30},
        blocking=True,
        return_response=True,
        context=Context(user_id=east_user.id),
    )
    assert user_audio_dev[x.device_id]["ok"] is True
    assert float(hass.states.get("number.east_announcement_volume").state) == 30.0

    # Speaker-only fields refused on TV-only target without failing speaker-capable target.
    b.flags["outputs"] = ["tv"]
    await y.async_refresh()
    b_puts_tvonly = len(b.seen("PUT", "settings"))
    split_audio = await hass.services.async_call(
        "herald",
        "set_audio",
        {
            "device_id": [x.device_id, y.device_id],
            "volume_tv": 65,
            "chime": True,
            "volume_speaker": 35,
            "speaker_at_night": "urgent",
        },
        blocking=True,
        return_response=True,
        context=Context(user_id=owner.id),
    )
    assert split_audio[x.device_id]["ok"] is True, split_audio
    assert (
        split_audio[y.device_id]["ok"] is False
        and split_audio[y.device_id]["stage"] == "prepare"
        and split_audio[y.device_id]["error"] == "output not available"
    ), split_audio
    assert len(b.seen("PUT", "settings")) == b_puts_tvonly
    assert float(hass.states.get("number.east_announcement_volume").state) == 65.0
    assert hass.states.get("switch.east_announcement_chime").state == "on"
    assert float(hass.states.get("number.east_speaker_volume").state) == 35.0
    assert hass.states.get("select.east_speaker_at_night").state == "urgent"
    # TV-only target still accepts TV/DND-only fields cleanly.
    tv_only_ok = await hass.services.async_call(
        "herald",
        "set_audio",
        {"device_id": [y.device_id], "volume_tv": 80, "chime": False, "dnd": False},
        blocking=True,
        return_response=True,
        context=Context(user_id=owner.id),
    )
    assert tv_only_ok[y.device_id]["ok"] is True, tv_only_ok
    assert float(hass.states.get("number.west_announcement_volume").state) == 80.0
    assert hass.states.get("switch.west_announcement_chime").state == "off"
    b.flags.pop("outputs", None)
    await y.async_refresh()
    print("PASS herald.set_audio auth, validation, 0/False preservation, speaker gating, and entity refresh")

    # Diagnostics exports tv.stream_music_volume/max/muted and viewing_v1/mode/source/selection.
    prev_tv_flag = dict(a.flags["tv"])
    prev_viewing_state = dict(a.viewing)
    prev_v1_flag = a.flags.get("viewing_v1")
    a.flags["viewing_v1"] = True
    a.viewing.update(mode="cinema", selection="cinema", mode_source="manual")
    a.flags["tv"] = {
        **prev_tv_flag,
        "stream_music_volume": 11,
        "stream_music_max": 15,
        "stream_music_muted": False,
    }
    await x.async_refresh()
    diag_status = (await diagnostic())["status"]
    assert diag_status["viewing_v1"] is True, diag_status
    assert diag_status["viewing_mode"] == "cinema", diag_status
    assert diag_status["viewing_source"] == "manual", diag_status
    assert diag_status["viewing_selection"] == "cinema", diag_status
    assert diag_status["tv"]["stream_music_volume"] == 11, diag_status["tv"]
    assert diag_status["tv"]["stream_music_max"] == 15, diag_status["tv"]
    assert diag_status["tv"]["stream_music_muted"] is False, diag_status["tv"]

    a.viewing.pop("mode_source", None)
    a.viewing.update(mode="normal", selection="auto")
    a.flags["tv"] = {
        **prev_tv_flag,
        "stream_music_volume": 0,
        "stream_music_max": 15,
        "stream_music_muted": True,
    }
    await x.async_refresh()
    diag_status2 = (await diagnostic())["status"]
    assert diag_status2["viewing_mode"] == "normal", diag_status2
    assert diag_status2["viewing_source"] == "default", diag_status2
    assert diag_status2["viewing_selection"] == "auto", diag_status2
    assert diag_status2["tv"]["stream_music_volume"] == 0, diag_status2["tv"]
    assert diag_status2["tv"]["stream_music_max"] == 15, diag_status2["tv"]
    assert diag_status2["tv"]["stream_music_muted"] is True, diag_status2["tv"]

    a.flags["tv"] = prev_tv_flag
    a.viewing.clear()
    a.viewing.update(prev_viewing_state)
    if prev_v1_flag is None:
        a.flags.pop("viewing_v1", None)
    else:
        a.flags["viewing_v1"] = prev_v1_flag
    await x.async_refresh()
    print("PASS diagnostics exports stream_music volume/max/muted and viewing_v1/mode/source/selection")

    # General card toggle (`toggle: true`) on non-video cards (PLAN-20261228-card-toggle-last-card T01).
    for tog_id, tog_extra in (
        ("text_toggle", {"title": "Status", "message": "Tariff chart"}),
        ("image_toggle", {"image": {"icon": "mdi:chart-bar"}, "style": {"placement": "fullscreen", "size": "full", "duration": 60, "sound": "none"}}),
    ):
        a.cards.pop(tog_id, None)
        opened = await east("show_card", id=tog_id, toggle=True, **tog_extra)
        assert opened["ok"] is True and tog_id in a.cards, (tog_id, opened)
        sent = last(a, "cards")
        assert "toggle" not in sent and "camera_toggle" not in sent, sent
        # Another card appearing in between does not break toggling this specific card off.
        await east("show_card", id="interloper", title="Doorbell")
        assert "interloper" in a.cards and tog_id in a.cards
        closed = await east("show_card", id=tog_id, toggle=True, **tog_extra)
        assert closed["ok"] is True and tog_id not in a.cards and "interloper" in a.cards, (tog_id, closed)
        await east("clear_card", id="interloper")

    # Concurrent double-taps serialize via per-ID lock: open once, close once.
    fast_before = sum(row.get("id") == "fast_card_toggle" for row in a.seen("POST", "cards"))
    fast_params = {"device_id": [x.device_id], "id": "fast_card_toggle", "toggle": True, "title": "Chart"}
    await asyncio.gather(*(action(hass, "show_card", **fast_params) for _ in range(2)))
    assert "fast_card_toggle" not in a.cards
    assert sum(row.get("id") == "fast_card_toggle" for row in a.seen("POST", "cards")) == fast_before + 1

    # Closing an already-open card succeeds even when opening it would fail _preflight.
    prev_allowances = a.flags.get("allowances_v1")
    prev_max_buttons = a.flags.get("max_card_buttons")
    try:
        a.flags["allowances_v1"] = a.policy(license="pro")["allowances_v1"]
        a.flags["max_card_buttons"] = 3
        await x.async_refresh()
        a.cards["downgraded_toggle"] = {"id": "downgraded_toggle", "category": "general", "state": "showing"}
        four_buttons = [{"id": f"b{i}", "label": f"B{i}", "action": "event"} for i in range(4)]
        closed_dg = await east("show_card", id="downgraded_toggle", toggle=True, title="Close me", buttons=four_buttons)
        assert closed_dg["ok"] is True and "downgraded_toggle" not in a.cards, closed_dg
        posts_before_dg = len(a.seen("POST", "cards"))
        reopen_dg = await east("show_card", id="downgraded_toggle", toggle=True, title="Close me", buttons=four_buttons)
        assert reopen_dg["ok"] is False and len(a.seen("POST", "cards")) == posts_before_dg, reopen_dg
    finally:
        if prev_allowances is None:
            a.flags.pop("allowances_v1", None)
        else:
            a.flags["allowances_v1"] = prev_allowances
        a.flags["max_card_buttons"] = prev_max_buttons
        a.cards.pop("downgraded_toggle", None)
        await x.async_refresh()

    # Validation refusals for toggle and backwards-compatible camera_toggle.
    for bad_toggle in (
        {"device_id": [x.device_id], "toggle": True, "title": "No ID"},
        {"id": "no_tv_toggle", "toggle": True, "title": "Untargeted"},
        {"device_id": [x.device_id, y.device_id], "id": "two_tv_toggle", "toggle": True, "title": "Two TVs"},
        {"device_id": [x.device_id], "id": "spoken_toggle", "toggle": True, "title": "Spoken", "announce": True},
        {"device_id": [x.device_id], "id": "delayed_toggle", "toggle": True, "title": "Later", "delivery": "on_pause", "wait_s": 30},
        {"device_id": [x.device_id], "id": "cam_no_video", "camera_toggle": True, "title": "Not a camera"},
    ):
        try:
            await action(hass, "show_card", **bad_toggle)
        except ServiceValidationError:
            pass
        else:
            raise AssertionError(f"Expected ServiceValidationError for {bad_toggle!r}")
    print("PASS general card toggle: text/image open+close, interloper resilience, concurrency, preflight bypass on close, validation")

    bootstrap = HeraldClient(hass, "127.0.0.1", b.port, token=b.token)
    await bootstrap.request("GET", "info")
    assert not b.public_auth_seen
    requests = b.request_count
    for method, path in (("GET", "status"), ("POST", "pair/start")):
        try:
            await bootstrap.request(method, path)
        except ApiError:
            pass
        else:
            raise AssertionError("unpinned request accepted")
    assert b.request_count == requests
    await b.rotate_certificate()
    requests = b.request_count
    for method, path in (
        ("GET", "status"),
        ("GET", "events"),
        ("POST", "cards"),
        ("PUT", "settings"),
        ("DELETE", "clients/self"),
    ):
        try:
            await y.client.request(method, path)
        except ApiError as exc:
            assert exc.status == 0 and exc.error == "certificate changed"
        else:
            raise AssertionError("rotated certificate accepted")
    assert b.request_count == requests
    print("PASS every request after pairing uses the pinned certificate")


if __name__ == "__main__":
    run(exercise)
    sys.stdout.flush()
    sys.stderr.flush()
    # CPython 3.14 segfaults in GC at interpreter shutdown after the HA fixtures stop.
    os._exit(0)
