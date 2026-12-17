"""Support reports for sharing. Restore snapshots remain private.

Extend fields() selections for ordinary flags, metrics and protocol states.
Summarize user-controlled strings and maps at their owning section instead.
"""

import re
from collections.abc import Mapping

from . import pro
from .const import DOMAIN, PORT, SPEAKERS


def mapping(value):
    return value if isinstance(value, Mapping) else {}


def rows(value):
    return value if isinstance(value, (list, tuple)) else ()


def fields(source, *, flags="", numbers="", **choices):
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
        flags="ok screen_on overlay_allowed battery_exempt tts_ready audio_busy sound_playing pro animated_gif_v1 tv_state_v1 tv_control_v1 media_target_v1 monitor_buttons_v1 camera_crop_v1 floating_icons_v1 button_receipts_v1",
        numbers="api tls_failures event_seq quiet_seconds temp_files clips images chips cards_visible cards_queued settings_revision max_card_buttons",
        pro_source=("free", "license", "play"),
        edition=("standard", "remote_shortcut", "play", "tizen"),
        mqtt=CONNECTION,
        ntfy=(*CONNECTION, "unauthorized"),
        compat=("off", "listening", "port in use"),
    )
    age = source.get("screen_changed_s")
    if "screen_on" in result and type(age) is int and 0 <= age <= 315360000:
        result["screen_changed_s"] = age
    if type(source.get("monitor_select_v1")) is bool:
        result["monitor_select_v1"] = source["monitor_select_v1"]
    if type(source.get("monitor_motion_v1")) is bool:
        result["monitor_motion_v1"] = source["monitor_motion_v1"]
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
            for t in ("direct", "webrtc", "whep", "mjpeg", "snapshot", "fallback")
            if t in rows(source["video_transports"])
        ]
    card = source.get("last_card")
    if isinstance(card, Mapping):
        result["last_card"] = fields(
            card,
            numbers="ms",
            flags="after_first_frame",
            type=CARD_TYPES,
            state=CARD_STATES,
            kind=("image", "video"),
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
                "app_launch_supported volume_fixed navigation_supported"
            ),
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


_SAFE_PROVIDER = re.compile(r"^[a-z0-9_]{1,32}$")
_SAFE_ERROR = re.compile(r"^[A-Za-z0-9_.-]{1,48}(?: \(HTTP \d{3}\))?$")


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
        }
    }
    box = getattr(entry, "runtime_data", None)
    if box is not None:
        result["entry"].update(
            auth_failed=box.auth_failed, last_update_success=box.last_update_success
        )
        result["connection"] = box.health.snapshot()
        result["adb_restart"] = getattr(box, "adb_restart", None)
        result["remote_keys"] = getattr(box, "remote_keys", None)
        if box.camera_prepare is not None:
            result["last_camera_preparation"] = dict(box.camera_prepare)
        wstats = mapping(getattr(box, "webrtc_stats", None))
        wbindings = mapping(getattr(box, "webrtc", None))
        if wbindings or any(
            type(wstats.get(k)) is int and wstats[k] > 0
            for k in ("offers", "offer_failures", "fallbacks", "closes")
        ):
            result["webrtc"] = webrtc_summary(wstats, wbindings)
        if box.audio_receipts.latest is not None:
            result["last_announcement"] = box.audio_receipts.latest.snapshot()
        status = mapping(box.data)
        if "last_camera" not in status and box.camera_events.last:
            status = {**status, "last_camera": box.camera_events.last}
        result["status"] = receiver_status(status)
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
