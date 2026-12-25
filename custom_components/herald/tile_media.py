"""Pictures and small graphs on Quick Controls tiles (Pro).

Each TV has one TileMedia at box.tile_media. It fetches, shrinks and uploads pictures and reads the recorder in the
background. QuickControls builds its tiles without waiting and takes the last result from fields().
"""

import asyncio
from datetime import timedelta
from hashlib import sha256
from io import BytesIO
import logging
import math
import time

import aiohttp
from yarl import URL

from homeassistant.components import camera
from homeassistant.core import callback, valid_entity_id
from homeassistant.exceptions import HomeAssistantError
from homeassistant.helpers.aiohttp_client import async_get_clientsession
from homeassistant.helpers.event import async_track_state_change_event, async_track_time_interval
from homeassistant.helpers.network import get_url
from homeassistant.util import dt as dt_util

from .client import ApiError
from .const import MAX_IMAGE

_LOGGER = logging.getLogger(__name__)

PICTURE_SOURCES = ("entity", "camera", "url")
FITS = ("icon", "background")
SHAPES = ("circle", "rounded", "square")
GRAPH_PERIODS = {"1h": 3600, "6h": 21600, "24h": 86400, "7d": 604800}
PICTURE_FLAG = "chip_picture_v1"
GRAPH_FLAG = "chip_graph_v1"

POINTS = 48
SIDE = 640
MAX_URL = 1024
MAX_DOWNLOAD = 8 * 1024 * 1024
MAX_PIXELS = 40_000_000
MAX_STATES = 2000
TICK = 60
URL_EVERY = 900
# While the TV says its HUD is closed nobody can see a tile, so artwork that keeps changing is fetched this often at most.
CLOSED_EVERY = 1.0
FETCH_ERRORS = (HomeAssistantError, aiohttp.ClientError, TimeoutError, ValueError, OSError)


def _web_address(value) -> bool:
    try:
        url = URL(value)
        return url.scheme in ("http", "https") and bool(url.host) and url.user is None and url.password is None
    except (TypeError, ValueError):
        return False


def normalize_picture(raw) -> dict | None:
    """A tile's saved picture with only its known keys, or None when it can't be used."""
    if not isinstance(raw, dict) or raw.get("source") not in PICTURE_SOURCES:
        return None
    fit = raw.get("fit", "icon")
    if fit not in FITS:
        return None
    result = {"source": raw["source"], "fit": fit}
    if raw.get("shape") is not None:
        if raw["shape"] not in SHAPES:
            return None
        result["shape"] = raw["shape"]
    if raw["source"] == "camera":
        entity_id = raw.get("camera")
        if not isinstance(entity_id, str) or not entity_id.startswith("camera.") or not valid_entity_id(entity_id):
            return None
        result["camera"] = entity_id
    elif raw["source"] == "url":
        url = raw.get("url")
        if not isinstance(url, str) or len(url) > MAX_URL or not _web_address(url):
            return None
        result["url"] = url
    return result


def normalize_graph(raw) -> str | None:
    return raw if isinstance(raw, str) and raw in GRAPH_PERIODS else None


def shrink(content: bytes) -> bytes | None:
    """The first frame, upright and at most 640 pixels wide and high. Runs in the executor."""
    try:
        from PIL import Image, ImageOps
    except ImportError:
        return content if 0 < len(content) <= MAX_IMAGE else None
    try:
        with Image.open(BytesIO(content)) as image:
            if image.width * image.height > MAX_PIXELS:
                return None
            # A JPEG can be decoded at a fraction of its size.
            image.draft(None, (SIDE, SIDE))
            clear = image.mode in ("RGBA", "LA", "PA") or "transparency" in image.info
            picture = ImageOps.exif_transpose(image).convert("RGBA" if clear else "RGB")
        picture.thumbnail((SIDE, SIDE))
        if clear and picture.getextrema()[3][0] == 255:
            clear, picture = False, picture.convert("RGB")
        out = BytesIO()
        picture.save(out, "PNG" if clear else "JPEG", quality=82)
    except Exception:  # noqa: BLE001 - a decoder can fail on broken input in many ways
        return None
    result = out.getvalue()
    return result if len(result) <= MAX_IMAGE else None


def bucket(samples, start: float, end: float, n: int = POINTS, *, carry: bool = True) -> list | None:
    """Reduce (timestamp, value or None) samples to `n` points from 0 (lowest) to 1000 (highest)."""
    width = (end - start) / n
    if width <= 0:
        return None
    last, inside = None, [[] for _ in range(n)]
    for at, value in samples:
        if at < start:
            last = value
        elif at <= end:
            inside[min(n - 1, int((at - start) / width))].append(value)
    means = []
    for values in inside:
        numbers = [value for value in values if value is not None]
        means.append(math.fsum(numbers) / len(numbers) if numbers else last if carry and not values else None)
        if values:
            last = values[-1]
    known = [mean for mean in means if mean is not None]
    if len(known) < 2:
        return None
    low, high = min(known), max(known)
    return [None if mean is None else 500 if high == low else math.floor((mean - low) / (high - low) * 1000 + 0.5)
            for mean in means]


def _number(raw) -> float | None:
    try:
        value = float(raw)
    except (TypeError, ValueError):
        return None
    return value if math.isfinite(value) else None


def _read_graph(hass, entity_id: str, period: str) -> list | None:
    """Read one sensor's points. Runs in the recorder's executor."""
    from homeassistant.components.recorder import history, statistics

    end = dt_util.utcnow()
    start = end - timedelta(seconds=GRAPH_PERIODS[period])
    span = (start.timestamp(), end.timestamp())
    if period in ("24h", "7d"):
        rows = statistics.statistics_during_period(
            hass, start, end, {entity_id}, "5minute" if period == "24h" else "hour", None, {"mean", "state"}
        ).get(entity_id) or []
        # A meter that only counts up, such as energy or water, has a state and no mean.
        samples = [(row["start"], value) for row in rows
                   if (value := row["mean"] if row.get("mean") is not None else row.get("state")) is not None]
        if len(samples) >= 2:
            return bucket(samples, *span, carry=False)
    states = history.state_changes_during_period(
        hass, start, end, entity_id, no_attributes=True, descending=True, limit=MAX_STATES,
        include_start_time_state=True,
    ).get(entity_id) or []
    samples = sorted(((state.last_updated.timestamp(), _number(state.state)) for state in states), key=lambda s: s[0])
    return bucket(samples, *span)


def _source(entity_id: str, picture: dict | None) -> tuple | None:
    """Where a tile's picture comes from. A camera's own picture is its snapshot."""
    if not picture:
        return None
    if picture["source"] == "camera" or picture["source"] == "entity" and entity_id.startswith("camera."):
        return "camera", picture.get("camera", entity_id)
    return picture["source"], picture.get("url")


class _Tile:
    """What is prepared for one tile."""

    def __init__(self, entity_id: str):
        self.entity_id = entity_id
        self.prefix = f"tile-{sha256(entity_id.encode()).hexdigest()[:12]}-"
        self.source = None
        self.period = None
        self.task = None
        self.held = None
        self.next_at = 0.0
        self.last_key = None
        self.points = self.graph_at = None
        self.forget_picture()

    def forget_picture(self):
        self.key = self.digest = self.address = self.picture_at = None


class TileMedia:
    """Prepares the pictures and graphs of one TV's tiles."""

    def __init__(self, hass, box):
        self.hass = hass
        self.box = box
        self._tiles: dict[str, _Tile] = {}
        self._known: dict[str, _Tile] = {}
        self._slots = asyncio.Semaphore(2)
        self._shown: dict[str, str] | None = None
        self._shown_lock = asyncio.Lock()
        self._unsub: list = []

    def _enabled(self, flag: str) -> bool:
        data = self.box.data if isinstance(self.box.data, dict) else {}
        return data.get("pro") is True and data.get(flag) is True

    @callback
    def watch(self, entities, overrides):
        """Prepare these tiles, and replace what was watched. A tile keeps its picture and graph for the next panel."""
        self.unwatch()
        self._tiles, self._shown = {}, None
        for entity_id in entities:
            override = overrides.get(entity_id) or {}
            source = _source(entity_id, normalize_picture(override.get("picture")))
            period = normalize_graph(override.get("graph")) if entity_id.startswith("sensor.") else None
            if not source and not period:
                continue
            tile = self._tiles[entity_id] = self._known.setdefault(entity_id, _Tile(entity_id))
            if tile.source != source:
                tile.source = source
                tile.forget_picture()
            if tile.period != period:
                tile.period = period
                tile.points = tile.graph_at = None
        if not self._tiles:
            return
        artwork = [e for e, tile in self._tiles.items() if tile.source and tile.source[0] == "entity"]
        if artwork:
            self._unsub.append(async_track_state_change_event(self.hass, artwork, self._state_changed))
        self._unsub.append(async_track_time_interval(self.hass, self._tick, timedelta(seconds=TICK)))
        for tile in self._tiles.values():
            self._start(tile)

    @callback
    def unwatch(self):
        for unsub in self._unsub:
            unsub()
        self._unsub.clear()
        for tile in self._tiles.values():
            self._release(tile)
            if tile.task:
                tile.task.cancel()
                tile.task = None

    @callback
    def refresh(self):
        """Bring every tile up to date: the HUD opened, or the TV app started again."""
        for tile in self._tiles.values():
            self._start(tile, refresh=True)

    @callback
    def _tick(self, _now):
        if (self.box.data or {}).get("hud_open") is True:
            self.refresh()

    @callback
    def _state_changed(self, event):
        tile = self._tiles.get(event.data.get("entity_id"))
        if not tile or tile.held or self._address(tile) == tile.address:
            return
        if self.box.quick_controls.hud_closed() and self.hass.loop.time() < tile.next_at:
            tile.held = self.hass.loop.call_at(tile.next_at, self._start, tile)
        else:
            self._start(tile)

    @callback
    def _release(self, tile: _Tile):
        if tile.held:
            tile.held.cancel()
            tile.held = None

    def fields(self, entity_id: str, override: dict | None) -> dict:
        """The prepared `picture` and `graph` of a tile, as its chip takes them. Also for a panel that is not shown yet."""
        tile, result = self._known.get(entity_id), {}
        if tile is None:
            return result
        picture = normalize_picture((override or {}).get("picture"))
        if picture and tile.key and tile.source == _source(entity_id, picture) and self._enabled(PICTURE_FLAG):
            person = entity_id.startswith("person.")
            result["picture"] = {"key": tile.key, "fit": picture["fit"],
                                 "shape": picture.get("shape") or ("circle" if person else "rounded")}
        period = normalize_graph((override or {}).get("graph"))
        if period and tile.points and tile.period == period and self._enabled(GRAPH_FLAG):
            result["graph"] = {"points": list(tile.points)}
        return result

    @callback
    def _start(self, tile: _Tile, *, refresh: bool = False):
        """Bring a tile up to date in the background, once at a time."""
        self._release(tile)
        if tile.task and not tile.task.done():
            return
        if not (tile.source and self._enabled(PICTURE_FLAG) or tile.period and self._enabled(GRAPH_FLAG)):
            return
        tile.next_at = self.hass.loop.time() + CLOSED_EVERY
        tile.task = self.box.entry.async_create_background_task(
            self.hass, self._refresh(tile, refresh), "Herald tile picture or graph"
        )

    async def _refresh(self, tile: _Tile, refresh: bool):
        async with self._slots:
            if tile.period and self._enabled(GRAPH_FLAG):
                before = tile.points
                await self._update_graph(tile)
                if tile.points != before:
                    self.box.quick_controls.media_ready(tile.entity_id)
            # The picture comes last: its loop picks up a change that came while the graph was read.
            if tile.source and self._enabled(PICTURE_FLAG):
                before = tile.key
                await self._update_picture(tile, refresh)
                # The artwork can change again while the last one is on its way. A held change has its own time.
                while (tile.source[0] == "entity" and tile.picture_at is not None and not tile.held
                       and self._address(tile) != tile.address):
                    # The newer picture takes the key the TV shows now, so the TV has to move on to the other one first.
                    if tile.key != before:
                        await self.box.quick_controls.async_push(tile.entity_id)
                        before = tile.key
                    await self._update_picture(tile, False)
                if tile.key != before:
                    self.box.quick_controls.media_ready(tile.entity_id)

    def _address(self, tile: _Tile) -> str | None:
        """The picture an entity has now."""
        state = self.hass.states.get(tile.entity_id)
        value = state.attributes.get("entity_picture") if state else None
        return value if isinstance(value, str) and value else None

    async def _update_picture(self, tile: _Tile, refresh: bool):
        kind, where = tile.source
        address = self._address(tile) if kind == "entity" else where
        try:
            if tile.picture_at is not None and kind != "camera":
                same = address == tile.address
                if kind == "url":
                    same = same and time.monotonic() - tile.picture_at < URL_EVERY - 1
                # The TV keeps 64 pictures and drops the one it used longest ago.
                if same and (not refresh or tile.key is None or await self._on_tv(tile.key)):
                    return
            if tile.last_key is None:
                tile.last_key = await self._shown_key(tile)
            content = await self._fetch(kind, address) if address else None
            content = await self.hass.async_add_executor_job(shrink, content) if content else None
            if content is None:
                raise ValueError("no usable picture")
            digest = sha256(content).hexdigest()
            if tile.digest != digest or not await self._on_tv(tile.key):
                key = tile.prefix + ("b" if tile.last_key == tile.prefix + "a" else "a")
                await self.box.request("PUT", "images/" + key, content)
                tile.key = tile.last_key = key
                tile.digest = digest
            tile.address, tile.picture_at = address, time.monotonic()
        except ApiError as exc:
            # The TV is away or refused the picture. The next time the HUD opens tries again.
            _LOGGER.debug("The picture of %s did not reach the TV: %s", tile.entity_id, exc.error)
            tile.picture_at = None
        except FETCH_ERRORS as exc:
            if address:
                _LOGGER.debug("No picture for %s (%s)", tile.entity_id, type(exc).__name__)
            if kind == "camera":
                # A camera that does not answer keeps its last snapshot.
                return
            tile.forget_picture()
            if kind == "url" or not address:
                # A web address is asked again after its usual time, an entity's picture the next time the HUD opens.
                tile.address, tile.picture_at = address, time.monotonic()

    async def _fetch(self, kind: str, address: str) -> bytes:
        if kind == "camera":
            return (await camera.async_get_image(self.hass, address, timeout=10, width=640, height=360)).content
        if address.startswith("/"):
            address = get_url(self.hass, allow_external=False) + address
        elif not _web_address(address):
            raise ValueError("unsupported address")
        async with async_get_clientsession(self.hass).get(
            address, timeout=aiohttp.ClientTimeout(total=10), allow_redirects=False
        ) as reply:
            if reply.status != 200:
                raise ValueError("no picture there")
            content = bytearray()
            async for chunk in reply.content.iter_chunked(65536):
                content.extend(chunk)
                if len(content) > MAX_DOWNLOAD:
                    raise ValueError("picture too large")
        return bytes(content)

    async def _on_tv(self, key: str | None) -> bool:
        if key is None:
            return False
        try:
            await self.box.request("GET", "images/" + key)
        except ApiError as exc:
            if exc.status == 404:
                return False
            raise
        return True

    async def _shown_key(self, tile: _Tile) -> str | None:
        """The key a tile had before Home Assistant started. A new picture under the same key could go unnoticed."""
        async with self._shown_lock:
            if self._shown is None:
                keys = [(row.get("picture") or {}).get("key") for row in (await self.box.request("GET", "chips"))["chips"]]
                self._shown = {key[:-1]: key for key in keys if isinstance(key, str)}
        return self._shown.get(tile.prefix)

    async def _update_graph(self, tile: _Tile):
        every = min(URL_EVERY, max(TICK, GRAPH_PERIODS[tile.period] / POINTS))
        if tile.graph_at is not None and time.monotonic() - tile.graph_at < every - 1:
            return
        state = self.hass.states.get(tile.entity_id)
        if (state is None or _number(state.state) is None or state.attributes.get("device_class") in ("timestamp", "date")
                or "recorder" not in self.hass.config.components):
            tile.points = tile.graph_at = None
            return
        try:
            from homeassistant.components.recorder import get_instance

            tile.points = await get_instance(self.hass).async_add_executor_job(
                _read_graph, self.hass, tile.entity_id, tile.period
            )
        except Exception as exc:  # noqa: BLE001 - a graph is an extra, whatever the database answers
            _LOGGER.debug("No graph for %s (%s)", tile.entity_id, type(exc).__name__)
            tile.points = None
        tile.graph_at = time.monotonic()
