"""Short-lived feedback for kept TV buttons. No service, target or message comes from a receipt."""

import asyncio
from collections import OrderedDict
import re
from time import monotonic

import voluptuous as vol

from .client import ApiError
from .const import DOMAIN

_VALID = re.compile(r"h_[0-9a-f]{32}\Z")
_LIMIT = 64
_TTL = 15
_SCHEMA = vol.Schema({
    vol.Required("device_id"): vol.All(str, vol.Length(min=1)),
    vol.Required("receipt"): vol.All(str, vol.Match(_VALID)),
})


def valid(receipt):
    return isinstance(receipt, str) and _VALID.fullmatch(receipt) is not None


class ButtonReceipts:
    """One live press per card on this receiver stream. Expire by local time, independent of TV clock."""

    def __init__(self):
        self._pending = OrderedDict()
        self._last_seq = 0

    def _expire(self, now):
        while self._pending and next(iter(self._pending.values()))[1] <= now:
            self._pending.popitem(last=False)

    def observe(self, event, receipt):
        key, seq = event.get("id"), event.get("seq")
        if (not valid(receipt)
                or not isinstance(key, str) or not 1 <= len(key) <= 64
                or type(seq) is not int or seq <= self._last_seq):
            return None
        self._last_seq = seq
        now = monotonic()
        self._expire(now)
        self._pending.pop(key, None)
        self._pending[key] = (receipt, now + _TTL)
        if len(self._pending) > _LIMIT:
            self._pending.popitem(last=False)
        return receipt

    def take(self, receipt):
        now = monotonic()
        self._expire(now)
        for key, (value, expires) in self._pending.items():
            if receipt == value:
                del self._pending[key]
                return expires - now
        return 0


def register(hass):
    async def confirm(call):
        # A shared reply can come from a phone, which is no Herald TV.
        if await hass.data[DOMAIN]["shared_replies"].confirm(call.data):
            return
        # Never use ordinary all-TV targeting, even when the source TV has unloaded.
        box = hass.data[DOMAIN]["boxes"].get(call.data["device_id"])
        if box is None:
            return
        receipt = call.data["receipt"]
        remaining = box.button_receipts.take(receipt)
        if not remaining or box.auth_failed:
            return
        try:
            async with asyncio.timeout(min(3, remaining)):
                await box.request("POST", "buttons/confirm", {"receipt": receipt})
        except (ApiError, TimeoutError):
            # Feedback is optional. Never retry this write or repeat the action that preceded it.
            return

    hass.services.async_register(DOMAIN, "confirm_button", confirm, schema=_SCHEMA)
