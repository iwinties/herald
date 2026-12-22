"""Open Herald quietly on an LG TV through Home Assistant's LG webOS TV integration.

LG starts no sideloaded app at power-on, so a Developer Mode TV comes up without Herald's
receiver. When the same TV is set up in the LG webOS TV integration, a launch over that
connection starts it. The launch carries the quiet wake parameter, which Herald 0.2.5 and
later treat as "start the receiver and show nothing". An older receiver would open Settings,
so it is never launched from here.
"""

import asyncio
import logging
import time

from homeassistant.config_entries import ConfigEntryState
from homeassistant.helpers import entity_registry as er
from homeassistant.helpers.storage import Store
from homeassistant.util import dt

from .const import DOMAIN

_LOGGER = logging.getLogger(__name__)

OPTION = "lg_wake_enabled"
ENTITY_OPTION = "lg_wake_entity"
LG_DOMAIN = "webostv"
APP_ID = "co.tbrkr.herald"
MIN_VERSION = (0, 2, 5)
# The LG entity has to be on this long before a launch, so a booting TV can take it.
ON_FOR = 20
# Seconds since the previous launch before try one, two and three of one TV start.
GAPS = (60, 60, 180)
# Give the receiver this long to come up before the next status read.
SETTLE = 8


def version_tuple(text):
    parts = text.split(".") if isinstance(text, str) else []
    if len(parts) != 3 or not all(part.isdigit() and len(part) < 10 for part in parts):
        return None
    return tuple(int(part) for part in parts)


def enabled(entry):
    return (getattr(entry, "options", None) or {}).get(OPTION) is not False


def lg_entity(hass, entry):
    """The LG integration's media player for this TV: the chosen one, else the one at the same address."""
    chosen = (entry.options or {}).get(ENTITY_OPTION)
    if isinstance(chosen, str) and chosen:
        return chosen
    return matched_entity(hass, entry)


def matched_entity(hass, entry):
    host = str(entry.data.get("host") or "").strip().lower()
    if not host:
        return None
    registry = er.async_get(hass)
    for lg in hass.config_entries.async_entries(LG_DOMAIN):
        if str(lg.data.get("host") or "").strip().lower() != host:
            continue
        for item in er.async_entries_for_config_entry(registry, lg.entry_id):
            if item.domain == "media_player":
                return item.entity_id
    return None


def get(hass):
    return hass.data[DOMAIN]["lg_wake"]


class LgWake:
    """Remembers which TVs run a receiver that understands the quiet launch, and paces the launches."""

    def __init__(self, hass):
        self.hass = hass
        self._store = Store(hass, 1, "herald.lg_wake")
        self._seen = None
        self._tries = {}
        self.last = {}

    async def _versions(self):
        if self._seen is None:
            saved = await self._store.async_load()
            self._seen = saved if isinstance(saved, dict) else {}
        return self._seen

    async def async_note(self, entry, data):
        """A status read succeeded: remember an LG receiver's version and start a fresh budget."""
        tries = self._tries.get(entry.entry_id)
        if tries:
            tries["count"] = 0
        if not isinstance(data, dict) or data.get("edition") != "webos" or not entry.unique_id:
            return
        version = data.get("version")
        if version_tuple(version) is None:
            return
        seen = await self._versions()
        if seen.get(entry.unique_id) != version:
            seen[entry.unique_id] = version
            await self._store.async_save(seen)

    async def async_target(self, entry):
        """The LG media player to launch through, or None when this TV must be left alone."""
        if not enabled(entry) or not entry.unique_id:
            return None
        version = version_tuple((await self._versions()).get(entry.unique_id))
        if version is None or version < MIN_VERSION:
            return None
        if not self.hass.services.has_service(LG_DOMAIN, "command"):
            return None
        return lg_entity(self.hass, entry)

    def status(self, entry):
        """What diagnostics may show: no entity ID, no address."""
        return {
            "enabled": enabled(entry),
            "linked": lg_entity(self.hass, entry) is not None,
            "last": self.last.get(entry.entry_id),
        }

    async def async_maybe(self, entry):
        """Herald isn't answering. Launch it when the LG TV is on and this TV start has tries left."""
        entity_id = await self.async_target(entry)
        state = self.hass.states.get(entity_id) if entity_id else None
        if state is None or state.state != "on":
            return False
        if (dt.utcnow() - state.last_changed).total_seconds() < ON_FOR:
            return False
        tries = self._tries.setdefault(entry.entry_id, {"since": None, "count": 0, "at": None, "task": None})
        if tries["task"] is not None and not tries["task"].done():
            return False
        if tries["since"] != state.last_changed:
            tries["since"] = state.last_changed
            tries["count"] = 0
        now = time.monotonic()
        if tries["count"] >= len(GAPS):
            return False
        if tries["at"] is not None and now - tries["at"] < GAPS[tries["count"]]:
            return False
        tries["count"] += 1
        tries["at"] = now
        tries["task"] = self.hass.async_create_background_task(
            self._launch_and_refresh(entry, entity_id), "herald lg wake"
        )
        return True

    async def async_wake_now(self, entry):
        """One launch on request (the repair's Submit). True when the TV accepted it."""
        entity_id = await self.async_target(entry)
        state = self.hass.states.get(entity_id) if entity_id else None
        if state is None or state.state != "on":
            return False
        tries = self._tries.setdefault(entry.entry_id, {"since": None, "count": 0, "at": None, "task": None})
        tries["at"] = time.monotonic()
        return await self._launch(entry, entity_id)

    async def _launch(self, entry, entity_id):
        try:
            await self.hass.services.async_call(
                LG_DOMAIN,
                "command",
                {
                    "entity_id": entity_id,
                    "command": "system.launcher/launch",
                    "payload": {"id": APP_ID, "params": {"wake": True}},
                },
                blocking=True,
            )
        except asyncio.CancelledError:
            raise
        except Exception as exc:  # the LG integration's errors must never reach a status read
            result = "failed"
            _LOGGER.info("Herald on %s: the LG integration could not open Herald (%s)", entry.title, type(exc).__name__)
        else:
            result = "sent"
            _LOGGER.info("Herald on %s: asked the LG integration to open Herald quietly", entry.title)
        self.last[entry.entry_id] = {"at": dt.utcnow().isoformat(), "result": result}
        return result == "sent"

    async def _launch_and_refresh(self, entry, entity_id):
        if not await self._launch(entry, entity_id):
            return
        await asyncio.sleep(SETTLE)
        if entry.state is ConfigEntryState.LOADED:
            # Not the debounced request: that can hold the read back for ten seconds.
            await entry.runtime_data.async_refresh()
        elif entry.state is ConfigEntryState.SETUP_RETRY:
            # Home Assistant started while Herald was down: don't wait out its retry backoff.
            self.hass.config_entries.async_schedule_reload(entry.entry_id)
