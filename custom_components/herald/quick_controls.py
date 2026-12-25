"""Stateful HUD Quick Controls synced between Home Assistant entities and a Herald TV."""

import asyncio
from datetime import datetime, timedelta, timezone
import hashlib
import logging
import math
import re
import time

from homeassistant.core import Context, callback
from homeassistant.helpers.event import async_track_state_change_event, async_track_time_interval
from homeassistant.helpers.storage import Store
from homeassistant.util import dt as dt_util

from . import allowances, herald_actions, panels, tile_media
from .camera_actions import validate_crop
from .client import ApiError
from .colors import without_alpha
from .const import DOMAIN
from .editor_fields import CHIP_TYPOGRAPHY, DETAILS, MOTIFS, NAV_LAYOUTS, valid_detail, valid_stops, valid_typography
from .pro import DETAIL_LOOKS, MOTIF_LOOKS, PRO_BUILTIN_LOOKS, is_pro_style_override

_LOGGER = logging.getLogger(__name__)


def owned_store_for(hass, entry_id: str) -> Store:
    return Store(hass, 1, f"{DOMAIN}.quick_controls.{entry_id}")

# Pro tile kinds: on Free they show their state with a Pro badge and OK does nothing.
PRO_TILE_DOMAINS = ("vacuum", "valve", "timer", "automation", "humidifier", "water_heater", "person")
QUICK_CONTROL_DOMAINS = (
    "light",
    "switch",
    "fan",
    "scene",
    "script",
    "input_boolean",
    "climate",
    "lock",
    "cover",
    "camera",
    "media_player",
    "alarm_control_panel",
    "number",
    "input_number",
    "select",
    "input_select",
    "button",
    "input_button",
    "sensor",
    "binary_sensor",
    *PRO_TILE_DOMAINS,
)
# Tiles whose arrows can change a level; the tile editor offers their step size.
STEP_DOMAINS = (
    "light", "fan", "cover", "valve", "climate", "humidifier", "water_heater",
    "number", "input_number", "media_player",
)
READONLY_DOMAINS = ("sensor", "binary_sensor", "person")
STATELESS_ACTION_DOMAINS = ("button", "input_button", "scene", "script", "camera")
MAX_QUICK_CONTROLS = 10
DEFAULT_POSITION = "bottom_right"
DEFAULT_LAYOUT = "grid"
DEFAULT_APPEARANCE = "square"
DEFAULT_DOCK = "panel"
VALID_LAYOUTS = ("auto", "row", "column", "grid", "look", "radial", "paged")
VALID_APPEARANCES = ("quick_control", "square", "tile", "icon", "chip", "compact")
VALID_DOCKS = ("none", "scrim", "panel")
VALID_TRANSITIONS = ("auto", "slide", "fade", "none")
VALID_GRID_ROWS = ("staggered", "even")
VALID_ICON_ANIMATIONS = ("none", "spin", "pulse")
VALID_TILE_SIZES = ("auto", "compact", "medium", "tall")
VALID_METER_STYLES = ("bar", "ticks", "segmented")
ON_COLOR_PRESETS = {
    "auto": None,
    "sky": "#87D1EB",
    "amber": "#FFB74D",
    "lavender": "#C2C3EB",
    "coral": "#FFB4AB",
    "mint": "#81C784",
}
AUTO_CLOSE_TIMEOUT_OPTIONS = (0, 15, 30, 60, 120, 300)
AUTO_CLOSE_ELIGIBLE_DOMAINS = (
    "camera",
    "script",
    "scene",
    "button",
    "input_button",
    "light",
    "switch",
    "input_boolean",
    "fan",
    "cover",
    "lock",
    "climate",
    "media_player",
    "select",
    "input_select",
    "alarm_control_panel",
    *(domain for domain in PRO_TILE_DOMAINS if domain not in READONLY_DOMAINS),
)
BUILTIN_LOOKS = (
    "classic", "glass", "minimal", "banner", "alert", "pill", "paper-note", "night-shift", "on-air",
    "viewport", "terminal", "daylight", "spotlight", "turntable", "ember", "editorial", "chyron", "ambient-glow",
    "blueprint", "swiss", "terracotta", "subtitle", "vfd", "quick-controls",
    "pit-lane", "pink-press", "lunar-tide", "mint-grid",
    "northern-lights", "marquee", "prism", "after-rain", "golden-hour",
    "ridgeline", "soundcheck", "atlas", "orbit", "weave", "aurora-glass",
    "tidal-glass", "fluted-glass", "glass-orchid", "liquid-pearl", "levitate",
    "fanfare", "porcelain", "index", "canopy", "whisper",
    "stereo", "odeon", "koi", "departures", "aperture",
    "bonbon", "extra-life", "cutout", "louver", "form-club",
    "thread", "sidecar", "proof", "lowlight", "bookmark",
    "selvedge", "mist", "terrazzo", "reserve", "cove",
    "sprint", "cobalt", "halftone", "fringe", "satsuma",
)
# Presentation only. Keep saved IDs and the receiver catalog independent.
FEATURED_LOOKS = (
    "aperture", "aurora-glass", "index", "porcelain", "stereo", "satsuma",
    "whisper", "departures", "glass-orchid", "louver", "canopy", "extra-life",
)
PICKER_LOOKS = FEATURED_LOOKS + tuple(key for key in BUILTIN_LOOKS if key not in FEATURED_LOOKS)
BUILTIN_LOOK_LABELS = {
    "fanfare": "Fanfare (navy, gold & coral rays)",
    "porcelain": "Porcelain (ceramic cream & pine glaze)",
    "index": "Index (cobalt & white folder tabs)",
    "canopy": "Canopy (deep green leaves & lime)",
    "whisper": "Whisper (dark plum & lavender icons)",
    "stereo": "Stereo (walnut cabinet & amber VU dial)",
    "odeon": "Odeon (stepped teal & brass sunburst)",
    "koi": "Koi (vermilion fish on cream)",
    "departures": "Departures (split-flap board & amber)",
    "aperture": "Aperture (mint & violet camera iris)",
    "bonbon": "Bonbon (plum, gold stars & rounded keys)",
    "extra-life": "Extra Life (indigo & gold pixel art)",
    "cutout": "Cutout (tilted paper & coral stickers)",
    "louver": "Louver (charcoal slats & mint)",
    "form-club": "Form Club (cream & geometric keycaps)",
    "thread": "Thread (slate & mint hairline)",
    "sidecar": "Sidecar (cool white & teal icon block)",
    "proof": "Proof (black & ivory, numbered rows)",
    "lowlight": "Lowlight (dark wine & apricot dial)",
    "bookmark": "Bookmark (midnight navy & gold ribbon)",
    "selvedge": "Selvedge (indigo denim & warm stitching)",
    "mist": "Mist (pale lavender & violet)",
    "terrazzo": "Terrazzo (warm cream & mineral flecks)",
    "reserve": "Reserve (plum & gold seal)",
    "cove": "Cove (deep bay & seafoam waves)",
    "sprint": "Sprint (graphite & signal orange)",
    "cobalt": "Cobalt (ultramarine & ivory emblem)",
    "halftone": "Halftone (sunflower yellow & black dots)",
    "fringe": "Fringe (ink, cyan & magenta edges)",
    "satsuma": "Satsuma (burnt orange & cream split header)",
    "pit-lane": "Pit Lane (graphite & lime, double stripe)",
    "pink-press": "Pink Press (blush paper & raspberry dots)",
    "lunar-tide": "Lunar Tide (blue violet & orbit rings)",
    "mint-grid": "Mint Grid (mint & teal graph paper)",
    "northern-lights": "Northern Lights (midnight blue & mint)",
    "marquee": "Marquee (plum & amber)",
    "prism": "Prism (violet & lavender)",
    "after-rain": "After Rain (slate & apricot)",
    "golden-hour": "Golden Hour (cream & copper)",
    "ridgeline": "Ridgeline (sand & teal)",
    "soundcheck": "Soundcheck (lime & violet)",
    "atlas": "Atlas (pine & copper)",
    "orbit": "Orbit (ice blue & gold)",
    "weave": "Weave (clay & pink)",
    "aurora-glass": "Aurora Glass (mint & violet)",
    "tidal-glass": "Tidal Glass (navy & cyan)",
    "fluted-glass": "Fluted Glass (champagne & bronze)",
    "glass-orchid": "Glass Orchid (mulberry & rose)",
    "liquid-pearl": "Liquid Pearl (pearl & blue)",
    "levitate": "Levitate (jade & lime)",
    "quick-controls": "Quick Controls (dark slate & ice blue)",
    "viewport": "Cinema PiP (Apple TV dark)",
    "glass": "Glass (frosted slate)",
    "classic": "Classic",
    "ember": "Ember (OLED black & warm amber)",
    "daylight": "Daylight (clean light)",
    "paper-note": "Paper Note (warm parchment)",
    "swiss": "Transit (high-contrast Swiss white)",
    "night-shift": "Night Shift (deep sage-teal)",
    "terracotta": "Terracotta (warm clay)",
    "blueprint": "Blueprint (drafting navy)",
    "vfd": "Hi-Fi VFD (cyan console)",
    "terminal": "Terminal (phosphor green)",
    "spotlight": "Spotlight (dark cinema)",
    "turntable": "Now Playing",
    "editorial": "Broadsheet (serif)",
    "chyron": "Broadcast",
    "ambient-glow": "Edge Glow",
    "pill": "Pill",
    "banner": "Banner",
    "on-air": "On Air",
    "alert": "Alert",
    "minimal": "Minimal",
    "subtitle": "Subtitle",
}
_CTRL_RE = re.compile(r"[\x00-\x1f\x7f-\x9f\u2028\u2029]")
_COLOR_RE = re.compile(r"^#(?:[0-9a-fA-F]{6}|[0-9a-fA-F]{8})\Z")
_LOOK_RE = re.compile(r"^[a-z0-9_-]{1,32}\Z")
# Must match Style.java built-in icon list verbatim.
_BUILTIN_ICONS = frozenset({
    "none", "info", "bell", "door", "camera", "alarm", "warning",
    "home", "media", "megaphone", "person", "package", "tv", "timer", "check",
})
_FALLBACK_BUILTIN_ICON = {
    "light": "home",
    "switch": "home",
    "input_boolean": "home",
    "fan": "home",
    "climate": "home",
    "lock": "door",
    "cover": "door",
    "camera": "camera",
    "alarm_control_panel": "alarm",
    "media_player": "media",
    "number": "info",
    "input_number": "info",
    "select": "info",
    "input_select": "info",
    "button": "bell",
    "input_button": "bell",
    "scene": "home",
    "script": "check",
    "sensor": "info",
    "binary_sensor": "info",
    "vacuum": "home",
    "valve": "home",
    "timer": "timer",
    "automation": "check",
    "humidifier": "home",
    "water_heater": "home",
    "person": "person",
}
_CHIP_STYLE_KEYS = frozenset({
    *CHIP_TYPOGRAPHY, *DETAILS, *MOTIFS,
    "icon_color", "text_color", "background", "opacity", "border", "border_color", "chip_shape",
    "chip_size", "chip_padding", "transition_in", "transition_out", "font", "font_weight", "blur", "surface", "gradient_stops",
    "chip_focus_background", "chip_focus_text_color", "chip_focus_border_color",
    "chip_tooltip_font", "chip_tooltip_font_weight", "chip_tooltip_size",
    "chip_tooltip_text_color", "chip_tooltip_background", "chip_tooltip_border_color",
    "chip_tooltip_opacity", "chip_tooltip_corner", "chip_tooltip_border",
    "chip_tooltip_padding", "chip_tooltip_shadow", "focus_ring",
})
_STEP_COALESCE_SEC = 0.25
_STEP_PENDING_TTL_SEC = 1.8
_MAX_CHIP_WORKERS = 16
_CHIP_QUEUE_MAX = 16
_CHIP_WORKER_IDLE_SEC = 10.0
# A press that has not run after this long never does.
_PRESS_MAX_AGE_SEC = 30.0
# A browsed HVAC mode is sent once it stays picked this long, so passing "Off" or "Heat" on the way never switches equipment.
_MODE_SETTLE_SEC = 1.2
# How long the tile keeps showing a sent HVAC mode that the thermostat has not reported yet.
_MODE_REPORT_SEC = 8.0
# While the TV says its HUD is closed nobody can see a tile, so a tile that keeps changing is sent this often at most.
_CLOSED_PUSH_SEC = 1.0

_SENSOR_ICONS = {
    "temperature": ("mdi:thermometer", "#FFB74D"),
    "humidity": ("mdi:water-percent", "#4FC3F7"),
    "power": ("mdi:flash", "#FFB74D"),
    "energy": ("mdi:lightning-bolt", "#FFB74D"),
    "illuminance": ("mdi:brightness-6", "#FFD54F"),
    "aqi": ("mdi:air-filter", "#81C784"),
    "pm25": ("mdi:air-filter", "#81C784"),
    "carbon_dioxide": ("mdi:molecule-co2", "#81C784"),
    "pressure": ("mdi:gauge", "#90A4AE"),
    "atmospheric_pressure": ("mdi:gauge", "#90A4AE"),
    "monetary": ("mdi:currency-usd", "#81C784"),
    "duration": ("mdi:timer-outline", "#4FC3F7"),
    "timestamp": ("mdi:clock-outline", "#4FC3F7"),
    "wind_speed": ("mdi:weather-windy", "#4FC3F7"),
}

_BINARY_SENSOR_STYLE = {
    "door": ("mdi:door-open", "mdi:door-closed", "Open", "Closed", "#FFB74D", "#81C784"),
    "window": ("mdi:window-open", "mdi:window-closed", "Open", "Closed", "#FFB74D", "#81C784"),
    "garage_door": ("mdi:garage-open", "mdi:garage", "Open", "Closed", "#FFB74D", "#81C784"),
    "opening": ("mdi:door-open", "mdi:door-closed", "Open", "Closed", "#FFB74D", "#81C784"),
    "motion": ("mdi:motion-sensor", "mdi:motion-sensor-off", "Motion", "Clear", "#4FC3F7", "#94A3B8"),
    "occupancy": ("mdi:home-account", "mdi:home-outline", "Occupied", "Clear", "#4FC3F7", "#94A3B8"),
    "presence": ("mdi:account-check", "mdi:account-off-outline", "Home", "Away", "#81C784", "#94A3B8"),
    "lock": ("mdi:lock-open-variant", "mdi:lock", "Unlocked", "Locked", "#FFB74D", "#81C784"),
    "moisture": ("mdi:water-alert", "mdi:water-check", "Wet", "Dry", "#E57373", "#81C784"),
    "smoke": ("mdi:smoke-detector-alert", "mdi:smoke-detector", "Smoke", "Clear", "#E57373", "#81C784"),
    "gas": ("mdi:alert", "mdi:check-circle-outline", "Gas", "Clear", "#E57373", "#81C784"),
    "safety": ("mdi:alert", "mdi:shield-check", "Alert", "Safe", "#E57373", "#81C784"),
    "problem": ("mdi:alert-circle", "mdi:check-circle-outline", "Problem", "OK", "#E57373", "#81C784"),
    "tamper": ("mdi:alert-octagon", "mdi:shield-check", "Tamper", "OK", "#E57373", "#81C784"),
    "connectivity": ("mdi:lan-connect", "mdi:lan-disconnect", "Online", "Offline", "#81C784", "#E57373"),
    "plug": ("mdi:power-plug", "mdi:power-plug-off", "Plugged", "Unplugged", "#81C784", "#94A3B8"),
    "power": ("mdi:flash", "mdi:flash-off", "Power", "Off", "#FFB74D", "#94A3B8"),
    "running": ("mdi:play-circle-outline", "mdi:stop-circle-outline", "Running", "Idle", "#4FC3F7", "#94A3B8"),
}

_COVER_ICONS = {
    "garage": ("mdi:garage-open", "mdi:garage"),
    "blind": ("mdi:blinds-open", "mdi:blinds"),
    "shade": ("mdi:roller-shade", "mdi:roller-shade-closed"),
    "curtain": ("mdi:curtains", "mdi:curtains-closed"),
    "shutter": ("mdi:window-shutter-open", "mdi:window-shutter"),
    "door": ("mdi:door-open", "mdi:door-closed"),
    "gate": ("mdi:gate-open", "mdi:gate"),
    "window": ("mdi:window-open", "mdi:window-closed"),
    "awning": ("mdi:awning-outline", "mdi:awning"),
    "damper": ("mdi:valve-open", "mdi:valve-closed"),
}
# Moving one of these needs a second press, and the arrows never move them.
_GUARDED_COVERS = ("garage", "gate")

_CLIMATE_COLORS = {
    "heat": "#FF7043",
    "cool": "#4FC3F7",
    "heat_cool": "#4DB6AC",
    "auto": "#4DB6AC",
    "dry": "#FFB74D",
    "fan_only": "#81D4FA",
}

_CLIMATE_LABELS = {
    "heat": "Heat",
    "cool": "Cool",
    "heat_cool": "Auto",
    "auto": "Auto",
    "dry": "Dry",
    "fan_only": "Fan",
    "off": "Off",
}

_CLIMATE_ACTIONS = {
    "heating": "Heating",
    "preheating": "Preheating",
    "cooling": "Cooling",
    "drying": "Drying",
    "fan": "Fan",
    "defrosting": "Defrosting",
    "idle": "Idle",
}
# The action a mode implies: "Heating" replaces "Heat", while "Auto · Heating" keeps both.
_CLIMATE_OWN_ACTION = {
    "heat": ("heating", "preheating"),
    "cool": ("cooling",),
    "dry": ("drying",),
    "fan_only": ("fan",),
}


def chip_id_for(entity_id: str) -> str:
    slug = re.sub(r"[^a-zA-Z0-9_-]+", "_", entity_id).strip("_")
    if len(slug) <= 56:
        return f"qc_{slug}"
    digest = hashlib.sha256(entity_id.encode("utf-8")).hexdigest()[:6]
    return f"qc_{slug[:49]}_{digest}"


def _clean_text(value: str) -> str:
    return " ".join(_CTRL_RE.sub(" ", value).split())


def _utf16_len(text: str) -> int:
    return len(text.encode("utf-16-le", "surrogatepass")) // 2


def _cut_utf16(text: str, units: int) -> str:
    raw = text.encode("utf-16-le", "surrogatepass")[: max(0, units) * 2]
    if raw and 0xD800 <= int.from_bytes(raw[-2:], "little") <= 0xDBFF:
        raw = raw[:-2]
    return raw.decode("utf-16-le", "surrogatepass")


def _trim(text: str, limit: int) -> str:
    if _utf16_len(text) <= limit:
        return text
    return _cut_utf16(text, max(1, limit - 1)) + "…"


def _trim_with_suffix(name: str, suffix: str, limit: int = 26) -> str:
    if not suffix:
        return _trim(name, limit)
    suf_len = _utf16_len(suffix)
    if suf_len >= limit - 2:
        return _trim(name + suffix, limit)
    return _trim(name, limit - suf_len) + suffix


def _is_number(value) -> bool:
    return isinstance(value, (int, float)) and not isinstance(value, bool) and math.isfinite(value)


def _valid_icon(value) -> str | None:
    if not isinstance(value, str):
        return None
    cleaned = _clean_text(value)
    if not cleaned or len(cleaned) > 64:
        return None
    if cleaned in _BUILTIN_ICONS or cleaned.startswith("mdi:") or cleaned.startswith("emoji:"):
        return cleaned
    return None


def _valid_color(value) -> str | None:
    if isinstance(value, str) and _COLOR_RE.match(value.strip()):
        return value.strip().upper()
    return None


def resolve_on_color(value) -> str | None:
    if not isinstance(value, str):
        return None
    cleaned = value.strip()
    if not cleaned or cleaned.lower() == "auto":
        return None
    if cleaned.lower() in ON_COLOR_PRESETS:
        return ON_COLOR_PRESETS[cleaned.lower()]
    return _valid_color(cleaned)


def _valid_service(value) -> str | None:
    if not isinstance(value, str):
        return None
    cleaned = value.strip().lower()
    if re.match(r"^[a-z0-9_]+\.[a-z0-9_]+\Z", cleaned) and len(cleaned) <= 80:
        return cleaned
    return None


def _valid_entity_ref(value) -> str | None:
    if not isinstance(value, str):
        return None
    cleaned = value.strip().lower()
    if re.match(r"^[a-z0-9_]+\.[a-z0-9_]+\Z", cleaned) and len(cleaned) <= 120:
        return cleaned
    return None


def _valid_look(value) -> str | None:
    if not isinstance(value, str):
        return None
    cleaned = value.strip()
    if cleaned in ("", "inherit"):
        return None
    if _LOOK_RE.match(cleaned):
        return cleaned
    return None


def _format_meter_num(val: float, unit: str) -> str:
    if abs(val - round(val)) < 1e-6:
        s = str(int(round(val)))
    else:
        s = f"{val:.2f}".rstrip("0").rstrip(".")
    if not unit:
        return s
    if unit.startswith(("%", "°")):
        return f"{s}{unit}"
    return f"{s} {unit}"


def normalize_style(raw) -> dict:
    """Sanitize optional bar-level or per-entity chip style overrides."""
    if not isinstance(raw, dict):
        return {}
    clean: dict = {}
    for k, v in raw.items():
        if k in _CHIP_STYLE_KEYS:
            if k in ("opacity", "chip_tooltip_opacity"):
                if isinstance(v, int) and not isinstance(v, bool) and 0 <= v <= 100 and v % 5 == 0:
                    clean[k] = v
            elif k in DETAILS or k in MOTIFS:
                if valid_detail(k, v):
                    clean[k] = v
            elif k in CHIP_TYPOGRAPHY:
                if valid_typography(k, v):
                    clean[k] = v
            elif k == "gradient_stops":
                if valid_stops(v):
                    clean[k] = v
            elif k == "focus_ring":
                if v in ("normal", "strong", "large"):
                    clean[k] = v
            elif isinstance(v, str):
                text = _clean_text(v)
                if text and len(text) <= 64:
                    clean[k] = text
        elif k == "meter_style" and v in VALID_METER_STYLES:
            clean["meter_style"] = v
        elif k == "meter_color":
            col = _valid_color(v)
            if col:
                clean["meter_color"] = col
    return clean


KNOWN_OVERRIDE_KEYS = frozenset({
    "name",
    "icon",
    "icon_on",
    "icon_off",
    "icon_animation",
    "tile_size",
    "on_color",
    "show_room_temp",
    "muted",
    "expanded",
    "camera_look",
    "camera_close_after",
    "preview_camera",
    "crop",
    "tap_service",
    "tap_data",
    "tap_target",
    "tap_label",
    "color",
    "look",
    "variant",
    "meter_style",
    "meter_color",
    "step",
    "confirm",
    "confirm_label",
    "style",
    "picture",
    "graph",
})


def find_unknown_override_keys(raw) -> list[str]:
    if not isinstance(raw, dict):
        return []
    unknown: list[str] = []
    for entity_id, entry in raw.items():
        if isinstance(entity_id, str) and isinstance(entry, dict):
            for k in entry:
                if k not in KNOWN_OVERRIDE_KEYS and k not in unknown:
                    unknown.append(str(k))
    return unknown


def normalize_appearance(raw: object) -> str | None:
    if not isinstance(raw, str):
        return None
    val = raw.strip()
    if val == "quickbar":
        val = "quick_control"
    return val if val in VALID_APPEARANCES else None


def normalize_look_id(raw: object, custom_looks: set[str] | frozenset[str] = frozenset()) -> str | None:
    val = _valid_look(raw)
    if val == "quickbars" and "quickbars" not in custom_looks:
        return "quick-controls"
    return val


def normalize_overrides(raw, custom_looks: set[str] | frozenset[str] = frozenset()) -> dict[str, dict]:
    """Sanitize optional per-entity customization overrides from options."""
    if not isinstance(raw, dict):
        return {}
    result: dict[str, dict] = {}
    for entity_id, entry in raw.items():
        if not isinstance(entity_id, str) or "." not in entity_id or not isinstance(entry, dict):
            continue
        clean: dict = {}
        name = entry.get("name")
        if isinstance(name, str):
            text = _clean_text(name)
            if text:
                clean["name"] = _cut_utf16(text, 26)
        icon = _valid_icon(entry.get("icon"))
        if icon:
            clean["icon"] = icon
        icon_on = _valid_icon(entry.get("icon_on"))
        if icon_on:
            clean["icon_on"] = icon_on
        icon_off = _valid_icon(entry.get("icon_off"))
        if icon_off:
            clean["icon_off"] = icon_off
        if entry.get("icon_animation") in VALID_ICON_ANIMATIONS:
            clean["icon_animation"] = entry["icon_animation"]
        if entry.get("tile_size") in VALID_TILE_SIZES:
            clean["tile_size"] = entry["tile_size"]
        on_col = resolve_on_color(entry.get("on_color"))
        if on_col:
            clean["on_color"] = on_col
        if isinstance(entry.get("show_room_temp"), bool):
            clean["show_room_temp"] = entry["show_room_temp"]
        if isinstance(entry.get("muted"), bool):
            clean["muted"] = entry["muted"]
        if isinstance(entry.get("expanded"), bool):
            clean["expanded"] = entry["expanded"]
        camera_look = normalize_look_id(entry.get("camera_look"), custom_looks)
        if camera_look:
            clean["camera_look"] = camera_look
        close_after = entry.get("camera_close_after")
        if _is_number(close_after) and float(close_after).is_integer() and (close_after == 0 or 60 <= close_after <= 86400):
            clean["camera_close_after"] = int(close_after)
        if "crop" in entry:
            try:
                validate_crop(entry["crop"])
            except ValueError:
                pass
            else:
                clean["crop"] = dict(entry["crop"])
        prev_cam = _valid_entity_ref(entry.get("preview_camera"))
        if prev_cam and prev_cam.startswith("camera."):
            clean["preview_camera"] = prev_cam
        tap_svc = _valid_service(entry.get("tap_service"))
        if tap_svc:
            clean["tap_service"] = tap_svc
        if isinstance(entry.get("tap_data"), dict):
            clean["tap_data"] = {
                str(k): v for k, v in entry["tap_data"].items()
                if isinstance(k, str) and len(k) <= 48 and isinstance(v, (str, int, float, bool, list))
            }
        tap_tgt = _valid_entity_ref(entry.get("tap_target"))
        if tap_tgt:
            clean["tap_target"] = tap_tgt
        tap_lbl = entry.get("tap_label")
        if isinstance(tap_lbl, str):
            tl = _clean_text(tap_lbl)
            if tl:
                clean["tap_label"] = _cut_utf16(tl, 40)
        color = _valid_color(entry.get("color"))
        if color:
            clean["color"] = color
        look = normalize_look_id(entry.get("look"), custom_looks)
        if look:
            clean["look"] = look
        variant = normalize_appearance(entry.get("variant"))
        if variant:
            clean["variant"] = variant
        if entry.get("meter_style") in VALID_METER_STYLES:
            clean["meter_style"] = entry["meter_style"]
        meter_color = _valid_color(entry.get("meter_color"))
        if meter_color:
            clean["meter_color"] = meter_color
        step_val = entry.get("step")
        if step_val is False:
            clean["step"] = False
        elif step_val == "source":
            clean["step"] = "source"
        elif _is_number(step_val) and 0.1 <= float(step_val) <= 50.0:
            clean["step"] = int(round(step_val)) if float(step_val).is_integer() else round(float(step_val), 1)
        if isinstance(entry.get("confirm"), bool):
            clean["confirm"] = entry["confirm"]
        confirm_label = entry.get("confirm_label")
        if isinstance(confirm_label, str):
            cl = _clean_text(confirm_label)
            if cl:
                clean["confirm_label"] = _cut_utf16(cl, 40)
        if isinstance(entry.get("style"), dict):
            nested = normalize_style(entry["style"])
            if nested:
                clean["style"] = nested
        picture = tile_media.normalize_picture(entry.get("picture"))
        if picture:
            clean["picture"] = picture
        graph = tile_media.normalize_graph(entry.get("graph"))
        if graph:
            clean["graph"] = graph
        if clean:
            result[entity_id] = clean
    return result


def _light_supports_brightness(attrs: dict, is_on: bool, seen: bool | None = None, asked: bool = False) -> bool:
    """`seen`: it reported a brightness when it was last on. `asked`: the owner set a brightness step."""
    modes = attrs.get("supported_color_modes")
    reports = _is_number(attrs.get("brightness"))
    if not isinstance(modes, (list, tuple, set)):
        return is_on and reports
    if "brightness" in modes:
        return True
    if all(m in ("onoff", "unknown") for m in modes):
        return False
    # Color modes imply brightness, but a light behind an IR or RF remote can offer color_temp alone.
    # Its brightness is None while on. While off, that is true of every light.
    return asked or (reports if is_on else seen is not False)


def _light_color(attrs: dict, is_on: bool) -> str:
    if not is_on:
        return "#94A3B8"
    rgb = attrs.get("rgb_color")
    if isinstance(rgb, (list, tuple)) and len(rgb) == 3 and all(_is_number(c) for c in rgb):
        r, g, b = (max(0, min(255, int(round(c)))) for c in rgb)
        lum = (299 * r + 587 * g + 114 * b) / 1000
        if lum < 55:
            r = min(255, int(round(r + (255 - r) * 0.35)))
            g = min(255, int(round(g + (255 - g) * 0.35)))
            b = min(255, int(round(b + (255 - b) * 0.35)))
        return f"#{r:02X}{g:02X}{b:02X}"
    kelvin = attrs.get("color_temp_kelvin")
    if _is_number(kelvin):
        k = float(kelvin)
        if k <= 2400:
            return "#FFAB40"
        if k <= 3200:
            return "#FFD180"
        if k <= 4400:
            return "#FFF3E0"
        if k <= 5600:
            return "#CFE8FF"
        return "#90CAF9"
    return "#FFB74D"


def _format_relative_timestamp(raw_state: str, now_utc: datetime | None = None) -> str | None:
    parsed = dt_util.parse_datetime(raw_state)
    if parsed is None:
        try:
            parsed = datetime.fromisoformat(raw_state.replace("Z", "+00:00"))
        except ValueError:
            return None
    if parsed.tzinfo is None:
        return None
    now = now_utc or datetime.now(timezone.utc)
    delta = (now - parsed.astimezone(timezone.utc)).total_seconds()
    abs_d = abs(delta)
    if abs_d < 45:
        return "Just now"
    if delta > 0:
        if abs_d < 3600:
            return f"{max(1, int(round(abs_d / 60)))}m ago"
        if abs_d < 86400:
            return f"{max(1, int(round(abs_d / 3600)))}h ago"
        return f"{max(1, int(round(abs_d / 86400)))}d ago"
    if abs_d < 3600:
        return f"in {max(1, int(round(abs_d / 60)))}m"
    if abs_d < 86400:
        return f"in {max(1, int(round(abs_d / 3600)))}h"
    return f"in {max(1, int(round(abs_d / 86400)))}d"


def _format_sensor_value(raw_state: str, unit: str, device_class: str | None = None) -> str:
    cleaned = _clean_text(str(raw_state))
    if cleaned in ("unavailable", "unknown", ""):
        return "Unknown"
    if device_class == "timestamp" or ("T" in cleaned and len(cleaned) >= 19 and cleaned[:4].isdigit()):
        rel = _format_relative_timestamp(cleaned)
        if rel:
            return rel
    value = cleaned
    try:
        num = float(cleaned)
        if not math.isfinite(num):
            return "Unknown"
        if num.is_integer():
            value = str(int(num))
        elif abs(num) >= 100:
            value = f"{num:.0f}"
        else:
            value = f"{num:.1f}".rstrip("0").rstrip(".")
    except ValueError:
        pass
    clean_unit = _clean_text(unit)
    if not clean_unit:
        return value
    if clean_unit.startswith(("%", "°")):
        return f"{value}{clean_unit}"
    return f"{value} {clean_unit}"


def _unavailable_icon(domain: str, attrs: dict) -> str:
    if domain == "light":
        return "mdi:lightbulb-outline"
    if domain in ("switch", "input_boolean"):
        return "mdi:toggle-switch-off-outline"
    if domain == "fan":
        return "mdi:fan-off"
    if domain == "lock":
        return "mdi:lock-question"
    if domain == "cover":
        return _COVER_ICONS.get(attrs.get("device_class"), ("mdi:garage-open", "mdi:garage"))[1]
    if domain == "camera":
        return "mdi:cctv-off"
    if domain == "alarm_control_panel":
        return "mdi:shield-off-outline"
    if domain == "climate":
        return "mdi:thermostat"
    if domain == "media_player":
        return "mdi:speaker-off"
    if domain in ("number", "input_number"):
        return "mdi:tune-variant"
    if domain in ("select", "input_select"):
        return "mdi:form-select"
    if domain in ("button", "input_button"):
        return "mdi:gesture-tap-button"
    if domain == "scene":
        return "mdi:palette"
    if domain == "script":
        return "mdi:script-text-play-outline"
    if domain == "sensor":
        dc = attrs.get("device_class")
        if dc == "battery":
            return "mdi:battery"
        if dc in _SENSOR_ICONS:
            return _SENSOR_ICONS[dc][0]
        return "mdi:eye-outline"
    if domain == "binary_sensor":
        return _BINARY_SENSOR_STYLE.get(
            attrs.get("device_class"),
            ("mdi:radiobox-marked", "mdi:radiobox-blank", "On", "Off", "#4FC3F7", "#94A3B8"),
        )[1]
    if domain in _PRO_UNAVAILABLE_ICONS:
        return _PRO_UNAVAILABLE_ICONS[domain]
    return "mdi:alert-circle-outline"


_PRO_UNAVAILABLE_ICONS = {
    "vacuum": "mdi:robot-vacuum-off",
    "valve": "mdi:valve",
    "timer": "mdi:timer-off-outline",
    "automation": "mdi:robot-off",
    "humidifier": "mdi:air-humidifier-off",
    "water_heater": "mdi:water-boiler-off",
    "person": "mdi:account-off-outline",
}


def _meter_if_valid(value: float, min_v: float, max_v: float, step_v: float, unit: str, style: str) -> dict | None:
    if not (_is_number(value) and _is_number(min_v) and _is_number(max_v) and _is_number(step_v)):
        return None
    if min_v < -1000.0 or max_v > 10000.0 or max_v <= min_v:
        return None
    if value < -1000.0 or value > 10000.0:
        return None
    span = max_v - min_v
    clamped_step = min(span, max(0.01, step_v))
    if clamped_step > span:
        return None
    out: dict = {
        "value": value,
        "min": min_v,
        "max": max_v,
        "step": clamped_step,
        "style": style if style in VALID_METER_STYLES else "bar",
    }
    clean_unit = _clean_text(unit)[:8]
    if clean_unit:
        out["unit"] = clean_unit
    return out


def _features(attrs: dict) -> int:
    """The entity's supported_features bits; 0 when it does not report any."""
    value = attrs.get("supported_features", 0)
    return int(value) if isinstance(value, int) and not isinstance(value, bool) else 0


def _features_unknown(attrs: dict) -> bool:
    """True when the entity has no supported_features at all. A reported 0 means it supports nothing."""
    return attrs.get("supported_features") is None


def _format_temp(value: float) -> str:
    """One decimal at most: 70°, 21.5°."""
    return _format_meter_num(round(float(value), 1), "°")


def _climate_step(attrs: dict, custom_step: float | None) -> float:
    if custom_step:
        return custom_step
    raw = attrs.get("target_temp_step")
    return float(raw) if _is_number(raw) and raw > 0 else 1.0


def _climate_limits(attrs: dict, temperature_unit: str | None) -> tuple[float, float]:
    """The thermostat's own range, or a safe household range when it reports none."""
    low, high = (7.0, 35.0) if temperature_unit == "°C" else (50.0, 90.0)
    min_t = float(attrs["min_temp"]) if _is_number(attrs.get("min_temp")) else low
    max_t = float(attrs["max_temp"]) if _is_number(attrs.get("max_temp")) else high
    return (min_t, max_t) if max_t > min_t else (low, high)


def _climate_label(mode: str, modes: list[str]) -> str:
    if mode == "heat_cool" and "auto" in modes:
        return "Heat/Cool"
    return _CLIMATE_LABELS.get(mode, mode.replace("_", " ").title())


def _climate_modes(attrs: dict) -> list[str]:
    modes = attrs.get("hvac_modes")
    if not isinstance(modes, (list, tuple)):
        return []
    return list(dict.fromkeys(str(m) for m in modes if isinstance(m, str) and m))


def _climate_cycle(attrs: dict, raw_state: str, override: dict) -> list[str]:
    """HVAC modes the arrows may pick. With `confirm: true` power changes stay on the confirmed OK press."""
    modes = _climate_modes(attrs)
    if override.get("confirm") is True:
        if raw_state == "off":
            return []
        modes = [m for m in modes if m != "off"]
    return modes if len(modes) > 1 else []


def _climate_power_call(attrs: dict, raw_state: str, remembered: str | None) -> tuple[str, dict] | None:
    """The service that switches this thermostat off, or back on in its last mode; None when it can do neither."""
    modes = _climate_modes(attrs)
    features = _features(attrs)
    if raw_state != "off":
        if features & 128 or not modes:
            return "turn_off", {}
        return ("set_hvac_mode", {"hvac_mode": "off"}) if "off" in modes else None
    if remembered and (not modes or remembered in modes):
        return "set_hvac_mode", {"hvac_mode": remembered}
    if features & 256 or not modes:
        return "turn_on", {}
    running = [m for m in ("heat_cool", "heat", "cool") if m in modes] + [m for m in modes if m != "off"]
    return ("set_hvac_mode", {"hvac_mode": running[0]}) if running else None


def _media_tap(raw_state: str, attrs: dict) -> tuple[str, str] | None:
    """What OK does to a media player, as (verb, service); None when it supports no such action."""
    features = _features(attrs)
    known = not _features_unknown(attrs)
    if raw_state in ("off", "standby"):
        return ("Turn on", "turn_on") if not known or features & 128 else None
    if raw_state in ("playing", "buffering"):
        if not known or features & 1:
            return "Pause", "media_play_pause"
        if features & 4096:
            return "Stop", "media_stop"
    elif raw_state == "paused":
        if not known or features & (1 | 16384):
            return "Play", "media_play_pause"
    elif features & (1 | 16384):
        return "Play", "media_play_pause"
    return ("Turn off", "turn_off") if not known or features & 256 else None


def _media_has_volume(attrs: dict) -> bool:
    features = _features(attrs)
    return bool(features & (4 | 1024)) or (_features_unknown(attrs) and _is_number(attrs.get("volume_level")))


def _media_line(attrs: dict, prefix: str = "") -> str:
    """Title and artist (or show) on one line, after an optional state such as Paused."""
    def clean(key: str) -> str:
        value = attrs.get(key)
        return _clean_text(value) if isinstance(value, str) else ""

    title = clean("media_title")
    artist = clean("media_artist") or clean("media_album_artist") or clean("media_series_title")
    parts = [prefix, title, artist if artist.casefold() != title.casefold() else ""]
    return _trim(" · ".join(p for p in parts if p), 40)


def _cover_guarded(attrs: dict, override: dict) -> bool:
    confirm = override.get("confirm")
    return confirm if isinstance(confirm, bool) else attrs.get("device_class") in _GUARDED_COVERS


def _cover_position(attrs: dict) -> int | None:
    pos = attrs.get("current_position")
    return max(0, min(100, int(round(pos)))) if _is_number(pos) else None


def _cover_call(action: str, attrs: dict) -> tuple[str, dict] | None:
    """The service for open, close or stop; covers that only take a position get 100 or 0."""
    features = _features(attrs)
    if action == "stop":
        return ("stop_cover", {}) if features & 8 else None
    bit, service, position = (1, "open_cover", 100) if action == "open" else (2, "close_cover", 0)
    if _features_unknown(attrs) or features & bit:
        return service, {}
    return ("set_cover_position", {"position": position}) if features & 4 else None


def _cover_tap(raw_state: str, attrs: dict, last_closing: bool) -> str | None:
    """The one action OK offers now. It matches Home Assistant's own toggle: stop while moving, then reverse."""
    if raw_state in ("opening", "closing"):
        if _cover_call("stop", attrs):
            return "stop"
        wanted = "close" if raw_state == "opening" else "open"
    elif raw_state == "closed":
        wanted = "open"
    elif raw_state == "open":
        wanted = "open" if last_closing and _cover_position(attrs) != 100 else "close"
        if not _cover_call(wanted, attrs):
            wanted = "close" if wanted == "open" else "open"
    else:
        return None
    return wanted if _cover_call(wanted, attrs) else None


def _vacuum_call(raw_state: str, features: int) -> str | None:
    """The one vacuum service OK runs now: pause, send home or stop while cleaning, otherwise start."""
    if raw_state == "cleaning":
        for bit, service in ((4, "pause"), (16, "return_to_base"), (8, "stop")):
            if features & bit:
                return service
        return None
    return "start" if features & 8192 else None


_VACUUM_TIPS = {"pause": "Pause {}", "return_to_base": "Send {} home", "stop": "Stop {}", "start": "Start {}"}


def _valve_call(action: str, features: int) -> tuple[str, dict] | None:
    """The service for open, close or stop; valves that only take a position get 100 or 0."""
    if action == "stop":
        return ("stop_valve", {}) if features & 8 else None
    bit, service, position = (1, "open_valve", 100) if action == "open" else (2, "close_valve", 0)
    if features & bit:
        return service, {}
    return ("set_valve_position", {"position": position}) if features & 4 else None


def _valve_tap(raw_state: str, features: int) -> str | None:
    """Stop a moving valve that can stop, otherwise go the other way."""
    if raw_state in ("opening", "closing") and features & 8:
        return "stop"
    wanted = {"open": "close", "opening": "close", "closed": "open", "closing": "open"}.get(raw_state)
    return wanted if wanted and _valve_call(wanted, features) else None


def _short_duration(raw) -> str | None:
    """A timer's H:MM:SS as 4:12 under an hour, 1:30:00 above."""
    match = re.fullmatch(r"(\d{1,4}):(\d{2}):(\d{2})", raw.strip()) if isinstance(raw, str) else None
    if not match:
        return None
    hours, minutes, seconds = (int(part) for part in match.groups())
    return f"{hours}:{minutes:02d}:{seconds:02d}" if hours else f"{minutes}:{seconds:02d}"


def _timer_end(raw) -> str | None:
    parsed = dt_util.parse_datetime(raw) if isinstance(raw, str) else None
    return dt_util.as_local(parsed).strftime("%H:%M") if parsed is not None else None


def _water_heater_limits(attrs: dict, temperature_unit: str | None) -> tuple[float, float]:
    """The heater's own range, or a safe household range when it reports none."""
    low, high = (30.0, 70.0) if temperature_unit == "°C" else (86.0, 160.0)
    min_t = float(attrs["min_temp"]) if _is_number(attrs.get("min_temp")) else low
    max_t = float(attrs["max_temp"]) if _is_number(attrs.get("max_temp")) else high
    return (min_t, max_t) if max_t > min_t else (low, high)


def _humidity_limits(attrs: dict) -> tuple[float, float]:
    min_h = float(attrs["min_humidity"]) if _is_number(attrs.get("min_humidity")) else 0.0
    max_h = float(attrs["max_humidity"]) if _is_number(attrs.get("max_humidity")) else 100.0
    return (min_h, max_h) if max_h > min_h else (0.0, 100.0)


def _humidity_step(attrs: dict, custom_step: float | None) -> float:
    if custom_step:
        return custom_step
    raw = attrs.get("target_humidity_step")
    return float(raw) if _is_number(raw) and raw > 0 else 5.0


def build_chip_payload(
    entity_id: str,
    state_obj,
    position: str,
    override: dict | None = None,
    *,
    appearance: str = "chip",
    bar_look: str | None = None,
    bar_style: dict | None = None,
    bar_on_color: str | None = None,
    tv_chip_look: str | None = None,
    order: int | None = None,
    fallback_level: int = 0,
    camera_open: bool = False,
    camera_state: str | None = None,
    allow_step: bool = True,
    allow_alt: bool = False,
    temperature_unit: str | None = None,
    pending_mode: str | None = None,
    cover_last_closing: bool = False,
    light_reports_brightness: bool | None = None,
    allow_unlit: bool = False,
) -> dict:
    domain = entity_id.split(".", 1)[0]
    is_missing = state_obj is None
    raw_state = _clean_text(str(state_obj.state)) if (state_obj is not None and state_obj.state is not None) else ""
    attrs = state_obj.attributes if (state_obj is not None and isinstance(state_obj.attributes, dict)) else {}
    ov = override or {}
    fallback_name = entity_id.split(".", 1)[-1].replace("_", " ").title() or entity_id
    default_name = _clean_text(str(attrs.get("friendly_name") or "")) or fallback_name
    name = ov.get("name") or default_name
    custom_icon = ov.get("icon")
    ha_icon = _valid_icon(attrs.get("icon"))
    custom_color = ov.get("color")
    variant = ov.get("variant") or (appearance if appearance in VALID_APPEARANCES else "chip")
    is_quick_control = variant == "quick_control"
    is_card_variant = variant in ("tile", "square", "icon", "quick_control")
    shows_sublabel = variant in ("tile", "square", "quick_control")
    step_override = ov.get("step")
    step_disabled = (not allow_step) or (step_override is False)
    custom_step = float(step_override) if _is_number(step_override) else None

    bar_st = dict(bar_style or {})
    bar_meter_style = bar_st.pop("meter_style", None)
    bar_meter_color = bar_st.pop("meter_color", None)
    ov_st = dict(ov.get("style") or {})
    ov_meter_style = ov.get("meter_style") or ov_st.pop("meter_style", None)
    ov_meter_color = ov.get("meter_color") or ov_st.pop("meter_color", None)
    merged_style = {**bar_st, **ov_st}
    resolved_look = ov.get("look") or bar_look
    # A Studio panel sends a complete palette. Carry its named Look so the
    # receiver can also resolve the dock, even with one tile or a custom first
    # tile. The repeated motif on a filled tile identifies the shared palette.
    # A local background deliberately replaces that tile's artwork instead.
    if is_quick_control and isinstance(bar_st.get("motif"), str):
        panel_look = bar_st["motif"].replace("_", "-")
        if panel_look in MOTIF_LOOKS and (not resolved_look or resolved_look == panel_look):
            resolved_look = panel_look
            if "background" in ov_st and "motif" not in ov_st:
                merged_style.pop("motif", None)
    meter_style_pref = ov_meter_style or bar_meter_style
    meter_color_pref = ov_meter_color or bar_meter_color

    features = _features(attrs)
    is_on = raw_state in ("on", "open", "opening", "unlocked", "heat", "cool", "heat_cool", "auto", "dry", "fan_only")

    step = False
    step_hint = None
    alt = False
    alt_hint: str | None = None
    can_alt = allow_alt and not step_disabled
    never_confirm = False
    button_id: str | None = "toggle"
    chip_kind = "status" if domain in READONLY_DOMAINS else "control"
    chip_state: str | None = "off"
    indicator: str | None = None
    sublabel: str | None = None
    meter: dict | None = None
    default_confirm = False
    tip = ""
    icon_anim: str | None = None
    badge: str | None = None
    default_tile_size = "compact"
    unlit = False

    is_unavail = is_missing or raw_state == "unavailable"
    is_unknown = raw_state in ("unknown", "")
    assumed_unknown = (
        not is_unavail
        and is_unknown
        and attrs.get("assumed_state") is True
        and domain in ("light", "switch", "input_boolean", "fan", "cover")
    )
    if is_unavail or (is_unknown and domain not in STATELESS_ACTION_DOMAINS and not assumed_unknown):
        status_word = "Unavailable" if is_unavail else "Unknown"
        icon = _unavailable_icon(domain, attrs)
        color = "#94A3B8"
        chip_state = "off"
        indicator = "none"
        button_id = None
        sublabel = status_word
        text = _trim(name, 26) if is_card_variant else _trim_with_suffix(name, f" · {status_word}")
    elif assumed_unknown:
        icon = _unavailable_icon(domain, attrs)
        color = "#94A3B8"
        chip_state = "off"
        indicator = "action"
        button_id = "toggle"
        sublabel = "Unknown"
        tip = f"Toggle {name}"
        if domain == "cover" and attrs.get("device_class") in _GUARDED_COVERS:
            default_confirm = True
        text = _trim(name, 26) if is_card_variant else _trim_with_suffix(name, " · Unknown")
    elif domain == "light":
        icon = "mdi:lightbulb" if is_on else "mdi:lightbulb-outline"
        color = _light_color(attrs, is_on)
        tip = f"Turn off {name}" if is_on else f"Turn on {name}"
        dimmable = _light_supports_brightness(attrs, is_on, light_reports_brightness, custom_step is not None)
        pct = None
        if is_on and _is_number(attrs.get("brightness")):
            pct = max(1, min(100, int(round(attrs["brightness"] * 100 / 255))))
        suffix = f" {pct}%" if pct is not None else ""
        text = _trim(name, 26) if is_card_variant else _trim_with_suffix(name, suffix)
        chip_state = "on" if is_on else "off"
        if dimmable:
            default_tile_size = "medium"
            indicator = "level"
            sublabel = "On" if is_on else "Off"
            if not step_disabled:
                step = True
                step_hint = "Brightness"
                m_step = int(round(custom_step)) if custom_step else 10
                meter = {
                    "value": pct if pct is not None else (100 if is_on else 0),
                    "min": 0,
                    "max": 100,
                    "step": max(1, min(50, m_step)),
                    "unit": "%",
                    "style": meter_style_pref or "bar",
                }
        else:
            indicator = "toggle"
            sublabel = "On" if is_on else "Off"
    elif domain in ("switch", "input_boolean"):
        icon = "mdi:toggle-switch" if is_on else "mdi:toggle-switch-off-outline"
        color = "#4FC3F7" if is_on else "#94A3B8"
        tip = f"Turn off {name}" if is_on else f"Turn on {name}"
        text = _trim(name, 26)
        chip_state = "on" if is_on else "off"
        indicator = "toggle"
        sublabel = "On" if is_on else "Off"
    elif domain == "fan":
        icon = "mdi:fan" if is_on else "mdi:fan-off"
        color = "#4FC3F7" if is_on else "#94A3B8"
        tip = f"Turn off {name}" if is_on else f"Turn on {name}"
        if is_on:
            icon_anim = "spin"
        pct = max(0, min(100, int(round(attrs["percentage"])))) if (is_on and _is_number(attrs.get("percentage"))) else None
        suffix = f" {pct}%" if pct is not None else ""
        text = _trim(name, 26) if is_card_variant else _trim_with_suffix(name, suffix)
        chip_state = "on" if is_on else "off"
        has_speed = bool(features & 1) or (is_on and _is_number(attrs.get("percentage")))
        if has_speed:
            default_tile_size = "medium"
            indicator = "level"
            sublabel = "Running" if is_on else "Off"
            if not step_disabled:
                step = True
                step_hint = "Speed"
                raw_step = attrs.get("percentage_step")
                m_step = int(round(custom_step)) if custom_step else (
                    max(1, int(round(raw_step))) if (_is_number(raw_step) and raw_step > 0) else 25
                )
                meter = {
                    "value": pct if pct is not None else 0,
                    "min": 0,
                    "max": 100,
                    "step": max(1, min(50, m_step)),
                    "unit": "%",
                    "style": meter_style_pref or "ticks",
                }
        else:
            indicator = "toggle"
            sublabel = "Running" if is_on else "Off"
    elif domain == "lock":
        indicator = "lock"
        if raw_state in ("unlocked", "open"):
            icon, color, tip, chip_state, button_id = "mdi:lock-open-variant", "#FFB74D", f"Lock {name}", "on", "lock"
            sublabel = "Unlocked" if raw_state == "unlocked" else "Open"
        elif raw_state == "locked":
            icon, color, chip_state = "mdi:lock", "#81C784", "off"
            if bool(attrs.get("code_format")):
                tip, button_id, sublabel = f"{name} (code needed)", None, "Code needed"
            else:
                tip, button_id, sublabel, default_confirm = f"Unlock {name}", "unlock", "Locked", True
        elif raw_state == "jammed":
            icon, color, tip, chip_state, button_id = "mdi:lock-alert", "#E57373", f"Lock {name}", "on", "lock"
            sublabel = "Jammed"
        elif raw_state in ("locking", "unlocking", "opening"):
            icon, color, tip, chip_state, button_id = "mdi:lock-clock", "#FFB74D", f"{name} ({raw_state})", "on", None
            sublabel = f"{raw_state.title()}…"
        else:
            icon, color, tip, chip_state, button_id = "mdi:lock-question", "#94A3B8", f"{name} unavailable", "off", None
            sublabel = "Unavailable"
        text = _trim(name, 26)
    elif domain == "cover":
        opened = raw_state in ("open", "opening")
        closing = raw_state == "closing"
        moving = raw_state in ("opening", "closing")
        device_class = attrs.get("device_class")
        open_icon, closed_icon = _COVER_ICONS.get(device_class, ("mdi:garage-open", "mdi:garage"))
        icon = open_icon if (opened or closing) else closed_icon
        color = "#FFB74D" if (opened or closing) else "#81C784"
        if moving:
            icon_anim = "pulse"
        default_confirm = device_class in _GUARDED_COVERS
        guarded = _cover_guarded(attrs, ov)
        button_id = _cover_tap(raw_state, attrs, cover_last_closing)
        # Stopping a moving door is the safe direction, so it never waits for a second press.
        never_confirm = button_id == "stop"
        tip = f"{(button_id or '').title()} {name}".strip()
        pos = _cover_position(attrs)
        chip_state = "on" if (opened or closing) else "off"
        cover_sub = "Opening…" if raw_state == "opening" else "Closing…" if closing else ("Open" if raw_state == "open" else "Closed")
        partial = pos is not None and (moving or 0 < pos < 100)
        suffix = f" {pos}%" if (partial and not moving) else f" · {cover_sub}"
        text = _trim(name, 26) if is_card_variant else _trim_with_suffix(name, suffix)
        default_tile_size = "medium"
        indicator = "toggle"
        # The slider already shows the position; without one the state line carries it.
        sublabel = (f"{cover_sub} {pos}%" if moving else f"{cover_sub} · {pos}%") if partial else cover_sub
        if (features & 4) and not guarded:
            indicator = "level"
            if not step_disabled:
                default_tile_size = "tall"
                sublabel = cover_sub
                step = True
                step_hint = "Position"
                m_step = int(round(custom_step)) if custom_step else 10
                meter = {
                    "value": pos if pos is not None else (100 if opened else 0),
                    "min": 0,
                    "max": 100,
                    "step": max(1, min(50, m_step)),
                    "unit": "%",
                    "style": meter_style_pref or "bar",
                }
                alt = can_alt
                alt_hint = "Open / close"
        elif (features & 3) == 3 and not guarded and not step_disabled:
            # No position control: the arrows open and close, so a blind stopped halfway can still go either way.
            step = True
            step_hint = "Open / close"
    elif domain == "camera":
        raw_lower = raw_state.lower()
        icon = "mdi:doorbell-video" if "doorbell" in entity_id.lower() else "mdi:cctv"
        button_id = "show"
        indicator = "action"
        text = _trim(name, 26)
        if camera_open:
            color = "#EF4444" if raw_lower == "recording" else "#4FC3F7"
            sublabel = (
                "Queued"
                if camera_state == "queued"
                else ("Waiting" if camera_state == "waiting" else "Showing")
            )
            chip_state = "on"
            icon_anim = "pulse" if sublabel == "Showing" else None
            # A camera that still waits for a place can only be called off.
            tip = f"Go to {name}" if sublabel == "Showing" else f"Close {name}"
        else:
            tip = f"Show {name}"
            if raw_lower == "recording":
                color, sublabel, chip_state, icon_anim = "#EF4444", "Recording", "on", "pulse"
            elif raw_lower == "streaming":
                color, sublabel, chip_state = "#4FC3F7", "Live", "on"
            elif raw_lower == "off":
                color, sublabel, chip_state = "#94A3B8", "Off", "off"
            else:
                color = "#4FC3F7"
                sublabel = "View"
                chip_state = "off"
    elif domain == "alarm_control_panel":
        raw_lower = raw_state.lower()
        text = _trim(name, 26)
        indicator = "lock"
        code_arm_req = attrs.get("code_arm_required", True) is not False
        if raw_lower == "triggered":
            icon, color, sublabel, chip_state, button_id, icon_anim = "mdi:shield-alert", "#EF4444", "Triggered", "on", None, "pulse"
        elif raw_lower in ("armed_away", "armed_night", "armed_vacation"):
            icon, color, sublabel, chip_state, button_id = "mdi:shield-lock", "#FFB74D", raw_lower.replace("_", " ").title(), "on", None
        elif raw_lower in ("armed_home", "armed_custom_bypass"):
            icon, color, sublabel, chip_state, button_id = "mdi:shield-home", "#FFB74D", "Armed Home" if raw_lower == "armed_home" else "Armed", "on", None
        elif raw_lower in ("arming", "pending"):
            icon, color, sublabel, chip_state, button_id, icon_anim = "mdi:shield-sync", "#FFB74D", f"{raw_lower.title()}…", "on", None, "pulse"
        elif raw_lower == "disarmed":
            icon, color, sublabel, chip_state = "mdi:shield-off-outline", "#81C784", "Disarmed", "off"
            if not code_arm_req:
                if features == 0 or (features & 1):
                    button_id, tip, default_confirm = "arm_home", f"Arm Home {name}", True
                elif features & 2:
                    button_id, tip, default_confirm = "arm_away", f"Arm Away {name}", True
                else:
                    button_id = None
            else:
                button_id = None
        else:
            icon, color, sublabel, chip_state, button_id = "mdi:shield-outline", "#94A3B8", raw_state.title() or "Unknown", "off", None
    elif domain == "climate":
        default_tile_size = "tall"
        active = raw_state != "off"
        hvac_action = str(attrs.get("hvac_action") or "").lower()
        if active and hvac_action in ("heating", "cooling"):
            icon_anim = "pulse"
        target_temp = attrs.get("temperature") if _is_number(attrs.get("temperature")) else None
        target_low = attrs.get("target_temp_low") if _is_number(attrs.get("target_temp_low")) else None
        target_high = attrs.get("target_temp_high") if _is_number(attrs.get("target_temp_high")) else None
        shows_room = ov.get("show_room_temp", True) and _is_number(attrs.get("current_temperature"))
        curr_temp = attrs["current_temperature"] if shows_room else None
        unlit = active and hvac_action in ("idle", "off")
        if curr_temp is not None and is_quick_control:
            badge = _format_temp(curr_temp)
        dual_setpoint = target_temp is None and target_low is not None and target_high is not None
        icon = "mdi:air-conditioner" if (is_quick_control and raw_state == "cool") else "mdi:thermostat"
        color = _CLIMATE_COLORS.get(raw_state, "#FFB74D" if active else "#94A3B8")
        chip_state = "on" if active else "off"
        hvac_modes = _climate_modes(attrs)
        mode_lbl = _climate_label(raw_state, hvac_modes)
        action_lbl = _CLIMATE_ACTIONS.get(hvac_action) if active else None
        if action_lbl and hvac_action in _CLIMATE_OWN_ACTION.get(raw_state, ()):
            short_lbl = full_lbl = action_lbl
        elif action_lbl:
            full_lbl = f"{mode_lbl} · {action_lbl}"
            short_lbl = mode_lbl if hvac_action == "idle" else action_lbl
        else:
            short_lbl = full_lbl = mode_lbl
        target_txt = None
        if dual_setpoint:
            target_txt = f"{_format_meter_num(round(float(target_low), 1), '')}–{_format_temp(target_high)}"
        elif target_temp is not None:
            target_txt = _format_temp(target_temp)
        now_txt = _format_temp(curr_temp) if curr_temp is not None else None
        if not active:
            suffix = f" {now_txt or target_txt}" if (now_txt or target_txt) else ""
        elif target_txt and now_txt and not dual_setpoint and now_txt != target_txt:
            suffix = f" {now_txt[:-1]}→{target_txt}"
        else:
            suffix = f" {target_txt or now_txt}" if (target_txt or now_txt) else ""
        text = _trim(name, 26) if is_card_variant else _trim_with_suffix(name, suffix)
        indicator = "level" if (active and target_temp is not None) else "toggle"
        if active and target_temp is not None and not step_disabled:
            step = True
            step_hint = "Temp"
            button_id = "adjust"
            tip = f"Adjust {name} temp"
            min_t, max_t = _climate_limits(attrs, temperature_unit)
            meter = _meter_if_valid(
                float(target_temp),
                min_t,
                max_t,
                _climate_step(attrs, custom_step),
                temperature_unit or "°",
                meter_style_pref or "ticks",
            )
        else:
            tip = f"Turn off {name}" if active else f"Turn on {name}"
            default_confirm = True
        cycle = _climate_cycle(attrs, raw_state, ov) if can_alt else []
        if cycle:
            alt = True
            alt_hint = f"Mode: {_climate_label(pending_mode or raw_state, hvac_modes)}"
        if button_id == "toggle" and _climate_power_call(attrs, raw_state, None) is None:
            # No way to switch this thermostat off: OK opens the mode arrows, or the tile only reports.
            button_id = "adjust" if cycle else None
            tip = f"Change {name} mode"
            default_confirm = False
        if pending_mode:
            sublabel = f"{_climate_label(pending_mode, hvac_modes)}…"
        elif meter is not None or not active or not target_txt:
            # A slider or room badge already shows the other numbers.
            sublabel = full_lbl
        else:
            sublabel = f"{short_lbl} · {target_txt}" if badge else f"{short_lbl} {target_txt}"
        if not pending_mode and not badge and now_txt and (not active or now_txt != target_txt):
            sublabel = f"{sublabel} · now {now_txt}"
    elif domain == "media_player":
        playing = raw_state in ("playing", "buffering")
        paused = raw_state == "paused"
        active = raw_state not in ("off", "standby")
        muted = active and attrs.get("is_volume_muted") is True
        if playing:
            icon, color = "mdi:play-circle", "#4FC3F7"
        elif paused:
            icon, color = "mdi:pause-circle", "#FFB74D"
        elif active:
            icon, color = "mdi:speaker", "#81C784"
        else:
            icon, color = "mdi:speaker-off", "#94A3B8"
        if muted:
            icon = "mdi:volume-off"
        tap = _media_tap(raw_state, attrs)
        tip = f"{tap[0]} {name}" if tap else f"Adjust {name}"
        chip_state = "on" if (playing or active) else "off"
        source_mode = step_override == "source"
        sources = [src for src in (attrs.get("source_list") or []) if isinstance(src, str) and _clean_text(src)]
        curr_src = _clean_text(str(attrs.get("source") or ""))
        can_mute = active and bool(features & 8)
        default_tile_size = "medium"
        if source_mode:
            suffix = f" · {curr_src}" if curr_src else ""
            text = _trim(name, 26) if is_card_variant else _trim_with_suffix(name, suffix)
            sublabel = _trim(curr_src, 26) if curr_src else ("Playing" if playing else "Paused" if paused else "Idle" if active else "Off")
            indicator = "action"
            if len(sources) > 1 and not step_disabled:
                step = True
                step_hint = "Source"
        else:
            vol = max(0, min(100, int(round(attrs["volume_level"] * 100)))) if (active and _is_number(attrs.get("volume_level"))) else None
            suffix = " Muted" if muted else (f" {vol}%" if vol is not None else "")
            text = _trim(name, 26) if is_card_variant else _trim_with_suffix(name, suffix)
            if paused:
                # Paused and muted: the line says Paused and the icon shows the mute.
                sublabel = _media_line(attrs, "Paused")
            elif muted:
                sublabel = _media_line(attrs if playing else {}, "Muted")
            elif playing:
                sublabel = _media_line(attrs) or "Playing"
            else:
                sublabel = "Idle" if active else "Off"
            if active and _media_has_volume(attrs):
                indicator = "level"
                if not step_disabled:
                    default_tile_size = "tall"
                    step = True
                    step_hint = "Volume"
                    m_step = int(round(custom_step)) if custom_step else 5
                    meter = {
                        # A muted player keeps its level here, so one step up unmutes at a volume you can see.
                        "value": vol if vol is not None else 0,
                        "min": 0,
                        "max": 100,
                        "step": max(1, min(25, m_step)),
                        "unit": "%",
                        "style": meter_style_pref or "segmented",
                    }
            else:
                indicator = "action"
                if can_mute and not step_disabled:
                    step = True
                    step_hint = "Mute"
        if active and can_alt:
            if features & (16 | 32):
                alt = True
                alt_hint = "Track" if (features & 48) == 48 else ("Next track" if features & 32 else "Previous track")
            elif can_mute and step_hint != "Mute":
                alt = True
                alt_hint = "Mute"
        if tap is None:
            button_id = "adjust" if (step or alt) else None
    elif domain in ("number", "input_number"):
        try:
            val_num = float(raw_state)
        except ValueError:
            val_num = float("nan")
        if not math.isfinite(val_num):
            icon, color, chip_state, indicator, button_id = "mdi:tune-variant", "#94A3B8", "off", "none", None
            sublabel = "Unavailable"
            text = _trim(name, 26) if is_card_variant else _trim_with_suffix(name, " · Unavailable")
        else:
            default_tile_size = "medium"
            min_v = float(attrs["min"]) if _is_number(attrs.get("min")) else 0.0
            max_v = float(attrs["max"]) if _is_number(attrs.get("max")) else 100.0
            if max_v <= min_v:
                min_v, max_v = 0.0, 100.0
            raw_step = attrs.get("step")
            m_step = custom_step if custom_step else (
                float(raw_step) if (_is_number(raw_step) and raw_step > 0) else 1.0
            )
            unit = _clean_text(str(attrs.get("unit_of_measurement") or ""))[:8]
            icon = "mdi:tune-variant"
            color = "#4FC3F7"
            chip_state = "on" if val_num > min_v else None
            formatted = _format_meter_num(val_num, unit)
            text = _trim(name, 26) if is_card_variant else _trim_with_suffix(name, f" {formatted}")
            meter = _meter_if_valid(val_num, min_v, max_v, m_step, unit, meter_style_pref or "bar")
            indicator = "level" if meter is not None else ("action" if not step_disabled else "none")
            sublabel = f"{_format_meter_num(min_v, '')}–{_format_meter_num(max_v, unit)}" if meter is not None else formatted
            if step_disabled:
                button_id = None
            else:
                tip = f"Step {name}"
                step = True
                step_hint = "Value"
    elif domain in ("select", "input_select"):
        options = [o for o in (attrs.get("options") or []) if isinstance(o, str) and _clean_text(o)]
        icon = "mdi:form-select"
        color = "#4FC3F7"
        chip_state = "off" if raw_state.lower() in ("off", "none", "idle") else "on"
        text = _trim(name, 26) if is_card_variant else _trim_with_suffix(name, f" · {raw_state}")
        sublabel = _trim(raw_state, 40)
        indicator = "action"
        tip = f"Next {name}"
        if len(options) > 1 and not step_disabled:
            step = True
            step_hint = "Option"
    elif domain in ("button", "input_button"):
        icon = "mdi:gesture-tap-button"
        color = "#4FC3F7"
        tip = f"Press {name}"
        text = _trim(name, 26)
        chip_state = "off"
        indicator = "action"
        sublabel = "Press"
    elif domain == "scene":
        icon = "mdi:palette"
        color = "#BA68C8"
        tip = f"Activate {name}"
        text = _trim(name, 26)
        chip_state = "off"
        indicator = "action"
        sublabel = "Scene"
    elif domain == "sensor":
        chip_kind = "status"
        chip_state = None
        indicator = "none"
        button_id = None
        device_class = attrs.get("device_class")
        if device_class == "battery":
            low = False
            try:
                low = float(raw_state) < 20
            except (TypeError, ValueError):
                pass
            icon = "mdi:battery-alert" if low else "mdi:battery"
            color = "#E57373" if low else "#81C784"
        elif device_class in _SENSOR_ICONS:
            icon, color = _SENSOR_ICONS[device_class]
        else:
            icon = "mdi:eye-outline"
            color = "#94A3B8"
        val = _format_sensor_value(raw_state, str(attrs.get("unit_of_measurement") or ""), device_class)
        text = _trim(name, 26) if is_card_variant else _trim_with_suffix(name, f" {val}")
        sublabel = val
    elif domain == "binary_sensor":
        chip_kind = "status"
        indicator = "none"
        button_id = None
        device_class = attrs.get("device_class")
        on_icon, off_icon, on_word, off_word, on_col, off_col = _BINARY_SENSOR_STYLE.get(
            device_class,
            ("mdi:radiobox-marked", "mdi:radiobox-blank", "On", "Off", "#4FC3F7", "#94A3B8"),
        )
        if raw_state == "on":
            icon, color, word, chip_state = on_icon, on_col, on_word, "on"
        else:
            icon, color, word, chip_state = off_icon, off_col, off_word, "off"
        text = _trim(name, 26) if is_card_variant else _trim_with_suffix(name, f" · {word}")
        sublabel = word
    elif domain == "person":
        indicator = "none"
        button_id = None
        # The state is home, not_home or the name of a zone.
        if raw_state == "home":
            icon, color, chip_state, sublabel = "mdi:account", "#81C784", "on", "Home"
        elif raw_state == "not_home":
            icon, color, chip_state, sublabel = "mdi:account-outline", "#94A3B8", "off", "Away"
        else:
            icon, color, chip_state, sublabel = "mdi:account-outline", "#4FC3F7", "off", raw_state
        text = _trim(name, 26) if is_card_variant else _trim_with_suffix(name, f" · {sublabel}")
    elif domain == "vacuum":
        icon = "mdi:robot-vacuum"
        indicator = "action"
        sublabel = raw_state.replace("_", " ").title()
        text = _trim(name, 26) if is_card_variant else _trim_with_suffix(name, f" · {sublabel}")
        if raw_state in ("cleaning", "returning"):
            color, chip_state, icon_anim = ("#4FC3F7" if raw_state == "cleaning" else "#FFB74D"), "on", "pulse"
        else:
            color, chip_state = ("#E57373" if raw_state == "error" else "#94A3B8"), "off"
        service = _vacuum_call(raw_state, features)
        button_id = "toggle" if service else None
        tip = _VACUUM_TIPS[service].format(name) if service else ""
    elif domain == "valve":
        opened = raw_state in ("open", "opening")
        moving = raw_state in ("opening", "closing")
        icon = "mdi:valve" if moving else ("mdi:valve-open" if raw_state == "open" else "mdi:valve-closed")
        color = "#4FC3F7" if opened or moving else "#94A3B8"
        chip_state = "on" if opened or moving else "off"
        if moving:
            icon_anim = "pulse"
        button_id = _valve_tap(raw_state, features)
        never_confirm = button_id == "stop"
        tip = f"{(button_id or '').title()} {name}".strip()
        pos = _cover_position(attrs)
        valve_sub = "Opening…" if raw_state == "opening" else "Closing…" if raw_state == "closing" else (
            "Open" if raw_state == "open" else "Closed"
        )
        partial = pos is not None and (moving or 0 < pos < 100)
        text = _trim(name, 26) if is_card_variant else _trim_with_suffix(name, f" {pos}%" if partial and not moving else f" · {valve_sub}")
        indicator = "toggle"
        sublabel = f"{valve_sub} · {pos}%" if partial and not moving else valve_sub
        if features & 4 and not step_disabled:
            indicator = "level"
            default_tile_size = "tall"
            sublabel = valve_sub
            step = True
            step_hint = "Position"
            meter = {
                "value": pos if pos is not None else (100 if opened else 0),
                "min": 0,
                "max": 100,
                "step": max(1, min(50, int(round(custom_step)) if custom_step else 10)),
                "unit": "%",
                "style": meter_style_pref or "bar",
            }
    elif domain == "timer":
        indicator = "action"
        button_id = "toggle"
        if raw_state == "active":
            icon, color, chip_state, icon_anim = "mdi:timer-sand", "#4FC3F7", "on", "pulse"
            end = _timer_end(attrs.get("finishes_at"))
            sublabel = f"Until {end}" if end else "Running"
            tip = f"Pause {name}"
        elif raw_state == "paused":
            icon, color, chip_state = "mdi:timer-pause-outline", "#FFB74D", "on"
            left = _short_duration(attrs.get("remaining"))
            sublabel = f"Paused · {left} left" if left else "Paused"
            tip = f"Resume {name}"
        else:
            icon, color, chip_state = "mdi:timer-outline", "#94A3B8", "off"
            length = _short_duration(attrs.get("duration"))
            sublabel = f"Idle · {length}" if length else "Idle"
            tip = f"Start {name}"
        text = _trim(name, 26) if is_card_variant else _trim_with_suffix(name, f" · {sublabel}")
    elif domain == "automation":
        indicator = "toggle"
        if raw_state == "on":
            icon, color, chip_state, sublabel, tip = "mdi:robot", "#81C784", "on", "On", f"Turn off {name}"
        else:
            icon, color, chip_state, sublabel, tip = "mdi:robot-off", "#94A3B8", "off", "Off", f"Turn on {name}"
        text = _trim(name, 26) if is_card_variant else _trim_with_suffix(name, f" · {sublabel}")
    elif domain == "humidifier":
        active = raw_state == "on"
        icon = "mdi:air-humidifier" if active else "mdi:air-humidifier-off"
        color = "#4FC3F7" if active else "#94A3B8"
        chip_state = "on" if active else "off"
        tip = f"Turn off {name}" if active else f"Turn on {name}"
        target = attrs.get("humidity") if _is_number(attrs.get("humidity")) else None
        if is_quick_control and _is_number(attrs.get("current_humidity")):
            badge = f"{int(round(attrs['current_humidity']))}%"
        target_txt = f"{int(round(target))}%" if target is not None else None
        text = _trim(name, 26) if is_card_variant else _trim_with_suffix(name, f" {target_txt}" if active and target_txt else "")
        indicator = "toggle"
        sublabel = (f"Target {target_txt}" if target_txt else "On") if active else "Off"
        if active and target is not None and not step_disabled:
            min_h, max_h = _humidity_limits(attrs)
            meter = _meter_if_valid(
                float(target), min_h, max_h, _humidity_step(attrs, custom_step), "%", meter_style_pref or "bar",
            )
            if meter is not None:
                step = True
                step_hint = "Humidity"
                indicator = "level"
                default_tile_size = "tall"
                sublabel = "On"
    elif domain == "water_heater":
        active = raw_state not in ("off", "")
        icon = "mdi:water-boiler" if active else "mdi:water-boiler-off"
        color = "#FFB74D" if active else "#94A3B8"
        chip_state = "on" if active else "off"
        mode_lbl = raw_state.replace("_", " ").title()
        target = attrs.get("temperature") if _is_number(attrs.get("temperature")) else None
        target_txt = _format_temp(target) if target is not None else None
        if is_quick_control and _is_number(attrs.get("current_temperature")):
            badge = _format_temp(attrs["current_temperature"])
        text = _trim(name, 26) if is_card_variant else _trim_with_suffix(name, f" {target_txt}" if active and target_txt else "")
        indicator = "toggle"
        sublabel = (f"{mode_lbl} · {target_txt}" if target_txt else mode_lbl) if active else "Off"
        if active and target is not None and features & 1 and not step_disabled:
            min_t, max_t = _water_heater_limits(attrs, temperature_unit)
            meter = _meter_if_valid(
                float(target), min_t, max_t, _climate_step(attrs, custom_step),
                temperature_unit or "°", meter_style_pref or "ticks",
            )
        if meter is not None:
            step = True
            step_hint = "Temp"
            button_id = "adjust"
            tip = f"Adjust {name} temp"
            indicator = "level"
            default_tile_size = "tall"
            sublabel = mode_lbl
        elif features & 8:
            button_id = "toggle"
            tip = f"Turn off {name}" if active else f"Turn on {name}"
            default_confirm = True
        else:
            button_id = None
    else:  # script
        icon = "mdi:script-text-play-outline"
        color = "#4FC3F7"
        tip = f"Run {name}"
        text = _trim(name, 26)
        chip_state = "off"
        indicator = "action"
        sublabel = "Script"

    if ov.get("tap_service") or ov.get("tap_target"):
        if not is_unavail:
            chip_kind = "control"
            button_id = "tap"
            never_confirm = False
            tip = ov.get("tap_label") or f"Run {name}"
            if domain in ("alarm_control_panel", "lock"):
                default_confirm = True
            if indicator == "none":
                indicator = "action"

    resolved_anim = ov.get("icon_animation") if ov.get("icon_animation") in VALID_ICON_ANIMATIONS else icon_anim
    resolved_tile_size = ov.get("tile_size") if ov.get("tile_size") in VALID_TILE_SIZES else default_tile_size
    resolved_on_color = None
    if is_quick_control:
        inherited_themed = bool(tv_chip_look) and tv_chip_look not in ("glass", "classic")
        if ov.get("on_color"):
            resolved_on_color = ov["on_color"]
        elif bar_on_color and domain != "climate":
            resolved_on_color = bar_on_color
        elif domain == "climate":
            resolved_on_color = color
        elif domain == "light" and not custom_color and attrs.get("rgb_color"):
            resolved_on_color = color
        elif not resolved_look and not inherited_themed and not custom_color:
            resolved_on_color = "#87D1EB"

    if fallback_level >= 2:
        icon = _FALLBACK_BUILTIN_ICON.get(domain, "home")
        variant = "chip"
        indicator = "none"
        shows_sublabel = False
        meter = None
        step = False
        alt = False
        if button_id == "adjust":
            button_id = None
        resolved_look = None
        merged_style = {}
        resolved_anim = None
        badge = None
        resolved_tile_size = None
        resolved_on_color = None
    elif fallback_level == 0:
        state_icon = ov.get("icon_on") if chip_state == "on" else ov.get("icon_off")
        if state_icon:
            icon = state_icon
        elif custom_icon:
            icon = custom_icon
        elif ha_icon:
            icon = ha_icon
    if custom_color:
        color = custom_color

    clean_text = _trim(_clean_text(text) or fallback_name, 40)
    payload: dict = {
        "text": clean_text,
        "icon": icon,
        "color": color,
        "position": position,
        "visibility": "on_demand",
        "kind": chip_kind,
        # Its own budget on the TV (10 Pro, 3 Free), so status chips keep their 12; older TVs ignore it.
        "source": "quick_controls",
    }
    if variant != "chip":
        payload["variant"] = variant
    if resolved_anim and resolved_anim != "none":
        payload["icon_animation"] = resolved_anim
    if badge:
        clean_badge = _trim(_clean_text(badge), 16)
        if clean_badge:
            payload["badge"] = clean_badge
    if is_quick_control and resolved_tile_size and resolved_tile_size != "auto":
        payload["tile_size"] = resolved_tile_size
    if resolved_on_color:
        payload["on_color"] = resolved_on_color
    clean_sub = _clean_text(sublabel) if sublabel else ""
    if shows_sublabel and clean_sub:
        payload["sublabel"] = _trim(clean_sub, 40)
    if indicator and indicator != "none":
        payload["indicator"] = indicator
    if order is not None:
        payload["order"] = order
    if resolved_look:
        payload["look"] = resolved_look
    if merged_style:
        payload["style"] = merged_style
    if chip_state is not None:
        payload["state"] = chip_state
    if is_quick_control and unlit and allow_unlit:
        payload["lit"] = False
    if meter is not None:
        m_out = dict(meter)
        if meter_color_pref:
            m_out["color"] = meter_color_pref
        elif custom_color:
            m_out["color"] = custom_color
        payload["meter"] = m_out
    if chip_kind == "control" and button_id:
        clean_tip = _trim(_clean_text(tip) or clean_text, 40)
        button: dict = {"id": button_id, "label": clean_tip, "keep": True}
        if step:
            button["step"] = True
            if step_hint:
                button["step_hint"] = _trim(_clean_text(step_hint), 24)
        if alt:
            button["alt"] = True
            if alt_hint:
                button["alt_hint"] = _trim(_clean_text(alt_hint), 24)
        confirm_opt = ov.get("confirm")
        needs_confirm = confirm_opt if isinstance(confirm_opt, bool) else default_confirm
        if button_id == "adjust" or never_confirm:
            needs_confirm = False
        if needs_confirm:
            button["confirm"] = True
            if ov.get("confirm_label"):
                button["confirm_label"] = _trim(ov["confirm_label"], 40)
        payload["button"] = button
    return payload


_UNKNOWN_OWNED = object()


class QuickControls:
    """Keeps configured HA entities mirrored as stateful HUD control chips on one TV."""

    def __init__(self, hass, box):
        self.hass = hass
        self.box = box
        self._unsub = None
        self._unsub_ts = None
        self._entities: list[str] = []
        self._by_chip: dict[str, str] = {}
        self._position = DEFAULT_POSITION
        self._layout = DEFAULT_LAYOUT
        self._appearance = DEFAULT_APPEARANCE
        self._dock = DEFAULT_DOCK
        self._look: str | None = None
        self._style: dict = {}
        self._overrides: dict[str, dict] = {}
        self._title: str | None = None
        self._show_clock: bool = False
        self._on_color: str | None = None
        self._dock_color: str | None = None
        self._dock_opacity: int | None = None
        self._transition: str = "auto"
        self._grid_rows: str = "staggered"
        self._auto_close: int | None = None
        self._auto_close_domains: set[str] = set()
        self._store = owned_store_for(hass, box.entry.entry_id)
        self._store_loaded: bool = False
        self._store_load_failed: bool = False
        self._owned_chips: set[str] = set()
        self._owned_pos: dict[str, tuple[str, object]] = {}
        self._owned_idle: object = None
        self._reload_gen: int = 0
        self._limits_pending = False
        self._retained_chips: set[str] = set()
        self._reload_lock = asyncio.Lock()
        self._apply_lock = asyncio.Lock()
        self._panel_generation = 0
        self.panels = panels.Panels(self)
        self._dirty_entities: set[str] = set()
        self._last_tv_chip_look: str | None = None
        self._chip_queues: dict[str, asyncio.Queue[tuple[float, dict]]] = {}
        self._chip_workers: dict[str, asyncio.Task] = {}
        self._presses: dict[str, asyncio.Task] = {}
        self._applied_pos: dict[str, tuple[str, object] | None] = {}
        self._applied_idle: int | None = None
        self._raised_max_visible: int | None = None
        self._settings_dirty: bool = False
        self._warned_no_v3: bool = False
        self._tasks: set[asyncio.Task] = set()
        self._last_payload: dict[str, dict] = {}
        self._locks: dict[str, asyncio.Lock] = {}
        self._warned_rejects: set[tuple[str, str]] = set()
        self._fallback_level: dict[str, int] = {}
        self._step_pending: dict[str, dict] = {}
        self._step_gen: int = 0
        self._last_climate_mode: dict[str, str] = {}
        self._mode_pending: dict[str, dict] = {}
        self._cover_last_closing: dict[str, bool] = {}
        self._light_brightness: dict[str, bool] = {}
        self._push_after: dict[str, float] = {}
        self._held_pushes: dict[str, asyncio.TimerHandle] = {}
        self._hud_opened: tuple[object, int] | None = None
        self._open_camera: str | None = None
        self._open_camera_state: str | None = None
        self._camera_lock = asyncio.Lock()

    async def _ensure_store_loaded(self):
        if self._store_loaded:
            return
        try:
            raw = await self._store.async_load()
        except Exception:
            self._store_load_failed = True
            _LOGGER.warning("Failed to load Quick Controls ownership state; deferring cleanup writes", exc_info=True)
            return
        self._store_loaded = True
        self._store_load_failed = False
        if isinstance(raw, dict):
            chips = raw.get("chips")
            if isinstance(chips, list):
                self._owned_chips = {c for c in chips if isinstance(c, str) and c}
            positions = raw.get("positions")
            if isinstance(positions, dict):
                loaded_pos: dict[str, tuple[str, object]] = {}
                for k, v in positions.items():
                    if not isinstance(k, str):
                        continue
                    if isinstance(v, list) and len(v) == 2 and isinstance(v[0], str):
                        loaded_pos[k] = (v[0], v[1])
                    elif isinstance(v, str):
                        loaded_pos[k] = (v, _UNKNOWN_OWNED)
                self._owned_pos = loaded_pos
            raw_idle = raw.get("idle")
            if raw_idle is True:
                self._owned_idle = _UNKNOWN_OWNED
            elif isinstance(raw_idle, int) and not isinstance(raw_idle, bool) and raw_idle > 0:
                self._owned_idle = raw_idle
            else:
                self._owned_idle = None
            raw_cam = raw.get("open_camera")
            self._open_camera = (
                raw_cam if isinstance(raw_cam, str) and raw_cam.startswith("camera.") else None
            )

    async def _save_owned(self):
        if self._store_load_failed:
            await self._ensure_store_loaded()
            if self._store_load_failed:
                return
        payload = {
            "chips": sorted(self._owned_chips),
            "positions": {
                k: (v[0] if v[1] is _UNKNOWN_OWNED else [v[0], v[1]])
                for k, v in self._owned_pos.items()
            },
            "idle": (True if self._owned_idle is _UNKNOWN_OWNED else self._owned_idle),
        }
        if self._panel_generation:
            payload["panels"] = True
        if self._open_camera:
            payload["open_camera"] = self._open_camera
        try:
            await self._store.async_save(payload)
        except Exception:
            _LOGGER.debug("Failed to persist Quick Controls ownership state", exc_info=True)

    def _ensure_chip_worker(self, cid: str, queue: asyncio.Queue):
        worker = self._chip_workers.get(cid)
        if worker is None or worker.done():
            self._chip_workers[cid] = self.box.entry.async_create_background_task(
                self.hass, self._run_chip_worker(cid, queue), f"Herald quick control actions ({cid})"
            )

    async def _run_chip_worker(self, cid: str, queue: asyncio.Queue):
        try:
            while True:
                try:
                    enqueued_at, event = await asyncio.wait_for(queue.get(), timeout=_CHIP_WORKER_IDLE_SEC)
                except asyncio.TimeoutError:
                    if queue.empty():
                        return
                    continue
                try:
                    # This tile's last press may still run from before a panel change or a reconnect. Keep their order.
                    earlier = self._presses.get(self._by_chip.get(event.get("id")))
                    if earlier is not None and not earlier.done():
                        await asyncio.wait([earlier], timeout=_PRESS_MAX_AGE_SEC)
                    ev_time = event.get("time")
                    stale_queue = (time.monotonic() - enqueued_at) > _PRESS_MAX_AGE_SEC
                    stale_event = isinstance(ev_time, (int, float)) and not isinstance(ev_time, bool) and (time.time() * 1000 - ev_time) > _PRESS_MAX_AGE_SEC * 1000
                    if stale_queue or stale_event:
                        _LOGGER.debug("Dropping expired queued quick control press for %s", event.get("id"))
                        continue
                    await self.async_handle_chip_button(event)
                except Exception:
                    _LOGGER.warning(
                        "Quick control action failed for chip %s",
                        event.get("id"),
                        exc_info=True,
                    )
                finally:
                    queue.task_done()
        except asyncio.CancelledError:
            return
        finally:
            if self._chip_workers.get(cid) is asyncio.current_task():
                self._chip_workers.pop(cid, None)
            if self._chip_queues.get(cid) is queue and queue.empty():
                self._chip_queues.pop(cid, None)

    def _accepts(self, cid):
        if (not isinstance(cid, str) or self.panels.switching or self._limits_pending
                or not allowances.usable(self.box) or cid not in self._by_chip):
            return False
        cap = allowances.resolve(self.box.data).quick_controls
        return self._by_chip[cid] in self._entities[:cap]

    def press_tile(self, entity_id: str, event_time) -> bool:
        """Queue what OK on this tile does now, for a remote key (PLAN-20261224-remote-key-actions)."""
        if entity_id not in self._entities:
            return False
        cid = self._chip_id(entity_id)
        if not self._accepts(cid):
            return False
        button = self._payload(entity_id, self._entities.index(entity_id)).get("button")
        # A tile that asks for a second OK, or whose OK opens arrows on the TV, never runs from one press.
        if (not isinstance(button, dict) or button.get("confirm") is True
                or not isinstance(button.get("id"), str) or button["id"] == "adjust"):
            return False
        event = {"type": "chip.button", "id": cid, "button": button["id"], "time": event_time}
        if self._panel_generation:
            event["generation"] = self._panel_generation
        if not self.panels.current(event):
            return False
        self.enqueue_chip_button(event)
        return True

    def enqueue_chip_button(self, event: dict):
        cid = event.get("id")
        if not self._accepts(cid) or not self.panels.current(event):
            return
        entity_id = self._by_chip[cid]
        queue_key = "__camera__" if entity_id.startswith("camera.") else cid
        queue = self._chip_queues.get(queue_key)
        if queue is None:
            has_cameras = any(e.startswith("camera.") for e in self._entities)
            for stale_cid in [
                k for k, q in list(self._chip_queues.items())
                if ((k not in self._by_chip and not (k == "__camera__" and has_cameras)) and q.empty())
                or (q.empty() and (k not in self._chip_workers or self._chip_workers[k].done()))
            ]:
                worker = self._chip_workers.pop(stale_cid, None)
                if worker is not None and not worker.done():
                    worker.cancel()
                self._chip_queues.pop(stale_cid, None)
            if len(self._chip_queues) >= _MAX_CHIP_WORKERS:
                _LOGGER.warning("Dropping quick control press for %s; too many active chip queues", cid)
                return
            queue = asyncio.Queue(maxsize=_CHIP_QUEUE_MAX)
            self._chip_queues[queue_key] = queue
        self._ensure_chip_worker(queue_key, queue)
        try:
            queue.put_nowait((time.monotonic(), event))
        except asyncio.QueueFull:
            _LOGGER.warning("Dropping quick control press for %s; action queue is full", cid)

    async def _reconcile_camera_ended(self) -> None:
        async with self._camera_lock:
            if self._open_camera is None:
                return
            showing = await self._qc_camera_showing()
            if showing is True:
                return
            prev = self._open_camera
            self._open_camera = None
            self._open_camera_state = None
            await self._save_owned()
            if prev in self._entities:
                await self._push_one(prev)

    def on_card_ended(self, card_id: str | None, reason: str | None = None) -> None:
        """Clear tracked open Quick Controls camera when dismissed on TV or after TV restart."""
        if self._open_camera is None:
            return
        if card_id is None:
            prev = self._open_camera
            self._open_camera = None
            self._open_camera_state = None
            self._spawn(self._save_owned())
            if prev in self._entities:
                self._spawn(self._push_one(prev))
            return
        if card_id == "qc_camera" and reason != "replaced":
            self._spawn(self._reconcile_camera_ended())

    def on_card_shown(self, card_id: str | None) -> None:
        """A Quick Controls camera that waited for a place is on screen now, so its tile leads to it."""
        if card_id == "qc_camera" and self._open_camera_state in ("waiting", "queued"):
            self._open_camera_state = "showing"
            if self._open_camera in self._entities:
                self._spawn(self._push_one(self._open_camera))

    def has_dirty(self) -> bool:
        return bool(
            self._store_load_failed
            or self._dirty_entities
            or self._settings_dirty
            or self._limits_pending
            or (self._owned_chips - set(self._by_chip) - self._retained_chips)
        )

    def async_on_display_changed(self):
        tv_look = (getattr(self.box, "display", None) or {}).get("chip_look")
        if tv_look != self._last_tv_chip_look:
            self._last_tv_chip_look = tv_look
            uses_quick_control = (self._appearance == "quick_control") or any(
                (self._overrides.get(e) or {}).get("variant") == "quick_control" for e in self._entities
            )
            if self._entities and not self._look and uses_quick_control:
                self._spawn(self.async_sync_all())

    async def async_retry_dirty(self):
        if not allowances.usable(self.box):
            return
        if self._store_load_failed or self._limits_pending:
            await self.async_reload()
            return
        async with self._reload_lock:
            if self._store_load_failed:
                return
            await self._prune_orphan_chips()
            if self._settings_dirty:
                await self._sync_bar_settings(force=True)
            for entity_id in list(self._dirty_entities):
                if entity_id in self._entities:
                    await self._push_one(entity_id, force=True)
                else:
                    self._dirty_entities.discard(entity_id)

    def _is_timestamp_entity(self, entity_id: str) -> bool:
        if not entity_id.startswith("sensor."):
            return False
        st = self.hass.states.get(entity_id)
        if st is None or st.state in (None, "", "unavailable", "unknown"):
            return False
        if isinstance(st.attributes, dict) and st.attributes.get("device_class") == "timestamp":
            return True
        raw = _clean_text(str(st.state))
        return "T" in raw and len(raw) >= 19 and raw[:4].isdigit() and _format_relative_timestamp(raw) is not None

    def _spawn(self, coro):
        task = self.hass.async_create_task(coro)
        self._tasks.add(task)
        task.add_done_callback(self._tasks.discard)
        return task

    def _act(self, coro):
        """Run a user's action without waiting for it. Unlike a push, it outlives a panel change or a reconnect."""
        self.box.entry.async_create_background_task(self.hass, coro, "Herald quick control action")

    def _is_pro(self) -> bool:
        return isinstance(self.box.data, dict) and self.box.data.get("pro") is True

    def _pro_preview(self, entity_id: str) -> bool:
        """A Pro tile on Free: it shows its state with a Pro badge, and OK does nothing (PLAN-20261224-quick-controls-more)."""
        if self._is_pro():
            return False
        if entity_id.split(".", 1)[0] in PRO_TILE_DOMAINS:
            return True
        return herald_actions.pro_tap(self._overrides.get(entity_id))

    def _tv_colors(self, value):
        """Colours as this TV takes them: a TV without style_v5 gets #AARRGGBB cut to #RRGGBB."""
        if (self.box.data or {}).get("style_v5") is True:
            return value
        return without_alpha(value)

    def _configured(self, opts=None):
        if opts is None:
            opts = self.box.entry.options or {}
        is_pro = self._is_pro()
        raw = opts.get("quick_controls") or []
        cap = allowances.resolve(self.box.data).quick_controls
        entities = [e for e in dict.fromkeys(raw) if isinstance(e, str) and "." in e][:cap]
        position = opts.get("quick_controls_position") or DEFAULT_POSITION
        layout = opts.get("quick_controls_layout") or DEFAULT_LAYOUT
        if layout not in VALID_LAYOUTS:
            layout = DEFAULT_LAYOUT
        custom_looks = getattr(self.box, "custom_look_ids", frozenset())
        appearance = normalize_appearance(opts.get("quick_controls_appearance")) or DEFAULT_APPEARANCE
        dock = opts.get("quick_controls_dock") or DEFAULT_DOCK
        if dock not in VALID_DOCKS:
            dock = DEFAULT_DOCK
        look = normalize_look_id(opts.get("quick_controls_look"), custom_looks)
        style = normalize_style(opts.get("quick_controls_style"))
        overrides = normalize_overrides(opts.get("quick_controls_overrides"), custom_looks)
        if (self.box.data or {}).get("surface_detail_v1") is not True:
            if look in DETAIL_LOOKS and look not in custom_looks:
                look = None
            for ov in overrides.values():
                if ov.get("look") in DETAIL_LOOKS and ov["look"] not in custom_looks:
                    ov.pop("look")
        if (self.box.data or {}).get("look_motifs_v1") is not True:
            if look in MOTIF_LOOKS and look not in custom_looks:
                look = None
            for ov in overrides.values():
                if ov.get("look") in MOTIF_LOOKS and ov["look"] not in custom_looks:
                    ov.pop("look")
            if layout in NAV_LAYOUTS:
                layout = "grid"
        for flag, keys in (("surface_detail_v1", DETAILS), ("look_motifs_v1", MOTIFS), ("focus_ring_v1", ("focus_ring",)), ("gradient_stops_v1", ("gradient_stops",)),
                           ("typography_v1", CHIP_TYPOGRAPHY)):
            if (self.box.data or {}).get(flag) is True:
                continue
            for key in keys:
                style.pop(key, None)
                for ov in overrides.values():
                    if isinstance(ov, dict) and isinstance(ov.get("style"), dict):
                        ov["style"].pop(key, None)
        raw_title = opts.get("quick_controls_title")
        title = _clean_text(raw_title)[:40] if isinstance(raw_title, str) and _clean_text(raw_title) else None
        show_clock = bool(opts.get("quick_controls_show_clock", False))
        on_color = resolve_on_color(opts.get("quick_controls_on_color"))
        dock_color = _valid_color(opts.get("quick_controls_dock_color"))
        raw_dock_op = opts.get("quick_controls_dock_opacity")
        dock_opacity = None
        if isinstance(raw_dock_op, str) and raw_dock_op.strip().isdigit():
            raw_dock_op = int(raw_dock_op.strip())
        if isinstance(raw_dock_op, (int, float)) and not isinstance(raw_dock_op, bool):
            stepped = max(0, min(100, int(round(raw_dock_op / 5.0)) * 5))
            dock_opacity = stepped
        transition = opts.get("quick_controls_transition") or "auto"
        if transition not in VALID_TRANSITIONS:
            transition = "auto"
        grid_rows = opts.get("quick_controls_grid_rows")
        if grid_rows not in VALID_GRID_ROWS:
            grid_rows = "staggered"
        raw_ac = opts.get("quick_controls_auto_close")
        auto_close = None
        if isinstance(raw_ac, (int, float, str)) and not isinstance(raw_ac, bool):
            try:
                ac_int = int(raw_ac)
                if 0 <= ac_int <= 600:
                    auto_close = ac_int
            except (TypeError, ValueError):
                pass
        raw_ac_doms = opts.get("quick_controls_auto_close_domains") or []
        auto_close_domains = {
            d for d in raw_ac_doms if isinstance(d, str) and d in AUTO_CLOSE_ELIGIBLE_DOMAINS
        }
        if not is_pro:
            if layout in ("grid", *NAV_LAYOUTS):
                layout = "row"
            if appearance == "quick_control":
                appearance = "square"
            if dock == "panel":
                dock = "scrim"
            if look and look in PRO_BUILTIN_LOOKS:
                look = None
            style = {k: v for k, v in style.items() if not is_pro_style_override(k, v)}
            title = None
            show_clock = False
            dock_color = None
            dock_opacity = None
            if transition == "slide":
                transition = "auto"
            auto_close = None
        return (
            entities, position, layout, appearance, dock, look, style, overrides,
            title, show_clock, on_color, dock_color, dock_opacity, transition, grid_rows, auto_close, auto_close_domains,
        )

    def _cancel_pending_steps(self, entity_id: str | None = None):
        keys = [entity_id] if entity_id else list(self._step_pending)
        for key in keys:
            entry = self._step_pending.pop(key, None)
            if entry and entry.get("timer") is not None:
                entry["timer"].cancel()

    def _cancel_pending_mode(self, entity_id: str | None = None):
        for key in [entity_id] if entity_id else list(self._mode_pending):
            entry = self._mode_pending.pop(key, None)
            if entry and entry.get("timer") is not None:
                entry["timer"].cancel()

    def _temperature_unit(self) -> str | None:
        """Home Assistant converts climate attributes to this unit."""
        unit = getattr(getattr(getattr(self.hass, "config", None), "units", None), "temperature_unit", None)
        return str(unit) if unit in ("°F", "°C") else None

    def _chip_id(self, entity_id: str) -> str:
        if not self._panel_generation:
            return chip_id_for(entity_id)
        digest = hashlib.sha256(entity_id.encode()).hexdigest()[:24]
        return f"qp_{self._panel_generation}_{digest}"

    def _configure(self, options=None, generation=0):
        self._panel_generation = generation
        (
            self._entities,
            self._position,
            self._layout,
            self._appearance,
            self._dock,
            self._look,
            self._style,
            self._overrides,
            self._title,
            self._show_clock,
            self._on_color,
            self._dock_color,
            self._dock_opacity,
            self._transition,
            self._grid_rows,
            self._auto_close,
            self._auto_close_domains,
        ) = self._configured(options)
        self._by_chip = {self._chip_id(e): e for e in self._entities}

    def on_hud(self, event: dict):
        """The TV opened or closed its HUD. Tiles that waited while nobody could see them go out now."""
        self._hud_opened = (self.box.event_stream, event.get("seq", 0)) if event.get("open") else None
        if event.get("open"):
            for entity_id in list(self._held_pushes):
                self._push_now(entity_id)

    def hud_closed(self) -> bool:
        """True only when the TV says so. A status read that left the TV before its HUD opened doesn't count."""
        data = self.box.data or {}
        opened = self._hud_opened
        return data.get("hud_open") is False and (
            opened is None or opened[0] != data.get("stream") or data.get("event_seq", 0) >= opened[1]
        )

    @callback
    def _push_changed(self, entity_id: str):
        """Send a changed tile at once. While the HUD is closed, one that keeps changing sends only its newest state."""
        if not self.hud_closed() or self.hass.loop.time() >= self._push_after.get(entity_id, 0):
            self._push_now(entity_id)
            return
        # The tile is built when it is sent. What a tile remembers of the states in between is noted here.
        self._note_state(entity_id, self.hass.states.get(entity_id))
        if entity_id not in self._held_pushes:
            self._held_pushes[entity_id] = self.hass.loop.call_at(
                self._push_after[entity_id], self._push_now, entity_id
            )

    @callback
    def _push_now(self, entity_id: str):
        held = self._held_pushes.pop(entity_id, None)
        if held is not None:
            held.cancel()
        self._push_after[entity_id] = self.hass.loop.time() + _CLOSED_PUSH_SEC
        self._spawn(self._push_one(entity_id))

    def _cancel_held_pushes(self):
        for held in self._held_pushes.values():
            held.cancel()
        self._held_pushes.clear()
        self._push_after.clear()

    def _listen(self):
        if self._entities:
            @callback
            def _on_state_change(event):
                entity_id = event.data.get("entity_id")
                if entity_id in self._entities:
                    old_st = event.data.get("old_state")
                    new_st = event.data.get("new_state")
                    old_val = str(getattr(old_st, "state", "")) if old_st is not None else ""
                    new_val = str(getattr(new_st, "state", "")) if new_st is not None else ""
                    if entity_id.startswith("cover.") and new_val in ("opening", "closing"):
                        self._cover_last_closing[entity_id] = new_val == "closing"
                    if entity_id.startswith("climate."):
                        picked = self._mode_pending.get(entity_id)
                        if picked and (
                            new_st is None
                            or new_val in ("", "unavailable", "unknown")
                            or (picked["sent"] and (new_val != old_val or new_val == picked["mode"]))
                            # Another controller changed the mode while one was being browsed: drop the pick.
                            or (not picked["sent"] and new_val != old_val and new_val not in picked["expected"])
                        ):
                            self._cancel_pending_mode(entity_id)
                        elif picked and not picked["sent"] and new_val != old_val:
                            # A mode sent from this panel arrived. The thermostat doesn't go back to the one it
                            # left unless another controller sends it there, as in Heat, Cool sent, Off browsed,
                            # Cool arrives, then Heat restored elsewhere.
                            picked["expected"].discard(old_val)
                    if entity_id.startswith("climate.") and (
                        new_st is None or new_val in ("", "off", "unavailable", "unknown")
                    ):
                        self._cancel_pending_steps(entity_id)
                    elif entity_id.startswith("light.") and (
                        new_st is None
                        or new_val in ("", "unavailable", "unknown")
                        or (new_val == "off" and old_val not in ("", "off"))
                    ):
                        self._cancel_pending_steps(entity_id)
                    pending = self._step_pending.get(entity_id)
                    if pending and pending.get("timer") is None and (time.monotonic() - pending["last_sent"]) > 0.5:
                        self._step_pending.pop(entity_id, None)
                    self._push_changed(entity_id)

            self._unsub = async_track_state_change_event(self.hass, self._entities, _on_state_change)
            if any(e.startswith("sensor.") for e in self._entities):
                @callback
                def _on_ts_tick(_now):
                    for eid in list(self._entities):
                        if self._is_timestamp_entity(eid):
                            self._spawn(self._push_one(eid))

                self._unsub_ts = async_track_time_interval(self.hass, _on_ts_tick, timedelta(seconds=60))
        if self._is_live():
            self.box.tile_media.watch(self._entities, self._overrides)

    def _is_live(self) -> bool:
        """Whether this runs the TV's panel. A panel that is only being prepared has its own QuickControls."""
        return self.box.tile_media is not None and self.box.quick_controls is self

    async def async_start(self):
        await self._ensure_store_loaded()
        self._last_tv_chip_look = (getattr(self.box, "display", None) or {}).get("chip_look")
        await self.panels.start()
        await self.async_reload()

    async def async_wait_idle(self):
        """Return once no panel reload is running."""
        async with self._reload_lock:
            return

    async def async_reload(self):
        self._reload_gen += 1
        if self.panels.managed:
            async with self._apply_lock, self._reload_lock:
                await self.panels.reload()
            return
        async with self._reload_lock:
            if self.panels.managed:
                return
            self.panels.update_default()
            await self._reload_locked()

    def suspend_limits(self):
        """Suspend actions until a valid snapshot returns. Keep the saved panel."""
        self._limits_pending = True
        self._cancel_pending_steps()
        self._cancel_pending_mode()

    async def _reload_locked(self):
        if getattr(self.box, "last_update_success", True) is False:
            self.suspend_limits()
            return
        try:
            limits = await allowances.checked(self.box)
        except allowances.RefreshRequired:
            self.suspend_limits()
            return
        await self._ensure_store_loaded()
        if not allowances.usable(self.box) or limits != allowances.resolve(self.box.data):
            self._limits_pending = True
            return
        self._limits_pending = False
        if self._store_load_failed:
            # Defer all ownership-changing TV writes until the ownership store loads cleanly.
            self._settings_dirty = True
            return
        self.async_stop_listeners()
        old_by_chip = dict(self._by_chip)
        old_ids = set(old_by_chip)
        self._configure()
        if self._open_camera and self._open_camera not in self._entities:
            self._open_camera = None
            self._open_camera_state = None
            await self._save_owned()
        # An updated receiver hides excess rows itself. Keep their ownership for
        # recovery and prune only rows the user actually removed from the panel.
        saved = (self.box.entry.options or {}).get("quick_controls") or []
        self._retained_chips = ({chip_id_for(e) for e in saved if isinstance(e, str) and "." in e}
                                - set(self._by_chip) if limits.advertised else set())
        removed = old_ids - set(self._by_chip) - self._retained_chips
        has_cameras = any(e.startswith("camera.") for e in self._entities)
        for stale_cid in list(self._chip_workers):
            if stale_cid not in self._by_chip and not (stale_cid == "__camera__" and has_cameras):
                w = self._chip_workers.pop(stale_cid, None)
                if w is not None and not w.done():
                    w.cancel()
                self._chip_queues.pop(stale_cid, None)
        self._listen()
        owned_changed = False
        attempted_deletes: set[str] = set()
        for cid in removed:
            old_ent = old_by_chip.get(cid)
            old_lock = self._locks.get(old_ent) if old_ent else None
            if old_lock is not None:
                async with old_lock:
                    if cid in self._owned_chips:
                        attempted_deletes.add(cid)
                        if await self._delete_one(cid):
                            self._owned_chips.discard(cid)
                            owned_changed = True
            elif cid in self._owned_chips:
                attempted_deletes.add(cid)
                if await self._delete_one(cid):
                    self._owned_chips.discard(cid)
                    owned_changed = True
        if owned_changed:
            await self._save_owned()
        await self._prune_orphan_chips(skip=attempted_deletes)
        active = set(self._entities)
        self._last_payload = {e: p for e, p in self._last_payload.items() if e in active}
        self._dirty_entities &= active
        self._locks = {e: lk for e, lk in self._locks.items() if e in active}
        self._warned_rejects.clear()
        self._fallback_level.clear()
        for key in list(self._step_pending):
            if key not in active:
                self._cancel_pending_steps(key)
        await self._sync_bar_settings()
        await self.async_sync_all()

    async def _prune_orphan_chips(self, *, skip: set[str] | None = None):
        if self._panel_generation:
            return
        if self._store_load_failed or (self.box.data or {}).get("style_v3") is not True:
            return
        orphans = self._owned_chips - set(self._by_chip) - self._retained_chips - (skip or set())
        if not orphans:
            return
        changed = False
        for cid in list(orphans):
            if await self._delete_one(cid):
                self._owned_chips.discard(cid)
                changed = True
        if changed:
            await self._save_owned()

    async def _sync_bar_settings(self, *, force: bool = False):
        if self._panel_generation:
            # This generation's dock lives in the receiver's atomic panel snapshot.
            self._settings_dirty = False
            return
        if self._store_load_failed or self._limits_pending or not allowances.usable(self.box):
            self._settings_dirty = True
            return
        if (self.box.data or {}).get("style_v3") is not True:
            if self._entities and not self._warned_no_v3:
                self._warned_no_v3 = True
                _LOGGER.warning(
                    "Update Herald on %s to use Quick Controls (requires style_v3).",
                    self.box.entry.title,
                )
            return
        self._warned_no_v3 = False
        disp = getattr(self.box, "display", None) or {}
        display_patch: dict = {}
        active = bool(self._entities)
        desired_map: dict[str, tuple[str, object] | None] = {
            "chip_layouts": (self._position, self._layout) if (active and self._layout in ("row", "column", "grid", *NAV_LAYOUTS)) else None,
            "chip_docks": (self._position, self._dock) if (active and self._dock in ("scrim", "panel")) else None,
            "chip_dock_titles": (self._position, self._title) if (active and self._title) else None,
            "chip_dock_clocks": (self._position, True) if (active and self._show_clock) else None,
            "chip_dock_colors": (self._position, self._tv_colors({"color": self._dock_color})["color"]) if (active and self._dock_color) else None,
            "chip_dock_opacities": (self._position, self._dock_opacity) if (active and self._dock_opacity is not None) else None,
            "chip_dock_transitions": (self._position, self._transition) if (active and self._transition in ("slide", "fade", "none")) else None,
        }
        # An older TV app refuses a display setting it doesn't know.
        if (self.box.data or {}).get("chip_grid_rows_v1") is True:
            desired_map["chip_grid_rows"] = (self._position, "even") if (active and self._grid_rows == "even") else None
        needs_live_check = False
        downgrade_replaces: set[str] = set()
        for key, desired in desired_map.items():
            prev = self._applied_pos.get(key)
            owned_entry = self._owned_pos.get(key)
            old_pos = prev[0] if prev is not None else (owned_entry[0] if owned_entry is not None else None)
            expected_val = prev[1] if prev is not None else (owned_entry[1] if owned_entry is not None else _UNKNOWN_OWNED)
            if old_pos is not None and expected_val is not _UNKNOWN_OWNED and (desired is None or desired[0] != old_pos):
                needs_live_check = True
            elif (
                not self._is_pro()
                and old_pos is not None
                and desired is not None
                and desired[0] == old_pos
                and expected_val is not _UNKNOWN_OWNED
                and expected_val != desired[1]
                and expected_val in ("grid", "panel", *NAV_LAYOUTS)
            ):
                needs_live_check = True
                downgrade_replaces.add(key)
        if not needs_live_check and (not active or self._auto_close is None):
            expected_idle = self._applied_idle if self._applied_idle not in (None, 0) else self._owned_idle
            if expected_idle not in (None, 0) and expected_idle is not _UNKNOWN_OWNED:
                needs_live_check = True
        if needs_live_check:
            try:
                live_settings = await self.box.request("GET", "settings")
                if isinstance(live_settings, dict) and isinstance(live_settings.get("display"), dict):
                    disp = live_settings["display"]
                    setter = getattr(self.box, "set_live_display", None)
                    if callable(setter):
                        setter(disp)
            except ApiError as exc:
                self._settings_dirty = True
                _LOGGER.debug("Deferring Quick Controls clear; could not fetch live TV settings: %s", exc.error)
                return

        released_keys: set[str] = set()
        for key, desired in desired_map.items():
            prev = self._applied_pos.get(key)
            owned_entry = self._owned_pos.get(key)
            owned_pos = owned_entry[0] if owned_entry is not None else None
            owned_val = owned_entry[1] if owned_entry is not None else _UNKNOWN_OWNED
            tv_map = disp.get(key) if isinstance(disp.get(key), dict) else {}
            mp: dict[str, object] = {}
            old_pos = prev[0] if prev is not None else owned_pos
            expected_val = prev[1] if prev is not None else owned_val
            if old_pos is not None and (desired is None or desired[0] != old_pos):
                # Require an exact recorded value before clearing; legacy records without one never clobber TV state.
                if old_pos in tv_map and expected_val is not _UNKNOWN_OWNED and tv_map.get(old_pos) == expected_val:
                    mp[old_pos] = None
            if desired is not None:
                pos, val = desired
                if (
                    key in downgrade_replaces
                    and pos in tv_map
                    and tv_map.get(pos) != expected_val
                    and tv_map.get(pos) != val
                ):
                    # User manually changed this position on the TV since HA wrote the Pro value;
                    # preserve their edit rather than overwriting on a Free downgrade.
                    released_keys.add(key)
                elif force or self._settings_dirty or desired != prev or tv_map.get(pos) != val or owned_entry != desired:
                    mp[pos] = val
            if mp:
                display_patch[key] = mp

        tv_idle = disp.get("hud_idle_timeout")
        if active and self._auto_close is not None:
            if force or self._settings_dirty or self._auto_close != self._applied_idle or tv_idle != self._auto_close:
                display_patch["hud_idle_timeout"] = self._auto_close
        elif (not active or self._auto_close is None) and (self._applied_idle not in (None, 0) or self._owned_idle is not None):
            expected_idle = self._applied_idle if self._applied_idle not in (None, 0) else self._owned_idle
            if tv_idle not in (None, 0) and expected_idle is not _UNKNOWN_OWNED and tv_idle == expected_idle:
                display_patch["hud_idle_timeout"] = 0

        if not active:
            self._raised_max_visible = None
        else:
            desired_max = min(10, len(self._entities))
            current_max = disp.get("chip_max_visible")
            if (
                isinstance(current_max, int)
                and not isinstance(current_max, bool)
                and desired_max > current_max
                and desired_max > (self._raised_max_visible or 0)
            ):
                display_patch["chip_max_visible"] = desired_max

        if not display_patch:
            self._settings_dirty = False
            owned_changed = False
            for key, desired in desired_map.items():
                if desired is None or key in released_keys:
                    self._applied_pos.pop(key, None)
                    if key in self._owned_pos:
                        self._owned_pos.pop(key, None)
                        owned_changed = True
            if (not active or self._auto_close is None):
                self._applied_idle = None
                if self._owned_idle is not None:
                    self._owned_idle = None
                    owned_changed = True
            if owned_changed:
                await self._save_owned()
            return
        try:
            if not allowances.usable(self.box):
                self._settings_dirty = True
                return
            reply = await self.box.request("PUT", "settings", {"display": display_patch})
            self._settings_dirty = False
            if isinstance(reply, dict) and isinstance(reply.get("display"), dict):
                setter = getattr(self.box, "set_live_display", None)
                if callable(setter):
                    setter(reply["display"])
            owned_changed = False
            for key, desired in desired_map.items():
                if key in released_keys:
                    self._applied_pos.pop(key, None)
                    if key in self._owned_pos:
                        self._owned_pos.pop(key, None)
                        owned_changed = True
                elif key in display_patch:
                    self._applied_pos[key] = desired
                    if desired is not None:
                        if self._owned_pos.get(key) != desired:
                            self._owned_pos[key] = desired
                            owned_changed = True
                    elif key in self._owned_pos:
                        self._owned_pos.pop(key, None)
                        owned_changed = True
                elif desired is None:
                    self._applied_pos.pop(key, None)
                    if key in self._owned_pos:
                        self._owned_pos.pop(key, None)
                        owned_changed = True
            if "hud_idle_timeout" in display_patch:
                self._applied_idle = display_patch["hud_idle_timeout"]
                new_owned_idle = self._auto_close if (active and self._auto_close is not None and self._auto_close > 0) else None
                if new_owned_idle != self._owned_idle:
                    self._owned_idle = new_owned_idle
                    owned_changed = True
            elif not active or self._auto_close is None:
                self._applied_idle = None
                if self._owned_idle is not None:
                    self._owned_idle = None
                    owned_changed = True
            if "chip_max_visible" in display_patch:
                self._raised_max_visible = display_patch["chip_max_visible"]
            if owned_changed:
                await self._save_owned()
        except ApiError as exc:
            self._settings_dirty = True
            _LOGGER.debug("Quick control bar settings sync skipped: %s", exc.error)

    async def async_sync_all(self, *, force: bool = False):
        if not self._entities:
            return
        if (self.box.data or {}).get("style_v3") is not True:
            if not self._warned_no_v3:
                self._warned_no_v3 = True
                _LOGGER.warning(
                    "Update Herald on %s to use Quick Controls (requires style_v3).",
                    self.box.entry.title,
                )
            return
        if force or self._settings_dirty:
            await self._sync_bar_settings(force=force)
        if force:
            await self._prune_orphan_chips()
        if self._open_camera and (await self._qc_camera_showing()) is False:
            self._open_camera = None
            self._open_camera_state = None
            await self._save_owned()
        for entity_id in self._entities:
            await self._push_one(entity_id, force=force)

    def _note_state(self, entity_id: str, st_obj):
        """Remember the last HVAC mode and whether a light reports brightness, for when it is off."""
        if (
            entity_id.startswith("climate.")
            and st_obj is not None
            and st_obj.state not in (None, "", "off", "unknown", "unavailable")
        ):
            self._last_climate_mode[entity_id] = str(st_obj.state)
        if entity_id.startswith("light.") and st_obj is not None and st_obj.state == "on":
            self._light_brightness[entity_id] = _is_number(st_obj.attributes.get("brightness"))

    def _payload(self, entity_id: str, idx: int, level: int = 0):
        st_obj = self.hass.states.get(entity_id)
        self._note_state(entity_id, st_obj)
        tv_chip_look = (getattr(self.box, "display", None) or {}).get("chip_look")
        payload = build_chip_payload(
            entity_id,
            st_obj,
            self._position,
            self._overrides.get(entity_id),
            appearance=self._appearance,
            bar_look=self._look,
            bar_style=self._style,
            bar_on_color=self._on_color,
            tv_chip_look=tv_chip_look if isinstance(tv_chip_look, str) else None,
            order=idx,
            fallback_level=level,
            camera_open=(self._open_camera == entity_id),
            camera_state=self._open_camera_state if self._open_camera == entity_id else None,
            allow_step=self._is_pro(),
            allow_alt=self._is_pro() and (self.box.data or {}).get("chip_alt_v1") is True,
            temperature_unit=self._temperature_unit(),
            pending_mode=(self._mode_pending.get(entity_id) or {}).get("mode"),
            cover_last_closing=self._cover_last_closing.get(entity_id, False),
            light_reports_brightness=self._light_brightness.get(entity_id),
            allow_unlit=(self.box.data or {}).get("chip_lit_v1") is True,
        )
        if not self._is_pro():
            if payload.get("variant") == "quick_control":
                payload["variant"] = "square"
                payload.pop("lit", None)
            if payload.get("look") and payload["look"] in PRO_BUILTIN_LOOKS:
                payload.pop("look", None)
            if isinstance(payload.get("style"), dict):
                cleaned_style = {
                    k: v
                    for k, v in payload["style"].items()
                    if not is_pro_style_override(k, v)
                }
                if cleaned_style:
                    payload["style"] = cleaned_style
                else:
                    payload.pop("style", None)
            if isinstance(payload.get("button"), dict):
                btn = dict(payload["button"])
                btn.pop("step", None)
                btn.pop("step_hint", None)
                btn.pop("alt", None)
                btn.pop("alt_hint", None)
                if btn.get("id") == "adjust":
                    btn["id"] = "toggle"
                payload["button"] = btn
        if self._pro_preview(entity_id):
            payload.pop("button", None)
            payload.pop("meter", None)
            payload.pop("indicator", None)
            payload["kind"] = "status"
            payload["badge"] = "Pro"
        payload = self._tv_colors(payload)
        if level == 0:
            self._add_media(entity_id, payload, st_obj)
        if self._panel_generation and (st_obj is None or st_obj.state == "unavailable"):
            payload.pop("button", None)
            payload["kind"] = "status"
            payload["sublabel"] = "Unavailable"
        return payload

    def _add_media(self, entity_id: str, payload: dict, state) -> None:
        """Add the tile's picture and graph (Pro). On Free the tile stays as it is, with a Pro badge."""
        override = self._overrides.get(entity_id) or {}
        data = self.box.data or {}
        wanted = [key for key, flag in (("picture", tile_media.PICTURE_FLAG), ("graph", tile_media.GRAPH_FLAG))
                  if override.get(key) and data.get(flag) is True and (key != "graph" or entity_id.startswith("sensor."))]
        if not wanted:
            return
        if not self._is_pro():
            payload["badge"] = "Pro"
            return
        media = self.box.tile_media.fields(entity_id, override) if self.box.tile_media else {}
        if state is None or state.state == "unavailable":
            media.pop("graph", None)
        if not media:
            return
        payload.update(media)
        if "graph" in media:
            payload.pop("meter", None)
        # The low control tile has no room for either. A size chosen for this tile stays.
        if (payload.get("variant") == "quick_control" and payload.get("tile_size") in (None, "compact")
                and override.get("tile_size") in (None, "auto")
                and ("graph" in media or media["picture"]["fit"] == "background")):
            payload["tile_size"] = "medium"

    @callback
    def media_ready(self, entity_id: str):
        """A tile's picture or graph changed. It never waits: the next picture reuses the key the TV shows until then."""
        if entity_id in self._entities:
            self._push_now(entity_id)

    async def async_push(self, entity_id: str):
        """Send a tile if it changed, and return when the TV has it."""
        await self._push_one(entity_id)

    async def _push_one(self, entity_id: str, *, force: bool = False):
        if self._store_load_failed or self._limits_pending or not allowances.usable(self.box):
            self._dirty_entities.add(entity_id)
            return
        if (self.box.data or {}).get("style_v3") is not True:
            return
        lock = self._locks.setdefault(entity_id, asyncio.Lock())
        async with lock:
            if entity_id not in self._entities:
                return
            gen = self._reload_gen
            idx = self._entities.index(entity_id)
            cid = self._chip_id(entity_id)
            level = self._fallback_level.get(entity_id, 0)
            prev_attempted: dict | None = None
            while True:
                if entity_id not in self._entities or self._reload_gen != gen:
                    return
                try:
                    payload = self._payload(entity_id, idx, level)
                except Exception:
                    self._dirty_entities.add(entity_id)
                    _LOGGER.warning("Quick control failed to build payload for %s", entity_id, exc_info=True)
                    return
                if prev_attempted is not None and payload == prev_attempted:
                    if level < 2:
                        level += 1
                        continue
                    self._dirty_entities.add(entity_id)
                    return
                if not force and self._last_payload.get(entity_id) == payload:
                    return
                prev_attempted = payload
                try:
                    if not self._accepts(cid):
                        self._dirty_entities.add(entity_id)
                        return
                    if allowances.shared_chip_budget(self.box.data):
                        rows = (await self.box.request("GET", "chips"))["chips"]
                        try:
                            allowances.check_chip(rows, {**payload, "id": cid},
                                                  allowances.resolve(self.box.data), shared=True)
                        except ValueError:
                            self._dirty_entities.add(entity_id)
                            return
                        if not self._accepts(cid) or gen != self._reload_gen:
                            return
                    await self.box.request("PUT", f"chips/{cid}", payload)
                    if gen != self._reload_gen and (cid.startswith("qp_") or self._panel_generation):
                        return
                    if cid in self._retained_chips:
                        self._owned_chips.add(cid)
                        await self._save_owned()
                        return
                    if entity_id not in self._entities:
                        # Entity was removed while this PUT was in flight; clean up immediately instead of resurrecting it.
                        if not await self._delete_one(cid):
                            self._owned_chips.add(cid)
                            await self._save_owned()
                        elif cid in self._owned_chips:
                            self._owned_chips.discard(cid)
                            await self._save_owned()
                        return
                    if self._reload_gen != gen:
                        # Re-added under a newer reload generation; mark owned but let the newer sync push fresh payload.
                        if cid not in self._owned_chips:
                            self._owned_chips.add(cid)
                            await self._save_owned()
                        return
                    self._last_payload[entity_id] = payload
                    self._dirty_entities.discard(entity_id)
                    if cid not in self._owned_chips:
                        self._owned_chips.add(cid)
                        await self._save_owned()
                    if level > 0:
                        self._fallback_level[entity_id] = level
                    return
                except ApiError as exc:
                    if exc.status == 402 and "allowances_v1" in (self.box.data or {}):
                        # The TV is authoritative. Never simplify and resend a rejected edit.
                        self._dirty_entities.discard(entity_id)
                        self._spawn(self.box.async_refresh_allowances())
                        return
                    if exc.status in (409, 429) or "too many" in exc.error.lower():
                        self._dirty_entities.add(entity_id)
                        _LOGGER.warning(
                            "Quick control chip limit reached while syncing %s (%s); the TV has no room for more chips",
                            entity_id,
                            exc.error,
                        )
                        return
                    if exc.status == 400:
                        warn_key = (entity_id, f"{level}:{exc.error}")
                        if warn_key not in self._warned_rejects:
                            self._warned_rejects.add(warn_key)
                            if level < 2:
                                _LOGGER.warning(
                                    "Quick control chip rejected by TV for %s (%s); retrying with fallback level %d",
                                    entity_id,
                                    exc.error,
                                    level + 1,
                                )
                            else:
                                _LOGGER.warning(
                                    "Quick control fallback also rejected for %s: %s",
                                    entity_id,
                                    exc.error,
                                )
                        if level < 2:
                            level += 1
                            continue
                        self._dirty_entities.add(entity_id)
                        return
                    self._dirty_entities.add(entity_id)
                    _LOGGER.debug("Quick control sync skipped for %s: %s", entity_id, exc.error)
                    return

    async def _delete_one(self, cid: str) -> bool:
        if self._limits_pending or not allowances.usable(self.box):
            return False
        try:
            await self.box.request("DELETE", f"chips/{cid}")
            return True
        except ApiError as exc:
            return exc.status == 404

    async def _dispatch_coalesced_step(self, entity_id: str, target, service_domain: str, service: str, data: dict):
        """Send first step immediately; coalesce rapid held-key steps within _STEP_COALESCE_SEC."""
        now = time.monotonic()
        pending = self._step_pending.get(entity_id)
        if pending and (now - pending["last_sent"]) < _STEP_COALESCE_SEC:
            pending["target"] = target
            pending["expires"] = now + _STEP_PENDING_TTL_SEC
            pending["call"] = (service_domain, service, data)
            if pending.get("timer") is None:
                delay = max(0.05, _STEP_COALESCE_SEC - (now - pending["last_sent"]))
                loop = asyncio.get_running_loop()

                def _flush():
                    entry = self._step_pending.get(entity_id)
                    if not entry or self.panels.switching:
                        return
                    entry["timer"] = None
                    entry["last_sent"] = time.monotonic()
                    call = entry.get("call")
                    if call:
                        entry["call"] = None
                        if call[0] == "climate" and call[1] == "set_temperature":
                            st_now = self.hass.states.get(entity_id)
                            if st_now is None or str(getattr(st_now, "state", "")) in ("", "off", "unavailable", "unknown"):
                                self._step_pending.pop(entity_id, None)
                                return
                        self._spawn(self.hass.services.async_call(call[0], call[1], call[2], blocking=False))

                pending["timer"] = loop.call_later(delay, _flush)
            return

        if pending and pending.get("timer") is not None:
            pending["timer"].cancel()
        self._step_pending[entity_id] = {
            "target": target,
            "last_sent": now,
            "expires": now + _STEP_PENDING_TTL_SEC,
            "timer": None,
            "call": None,
        }
        await self.hass.services.async_call(service_domain, service, data, blocking=False)

    async def _dispatch_coalesced_light_step(self, entity_id: str, signed_delta: int):
        """Send first brightness step immediately; coalesce same-direction rapid repeats cleanly.

        Reversals flush any queued opposite-direction delta first so rapid up/down presses at
        the 0%/100% clamp do not cancel each other out. Pending steps started while the light
        was on are invalidated if the light is switched off externally before flush.
        """
        now = time.monotonic()
        st = self.hass.states.get(entity_id)
        is_currently_on = st is not None and str(getattr(st, "state", "")) == "on"
        pending = self._step_pending.get(entity_id)

        def _schedule_flush(entry: dict, delay_sec: float):
            flush_gen = entry["gen"]
            loop = asyncio.get_running_loop()

            def _flush():
                cur = self._step_pending.get(entity_id)
                if not cur or cur.get("gen") != flush_gen or self.panels.switching:
                    return
                cur["timer"] = None
                cur["last_sent"] = time.monotonic()
                delta = int(cur.get("delta", 0))
                cur["delta"] = 0
                if delta == 0:
                    return
                if cur.get("started_on"):
                    st_now = self.hass.states.get(entity_id)
                    if st_now is None or str(getattr(st_now, "state", "")) in ("", "off", "unavailable", "unknown"):
                        self._step_pending.pop(entity_id, None)
                        return
                self._spawn(
                    self.hass.services.async_call(
                        "light",
                        "turn_on",
                        {"entity_id": entity_id, "brightness_step_pct": delta},
                        blocking=False,
                    )
                )

            entry["timer"] = loop.call_later(delay_sec, _flush)

        if pending and (now - pending["last_sent"]) < _STEP_COALESCE_SEC:
            queued_delta = int(pending.get("delta", 0))
            if queued_delta != 0 and (queued_delta > 0) != (signed_delta > 0):
                # Flush prior same-direction burst before queueing the reversal so boundary clamps stay accurate.
                if pending.get("timer") is not None:
                    pending["timer"].cancel()
                    pending["timer"] = None
                self._step_gen += 1
                pending["gen"] = self._step_gen
                pending["delta"] = signed_delta
                pending["last_sent"] = now
                pending["expires"] = now + _STEP_PENDING_TTL_SEC
                pending["started_on"] = is_currently_on
                await self.hass.services.async_call(
                    "light",
                    "turn_on",
                    {"entity_id": entity_id, "brightness_step_pct": queued_delta},
                    blocking=False,
                )
                _schedule_flush(pending, _STEP_COALESCE_SEC)
                return

            pending["delta"] = max(-100, min(100, queued_delta + signed_delta))
            pending["expires"] = now + _STEP_PENDING_TTL_SEC
            if pending.get("timer") is None:
                delay = max(0.05, _STEP_COALESCE_SEC - (now - pending["last_sent"]))
                _schedule_flush(pending, delay)
            return

        if pending and pending.get("timer") is not None:
            pending["timer"].cancel()
        self._step_gen += 1
        self._step_pending[entity_id] = {
            "gen": self._step_gen,
            "target": None,
            "delta": 0,
            "started_on": is_currently_on,
            "last_sent": now,
            "expires": now + _STEP_PENDING_TTL_SEC,
            "timer": None,
            "call": None,
        }
        await self.hass.services.async_call(
            "light",
            "turn_on",
            {"entity_id": entity_id, "brightness_step_pct": signed_delta},
            blocking=False,
        )

    def _pending_target(self, entity_id: str):
        pending = self._step_pending.get(entity_id)
        if not pending:
            return None
        if time.monotonic() >= pending["expires"]:
            self._cancel_pending_steps(entity_id)
            return None
        return pending["target"]

    async def _call_service(self, domain: str, service: str, data: dict, *, quiet: bool = False) -> bool:
        try:
            await self.hass.services.async_call(domain, service, data, blocking=True, context=Context())
            return True
        except Exception as exc:
            _LOGGER.log(
                logging.DEBUG if quiet else logging.WARNING,
                "Quick control action %s.%s failed: %s", domain, service, exc,
            )
            return False

    async def _media_play_pause(self, entity_id: str, raw_state: str, features: int) -> bool:
        data = {"entity_id": entity_id}
        # Home Assistant only offers media_play_pause to players with both Play and Pause.
        partial = features & (1 | 16384) not in (0, 1 | 16384)
        if await self._call_service("media_player", "media_play_pause", data, quiet=partial):
            return True
        if not partial:
            return False
        service = "media_pause" if raw_state in ("playing", "buffering") else "media_play"
        return await self._call_service("media_player", service, data)

    async def _run_tap(self, cid: str, domain: str, svc_dom: str, svc_name: str, data: dict):
        if await self._call_service(svc_dom, svc_name, data):
            await self._maybe_auto_close(domain, cid)

    async def _call_service_response(self, domain: str, service: str, data: dict) -> tuple[bool, dict | None]:
        try:
            resp = await self.hass.services.async_call(
                domain,
                service,
                data,
                blocking=True,
                context=Context(),
                return_response=True,
            )
            return True, resp if isinstance(resp, dict) else None
        except Exception as exc:
            _LOGGER.warning("Quick control action %s.%s failed: %s", domain, service, exc)
            return False, None

    async def _maybe_auto_close(self, domain: str, cid: str):
        # A slow press can end after its panel left the TV: the HUD on screen is not its own then.
        if domain in self._auto_close_domains and cid in self._by_chip:
            try:
                await self.box.request("PUT", "hud", {"open": False})
            except ApiError:
                pass

    async def _show_camera(self, data: dict) -> tuple[bool, object]:
        ok, resp = await self._call_service_response("herald", "show_monitor", data)
        reply = resp.get(self.box.device_id) if isinstance(resp, dict) else None
        return ok and not (isinstance(reply, dict) and reply.get("ok") is False), reply

    def _camera_look(self, override: dict) -> str:
        look = override.get("camera_look")
        if not look or look in PRO_BUILTIN_LOOKS and not self._is_pro():
            return "viewport"
        return look

    async def _qc_camera_showing(self) -> bool | None:
        """Return True if qc_camera is active on TV, False if absent/ended, None on transient error."""
        try:
            info = await self.box.request("GET", "cards/qc_camera")
        except ApiError as err:
            if err.status == 404:
                return False
            return None
        if not isinstance(info, dict):
            return None
        state = info.get("state")
        if state not in ("showing", "waiting", "queued"):
            return False
        # A camera that waited may have its place by now.
        self._open_camera_state = state
        return True

    async def async_handle_chip_button(self, event: dict) -> bool:
        if not self.panels.current(event):
            return False
        if not self._panel_generation and not self.panels.capable:
            return await self._handle_button(event)
        async with self._apply_lock:
            if (not self.panels.current(event)
                    or self._panel_generation and not await self.panels.permitted(event)):
                return False
            # The press starts here and reads its tile before its first wait, so a panel change can't redirect it.
            # Its action runs in a task of its own, outside the lock: other tiles and panel changes don't wait for
            # it, and a panel change, which cancels this worker, can't cut it short.
            press = self.box.entry.async_create_background_task(
                self.hass, self._handle_button(event), f"Herald quick control press ({event.get('id')})"
            )
            self._presses[self._by_chip.get(event.get("id"))] = press
        return await asyncio.shield(press)

    async def _handle_button(self, event: dict) -> bool:
        cid = event.get("id")
        button = event.get("button")
        if button not in ("toggle", "lock", "unlock", "show", "arm_home", "arm_away", "tap",
                          "open", "close", "stop", "step_up", "step_down", "alt_up", "alt_down") or not self._accepts(cid):
            return False
        entity_id = self._by_chip[cid]
        domain = entity_id.split(".", 1)[0]
        ov = self._overrides.get(entity_id) or {}
        has_custom_tap = bool(ov.get("tap_service") or ov.get("tap_target"))
        if domain in READONLY_DOMAINS and not (button == "tap" and has_custom_tap):
            return False
        if self._pro_preview(entity_id):
            return False
        state_obj = self.hass.states.get(entity_id)
        raw_state = _clean_text(str(state_obj.state)) if (state_obj is not None and state_obj.state is not None) else ""
        attrs = state_obj.attributes if (state_obj is not None and isinstance(state_obj.attributes, dict)) else {}

        assumed_unknown = (
            state_obj is not None
            and raw_state in ("unknown", "")
            and attrs.get("assumed_state") is True
            and domain in ("light", "switch", "input_boolean", "fan", "cover")
        )
        if state_obj is None or raw_state == "unavailable" or (
            raw_state in ("unknown", "") and domain not in STATELESS_ACTION_DOMAINS and not assumed_unknown and not has_custom_tap
        ):
            return False

        if button in ("step_up", "step_down"):
            if not self._is_pro():
                return False
            return await self._handle_step(entity_id, domain, raw_state, attrs, button == "step_up")

        if button in ("alt_up", "alt_down"):
            if not self._is_pro():
                return False
            return await self._handle_alt(entity_id, domain, raw_state, attrs, button == "alt_up")

        if button == "tap" and has_custom_tap:
            tap_svc = ov.get("tap_service")
            tap_tgt = ov.get("tap_target")
            ok = False
            if tap_svc:
                svc_dom, svc_name = tap_svc.split(".", 1)
                svc_data = dict(ov.get("tap_data") or {})
                if tap_tgt and "entity_id" not in svc_data:
                    svc_data["entity_id"] = tap_tgt
                if svc_dom == DOMAIN:
                    # A Herald action may restyle or hide this panel: never wait for it inside the apply lock.
                    self._act(self._run_tap(cid, domain, svc_dom, svc_name, svc_data))
                    return True
                ok = await self._call_service(svc_dom, svc_name, svc_data)
            elif tap_tgt:
                ok = await self._call_service("homeassistant", "toggle", {"entity_id": tap_tgt})
            if ok:
                await self._maybe_auto_close(domain, cid)
            return ok

        if domain == "camera":
            if button != "show":
                return False
            async with self._camera_lock:
                label = ov.get("name") or _clean_text(str(attrs.get("friendly_name") or "")) or entity_id.split(".", 1)[1].replace("_", " ").title()
                trimmed_label = _trim(label, 40)
                showing = await self._qc_camera_showing()
                if showing is False and self._open_camera is not None:
                    prev_stale = self._open_camera
                    self._open_camera = None
                    self._open_camera_state = None
                    await self._save_owned()
                    if prev_stale != entity_id and prev_stale in self._entities:
                        await self._push_one(prev_stale)
                camera_entities = [e for e in self._entities if e.startswith("camera.")]
                same_camera_open = (
                    showing is True
                    and (
                        self._open_camera == entity_id
                        or (self._open_camera is None and len(camera_entities) == 1)
                    )
                ) or (showing is None and self._open_camera == entity_id)
                if same_camera_open:
                    # Give the camera the remote, so Expand and Dismiss are one press away. The HUD closes first:
                    # closing it afterwards would take the remote away again.
                    if self._open_camera_state in (None, "showing"):
                        await self._maybe_auto_close(domain, cid)
                        try:
                            await self.box.request("POST", "monitors/qc_camera/focus", {})
                            return True
                        except ApiError as err:
                            # Only a TV that says no closes the camera. One that doesn't answer keeps it.
                            if not err.status:
                                return False
                    # Not on screen yet, or it can't take the remote: the tile closes it.
                    ok = await self._call_service(
                        "herald",
                        "clear_card",
                        {"device_id": [self.box.device_id], "id": "qc_camera"},
                    )
                    if ok:
                        self._open_camera = None
                        self._open_camera_state = None
                        await self._save_owned()
                        await self._push_one(entity_id)
                        await self._maybe_auto_close(domain, cid)
                    return ok
                prev_cam = self._open_camera
                stream_item: dict = {"name": trimmed_label, "camera": entity_id, "muted": ov.get("muted", True)}
                if ov.get("crop"):
                    stream_item["crop"] = ov["crop"]
                if ov.get("preview_camera"):
                    stream_item["preview_camera"] = ov["preview_camera"]
                monitor_data: dict = {
                    "device_id": [self.box.device_id],
                    "id": "qc_camera",
                    "category": "camera",
                    "look": self._camera_look(ov),
                    "visibility": "independent",
                    "streams": [stream_item],
                    "buttons": [
                        {"id": "expand", "label": "Expand", "action": "expand"},
                        {"id": "dismiss", "label": "Dismiss", "action": "dismiss"},
                    ],
                }
                if ov.get("camera_close_after"):
                    monitor_data["style"] = {"sticky_cap": ov["camera_close_after"]}
                if ov.get("expanded") is True:
                    monitor_data["start"] = "expanded"
                ok, box_reply = await self._show_camera(monitor_data)
                if not ok and showing is not None and monitor_data["look"] != "viewport":
                    # A Look deleted on the TV, or one its app doesn't have, must not stop the camera.
                    ok, box_reply = await self._show_camera({**monitor_data, "look": "viewport"})
                if not ok:
                    return False
                mon_state = box_reply.get("state") if isinstance(box_reply, dict) else None
                if mon_state not in (None, "showing", "waiting", "queued"):
                    if prev_cam and (await self._qc_camera_showing()) is False:
                        self._open_camera = None
                        self._open_camera_state = None
                        await self._save_owned()
                        if prev_cam in self._entities:
                            await self._push_one(prev_cam)
                    return False
                self._open_camera = entity_id
                self._open_camera_state = mon_state if isinstance(mon_state, str) else "showing"
                await self._save_owned()
                if prev_cam and prev_cam != entity_id and prev_cam in self._entities:
                    await self._push_one(prev_cam)
                await self._push_one(entity_id)
                await self._maybe_auto_close(domain, cid)
                return True
        if domain == "alarm_control_panel":
            code_arm_req = attrs.get("code_arm_required", True) is not False
            features = attrs.get("supported_features", 0)
            if not isinstance(features, int) or isinstance(features, bool):
                features = 0
            if raw_state.lower() == "disarmed" and not code_arm_req:
                if button == "arm_home" and (features == 0 or (features & 1)):
                    ok = await self._call_service("alarm_control_panel", "alarm_arm_home", {"entity_id": entity_id})
                    if ok:
                        await self._maybe_auto_close(domain, cid)
                    return ok
                if button == "arm_away" and (features & 2):
                    ok = await self._call_service("alarm_control_panel", "alarm_arm_away", {"entity_id": entity_id})
                    if ok:
                        await self._maybe_auto_close(domain, cid)
                    return ok
            return False

        ok = False
        if domain in ("light", "switch", "fan", "input_boolean", "automation", "humidifier"):
            self._cancel_pending_steps(entity_id)
            ok = await self._call_service("homeassistant", "toggle", {"entity_id": entity_id})
        elif domain == "vacuum":
            service = _vacuum_call(raw_state, _features(attrs))
            if service is None:
                return False
            ok = await self._call_service("vacuum", service, {"entity_id": entity_id})
        elif domain == "valve":
            if button != _valve_tap(raw_state, _features(attrs)):
                return False
            self._cancel_pending_steps(entity_id)
            # Like a cover: a slow valve must not hold the tile's queue, the next press may be Stop.
            service, extra = _valve_call(button, _features(attrs))
            self._act(self._run_tap(cid, domain, domain, service, {"entity_id": entity_id, **extra}))
            return True
        elif domain == "timer":
            service = "pause" if raw_state == "active" else "start"
            ok = await self._call_service("timer", service, {"entity_id": entity_id})
        elif domain == "water_heater":
            if not _features(attrs) & 8 or button != "toggle":
                return False
            service = "turn_on" if raw_state == "off" else "turn_off"
            ok = await self._call_service("water_heater", service, {"entity_id": entity_id})
        elif domain in ("scene", "script"):
            ok = await self._call_service(domain, "turn_on", {"entity_id": entity_id})
        elif domain in ("button", "input_button"):
            ok = await self._call_service(domain, "press", {"entity_id": entity_id})
        elif domain in ("select", "input_select"):
            ok = await self._call_service(domain, "select_next", {"entity_id": entity_id, "cycle": True})
        elif domain in ("number", "input_number"):
            return await self._handle_step(entity_id, domain, raw_state, attrs, True, wrap=True)
        elif domain == "lock":
            if button == "unlock" and raw_state == "locked" and not bool(attrs.get("code_format")):
                ok = await self._call_service("lock", "unlock", {"entity_id": entity_id})
            elif button == "lock" and raw_state in ("unlocked", "open", "jammed"):
                ok = await self._call_service("lock", "lock", {"entity_id": entity_id})
            else:
                _LOGGER.debug(
                    "Ignoring lock quick control action %s for %s in state %s",
                    button,
                    entity_id,
                    raw_state,
                )
        elif domain == "cover":
            if button == "toggle":
                # An assumed-state cover without a known position, or a press from a tile drawn before an update.
                ok = await self._call_service("cover", "toggle", {"entity_id": entity_id})
            elif button == _cover_tap(raw_state, attrs, self._cover_last_closing.get(entity_id, False)):
                self._cancel_pending_steps(entity_id)
                service, extra = _cover_call(button, attrs)
                # Never hold the tile's queue on a slow open or close: the next press may be Stop.
                self._act(self._run_tap(cid, domain, domain, service, {"entity_id": entity_id, **extra}))
                return True
            else:
                _LOGGER.debug("Ignoring cover quick control action %s for %s in state %s", button, entity_id, raw_state)
        elif domain == "climate":
            if button == "adjust":
                return False
            self._cancel_pending_mode(entity_id)
            if raw_state != "off":
                self._last_climate_mode[entity_id] = raw_state
            call = _climate_power_call(attrs, raw_state, self._last_climate_mode.get(entity_id))
            if call is None:
                return False
            ok = await self._call_service("climate", call[0], {"entity_id": entity_id, **call[1]})
        elif domain == "media_player":
            tap = _media_tap(raw_state, attrs)
            if tap is None:
                return False
            if tap[1] == "media_play_pause":
                ok = await self._media_play_pause(entity_id, raw_state, _features(attrs))
            else:
                ok = await self._call_service("media_player", tap[1], {"entity_id": entity_id})
        if ok:
            await self._maybe_auto_close(domain, cid)
        return ok

    async def _handle_step(
        self, entity_id: str, domain: str, raw_state: str, attrs: dict, up: bool, *, wrap: bool = False
    ) -> bool:
        ov = self._overrides.get(entity_id) or {}
        step_override = ov.get("step")
        if step_override is False:
            return False
        custom_step = float(step_override) if _is_number(step_override) else None
        pending_val = self._pending_target(entity_id)

        if domain == "light":
            if not _light_supports_brightness(
                attrs, raw_state == "on", self._light_brightness.get(entity_id), custom_step is not None
            ):
                return False
            delta = max(1, min(50, int(round(custom_step)))) if custom_step else 10
            await self._dispatch_coalesced_light_step(entity_id, delta if up else -delta)
            return True
        if domain == "fan":
            raw_step = attrs.get("percentage_step")
            step_pct = max(1, min(50, int(round(custom_step)))) if custom_step else (
                max(1, int(round(raw_step))) if (_is_number(raw_step) and raw_step > 0) else 25
            )
            if _is_number(pending_val):
                current = int(round(pending_val))
            else:
                current = int(round(attrs["percentage"])) if (raw_state == "on" and _is_number(attrs.get("percentage"))) else 0
            target = max(0, min(100, current + (step_pct if up else -step_pct)))
            await self._dispatch_coalesced_step(
                entity_id, target, "fan", "set_percentage", {"entity_id": entity_id, "percentage": target}
            )
            return True
        if domain == "cover":
            if attrs.get("device_class") in _GUARDED_COVERS and ov.get("confirm") is not False:
                return False
            if not _features(attrs) & 4 and (_features(attrs) & 3) == 3:
                return self._move_cover(entity_id, attrs, ov, up)
            delta = max(1, min(50, int(round(custom_step)))) if custom_step else 10
            if _is_number(pending_val):
                current = int(round(pending_val))
            else:
                current = int(round(attrs["current_position"])) if _is_number(attrs.get("current_position")) else (100 if raw_state == "open" else 0)
            target = max(0, min(100, current + (delta if up else -delta)))
            await self._dispatch_coalesced_step(
                entity_id, target, "cover", "set_cover_position", {"entity_id": entity_id, "position": target}
            )
            return True
        if domain == "valve":
            if not _features(attrs) & 4:
                return False
            delta = max(1, min(50, int(round(custom_step)))) if custom_step else 10
            if _is_number(pending_val):
                current = int(round(pending_val))
            else:
                current = _cover_position(attrs)
                current = current if current is not None else (100 if raw_state == "open" else 0)
            target = max(0, min(100, current + (delta if up else -delta)))
            await self._dispatch_coalesced_step(
                entity_id, target, "valve", "set_valve_position", {"entity_id": entity_id, "position": target}
            )
            return True
        if domain == "humidifier":
            if raw_state != "on" or not _is_number(attrs.get("humidity")):
                return False
            min_h, max_h = _humidity_limits(attrs)
            delta = _humidity_step(attrs, custom_step)
            base = float(pending_val) if _is_number(pending_val) else float(attrs["humidity"])
            target = int(round(max(min_h, min(max_h, base + (delta if up else -delta)))))
            if (target <= base) if up else (target >= base):
                return True
            await self._dispatch_coalesced_step(
                entity_id, target, "humidifier", "set_humidity", {"entity_id": entity_id, "humidity": target}
            )
            return True
        if domain == "water_heater":
            if raw_state in ("off", "") or not _is_number(attrs.get("temperature")) or not _features(attrs) & 1:
                return False
            step_temp = _climate_step(attrs, custom_step)
            min_t, max_t = _water_heater_limits(attrs, self._temperature_unit())
            base = float(pending_val) if _is_number(pending_val) else float(attrs["temperature"])
            target = max(min_t, min(max_t, base + (step_temp if up else -step_temp)))
            if (target <= base) if up else (target >= base):
                return True
            target = round(target, 1)
            target = int(target) if target == int(target) else target
            await self._dispatch_coalesced_step(
                entity_id, target, "water_heater", "set_temperature", {"entity_id": entity_id, "temperature": target}
            )
            return True
        if domain == "climate":
            # Never step an off thermostat or a dual-setpoint (heat_cool) thermostat.
            if raw_state == "off" or not _is_number(attrs.get("temperature")):
                return False
            unit = self._temperature_unit()
            step_temp = _climate_step(attrs, custom_step)
            min_t, max_t = _climate_limits(attrs, unit)
            base = float(pending_val) if _is_number(pending_val) else float(attrs["temperature"])
            target = max(min_t, min(max_t, base + (step_temp if up else -step_temp)))
            # At a limit, or beyond it, a press never moves the target the other way.
            if (target <= base) if up else (target >= base):
                return True
            if step_temp % 1 == 0 and target % 1 != 0 and target not in (min_t, max_t):
                target = int(round(target))
            else:
                target = round(target, 1 if abs(step_temp * 10 - round(step_temp * 10)) < 1e-6 else 2)
                target = int(target) if target == int(target) else target
            await self._dispatch_coalesced_step(
                entity_id, target, "climate", "set_temperature", {"entity_id": entity_id, "temperature": target}
            )
            return True
        if domain == "media_player":
            if step_override == "source":
                sources = [s for s in (attrs.get("source_list") or []) if isinstance(s, str) and _clean_text(s)]
                if len(sources) < 2:
                    return False
                curr_src = pending_val if isinstance(pending_val, str) and pending_val in sources else attrs.get("source")
                idx = sources.index(curr_src) if curr_src in sources else -1
                next_src = sources[(idx + (1 if up else -1)) % len(sources)]
                await self._dispatch_coalesced_step(
                    entity_id, next_src, "media_player", "select_source", {"entity_id": entity_id, "source": next_src}
                )
                return True
            features = _features(attrs)
            muted = attrs.get("is_volume_muted") is True
            if raw_state in ("off", "standby"):
                return False
            if not _media_has_volume(attrs):
                return self._mute_media(entity_id, attrs, not up) if features & 8 else False
            if muted and up and features & 8:
                self._mute_media(entity_id, attrs, False)
            delta = (max(1.0, min(25.0, custom_step)) / 100.0) if custom_step else 0.05
            if (features & 4) and (_is_number(pending_val) or _is_number(attrs.get("volume_level"))):
                base_vol = float(pending_val) if _is_number(pending_val) else float(attrs["volume_level"])
                target = round(max(0.0, min(1.0, base_vol + (delta if up else -delta))), 2)
                await self._dispatch_coalesced_step(
                    entity_id, target, "media_player", "volume_set", {"entity_id": entity_id, "volume_level": target}
                )
            else:
                svc = "volume_up" if up else "volume_down"
                await self.hass.services.async_call("media_player", svc, {"entity_id": entity_id}, blocking=False)
            return True
        if domain in ("number", "input_number"):
            try:
                base = float(pending_val) if _is_number(pending_val) else float(raw_state)
            except ValueError:
                return False
            if not math.isfinite(base):
                return False
            min_v = float(attrs["min"]) if _is_number(attrs.get("min")) else 0.0
            max_v = float(attrs["max"]) if _is_number(attrs.get("max")) else 100.0
            if max_v <= min_v:
                min_v, max_v = 0.0, 100.0
            raw_step = attrs.get("step")
            step_v = custom_step if custom_step else (
                float(raw_step) if (_is_number(raw_step) and raw_step > 0) else 1.0
            )
            if wrap and up and base >= max_v - 1e-6:
                target = min_v
            else:
                target = max(min_v, min(max_v, base + (step_v if up else -step_v)))
            if abs(target - round(target)) < 1e-6 and step_v % 1 == 0:
                target = int(round(target))
            else:
                decimals = max(2, min(6, -math.floor(math.log10(step_v)))) if 0 < step_v < 0.01 else 2
                target = round(target, decimals)
            await self._dispatch_coalesced_step(
                entity_id, target, domain, "set_value", {"entity_id": entity_id, "value": target}
            )
            return True
        if domain in ("select", "input_select"):
            svc = "select_next" if up else "select_previous"
            await self.hass.services.async_call(
                domain, svc, {"entity_id": entity_id, "cycle": True}, blocking=False
            )
            return True
        return False

    def _move_cover(self, entity_id: str, attrs: dict, ov: dict, opening: bool) -> bool:
        """Fully open or close an unguarded cover with the arrows."""
        call = None if _cover_guarded(attrs, ov) else _cover_call("open" if opening else "close", attrs)
        if call is None:
            return False
        self._cancel_pending_steps(entity_id)
        self._act(self._call_service("cover", call[0], {"entity_id": entity_id, **call[1]}))
        return True

    def _mute_media(self, entity_id: str, attrs: dict, mute: bool) -> bool:
        if (attrs.get("is_volume_muted") is True) != mute:
            self._act(self._call_service(
                "media_player", "volume_mute", {"entity_id": entity_id, "is_volume_muted": mute}
            ))
        return True

    async def _handle_alt(self, entity_id: str, domain: str, raw_state: str, attrs: dict, up: bool) -> bool:
        """The second pair of arrows on a held tile: HVAC mode, track, mute, or fully open and close."""
        ov = self._overrides.get(entity_id) or {}
        if ov.get("step") is False:
            return False
        if domain == "climate":
            return await self._browse_climate_mode(entity_id, raw_state, attrs, ov, up)
        if domain == "cover":
            return self._move_cover(entity_id, attrs, ov, up)
        if domain == "media_player" and raw_state not in ("off", "standby"):
            features = _features(attrs)
            if features & (16 | 32):
                if not features & (32 if up else 16):
                    return False
                service = "media_next_track" if up else "media_previous_track"
                self._act(self._call_service("media_player", service, {"entity_id": entity_id}))
                return True
            if features & 8:
                return self._mute_media(entity_id, attrs, not up)
        return False

    async def _browse_climate_mode(self, entity_id: str, raw_state: str, attrs: dict, ov: dict, up: bool) -> bool:
        """Show the next HVAC mode at once, and send only the one you stop on."""
        modes = _climate_cycle(attrs, raw_state, ov)
        if not modes:
            return False
        picked = self._mode_pending.get(entity_id)
        sent = bool(picked and picked["sent"])
        shown = picked["mode"] if picked else raw_state
        index = modes.index(shown) if shown in modes else (-1 if up else 0)
        mode = modes[(index + (1 if up else -1)) % len(modes)]
        # The modes this thermostat may still report without anyone else touching it: the running one,
        # and one already sent from this panel.
        expected = set(picked["expected"]) if picked else set()
        expected.add(raw_state)
        if sent:
            expected.add(picked["mode"])
        self._cancel_pending_mode(entity_id)
        # Back on the running mode there is nothing to send, unless another mode is already on its way.
        if mode != raw_state or sent:
            self._mode_pending[entity_id] = {
                "mode": mode,
                "sent": False,
                "expected": expected,
                "timer": asyncio.get_running_loop().call_later(_MODE_SETTLE_SEC, self._send_climate_mode, entity_id),
            }
        await self._push_one(entity_id)
        return True

    def _mode_still_wanted(self, entity_id: str, picked: dict) -> bool:
        """Check a browsed mode again right before it is sent: the thermostat, its modes, the
        panel and Herald Pro can all change while the arrows settle."""
        if not self._is_pro() or entity_id not in self._entities:
            return False
        ov = self._overrides.get(entity_id) or {}
        if ov.get("step") is False:
            return False
        state = self.hass.states.get(entity_id)
        raw = str(getattr(state, "state", "")) if state is not None else ""
        if raw not in picked["expected"]:
            return False
        return picked["mode"] in _climate_cycle(dict(state.attributes), raw, ov)

    @callback
    def _send_climate_mode(self, entity_id: str):
        picked = self._mode_pending.get(entity_id)
        if picked is None:
            return
        if self.panels.switching or not self._mode_still_wanted(entity_id, picked):
            self._cancel_pending_mode(entity_id)
            self._spawn(self._push_one(entity_id))
            return
        # A temperature picked for the old mode must not land on the new one.
        self._cancel_pending_steps(entity_id)
        picked["sent"] = True
        picked["timer"] = asyncio.get_running_loop().call_later(_MODE_REPORT_SEC, self._forget_climate_mode, entity_id, picked)

        async def _send():
            if self.panels.switching or self._mode_pending.get(entity_id) is not picked:
                return
            data = {"entity_id": entity_id, "hvac_mode": picked["mode"]}
            if not await self._call_service("climate", "set_hvac_mode", data):
                self._forget_climate_mode(entity_id, picked)

        self._act(_send())

    @callback
    def _forget_climate_mode(self, entity_id: str, picked: dict):
        if self._mode_pending.get(entity_id) is picked:
            self._cancel_pending_mode(entity_id)
            self._spawn(self._push_one(entity_id))

    def async_stop_listeners(self):
        if self._unsub:
            self._unsub()
            self._unsub = None
        if self._unsub_ts:
            self._unsub_ts()
            self._unsub_ts = None
        if self._is_live():
            self.box.tile_media.unwatch()
        self._cancel_pending_steps()
        self._cancel_pending_mode()
        self._cancel_held_pushes()

    def async_stop(self):
        self.async_stop_listeners()
        for worker in list(self._chip_workers.values()):
            worker.cancel()
        self._chip_workers.clear()
        self._chip_queues.clear()
        for task in list(self._tasks):
            task.cancel()
        self._tasks.clear()
