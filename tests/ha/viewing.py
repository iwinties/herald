"""Run viewing actions and the published heartbeat blueprint in real offline HA."""

import asyncio
from pathlib import Path
import shutil

import yaml
from homeassistant.core import Context
from homeassistant.exceptions import ServiceValidationError, Unauthorized
from homeassistant.helpers import entity_registry as er
from homeassistant.setup import async_setup_component

from fake_herald import action, pair, run, until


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
                                 "source_match": "HDMI 1"}}}]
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


run(exercise)
