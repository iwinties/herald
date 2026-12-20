"""Pure schema validation and errors for Home Assistant-owned Herald camera tours."""

from __future__ import annotations

from collections.abc import Mapping
import json
import re
import unicodedata

from homeassistant.core import valid_entity_id
from homeassistant.exceptions import HomeAssistantError

from .const import DOMAIN

COLLECTION = "herald_tours"
MAX_TOURS = 8
MAX_FEEDS = 16
MIN_INTERVAL = 5
MAX_INTERVAL = 600
DEFAULT_INTERVAL = 15
MIN_WALL_MAX = 1
MAX_WALL_MAX = 9
DEFAULT_WALL_MAX = 4
MAX_REVISION = 2147483647
MAX_BYTES = 65536
MAX_RAW_NAME_UTF16 = 128
MAX_NAME_UTF16 = 40

MODES = ("rotate", "wall")
PRELOADS = ("on_demand", "next", "all")
STARTS = ("minimized", "expanded")
TOUR_ACTIONS = ("start", "pause", "resume", "previous", "next", "stop")

TOUR_ERRORS = frozenset(
    {
        "tour_invalid",
        "tour_missing",
        "tour_unavailable",
        "tour_conflict",
        "tour_locked",
        "tour_denied",
        "tour_busy",
    }
)

_DEFAULT_STATUS = {
    "tour_invalid": 400,
    "tour_locked": 402,
    "tour_denied": 403,
    "tour_missing": 404,
    "tour_conflict": 409,
    "tour_busy": 409,
    "tour_unavailable": 503,
}

_ROOT_KEYS = frozenset({"v", "revision", "items"})
_REQUIRED_ITEM_KEYS = frozenset(
    {"id", "name", "mode", "feeds", "interval", "preload", "start"}
)
_ALLOWED_ITEM_KEYS = _REQUIRED_ITEM_KEYS | {"max"}

TOUR_ID_RE = re.compile(r"\A[A-Za-z0-9_-][A-Za-z0-9_.-]{0,63}\Z")
_CAMERA_ENTITY_RE = re.compile(r"\Acamera\.[a-z0-9_]+\Z")
_SENSITIVE_OR_URL_RE = re.compile(
    r"(?i)(?:://|https?:|rtsps?:|wss?:|\bwww\.|\bhrld1\.|\bbearer\s+|"
    r"(?:password|passwd|secret|token|apikey|api_key)\s*=)"
)
_FORBIDDEN_NAME_CHARS = frozenset("<>[]{}`*@")


class TourError(HomeAssistantError):
    """Bounded localized error for camera tour validation and lifecycle operations."""

    def __init__(self, key: str = "tour_unavailable", status: int | None = None):
        safe_key = (
            key if isinstance(key, str) and key in TOUR_ERRORS else "tour_unavailable"
        )
        self.status = _DEFAULT_STATUS[safe_key] if status is None else status
        super().__init__(translation_domain=DOMAIN, translation_key=safe_key)


def tour_error_key(exc: HomeAssistantError) -> str:
    """Return a recognized tour translation key or fall back to tour_unavailable."""
    key = getattr(exc, "translation_key", None)
    if isinstance(key, str) and key in TOUR_ERRORS:
        return key
    return "tour_unavailable"


def _strict_int(value: object, low: int, high: int) -> int:
    if type(value) is not int or value < low or value > high:
        raise TourError("tour_invalid")
    return value


def _utf16_units(text: str) -> int:
    return len(text.encode("utf-16-le")) // 2


def valid_tour_id(value: object) -> bool:
    """Return True when value matches the receiver 64-char resource key syntax."""
    return isinstance(value, str) and bool(TOUR_ID_RE.fullmatch(value))


def valid_camera_entity(value: object) -> bool:
    """Return True only for a strict Home Assistant camera.* entity ID."""
    return (
        isinstance(value, str)
        and bool(_CAMERA_ENTITY_RE.fullmatch(value))
        and valid_entity_id(value)
    )


def looks_sensitive(value: object) -> bool:
    """Return True when text looks like a URL, credential or secret token."""
    return isinstance(value, str) and bool(
        _SENSITIVE_OR_URL_RE.search(value) or "@" in value
    )


def normalize_tour_name(value: object) -> str:
    """Validate and trim a tour name matching receiver 1-40 UTF-16 rules."""
    if not isinstance(value, str):
        raise TourError("tour_invalid")
    for ch in value:
        code = ord(ch)
        if (
            code < 32
            or 0x7F <= code <= 0x9F
            or 0xD800 <= code <= 0xDFFF
            or code in (0x00AD, 0x2028, 0x2029, 0xFEFF)
            or 0x200B <= code <= 0x200F
            or 0x202A <= code <= 0x202E
            or 0x2060 <= code <= 0x206F
            or ch in _FORBIDDEN_NAME_CHARS
            or unicodedata.category(ch) in ("Cc", "Cf", "Cs", "Zl", "Zp")
        ):
            raise TourError("tour_invalid")
    if _utf16_units(value) > MAX_RAW_NAME_UTF16:
        raise TourError("tour_invalid")
    trimmed = value.strip()
    if not trimmed or _utf16_units(trimmed) > MAX_NAME_UTF16:
        raise TourError("tour_invalid")
    if _SENSITIVE_OR_URL_RE.search(trimmed):
        raise TourError("tour_invalid")
    return trimmed


def valid_tour_name(value: object) -> bool:
    """Return True when value is a valid camera tour display name."""
    try:
        normalize_tour_name(value)
    except TourError:
        return False
    return True


def suggest_tour_id(name: str, taken: set[str]) -> str:
    """Derive a valid, unused automation tour ID from a display name."""
    base = re.sub(r"[^a-z0-9_-]+", "_", name.lower().strip()).strip("._-")
    if not base or not re.match(r"^[a-z0-9_-]", base):
        base = "tour"
    base = base[:56]
    candidate = base
    suffix_num = 2
    while candidate in taken:
        suffix = f"_{suffix_num}"
        candidate = f"{base[: 64 - len(suffix)]}{suffix}"
        suffix_num += 1
    return candidate


def validate_item(raw: object) -> dict:
    """Validate one tour record and return a normalized deep copy."""
    if not isinstance(raw, dict):
        raise TourError("tour_invalid")
    keys = set(raw)
    if not _REQUIRED_ITEM_KEYS <= keys or not keys <= _ALLOWED_ITEM_KEYS:
        raise TourError("tour_invalid")

    tour_id = raw["id"]
    if not valid_tour_id(tour_id):
        raise TourError("tour_invalid")
    name = normalize_tour_name(raw["name"])

    mode = raw["mode"]
    if not isinstance(mode, str) or mode not in MODES:
        raise TourError("tour_invalid")

    raw_feeds = raw["feeds"]
    if (
        not isinstance(raw_feeds, list)
        or len(raw_feeds) < 1
        or len(raw_feeds) > MAX_FEEDS
    ):
        raise TourError("tour_invalid")
    feeds: list[str] = []
    seen_feeds: set[str] = set()
    for feed in raw_feeds:
        if not valid_camera_entity(feed) or feed in seen_feeds:
            raise TourError("tour_invalid")
        seen_feeds.add(feed)
        feeds.append(feed)

    interval = _strict_int(raw["interval"], MIN_INTERVAL, MAX_INTERVAL)

    preload = raw["preload"]
    if not isinstance(preload, str) or preload not in PRELOADS:
        raise TourError("tour_invalid")
    if mode == "wall" and preload != "on_demand":
        raise TourError("tour_invalid")

    wall_max: int | None = None
    if mode == "wall":
        if "max" in raw:
            wall_max = _strict_int(raw["max"], MIN_WALL_MAX, MAX_WALL_MAX)
        else:
            wall_max = DEFAULT_WALL_MAX
    elif "max" in raw:
        raise TourError("tour_invalid")

    start = raw["start"]
    if not isinstance(start, str) or start not in STARTS:
        raise TourError("tour_invalid")

    cleaned: dict = {
        "id": tour_id,
        "name": name,
        "mode": mode,
        "feeds": feeds,
        "interval": interval,
        "preload": preload,
        "start": start,
    }
    if wall_max is not None:
        cleaned["max"] = wall_max
    return cleaned


def validate(book: object) -> dict:
    """Validate a strict closed v1 tour collection and return a fresh deep copy."""
    if not isinstance(book, dict) or set(book) != _ROOT_KEYS:
        raise TourError("tour_invalid")
    version = _strict_int(book["v"], 1, 1)
    revision = _strict_int(book["revision"], 0, MAX_REVISION)
    raw_items = book["items"]
    if not isinstance(raw_items, list):
        raise TourError("tour_invalid")

    cleaned_items: list[dict] = []
    seen_ids: set[str] = set()
    duplicate_id = False
    for raw_item in raw_items:
        item = validate_item(raw_item)
        if item["id"] in seen_ids:
            duplicate_id = True
        seen_ids.add(item["id"])
        cleaned_items.append(item)

    if duplicate_id or len(cleaned_items) > MAX_TOURS:
        raise TourError("tour_conflict")

    result = {"v": version, "revision": revision, "items": cleaned_items}
    try:
        encoded = json.dumps(
            result, allow_nan=False, ensure_ascii=False, separators=(",", ":")
        ).encode("utf-8")
    except (TypeError, ValueError):
        raise TourError("tour_invalid") from None
    if len(encoded) > MAX_BYTES:
        raise TourError("tour_invalid")
    return result


def collection(options: Mapping | None) -> dict:
    """Return a validated deep copy of saved tours from options or an empty v1 default."""
    if options is None:
        return {"v": 1, "revision": 0, "items": []}
    if not isinstance(options, Mapping):
        raise TourError("tour_invalid")
    saved = options.get(COLLECTION)
    if saved is None:
        return {"v": 1, "revision": 0, "items": []}
    return validate(saved)
