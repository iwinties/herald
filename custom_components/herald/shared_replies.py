"""One kept camera press per delivery across explicitly selected TVs and phones."""

import asyncio
from collections import OrderedDict
from dataclasses import dataclass
import time
from time import monotonic
import unicodedata
from uuid import uuid4

import voluptuous as vol

from homeassistant.core import SupportsResponse
from homeassistant.exceptions import ServiceValidationError
from homeassistant.helpers import area_registry as ar, device_registry as dr

from . import allowances, camera_actions, phones
from .client import ApiError
from .const import DOMAIN

_LIMIT = 128
_TTL = 90
_RECEIPT = 15
_NO_AREA = "Another TV"
_KEY = vol.All(str, vol.Match(r"^[A-Za-z0-9_-][A-Za-z0-9_.-]{0,63}\Z"))
_CLAIM = vol.Schema({
    vol.Required("device_id"): vol.All(str, vol.Length(min=1)),
    vol.Required("id"): _KEY,
    vol.Required("button"): _KEY,
    vol.Required("receipt"): vol.All(str, vol.Match(r"^h_[0-9a-f]{32}\Z")),
})


@dataclass
class Visit:
    session: str
    key: str
    devices: tuple[str, ...]
    expires: float
    winner: str | None = None
    receipt: str | None = None
    button: str | None = None
    claimed: bool = False
    accepted: bool = False
    confirmed: bool = False
    room: str = _NO_AREA
    timer: asyncio.TimerHandle | None = None
    ring: phones.Ring | None = None
    offered: float = 0
    mode: str | None = None
    feeds: dict | None = None
    told: bool = False


def _line(name):
    """A room or a person as the TVs can show it."""
    name = "".join(c for c in name if unicodedata.category(c) not in {"Cc", "Cf", "Cs"})
    return camera_actions._short(name, 32) or _NO_AREA


class SharedReplies:
    """HA owns the choice. The winning TV must still display the exact press."""

    def __init__(self, hass):
        self.hass = hass
        self.visits = OrderedDict()
        self._last_words = {}

    def _remove(self, session, keep=()):
        """Forget a visit. Its phones drop their buttons, except the ones in `keep`: they ring again."""
        visit = self.visits.pop(session, None)
        if visit is None:
            return
        if visit.timer:
            visit.timer.cancel()
        self._tell(visit, "unconfirmed" if visit.winner else "unanswered", keep)

    def _tell(self, visit, outcome, keep=()):
        """The last word on every phone of this visit."""
        if visit.ring is None or visit.told:
            return
        visit.told = True
        left = [phone for phone in visit.ring.services if phone not in keep]
        if not left:
            return
        # On a phone the name of the TV says more than the "Another TV" the other TVs show.
        room = visit.room
        if visit.winner and room == _NO_AREA:
            room = phones.name(self.hass, visit.winner)
        task = self._last_words[visit.key] = self.hass.async_create_task(phones.finish(
            self.hass, visit.ring, outcome, left, name=room,
            reply=visit.ring.labels.get(visit.button, "")), "Herald doorbell phones")
        task.add_done_callback(
            lambda done: self._last_words.pop(visit.key) if self._last_words.get(visit.key) is done else None)

    def _schedule(self, visit):
        if visit.timer:
            visit.timer.cancel()
        visit.timer = asyncio.get_running_loop().call_later(
            max(0, visit.expires - monotonic()), self._remove, visit.session
        )

    def _expire(self):
        now = monotonic()
        for session, visit in list(self.visits.items()):
            if visit.expires <= now:
                self._remove(session)

    @staticmethod
    def check(box, data, monitor):
        """Refuse a TV that can't take part."""
        status = box.data or {}
        if (status.get("pro") is not True or status.get("shared_replies_v1") is not True
                or status.get("button_receipts_v1") is not True):
            raise ServiceValidationError("One reply across TVs needs Herald Pro 0.8.0 or later on every selected TV")
        try:
            camera_actions.prepare(data, status, monitor=monitor)
        except ValueError as exc:
            raise ServiceValidationError(str(exc)) from None

    def start(self, data, boxes, explicit, monitor, ring=None, unloaded=0):
        """Open a visit for all selected screens. A TV that never answers gets no card, so it can't press or hold up a reply."""
        if not explicit or len(boxes) + unloaded + len(ring.services if ring else ()) < 2:
            raise ServiceValidationError("For one reply, select at least two different Herald TVs, or one TV and a phone")
        if (not data.get("id") or not data.get("camera_controls") or data.get("camera_toggle") or data.get("toggle")
                or data.get("visibility") == "hud" or data.get("announce")):
            raise ServiceValidationError("Use a named camera or independent monitor with at least one camera control")
        for box in boxes.values():
            # What a TV that is off can do is not known now. It is checked when it answers.
            if allowances.usable(box):
                self.check(box, data, monitor)
        self._expire()
        # Retire the whole earlier visit, including any screen missing from this delivery.
        rung = ring.services.keys() if ring else set()
        for session, old in list(self.visits.items()):
            screens = {*old.devices, *(old.ring.services if old.ring else ())}
            if old.key == data["id"] and not screens.isdisjoint({*boxes, *rung}):
                self._remove(session, keep=rung)
        session = "r_" + uuid4().hex
        self.visits[session] = Visit(
            session, data["id"], tuple(boxes), monotonic() + _TTL, ring=ring, offered=time.time(),
            mode=data.get("mode", "single") if monitor else None,
            feeds={c["id"]: c["feed"] for c in data["camera_controls"] if "feed" in c})
        if len(self.visits) > _LIMIT:
            self._remove(next(iter(self.visits)))
        self._schedule(self.visits[session])
        data["reply_session"] = session
        if ring:
            phones.start(self.hass, ring, self._last_words.get(data["id"]))

    async def pressed(self, event):
        """A reply on a phone. It takes the same single place as a press on a TV, then runs the same automation."""
        token = event.data.get("action")
        if not isinstance(token, str) or not token.startswith(phones.PREFIX):
            return
        self._expire()
        visit = next((v for v in self.visits.values() if v.ring and token in v.ring.tokens), None)
        if visit is None or visit.winner is not None:
            return
        phone, button = visit.ring.tokens[token]
        # Take the place before we yield to another event or handler.
        self._win(visit, phone, "h_" + uuid4().hex, button)
        visit.room = _line(await phones.person(self.hass, event, phone))
        extras = {"mode": visit.mode} if visit.mode else {}
        if button in visit.feeds:
            extras["stream_index"] = visit.feeds[button]
        self.hass.bus.async_fire("herald_event", {
            "type": "card.button", "id": visit.key, "button": button, "time": int(time.time() * 1000), **extras,
            "device_id": phone, "phone": True, "answered_by": visit.room, "first_reply": True,
            "button_receipt": visit.receipt, "camera_control": True, "camera_offered_at": visit.offered,
        }, context=event.context)

    def _current(self, visit, device):
        box = self.hass.data[DOMAIN]["boxes"].get(device)
        if (box is None or box.auth_failed or device not in visit.devices
                or box.camera_controls.session_for(visit.key) != visit.session
                or (box.data or {}).get("pro") is not True
                or self.visits.get(visit.session) is not visit or monotonic() >= visit.expires):
            return None
        return box

    def reserve(self, box, event, receipt, session):
        """The first validated event wins before we yield to another event or handler."""
        self._expire()
        visit = self.visits.get(session)
        if (visit is None or visit.winner is not None or event["id"] != visit.key
                or not receipt or self._current(visit, box.device_id) is not box):
            return False
        self._win(visit, box.device_id, receipt, event["button"])
        return True

    def _win(self, visit, device, receipt, button):
        visit.winner = device
        visit.receipt = receipt
        visit.button = button
        visit.expires = min(visit.expires, monotonic() + _RECEIPT)
        self._schedule(visit)

    @staticmethod
    def _by_phone(visit):
        return visit.ring is not None and visit.winner in visit.ring.services

    def _lookup(self, data):
        self._expire()
        return next((v for v in self.visits.values() if v.winner == data["device_id"]
                     and v.receipt == data["receipt"]), None)

    def _area(self, device_id):
        device = dr.async_get(self.hass).async_get(device_id)
        area = ar.async_get(self.hass).async_get_area(device.area_id) if device and device.area_id else None
        return _line(area.name) if area else _NO_AREA

    async def _send(self, visit, device, phase):
        box = self._current(visit, device)
        if box is None:
            return False
        body = {"id": visit.key, "reply_session": visit.session, "phase": phase}
        if device == visit.winner:
            body["receipt"] = visit.receipt
        else:
            body["room"] = visit.room
        try:
            async with asyncio.timeout(min(2, visit.expires - monotonic())):
                result = await box.request("POST", "buttons/reply", body)
        except (ApiError, TimeoutError):
            return False
        return result.get("applied") is True and self._current(visit, device) is box

    async def claim(self, call):
        data = call.data
        visit = self._lookup(data)
        if (visit is None or visit.claimed or visit.key != data["id"] or visit.button != data["button"]):
            return {"accepted": False}
        # Never release a reservation on ambiguous delivery, including a lost acknowledgement.
        visit.claimed = True
        if not self._by_phone(visit):
            if not await self._send(visit, visit.winner, "claim"):
                return {"accepted": False}
            visit.room = self._area(visit.winner)
        visit.accepted = True
        # A slow or offline secondary screen must not delay the visitor's reply.
        for device in visit.devices:
            if device != visit.winner:
                self.hass.async_create_task(self._send(visit, device, "pending"))
        return {"accepted": True}

    async def catch_up(self, box, data):
        """A slower peer may have finished drawing after the first TV answered."""
        visit = self.visits.get(data["reply_session"])
        if visit and visit.accepted and box.device_id != visit.winner:
            await self._send(visit, box.device_id, "confirmed" if visit.confirmed else "pending")

    async def confirm(self, data):
        visit = self._lookup(data)
        if visit is None:
            return False
        if visit.accepted and not visit.confirmed and (
                self._by_phone(visit) or self._current(visit, visit.winner)):
            visit.confirmed = True
            self._tell(visit, "answered")
            await asyncio.gather(*(self._send(visit, device, "confirmed") for device in visit.devices))
        return True


def register(hass):
    replies = hass.data[DOMAIN]["shared_replies"] = SharedReplies(hass)
    hass.services.async_register(DOMAIN, "claim_reply", replies.claim, schema=_CLAIM,
                                 supports_response=SupportsResponse.ONLY)
    hass.bus.async_listen(phones.PRESSED, replies.pressed)
