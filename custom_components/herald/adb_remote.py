"""Explicit, per-TV remote button observation. Android always keeps the press."""

from __future__ import annotations

import asyncio
from contextlib import asynccontextmanager
from dataclasses import dataclass
import hashlib
import re

from homeassistant.core import callback

from . import adb_updater, pro

OPTION = "adb_remote"
EVENT = "herald_adb_remote"
KEYS = frozenset({
    "KEY_RED", "KEY_GREEN", "KEY_YELLOW", "KEY_BLUE", "KEY_BACK", "KEY_MENU",
    "KEY_VOLUMEUP", "KEY_VOLUMEDOWN", "KEY_MUTE", "KEY_PLAYPAUSE",
    "KEY_PLAY", "KEY_PAUSE", "KEY_STOP", "KEY_NEXTSONG", "KEY_PREVIOUSSONG",
    "KEY_FASTFORWARD", "KEY_REWIND",
})
_NODE = re.compile(r"event[0-9]{1,3}")
_HEADER = re.compile(r"^add device [0-9]+: /dev/input/(\S+)\s*$", re.M)
_HOLD = 0.5
_EXPIRY = 10.0


@dataclass(frozen=True)
class Source:
    name: str
    identity: str
    keys: frozenset[str]


def sources(report: str) -> dict[str, Source]:
    """Parse capability metadata only. Refuse keyboards and ambiguous nodes."""
    if len(report) > 65536:
        return {}
    result = {}
    blocks = _HEADER.split(report)
    for node, block in zip(blocks[1::2], blocks[2::2], strict=True):
        if not _NODE.fullmatch(node):
            continue
        name = re.search(r'^\s*name:\s*"([^"\r\n]{1,100})"\s*$', block, re.M)
        labels = frozenset(re.findall(r"\bKEY_[A-Z0-9_]+\b", block))
        if not name or not labels & KEYS or not {"KEY_UP", "KEY_DOWN", "KEY_LEFT", "KEY_RIGHT"} <= labels:
            continue
        if any(len(label) == 5 and label[-1].isalpha() for label in labels):
            continue
        title = "".join(c for c in name[1] if c.isprintable()).strip()
        if not title or "keyboard" in title.casefold():
            continue
        if node in result:
            return {}
        identity = hashlib.sha256("\n".join([title, *sorted(labels)]).encode()).hexdigest()
        result[node] = Source(title, identity, labels & KEYS)
    return result


def eligible(box):
    data = getattr(box, "data", None)
    return (
        isinstance(data, dict) and box.last_update_success and pro.box_has_pro(box)
        and data.get("edition") in ("standard", "remote_shortcut", "play")
        and data.get("tv_control_v1") is True and not box.auth_failed
        and bool(box.entry.data.get("cert_sha256")) and bool(box.entry.data.get("host"))
    )


@asynccontextmanager
async def connection(box, host, port):
    path, _ = await adb_updater.ensure_adb_key(box.hass)
    if host != box.entry.data["host"] or not eligible(box):
        raise ValueError("remote eligibility changed")
    dev = await adb_updater._connect_adb(box.hass, host, port, path)
    try:
        yield dev
    finally:
        await adb_updater._close_adb(dev)


async def inventory(dev):
    # Strip the currently-held marker before capability metadata crosses the LAN.
    metadata = bytearray()
    async with asyncio.timeout(8):
        async for chunk in dev.streaming_shell("getevent -lp 2>/dev/null | tr -d '*'", decode=False):
            if len(metadata) + len(chunk) > 65536:
                return {}
            metadata.extend(chunk)
    return sources(metadata.decode("utf-8", "replace"))


async def discover(box, port):
    if not eligible(box) or type(port) is not int or not 1 <= port <= 65535:
        return {}
    async with connection(box, box.entry.data["host"], port) as dev:
        return await inventory(dev)


def command(node, keys):
    # Only the selected, fixed key names leave the TV. No keys from any other device.
    if not _NODE.fullmatch(node) or not keys or not set(keys) <= KEYS:
        raise ValueError("invalid remote")
    allowed = "|".join(sorted(set(keys)))
    return (
        f"timeout 1800 getevent -ql /dev/input/{node} 2>/dev/null | "
        "while read -r kind button edge extra; do "
        '[ "$kind" = EV_KEY ] && [ -z "$extra" ] || continue; '
        f'case "$button" in {allowed}) '
        'case "$edge" in DOWN|UP) echo "$button $edge";; esac;; esac; done'
    )


@dataclass(frozen=True)
class Selection:
    host: str
    port: int
    node: str
    identity: str
    keys: frozenset[str]


def selection(box):
    cfg = box.entry.options.get(OPTION)
    if not isinstance(cfg, dict) or not eligible(box) or box.data.get("screen_on") is not True:
        return None
    host, port, node = cfg.get("host"), cfg.get("port"), cfg.get("node")
    keys, identity = cfg.get("keys"), cfg.get("identity")
    if (
        host != box.entry.data["host"] or type(port) is not int or not 1 <= port <= 65535
        or not isinstance(node, str) or not _NODE.fullmatch(node)
        or not isinstance(identity, str) or not re.fullmatch(r"[0-9a-f]{64}", identity)
        or not isinstance(keys, list) or not 1 <= len(keys) <= len(KEYS)
        or not all(isinstance(k, str) and k in KEYS for k in keys)
    ):
        return None
    return Selection(host, port, node, identity, frozenset(keys))


class Gestures:
    """Each stream owns its timers. No synthetic release on connection loss."""

    def __init__(self, emit):
        self.emit = emit
        self.loop = asyncio.get_running_loop()
        self.held = {}
        self.long = set()

    def _hold(self, key):
        self.long.add(key)
        self.emit(key, "long_press_start")

    def _forget(self, key):
        self.held.pop(key, None)
        self.long.discard(key)

    def edge(self, key, edge):
        if edge == "DOWN":
            if key not in self.held:
                self.held[key] = (
                    self.loop.call_later(_HOLD, self._hold, key),
                    self.loop.call_later(_EXPIRY, self._forget, key),
                )
        elif key in self.held:
            start, expiry = self.held.pop(key)
            start.cancel()
            expiry.cancel()
            if self.loop.time() >= expiry.when():
                self.long.discard(key)
                return
            if key not in self.long and self.loop.time() >= start.when():
                self._hold(key)
            if key in self.long:
                self.long.remove(key)
                self.emit(key, "long_press_end")
            else:
                self.emit(key, "single_press")

    def close(self):
        for timers in self.held.values():
            for timer in timers:
                timer.cancel()
        self.held.clear()
        self.long.clear()


async def edges(dev, selected):
    # ADB packet boundaries can split one line or combine many lines.
    buffer = b""
    async for chunk in dev.streaming_shell(
        command(selected.node, selected.keys),
        transport_timeout_s=1810, read_timeout_s=1810, decode=False,
    ):
        if len(chunk) > 65536:
            raise ValueError("oversized remote packet")
        *lines, buffer = (buffer + chunk).split(b"\n")
        if len(buffer) > 48:
            raise ValueError("oversized remote edge")
        for line in lines:
            pair = line.rstrip(b"\r").split(b" ")
            if len(pair) != 2 or len(line) > 48 or pair[1] not in (b"DOWN", b"UP"):
                raise ValueError("unexpected remote edge")
            key = pair[0].decode("ascii")
            if key not in selected.keys:
                raise ValueError("unexpected remote button")
            yield key, pair[1].decode("ascii")


class Monitor:
    def __init__(self, box):
        self.box = box
        self.selected = None
        self.task = None
        self.closed = False

    @callback
    def refresh(self):
        new = selection(self.box)
        if self.closed or self.selected == new:
            return
        self.selected = new
        if self.task:
            self.task.cancel()
            self.task = None
        if new:
            self.task = self.box.entry.async_create_background_task(
                self.box.hass, self._run(new), "Herald ADB remote buttons"
            )

    @callback
    def stop(self):
        self.closed = True
        self.selected = None
        if self.task:
            self.task.cancel()

    async def _run(self, selected):
        box = self.box

        def current():
            return self.selected is selected and selection(box) == selected

        def emit(key, gesture):
            if current():
                box.hass.bus.async_fire(EVENT, {
                    "device_id": box.device_id, "entry_id": box.entry.entry_id,
                    "key": key[4:].lower(), "gesture": gesture,
                })

        delay = 2
        while current():
            try:
                async with connection(box, selected.host, selected.port) as dev:
                    remote = (await inventory(dev)).get(selected.node)
                    if (remote and remote.identity == selected.identity
                            and selected.keys <= remote.keys and current()):
                        gestures = Gestures(emit)
                        try:
                            async for key, edge in edges(dev, selected):
                                if not current():
                                    return
                                delay = 2
                                gestures.edge(key, edge)
                        finally:
                            gestures.close()
            except Exception:
                # No device output or auth details in logs. CancelledError propagates.
                pass
            await asyncio.sleep(delay)
            delay = min(60, delay * 2)


def setup(box):
    monitor = Monitor(box)
    box.entry.async_on_unload(box.async_add_listener(monitor.refresh))
    box.entry.async_on_unload(monitor.stop)
    monitor.refresh()
