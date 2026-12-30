"""Offline Home Assistant tests for non-Android Tizen edition guards."""

import json
from pathlib import Path
from unittest.mock import AsyncMock, patch

from fake_herald import pair, run


async def check_edition(hass, tv, edition, name, check_box):
    """Pair a non-Android TV and check its edition in the update guard, diagnostics and summary."""
    from custom_components.herald import adb_updater, camera_test, diagnostics

    # 1. Resolve edition fails closed (even when configured is explicit).
    for configured in ("auto", "standard", "remote_shortcut"):
        try:
            adb_updater.resolve_edition(configured, edition)
        except adb_updater.AdbUpdateError as exc:
            assert exc.code == "unsupported_edition" and name in exc.message, (exc.code, exc.message)
        else:
            raise AssertionError(f"resolve_edition({configured!r}, {edition!r}) should fail")

    # 2. Pair and reload cleanly against the FakeHerald over pinned loopback HTTPS.
    entry = await pair(hass, tv)
    box = entry.runtime_data
    check_box(box)
    assert await hass.config_entries.async_reload(entry.entry_id) is True
    box = entry.runtime_data
    check_box(box)

    # 3. Diagnostics and connection summary preserve the edition without Android wording.
    status_report = diagnostics.receiver_status(box.data)
    assert status_report.get("edition") == edition, status_report
    box.probe_report = status_report
    summary = camera_test.setup_summary(box, "0.9.4")
    assert f"**TV** · {name} {tv.version}" in summary, summary
    assert "**TV screen** · On" in summary, summary
    assert "**Overlay** · Unavailable" in summary, summary
    assert "Android screen" not in summary, summary
    assert "Allow display over other apps" not in summary, summary
    return entry, box, status_report, summary


async def check_no_adb(hass, tv, entry, box, edition, name, expected_menu=()):
    """No ADB repair, setting, update or restart is offered for a non-Android TV."""
    from homeassistant.components.repairs.issue_handler import RepairsFlowManager
    from homeassistant.components.update import UpdateEntityFeature
    from homeassistant.exceptions import HomeAssistantError
    from homeassistant.helpers import issue_registry as ir

    from custom_components.herald import adb_updater, config_flow, const as herald_const, repairs, update
    from custom_components.herald.const import DOMAIN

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

    # _maybe_restart_over_adb must never start an ADB task here.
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
    assert update_state.attributes["installed_version"] == tv.version, update_state.attributes
    assert update_state.attributes["latest_version"] == tv.version, update_state.attributes
    assert update_state.attributes.get("release_url") is None, update_state.attributes
    app_update = update.AppUpdate(box, "0.9.4")
    assert app_update.installed_version == tv.version
    assert app_update.latest_version == tv.version
    assert app_update.release_url is None
    assert app_update.supported_features == UpdateEntityFeature(0)
    try:
        await app_update.async_install("0.9.4", False)
    except HomeAssistantError as exc:
        assert name in str(exc), str(exc)
    else:
        raise AssertionError(f"AppUpdate.async_install should fail on {edition}")

    # 7. SpeakerOptions._tv_settings omits adb_updates and adb_recovery; adb_updates step fails closed;
    #    tv_control uses the edition's guidance even when tv_state_v1=True.
    opts = config_flow.SpeakerOptions()
    opts.hass = hass
    opts.handler = entry.entry_id
    menu = opts._tv_settings()
    assert "adb_updates" not in menu, menu
    assert "adb_recovery" not in menu, menu
    assert set(expected_menu) <= set(menu), menu
    assert "offline_warnings" in menu, menu
    tv.flags["tv_state_v1"] = True
    tv.flags["tv_control_v1"] = True
    await box.async_refresh()
    tv_control_form = await opts.async_step_tv_control(None)
    assert tv_control_form["type"] == "form", tv_control_form
    note = tv_control_form["description_placeholders"]["edition_note"]
    assert f"Herald for {name}" in note and "Remote shortcut" not in note, note
    tv.flags["tv_state_v1"] = False
    tv.flags["tv_control_v1"] = False
    await box.async_refresh()
    adb_form = await opts.async_step_adb_updates(None)
    assert adb_form["type"] == "form"
    assert adb_form["errors"].get("base") == "unsupported_edition", adb_form
    adb_submit = await opts.async_step_adb_updates(
        {"adb_update_enabled": True, "adb_edition": "auto"}
    )
    assert adb_submit["type"] == "form"
    assert adb_submit["errors"].get("base") == "unsupported_edition", adb_submit

    # 8. NotReceivingRepair raises not_receiving_<edition> (no ADB wording) and never calls restart_receiver_over_adb.
    orig_after = herald_const.NOT_RECEIVING_AFTER
    herald_const.NOT_RECEIVING_AFTER = 0
    tv.broken[("GET", "status")] = (503, {"ok": False, "error": "busy"})
    try:
        await box.async_refresh()
        nr_issue = registry.async_get_issue(DOMAIN, box.issue_id())
        assert nr_issue is not None and nr_issue.translation_key == f"not_receiving_{edition}", nr_issue
        strings_issues = json.loads(
            (Path(__file__).resolve().parents[2] / "custom_components/herald/strings.json").read_text(encoding="utf-8")
        )["issues"]
        assert "adb" not in json.dumps(strings_issues[f"not_receiving_{edition}"]).lower()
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
        tv.broken.pop(("GET", "status"), None)
        await box.async_refresh()
        assert registry.async_get_issue(DOMAIN, box.issue_id()) is None
    return opts


def test_tizen_edition():
    async def exercise(hass, east, west, root):
        from custom_components.herald.coordinator import is_tizen_edition

        # Configure East as a non-Android Tizen receiver reporting overlay_allowed=False.
        east.version = "0.3.0"
        east.flags["edition"] = "tizen"
        east.flags["overlay_allowed"] = False
        east.flags["tv_state_v1"] = False
        east.flags["tv_control_v1"] = False
        east.flags["remote_keys_v1"] = False
        east.flags["animated_gif_v1"] = False
        east.flags.pop("remote_shortcut", None)

        def check_box(box):
            assert is_tizen_edition(box.data) is True

        entry, box, _, _ = await check_edition(hass, east, "tizen", "Tizen", check_box)
        await check_no_adb(hass, east, entry, box, "tizen", "Tizen")
        print("PASS tizen_edition: pairing, reload, diagnostics, update refusal, menu omission, zero ADB repairs")

    run(exercise)


if __name__ == "__main__":
    test_tizen_edition()
