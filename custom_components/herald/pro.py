"""Herald Pro license verification, independent storage, and household sync.

When a user unlocks Herald Pro on one TV via QR phone checkout (herald.tbrkr.co),
Home Assistant verifies the offline signed ECDSA P-256 token locally, persists it
in a dedicated household store (independent of the optional Herald settings entry),
and distributes it to every paired TV over the existing pinned LAN connection.
"""

from __future__ import annotations

import base64
import json
import logging
import re
import time

import aiohttp
from cryptography.exceptions import InvalidSignature
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec
from homeassistant.helpers.aiohttp_client import async_get_clientsession
from homeassistant.helpers.storage import Store

from . import allowances
from .client import ApiError
from .const import DOMAIN, SPEAKERS
from .editor_fields import DETAILS, EFFECTS, MOTIFS, PRO_BUTTONS, TYPOGRAPHY

_LOGGER = logging.getLogger(__name__)

PRO_BASE_URL = "https://herald.tbrkr.co"


def box_has_pro(box) -> bool:
    """Return True when the box's latest status reports an active Herald Pro license."""
    data = getattr(box, "data", None)
    return isinstance(data, dict) and data.get("pro") is True


def pro_required_message(box, feature: str) -> str:
    """Canonical Herald Pro refusal message, omitting the web URL on Google Play builds."""
    data = getattr(box, "data", None)
    if isinstance(data, dict) and data.get("edition") == "play":
        return f"Herald Pro required for {feature}"
    return f"Herald Pro required for {feature} ({PRO_BASE_URL})"
PUBLIC_KEY_B64 = (
    "MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAEDAgu/EAef/gm11YMyorYBAPWqeLzyWVpQp+"
    "Na7n813mppKSiOgVOlgsOgriOieqKdTgvSIZe5DK1sYwVzsxzWA=="
)
_PUBLIC_KEY_DER = base64.b64decode(PUBLIC_KEY_B64)
_B64URL_RE = re.compile(r"^[A-Za-z0-9_-]+$")
_MAX_TOKEN_LENGTH = 1024
# 2027-01-01T00:00:00Z, as in LicenseToken.java. Licenses issued earlier cover the phone app too. Never move this.
_COMPANION_CUTOFF = 1798761600

FREE_LOOKS = frozenset(
    {
        "classic",
        "glass",
        "minimal",
        "banner",
        "alert",
        "pill",
        "paper-note",
        "night-shift",
        "on-air",
        "viewport",
    }
)
DETAIL_LOOKS = frozenset({
    "pit-lane", "pink-press", "lunar-tide", "mint-grid",
    "northern-lights", "marquee", "prism", "after-rain", "golden-hour",
    "ridgeline", "soundcheck", "atlas", "orbit", "weave", "aurora-glass",
    "tidal-glass", "fluted-glass", "glass-orchid", "liquid-pearl", "levitate",
})
FIRST_SET_LOOKS = frozenset({
    "fanfare", "porcelain", "index", "canopy", "whisper",
    "stereo", "odeon", "koi", "departures", "aperture",
    "bonbon", "extra-life", "cutout", "louver", "form-club",
})
SECOND_SET_LOOKS = frozenset({
    "thread", "sidecar", "proof", "lowlight", "bookmark",
    "selvedge", "mist", "terrazzo", "reserve", "cove",
    "sprint", "cobalt", "halftone", "fringe", "satsuma",
})
ILLUSTRATED_LOOKS = frozenset({
    "monument", "matcha", "signal-box", "postcard", "deep-sea", "lilac-press",
    "speedway", "rosewater", "nocturne", "ink-wash",
})
MOTIF_LOOKS = FIRST_SET_LOOKS | SECOND_SET_LOOKS | ILLUSTRATED_LOOKS
PRO_BUILTIN_LOOKS = frozenset(
    {
        "terminal",
        "daylight",
        "spotlight",
        "turntable",
        "ember",
        "editorial",
        "chyron",
        "ambient-glow",
        "blueprint",
        "swiss",
        "terracotta",
        "subtitle",
        "vfd",
        "quick-controls",
        *DETAIL_LOOKS,
        *MOTIF_LOOKS,
    }
)
PRO_STYLE_DEFAULTS = {
    **{key: spec[0] for key, spec in DETAILS.items()},
    **{key: spec[0] for key, spec in EFFECTS.items()},
    **{key: spec[0] for key, spec in MOTIFS.items()},
    **{key: spec[0] for key, spec in TYPOGRAPHY.items()},
    "blur": "none",
    "surface": "flat",
    "gradient_stops": "auto",
    "frame_accent": "none",
    "edge_glow": "none",
}
PRO_STYLE_KEYS = frozenset(PRO_STYLE_DEFAULTS)


def _decode_b64url_unpadded(segment: str) -> bytes | None:
    if not segment or (len(segment) & 3) == 1 or not _B64URL_RE.match(segment):
        return None
    pad = "=" * ((4 - (len(segment) % 4)) % 4)
    try:
        return base64.urlsafe_b64decode(segment + pad)
    except Exception:
        return None


def verify_license_token(
    raw_token: str | None,
    *,
    public_key_der: bytes | None = None,
    now: int | None = None,
) -> dict | None:
    """Verify an offline ECDSA P-256 HRLD1 license token locally. Returns claims or None."""
    if not isinstance(raw_token, str):
        return None
    token = raw_token.strip()
    if not token or len(token) > _MAX_TOKEN_LENGTH:
        return None
    parts = token.split(".")
    if len(parts) != 3 or parts[0] != "HRLD1":
        return None
    payload_bytes = _decode_b64url_unpadded(parts[1])
    sig_bytes = _decode_b64url_unpadded(parts[2])
    if not payload_bytes or not sig_bytes or len(sig_bytes) < 8 or len(sig_bytes) > 128:
        return None
    try:
        pub = serialization.load_der_public_key(public_key_der or _PUBLIC_KEY_DER)
        if not isinstance(pub, ec.EllipticCurvePublicKey):
            return None
        pub.verify(sig_bytes, f"HRLD1.{parts[1]}".encode("utf-8"), ec.ECDSA(hashes.SHA256()))
    except (InvalidSignature, ValueError, TypeError):
        return None
    try:
        claims = json.loads(payload_bytes.decode("utf-8"))
    except (UnicodeDecodeError, json.JSONDecodeError):
        return None
    if not isinstance(claims, dict):
        return None
    if claims.get("v") != 1 or claims.get("tier") != "pro":
        return None
    cid = claims.get("id")
    if not isinstance(cid, str) or not cid.strip() or len(cid) > 80:
        return None
    iat = claims.get("iat")
    if not isinstance(iat, (int, float)) or isinstance(iat, bool) or int(iat) <= 0:
        return None
    exp = claims.get("exp")
    now_sec = int(time.time()) if now is None else int(now)
    if exp is not None:
        if not isinstance(exp, (int, float)) or isinstance(exp, bool):
            return None
        if now_sec >= int(exp):
            return None
    companion = claims.get("companion")
    if companion is not None and not isinstance(companion, bool):
        return None
    return {
        "v": 1,
        "tier": "pro",
        "id": cid.strip(),
        "iat": int(iat),
        **({"exp": int(exp)} if exp is not None else {}),
        "companion_pro": companion is True or int(iat) < _COMPANION_CUTOFF,
        "token": token,
    }


def _token_should_replace(current: dict | None, new: dict) -> bool:
    """Return True when new verified claims may replace the stored ones. Entitlements.java has the same rule.

    A permanent license never gives way to a subscription or loses Companion Pro, and a renewed subscription
    never gives way to an older one.
    """
    if current is None:
        return True
    if "exp" not in current:
        return "exp" not in new and (new["companion_pro"] or not current["companion_pro"])
    return (
        "exp" not in new
        or new["exp"] >= current["exp"]
        or (new["companion_pro"] and not current["companion_pro"])
    )


def _box_needs_license(box, claims: dict) -> bool:
    """Return True when a household license would unlock, renew or upgrade this TV."""
    data = box.data if isinstance(box.data, dict) else {}
    if data.get("pro") is not True:
        return True
    claims_companion = bool(
        claims["companion_pro"] if "companion_pro" in claims else claims.get("companion")
    )
    expires = data.get("pro_expires_at")
    if isinstance(expires, (int, float)) and not isinstance(expires, bool):
        if "exp" not in claims:
            return True
        new_exp = claims["exp"]
        if new_exp > expires:
            return True
        return (
            claims_companion
            and not bool(data.get("companion_pro"))
            and isinstance(new_exp, int)
            and not isinstance(new_exp, bool)
            and new_exp >= int(expires)
        )
    # TVs before 0.9 don't report companion_pro, so only an explicit False counts.
    return data.get("companion_pro") is False and "exp" not in claims and claims_companion


def _number(value) -> bool:
    return isinstance(value, (int, float)) and not isinstance(value, bool)


def _strictly_better(new: dict, current: dict) -> bool:
    """Return True when new claims beat current ones outright: permanent over expiring, a later expiry, or
    Companion Pro added. Equal licenses are not better, so nothing moves back and forth between TVs.
    """
    if not _token_should_replace(current, new):
        return False
    if "exp" not in new:
        return "exp" in current or (new["companion_pro"] and not current["companion_pro"])
    if "exp" in current and new["exp"] > current["exp"]:
        return True
    return new["companion_pro"] and not current["companion_pro"]


async def _async_ask_license(box) -> dict | None:
    """GET /v1/license, or None when the TV can't answer."""
    try:
        reply = await box.request("GET", "license")
    except ApiError:
        return None
    return reply if isinstance(reply, dict) else None


def _license_from_reply(reply: dict) -> dict | None:
    """The signed license in a GET /v1/license reply, as {"companion_pro": bool | None, "exp"?: int}.

    A TV before 0.9 reports issued_at but no companion_pro. A license issued before the cutoff covers the phone
    app. For a later one only the signed token can tell, so companion_pro is None: see _async_reported_license.
    """
    if reply.get("pro") is not True or reply.get("source", "license") != "license":
        return None
    if isinstance(reply.get("companion_pro"), bool):
        companion = reply["companion_pro"]
    else:
        issued = reply.get("issued_at")
        companion = True if _number(issued) and 0 < int(issued) < _COMPANION_CUTOFF else None
    reported = {"companion_pro": companion}
    if _number(reply.get("expires_at")):
        reported["exp"] = int(reply["expires_at"])
    return reported


async def _async_reported_license(box) -> dict | None:
    """The license a TV with Pro reports, as {"companion_pro": bool | None, "exp"?: int}, or None when unknown.

    A 0.9 TV's status has both fields. A TV before 0.9 has neither in /v1/status, but GET /v1/license has
    expires_at and issued_at. companion_pro is None when that TV's license was issued on or after the cutoff:
    its signed token may still carry companion, and only GET /v1/license/export shows it.
    """
    data = box.data if isinstance(box.data, dict) else {}
    if data.get("pro") is not True:
        return None
    if "companion_pro" in data:
        reported = {"companion_pro": data["companion_pro"] is True}
        if _number(data.get("pro_expires_at")):
            reported["exp"] = int(data["pro_expires_at"])
        return reported
    if data.get("pro_source") != "license":
        return None
    reply = await _async_ask_license(box)
    return _license_from_reply(reply) if reply is not None else None


def _at_best(reported: dict) -> dict:
    """The best license a report allows: an unknown Companion Pro claim counts as present."""
    return {**reported, "companion_pro": True} if reported.get("companion_pro") is None else reported


_UNKNOWN = object()


async def _async_box_needs_license(box, claims: dict, reported=_UNKNOWN) -> bool | None:
    """_box_needs_license, asking a TV before 0.9 for its license first.

    A 0.9 TV keeps a better license itself (Entitlements.replaces). A TV before 0.9 takes any license it is
    offered, and its cached status can be stale, so it is asked even when that status says Free. It gets a license
    when it has none, and a renewal or a permanent license when it has an expiring one. A permanent license there
    is never replaced. Returns None, which counts as no, when the TV can't say which license it has.
    """
    if not isinstance(box.data, dict) or "companion_pro" in box.data:
        return _box_needs_license(box, claims)
    if reported is _UNKNOWN:
        reply = await _async_ask_license(box)
        if reply is None:
            return None
        if reply.get("pro") is not True:
            return reply.get("deactivated") is not True
        reported = _license_from_reply(reply)
    if reported is None or "exp" not in reported:
        return False
    return "exp" not in claims or claims["exp"] > reported["exp"]


def _copy_license_fields(data: dict, reported: dict) -> None:
    """Keep a TV's cached status in step with the license it just reported."""
    if isinstance(reported.get("companion_pro"), bool):
        data["companion_pro"] = reported["companion_pro"]
    if reported.get("expires_at") is not None:
        data["pro_expires_at"] = reported["expires_at"]
    else:
        data.pop("pro_expires_at", None)


def is_pro_style_override(key: str, value: object) -> bool:
    """Return True when (key, value) is a paid style override."""
    if key == "button_style" and value in PRO_BUTTONS:
        return True
    if key == "layout" and value == "edge_glow":
        return True
    if key in PRO_STYLE_DEFAULTS:
        return value is not None and value != PRO_STYLE_DEFAULTS[key]
    return False


def settings_entry(hass):
    """Return the optional global Herald settings config entry, if present."""
    for entry in hass.config_entries.async_entries(DOMAIN):
        if entry.unique_id == SPEAKERS:
            return entry
    return None


def _license_store(hass) -> Store:
    data = hass.data.setdefault(DOMAIN, {})
    store = data.get("pro_store")
    if store is None:
        store = Store(hass, 1, "herald.pro_license")
        data["pro_store"] = store
    return store


def cached_stored_token(hass) -> str | None:
    """Best-effort synchronous read of the verified household token (for diagnostics/UI)."""
    data = hass.data.get(DOMAIN) or {}
    cached = data.get("pro_token")
    if isinstance(cached, str) and verify_license_token(cached) is not None:
        return cached
    entry = settings_entry(hass)
    if entry is not None:
        raw = (entry.options or {}).get("pro_license_token")
        if isinstance(raw, str) and verify_license_token(raw) is not None:
            return raw.strip()
    return None


async def async_stored_token(hass) -> str | None:
    """Load and locally verify the persisted household HRLD1 token."""
    data = hass.data.setdefault(DOMAIN, {})
    if data.get("pro_token_loaded"):
        cached = data.get("pro_token")
        if isinstance(cached, str) and verify_license_token(cached) is not None:
            return cached
        data["pro_token"] = None
        return None
    store = _license_store(hass)
    raw = None
    opted_out: set[str] = set()
    household_opt_out = False
    try:
        doc = await store.async_load()
        if isinstance(doc, dict):
            raw = doc.get("token")
            if isinstance(doc.get("opted_out"), list):
                opted_out = {d for d in doc["opted_out"] if isinstance(d, str) and d}
            household_opt_out = bool(doc.get("household_opt_out"))
    except Exception:
        data["pro_store_load_failed"] = True
        data["pro_token_loaded"] = False
        _LOGGER.warning("Failed to load Herald Pro household store; deferring reconciliation", exc_info=True)
        return None
    data["pro_store_load_failed"] = False
    data["pro_opted_out"] = opted_out
    data["pro_household_opt_out"] = household_opt_out
    if isinstance(raw, str) and verify_license_token(raw) is not None:
        token = raw.strip()
        data["pro_token"] = token
        data["pro_token_loaded"] = True
        return token
    # Migrate/adopt a valid token stored on the optional Herald settings entry (unless explicitly cleared).
    entry = settings_entry(hass)
    if entry is not None and not household_opt_out:
        opt_raw = (entry.options or {}).get("pro_license_token")
        if isinstance(opt_raw, str) and verify_license_token(opt_raw) is not None:
            token = opt_raw.strip()
            data["pro_token"] = token
            data["pro_token_loaded"] = True
            try:
                payload = {"token": token}
                if opted_out:
                    payload["opted_out"] = sorted(opted_out)
                await store.async_save(payload)
            except Exception:
                _LOGGER.debug("Failed to migrate Herald Pro token into dedicated store", exc_info=True)
            return token
    data["pro_token"] = None
    data["pro_token_loaded"] = True
    return None


async def _save_store_state(hass, *, raise_on_error: bool = False) -> None:
    data = hass.data.setdefault(DOMAIN, {})
    store = _license_store(hass)
    token = data.get("pro_token")
    opted_out = sorted(data.get("pro_opted_out") or ())
    household_opt_out = bool(data.get("pro_household_opt_out"))
    try:
        if token or opted_out or household_opt_out:
            payload: dict = {}
            if token:
                payload["token"] = token
            if opted_out:
                payload["opted_out"] = opted_out
            if household_opt_out:
                payload["household_opt_out"] = True
            await store.async_save(payload)
        else:
            await store.async_remove()
    except Exception:
        _LOGGER.warning("Failed to persist Herald Pro household store", exc_info=True)
        if raise_on_error:
            raise


async def async_set_device_opt_out(hass, device_id: str | None, opted_out: bool) -> None:
    """Remember when a user explicitly deactivates Herald Pro on a specific TV."""
    if not device_id:
        return
    await async_stored_token(hass)
    data = hass.data.setdefault(DOMAIN, {})
    if data.get("pro_store_load_failed"):
        return
    devs = data.setdefault("pro_opted_out", set())
    changed = (device_id not in devs) if opted_out else (device_id in devs)
    if not changed:
        return
    if opted_out:
        devs.add(device_id)
    else:
        devs.discard(device_id)
    await _save_store_state(hass)


async def async_forget_device_opt_outs(hass, device_ids) -> None:
    """Prune stale per-device opt-out entries when a TV config entry is removed."""
    ids = {d for d in device_ids if isinstance(d, str) and d}
    if not ids:
        return
    await async_stored_token(hass)
    data = hass.data.setdefault(DOMAIN, {})
    if data.get("pro_store_load_failed"):
        return
    devs = data.setdefault("pro_opted_out", set())
    before = len(devs)
    devs.difference_update(ids)
    if len(devs) != before:
        await _save_store_state(hass)


def _is_device_opted_out(hass, device_id: str | None) -> bool:
    if not device_id:
        return False
    devs = (hass.data.get(DOMAIN) or {}).get("pro_opted_out") or set()
    return device_id in devs


async def async_save_stored_token(
    hass,
    token: str | None,
    *,
    clear_opt_outs: bool = False,
    user_cleared: bool = False,
    raise_on_error: bool = False,
    automatic: bool = False,
) -> bool:
    """Persist (or clear) the verified household token independently of Herald settings.

    A better license that is already stored stays, see _token_should_replace. Clear it first to force a change.
    An automatic save (a license found on a TV) never undoes "Remove stored household license": only an
    explicit activation in Home Assistant does. A TV deactivated on purpose stays opted out until it is activated
    on that TV, unless clear_opt_outs is set.
    """
    data = hass.data.setdefault(DOMAIN, {})
    if token is not None:
        cleaned = token.strip()
        claims = verify_license_token(cleaned)
        if claims is None:
            return False
        current = await async_stored_token(hass)
        if automatic and current is None and data.get("pro_household_opt_out"):
            return False
        token = cleaned if _token_should_replace(verify_license_token(current), claims) else current
    prev_token = data.get("pro_token")
    prev_opt_outs = set(data.get("pro_opted_out") or ())
    prev_household_opt_out = bool(data.get("pro_household_opt_out"))
    changed = prev_token != token
    data["pro_token"] = token
    data["pro_token_loaded"] = True
    data["pro_store_load_failed"] = False
    if token is not None:
        if prev_household_opt_out:
            changed = True
        data["pro_household_opt_out"] = False
    elif user_cleared:
        if not prev_household_opt_out:
            changed = True
        data["pro_household_opt_out"] = True
    if clear_opt_outs or token is None:
        if data.get("pro_opted_out"):
            changed = True
        data["pro_opted_out"] = set()
    try:
        await _save_store_state(hass, raise_on_error=raise_on_error)
    except Exception:
        data["pro_token"] = prev_token
        data["pro_opted_out"] = prev_opt_outs
        data["pro_household_opt_out"] = prev_household_opt_out
        raise
    # Keep optional Herald settings entry mirrored when present.
    entry = settings_entry(hass)
    if entry is not None:
        opts = dict(entry.options or {})
        if token and opts.get("pro_license_token") != token:
            opts["pro_license_token"] = token
            hass.config_entries.async_update_entry(entry, options=opts)
            changed = True
        elif not token and "pro_license_token" in opts:
            opts.pop("pro_license_token", None)
            hass.config_entries.async_update_entry(entry, options=opts)
            changed = True
    return changed


async def async_exchange_key(hass, key_or_token: str) -> str:
    """Return a locally verified offline signed HRLD1 token from a signed token or Polar key."""
    cleaned = key_or_token.strip()
    if not cleaned:
        raise ValueError("invalid_license")
    if cleaned.startswith("HRLD1."):
        if verify_license_token(cleaned) is None:
            raise ValueError("invalid_license")
        return cleaned
    session = async_get_clientsession(hass)
    try:
        async with session.post(
            f"{PRO_BASE_URL}/v1/exchange",
            json={"key": cleaned},
            timeout=aiohttp.ClientTimeout(total=10),
            allow_redirects=False,
        ) as resp:
            if resp.status in (400, 401, 403, 404, 422):
                raise ValueError("invalid_license")
            if resp.status < 200 or resp.status >= 300:
                raise ValueError("cannot_connect")
            try:
                body = await resp.json(content_type=None)
            except ValueError:
                # A captive portal or proxy can return HTML or invalid bytes with a 200.
                raise ValueError("cannot_connect") from None
    except (aiohttp.ClientError, TimeoutError):
        raise ValueError("cannot_connect") from None
    token = body.get("token") if isinstance(body, dict) else None
    if not isinstance(token, str) or verify_license_token(token) is None:
        raise ValueError("invalid_license")
    return token.strip()


async def async_push_license(box, token: str) -> str:
    """Push an offline signed token to one paired TV. Returns 'ok', 'invalid', 'unsupported', or 'unreachable'."""
    if verify_license_token(token) is None:
        return "invalid"
    if not isinstance(box.data, dict) or "pro" not in box.data:
        return "unsupported"
    try:
        reply = await box.request("POST", "license", {"token": token})
    except ApiError as exc:
        _LOGGER.debug("Failed to push Herald Pro license to %s: %s", box.entry.title, exc.error)
        if exc.status == 400:
            return "invalid"
        if exc.status in (404, 405):
            return "unsupported"
        return "unreachable"
    if isinstance(box.data, dict) and isinstance(reply, dict):
        data = dict(box.data)
        allowances.changed_access(data, bool(reply.get("pro", True)))
        if isinstance(reply.get("source"), str):
            data["pro_source"] = reply["source"]
        data["pro_deactivated"] = False
        _copy_license_fields(data, reply)
        box.data = data
        box.async_update_listeners()
    if getattr(box, "quick_controls", None):
        await box.quick_controls.async_reload()
    return "ok"


async def async_sync_license_to_all_boxes(hass, token: str, *, skip_device_id: str | None = None) -> int:
    """Push a verified household token to every paired TV it would unlock, renew or upgrade."""
    claims = verify_license_token(token)
    if claims is None:
        return 0
    boxes = hass.data.get(DOMAIN, {}).get("boxes") or {}
    pushed = 0
    for dev_id, box in list(boxes.items()):
        if skip_device_id and dev_id == skip_device_id:
            continue
        if not isinstance(box.data, dict) or "pro" not in box.data:
            continue
        if _is_device_opted_out(hass, dev_id) or box.data.get("pro_deactivated") is True:
            continue
        if not await _async_box_needs_license(box, claims):
            continue
        # "Remove stored household license" or per-TV opt-out can arrive while the destination GET was awaited.
        if await async_household_token(hass) != token.strip():
            return pushed
        if _is_device_opted_out(hass, dev_id) or box.data.get("pro_deactivated") is True:
            continue
        if await async_push_license(box, token) == "ok":
            pushed += 1
    return pushed


async def async_household_token(hass) -> str | None:
    """The household license as it is now. "Remove stored household license" can happen during any TV request."""
    token = await async_stored_token(hass)
    if token is None or (hass.data.get(DOMAIN) or {}).get("pro_household_opt_out"):
        return None
    return token


async def async_reconcile_box(hass, box) -> bool:
    """Reconcile Herald Pro entitlement between one TV and the household store.

    Returns True when a license push hit a transient transport failure and should be retried.
    """
    if not isinstance(box.data, dict) or "pro" not in box.data:
        return False
    saved = await async_stored_token(hass)
    data = hass.data.setdefault(DOMAIN, {})
    if data.get("pro_store_load_failed"):
        return True
    if box.data.get("pro") is False:
        if box.data.get("pro_deactivated") is True:
            await async_set_device_opt_out(hass, box.device_id, True)
            return False
        if saved and not _is_device_opted_out(hass, box.device_id):
            # A TV before 0.9 that says Free here may have a permanent license by now. Ask it first.
            needs = await _async_box_needs_license(box, verify_license_token(saved))
            if not needs:
                return needs is None
            if await async_household_token(hass) != saved:
                return False
            if _is_device_opted_out(hass, box.device_id) or box.data.get("pro_deactivated") is True:
                return False
            res = await async_push_license(box, saved)
            return res == "unreachable"
        return False
    if box.data.get("pro") is True:
        await async_set_device_opt_out(hass, box.device_id, False)
        if box.data.get("pro_source") == "license" and not saved:
            if data.get("pro_household_opt_out"):
                return False
            try:
                exported = await box.request("GET", "license/export")
            except ApiError:
                return True
            tok = exported.get("token") if isinstance(exported, dict) else None
            if isinstance(tok, str) and verify_license_token(tok) is not None:
                # A save after "Remove stored household license" during the export is refused, and nothing is sent.
                if await async_save_stored_token(hass, tok, clear_opt_outs=False, automatic=True):
                    saved = await async_household_token(hass)
                    if saved is not None:
                        await async_sync_license_to_all_boxes(
                            hass, saved, skip_device_id=box.device_id if saved == tok.strip() else None
                        )
        elif saved:
            saved_claims = verify_license_token(saved)
            reported = await _async_reported_license(box)
            # A TV before 0.9 doesn't report a Companion Pro claim on a license from 2027 on. Its token can still
            # carry one, so the token decides.
            if reported is not None and _strictly_better(_at_best(reported), saved_claims):
                # This TV may have a better license than Home Assistant, e.g. bought on the TV. Keep it for the household.
                try:
                    exported = await box.request("GET", "license/export")
                except ApiError:
                    return True
                tok = exported.get("token") if isinstance(exported, dict) else None
                claims = verify_license_token(tok) if isinstance(tok, str) else None
                if claims is not None and _strictly_better(claims, saved_claims):
                    if await async_household_token(hass) is None:
                        return False
                    await async_save_stored_token(hass, tok, clear_opt_outs=False, automatic=True)
                    # Removing the household license while the export was in flight stops here.
                    saved = await async_household_token(hass)
                    if saved is None:
                        return False
                    await async_sync_license_to_all_boxes(hass, saved, skip_device_id=box.device_id)
                    return False
            if await async_household_token(hass) != saved:
                return False
            # A TV that still has Pro can be on an older subscription or a license without Companion Pro.
            res = "ok"
            if await _async_box_needs_license(box, saved_claims, reported):
                if await async_household_token(hass) != saved:
                    return False
                res = await async_push_license(box, saved)
            if await async_household_token(hass) != saved:
                return res == "unreachable"
            await async_sync_license_to_all_boxes(hass, saved, skip_device_id=box.device_id)
            return res == "unreachable"
    return False


async def async_sync_box_on_start(hass, box) -> None:
    """Backward-compatible alias for initial setup reconciliation."""
    await async_reconcile_box(hass, box)


async def async_on_license_changed(hass, box, event: dict) -> None:
    """Handle a live license.changed event from a TV (e.g. after QR phone activation)."""
    pro_active = bool(event.get("pro"))
    source = event.get("source")
    if isinstance(box.data, dict):
        data = dict(box.data)
        allowances.changed_access(data, pro_active)
        if isinstance(source, str):
            data["pro_source"] = source
        if "deactivated" in event:
            data["pro_deactivated"] = bool(event.get("deactivated"))
        elif pro_active:
            data["pro_deactivated"] = False
        _copy_license_fields(data, event)
        box.data = data
        box.async_update_listeners()
    if pro_active:
        await async_stored_token(hass)
        data_store = hass.data.setdefault(DOMAIN, {})
        if not data_store.get("pro_store_load_failed"):
            await async_set_device_opt_out(hass, box.device_id, False)
            # After "Remove stored household license", a TV's own license stays on that TV.
            adopt = bool(data_store.get("pro_token")) or not data_store.get("pro_household_opt_out")
            if source == "license" and adopt:
                try:
                    exported = await box.request("GET", "license/export")
                except ApiError:
                    exported = None
                tok = exported.get("token") if isinstance(exported, dict) else None
                # "Remove stored household license" during the export wins: nothing is saved or sent.
                removed = data_store.get("pro_household_opt_out") and not data_store.get("pro_token")
                if not removed and isinstance(tok, str) and verify_license_token(tok) is not None:
                    await async_save_stored_token(hass, tok, clear_opt_outs=False, automatic=True)
                    # When the household already has a better license, this TV needs that one too.
                    saved = await async_household_token(hass)
                    if saved is not None:
                        await async_sync_license_to_all_boxes(
                            hass, saved, skip_device_id=box.device_id if saved == tok.strip() else None
                        )
    elif source == "free":
        await async_set_device_opt_out(hass, box.device_id, True)
    if getattr(box, "quick_controls", None):
        await box.quick_controls.async_reload()
