import asyncio
import os
import sys
import time

from fake_herald import pair, run, until


async def exercise(hass, a, b, root):
    # Old events must already be behind the first cursor when the entity loads.
    a.emit("card.button", id="historical", button="go")
    box = (await pair(hass, a)).runtime_data
    await pair(hass, b)
    observed = []
    from homeassistant.core import callback

    @callback
    def receive(event):
        if event.data["device_id"] == box.device_id:
            observed.append(event.data)

    hass.bus.async_listen("herald_event", receive)

    def state(domain, suffix):
        return hass.states.get(f"{domain}.east_{suffix}")

    a.emit("sound", playing=True)
    a.emit("screen", on=False)
    await until(
        lambda: (
            state("binary_sensor", "sound_playing").state == "on"
            and state("binary_sensor", "screen_on").state == "off"
        )
    )
    print("PASS events update sound_playing and screen_on at once")
    from homeassistant.loader import async_get_integration

    latest = str((await async_get_integration(hass, "herald")).version)
    update = state("update", "herald_app")
    assert update.state == "on"
    assert update.attributes["installed_version"] == "0.3.0"
    assert update.attributes["latest_version"] == latest
    assert (
        update.attributes["release_url"]
        == f"https://github.com/iwinties/herald/releases/tag/v{latest}"
    )
    a.version = latest
    await box.async_refresh()
    await until(lambda: state("update", "herald_app").state == "off")
    print("PASS the update entity compares the TV app with the integration")
    from custom_components.herald import const as herald_const
    from custom_components.herald.diagnostics import receiver_status
    from homeassistant.helpers import issue_registry as ir

    report = receiver_status(
        {"last_stop": {"reason": "low memory", "at": 5, "restart": "watchdog"}}
    )
    assert report["last_stop"] == {"reason": "low memory", "restart": "watchdog"}
    report = receiver_status({"last_stop": {"reason": "x", "restart": "open"}})
    assert report["last_stop"] == {"reason": "other", "restart": "open"}
    print("PASS diagnostics report the last stop reason and restart cause")
    await box.async_refresh()
    herald_const.NOT_RECEIVING_AFTER = 0
    try:
        a.next["GET", "status"] = (500, {"ok": False, "error": "request failed"})
        await box.async_refresh()
        issue = ir.async_get(hass).async_get_issue("herald", box.issue_id())
        assert issue is not None and issue.translation_key == "not_receiving"
        await box.async_refresh()
        assert ir.async_get(hass).async_get_issue("herald", box.issue_id()) is None
    finally:
        herald_const.NOT_RECEIVING_AFTER = 900
    print("PASS a TV that stops answering while on raises a repair that clears when it answers")
    a.emit("card.button", id="new", button="ok")
    await until(
        lambda: state("event", "button").attributes.get("event_type") == "button"
    )
    assert state("event", "button").attributes["card"] == "new"
    assert [e["id"] for e in observed if e["type"] == "card.button"] == ["new"]
    print("PASS a button event fires herald_event and changes the event entity's state")
    a.emit("card.button", id="cams", button="cycle_mode", mode="wall", stream_index=1)
    await until(lambda: state("event", "button").attributes.get("card") == "cams")
    attrs = state("event", "button").attributes
    assert (attrs["button"], attrs["mode"], attrs["stream_index"]) == ("cycle_mode", "wall", 1), attrs
    print("PASS a monitor button event entity carries the monitor's mode and feed")
    assert state("binary_sensor","screen_on").attributes["chip_actions_v1"] is True
    for flag in (None, False):
        if flag is None:
            del a.flags["chip_actions_v1"]
        else:
            a.flags["chip_actions_v1"] = flag
        await box.async_refresh()
        assert state("binary_sensor","screen_on").attributes["chip_actions_v1"] is False
    a.flags["chip_actions_v1"] = True
    a.emit("chip.button", id="old-load", button="done", time=int(time.time()*1000)-31000)
    a.emit("chip.button", id="load", button="done", occurrence="load-203")
    await until(lambda: any(e.get("id") == "load" for e in observed))
    receipt, = [e for e in observed if e["type"] == "chip.button"]
    assert (receipt["button"],receipt["occurrence"],receipt["entry_id"],receipt["device_id"]) == (
        "done","load-203",box.entry.entry_id,box.device_id)
    assert isinstance(receipt["seq"],int) and state("event","button").attributes["card"] == "cams"
    print("PASS only fresh chip actions reach the HA bus with TV identity and leave the card button entity alone")
    from custom_components.herald.diagnostics import async_get_config_entry_diagnostics

    async def report():
        return await async_get_config_entry_diagnostics(hass, box.entry)

    # Older receivers also supply enough to join the observations without another request.
    a.emit("card.shown", id="private-feed", ms=17)
    a.emit("card.media", id="private-feed", kind="image", state="shown", ms=32)
    a.emit("card.media", id="private-feed", kind="video", state="playing", ms=1200)
    a.emit("card.ended", id="private-feed", reason="expired")
    a.emit("card.shown", id="private-unrelated", ms=3)
    await until(lambda: box.data["last_card"].get("id") == "private-unrelated")
    await box.async_refresh()
    calls = len(a.calls)
    exported = await report()
    assert calls == len(a.calls)
    assert exported["status"]["last_camera"] == {
        "state": "ended", "reason": "expired", "display_ms": 17, "still_ms": 32,
        "first_frame_ms": 1200, "playback": "playing",
    }
    assert "private-" not in str(exported)
    assert exported["connection"]["last_status_age_s"] <= 1
    before = box.health.events_at
    a.next["GET", "events"] = (200, {"ok": True, "stream": a.stream, "gap": False, "reset": False,
                                    "seq": a.events[-1]["seq"], "events": []})
    a.wake.set()
    a.wake = asyncio.Event()
    await until(lambda: ("GET", "events") not in a.next and box.health.events_at > before)
    print("PASS expired legacy camera retains all three timings and idle polls count as fresh")
    a.emit("card.shown", id="private-failing", ms=5)
    a.emit("card.media", id="private-failing", kind="video", state="failed", ms=900, failure="host")
    await until(lambda: (box.camera_events.last or {}).get("failure") == "host")
    camera = (await report())["status"]["last_camera"]
    assert (camera["playback"], camera["failure"], camera["failure_ms"]) == ("failed_before_frame", "host", 900), camera
    a.emit("card.shown", id="private-odd", ms=6)
    a.emit("card.media", id="private-odd", kind="video", state="failed", ms=901, failure="private detail")
    await until(lambda: (box.camera_events.last or {}).get("failure_ms") == 901)
    assert (await report())["status"]["last_camera"]["failure"] == "other"
    assert "private-" not in str(await report()) and "private detail" not in str(await report())
    print("PASS a camera failure reason reaches diagnostics, and an unknown one reads other")

    for flag in ("gap", "reset"):
        before = len(a.seen("GET", "status"))
        a.next["GET", "events"] = (
            200,
            {
                "ok": True,
                "stream": a.stream,
                "gap": flag == "gap",
                "reset": flag == "reset",
                "seq": 0,
                "events": [],
            },
        )
        a.emit("screen", on=True)
        await until(lambda: len(a.seen("GET", "status")) > before)
    print("PASS a gap or reset refreshes status")
    before = len(a.seen("GET", "status"))
    a.restart()
    await until(lambda: box.data["stream"] == a.stream)
    assert len(a.seen("GET", "status")) > before
    a.emit("card.button", id="after-restart", button="yes")
    await until(
        lambda: state("event", "button").attributes.get("card") == "after-restart"
    )
    counts = (await report())["connection"]["since_load"]
    assert (await report())["connection"]["last_resync_age_s"] <= 2
    assert counts["gaps"] >= 1 and counts["resets"] >= 1 and counts["receiver_restarts"] == 1
    assert "last_camera" not in (await report())["status"]
    assert any(e["type"] == "receiver.started" for e in observed), "automations hear about a new receiver run"
    print("PASS a new stream id resets the cursor and fires receiver.started")
    for kind, fields in [
        ("card.button", {"button": "x"}),
        ("card.ended", {"reason": "dismissed"}),
    ]:
        a.emit(kind, id="stale-" + kind, time=int(time.time() * 1000) - 31000, **fields)
        await until(lambda: box.data["last_card"].get("id") == "stale-" + kind)
    assert state("event", "button").attributes["card"] == "after-restart"
    assert all(not e.get("id", "").startswith("stale") for e in observed)
    print("PASS stale button events are dropped in every batch")
    a.next["GET", "events"] = (500, {"ok": False})
    a.emit("screen", on=True)
    await until(lambda: ("GET", "events") not in a.next)
    await until(lambda: box.health.backoff == 5)
    assert (await report())["connection"]["listener_backoff_s"] == 5
    start = time.monotonic()
    a.emit("card.button", id="recovered", button="y")
    await until(lambda: state("event", "button").attributes.get("card") == "recovered")
    assert time.monotonic() - start >= 4.8
    health = (await report())["connection"]
    assert health["listener_backoff_s"] == 0 and health["since_load"]["recoveries"] == 1
    assert health["last_recovery_age_s"] <= 2
    print("PASS a lost connection backs off and recovers")
    for i in range(4):
        a.settings["device"]["name"] = str(i)
        a.emit("settings.changed", revision=i + 2)
        await until(lambda: box.snapshots[-1]["settings"]["device"]["name"] == str(i))
    old = [s["id"] for s in box.snapshots]
    a.settings["revision"] += 1
    a.emit("settings.changed", revision=20)
    await until(lambda: any(e.get("revision") == 20 for e in observed))
    assert (
        len(old) == 3
        and [s["id"] for s in box.snapshots] == old
        and await box.store.async_load() == box.snapshots
    )
    print(
        "PASS settings.changed stores a snapshot, keeps three and skips identical ones"
    )
    await hass.services.async_call(
        "notify",
        "send_message",
        {"entity_id": "notify.east_notify", "title": "Header", "message": "Body"},
        blocking=True,
    )
    assert a.seen("POST", "cards")[-1] == {
        "title": "Header",
        "message": "Body",
        "category": "general",
    }
    print("PASS the notify entity shows a general card with its title")


if __name__ == "__main__":
    run(exercise)
    sys.stdout.flush()
    sys.stderr.flush()
    # CPython 3.14 segfaults in GC at interpreter shutdown after the HA fixtures stop.
    os._exit(0)
