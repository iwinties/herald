"""Import real Studio recipe exports and exercise the automations on a private two-TV network."""
from datetime import UTC, datetime, timedelta
import json
from pathlib import Path
import sys
import time
from unittest.mock import patch

import yaml
from homeassistant.components.automation.config import async_validate_config_item
from homeassistant.helpers import entity_registry as er

from fake_herald import action, pair, run, until


samples = json.load(sys.stdin)


async def exercise(hass, a, b, root):
    x = (await pair(hass, a)).runtime_data
    y = (await pair(hass, b)).runtime_data
    peer = next(item.entity_id for item in er.async_entries_for_config_entry(
        er.async_get(hass), y.entry.entry_id) if item.domain == "notify")
    tv = next(item.entity_id for item in er.async_entries_for_config_entry(
        er.async_get(hass), x.entry.entry_id) if item.domain == "notify")

    def load(text):
        return yaml.safe_load(text.replace("notify.living_room_tv", tv).replace("notify.kitchen_tv", peer))

    for text in samples.pop("validate"):
        assert await async_validate_config_item(hass, "automation", load(text)), text
    inputs = {k: {label: load(code) for label, code in sample.items()} for k, sample in samples.items()}
    motion = inputs["motion"]
    assert [v["tap_action"]["perform_action"] for v in motion["Dashboard"]["cards"]] == [
        "herald.show_monitor", "herald.focus_monitor", "herald.clear_card"]
    assert all(v["tap_action"]["data"]["id"] == "front_watch" and
               v["tap_action"]["data"]["entity_id"] == tv for v in motion["Dashboard"]["cards"])
    automations = [{"id": f"studio_{kind}_{i}", **value} for kind, entries in inputs.items()
                   for i, value in enumerate(entries.values()) if "triggers" in value]
    assert len(automations) == 9
    print("PASS HA accepts all remote event maps, chip finishes and positions, motion modes and limits")

    for state in ("doorbell", "bell", "garage_open", "shed", "porch_motion", "driveway_motion", "left", "right"):
        hass.states.async_set(f"binary_sensor.{state}", "off")
    for camera in ("front_door", "driveway"):
        hass.states.async_set(f"camera.{camera}", "idle")
    hass.states.async_set("event.tv_red", "unknown")
    path = Path(hass.config.config_dir) / "configuration.yaml"
    config = (yaml.safe_load(path.read_text()) if path.exists() else {}) or {}
    config["automation"] = automations
    path.write_text(yaml.safe_dump(config))
    await hass.services.async_call("automation", "reload", blocking=True)
    await hass.async_block_till_done()
    assert len(hass.states.async_all("automation")) == len(automations)
    scene, notices = [], []

    async def capture_scene(call):
        scene.append(call.data["entity_id"])

    async def capture_notice(call):
        notices.append(call.data["message"])

    hass.services.async_register("scene", "turn_on", capture_scene)
    hass.services.async_register("persistent_notification", "create", capture_notice)

    async def press(event_type, age=0, when=None, **attributes):
        stamp = when or (datetime.now(UTC) - timedelta(seconds=age)).isoformat()
        hass.states.async_set("event.tv_red", stamp, {"event_type": event_type, **attributes})
        await hass.async_block_till_done()
        return stamp

    async def state(sensor, value, age=0):
        hass.states.async_set("binary_sensor." + sensor, value, timestamp=time.time() - age)
        await hass.async_block_till_done()

    async def invoke(name):
        step = motion[name]
        replies = await action(hass, step["action"].split(".")[1], **step["data"])
        assert list(replies) == [x.device_id] and replies[x.device_id]["ok"], replies

    with patch("homeassistant.components.camera.async_get_stream_source", return_value="rtsp://fixture.test/live"):
        await press("long_press_start", age=65)
        await press("long_press_start", age=-5)
        await press("long_press_start", restored=True)
        await press("long_press_start", when="unavailable")
        await press("long_press_start")
        await press("multi_press", multi_press_count=3)
        await press("single_press")
        assert not notices and not scene and "remote_porch" not in a.cards
        stamp = await press("long_press_start")
        assert notices == ["Hold received."] and "remote_porch" in a.cards, (a.cards, notices)
        card = a.seen("POST", "cards")[-1]
        assert card["video"]["muted"] and card["style"]["duration"] == 30, card
        await press("long_press_start", when=stamp, other=True)
        await press("long_press_end")
        assert len(notices) == 1 and "remote_porch" in a.cards
        await press("long_press_start")
        assert "remote_porch" not in a.cards and len(notices) == 2
        await press("multi_press", multi_press_count=2)
        assert len(scene) == 1 and "scene.movie_night" in scene[0] and notices[-1] == "Double press received."
        print("PASS hold, toggle, valid double, stale/duplicate/unavailable/restored and local-only gestures")

        await state("garage_open", "on")
        chip = a.chips["garage_reminder"]
        assert chip["text"] == "Garage open" and chip["style"]["icon_color"].lower() == "#8bd6f6"
        assert 161 < chip["expires_at"] - time.time() <= 165
        for absent in ("off", "unknown", "unavailable"):
            await state("garage_open", absent)
            assert not a.chips
            await state("garage_open", "on", 305)
            chip = a.chips["garage_reminder"]
            assert chip["text"] == "Garage still open" and chip["style"]["icon_color"].lower() == "#ffb454"
        await state("garage_open", "off")
        await state("shed", "on", 57)
        assert a.chips["ON"]["text"] == "001"
        await state("shed", "off")
        await state("shed", "on", 62)
        assert a.chips["ON"]["text"] == "It's open: #1, \"check\" \\ test"
        assert a.chips["ON"]["style"]["surface"] == "sweep"
        a.chips.clear()
        hass.bus.async_fire("automation_reloaded")
        await hass.async_block_till_done()
        assert list(a.chips) == ["ON"]
        await state("shed", "off")
        print("PASS threshold, TTL, active reload, literal YAML data and sensor loss")

        await invoke("Show")
        assert [s["name"] for s in a.seen("POST", "monitors")[-1]["streams"]] == ["Camera 1", "Camera 2"]
        assert "front_watch" in a.cards
        await state("porch_motion", "on")
        await state("driveway_motion", "on")
        selects = "monitors/front_watch/select"
        assert [entry["index"] for entry in a.seen("POST", selects)] == [0, 1]
        assert not a.seen("POST", "monitors/missing/select") and not b.seen("POST", "monitors/missing/select")
        await state("right", "on")
        assert a.motion["side_watch"]["index"] == 1
        await state("left", "on")
        assert a.motion["side_watch"]["index"] == 0
        await state("porch_motion", "off")
        await state("driveway_motion", "off")
        await state("left", "off")
        await state("right", "off")
        await until(lambda: "side_watch" not in a.motion and a.seen("POST", selects)[-1]["index"] == 0, 15)
        await invoke("Clear")
        assert "front_watch" not in a.cards
        await state("porch_motion", "on")
        assert len(a.seen("POST", "monitors")) == 1
        assert not b.seen("POST", selects) and not b.seen("POST", "cards") and not b.seen("POST", "monitors")
        assert not b.motion and not b.chips
        print("PASS ordered motion, quiet return/close, no reopening, missing TV, no broadcast")
        for sensor, ident in [("bell", "solo"), ("doorbell", "door_visit")]:
            await state(sensor, "on")
            doc = a.seen("POST", "cards")[-1]
            assert doc["id"] == ident and doc["video"]["muted"]
            args = {}
            if ident == "solo":
                assert "reply_session" not in doc and not b.seen("POST", "cards")
            else:
                args["reply_session"] = doc["reply_session"]
                assert b.seen("POST", "cards")[-1]["reply_session"] == doc["reply_session"]
            await x.process_event({"type": "card.button", "id": ident, "button": "got_it",
                                   "receipt": "h_" + "a"*32, "seq": time.monotonic_ns(),
                                   "time": int(time.time()*1000), **args})
            await hass.async_block_till_done()
            if ident == "solo":
                assert a.seen("POST", "buttons/confirm")[-1]["receipt"] == "h_" + "a"*32
            else:
                assert [m["phase"] for m in a.seen("POST", "buttons/reply")] == ["claim", "confirmed"]
                assert "confirmed" in [m["phase"] for m in b.seen("POST", "buttons/reply")]
        print("PASS one-TV and shared doorbell acknowledgement from exact Studio exports")


run(exercise)
