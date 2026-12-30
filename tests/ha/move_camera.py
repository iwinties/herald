"""The camera on one TV moves to another TV: only an open one, and it closes here only once it shows there."""

import asyncio
from unittest.mock import patch

from fake_herald import action, away, pair, run


async def exercise(hass, a, b, root):
    from homeassistant.exceptions import ServiceValidationError
    from custom_components.herald import herald_actions, tv_power

    x, y = [(await pair(hass, tv)).runtime_data for tv in (a, b)]
    here, there = x.device_id, y.device_id
    for name in ("front", "garden", "yard"):
        hass.states.async_set("camera." + name, "idle")

    async def move(source=here, target=there):
        return await action(hass, "move_camera", device_id=source, to_device_id=target)

    async def refused(text, **kw):
        try:
            await move(**kw)
        except ServiceValidationError as exc:
            assert text in str(exc), exc
            return
        raise AssertionError("Expected refusal")

    def views(tv):
        return tv.seen("POST", "monitors")

    with patch("homeassistant.components.camera.async_get_stream_source",
               side_effect=lambda _hass, entity: f"rtsp://fixture.test/{entity}"):
        await refused("No camera to move")
        await refused("different TV", target=here)
        await refused("two connected", target="gone")
        await action(hass, "show_card", id="note", title="Hello", device_id=here)
        await action(hass, "show_monitor", id="pinned", visibility="hud", streams=["camera.yard"], device_id=here)
        await refused("No camera to move")

        # A doorbell card with replies becomes a plain view. Its replies, sound and timer stay behind.
        await action(hass, "show_card", id="door", title="Front Door", look="glass", device_id=here,
                     video={"camera": "camera.front", "crop": {"x": 20, "y": 50, "zoom": 150}},
                     camera_controls=[{"id": "wait", "label": "Wait"}],
                     style={"duration": 30, "sound": "chime", "audio_focus": "pause", "video_sound": True})
        with patch.dict(x.data, pro=False):
            await refused("Herald Pro")
        assert not views(b) and "door" in a.cards
        assert await move() == {"id": "moved_camera", "from": here, "to": there}
        doc = views(b)[-1]
        assert (doc["id"], doc["title"], doc["look"], doc["category"]) == ("moved_camera", "Front Door", "glass", "camera")
        assert doc["streams"][0]["url"] == "rtsp://fixture.test/camera.front"
        assert doc["streams"][0]["crop"] == {"x": 20, "y": 50, "zoom": 150}
        assert [button["action"] for button in doc["buttons"]] == ["expand", "dismiss"]
        assert doc["style"] == {"sound": "none", "video_sound": True}, doc["style"]
        assert "door" not in a.cards and "pinned" in a.cards and "moved_camera" in b.cards
        await refused("No camera to move")
        print("PASS an open camera moves as a plain view, and only that one closes here")

        # And back again, with several cameras. The other TV starts on the one that was selected.
        await action(hass, "show_monitor", id="house", mode="rotate", interval=10, device_id=there,
                     streams=["camera.front", {"camera": "camera.garden"}], urls=["rtsp://fixture.test/direct"],
                     buttons=[{"id": "expand", "label": "Expand", "action": "expand"},
                              {"id": "dismiss", "label": "Dismiss", "action": "dismiss"}])
        b.flags["active_monitors"] = [{"id": "house", "state": "showing", "mode": "rotate", "stream_index": 1,
                                       "stream_count": 3}]
        await move(there, here)
        doc = views(a)[-1]
        assert [s["url"].rsplit("/", 1)[1] for s in doc["streams"]] == ["camera.garden", "direct", "camera.front"]
        assert (doc["mode"], doc["interval"]) == ("rotate", 10) and "house" not in b.cards
        # The older one is the newest that is still open there.
        await move(there, here)
        assert "moved_camera" not in b.cards and views(a)[-1]["title"] == "Front Door"
        print("PASS a rotating view keeps its place, and the newest open camera goes first")

        # It never closes here before it shows there.
        with away(y) as gate:
            gate.open.set()
            await refused("off")
            assert "moved_camera" in a.cards
            with patch.object(tv_power, "can_turn_on", return_value=True), \
                 patch.object(y.power, "async_ready", side_effect=tv_power.PowerError("no answer")):
                await refused("It stays where it was")
        assert "moved_camera" in a.cards
        with patch.dict(y.data, screen_on=False), patch.object(tv_power, "can_turn_on", return_value=True), \
             patch.object(y.power, "async_ready", return_value=None) as ready:
            await move()
        assert ready.await_count == 1 and "moved_camera" in b.cards and "moved_camera" not in a.cards
        print("PASS a TV that is off or can't show it leaves the camera where it was")

        # A Look that only the first TV has falls back. Two quick presses move it once.
        await action(hass, "show_monitor", id="yard", streams=["camera.yard"], device_id=here)
        x.cameras.requests["yard"]["look"] = "look_only_here"
        count = len(views(b))
        results = await asyncio.gather(move(), move(), return_exceptions=True)
        assert [isinstance(result, ServiceValidationError) for result in results] == [False, True], results
        assert len(views(b)) == count + 1 and views(b)[-1]["look"] == "viewport", views(b)[-1]
        print("PASS a missing Look and a double press")

        # A doorbell card that speaks is answered before it shows. It is still the newest camera there.
        await action(hass, "show_monitor", id="older", title="Older", streams=["camera.yard"], device_id=here)
        await action(hass, "show_card", id="talk", title="Somebody is there", message="Hello", announce=True,
                     tts=hass.data["speech_fixture"].entity_id, video={"camera": "camera.front"}, device_id=here)
        await move()
        assert views(b)[-1]["title"] == "Somebody is there" and "talk" not in a.cards and "older" in a.cards
        await action(hass, "clear_card", id="older", device_id=here)
        print("PASS a camera card that speaks moves before an older one")

        # From a tile, a remote key or an ADB button.
        value = f"move_camera:{there}"
        assert (value, f"Move the camera to {y.entry.title} (Pro)") in herald_actions.choices(x)
        assert not any(option == value for option, _ in herald_actions.choices(y)), "never to the TV itself"
        await action(hass, "show_monitor", id="yard", streams=["camera.yard"], device_id=here)
        assert await herald_actions.run(x, value) and "yard" not in a.cards
        assert not await herald_actions.run(x, value), "nothing left to move"
        with patch.dict(hass.data["herald"]["boxes"]):
            del hass.data["herald"]["boxes"][there]
            assert (value, f"Move the camera to {y.entry.title} (Pro)") in herald_actions.choices(x, value)
        print("PASS a tile or remote key moves the camera")
        for n in range(20):
            await action(hass, "show_monitor", id=f"m{n}", streams=["camera.yard"], device_id=here)
        assert len(x.cameras.requests) == 16


run(exercise)
