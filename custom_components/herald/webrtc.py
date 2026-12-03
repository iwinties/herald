"""WebRTC cameras brokered over the paired TV API (PLAN-20261201-webrtc-via-ha).

The TV cannot reach Home Assistant, so the TV announces an offer on its event stream
(video.offer), the integration fetches it from /v1/webrtc/<token>, hands it to the
camera and posts the answer and candidates back in order. Media flows camera -> TV.

A token (binding) lives until the TV retires it (video.retired), the TV refuses the request that
carried it with a 4xx reply, the entry unloads, or it is the least recently used binding without an
open session when the table is full. Nothing ambiguous (a lost reply, a cancelled request, an event
gap, a receiver restart) forgets a binding, so no out-of-date answer can erase one the TV still uses
(PLAN-20261201-camera-link-lifecycle). Each player the TV opens for a token is a numbered attempt: a
camera session belongs to one attempt and closes when that attempt closes or a newer one starts.

Bindings are saved (token -> camera) and restored at setup, so a TV still showing a camera after Home
Assistant restarts can open a new attempt for it; the startup reconcile with the TV's list settles them
(PLAN-20261201-monitor-buttons T09).
"""

import asyncio
import hashlib
import json
import logging
import secrets
import time
from collections import OrderedDict

from homeassistant.components import camera
from homeassistant.components.camera import StreamType
from homeassistant.components.camera.helper import get_camera_from_entity_id
from homeassistant.core import callback
from homeassistant.exceptions import ServiceValidationError
from homeassistant.util.ulid import ulid_now

from .client import ApiError

_LOGGER = logging.getLogger(__name__)
_PERF = logging.getLogger(__package__ + ".camera_performance")


def perf_start():
    """Enabling general integration debug must not start per-camera diagnostics."""
    if _PERF.level == logging.DEBUG and _PERF.isEnabledFor(logging.DEBUG):
        return time.monotonic()
    return None


def _span(stage, started, *, source=None, join=None, attempt=None):
    if started is None:
        return
    row = {"schema": "cam_perf_v1", "stage": stage, "ms": round(1000 * (time.monotonic() - started))}
    if source is not None:
        row["source"] = source
    if join is not None:
        row.update(join=join, broker_attempt=attempt)
    _PERF.debug("%s", json.dumps(row, separators=(",", ":")))


def prepare_span(stage, started, source):
    if stage in ("prepare", "resolve", "prepare_failed", "resolve_failed"):
        _span(stage, started, source=source)

# The TV holds at most 256 tokens across clients; idle bindings beyond that are leftovers.
MAX_TOKENS = 256
SENDING_LIMIT = 120
TRANSPORTS = ("auto", "stream", "webrtc")
STORE_VERSION = 1


def store_for(hass, unique_id):
    from homeassistant.helpers.storage import Store

    return Store(hass, STORE_VERSION, f"herald.webrtc.{unique_id}", private=True)


def _entry(entity_id, state):
    # seen: the newest attempt handled (attempts only grow within one receiver run).
    # opened: monotonic time the current attempt began, which a reconcile compares to its list request.
    # state: sending (its request is out), held (the TV accepted or listed it, at held_at) or loose
    # (fate unknown, or a newer TV list lacked it); only loose bindings are evicted when the table is full.
    # run: identity of the current offer handling, so an older task never touches a newer session.
    return {
        "entity_id": entity_id, "session": None, "queue": None, "attempt": None, "camera": None,
        "seen": 0, "opened": 0.0, "state": state, "held_at": 0.0, "run": None,
        "bound_at": time.monotonic(),
    }


def _table(box):
    return {"tokens": {token: entry["entity_id"] for token, entry in box.webrtc.items()}}


def _save(box):
    store = getattr(box, "webrtc_store", None)
    if store is not None:
        store.async_delay_save(lambda: _table(box), 1)


async def restore(box):
    """Bindings saved before a restart come back loose; the first reconcile holds those the TV lists."""
    store = getattr(box, "webrtc_store", None)
    saved = await store.async_load() if store is not None else None
    tokens = saved.get("tokens") if isinstance(saved, dict) else None
    for token, entity_id in (tokens.items() if isinstance(tokens, dict) else ()):
        if len(box.webrtc) >= MAX_TOKENS:
            break
        if isinstance(token, str) and isinstance(entity_id, str) and token not in box.webrtc:
            box.webrtc[token] = _entry(entity_id, "loose")


class Full(Exception):
    """Every token slot for this TV belongs to a card or monitor that can still play."""


class Closed(Exception):
    """The entry for this TV has unloaded; no offer for a new token would reach a listener."""


async def resolve(hass, entity_id, transport="auto"):
    """Return {"url": source} or {"webrtc": {"camera", "ice_servers", "data_channel"?}}."""
    if transport not in TRANSPORTS:
        raise ServiceValidationError("Select transport auto, stream or webrtc")
    if transport != "webrtc":
        source = await camera.async_get_stream_source(hass, entity_id)
        if source:
            return {"url": source}
        if transport == "stream":
            raise ServiceValidationError("Camera has no stream source")
    try:
        entity = get_camera_from_entity_id(hass, entity_id)
        webrtc = StreamType.WEB_RTC in entity.camera_capabilities.frontend_stream_types
    except Exception:  # noqa: BLE001 - a missing or off camera has no WebRTC either
        webrtc = False
    if not webrtc:
        raise ServiceValidationError(
            "Camera does not support WebRTC"
            if transport == "webrtc"
            else "Camera has no supported stream source"
        )
    config = entity.async_get_webrtc_client_configuration().to_frontend_dict()
    result = {
        "camera": entity_id,
        "ice_servers": list(config.get("configuration", {}).get("iceServers", []))[:8],
    }
    if config.get("dataChannel"):
        result["data_channel"] = config["dataChannel"]
    return {"webrtc": result}


def bind(box, video):
    """Swap a resolved webrtc camera for a fresh token registered on this TV."""
    webrtc = video.get("webrtc")
    if not isinstance(webrtc, dict) or "camera" not in webrtc:
        return video
    if box.webrtc_closed:
        raise Closed
    while len(box.webrtc) >= MAX_TOKENS:
        # Only a loose binding (its request's fate unknown, or the TV's newer list lacks it) is evicted,
        # least recently used first; held and sending bindings may still be on the TV.
        now = time.monotonic()
        idle = next(
            (t for t, e in box.webrtc.items()
             if e["session"] is None and e["attempt"] is None
             # A request is answered or abandoned well within SENDING_LIMIT; a binding still sending
             # after that was never sent (e.g. its preparation failed).
             and (e["state"] == "loose" or e["state"] == "sending" and now - e["bound_at"] > SENDING_LIMIT)),
            None,
        )
        if idle is None:
            raise Full
        _close(box.hass, box.webrtc.pop(idle))
    fields = dict(webrtc)
    entity_id = fields.pop("camera")
    token = secrets.token_urlsafe(16)
    box.webrtc[token] = _entry(entity_id, "sending")
    _save(box)
    return {**video, "webrtc": {**fields, "token": token}}


def bind_monitor(box, data):
    streams = data.get("streams", [])
    if box.webrtc_closed:
        raise Closed
    bound = []
    try:
        for stream in streams:
            bound.append(bind(box, stream))
    except Exception:
        # A monitor that cannot bind every source is never sent; release what it took.
        for video in bound:
            token = video.get("webrtc", {}).get("token")
            if token in box.webrtc:
                _close(box.hass, box.webrtc.pop(token))
        _save(box)
        raise
    return {**data, "streams": bound}


def _track(box, job, name):
    task = box.hass.async_create_background_task(job, name)
    box.webrtc_tasks.add(task)
    task.add_done_callback(box.webrtc_tasks.discard)
    return task


def _current(box, token, entry, run):
    return box.webrtc.get(token) is entry and entry["run"] is run


def start_offer(box, event):
    """Handle the TV's offer for one attempt once, whether its event or a reconcile names it.

    An attempt no newer than one already handled is a replay and changes nothing.
    """
    token, attempt = event.get("token"), event.get("attempt")
    entry = box.webrtc.get(token)
    if entry is None or not isinstance(attempt, int) or attempt <= entry["seen"]:
        return
    _close(box.hass, entry)
    run = object()
    entry["attempt"] = entry["seen"] = attempt
    entry["opened"] = time.monotonic()
    entry["run"] = run
    _hold(entry)
    box.webrtc.move_to_end(token)
    _track(box, handle_offer(box, token, entry, attempt, run), f"herald webrtc offer {str(token)[:6]}")


async def handle_offer(box, token, entry, attempt, run):
    started = perf_start()
    join = (hashlib.sha256(("herald.perf.v1/" + token).encode()).hexdigest()[:16]
            if started is not None else None)
    seen = set() if started is not None else None

    def span(stage):
        if seen is not None and stage not in seen and _current(box, token, entry, run):
            seen.add(stage)
            _span(stage, started, join=join, attempt=attempt)

    try:
        span("offer_fetch")
        reply = await box.request("GET", f"webrtc/{token}")
        # The player may have closed, or the entry unloaded, while the offer was in flight.
        if reply.get("attempt") != attempt or not _current(box, token, entry, run):
            return
        span("offer_fetched")
        entity = get_camera_from_entity_id(box.hass, entry["entity_id"])
        queue = asyncio.Queue()
        session_id = ulid_now()
        # Keep the camera object: closing by entity ID fails once the camera is off or renamed.
        entry["session"], entry["queue"], entry["camera"] = session_id, queue, entity

        async def forward():
            while (body := await queue.get()) is not None:
                if not _current(box, token, entry, run):
                    break  # closed or superseded: queued messages belong to a session that is gone
                for wait in (0.5, 1, None):
                    if not _current(box, token, entry, run):
                        break  # closed during a retry's backoff (e.g. a receiver restart)
                    try:
                        if "answer" in body:
                            span("answer_send")
                        await box.request("POST", f"webrtc/{token}", {**body, "attempt": attempt})
                        if "answer" in body:
                            span("answer_ack")
                        break
                    except ApiError as err:
                        # 404: the player is gone; 409: a newer attempt. Neither improves with a retry.
                        if err.status in (404, 409) or wait is None:
                            _LOGGER.debug("Herald WebRTC forward for %s failed: %s", token[:6], err)
                            break
                    except Exception as err:  # noqa: BLE001 - the TV may have moved on
                        if wait is None:
                            _LOGGER.debug("Herald WebRTC forward for %s failed: %s", token[:6], err)
                            break
                    await asyncio.sleep(wait)

        _track(box, forward(), f"herald webrtc {token[:6]}")

        @callback
        def send_message(message):
            data = message.as_dict()
            kind = data.get("type")
            if kind == "answer":
                span("provider_answer")
                queue.put_nowait({"answer": data["answer"]})
            elif kind == "candidate":
                found = data.get("candidate") or {}
                queue.put_nowait(
                    {
                        "candidate": found.get("candidate", ""),
                        "sdpMid": found.get("sdpMid"),
                        "sdpMLineIndex": found.get("sdpMLineIndex"),
                    }
                )
            elif kind == "error":
                queue.put_nowait({"error": str(data.get("code") or "error")})

        try:
            span("provider_call")
            await entity.async_handle_async_webrtc_offer(reply["sdp"], session_id, send_message)
            span("provider_return")
        finally:
            if entry["session"] != session_id:
                # Closed while the camera was still opening, whether the open finished or failed:
                # close again now that the provider is done with it.
                _end(entity, session_id)
    except asyncio.CancelledError:
        raise
    except Exception as err:  # noqa: BLE001 - never break the event loop
        _LOGGER.debug("Herald WebRTC offer for %s failed: %s", str(token)[:6], err)
        if _current(box, token, entry, run):
            # Free the attempt so a later reconcile listing it as ready can try it again.
            _close(box.hass, entry)
            entry["seen"] = attempt - 1


def handle_closed(box, event):
    entry = box.webrtc.get(event.get("token"))
    if entry is not None and event.get("attempt") in (None, entry["attempt"]):
        _close(box.hass, entry)


def handle_retired(box, event):
    tokens = event.get("tokens")
    for token in tokens if isinstance(tokens, list) else []:
        entry = box.webrtc.pop(token, None)
        if entry is not None:
            _close(box.hass, entry)
            _save(box)


async def reconcile(box):
    """After an event gap, a receiver restart or a recovery, match camera sessions to the TV.

    The TV lists each live token with the attempt whose offer is ready, or null. A session the TV no
    longer lists is closed only if it began before the list was requested (a newer one is unknown to
    the list). Listed ready attempts not yet handled are started. Bindings are never forgotten here.
    A TV without the list route (404) predates WebRTC brokering and is skipped; other failures raise
    so the caller retries instead of acting on nothing.
    """
    asked = time.monotonic()
    try:
        reply = await box.request("GET", "webrtc")
    except ApiError as err:
        if err.status == 404:
            return
        raise
    live = reply["tokens"]
    if not isinstance(live, dict):
        raise ValueError("bad webrtc list")
    # A list from another receiver run (the TV restarted after the event poll) says nothing about
    # this run's players; the caller retries once the event loop has seen the restart.
    if reply.get("stream", box.event_stream) != box.event_stream:
        raise ValueError("webrtc list from another receiver run")
    for token, entry in list(box.webrtc.items()):
        if box.webrtc.get(token) is not entry:
            continue
        if token in live:
            _hold(entry)
        elif entry["state"] == "held" and entry["held_at"] < asked:
            entry["state"] = "loose"  # the TV no longer has it (a retirement may have been missed)
        active = entry["session"] is not None or entry["attempt"] is not None
        if active and entry["opened"] < asked and live.get(token) != entry["attempt"]:
            _close(box.hass, entry)
        if isinstance(live.get(token), int):
            start_offer(box, {"token": token, "attempt": live[token]})


def _hold(entry):
    entry["state"] = "held"
    entry["held_at"] = time.monotonic()


def sent(box, body, outcome):
    """Record what became of the request carrying these tokens: accepted, refused or unknown."""
    for token in _tokens(body):
        entry = box.webrtc.get(token)
        if entry is None:
            continue
        if outcome == "accepted":
            _hold(entry)
        elif outcome == "refused":
            _close(box.hass, box.webrtc.pop(token))
            _save(box)
        elif entry["state"] == "sending":
            entry["state"] = "loose"


def receiver_restarted(box):
    """A new receiver run has no players and numbers attempts from the start again."""
    for entry in box.webrtc.values():
        _close(box.hass, entry)
        entry["seen"] = 0


def _tokens(body):
    found = []
    _collect(body, found, 0)
    return found


def _collect(value, found, depth):
    if depth > 8:
        return
    if isinstance(value, dict):
        webrtc = value.get("webrtc")
        if isinstance(webrtc, dict) and isinstance(webrtc.get("token"), str):
            found.append(webrtc["token"])
        for child in value.values():
            _collect(child, found, depth + 1)
    elif isinstance(value, list):
        for child in value:
            _collect(child, found, depth + 1)


def close_all(box):
    for entry in list(box.webrtc.values()):
        _close(box.hass, entry)
    box.webrtc.clear()
    for task in list(box.webrtc_tasks):
        task.cancel()


async def shutdown(box):
    box.webrtc_closed = True
    store = getattr(box, "webrtc_store", None)
    if store is not None:
        # The TV may still show these cameras after a reload: keep them for the next setup.
        await store.async_save(_table(box))
    close_all(box)
    tasks = list(box.webrtc_tasks)
    if tasks:
        await asyncio.gather(*tasks, return_exceptions=True)


def _close(hass, entry):
    queue, session, camera_entity = entry.get("queue"), entry.get("session"), entry.get("camera")
    entry["queue"] = entry["session"] = entry["attempt"] = entry["camera"] = entry["run"] = None
    entry["opened"] = 0.0
    if queue is not None:
        queue.put_nowait(None)
    if session is not None and camera_entity is not None:
        _end(camera_entity, session)


def _end(camera_entity, session):
    """Close on the camera object that opened the session, even if it is now off or renamed."""
    try:
        camera_entity.close_webrtc_session(session)
    except Exception as err:  # noqa: BLE001
        _LOGGER.debug("Herald WebRTC close failed: %s", err)


def tokens():
    return OrderedDict()
