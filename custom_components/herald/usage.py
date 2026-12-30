"""Optional, off-by-default anonymous usage statistics for Herald in Home Assistant (Phases 3-4).

Persists a small local record in HA Store (`herald.usage_stats`). When disabled (default),
sends zero network requests. When enabled by the user, sends closed-vocabulary aggregate
milestones and monthly feature flags to https://herald.tbrkr.co/v1/usage with zero
identifiers, cookies, credentials, entity IDs, or notification content.
"""
from __future__ import annotations

import asyncio
import datetime as dt
import json
import logging
from pathlib import Path
import re
import time
from typing import Any

import aiohttp
from homeassistant.const import __version__ as HA_VERSION
from homeassistant.helpers.aiohttp_client import async_get_clientsession
from homeassistant.helpers.storage import Store

from . import pro
from .const import DOMAIN

_LOGGER = logging.getLogger(__name__)

_STORE_KEY = "herald.usage_stats"
DAY = 86400
_MIN_TIME = 1704067200
_MAX_TIME = 4102444800
_TIMEOUT_SEC = 3

ALLOWED_FEATURES = frozenset({
    "camera_alert",
    "camera_wall",
    "tts_announce",
    "quick_controls",
    "remote_keys",
    "timers",
    "phone_forward",
    "card_reply",
    "custom_look",
    "companion_pair",
    "viewing_modes",
    "camera_tour",
    "mqtt_ntfy",
    "ancs_ble",
})

_MANIFEST_VERSION: str | None = None


def integration_version() -> str:
    global _MANIFEST_VERSION
    if _MANIFEST_VERSION is None:
        try:
            manifest = json.loads((Path(__file__).resolve().parent / "manifest.json").read_text(encoding="utf-8"))
            ver = str(manifest.get("version") or "0.0.0").strip()
            _MANIFEST_VERSION = ver if re.fullmatch(r"\d{1,3}\.\d{1,3}\.\d{1,3}", ver) else "0.0.0"
        except OSError:
            _MANIFEST_VERSION = "0.0.0"
    return _MANIFEST_VERSION


def format_ha_os_major(ha_version: str | None = None) -> str | None:
    raw = (ha_version if ha_version is not None else HA_VERSION) or ""
    m = re.match(r"^(\d{4})\.(\d{1,2})\b", str(raw).strip())
    return f"ha_{m.group(1)}_{int(m.group(2))}" if m else None


def household_bucket(tv_count: int) -> str | None:
    if tv_count <= 0:
        return None
    if tv_count == 1:
        return "1"
    if tv_count == 2:
        return "2"
    if tv_count == 3:
        return "3"
    return "4+"


def utc_month(now_sec: int) -> str:
    d = dt.datetime.fromtimestamp(now_sec, tz=dt.timezone.utc)
    return f"{d.year:04d}-{d.month:02d}"


def utc_iso_week(now_sec: int) -> str:
    iso = dt.datetime.fromtimestamp(now_sec, tz=dt.timezone.utc).isocalendar()
    return f"{iso.year:04d}-W{iso.week:02d}"


def _valid_time(now_sec: int) -> bool:
    return isinstance(now_sec, int) and _MIN_TIME <= now_sec < _MAX_TIME


async def _default_post(hass: Any, payload: dict[str, Any]) -> None:
    try:
        async with asyncio.timeout(_TIMEOUT_SEC):
            async with async_get_clientsession(hass).post(
                f"{pro.PRO_BASE_URL}/v1/usage",
                json=payload,
                allow_redirects=False,
            ):
                pass
    except (TimeoutError, aiohttp.ClientError, OSError):
        # Optional reporting never retries, delays, or raises into HA services.
        return


class UsageTracker:
    def __init__(self, hass: Any, *, store: Any = None, sender: Any = None, clock: Any = None) -> None:
        self.hass = hass
        self.store = store if store is not None else Store(hass, 1, _STORE_KEY)
        # Reads what is really saved, not what this session last asked the store to keep.
        self._reopen = (lambda: store) if store is not None else (lambda: Store(hass, 1, _STORE_KEY))
        self._sender = sender if sender is not None else (lambda payload: _default_post(hass, payload))
        self._clock = clock if clock is not None else (lambda: int(time.time()))
        self._lock = asyncio.Lock()
        self._loaded = False
        self._persisted_enabled: bool | None = None
        # The last choice may not be saved, so nothing is reported until the user opts in again.
        self._held_off = False
        self._generation = 0
        self._state: dict[str, Any] = self._empty_state()

    @staticmethod
    def _empty_state() -> dict[str, Any]:
        return {
            "enabled": False,
            "setup_sent": False,
            "first_delivery_sent": False,
            "retained_7d_sent": False,
            "retained_30d_sent": False,
            "first_use_s": 0,
            "last_version": "",
            "last_week": "",
            "last_month": "",
            "feature_month": "",
            "used_features": [],
            "reported_features": [],
        }

    async def _ensure_loaded(self) -> None:
        if self._loaded:
            return
        try:
            raw = await self.store.async_load()
        except Exception:  # noqa: BLE001
            _LOGGER.warning("Failed to load Herald usage statistics store", exc_info=True)
            self._persisted_enabled = None
            return
        self._loaded = True
        if not isinstance(raw, dict):
            self._persisted_enabled = False
            return
        st = self._empty_state()
        st["enabled"] = raw.get("enabled") is True
        st["setup_sent"] = raw.get("setup_sent") is True
        st["first_delivery_sent"] = raw.get("first_delivery_sent") is True
        st["retained_7d_sent"] = raw.get("retained_7d_sent") is True
        st["retained_30d_sent"] = raw.get("retained_30d_sent") is True
        fu = raw.get("first_use_s")
        if isinstance(fu, int) and (fu == 0 or _valid_time(fu)):
            st["first_use_s"] = fu
        for key in ("last_version", "last_week", "last_month", "feature_month"):
            if isinstance(raw.get(key), str):
                st[key] = raw[key]
        for key in ("used_features", "reported_features"):
            vals = raw.get(key)
            if isinstance(vals, list):
                st[key] = sorted({str(x) for x in vals if isinstance(x, str) and x in ALLOWED_FEATURES})
        self._state = st
        self._persisted_enabled = st["enabled"]
        if self._held_off:
            st.update(enabled=False, used_features=[], reported_features=[])

    async def _save(self) -> bool:
        try:
            await self.store.async_save(self._state)
            return True
        except Exception:  # noqa: BLE001
            _LOGGER.warning("Failed to save Herald usage statistics store", exc_info=True)
            return False

    async def _save_choice(self) -> bool:
        """Save an explicit choice and read it back: Home Assistant's Store only logs a failed write."""
        if not await self._save():
            return False
        try:
            return await self._reopen().async_load() == self._state
        except Exception:  # noqa: BLE001
            _LOGGER.warning("Failed to read back the Herald usage statistics store", exc_info=True)
            return False

    async def _send_batch(self, to_send: list[dict[str, Any]], generation: int) -> None:
        for payload in to_send:
            if not self._state["enabled"] or self._generation != generation:
                return
            await self._sender(payload)

    async def async_is_enabled(self) -> bool:
        async with self._lock:
            await self._ensure_loaded()
            return self._loaded and self._state["enabled"] is True

    async def _snapshot(self) -> dict[str, Any]:
        boxes = (self.hass.data.get(DOMAIN) or {}).get("boxes") or {}
        has_pro = any(pro.box_has_pro(b) for b in boxes.values())
        if not has_pro:
            try:
                tok = await pro.async_stored_token(self.hass)
                has_pro = bool(pro.verify_license_token(tok))
            except Exception:  # noqa: BLE001
                has_pro = False
        return {
            "version": integration_version(),
            "tier": "pro" if has_pro else "free",
            "os_major": format_ha_os_major(),
            "household_tvs": household_bucket(len(boxes)),
        }

    @staticmethod
    def build_payload(event: str, snap: dict[str, Any], features: list[str] | None = None) -> dict[str, Any]:
        body: dict[str, Any] = {
            "v": 1,
            "event": event,
            "platform": "home_assistant",
            "version": snap.get("version") or integration_version(),
            "edition": "integration",
            "tier": "pro" if snap.get("tier") == "pro" else "free",
        }
        if event in ("setup_complete", "active_month"):
            if snap.get("os_major"):
                body["os_major"] = snap["os_major"]
            if snap.get("household_tvs"):
                body["household_tvs"] = snap["household_tvs"]
        if features:
            body["features"] = list(features)
        return body

    def _roll_month(self, month: str) -> bool:
        if self._state["feature_month"] == month:
            return False
        self._state["feature_month"] = month
        self._state["used_features"] = []
        self._state["reported_features"] = []
        return True

    def _pending_features(self) -> list[str]:
        rep = set(self._state["reported_features"])
        return [f for f in self._state["used_features"] if f not in rep]

    async def async_set_enabled(self, enabled: bool) -> bool:
        enabled = bool(enabled)
        to_send: list[dict[str, Any]] = []
        generation = 0
        async with self._lock:
            await self._ensure_loaded()
            if self._loaded and self._state["enabled"] is enabled and self._persisted_enabled is enabled:
                return True
            if not enabled:
                self._generation += 1
                self._held_off = True
                self._state["enabled"] = False
                self._state["used_features"] = []
                self._state["reported_features"] = []
                if await self._save_choice():
                    self._loaded = True
                    self._persisted_enabled = False
                    self._held_off = False
                    return True
                self._persisted_enabled = None
                return False
            prev_state = dict(self._state)
            self._state["enabled"] = True
            if not await self._save_choice():
                self._state = prev_state
                # It may have been saved after all, so the next opt-out has to write.
                self._persisted_enabled = None
                self._held_off = True
                return False
            self._loaded = True
            self._persisted_enabled = True
            self._held_off = False
            self._generation += 1
            generation = self._generation
            now = int(self._clock())
            if _valid_time(now) and not self._state["setup_sent"]:
                snap = await self._snapshot()
                prev_version = self._state["last_version"]
                self._state["setup_sent"] = True
                self._state["last_version"] = snap["version"]
                if await self._save():
                    to_send.append(self.build_payload("setup_complete", snap))
                else:
                    self._state["setup_sent"] = False
                    self._state["last_version"] = prev_version
        await self._send_batch(to_send, generation)
        return True

    async def async_record_setup(self) -> None:
        to_send: list[dict[str, Any]] = []
        generation = 0
        async with self._lock:
            await self._ensure_loaded()
            if not self._loaded or not self._state["enabled"]:
                return
            now = int(self._clock())
            if not _valid_time(now):
                return
            snap = await self._snapshot()
            dirty = False
            if not self._state["setup_sent"]:
                self._state["setup_sent"] = True
                self._state["last_version"] = snap["version"]
                dirty = True
                to_send.append(self.build_payload("setup_complete", snap))
            elif self._state["last_version"] and self._state["last_version"] != snap["version"]:
                self._state["last_version"] = snap["version"]
                dirty = True
                to_send.append(self.build_payload("version_updated", snap))
            if not dirty or not await self._save():
                to_send = []
            generation = self._generation
        await self._send_batch(to_send, generation)

    async def async_record_activity(self, feature: str | None = None) -> None:
        to_send: list[dict[str, Any]] = []
        generation = 0
        async with self._lock:
            await self._ensure_loaded()
            if not self._loaded or not self._state["enabled"]:
                return
            now = int(self._clock())
            if not _valid_time(now):
                return
            snap = await self._snapshot()
            month = utc_month(now)
            week = utc_iso_week(now)
            dirty = self._roll_month(month)
            if feature in ALLOWED_FEATURES and feature not in self._state["used_features"]:
                self._state["used_features"] = sorted([*self._state["used_features"], feature])
                dirty = True
            if not self._state["first_delivery_sent"]:
                self._state["first_delivery_sent"] = True
                if self._state["first_use_s"] == 0:
                    self._state["first_use_s"] = now
                dirty = True
                to_send.append(self.build_payload("first_delivery", snap))
            if self._state["last_version"] and self._state["last_version"] != snap["version"]:
                self._state["last_version"] = snap["version"]
                dirty = True
                to_send.append(self.build_payload("version_updated", snap))
            elif not self._state["last_version"]:
                self._state["last_version"] = snap["version"]
                dirty = True
            if self._state["first_use_s"] > 0 and not self._state["retained_7d_sent"] and now >= self._state["first_use_s"] + 7 * DAY:
                self._state["retained_7d_sent"] = True
                dirty = True
                to_send.append(self.build_payload("retained_7d", snap))
            if self._state["first_use_s"] > 0 and not self._state["retained_30d_sent"] and now >= self._state["first_use_s"] + 30 * DAY:
                self._state["retained_30d_sent"] = True
                dirty = True
                to_send.append(self.build_payload("retained_30d", snap))
            if self._state["last_month"] != month:
                self._state["last_month"] = month
                delta = self._pending_features()
                self._state["reported_features"] = sorted(set(self._state["reported_features"]) | set(delta))
                dirty = True
                to_send.append(self.build_payload("active_month", snap, delta))
            if self._state["last_week"] != week:
                self._state["last_week"] = week
                delta = self._pending_features()
                self._state["reported_features"] = sorted(set(self._state["reported_features"]) | set(delta))
                dirty = True
                to_send.append(self.build_payload("active_week", snap, delta))
            if not dirty or not await self._save():
                to_send = []
            generation = self._generation
        await self._send_batch(to_send, generation)


def tracker(hass: Any) -> UsageTracker:
    data = hass.data.setdefault(DOMAIN, {})
    if "usage_tracker" not in data:
        data["usage_tracker"] = UsageTracker(hass)
    return data["usage_tracker"]


def schedule_activity(hass: Any, feature: str | None = None) -> None:
    """Fire-and-forget schedule onto hass loop; never blocks or fails caller."""
    try:
        t = tracker(hass)
        if t._loaded and not t._state["enabled"]:
            return
        hass.async_create_task(t.async_record_activity(feature), "herald_usage_activity")
    except Exception:  # noqa: BLE001
        return
