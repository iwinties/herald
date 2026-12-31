"""LG webOS camera playback preferences and bounded in-memory adaptive recovery."""

from collections import OrderedDict
import time
from urllib.parse import urlsplit

from homeassistant.components.camera.helper import get_camera_from_entity_id
from homeassistant.exceptions import ServiceValidationError

from . import const, webrtc

OPT_PLAYBACK = "webos_playback"
OPT_ADAPTIVE = "webos_adaptive_recovery"
OPT_CAMERA_CHOICES = "webos_camera_choices"
MAX_CAMERA_CHOICES = 64

MODES = const.WEBOS_PLAYBACK_MODES
VIDEO_TRANSPORTS = ("stream", "webrtc", "hls")
IMAGE_TRANSPORTS = ("push", "mjpeg", "snapshot")
PRIMARY_VIDEO_KINDS = ("direct", "webrtc", "hls")

PROTECT_VIDEO_REJECTED = (
    "Protect current playback on LG webOS does not allow native video streams; "
    "use an image stream (push, mjpeg, snapshot) or override webos_playback"
)
PROTECT_HARDWARE_REJECTED = "Protect current playback cannot use decoder hardware"
INVALID_PLAYBACK_MODE = "Select webos_playback auto, protect or quality"
_ATTEMPT_MAX_AGE = 3600.0
_PROBE_PENDING_WINDOW = 30.0


class NoImageTransportError(ServiceValidationError):
    """No decoder-free image transport can serve this camera request on this receiver."""


class CameraUnavailableError(ServiceValidationError):
    """The requested camera entity is unavailable in Home Assistant."""


def is_webos_edition(data) -> bool:
    """True when receiver status reports the LG webOS edition."""
    return isinstance(data, dict) and data.get("edition") == "webos"


def is_webos_box(box) -> bool:
    """True when a coordinator box currently represents an LG webOS receiver."""
    return box is not None and is_webos_edition(getattr(box, "data", None))


def decoder_policy_known(box) -> bool:
    """True when this LG TV can decode camera video itself, away from its own video player."""
    if not is_webos_box(box):
        return False
    decoders = box.data.get("video_decoders")
    return isinstance(decoders, list) and "software" in decoders


def soft_h264(box) -> bool | None:
    """What the TV learned about decoding H.264 itself: True, False, or None before its first try."""
    data = getattr(box, "data", None)
    value = data.get("soft_h264") if isinstance(data, dict) else None
    return value if isinstance(value, bool) else None


def software_playable(resolved) -> bool:
    """True for a source the TV can decode itself: WebRTC, or a direct RTSP stream."""
    if "webrtc" in resolved:
        return True
    url = resolved.get("url")
    if not isinstance(url, str):
        return False
    try:
        return urlsplit(url).scheme in ("rtsp", "rtsps")
    except ValueError:
        return False


def configured_mode(entry) -> str:
    """Return the saved per-TV webOS playback preference, defaulting to auto."""
    options = getattr(entry, "options", None) or {}
    mode = options.get(OPT_PLAYBACK)
    return mode if isinstance(mode, str) and mode in MODES else const.WEBOS_PLAYBACK_AUTO


def adaptive_enabled(entry) -> bool:
    """True only when opt-in adaptive recovery is explicitly enabled for this TV."""
    options = getattr(entry, "options", None) or {}
    return options.get(OPT_ADAPTIVE) is True


def normalize_override(value):
    """Validate an optional per-action webos_playback override."""
    if value is None:
        return None
    if isinstance(value, str) and value in MODES:
        return value
    raise ServiceValidationError(INVALID_PLAYBACK_MODE)


def camera_choices(entry):
    """Only registry IDs are durable. Reusing a camera entity name must not inherit a choice."""
    saved = (getattr(entry, "options", None) or {}).get(OPT_CAMERA_CHOICES)
    if not isinstance(saved, dict):
        return {}
    return {k: v for k, v in saved.items() if isinstance(k, str) and k and v in MODES}


def effective_mode(box, override=None, *, camera_id=None) -> str | None:
    """Explicit action, confirmed camera choice, then this LG TV's default."""
    validated = normalize_override(override)
    if not is_webos_box(box):
        return None
    entry = getattr(box, "entry", None)
    if not validated and camera_id:
        validated = camera_choices(entry).get(camera_id)
    return validated or configured_mode(entry)


def _box_stream(box) -> str | None:
    stream = getattr(box, "event_stream", None)
    if isinstance(stream, str) and stream:
        return stream
    data = getattr(box, "data", None)
    data_stream = data.get("stream") if isinstance(data, dict) else None
    return data_stream if isinstance(data_stream, str) and data_stream else None


def _has_image_backup(video) -> bool:
    if not isinstance(video, dict):
        return False
    fb = video.get("fallback")
    return isinstance(fb, dict) and any(kind in fb for kind in IMAGE_TRANSPORTS)


def _video_kind(video) -> str | None:
    if not isinstance(video, dict):
        return None
    if "webrtc" in video:
        return "webrtc"
    if "whep" in video:
        return "whep"
    if "push" in video:
        return "push"
    if "mjpeg" in video:
        return "mjpeg"
    if "snapshot" in video:
        return "snapshot"
    url = video.get("url")
    if isinstance(url, str):
        return "hls" if "/api/hls/" in url else "direct"
    return None


def _is_truthy_fallback(event: dict) -> bool:
    fb = event.get("fallback")
    return fb is True or (isinstance(fb, str) and bool(fb.strip()))


async def resolve_image_only(
    hass,
    entity_id,
    schemes,
    transports,
    *,
    allow_ephemeral=True,
    signed_ttl=webrtc.SIGNED_CAMERA_TTL,
):
    """Resolve a decoder-free image route: push, then signed MJPEG, then signed snapshot."""
    if not webrtc.camera_present(hass, entity_id, get_camera_from_entity_id):
        raise CameraUnavailableError(f"{entity_id} is unavailable")

    if webrtc.placeholder_only(hass, entity_id):
        raise NoImageTransportError(webrtc.PLACEHOLDER_REASON)

    if "push" in transports:
        return await webrtc.resolve(
            hass,
            entity_id,
            "push",
            schemes,
            transports,
            allow_ephemeral=allow_ephemeral,
            signed_ttl=signed_ttl,
        )

    if allow_ephemeral:
        for candidate in ("mjpeg", "snapshot"):
            if candidate not in transports:
                continue
            try:
                return await webrtc.resolve(
                    hass,
                    entity_id,
                    candidate,
                    schemes,
                    transports,
                    allow_ephemeral=True,
                    signed_ttl=signed_ttl,
                )
            except ServiceValidationError as exc:
                raise NoImageTransportError(str(exc)) from None

    if not allow_ephemeral and ("mjpeg" in transports or "snapshot" in transports):
        raise NoImageTransportError(
            "Protect current playback needs push stream support on this LG webOS TV "
            "for monitors or uncapped cards"
        )
    raise NoImageTransportError(
        "This LG webOS TV does not advertise push, MJPEG, or snapshot support "
        "needed for Protect current playback"
    )


class PlaybackHistory:
    """Bounded in-memory per-box, per-camera adaptive recovery history for LG webOS.

    Only correlated Automatic attempts with a confirmed working image backup after repeated
    failures enter adaptive mode. Entries expire automatically, probe primary video again
    after cooldown, and can be reset at any time. Never persists to disk or exposes entity
    IDs or signed URLs in diagnostics.
    """

    def __init__(self, *, clock=None):
        self._clock = clock
        self._seq = 0
        self._attempts: OrderedDict[str, dict] = OrderedDict()
        self._cameras: OrderedDict[str, dict] = OrderedDict()
        self._masked: OrderedDict[str, list[dict]] = OrderedDict()

    def _now(self) -> float:
        return self._clock() if self._clock is not None else time.monotonic()

    def _next_seq(self) -> int:
        self._seq += 1
        return self._seq

    def _prune(self, now: float) -> None:
        for card_id in [
            cid
            for cid, att in self._attempts.items()
            if (now - att["created_at"]) >= _ATTEMPT_MAX_AGE
        ]:
            att = self._attempts.pop(card_id, None)
            if att is not None:
                self._settle(att, now)
        for entity_id in list(self._masked):
            live_ats = [
                a["state_at"]
                for a in self._attempts.values()
                if a["entity_id"] == entity_id
                and not a["superseded"]
                and a["state"] == "fallback_ok"
                and a["camera_gen"] is None
            ]
            kept = self._live_chain(self._masked[entity_id], now, extra_ats=live_ats)
            if kept:
                self._masked[entity_id] = kept
            else:
                self._masked.pop(entity_id, None)
        for entity_id in list(self._cameras):
            self._recompute(entity_id, now)

    def reset(self) -> None:
        """Clear all learned camera outcomes and in-flight attempt correlations."""
        self._cameras.clear()
        self._attempts.clear()
        self._masked.clear()

    def clear_attempts(self) -> None:
        """Drop in-flight card correlations (e.g., on receiver restart or event gap)."""
        ts = self._now()
        while self._attempts:
            _, att = self._attempts.popitem(last=False)
            self._settle(att, ts)
        self._masked.clear()
        for entity_id in list(self._cameras):
            rec = self._cameras.get(entity_id)
            if rec is not None:
                rec["probe_pending_until"] = 0.0
                self._recompute(entity_id, ts)

    def active_count(self, *, now: float | None = None) -> int:
        """Safe aggregate count of cameras currently using adaptive image recovery."""
        ts = self._now() if now is None else now
        self._prune(ts)
        return sum(1 for rec in self._cameras.values() if rec["adaptive_active"])

    def summary(self, *, now: float | None = None) -> dict:
        """Sanitized aggregate counts only — no camera IDs, card IDs, or URLs."""
        ts = self._now() if now is None else now
        self._prune(ts)
        return {
            "tracked_cameras": sum(
                1 for rec in self._cameras.values() if rec["failures"] > 0 or rec["adaptive_active"]
            ),
            "active_adaptive_cameras": sum(
                1 for rec in self._cameras.values() if rec["adaptive_active"]
            ),
            "pending_attempts": len(self._attempts),
        }

    def plan(self, entity_id: str, *, now: float | None = None) -> str:
        """Decide 'primary', 'adaptive_image', or 'probe_primary' for an Automatic alert."""
        if not isinstance(entity_id, str) or not entity_id:
            return "primary"
        ts = self._now() if now is None else now
        self._prune(ts)
        rec = self._cameras.get(entity_id)
        if rec is None or not rec["adaptive_active"]:
            return "primary"
        if (
            ts >= rec.get("probe_pending_until", 0.0)
            and (ts - rec["last_probe_at"]) >= const.WEBOS_ADAPTIVE_PROBE_COOLDOWN
        ):
            rec["probe_pending_until"] = ts + _PROBE_PENDING_WINDOW
            return "probe_primary"
        return "adaptive_image"

    def prefers_adaptive_image(self, entity_id: str, *, now: float | None = None) -> bool:
        """Read-only check for non-card callers (e.g., monitors) without scheduling a probe."""
        if not isinstance(entity_id, str) or not entity_id:
            return False
        ts = self._now() if now is None else now
        self._prune(ts)
        rec = self._cameras.get(entity_id)
        if rec is None or not rec["adaptive_active"]:
            return False
        return (ts - rec["last_probe_at"]) < const.WEBOS_ADAPTIVE_PROBE_COOLDOWN

    def cancel_pending_probe(self, entity_id: str) -> None:
        rec = self._cameras.get(entity_id)
        if rec is not None:
            rec["probe_pending_until"] = 0.0

    def remember_attempt(
        self,
        card_id: str,
        entity_id: str,
        *,
        stream: str | None = None,
        event_seq_floor: int | None = None,
        primary_kind: str | None = None,
        has_image_backup: bool = False,
        is_probe: bool = False,
        adaptive_image: bool = False,
        now: float | None = None,
    ) -> None:
        if (
            not isinstance(card_id, str)
            or not card_id
            or len(card_id) > 64
            or not isinstance(entity_id, str)
            or not entity_id
        ):
            return
        ts = self._now() if now is None else now
        self._prune(ts)
        replaced = self._attempts.pop(card_id, None)
        if replaced is not None:
            self._settle(replaced, ts)

        rec = self._cameras.get(entity_id)
        effective_probe = bool(
            is_probe
            and rec is not None
            and self._eval(entity_id, rec, ts, ignore_primary=True)["adaptive_active"]
        )
        floor = (
            event_seq_floor
            if type(event_seq_floor) is int and event_seq_floor >= 0
            else None
        )
        self._attempts[card_id] = {
            "id": self._next_seq(),
            "entity_id": entity_id,
            "stream": stream if isinstance(stream, str) and stream else None,
            "event_seq_floor": floor,
            "primary_kind": primary_kind,
            "has_image_backup": bool(has_image_backup),
            "is_probe": effective_probe,
            "adaptive_image": bool(adaptive_image),
            "camera_gen": rec["gen"] if rec is not None and (effective_probe or adaptive_image) else None,
            "created_at": ts,
            "primary_failed": False,
            "backup_played": False,
            "backup_failed": False,
            "state": None,
            "state_order": None,
            "state_at": None,
            "superseded": False,
        }
        if effective_probe and rec is not None:
            rec["probe_pending_until"] = 0.0
            self._recompute(entity_id, ts)
        while len(self._attempts) > const.WEBOS_ATTEMPTS_MAX:
            _, evicted = self._attempts.popitem(last=False)
            self._settle(evicted, ts)

    def _match_attempt(self, event: dict, *, stream: str | None = None):
        if not isinstance(event, dict):
            return None, None
        card_id = event.get("id")
        if (
            not isinstance(card_id, str)
            or not card_id
            or card_id not in self._attempts
        ):
            return None, None
        attempt = self._attempts[card_id]
        if (
            attempt["stream"] is not None
            and isinstance(stream, str)
            and stream
            and stream != attempt["stream"]
        ):
            return None, None
        floor = attempt["event_seq_floor"]
        seq = event.get("seq")
        if floor is not None and type(seq) is int and seq <= floor:
            return None, None
        return card_id, attempt

    def _primary_barrier(self, entity_id: str) -> tuple[int | None, int | None]:
        """A live primary temporarily masks recoveries older than its request or first frame."""
        primaries = [
            a for a in self._attempts.values()
            if a["entity_id"] == entity_id and not a["superseded"] and a["state"] == "primary_ok"
        ]
        if not primaries:
            return None, None
        return max(a["state_order"] for a in primaries), max(a["id"] for a in primaries)

    def _eval(self, entity_id: str, rec: dict, now: float, *, ignore_primary: bool = False) -> dict:
        """Combine completed recoveries with the current outcome of each open card.

        A late failure removes just that card. Keep masked recoveries until a
        primary finishes, since a primary can still freeze after its first frame.
        """
        p_ord, p_id = (None, None) if ignore_primary else self._primary_barrier(entity_id)
        gen = rec["gen"]
        live_recs, probe_ts = [], []
        for a in self._attempts.values():
            if a["entity_id"] != entity_id or a["superseded"] or a["camera_gen"] != gen:
                continue
            if a["state"] == "fallback_ok":
                live_recs.append(
                    {"id": a["id"], "order": a["state_order"], "at": a["state_at"], "is_probe": a["is_probe"]}
                )
            if a["is_probe"] and a["state"] != "backup_failed":
                probe_ts.append(a["created_at"])

        recoveries = sorted(
            (
                r for r in (*rec["retired"], *live_recs)
                if p_ord is None or (r["order"] >= p_ord and r["id"] >= p_id)
            ),
            key=lambda r: (r["at"], r["order"]),
        )
        ttl, threshold = const.WEBOS_ADAPTIVE_TTL, max(1, const.WEBOS_ADAPTIVE_FAILURES)
        active, failures, updated_at, expires_at, act_probe = False, 0, None, None, None
        for r in recoveries:
            ts_r = r["at"]
            if expires_at is not None and expires_at <= ts_r:
                active, failures, act_probe = False, 0, None
            was_active = active
            failures += 1
            active = was_active or failures >= threshold
            updated_at, expires_at = ts_r, ts_r + ttl
            if r["is_probe"] or (active and not was_active):
                act_probe = ts_r if act_probe is None else max(act_probe, ts_r)

        if expires_at is None or expires_at <= now:
            active, failures, updated_at, expires_at, act_probe = False, 0, None, None, None
        probes = [t for t in (rec["base_probe_at"], act_probe, *probe_ts) if t is not None]
        return {
            "failures": failures,
            "adaptive_active": active,
            "last_probe_at": max(probes) if probes else updated_at,
            "expires_at": expires_at,
        }

    @staticmethod
    def _live_chain(entries: list[dict], now: float, *, extra_ats: list[float] | tuple[float, ...] = ()) -> list[dict]:
        if not entries:
            return []
        ttl = const.WEBOS_ADAPTIVE_TTL
        events = [(r["at"], r["order"], r) for r in entries]
        events.extend((at, -1, None) for at in extra_ats)
        events.sort(key=lambda item: (item[0], item[1]))
        chain: list[dict] = []
        expires_at: float | None = None
        for ts_r, _, entry in events:
            if expires_at is not None and expires_at <= ts_r:
                chain = []
            if entry is not None:
                chain.append(entry)
            expires_at = ts_r + ttl
        if expires_at is None or expires_at <= now:
            return []
        return chain

    @staticmethod
    def _append_bounded(entries: list[dict], items: list[dict]) -> None:
        entries.extend(items)
        entries.sort(key=lambda r: (r["at"], r["order"]))
        cap = max(1, const.WEBOS_ADAPTIVE_FAILURES)
        if len(entries) > cap:
            del entries[:-cap]

    def _record_masked(self, entity_id: str, entry: dict, now: float) -> None:
        """Hold bounded transient recovery evidence while a live primary masks this camera."""
        entries = list(self._masked.get(entity_id, ()))
        entries.append(entry)
        entries = self._live_chain(entries, now)
        if not entries:
            self._masked.pop(entity_id, None)
            return
        self._append_bounded(entries, [])
        self._masked[entity_id] = entries
        self._masked.move_to_end(entity_id)
        while len(self._masked) > const.WEBOS_HISTORY_MAX_CAMERAS:
            self._masked.popitem(last=False)

    def _restore_unmasked(self, entity_id: str, now: float) -> None:
        """Promote valid masked recoveries once no live primary masks them."""
        p_ord, p_id = self._primary_barrier(entity_id)
        ttl = const.WEBOS_ADAPTIVE_TTL

        still_masked: list[dict] = []
        unmasked_settled: list[dict] = []
        if entity_id in self._masked:
            for r in self._masked[entity_id]:
                if p_ord is not None and (r["order"] < p_ord or r["id"] < p_id):
                    still_masked.append(r)
                else:
                    unmasked_settled.append(r)
            still_masked = self._live_chain(still_masked, now)
            if still_masked:
                self._masked[entity_id] = still_masked
            else:
                self._masked.pop(entity_id, None)

        unmasked_live: list[dict] = []
        for a in self._attempts.values():
            if (
                a["entity_id"] != entity_id
                or a["superseded"]
                or a["state"] != "fallback_ok"
                or a["camera_gen"] is not None
            ):
                continue
            if p_ord is None or (a["state_order"] >= p_ord and a["id"] >= p_id):
                unmasked_live.append(a)

        if unmasked_settled or unmasked_live:
            latest_at = max(
                [*(r["at"] for r in unmasked_settled), *(a["state_at"] for a in unmasked_live)]
            )
            if entity_id not in self._cameras and latest_at + ttl <= now:
                return
            rec = self._ensure_camera(entity_id)
            if unmasked_settled:
                self._append_bounded(rec["retired"], unmasked_settled)
            for a in unmasked_live:
                a["camera_gen"] = rec["gen"]
            self._cameras.move_to_end(entity_id)
            self._recompute(entity_id, now)
            return

        if entity_id in self._cameras:
            self._recompute(entity_id, now)

    def _drop_camera(self, entity_id: str, *, evicted: bool) -> None:
        rec = self._cameras.pop(entity_id, None)
        if rec is None:
            return
        if evicted:
            self._masked.pop(entity_id, None)
        for a in self._attempts.values():
            if a["entity_id"] != entity_id:
                continue
            if a["camera_gen"] == rec["gen"]:
                if evicted:
                    a["superseded"] = True
                elif a["is_probe"] and a["state"] is None:
                    a["is_probe"] = False
            elif evicted and a["camera_gen"] is None and a["state"] == "fallback_ok":
                a["superseded"] = True

    def _recompute(self, entity_id: str, now: float) -> dict | None:
        rec = self._cameras.get(entity_id)
        if rec is None:
            return None
        base = self._eval(entity_id, rec, now, ignore_primary=True)
        if base["expires_at"] is None:
            self._drop_camera(entity_id, evicted=False)
            return None
        rec.update(self._eval(entity_id, rec, now))
        return rec

    def _clear_camera(
        self, entity_id: str, *, created_cutoff: int, now: float, order_cutoff: int | None = None
    ) -> None:
        def cleared(item_id: int, item_order: int | None) -> bool:
            if order_cutoff is not None:
                return item_id < created_cutoff or (item_order is not None and item_order < order_cutoff)
            return item_id <= created_cutoff

        rec = self._cameras.get(entity_id)
        if rec is not None:
            rec["retired"] = [r for r in rec["retired"] if not cleared(r["id"], r["order"])]
        if entity_id in self._masked:
            kept = [r for r in self._masked[entity_id] if not cleared(r["id"], r["order"])]
            if kept:
                self._masked[entity_id] = kept
            else:
                self._masked.pop(entity_id, None)
        for a in self._attempts.values():
            if a["entity_id"] != entity_id:
                continue
            if a["id"] < created_cutoff or (
                order_cutoff is not None and a["state"] == "fallback_ok" and cleared(a["id"], a["state_order"])
            ):
                a["superseded"] = True
        self._restore_unmasked(entity_id, now)

    def _settle(self, attempt: dict, now: float, *, skipped: bool = False) -> None:
        """Commit the final outcome of a card after it leaves the active attempts."""
        if attempt["superseded"]:
            return
        entity_id = attempt["entity_id"]
        rec = self._cameras.get(entity_id)
        same_gen = rec is not None and attempt["camera_gen"] == rec["gen"]
        if (
            same_gen
            and attempt["is_probe"]
            and not (skipped and attempt["state"] is None and not attempt["primary_failed"])
        ):
            base = rec["base_probe_at"]
            rec["base_probe_at"] = attempt["created_at"] if base is None else max(base, attempt["created_at"])
        if attempt["state"] == "primary_ok" and attempt["state_order"] is not None:
            self._clear_camera(
                entity_id, created_cutoff=attempt["id"], order_cutoff=attempt["state_order"], now=now
            )
            return
        if attempt["state"] == "fallback_ok" and attempt["camera_gen"] is None:
            p_ord, p_id = self._primary_barrier(entity_id)
            if p_ord is not None and (attempt["state_order"] < p_ord or attempt["id"] < p_id):
                self._record_masked(
                    entity_id,
                    {
                        "id": attempt["id"],
                        "order": attempt["state_order"],
                        "at": attempt["state_at"],
                        "is_probe": False,
                    },
                    now,
                )
            return
        if same_gen and attempt["state"] == "fallback_ok":
            self._append_bounded(
                rec["retired"],
                [
                    {
                        "id": attempt["id"],
                        "order": attempt["state_order"],
                        "at": attempt["state_at"],
                        "is_probe": attempt["is_probe"],
                    }
                ],
            )
        if same_gen:
            self._recompute(entity_id, now)

    def _ensure_camera(self, entity_id: str) -> dict:
        rec = self._cameras.get(entity_id)
        if rec is not None:
            return rec
        rec = {
            "gen": self._next_seq(),
            "retired": [],
            "base_probe_at": None,
            "probe_pending_until": 0.0,
            "failures": 0,
            "adaptive_active": False,
            "last_probe_at": None,
            "expires_at": None,
        }
        self._cameras[entity_id] = rec
        while len(self._cameras) > const.WEBOS_HISTORY_MAX_CAMERAS:
            self._drop_camera(next(iter(self._cameras)), evicted=True)
        return rec

    def on_card_media(
        self,
        event: dict,
        *,
        stream: str | None = None,
        now: float | None = None,
    ) -> None:
        """Observe a correlated video card.media event without inferring from ambiguous states."""
        if not isinstance(event, dict) or event.get("kind") != "video":
            return
        state = event.get("state")
        if state not in ("playing", "failed"):
            return
        ts = self._now() if now is None else now
        self._prune(ts)
        _, attempt = self._match_attempt(event, stream=stream)
        if attempt is None:
            return

        entity_id = attempt["entity_id"]
        is_fallback = _is_truthy_fallback(event)

        if attempt["adaptive_image"]:
            if state == "failed" and not is_fallback and attempt["state"] != "adaptive_failed" and not attempt["superseded"]:
                attempt["state"], attempt["state_order"], attempt["state_at"] = "adaptive_failed", self._next_seq(), ts
                rec = self._cameras.get(entity_id)
                if rec is not None and attempt["camera_gen"] == rec["gen"]:
                    self._clear_camera(entity_id, created_cutoff=attempt["id"], now=ts)
            return

        if attempt["primary_kind"] not in PRIMARY_VIDEO_KINDS:
            return

        if is_fallback:
            if not attempt["has_image_backup"]:
                return
            if state == "failed":
                if attempt["backup_failed"]:
                    return
                was_primary = not attempt["superseded"] and attempt["state"] == "primary_ok"
                attempt["backup_failed"] = True
                attempt["state"], attempt["state_order"], attempt["state_at"] = "backup_failed", self._next_seq(), ts
                rec = self._cameras.get(entity_id)
                if attempt["superseded"] or rec is None or attempt["camera_gen"] != rec["gen"]:
                    if was_primary:
                        self._restore_unmasked(entity_id, ts)
                    return
                if attempt["is_probe"]:
                    base = rec["base_probe_at"]
                    rec["base_probe_at"] = attempt["created_at"] if base is None else max(base, attempt["created_at"])
                    has_newer_ok = any(r["id"] > attempt["id"] for r in rec["retired"]) or any(
                        a["entity_id"] == entity_id and not a["superseded"] and a["state"] == "fallback_ok"
                        and a["camera_gen"] == rec["gen"] and a["id"] > attempt["id"]
                        for a in self._attempts.values()
                    )
                    if not has_newer_ok:
                        self._clear_camera(entity_id, created_cutoff=attempt["id"], now=ts)
                        return
                if was_primary:
                    self._restore_unmasked(entity_id, ts)
                else:
                    self._recompute(entity_id, ts)
                return
            if attempt["superseded"] or attempt["backup_failed"] or attempt["state"] == "fallback_ok":
                return
            was_primary = attempt["state"] == "primary_ok"
            if was_primary:
                attempt["state"] = attempt["state_order"] = attempt["state_at"] = None
            attempt["backup_played"] = True
            order = self._next_seq()
            rec = self._cameras.get(entity_id)
            p_ord, p_id = self._primary_barrier(entity_id)
            masked = p_ord is not None and (order < p_ord or attempt["id"] < p_id)
            if masked and not (rec is not None and attempt["is_probe"] and attempt["camera_gen"] == rec["gen"]):
                attempt["state"], attempt["state_order"], attempt["state_at"] = "fallback_ok", order, ts
                attempt["is_probe"] = False
                attempt["camera_gen"] = None
                if was_primary:
                    self._restore_unmasked(entity_id, ts)
                return
            if rec is None:
                rec = self._ensure_camera(entity_id)
            attempt["state"], attempt["state_order"], attempt["state_at"] = "fallback_ok", order, ts
            if not (attempt["is_probe"] and attempt["camera_gen"] == rec["gen"]):
                attempt["is_probe"] = False
            attempt["camera_gen"] = rec["gen"]
            self._cameras.move_to_end(entity_id)
            if was_primary:
                self._restore_unmasked(entity_id, ts)
            else:
                self._recompute(entity_id, ts)
            return

        if state == "failed":
            attempt["primary_failed"] = True
            if attempt["superseded"] or attempt["state"] != "primary_ok":
                return
            attempt["state"] = attempt["state_order"] = attempt["state_at"] = None
            self._restore_unmasked(entity_id, ts)
            return

        if (
            attempt["superseded"]
            or attempt["primary_failed"]
            or attempt["backup_played"]
            or attempt["backup_failed"]
            or attempt["state"] is not None
        ):
            return
        attempt["state"], attempt["state_order"], attempt["state_at"] = "primary_ok", self._next_seq(), ts
        rec = self._cameras.get(entity_id)
        if rec is not None:
            attempt["camera_gen"] = rec["gen"]
            self._recompute(entity_id, ts)

    def on_card_terminal(
        self,
        event: dict,
        *,
        stream: str | None = None,
        now: float | None = None,
    ) -> None:
        """Retire a correlated attempt on card.ended or card.skipped."""
        if not isinstance(event, dict) or event.get("type") not in ("card.ended", "card.skipped"):
            return
        ts = self._now() if now is None else now
        self._prune(ts)
        card_id, attempt = self._match_attempt(event, stream=stream)
        if card_id is None or attempt is None:
            return
        self._attempts.pop(card_id, None)
        self._settle(attempt, ts, skipped=(event.get("type") == "card.skipped"))


def ensure(box) -> PlaybackHistory:
    """Lazily initialize per-box playback history so lightweight test boxes work."""
    history = getattr(box, "webos_playback", None)
    if not isinstance(history, PlaybackHistory):
        history = PlaybackHistory()
        box.webos_playback = history
    return history


def remember_card_attempt(box, card_id, entity_id, video, reply, playback_meta=None) -> None:
    """Register a correlated webOS Automatic card attempt when adaptive recovery is opted in."""
    if not is_webos_box(box) or not adaptive_enabled(getattr(box, "entry", None)):
        return
    if not isinstance(reply, dict) or reply.get("ok") is False or reply.get("state") == "skipped":
        return
    meta = playback_meta if isinstance(playback_meta, dict) else {}
    if meta.get("effective_mode") != const.WEBOS_PLAYBACK_AUTO:
        return
    if meta.get("requested_transport", "auto") != "auto":
        return
    primary_kind = _video_kind(video)
    adaptive_image = bool(meta.get("adaptive_image"))
    if not adaptive_image and primary_kind not in PRIMARY_VIDEO_KINDS:
        return
    ensure(box).remember_attempt(
        card_id,
        entity_id,
        stream=_box_stream(box),
        event_seq_floor=reply.get("event_seq"),
        primary_kind=primary_kind,
        has_image_backup=_has_image_backup(video),
        is_probe=bool(meta.get("is_probe")),
        adaptive_image=adaptive_image,
    )


def on_card_media(box, event: dict) -> None:
    """Forward a video card.media event into per-box webOS adaptive history when opted in."""
    if not is_webos_box(box) or not adaptive_enabled(getattr(box, "entry", None)):
        return
    ensure(box).on_card_media(event, stream=_box_stream(box))


def on_card_terminal(box, event: dict) -> None:
    """Retire a tracked webOS attempt on card.ended or card.skipped."""
    if not is_webos_box(box):
        return
    history = getattr(box, "webos_playback", None)
    if isinstance(history, PlaybackHistory):
        history.on_card_terminal(event, stream=_box_stream(box))


def clear_attempts(box) -> None:
    """Drop in-flight correlated attempts on a box if playback history is initialized."""
    history = getattr(box, "webos_playback", None)
    if isinstance(history, PlaybackHistory):
        history.clear_attempts()


def reset_box(box) -> None:
    """Reset playback history on a box if initialized."""
    history = getattr(box, "webos_playback", None)
    if isinstance(history, PlaybackHistory):
        history.reset()
