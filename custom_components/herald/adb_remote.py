"""Explicit, per-TV remote button observation. Android always keeps the press."""

from __future__ import annotations

import asyncio
from collections.abc import Iterable, Mapping
from contextlib import asynccontextmanager
from dataclasses import dataclass
import hashlib
import logging
import re
import time

from homeassistant.core import callback

from . import adb_updater, pro

_LOGGER = logging.getLogger(__name__)

OPTION = "adb_remote"
EVENT = "herald_adb_remote"
KEY_LABELS: dict[str, str] = {
    "KEY_RED": "Red",
    "KEY_GREEN": "Green",
    "KEY_YELLOW": "Yellow",
    "KEY_BLUE": "Blue",
    "KEY_BACK": "Back",
    "KEY_MENU": "Menu",
    "KEY_EXIT": "Exit",
    "KEY_INFO": "Info",
    "KEY_AUDIO": "Audio",
    "KEY_SUBTITLE": "Subtitles",
    "KEY_CHANNELUP": "Channel up",
    "KEY_CHANNELDOWN": "Channel down",
    "KEY_LAST": "Previous channel",
    "KEY_TV": "TV",
    "KEY_EPG": "Guide (EPG)",
    "KEY_PROGRAM": "Program guide",
    "KEY_PVR": "Recordings",
    "KEY_FAVORITES": "Favorites",
    "KEY_BOOKMARKS": "Bookmarks",
    "KEY_OPTION": "Options",
    "KEY_APPSELECT": "Apps",
    "KEY_WWW": "Web",
    "KEY_SEARCH": "Search",
    "KEY_VOLUMEUP": "Volume up",
    "KEY_VOLUMEDOWN": "Volume down",
    "KEY_MUTE": "Mute",
    "KEY_PLAYPAUSE": "Play/pause",
    "KEY_PLAY": "Play",
    "KEY_PAUSE": "Pause",
    "KEY_PAUSECD": "Pause (media)",
    "KEY_STOP": "Stop",
    "KEY_STOPCD": "Stop (media)",
    "KEY_EJECTCD": "Eject",
    "KEY_SHUFFLE": "Shuffle",
    "KEY_RECORD": "Record",
    "KEY_NEXTSONG": "Next track",
    "KEY_PREVIOUSSONG": "Previous track",
    "KEY_FASTFORWARD": "Fast-forward",
    "KEY_REWIND": "Rewind",
}
KEYS = frozenset(KEY_LABELS)
MAX_REPORT_BYTES = 65536
MAX_SOURCES = 16
ADB_REMOTE_STATES = (
    "off",
    "paused_ineligible",
    "paused_screen_off",
    "paused_setup",
    "connecting",
    "listening",
    "error",
)
ADB_REMOTE_ERRORS = (
    "adb_auth_required",
    "adb_connect_failed",
    "adb_wireless_not_found",
    "invalid_adb_key",
    "source_missing",
    "source_changed",
    "stream_error",
)
_NODE = re.compile(r"event[0-9]{1,3}")
_IDENTITY = re.compile(r"[0-9a-f]{64}")
_HEADER = re.compile(r"^add device [0-9]+: /dev/input/(\S+)\s*$", re.M)
_HOLD = 0.5
_EXPIRY = 10.0
# A stream that ends cleanly after this long is the routine `timeout 1800` rollover.
_CLEAN_ROLLOVER_MIN_S = 60.0
# The button stream ends itself after 1800 s (`timeout 1800`); both limits leave it 10 s to do so.
STREAM_TRANSPORT_TIMEOUT_S = 1810
STREAM_READ_TIMEOUT_S = 1810
# Back off on wireless authorization failure so a revoked key does not repeatedly probe/crash adbd.
WIRELESS_AUTH_BACKOFF_S = 900


def key_slug(code: str) -> str:
    if not isinstance(code, str) or code not in KEYS:
        raise ValueError("invalid remote key")
    return code[4:].lower()


def _clean_title(raw: str) -> str:
    return "".join(c for c in raw if c.isprintable()).strip()


@dataclass(frozen=True)
class Source:
    name: str
    identity: str
    keys: frozenset[str]
    has_dpad: bool = False


@dataclass(frozen=True)
class Binding:
    node: str
    identity: str
    keys: frozenset[str]
    name: str = ""


@dataclass(frozen=True)
class Config:
    host: str
    port: int
    bindings: tuple[Binding, ...]
    mode: str = adb_updater.ADB_MODE_CLASSIC
    tls_guid: str | None = None

    @property
    def keys(self) -> frozenset[str]:
        return frozenset().union(*(b.keys for b in self.bindings))


@dataclass(frozen=True)
class DetectedButton:
    node: str
    name: str
    identity: str
    key: str


class AdbRemoteDetectError(Exception):
    """Structured error raised during press-to-detect ADB button discovery."""

    def __init__(self, code: str, message: str | None = None) -> None:
        super().__init__(message or code)
        self.code = code


def _parse_report(report: str) -> tuple[dict[str, Source], int]:
    """Parse capability metadata only. Refuse keyboards and ambiguous nodes.

    Also counts the keyboard-like nodes that offered a supported key, as a bare integer.
    """
    if len(report) > MAX_REPORT_BYTES:
        return {}, 0
    result: dict[str, Source] = {}
    skipped_keyboard = 0
    seen_nodes: set[str] = set()
    blocks = _HEADER.split(report)
    for node, block in zip(blocks[1::2], blocks[2::2], strict=True):
        if not _NODE.fullmatch(node):
            continue
        if node in seen_nodes:
            return {}, 0
        seen_nodes.add(node)
        name = re.search(r'^\s*name:\s*"([^"\r\n]{1,100})"\s*$', block, re.M)
        labels = frozenset(re.findall(r"\bKEY_[A-Z0-9_]+\b", block))
        if not name or not (labels & KEYS):
            continue
        if any(len(label) == 5 and label[-1].isalpha() for label in labels):
            skipped_keyboard += 1
            continue
        title = _clean_title(name[1])
        if not title:
            continue
        has_dpad = {"KEY_UP", "KEY_DOWN", "KEY_LEFT", "KEY_RIGHT"} <= labels
        # Multi-collection BLE remotes (e.g. "Google TV Remote Keyboard") get a Linux HID
        # "Keyboard" suffix even with no letter keys; keep rejecting non-D-pad keyboard nodes.
        if "keyboard" in title.casefold() and not has_dpad:
            skipped_keyboard += 1
            continue
        identity = hashlib.sha256("\n".join([title, *sorted(labels)]).encode()).hexdigest()
        result[node] = Source(title, identity, labels & KEYS, has_dpad=has_dpad)
        if len(result) > MAX_SOURCES:
            return {}, 0
    return result, skipped_keyboard


def sources(report: str) -> dict[str, Source]:
    """Parse capability metadata only. Refuse keyboards and ambiguous nodes."""
    return _parse_report(report)[0]


def inventory_stats(report: str) -> dict[str, int]:
    """Counts only: no device names, nodes or keys."""
    found, skipped = _parse_report(report)
    return {"eligible_sources": len(found), "skipped_keyboard_sources": skipped}


def eligible(box):
    data = getattr(box, "data", None)
    return (
        isinstance(data, dict) and box.last_update_success and pro.box_has_pro(box)
        and data.get("edition") in ("standard", "remote_shortcut", "play")
        and data.get("tv_control_v1") is True and not box.auth_failed
        and bool(box.entry.data.get("cert_sha256")) and bool(box.entry.data.get("host"))
    )


@asynccontextmanager
async def paused(box):
    """Free the ADB connection that the remote buttons hold. Some TVs, such as Fire TV, accept only one."""
    monitor = getattr(box, "adb_remote", None)
    if monitor is not None and hasattr(monitor, "suspend"):
        async with monitor.suspend():
            yield
    else:
        yield


@asynccontextmanager
async def connection(
    box,
    host,
    port,
    *,
    mode: str = adb_updater.ADB_MODE_CLASSIC,
    tls_port: int | None = None,
    tls_guid: str | None = None,
    retry_after_pair: bool = False,
):
    eff_mode = adb_updater.normalize_adb_mode(mode)
    if eff_mode == adb_updater.ADB_MODE_WIRELESS:
        options = getattr(box.entry, "options", None) or {}
        path, _ = await adb_updater.ensure_adb_key(
            box.hass, options.get("adb_key_path") or None, require_pub=False
        )
    else:
        # Classic remote monitoring always uses Herald's default key for backward compatibility.
        path, _ = await adb_updater.ensure_adb_key(box.hass)
    if host != box.entry.data["host"] or not eligible(box):
        raise ValueError("remote eligibility changed")
    if eff_mode == adb_updater.ADB_MODE_WIRELESS:
        eff_tls_port = (
            tls_port
            if tls_port is not None
            else (port if type(port) is int and 1 <= port <= 65535 else None)
        )
        eff_guid = tls_guid or adb_updater.adb_target_from_entry(box.entry).tls_guid
        dev = await adb_updater._connect_adb(
            box.hass,
            host,
            0,
            path,
            mode=adb_updater.ADB_MODE_WIRELESS,
            tls_port=eff_tls_port,
            tls_guid=eff_guid,
            retry_after_pair=retry_after_pair,
        )
    else:
        dev = await adb_updater._connect_adb(box.hass, host, port, path)
    try:
        yield dev
    finally:
        await adb_updater._close_adb(dev)


async def _inventory_with_stats(dev) -> tuple[dict[str, Source], int]:
    # Strip the currently-held marker before capability metadata crosses the LAN.
    metadata = bytearray()
    async with asyncio.timeout(8):
        async for chunk in dev.streaming_shell("getevent -lp 2>/dev/null | tr -d '*'", decode=False):
            if len(metadata) + len(chunk) > MAX_REPORT_BYTES:
                return {}, 0
            metadata.extend(chunk)
    return _parse_report(metadata.decode("utf-8", "replace"))


async def inventory(dev):
    return (await _inventory_with_stats(dev))[0]


def _valid_port_for_mode(port, mode: str) -> bool:
    if mode == adb_updater.ADB_MODE_WIRELESS:
        return port is None or (type(port) is int and 0 <= port <= 65535)
    return type(port) is int and 1 <= port <= 65535


async def discover(
    box,
    port,
    *,
    mode: str = adb_updater.ADB_MODE_CLASSIC,
    tls_guid: str | None = None,
    retry_after_pair: bool = False,
):
    eff_mode = adb_updater.normalize_adb_mode(mode)
    if not eligible(box) or not _valid_port_for_mode(port, eff_mode):
        return {}
    tls_port = port if eff_mode == adb_updater.ADB_MODE_WIRELESS and type(port) is int and port > 0 else None
    async with paused(box):
        async with connection(
            box,
            box.entry.data["host"],
            port or 0,
            mode=eff_mode,
            tls_port=tls_port,
            tls_guid=tls_guid,
            retry_after_pair=retry_after_pair,
        ) as dev:
            return await inventory(dev)


def _validate_bindings(bindings: Iterable[Binding]) -> tuple[Binding, ...]:
    if isinstance(bindings, (str, bytes)):
        raise ValueError("invalid remote")
    try:
        raw = list(bindings)
    except TypeError as exc:
        raise ValueError("invalid remote") from exc
    if not 1 <= len(raw) <= MAX_SOURCES:
        raise ValueError("invalid remote")
    seen_nodes: set[str] = set()
    seen_keys: set[str] = set()
    validated: list[Binding] = []
    for item in raw:
        if not isinstance(item, Binding):
            raise ValueError("invalid remote")
        if (
            not isinstance(item.node, str)
            or not _NODE.fullmatch(item.node)
            or item.node in seen_nodes
            or not isinstance(item.identity, str)
            or not _IDENTITY.fullmatch(item.identity)
            or not isinstance(item.name, str)
        ):
            raise ValueError("invalid remote")
        clean_name = _clean_title(item.name)
        if len(clean_name) > 100:
            raise ValueError("invalid remote")
        if isinstance(item.keys, (str, bytes)):
            raise ValueError("invalid remote")
        try:
            key_set = frozenset(item.keys)
        except TypeError as exc:
            raise ValueError("invalid remote") from exc
        if (
            not 1 <= len(key_set) <= len(KEYS)
            or not all(isinstance(k, str) and k in KEYS for k in key_set)
            or bool(seen_keys & key_set)
        ):
            raise ValueError("invalid remote")
        seen_nodes.add(item.node)
        seen_keys.update(key_set)
        validated.append(Binding(item.node, item.identity, key_set, clean_name))
    validated.sort(key=lambda b: b.node)
    return tuple(validated)


def command(target, keys=None) -> str:
    # Only the selected, fixed key names leave the TV. No keys from any other device.
    if keys is not None:
        if (
            not isinstance(target, str)
            or not _NODE.fullmatch(target)
            or isinstance(keys, (str, bytes))
            or not keys
        ):
            raise ValueError("invalid remote")
        try:
            key_set = frozenset(keys)
        except TypeError as exc:
            raise ValueError("invalid remote") from exc
        if not key_set or not all(isinstance(k, str) and k in KEYS for k in key_set):
            raise ValueError("invalid remote")
        bindings = (Binding(target, "0" * 64, key_set),)
    else:
        raw_bindings = target.bindings if isinstance(target, Config) else target
        bindings = _validate_bindings(raw_bindings)

    if len(bindings) == 1:
        b = bindings[0]
        allowed = "|".join(sorted(b.keys))
        return (
            f"timeout 1800 getevent -ql /dev/input/{b.node} 2>/dev/null | "
            "while read -r kind button edge extra; do "
            '[ "$kind" = EV_KEY ] && [ -z "$extra" ] || continue; '
            f'case "$button" in {allowed}) '
            'case "$edge" in DOWN|UP) echo "$button $edge";; esac;; esac; done'
        )
    branches = " ".join(
        f'/dev/input/{b.node}:) case "$button" in {"|".join(sorted(b.keys))}) '
        'case "$edge" in DOWN|UP) echo "$button $edge";; esac;; esac;;'
        for b in bindings
    )
    return (
        "timeout 1800 getevent -ql 2>/dev/null | "
        "while read -r dev kind button edge extra; do "
        '[ "$kind" = EV_KEY ] && [ -z "$extra" ] || continue; '
        f'case "$dev" in {branches} esac; done'
    )


def detect_command(found: Mapping[str, Source], timeout_s: int = 20) -> str:
    if (
        type(timeout_s) is not int
        or not 1 <= timeout_s <= 60
        or not isinstance(found, Mapping)
        or not 1 <= len(found) <= MAX_SOURCES
    ):
        raise ValueError("invalid remote")
    items: list[tuple[str, Source]] = []
    for node, src in sorted(found.items()):
        if (
            not isinstance(node, str)
            or not _NODE.fullmatch(node)
            or not isinstance(src, Source)
            or not src.keys
            or not all(isinstance(k, str) and k in KEYS for k in src.keys)
        ):
            raise ValueError("invalid remote")
        items.append((node, src))
    # Only a supported key name, or the fixed word UNSUPPORTED once the window closes after
    # some other press on a listed remote node, leaves the TV. Keyboards are never listed.
    if len(items) == 1:
        node, src = items[0]
        allowed = "|".join(sorted(src.keys))
        return (
            f"timeout {timeout_s} getevent -ql /dev/input/{node} 2>/dev/null | "
            "( saw=0; while read -r kind button edge extra; do "
            '[ "$kind" = EV_KEY ] && [ "$edge" = DOWN ] && [ -z "$extra" ] || continue; '
            f'case "$button" in {allowed}) echo "{node} $button"; saw=0; break;; '
            "*) saw=1;; esac; done; "
            'if [ "$saw" = 1 ]; then echo UNSUPPORTED; fi )'
        )
    branches = " ".join(
        f'/dev/input/{n}:) case "$button" in {"|".join(sorted(s.keys))}) '
        f'echo "{n} $button"; saw=0; break;; *) saw=1;; esac;;'
        for n, s in items
    )
    return (
        f"timeout {timeout_s} getevent -ql 2>/dev/null | "
        "( saw=0; while read -r dev kind button edge extra; do "
        '[ "$kind" = EV_KEY ] && [ "$edge" = DOWN ] && [ -z "$extra" ] || continue; '
        f'case "$dev" in {branches} esac; done; '
        'if [ "$saw" = 1 ]; then echo UNSUPPORTED; fi )'
    )


async def detect_button(
    box,
    port: int,
    timeout_s: int = 20,
    *,
    mode: str = adb_updater.ADB_MODE_CLASSIC,
    tls_guid: str | None = None,
) -> DetectedButton:
    eff_mode = adb_updater.normalize_adb_mode(mode)
    if (
        not eligible(box)
        or not _valid_port_for_mode(port, eff_mode)
        or type(timeout_s) is not int
        or not 1 <= timeout_s <= 60
    ):
        raise AdbRemoteDetectError("remote_unavailable")
    data = getattr(box, "data", None)
    if not isinstance(data, dict) or data.get("screen_on") is not True:
        raise AdbRemoteDetectError("tv_screen_off")
    host = box.entry.data["host"]
    tls_port = port if eff_mode == adb_updater.ADB_MODE_WIRELESS and type(port) is int and port > 0 else None
    async with paused(box):
        try:
            async with connection(
                box,
                host,
                port or 0,
                mode=eff_mode,
                tls_port=tls_port,
                tls_guid=tls_guid,
            ) as dev:
                found = await inventory(dev)
                if not found:
                    raise AdbRemoteDetectError("remote_unavailable")
                script = detect_command(found, timeout_s)
                buffer = b""
                try:
                    async with asyncio.timeout(timeout_s + 5):
                        async for chunk in dev.streaming_shell(
                            script,
                            transport_timeout_s=timeout_s + 10,
                            read_timeout_s=timeout_s + 10,
                            decode=False,
                        ):
                            if len(chunk) > 4096:
                                raise AdbRemoteDetectError("remote_unavailable")
                            *lines, buffer = (buffer + chunk).split(b"\n")
                            if len(buffer) > 64:
                                raise AdbRemoteDetectError("remote_unavailable")
                            for line in lines:
                                if len(line) > 64:
                                    raise AdbRemoteDetectError("remote_unavailable")
                                stripped = line.rstrip(b"\r")
                                if stripped == b"UNSUPPORTED":
                                    raise AdbRemoteDetectError("unsupported_adb_button")
                                parts = stripped.split(b" ")
                                if len(parts) != 2:
                                    raise AdbRemoteDetectError("remote_unavailable")
                                try:
                                    node = parts[0].decode("ascii")
                                    key = parts[1].decode("ascii")
                                except UnicodeDecodeError:
                                    raise AdbRemoteDetectError("remote_unavailable") from None
                                src = found.get(node)
                                if src is None or key not in src.keys:
                                    raise AdbRemoteDetectError("remote_unavailable")
                                return DetectedButton(node, src.name, src.identity, key)
                except TimeoutError:
                    raise AdbRemoteDetectError("no_adb_button") from None
                raise AdbRemoteDetectError("no_adb_button")
        except OSError:
            raise AdbRemoteDetectError("adb_connect_failed") from None
        except ValueError:
            raise AdbRemoteDetectError("remote_unavailable") from None


def configured(box) -> Config | None:
    options = getattr(box.entry, "options", None)
    cfg = options.get(OPTION) if isinstance(options, Mapping) else None
    if not isinstance(cfg, dict):
        return None
    host = cfg.get("host")
    port = cfg.get("port")
    raw_mode = cfg.get("mode")
    if raw_mode is None:
        mode = adb_updater.ADB_MODE_CLASSIC
    elif raw_mode in adb_updater.ADB_MODES:
        mode = raw_mode
    else:
        return None
    entry_host = box.entry.data.get("host")
    valid_port = (
        type(port) is int and (0 <= port <= 65535 if mode == adb_updater.ADB_MODE_WIRELESS else 1 <= port <= 65535)
    )
    if (
        not isinstance(host, str)
        or not host
        or host != entry_host
        or not valid_port
    ):
        return None
    if mode == adb_updater.ADB_MODE_WIRELESS:
        # Top-level adb_tls_guid and adb_tls_port are the single canonical wireless identity per TV.
        top_guid = options.get("adb_tls_guid") if isinstance(options, Mapping) else None
        raw_guid = top_guid if isinstance(top_guid, str) and top_guid.strip() else cfg.get("tls_guid")
        tls_guid = raw_guid.strip() if isinstance(raw_guid, str) and raw_guid.strip() else None
        top_port = (
            adb_updater.parse_optional_port(options.get("adb_tls_port"))
            if isinstance(options, Mapping)
            else None
        )
        effective_port = top_port if top_port is not None else (port if port > 0 else 0)
    else:
        tls_guid = None
        effective_port = port
    if "bindings" in cfg:
        raw_rows = cfg["bindings"]
        if not isinstance(raw_rows, list) or not 1 <= len(raw_rows) <= MAX_SOURCES:
            return None
    else:
        row: dict = {
            "node": cfg.get("node"),
            "identity": cfg.get("identity"),
            "keys": cfg.get("keys"),
        }
        if "name" in cfg:
            row["name"] = cfg["name"]
        raw_rows = [row]

    seen_nodes: set[str] = set()
    seen_keys: set[str] = set()
    parsed: list[Binding] = []
    for row in raw_rows:
        if not isinstance(row, dict):
            return None
        node = row.get("node")
        identity = row.get("identity")
        keys = row.get("keys")
        raw_name = row["name"] if "name" in row else ""
        if not isinstance(raw_name, str):
            return None
        clean_name = _clean_title(raw_name)
        if (
            len(clean_name) > 100
            or not isinstance(node, str)
            or not _NODE.fullmatch(node)
            or node in seen_nodes
            or not isinstance(identity, str)
            or not _IDENTITY.fullmatch(identity)
            or not isinstance(keys, list)
            or not 1 <= len(keys) <= len(KEYS)
            or not all(isinstance(k, str) and k in KEYS for k in keys)
        ):
            return None
        key_set = frozenset(keys)
        if seen_keys & key_set:
            return None
        seen_nodes.add(node)
        seen_keys.update(key_set)
        parsed.append(Binding(node, identity, key_set, clean_name))
    parsed.sort(key=lambda b: b.node)
    return Config(host, effective_port, tuple(parsed), mode=mode, tls_guid=tls_guid)


def selection(box) -> Config | None:
    if not eligible(box):
        return None
    data = getattr(box, "data", None)
    if not isinstance(data, dict) or data.get("screen_on") is not True:
        return None
    return configured(box)


def serialize_config(
    host: str,
    port: int,
    bindings: Iterable[Binding],
    *,
    mode: str = adb_updater.ADB_MODE_CLASSIC,
    tls_guid: str | None = None,
) -> dict:
    if mode not in adb_updater.ADB_MODES:
        raise ValueError("invalid remote config")
    valid_port = (
        type(port) is int and (0 <= port <= 65535 if mode == adb_updater.ADB_MODE_WIRELESS else 1 <= port <= 65535)
    )
    if not isinstance(host, str) or not host or not valid_port:
        raise ValueError("invalid remote config")
    sorted_bindings = _validate_bindings(bindings)
    result: dict = {
        "host": host,
        "port": 0 if mode == adb_updater.ADB_MODE_WIRELESS else port,
        "bindings": [
            {
                "node": b.node,
                "name": b.name,
                "identity": b.identity,
                "keys": sorted(b.keys),
            }
            for b in sorted_bindings
        ],
    }
    if mode == adb_updater.ADB_MODE_WIRELESS:
        # Wireless GUID and optional manual port are stored canonically at top-level entry options.
        result["mode"] = adb_updater.ADB_MODE_WIRELESS
    return result


def merge_detected_binding(
    bindings: Iterable[Binding], detected: DetectedButton
) -> tuple[Binding, ...]:
    if (
        not isinstance(detected, DetectedButton)
        or not isinstance(detected.node, str)
        or not _NODE.fullmatch(detected.node)
        or not isinstance(detected.identity, str)
        or not _IDENTITY.fullmatch(detected.identity)
        or not isinstance(detected.key, str)
        or detected.key not in KEYS
        or not isinstance(detected.name, str)
    ):
        raise ValueError("invalid detected button")
    det_name = _clean_title(detected.name)
    if len(det_name) > 100:
        raise ValueError("invalid detected button")
    others: list[Binding] = []
    merged_keys: set[str] = {detected.key}
    for b in bindings:
        if b.identity == detected.identity:
            merged_keys.update(b.keys)
        elif b.node == detected.node:
            continue
        else:
            remaining = b.keys - {detected.key}
            if remaining:
                others.append(Binding(b.node, b.identity, remaining, b.name))
    upserted = Binding(detected.node, detected.identity, frozenset(merged_keys), det_name)
    return _validate_bindings([*others, upserted])


def resolve_bindings(
    bindings: Iterable[Binding], inv: Mapping[str, Source]
) -> tuple[tuple[Binding, ...] | None, str | None]:
    """Match saved bindings against live inventory, relocating shifted nodes by unique identity."""
    validated = _validate_bindings(bindings)
    resolved: list[Binding] = []
    claimed_nodes: set[str] = set()
    pending: list[Binding] = []
    for b in validated:
        src = inv.get(b.node)
        if src is not None and src.identity == b.identity and b.keys <= src.keys:
            claimed_nodes.add(b.node)
            resolved.append(b)
        else:
            pending.append(b)
    missing = False
    changed = False
    for b in pending:
        same_id = [node for node, src in inv.items() if src.identity == b.identity]
        if len(same_id) == 1:
            target = same_id[0]
            src = inv[target]
            if target not in claimed_nodes and b.keys <= src.keys:
                claimed_nodes.add(target)
                resolved.append(Binding(target, b.identity, b.keys, src.name))
            else:
                changed = True
        elif len(same_id) > 1:
            changed = True
        elif b.node in inv:
            changed = True
        else:
            missing = True
    if missing:
        return None, "source_missing"
    if changed:
        return None, "source_changed"
    resolved.sort(key=lambda b: b.node)
    return tuple(resolved), None


def remove_keys_from_bindings(
    bindings: Iterable[Binding], keys_to_remove: Iterable[str]
) -> tuple[Binding, ...]:
    remove_set = frozenset(keys_to_remove)
    kept: list[Binding] = []
    for b in bindings:
        remaining = b.keys - remove_set
        if remaining:
            kept.append(Binding(b.node, b.identity, remaining, b.name))
    kept.sort(key=lambda b: b.node)
    return tuple(kept)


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


async def edges(dev, selected: Config):
    # ADB packet boundaries can split one line or combine many lines.
    buffer = b""
    allowed_keys = selected.keys
    async for chunk in dev.streaming_shell(
        command(selected),
        transport_timeout_s=STREAM_TRANSPORT_TIMEOUT_S, read_timeout_s=STREAM_READ_TIMEOUT_S, decode=False,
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
            if key not in allowed_keys:
                raise ValueError("unexpected remote button")
            yield key, pair[1].decode("ascii")


class Monitor:
    def __init__(self, box):
        self.box = box
        self.selected: Config | None = None
        self.task: asyncio.Task | None = None
        self.closed = False
        self._suspended = 0
        self.state: str = "off"
        self.last_error: str | None = None
        self.connects: int = 0
        self.reconnects: int = 0
        self.events_fired: int = 0
        self.peer_closed: int = 0
        self._connected_at: float | None = None
        self._last_event: tuple[str, str, float] | None = None
        self._skipped_keyboard_sources: int | None = None

    def _inactive_state(self) -> str:
        cfg = configured(self.box)
        if cfg is None:
            return "off"
        if self._suspended > 0:
            return "paused_setup"
        if not eligible(self.box):
            return "paused_ineligible"
        data = getattr(self.box, "data", None)
        if not isinstance(data, dict) or data.get("screen_on") is not True:
            return "paused_screen_off"
        return "off"

    @asynccontextmanager
    async def suspend(self):
        self._suspended += 1
        try:
            self.selected = None
            task = self.task
            self.task = None
            self._connected_at = None
            if not self.closed:
                self.state = "paused_setup" if configured(self.box) is not None else "off"
            if task is not None:
                task.cancel()
                await asyncio.gather(task, return_exceptions=True)
            yield
        finally:
            self._suspended = max(0, self._suspended - 1)
            self.refresh()

    @callback
    def refresh(self):
        if self.closed:
            return
        if self._suspended > 0:
            self.selected = None
            if self.task:
                self.task.cancel()
                self.task = None
            self._connected_at = None
            self.state = "paused_setup" if configured(self.box) is not None else "off"
            return
        new = selection(self.box)
        if new is None:
            self.selected = None
            if self.task:
                self.task.cancel()
                self.task = None
            self._connected_at = None
            self.state = self._inactive_state()
            return
        if self.selected == new and self.task is not None and not self.task.done():
            return
        self.selected = new
        if self.task:
            self.task.cancel()
            self.task = None
        self._connected_at = None
        self.state = "connecting"
        self.task = self.box.entry.async_create_background_task(
            self.box.hass, self._run(new), "Herald ADB remote buttons"
        )

    @callback
    def stop(self):
        self.closed = True
        self.selected = None
        self._connected_at = None
        self.state = "off"
        if self.task:
            self.task.cancel()
            self.task = None

    def status_snapshot(self) -> dict:
        cfg = configured(self.box)
        now = time.monotonic()
        snap: dict = {
            "configured": cfg is not None,
            "state": self.state if self.state in ADB_REMOTE_STATES else "off",
            "custom_port": bool(
                cfg
                and (
                    (cfg.mode == adb_updater.ADB_MODE_CLASSIC and cfg.port != 5555)
                    or (cfg.mode == adb_updater.ADB_MODE_WIRELESS and cfg.port != 0)
                )
            ),
            "source_count": len(cfg.bindings) if cfg else 0,
            "keys": sorted(key_slug(k) for k in cfg.keys) if cfg else [],
            "connects": self.connects,
            "reconnects": self.reconnects,
            "events_fired": self.events_fired,
            "peer_closed": self.peer_closed,
        }
        if cfg is not None:
            snap["connection_mode"] = cfg.mode
        adb_shell = adb_updater.adb_shell_version()
        if adb_shell is not None:
            snap["adb_shell"] = adb_shell
        if self.last_error is not None and self.last_error in ADB_REMOTE_ERRORS:
            snap["last_error"] = self.last_error
        if self._skipped_keyboard_sources is not None:
            snap["skipped_keyboard_sources"] = self._skipped_keyboard_sources
        if self.state == "listening" and self._connected_at is not None:
            snap["connected_age_s"] = max(0, int(now - self._connected_at))
        if self._last_event is not None:
            slug, gesture, ts = self._last_event
            snap["last_event"] = {
                "key": slug,
                "gesture": gesture,
                "age_s": max(0, int(now - ts)),
            }
        return snap

    async def _run(self, selected: Config):
        box = self.box

        def current() -> bool:
            return (
                not self.closed
                and self._suspended == 0
                and self.selected is selected
                and selection(box) == selected
            )

        def emit(key: str, gesture: str):
            if current():
                slug = key_slug(key)
                self.events_fired += 1
                self._last_event = (slug, gesture, time.monotonic())
                box.hass.bus.async_fire(EVENT, {
                    "device_id": box.device_id,
                    "entry_id": box.entry.entry_id,
                    "key": slug,
                    "gesture": gesture,
                })
                # A button bound in Button actions also runs its tile or action (PLAN-20261224-quick-controls-more).
                from . import remote_actions

                try:
                    remote_actions.dispatch_adb(box, slug, gesture)
                except Exception:
                    _LOGGER.warning("Herald on %s: an ADB button action failed", box.entry.title, exc_info=True)

        delay = 2
        while current():
            self.state = "connecting"
            self._connected_at = None
            try:
                tls_port = (
                    selected.port or None
                    if selected.mode == adb_updater.ADB_MODE_WIRELESS
                    else None
                )
                async with connection(
                    box,
                    selected.host,
                    selected.port,
                    mode=selected.mode,
                    tls_port=tls_port,
                    tls_guid=selected.tls_guid,
                ) as dev:
                    if not current():
                        return
                    inv, skipped_kb = await _inventory_with_stats(dev)
                    if not current():
                        return
                    self._skipped_keyboard_sources = skipped_kb
                    resolved, err = resolve_bindings(selected.bindings, inv)
                    if err is not None or resolved is None:
                        self.state = "error"
                        self.last_error = err or "source_missing"
                        self.reconnects += 1
                    else:
                        runtime_selected = Config(
                            selected.host,
                            selected.port,
                            resolved,
                            mode=selected.mode,
                            tls_guid=selected.tls_guid,
                        )
                        self.state = "listening"
                        self.last_error = None
                        self._connected_at = time.monotonic()
                        self.connects += 1
                        gestures = Gestures(emit)
                        try:
                            async for key, edge in edges(dev, runtime_selected):
                                if not current():
                                    return
                                delay = 2
                                gestures.edge(key, edge)
                        finally:
                            gestures.close()
                        if current():
                            # The stream ended without an error. After a healthy run this
                            # is the routine `timeout 1800` rollover: reconnect promptly.
                            started_at = self._connected_at
                            self._connected_at = None
                            self.reconnects += 1
                            if (
                                started_at is not None
                                and time.monotonic() - started_at >= _CLEAN_ROLLOVER_MIN_S
                            ):
                                self.state = "connecting"
                                self.last_error = None
                                delay = 2
                            else:
                                self.state = "error"
                                self.last_error = "stream_error"
            except adb_updater.AdbUpdateError as exc:
                if adb_updater.closed_by_peer(exc):
                    self.peer_closed += 1
                if current():
                    self._connected_at = None
                    self.state = "error"
                    self.last_error = (
                        exc.code
                        if exc.code in (
                            "adb_auth_required",
                            "adb_connect_failed",
                            "adb_wireless_not_found",
                            "invalid_adb_key",
                        )
                        else "adb_connect_failed"
                    )
                    self.reconnects += 1
            except Exception as exc:
                # No device output or auth details in logs. CancelledError propagates.
                if adb_updater.closed_by_peer(exc):
                    self.peer_closed += 1
                if current():
                    self._connected_at = None
                    self.state = "error"
                    self.last_error = "stream_error"
                    self.reconnects += 1
            if not current():
                return
            sleep_s = (
                max(delay, WIRELESS_AUTH_BACKOFF_S)
                if selected.mode == adb_updater.ADB_MODE_WIRELESS and self.last_error == "adb_auth_required"
                else delay
            )
            await asyncio.sleep(sleep_s)
            delay = min(60, delay * 2)


def setup(box):
    monitor = getattr(box, "adb_remote", None)
    if monitor is None:
        monitor = Monitor(box)
        box.adb_remote = monitor
    box.entry.async_on_unload(box.async_add_listener(monitor.refresh))
    box.entry.async_on_unload(monitor.stop)
    monitor.refresh()
    return monitor
