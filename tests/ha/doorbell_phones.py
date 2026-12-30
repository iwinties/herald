"""One doorbell on two TVs and two phones. The phones are Home Assistant's own phone integration with a local push server."""

import asyncio
from datetime import UTC, datetime
from pathlib import Path
import shutil
import time
from types import SimpleNamespace
from unittest.mock import patch
from uuid import uuid4

from aiohttp import web
import yaml

from fake_herald import action, away, pair, run, until


class Push:
    """Stands in for the push service of the Home Assistant phone apps."""

    def __init__(self):
        self.sent, self.slow = [], {}

    async def start(self):
        app = web.Application()
        app.router.add_post("/{phone}", self.receive)
        self.runner = web.AppRunner(app)
        await self.runner.setup()
        site = web.TCPSite(self.runner, "127.0.0.1", 0)
        await site.start()
        self.port = site._server.sockets[0].getsockname()[1]
        return self

    async def receive(self, request):
        phone = request.match_info["phone"]
        body = await request.json()
        if phone in self.slow:
            await self.slow[phone].wait()
        self.sent.append((phone, body))
        return web.json_response({}, status=201)

    def to(self, phone):
        return [body for name, body in self.sent if name == phone]


async def phone(hass, push, name, manufacturer, user):
    """Register a phone the way its app does."""
    slug = name.lower()
    flow = await hass.config_entries.flow.async_init("mobile_app", context={"source": "registration"}, data={
        "device_id": slug, "app_id": "io.robbie.HomeAssistant", "app_name": "Home Assistant", "app_version": "2026.10",
        "device_name": name, "manufacturer": manufacturer, "model": "Test", "os_name": "Test", "os_version": "18",
        "supports_encryption": False, "webhook_id": uuid4().hex, "user_id": user.id,
        "app_data": {"push_token": "t", "push_url": f"http://127.0.0.1:{push.port}/{slug}"}})
    assert flow["type"] == "create_entry", flow
    await hass.async_block_till_done()
    from homeassistant.helpers import device_registry as dr
    return next(d.id for d in dr.async_get(hass).devices if ("mobile_app", slug) in d.identifiers)


async def exercise(hass, a, b, root):
    from homeassistant.core import Context, callback
    from homeassistant.exceptions import ServiceValidationError
    from homeassistant.helpers import area_registry as ar, device_registry as dr, entity_registry as er
    from custom_components.herald import phones, shared_replies

    # A TV gets 2 s to confirm a press. That limit is not what this test is about, on a busy machine.
    shared_replies.asyncio = SimpleNamespace(**{**vars(asyncio), "timeout": lambda _seconds: asyncio.timeout(30)})

    x, y = [(await pair(hass, tv)).runtime_data for tv in (a, b)]
    ids = [x.device_id, y.device_id]
    dr.async_get(hass).async_update_device(
        x.device_id, area_id=ar.async_get(hass).async_create("Living room").id)
    push = await Push().start()
    sam, kim = [await hass.auth.async_create_user(name) for name in ("Sam", "Kim")]
    apple = await phone(hass, push, "Iphone", "Apple", sam)
    pixel = await phone(hass, push, "Pixel", "Google", kim)
    hub = hass.data["herald"]["shared_replies"]
    hass.states.async_set("camera.front", "idle", {"friendly_name": "Front camera"})
    events, done, speech = [], [], []

    @callback
    def listen(event):
        if event.data.get("type") == "card.button":
            events.append(dict(event.data))

    hass.bus.async_listen("herald_event", listen)

    async def record(call):
        done.append(dict(call.data))

    async def speak(call):
        speech.append(dict(call.data))

    hass.services.async_register("fixture", "record", record)
    hass.services.async_register("tts", "speak", speak)

    def feedback(tv):
        return tv.seen("POST", "buttons/reply")

    def buttons(message):
        return {row["title"]: row["action"] for row in message["data"].get("actions", [])}

    async def tap(message, label, user=None):
        hass.bus.async_fire("mobile_app_notification_action", {"action": buttons(message)[label]},
                            context=Context(user_id=user.id if user else None))
        await hass.async_block_till_done()

    def ticket(event):
        return {"id": event["id"], "device_id": event["device_id"], "button": event["button"],
                "receipt": event["button_receipt"]}

    async def claim(event):
        return (await action(hass, "claim_reply", **ticket(event)))["accepted"]

    async def confirm(event):
        await hass.services.async_call("herald", "confirm_button", {
            "device_id": event["device_id"], "receipt": event["button_receipt"]}, blocking=True)
        await hass.async_block_till_done()

    def press(card, button="wait"):
        return {"type": "card.button", "id": card["id"], "button": button, "seq": time.monotonic_ns(),
                "time": int(time.time() * 1000), "receipt": "h_" + uuid4().hex, "reply_session": card["reply_session"]}

    data = dict(id="front", title="Front Door", video={"camera": "camera.front"}, first_reply=True, device_id=ids,
                camera_controls=[{"id": "wait", "label": "Wait"}, {"id": "wave", "icon": "mdi:hand-wave"}],
                reply_phones=[apple, pixel])

    async def refused(text, **changes):
        try:
            await action(hass, "show_card", **{k: v for k, v in {**data, **changes}.items() if v is not None})
        except ServiceValidationError as exc:
            assert text in str(exc), exc
            return
        raise AssertionError("Expected refusal")

    async def ring(**changes):
        reply = await action(hass, "show_card", **{**data, **changes})
        return reply, push.to("iphone")[-1], push.to("pixel")[-1]

    with patch("homeassistant.components.camera.async_get_stream_source", return_value="rtsp://fixture.test/live"):
        await refused("first_reply", first_reply=None)
        await refused("at least two", device_id=None)
        await refused("camera control", camera_controls=None)
        with patch.dict(x.data, pro=False), patch.dict(y.data, pro=False):
            await refused("Herald Pro")
        assert not push.sent and not a.seen("POST", "cards")
        print("PASS phones need one reply, chosen TVs, a reply button and Pro")

        reply, ios, android = await ring()
        assert list(reply) == [*ids, apple, pixel] and all(r["ok"] for r in reply.values()), reply
        doc = a.seen("POST", "cards")[-1]
        assert not {"reply_phones", "phone_message", "phone_unlock"} & doc.keys()
        for message in (ios, android):
            assert (message["title"], message["message"]) == ("Front Door", "Someone is at the door.")
            assert list(buttons(message)) == ["Wait", "Hand wave"] and message["data"]["tag"] == "herald_front"
            assert not any("authenticationRequired" in row for row in message["data"]["actions"])
        assert ios["data"]["entity_id"] == "camera.front" and "image" not in ios["data"]
        assert ios["data"]["push"] == {"interruption-level": "time-sensitive"}
        assert android["data"]["image"] == "/api/camera_proxy/camera.front"
        assert (android["data"]["ttl"], android["data"]["priority"]) == (0, "high")
        tokens = [*buttons(ios).values(), *buttons(android).values()]
        assert len(set(tokens)) == 4
        print("PASS each phone gets the camera, the replies and its own single-use values")

        for fake in ("wait", "herald_" + "0" * 32, None, 7):
            hass.bus.async_fire("mobile_app_notification_action", {"action": fake})
        await hass.async_block_till_done()
        assert not events
        await tap(ios, "Wait", sam)
        await tap(android, "Hand wave", kim)
        await x.process_event(press(doc))
        await hass.async_block_till_done()
        assert len(events) == 1, events
        won = events[0]
        assert (won["device_id"], won["button"], won["phone"], won["answered_by"]) == (apple, "wait", True, "Sam")
        assert won["first_reply"] and won["camera_control"] and won["camera_offered_at"] <= time.time()
        assert not any(token in str(won) for token in tokens) and "reply_session" not in won
        assert not await claim(dict(won, device_id=pixel)) and not await claim(dict(won, button="wave"))
        assert [await claim(won), await claim(won)] == [True, False]
        await hass.async_block_till_done()
        for tv in (a, b):
            assert [(m["phase"], m["room"]) for m in feedback(tv)] == [("pending", "Sam")]
        await confirm(won)
        for tv in (a, b):
            assert [(m["phase"], m["room"]) for m in feedback(tv)] == [("pending", "Sam"), ("confirmed", "Sam")]
        for name in ("iphone", "pixel"):
            assert len(push.to(name)) == 2
            last = push.to(name)[-1]
            assert last["message"] == "Sam answered: Wait" and "actions" not in last["data"]
            assert last["data"]["tag"] == "herald_front"
        assert push.to("iphone")[-1]["data"]["push"]["sound"] == "none" and push.to("pixel")[-1]["data"]["alert_once"]
        await confirm(won)
        assert len(push.sent) == 4
        print("PASS the first press on a phone wins, TVs name the person, phones drop their buttons")

        # A TV answers. Its area is the name on the phones, or its own name without an area.
        for box, tv, who in ((x, a, "Living room"), (y, b, y.entry.title)):
            _, ios, android = await ring()
            hit = press(tv.seen("POST", "cards")[-1])
            await box.process_event({**hit, "phone": True, "answered_by": "Mallory"})
            assert events[-1]["device_id"] == box.device_id and not {"phone", "answered_by"} & events[-1].keys()
            count = len(events)
            await tap(ios, "Wait", sam)
            assert len(events) == count
            assert await claim(events[-1])
            await confirm(events[-1])
            assert push.to("pixel")[-1]["message"] == f"{who} answered: Wait", push.to("pixel")[-1]
        print("PASS a TV can win too, and it can't pass itself off as a phone")

        # The visit ends: nobody answered, or nobody confirmed. A new ring takes over without a last word.
        _, ios, _ = await ring()
        visit = next(reversed(hub.visits.values()))
        visit.expires = time.monotonic()
        hub._schedule(visit)
        await until(lambda: push.to("pixel")[-1]["message"] == "Nobody answered.")
        count = len(events)
        await tap(ios, "Wait", sam)
        assert len(events) == count
        _, ios, _ = await ring()
        await tap(ios, "Wait")
        assert events[-1]["answered_by"] == "Iphone", "no known user: the phone's own name"
        assert await claim(events[-1])
        visit = next(reversed(hub.visits.values()))
        visit.expires = time.monotonic()
        hub._schedule(visit)
        await until(lambda: "did not confirm" in push.to("pixel")[-1]["message"])
        await until(lambda: "did not confirm" in push.to("iphone")[-1]["message"])
        await confirm(events[-1])
        _, old, _ = await ring()
        count = len(push.sent)
        _, new, _ = await ring(reply_phones=[apple])
        await until(lambda: len(push.sent) == count + 2)
        assert push.to("pixel")[-1]["message"] == "Nobody answered." and buttons(new)
        count = len(events)
        await tap(old, "Wait", sam)
        assert len(events) == count
        await tap(new, "Wait", sam)
        assert len(events) == count + 1
        print("PASS an expired, unconfirmed or replaced ring leaves no working button")

        # The last word on one ring must not land on top of the next one.
        _, ios, _ = await ring(reply_phones=[apple])
        await tap(ios, "Wait", sam)
        assert await claim(events[-1])
        push.slow["iphone"] = asyncio.Event()
        await hass.services.async_call("herald", "confirm_button", {
            "device_id": apple, "receipt": events[-1]["button_receipt"]}, blocking=True)
        job = hass.async_create_task(ring(reply_phones=[apple]))
        await until(lambda: len(hub.visits) and next(reversed(hub.visits.values())).winner is None)
        push.slow.pop("iphone").set()
        await job
        assert push.to("iphone")[-2]["message"] == "Sam answered: Wait" and buttons(push.to("iphone")[-1])
        print("PASS a quick second ring stays on top")

        # TVs that are off, or that Home Assistant has not loaded since it started, hold up no phone.
        cards = len(a.seen("POST", "cards")), len(b.seen("POST", "cards"))
        with away(x) as gone, away(y) as gate:
            count = len(push.sent)
            job = hass.async_create_task(action(hass, "show_card", **data))
            await until(lambda: len(push.sent) == count + 2)
            assert gone.pending or gate.pending, "the TVs have not answered yet"
            await tap(push.to("pixel")[-1], "Wait", kim)
            assert events[-1]["answered_by"] == "Kim" and await claim(events[-1])
            gone.open.set()
            gate.open.set()
            reply = await job
        assert [reply[i]["ok"] for i in (*ids, apple, pixel)] == [False, False, True, True], reply
        boxes = hass.data["herald"]["boxes"]
        with patch.dict(boxes):
            del boxes[y.device_id]
            reply, ios, _ = await ring()
            assert "has not answered" in reply[y.device_id]["error"] and reply[x.device_id]["ok"]
            del boxes[x.device_id]
            await refused("Herald Pro")
            with patch("custom_components.herald.pro.async_household_token", return_value="HRLD1.x.y"):
                reply, ios, _ = await ring()
            assert [reply[i]["ok"] for i in (*ids, apple, pixel)] == [False, False, True, True], reply
            await tap(ios, "Wait", sam)
            assert await claim(events[-1])
            await confirm(events[-1])
            assert push.to("pixel")[-1]["message"] == "Sam answered: Wait"
            await refused("Herald box", device_id=["unknown"])
            # The smallest home: one TV that has not answered since the restart, and one phone.
            with patch("custom_components.herald.pro.async_household_token", return_value="HRLD1.x.y"):
                before = len(push.to("iphone"))
                reply = await action(hass, "show_card", **{**data, "device_id": ids[:1], "reply_phones": [apple]})
                assert [reply[i]["ok"] for i in (ids[0], apple)] == [False, True], reply
                assert len(push.to("iphone")) == before + 1
                # The same when the TV is chosen by its entity.
                named = next(e.entity_id for e in er.async_get(hass).entities.values()
                             if e.device_id == ids[0] and e.domain == "notify" and e.platform == "herald")
                chosen = {k: v for k, v in data.items() if k != "device_id"}
                reply = await action(hass, "show_card", **{**chosen, "entity_id": [named], "reply_phones": [apple]})
                assert [reply[i]["ok"] for i in (ids[0], apple)] == [False, True], reply
                assert len(push.to("iphone")) == before + 2
        assert (len(a.seen("POST", "cards")), len(b.seen("POST", "cards"))) == (cards[0] + 1, cards[1])
        print("PASS phones ring at once while TVs are off or not loaded")

        # A phone that fails or is slow is its own problem.
        push.slow["pixel"] = asyncio.Event()
        with patch.object(phones, "_WAIT", 0.1):
            reply = await action(hass, "show_card", **{**data, "reply_phones": [apple, pixel, "removed"],
                                                       "phone_message": "Ding dong", "phone_unlock": True})
        assert reply[pixel] == {"ok": True, "state": "sending"} == reply[apple] and reply[x.device_id]["ok"], reply
        push.slow.pop("pixel").set()
        await until(lambda: push.to("pixel")[-1]["message"] == "Ding dong")
        assert all(row["authenticationRequired"] for row in push.to("iphone")[-1]["data"]["actions"])
        reply, *_ = await ring(reply_phones=[apple, "removed"])
        assert reply[apple]["ok"] and "takes no" in reply["removed"]["error"], reply
        await hass.async_block_till_done()
        print("PASS a slow or removed phone never holds up a TV")

        # The real blueprints: one TV and a phone are enough, and the reply runs once.
        folder = Path(hass.config.config_dir)
        shutil.copytree(Path(__file__).parents[2] / "blueprints", folder / "blueprints", dirs_exist_ok=True)
        path = folder / "configuration.yaml"
        cfg = (yaml.safe_load(path.read_text()) if path.is_file() else {}) or {}
        for ent in ("camera.garden", "event.door", "event.wall", "event.browse", "event.nobody"):
            hass.states.async_set(ent, "unknown")
        step = [{"action": "fixture.record", "data": {
            "tv": "{{ tv_device_id }}", "camera": "{{ camera_entity_id }}", "by": "{{ answered_by }}"}}]

        def automation(name, layout=None, tvs=ids[:1]):
            own = dict(cameras=["camera.front", "camera.garden"], view_mode=layout, feed_1_label="Wait",
                       feed_1_actions=step, feed_2_label="Come in", feed_2_actions=step) if layout else dict(
                camera_entity="camera.front", reply_1="Give me a moment.", reply_1_label="Wait", reply_1_actions=step,
                reply_speaker="media_player.front", reply_tts="tts.local")
            return {"id": name, "alias": name, "use_blueprint": {
                "path": f"herald/doorbell_camera_{'wall' if layout else 'pip'}.yaml",
                "input": dict(trigger_entity=f"event.{name}", target_tvs=tvs, first_reply=True,
                              reply_phones=[pixel], **own)}}

        cfg["automation"] = [automation("door"), automation("wall", "wall"), automation("browse", "single"),
                             automation("nobody", tvs=[])]
        path.write_text(yaml.safe_dump(cfg))
        await hass.services.async_call("automation", "reload", blocking=True)
        await hass.async_block_till_done()
        for name, label, camera in (("door", "Wait", "camera.front"), ("wall", "Come in", "camera.garden"),
                                    ("browse", "Come in", "camera.garden")):
            count = len(push.to("pixel"))
            hass.states.async_set("event." + name, datetime.now(UTC).isoformat(timespec="microseconds"),
                                  {"event_type": "ding"})
            await hass.async_block_till_done()
            assert len(push.to("pixel")) == count + 1, name
            message = push.to("pixel")[-1]
            await tap(message, label, kim)
            await tap(message, "Wait", kim)
            assert done.pop() == {"tv": x.device_id, "camera": camera, "by": "Kim"} and not done, name
            assert push.to("pixel")[-1]["message"] == f"Kim answered: {label}"
            assert [m["phase"] for m in feedback(a)[-2:]] == ["pending", "confirmed"]
        assert [s["message"] for s in speech] == ["Give me a moment."]
        # Without a chosen TV the message would go to every TV in the house: the automation says so instead.
        count = len(push.sent)
        hass.states.async_set("event.nobody", datetime.now(UTC).isoformat(timespec="microseconds"), {"event_type": "ding"})
        await hass.async_block_till_done()
        assert len(push.sent) == count
        print("PASS both doorbell blueprints run a phone's reply once and name who answered")
    for session in list(hub.visits):
        hub._remove(session)
    await hass.async_block_till_done()
    await push.runner.cleanup()


run(exercise)
