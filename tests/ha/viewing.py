"""Run viewing actions and the published heartbeat blueprint in real offline HA."""

import asyncio
from pathlib import Path
import shutil

import yaml
from homeassistant.core import Context
from homeassistant.exceptions import HomeAssistantError, ServiceValidationError, Unauthorized
from homeassistant.helpers import entity_registry as er
from homeassistant.setup import async_setup_component

from fake_herald import FakeHerald, action, pair, run, until


async def exercise(hass, a, b, root):
    import voluptuous as vol

    for tv in (a, b):
        tv.flags.update(viewing_v1=True)
    east, west = await pair(hass, a), await pair(hass, b)
    x = east.runtime_data.device_id
    y = west.runtime_data.device_id
    owner = await hass.auth.async_create_user("Owner")
    user = await hass.auth.async_create_user("No control", group_ids=[])
    assert owner.is_admin and not user.is_admin
    entities = {e.domain: e.entity_id for e in er.async_entries_for_config_entry(
        er.async_get(hass), east.entry_id)}
    player, presence, selector = "media_player.source", "binary_sensor.room", "input_select.activity"
    hass.states.async_set(player, "playing", {"source": "HDMI 1", "media_title": "private"})
    hass.states.async_set(presence, "on")
    hass.states.async_set(selector, "console")
    mode, context = "set_viewing_mode", "set_viewing_context"

    async def rejected(service, actor=None, **fields):
        try:
            await hass.services.async_call("herald", service, fields, blocking=True, return_response=True,
                                           context=Context(user_id=actor))
        except (ServiceValidationError, Unauthorized, vol.Invalid):
            return
        raise AssertionError(fields)

    for service, payload in ((mode, {"mode": "night"}), (context, {"entities": [player]})):
        await rejected(service, **payload)
        await rejected(service, device_id=[], **payload)
        await rejected(service, device_id=[x, "unpaired"], **payload)
        await rejected(service, user.id, device_id=x, **payload)
        await rejected(service, user.id, entity_id=entities["notify"], **payload)
    for fields in ({"entities": [entities["media_player"]]}, {"entities": [player, player]},
                   {"entities": [selector], "source": "duplicate"}, {"playback": "paused", "ttl_s": True},
                   {"source": "HDMI 1"}, {"withdraw": True, "presence": "present"}, {}):
        await rejected(context, device_id=x, **fields)
    assert all(not t.seen("GET", "viewing") for t in [a, b])
    print("PASS no implicit broadcast, mixed invalid targets, ungranted actors or Herald feedback inputs")

    async def send(service=context, **fields):
        return (await action(hass, service, device_id=x, **fields))[x]

    assert (await action(hass, mode, entity_id=entities["notify"], mode="guest"))[x]["ok"]
    assert (await send(mode, mode="auto"))["status"] == 409
    a.flags["pro"] = False
    assert (await send(mode, mode="normal", exit_guest=True))["ok"]
    assert (await send(mode, mode="night"))["status"] == 402
    a.flags["pro"] = True
    assert (await send(mode, mode="auto"))["ok"]
    assert not b.seen("GET", "viewing")
    assert (await send(playback="paused"))["status"] == 409
    a.viewing["publisher"] = "other"
    assert (await send(link=True, playback="paused"))["status"] == 409
    assert not a.seen("PUT", "viewing/publisher")
    a.viewing["publisher"] = "none"
    before = a.viewing["context_epoch"]
    reply = await send(link=True, entities=[player, presence, selector])
    assert reply["context_active"] and "context_epoch" not in reply
    epoch = a.viewing["context_epoch"]
    assert epoch != before
    posts = lambda: a.seen("POST", "viewing/context")
    assert posts() == [dict(epoch=epoch, seq=1, ttl_s=60, source="console", playback="playing", presence="present")]
    print("PASS only selected TV, deliberate Free Guest exit, no publisher takeover, post-link epoch and minimal state")
    await asyncio.gather(send(playback="playing"), send(playback="paused"))
    assert [p["seq"] for p in posts()] == [1, 2, 3]
    a.next["POST", "viewing/context"] = (409, {"ok": False, "error": "stale context"})
    assert (await send(source="console"))["status"] == 409
    assert len(posts()) == 4
    a.viewing.update(last_seq=14, context_epoch="e" * 32)
    assert (await send(entities=[player], source_match="HDMI 1", ttl_s=30))["ok"]
    assert posts()[-1] == dict(epoch="e" * 32, seq=15, ttl_s=30, playback="playing", source="console")
    hass.states.async_set(player, "unavailable")
    assert not (await send(entities=[player]))["context_active"]
    assert a.seen("DELETE", "viewing/context")[-1] == {"epoch": "e" * 32}
    hass.states.async_set(player, "buffering")
    assert (await send(entities=[player, presence]))["context_active"] and "playback" not in posts()[-1]
    assert (await send(withdraw=True))["ok"]
    print("PASS serialized snapshots, no stale retry, re-read on reconnect, unavailable withdraws and buffering is unknown")

    assert (await send("show_card", title="Laundry", delivery="on_pause", wait_s=50, urgent=True))["ok"]
    payload = a.seen("POST", "cards")[-1]
    assert payload["urgent"] and payload["wait_s"] == 50 and payload["delivery"] == "on_pause"
    for options in ({"wait_s": 10}, {"delivery": "on_pause", "buttons": [{"id": "a"}]},
                    {"delivery": "on_pause", "announce": True}, {"delivery": "next_available", "video": {"url": "rtsp://fixture.test"}}):
        await rejected("show_card", device_id=x, title="No hold", **options)
    assert not b.seen("POST", "cards") and len(a.seen("POST", "cards")) == 1
    print("PASS wait limits, urgent forwarding and non-deferrable actions fail before media work")

    directory = Path(hass.config.config_dir)
    folder = directory / "blueprints/automation/herald"
    folder.mkdir(parents=True, exist_ok=True)
    shutil.copy2(Path(__file__).parents[2] / "blueprints/automation/herald/viewing_mode.yaml", folder)
    config_path = directory / "configuration.yaml"
    config = yaml.safe_load(config_path.read_text()) if config_path.exists() else {}
    config["automation"] = [{"id": "viewing", "alias": "Viewing",
                             "use_blueprint": {"path": "herald/viewing_mode.yaml", "input": {
                                 "target_tvs": [x], "sources": [player, presence], "ttl_s": 10,
                                 "source_match": "HDMI 1", "source_key": " "}}}]
    config_path.write_text(yaml.safe_dump(config))
    if "automation" in hass.config.components:
        await hass.services.async_call("automation", "reload", blocking=True)
    else:
        assert await async_setup_component(hass, "automation", config)
    await hass.async_block_till_done()
    assert hass.states.is_state("automation.viewing", "on")
    hass.states.async_set(player, "paused", {"source": "HDMI 1"})
    await until(lambda: posts()[-1].get("playback") == "paused")
    assert posts()[-1]["source"] == "console"
    hass.states.async_set(presence, "off")
    await until(lambda: posts()[-1].get("presence") == "away")
    count = len(posts())
    await until(lambda: len(posts()) > count, timeout=7)
    assert posts()[-1]["ttl_s"] == 10 and not b.seen("GET", "viewing")
    await hass.services.async_call("automation", "turn_off", {"entity_id": "automation.viewing"}, blocking=True)
    await hass.async_block_till_done()
    epoch = a.viewing["context_epoch"]
    assert await hass.config_entries.async_unload(east.entry_id)
    assert a.seen("DELETE", "viewing/context")[-1] == {"epoch": epoch}
    assert not a.viewing["context_active"]
    assert await hass.config_entries.async_setup(east.entry_id)
    assert (await send(entities=[player]))["ok"] and posts()[-1]["seq"] == 1
    a.authenticated = False
    count = len(posts())
    assert (await send(entities=[player]))["status"] == 401 and east.runtime_data.auth_failed
    assert len(posts()) == count
    print("PASS real blueprint change and half-TTL heartbeat, unload, restart, authentication loss and second TV isolation")

    # Dynamic capability discovery (viewing_v1 & speaker outputs), Auto vs effective mode, and Guest lock on select.
    den = await FakeHerald("Den").start()
    try:
        den.flags["outputs"] = ["tv"]  # TV-only and no viewing_v1 initially.
        den_entry = await pair(hass, den)
        den_box = den_entry.runtime_data
        reg = er.async_get(hass)

        def den_entries():
            return er.async_entries_for_config_entry(reg, den_entry.entry_id)

        assert not den.seen("GET", "viewing")
        assert float(hass.states.get("number.den_announcement_volume").state) == 70.0
        assert hass.states.get("switch.den_announcement_chime").state == "on"
        for absent in (
            "sensor.den_viewing_mode",
            "select.den_viewing_mode",
            "number.den_speaker_volume",
            "select.den_speaker_at_night",
        ):
            assert hass.states.get(absent) is None, absent
            assert reg.async_get(absent) is None, absent

        # 1. Late viewing_v1 arrival creates sensor & select without duplicates across refresh/reload,
        #    zero unsolicited GET /v1/viewing calls, and unavailable when capability disappears.
        den.flags["viewing_v1"] = True
        await den_box.async_refresh()
        await hass.async_block_till_done()
        assert not den.seen("GET", "viewing")
        s_mode = hass.states.get("sensor.den_viewing_mode")
        sel_mode = hass.states.get("select.den_viewing_mode")
        assert s_mode is not None and s_mode.state == "normal", s_mode
        assert s_mode.attributes["source"] == "default" and s_mode.attributes["selection"] == "normal", s_mode.attributes
        assert sel_mode is not None and sel_mode.state == "normal", sel_mode

        # Repeated refreshes + full entry reload must never create duplicates or poll GET /v1/viewing.
        await den_box.async_refresh()
        await den_box.async_refresh()
        assert await hass.config_entries.async_reload(den_entry.entry_id) is True
        den_box = den_entry.runtime_data
        await hass.async_block_till_done()
        viewing_eids = [e.entity_id for e in den_entries() if e.unique_id.endswith("_viewing_mode")]
        assert set(viewing_eids) == {"sensor.den_viewing_mode", "select.den_viewing_mode"} and len(viewing_eids) == 2, viewing_eids
        assert not den.seen("GET", "viewing")

        # Capability disappearance marks both viewing entities unavailable; re-appearance restores them.
        den.flags["viewing_v1"] = False
        await den_box.async_refresh()
        await hass.async_block_till_done()
        assert hass.states.get("sensor.den_viewing_mode").state == "unavailable"
        assert hass.states.get("select.den_viewing_mode").state == "unavailable"
        den.flags["viewing_v1"] = True
        await den_box.async_refresh()
        await hass.async_block_till_done()
        assert hass.states.get("sensor.den_viewing_mode").state == "normal"
        assert hass.states.get("select.den_viewing_mode").state == "normal"
        assert len([e for e in den_entries() if e.unique_id.endswith("_viewing_mode")]) == 2
        assert not den.seen("GET", "viewing")
        print("PASS viewing_v1 dynamic discovery creates sensor and select without duplicates, handles disappearance, and never polls GET /v1/viewing")

        # 2. Selecting "auto" from "normal" (via select entity AND via herald.set_viewing_mode) sets
        #    select == "auto" while sensor stays "normal" with ZERO viewing.changed SSE events.
        vc_events = lambda: [e for e in den.events if e["type"] == "viewing.changed"]
        assert not vc_events()
        await hass.services.async_call(
            "select",
            "select_option",
            {"entity_id": "select.den_viewing_mode", "option": "auto"},
            blocking=True,
        )
        await hass.async_block_till_done()
        assert hass.states.get("select.den_viewing_mode").state == "auto"
        assert hass.states.get("sensor.den_viewing_mode").state == "normal"
        assert hass.states.get("sensor.den_viewing_mode").attributes["selection"] == "auto"
        assert hass.states.get("sensor.den_viewing_mode").attributes["source"] == "default"
        assert not vc_events(), vc_events()

        await hass.services.async_call(
            "select",
            "select_option",
            {"entity_id": "select.den_viewing_mode", "option": "normal"},
            blocking=True,
        )
        await hass.async_block_till_done()
        assert hass.states.get("select.den_viewing_mode").state == "normal"
        assert hass.states.get("sensor.den_viewing_mode").state == "normal"
        assert not vc_events(), vc_events()

        auto_res = (await action(hass, "set_viewing_mode", device_id=den_box.device_id, mode="auto"))[den_box.device_id]
        assert auto_res["ok"] is True and auto_res["mode"] == "normal" and auto_res["selection"] == "auto", auto_res
        await until(lambda: hass.states.get("select.den_viewing_mode").state == "auto")
        assert hass.states.get("sensor.den_viewing_mode").state == "normal"
        assert hass.states.get("sensor.den_viewing_mode").attributes["selection"] == "auto"
        assert hass.states.get("sensor.den_viewing_mode").attributes["source"] == "default"
        assert not vc_events(), vc_events()
        print("PASS selecting auto from normal via select entity and set_viewing_mode keeps sensor normal with zero viewing.changed SSE events")

        # 3. Guest lock on select refuses jumping guest -> cinema/auto while allowing explicit normal exit.
        await hass.services.async_call(
            "select",
            "select_option",
            {"entity_id": "select.den_viewing_mode", "option": "guest"},
            blocking=True,
        )
        await hass.async_block_till_done()
        assert hass.states.get("select.den_viewing_mode").state == "guest"
        assert hass.states.get("sensor.den_viewing_mode").state == "guest"
        for blocked_opt in ("cinema", "auto", "night"):
            try:
                await hass.services.async_call(
                    "select",
                    "select_option",
                    {"entity_id": "select.den_viewing_mode", "option": blocked_opt},
                    blocking=True,
                )
            except HomeAssistantError:
                pass
            else:
                raise AssertionError(f"Guest lock on select must refuse jumping to {blocked_opt}")
            assert den.viewing["mode"] == "guest" and den.viewing["selection"] == "guest"
            assert hass.states.get("select.den_viewing_mode").state == "guest"

        await hass.services.async_call(
            "select",
            "select_option",
            {"entity_id": "select.den_viewing_mode", "option": "normal"},
            blocking=True,
        )
        await hass.async_block_till_done()
        assert hass.states.get("select.den_viewing_mode").state == "normal"
        assert hass.states.get("sensor.den_viewing_mode").state == "normal"
        print("PASS Guest lock on viewing_mode select refuses cinema/auto jumps while allowing explicit normal exit")

        # 4. Speaker-only entities stay absent on TV-only boxes and dynamically appear when "speaker" arrives.
        assert hass.states.get("number.den_speaker_volume") is None
        assert hass.states.get("select.den_speaker_at_night") is None
        den.flags["outputs"] = ["tv", "speaker"]
        await den_box.async_refresh()
        await hass.async_block_till_done()
        assert float(hass.states.get("number.den_speaker_volume").state) == 50.0
        assert hass.states.get("select.den_speaker_at_night").state == "urgent"
        await hass.services.async_call(
            "number",
            "set_value",
            {"entity_id": "number.den_speaker_volume", "value": 65},
            blocking=True,
        )
        await hass.services.async_call(
            "select",
            "select_option",
            {"entity_id": "select.den_speaker_at_night", "option": "never"},
            blocking=True,
        )
        assert float(hass.states.get("number.den_speaker_volume").state) == 65.0
        assert hass.states.get("select.den_speaker_at_night").state == "never"

        await den_box.async_refresh()
        assert await hass.config_entries.async_reload(den_entry.entry_id) is True
        den_box = den_entry.runtime_data
        await hass.async_block_till_done()
        sp_vol_eids = [e.entity_id for e in den_entries() if e.unique_id.endswith("_speaker_volume")]
        sp_night_eids = [e.entity_id for e in den_entries() if e.unique_id.endswith("_speaker_at_night")]
        assert sp_vol_eids == ["number.den_speaker_volume"], sp_vol_eids
        assert sp_night_eids == ["select.den_speaker_at_night"], sp_night_eids

        den.flags["outputs"] = ["tv"]
        await den_box.async_refresh()
        await hass.async_block_till_done()
        assert hass.states.get("number.den_speaker_volume").state == "unavailable"
        assert hass.states.get("select.den_speaker_at_night").state == "unavailable"
        assert not b.seen("GET", "viewing")
        assert await hass.config_entries.async_unload(den_entry.entry_id) is True
        print("PASS speaker-only entities stay absent on TV-only boxes, appear on speaker output without duplicates, and become unavailable when removed")
    finally:
        await den.close()


run(exercise)
