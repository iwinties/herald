"""Turn a TV on for a card or monitor, and off again after a card when nobody used it.

An Android TV that still answers turns its own screen on. Any other TV is turned on through its entity
in another integration, or with a Wake-on-LAN packet.

Turning off is the careful half. It happens only when this integration saw the TV off, turned it on
itself and can show that nobody used it since. Whatever is unknown, unreadable or late leaves it on.
"""

from __future__ import annotations

import asyncio
from contextlib import asynccontextmanager
from dataclasses import dataclass, field
import logging
import re
import socket
import time

from homeassistant.components import network
from homeassistant.components.media_player import MediaPlayerEntityFeature
from homeassistant.const import STATE_OFF, STATE_STANDBY, STATE_UNAVAILABLE, STATE_UNKNOWN
from homeassistant.core import callback
from homeassistant.exceptions import HomeAssistantError
from homeassistant.helpers import device_registry as dr
from homeassistant.helpers import entity_registry as er
from homeassistant.helpers.event import async_track_state_change_event

from . import adb_remote, adb_updater
from .client import ApiError
from .const import DOMAIN

_LOGGER = logging.getLogger(__name__)

ENTITY_OPTION = "tv_power_entity"
MAC_OPTION = "tv_power_mac"
DOMAINS = ("media_player", "remote", "switch")
# Integrations that know the same TV by its address, in the order they are asked.
LINKED = ("webostv", "samsungtv", "androidtv_remote", "androidtv")
FEATURES = {
    "turn_on": MediaPlayerEntityFeature.TURN_ON,
    "turn_off": MediaPlayerEntityFeature.TURN_OFF,
}
NO_WAY_ON = "Herald can’t turn this TV on. Choose its TV entity under Configure, TV settings, Power."
NO_WAY_OFF = "Herald can’t turn this TV off. Choose its TV entity under Configure, TV settings, Power."
NO_ANSWER = "The TV was turned on but Herald did not answer within 60 seconds."

WAIT = 60  # seconds for Herald to answer after the TV was turned on
POLL = 2
COMMAND_LIMIT = 15  # an integration that hangs must not hold the card
PACKETS = 3
PACKET_GAP = 1
LG_LAUNCH_EVERY = 15

SEND_LIMIT = 300  # preparing cameras and speech comes first
SCREEN_LIMIT = 20  # the TV gives up after 15 seconds and skips the card
SETTLE = 3  # the app in front this long after the wake is the one that has to stay
SETTLE_LIMIT = 10
CHECK = 5
CARD_LIMIT = 2 * 3600
OFF_LIMIT = 30 * 60
ADB_LIMIT = 20
DUMP_LIMIT = 5  # a slower answer says too little about when the TV was used
SLACK = 2  # clocks and the two-second poll
USED_AFTER_MS = 3000

OFF_STATES = (STATE_OFF, STATE_STANDBY)
HERALD_APP = "co.tbrkr.herald"
LG_HOME = "com.webos.app.home"
NOT_PLAYING = ("none", "stopped", "paused", "error")
BUTTON_EVENTS = ("card.button", "chip.button", "remote.key", "panel.requested")
SLEEP_COMMAND = "input keyevent KEYCODE_SLEEP"


class PowerError(HomeAssistantError):
    """The TV could not be turned on or off. The text is for the person."""


# ---- Which entity is this TV ---------------------------------------------------------------------


def _host(entry):
    return str((entry.data or {}).get("host") or "").strip().lower()


def matched_entity(hass, entry, platforms=LINKED, domains=("media_player", "remote")):
    """The entity another integration has for the TV at the same address."""
    host = _host(entry)
    if not host:
        return None
    registry = er.async_get(hass)
    for platform in platforms:
        for other in hass.config_entries.async_entries(platform):
            if _host(other) != host:
                continue
            items = [i for i in er.async_entries_for_config_entry(registry, other.entry_id) if not i.disabled_by]
            for domain in domains:
                for item in items:
                    if item.domain == domain:
                        return item.entity_id
    return None


def linked_entity(hass, entry):
    """The entity that turns this TV on and off: the chosen one, else the one at the same address."""
    chosen = (entry.options or {}).get(ENTITY_OPTION)
    if isinstance(chosen, str) and chosen.split(".")[0] in DOMAINS:
        item = er.async_get(hass).async_get(chosen)
        # Herald's own media player would ask itself.
        if item is None or item.platform != DOMAIN:
            return chosen
    return matched_entity(hass, entry)


def clean_mac(value):
    """A network address as aa:bb:cc:dd:ee:ff, or None when it can't be the address of one TV."""
    digits = re.sub(r"[:.\-\s]", "", value).lower() if isinstance(value, str) else ""
    if not re.fullmatch(r"[0-9a-f]{12}", digits) or digits == "0" * 12 or int(digits[:2], 16) & 1:
        return None
    return ":".join(digits[i:i + 2] for i in range(0, 12, 2))


def _macs(hass, entry):
    own = clean_mac((entry.options or {}).get(MAC_OPTION))
    if own:
        return [own]
    entity_id = linked_entity(hass, entry)
    item = er.async_get(hass).async_get(entity_id) if entity_id else None
    device = dr.async_get(hass).async_get(item.device_id) if item and item.device_id else None
    if device is None:
        return []
    found = (clean_mac(value) for kind, value in device.connections if kind == dr.CONNECTION_NETWORK_MAC)
    return sorted({mac for mac in found if mac})


def _state(hass, entity_id):
    state = hass.states.get(entity_id) if entity_id else None
    return state.state if state is not None else None


def _supports(hass, entity_id, command):
    state = hass.states.get(entity_id) if entity_id else None
    if state is None or state.state == STATE_UNAVAILABLE:
        return False
    if entity_id.split(".")[0] != "media_player":
        return True
    features = state.attributes.get("supported_features")
    return isinstance(features, int) and bool(features & FEATURES[command])


# ---- What Herald knows about the TV --------------------------------------------------------------


def _data(box):
    return box.data if isinstance(getattr(box, "data", None), dict) else {}


def _answered(box):
    return getattr(box, "last_update_success", False) is True and bool(_data(box))


def linked_off(box):
    """A Samsung TV always calls its screen on. Its entity in Home Assistant knows better."""
    return (_data(box).get("edition") == "tizen"
            and _state(box.hass, linked_entity(box.hass, box.entry)) in OFF_STATES)


def is_on(box):
    return _answered(box) and _data(box).get("screen_on") is not False and not linked_off(box)


def wakes_itself(box):
    """This TV answers and can turn its own screen on for a card."""
    return _answered(box) and _data(box).get("screen_wake_v1") is True


def can_turn_on(box):
    hass, entry = box.hass, box.entry
    return (wakes_itself(box) or _supports(hass, linked_entity(hass, entry), "turn_on")
            or bool(_macs(hass, entry)))


def is_off_but_wakeable(box):
    """Herald does not answer, nothing says that the TV is on, and it can be turned on."""
    if _answered(box) or not _data(box) or box.auth_failed:
        return False
    linked = _state(box.hass, linked_entity(box.hass, box.entry))
    return linked in (None, STATE_UNAVAILABLE, STATE_UNKNOWN, *OFF_STATES) and can_turn_on(box)


def adb_allowed(box):
    """The person set up ADB for this TV. The repair-only option of the Play edition does not count."""
    return (_data(box).get("edition") not in ("play", "tizen", "webos")
            and (box.entry.options or {}).get("adb_update_enabled") is True)


def can_turn_off(box):
    return adb_allowed(box) or _supports(box.hass, linked_entity(box.hass, box.entry), "turn_off")


# ---- When was the TV last used -------------------------------------------------------------------

_AWAKE = re.compile(r"^[ \t]*mWakefulness=([A-Za-z]+)[ \t]*\r?$", re.M)
_WAKE = re.compile(r"^[ \t]*mLastWakeTime=(.*?)[ \t]*\r?$", re.M)
_USED = re.compile(r"^[ \t]*(?:mLastU|lastU)serActivityTime(?:NoChangeLights)?=(.*?)[ \t]*\r?$", re.M)
_STAMP = re.compile(r"([0-9]{1,15}) \((?:([0-9]{1,15}) ms ago|now)\)")
_CLOCK_MS = 2000


@dataclass(frozen=True)
class PowerReading:
    awake: bool
    woke_ago_ms: int
    used_after_wake_ms: int


def read_power(text):
    """Read `dumpsys power`, or None when any needed line is missing or not in a known form.

    Every line of a known name has to be readable. One that is not could be the one that tells
    somebody used the TV.
    """
    if not isinstance(text, str):
        return None
    awake, wakes, used = _AWAKE.findall(text), _WAKE.findall(text), _USED.findall(text)
    if len(awake) != 1 or len(wakes) != 1 or not used:
        return None
    stamps = []
    for value in (*wakes, *used):
        match = _STAMP.fullmatch(value)
        if match is None:
            return None
        stamps.append((int(match[1]), int(match[2] or 0)))
    # Each line names a moment and its age. Together they have to describe one and the same now.
    now = [at + ago for at, ago in stamps]
    if max(now) - min(now) > _CLOCK_MS:
        return None
    woke, woke_ago = stamps[0]
    return PowerReading(awake[0] == "Awake", woke_ago, max(at for at, _ in stamps[1:]) - woke)


@asynccontextmanager
async def _adb(box):
    if not adb_allowed(box):
        raise _Stay("ADB was turned off")
    options = box.entry.options or {}
    target = adb_updater.adb_target_from_entry(box.entry)
    key_kwargs = {"require_pub": False} if target.mode == adb_updater.ADB_MODE_WIRELESS else {}
    path, _ = await adb_updater.ensure_adb_key(
        box.hass, options.get("adb_key_path") or None, create=False, **key_kwargs
    )
    async with adb_remote.paused(box):
        if not adb_allowed(box):
            raise _Stay("ADB was turned off")
        dev = await adb_updater._connect_adb(
            box.hass,
            target.host,
            target.port,
            path,
            **adb_updater.wireless_kwargs(target),
        )
        try:
            yield dev
        finally:
            await adb_updater._close_adb(dev)


# ---- One TV --------------------------------------------------------------------------------------


@dataclass(eq=False)
class Wake:
    """One time this integration had to turn the TV on."""

    turn: int
    stream: str | None = None
    after: int = 0
    # The TV was seen off before it was turned on. Without that nothing turns it off again.
    seen_off: bool = False
    asked: float | None = None
    on: float | None = None
    card: str | None = None
    sent: asyncio.Event = field(default_factory=asyncio.Event)
    ended: bool = False
    app: str | None = None
    app_seq: int = 0
    entity_id: str | None = None


class _Stay(Exception):
    """The TV stays on, for this reason."""


class TvPower:
    """Turns one TV on and off. Nothing here survives a restart of Home Assistant."""

    def __init__(self, box):
        self.box = box
        self._turn = 0
        self._waking = None
        self._wake = None
        self._watch = None
        self._linked = None
        self._unlisten = None

    @callback
    def listen(self, entity_id=None):
        """Follow the TV's entity: Herald's own entities show at once that it went on or off."""
        if entity_id == self._linked:
            return
        if self._unlisten is not None:
            self._unlisten()
        self._linked, self._unlisten = entity_id, None
        if entity_id:
            self._unlisten = async_track_state_change_event(self.box.hass, [entity_id], self._linked_changed)

    @callback
    def _linked_changed(self, event):
        old, new = event.data["old_state"], event.data["new_state"]
        if (old and old.state) != (new and new.state):
            self.box.async_update_listeners()

    # -- on --

    def touched(self):
        """A Herald action uses this TV: whatever wanted to turn it off no longer may."""
        self._turn += 1
        self._drop("another Herald action used this TV")

    def options_updated(self):
        """Cancel a pending turn-off if power target or ADB permission changed."""
        wake = self._wake
        if wake is None:
            return
        if _data(self.box).get("edition") in ("tizen", "webos"):
            if linked_entity(self.box.hass, self.box.entry) != wake.entity_id:
                self._drop("TV power settings changed")
        elif not adb_allowed(self.box):
            self._drop("ADB was turned off")

    async def async_ready(self):
        """Turn the TV on when it is off. None when it was on already."""
        turn = self._turn
        if self._waking is None or self._waking.done():
            self._waking = self.box.hass.async_create_background_task(self._turn_on(turn), "herald tv power on")
        # A second press of an on/off key would turn the TV off again, so all callers share one try.
        wake = await asyncio.shield(self._waking)
        return wake if wake is None or wake.turn == turn else Wake(turn)

    def _loaded(self):
        return self.box.hass.data[DOMAIN]["boxes"].get(self.box.device_id) is self.box

    async def _answers(self):
        if not self._loaded():
            raise PowerError("TV unloaded")
        try:
            await self.box.probe_connection()
        except ApiError as exc:
            if exc.requires_reauth or not self._loaded():
                raise PowerError(exc.error) from None
            return False
        return True

    async def _turn_on(self, turn):
        box, hass = self.box, self.box.hass
        before = _data(box)
        answers = await self._answers()
        if answers:
            if is_on(box):
                return None
            before = _data(box)
        # Every event after this one belongs to the time since the TV was turned on.
        wake = Wake(turn, before.get("stream"), before.get("event_seq") or 0)
        if answers:
            wake.seen_off = before.get("screen_on") is False
            if wakes_itself(box) and wake.seen_off:
                return wake
        linked = linked_entity(hass, box.entry)
        wake.entity_id = linked
        launched = None
        deadline = time.monotonic() + WAIT
        while True:
            state = _state(hass, linked)
            running = not answers and state not in (None, STATE_UNAVAILABLE, STATE_UNKNOWN, *OFF_STATES)
            # The entity says the TV is on, only Herald is quiet: an on/off key would turn it off.
            if wake.asked is None and not running:
                wake.seen_off = wake.seen_off or state in OFF_STATES
                wake.asked = time.monotonic()
                await self._power(linked)
                deadline = time.monotonic() + WAIT
            if not answers and (launched is None or time.monotonic() - launched >= LG_LAUNCH_EVERY):
                if await self._open_herald():
                    launched = time.monotonic()
            answers = await self._answers()
            if answers and is_on(box):
                wake.on = time.monotonic()
                break
            if time.monotonic() >= deadline:
                if not answers:
                    raise PowerError(NO_ANSWER)
                # It answers but still looks off, so send the card and leave the rest alone.
                wake.seen_off = False
                break
            await asyncio.sleep(POLL)
        now = _data(box)
        restarted = now.get("stream") != wake.stream
        if restarted:
            wake.stream, wake.after = now.get("stream"), 0
        # Samsung and LG close Herald when the TV goes off. If it kept running, the TV may have been on
        # all along behind a broken connection. On Android the wake time over ADB settles that later.
        if wake.asked is None or not restarted and now.get("edition") in ("tizen", "webos"):
            wake.seen_off = False
        return wake

    async def _open_herald(self):
        if _data(self.box).get("edition") != "webos":
            return False
        return await self.box.hass.data[DOMAIN]["lg_wake"].async_wake_now(self.box.entry)

    async def _power(self, linked):
        """Ask for the TV once: through its entity, else with a packet to its network address."""
        hass = self.box.hass
        if _supports(hass, linked, "turn_on") and await self._command(linked, "turn_on"):
            return
        macs = _macs(hass, self.box.entry)
        if not macs or not await self._packets(macs):
            raise PowerError(NO_WAY_ON)

    async def _command(self, entity_id, command):
        """True when the entity took the command, or may have."""
        try:
            async with asyncio.timeout(COMMAND_LIMIT):
                await self.box.hass.services.async_call(
                    entity_id.split(".")[0], command, {"entity_id": entity_id}, blocking=True
                )
        except TimeoutError:
            return True
        except Exception as exc:  # another integration's errors must not end the call for other TVs
            _LOGGER.info("Herald on %s: the TV entity refused %s (%s)",
                         self.box.entry.title, command, type(exc).__name__)
            return False
        return True

    async def _packets(self, macs):
        hass = self.box.hass
        try:
            targets = sorted(str(ip) for ip in await network.async_get_ipv4_broadcast_addresses(hass))
        except Exception:
            _LOGGER.debug("No broadcast address for Wake-on-LAN", exc_info=True)
            return False
        sent = False
        for number in range(PACKETS):
            if number:
                await asyncio.sleep(PACKET_GAP)
            sent = await hass.async_add_executor_job(send_packets, macs, targets) or sent
        return sent

    # -- off after a card --

    def follow(self, wake, card):
        """Watch the card that is about to be sent and turn the TV off when it is over."""
        title = self.box.entry.title
        reason = None
        if wake is None:
            reason = "it was on already"
        elif wake.turn != self._turn:
            reason = "another Herald action used this TV"
        elif not wake.seen_off:
            reason = "Home Assistant did not see it off before"
        elif not can_turn_off(self.box):
            reason = "Herald has no way to turn it off"
        elif _data(self.box).get("edition") not in ("tizen", "webos") and not adb_allowed(self.box):
            reason = "only ADB can tell whether somebody used the remote"
        if reason:
            _LOGGER.info("Herald on %s: the TV stays on after the card (%s)", title, reason)
            return
        wake.card = card
        self._wake = wake
        self._watch = self.box.entry.async_create_background_task(
            self.box.hass, self._follow(wake), "herald tv power off"
        )

    def sending(self, card):
        """The card leaves for the TV now."""
        wake = self._wake
        if wake is None or wake.card != card or wake.sent.is_set():
            return
        if wake.on is None:
            # The TV turns itself on for this card. Somebody may have been quicker.
            if is_on(self.box):
                self._drop("it was turned on by somebody else")
                return
            wake.asked = time.monotonic()
        wake.sent.set()

    def delivered(self, card, ok):
        """The answer for this card is in. A card that failed must not turn anything off."""
        wake = self._wake
        if wake is not None and wake.card == card and not (ok and wake.sent.is_set()):
            self._drop("the card was not shown")

    def _drop(self, reason):
        watch, self._watch, self._wake = self._watch, None, None
        if watch is not None and not watch.done():
            watch.cancel()
            _LOGGER.info("Herald on %s: the TV stays on after the card (%s)", self.box.entry.title, reason)

    async def _follow(self, wake):
        title = self.box.entry.title
        try:
            await self._wait_and_turn_off(wake)
        except _Stay as reason:
            _LOGGER.info("Herald on %s: the TV stays on after the card (%s)", title, reason)
        except Exception as exc:  # a failed check is one more reason to leave the TV alone
            _LOGGER.info("Herald on %s: the TV stays on after the card (check failed: %s)",
                         title, type(exc).__name__)
        else:
            _LOGGER.info("Herald on %s: turned the TV off after the card", title)
        finally:
            if self._wake is wake:
                self._wake = self._watch = None

    async def _wait_and_turn_off(self, wake):
        async with asyncio.timeout(SEND_LIMIT):
            await wake.sent.wait()
        limit = time.monotonic() + SCREEN_LIMIT
        while wake.on is None:
            if await self._answers() and is_on(self.box):
                wake.on = time.monotonic()
            elif time.monotonic() >= limit:
                raise _Stay("it did not turn on for the card")
            else:
                await asyncio.sleep(1)
        await self._note_app(wake)
        limit = wake.on + CARD_LIMIT
        checking = False
        waiting = "the card did not end"
        while True:
            try:
                await self._read_events(wake)
                if wake.ended:
                    if not checking:
                        checking = True
                        limit = time.monotonic() + OFF_LIMIT
                    waiting = await self._still_busy(wake)
                    if waiting is None:
                        await self._turn_off_unused(wake)
                        return
            except ApiError as exc:
                if exc.requires_reauth:
                    raise _Stay("the TV is not paired") from None
                waiting = "the TV did not answer"
            if time.monotonic() >= limit:
                raise _Stay(waiting)
            await asyncio.sleep(CHECK)

    async def _note_app(self, wake):
        """Remember the app in front right after the wake."""
        await asyncio.sleep(max(0, wake.on + SETTLE - time.monotonic()))
        while True:
            if await self._answers():
                if not is_on(self.box):
                    raise _Stay("it was turned off already")
                wake.app = self._app()
                wake.app_seq = _data(self.box).get("event_seq") or 0
                if wake.app is not None:
                    return
            if time.monotonic() >= wake.on + SETTLE_LIMIT:
                raise _Stay("the app on the screen is not known")
            await asyncio.sleep(POLL)

    def _tv(self):
        from .diagnostics import visible_tv  # imports lg_wake, which imports this module

        data = _data(self.box)
        tv = data.get("tv")
        return visible_tv(tv) if data.get("tv_state_v1") is True and isinstance(tv, dict) else {}

    def _app(self):
        app = self._tv().get("app")
        package = app.get("package") if isinstance(app, dict) else None
        return package if isinstance(package, str) and package and package != HERALD_APP else None

    async def _read_events(self, wake):
        batch = await self.box.request("GET", "events", after=wake.after, wait=0)
        if batch.get("stream") != wake.stream or batch.get("gap") is not False or batch.get("reset") is not False:
            raise _Stay("Herald restarted on the TV")
        for event in batch["events"]:
            self._judge(wake, event)
        wake.after = batch["seq"]

    @staticmethod
    def _judge(wake, event):
        kind, reason = event.get("type"), event.get("reason")
        later = event["seq"] > wake.app_seq
        if kind in BUTTON_EVENTS or kind == "card.ended" and reason in ("dismissed", "button"):
            raise _Stay("somebody pressed a button")
        if kind == "hud" and event.get("open") is not False:
            raise _Stay("the HUD was opened")
        if event.get("id") == wake.card:
            if kind == "card.ended" and reason not in ("expired", "capped"):
                raise _Stay("the card was closed early")
            if kind == "card.skipped" and reason == "screen_off":
                raise _Stay("it did not turn on for the card")
            wake.ended = wake.ended or kind in ("card.ended", "card.skipped")
        if kind == "card.shown" and event.get("id") != wake.card:
            raise _Stay("another card was shown")
        if kind == "screen" and later:
            raise _Stay("the screen was turned off or on")
        if kind == "tv.app" and later and event.get("package") not in (None, wake.app):
            raise _Stay("another app was opened")
        if kind == "tv.media" and event.get("active") is not False and event.get("state") not in NOT_PLAYING:
            raise _Stay("something is playing")

    async def _still_busy(self, wake):
        """None when nothing happens on the TV any more, a reason to look again later otherwise."""
        info = await self.box.request("GET", "info")
        await self.box.probe_connection()
        data = _data(self.box)
        if data.get("stream") != wake.stream:
            raise _Stay("Herald restarted on the TV")
        if not is_on(self.box):
            raise _Stay("it was turned off already")
        activity = [data.get(key) for key in ("hud_open", "sound_playing", "audio_busy")]
        busy = info.get("busy")
        if not isinstance(busy, bool):
            busy = data.get("cards_queued") != 0 or any(value is not False for value in activity)
        if busy or data.get("cards_visible") != 0 or any(activity):
            return "Herald was still showing or playing something"
        tv = self._tv()
        media = tv.get("media")
        if media is not None and (not isinstance(media, dict) or media.get("state") not in NOT_PLAYING):
            raise _Stay("something is playing")
        app = self._app()
        if app is None:
            return "the app on the screen is not known"
        if app != wake.app:
            raise _Stay("another app was opened")
        if data.get("edition") == "webos":
            # LG does not say what plays. Only its Home screen is sure to play nothing.
            linked_id = linked_entity(self.box.hass, self.box.entry)
            if not linked_id or linked_id != wake.entity_id:
                raise _Stay("TV power settings changed")
            linked = _state(self.box.hass, linked_id)
            if app != LG_HOME or linked in ("playing", "paused", "buffering"):
                raise _Stay("an app is open")
        elif tv.get("notification_listener_connected") is not True:
            raise _Stay("Herald can’t see whether something is playing")
        return None

    async def _turn_off_unused(self, wake):
        if _data(self.box).get("edition") in ("tizen", "webos"):
            linked = linked_entity(self.box.hass, self.box.entry)
            if not linked or linked != wake.entity_id:
                raise _Stay("TV power settings changed")
            if not _supports(self.box.hass, linked, "turn_off") or not await self._command(linked, "turn_off"):
                raise _Stay("its TV entity did not turn it off")
            return
        if not adb_allowed(self.box):
            raise _Stay("ADB was turned off")
        try:
            async with asyncio.timeout(ADB_LIMIT), _adb(self.box) as dev:
                before = time.monotonic()
                text = await dev.shell("dumpsys power", read_timeout_s=10.0)
                after = time.monotonic()
                self._check_unused(wake, read_power(text), before, after)
                if not adb_allowed(self.box):
                    raise _Stay("ADB was turned off")
                await dev.shell(SLEEP_COMMAND, read_timeout_s=10.0)
        except _Stay:
            raise
        except Exception as exc:
            raise _Stay(f"ADB did not answer ({type(exc).__name__})") from None

    @staticmethod
    def _check_unused(wake, reading, before, after):
        if reading is None or after - before > DUMP_LIMIT:
            raise _Stay("ADB could not tell whether somebody used the remote")
        if not reading.awake:
            raise _Stay("it was turned off already")
        ago = reading.woke_ago_ms / 1000
        if after - ago < wake.asked - SLACK or before - ago > wake.on + SLACK:
            raise _Stay("somebody else turned it on")
        if reading.used_after_wake_ms > USED_AFTER_MS:
            raise _Stay("somebody used the remote")


def send_packets(macs, targets):
    """One Wake-on-LAN packet to each address on each network. Runs in a worker thread."""
    sent = False
    with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as sock:
        sock.setsockopt(socket.SOL_SOCKET, socket.SO_BROADCAST, 1)
        for mac in macs:
            packet = b"\xff" * 6 + bytes.fromhex(mac.replace(":", "")) * 16
            for target in targets:
                try:
                    sock.sendto(packet, (target, 9))
                    sent = True
                except OSError:
                    _LOGGER.debug("Wake-on-LAN packet could not be sent", exc_info=True)
    return sent


# ---- For the actions and the media player --------------------------------------------------------


def touched(boxes):
    for box in boxes:
        if (power := getattr(box, "power", None)) is not None:
            power.touched()


def outgoing(box, body):
    """The last stop before a card or monitor leaves. An older TV app does not know `wake`."""
    if (power := getattr(box, "power", None)) is not None:
        power.sending(body.get("id"))
    if "wake" in body and _data(box).get("screen_wake_v1") is not True:
        return {k: v for k, v in body.items() if k != "wake"}
    return body


async def async_turn_on(box):
    touched([box])
    wake = await box.power.async_ready()
    if wake is None or wake.on is not None or not wakes_itself(box):
        return
    try:
        await box.request("POST", "tv/media", {"command": "wake"})
    except ApiError as exc:
        raise PowerError(exc.error) from None


async def async_turn_off(box):
    touched([box])
    linked = linked_entity(box.hass, box.entry)
    # An on/off key would turn a TV that is off already on.
    if not is_on(box) if await box.power._answers() else _state(box.hass, linked) in OFF_STATES:
        return
    if adb_allowed(box):
        try:
            async with asyncio.timeout(ADB_LIMIT), _adb(box) as dev:
                await dev.shell(SLEEP_COMMAND, read_timeout_s=10.0)
            return
        except Exception as exc:
            if not _supports(box.hass, linked, "turn_off"):
                detail = (
                    exc.message
                    if isinstance(exc, adb_updater.AdbUpdateError)
                    else (
                        "ADB did not answer in time"
                        if adb_updater.adb_target_from_entry(box.entry).mode == adb_updater.ADB_MODE_WIRELESS
                        else (str(exc) or "ADB did not answer in time")
                    )
                )
                raise PowerError(detail) from None
    if not _supports(box.hass, linked, "turn_off"):
        raise PowerError(NO_WAY_OFF)
    if not await box.power._command(linked, "turn_off"):
        raise PowerError("The TV entity did not turn the TV off")
