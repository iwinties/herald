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
import ipaddress
import json
import logging
import secrets
import time
from collections import OrderedDict
from urllib.parse import urlsplit

from homeassistant.components import camera
from homeassistant.components.camera import Camera, CameraEntityFeature, StreamType
from homeassistant.components.camera.helper import get_camera_from_entity_id
from homeassistant.const import CONF_VERIFY_SSL
from homeassistant.core import callback
from homeassistant.exceptions import ServiceValidationError
from homeassistant.util.ssl import get_default_no_verify_context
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
# Video schemes every TV app plays (CardSpec.url); other camera streams go through WebRTC.
PLAYABLE = ("rtsp", "http", "https")
# rtsps plays on TVs whose status lists it in video_schemes (Herald 0.6.2, CameraTls).
SECURE = "rtsps"
RTSPS_PORT = 322
CERTIFICATE_TIMEOUT = 5
# The Supervisor's network for Home Assistant and its apps; the TV cannot route to it.
APP_NETWORK = ipaddress.ip_network("172.30.32.0/23")
# Entity and host pairs already warned about, so a looping automation logs once.
_WARNED = set()
# Native WebRTC fallback and offer-failure warnings already logged (de-duplicated per key).
_FALLBACK_WARNED = set()
_OFFER_WARNED = set()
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
        "provider": None, "seen": 0, "opened": 0.0, "state": state, "held_at": 0.0, "run": None,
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


def home_only(source):
    """True when a stream address names a host that usually resolves only inside Home Assistant.

    Loopback, localhost, Home Assistant's app network (172.30.32.0/23) and bare names such as the
    Frigate app's ccab4aaf-frigate or a Compose service name; Home Assistant can still relay those
    cameras over WebRTC (issue 3).
    """
    try:
        host = urlsplit(source).hostname
    except ValueError:
        return False
    if not host:
        return False
    if host == "localhost" or host.endswith(".localhost"):
        return True
    try:
        address = ipaddress.ip_address(host)
    except ValueError:
        return "." not in host
    return address.is_loopback or address in APP_NETWORK


def tv_plays(source, schemes=PLAYABLE):
    """True for an address the TV's player accepts: one of schemes, with a host (CardSpec.url)."""
    try:
        parts = urlsplit(source)
        return parts.scheme.lower() in schemes and bool(parts.hostname)
    except ValueError:
        return False


def schemes_of(boxes):
    """The video schemes every one of these TVs plays: PLAYABLE, and rtsps when each TV's status lists it."""
    boxes = list(boxes)
    if boxes and all(SECURE in ((box.data or {}).get("video_schemes") or ()) for box in boxes):
        return (*PLAYABLE, SECURE)
    return PLAYABLE


class Unreadable(Exception):
    """Home Assistant could not read an rtsps camera's certificate."""


async def certificate(source):
    """The SHA-256 (hex) of the certificate an rtsps camera shows Home Assistant.

    Read without checking it, as Home Assistant's own stream does when verify_ssl is off. The TV then
    accepts exactly this certificate (cert_sha256), so it never trusts an unchecked one.
    """
    try:
        parts = urlsplit(source)
        host, port = parts.hostname, parts.port or RTSPS_PORT
    except ValueError:
        host = None
    if not host:
        raise Unreadable("Home Assistant could not read the camera's address")
    place = f"[{host}]:{port}" if ":" in host else f"{host}:{port}"
    try:
        async with asyncio.timeout(CERTIFICATE_TIMEOUT):
            _, writer = await asyncio.open_connection(host, port, ssl=get_default_no_verify_context())
    except (OSError, TimeoutError):
        raise Unreadable(f"Home Assistant could not read the certificate of {place}") from None
    try:
        der = writer.get_extra_info("ssl_object").getpeercert(binary_form=True)
    finally:
        writer.transport.abort()
    if not der:
        raise Unreadable(f"Home Assistant could not read the certificate of {place}")
    return hashlib.sha256(der).hexdigest()


def _verifies(hass, entity_id):
    """Whether Home Assistant's stream checks this camera's TLS certificate (stream maps verify_ssl to tls_verify)."""
    try:
        return bool(get_camera_from_entity_id(hass, entity_id).stream_options.get(CONF_VERIFY_SSL))
    except Exception:  # noqa: BLE001 - a camera that is gone sets nothing
        return False


async def _direct(hass, entity_id, source):
    """The URL for the TV; an rtsps camera Home Assistant does not verify also gets its certificate's pin."""
    if _scheme(source) != SECURE or _verifies(hass, entity_id):
        return {"url": source}
    return {"url": source, "cert_sha256": await certificate(source)}


async def typed(video, schemes):
    """A typed stream URL: verify_ssl (default true) false pins the rtsps certificate Home Assistant reads."""
    verify = video.pop(CONF_VERIFY_SSL, True)
    if not isinstance(verify, bool):
        raise ServiceValidationError("verify_ssl must be true or false")
    url = video.get("url")
    secure = isinstance(url, str) and _scheme(url) == SECURE
    if not verify and not secure:
        raise ServiceValidationError("verify_ssl false applies only to an rtsps stream URL")
    if secure and SECURE not in schemes:
        raise ServiceValidationError("Update the TV app to play rtsps streams")
    if not verify:
        try:
            video["cert_sha256"] = await certificate(url)
        except Unreadable as exc:
            raise ServiceValidationError(str(exc)) from None
    return video


def _scheme(source):
    return source.partition(":")[0].lower() or "unknown"


async def resolve(hass, entity_id, transport="auto", schemes=PLAYABLE):
    """Return {"url": source, "cert_sha256"?} or {"webrtc": {"camera", "ice_servers", "data_channel"?}}.

    auto plays the stream source on the TV when the TV can play it (schemes: what every target TV
    plays) and reach its host. Otherwise Home Assistant brokers WebRTC when the camera offers it;
    without WebRTC a playable address is still sent (with one warning), and an unplayable one is
    refused by name. An rtsps source Home Assistant does not verify carries its certificate's pin.
    """
    if transport not in TRANSPORTS:
        raise ServiceValidationError("Select transport auto, stream or webrtc")
    source = None
    unreadable = None
    playable = False
    if transport != "webrtc":
        source = await camera.async_get_stream_source(hass, entity_id)
        playable = bool(source) and tv_plays(source, schemes)
        if playable and (transport == "stream" or not home_only(source)):
            try:
                return await _direct(hass, entity_id, source)
            except Unreadable as exc:
                if transport == "stream":
                    raise ServiceValidationError(f"{exc} for {entity_id}") from None
                # auto: relay it over WebRTC like a stream the TV cannot play.
                unreadable, playable = exc, False
        if transport == "stream":
            raise ServiceValidationError(
                f"The TV cannot play the {_scheme(source)} stream of {entity_id}; use transport auto or webrtc"
                if source
                else f"{entity_id} has no stream source"
            )
    try:
        entity = get_camera_from_entity_id(hass, entity_id)
        webrtc = StreamType.WEB_RTC in entity.camera_capabilities.frontend_stream_types
    except Exception:  # noqa: BLE001 - a missing or off camera has no WebRTC either
        webrtc = False
    if not webrtc:
        if transport == "webrtc":
            raise ServiceValidationError(f"{entity_id} does not support WebRTC in Home Assistant")
        if playable:
            host = urlsplit(source).hostname
            if (entity_id, host) not in _WARNED:
                _WARNED.add((entity_id, host))
                _LOGGER.warning(
                    "%s streams from %s, which TVs usually cannot resolve, and Home Assistant offers no "
                    "WebRTC for it; enable go2rtc or give the camera an address the TV can reach",
                    entity_id,
                    host,
                )
            try:
                return await _direct(hass, entity_id, source)
            except Unreadable as exc:
                unreadable = exc
        if unreadable:
            raise ServiceValidationError(
                f"{unreadable} for {entity_id}, and Home Assistant offers no WebRTC for it"
            )
        raise ServiceValidationError(
            f"The TV cannot play the {_scheme(source)} stream of {entity_id}, and Home Assistant offers no WebRTC for it"
            if source
            else f"{entity_id} has no live stream in Home Assistant: no stream URL and no WebRTC"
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


def _error_summary(err):
    """Short log detail without URLs, credentials, or exception message text."""
    status = getattr(err, "status", None)
    kind = type(err).__name__
    return f"{kind} (HTTP {status})" if isinstance(status, int) else kind


def _has_native_webrtc(entity):
    """True when the camera overrides HA's base WebRTC offer handler instead of using a provider."""
    return (
        getattr(entity, "webrtc_provider", None) is None
        and type(entity).async_handle_async_webrtc_offer is not Camera.async_handle_async_webrtc_offer
    )


async def _fallback_provider(hass, entity):
    """Return a registered HA WebRTC provider (e.g. go2rtc) when a native override has failed."""
    if not _has_native_webrtc(entity):
        return None
    if not (entity.supported_features & CameraEntityFeature.STREAM):
        return None
    try:
        from homeassistant.components.camera.webrtc import async_get_supported_provider
    except ImportError:
        return None
    try:
        return await async_get_supported_provider(hass, entity)
    except Exception:  # noqa: BLE001 - a broken stream_source must not mask the original failure
        return None


async def handle_offer(box, token, entry, attempt, run):
    started = perf_start()
    join = (hashlib.sha256(("herald.perf.v1/" + token).encode()).hexdigest()[:16]
            if started is not None else None)
    seen = set() if started is not None else None

    def span(stage):
        if seen is not None and stage not in seen and _current(box, token, entry, run):
            seen.add(stage)
            _span(stage, started, join=join, attempt=attempt)

    offer_fetched = False
    answered = False

    async def fail_attempt(err):
        summary = _error_summary(err)
        warn_key = (entry["entity_id"], type(err).__name__, getattr(err, "status", None))
        if warn_key not in _OFFER_WARNED:
            _OFFER_WARNED.add(warn_key)
            _LOGGER.warning(
                "Herald WebRTC offer for %s (%s) failed: %s",
                entry["entity_id"],
                str(token)[:6],
                summary,
            )
        _LOGGER.debug("Herald WebRTC offer for %s failed: %s", str(token)[:6], err)
        if not _current(box, token, entry, run):
            return
        delivered = False
        if not answered:
            try:
                await box.request(
                    "POST", f"webrtc/{token}", {"error": "offer_failed", "attempt": attempt}
                )
                delivered = True
            except ApiError as post_err:
                # 404/409 means the TV already moved past this attempt; do not re-trigger on reconcile.
                delivered = post_err.status in (404, 409)
            except Exception:  # noqa: BLE001 - transient loss; allow reconcile to recover
                delivered = False
        if _current(box, token, entry, run):
            _close(box.hass, entry)
            if not answered and not delivered:
                entry["seen"] = attempt - 1

    try:
        span("offer_fetch")
        reply = await box.request("GET", f"webrtc/{token}")
        # The player may have closed, or the entry unloaded, while the offer was in flight.
        if reply.get("attempt") != attempt or not _current(box, token, entry, run):
            return
        offer_fetched = True
        span("offer_fetched")
        entity = get_camera_from_entity_id(box.hass, entry["entity_id"])
        queue = asyncio.Queue()
        session_id = ulid_now()
        # Keep the camera object: closing by entity ID fails once the camera is off or renamed.
        entry["session"], entry["queue"], entry["camera"], entry["provider"] = session_id, queue, entity, None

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

        has_native = _has_native_webrtc(entity)
        in_native_call = has_native
        native_valid = True
        native_error = None
        fallback_started = False
        pending_native_candidates = []

        async def run_fallback(reason_exc, reason_code):
            nonlocal active_session, active_provider, fallback_started, native_valid
            if fallback_started or answered or not _current(box, token, entry, run):
                return
            fallback_started = True
            # Invalidate and release the failed native session BEFORE awaiting provider lookup,
            # so a late native answer or pre-answer candidate cannot reach the TV and corrupt fallback.
            native_valid = False
            pending_native_candidates.clear()
            if entry["session"] == session_id:
                entry["session"] = None
            _end(entity, session_id)
            provider = await _fallback_provider(box.hass, entity)
            if not _current(box, token, entry, run):
                return
            if provider is None:
                if reason_exc is not None:
                    await fail_attempt(reason_exc)
                else:
                    queue.put_nowait({"error": reason_code})
                return
            warn_key = (entry["entity_id"], provider.domain)
            summary = _error_summary(reason_exc) if reason_exc is not None else "WebRTCError"
            if warn_key not in _FALLBACK_WARNED:
                _FALLBACK_WARNED.add(warn_key)
                _LOGGER.warning(
                    "Native WebRTC for %s failed (%s); falling back to Home Assistant's %s provider "
                    "(check the camera integration's WebRTC/stream-name settings)",
                    entry["entity_id"],
                    summary,
                    provider.domain,
                )
            else:
                _LOGGER.debug(
                    "Native WebRTC for %s failed (%s); falling back to %s",
                    entry["entity_id"],
                    reason_code if reason_exc is None else summary,
                    provider.domain,
                )
            span("provider_fallback")
            fb_session = ulid_now()
            active_session = fb_session
            active_provider = provider
            entry["session"], entry["provider"] = fb_session, provider
            try:
                await provider.async_handle_async_webrtc_offer(
                    entity, reply["sdp"], fb_session, make_sender(fb_session, False)
                )
                span("provider_return")
            except asyncio.CancelledError:
                raise
            except Exception as err:  # noqa: BLE001 - report pre-answer fallback failure cleanly
                if answered:
                    _LOGGER.debug(
                        "Herald WebRTC fallback for %s raised after answer: %s",
                        str(token)[:6],
                        err,
                    )
                else:
                    await fail_attempt(err)
            finally:
                if entry["session"] != fb_session:
                    _end(entity, fb_session, provider)

        def make_sender(sid, is_native):
            @callback
            def send_message(message):
                nonlocal answered, native_error, native_valid
                if not _current(box, token, entry, run) or entry["session"] != sid:
                    return  # Drop late messages from a closed or replaced provider session.
                if is_native and not native_valid:
                    return
                data = message.as_dict()
                kind = data.get("type")
                if kind == "answer":
                    answered = True
                    span("provider_answer")
                    queue.put_nowait({"answer": data["answer"]})
                    if is_native and pending_native_candidates:
                        for candidate in pending_native_candidates:
                            queue.put_nowait(candidate)
                        pending_native_candidates.clear()
                elif kind == "candidate":
                    found = data.get("candidate") or {}
                    candidate_body = {
                        "candidate": found.get("candidate", ""),
                        "sdpMid": found.get("sdpMid"),
                        "sdpMLineIndex": found.get("sdpMLineIndex"),
                    }
                    # Hold pre-answer native candidates until the native answer succeeds, so
                    # candidates from a failed native session never leak into a fallback session.
                    if is_native and has_native and not answered:
                        pending_native_candidates.append(candidate_body)
                    else:
                        queue.put_nowait(candidate_body)
                elif kind == "error":
                    code = str(data.get("code") or "error")
                    if is_native and has_native and not answered and not fallback_started:
                        # Invalidate the native sender immediately so no late native answer can race fallback.
                        native_valid = False
                        pending_native_candidates.clear()
                        if in_native_call:
                            native_error = code
                        else:
                            _track(
                                box,
                                run_fallback(None, code),
                                f"herald webrtc fallback {str(token)[:6]}",
                            )
                    else:
                        queue.put_nowait({"error": code})

            return send_message

        active_session = session_id
        active_provider = None
        native_exc = None
        try:
            span("provider_call")
            try:
                await entity.async_handle_async_webrtc_offer(
                    reply["sdp"], session_id, make_sender(session_id, has_native)
                )
            except asyncio.CancelledError:
                raise
            except Exception as err:  # noqa: BLE001 - try HA's registered WebRTC provider before failing
                native_exc = err
                if has_native and not answered:
                    native_valid = False
            finally:
                in_native_call = False

            if (native_exc is not None or native_error is not None) and not answered:
                if not _current(box, token, entry, run):
                    return
                if has_native:
                    await run_fallback(native_exc, native_error)
                elif native_exc is not None:
                    await fail_attempt(native_exc)
                else:
                    queue.put_nowait({"error": native_error})
            else:
                if native_exc is not None:
                    _LOGGER.debug(
                        "Herald WebRTC offer for %s raised after answer: %s",
                        str(token)[:6],
                        native_exc,
                    )
                span("provider_return")
        finally:
            if not fallback_started and entry["session"] != active_session:
                # Closed while the native camera was still opening, whether the open finished or failed:
                # close again now that the provider is done with it.
                _end(entity, active_session, active_provider)
    except asyncio.CancelledError:
        raise
    except Exception as err:  # noqa: BLE001 - never break the event loop
        if offer_fetched:
            await fail_attempt(err)
        else:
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
    queue, session, camera_entity, provider = (
        entry.get("queue"), entry.get("session"), entry.get("camera"), entry.get("provider")
    )
    entry["queue"] = entry["session"] = entry["attempt"] = entry["camera"] = entry["provider"] = entry["run"] = None
    entry["opened"] = 0.0
    if queue is not None:
        queue.put_nowait(None)
    if session is not None and (camera_entity is not None or provider is not None):
        _end(camera_entity, session, provider)


def _end(camera_entity, session, provider=None):
    """Close on the provider or camera object that opened the session, even if it is now off or renamed."""
    try:
        if provider is not None:
            provider.async_close_session(session)
        elif camera_entity is not None:
            camera_entity.close_webrtc_session(session)
    except Exception as err:  # noqa: BLE001
        _LOGGER.debug("Herald WebRTC close failed: %s", err)


def tokens():
    return OrderedDict()
