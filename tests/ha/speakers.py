import asyncio
import io
import os
import struct
import sys
import wave
from datetime import datetime, timezone
from pathlib import Path
from unittest.mock import patch

from aiohttp import ClientSession
from fake_herald import action, away, pair, run, step, until


async def exercise(hass, a, b, root, restart):

    boxes = [(await pair(hass, f)).runtime_data for f in (a, b)]
    players = hass.data["cast_fixture"]
    ids = [p.entity_id for p in players]
    flow = await hass.config_entries.flow.async_init(
        "herald", context={"source": "user"}
    )
    flow = await step(hass, flow, {"next_step_id": "speakers"})
    entry = flow["result"]
    mgr = hass.config_entries.options
    flow = await mgr.async_init(entry.entry_id)
    assert flow["step_id"] == "init"
    flow = await mgr.async_configure(flow["flow_id"], {"next_step_id": "speakers"})
    flow = await mgr.async_configure(flow["flow_id"], {"speakers": ids})
    assert flow["step_id"] == "volumes"
    flow = await mgr.async_configure(flow["flow_id"], {e: 44 for e in ids})
    assert flow["step_id"] == "night"
    await mgr.async_configure(
        flow["flow_id"],
        {
            "night_start": "22:00:00",
            "night_end": "07:00:00",
            "speaker_at_night": "always",
        },
    )
    p, q = players
    tts = hass.data["speech_fixture"].entity_id

    async def announce(**fields):
        return await action(
            hass, "announce", message="Fixture voice", tts=tts, **fields
        )

    async def first(**fields):
        return (await announce(speakers=[ids[0]], **fields))[ids[0]]

    assert (await first())["ok"]
    url = next(c[1] for c in p.calls if c[0] == "play_media")
    async with ClientSession() as session:
        async with session.get(url) as response:
            assert response.status == 200
            clip = await response.read()
        async with session.get(url.split("?")[0]) as response:
            assert response.status == 401
    with wave.open(io.BytesIO(clip)) as wav:
        assert wav.getframerate() == 22050 and wav.getnchannels() == 1
        pcm = wav.readframes(wav.getnframes())
    with wave.open(
        str(Path(__file__).resolve().parents[2] / "custom_components/herald/chime.wav")
    ) as wav:
        chime = wav.readframes(wav.getnframes())
    assert pcm.startswith(chime + b"\0" * (4410 * 2))
    voice = pcm[len(chime) + 4410 * 2 :]
    # HA may pad the synthesized second when encoding its media-source response.
    samples = [v[0] for v in struct.iter_unpack("<h", voice)]
    assert 22050 <= len(samples) <= 24500
    early = max(map(abs, samples[:440]))
    middle = max(map(abs, samples[5000:15000]))
    assert samples[0] == 0 and middle > 1000 and early < middle / 2
    print(
        "PASS speakers get the chime and the message as one clip served by Herald's view"
    )
    assert p.calls[0] == ("volume_set", 0.44) and p.calls[-1] == ("volume_set", 0.3)
    print(
        "PASS a speaker's volume is set to its announce volume and restored afterwards"
    )
    p.state_as("playing")
    assert (await first())["skipped"] == "playing" and (await first(urgent=True))["ok"]
    print("PASS a playing speaker is skipped unless the announcement is urgent")
    hass.config_entries.async_update_entry(
        entry, options={**entry.options, "speaker_at_night": "urgent"}
    )
    with patch(
        "custom_components.herald.speakers.dt.now",
        return_value=datetime(2026, 11, 26, 23, tzinfo=timezone.utc),
    ):
        assert (await first())["skipped"] == "quiet hours" and (
            await first(urgent=True)
        )["ok"]
    hass.config_entries.async_update_entry(
        entry, options={**entry.options, "speaker_at_night": "always"}
    )
    print("PASS the night rule keeps speakers quiet unless urgent")
    assert set(await announce()) == {box.device_id for box in boxes} | set(ids)
    assert set(await announce(device_id=boxes[1].device_id, speakers=[ids[1]])) == {
        boxes[1].device_id,
        ids[1],
    }
    print(
        "PASS a call without targets goes to every box and every configured speaker; a call naming targets uses only those"
    )
    await first(request_id="unique")
    n = len(p.calls)
    assert (await first(request_id="unique"))["duplicate"]
    assert len(p.calls) == n
    hass = await restart()
    p, q = hass.data["cast_fixture"]
    assert (await first(request_id="unique"))["duplicate"] and not p.calls
    print(
        "PASS a repeated request_id never plays twice on a speaker, also after a restart"
    )
    p.state_as("off")
    assert (await first())["ok"] and p.calls[-1] == ("turn_off",) and p.state == "off"
    print("PASS a speaker that was off is turned off again afterwards")
    p.fail = True
    res = await announce()
    assert not res[p.entity_id]["ok"] and all(
        res[k]["ok"] for k in [q.entity_id, *(b.device_id for b in boxes)]
    )
    from custom_components.herald.diagnostics import async_get_config_entry_diagnostics
    async def delivery():
        current = hass.config_entries.async_get_entry(entry.entry_id)
        return (await async_get_config_entry_diagnostics(hass, current))["last_announcement"]
    stats = await delivery()
    assert stats["speaker"] == {"targeted": 2, "accepted": 1, "failed": 1, "skipped": 0,
                                "reasons": {"request": {"speaker failed": 1}}, "playback": {"observed": 1}}
    assert stats["tv"]["accepted"] == 2 and not stats["tv"]["playback"]
    job = res[boxes[0].device_id]["job"]
    a.emit("announce.ended", job="unrelated", result="played")
    a.emit("announce.ended", job=job, result="played")
    a.emit("announce.ended", job=job, result="played")
    await until(lambda: hass.data["herald"]["last_announcement"].groups["tv"]["playback"]["played"] > 0)
    assert (await delivery())["tv"]["playback"] == {"played": 1}
    exported = str(await delivery())
    assert all(value not in exported for value in (job, p.entity_id, boxes[0].device_id, "Fixture voice"))
    p.fail = False
    print("PASS partial announcement counts separate observed playback from acceptance")
    print("PASS a failing speaker does not fail the boxes or other speakers")
    file = Path(__file__).resolve().parents[2] / "custom_components/herald/chime.wav"
    sound = root / "media" / "bell.wav"
    sound.write_bytes(file.read_bytes())
    assert (await action(hass, "play_sound", speakers=[p.entity_id], path=str(sound)))[
        p.entity_id
    ]["ok"]
    url = [c[1] for c in p.calls if c[0] == "play_media"][-1]
    async with ClientSession() as session:
        async with session.get(url) as response:
            assert (
                response.status == 200 and await response.read() == sound.read_bytes()
            )
    print("PASS play_sound casts to speakers without the chime")
    n = len(p.calls)
    p.state_as("idle")
    res = await asyncio.gather(*(first() for _ in range(7)))
    assert sum(v.get("skipped") == "busy" for v in res) == 1
    assert (await delivery())["speaker"]["reasons"] == {"request": {"busy": 1}}
    assert [c[0] for c in p.calls[n:]] == [
        "volume_set",
        "play_media",
        "volume_set",
    ] * 6, (
        [c[0] for c in p.calls[n:]],
        [(v.get("stage"), v.get("error"), v.get("skipped")) for v in res],
    )
    print("PASS announcements to one speaker run one at a time with at most 5 waiting")

    entry = next(
        e
        for e in hass.config_entries.async_entries("herald")
        if e.unique_id == "speakers"
    )
    hass.config_entries.async_update_entry(
        entry,
        options={
            **entry.options,
            "volumes": dict(zip(ids, (34, 62))),
            "default_tts": tts,
        },
    )

    async def card(**fields):
        return await action(
            hass, "show_card", title="Cast card", announce=True, **fields
        )

    for player in (p, q):
        player.state_as("idle")
        player.calls.clear()
    result = await card()
    for player, level in ((p, 0.34), (q, 0.62)):
        assert result[player.entity_id]["ok"] and ("volume_set", level) in player.calls
        assert any(call[0] == "play_media" for call in player.calls)
    print("PASS a spoken show_card plays on the configured speakers at their volumes")
    a.flags["viewing_v1"] = True
    await hass.data["herald"]["boxes"][boxes[0].device_id].async_refresh()
    await card(urgent=True)
    assert a.seen("POST", "cards")[-1]["urgent"] is True and a.seen("POST", "cards")[-1]["announce"]["urgent"] is True
    a.flags["viewing_v1"] = False
    await hass.data["herald"]["boxes"][boxes[0].device_id].async_refresh()
    await card(urgent=True)
    assert "urgent" not in a.seen("POST", "cards")[-1]
    print("PASS an urgent spoken card also shows at once on a TV with viewing modes")
    result = await card(chime=False)
    assert result[p.entity_id]["ok"]
    url = [c[1] for c in p.calls if c[0] == "play_media"][-1]
    key = a.seen("POST", "cards")[-1]["announce"]["clip"]
    async with ClientSession() as session, session.get(url) as response:
        assert response.status == 200 and await response.read() == a.clips[key]
    print("PASS chime false also drops the chime on speakers")
    box_ids = [box.device_id for box in boxes]
    for targets, expected in [
        ({"speakers": [ids[1]]}, {ids[1]}),
        ({"device_id": box_ids[0]}, {box_ids[0]}),
        ({"device_id": box_ids[1], "speakers": [ids[0]]}, {box_ids[1], ids[0]}),
        ({}, {*box_ids, *ids}),
    ]:
        counts = [len(f.seen("POST", "cards")) for f in (a, b)] + [
            len(player.calls) for player in (p, q)
        ]
        result = await card(**targets)
        assert set(result) == expected and all(r["ok"] for r in result.values())
        after = [len(f.seen("POST", "cards")) for f in (a, b)] + [
            len(player.calls) for player in (p, q)
        ]
        assert {
            k for k, old, new in zip(box_ids + ids, counts, after) if new > old
        } == expected
    print(
        "PASS speaker-only, box-only, mixed and untargeted spoken show_cards reach exactly their targets"
    )

    live_boxes = hass.data["herald"]["boxes"]
    box_a, box_b = live_boxes[box_ids[0]], live_boxes[box_ids[1]]

    # Per-call Cast volume override (78 and 0) restores prior volume without mutating saved speaker options.
    p.state_as("idle")
    await hass.services.async_call(
        "media_player",
        "volume_set",
        {"entity_id": p.entity_id, "volume_level": 0.3},
        blocking=True,
    )
    saved_options = dict(entry.options)
    saved_volumes = dict(entry.options["volumes"])
    p.calls.clear()
    vol_res = await announce(speakers=[p.entity_id], volume=78)
    assert vol_res[p.entity_id]["ok"] is True, vol_res
    assert p.calls[0] == ("volume_set", 0.78) and p.calls[-1] == ("volume_set", 0.3), p.calls
    assert entry.options == saved_options and entry.options["volumes"] == saved_volumes

    p.calls.clear()
    vol0_res = await announce(speakers=[p.entity_id], volume=0)
    assert vol0_res[p.entity_id]["ok"] is True, vol0_res
    assert p.calls[0] == ("volume_set", 0.0) and p.calls[-1] == ("volume_set", 0.3), p.calls
    assert entry.options == saved_options and entry.options["volumes"] == saved_volumes

    p.calls.clear()
    default_res = await announce(speakers=[p.entity_id])
    assert default_res[p.entity_id]["ok"] is True, default_res
    assert p.calls[0] == ("volume_set", 0.34) and p.calls[-1] == ("volume_set", 0.3), p.calls
    print(
        "PASS announce per-call speaker volume override sets 0.78 and 0.0 and restores prior volume without mutating saved options"
    )

    # Fail-closed inferred Cast privacy across speaking & mixed quiet/speaking TVs.
    a.flags["viewing_v1"] = True
    b.flags["viewing_v1"] = True
    a.viewing.update(mode="normal", selection="normal")
    b.viewing.update(mode="normal", selection="normal")
    gen_quiet = {
        "id": "general",
        "name": "General",
        "builtin": True,
        "style": {},
        "look": "glass",
        "announce": False,
    }
    gen_loud = {**gen_quiet, "announce": True}
    door_loud = {
        "id": "doorbell",
        "name": "Doorbell",
        "builtin": False,
        "style": {},
        "look": "glass",
        "announce": True,
    }
    await box_a.request("PUT", "settings", {"categories": [gen_quiet, door_loud]})
    await box_b.request("PUT", "settings", {"categories": [gen_quiet, door_loud]})
    await box_a.snapshot()
    await box_b.snapshot()
    await box_a.async_refresh()
    await box_b.async_refresh()
    assert box_a.data["viewing_mode"] == "normal" and box_b.data["viewing_mode"] == "normal"
    assert box_a.categories["doorbell"]["announce"] is True and box_b.categories["doorbell"]["announce"] is True

    # 1. Stale cached Normal speaking TV returning skipped: privacy/dnd/quiet suppresses inferred Cast.
    for reason in ("privacy", "dnd", "quiet"):
        p.state_as("idle")
        p.calls.clear()
        a.next["POST", "cards"] = (
            200,
            {
                "ok": True,
                "id": f"skip-{reason}",
                "category": "doorbell",
                "state": "showing",
                "reason": None,
                "announce": {"ok": True, "skipped": reason},
            },
        )
        res = await action(
            hass,
            "show_card",
            device_id=box_a.device_id,
            speakers=[p.entity_id],
            category="doorbell",
            title="Door",
            message=f"Skip {reason}",
        )
        assert res[box_a.device_id]["ok"] is True and res[box_a.device_id]["skipped"] == reason, res
        assert res[p.entity_id]["ok"] is True and res[p.entity_id]["skipped"] == reason, res
        assert not p.calls, (reason, p.calls)

    # 2. Stale cached Normal speaking TV failing/unreachable at delivery suppresses inferred Cast.
    p.state_as("idle")
    p.calls.clear()
    a.next["POST", "cards"] = (503, {"ok": False, "error": "try later"})
    res_down = await action(
        hass,
        "show_card",
        device_id=box_a.device_id,
        speakers=[p.entity_id],
        category="doorbell",
        title="Door",
        message="Unreachable TV",
    )
    assert res_down[box_a.device_id]["ok"] is False, res_down
    assert res_down[p.entity_id]["ok"] is True and res_down[p.entity_id]["skipped"] == "unavailable", res_down
    assert not p.calls, p.calls

    # 3. Multi-TV speaking where one TV accepts speech and the other returns skipped: privacy -> Cast suppressed.
    p.state_as("idle")
    q.state_as("idle")
    p.calls.clear()
    q.calls.clear()
    b.next["POST", "cards"] = (
        200,
        {
            "ok": True,
            "id": "west-priv",
            "category": "doorbell",
            "state": "showing",
            "reason": None,
            "announce": {"ok": True, "skipped": "privacy"},
        },
    )
    res_priv = await action(
        hass, "show_card", category="doorbell", title="Door", message="Privacy suppresses Cast"
    )
    assert res_priv[box_a.device_id]["ok"] is True and res_priv[box_b.device_id]["skipped"] == "privacy", res_priv
    assert res_priv[p.entity_id]["skipped"] == "privacy" and res_priv[q.entity_id]["skipped"] == "privacy", res_priv
    assert not p.calls and not q.calls

    # 4. Mixed multi-TV: quiet TV (West) had stale cached Normal, switched to Guest, returned ordinary
    #    visual {ok:true, category:"general", state:"showing", reason:null} -> fresh GET /v1/status detects
    #    viewing_mode=="guest" and suppresses inferred Cast (skipped:"privacy") with ZERO GET /v1/viewing calls.
    await box_a.request("PUT", "settings", {"categories": [gen_loud]})
    await box_b.request("PUT", "settings", {"categories": [gen_quiet]})
    await box_a.snapshot()
    await box_b.snapshot()
    await box_a.async_refresh()
    await box_b.async_refresh()
    assert box_a.categories["general"]["announce"] is True
    assert box_b.categories["general"]["announce"] is False
    assert box_b.data["viewing_mode"] == "normal"

    # Switch West to Guest directly on the receiver without emitting SSE so HA's cached mode stays stale Normal.
    b.viewing.update(mode="guest", selection="guest")
    assert box_b.data["viewing_mode"] == "normal"
    p.state_as("idle")
    q.state_as("idle")
    p.calls.clear()
    q.calls.clear()
    b_status_before = len(b.seen("GET", "status"))
    res_mixed_guest = await action(
        hass, "show_card", title="General alert", message="Quiet TV is in Guest"
    )
    assert res_mixed_guest[box_a.device_id]["ok"] is True and "job" in res_mixed_guest[box_a.device_id], res_mixed_guest
    assert (
        res_mixed_guest[box_b.device_id]["ok"] is True
        and res_mixed_guest[box_b.device_id]["category"] == "general"
        and res_mixed_guest[box_b.device_id]["state"] == "showing"
        and res_mixed_guest[box_b.device_id]["reason"] is None
    ), res_mixed_guest
    assert len(b.seen("GET", "status")) > b_status_before
    assert not a.seen("GET", "viewing") and not b.seen("GET", "viewing")
    assert res_mixed_guest[p.entity_id]["ok"] is True and res_mixed_guest[p.entity_id]["skipped"] == "privacy", res_mixed_guest
    assert res_mixed_guest[q.entity_id]["ok"] is True and res_mixed_guest[q.entity_id]["skipped"] == "privacy", res_mixed_guest
    assert not p.calls and not q.calls

    # 5. Mixed multi-TV: fresh GET /v1/status on quiet TV fails/unavailable -> inferred Cast suppressed fail-closed.
    b.viewing.update(mode="normal", selection="normal")
    b.next["GET", "status"] = (503, {"ok": False, "error": "try later"})
    p.calls.clear()
    q.calls.clear()
    res_status_fail = await action(
        hass, "show_card", title="General alert", message="Quiet TV status fails"
    )
    assert res_status_fail[box_a.device_id]["ok"] is True and res_status_fail[box_b.device_id]["ok"] is True, res_status_fail
    assert res_status_fail[p.entity_id]["ok"] is True and res_status_fail[p.entity_id]["skipped"] == "unavailable", res_status_fail
    assert res_status_fail[q.entity_id]["ok"] is True and res_status_fail[q.entity_id]["skipped"] == "unavailable", res_status_fail
    assert not p.calls and not q.calls
    assert not a.seen("GET", "viewing") and not b.seen("GET", "viewing")

    # Positive control: when quiet TV fresh GET /v1/status confirms Normal, mixed inferred Cast plays.
    p.state_as("idle")
    q.state_as("idle")
    p.calls.clear()
    q.calls.clear()
    res_mixed_ok = await action(
        hass, "show_card", title="General alert", message="Quiet TV confirmed normal"
    )
    assert all(v["ok"] is True and "skipped" not in v for v in res_mixed_ok.values()), res_mixed_ok
    assert any(c[0] == "play_media" for c in p.calls) and any(c[0] == "play_media" for c in q.calls)

    # 6. Explicit announce=True preserves concurrent Cast behavior even when TVs skip for privacy.
    b.viewing.update(mode="guest", selection="guest")
    a.next["POST", "cards"] = (
        200,
        {
            "ok": True,
            "id": "exp-a",
            "category": "general",
            "state": "showing",
            "reason": None,
            "announce": {"ok": True, "skipped": "privacy"},
        },
    )
    b.next["POST", "cards"] = (
        200,
        {
            "ok": True,
            "id": "exp-b",
            "category": "general",
            "state": "showing",
            "reason": None,
            "announce": {"ok": True, "skipped": "privacy"},
        },
    )
    p.state_as("idle")
    q.state_as("idle")
    p.calls.clear()
    q.calls.clear()
    res_explicit = await action(
        hass, "show_card", title="Explicit spoken", message="Concurrent Cast preserved", announce=True
    )
    assert res_explicit[p.entity_id]["ok"] is True and "skipped" not in res_explicit[p.entity_id], res_explicit
    assert res_explicit[q.entity_id]["ok"] is True and "skipped" not in res_explicit[q.entity_id], res_explicit
    assert any(c[0] == "play_media" for c in p.calls) and any(c[0] == "play_media" for c in q.calls)
    print(
        "PASS fail-closed inferred Cast privacy (skipped/down/mixed quiet-TV Guest and status failure) with zero GET /v1/viewing and explicit announce concurrent"
    )

    # 7. A TV that Home Assistant lists as unavailable and that doesn't answer is not part of the card.
    b.viewing.update(mode="normal", selection="normal")
    targets = dict(device_id=[box_a.device_id, box_b.device_id], speakers=[p.entity_id])

    def played():
        return [c for c in p.calls if c[0] == "play_media"]

    p.state_as("idle")
    p.calls.clear()
    with away(box_b) as gate:  # the quiet TV has no say
        gate.open.set()
        res = await action(hass, "show_card", title="General alert", message="Quiet TV is off", **targets)
    assert list(res) == [box_a.device_id, box_b.device_id, p.entity_id], res
    assert res[box_a.device_id]["ok"] and not res[box_b.device_id]["ok"] and played(), res
    p.state_as("idle")
    p.calls.clear()
    with away(box_a) as gate:  # no TV speaks, so the speaker was never asked to
        gate.open.set()
        res = await action(hass, "show_card", title="General alert", message="Speaking TV is off", **targets)
    assert list(res) == [box_a.device_id, box_b.device_id] and res[box_b.device_id]["ok"], res
    assert not res[box_a.device_id]["ok"] and not played(), res
    # In Guest mode it answers after all: the speaker waits for that and stays quiet.
    p.calls.clear()
    b.viewing.update(mode="guest", selection="guest")
    with away(box_b) as gate:
        a.calls.clear()
        job = hass.async_create_task(
            action(hass, "show_card", title="General alert", message="Guest TV is back", **targets)
        )
        await until(lambda: a.seen("POST", "cards"))
        assert gate.pending and not job.done() and not played()
        gate.back = True
        gate.open.set()
        res = await job
    assert res[box_b.device_id]["ok"] and res[p.entity_id]["skipped"] == "privacy" and not played(), res
    b.viewing.update(mode="normal", selection="normal")
    # An announcement asks every target by name. Neither the speaker nor the other TV waits.
    p.state_as("idle")
    p.calls.clear()
    with away(box_b) as gate:
        a.calls.clear()
        job = hass.async_create_task(announce(**targets))
        await until(lambda: a.seen("POST", "announce") and played())
        assert gate.pending == 1 and not job.done()
        gate.open.set()
        res = await job
    assert res[box_a.device_id]["ok"] and res[p.entity_id]["ok"] and not res[box_b.device_id]["ok"], res
    print("PASS speakers don't wait for an unavailable TV, and it decides about an inferred Cast only if it answers")


if __name__ == "__main__":
    run(exercise, cast=True)
    sys.stdout.flush()
    sys.stderr.flush()
    # CPython 3.14 segfaults in GC at interpreter shutdown after the HA fixtures stop.
    os._exit(0)
