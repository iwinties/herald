from functools import partial

from homeassistant.exceptions import ConfigEntryAuthFailed, ConfigEntryNotReady
from homeassistant.helpers import config_validation as cv
from homeassistant.helpers import device_registry as dr
from homeassistant.helpers import issue_registry as ir
from homeassistant.helpers.dispatcher import async_dispatcher_connect
from homeassistant.helpers.start import async_at_started

from .client import ApiError, HeraldClient, valid_pin
from .const import DOMAIN, PLATFORMS, SPEAKERS
from . import adb_remote, lg_wake, pages, panels, pro, push_stream, remote_actions, repairs, usage, webrtc
from .coordinator import Box, offline_warnings_enabled, remote_keys_signal
from .preview import PreviewView
from .quick_controls import QuickControls, owned_store_for
from .services import register, update_snapshots
from .speakers import Speakers
from .tile_media import TileMedia


CONFIG_SCHEMA = cv.config_entry_only_config_schema(DOMAIN)


async def async_setup(hass, config):
    hass.data[DOMAIN] = {"boxes": {}, "speakers": Speakers(hass), "lg_wake": lg_wake.LgWake(hass)}
    # The usage report needs the version later, inside the event loop, where reading a file would block.
    await hass.async_add_executor_job(usage.integration_version)
    hass.http.register_view(PreviewView())
    register(hass)
    return True


async def async_migrate_entry(hass, entry):
    if entry.version == 1:
        data = dict(entry.data)
        if "host" in data:
            data["cert_sha256"] = None
        hass.config_entries.async_update_entry(entry, data=data, version=2)
    return entry.version == 2


async def async_setup_entry(hass, entry):
    if entry.unique_id == SPEAKERS:
        entry.runtime_data = hass.data[DOMAIN]["speakers"]
        return True
    if entry.data.get("cert_sha256") is None:
        address = {k: entry.data[k] for k in ("host", "port")}
        try:
            info = await HeraldClient(hass, **address).request("GET", "info")
            pin = info.get("cert_sha256")
            if (
                info.get("app") != DOMAIN
                or info.get("api") != 2
                or not entry.unique_id
                or info.get("id") != entry.unique_id
                or not valid_pin(pin)
            ):
                raise ConfigEntryNotReady("Cannot confirm box identity")
            await HeraldClient(hass, **address, pin=pin).request("GET", "info")
        except ApiError as exc:
            raise ConfigEntryNotReady(exc.error) from None
        hass.config_entries.async_update_entry(
            entry, data={**entry.data, "cert_sha256": pin}
        )
    box = Box(hass, entry)
    await box.async_config_entry_first_refresh()
    box.snapshots = await box.store.async_load() or []
    await webrtc.restore(box)
    try:
        await box.snapshot()
    except ApiError as exc:
        if exc.requires_reauth:
            raise ConfigEntryAuthFailed("Pairing required") from None
        raise ConfigEntryNotReady(exc.error) from None
    box.register_device()
    entry.runtime_data = box
    await box.pages.async_load()
    await hass.config_entries.async_forward_entry_setups(entry, PLATFORMS)
    hass.data[DOMAIN]["boxes"][box.device_id] = box
    update_snapshots(hass)
    box.event_task = entry.async_create_background_task(
        hass, box.events(), "Herald events"
    )
    box.tile_media = TileMedia(hass, box)
    box.quick_controls = QuickControls(hass, box)
    await pro.async_sync_box_on_start(hass, box)
    await box.quick_controls.async_start()
    await box.pages.async_reconcile()
    box.adb_remote = adb_remote.setup(box)
    entry.async_on_unload(entry.add_update_listener(_options_updated))
    entry.async_on_unload(async_dispatcher_connect(
        hass, remote_keys_signal(entry.entry_id), partial(remote_actions.push_labels, box)
    ))
    remote_actions.push_labels(box)
    # The integration that knows the TV's own device may load after this one.
    entry.async_on_unload(async_at_started(hass, box.link_device))
    entry.async_on_unload(box.power.listen)
    entry.async_create_background_task(
        hass, usage.tracker(hass).async_record_setup(), "Herald usage setup"
    )
    return True


async def _options_updated(hass, entry):
    if entry.unique_id == SPEAKERS:
        return
    box = entry.runtime_data
    box.power.options_updated()
    box.link_device()
    box.async_update_listeners()
    remote_actions.push_labels(box)
    if not offline_warnings_enabled(entry):
        ir.async_delete_issue(hass, DOMAIN, box.issue_id())
    if isinstance(box.data, dict):
        # Turning ADB on makes an open overlay_missing or shortcut_off repair fixable right away.
        box._check_overlay(box.data)
        box._check_shortcut(box.data)
        box._check_tv_grants(box.data)
    await box.pages.async_options_updated()
    tour_save = getattr(box, "tours", None) and box.tours.internal_update()
    if getattr(box, "quick_controls", None) and not box.quick_controls.panels.internal_update() and not tour_save:
        await box.quick_controls.async_reload()


async def async_unload_entry(hass, entry):
    if entry.unique_id == SPEAKERS:
        return True
    if await hass.config_entries.async_unload_platforms(entry, PLATFORMS):
        box = entry.runtime_data
        ir.async_delete_issue(hass, DOMAIN, box.issue_id())
        ir.async_delete_issue(hass, DOMAIN, box.overlay_issue_id())
        ir.async_delete_issue(hass, DOMAIN, box.shortcut_issue_id())
        ir.async_delete_issue(hass, DOMAIN, box.usage_stats_issue_id())
        ir.async_delete_issue(hass, DOMAIN, box.media_listener_issue_id())
        ir.async_delete_issue(hass, DOMAIN, box.adb_issue_id())
        if box.event_task:
            box.event_task.cancel()
        # A trial needs the live receiver and its stream bindings to dismiss its own card.
        await box.async_cancel_camera_trial()
        if getattr(box, "quick_controls", None):
            await box.quick_controls.panels.stop()
            box.quick_controls.async_stop()
        if getattr(box, "adb_remote", None):
            box.adb_remote.stop()
        if getattr(box, "tours", None):
            await box.tours.stop()
        box.pages.stop()
        await box.viewing.stop()
        await webrtc.shutdown(box)
        await push_stream.shutdown(box)
        hass.data[DOMAIN]["boxes"].pop(box.device_id, None)
        update_snapshots(hass)
        return True
    return False


async def async_remove_entry(hass, entry):
    if entry.unique_id == SPEAKERS:
        return
    # A repair about a Free limit must not outlive the TVs it could be about.
    repairs.settle_free_limits(hass, gone=entry.entry_id)
    opt_out_ids = set()
    if getattr(entry, "unique_id", None):
        opt_out_ids.add(entry.unique_id)
    try:
        reg = dr.async_get(hass)
        if getattr(entry, "entry_id", None):
            for dev in dr.async_entries_for_config_entry(reg, entry.entry_id):
                opt_out_ids.add(dev.id)
        if getattr(entry, "unique_id", None):
            dev = reg.async_get_device(identifiers={(DOMAIN, entry.unique_id)})
            if dev is not None:
                opt_out_ids.add(dev.id)
    except Exception:
        pass
    await pro.async_forget_device_opt_outs(hass, opt_out_ids)
    ir.async_delete_issue(hass, DOMAIN, f"address_{entry.entry_id}")
    await webrtc.store_for(hass, entry.unique_id).async_remove()
    await pages.async_forget(hass, entry)
    store = owned_store_for(hass, entry.entry_id)
    transition = panels.journal(hass, entry.entry_id)
    try:
        unfinished = await transition.async_load()
        owned = await store.async_load()
    except Exception:
        return
    data = entry.data or {}
    if not isinstance(owned, dict):
        owned = {}
    binding = bool(unfinished or (getattr(entry, "options", None) or {}).get(panels.BINDING)
                   or owned.get("panels"))
    if unfinished:
        # Preserve cleanup intent, but drop any unconfirmed draft and its HA bindings.
        owned = {**owned, "panels": True}
        await store.async_save(owned)
        await transition.async_remove()
    has_owned = bool(binding or owned.get("chips") or owned.get("positions") or owned.get("idle") or owned.get("open_camera"))
    if not has_owned:
        await store.async_remove()
        return
    if not (data.get("host") and data.get("port") and data.get("token")):
        # Retain non-empty cleanup records when connection data is missing rather than discarding them.
        return
    client = HeraldClient(hass, data["host"], data["port"], data["token"], data.get("cert_sha256"))
    remaining_panels = False
    if binding:
        try:
            state = panels.check_state(await client.request("GET", "panels"))
            if state["publisher"] == "self":
                await client.request("DELETE", "panels", {"revision": state["revision"]})
        except (ApiError, panels.PanelError):
            remaining_panels = True
    remaining_chips: list[str] = []
    for cid in owned.get("chips") or ():
        if binding and isinstance(cid, str) and cid.startswith("qp_"):
            continue
        if isinstance(cid, str) and cid:
            try:
                await client.request("DELETE", f"chips/{cid}")
            except ApiError as exc:
                if exc.status != 404:
                    remaining_chips.append(cid)
    remaining_open_camera = None
    if owned.get("open_camera"):
        try:
            await client.request("DELETE", "cards/qc_camera")
        except ApiError as exc:
            if exc.status != 404:
                remaining_open_camera = owned.get("open_camera")
    tv_display: dict | None = None
    positions = owned.get("positions") if isinstance(owned.get("positions"), dict) else {}
    owned_idle = owned.get("idle")
    if positions or owned_idle:
        try:
            cur = await client.request("GET", "settings")
            if isinstance(cur, dict) and isinstance(cur.get("display"), dict):
                tv_display = cur["display"]
        except ApiError:
            tv_display = None
    display_patch: dict = {}
    remaining_positions: dict = {}
    if positions:
        if tv_display is None:
            remaining_positions = dict(positions)
        else:
            for key, raw_val in positions.items():
                if not isinstance(key, str):
                    continue
                if isinstance(raw_val, list) and len(raw_val) == 2 and isinstance(raw_val[0], str):
                    pos, expected = raw_val[0], raw_val[1]
                else:
                    # Legacy position-only records lack the exact value HA wrote; do not clobber TV edits.
                    continue
                tv_map = tv_display.get(key) if isinstance(tv_display.get(key), dict) else {}
                if pos in tv_map and tv_map.get(pos) == expected:
                    display_patch[key] = {pos: None}
    remaining_idle = None
    if owned_idle:
        if tv_display is None:
            remaining_idle = owned_idle
        elif isinstance(owned_idle, int) and not isinstance(owned_idle, bool):
            tv_idle = tv_display.get("hud_idle_timeout")
            if tv_idle not in (None, 0) and tv_idle == owned_idle:
                display_patch["hud_idle_timeout"] = 0
    if display_patch:
        try:
            await client.request("PUT", "settings", {"display": display_patch})
        except ApiError:
            for key in display_patch:
                if key == "hud_idle_timeout":
                    remaining_idle = owned_idle
                elif key in positions:
                    remaining_positions[key] = positions[key]
    if remaining_panels or remaining_chips or remaining_positions or remaining_idle or remaining_open_camera:
        rem_payload = {
            "chips": remaining_chips,
            "positions": remaining_positions,
            "idle": remaining_idle,
        }
        if remaining_panels:
            rem_payload["panels"] = True
        if remaining_open_camera:
            rem_payload["open_camera"] = remaining_open_camera
        await store.async_save(rem_payload)
    else:
        await store.async_remove()
