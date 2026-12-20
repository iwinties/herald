"""Exercise Studio's actual YAML in HA with a paired TV and another, unrelated TV."""
from pathlib import Path
import json
import sys
import time
from unittest.mock import patch

import yaml

from fake_herald import action, pair, run

examples = json.load(sys.stdin)
limits = examples.pop("_limits")
assert len(limits) == 9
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
        typographic = {k: v for k, v in data["style"].items() if k.endswith(("_font", "_font_weight", "_text_scale"))}
        expected = {}
        if kind in ("card", "single"):
            expected.update(title_font="google:Rubik:300", title_font_weight="medium", title_text_scale=125)
        if kind == "card":
            expected.update(body_font="system:serif", body_text_scale=85, button_font_weight="bold")
        if chip:
            expected.update(chip_font="mono", chip_text_scale=110)
        assert typographic == expected, (kind, typographic)
        lighting = {"background_effect": "prism", "effect_motion": "slow", "effect_strength": 70, "button_style": "cut",
                    "effect_color": "#218EBE", "effect_highlight_color": "#FFE9AE"}
        if kind in ("card", "camera", "chip"):
            lighting.update(background_effect="layers", effect_scale=120, effect_x=50, effect_y=50)
        assert {k: v for k, v in data["style"].items() if k in lighting} == ({} if chip else lighting), kind
        for key, value in {"pattern": "custom", "pattern_tile": "pt1:" + "1b" * 144,
                           "pattern_spacing": "wide", "pattern_opacity": 20,
                           "pattern_scale": 250, "pattern_x": 0, "pattern_y": 100, "pattern_mode": "single",
                           "stripe": "right", "stripe_color": "#EADDFF"}.items():
            assert data["style"].get(key) == value, (kind, key, data["style"])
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
            assert sent["style"]["effect_scale"] == 120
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
        sent_style = a.chips[ident]["style"] if chip else sent["style"]
        assert all(sent_style[k] == v for k, v in expected.items()), sent_style
        if kind == "rotate":
            assert "buttons" not in sent
            assert [feed["buttons"][0]["id"] for feed in sent["streams"]] == ["coming", "coming"]
            assert all("label" not in button for feed in sent["streams"] for button in feed["buttons"])
            assert "script.lamp" not in str(sent)
            controls = [(i, button) for i, stream in enumerate(data["streams"])
                        for button in stream["buttons"] if button["action"] == "event"]
        else:
            controls = [(None, data["button"])] if chip else [
                (None, v) for v in data["buttons"] if v["action"] == "event"]
        if kind in ("camera", "wall", "single", "rotate"):
            assert all("label" not in btn for btn in sent.get("buttons", []))
            if kind == "single":
                assert sent["style"]["camera_buttons"] == "always" and sent["style"]["camera_icon_buttons"] == "bar"
            else:
                assert sent["style"]["camera_buttons"] == ("on_focus" if kind == "wall" else "floating")
                assert sent["style"]["camera_icon_opacity"] == 0 and sent["style"]["camera_header"] == "none"
                assert sent["style"]["camera_icon_buttons"] == "top_end"
        for index, control in controls:
            count = len(notices)
            confirmations = len(a.seen("POST", "buttons/confirm"))
            event = {"type": "chip.button" if chip else "card.button", "id": ident,
                     "button": control["id"], "seq": 100 + count, "time": int(time.time() * 1000)}
            if index is not None:
                await x.process_event({**event, "stream_index": 99})
                await hass.async_block_till_done()
                assert len(notices) == count, notices
                event["stream_index"] = index
            # Include one legacy kept press, with no receipt on either end.
            if control.get("keep") and not chip and not (kind == "wall" and control["id"] == "delivery"):
                event["receipt"] = "h_" + f"{count:032x}"
            await y.process_event(event)
            await hass.async_block_till_done()
            assert len(notices) == count
            assert not b.seen("POST", "buttons/confirm")
            await x.process_event(event)
            await hass.async_block_till_done()
            replies = a.seen("POST", "buttons/confirm")[confirmations:]
            assert replies == ([{"receipt": event["receipt"]}] if "receipt" in event else []), replies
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
    for sample in limits:
        tier, kind = sample["tier"], sample["kind"]
        step = yaml.safe_load(sample["action"].replace("notify.living_room_herald", tv))
        data = step["data"]
        for feed in data.get("streams", [data.get("video")]):
            hass.states.async_set(feed["camera"], "idle")
        policy = a.policy("existing" if tier == "existing" else "current", "pro" if tier == "pro" else "free")
        route = "cards" if kind == "camera" else "monitors"
        before = len(a.seen("POST", route))
        with patch.object(x, "data", {**x.data, **policy}), \
                patch("homeassistant.components.camera.async_get_stream_source", return_value="rtsp://fixture.test/live"):
            await invoke(step)
            await invoke(yaml.safe_load(sample["clear"].replace("notify.living_room_herald", tv)))
        posts = a.seen("POST", route)[before:]
        assert len(posts) == 1
        sent = posts[0]
        assert len(sent["buttons"]) == {"current": 2, "existing": 4, "pro": 6}[tier]
        assert any(button["action"] == "dismiss" for button in sent["buttons"])
        if kind != "camera":
            assert len(sent["streams"]) == 16
            assert ("interval" in sent) == (tier != "current")
            if kind == "wall":
                assert sent["max"] == (4 if tier == "current" else 9)
            else:
                assert sent["mode"] == ("single" if tier == "current" else "rotate")
                assert sent["preload"] == ("next" if tier == "current" else "all")
        print("PASS Studio", tier, kind, "exact limits and retained feeds")
    assert not b.seen("POST", "cards") and not b.seen("POST", "monitors") and not b.chips


run(exercise)
