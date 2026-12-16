"""Run the unmodified non-blueprint examples with two paired receivers in HA."""
from datetime import UTC, datetime, timedelta
from pathlib import Path
import re
import time
from unittest.mock import patch

import yaml
from homeassistant.core import SupportsResponse
from homeassistant.helpers import entity_registry as er
from homeassistant.setup import async_setup_component

from fake_herald import pair, run


async def exercise(hass, a, b, root):
    x, y = [(await pair(hass, receiver)).runtime_data for receiver in (a, b)]
    tv = next(entry.entity_id for entry in er.async_entries_for_config_entry(
        er.async_get(hass), x.entry.entry_id) if entry.domain == "notify")
    text = (Path(__file__).parents[2] / "examples/automations.md").read_text()
    docs = re.findall(r"^```yaml\n(.*?)\n```", text, re.M | re.S)
    automations, scripts = [], {}
    for raw in docs:
        assert "notify.living_room_tv" in raw and "!input" not in raw
        obj = yaml.safe_load(raw.replace("notify.living_room_tv", tv))
        assert "use_blueprint" not in obj
        if "sequence" in obj:
            scripts["recipe_" + obj["alias"].lower().replace(" ", "_")] = obj
        else:
            automations.append({"id": f"recipe_{len(automations)}", **obj})
    assert (len(automations), len(scripts)) == (11, 3)

    async def set_state(entity, state, **attributes):
        hass.states.async_set(entity, state, attributes)
        await hass.async_block_till_done()

    for entity in ("front_door_ding", "wall_doorbell", "front_door", "porch_motion", "driveway_motion"):
        hass.states.async_set(f"binary_sensor.{entity}", "off")
    for camera in ("front_door", "driveway"):
        hass.states.async_set(f"camera.{camera}", "idle")
    hass.states.async_set("timer.kitchen", "idle")
    hass.states.async_set("timer.herald_doorbell_snooze", "idle")
    hass.states.async_set("sensor.phone_last_notification", "Previous")
    hass.states.async_set("media_player.stereo", "paused", {"media_title": "Old"})
    hass.states.async_set("input_boolean.show_battery", "off")
    hass.states.async_set("sensor.battery_charge", "68")
    hass.states.async_set("light.porch", "off")
    event_id = "event.front_door_doorbell"
    now = datetime.now(UTC)
    hass.states.async_set(event_id, (now - timedelta(seconds=120)).isoformat())

    path = Path(hass.config.config_dir) / "configuration.yaml"
    config = (yaml.safe_load(path.read_text()) if path.exists() else {}) or {}
    config.update(automation=automations, script=scripts)
    path.write_text(yaml.safe_dump(config))
    for component in ("script", "automation"):
        if component in hass.config.components:
            await hass.services.async_call(component, "reload", blocking=True)
        else:
            assert await async_setup_component(hass, component, {component: config[component]})
    await hass.async_block_till_done()
    assert len(hass.states.async_all("automation")) == len(automations)
    assert all(hass.states.get("script." + name) for name in scripts)
    notices = []

    async def capture(call):
        notices.append(dict(call.data))

    hass.services.async_register("persistent_notification", "create", capture)

    def cards(key):
        return [body for body in a.seen("POST", "cards") if body.get("id") == key]

    async def call(name, **data):
        await hass.services.async_call("script", "recipe_" + name, data, blocking=True)
        await hass.async_block_till_done()

    with patch("homeassistant.components.camera.async_get_stream_source", return_value="rtsp://fixture.test/live"):
        await set_state(event_id, (now - timedelta(seconds=90)).isoformat(), event_type="ring")
        await set_state(event_id, now.isoformat(), event_type="motion")
        assert not cards("entry_doorbell")
        await set_state(event_id, datetime.now(UTC).isoformat(), event_type="ring")
        assert len(cards("entry_doorbell")) == 1
        await set_state("binary_sensor.front_door_ding", "on")
        assert len(cards("entry_doorbell")) == 2
        card = cards("entry_doorbell")[-1]
        assert card["video"]["crop"]["zoom"] == 130 and card["announce"] is False
        assert [btn["id"] for btn in card["buttons"]] == ["expand", "dismiss", "coming"]
        press = {"type": "card.button", "id": "entry_doorbell", "button": "coming",
                 "time": int(time.time() * 1000), "seq": 101, "receipt": "h_" + "c" * 32}
        await y.process_event({**press, "camera_control": True})
        await hass.async_block_till_done()
        assert not notices
        await x.process_event(press)
        await x.process_event(press)
        await hass.async_block_till_done()
        assert a.seen("POST", "buttons/confirm") == [{"receipt": press["receipt"]}]
        assert not b.seen("POST", "buttons/confirm")
        assert len(notices) == 1 and notices[0]["message"].startswith("Coming"), notices
        await set_state("binary_sensor.wall_doorbell", "on")
        wall = a.seen("POST", "monitors")[-1]
        assert wall["mode"] == "wall" and len(wall["streams"]) == 2
        await set_state("binary_sensor.driveway_motion", "on")
        assert a.motion["entry_motion"]["index"] == 1
        await set_state("binary_sensor.porch_motion", "on")
        assert a.motion["entry_motion"]["index"] == 0
        assert a.motion["entry_motion"]["hold_seconds"] == 120
        await call("driveway_camera_alert")
        assert cards("driveway_alert")[-1]["video"]["muted"] is True
    print("PASS cookbook doorbell events and reply, duplicate guard, two-camera wall, motion and Frigate script")

    assert len(cards("entry_doorbell_ai")) == 2
    assert cards("entry_doorbell_ai")[-1]["message"] == "Someone is at the front door."

    ai_calls, timer_starts = [], []

    async def fake_ai_task(call):
        ai_calls.append(dict(call.data))
        return {"data": "Courier left a parcel by the mat."}

    async def fake_timer_start(call):
        timer_starts.append(dict(call.data))
        entity_ids = call.data.get("entity_id", [])
        if isinstance(entity_ids, str):
            entity_ids = [entity_ids]
        for entity_id in entity_ids:
            hass.states.async_set(entity_id, "active")

    hass.services.async_register(
        "ai_task", "generate_data", fake_ai_task, supports_response=SupportsResponse.ONLY
    )
    hass.services.async_register("timer", "start", fake_timer_start)

    with patch("homeassistant.components.camera.async_get_stream_source", return_value="rtsp://fixture.test/live"):
        ai_now = datetime.now(UTC)
        await set_state(event_id, (ai_now + timedelta(milliseconds=500)).isoformat(), event_type="ring")
        assert len(ai_calls) == 1
        assert len(cards("entry_doorbell_ai")) == 3
        ai_card = cards("entry_doorbell_ai")[-1]
        assert ai_card["message"] == "Courier left a parcel by the mat."
        assert [btn["id"] for btn in ai_card["buttons"]] == ["expand", "dismiss", "snooze_30m"]
        snooze = {"type": "card.button", "id": "entry_doorbell_ai", "button": "snooze_30m",
                  "time": int(time.time() * 1000), "seq": 102, "receipt": "h_" + "d" * 32}
        await y.process_event({**snooze, "camera_control": True})
        await hass.async_block_till_done()
        assert hass.states.get("timer.herald_doorbell_snooze").state == "idle"
        assert not timer_starts
        assert not b.seen("POST", "buttons/confirm")
        await x.process_event(snooze)
        await x.process_event(snooze)
        await hass.async_block_till_done()
        assert hass.states.get("timer.herald_doorbell_snooze").state == "active"
        assert len(timer_starts) == 1 and timer_starts[0]["duration"] == "00:30:00"
        assert a.seen("POST", "buttons/confirm") == [{"receipt": press["receipt"]}, {"receipt": snooze["receipt"]}]
        assert not b.seen("POST", "buttons/confirm")
        assert a.seen("DELETE", "cards/entry_doorbell_ai")
        before_snoozed = len(cards("entry_doorbell_ai"))
        await set_state(event_id, (ai_now + timedelta(seconds=1)).isoformat(), event_type="ring")
        assert len(cards("entry_doorbell_ai")) == before_snoozed
        assert len(ai_calls) == 1
    print("PASS cookbook AI doorbell summary, fallback, 30-minute snooze and suppression")

    await set_state("binary_sensor.front_door", "on")
    assert a.chips["open_front_door"]["style"]["icon_color"] == "#FFB454"
    await set_state("light.porch", "on", rgb_color=[12, 222, 30])
    assert a.chips["open_front_door"]["style"]["icon_color"] == "#0CDE1E"
    await set_state("binary_sensor.front_door", "off")
    await set_state("light.porch", "on", rgb_color=(1, 2, 3))
    assert "open_front_door" not in a.chips

    await set_state("sensor.phone_last_notification", "Hidden", package="com.example.private")
    await set_state("sensor.phone_last_notification", "Ongoing", package="com.google.android.calendar", is_ongoing=True)
    assert not cards("calendar_alert")
    await set_state("sensor.phone_last_notification", "Hidden body", package="com.google.android.calendar",
                    **{"android.title": "Town hall"})
    assert cards("calendar_alert")[-1]["message"] == "Town hall"
    assert "Hidden body" not in str(cards("calendar_alert"))
    await set_state("media_player.stereo", "playing", media_title="New song", media_artist="Band")
    assert cards("stereo_song")[-1]["message"] == "Band"
    await set_state("timer.kitchen", "active", finishes_at=(now + timedelta(minutes=5)).isoformat())
    assert a.chips["kitchen_timer"]["countdown_until"] > 0
    await set_state("timer.kitchen", "idle")
    assert "kitchen_timer" not in a.chips
    print("PASS cookbook open-door chip with RGB and fallback, phone filter, media title and timer clear")

    await set_state("input_boolean.show_battery", "on")
    assert cards("house_battery")[-1]["metrics"][0]["value"] == "68%"
    await set_state("input_boolean.show_battery", "off")
    assert a.seen("DELETE", "cards/house_battery")
    await call("living_room_message")
    assert cards("room_message")[-1]["message"] == "Test message from Home Assistant"
    await call("living_room_message", message="Dinner")
    assert cards("room_message")[-1]["message"] == "Dinner"
    await call("living_room_message", clear=True)
    assert a.seen("DELETE", "cards/room_message")
    await call("show_the_energy_dashboard")
    assert cards("energy_dashboard")[-1]["web"]["url"].endswith("/lovelace/energy")
    assert not b.seen("POST", "cards") and not b.seen("POST", "monitors") and not b.chips and not b.motion
    print("PASS cookbook metrics, saved message and dashboard scripts target the selected TV")


run(exercise)
