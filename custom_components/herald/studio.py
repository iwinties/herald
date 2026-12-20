"""Optional theme lookup and the local, installation-wide Studio allowance."""

import asyncio
import hashlib
import json
import logging
import re
import time

import aiohttp
from homeassistant.exceptions import HomeAssistantError
from homeassistant.helpers.aiohttp_client import async_get_clientsession
from homeassistant.helpers.storage import Store
from homeassistant.util import dt as dt_util

from . import allowances, pro
from .client import ApiError
from .const import DOMAIN

_LOGGER = logging.getLogger(__name__)
WINDOW = 24 * 60 * 60
LIMIT = 1
# 0.7.7 and 0.7.8 could save two designs. Honor both deadlines and exact
# retries on upgrade. Admission and the stored history bound are independent.
MAX_STORED_IMPORTS = 2


async def report_outcome(hass, outcome):
    """Optional one-shot aggregate. No retries, user content, identifiers or credentials."""
    if outcome not in ("saved", "restricted", "failed"):
        return
    try:
        async with asyncio.timeout(3):
            async with async_get_clientsession(hass).post(
                f"{pro.PRO_BASE_URL}/v1/studio/outcome", data=outcome.encode("ascii"),
                allow_redirects=False,
            ):
                pass
    except (TimeoutError, aiohttp.ClientError, OSError):
        # Reporting must never delay, retry or reverse a local save.
        return


class LookupFailed(Exception):
    """The requested short code could not be resolved."""


class ShareFailed(Exception):
    """A publication or removal failed without exposing the signed credential."""

    def __init__(self, key="theme_unavailable"):
        self.key = key
        super().__init__(key)


def theme_code(raw):
    if not isinstance(raw, str) or len(raw) > 32:
        return None
    code = raw.strip().upper().replace(" ", "").replace("-", "")
    if re.fullmatch(r"HT[A-HJ-NP-Z2-9]{8}", code):
        return f"HT-{code[2:6]}-{code[6:]}"
    return None


async def _response(response):
    try:
        await response.content.readexactly(16385)
    except asyncio.IncompleteReadError as err:
        return json.loads(err.partial)
    raise ValueError("Oversized gallery response")


async def resolve(hass, raw):
    """Only an explicit theme code leaves HA. Ordinary design JSON stays local."""
    code = theme_code(raw)
    if not code:
        return raw
    url = f"{pro.PRO_BASE_URL}/v1/themes/{code}"
    try:
        async with asyncio.timeout(8):
            async with async_get_clientsession(hass).get(url, allow_redirects=False) as response:
                if response.status != 200:
                    raise LookupFailed
                data = await _response(response)
                theme = data["theme"]
                if theme["code"] != code:
                    raise LookupFailed
                return json.dumps(theme["design"], ensure_ascii=False, separators=(",", ":"))
    except (TimeoutError, aiohttp.ClientError, ValueError, KeyError, TypeError, RecursionError) as err:
        raise LookupFailed from err


async def live_pro(box):
    """Read the paired TV's current decision before changing state."""
    if not getattr(box, "device_id", None):
        raise HomeAssistantError("TV unavailable")
    try:
        result = await box.request("GET", "license")
    except ApiError as err:
        raise HomeAssistantError("Cannot check the TV license") from err
    if not isinstance(result, dict) or type(result.get("pro")) is not bool:
        raise HomeAssistantError("Unknown TV license status")
    return result["pro"]


async def live_access(box):
    """Join the two authenticated snapshots inside the installation-wide import lock."""
    paid = await live_pro(box)
    limits = await allowances.checked(box, live=True)
    if limits.advertised and paid != pro.box_has_pro(box):
        raise allowances.RefreshRequired
    return paid, limits


async def share(hass, entry, *, design=None, listed=False, remove=None):
    """Send only a confirmed visual preset or removal to Herald over HTTPS."""
    box = getattr(entry, "runtime_data", None)
    try:
        token = await pro.async_stored_token(hass)
        if not pro.verify_license_token(token) or not await live_pro(box):
            raise ShareFailed("theme_pro")
    except (HomeAssistantError, OSError):
        raise ShareFailed("theme_unavailable") from None
    if getattr(entry, "runtime_data", None) is not box:
        raise ShareFailed("theme_unavailable")
    url = f"{pro.PRO_BASE_URL}/v1/themes"
    if remove is not None:
        code = theme_code(remove)
        if not code:
            raise ShareFailed("theme_missing")
        url += f"/{code}/remove"
        payload = {}
    else:
        payload = {"consent": True, "listed": listed, "design": design}
    try:
        async with asyncio.timeout(12):
            async with async_get_clientsession(hass).post(
                url, json=payload, headers={"Authorization": f"Bearer {token}"}, allow_redirects=False,
            ) as response:
                if response.status != 200:
                    raise ShareFailed({
                        400: "theme_labels", 403: "theme_pro", 404: "theme_missing",
                        409: "theme_full", 413: "invalid_design",
                    }.get(response.status, "theme_unavailable"))
                result = await _response(response)
                if remove is not None:
                    if result["removed"] is not True:
                        raise ShareFailed()
                    return code
                code = theme_code(result["theme"]["code"])
                if not code or result["theme"]["listed"] is not listed:
                    raise ShareFailed()
                return code
    except (TimeoutError, aiohttp.ClientError, ValueError, KeyError, TypeError, RecursionError):
        raise ShareFailed() from None


def allowance(hass):
    data = hass.data[DOMAIN]
    if "studio_imports" not in data:
        data["studio_imports"] = Allowance(hass)
    return data["studio_imports"]


def digest(value):
    return hashlib.sha256(json.dumps(value, sort_keys=True, separators=(",", ":")).encode()).hexdigest()


class Allowance:
    """A single lock covers review revalidation, save and accounting on all TVs."""

    def __init__(self, hass):
        self.lock = asyncio.Lock()
        self.store = Store(hass, 1, "herald.studio_imports")
        self.rows = None
        self._dirty = False

    async def _persist(self):
        if self.rows is None:
            return
        try:
            await self.store.async_save({"rows": self.rows})
        except (OSError, HomeAssistantError):
            self._dirty = True
            # The design is already saved. Keep the in-memory count and do not
            # turn a persistence failure into an instruction to repeat the save.
            _LOGGER.warning("Could not persist Studio import count. Retaining in memory and will retry")
        else:
            self._dirty = False

    async def _flush_dirty(self):
        if self._dirty and self.rows is not None:
            await self._persist()

    async def load(self):
        if self.rows is None:
            data = await self.store.async_load()
            rows = data.get("rows") if isinstance(data, dict) else ([] if data is None else None)
            if not isinstance(rows, list) or len(rows) > MAX_STORED_IMPORTS or any(
                not isinstance(row, dict)
                or type(row.get("until")) is not int or not 0 < row["until"] < 10**10
                or any(not isinstance(row.get(key), str) or len(row[key]) != 64
                       for key in ("target", "last")) for row in rows
            ):
                raise HomeAssistantError("Invalid Studio import state")
            self.rows = rows

    def check(self, target, fingerprint):
        for row in reversed(self.rows):
            if row["target"] == target:
                if row["until"] > time.time():
                    return "adjust", row
                if row["last"] == fingerprint:
                    return "retry", row
                # At review time a Quick Controls panel has no entity bindings
                # yet. Only a previously imported target can be an exact retry.
                if len(self.rows) >= LIMIT:
                    return "limit", row
                break
        return ("new" if len(self.rows) < LIMIT else "limit"), None

    async def review(self, target, fingerprint, *, needs_bindings=False):
        async with self.lock:
            await self.load()
            await self._flush_dirty()
            mode, row = self.check(target, fingerprint)
            if mode == "adjust":
                end = dt_util.as_local(dt_util.utc_from_timestamp(row["until"]))
                return mode, f"Free adjustments on this TV until {end:%b %d, %H:%M %Z}. This save won’t count as an import."
            if mode == "retry":
                return mode, "Nothing changed. Saving again won’t use another import."
            if mode == "limit":
                if needs_bindings and row is not None:
                    return "reapply", (
                        "The adjustment period has ended. Choose the same entities in the same order "
                        "to reapply the last saved panel for free. Changes require Pro."
                    )
                return mode, ""
            return mode, (
                "Saving uses your one free import across all TVs in this Home Assistant installation. "
                "You can adjust this design on this TV for 24 hours. Keep its name and type the same."
            )

    async def apply(self, target, fingerprint, reviewed, is_pro, save):
        async with self.lock:
            await self._flush_dirty()
            if await is_pro():
                await save()
                return None
            await self.load()
            mode, row = self.check(target, fingerprint)
            if mode == "retry":
                # A repeated submission with identical bindings must not cost another import.
                await save()
                return None
            if mode == "limit":
                return "design_limit"
            if mode == "new" and reviewed != "new":
                return "design_recheck"
            await save()
            # No reservation before a successful TV save or local config entry update.
            if mode == "new":
                row = {"target": target, "until": int(time.time()) + WINDOW}
                self.rows.append(row)
            row["last"] = fingerprint
            self._dirty = True
            await self._persist()
            return None
