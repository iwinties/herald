"""Remote key gestures that run a Quick Controls tile or a Home Assistant action (PLAN-20261224-remote-key-actions).

Home Assistant keeps the choice in the TV entry's options. The TV only knows the gesture as `event` and sends
`remote.key`, so every receiver that offers remote keys works without an update.

PLAN-20261224-quick-controls-more adds Herald actions (`herald_actions`) as a third kind, and the same bindings for
buttons that the ADB remote monitor reports (option `adb_remote_actions`, Press and Hold only).
"""

import logging
import re
import time

from homeassistant.core import Context, callback

from . import herald_actions
from .client import ApiError
from .quick_controls import READONLY_DOMAINS

_LOGGER = logging.getLogger(__name__)

OPTION = "remote_key_actions"
SLOTS = ("press", "hold", "double")
KINDS = ("tile", "action", "herald")
# One press runs one action: a hold runs when it starts, never again when it ends.
GESTURE_SLOT = {"single_press": "press", "multi_press": "double", "long_press_start": "hold"}
ACTION_SERVICES = {
    "script": ("script", "turn_on"),
    "scene": ("scene", "turn_on"),
    "light": ("homeassistant", "toggle"),
    "switch": ("homeassistant", "toggle"),
    "fan": ("homeassistant", "toggle"),
    "input_boolean": ("homeassistant", "toggle"),
    "button": ("button", "press"),
    "input_button": ("input_button", "press"),
    "automation": ("automation", "trigger"),
}
ACTION_DOMAINS = list(ACTION_SERVICES)
MAX_KEYS = 16
KEY_ID = re.compile(r"[a-z0-9_]{1,32}")
ENTITY = re.compile(r"[a-z0-9_]+\.[a-z0-9_]+")
_ENTITY_MAX = 255
LABEL_MAX = 60
LABEL_BREAKS = re.compile(r"[\x00-\x1f\x7f-\x9f\u2028\u2029]+")


ADB_OPTION = "adb_remote_actions"
ADB_SLOTS = ("press", "hold")
ADB_GESTURE_SLOT = {"single_press": "press", "long_press_start": "hold"}


def _target(value):
    if isinstance(value, dict) and set(value) == {"type", "action"} and value["type"] == "herald":
        return dict(value) if herald_actions.parse(value["action"]) is not None else None
    if not isinstance(value, dict) or set(value) != {"type", "entity_id"}:
        return None
    kind, entity_id = value["type"], value["entity_id"]
    if (kind not in KINDS or not isinstance(entity_id, str) or len(entity_id) > _ENTITY_MAX
            or not ENTITY.fullmatch(entity_id)):
        return None
    if kind == "herald" or kind == "action" and entity_id.split(".", 1)[0] not in ACTION_SERVICES:
        return None
    return {"type": kind, "entity_id": entity_id}


def slot_value(target):
    """What the options flow shows for a saved slot: the entity ID, or the Herald action value."""
    return target["action"] if target["type"] == "herald" else target["entity_id"]


def slot_target(kind, value):
    """The saved slot for a kind and the value chosen in the options flow."""
    return {"type": "herald", "action": value} if kind == "herald" else {"type": kind, "entity_id": value}


def bindings(options):
    """The valid saved bindings by key ID. Anything malformed is left out."""
    raw = (options or {}).get(OPTION)
    if not isinstance(raw, dict):
        return {}
    result = {}
    for key_id, value in raw.items():
        if len(result) >= MAX_KEYS:
            break
        if not isinstance(key_id, str) or not KEY_ID.fullmatch(key_id) or not isinstance(value, dict):
            continue
        key_code = value.get("key_code")
        device = value.get("device")
        if type(key_code) is not int or not 1 <= key_code <= 400:
            continue
        if device is not None and not (isinstance(device, str) and 1 <= len(device) <= 64):
            continue
        slots = {slot: target for slot in SLOTS if (target := _target(value.get(slot))) is not None}
        if slots:
            result[key_id] = {"key_code": key_code, "device": device, **slots}
    return result


def updated(options, key_id, binding):
    """New options with one key's binding set, or removed when binding is None."""
    new = dict(options or {})
    current = bindings(options)
    if binding is None:
        current.pop(key_id, None)
    else:
        current[key_id] = binding
    if current:
        new[OPTION] = current
    else:
        new.pop(OPTION, None)
    return new


def matches(binding, mapping):
    """True when a saved binding belongs to this TV key: the same button on the same remote."""
    return (isinstance(binding, dict) and isinstance(mapping, dict)
            and mapping.get("key_code") == binding.get("key_code")
            and mapping.get("device") == binding.get("device"))


def tile_choices(hass, options):
    """Tiles of every saved Quick Controls panel that OK can act on, as (entity ID, label)."""
    from .panels import PanelError, collection

    options = options or {}
    sources = [options]
    try:
        sources.extend(record["options"] for record in collection(options)["panels"])
    except PanelError:
        pass
    seen = []
    for source in sources:
        if not isinstance(source, dict):
            continue
        overrides = source.get("quick_controls_overrides")
        overrides = overrides if isinstance(overrides, dict) else {}
        for entity_id in source.get("quick_controls") or []:
            if not isinstance(entity_id, str) or "." not in entity_id or entity_id in seen:
                continue
            override = overrides.get(entity_id)
            override = override if isinstance(override, dict) else {}
            if (entity_id.split(".", 1)[0] in READONLY_DOMAINS
                    and not (override.get("tap_service") or override.get("tap_target"))):
                continue
            seen.append(entity_id)
    choices = []
    for entity_id in seen:
        state = hass.states.get(entity_id)
        name = state.attributes.get("friendly_name") if state is not None else None
        if not isinstance(name, str) or not name:
            name = entity_id
        choices.append((entity_id, f"{name} ({entity_id})"))
    return choices


def _label(box, target):
    """What one bound gesture runs, in words, as the TV shows it."""
    if target["type"] == "herald":
        text = herald_actions.label_of(box, target["action"]) or "Herald action"
    else:
        entity_id = target["entity_id"]
        state = box.hass.states.get(entity_id)
        text = state.attributes.get("friendly_name") if state is not None else None
        if target["type"] == "tile":
            override = (box.entry.options.get("quick_controls_overrides") or {}).get(entity_id)
            text = f"Tile: {isinstance(override, dict) and override.get('name') or text or entity_id}"
        text = text or entity_id
    return LABEL_BREAKS.sub(" ", str(text)).strip()[:LABEL_MAX].strip()


def labels(box):
    """Text for each gesture Home Assistant runs something for, by key ID, for the TV's Remote keys screen."""
    keys = (box.remote_keys or {}).get("keys") if isinstance(box.remote_keys, dict) else None
    mappings = {k.get("id"): k for k in keys or [] if isinstance(k, dict)}
    result = {}
    for key_id, binding in bindings(box.entry.options).items():
        mapping = mappings.get(key_id)
        if not matches(binding, mapping):
            continue
        texts = {slot: text for slot in SLOTS
                 if slot in binding and mapping.get(slot) == "event" and (text := _label(box, binding[slot]))}
        if texts:
            result[key_id] = texts
    return result


async def async_push_labels(box):
    """Send the labels to a TV that shows them, when they changed since the last time."""
    async with box.remote_labels_lock:
        if (box.data or {}).get("remote_key_labels_v1") is not True or box.remote_keys_ready is not True:
            return
        wanted = labels(box)
        if wanted == box.remote_labels_sent:
            return
        try:
            await box.request("PUT", "remote_keys/labels", {"labels": wanted})
        except ApiError as exc:
            # The next change, or the TV coming back, tries again.
            _LOGGER.debug("Herald on %s: remote key labels were not saved (%s)", box.entry.title, exc.error)
            box.remote_labels_sent = None
        else:
            box.remote_labels_sent = wanted


@callback
def push_labels(box):
    """Send the labels in the background."""
    box.entry.async_create_background_task(box.hass, async_push_labels(box), "Herald remote key labels")


def dispatch(box, event):
    """Run what a fresh remote.key gesture is bound to. True when something was started."""
    slot = GESTURE_SLOT.get(event.get("gesture"))
    key_id = event.get("key")
    if not slot or not isinstance(key_id, str):
        return False
    binding = bindings(box.entry.options or {}).get(key_id)
    if binding is None or slot not in binding:
        return False
    if (box.data or {}).get("viewing_mode") == "guest":
        _LOGGER.debug("Remote key %s %s: not in Guest", key_id, slot)
        return False
    if box.remote_keys_ready is not True:
        _LOGGER.debug("Remote key %s %s: the TV's keys are not in yet", key_id, slot)
        return False
    keys = (box.remote_keys or {}).get("keys") if isinstance(box.remote_keys, dict) else None
    mapping = next((k for k in keys or [] if isinstance(k, dict) and k.get("id") == key_id), None)
    if not matches(binding, mapping) or mapping.get(slot) != "event":
        _LOGGER.debug("Remote key %s %s: the TV's key changed", key_id, slot)
        return False
    return run_slot(box, binding[slot], f"Remote key {key_id} {slot}", event.get("time"))


def run_slot(box, target, label, event_time=None):
    """Start what one gesture is bound to. True when something was started."""
    if target["type"] == "tile":
        qc = getattr(box, "quick_controls", None)
        when = event_time if event_time is not None else int(time.time() * 1000)
        started = bool(qc) and qc.press_tile(target["entity_id"], when)
        if not started:
            _LOGGER.debug("%s: the tile can't run from a button now", label)
        return started
    if target["type"] == "herald":
        job = herald_actions.run(box, target["action"])
    else:
        job = run_action(box.hass, target["entity_id"])
    box.entry.async_create_background_task(box.hass, job, f"Herald {label}")
    return True


def adb_bindings(options):
    """The valid saved ADB button bindings by key slug. Anything malformed is left out."""
    from .adb_remote import KEYS, key_slug

    raw = (options or {}).get(ADB_OPTION)
    if not isinstance(raw, dict):
        return {}
    slugs = {key_slug(key) for key in KEYS}
    result = {}
    for slug, value in raw.items():
        if len(result) >= MAX_KEYS:
            break
        if slug not in slugs or not isinstance(value, dict):
            continue
        slots = {slot: target for slot in ADB_SLOTS if (target := _target(value.get(slot))) is not None}
        if slots:
            result[slug] = slots
    return result


def adb_updated(options, slug, binding):
    """New options with one ADB button's binding set, or removed when binding is None or empty."""
    new = dict(options or {})
    current = adb_bindings(options)
    if binding:
        current[slug] = binding
    else:
        current.pop(slug, None)
    if current:
        new[ADB_OPTION] = current
    else:
        new.pop(ADB_OPTION, None)
    return new


def dispatch_adb(box, slug, gesture):
    """Run what an ADB remote button gesture is bound to. True when something was started."""
    from . import adb_remote, pro

    slot = ADB_GESTURE_SLOT.get(gesture)
    binding = adb_bindings(box.entry.options or {}).get(slug) if slot else None
    if binding is None or slot not in binding:
        return False
    if (box.data or {}).get("viewing_mode") == "guest":
        _LOGGER.debug("ADB button %s %s: not in Guest", slug, slot)
        return False
    if not pro.box_has_pro(box):
        _LOGGER.debug("ADB button %s %s: needs Herald Pro", slug, slot)
        return False
    cfg = adb_remote.configured(box)
    if cfg is None or not any(slug in {adb_remote.key_slug(k) for k in b.keys} for b in cfg.bindings):
        _LOGGER.debug("ADB button %s %s: the button is no longer monitored", slug, slot)
        return False
    return run_slot(box, binding[slot], f"ADB button {slug} {slot}")


async def run_action(hass, entity_id):
    call = ACTION_SERVICES.get(entity_id.split(".", 1)[0])
    state = hass.states.get(entity_id)
    if call is None or state is None or state.state == "unavailable":
        _LOGGER.debug("Remote key action %s is not available", entity_id)
        return False
    try:
        await hass.services.async_call(call[0], call[1], {"entity_id": entity_id}, blocking=True, context=Context())
    except Exception as exc:
        _LOGGER.warning("Remote key action %s failed: %s", entity_id, exc)
        return False
    return True
