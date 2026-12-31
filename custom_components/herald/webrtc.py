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
import re
import secrets
import time
from collections import OrderedDict
from datetime import timedelta
from urllib.parse import urlsplit

from homeassistant.components import camera
from homeassistant.components.camera import Camera, CameraEntityFeature, StreamType
from homeassistant.components.camera.helper import get_camera_from_entity_id
from homeassistant.components.http.auth import async_sign_path
from homeassistant.const import CONF_VERIFY_SSL
from homeassistant.core import callback
from homeassistant.exceptions import ServiceValidationError
from homeassistant.helpers.network import get_url
from homeassistant.util.ssl import get_default_no_verify_context
from homeassistant.util.ulid import ulid_now

from . import push_stream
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
TRANSPORTS = ("auto", "stream", "webrtc", "hls", "push", "mjpeg", "snapshot")
# Video transports supported by every TV app; mjpeg/snapshot require TV advertising them in video_transports.
BASE_TRANSPORTS = ("direct", "webrtc", "whep")
IMAGE_TRANSPORTS = ("mjpeg", "snapshot")
EPHEMERAL_TRANSPORTS = ("hls", "mjpeg", "snapshot")
DECODERS = ("auto", "hardware", "software")
SIGNED_CAMERA_TTL = timedelta(minutes=15)
SIGNED_CAMERA_MARGIN = timedelta(minutes=5)
MAX_SIGNED_CAMERA_TTL = timedelta(hours=24, minutes=5)
DEFAULT_STICKY_CAP = 3600
_BUILTIN_DURATIONS = {
    "general": 10,
    "doorbell": 30,
    "camera": 30,
    "alarm": 0,
    "media": 12,
    "announcement": 15,
    "reminder": 12,
    "system": 30,
}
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
_SAFE_SLUG = re.compile(r"^[a-z0-9_]{1,32}$")
_SAFE_CODE = re.compile(r"^[A-Za-z0-9_.-]{1,48}$")
MAX_HEADERS = 8
MAX_HEADER_NAME = 64
MAX_HEADER_VALUE = 2048
MAX_HEADERS_TOTAL = 4096
_HEADER_NAME = re.compile(r"^[A-Za-z0-9!#$%&'*+.^_`|~-]{1,64}\Z")
FORBIDDEN_HEADERS = frozenset({
    "host", "content-length", "transfer-encoding", "connection", "keep-alive",
    "upgrade", "te", "trailer", "proxy-connection", "expect",
})


def stats():
    return {
        "offers": 0,
        "answers": 0,
        "fallbacks": 0,
        "offer_failures": 0,
        "closes": 0,
        "muted_audio_sdps": 0,
        "last_path": None,
        "last_provider": None,
        "last_fallback_reason": None,
        "last_error": None,
    }


def _is_frigate(entity):
    """True for a Frigate integration camera (its native WebRTC relays the offer to Frigate's go2rtc)."""
    try:
        return getattr(getattr(entity, "platform", None), "platform_name", None) == "frigate"
    except Exception:  # noqa: BLE001 - an odd entity is simply not Frigate
        return False


def _provider_domain(provider):
    domain = getattr(provider, "domain", None)
    return domain if isinstance(domain, str) and _SAFE_SLUG.fullmatch(domain) else None


def _safe_error_tag(err, code):
    if err is not None:
        return _error_summary(err)
    if isinstance(code, str) and _SAFE_CODE.fullmatch(code):
        return code
    return "other" if code else None


def _mute_audio_sdp(sdp):
    """Mark m=audio sections inactive so go2rtc skips audio transcoding for muted TV playback."""
    if not isinstance(sdp, str) or "m=audio" not in sdp:
        return sdp
    out = []
    in_audio = False
    for line in sdp.splitlines(keepends=True):
        body = line.rstrip("\r\n")
        eol = line[len(body):]
        if body.startswith("m="):
            in_audio = body.startswith("m=audio ")
            out.append(line)
        elif in_audio and body in ("a=recvonly", "a=sendrecv"):
            out.append("a=inactive" + eol)
        else:
            out.append(line)
    return "".join(out)


_SHARED_AUDIO_EXTMAPS = frozenset({
    "http://www.webrtc.org/experiments/rtp-hdrext/abs-send-time",
    "http://www.ietf.org/id/draft-holmer-rmcat-transport-wide-cc-extensions-01",
    "urn:ietf:params:rtp-hdrext:sdes:mid",
})
_TRANSPORT_WIDE_CC_URI = "http://www.ietf.org/id/draft-holmer-rmcat-transport-wide-cc-extensions-01"
_AUDIO_TRANSPORT_PREFIXES = (
    "a=ice-ufrag:",
    "a=ice-pwd:",
    "a=ice-options:",
    "a=fingerprint:",
    "a=setup:",
)
_DIRECTION_LINES = frozenset({"a=recvonly", "a=sendonly", "a=sendrecv", "a=inactive"})
# Fixed warning hints for known upstream WebRTC API failures. Never interpolate text from the exception.
_ERROR_HINTS = (
    (("invalid offer sdp", "offer must contain"), "camera rejected the SDP offer format"),
    (("resource_exhausted", "rate limit", "too many requests", "(429)"), "upstream API rate limit"),
    (("unauthenticated", "unauthorized", "(401)"), "upstream authentication failed"),
    (("permission_denied", "forbidden", "(403)"), "upstream permission denied"),
    (("failed_precondition", "(412)"), "camera stream precondition failed"),
    (("invalid_argument", "(400)"), "upstream API rejected the request"),
    (("deadline_exceeded", "timed out", "timeout"), "upstream API timed out"),
    (("unavailable", "(503)"), "camera or upstream API unavailable"),
)


def _offer_sdp_for_provider(sdp, muted, domain):
    if muted and domain == "go2rtc":
        return _mute_audio_sdp(sdp)
    return sdp


def _camera_data_channel(entity):
    """Return the camera's configured WebRTC data channel name (e.g. Nest SDM), or None."""
    try:
        cfg = entity.async_get_webrtc_client_configuration()
    except Exception:  # noqa: BLE001 - a camera without client config needs no rewrite
        return None
    channel = getattr(cfg, "data_channel", None)
    if not channel and hasattr(cfg, "to_frontend_dict"):
        try:
            channel = cfg.to_frontend_dict().get("dataChannel")
        except Exception:  # noqa: BLE001
            channel = None
    return channel if isinstance(channel, str) and channel else None


def _split_sdp(sdp):
    eol = "\r\n" if "\r\n" in sdp else "\n"
    raw_lines = sdp.splitlines()
    session = []
    sections = []
    current = None
    for line in raw_lines:
        if line.startswith("m="):
            kind = line[2:].split(" ", 1)[0].lower()
            current = {"kind": kind, "mid": None, "lines": [line]}
            sections.append(current)
        elif current is not None:
            if line.startswith("a=mid:"):
                current["mid"] = line[6:].strip()
            current["lines"].append(line)
        else:
            session.append(line)
    return session, sections, eol


def _unused_mid(sections):
    used = {sec["mid"] for sec in sections if sec["mid"] is not None}
    n = 0
    while str(n) in used:
        n += 1
    return str(n)


def _unused_audio_payload_type(video_section):
    video_pts = set(video_section["lines"][0].split()[3:])
    if "111" not in video_pts:
        return "111"
    for cand in (*range(109, 95, -1), *range(112, 128)):
        pt = str(cand)
        if pt not in video_pts:
            return pt
    return "111"


def _unused_extmap_id(video_section):
    used = set()
    for line in video_section["lines"]:
        if line.startswith("a=extmap:"):
            head = line[9:].split(" ", 1)[0].split("/", 1)[0]
            if head.isdigit():
                used.add(int(head))
    for cand in range(1, 15):
        if cand not in used:
            return cand
    return 1


def _synthetic_audio_section(video_section, mid):
    """Build a minimal recvonly Opus m=audio section sharing the video BUNDLE transport."""
    pt = _unused_audio_payload_type(video_section)
    vlines = video_section["lines"]
    c_line = next((line for line in vlines if line.startswith("c=")), "c=IN IP4 0.0.0.0")
    rtcp_line = next((line for line in vlines if line.startswith("a=rtcp:")), "a=rtcp:9 IN IP4 0.0.0.0")
    transport = [line for line in vlines if line.startswith(_AUDIO_TRANSPORT_PREFIXES)]
    extmaps = []
    has_twcc = False
    for line in vlines:
        if not line.startswith("a=extmap:"):
            continue
        parts = line.split()
        if len(parts) >= 2 and parts[1] in _SHARED_AUDIO_EXTMAPS:
            extmaps.append(line)
            if parts[1] == _TRANSPORT_WIDE_CC_URI:
                has_twcc = True
    if not has_twcc:
        extmaps.append(f"a=extmap:{_unused_extmap_id(video_section)} {_TRANSPORT_WIDE_CC_URI}")
    candidates = [line for line in vlines if line.startswith("a=candidate:") or line == "a=end-of-candidates"]
    return {
        "kind": "audio",
        "mid": mid,
        "lines": [
            f"m=audio 9 UDP/TLS/RTP/SAVPF {pt}",
            c_line,
            rtcp_line,
            *transport,
            f"a=mid:{mid}",
            *extmaps,
            "a=recvonly",
            "a=rtcp-mux",
            f"a=rtpmap:{pt} opus/48000/2",
            f"a=rtcp-fb:{pt} transport-cc",
            f"a=fmtp:{pt} minptime=10;useinbandfec=1",
            *candidates,
        ],
    }


def _adapt_data_channel_offer(sdp):
    """Ensure offers for data-channel cameras (Nest SDM) list audio (recvonly), video, application.

    Returns (offer_sdp, plan). When the TV's offer already matches (audio recvonly, video,
    application, ending with a newline), returns (sdp, None) untouched. Original a=mid values are
    preserved so RTP sdes:mid header extensions keep matching the TV's transceivers; only section
    order and a=group:BUNDLE order change (plus a synthetic recvonly Opus audio section when an
    older LG software-video player omitted m=audio).
    """
    if not isinstance(sdp, str) or "m=" not in sdp:
        return sdp, None
    session, sections, eol = _split_sdp(sdp)
    by_kind = {}
    for sec in sections:
        if sec["kind"] in by_kind:
            return sdp, None
        by_kind[sec["kind"]] = sec
    kinds = [sec["kind"] for sec in sections]
    if kinds == ["audio", "video", "application"]:
        audio_lines = by_kind["audio"]["lines"]
        if "a=recvonly" in audio_lines and not any(
            line in ("a=inactive", "a=sendonly", "a=sendrecv") for line in audio_lines
        ):
            return (sdp if sdp.endswith(("\r\n", "\n")) else sdp + eol), None
    if "video" not in by_kind or "application" not in by_kind:
        return sdp, None
    if any(sec["kind"] not in ("audio", "video", "application") for sec in sections):
        return sdp, None

    video = {"kind": "video", "mid": by_kind["video"]["mid"], "lines": list(by_kind["video"]["lines"])}
    app = {"kind": "application", "mid": by_kind["application"]["mid"], "lines": list(by_kind["application"]["lines"])}
    synthetic_audio_mid = None
    orig_audio_dir = "recvonly"

    if "audio" in by_kind:
        audio_lines = []
        has_dir = False
        for line in by_kind["audio"]["lines"]:
            if line in _DIRECTION_LINES:
                has_dir = True
                if line != "a=recvonly":
                    orig_audio_dir = line[2:]
                audio_lines.append("a=recvonly")
            else:
                audio_lines.append(line)
        if not has_dir:
            audio_lines.append("a=recvonly")
        audio = {"kind": "audio", "mid": by_kind["audio"]["mid"], "lines": audio_lines}
    else:
        synthetic_audio_mid = _unused_mid(sections)
        audio = _synthetic_audio_section(video, synthetic_audio_mid)

    ordered = [audio, video, app]
    ordered_mids = [sec["mid"] for sec in ordered if sec["mid"] is not None]
    new_session = []
    for line in session:
        if line.startswith("a=group:BUNDLE "):
            orig_bundled = set(line[len("a=group:BUNDLE "):].split())
            if synthetic_audio_mid is not None:
                orig_bundled.add(synthetic_audio_mid)
            next_bundled = [mid for mid in ordered_mids if mid in orig_bundled]
            new_session.append(f"a=group:BUNDLE {' '.join(next_bundled)}" if next_bundled else line)
        else:
            new_session.append(line)

    out_lines = [*new_session, *(line for sec in ordered for line in sec["lines"])]
    orig_order = [(sec["kind"], sec["mid"]) for sec in sections]
    plan = {
        "orig_order": orig_order,
        "synthetic_audio_mid": synthetic_audio_mid,
        "orig_audio_dir": orig_audio_dir,
        "tv_index_by_mid": {sec["mid"]: idx for idx, sec in enumerate(sections) if sec["mid"] is not None},
        "tv_index_by_kind": {sec["kind"]: idx for idx, sec in enumerate(sections)},
        "tv_first_mid": sections[0]["mid"] if sections else None,
        "offer_kinds": ["audio", "video", "application"],
    }
    return eol.join(out_lines) + eol, plan


def _restore_data_channel_answer(answer_sdp, plan):
    """Restore an adapted camera answer back to the TV's original m-line and BUNDLE order."""
    if not plan or not isinstance(answer_sdp, str) or "m=" not in answer_sdp:
        return answer_sdp
    session, sections, eol = _split_sdp(answer_sdp)
    by_mid = {sec["mid"]: sec for sec in sections if sec["mid"] is not None}
    by_kind = {sec["kind"]: sec for sec in sections}
    first_ans = sections[0] if sections else None

    restored = []
    for kind, mid in plan["orig_order"]:
        found = by_mid.get(mid) if mid is not None else None
        if found is None:
            found = by_kind.get(kind)
        if found is None:
            return answer_sdp
        lines = list(found["lines"])
        if kind == "audio" and plan["orig_audio_dir"] == "inactive":
            lines = ["a=inactive" if line in _DIRECTION_LINES else line for line in lines]
        restored.append({"kind": found["kind"], "mid": found["mid"], "lines": lines})

    # If the answerer placed shared BUNDLE transport/candidate attributes only on its first m-line
    # (m=audio), carry missing ones onto the TV's first m-line (m=video) before moving/dropping audio.
    if first_ans is not None and restored and restored[0]["mid"] != first_ans["mid"]:
        first_lines = restored[0]["lines"]
        extras = []
        if not any(line.startswith("c=") for line in first_lines) and not any(
            line.startswith("c=") for line in session
        ):
            c_line = next((line for line in first_ans["lines"] if line.startswith("c=")), None)
            if c_line is not None:
                first_lines.insert(1, c_line)
        for prefix in _AUDIO_TRANSPORT_PREFIXES:
            if not any(line.startswith(prefix) for line in first_lines) and not any(
                line.startswith(prefix) for line in session
            ):
                extras.extend(line for line in first_ans["lines"] if line.startswith(prefix))
        if not any(line.startswith("a=candidate:") for line in first_lines):
            cands = [line for line in first_ans["lines"] if line.startswith("a=candidate:")]
            if cands:
                had_eoc = "a=end-of-candidates" in first_lines or "a=end-of-candidates" in first_ans["lines"]
                if "a=end-of-candidates" in first_lines:
                    first_lines[:] = [line for line in first_lines if line != "a=end-of-candidates"]
                extras.extend(cands)
                if had_eoc:
                    extras.append("a=end-of-candidates")
        if extras:
            first_lines.extend(extras)

    kept_mids = {sec["mid"] for sec in restored if sec["mid"] is not None}
    new_session = []
    for line in session:
        if line.startswith("a=group:BUNDLE "):
            ans_bundled = set(line[len("a=group:BUNDLE "):].split())
            next_bundled = [
                sec["mid"] for sec in restored if sec["mid"] is not None and sec["mid"] in kept_mids and sec["mid"] in ans_bundled
            ]
            new_session.append(f"a=group:BUNDLE {' '.join(next_bundled)}" if next_bundled else line)
        else:
            new_session.append(line)

    out_lines = [*new_session, *(line for sec in restored for line in sec["lines"])]
    return eol.join(out_lines) + eol


def _restore_data_channel_candidate(candidate_body, plan):
    """Map trickle ICE candidate sdpMid/sdpMLineIndex back to the TV's original m-line layout."""
    if not plan:
        return candidate_body
    updated = dict(candidate_body)
    mid = updated.get("sdpMid")
    mline = updated.get("sdpMLineIndex")
    if plan["synthetic_audio_mid"] is not None and mid == plan["synthetic_audio_mid"]:
        updated["sdpMid"] = plan["tv_first_mid"]
        if mline is not None:
            updated["sdpMLineIndex"] = 0
        return updated
    if mid is not None and mid in plan["tv_index_by_mid"]:
        if mline is not None:
            updated["sdpMLineIndex"] = plan["tv_index_by_mid"][mid]
        return updated
    if mid is None and isinstance(mline, int) and 0 <= mline < len(plan["offer_kinds"]):
        kind = plan["offer_kinds"][mline]
        if kind in plan["tv_index_by_kind"]:
            updated["sdpMLineIndex"] = plan["tv_index_by_kind"][kind]
        else:
            updated["sdpMid"] = plan["tv_first_mid"]
            updated["sdpMLineIndex"] = 0
    return updated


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
    return {"tokens": {token: entry["entity_id"] for token, entry in box.webrtc.items()
                       if not entry.get("transient")}}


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


def transports_of(boxes):
    """Video transports supported by every target TV (from /v1/status video_transports)."""
    found = None
    for box in boxes:
        data = getattr(box, "data", None) or {}
        raw = data.get("video_transports")
        if not isinstance(raw, list):
            return BASE_TRANSPORTS
        supported = {t for t in raw if isinstance(t, str)}
        if data.get("edition") == "webos" and data.get("stream_push_v1") is False:
            supported.discard("push")
        found = supported if found is None else found & supported
    if not found:
        return BASE_TRANSPORTS
    return tuple(
        t for t in ("direct", "webrtc", "whep", "push", "mjpeg", "snapshot", "fallback") if t in found
    ) or BASE_TRANSPORTS


PLACEHOLDER_REASON = "Home Assistant supplies only a placeholder image for this Nest camera"


def placeholder_only(hass, entity_id):
    """Nest WebRTC returns a bundled PNG for stills. Nest RTSP and other WebRTC cameras can have real stills."""
    try:
        cls = type(get_camera_from_entity_id(hass, entity_id))
    except Exception:  # noqa: BLE001 - let normal availability checks handle missing cameras
        return False
    # Avoid importing the optional Nest integration and its dependencies.
    return cls.__module__ == "homeassistant.components.nest.camera" and cls.__name__ == "NestWebRTCEntity"


def add_fallback(hass, entity_id, resolved, transport, transports, signed_ttl, *, edition=None):
    """Attach a backup stream for timed auto cards when the TV advertises fallback.

    Prefers outbound push fallback (fallback.push) on both url and webrtc sources whenever the TV
    supports push + fallback (works across strict IoT VLANs without TV -> HA access). Falls back
    to HA's signed camera_proxy_stream MJPEG backup for url sources on older receivers, and also
    for WebRTC sources on LG webOS receivers (which accept and fail over to fallback.mjpeg or
    fallback.snapshot on WebRTC and video cards; Android and Tizen reject fallback.mjpeg on WebRTC).
    """
    if (
        transport != "auto"
        or "fallback" not in transports
        or signed_ttl is None
        or placeholder_only(hass, entity_id)
    ):
        return resolved
    if "push" in transports and ("url" in resolved or "webrtc" in resolved):
        return {**resolved, "fallback": {"push": {"camera": entity_id}}}
    allow_image = "url" in resolved or (edition == "webos" and "webrtc" in resolved)
    if not allow_image:
        return resolved
    if "mjpeg" in transports:
        kind = "mjpeg"
    elif edition == "webos" and "snapshot" in transports:
        kind = "snapshot"
    else:
        return resolved
    try:
        backup = _signed_camera_url(hass, entity_id, kind, ttl=signed_ttl)[kind]
    except ServiceValidationError:
        return resolved  # no internal URL: the card still plays its primary stream, just without a backup
    return {**resolved, "fallback": {kind: backup}}


def _internal_base(hass):
    try:
        return get_url(hass, prefer_external=False).rstrip("/")
    except Exception:  # noqa: BLE001
        raise ServiceValidationError("Home Assistant internal URL is not configured") from None


async def _hls_url(hass, entity_id):
    path = await camera.async_request_stream(hass, entity_id, "hls")
    if not isinstance(path, str) or not path:
        raise ServiceValidationError(f"Home Assistant could not start an HLS stream for {entity_id}")
    if path.startswith("/"):
        return {"url": _internal_base(hass) + path}
    return {"url": path}


def _signed_camera_url(hass, entity_id, kind, ttl=SIGNED_CAMERA_TTL):
    prefix = "/api/camera_proxy_stream/" if kind == "mjpeg" else "/api/camera_proxy/"
    signed = async_sign_path(hass, prefix + entity_id, ttl, use_content_user=True)
    return {kind: _internal_base(hass) + signed}


def card_ephemeral_ttl(box, card):
    """Return the signed-URL TTL for a card, or None when the card is uncapped sticky.

    Mirrors Settings.resolve + CardBoard.Entry on the TV: merges built-in category defaults,
    category/look overrides from the TV's latest settings snapshot, and the card's own style.
    A sticky card (duration == 0) with sticky_cap == 0 has no upper lifetime bound and is treated
    like a monitor (returns None -> allow_ephemeral=False).
    """
    settings = (box.snapshots[-1].get("settings") if getattr(box, "snapshots", None) else None) or {}
    categories = {
        row["id"]: row
        for row in (settings.get("categories") or ())
        if isinstance(row, dict) and isinstance(row.get("id"), str)
    }
    looks = {
        row["id"]: row
        for row in (settings.get("looks") or ())
        if isinstance(row, dict) and isinstance(row.get("id"), str)
    }
    raw_aliases = settings.get("look_aliases")
    aliases = raw_aliases if isinstance(raw_aliases, dict) else {}

    def look_style(look_id):
        if not isinstance(look_id, str):
            return None
        resolved_id = aliases.get(look_id, look_id)
        entry = looks.get(resolved_id) if isinstance(resolved_id, str) else None
        return entry.get("style") if isinstance(entry, dict) else None

    cat_id = card.get("category") if isinstance(card.get("category"), str) else "general"
    if cat_id not in categories and cat_id not in _BUILTIN_DURATIONS:
        cat_id = "general"
    cat = categories.get(cat_id) or {}
    duration = _BUILTIN_DURATIONS.get(cat_id, 10)
    sticky_cap = "inherit"

    def apply(patch):
        nonlocal duration, sticky_cap
        if not isinstance(patch, dict):
            return
        d = patch.get("duration")
        if type(d) is int and d >= 0:
            duration = d
        c = patch.get("sticky_cap")
        if c == "inherit" or (type(c) is int and c >= 0):
            sticky_cap = c

    apply(look_style(cat.get("look")))
    apply(cat.get("style"))
    apply(look_style(card.get("look")))
    apply(card.get("style"))

    if duration == 0:
        if sticky_cap == "inherit":
            display = getattr(box, "display", None) or settings.get("display") or {}
            raw_cap = display.get("sticky_cap", DEFAULT_STICKY_CAP)
            cap = raw_cap if type(raw_cap) is int and raw_cap >= 0 else DEFAULT_STICKY_CAP
        else:
            cap = sticky_cap
        if cap == 0:
            return None
        lifetime = cap
    else:
        lifetime = duration

    ttl = timedelta(seconds=lifetime) + SIGNED_CAMERA_MARGIN
    return max(SIGNED_CAMERA_TTL, min(MAX_SIGNED_CAMERA_TTL, ttl))


def _has_native_mjpeg(entity):
    """True when the camera overrides HA's base MJPEG handler instead of polling still images at 2 Hz."""
    return (
        entity is not None
        and type(entity).handle_async_mjpeg_stream is not Camera.handle_async_mjpeg_stream
    )


def validate_headers(headers) -> dict[str, str]:
    """Validate bounded custom HTTP headers without echoing header names or values in errors."""
    if not isinstance(headers, dict) or len(headers) > MAX_HEADERS:
        raise ServiceValidationError("headers must be a map of at most 8 name/value pairs")
    seen: set[str] = set()
    cleaned: dict[str, str] = {}
    total = 0
    for k, v in headers.items():
        if not isinstance(k, str) or not isinstance(v, str):
            raise ServiceValidationError("headers must be a map of at most 8 name/value pairs")
        if len(k) > MAX_HEADER_NAME or _HEADER_NAME.fullmatch(k) is None:
            raise ServiceValidationError("header name is not allowed")
        lower = k.lower()
        if lower in FORBIDDEN_HEADERS:
            raise ServiceValidationError("header name is not allowed")
        if lower in seen:
            raise ServiceValidationError("duplicate header name")
        seen.add(lower)
        if len(v) > MAX_HEADER_VALUE or any(not (c == "\t" or 0x20 <= ord(c) <= 0x7E) for c in v):
            raise ServiceValidationError("header value must be single-line ASCII")
        total += len(k) + len(v)
        if total > MAX_HEADERS_TOTAL:
            raise ServiceValidationError("headers exceed 4096 characters total")
        cleaned[k] = v
    return cleaned


def validate_options(video, transports=BASE_TRANSPORTS):
    """Validate optional per-stream decoder/buffer_ms/headers fields and gate them on 0.7.1+ TVs."""
    if not isinstance(video, dict):
        return
    if "headers" in video:
        if "camera" in video or ("mjpeg" not in video and "snapshot" not in video):
            raise ServiceValidationError("headers apply only to a direct mjpeg or snapshot URL")
        validate_headers(video["headers"])
    if "decoder" in video:
        decoder = video["decoder"]
        if not isinstance(decoder, str) or decoder not in DECODERS:
            raise ServiceValidationError("Select decoder auto, hardware or software")
    if "buffer_ms" in video:
        buf = video["buffer_ms"]
        if type(buf) is not int or not (100 <= buf <= 10000):
            raise ServiceValidationError("buffer_ms must be an integer between 100 and 10000")
    if ("decoder" in video or "buffer_ms" in video) and "mjpeg" not in transports:
        raise ServiceValidationError("Update the TV app to use video decoder or buffer_ms options")


async def typed(video, schemes, transports=BASE_TRANSPORTS):
    """A typed stream URL: verify_ssl (default true) false pins the rtsps certificate Home Assistant reads."""
    validate_options(video, transports)
    if "headers" in video and not video["headers"]:
        video.pop("headers", None)
    verify = video.pop(CONF_VERIFY_SSL, True)
    if not isinstance(verify, bool):
        raise ServiceValidationError("verify_ssl must be true or false")
    for kind in IMAGE_TRANSPORTS:
        if kind in video and kind not in transports:
            raise ServiceValidationError(f"Update the TV app to play {kind} streams")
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


def camera_present(hass, entity_id, get_camera):
    """True when Home Assistant has this camera, as an entity or at least as a state."""
    try:
        entity = get_camera(hass, entity_id)
    except Exception:  # noqa: BLE001
        entity = None
    return entity is not None or hass.states.get(entity_id) is not None


async def resolve(
    hass,
    entity_id,
    transport="auto",
    schemes=PLAYABLE,
    transports=BASE_TRANSPORTS,
    *,
    allow_ephemeral=True,
    signed_ttl=SIGNED_CAMERA_TTL,
):
    """Return {"url": ...}, {"webrtc": ...}, {"mjpeg": ...}, or {"snapshot": ...}.

    auto plays the stream source on the TV when the TV can play it (schemes: what every target TV
    plays) and reach its host. Otherwise Home Assistant brokers WebRTC when the camera offers it.
    For bounded cards (allow_ephemeral=True), auto also falls back to Home Assistant HLS (when
    the camera exposes HLS) or signed MJPEG (when the target TVs advertise mjpeg support and the
    camera provides a native MJPEG stream rather than 2 Hz still polling). Monitors and uncapped
    sticky cards (allow_ephemeral=False) disallow ephemeral HA HLS/MJPEG/snapshot tokens because
    they expire on idle or Home Assistant restart; direct LAN mjpeg:/snapshot:/url: streams remain
    supported there.
    """
    if transport not in TRANSPORTS:
        raise ServiceValidationError("Select transport auto, stream, webrtc, hls, push, mjpeg or snapshot")
    if not allow_ephemeral and transport in EPHEMERAL_TRANSPORTS:
        raise ServiceValidationError(
            f"Camera entity {transport} streams expire on idle or Home Assistant restart; "
            "use a timed or capped show_card, transport webrtc or push, or a direct stream/mjpeg/snapshot URL"
        )
    # Push polls stills when there is no stream source, just like HA's MJPEG proxy.
    if (transport == "push" or transport in IMAGE_TRANSPORTS) and placeholder_only(hass, entity_id):
        raise ServiceValidationError(PLACEHOLDER_REASON)
    if transport == "push":
        if "push" not in transports:
            raise ServiceValidationError("Update the TV app to play push camera streams")
        if not camera_present(hass, entity_id, get_camera_from_entity_id):
            raise ServiceValidationError(f"{entity_id} is unavailable")
        return {"push": {"camera": entity_id}}
    if transport == "webrtc" and "webrtc" not in transports:
        raise ServiceValidationError(
            "This TV does not support WebRTC; use transport auto or push"
        )
    if transport == "hls":
        try:
            return await _hls_url(hass, entity_id)
        except ServiceValidationError:
            raise
        except Exception:  # noqa: BLE001
            raise ServiceValidationError(
                f"Home Assistant could not start an HLS stream for {entity_id}"
            ) from None
    if transport in IMAGE_TRANSPORTS:
        if transport not in transports:
            raise ServiceValidationError(f"Update the TV app to play {transport} camera streams")
        if not camera_present(hass, entity_id, get_camera_from_entity_id):
            raise ServiceValidationError(f"{entity_id} is unavailable")
        return _signed_camera_url(hass, entity_id, transport, ttl=signed_ttl)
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
        stream_types = entity.camera_capabilities.frontend_stream_types
        has_webrtc = StreamType.WEB_RTC in stream_types
        has_hls = StreamType.HLS in stream_types
    except Exception:  # noqa: BLE001 - a missing or off camera has no WebRTC/HLS either
        entity = None
        has_webrtc = False
        has_hls = False
    tv_has_webrtc = "webrtc" in transports
    if not has_webrtc or not tv_has_webrtc:
        if transport == "webrtc":
            raise ServiceValidationError(f"{entity_id} does not support WebRTC in Home Assistant")
        if allow_ephemeral and has_hls:
            try:
                return await _hls_url(hass, entity_id)
            except Exception as err:  # noqa: BLE001
                _LOGGER.debug("HLS fallback failed for %s: %s", entity_id, err)
        if allow_ephemeral and "mjpeg" in transports and _has_native_mjpeg(entity):
            try:
                return _signed_camera_url(hass, entity_id, "mjpeg", ttl=signed_ttl)
            except ServiceValidationError as err:
                _LOGGER.debug("MJPEG fallback skipped for %s: %s", entity_id, err)
        if "push" in transports and not placeholder_only(hass, entity_id):
            return {"push": {"camera": entity_id}}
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
        if has_webrtc and not tv_has_webrtc:
            raise ServiceValidationError(
                f"This TV does not support WebRTC and has no compatible fallback transport for {entity_id}"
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


def bind(box, video, *, transient=False):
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
        _close(box.webrtc.pop(idle))
    fields = dict(webrtc)
    entity_id = fields.pop("camera")
    token = secrets.token_urlsafe(16)
    box.webrtc[token] = _entry(entity_id, "sending")
    if transient:
        box.webrtc[token]["transient"] = True
    _save(box)
    return {**video, "webrtc": {**fields, "token": token}}


def bind_monitor(box, data, *, transient=False):
    streams = data.get("streams", [])
    if box.webrtc_closed:
        raise Closed
    bound = []
    try:
        for stream in streams:
            bound.append(bind(box, stream, transient=True) if transient else bind(box, stream))
    except Exception:
        # A monitor that cannot bind every source is never sent; release what it took.
        for video in bound:
            token = video.get("webrtc", {}).get("token")
            if token in box.webrtc:
                _close(box.webrtc.pop(token))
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
    _close(entry)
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


def _error_hint(err):
    """Return a fixed operator hint for known upstream WebRTC API errors, or None.

    Never echoes exception text, URLs, credentials, project IDs, or device IDs.
    """
    text = str(err)
    if not text and getattr(err, "__cause__", None) is not None:
        text = str(err.__cause__)
    if not text:
        return None
    lower = text.lower()
    for needles, hint in _ERROR_HINTS:
        if any(needle in lower for needle in needles):
            return hint
    return None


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
        _LOGGER.debug("HA WebRTC provider lookup helper unavailable; skipping fallback")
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
    st = getattr(box, "webrtc_stats", None)

    async def fail_attempt(err):
        summary = _error_summary(err)
        hint = _error_hint(err)
        if st is not None:
            st["offer_failures"] += 1
            st["last_error"] = _safe_error_tag(err, None)
        warn_key = (entry["entity_id"], type(err).__name__, getattr(err, "status", None), hint)
        if warn_key not in _OFFER_WARNED:
            _OFFER_WARNED.add(warn_key)
            if hint is not None:
                _LOGGER.warning(
                    "Herald WebRTC offer for %s (%s) failed: %s: %s",
                    entry["entity_id"],
                    str(token)[:6],
                    summary,
                    hint,
                )
            else:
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
            _close(entry)
            if not answered and not delivered:
                entry["seen"] = attempt - 1

    try:
        span("offer_fetch")
        reply = await box.request("GET", f"webrtc/{token}")
        # The player may have closed, or the entry unloaded, while the offer was in flight.
        if reply.get("attempt") != attempt or not _current(box, token, entry, run):
            return
        offer_fetched = True
        offer_muted = reply.get("muted") is True
        if st is not None:
            st["offers"] += 1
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
            nonlocal fallback_started, native_valid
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
                    if st is not None:
                        st["offer_failures"] += 1
                        st["last_error"] = _safe_error_tag(None, reason_code)
                    queue.put_nowait({"error": reason_code})
                return
            fb_domain = _provider_domain(provider)
            fb_sdp = _offer_sdp_for_provider(reply["sdp"], offer_muted, fb_domain)
            if st is not None:
                st["fallbacks"] += 1
                st["last_path"] = "fallback"
                st["last_provider"] = fb_domain
                st["last_fallback_reason"] = _safe_error_tag(reason_exc, reason_code)
                if fb_sdp != reply["sdp"]:
                    st["muted_audio_sdps"] += 1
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
            entry["session"], entry["provider"] = fb_session, provider
            try:
                await provider.async_handle_async_webrtc_offer(
                    entity, fb_sdp, fb_session, make_sender(fb_session, False)
                )
                span("provider_return")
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

        def make_sender(sid, is_native, sdp_plan=None):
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
                    if st is not None:
                        st["answers"] += 1
                        st["last_error"] = None
                    span("provider_answer")
                    answer = _restore_data_channel_answer(data["answer"], sdp_plan)
                    queue.put_nowait({"answer": answer})
                    if is_native and pending_native_candidates:
                        for candidate in pending_native_candidates:
                            queue.put_nowait(candidate)
                        pending_native_candidates.clear()
                elif kind == "candidate":
                    found = data.get("candidate") or {}
                    candidate_body = _restore_data_channel_candidate(
                        {
                            "candidate": found.get("candidate", ""),
                            "sdpMid": found.get("sdpMid"),
                            "sdpMLineIndex": found.get("sdpMLineIndex"),
                        },
                        sdp_plan,
                    )
                    # Hold pre-answer native candidates until the native answer succeeds, so
                    # candidates from a failed native session never leak into a fallback session.
                    if is_native and not answered:
                        pending_native_candidates.append(candidate_body)
                    else:
                        queue.put_nowait(candidate_body)
                elif kind == "error":
                    code = str(data.get("code") or "error")
                    if is_native and not answered and not fallback_started:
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
                        if st is not None:
                            st["offer_failures"] += 1
                            st["last_error"] = _safe_error_tag(None, code)
                        queue.put_nowait({"error": code})

            return send_message

        native_exc = None
        primary_domain = None if has_native else _provider_domain(getattr(entity, "webrtc_provider", None))
        # Frigate's native WebRTC hands the offer to its go2rtc, so a muted card marks audio inactive
        # there too (PLAN-20261209-camera-icons-and-rtsp-setup T10); other native providers keep the SDP.
        mute_domain = "go2rtc" if has_native and _is_frigate(entity) else primary_domain
        sdp_plan = None
        if _camera_data_channel(entity):
            primary_sdp, sdp_plan = _adapt_data_channel_offer(reply["sdp"])
            muted_rewritten = False
        else:
            primary_sdp = _offer_sdp_for_provider(reply["sdp"], offer_muted, mute_domain)
            muted_rewritten = primary_sdp != reply["sdp"]
        if st is not None:
            st["last_path"] = "native" if has_native else "provider"
            st["last_provider"] = primary_domain
            if muted_rewritten:
                st["muted_audio_sdps"] += 1
        try:
            span("provider_call")
            try:
                await entity.async_handle_async_webrtc_offer(
                    primary_sdp, session_id, make_sender(session_id, has_native, sdp_plan)
                )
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
                else:
                    await fail_attempt(native_exc)
            else:
                if native_exc is not None:
                    _LOGGER.debug(
                        "Herald WebRTC offer for %s raised after answer: %s",
                        str(token)[:6],
                        native_exc,
                    )
                span("provider_return")
        finally:
            if not fallback_started and entry["session"] != session_id:
                # Closed while the native camera was still opening, whether the open finished or failed:
                # close again now that the provider is done with it.
                _end(entity, session_id)
    except Exception as err:  # noqa: BLE001 - never break the event loop
        if offer_fetched:
            await fail_attempt(err)
        else:
            _LOGGER.debug("Herald WebRTC offer for %s failed: %s", str(token)[:6], err)
            if _current(box, token, entry, run):
                # Free the attempt so a later reconcile listing it as ready can try it again.
                _close(entry)
                entry["seen"] = attempt - 1


def handle_closed(box, event):
    entry = box.webrtc.get(event.get("token"))
    if entry is not None and event.get("attempt") in (None, entry["attempt"]):
        had_active = entry.get("session") is not None or entry.get("attempt") is not None
        _close(entry)
        st = getattr(box, "webrtc_stats", None)
        if had_active and st is not None:
            st["closes"] += 1


def handle_retired(box, event):
    tokens = event.get("tokens")
    for token in tokens if isinstance(tokens, list) else []:
        entry = box.webrtc.pop(token, None)
        if entry is not None:
            _close(entry)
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
            _close(entry)
        if isinstance(live.get(token), int):
            start_offer(box, {"token": token, "attempt": live[token]})


def _hold(entry):
    entry["state"] = "held"
    entry["held_at"] = time.monotonic()


def sent(box, body, outcome):
    """Record what became of the request carrying these tokens: accepted, refused or unknown."""
    for token in bound_tokens(body):
        entry = box.webrtc.get(token)
        if entry is None:
            continue
        if outcome == "accepted":
            _hold(entry)
        elif outcome == "refused":
            _close(box.webrtc.pop(token))
            _save(box)
        elif entry["state"] == "sending":
            entry["state"] = "loose"


def receiver_restarted(box):
    """A new receiver run has no players and numbers attempts from the start again."""
    for entry in box.webrtc.values():
        _close(entry)
        entry["seen"] = 0


def bound_tokens(body):
    """Retain only opaque handles for the lifetime of a temporary camera tour."""
    return push_stream.collect_tokens(body, "webrtc")


def close_all(box):
    for entry in list(box.webrtc.values()):
        _close(entry)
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


def _close(entry):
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
