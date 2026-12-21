"""Explicitly targeted viewing modes and full, short-lived publisher snapshots."""

import asyncio
import re

from homeassistant.auth.permissions.const import POLICY_CONTROL, POLICY_READ
from homeassistant.exceptions import ServiceValidationError, Unauthorized
from homeassistant.helpers import entity_registry as er

from .client import ApiError
from .const import DOMAIN

KEY = re.compile(r"[A-Za-z0-9_-][A-Za-z0-9_.-]{0,63}")
MODES = ("normal", "auto", "cinema", "gaming", "guest", "night")
SERVICES = ("set_viewing_mode", "set_viewing_context")
FIELDS = ("playback", "source", "presence")
MAX_INT = 2147483647


def invalid(key):
    return ServiceValidationError(translation_domain=DOMAIN, translation_key=key)


async def authorize(hass, call, devices, selected, sources=()):
    """Every target and every origin must pass before the first request, including mixed targets."""
    if not devices:
        raise invalid("viewing_target")
    registry = er.async_get(hass)
    for source in sources:
        item = registry.async_get(source)
        if item and item.platform == DOMAIN:
            raise invalid("viewing_source")
    if not call.context.user_id:
        return  # HA's own automation context
    user = await hass.auth.async_get_user(call.context.user_id)
    if not user or not user.is_active:
        raise Unauthorized(context=call.context)
    if user.is_admin:
        return
    permitted = user.permissions.check_entity
    for entity in selected or ():
        if not permitted(entity, POLICY_CONTROL):
            raise Unauthorized(context=call.context, entity_id=entity, permission=POLICY_CONTROL)
    for device in devices:
        if not any(entry.platform == DOMAIN and entry.domain in ("notify", "media_player")
                   and not entry.disabled and permitted(entry.entity_id, POLICY_CONTROL)
                   for entry in er.async_entries_for_device(registry, device)):
            raise Unauthorized(context=call.context, permission=POLICY_CONTROL)
    for source in sources:
        if not permitted(source, POLICY_READ):
            raise Unauthorized(context=call.context, entity_id=source, permission=POLICY_READ)


def validate(data):
    """No passive discovery. One selected origin per field, or explicit literal values."""
    origins = data.get("entities", ())
    domains = {e.partition(".")[0] for e in origins}
    if (len(domains) != len(origins) or domains - {"media_player", "input_select", "binary_sensor"}
            or "entities" in data and not origins
            or not (origins or any(k in data for k in FIELDS) or data.get("link") or data.get("withdraw"))
            or data.get("withdraw") and set(data) - {"withdraw"}
            or "media_player" in domains and "playback" in data
            or "binary_sensor" in domains and "presence" in data
            or "input_select" in domains and ("source" in data or data.get("source_match"))
            or data.get("source_match") and ("media_player" not in domains or "source" in data)):
        raise invalid("viewing_source")


def snapshot(hass, data):
    fields = {key: data[key] for key in FIELDS if key in data}
    for entity in data.get("entities", ()):
        item = hass.states.get(entity)
        if not item or item.state in ("unknown", "unavailable"):
            continue
        value = item.state
        if item.domain == "media_player":
            if value in ("playing", "paused", "stopped", "idle", "off"):
                fields["playback"] = value if value in ("playing", "paused") else "stopped"
            match = data.get("source_match")
            if match and item.attributes.get("source") == match:
                fields["source"] = data.get("source_key", "console")
        elif item.domain == "binary_sensor" and value in ("on", "off"):
            fields["presence"] = "present" if value == "on" else "away"
        elif item.domain == "input_select" and KEY.fullmatch(value):
            fields["source"] = value
    return fields


def state(doc):
    from .services import Failure

    if (not isinstance(doc, dict) or doc.get("ok") is not True
            or doc.get("publisher") not in ("none", "self", "other")
            or type(doc.get("revision")) is not int or not 0 <= doc["revision"] <= MAX_INT
            or type(doc.get("last_seq")) is not int or not 0 <= doc["last_seq"] < MAX_INT
            or not isinstance(doc.get("context_epoch"), str)
            or not re.fullmatch("[0-9a-f]{32}", doc["context_epoch"])
            or type(doc.get("context_active")) is not bool
            or doc.get("mode") not in MODES or doc.get("selection") not in MODES):
        raise Failure("check", "invalid viewing state")
    return doc


class Publisher:
    """Never persist room state. Reload/re-pair starts with a new GET on the next heartbeat."""

    def __init__(self, box):
        self.box = box
        self.lock = asyncio.Lock()
        self.epoch = None
        self.closed = False

    async def stop(self):
        self.closed = True
        try:
            async with asyncio.timeout(3), self.lock:
                if self.epoch and not self.box.auth_failed:
                    await self.box.request("DELETE", "viewing/context", {"epoch": self.epoch})
        except (TimeoutError, ApiError):
            pass  # Only the epoch we actually used may be withdrawn. A lost receiver expires it locally.
        finally:
            self.epoch = None

    async def apply(self, name, data):
        from .services import Failure, request, require_flag

        async with self.lock:
            if self.closed:
                raise Failure("prepare", "TV disconnected")
            await require_flag(self.box, "viewing_v1", "Update the TV app to use viewing modes")

            async def send(method, path="viewing", body=None):
                return state(await request(self.box, "request", method, path, body))

            current = await send("GET")
            if name == "set_viewing_mode":
                if current["selection"] == "guest" and data["mode"] != "guest" and not data.get("exit_guest"):
                    raise Failure("prepare", "Guest is locked. Choose Exit Guest to change mode.", 409)
                current = await send("PUT", body={"selection": data["mode"], "revision": current["revision"]})
                if isinstance(self.box.data, dict):
                    updated = dict(self.box.data)
                    updated["viewing_mode"] = current["mode"]
                    updated["viewing_selection"] = current["selection"]
                    if isinstance(current.get("mode_source"), str):
                        updated["viewing_source"] = current["mode_source"]
                    self.box.data = updated
                    self.box.async_update_listeners()
                return {"ok": True, "mode": current["mode"], "selection": current["selection"]}
            if current["publisher"] == "none" and data.get("link"):
                current = await send("PUT", "viewing/publisher", {"revision": current["revision"], "id": "self"})
            if current["publisher"] != "self":
                self.epoch = None
                raise Failure("check", "Select this Home Assistant as publisher on the TV first", 409)
            # Read after the round trip, never replay a cached sample or auto-retry stale context.
            sample = snapshot(self.box.hass, data)
            epoch = current["context_epoch"]
            if sample:
                self.epoch = epoch
                current = await send("POST", "viewing/context", {
                    "epoch": epoch, "seq": current["last_seq"] + 1, "ttl_s": data.get("ttl_s", 60), **sample,
                })
            elif data.get("withdraw") or data.get("entities") and current["context_active"]:
                current = await send("DELETE", "viewing/context", {"epoch": epoch})
                self.epoch = None
            return {"ok": True, "context_active": current["context_active"]}
