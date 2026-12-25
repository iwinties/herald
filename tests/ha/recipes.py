"""Run the unmodified non-blueprint examples and the appliance blueprint with two paired receivers in HA."""
import asyncio
from datetime import UTC, datetime, timedelta
import json
from pathlib import Path
import re
import shutil
import sys
import time
from unittest.mock import patch

import yaml
from homeassistant.components.automation.config import async_validate_config_item
from homeassistant.core import SupportsResponse
from homeassistant.exceptions import ServiceValidationError
from homeassistant.helpers import entity_registry as er
from homeassistant.setup import async_setup_component

from fake_herald import action, pair, run, until

STUDIO_SAMPLES = None
if not sys.stdin.isatty():
    _raw_stdin = sys.stdin.read().strip()
    if _raw_stdin:
        STUDIO_SAMPLES = json.loads(_raw_stdin)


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

    if STUDIO_SAMPLES is not None:
        peer = next(entry.entity_id for entry in er.async_entries_for_config_entry(
            er.async_get(hass), y.entry.entry_id) if entry.domain == "notify")
        await exercise_studio_templates(hass, a, b, x, y, tv, peer, STUDIO_SAMPLES)


async def exercise_studio_templates(hass, a, b, x, y, tv, peer, raw_samples):
    """Validate and execute real Studio Cinema, Quick Controls and watch outputs offline."""
    import voluptuous as vol
    from custom_components.herald import quick_controls as qc
    from custom_components.herald.const import DOMAIN

    samples = dict(raw_samples)

    def load(text):
        return yaml.safe_load(text.replace("notify.living_room_tv", tv).replace("notify.kitchen_tv", peer))

    for text in samples.pop("validate"):
        assert await async_validate_config_item(hass, "automation", load(text)), text
    inputs = {k: {label: load(code) for label, code in group.items()} for k, group in samples.items()}
    print("PASS HA validates all Cinema starter and three-camera watch Studio automations")

    async def reload_automations(items):
        cfg_path = Path(hass.config.config_dir) / "configuration.yaml"
        cfg = (yaml.safe_load(cfg_path.read_text()) if cfg_path.exists() else {}) or {}
        cfg["automation"] = items
        cfg_path.write_text(yaml.safe_dump(cfg))
        await hass.services.async_call("automation", "reload", blocking=True)
        await hass.async_block_till_done()

    async def set_state(entity, value, **attrs):
        hass.states.async_set(entity, value, attrs)
        await hass.async_block_till_done()

    async def invoke(step):
        domain, service = step["action"].split(".", 1)
        assert domain == "herald", step
        return await action(hass, service, **step["data"])

    async def tap_button(card):
        tap = card["tap_action"]
        assert tap["action"] == "perform-action"
        domain, service = tap["perform_action"].split(".", 1)
        assert domain == "herald", card
        return await action(hass, service, **tap["data"])

    # 1. Cinema starter: explicit TV, positive playback context, laundry on_pause, silent doorbell, Free fallback.
    for receiver in (a, b):
        receiver.flags.update(receiver.policy("current", "pro"), viewing_v1=True, panels_v1=True)
    await x.async_refresh()
    await y.async_refresh()
    b_calls_before = len(b.calls)

    hass.states.async_set("media_player.living_room_player", "idle")
    hass.states.async_set("binary_sensor.washer_done", "off")
    hass.states.async_set("binary_sensor.front_doorbell", "off")
    hass.states.async_set("camera.front_door", "idle")
    hass.states.async_set("camera.driveway", "idle")
    hass.states.async_set("camera.backyard", "idle")
    hass.states.async_set("input_boolean.watch_cameras", "off")

    cinema_player = inputs["cinema_player"]
    cinema_tv = inputs["cinema_tv"]
    cinema_free = inputs["cinema_free"]
    await reload_automations([{"id": "studio_cinema_player", **cinema_player["Automation"]}])
    assert not a.seen("GET", "viewing") and not a.seen("POST", "viewing/context")

    link_reply = (await invoke(cinema_player["Link publisher"]))[x.device_id]
    assert link_reply["ok"] and a.viewing["publisher"] == "self", link_reply
    assert a.seen("POST", "viewing/context")[-1]["playback"] == "stopped"
    assert a.seen("POST", "viewing/context")[-1]["ttl_s"] == 60

    await set_state("media_player.living_room_player", "playing")
    assert a.seen("POST", "viewing/context")[-1]["playback"] == "playing"
    await set_state("media_player.living_room_player", "paused")
    assert a.seen("POST", "viewing/context")[-1]["playback"] == "paused"
    await set_state("media_player.living_room_player", "unavailable")
    assert a.seen("DELETE", "viewing/context")

    assert (await invoke(cinema_player["Start Cinema"]))[x.device_id]["ok"]
    assert a.viewing["selection"] == "cinema"
    assert (await invoke(cinema_player["Restore Normal"]))[x.device_id]["ok"]
    assert a.viewing["selection"] == "normal"

    # Restore Normal must not silently bypass an active Guest privacy lock.
    assert (await action(hass, "set_viewing_mode", entity_id=tv, mode="guest"))[x.device_id]["ok"]
    assert (await invoke(cinema_player["Restore Normal"]))[x.device_id]["status"] == 409
    assert (await action(hass, "set_viewing_mode", entity_id=tv, mode="normal", exit_guest=True))[x.device_id]["ok"]
    assert (await invoke(cinema_player["Start Cinema"]))[x.device_id]["ok"]

    with patch("homeassistant.components.camera.async_get_stream_source", return_value="rtsp://fixture.test/live"):
        await set_state("binary_sensor.washer_done", "on")
        laundry = a.seen("POST", "cards")[-1]
        assert laundry["id"] == "cinema_laundry" and laundry["delivery"] == "on_pause"
        assert laundry["wait_s"] == 300 and laundry["announce"] is False
        assert laundry["style"]["sound"] == "none" and laundry["style"]["audio_focus"] == "none"
        assert "buttons" not in laundry and "video" not in laundry

        await set_state("binary_sensor.front_doorbell", "on")
        bell = a.seen("POST", "cards")[-1]
        assert bell["id"] == "cinema_doorbell" and bell["category"] == "doorbell"
        assert bell["delivery"] == "now" and "wait_s" not in bell and bell["video"]["muted"] is True
        assert bell["style"]["placement"] == "top_right" and bell["style"]["size"] == "small"
        assert bell["style"]["sound"] == "none" and bell["style"]["audio_focus"] == "none"
        assert bell["style"]["focus"] == "never"
        assert [btn["id"] for btn in bell["buttons"]] == ["expand", "dismiss"]

        dash_cards = cinema_player["Dashboard"]["cards"]
        assert [c["name"] for c in dash_cards] == ["Cinema", "Normal", "Clear laundry"]
        assert (await tap_button(dash_cards[2]))[x.device_id]["ok"]
        assert a.seen("DELETE", "cards/cinema_laundry")

        # Downgrade to New Free: Cinema and on_pause lock with 402; Restore Normal and Free fallback work.
        a.flags.update(a.policy("current", "free"), viewing_v1=True, panels_v1=True)
        await x.async_refresh()
        assert (await invoke(cinema_player["Start Cinema"]))[x.device_id]["status"] == 402
        assert (await invoke(cinema_player["Restore Normal"]))[x.device_id]["ok"]
        await set_state("binary_sensor.washer_done", "off")
        before_free_laundry = len(a.seen("POST", "cards"))
        await set_state("binary_sensor.washer_done", "on")
        assert len(a.seen("POST", "cards")) == before_free_laundry

        await reload_automations([{"id": "studio_cinema_free", **cinema_free["Automation"]}])
        await set_state("binary_sensor.washer_done", "off")
        await set_state("binary_sensor.front_doorbell", "off")
        await set_state("binary_sensor.washer_done", "on")
        free_laundry = a.seen("POST", "cards")[-1]
        assert free_laundry["id"] == "cinema_laundry" and "delivery" not in free_laundry and "wait_s" not in free_laundry
        await set_state("binary_sensor.front_doorbell", "on")
        free_bell = a.seen("POST", "cards")[-1]
        assert free_bell["id"] == "cinema_doorbell" and "delivery" not in free_bell and free_bell["video"]["muted"] is True
        assert (await invoke(cinema_free["Clear"]))[x.device_id]["ok"]

        # Documented TV media-session variant omits viewing context and keeps wait_s=45.
        a.flags.update(a.policy("current", "pro"), viewing_v1=True, panels_v1=True)
        await x.async_refresh()
        context_count = len(a.seen("POST", "viewing/context"))
        await reload_automations([{"id": "studio_cinema_tv", **cinema_tv["Automation"]}])
        await set_state("binary_sensor.washer_done", "off")
        await set_state("binary_sensor.washer_done", "on")
        tv_laundry = a.seen("POST", "cards")[-1]
        assert tv_laundry["delivery"] == "on_pause" and tv_laundry["wait_s"] == 45
        assert len(a.seen("POST", "viewing/context")) == context_count
    # Herald's own media_player must be rejected as a viewing context source (no feedback loop).
    herald_player = next(entry.entity_id for entry in er.async_entries_for_config_entry(
        er.async_get(hass), x.entry.entry_id) if entry.domain == "media_player")
    try:
        await action(hass, "set_viewing_context", entity_id=tv, entities=[herald_player], ttl_s=60)
    except ServiceValidationError:
        pass
    else:
        raise AssertionError("Herald's own media_player must not be accepted as playback context")
    assert len(b.calls) == b_calls_before
    print("PASS Studio Cinema starter (explicit TV, context, on_pause, silent doorbell, Guest safety, Free fallback)")

    # 2. Two-control Quick Controls: Free HUD vs paid Pro services (set_quick_controls / select_quick_controls_panel).
    controls_free = inputs["controls_free"]
    controls_pro = inputs["controls_pro"]
    hass.states.async_set("light.living_room", "on", {"friendly_name": "Lights"})
    hass.states.async_set("switch.porch", "off", {"friendly_name": "Porch"})
    for baseline in ("current", "existing"):
        a.flags.update(a.policy(baseline, "free"), viewing_v1=True, panels_v1=True)
        await x.async_refresh()
        assert (await invoke(controls_free["Open HUD"]))[x.device_id]["ok"]
        assert a.seen("PUT", "hud")[-1] == {"open": True}
        saved_opts = dict(x.entry.options)
        free_style_reply = (await invoke(controls_pro["Style panel (Pro)"]))[x.device_id]
        assert not free_style_reply["ok"] and free_style_reply["status"] == 402, (baseline, free_style_reply)
        assert dict(x.entry.options) == saved_opts
        free_switch_reply = (await invoke(controls_pro["Switch panel (Pro)"]))[x.device_id]
        assert not free_switch_reply["ok"]
    for card, expected_open in zip(controls_free["Dashboard"]["cards"], (True, False), strict=True):
        assert (await tap_button(card))[x.device_id]["ok"]
        assert a.seen("PUT", "hud")[-1] == {"open": expected_open}

    # Upgrade to Pro, bind the two entities manually in HA options and create saved panel "movie".
    a.flags.update(a.policy("current", "pro"), viewing_v1=True, panels_v1=True)
    await x.async_refresh()
    hass.config_entries.async_update_entry(
        x.entry,
        options={"quick_controls": ["light.living_room", "switch.porch"], "quick_controls_position": "bottom_left"},
    )
    await until(lambda: qc.chip_id_for("switch.porch") in a.chips)
    await x.quick_controls.async_wait_idle()
    panel_mgr = x.quick_controls.panels
    await panel_mgr.edit("save_as", panel_mgr.describe()["revision"], panel_id="movie", name="Movie")
    await panel_mgr.edit("choose", panel_mgr.describe()["revision"], panel_id="default")
    # Failed panel update rolls back options cleanly; retrying once receiver recovers succeeds.
    before_fail = dict(x.entry.options)
    a.next["PUT", "panels/active"] = (500, {"ok": False, "error": "store failed"})
    failed_style = (await invoke(controls_pro["Style panel (Pro)"]))[x.device_id]
    assert not failed_style["ok"] and failed_style["status"] == 500
    assert dict(x.entry.options) == before_fail
    assert (await invoke(controls_pro["Style panel (Pro)"]))[x.device_id]["ok"]
    assert a.seen("PUT", "panels/active")[-1]["display"]["chip_dock_titles"]["bottom_left"] == "Movie night"
    assert x.entry.options["quick_controls"] == ["light.living_room", "switch.porch"]
    assert (await invoke(controls_pro["Switch panel (Pro)"]))[x.device_id]["ok"]
    assert a.panels["active"] == "movie"
    for card in controls_pro["Dashboard"]["cards"]:
        assert (await tap_button(card))[x.device_id]["ok"]
    # Pro expiry preserves saved entities and panels while locking paid services with 402.
    a.flags.update(a.policy("current", "free"), viewing_v1=True, panels_v1=True)
    await x.async_refresh()
    assert (await invoke(controls_pro["Style panel (Pro)"]))[x.device_id]["status"] == 402
    assert (await invoke(controls_pro["Switch panel (Pro)"]))[x.device_id]["status"] == 402
    assert x.entry.options["quick_controls"] == ["light.living_room", "switch.porch"]
    assert len(b.calls) == b_calls_before
    print("PASS Studio Quick Controls (New/Original Free HUD vs 402 Pro services, rollback, retry, expiry)")

    # 3. Three-camera watch: Free manual stepping fallback + saved named tour via herald.run_camera_tour.
    watch_manual = inputs["watch_manual"]
    watch_tour = inputs["watch_tour"]
    for baseline in ("current", "existing"):
        a.flags.update(a.policy(baseline, "free"), viewing_v1=True, panels_v1=True)
        await x.async_refresh()
        with patch("homeassistant.components.camera.async_get_stream_source", return_value="rtsp://fixture.test/live"):
            assert (await invoke(watch_manual["Show"]))[x.device_id]["ok"]
            mon = a.seen("POST", "monitors")[-1]
            assert mon["id"] == "watch_three" and mon["mode"] == "single"
            assert mon["preload"] == "next" and mon["start"] == "minimized"
            assert [s["name"] for s in mon["streams"]] == ["Camera 1", "Camera 2", "Camera 3"]
            assert [btn["id"] for btn in mon["buttons"]] == ["expand", "dismiss"]
            assert mon["style"]["sound"] == "none" and mon["style"]["audio_focus"] == "none"
            assert (await invoke(watch_manual["Clear"]))[x.device_id]["ok"]
            assert a.seen("DELETE", "cards/watch_three")

    assert hass.services.has_service(DOMAIN, "run_camera_tour")
    a.flags.update(a.policy("current", "pro"), tours_v1=True)
    await x.async_refresh()
    await x.tours.save(0, [{
        "id": "watch_three", "name": "Watch three",
        "feeds": ["camera.front_door", "camera.driveway", "camera.backyard"],
        "mode": "rotate", "interval": 15, "preload": "next", "start": "minimized",
    }])
    a.flags.update(a.policy("current", "free"))
    await x.async_refresh()

    # Free TV rejects named tour; explicit target required (no implicit broadcast).
    assert (await invoke(watch_tour["Start"]))[x.device_id]["status"] == 402
    try:
        await action(hass, "run_camera_tour", tour_id="watch_three", action="start")
    except (ServiceValidationError, vol.Invalid):
        pass
    else:
        raise AssertionError("run_camera_tour must reject empty target")

    a.flags.update(a.policy("current", "pro"), viewing_v1=True, panels_v1=True)
    await x.async_refresh()
    def operations():
        return [c["action"] for c in a.seen("POST", "tours/run")]

    await reload_automations([{"id": "studio_watch_tour", **watch_tour["Automation"]}])
    assert not operations(), "watch automation must wait for an explicit trigger"
    with patch("homeassistant.components.camera.async_get_stream_source", return_value="rtsp://fixture.test/live"):
        await set_state("input_boolean.watch_cameras", "on")
        assert operations() == ["start"]
        monitor = a.seen("POST", "tours/run")[0]["monitor"]
        assert (monitor["interval"], monitor["preload"], monitor["start"]) == (15, "next", "minimized")
        assert len(monitor["streams"]) == 3
        for card in watch_tour["Dashboard"]["cards"]:
            reply = (await tap_button(card))[x.device_id]
            assert reply["ok"], (card, reply)
        assert operations()[1:] == ["start", "pause", "resume", "previous", "next", "stop"]
        assert (await invoke(watch_tour["Start"]))[x.device_id]["ok"]
        await set_state("input_boolean.watch_cameras", "off")
        assert operations()[-2:] == ["start", "stop"]
        assert (await invoke(watch_tour["Stop"]))[x.device_id]["status"] == 409
    assert not b.seen("POST", "tours/run") and len(b.calls) == b_calls_before
    print("PASS Studio three-camera watch with Free manual fallback, real tour service, no auto-start or broadcast")


async def appliance(hass, a, b, root, restart):
    """The appliance blueprint through short but real waiting times, and a real restart of Home Assistant."""
    from homeassistant import bootstrap
    from homeassistant.core import callback

    name = "appliance_finished.yaml"
    source = Path(__file__).parents[2] / "blueprints/automation/herald" / name
    folder = Path(hass.config.config_dir) / "blueprints/automation/herald"
    folder.mkdir(parents=True, exist_ok=True)
    shutil.copy2(source, folder)
    tv = (await pair(hass, a)).runtime_data.device_id
    await pair(hass, b)

    # Seconds. Wide enough for a busy machine that stalls for a moment.
    end = again = 0.8

    def automation(alias, **inputs):
        return {"id": alias, "alias": alias, "use_blueprint": {"path": "herald/" + name, "input": {
            "power_sensor": f"sensor.{alias}_power", "running_helper": f"input_boolean.{alias}",
            "target_tvs": [tv], "start_time": {"milliseconds": 100}, "end_time": {"milliseconds": int(end * 1000)},
            **inputs}}}

    machines = {
        "washer": {},
        "dryer": {"turn_on": True, "turn_off": True, "repeat_card": True, "repeat_minutes": again / 60,
                  "repeat_times": 2, "card_title": "Dryer", "card_icon": "mdi:tumble-dryer"},
        "dishwasher": {"turn_on": True, "turn_off": True, "target_tvs": [], "card_title": "7"},
        "kettle": {"turn_off": True},
    }
    config = {
        "input_boolean": {alias: {} for alias in machines},
        "automation": [automation(alias, **inputs) for alias, inputs in machines.items()],
    }
    sent = []

    def prepare():
        @callback
        def called(event):
            if (event.data["domain"], event.data["service"]) == ("herald", "show_card"):
                sent.append(event.data["service_data"])

        hass.bus.async_listen("call_service", called)

    def power(alias, value):
        hass.states.async_set(f"sensor.{alias}_power", str(value), {"device_class": "power"})

    def running(alias):
        return hass.states.get("input_boolean." + alias).state == "on"

    def shown(alias, receiver=a):
        return [body for body in receiver.seen("POST", "cards") if body.get("id") == f"bp_done_{alias}"]

    async def cycle(alias):
        power(alias, 500)
        await until(lambda: running(alias))

    for alias in machines:
        power(alias, 1)
    (Path(hass.config.config_dir) / "configuration.yaml").write_text(yaml.safe_dump(config))
    for component in config:
        if component in hass.config.components:
            await hass.services.async_call(component, "reload", blocking=True)
        else:
            assert await async_setup_component(hass, component, config)
    await hass.async_block_till_done()
    prepare()
    assert all(hass.states.is_state("automation." + alias, "on") for alias in machines), \
        hass.states.async_all("automation")

    power("washer", 500)
    power("washer", 1)
    await asyncio.sleep(end + 0.4)
    assert not running("washer") and not a.seen("POST", "cards")
    await cycle("washer")
    power("washer", 2)
    await until(lambda: shown("washer"))
    assert not running("washer") and len(shown("washer")) == 1 and not b.seen("POST", "cards")
    card = shown("washer")[0]
    assert (card["title"], card["message"], card["icon"]) == (
        "Washing machine", "The laundry is done.", "mdi:washing-machine"), card
    assert [(btn["id"], btn["label"]) for btn in card["buttons"]] == [("done", "Done")], card
    assert card["style"]["duration"] == 30 and not {"wake", "turn_off_after"} & set(sent[-1]), (card, sent)
    power("washer", 7)
    power("washer", 1)
    await asyncio.sleep(end + 0.4)
    assert len(shown("washer")) == 1
    print("PASS a normal cycle shows one card with Done, and a short peak or a change in standby shows none")

    await cycle("washer")
    power("washer", 2)
    await asyncio.sleep(0.1)
    power("washer", 300)
    await asyncio.sleep(end + 0.4)
    assert running("washer") and len(shown("washer")) == 1
    print("PASS a short dip during a cycle is not the end")

    for lost in ("unavailable", "unknown"):
        power("washer", lost)
        await asyncio.sleep(end + 0.4)
        assert running("washer") and len(shown("washer")) == 1, lost
    back = time.monotonic()
    power("washer", 2)
    await until(lambda: len(shown("washer")) == 2)
    assert time.monotonic() - back >= end, "the end time starts when the sensor is back"
    assert not running("washer")
    print("PASS an unavailable or unknown sensor never ends a cycle, and the end counts once it is back")

    await cycle("dryer")
    power("dryer", 1)
    await until(lambda: len(shown("dryer")) == 3)
    await asyncio.sleep(again + 0.4)
    assert len(shown("dryer")) == 3 and len({body["id"] for body in shown("dryer")}) == 1
    assert sent[-1]["wake"] is True and "turn_off_after" not in sent[-1], sent[-1]
    await cycle("dryer")
    power("dryer", 1)
    await until(lambda: len(shown("dryer")) == 4)
    a.emit("card.button", id="another_card", button="done")
    a.emit("card.button", id=shown("dryer")[-1]["id"], button="other")
    await until(lambda: len(shown("dryer")) == 5)
    a.emit("card.button", id=shown("dryer")[-1]["id"], button="done")
    await asyncio.sleep(again + 0.4)
    assert len(shown("dryer")) == 5 and hass.states.get("automation.dryer").attributes["current"] == 0
    print("PASS the card repeats up to its limit, and Done ends the repeats")

    await cycle("dryer")
    power("dryer", 1)
    await until(lambda: len(shown("dryer")) == 6)
    await cycle("dryer")
    await asyncio.sleep(again + 0.4)
    assert running("dryer") and len(shown("dryer")) == 6
    print("PASS a new cycle ends the repeats of the last one")

    await cycle("dishwasher")
    power("dishwasher", 1)
    await until(lambda: shown("dishwasher") and shown("dishwasher", b))
    assert sent[-1]["wake"] is True and sent[-1]["turn_off_after"] is True and "device_id" not in sent[-1], sent[-1]
    assert shown("dishwasher")[0]["title"] == "7"
    await cycle("kettle")
    a.next["POST", "cards"] = (503, {"ok": False, "error": "TV is busy"})
    power("kettle", 1)
    await until(lambda: shown("kettle"))
    await hass.async_block_till_done()
    assert not running("kettle") and not {"wake", "turn_off_after"} & set(sent[-1]), sent[-1]
    print("PASS turning the TV on and off is only asked for with its switches, without repeats")

    async def start(**powers):
        """Restart Home Assistant with the automations in its configuration and these sensor values."""
        nonlocal hass
        setup = bootstrap.async_from_config_dict

        async def configured(base, new):
            nonlocal hass
            hass = new
            for alias in machines:
                power(alias, powers.get(alias, 1))
            result = await setup({**base, **config}, new)
            prepare()
            return result

        a.calls.clear()
        with patch.object(bootstrap, "async_from_config_dict", configured):
            hass = await restart()
        assert hass.states.is_state("automation.washer", "on")

    power("dryer", 1)
    await until(lambda: not running("dryer"))
    a.emit("card.button", id=shown("dryer")[-1]["id"], button="done")
    await cycle("washer")
    await start(washer=2)
    assert running("washer") and not shown("washer")
    await until(lambda: shown("washer"))
    await asyncio.sleep(end + 0.4)
    assert not running("washer") and len(shown("washer")) == 1 and not shown("dryer") and not shown("kettle")
    print("PASS a cycle that ended while Home Assistant restarted is announced once")

    await cycle("washer")
    await start(washer=2)
    power("washer", 400)
    await asyncio.sleep(end + 0.4)
    assert running("washer") and not shown("washer")
    power("washer", 2)
    await until(lambda: shown("washer"))
    await cycle("washer")
    await start(washer="unavailable")
    await asyncio.sleep(end + 0.4)
    assert running("washer") and not shown("washer")
    power("washer", 2)
    await until(lambda: shown("washer"))
    await asyncio.sleep(end + 0.4)
    assert len(shown("washer")) == 1 and not running("washer")
    print("PASS after a restart a cycle that still runs or a sensor that is late does not count as finished")


run(exercise)
# The appliance recipe is the same with and without the Studio's templates, so the studio_templates
# run (templates on standard input) leaves it to the recipes run.
if STUDIO_SAMPLES is None:
    # The second Home Assistant has a folder of its own, and Python still knows the integration from the first one.
    for module in [name for name in sys.modules if name.partition(".")[0] == "custom_components"]:
        del sys.modules[module]
    run(appliance, cast=True)
