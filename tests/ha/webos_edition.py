"""Offline Home Assistant tests for non-Android webOS edition guards."""

from unittest.mock import AsyncMock, patch

from fake_herald import FakeHerald, pair, run


def test_webos_edition():
    async def exercise(hass, east, west, root):
        from homeassistant.components.update import UpdateEntityFeature
        from homeassistant.exceptions import HomeAssistantError
        from homeassistant.helpers import issue_registry as ir

        from custom_components.herald import (
            adb_updater,
            camera_test,
            config_flow,
            diagnostics,
            repairs,
            update,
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
        assert await hass.config_entries.async_reload(entry.entry_id) is True
        box = entry.runtime_data
        assert is_non_android_edition(box.data) is True
        assert is_tizen_edition(box.data) is False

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
        assert app_update.installed_version == "0.1.0"
        assert app_update.latest_version == "0.1.0"
        assert app_update.release_url is None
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

        # 8. NotReceivingRepair checks status without calling restart_receiver_over_adb.
        east.broken[("GET", "status")] = (503, {"ok": False, "error": "busy"})
        try:
            with (
                patch.object(
                    adb_updater, "probe_tcp", new=AsyncMock(return_value="open")
                ),
                patch.object(
                    adb_updater, "restart_receiver_over_adb", new_callable=AsyncMock
                ) as mock_restart,
            ):
                nr = repairs.NotReceivingRepair({"entry_id": entry.entry_id})
                nr.hass = hass
                res = await nr.async_step_init({})
                assert res["type"] == "form", res
                assert res["errors"].get("base") == "not_running", res
                mock_restart.assert_not_awaited()
        finally:
            east.broken.pop(("GET", "status"), None)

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

        print("PASS webos_edition: pairing, reload, diagnostics, update refusal, menu omission, media_player gating, zero ADB repairs")

    run(exercise)


if __name__ == "__main__":
    test_webos_edition()
