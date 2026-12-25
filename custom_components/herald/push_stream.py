"""Outbound Home Assistant JPEG push-stream relay for stream_push_v1.

When a TV advertises stream_push_v1 and "push" in video_transports, Home Assistant can send a
video.push (or video.fallback.push) token on a card or monitor. Once the TV opens that player
attempt and emits stream.opened, Home Assistant pumps bounded JPEG frames outbound over the
existing pinned HTTPS connection (POST /v1/streams/<token>/frame?attempt=<n>) — requiring zero
firewall rules back to Home Assistant and zero new Python dependencies.

Stream path: uses Home Assistant's ffmpeg binary via camera.async_get_stream_source when an
http(s)/rtsp(s) stream source is available, transcoding to <= 854 px MJPEG at 2 fps.
Snapshot fallback: when no stream source or ffmpeg is available (or ffmpeg produces 0 frames),
polls camera.async_get_image every 1.0 s with SHA-256 deduplication and a 4.0 s keepalive.
"""

import asyncio
import hashlib
import logging
import secrets
import shutil
import time
from collections import OrderedDict
from urllib.parse import urlsplit

from homeassistant.components import camera

from .client import ApiError

_LOGGER = logging.getLogger(__name__)

MAX_TOKENS = 64
MAX_ACTIVE_PUMPS = 2
MAX_PUMP_SECONDS = 120.0
WAIT_TIMEOUT = 15.0
MAX_WAITERS = 16
MAX_FRAME_BYTES = 524288
MIN_FRAME_INTERVAL = 0.35
SNAPSHOT_INTERVAL = 1.0
KEEPALIVE_INTERVAL = 4.0
SENDING_LIMIT = 120
_STREAM_SCHEMES = ("http", "https", "rtsp", "rtsps")
_FFMPEG_READ_TIMEOUT = 12.0
LAST_ERRORS = (
    "ffmpeg_missing",
    "stream_source_unavailable",
    "frame_post_failed",
    "timeout",
    "stopped",
    "other",
)


def stats():
    return {
        "opens": 0,
        "ffmpeg_runs": 0,
        "snapshot_fallbacks": 0,
        "frames_sent": 0,
        "frame_errors": 0,
        "closes": 0,
        "last_mode": None,
        "last_error": None,
        "last_first_frame_ms": None,
    }


class Full(Exception):
    """Every push-stream token slot for this TV is currently held."""


class Closed(Exception):
    """The config entry for this TV has unloaded."""


def ensure(box):
    """Lazily initialize per-box push-stream state so tests with lightweight boxes work seamlessly."""
    streams = getattr(box, "push_streams", None)
    if not isinstance(streams, OrderedDict):
        streams = OrderedDict()
        box.push_streams = streams
    if not isinstance(getattr(box, "push_stream_tasks", None), set):
        box.push_stream_tasks = set()
    if not isinstance(getattr(box, "push_stream_waiters", None), OrderedDict):
        box.push_stream_waiters = OrderedDict()
    if not hasattr(box, "push_streams_closed"):
        box.push_streams_closed = False
    if not isinstance(getattr(box, "push_stream_stats", None), dict):
        box.push_stream_stats = stats()
    if type(getattr(box, "_push_stream_run_seq", None)) is not int:
        box._push_stream_run_seq = 0
    if type(getattr(box, "_push_stream_batch_seq", None)) is not int:
        box._push_stream_batch_seq = 0
    return streams


def _entry(entity_id, state, *, owner=None, batch=0, slots=0):
    return {
        "entity_id": entity_id,
        "attempt": None,
        "seen": 0,
        "opened": 0.0,
        "state": state,
        "held_at": 0.0,
        "task": None,
        "run": None,
        "bound_at": time.monotonic(),
        "owner": owner if isinstance(owner, str) and owner else None,
        "batch": batch if type(batch) is int and batch > 0 else 0,
        "slots": slots if type(slots) is int and slots > 0 else 0,
    }


def _next_batch(box):
    ensure(box)
    box._push_stream_batch_seq += 1
    return box._push_stream_batch_seq


def monitor_push_slots(streams, *, mode="single", wall_max=None, visibility="independent"):
    """Return simultaneous primary push-pump slots needed for a monitor layout."""
    if visibility == "hud" or not streams:
        return 0
    if (mode or "single") == "wall":
        page = wall_max if type(wall_max) is int and 1 <= wall_max <= 9 else 4
        return max(
            (
                sum(isinstance(s, dict) and isinstance(s.get("push"), dict) for s in streams[i : i + page])
                for i in range(0, len(streams), page)
            ),
            default=0,
        )
    return 1 if any(isinstance(s, dict) and isinstance(s.get("push"), dict) for s in streams) else 0


def used_slots(box, *, exclude_owner=None):
    """Count simultaneous push-pump slots occupied by live pumps or in-flight sends."""
    streams = ensure(box)
    if _is_closed(box):
        return 0
    _prune_waiters(box)
    excluded = ("id", exclude_owner) if isinstance(exclude_owner, str) and exclude_owner else None
    now = time.monotonic()
    owners = {}
    for entry in streams.values():
        owner = entry.get("owner")
        key = ("id", owner) if owner else ("batch", entry.get("batch") or id(entry))
        if key == excluded:
            continue
        live, sending = owners.get(key, (0, 0))
        task = entry.get("task")
        if task is not None and not task.done():
            live += 1
        elif (
            entry.get("state") == "sending"
            and entry.get("slots", 0) > 0
            and now - entry.get("bound_at", 0.0) <= SENDING_LIMIT
        ):
            sending = max(sending, entry["slots"])
        if live or sending:
            owners[key] = (live, sending)
    return sum(max(live, sending) for live, sending in owners.values())


def _hold(entry):
    entry["state"] = "held"
    entry["held_at"] = time.monotonic()


def _is_closed(box):
    return bool(getattr(box, "push_streams_closed", False) or getattr(box, "webrtc_closed", False))


def _mark_closed(box, run):
    if isinstance(run, dict) and not run["closed"]:
        run["closed"] = True
        ensure(box)
        box.push_stream_stats["closes"] += 1


def _set_last(box, token, entry, run, **updates):
    if not isinstance(run, dict) or run["closed"] or not _current(box, token, entry, run):
        return
    ensure(box)
    st = box.push_stream_stats
    for key, value in updates.items():
        if key == "last_error" and value is not None:
            value = value if value in LAST_ERRORS else "other"
        st[key] = value


def _prune_waiters(box, now=None):
    streams = ensure(box)
    waiters = box.push_stream_waiters
    if not waiters:
        return
    ts = time.monotonic() if now is None else now
    for token, (entry, attempt, _opened, deadline) in list(waiters.items()):
        if (
            streams.get(token) is not entry
            or entry["run"] is not None
            or entry["attempt"] != attempt
            or ts >= deadline
        ):
            waiters.pop(token, None)
            if streams.get(token) is entry and entry["run"] is None and entry["attempt"] == attempt:
                entry["attempt"] = None
                entry["opened"] = 0.0


def _stop_entry(entry, box=None, *, token=None, promote=True):
    if box is not None:
        streams = ensure(box)
        if token is None:
            token = next((t for t, e in streams.items() if e is entry), None)
        if token is not None:
            box.push_stream_waiters.pop(token, None)
    task = entry.get("task")
    old_run = entry.get("run")
    had_active = (task is not None and not task.done()) or old_run is not None
    entry["task"] = None
    entry["attempt"] = None
    entry["run"] = None
    entry["opened"] = 0.0
    if box is not None and old_run is not None:
        _mark_closed(box, old_run)
    if task is not None and not task.done():
        task.cancel()
    if promote and box is not None and had_active:
        _promote(box)
    return had_active


def _allocate(box, entity_id, *, owner=None, batch=0, slots=0):
    streams = ensure(box)
    if _is_closed(box):
        raise Closed
    _prune_waiters(box)
    waiters = box.push_stream_waiters
    while len(streams) >= MAX_TOKENS:
        now = time.monotonic()
        idle = next(
            (
                t
                for t, e in streams.items()
                if e["attempt"] is None
                and t not in waiters
                and (e["task"] is None or e["task"].done())
                and (
                    e["state"] == "loose"
                    or (e["state"] == "sending" and now - e["bound_at"] > SENDING_LIMIT)
                )
            ),
            None,
        )
        if idle is None:
            raise Full
        _stop_entry(streams.pop(idle), box, token=idle, promote=False)
    token = secrets.token_urlsafe(16)
    streams[token] = _entry(entity_id, "sending", owner=owner, batch=batch, slots=slots)
    return token


def bind(box, video, *, owner=None, slots=None, _batch=0):
    """Swap video['push']['camera'] and/or video['fallback']['push']['camera'] for fresh TV tokens."""
    if not isinstance(video, dict):
        return video
    push = video.get("push")
    fallback = video.get("fallback")
    fb_push = fallback.get("push") if isinstance(fallback, dict) else None

    needs_primary = isinstance(push, dict) and "camera" in push
    needs_fallback = isinstance(fb_push, dict) and "camera" in fb_push
    if not needs_primary and not needs_fallback:
        return video

    batch = _batch or _next_batch(box)
    primary_slots = (1 if needs_primary else 0) if slots is None else slots
    allocated = []
    out = dict(video)
    try:
        if needs_primary:
            fields = dict(push)
            entity_id = fields.pop("camera")
            tok = _allocate(box, entity_id, owner=owner, batch=batch, slots=primary_slots)
            allocated.append(tok)
            out["push"] = {**fields, "token": tok}
        if needs_fallback:
            fb_fields = dict(fb_push)
            entity_id = fb_fields.pop("camera")
            tok = _allocate(box, entity_id, owner=owner, batch=batch, slots=0)
            allocated.append(tok)
            out["fallback"] = {**fallback, "push": {**fb_fields, "token": tok}}
    except Exception:
        streams = ensure(box)
        for tok in allocated:
            entry = streams.pop(tok, None)
            if entry is not None:
                _stop_entry(entry, box, token=tok, promote=False)
        raise
    return out


def bind_monitor(box, data, *, owner=None, slots=None):
    """Bind push tokens for every stream in a monitor request, rolling back cleanly on failure."""
    streams = data.get("streams", [])
    if _is_closed(box):
        raise Closed
    if owner is None:
        raw_id = data.get("id")
        owner = raw_id if isinstance(raw_id, str) and raw_id else None
    if slots is None:
        slots = monitor_push_slots(
            streams,
            mode=data.get("mode", "single"),
            wall_max=data.get("max"),
            visibility=data.get("visibility", "independent"),
        )
    batch = _next_batch(box)
    bound = []
    try:
        for stream in streams:
            bound.append(bind(box, stream, owner=owner, slots=slots, _batch=batch))
    except Exception:
        table = ensure(box)
        for video in bound:
            for tok in _tokens(video):
                entry = table.pop(tok, None)
                if entry is not None:
                    _stop_entry(entry, box, token=tok, promote=False)
        raise
    return {**data, "streams": bound}


def bound_tokens(body):
    """Retain only opaque handles for the lifetime of a temporary camera tour."""
    return _tokens(body)


def _tokens(body):
    found = []
    _collect(body, found, 0)
    return found


def _collect(value, found, depth):
    if depth > 8:
        return
    if isinstance(value, dict):
        push = value.get("push")
        if isinstance(push, dict) and isinstance(push.get("token"), str):
            found.append(push["token"])
        for child in value.values():
            _collect(child, found, depth + 1)
    elif isinstance(value, list):
        for child in value:
            _collect(child, found, depth + 1)


def sent(box, body, outcome):
    """Record what became of the request carrying push tokens: accepted, refused, or unknown."""
    streams = ensure(box)
    stopped = False
    for token in _tokens(body):
        entry = streams.get(token)
        if entry is None:
            continue
        if outcome == "accepted":
            _hold(entry)
        elif outcome == "refused":
            if _stop_entry(streams.pop(token), box, token=token, promote=False):
                stopped = True
        elif entry["state"] == "sending":
            entry["state"] = "loose"
    if stopped:
        _promote(box)


def _current(box, token, entry, run):
    return (
        not _is_closed(box)
        and ensure(box).get(token) is entry
        and entry["run"] is run
    )


def _valid_jpeg(data):
    if not isinstance(data, (bytes, bytearray)) or not (4 <= len(data) <= MAX_FRAME_BYTES):
        return False
    if data[0] != 0xFF or data[1] != 0xD8:
        return False
    tail = data[max(2, len(data) - 64):]
    return b"\xff\xd9" in tail


def _active_entries(streams):
    return [
        (tok, entry)
        for tok, entry in streams.items()
        if entry["task"] is not None and not entry["task"].done()
    ]


def _done(task, box, token, entry, run):
    streams = ensure(box)
    box.push_stream_tasks.discard(task)
    _mark_closed(box, run)
    if streams.get(token) is entry and entry["run"] is run:
        entry["task"] = None
        entry["attempt"] = None
        entry["run"] = None
        entry["opened"] = 0.0
    _promote(box)


def _launch(box, token, entry, attempt, opened):
    streams = ensure(box)
    box._push_stream_run_seq += 1
    run = {
        "seq": box._push_stream_run_seq,
        "closed": False,
        "started": time.monotonic(),
        "first_frame_recorded": False,
    }
    entry["attempt"] = attempt
    entry["opened"] = opened
    entry["run"] = run
    _hold(entry)
    streams.move_to_end(token)
    box.push_stream_stats["opens"] += 1

    task = box.hass.async_create_background_task(
        _pump_stream(box, token, entry, attempt, run),
        f"herald push stream {str(token)[:6]}",
    )
    entry["task"] = task
    box.push_stream_tasks.add(task)
    task.add_done_callback(lambda t, b=box, tok=token, ent=entry, r=run: _done(t, b, tok, ent, r))


def _enqueue(box, token, entry, attempt, opened):
    waiters = box.push_stream_waiters
    _prune_waiters(box, opened)
    prior = waiters.get(token)
    if WAIT_TIMEOUT <= 0 or (prior is None and len(waiters) >= MAX_WAITERS):
        entry["attempt"] = None
        entry["opened"] = 0.0
        return
    deadline = min(prior[3], opened + WAIT_TIMEOUT) if prior is not None else opened + WAIT_TIMEOUT
    if opened >= deadline:
        waiters.pop(token, None)
        entry["attempt"] = None
        entry["opened"] = 0.0
        return
    waiters[token] = (entry, attempt, opened, deadline)
    entry["attempt"] = attempt
    entry["opened"] = opened
    _hold(entry)
    box.push_streams.move_to_end(token)


def _promote(box):
    streams = ensure(box)
    waiters = box.push_stream_waiters
    if _is_closed(box) or not waiters:
        return
    _prune_waiters(box)
    while waiters and len(_active_entries(streams)) < MAX_ACTIVE_PUMPS:
        token, (entry, attempt, opened, _deadline) = waiters.popitem(last=False)
        _launch(box, token, entry, attempt, opened)


def start_opened(box, event):
    """Start pumping outbound JPEG frames for a TV's opened stream attempt."""
    streams = ensure(box)
    if _is_closed(box):
        return
    token = event.get("token")
    attempt = event.get("attempt")
    entry = streams.get(token)
    if (
        entry is None
        or not isinstance(attempt, int)
        or isinstance(attempt, bool)
        or attempt <= entry["seen"]
    ):
        return

    event_id = event.get("id")
    if not entry.get("owner") and isinstance(event_id, str) and event_id:
        entry["owner"] = event_id

    was_active = entry["task"] is not None and not entry["task"].done()
    entry["seen"] = attempt
    opened = time.monotonic()

    if was_active:
        _stop_entry(entry, box, token=token, promote=False)
        if len(_active_entries(streams)) < MAX_ACTIVE_PUMPS:
            _launch(box, token, entry, attempt, opened)
        else:
            _enqueue(box, token, entry, attempt, opened)
        return

    if token in box.push_stream_waiters:
        _enqueue(box, token, entry, attempt, opened)
        _promote(box)
        return

    _stop_entry(entry, box, token=token, promote=False)
    _promote(box)
    if len(_active_entries(streams)) < MAX_ACTIVE_PUMPS and not box.push_stream_waiters:
        _launch(box, token, entry, attempt, opened)
    else:
        _enqueue(box, token, entry, attempt, opened)


def handle_closed(box, event):
    streams = ensure(box)
    token = event.get("token")
    entry = streams.get(token)
    if entry is not None and event.get("attempt") in (None, entry["attempt"]):
        _stop_entry(entry, box, token=token)


def handle_retired(box, event):
    streams = ensure(box)
    tokens = event.get("tokens")
    stopped = False
    for token in tokens if isinstance(tokens, list) else ():
        entry = streams.pop(token, None)
        if entry is not None and _stop_entry(entry, box, token=token, promote=False):
            stopped = True
    if stopped:
        _promote(box)


def receiver_restarted(box):
    streams = ensure(box)
    box.push_stream_waiters.clear()
    for token, entry in list(streams.items()):
        _stop_entry(entry, box, token=token, promote=False)
        entry["seen"] = 0


async def reconcile(box):
    """Reconcile active push-stream attempts with GET /v1/streams after an event gap or restart."""
    streams = ensure(box)
    if not streams or _is_closed(box):
        return
    asked = time.monotonic()
    try:
        reply = await box.request("GET", "streams")
    except ApiError as err:
        if err.status == 404:
            return
        raise
    if _is_closed(box):
        return
    live = reply.get("tokens")
    if not isinstance(live, dict):
        raise ValueError("bad streams list")
    if reply.get("stream", box.event_stream) != box.event_stream:
        raise ValueError("streams list from another receiver run")
    _prune_waiters(box)
    for token, entry in list(streams.items()):
        if streams.get(token) is not entry:
            continue
        if token in live:
            _hold(entry)
        elif entry["state"] == "held" and entry["held_at"] < asked:
            entry["state"] = "loose"
        active = (
            entry["attempt"] is not None
            or token in box.push_stream_waiters
            or (entry["task"] is not None and not entry["task"].done())
        )
        if active and entry["opened"] < asked and live.get(token) != entry["attempt"]:
            _stop_entry(entry, box, token=token, promote=False)
    _promote(box)
    for token, entry in list(streams.items()):
        if streams.get(token) is not entry:
            continue
        attempt = live.get(token)
        if isinstance(attempt, int) and not isinstance(attempt, bool):
            start_opened(box, {"token": token, "attempt": attempt})


def close_all(box):
    streams = ensure(box)
    box.push_stream_waiters.clear()
    for token, entry in list(streams.items()):
        _stop_entry(entry, box, token=token, promote=False)
    streams.clear()
    for task in list(box.push_stream_tasks):
        if not task.done():
            task.cancel()


async def shutdown(box):
    ensure(box)
    box.push_streams_closed = True
    close_all(box)
    tasks = list(box.push_stream_tasks)
    if tasks:
        await asyncio.gather(*tasks, return_exceptions=True)


async def _post_frame(box, token, attempt, jpeg_bytes):
    """POST one JPEG frame. Returns ('ok' | 'stop' | 'error')."""
    if not _valid_jpeg(jpeg_bytes):
        return "error"
    try:
        await box.request(
            "POST",
            f"streams/{token}/frame",
            bytes(jpeg_bytes),
            attempt=attempt,
        )
        return "ok"
    except ApiError as err:
        if err.status in (404, 409):
            return "stop"
        _LOGGER.debug(
            "Herald push frame failed (%s): HTTP %s",
            str(token)[:6],
            err.status,
        )
        return "error"


async def _pump_ffmpeg(box, token, entry, attempt, run, source, scheme, ffmpeg_bin, deadline):
    """Run ffmpeg image2pipe MJPEG and post bounded JPEG frames. Returns (frames_sent, stop_requested)."""
    cmd = [
        ffmpeg_bin,
        "-nostdin",
        "-loglevel",
        "error",
    ]
    if scheme in ("rtsp", "rtsps"):
        cmd.extend(["-rtsp_transport", "tcp"])
    cmd.extend([
        "-i",
        source,
        "-vf",
        "scale='min(854,iw)':-2",
        "-r",
        "2",
        "-f",
        "image2pipe",
        "-vcodec",
        "mjpeg",
        "-q:v",
        "6",
        "pipe:1",
    ])

    try:
        proc = await asyncio.create_subprocess_exec(
            *cmd,
            stdout=asyncio.subprocess.PIPE,
            stderr=asyncio.subprocess.DEVNULL,
        )
    except OSError as exc:
        err = "ffmpeg_missing" if isinstance(exc, FileNotFoundError) else "other"
        _set_last(box, token, entry, run, last_error=err)
        return 0, False

    ensure(box)
    st = box.push_stream_stats
    st["ffmpeg_runs"] += 1
    _set_last(box, token, entry, run, last_mode="ffmpeg")

    frames_sent = 0
    stop_requested = False
    buf = bytearray()
    last_sent = 0.0
    consecutive_errors = 0
    max_buf = MAX_FRAME_BYTES * 2

    try:
        while _current(box, token, entry, run):
            remaining = deadline - time.monotonic()
            if remaining <= 0:
                _set_last(box, token, entry, run, last_error="timeout")
                stop_requested = True
                break
            try:
                chunk = await asyncio.wait_for(
                    proc.stdout.read(16384),
                    timeout=min(_FFMPEG_READ_TIMEOUT, remaining),
                )
            except TimeoutError:
                _set_last(box, token, entry, run, last_error="timeout")
                break
            if not chunk:
                break
            buf.extend(chunk)
            if len(buf) > max_buf:
                # Drop oversized buffer up to the last SOI marker (if any).
                last_soi = buf.rfind(b"\xff\xd8")
                if last_soi >= 0:
                    del buf[:last_soi]
                else:
                    buf.clear()
                continue

            while True:
                soi = buf.find(b"\xff\xd8")
                if soi < 0:
                    if len(buf) > 1:
                        del buf[:-1]
                    break
                if soi > 0:
                    del buf[:soi]
                eoi = buf.find(b"\xff\xd9", 2)
                if eoi < 0:
                    if len(buf) > MAX_FRAME_BYTES:
                        del buf[:2]
                    break
                frame = bytes(buf[: eoi + 2])
                del buf[: eoi + 2]
                if len(frame) > MAX_FRAME_BYTES:
                    continue
                now = time.monotonic()
                if now >= deadline:
                    _set_last(box, token, entry, run, last_error="timeout")
                    stop_requested = True
                    break
                if frames_sent > 0 and (now - last_sent) < MIN_FRAME_INTERVAL:
                    continue
                if not _current(box, token, entry, run):
                    stop_requested = True
                    break
                status = await _post_frame(box, token, attempt, frame)
                if status == "stop":
                    _set_last(box, token, entry, run, last_error="stopped")
                    stop_requested = True
                    break
                if status == "ok":
                    frames_sent += 1
                    st["frames_sent"] += 1
                    last_sent = time.monotonic()
                    if not run["first_frame_recorded"]:
                        run["first_frame_recorded"] = True
                        _set_last(
                            box,
                            token,
                            entry,
                            run,
                            last_first_frame_ms=max(0, round((last_sent - run["started"]) * 1000)),
                            last_error=None,
                        )
                    else:
                        _set_last(box, token, entry, run, last_error=None)
                    consecutive_errors = 0
                else:
                    st["frame_errors"] += 1
                    _set_last(box, token, entry, run, last_error="frame_post_failed")
                    consecutive_errors += 1
                    if consecutive_errors >= 3:
                        stop_requested = True
                        break
            if stop_requested:
                break
    finally:
        if proc.returncode is None:
            try:
                proc.terminate()
            except ProcessLookupError:
                pass
            try:
                await asyncio.shield(asyncio.wait_for(proc.wait(), timeout=1.0))
            except (TimeoutError, asyncio.CancelledError):
                try:
                    proc.kill()
                except ProcessLookupError:
                    pass
                try:
                    await asyncio.wait_for(proc.wait(), timeout=0.5)
                except (TimeoutError, asyncio.CancelledError):
                    pass
    return frames_sent, stop_requested


async def _pump_snapshots(box, token, entry, attempt, run, entity_id, deadline, fallback_error=None):
    """Poll camera.async_get_image every SNAPSHOT_INTERVAL with SHA-256 dedupe & keepalive."""
    ensure(box)
    st = box.push_stream_stats
    if not _current(box, token, entry, run):
        return
    st["snapshot_fallbacks"] += 1
    _set_last(box, token, entry, run, last_mode="snapshot")
    last_digest = None
    last_sent = 0.0
    consecutive_errors = 0

    while _current(box, token, entry, run):
        loop_start = time.monotonic()
        if loop_start >= deadline:
            _set_last(box, token, entry, run, last_error="timeout")
            break
        try:
            image = await camera.async_get_image(box.hass, entity_id, timeout=8)
            content = getattr(image, "content", None)
        except asyncio.CancelledError:
            raise
        except Exception:  # noqa: BLE001 - camera may briefly fail a snapshot
            content = None

        if _valid_jpeg(content):
            now = time.monotonic()
            digest = hashlib.sha256(content).digest()
            if digest != last_digest or (now - last_sent) >= KEEPALIVE_INTERVAL:
                if not _current(box, token, entry, run):
                    break
                status = await _post_frame(box, token, attempt, content)
                if status == "stop":
                    _set_last(box, token, entry, run, last_error="stopped")
                    break
                if status == "ok":
                    st["frames_sent"] += 1
                    last_digest = digest
                    last_sent = time.monotonic()
                    if not run["first_frame_recorded"]:
                        run["first_frame_recorded"] = True
                        _set_last(
                            box,
                            token,
                            entry,
                            run,
                            last_first_frame_ms=max(0, round((last_sent - run["started"]) * 1000)),
                            last_error=None,
                        )
                    else:
                        _set_last(box, token, entry, run, last_error=None)
                    consecutive_errors = 0
                else:
                    st["frame_errors"] += 1
                    _set_last(box, token, entry, run, last_error="frame_post_failed")
                    consecutive_errors += 1
                    if consecutive_errors >= 3:
                        break
        else:
            consecutive_errors += 1
            if consecutive_errors >= 8:
                _set_last(
                    box,
                    token,
                    entry,
                    run,
                    last_error=fallback_error or "stream_source_unavailable",
                )
                break

        sleep_for = min(SNAPSHOT_INTERVAL - (time.monotonic() - loop_start), deadline - time.monotonic())
        if sleep_for > 0:
            await asyncio.sleep(sleep_for)


async def _pump_stream(box, token, entry, attempt, run):
    entity_id = entry["entity_id"]
    deadline = time.monotonic() + MAX_PUMP_SECONDS
    try:
        source = None
        try:
            source = await camera.async_get_stream_source(box.hass, entity_id)
        except asyncio.CancelledError:
            raise
        except Exception:  # noqa: BLE001
            source = None

        ffmpeg_bin = await box.hass.async_add_executor_job(shutil.which, "ffmpeg")
        frames_sent = 0
        stop_requested = False
        fallback_error = None

        scheme = ""
        if isinstance(source, str) and source:
            try:
                scheme = urlsplit(source).scheme.lower()
            except ValueError:
                scheme = ""

        if scheme in _STREAM_SCHEMES:
            if ffmpeg_bin:
                frames_sent, stop_requested = await _pump_ffmpeg(
                    box, token, entry, attempt, run, source, scheme, ffmpeg_bin, deadline
                )
            else:
                fallback_error = "ffmpeg_missing"
                _set_last(box, token, entry, run, last_error=fallback_error)
        else:
            fallback_error = "stream_source_unavailable"
            _set_last(box, token, entry, run, last_error=fallback_error)

        if frames_sent == 0 and not stop_requested and _current(box, token, entry, run) and time.monotonic() < deadline:
            await _pump_snapshots(
                box,
                token,
                entry,
                attempt,
                run,
                entity_id,
                deadline,
                fallback_error=fallback_error,
            )
    except asyncio.CancelledError:
        raise
    except Exception:  # noqa: BLE001 - never leak unhandled task exceptions
        _set_last(box, token, entry, run, last_error="other")
        _LOGGER.debug("Herald push stream pump stopped unexpectedly (%s)", str(token)[:6])
    finally:
        _mark_closed(box, run)
        if ensure(box).get(token) is entry and entry["run"] is run:
            entry["task"] = None
            entry["attempt"] = None
            entry["run"] = None
            entry["opened"] = 0.0
