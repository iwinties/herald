import io
import ipaddress
import json
import logging
import os
import sys
import time

from copy import deepcopy
from pathlib import Path
from types import SimpleNamespace
from contextlib import AsyncExitStack
from unittest.mock import patch

from fake_herald import FakeHerald, begin, broken_storage, pair, run, step, until
from homeassistant import loader
from homeassistant.core import callback
from homeassistant.helpers import issue_registry, translation
from homeassistant.helpers.service_info.zeroconf import ZeroconfServiceInfo


def discovery(box, identity=None, api="2"):
    ip = ipaddress.ip_address("127.0.0.1")
    return ZeroconfServiceInfo(
        ip_address=ip,
        ip_addresses=[ip],
        port=box.port,
        hostname=box.name + ".local.",
        type="_herald._tcp.local.",
        name=box.name + "._herald._tcp.local.",
        properties={"id": identity or box.identity, "api": api},
    )


async def exercise(hass, a, b, root):
    from custom_components.herald import pro as herald_pro
    from custom_components.herald.diagnostics import async_get_config_entry_diagnostics
    from custom_components.herald.repairs import async_create_fix_flow

    stream = io.StringIO()
    handler = logging.StreamHandler(stream)
    logging.getLogger().addHandler(handler)
    stack = AsyncExitStack()

    async def extra_box(**kwargs):
        box = await FakeHerald("Fixture", **kwargs).start()
        stack.push_async_callback(box.close)
        return box

    try:
        flow = await begin(hass, "127.0.0.1", a.port)
        assert flow["step_id"] == "code"
        fingerprint = " ".join(
            a.cert_sha256[i : i + 4].upper() for i in range(0, 16, 4)
        )
        assert flow["description_placeholders"]["fingerprint"] == fingerprint
        entry = (await step(hass, flow, {"code": a.code}))["result"]
        assert entry.version == 2 and entry.data["cert_sha256"] == a.cert_sha256
        assert entry.state.value == "loaded"
        print("PASS pairing pins the certificate from info and stores cert_sha256")
        assert entry.data["token"] == a.token and entry.unique_id == a.identity
        print("PASS manual host pairs with the code and stores the token")

        # Exercise the HA translation cache in one instance, including a fallback and a switch back.
        for language, title in (
            ("de", "Herald einrichten"), ("es", "Configurar Herald"), ("fr", "Configurer Herald"),
            ("ru", "Настроить Herald"), ("it", "Configura Herald"),
            ("nl", "Herald instellen"), ("sl", "Nastavitev Heralda"), ("sv", "Set up Herald"), ("en", "Set up Herald"), ("de", "Herald einrichten"),
        ):
            strings = await translation.async_get_translations(hass, language, "config", ["herald"])
            assert strings["component.herald.config.step.user.title"] == title, language
        print("PASS HA switches between Herald translations and falls back to English")

        async def discover(box, identity=None, api="2"):
            return await hass.config_entries.flow.async_init(
                "herald",
                context={"source": "zeroconf"},
                data=discovery(box, identity, api),
            )

        b.token = "west-fixture"
        assert (await discover(b, api="1"))["reason"] == "invalid_discovery"
        assert (await discover(b, api=None))["reason"] == "invalid_discovery"
        print("PASS zeroconf needs TXT api 2")
        flow = await discover(b)
        assert flow["step_id"] == "confirm"
        assert flow["description_placeholders"] == {"name": b.name, "host": "127.0.0.1"}
        flow = await step(hass, flow, {})
        assert flow["step_id"] == "code"
        flow = await step(hass, flow, {"code": b.code})
        assert flow["result"].unique_id == b.identity
        print("PASS zeroconf discovery confirms then pairs")
        assert (await loader.async_get_integration(hass, "herald")).name == "Herald"
        assert "herald" in await loader.async_get_config_flows(hass)
        print("PASS the add-integration flow lists Herald")
        await hass.config_entries.async_unload(flow["result"].entry_id)
        counts = len(b.calls)
        assert (await discover(b, a.identity))["reason"] == "already_configured"
        issue = issue_registry.async_get(hass).async_get_issue(
            "herald", "address_" + entry.entry_id
        )
        assert (
            issue.is_fixable
            and issue.data["port"] == b.port
            and entry.data["port"] == a.port
        )
        assert len(b.calls) == counts
        print(
            "PASS a known box at a new address raises a repair issue and keeps the stored address"
        )
        from homeassistant.components.repairs.issue_handler import RepairsFlowManager

        repairs_mgr = RepairsFlowManager(hass)
        requests = b.request_count
        opened_addr = await repairs_mgr.async_init("herald", context={"issue_id": issue.issue_id})
        assert opened_addr["type"] == "form" and opened_addr["errors"] == {}, opened_addr
        assert b.request_count == requests and entry.data["port"] == a.port
        repairs_mgr.async_abort(opened_addr["flow_id"])

        repair = await async_create_fix_flow(hass, issue.issue_id, issue.data)
        repair.hass = hass
        requests = b.request_count
        assert (await repair.async_step_init({}))["errors"]["base"] == "cannot_connect"
        assert b.request_count == requests and entry.data["port"] == a.port
        print(
            "PASS the address repair refuses another certificate without sending a request"
        )
        b = await extra_box(identity=a)
        repair = await async_create_fix_flow(
            hass, issue.issue_id, {**issue.data, "port": b.port}
        )
        repair.hass = hass
        b.next["GET", "info"] = (200, {"ok": True, "app": "herald", "id": "other"})
        assert (await repair.async_step_init({}))["errors"]["base"] == "wrong_device"
        assert entry.data["port"] == a.port and not b.public_auth_seen
        old = entry.runtime_data
        assert (await repair.async_step_init({}))["type"] == "create_entry"
        assert entry.data["port"] == b.port and entry.runtime_data is not old
        print(
            "PASS the repair fix re-checks the box id, then updates host and port and reloads"
        )
        print("PASS the address repair accepts the same certificate on a new port")
        a.identity = "third"
        base_info = {
            "ok": True,
            "app": "herald",
            "api": 2,
            "id": a.identity,
            "name": a.name,
        }
        for invalid in (
            {"api": 1, "cert_sha256": a.cert_sha256},
            {},
            {"cert_sha256": "z" * 64},
        ):
            starts = len(a.seen("POST", "pair/start"))
            a.next["GET", "info"] = (200, {**base_info, **invalid})
            assert (await begin(hass, "127.0.0.1", a.port))[
                "reason"
            ] == "unsupported_box"
            assert len(a.seen("POST", "pair/start")) == starts
        print("PASS pairing refuses api 1 boxes")
        requests = a.request_count
        a.next["GET", "info"] = (200, {**base_info, "cert_sha256": "00" * 32})
        flow = await begin(hass, "127.0.0.1", a.port)
        assert (
            flow["errors"]["base"] == "cannot_connect"
            and a.request_count == requests + 1
        )
        hass.config_entries.flow.async_abort(flow["flow_id"])
        flow = await begin(hass, "127.0.0.1", a.port)
        assert flow["step_id"] == "code"
        await a.rotate_certificate()
        requests = a.request_count
        result = await step(hass, flow, {"code": a.code})
        assert (
            result["errors"]["base"] == "cannot_connect" and a.request_count == requests
        )
        hass.config_entries.flow.async_abort(flow["flow_id"])
        print("PASS pairing sends the code only over the pinned connection")
        for message, expected in [
            ("screen off", "screen_off"),
            ("overlay not allowed", "overlay_required"),
            ("try later", "pairing_locked"),
            ("pairing disabled", "pairing_disabled"),
            ("too many clients", "too_many_clients"),
        ]:
            a.next["POST", "pair/start"] = (409, {"ok": False, "error": message})
            flow = await begin(hass, "127.0.0.1", a.port)
            assert flow["errors"]["base"] == expected
            hass.config_entries.flow.async_abort(flow["flow_id"])
        a.next["POST", "pair/start"] = (
            409,
            {"ok": False, "error": "pairing in progress"},
        )
        existing = await begin(hass, "127.0.0.1", a.port)
        assert existing["step_id"] == "code_shown" and existing["errors"] == {}, existing
        assert "fingerprint" in existing["description_placeholders"]
        hass.config_entries.flow.async_abort(existing["flow_id"])
        # Fire TV: no overlay permission yet, but the code was started on the TV (PLAN-20261209-fire-tv-support T02).
        fire = await extra_box()
        fire.flags["overlay_allowed"] = False
        fire.pairing = True  # the code was started on the TV, so the box already has a pairing open
        fire.next["POST", "pair/start"] = (
            409,
            {"ok": False, "error": "pairing in progress"},
        )
        pending = await begin(hass, "127.0.0.1", fire.port)
        assert pending["step_id"] == "code_shown" and pending["errors"] == {}, pending
        fire.code = "0" + fire.code[1:]
        result = await step(hass, pending, {"code": f" {fire.code}\t"})
        assert result["type"] == "create_entry"
        await hass.config_entries.async_remove(result["result"].entry_id)
        print("PASS TV-initiated pairing completes in Home Assistant when overlay permission is missing")
        flow = await begin(hass, "127.0.0.1", a.port)
        finishes = len(a.seen("POST", "pair/finish"))
        for malformed in ("   ", a.code[:-1], a.code + "0", "ABCDEF", "１２３４５６"):
            retry = await step(hass, flow, {"code": malformed})
            assert retry["errors"] == {"code": "invalid_code_format"}
            assert retry["description_placeholders"] == flow["description_placeholders"]
        assert len(a.seen("POST", "pair/finish")) == finishes
        wrong = ("1" if a.code[0] == "0" else "0") + a.code[1:]
        assert (await step(hass, flow, {"code": wrong}))["errors"][
            "base"
        ] == "wrong_code"
        assert len(a.seen("POST", "pair/finish")) == finishes + 1
        for status, error, expected in (
            (410, "pairing expired", "expired"),
            (404, "no pairing", "expired"),
            (429, "try later", "pairing_locked"),
        ):
            a.next["POST", "pair/finish"] = (status, {"ok": False, "error": error})
            ended = await step(hass, flow, {"code": a.code})
            assert ended["step_id"] == "confirm" and ended["errors"] == {"base": expected}, ended
            assert ended["description_placeholders"] == {"name": a.name, "host": "127.0.0.1"}
            starts = len(a.seen("POST", "pair/start"))
            flow = await step(hass, ended, {})
            assert flow["step_id"] == "code" and flow["errors"] == {}, flow
            assert len(a.seen("POST", "pair/start")) == starts + 1
        a.next["POST", "pair/finish"] = (500, {"ok": False, "error": "credential store failed"})
        assert (await step(hass, flow, {"code": a.code}))["errors"]["base"] == "tv_storage"
        print("PASS local code format checks preserve retries, leading zeroes and receiver errors")
        print("PASS an ended pairing offers a new code instead of a form no code can pass")
        hass.config_entries.flow.async_abort(flow["flow_id"])
        await pairing_guidance_checks(hass, extra_box, discover)
        flow = await begin(hass, "127.0.0.1", 1)
        assert flow["errors"]["base"] == "cannot_connect"
        plain = await extra_box(plain=True)
        flow = await begin(hass, "127.0.0.1", plain.port)
        assert flow["errors"]["base"] == "other_app"
        hass.config_entries.flow.async_abort(flow["flow_id"])
        print("PASS a plain-HTTP answer names another app")
        print("PASS errors map to form errors")
        old = entry.runtime_data
        b.next["GET", "status"] = (401, {"ok": False, "error": "unauthorized"})
        await old.async_refresh()
        await until(lambda: old.event_task.done())
        assert old.auth_failed
        flows = hass.config_entries.flow.async_progress_by_handler("herald")
        flow = next(f for f in flows if f["context"].get("entry_id") == entry.entry_id)
        flow = await step(hass, flow, {})
        flow = await step(hass, flow, {"code": f" {b.code} "})
        assert flow["reason"] == "reauth_successful"
        await until(
            lambda: (
                getattr(entry, "runtime_data", old) is not old
                and entry.runtime_data.event_task is not None
                and entry.state.value == "loaded"
            )
        )
        print("PASS a 401 stops polling, re-pairs the same box and reloads")
        for during_setup in (False, True):
            old = entry.runtime_data
            if during_setup:
                await hass.config_entries.async_unload(entry.entry_id)
            await b.rotate_certificate()
            if during_setup:
                await hass.config_entries.async_setup(entry.entry_id)
            else:
                await old.async_refresh()
                assert old.auth_failed
                await old.async_refresh()
            flows = [
                f
                for f in hass.config_entries.flow.async_progress_by_handler("herald")
                if f["context"].get("entry_id") == entry.entry_id
            ]
            assert len(flows) == 1 and entry.data["cert_sha256"] != b.cert_sha256
            flow = await step(hass, flows[0], {})
            assert (await step(hass, flow, {"code": b.code}))[
                "reason"
            ] == "reauth_successful"
            await until(
                lambda: (
                    getattr(entry, "runtime_data", old) is not old
                    and entry.runtime_data.event_task is not None
                    and entry.state.value == "loaded"
                )
            )
            assert entry.data["cert_sha256"] == b.cert_sha256
        print("PASS a changed certificate starts reauth and re-pins")

        await migration_checks(hass, entry, b, await extra_box(plain=True))
        await remote_pairing_flow_checks(hass, extra_box, discover)
        data = {
            "video": "rtsp://user:SENTINEL-PASS@h/x",
            "mqtt": {
                "password": "SENTINEL-MQTT",
                "UserName": "fixture-current-user",
                "enabled": True,
            },
            "ntfy": {
                "topics": [{"Topic": "fixture-current-topic", "category": "general"}]
            },
        }
        entry.runtime_data.data.update(data)
        b.next["POST", "cards"] = (400, {"ok": False, "error": data["video"]})
        from fake_herald import action

        reply = await action(
            hass,
            "show_card",
            device_id=entry.runtime_data.device_id,
            title="test",
            video={"url": data["video"]},
        )
        from custom_components.herald.client import ApiError

        b.next["GET", "status"] = (
            500,
            {"ok": False, "error": data["video"] + b.code + b.token + b.password},
        )
        try:
            await entry.runtime_data.request("GET", "status")
        except ApiError as exc:
            public_error = str(exc)
        else:
            raise AssertionError("expected a transport exception")
        box = entry.runtime_data
        box.data.update(
            version="0.5.5-private-build",
            mqtt="connected",
            ntfy="unauthorized",
            stream="private-stream",
            last_audio="played private-clip",
            last_card={
                "id": "private-card",
                "type": "card.media",
                "kind": "video",
                "state": "playing",
                "ms": 127,
                "after_first_frame": False,
            },
        )
        snapshot = {
            "device": {"name": "private-room"},
            "mqtt": {
                "username": "private-user",
                "enabled": True,
                "base_topic": "private-base",
                "host": "private-broker",
                "discovery_prefix": "private-prefix",
            },
            "ntfy": {
                "server": "https://private-server/site",
                "topics": [
                    {"topic": "private-topic", "label": "private-topic"},
                    {"topic": "private-second"},
                ],
            },
            "compat": {"tvoverlay": {"enabled": True, "allowed": ["192.0.2.0/24"]}},
            "looks": [{"id": "private-look"}],
            "categories": [{"id": "general"}, {"id": "private-category"}],
            "schema": 2,
            "display": {"max_visible": 3, "night_start": "23:17", "night_end": "06:13"},
            "private-future-key": 90798541,
        }
        previous = deepcopy(snapshot)
        previous["ntfy"]["topics"][0]["label"] = "private-old-label"
        box.snapshots = [
            {"id": "private-time", "settings": row} for row in (previous, snapshot)
        ]
        original = deepcopy(box.snapshots)
        box.data["active_monitors"] = [
            {"id": "monitor", "stream_index": 1, "mode": "single", "managed": False},
            {"id": "follow", "state": "hidden"},
            {"id": "private-location", "state": "private-state", "owner": "private-owner"},
        ]
        box.last_motion = {"status": 404, "phase": "motion", "error": "unknown monitor",
                           "ok": False, "other": "private-device"}
        report = await async_get_config_entry_diagnostics(hass, entry)
        rows = report["status"]["active_monitors"]
        assert [r["id"] for r in rows] == ["monitor", "follow", "custom_3"]
        assert rows[0]["stream_index"] == 1 and rows[1]["state"] == "hidden"
        assert report["last_motion"]["error"] == "unknown monitor"
        box.data.pop("active_monitors")
        box.last_motion = None
        diagnostic = json.dumps(report)
        for secret in (
            "private-",
            "fixture-current",
            "192.0.2.0",
            "90798541",
            "23:17",
            "06:13",
            "rtsp://",
            b.cert_sha256,
            entry.unique_id,
            entry.data["host"],
        ):
            assert secret not in diagnostic
        assert (
            report["status"]["version"] == "0.5.5"
            and report["status"]["version_has_suffix"]
        )
        assert report["entry"]["pin_configured"] and report["entry"]["token_configured"]
        assert (
            report["status"]["mqtt"] == "connected"
            and report["status"]["ntfy"] == "unauthorized"
        )
        assert report["status"]["last_audio_kind"] == "clip"
        assert report["status"]["last_card"] == {
            "type": "card.media",
            "kind": "video",
            "state": "playing",
            "ms": 127,
            "after_first_frame": False,
        }
        saved = report["snapshots"][-1]
        assert saved["schema"] == 2 and saved["changed_groups"] == ["ntfy"]
        assert saved["mqtt"] == {
            "enabled": True,
            "host_configured": True,
            "custom_base_topic": True,
            "custom_discovery_prefix": True,
        }
        assert saved["ntfy"] == {"topic_count": 2, "custom_server": True}
        assert (
            saved["category_count"] == 2
            and saved["custom_category_count"] == saved["custom_look_count"] == 1
        )
        assert saved["compat"]["tvoverlay"]["allowed_count"] == 1
        assert saved["display"] == {"max_visible": 3, "night_hours_enabled": True}
        assert original == box.snapshots
        print(
            "PASS receiver diagnostics preserve media timing and snapshot changes without household identifiers"
        )

        box.data.update(
            last_card={
                "kind": ["private-value"],
                "ms": "private-timing",
                "reason": "private-reason",
            },
            version="private-build",
            **{"private-count": 90798541},
        )
        box.snapshots = [None, {"settings": None}, {"settings": {"mqtt": None}}]
        legacy = await async_get_config_entry_diagnostics(hass, entry)
        assert (
            "private-" not in json.dumps(legacy) and "version" not in legacy["status"]
        )
        assert (
            legacy["status"]["last_card"] == {"reason": "other"}
            and len(legacy["snapshots"]) == 1
        )
        box.data.update(
            last_card={
                "id": "private-id",
                "category": "private-cat",
                "state": "showing",
                "visible": True,
                "media_kind": "image",
                "media_state": "shown",
                "ms": 350,
            }
        )
        normalized = await async_get_config_entry_diagnostics(hass, entry)
        assert "private-" not in json.dumps(normalized)
        assert normalized["status"]["last_card"] == {
            "state": "showing",
            "visible": True,
            "media_kind": "image",
            "media_state": "shown",
            "ms": 350,
        }, normalized["status"]["last_card"]
        box.data.update(last_card={"state": "showing", "visible": True, "media_state": "private-stage"})
        bad_media = await async_get_config_entry_diagnostics(hass, entry)
        assert "private-" not in json.dumps(bad_media)
        assert bad_media["status"]["last_card"] == {
            "state": "showing",
            "visible": True,
            "media_state": "other",
        }, bad_media["status"]["last_card"]
        box.snapshots = original  # Keep malformed fixtures out of later receiver setup.
        unloaded = SimpleNamespace(
            unique_id="private-box", data={"host": "private-host"}
        )
        offline = await async_get_config_entry_diagnostics(hass, unloaded)
        assert (
            offline["entry"]["host_configured"]
            and not offline["entry"]["pin_configured"]
        )
        assert "status" not in offline
        for sentinel in (a.token, "SENTINEL-MQTT", "SENTINEL-PASS", b.code):
            assert (
                sentinel
                not in diagnostic + stream.getvalue() + str(reply) + public_error
            )
        print(
            "PASS diagnostics redact the token, the MQTT password and url credentials (sentinels)"
        )

        flow = await hass.config_entries.flow.async_init(
            "herald", context={"source": "user"}
        )
        settings = (await step(hass, flow, {"next_step_id": "speakers"}))["result"]
        assert settings.unique_id == "speakers" and settings.title == "Herald settings"
        from custom_components.herald import async_migrate_entry

        hass.config_entries.async_update_entry(settings, version=1)
        assert await async_migrate_entry(hass, settings)
        assert settings.version == 2 and settings.data == {}
        hass.config_entries.async_update_entry(settings, version=3)
        assert not await async_migrate_entry(hass, settings)
        hass.config_entries.async_update_entry(settings, version=2)
        print("PASS the Herald settings entry migrates to version 2 unchanged")
        private_speakers = ["media_player.private_left", "media_player.private_right"]
        options = {
            "speakers": private_speakers,
            "volumes": dict(zip(private_speakers, (25, 80), strict=True)),
            "default_tts": "tts.private_voice",
            "default_tts_options": {"private-provider-key": "private-value"},
            "night_start": "23:17",
            "night_end": "06:13",
            "speaker_at_night": "urgent",
        }
        hass.config_entries.async_update_entry(settings, options=options)
        speaker_report = await async_get_config_entry_diagnostics(hass, settings)
        assert speaker_report["options"] == {
            "speaker_count": 2,
            "volume_min": 25,
            "volume_max": 80,
            "speaker_at_night": "urgent",
            "night_hours_enabled": True,
            "tts_configured": True,
            "provider_options_configured": True,
            "language_configured": False,
            "pro_license_configured": False,
        }
        assert (
            "private" not in json.dumps(speaker_report)
            and dict(settings.options) == options
        )
        hass.config_entries.async_update_entry(settings, options={})
        print(
            "PASS speaker diagnostics summarize dynamic entity keys and private provider options"
        )
        manager = hass.config_entries.options

        async def branch(name):
            menu = await manager.async_init(settings.entry_id)
            assert set(menu["menu_options"]) == {"speakers", "voice", "pro"}
            return await manager.async_configure(
                menu["flow_id"], {"next_step_id": name}
            )

        async def voice(fields):
            flow = await branch("voice")
            return await manager.async_configure(flow["flow_id"], fields)

        values = {
            "tts": hass.data["speech_fixture"].entity_id,
            "language": "en",
            "options": {"speed": 2},
        }
        await voice(values)
        saved_voice = dict(settings.options)
        assert saved_voice == {
            "default_tts": values["tts"],
            "default_language": "en",
            "default_tts_options": {"speed": 2},
        }
        print(
            "PASS the options flow stores the default voice (tts entity, language, options)"
        )
        await voice({})
        cleared_without_speakers = dict(settings.options)
        await voice(values)
        flow = await branch("speakers")
        flow = await manager.async_configure(flow["flow_id"], {"speakers": []})
        assert flow["step_id"] == "night", "no speakers, so there are no volumes to ask for"
        night = {
            "night_start": "22:00:00",
            "night_end": "07:00:00",
            "speaker_at_night": "never",
        }
        await manager.async_configure(flow["flow_id"], night)
        saved = dict(settings.options)
        assert saved == {**saved_voice, "speakers": [], "volumes": {}, **night}
        await voice({**values, "language": "fr"})
        assert dict(settings.options) == {**saved, "default_language": "fr"}
        print(
            "PASS the speaker and voice branches keep each other's options in both orders"
        )
        await voice({})
        assert cleared_without_speakers == {} and dict(settings.options) == {
            "speakers": [],
            "volumes": {},
            **night,
        }
        print("PASS the default voice can be cleared without configuring speakers")

        # Options flow uses the paired box only and observes just its own timed card.
        from custom_components.herald import camera_test

        original_options = dict(entry.options)
        import asyncio
        import socket
        import errno
        import aiohttp
        from unittest.mock import AsyncMock
        receiver = entry.runtime_data
        b.flags["screen_changed_s"] = 11
        cards_before = len(b.seen("POST", "cards"))
        probe_menu = await manager.async_init(entry.entry_id)
        probe_id = probe_menu["flow_id"]
        result = await manager.async_configure(probe_id, {"next_step_id": "connection_test"})
        description = result["description_placeholders"]["result"]
        assert "Connected and authenticated" in description, result
        import custom_components.herald as herald_pkg
        manifest_version = json.loads((Path(herald_pkg.__file__).resolve().parent / "manifest.json").read_text())["version"]
        assert "Remote shortcut" in description and manifest_version in description, (manifest_version, description)
        assert "Android screen" in description and "woke 11 s ago" in description
        b.flags.pop("screen_changed_s")
        assert "Overlay" in description and "Now playing" in description
        assert "None since integration startup" in description
        assert "without MQTT" in description and "Connected. Play" in description
        from custom_components.herald.diagnostics import receiver_status

        def access_summary(edition, **flags):
            clean = receiver_status({"edition": edition, "tv": {
                "media": {"title": "PRIVATE"}, "app": {"package": "SECRET"}, **flags,
            }})
            assert "PRIVATE" not in str(clean) and "SECRET" not in str(clean)
            sample = SimpleNamespace(probe_report=clean, last_camera_test=None)
            return camera_test.setup_summary(sample, "0.8.0")

        for edition in ("standard", "play"):
            assert "Requires the Remote shortcut APK" in access_summary(edition)
            report = access_summary(edition, usage_stats_supported=False, notification_listener_supported=False)
            assert "Requires the Remote shortcut APK" in report and "Check Usage" not in report
        flags = dict(usage_stats_supported=True, usage_stats_allowed=False,
                     notification_listener_supported=True, notification_listener_connected=False)
        report = access_summary("remote_shortcut", **flags)
        assert "Setup → Current app" in report and "Setup → Now playing" in report
        waiting = access_summary("remote_shortcut", **flags, notification_listener_allowed=True)
        assert "waiting for Android" in waiting and "Check Notification" not in waiting
        reported = access_summary("remote_shortcut", usage_stats_supported=True, usage_stats_allowed=True,
                                  notification_listener_supported=True, notification_listener_connected=True,
                                  media={"state": "playing", "title": "PRIVATE"})
        assert "Current app reported" in reported and "Playback session reported" in reported
        assert "PRIVATE" not in reported and "SECRET" not in reported
        assert "screen_changed_s" not in receiver_status({"screen_changed_s": 123})
        assert "screen_changed_s" not in receiver_status({"screen_on": True, "screen_changed_s": True})
        receiver.health.screen(False, 3)
        with patch.object(receiver, "request", side_effect=ApiError(error="connection timed out")) as failed:
            probe = await manager.async_init(entry.entry_id)
            check = await manager.async_configure(probe["flow_id"], {"next_step_id": "connection_test"})
            text = check["description_placeholders"]["result"]
            assert "\n\n**Last screen report**" in text and "\\n" not in text, text
            assert "off," in text and "Current state unknown" in text, text
            assert failed.await_count == 2
            manager.async_abort(probe["flow_id"])
        for non_android_ed, label in (("tizen", "Tizen"), ("webos", "webOS")):
            clean_non_android = receiver_status({
                "edition": non_android_ed,
                "version": "0.3.0" if non_android_ed == "tizen" else "0.1.0",
                "overlay_allowed": False,
                "screen_on": True,
                "tv": {"usage_stats_supported": False, "notification_listener_supported": False},
            })
            non_android_summary = camera_test.setup_summary(
                SimpleNamespace(probe_report=clean_non_android, last_camera_test=None), "0.9.4"
            )
            assert f"**TV** · {label}" in non_android_summary, non_android_summary
            assert "**TV screen** · On" in non_android_summary, non_android_summary
            assert "**Overlay** · Unavailable" in non_android_summary, non_android_summary
            assert "Android screen" not in non_android_summary, non_android_summary
            assert "Allow display over other apps" not in non_android_summary, non_android_summary
        assert "Check Notification" in access_summary("remote_shortcut", **flags, notification_listener_allowed=False)
        assert len(b.seen("POST", "cards")) == cards_before
        assert (await manager.async_configure(probe_id, {}))["type"] == "menu"
        manager.async_abort(probe_id)
        for error, reason in (
            (ConnectionRefusedError(), "connection refused"),
            (socket.gaierror(), "host lookup failed"),
            (OSError(errno.EHOSTUNREACH, "private"), "network unreachable"),
            (aiohttp.ServerDisconnectedError("private"), "connection dropped"),
            (aiohttp.ClientConnectionResetError(), "connection dropped"),
            (aiohttp.ConnectionTimeoutError(), "connection timed out"),
            (TimeoutError(), "connection timed out"),
            (aiohttp.ServerFingerprintMismatch(b"a", b"b", "private", 7979), "certificate changed"),
        ):
            with patch.object(receiver.client, "session") as fake:
                fake.request.side_effect = error
                try:
                    await receiver.client.request("GET", "status")
                    assert False
                except ApiError as exc:
                    assert exc.error == reason, exc.error
        with patch.object(receiver.client, "request", new=AsyncMock(side_effect=[
            ApiError(error="connection dropped"), receiver.data
        ])) as read:
            both = await asyncio.gather(receiver.probe_connection(), receiver.probe_connection())
            assert both[0] == both[1] and both[0][1] == 2 and read.await_count == 2
        # Cancelling one caller must not drop another caller's shared status result.
        release = asyncio.Event()
        async def wait_for_response(*args):
            await release.wait()
            return receiver.data
        with patch.object(receiver, "request", side_effect=wait_for_response) as read:
            first_probe = asyncio.create_task(receiver.probe_connection())
            second_probe = asyncio.create_task(receiver.probe_connection())
            await until(lambda: read.await_count == 1)
            first_probe.cancel()
            release.set()
            assert (await second_probe)[1] == 1 and read.await_count == 1
            assert first_probe.cancelled()
        with patch.dict(hass.data["herald"]["boxes"], {receiver.device_id: object()}), patch.object(receiver, "request") as read:
            try:
                await receiver.probe_connection()
                assert False
            except ApiError as exc:
                assert exc.error == "TV unloaded" and not read.called
        with patch.object(receiver, "request", side_effect=ApiError(401, "unauthorized")) as read:
            probe_menu = await manager.async_init(entry.entry_id)
            result = await manager.async_configure(probe_menu["flow_id"], {"next_step_id": "connection_test"})
            assert read.await_count == 1 and "pairing" in result["description_placeholders"]["result"]
            manager.async_abort(probe_menu["flow_id"])
        assert entry.options == original_options
        print("PASS paired connection test, fixed network errors, shared retry and no replay after pairing failure")
        hass.states.async_set("camera.private_check", "idle")
        before = len(b.seen("POST", "cards"))
        other_before = len(a.seen("POST", "cards"))
        tv = await manager.async_init(entry.entry_id)
        fid = tv["flow_id"]
        form = await manager.async_configure(fid, {"next_step_id": "camera_test"})
        assert form["step_id"] == "camera_test" and len(b.seen("POST", "cards")) == before
        assert form["description_placeholders"]["tv"] == entry.title
        with patch.object(camera_test.services.webrtc, "resolve",
                          return_value={"url": "rtsp://hidden.invalid/private_check"}):
            checking = await manager.async_configure(fid, {"camera": "camera.private_check"})
            assert checking["type"] == "progress", checking
            await until(lambda: len(b.seen("POST", "cards")) == before + 1)
            card = b.seen("POST", "cards")[-1]
            assert card["style"]["duration"] == 12 and card["video"]["muted"] is True
            assert card["id"].startswith("check_") and len(a.seen("POST", "cards")) == other_before
            event = {"entry_id": entry.entry_id, "id": card["id"], "type": "card.media",
                     "kind": "video", "state": "playing", "ms": 745}
            for change in ({"entry_id": "another", "ms": 4}, {"id": "old", "ms": 5},
                           {"kind": "image", "ms": 6}, {}, {"type": "card.ended"}):
                hass.bus.async_fire("herald_event", {**event, **change})
            await hass.async_block_till_done()
        result = await manager.async_configure(fid)
        assert result["step_id"] == "camera_result", result
        values = result["description_placeholders"]
        assert values["timing"] == "745 ms" and values["transport"] == "Direct stream", values
        assert "private_check" not in str(values) and "hidden.invalid" not in str(values)
        assert values["preparation"].endswith(" ms") and values["still"] == "No still requested"
        assert "745 ms" in receiver.last_camera_test
        assert "private_check" not in receiver.last_camera_test
        assert "745 ms" in camera_test.setup_summary(receiver, "test")
        assert (await manager.async_configure(fid, {}))["type"] == "menu"
        manager.async_abort(fid)
        assert dict(entry.options) == original_options
        print("PASS camera check opens one target, ignores unrelated playback and returns a private timing summary")

        # A wall tile can share a monitor ID with a later single-feed test.
        from custom_components.herald.support import CameraEvents

        summary = CameraEvents()
        obs = camera_test.Observation()
        image = {"type": "card.media", "id": "porch", "kind": "image", "state": "shown"}
        for index, state in enumerate(("shown", "failed")):
            tile = {**image, "stream_index": index, "state": state, "ms": 12, "seq": index + 1}
            obs.record(tile)
            summary.record(tile)
        assert not summary.pending and obs.still_ms is None and obs.preview == "not_requested"
        obs.record({**image, "ms": 98})
        assert obs.still_ms == 98

        obs = camera_test.Observation()
        assert "No video" in obs.report("webrtc", False)["outcome"]
        obs.record({**event, "ms": -1, "state": "failed", "failure": "private_check"})
        assert "before" in obs.report("webrtc", False)["outcome"]
        obs = camera_test.Observation()
        obs.record({**event, "fallback": "private_check"})
        obs.record({**event, "state": "failed", "failure": "private_check"})
        report = obs.report("direct", True)
        assert "stopped" in report["outcome"] and "attempted" in report["backup"]
        assert "private_check" not in str(report)
        obs = camera_test.Observation()
        obs.record({"type": "card.skipped"})
        assert "Skipped" in obs.report("direct", False)["outcome"]
        listeners = hass.bus.async_listeners().get("herald_event", 0)
        with patch.object(camera_test.services.webrtc, "resolve") as resolve:
            assert await camera_test.run(hass, entry, "camera.private_check", "unknown_user") is None
            assert await camera_test.run(hass, entry, "light.unknown", None) is None
            assert not resolve.called
        with patch.object(camera_test.services.webrtc, "resolve",
                          return_value={"url": "rtsp://hidden.invalid/private_check"}):
            tv = await manager.async_init(entry.entry_id)
            fid = tv["flow_id"]
            await manager.async_configure(fid, {"next_step_id": "camera_test"})
            await manager.async_configure(fid, {"camera": "camera.private_check"})
            await until(lambda: len(b.seen("POST", "cards")) == before + 2)
            manager.async_abort(fid)
            await hass.async_block_till_done()
        assert hass.bus.async_listeners().get("herald_event", 0) == listeners
        assert b.seen("POST", "cards")[-1]["id"] != card["id"]
        obs = camera_test.Observation()
        obs.record({"type": "card.ended", "camera": {"first_frame_ms": 650,
                    "playback": "failed_after_frame", "fallback": "private_check"}})
        obs.record({**event, "ms": 100})
        summary = obs.report("webrtc", True)
        assert summary["timing"] == "650 ms" and "stopped" in summary["outcome"]
        assert "attempted" in summary["backup"] and "private_check" not in str(summary)
        with patch.object(camera_test.services.webrtc, "resolve",
                          return_value={"url": "rtsp://hidden.invalid/private_check"}):
            b.next["POST", "cards"] = (400, {"ok": False, "error": "private_check"})
            assert await camera_test.run(hass, entry, "camera.private_check", None) is None
        assert hass.bus.async_listeners().get("herald_event", 0) == listeners
        print("PASS camera skip, backup, end summary, access denial, rejection and cancellation cleanup")
        obs = camera_test.Observation()
        obs.record({**event, "kind": "image", "state": "shown", "ms": -5})
        obs.record({**event, "kind": "image", "state": "shown", "ms": True})
        obs.record({**event, "kind": "image", "state": "shown", "ms": 123})
        obs.record({**event, "kind": "image", "state": "shown", "ms": 999})
        assert obs.report("direct", False)["still"] == "123 ms" and not obs.played
        obs = camera_test.Observation()
        obs.record({"type": "card.ended", "camera": {"still_ms": 82, "first_frame_ms": 1100}})
        assert obs.report("direct", False)["still"] == "82 ms"
        assert obs.report("direct", False)["timing"] == "1100 ms"
        last = receiver.last_camera_test
        old_transports = receiver.data.get("video_transports")
        receiver.data["video_transports"] = ["direct", "webrtc", "mjpeg"]
        with patch.object(camera_test.services.webrtc, "resolve",
                          return_value={"url": "rtsp://hidden.invalid/test"}) as resolve:
            assert await camera_test.run(hass, entry, "camera.private_check", None, "other") is None
            before = len(b.seen("POST", "cards"))
            task = asyncio.create_task(camera_test.run(
                hass, entry, "camera.private_check", None, "software", "camera.private_check"
            ))
            await until(lambda: task.done() or len(b.seen("POST", "cards")) == before + 1)
            assert resolve.call_args.args[2] == "stream", resolve.call_args
            probe = b.seen("POST", "cards")[-1]
            assert probe["video"]["decoder"] == "software" and probe["video"]["muted"] is True
            assert "preview" not in probe["video"]
            hass.bus.async_fire("herald_event", {**event, "id": probe["id"], "type": "card.skipped"})
            check = await task
            assert check["previous"] == last and receiver.last_camera_test == last
            assert check["still"] == "Still has no timestamp" and "software" in check["transport"]
            assert dict(entry.options) == original_options
        if old_transports is None:
            receiver.data.pop("video_transports")
        else:
            receiver.data["video_transports"] = old_transports
        print("PASS separate still and first-frame timings, temporary software decoding and safe previous result")

        async def submenu(name):
            start = await manager.async_init(entry.entry_id)
            return await manager.async_configure(start["flow_id"], {"next_step_id": name})

        qc_init_menu = await manager.async_init(entry.entry_id)
        root_menu = ["connection_test", "camera_test", "quick_controls", "studio", "tv_settings", "pro", "usage_stats"]
        assert qc_init_menu["type"] == "menu" and qc_init_menu["menu_options"] == root_menu
        assert qc_init_menu["description_placeholders"]["name"] == entry.title
        for section in ("studio", "tv_settings"):
            menu = await submenu(section)
            assert menu["menu_options"][-1] == "init"
            back = await manager.async_configure(menu["flow_id"], {"next_step_id": "init"})
            assert back["menu_options"] == root_menu
            manager.async_abort(menu["flow_id"])
        # B20: usage_stats form surfaces save errors instead of exiting silently, and allows retry.
        usage_flow = await submenu("usage_stats")
        assert usage_flow["type"] == "form" and usage_flow["step_id"] == "usage_stats", usage_flow
        with broken_storage("herald.usage_stats", writes=True):
            failed_usage = await manager.async_configure(usage_flow["flow_id"], {"usage_stats": True})
        assert failed_usage["type"] == "form" and failed_usage["step_id"] == "usage_stats", failed_usage
        assert failed_usage["errors"] == {"base": "usage_stats_save_failed"}, failed_usage
        ok_usage = await manager.async_configure(usage_flow["flow_id"], {"usage_stats": False})
        assert ok_usage["type"] == "menu" and ok_usage["step_id"] == "init", ok_usage
        manager.async_abort(ok_usage["flow_id"])
        print("PASS TV checks and Quick Controls are direct, Studio and TV settings return to this TV")
        qc_init = await manager.async_configure(qc_init_menu["flow_id"], {"next_step_id": "quick_controls"})
        assert qc_init["step_id"] == "quick_controls", qc_init
        editor_url = f"{herald_pro.PRO_BASE_URL}/editor.html"
        assert qc_init["description_placeholders"]["editor_url"] == editor_url
        for filename in ("strings.json", "translations/en.json"):
            messages = json.loads((Path(__file__).parents[2] / "custom_components/herald" / filename).read_text())
            for editor_step in ("import_design", "quick_controls"):
                desc = messages["options"]["step"][editor_step]["description"]
                assert "https://" not in desc and "({editor_url})" in desc
            assert messages["options"]["step"]["pro"]["description"] == "{pro_status}\n\n{pro_guidance}"
            limit_desc = messages["options"]["step"]["import_limit"]["description"]
            assert "https://" not in limit_desc and "{pro_hint}" in limit_desc
            free_err_msg = messages["options"]["error"]["too_many_entities_free"]
            assert "Herald Pro" in free_err_msg and "Pro Looks" in free_err_msg
        eleven = [f"light.qc_{i}" for i in range(11)]
        too_many = await manager.async_configure(
            qc_init["flow_id"],
            {
                "quick_controls": eleven,
                "quick_controls_position": "bottom_left",
                "quick_controls_appearance": "quick_control",
                "panel_styling": {},
                "hud_behavior": {"edit_labels": True},
                "advanced_overrides": {
                    "quick_controls_overrides": {
                        "light.qc_0": {"icon": "mdi:wall-sconce", "confirm": True},
                    },
                },
            },
        )
        assert too_many["type"] == "form" and too_many["errors"]["quick_controls"] == "too_many_entities", too_many
        # Unrelated submitted choices stay preserved on validation error.
        suggested = {
            k.schema: k.description.get("suggested_value")
            for k in too_many["data_schema"].schema
            if hasattr(k, "description") and isinstance(k.description, dict) and "suggested_value" in k.description
        }
        assert suggested.get("quick_controls_position") == "bottom_left", suggested
        assert suggested.get("quick_controls_appearance") == "quick_control", suggested
        qc_labels = await manager.async_configure(
            too_many["flow_id"],
            {
                "quick_controls": eleven[:10],
                "panel_styling": {},
                "hud_behavior": {"edit_labels": True},
                "advanced_overrides": {
                    "quick_controls_overrides": {
                        "light.qc_0": {"icon": "mdi:wall-sconce", "confirm": True},
                    },
                },
            },
        )
        assert qc_labels["step_id"] == "quick_controls_labels", qc_labels
        await manager.async_configure(
            qc_labels["flow_id"],
            {"light.qc_0": "Sconces", "light.qc_1": "Foyer"},
        )
        qc_opts = dict(entry.options)
        assert qc_opts["quick_controls"] == eleven[:10], qc_opts
        assert (
            qc_opts["quick_controls_position"] == "bottom_right"
            and qc_opts["quick_controls_layout"] == "grid"
            and qc_opts["quick_controls_appearance"] == "square"
            and qc_opts["quick_controls_dock"] == "panel"
            and "edit_labels" not in qc_opts
        ), qc_opts
        assert qc_opts["quick_controls_overrides"] == {
            "light.qc_0": {"name": "Sconces", "icon": "mdi:wall-sconce", "confirm": True},
            "light.qc_1": {"name": "Foyer"},
        }, qc_opts["quick_controls_overrides"]
        qc_menu = await manager.async_init(entry.entry_id)
        assert qc_menu["menu_options"] == root_menu[:3] + ["quick_controls_labels", "quick_controls_tiles"] + root_menu[3:]
        qc_labels2 = await manager.async_configure(
            qc_menu["flow_id"], {"next_step_id": "quick_controls_labels"}
        )
        assert qc_labels2["step_id"] == "quick_controls_labels", qc_labels2
        await manager.async_configure(
            qc_labels2["flow_id"],
            {"light.qc_0": "", "light.qc_1": "", "light.qc_2": "Boys AC"},
        )
        assert entry.options["quick_controls_overrides"] == {
            "light.qc_0": {"icon": "mdi:wall-sconce", "confirm": True},
            "light.qc_2": {"name": "Boys AC"},
        }, entry.options["quick_controls_overrides"]
        # Quick Controls style/panel/transition/auto-close options + label legend placeholder.
        hass.states.async_set("light.qc_0", "on", {"friendly_name": "Living Room Sconces"})
        hass.states.async_set("camera.front_door", "idle", {"friendly_name": "Front Door"})
        qc_menu2 = await manager.async_init(entry.entry_id)
        qc_form = await manager.async_configure(
            qc_menu2["flow_id"], {"next_step_id": "quick_controls"}
        )
        qb_labels = await manager.async_configure(
            qc_form["flow_id"],
            {
                "quick_controls": ["light.qc_0", "camera.front_door"],
                "quick_controls_appearance": "quick_control",
                "panel_styling": {
                    "quick_controls_title": "Living Room",
                    "quick_controls_show_clock": True,
                    "quick_controls_on_color": "amber",
                    "quick_controls_dock_color": "#0F1416",
                    "quick_controls_dock_opacity": "90",
                    "quick_controls_transition": "slide",
                    "quick_controls_grid_rows": "even",
                },
                "hud_behavior": {
                    "quick_controls_auto_close": "30",
                    "quick_controls_auto_close_domains": ["camera", "script"],
                    "edit_labels": True,
                },
                "advanced_overrides": {},
            },
        )
        assert qb_labels["step_id"] == "quick_controls_labels", qb_labels
        assert "Living Room Sconces" in qb_labels["description_placeholders"]["entities"], qb_labels
        assert "Front Door" in qb_labels["description_placeholders"]["entities"], qb_labels
        await manager.async_configure(qb_labels["flow_id"], {"light.qc_0": "Sconces"})
        qb_opts = dict(entry.options)
        assert (
            qb_opts["quick_controls_appearance"] == "quick_control"
            and qb_opts["quick_controls_title"] == "Living Room"
            and qb_opts["quick_controls_show_clock"] is True
            and qb_opts["quick_controls_on_color"] == "amber"
            and qb_opts["quick_controls_dock_color"] == "#0F1416"
            and qb_opts["quick_controls_dock_opacity"] == 90
            and qb_opts["quick_controls_transition"] == "slide"
            and qb_opts["quick_controls_grid_rows"] == "even"
            and qb_opts["quick_controls_auto_close"] == 30
            and qb_opts["quick_controls_auto_close_domains"] == ["camera", "script"]
        ), qb_opts
        # H1 & H10: invalid color / title / override keys show form errors & expand errored sections; omitting optional fields clears them.
        qc_menu3 = await manager.async_init(entry.entry_id)
        qc_form3 = await manager.async_configure(qc_menu3["flow_id"], {"next_step_id": "quick_controls"})
        bad_res = await manager.async_configure(
            qc_form3["flow_id"],
            {
                "quick_controls": ["light.qc_0"],
                "panel_styling": {
                    "quick_controls_title": "X" * 41,
                    "quick_controls_on_color": "not-a-color",
                    "quick_controls_dock_color": "blue",
                },
                "hud_behavior": {},
                "advanced_overrides": {
                    "quick_controls_overrides": {"light.qc_0": {"bogus_key": 1}},
                },
            },
        )
        assert bad_res["errors"] == {
            "quick_controls_title": "invalid_title",
            "quick_controls_on_color": "invalid_color",
            "quick_controls_dock_color": "invalid_color",
            "quick_controls_overrides": "invalid_overrides",
        }, bad_res["errors"]
        section_opts = {
            k.schema: v.options
            for k, v in bad_res["data_schema"].schema.items()
            if hasattr(v, "options")
        }
        assert section_opts["panel_styling"]["collapsed"] is False, section_opts
        assert section_opts["advanced_overrides"]["collapsed"] is False, section_opts
        assert section_opts["hud_behavior"]["collapsed"] is True, section_opts
        await manager.async_configure(
            bad_res["flow_id"],
            {
                "quick_controls": ["light.qc_0"],
                "panel_styling": {"quick_controls_dock_opacity": "auto"},
                "hud_behavior": {},
                "advanced_overrides": {},
            },
        )
        cleared_opts = dict(entry.options)
        assert (
            cleared_opts["quick_controls_title"] == ""
            and cleared_opts["quick_controls_dock_color"] == ""
            and "quick_controls_dock_opacity" not in cleared_opts
            and cleared_opts["quick_controls_overrides"] == {}
            and cleared_opts["quick_controls_style"] == {}
        ), cleared_opts
        # Opening Herald Pro directly from a TV entry preserves its quick_controls options while syncing household Pro.
        from fake_herald import make_test_pro_keypair, sign_test_pro_token

        box_rt = entry.runtime_data
        test_priv, test_pub_der = make_test_pro_keypair()
        orig_pub_der = herald_pro._PUBLIC_KEY_DER
        herald_pro._PUBLIC_KEY_DER = test_pub_der
        try:
            pro_flow_url = f"{herald_pro.PRO_BASE_URL}/activate?mode=ha&ref=ha_flow"
            pro_import_url = f"{herald_pro.PRO_BASE_URL}/activate?mode=ha&ref=ha_import"
            # Exercise the actual forms repeatedly, including a regional locale and English fallback.
            for lang, free, buy in (
                ("de", "kostenlose Version", "kaufen"),
                ("fr", "version gratuite", "Acheter"),
                ("ru", "бесплатная версия", "Купить"),
                ("it", "versione gratuita", "Acquista"),
                ("nl", "gebruiken Free", "Koop"),
                ("sl", "brezplačno različico", "Kupite"),
                ("sv", "use Free", "Buy"),
                ("de-DE", "kostenlose Version", "kaufen"),
            ):
                for edition in ("standard", "play"):
                    with patch.object(hass.config, "language", lang), patch.dict(
                        box_rt.data, edition=edition, pro=False
                    ):
                        menu = await manager.async_init(entry.entry_id)
                        form = await manager.async_configure(menu["flow_id"], {"next_step_id": "pro"})
                        placeholders = form["description_placeholders"]
                        guidance = placeholders["pro_guidance"]
                        assert free in placeholders["pro_status"], (lang, placeholders)
                        assert "Home Assistant" in guidance and "{" not in guidance, guidance
                        if edition == "play":
                            assert "Google Play" in guidance and "https://" not in guidance
                            assert not any(x in guidance for x in ("Supporter", "$", "USD", "19,99", "5,99"))
                        else:
                            assert pro_flow_url in guidance and buy in guidance, (lang, guidance)
                            assert all(x in guidance for x in ("Supporter", "TV Pro", "HRLD1")), (lang, guidance)
                            assert "Complete" not in guidance, (lang, guidance)
                        manager.async_abort(form["flow_id"])
            print("PASS localized HA purchase routes, Play-only restrictions, fallback and locale changes")
            tv_pro_menu = await manager.async_init(entry.entry_id)
            assert "pro" in tv_pro_menu["menu_options"], tv_pro_menu
            tv_pro_form = await manager.async_configure(tv_pro_menu["flow_id"], {"next_step_id": "pro"})
            tv_guidance = tv_pro_form["description_placeholders"]["pro_guidance"]
            assert pro_flow_url in tv_guidance, tv_guidance
            assert "TV Pro" in tv_guidance and "Complete" not in tv_guidance, tv_guidance
            good_tv_token = sign_test_pro_token(test_priv, "ord_tv_entry_1")
            await manager.async_configure(tv_pro_form["flow_id"], {"license_key": good_tv_token})
            assert await herald_pro.async_stored_token(hass) == good_tv_token
            assert entry.options.get("quick_controls") == ["light.qc_0"]
            assert "pro_license_token" not in entry.options
            assert settings.options.get("pro_license_token") == good_tv_token
            # Clear license from TV entry too — household_opt_out must survive reconciliation with a still-Pro TV!
            tv_pro_menu2 = await manager.async_init(entry.entry_id)
            tv_pro_form2 = await manager.async_configure(tv_pro_menu2["flow_id"], {"next_step_id": "pro"})
            await manager.async_configure(tv_pro_form2["flow_id"], {"clear_license": True})
            assert await herald_pro.async_stored_token(hass) is None
            assert entry.options.get("quick_controls") == ["light.qc_0"]
            assert "pro_license_token" not in settings.options
            # Simulate startup reload: even though the TV still reports pro=True (license), HA must NOT re-import it!
            hass.data["herald"]["pro_token_loaded"] = False
            box_rt.data = {**(box_rt.data or {}), "pro": True, "pro_source": "license"}
            await herald_pro.async_reconcile_box(hass, box_rt)
            assert await herald_pro.async_stored_token(hass) is None, "clear_license was silently reversed by reconciliation"
            # Offline TV deactivation (pro_deactivated=True) must NOT be overwritten when HA reconciles a saved token!
            await herald_pro.async_save_stored_token(hass, good_tv_token)
            box_rt.data = {**(box_rt.data or {}), "pro": False, "pro_source": "free", "pro_deactivated": True}
            await herald_pro.async_reconcile_box(hass, box_rt)
            assert box_rt.data.get("pro") is False, "offline TV local deactivation was overwritten by HA"
            await herald_pro.async_save_stored_token(hass, None)
            # Play-edition households omit external checkout URLs and non-Play prices on the Pro step.
            assert len(hass.data["herald"]["boxes"]) == 1
            with patch.object(box_rt, "data", dict(box_rt.data, edition="play")):
                for target_id in (entry.entry_id, settings.entry_id):
                    play_menu = await manager.async_init(target_id)
                    play_pro = await manager.async_configure(play_menu["flow_id"], {"next_step_id": "pro"})
                    play_guidance = play_pro["description_placeholders"]["pro_guidance"]
                    assert herald_pro.PRO_BASE_URL not in play_guidance and "https://" not in play_guidance, play_guidance
                    assert "$" not in play_guidance, play_guidance
                    assert "Google Play" in play_guidance, play_guidance
                    manager.async_abort(play_pro["flow_id"])
                mixed_boxes = {
                    **hass.data["herald"]["boxes"],
                    "non_play_fixture": SimpleNamespace(data={"pro": False, "edition": "standard"}),
                }
                with patch.dict(hass.data["herald"], boxes=mixed_boxes):
                    mix_menu = await manager.async_init(settings.entry_id)
                    mix_pro = await manager.async_configure(mix_menu["flow_id"], {"next_step_id": "pro"})
                    assert pro_flow_url in mix_pro["description_placeholders"]["pro_guidance"], mix_pro
                    manager.async_abort(mix_pro["flow_id"])
            with patch.dict(hass.data["herald"], boxes={}):
                empty_menu = await manager.async_init(settings.entry_id)
                empty_pro = await manager.async_configure(empty_menu["flow_id"], {"next_step_id": "pro"})
                assert empty_pro["description_placeholders"]["pro_status"] == "No paired TVs yet."
                assert pro_flow_url in empty_pro["description_placeholders"]["pro_guidance"], empty_pro
                manager.async_abort(empty_pro["flow_id"])
            print("PASS Herald Pro guidance shows Supporter checkout links on non-Play/standalone flows and omits external URLs on Play-only households")
        finally:
            herald_pro._PUBLIC_KEY_DER = orig_pub_der

        hass.config_entries.async_update_entry(entry, options={})
        # Free-tier TV enforces 3-entity cap in Quick Controls form; Herald settings -> pro verifies ECDSA locally, stores token & redacts it.
        box_rt.data = {**(box_rt.data or {}), "pro": False, "pro_source": "free"}
        b.flags["pro"] = False
        async def import_design(data, report=False):
            menu = await submenu("studio")
            page = await manager.async_configure(menu["flow_id"], {"next_step_id": "import_design"})
            assert page["description_placeholders"]["editor_url"] == editor_url
            raw = data if isinstance(data, str) else json.dumps(data)
            return await manager.async_configure(page["flow_id"], {"design": raw, **({"report_outcome": True} if report else {})})

        design = {"v": 1, "kind": "controls", "name": "Den", "labels": ["Lamp", "Door"],
                  "panel": {}, "tiles": [{"chip_padding": "compact", "icon_on": "bell"}, {}],
                  "style": {"chip_padding": "roomy", "text_color": "#11ABFF"}}
        before_options = dict(entry.options)
        with patch.object(box_rt, "data", {**box_rt.data, **b.policy()}), patch.dict(b.flags, b.policy()):
            menu = await manager.async_init(entry.entry_id)
            initial = await manager.async_configure(menu["flow_id"], {"next_step_id": "quick_controls"})
            assert "up to 2" in initial["description_placeholders"]["tv_summary"]
            inputs = {"quick_controls": ["light.a", "light.b", "light.c"],
                      "panel_styling": {}, "hud_behavior": {}, "advanced_overrides": {}}
            invalid = await manager.async_configure(initial["flow_id"], inputs)
            assert invalid["errors"] == {"quick_controls": "too_many_entities_current"}, invalid
            assert dict(entry.options) == before_options
            manager.async_abort(initial["flow_id"])
            rejected = await import_design({**design, "labels": ["One", "Two", "Three"], "tiles": [{}, {}, {}]})
            assert rejected["errors"]["design"] == "design_pro", rejected
            manager.async_abort(rejected["flow_id"])
            # A paid review is not permission to commit a changed allowance.
            box_rt.data = {**box_rt.data, **b.policy(license="pro")}
            pending = await import_design({**design, "labels": ["One", "Two", "Three"], "tiles": [{}, {}, {}]})
            assert pending["step_id"] == "review_design", pending
            declined = await manager.async_configure(pending["flow_id"], {
                "slot_1": "light.a", "slot_2": "light.b", "slot_3": "light.c", "confirm": True,
            })
            assert declined["errors"].get("base") == "design_pro", declined
            assert dict(entry.options) == before_options
            manager.async_abort(pending["flow_id"])
            box_rt.data = {**box_rt.data, "allowances_v1": {}}
            with patch.object(box_rt, "async_refresh_allowances") as refresh:
                invalid = await import_design(design)
                assert invalid["errors"]["design"] == "refresh_tv", invalid
                refresh.assert_awaited_once()
                manager.async_abort(invalid["flow_id"])
        print("PASS current Free form cap, invalid status and stale import review leave options and Free import intact")
        type_look = {"v": 1, "kind": "look", "name": "Type",
                     "style": {"title_font": "google:Rubik:500", "body_text_scale": 115, "button_font_weight": "medium"}}
        type_style = {"chip_font": "system:serif", "chip_font_weight": "medium", "chip_text_scale": 85}
        for bad_style in ({"title_font": "mono"}, {"chip_text_scale": 86}, {"chip_text_scale": 115.0},
                          {"chip_font": "google:Family:450"}, {"chip_font_weight": "900"}, {"chip_text_scale": False}):
            bad = await import_design({**design, "style": bad_style})
            assert bad["errors"]["design"] == "invalid_design", bad
            manager.async_abort(bad["flow_id"])
        for paid_design in (type_look, *({**design, "style": {k: v}} for k, v in type_style.items())):
            paid = await import_design(paid_design)
            assert paid["errors"]["design"] == "design_pro", paid
            manager.async_abort(paid["flow_id"])
        neutral = await import_design({**type_look, "style": {
            "title_font": "inherit", "body_text_scale": 100, "button_font_weight": "inherit", "font": "mono",
        }})
        assert neutral["step_id"] == "review_design", neutral
        manager.async_abort(neutral["flow_id"])
        tile_mask = "pt1:" + "1b" * 144
        decorated = [
            {**type_look, "style": {"pattern": "custom", "pattern_tile": tile_mask}},
            {**design, "tiles": [{"pattern": "custom", "pattern_tile": tile_mask}, {"pattern_tile": "inherit"}]},
            {**type_look, "style": {"pattern": "grid", "pattern_opacity": 5, "stripe": "right"}},
            {**type_look, "style": {"background_effect": "rain", "effect_motion": "normal", "effect_strength": 100}},
            *({**type_look, "style": {"background_effect": fx, "effect_color": "#EFA163", "effect_highlight_color": "auto"}}
              for fx in ("landscape", "equalizer", "contours", "orbit", "weave", "aurora_glass",
                         "ripples", "fluted", "bloom", "liquid", "layers")),
            *({**type_look, "style": {"effect_scale": n}} for n in (40, 120, 600)),
            {**type_look, "style": {"background_effect": "bloom", "effect_x": 0, "effect_y": 50}},
            {**design, "tiles": [{"pattern": "custom", "pattern_x": 100, "pattern_y": -1,
                                   "pattern_mode": "single", "pattern_scale": 600}, {}]},
            *({**type_look, "style": {"button_style": face}}
              for face in ("glass", "neon", "cut", "keycap", "ticket")),
            {**design, "tiles": [{"stripe": "left", "stripe_width": "double"}, {"pattern": "rings"}]},
        ]
        for candidate in decorated:
            paid = await import_design(candidate)
            assert paid["errors"]["design"] == "design_pro", paid
            manager.async_abort(paid["flow_id"])
        for bad_style in ({"pattern_tile": tile_mask + "0"}, {"pattern_tile": "pt1:" + "0" * 288},
                          {"pattern": "none!"}, {"stripe": "big"}, {"pattern_opacity": True},
                          {"pattern_opacity": 28}, {"pattern_color": "#abcd"}):
            bad = await import_design({**design, "style": bad_style})
            assert bad["errors"]["design"] == "invalid_design", bad
            manager.async_abort(bad["flow_id"])
        for bad in ({"effect_color": "#XYZ"}, {"effect_highlight_color": 3}, {"button_style": "gradient"},
                    {"effect_x": 101}, {"effect_y": -2}, {"pattern_scale": 610}, {"pattern_mode": "invalid"},
                    {"pattern_x": True}, {"pattern_y": 50.5}, {"effect_scale": 68}, {"effect_scale": 115}, {"effect_scale": 610}, {"effect_scale": False},
                    {"effect_strength": 35}, {"effect_motion": True}):
            rejected = await import_design({**type_look, "style": bad})
            assert rejected["errors"]["design"] == "invalid_design", rejected
            manager.async_abort(rejected["flow_id"])
        # An exact width and button borders are free. A design carries a percentage as a number.
        for good, bad in ((33, "33"), ("384px", "383px"), ("auto", 19)):
            offered = await import_design({**type_look, "style": {"width": good, "button_border": "thin"}})
            assert offered["step_id"] == "review_design", offered
            manager.async_abort(offered["flow_id"])
            refused = await import_design({**type_look, "style": {"width": bad}})
            assert refused["errors"]["design"] == "invalid_design", refused
            manager.async_abort(refused["flow_id"])
        box_rt.data.update(pro=True, surface_detail_v1=False)
        for candidate in decorated:
            blocked = await import_design(candidate)
            assert blocked["errors"]["design"] == "design_update_detail" and not entry.options, blocked
            manager.async_abort(blocked["flow_id"])
        box_rt.data["surface_detail_v1"] = True
        for candidate in decorated:
            offered = await import_design(candidate)
            assert offered["step_id"] == "review_design", offered
            manager.async_abort(offered["flow_id"])
        print("PASS Studio Look and per-tile details check current TV support without counting a preview")
        # Review pages can remain open across a receiver replacement or downgrade.
        for flag, style, expected in (
            ("floating_icons_v1", {"camera_buttons": "floating"}, "design_update_icons"),
            ("typography_v1", type_look["style"], "design_update_typography"),
            ("gradient_stops_v1", {"surface": "sweep", "gradient_stops": "auto@4,#90001122@64,auto@100"}, "design_update_stops"),
            ("surface_detail_v1", {"background_effect": "aurora_glass"}, "design_update_detail"),
            ("look_motifs_v1", {"motif": "cobalt", "background": "#B73520"}, "design_update_motifs"),
            ("card_width_v1", {"width": "720px"}, "design_update_look"),
            ("button_border_v1", {"button_border": "thin", "button_border_color": "#FFB74D"}, "design_update_look"),
        ):
            previous = box_rt.data.copy()
            box_rt.data[flag] = True
            review = await import_design({**type_look, "style": style})
            assert review["step_id"] == "review_design", review
            box_rt.data[flag] = False
            retry = await manager.async_configure(review["flow_id"], {"confirm": True})
            assert retry["step_id"] == "import_design" and retry["errors"] == {"design": expected}, retry
            assert not entry.options
            manager.async_abort(retry["flow_id"])
            box_rt.data = previous
            print("PASS import review rechecks", flag, "before saving")
        box_rt.data.update(pro=True, typography_v1=False)
        for candidate in (type_look, {**design, "style": type_style}):
            blocked = await import_design(candidate)
            assert blocked["errors"]["design"] == "design_update_typography" and not entry.options, blocked
            manager.async_abort(blocked["flow_id"])
        box_rt.data["typography_v1"] = True
        review_type = await import_design(type_look)
        assert review_type["step_id"] == "review_design", review_type
        # The cached Pro badge is stale. The live TV still reports Free.
        denied = await manager.async_configure(review_type["flow_id"], {"confirm": True})
        assert denied["errors"]["base"] == "design_pro" and not entry.options, denied
        manager.async_abort(denied["flow_id"])
        box_rt.data["pro"] = False
        print("PASS individual text imports check the receiver, live tier and neutral defaults before accounting")
        stops = {"surface": "sweep", "gradient_stops": "auto@4,#90001122@64,auto@100"}
        for patch_data in ({"style": {"gradient_stops": "auto@9,auto@8,auto@100"}}, {"service": "x"}, {"tiles": [{"tap_service": "x"}, {}]}, {"style": {"tap_service": "x"}},
                           {"labels": ["x"*25]}, {"panel": {"dock_opacity": True}},
                           {"style": {"chip_padding": "huge"}}, {"name": "x\ny"}, {"v": True}):
            bad = await import_design({**design, **patch_data})
            assert bad["errors"]["design"] == "invalid_design", bad
            manager.async_abort(bad["flow_id"])
        for patch_data in ({"panel": {"layout": "grid"}}, {"labels": ["a"] * 4, "tiles": [{}] * 4},
                           {"tiles": [stops, {}]}, {"style": {"gradient_stops": stops["gradient_stops"]}},
                           {"style": {"surface": "gradient"}}):
            paid = await import_design({**design, **patch_data})
            assert paid["errors"]["design"] == "design_pro", paid
            manager.async_abort(paid["flow_id"])
        for style in ({"blur": "soft"}, {"surface": "tinted"}, {"frame_accent": "brackets"},
                      {"edge_glow": "frame"}, {"layout": "edge_glow"}):
            look = {"v": 1, "kind": "look", "name": "Sample", "style": style}
            paid = await import_design(look)
            assert paid["errors"]["design"] == "design_pro", paid
            manager.async_abort(paid["flow_id"])
        box_rt.data["pro"] = True
        box_rt.data["gradient_stops_v1"] = False
        for patch_data in ({"style": stops}, {"tiles": [{}, stops]}):
            blocked = await import_design({**design, **patch_data})
            assert blocked["errors"]["design"] == "design_update_stops" and not entry.options, blocked
            manager.async_abort(blocked["flow_id"])
        box_rt.data["gradient_stops_v1"] = True
        grad = await import_design({**design, "tiles": [{}, stops]})
        assert grad["step_id"] == "review_design", grad
        manager.async_abort(grad["flow_id"])
        review = await import_design(look)
        assert review["step_id"] == "review_design", review
        box_rt.data["pro"] = False
        lost = await manager.async_configure(review["flow_id"], {"confirm": True})
        assert lost["errors"]["design"] == "design_pro", lost
        manager.async_abort(lost["flow_id"])
        review = await import_design(design)
        assert review["step_id"] == "review_design", review
        from custom_components.herald import studio

        counter = studio.allowance(hass)
        assert counter.rows == []

        async def verify_old_tv_icons():
            from custom_components.herald import layout_import
            # A TV update is needed regardless of the household's remaining saves.
            original = box_rt.data.copy()
            box_rt.data = {**original, "pro": False, "floating_icons_v1": False}
            rows, saved = deepcopy(counter.rows), deepcopy(dict(entry.options))
            icon_design = {"v": 1, "kind": "look", "name": "Corners", "style": {"camera_buttons": "floating"}}
            before_writes = len(b.seen("PUT", "looks/" + layout_import.look_id("Corners")))
            blocked = await import_design(icon_design)
            assert blocked["step_id"] == "import_design" and blocked["errors"] == {"design": "design_update_icons"}, blocked
            assert len(b.seen("PUT", "looks/" + layout_import.look_id("Corners"))) == before_writes
            assert counter.rows == rows and saved == entry.options
            manager.async_abort(blocked["flow_id"])
            box_rt.data = original

        await verify_old_tv_icons()
        assert "your one free import" in review["description_placeholders"]["summary"]
        binding = {"slot_1": "light.desk", "slot_2": "camera.front", "confirm": False}
        no = await manager.async_configure(review["flow_id"], binding)
        assert no["errors"]["confirm"] == "confirm_design" and not entry.options
        binding["confirm"] = True
        dup = await manager.async_configure(review["flow_id"], {**binding, "slot_2": "light.desk"})
        assert dup["errors"]["base"] == "design_entities" and not entry.options
        assert counter.rows == []
        saved = await manager.async_configure(review["flow_id"], binding)
        assert saved["type"] == "create_entry" and len(counter.rows) == 1
        assert entry.options["quick_controls"] == ["light.desk", "camera.front"]
        assert entry.options["quick_controls_overrides"]["light.desk"]["name"] == "Lamp"
        assert entry.options["quick_controls_style"]["chip_padding"] == "roomy"
        assert entry.options["quick_controls_overrides"]["light.desk"]["style"]["chip_padding"] == "compact"
        assert entry.options["quick_controls_overrides"]["light.desk"]["icon_on"] == "bell"
        from custom_components.herald.layout_import import bind_controls, parse_design
        from custom_components.herald.quick_controls import normalize_style
        typed = parse_design(json.dumps({**design, "style": type_style}), True)
        panel = bind_controls(typed, ["light.desk", "light.lamp"], {})["quick_controls_style"]
        assert normalize_style({**panel, "title_font": "serif"}) == panel
        assert all(panel[k] == v for k, v in type_style.items())
        assert normalize_style({"chip_font": "ftp://example.invalid", "chip_font_weight": "bold!",
                                "chip_text_scale": 101}) == {}
        gradient = parse_design(json.dumps({**design, "tiles": [stops, {"gradient_stops": "auto"}]}), True)
        applied = bind_controls(gradient, ["light.desk", "light.lamp"], {})["quick_controls_overrides"]
        assert normalize_style(applied["light.desk"]["style"]) == stops
        assert applied["light.lamp"]["style"]["gradient_stops"] == "auto"
        local = {"quick_controls_overrides": {"light.desk": {"confirm": True, "tap_service": "light.toggle"}},
                 "other": "keep"}
        mapped = bind_controls(parse_design(json.dumps(design), False), ["light.desk", "camera.front"], local)
        assert mapped["other"] == "keep"
        stamp = {"pattern": "grid", "pattern_mode": "single", "pattern_x": 100, "pattern_y": 0, "pattern_scale": 600}
        placed = bind_controls(parse_design(json.dumps({**design, "tiles": [stamp, {}]}), True),
                               ["light.desk", "camera.front"], mapped)
        assert normalize_style(placed["quick_controls_overrides"]["light.desk"]["style"]) == {
            "chip_padding": "compact", **stamp
        }
        inherited = bind_controls(parse_design(json.dumps({**design, "tiles": [{"pattern": "inherit"}, {}]}), False),
                                  ["light.desk", "camera.front"], placed)
        first = inherited["quick_controls_overrides"]["light.desk"]
        assert first["style"] == {"chip_padding": "compact"}
        assert first["confirm"] and first["tap_service"] == "light.toggle"
        previous = bind_controls(parse_design(json.dumps({**design, "tiles": [
            {"pattern": "custom", "pattern_tile": tile_mask, "pattern_spacing": "wide", "text_color": "#AAFFBB"}, {}
        ]}), True), ["light.desk", "camera.front"], local)
        replaced = bind_controls(parse_design(json.dumps(design), False), ["light.desk", "camera.front"], previous)
        tile = replaced["quick_controls_overrides"]["light.desk"]
        assert tile["style"] == {"text_color": "#AAFFBB", "chip_padding": "compact"}, tile
        assert tile["tap_service"] == "light.toggle" and tile["icon_on"] == "bell"
        assert previous["quick_controls_overrides"]["light.desk"]["style"]["pattern_tile"] == tile_mask
        assert mapped["quick_controls_overrides"]["light.desk"]["confirm"]
        assert mapped["quick_controls_overrides"]["light.desk"]["tap_service"] == "light.toggle"
        assert not local["quick_controls_overrides"]["light.desk"].get("name")
        old_options = dict(entry.options)
        ink = {"v": 1, "kind": "look", "name": "Ink",
               "style": {"padding": "compact", "background": "#112233"}}
        # A Free controls panel used this installation's only import.
        await verify_old_tv_icons()
        print("PASS unsupported floating icons prompt for a TV update before or after the Free limit")
        review = await import_design(ink)
        assert review["step_id"] == "import_limit" and review["type"] == "menu", review
        assert review["menu_options"] == ["pro", "check_import", "import_design", "studio"]
        assert set(review["data_schema"].schema) == {"next_step_id"} and entry.options == old_options
        non_play_hint = review["description_placeholders"]["pro_hint"]
        assert pro_import_url in non_play_hint, non_play_hint
        assert "TV Pro" in non_play_hint and "Complete" not in non_play_hint, non_play_hint
        flow = review["flow_id"]
        with patch.object(studio, "live_pro", side_effect=OSError):
            offline = await manager.async_configure(flow, {"next_step_id": "check_import"})
        assert "reach" in offline["description_placeholders"]["status"]
        assert pro_import_url in offline["description_placeholders"]["pro_hint"]
        unpaid = await manager.async_configure(flow, {"next_step_id": "check_import"})
        assert "Free" in unpaid["description_placeholders"]["status"]
        again = await manager.async_configure(flow, {"next_step_id": "import_design"})
        assert again["step_id"] == "import_design" and entry.options == old_options
        manager.async_abort(flow)
        with patch.object(box_rt, "data", dict(box_rt.data, edition="play")):
            play_limit = await import_design(ink)
            assert play_limit["step_id"] == "import_limit", play_limit
            play_hint = play_limit["description_placeholders"]["pro_hint"]
            assert herald_pro.PRO_BASE_URL not in play_hint and "https://" not in play_hint, play_hint
            assert "$" not in play_hint, play_hint
            assert "Check this TV again" in play_hint, play_hint
            play_unpaid = await manager.async_configure(play_limit["flow_id"], {"next_step_id": "check_import"})
            assert play_unpaid["step_id"] == "import_limit"
            assert herald_pro.PRO_BASE_URL not in play_unpaid["description_placeholders"]["pro_hint"]
            manager.async_abort(play_limit["flow_id"])
        print("PASS import_limit pro_hint links to Supporter checkout on non-Play TVs and omits external URLs on Play TVs")
        for lang, retry, offline_message in (
            ("de", "TV erneut prüfen", "nicht erreichbar"),
            ("fr", "Revérifier cette télé", "inaccessible"),
            ("ru", "Снова проверить ТВ", "Не удалось"),
            ("it", "Ricontrolla la TV", "non raggiungibile"),
            ("nl", "Deze tv opnieuw controleren", "bereikbaar"),
            ("sl", "Znova preveri ta televizor", "ni dosegljiv"),
            ("sv", "Check this TV again", "reach"),
        ):
            for edition in ("standard", "play"):
                # A pushed event replaces the entire status snapshot, so restore the
                # attribute itself instead of an abandoned dictionary after the test.
                with patch.object(hass.config, "language", lang), patch.object(
                    box_rt, "data", dict(box_rt.data, edition=edition)
                ):
                    limit = await import_design(ink)
                    hint = limit["description_placeholders"]["pro_hint"]
                    if edition == "play":
                        assert retry in hint and "https://" not in hint and "Supporter" not in hint, hint
                    else:
                        assert pro_import_url in hint and "HRLD1" in hint, hint
                    with patch.object(studio, "live_pro", side_effect=OSError):
                        offline = await manager.async_configure(limit["flow_id"], {"next_step_id": "check_import"})
                    assert offline_message in offline["description_placeholders"]["status"], lang
                    retry_limit = await manager.async_configure(limit["flow_id"], {"next_step_id": "check_import"})
                    assert retry_limit["description_placeholders"]["status"], lang
                    assert retry_limit["description_placeholders"]["pro_hint"] == hint
                    manager.async_abort(limit["flow_id"])
        print("PASS localized HA import guidance and offline retries on Play and direct editions")
        # A key entered from the limit menu resumes only that pending design.
        # Use the same synthetic household key as the normal Pro settings flow.
        previous_rows = deepcopy(counter.rows)
        with patch.object(herald_pro, "_PUBLIC_KEY_DER", test_pub_der), patch.object(
            herald_pro, "async_push_license", return_value="ok"
        ):
            pending = await import_design(ink)
            activate = await manager.async_configure(pending["flow_id"], {"next_step_id": "pro"})
            blank = await manager.async_configure(activate["flow_id"], {"license_key": " "})
            assert blank["step_id"] == "pro" and blank["errors"] == {"license_key": "invalid_license"}, blank
            assert entry.options == old_options and counter.rows == previous_rows
            with patch.object(herald_pro, "async_get_clientsession") as client:
                response = client.return_value.post.return_value.__aenter__.return_value
                response.status = 200
                for failure in (json.JSONDecodeError("bad JSON", "<html>", 0),
                                UnicodeDecodeError("utf-8", bytes([255]), 0, 1, "bad text")):
                    response.json.side_effect = failure
                    retry = await manager.async_configure(activate["flow_id"], {"license_key": "test-key"})
                    assert retry["step_id"] == "pro" and retry["errors"] == {"license_key": "cannot_connect"}, retry
                    assert "test-key" not in str(retry)
                    assert entry.options == old_options and counter.rows == previous_rows
            b.flags["pro"] = True
            resumed = await manager.async_configure(activate["flow_id"], {"license_key": good_tv_token})
            assert resumed["step_id"] == "review_design" and resumed["description_placeholders"]["name"] == "Ink", resumed
            assert "Unlimited" in resumed["description_placeholders"]["summary"]
            assert counter.rows == previous_rows and entry.options == old_options
            assert good_tv_token not in str(resumed)
            manager.async_abort(resumed["flow_id"])
            b.flags["pro"] = False
            # Back to Studio discards the pending import, even if the user then opens Pro.
            pending = await import_design(ink)
            back = await manager.async_configure(pending["flow_id"], {"next_step_id": "studio"})
            home = await manager.async_configure(back["flow_id"], {"next_step_id": "init"})
            activate = await manager.async_configure(home["flow_id"], {"next_step_id": "pro"})
            finished = await manager.async_configure(activate["flow_id"], {"license_key": good_tv_token})
            assert finished["type"] == "create_entry" and counter.rows == previous_rows
        print("PASS activation from the import menu resumes review without saving or retaining canceled imports")
        # A different installation can spend its first import on a Look instead.
        other_install = studio.Allowance(hass)
        other_install.rows, other_install.store = [], AsyncMock()
        with patch.object(studio, "allowance", return_value=other_install):
            review = await import_design(ink)
            response = await manager.async_configure(review["flow_id"], {"confirm": True})
            assert response["type"] == "create_entry" and entry.options == old_options, response
            assert len(other_install.rows) == 1
            deadline = other_install.rows[0]["until"]
            review = await import_design({**ink, "style": {"background": "#333333"}})
            assert "Free adjustments" in review["description_placeholders"]["summary"]
            adjusted = await manager.async_configure(review["flow_id"], {"confirm": True})
            assert adjusted["type"] == "create_entry" and other_install.rows[0]["until"] == deadline
            review = await import_design({**design, "name": "Ink"})
            assert review["step_id"] == "import_limit"
            tier = await manager.async_configure(review["flow_id"], {"next_step_id": "pro"})
            assert tier["step_id"] == "pro" and entry.options == old_options
            manager.async_abort(review["flow_id"])
        print("PASS first save works as a Look or panel, shared limit, same-name type change refused")

        with patch.object(studio, "async_get_clientsession") as session:
            post = session.return_value.post
            for outcome, item in (("failed", "not a design"), ("restricted", look)):
                private = await import_design(item)
                manager.async_abort(private["flow_id"])
                await asyncio.sleep(0)
                post.assert_not_called()
                shared = await import_design(item, report=True)
                manager.async_abort(shared["flow_id"])
                await until(lambda: post.called)
                post.assert_called_once_with(
                    f"{herald_pro.PRO_BASE_URL}/v1/studio/outcome", data=outcome.encode("ascii"), allow_redirects=False,
                )
                post.reset_mock()
            cancelled = await import_design(design, report=True)
            manager.async_abort(cancelled["flow_id"])
            await asyncio.sleep(0)
            post.assert_not_called()
            post.side_effect = TimeoutError
            opted = await import_design(design, report=True)
            saved = await manager.async_configure(opted["flow_id"], binding)
            assert saved["type"] == "create_entry"
            await until(lambda: post.called)
            post.assert_called_once_with(
                f"{herald_pro.PRO_BASE_URL}/v1/studio/outcome", data=b"saved", allow_redirects=False,
            )
            assert "report_outcome" not in entry.options
        print("PASS reporting is per attempt, off by default, outcome-only and optional on outages")

        # Reload the original installation from disk, adjust a panel and keep the deadline.
        original = [r["until"] for r in counter.rows]
        assert len(original) == 1
        counter.rows = None
        review = await import_design({**design, "labels": ["Light", "Door"]})
        assert "Free adjustments" in review["description_placeholders"]["summary"], review
        result = await manager.async_configure(review["flow_id"], binding)
        assert result["type"] == "create_entry", result
        assert [r["until"] for r in counter.rows] == original
        # An expired controls import can only be verified after the slots are filled.
        with patch.object(studio, "time", SimpleNamespace(time=lambda: original[0])):
            panel = {**design, "labels": ["Light", "Door"]}
            review = await import_design(panel)
            assert "same entities" in review["description_placeholders"]["summary"]
            exact = await manager.async_configure(review["flow_id"], binding)
            assert exact["type"] == "create_entry"
            before = deepcopy(dict(entry.options))
            review = await import_design(panel)
            changed = await manager.async_configure(review["flow_id"], {**binding, "slot_1": "light.hall"})
            assert changed["step_id"] == "import_limit" and entry.options == before
            manager.async_abort(review["flow_id"])
        another = {**design, "name": "Other"}
        counter.rows = None
        review = await import_design(another)
        assert review["step_id"] == "import_limit"
        back = await manager.async_configure(review["flow_id"], {"next_step_id": "studio"})
        assert back["step_id"] == "studio"
        manager.async_abort(review["flow_id"])
        assert [r["until"] for r in counter.rows] == original
        box_rt.data["pro"] = True
        review = await import_design(another)
        # The coordinator still says Pro, but the TV has already been deactivated.
        denied = await manager.async_configure(review["flow_id"], binding)
        assert denied["step_id"] == "import_limit", denied
        before_pro = deepcopy(counter.rows)
        # A freshly activated TV can resume the same code, even before a poll.
        box_rt.data["pro"] = False
        b.flags["pro"] = True
        resumed = await manager.async_configure(review["flow_id"], {"next_step_id": "check_import"})
        assert resumed["step_id"] == "review_design" and "Unlimited" in resumed["description_placeholders"]["summary"]
        assert counter.rows == before_pro
        # The options form can be resubmitted several times before the coordinator polls.
        for _ in range(2):
            retry = await manager.async_configure(review["flow_id"], {**binding, "confirm": False})
            assert retry["step_id"] == "review_design" and retry["errors"] == {"confirm": "confirm_design"}
            assert "Unlimited" in retry["description_placeholders"]["summary"]
            assert counter.rows == before_pro
        b.flags["pro"] = False
        lost = await manager.async_configure(review["flow_id"], binding)
        assert lost["step_id"] == "import_limit" and counter.rows == before_pro
        b.flags["pro"] = True
        await manager.async_configure(review["flow_id"], {"next_step_id": "check_import"})
        result = await manager.async_configure(review["flow_id"], binding)
        assert result["type"] == "create_entry" and counter.rows == before_pro
        box_rt.data["pro"] = False
        print("PASS Studio shared allowance survives reload, adjustment and Pro bypass")

        b.flags["pro"] = False
        await studio_allowance_checks(hass)

        class ThemeResponse:
            status = 200
            async def __aenter__(self):
                return self
            async def __aexit__(self, *args):
                pass
        reply = ThemeResponse()
        def mock_theme(data, code="HT-7KAM-R8QW"):
            reply.content = asyncio.StreamReader()
            reply.content.feed_data(json.dumps({"theme": {"code": code, "design": data}}).encode())
            reply.content.feed_eof()
        mock_theme(another)
        with patch.object(studio, "async_get_clientsession") as session:
            session.return_value.get.return_value = reply
            assert await studio.resolve(hass, "https://invalid.example") == "https://invalid.example"
            session.assert_not_called()
            assert json.loads(await studio.resolve(hass, "ht 7kam r8qw")) == another
            session.return_value.get.assert_called_once_with(
                f"{herald_pro.PRO_BASE_URL}/v1/themes/HT-7KAM-R8QW", allow_redirects=False)
            mock_theme(look)
            paid = await import_design("HT-7KAM-R8QW")
            assert paid["errors"]["design"] == "design_pro", paid
            manager.async_abort(paid["flow_id"])
            mock_theme(another)
            review = await import_design("HT-7KAM-R8QW")
            assert review["step_id"] == "import_limit"
            manager.async_abort(review["flow_id"])
            for payload, code in [(another, "HT-BASE-CLAS"), ("x" * 17000, "HT-7KAM-R8QW")]:
                mock_theme(payload, code)
                failed = await import_design("HT-7KAM-R8QW")
                assert failed["errors"]["design"] == "design_lookup", failed
                manager.async_abort(failed["flow_id"])
            reply.status = 302
            try:
                await studio.resolve(hass, "HT-7KAM-R8QW")
                assert False
            except studio.LookupFailed:
                pass
        print("PASS short code lookup is explicit, bounded to Herald and refuses redirects")

        free = await submenu("studio")
        assert free["menu_options"] == ["starter_yaml", "monitor_guide", "import_design", "init"]
        manager.async_abort(free["flow_id"])
        for gated in ("share_design", "remove_theme"):
            box_rt.data["pro"] = True
            licensed = await submenu("studio")
            assert licensed["menu_options"] == ["starter_yaml", "monitor_guide", "import_design", "share_design", "remove_theme", "init"]
            box_rt.data["pro"] = False
            denied = await manager.async_configure(licensed["flow_id"], {"next_step_id": gated})
            assert denied["type"] == "abort" and denied["reason"] == "theme_pro"
        box_rt.data["pro"] = True
        previous = deepcopy(dict(entry.options))
        with (patch.object(herald_pro, "_PUBLIC_KEY_DER", test_pub_der),
              patch.object(herald_pro, "async_stored_token", AsyncMock(return_value=good_tv_token)),
              patch.object(studio, "async_get_clientsession") as session):
            service = session.return_value
            reply.status = 200
            service.post.return_value = reply

            async def theme_step(name):
                menu = await submenu("studio")
                return await manager.async_configure(menu["flow_id"], {"next_step_id": name})

            first = await theme_step("share_design")
            flow = first["flow_id"]
            bad = await manager.async_configure(flow, {"design": json.dumps({**design, "service": "bad"})})
            assert bad["errors"]["design"] == "invalid_design"
            review = await manager.async_configure(flow, {"design": json.dumps(design)})
            assert review["step_id"] == "publish_theme" and "Lamp" in review["description_placeholders"]["summary"]
            refused = await manager.async_configure(flow, {"listed": False, "confirm": False})
            assert refused["errors"]["confirm"] == "theme_confirm"
            box_rt.data["pro"] = False
            lost = await manager.async_configure(flow, {"listed": False, "confirm": True})
            assert lost["errors"]["base"] == "theme_pro"
            service.post.assert_not_called()
            box_rt.data["pro"] = True
            b.flags["pro"] = True
            reply.content = asyncio.StreamReader()
            reply.content.feed_data(b'{"theme":{"code":"HT-7KAM-R8QW","listed":false}}')
            reply.content.feed_eof()
            result = await manager.async_configure(flow, {"listed": False, "confirm": True})
            assert result["step_id"] == "theme_created", result
            assert result["description_placeholders"]["code"] == "HT-7KAM-R8QW"
            assert good_tv_token not in str(result)
            service.post.assert_called_once_with(
                f"{herald_pro.PRO_BASE_URL}/v1/themes", headers={"Authorization": f"Bearer {good_tv_token}"},
                json={"consent": True, "listed": False, "design": design}, allow_redirects=False,
            )
            assert (await manager.async_configure(flow, {}))["type"] == "create_entry"
            remove = await theme_step("remove_theme")
            reply.content = asyncio.StreamReader()
            reply.content.feed_data(b'{"removed":true}')
            reply.content.feed_eof()
            result = await manager.async_configure(remove["flow_id"], {"code": "ht 7kam r8qw", "confirm": True})
            assert result["type"] == "create_entry"
            assert service.post.call_args.args == (f"{herald_pro.PRO_BASE_URL}/v1/themes/HT-7KAM-R8QW/remove",)
            assert service.post.call_args.kwargs["allow_redirects"] is False
            assert entry.options == previous and [r["until"] for r in counter.rows] == original
        box_rt.data["pro"] = False
        print("PASS household-authorized theme creation, removal, confirmation and Pro loss without TV writes")
        hass.config_entries.async_update_entry(entry, options={})
        free_menu = await manager.async_init(entry.entry_id)
        free_init = await manager.async_configure(free_menu["flow_id"], {"next_step_id": "quick_controls"})
        free_err = await manager.async_configure(
            free_init["flow_id"],
            {
                "quick_controls": ["light.qc_0", "light.qc_1", "light.qc_2", "light.qc_3"],
                "panel_styling": {},
                "hud_behavior": {},
                "advanced_overrides": {},
            },
        )
        assert free_err["type"] == "form" and free_err["errors"]["quick_controls"] == "too_many_entities_free", free_err
        # Legacy pre-0.7.0 TV missing 'pro' (and/or 'style_v3') fails closed to Free cap and shows upgrade note.
        legacy_data = {k: v for k, v in (box_rt.data or {}).items() if k not in ("pro", "pro_source", "style_v3")}
        box_rt.data = legacy_data
        assert box_rt.quick_controls._is_pro() is False
        legacy_menu = await manager.async_init(entry.entry_id)
        legacy_init = await manager.async_configure(legacy_menu["flow_id"], {"next_step_id": "quick_controls"})
        assert "older Herald app" in legacy_init["description_placeholders"]["tv_summary"], legacy_init
        legacy_err = await manager.async_configure(
            legacy_init["flow_id"],
            {
                "quick_controls": ["light.qc_0", "light.qc_1", "light.qc_2", "light.qc_3"],
                "panel_styling": {},
                "hud_behavior": {},
                "advanced_overrides": {},
            },
        )
        assert legacy_err["type"] == "form" and legacy_err["errors"]["quick_controls"] == "too_many_entities_free", legacy_err
        box_rt.data = {**(box_rt.data or {}), "style_v3": True, "pro": True, "pro_source": "license"}
        herald_pro._PUBLIC_KEY_DER = test_pub_der
        try:
            saved_settings = dict(settings.options)
            standalone = await manager.async_init(settings.entry_id)
            blank = await manager.async_configure(standalone["flow_id"], {"next_step_id": "pro"})
            closed = await manager.async_configure(blank["flow_id"], {"license_key": " "})
            assert closed["type"] == "create_entry" and settings.options == saved_settings
            print("PASS blank keys preserve saved settings, pending imports and retries after malformed replies")
            pro_menu = await manager.async_init(settings.entry_id)
            assert "pro" in pro_menu["menu_options"], pro_menu
            pro_form = await manager.async_configure(pro_menu["flow_id"], {"next_step_id": "pro"})
            assert pro_flow_url in pro_form["description_placeholders"]["pro_guidance"], pro_form
            # Forged/unverified HRLD1 token is rejected locally before saving.
            bad_res = await manager.async_configure(pro_form["flow_id"], {"license_key": "HRLD1.FORGED.SIG"})
            assert bad_res["type"] == "form" and bad_res["errors"]["license_key"] == "invalid_license", bad_res
            good_token = sign_test_pro_token(test_priv, "ord_cfg_flow_1")
            await manager.async_configure(bad_res["flow_id"], {"license_key": good_token})
            assert settings.options.get("pro_license_token") == good_token
            assert await herald_pro.async_stored_token(hass) == good_token
            sp_diag = await async_get_config_entry_diagnostics(hass, settings)
            assert sp_diag["options"]["pro_license_configured"] is True
            assert good_token not in str(sp_diag)

            # A subscription entered later doesn't replace the saved permanent license. Clearing it first does.
            handled = {}
            stop_listening = hass.bus.async_listen(
                "herald_event", callback(lambda e: handled.update({e.data["device_id"]: e.data["seq"]}))
            )
            before = len(b.events)

            async def enter(**form):
                sent = len(b.seen("POST", "license"))
                menu = await manager.async_init(settings.entry_id)
                page = await manager.async_configure(menu["flow_id"], {"next_step_id": "pro"})
                done = await manager.async_configure(page["flow_id"], form)
                assert done["type"] == "create_entry", done
                # The TV answers a push with license.changed. Home Assistant saves the TV's license when it
                # handles that event, so let it finish before the next step clears the license.
                # Handling one can push again, so look at the newest each time.
                if len(b.seen("POST", "license")) > sent:
                    await until(lambda: handled.get(box_rt.device_id, 0) >= echoes()[-1])
                return settings.options.get("pro_license_token"), await herald_pro.async_stored_token(hass)

            def pushed():
                return [body["token"] for body in b.seen("POST", "license")]

            def echoes():
                return [e["seq"] for e in b.events[before:] if e["type"] == "license.changed"]

            monthly = sign_test_pro_token(test_priv, "sub_cfg_flow_1", exp=int(time.time()) + 3600)
            # The TV has the stored permanent license. A weaker key is never sent and keeps per-TV opt-outs.
            b.install_license(good_token)
            await until(lambda: handled.get(box_rt.device_id, 0) >= echoes()[-1] if echoes() else False)
            await herald_pro.async_set_device_opt_out(hass, "tv-that-said-no", True)
            assert await enter(license_key=monthly) == (good_token, good_token)
            assert monthly not in pushed(), pushed()
            assert b.license_token == good_token
            assert "tv-that-said-no" in hass.data["herald"]["pro_opted_out"]
            assert await enter(clear_license=True) == (None, None)
            assert await enter(license_key=monthly) == (monthly, monthly)
            assert await enter(license_key=good_token) == (good_token, good_token)
            assert b.license_token == good_token and monthly not in pushed(), pushed()
            stop_listening()
            print("PASS a subscription key keeps a saved permanent license until it is cleared, and never reaches a TV")
        finally:
            herald_pro._PUBLIC_KEY_DER = orig_pub_der
        print("PASS TV quick-control options default to bottom_right grid/square/panel, validate & clear Quick Controls fields, and show entity names in labels")
        # T03: Per-TV ADB update options flow (auth error refusal, legacy edition_unknown refusal, enable & preserve QC)
        from custom_components.herald import adb_updater as _adb_upd

        adb_menu = await submenu("tv_settings")
        assert "adb_updates" in adb_menu["menu_options"], adb_menu
        adb_form = await manager.async_configure(adb_menu["flow_id"], {"next_step_id": "adb_updates"})
        # Opening the ADB updates form does NOT eagerly write a key to disk before the user enables it
        assert not Path(hass.config.path(".storage", "herald_adbkey")).exists()
        # Auth refusal keeps form open without saving
        with patch.object(_adb_upd, "test_adb_connection", side_effect=_adb_upd.AdbUpdateError("adb_auth_required", "auth")):
            auth_err = await manager.async_configure(
                adb_form["flow_id"],
                {"adb_update_enabled": True, "adb_port": 5555, "adb_edition": "auto", "adb_key_path": ""},
            )
            assert auth_err["type"] == "form" and auth_err["errors"]["base"] == "adb_auth_required", auth_err
        # Legacy TV without edition refuses "auto" cleanly
        orig_ed = box_rt.data.pop("edition", None)
        try:
            ed_err = await manager.async_configure(
                auth_err["flow_id"],
                {"adb_update_enabled": True, "adb_port": 5555, "adb_edition": "auto", "adb_key_path": ""},
            )
            assert ed_err["type"] == "form" and ed_err["errors"]["base"] == "edition_unknown", ed_err
        finally:
            if orig_ed is not None:
                box_rt.data["edition"] = orig_ed
        # Succeeding ADB test saves adb_update_* options while preserving existing quick_controls options
        with patch.object(_adb_upd, "test_adb_connection", new=AsyncMock(return_value="/data/app/base.apk")):
            saved_adb = await manager.async_configure(
                ed_err["flow_id"],
                {"adb_update_enabled": True, "adb_port": 5556, "adb_edition": "auto", "adb_key_path": ""},
            )
            assert saved_adb["type"] == "create_entry", saved_adb
        assert entry.options.get("adb_update_enabled") is True
        assert entry.options.get("adb_port") == 5556
        assert entry.options.get("adb_edition") == "auto"
        assert entry.options["adb_auto_update_enabled"] is True
        adb_menu = await submenu("tv_settings")
        auto_form = await manager.async_configure(adb_menu["flow_id"], {"next_step_id": "adb_updates"})
        assert auto_form["data_schema"]({})["adb_auto_update_enabled"] is True
        with patch.object(_adb_upd, "test_adb_connection", side_effect=AssertionError("TV is offline")):
            saved_manual = await manager.async_configure(
                auto_form["flow_id"],
                {"adb_update_enabled": True, "adb_auto_update_enabled": False, "adb_port": 5556,
                 "adb_edition": "auto", "adb_key_path": ""},
            )
        assert saved_manual["type"] == "create_entry", saved_manual
        assert entry.options["adb_update_enabled"] and entry.options["adb_restart_enabled"]
        assert entry.options["adb_auto_update_enabled"] is False
        print("PASS TV ADB update options validate authorization, default on, and allow offline opt-out")
        # T06: Remote keys options flow (learn, add, edit, remove, errors, id helper)
        from custom_components.herald.config_flow import remote_key_id

        assert remote_key_id("Netflix", set()) == "netflix"
        assert remote_key_id("Netflix", {"netflix"}) == "netflix_2"
        assert remote_key_id("!!", set()) == "key"

        opts_before_rk = dict(entry.options)
        b.flags["remote_keys_v1"] = True
        await box_rt.async_refresh()
        await until(lambda: box_rt.remote_keys is not None)

        rk_init = await submenu("tv_settings")
        assert "remote_keys" in rk_init["menu_options"], rk_init
        assert rk_init["menu_options"].index("remote_keys") < rk_init["menu_options"].index("adb_updates")
        rk_menu = await manager.async_configure(rk_init["flow_id"], {"next_step_id": "remote_keys"})
        assert rk_menu["menu_options"] == ["remote_keys_add", "tv_settings"], rk_menu

        settings_menu = await manager.async_configure(rk_menu["flow_id"], {"next_step_id": "tv_settings"})
        assert settings_menu["menu_options"] == rk_init["menu_options"]
        rk_menu = await manager.async_configure(settings_menu["flow_id"], {"next_step_id": "remote_keys"})
        rk_add = await manager.async_configure(rk_menu["flow_id"], {"next_step_id": "remote_keys_add"})
        assert rk_add["step_id"] == "remote_keys_add"
        b.next["POST", "remote_keys/learn"] = (408, {"ok": False, "error": "no key"})
        rk_timeout = await manager.async_configure(rk_add["flow_id"], {})
        assert rk_timeout["type"] == "form" and rk_timeout["errors"]["base"] == "no_key", rk_timeout

        b.next["POST", "remote_keys/learn"] = (409, {"ok": False, "error": "shortcut off"})
        rk_off = await manager.async_configure(rk_timeout["flow_id"], {})
        assert rk_off["type"] == "form" and rk_off["errors"]["base"] == "shortcut_off", rk_off

        b.next["POST", "remote_keys/learn"] = (409, {"ok": False, "error": "shortcuts paused"})
        rk_paused = await manager.async_configure(rk_off["flow_id"], {})
        assert rk_paused["type"] == "form" and rk_paused["errors"]["base"] == "shortcuts_paused", rk_paused

        b.next["POST", "remote_keys/learn"] = (409, {"ok": False, "error": "learning"})
        rk_busy = await manager.async_configure(rk_paused["flow_id"], {})
        assert rk_busy["type"] == "form" and rk_busy["errors"]["base"] == "learning", rk_busy

        b.next["POST", "remote_keys/learn"] = (500, {"ok": False, "error": "store failed"})
        rk_down = await manager.async_configure(rk_busy["flow_id"], {})
        assert rk_down["type"] == "form" and rk_down["errors"]["base"] == "tv_unreachable", rk_down

        b.next["POST", "remote_keys/learn"] = (
            200,
            {
                "ok": True,
                "key_code": 191,
                "key_name": "Button 4",
                "device": "dev-abc",
                "device_name": "G20 remote",
            },
        )
        rk_name = await manager.async_configure(rk_off["flow_id"], {})
        assert rk_name["step_id"] == "remote_keys_name", rk_name
        assert b.seen("POST", "remote_keys/learn")[-1] == {"timeout": 20}

        b.next["PUT", "remote_keys"] = (402, {"ok": False, "error": "Herald Pro required for remote key triggers"})
        rk_pro_err = await manager.async_configure(
            rk_name["flow_id"],
            {
                "name": "Netflix",
                "press": "event",
                "hold": "hud",
                "double": "none",
                "keep_normal": False,
                "only_this_remote": True,
            },
        )
        assert rk_pro_err["type"] == "form" and rk_pro_err["errors"]["base"] == "pro_required", rk_pro_err

        b.next["PUT", "remote_keys"] = (409, {"ok": False, "error": "revision changed"})
        rk_rev_err = await manager.async_configure(
            rk_pro_err["flow_id"],
            {
                "name": "Netflix",
                "press": "event",
                "hold": "hud",
                "double": "none",
                "keep_normal": False,
                "only_this_remote": True,
            },
        )
        assert rk_rev_err["type"] == "form" and rk_rev_err["errors"]["base"] == "revision_changed", rk_rev_err

        b.next["PUT", "remote_keys"] = (400, {"ok": False, "error": "bad remote key", "field": "keys[0].name"})
        rk_bad_err = await manager.async_configure(
            rk_rev_err["flow_id"],
            {
                "name": "Netflix",
                "press": "event",
                "hold": "hud",
                "double": "none",
                "keep_normal": False,
                "only_this_remote": True,
            },
        )
        assert rk_bad_err["type"] == "form" and rk_bad_err["errors"]["base"] == "invalid_key", rk_bad_err

        rk_saved = await manager.async_configure(
            rk_bad_err["flow_id"],
            {
                "name": "Netflix",
                "press": "event",
                "hold": "hud",
                "double": "none",
                "keep_normal": False,
                "only_this_remote": True,
            },
        )
        assert rk_saved["type"] == "create_entry", rk_saved
        assert b.seen("PUT", "remote_keys")[-1] == {
            "revision": 0,
            "keys": [
                {
                    "id": "netflix",
                    "name": "Netflix",
                    "key_code": 191,
                    "device": "dev-abc",
                    "device_name": "G20 remote",
                    "press": "event",
                    "hold": "hud",
                    "double": "none",
                    "keep_normal": False,
                }
            ],
        }
        assert dict(entry.options) == opts_before_rk

        rk_init2 = await submenu("tv_settings")
        rk_menu2 = await manager.async_configure(rk_init2["flow_id"], {"next_step_id": "remote_keys"})
        assert rk_menu2["menu_options"] == ["remote_keys_add", "remote_keys_edit", "remote_keys_remove", "tv_settings"], rk_menu2
        rk_pick = await manager.async_configure(rk_menu2["flow_id"], {"next_step_id": "remote_keys_edit"})
        rk_edit = await manager.async_configure(rk_pick["flow_id"], {"key": "netflix"})
        assert rk_edit["step_id"] == "remote_keys_edit", rk_edit
        rk_edited = await manager.async_configure(
            rk_edit["flow_id"],
            {
                "name": "Movies",
                "press": "event",
                "hold": "none",
                "double": "event",
                "keep_normal": True,
                "only_this_remote": False,
            },
        )
        assert rk_edited["type"] == "create_entry", rk_edited
        assert b.seen("PUT", "remote_keys")[-1] == {
            "revision": 1,
            "keys": [
                {
                    "id": "netflix",
                    "name": "Movies",
                    "key_code": 191,
                    "device": None,
                    "device_name": "G20 remote",
                    "press": "event",
                    "hold": "none",
                    "double": "event",
                    "keep_normal": True,
                }
            ],
        }

        # Samsung hands a learned button to Herald alone, so the form offers no normal action there.
        with patch.dict(box_rt.data, {"edition": "tizen"}):
            rk_samsung = await submenu("tv_settings")
            rk_samsung = await manager.async_configure(rk_samsung["flow_id"], {"next_step_id": "remote_keys"})
            rk_samsung = await manager.async_configure(rk_samsung["flow_id"], {"next_step_id": "remote_keys_edit"})
            rk_samsung = await manager.async_configure(rk_samsung["flow_id"], {"key": "netflix"})
            assert "keep_normal" not in {str(field) for field in rk_samsung["data_schema"].schema}, rk_samsung
            rk_samsung = await manager.async_configure(
                rk_samsung["flow_id"], {"name": "Movies", "press": "monitor", "hold": "none", "double": "none"}
            )
            assert rk_samsung["type"] == "create_entry", rk_samsung
        samsung_key = b.seen("PUT", "remote_keys")[-1]["keys"][0]
        assert (samsung_key["press"], samsung_key["keep_normal"]) == ("monitor", False), samsung_key

        rk_init3 = await submenu("tv_settings")
        rk_menu3 = await manager.async_configure(rk_init3["flow_id"], {"next_step_id": "remote_keys"})
        rk_rem = await manager.async_configure(rk_menu3["flow_id"], {"next_step_id": "remote_keys_remove"})
        rk_removed = await manager.async_configure(rk_rem["flow_id"], {"key": "netflix"})
        assert rk_removed["type"] == "create_entry", rk_removed
        assert b.seen("PUT", "remote_keys")[-1] == {"revision": 3, "keys": []}
        assert box_rt.remote_keys["keys"] == []
        assert dict(entry.options) == opts_before_rk
        print("PASS remote keys options flow learns, edits and removes keys")

        # TV control options: menu entry appears only when tv_control_v1 is True and stores tv_volume_enabled.
        b.flags["tv_control_v1"] = False
        await box_rt.async_refresh()
        no_tv_menu = await submenu("tv_settings")
        assert "tv_control" not in no_tv_menu["menu_options"], no_tv_menu
        b.flags["tv_control_v1"] = True
        await box_rt.async_refresh()
        tv_menu = await submenu("tv_settings")
        assert "tv_control" in tv_menu["menu_options"], tv_menu
        assert tv_menu["menu_options"].index("tv_control") < tv_menu["menu_options"].index("adb_updates"), tv_menu
        tv_form = await manager.async_configure(tv_menu["flow_id"], {"next_step_id": "tv_control"})
        assert tv_form["step_id"] == "tv_control", tv_form
        assert "Remote shortcut edition" in (tv_form.get("description_placeholders") or {}).get("edition_note", ""), tv_form
        tv_saved = await manager.async_configure(tv_form["flow_id"], {"tv_volume_enabled": True})
        assert tv_saved["type"] == "create_entry", tv_saved
        assert entry.options.get("tv_volume_enabled") is True, entry.options
        tv_menu2 = await submenu("tv_settings")
        tv_form2 = await manager.async_configure(tv_menu2["flow_id"], {"next_step_id": "tv_control"})
        tv_saved2 = await manager.async_configure(tv_form2["flow_id"], {"tv_volume_enabled": False})
        assert tv_saved2["type"] == "create_entry", tv_saved2
        assert entry.options.get("tv_volume_enabled") is False, entry.options

        # Edition-aware menu and TV control descriptions for standard vs play editions.
        orig_ed_tv = b.flags.get("edition")
        orig_state_tv = b.flags.get("tv_state_v1")
        try:
            b.flags["edition"] = "standard"
            b.flags["tv_state_v1"] = False
            await box_rt.async_refresh()
            std_menu = await submenu("tv_settings")
            assert "adb_updates" in std_menu["menu_options"], std_menu
            assert "tv_control" in std_menu["menu_options"], std_menu
            std_tv_form = await manager.async_configure(std_menu["flow_id"], {"next_step_id": "tv_control"})
            std_note = (std_tv_form.get("description_placeholders") or {}).get("edition_note", "")
            assert "Standard edition" in std_note and "Remote shortcut APK" in std_note, std_note

            b.flags["edition"] = "play"
            b.flags["tv_state_v1"] = False
            await box_rt.async_refresh()
            play_menu = await submenu("tv_settings")
            assert "adb_updates" not in play_menu["menu_options"], play_menu
            assert "tv_control" in play_menu["menu_options"], play_menu
            play_tv_form = await manager.async_configure(play_menu["flow_id"], {"next_step_id": "tv_control"})
            play_note = (play_tv_form.get("description_placeholders") or {}).get("edition_note", "")
            assert "Google Play edition" in play_note and "APK" not in play_note and "sideload" not in play_note.lower(), play_note

            # PLAN-20261215-remote-keys-addon T06: with Herald Remote Keys (remote_keys_v1) a Play TV offers
            # repair-only ADB recovery, never ADB updates, and the notes name the add-on.
            assert box_rt.data.get("remote_keys_v1") is True
            assert "adb_recovery" in play_menu["menu_options"], play_menu
            assert "Herald Remote Keys add-on" in play_note and "Home and Back" in play_note, play_note
            options_before_recovery = dict(entry.options)
            recovery_menu = await submenu("tv_settings")
            recovery_form = await manager.async_configure(recovery_menu["flow_id"], {"next_step_id": "adb_recovery"})
            assert recovery_form["type"] == "form" and recovery_form["step_id"] == "adb_recovery", recovery_form
            assert [str(k) for k in recovery_form["data_schema"].schema] == [
                "adb_recovery_enabled", "adb_connection_mode", "adb_port",
                "adb_tls_port", "adb_pair_wireless", "adb_key_path",
            ], recovery_form["data_schema"].schema
            assert "fingerprint" in recovery_form["description_placeholders"]
            with patch.object(_adb_upd, "test_adb_connection", side_effect=_adb_upd.AdbUpdateError("adb_auth_required", "auth")):
                recovery_err = await manager.async_configure(
                    recovery_form["flow_id"], {"adb_recovery_enabled": True, "adb_port": 5558, "adb_key_path": ""}
                )
            assert recovery_err["type"] == "form" and recovery_err["errors"]["base"] == "adb_auth_required", recovery_err
            assert dict(entry.options) == options_before_recovery
            with patch.object(_adb_upd, "test_adb_connection", new=AsyncMock(return_value="/data/app/base.apk")) as tested, \
                    patch.object(_adb_upd, "async_install_release", new=AsyncMock()) as installed:
                recovery_saved = await manager.async_configure(
                    recovery_err["flow_id"], {"adb_recovery_enabled": True, "adb_port": 5558, "adb_key_path": ""}
                )
            assert recovery_saved["type"] == "create_entry", recovery_saved
            assert tested.await_count == 1 and installed.await_count == 0
            assert dict(entry.options) == {
                **options_before_recovery, "adb_recovery_enabled": True, "adb_port": 5558, "adb_key_path": ""
            }, entry.options
            # Turning it off saves without touching ADB.
            off_menu = await submenu("tv_settings")
            off_form = await manager.async_configure(off_menu["flow_id"], {"next_step_id": "adb_recovery"})
            with patch.object(_adb_upd, "test_adb_connection", new=AsyncMock()) as untouched:
                off_saved = await manager.async_configure(off_form["flow_id"], {"adb_recovery_enabled": False})
            assert off_saved["type"] == "create_entry" and untouched.await_count == 0, off_saved
            assert entry.options.get("adb_recovery_enabled") is False
            hass.config_entries.async_update_entry(entry, options=options_before_recovery)
            await hass.async_block_till_done()

            # A Play TV that runs the buttons itself: same menu, and the note sends nobody to the add-on.
            shortcut_before = b.flags.get("remote_shortcut")
            b.flags["remote_shortcut"] = {"provider": "builtin", "enabled": False, "bound": False, "mode": "off",
                                          "target": "monitor", "filtering": False, "keys": 0, "active": 0}
            await box_rt.async_refresh()
            own_menu = await submenu("tv_settings")
            assert "adb_recovery" in own_menu["menu_options"] and "adb_updates" not in own_menu["menu_options"], own_menu
            own_form = await manager.async_configure(own_menu["flow_id"], {"next_step_id": "tv_control"})
            own_note = own_form["description_placeholders"]["edition_note"]
            assert "Remote keys are built in" in own_note and "Herald Remote Keys" not in own_note, own_note
            if shortcut_before is None:
                b.flags.pop("remote_shortcut")
            else:
                b.flags["remote_shortcut"] = shortcut_before

            # Without the add-on a Play TV offers neither ADB updates nor ADB recovery.
            b.flags["remote_keys_v1"] = False
            await box_rt.async_refresh()
            bare_play_menu = await submenu("tv_settings")
            assert "adb_updates" not in bare_play_menu["menu_options"], bare_play_menu
            assert "adb_recovery" not in bare_play_menu["menu_options"], bare_play_menu
            bare_play_form = await manager.async_configure(bare_play_menu["flow_id"], {"next_step_id": "tv_control"})
            bare_play_note = bare_play_form["description_placeholders"]["edition_note"]
            assert "install Herald Remote Keys from Google Play" in bare_play_note, bare_play_note
            assert "APK" not in bare_play_note and "sideload" not in bare_play_note, bare_play_note

            # Standard: the note names the add-on only when the TV reports remote keys; never adb_recovery.
            b.flags["edition"] = "standard"
            await box_rt.async_refresh()
            bare_std_menu = await submenu("tv_settings")
            assert "adb_recovery" not in bare_std_menu["menu_options"], bare_std_menu
            bare_std_form = await manager.async_configure(bare_std_menu["flow_id"], {"next_step_id": "tv_control"})
            bare_std_note = bare_std_form["description_placeholders"]["edition_note"]
            assert "For remote keys" in bare_std_note and "add-on" not in bare_std_note, bare_std_note
            b.flags["remote_keys_v1"] = True
            await box_rt.async_refresh()
            addon_std_menu = await submenu("tv_settings")
            assert "adb_updates" in addon_std_menu["menu_options"], addon_std_menu
            assert "adb_recovery" not in addon_std_menu["menu_options"], addon_std_menu
            addon_std_form = await manager.async_configure(addon_std_menu["flow_id"], {"next_step_id": "tv_control"})
            addon_std_note = addon_std_form["description_placeholders"]["edition_note"]
            assert "Standard edition" in addon_std_note and "Herald Remote Keys add-on" in addon_std_note, addon_std_note
            assert "Home and Back" in addon_std_note and "Remote shortcut APK" in addon_std_note, addon_std_note
            assert "For remote keys" not in addon_std_note, addon_std_note
            for non_android_ed, expected_phrase in (
                ("tizen", "Herald for Tizen"),
                ("webos", "Herald for webOS"),
            ):
                b.flags["edition"] = non_android_ed
                b.flags["tv_state_v1"] = True
                await box_rt.async_refresh()
                na_menu = await submenu("tv_settings")
                assert "adb_updates" not in na_menu["menu_options"], na_menu
                assert "tv_control" in na_menu["menu_options"], na_menu
                na_form = await manager.async_configure(na_menu["flow_id"], {"next_step_id": "tv_control"})
                na_note = (na_form.get("description_placeholders") or {}).get("edition_note", "")
                assert expected_phrase in na_note and "Remote shortcut" not in na_note, na_note
            print("PASS Play TVs with Herald Remote Keys offer repair-only ADB recovery, never ADB updates, and notes name the add-on")
        finally:
            if orig_ed_tv is None:
                b.flags.pop("edition", None)
            else:
                b.flags["edition"] = orig_ed_tv
            if orig_state_tv is None:
                b.flags.pop("tv_state_v1", None)
            else:
                b.flags["tv_state_v1"] = orig_state_tv
            await box_rt.async_refresh()
        print("PASS TV control options flow shows tv_control only with tv_control_v1 and saves tv_volume_enabled")
        with patch.dict(box_rt.data, edition="play", tv_control_v1=False, remote_keys_v1=False):
            bare_play_root = await manager.async_init(entry.entry_id)
            assert "tv_settings" in bare_play_root["menu_options"], bare_play_root
            bare_play_tv = await manager.async_configure(
                bare_play_root["flow_id"], {"next_step_id": "tv_settings"}
            )
            assert bare_play_tv["menu_options"] == ["tv_power", "pages", "offline_warnings", "init"], bare_play_tv
            ow_form = await manager.async_configure(
                bare_play_tv["flow_id"], {"next_step_id": "offline_warnings"}
            )
            assert ow_form["type"] == "form" and ow_form["step_id"] == "offline_warnings", ow_form
            assert "name" in ow_form["description_placeholders"], ow_form
            saved_ow = await manager.async_configure(
                ow_form["flow_id"], {"offline_warnings_enabled": False}
            )
            assert saved_ow["type"] == "create_entry", saved_ow
            assert entry.options.get("offline_warnings_enabled") is False
            ow_diag_off = await async_get_config_entry_diagnostics(hass, entry)
            assert ow_diag_off["entry"]["offline_warnings_enabled"] is False, ow_diag_off["entry"]
            ow_reopen = await submenu("tv_settings")
            ow_form2 = await manager.async_configure(
                ow_reopen["flow_id"], {"next_step_id": "offline_warnings"}
            )
            saved_ow2 = await manager.async_configure(
                ow_form2["flow_id"], {"offline_warnings_enabled": True}
            )
            assert saved_ow2["type"] == "create_entry", saved_ow2
            assert entry.options.get("offline_warnings_enabled") is True
            ow_diag_on = await async_get_config_entry_diagnostics(hass, entry)
            assert ow_diag_on["entry"]["offline_warnings_enabled"] is True, ow_diag_on["entry"]
        print("PASS offline_warnings option is available on bare Play TVs, saves state, and surfaces in diagnostics")

        # Concurrent preference updates (such as disabling offline warnings from Repairs) must not be
        # clobbered by in-flight Quick Controls label drafts, ADB saves, or Pro submits.
        from custom_components.herald import adb_updater as _ow_adb, pro as _ow_pro

        saved_overlap_opts = dict(entry.options or {})
        try:
            # 1) Quick Controls + edit_labels draft open while offline_warnings_enabled flips False.
            hass.states.async_set("light.overlap_lamp", "off", {"friendly_name": "Overlap Lamp"})
            hass.config_entries.async_update_entry(
                entry, options={k: v for k, v in saved_overlap_opts.items() if k != "offline_warnings_enabled"}
            )
            await hass.async_block_till_done()
            qc_root = await manager.async_init(entry.entry_id)
            qc_step = await manager.async_configure(qc_root["flow_id"], {"next_step_id": "quick_controls"})
            lbl_step = await manager.async_configure(
                qc_step["flow_id"],
                {
                    "quick_controls": ["light.overlap_lamp"],
                    "panel_styling": {},
                    "hud_behavior": {"edit_labels": True},
                    "advanced_overrides": {},
                },
            )
            assert lbl_step["step_id"] == "quick_controls_labels", lbl_step
            hass.config_entries.async_update_entry(
                entry, options={**(entry.options or {}), "offline_warnings_enabled": False}
            )
            await hass.async_block_till_done()
            lbl_saved = await manager.async_configure(
                lbl_step["flow_id"], {"light.overlap_lamp": "Projector Lamp"}
            )
            assert lbl_saved["type"] == "create_entry", lbl_saved
            assert entry.options.get("offline_warnings_enabled") is False, entry.options
            assert entry.options.get("quick_controls_overrides", {}).get("light.overlap_lamp", {}).get("name") == "Projector Lamp"

            # 2) ADB updates save paused in test_adb_connection while offline_warnings_enabled flips False.
            hass.config_entries.async_update_entry(
                entry, options={k: v for k, v in saved_overlap_opts.items() if k != "offline_warnings_enabled"}
            )
            await hass.async_block_till_done()
            adb_menu = await submenu("tv_settings")
            adb_step = await manager.async_configure(adb_menu["flow_id"], {"next_step_id": "adb_updates"})

            async def _flip_offline_during_adb(*_a, **_kw):
                hass.config_entries.async_update_entry(
                    entry, options={**(entry.options or {}), "offline_warnings_enabled": False}
                )

            with (
                patch.object(_ow_adb, "read_existing_key_fingerprint", AsyncMock(return_value="aa:bb")),
                patch.object(_ow_adb, "ensure_adb_key", AsyncMock(return_value=("/tmp/adbkey", "aa:bb"))),
                patch.object(_ow_adb, "test_adb_connection", AsyncMock(side_effect=_flip_offline_during_adb)),
            ):
                adb_done = await manager.async_configure(
                    adb_step["flow_id"],
                    {"adb_update_enabled": True, "adb_restart_enabled": True, "adb_port": 5555, "adb_edition": "auto"},
                )
            assert adb_done["type"] == "create_entry", adb_done
            assert entry.options.get("offline_warnings_enabled") is False, entry.options
            assert entry.options.get("adb_update_enabled") is True

            # 3) ADB recovery save (Play + Remote Keys) paused in test_adb_connection.
            hass.config_entries.async_update_entry(
                entry, options={k: v for k, v in saved_overlap_opts.items() if k != "offline_warnings_enabled"}
            )
            await hass.async_block_till_done()
            with patch.dict(box_rt.data, edition="play", remote_keys_v1=True):
                rec_menu = await submenu("tv_settings")
                rec_step = await manager.async_configure(rec_menu["flow_id"], {"next_step_id": "adb_recovery"})
                with (
                    patch.object(_ow_adb, "read_existing_key_fingerprint", AsyncMock(return_value="aa:bb")),
                    patch.object(_ow_adb, "ensure_adb_key", AsyncMock(return_value=("/tmp/adbkey", "aa:bb"))),
                    patch.object(_ow_adb, "test_adb_connection", AsyncMock(side_effect=_flip_offline_during_adb)),
                ):
                    rec_done = await manager.async_configure(
                        rec_step["flow_id"],
                        {"adb_recovery_enabled": True, "adb_port": 5555},
                    )
            assert rec_done["type"] == "create_entry", rec_done
            assert entry.options.get("offline_warnings_enabled") is False, entry.options
            assert entry.options.get("adb_recovery_enabled") is True

            # 4) Blank Pro submission paused in async_stored_token while offline_warnings_enabled flips False.
            hass.config_entries.async_update_entry(
                entry, options={k: v for k, v in saved_overlap_opts.items() if k != "offline_warnings_enabled"}
            )
            await hass.async_block_till_done()
            pro_root = await manager.async_init(entry.entry_id)
            pro_step = await manager.async_configure(pro_root["flow_id"], {"next_step_id": "pro"})

            async def _flip_offline_during_pro(*_a, **_kw):
                hass.config_entries.async_update_entry(
                    entry, options={**(entry.options or {}), "offline_warnings_enabled": False}
                )
                return None

            with patch.object(_ow_pro, "async_stored_token", AsyncMock(side_effect=_flip_offline_during_pro)):
                pro_done = await manager.async_configure(pro_step["flow_id"], {"license_key": ""})
            assert pro_done["type"] == "create_entry", pro_done
            assert entry.options.get("offline_warnings_enabled") is False, entry.options
        finally:
            hass.config_entries.async_update_entry(entry, options=saved_overlap_opts)
            await hass.async_block_till_done()
        print("PASS overlapping Quick Controls labels, ADB updates, ADB recovery, and Pro submits preserve concurrent offline_warnings_enabled")
        await starter_checks(hass, b, entry, await extra_box())
        await diagnostics_v1_checks(hass, b, entry, await extra_box())
        await guided_camera_test_checks(hass, b, entry)
    finally:
        logging.getLogger().removeHandler(handler)
        await stack.aclose()


async def studio_allowance_checks(hass):
    """Exercise the storage boundary, including data written by older versions."""
    import asyncio
    from unittest.mock import AsyncMock

    from homeassistant.exceptions import HomeAssistantError
    from custom_components.herald import studio

    def fixture(rows):
        ledger = studio.Allowance(hass)
        ledger.store = AsyncMock()
        ledger.store.async_load.return_value = {"rows": deepcopy(rows)}
        return ledger

    free = AsyncMock(return_value=False)
    pro = AsyncMock(return_value=True)
    save = AsyncMock()
    a, b, c = (studio.digest([tv, "look", "Ink"]) for tv in ("TV 1", "TV 2", "TV 3"))
    first, edit, changed = (studio.digest(x) for x in ("original", "adjustment", "different bindings"))
    ledger = fixture([])
    try:
        await ledger.apply(a, first, "new", free, AsyncMock(side_effect=ValueError))
        assert False, "Unexpectedly saved an invalid design"
    except ValueError:
        pass
    ledger.store.async_save.assert_not_called()
    assert ledger.rows == []
    assert await ledger.apply(b, edit, "pro", free, save) == "design_recheck"
    save.assert_not_called()
    assert await ledger.apply(c, first, "pro", pro, save) is None and ledger.rows == []
    # Two TVs race after both reviews have promised the first save.
    assert (await ledger.review(a, first))[0] == (await ledger.review(b, first))[0] == "new"
    assert await asyncio.gather(
        ledger.apply(a, first, "new", free, save),
        ledger.apply(b, first, "new", free, save),
    ) == [None, "design_limit"]
    assert len(ledger.rows) == 1 and ledger.rows[0]["target"] == a
    assert save.await_count == 2
    deadline = ledger.rows[0]["until"]
    with patch.object(studio, "time", SimpleNamespace(time=lambda: deadline - 1)):
        assert await ledger.apply(a, edit, "adjust", free, save) is None
        assert ledger.rows[0]["until"] == deadline
        assert await ledger.apply(b, edit, "new", free, save) == "design_limit"
    with patch.object(studio, "time", SimpleNamespace(time=lambda: deadline)):
        assert (await ledger.review(a, edit))[0] == "retry"
        assert await ledger.apply(a, edit, "retry", free, save) is None
        assert await ledger.apply(a, changed, "adjust", free, save) == "design_limit"
        assert await ledger.apply(a, first, "retry", free, save) == "design_limit"
        assert len(ledger.rows) == 1 and save.await_count == 4
    print("PASS one Free import across two TVs, failed save, stale Pro review, fixed expiry and retry")

    # 0.7.7 / 0.7.8 could have two valid windows. Neither is a new credit.
    rows = [{"target": target, "last": first, "until": deadline + offset}
            for target, offset in ((a, 0), (b, 300))]
    old = fixture(rows)
    with patch.object(studio, "time", SimpleNamespace(time=lambda: deadline - 10)):
        for target in (a, b):
            assert (await old.review(target, edit))[0] == "adjust"
            assert await old.apply(target, edit, "adjust", free, save) is None
        assert [r["until"] for r in old.rows] == [deadline, deadline + 300]
        assert await old.apply(c, first, "new", free, save) == "design_limit"
        old = fixture(old.store.async_save.await_args.args[0]["rows"])
    with patch.object(studio, "time", SimpleNamespace(time=lambda: deadline)):
        assert (await old.review(a, edit))[0] == "retry"
        assert (await old.review(a, changed))[0] == "limit"
        assert (await old.review(b, changed))[0] == "adjust"
        assert (await old.review(c, first))[0] == "limit"
    with patch.object(studio, "time", SimpleNamespace(time=lambda: deadline + 300)):
        for target in (a, b):
            assert await old.apply(target, edit, "retry", free, save) is None
            assert await old.apply(target, changed, "adjust", free, save) == "design_limit"
        old.store.async_save.assert_not_called()
    for malformed in (rows + rows[:1], [rows[0], None], [{"until": 0}]):
        bad = fixture(malformed)
        try:
            await bad.review(a, first)
            assert False, "Invalid import history was accepted"
        except HomeAssistantError:
            assert bad.rows is None
        bad.store.async_save.assert_not_called()
    failed = fixture([])
    failed.store.async_save.side_effect = OSError
    assert await failed.apply(a, first, "new", free, save) is None
    assert failed._dirty is True
    assert await failed.apply(c, first, "new", free, save) == "design_limit"
    assert failed._dirty is True
    assert failed.store.async_save.await_count == 2
    # Once storage recovers, the next allowance check retries persisting the receipt and clears dirty state.
    failed.store.async_save.side_effect = None
    assert (await failed.review(c, first))[0] == "limit"
    assert failed._dirty is False
    assert failed.store.async_save.await_count == 3
    assert failed.store.async_save.await_args.args[0] == {"rows": failed.rows}
    # No redundant writes once clean.
    assert (await failed.review(c, first))[0] == "limit"
    assert failed.store.async_save.await_count == 3
    # Recovery also works when the next operation is an apply() call.
    failed2 = fixture([])
    failed2.store.async_save.side_effect = HomeAssistantError("disk full")
    assert await failed2.apply(a, first, "new", free, save) is None
    assert failed2._dirty is True
    failed2.store.async_save.side_effect = None
    assert await failed2.apply(c, first, "new", free, save) == "design_limit"
    assert failed2._dirty is False
    assert failed2.store.async_save.await_count == 2
    print("PASS older two-row history keeps both deadlines, invalid history blocked, storage failure retained and retried on recovery")


async def starter_checks(hass, tv, entry, other):
    """Use the actual translated code blocks and the ordinary HA service path."""
    import yaml
    from homeassistant.helpers import entity_registry as er
    from fake_herald import action

    await pair(hass, other)
    registry = er.async_get(hass)
    notify = registry.async_get_entity_id("notify", "herald", f"{entry.unique_id}_notify")
    renamed = "notify.renamed_television"
    registry.async_update_entity(notify, new_entity_id=renamed)
    await hass.async_block_till_done()
    manager = hass.config_entries.options
    path = Path(__file__).parents[2] / "custom_components/herald"
    assert (path / "translations/en.json").read_bytes() == (path / "strings.json").read_bytes()
    steps = json.loads((path / "strings.json").read_text())["options"]["step"]

    # HA substitutes values in menu descriptions but displays menu titles literally.
    for step in steps.values():
        if "menu_options" in step:
            assert "{" not in step["title"]
            assert r"\n" not in step.get("description", "")
            assert step.get("menu_option_descriptions", {}).keys() <= step["menu_options"].keys()
    assert "{name}" in steps["init"]["description"]

    async def start():
        menu = await manager.async_init(entry.entry_id)
        flow = menu["flow_id"]
        studio = await manager.async_configure(flow, {"next_step_id": "studio"})
        assert not any(renamed in v for v in studio["description_placeholders"].values())
        return await manager.async_configure(flow, {"next_step_id": "starter_yaml"})

    def example(page):
        text = steps[page["step_id"]]["description"].format(**page["description_placeholders"])
        for line in text.splitlines():
            if "https://" in line:
                assert renamed not in line and "camera.porch" not in line
        data = yaml.safe_load(text.split("```yaml\n")[1].split("```")[0])
        assert data["action"] == "herald.show_card"
        fields = data["data"]
        assert fields["entity_id"] == renamed and fields["announce"] is False
        assert fields["style"]["sound"] == fields["style"]["audio_focus"] == "none"
        return fields

    before = len(tv.seen("POST", "cards"))
    page = await start()
    assert page["step_id"] == "starter_yaml"
    assert (await manager.async_configure(page["flow_id"], {}))["step_id"] == "studio"
    manager.async_abort(page["flow_id"])
    page = await start()
    card = example(page)
    flow = page["flow_id"]
    bad = await manager.async_configure(flow, {"camera": "camera.no_such_camera"})
    assert bad["errors"] == {"camera": "starter_camera"}
    hass.states.async_set("camera.porch", "idle")
    selected = await manager.async_configure(flow, {"camera": "camera.porch"})
    assert selected["step_id"] == "camera_yaml"
    toggle = example(selected)
    assert toggle["video"] == {"camera": "camera.porch", "muted": True}
    assert (await manager.async_configure(flow, {}))["step_id"] == "studio"
    manager.async_abort(flow)
    assert len(tv.seen("POST", "cards")) == before
    with patch("homeassistant.components.camera.async_get_stream_source", return_value="rtsp://fixture.test/live"):
        for params in (card, toggle, toggle):
            reply = await action(hass, "show_card", **params)
            assert list(reply) == [entry.runtime_data.device_id] and next(iter(reply.values()))["ok"]
    assert len(tv.seen("POST", "cards")) == before + 2
    assert toggle["id"] not in tv.cards and not other.seen("POST", "cards")

    async def guide():
        start = await manager.async_init(entry.entry_id)
        flow_id = start["flow_id"]
        await manager.async_configure(flow_id, {"next_step_id": "studio"})
        return await manager.async_configure(flow_id, {"next_step_id": "monitor_guide"})

    async def form():
        menu = await guide()
        assert menu["menu_options"] == ["monitor_pairs", "connection_test", "studio"]
        placeholders = menu["description_placeholders"]
        assert placeholders["target"] == renamed
        assert placeholders["motion_url"] == "https://herald.tbrkr.co/recipes.html#motion"
        return await manager.async_configure(menu["flow_id"], {"next_step_id": "monitor_pairs"})

    from custom_components.herald.monitor_setup import MonitorReport
    from homeassistant.components.automation.config import async_validate_config_item
    import re
    import shutil

    report = MonitorReport()
    assert "yet" in report.summary()
    report.observe({"active_monitors": [None, {}, {"id": "bad link](/)"}, {"id": ".unsafe"},
                                       {"id": "-ok1"}, {"id": ""}, {"id": "x" * 65}]})
    assert list(report.ids) == ["-ok1"] and "bad link" not in report.summary()
    report.observe({"active_monitors": [{"id": str(i)} for i in range(20)]})
    assert len(report.ids) == 16 and "Some entries" in report.summary()
    report.observe({"active_monitors": []})
    assert not report.ids and "No active" in report.summary()
    report.observe({})
    assert not report.ids and "didn’t report" in report.summary()
    expected = {"active_monitors": [{"id": "yard", "managed": True}, {"id": "front_watch"}]}
    with patch.dict(tv.flags, expected):
        menu = await guide()
        flow = menu["flow_id"]
        check = await manager.async_configure(flow, {"next_step_id": "connection_test"})
        result = check["description_placeholders"]["result"]
        assert "Monitor report" in result and "`yard` (managed)" in result and "`front_watch`" in result
        manager.async_abort(flow)
        box = entry.runtime_data
        # Half a second of slack: (t + 37) - t can round below 37 when the clock value is small.
        with patch("custom_components.herald.monitor_setup.monotonic", return_value=box.monitor_report._at + 37.5):
            assert "37 s ago" in box.monitor_report.summary()

        for sensor in ("left", "right"):
            hass.states.async_set("binary_sensor." + sensor, "off")
        hass.states.async_set("camera.driveway", "idle")
        data = {"monitor_id": "ON", "camera_1": "camera.porch", "camera_2": "camera.driveway"}
        sensors = {"sensor_1": "binary_sensor.left", "sensor_2": "binary_sensor.right"}
        initial = len(tv.seen("POST", "monitors"))
        page = await form()
        flow = page["flow_id"]
        assert page["step_id"] == "monitor_pairs" and "`front_watch`" in page["description_placeholders"]["report"]
        for fields, problem in [
            ({"monitor_id": "../wrong"}, "monitor_id"),
            ({"monitor_id": "yard"}, "monitor_conflict"),
            ({"camera_2": "camera.porch"}, "monitor_duplicate"),
            ({"camera_2": "camera.not_here"}, "starter_camera"),
            ({"sensor_1": "binary_sensor.left"}, "monitor_sensor"),
            ({"sensor_2": "binary_sensor.left"}, "monitor_sensor"),
            ({**sensors, "sensor_1": sensors["sensor_2"]}, "monitor_duplicate"),
            ({"motion_only": True}, "monitor_sensor"),
            ({**sensors, "motion_only": True, "monitor_id": "front_watch"}, "monitor_conflict"),
        ]:
            page = await manager.async_configure(flow, {**data, **fields})
            assert problem in page["errors"].values(), (page, fields)
        manager.async_abort(flow)
        root = Path(hass.config.config_dir) / "blueprints/automation/herald"
        root.mkdir(parents=True, exist_ok=True)
        source = path.parents[1] / "blueprints/automation/herald/monitor_follow_motion.yaml"
        shutil.copy2(source, root / source.name)
        for mode in ("free", "existing", "motion_only"):
            page = await form()
            flow = page["flow_id"]
            fields = data if mode == "free" else {**data, **sensors, "seconds": 15, "motion_only": mode == "motion_only"}
            page = await manager.async_configure(flow, fields)
            assert page["step_id"] == "monitor_yaml", page
            text = steps["monitor_yaml"]["description"].format(**page["description_placeholders"])
            assert all(renamed not in line and box.device_id not in line for line in text.splitlines() if "https://" in line)
            blocks = [yaml.safe_load(chunk) for chunk in re.findall(r"```yaml\n(.*?)\n```", text, re.S)]
            clear = blocks.pop()
            assert clear == {"action": "herald.clear_card", "data": {"id": "ON", "entity_id": renamed}}
            if mode != "free":
                auto = blocks.pop()
                args = auto["use_blueprint"]["input"]
                assert args["target_tvs"] == [box.device_id] and args["monitor_id"] == "ON"
                assert args["behavior"] == mode and args["motion_sensors"] == list(sensors.values())
                assert args["return_seconds"] == 15 and not args["restore_on_start"]
                assert args.get("cameras", []) == (["camera.porch", "camera.driveway"] if mode == "motion_only" else [])
                assert await async_validate_config_item(hass, "automation", auto), auto
            if mode != "motion_only":
                show = blocks.pop()
                assert show["action"] == "herald.show_monitor"
                assert [s["camera"] for s in show["data"]["streams"]] == ["camera.porch", "camera.driveway"]
                assert show["data"]["entity_id"] == renamed and show["data"]["id"] == "ON"
            assert not blocks
            assert (await manager.async_configure(flow, {}))["step_id"] == "monitor_guide"
            manager.async_abort(flow)
        assert len(tv.seen("POST", "monitors")) == initial
        with patch("homeassistant.components.camera.async_get_stream_source", return_value="rtsp://fixture.test/live"):
            for step in (show, clear):
                response = await action(hass, step["action"].split(".")[1], **step["data"])
                assert list(response) == [box.device_id] and response[box.device_id]["ok"]
        assert not other.seen("POST", "monitors") and "ON" not in tv.cards
    page = await form()
    registry.async_update_entity(renamed, disabled_by=er.RegistryEntryDisabler.USER)
    blocked = await manager.async_configure(page["flow_id"], data)
    assert blocked["step_id"] == "starter_unavailable" and not blocked.get("description_placeholders")
    manager.async_abort(page["flow_id"])
    print("PASS local monitor IDs, age, paired cameras, Free actions, optional scoped motion and missing targets")
    for disabled in (True, False):
        if not disabled:
            registry.async_remove(renamed)
        blocked = await start()
        assert blocked["step_id"] == "starter_unavailable"
        assert not blocked.get("description_placeholders")
        assert (await manager.async_configure(blocked["flow_id"], {}))["step_id"] == "studio"
        manager.async_abort(blocked["flow_id"])
    print("PASS Starter YAML is local, targets only the renamed TV and never broadcasts without its notify entity")


async def migration_checks(hass, entry, box, plain):
    from custom_components.herald import async_migrate_entry
    from custom_components.herald.client import HeraldClient

    manager = hass.config_entries
    await manager.async_unload(entry.entry_id)
    legacy = {k: v for k, v in entry.data.items() if k != "cert_sha256"}
    manager.async_update_entry(entry, version=1, data={**legacy, "port": plain.port})
    assert await async_migrate_entry(hass, entry)
    assert entry.version == 2 and entry.data["cert_sha256"] is None
    assert plain.request_count == 0
    await manager.async_setup(entry.entry_id)
    assert entry.state.value == "setup_retry" and entry.data["cert_sha256"] is None
    assert plain.request_count == 0
    print("PASS a plain-HTTP 0.2 box leaves the entry not ready")

    manager.async_update_entry(entry, data={**legacy, "cert_sha256": None})
    request = HeraldClient.request
    info_calls = []

    async def observe(client, method, path, *args, **kwargs):
        if path == "info":
            assert entry.data["cert_sha256"] is None and client.token is None
            info_calls.append(
                client.fingerprint.fingerprint.hex() if client.fingerprint else None
            )
        return await request(client, method, path, *args, **kwargs)

    # A claimed pin must survive a real handshake before HA saves it.
    box.next["GET", "info"] = (
        200,
        {
            "ok": True,
            "app": "herald",
            "api": 2,
            "id": entry.unique_id,
            "cert_sha256": "00" * 32,
        },
    )
    requests = box.request_count
    await manager.async_reload(entry.entry_id)
    assert entry.state.value == "setup_retry" and entry.data["cert_sha256"] is None
    assert box.request_count == requests + 1
    with patch.object(HeraldClient, "request", observe):
        await manager.async_reload(entry.entry_id)
    assert info_calls == [None, box.cert_sha256] and entry.state.value == "loaded"
    assert dict(entry.data) == {**legacy, "cert_sha256": box.cert_sha256}
    assert not box.public_auth_seen
    print(
        "PASS a migrated 0.2 entry confirms the pin on a second TLS request before saving it"
    )


def secret_section(form):
    return next(value for key, value in form["data_schema"].schema.items() if key == "one_time_secret")


async def pairing_guidance_checks(hass, extra_box, discover):
    """What a person meets when pairing for the first time (public issue 15)."""
    manager = hass.config_entries.flow

    # The six digits typed where the one-time secret goes never reach the TV as a secret.
    tv = await extra_box()
    tv.name, tv.identity = "Guided TV", "guided-tv"
    menu = await manager.async_init("herald", context={"source": "user"})
    form = await step(hass, menu, {"next_step_id": "box"})
    assert form["last_step"] is False and secret_section(form).options["collapsed"] is True
    flow = await step(hass, form, {
        "host": "127.0.0.1", "port": tv.port, "one_time_secret": {"pairing_secret": f" {tv.code} "},
    })
    assert flow["step_id"] == "code" and flow["errors"] == {"base": "code_here"}, flow
    assert flow["description_placeholders"]["name"] == "Guided TV" and flow["last_step"] is True
    assert not tv.seen("POST", "pair/redeem") and not tv.seen("POST", "pair/finish")
    # Android TV groups its code as 123 456. Typing it that way works.
    done = await step(hass, flow, {"code": tv.code[:3] + " " + tv.code[3:]})
    assert done["type"] == "create_entry", done
    await hass.config_entries.async_remove(done["result"].entry_id)
    print("PASS the TV's six digits in the secret field lead to the code step without being sent")

    # The same on a discovered TV that already shows a code started on the TV.
    shown = await extra_box()
    shown.name, shown.identity = "Shown TV", "shown-tv"
    found = await discover(shown)
    assert found["step_id"] == "confirm" and found["last_step"] is False, found
    shown.next["POST", "pair/start"] = (409, {"ok": False, "error": "pairing in progress"})
    flow = await step(hass, found, {"one_time_secret": {"pairing_secret": shown.code}})
    assert flow["step_id"] == "code_shown" and flow["errors"] == {"base": "code_here"}, flow
    shown.pairing = True
    wrong = ("1" if shown.code[0] == "0" else "0") + shown.code[1:]
    retry = await step(hass, flow, {"code": wrong})
    assert retry["step_id"] == "code_shown" and retry["errors"] == {"base": "wrong_code"}, retry
    done = await step(hass, retry, {"code": shown.code})
    assert done["type"] == "create_entry", done
    await hass.config_entries.async_remove(done["result"].entry_id)
    print("PASS a code already on the TV has its own step and stays there on a typing error")

    # A TV that Home Assistant discovered can still be added by address, and its card then goes away.
    both = await extra_box()
    both.name, both.identity = "Discovered TV", "discovered-tv"
    waiting = await discover(both)
    assert waiting["step_id"] == "confirm", waiting
    flow = await begin(hass, "127.0.0.1", both.port)
    assert flow.get("step_id") == "code", flow
    done = await step(hass, flow, {"code": both.code})
    assert done["type"] == "create_entry", done
    assert waiting["flow_id"] not in {f["flow_id"] for f in manager.async_progress()}
    await hass.config_entries.async_remove(done["result"].entry_id)
    print("PASS a discovered TV can be added by address and the discovery closes")


async def remote_pairing_flow_checks(hass, extra_box, discover):
    import base64
    import secrets
    from homeassistant import config_entries
    from custom_components.herald.const import DOMAIN

    def make_secret(prefix):
        return prefix + base64.urlsafe_b64encode(secrets.token_bytes(32)).rstrip(b"=").decode("ascii")

    # 1. Older TV without remote_pairing_v1 fails closed with remote_pairing_unsupported (no pair/start)
    legacy_tv = await extra_box()
    legacy_tv.name = "Legacy TV"
    legacy_tv.remote_pairing = False
    legacy_tv.flags.pop("remote_pairing_v1", None)
    f0 = await hass.config_entries.flow.async_init(DOMAIN, context={"source": config_entries.SOURCE_USER})
    f0 = await hass.config_entries.flow.async_configure(f0["flow_id"], {"next_step_id": "box"})
    bad_old = await hass.config_entries.flow.async_configure(
        f0["flow_id"],
        {"host": "127.0.0.1", "port": legacy_tv.port, "one_time_secret": {"pairing_secret": make_secret("hb_")}},
    )
    assert bad_old["type"] == "form" and bad_old["errors"]["base"] == "remote_pairing_unsupported", bad_old
    assert not legacy_tv.seen("POST", "pair/start")
    hass.config_entries.flow.async_abort(f0["flow_id"])

    # 2. Manual box flow: wrong_secret -> retry with valid hb_ bootstrap secret -> creates entry with zero secret stored
    boot_tv = await extra_box()
    boot_tv.name = "Bootstrap TV"
    boot_tv.authenticated = False
    good_hb = make_secret("hb_")
    boot_tv.bootstrap_secret = good_hb
    f1 = await hass.config_entries.flow.async_init(DOMAIN, context={"source": config_entries.SOURCE_USER})
    f1 = await hass.config_entries.flow.async_configure(f1["flow_id"], {"next_step_id": "box"})
    wrong = await hass.config_entries.flow.async_configure(
        f1["flow_id"],
        {"host": "127.0.0.1", "port": boot_tv.port, "one_time_secret": {"pairing_secret": make_secret("hb_")}},
    )
    assert wrong["type"] == "form" and wrong["errors"]["base"] == "wrong_secret", wrong
    assert secret_section(wrong).options["collapsed"] is False, "a refused secret stays in view"
    assert not boot_tv.seen("POST", "pair/start")
    ok_boot = await hass.config_entries.flow.async_configure(
        f1["flow_id"],
        {"host": "127.0.0.1", "port": boot_tv.port, "one_time_secret": {"pairing_secret": good_hb}},
    )
    assert ok_boot["type"] == "create_entry", ok_boot
    assert not boot_tv.seen("POST", "pair/start")
    assert "pairing_secret" not in ok_boot["result"].data
    assert ok_boot["result"].data["token"] == boot_tv.token
    assert ok_boot["result"].data["cert_sha256"] == boot_tv.cert_sha256

    # 3. Already-paired TV rejects hb_ with already_paired error during reauth
    boot_entry = ok_boot["result"]
    reauth = await hass.config_entries.flow.async_init(
        DOMAIN,
        context={"source": config_entries.SOURCE_REAUTH, "entry_id": boot_entry.entry_id},
        data=boot_entry.data,
    )
    already = await hass.config_entries.flow.async_configure(
        reauth["flow_id"], {"one_time_secret": {"pairing_secret": make_secret("hb_")}}
    )
    assert already["type"] == "form" and already["errors"]["base"] == "already_paired", already
    # Reauth succeeds headlessly with an Admin-minted hi_ invite secret!
    inv_secret = make_secret("hi_")
    boot_tv.invites["11112222"] = {"secret": inv_secret, "role": "admin", "client": "Home Assistant", "ttl": 300}
    boot_tv.token = "ROTATED-TOKEN-AFTER-INVITE"
    reauth_ok = await hass.config_entries.flow.async_configure(
        reauth["flow_id"], {"one_time_secret": {"pairing_secret": inv_secret}}
    )
    assert reauth_ok["type"] == "abort" and reauth_ok["reason"] == "reauth_successful", reauth_ok
    assert boot_entry.data["token"] == "ROTATED-TOKEN-AFTER-INVITE"
    assert "pairing_secret" not in boot_entry.data
    assert not boot_tv.seen("POST", "pair/start")
    await hass.config_entries.async_remove(boot_entry.entry_id)

    # 4. Zeroconf discovery confirm flow accepts hi_ invite secret headlessly
    zc_tv = await extra_box()
    zc_tv.name = "Zeroconf Invite TV"
    zc_secret = make_secret("hi_")
    zc_tv.invites["33334444"] = {"secret": zc_secret, "role": "admin", "client": None, "ttl": 300}
    zc_flow = await discover(zc_tv)
    assert zc_flow["type"] == "form" and zc_flow["step_id"] == "confirm", zc_flow
    zc_done = await hass.config_entries.flow.async_configure(
        zc_flow["flow_id"], {"one_time_secret": {"pairing_secret": zc_secret}}
    )
    assert zc_done["type"] == "create_entry", zc_done
    assert not zc_tv.seen("POST", "pair/start")
    assert "pairing_secret" not in zc_done["result"].data
    await hass.config_entries.async_remove(zc_done["result"].entry_id)
    print("PASS headless pairing_secret flow (manual, zeroconf, reauth, wrong_secret, already_paired, remote_pairing_unsupported)")


async def diagnostics_v1_checks(hass, tv, entry, extra_tv):
    import asyncio
    from unittest.mock import AsyncMock

    from custom_components.herald import camera_test, diagnostics as diag, push_stream as ps
    from custom_components.herald.client import ApiError

    box = entry.runtime_data
    saved_diag_payload = tv.diagnostics_payload
    saved_diag_attempts = list(tv.diagnostics_attempts)
    saved_diag_oversized = tv.diagnostics_oversized
    saved_diag_flag = tv.flags.get("diagnostics_v1")
    saved_remote_keys = box.remote_keys
    saved_cam_prep = box.camera_prepare
    saved_ps_stats = dict(box.push_stream_stats)

    try:
        # 1. Strict golden hostile-payload stripping & sanitizer unit checks (plan.md Design §2).
        golden_hostile = {
            "ok": True,
            "schema": "herald_diag_v1",
            "uptime_s": 412,
            "extra_secret": "tok_123",
            "platform": {
                "os": "android",
                "os_version": "192.0.2.1",
                "arch": "arm64",
                "edition": "remote_shortcut",
                "webview_available": True,
                "api_level": 34,
                "surface_paths": ["TextureView", "other", "evil_surface", "WebView"],
                "codecs": {"probed": True, "h264": True, "h264_hw": 1, "secret_codec": True},
                "extra_secret": "tok_123",
            },
            "media_attempts": [
                {
                    "seq": 1,
                    "age_s": 5,
                    "mode": "card",
                    "transport": "direct",
                    "engine": "exoplayer",
                    "outcome": "playing",
                    "card_id": "front_door",
                    "url": "rtsp://user:pass@10.0.0.5/live",
                    "failure_reason": "rtsp://10.0.0.5 refused",
                    "stages_ms": {
                        "start": 0,
                        "offer": 42,
                        "first_frame": 1250,
                        "evil_stage": 5,
                        "offer_neg": -1,
                    },
                    "codec": "h264",
                    "hw_decoder": True,
                    "width": 1280,
                    "height": 720,
                    "fps": 25,
                    "extra_secret": "tok_123",
                }
            ],
            "last_probe": {
                "age_s": 0,
                "ok": True,
                "elapsed_ms": 18,
                "failure_reason": "rtsp://10.0.0.5 refused",
                "checks": {
                    "decoder_h264": "hw",
                    "webview": "ok",
                    "error_code": -42,
                    "evil_check": "tok_123",
                    "prepare_ms": True,
                },
                "extra_secret": "tok_123",
            },
        }
        safe_chips = {"last_write": "accepted", "eligible": 2, "visible": 1}
        for extra in ({"last_write": "private"}, {"eligible": True}, {"eligible": 23}, {"visible": 3}):
            assert "chip_delivery" not in diag.receiver_diagnostics({
                **golden_hostile, "chip_delivery": {**safe_chips, **extra}
            })
        assert diag.receiver_diagnostics({
            **golden_hostile, "chip_delivery": {**safe_chips, "text": "private"}
        })["chip_delivery"] == safe_chips
        clean = diag.receiver_diagnostics(golden_hostile)
        assert clean is not None
        assert clean["platform"]["os_version"] == "unknown", clean["platform"]
        assert clean["platform"]["surface_paths"] == ["TextureView", "WebView"], clean["platform"]
        assert clean["platform"]["codecs"] == {"probed": True, "h264": True}, clean["platform"]
        att = clean["media_attempts"][0]
        assert att["failure_reason"] == "unknown", att
        assert att["stages_ms"] == {"start": 0, "offer": 42, "first_frame": 1250}, att
        assert att["furthest_stage"] == "first_frame" and att["first_frame_ms"] == 1250, att
        assert (att["codec"], att["hw_decoder"], att["width"], att["height"], att["fps"]) == (
            "h264", True, 1280, 720, 25
        ), att
        assert clean["last_probe"]["checks"] == {
            "decoder_h264": "hw",
            "webview": "ok",
            "error_code": -42,
        }, clean["last_probe"]
        assert clean["last_probe"]["failure_reason"] == "unknown"
        clean_blob = json.dumps(clean)
        for forbidden in ("192.0.2.1", "front_door", "rtsp://", "user:pass", "10.0.0.5", "evil_stage", "offer_neg", "tok_123"):
            assert forbidden not in clean_blob, (forbidden, clean_blob)

        # Reject invalid schema, non-bool ok, bools-as-ints, out-of-range error_code, and enforce <=5 attempts & <=24 stages.
        assert diag.receiver_diagnostics({"ok": 1, "schema": "herald_diag_v1"}) is None
        assert diag.receiver_diagnostics({"ok": True, "schema": "wrong"}) is None
        # Samsung's launch_caller passes only as an application ID of at most 128 characters. Empty means none was named.
        plain = {"ok": True, "schema": "herald_diag_v1"}
        assert "launch_caller" not in diag.receiver_diagnostics(plain)
        for caller in ("org.tizen.homescreen", "a-b_c?" + "x" * 122, ""):
            assert diag.receiver_diagnostics({**plain, "launch_caller": caller})["launch_caller"] == caller
        for bad in ("a" * 129, "rtsp://user:pass@192.0.2.1/stream", "front door", 7, None):
            assert "launch_caller" not in diag.receiver_diagnostics({**plain, "launch_caller": bad}), bad
        assert diag.receiver_probe({"ok": True, "schema": "herald_diag_v1", "probe": {"ok": 1}}) is None
        assert diag.receiver_probe({"ok": 1, "schema": "herald_diag_v1", "probe": {"ok": True}}) is None
        probe_signed = diag.receiver_probe({
            "ok": True,
            "schema": "herald_diag_v1",
            "probe": {
                "age_s": 0,
                "ok": False,
                "elapsed_ms": 10,
                "checks": {"error_code": -1000001, "playlist_gets": True, "ui_connected": False, "webrtc_offer": "skipped"},
            },
        })
        assert probe_signed is not None and "error_code" not in probe_signed["checks"] and "playlist_gets" not in probe_signed["checks"]
        assert probe_signed["checks"] == {"ui_connected": False, "webrtc_offer": "skipped"}, probe_signed
        many_stages = {k: i for i, k in enumerate(diag.DIAG_STAGE_KEYS)}
        assert len(many_stages) == 29
        capped = diag.receiver_diagnostics({
            "ok": True,
            "schema": "herald_diag_v1",
            "uptime_s": True,
            "media_attempts": [
                {"seq": s, "mode": "card", "transport": "direct", "engine": "exoplayer", "outcome": "ended", "stages_ms": many_stages}
                for s in (7, 2, 5, 1, 6, 3, 4)
            ] + [{"seq": True, "mode": "card"}],
        })
        assert "uptime_s" not in capped
        assert [a["seq"] for a in capped["media_attempts"]] == [3, 4, 5, 6, 7], capped["media_attempts"]
        assert len(capped["media_attempts"][0]["stages_ms"]) == 24

        # Tighten webrtc_summary against dotted IP / entity / hostname shapes.
        ws = diag.webrtc_summary(
            {
                "offers": 1,
                "last_provider": "frigate.lan",
                "last_fallback_reason": "camera.front_door",
                "last_error": "192.0.2.1",
            },
            {},
        )
        assert ws["last_provider"] == "other" and ws["last_fallback_reason"] == "other" and ws["last_error"] == "other", ws
        ws_ok = diag.webrtc_summary(
            {"offers": 1, "last_provider": "go2rtc", "last_error": "ClientResponseError (HTTP 404)"},
            {},
        )
        assert ws_ok["last_provider"] == "go2rtc" and ws_ok["last_error"] == "ClientResponseError (HTTP 404)", ws_ok

        # 2. Download Diagnostics live fetch, hardened remote_keys / last_camera_preparation / push_stream redaction & omission.
        tv.flags["diagnostics_v1"] = True
        tv.diagnostics_payload = golden_hostile
        box.remote_keys = {
            "ok": True,
            "revision": 7,
            "learning": False,
            "pro_required": True,
            "keys": [{"id": "secret_key_id", "name": "Secret Remote Key", "device": "dev_9", "device_name": "Living Room Remote"}],
        }
        box.camera_prepare = {
            "preview": "offered",
            "source": "camera",
            "transport": "webrtc",
            "state": "prepared",
            "prepare_ms": 15,
            "camera": "camera.secret_porch",
            "url": "rtsp://user:pass@10.0.0.5/live",
        }
        box.push_stream_stats = ps.stats()
        ps.close_all(box)
        await box.async_refresh()
        report_live = await diag.async_get_config_entry_diagnostics(hass, entry)
        assert report_live["status"]["diagnostics_v1"] is True
        assert report_live["status"]["stream_push_v1"] is True
        assert report_live["status"]["remote_pairing_v1"] is True
        assert report_live["remote_keys"] == {"learning": False, "pro_required": True, "revision": 7, "key_count": 1}
        assert report_live["last_camera_preparation"] == {
            "preview": "offered",
            "source": "camera",
            "transport": "webrtc",
            "state": "prepared",
            "prepare_ms": 15,
        }
        assert "push_stream" not in report_live
        assert report_live["receiver_diagnostics_meta"] == {"source": "live"}
        assert report_live["receiver_diagnostics"]["schema"] == "herald_diag_v1"
        live_blob = json.dumps(report_live)
        for secret in (
            "secret_key_id",
            "Secret Remote Key",
            "Living Room Remote",
            "camera.secret_porch",
            "192.0.2.1",
            "front_door",
            "rtsp://",
            "10.0.0.5",
            "tok_123",
        ):
            assert secret not in live_blob, (secret, live_blob)

        # push_stream summary redacts hostile last_error to 'other' when counters > 0.
        box.push_stream_stats = {
            **ps.stats(),
            "opens": 1,
            "closes": 1,
            "last_mode": "ffmpeg",
            "last_error": "rtsp://secret@10.0.0.5/bad",
            "last_first_frame_ms": 210,
        }
        report_ps = await diag.async_get_config_entry_diagnostics(hass, entry)
        assert report_ps["push_stream"]["opens"] == 1 and report_ps["push_stream"]["last_error"] == "other", report_ps["push_stream"]
        assert "10.0.0.5" not in json.dumps(report_ps["push_stream"])
        box.push_stream_stats = ps.stats()

        # 3. Same-stream cached fallback on transient error, then invalidation on restart / reauth / capability drop / unload.
        tv.diagnostics_payload = None
        tv.next["GET", "diagnostics"] = (503, {"ok": False, "error": "try later"})
        report_cached = await diag.async_get_config_entry_diagnostics(hass, entry)
        assert report_cached["receiver_diagnostics_meta"]["source"] == "cached", report_cached
        assert type(report_cached["receiver_diagnostics_meta"]["cache_age_s"]) is int
        assert report_cached["receiver_diagnostics"]["schema"] == "herald_diag_v1"

        # > 16 KiB response rejected BEFORE json.loads (and NOT masked by cached fallback).
        tv.diagnostics_oversized = True
        report_big = await diag.async_get_config_entry_diagnostics(hass, entry)
        assert "receiver_diagnostics" not in report_big
        assert report_big["receiver_diagnostics_error"] == "request failed", report_big
        tv.diagnostics_oversized = False
        # Also verify POST /v1/diagnostics/probe > 16 KiB is rejected by client.py before json.loads.
        tv.diagnostics_probe_mode = "oversized"
        try:
            await box.request("POST", "diagnostics/probe", {})
        except ApiError as exc:
            assert exc.error == "request failed", exc
        else:
            raise AssertionError("Oversized probe response must be rejected")
        tv.diagnostics_probe_mode = "ok"

        # 403 access denied surfaces exact safe error and does not return stale cache.
        tv.next["GET", "diagnostics"] = (403, {"ok": False, "error": "access denied"})
        report_403 = await diag.async_get_config_entry_diagnostics(hass, entry)
        assert "receiver_diagnostics" not in report_403
        assert report_403["receiver_diagnostics_error"] == "access denied", report_403

        # Receiver restart invalidates cache.
        assert box.last_receiver_diagnostics is not None
        tv.restart()
        await until(lambda: box.data["stream"] == tv.stream)
        assert box.last_receiver_diagnostics is None and box.last_receiver_diagnostics_stream is None
        tv.next["GET", "diagnostics"] = (503, {"ok": False, "error": "try later"})
        report_post_restart = await diag.async_get_config_entry_diagnostics(hass, entry)
        assert "receiver_diagnostics" not in report_post_restart
        assert report_post_restart["receiver_diagnostics_error"] == "try later", report_post_restart

        # Capability drop clears cache and omits receiver_diagnostics without calling GET /v1/diagnostics.
        await diag.fetch_receiver_diagnostics(box)
        assert box.last_receiver_diagnostics is not None
        tv.flags["diagnostics_v1"] = False
        await box.async_refresh()
        assert box.last_receiver_diagnostics is None and box.last_receiver_diagnostics_stream is None
        diag_calls_before = len(tv.seen("GET", "diagnostics"))
        report_legacy = await diag.async_get_config_entry_diagnostics(hass, entry)
        assert len(tv.seen("GET", "diagnostics")) == diag_calls_before
        assert "receiver_diagnostics" not in report_legacy and "receiver_diagnostics_error" not in report_legacy
        tv.flags["diagnostics_v1"] = True
        await box.async_refresh()

        # Isolated extra TV tests: reauth (401) cache invalidation + entry unload cache invalidation.
        extra_entry = await pair(hass, extra_tv)
        extra_box = extra_entry.runtime_data
        await diag.fetch_receiver_diagnostics(extra_box)
        assert extra_box.last_receiver_diagnostics is not None
        extra_tv.next["GET", "diagnostics"] = (401, {"ok": False, "error": "unauthorized"})
        report_401 = await diag.async_get_config_entry_diagnostics(hass, extra_entry)
        assert extra_box.auth_failed is True
        assert extra_box.last_receiver_diagnostics is None and extra_box.last_receiver_diagnostics_at is None
        assert "receiver_diagnostics" not in report_401 and report_401["receiver_diagnostics_error"] == "unauthorized"
        await hass.config_entries.async_reload(extra_entry.entry_id)
        extra_box = extra_entry.runtime_data
        await diag.fetch_receiver_diagnostics(extra_box)
        assert extra_box.last_receiver_diagnostics is not None
        await hass.config_entries.async_unload(extra_entry.entry_id)
        assert extra_box.last_receiver_diagnostics is None and extra_box.last_receiver_diagnostics_stream is None
        await hass.config_entries.async_remove(extra_entry.entry_id)

        # 4. camera_test exact diagnostic_seq correlation (competing camera, simultaneous test, fallback
        #    separation, restart, eviction, skipped, timeout, incomplete in_progress).
        hass.states.async_set("camera.diag_test", "idle")
        tv.diagnostics_payload = None

        async def run_cam_test(events_fn):
            before = len(tv.seen("POST", "cards"))
            with patch.object(camera_test.services.webrtc, "resolve", return_value={"url": "rtsp://hidden.invalid/diag"}):
                task = asyncio.create_task(camera_test.run(hass, entry, "camera.diag_test", None))
                await until(lambda: len(tv.seen("POST", "cards")) == before + 1)
                card = tv.seen("POST", "cards")[-1]
                await events_fn(card["id"])
                return await task

        # (4a) Exact seq match with competing newer camera attempt (must NOT take newest!).
        tv.diagnostics_attempts = [
            {
                "seq": 10,
                "mode": "card",
                "transport": "direct",
                "engine": "exoplayer",
                "outcome": "ended",
                "furthest_stage": "first_frame",
                "stages_ms": {"start": 0, "first_frame": 400},
                "codec": "h264",
                "hw_decoder": True,
                "width": 1280,
                "height": 720,
            },
            {
                "seq": 11,
                "mode": "card",
                "transport": "webrtc",
                "engine": "webview",
                "outcome": "playing",
                "furthest_stage": "first_frame",
                "stages_ms": {"start": 0, "first_frame": 900},
                "codec": "vp9",
                "hw_decoder": False,
                "width": 640,
                "height": 360,
            },
        ]

        async def emit_seq_10(cid):
            hass.bus.async_fire("herald_event", {
                "entry_id": entry.entry_id, "id": cid, "type": "card.media",
                "kind": "video", "state": "playing", "ms": 400, "diagnostic_seq": 10,
            })
            hass.bus.async_fire("herald_event", {"entry_id": entry.entry_id, "id": cid, "type": "card.ended"})

        r_exact = await run_cam_test(emit_seq_10)
        assert "h264, 1280x720, hw" in r_exact["transport"] and "vp9" not in r_exact["transport"], r_exact

        # (4b) Simultaneous two camera_test runs correlate each to its own seq.
        before_sim = len(tv.seen("POST", "cards"))
        with patch.object(camera_test.services.webrtc, "resolve", return_value={"url": "rtsp://hidden.invalid/diag"}):
            t1 = asyncio.create_task(camera_test.run(hass, entry, "camera.diag_test", None))
            t2 = asyncio.create_task(camera_test.run(hass, entry, "camera.diag_test", None))
            await until(lambda: len(tv.seen("POST", "cards")) == before_sim + 2)
            c1, c2 = tv.seen("POST", "cards")[-2]["id"], tv.seen("POST", "cards")[-1]["id"]
            hass.bus.async_fire("herald_event", {
                "entry_id": entry.entry_id, "id": c1, "type": "card.media",
                "kind": "video", "state": "playing", "ms": 400, "diagnostic_seq": 10,
            })
            hass.bus.async_fire("herald_event", {"entry_id": entry.entry_id, "id": c1, "type": "card.ended"})
            hass.bus.async_fire("herald_event", {
                "entry_id": entry.entry_id, "id": c2, "type": "card.media",
                "kind": "video", "state": "playing", "ms": 900, "diagnostic_seq": 11,
            })
            hass.bus.async_fire("herald_event", {"entry_id": entry.entry_id, "id": c2, "type": "card.ended"})
            r1, r2 = await asyncio.gather(t1, t2)
        assert "h264, 1280x720, hw" in r1["transport"] and "vp9" not in r1["transport"], r1
        assert "vp9, 640x360, sw" in r2["transport"] and "h264" not in r2["transport"], r2

        # (4c) Failure detail appended to outcome; fallback codec NEVER contaminates primary transport.
        tv.diagnostics_attempts = [
            {
                "seq": 12,
                "mode": "card",
                "transport": "direct",
                "engine": "exoplayer",
                "outcome": "failed_before_frame",
                "furthest_stage": "offer",
                "failure_reason": "timeout",
                "stages_ms": {"start": 0, "offer": 55},
            },
            {
                "seq": 13,
                "mode": "card",
                "transport": "mjpeg",
                "engine": "mjpeg",
                "outcome": "playing",
                "fallback_from": "direct",
                "furthest_stage": "first_frame",
                "stages_ms": {"start": 0, "first_frame": 300},
                "codec": "mjpeg",
                "width": 640,
                "height": 360,
            },
        ]

        async def emit_fail_12(cid):
            hass.bus.async_fire("herald_event", {
                "entry_id": entry.entry_id, "id": cid, "type": "card.media",
                "kind": "video", "state": "failed", "failure": "timeout", "diagnostic_seq": 12,
            })
            hass.bus.async_fire("herald_event", {"entry_id": entry.entry_id, "id": cid, "type": "card.ended"})

        r_fail = await run_cam_test(emit_fail_12)
        assert "stage: offer" in r_fail["outcome"] and "reason: timeout" in r_fail["outcome"], r_fail
        assert "mjpeg" not in r_fail["transport"], r_fail

        async def emit_fallback_13(cid):
            hass.bus.async_fire("herald_event", {
                "entry_id": entry.entry_id, "id": cid, "type": "card.media",
                "kind": "video", "state": "playing", "ms": 300, "fallback": "timeout", "diagnostic_seq": 13,
            })
            hass.bus.async_fire("herald_event", {"entry_id": entry.entry_id, "id": cid, "type": "card.ended"})

        r_fb = await run_cam_test(emit_fallback_13)
        assert r_fb["transport"] == "Direct stream", r_fb
        assert "mjpeg" not in r_fb["transport"] and "mjpeg, 640x360" in r_fb["backup"], r_fb

        # (4d) Evicted seq, incomplete in_progress, receiver restart, skipped, and fetch timeout all degrade cleanly.
        tv.diagnostics_attempts = [
            {
                "seq": 20,
                "mode": "card",
                "transport": "direct",
                "engine": "exoplayer",
                "outcome": "in_progress",
                "furthest_stage": "first_frame",
                "stages_ms": {"start": 0, "first_frame": 100},
                "codec": "h265",
                "width": 3840,
                "height": 2160,
            },
        ]

        async def emit_evicted(cid):
            hass.bus.async_fire("herald_event", {
                "entry_id": entry.entry_id, "id": cid, "type": "card.media",
                "kind": "video", "state": "playing", "ms": 200, "diagnostic_seq": 15,
            })
            hass.bus.async_fire("herald_event", {"entry_id": entry.entry_id, "id": cid, "type": "card.ended"})

        r_evicted = await run_cam_test(emit_evicted)
        assert r_evicted["transport"] == "Direct stream", r_evicted

        async def emit_in_progress(cid):
            hass.bus.async_fire("herald_event", {
                "entry_id": entry.entry_id, "id": cid, "type": "card.media",
                "kind": "video", "state": "playing", "ms": 100, "diagnostic_seq": 20,
            })
            hass.bus.async_fire("herald_event", {"entry_id": entry.entry_id, "id": cid, "type": "card.ended"})

        r_inprog = await run_cam_test(emit_in_progress)
        assert r_inprog["transport"] == "Direct stream" and "h265" not in r_inprog["transport"], r_inprog

        # Receiver restart mid-test suppresses fetch completely.
        tv.diagnostics_attempts = [
            {
                "seq": 21,
                "mode": "card",
                "transport": "direct",
                "engine": "exoplayer",
                "outcome": "playing",
                "codec": "h264",
                "width": 1280,
                "height": 720,
            },
        ]
        diag_calls = len(tv.seen("GET", "diagnostics"))

        async def emit_with_restart(cid):
            hass.bus.async_fire("herald_event", {
                "entry_id": entry.entry_id, "id": cid, "type": "card.media",
                "kind": "video", "state": "playing", "ms": 150, "diagnostic_seq": 21,
            })
            tv.restart()
            await until(lambda: box.event_stream == tv.stream)
            hass.bus.async_fire("herald_event", {"entry_id": entry.entry_id, "id": cid, "type": "card.ended"})

        r_restart = await run_cam_test(emit_with_restart)
        assert r_restart["transport"] == "Direct stream" and len(tv.seen("GET", "diagnostics")) == diag_calls, r_restart

        # Skipped card does NOT fetch diagnostics.
        async def emit_skipped(cid):
            hass.bus.async_fire("herald_event", {"entry_id": entry.entry_id, "id": cid, "type": "card.skipped"})

        r_skip = await run_cam_test(emit_skipped)
        assert "Skipped" in r_skip["outcome"] and len(tv.seen("GET", "diagnostics")) == diag_calls, r_skip

        # Fetch error/timeout swallowed cleanly without breaking camera_test.
        with patch.object(diag, "fetch_receiver_diagnostics", new=AsyncMock(side_effect=TimeoutError())):
            async def emit_timeout(cid):
                hass.bus.async_fire("herald_event", {
                    "entry_id": entry.entry_id, "id": cid, "type": "card.media",
                    "kind": "video", "state": "playing", "ms": 180, "diagnostic_seq": 21,
                })
                hass.bus.async_fire("herald_event", {"entry_id": entry.entry_id, "id": cid, "type": "card.ended"})

            r_timeout = await run_cam_test(emit_timeout)
        assert r_timeout["transport"] == "Direct stream" and r_timeout["timing"] == "180 ms", r_timeout

        print("PASS diagnostics_v1 Download Diagnostics, golden privacy redaction, cache invalidation, and camera_test diagnostic_seq correlation")
    finally:
        tv.diagnostics_payload = saved_diag_payload
        tv.diagnostics_attempts = saved_diag_attempts
        tv.diagnostics_oversized = saved_diag_oversized
        if saved_diag_flag is None:
            tv.flags.pop("diagnostics_v1", None)
        else:
            tv.flags["diagnostics_v1"] = saved_diag_flag
        box.remote_keys = saved_remote_keys
        box.camera_prepare = saved_cam_prep
        box.push_stream_stats = saved_ps_stats
        await box.async_refresh()


async def guided_camera_test_checks(hass, tv, entry):
    import asyncio
    from custom_components.herald import camera_test, config_flow

    box = entry.runtime_data
    manager = hass.config_entries.options
    saved_transports = tv.flags.get("video_transports")
    saved_edition = tv.flags.get("edition")
    saved_push = tv.flags.get("stream_push_v1")
    saved_diag_flag = tv.flags.get("diagnostics_v1")
    saved_diag_attempts = list(tv.diagnostics_attempts)
    saved_options = dict(entry.options)
    saved_last = box.last_camera_test

    def _route_values(form):
        for key, validator in form["data_schema"].schema.items():
            if getattr(key, "schema", None) == "route":
                return [opt["value"] for opt in validator.config["options"]]
        raise AssertionError(f"route selector missing: {form}")

    try:
        # 1. Capability-filtered routes on non-webOS TVs: legacy Android without video_transports
        #    hides software/mjpeg/push/snapshot/compare; Android 0.7.1+ adds software/mjpeg; Tizen omits software.
        tv.flags.pop("video_transports", None)
        tv.flags["edition"] = "remote_shortcut"
        await box.async_refresh()
        f1 = await manager.async_init(entry.entry_id)
        form1 = await manager.async_configure(f1["flow_id"], {"next_step_id": "camera_test"})
        assert _route_values(form1) == ["auto", "stream", "webrtc"], _route_values(form1)
        manager.async_abort(f1["flow_id"])
        assert await camera_test.run(hass, entry, "camera.private_check", None, "software") is None

        tv.flags["video_transports"] = ["direct", "webrtc", "mjpeg"]
        await box.async_refresh()
        f2 = await manager.async_init(entry.entry_id)
        form2 = await manager.async_configure(f2["flow_id"], {"next_step_id": "camera_test"})
        assert _route_values(form2) == ["auto", "stream", "software", "webrtc", "mjpeg"], _route_values(form2)
        manager.async_abort(f2["flow_id"])

        tv.flags["edition"] = "tizen"
        tv.flags["video_transports"] = ["direct", "webrtc", "push", "mjpeg", "snapshot"]
        tv.flags["stream_push_v1"] = True
        await box.async_refresh()
        f3 = await manager.async_init(entry.entry_id)
        form3 = await manager.async_configure(f3["flow_id"], {"next_step_id": "camera_test"})
        tizen_routes = _route_values(form3)
        assert "software" not in tizen_routes and "compare" not in tizen_routes, tizen_routes
        assert tizen_routes == ["auto", "stream", "webrtc", "push", "mjpeg", "snapshot"], tizen_routes
        manager.async_abort(f3["flow_id"])

        # 2. Diagnostics-detected freeze marks route degraded/froze and does not record a clean last_camera_test.
        tv.flags["edition"] = "remote_shortcut"
        tv.flags["diagnostics_v1"] = True
        tv.diagnostics_attempts = [
            {
                "seq": 50, "mode": "card", "transport": "direct", "engine": "exoplayer",
                "outcome": "ended", "furthest_stage": "first_frame",
                "freezes": 2, "stalls": 1, "stages_ms": {"start": 0, "first_frame": 340, "stall": 1500},
            }
        ]
        await box.async_refresh()
        box.last_camera_test = "Previous clean test"
        hass.states.async_set("camera.private_check", "idle")
        before_frz = len(tv.seen("POST", "cards"))
        with patch.object(camera_test.services.webrtc, "resolve", return_value={"url": "rtsp://hidden.invalid/frz"}):
            task = asyncio.create_task(camera_test.run(hass, entry, "camera.private_check", None))
            await until(lambda: len(tv.seen("POST", "cards")) == before_frz + 1)
            cid = tv.seen("POST", "cards")[-1]["id"]
            hass.bus.async_fire("herald_event", {
                "entry_id": entry.entry_id, "id": cid, "type": "card.media",
                "kind": "video", "state": "playing", "ms": 340, "diagnostic_seq": 50,
            })
            hass.bus.async_fire("herald_event", {"entry_id": entry.entry_id, "id": cid, "type": "card.ended"})
            frz_res = await task
        assert "froze" in frz_res["outcome"].lower(), frz_res
        assert box.last_camera_test == "Previous clean test"

        # 3. Single-test abort dismisses the active card via DELETE /v1/cards/<id>.
        before_ab = len(tv.seen("POST", "cards"))
        with patch.object(camera_test.services.webrtc, "resolve", return_value={"url": "rtsp://hidden.invalid/ab"}):
            ab = await manager.async_init(entry.entry_id)
            afid = ab["flow_id"]
            await manager.async_configure(afid, {"next_step_id": "camera_test"})
            await manager.async_configure(afid, {"camera": "camera.private_check"})
            await until(lambda: len(tv.seen("POST", "cards")) == before_ab + 1)
            ab_card = tv.seen("POST", "cards")[-1]
            manager.async_abort(afid)
            await hass.async_block_till_done()
        await until(lambda: len(tv.seen("DELETE", f"cards/{ab_card['id']}")) == 1)

        # 4. Stale flow results (run_id mismatch) are discarded cleanly instead of rendering old data.
        stale_flow = config_flow.SpeakerOptions()
        stale_flow.hass = hass
        stale_flow.handler = entry.entry_id
        stale_flow._camera_run_seq = 2
        stale_flow._camera_result_run_id = 1
        stale_flow._camera_check_kind = "compare"
        stale_flow._camera_result = {"routes": [], "skipped": [], "truncated": False}
        stale_view = await stale_flow.async_step_camera_compare_result(None)
        assert stale_view["step_id"] == "camera_unavailable", stale_view

        # 5. Bounded total timeout stops sequential comparison cleanly and leaves options untouched.
        tv.flags["edition"] = "webos"
        tv.flags["video_transports"] = ["direct", "webrtc", "push", "mjpeg", "snapshot", "fallback"]
        await box.async_refresh()
        saved_total = camera_test.COMPARE_TOTAL_TIMEOUT
        saved_wait = camera_test.COMPARE_WAIT_TIMEOUT
        try:
            camera_test.COMPARE_TOTAL_TIMEOUT = 0.01
            camera_test.COMPARE_WAIT_TIMEOUT = 0.05
            with patch.object(camera_test.services.webrtc, "resolve", return_value={"url": "rtsp://hidden.invalid/cap"}):
                before_cap = len(tv.seen("POST", "cards"))
                cap_res = await camera_test.compare(hass, entry, "camera.private_check", None)
                assert cap_res is not None and cap_res["truncated"] is True, cap_res
                assert len(tv.seen("POST", "cards")) <= before_cap + 1
                formatted = camera_test.format_comparison(cap_res)
                assert "Stopped early" in formatted["summary"], formatted["summary"]
                assert "hidden.invalid" not in formatted["summary"]
                assert "private_check" not in formatted["summary"]
        finally:
            camera_test.COMPARE_TOTAL_TIMEOUT = saved_total
            camera_test.COMPARE_WAIT_TIMEOUT = saved_wait

        # 6. Translations load cleanly for new camera comparison & confirmation keys in en and de.
        en_tr = await translation.async_get_translations(hass, "en", "options", ["herald"])
        de_tr = await translation.async_get_translations(hass, "de", "options", ["herald"])
        for key in (
            "component.herald.options.progress.comparing_camera",
            "component.herald.options.step.camera_compare_result.title",
            "component.herald.options.step.camera_compare_result.description",
            "component.herald.options.step.camera_compare_result.data.overlay_visible",
            "component.herald.options.step.camera_compare_result.data.playback_continued",
            "component.herald.options.step.camera_compare_result.data.next_action",
            "component.herald.options.step.camera_result.data.overlay_visible",
        ):
            assert key in en_tr and key in de_tr, key
            assert en_tr[key] != de_tr[key], (key, en_tr[key])

        # 7. Incomplete observations (timed out after first frame or working backup without card.ended)
        #    are clearly reported, retain timings and failure/freeze details, and never win recommendations,
        #    while normal completion and interrupted tests behave cleanly.
        obs_first_to = camera_test.Observation()
        obs_first_to.record({
            "type": "card.media", "kind": "video", "state": "playing", "ms": 500,
        })
        obs_first_to.timed_out = True
        assert obs_first_to.incomplete is True
        assert obs_first_to.status_code() == "incomplete"
        rep_first_to = obs_first_to.report("webrtc", True)
        assert rep_first_to["timing"] == "500 ms"
        assert "The test timed out." in rep_first_to["outcome"], rep_first_to
        assert "\u2014" not in rep_first_to["outcome"]

        obs_backup_to = camera_test.Observation()
        obs_backup_to.record({
            "type": "card.media", "kind": "video", "state": "failed", "failure": "no_picture",
        })
        obs_backup_to.record({
            "type": "card.media", "kind": "video", "state": "playing", "ms": 900, "fallback": "no_picture",
        })
        obs_backup_to.timed_out = True
        assert obs_backup_to.incomplete is True
        assert obs_backup_to.backup_started is True
        assert obs_backup_to.recovered_on_backup is False
        assert obs_backup_to.status_code() == "incomplete"
        rep_backup_to = obs_backup_to.report("webrtc", True)
        assert rep_backup_to["timing"] == "900 ms" and "attempted" in rep_backup_to["backup"]
        assert "main feed failed" in rep_backup_to["outcome"] and "backup" in rep_backup_to["outcome"]
        assert "The test timed out." in rep_backup_to["outcome"], rep_backup_to

        obs_stall_to = camera_test.Observation()
        obs_stall_to.record({"type": "card.media", "kind": "video", "state": "playing", "ms": 420})
        obs_stall_to.record({
            "type": "card.media", "kind": "video", "state": "stalled", "after_first_frame": True,
        })
        obs_stall_to.timed_out = True
        assert obs_stall_to.status_code() == "failed"
        assert obs_stall_to.froze is True and obs_stall_to.first_ms == 420 and obs_stall_to.failure_reason == "stall"
        rep_stall_to = obs_stall_to.report("webrtc", True)
        assert "froze" in rep_stall_to["outcome"].lower() and "The test timed out." in rep_stall_to["outcome"]

        obs_fail_before_to = camera_test.Observation()
        obs_fail_before_to.record({
            "type": "card.media", "kind": "video", "state": "failed", "failure": "decode",
        })
        obs_fail_before_to.timed_out = True
        assert obs_fail_before_to.status_code() == "failed" and obs_fail_before_to.failure_reason == "decode"
        rep_fail_before = obs_fail_before_to.report("direct", False)
        assert "before the first frame" in rep_fail_before["outcome"] and "The test timed out." in rep_fail_before["outcome"]

        obs_diag_frz_to = camera_test.Observation()
        obs_diag_frz_to.record({"type": "card.media", "kind": "video", "state": "playing", "ms": 500})
        obs_diag_frz_to.apply_diagnostics({"freezes": 2, "stalls": 1, "stages_ms": {"first_frame": 500, "stall": 1500}}, None)
        obs_diag_frz_to.timed_out = True
        assert obs_diag_frz_to.status_code() == "incomplete"
        assert obs_diag_frz_to.froze is True and obs_diag_frz_to.freeze_count == 2 and obs_diag_frz_to.stall_count == 1
        assert "froze" in obs_diag_frz_to.report("direct", False)["outcome"].lower()
        assert "The test timed out." in obs_diag_frz_to.report("direct", False)["outcome"]

        obs_backup_frz_to = camera_test.Observation()
        obs_backup_frz_to.record({"type": "card.media", "kind": "video", "state": "failed", "failure": "timeout"})
        obs_backup_frz_to.record({"type": "card.media", "kind": "video", "state": "playing", "ms": 850, "fallback": "timeout"})
        obs_backup_frz_to.apply_diagnostics(None, {"freezes": 1, "stalls": 0})
        obs_backup_frz_to.timed_out = True
        assert obs_backup_frz_to.status_code() == "incomplete"
        assert obs_backup_frz_to.backup_froze is True and obs_backup_frz_to.recovered_on_backup is False
        assert "The test timed out." in obs_backup_frz_to.report("webrtc", True)["outcome"]

        obs_normal_ok = camera_test.Observation()
        obs_normal_ok.record({"type": "card.media", "kind": "video", "state": "playing", "ms": 500})
        obs_normal_ok.record({"type": "card.ended"})
        assert obs_normal_ok.incomplete is False and obs_normal_ok.status_code() == "ok"
        assert "timed out" not in obs_normal_ok.report("webrtc", True)["outcome"].lower()

        obs_normal_backup = camera_test.Observation()
        obs_normal_backup.record({"type": "card.media", "kind": "video", "state": "failed", "failure": "no_picture"})
        obs_normal_backup.record({"type": "card.media", "kind": "video", "state": "playing", "ms": 900, "fallback": "no_picture"})
        obs_normal_backup.record({"type": "card.ended"})
        assert obs_normal_backup.incomplete is False and obs_normal_backup.recovered_on_backup is True
        assert obs_normal_backup.status_code() == "degraded"

        # _pick_best_routes excludes incomplete rows from both clean (video and decoder-free) and fallback paths.
        incomplete_rows = [
            {"route": "webrtc", "label": "WebRTC through Home Assistant", "status": "incomplete", "timing": "500 ms", "timed_out": True, "incomplete": True},
            {"route": "push", "label": "Push stream through Home Assistant", "status": "incomplete", "timing": "310 ms", "timed_out": True, "incomplete": True},
            {"route": "auto", "label": "Automatic", "status": "incomplete", "timing": "900 ms", "backup": True, "recovered_on_backup": False, "backup_froze": False, "timed_out": True, "incomplete": True},
            {"route": "stream", "label": "Direct stream", "status": "ok", "timing": "200 ms", "timed_out": True},
            {"route": "mjpeg", "label": "MJPEG through Home Assistant", "status": "ok", "timing": "250 ms", "incomplete": True},
            {"route": "hls", "label": "HLS through Home Assistant", "status": "degraded", "recovered_on_backup": True, "backup_froze": False, "timed_out": True, "timing": "700 ms"},
        ]
        assert camera_test._pick_best_routes(incomplete_rows) == (None, None)
        sugg_inc = camera_test.suggest_route(incomplete_rows, overlay_visible="yes", playback_continued="yes")
        assert "No test finished successfully" in sugg_inc and "\u2014" not in sugg_inc and ";" not in sugg_inc, sugg_inc
        sugg_inc_pb = camera_test.suggest_route(incomplete_rows, overlay_visible="yes", playback_continued="no")
        assert "no decoder-free route" in sugg_inc_pb.lower()
        sugg_inc_vis = camera_test.suggest_route(incomplete_rows, overlay_visible="no", playback_continued="yes")
        assert "overlay was not visible" in sugg_inc_vis, sugg_inc_vis

        completed_backup_row = {
            "route": "auto", "label": "Automatic", "status": "degraded",
            "recovered_on_backup": True, "backup_froze": False, "timing": "900 ms",
            "timed_out": False, "incomplete": False,
        }
        assert camera_test._pick_best_routes([*incomplete_rows, completed_backup_row]) == (completed_backup_row, None)
        completed_df_row = {
            "route": "snapshot", "label": "Snapshot stream through Home Assistant",
            "status": "ok", "timing": "620 ms", "timed_out": False, "incomplete": False,
        }
        assert camera_test._pick_best_routes([*incomplete_rows, completed_df_row]) == (completed_df_row, completed_df_row)

        # Live async checks: non-webOS run, webOS run_route, sequential compare, and interrupted tests.
        saved_single_wait = camera_test.SINGLE_WAIT_TIMEOUT
        saved_cmp_wait = camera_test.COMPARE_WAIT_TIMEOUT
        saved_cmp_total = camera_test.COMPARE_TOTAL_TIMEOUT
        try:
            # (7a) Non-webOS run() missing card.ended after first frame: dismisses card, keeps timing,
            #      does not overwrite last_camera_test.
            tv.flags["edition"] = "remote_shortcut"
            tv.flags["video_transports"] = ["direct", "webrtc", "mjpeg"]
            await box.async_refresh()
            box.last_camera_test = "Previous clean android test"
            camera_test.SINGLE_WAIT_TIMEOUT = 0.12
            listeners_before = hass.bus.async_listeners().get("herald_event", 0)
            before_n = len(tv.seen("POST", "cards"))
            with patch.object(camera_test.services.webrtc, "resolve", return_value={"url": "rtsp://hidden.invalid/noend"}):
                task = asyncio.create_task(camera_test.run(hass, entry, "camera.private_check", None))
                await until(lambda: len(tv.seen("POST", "cards")) == before_n + 1)
                c_noend = tv.seen("POST", "cards")[-1]
                hass.bus.async_fire("herald_event", {
                    "entry_id": entry.entry_id, "id": c_noend["id"], "type": "card.media",
                    "kind": "video", "state": "playing", "ms": 500,
                })
                rep_noend = await task
            assert rep_noend is not None and rep_noend["timing"] == "500 ms", rep_noend
            assert "The test timed out." in rep_noend["outcome"], rep_noend
            assert box.last_camera_test == "Previous clean android test"
            assert len(tv.seen("DELETE", f"cards/{c_noend['id']}")) == 1
            assert hass.bus.async_listeners().get("herald_event", 0) == listeners_before

            # (7b) webOS single run_route() missing card.ended after first frame.
            tv.flags["edition"] = "webos"
            tv.flags["video_transports"] = ["direct", "webrtc", "push", "mjpeg", "snapshot", "fallback"]
            tv.flags["stream_push_v1"] = True
            tv.flags["diagnostics_v1"] = True
            await box.async_refresh()
            before_ws = len(tv.seen("POST", "cards"))
            with patch.object(camera_test.services.webrtc, "resolve", return_value={"webrtc": {"camera": "camera.private_check", "ice_servers": []}}):
                task = asyncio.create_task(camera_test.run_route(hass, entry, "camera.private_check", None, "webrtc"))
                await until(lambda: len(tv.seen("POST", "cards")) == before_ws + 1)
                c_ws = tv.seen("POST", "cards")[-1]
                hass.bus.async_fire("herald_event", {
                    "entry_id": entry.entry_id, "id": c_ws["id"], "type": "card.media",
                    "kind": "video", "state": "playing", "ms": 500,
                })
                row_ws = await task
            assert row_ws is not None and row_ws["status"] == "incomplete", row_ws
            assert row_ws["timed_out"] is True and row_ws["incomplete"] is True
            assert row_ws["first_ms"] == 500 and row_ws["timing"] == "500 ms"
            assert row_ws["reason"] == "test timed out"
            assert len(tv.seen("DELETE", f"cards/{c_ws['id']}")) == 1
            single_fmt = camera_test.format_single_webos(row_ws, overlay_visible="yes", playback_continued="yes")
            assert sorted(single_fmt) == sorted(["outcome", "preparation", "still", "timing", "transport", "backup", "previous"])
            assert single_fmt["timing"] == "500 ms"
            assert "The test timed out." in single_fmt["outcome"]
            assert "No test finished successfully" in single_fmt["outcome"], single_fmt["outcome"]
            assert "\u2014" not in single_fmt["outcome"]

            # (7c) Sequential compare(): incomplete after backup, incomplete after first frame,
            #      failed+froze missing end, incomplete decoder-free, and normal completion on mjpeg.
            tv.diagnostics_attempts = [
                {
                    "seq": 60, "mode": "card", "transport": "webrtc", "engine": "webview",
                    "outcome": "failed_before_frame", "furthest_stage": "track", "failure_reason": "no_picture",
                    "stages_ms": {"start": 0, "track": 400},
                },
                {
                    "seq": 61, "mode": "card", "transport": "mjpeg", "engine": "mjpeg",
                    "outcome": "playing", "fallback_from": "webrtc", "furthest_stage": "first_frame",
                    "stages_ms": {"start": 0, "first_frame": 900}, "codec": "mjpeg", "width": 640, "height": 360,
                },
                {
                    "seq": 62, "mode": "card", "transport": "direct", "engine": "hls",
                    "outcome": "stall", "furthest_stage": "first_frame", "failure_reason": "timeout",
                    "freezes": 2, "stalls": 1, "stages_ms": {"start": 0, "first_frame": 420, "stall": 1300},
                },
            ]

            async def fake_cmp_resolve(hass_arg, entity_id, transport="auto", *args, **kwargs):
                if transport in ("auto", "webrtc"):
                    return {"webrtc": {"camera": entity_id, "ice_servers": []}}
                if transport == "stream":
                    return {"url": "rtsp://admin:SENTINEL-T07@192.0.2.88/private_check"}
                if transport == "push":
                    return {"push": {"camera": entity_id}}
                if transport == "mjpeg":
                    return {"mjpeg": "http://127.0.0.1:8123/api/camera_proxy_stream/private_check?authSig=SENTINEL-T07"}
                if transport == "snapshot":
                    return {"snapshot": "http://127.0.0.1:8123/api/camera_proxy/private_check?authSig=SENTINEL-T07"}
                raise AssertionError(f"unexpected transport {transport!r}")

            camera_test.COMPARE_WAIT_TIMEOUT = 0.12
            camera_test.COMPARE_TOTAL_TIMEOUT = 20.0
            base_c = len(tv.seen("POST", "cards"))
            with patch.object(camera_test.services.webrtc, "resolve", side_effect=fake_cmp_resolve):
                cmp_task = asyncio.create_task(camera_test.compare(hass, entry, "camera.private_check", None))
                # Only MJPEG and snapshot report a normal end. Each missing end
                # should dismiss that card before moving on to the next route.
                trials = [
                    ("auto", [
                        dict(state="failed", failure="no_picture", diagnostic_seq=60),
                        dict(state="playing", ms=900, fallback="no_picture", diagnostic_seq=61),
                    ]),
                    ("webrtc", [dict(state="playing", ms=500)]),
                    ("stream", [
                        dict(state="playing", ms=420, diagnostic_seq=62),
                        dict(state="stalled", after_first_frame=True, diagnostic_seq=62),
                    ]),
                    ("push", [dict(state="playing", ms=310)]),
                    ("mjpeg", [dict(state="playing", ms=610)]),
                    ("snapshot", [dict(state="failed", failure="decode")]),
                ]
                for offset, (route, events) in enumerate(trials, 1):
                    await until(lambda: len(tv.seen("POST", "cards")) == base_c + offset)
                    cid = tv.seen("POST", "cards")[-1]["id"]
                    identity = {"entry_id": entry.entry_id, "id": cid}
                    for event in events:
                        hass.bus.async_fire("herald_event", {
                            **identity, "type": "card.media", "kind": "video", **event,
                        })
                    if route in ("mjpeg", "snapshot"):
                        hass.bus.async_fire("herald_event", {**identity, "type": "card.ended"})
                    else:
                        await until(lambda: len(tv.seen("DELETE", f"cards/{cid}")) == 1)
                cmp_res = await cmp_task

            assert cmp_res is not None and cmp_res["truncated"] is False, cmp_res
            by_route = {r["route"]: r for r in cmp_res["routes"]}
            assert by_route["auto"]["status"] == "incomplete" and by_route["auto"]["recovered_on_backup"] is False
            assert by_route["auto"]["first_ms"] == 900 and by_route["auto"]["stage"] == "track"
            assert by_route["auto"]["reason_code"] == "no_picture" and "mjpeg, 640x360" in by_route["auto"]["backup_text"]
            assert by_route["webrtc"]["status"] == "incomplete" and by_route["webrtc"]["first_ms"] == 500
            assert by_route["stream"]["status"] == "failed" and by_route["stream"]["froze"] is True
            assert by_route["stream"]["first_ms"] == 420 and by_route["stream"]["freeze_count"] == 2 and by_route["stream"]["stall_count"] == 1
            assert by_route["stream"]["timed_out"] is True and by_route["stream"]["stage"] == "first_frame"
            assert by_route["push"]["status"] == "incomplete" and by_route["push"]["first_ms"] == 310
            assert by_route["mjpeg"]["status"] == "ok" and by_route["mjpeg"]["first_ms"] == 610 and by_route["mjpeg"]["incomplete"] is False
            assert by_route["snapshot"]["status"] == "failed" and by_route["snapshot"]["reason_code"] == "decode"

            best_tv, best_df = camera_test._pick_best_routes(cmp_res["routes"])
            assert best_tv is by_route["mjpeg"] and best_df is by_route["mjpeg"], (best_tv, best_df)
            without_mjpeg = [r for r in cmp_res["routes"] if r["route"] != "mjpeg"]
            assert camera_test._pick_best_routes(without_mjpeg) == (None, None)

            cmp_fmt = camera_test.format_comparison(cmp_res, overlay_visible="yes", playback_continued="yes")
            assert "Incomplete" in cmp_fmt["summary"] and "Recovered on backup" not in cmp_fmt["summary"], cmp_fmt["summary"]
            assert "900 ms" in cmp_fmt["summary"] and "stage: track" in cmp_fmt["summary"]
            assert "connected with no video frames" in cmp_fmt["summary"]
            assert "500 ms" in cmp_fmt["summary"] and "420 ms" in cmp_fmt["summary"]
            assert "freezes: 2, stalls: 1" in cmp_fmt["summary"] and "test timed out" in cmp_fmt["summary"]
            assert "610 ms" in cmp_fmt["summary"]
            assert "MJPEG through Home Assistant" in cmp_fmt["suggested"], cmp_fmt["suggested"]
            assert "SENTINEL-T07" not in cmp_fmt["summary"] and "192.0.2.88" not in cmp_fmt["summary"] and "private_check" not in cmp_fmt["summary"]

            # Cancellation and the overall deadline must release the active card
            # even if the TV already reported a frame.
            camera_test.SINGLE_WAIT_TIMEOUT = camera_test.COMPARE_WAIT_TIMEOUT = 10.0
            for scenario in ("single", "compare", "deadline"):
                camera_test.COMPARE_TOTAL_TIMEOUT = 0.15 if scenario == "deadline" else 20.0
                before = len(tv.seen("POST", "cards"))
                with patch.object(camera_test.services.webrtc, "resolve", side_effect=fake_cmp_resolve):
                    check = (
                        camera_test.run_route(hass, entry, "camera.private_check", None, "webrtc")
                        if scenario == "single" else
                        camera_test.compare(hass, entry, "camera.private_check", None)
                    )
                    pending = asyncio.create_task(check)
                    await until(lambda: len(tv.seen("POST", "cards")) == before + 1)
                    cid = tv.seen("POST", "cards")[-1]["id"]
                    hass.bus.async_fire("herald_event", {
                        "entry_id": entry.entry_id, "id": cid, "type": "card.media",
                        "kind": "video", "state": "playing", "ms": 450,
                    })
                    await hass.async_block_till_done()
                    if scenario == "deadline":
                        interrupted = await pending
                        assert interrupted["truncated"] and interrupted["routes"], interrupted
                        assert all(
                            r["status"] == "timeout" and r["timed_out"] and r["incomplete"]
                            for r in interrupted["routes"]
                        )
                        assert camera_test._pick_best_routes(interrupted["routes"]) == (None, None)
                    else:
                        pending.cancel()
                        try:
                            await pending
                        except asyncio.CancelledError:
                            pass
                        else:
                            raise AssertionError(f"{scenario} ignored cancellation")
                assert len(tv.seen("DELETE", f"cards/{cid}")) == 1
                assert len(tv.seen("POST", "cards")) == before + 1
                assert hass.bus.async_listeners().get("herald_event", 0) == listeners_before
        finally:
            camera_test.SINGLE_WAIT_TIMEOUT = saved_single_wait
            camera_test.COMPARE_WAIT_TIMEOUT = saved_cmp_wait
            camera_test.COMPARE_TOTAL_TIMEOUT = saved_cmp_total

        assert dict(entry.options) == saved_options
        print("PASS capability-filtered routes, freeze detection, abort cleanup, stale discard, bounded timeout, incomplete exclusion and translations")
    finally:
        tv.diagnostics_attempts = saved_diag_attempts
        if saved_transports is None:
            tv.flags.pop("video_transports", None)
        else:
            tv.flags["video_transports"] = saved_transports
        if saved_edition is None:
            tv.flags.pop("edition", None)
        else:
            tv.flags["edition"] = saved_edition
        if saved_push is None:
            tv.flags.pop("stream_push_v1", None)
        else:
            tv.flags["stream_push_v1"] = saved_push
        if saved_diag_flag is None:
            tv.flags.pop("diagnostics_v1", None)
        else:
            tv.flags["diagnostics_v1"] = saved_diag_flag
        box.last_camera_test = saved_last
        await box.async_refresh()


if __name__ == "__main__":
    run(exercise)
    sys.stdout.flush()
    sys.stderr.flush()
    # CPython 3.14 segfaults in GC at interpreter shutdown after the HA fixtures stop.
    os._exit(0)
