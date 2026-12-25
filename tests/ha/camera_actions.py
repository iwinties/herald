"""Offline camera blueprint tests against two paired receivers and HA's actual automation engine."""
import asyncio
from datetime import UTC, datetime, timedelta
from pathlib import Path
import shutil
import time
from unittest.mock import patch

import yaml

from fake_herald import action, away, pair, run, until


def automation(name, *, wall=False, **inputs):
    return {
        "id": name, "alias": name,
        "use_blueprint": {
            "path": "herald/doorbell_camera_" + ("wall" if wall else "pip") + ".yaml",
            "input": inputs,
        },
    }


async def exercise(hass, a, b, root):
    from custom_components.herald import camera_actions

    for k in ("max_card_buttons", "free_card_buttons", "monitor_buttons_v1", "camera_crop_v1"):
        b.flags.pop(k)
    a.flags["remote_keys_v1"] = True
    a.remote_keys = [{"id": "front", "name": "Front", "key_code": 191, "device": None,
                      "device_name": "Remote", "press": "event", "hold": "event", "double": "event",
                      "keep_normal": False}]
    a.remote_keys_revision = 1
    x, y = [(await pair(hass, box)).runtime_data for box in (a, b)]
    await until(lambda: hass.states.get("event.east_front") is not None)
    for count in range(5):
        choices = [{"id": f"reply_{n}", "label": "📦 Please leave it by the back door"} for n in range(count)]
        buttons = camera_actions.buttons(choices, 6)
        assert len(buttons) == count + 2 and buttons[-1]["action"] == "dismiss"
        assert len({c["label"] for c in buttons}) == len(buttons)
        assert all(len(c["label"].encode("utf-16-le")) <= 48 for c in buttons)
    assert camera_actions.buttons([{"id": "a", "label": "Dismiss"}], 6)[0]["label"] != "Dismiss"
    print("PASS distinct labels fit Android UTF-16 including emoji, reserved names and four long phrases")
    registry = camera_actions.CameraControls()
    controls = [{"id": "porch", "label": "Porch", "feed": 0}]
    offer = {"id": "test", "camera_controls": controls, "category": "camera"}
    press_data = {"type": "card.button", "id": "test", "button": "porch", "stream_index": 0,
                  "time": int(time.time() * 1000), "seq": 7}
    for state in ("skipped", "ended", "expired", "unknown"):
        registry.sent(offer, {"state": state})
        assert not registry.observe(press_data)
    registry.sent(offer, {"state": "showing"})
    assert not registry.observe(dict(press_data, stream_index=False))
    assert not registry.observe(dict(press_data, time=press_data["time"] + 10000))
    assert registry.observe(press_data)
    assert not registry.observe(dict(press_data, time=press_data["time"] + 1))
    registry.sent(offer, {"state": "showing", "event_seq": 21})
    assert not registry.observe(dict(press_data, seq=21))
    assert not registry.observe(dict(press_data, seq=20, type="card.ended"))
    assert registry.observe(dict(press_data, seq=22))
    assert not registry.observe(dict(press_data, seq=23, time=press_data["time"] - 31000))
    for seq, skew in enumerate((2250, 4000, 10000), 24):
        ahead = dict(press_data, seq=seq, time=press_data["time"] + skew)
        assert registry.observe(ahead), "missed a fresh sequence on a fast TV"
        assert not registry.observe(ahead)
    registry.clear({"category": "camera"})
    assert not registry.observe(dict(press_data, seq=23))
    try:
        camera_actions.prepare({**offer, "streams": [{}, {}],
            "camera_controls": controls + [dict(controls[0], feed=1)]}, a.flags, monitor=True)
    except ValueError as exc:
        assert "distinct" in str(exc)
    else:
        raise AssertionError("same control ID on multiple feeds")
    print("PASS no action from skipped, cleared or ambiguous feed controls")
    for monitor in (False, True):
        source = {"mode": "wall", "streams": [{}, {}]} if monitor else {"video": {"camera": "camera.front"}}
        replies = [{"id": f"c{i}", "label": f"Choice {i}"} for i in range(3)]
        shared = {**source, "id": "door", "camera_controls": replies}
        for pro, ids in ((False, ["c0", "c1", "c2", "dismiss"]),
                         (True, ["c0", "c1", "c2", "expand", "dismiss"])):
            view = camera_actions.prepare(shared, {**a.flags, "pro": pro}, monitor=monitor)
            assert [b["id"] for b in view["buttons"]] == ids
        assert "buttons" not in shared and shared["camera_controls"] == replies
        small = camera_actions.prepare({**shared, "camera_controls": replies[:2]},
                                       {**a.flags, "pro": False}, monitor=monitor)
        assert [b["id"] for b in small["buttons"]] == ["c0", "c1", "expand", "dismiss"]
        icons = [{"id": "food", "icon": "mdi:food"}, {"id": "package", "icon": "emoji:📦"}]
        floating = {**shared, "style": {"camera_buttons": "floating"}, "camera_controls": icons,
                    "camera_navigation_first": True}
        for supported in (False, True):
            out = camera_actions.prepare(floating, {**a.flags, "floating_icons_v1": supported}, monitor=monitor)
            assert out["style"]["camera_buttons"] == ("floating" if supported else "on_focus")
            assert [item["id"] for item in out["buttons"]] == ["expand", "dismiss", "food", "package"]
            assert all("label" not in item for item in out["buttons"])
            assert "camera_navigation_first" not in out and floating["style"]["camera_buttons"] == "floating"
        navigation = camera_actions.prepare({**floating, "camera_controls": []}, a.flags, monitor=monitor)
        assert [b["icon"] for b in navigation["buttons"]] == ["mdi:fullscreen", "mdi:close"]
        assert all("label" not in b for b in navigation["buttons"])
        legacy = camera_actions.prepare({**shared, "camera_controls": []}, a.flags, monitor=monitor)
        assert [b["label"] for b in legacy["buttons"]] == ["Expand", "Dismiss"]
        if monitor:
            split = camera_actions.prepare({**floating, "mode": "single", "style": {"camera_buttons": "on_focus"},
                                            "camera_controls": [dict(icons[0], feed=0)]}, a.flags, monitor=True)
            assert [b["id"] for b in split["streams"][1]["buttons"]] == ["expand", "dismiss"]
            assert all("icon" in b and "label" not in b for s in split["streams"] for b in s["buttons"])
        for bad in ({}, {"icon": "house"}, {"icon": "emoji: "}, {"icon": "emoji:ABCDEFGHI"}):
            try:
                camera_actions.buttons([{"id": "bad", **bad}], 4)
                raise AssertionError(bad)
            except ValueError:
                pass
    print("PASS three shared Free replies keep Dismiss, two or Pro also keep Expand")
    from custom_components.herald import allowances
    from custom_components.herald.diagnostics import receiver_status
    import json
    for scenario in json.loads((Path(__file__).parents[1] / "fixtures/paid_r1.json").read_text())["cases"]:
        status = a.policy(scenario["baseline"], scenario["license"], scenario["platform"])
        limits = allowances.resolve(status)
        assert limits.summary() == scenario["expect"]["allowances_v1"]
        assert receiver_status(status)["allowances_v1"] == limits.summary()
        send = {**shared, "camera_controls": replies[:1]}
        ids = [item["id"] for item in camera_actions.prepare(send, {**a.flags, **status}, monitor=True)["buttons"]]
        assert ids == (["dismiss", "c0"] if limits.card_buttons == 2 else ["c0", "expand", "dismiss"])
        if limits.card_buttons == 2:
            try:
                camera_actions.prepare(shared, {**a.flags, **status}, monitor=True)
                raise AssertionError("lost explicit replies")
            except allowances.Locked as exc:
                assert "including Dismiss" in str(exc)
    good = a.policy()
    for bad in (None, {}, {"baseline": "current"}, dict(good["allowances_v1"], quick_controls=2.0),
                dict(good["allowances_v1"], rotation=0), dict(good["allowances_v1"], other="private")):
        source = {**good, "allowances_v1": bad}
        assert "allowances_v1" not in receiver_status(source)
        try:
            allowances.resolve(source)
            raise AssertionError("malformed allowance was accepted")
        except allowances.RefreshRequired:
            pass
    assert allowances.resolve({}).card_buttons == 3
    assert allowances.shared_chip_budget({"version": "0.7.3"})
    assert not allowances.shared_chip_budget({"version": "0.7.4"})
    assert not allowances.shared_chip_budget({"edition": "tizen", "version": "0.3.0"})
    print("PASS all 50 receiver allowances, navigation order, safe diagnostics and historical budgets")
    posted, spoken, calls = [], [], []

    async def save(call):
        posted.append(dict(call.data))
        calls.append("record")

    async def speak(call):
        spoken.append(dict(call.data))
        calls.append("speak")

    hass.services.async_register("fixture", "record", save)
    started, release = asyncio.Event(), asyncio.Event()
    completed = []

    async def hold(call):
        started.set()
        await release.wait()
        completed.append(True)

    hass.services.async_register("fixture", "hold", hold)
    hass.services.async_register("tts", "speak", speak)
    folder = Path(hass.config.config_dir)
    shutil.copytree(Path(__file__).parents[2] / "blueprints", folder / "blueprints", dirs_exist_ok=True)
    path = folder / "configuration.yaml"
    cfg = yaml.safe_load(path.read_text()) if path.is_file() else {}
    cfg = cfg or {}
    for ent in ("camera.front", "camera.back"):
        hass.states.async_set(ent, "idle")
    for ent in ("event.door", "event.wall"):
        hass.states.async_set(ent, "unknown")
    for ent in ("binary_sensor.one", "binary_sensor.two", "binary_sensor.browse",
                "binary_sensor.busy_camera", "binary_sensor.busy_wall"):
        hass.states.async_set(ent, "off")
    stamp = int(time.time())
    hass.states.async_set("camera.still", "idle", {"timestamp": stamp})
    choice = [{"action": "fixture.record", "data": {
        "source": "{{ tv_device_id }}", "camera": "{{ camera_entity_id }}", "button": "{{ button_id }}",
    }}]
    msg = "📦 Please leave it by the back door."
    opts = dict(camera_entity="camera.front", reply_1=msg, reply_2="📦 Please leave it by the porch.",
                reply_speaker="media_player.door", reply_tts="tts.local", cooldown_seconds=0)
    feeds = dict(cameras=["camera.front", "camera.back"], target_tvs=[x.device_id],
                 feed_1_label="Porch", feed_1_actions=choice, feed_2_label="Garden",
                 feed_2_actions=choice, snapshot_1="camera.still", crop_2={"x": 80, "zoom": 120})
    cfg["automation"] = [
        automation("primary", trigger_entity="binary_sensor.one", **opts),
        automation("secondary", trigger_entity="binary_sensor.two", target_tvs=[x.device_id], **opts),
        automation("bell", trigger_entity="event.door", camera_entity="camera.front", event_type="ding",
                   target_tvs=[x.device_id], snapshot_camera="camera.still", max_seconds=0,
                   reply_1_label="Leave it", reply_1_actions=choice, reply_1=msg, reply_speaker="media_player.door", reply_tts="tts.local",
                   reply_2_label="Coming", reply_2_actions=choice,
                   reply_3_label="Light", reply_3_actions=choice, reply_4_label="Night", reply_4_actions=choice,
                   crop_enabled=True, crop_x=60, crop_zoom=125),
        automation("remote", trigger_entity="event.east_front", camera_entity="camera.front",
                   max_seconds=15, play_chime=False, reply_2_label="Porch", reply_2_actions=choice),
        automation("wall", wall=True, trigger_entity="event.wall", **feeds),
        automation("browse", wall=True, trigger_entity="binary_sensor.browse", view_mode="single", **feeds),
        automation("busy_camera", trigger_entity="binary_sensor.busy_camera", camera_entity="camera.front",
                   target_tvs=[x.device_id], cooldown_seconds=0, reply_1_label="Wait",
                   reply_1_actions=[{"action": "fixture.hold"}]),
        automation("busy_wall", wall=True, trigger_entity="binary_sensor.busy_wall", target_tvs=[x.device_id],
                   cameras=["camera.front", "camera.back"], feed_1_label="Wait",
                   feed_1_actions=[{"action": "fixture.hold"}]),
    ]
    profile = {"target_tvs": [x.device_id, y.device_id], "room_helper": "input_select.herald_tv"}
    cfg["script"] = {
        "herald_front_door": {"use_blueprint": {"path": "herald/notification_profile.yaml", "input": {
            **profile, "card_title": "Front door", "camera_entity": "camera.front",
            "crop": {"zoom": 140}, "play_chime": True, "seconds": 28,
            "snapshot_camera": "camera.still"}}},
        "herald_reminder": {"use_blueprint": {"path": "herald/notification_profile.yaml", "input": {
            **profile, "message_helper": "input_text.herald_message", "look_id": "glass"}}},
    }
    from homeassistant.setup import async_setup_component
    path.write_text(yaml.safe_dump(cfg))
    if "script" in hass.config.components:
        await hass.services.async_call("script", "reload", blocking=True)
    else:
        assert await async_setup_component(hass, "script", {"script": cfg["script"]})
    await hass.async_block_till_done()
    assert hass.states.get("script.herald_front_door") and hass.states.get("script.herald_reminder")
    await hass.services.async_call("automation", "reload", blocking=True)
    await hass.async_block_till_done()
    for auto in cfg["automation"]:
        state = hass.states.get("automation." + auto["id"])
        assert state and state.state == "on", (auto["id"], state)
    assert not a.seen("POST", "cards")

    async def update(entity, state, attrs=None):
        hass.states.async_set(entity, state, attrs or {})
        await hass.async_block_till_done()

    async def pulse(ent="event.door", kind="ding", offset=0, **attrs):
        value = (datetime.now(UTC) + timedelta(seconds=offset)).isoformat(timespec="microseconds")
        await update(ent, value, {"event_type": kind, **attrs})

    async def press(box, key, button="reply_1", **extras):
        await box.process_event({"type": "card.button", "id": key, "button": button,
                                 "seq": time.monotonic_ns(), "time": int(time.time() * 1000), **extras})
        await hass.async_block_till_done()

    def cards(box=a):
        return box.seen("POST", "cards")

    def latest(box=a):
        return cards(box)[-1]

    with patch("homeassistant.components.camera.async_get_stream_source", return_value="rtsp://fixture.test/live"):
        await update("binary_sensor.one", "on")
        first = latest()["id"]
        assert latest(b)["id"] == first and len(latest()["buttons"]) == 4 and len(latest(b)["buttons"]) == 3
        assert latest(b)["buttons"][0]["action"] == "dismiss"
        assert [b["id"] for b in latest()["buttons"][:2]] == ["expand", "dismiss"]
        await update("binary_sensor.two", "on")
        other = latest()["id"]
        assert first != other and latest(b)["id"] == first
        await press(y, other, camera_control=True)
        await press(x, other, time=int(time.time() * 1000) - 31000)
        await press(x, other, button="reply_4")
        assert not spoken
        receipt = {"time": int(time.time() * 1000), "seq": 1234}
        await press(x, first, **receipt)
        await press(x, first, **receipt)
        assert [s["message"] for s in spoken] == [msg], spoken
        await press(y, first)
        assert len(spoken) == 2
        await update("binary_sensor.two", "off")
        await until(lambda: other not in a.cards)
        assert first in a.cards and first in b.cards
        await press(x, other)
        assert len(spoken) == 2
        print("PASS same camera, overlapping TVs, independent clearing, one speech per fresh offered press and legacy fallback")
        before = len(cards())
        await pulse(offset=-59)
        await pulse(kind="motion")
        await pulse(restored=True)
        await update("event.door", "unavailable")
        await update("event.door", "unknown")
        assert len(cards()) == before
        await pulse()
        event = latest()
        assert len(cards()) == before + 1 and len(event["buttons"]) == 6
        assert event["style"]["duration"] == 30 and event["video"]["preview"]["timestamp"] == stamp
        assert event["video"]["crop"] == {"x": 60, "y": 50, "zoom": 125}
        assert event["buttons"][2]["label"] == "Leave it" and msg not in str(event)
        assert "camera_controls" not in event and "fixture" not in str(event["buttons"])
        assert not a.seen("POST", "buttons/confirm")
        await press(x, event["id"], "reply_1", receipt="h_" + "a" * 32)
        assert a.seen("POST", "buttons/confirm") == [{"receipt": "h_" + "a" * 32}]
        assert not b.seen("POST", "buttons/confirm")
        assert spoken[-1]["message"] == msg and len(spoken) == 3
        assert calls == ["speak", "speak", "record", "speak"], calls
        assert posted.pop() == {"source": x.device_id, "camera": "camera.front", "button": "reply_1"}
        print("PASS one button can run HA actions, then speak the separate full message exactly once")
        for slot in (2, 3, 4):
            await press(x, event["id"], f"reply_{slot}")
            assert posted[-1] == {"source": x.device_id, "camera": "camera.front", "button": f"reply_{slot}"}
        assert len(posted) == 3 and len(spoken) == 3
        await update("camera.still", "idle", {"timestamp": stamp - 180})
        await pulse()
        assert latest()["id"] == event["id"] and len(cards()) == before + 2
        assert "preview" not in latest()["video"]
        print("PASS native repeated rings, stale and restored states, fresh still, crop, action selectors and separate speech")
        await update("camera.still", "idle", {"timestamp": stamp})
        await pulse(ent="event.wall")
        wall = a.seen("POST", "monitors")[-1]
        assert wall["streams"][0]["preview"]["timestamp"] == stamp and "preview" not in wall["streams"][1]
        assert wall["streams"][1]["crop"] == {"x": 80, "zoom": 120}
        assert len(wall["buttons"]) == 4 and wall["mode"] == "wall"
        await press(x, wall["id"], "feed_2", stream_index=0, mode="wall", receipt="h_" + "b" * 32)
        assert a.seen("POST", "buttons/confirm")[-1] == {"receipt": "h_" + "b" * 32}
        assert posted[-1]["camera"] == "camera.back" and len(posted) == 4
        await update("binary_sensor.browse", "on")
        browse = a.seen("POST", "monitors")[-1]
        assert browse["mode"] == "single" and browse["streams"][1]["buttons"][2]["label"] == "Garden"
        await press(x, browse["id"], "feed_1", stream_index=1, mode="single")
        assert len(posted) == 4
        await press(x, browse["id"], "feed_1", stream_index=0, mode="single")
        assert posted[-1]["camera"] == "camera.front" and len(posted) == 5
        print("PASS wall and individual camera controls validate camera, selected feed, snapshot and origin")
        before = len(cards())
        for gesture in ("long_press_start", "long_press_end"):
            a.emit("remote.key", key="front", gesture=gesture)
            await until(lambda: hass.states.get("event.east_front").attributes.get("event_type") == gesture)
            await hass.async_block_till_done()
        assert len(cards()) == before
        a.emit("remote.key", key="front", gesture="single_press")
        await until(lambda: len(cards()) == before + 1)
        await hass.async_block_till_done()
        manual = latest()
        assert manual["id"].startswith("bp_key_") and manual["buttons"][2]["id"] == "reply_2"
        await press(x, manual["id"], "reply_2")
        assert len(posted) == 6
        a.emit("remote.key", key="front", gesture="single_press")
        await until(lambda: manual["id"] not in a.cards)
        assert event["id"] in a.cards and first in a.cards and first in b.cards and len(cards(b)) == 1
        print("PASS learned-key camera toggle targets one TV, skips other gestures, retains true alerts and sparse actions")
        controls = [{"id": f"choice_{i}", "label": str(i)} for i in range(4)]
        for extra in ({"camera_controls": controls}, {"buttons": controls},
                      {"video": {"camera": "camera.front", "crop": {"x": 40}}}):
            result = await action(hass, "show_card", **{"id": "mixed", "video": {"camera": "camera.front"}, **extra})
            assert result[x.device_id]["ok"] and not result[y.device_id]["ok"] and "0.7.8" in result[y.device_id]["error"]
        assert len(cards(b)) == 1
        for crop in ({"z": 10}, {"x": False}, {"zoom": 90}, {"y": 101}, {"zoom": 125.5}):
            result = await action(hass, "show_card", device_id=x.device_id, video={"camera": "camera.front", "crop": crop})
            assert not result[x.device_id]["ok"]
        print("PASS mixed-capability receivers report unsupported buttons and crop per TV before dispatch")
        prior = len(posted)
        await hass.services.async_call("automation", "turn_off", {"entity_id": "automation.bell"}, blocking=True)
        await hass.services.async_call("automation", "turn_on", {"entity_id": "automation.bell"}, blocking=True)
        await press(x, event["id"], "reply_2")
        assert len(posted) == prior
        await pulse()
        await press(x, event["id"], "reply_2")
        assert len(posted) == prior + 1
        print("PASS an earlier card cannot invoke a re-enabled automation until its next offer")

        # A later ring or clear must run even if the first action has not finished yet.
        for wall in (False, True):
            started.clear()
            release.clear()
            entity = "binary_sensor.busy_wall" if wall else "binary_sensor.busy_camera"
            endpoint = "monitors" if wall else "cards"
            await update(entity, "on")
            key = a.seen("POST", endpoint)[-1]["id"]
            count = len(a.seen("POST", endpoint))
            replies_before = len(completed)
            fresh = {"type": "card.button", "id": key, "seq": time.monotonic_ns(),
                     "time": int(time.time() * 1000) + 10000, "mode": "wall" if wall else "single",
                     "button": "feed_1" if wall else "reply_1"}
            try:
                await x.process_event(fresh)
                await asyncio.wait_for(started.wait(), 2)
                await x.process_event(fresh)
                hass.states.async_set(entity, "off")
                if not wall:
                    await until(lambda: key not in a.cards, 1)
                hass.states.async_set(entity, "on")
                await until(lambda: len(a.seen("POST", endpoint)) > count, 1)
                assert len(completed) == replies_before
            finally:
                release.set()
                await hass.async_block_till_done()
            assert len(completed) == replies_before + 1
        print("PASS fast TV and slow replies on both blueprints, immediate clear and new ring, no replay or cancellation")

        params = {"device_id": x.device_id, "id": "fast_toggle", "camera_toggle": True,
                  "camera_controls": [], "video": {"camera": "camera.front"}}
        await asyncio.gather(*(action(hass, "show_card", **params) for _ in range(2)))
        assert "fast_toggle" not in a.cards
        assert sum(row["id"] == "fast_toggle" for row in cards()) == 1
        print("PASS simultaneous remote toggles open and close once on the selected TV")

        # Run the actual dashboard actions, including the TV selector, against both paired TVs.
        from homeassistant.helpers import device_registry as dr
        from homeassistant.exceptions import HomeAssistantError
        names = [dr.async_get(hass).async_get(box.device_id).name for box in (x, y)]
        dashboard = yaml.safe_load((Path(__file__).parents[2] / "examples/camera-dashboard.yaml").read_text())
        taps = [row["tap_action"] for row in dashboard["cards"][1]["cards"]]
        async def tap(index, **args):
            tap_action = taps[index]
            service = tap_action["perform_action"].split(".")[1]
            await hass.services.async_call("script", service, {**tap_action.get("data", {}), **args}, blocking=True)
            await hass.async_block_till_done()
        await update("input_select.herald_tv", names[0])
        await update("input_text.herald_message", "The laundry is ready")
        other_count = len(cards(b))
        await tap(0)
        note = latest()
        assert note["message"] == "The laundry is ready" and note["look"] == "glass", note
        await tap(2)
        camera = latest()
        assert camera["video"]["muted"] and camera["video"]["crop"] == {"zoom": 140}
        assert camera["style"]["duration"] == 28 and camera["style"]["sound"] == "chime"
        assert len(camera["buttons"]) == 2 and camera["id"] != note["id"]
        await tap(3)
        test_card = latest()
        assert test_card["id"] == camera["id"] and test_card["style"]["duration"] == 12
        assert test_card["style"]["sound"] == "none" and test_card["style"]["audio_focus"] == "none"
        assert test_card["announce"] is False and test_card["video"]["muted"] is True
        await tap(4)
        assert camera["id"] not in a.cards and note["id"] in a.cards and first in a.cards
        await tap(1)
        assert note["id"] not in a.cards and first in a.cards and len(cards(b)) == other_count
        await tap(0, message="Custom send", tv=y.device_id)
        assert latest(b)["message"] == "Custom send" and latest(b)["id"] == note["id"]
        await update("input_select.herald_tv", names[1])
        await tap(1)
        assert note["id"] not in b.cards and first in b.cards
        await update("input_select.herald_tv", names[0])
        count_b = len(cards(b))
        await tap(0, selected=[y.device_id], profile_id="fake_card", command="test",
                  camera="camera.front", message="Scoped message")
        assert len(cards(b)) == count_b and latest()["id"] == note["id"], latest()
        assert "video" not in latest() and latest()["message"] == "Scoped message"
        before = (len(cards()), len(cards(b)))
        await update("input_select.herald_tv", "Missing TV")
        for args in ({}, {"tv": "not_registered"}, {"operation": "invalid", "tv": x.device_id}):
            try:
                await tap(0, **args)
            except (HomeAssistantError, ValueError):
                pass
        assert before == (len(cards()), len(cards(b)))
        print("PASS native dashboard actions, local profile selection, timed silent test, scoped clears and no broadcast")

        # Verify webos_playback service schema, translations, and mixed-TV (Android + webOS) fan-out behavior.
        from homeassistant.helpers.selector import selector as validate_selector
        from homeassistant.helpers.service import _SERVICES_SCHEMA
        import voluptuous as vol

        repo_ha = Path(__file__).parents[2] / "custom_components/herald"
        svc_yaml = yaml.safe_load((repo_ha / "services.yaml").read_text(encoding="utf-8"))
        _SERVICES_SCHEMA(svc_yaml)
        svc_strings = json.loads((repo_ha / "strings.json").read_text(encoding="utf-8"))
        registered = hass.services.async_services_for_domain("herald")
        for svc_name, section_name in (("show_card", "media_content"), ("show_monitor", "playback")):
            wp_field = svc_yaml[svc_name]["fields"][section_name]["fields"]["webos_playback"]
            validate_selector(wp_field["selector"])
            opts_vals = [opt["value"] for opt in wp_field["selector"]["select"]["options"]]
            assert opts_vals == ["auto", "protect", "quality"], (svc_name, opts_vals)
            schema_keys = {str(k) for k in registered[svc_name].schema.schema}
            assert "webos_playback" in schema_keys, svc_name
            try:
                registered[svc_name].schema({"webos_playback": "invalid_mode"})
                raise AssertionError(f"{svc_name} accepted invalid webos_playback")
            except vol.Invalid:
                pass
        assert "webos_playback" in svc_strings["services"]["show_card"]["fields"]
        assert "webos_playback" in svc_strings["options"]["step"]
        assert "webos_only" in svc_strings["options"]["error"]

        # Turn b (y) into a webOS TV while a (x) remains Android remote_shortcut for mixed-TV fan-out tests.
        b.flags["edition"] = "webos"
        b.flags["video_transports"] = [
            "direct", "webrtc", "whep", "push", "mjpeg", "snapshot", "fallback",
        ]
        await y.async_refresh()
        with patch("homeassistant.components.camera.async_get_stream_source", return_value="rtsp://fixture.test/mixed"):
            # Mixed show_card with webos_playback=protect: Android keeps RTSP video, webOS uses decoder-free push.
            mixed_card = await action(
                hass,
                "show_card",
                device_id=[x.device_id, y.device_id],
                id="mixed-wp-protect",
                webos_playback="protect",
                video={"camera": "camera.front"},
            )
            assert mixed_card[x.device_id]["ok"] is True and mixed_card[y.device_id]["ok"] is True, mixed_card
            android_card = a.seen("POST", "cards")[-1]
            webos_card = b.seen("POST", "cards")[-1]
            assert "webos_playback" not in android_card and "webos_playback" not in webos_card
            assert android_card["video"]["url"] == "rtsp://fixture.test/mixed", android_card["video"]
            assert "push" in webos_card["video"] and "url" not in webos_card["video"], webos_card["video"]

            # Mixed show_card with explicit stream + webos_playback=protect: Android succeeds, webOS rejects video.
            mixed_rej = await action(
                hass,
                "show_card",
                device_id=[x.device_id, y.device_id],
                id="mixed-wp-explicit",
                webos_playback="protect",
                video={"camera": "camera.front", "transport": "stream"},
            )
            assert mixed_rej[x.device_id]["ok"] is True and mixed_rej[y.device_id]["ok"] is False, mixed_rej
            assert "Protect current playback" in mixed_rej[y.device_id]["error"], mixed_rej

            # Saved Protect on webOS overridden per-action with quality: both get RTSP, webOS gets push backup.
            hass.config_entries.async_update_entry(
                y.entry, options={**(y.entry.options or {}), "webos_playback": "protect"}
            )
            mixed_qual = await action(
                hass,
                "show_card",
                device_id=[x.device_id, y.device_id],
                id="mixed-wp-quality",
                webos_playback="quality",
                video={"camera": "camera.front"},
            )
            assert mixed_qual[x.device_id]["ok"] is True and mixed_qual[y.device_id]["ok"] is True, mixed_qual
            assert b.seen("POST", "cards")[-1]["video"]["url"] == "rtsp://fixture.test/mixed"
            assert "push" in b.seen("POST", "cards")[-1]["video"]["fallback"]

            # Mixed show_monitor with saved Protect on webOS: Android gets RTSP, push-capable webOS gets push.
            mixed_mon = await action(
                hass,
                "show_monitor",
                device_id=[x.device_id, y.device_id],
                id="mixed-mon-protect",
                streams=["camera.front"],
            )
            assert mixed_mon[x.device_id]["ok"] is True and mixed_mon[y.device_id]["ok"] is True, mixed_mon
            android_mon = a.seen("POST", "monitors")[-1]
            webos_mon = b.seen("POST", "monitors")[-1]
            assert "webos_playback" not in android_mon and "webos_playback" not in webos_mon
            assert android_mon["streams"][0]["url"] == "rtsp://fixture.test/mixed", android_mon
            assert "push" in webos_mon["streams"][0] and "url" not in webos_mon["streams"][0], webos_mon

            # Older webOS receiver without push on mixed show_monitor in Protect: Android succeeds, webOS fails cleanly.
            b.flags["video_transports"] = ["direct", "webrtc", "whep", "mjpeg", "snapshot", "fallback"]
            await y.async_refresh()
            mixed_mon_old = await action(
                hass,
                "show_monitor",
                device_id=[x.device_id, y.device_id],
                id="mixed-mon-old-webos",
                streams=["camera.front"],
            )
            assert mixed_mon_old[x.device_id]["ok"] is True and mixed_mon_old[y.device_id]["ok"] is False, mixed_mon_old
            assert "push" in mixed_mon_old[y.device_id]["error"].lower(), mixed_mon_old
        print("PASS webos_playback service schemas and mixed Android + webOS show_card/show_monitor dispatch")

        # Verify webOS wall push-pump capacity guards (MAX_ACTIVE_PUMPS=2 and MAX_PUMP_SECONDS=120s intact).
        from homeassistant.exceptions import ServiceValidationError
        from custom_components.herald import const as herald_const, push_stream, services as herald_services, webos_playback, webrtc

        assert push_stream.MAX_ACTIVE_PUMPS == 2 and push_stream.MAX_PUMP_SECONDS == 120.0
        for ent in ("camera.side", "camera.yard", "camera.garage"):
            hass.states.async_set(ent, "idle")
        three_cams = ["camera.front", "camera.back", "camera.side"]
        b.flags.update(
            video_transports=["direct", "webrtc", "whep", "push", "mjpeg", "snapshot", "fallback"],
            stream_push_v1=True,
        )
        await y.async_refresh()
        hass.config_entries.async_update_entry(
            y.entry, options={**(y.entry.options or {}), "webos_playback": "protect", "webos_adaptive_recovery": False}
        )
        push_stream.close_all(y)
        y.push_streams_closed = False

        with patch("homeassistant.components.camera.async_get_stream_source", return_value="rtsp://fixture.test/wall"):
            # Direct prepare_monitor and show_monitor reject a 3-camera Protect wall before binding or sending,
            # while leaving good siblings intact (and aborting both on first_reply=True).
            try:
                await herald_services.prepare_monitor(
                    hass, three_cams, None, webrtc.schemes_of([y]), webrtc.transports_of([y]),
                    box=y, webos_playback_override="protect", mode="wall",
                )
            except ServiceValidationError as exc:
                msg = str(exc)
                assert "Wall page 1" in msg and "max: 2" in msg and "MJPEG/snapshot" in msg, msg
                assert "camera.front" not in msg and "rtsp://" not in msg, msg
            else:
                raise AssertionError("3-camera Protect wall should be rejected")

            webos_before, android_before = len(b.seen("POST", "monitors")), len(a.seen("POST", "monitors"))
            wall_three = await action(
                hass, "show_monitor", device_id=[x.device_id, y.device_id],
                id="wall-protect-3", mode="wall", streams=three_cams,
            )
            assert wall_three[x.device_id]["ok"] is True and wall_three[y.device_id]["ok"] is False, wall_three
            assert "Wall page 1" in wall_three[y.device_id]["error"] and "max: 2" in wall_three[y.device_id]["error"]
            assert len(a.seen("POST", "monitors")) == android_before + 1 and len(b.seen("POST", "monitors")) == webos_before
            assert not push_stream.ensure(y)

            try:
                await action(
                    hass, "show_monitor", device_id=[x.device_id, y.device_id],
                    id="wall-protect-3-first", mode="wall", first_reply=True, streams=three_cams,
                )
            except ServiceValidationError as exc:
                assert "Wall page 1" in str(exc) and "max: 2" in str(exc), str(exc)
            else:
                raise AssertionError("first_reply should fail before sending")
            assert len(a.seen("POST", "monitors")) == android_before + 1 and len(b.seen("POST", "monitors")) == webos_before

            # An LG TV that Home Assistant lists as unavailable gets streams of its own when it answers.
            for cams, fits in ((three_cams, False), (three_cams[:2], True)):
                a.calls.clear()
                b.calls.clear()
                with away(y) as gate:
                    job = hass.async_create_task(action(
                        hass, "show_monitor", device_id=[x.device_id, y.device_id],
                        id="wall-late", mode="wall", streams=cams,
                    ))
                    await until(lambda: a.seen("POST", "monitors"))
                    assert gate.pending and not job.done()
                    gate.back = True
                    gate.open.set()
                    late = await job
                assert late[x.device_id]["ok"] is True and late[y.device_id]["ok"] is fits, late
                assert all("push" not in s for s in a.seen("POST", "monitors")[0]["streams"])
                if fits:
                    assert all("push" in s for s in b.seen("POST", "monitors")[0]["streams"])
                else:
                    assert "Wall page 1" in late[y.device_id]["error"] and not b.seen("POST", "monitors")
            push_stream.close_all(y)

            # 2-camera wall (default max=4), paged max=2 wall, single, rotate, and mixed sources fit within 2 pumps.
            wall_two = await action(
                hass, "show_monitor", device_id=y.device_id,
                id="wall-protect-2", mode="wall", streams=three_cams[:2],
            )
            assert wall_two[y.device_id]["ok"] is True, wall_two
            wall_paged = await action(
                hass, "show_monitor", device_id=y.device_id,
                id="wall-protect-paged", mode="wall", max=2, streams=three_cams,
            )
            assert wall_paged[y.device_id]["ok"] is True, wall_paged
            paged_tokens = [s["push"]["token"] for s in b.seen("POST", "monitors")[-1]["streams"]]

            pump_gate = asyncio.Event()
            async def waiting_pump(box_arg, token, entry, attempt, run):
                try:
                    await pump_gate.wait()
                finally:
                    push_stream._mark_closed(box_arg, run)

            try:
                with patch.object(push_stream, "_pump_stream", side_effect=waiting_pump):
                    push_stream.start_opened(y, {"token": paged_tokens[0], "attempt": 1})
                    push_stream.start_opened(y, {"token": paged_tokens[1], "attempt": 1})
                    await asyncio.sleep(0)
                    assert {t for t, _ in push_stream._active_entries(y.push_streams)} == set(paged_tokens[:2])
                    for tok in paged_tokens[:2]:
                        push_stream.handle_closed(y, {"token": tok, "attempt": 1})
                    push_stream.start_opened(y, {"token": paged_tokens[2], "attempt": 1})
                    await asyncio.sleep(0)
                    assert {t for t, _ in push_stream._active_entries(y.push_streams)} == {paged_tokens[2]}
            finally:
                pump_gate.set()
                push_stream.close_all(y)
                await asyncio.sleep(0)

            for mon_mode in ("single", "rotate"):
                res_m = await action(
                    hass, "show_monitor", device_id=y.device_id,
                    id=f"protect-{mon_mode}-3", mode=mon_mode, streams=three_cams,
                )
                assert res_m[y.device_id]["ok"] is True and all("push" in s for s in b.seen("POST", "monitors")[-1]["streams"])

            mixed_ok = await action(
                hass, "show_monitor", device_id=y.device_id, id="wall-protect-mixed", mode="wall", max=4,
                streams=["camera.front", {"mjpeg": "http://192.0.2.10/mjpeg"}, "camera.back", {"snapshot": "http://192.0.2.11/snap.jpg"}],
            )
            assert mixed_ok[y.device_id]["ok"] is True, mixed_ok
            page2_fail = await action(
                hass, "show_monitor", device_id=y.device_id, id="wall-protect-page2", mode="wall", max=4,
                streams=["camera.front", {"mjpeg": "http://192.0.2.10/mjpeg"}, {"snapshot": "http://192.0.2.11/snap.jpg"},
                         "camera.back", "camera.side", "camera.yard", "camera.garage"],
            )
            assert page2_fail[y.device_id]["ok"] is False and "Wall page 2" in page2_fail[y.device_id]["error"], page2_fail

            # Per-stream quality override, per-action quality override, and legacy all-explicit push succeed;
            # mixing explicit push with automatic Protect over capacity rejects.
            per_stream_ok = await action(
                hass, "show_monitor", device_id=y.device_id, id="wall-per-stream-qual", mode="wall",
                streams=["camera.front", "camera.back", {"camera": "camera.side", "webos_playback": "quality"}],
            )
            assert per_stream_ok[y.device_id]["ok"] is True and "url" in b.seen("POST", "monitors")[-1]["streams"][2]
            qual_wall = await action(
                hass, "show_monitor", device_id=y.device_id, id="wall-qual-3", mode="wall",
                webos_playback="quality", streams=three_cams,
            )
            assert qual_wall[y.device_id]["ok"] is True and all("url" in s for s in b.seen("POST", "monitors")[-1]["streams"])
            explicit_all = await action(
                hass, "show_monitor", device_id=y.device_id, id="wall-explicit-3", mode="wall",
                streams=[{"camera": ent, "transport": "push"} for ent in three_cams],
            )
            assert explicit_all[y.device_id]["ok"] is True and all("push" in s for s in b.seen("POST", "monitors")[-1]["streams"])
            explicit_plus_auto = await action(
                hass, "show_monitor", device_id=y.device_id, id="wall-explicit-auto", mode="wall",
                streams=[{"camera": "camera.front", "transport": "push"}, {"camera": "camera.back", "transport": "push"}, "camera.side"],
            )
            assert explicit_plus_auto[y.device_id]["ok"] is False and "Wall page 1" in explicit_plus_auto[y.device_id]["error"]

            # Adaptive webOS wall: reject >2 adaptive push feeds pre-send (never silently fall back to video),
            # while 2 adaptive + 1 primary RTSP, max=2 paging, single, and rotate all succeed.
            hass.config_entries.async_update_entry(
                y.entry, options={**(y.entry.options or {}), "webos_playback": "auto", "webos_adaptive_recovery": True}
            )
            history = webos_playback.PlaybackHistory(clock=lambda: 1000.0)
            for ent in three_cams:
                for n in range(herald_const.WEBOS_ADAPTIVE_FAILURES):
                    cid = f"adapt-{ent}-{n}"
                    history.remember_attempt(cid, ent, primary_kind="direct", has_image_backup=True, now=1000.0)
                    history.on_card_media({"id": cid, "kind": "video", "state": "failed", "failure": "timeout"}, now=1000.0)
                    history.on_card_media({"id": cid, "kind": "video", "state": "playing", "fallback": "timeout"}, now=1000.0)
            y.webos_playback = history

            webos_before = len(b.seen("POST", "monitors"))
            adapt_wall_rej = await action(
                hass, "show_monitor", device_id=y.device_id, id="wall-adapt-3", mode="wall", streams=three_cams,
            )
            assert adapt_wall_rej[y.device_id]["ok"] is False and "Wall page 1" in adapt_wall_rej[y.device_id]["error"]
            assert len(b.seen("POST", "monitors")) == webos_before
            adapt_mixed = await action(
                hass, "show_monitor", device_id=y.device_id, id="wall-adapt-mixed", mode="wall",
                streams=["camera.front", "camera.back", "camera.yard"],
            )
            assert adapt_mixed[y.device_id]["ok"] is True
            am_streams = b.seen("POST", "monitors")[-1]["streams"]
            assert "push" in am_streams[0] and "push" in am_streams[1] and "url" in am_streams[2], am_streams
            adapt_paged = await action(
                hass, "show_monitor", device_id=y.device_id, id="wall-adapt-paged", mode="wall", max=2, streams=three_cams,
            )
            assert adapt_paged[y.device_id]["ok"] is True and all("push" in s for s in b.seen("POST", "monitors")[-1]["streams"])
            for mon_mode in ("single", "rotate"):
                adapt_other = await action(
                    hass, "show_monitor", device_id=y.device_id, id=f"adapt-{mon_mode}-3", mode=mon_mode, streams=three_cams,
                )
                assert adapt_other[y.device_id]["ok"] is True and all("push" in s for s in b.seen("POST", "monitors")[-1]["streams"])

        # Push-only auto cameras on a wall: non-webOS Android keeps legacy behavior, webOS rejects cleanly pre-send.
        saved_a_transports = a.flags.get("video_transports")
        a.flags["video_transports"] = ["direct", "webrtc", "whep", "push", "mjpeg", "snapshot", "fallback"]
        await x.async_refresh()
        try:
            with patch("homeassistant.components.camera.async_get_stream_source", return_value=None):
                push_only = await action(
                    hass, "show_monitor", device_id=[x.device_id, y.device_id],
                    id="wall-push-only", mode="wall", streams=three_cams,
                )
                assert push_only[x.device_id]["ok"] is True and push_only[y.device_id]["ok"] is False, push_only
                assert all("push" in s for s in a.seen("POST", "monitors")[-1]["streams"])
                assert "Wall page 1" in push_only[y.device_id]["error"] and "MJPEG/snapshot" in push_only[y.device_id]["error"]
        finally:
            if saved_a_transports is None:
                a.flags.pop("video_transports", None)
            else:
                a.flags["video_transports"] = saved_a_transports
            await x.async_refresh()
            push_stream.close_all(y)
            push_stream.close_all(x)
        print("PASS webOS wall push capacity guards (Protect, paging, mixed sources, single/rotate, adaptive, explicit and non-webOS)")

        # Verify shared per-receiver pump capacity across cards, monitors, tours, replacements,
        # simultaneous sends, hidden/rotating/fallback routes, multi-page handoff, and non-webOS.
        hass.config_entries.async_update_entry(
            y.entry, options={**(y.entry.options or {}), "webos_playback": "protect", "webos_adaptive_recovery": False}
        )
        push_stream.close_all(y)
        push_stream.close_all(x)
        y.push_streams_closed = x.push_streams_closed = False
        gate = asyncio.Event()

        async def _hold_pump(box_arg, token, entry, attempt, run):
            try:
                await gate.wait()
            finally:
                push_stream._mark_closed(box_arg, run)

        with (
            patch("homeassistant.components.camera.async_get_stream_source", return_value="rtsp://fixture.test/shared"),
            patch.object(push_stream, "_pump_stream", side_effect=_hold_pump),
        ):
            try:
                # 1. Two live pumps on a wall -> reject 3rd independent card, monitor (single/rotate/wall) and tour prepare_monitor.
                live_wall = await action(
                    hass, "show_monitor", device_id=y.device_id, id="shared-wall", mode="wall", max=2, streams=three_cams,
                )
                assert live_wall[y.device_id]["ok"] is True
                wall_toks = [s["push"]["token"] for s in b.seen("POST", "monitors")[-1]["streams"]]
                push_stream.start_opened(y, {"token": wall_toks[0], "attempt": 1})
                push_stream.start_opened(y, {"token": wall_toks[1], "attempt": 1})
                await asyncio.sleep(0)
                assert {t for t, _ in push_stream._active_entries(y.push_streams)} == set(wall_toks[:2])

                cards_before, mons_before = len(b.seen("POST", "cards")), len(b.seen("POST", "monitors"))
                card_rej = await action(
                    hass, "show_card", device_id=y.device_id, id="shared-card-3", video={"camera": "camera.yard"},
                )
                assert card_rej[y.device_id]["ok"] is False and "active push" in card_rej[y.device_id]["error"]
                assert "camera.yard" not in card_rej[y.device_id]["error"] and "rtsp://" not in card_rej[y.device_id]["error"]

                for m_mode in ("single", "rotate", "wall"):
                    mon_rej = await action(
                        hass, "show_monitor", device_id=y.device_id, id=f"shared-other-{m_mode}",
                        mode=m_mode, max=2, streams=["camera.yard", "camera.garage"],
                    )
                    assert mon_rej[y.device_id]["ok"] is False and "active push" in mon_rej[y.device_id]["error"], mon_rej
                try:
                    await herald_services.prepare_monitor(
                        hass, ["camera.yard", "camera.garage"], None,
                        webrtc.schemes_of([y]), webrtc.transports_of([y]),
                        box=y, mode="rotate", monitor_id="tour-other",
                    )
                except ServiceValidationError as exc:
                    assert "active push" in str(exc) and "limit 2" in str(exc), str(exc)
                else:
                    raise AssertionError("tour prepare_monitor should reject overcommit with 2 live siblings")
                assert len(b.seen("POST", "cards")) == cards_before and len(b.seen("POST", "monitors")) == mons_before
                assert {t for t, _ in push_stream._active_entries(y.push_streams)} == set(wall_toks[:2])

                # 2. Same-ID replacement at full capacity succeeds (both show_monitor and direct prepare_monitor).
                rep_streams = await herald_services.prepare_monitor(
                    hass, three_cams, None, webrtc.schemes_of([y]), webrtc.transports_of([y]),
                    box=y, mode="wall", wall_max=2, monitor_id="shared-wall",
                )
                assert len(rep_streams) == 3
                rep_wall = await action(
                    hass, "show_monitor", device_id=y.device_id, id="shared-wall", mode="wall", max=2, streams=three_cams[:2],
                )
                assert rep_wall[y.device_id]["ok"] is True, rep_wall

                # 3. Inactive fallback, hidden HUD monitor, direct mixed wall, and explicit push stay allowed at full capacity.
                qual_fb = await action(
                    hass, "show_card", device_id=y.device_id, id="shared-qual-fb",
                    webos_playback="quality", video={"camera": "camera.yard"},
                )
                assert qual_fb[y.device_id]["ok"] is True and "push" in b.seen("POST", "cards")[-1]["video"]["fallback"]
                hud_ok = await action(
                    hass, "show_monitor", device_id=y.device_id, id="shared-hud",
                    visibility="hud", mode="wall", max=2, streams=three_cams,
                )
                assert hud_ok[y.device_id]["ok"] is True, hud_ok
                hud_bad = await action(
                    hass, "show_monitor", device_id=y.device_id, id="shared-hud-bad",
                    visibility="hud", mode="wall", max=4, streams=three_cams,
                )
                assert hud_bad[y.device_id]["ok"] is False and "Wall page 1" in hud_bad[y.device_id]["error"]
                direct_ok = await action(
                    hass, "show_monitor", device_id=y.device_id, id="shared-direct",
                    mode="wall", max=2, streams=[{"mjpeg": "http://192.0.2.10/mjpeg"}, {"snapshot": "http://192.0.2.11/snap.jpg"}],
                )
                assert direct_ok[y.device_id]["ok"] is True
                exp_ok = await action(
                    hass, "show_card", device_id=y.device_id, id="shared-explicit",
                    video={"camera": "camera.yard", "transport": "push"},
                )
                assert exp_ok[y.device_id]["ok"] is True
                exp_tok = b.seen("POST", "cards")[-1]["video"]["push"]["token"]

                # 4. Multi-page overlapping open/close: Page 2 open before Page 1 close waits without displacing healthy siblings.
                push_stream.start_opened(y, {"token": wall_toks[2], "attempt": 1})
                push_stream.start_opened(y, {"token": exp_tok, "attempt": 1})
                await asyncio.sleep(0)
                assert {t for t, _ in push_stream._active_entries(y.push_streams)} == set(wall_toks[:2])
                push_stream.handle_closed(y, {"token": wall_toks[0], "attempt": 1})
                await asyncio.sleep(0)
                assert {t for t, _ in push_stream._active_entries(y.push_streams)} == {wall_toks[1], wall_toks[2]}
                push_stream.handle_closed(y, {"token": wall_toks[1], "attempt": 1})
                await asyncio.sleep(0)
                assert {t for t, _ in push_stream._active_entries(y.push_streams)} == {wall_toks[2], exp_tok}

                # 5. With 1 live pump: 2-push wall rejects with max: 1 advice; rotate and 1-push/page mixed wall succeed.
                push_stream.handle_closed(y, {"token": exp_tok, "attempt": 1})
                await asyncio.sleep(0)
                assert {t for t, _ in push_stream._active_entries(y.push_streams)} == {wall_toks[2]}
                wall_one_left = await action(
                    hass, "show_monitor", device_id=y.device_id, id="shared-need-2",
                    mode="wall", max=2, streams=["camera.front", "camera.back"],
                )
                assert wall_one_left[y.device_id]["ok"] is False and "max: 1" in wall_one_left[y.device_id]["error"]
                rot_ok = await action(
                    hass, "show_monitor", device_id=y.device_id, id="shared-rot-ok", mode="rotate", streams=three_cams,
                )
                assert rot_ok[y.device_id]["ok"] is True
                mixed_pages_ok = await action(
                    hass, "show_monitor", device_id=y.device_id, id="shared-mixed-pages", mode="wall", max=2,
                    streams=["camera.front", {"mjpeg": "http://192.0.2.10/mjpeg"}, "camera.back", {"snapshot": "http://192.0.2.11/snap.jpg"}],
                )
                assert mixed_pages_ok[y.device_id]["ok"] is True

                # 6. Two live cards: same-ID card replacement succeeds; independent/anonymous cards fail.
                push_stream.close_all(y)
                c1 = await action(hass, "show_card", device_id=y.device_id, id="card-a", video={"camera": "camera.front"})
                c2 = await action(hass, "show_card", device_id=y.device_id, id="card-b", video={"camera": "camera.back"})
                assert c1[y.device_id]["ok"] and c2[y.device_id]["ok"]
                c1_tok, c2_tok = [row["video"]["push"]["token"] for row in b.seen("POST", "cards")[-2:]]
                push_stream.start_opened(y, {"token": c1_tok, "attempt": 1})
                push_stream.start_opened(y, {"token": c2_tok, "attempt": 1})
                await asyncio.sleep(0)
                rep_card = await action(hass, "show_card", device_id=y.device_id, id="card-a", video={"camera": "camera.side"})
                assert rep_card[y.device_id]["ok"] is True, rep_card
                anon_rej = await action(hass, "show_card", device_id=y.device_id, video={"camera": "camera.yard"})
                assert anon_rej[y.device_id]["ok"] is False and "active push" in anon_rej[y.device_id]["error"]

                # 7. Simultaneous sends: 3 concurrent Protect cards admit at most 2 and reject the 3rd cleanly.
                push_stream.close_all(y)
                b.delays[("POST", "cards")] = 0.05
                try:
                    sim_res = await asyncio.gather(
                        action(hass, "show_card", device_id=y.device_id, id="sim-1", video={"camera": "camera.front"}),
                        action(hass, "show_card", device_id=y.device_id, id="sim-2", video={"camera": "camera.back"}),
                        action(hass, "show_card", device_id=y.device_id, id="sim-3", video={"camera": "camera.side"}),
                    )
                finally:
                    b.delays.pop(("POST", "cards"), None)
                oks = [r[y.device_id]["ok"] for r in sim_res]
                assert oks.count(True) == 2 and oks.count(False) == 1, sim_res
                assert push_stream.used_slots(y) == 0

                # Concurrent 2-feed wall + 1-feed card cannot overcommit.
                push_stream.close_all(y)
                b.delays[("POST", "monitors")] = 0.05
                b.delays[("POST", "cards")] = 0.05
                try:
                    sim_mix = await asyncio.gather(
                        action(hass, "show_monitor", device_id=y.device_id, id="sim-wall", mode="wall", max=2, streams=three_cams[:2]),
                        action(hass, "show_card", device_id=y.device_id, id="sim-card", video={"camera": "camera.side"}),
                    )
                finally:
                    b.delays.pop(("POST", "monitors"), None)
                    b.delays.pop(("POST", "cards"), None)
                assert [r[y.device_id]["ok"] for r in sim_mix].count(True) == 1, sim_mix
                assert push_stream.used_slots(y) == 0

                # 8. Non-webOS receiver keeps legacy behavior even with 2 live pumps.
                saved_a_tr = a.flags.get("video_transports")
                a.flags["video_transports"] = ["direct", "webrtc", "whep", "push", "mjpeg", "snapshot", "fallback"]
                await x.async_refresh()
                try:
                    with patch("homeassistant.components.camera.async_get_stream_source", return_value=None):
                        t_a1 = push_stream.bind(x, {"push": {"camera": "camera.front"}}, owner="and-1")["push"]["token"]
                        t_a2 = push_stream.bind(x, {"push": {"camera": "camera.back"}}, owner="and-2")["push"]["token"]
                        push_stream.start_opened(x, {"token": t_a1, "attempt": 1})
                        push_stream.start_opened(x, {"token": t_a2, "attempt": 1})
                        await asyncio.sleep(0)
                        and_card = await action(hass, "show_card", device_id=x.device_id, id="and-3", video={"camera": "camera.side"})
                        assert and_card[x.device_id]["ok"] is True, and_card
                finally:
                    if saved_a_tr is None:
                        a.flags.pop("video_transports", None)
                    else:
                        a.flags["video_transports"] = saved_a_tr
                    await x.async_refresh()
            finally:
                gate.set()
                push_stream.close_all(y)
                push_stream.close_all(x)
                await asyncio.sleep(0)
        print("PASS shared per-receiver pump capacity (live siblings, replacements, simultaneous sends, hidden/mixed/fallback, multi-page, non-webOS)")


run(exercise)
