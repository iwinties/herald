"""Temporary check of one HA camera on one TV. Retain no stream or entity details."""

import asyncio
from time import monotonic
from uuid import uuid4

from homeassistant.core import callback
from homeassistant.exceptions import HomeAssistantError
from homeassistant.util import dt

from . import diagnostics, services
from .const import DOMAIN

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
    "software": "Direct stream with software decoding",
    "webrtc": "WebRTC through Home Assistant",
    "push": "Push stream through Home Assistant",
    "mjpeg": "MJPEG through Home Assistant",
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


def _compatible_primary(check, attempt):
    if not isinstance(attempt, dict) or attempt.get("fallback_from") is not None:
        return False
    outcome = attempt.get("outcome")
    if outcome is None or outcome == "in_progress":
        return False
    if check.backup:
        return outcome in _FAILED_OUTCOMES
    if check.failed:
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
    if check.failed and not check.played:
        return outcome in _FAILED_OUTCOMES
    if check.played and not check.failed:
        return outcome in _PLAYING_OUTCOMES
    return outcome in (_PLAYING_OUTCOMES | _FAILED_OUTCOMES)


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


def _box_stream(box):
    stream = getattr(box, "event_stream", None)
    if isinstance(stream, str) and stream:
        return stream
    data = getattr(box, "data", None)
    data_stream = data.get("stream") if isinstance(data, dict) else None
    return data_stream if isinstance(data_stream, str) and data_stream else None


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
        self.diagnostic_seq = None
        self.fallback_diagnostic_seq = None

    def record(self, event):
        kind = event.get("type")
        if self.finished.is_set():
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
            state = details.get("playback")
            self.failed |= state in ("failed_before_frame", "failed_after_frame")
            self.played |= state in ("playing", "failed_after_frame")
            ms = details.get("first_frame_ms")
        elif kind == "card.media" and event.get("kind") == "image":
            if event.get("state") == "shown" and self.still_ms is None and _valid_ms(event.get("ms")):
                self.still_ms = event["ms"]
            elif event.get("state") == "failed":
                self.preview = "failed"
            return
        elif kind == "card.media" and event.get("kind") == "video":
            details = event
            playing = details.get("state") == "playing"
            self.played |= playing
            if details.get("state") == "failed":
                self.failed = True
                self.played |= details.get("after_first_frame") is True
            seq = details.get("diagnostic_seq")
            if _valid_seq(seq):
                if details.get("fallback"):
                    self.fallback_diagnostic_seq = seq
                else:
                    self.diagnostic_seq = seq
            ms = details.get("ms") if playing else None
        else:
            return
        if self.first_ms is None and _valid_ms(ms):
            self.first_ms = ms
            self.played = True
        self.backup |= bool(details.get("fallback"))

    def report(self, transport, offered):
        if self.skipped:
            outcome = "Skipped. Make sure the TV is awake and check Do Not Disturb."
        elif self.failed:
            outcome = (
                "Video started, then stopped. Try a lower resolution."
                if self.played else
                "Video failed before the first frame. Check the camera in Home Assistant."
            )
        elif self.played:
            outcome = "The TV reported video playback."
        else:
            outcome = "No video result from the TV. Check the connection and try again."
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


async def run(hass, entry, camera, user_id, route="auto", still=None):
    if route not in ROUTES:
        return None
    box = getattr(entry, "runtime_data", None)
    if box is None or hass.data.get(DOMAIN, {}).get("boxes", {}).get(box.device_id) is not box:
        return None
    card_id = "check_" + uuid4().hex
    check = Observation()
    start_stream = _box_stream(box)

    @callback
    def receive(event):
        data = event.data
        if data.get("entry_id") == entry.entry_id and data.get("id") == card_id:
            check.record(data)

    # The TV can report the first frame before the HTTP acknowledgement arrives.
    unsubscribe = hass.bus.async_listen("herald_event", receive)
    try:
        async with asyncio.timeout(20):
            start = monotonic()
            await services.check_camera(hass, camera, user_id)
            if hass.states.get(camera) is None:
                return None
            source = {"camera": camera, "muted": True, "transport": route}
            if route == "software":
                source.update(transport="stream", decoder="software")
            if still:
                source["preview_camera"] = still
            draft, check.preview = await services.prepare_preview(hass, {
                "id": card_id,
                "title": "Camera test",
                "video": source,
                "style": {"duration": 12, "sound": "none", "audio_focus": "none"},
            }, user_id)
            card = await services.prepare_for_tv(hass, box, draft, check.preview)
            check.prepare_ms = round(1000 * (monotonic() - start))
            reply = await services.send_bound(box, "cards", card)
        if not isinstance(reply, dict) or reply.get("id") != card_id:
            return None
        if reply.get("state") == "skipped":
            check.record({"type": "card.skipped"})
        # Observe the entire test so a later stall is distinguishable from no start.
        try:
            async with asyncio.timeout(16):
                await check.finished.wait()
        except TimeoutError:
            pass
        video = card["video"]
        result = check.report(services._video_transport_kind(video), "fallback" in video)
        if route == "software":
            result["transport"] += " (software requested)"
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
                    if not _compatible_primary(check, primary):
                        primary = None
                    fallback = _find_attempt(wire, check.fallback_diagnostic_seq)
                    if not _compatible_fallback(check, fallback):
                        fallback = None
                    if primary is not None:
                        if primary.get("outcome") in _PLAYING_OUTCOMES or (
                            check.played and not check.backup
                        ):
                            detail = _media_detail(primary)
                            if detail:
                                result["transport"] += f" · {detail}"
                        if check.failed:
                            fdetail = _failure_detail(primary)
                            if fdetail:
                                result["outcome"] += f" ({fdetail})"
                    if fallback is not None and check.backup:
                        if check.played:
                            fb_detail = _media_detail(fallback)
                            if fb_detail:
                                result["backup"] += f" · {fb_detail}"
                        if check.failed and (primary is None or not _failure_detail(primary)):
                            fdetail = _failure_detail(fallback)
                            if fdetail:
                                result["outcome"] += f" ({fdetail})"
            except Exception:  # noqa: BLE001 - optional enrichment never breaks camera_test
                pass
        result["previous"] = box.last_camera_test or "None since integration startup"
        if check.played and not check.failed and not check.skipped:
            stamp = dt.now().strftime("%Y-%m-%d %H:%M %Z")
            box.last_camera_test = (
                f"{stamp} · {result['transport']} · first frame {result['timing']}"
                + (" · backup attempted" if check.backup else "")
            )
        return result
    except (services.Failure, HomeAssistantError, TimeoutError):
        return None
    finally:
        unsubscribe()
