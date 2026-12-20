"""Offline camera blueprint tests against two paired receivers and HA's actual automation engine."""
import asyncio
from datetime import UTC, datetime, timedelta
from pathlib import Path
import shutil
import time
from unittest.mock import patch

import yaml

from fake_herald import action, pair, run, until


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


run(exercise)
