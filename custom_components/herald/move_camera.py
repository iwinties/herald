"""Move the camera on one TV to another TV.

Home Assistant remembers the last camera requests it delivered to each TV, in memory only. A move sends the newest one
that is still open to the other TV as a plain view with Expand and Dismiss, and closes it here only once it shows there.
"""

import asyncio
from collections import OrderedDict

import voluptuous as vol

from homeassistant.core import SupportsResponse
from homeassistant.exceptions import ServiceValidationError
from homeassistant.helpers import config_validation as cv

from . import pro, tv_power
from .client import ApiError
from .const import DOMAIN

SERVICE = "move_camera"
MOVED = "moved_camera"
_OPEN = ("showing", "waiting", "queued", "hidden")
_KEEP = ("title", "icon", "mode", "interval", "max", "preload", "start", "webos_playback")
# What belongs to the moment the camera opened there, not to watching it here.
_MOMENT = {"duration", "sound", "audio_focus", "focus_while_shown"}
_LIMIT = 16
_SCHEMA = vol.Schema({
    vol.Required("device_id"): vol.All(cv.ensure_list, [str], vol.Length(min=1, max=1)),
    vol.Required("to_device_id"): vol.All(cv.ensure_list, [str], vol.Length(min=1, max=1)),
})


class Shown:
    """The camera requests one TV accepted, oldest first."""

    def __init__(self):
        self.requests = OrderedDict()
        self.lock = asyncio.Lock()

    def record(self, service, data, reply):
        ident = reply.get("id") or data.get("id")
        # A TV answers `pending_voice` for a card that speaks before it shows. What is open is asked again at the move.
        if (not ident or reply.get("ok") is False or reply.get("state") not in (*_OPEN, "pending_voice")
                or data.get("visibility") == "hud"):
            return
        self.requests.pop(ident, None)
        if service == "show_monitor" or service == "show_card" and data.get("video"):
            self.requests[ident] = dict(data)
            if len(self.requests) > _LIMIT:
                self.requests.popitem(last=False)


def _view(request, index):
    """The same cameras as a view of their own. Replies, sound and timers stay behind."""
    streams = [*(request.get("streams") or []), *({"url": url} for url in request.get("urls") or [])]
    if not streams:
        streams = [dict(request["video"])]
    streams = [{k: v for k, v in s.items() if k != "buttons"} if isinstance(s, dict) else s for s in streams]
    if request.get("mode") != "wall" and index:
        # The other TV starts on the camera that was selected here.
        streams = streams[index:] + streams[:index]
    return {
        **{k: request[k] for k in _KEEP if k in request},
        "id": MOVED, "category": "camera", "visibility": "independent", "streams": streams,
        "buttons": [{"id": "expand", "label": "Expand", "action": "expand"},
                    {"id": "dismiss", "label": "Dismiss", "action": "dismiss"}],
    }


async def _open_view(box):
    """The newest recorded camera this TV still has open, and the feed selected on it."""
    try:
        cards = (await box.request("GET", "cards")).get("cards") or []
        status = await box.request("GET", "status")
    except ApiError as exc:
        raise ServiceValidationError(f"{box.entry.title} doesn’t answer: {exc.error}") from None
    alive = {row.get("id") for row in cards if row.get("state") in _OPEN}
    for ident in reversed(box.cameras.requests):
        if ident in alive:
            row = next((r for r in status.get("active_monitors") or [] if r.get("id") == ident), {})
            index = row.get("stream_index")
            return ident, box.cameras.requests[ident], index if type(index) is int else 0
    raise ServiceValidationError(
        f"No camera to move on {box.entry.title}. Home Assistant can move a camera that it opened there since it started.")


async def _show(hass, box, view, context):
    answer = await hass.services.async_call(
        DOMAIN, "show_monitor", {**view, "device_id": [box.device_id]},
        blocking=True, return_response=True, context=context)
    reply = answer.get(box.device_id) or {}
    return reply.get("ok") is not False and reply.get("state") in _OPEN, reply


def register(hass):
    async def move(call):
        boxes = hass.data[DOMAIN]["boxes"]
        source, target = (boxes.get(call.data[key][0]) for key in ("device_id", "to_device_id"))
        if source is None or target is None:
            raise ServiceValidationError("Select two connected Herald TVs")
        if source is target:
            raise ServiceValidationError("Select a different TV to move the camera to")
        if not pro.box_has_pro(source):
            raise ServiceValidationError(pro.pro_required_message(source, "moving a camera to another TV"))
        # A second press waits here and then finds nothing left to move.
        async with source.cameras.lock:
            ident, request, index = await _open_view(source)
            view = _view(request, index)
            if not tv_power.is_on(target):
                if not tv_power.can_turn_on(target):
                    raise ServiceValidationError(f"{target.entry.title} is off and Home Assistant can’t turn it on")
                view["wake"] = True
            style = {k: v for k, v in (request.get("style") or {}).items() if k not in _MOMENT}
            shown, reply = await _show(hass, target, {
                **view, "look": request.get("look") or "viewport", "style": {**style, "sound": "none"}}, call.context)
            if not shown and reply.get("ok") is False and target.last_update_success:
                # A Look of the first TV can be missing on the other one. That must not stop the camera.
                plain = {k: v for k, v in style.items() if k == "video_sound"} | {"sound": "none"}
                shown, reply = await _show(hass, target, {**view, "look": "viewport", "style": plain}, call.context)
            if not shown:
                why = reply.get("error") or reply.get("reason") or reply.get("state") or "no answer"
                raise ServiceValidationError(f"{target.entry.title} did not show the camera ({why}). It stays where it was.")
            await hass.services.async_call(
                DOMAIN, "clear_card", {"device_id": [source.device_id], "id": ident}, blocking=True, context=call.context)
            source.cameras.requests.pop(ident, None)
        return {"id": MOVED, "from": source.device_id, "to": target.device_id} if call.return_response else None

    hass.services.async_register(DOMAIN, SERVICE, move, schema=_SCHEMA, supports_response=SupportsResponse.OPTIONAL)
