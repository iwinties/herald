import asyncio
from collections import OrderedDict
from contextlib import suppress
import logging
import random
import time
from datetime import timedelta

from homeassistant.core import callback
from homeassistant.exceptions import ConfigEntryAuthFailed, HomeAssistantError
from homeassistant.helpers import device_registry as dr
from homeassistant.helpers import entity_registry as er
from homeassistant.helpers import issue_registry as ir
from homeassistant.helpers.dispatcher import async_dispatcher_send
from homeassistant.helpers.storage import Store
from homeassistant.helpers.update_coordinator import (
    CoordinatorEntity,
    DataUpdateCoordinator,
    UpdateFailed,
)
from homeassistant.util import dt

from .client import RETRYABLE, ApiError, HeraldClient
from . import allowances, adb_remote, button_receipts, camera_actions, camera_health, const, lg_wake, move_camera, pages, pro, push_stream, remote_actions, tours, tv_power, viewing, webos_playback, webrtc
from .const import DOMAIN
from .diagnostics import receiver_status, visible_tv
from .monitor_setup import MonitorReport
from .services import update_snapshots
from .support import AudioReceipts, CameraEvents, ConnectionHealth

_LOGGER = logging.getLogger(__name__)


# Seconds between event polls while the TV cannot be reached. A TV that answers with an error gets 5 to 60 s
# instead. The longest wait plus one connect stays under the 30 s a button press remains valid.
LOST_RETRY_S = (1, 5, 10, 15)

NON_ANDROID_EDITIONS = ("tizen", "webos")


def is_non_android_edition(data):
    """True when the receiver status reports a non-Android edition (Tizen or webOS)."""
    return isinstance(data, dict) and data.get("edition") in NON_ANDROID_EDITIONS


def is_tizen_edition(data):
    """True when the receiver status reports the non-Android Samsung Tizen edition."""
    return isinstance(data, dict) and data.get("edition") == "tizen"


def offline_warnings_enabled(entry) -> bool:
    """True unless this TV's options explicitly turn offline warnings off."""
    return (getattr(entry, "options", None) or {}).get("offline_warnings_enabled") is not False


def shortcut_in_use(shortcut):
    """True while a classic shortcut mode is set or a learned remote key runs: both need the TV's service."""
    if not isinstance(shortcut, dict) or shortcut.get("paused") is True:
        return False
    active = shortcut.get("active")
    return shortcut.get("mode") not in (None, "off") or (isinstance(active, int) and active > 0)


def shortcut_signal(entry_id):
    """Dispatcher signal sent when a TV starts reporting remote_shortcut after setup."""
    return f"herald_shortcut_{entry_id}"


def remote_keys_signal(entry_id):
    return f"herald_remote_keys_{entry_id}"


SHORTCUT_PROVIDERS = ("builtin", "addon")

CARD_LIFECYCLE_STATES = ("showing", "ended", "skipped", "queued", "waiting", "hidden")
_LAST_CARD_EVENT_ONLY_KEYS = (
    "type",
    "reason",
    "media_kind",
    "media_state",
    "ms",
    "failure",
    "fallback",
    "after_first_frame",
    "button",
    "mode",
    "stream_index",
    "cell_index",
    "diagnostic_seq",
)
_LAST_CARD_MEDIA_TRANSIENT_KEYS = (
    "ms",
    "failure",
    "fallback",
    "after_first_frame",
    "stream_index",
    "cell_index",
    "diagnostic_seq",
)


def _merge_last_card_event(current, event):
    """Keep last_card lifecycle state and media stage separate across card.* events."""
    current = current if isinstance(current, dict) else {}
    kind = event.get("type")
    cid = event.get("id")
    same_id = isinstance(cid, str) and bool(cid) and current.get("id") == cid
    payload = {k: v for k, v in event.items() if k not in {"time", "seq", "camera"}}
    if kind == "card.shown":
        card = dict(payload)
        card["state"] = "showing"
        card["visible"] = True
        return card
    if kind == "card.updated":
        card = {"category": current["category"]} if same_id and isinstance(current.get("category"), str) else {}
        card.update(payload)
        card["state"] = "showing"
        card["visible"] = True
        return card
    if kind == "card.media":
        card = dict(current) if same_id else {}
        card.pop("kind", None)
        for key in _LAST_CARD_MEDIA_TRANSIENT_KEYS:
            card.pop(key, None)
        card["type"] = "card.media"
        if "kind" in payload:
            card["media_kind"] = payload["kind"]
        if "state" in payload:
            card["media_state"] = payload["state"]
        for key, value in payload.items():
            if key not in {"type", "kind", "state"}:
                card[key] = value
        lifecycle = current["state"] if same_id and current.get("state") in CARD_LIFECYCLE_STATES else "showing"
        card["state"] = lifecycle
        card["visible"] = lifecycle == "showing"
        return card
    if kind == "card.button":
        card = dict(current) if same_id else {}
        card.update(payload)
        lifecycle = current["state"] if same_id and current.get("state") in CARD_LIFECYCLE_STATES else "showing"
        card["state"] = lifecycle
        card["visible"] = lifecycle == "showing"
        return card
    if kind == "card.ended":
        card = (
            {k: current[k] for k in ("category", "media_kind", "media_state") if k in current}
            if same_id
            else {}
        )
        card.update(payload)
        card["state"] = "ended"
        card["visible"] = False
        return card
    if kind == "card.skipped":
        card = {"category": current["category"]} if same_id and isinstance(current.get("category"), str) else {}
        card.update(payload)
        card["state"] = "skipped"
        card["visible"] = False
        return card
    return payload


def _merge_last_card_status(previous, incoming, *, same_stream):
    """Derive visible from /v1/status last_card and retain matching event-only metadata."""
    if not isinstance(incoming, dict) or not incoming:
        return incoming
    merged = dict(incoming)
    state = merged.get("state")
    if isinstance(state, str) and state in CARD_LIFECYCLE_STATES:
        merged["visible"] = state == "showing"
    if (
        same_stream
        and isinstance(previous, dict)
        and isinstance(merged.get("id"), str)
        and merged["id"]
        and previous.get("id") == merged["id"]
        and previous.get("state") == merged.get("state")
    ):
        for key in _LAST_CARD_EVENT_ONLY_KEYS:
            if key in previous and key not in merged:
                merged[key] = previous[key]
    return merged


def shortcut_provider(data):
    """The service a status says runs the remote shortcut: builtin, addon, or None when it names neither.

    A shortcut without a provider is Herald's own only on a Remote shortcut edition receiver from before
    the add-on; it never counts as the add-on.
    """
    data = data if isinstance(data, dict) else {}
    shortcut = data.get("remote_shortcut")
    if not isinstance(shortcut, dict):
        return None
    provider = shortcut.get("provider")
    if provider is None and data.get("edition") == "remote_shortcut":
        return "builtin"
    return provider if provider in SHORTCUT_PROVIDERS else None


def _stored_keys(shortcut):
    keys = shortcut.get("keys")
    return isinstance(keys, int) and not isinstance(keys, bool) and keys > 0


def writable(value, parent=None):
    if isinstance(value, dict):
        return {
            k: writable(v, k)
            for k, v in value.items()
            if k not in {"ok", "revision", "builtin", "password_set", "password"}
            and not (parent == "ntfy" and k in {"token", "token_set"})
        }
    if isinstance(value, list):
        return [writable(v) for v in value]
    return value


class Box(DataUpdateCoordinator):
    def __init__(self, hass, entry):
        super().__init__(
            hass,
            logging.getLogger(__name__),
            config_entry=entry,
            name=DOMAIN,
            update_interval=timedelta(seconds=30),
        )
        self.entry = entry
        self.client = HeraldClient(
            hass,
            entry.data["host"],
            entry.data["port"],
            entry.data["token"],
            entry.data["cert_sha256"],
        )
        self.store = Store(hass, 1, f"herald.settings.{entry.unique_id}")
        self.snapshots = []
        self._live_display = None
        self._live_audio = None
        self._live_categories = None
        self.auth_failed = False
        self.event_task = None
        # Set when any request outside the event loop succeeds. The loop clears it before each poll.
        self._tv_answered = asyncio.Event()
        self.health = ConnectionHealth()
        self.button_receipts = button_receipts.ButtonReceipts()
        self._probe_task = None
        self._allowance_task = None
        self.camera_events = CameraEvents()
        self.camera_controls = camera_actions.CameraControls()
        self.cameras = move_camera.Shown()
        self.camera_cards = OrderedDict()
        self.camera_prepare = None
        self.last_camera_test = None
        self.camera_trial = None
        self.probe_report = {}
        self.monitor_report = MonitorReport()
        self.audio_receipts = AudioReceipts()
        self.snapshot_lock = asyncio.Lock()
        self.unreachable_since = None
        self.shortcut_off_since = None
        self.adb_restart = None
        self._adb_restart_at = None
        self._adb_restart_task = None
        self.adb_remote = adb_remote.Monitor(self)
        self.power = tv_power.TvPower(self)
        self.webrtc = webrtc.tokens()
        self.webrtc_stats = webrtc.stats()
        self.webrtc_store = webrtc.store_for(hass, entry.unique_id)
        self.webrtc_tasks = set()
        self.event_stream = None
        self.webrtc_closed = False
        push_stream.ensure(self)
        self.webos_playback = webos_playback.PlaybackHistory()
        self.last_receiver_diagnostics = None
        self.last_receiver_diagnostics_at = None
        self.last_receiver_diagnostics_stream = None
        if hasattr(entry, "async_on_unload"):
            entry.async_on_unload(self.clear_receiver_diagnostics)
        self.quick_controls = None
        self.tile_media = None
        self.remote_keys = None
        self._remote_keys_task = None
        # What the last status said about remote keys and the shortcut (PLAN-20261215-remote-keys-addon T06).
        # None until the first status, so setup's own first look is not a change.
        self._remote_keys_capable = None
        self._shortcut_reported = None
        self._last_shortcut_provider = None
        self._shortcut_provider_seq = 0
        # True once this provider's shortcut was seen enabled and bound since it last appeared.
        self._shortcut_seen_bound = False
        self._shortcut_seen_bound_seq = 0
        # The provider whose time off shortcut_off_since counts and whose repair the issue offers.
        self._shortcut_off_provider = None
        # Remote keys belong to one (provider, generation). The generation moves on whenever the capability
        # or the provider changes; every fetch is numbered, so a reply from an older generation, or one older
        # than the reply already kept, is dropped. Entities stay unavailable until the current generation's
        # keys are in.
        self._remote_keys_owner = None
        self._remote_keys_owner_seq = 0
        self._remote_keys_generation = 0
        self._remote_keys_fetches = 0
        self._remote_keys_kept_fetch = 0
        self._remote_keys_reconciled = None
        # What the TV's Remote keys screen last got as text for Home Assistant's actions; None sends it again.
        self.remote_labels_sent = None
        self.remote_labels_lock = asyncio.Lock()
        # Monotonic status read ordering: a slower concurrent status fetch never regresses a newer one.
        self._status_seq = 0
        self._applied_status_seq = 0
        self._last_card_seq = (None, 0)
        self.tv_apps = []
        self._tv_apps_at = 0.0
        self._tv_apps_task = None
        self._last_pro = None
        self.viewing = viewing.Publisher(self)
        self.tours = tours.Tours(self)
        self.pages = pages.Pages(self)

    def clear_receiver_diagnostics(self):
        self.last_receiver_diagnostics = None
        self.last_receiver_diagnostics_at = None
        self.last_receiver_diagnostics_stream = None

    async def async_cancel_camera_trial(self):
        trial = self.camera_trial
        if trial is not None:
            trial.cancel()
            await asyncio.gather(trial, return_exceptions=True)

    async def async_shutdown(self):
        await self.async_cancel_camera_trial()
        self.clear_receiver_diagnostics()
        webos_playback.reset_box(self)
        await super().async_shutdown()

    @staticmethod
    def _categories_map(raw):
        if isinstance(raw, dict):
            return {
                k: dict(v)
                for k, v in raw.items()
                if isinstance(k, str) and isinstance(v, dict)
            }
        if isinstance(raw, list):
            return {
                row["id"]: dict(row)
                for row in raw
                if isinstance(row, dict) and isinstance(row.get("id"), str)
            }
        return {}

    @property
    def display(self):
        if self._live_display is not None:
            return self._live_display
        return (self.snapshots[-1]["settings"].get("display") if self.snapshots else None) or {}

    @property
    def audio(self):
        if self._live_audio is not None:
            return self._live_audio
        val = self.snapshots[-1]["settings"].get("audio") if self.snapshots else None
        return val if isinstance(val, dict) else {}

    @property
    def categories(self):
        if self._live_categories is not None:
            return self._live_categories
        raw = self.snapshots[-1]["settings"].get("categories") if self.snapshots else None
        return self._categories_map(raw)

    def set_live_display(self, display):
        if isinstance(display, dict):
            self._live_display = dict(display)

    @property
    def custom_look_ids(self) -> frozenset[str]:
        looks = (self.snapshots[-1]["settings"].get("looks") if self.snapshots else None) or []
        return frozenset(
            item["id"]
            for item in looks
            if isinstance(item, dict) and isinstance(item.get("id"), str)
        )

    def issue_id(self):
        return f"not_receiving_{self.entry.entry_id}"

    def adb_issue_id(self):
        return f"adb_unavailable_{self.entry.entry_id}"

    async def async_note_adb(self, exc=None):
        """Record an ADB outcome: success clears adb_unavailable; ADB refused or unauthorized on a TV still on the network raises it."""
        from . import adb_updater

        if exc is None or is_non_android_edition(self.data):
            ir.async_delete_issue(self.hass, DOMAIN, self.adb_issue_id())
            return
        options = self.entry.options or {}
        if (
            not isinstance(exc, adb_updater.AdbUpdateError)
            or exc.code not in ("adb_auth_required", "adb_connect_failed", "adb_wireless_not_found")
            or not options.get("adb_update_enabled")
        ):
            return
        try:
            target = adb_updater.adb_target_from_entry(self.entry)
            if target.mode == adb_updater.ADB_MODE_WIRELESS:
                herald_port = int(self.entry.data.get("port") or const.PORT)
                if target.tls_port is not None:
                    reach = await adb_updater.probe_tcp(self.entry.data["host"], target.tls_port)
                    if reach == "unreachable":
                        reach = await adb_updater.probe_tcp(self.entry.data["host"], herald_port)
                else:
                    reach = await adb_updater.probe_tcp(self.entry.data["host"], herald_port)
            else:
                reach = await adb_updater.probe_tcp(self.entry.data["host"], target.port)
            if reach == "unreachable":
                return
            ir.async_create_issue(
                self.hass,
                DOMAIN,
                self.adb_issue_id(),
                is_fixable=True,
                is_persistent=False,
                severity=ir.IssueSeverity.WARNING,
                translation_key="adb_unavailable",
                translation_placeholders={"name": self.entry.title},
                data={"entry_id": self.entry.entry_id},
            )
        except Exception:
            _LOGGER.debug(
                "Herald on %s: could not record ADB status",
                self.entry.title,
                exc_info=True,
            )

    def adb_restart_setup(self):
        """The ADB target and key path Herald may restart this TV with right now, or None."""
        from . import adb_updater

        entry = self.hass.config_entries.async_get_entry(self.entry.entry_id)
        options = getattr(entry, "options", None) or {}
        if (
            getattr(entry, "runtime_data", None) is not self
            or is_non_android_edition(self.data)
            or not options.get("adb_update_enabled")
            or not options.get("adb_restart_enabled", True)
        ):
            return None
        return adb_updater.adb_target_from_entry(entry), options.get("adb_key_path") or None

    def _maybe_restart_over_adb(self, now):
        """Ask an unreachable TV to start Herald again over ADB (PLAN-20261209-reliability-pack T03)."""
        setup = self.adb_restart_setup()
        if setup is None:
            return
        if (self.data or {}).get("screen_on") is not True or self.unreachable_since is None:
            return
        if now - self.unreachable_since < const.ADB_RESTART_AFTER:
            return
        if self._adb_restart_task is not None and not self._adb_restart_task.done():
            return
        if self._adb_restart_at is not None and now - self._adb_restart_at < const.ADB_RESTART_EVERY:
            return
        self._adb_restart_at = now
        self._adb_restart_task = self.hass.async_create_background_task(
            self._restart_over_adb(setup), "herald adb restart"
        )

    async def _restart_over_adb(self, setup):
        from . import adb_updater

        def still_allowed():
            return self.adb_restart_setup() == setup

        target, key_opt = setup
        try:
            if not still_allowed():
                return
            key_kwargs = {"require_pub": False} if target.mode == adb_updater.ADB_MODE_WIRELESS else {}
            key_path, _ = await adb_updater.ensure_adb_key(self.hass, key_opt, **key_kwargs)
            if not still_allowed():
                return
            result = await adb_updater.restart_receiver_over_adb(
                self.hass,
                target.host,
                target.port,
                key_path,
                still_allowed=still_allowed,
                **adb_updater.wireless_kwargs(target),
            )
            if result == "not_allowed":
                return
        except adb_updater.AdbUpdateError as exc:
            result = "failed"
            _LOGGER.warning("Herald on %s: ADB restart failed (%s)", self.entry.title, exc.code)
            await self.async_note_adb(exc)
        except Exception:  # never let a background restart raise
            result = "failed"
            _LOGGER.warning("Herald on %s: ADB restart failed", self.entry.title)
        else:
            await self.async_note_adb()
            _LOGGER.info("Herald on %s: asked Herald to start again over ADB (%s)", self.entry.title, result)
        self.adb_restart = {"at": dt.utcnow().isoformat(), "result": result}

    def shortcut_issue_id(self):
        return f"shortcut_off_{self.entry.entry_id}"

    def _begin_status_read(self):
        self._status_seq += 1
        return self._status_seq

    def _apply_status(self, seq, data):
        if seq > self._applied_status_seq:
            self._applied_status_seq = seq
            if data.get("diagnostics_v1") is not True:
                self.clear_receiver_diagnostics()
            elif (
                self.last_receiver_diagnostics_stream is not None
                and isinstance(data.get("stream"), str)
                and data.get("stream") != self.last_receiver_diagnostics_stream
            ):
                self.clear_receiver_diagnostics()
            self._track_remote_capability(data, seq)
            self._check_shortcut(data)
            # Include manual probes and in-place TV upgrades with no license event.
            previous = self.data if isinstance(self.data, dict) else {}
            same_stream = previous.get("stream") == data.get("stream")
            if (
                same_stream
                and self._last_card_seq[0] is not None
                and self._last_card_seq[0] == data.get("stream")
                and type(data.get("event_seq")) is int
                and data["event_seq"] < self._last_card_seq[1]
                and "last_card" in previous
            ):
                data["last_card"] = previous["last_card"]
            elif "last_card" in data:
                data["last_card"] = _merge_last_card_status(
                    previous.get("last_card"), data.get("last_card"), same_stream=same_stream
                )
            changed = ("allowances_v1" in previous) != ("allowances_v1" in data) or (
                previous.get("allowances_v1") != data.get("allowances_v1")
            )
            try:
                allowances.resolve(data)
            except allowances.RefreshRequired:
                if self.quick_controls:
                    self.quick_controls.suspend_limits()
                return True
            if "pro" in data:
                observed = data["pro"] is True
                if self._last_pro is not None and observed != self._last_pro:
                    # Not eager: both read self.data, which holds this status only after the caller stored it.
                    self.hass.async_create_task(self._reconcile_observed_tier(), eager_start=False)
                elif previous and changed and self.quick_controls:
                    self.hass.async_create_task(self.quick_controls.async_reload(), eager_start=False)
                self._last_pro = observed
            return True
        # An older concurrent status read finished after a newer one: keep self.data on the newer status,
        # but honor any intervening removal, provider switch or capability drop that occurred after the
        # positive bind or key-generation evidence the newer status inherited.
        shortcut = data.get("remote_shortcut")
        reported = isinstance(shortcut, dict)
        provider = shortcut.get("provider") if reported else None
        capable = data.get("remote_keys_v1") is True
        coherent_shortcut = reported and (provider != "addon" or capable)
        effective_provider = provider if coherent_shortcut else None
        if (
            (not coherent_shortcut or effective_provider != self._last_shortcut_provider)
            and seq > self._shortcut_seen_bound_seq
            and seq > self._shortcut_provider_seq
        ):
            self._shortcut_seen_bound = False
            self._shortcut_seen_bound_seq = 0
            self._shortcut_provider_seq = self._applied_status_seq
            self.shortcut_off_since = None
            ir.async_delete_issue(self.hass, DOMAIN, self.shortcut_issue_id())
            if isinstance(self.data, dict):
                self._check_shortcut(self.data)
        if (capable, provider) != self._remote_keys_owner and seq > self._remote_keys_owner_seq:
            self._remote_keys_owner_seq = self._applied_status_seq
            self._remote_keys_generation += 1
            self.remote_keys = self.remote_labels_sent = None
            async_dispatcher_send(self.hass, remote_keys_signal(self.entry.entry_id))
            if self._remote_keys_capable:
                self._remote_keys_task = self.hass.async_create_task(
                    self.async_refresh_remote_keys(force=True)
                )
        return False

    def _track_remote_capability(self, data, seq=None):
        """Follow remote keys and the remote shortcut appearing, going away and changing provider.

        Runs once per fresh status, before _check_shortcut (which reads _shortcut_seen_bound) and
        before self.data holds the new status (PLAN-20261215-remote-keys-addon T06).
        """
        shortcut = data.get("remote_shortcut")
        reported = isinstance(shortcut, dict)
        provider = shortcut.get("provider") if reported else None
        capable = data.get("remote_keys_v1") is True
        coherent_shortcut = reported and (provider != "addon" or capable)
        effective_provider = provider if coherent_shortcut else None
        was_reported = self._shortcut_reported
        if not coherent_shortcut or effective_provider != self._last_shortcut_provider:
            # A new, returning, capability-dropped or different provider must be seen bound again
            # before its default mode or ADB repair counts.
            self._shortcut_seen_bound = False
            self._shortcut_seen_bound_seq = 0
            if seq is not None:
                self._shortcut_provider_seq = seq
            self.shortcut_off_since = None
            ir.async_delete_issue(self.hass, DOMAIN, self.shortcut_issue_id())
        if coherent_shortcut and shortcut.get("enabled") is True and shortcut.get("bound") is True:
            self._shortcut_seen_bound = True
            if seq is not None and seq > self._shortcut_seen_bound_seq:
                self._shortcut_seen_bound_seq = seq
        self._shortcut_reported = reported
        self._last_shortcut_provider = effective_provider
        self._remote_keys_capable = capable
        owner = (capable, provider)
        if owner != self._remote_keys_owner:
            # Capability lost or back, or another provider: a new generation. Replies still on their way
            # belong to the old one and are dropped; entities wait for this generation's keys.
            self._remote_keys_owner = owner
            if seq is not None:
                self._remote_keys_owner_seq = seq
            self._remote_keys_generation += 1
            self.remote_keys = self.remote_labels_sent = None
            async_dispatcher_send(self.hass, remote_keys_signal(self.entry.entry_id))
            if capable:
                self._remote_keys_task = self.hass.async_create_task(
                    self.async_refresh_remote_keys(force=True)
                )
        elif (
            capable
            and self._remote_keys_reconciled != self._remote_keys_generation
            and (self._remote_keys_task is None or self._remote_keys_task.done())
        ):
            # The generation's fetch failed: try again with this status.
            self._remote_keys_task = self.hass.async_create_task(
                self.async_refresh_remote_keys(force=True)
            )
        if reported and was_reported is not True:
            async_dispatcher_send(self.hass, shortcut_signal(self.entry.entry_id))

    @property
    def remote_keys_ready(self):
        """The TV offers remote keys and the keys of the current provider and generation are in."""
        return (
            (self.data or {}).get("remote_keys_v1") is True
            and self._remote_keys_capable is True
            and self._remote_keys_reconciled == self._remote_keys_generation
        )

    def _shortcut_needs_service(self, shortcut):
        """A set-up shortcut mode or learned key needs the service (for raising an alert)."""
        in_use = shortcut_in_use(shortcut)
        if (
            in_use
            and shortcut.get("provider") == "addon"
            and not self._shortcut_seen_bound
            and not _stored_keys(shortcut)
        ):
            # A Herald Remote Keys add-on never seen on, with no learned keys, still waits for the person to turn
            # it on in Accessibility (its consent screen). Its default mode alone raises no alert.
            return False
        return in_use

    def _shortcut_may_enable_over_adb(self, shortcut, data=None):
        """Whether Home Assistant may enable this shortcut provider over ADB.

        Saved keys belong to Herald and can survive a provider switch or add-on reinstall, so they may raise
        an informational shortcut_off prompt but never authorize first-time ADB enablement of an add-on that
        has not been observed coherently capable and bound (affirmative consent in Herald Remote Keys Setup).
        """
        if not self._shortcut_needs_service(shortcut):
            return False
        if shortcut.get("provider") == "addon":
            if not self._shortcut_seen_bound:
                return False
            if data is not None and data.get("remote_keys_v1") is not True:
                return False
        return True

    def shortcut_fixable(self, data):
        """Whether this TV's options allow Home Assistant to turn the shortcut on over ADB."""
        if is_non_android_edition(data):
            return False
        options = self.entry.options or {}
        # Play TVs never take APK updates over ADB; their repair-only ADB recovery option allows just this fix.
        return bool(
            (options.get("adb_update_enabled") and options.get("adb_restart_enabled", True))
            if (data or {}).get("edition") != "play"
            else options.get("adb_recovery_enabled")
        )

    def shortcut_repair_refusal(self, provider):
        """Why the shortcut_off repair for provider must not use ADB now, or None when it may.

        Judged on the status this coordinator holds now, so call it right after a refresh and again just
        before ADB: the TV can switch provider, and the person can turn recovery off, while a repair is open.
        """
        data = self.data if self.last_update_success and isinstance(self.data, dict) else None
        if data is None:
            return "no_status"
        live = shortcut_provider(data)
        if live is None:
            return "unknown_provider"
        if live != provider:
            return "provider_changed"
        if not self.shortcut_fixable(data):
            return "recovery_off"
        if not self._shortcut_may_enable_over_adb(data.get("remote_shortcut"), data):
            return "not_needed"
        return None

    def _check_shortcut(self, data):
        """Raise shortcut_off after SHORTCUT_OFF_AFTER s of a set-up shortcut or learned key being off while the TV is on."""
        shortcut = data.get("remote_shortcut")
        provider = shortcut_provider(data)
        if provider != self._shortcut_off_provider:
            # Time off and an open repair belong to one service: start over for another one.
            self._shortcut_off_provider = provider
            self.shortcut_off_since = None
            ir.async_delete_issue(self.hass, DOMAIN, self.shortcut_issue_id())
        addon_missing_capability = provider == "addon" and data.get("remote_keys_v1") is not True
        healthy = (
            addon_missing_capability
            or not self._shortcut_needs_service(shortcut)
            or (shortcut.get("enabled") is True and shortcut.get("bound") is True)
        )
        if healthy:
            self.shortcut_off_since = None
            ir.async_delete_issue(self.hass, DOMAIN, self.shortcut_issue_id())
            return
        if data.get("screen_on") is not True:
            return
        now = time.monotonic()
        if self.shortcut_off_since is None:
            self.shortcut_off_since = now
        if now - self.shortcut_off_since < const.SHORTCUT_OFF_AFTER:
            return
        # A repair turns on exactly the service named here; without a known one (or add-on consent) it stays informational.
        fixable = (
            provider is not None
            and self.shortcut_fixable(data)
            and self._shortcut_may_enable_over_adb(shortcut, data)
        )
        ir.async_create_issue(
            self.hass,
            DOMAIN,
            self.shortcut_issue_id(),
            is_fixable=fixable,
            is_persistent=False,
            severity=ir.IssueSeverity.WARNING,
            # hassfest allows a description or a fix flow per translation key, not both.
            translation_key="shortcut_off_fix" if fixable else "shortcut_off",
            translation_placeholders={"name": self.entry.title},
            data={"entry_id": self.entry.entry_id, "provider": provider},
        )

    def overlay_issue_id(self):
        return f"overlay_missing_{self.entry.entry_id}"

    def _check_overlay(self, data):
        """Raise overlay_missing while the TV reports no overlay permission (Fire TV has no setting for it)."""
        if not isinstance(data, dict) or is_non_android_edition(data) or data.get("overlay_allowed") is not False:
            ir.async_delete_issue(self.hass, DOMAIN, self.overlay_issue_id())
            return
        fixable = bool((self.entry.options or {}).get("adb_update_enabled"))
        ir.async_create_issue(
            self.hass,
            DOMAIN,
            self.overlay_issue_id(),
            is_fixable=fixable,
            is_persistent=False,
            severity=ir.IssueSeverity.WARNING,
            translation_key="overlay_missing_fix" if fixable else "overlay_missing",
            translation_placeholders={"name": self.entry.title},
            data={"entry_id": self.entry.entry_id},
        )

    def usage_stats_issue_id(self):
        return f"usage_stats_missing_{self.entry.entry_id}"

    def media_listener_issue_id(self):
        return f"media_listener_missing_{self.entry.entry_id}"

    def _check_tv_grants(self, data):
        """Raise opt-in ADB-fixable repairs for TV state grants on editions that declare TV state."""
        options = self.entry.options or {}
        eligible = (
            isinstance(data, dict)
            and not is_non_android_edition(data)
            and data.get("tv_state_v1") is True
            and data.get("edition") != "play"
            and bool(options.get("adb_update_enabled"))
            and isinstance(data.get("tv"), dict)
        )
        tv = data.get("tv") if eligible else {}
        if eligible and tv.get("usage_stats_supported") is True and tv.get("usage_stats_allowed") is False:
            ir.async_create_issue(
                self.hass,
                DOMAIN,
                self.usage_stats_issue_id(),
                is_fixable=True,
                is_persistent=False,
                severity=ir.IssueSeverity.WARNING,
                translation_key="usage_stats_missing",
                translation_placeholders={"name": self.entry.title},
                data={"entry_id": self.entry.entry_id},
            )
        else:
            ir.async_delete_issue(self.hass, DOMAIN, self.usage_stats_issue_id())
        if (
            eligible
            and tv.get("notification_listener_supported") is True
            and tv.get("notification_listener_connected") is False
            and tv.get("notification_listener_allowed") is not True
        ):
            ir.async_create_issue(
                self.hass,
                DOMAIN,
                self.media_listener_issue_id(),
                is_fixable=True,
                is_persistent=False,
                severity=ir.IssueSeverity.WARNING,
                translation_key="media_listener_missing",
                translation_placeholders={"name": self.entry.title},
                data={"entry_id": self.entry.entry_id},
            )
        else:
            ir.async_delete_issue(self.hass, DOMAIN, self.media_listener_issue_id())

    async def async_refresh_allowances(self):
        """One shared status read. It cannot initiate ADB repair, restart or a write retry."""
        if self._allowance_task is None or self._allowance_task.done():
            self._allowance_task = self.hass.async_create_task(self._read_allowances())
        return await asyncio.shield(self._allowance_task)

    async def _read_allowances(self):
        seq = self._begin_status_read()
        try:
            async with asyncio.timeout(3):
                snapshot = await self.request("GET", "status")
        except (ApiError, TimeoutError, OSError):
            return False
        if (self.hass.data[DOMAIN]["boxes"].get(self.device_id) is not self
                or not isinstance(snapshot, dict)
                or "allowances_v1" in (self.data or {}) and "allowances_v1" not in snapshot):
            return False
        if self._apply_status(seq, snapshot):
            self.async_set_updated_data(snapshot)
        return allowances.usable(self)

    @callback
    def note_tv(self, values):
        """Show what the TV just confirmed. The next status check replaces it."""
        tv = self.data.get("tv")
        self.data = {**self.data, "tv": {**(tv if isinstance(tv, dict) else {}), **values}}
        self.async_update_listeners()

    async def probe_connection(self):
        """Share concurrent checks. A cancelled automation cannot cancel another check."""
        if self._probe_task is None or self._probe_task.done():
            self._probe_task = self.hass.async_create_task(self._probe_status())
        return await asyncio.shield(self._probe_task)

    async def _probe_status(self):
        # Only replay this read. Do not run the ADB recovery path on a manual probe.
        start = time.monotonic()
        for attempt in range(2):
            if self.hass.data[DOMAIN]["boxes"].get(self.device_id) is not self:
                raise ApiError(error="TV unloaded")
            attempt_start = time.monotonic()
            seq = self._begin_status_read()
            try:
                async with asyncio.timeout(3):
                    data = await self.request("GET", "status")
            except TimeoutError:
                failure = ApiError(error="connection timed out")
                self.health.observe("status", attempt_start, failure)
            except ApiError as exc:
                failure = exc
            else:
                if self.hass.data[DOMAIN]["boxes"].get(self.device_id) is not self:
                    raise ApiError(error="TV unloaded")
                if self.auth_failed:
                    raise ApiError(401, "unauthorized")
                self.health.status_at = time.monotonic()
                self.probe_report = receiver_status(data)
                # Reconcile capability, consent and shortcut state on every fresh probe status (whether
                # the previous refresh failed or succeeded), preserving ordering against concurrent reads.
                if self._apply_status(seq, data):
                    self.async_set_updated_data(data)
                self.unreachable_since = None
                ir.async_delete_issue(self.hass, DOMAIN, self.issue_id())
                return round((time.monotonic() - start) * 1000), attempt + 1
            if attempt or failure.status or failure.error not in RETRYABLE:
                raise failure
            await asyncio.sleep(0.25)

    async def request(self, method, path, *args, **kwargs):
        if self.auth_failed:
            raise ApiError(401, "unauthorized")
        started = time.monotonic()
        self.client.offline = getattr(self, "last_update_success", True) is False
        try:
            result = await self.client.request(method, path, *args, **kwargs)
            if method == "GET" and path == "status" and isinstance(result, dict):
                self.monitor_report.observe(result)
                self.health.screen(result.get("screen_on"), result.get("screen_changed_s"))
            self.health.observe(path, started)
            if asyncio.current_task() is not self.event_task:
                self._tv_answered.set()
            return result
        except ApiError as exc:
            self.health.observe(path, started, exc)
            if exc.requires_reauth and not self.auth_failed:
                self.auth_failed = True
                self.clear_receiver_diagnostics()
                if self.event_task and self.event_task is not asyncio.current_task():
                    self.event_task.cancel()
                # Without pairing no answer, close or retirement can reach this integration.
                webrtc.close_all(self)
                push_stream.close_all(self)
                webos_playback.clear_attempts(self)
                # HA handles ConfigEntryAuthFailed during setup. A loaded entry
                # can also lose auth in an action or long poll, outside refresh.
                if self.event_task is not None:
                    self.update_interval = None
                    self.entry.async_start_reauth(self.hass)
            raise

    async def _async_update_data(self):
        seq = self._begin_status_read()
        try:
            data = await self.request("GET", "status")
            self.health.status_at = time.monotonic()
            self.unreachable_since = None
            ir.async_delete_issue(self.hass, DOMAIN, self.issue_id())
            await lg_wake.get(self.hass).async_note(self.entry, data)
            if not self._apply_status(seq, data):
                # A newer concurrent status read (such as probe_connection) already applied: keep it.
                if isinstance(self.data, dict):
                    return self.data
            self._check_overlay(data)
            self._check_tv_grants(data)
            if is_non_android_edition(data) or not (self.entry.options or {}).get("adb_update_enabled"):
                ir.async_delete_issue(self.hass, DOMAIN, self.adb_issue_id())
            if (
                data.get("tv_control_v1") is True
                and (not self.tv_apps or (time.monotonic() - self._tv_apps_at) >= 300.0)
                and (self._tv_apps_task is None or self._tv_apps_task.done())
            ):
                self._tv_apps_task = self.hass.async_create_task(
                    self.async_refresh_tv_apps(force=True)
                )
            return data
        except ApiError as exc:
            if exc.requires_reauth and self.event_task is None:
                raise ConfigEntryAuthFailed("Pairing required") from None
            if not exc.requires_reauth and seq < self._applied_status_seq and isinstance(self.data, dict):
                # A newer concurrent status read (such as probe_connection) already succeeded after this
                # request started: keep the newer status and do not mark the TV unreachable.
                return self.data
            now = time.monotonic()
            if self.unreachable_since is None:
                self.unreachable_since = now
            self._maybe_restart_over_adb(now)
            # An LG TV that is on but not answering: ask the LG webOS TV integration to open Herald quietly.
            await lg_wake.get(self.hass).async_maybe(self.entry)
            if (
                offline_warnings_enabled(self.entry)
                and now - self.unreachable_since >= const.NOT_RECEIVING_AFTER
                and (self.data or {}).get("screen_on") is True
            ):
                edition = (self.data or {}).get("edition")
                not_receiving_key = (
                    "not_receiving_webos"
                    if edition == "webos"
                    else "not_receiving_tizen"
                    if edition == "tizen"
                    else "not_receiving"
                )
                ir.async_create_issue(
                    self.hass,
                    DOMAIN,
                    self.issue_id(),
                    is_fixable=True,
                    is_persistent=False,
                    severity=ir.IssueSeverity.WARNING,
                    translation_key=not_receiving_key,
                    translation_placeholders={"name": self.entry.title},
                    data={"entry_id": self.entry.entry_id},
                )
            raise UpdateFailed(exc.error) from None

    async def async_refresh_remote_keys(self, *, force: bool = False):
        if force or (self.data or {}).get("remote_keys_v1") is True:
            self._remote_keys_fetches += 1
            fetch = (self._last_shortcut_provider, self._remote_keys_generation, self._remote_keys_fetches)
            try:
                keys = await self.request("GET", "remote_keys")
            except ApiError as exc:
                _LOGGER.debug(
                    "Herald on %s: remote keys fetch failed (%s)",
                    self.entry.title,
                    exc.error,
                )
            else:
                if not self._remote_keys_current(*fetch):
                    _LOGGER.debug("Herald on %s: dropped an out-of-date remote keys reply", self.entry.title)
                    return
                self.remote_keys = keys
                self._remote_keys_reconciled = fetch[1]
                self._remote_keys_kept_fetch = fetch[2]
        async_dispatcher_send(self.hass, remote_keys_signal(self.entry.entry_id))

    def _remote_keys_current(self, provider, generation, number):
        """A reply may be kept: same provider and generation as now, and newer than the reply already kept."""
        return (
            self._remote_keys_capable is not False
            and (provider, generation) == (self._last_shortcut_provider, self._remote_keys_generation)
            and (self._remote_keys_reconciled != generation or number > self._remote_keys_kept_fetch)
        )

    async def async_refresh_tv_apps(self, *, force: bool = False):
        if not force:
            if (self.data or {}).get("tv_control_v1") is not True:
                return
            if self.tv_apps and (time.monotonic() - self._tv_apps_at) < 300.0:
                return
        try:
            reply = await self.request("GET", "tv/apps")
        except ApiError as exc:
            _LOGGER.debug(
                "Herald on %s: TV apps fetch failed (%s)",
                self.entry.title,
                exc.error,
            )
            return
        raw = reply.get("apps") if isinstance(reply, dict) else None
        if isinstance(raw, list):
            self.tv_apps = [
                row
                for row in raw
                if isinstance(row, dict)
                and isinstance(row.get("package"), str)
                and isinstance(row.get("label"), str)
            ]
            self._tv_apps_at = time.monotonic()
            remote_actions.push_labels(self)  # A key that opens an app is named after it.
            self.async_update_listeners()

    async def snapshot(self):
        async with self.snapshot_lock:
            settings = writable(await self.request("GET", "settings"))
            if isinstance(settings.get("display"), dict):
                self._live_display = dict(settings["display"])
            if isinstance(settings.get("audio"), dict):
                self._live_audio = dict(settings["audio"])
            if isinstance(settings.get("categories"), (list, dict)):
                self._live_categories = self._categories_map(settings["categories"])
            if self.snapshots and self.snapshots[-1]["settings"] == settings:
                return
            match = next(
                (row for row in self.snapshots if row["settings"] == settings), None
            )
            row = match or {"id": dt.utcnow().isoformat(), "settings": settings}
            snapshots = ([old for old in self.snapshots if old is not match] + [row])[
                -3:
            ]
            await self.store.async_save(snapshots)
            self.snapshots = snapshots
            update_snapshots(self.hass)

    async def _wait_for_tv(self, seconds, pause):
        """Wait out a lost connection. True when an answer to any other request ended the wait, after the pause."""
        # TVs that lost power or Wi-Fi together must not all be polled in the same instant.
        seconds *= random.uniform(0.75, 1)
        pause = min(seconds, pause)
        await asyncio.sleep(pause)
        with suppress(TimeoutError):
            async with asyncio.timeout(seconds - pause):
                return await self._tv_answered.wait()
        return False

    async def events(self):
        cursor, stream = self.data["event_seq"], self.data["stream"]
        self.event_stream = stream
        delay = 5
        lost, pause = 0, LOST_RETRY_S[0]
        recovering = False
        # Camera sessions are reconciled here only, one at a time, after a gap, a restart or a recovery,
        # for the receiver run this loop follows; a failed reconcile stays due and is retried.
        reconcile_due = False
        last_dirty_retry = 0.0
        pro_retry_at = 0.0
        while not self.auth_failed:
            try:
                self._tv_answered.clear()
                # After an outage, first ask only for what happened meanwhile. A press that comes later is a new one.
                batch = await self.request("GET", "events", after=cursor, wait=0 if recovering else 25)
                self.health.events_at = time.monotonic()
                if batch["stream"] != stream or batch["gap"] or batch["reset"]:
                    if self.camera_trial is not None:
                        self.camera_trial.cancel()
                    restarted = batch["stream"] != stream
                    if restarted or batch["reset"]:
                        self._last_card_seq = (None, 0)
                    offered = dict(self.camera_controls.active) if restarted else {}
                    fresh = await self._async_update_data()
                    # Before anything else changes: when this fails, the next poll finds the restart again.
                    on_tv = (await self.request("GET", "cards"))["cards"] if offered else []
                    for name, occurred in (
                        ("receiver_restarts", restarted),
                        ("gaps", batch["gap"]),
                        ("resets", batch["reset"]),
                    ):
                        if occurred:
                            self.health.counts[name] += 1
                    self.health.resync_at = time.monotonic()
                    self.async_set_updated_data(fresh)
                    cursor, stream = fresh["event_seq"], fresh["stream"]
                    self.event_stream = stream
                    if restarted:
                        self.health.restarted()
                        self.camera_events = CameraEvents()
                        self.camera_controls.receiver_restarted(offered, on_tv)
                        self.button_receipts = button_receipts.ButtonReceipts()
                        self.clear_receiver_diagnostics()
                        # A restarted receiver has no players: no close event will come for them.
                        # Requests it accepted since starting keep their tokens; reconcile finds them.
                        webrtc.receiver_restarted(self)
                        push_stream.receiver_restarted(self)
                        webos_playback.clear_attempts(self)
                        # A new receiver run (or this integration's first look at it) forgot every card,
                        # monitor and HUD definition: automations can set them up again.
                        self.hass.bus.async_fire(
                            "herald_event",
                            {"type": "receiver.started", "device_id": self.device_id, "entry_id": self.entry.entry_id},
                        )
                        if fresh.get("tv_control_v1") is True:
                            await self.async_refresh_tv_apps(force=True)
                        if self.quick_controls:
                            self.quick_controls.on_card_ended(None)
                            if not self.quick_controls.panels.managed:
                                await self.quick_controls.async_sync_all(force=True)
                        if self.tile_media:
                            self.tile_media.refresh()
                        # An updated TV app may show labels now.
                        self.remote_labels_sent = None
                        remote_actions.push_labels(self)
                    else:
                        self.camera_events.pending.clear()
                        webos_playback.clear_attempts(self)
                    reconcile_due = True
                else:
                    for event in batch["events"]:
                        # After an outage, reconcile the live panel below. Never replay a
                        # held press or an expired selection from the disconnected interval.
                        if recovering and (event["type"] == "panel.requested" or
                                           event["type"] == "chip.button" and "generation" in event):
                            continue
                        await self.process_event(event, recovering=recovering)
                        if event["type"].startswith("card.") and type(event.get("seq")) is int:
                            self._last_card_seq = (stream, event["seq"])
                        cursor = event["seq"]
                    cursor = batch["seq"]
                if recovering:
                    self.health.counts["recoveries"] += 1
                    self.health.recovery_at = time.monotonic()
                    recovering = False
                    # A request whose reply was lost meanwhile may or may not have reached the TV.
                    reconcile_due = True
                if reconcile_due:
                    await webrtc.reconcile(self)
                    await push_stream.reconcile(self)
                    pro_retry = await pro.async_reconcile_box(self.hass, self)
                    pro_retry_at = (time.monotonic() + 30.0) if pro_retry else 0.0
                    if self.quick_controls:
                        await self.quick_controls.panels.reconnect()
                        await self.quick_controls.async_retry_dirty()
                        last_dirty_retry = time.monotonic()
                    await self.pages.async_reconcile()
                    reconcile_due = False
                else:
                    if pro_retry_at > 0.0 and time.monotonic() >= pro_retry_at:
                        pro_retry = await pro.async_reconcile_box(self.hass, self)
                        pro_retry_at = (time.monotonic() + 30.0) if pro_retry else 0.0
                    if (
                        self.quick_controls
                        and self.quick_controls.has_dirty()
                        and (not batch["events"] or (time.monotonic() - last_dirty_retry) >= 5.0)
                    ):
                        await self.quick_controls.async_retry_dirty()
                        last_dirty_retry = time.monotonic()
                    await self.pages.async_retry()
                delay = 5
                lost, pause = 0, LOST_RETRY_S[0]
            except ConfigEntryAuthFailed:
                return
            except (ApiError, UpdateFailed, KeyError, ValueError, OSError) as exc:
                if self.auth_failed:
                    return
                recovering = True
                self.health.counts["retries"] += 1
                try:
                    # Only a request that got no answer carries one of these texts, never an HTTP error.
                    if str(exc) in RETRYABLE:
                        self.health.backoff = LOST_RETRY_S[min(lost, len(LOST_RETRY_S) - 1)]
                        lost += 1
                        # When the TV answers everything but these polls, each wait ends later than the one before.
                        answered = await self._wait_for_tv(self.health.backoff, pause)
                        pause = min(2 * pause, LOST_RETRY_S[-1]) if answered else LOST_RETRY_S[0]
                    else:
                        self.health.backoff = delay
                        delay = min(60, delay * 2)
                        await asyncio.sleep(self.health.backoff)
                finally:
                    self.health.backoff = 0

    async def process_event(self, event, *, recovering=False):
        # Keep correlation off entity state. Only a fresh kept button may expose it to HA.
        event = dict(event)
        receipt = event.pop("receipt", None)
        event.pop("button_receipt", None)
        session = event.pop("reply_session", None)
        event.pop("first_reply", None)
        event.pop("phone", None)
        event.pop("answered_by", None)
        event.pop("camera_control", None)
        event.pop("camera_offered_at", None)
        kind = event["type"]
        if kind == "panel.requested":
            if self.quick_controls:
                await self.quick_controls.panels.requested(event)
            return  # The short-lived request key is private to the controller.
        if kind == "chip.button" and ("generation" in event or str(event.get("id", "")).startswith("qp_")):
            if (self.quick_controls and type(event.get("time")) is int
                    and -5000 <= time.time() * 1000 - event["time"] <= 30000):
                self.quick_controls.enqueue_chip_button(event)
            return
        if not recovering and kind == "viewing.changed" and event.get("mode") in viewing.MODES and self.quick_controls:
            await self.quick_controls.panels.changed_mode(event["mode"])
        if kind == "video.offer":
            webrtc.start_offer(self, event)
            return
        if kind == "video.closed":
            webrtc.handle_closed(self, event)
            return
        if kind == "video.retired":
            webrtc.handle_retired(self, event)
            return
        if kind == "stream.opened":
            push_stream.start_opened(self, event)
            return
        if kind == "stream.closed":
            push_stream.handle_closed(self, event)
            return
        if kind == "stream.retired":
            push_stream.handle_retired(self, event)
            return
        if kind == "license.changed":
            self._last_pro = bool(event.get("pro"))
            await pro.async_on_license_changed(self.hass, self, event)
            self.hass.bus.async_fire(
                "herald_event",
                {**event, "device_id": self.device_id, "entry_id": self.entry.entry_id},
            )
            return
        if kind == "settings.changed":
            await self.snapshot()
            if self.quick_controls:
                self.quick_controls.async_on_display_changed()
        if kind == "remote_shortcut.changed":
            await self.async_refresh()
        if kind == "remote_keys.changed":
            await self.async_refresh_remote_keys()
        data = dict(self.data)
        if kind.startswith("card."):
            if kind == "card.media":
                camera_health.on_card_media(self.hass, self, event)
            elif kind in ("card.ended", "card.skipped"):
                webos_playback.on_card_terminal(self, event)
                self.pages.on_card_gone(event.get("id"))
            if "camera" in event:
                if event["seq"] > data.get("event_seq", 0):
                    data["last_camera"] = event["camera"]
            elif "last_camera" not in data:
                self.camera_events.record(event)
            data["last_card"] = _merge_last_card_event(data.get("last_card"), event)
            if kind == "card.ended" and self.quick_controls:
                self.quick_controls.on_card_ended(event.get("id"), event.get("reason"))
            if kind == "card.shown" and self.quick_controls:
                self.quick_controls.on_card_shown(event.get("id"))
        elif kind == "sound":
            data["sound_playing"] = event["playing"]
        elif kind == "screen" and type(event.get("on")) is bool:
            data["screen_on"] = event["on"]
            # Events can be delayed after a disconnect. Only the TV's status supplies a reliable age.
            data.pop("screen_changed_s", None)
            self.health.screen(event["on"])
        elif kind == "hud":
            data["hud_open"] = bool(event.get("open"))
            if self.quick_controls:
                self.quick_controls.on_hud(event)
            if self.tile_media and data["hud_open"]:
                self.tile_media.refresh()
        elif kind == "viewing.changed":
            mode = event.get("mode")
            if isinstance(mode, str):
                data["viewing_mode"] = mode
        elif kind == "announce.ended":
            outcome = event.get("result")
            if not isinstance(outcome, str) or not outcome:
                outcome = event.get("outcome")
            if isinstance(outcome, str) and outcome:
                data["last_audio"] = outcome
                self.audio_receipts.ended(event.get("job"), outcome)
        elif kind == "tv.app":
            tv = dict(data.get("tv")) if isinstance(data.get("tv"), dict) else {}
            tv["app"] = {
                "package": event.get("package"),
                "label": event.get("label"),
            }
            data["tv"] = tv
        elif kind == "tv.media":
            tv = dict(data.get("tv")) if isinstance(data.get("tv"), dict) else {}
            if event.get("active") is False:
                tv["media"] = None
            else:
                tv["media"] = {
                    k: v
                    for k, v in event.items()
                    if k not in {"seq", "time", "type", "active"}
                }
            data["tv"] = tv
        # Pushes update entities without postponing the independent 30-second poll.
        self.data = data
        self.async_update_listeners()
        if kind == "viewing.changed":
            self.hass.async_create_task(self.async_request_refresh())
        button = kind in ("card.button", "chip.button", "remote.key") or (
            kind == "card.ended" and event.get("reason") == "dismissed"
        )
        if button and (type(event.get("time")) is not int or time.time() * 1000 - event["time"] > 30000):
            _LOGGER.debug("Ignored a stale or undated TV button event")
            return
        if kind == "remote.key" and not recovering:
            # A press held back by an outage never runs a bound tile or action (PLAN-20261224-remote-key-actions).
            try:
                remote_actions.dispatch(self, event)
            except Exception:
                # The event stream treats some errors as an outage. A bound action must never cause one.
                _LOGGER.warning("Herald on %s: a remote key action failed", self.entry.title, exc_info=True)
        if kind in ("card.button", "card.ended", "card.skipped"):
            # Never trust a flag supplied by the receiver. Only mark a control
            # that HA actually offered to this TV and has not already handled.
            if kind == "card.button" and session != self.camera_controls.session_for(event.get("id")):
                return
            offered = self.camera_controls.observe(event)
            if kind == "card.button":
                if session is not None:
                    if (not offered or not button_receipts.valid(receipt)
                            or not self.hass.data[DOMAIN]["shared_replies"].reserve(self, event, receipt, session)):
                        return
                    event["first_reply"] = True
                    event["button_receipt"] = receipt
                elif self.button_receipts.observe(event, receipt):
                    event["button_receipt"] = receipt
            if offered:
                event["camera_control"] = True
                event["camera_offered_at"] = offered
        if kind == "chip.button" and self.quick_controls:
            self.quick_controls.enqueue_chip_button(event)
        self.hass.bus.async_fire(
            "herald_event",
            {**event, "device_id": self.device_id, "entry_id": self.entry.entry_id},
        )

    async def _reconcile_observed_tier(self):
        await pro.async_reconcile_box(self.hass, self)
        if self.quick_controls:
            await self.quick_controls.async_reload()

    def register_device(self):
        registry = dr.async_get(self.hass)
        device = registry.async_get_or_create(
            config_entry_id=self.entry.entry_id,
            identifiers={(DOMAIN, self.entry.unique_id)},
            name=self.entry.title,
            manufacturer="Herald",
        )
        self.device_id = device.id
        self.link_device()

    @callback
    def link_device(self, _hass=None):
        """Show the TV's own device under Connected via. The two devices stay separate."""
        registry = dr.async_get(self.hass)
        entity_id = tv_power.linked_entity(self.hass, self.entry)
        self.power.listen(entity_id)
        linked = er.async_get(self.hass).async_get(entity_id) if entity_id else None
        via = linked.device_id if linked else None
        if via == self.device_id or via and registry.async_get(via) is None:
            via = None
        device = registry.async_get(self.device_id)
        if device is None or device.via_device_id == via:
            return
        try:
            registry.async_update_device(self.device_id, via_device_id=via)
        except HomeAssistantError as exc:
            _LOGGER.debug("Herald on %s: could not link the TV's device (%s)", self.entry.title, exc)


def has_speaker(box):
    data = box.data
    outputs = data.get("outputs") if isinstance(data, dict) else None
    return isinstance(outputs, (list, tuple)) and "speaker" in outputs


class BoxEntity(CoordinatorEntity):
    _attr_has_entity_name = True

    def _tv(self):
        data = self.coordinator.data
        tv = data.get("tv") if isinstance(data, dict) else None
        if not isinstance(tv, dict):
            return {}
        if data.get("tv_state_v1") is not True:
            tv = {k: v for k, v in tv.items() if k not in {"app", "media"}}
        # Permission changes can race a queued app or playback event. Never resurface old metadata.
        return visible_tv(tv)

    def __init__(self, box, key, *, translated=False):
        super().__init__(box)
        self.key = key
        if translated:
            self._attr_translation_key = key
        else:
            self._attr_name = key.replace("_", " ").capitalize()
        self._attr_unique_id = f"{box.entry.unique_id}_{key}"
        self._attr_device_info = dr.DeviceInfo(
            identifiers={(DOMAIN, box.entry.unique_id)}
        )
