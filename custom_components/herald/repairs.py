import asyncio
import time

import voluptuous as vol
from homeassistant.components.repairs import RepairsFlow
from homeassistant.helpers import selector

from . import adb_remote, adb_updater, lg_wake
from .client import ApiError, HeraldClient
from .const import PORT
from .coordinator import SHORTCUT_PROVIDERS, is_non_android_edition, shortcut_provider

RESTART_SETTLE_S = 5.0
# After turning the remote shortcut on, check the TV's status up to 8 times, 1 s apart, all within 8 s
# of monotonic time including the reads themselves.
SHORTCUT_VERIFY_ATTEMPTS = 8
SHORTCUT_VERIFY_DELAY_S = 1.0
SHORTCUT_VERIFY_TIMEOUT_S = 8.0


def _is_submitted(user_input) -> bool:
    """True only on form submission; RepairsFlowManager.async_init passes {'issue_id': ...} on open."""
    return user_input is not None and "issue_id" not in user_input


async def _note_adb(entry, exc=None):
    box = getattr(entry, "runtime_data", None)
    if box is not None:
        await box.async_note_adb(exc)


class AddressRepair(RepairsFlow):
    def __init__(self, data):
        self.address_data = data

    async def async_step_init(self, user_input=None):
        errors = {}
        if _is_submitted(user_input):
            entry = self.hass.config_entries.async_get_entry(
                self.address_data["entry_id"]
            )
            if entry is None:
                return self.async_abort(reason="unknown_entry")
            address = {k: self.address_data[k] for k in ("host", "port")}
            try:
                pin = entry.data.get("cert_sha256")
                if pin is None:
                    raise ApiError()
                info = await HeraldClient(self.hass, **address, pin=pin).request(
                    "GET", "info"
                )
                if info.get("id") == entry.unique_id and info.get("app") == "herald":
                    self.hass.config_entries.async_update_entry(
                        entry, data={**entry.data, **address}
                    )
                    await self.hass.config_entries.async_reload(entry.entry_id)
                    return self.async_create_entry(data={})
                errors["base"] = "wrong_device"
            except ApiError:
                errors["base"] = "cannot_connect"
        return self.async_show_form(
            step_id="init", data_schema=vol.Schema({}), errors=errors
        )


def _shortcut_on(box, provider):
    """The last refresh reached the TV and it reports this provider's shortcut enabled and bound.

    A shortcut that names no provider is on only for a builtin repair on a Remote shortcut edition receiver
    from before the add-on (see shortcut_provider); it never confirms the add-on.
    """
    data = box.data if box.last_update_success and isinstance(box.data, dict) else None
    shortcut = data.get("remote_shortcut") if data is not None else None
    return (
        isinstance(shortcut, dict)
        and shortcut_provider(data) == provider
        and shortcut.get("enabled") is True
        and shortcut.get("bound") is True
    )


async def _refresh_by(hass, box, deadline):
    """Refresh the box, waiting no later than deadline (monotonic). True when the refresh finished in time.

    A refresh still running at the deadline is left to finish on its own: cancelling one would stop the
    coordinator's regular polling.
    """
    remaining = deadline - time.monotonic()
    if remaining <= 0:
        return False
    refresh = hass.async_create_task(box.async_refresh(), "herald shortcut repair check")
    done, _ = await asyncio.wait({refresh}, timeout=remaining)
    return bool(done)


class ShortcutRepair(RepairsFlow):
    """Turn the remote shortcut back on over ADB and confirm it (PLAN-20261209-reliability-pack T02).

    The service is Herald's own MonitorShortcut or the Herald Remote Keys add-on: the one the issue was
    raised for, and only while the TV still reports that one (PLAN-20261215-remote-keys-addon T06).
    """

    def __init__(self, data):
        self.shortcut_data = data or {}

    async def async_step_init(self, user_input=None):
        errors = {}
        if _is_submitted(user_input):
            entry = self.hass.config_entries.async_get_entry(self.shortcut_data.get("entry_id"))
            box = getattr(entry, "runtime_data", None) if entry is not None else None
            if entry is None or box is None:
                return self.async_abort(reason="unknown_entry")
            provider = self.shortcut_data.get("provider")
            if provider not in SHORTCUT_PROVIDERS:
                return self.async_abort(reason="unknown_provider")
            # Act on what the TV says now, not on the status that raised this repair.
            await box.async_refresh()
            if not box.last_update_success:
                return self.async_show_form(
                    step_id="init", data_schema=vol.Schema({}), errors={"base": "no_status"}
                )
            refusal = box.shortcut_repair_refusal(provider)
            if refusal in ("unknown_provider", "provider_changed"):
                return self.async_abort(reason=refusal)
            if _shortcut_on(box, provider):
                return self.async_create_entry(data={})
            if refusal is not None:
                return self.async_abort(reason=refusal)
            options = entry.options or {}
            try:
                key_path, _ = await adb_updater.ensure_adb_key(
                    self.hass, options.get("adb_key_path") or None
                )
                # Options and the TV's status can change while the key loads: check once more, right before ADB.
                refusal = box.shortcut_repair_refusal(provider)
                if refusal in ("unknown_provider", "provider_changed"):
                    return self.async_abort(reason=refusal)
                if _shortcut_on(box, provider):
                    return self.async_create_entry(data={})
                if refusal == "no_status":
                    return self.async_show_form(
                        step_id="init", data_schema=vol.Schema({}), errors={"base": "no_status"}
                    )
                if refusal is not None:
                    return self.async_abort(reason=refusal)
                options = entry.options or {}
                async with adb_remote.paused(box):
                    await adb_updater.enable_shortcut_over_adb(
                        self.hass,
                        entry.data["host"],
                        int(options.get("adb_port") or 5555),
                        key_path,
                        provider=provider,
                    )
            except adb_updater.AdbUpdateError as exc:
                errors["base"] = "cannot_connect"
                await _note_adb(entry, exc)
            else:
                await _note_adb(entry)
                # Android binds the service a moment after the setting changes. Every check, reads included,
                # ends by the deadline.
                deadline = time.monotonic() + SHORTCUT_VERIFY_TIMEOUT_S
                for _ in range(SHORTCUT_VERIFY_ATTEMPTS):
                    remaining = deadline - time.monotonic()
                    if remaining <= 0:
                        break
                    await asyncio.sleep(min(SHORTCUT_VERIFY_DELAY_S, remaining))
                    if not await _refresh_by(self.hass, box, deadline):
                        break
                    if not box.last_update_success:
                        continue
                    if (live := shortcut_provider(box.data)) != provider:
                        return self.async_abort(
                            reason="unknown_provider" if live is None else "provider_changed"
                        )
                    if _shortcut_on(box, provider):
                        return self.async_create_entry(data={})
                errors["base"] = "still_off"
        return self.async_show_form(
            step_id="init", data_schema=vol.Schema({}), errors=errors
        )


class OverlayRepair(RepairsFlow):
    """Allow Herald's overlay over ADB, where Fire OS has no setting for it (PLAN-20261209-fire-tv-support T03)."""

    def __init__(self, data):
        self.overlay_data = data or {}

    async def async_step_init(self, user_input=None):
        errors = {}
        entry = self.hass.config_entries.async_get_entry(self.overlay_data.get("entry_id"))
        if entry is None:
            return self.async_abort(reason="unknown_entry")
        box = getattr(entry, "runtime_data", None)
        if is_non_android_edition(getattr(box, "data", None)):
            return self.async_abort(reason="unsupported_edition")
        if _is_submitted(user_input):
            options = entry.options or {}
            try:
                key_path, _ = await adb_updater.ensure_adb_key(
                    self.hass, options.get("adb_key_path") or None
                )
                async with adb_remote.paused(box):
                    await adb_updater.grant_overlay_over_adb(
                        self.hass, entry.data["host"], int(options.get("adb_port") or 5555), key_path
                    )
            except adb_updater.AdbUpdateError as exc:
                errors["base"] = "grant_failed" if exc.code == "adb_grant_failed" else "cannot_connect"
                await _note_adb(entry, exc)
            else:
                await _note_adb(entry)
                box = getattr(entry, "runtime_data", None)
                if box is not None:
                    await box.async_request_refresh()
                return self.async_create_entry(data={})
        return self.async_show_form(
            step_id="init", data_schema=vol.Schema({}), errors=errors
        )


class UsageStatsRepair(RepairsFlow):
    """Grant Herald foreground app access (GET_USAGE_STATS) over ADB."""

    def __init__(self, data):
        self.usage_data = data or {}

    async def async_step_init(self, user_input=None):
        errors = {}
        entry = self.hass.config_entries.async_get_entry(self.usage_data.get("entry_id"))
        if entry is None:
            return self.async_abort(reason="unknown_entry")
        box = getattr(entry, "runtime_data", None)
        if is_non_android_edition(getattr(box, "data", None)):
            return self.async_abort(reason="unsupported_edition")
        if _is_submitted(user_input):
            options = entry.options or {}
            try:
                key_path, _ = await adb_updater.ensure_adb_key(
                    self.hass, options.get("adb_key_path") or None
                )
                async with adb_remote.paused(box):
                    await adb_updater.grant_usage_stats_over_adb(
                        self.hass, entry.data["host"], int(options.get("adb_port") or 5555), key_path
                    )
            except adb_updater.AdbUpdateError as exc:
                errors["base"] = "grant_failed" if exc.code == "adb_grant_failed" else "cannot_connect"
                await _note_adb(entry, exc)
            else:
                await _note_adb(entry)
                box = getattr(entry, "runtime_data", None)
                if box is not None:
                    await box.async_request_refresh()
                return self.async_create_entry(data={})
        return self.async_show_form(
            step_id="init", data_schema=vol.Schema({}), errors=errors
        )


class MediaListenerRepair(RepairsFlow):
    """Grant Herald media-session listener access over ADB."""

    def __init__(self, data):
        self.listener_data = data or {}

    async def async_step_init(self, user_input=None):
        errors = {}
        entry = self.hass.config_entries.async_get_entry(self.listener_data.get("entry_id"))
        if entry is None:
            return self.async_abort(reason="unknown_entry")
        box = getattr(entry, "runtime_data", None)
        if is_non_android_edition(getattr(box, "data", None)):
            return self.async_abort(reason="unsupported_edition")
        if _is_submitted(user_input):
            options = entry.options or {}
            try:
                key_path, _ = await adb_updater.ensure_adb_key(
                    self.hass, options.get("adb_key_path") or None
                )
                async with adb_remote.paused(box):
                    await adb_updater.grant_media_listener_over_adb(
                        self.hass, entry.data["host"], int(options.get("adb_port") or 5555), key_path
                    )
            except adb_updater.AdbUpdateError as exc:
                errors["base"] = "grant_failed" if exc.code == "adb_grant_failed" else "cannot_connect"
                await _note_adb(entry, exc)
            else:
                await _note_adb(entry)
                box = getattr(entry, "runtime_data", None)
                if box is not None:
                    await box.async_request_refresh()
                return self.async_create_entry(data={})
        return self.async_show_form(
            step_id="init", data_schema=vol.Schema({}), errors=errors
        )


class AdbRepair(RepairsFlow):
    """Connect to ADB again so the TV can authorize Home Assistant's key (PLAN-20261210-ha-repairs T01)."""

    def __init__(self, data):
        self.adb_data = data or {}

    async def async_step_init(self, user_input=None):
        entry = self.hass.config_entries.async_get_entry(self.adb_data.get("entry_id"))
        if entry is None:
            return self.async_abort(reason="unknown_entry")
        box = getattr(entry, "runtime_data", None)
        if is_non_android_edition(getattr(box, "data", None)):
            return self.async_abort(reason="unsupported_edition")
        errors = {}
        if _is_submitted(user_input):
            options = entry.options or {}
            try:
                key_path, _ = await adb_updater.ensure_adb_key(
                    self.hass, options.get("adb_key_path") or None
                )
                async with adb_remote.paused(box):
                    await adb_updater.test_adb_connection(
                        self.hass, entry.data["host"], int(options.get("adb_port") or 5555), key_path
                    )
            except adb_updater.AdbUpdateError as exc:
                errors["base"] = "auth_required" if exc.code == "adb_auth_required" else "cannot_connect"
                await _note_adb(entry, exc)
            else:
                await _note_adb(entry)
                return self.async_create_entry(data={})
        return self.async_show_form(
            step_id="init",
            data_schema=vol.Schema({}),
            errors=errors,
            description_placeholders={"name": entry.title},
        )


class NotReceivingRepair(RepairsFlow):
    """Check a TV again and restart Herald over ADB when allowed (PLAN-20261210-ha-repairs T02)."""

    def __init__(self, data):
        self.not_receiving_data = data or {}

    async def async_step_init(self, user_input=None):
        entry = self.hass.config_entries.async_get_entry(
            self.not_receiving_data.get("entry_id")
        )
        box = getattr(entry, "runtime_data", None) if entry is not None else None
        if entry is None or box is None:
            return self.async_abort(reason="unknown_entry")
        errors = {}
        if _is_submitted(user_input):
            if user_input.get("disable_offline_warnings"):
                self.hass.config_entries.async_update_entry(
                    entry,
                    options={**(entry.options or {}), "offline_warnings_enabled": False},
                )
                return self.async_create_entry(data={})
            await box.async_refresh()
            if box.last_update_success:
                return self.async_create_entry(data={})
            options = entry.options or {}
            # An LG TV that is on: one quiet launch through the LG webOS TV integration, then check again.
            if await lg_wake.get(self.hass).async_wake_now(entry):
                await asyncio.sleep(lg_wake.SETTLE)
                await box.async_refresh()
                if box.last_update_success:
                    return self.async_create_entry(data={})
            reach = await adb_updater.probe_tcp(
                entry.data["host"], int(entry.data.get("port") or PORT)
            )
            if (
                reach != "unreachable"
                and not is_non_android_edition(box.data)
                and options.get("adb_update_enabled")
                and options.get("adb_restart_enabled", True)
            ):
                try:
                    key_path, _ = await adb_updater.ensure_adb_key(
                        self.hass, options.get("adb_key_path") or None
                    )
                    async with adb_remote.paused(box):
                        await adb_updater.restart_receiver_over_adb(
                            self.hass,
                            entry.data["host"],
                            int(options.get("adb_port") or 5555),
                            key_path,
                        )
                except adb_updater.AdbUpdateError as exc:
                    await _note_adb(entry, exc)
                else:
                    await _note_adb(entry)
                    await asyncio.sleep(RESTART_SETTLE_S)
                    await box.async_refresh()
                    if box.last_update_success:
                        return self.async_create_entry(data={})
            errors["base"] = "offline" if reach == "unreachable" else "not_running"
        return self.async_show_form(
            step_id="init",
            data_schema=vol.Schema(
                {
                    vol.Optional(
                        "disable_offline_warnings", default=False
                    ): selector.BooleanSelector(),
                }
            ),
            errors=errors,
            description_placeholders={"name": entry.title},
        )


async def async_create_fix_flow(hass, issue_id, data):
    if issue_id.startswith("adb_unavailable_"):
        return AdbRepair(data)
    if issue_id.startswith("shortcut_off_"):
        return ShortcutRepair(data)
    if issue_id.startswith("overlay_missing_"):
        return OverlayRepair(data)
    if issue_id.startswith("usage_stats_missing_"):
        return UsageStatsRepair(data)
    if issue_id.startswith("media_listener_missing_"):
        return MediaListenerRepair(data)
    if issue_id.startswith("not_receiving_"):
        return NotReceivingRepair(data)
    return AddressRepair(data)
