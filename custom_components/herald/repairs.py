import asyncio
from collections.abc import Mapping
import time
from functools import partial

import voluptuous as vol
from homeassistant.components.repairs import ConfirmRepairFlow, RepairsFlow
from homeassistant.core import callback
from homeassistant.helpers import issue_registry as ir
from homeassistant.helpers import selector

from . import adb_remote, adb_updater, lg_wake, pro
from .client import ApiError, HeraldClient
from .const import DOMAIN, PORT, SPEAKERS
from .coordinator import SHORTCUT_PROVIDERS, is_non_android_edition, shortcut_provider

RESTART_SETTLE_S = 5.0
# After turning the remote shortcut on, check the TV's status up to 8 times, 1 s apart, all within 8 s
# of monotonic time including the reads themselves.
SHORTCUT_VERIFY_ATTEMPTS = 8
SHORTCUT_VERIFY_DELAY_S = 1.0
SHORTCUT_VERIFY_TIMEOUT_S = 8.0


# One repair per kind of Free limit for the whole of Home Assistant, however many TVs or calls met it.
# `replies` is not among them: nothing in Home Assistant checks a TV's phone reply limit.
FREE_LIMIT = "free_limit_"
FREE_LIMIT_KINDS = (
    "buttons", "wall_cameras", "rotation", "timed_pages", "camera_buttons", "chips", "quick_controls", "pro_only",
)
FREE_LIMIT_URL = pro.PRO_BASE_URL + "/?ref=ha_limit#pro"


@callback
def free_limit(hass, box, action, cut):
    """Tell the owner that a TV's Free limit cut a request, or that one needs Pro and was not sent.

    The first TV and action to meet a kind of limit name the repair. It stays as it is, also ignored,
    until the owner says the automation was changed or every TV has Pro. It comes back only when the
    limit is met again. It is persistent because nothing but the next call could raise it after a restart.
    """
    issue_id = FREE_LIMIT + cut.kind
    if ir.async_get(hass).async_get_issue(DOMAIN, issue_id) is None:
        # Like pro.pro_required_message: no web address for a TV installed from Google Play.
        play = isinstance(box.data, dict) and box.data.get("edition") == "play"
        ir.async_create_issue(
            hass,
            DOMAIN,
            issue_id,
            is_fixable=True,
            is_persistent=True,
            severity=ir.IssueSeverity.WARNING,
            learn_more_url=None if play else FREE_LIMIT_URL,
            translation_key=issue_id,
            translation_placeholders={
                "name": box.entry.title,
                "action": f"{DOMAIN}.{action}",
                "sent": str(cut.sent),
                "kept": str(cut.kept),
            },
        )
    settle_free_limits(hass)


@callback
def settle_free_limits(hass, gone=None):
    """Delete the Free limit repairs once every TV reports Pro. Until then, look again when a TV's status changes.

    `gone` is the entry of a TV that is being removed. It no longer counts, so the repairs also go with the last
    TV, or with the last one that had no Pro.
    """
    registry = ir.async_get(hass)
    found = [FREE_LIMIT + kind for kind in FREE_LIMIT_KINDS if registry.async_get_issue(DOMAIN, FREE_LIMIT + kind)]
    boxes = list(hass.data.get(DOMAIN, {}).get("boxes", {}).values())
    loaded = {box.entry.entry_id: box for box in boxes}
    # A TV that is set up but not loaded reports nothing, so it keeps the repairs.
    paid = all(pro.box_has_pro(loaded.get(entry.entry_id))
               for entry in hass.config_entries.async_entries(DOMAIN, include_ignore=False)
               if entry.unique_id != SPEAKERS and entry.entry_id != gone)
    if found and paid:
        for issue_id in found:
            ir.async_delete_issue(hass, DOMAIN, issue_id)
    for box in boxes:
        watching = getattr(box, "free_limit_watch", None)
        if found and not paid and watching is None:
            if not hasattr(box, "free_limit_watch"):
                box.entry.async_on_unload(partial(_unwatch, box))
            box.free_limit_watch = box.async_add_listener(partial(settle_free_limits, hass))
        elif watching is not None and (paid or not found):
            _unwatch(box)


def _unwatch(box):
    watching, box.free_limit_watch = box.free_limit_watch, None
    if watching is not None:
        watching()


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
            initial_target = adb_updater.adb_target_from_entry(entry)
            key_kwargs = {"require_pub": False} if initial_target.mode == adb_updater.ADB_MODE_WIRELESS else {}
            try:
                key_path, _ = await adb_updater.ensure_adb_key(
                    self.hass, options.get("adb_key_path") or None, **key_kwargs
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
                target = adb_updater.adb_target_from_entry(entry)
                async with adb_remote.paused(box):
                    await adb_updater.enable_shortcut_over_adb(
                        self.hass,
                        target.host,
                        target.port,
                        key_path,
                        provider=provider,
                        **adb_updater.wireless_kwargs(target),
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
            target = adb_updater.adb_target_from_entry(entry)
            key_kwargs = {"require_pub": False} if target.mode == adb_updater.ADB_MODE_WIRELESS else {}
            try:
                key_path, _ = await adb_updater.ensure_adb_key(
                    self.hass, options.get("adb_key_path") or None, **key_kwargs
                )
                async with adb_remote.paused(box):
                    await adb_updater.grant_overlay_over_adb(
                        self.hass,
                        target.host,
                        target.port,
                        key_path,
                        **adb_updater.wireless_kwargs(target),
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
            target = adb_updater.adb_target_from_entry(entry)
            key_kwargs = {"require_pub": False} if target.mode == adb_updater.ADB_MODE_WIRELESS else {}
            try:
                key_path, _ = await adb_updater.ensure_adb_key(
                    self.hass, options.get("adb_key_path") or None, **key_kwargs
                )
                async with adb_remote.paused(box):
                    await adb_updater.grant_usage_stats_over_adb(
                        self.hass,
                        target.host,
                        target.port,
                        key_path,
                        **adb_updater.wireless_kwargs(target),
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
            target = adb_updater.adb_target_from_entry(entry)
            key_kwargs = {"require_pub": False} if target.mode == adb_updater.ADB_MODE_WIRELESS else {}
            try:
                key_path, _ = await adb_updater.ensure_adb_key(
                    self.hass, options.get("adb_key_path") or None, **key_kwargs
                )
                async with adb_remote.paused(box):
                    await adb_updater.grant_media_listener_over_adb(
                        self.hass,
                        target.host,
                        target.port,
                        key_path,
                        **adb_updater.wireless_kwargs(target),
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
        target = adb_updater.adb_target_from_entry(entry)
        if target.mode == adb_updater.ADB_MODE_WIRELESS:
            return await self.async_step_wireless()
        errors = {}
        if _is_submitted(user_input):
            options = entry.options or {}
            initial_target = adb_updater.adb_target_from_entry(entry)
            key_kwargs = {"require_pub": False} if initial_target.mode == adb_updater.ADB_MODE_WIRELESS else {}
            try:
                key_path, _ = await adb_updater.ensure_adb_key(
                    self.hass, options.get("adb_key_path") or None, **key_kwargs
                )
                async with adb_remote.paused(box):
                    await adb_updater.test_adb_connection(
                        self.hass, target.host, target.port, key_path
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

    async def async_step_wireless(self, user_input=None):
        entry = self.hass.config_entries.async_get_entry(self.adb_data.get("entry_id"))
        if entry is None:
            return self.async_abort(reason="unknown_entry")
        box = getattr(entry, "runtime_data", None)
        if is_non_android_edition(getattr(box, "data", None)):
            return self.async_abort(reason="unsupported_edition")
        target = adb_updater.adb_target_from_entry(entry)
        errors = {}
        cur_port_text = str(target.tls_port) if target.tls_port is not None else ""
        if user_input is not None:
            cur_port_text = str(user_input.get("adb_tls_port") or "").strip()
            new_tls_port = None
            if cur_port_text:
                if (
                    len(cur_port_text) <= 5
                    and cur_port_text.isascii()
                    and cur_port_text.isdigit()
                    and 1 <= int(cur_port_text) <= 65535
                ):
                    new_tls_port = int(cur_port_text)
                else:
                    errors["base"] = "invalid_port"
            if not errors:
                options = entry.options or {}
                initial_key_opt = (options.get("adb_key_path") or "").strip()
                try:
                    key_path, _ = await adb_updater.ensure_adb_key(
                        self.hass, initial_key_opt or None, require_pub=False
                    )
                    async with adb_remote.paused(box):
                        await adb_updater.test_adb_connection(
                            self.hass,
                            target.host,
                            target.port,
                            key_path,
                            mode=adb_updater.ADB_MODE_WIRELESS,
                            tls_port=new_tls_port,
                            tls_guid=target.tls_guid,
                        )
                except adb_updater.AdbUpdateError as exc:
                    if exc.code == "adb_auth_required":
                        errors["base"] = "auth_required"
                    elif exc.code == "adb_wireless_not_found":
                        errors["base"] = "wireless_not_found"
                    else:
                        errors["base"] = "cannot_connect"
                    await _note_adb(entry, exc)
                else:
                    # Re-read live entry after awaiting so concurrent permission or setting changes are never overwritten.
                    live_entry = self.hass.config_entries.async_get_entry(entry.entry_id)
                    if live_entry is None:
                        return self.async_abort(reason="unknown_entry")
                    live_opts = live_entry.options or {}
                    live_target = adb_updater.adb_target_from_entry(live_entry)
                    live_remote = live_opts.get(adb_remote.OPTION)
                    still_enabled = bool(
                        live_opts.get("adb_update_enabled")
                        or live_opts.get("adb_recovery_enabled")
                        or (
                            isinstance(live_remote, Mapping)
                            and live_remote.get("mode") == adb_updater.ADB_MODE_WIRELESS
                        )
                    )
                    if (
                        not still_enabled
                        or live_target.host != target.host
                        or live_target.mode != adb_updater.ADB_MODE_WIRELESS
                        or live_target.tls_guid != target.tls_guid
                        or (live_opts.get("adb_key_path") or "").strip() != initial_key_opt
                    ):
                        return self.async_abort(reason="settings_changed")
                    if new_tls_port != live_target.tls_port:
                        updated = dict(live_opts)
                        if new_tls_port is not None:
                            updated["adb_tls_port"] = new_tls_port
                        else:
                            updated.pop("adb_tls_port", None)
                        self.hass.config_entries.async_update_entry(live_entry, options=updated)
                    await _note_adb(live_entry)
                    return self.async_create_entry(data={})
        return self.async_show_form(
            step_id="wireless",
            data_schema=vol.Schema(
                {
                    vol.Optional("adb_tls_port", default=cur_port_text): selector.TextSelector(),
                }
            ),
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
                    target = adb_updater.adb_target_from_entry(entry)
                    key_kwargs = {"require_pub": False} if target.mode == adb_updater.ADB_MODE_WIRELESS else {}
                    key_path, _ = await adb_updater.ensure_adb_key(
                        self.hass, options.get("adb_key_path") or None, **key_kwargs
                    )
                    async with adb_remote.paused(box):
                        await adb_updater.restart_receiver_over_adb(
                            self.hass,
                            target.host,
                            target.port,
                            key_path,
                            **adb_updater.wireless_kwargs(target),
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
    if issue_id.startswith(FREE_LIMIT):
        # One step, "I changed the automation". Home Assistant deletes the issue when it is confirmed.
        return ConfirmRepairFlow()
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
