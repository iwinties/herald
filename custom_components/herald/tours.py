"""TV-scoped HA camera tours. Store entity references only, bind live sources on explicit Start."""

import asyncio
from contextlib import AsyncExitStack
from copy import deepcopy
from hashlib import sha256
import json
import re
import secrets

from homeassistant.exceptions import HomeAssistantError, ServiceValidationError

from . import allowances, push_stream, viewing, webos_playback, webrtc
from .const import DOMAIN
from .tour_catalog import COLLECTION, TOUR_ACTIONS as ACTIONS, TourError, collection, validate

KEY = re.compile(r"[A-Za-z0-9_-][A-Za-z0-9_.-]{0,63}")


def _state(reply):
    """Validate a receiver reply before treating a mutation as confirmed. Never forward its catalog."""
    from .services import Failure

    if not isinstance(reply, dict) or reply.get("ok") is not True:
        raise Failure("check", "Tour status unavailable")
    if reply.get("reason") == "privacy":
        raise Failure("check", "privacy", 409)
    revision, items = reply.get("revision"), reply.get("items")
    active, state = reply.get("active"), reply.get("state")
    if (type(revision) is not int or not 0 <= revision <= 2**31 - 1
            or not isinstance(items, list) or len(items) > 8
            or not isinstance(active, str) or active and not KEY.fullmatch(active)
            or state not in ("idle", "running", "paused", "manual")
            or (state == "idle") != (not active)):
        raise Failure("check", "Tour status unavailable")
    ids = set()
    for item in items:
        key = item.get("id") if isinstance(item, dict) else None
        if not isinstance(key, str) or not KEY.fullmatch(key) or key in ids:
            raise Failure("check", "Tour status unavailable")
        ids.add(key)
    return active, state, ids


def _removed_only(before, after):
    remaining = iter(before)
    return all(any(old == item for old in remaining) for item in after)


def _playback_policy(box):
    """Snapshot the per-TV playback policy and capabilities used to prepare a tour."""
    return (
        webos_playback.effective_mode(box),
        webos_playback.adaptive_enabled(getattr(box, "entry", None))
        if webos_playback.is_webos_box(box)
        else False,
        webrtc.schemes_of([box]),
        webrtc.transports_of([box]),
    )


class Tours:
    def __init__(self, box):
        self.box = box
        self.lock = asyncio.Lock()
        self.closed = False
        self._written = None
        self._wire = ""
        self._rtc = []
        self._push = []

    @property
    def guest(self):
        return (self.box.data or {}).get("viewing_mode") == "guest"

    @property
    def supported(self):
        return (self.box.data or {}).get("tours_v1") is True

    @property
    def paid(self):
        return (self.box.data or {}).get("pro") is True

    def snapshot(self):
        book = collection(self.box.entry.options)
        if self.guest:
            book["items"] = []
        return book

    def internal_update(self):
        written, self._written = self._written, None
        return written is not None and written == self.box.entry.options

    def _current(self):
        box = self.box
        return (not self.closed and not box.auth_failed and not box.webrtc_closed
                and box.hass.data[DOMAIN]["boxes"].get(box.device_id) is box)

    def _prefix(self, key):
        # Distinguish both catalogs, successive starts and different HA integrations on the TV.
        name = self.box.entry.entry_id + "\0" + key
        return "ha_" + sha256(name.encode()).hexdigest()[:24] + "_"

    def _owns(self, wire, key):
        return (len(wire) == 44 and wire.startswith(self._prefix(key))
                and re.fullmatch("[0-9a-f]{16}", wire[-16:]) is not None)

    def _retire(self):
        webrtc.handle_retired(self.box, {"tokens": self._rtc})
        push_stream.handle_retired(self.box, {"tokens": self._push})
        self._wire, self._rtc, self._push = "", [], []

    async def _read(self):
        from .services import Failure, request

        if not self._current():
            raise Failure("check", "Tour status unavailable")
        if not self.supported:
            raise Failure("check", "Update this TV to use saved tours", 404)
        try:
            limits = await allowances.checked(self.box, live=True)
        except allowances.RefreshRequired:
            raise Failure("check", allowances.REFRESH) from None
        if not self.supported or not limits.advertised or not self._current():
            raise Failure("check", allowances.REFRESH)
        if self.guest:
            raise Failure("check", "privacy", 409)
        status = _state(await request(self.box, "check", "GET", "tours"))
        if not self._current() or not self.supported:
            raise Failure("check", allowances.REFRESH)
        if self._wire and status[0] != self._wire:
            self._retire()
        return status

    async def save(self, revision, items):
        """Commit a single compare-and-swap. Never revive or overwrite an edited tour."""
        from .services import Failure, check_camera

        if self.lock.locked():
            raise TourError("tour_busy")
        async with self.lock:
            entry = self.box.entry
            old = collection(entry.options)
            if type(revision) is not int or revision != old["revision"]:
                raise TourError("tour_conflict")
            book = validate({"v": 1, "revision": revision + 1, "items": deepcopy(items)})
            new = book["items"]
            unchanged = _removed_only(old["items"], new)
            try:
                active, _, saved = await self._read()
                if self.guest:
                    raise TourError("tour_denied")
                if not unchanged and not self.paid:
                    raise TourError("tour_locked")
                if new == old["items"]:
                    return old
                before = {item["id"]: item for item in old["items"]}
                for item in new:
                    if before.get(item["id"], {}).get("feeds") == item["feeds"]:
                        continue
                    for entity in item["feeds"]:
                        await check_camera(self.box.hass, entity, getattr(entry, "created_by", None))
                        if self.box.hass.states.get(entity) is None:
                            raise TourError("tour_missing")
                if active and active not in saved and any(
                        self._owns(active, key) and item not in new for key, item in before.items()):
                    await self._send(active, "stop")
            except Failure as exc:
                raise TourError("tour_denied" if exc.reply["error"] == "privacy" else "tour_unavailable") from None
            except ServiceValidationError:
                raise TourError("tour_denied") from None
            if not self._current() or not self.supported or self.guest:
                raise TourError("tour_unavailable")
            if not unchanged and not self.paid:
                raise TourError("tour_locked")
            if old != collection(entry.options):
                raise TourError("tour_conflict")
            # A separate settings change may have committed while the TV was responding.
            self._written = {**entry.options, COLLECTION: deepcopy(book)}
            self.box.hass.config_entries.async_update_entry(entry, options=self._written)
            return book

    async def preflight(self, key, action, local, book):
        from .services import Failure

        active, state, saved = await self._read()
        if self.guest:
            raise Failure("check", "privacy", 409)
        if not self.paid and action != "stop" and not (action in ("next", "previous") and state == "manual"):
            raise Failure("check", "herald pro required", 402)
        if local:
            if action == "start":
                if active and (active in saved or not any(self._owns(active, t["id"]) for t in book["items"])):
                    raise Failure("check", "tour conflict", 409)
                wire = self._prefix(key) + secrets.token_hex(8)
                if wire in saved:
                    raise Failure("check", "tour conflict", 409)
            elif active in saved or not self._owns(active, key):
                raise Failure("check", "tour inactive", 409)
            else:
                wire = active
        else:
            if key not in saved:
                raise Failure("check", "unknown tour", 404)
            if action == "start" and active and active not in saved:
                raise Failure("check", "tour conflict", 409)
            wire = key
        if (action != "start" and wire != active or action == "pause" and state != "running"
                or action == "resume" and state != "paused"):
            raise Failure("check", "tour inactive", 409)
        return wire

    async def _send(self, wire, action, monitor=None):
        from .services import Failure, request

        body = {"id": wire, "action": action}
        outcome = "refused"
        posted = False
        try:
            if monitor is not None:
                body["monitor"] = webrtc.bind_monitor(self.box, monitor, transient=True)
                body["monitor"] = push_stream.bind_monitor(self.box, body["monitor"])
                if len(json.dumps(body).encode()) > 65536:
                    raise Failure("prepare", "body too large", 413)
            if not self._current() or self.guest:
                raise Failure("check", "Tour status unavailable")
            posted = True
            active, state, _ = _state(await request(self.box, "request", "POST", "tours/run", body))
            expect = {"pause": "paused", "resume": "running", "start": "running", "stop": "idle"}
            if (not self._current() or active != ("" if action == "stop" else wire)
                    or expect.get(action, state) != state):
                raise Failure("request", "Tour change not confirmed")
            if action in ("start", "stop"):
                self._retire()
            if monitor is not None:
                self._wire = wire
                self._rtc = webrtc.bound_tokens(body)
                self._push = push_stream.bound_tokens(body)
            outcome = "accepted"
            return {"ok": True, "state": state}
        except Failure as exc:
            if 400 <= exc.reply["status"] < 500:
                posted = False  # definitive refusal, no receiver-side work to undo
            raise
        except (webrtc.Full, push_stream.Full):
            raise Failure("prepare", "Camera connection limit reached") from None
        finally:
            # The bindings belong only to this attempt. Cancellation and ambiguous replies must
            # release them as well as ordinary refusals. Never repeat a start or manual step.
            if monitor is not None:
                webrtc.sent(self.box, body, outcome)
                push_stream.sent(self.box, body, outcome)
                if posted and outcome == "refused":
                    await self._stop_owned(wire)

    async def _stop_owned(self, wire):
        from .services import Failure, request

        if not wire or self.box.auth_failed:
            return
        try:
            async with asyncio.timeout(3):
                active, _, saved = _state(await request(self.box, "check", "GET", "tours"))
                # Only this random start ID can be rolled back. A concurrent replacement survives.
                if active == wire and active not in saved:
                    await request(self.box, "request", "POST", "tours/run", {"action": "stop", "id": wire})
                    self._retire()
        except (Failure, HomeAssistantError, TimeoutError, OSError):
            pass

    async def stop(self):
        """Best-effort, bounded shutdown of an HA-owned tour only. Always retire local brokers."""
        self.closed = True
        try:
            async with asyncio.timeout(5), self.lock:
                await self._stop_owned(self._wire)
        except TimeoutError:
            pass
        finally:
            self._retire()


async def run(hass, call, boxes, selected, data):
    """Check the entire selection before touching a camera. Report actual per-TV delivery results."""
    from .services import Failure, check_monitor_capacity, guarded, prepare_monitor

    key, action = data["tour_id"], data["action"]
    local = data.get("source", "home_assistant") == "home_assistant"
    managers = {device: box.tours for device, box in boxes.items()}
    books, entries, wires, monitors, policies = {}, {}, {}, {}, {}
    async with AsyncExitStack() as stack:
        # Stable lock order also serializes opposite-order fan-outs and edits during a start.
        for device in sorted(managers):
            await stack.enter_async_context(managers[device].lock)
        try:
            sources = set()
            if local:
                for device, manager in managers.items():
                    if manager.guest:
                        raise Failure("check", "privacy", 409)
                    book = books[device] = manager.snapshot()
                    item = next((t for t in book["items"] if t["id"] == key), None)
                    if item is None:
                        raise Failure("check", "unknown tour", 404)
                    entries[device] = item
                    sources.update(item["feeds"])
            await viewing.authorize(hass, call, boxes, selected, sources)
            for device, manager in managers.items():
                wires[device] = await manager.preflight(key, action, local, books.get(device))
            if local and action == "start":
                for device, entry in entries.items():
                    if any(hass.states.get(entity) is None for entity in entry["feeds"]):
                        raise Failure("prepare", "camera missing", 409)
                for device, box in boxes.items():
                    item = entries[device]
                    policies[device] = _playback_policy(box)
                    _, _, schemes, transports = policies[device]
                    try:
                        streams = await prepare_monitor(
                            hass,
                            item["feeds"],
                            call.context.user_id,
                            schemes, transports,
                            box=box,
                            mode=item["mode"],
                            wall_max=item.get("max"),
                            # The new wire ID is unique even when replacing a running tour.
                            monitor_id=managers[device]._wire,
                        )
                    except ServiceValidationError as exc:
                        await viewing.authorize(hass, call, boxes, selected, sources)
                        raise Failure("prepare", str(exc)) from None
                    monitors[device] = {
                        **{k: item[k] for k in ("mode", "interval", "preload", "start", "max") if k in item},
                        "id": wires[device], "title": item["name"], "streams": streams,
                    }
                # A slow camera lookup may race a permission change, unpair or new settings.
                await viewing.authorize(hass, call, boxes, selected, sources)
            for device, manager in managers.items():
                if (not manager._current() or manager.guest or not manager.supported
                        or local and manager.snapshot() != books[device]
                        or device in policies and _playback_policy(manager.box) != policies[device]):
                    raise Failure("check", "Tour settings changed. Refresh and try again", 409)
                if action in ("start", "resume", "pause") and not manager.paid:
                    raise Failure("check", "herald pro required", 402)
                if device in monitors:
                    # Other feeds may have opened while the remaining TVs were being prepared.
                    monitor = monitors[device]
                    try:
                        check_monitor_capacity(
                            manager.box, monitor["streams"], mode=monitor["mode"],
                            wall_max=monitor.get("max"), monitor_id=manager._wire,
                        )
                    except ServiceValidationError as exc:
                        raise Failure("prepare", str(exc)) from None
        except TourError:
            raise ServiceValidationError("Check the selected TVs’ camera tours") from None
        except Failure as exc:
            # No TV has been changed. Preserve the actual failing TV and mark the others skipped.
            return {target: exc.reply if target == device else Failure(
                "check", "Another selected TV could not run this tour").reply for target in managers}

        jobs = (guarded(manager._send(wires[device], action, monitors.get(device)))
                for device, manager in managers.items())
        return dict(zip(managers, await asyncio.gather(*jobs), strict=True))
