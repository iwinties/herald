#!/usr/bin/env python3
"""Send Tautulli (Plex) notifications with poster art to a Herald TV receiver.

Zero external dependencies (Python 3.9+ standard library only). Supports:
  1. Native paired HTTPS (`POST /v1/cards`, default port 7979) with strict
     SHA-256 certificate pinning (`--cert-sha256` / `HERALD_CERT_SHA256`).
  2. Optional TvOverlay compatibility listener (`--compat`, plain HTTP
     `POST /notify`, default port 5001).

See examples/tautulli/README.md for Tautulli Script agent configuration.
"""

from __future__ import annotations

import argparse
import base64
import hashlib
import hmac
import http.client
import json
import os
import re
import ssl
import sys
import urllib.error
import urllib.parse
import urllib.request

CARD_ID_RE = re.compile(r"^[A-Za-z0-9_-][A-Za-z0-9_.-]{0,63}$")
CATEGORY_RE = re.compile(r"^[a-z0-9_]{1,32}$")
CERT_SHA256_RE = re.compile(r"^[0-9a-fA-F]{64}$")
HOST_RE = re.compile(r"^[A-Za-z0-9:.%\[\]_-]+$")
PRIORITIES = ("low", "normal", "high", "critical")
PLACEMENTS = (
    "top_left",
    "top",
    "top_right",
    "left",
    "center",
    "right",
    "bottom_left",
    "bottom",
    "bottom_right",
    "fullscreen",
)
# Herald's POST /v1/cards inline image.data decoded byte limit.
MAX_INLINE_IMAGE_BYTES = 1_048_576


class _NoRedirectHandler(urllib.request.HTTPRedirectHandler):
    """Refuse HTTP redirects so Tautulli API keys never leak off-host."""

    def redirect_request(self, req, fp, code, msg, headers, newurl):
        raise urllib.error.HTTPError(
            req.full_url, code, "Refusing redirect during poster fetch", headers, fp
        )


class _PinnedHTTPSConnection(http.client.HTTPSConnection):
    """HTTPS connection that verifies the peer DER cert SHA-256 before writing."""

    def __init__(self, host: str, port: int, cert_sha256: str, timeout: float = 10.0):
        ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT)
        ctx.check_hostname = False
        ctx.verify_mode = ssl.CERT_NONE
        ctx.minimum_version = ssl.TLSVersion.TLSv1_2
        super().__init__(host, port=port, timeout=timeout, context=ctx)
        self._expected_pin = cert_sha256.lower()

    def connect(self) -> None:
        super().connect()
        peer_der = self.sock.getpeercert(binary_form=True)
        if not peer_der:
            self.close()
            raise ssl.SSLError("Herald TV presented no TLS certificate")
        actual = hashlib.sha256(peer_der).hexdigest()
        if not hmac.compare_digest(actual, self._expected_pin):
            self.close()
            raise ssl.SSLError(
                f"Herald TV certificate pin mismatch (got {actual[:16]}...)"
            )


def sanitize_card_id(raw: str) -> str:
    """Coerce an arbitrary string into a valid Herald card ID."""
    cleaned = re.sub(r"[^A-Za-z0-9_.-]+", "_", (raw or "").strip())
    cleaned = cleaned.lstrip(".")
    if not cleaned:
        return "tautulli"
    if not re.match(r"^[A-Za-z0-9_-]", cleaned):
        cleaned = "t_" + cleaned
    cleaned = cleaned[:64]
    return cleaned if CARD_ID_RE.fullmatch(cleaned) else "tautulli"


def is_http_url(value: str) -> bool:
    if not value:
        return False
    parsed = urllib.parse.urlsplit(value.strip())
    return parsed.scheme.lower() in ("http", "https") and bool(parsed.netloc)


def fetch_tautulli_thumb(
    thumb_path: str,
    tautulli_url: str,
    tautulli_apikey: str,
    width: int = 300,
    timeout: float = 5.0,
) -> bytes | None:
    """Fetch a Plex poster locally via Tautulli's pms_image_proxy.

    Returns raw image bytes (capped at MAX_INLINE_IMAGE_BYTES) or None on failure.
    Never exposes the Tautulli API key to the TV or stderr.
    """
    thumb = (thumb_path or "").strip()
    base = (tautulli_url or "").strip().rstrip("/")
    apikey = (tautulli_apikey or "").strip()
    if not thumb or not base or not apikey or not is_http_url(base):
        return None
    if not thumb.startswith("/"):
        thumb = "/" + thumb
    query = urllib.parse.urlencode(
        {
            "apikey": apikey,
            "cmd": "pms_image_proxy",
            "img": thumb,
            "width": str(max(64, min(width, 1000))),
            "fallback": "poster",
        }
    )
    url = f"{base}/api/v2?{query}"
    opener = urllib.request.build_opener(_NoRedirectHandler())
    req = urllib.request.Request(url, headers={"Accept": "image/*"})
    try:
        with opener.open(req, timeout=timeout) as resp:
            if getattr(resp, "status", 200) != 200:
                return None
            ctype = (resp.headers.get("Content-Type") or "").split(";", 1)[0].strip().lower()
            if ctype and not ctype.startswith("image/"):
                return None
            data = resp.read(MAX_INLINE_IMAGE_BYTES + 1)
            if not data or len(data) > MAX_INLINE_IMAGE_BYTES:
                return None
            return data
    except (urllib.error.URLError, OSError, TimeoutError):
        return None


def resolve_image(
    poster_url: str,
    thumb_path: str,
    tautulli_url: str,
    tautulli_apikey: str,
    thumb_width: int,
    timeout: float,
) -> tuple[str | None, str | None]:
    """Resolve poster art as either a URL or base64-encoded image bytes.

    Returns (url, base64_data) with at most one non-None entry.
    """
    poster = (poster_url or "").strip()
    if is_http_url(poster):
        return (poster, None)
    if thumb_path:
        raw = fetch_tautulli_thumb(
            thumb_path=thumb_path,
            tautulli_url=tautulli_url,
            tautulli_apikey=tautulli_apikey,
            width=thumb_width,
            timeout=timeout,
        )
        if raw is not None:
            return (None, base64.b64encode(raw).decode("ascii"))
        print("herald_notify: could not fetch Tautulli poster thumb; sending text card", file=sys.stderr)
    return (None, None)


def build_native_payload(
    *,
    card_id: str,
    title: str,
    message: str,
    category: str,
    priority: str,
    duration: int,
    icon: str | None,
    look: str | None,
    placement: str | None,
    sound: str | None,
    wake: bool,
    image_url: str | None,
    image_data: str | None,
) -> dict:
    payload: dict = {
        "id": sanitize_card_id(card_id),
        "category": category,
        "priority": priority,
    }
    if title:
        payload["title"] = title
    if message:
        payload["message"] = message
    if icon:
        payload["icon"] = icon
    if look:
        payload["look"] = look
    if wake:
        payload["wake"] = True
    if image_url:
        payload["image"] = {"url": image_url}
    elif image_data:
        payload["image"] = {"data": image_data}

    style: dict = {"duration": duration}
    if placement:
        style["placement"] = placement
    if sound:
        style["sound"] = sound
    payload["style"] = style
    return payload


def build_compat_payload(
    *,
    card_id: str,
    title: str,
    message: str,
    duration: int,
    icon: str | None,
    image_url: str | None,
    image_data: str | None,
) -> dict:
    payload: dict = {
        "id": sanitize_card_id(card_id),
        "appTitle": "Tautulli",
        "duration": duration,
    }
    if title:
        payload["title"] = title
    if message:
        payload["message"] = message
    if image_url:
        payload["image"] = image_url
    elif image_data:
        payload["image"] = image_data
    if icon and icon.startswith("mdi:"):
        payload["smallIcon"] = icon
    return payload


def send_native_card(
    *,
    host: str,
    port: int,
    token: str,
    cert_sha256: str,
    payload: dict,
    timeout: float = 10.0,
) -> tuple[int, str]:
    body = json.dumps(payload, ensure_ascii=False).encode("utf-8")
    conn = _PinnedHTTPSConnection(host, port=port, cert_sha256=cert_sha256, timeout=timeout)
    try:
        conn.request(
            "POST",
            "/v1/cards",
            body=body,
            headers={
                "Authorization": f"Bearer {token}",
                "Content-Type": "application/json; charset=utf-8",
                "Content-Length": str(len(body)),
            },
        )
        resp = conn.getresponse()
        reply = resp.read(65536).decode("utf-8", errors="replace")
        return resp.status, reply
    finally:
        conn.close()


def send_compat_card(
    *,
    host: str,
    port: int,
    payload: dict,
    timeout: float = 10.0,
) -> tuple[int, str]:
    body = json.dumps(payload, ensure_ascii=False).encode("utf-8")
    conn = http.client.HTTPConnection(host, port=port, timeout=timeout)
    try:
        conn.request(
            "POST",
            "/notify",
            body=body,
            headers={
                "Content-Type": "application/json; charset=utf-8",
                "Content-Length": str(len(body)),
            },
        )
        resp = conn.getresponse()
        reply = resp.read(65536).decode("utf-8", errors="replace")
        return resp.status, reply
    finally:
        conn.close()


def parse_args(argv: list[str] | None = None) -> argparse.Namespace:
    parser = argparse.ArgumentParser(
        description="Send Tautulli (Plex) alerts and poster art to a Herald TV receiver."
    )
    parser.add_argument(
        "--host",
        default=os.environ.get("HERALD_HOST", ""),
        help="TV IP address or hostname (or env HERALD_HOST).",
    )
    parser.add_argument(
        "--port",
        type=int,
        default=None,
        help="TV port (default: 7979 for native HTTPS, 5001 with --compat).",
    )
    parser.add_argument(
        "--token",
        default=os.environ.get("HERALD_TOKEN", ""),
        help="Herald bearer token (prefer env HERALD_TOKEN).",
    )
    parser.add_argument(
        "--cert-sha256",
        default=os.environ.get("HERALD_CERT_SHA256", ""),
        help="TV certificate SHA-256 hex digest from GET /v1/info (or env HERALD_CERT_SHA256).",
    )
    parser.add_argument(
        "--compat",
        action="store_true",
        help="Use Herald's plain-HTTP TvOverlay listener (POST /notify on port 5001) instead of paired HTTPS.",
    )
    parser.add_argument("--id", dest="card_id", default="tautulli", help="Card ID (default: tautulli).")
    parser.add_argument("--title", default="", help="Card title (e.g. 'Added to Plex').")
    parser.add_argument("--message", default="", help="Card message body.")
    parser.add_argument(
        "--poster",
        default="",
        help="Direct http(s) poster URL (Tautulli {poster_url}).",
    )
    parser.add_argument(
        "--thumb",
        default="",
        help="Fallback Plex thumb path (Tautulli {poster_thumb}) fetched via TAUTULLI_URL and TAUTULLI_APIKEY.",
    )
    parser.add_argument(
        "--tautulli-url",
        default=os.environ.get("TAUTULLI_URL", ""),
        help="Tautulli base URL for --thumb proxy fetches (auto-set by Tautulli as TAUTULLI_URL).",
    )
    parser.add_argument(
        "--tautulli-apikey",
        default=os.environ.get("TAUTULLI_APIKEY", ""),
        help="Tautulli API key for --thumb proxy fetches (auto-set by Tautulli as TAUTULLI_APIKEY).",
    )
    parser.add_argument(
        "--thumb-width",
        type=int,
        default=300,
        help="Width in pixels when fetching --thumb via Tautulli pms_image_proxy (default: 300).",
    )
    parser.add_argument("--category", default="media", help="Herald category ID (default: media).")
    parser.add_argument("--priority", choices=PRIORITIES, default="normal", help="Card priority.")
    parser.add_argument("--duration", type=int, default=10, help="Card duration in seconds (0 or 3-3600).")
    parser.add_argument("--icon", default="media", help="Built-in icon name, mdi:<name>, or emoji:<text>.")
    parser.add_argument("--look", default="", help="Optional Herald Look ID.")
    parser.add_argument("--placement", choices=PLACEMENTS, default="", help="Optional card placement.")
    parser.add_argument("--sound", default="", help="Optional sound: none, chime, or clip:<key>.")
    parser.add_argument("--wake", action="store_true", help="Wake Android TV / Fire TV screen if off.")
    parser.add_argument("--timeout", type=float, default=10.0, help="HTTP timeout in seconds (default: 10).")
    parser.add_argument("--dry-run", action="store_true", help="Print JSON payload to stdout and exit.")
    return parser.parse_args(argv)


def main(argv: list[str] | None = None) -> int:
    args = parse_args(argv)

    title = args.title.strip()
    message = args.message.strip()
    if not title and not message:
        print("herald_notify: provide at least --title or --message", file=sys.stderr)
        return 2

    if not CATEGORY_RE.fullmatch(args.category):
        print("herald_notify: --category must match [a-z0-9_]{1,32}", file=sys.stderr)
        return 2

    if args.duration != 0 and not (3 <= args.duration <= 3600):
        print("herald_notify: --duration must be 0 (sticky) or 3-3600 seconds", file=sys.stderr)
        return 2

    image_url, image_data = resolve_image(
        poster_url=args.poster,
        thumb_path=args.thumb,
        tautulli_url=args.tautulli_url,
        tautulli_apikey=args.tautulli_apikey,
        thumb_width=args.thumb_width,
        timeout=min(args.timeout, 5.0),
    )

    if args.compat:
        payload = build_compat_payload(
            card_id=args.card_id,
            title=title,
            message=message,
            duration=args.duration,
            icon=args.icon.strip() or None,
            image_url=image_url,
            image_data=image_data,
        )
    else:
        payload = build_native_payload(
            card_id=args.card_id,
            title=title,
            message=message,
            category=args.category,
            priority=args.priority,
            duration=args.duration,
            icon=args.icon.strip() or None,
            look=args.look.strip() or None,
            placement=args.placement or None,
            sound=args.sound.strip() or None,
            wake=args.wake,
            image_url=image_url,
            image_data=image_data,
        )

    if args.dry_run:
        print(json.dumps(payload, ensure_ascii=False, indent=2))
        return 0

    host = args.host.strip()
    if not host or not HOST_RE.fullmatch(host):
        print("herald_notify: valid --host (or HERALD_HOST) is required", file=sys.stderr)
        return 2

    port = args.port if args.port is not None else (5001 if args.compat else 7979)
    if not (1 <= port <= 65535):
        print("herald_notify: --port must be 1-65535", file=sys.stderr)
        return 2

    try:
        if args.compat:
            status, reply = send_compat_card(
                host=host, port=port, payload=payload, timeout=args.timeout
            )
        else:
            token = args.token.strip()
            cert_sha256 = args.cert_sha256.strip()
            if not token:
                print(
                    "herald_notify: --token (or HERALD_TOKEN) is required for native HTTPS",
                    file=sys.stderr,
                )
                return 2
            if not CERT_SHA256_RE.fullmatch(cert_sha256):
                print(
                    "herald_notify: 64-hex --cert-sha256 (or HERALD_CERT_SHA256) is required for pinned TLS",
                    file=sys.stderr,
                )
                return 2
            status, reply = send_native_card(
                host=host,
                port=port,
                token=token,
                cert_sha256=cert_sha256,
                payload=payload,
                timeout=args.timeout,
            )
    except ssl.SSLError as exc:
        print(f"herald_notify: TLS error: {exc}", file=sys.stderr)
        return 1
    except OSError as exc:
        print(f"herald_notify: connection failed: {exc}", file=sys.stderr)
        return 1

    if 200 <= status < 300:
        return 0

    print(f"herald_notify: TV returned HTTP {status}: {reply[:240]}", file=sys.stderr)
    return 1


if __name__ == "__main__":
    sys.exit(main())
