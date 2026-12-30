"""Camera controls are event labels. Only an HA automation knows what a press does."""

from collections import OrderedDict
import logging
import re
import time
import unicodedata

import voluptuous as vol

from . import allowances

_LOGGER = logging.getLogger(__name__)

# Keep the public card/monitor APIs usable without the blueprint. A feed number is
# zero-based, just like stream_index on the resulting monitor button event.
CONTROLS = vol.All(
    [vol.Schema({
        vol.Required("id"): vol.All(str, vol.Match(r"^[A-Za-z0-9_-][A-Za-z0-9_.-]{0,63}\Z")),
        vol.Optional("label"): str,
        vol.Optional("icon"): str,
        vol.Optional("feed"): vol.All(int, vol.Range(min=0, max=15)),
    })],
    vol.Length(max=4),
)
MAX_BUTTONS = 6
LEGACY_BUTTONS = 3
UPDATE = "Update the TV app to 0.7.8 for more than three buttons"
EXPAND = {"id": "expand", "label": "Expand", "action": "expand"}
DISMISS = {"id": "dismiss", "label": "Dismiss", "action": "dismiss"}


def _short(text, limit=24):
    """Fit the TV's UTF-16 budget without bisecting a surrogate or a joined emoji."""
    text = " ".join(unicodedata.normalize("NFC", text).split())
    trimmed = text.encode("utf-16-le", "ignore")[:limit * 2].decode("utf-16-le", "ignore")
    if len(trimmed) < len(text):
        while trimmed and (trimmed.endswith("\u200d") or text[len(trimmed)] == "\u200d"
                           or unicodedata.combining(text[len(trimmed)])
                           or text[len(trimmed)] in "\ufe0e\ufe0f"):
            trimmed = trimmed[:-1]
    return trimmed.rstrip()


def _valid_icon(icon):
    if not isinstance(icon, str):
        return False
    if re.fullmatch(r"mdi:[a-z0-9-]{1,60}", icon):
        return True
    return (icon.startswith("emoji:") and 1 <= len(icon[6:]) <= 8
            and not any(c.isspace() or unicodedata.category(c) in {"Cc", "Cs"} for c in icon[6:]))


def buttons(controls, limit, *, navigation_first=False, empty_icons=False):
    """Keep every requested reply and Dismiss. Add Expand if there is room."""
    if not 0 <= len(controls) <= 4 or len(controls) + 1 > limit:
        raise ValueError(UPDATE)
    used = {"expand", "minimize", "dismiss"}
    ids = {"expand", "dismiss"}
    result = []
    for index, control in enumerate(controls, start=1):
        ident = control["id"]
        if ident in ids:
            raise ValueError("Choose different camera control IDs, excluding expand and dismiss")
        ids.add(ident)
        button = {"id": ident, "action": "event", "keep": True}
        if "icon" in control:
            if not _valid_icon(control["icon"]):
                raise ValueError("Choose an mdi: or emoji: icon for the camera control")
            button["icon"] = control["icon"]
        result.append(button)
        label = _short(control.get("label", ""))
        if not label:
            if "icon" not in button:
                raise ValueError("Give each camera control a label or an icon")
            continue
        if label.casefold() in used:
            base = _short(label, 20)
            n = index
            while label.casefold() in used:
                label = f"{base} ({n})"
                n += 1
        used.add(label.casefold())
        button["label"] = label
    navigation = [EXPAND.copy()] if len(result) + 2 <= limit else []
    navigation.append(DISMISS.copy())
    if (result or empty_icons) and all("label" not in button for button in result):
        for button in navigation:
            del button["label"]
            button["icon"] = "mdi:fullscreen" if button["action"] == "expand" else "mdi:close"
    return navigation + result if navigation_first else result + navigation


def validate_crop(crop):
    if (not isinstance(crop, dict) or not crop or set(crop) - {"x", "y", "zoom"}
            or any(type(value) is not int or not (100 <= value <= 300 if key == "zoom"
                                                  else 0 <= value <= 100)
                   for key, value in crop.items())):
        raise ValueError("Use whole crop percentages, x and y from 0 to 100 and zoom from 100 to 300")


def prepare(data, status, *, monitor=False):
    """Expand HA-only control labels per receiver. Never change a shared fan-out payload."""
    data = dict(data)
    limits = allowances.resolve(status)
    limit = status.get("max_card_buttons", LEGACY_BUTTONS)
    if type(limit) is not int or not LEGACY_BUTTONS <= limit <= MAX_BUTTONS:
        limit = LEGACY_BUTTONS
    style = data.get("style") or {}
    if style.get("camera_buttons") == "floating" and status.get("floating_icons_v1") is not True:
        data["style"] = {**style, "camera_buttons": "on_focus"}
    controls = data.pop("camera_controls", None)
    navigation_first = data.pop("camera_navigation_first", controls is not None
                                and limits.advertised and limits.card_buttons == 2)
    if navigation_first and controls is None:
        raise ValueError("Choose camera controls before setting navigation order")
    streams = data.get("streams", []) if monitor else []
    has_feed_buttons = any("buttons" in s for s in streams)
    wall = data.get("mode") == "wall"
    if controls is not None:
        if not data.get("id") or not (monitor or data.get("video")):
            raise ValueError("Camera controls need a card ID and video or a monitor")
        if "buttons" in data or has_feed_buttons:
            raise ValueError("Use camera controls or custom buttons, not both")
        if len({c["id"] for c in controls}) != len(controls):
            raise ValueError("Use a distinct control ID for each camera")
        # Keep the same navigation on feeds with no replies. Preserve labelled navigation
        # for legacy empty controls unless the caller explicitly chose floating icons.
        empty_icons = (style.get("camera_buttons") == "floating" or
                       bool(controls) and all(not c.get("label", "").strip() for c in controls))
        if any("feed" in c for c in controls):
            if (not monitor or wall or any(type(c.get("feed")) is not int
                                           or not 0 <= c["feed"] < len(streams) for c in controls)):
                raise ValueError("Choose a valid feed for every control on a single or rotating monitor")
            streams = data["streams"] = [
                {**s, "buttons": buttons([c for c in controls if c["feed"] == i], limit,
                                         navigation_first=navigation_first, empty_icons=empty_icons)}
                for i, s in enumerate(streams)
            ]
            has_feed_buttons = True
        else:
            # Only omit generated Expand. Dismiss and explicit replies are mandatory.
            free = status.get("free_card_buttons")
            layout_limit = limit
            if limits.advertised:
                layout_limit = max(len(controls) + 1, limits.card_buttons)
            elif (status.get("pro") is False and type(free) is int
                    and LEGACY_BUTTONS <= free < limit and len(controls) + 1 == free):
                layout_limit = free
            data["buttons"] = buttons(controls, layout_limit, navigation_first=navigation_first,
                                      empty_icons=empty_icons)
    if has_feed_buttons and (wall or status.get("monitor_buttons_v1") is not True):
        raise ValueError("Use a single or rotating monitor and TV app 0.7.8 for per-camera buttons")
    for source in [data, *streams]:
        if "buttons" in source and (not isinstance(source["buttons"], list)
                                    or len(source["buttons"]) > limit):
            raise ValueError(UPDATE if limit < MAX_BUTTONS else "Use up to six buttons")
        if monitor and limits.advertised and "buttons" in source:
            actions = [b.get("action") for b in source["buttons"] if isinstance(b, dict)]
            if actions.count("dismiss") != 1 or actions.count("expand") > 1:
                raise ValueError("Include exactly one Dismiss and at most one Expand per monitor layout")
    for video in streams if monitor else [data.get("video") or {}]:
        if "crop" in video:
            validate_crop(video["crop"])
            if status.get("camera_crop_v1") is not True:
                raise ValueError("Update the TV app to 0.7.8 to frame a camera")
    if limits.advertised:
        if monitor:
            allowances.check_monitor(data, limits)
        if has_feed_buttons and status.get("pro") is not True:
            raise allowances.Locked("per-camera buttons")
        if any(len(item.get("buttons", [])) > limits.card_buttons for item in [data, *streams]):
            count = "two" if limits.card_buttons == 2 else "four"
            note = " including Dismiss" if monitor or controls is not None else ""
            raise allowances.Locked(f"more than {count} buttons{note}")
    return data


def _first(buttons, room, monitor):
    """The first buttons that fit. A monitor keeps its Dismiss, wherever the caller put it."""
    kept = buttons[:room]
    if monitor and not any(isinstance(b, dict) and b.get("action") == "dismiss" for b in kept):
        dismiss = [b for b in buttons[room:] if isinstance(b, dict) and b.get("action") == "dismiss"]
        kept = kept[:room - 1] + dismiss[:1]
    return kept


def fit(data, status, *, monitor=False):
    """The request as this TV's limits allow it, the same prepared, and what was left out.

    A request inside the limits takes the path it always took. One that prepare refuses as Locked for a
    list that is too long keeps the first items, and one that asks for something Free has a plain fallback
    for gets the fallback. Then it is prepared again, so anything else the TV can't show stays an error.
    """
    try:
        return data, prepare(data, status, monitor=monitor), []
    except allowances.Locked:
        limits = allowances.resolve(status)
        fitted, cuts = allowances.fit_monitor(data, limits) if monitor else (dict(data), [])
        room, paid = limits.card_buttons, status.get("pro") is True
        controls, streams = fitted.get("camera_controls"), fitted.get("streams", []) if monitor else []
        if controls is not None and any("feed" in c for c in controls):
            if not paid:
                fitted["camera_controls"] = []
                cuts.append(allowances.Cut("camera_buttons", len(controls), 0))
        elif controls is not None:
            # Dismiss always takes one place.
            if len(controls) + 1 > room:
                fitted["camera_controls"] = controls[:room - 1]
                cuts.append(allowances.Cut("buttons", len(controls) + 1, room))
        else:
            own = [s["buttons"] for s in streams if isinstance(s.get("buttons"), list)]
            if own and not paid:
                fitted["streams"] = [{k: v for k, v in s.items() if k != "buttons"} for s in streams]
                cuts.append(allowances.Cut("camera_buttons", sum(map(len, own)), 0))
            if isinstance(fitted.get("buttons"), list) and len(fitted["buttons"]) > room:
                cuts.append(allowances.Cut("buttons", len(fitted["buttons"]), room))
                fitted["buttons"] = _first(fitted["buttons"], room, monitor)
        if not cuts:
            raise
    return fitted, prepare(fitted, status, monitor=monitor), cuts


class CameraControls:
    """Bind only offered controls to one connected TV. Never store speech or action data."""

    def __init__(self):
        self.active = OrderedDict()
        self.seen = OrderedDict()

    def sent(self, data, reply):
        key = data.get("id")
        if not key or reply.get("ok") is False:
            return
        self.active.pop(key, None)
        if (data.get("camera_controls") and reply.get("id", key) == key
                and reply.get("state") in ("showing", "waiting", "queued", "hidden")):
            binding = {c["id"]: c.get("feed") for c in data["camera_controls"]}
            floor = reply.get("event_seq")
            floor = floor if type(floor) is int and floor >= 0 else None
            if data.get("reply_session") and floor is None:
                return
            self.active[key] = (time.time(), binding, reply.get("category", data.get("category")),
                                floor, data.get("reply_session"),
                                data.get("mode", "single") if data.get("streams") else None)
            if len(self.active) > 128:
                self.active.popitem(last=False)

    def session_for(self, key):
        if isinstance(key, str) and key in self.active:
            return self.active[key][4]
        return None

    def clear(self, data):
        if "id" in data:
            self.active.pop(data["id"], None)
        elif data.get("all"):
            self.active.clear()
        elif "category" in data:
            for key, (_, _, category, _, _, _) in list(self.active.items()):
                if category == data["category"]:
                    self.active.pop(key)

    def receiver_restarted(self, offered, cards):
        """Forget the cards a TV lost when it restarted. One it has now was sent since then, and keeps its buttons."""
        shown = {row.get("id") for row in cards if row.get("state") in ("showing", "waiting", "queued", "hidden")}
        for key, offer in offered.items():
            if key not in shown and self.active.get(key) is offer:
                del self.active[key]
        self.seen.clear()

    def observe(self, event):
        """Return HA offer time once for a fresh, offered button on the right feed."""
        kind, key = event.get("type"), event.get("id")
        if not isinstance(key, str):
            return False
        if key not in self.active:
            return False
        button, seq, stamp = event.get("button"), event.get("seq"), event.get("time")
        offered, controls, _, floor, session, mode = self.active[key]
        if type(seq) is not int or seq < 1 or type(stamp) is not int:
            return False
        # A delayed press (or end) from before a same-ID replacement belongs
        # to the previous card. On older TVs allow up to 2 s of clock skew.
        if ((floor is not None and seq <= floor)
                or (floor is None and stamp < offered * 1000 - 2000)):
            return False
        if kind in ("card.ended", "card.skipped"):
            self.active.pop(key, None)
        if kind != "card.button" or not isinstance(button, str) or button not in controls:
            return False
        # A sequence after this offer proves order on the same receiver.
        # A fast TV clock must not invalidate that evidence. Older receivers
        # without a sequence boundary still need the two-sided clock check.
        age_ms = time.time() * 1000 - stamp
        if age_ms > 30000 or (floor is None and age_ms < -2000):
            _LOGGER.debug("Ignored a camera reply outside the allowed time window")
            return False
        if session and event.get("mode") != mode:
            return False
        feed = controls[button]
        if feed is not None and (type(event.get("stream_index")) is not int
                                 or event.get("stream_index") != feed):
            return False
        if seq in self.seen:
            return False
        self.seen[seq] = True
        if len(self.seen) > 256:
            self.seen.popitem(last=False)
        return offered
