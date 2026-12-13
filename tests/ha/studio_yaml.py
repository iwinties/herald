"""Exercise Studio's actual YAML in HA with a paired TV and another, unrelated TV."""
from pathlib import Path
import json
import sys
import time
from unittest.mock import patch

import yaml

from fake_herald import action, pair, run

examples = json.load(sys.stdin)
assert set(examples) == {"card", "camera", "single", "rotate", "wall", "chip"}


async def exercise(hass, a, b, root):
    from homeassistant.helpers import entity_registry as er

    x, y = [(await pair(hass, box)).runtime_data for box in (a, b)]
    tv = next(item.entity_id for item in er.async_entries_for_config_entry(
        er.async_get(hass), x.entry.entry_id) if item.domain == "notify")
    path = Path(hass.config.config_dir) / "configuration.yaml"
    config = (yaml.safe_load(path.read_text()) if path.exists() else {}) or {}
    config["automation"] = []
    samples = {}
    for kind, sample in examples.items():
        samples[kind] = {key: yaml.safe_load(value.replace("notify.living_room_herald", tv))
                         for key, value in sample.items()}
        config["automation"].append({"id": "example_" + kind, **samples[kind]["automation"]})
    path.write_text(yaml.safe_dump(config))
    await hass.services.async_call("automation", "reload", blocking=True)
    await hass.async_block_till_done()
    assert len(hass.states.async_all("automation")) == len(examples)
    notices = []

    async def capture(call):
        notices.append((call.domain, call.service, call.data))

    for domain, service in [("persistent_notification", "create"), ("button", "press"),
                            ("tts", "speak"), ("script", "turn_on")]:
        hass.services.async_register(domain, service, capture)

    async def invoke(step):
        domain, service = step["action"].split(".")
        assert domain == "herald"
        reply = await action(hass, service, **step["data"])
        assert list(reply) == [x.device_id] and reply[x.device_id]["ok"], reply

    for kind, sample in samples.items():
        data = sample["action"]["data"]
        chip = kind == "chip"
        ident = data["id"]
        assert sample["clear"]["data"] == {"id": ident, "entity_id": tv}
        for feed in data.get("streams", [data.get("video")]):
            if feed:
                hass.states.async_set(feed["camera"], "idle")
        with patch("homeassistant.components.camera.async_get_stream_source", return_value="rtsp://fixture.test/live"):
            await invoke(sample["action"])
        if kind == "card":
            sent = a.seen("POST", "cards")[-1]
            assert sent["title"] == "ON" and sent["message"] == "A: #1, 'quoted' and \"safe\".\n- second line"
            assert sent["style"]["background"] == "#123456"
            assert "camera_header" not in data["style"] and "camera_header" not in sent["style"]
        elif kind == "camera":
            sent = a.seen("POST", "cards")[-1]
            assert sent["video"]["crop"] == {"x": 33, "y": 72, "zoom": 140}
            assert len(sent["buttons"]) == 6 and sent["buttons"][1]["style"]["background"] == "#002244"
            assert "tts.piper" not in str(sent) and "please wait" not in str(sent).lower()
        elif chip:
            assert ident in a.chips and "camera_header" not in a.chips[ident]["style"]
        else:
            sent = a.seen("POST", "monitors")[-1]
            assert sent["mode"] == kind and sent["streams"][0]["crop"]["x"] == 33
            if kind == "wall":
                assert data["title"] == "Outside"
            else:
                assert "title" not in data
                assert sent["streams"][0]["name"] == "Front door"
        if kind == "rotate":
            assert "buttons" not in sent
            assert [feed["buttons"][0]["label"] for feed in sent["streams"]] == ["Coming", "Lamp"]
            assert "script.lamp" not in str(sent)
            controls = [(i, button) for i, stream in enumerate(data["streams"])
                        for button in stream["buttons"] if button["action"] == "event"]
        else:
            controls = [(None, data["button"])] if chip else [
                (None, v) for v in data["buttons"] if v["action"] == "event"]
        for index, control in controls:
            count = len(notices)
            event = {"type": "chip.button" if chip else "card.button", "id": ident,
                     "button": control["id"], "seq": 100 + count, "time": int(time.time() * 1000)}
            if index is not None:
                await x.process_event({**event, "stream_index": 99})
                await hass.async_block_till_done()
                assert len(notices) == count, notices
                event["stream_index"] = index
            await y.process_event(event)
            await hass.async_block_till_done()
            assert len(notices) == count
            await x.process_event(event)
            await hass.async_block_till_done()
            if index == 1 and control["id"] == "coming":
                assert [n[0] for n in notices[count:]] == ["script", "tts"], notices
                assert notices[-1][2]["message"] == "The light is on."
                continue
            assert len(notices) == count + 1, (notices, event)
            expected = {"script_test": "script", "tts_test": "tts"}.get(control["id"])
            if kind == "camera" and control["id"] == "delivery":
                expected = "button"
            assert notices[-1][0] == (expected or "persistent_notification"), notices[-1]
        await invoke(sample["clear"])
        assert ident not in (a.chips if chip else a.cards)
        print("PASS Studio", kind, "actual YAML, named TV, scoped button handlers and clear")
    assert not b.seen("POST", "cards") and not b.seen("POST", "monitors") and not b.chips


run(exercise)
