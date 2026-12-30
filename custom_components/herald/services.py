"""Actions, target resolution and shared media preparation."""

import asyncio
import base64
import json
import logging
import math
import re
import time
from functools import partial
from hashlib import sha1, sha256
from pathlib import Path
from time import monotonic
from uuid import uuid4
from weakref import WeakValueDictionary

import aiohttp
import voluptuous as vol
from homeassistant.auth.permissions.const import POLICY_READ
from homeassistant.components import camera, media_source, tts
from homeassistant.const import CONF_VERIFY_SSL
from homeassistant.core import SupportsResponse, valid_entity_id
from homeassistant.exceptions import ServiceValidationError, Unauthorized
from homeassistant.helpers import config_validation as cv
from homeassistant.helpers import device_registry as dr, entity_registry as er
from homeassistant.helpers.aiohttp_client import async_get_clientsession
from homeassistant.helpers.network import get_url
from homeassistant.helpers.service import async_set_service_schema
from homeassistant.util import dt

from . import allowances, camera_actions, camera_health, const, panel_action, panels, phones, pro, push_stream, tours, tv_power, usage, viewing, webos_playback, webrtc
from .colors import uses_alpha_color
from .client import SAFE_ERRORS, ApiError, CallToAll
from .const import DOMAIN, MAX_CLIP, MAX_IMAGE
from .editor_fields import (
    BUTTONS, CHIP_TYPOGRAPHY, DETAILS, EFFECTS, MOTIFS, NAV_LAYOUTS, PRO_BUTTONS, TYPOGRAPHY,
    uses_card_effects, uses_motifs, valid_detail, valid_stops, valid_width,
)
from .preview import prepare_preview
from .quick_controls import BUILTIN_LOOKS
from .support import Announcement

KEY = vol.Match(r"^[A-Za-z0-9_-][A-Za-z0-9_.-]{0,63}\Z")
TARGET = {
    vol.Optional("device_id"): vol.All(cv.ensure_list, [str]),
    vol.Optional("entity_id"): vol.All(cv.ensure_list, [cv.entity_id]),
}
_LOGGER = logging.getLogger(__name__)
AUDIO = {
    "speakers": vol.All(cv.ensure_list, [cv.entity_id]),
    "request_id": KEY,
    "volume": vol.All(int, vol.Range(min=0, max=100)),
    "urgent": bool,
    "output": vol.In(["auto", "tv", "speaker"]),
    "audio_focus": vol.In(["none", "duck", "pause"]),
}
VOICE = {
    **AUDIO,
    "tts": cv.entity_id,
    "language": str,
    "options": dict,
    "chime": vol.Any(bool, str),
    "duck": bool,
}
VISIBILITY = vol.In(["always", "with_cards", "on_demand"])
# FontNames in the TV app: a built-in, system:<family> on the TV, or google:<Family>[:<weight>].
FONT = vol.Any(
    vol.In(["sans", "condensed", "serif", "mono", "light", "thin"]),
    vol.Match(r"^google:[A-Za-z0-9][A-Za-z0-9 ]{0,63}(:[1-9]00)?\Z"),
    vol.Match(r"^system:[a-z0-9][a-z0-9-]{0,63}\Z"),
)
WEIGHT = vol.In(["thin", "extralight", "light", "normal", "medium", "semibold", "bold", "extrabold", "black"])
def integer(value):
    if type(value) is not int:
        raise vol.Invalid("expected an integer")
    return value


def strict_bool(value):
    if type(value) is not bool:
        raise vol.Invalid("expected a boolean")
    return value


COLOR = vol.Match(r"^#(?:[0-9a-fA-F]{6}|[0-9a-fA-F]{8})\Z")  # #AARRGGBB needs style_v5
CHIP_FOCUS_STYLE = {
    "chip_focus_background": COLOR, "chip_focus_text_color": COLOR, "chip_focus_border_color": COLOR,
    "chip_tooltip_font": FONT, "chip_tooltip_font_weight": WEIGHT,
    "chip_tooltip_size": vol.In(["small", "medium", "large"]),
    "chip_tooltip_text_color": COLOR, "chip_tooltip_background": COLOR, "chip_tooltip_border_color": COLOR,
    "chip_tooltip_opacity": vol.All(integer, vol.In(range(0, 101, 5))),
    "chip_tooltip_corner": vol.In(["none", "small", "medium", "large", "pill"]),
    "chip_tooltip_border": vol.In(["none", "thin", "medium", "thick"]),
    "chip_tooltip_padding": vol.In(["compact", "normal", "roomy"]),
    "chip_tooltip_shadow": vol.In(["none", "soft", "strong"]),
}
STYLE_V2 = {
    "camera_header": vol.In(["bar", "overlay", "brief", "none"]),
    "live_badge": vol.In(["show", "dot", "dot_live", "hide"]),
    "live_badge_color": vol.Any("auto", COLOR),
    "camera_buttons": vol.In(["always", "on_focus", "floating"]),
    "wall_labels": vol.In(["show", "top", "hide"]),
    "media_fit": vol.In(["fit", "crop"]),
    "padding": vol.In(["compact", "normal", "roomy"]),
    "image_position": vol.In(["bottom", "left", "right"]),
    "max_lines": vol.All(integer, vol.Range(min=0, max=10)),
    "text_align": vol.In(["start", "center"]),
    "progress_bar": vol.In(["none", "bottom"]),
    "chip_size": vol.In(["small", "medium", "large"]),
    "chip_padding": vol.In(["compact", "normal", "roomy"]),
    "chip_gap": vol.In(["compact", "normal", "roomy"]),
}

def gradient_stops(value):
    if not valid_stops(value):
        raise vol.Invalid("Use auto or three ordered gradient stops, e.g. #142032@0,auto@45,#345678@100")
    return value


STYLE_V3 = {
    "gradient_stops": gradient_stops,
    "blur": vol.In(["none", "soft", "strong"]),
    "surface": vol.In(["flat", "tinted", "gradient", "sweep", "radial"]),
    "frame_accent": vol.In(["none", "brackets"]),
    "edge_glow": vol.In(["none", "top", "edges", "frame"]),
    "audio_focus": vol.In(["none", "duck", "pause"]),
}
# Icon-only camera buttons (PLAN-20261209-camera-icons-and-rtsp-setup T09); TVs report style_v4.
STYLE_V4 = {
    "camera_icon_buttons": vol.In(["bottom_end", "bottom_start", "top_end", "bar"]),
    "camera_icon_opacity": vol.All(integer, vol.Range(min=0, max=100)),
}
# Keep audio focus while the card is on screen (PLAN-20261209-doorbell-answer-mode T03); TVs report focus_hold_v1.
STYLE_V6 = {"focus_while_shown": bool}
# Visible remote focus ring (PLAN-20261210-media-gaps T03/T04); TVs report focus_ring_v1.
STYLE_FOCUS_RING = {"focus_ring": vol.In(["normal", "strong", "large"])}


def card_width(value):
    """The TV reads a percentage as a number. The action editor and templates can send it as text."""
    if isinstance(value, str) and re.fullmatch(r"[1-9][0-9]{1,2}", value) or isinstance(value, float) and value.is_integer():
        value = int(value)
    if not valid_width(value):
        raise vol.Invalid("Use auto, 20 to 100 (percent of the screen) or 384px to 1920px")
    return value


# Exact card width and button borders (tests/fixtures/look_fields_r1.json); TVs report card_width_v1 and button_border_v1.
STYLE_WIDTH = {"width": card_width}
STYLE_BUTTON_BORDER = {
    "button_border": vol.In(["none", "thin", "medium", "thick"]),
    "button_border_color": vol.Any("auto", COLOR),
    "button_focus_border_color": vol.Any("auto", COLOR),
}
# One button's own colors win over the card style. The TV checks its other fields.
OWN_BORDER = {"border_color": COLOR, "focus_border_color": COLOR}
BUTTON = vol.Schema({"style": vol.Schema(OWN_BORDER, extra=vol.ALLOW_EXTRA)}, extra=vol.ALLOW_EXTRA)


def _type_field(key, rule):
    if isinstance(rule, list):
        lo, hi, step = rule
        return vol.All(integer, vol.In(range(lo, hi + 1, step)))
    return vol.Any("inherit", FONT if key.endswith("_font") else WEIGHT)


def _detail_field(key):
    def validate(value):
        if not valid_detail(key, value):
            raise vol.Invalid(f"invalid {key}")
        return value
    return validate


STYLE_DETAILS = {k: _detail_field(k) for k in DETAILS}
STYLE_MOTIFS = {k: _detail_field(k) for k in MOTIFS}
CARD_EFFECTS = {
    **{k: _detail_field(k) for k in EFFECTS},
    "button_style": vol.In([*BUTTONS.split(), *PRO_BUTTONS]),
}
STYLE_TYPOGRAPHY = {k: _type_field(k, rule) for k, (_, rule) in TYPOGRAPHY.items()}
CARD_STYLE = {**STYLE_V2, **STYLE_V3, **STYLE_V4, **STYLE_V6, **STYLE_FOCUS_RING, **STYLE_WIDTH, **STYLE_BUTTON_BORDER, **STYLE_TYPOGRAPHY, **STYLE_DETAILS, **STYLE_MOTIFS, **CARD_EFFECTS}
CHIP_STYLE_V2 = {k: STYLE_V2[k] for k in ("chip_size", "chip_padding")}
CHIP_STYLE_V3 = {k: STYLE_V3[k] for k in ("blur", "surface", "gradient_stops")}
DISPLAY_V2_KEYS = {"clock_pill", "clock_date", "clock_seconds", "chip_max_visible", "chip_layout", "hud_on_card"}
DISPLAY_V3_KEYS = {
    "dnd", "chip_layouts", "chip_docks", "chip_dock_titles", "chip_dock_clocks",
    "chip_dock_colors", "chip_dock_opacities", "chip_dock_transitions", "hud_idle_timeout",
}
CHIP_POSITIONS = ("top_left", "top", "top_right", "bottom_left", "bottom", "bottom_right")


def _single_line(limit, label):
    def check(value):
        if (not isinstance(value, str) or not value.strip() or len(value) > limit
                or re.search(r"[\x00-\x1f\x7f-\x9f\u2028\u2029]", value)):
            raise vol.Invalid(f"use a single-line {label} of 1 to {limit} characters")
        return value
    return check


def _clock_hhmm(value):
    if isinstance(value, str):
        m = re.match(r"^([01][0-9]|2[0-3]):([0-5][0-9])(?::00)?\Z", value.strip())
        if m:
            return f"{m.group(1)}:{m.group(2)}"
    raise vol.Invalid("use 24-hour HH:MM time (for example, 22:00)")


button_label = _single_line(40, "chip action label")
step_hint = _single_line(24, "step hint")
alt_hint = _single_line(24, "second arrows hint")
sublabel_text = _single_line(40, "sublabel")
confirm_label_text = _single_line(40, "confirmation prompt")


def finite_number(value):
    if isinstance(value, bool) or not isinstance(value, (int, float)) or not math.isfinite(value):
        raise vol.Invalid("expected a finite number")
    return value


METER = vol.Schema({
    vol.Required("value"): vol.All(finite_number, vol.Range(min=-1000, max=10000)),
    "min": vol.All(finite_number, vol.Range(min=-1000, max=10000)),
    "max": vol.All(finite_number, vol.Range(min=-1000, max=10000)),
    "step": vol.All(finite_number, vol.Range(min=0.01, max=10000)),
    "unit": vol.All(str, vol.Length(max=8)),
    "color": COLOR,
    "style": vol.In(["bar", "ticks", "segmented"]),
})

def countdown_source(value):
    """A timer to read when the card is sent, or a date and time as Unix seconds."""
    if isinstance(value, str) and re.fullmatch(r"timer\.[a-z0-9_]+", value):
        return value
    try:
        # A time without a zone is in Home Assistant's own.
        seconds = int(dt.as_local(dt.parse_datetime(value) if isinstance(value, str) else value).timestamp())
    except (AttributeError, OverflowError, TypeError, ValueError):
        seconds = -1
    if not 0 <= seconds <= 4102444800:
        raise vol.Invalid("Use a date and time, such as 2026-12-24 18:00, or a running timer")
    return seconds


# MotionPresets.TRANSITIONS in the TV app.
TRANSITIONS = vol.In([
    "none", "fade", "slide_auto", "slide_left", "slide_right", "slide_top", "slide_bottom",
    "slide_auto_fade", "slide_left_fade", "slide_right_fade", "slide_top_fade", "slide_bottom_fade",
    "grow", "shrink", "grow_fade", "shrink_fade",
])
SPOKEN_FIELDS = {
    **VOICE,
    "announce": bool,
    "announce_text": str,
    "announce_timing": vol.In(["now", "with_voice"]),
}
LOOK_ID = vol.Match(r"^[a-z0-9_]{1,32}\Z")
# Phones that ring with the TVs and can take the one reply. Home Assistant's own app shows it.
PHONE_FIELDS = {
    "reply_phones": vol.All(cv.ensure_list, [vol.All(str, vol.Length(min=1))], vol.Length(max=phones.MAX_PHONES)),
    "phone_message": vol.All(str, vol.Length(max=500)),
    "phone_unlock": strict_bool,
}
FIELDS = {
    "run_camera_tour": {"tour_id": KEY, "action": vol.In(tours.ACTIONS),
                        "source": vol.In(("home_assistant", "tv"))},
    "set_viewing_mode": {"mode": vol.In(viewing.MODES), "exit_guest": bool},
    "set_audio": {
        "volume_tv": vol.All(integer, vol.Range(min=0, max=100)),
        "chime": strict_bool,
        "dnd": strict_bool,
        "volume_speaker": vol.All(integer, vol.Range(min=0, max=100)),
        "speaker_at_night": vol.In(["always", "urgent", "never"]),
    },
    "set_viewing_context": {
        "entities": vol.All(cv.ensure_list, [cv.entity_id], vol.Length(min=1, max=3)),
        "source_match": vol.All(str, vol.Length(max=128)),
        "source_key": KEY,
        "playback": vol.In(("playing", "paused", "stopped")),
        "source": KEY,
        "presence": KEY,
        "ttl_s": vol.All(integer, vol.Range(min=1, max=300)),
        "link": bool,
        "withdraw": bool,
    },
    "show_card": {
        **SPOKEN_FIELDS,
        "delivery": vol.In(("now", "on_pause", "next_available")),
        "wait_s": vol.All(integer, vol.Range(min=5, max=900)),
        "look": str,
        "id": KEY,
        "category": str,
        "title": str,
        "message": str,
        "live_text": bool,
        "countdown_until": countdown_source,
        "from": str,
        "buttons": vol.All([BUTTON], vol.Length(max=6)),
        "camera_controls": camera_actions.CONTROLS,
        "camera_navigation_first": bool,
        "first_reply": bool,
        **PHONE_FIELDS,
        "wake": bool,
        "turn_off_after": bool,
        "camera_toggle": bool,
        "toggle": bool,
        "metrics": [dict],
        "web": dict,
        "image": dict,
        "video": dict,
        "webos_playback": vol.In(const.WEBOS_PLAYBACK_MODES),
        "style": vol.Schema(CARD_STYLE, extra=vol.ALLOW_EXTRA),
        "priority": str,
        "icon": str,
    },
    "show_monitor": {
        "visibility": vol.In(["independent", "hud"]),
        "preload": vol.In(["on_demand", "next", "all"]),
        "mode": vol.In(["single", "rotate", "wall"]),
        "interval": vol.All(int, vol.Range(min=5, max=600)),
        "max": vol.All(int, vol.Range(min=1, max=9)),
        "start": vol.In(["minimized", "expanded"]),
        "streams": vol.All(cv.ensure_list, vol.Length(min=0, max=16), [vol.Any(str, dict)]),
        "urls": vol.All(cv.ensure_list, vol.Length(min=0, max=16), [str]),
        "buttons": vol.All(cv.ensure_list, vol.Length(min=1, max=6), [BUTTON]),
        "camera_controls": camera_actions.CONTROLS,
        "camera_navigation_first": bool,
        "first_reply": bool,
        **PHONE_FIELDS,
        "wake": bool,
        "webos_playback": vol.In(const.WEBOS_PLAYBACK_MODES),
        "id": KEY, "title": str, "category": str, "look": str, "icon": str,
        "style": vol.Schema(CARD_STYLE, extra=vol.ALLOW_EXTRA),
    },
    "set_hud": {"state": vol.In(["open", "closed"])},
    "set_quick_controls": panel_action.FIELDS,
    "select_quick_controls_panel": {"panel_id": KEY},
    "focus_monitor": {"id": KEY},
    "select_monitor_feed": {"id": KEY, "index": vol.All(int, vol.Range(min=0, max=15))},
    "launch_app": {
        "package": vol.All(str, vol.Length(min=1, max=160)),
        "uri": vol.All(str, vol.Length(min=1, max=2048)),
    },
    "media_command": {
        "command": vol.In([
            "play",
            "pause",
            "play_pause",
            "stop",
            "next",
            "previous",
            "volume_up",
            "volume_down",
            "mute",
            "home",
            "back",
        ]),
        "package": vol.All(str, vol.Length(min=1, max=160)),
    },
    "clear_card": {"id": KEY, "category": str, "all": vol.In([True])},
    "save_look": {"id": LOOK_ID, "name": str, "style": vol.Schema({**CHIP_FOCUS_STYLE, **CARD_STYLE}, extra=vol.ALLOW_EXTRA)},
    "delete_look": {"id": LOOK_ID},
    "set_display": {
        "clock_enabled": bool,
        "clock_visibility": VISIBILITY,
        "chip_visibility": VISIBILITY,
        "hud_close_visibility": vol.In(["always", "briefly", "never"]),
        "hud_on_card": vol.In(["pause", "keep", "close"]),
        "clock_format": vol.In(["system", "12h", "24h"]),
        "clock_font": FONT,
        "clock_weight": WEIGHT,
        "clock_placement": vol.In(["top_left", "top", "top_right", "bottom_left", "bottom", "bottom_right"]),
        "clock_stroke": vol.In(["none", "thin", "thick"]),
        "clock_shadow": vol.In(["none", "soft", "strong"]),
        "clock_pill": bool,
        "clock_date": vol.In(["none", "short", "full"]),
        "clock_seconds": bool,
        "chip_look": str,
        "chip_max_visible": vol.All(integer, vol.Range(min=1, max=10)),
        "chip_layout": vol.In(["row", "column", "grid", "look", "radial", "paged"]),
        "chip_layouts": vol.Schema({vol.In(CHIP_POSITIONS): vol.Any(None, vol.In(["row", "column", "grid", "look", "radial", "paged"]))}),
        "chip_docks": vol.Schema({vol.In(CHIP_POSITIONS): vol.Any(None, vol.In(["none", "scrim", "panel"]))}),
        "chip_dock_titles": vol.Schema({vol.In(CHIP_POSITIONS): vol.Any(None, "", _single_line(40, "dock title"))}),
        "chip_dock_clocks": vol.Schema({vol.In(CHIP_POSITIONS): vol.Any(None, bool)}),
        "chip_dock_colors": vol.Schema({vol.In(CHIP_POSITIONS): vol.Any(None, "", COLOR)}),
        "chip_dock_opacities": vol.Schema({vol.In(CHIP_POSITIONS): vol.Any(None, vol.All(integer, vol.In(range(0, 101, 5))))}),
        "chip_dock_transitions": vol.Schema({vol.In(CHIP_POSITIONS): vol.Any(None, vol.In(["slide", "fade", "none"]))}),
        "chip_grid_rows": vol.Schema({vol.In(CHIP_POSITIONS): vol.Any(None, vol.In(["staggered", "even"]))}),
        "hud_idle_timeout": vol.All(integer, vol.Range(min=0, max=600)),
        "status_edge_inset": vol.All(int, vol.Range(min=0, max=96)),
        "clock_size": vol.In(["small", "medium", "large", "xlarge", "huge"]),
        "clock_color": COLOR,
        "tint_color": COLOR,
        "tint_opacity": vol.In(range(0, 61, 5)),
        "night_start": _clock_hhmm,
        "night_end": _clock_hhmm,
        "dnd": bool,
        "video_decoder": vol.In(["auto", "hardware", "software"]),
    },
    "set_chip": {
        "look": str,
        "position": str,
        "id": KEY,
        "text": str,
        "sublabel": sublabel_text,
        "priority": vol.Any(str, int),
        "color": str,
        "icon": str,
        "expires": int,
        "visibility": VISIBILITY,
        "button": vol.Schema({
            vol.Required("id"): KEY,
            vol.Required("label"): button_label,
            "keep": bool,
            "step": bool,
            "step_hint": step_hint,
            "alt": bool,
            "alt_hint": alt_hint,
            "confirm": bool,
            "confirm_label": confirm_label_text,
        }),
        "occurrence": KEY,
        "outside_until": vol.All(integer, vol.Range(min=0, max=253402300799)),
        "countdown_until": vol.All(integer, vol.Range(min=0, max=253402300799)),
        "countdown_format": vol.In(["auto", "mmss", "short"]),
        "timer_entity": str,
        "state": vol.In(["on", "off"]),
        "kind": vol.In(["status", "control"]),
        "variant": vol.In(["chip", "tile", "compact", "square", "icon", "quick_control"]),
        "indicator": vol.In(["none", "toggle", "action", "level", "lock"]),
        "icon_animation": vol.In(["none", "spin", "pulse"]),
        "badge": _single_line(16, "badge"),
        "tile_size": vol.In(["auto", "compact", "medium", "tall"]),
        "on_color": COLOR,
        "order": vol.All(integer, vol.Range(min=0, max=999)),
        "meter": METER,
        "style": vol.Schema({
            **CHIP_FOCUS_STYLE,
            **CHIP_STYLE_V2,
            **CHIP_STYLE_V3,
            **STYLE_DETAILS,
            **STYLE_MOTIFS,
            **{k: STYLE_TYPOGRAPHY[k] for k in CHIP_TYPOGRAPHY},
            **STYLE_FOCUS_RING,
            "chip_shape": vol.In(["auto", "pill", "rounded", "rectangle", "circle"]),
            "icon_color": vol.Any("auto", COLOR),
            "text_color": COLOR,
            "background": COLOR,
            "opacity": vol.In(range(0, 101, 5)),
            "border": vol.In(["none", "thin", "medium", "thick"]),
            "border_color": COLOR,
            "transition_in": TRANSITIONS,
            "transition_out": TRANSITIONS,
            "font": FONT,
            "font_weight": WEIGHT,
        }),
    },
    "clear_chip": {"id": KEY},
    "announce": {
        **VOICE,
        "message": str,
        "media": str,
        "audio": str,
        "card": vol.Schema({
            "style": vol.Schema({**STYLE_WIDTH, **STYLE_BUTTON_BORDER, **STYLE_TYPOGRAPHY, **STYLE_DETAILS, **CARD_EFFECTS}, extra=vol.ALLOW_EXTRA),
        }, extra=vol.ALLOW_EXTRA),
        "show": bool,
        "from": str,
    },
    "play_sound": {**AUDIO, "media": str, "path": str},
    "stop": {},
    "restore_settings": {"snapshot": str},
    "create_pairing_invite": {
        "role": vol.In(["sender", "household", "manager", "admin"]),
        "client": vol.All(str, vol.Length(min=1, max=64)),
        "ttl": vol.All(integer, vol.Range(min=30, max=600)),
    },
    "revoke_pairing_invites": {
        "invite_id": vol.Match(r"^[0-9a-f]{8}\Z"),
    },
    "collect_diagnostics": {
        "run_probe": bool,
    },
}


class Failure(Exception):
    def __init__(self, stage, error, status=0, lost=False):
        self.lost = lost
        self.reply = {"ok": False, "stage": stage, "error": error, "status": status}
        if status == 409 and error == "output not available":
            self.reply["terminal"] = True


def _trimmed(box, action, reply, cuts):
    """Say in this TV's answer what its Free limits left out, and tell the owner once (repairs.free_limit)."""
    if not cuts:
        return reply
    from . import repairs

    for cut in cuts:
        repairs.free_limit(box.hass, box, action, cut)
    return {**reply, "trimmed": [{"kind": cut.kind, "left_out": cut.sent - cut.kept} for cut in cuts]}


class LeftOut(Failure):
    """A request a Free limit left out whole. Nothing goes to that TV, and its answer is ok: the automation runs on."""

    def __init__(self, box, action, cut):
        super().__init__("prepare", None, 200)
        self.reply = _trimmed(box, action, {**self.reply, "ok": True, "skipped": "free_limit"}, [cut])


# A camera's certificate check follows its own Home Assistant stream options (webrtc._verifies).
CAMERA_VERIFY = "verify_ssl applies to a stream URL; a camera follows its Home Assistant stream settings"


def one(data, keys):
    selected = [k for k in keys if k in data]
    if len(selected) != 1:
        raise ServiceValidationError("Select exactly one source or selector")
    return selected[0]


def once(factory):
    task = None

    async def get():
        nonlocal task
        if task is None:
            task = asyncio.create_task(factory())
        return await task

    return get


async def request(box, stage, method, path, body=None, retry=False):
    try:
        try:
            return await box.request(method, path, body)
        except ApiError as exc:
            if not (retry and exc.lost):
                raise
            return await box.request(method, path, body)
    except ApiError as exc:
        if exc.status == 402 and "allowances_v1" in (box.data or {}):
            box.hass.async_create_task(box.async_refresh_allowances())
        raise Failure(stage, exc.error, exc.status, exc.lost) from None


def note_unconfirmed(box, reply):
    """Whether a player took a media command. None from an older TV app, which doesn't say."""
    confirmed = reply.get("confirmed") if isinstance(reply, dict) else None
    if confirmed is False:
        _LOGGER.warning("%s: The TV app sent the key but no player confirmed it.", box.entry.title)
    return confirmed if isinstance(confirmed, bool) else None


async def cached(box, path):
    try:
        await request(box, "check", "GET", path)
    except Failure as exc:
        if exc.reply["status"] == 404:
            return False
        raise
    return True


def read_file(path, limit):
    with open(path, "rb") as file:
        data = file.read(limit + 1)
    if len(data) > limit:
        raise Failure("prepare", "media too large")
    return data


async def media_bytes(hass, data, limit):
    if "path" in data:
        path = Path(data["path"])
        if not await hass.async_add_executor_job(hass.config.is_allowed_path, path):
            raise Failure("prepare", "path not allowed")
        return await hass.async_add_executor_job(read_file, path, limit)
    if "camera" in data:
        content = (await camera.async_get_image(hass, data["camera"])).content
    elif "audio" in data:
        encoded = "".join(data["audio"].split())
        if len(encoded) > ((limit + 2) // 3) * 4:
            raise Failure("prepare", "media too large")
        content = base64.b64decode(encoded, validate=True)
    else:
        item = await media_source.async_resolve_media(hass, data["media"], None)
        if item.path:
            return await hass.async_add_executor_job(read_file, item.path, limit)
        url = item.url
        if url.startswith("/"):
            url = get_url(hass, allow_external=False) + url
        async with async_get_clientsession(hass).get(
            url, timeout=aiohttp.ClientTimeout(total=10), allow_redirects=False
        ) as reply:
            if reply.status != 200:
                raise Failure("prepare", "media unavailable")
            content = bytearray()
            async for chunk in reply.content.iter_chunked(65536):
                content.extend(chunk)
                if len(content) > limit:
                    raise Failure("prepare", "media too large")
    if not content or len(content) > limit:
        raise Failure("prepare", "invalid media size")
    return bytes(content)


async def prepare_card(hass, box, data):
    return await _prepare_card(hass, box, data)


async def _prepare_card(hass, box, data, *, playback_meta=None):
    card = dict(data)
    card_override = card.pop("webos_playback", None)
    try:
        card_override = webos_playback.normalize_override(card_override)
    except ServiceValidationError as exc:
        raise Failure("prepare", str(exc)) from None
    if "image" in card:
        image = card["image"]
        source = one(image, ("camera", "media", "path", "url", "key", "data", "icon"))
        if isinstance(image, dict) and "headers" in image:
            if source != "url":
                raise Failure("prepare", "headers apply only to an image url")
            try:
                cleaned = webrtc.validate_headers(image["headers"])
            except ServiceValidationError as exc:
                raise Failure("prepare", str(exc)) from None
            image = dict(image)
            if cleaned:
                image["headers"] = cleaned
            else:
                image.pop("headers", None)
            card["image"] = image
        if source in ("camera", "media", "path"):
            content = await media_bytes(hass, image, MAX_IMAGE)
            key = "img-" + sha256(content).hexdigest()[:20]
            path = "images/" + key
            if not await cached(box, path):
                await request(box, "upload", "PUT", path, content)
            card["image"] = {"key": key}
        elif source == "url" and isinstance(image.get("url"), str) and image["url"].startswith("/"):
            try:
                base = get_url(hass, prefer_external=False).rstrip("/")
            except Exception:
                raise Failure("prepare", "Home Assistant internal URL is not configured") from None
            card["image"] = {**image, "url": base + image["url"]}
    if "video" in card:
        video = dict(card["video"])
        video_override = video.pop("webos_playback", None)
        try:
            video_override = webos_playback.normalize_override(video_override)
            if (
                card_override is not None
                and video_override is not None
                and card_override != video_override
            ):
                raise ServiceValidationError(
                    "webos_playback on the action and inside video must match"
                )
            override = video_override if video_override is not None else card_override
            mode = webos_playback.effective_mode(box, override)
        except ServiceValidationError as exc:
            raise Failure("prepare", str(exc)) from None
        if isinstance(video.get("preview"), dict) and "headers" in video["preview"]:
            preview_obj = dict(video["preview"])
            if "url" not in preview_obj:
                raise Failure("prepare", "headers apply only to a preview url")
            try:
                cleaned = webrtc.validate_headers(preview_obj["headers"])
            except ServiceValidationError as exc:
                raise Failure("prepare", str(exc)) from None
            if cleaned:
                preview_obj["headers"] = cleaned
            else:
                preview_obj.pop("headers", None)
            video["preview"] = preview_obj
        transport = video.pop("transport", "auto")
        schemes = webrtc.schemes_of([box])
        transports = webrtc.transports_of([box])
        source_kind = one(video, ("url", "camera", "whep", "mjpeg", "snapshot"))
        # An older TV app has no software decoder, so there the decoder option says nothing.
        has_policy = webos_playback.decoder_policy_known(box)
        if source_kind == "camera":
            entity = video.pop("camera")
            if CONF_VERIFY_SSL in video:
                raise Failure("prepare", CAMERA_VERIFY)
            adaptive_decision = "primary"
            used_adaptive_image = False
            try:
                if transport not in webrtc.TRANSPORTS:
                    raise ServiceValidationError(
                        "Select transport auto, stream, webrtc, hls, push, mjpeg or snapshot"
                    )
                webrtc.validate_options(video, transports)
                ephemeral_ttl = webrtc.card_ephemeral_ttl(box, card)
                allow_ephemeral = ephemeral_ttl is not None
                signed_ttl = ephemeral_ttl or webrtc.SIGNED_CAMERA_TTL
                protect = mode == const.WEBOS_PLAYBACK_PROTECT
                if protect and has_policy and video.get("decoder") == "hardware":
                    raise ServiceValidationError(webos_playback.PROTECT_HARDWARE_REJECTED)
                soft_state = webos_playback.soft_h264(box)
                try_soft = (
                    protect
                    and has_policy
                    and soft_state is not False
                    and transport in ("auto", "stream", "webrtc")
                )
                soft_decoder = False
                if protect and transport in webos_playback.VIDEO_TRANSPORTS and not try_soft:
                    raise ServiceValidationError(webos_playback.PROTECT_VIDEO_REJECTED)
                if (
                    mode == const.WEBOS_PLAYBACK_AUTO
                    and transport == "auto"
                    and webos_playback.adaptive_enabled(getattr(box, "entry", None))
                ):
                    adaptive_decision = webos_playback.ensure(box).plan(entity)
                resolved = None
                if try_soft:
                    candidate = None
                    try:
                        candidate = await webrtc.resolve(
                            hass, entity, transport, schemes, transports,
                            # Home Assistant would start an HLS stream that this TV cannot decode itself.
                            allow_ephemeral=allow_ephemeral and "push" not in transports,
                            signed_ttl=signed_ttl,
                        )
                    except Exception:  # noqa: BLE001 - without a video source the images still work
                        if transport != "auto":
                            raise
                    if candidate is not None:
                        candidate = webrtc.add_fallback(
                            hass, entity, candidate, transport, transports, ephemeral_ttl,
                            edition=(box.data or {}).get("edition"),
                        )
                        if webos_playback.software_playable(candidate) and (
                            soft_state is True or "fallback" in candidate
                        ):
                            resolved = candidate
                            soft_decoder = True
                    if resolved is None and transport != "auto":
                        raise ServiceValidationError(webos_playback.PROTECT_VIDEO_REJECTED)
                if resolved is None and transport == "auto" and (
                    protect or adaptive_decision == "adaptive_image"
                ):
                    try:
                        resolved = await webos_playback.resolve_image_only(
                            hass, entity, schemes, transports,
                            allow_ephemeral=allow_ephemeral, signed_ttl=signed_ttl,
                        )
                        used_adaptive_image = not protect
                    except webos_playback.NoImageTransportError:
                        if protect:
                            raise
                if resolved is None:
                    resolved = await webrtc.resolve(
                        hass, entity, transport, schemes, transports,
                        allow_ephemeral=allow_ephemeral, signed_ttl=signed_ttl,
                    )
                    resolved = webrtc.add_fallback(
                        hass, entity, resolved, transport, transports, ephemeral_ttl,
                        edition=(box.data or {}).get("edition"),
                    )
                card_owner = card.get("id")
                if "push" in resolved and transport != "push" and webos_playback.is_webos_box(box):
                    _require_push_slots(push_stream.used_slots(box, exclude_owner=card_owner), 1)
            except ServiceValidationError as exc:
                if adaptive_decision == "probe_primary":
                    webos_playback.ensure(box).cancel_pending_probe(entity)
                raise Failure("prepare", str(exc)) from None
            except Exception:
                if adaptive_decision == "probe_primary":
                    webos_playback.ensure(box).cancel_pending_probe(entity)
                raise
            try:
                bound = webrtc.bind(box, resolved)
                try:
                    bound = push_stream.bind(box, bound, owner=card_owner)
                except Exception:
                    webrtc.sent(box, bound, "refused")
                    raise
                video.update(bound)
                if soft_decoder:
                    video["decoder"] = "software"
            except (webrtc.Full, push_stream.Full):
                if adaptive_decision == "probe_primary":
                    webos_playback.ensure(box).cancel_pending_probe(entity)
                raise Failure("prepare", "too many cameras") from None
            except (webrtc.Closed, push_stream.Closed):
                if adaptive_decision == "probe_primary":
                    webos_playback.ensure(box).cancel_pending_probe(entity)
                raise Failure("prepare", "TV unloaded") from None
            if playback_meta is not None:
                playback_meta.update(
                    effective_mode=mode,
                    requested_transport=transport,
                    is_probe=adaptive_decision == "probe_primary",
                    adaptive_image=used_adaptive_image,
                )
        else:
            is_protect = mode == const.WEBOS_PLAYBACK_PROTECT
            if is_protect and has_policy and video.get("decoder") == "hardware":
                raise Failure("prepare", webos_playback.PROTECT_HARDWARE_REJECTED)
            soft_decoder = is_protect and source_kind in ("url", "whep")
            if soft_decoder and not (
                has_policy
                and webos_playback.soft_h264(box) is True
                and (source_kind == "whep" or webos_playback.software_playable(video))
            ):
                raise Failure("prepare", webos_playback.PROTECT_VIDEO_REJECTED)
            try:
                video = await webrtc.typed(video, schemes, transports)
            except ServiceValidationError as exc:
                raise Failure("prepare", str(exc)) from None
            if soft_decoder:
                video["decoder"] = "software"
        if (
            mode == const.WEBOS_PLAYBACK_QUALITY
            and has_policy
            and any(kind in video for kind in ("url", "webrtc", "whep"))
        ):
            video.setdefault("decoder", "hardware")
        card["video"] = video
    return card


async def check_camera(hass, entity, user_id):
    """Refuse a live camera the calling user cannot read, before resolving it or minting a token."""
    if not isinstance(entity, str) or not valid_entity_id(entity) or not entity.startswith("camera."):
        raise ServiceValidationError("Select a camera entity")
    if user_id:
        user = await hass.auth.async_get_user(user_id)
        if not user or not user.permissions.check_entity(entity, POLICY_READ):
            raise ServiceValidationError("Camera access denied")


_DEFAULT_WALL_MAX = 4


def _require_push_slots(used, needed, page=None):
    capacity = push_stream.MAX_ACTIVE_PUMPS
    if not needed or used + needed <= capacity:
        return
    if needed > capacity:
        raise ServiceValidationError(
            f"Wall page {page} needs {needed} push feeds. Home Assistant can send {capacity} at once. "
            f"Set max: {capacity} or use direct MJPEG/snapshot URLs."
        )
    available = max(0, capacity - used)
    advice = f"Set max: {available}, close another camera" if available else "Close another camera"
    noun = "feed" if used == 1 else "feeds"
    raise ServiceValidationError(
        f"This TV has {used} active push {noun} (limit {capacity}). "
        f"{advice} or use a direct MJPEG/snapshot URL."
    )


def _monitor_shape(box, data):
    """The mode and wall page size this TV gets: its limits may turn rotation off or make a page smaller."""
    try:
        data, _ = allowances.fit_monitor(data, allowances.resolve(box.data))
    except allowances.RefreshRequired:
        pass
    return data.get("mode", "single"), data.get("max")


def check_monitor_capacity(
    box, streams, *, mode, monitor_id, wall_max=None, visibility="independent", auto_push=None,
):
    """Check simultaneous demand per page. Saved tours have only automatic sources."""
    if not webos_playback.is_webos_box(box):
        return
    used = 0 if visibility == "hud" else push_stream.used_slots(box, exclude_owner=monitor_id)
    if auto_push is None:
        auto_push = ["push" in stream for stream in streams]
    if mode != "wall":
        if visibility != "hud" and any(auto_push):
            _require_push_slots(used, 1)
        return
    size = wall_max or _DEFAULT_WALL_MAX
    for page, start in enumerate(range(0, len(streams), size), 1):
        # Keep explicit transport requests compatible. Late opens still share the runtime limit.
        if not any(auto_push[start:start + size]):
            continue
        count = sum("push" in stream for stream in streams[start:start + size])
        _require_push_slots(used, count, page)


async def prepare_monitor(
    hass,
    sources,
    user_id,
    schemes=webrtc.PLAYABLE,
    transports=webrtc.BASE_TRANSPORTS,
    *,
    box=None,
    webos_playback_override=None,
    mode="single",
    wall_max=None,
    monitor_id=None,
    visibility="independent",
):
    """Resolve monitor sources for a TV or a group with shared capabilities before opening a player.

    schemes: the video schemes every target TV plays (webrtc.schemes_of).
    transports: the video transports every target TV plays (webrtc.transports_of).
    """
    action_override = webos_playback.normalize_override(webos_playback_override)
    monitor_mode = mode or "single"
    if monitor_mode == "wall":
        if wall_max is None:
            page_size = _DEFAULT_WALL_MAX
        elif type(wall_max) is int and 1 <= wall_max <= 9:
            page_size = wall_max
        else:
            raise ServiceValidationError("Wall page size must be an integer from 1 to 9")
    else:
        page_size = 1
    base_playback_mode = (
        webos_playback.effective_mode(box, action_override)
        if box is not None
        else None
    )
    prepared = []
    auto_push = []
    for index, source in enumerate(sources):
        started = webrtc.perf_start()
        is_auto_push = False
        try:
            if isinstance(source, str):
                video = {"camera": source} if source.startswith("camera.") else {"url": source}
            else:
                video = dict(source)
            item_override = webos_playback.normalize_override(video.pop("webos_playback", None))
            if (
                action_override is not None
                and item_override is not None
                and action_override != item_override
            ):
                raise ServiceValidationError(
                    "webos_playback on the action and inside stream must match"
                )
            playback_mode = (
                webos_playback.effective_mode(
                    box, item_override if item_override is not None else action_override
                )
                if box is not None
                else base_playback_mode
            )
            transport = video.pop("transport", "auto")
            source_kind = one(video, ("camera", "url", "whep", "mjpeg", "snapshot"))
            if source_kind != "camera":
                if playback_mode == const.WEBOS_PLAYBACK_PROTECT and source_kind in ("url", "whep"):
                    raise ServiceValidationError(webos_playback.PROTECT_VIDEO_REJECTED)
                video = await webrtc.typed(video, schemes, transports)
            else:
                entity = video.pop("camera")
                if CONF_VERIFY_SSL in video:
                    raise ServiceValidationError(CAMERA_VERIFY)
                if transport not in webrtc.TRANSPORTS:
                    raise ServiceValidationError(
                        "Select transport auto, stream, webrtc, hls, push, mjpeg or snapshot"
                    )
                webrtc.validate_options(video, transports)
                await check_camera(hass, entity, user_id)
                state = hass.states.get(entity)
                if state is not None:
                    video.setdefault("name", state.name)
                resolving = webrtc.perf_start()
                try:
                    if playback_mode == const.WEBOS_PLAYBACK_PROTECT:
                        if transport in webos_playback.VIDEO_TRANSPORTS:
                            raise ServiceValidationError(webos_playback.PROTECT_VIDEO_REJECTED)
                        if transport == "auto":
                            resolved = await webos_playback.resolve_image_only(
                                hass,
                                entity,
                                schemes,
                                transports,
                                allow_ephemeral=False,
                            )
                        else:
                            resolved = await webrtc.resolve(
                                hass,
                                entity,
                                transport,
                                schemes,
                                transports,
                                allow_ephemeral=False,
                            )
                    elif (
                        playback_mode == const.WEBOS_PLAYBACK_AUTO
                        and transport == "auto"
                        and box is not None
                        and webos_playback.adaptive_enabled(getattr(box, "entry", None))
                        and webos_playback.ensure(box).prefers_adaptive_image(entity)
                        and "push" in transports
                    ):
                        resolved = await webrtc.resolve(
                            hass,
                            entity,
                            "push",
                            schemes,
                            transports,
                            allow_ephemeral=False,
                        )
                    else:
                        resolved = await webrtc.resolve(
                            hass,
                            entity,
                            transport,
                            schemes,
                            transports,
                            allow_ephemeral=False,
                        )
                    is_auto_push = "push" in resolved and transport != "push"
                    video.update(resolved)
                except ServiceValidationError:
                    webrtc.prepare_span("resolve_failed", resolving, index)
                    raise
                except Exception:
                    webrtc.prepare_span("resolve_failed", resolving, index)
                    raise ServiceValidationError("Camera stream unavailable") from None
                webrtc.prepare_span("resolve", resolving, index)
            item, _ = await prepare_preview(hass, {"video": video}, user_id)
            vid = item["video"]
            if isinstance(vid.get("preview"), dict) and "headers" in vid["preview"]:
                preview_obj = dict(vid["preview"])
                if "url" not in preview_obj:
                    raise ServiceValidationError("headers apply only to a preview url")
                cleaned = webrtc.validate_headers(preview_obj["headers"])
                if cleaned:
                    preview_obj["headers"] = cleaned
                else:
                    preview_obj.pop("headers", None)
                vid = {**vid, "preview": preview_obj}
            prepared.append(vid)
            auto_push.append(is_auto_push)
        except Exception:
            webrtc.prepare_span("prepare_failed", started, index)
            raise
        webrtc.prepare_span("prepare", started, index)
    check_monitor_capacity(
        box, prepared, mode=monitor_mode, monitor_id=monitor_id, wall_max=page_size,
        visibility=visibility, auto_push=auto_push,
    )
    return prepared


def _video_transport_kind(v):
    if "webrtc" in v:
        return "webrtc"
    if "whep" in v:
        return "whep"
    if "push" in v:
        return "push"
    if "mjpeg" in v:
        return "mjpeg"
    if "snapshot" in v:
        return "snapshot"
    url = v.get("url")
    if isinstance(url, str) and "/api/hls/" in url:
        return "hls"
    return "direct"


async def prepare_for_tv(hass, box, card, preview, *, playback_meta=None):
    if "video" not in card:
        return await _prepare_card(hass, box, card, playback_meta=playback_meta)
    report = {
        "preview": preview,
        "source": "camera" if "camera" in card["video"] else "url",
    }
    box.camera_prepare = report
    start = monotonic()
    try:
        result = await _prepare_card(hass, box, card, playback_meta=playback_meta)
        report["transport"] = _video_transport_kind(result.get("video", {}))
    except Exception:
        report["state"] = "failed"
        if preview == "offered":
            report["preview"] = "prepared_only"
        raise
    finally:
        report["prepare_ms"] = round((monotonic() - start) * 1000)
    report["state"] = "prepared"
    return result


async def send_bound(box, path, body, retry=False):
    """POST a request that may carry camera tokens and record its outcome for them.

    Accepted: the tokens are held. Refused (4xx) before any copy could have arrived: forgotten.
    Anything else, including cancellation or a refused retry after a lost reply: loose, so only
    they can be evicted when the table is full. An unloaded TV refuses before every attempt.
    """
    outcome, maybe_delivered = "unknown", False
    try:
        for again in (retry, False):
            if box.webrtc_closed:
                outcome = "refused"
                raise Failure("prepare", "TV unloaded")
            try:
                reply = await request(box, "request", "POST", path, body)
            except Failure as exc:
                if exc.lost:
                    maybe_delivered = True
                    if again:
                        continue
                if 400 <= exc.reply["status"] < 500 and not maybe_delivered:
                    outcome = "refused"
                raise
            outcome = "accepted"
            return reply
        raise AssertionError("unreachable")
    finally:
        webrtc.sent(box, body, outcome)
        push_stream.sent(box, body, outcome)


async def require_style_v2(box):
    if (box.data or {}).get("style_v2") is True:
        return
    status = await request(box, "prepare", "GET", "status")
    if status.get("style_v2") is not True:
        raise Failure("prepare", "Update the TV app to use the new style and display options")


def uses_style_v3(style):
    if not isinstance(style, dict):
        return False
    return bool(STYLE_V3.keys() & style.keys()) or style.get("layout") == "edge_glow"


async def require_style_v3(box, feature: str = "blur, surface, frame accent, or edge glow options"):
    if (box.data or {}).get("style_v3") is True:
        return
    status = await request(box, "prepare", "GET", "status")
    if status.get("style_v3") is not True:
        raise Failure("prepare", f"Update the TV app to use {feature}")


def uses_style_v4(style):
    return isinstance(style, dict) and bool(STYLE_V4.keys() & style.keys())


async def require_style_v4(box):
    if (box.data or {}).get("style_v4") is True:
        return
    status = await request(box, "prepare", "GET", "status")
    if status.get("style_v4") is not True:
        raise Failure("prepare", "Update the TV app to use camera icon button options")


async def require_style_v5(box):
    if (box.data or {}).get("style_v5") is True:
        return
    status = await request(box, "prepare", "GET", "status")
    if status.get("style_v5") is not True:
        raise Failure("prepare", "Update the TV app to use colors with alpha")


async def require_flag(box, flag, message):
    if (box.data or {}).get(flag) is True:
        return
    status = await request(box, "prepare", "GET", "status")
    if status.get(flag) is not True:
        raise Failure("prepare", message)


FOCUS_HOLD_MESSAGE = "update the TV app to pause playback while a card is shown"
MEDIA_HEADERS_MESSAGE = "update the TV app to send custom headers with image or camera URLs"
DETAIL_MESSAGE = "Update the TV app to 0.8.0 or later to use patterns and stripes, background effects or premium buttons"
STOPS_MESSAGE = "Update the TV app to use custom gradient stops"
TYPOGRAPHY_MESSAGE = "update the TV app to use individual typography"
GRID_ROWS_MESSAGE = "update the TV app to choose the rows of a grid"
CHIP_ALT_MESSAGE = "update the TV app to use a second pair of arrows on a chip"
FOCUS_RING_MESSAGE = "update the TV app to use the focus_ring style option"
CARD_WIDTH_MESSAGE = "update the TV app to use an exact card width"
BUTTON_BORDER_MESSAGE = "update the TV app to use button borders"
LIVE_TEXT_MESSAGE = "update the TV app to show live text"
NO_WEB_MESSAGE = "This TV can’t show web pages. Use a picture or a Metrics card"
NO_LOCAL_URL_MESSAGE = (
    "Home Assistant has no local address for the TV. Set one in Settings → System → Network → Home Assistant URL"
)


def _uses_media_headers(data):
    image = data.get("image")
    if isinstance(image, dict) and bool(image.get("headers")):
        return True
    video = data.get("video")
    if isinstance(video, dict) and (
        bool(video.get("headers"))
        or (isinstance(video.get("preview"), dict) and bool(video["preview"].get("headers")))
    ):
        return True
    streams = data.get("streams")
    if isinstance(streams, list) and any(
        isinstance(s, dict)
        and (
            bool(s.get("headers"))
            or (isinstance(s.get("preview"), dict) and bool(s["preview"].get("headers")))
        )
        for s in streams
    ):
        return True
    return False


NEW_BUILTIN_LOOKS_070 = pro.PRO_BUILTIN_LOOKS | frozenset({"viewport"})


async def _resolve_look(box, data, field="look"):
    """Resolve a typed name on its own TV. IDs, including migrated IDs, take precedence."""
    if field not in data:
        return data
    value = data[field].strip()
    if value in BUILTIN_LOOKS or value in getattr(box, "custom_look_ids", ()):
        resolved = value
    else:
        # A Look can be saved, renamed or deleted on the TV between HA snapshots.
        # Fetch the current list only for typed names or as yet unseen IDs.
        rows = (await request(box, "prepare", "GET", "looks")).get("looks", [])
        ids = {
            row["id"]: row.get("name")
            for row in rows if isinstance(row, dict) and isinstance(row.get("id"), str)
        }
        if value in ids:
            resolved = value
        else:
            matches = sorted(k for k, label in ids.items() if label == value and value)
            if not matches:
                raise Failure("prepare", "Unknown Look. Choose a preset or enter the exact saved name or ID on this TV.")
            if len(matches) > 1:
                raise Failure("prepare", "Several Looks have this name. Enter one of these IDs: " + ", ".join(matches))
            resolved = matches[0]
    # Multiple target TVs share the original service data.
    return data if resolved == data[field] else {**data, field: resolved}


MOTIF_MESSAGE = "update the TV app to use sculpted Look motifs and Look navigation"


async def _require_motifs(box, data):
    look = data.get("look") or data.get("chip_look")
    named = (isinstance(look, str) and look in pro.MOTIF_LOOKS
             and look not in getattr(box, "custom_look_ids", frozenset()))
    style = data.get("style") or {}
    layouts = data.get("chip_layouts") if isinstance(data.get("chip_layouts"), dict) else {}
    uses_nav = data.get("chip_layout") in NAV_LAYOUTS or any(v in NAV_LAYOUTS for v in layouts.values())
    if named or uses_motifs(style) or uses_nav:
        await require_flag(box, "look_motifs_v1", MOTIF_MESSAGE)


async def _require_details(box, data):
    look = data.get("look") or data.get("chip_look")
    named = (isinstance(look, str) and look in pro.DETAIL_LOOKS
             and look not in getattr(box, "custom_look_ids", frozenset()))
    style = data.get("style") or {}
    if named or uses_card_effects(style) or DETAILS.keys() & style.keys():
        await require_flag(box, "surface_detail_v1", DETAIL_MESSAGE)


async def _require_style(box, style, *, persistent=False):
    """Stored Looks and snapshot styles must round-trip without camera fallbacks."""
    if STYLE_V2.keys() & style.keys():
        await require_style_v2(box)
    if uses_style_v3(style):
        await require_style_v3(box)
    if uses_style_v4(style):
        await require_style_v4(box)
    if "focus_while_shown" in style:
        await require_flag(box, "focus_hold_v1", FOCUS_HOLD_MESSAGE)
    if "gradient_stops" in style:
        await require_flag(box, "gradient_stops_v1", STOPS_MESSAGE)
    if TYPOGRAPHY.keys() & style.keys():
        await require_flag(box, "typography_v1", TYPOGRAPHY_MESSAGE)
    if "focus_ring" in style:
        await require_flag(box, "focus_ring_v1", FOCUS_RING_MESSAGE)
    if STYLE_WIDTH.keys() & style.keys():
        await require_flag(box, "card_width_v1", CARD_WIDTH_MESSAGE)
    if STYLE_BUTTON_BORDER.keys() & style.keys():
        await require_flag(box, "button_border_v1", BUTTON_BORDER_MESSAGE)
    if persistent and style.get("camera_buttons") == "floating":
        await require_flag(box, "floating_icons_v1", "Update the TV app to 0.8.0 to save always-visible corner icons")
    if persistent and CHIP_FOCUS_STYLE.keys() & style.keys():
        await require_flag(box, "chip_actions_v1", "Update the TV app to use chip actions and reminder windows")


async def _require_button_colors(box, data):
    """A border color on a single button, also on the buttons of one camera in a monitor."""
    for part in (data, *(data.get("streams") or [])):
        buttons = part.get("buttons") if isinstance(part, dict) else None
        for button in buttons if isinstance(buttons, list) else []:
            style = button.get("style") if isinstance(button, dict) else None
            if isinstance(style, dict) and OWN_BORDER.keys() & style.keys():
                await require_flag(box, "button_border_v1", BUTTON_BORDER_MESSAGE)
                return


async def _prepare_card_payload(hass, box, data, preview, *, playback_meta=None, fitted=None):
    """`fitted` receives the request as this TV's limits allow it, and what they left out."""
    data = await _resolve_look(box, data)
    await _require_details(box, data)
    await _require_motifs(box, data)
    try:
        request, data, cuts = camera_actions.fit(data, box.data or {})
        if fitted is not None:
            fitted.update(request=request, cuts=cuts)
    except allowances.Locked as exc:
        raise Failure("prepare", pro.pro_required_message(box, str(exc)), 402) from None
    except ValueError as exc:
        raise Failure("prepare", str(exc)) from None
    style = data.get("style") or {}
    await _require_style(box, style)
    await _require_button_colors(box, data)
    if {"live_text", "countdown_until"} & data.keys():
        await require_flag(box, "live_text_v1", LIVE_TEXT_MESSAGE)
    if uses_alpha_color(data):
        await require_style_v5(box)
    if _uses_media_headers(data):
        await require_flag(box, "media_headers_v1", MEDIA_HEADERS_MESSAGE)
    if "metrics" in data:
        await require_style_v3(box, "Metrics cards")
    if "web" in data:
        await require_style_v3(box, "Lovelace and Web cards")
        if (box.data or {}).get("webview_available") is False:
            raise Failure("prepare", NO_WEB_MESSAGE)
    look = data.get("look")
    if (
        isinstance(look, str)
        and look in NEW_BUILTIN_LOOKS_070
        and look not in getattr(box, "custom_look_ids", frozenset())
    ):
        await require_style_v3(box, f"the {look} look")
    if isinstance(data.get("web"), dict):
        web = dict(data["web"])
        if "lovelace_path" in web:
            lp = web.pop("lovelace_path")
            if not isinstance(lp, str) or not lp.startswith("/"):
                raise Failure("prepare", "lovelace_path must start with /")
            if "url" in web:
                raise Failure("prepare", "use url or lovelace_path, not both")
            try:
                # The cloud address always ends at a sign-in page on the TV.
                base = get_url(hass, prefer_external=False, allow_cloud=False).rstrip("/")
            except Exception:
                raise Failure("prepare", NO_LOCAL_URL_MESSAGE) from None
            web["url"] = base + lp
        data = {**data, "web": web}
    return await prepare_for_tv(hass, box, data, preview, playback_meta=playback_meta)


async def card_action(hass, box, data, preview):
    if data.get("toggle") or data.get("camera_toggle"):
        # A live list prevents a stale HA cache toggling the wrong way after
        # manual dismissal, expiry or a receiver restart. Never clear by category.
        current = await request(box, "prepare", "GET", "cards")
        if any(row.get("id") == data["id"] and row.get("state") in
               ("showing", "queued", "hidden", "waiting") for row in current["cards"]):
            return await simple(hass, box, "clear_card", {"id": data["id"]}, preview)
        # A toggle can always close its own card, including after downgrade.
        await _preflight(box, "show_card", data)
    data = {k: v for k, v in data.items() if k not in ("toggle", "camera_toggle")}
    video = data.get("video")
    camera_entity = (
        video.get("camera")
        if isinstance(video, dict) and isinstance(video.get("camera"), str)
        else None
    )
    playback_meta, fitted = {}, {}
    card = await _prepare_card_payload(hass, box, data, preview, playback_meta=playback_meta, fitted=fitted)
    card = tv_power.outgoing(box, card)
    try:
        reply = await send_bound(box, "cards", card, retry=isinstance(card.get("announce"), dict))
    except Exception:
        if playback_meta.get("is_probe") and camera_entity:
            webos_playback.ensure(box).cancel_pending_probe(camera_entity)
        raise
    box.camera_controls.sent(fitted["request"], reply)
    box.cameras.record("show_card", data, reply)
    reply = _trimmed(box, "show_card", reply, fitted["cuts"])
    if "reply_session" in data:
        await hass.data[DOMAIN]["shared_replies"].catch_up(box, data)
    usage_feat = None
    if isinstance(card.get("monitor"), dict) and card["monitor"].get("mode") == "wall":
        usage_feat = "camera_wall"
    elif camera_entity or card.get("video"):
        usage_feat = "camera_alert"
    elif isinstance(card.get("announce"), dict):
        usage_feat = "tts_announce"
    elif card.get("look"):
        usage_feat = "custom_look"
    usage.schedule_activity(hass, usage_feat)
    if camera_entity and isinstance(reply, dict) and isinstance(reply.get("id"), str):
        camera_health.remember_card(box, reply["id"], camera_entity)
        if reply.get("state") == "skipped":
            if playback_meta.get("is_probe"):
                webos_playback.ensure(box).cancel_pending_probe(camera_entity)
        else:
            webos_playback.remember_card_attempt(
                box,
                reply["id"],
                camera_entity,
                card.get("video"),
                reply,
                playback_meta,
            )
    return reply


async def _preflight(box, name, data):
    """Test each TV before preparing shared streams, binding media or changing settings."""
    try:
        limits = await allowances.checked(box, live=name == "set_quick_controls")
        status = box.data or {}
        if name == "show_card" and "delivery" in data:
            await require_flag(box, "viewing_v1", "Update the TV app to set alert delivery")
            if data["delivery"] != "now" and status.get("pro") is False:
                raise allowances.Locked("waiting for playback")
        if name == "set_chip":
            shared = allowances.shared_chip_budget(status)
            if limits.advertised or shared:
                rows = (await request(box, "prepare", "GET", "chips"))["chips"]
                if cut := allowances.fit_chip(rows, data, limits, shared=shared):
                    raise LeftOut(box, name, cut)
        elif name == "restore_settings" and limits.advertised:
            rows = [r for r in box.snapshots if "snapshot" not in data or r["id"] == data["snapshot"]]
            if rows:
                custom = {row["id"] for row in rows[-1]["settings"].get("looks", [])}
                if len(custom) > limits.custom_looks:
                    current = (await request(box, "prepare", "GET", "looks"))["looks"]
                    saved = {r["id"] for r in current if not r.get("builtin")}
                    if not custom.issubset(saved):
                        raise allowances.Locked("more than three saved custom Looks")
        elif name == "save_look" and limits.advertised:
            rows = (await request(box, "prepare", "GET", "looks"))["looks"]
            allowances.check_look(rows, data["id"], limits)
        elif limits.advertised and name in ("show_card", "show_monitor", "announce"):
            card = data["card"] if name == "announce" else data
            camera_actions.fit(card, status, monitor=name == "show_monitor")
        return {"ok": True}
    except allowances.Locked as exc:
        raise Failure("prepare", pro.pro_required_message(box, str(exc)), 402) from None
    except ValueError as exc:
        raise Failure("prepare", str(exc)) from None


async def _wake(box, name, data):
    """Turn a TV on before anything is prepared for it. None when it was on already."""
    if not box.last_update_success:
        # The limits it reported while it was on. Don't turn a TV on for a card it will refuse.
        try:
            if allowances.resolve(box.data).advertised:
                camera_actions.fit(data, box.data, monitor=name == "show_monitor")
        except allowances.RefreshRequired:
            pass
        except allowances.Locked as exc:
            raise Failure("prepare", pro.pro_required_message(box, str(exc)), 402) from None
        except ValueError as exc:
            raise Failure("prepare", str(exc)) from None
    try:
        return await box.power.async_ready()
    except tv_power.PowerError as exc:
        raise Failure("prepare", str(exc)) from None


async def simple(hass, box, name, data, preview, *, monitor_auto_push=None):
    if name in ("show_monitor", "set_chip", "set_display"):
        data = await _resolve_look(box, data, "chip_look" if name == "set_display" else "look")
    if name in ("show_monitor", "save_look", "set_chip", "set_display"):
        await _require_details(box, data)
        await _require_motifs(box, data)
    needs_hud = (name == "set_hud" or name == "show_monitor" and "visibility" in data
                 or name == "set_display" and bool({"clock_visibility", "chip_visibility"} & data.keys()))
    if needs_hud:
        current = await request(box, "prepare", "GET", "settings")
        if "clock_visibility" not in current.get("display", {}):
            raise Failure("prepare", "update the TV app to use the HUD")
    if name in ("show_monitor", "save_look", "set_chip"):
        await _require_style(box, data.get("style") or {}, persistent=name == "save_look")
    if name == "show_monitor":
        await _require_button_colors(box, data)
    if name == "set_display" and (DISPLAY_V2_KEYS & data.keys() or data.get("hud_close_visibility") == "never"):
        await require_style_v2(box)
    if name in ("show_monitor", "save_look", "set_chip", "set_display") and uses_alpha_color(data):
        await require_style_v5(box)
    if name == "show_monitor" and _uses_media_headers(data):
        await require_flag(box, "media_headers_v1", MEDIA_HEADERS_MESSAGE)
    if name == "set_display" and (bool(DISPLAY_V3_KEYS & data.keys()) or data.get("chip_layout") in ("grid", *NAV_LAYOUTS)):
        await require_style_v3(box, "the new display, HUD dock, and Quick Controls options")
    if name == "set_display" and "chip_grid_rows" in data:
        await require_flag(box, "chip_grid_rows_v1", GRID_ROWS_MESSAGE)
    if name == "set_display" and "hud_close_visibility" in data:
        current = await request(box, "prepare", "GET", "settings")
        if "hud_close_visibility" not in current.get("display", {}):
            raise Failure("prepare", "update the TV app to change the Close HUD hint")
    if name == "set_display" and "video_decoder" in data:
        current = await request(box, "prepare", "GET", "settings")
        if "video_decoder" not in current.get("display", {}):
            raise Failure("prepare", "update the TV app to change the Video decoder setting")
    if name in viewing.SERVICES:
        result = await box.viewing.apply(name, data)
        if name == "set_viewing_mode":
            await box.async_request_refresh()
        return result
    if name == "set_audio":
        if not data:
            raise Failure("prepare", "select an audio option")
        speaker_fields = {
            k: data[k] for k in ("volume_speaker", "speaker_at_night") if k in data
        }
        if speaker_fields:
            outputs = (box.data or {}).get("outputs")
            if not isinstance(outputs, (list, tuple)):
                status = await request(box, "prepare", "GET", "status")
                outputs = status.get("outputs")
            if not isinstance(outputs, (list, tuple)) or "speaker" not in outputs:
                raise Failure("prepare", "output not available")
        audio_patch = {
            k: data[k]
            for k in ("volume_tv", "chime", "volume_speaker", "speaker_at_night")
            if k in data
        }
        patch = {}
        if audio_patch:
            patch["audio"] = audio_patch
        if "dnd" in data:
            patch["display"] = {"dnd": data["dnd"]}
        reply = await request(box, "request", "PUT", "settings", patch)
        try:
            await box.snapshot()
        except ApiError:
            pass
        box.async_update_listeners()
        return {"ok": reply["ok"], "revision": reply.get("revision")}
    if name == "set_quick_controls":
        return await panel_action.apply(hass, box, data)
    if name == "select_quick_controls_panel":
        manager = getattr(getattr(box, "quick_controls", None), "panels", None)
        if not manager or not manager.capable:
            raise Failure("check", "Update the TV app to select a saved Quick Controls panel", 409)
        try:
            selection = await manager.edit("choose", manager.describe()["revision"],
                                           panel_id=data["panel_id"], actor=data.get("_actor"))
            return {"ok": True, "panel_id": selection["active"], "revision": selection["revision"]}
        except panels.PanelError as exc:
            raise Failure("request", str(exc), exc.status) from None
    if name == "set_hud":
        return await request(box, "request", "PUT", "hud", {"open": data["state"] == "open"})
    if name == "show_card":
        card = {k: v for k, v in data.items() if k not in SPOKEN_FIELDS}
        if "urgent" in data and (box.data or {}).get("viewing_v1") is True:
            card["urgent"] = data["urgent"]
        if "announce" in data:
            card["announce"] = False
        return await card_action(hass, box, card, preview)
    if name == "show_monitor":
        try:
            fitted, prepared, cuts = camera_actions.fit(data, box.data or {}, monitor=True)
            monitor_id = prepared.get("id") or "monitor"
            if monitor_auto_push is not None:
                check_monitor_capacity(
                    box, prepared["streams"], mode=prepared.get("mode"), monitor_id=monitor_id,
                    wall_max=prepared.get("max"), visibility=prepared.get("visibility"),
                    auto_push=monitor_auto_push,
                )
            bound_mon = webrtc.bind_monitor(box, prepared)
            try:
                bound_mon = push_stream.bind_monitor(box, bound_mon, owner=monitor_id)
            except Exception:
                webrtc.sent(box, bound_mon, "refused")
                raise
            result = await send_bound(box, "monitors", tv_power.outgoing(box, bound_mon))
            box.camera_controls.sent(fitted, result)
            if "reply_session" in data:
                await hass.data[DOMAIN]["shared_replies"].catch_up(box, data)
            return _trimmed(box, name, result, cuts)
        except ServiceValidationError as exc:
            raise Failure("prepare", str(exc)) from None
        except allowances.Locked as exc:
            raise Failure("prepare", pro.pro_required_message(box, str(exc)), 402) from None
        except ValueError as exc:
            raise Failure("prepare", str(exc)) from None
        except (webrtc.Full, push_stream.Full):
            raise Failure("prepare", "too many cameras") from None
        except (webrtc.Closed, push_stream.Closed):
            raise Failure("prepare", "TV unloaded") from None
        except Failure as exc:
            if exc.reply["status"] == 404:
                raise Failure("request", "update the TV app to use camera monitors", 404) from None
            raise
    if name == "focus_monitor":
        path = "monitors/" + data["id"] + "/focus" if "id" in data else "monitors/focus"
        return await request(box, "request", "POST", path, {})
    if name == "select_monitor_feed":
        if (box.data or {}).get("pro") is False:
            raise Failure("prepare", "Herald Pro required for switching monitor feeds")
        await require_flag(box, "monitor_select_v1", "update the TV app to switch monitor feeds from Home Assistant")
        path = "monitors/" + data.get("id", "monitor") + "/select"
        return await request(box, "request", "POST", path, {"index": data["index"]})
    if name == "launch_app":
        await require_flag(
            box,
            "tv_control_v1",
            "update the TV app to launch TV apps from Home Assistant",
        )
        if (box.data or {}).get("pro") is False:
            raise Failure("prepare", pro.pro_required_message(box, "TV app launch"), 402)
        return await request(box, "request", "POST", "tv/launch", data)
    if name == "media_command":
        await require_flag(
            box,
            "tv_control_v1",
            "update the TV app to send TV media commands from Home Assistant",
        )
        if (box.data or {}).get("pro") is False:
            raise Failure(
                "prepare", pro.pro_required_message(box, "TV media control"), 402
            )
        if data.get("package") and data["command"] in (
            "play", "pause", "play_pause", "stop", "next", "previous"
        ):
            await require_flag(
                box, "media_target_v1",
                "update the TV app to target playback without sending a system media key",
            )
        reply = await request(box, "request", "POST", "tv/media", data)
        return {**reply, "confirmed": note_unconfirmed(box, reply)}
    if name == "set_display":
        if not data:
            raise Failure("prepare", "select a display option")
        reply = await request(box, "request", "PUT", "settings", {"display": data})
        return {"ok": reply["ok"], "revision": reply.get("revision")}
    if name in ("set_chip", "save_look") and (
        {"button", "occurrence", "outside_until"} & data.keys() or CHIP_FOCUS_STYLE.keys() & data.get("style", {}).keys()
    ):
        status = await request(box, "prepare", "GET", "status")
        if status.get("chip_actions_v1") is not True:
            raise Failure("prepare", "Update the TV app to use chip actions and reminder windows")
    if name == "set_chip" and data.get("style"):
        # Older receivers ignore unknown top-level chip fields; verify support before writing.
        known = box.snapshots[-1]["settings"] if box.snapshots else {}
        if "clock_enabled" not in known.get("display", {}):
            current = await request(box, "prepare", "GET", "settings")
            if "clock_enabled" not in current.get("display", {}):
                raise Failure("prepare", "update the TV app to style chips")
    if name == "set_chip" and "visibility" in data:
        # Older receivers ignore the field and would show the chip by the TV's policy.
        current = await request(box, "prepare", "GET", "settings")
        if "hud_close_visibility" not in current.get("display", {}):
            raise Failure("prepare", "update the TV app to set chip visibility")
    if name in ("save_look", "delete_look"):
        fields = dict(data)
        path = "looks/" + fields.pop("id")
        if name == "delete_look":
            return await request(box, "request", "DELETE", path)
        return await request(box, "request", "PUT", path, fields)
    if name == "clear_card":
        if one(data, ("id", "all", "category")) == "id":
            result = await request(box, "request", "DELETE", "cards/" + data["id"])
        else:
            result = await request(box, "request", "POST", "cards/clear", data)
        box.camera_controls.clear(data)
        return result
    if name == "stop":
        return await request(box, "request", "POST", "stop", {})
    if name == "create_pairing_invite":
        await require_flag(
            box,
            "remote_pairing_v1",
            "update the TV app to create remote pairing invites",
        )
        payload = {
            "role": data.get("role", "sender"),
            "ttl": data.get("ttl", 300),
        }
        if "client" in data:
            payload["client"] = data["client"]
        return await request(box, "request", "POST", "clients/invite", payload)
    if name == "revoke_pairing_invites":
        await require_flag(
            box,
            "remote_pairing_v1",
            "update the TV app to revoke remote pairing invites",
        )
        path = (
            "clients/invites/" + data["invite_id"]
            if "invite_id" in data
            else "clients/invites"
        )
        return await request(box, "request", "DELETE", path)
    if name == "collect_diagnostics":
        from . import diagnostics as diag

        run_probe = data.get("run_probe") is True
        reply = {"ok": True}
        if run_probe:
            probe_result = None
            if (box.data or {}).get("diagnostics_v1") is not True:
                probe_status = "unsupported"
            else:
                try:
                    raw_probe = await box.request("POST", "diagnostics/probe", {})
                except ApiError as exc:
                    if exc.status == 409 and exc.error == "busy":
                        probe_status = "busy"
                    elif exc.status == 404:
                        probe_status = "unsupported"
                    else:
                        probe_status = "error"
                except Exception:  # noqa: BLE001
                    probe_status = "error"
                else:
                    probe_result = diag.receiver_probe(raw_probe)
                    if probe_result is None:
                        probe_status = "error"
                    elif probe_result.get("ok") is False:
                        probe_status = "failed"
                    elif (
                        probe_result.get("checks", {}).get("ui_connected") is False
                        and probe_result.get("checks", {}).get("webrtc_offer") == "skipped"
                    ):
                        probe_status = "skipped"
                    else:
                        probe_status = "ok"
            reply["probe_status"] = probe_status
            if probe_result is not None:
                reply["probe"] = probe_result
        reply["diagnostics"] = await diag.async_get_config_entry_diagnostics(hass, box.entry)
        return reply
    if name == "restore_settings":
        rows = [
            s
            for s in box.snapshots
            if "snapshot" not in data or s["id"] == data["snapshot"]
        ]
        if not rows:
            raise Failure("prepare", "unknown snapshot")
        payload = rows[-1]["settings"]
        if payload.get("display", {}).get("chip_grid_rows"):
            await require_flag(box, "chip_grid_rows_v1", GRID_ROWS_MESSAGE)
        elif (box.data or {}).get("chip_grid_rows_v1") is not True:
            # An older TV app refuses the setting, even when it is empty.
            payload = {**payload, "display": {
                k: v for k, v in payload.get("display", {}).items() if k != "chip_grid_rows"
            }}
        if uses_alpha_color(payload):
            await require_style_v5(box)
        for part in (payload.get("display", {}), *payload.get("categories", []), *payload.get("looks", [])):
            if isinstance(part, dict):
                await _require_details(box, part)
                await _require_style(box, part.get("style") or {}, persistent=True)
        if (box.data or {}).get("style_v3") is True:
            payload = {**payload, "replace": True}
        return await request(box, "request", "PUT", "settings", payload)
    original = data
    data = dict(data)
    path = "chips/" + data.pop("id")
    if name == "clear_chip":
        return await request(box, "request", "DELETE", path)
    if "timer_entity" in data:
        entity_id = data.pop("timer_entity")
        st = hass.states.get(entity_id)
        if st is None or st.state in ("idle", "unavailable", "unknown"):
            try:
                return await request(box, "request", "DELETE", path)
            except Failure as exc:
                if exc.reply.get("status") == 404:
                    return {"ok": True}
                raise
        label = data.get("text") or st.attributes.get("friendly_name") or entity_id.split(".", 1)[-1]
        if st.state == "active":
            raw_end = st.attributes.get("finishes_at")
            finishes = dt.parse_datetime(raw_end) if isinstance(raw_end, str) else None
            if finishes is None:
                raise Failure("prepare", "timer has no finishes_at timestamp")
            until = int(finishes.timestamp())
            data["countdown_until"] = until
            data.setdefault("text", cut(label, 28))
            data.setdefault("icon", "mdi:timer-outline")
            data.setdefault("expires", max(1, min(604800, until - int(time.time()) + 15)))
        elif st.state == "paused":
            rem = st.attributes.get("remaining") or ""
            suffix = f" · Paused ({rem})" if rem else " · Paused"
            data["text"] = cut(label + suffix, 40)
            data.setdefault("icon", "mdi:timer-pause-outline")
            data.pop("countdown_until", None)
            data.pop("countdown_format", None)
        else:
            raise Failure("prepare", f"unsupported timer state: {st.state}")
    if isinstance(data.get("button"), dict):
        btn = dict(data["button"])
        if btn.get("step") is False and "step_hint" not in btn:
            btn.pop("step", None)
        if btn.get("alt") is False and "alt_hint" not in btn:
            btn.pop("alt", None)
        if btn.get("confirm") is False and "confirm_label" not in btn:
            btn.pop("confirm", None)
        data["button"] = btn
    if {"countdown_until", "countdown_format"} & data.keys():
        await require_style_v3(box, "countdown timer chips")
    elif {"state", "kind", "sublabel", "variant", "indicator", "order", "meter", "icon_animation", "badge", "tile_size", "on_color"} & data.keys() or (
        isinstance(data.get("button"), dict)
        and bool({"step", "step_hint", "confirm", "confirm_label"} & data["button"].keys())
    ):
        await require_style_v3(box, "stateful Quick Controls chip options")
    if isinstance(data.get("button"), dict) and {"alt", "alt_hint"} & data["button"].keys():
        await require_flag(box, "chip_alt_v1", CHIP_ALT_MESSAGE)
    if "timer_entity" in original:
        await _preflight(box, "set_chip", {**data, "id": original["id"]})
    return await request(box, "request", "PUT", path, data)


async def guarded(job):
    try:
        reply = await job
        return {**reply, "stage": "request", "status": 200, "error": None}
    except Failure as exc:
        return exc.reply
    except Exception:
        return Failure("prepare", "preparation failed").reply


async def in_turn(late, target, send, *args):
    """Send to one TV. A TV in `late` has to answer first, which holds up nothing but its own card."""
    if target in late:
        await late[target]()
    return await send(*args)


JAVA_SPACE = "".join(map(chr, range(0x21)))


def cut(text, units):
    raw = text.encode("utf-16-le", "surrogatepass")[: units * 2]
    if raw and 0xD800 <= int.from_bytes(raw[-2:], "little") <= 0xDBFF:
        raw = raw[:-2]
    return raw.decode("utf-16-le", "surrogatepass")


def without_tokens(text):
    """Live text keeps changing on the TV, so speech leaves the clock and the time left out (live_text_r1.json)."""
    if "{clock}" not in text and "{remaining}" not in text:
        return text
    return re.sub(r" {2,}", " ", text.replace("{clock}", "").replace("{remaining}", "")).strip()


def spoken_text(data):
    # Without live_text a card shows these words as they are, and so does its speech.
    plain = without_tokens if data.get("live_text") is True else str
    if "announce_text" in data:
        text = plain(data["announce_text"]).strip(JAVA_SPACE)
    else:
        title = cut(plain(data.get("title", "")), 120).strip(JAVA_SPACE)
        message = cut(plain(data.get("message", "")), 1000).strip(JAVA_SPACE)
        if title and message:
            text = title + (" " if title.endswith((".", "!", "?")) else ". ") + message
        else:
            text = title or message
    if not text:
        raise ServiceValidationError("text is empty")
    return cut(text, 500)


# TVs start to speak together, also one just out of standby that needs a few seconds for its check.
# One that is still silent this long after the first answer follows on its own.
SPEECH_GRACE = 3


async def prepare_speech(hass, source, data, boxes, *, chime, late):
    """A task with what each TV needs to speak, and the clip for speakers.

    Returns when the TVs that answer are ready. A task that is still running belongs to a TV that isn't there.
    """
    speakers = hass.data[DOMAIN]["speakers"]
    defaults = speakers.options
    if source == "message" and "tts" not in data and defaults.get("default_tts"):
        data = {**data, "tts": defaults["default_tts"]}
        if "language" not in data and "default_language" in defaults:
            data["language"] = defaults["default_language"]
        if "default_tts_options" in defaults:
            data["options"] = {
                **defaults["default_tts_options"],
                **data.get("options", {}),
            }

    async def generate():
        if source != "message":
            return await media_bytes(
                hass, data, MAX_IMAGE if source == "audio" else MAX_CLIP
            )
        tts_id = tts.generate_media_source_id(
            hass,
            data["message"],
            data.get("tts"),
            data.get("language"),
            data.get("options"),
            False,
        )
        _, content = await tts.async_get_media_source_audio(hass, tts_id)
        if not content or len(content) > MAX_CLIP:
            raise Failure("prepare", "invalid speech size")
        return content

    content = once(generate)
    path = None
    if source == "message" and "tts" in data:
        material = "|".join(
            [
                data["tts"],
                data.get("language", ""),
                json.dumps(data.get("options", {}), sort_keys=True),
                data["message"],
            ]
        )
        key = "tts-" + sha1(material.encode()).hexdigest()
        path = "clips/" + key
    elif source in ("media", "path"):
        try:
            blob = await content()
        except Exception:
            raise Failure("prepare", "media unavailable") from None
        label = re.sub(r"[^a-zA-Z0-9_-]+", "-", Path(data[source]).stem)[:80] or "media"
        key = f"sound-{label}-{sha256(blob).hexdigest()[:12]}"
        path = "clips/" + key
    checks = {k: asyncio.create_task(cached(b, path)) for k, b in boxes.items() if path and k not in late}

    async def payload_for(target, box):
        if target in late:
            await late[target]()
        if path:
            hit = await (checks[target] if target in checks else cached(box, path))
            payload = {"clip": key}
            if not hit:
                try:
                    blob = await content()
                except Exception:
                    if source != "message":
                        raise
                    payload = {"text": data["message"]}
                else:
                    await request(box, "upload", "PUT", path, blob)
        elif source == "audio":
            payload = {"audio": base64.b64encode(await content()).decode()}
        else:
            payload = {"text": data["message"]}
        return payload

    async def cast_clip():
        if not hass.config.internal_url:
            raise ValueError("no internal url")
        return await speakers.prepare(await content(), chime)

    present = [k for k in boxes if k not in late]
    payloads = {k: asyncio.create_task(payload_for(k, b)) for k, b in boxes.items()}
    try:
        if checks:
            await asyncio.wait(checks.values(), return_when=asyncio.FIRST_COMPLETED)
            await asyncio.wait(checks.values(), timeout=SPEECH_GRACE)
            present = [k for k in present if checks[k].done()]
        if present:
            await asyncio.wait([payloads[k] for k in present])
    except asyncio.CancelledError:
        for task in (*checks.values(), *payloads.values()):
            task.cancel()
        raise
    return payloads, once(cast_clip)


def countdown_end(hass, entity_id):
    """When a running timer ends, in Unix seconds. The TV counts down to it on its own."""
    timer = hass.states.get(entity_id)
    if timer is None or timer.state != "active":
        raise ServiceValidationError(f"{entity_id} is not running. Start the timer first or enter a date and time")
    try:
        return countdown_source(timer.attributes.get("finishes_at"))
    except vol.Invalid:
        raise ServiceValidationError(f"{entity_id} has no end time") from None


def _has_spoken_text(data):
    try:
        spoken_text(data)
        return True
    except ServiceValidationError:
        return False


def _effective_category_announces(box, raw_category):
    """Mirror receiver category fallback (API.md:655): unknown category falls back to 'general'."""
    raw = getattr(box, "categories", None)
    if isinstance(raw, list):
        categories = {
            row["id"]: row
            for row in raw
            if isinstance(row, dict) and isinstance(row.get("id"), str)
        }
    elif isinstance(raw, dict):
        categories = raw
    else:
        categories = {}
    if not categories:
        return None
    cat_id = raw_category if isinstance(raw_category, str) and raw_category else "general"
    entry = categories.get(cat_id)
    if not isinstance(entry, dict):
        entry = categories.get("general")
    if not isinstance(entry, dict):
        return None
    announce = entry.get("announce")
    return announce if type(announce) is bool else None


def _stays_open(box, data):
    """Whether this card waits for a person to close it, by its own style or its category's."""
    categories = getattr(box, "categories", None) or {}
    category = categories.get(data.get("category")) or categories.get("general") or {}
    style = {**(category.get("style") or {}), **(data.get("style") or {})}
    return style.get("duration") == 0 and not style.get("sticky_cap")


async def _inferred_cast_suppression(tv_replies, quiet_boxes, quiet_replies):
    """Return a skip reason to suppress inferred Cast playback fail-closed, or None to allow."""
    for reply in tv_replies.values():
        if reply.get("skipped") == "privacy" or (
            reply.get("ok") is not True and reply.get("error") == "privacy"
        ):
            return "privacy"
    for reply in quiet_replies.values():
        if reply.get("reason") == "privacy" or (
            reply.get("ok") is not True and reply.get("error") == "privacy"
        ):
            return "privacy"
    accepted_speaking = any(
        reply.get("ok") is True
        and not reply.get("skipped")
        and reply.get("duplicate") is not True
        for reply in tv_replies.values()
    )
    if not accepted_speaking:
        for reply in tv_replies.values():
            skipped = reply.get("skipped")
            if isinstance(skipped, str) and skipped:
                return skipped
            if reply.get("ok") is not True:
                error = reply.get("error")
                if error in ("privacy", "dnd", "quiet", "quiet hours"):
                    return error
        if any(reply.get("duplicate") is True for reply in tv_replies.values()):
            return "duplicate"
        return "unavailable"
    if quiet_boxes:
        statuses = await asyncio.gather(
            *(qbox.request("GET", "status") for qbox in quiet_boxes.values()),
            return_exceptions=True,
        )
        status_unavailable = False
        for status in statuses:
            if (
                isinstance(status, Exception)
                or not isinstance(status, dict)
                or status.get("ok") is not True
            ):
                status_unavailable = True
            elif (
                status.get("viewing_mode") == "guest"
                or status.get("viewing_selection") == "guest"
            ):
                return "privacy"
            elif status.get("viewing_v1") is True and not isinstance(
                status.get("viewing_mode"), str
            ):
                status_unavailable = True
        if status_unavailable:
            return "unavailable"
    return None


async def audio(
    hass, name, data, boxes, speaker_ids, preview, *, inferred=False, quiet_boxes=None, late
):
    raw_data = data
    quiet_boxes = quiet_boxes or {}
    spoken = name == "show_card"
    if spoken:
        card = {k: v for k, v in data.items() if k not in SPOKEN_FIELDS}
        # Like a silent card: an urgent one also skips the queue on a TV with viewing modes.
        urgent = {"urgent": data["urgent"]} if "urgent" in data else {}
        data = {**data, "message": spoken_text(data)}
        source = "message"
    else:
        source = one(
            data,
            ("media", "path")
            if name == "play_sound"
            else ("message", "media", "audio"),
        )
    rid = data.get("request_id") or uuid4().hex
    fields = {
        k: data[k]
        for k in ("volume", "output", "urgent", "duck", "audio_focus", "chime", "card")
        if k in data
    }
    fields["request_id"] = rid
    if name == "play_sound":
        fields["chime"] = False
    elif data.get("show") and "message" in data:
        fields["card"] = {
            "category": "announcement",
            "message": data["message"],
            **({"from": data["from"]} if "from" in data else {}),
            **data.get("card", {}),
        }

    if spoken and "announce_timing" in data:
        fields["timing"] = data["announce_timing"]
    action = Announcement(name, len(boxes), len(speaker_ids))
    hass.data[DOMAIN]["last_announcement"] = action
    for box in boxes.values():
        box.audio_receipts.begin(action)

    try:
        payloads, clip = await prepare_speech(
            hass, source, data, boxes, chime=fields.get("chime") is not False, late=late
        )
    except Failure as exc:
        for box in boxes.values():
            box.audio_receipts.replied(action, exc.reply)
            action.record("tv", exc.reply)
        for _ in speaker_ids:
            action.record("speaker", exc.reply)
        quiet_replies = (
            dict(
                zip(
                    quiet_boxes,
                    await asyncio.gather(
                        *(
                            guarded(in_turn(late, k, simple, hass, b, name, raw_data, preview))
                            for k, b in quiet_boxes.items()
                        )
                    ),
                    strict=True,
                )
            )
            if quiet_boxes
            else {}
        )
        return {**quiet_replies, **{k: exc.reply for k in [*boxes, *speaker_ids]}}

    async def send(target, box):
        payload = await payloads[target]
        if "audio_focus" in fields:
            await require_style_v3(box, "audio_focus")
        speech = {**fields, **payload}
        if spoken:
            shown = {**card, **(urgent if (box.data or {}).get("viewing_v1") is True else {}), "announce": speech}
            reply = await card_action(hass, box, shown, preview)
            answer = reply.get("announce")
            if not isinstance(answer, dict):
                raise Failure("request", "unsupported", 200)
            if answer.get("ok") is not True:
                reason = answer.get("error")
                raise Failure(
                    "request",
                    reason
                    if isinstance(reason, str) and reason in SAFE_ERRORS
                    else "request failed",
                    answer.get("status", 200),
                )
            return {**answer, "trimmed": reply["trimmed"]} if "trimmed" in reply else answer
        fitted = {}
        if isinstance(speech.get("card"), dict):
            speech["card"] = await _prepare_card_payload(hass, box, speech["card"], preview, fitted=fitted)
        return _trimmed(box, name, await send_bound(box, "announce", speech, retry=True), fitted.get("cuts"))

    async def send_tv(target, box):
        reply = await guarded(send(target, box))
        action.record("tv", reply)
        box.audio_receipts.replied(action, reply)
        return reply

    speakers = hass.data[DOMAIN]["speakers"]

    async def send_speaker(target):
        reply = await speakers.play(
            target,
            rid,
            data.get("urgent", False),
            clip,
            observed=action.speaker_played,
            volume=data.get("volume"),
        )
        action.record("speaker", reply)
        return reply

    if not inferred:
        jobs = [send_tv(k, b) for k, b in boxes.items()]
        jobs += [send_speaker(k) for k in speaker_ids]
        return dict(zip([*boxes, *speaker_ids], await asyncio.gather(*jobs), strict=True))

    tv_jobs = [send_tv(k, b) for k, b in boxes.items()]
    quiet_jobs = [
        guarded(in_turn(late, k, simple, hass, b, name, raw_data, preview))
        for k, b in quiet_boxes.items()
    ]
    combined = await asyncio.gather(*tv_jobs, *quiet_jobs)
    tv_replies = dict(zip(boxes, combined[: len(boxes)], strict=True))
    quiet_replies = dict(zip(quiet_boxes, combined[len(boxes) :], strict=True))
    speaker_replies = {}
    # A TV that never answered its check was not part of this card, so it has no say in what speakers do.
    asked = {k: reply for k, reply in tv_replies.items() if k not in late}
    if speaker_ids and asked:
        suppress = await _inferred_cast_suppression(
            asked,
            {k: b for k, b in quiet_boxes.items() if k not in late},
            {k: reply for k, reply in quiet_replies.items() if k not in late},
        )
        if suppress is not None:
            for target in speaker_ids:
                reply = {"ok": True, "stage": "request", "skipped": suppress}
                if suppress == "duplicate":
                    reply["duplicate"] = True
                action.record("speaker", reply)
                speaker_replies[target] = reply
        else:
            sp_results = await asyncio.gather(*(send_speaker(k) for k in speaker_ids))
            speaker_replies = dict(zip(speaker_ids, sp_results, strict=True))
    return {**quiet_replies, **tv_replies, **speaker_replies}


def _refusal(denied):
    """Why a TV can't show this. A TV that doesn't answer refuses nothing: it only misses the card."""
    return next((reply["error"] for reply in denied.values() if reply["error"] != allowances.REFRESH), None)


def _unavailable(box):
    """Home Assistant lists this TV as unavailable: its last status check failed."""
    return getattr(box, "last_update_success", True) is False


def update_snapshots(hass):
    ids = sorted(
        {s["id"] for box in hass.data[DOMAIN]["boxes"].values() for s in box.snapshots},
        reverse=True,
    )
    async_set_service_schema(
        hass,
        DOMAIN,
        "restore_settings",
        {
            "name": "Restore settings",
            "description": "Apply a saved settings snapshot to the selected TVs.",
            "fields": {
                "device_id": {
                    "name": "TVs",
                    "description": "Leave both TV fields empty for all connected TVs.",
                    "selector": {"device": {"integration": DOMAIN, "multiple": True}},
                },
                "entity_id": {
                    "name": "TV entities",
                    "description": "Select TVs by entity name.",
                    "selector": {
                        "entity": {
                            "domain": ["notify", "media_player"],
                            "integration": DOMAIN,
                            "multiple": True,
                        }
                    },
                },
                "snapshot": {
                    "name": "Snapshot",
                    "selector": {"select": {"options": ids}},
                },
            },
        },
    )


def register(hass):
    from . import button_receipts, motion, move_camera, shared_replies

    motion.register(hass)
    move_camera.register(hass)
    button_receipts.register(hass)
    shared_replies.register(hass)

    # Serialize a camera's display changes from preview preparation through
    # delivery. A second toggle must see the first one's result. Scripts and
    # speech run outside this lock, as do other automations with their own ID.
    camera_locks = WeakValueDictionary()

    async def handle(call):
        if call.service == "collect_diagnostics" and call.context.user_id:
            user = await hass.auth.async_get_user(call.context.user_id)
            if not user or not user.is_admin:
                raise Unauthorized(context=call.context, permission="admin")
        key = call.data.get("id")
        camera = call.service in ("show_card", "show_monitor") and (
            "camera_controls" in call.data or call.data.get("camera_toggle") or call.data.get("toggle")
        )
        if key and (call.service == "clear_card" or camera):
            async with camera_locks.setdefault(key, asyncio.Lock()):
                return await deliver(call)
        return await deliver(call)

    async def deliver(call):
        if any(call.data.get(target) is not None for target in ("device_id", "entity_id", "speakers")):
            return await execute(call)
        # Nobody named a TV, so one that is switched off must not hold up the others.
        offline = {key for key, box in hass.data[DOMAIN]["boxes"].items() if _unavailable(box)}
        with CallToAll():
            return await execute(call, offline)

    async def execute(call, offline=frozenset()):
        from . import repairs

        # After a restart nothing watches the TVs for Herald Pro yet, and an action is the first to notice.
        repairs.settle_free_limits(hass)
        data = dict(call.data)
        if call.service == "set_chip" and "occurrence" in data and "button" not in data:
            raise ServiceValidationError("A chip occurrence requires a button")
        if call.service == "launch_app" and "package" not in data and "uri" not in data:
            raise ServiceValidationError("Specify package, uri, or both")
        if call.service == "show_card" and "countdown_until" in data:
            if data.get("live_text") is not True:
                raise ServiceValidationError("Turn on live_text to use countdown_until")
            if isinstance(data["countdown_until"], str):
                data["countdown_until"] = countdown_end(hass, data["countdown_until"])
        available = hass.data[DOMAIN]["boxes"]
        options = hass.data[DOMAIN]["speakers"].options
        preview = "not_requested"
        # Every camera a card reads, live or still, gets the same read check as monitor sources.
        card = data if call.service == "show_card" else data.get("card") if call.service == "announce" else None
        for field in ("video", "image"):
            source = card.get(field) if isinstance(card, dict) else None
            if isinstance(source, dict) and "camera" in source:
                await check_camera(hass, source["camera"], call.context.user_id)
        ids = data.pop("device_id", None)
        wanted_phones, phone_message, phone_unlock = (data.pop(key, None) for key in PHONE_FIELDS)
        if wanted_phones and not data.get("first_reply"):
            raise ServiceValidationError("Turn on first_reply to let phones answer")
        unloaded = {}
        not_answered = {"ok": False, "error": "this TV has not answered Home Assistant since it started"}
        if wanted_phones and ids:
            # Home Assistant loads a TV only once it answers. A phone must ring while the TVs are still off.
            registry = dr.async_get(hass)
            unloaded = {i: not_answered
                        for i in ids if i not in available and (device := registry.async_get(i))
                        and any(domain == DOMAIN for domain, *_ in device.identifiers)}
            ids = [i for i in ids if i not in unloaded]
        if ids is not None and (not (ids or unloaded) or any(i not in available for i in ids)):
            raise ServiceValidationError("Select a loaded Herald box")
        notify_ids = data.pop("entity_id", None)
        if notify_ids is not None:
            if not notify_ids:
                raise ServiceValidationError("Select a Herald TV entity")
            registry = er.async_get(hass)
            selected = list(ids or [])
            for entity_id in notify_ids:
                entry = registry.async_get(entity_id)
                ours = (entry is not None and entry.domain in ("notify", "media_player")
                        and entry.platform == DOMAIN)
                if ours and wanted_phones and entry.device_id and entry.device_id not in available:
                    unloaded[entry.device_id] = not_answered
                    continue
                if not ours or entry.device_id not in available:
                    raise ServiceValidationError(
                        "Select a notification or media player entity from a connected Herald TV"
                    )
                selected.append(entry.device_id)
            ids = list(dict.fromkeys(selected))
        if call.service == "run_camera_tour":
            await viewing.authorize(hass, call, ids, notify_ids)
        if call.service == "select_quick_controls_panel":
            await viewing.authorize(hass, call, ids, notify_ids)
            data["_actor"] = call.context.user_id
        if call.service == "set_audio":
            await viewing.authorize(hass, call, ids, notify_ids)
            if not data:
                raise ServiceValidationError(
                    "Select at least one audio or Do Not Disturb setting"
                )
        if call.service in viewing.SERVICES:
            await viewing.authorize(hass, call, ids, notify_ids, data.get("entities", ()))
            if call.service == "set_viewing_context":
                viewing.validate(data)
        if call.service == "show_card":
            delayed = data.get("delivery", "now") != "now"
            if (not delayed and "wait_s" in data or delayed and any(data.get(k) for k in (
                    "announce", "video", "buttons", "first_reply", "web", "metrics", "camera_controls", "camera_toggle", "toggle"))):
                raise viewing.invalid("viewing_delivery")
        if call.service == "announce" and isinstance(card, dict) and ("wait_s" in card or card.get("delivery", "now") != "now"):
            raise viewing.invalid("viewing_delivery")
        entities = data.pop("speakers", None)
        if entities is not None and (
            not entities
            or any(
                not e.startswith("media_player.") or hass.states.get(e) is None
                for e in entities
            )
        ):
            raise ServiceValidationError("Select a media player")
        boxes = (
            available.copy()
            if ids is None and entities is None
            else {i: available[i] for i in ids or []}
        )
        if call.service == "show_card" and data.get("camera_toggle"):
            if len(boxes) != 1 or not ids or not data.get("id") or not data.get("video") or data.get("announce"):
                raise ServiceValidationError("Choose one TV, a dedicated ID and a video to toggle a camera")
        elif call.service == "show_card" and data.get("toggle"):
            if len(boxes) != 1 or not ids or not data.get("id") or data.get("announce"):
                raise ServiceValidationError("Select one TV and a dedicated ID without an announcement to toggle a card")
        if data.get("announce") and "camera_controls" in data:
            raise ServiceValidationError("Use a camera card without a spoken announcement for camera controls")
        monitor_webos_override = None
        if call.service == "show_monitor":
            monitor_webos_override = data.pop("webos_playback", None)
            raw_streams = list(data.get("streams") or [])
            raw_urls = list(data.pop("urls", None) or [])
            cleaned_urls = []
            allowed_url_schemes = (*webrtc.PLAYABLE, webrtc.SECURE)
            for raw in raw_urls:
                cleaned = raw.strip()
                if not cleaned:
                    raise ServiceValidationError("Stream URLs cannot be empty")
                if not webrtc.tv_plays(cleaned, allowed_url_schemes):
                    raise ServiceValidationError(
                        "Enter a playable stream URL (rtsp, rtsps, http or https); use Streams for camera entities"
                    )
                cleaned_urls.append({"url": cleaned})
            sources = raw_streams + cleaned_urls
            if not sources:
                raise ServiceValidationError("Select at least one camera or stream URL")
            if len(sources) > 16:
                raise ServiceValidationError("Select at most 16 streams in total")
            for source in sources:
                entity = source if isinstance(source, str) and source.startswith("camera.") else (
                    source.get("camera") if isinstance(source, dict) else None
                )
                if entity is not None:
                    await check_camera(hass, entity, call.context.user_id)
            data["streams"] = [source if isinstance(source, dict) else {} for source in sources]

        turn_off_after = data.pop("turn_off_after", False)
        if turn_off_after:
            if data.get("wake") is not True:
                raise ServiceValidationError("turn_off_after needs wake: true")
            if any(_stays_open(box, data) for box in boxes.values()):
                raise ServiceValidationError("turn_off_after needs a card that closes by itself")
            data.setdefault("id", "wake_" + uuid4().hex)

        ring = None
        if wanted_phones:
            if not any(map(pro.box_has_pro, boxes.values())) and not await pro.async_household_token(hass):
                raise ServiceValidationError("One reply across TVs and phones needs Herald Pro")
            ring = await phones.prepare(
                hass, data, sources if call.service == "show_monitor" else [data.get("video")],
                wanted_phones, phone_message, phone_unlock is True)
            # Before anything a TV can hold up: whoever is away from the TV has to get to the door.
            hass.data[DOMAIN]["shared_replies"].start(data, boxes, bool(ids or unloaded),
                                                      call.service == "show_monitor", ring, len(unloaded))
        all_boxes = boxes
        tv_power.touched(boxes.values())
        checked = (call.service in ("show_card", "show_monitor", "save_look", "restore_settings", "set_quick_controls")
                   or call.service == "set_chip" and "timer_entity" not in data
                   or call.service == "announce" and isinstance(card, dict))
        requested = dict(data)

        async def arrive(key, box):
            """The steps the other TVs went through together, for one TV that Home Assistant lists as unavailable."""
            if requested.get("wake"):
                wakes[key] = await _wake(box, call.service, requested)
            if checked:
                await _preflight(box, call.service, requested)
            if requested.get("first_reply"):
                try:
                    hass.data[DOMAIN]["shared_replies"].check(box, requested, call.service == "show_monitor")
                except ServiceValidationError as exc:
                    raise Failure("prepare", str(exc)) from None
            if call.service == "show_monitor":
                await own_streams(key, box)
            if turn_off_after:
                box.power.follow(wakes[key], data["id"])
            del late[key]

        # Such a TV is asked as part of its own card, so the TVs that are on get theirs at once.
        # One reply across TVs stays open for 90 seconds, too short to turn a TV on in the meantime.
        late = {}
        if (checked or call.service in ("announce", "play_sound")) and not (data.get("first_reply") and data.get("wake")):
            late = {key: partial(arrive, key, box) for key, box in boxes.items() if _unavailable(box)}
            if checked and len(late) == len(boxes):
                late = {}  # no other TV waits, so find out first whether a camera has to be opened at all
        away = {key: boxes[key] for key in late}
        boxes = {key: box for key, box in boxes.items() if key not in late}
        wakes, asleep = {}, {}
        if data.get("wake"):
            replies = await asyncio.gather(
                *(_wake(box, call.service, data) for box in boxes.values()), return_exceptions=True
            )
            for key, reply in zip(boxes, replies, strict=True):
                if isinstance(reply, BaseException):
                    asleep[key] = (reply if isinstance(reply, Failure) else
                                   Failure("prepare", "preparation failed")).reply
                else:
                    wakes[key] = reply
            boxes = {key: boxes[key] for key in wakes}
            # The person asked for these TVs, on or off, so a failure is worth a warning.
            offline = frozenset()
        denied, left_out = {}, {}
        if checked:
            if not (data.get("camera_toggle") or data.get("toggle")):
                checks = await asyncio.gather(*(guarded(_preflight(box, call.service, data))
                                                for box in boxes.values()))
                denied = {key: reply for key, reply in zip(boxes, checks, strict=True) if not reply["ok"]}
                # A Free limit left the whole request out on these TVs. That is their answer, and no failure.
                left_out = {key: reply for key, reply in zip(boxes, checks, strict=True) if reply.get("skipped")}
            if data.get("first_reply") and ring is None and (error := _refusal(denied)):
                raise ServiceValidationError(error)
            boxes = {key: box for key, box in boxes.items() if key not in denied and key not in left_out}

        if (boxes or late) and call.service == "show_card":
            data, preview = await prepare_preview(hass, data, call.context.user_id)
        elif (boxes or late) and call.service == "announce" and isinstance(card, dict):
            data["card"], preview = await prepare_preview(hass, card, call.context.user_id)
        per_box_monitor_streams = {}
        per_box_monitor_auto = {}
        if (boxes or late) and call.service == "show_monitor":
            src_kinds = {
                (
                    "camera"
                    if (isinstance(s, str) and s.startswith("camera."))
                    or (isinstance(s, dict) and "camera" in s)
                    else "url"
                )
                for s in sources
            }
            base_report = {
                "action": "show_monitor",
                "source": next(iter(src_kinds)) if len(src_kinds) == 1 else "mixed",
                "streams": len(sources),
            }
            monitor_id = data.get("id") or "monitor"
            monitor_visibility = data.get("visibility", "independent")

            async def own_streams(key, box):
                mon_report = dict(base_report)
                mon_start = monotonic()
                monitor_mode, wall_max = _monitor_shape(box, data)
                try:
                    prepared_streams = await prepare_monitor(
                        hass,
                        sources,
                        call.context.user_id,
                        webrtc.schemes_of([box]),
                        webrtc.transports_of([box]),
                        box=box,
                        webos_playback_override=monitor_webos_override,
                        mode=monitor_mode,
                        wall_max=wall_max,
                        monitor_id=monitor_id,
                        visibility=monitor_visibility,
                    )
                except ServiceValidationError as exc:
                    mon_report["state"] = "failed"
                    mon_report["prepare_ms"] = round((monotonic() - mon_start) * 1000)
                    box.camera_prepare = mon_report
                    raise Failure("prepare", str(exc)) from None
                except Exception:
                    mon_report["state"] = "failed"
                    mon_report["prepare_ms"] = round((monotonic() - mon_start) * 1000)
                    box.camera_prepare = mon_report
                    raise Failure("prepare", "preparation failed") from None
                transports = {_video_transport_kind(s) for s in prepared_streams}
                mon_report["transport"] = (
                    next(iter(transports)) if len(transports) == 1 else "mixed"
                )
                mon_report["state"] = "prepared"
                mon_report["prepare_ms"] = round((monotonic() - mon_start) * 1000)
                box.camera_prepare = mon_report
                per_box_monitor_streams[key] = prepared_streams
                per_box_monitor_auto[key] = [
                    isinstance(s, dict)
                    and "push" in s
                    and not (isinstance(src, dict) and src.get("transport") == "push")
                    for src, s in zip(sources, prepared_streams, strict=False)
                ]

            if any(webos_playback.is_webos_box(b) for b in boxes.values()):
                for key, box in list(boxes.items()):
                    try:
                        await own_streams(key, box)
                    except Failure as exc:
                        denied[key] = exc.reply
                        del boxes[key]
                if data.get("first_reply") and ring is None and (error := _refusal(denied)):
                    raise ServiceValidationError(error)
            elif boxes:
                mon_report = dict(base_report)
                mon_start = monotonic()
                try:
                    prepared_streams = await prepare_monitor(
                        hass,
                        sources,
                        call.context.user_id,
                        webrtc.schemes_of(boxes.values()),
                        webrtc.transports_of(boxes.values()),
                    )
                except Exception:
                    mon_report["state"] = "failed"
                    mon_report["prepare_ms"] = round((monotonic() - mon_start) * 1000)
                    for box in boxes.values():
                        box.camera_prepare = dict(mon_report)
                    raise
                transports = {_video_transport_kind(s) for s in prepared_streams}
                mon_report["transport"] = (
                    next(iter(transports)) if len(transports) == 1 else "mixed"
                )
                mon_report["state"] = "prepared"
                mon_report["prepare_ms"] = round((monotonic() - mon_start) * 1000)
                for box in boxes.values():
                    box.camera_prepare = dict(mon_report)
                data["streams"] = prepared_streams
        boxes.update(away)
        if call.service == "create_pairing_invite" and len(boxes) != 1:
            raise ServiceValidationError("Select exactly one connected Herald TV")
        if call.service == "collect_diagnostics":
            if data.get("run_probe") is True and not ids:
                raise ServiceValidationError("Select at least one TV target when run_probe is true")
            if not boxes:
                raise ServiceValidationError("No loaded Herald TVs were selected")
        if data.pop("first_reply", False) and boxes and ring is None:
            # Also with one TV left: the listener for one reply ignores a press on an ordinary card.
            hass.data[DOMAIN]["shared_replies"].start(data, all_boxes, bool(ids), call.service == "show_monitor")
        if turn_off_after:
            for key, box in boxes.items():
                if key not in late:
                    box.power.follow(wakes[key], data["id"])
        if call.service in ("announce", "play_sound") or (
            call.service == "show_card" and data.get("announce")
        ):
            selected = (
                options.get("speakers", [])
                if ids is None and entities is None
                else entities or []
            )
            result = await audio(
                hass, call.service, data, boxes, list(dict.fromkeys(selected)), preview, late=late
            )
        elif call.service == "show_card" and "announce" not in data:
            excluded_visual = (
                data.get("delivery") in ("on_pause", "next_available")
                or bool(data.get("camera_toggle") or data.get("toggle"))
                or "camera_controls" in data
                or not _has_spoken_text(data)
            )
            if excluded_visual:
                jobs = [
                    guarded(
                        in_turn(
                            late,
                            k,
                            simple,
                            hass,
                            b,
                            call.service,
                            data
                            if _effective_category_announces(b, data.get("category")) is False
                            else {**data, "announce": False},
                            preview,
                        )
                    )
                    for k, b in boxes.items()
                ]
                result = dict(zip(boxes, await asyncio.gather(*jobs), strict=True))
            else:
                speaking_boxes = {
                    k: b
                    for k, b in boxes.items()
                    if _effective_category_announces(b, data.get("category")) is True
                }
                quiet_boxes = {k: b for k, b in boxes.items() if k not in speaking_boxes}
                if speaking_boxes:
                    selected = (
                        options.get("speakers", [])
                        if ids is None and entities is None
                        else entities or []
                    )
                    result = await audio(
                        hass,
                        call.service,
                        data,
                        speaking_boxes,
                        list(dict.fromkeys(selected)),
                        preview,
                        inferred=True,
                        quiet_boxes=quiet_boxes,
                        late=late,
                    )
                else:
                    jobs = [
                        guarded(in_turn(late, k, simple, hass, b, call.service, data, preview))
                        for k, b in boxes.items()
                    ]
                    result = dict(zip(boxes, await asyncio.gather(*jobs), strict=True))
        elif call.service == "run_camera_tour":
            result = await tours.run(hass, call, boxes, notify_ids, data)
        elif call.service == "show_monitor":

            async def monitor(key, box):
                return await simple(
                    hass,
                    box,
                    call.service,
                    {**data, "streams": per_box_monitor_streams.get(key, data["streams"])},
                    preview,
                    monitor_auto_push=per_box_monitor_auto.get(key),
                )

            jobs = [guarded(in_turn(late, k, monitor, k, b)) for k, b in boxes.items()]
            result = dict(zip(boxes, await asyncio.gather(*jobs), strict=True))
        else:
            jobs = [
                guarded(in_turn(late, k, simple, hass, b, call.service, data, preview))
                for k, b in boxes.items()
            ]
            result = dict(zip(boxes, await asyncio.gather(*jobs), strict=True))
        if turn_off_after:
            for key, box in boxes.items():
                box.power.delivered(data["id"], result[key].get("ok") is True)
        if call.service in ("show_card", "show_monitor"):
            for key, box in boxes.items():
                box.cameras.record(call.service, call.data, result[key])
        if denied or asleep or left_out:
            result = {**asleep, **denied, **left_out, **result}
        if call.service not in ("save_look", "restore_settings"):
            # Home Assistant refused these before sending: nothing to cut. The owner hears of it once all the same.
            for key, reply in result.items():
                if (key in all_boxes and reply.get("ok") is False
                        and (reply.get("stage"), reply.get("status")) == ("prepare", 402)):
                    repairs.free_limit(hass, all_boxes[key], call.service, allowances.Cut("pro_only", 1, 0))
        if all_boxes:
            result = {
                key: result[key]
                for key in dict.fromkeys([*all_boxes, *result])
                if key in result
            }
        if ring:
            result = {**result, **unloaded, **await phones.results(ring)}
        if call.return_response:
            return result
        if not result:
            raise ServiceValidationError(
                "No connected Herald TVs or speakers were selected"
            )
        failures = []
        for target, reply in result.items():
            if reply.get("ok") is False:
                name = (all_boxes[target].entry.title if target in all_boxes
                        else phones.name(hass, target) if ring else target)
                failures.append(f"{name} ({reply['error']})")
        expected = all(target in offline for target, reply in result.items() if reply.get("ok") is False)
        if failures:
            detail = ", ".join(failures)
            if len(failures) == len(result):
                raise ServiceValidationError(
                    f"Herald could not complete {call.service} on {detail}"
                )
            # Home Assistant already logged that these TVs are unavailable.
            report = _LOGGER.debug if expected else _LOGGER.warning
            report("Herald %s failed on %s", call.service, detail)

    for name, fields in FIELDS.items():
        schema = dict(TARGET)
        for key, validator in fields.items():
            field = (
                vol.Required(key)
                if (name, key)
                in (
                    ("run_camera_tour", "tour_id"),
                    ("run_camera_tour", "action"),
                    ("set_viewing_mode", "mode"),
                    ("select_quick_controls_panel", "panel_id"),
                    ("set_hud", "state"),
                    ("select_monitor_feed", "index"),
                    ("media_command", "command"),
                )
                or (
                    key == "id"
                    and name in ("set_chip", "clear_chip", "save_look", "delete_look")
                )
                or (key == "style" and name == "save_look")
                else vol.Optional(key)
            )
            schema[field] = validator
        hass.services.async_register(
            DOMAIN,
            name,
            handle,
            schema=vol.Schema(schema),
            supports_response=(
                SupportsResponse.ONLY
                if name in ("create_pairing_invite", "collect_diagnostics")
                else SupportsResponse.OPTIONAL
            ),
        )
