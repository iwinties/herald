import asyncio
import voluptuous as vol
from homeassistant.components.repairs import RepairsFlow

from . import adb_updater
from .client import ApiError, HeraldClient
from .const import PORT

RESTART_SETTLE_S = 5.0


async def _note_adb(entry, exc=None):
    box = getattr(entry, "runtime_data", None)
    if box is not None:
        await box.async_note_adb(exc)


class AddressRepair(RepairsFlow):
    def __init__(self, data):
        self.address_data = data

    async def async_step_init(self, user_input=None):
        errors = {}
        if user_input is not None:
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


class ShortcutRepair(RepairsFlow):
    """Turn Herald's remote shortcut back on over ADB (PLAN-20261209-reliability-pack T02)."""

    def __init__(self, data):
        self.shortcut_data = data or {}

    async def async_step_init(self, user_input=None):
        errors = {}
        if user_input is not None:
            entry = self.hass.config_entries.async_get_entry(self.shortcut_data.get("entry_id"))
            if entry is None:
                return self.async_abort(reason="unknown_entry")
            options = entry.options or {}
            try:
                key_path, _ = await adb_updater.ensure_adb_key(
                    self.hass, options.get("adb_key_path") or None
                )
                await adb_updater.enable_shortcut_over_adb(
                    self.hass, entry.data["host"], int(options.get("adb_port") or 5555), key_path
                )
            except adb_updater.AdbUpdateError as exc:
                errors["base"] = "cannot_connect"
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


class OverlayRepair(RepairsFlow):
    """Allow Herald's overlay over ADB, where Fire OS has no setting for it (PLAN-20261209-fire-tv-support T03)."""

    def __init__(self, data):
        self.overlay_data = data or {}

    async def async_step_init(self, user_input=None):
        errors = {}
        if user_input is not None:
            entry = self.hass.config_entries.async_get_entry(self.overlay_data.get("entry_id"))
            if entry is None:
                return self.async_abort(reason="unknown_entry")
            options = entry.options or {}
            try:
                key_path, _ = await adb_updater.ensure_adb_key(
                    self.hass, options.get("adb_key_path") or None
                )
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
        if user_input is not None:
            entry = self.hass.config_entries.async_get_entry(self.usage_data.get("entry_id"))
            if entry is None:
                return self.async_abort(reason="unknown_entry")
            options = entry.options or {}
            try:
                key_path, _ = await adb_updater.ensure_adb_key(
                    self.hass, options.get("adb_key_path") or None
                )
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
        if user_input is not None:
            entry = self.hass.config_entries.async_get_entry(self.listener_data.get("entry_id"))
            if entry is None:
                return self.async_abort(reason="unknown_entry")
            options = entry.options or {}
            try:
                key_path, _ = await adb_updater.ensure_adb_key(
                    self.hass, options.get("adb_key_path") or None
                )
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
        errors = {}
        if user_input is not None:
            options = entry.options or {}
            try:
                key_path, _ = await adb_updater.ensure_adb_key(
                    self.hass, options.get("adb_key_path") or None
                )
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
        if user_input is not None:
            await box.async_refresh()
            if box.last_update_success:
                return self.async_create_entry(data={})
            options = entry.options or {}
            reach = await adb_updater.probe_tcp(
                entry.data["host"], int(entry.data.get("port") or PORT)
            )
            if (
                reach != "unreachable"
                and options.get("adb_update_enabled")
                and options.get("adb_restart_enabled", True)
            ):
                try:
                    key_path, _ = await adb_updater.ensure_adb_key(
                        self.hass, options.get("adb_key_path") or None
                    )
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
            data_schema=vol.Schema({}),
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
