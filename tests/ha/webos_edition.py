"""Offline Home Assistant tests for non-Android webOS edition guards."""

from datetime import timedelta
from types import SimpleNamespace
from unittest.mock import AsyncMock, patch

from fake_herald import FakeHerald, action, pair, run, until


def test_webos_edition():
    async def exercise(hass, east, west, root):
        from homeassistant.components.update import UpdateEntityFeature
        from homeassistant.exceptions import HomeAssistantError
        from homeassistant.helpers import issue_registry as ir

        from custom_components.herald import (
            adb_updater,
            camera_test,
            config_flow,
            const as herald_const,
            diagnostics,
            repairs,
            update,
            webos_playback,
            webrtc,
        )
        from custom_components.herald.const import DOMAIN
        from custom_components.herald.coordinator import (
            NON_ANDROID_EDITIONS,
            is_non_android_edition,
            is_tizen_edition,
        )

        assert NON_ANDROID_EDITIONS == ("tizen", "webos")

        # Configure East as a non-Android webOS receiver reporting overlay_allowed=False.
        east.version = "0.1.0"
        east.flags["edition"] = "webos"
        east.flags["overlay_allowed"] = False
        east.flags["tv_state_v1"] = False
        east.flags["tv_control_v1"] = False
        east.flags["remote_keys_v1"] = False
        east.flags["animated_gif_v1"] = False
        east.flags.pop("remote_shortcut", None)

        # 1. Resolve edition fails closed for webos (even when configured is explicit).
        for configured in ("auto", "standard", "remote_shortcut"):
            try:
                adb_updater.resolve_edition(configured, "webos")
            except adb_updater.AdbUpdateError as exc:
                assert exc.code == "unsupported_edition", exc.code
                assert "webOS" in exc.message, exc.message
            else:
                raise AssertionError(f"resolve_edition({configured!r}, 'webos') should fail")

        # 2. Pair and reload cleanly against the webOS FakeHerald over pinned loopback HTTPS.
        entry = await pair(hass, east)
        box = entry.runtime_data
        assert is_non_android_edition(box.data) is True
        assert is_tizen_edition(box.data) is False
        assert webos_playback.is_webos_edition(box.data) is True
        assert await hass.config_entries.async_reload(entry.entry_id) is True
        box = entry.runtime_data
        assert is_non_android_edition(box.data) is True
        assert is_tizen_edition(box.data) is False
        assert webos_playback.is_webos_edition(box.data) is True

        # 3. Diagnostics and connection summary preserve 'webos' / 'webOS' without Android wording.
        status_report = diagnostics.receiver_status(box.data)
        assert status_report.get("edition") == "webos", status_report
        box.probe_report = status_report
        summary = camera_test.setup_summary(box, "0.9.4")
        assert "**TV** · webOS 0.1.0" in summary, summary
        assert "**TV screen** · On" in summary, summary
        assert "**Overlay** · Unavailable" in summary, summary
        assert "Android screen" not in summary, summary
        assert "Allow display over other apps" not in summary, summary
        assert "**TV state** · Unavailable" in summary
        assert "**TV control** · Unavailable" in summary
        assert "media player is unavailable" in summary
        assert "Notifications" in summary and "Unknown" in summary
        assert "Notification access" not in summary

        # The probe report is authoritative even if the coordinator has older flags.
        for state, control in ((True, False), (False, True), (True, True), (None, False)):
            box.probe_report = diagnostics.receiver_status({
                "edition": "webos", "tv_state_v1": state, "tv_control_v1": control,
            })
            summary = camera_test.setup_summary(box, "test")
            labels = {True: "Supported", False: "Unavailable", None: "Not reported"}
            assert f"**TV state** · {labels[state]}" in summary
            assert f"**TV control** · {labels[control]}" in summary
            assert "media player is unavailable" not in summary
        box.probe_report = diagnostics.receiver_status({
            "edition": "webos", "tv_state_v1": True,
            "tv": {"usage_stats_supported": True, "app": {"package": "PRIVATE"}},
        })
        summary = camera_test.setup_summary(box, "test")
        assert "**Current app** · Reported" in summary and "PRIVATE" not in summary
        assert "**TV control** · Not reported" in summary
        box.probe_report = status_report

        # An unavailable media player does not prevent a notification from reaching the receiver.
        assert hass.states.get("media_player.east").state == "unavailable"
        notify = "notify.east_notify"
        assert hass.states.get(notify).state == "unknown"
        await hass.services.async_call(
            "notify", "send_message", {"entity_id": notify, "message": "Hello"}, blocking=True
        )
        assert east.seen("POST", "cards")[-1] == {"category": "general", "message": "Hello"}
        east.next["GET", "status"] = (503, {"ok": False, "error": "unavailable"})
        await box.async_refresh()
        assert hass.states.get(notify).state == "unavailable"
        await box.probe_connection()
        assert hass.states.get(notify).state not in ("unknown", "unavailable")
        assert hass.states.get("media_player.east").state == "unavailable"
        print("PASS webOS capability reporting, notification delivery and status recovery")

        # 4. Enable adb_update_enabled in options to prove every Android/ADB repair stays suppressed.
        hass.config_entries.async_update_entry(
            entry,
            options={
                **(entry.options or {}),
                "adb_update_enabled": True,
                "adb_restart_enabled": True,
                "adb_recovery_enabled": True,
            },
        )
        await box.async_refresh()
        await box.async_note_adb(adb_updater.AdbUpdateError("adb_connect_failed", "refused"))
        box._check_overlay(box.data)
        box._check_tv_grants(
            {
                **box.data,
                "tv_state_v1": True,
                "tv": {
                    "usage_stats_supported": True,
                    "usage_stats_allowed": False,
                    "notification_listener_supported": True,
                    "notification_listener_connected": False,
                    "notification_listener_allowed": False,
                },
            }
        )
        assert box.shortcut_fixable(box.data) is False

        registry = ir.async_get(hass)
        for issue_id in (
            box.overlay_issue_id(),
            box.adb_issue_id(),
            box.shortcut_issue_id(),
            box.usage_stats_issue_id(),
            box.media_listener_issue_id(),
        ):
            assert registry.async_get_issue(DOMAIN, issue_id) is None, issue_id

        # _maybe_restart_over_adb must never start an ADB task for webOS.
        box.unreachable_since = 0.0
        box._maybe_restart_over_adb(999999.0)
        assert box._adb_restart_task is None

        # 5. ADB repair flows abort with unsupported_edition without touching ADB.
        with patch.object(
            adb_updater, "ensure_adb_key", new_callable=AsyncMock
        ) as mock_key:
            for flow_cls in (
                repairs.OverlayRepair,
                repairs.UsageStatsRepair,
                repairs.MediaListenerRepair,
                repairs.AdbRepair,
            ):
                flow = flow_cls({"entry_id": entry.entry_id})
                flow.hass = hass
                res = await flow.async_step_init({})
                assert res["type"] == "abort", (flow_cls.__name__, res)
                assert res["reason"] == "unsupported_edition", (flow_cls.__name__, res)
            mock_key.assert_not_awaited()

        # 6. AppUpdate reports installed_version as latest_version (no false update prompt),
        #    hides INSTALL|PROGRESS, and refuses async_install.
        update_state = hass.states.get("update.east_herald_app")
        assert update_state is not None, "update.east_herald_app missing"
        assert update_state.state == "off", (update_state.state, update_state.attributes)
        assert update_state.attributes["installed_version"] == "0.1.0", update_state.attributes
        assert update_state.attributes["latest_version"] == "0.1.0", update_state.attributes
        assert update_state.attributes.get("release_url") is None, update_state.attributes
        app_update = update.AppUpdate(box, "0.9.4")
        assert app_update.supported_features == UpdateEntityFeature(0)
        try:
            await app_update.async_install("0.9.4", False)
        except HomeAssistantError as exc:
            assert "webOS" in str(exc), str(exc)
        else:
            raise AssertionError("AppUpdate.async_install should fail on webos")

        # 7. SpeakerOptions._tv_settings omits adb_updates and adb_recovery; adb_updates step fails closed;
        #    tv_control uses webOS guidance even when elevated webOS reports tv_state_v1=True.
        opts = config_flow.SpeakerOptions()
        opts.hass = hass
        opts.handler = entry.entry_id
        menu = opts._tv_settings()
        assert "adb_updates" not in menu, menu
        assert "adb_recovery" not in menu, menu
        assert "webos_playback" in menu, menu
        assert "offline_warnings" in menu, menu
        east.flags["tv_state_v1"] = True
        east.flags["tv_control_v1"] = True
        await box.async_refresh()
        tv_control_form = await opts.async_step_tv_control(None)
        assert tv_control_form["type"] == "form", tv_control_form
        webos_note = tv_control_form["description_placeholders"]["edition_note"]
        assert "Herald for webOS" in webos_note and "Remote shortcut" not in webos_note, webos_note
        east.flags["tv_state_v1"] = False
        east.flags["tv_control_v1"] = False
        await box.async_refresh()
        adb_form = await opts.async_step_adb_updates(None)
        assert adb_form["type"] == "form"
        assert adb_form["errors"].get("base") == "unsupported_edition", adb_form
        adb_submit = await opts.async_step_adb_updates(
            {"adb_update_enabled": True, "adb_edition": "auto"}
        )
        assert adb_submit["type"] == "form"
        assert adb_submit["errors"].get("base") == "unsupported_edition", adb_submit

        # 8. NotReceivingRepair raises not_receiving_webos (no ADB wording) and never calls restart_receiver_over_adb.
        import json
        from pathlib import Path
        from homeassistant.components.repairs.issue_handler import RepairsFlowManager
        from custom_components.herald import const as herald_const

        orig_after = herald_const.NOT_RECEIVING_AFTER
        herald_const.NOT_RECEIVING_AFTER = 0
        east.broken[("GET", "status")] = (503, {"ok": False, "error": "busy"})
        try:
            await box.async_refresh()
            nr_issue = registry.async_get_issue(DOMAIN, box.issue_id())
            assert nr_issue is not None and nr_issue.translation_key == "not_receiving_webos", nr_issue
            strings_issues = json.loads(
                (Path(__file__).resolve().parents[2] / "custom_components/herald/strings.json").read_text(encoding="utf-8")
            )["issues"]
            assert "adb" not in json.dumps(strings_issues["not_receiving_webos"]).lower()
            repairs_mgr = RepairsFlowManager(hass)
            with (
                patch.object(
                    adb_updater, "probe_tcp", new=AsyncMock(return_value="open")
                ),
                patch.object(
                    adb_updater, "restart_receiver_over_adb", new_callable=AsyncMock
                ) as mock_restart,
            ):
                opened = await repairs_mgr.async_init(DOMAIN, context={"issue_id": box.issue_id()})
                assert opened["type"] == "form" and opened["errors"] == {}, opened
                nr = repairs.NotReceivingRepair({"entry_id": entry.entry_id})
                nr.hass = hass
                res = await nr.async_step_init({})
                assert res["type"] == "form", res
                assert res["errors"].get("base") == "not_running", res
                mock_restart.assert_not_awaited()
        finally:
            herald_const.NOT_RECEIVING_AFTER = orig_after
            east.broken.pop(("GET", "status"), None)
            await box.async_refresh()
            assert registry.async_get_issue(DOMAIN, box.issue_id()) is None

        # 9. HeraldMediaPlayer hides unsupported playback features when media_control_supported=False.
        from homeassistant.components.media_player import MediaPlayerEntityFeature
        from custom_components.herald.media_player import HeraldMediaPlayer

        mp = HeraldMediaPlayer(box)
        box.data = {
            **box.data,
            "tv_control_v1": True,
            "tv": {
                "app_launch_supported": True,
                "media_control_supported": False,
                "volume_supported": True,
                "volume_fixed": False,
            },
        }
        hass.config_entries.async_update_entry(
            entry,
            options={**(entry.options or {}), "tv_volume_enabled": True},
        )
        feats = mp.supported_features
        assert not (feats & MediaPlayerEntityFeature.PLAY), feats
        assert not (feats & MediaPlayerEntityFeature.PAUSE), feats
        assert not (feats & MediaPlayerEntityFeature.NEXT_TRACK), feats
        assert bool(feats & MediaPlayerEntityFeature.SELECT_SOURCE), feats
        assert bool(feats & MediaPlayerEntityFeature.VOLUME_STEP), feats

        # 10. Guided webOS camera compatibility checks (PLAN-20261221-webos-camera-reliability T07):
        #     capability filtering, software skipped, sequential muted comparison, degradation/freeze/timeout,
        #     cleanup on interruption, redaction, manual confirmation (unknown != success), rerun, zero mutations.
        import asyncio
        from fake_herald import until
        from homeassistant.exceptions import ServiceValidationError

        def _route_values(form):
            for key, validator in form["data_schema"].schema.items():
                if getattr(key, "schema", None) == "route":
                    return [opt["value"] for opt in validator.config["options"]]
            raise AssertionError(f"route selector missing: {form}")

        saved_transports = east.flags.get("video_transports")
        saved_push_flag = east.flags.get("stream_push_v1")
        saved_diag_flag = east.flags.get("diagnostics_v1")
        saved_diag_attempts = list(east.diagnostics_attempts)
        saved_wait = camera_test.COMPARE_WAIT_TIMEOUT
        saved_total = camera_test.COMPARE_TOTAL_TIMEOUT
        saved_options = dict(entry.options)
        saved_last = box.last_camera_test
        saved_cam_cards = dict(box.camera_cards)
        try:
            east.flags["video_transports"] = ["direct", "webrtc", "whep", "mjpeg", "snapshot", "fallback"]
            east.flags["stream_push_v1"] = False
            east.flags["diagnostics_v1"] = True
            await box.async_refresh()

            # (10a) Capability filtering: webOS offers compare, omits software and unadvertised push.
            manager = hass.config_entries.options
            init_flow = await manager.async_init(entry.entry_id)
            cam_form = await manager.async_configure(init_flow["flow_id"], {"next_step_id": "camera_test"})
            assert cam_form["step_id"] == "camera_test", cam_form
            offered_routes = _route_values(cam_form)
            assert offered_routes == ["auto", "compare", "stream", "hls", "webrtc", "mjpeg", "snapshot"], offered_routes
            assert "software" not in offered_routes and "push" not in offered_routes
            manager.async_abort(init_flow["flow_id"])

            # Calling software directly on webOS refuses without resolving or sending a card.
            hass.states.async_set("camera.secret_porch_sentinel", "idle")
            with patch.object(camera_test.services.webrtc, "resolve") as mock_resolve:
                before_sw = len(east.seen("POST", "cards"))
                assert await camera_test.run(hass, entry, "camera.secret_porch_sentinel", None, "software") is None
                assert not mock_resolve.called and len(east.seen("POST", "cards")) == before_sw

            # Enabling push adds push while keeping software excluded; missing internal URL hides mjpeg/snapshot.
            east.flags["video_transports"] = ["direct", "webrtc", "whep", "push", "mjpeg", "snapshot", "fallback"]
            await box.async_refresh()
            assert "push" not in webrtc.transports_of([box])
            assert "push" not in camera_test.available_routes(hass, box)
            east.flags["stream_push_v1"] = True
            await box.async_refresh()
            with_push = list(camera_test.available_routes(hass, box))
            assert with_push == ["auto", "compare", "stream", "hls", "webrtc", "push", "mjpeg", "snapshot"], with_push
            with patch.object(
                camera_test.services.webrtc, "_internal_base", side_effect=ServiceValidationError("no internal url")
            ):
                no_url_routes = list(camera_test.available_routes(hass, box))
                assert "hls" not in no_url_routes
                assert "mjpeg" not in no_url_routes and "snapshot" not in no_url_routes, no_url_routes
                assert "push" in no_url_routes and "software" not in no_url_routes

            # Real WebRTC-only HA Camera entity skips unavailable direct stream and software in plan_routes.
            fixture_cam = "camera.herald_fixture_camera"
            assert hass.states.get(fixture_cam) is not None, "herald_test_camera fixture missing"
            planned, skipped_plan = await camera_test.plan_routes(hass, box, fixture_cam)
            skipped_by_key = {row["route"]: row["reason"] for row in skipped_plan}
            assert "software" in skipped_by_key and "software" not in planned, (planned, skipped_plan)
            assert "stream" in skipped_by_key and "stream" not in planned, (planned, skipped_plan)
            assert planned == ["auto", "webrtc", "push", "mjpeg", "snapshot"], planned

            assert "hls" in skipped_by_key
            with patch.object(camera_test, "get_camera_from_entity_id") as get_camera:
                get_camera.return_value.camera_capabilities.frontend_stream_types = {
                    camera_test.StreamType.HLS
                }
                hls_routes, _ = await camera_test.plan_routes(hass, box, fixture_cam)
                assert "hls" in hls_routes and "webrtc" not in hls_routes, hls_routes

            async def stalled_check(*args, **kwargs):
                await asyncio.Event().wait()

            with patch.object(camera_test, "_run_one", side_effect=stalled_check) as run_one:
                camera_test.COMPARE_TOTAL_TIMEOUT = 0.1
                async with asyncio.timeout(2):
                    limited = await camera_test.compare(hass, entry, fixture_cam, None)
                assert limited["truncated"] and run_one.await_count == 1
                assert all(row["status"] == "timeout" for row in limited["routes"])

            # (10b) Sequential webOS comparison: success, fallback degradation, freeze, timeout, redaction,
            #       isolated observations, manual confirmation (unknown != success), rerun, zero mutations.
            camera_test.COMPARE_WAIT_TIMEOUT = 0.15
            camera_test.COMPARE_TOTAL_TIMEOUT = 20.0
            east.diagnostics_attempts = [
                {
                    "seq": 101, "mode": "card", "transport": "webrtc", "engine": "webview",
                    "outcome": "failed_before_frame", "furthest_stage": "track", "failure_reason": "no_picture",
                    "stages_ms": {"start": 0, "track": 900},
                },
                {
                    "seq": 102, "mode": "card", "transport": "mjpeg", "engine": "mjpeg",
                    "outcome": "playing", "fallback_from": "webrtc", "furthest_stage": "first_frame",
                    "stages_ms": {"start": 0, "first_frame": 1450}, "codec": "mjpeg", "width": 640, "height": 360,
                },
                {
                    "seq": 103, "mode": "card", "transport": "webrtc", "engine": "webview",
                    "outcome": "stall", "furthest_stage": "first_frame", "failure_reason": "timeout",
                    "freezes": 2, "stalls": 1, "stages_ms": {"start": 0, "first_frame": 520, "stall": 2100},
                },
                {
                    "seq": 104, "mode": "card", "transport": "push", "engine": "push_image",
                    "outcome": "ended", "furthest_stage": "first_frame",
                    "stages_ms": {"start": 0, "first_frame": 310}, "codec": "jpeg", "width": 854, "height": 480,
                },
            ]

            async def fake_resolve(hass_arg, entity_id, transport="auto", *args, **kwargs):
                if transport == "auto":
                    return {"webrtc": {"camera": entity_id, "ice_servers": []}}
                if transport == "webrtc":
                    return {"webrtc": {"camera": entity_id, "ice_servers": []}}
                if transport == "stream":
                    return {"url": "rtsp://admin:SENTINEL-PW@192.0.2.77/secret_porch"}
                if transport == "push":
                    return {"push": {"camera": entity_id}}
                if transport == "mjpeg":
                    return {"mjpeg": "http://127.0.0.1:8123/api/camera_proxy_stream/secret_porch_sentinel?authSig=SENTINEL-SIG"}
                if transport == "snapshot":
                    return {"snapshot": "http://127.0.0.1:8123/api/camera_proxy/secret_porch_sentinel?authSig=SENTINEL-SIG"}
                raise AssertionError(f"unexpected transport {transport!r}")

            base_cards = len(east.seen("POST", "cards"))
            with patch.object(camera_test.services.webrtc, "resolve", side_effect=fake_resolve):
                flow = await manager.async_init(entry.entry_id)
                fid = flow["flow_id"]
                await manager.async_configure(fid, {"next_step_id": "camera_test"})
                prog = await manager.async_configure(
                    fid, {"camera": "camera.secret_porch_sentinel", "route": "compare"}
                )
                assert prog["type"] == "progress" and prog["progress_action"] == "comparing_camera", prog

                # Route 1: auto (primary fails no_picture, backup plays at 1450 ms -> degraded recovery).
                await until(lambda: len(east.seen("POST", "cards")) == base_cards + 1)
                c1 = east.seen("POST", "cards")[-1]
                assert c1["video"]["muted"] is True and c1["style"]["sound"] == "none"
                assert c1["style"]["audio_focus"] == "none" and c1["style"]["duration"] == camera_test.COMPARE_CARD_DURATION
                assert "fallback" in c1["video"] and "decoder" not in c1["video"]
                hass.bus.async_fire("herald_event", {
                    "entry_id": entry.entry_id, "id": c1["id"], "type": "card.media",
                    "kind": "video", "state": "failed", "failure": "no_picture", "diagnostic_seq": 101,
                })
                hass.bus.async_fire("herald_event", {
                    "entry_id": entry.entry_id, "id": c1["id"], "type": "card.media",
                    "kind": "video", "state": "playing", "ms": 1450, "fallback": "no_picture", "diagnostic_seq": 102,
                })
                hass.bus.async_fire("herald_event", {"entry_id": entry.entry_id, "id": c1["id"], "type": "card.ended"})

                # Route 2: webrtc (starts at 520 ms, then stalls/freezes; late Route 1 event ignored).
                await until(lambda: len(east.seen("POST", "cards")) == base_cards + 2)
                c2 = east.seen("POST", "cards")[-1]
                assert c2["id"] != c1["id"] and c2["video"]["muted"] is True
                hass.bus.async_fire("herald_event", {
                    "entry_id": entry.entry_id, "id": c1["id"], "type": "card.media",
                    "kind": "video", "state": "playing", "ms": 99,
                })
                hass.bus.async_fire("herald_event", {
                    "entry_id": entry.entry_id, "id": c2["id"], "type": "card.media",
                    "kind": "video", "state": "playing", "ms": 520, "diagnostic_seq": 103,
                })
                hass.bus.async_fire("herald_event", {
                    "entry_id": entry.entry_id, "id": c2["id"], "type": "card.media",
                    "kind": "video", "state": "stalled", "after_first_frame": True, "diagnostic_seq": 103,
                })
                hass.bus.async_fire("herald_event", {"entry_id": entry.entry_id, "id": c2["id"], "type": "card.ended"})

                # Route 3: stream (no events -> timeout + DELETE cleanup before Route 4).
                await until(lambda: len(east.seen("POST", "cards")) == base_cards + 3)
                c3 = east.seen("POST", "cards")[-1]
                assert c3["video"]["muted"] is True
                await until(lambda: len(east.seen("DELETE", f"cards/{c3['id']}")) == 1)

                # Route 4: push (clean success at 310 ms).
                await until(lambda: len(east.seen("POST", "cards")) == base_cards + 4)
                c4 = east.seen("POST", "cards")[-1]
                assert c4["video"]["muted"] is True and "push" in c4["video"]
                hass.bus.async_fire("herald_event", {
                    "entry_id": entry.entry_id, "id": c4["id"], "type": "card.media",
                    "kind": "video", "state": "playing", "ms": 310, "diagnostic_seq": 104,
                })
                hass.bus.async_fire("herald_event", {"entry_id": entry.entry_id, "id": c4["id"], "type": "card.ended"})

                # Route 5: mjpeg (fails with hostile raw error text -> must be redacted).
                await until(lambda: len(east.seen("POST", "cards")) == base_cards + 5)
                c5 = east.seen("POST", "cards")[-1]
                assert c5["video"]["muted"] is True and "mjpeg" in c5["video"]
                hass.bus.async_fire("herald_event", {
                    "entry_id": entry.entry_id, "id": c5["id"], "type": "card.media",
                    "kind": "video", "state": "failed", "failure": "SENTINEL-RAW-ERROR",
                })
                hass.bus.async_fire("herald_event", {"entry_id": entry.entry_id, "id": c5["id"], "type": "card.ended"})

                # Route 6: snapshot (clean success at 490 ms).
                await until(lambda: len(east.seen("POST", "cards")) == base_cards + 6)
                c6 = east.seen("POST", "cards")[-1]
                assert c6["video"]["muted"] is True and "snapshot" in c6["video"]
                hass.bus.async_fire("herald_event", {
                    "entry_id": entry.entry_id, "id": c6["id"], "type": "card.media",
                    "kind": "video", "state": "playing", "ms": 490,
                })
                hass.bus.async_fire("herald_event", {"entry_id": entry.entry_id, "id": c6["id"], "type": "card.ended"})
                await hass.async_block_till_done()

            comp = await manager.async_configure(fid)
            assert comp["step_id"] == "camera_compare_result", comp
            ph = comp["description_placeholders"]
            all_text = f"{ph['summary']}\n{ph['confirmation']}\n{ph['suggested']}"
            # Verify redacted summary (zero credentials, entity IDs, URLs, or hostile failure text).
            for secret in (
                "secret_porch_sentinel", "secret_porch", "SENTINEL-PW", "192.0.2.77",
                "SENTINEL-SIG", "SENTINEL-RAW-ERROR",
            ):
                assert secret not in all_text, (secret, all_text)
            assert "Recovered on backup" in ph["summary"] and "1450 ms" in ph["summary"], ph["summary"]
            assert "mjpeg, 640x360" in ph["summary"], ph["summary"]
            assert "520 ms" in ph["summary"] and "froze" in ph["summary"].lower(), ph["summary"]
            assert "Timed out" in ph["summary"], ph["summary"]
            assert "Push stream through Home Assistant" in ph["summary"] and "310 ms" in ph["summary"], ph["summary"]
            assert "Direct stream with software decoding" in ph["summary"] and "not supported on this TV" in ph["summary"], ph["summary"]
            # Default manual checks are Unknown (not confirmed) and NOT conflated with confirmed success.
            assert "Overlay visible · Unknown (not confirmed)" in ph["confirmation"], ph["confirmation"]
            assert "Existing playback · Unknown (not confirmed)" in ph["confirmation"], ph["confirmation"]
            assert "unknown" in ph["suggested"].lower(), ph["suggested"]

            # Manual confirmation: playback interrupted -> suggests decoder-free Push stream.
            c_interrupted = await manager.async_configure(
                fid, {"overlay_visible": "yes", "playback_continued": "no", "next_action": "confirm"}
            )
            assert c_interrupted["step_id"] == "camera_compare_result", c_interrupted
            ph_int = c_interrupted["description_placeholders"]
            assert "Confirmed visible" in ph_int["confirmation"] and "Interrupted or stopped" in ph_int["confirmation"]
            assert "Push stream through Home Assistant" in ph_int["suggested"] and "decoder-free" in ph_int["suggested"], ph_int

            # Manual confirmation: overlay NOT visible -> never claims confirmed success.
            c_invisible = await manager.async_configure(
                fid, {"overlay_visible": "no", "playback_continued": "yes", "next_action": "confirm"}
            )
            ph_inv = c_invisible["description_placeholders"]
            assert "Not visible" in ph_inv["confirmation"], ph_inv
            assert "not visible" in ph_inv["suggested"].lower() or "not seen" in ph_inv["suggested"].lower(), ph_inv

            # Manual confirmation: visible yes, playback unknown -> keeps playback unknown!
            c_partial = await manager.async_configure(
                fid, {"overlay_visible": "yes", "playback_continued": "unknown", "next_action": "confirm"}
            )
            ph_part = c_partial["description_placeholders"]
            assert "Existing playback · Unknown (not confirmed)" in ph_part["confirmation"]
            assert "unknown" in ph_part["suggested"].lower(), ph_part

            # Manual confirmation: both confirmed -> confirmed suggestion.
            c_ok = await manager.async_configure(
                fid, {"overlay_visible": "yes", "playback_continued": "yes", "next_action": "confirm"}
            )
            ph_ok = c_ok["description_placeholders"]
            assert "Confirmed visible" in ph_ok["confirmation"] and "Confirmed uninterrupted" in ph_ok["confirmation"]
            assert "Push stream through Home Assistant" in ph_ok["suggested"] and "confirmed" in ph_ok["suggested"].lower(), ph_ok

            # Manual rerun returns to camera_test without mutating preferences or history.
            rerun_form = await manager.async_configure(
                fid, {"overlay_visible": "yes", "playback_continued": "yes", "next_action": "rerun"}
            )
            assert rerun_form["step_id"] == "camera_test", rerun_form
            manager.async_abort(fid)

            # (10c) Cleanup on interruption mid-comparison: active card dismissed, remaining routes never sent.
            listeners_before = hass.bus.async_listeners().get("herald_event", 0)
            camera_test.COMPARE_WAIT_TIMEOUT = 10.0
            with patch.object(camera_test.services.webrtc, "resolve", side_effect=fake_resolve):
                abort_flow = await manager.async_init(entry.entry_id)
                afid = abort_flow["flow_id"]
                await manager.async_configure(afid, {"next_step_id": "camera_test"})
                before_abort = len(east.seen("POST", "cards"))
                await manager.async_configure(
                    afid, {"camera": "camera.secret_porch_sentinel", "route": "compare"}
                )
                await until(lambda: len(east.seen("POST", "cards")) == before_abort + 1)
                active_card = east.seen("POST", "cards")[-1]
                manager.async_abort(afid)
                await hass.async_block_till_done()
            await until(lambda: len(east.seen("DELETE", f"cards/{active_card['id']}")) == 1)
            assert len(east.seen("POST", "cards")) == before_abort + 1
            assert hass.bus.async_listeners().get("herald_event", 0) == listeners_before

            # (10d) Single webOS test includes manual check, rerun, and preserves camera_result 7 placeholders.
            camera_test.COMPARE_WAIT_TIMEOUT = 0.15
            with patch.object(camera_test.services.webrtc, "resolve", side_effect=fake_resolve):
                s_flow = await manager.async_init(entry.entry_id)
                sfid = s_flow["flow_id"]
                await manager.async_configure(sfid, {"next_step_id": "camera_test"})
                before_s = len(east.seen("POST", "cards"))
                await manager.async_configure(
                    sfid, {"camera": "camera.secret_porch_sentinel", "route": "push"}
                )
                await until(lambda: len(east.seen("POST", "cards")) == before_s + 1)
                sc = east.seen("POST", "cards")[-1]
                assert sc["video"]["muted"] is True and sc["style"]["sound"] == "none"
                hass.bus.async_fire("herald_event", {
                    "entry_id": entry.entry_id, "id": sc["id"], "type": "card.media",
                    "kind": "video", "state": "playing", "ms": 280,
                })
                hass.bus.async_fire("herald_event", {"entry_id": entry.entry_id, "id": sc["id"], "type": "card.ended"})
                await hass.async_block_till_done()
            s_res = await manager.async_configure(sfid)
            assert s_res["step_id"] == "camera_result", s_res
            assert sorted(s_res["description_placeholders"]) == sorted(
                ["outcome", "preparation", "still", "timing", "transport", "backup", "previous"]
            )
            assert "Unknown (not confirmed)" in s_res["description_placeholders"]["outcome"]
            s_done = await manager.async_configure(
                sfid, {"overlay_visible": "yes", "playback_continued": "yes", "next_action": "done"}
            )
            assert s_done["type"] == "menu", s_done
            manager.async_abort(sfid)

            # (10e) Per-route preparation errors are redacted without aborting remaining routes,
            #       and a box replacement/unload mid-comparison discards stale results cleanly.
            async def resolve_with_secret_err(hass_arg, entity_id, transport="auto", *args, **kwargs):
                if transport == "stream":
                    raise ServiceValidationError(
                        "Home Assistant could not read the certificate of 192.0.2.77:322 for camera.secret_porch_sentinel"
                    )
                return await fake_resolve(hass_arg, entity_id, transport, *args, **kwargs)

            camera_test.COMPARE_WAIT_TIMEOUT = 0.05
            with patch.object(camera_test.services.webrtc, "resolve", side_effect=resolve_with_secret_err):
                err_comp = await camera_test.compare(hass, entry, "camera.secret_porch_sentinel", None)
            assert err_comp is not None
            stream_row = next(r for r in err_comp["routes"] if r["route"] == "stream")
            assert stream_row["status"] == "unavailable" and stream_row["reason"] == "TLS certificate check failed"
            err_fmt = camera_test.format_comparison(err_comp)
            assert "192.0.2.77" not in err_fmt["summary"] and "secret_porch_sentinel" not in err_fmt["summary"]

            # Box unloaded/replaced mid-comparison -> stale result discarded (returns None).
            camera_test.COMPARE_WAIT_TIMEOUT = 2.0
            with patch.object(camera_test.services.webrtc, "resolve", side_effect=fake_resolve):
                before_stale = len(east.seen("POST", "cards"))
                stale_task = asyncio.create_task(
                    camera_test.compare(hass, entry, "camera.secret_porch_sentinel", None)
                )
                await until(lambda: len(east.seen("POST", "cards")) == before_stale + 1)
                sc_stale = east.seen("POST", "cards")[-1]
                boxes_map = hass.data[DOMAIN]["boxes"]
                saved_box_ref = boxes_map[box.device_id]
                try:
                    boxes_map[box.device_id] = object()
                    hass.bus.async_fire("herald_event", {
                        "entry_id": entry.entry_id, "id": sc_stale["id"], "type": "card.media",
                        "kind": "video", "state": "playing", "ms": 200,
                    })
                    hass.bus.async_fire("herald_event", {
                        "entry_id": entry.entry_id, "id": sc_stale["id"], "type": "card.ended",
                    })
                    assert await stale_task is None
                finally:
                    boxes_map[box.device_id] = saved_box_ref

            # (10f) Zero preference or history mutations across all webOS camera checks and confirmations.
            assert dict(entry.options) == saved_options, (entry.options, saved_options)
            assert box.last_camera_test == saved_last, (box.last_camera_test, saved_last)
            assert dict(box.camera_cards) == saved_cam_cards
            assert not hass.data[DOMAIN].get("camera_health")
            print("PASS webOS guided camera compatibility checks, sequential compare, cleanup, redaction and manual confirmation")
        finally:
            camera_test.COMPARE_WAIT_TIMEOUT = saved_wait
            camera_test.COMPARE_TOTAL_TIMEOUT = saved_total
            east.diagnostics_attempts = saved_diag_attempts
            if saved_transports is None:
                east.flags.pop("video_transports", None)
            else:
                east.flags["video_transports"] = saved_transports
            if saved_push_flag is None:
                east.flags.pop("stream_push_v1", None)
            else:
                east.flags["stream_push_v1"] = saved_push_flag
            if saved_diag_flag is None:
                east.flags.pop("diagnostics_v1", None)
            else:
                east.flags["diagnostics_v1"] = saved_diag_flag
            await box.async_refresh()

        print("PASS webos_edition: pairing, reload, diagnostics, update refusal, menu omission, media_player gating, zero ADB repairs")

        # 10. webOS-only playback options step (distinct from camera_test), edition gating,
        #     concurrent option preservation, and Free/Pro limit respect.
        west.version = "0.2.0"
        west.flags["edition"] = "webos"
        west.flags["overlay_allowed"] = False
        west.flags["tv_state_v1"] = False
        west.flags["tv_control_v1"] = False
        west.flags["video_transports"] = [
            "direct", "webrtc", "whep", "push", "mjpeg", "snapshot", "fallback",
        ]
        west_entry = await pair(hass, west)
        west_box = west_entry.runtime_data

        # Non-webOS editions never see webos_playback in _tv_settings() and fail closed on direct access.
        saved_east_data = dict(box.data)
        try:
            for non_webos in ("remote_shortcut", "standard", "play", "tizen", None):
                box.data = {**saved_east_data, "edition": non_webos}
                assert "webos_playback" not in opts._tv_settings(), non_webos
                refused_form = await opts.async_step_webos_playback(None)
                assert refused_form["type"] == "form"
                assert refused_form["errors"].get("base") == "webos_only", (non_webos, refused_form)
                refused_submit = await opts.async_step_webos_playback(
                    {"webos_playback": "protect", "webos_adaptive_recovery": True}
                )
                assert refused_submit["type"] == "form"
                assert refused_submit["errors"].get("base") == "webos_only", (non_webos, refused_submit)
        finally:
            box.data = saved_east_data

        # On webOS, options flow saves webos_playback and opt-in adaptive flag while keeping other options.
        hass.config_entries.async_update_entry(
            entry,
            options={**(entry.options or {}), "offline_warnings_enabled": False},
        )
        wp_form = await opts.async_step_webos_playback(None)
        assert wp_form["type"] == "form" and wp_form["errors"] == {}, wp_form
        assert wp_form["description_placeholders"]["adaptive_count"] == "0"
        assert wp_form["data_schema"]({}) == {
            "webos_playback": "auto",
            "webos_adaptive_recovery": False,
            "reset_webos_history": False,
        }
        wp_saved = await opts.async_step_webos_playback(
            {
                "webos_playback": "protect",
                "webos_adaptive_recovery": True,
                "reset_webos_history": False,
            }
        )
        assert wp_saved["type"] == "create_entry", wp_saved
        assert wp_saved["data"]["webos_playback"] == "protect"
        assert wp_saved["data"]["webos_adaptive_recovery"] is True
        assert wp_saved["data"]["offline_warnings_enabled"] is False
        assert "reset_webos_history" not in wp_saved["data"]
        hass.config_entries.async_update_entry(entry, options=wp_saved["data"])
        assert webos_playback.configured_mode(entry) == "protect"
        assert webos_playback.adaptive_enabled(entry) is True
        print("PASS webOS playback options step is distinct, webOS-only, and preserves concurrent options")

        # 11. Playback modes (auto, protect, quality), older receivers, unsupported transports,
        #     explicit deterministic choices, and per-action overrides (even without foreground permission).
        cam_webrtc = "camera.herald_fixture_camera"
        cam_front = "camera.webos_front"
        cam_back = "camera.webos_back"
        hass.states.async_set(cam_front, "idle")
        hass.states.async_set(cam_back, "idle")

        # Ensure zero foreground visibility (tv_state_v1=False, no tv.app) still enforces Protect.
        east.flags["tv_state_v1"] = False
        east.flags["tv_control_v1"] = False
        east.flags["tv"] = {}
        east.flags["video_transports"] = [
            "direct", "webrtc", "whep", "push", "mjpeg", "snapshot", "fallback",
        ]
        await box.async_refresh()

        with patch(
            "homeassistant.components.camera.async_get_stream_source",
            new=AsyncMock(return_value="rtsp://fixture.invalid/front"),
        ):
            # Protect (saved option) with push-capable webOS TV prefers push, never native video.
            res = await action(
                hass,
                "show_card",
                device_id=box.device_id,
                id="check_front_door",
                video={"camera": cam_front},
            )
            assert res[box.device_id]["ok"] is True, res
            posted = east.seen("POST", "cards")[-1]
            assert "webos_playback" not in posted, posted
            assert "push" in posted["video"] and "token" in posted["video"]["push"], posted["video"]
            assert "url" not in posted["video"] and "webrtc" not in posted["video"], posted["video"]

            # Protect rejects explicit incompatible video transports & direct video URLs deterministically.
            for bad_video in (
                {"camera": cam_front, "transport": "stream"},
                {"camera": cam_webrtc, "transport": "webrtc"},
                {"camera": cam_front, "transport": "hls"},
                {"url": "rtsp://fixture.invalid/direct"},
                {"whep": "https://fixture.invalid/whep"},
            ):
                rej = await action(
                    hass,
                    "show_card",
                    device_id=box.device_id,
                    id="wp-protect-rej",
                    video=bad_video,
                )
                assert rej[box.device_id]["ok"] is False, (bad_video, rej)
                assert "Protect current playback" in rej[box.device_id]["error"], rej

            # Protect allows deterministic explicit image transports and direct image URLs.
            for ok_video, expect_key in (
                ({"camera": cam_front, "transport": "mjpeg"}, "mjpeg"),
                ({"camera": cam_front, "transport": "snapshot"}, "snapshot"),
                ({"mjpeg": "http://fixture.invalid/mjpeg"}, "mjpeg"),
                ({"snapshot": "http://fixture.invalid/snap.jpg"}, "snapshot"),
            ):
                ok_res = await action(
                    hass,
                    "show_card",
                    device_id=box.device_id,
                    id="wp-protect-img",
                    video=ok_video,
                )
                assert ok_res[box.device_id]["ok"] is True, (ok_video, ok_res)
                assert expect_key in east.seen("POST", "cards")[-1]["video"]

            # Per-action override webos_playback=quality overrides saved Protect and attaches push backup.
            q_res = await action(
                hass,
                "show_card",
                device_id=box.device_id,
                id="wp-quality-override",
                webos_playback="quality",
                video={"camera": cam_front},
            )
            assert q_res[box.device_id]["ok"] is True, q_res
            q_card = east.seen("POST", "cards")[-1]
            assert "webos_playback" not in q_card, q_card
            assert q_card["video"]["url"] == "rtsp://fixture.invalid/front", q_card["video"]
            assert "push" in q_card["video"]["fallback"], q_card["video"]

            # Older webOS receiver WITHOUT push: Protect prefers signed MJPEG on timed cards,
            # and rejects monitors / uncapped sticky rather than falling back to a native decoder.
            east.flags["video_transports"] = [
                "direct", "webrtc", "whep", "mjpeg", "snapshot", "fallback",
            ]
            await box.async_refresh()
            mjpeg_res = await action(
                hass,
                "show_card",
                device_id=box.device_id,
                id="wp-protect-mjpeg",
                video={"camera": cam_front},
            )
            assert mjpeg_res[box.device_id]["ok"] is True, mjpeg_res
            mjpeg_vid = east.seen("POST", "cards")[-1]["video"]
            assert "/api/camera_proxy_stream/" in mjpeg_vid["mjpeg"] and "authSig=" in mjpeg_vid["mjpeg"]
            assert "url" not in mjpeg_vid and "webrtc" not in mjpeg_vid

            sticky_rej = await action(
                hass,
                "show_card",
                device_id=box.device_id,
                id="wp-protect-sticky",
                style={"duration": 0, "sticky_cap": 0},
                video={"camera": cam_front},
            )
            assert sticky_rej[box.device_id]["ok"] is False, sticky_rej
            mon_rej = await action(
                hass,
                "show_monitor",
                device_id=box.device_id,
                id="wp-protect-mon",
                streams=[cam_front],
            )
            assert mon_rej[box.device_id]["ok"] is False, mon_rej

            # Snapshot-only webOS receiver (no push, no mjpeg): Protect chooses signed snapshot,
            # and quality / add_fallback attaches fallback.snapshot on url and webrtc.
            east.flags["video_transports"] = ["direct", "webrtc", "whep", "snapshot", "fallback"]
            await box.async_refresh()
            snap_res = await action(
                hass,
                "show_card",
                device_id=box.device_id,
                id="wp-protect-snap",
                video={"camera": cam_front},
            )
            assert snap_res[box.device_id]["ok"] is True, snap_res
            snap_vid = east.seen("POST", "cards")[-1]["video"]
            assert "/api/camera_proxy/" in snap_vid["snapshot"] and "authSig=" in snap_vid["snapshot"]

            q_snap = await action(
                hass,
                "show_card",
                device_id=box.device_id,
                id="wp-quality-snap-fb",
                webos_playback="quality",
                video={"camera": cam_front},
            )
            assert q_snap[box.device_id]["ok"] is True, q_snap
            assert "/api/camera_proxy/" in east.seen("POST", "cards")[-1]["video"]["fallback"]["snapshot"]
            snap_fb_webrtc = webrtc.add_fallback(
                hass,
                cam_webrtc,
                {"webrtc": {"camera": cam_webrtc}},
                "auto",
                ("direct", "webrtc", "whep", "snapshot", "fallback"),
                timedelta(seconds=60),
                edition="webos",
            )
            assert "/api/camera_proxy/" in snap_fb_webrtc["fallback"]["snapshot"]
            # Non-webOS editions stay unchanged (no snapshot fallback on WebRTC or URL).
            assert (
                webrtc.add_fallback(
                    hass,
                    cam_webrtc,
                    {"webrtc": {"camera": cam_webrtc}},
                    "auto",
                    ("direct", "webrtc", "whep", "snapshot", "fallback"),
                    timedelta(seconds=60),
                    edition="tizen",
                )
                == {"webrtc": {"camera": cam_webrtc}}
            )

            # Very old webOS receiver advertising only BASE_TRANSPORTS: Protect rejects, never native video.
            east.flags["video_transports"] = ["direct", "webrtc", "whep"]
            await box.async_refresh()
            old_rej = await action(
                hass,
                "show_card",
                device_id=box.device_id,
                id="wp-protect-old",
                video={"camera": cam_front},
            )
            assert old_rej[box.device_id]["ok"] is False, old_rej
            # Quality on old receiver still tries video without unsupported fallback.
            old_q = await action(
                hass,
                "show_card",
                device_id=box.device_id,
                id="wp-quality-old",
                webos_playback="quality",
                video={"camera": cam_front},
            )
            assert old_q[box.device_id]["ok"] is True, old_q
            assert east.seen("POST", "cards")[-1]["video"] == {"url": "rtsp://fixture.invalid/front"}

        # Free webOS TV can use Protect/Quality without Pro, while existing allowances_v1 limits remain enforced.
        east.flags["video_transports"] = [
            "direct", "webrtc", "whep", "push", "mjpeg", "snapshot", "fallback",
        ]
        saved_pro_flags = {
            k: east.flags[k]
            for k in ("pro", "pro_source", "companion_pro", "max_card_buttons", "free_card_buttons")
            if k in east.flags
        }
        east.flags.update(east.policy("current", "free", "android_tv"))
        await box.async_refresh()
        try:
            with patch(
                "homeassistant.components.camera.async_get_stream_source",
                new=AsyncMock(return_value="rtsp://fixture.invalid/front"),
            ):
                free_ok = await action(
                    hass,
                    "show_card",
                    device_id=box.device_id,
                    id="wp-free-ok",
                    webos_playback="protect",
                    video={"camera": cam_front},
                )
                assert free_ok[box.device_id]["ok"] is True, free_ok
                assert "push" in east.seen("POST", "cards")[-1]["video"]
                # Over the Free button limit the card is cut, not refused (free_limits.py). Protect still applies.
                free_cut = await action(
                    hass,
                    "show_card",
                    device_id=box.device_id,
                    id="wp-free-cut",
                    webos_playback="protect",
                    video={"camera": cam_front},
                    buttons=[
                        {"id": f"b{i}", "label": f"Btn {i}", "action": "event"}
                        for i in range(3)
                    ],
                )
                assert free_cut[box.device_id]["ok"] is True, free_cut
                assert free_cut[box.device_id]["trimmed"] == [{"kind": "buttons", "left_out": 1}], free_cut
                sent = east.seen("POST", "cards")[-1]
                assert [button["id"] for button in sent["buttons"]] == ["b0", "b1"] and "push" in sent["video"], sent
        finally:
            east.flags.pop("allowances_v1", None)
            east.flags.update(saved_pro_flags)
            await box.async_refresh()

        # A TV that lists video_decoders can decode H.264 itself, away from its own video player.
        # Protect then sends live video with decoder software where that can work, else images as before.
        saved_decoder_flags = {k: east.flags[k] for k in ("video_decoders", "soft_h264") if k in east.flags}
        no_time_limit = {"duration": 0, "sticky_cap": 0}

        async def decoders(soft):
            east.flags["video_decoders"] = ["hardware", "software"]
            east.flags.pop("soft_h264", None)
            if soft is not None:
                east.flags["soft_h264"] = soft
            await box.async_refresh()

        async def show(card_id, video, **extra):
            reply = await action(hass, "show_card", device_id=box.device_id, id=card_id, video=video, **extra)
            assert reply[box.device_id]["ok"] is True, (card_id, reply)
            return east.seen("POST", "cards")[-1]["video"]

        async def refused(card_id, video, **extra):
            posted_before = len(east.seen("POST", "cards"))
            reply = await action(hass, "show_card", device_id=box.device_id, id=card_id, video=video, **extra)
            assert reply[box.device_id]["ok"] is False, (card_id, reply)
            assert len(east.seen("POST", "cards")) == posted_before, card_id
            return reply[box.device_id]["error"]

        def images_only(video):
            return "push" in video and not {"url", "webrtc", "whep", "decoder"} & set(video)

        stream_source = AsyncMock(return_value="rtsp://fixture.invalid/front")
        fixture_camera = type(webrtc.get_camera_from_entity_id(hass, cam_webrtc))
        try:
            with patch("homeassistant.components.camera.async_get_stream_source", new=stream_source):
                # R14 A TV app without video_decoders has one player only: naming it changes nothing.
                old = {"mjpeg": "http://fixture.invalid/mjpeg", "decoder": "hardware"}
                assert await show("wp-old-typed", dict(old)) == old
                kept = await show("wp-old-camera", {"camera": cam_front, "decoder": "hardware"})
                assert "push" in kept and "url" not in kept, kept
                error = await refused("wp-old-video", {"url": "rtsp://fixture.invalid/direct", "decoder": "hardware"})
                assert webos_playback.PROTECT_VIDEO_REJECTED in error, error

                await decoders(True)
                # (a) An RTSP camera, on its own and with a card that has no time limit and so no backup.
                sw = await show("wp-soft-rtsp", {"camera": cam_front})
                assert sw["url"] == "rtsp://fixture.invalid/front" and sw["decoder"] == "software", sw
                sw = await show("wp-soft-sticky", {"camera": cam_front}, style=no_time_limit)
                assert sw == {"url": "rtsp://fixture.invalid/front", "decoder": "software"}, sw
                sw = await show("wp-soft-stream", {"camera": cam_front, "transport": "stream"})
                assert sw == {"url": "rtsp://fixture.invalid/front", "decoder": "software"}, sw
                # (f) and (j) What Protect still refuses.
                for bad in (
                    {"camera": cam_front, "decoder": "hardware"},
                    {"url": "rtsp://fixture.invalid/direct", "decoder": "hardware"},
                    {"whep": "https://fixture.invalid/whep", "decoder": "hardware"},
                ):
                    error = await refused("wp-soft-hardware", bad)
                    assert webos_playback.PROTECT_HARDWARE_REJECTED in error, (bad, error)
                for bad in (
                    {"camera": cam_front, "transport": "hls"},
                    {"url": "https://fixture.invalid/live.m3u8"},
                    {"url": "https://fixture.invalid/clip.mp4"},
                ):
                    error = await refused("wp-soft-refused", bad)
                    assert webos_playback.PROTECT_VIDEO_REJECTED in error, (bad, error)
                # (h) Direct sources: the TV must have shown that it can decode H.264.
                direct = (
                    {"whep": "https://fixture.invalid/whep"},
                    {"url": "rtsp://fixture.invalid/direct"},
                )
                for source in direct:
                    assert await show("wp-soft-direct", dict(source)) == {**source, "decoder": "software"}
                await decoders(None)
                for source in direct:
                    error = await refused("wp-soft-direct-unknown", dict(source))
                    assert webos_playback.PROTECT_VIDEO_REJECTED in error, (source, error)
                error = await refused("wp-soft-stream-unknown", {"camera": cam_front, "transport": "stream"})
                assert webos_playback.PROTECT_VIDEO_REJECTED in error, error
                # (c) Before the TV's first try, only a card with a backup may try.
                sw = await show("wp-soft-first", {"camera": cam_front})
                assert sw["url"] == "rtsp://fixture.invalid/front" and sw["decoder"] == "software", sw
                assert "push" in sw["fallback"], sw
                # (d) No time limit, no backup: images. (e) A TV that cannot decode H.264: images.
                assert images_only(await show("wp-soft-first-sticky", {"camera": cam_front}, style=no_time_limit))
                await decoders(False)
                assert images_only(await show("wp-soft-cannot", {"camera": cam_front}))
                error = await refused("wp-soft-cannot-stream", {"camera": cam_front, "transport": "stream"})
                assert webos_playback.PROTECT_VIDEO_REJECTED in error, error
                # A camera whose stream address cannot be read still shows its images.
                await decoders(True)
                stream_source.side_effect = RuntimeError("camera offline")
                assert images_only(await show("wp-soft-no-source", {"camera": cam_front}))
                stream_source.side_effect = None

                # (i) Quality names the TV's own player, unless the caller chose a decoder.
                quality = {"webos_playback": "quality"}
                hw = await show("wp-hard-rtsp", {"camera": cam_front}, **quality)
                assert hw["url"] == "rtsp://fixture.invalid/front" and hw["decoder"] == "hardware", hw
                for source in direct:
                    assert await show("wp-hard-direct", dict(source), **quality) == {**source, "decoder": "hardware"}
                hw = await show("wp-hard-chosen", {"camera": cam_front, "decoder": "auto"}, **quality)
                assert hw["decoder"] == "auto", hw
                assert "decoder" not in await show("wp-hard-image", {"mjpeg": "http://fixture.invalid/mjpeg"}, **quality)
                # Automatic leaves the choice to the TV.
                assert "decoder" not in await show("wp-auto", {"camera": cam_front}, webos_playback="auto")

                stream_source.return_value = None
                # (b) A camera with WebRTC only.
                sw = await show("wp-soft-webrtc", {"camera": cam_webrtc})
                assert "token" in sw["webrtc"] and sw["decoder"] == "software", sw
                # (k) A WebRTC source that is not used leaves nothing registered for this TV.
                sessions = set(box.webrtc)
                await decoders(None)
                assert images_only(await show("wp-soft-webrtc-sticky", {"camera": cam_webrtc}, style=no_time_limit))
                await decoders(False)
                assert images_only(await show("wp-soft-webrtc-cannot", {"camera": cam_webrtc}))
                assert set(box.webrtc) <= sessions, (sessions, set(box.webrtc))
                # (g) A camera with Home Assistant HLS only: images, and no HLS stream is started for it.
                await decoders(True)
                with (
                    patch(
                        "homeassistant.components.camera.async_request_stream",
                        new=AsyncMock(return_value="/api/hls/fixture/master_playlist.m3u8"),
                    ) as request_stream,
                    patch.object(
                        fixture_camera,
                        "camera_capabilities",
                        new=SimpleNamespace(frontend_stream_types={camera_test.StreamType.HLS}),
                    ),
                ):
                    assert images_only(await show("wp-soft-hls", {"camera": cam_webrtc}))
                    request_stream.assert_not_awaited()
        finally:
            for key in ("video_decoders", "soft_h264"):
                east.flags.pop(key, None)
            east.flags.update(saved_decoder_flags)
            await box.async_refresh()
        print("PASS webOS auto/protect/quality modes, capability cascade, older receivers and Free/Pro limits")

        # 12. Opt-in adaptive recovery: disabled by default, excludes test events & ambiguous outcomes,
        #     per-box & per-camera isolation, cooldown probe, expiry, reset, boundedness, and clean diagnostics.
        now_box = [1000.0]

        def fake_clock():
            return now_box[0]

        box.webos_playback = webos_playback.PlaybackHistory(clock=fake_clock)
        west_box.webos_playback = webos_playback.PlaybackHistory(clock=fake_clock)

        # Confirm camera_test.run is NOT blocked by saved webos_playback=protect and never touches history.
        hass.config_entries.async_update_entry(
            entry,
            options={
                **(entry.options or {}),
                "webos_playback": "protect",
                "webos_adaptive_recovery": True,
            },
        )
        with patch(
            "homeassistant.components.camera.async_get_stream_source",
            new=AsyncMock(return_value="rtsp://fixture.invalid/front"),
        ):
            seen_count = len(east.seen("POST", "cards"))

            async def drive_test(seen_count):
                await until(lambda: len(east.seen("POST", "cards")) > seen_count)
                cid = east.seen("POST", "cards")[seen_count]["id"]
                assert cid.startswith("check_")
                east.emit("card.media", id=cid, kind="video", state="failed", failure="timeout")
                east.emit("card.media", id=cid, kind="video", state="playing", fallback="timeout")
                east.emit("card.ended", id=cid, reason="expired")

            test_task = hass.async_create_task(
                camera_test.run(hass, entry, cam_front, None, route="auto")
            )
            await drive_test(seen_count)
            test_result = await test_task
            assert test_result is not None and test_result["backup"] == "Backup stream attempted", test_result
            test_card = [c for c in east.seen("POST", "cards") if c.get("id", "").startswith("check_")][-1]
            assert test_card["video"]["url"] == "rtsp://fixture.invalid/front", test_card["video"]
            assert "decoder" not in test_card["video"], test_card["video"]
            # R14 Automatic is measured as a card in Automatic plays it, a named route on LG's own player.
            east.flags["video_decoders"] = ["hardware", "software"]
            await box.async_refresh()
            for route, decoder in (("auto", "auto"), ("stream", "hardware")):
                seen_count = len(east.seen("POST", "cards"))
                test_task = hass.async_create_task(camera_test.run(hass, entry, cam_front, None, route=route))
                await drive_test(seen_count)
                await test_task
                assert east.seen("POST", "cards")[seen_count]["video"]["decoder"] == decoder, route
            east.flags.pop("video_decoders")
            await box.async_refresh()
            assert box.webos_playback.summary()["tracked_cameras"] == 0
            assert test_card["id"] not in box.camera_cards

        # Adaptive recovery OFF by default: repeated failures with confirmed backup do NOT switch Automatic.
        hass.config_entries.async_update_entry(
            entry,
            options={
                **(entry.options or {}),
                "webos_playback": "auto",
                "webos_adaptive_recovery": False,
            },
        )
        async def wait_ended(cid):
            await until(
                lambda: box.data.get("last_card", {}).get("id") == cid
                and box.data.get("last_card", {}).get("type") == "card.ended"
            )

        with patch(
            "homeassistant.components.camera.async_get_stream_source",
            new=AsyncMock(return_value="rtsp://fixture.invalid/front"),
        ):
            for idx in range(herald_const.WEBOS_ADAPTIVE_FAILURES + 1):
                cid = f"wp-optout-{idx}"
                r = await action(
                    hass, "show_card", device_id=box.device_id, id=cid, video={"camera": cam_front}
                )
                assert r[box.device_id]["ok"] is True
                assert east.seen("POST", "cards")[-1]["video"]["url"] == "rtsp://fixture.invalid/front"
                east.emit("card.media", id=cid, kind="video", state="failed", failure="timeout")
                east.emit("card.media", id=cid, kind="video", state="playing", fallback="timeout")
                east.emit("card.ended", id=cid, reason="expired")
                await wait_ended(cid)
            assert box.webos_playback.summary()["tracked_cameras"] == 0

            # Now opt IN to adaptive recovery on both webOS boxes (Automatic mode).
            hass.config_entries.async_update_entry(
                entry,
                options={**(entry.options or {}), "webos_playback": "auto", "webos_adaptive_recovery": True},
            )
            hass.config_entries.async_update_entry(
                west_entry,
                options={**(west_entry.options or {}), "webos_playback": "auto", "webos_adaptive_recovery": True},
            )

            # Ambiguous outcomes must NEVER trigger adaptive mode:
            # (a) Uncorrelated card ID, image preview event, failed primary without backup,
            #     and failed primary where backup ALSO fails.
            east.emit("card.media", id="uncorrelated-card", kind="video", state="playing", fallback="timeout")
            r_nobk = await action(
                hass, "show_card", device_id=box.device_id, id="wp-ambig-1", video={"camera": cam_front}
            )
            assert r_nobk[box.device_id]["ok"] is True
            east.emit("card.media", id="wp-ambig-1", kind="image", state="shown", ms=50)
            east.emit("card.media", id="wp-ambig-1", kind="video", state="failed", failure="timeout")
            east.emit("card.ended", id="wp-ambig-1", reason="expired")
            await wait_ended("wp-ambig-1")

            r_badbk = await action(
                hass, "show_card", device_id=box.device_id, id="wp-ambig-2", video={"camera": cam_front}
            )
            assert r_badbk[box.device_id]["ok"] is True
            east.emit("card.media", id="wp-ambig-2", kind="video", state="failed", failure="timeout")
            east.emit("card.media", id="wp-ambig-2", kind="video", state="playing", fallback="timeout")
            east.emit("card.media", id="wp-ambig-2", kind="video", state="failed", fallback="timeout", after_first_frame=True)
            east.emit("card.ended", id="wp-ambig-2", reason="expired")
            await wait_ended("wp-ambig-2")
            assert box.webos_playback.active_count() == 0
            assert box.webos_playback.summary()["tracked_cameras"] == 0

            # Single correlated failure (even with duplicate backup playing events on same card) is NOT enough.
            r1 = await action(
                hass, "show_card", device_id=box.device_id, id="wp-fail-1", video={"camera": cam_front}
            )
            assert r1[box.device_id]["ok"] is True
            assert east.seen("POST", "cards")[-1]["video"]["url"] == "rtsp://fixture.invalid/front"
            assert "push" in east.seen("POST", "cards")[-1]["video"]["fallback"]
            east.emit("card.media", id="wp-fail-1", kind="video", state="failed", failure="timeout")
            east.emit("card.media", id="wp-fail-1", kind="video", state="playing", fallback="timeout")
            east.emit("card.media", id="wp-fail-1", kind="video", state="playing", fallback="timeout")
            east.emit("card.ended", id="wp-fail-1", reason="expired")
            await wait_ended("wp-fail-1")
            assert box.webos_playback.active_count() == 0

            # Second correlated attempt (post-first-frame freeze -> confirmed good backup) triggers adaptive!
            r2 = await action(
                hass, "show_card", device_id=box.device_id, id="wp-fail-2", video={"camera": cam_front}
            )
            assert r2[box.device_id]["ok"] is True
            assert east.seen("POST", "cards")[-1]["video"]["url"] == "rtsp://fixture.invalid/front"
            east.emit("card.media", id="wp-fail-2", kind="video", state="playing", ms=400)
            east.emit("card.media", id="wp-fail-2", kind="video", state="failed", failure="timeout", after_first_frame=True)
            east.emit("card.media", id="wp-fail-2", kind="video", state="playing", fallback="timeout", ms=1200)
            east.emit("card.ended", id="wp-fail-2", reason="expired")
            await wait_ended("wp-fail-2")
            assert box.webos_playback.active_count() == 1

            # Next Automatic alert for camera.webos_front on east switches to image route (push).
            r3 = await action(
                hass, "show_card", device_id=box.device_id, id="wp-adapt-hit", video={"camera": cam_front}
            )
            assert r3[box.device_id]["ok"] is True
            adapt_vid = east.seen("POST", "cards")[-1]["video"]
            assert "push" in adapt_vid and "url" not in adapt_vid, adapt_vid

            # Isolation: other camera on east AND same camera on west stay on primary video!
            r_other_cam = await action(
                hass, "show_card", device_id=box.device_id, id="wp-iso-cam", video={"camera": cam_back}
            )
            assert r_other_cam[box.device_id]["ok"] is True
            assert east.seen("POST", "cards")[-1]["video"]["url"] == "rtsp://fixture.invalid/front"

            r_other_box = await action(
                hass, "show_card", device_id=west_box.device_id, id="wp-iso-box", video={"camera": cam_front}
            )
            assert r_other_box[west_box.device_id]["ok"] is True
            assert west.seen("POST", "cards")[-1]["video"]["url"] == "rtsp://fixture.invalid/front"
            assert west_box.webos_playback.active_count() == 0

            # Quality override and explicit transport still bypass adaptive image route deterministically.
            r_qual = await action(
                hass,
                "show_card",
                device_id=box.device_id,
                id="wp-adapt-qual",
                webos_playback="quality",
                video={"camera": cam_front},
            )
            assert r_qual[box.device_id]["ok"] is True
            assert east.seen("POST", "cards")[-1]["video"]["url"] == "rtsp://fixture.invalid/front"
            assert "push" in east.seen("POST", "cards")[-1]["video"]["fallback"]

            r_exp = await action(
                hass,
                "show_card",
                device_id=box.device_id,
                id="wp-adapt-explicit",
                video={"camera": cam_front, "transport": "stream"},
            )
            assert r_exp[box.device_id]["ok"] is True
            assert east.seen("POST", "cards")[-1]["video"] == {"url": "rtsp://fixture.invalid/front"}

            # Diagnostics privacy & options count display: no signed URLs or camera identifiers leak.
            diag_report = await diagnostics.async_get_config_entry_diagnostics(hass, entry)
            diag_dump = json.dumps(diag_report)
            assert "authSig" not in diag_dump and cam_front not in diag_dump, diag_dump
            wp_form_active = await opts.async_step_webos_playback(None)
            assert wp_form_active["description_placeholders"]["adaptive_count"] == "1"
            assert cam_front not in json.dumps(wp_form_active["description_placeholders"])

            # Cooldown probe: advance clock past WEBOS_ADAPTIVE_PROBE_COOLDOWN (< TTL).
            now_box[0] += herald_const.WEBOS_ADAPTIVE_PROBE_COOLDOWN + 1
            r_probe1 = await action(
                hass, "show_card", device_id=box.device_id, id="wp-probe-fail", video={"camera": cam_front}
            )
            assert r_probe1[box.device_id]["ok"] is True
            assert east.seen("POST", "cards")[-1]["video"]["url"] == "rtsp://fixture.invalid/front"
            assert "push" in east.seen("POST", "cards")[-1]["video"]["fallback"]
            # Probe fails primary and backup plays cleanly -> stays in adaptive mode for another cooldown.
            east.emit("card.media", id="wp-probe-fail", kind="video", state="failed", failure="timeout")
            east.emit("card.media", id="wp-probe-fail", kind="video", state="playing", fallback="timeout")
            east.emit("card.ended", id="wp-probe-fail", reason="expired")
            await wait_ended("wp-probe-fail")
            assert box.webos_playback.active_count() == 1
            r_after_probe = await action(
                hass, "show_card", device_id=box.device_id, id="wp-post-probe", video={"camera": cam_front}
            )
            assert r_after_probe[box.device_id]["ok"] is True
            assert "push" in east.seen("POST", "cards")[-1]["video"]

            # Next cooldown probe succeeds cleanly on primary -> clears adaptive state!
            now_box[0] += herald_const.WEBOS_ADAPTIVE_PROBE_COOLDOWN + 1
            r_probe2 = await action(
                hass, "show_card", device_id=box.device_id, id="wp-probe-ok", video={"camera": cam_front}
            )
            assert r_probe2[box.device_id]["ok"] is True
            assert east.seen("POST", "cards")[-1]["video"]["url"] == "rtsp://fixture.invalid/front"
            east.emit("card.media", id="wp-probe-ok", kind="video", state="playing", ms=300)
            east.emit("card.ended", id="wp-probe-ok", reason="expired")
            await wait_ended("wp-probe-ok")
            assert box.webos_playback.active_count() == 0
            r_restored = await action(
                hass, "show_card", device_id=box.device_id, id="wp-restored", video={"camera": cam_front}
            )
            assert r_restored[box.device_id]["ok"] is True
            assert east.seen("POST", "cards")[-1]["video"]["url"] == "rtsp://fixture.invalid/front"

            # Re-trigger adaptive mode, then verify automatic expiry after WEBOS_ADAPTIVE_TTL.
            for idx in range(herald_const.WEBOS_ADAPTIVE_FAILURES):
                cid = f"wp-exp-{idx}"
                await action(hass, "show_card", device_id=box.device_id, id=cid, video={"camera": cam_front})
                east.emit("card.media", id=cid, kind="video", state="failed", failure="decode")
                east.emit("card.media", id=cid, kind="video", state="playing", fallback="decode")
                east.emit("card.ended", id=cid, reason="expired")
                await wait_ended(cid)
            assert box.webos_playback.active_count() == 1
            now_box[0] += herald_const.WEBOS_ADAPTIVE_TTL + 1
            assert box.webos_playback.active_count() == 0
            r_expired = await action(
                hass, "show_card", device_id=box.device_id, id="wp-after-expiry", video={"camera": cam_front}
            )
            assert r_expired[box.device_id]["ok"] is True
            assert east.seen("POST", "cards")[-1]["video"]["url"] == "rtsp://fixture.invalid/front"

            # Re-trigger adaptive mode, then verify manual reset through the options step.
            for idx in range(herald_const.WEBOS_ADAPTIVE_FAILURES):
                cid = f"wp-rst-{idx}"
                await action(hass, "show_card", device_id=box.device_id, id=cid, video={"camera": cam_front})
                east.emit("card.media", id=cid, kind="video", state="failed", failure="decode")
                east.emit("card.media", id=cid, kind="video", state="playing", fallback="decode")
                east.emit("card.ended", id=cid, reason="expired")
                await wait_ended(cid)
            assert box.webos_playback.active_count() == 1
            rst_done = await opts.async_step_webos_playback(
                {
                    "webos_playback": "auto",
                    "webos_adaptive_recovery": True,
                    "reset_webos_history": True,
                }
            )
            assert rst_done["type"] == "create_entry"
            assert box.webos_playback.active_count() == 0
            r_after_reset = await action(
                hass, "show_card", device_id=box.device_id, id="wp-after-reset", video={"camera": cam_front}
            )
            assert r_after_reset[box.device_id]["ok"] is True
            assert east.seen("POST", "cards")[-1]["video"]["url"] == "rtsp://fixture.invalid/front"

        # Bounded memory caps on cameras and in-flight attempts, plus stale-seq and stream-mismatch guards.
        bounded = webos_playback.PlaybackHistory(clock=fake_clock)
        for i in range(herald_const.WEBOS_ATTEMPTS_MAX + 15):
            bounded.remember_attempt(
                f"att-{i}",
                f"camera.cam_{i}",
                stream="run-1",
                event_seq_floor=10,
                primary_kind="direct",
                has_image_backup=True,
            )
            bounded.on_card_media(
                {"id": f"att-{i}", "kind": "video", "state": "playing", "fallback": "timeout", "seq": 11},
                stream="run-1",
            )
        summary_b = bounded.summary()
        assert summary_b["pending_attempts"] == herald_const.WEBOS_ATTEMPTS_MAX, summary_b
        assert summary_b["tracked_cameras"] == herald_const.WEBOS_HISTORY_MAX_CAMERAS, summary_b
        # Stale seq <= floor and wrong stream are ignored.
        bounded.remember_attempt(
            "guard-card",
            "camera.guard",
            stream="run-2",
            event_seq_floor=50,
            primary_kind="direct",
            has_image_backup=True,
        )
        bounded.on_card_media(
            {"id": "guard-card", "kind": "video", "state": "playing", "fallback": "timeout", "seq": 50},
            stream="run-2",
        )
        bounded.on_card_media(
            {"id": "guard-card", "kind": "video", "state": "playing", "fallback": "timeout", "seq": 51},
            stream="run-1",
        )
        assert "camera.guard" not in bounded._cameras

        # Overlapping attempts on one camera: independent rollback, opposite orders, newer primary
        # success, reset/expiry/eviction, duplicates/late events, overlapping probes, and bounds.
        def _new_hist(start=1000.0):
            clk = [start]
            h = webos_playback.PlaybackHistory(clock=lambda: clk[0])
            return clk, h

        def _reg(h, cid, cam="camera.overlap", *, seq=0, is_probe=False, adaptive_image=False, stream="s1"):
            h.remember_attempt(
                cid,
                cam,
                stream=stream,
                event_seq_floor=seq,
                primary_kind=None if adaptive_image else "direct",
                has_image_backup=not adaptive_image,
                is_probe=is_probe,
                adaptive_image=adaptive_image,
            )

        # (1) Review regression: A and B recover, late A failure preserves B; C leaves B+C -> adaptive_image.
        _, h = _new_hist()
        _reg(h, "A", seq=1)
        _reg(h, "B", seq=2)
        h.on_card_media({"id": "A", "kind": "video", "state": "playing", "fallback": "timeout", "seq": 3}, stream="s1")
        h.on_card_media({"id": "B", "kind": "video", "state": "playing", "fallback": "timeout", "seq": 4}, stream="s1")
        assert h.plan("camera.overlap") == "adaptive_image"
        h.on_card_media({"id": "A", "kind": "video", "state": "failed", "fallback": "timeout", "seq": 5}, stream="s1")
        assert h.plan("camera.overlap") == "primary" and h.summary()["tracked_cameras"] == 1
        _reg(h, "C", seq=6)
        h.on_card_media({"id": "C", "kind": "video", "state": "playing", "fallback": "timeout", "seq": 7}, stream="s1")
        assert h.plan("camera.overlap") == "adaptive_image" and h.active_count() == 1

        # (2) Both A and B recover then both fail before C recovers: C alone must not turn adaptive on.
        _, h = _new_hist()
        _reg(h, "A", seq=1)
        _reg(h, "B", seq=2)
        h.on_card_media({"id": "A", "kind": "video", "state": "playing", "fallback": "timeout", "seq": 3}, stream="s1")
        h.on_card_media({"id": "B", "kind": "video", "state": "playing", "fallback": "timeout", "seq": 4}, stream="s1")
        h.on_card_media({"id": "A", "kind": "video", "state": "failed", "fallback": "timeout", "seq": 5}, stream="s1")
        h.on_card_media({"id": "B", "kind": "video", "state": "failed", "fallback": "timeout", "seq": 6}, stream="s1")
        assert h.plan("camera.overlap") == "primary" and h.summary()["tracked_cameras"] == 0
        _reg(h, "C", seq=7)
        h.on_card_media({"id": "C", "kind": "video", "state": "playing", "fallback": "timeout", "seq": 8}, stream="s1")
        assert h.plan("camera.overlap") == "primary" and h.active_count() == 0
        _reg(h, "D", seq=9)
        h.on_card_media({"id": "D", "kind": "video", "state": "playing", "fallback": "timeout", "seq": 10}, stream="s1")
        assert h.plan("camera.overlap") == "adaptive_image"

        # (3) Opposite orders: B fails instead of A; B recovers before A; retired B survives A failure.
        for fail_target, recover_order in (("B", ("A", "B")), ("A", ("B", "A")), ("B", ("B", "A"))):
            _, h = _new_hist()
            _reg(h, "A", seq=1)
            _reg(h, "B", seq=2)
            seq_n = 3
            for cid in recover_order:
                h.on_card_media({"id": cid, "kind": "video", "state": "playing", "fallback": "timeout", "seq": seq_n}, stream="s1")
                seq_n += 1
            survivor = "A" if fail_target == "B" else "B"
            h.on_card_terminal({"type": "card.ended", "id": survivor, "seq": seq_n}, stream="s1")
            seq_n += 1
            h.on_card_media({"id": fail_target, "kind": "video", "state": "failed", "fallback": "timeout", "seq": seq_n}, stream="s1")
            assert h.plan("camera.overlap") == "primary" and h.summary()["tracked_cameras"] == 1
            _reg(h, "C", seq=seq_n + 1)
            h.on_card_media({"id": "C", "kind": "video", "state": "playing", "fallback": "timeout", "seq": seq_n + 2}, stream="s1")
            assert h.plan("camera.overlap") == "adaptive_image"

        # Three overlapping recoveries (A+B+C) then late A failure keeps B+C active immediately.
        _, h = _new_hist()
        for idx, cid in enumerate(("A", "B", "C"), start=1):
            _reg(h, cid, seq=idx)
            h.on_card_media({"id": cid, "kind": "video", "state": "playing", "fallback": "timeout", "seq": idx + 10}, stream="s1")
        h.on_card_media({"id": "A", "kind": "video", "state": "failed", "fallback": "timeout", "seq": 20}, stream="s1")
        assert h.plan("camera.overlap") == "adaptive_image"

        # (4) Newer primary success clears prior failures and blocks older late events / stale revivals.
        _, h = _new_hist()
        _reg(h, "A", seq=1)
        _reg(h, "B", seq=2)
        h.on_card_media({"id": "A", "kind": "video", "state": "playing", "fallback": "timeout", "seq": 3}, stream="s1")
        h.on_card_media({"id": "B", "kind": "video", "state": "playing", "fallback": "timeout", "seq": 4}, stream="s1")
        assert h.plan("camera.overlap") == "adaptive_image"
        _reg(h, "P", seq=5)
        h.on_card_media({"id": "P", "kind": "video", "state": "playing", "seq": 6}, stream="s1")
        assert h.plan("camera.overlap") == "primary" and h.summary()["tracked_cameras"] == 0
        # Late A failure must not revive B; settled P permanently clears B too.
        h.on_card_media({"id": "A", "kind": "video", "state": "failed", "fallback": "timeout", "seq": 7}, stream="s1")
        assert h.plan("camera.overlap") == "primary" and h.summary()["tracked_cameras"] == 0
        h.on_card_terminal({"type": "card.ended", "id": "P", "seq": 8}, stream="s1")
        h.on_card_media({"id": "B", "kind": "video", "state": "failed", "fallback": "timeout", "seq": 9}, stream="s1")
        assert h.plan("camera.overlap") == "primary" and h.summary()["tracked_cameras"] == 0

        # Overlapping primary successes P1 then P2: P1 freezing must not revive prior adaptive state.
        _, h = _new_hist()
        for idx, cid in enumerate(("R1", "R2"), start=1):
            _reg(h, cid, seq=idx)
            h.on_card_media({"id": cid, "kind": "video", "state": "playing", "fallback": "timeout", "seq": idx + 10}, stream="s1")
            h.on_card_terminal({"type": "card.ended", "id": cid, "seq": idx + 20}, stream="s1")
        assert h.plan("camera.overlap") == "adaptive_image"
        _reg(h, "P1", seq=30)
        _reg(h, "P2", seq=31)
        h.on_card_media({"id": "P1", "kind": "video", "state": "playing", "seq": 32}, stream="s1")
        h.on_card_media({"id": "P2", "kind": "video", "state": "playing", "seq": 33}, stream="s1")
        h.on_card_media({"id": "P1", "kind": "video", "state": "failed", "seq": 34}, stream="s1")
        assert h.plan("camera.overlap") == "primary" and h.active_count() == 0
        # Older P1 late fallback after newer P2 primary success must stay masked.
        h.on_card_media({"id": "P1", "kind": "video", "state": "playing", "fallback": "timeout", "seq": 35}, stream="s1")
        assert h.plan("camera.overlap") == "primary" and h.active_count() == 0
        h.on_card_terminal({"type": "card.ended", "id": "P2", "seq": 36}, stream="s1")
        assert h.summary()["tracked_cameras"] == 0 and "camera.overlap" not in h._cameras

        # Older attempt created before newer primary success: late fallback after newer primary ends is ignored.
        _, h = _new_hist()
        _reg(h, "OLD", seq=1)
        _reg(h, "NEW", seq=2)
        h.on_card_media({"id": "NEW", "kind": "video", "state": "playing", "seq": 3}, stream="s1")
        h.on_card_terminal({"type": "card.ended", "id": "NEW", "seq": 4}, stream="s1")
        h.on_card_media({"id": "OLD", "kind": "video", "state": "playing", "fallback": "timeout", "seq": 5}, stream="s1")
        assert h.summary()["tracked_cameras"] == 0 and "camera.overlap" not in h._cameras

        # Tentative primary_ok retracted by post-first-frame freeze preserves both prior R1 and newer B.
        _, h = _new_hist()
        _reg(h, "R1", seq=1)
        h.on_card_media({"id": "R1", "kind": "video", "state": "playing", "fallback": "timeout", "seq": 2}, stream="s1")
        h.on_card_terminal({"type": "card.ended", "id": "R1", "seq": 3}, stream="s1")
        _reg(h, "P1", seq=4)
        h.on_card_media({"id": "P1", "kind": "video", "state": "playing", "seq": 5}, stream="s1")
        _reg(h, "B", seq=6)
        h.on_card_media({"id": "B", "kind": "video", "state": "playing", "fallback": "timeout", "seq": 7}, stream="s1")
        assert h.plan("camera.overlap") == "primary"
        h.on_card_media({"id": "P1", "kind": "video", "state": "failed", "seq": 8}, stream="s1")
        assert h.plan("camera.overlap") == "adaptive_image"

        # (5) Reset, expiry, and camera LRU eviction never revive stale state or corrupt newer entries.
        clk, h = _new_hist(1000.0)
        _reg(h, "R1", seq=1)
        h.on_card_media({"id": "R1", "kind": "video", "state": "playing", "fallback": "timeout", "seq": 2}, stream="s1")
        h.on_card_terminal({"type": "card.ended", "id": "R1", "seq": 3}, stream="s1")
        clk[0] = 1000.0 + herald_const.WEBOS_ADAPTIVE_TTL - 50.0
        _reg(h, "A", seq=4)
        h.on_card_media({"id": "A", "kind": "video", "state": "playing", "fallback": "timeout", "seq": 5}, stream="s1")
        assert h.plan("camera.overlap") == "adaptive_image"
        clk[0] = 1000.0 + herald_const.WEBOS_ADAPTIVE_TTL + 10.0
        # Late A failure after R1's own TTL elapsed must not revive expired R1.
        h.on_card_media({"id": "A", "kind": "video", "state": "failed", "fallback": "timeout", "seq": 6}, stream="s1")
        assert h.plan("camera.overlap") == "primary" and h.summary()["tracked_cameras"] == 0

        # Reset clears both cameras and pending attempts; late events cannot revive state.
        _, h = _new_hist()
        _reg(h, "A", seq=1)
        _reg(h, "B", seq=2)
        h.on_card_media({"id": "A", "kind": "video", "state": "playing", "fallback": "timeout", "seq": 3}, stream="s1")
        h.reset()
        h.on_card_media({"id": "B", "kind": "video", "state": "playing", "fallback": "timeout", "seq": 4}, stream="s1")
        h.on_card_media({"id": "A", "kind": "video", "state": "failed", "fallback": "timeout", "seq": 5}, stream="s1")
        assert h.summary() == {"tracked_cameras": 0, "active_adaptive_cameras": 0, "pending_attempts": 0}

        # Camera LRU eviction: evicted cam_0 is not revived by late A failure, nor does A damage a new cam_0 entry.
        _, h = _new_hist()
        _reg(h, "evict-a", cam="camera.cam_0", seq=1)
        _reg(h, "evict-b", cam="camera.cam_0", seq=2)
        h.on_card_media({"id": "evict-a", "kind": "video", "state": "playing", "fallback": "timeout", "seq": 3}, stream="s1")
        h.on_card_media({"id": "evict-b", "kind": "video", "state": "playing", "fallback": "timeout", "seq": 4}, stream="s1")
        assert h.plan("camera.cam_0") == "adaptive_image"
        for i in range(1, herald_const.WEBOS_HISTORY_MAX_CAMERAS + 1):
            _reg(h, f"fill-{i}", cam=f"camera.cam_{i}", seq=10 + i)
            h.on_card_media(
                {"id": f"fill-{i}", "kind": "video", "state": "playing", "fallback": "timeout", "seq": 100 + i},
                stream="s1",
            )
        assert "camera.cam_0" not in h._cameras and "camera.cam_1" in h._cameras
        h.on_card_media({"id": "evict-a", "kind": "video", "state": "failed", "fallback": "timeout", "seq": 200}, stream="s1")
        assert "camera.cam_0" not in h._cameras and "camera.cam_1" in h._cameras
        # Fresh entry on cam_0 must not be damaged by old evict-b failure.
        _reg(h, "fresh-c", cam="camera.cam_0", seq=201)
        h.on_card_media({"id": "fresh-c", "kind": "video", "state": "playing", "fallback": "timeout", "seq": 202}, stream="s1")
        h.on_card_media({"id": "evict-b", "kind": "video", "state": "failed", "fallback": "timeout", "seq": 203}, stream="s1")
        assert "camera.cam_0" in h._cameras and h._cameras["camera.cam_0"]["failures"] == 1

        # (6) Duplicates, late events, card ID reuse, and bounded per-camera storage.
        _, h = _new_hist()
        for cid in ("R1", "R2"):
            _reg(h, cid, seq=1)
            h.on_card_media({"id": cid, "kind": "video", "state": "playing", "fallback": "timeout", "seq": 2}, stream="s1")
            h.on_card_terminal({"type": "card.ended", "id": cid, "seq": 3}, stream="s1")
        _reg(h, "AI1", seq=10, adaptive_image=True)
        h.on_card_media({"id": "AI1", "kind": "video", "state": "failed", "seq": 11}, stream="s1")
        assert h.plan("camera.overlap") == "primary"
        # Re-learn adaptive mode, then deliver duplicate failed on old AI1 -> must not wipe new adaptive state.
        for cid in ("R3", "R4"):
            _reg(h, cid, seq=12)
            h.on_card_media({"id": cid, "kind": "video", "state": "playing", "fallback": "timeout", "seq": 13}, stream="s1")
            h.on_card_terminal({"type": "card.ended", "id": cid, "seq": 14}, stream="s1")
        assert h.plan("camera.overlap") == "adaptive_image"
        h.on_card_media({"id": "AI1", "kind": "video", "state": "failed", "seq": 15}, stream="s1")
        assert h.plan("camera.overlap") == "adaptive_image"

        # Same card_id reused across attempts settles prior recovery and caps per-camera retired list.
        _, h = _new_hist()
        for i in range(herald_const.WEBOS_ATTEMPTS_MAX + 20):
            _reg(h, "reused", seq=i * 2)
            h.on_card_media({"id": "reused", "kind": "video", "state": "playing", "fallback": "timeout", "seq": i * 2 + 1}, stream="s1")
        assert h.plan("camera.overlap") == "adaptive_image"
        assert len(h._cameras["camera.overlap"]["retired"]) <= herald_const.WEBOS_ADAPTIVE_FAILURES
        assert h.summary()["pending_attempts"] == 1

        # (7) Overlapping probes: skipped probe preserves newer probe cooldown; both skipped revert;
        #     late failure of older probe preserves newer good probe; newer primary probe clears older probe.
        clk, h = _new_hist(1000.0)
        for idx, cid in enumerate(("R1", "R2"), start=1):
            _reg(h, cid, seq=idx)
            h.on_card_media({"id": cid, "kind": "video", "state": "playing", "fallback": "timeout", "seq": idx + 10}, stream="s1")
            h.on_card_terminal({"type": "card.ended", "id": cid, "seq": idx + 20}, stream="s1")
        assert h.plan("camera.overlap") == "adaptive_image"
        clk[0] = 1000.0 + herald_const.WEBOS_ADAPTIVE_PROBE_COOLDOWN + 1.0
        assert h.plan("camera.overlap") == "probe_primary"
        assert h.plan("camera.overlap") == "adaptive_image"
        h.cancel_pending_probe("camera.overlap")
        assert h.plan("camera.overlap") == "probe_primary"
        _reg(h, "PR1", seq=30, is_probe=True)
        clk[0] += 1.0
        _reg(h, "PR2", seq=31, is_probe=True)
        # Skipping PR1 while PR2 is active must not rewind cooldown.
        h.on_card_terminal({"type": "card.skipped", "id": "PR1", "seq": 32}, stream="s1")
        assert h.plan("camera.overlap") == "adaptive_image"
        # Skipping PR2 as well leaves no executed probe, so cooldown reverts and next plan probes again.
        h.on_card_terminal({"type": "card.skipped", "id": "PR2", "seq": 33}, stream="s1")
        assert h.plan("camera.overlap") == "probe_primary"

        # Overlapping probes PR3 & PR4 both recover; late PR3 backup failure preserves PR4's adaptive state.
        _reg(h, "PR3", seq=40, is_probe=True)
        clk[0] += 1.0
        _reg(h, "PR4", seq=41, is_probe=True)
        h.on_card_media({"id": "PR3", "kind": "video", "state": "playing", "fallback": "timeout", "seq": 42}, stream="s1")
        h.on_card_media({"id": "PR4", "kind": "video", "state": "playing", "fallback": "timeout", "seq": 43}, stream="s1")
        h.on_card_media({"id": "PR3", "kind": "video", "state": "failed", "fallback": "timeout", "seq": 44}, stream="s1")
        assert h.plan("camera.overlap") == "adaptive_image" and h.active_count() == 1
        # PR4 later fails backup with no newer recovery -> exits adaptive mode.
        h.on_card_media({"id": "PR4", "kind": "video", "state": "failed", "fallback": "timeout", "seq": 45}, stream="s1")
        assert h.plan("camera.overlap") == "primary" and h.active_count() == 0

        # Overlapping probes PR5 & PR6: PR6 succeeds on primary and ends; late PR5 fallback must not revive adaptive.
        clk, h = _new_hist(1000.0)
        for idx, cid in enumerate(("R1", "R2"), start=1):
            _reg(h, cid, seq=idx)
            h.on_card_media({"id": cid, "kind": "video", "state": "playing", "fallback": "timeout", "seq": idx + 10}, stream="s1")
            h.on_card_terminal({"type": "card.ended", "id": cid, "seq": idx + 20}, stream="s1")
        clk[0] = 1000.0 + herald_const.WEBOS_ADAPTIVE_PROBE_COOLDOWN + 1.0
        _reg(h, "PR5", seq=30, is_probe=True)
        _reg(h, "PR6", seq=31, is_probe=True)
        h.on_card_media({"id": "PR6", "kind": "video", "state": "playing", "seq": 32}, stream="s1")
        h.on_card_terminal({"type": "card.ended", "id": "PR6", "seq": 33}, stream="s1")
        h.on_card_media({"id": "PR5", "kind": "video", "state": "playing", "fallback": "timeout", "seq": 34}, stream="s1")
        assert h.plan("camera.overlap") == "primary" and h.summary()["tracked_cameras"] == 0

        # (8) Untracked camera masked backup recovery: retain valid evidence without allocating
        #     or evicting unrelated history while masked; restore on primary failure or direct
        #     fallback (even if the older card ended); discard permanently on primary success.
        seq_n = [0]
        def _ev(h, *ops, cam="camera.overlap"):
            for cid, kind, *fb in ops:
                seq_n[0] += 1
                if kind == "reg":
                    _reg(h, cid, cam=cam, seq=seq_n[0])
                elif kind == "end":
                    h.on_card_terminal({"type": "card.ended", "id": cid, "seq": seq_n[0]}, stream="s1")
                else:
                    h.on_card_media({"id": cid, "kind": "video", "state": kind, "seq": seq_n[0], **({"fallback": fb[0]} if fb else {})}, stream="s1")
        def _st(h, c="camera.overlap"):
            return (h.plan(c), h._cameras[c]["failures"] if c in h._cameras else 0, c in h._masked)
        def _fill_valid(h, pfx, n):
            cams = [f"camera.{pfx}_{i}" for i in range(n)]
            for i, c in enumerate(cams):
                _ev(h, (f"{pfx}-{i}", "reg"), (f"{pfx}-{i}", "playing", "timeout"), (f"{pfx}-{i}", "end"), cam=c)
            return cams
        def _ab(cam="camera.overlap", *, end_a=False, b_delay=0.0):
            clk, h = _new_hist(1000.0)
            _ev(h, ("A", "reg"), cam=cam)
            clk[0] += b_delay
            _ev(h, ("B", "reg"), ("A", "failed"), ("B", "playing"), ("A", "playing", "timeout"), *(("A", "end"),) * end_a, cam=cam)
            return clk, h
        # Core race (active/ended A) across B freeze, direct B fallback failed/playing, and B success.
        for end_a in (False, True):
            for b_out in ("freeze", "fb_failed", "fb_playing", "ended"):
                _, h = _ab(end_a=end_a)
                _ev(h, ("A", "playing", "timeout"), ("A", "playing"))
                assert _st(h) == ("primary", 0, end_a) and h.summary()["tracked_cameras"] == 0
                if b_out == "ended":
                    _ev(h, ("B", "end"), ("B", "failed"), ("A", "playing", "timeout"))
                    assert _st(h) == ("primary", 0, False)
                    _ev(h, ("C", "reg"), ("C", "playing", "timeout"))
                    assert _st(h) == ("primary", 1, False)
                elif b_out == "freeze":
                    _ev(h, ("B", "failed"), ("B", "failed"))
                    assert _st(h) == ("primary", 1, False)
                    _ev(h, ("B", "playing", "timeout"))
                    assert _st(h) == ("adaptive_image", 2, False)
                    _ev(h, ("B" if end_a else "A", "failed", "timeout"))
                    assert _st(h) == ("primary", 1, False)
                else:
                    st = "playing" if b_out == "fb_playing" else "failed"
                    _ev(h, ("B", st, "timeout"), ("B", st, "timeout"), ("B", "failed"), ("B", "end"), ("B", st, "timeout"))
                    assert _st(h) == (("adaptive_image", 2, False) if st == "playing" else ("primary", 1, False))
        # Masked backup failure discards; card-ID reuse settles older masked A and keeps newer retry.
        _, h = _ab()
        _ev(h, ("A", "failed", "timeout"), ("A", "playing", "timeout"), ("B", "failed"))
        assert _st(h) == ("primary", 0, False)
        for b_freezes in (False, True):
            _, h = _ab()
            _ev(h, ("A", "reg"), ("A", "playing", "timeout"), ("B", "failed" if b_freezes else "end"))
            assert _st(h) == (("adaptive_image", 2, False) if b_freezes else ("primary", 1, False))
        # Multiple newer primaries (A < B1 < B2) and staggered partial unmasking (A1 < B1 < A2 < B2).
        for staggered, b1_freezes in ((False, False), (False, True), (True, False), (True, True)):
            _, h = _new_hist()
            cids = ("A1", "B1", "A2", "B2") if staggered else ("A", "B1", "B2")
            a_cids = ("A1", "A2") if staggered else ("A",)
            _ev(h, *((c, "reg") for c in cids), ("B1", "playing"), ("B2", "playing"),
                *(op for c in a_cids for op in ((c, "playing", "timeout"), (c, "end"))))
            if staggered:
                _ev(h, ("B2", "failed"))
                assert _st(h) == ("primary", 1, True)
                _ev(h, ("B1", "failed" if b1_freezes else "end"))
                assert _st(h) == (("adaptive_image", 2, False) if b1_freezes else ("primary", 1, False))
            else:
                _ev(h, ("B1", "failed" if b1_freezes else "end"))
                assert "camera.overlap" not in h._cameras
                _ev(h, ("B2", "failed"))
                assert _st(h) == (("primary", 1, False) if b1_freezes else ("primary", 0, False))
        # Reset, clear_attempts, attempt-age pruning, TTL expiry under full history, and LRU eviction.
        for kind in ("reset", "clear"):
            _, h = _ab(end_a=(kind == "reset"))
            h.reset() if kind == "reset" else h.clear_attempts()
            _ev(h, ("B", "failed"))
            assert _st(h) == ("primary", 0, False) and h.summary()["pending_attempts"] == 0
        clk, h = _ab(b_delay=2000.0)
        clk[0] = 4700.0
        assert _st(h) == ("primary", 0, True)
        _ev(h, ("B", "failed"))
        assert _st(h) == ("primary", 1, False)
        clk, h = _ab(cam="camera.exp", end_a=True)
        saved_ttl = herald_const.WEBOS_ADAPTIVE_TTL
        try:
            herald_const.WEBOS_ADAPTIVE_TTL = 100
            clk[0] = 1050.0
            valid_ttl = _fill_valid(h, "vttl", herald_const.WEBOS_HISTORY_MAX_CAMERAS)
            clk[0] = 1110.0
            _ev(h, ("B", "failed"), cam="camera.exp")
            assert list(h._cameras) == valid_ttl and "camera.exp" not in h._masked
        finally:
            herald_const.WEBOS_ADAPTIVE_TTL = saved_ttl
        _, h = _ab(cam="camera.ev_m")
        _ev(h, ("C", "reg"), ("C", "playing", "timeout"), cam="camera.ev_m")
        _fill_valid(h, "evfill", herald_const.WEBOS_HISTORY_MAX_CAMERAS)
        _ev(h, ("B", "failed"), cam="camera.ev_m")
        assert _st(h, "camera.ev_m") == ("primary", 0, False)
        # Full-history pressure, bounded transient store, privacy summary, and attempt-cap eviction.
        _, h = _new_hist()
        valid_cams = _fill_valid(h, "valid", herald_const.WEBOS_HISTORY_MAX_CAMERAS)
        extra_m = herald_const.WEBOS_HISTORY_MAX_CAMERAS + 5
        for i in range(extra_m):
            mcam, retries = f"camera.masked_{i}", (herald_const.WEBOS_ADAPTIVE_FAILURES + 2 if i == extra_m - 1 else 1)
            _ev(h, *((f"ma-{i}-{r}", "reg") for r in range(retries)), (f"mb-{i}", "reg"), (f"mb-{i}", "playing"),
                *(op for r in range(retries) for op in ((f"ma-{i}-{r}", "playing", "timeout"), (f"ma-{i}-{r}", "end"))), cam=mcam)
        last_m, s_m = f"camera.masked_{extra_m - 1}", h.summary()
        assert list(h._cameras) == valid_cams and len(h._masked) <= herald_const.WEBOS_HISTORY_MAX_CAMERAS
        assert len(h._masked[last_m]) <= herald_const.WEBOS_ADAPTIVE_FAILURES and "camera." not in json.dumps(s_m)
        assert sorted(s_m) == ["active_adaptive_cameras", "pending_attempts", "tracked_cameras"] and s_m["tracked_cameras"] == len(valid_cams)
        _ev(h, (f"mb-{extra_m - 2}", "end"), cam=f"camera.masked_{extra_m - 2}")
        assert list(h._cameras) == valid_cams and f"camera.masked_{extra_m - 2}" not in h._masked
        _ev(h, (f"mb-{extra_m - 1}", "failed"), cam=last_m)
        assert len(h._cameras) == len(valid_cams) and valid_cams[0] not in h._cameras and _st(h, last_m) == ("adaptive_image", 2, False)
        for evict_b in (False, True):
            _, h = _ab()
            _ev(h, *((f"pad-{i}", "reg") for i in range(herald_const.WEBOS_ATTEMPTS_MAX - (0 if evict_b else 1))), cam="camera.pad")
            assert _st(h) == ("primary", 0, not evict_b)
            if not evict_b:
                _ev(h, ("B", "failed"))
                assert _st(h) == ("primary", 1, False)

        print("PASS webOS opt-in adaptive recovery: exclusion, isolation, probe, expiry, reset, bounds and privacy")

    run(exercise)


if __name__ == "__main__":
    test_webos_edition()
