"""Temporary check of one HA camera on one TV. Retain no stream or entity details."""

import asyncio
from time import monotonic
from uuid import uuid4

from homeassistant.components import camera as ha_camera
from homeassistant.components.camera import StreamType
from homeassistant.components.camera.helper import get_camera_from_entity_id
from homeassistant.core import callback
from homeassistant.exceptions import HomeAssistantError
from homeassistant.util import dt

from . import diagnostics, services
from .const import DOMAIN
from .webos_playback import _box_stream

_TRANSPORT = {
    "direct": "Direct stream",
    "webrtc": "WebRTC",
    "whep": "WHEP",
    "push": "Push stream",
    "mjpeg": "MJPEG",
    "snapshot": "Snapshot stream",
    "hls": "HLS",
}


ROUTES = {
    "auto": "Automatic",
    "stream": "Direct stream",
    "hls": "HLS through Home Assistant",
    "software": "Direct stream with software decoding",
    "webrtc": "WebRTC through Home Assistant",
    "push": "Push stream through Home Assistant",
    "mjpeg": "MJPEG through Home Assistant",
    "snapshot": "Snapshot stream through Home Assistant",
}
COMPARE_ROUTE = "compare"
COMPARE_LABEL = "Compare supported routes"
PLAYBACK_MODES = {"auto": "Automatic", "protect": "Protect current playback", "quality": "Prefer video quality"}
_COMPARE_CANDIDATES = ("auto", "webrtc", "stream", "hls", "software", "push", "mjpeg", "snapshot")
_DECODER_FREE_ROUTES = ("push", "mjpeg", "snapshot")
_VIDEO_ROUTES = ("auto", "webrtc", "stream", "hls")
CONFIRM_VALUES = ("unknown", "yes", "no")

SINGLE_CARD_DURATION = 12
SINGLE_PREPARE_TIMEOUT = 20
SINGLE_WAIT_TIMEOUT = 16
COMPARE_CARD_DURATION = 6
COMPARE_PREPARE_TIMEOUT = 10
COMPARE_WAIT_TIMEOUT = 9
COMPARE_TOTAL_TIMEOUT = 50
CLEANUP_TIMEOUT = 2.0
CAMERA_PROBE_TIMEOUT = 5.0

_REASON_LABELS = {
    "host": "camera host unreachable",
    "connect": "connection refused or closed",
    "timeout": "timed out waiting for video",
    "login": "camera login rejected",
    "not_found": "stream path not found",
    "status": "camera returned an HTTP error",
    "format": "unsupported video format",
    "decode": "TV video decoder failed",
    "audio": "audio track failed",
    "no_picture": "connected with no video frames",
    "webrtc": "WebRTC negotiation failed",
    "relay": "stream relay failed",
    "certificate": "TLS certificate check failed",
    "tls": "TLS handshake failed",
    "unsupported": "unsupported on this TV",
    "busy": "TV video decoder busy",
    "stall": "video froze after starting",
    "stalled": "video froze after starting",
    "stream_error": "stream playback error",
}
_VISIBLE_LABELS = {
    "unknown": "Unknown (not confirmed)",
    "yes": "Confirmed visible",
    "no": "Not visible (blank or missing)",
}
_PLAYBACK_LABELS = {
    "unknown": "Unknown (not confirmed)",
    "yes": "Confirmed uninterrupted",
    "no": "Interrupted or stopped",
}
_STATUS_LABELS = {
    "ok": "Played",
    "degraded": "Degraded",
    "incomplete": "Incomplete",
    "failed": "Failed",
    "timeout": "Timed out",
    "skipped": "Skipped",
    "unavailable": "Unavailable",
}
_PREVIEW = {
    "not_requested": "No still requested",
    "offered": "Offered, no display time reported",
    "camera_unavailable": "Still camera unavailable",
    "permission_denied": "Still unavailable",
    "missing_timestamp": "Still has no timestamp",
    "stale_timestamp": "Still older than two minutes",
    "future_timestamp": "Still timestamp is in the future",
    "no_internal_url": "Set a Home Assistant internal URL",
    "live_first": "Video started first",
    "failed": "Still could not be displayed",
}


def _box_data(box):
    data = getattr(box, "data", None)
    return data if isinstance(data, dict) else {}


def is_webos_box(box):
    return _box_data(box).get("edition") == "webos"


def _is_non_android_box(box):
    return _box_data(box).get("edition") in ("tizen", "webos")


def _has_internal_url(hass):
    try:
        return bool(services.webrtc._internal_base(hass))
    except Exception:  # noqa: BLE001
        return False


def _supports_software_decoder(box, transports):
    return (
        not _is_non_android_box(box)
        and "direct" in transports
        and "mjpeg" in transports
    )


def _supports_push(box, transports):
    return "push" in transports and _box_data(box).get("stream_push_v1") is not False


def available_routes(hass, box, *, include_compare=True):
    """Filter test routes by receiver edition, advertised transports, and HA capabilities."""
    routes = {"auto": ROUTES["auto"]}
    if box is None:
        return routes
    if include_compare and is_webos_box(box):
        routes[COMPARE_ROUTE] = COMPARE_LABEL
    transports = services.webrtc.transports_of([box])
    has_internal = _has_internal_url(hass)
    if "direct" in transports:
        routes["stream"] = ROUTES["stream"]
        if is_webos_box(box) and has_internal:
            routes["hls"] = ROUTES["hls"]
    if _supports_software_decoder(box, transports):
        routes["software"] = ROUTES["software"]
    if "webrtc" in transports:
        routes["webrtc"] = ROUTES["webrtc"]
    if _supports_push(box, transports):
        routes["push"] = ROUTES["push"]
    if "mjpeg" in transports and has_internal:
        routes["mjpeg"] = ROUTES["mjpeg"]
    if "snapshot" in transports and has_internal:
        routes["snapshot"] = ROUTES["snapshot"]
    return routes


def normalize_confirm(value):
    return value if isinstance(value, str) and value in CONFIRM_VALUES else "unknown"


def _safe_reason(value):
    if not isinstance(value, str):
        return None
    norm = value.strip().lower()
    return norm if norm in _REASON_LABELS else None


def _reason_text(code):
    return _REASON_LABELS.get(code) if isinstance(code, str) else None


def _safe_prepare_reason(exc):
    """Map preparation failures to static sanitized labels without leaking URLs or entity IDs."""
    text = str(exc)
    if services.webrtc.PLACEHOLDER_REASON in text:
        return "the camera supplies a placeholder and has no usable image backup"
    if "Protect current playback" in text:
        return "no compatible software video or image stream for Protect"
    if "internal URL" in text:
        return "Home Assistant internal URL not configured"
    if "does not support WebRTC" in text:
        return "not offered by this camera in Home Assistant"
    if "does not support" in text or "Update the TV app" in text:
        return "not supported by this TV"
    if "no stream source" in text or "no live stream" in text or "cannot play" in text:
        return "camera stream unavailable for this route"
    if "certificate" in text:
        return "TLS certificate check failed"
    if "too many cameras" in text:
        return "TV camera limit reached"
    return "could not prepare this route"


async def _inspect_camera_capabilities(hass, box, camera_entity):
    """Inspect HA camera capabilities without exposing stream URLs or credentials."""
    try:
        entity = get_camera_from_entity_id(hass, camera_entity)
    except Exception:  # noqa: BLE001
        return False, None, False, None
    if entity is None:
        return False, None, False, None
    try:
        stream_types = entity.camera_capabilities.frontend_stream_types
        has_webrtc = StreamType.WEB_RTC in stream_types
        has_hls = StreamType.HLS in stream_types
    except Exception:  # noqa: BLE001
        has_webrtc = has_hls = False
    schemes = services.webrtc.schemes_of([box])
    direct_reason = None
    try:
        async with asyncio.timeout(CAMERA_PROBE_TIMEOUT):
            source = await ha_camera.async_get_stream_source(hass, camera_entity)
    except TimeoutError:
        direct_reason = "timed out reading stream source"
    except Exception:  # noqa: BLE001
        direct_reason = "no direct stream URL in Home Assistant"
    else:
        if not source:
            direct_reason = "no direct stream URL in Home Assistant"
        elif not services.webrtc.tv_plays(source, schemes):
            direct_reason = "stream protocol not supported by this TV"
        elif services.webrtc.home_only(source):
            direct_reason = "stream URL is local to Home Assistant"
    return True, has_webrtc, has_hls, direct_reason


async def plan_routes(hass, box, camera_entity):
    """Return (usable_route_keys, skipped_route_rows) for sequential camera comparison."""
    transports = services.webrtc.transports_of([box])
    has_internal = _has_internal_url(hass)
    has_entity, has_webrtc, has_hls, direct_reason = await _inspect_camera_capabilities(
        hass, box, camera_entity
    )
    placeholder = services.webrtc.placeholder_only(hass, camera_entity)
    run_routes = []
    skipped = []
    for key in _COMPARE_CANDIDATES:
        skip_reason = None
        if key == "auto":
            pass
        elif key == "webrtc":
            if "webrtc" not in transports:
                skip_reason = "not advertised by this TV"
            elif has_entity and has_webrtc is False:
                skip_reason = "not offered by this camera in Home Assistant"
        elif key == "stream":
            if "direct" not in transports:
                skip_reason = "not advertised by this TV"
            elif has_entity and direct_reason:
                skip_reason = direct_reason
        elif key == "hls":
            if "direct" not in transports or not is_webos_box(box):
                skip_reason = "not supported on this TV"
            elif not has_hls:
                skip_reason = "not offered by this camera in Home Assistant"
            elif not has_internal:
                skip_reason = "Home Assistant internal URL not configured"
        elif key == "software":
            if not _supports_software_decoder(box, transports):
                skip_reason = "not supported on this TV"
        elif key in _DECODER_FREE_ROUTES and placeholder:
            skip_reason = services.webrtc.PLACEHOLDER_REASON
        elif key == "push":
            if not _supports_push(box, transports):
                skip_reason = "not advertised by this TV"
        elif key == "mjpeg":
            if "mjpeg" not in transports:
                skip_reason = "not advertised by this TV"
            elif not has_internal:
                skip_reason = "Home Assistant internal URL not configured"
        elif key == "snapshot":
            if "snapshot" not in transports:
                skip_reason = "not advertised by this TV"
            elif not has_internal:
                skip_reason = "Home Assistant internal URL not configured"
        if skip_reason is not None:
            skipped.append({
                "route": key,
                "label": ROUTES[key],
                "status": "unavailable",
                "reason": skip_reason,
            })
        else:
            run_routes.append(key)
    return run_routes, skipped


def _valid_ms(value):
    return type(value) is int and 0 <= value <= 60000


def _valid_seq(value):
    return type(value) is int and 1 <= value <= 10000000


_PLAYING_OUTCOMES = frozenset(("playing", "ended"))
_FAILED_OUTCOMES = frozenset(
    ("failed_before_frame", "failed_after_frame", "timeout", "stall", "fallback", "cancelled")
)


def _find_attempt(wire, seq):
    if not isinstance(wire, dict) or not _valid_seq(seq):
        return None
    for attempt in wire.get("media_attempts") or ():
        if isinstance(attempt, dict) and attempt.get("seq") == seq:
            return attempt
    return None


def _motion_continuations(wire, first, window):
    """Follow explicit switches between software and keyframes in one live snapshot."""
    stages = []
    # The sanitizer preserves attempt order across sequence wrap. A link must move forward.
    order = {stage["seq"]: i for i, stage in enumerate(wire["media_attempts"])}
    current = first
    while current.get("outcome") == "fallback":
        keys = current.get("engine") == "webcodecs_key"
        link = "recovery_seq" if keys else "keyframes_seq"
        following = _find_attempt(wire, current.get(link))
        if (
            not following or order[following["seq"]] <= order[current["seq"]]
            or following.get("mode") != "card"
            or following.get("engine") != ("webcodecs" if keys else "webcodecs_key")
            or not first.get("transport") or following.get("transport") != first["transport"]
            or current.get("failure_reason") != (None if keys else "busy")
            or current.get("fallback_from") or following.get("fallback_from")
            or following.get("age_s", 0) > window + 15
            or not current.get("duration_ms") or not current.get("lg_video", {}).get("drawn")
        ):
            return []
        stages.append(following)
        current = following
    if (current.get("outcome") not in _PLAYING_OUTCOMES or current.get("failure_reason")
            or (current["outcome"] == "ended" and not current.get("duration_ms"))):
        return []
    return stages


def _confirmed_software_stage(stage):
    metrics = stage.get("lg_video", {})
    if not metrics.get("drawn"):
        return False
    if stage.get("engine") == "webcodecs_key":
        return metrics.get("level") == "keys" and metrics.get("reduced_ms", 0) > 0
    return metrics.get("level") in ("full", "reduced", "limited")


def _compatible_primary(check, attempt):
    if not isinstance(attempt, dict) or attempt.get("fallback_from") is not None:
        return False
    outcome = attempt.get("outcome")
    if outcome is None or outcome == "in_progress":
        return False
    if check.backup or check.failed or check.primary_failed:
        return outcome in _FAILED_OUTCOMES
    if check.played:
        return outcome in _PLAYING_OUTCOMES
    return False


def _compatible_fallback(check, attempt):
    if not isinstance(attempt, dict):
        return False
    outcome = attempt.get("outcome")
    if outcome is None or outcome == "in_progress":
        return False
    if check.backup_failed and not check.backup_played:
        return outcome in _FAILED_OUTCOMES
    if check.backup_played and not check.backup_failed:
        return outcome in _PLAYING_OUTCOMES
    if check.failed and not check.played:
        return outcome in _FAILED_OUTCOMES
    if check.played and not check.failed:
        return outcome in _PLAYING_OUTCOMES
    return outcome in (_PLAYING_OUTCOMES | _FAILED_OUTCOMES)


def _attempt_froze(attempt):
    if not isinstance(attempt, dict):
        return False, 0, 0
    freezes = attempt.get("freezes") if type(attempt.get("freezes")) is int and attempt.get("freezes") > 0 else 0
    stalls = attempt.get("stalls") if type(attempt.get("stalls")) is int and attempt.get("stalls") > 0 else 0
    stages = attempt.get("stages_ms")
    has_stall_stage = isinstance(stages, dict) and "stall" in stages
    froze = (
        attempt.get("outcome") in ("stall", "failed_after_frame")
        or freezes > 0
        or stalls > 0
        or has_stall_stage
    )
    return froze, freezes, stalls


def _media_detail(attempt):
    parts = []
    codec = attempt.get("codec")
    if isinstance(codec, str) and codec != "other":
        parts.append(codec)
    w, h = attempt.get("width"), attempt.get("height")
    if type(w) is int and type(h) is int and w > 0 and h > 0:
        parts.append(f"{w}x{h}")
    hw = attempt.get("hw_decoder")
    if hw is True:
        parts.append("hw")
    elif hw is False:
        parts.append("sw")
    return ", ".join(parts)


def _failure_detail(attempt):
    parts = []
    stage = attempt.get("furthest_stage")
    if isinstance(stage, str):
        parts.append(f"stage: {stage}")
    reason = attempt.get("failure_reason")
    if isinstance(reason, str):
        parts.append(f"reason: {reason}")
    return ", ".join(parts)


def last_screen_summary(box):
    """A failed test cannot establish that the TV is asleep."""
    health = box.health.snapshot()
    if "last_screen_on" not in health:
        return ""
    last = "on" if health["last_screen_on"] else "off"
    return (f"\n\n**Last screen report** · {last}, {health['last_screen_age_s']} s ago. "
            "Current state unknown. If you just woke the TV, test again with Herald open.")


def setup_summary(box, integration_version):
    """Use only the filtered reply from this probe, never the full status."""
    status = box.probe_report
    raw_edition = status.get("edition")
    non_android = raw_edition in ("tizen", "webos")
    edition = {
        "standard": "Standard", "remote_shortcut": "Remote shortcut", "play": "Google Play", "tizen": "Tizen", "webos": "webOS"
    }.get(raw_edition, "Unknown edition")
    overlay_denied = "Unavailable" if non_android else "Allow display over other apps"
    overlay = {True: "Allowed", False: overlay_denied}.get(
        status.get("overlay_allowed"), "Unknown"
    )
    lines = [
        f"**TV** · {edition} {status.get('version', 'version unknown')}",
        f"**Herald integration** · {integration_version}",
        f"**Overlay** · {overlay}",
    ]
    if "screen_on" in status:
        on = status["screen_on"]
        timing = ""
        if "screen_changed_s" in status:
            change = "woke" if on else "turned off"
            timing = f" · {change} {status['screen_changed_s']} s ago"
        screen_label = "TV screen" if non_android else "Android screen"
        lines.append(f"**{screen_label}** · {'On' if on else 'Off'}{timing}")
    if (health := getattr(box, "health", None)) is not None:
        latest = next((row for row in reversed(health.snapshot()["recent"])
                       if row["outcome"] not in ("recovered", "receiver restarted")), None)
        if latest:
            lines.append(f"**Last connection issue** · {latest['outcome']} · {latest['age_s']} s ago")
    if raw_edition == "webos":
        lines.extend(_webos_access_lines(status))
    else:
        lines.extend(_app_access_lines(edition, status.get("tv", {})))
    previous = box.last_camera_test or "None since integration startup"
    lines.append(f"**Last successful camera test** · {previous}")
    return "\n\n".join(lines)


def _webos_access_lines(status):
    labels = {True: "Supported", False: "Unavailable"}
    state = status.get("tv_state_v1")
    control = status.get("tv_control_v1")
    lines = [
        f"**TV state** · {labels.get(state, 'Not reported')}",
        f"**TV control** · {labels.get(control, 'Not reported')}",
    ]
    if state is False and control is False:
        lines.append("The media player is unavailable because webOS reports neither TV state nor control.")
    tv = status.get("tv", {})
    if state is True and tv.get("usage_stats_supported") is True:
        app = "Reported" if tv.get("app_reported") else "Open an app on the TV, then test again."
        lines.append(f"**Current app** · {app}")
    lines.append(
        "**Notifications** · These work independently of TV state and control. Unknown is normal before the first send. "
        "If the entity is Unavailable, test again with Herald open on the TV."
    )
    return lines


def _app_access_lines(edition, tv):
    lines = []
    for capability, ready, feature, permission in (
        ("usage_stats_supported", "usage_stats_allowed", "Current app", "Usage access"),
        ("notification_listener_supported", "notification_listener_connected", "Now playing", "Notification access"),
    ):
        if edition in ("Standard", "Google Play") and tv.get(capability) is not True:
            state = "Requires the Remote shortcut APK"
        elif tv.get(capability) is False:
            state = "Unavailable on this TV"
        elif tv.get(capability) is not True:
            state = "This TV version did not report support"
        elif ready == "notification_listener_connected" and tv.get("notification_listener_allowed") is False:
            state = "Check Notification access in Herald → Setup → Now playing"
        elif tv.get(ready) is True:
            if ready == "notification_listener_connected":
                state = ("Connected. Playback session reported" if tv.get("media_reported")
                         else "Connected. Play something in an app that shares playback, then test again")
            else:
                state = ("Allowed. Current app reported" if tv.get("app_reported")
                         else "Allowed. Open an app on the TV, then test again")
        elif ready == "notification_listener_connected" and tv.get("notification_listener_allowed") is True:
            state = "Access allowed, waiting for Android. If this persists, reopen Herald and check again"
        elif tv.get(ready) is not False:
            state = "Access status unavailable"
        else:
            state = f"Check {permission} in TV settings or Herald → Setup → {feature}"
        lines.append(f"**{feature}** · {state}")
    if tv.get("usage_stats_supported") is True or tv.get("notification_listener_supported") is True:
        lines.append("Both are optional and work without MQTT or Pro.")
    return lines


class Observation:
    """Only bounded timings and protocol states may reach the support summary."""

    def __init__(self):
        self.finished = asyncio.Event()
        self.first_ms = self.still_ms = self.prepare_ms = None
        self.preview = "not_requested"
        self.played = self.failed = self.backup = self.skipped = False
        self.froze = self.primary_froze = self.backup_froze = self.timed_out = False
        self.primary_failed = self.backup_played = self.backup_failed = False
        self.failure_reason = self.fallback_reason = None
        self.diagnostic_seq = None
        self.fallback_diagnostic_seq = None
        self.freeze_count = 0
        self.stall_count = 0

    @property
    def backup_started(self):
        return self.backup and self.backup_played and not self.backup_failed

    @property
    def incomplete(self):
        return self.timed_out and not self.finished.is_set()

    @property
    def recovered_on_backup(self):
        return self.backup_started and not self.incomplete

    def record(self, event):
        kind = event.get("type")
        if self.finished.is_set() or (kind == "card.media" and "stream_index" in event):
            return
        if kind == "card.skipped":
            self.skipped = True
            self.finished.set()
            return
        if kind == "card.ended":
            self.finished.set()
            # A reconnect can deliver only the final TV summary.
            details = event.get("camera")
            if not isinstance(details, dict):
                return
            if self.still_ms is None and _valid_ms(details.get("still_ms")):
                self.still_ms = details["still_ms"]
            if details.get("preview") in ("live_first", "failed"):
                self.preview = details["preview"]
            if details.get("fallback"):
                self.backup = True
                fb_reason = _safe_reason(details.get("fallback"))
                if fb_reason and not self.fallback_reason:
                    self.fallback_reason = fb_reason
            reason = _safe_reason(details.get("failure"))
            if reason and not self.failure_reason:
                self.failure_reason = reason
            state = details.get("playback")
            if state == "failed_after_frame":
                self.failed = True
                self.played = True
                self.froze = True
                if self.backup:
                    self.backup_failed = True
                    self.backup_froze = True
                else:
                    self.primary_failed = True
                    self.primary_froze = True
            elif state == "failed_before_frame":
                self.failed = True
                if self.backup:
                    self.backup_failed = True
                else:
                    self.primary_failed = True
            elif state == "playing":
                self.played = True
                if self.backup:
                    self.backup_played = True
            ms = details.get("first_frame_ms")
            if self.first_ms is None and _valid_ms(ms):
                self.first_ms = ms
                self.played = True
                if self.backup and not self.backup_failed:
                    self.backup_played = True
            return
        if kind == "card.media" and event.get("kind") == "image":
            if event.get("state") == "shown" and self.still_ms is None and _valid_ms(event.get("ms")):
                self.still_ms = event["ms"]
            elif event.get("state") == "failed":
                self.preview = "failed"
            return
        if kind == "card.media" and event.get("kind") == "video":
            details = event
            state = details.get("state")
            is_fallback = bool(details.get("fallback"))
            if is_fallback:
                self.backup = True
                fb_reason = _safe_reason(details.get("fallback"))
                if fb_reason and not self.fallback_reason:
                    self.fallback_reason = fb_reason
            reason = _safe_reason(details.get("failure"))
            if reason:
                self.failure_reason = reason
            playing = state == "playing"
            if playing:
                self.played = True
                if is_fallback:
                    self.backup_played = True
                    self.backup_failed = False
            elif state in ("failed", "stalled"):
                after_first = details.get("after_first_frame") is True
                froze_now = False
                if state == "stalled" or reason in ("stall", "stalled"):
                    froze_now = True
                    if state == "stalled" and not self.failure_reason:
                        self.failure_reason = "stall"
                if after_first or self.played:
                    self.played = True
                    froze_now = True
                if froze_now:
                    self.froze = True
                self.failed = True
                if is_fallback or self.backup_played:
                    self.backup_failed = True
                    if froze_now:
                        self.backup_froze = True
                else:
                    self.primary_failed = True
                    if froze_now:
                        self.primary_froze = True
            seq = details.get("diagnostic_seq")
            if _valid_seq(seq):
                if is_fallback:
                    self.fallback_diagnostic_seq = seq
                else:
                    self.diagnostic_seq = seq
            ms = details.get("ms") if playing else None
            if self.first_ms is None and _valid_ms(ms):
                self.first_ms = ms
            return

    def apply_diagnostics(self, primary, fallback):
        for is_fb, attempt in ((False, primary), (True, fallback)):
            if not isinstance(attempt, dict):
                continue
            froze, freezes, stalls = _attempt_froze(attempt)
            # A startup timeout can record a stall before any picture existed.
            # Keep real freezes and all evidence from the backup itself.
            if (not is_fb and self.recovered_on_backup and not freezes
                    and attempt.get("outcome") in ("timeout", "failed_before_frame", "fallback")
                    and "first_frame_ms" not in attempt):
                froze = False
            if froze:
                self.froze = True
                if is_fb:
                    self.backup_froze = True
                else:
                    self.primary_froze = True
                self.freeze_count += freezes
                self.stall_count += stalls
            if self.failure_reason is None:
                reason = _safe_reason(attempt.get("failure_reason"))
                if reason:
                    self.failure_reason = reason

    def status_code(self):
        if self.skipped:
            return "skipped"
        if self.failed and not self.backup_started:
            return "failed"
        if self.incomplete:
            return "incomplete" if (self.played or self.backup_started) else "timeout"
        if self.recovered_on_backup:
            return "degraded"
        if self.played and self.froze:
            return "degraded"
        if self.played:
            return "ok"
        return "timeout"

    def report(self, transport, offered):
        if self.skipped:
            outcome = "Skipped. Make sure the TV is awake and check Do Not Disturb."
        elif self.backup_started:
            if self.backup_froze:
                outcome = "The main feed failed. The backup started, then froze."
            elif self.primary_froze:
                outcome = "The main feed froze. The TV reported playback on the backup."
            elif self.primary_failed:
                outcome = "The main feed failed. The TV reported playback on the backup."
            else:
                outcome = "The TV switched to the backup view and reported playback."
        elif self.failed:
            if self.played:
                outcome = (
                    "Video started, then froze or stopped. Try a lower resolution."
                    if self.froze else
                    "Video started, then stopped. Try a lower resolution."
                )
            else:
                outcome = "Video failed before the first frame. Check the camera in Home Assistant."
        elif self.played and self.froze:
            outcome = "Video started, then froze or stalled."
        elif self.played:
            outcome = "The TV reported video playback."
        else:
            outcome = "No video result from the TV. Check the connection and try again."
        if self.incomplete and (self.played or self.backup_started or self.failed):
            outcome = f"{outcome} The test timed out."
        timing = "Unknown" if self.first_ms is None else f"{self.first_ms} ms"
        backup = "Not offered for this stream"
        if self.backup:
            backup = "Backup stream attempted"
        elif offered:
            backup = "Available. The TV didn’t report a switch."
        return {
            "outcome": outcome,
            "preparation": "Unknown" if self.prepare_ms is None else f"{self.prepare_ms} ms",
            "still": (f"{self.still_ms} ms" if self.still_ms is not None
                      else _PREVIEW.get(self.preview, "Unknown")),
            "transport": _TRANSPORT.get(transport, "Unknown"),
            "timing": timing,
            "backup": backup,
        }


def _active_box(hass, entry):
    box = getattr(entry, "runtime_data", None)
    if box is None or hass.data.get(DOMAIN, {}).get("boxes", {}).get(box.device_id) is not box:
        return None
    if getattr(box, "auth_failed", False) or getattr(box, "webrtc_closed", False):
        return None
    return box


async def _dismiss_card(hass, box, card_id):
    """Best-effort dismiss of an active test card on interruption, timeout, or handoff."""
    if not card_id or box is None:
        return
    if hass.data.get(DOMAIN, {}).get("boxes", {}).get(box.device_id) is not box:
        return
    if getattr(box, "auth_failed", False) or getattr(box, "webrtc_closed", False):
        return
    try:
        async with asyncio.timeout(CLEANUP_TIMEOUT):
            await box.request("DELETE", f"cards/{card_id}")
    except Exception:  # noqa: BLE001 - best-effort cleanup never masks test results or cancel
        pass


def _unavailable_route_result(route, reason):
    label = ROUTES.get(route, "Unknown")
    return {
        "route": route,
        "label": label,
        "transport": None,
        "transport_label": label,
        "status": "unavailable",
        "first_ms": None,
        "timing": "Unknown",
        "prepare_ms": None,
        "preparation": "Unknown",
        "still": _PREVIEW["not_requested"],
        "backup": False,
        "backup_offered": False,
        "backup_text": "Not offered for this stream",
        "recovered_on_backup": False,
        "froze": False,
        "backup_froze": False,
        "freeze_count": 0,
        "stall_count": 0,
        "timed_out": False,
        "incomplete": False,
        "reason": reason,
        "reason_code": None,
        "stage": None,
        "media_detail": "",
        "outcome": f"Unavailable ({reason}).",
        "report": None,
    }


async def _run_one(
    hass,
    entry,
    camera,
    user_id,
    route="auto",
    still=None,
    *,
    duration=SINGLE_CARD_DURATION,
    prepare_timeout=SINGLE_PREPARE_TIMEOUT,
    wait_timeout=SINGLE_WAIT_TIMEOUT,
    update_last=True,
    catch_prepare_error=False,
    trial_mode=None,
    window=0,
):
    box = _active_box(hass, entry)
    if box is None:
        return None
    usable = available_routes(hass, box, include_compare=False)
    if route not in usable:
        if catch_prepare_error and route in ROUTES:
            return _unavailable_route_result(route, "not supported on this TV")
        return None
    card_id = "check_" + uuid4().hex
    check = Observation()
    start_stream = _box_stream(box)
    may_be_active = False
    ready = asyncio.Event()
    playing_at = None
    ended_at = None
    first_seq = None
    observed = 0

    @callback
    def receive(event):
        nonlocal playing_at, ended_at, first_seq
        data = event.data
        if data.get("entry_id") == entry.entry_id and data.get("id") == card_id:
            check.record(data)
            if not trial_mode or ended_at is not None:
                return
            if check.finished.is_set():
                ended_at = monotonic()
                ready.set()
            elif (not ready.is_set() and data.get("type") == "card.media"
                  and data.get("kind") == "video" and "stream_index" not in data
                  and data.get("state") == "playing"):
                playing_at = monotonic()
                first_seq = data.get("diagnostic_seq")
                ready.set()

    # The TV can report the first frame before the HTTP acknowledgement arrives.
    unsubscribe = hass.bus.async_listen("herald_event", receive)
    try:
        try:
            async with asyncio.timeout(prepare_timeout):
                start = monotonic()
                await services.check_camera(hass, camera, user_id)
                if hass.states.get(camera) is None:
                    return None
                source = {"camera": camera, "muted": True, "transport": route}
                if route == "software":
                    source.update(transport="stream", decoder="software")
                elif not trial_mode and route == "auto" and services.webos_playback.decoder_policy_known(box):
                    source["decoder"] = "auto"
                if still:
                    source["preview_camera"] = still
                draft, check.preview = await services.prepare_preview(hass, {
                    "id": card_id,
                    "title": "Camera test",
                    "video": source,
                    "style": {"duration": duration, "sound": "none", "audio_focus": "none"},
                }, user_id)
                # A user-initiated comparison exercises the requested route: a named one on LG's own
                # player, Automatic with the decoder left to the TV. It goes through send_bound
                # directly, so it never registers a training attempt.
                if is_webos_box(box):
                    draft["webos_playback"] = trial_mode or "quality"
                card = await services.prepare_for_tv(
                    hass, box, draft, check.preview, playback_meta={"trial": True} if trial_mode else None
                )
                check.prepare_ms = round(1000 * (monotonic() - start))
        except (services.Failure, HomeAssistantError, TimeoutError) as exc:
            if isinstance(exc, services.Failure) and "TV unloaded" in str(exc):
                return None
            if "Camera access denied" in str(exc) or "Select a camera entity" in str(exc):
                return None
            if catch_prepare_error:
                reason = "timed out preparing route" if isinstance(exc, TimeoutError) else _safe_prepare_reason(exc)
                return _unavailable_route_result(route, reason)
            return None

        try:
            async with asyncio.timeout(prepare_timeout):
                may_be_active = True
                reply = await services.send_bound(box, "cards", card)
        except services.Failure as exc:
            status_code = exc.reply.get("status") if isinstance(exc.reply, dict) else 0
            if 400 <= status_code < 500 and not exc.lost:
                may_be_active = False
            return None
        except (HomeAssistantError, TimeoutError):
            return None

        if not isinstance(reply, dict) or reply.get("id") != card_id:
            return None
        if reply.get("state") == "skipped":
            may_be_active = False
            check.record({"type": "card.skipped"})
        elif trial_mode:
            # Count only time after a playing event. A still, an HTTP acknowledgement
            # or an end-of-card summary cannot establish a stable observation.
            try:
                async with asyncio.timeout(max(0, SINGLE_CARD_DURATION - (monotonic() - start))):
                    await ready.wait()
            except TimeoutError:
                check.timed_out = True
            if playing_at is not None and playing_at - start <= SINGLE_CARD_DURATION:
                try:
                    async with asyncio.timeout(max(0, window - (monotonic() - playing_at))):
                        await check.finished.wait()
                except TimeoutError:
                    pass  # Reaching the selected observation window is the normal exit.
                end = ended_at if ended_at is not None else monotonic()
                observed = min(window, max(0, end - playing_at))
            else:
                check.timed_out = True
        else:
            # Observe the entire test so a later stall is distinguishable from no start.
            try:
                async with asyncio.timeout(wait_timeout):
                    await check.finished.wait()
            except TimeoutError:
                if not check.finished.is_set():
                    check.timed_out = True
    finally:
        unsubscribe()
        if may_be_active and not check.finished.is_set():
            await _dismiss_card(hass, box, card_id)

    # Discard stale results if the TV entry unloaded or reloaded while the test ran.
    if _active_box(hass, entry) is not box or (trial_mode and _box_stream(box) != start_stream):
        return None

    primary = None
    fallback = None
    continuations = []
    has_diag_seq = _valid_seq(check.diagnostic_seq) or _valid_seq(check.fallback_diagnostic_seq)
    if (
        (box.data or {}).get("diagnostics_v1") is True
        and not check.skipped
        and has_diag_seq
        and _box_stream(box) == start_stream
    ):
        try:
            wire, meta = await diagnostics.fetch_receiver_diagnostics(box, timeout=3.0)
            if (
                wire is not None
                and meta.get("source") == "live"
                and _box_stream(box) == start_stream
            ):
                primary = _find_attempt(wire, check.diagnostic_seq)
                # Switching to or from keyframes ends an attempt while the same card keeps playing.
                if (
                    trial_mode and check.played and not check.backup and primary
                    and check.diagnostic_seq == first_seq and primary.get("outcome") == "fallback"
                    and primary.get("engine") in ("webcodecs", "webcodecs_key")
                ):
                    continuations = _motion_continuations(wire, primary, window)
                elif not _compatible_primary(check, primary):
                    primary = None
                fallback = _find_attempt(wire, check.fallback_diagnostic_seq)
                if not _compatible_fallback(check, fallback):
                    fallback = None
                check.apply_diagnostics(primary, fallback)
                for stage_attempt in continuations:
                    check.apply_diagnostics(stage_attempt, None)
        except Exception:  # noqa: BLE001 - optional enrichment never breaks camera_test
            pass

    video = card["video"]
    transport_kind = services._video_transport_kind(video)
    offered = "fallback" in video
    result = check.report(transport_kind, offered)
    if route == "software":
        result["transport"] += " (software requested)"

    media_detail = ""
    stage = None
    added_diag_failure = False
    if primary is not None:
        if primary.get("outcome") in _PLAYING_OUTCOMES or (
            check.played and not check.backup
        ):
            detail = _media_detail(primary)
            if detail:
                media_detail = detail
                result["transport"] += f" · {detail}"
        if check.failed or check.backup:
            fdetail = _failure_detail(primary)
            if isinstance(primary.get("furthest_stage"), str):
                stage = primary["furthest_stage"]
            if fdetail:
                result["outcome"] += f" ({fdetail})"
                added_diag_failure = True
    if fallback is not None and check.backup:
        if check.played:
            fb_detail = _media_detail(fallback)
            if fb_detail:
                result["backup"] += f" · {fb_detail}"
        if (check.failed or check.froze) and not added_diag_failure:
            fdetail = _failure_detail(fallback)
            if isinstance(fallback.get("furthest_stage"), str) and stage is None:
                stage = fallback["furthest_stage"]
            if fdetail:
                result["outcome"] += f" ({fdetail})"
                added_diag_failure = True

    reason_code = check.failure_reason or check.fallback_reason
    reason_label = _reason_text(reason_code)
    status_code = check.status_code()
    if (
        not added_diag_failure
        and reason_label
        and (check.failed or check.backup or check.froze)
        and not (check.froze and reason_code in ("stall", "stalled"))
    ):
        result["outcome"] += f" ({reason_label})"
    if status_code == "timeout" and reason_label is None:
        reason_code = "timeout"
        reason_label = _reason_text("timeout")
    elif status_code == "incomplete" and reason_label is None:
        reason_label = "test timed out"

    result["previous"] = box.last_camera_test or "None since integration startup"
    if (
        update_last
        and not is_webos_box(box)
        and check.played
        and not check.failed
        and not check.skipped
        and not check.froze
        and not check.incomplete
    ):
        stamp = dt.now().strftime("%Y-%m-%d %H:%M %Z")
        box.last_camera_test = (
            f"{stamp} · {result['transport']} · first frame {result['timing']}"
            + (" · backup attempted" if check.backup else "")
        )

    row = {
        "route": route,
        "label": ROUTES.get(route, "Unknown"),
        "transport": transport_kind,
        "transport_label": result["transport"],
        "status": status_code,
        "first_ms": check.first_ms,
        "timing": result["timing"],
        "prepare_ms": check.prepare_ms,
        "preparation": result["preparation"],
        "still": result["still"],
        "backup": check.backup,
        "backup_offered": offered,
        "backup_text": result["backup"],
        "recovered_on_backup": check.recovered_on_backup,
        "froze": check.froze,
        "backup_froze": check.backup_froze,
        "freeze_count": check.freeze_count,
        "stall_count": check.stall_count,
        "timed_out": check.timed_out,
        "incomplete": check.incomplete,
        "reason": reason_label,
        "reason_code": reason_code,
        "stage": stage,
        "media_detail": media_detail,
        "outcome": result["outcome"],
        "report": result,
    }
    if trial_mode:
        attempt = fallback if check.backup else primary
        metrics = (attempt or {}).get("lg_video", {})
        engine = (attempt or {}).get("engine")
        final = continuations[-1] if continuations else attempt
        duration_ms = (final or {}).get("duration_ms")
        if continuations:
            # Keep the original startup measurements. Each engine starts its own counters.
            stages = [attempt, *continuations]
            metrics = {
                **metrics, "level": final.get("lg_video", {}).get("level"),
                **{k: sum(s.get("lg_video", {}).get(k, 0) for s in stages) for k in ("drawn", "reduced_ms")},
            }
            if duration_ms is not None:
                duration_ms += sum(s["duration_ms"] for s in stages[:-1])
        busy = bool(attempt and (
            attempt.get("failure_reason") == "busy" or engine == "webcodecs_key"
            or metrics.get("level") == "keys" or "first_busy_ms" in metrics
        ))
        # The first playing event anchors this card. An active attempt has no
        # terminal duration yet, so the observation window still has to elapse.
        complete = bool(
            observed >= window and attempt and attempt.get("mode") == "card"
            and _valid_seq(first_seq) and attempt.get("seq") == first_seq
            and final.get("outcome") in _PLAYING_OUTCOMES
            and (duration_ms is None or duration_ms >= window * 1000)
            and (not busy or (
                (continuations or engine == "webcodecs_key")
                and all(_confirmed_software_stage(s) for s in [attempt, *continuations])
            ))
            and ("age_s" not in attempt or attempt["age_s"] <= window + 15)
            and (not check.backup or not check.diagnostic_seq or primary is not None)
            and start_stream and _active_box(hass, entry) is box
            and _box_stream(box) == start_stream and not check.incomplete and not check.skipped
            and not (engine in ("webcodecs", "webcodecs_key") and metrics.get("drawn") == 0)
        )
        row.update(
            mode=trial_mode, complete=complete, observed=int(observed), window=window,
            engine=engine, metrics=metrics, busy=busy,
            image=check.backup or transport_kind in _DECODER_FREE_ROUTES,
        )
    return row


async def run_playback_trial(hass, entry, camera, user_id, mode, seconds, still=None):
    """Exercise one real LG policy without training adaptive playback or saving settings."""
    box = _active_box(hass, entry)
    if not is_webos_box(box) or mode not in PLAYBACK_MODES or type(seconds) is not int or seconds not in (30, 60):
        return None
    failed = dict(mode=mode, complete=False, observed=0, window=seconds, status="unavailable")
    if box.camera_trial is not None:
        return dict(failed, outcome="A camera check is already running on this TV.")
    box.camera_trial = asyncio.current_task()
    try:
        async with asyncio.timeout(seconds + 15):
            result = await _run_one(
                hass, entry, camera, user_id, still=still, duration=seconds + SINGLE_CARD_DURATION,
                prepare_timeout=SINGLE_CARD_DURATION, update_last=False, catch_prepare_error=True,
                trial_mode=mode, window=seconds,
            )
        if not result:
            return dict(failed, outcome="The camera or TV became unavailable.")
        return {**failed, **result}
    except TimeoutError:
        return dict(failed, outcome="The test reached its time limit.")
    finally:
        box.camera_trial = None


def trial_summary(row):
    """Describe what was measured without interpreting a decode as proof of placement."""
    parts = [PLAYBACK_MODES[row["mode"]], f'{row["observed"]}/{row["window"]} s']
    if row.get("transport"):
        parts.extend((row["transport_label"], f'first frame {row["timing"]}'))
    if row.get("image"):
        parts.append("Image backup" if row.get("backup") else "Image stream")
    elif row.get("engine") in ("webcodecs", "webcodecs_key"):
        parts.append("Software video")
    elif row.get("engine") == "webview":
        parts.append("LG player")
    metrics = row.get("metrics", {})
    if row.get("busy"):
        at = metrics.get("first_busy_ms")
        parts.append("Switched to keyframes" + (f" after {at / 1000:g} s" if at is not None else ""))
    if metrics.get("reduced_ms"):
        parts.append(f'Reduced motion for {metrics["reduced_ms"] / 1000:g} s')
        if metrics.get("level") == "full":
            parts.append("Full motion resumed")
        elif row.get("busy") and metrics.get("level") in ("limited", "reduced"):
            parts.append("Video resumed at a lower frame rate")
    if "handoff_ms" in metrics:
        parts.append(f'Preview to LG player {metrics["handoff_ms"]} ms')
    if "drawn" in metrics:
        parts.append(f'{metrics["drawn"]} pictures drawn')
    if not row["complete"] and (row.get("status") == "ok" or row.get("recovered_on_backup")):
        if row["observed"] < row["window"]:
            parts.append("Playback ended early")
        else:
            parts.append("Missing continuous playback evidence")
    if row.get("status") != "ok":
        parts.append(row["outcome"])
    if "placement" in row:
        parts.append({"card": "In card", "origin": "Wrong position", "empty": "Blank"}.get(
            row["placement"], "Position unconfirmed"
        ))
        parts.append({"yes": "Programme continued", "no": "Programme interrupted"}.get(
            row["continued"], "Continuity unconfirmed"
        ))
        parts.append({"yes": "Motion acceptable", "no": "Motion uneven"}.get(
            row["smooth"], "Motion unconfirmed"
        ))
    return " · ".join(parts)


def trial_recommendation(rows):
    """Only completed trials with three affirmative answers can become a preference."""
    eligible = [
        row for row in rows if row["complete"] and not row.get("froze")
        and (row["status"] == "ok" or row.get("recovered_on_backup"))
        and row.get("placement") == "card" and row.get("continued") == row.get("smooth") == "yes"
    ]
    if not eligible:
        return None
    return min(eligible, key=lambda row: (
        row["image"], row["metrics"].get("reduced_ms", 0),
        row["first_ms"] if row["first_ms"] is not None else 60001,
        ("protect", "auto", "quality").index(row["mode"]),
    ))


async def run(hass, entry, camera, user_id, route="auto", still=None):
    row = await _run_one(
        hass,
        entry,
        camera,
        user_id,
        route,
        still,
        duration=SINGLE_CARD_DURATION,
        prepare_timeout=SINGLE_PREPARE_TIMEOUT,
        wait_timeout=SINGLE_WAIT_TIMEOUT,
        update_last=True,
        catch_prepare_error=False,
    )
    return row["report"] if row is not None else None


async def run_route(hass, entry, camera, user_id, route="auto", still=None):
    """Run one muted route check and return a sanitized structured result."""
    return await _run_one(
        hass,
        entry,
        camera,
        user_id,
        route,
        still,
        duration=SINGLE_CARD_DURATION,
        prepare_timeout=SINGLE_PREPARE_TIMEOUT,
        wait_timeout=SINGLE_WAIT_TIMEOUT,
        update_last=False,
        catch_prepare_error=False,
    )


async def compare(hass, entry, camera, user_id, still=None):
    """Run usable routes sequentially on one TV with bounded time, cleanup and isolated observations."""
    box = _active_box(hass, entry)
    if box is None:
        return None
    try:
        await services.check_camera(hass, camera, user_id)
    except HomeAssistantError:
        return None
    if hass.states.get(camera) is None:
        return None

    routes_to_run, skipped = await plan_routes(hass, box, camera)
    deadline = monotonic() + COMPARE_TOTAL_TIMEOUT
    results = []
    truncated = False

    for index, route in enumerate(routes_to_run):
        if _active_box(hass, entry) is not box:
            return None
        remaining = deadline - monotonic()
        try:
            if remaining <= 0:
                raise TimeoutError
            # Include preparation, sending and diagnostics in the same budget.
            # Cancellation still runs the per-card bounded cleanup in _run_one.
            async with asyncio.timeout(remaining):
                row = await _run_one(
                    hass, entry, camera, user_id, route, still,
                    duration=COMPARE_CARD_DURATION,
                    prepare_timeout=COMPARE_PREPARE_TIMEOUT,
                    wait_timeout=COMPARE_WAIT_TIMEOUT,
                    update_last=False,
                    catch_prepare_error=True,
                )
        except TimeoutError:
            truncated = True
            for pending in routes_to_run[index:]:
                row = _unavailable_route_result(pending, "overall time limit reached")
                row["status"] = "timeout"
                row["timed_out"] = True
                row["incomplete"] = True
                row["outcome"] = "Overall time limit reached."
                results.append(row)
            break
        if row is None:
            if _active_box(hass, entry) is not box:
                return None
            failed_row = _unavailable_route_result(route, "TV did not accept the test card")
            failed_row["status"] = "failed"
            failed_row["outcome"] = "Failed (TV did not accept the test card)."
            results.append(failed_row)
        else:
            results.append(row)

    if _active_box(hass, entry) is not box:
        return None
    return {
        "routes": results,
        "skipped": skipped,
        "truncated": truncated,
        "overlay_visible": "unknown",
        "playback_continued": "unknown",
    }


def format_confirmation(overlay_visible="unknown", playback_continued="unknown"):
    vis = normalize_confirm(overlay_visible)
    pb = normalize_confirm(playback_continued)
    return (
        f"Overlay visible · {_VISIBLE_LABELS[vis]}  \n"
        f"Existing playback · {_PLAYBACK_LABELS[pb]}"
    )


def _is_incomplete_route(row):
    return (
        bool(row.get("incomplete"))
        or bool(row.get("timed_out"))
        or row.get("status") == "incomplete"
    )


def _pick_best_routes(routes):
    clean = [
        r for r in routes
        if isinstance(r, dict)
        and r.get("status") == "ok"
        and not _is_incomplete_route(r)
    ]
    clean_by_key = {r["route"]: r for r in clean if isinstance(r.get("route"), str)}
    best_df = next((clean_by_key[k] for k in _DECODER_FREE_ROUTES if k in clean_by_key), None)
    best_video = next((clean_by_key[k] for k in _VIDEO_ROUTES if k in clean_by_key), None)
    best_tv = best_video or best_df
    if best_tv is None:
        best_tv = next(
            (
                r for r in routes
                if isinstance(r, dict)
                and r.get("status") == "degraded"
                and r.get("recovered_on_backup")
                and not r.get("backup_froze")
                and not _is_incomplete_route(r)
            ),
            None,
        )
    return best_tv, best_df


def suggest_route(routes, *, overlay_visible="unknown", playback_continued="unknown"):
    """Suggest a route without conflating TV decode reports with unconfirmed visibility or playback."""
    vis = normalize_confirm(overlay_visible)
    pb = normalize_confirm(playback_continued)
    best_tv, best_df = _pick_best_routes(routes)

    if vis == "no":
        if best_df is not None and best_tv["route"] not in _DECODER_FREE_ROUTES:
            return (
                f"Overlay was not visible on screen. Try **{best_df['label']}** (decoder-free) "
                "or verify Herald overlay display while the TV is idle."
            )
        return (
            "The overlay was not visible. Try again with the TV on its home screen."
        )

    if pb == "no":
        if best_df is not None:
            return (
                f"Your show was interrupted. Try **{best_df['label']}** (decoder-free)."
            )
        return (
            "Existing playback was interrupted, and no decoder-free route "
            "(Push stream, MJPEG, or Snapshot) succeeded in this check."
        )

    if best_tv is None:
        if any(
            isinstance(r, dict)
            and (
                r.get("status") == "incomplete"
                or (r.get("status") in ("ok", "degraded") and _is_incomplete_route(r))
            )
            for r in routes
        ):
            return (
                "No test finished successfully. Check the TV connection and try again."
            )
        return (
            "No working route confirmed. Check the camera in Home Assistant and the TV "
            "connection, then run the test again."
        )

    if vis == "yes" and pb == "yes":
        if best_tv["status"] == "ok":
            return (
                f"**{best_tv['label']}** (first frame {best_tv['timing']}). "
                "Overlay visibility and uninterrupted playback were confirmed."
            )
        return (
            f"**{best_tv['label']}** used the backup. You confirmed the camera appeared "
            "and your show kept playing."
        )

    # At least one manual check is still unknown: never treat unknown as confirmed success.
    if best_tv["status"] == "ok":
        lead = f"Best TV-reported route: **{best_tv['label']}** (first frame {best_tv['timing']})."
    else:
        lead = (
            f"**{best_tv['label']}** fell back to the backup view "
            f"(first frame {best_tv['timing']})."
        )
    if vis == "unknown" and pb == "unknown":
        caveat = "Visibility and playback are still **unknown**. Check both on the TV."
    elif vis == "yes":
        caveat = "The camera appeared. Playback is still **unknown**. Try again during a show."
    else:
        caveat = "Your show kept playing. Camera visibility is still **unknown**."
    alt = ""
    if best_df is not None and best_df["route"] != best_tv["route"]:
        alt = f" If another app is interrupted, try **{best_df['label']}** (decoder-free)."
    return f"{lead} {caveat}{alt}"


def _format_route_line(row):
    label = row.get("label") or "Unknown"
    transport_label = row.get("transport_label") or ""
    if transport_label and row.get("route") == "auto" and transport_label != label:
        header = f"**{label}** ({transport_label})"
    elif row.get("media_detail"):
        header = f"**{label}** ({row['media_detail']})"
    else:
        header = f"**{label}**"

    status = row.get("status", "failed")
    if status == "degraded" and row.get("recovered_on_backup") and not _is_incomplete_route(row):
        status_text = "Recovered on backup"
    elif status == "degraded" and row.get("froze"):
        status_text = "Froze after start"
    else:
        status_text = _STATUS_LABELS.get(status, "Failed")

    parts = [status_text]
    if row.get("first_ms") is not None:
        parts.append(f"first frame {row['timing']}")
    elif status in ("ok", "degraded", "incomplete"):
        parts.append("first frame unknown")
    if row.get("backup"):
        parts.append(row.get("backup_text") or "Backup stream attempted")
    if row.get("froze"):
        freeze_bits = []
        if row.get("freeze_count"):
            freeze_bits.append(f"freezes: {row['freeze_count']}")
        if row.get("stall_count"):
            freeze_bits.append(f"stalls: {row['stall_count']}")
        parts.append(f"froze ({', '.join(freeze_bits)})" if freeze_bits else "froze after start")
    if row.get("stage"):
        parts.append(f"stage: {row['stage']}")
    if row.get("reason"):
        parts.append(row["reason"])
    if (
        _is_incomplete_route(row)
        and status != "timeout"
        and row.get("reason") != "test timed out"
    ):
        parts.append("test timed out")
    return f"- {header} · {' · '.join(parts)}"


def format_comparison(comparison, *, overlay_visible="unknown", playback_continued="unknown"):
    """Format a sanitized multi-route comparison for camera_compare_result."""
    routes = comparison.get("routes") or []
    skipped = comparison.get("skipped") or []
    lines = ["**Tested routes (muted)**"]
    if routes:
        lines.extend(_format_route_line(row) for row in routes)
    else:
        lines.append("- No compatible routes could be tested.")
    if skipped:
        lines.append("")
        lines.append("**Skipped (unavailable)**")
        for row in skipped:
            lines.append(f"- {row['label']} · {row['reason']}")
    if comparison.get("truncated"):
        lines.append("")
        lines.append("Stopped early at the comparison time limit.")
    return {
        "summary": "\n".join(lines),
        "confirmation": format_confirmation(overlay_visible, playback_continued),
        "suggested": suggest_route(
            routes,
            overlay_visible=overlay_visible,
            playback_continued=playback_continued,
        ),
    }


def format_single_webos(route_result, *, overlay_visible="unknown", playback_continued="unknown"):
    """Format a single webOS camera test into camera_result's exact 7 placeholders."""
    placeholders = dict(route_result["report"])
    conf = format_confirmation(overlay_visible, playback_continued)
    sugg = suggest_route(
        [route_result],
        overlay_visible=overlay_visible,
        playback_continued=playback_continued,
    )
    placeholders["outcome"] = (
        f"{route_result['report']['outcome']}\n\n"
        f"**Manual check**\n\n{conf}\n\n"
        f"**Suggested route** · {sugg}"
    )
    return placeholders
