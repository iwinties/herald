"""Herald actions that a tile, a learned remote key or an ADB button can run on its own TV.

PLAN-20261224-quick-controls-more. An action is a short value string:

- ``launch_app:<package>`` runs ``herald.launch_app`` (Pro)
- ``run_camera_tour:<tour id>`` runs ``herald.run_camera_tour`` with ``action: start`` (Pro)
- ``set_viewing_mode:<mode>`` runs ``herald.set_viewing_mode`` (Pro, except ``normal``). It never leaves a
  locked Guest mode: ending Guest takes a separate choice.
- ``focus_monitor`` runs ``herald.focus_monitor``
- ``move_camera:<device id>`` runs ``herald.move_camera`` to that other TV (Pro)

Nothing here changes Quick Controls themselves: a tile that switched its own panel would reload the panel
that is running the press.
"""

from __future__ import annotations

import logging
import re

from homeassistant.core import Context

from . import phones, viewing
from .const import DOMAIN
from .tour_catalog import TOUR_ID_RE, TourError, collection

_LOGGER = logging.getLogger(__name__)

SERVICES = ("launch_app", "run_camera_tour", "set_viewing_mode", "focus_monitor", "move_camera")
# These services already answer 402 on Free, so their tiles show as Pro previews there.
PRO_SERVICES = frozenset({f"{DOMAIN}.launch_app", f"{DOMAIN}.run_camera_tour", f"{DOMAIN}.move_camera"})
_DEVICE = re.compile(r"[0-9a-f]{32}")
_PACKAGE = re.compile(r"[A-Za-z0-9._-]{1,160}")
_MAX_VALUE = 200
_MAX_APPS = 40
PRO_SUFFIX = " (Pro)"


def parse(value) -> tuple[str, dict] | None:
    """The service and data of a value, or None for anything this catalog does not offer."""
    if not isinstance(value, str) or len(value) > _MAX_VALUE:
        return None
    if value == "focus_monitor":
        return "focus_monitor", {}
    kind, sep, arg = value.partition(":")
    if not sep:
        return None
    if kind == "launch_app" and _PACKAGE.fullmatch(arg):
        return "launch_app", {"package": arg}
    if kind == "run_camera_tour" and TOUR_ID_RE.match(arg):
        return "run_camera_tour", {"tour_id": arg, "action": "start"}
    if kind == "set_viewing_mode" and arg in viewing.MODES:
        return "set_viewing_mode", {"mode": arg}
    if kind == "move_camera" and _DEVICE.fullmatch(arg):
        return "move_camera", {"to_device_id": arg}
    return None


def _value(service: str, data: dict) -> str | None:
    if service == "focus_monitor":
        value = "focus_monitor"
    elif service == "launch_app":
        value = f"launch_app:{data.get('package')}"
    elif service == "run_camera_tour":
        value = f"run_camera_tour:{data.get('tour_id')}"
    elif service == "set_viewing_mode":
        value = f"set_viewing_mode:{data.get('mode')}"
    elif service == "move_camera":
        value = f"move_camera:{data.get('to_device_id')}"
    else:
        return None
    parsed = parse(value)
    return value if parsed is not None and parsed == (service, data) else None


def is_pro(value) -> bool:
    parsed = parse(value)
    if parsed is None:
        return False
    service, data = parsed
    return f"{DOMAIN}.{service}" in PRO_SERVICES or service == "set_viewing_mode" and data["mode"] != "normal"


def pro_tap(override) -> bool:
    """True when what a tile's OK runs needs Pro."""
    return (override or {}).get("tap_service") in PRO_SERVICES or is_pro(value_of(override))


def choices(box, keep=None) -> list[tuple[str, str]]:
    """Every action this TV offers now, as (value, label), then the saved one (keep) when it is not among them.

    Pro ones end in ' (Pro)'.
    """
    out: list[tuple[str, str]] = []
    apps = []
    for row in getattr(box, "tv_apps", None) or []:
        package, label = row.get("package"), row.get("label")
        if isinstance(package, str) and isinstance(label, str) and _PACKAGE.fullmatch(package):
            apps.append((label.strip() or package, package))
    for label, package in sorted(dict.fromkeys(apps), key=lambda item: item[0].casefold())[:_MAX_APPS]:
        out.append((f"launch_app:{package}", f"Open {label}{PRO_SUFFIX}"))
    try:
        tours = collection(box.entry.options)["items"]
    except TourError:
        tours = []
    for item in tours:
        if isinstance(item, dict) and isinstance(item.get("id"), str) and TOUR_ID_RE.match(item["id"]):
            out.append((f"run_camera_tour:{item['id']}", f"Start camera tour: {item.get('name') or item['id']}{PRO_SUFFIX}"))
    if (getattr(box, "data", None) or {}).get("viewing_v1") is True:
        for mode in viewing.MODES:
            value = f"set_viewing_mode:{mode}"
            out.append((value, f"Viewing mode: {mode.title()}{PRO_SUFFIX if is_pro(value) else ''}"))
    others = {key: other for key, other in box.hass.data[DOMAIN]["boxes"].items() if key != box.device_id}
    for key, other in sorted(others.items(), key=lambda item: item[1].entry.title.casefold()):
        out.append((f"move_camera:{key}", f"Move the camera to {other.entry.title}{PRO_SUFFIX}"))
    out.append(("focus_monitor", "Focus the camera monitor"))
    if parse(keep) is not None and keep not in {value for value, _ in out}:
        # An app or tour that this TV does not list now stays selected until the user picks something else.
        out.append((keep, _plain_label(box, keep) + (PRO_SUFFIX if is_pro(keep) else "")))
    return out


def _plain_label(box, value) -> str:
    """A label from the value alone, for an app or tour the TV does not list now."""
    service, data = parse(value)
    if service == "launch_app":
        return f"Open {data['package']}"
    if service == "run_camera_tour":
        return f"Start camera tour: {data['tour_id']}"
    if service == "move_camera":
        return f"Move the camera to {phones.name(box.hass, data['to_device_id'])}"
    return f"Viewing mode: {data['mode'].title()}" if service == "set_viewing_mode" else "Focus the camera monitor"


def label_of(box, value) -> str | None:
    """The label choices() gives a value, without the Pro suffix. None for anything this catalog does not offer."""
    for option, label in choices(box, keep=value):
        if option == value:
            return label[: -len(PRO_SUFFIX)] if label.endswith(PRO_SUFFIX) else label
    return None


def tap_override(box, value, label: str | None = None) -> dict:
    """The Quick Controls override keys that make OK run this action on this TV only."""
    parsed = parse(value)
    if parsed is None:
        raise ValueError("unknown Herald action")
    service, data = parsed
    text = label if label is not None else (label_of(box, value) or value)
    if text.endswith(PRO_SUFFIX):
        text = text[: -len(PRO_SUFFIX)]
    return {
        "tap_service": f"{DOMAIN}.{service}",
        "tap_data": {**data, "device_id": [box.device_id]},
        "tap_label": text[:40],
    }


def value_of(override) -> str | None:
    """The action an override runs, when it is one of these; None for other custom actions."""
    if not isinstance(override, dict):
        return None
    service = override.get("tap_service")
    if not isinstance(service, str) or not service.startswith(f"{DOMAIN}."):
        return None
    name = service.split(".", 1)[1]
    if name not in SERVICES:
        return None
    data = dict(override.get("tap_data") or {})
    data.pop("device_id", None)
    return _value(name, data)


async def run(box, value) -> bool:
    """Run the action on this TV only. False when it is unknown or the call fails."""
    parsed = parse(value)
    if parsed is None:
        return False
    service, data = parsed
    try:
        await box.hass.services.async_call(
            DOMAIN, service, {**data, "device_id": [box.device_id]}, blocking=True, context=Context()
        )
    except Exception as exc:  # noqa: BLE001 - a failed action is reported, never raised into the event loop
        _LOGGER.warning("Herald action %s failed: %s", value, exc)
        return False
    return True
