"""Support reports for sharing. Restore snapshots remain private.

Extend fields() selections for ordinary flags, metrics and protocol states.
Summarize user-controlled strings and maps at their owning section instead.
"""

import asyncio
import copy
import re
import time
from collections.abc import Mapping

from . import adb_remote, adb_updater, allowances, lg_wake, pro, tv_power
from .client import SAFE_ERRORS, ApiError
from .const import DOMAIN, PORT, SPEAKERS


def mapping(value):
    return value if isinstance(value, Mapping) else {}


def rows(value):
    return value if isinstance(value, (list, tuple)) else ()


def fields(source, /, *, flags="", numbers="", **choices):
    """Select typed support data. Add a field to its group to expose it in reports."""
    result = {}
    for key in flags.split():
        if type(source.get(key)) is bool:
            result[key] = source[key]
    for key in numbers.split():
        if type(source.get(key)) is int and source[key] >= 0:
            result[key] = source[key]
    for key, values in choices.items():
        value = source.get(key)
        if isinstance(value, str):
            result[key] = value if value in values else "other"
    return result


CONNECTION = ("off", "connecting", "connected", "error")
EXIT_REASONS = (
    "exited", "killed by system", "low memory", "crash", "native crash", "not responding",
    "init failure", "permission change", "resources", "force stopped", "stopped by user",
    "dependency died", "other", "frozen", "package changed", "package updated", "unknown",
    "stopped unexpectedly",
)
RESTART_CAUSES = ("boot", "update", "setup", "shell", "open", "watchdog", "system")
# Why a camera feed failed on the TV (PlaybackFailure.java).
PLAYBACK_FAILURES = (
    "host", "connect", "timeout", "login", "not_found", "status", "format", "decode", "audio",
    "no_picture", "webrtc", "relay", "certificate", "tls",
)
NIGHT_POLICY = ("urgent", "always", "never")
VIEWING_MODES = ("normal", "auto", "cinema", "gaming", "guest", "night")
VIEWING_SOURCES = ("default", "manual", "rule", "guest")
CATEGORIES = [
    "general",
    "doorbell",
    "camera",
    "alarm",
    "media",
    "announcement",
    "reminder",
    "system",
]
CARD_TYPES = [
    "card.shown",
    "card.updated",
    "card.ended",
    "card.skipped",
    "card.button",
    "card.media",
]
CARD_STATES = [
    "queued",
    "waiting",
    "showing",
    "shown",
    "ended",
    "skipped",
    "played",
    "playing",
    "failed",
]
MEDIA_STATES = ("shown", "playing", "failed")
CARD_REASONS = [
    "expired",
    "cleared",
    "replaced",
    "dismissed",
    "button",
    "capped",
    "stopped",
    "failed",
    "screen_off",
    "hidden",
    "night",
    "dnd",
    "over_playback",
    "disabled",
]


def visible_tv(tv):
    """Withhold cached data on explicit denial. Older receivers may omit the access flags."""
    result = dict(tv)
    if tv.get("usage_stats_supported") is False or tv.get("usage_stats_allowed") is False:
        result.pop("app", None)
    if any(tv.get(key) is False for key in ("notification_listener_supported",
                                           "notification_listener_allowed", "notification_listener_connected")):
        result.pop("media", None)
        result["notification_listener_connected"] = False
    return result


def receiver_status(source):
    result = fields(
        source,
        flags="ok screen_on overlay_allowed battery_exempt tts_ready audio_busy sound_playing pro animated_gif_v1 tv_state_v1 tv_control_v1 media_target_v1 monitor_buttons_v1 camera_crop_v1 floating_icons_v1 button_receipts_v1 diagnostics_v1 stream_push_v1 remote_pairing_v1 viewing_v1 screen_wake_v1 tours_v1 panels_v1 web_cards_v2 card_width_v1 live_text_v1 chip_grid_rows_v1 chip_picture_v1 chip_graph_v1 remote_key_labels_v1 monitor_select_v1 monitor_motion_v1",
        numbers="api tls_failures event_seq quiet_seconds temp_files clips images chips cards_visible cards_queued settings_revision max_card_buttons web_pages",
        pro_source=("free", "license", "play"),
        edition=("standard", "remote_shortcut", "play", "tizen", "webos"),
        mqtt=CONNECTION,
        ntfy=(*CONNECTION, "unauthorized"),
        compat=("off", "listening", "port in use"),
        viewing_mode=VIEWING_MODES,
        viewing_source=VIEWING_SOURCES,
        viewing_selection=VIEWING_MODES,
    )
    if "allowances_v1" in source:
        try:
            result["allowances_v1"] = allowances.resolve(source).summary()
        except allowances.RefreshRequired:
            pass  # Do not echo malformed or unknown fields into a support report.
    age = source.get("screen_changed_s")
    if "screen_on" in result and type(age) is int and 0 <= age <= 315360000:
        result["screen_changed_s"] = age
    if isinstance(source.get("active_monitors"), list):
        monitors = []
        for row in source["active_monitors"]:
            if not isinstance(row, Mapping):
                continue
            summary = fields(row, flags="managed", numbers="stream_index stream_count",
                             mode=("single", "rotate", "wall"), state=(*CARD_STATES, "hidden"))
            # IDs can contain names, locations and camera identifiers.
            key = row.get("id")
            summary["id"] = key if key in ("monitor", "follow") else f"custom_{len(monitors) + 1}"
            monitors.append(summary)
        result["active_monitors"] = monitors
    version = source.get("version")
    if isinstance(version, str):
        # Keep the release number usable on development builds with private suffixes.
        match = re.fullmatch(r"([0-9]{1,4}(?:\.[0-9]{1,4}){1,3})(?:[-+].+)?", version)
        if match:
            result["version"] = match[1]
            if match[1] != version:
                result["version_has_suffix"] = True
    stop = source.get("last_stop")
    if isinstance(stop, Mapping):
        result["last_stop"] = fields(stop, reason=EXIT_REASONS, restart=RESTART_CAUSES)
    if "outputs" in source:
        result["outputs"] = [
            out for out in ("speaker", "tv") if out in rows(source["outputs"])
        ]
    if "video_transports" in source:
        result["video_transports"] = [
            t
            for t in ("direct", "webrtc", "whep", "push", "mjpeg", "snapshot", "fallback")
            if t in rows(source["video_transports"])
        ]
    card = source.get("last_card")
    if isinstance(card, Mapping):
        result["last_card"] = fields(
            card,
            numbers="ms",
            flags="after_first_frame visible",
            type=CARD_TYPES,
            state=CARD_STATES,
            kind=("image", "video"),
            media_kind=("image", "video"),
            media_state=MEDIA_STATES,
            reason=CARD_REASONS,
            failure=PLAYBACK_FAILURES,
            fallback=PLAYBACK_FAILURES + ("unknown",),
        )
    camera = source.get("last_camera")
    if isinstance(camera, Mapping):
        result["last_camera"] = fields(
            camera,
            numbers="display_ms still_ms first_frame_ms failure_ms rtsp_setup_ms",
            flags="timestamped_preview reused_window rtsp_audio_dropped",
            state=CARD_STATES,
            reason=CARD_REASONS,
            preview=("none", "offered", "displayed", "live_first", "failed"),
            playback=("playing", "failed_before_frame", "failed_after_frame"),
            failure=PLAYBACK_FAILURES,
            fallback=PLAYBACK_FAILURES + ("unknown",),
            # How the TV filled in a missing RTSP setup (PLAN-20261209-rtsp-slow-keyframes).
            rtsp_setup=("complete", "cleaned", "profile", "cached", "added", "failed"),
            rtsp_setup_failure=("timeout", "closed", "login", "other"),
        )
    audio = source.get("last_audio")
    if isinstance(audio, str):
        # The player can append a custom clip key to the outcome.
        action, _, detail = audio.partition(" ")
        result["last_audio"] = (
            action
            if action in ("none", "said", "played", "playing", "stopped", "error")
            else "other"
        )
        if action in ("played", "playing") and detail:
            result["last_audio_kind"] = (
                detail if detail in ("voice", "chime") else "clip"
            )
    tv = source.get("tv")
    if isinstance(tv, Mapping):
        result["tv"] = fields(
            tv,
            flags=(
                "usage_stats_supported usage_stats_allowed "
                "notification_listener_supported notification_listener_allowed notification_listener_connected "
                "app_launch_supported volume_fixed navigation_supported stream_music_muted can_seek volume_set_supported"
            ),
            numbers="stream_music_volume stream_music_max",
        )
        visible = visible_tv(tv)
        for key, fields_to_check in (("app", ("package", "label")), ("media", ("state", "package"))):
            if key in tv:
                item = visible.get(key)
                result["tv"][key + "_reported"] = isinstance(item, Mapping) and any(
                    isinstance(item.get(name), str) and bool(item[name].strip()) for name in fields_to_check
                )
    return result


def night_hours(settings, *, defaults=False):
    start = settings.get("night_start", "22:00" if defaults else None)
    end = settings.get("night_end", "07:00" if defaults else None)
    if isinstance(start, str) and isinstance(end, str) and start and end:
        return {"night_hours_enabled": start[:5] != end[:5]}
    return {}


def speaker_options(options):
    result = fields(options, speaker_at_night=NIGHT_POLICY)
    result.update(night_hours(options, defaults=True))
    result.update(
        speaker_count=len(rows(options.get("speakers"))),
        tts_configured=bool(options.get("default_tts")),
        language_configured=bool(options.get("default_language")),
        provider_options_configured=bool(options.get("default_tts_options")),
        pro_license_configured=bool(options.get("pro_license_token")),
    )
    volumes = [
        v
        for v in mapping(options.get("volumes")).values()
        if type(v) is int and 0 <= v <= 100
    ]
    if volumes:
        result.update(volume_min=min(volumes), volume_max=max(volumes))
    return result


def settings_summary(settings):
    result = fields(settings, numbers="schema")
    if "categories" in settings:
        categories = rows(settings["categories"])
        result["category_count"] = len(categories)
        result["custom_category_count"] = sum(
            isinstance(row, Mapping)
            and isinstance(row.get("id"), str)
            and row["id"] not in CATEGORIES
            for row in categories
        )
    if "looks" in settings:
        result["custom_look_count"] = len(rows(settings["looks"]))
    if "pairing" in settings:
        result["pairing"] = fields(mapping(settings["pairing"]), flags="allowed")
    if "display" in settings:
        display = mapping(settings["display"])
        result["display"] = fields(
            display,
            flags="pixel_shift focus_while_playing",
            numbers="max_visible sticky_cap",
            video_decoder=("auto", "hardware", "software"),
        )
        result["display"].update(night_hours(display))
    if "audio" in settings:
        result["audio"] = fields(
            mapping(settings["audio"]),
            flags="chime",
            numbers="volume_tv volume_speaker",
            speaker_at_night=NIGHT_POLICY,
        )
    if "mqtt" in settings:
        mqtt = mapping(settings["mqtt"])
        result["mqtt"] = fields(mqtt, flags="enabled tls discovery commands")
        result["mqtt"].update(
            host_configured=bool(mqtt.get("host")),
            custom_base_topic=mqtt.get("base_topic", "herald") != "herald",
            custom_discovery_prefix=mqtt.get("discovery_prefix", "homeassistant")
            != "homeassistant",
        )
    if "ntfy" in settings:
        ntfy = mapping(settings["ntfy"])
        result["ntfy"] = fields(ntfy, flags="enabled", numbers="catch_up")
        result["ntfy"].update(
            custom_server=ntfy.get("server", "https://ntfy.sh") != "https://ntfy.sh",
            topic_count=len(rows(ntfy.get("topics"))),
        )
    overlay = mapping(settings.get("compat")).get("tvoverlay")
    if isinstance(overlay, Mapping):
        result["compat"] = {
            "tvoverlay": {
                **fields(overlay, flags="enabled"),
                "allowed_count": len(rows(overlay.get("allowed"))),
            }
        }
    return result


def snapshot_history(snapshots):
    history = []
    previous = None
    for row in rows(snapshots):
        settings = mapping(row).get("settings")
        if not isinstance(settings, Mapping):
            continue
        summary = settings_summary(settings)
        if previous is not None:
            # Even an edit to a private value is useful evidence of a configuration change.
            groups = (
                "device",
                "display",
                "audio",
                "pairing",
                "mqtt",
                "ntfy",
                "compat",
                "looks",
                "categories",
            )
            summary["changed_groups"] = [
                key for key in groups if previous.get(key) != settings.get(key)
            ]
        history.append(summary)
        previous = settings
    return history


_SAFE_PROVIDER = re.compile(r"^[a-z][a-z0-9_]{0,31}\Z")
_SAFE_ERROR = re.compile(r"^[A-Za-z][A-Za-z0-9_-]{0,47}(?: \(HTTP \d{3}\))?\Z")

CAMERA_PREPARE_PREVIEW = (
    "not_requested",
    "offered",
    "prepared_only",
    "camera_unavailable",
    "permission_denied",
    "missing_timestamp",
    "stale_timestamp",
    "future_timestamp",
    "no_internal_url",
)
PUSH_STREAM_ERRORS = (
    "ffmpeg_missing",
    "stream_source_unavailable",
    "frame_post_failed",
    "timeout",
    "stopped",
    "other",
)

DIAG_SCHEMA = "herald_diag_v1"
DIAG_OS_VERSION_RE = re.compile(r"^\d{1,3}(?:\.\d{1,3})?\Z")
DIAG_OS_VALUES = frozenset(("android", "tizen", "webos", "host"))
DIAG_ARCH_VALUES = frozenset(("arm", "arm64", "x86", "x86_64", "unknown"))
DIAG_EDITION_VALUES = frozenset(("standard", "remote_shortcut", "play", "tizen", "webos"))
DIAG_TIZEN_PROFILE_VALUES = frozenset(("tizen40", "tizen90", "host"))
DIAG_MODE_VALUES = frozenset(("card", "monitor", "wall", "rotate"))
DIAG_TRANSPORT_VALUES = frozenset(
    ("direct", "webrtc", "whep", "hls", "rtsp", "rtsps", "push", "mjpeg", "snapshot", "fallback", "other")
)
DIAG_ENGINE_VALUES = frozenset(
    (
        "exoplayer",
        "webview",
        "webrtc_hls_bridge",
        "rtsp_hls_bridge",
        "tizen_player",
        "mjpeg",
        "snapshot",
        "push_image",
        "html_video",
        "hls_js",
        "webcodecs",
        "webcodecs_key",
        "other",
    )
)
DIAG_OUTCOME_VALUES = frozenset(
    (
        "in_progress",
        "playing",
        "ended",
        "failed_before_frame",
        "failed_after_frame",
        "timeout",
        "stall",
        "fallback",
        "cancelled",
    )
)
DIAG_FAILURE_REASONS = frozenset(
    (
        "host",
        "connect",
        "timeout",
        "login",
        "not_found",
        "status",
        "format",
        "decode",
        "audio",
        "no_picture",
        "webrtc",
        "relay",
        "certificate",
        "tls",
        "unsupported",
        "busy",
        "unknown",
    )
)
DIAG_SURFACE_PATHS = frozenset(
    (
        "MediaView",
        "Window",
        "EcoreWindow",
        "EvasImage",
        "VideoView",
        "WebView",
        "TextureView",
        "ImageView",
        "iframe",
        "video",
        "img",
        "canvas",
        "video_sub",
        "other",
    )
)
DIAG_SURFACE_PATHS_NO_OTHER = frozenset(p for p in DIAG_SURFACE_PATHS if p != "other")
DIAG_CODECS = frozenset(("h264", "h265", "vp8", "vp9", "av1", "mjpeg", "jpeg", "other"))
DIAG_RTSP_SETUPS = frozenset(("complete", "cleaned", "profile", "cached", "added", "failed"))
DIAG_MILESTONE_RANKS = {
    "start": 0,
    "create": 1,
    "page": 2,
    "peer": 3,
    "ice_gathering": 4,
    "offer": 5,
    "gather_ready": 6,
    "gather_cap": 6,
    "dispatch": 7,
    "answer": 8,
    "ice_connected": 9,
    "dtls_connected": 10,
    "connected": 11,
    "track": 12,
    "first_rtp": 13,
    "packet": 14,
    "first_keyframe": 15,
    "received": 16,
    "first_segment": 17,
    "decoded": 18,
    "prepared": 19,
    "playing_estimate": 20,
    "first_release": 21,
    "presented": 22,
    "first_frame": 23,
}
DIAG_FIRST_FRAME_STAGES = ("first_frame", "presented", "first_release", "playing_estimate")
DIAG_STAGE_KEYS = frozenset((*DIAG_MILESTONE_RANKS, "stall", "stall_end", "timeout", "failure"))
DIAG_CODEC_CAP_KEYS = (
    "h264",
    "h265",
    "vp8",
    "vp9",
    "av1",
    "h264_hw",
    "h264_sw",
    "h265_hw",
    "h265_sw",
    "vp8_hw",
    "vp8_sw",
    "vp9_hw",
    "vp9_sw",
    "av1_hw",
    "av1_sw",
    "mse",
    "webrtc",
    "rvfc",
)
DIAG_PROBE_CHECK_ENUMS = {
    "decoder_h264": frozenset(("hw", "sw", "ok", "failed", "unavailable", "skipped")),
    "webview": frozenset(("ok", "unavailable", "skipped")),
    "openssl_dtls": frozenset(("ok", "unavailable", "skipped")),
    "loopback_hls": frozenset(("ok", "timeout", "failed", "skipped")),
    "player_prepare": frozenset(("ok", "timeout", "failed", "unavailable", "skipped")),
    "webrtc_offer": frozenset(("ok", "unavailable", "failed", "skipped")),
}
DIAG_PROBE_CHECK_INTS = {
    "prepare_ms": (0, 60000),
    "playlist_gets": (0, 100),
    "segment_gets": (0, 100),
    "error_code": (-1000000, 1000000),
}
DIAG_ATTEMPT_INTS = {
    "keyframes_seq": (1, 10000000),
    "recovery_seq": (1, 10000000),
    "age_s": (0, 315360000),
    "first_frame_ms": (0, 600000),
    "duration_ms": (0, 86400000),
    "width": (1, 7680),
    "height": (1, 4320),
    "fps": (0, 240),
    "frames_rendered": (0, 100000000),
    "frames_decoded": (0, 100000000),
    "frames_dropped": (0, 100000000),
    "packets_received": (0, 1000000000),
    "packets_lost": (0, 100000000),
    "keyframes": (0, 10000000),
    "freezes": (0, 100000),
    "stalls": (0, 100000),
    "jitter_ms": (0, 60000),
    "decode_avg_ms": (0, 60000),
    "buffer_avg_ms": (0, 60000),
    "hls_segments": (0, 1000000),
}
DIAG_UINT31_MAX = 2147483647
DIAG_LG_VIDEO_LEVELS = frozenset(("full", "reduced", "limited", "keys", "image", "none"))
DIAG_LG_VIDEO_REASONS = frozenset(
    (
        "start",
        "pressure",
        "busy",
        "resize",
        "handoff",
        "recovered",
        "backup",
        "timeout",
        "unsupported",
        "stopped",
    )
)
DIAG_LG_VIDEO_INTS = {
    "input": (0, DIAG_UINT31_MAX),
    "decoded": (0, DIAG_UINT31_MAX),
    "drawn": (0, DIAG_UINT31_MAX),
    "input_drops": (0, DIAG_UINT31_MAX),
    "replaced": (0, DIAG_UINT31_MAX),
    "key_waits": (0, DIAG_UINT31_MAX),
    "excursions": (0, DIAG_UINT31_MAX),
    "stalls": (0, DIAG_UINT31_MAX),
    "queue_peak": (0, DIAG_UINT31_MAX),
    "render_us_avg": (0, DIAG_UINT31_MAX),
    "render_us_max": (0, DIAG_UINT31_MAX),
    "transitions": (0, DIAG_UINT31_MAX),
    "first_width": (1, 16384),
    "first_height": (1, 16384),
    "last_width": (1, 16384),
    "last_height": (1, 16384),
    "first_draw_ms": (0, 86400000),
    "first_busy_ms": (0, 86400000),
    "max_gap_ms": (0, 86400000),
    "reduced_ms": (0, 86400000),
    "handoff_ms": (0, 86400000),
    "delay_ms_avg": (0, 86400000),
    "delay_ms_max": (0, 86400000),
}
_SAFE_FETCH_ERRORS = frozenset(
    SAFE_ERRORS
    | {
        "cannot connect",
        "host lookup failed",
        "connection refused",
        "network unreachable",
        "connection timed out",
        "connection dropped",
        "certificate changed",
        "not https",
        "request failed",
        "TV unloaded",
    }
)


def _int_in_range(value, lo, hi):
    return value if type(value) is int and lo <= value <= hi else None


def _safe_fetch_error(error):
    return error if isinstance(error, str) and error in _SAFE_FETCH_ERRORS else "request failed"


def remote_keys_summary(source):
    if not isinstance(source, Mapping):
        return None
    result = fields(source, flags="learning pro_required", numbers="revision")
    result["key_count"] = len(rows(source.get("keys")))
    return result


def camera_preparation_summary(source):
    return fields(
        mapping(source),
        numbers="prepare_ms streams",
        action=("show_monitor",),
        preview=CAMERA_PREPARE_PREVIEW,
        source=("camera", "url", "mixed"),
        transport=("direct", "webrtc", "whep", "hls", "push", "mjpeg", "snapshot", "mixed"),
        state=("prepared", "failed"),
    )


def push_stream_summary(stats, bindings):
    src = mapping(stats)
    tokens = mapping(bindings)
    counters = (
        "opens",
        "ffmpeg_runs",
        "snapshot_fallbacks",
        "frames_sent",
        "frame_errors",
        "closes",
    )
    if not tokens and not any(type(src.get(k)) is int and src[k] > 0 for k in counters):
        return None
    result = fields(
        src,
        numbers="opens ffmpeg_runs snapshot_fallbacks frames_sent frame_errors closes",
        last_mode=("ffmpeg", "snapshot"),
        last_error=PUSH_STREAM_ERRORS,
    )
    ff = _int_in_range(src.get("last_first_frame_ms"), 0, 600000)
    if ff is not None:
        result["last_first_frame_ms"] = ff
    result["active_tokens"] = len(tokens)
    result["active_pumps"] = sum(
        1
        for entry in tokens.values()
        if isinstance(entry, Mapping)
        and entry.get("task") is not None
        and callable(getattr(entry["task"], "done", None))
        and not entry["task"].done()
    )
    return result


def _sanitize_probe_body(raw):
    if not isinstance(raw, Mapping):
        return None
    ok = raw.get("ok")
    if type(ok) is not bool:
        return None
    out = {}
    age_s = _int_in_range(raw.get("age_s"), 0, 315360000)
    if age_s is not None:
        out["age_s"] = age_s
    out["ok"] = ok
    elapsed = _int_in_range(raw.get("elapsed_ms"), 0, 60000)
    if elapsed is not None:
        out["elapsed_ms"] = elapsed
    failure_reason = raw.get("failure_reason")
    if isinstance(failure_reason, str):
        out["failure_reason"] = (
            failure_reason if failure_reason in DIAG_FAILURE_REASONS else "unknown"
        )
    checks_out = {}
    raw_checks = raw.get("checks")
    if isinstance(raw_checks, Mapping):
        for key, allowed in DIAG_PROBE_CHECK_ENUMS.items():
            val = raw_checks.get(key)
            if isinstance(val, str) and val in allowed:
                checks_out[key] = val
        surface = raw_checks.get("surface_path")
        if isinstance(surface, str):
            checks_out["surface_path"] = (
                surface if surface in DIAG_SURFACE_PATHS else "other"
            )
        for key, (lo, hi) in DIAG_PROBE_CHECK_INTS.items():
            val = _int_in_range(raw_checks.get(key), lo, hi)
            if val is not None:
                checks_out[key] = val
        if type(raw_checks.get("ui_connected")) is bool:
            checks_out["ui_connected"] = raw_checks["ui_connected"]
    out["checks"] = checks_out
    return out


def receiver_probe(raw):
    """Strictly sanitize a POST /v1/diagnostics/probe response payload."""
    if not isinstance(raw, Mapping) or raw.get("ok") is not True or raw.get("schema") != DIAG_SCHEMA:
        return None
    return _sanitize_probe_body(raw.get("probe"))


def _sanitize_platform(raw):
    src = mapping(raw)
    out = {}
    os_name = src.get("os")
    if isinstance(os_name, str) and os_name in DIAG_OS_VALUES:
        out["os"] = os_name
    raw_ver = src.get("os_version")
    if isinstance(raw_ver, str):
        trimmed = raw_ver.strip()
        out["os_version"] = trimmed if DIAG_OS_VERSION_RE.fullmatch(trimmed) else "unknown"
    elif "os_version" in src:
        out["os_version"] = "unknown"
    arch = src.get("arch")
    if isinstance(arch, str):
        out["arch"] = arch if arch in DIAG_ARCH_VALUES else "unknown"
    edition = src.get("edition")
    if isinstance(edition, str) and edition in DIAG_EDITION_VALUES:
        out["edition"] = edition
    if type(src.get("webview_available")) is bool:
        out["webview_available"] = src["webview_available"]
    api_level = _int_in_range(src.get("api_level"), 0, 999)
    if api_level is not None:
        out["api_level"] = api_level
    tizen_profile = src.get("tizen_profile")
    if isinstance(tizen_profile, str) and tizen_profile in DIAG_TIZEN_PROFILE_VALUES:
        out["tizen_profile"] = tizen_profile
    webview_major = _int_in_range(src.get("webview_major"), 0, 999)
    if webview_major is not None:
        out["webview_major"] = webview_major
    for flag in ("openssl_dtls_available", "ui_connected"):
        if type(src.get(flag)) is bool:
            out[flag] = src[flag]
    raw_codecs = src.get("codecs")
    if isinstance(raw_codecs, Mapping):
        codecs_out = {}
        if type(raw_codecs.get("probed")) is bool:
            codecs_out["probed"] = raw_codecs["probed"]
        for key in DIAG_CODEC_CAP_KEYS:
            if type(raw_codecs.get(key)) is bool:
                codecs_out[key] = raw_codecs[key]
        if codecs_out:
            out["codecs"] = codecs_out
    raw_paths = src.get("surface_paths")
    if isinstance(raw_paths, list):
        paths = []
        seen = set()
        for item in raw_paths:
            if len(paths) >= 8:
                break
            if isinstance(item, str) and item in DIAG_SURFACE_PATHS_NO_OTHER and item not in seen:
                seen.add(item)
                paths.append(item)
        if paths:
            out["surface_paths"] = paths
    return out


def _sanitize_lg_video(raw):
    if not isinstance(raw, Mapping):
        return None
    out = {}
    for key in ("level", "previous_level"):
        val = raw.get(key)
        if isinstance(val, str) and val in DIAG_LG_VIDEO_LEVELS:
            out[key] = val
    reason = raw.get("reason")
    if isinstance(reason, str) and reason in DIAG_LG_VIDEO_REASONS:
        out["reason"] = reason
    for key, (lo, hi) in DIAG_LG_VIDEO_INTS.items():
        val = _int_in_range(raw.get(key), lo, hi)
        if val is not None:
            out[key] = val
    return out or None


def _sanitize_attempt(raw):
    if not isinstance(raw, Mapping):
        return None
    seq = _int_in_range(raw.get("seq"), 1, 10000000)
    if seq is None:
        return None
    out = {"seq": seq}
    age_s = _int_in_range(raw.get("age_s"), 0, 315360000)
    if age_s is not None:
        out["age_s"] = age_s
    mode = raw.get("mode")
    if isinstance(mode, str) and mode in DIAG_MODE_VALUES:
        out["mode"] = mode
    transport = raw.get("transport")
    if isinstance(transport, str):
        out["transport"] = transport if transport in DIAG_TRANSPORT_VALUES else "other"
    engine = raw.get("engine")
    if isinstance(engine, str):
        out["engine"] = engine if engine in DIAG_ENGINE_VALUES else "other"
    outcome = raw.get("outcome")
    if isinstance(outcome, str) and outcome in DIAG_OUTCOME_VALUES:
        out["outcome"] = outcome
    stages = {}
    raw_stages = raw.get("stages_ms")
    if isinstance(raw_stages, Mapping):
        for key, val in raw_stages.items():
            if len(stages) >= 24:
                break
            if isinstance(key, str) and key in DIAG_STAGE_KEYS:
                ms = _int_in_range(val, 0, 600000)
                if ms is not None:
                    stages[key] = ms
    furthest = raw.get("furthest_stage")
    if isinstance(furthest, str) and furthest in DIAG_MILESTONE_RANKS:
        out["furthest_stage"] = furthest
    elif stages:
        milestones = [stage for stage in stages if stage in DIAG_MILESTONE_RANKS]
        if milestones:
            out["furthest_stage"] = max(milestones, key=lambda stage: DIAG_MILESTONE_RANKS[stage])
    if stages or isinstance(raw_stages, Mapping):
        out["stages_ms"] = stages
    failure_reason = raw.get("failure_reason")
    if isinstance(failure_reason, str):
        out["failure_reason"] = (
            failure_reason if failure_reason in DIAG_FAILURE_REASONS else "unknown"
        )
    fallback_from = raw.get("fallback_from")
    if isinstance(fallback_from, str):
        out["fallback_from"] = (
            fallback_from if fallback_from in DIAG_TRANSPORT_VALUES else "other"
        )
    surface_path = raw.get("surface_path")
    if isinstance(surface_path, str):
        out["surface_path"] = (
            surface_path if surface_path in DIAG_SURFACE_PATHS else "other"
        )
    for flag in ("software_retry", "muted_retry", "hw_decoder", "power_efficient"):
        if type(raw.get(flag)) is bool:
            out[flag] = raw[flag]
    codec = raw.get("codec")
    if isinstance(codec, str):
        out["codec"] = codec if codec in DIAG_CODECS else "other"
    rtsp_setup = raw.get("rtsp_setup")
    if isinstance(rtsp_setup, str) and rtsp_setup in DIAG_RTSP_SETUPS:
        out["rtsp_setup"] = rtsp_setup
    for key, (lo, hi) in DIAG_ATTEMPT_INTS.items():
        if key == "age_s":
            continue
        val = _int_in_range(raw.get(key), lo, hi)
        if val is not None:
            out[key] = val
    if "first_frame_ms" not in raw and "first_frame_ms" not in out and stages:
        for stage in DIAG_FIRST_FRAME_STAGES:
            if stage in stages:
                out["first_frame_ms"] = stages[stage]
                break
    lg_video = _sanitize_lg_video(raw.get("lg_video"))
    if lg_video is not None:
        out["lg_video"] = lg_video
    return out


def receiver_diagnostics(raw):
    """Strictly sanitize a GET /v1/diagnostics (herald_diag_v1) response payload."""
    if not isinstance(raw, Mapping) or raw.get("ok") is not True or raw.get("schema") != DIAG_SCHEMA:
        return None
    out = {"ok": True, "schema": DIAG_SCHEMA}
    uptime = _int_in_range(raw.get("uptime_s"), 0, 315360000)
    if uptime is not None:
        out["uptime_s"] = uptime
    out["platform"] = _sanitize_platform(raw.get("platform"))
    # A Samsung TV names the app that opened Herald last. Only an application ID passes, as the TV writes it.
    caller = raw.get("launch_caller")
    if isinstance(caller, str) and len(caller) <= 128 and re.fullmatch(r"[A-Za-z0-9._?-]*", caller):
        out["launch_caller"] = caller
    attempts = []
    seen_seqs = set()
    raw_attempts = raw.get("media_attempts")
    if isinstance(raw_attempts, list):
        for item in raw_attempts:
            clean = _sanitize_attempt(item)
            if clean is not None and clean["seq"] not in seen_seqs:
                seen_seqs.add(clean["seq"])
                attempts.append(clean)
    if attempts:
        seqs = [a["seq"] for a in attempts]
        if max(seqs) - min(seqs) > 5000000:
            attempts.sort(key=lambda a: a["seq"] + 10000000 if a["seq"] < 5000000 else a["seq"])
        else:
            attempts.sort(key=lambda a: a["seq"])
        attempts = attempts[-5:]
    out["media_attempts"] = attempts
    chips = raw.get("chip_delivery")
    if isinstance(chips, Mapping):
        result = chips.get("last_write")
        eligible = _int_in_range(chips.get("eligible"), 0, 22)
        visible = _int_in_range(chips.get("visible"), 0, 22)
        if (result in ("none", "accepted", "invalid", "denied", "conflict", "failed")
                and eligible is not None and visible is not None and visible <= eligible):
            out["chip_delivery"] = {"last_write": result, "eligible": eligible, "visible": visible}
    raw_last_probe = raw.get("last_probe")
    out["last_probe"] = _sanitize_probe_body(raw_last_probe)
    return out


def _box_stream(box):
    stream = getattr(box, "event_stream", None)
    if isinstance(stream, str) and stream:
        return stream
    data_stream = mapping(getattr(box, "data", None)).get("stream")
    return data_stream if isinstance(data_stream, str) and data_stream else None


async def fetch_receiver_diagnostics(box, timeout=4.0):
    """Fetch and sanitize GET /v1/diagnostics via box.request(), with same-stream cached fallback."""
    status = mapping(getattr(box, "data", None))
    if status.get("diagnostics_v1") is not True:
        return None, {}
    if getattr(box, "auth_failed", False):
        return None, {"receiver_diagnostics_error": "unauthorized"}

    start_stream = _box_stream(box)
    err = "request failed"
    transient = False
    reauth = False
    try:
        async with asyncio.timeout(timeout):
            raw = await box.request("GET", "diagnostics")
    except TimeoutError:
        err = "connection timed out"
        transient = True
    except ApiError as exc:
        err = _safe_fetch_error(exc.error)
        reauth = exc.requires_reauth
        transient = (exc.status == 0 and not reauth) or (500 <= exc.status < 600)
    except Exception:  # noqa: BLE001
        err = "request failed"
        transient = False
    else:
        sanitized = receiver_diagnostics(raw)
        if sanitized is not None:
            stream_now = _box_stream(box)
            if getattr(box, "auth_failed", False):
                return None, {"receiver_diagnostics_error": "unauthorized"}
            if start_stream is not None and stream_now != start_stream:
                return None, {"receiver_diagnostics_error": "request failed"}
            box.last_receiver_diagnostics = sanitized
            box.last_receiver_diagnostics_at = time.monotonic()
            box.last_receiver_diagnostics_stream = stream_now
            return copy.deepcopy(sanitized), {"source": "live"}
        err = "request failed"
        transient = False

    cached = getattr(box, "last_receiver_diagnostics", None)
    cached_at = getattr(box, "last_receiver_diagnostics_at", None)
    cached_stream = getattr(box, "last_receiver_diagnostics_stream", None)
    stream_now = _box_stream(box)
    if (
        transient
        and not reauth
        and not getattr(box, "auth_failed", False)
        and isinstance(cached, dict)
        and isinstance(cached_at, (int, float))
        and isinstance(cached_stream, str)
        and stream_now is not None
        and cached_stream == stream_now
    ):
        age_s = max(0, min(315360000, round(time.monotonic() - cached_at)))
        return copy.deepcopy(cached), {"source": "cached", "cache_age_s": age_s}
    return None, {"receiver_diagnostics_error": err}


def webrtc_summary(stats, bindings):
    src = mapping(stats)
    result = fields(
        src,
        numbers="offers answers fallbacks offer_failures closes muted_audio_sdps",
        last_path=("native", "provider", "fallback"),
    )
    provider = src.get("last_provider")
    if isinstance(provider, str):
        result["last_provider"] = (
            provider if _SAFE_PROVIDER.fullmatch(provider) else "other"
        )
    for key in ("last_fallback_reason", "last_error"):
        val = src.get(key)
        if isinstance(val, str):
            result[key] = val if _SAFE_ERROR.fullmatch(val) else "other"
    tokens = mapping(bindings)
    result["active_tokens"] = len(tokens)
    result["active_sessions"] = sum(
        1 for entry in tokens.values() if isinstance(entry, Mapping) and entry.get("session") is not None
    )
    return result


async def async_get_config_entry_diagnostics(hass, entry):
    if entry.unique_id == SPEAKERS:
        opts_summary = speaker_options(entry.options)
        if pro.cached_stored_token(hass) is not None:
            opts_summary["pro_license_configured"] = True
        result = {
            "entry": {"kind": "speakers"},
            "options": opts_summary,
        }

        announcement = hass.data.get(DOMAIN, {}).get("last_announcement")
        if announcement:
            result["last_announcement"] = announcement.snapshot()
        return result

    config = entry.data
    result = {
        "entry": {
            "kind": "receiver",
            "host_configured": bool(config.get("host")),
            "custom_port": config.get("port", PORT) != PORT,
            "pin_configured": bool(config.get("cert_sha256")),
            "token_configured": bool(config.get("token")),
            "offline_warnings_enabled": (
                getattr(entry, "options", None) or {}
            ).get("offline_warnings_enabled")
            is not False,
        }
    }
    box = getattr(entry, "runtime_data", None)
    if box is not None:
        result["entry"].update(
            auth_failed=box.auth_failed, last_update_success=box.last_update_success
        )
        result["connection"] = box.health.snapshot()
        manager = getattr(getattr(box, "quick_controls", None), "panels", None)
        if manager and manager.capable:
            result["panel_status"] = {"linked": manager.linked, "pending": manager.pending}
        result["adb_restart"] = getattr(box, "adb_restart", None)
        if isinstance(box.data, dict) and box.data.get("edition") == "webos":
            result["lg_wake"] = lg_wake.get(hass).status(entry)
        options = getattr(entry, "options", None) or {}
        adb_target = adb_updater.adb_target_from_entry(entry)
        if (
            options.get("adb_update_enabled")
            or options.get("adb_recovery_enabled")
            or adb_target.mode == adb_updater.ADB_MODE_WIRELESS
        ):
            result["adb_connection_mode"] = adb_target.mode
            result["adb_wireless_paired"] = bool(adb_target.tls_guid)
        result["tv_power"] = {
            "entity_set": bool(options.get(tv_power.ENTITY_OPTION)),
            "mac_set": bool(options.get(tv_power.MAC_OPTION)),
        }
        adb_mon = getattr(box, "adb_remote", None)
        if adb_mon is not None and (
            adb_remote.configured(box) is not None
            or adb_mon.connects
            or adb_mon.reconnects
            or adb_mon.events_fired
        ):
            result["adb_remote"] = adb_mon.status_snapshot()
        result["remote_keys"] = remote_keys_summary(getattr(box, "remote_keys", None))
        if box.camera_prepare is not None:
            result["last_camera_preparation"] = camera_preparation_summary(box.camera_prepare)
        wstats = mapping(getattr(box, "webrtc_stats", None))
        wbindings = mapping(getattr(box, "webrtc", None))
        if wbindings or any(
            type(wstats.get(k)) is int and wstats[k] > 0
            for k in ("offers", "offer_failures", "fallbacks", "closes")
        ):
            result["webrtc"] = webrtc_summary(wstats, wbindings)
        psummary = push_stream_summary(
            getattr(box, "push_stream_stats", None),
            getattr(box, "push_streams", None),
        )
        if psummary is not None:
            result["push_stream"] = psummary
        if box.audio_receipts.latest is not None:
            result["last_announcement"] = box.audio_receipts.latest.snapshot()
        status = mapping(box.data)
        if "last_camera" not in status and box.camera_events.last:
            status = {**status, "last_camera": box.camera_events.last}
        result["status"] = receiver_status(status)
        wire_diag, diag_meta = await fetch_receiver_diagnostics(box)
        if wire_diag is not None:
            result["receiver_diagnostics"] = wire_diag
            result["receiver_diagnostics_meta"] = diag_meta
        elif "receiver_diagnostics_error" in diag_meta:
            result["receiver_diagnostics_error"] = diag_meta["receiver_diagnostics_error"]
        if getattr(box, "last_motion", None):
            result["last_motion"] = fields(
                box.last_motion, flags="ok", numbers="status",
                phase=("motion", "quiet", "restore", "renew"), behavior=("existing", "persistent", "motion_only"),
                error=("none", "unknown monitor", "cannot connect", "unauthorized", "TV unloaded", "monitor conflict",
                       "network unreachable", "host lookup failed", "connection dropped", "connection refused",
                       "connection timed out", "certificate changed", "not https",
                       "bad index", "wall monitor", "preparation failed", "overlay not allowed",
                       "update the TV app for managed motion", "Herald Pro required for switching monitor feeds"),
            )
        result["snapshots"] = snapshot_history(box.snapshots)
    return result
