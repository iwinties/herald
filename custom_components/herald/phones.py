"""Phones that share one doorbell reply with the TVs, through Home Assistant's own phone app.

Herald never talks to a phone here. It asks Home Assistant's notify action for that phone, and a press
comes back as Home Assistant's own event. Nothing works from another automation's notification: every
button carries a random value that belongs to one visit, one phone and one reply.
"""

import asyncio
from dataclasses import dataclass, field
import logging
import secrets

from homeassistant.exceptions import HomeAssistantError
from homeassistant.helpers import device_registry as dr, translation

from .const import DOMAIN

_LOGGER = logging.getLogger(__name__)

APP = "mobile_app"
PRESSED = "mobile_app_notification_action"
PREFIX = "herald_"
MAX_PHONES = 16
_WAIT = 3
_TEXT = {
    "someone": "Someone is at the door.",
    "answered": "{name} answered: {reply}",
    "unconfirmed": "{name} chose {reply}, but Home Assistant did not confirm it.",
    "unanswered": "Nobody answered.",
}


@dataclass
class Ring:
    """What the phones of one visit are sent, and what each button on them means."""
    tag: str
    title: str
    message: str
    unlock: bool
    camera: str | None
    services: dict[str, str | None]
    text: dict[str, str]
    labels: dict[str, str]
    tokens: dict[str, tuple[str, str]] = field(default_factory=dict)
    sent: asyncio.Task | None = None


def _service(hass, device_id):
    """The notify action of one phone. None when the phone is gone or takes no notifications."""
    # Home Assistant's own device action finds it the same way, also after a phone was renamed.
    from homeassistant.components.mobile_app.util import get_notify_service, webhook_id_from_device_id

    try:
        webhook = webhook_id_from_device_id(hass, device_id)
        return get_notify_service(hass, webhook) if webhook else None
    except (KeyError, AttributeError):
        return None


def name(hass, device_id):
    device = dr.async_get(hass).async_get(device_id)
    return (device.name_by_user or device.name if device else None) or device_id


async def person(hass, event, device_id):
    """Who pressed: the Home Assistant user of that phone, else the phone's own name."""
    user = await hass.auth.async_get_user(event.context.user_id) if event.context.user_id else None
    return (user.name if user else None) or name(hass, device_id)


async def _text(hass):
    language = hass.config.language.split("-")[0]
    catalog = await translation.async_get_translations(hass, language, "common", [DOMAIN])
    return {key: catalog.get(f"component.{DOMAIN}.common.phone_{key}", text) for key, text in _TEXT.items()}


def _label(control):
    """A notification button has no icons, so an icon-only reply shows its emoji or the icon's name."""
    label = " ".join(control.get("label", "").split())
    icon = control.get("icon", "")
    return label or (icon[6:] if icon.startswith("emoji:")
                     else icon.removeprefix("mdi:").replace("-", " ").capitalize()) or control["id"]


def _camera(sources):
    """The first Home Assistant camera on the card. A phone can't open a TV's own stream address."""
    for source in sources:
        entity = source.get("camera") if isinstance(source, dict) else source
        if isinstance(entity, str) and entity.startswith("camera."):
            return entity
    return None


async def prepare(hass, data, sources, phones, message, unlock):
    """Everything a ring needs. The caller has checked that it may see these cameras."""
    camera = _camera(sources)
    state = hass.states.get(camera) if camera else None
    text = await _text(hass)
    return Ring(
        tag=PREFIX + str(data.get("id")),
        title=data.get("title") or (state.name if state else "Herald"),
        message=(message or "").strip() or text["someone"],
        unlock=unlock,
        camera=camera,
        services={phone: _service(hass, phone) for phone in dict.fromkeys(phones)},
        text=text,
        labels={c["id"]: _label(c) for c in data.get("camera_controls") or []},
    )


def _extras(hass, ring, phone, *, ringing):
    """The options of Home Assistant's phone app. The iPhone and Android apps use different names."""
    device = dr.async_get(hass).async_get(phone)
    extras = {"tag": ring.tag, "group": "herald"}
    if device and device.manufacturer == "Apple":
        extras["push"] = ({"interruption-level": "time-sensitive"} if ringing
                          else {"interruption-level": "passive", "sound": "none"})
        if ringing and ring.camera:
            extras["entity_id"] = ring.camera
        return extras
    extras |= {"channel": "Doorbell", "importance": "high", "priority": "high", "ttl": 0}
    if not ringing:
        return extras | {"alert_once": True}
    # A phone that loses Home Assistant drops buttons that no longer work by itself.
    extras["timeout"] = 120
    if ring.camera:
        extras |= {"image": f"/api/camera_proxy/{ring.camera}", "clickAction": f"entityId:{ring.camera}"}
    return extras


async def _notify(hass, ring, phone, message, extras):
    service = ring.services[phone]
    if service is None:
        return {"ok": False, "error": "this phone takes no Home Assistant notifications"}
    try:
        await hass.services.async_call("notify", service, {
            "title": ring.title, "message": message, "data": extras}, blocking=True)
    except HomeAssistantError as exc:
        return {"ok": False, "error": str(exc)}
    except Exception:
        # Home Assistant's phone integration can be reloading. The TVs and the other phones still ring.
        _LOGGER.warning("Herald could not notify %s", name(hass, phone), exc_info=True)
        return {"ok": False, "error": "Home Assistant could not notify this phone"}
    return {"ok": True}


def start(hass, ring, before=None):
    """Send right away. The caller may wait for the answer, but a slow phone never holds up a TV.

    before: the last word on the earlier ring of this doorbell, which must not land on top of this one.
    """
    async def one(phone):
        actions = []
        for ident, label in ring.labels.items():
            token = PREFIX + secrets.token_hex(16)
            ring.tokens[token] = (phone, ident)
            actions.append({"action": token, "title": label,
                            **({"authenticationRequired": True} if ring.unlock else {})})
        extras = _extras(hass, ring, phone, ringing=True) | {"actions": actions}
        return await _notify(hass, ring, phone, ring.message, extras)

    async def everyone():
        if before and not before.done():
            await asyncio.wait({before}, timeout=1)
        return dict(zip(ring.services, await asyncio.gather(*map(one, ring.services)), strict=True))

    ring.sent = hass.async_create_task(everyone(), "Herald doorbell phones")


async def results(ring):
    """What the phones answered. One that is still being reached counts as sent."""
    await asyncio.wait({ring.sent}, timeout=_WAIT)
    if ring.sent.done():
        return ring.sent.result()
    return {phone: {"ok": True, "state": "sending"} for phone in ring.services}


async def finish(hass, ring, outcome, phones, **words):
    """Replace the notification, without a sound, so no phone keeps buttons that do nothing."""
    await asyncio.wait({ring.sent})
    message = ring.text[outcome].format(**words)
    reached = [phone for phone in phones if ring.sent.result()[phone]["ok"]]
    for phone, reply in zip(reached, await asyncio.gather(*(
            _notify(hass, ring, phone, message, _extras(hass, ring, phone, ringing=False))
            for phone in reached)), strict=True):
        if not reply["ok"]:
            _LOGGER.debug("Could not update the doorbell notification on %s: %s", name(hass, phone), reply["error"])
