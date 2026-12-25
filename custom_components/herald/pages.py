"""Pinned web pages: up to four per TV, each with a switch, a position and a width (Herald Pro).

The options hold what a page is (slot, name, address). This module's own store holds what Home Assistant
wants from it (on, in which order, position, width), so a restart or a TV that was away doesn't lose it. An address can
contain a key: it only ever goes to the TV, never into an attribute, a log, an error or diagnostics.
"""

import asyncio
import json
import logging
import time
from contextlib import suppress
from hashlib import sha256
from secrets import token_hex

from homeassistant.core import callback
from homeassistant.exceptions import HomeAssistantError
from homeassistant.helpers import entity_registry as er
from homeassistant.helpers.dispatcher import async_dispatcher_connect, async_dispatcher_send
from homeassistant.helpers.storage import Store

from . import pro, webrtc
from .client import RETRYABLE, ApiError, HeraldClient
from .const import DOMAIN

_LOGGER = logging.getLogger(__name__)

OPTION = "pages"
SLOTS = (1, 2, 3, 4)
NAME_LIMIT = 40
URL_LIMIT = 2048
POSITIONS = ["top_left", "top", "top_right", "left", "center", "right", "bottom_left", "bottom", "bottom_right"]
WIDTH_MIN, WIDTH_MAX, WIDTH_STEP = 20, 60, 5
DEFAULTS = {"on": False, "order": 0, "position": "bottom_right", "width": 30, "stream": None, "sent": None}
# web_cards_v2: the shared rules for web cards. card_width_v1: the style field `width`.
FLAGS = ("web_cards_v2", "card_width_v1")
UPDATE_MESSAGE = "Update the TV app to use pinned web pages"
NO_PAGES_MESSAGE = "This TV can’t show web pages now"
# Card states on the TV in which the page is still there, on the screen or waiting for it.
ACTIVE = ("showing", "queued", "hidden", "waiting")
# Seconds until another try after the TV gave no answer. The coordinator's event loop does the asking.
RETRY_AFTER = 30
REFUSED = {
    "dnd": "Do Not Disturb is on",
    "hidden": "the TV's settings hide these cards",
    "night": "the TV's settings hide these cards at night",
    "over_playback": "something is playing",
    "privacy": "Guest mode is on",
    "no_safe_slot": "there is no free space",
}


def signal(entry_id):
    """Dispatcher signal sent when a page was added, changed or removed."""
    return f"herald_pages_{entry_id}"


def store_for(hass, entry_id):
    return Store(hass, 1, f"{DOMAIN}.pages.{entry_id}")


def card_id(slot):
    return f"herald_page_{slot}"


def valid_name(name):
    return isinstance(name, str) and 1 <= len(name) <= NAME_LIMIT and name == name.strip() and name.isprintable()


def valid_url(url):
    """Home Assistant leaves the address of a web card to the TV, so this follows the TV's own rule."""
    return (isinstance(url, str) and len(url) <= URL_LIMIT and url.isprintable() and " " not in url
            and webrtc.tv_plays(url, ("http", "https")))


def configured(options):
    """The saved pages by slot. A damaged row is left out."""
    rows = (options or {}).get(OPTION)
    pages = {}
    for row in rows if isinstance(rows, (list, tuple)) else ():
        if (isinstance(row, dict) and row.get("slot") in SLOTS and row["slot"] not in pages
                and isinstance(row.get("key"), str) and row["key"]
                and valid_name(row.get("name")) and valid_url(row.get("url"))):
            pages[row["slot"]] = {k: row[k] for k in ("slot", "key", "name", "url")}
    return dict(sorted(pages.items()))


def with_page(options, name, url, slot=None):
    """The options value with a page added in the first free slot, or changed in its own slot."""
    pages = configured(options)
    if slot is None:
        slot = next(n for n in SLOTS if n not in pages)
        # A new key gives the page entities of its own: Home Assistant would otherwise hand it the entity
        # IDs and names of a page that was removed from the same slot.
        pages[slot] = {"slot": slot, "key": token_hex(4)}
    pages[slot] = {**pages[slot], "name": name, "url": url}
    return [pages[n] for n in sorted(pages)]


def without_page(options, slot):
    return [page for n, page in configured(options).items() if n != slot]


def problem(box):
    """Why this TV can't take a pinned page, as a key of the options errors, or None."""
    data = getattr(box, "data", None)
    if not isinstance(data, dict):
        return "tv_unreachable"
    if data.get("webview_available") is False:
        return "pages_no_web"
    if any(data.get(flag) is not True for flag in FLAGS):
        return "pages_update"
    return None if pro.box_has_pro(box) else "pages_pro"


def limit(box):
    """How many pages this TV keeps at once now. A TV app that doesn't say so keeps one."""
    value = (box.data or {}).get("web_pages")
    return min(value, 3) if type(value) is int and value >= 0 else 1


def _away(failure):
    """The TV gave no answer, so what it shows now is unknown. Anything else is its decision."""
    reply = failure.reply
    return (failure.lost or reply["status"] == 401 or reply["status"] >= 500
            or reply["status"] == 0 and reply["error"] in (
                *RETRYABLE, "cannot connect", "certificate changed", "not https", "TV unloaded"))


class Pages:
    """Keeps the pinned pages of a TV on its screen, up to its limit. Every change runs under one lock."""

    def __init__(self, box):
        self.box = box
        self.lock = asyncio.Lock()
        self.store = store_for(box.hass, box.entry.entry_id)
        self._config = {}
        self._rows = {}
        self._closing = set()  # Slots whose card still has to be closed on the TV.
        self._retry_at = None
        self._closed = False

    def stop(self):
        """The entry unloads. A request still on its way must not overwrite what the next start saves."""
        self._closed = True

    # What the entities read.

    @property
    def names(self):
        """Page key to name, in slot order."""
        return {page["key"]: page["name"] for page in self._config.values()}

    def _slot(self, key):
        return next((slot for slot, page in self._config.items() if page["key"] == key), None)

    def value(self, key, field):
        row = self._rows.get(self._slot(key))
        return row[field] if row else None

    # Saved state.

    async def async_load(self):
        saved = await self.store.async_load()
        saved = saved if isinstance(saved, dict) else {}
        rows = saved.get("pages") if isinstance(saved.get("pages"), dict) else {}
        for slot in SLOTS:
            row = rows.get(str(slot))
            if isinstance(row, dict) and isinstance(row.get("key"), str):
                self._rows[slot] = {"key": row["key"], **{k: row.get(k, v) for k, v in DEFAULTS.items()}}
        self._closing = {slot for slot in saved.get("closing") or () if slot in SLOTS}
        self._follow_options()

    def _follow_options(self):
        config = configured(self.box.entry.options)
        for slot, row in list(self._rows.items()):
            if slot not in config or config[slot]["key"] != row["key"]:
                if row["on"]:
                    self._closing.add(slot)
                del self._rows[slot]
        for slot, page in config.items():
            self._rows.setdefault(slot, {"key": page["key"], **DEFAULTS})
        self._config = config

    async def _save(self):
        if self._closed:
            return
        await self.store.async_save({
            "pages": {str(slot): dict(row) for slot, row in self._rows.items()},
            "closing": sorted(self._closing),
        })
        self.box.async_update_listeners()

    # What the TV should show.

    def _card(self, slot):
        row = self._rows[slot]
        return {
            "id": card_id(slot),
            # A card that stays open holds up every later card of a category that queues, such as general.
            # The cards of system replace each other instead, so a pinned page never holds back an alert.
            "category": "system",
            "web": {"url": self._config[slot]["url"]},
            "announce": False,
            "style": {
                "duration": 0,
                "sticky_cap": 0,
                "stacking": "stack",
                "layout": "card",
                "icon": "none",
                "sound": "none",
                "focus": "never",
                "placement": row["position"],
                "width": row["width"],
            },
        }

    def _wanted(self):
        """The slots that are on, the one that was turned on first in front."""
        return sorted((slot for slot, row in self._rows.items() if row["on"]), key=lambda n: self._rows[n]["order"])

    def _make_room(self):
        """Turn off the pages that were turned on first until the others fit."""
        wanted = self._wanted()
        for slot in wanted[:max(0, len(wanted) - limit(self.box))]:
            self._rows[slot]["on"] = False
            self._closing.add(slot)

    async def _check(self, opening=True):
        from .services import NO_WEB_MESSAGE, Failure, require_flag

        if (self.box.data or {}).get("webview_available") is False:
            raise Failure("prepare", NO_WEB_MESSAGE)
        # A page that is already there may still move when the TV lowers its limit.
        if opening and limit(self.box) == 0:
            raise Failure("prepare", NO_PAGES_MESSAGE)
        for flag in FLAGS:
            await require_flag(self.box, flag, UPDATE_MESSAGE)
        if not pro.box_has_pro(self.box):
            raise Failure("prepare", pro.pro_required_message(self.box, "pinned web pages"), 402)

    async def _state(self, slot):
        """The state of the page's card on the TV. None when the TV doesn't know the card."""
        from .services import Failure, request

        try:
            return (await request(self.box, "check", "GET", "cards/" + card_id(slot))).get("state")
        except Failure as exc:
            if exc.reply["status"] == 404:
                return None
            raise

    async def _close(self, slot):
        from .services import Failure, request

        self._closing.add(slot)
        try:
            await request(self.box, "request", "DELETE", "cards/" + card_id(slot))
        except Failure as exc:
            if _away(exc):
                raise
        self._closing.discard(slot)

    async def _close_all(self):
        for slot in sorted(self._closing):
            await self._close(slot)

    def _digest(self, slot):
        return sha256(json.dumps(self._card(slot), sort_keys=True).encode()).hexdigest()

    async def _find(self, slot):
        """How a wanted page stands on the TV: same, changed or missing. None when it was closed there."""
        row = self._rows[slot]
        if row["stream"] is None:
            return "missing"
        state = await self._state(slot)
        if state in ACTIVE:
            return "same" if row["sent"] == self._digest(slot) else "changed"
        # The TV forgets its cards when it restarts, and only then may the page come back. Otherwise it
        # was closed while Home Assistant wasn't listening.
        if state is None and row["stream"] != (self.box.data or {}).get("stream"):
            return "missing"
        row["on"] = False
        return None

    async def _send(self, slot, opening):
        """Bring a page to the TV. Returns why the TV refused it, if it did."""
        from .services import Failure, simple

        row = self._rows[slot]
        stream = (self.box.data or {}).get("stream")
        try:
            await self._check(opening)
            reply = await simple(self.box.hass, self.box, "show_card", self._card(slot), "not_requested")
        except Failure as exc:
            if _away(exc):
                raise
            refused = ("The TV did not accept this page. Check its address" if exc.reply["status"] == 400
                       else exc.reply["error"])
        else:
            if reply.get("state") in ACTIVE:
                row.update(stream=stream, sent=self._digest(slot))
                self._closing.discard(slot)
                return None
            reason = REFUSED.get(reply.get("reason"))
            refused = "The TV did not show this page" + (f": {reason}" if reason else "")
        row["on"] = False
        await self._close(slot)  # An earlier version of the page can still be on the screen.
        return refused

    async def _apply(self):
        """Make the TV match the switches. Returns the pages it refused, by slot, with the reason.

        Without an answer the wish stays and is tried again later.
        """
        from .services import Failure

        refused = {}
        if self._closed:
            return refused
        self._retry_at = None
        await self._save()  # The wish first: Home Assistant can stop before the TV answers.
        try:
            await self._close_all()
            found = {slot: await self._find(slot) for slot in self._wanted()}
            # Only a page that has to open counts against the limit. A lower limit closes nothing by itself.
            if "missing" in found.values() and limit(self.box):
                self._make_room()
                await self._close_all()
            for slot in self._wanted():
                if found[slot] != "same" and (reason := await self._send(slot, found[slot] == "missing")):
                    refused[slot] = reason
        except Failure:
            self._retry_at = time.monotonic() + RETRY_AFTER
        await self._save()
        return refused

    # What the entities, the options and the coordinator ask for.

    async def async_turn_on(self, key):
        from .services import Failure

        async with self.lock:
            slot = self._slot(key)
            if slot is None:
                return
            if limit(self.box) == 0:
                raise HomeAssistantError(translation_domain=DOMAIN, translation_key="pages_unavailable")
            try:
                await self._check()
            except Failure as exc:
                raise HomeAssistantError(exc.reply["error"]) from None
            order = 1 + max(row["order"] for row in self._rows.values())
            self._rows[slot].update(on=True, order=order, stream=None, sent=None)
            self._make_room()
            refused = (await self._apply()).get(slot)
        if refused:
            raise HomeAssistantError(refused)

    async def async_turn_off(self, key):
        async with self.lock:
            slot = self._slot(key)
            if slot is None or not self._rows[slot]["on"]:
                return
            self._rows[slot]["on"] = False
            self._closing.add(slot)
            await self._apply()

    async def async_change(self, key, field, value):
        """Move or resize a page. One that is shown changes on the TV at once."""
        async with self.lock:
            slot = self._slot(key)
            if slot is None:
                return
            self._rows[slot][field] = value
            if not self._rows[slot]["on"]:
                await self._save()
                return
            refused = (await self._apply()).get(slot)
        if refused:
            raise HomeAssistantError(refused)

    async def async_options_updated(self):
        if configured(self.box.entry.options) == self._config:
            return
        async with self.lock:
            self._follow_options()
            async_dispatcher_send(self.box.hass, signal(self.box.entry.entry_id))
            self._note(await self._apply())

    async def async_reconcile(self):
        """After a start, a gap or a restart of the TV. Never raises: the coordinator's event loop calls it."""
        try:
            async with self.lock:
                if self._closing or any(row["on"] for row in self._rows.values()):
                    self._note(await self._apply())
        except Exception as exc:  # noqa: BLE001
            _LOGGER.warning("Herald on %s: could not check the pinned page (%s)",
                            self.box.entry.title, type(exc).__name__)

    async def async_retry(self):
        if self._retry_at is not None and time.monotonic() >= self._retry_at:
            await self.async_reconcile()

    def _note(self, refused):
        for reason in refused.values():
            _LOGGER.info("Herald on %s: a pinned page was turned off (%s)", self.box.entry.title, reason)

    @callback
    def on_card_gone(self, ident):
        """The TV reported the end of a card, or that it skipped one."""
        slot = next((n for n in self._rows if card_id(n) == ident), None)
        if slot is not None and self._rows[slot]["on"]:
            self.box.hass.async_create_task(self._confirm_gone(slot))

    async def _confirm_gone(self, slot):
        from .services import Failure

        async with self.lock:
            row = self._rows.get(slot)
            if self._closed or row is None or not row["on"]:
                return
            try:
                # The report can be about an earlier card: the page may have been turned on again since.
                if await self._state(slot) in ACTIVE:
                    return
            except Failure:
                pass  # The TV said that the page is gone. That is enough without a second answer.
            row["on"] = False
            await self._save()


async def async_forget(hass, entry):
    """The TV was removed from Home Assistant: close its page if it answers, and drop the saved state."""
    store = store_for(hass, entry.entry_id)
    try:
        saved = await store.async_load()
    except Exception:  # noqa: BLE001
        saved = None
    saved = saved if isinstance(saved, dict) else {}
    slots = {slot for slot in saved.get("closing") or () if slot in SLOTS}
    rows = saved.get("pages") if isinstance(saved.get("pages"), dict) else {}
    slots.update(slot for slot in SLOTS if isinstance(rows.get(str(slot)), dict) and rows[str(slot)].get("on"))
    data = entry.data or {}
    if slots and data.get("host") and data.get("port") and data.get("token"):
        client = HeraldClient(hass, data["host"], data["port"], data["token"], data.get("cert_sha256"))
        for slot in sorted(slots):
            with suppress(ApiError):
                await client.request("DELETE", "cards/" + card_id(slot))
    await store.async_remove()


@callback
def track(entry, async_add_entities, domain, make):
    """Keep one entity of this platform for every pinned page. It goes away with its page."""
    box = entry.runtime_data
    hass = box.hass
    prefix = f"{entry.unique_id}_page_"
    entities = {}

    async def replace(old, new):
        # A translated name is fixed once an entity was added. The registry entry and entity ID stay.
        await old.async_remove()
        async_add_entities([new])

    @callback
    def sync():
        names = box.pages.names
        added = []
        for key, name in names.items():
            if key not in entities:
                entities[key] = (name, make(box, key, name))
                added.append(entities[key][1])
            elif entities[key][0] != name:
                old = entities[key][1]
                entities[key] = (name, make(box, key, name))
                hass.async_create_task(replace(old, entities[key][1]))
        if added:
            async_add_entities(added)
        for key in [key for key in entities if key not in names]:
            del entities[key]
        registry = er.async_get(hass)
        for item in list(er.async_entries_for_config_entry(registry, entry.entry_id)):
            if (item.domain == domain and item.unique_id.startswith(prefix)
                    and item.unique_id[len(prefix):].partition("_")[0] not in names):
                registry.async_remove(item.entity_id)

    sync()
    entry.async_on_unload(async_dispatcher_connect(hass, signal(entry.entry_id), sync))
