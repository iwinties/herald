"""Two synthetic paired TVs, normal HA services, real blueprint and event processing."""

import asyncio
from datetime import UTC, datetime
from pathlib import Path
import shutil
import time
from unittest.mock import patch
from uuid import uuid4

import yaml

from fake_herald import action, pair, run


async def exercise(hass, a, b, root):
    from homeassistant.core import callback
    from homeassistant.exceptions import ServiceValidationError
    from homeassistant.helpers import area_registry as ar, device_registry as dr
    from custom_components.herald import camera_actions
    from custom_components.herald.client import ApiError

    x, y = [(await pair(hass, tv)).runtime_data for tv in (a, b)]
    ids = [x.device_id, y.device_id]
    area = ar.async_get(hass).async_create("Living room")
    dr.async_get(hass).async_update_device(x.device_id, area_id=area.id)
    hub = hass.data["herald"]["shared_replies"]
    events, replies, speech = [], [], []

    @callback
    def listen(event):
        if event.data.get("type") == "card.button":
            events.append(dict(event.data))

    hass.bus.async_listen("herald_event", listen)

    async def save(call):
        replies.append(dict(call.data))

    async def speak(call):
        speech.append(dict(call.data))

    hass.services.async_register("fixture", "record", save)
    hass.services.async_register("tts", "speak", speak)

    def feedback(tv):
        return tv.seen("POST", "buttons/reply")

    def phases(tv):
        return [message["phase"] for message in feedback(tv)]

    def press(card, button="reply_1", **extras):
        return {"type": "card.button", "id": card["id"], "button": button, "seq": time.monotonic_ns(),
                "time": int(time.time() * 1000), "receipt": "h_" + uuid4().hex,
                "reply_session": card["reply_session"], **extras}

    data = dict(id="front", video={"url": "rtsp://fixture.invalid/outside"}, first_reply=True,
                camera_controls=[{"id": "reply_1", "label": "Wait"}], device_id=ids)

    async def refused(opts):
        try:
            await action(hass, "show_card", **opts)
        except ServiceValidationError:
            return
        raise AssertionError("Expected refusal")

    await refused({k: v for k, v in data.items() if k != "device_id"})
    await refused(dict(data, device_id=[x.device_id, x.device_id]))
    await refused(dict(data, camera_controls=[]))
    await refused(dict(data, camera_toggle=True))
    for key in ("pro", "shared_replies_v1", "button_receipts_v1"):
        with patch.dict(y.data, {key: False}):
            await refused(data)
    assert not a.seen("POST", "cards") and not b.seen("POST", "cards")
    print("PASS no implicit broadcast, ambiguous controls, old receiver or mixed tier")

    async def offer():
        await action(hass, "show_card", **data)
        doc = a.seen("POST", "cards")[-1]
        assert doc["reply_session"] == b.seen("POST", "cards")[-1]["reply_session"]
        assert "first_reply" not in doc and "camera_controls" not in doc
        return doc

    def ticket(event, box=x):
        return {"id": event["id"], "device_id": box.device_id, "button": event["button"],
                "receipt": event["receipt"]}

    async def claim(ticket):
        return (await action(hass, "claim_reply", **ticket))["accepted"]

    first = await offer()
    old_press = press(first)
    rejected = ticket(old_press)
    assert not await claim(rejected)
    for fake in (dict(old_press, reply_session=None), dict(old_press, seq=1),
                 dict(old_press, time=int(time.time()*1000)-32000), dict(old_press, button="unknown"),
                 dict(old_press, receipt="not-valid"), dict(old_press, reply_session="r_" + "1"*32)):
        await x.process_event(fake)
    assert not await claim(rejected)
    first_press = press(first)
    await x.process_event(first_press)
    await hass.async_block_till_done()
    winning = ticket(first_press)
    assert not await claim(dict(winning, id="other"))
    assert not await claim(dict(winning, button="reply_2"))
    assert not await claim(dict(winning, device_id=y.device_id))
    assert events[-1]["first_reply"] and events[-1]["button_receipt"] == winning["receipt"]
    assert "reply_session" not in events[-1] and "reply_session" not in x.data["last_card"]
    assert "receipt" not in x.data["last_card"] and "button_receipt" not in x.data["last_card"]
    duplicate = await asyncio.gather(*(claim(winning) for _ in range(4)))
    assert duplicate.count(True) == 1
    await hass.async_block_till_done()
    assert phases(a) == ["claim"] and phases(b) == ["pending"]
    assert feedback(b)[0]["room"] == "Living room" and "receipt" not in feedback(b)[0]
    assert feedback(a)[0]["receipt"] == winning["receipt"] and "room" not in feedback(a)[0]
    after = await offer()
    assert after["reply_session"] != first["reply_session"]
    await hass.services.async_call("herald", "confirm_button",
                                   {"device_id": x.device_id, "receipt": winning["receipt"]}, blocking=True)
    await y.process_event(press(first))
    assert phases(b) == ["pending"] and not a.seen("POST", "buttons/confirm")
    print("PASS authenticated offer, one claim across racing scripts, no stale confirmation or session in state")

    for cause in ("no_reply", "closed", "elapsed", "restarted", "lost", "superseded"):
        doc = await offer()
        hit = press(doc)
        t = ticket(hit)
        await x.process_event(hit)
        if cause == "closed":
            await action(hass, "clear_card", id=doc["id"], device_id=x.device_id)
        elif cause == "elapsed":
            hub.visits[doc["reply_session"]].expires = time.monotonic() - 1
        elif cause == "restarted":
            x.camera_controls = camera_actions.CameraControls()
        elif cause == "lost":
            a.cards.pop(doc["id"])
        elif cause == "superseded":
            await offer()
        if cause == "no_reply":
            with patch.object(x, "request", side_effect=ApiError(error="offline")):
                assert not await claim(t)
        assert not await claim(t), cause
        alt = press(doc)
        await y.process_event(alt)
        assert not await claim(ticket(alt, y)), cause
    print("PASS cleared, offline, restarted, lost, replaced and expired claims stay closed")
    live = await offer()
    visit = hub.visits[live["reply_session"]]
    y.camera_controls.clear({"id": live["id"]})
    valid = press(live)
    await x.process_event(valid)
    assert await claim(ticket(valid))
    await hass.async_block_till_done()
    bound = dict(data, reply_session=live["reply_session"])
    y.camera_controls.sent(bound, {"state": "showing", "event_seq": 1})
    await hub.catch_up(y, bound)
    assert feedback(b)[-1]["reply_session"] == live["reply_session"] and phases(b)[-1] == "pending"
    stale_timer = visit.timer
    visit.expires = time.monotonic()
    hub._schedule(visit)
    await asyncio.sleep(.02)
    assert stale_timer.cancelled() and live["reply_session"] not in hub.visits
    for n in range(130):
        hub.start(dict(data, id=f"test{n}"), {x.device_id: x, y.device_id: y}, True, False)
    assert len(hub.visits) == 128
    assert all(entry.receipt is None for entry in hub.visits.values())
    print("PASS late peer, timer cleanup and bounded visits")

    folder = Path(hass.config.config_dir)
    shutil.copytree(Path(__file__).parents[2] / "blueprints", folder / "blueprints", dirs_exist_ok=True)
    path = folder / "configuration.yaml"
    cfg = (yaml.safe_load(path.read_text()) if path.is_file() else {}) or {}
    for ent in ("camera.front", "camera.garden"):
        hass.states.async_set(ent, "idle")
    for ent in ("event.door", "event.wall", "event.browse"):
        hass.states.async_set(ent, "unknown")

    record = [{"action": "fixture.record", "data": {
        "source": "{{ tv_device_id }}", "camera": "{{ camera_entity_id }}", "button": "{{ button_id }}"}}]

    def automation(name, layout=None):
        specific = dict(cameras=["camera.front", "camera.garden"], view_mode=layout,
                        feed_1_label="Wait", feed_1_actions=record, feed_2_label="Come in",
                        feed_2_actions=record) if layout else dict(
            camera_entity="camera.front", reply_1="Give me a moment.", reply_1_actions=record,
            reply_speaker="media_player.front", reply_tts="tts.local",
            reply_2_label="Thanks", reply_2_actions=record)
        mode = "wall" if layout else "pip"
        return {"id": name, "alias": name, "use_blueprint": {
            "path": f"herald/doorbell_camera_{mode}.yaml",
            "input": dict(trigger_entity=f"event.{name}", target_tvs=ids, first_reply=True, **specific)}}

    cfg["automation"] = [automation("door"), automation("wall", "wall"), automation("browse", "single")]
    path.write_text(yaml.safe_dump(cfg))
    await hass.services.async_call("automation", "reload", blocking=True)
    await hass.async_block_till_done()
    for auto in cfg["automation"]:
        assert hass.states.is_state("automation." + auto["id"], "on"), auto["id"]

    async def ring(name):
        resource = "cards" if name == "door" else "monitors"
        count = len(a.seen("POST", resource))
        hass.states.async_set("event." + name, datetime.now(UTC).isoformat(timespec="microseconds"),
                              {"event_type": "ding"})
        await hass.async_block_till_done()
        assert len(a.seen("POST", resource)) == count + 1
        doc = a.seen("POST", resource)[-1]
        assert doc["reply_session"] == b.seen("POST", resource)[-1]["reply_session"]
        return doc

    with patch("homeassistant.components.camera.async_get_stream_source", return_value="rtsp://fixture.test/live"):
        doc = await ring("door")
        sample = {"id": doc["id"], "type": "card.button", "device_id": x.device_id,
                  "first_reply": True, "camera_control": True, "camera_offered_at": time.time(),
                  "button": "reply_1", "button_receipt": "h_" + uuid4().hex}
        hass.bus.async_fire("herald_event", sample)
        await hass.async_block_till_done()
        assert not replies and not speech
        u, v = press(doc), press(doc, "reply_2")
        await asyncio.gather(x.process_event(u), y.process_event(v))
        await hass.async_block_till_done()
        assert replies == [{"source": x.device_id, "camera": "camera.front", "button": "reply_1"}], replies
        assert len(speech) == 1 and speech[0]["message"] == "Give me a moment."
        assert phases(a)[-2:] == ["claim", "confirmed"] and "confirmed" in phases(b)
        assert feedback(b)[-1]["room"] == "Living room"
        hass.bus.async_fire("herald_event", dict(sample, button_receipt=u["receipt"]))
        await hass.async_block_till_done()
        assert len(replies) == len(speech) == 1
        again = await ring("door")
        assert again["id"] == doc["id"] and again["reply_session"] != doc["reply_session"]
        await y.process_event(press(again, "reply_2"))
        await hass.async_block_till_done()
        assert len(replies) == 2 and len(speech) == 1 and replies[-1]["source"] == y.device_id
        assert feedback(a)[-1]["room"] == "Another TV"
        print("PASS real doorbell blueprint, one action and TTS, concurrent reply, repeat ring and bus replay")
        for name, mode in (("wall", "wall"), ("browse", "single")):
            doc = await ring(name)
            before = len(replies)
            await x.process_event(press(doc, "feed_1", stream_index=0, mode="wrong"))
            if mode == "single":
                await x.process_event(press(doc, "feed_2", stream_index=0, mode=mode))
                await hass.async_block_till_done()
                assert len(replies) == before
            right = press(doc, "feed_2", stream_index=int(mode == "single"), mode=mode)
            await asyncio.gather(y.process_event(right), x.process_event(press(doc, "feed_1", stream_index=0, mode=mode)))
            await hass.async_block_till_done()
            assert len(replies) == before + 1 and replies[-1]["camera"] == "camera.garden"
            assert phases(b)[-2:] == ["claim", "confirmed"]
        print("PASS wall and per-camera shared reply on real Home Assistant")
        doc = await ring("door")
        with patch.object(y, "request", side_effect=ApiError(error="unavailable")):
            await x.process_event(press(doc, "reply_2"))
            await hass.async_block_till_done()
        assert phases(a)[-2:] == ["claim", "confirmed"] and len(replies) == 5
        doc = await ring("door")
        with patch.object(x, "request", side_effect=TimeoutError):
            await x.process_event(press(doc))
            await hass.async_block_till_done()
        await y.process_event(press(doc, "reply_2"))
        await hass.async_block_till_done()
        assert len(replies) == 5 and len(speech) == 1
        print("PASS an offline peer cannot stop the winner, an ambiguous claim cannot run either action")


run(exercise)
