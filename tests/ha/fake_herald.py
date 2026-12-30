"""Loopback Herald transport and the shared native Home Assistant test harness."""

import asyncio
import base64
import hashlib
import re
import secrets
import shutil
import ssl
import tempfile
import time
from contextlib import AsyncExitStack, asynccontextmanager, contextmanager
from copy import deepcopy
from datetime import UTC, datetime, timedelta
from pathlib import Path
from types import SimpleNamespace
from uuid import uuid4

import json
from aiohttp import web
from cryptography import x509
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec
from cryptography.x509.oid import NameOID


def make_test_pro_keypair():
    """Return (private_key, spki_der_bytes) for signing real ECDSA P-256 test HRLD1 tokens."""
    priv = ec.generate_private_key(ec.SECP256R1())
    pub_der = priv.public_key().public_bytes(
        serialization.Encoding.DER,
        serialization.PublicFormat.SubjectPublicKeyInfo,
    )
    return priv, pub_der


def sign_test_pro_token(priv, claim_id="ord_test_1", *, iat=1700000000, exp=None, companion=None):
    """Sign a real HRLD1 ECDSA P-256 DER license token matching LicenseToken.java and pro.py."""
    claim = {"v": 1, "tier": "pro", "id": claim_id, "iat": iat}
    if exp is not None:
        claim["exp"] = exp
    if companion is not None:
        claim["companion"] = companion
    payload_b64 = base64.urlsafe_b64encode(json.dumps(claim, separators=(",", ":")).encode("utf-8")).rstrip(b"=").decode("ascii")
    sig_der = priv.sign(f"HRLD1.{payload_b64}".encode("utf-8"), ec.ECDSA(hashes.SHA256()))
    sig_b64 = base64.urlsafe_b64encode(sig_der).rstrip(b"=").decode("ascii")
    return f"HRLD1.{payload_b64}.{sig_b64}"

ROOT = Path(__file__).resolve().parents[2]


# The fixture's general category uses the glass look.
GENERAL_STYLE = {
    "placement": "top_right",
    "size": "medium",
    "text_size": "medium",
    "accent": "#4FC3F7",
    "background": "#1C202A",
    "opacity": 60,
    "icon": "info",
    "duration": 10,
    "stacking": "queue",
    "sound": "none",
    "sound_volume": 60,
    "video_sound": "off",
    "show_here": True,
    "over_playback": "show",
    "night": "normal",
    "focus": "auto",
    "animation": "slide",
    "layout": "card",
    "corner": "large",
    "border": "thin",
    "border_color": "#5A6272",
    "shadow": "soft",
    "glow": "none",
    "accent_style": "badge",
    "title_color": "#FFFFFF",
    "text_color": "#FFFFFF",
    "title_weight": "bold",
    "label": "none",
}


def tls_identity():
    key = ec.generate_private_key(ec.SECP256R1())
    name = x509.Name([x509.NameAttribute(NameOID.COMMON_NAME, "Herald fixture")])
    now = datetime.now(UTC)
    cert = (
        x509.CertificateBuilder()
        .subject_name(name)
        .issuer_name(name)
        .public_key(key.public_key())
        .serial_number(x509.random_serial_number())
        .not_valid_before(now - timedelta(days=1))
        .not_valid_after(now + timedelta(days=1))
        .sign(key, hashes.SHA256())
    )
    context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    with tempfile.TemporaryDirectory() as directory:
        path = Path(directory) / "fixture.pem"
        path.write_bytes(
            cert.public_bytes(serialization.Encoding.PEM)
            + key.private_bytes(
                serialization.Encoding.PEM,
                serialization.PrivateFormat.PKCS8,
                serialization.NoEncryption(),
            )
        )
        context.load_cert_chain(path)
    spki = key.public_key().public_bytes(
        serialization.Encoding.DER, serialization.PublicFormat.SubjectPublicKeyInfo
    )
    return (
        context,
        cert.fingerprint(hashes.SHA256()).hex(),
        base64.b64encode(hashlib.sha256(spki).digest()).decode("ascii"),
    )


def tile_media_error(chip):
    """The field a TV refuses in a chip's picture or graph, or None."""
    if chip.get("picture") is not None:
        picture = chip["picture"]
        if (not isinstance(picture, dict) or set(picture) - {"key", "fit", "shape"}
                or not re.fullmatch(r"[a-zA-Z0-9_-][a-zA-Z0-9_.-]{0,63}", str(picture.get("key") or ""))
                or picture.get("fit", "icon") not in ("icon", "background")
                or picture.get("shape", "circle") not in ("circle", "rounded", "square")):
            return "picture"
    if chip.get("graph") is not None:
        graph = chip["graph"]
        points = graph.get("points") if isinstance(graph, dict) and set(graph) == {"points"} else None
        if (not isinstance(points, list) or not 2 <= len(points) <= 48
                or any(p is not None and (type(p) is not int or not 0 <= p <= 1000) for p in points)
                or sum(p is not None for p in points) < 2):
            return "graph"
    return None


class FakeHerald:
    def __init__(self, name, *, plain=False, identity=None):
        self.name = name
        self.identity = identity.identity if identity else str(uuid4())
        self.plain = plain
        self.tls = identity.tls if identity else None
        self.request_count = 0
        self.token = "SENTINEL-TOKEN"
        self.code = str(secrets.randbelow(1000000)).zfill(6)
        self.stream = secrets.token_hex(8)
        self.events = []
        self.wake = asyncio.Event()
        self.calls = []
        self.public_auth_seen = False
        self.next = {}
        self.broken = {}  # (method, path): (status, body), answered every time until removed
        self.drop_after_read = set()
        self.drops = set()
        self.delays = {}
        self.cards = {}
        self.remote_key_labels = {}
        self.motion = {}
        self.chips = {}
        self.images = {}
        self.clips = {}
        self.jobs = {}
        self.announce_supported = True
        self.webrtc_offers = {}
        self.webrtc_attempts = {}
        self.webrtc_muted = {}
        self.webrtc_live = {}
        self.webrtc_list_stream = None
        self.webrtc_posts = []
        self.stream_live = {}
        self.stream_frames = []
        self.stream_list_stream = None
        self.diagnostics_payload = None
        self.diagnostics_attempts = []
        self.tours = dict(revision=0, items=[], active="", state="idle")
        self.panels = dict(revision=0, publisher="none", generation=0, active="", items=[], pending=False, outcome="idle")
        self.viewing = dict(revision=0, publisher="none", selection="normal", mode="normal",
                            context_epoch=uuid4().hex, last_seq=0, context_active=False)
        self.diagnostics_last_probe = None
        self.diagnostics_probe_mode = "ok"
        self.diagnostics_oversized = False
        self._diagnostic_seq = 0
        self.license_token = None
        self.remote_keys = []
        self.remote_keys_revision = 0
        self.remote_pairing = not plain
        self.bootstrap_secret = None
        self.invites = {}
        self.tv_apps = [
            {"package": "com.example.stream", "label": "Stream", "leanback": True},
            {"package": "com.example.music", "label": "Music", "leanback": True},
        ]
        self.tv_artwork = None
        self.media_confirmed = True
        self.version = "0.2.0" if plain else "0.3.0"
        self.password = "SENTINEL-MQTT"
        self.settings = {
            "schema": 2,
            "looks": [],
            "revision": 1,
            "device": {"name": name, "port": 7979},
            "display": {
                "night_start": "22:00",
                "night_end": "07:00",
                "max_visible": 3,
                "chip_look": "glass",
                "clock_enabled": False,
                "clock_visibility": "always",
                "chip_visibility": "always",
                "hud_close_visibility": "always",
                "hud_on_card": "pause",
                "hud_idle_timeout": 0,
                "chip_layout": "row",
                "chip_layouts": {},
                "chip_docks": {},
                "tint_opacity": 0,
                "dnd": False,
                "video_decoder": "auto",
            },
            "audio": {
                "speaker_at_night": "urgent",
                "volume_tv": 70,
                "volume_speaker": 50,
                "chime": True,
            },
            "mqtt": {"password_set": True},
            "categories": [
                {
                    "id": "general",
                    "name": "General",
                    "builtin": True,
                    "style": {},
                    "look": "glass",
                    "announce": False,
                }
            ],
        }
        self.flags = {
            "chip_actions_v1": True,
            "style_v2": True,
            "style_v3": True,
            "style_v4": True,
            "floating_icons_v1": True,
            "button_receipts_v1": True,
            "shared_replies_v1": True,
            "typography_v1": True,
            "surface_detail_v1": True,
            "look_motifs_v1": True,
            "gradient_stops_v1": True,
            "style_v5": True,
            "focus_hold_v1": True,
            "monitor_select_v1": True,
            "monitor_motion_v1": True,
            "max_card_buttons": 6,
            "free_card_buttons": 4,
            "monitor_buttons_v1": True,
            "camera_crop_v1": True,
            "media_target_v1": True,
            "media_headers_v1": True,
            "animated_gif_v1": True,
            "focus_ring_v1": True,
            "card_width_v1": True,
            "button_border_v1": True,
            "live_text_v1": True,
            "chip_alt_v1": True,
            "chip_lit_v1": True,
            "chip_picture_v1": True,
            "chip_graph_v1": True,
            "chip_grid_rows_v1": True,
            "tv_state_v1": True,
            "tv_control_v1": True,
            "remote_pairing_v1": not plain,
            "stream_push_v1": not plain,
            "diagnostics_v1": not plain,
            "tv": {
                "usage_stats_supported": True,
                "usage_stats_allowed": True,
                "notification_listener_supported": True,
                "notification_listener_connected": True,
                "app_launch_supported": True,
                "volume_fixed": False,
                "navigation_supported": True,
                "app": None,
                "media": None,
            },
            "pro": True,
            "pro_source": "license",
            "companion_pro": True,
            "edition": "remote_shortcut",
            "screen_on": True,
            "sound_playing": False,
            "overlay_allowed": True,
            "hud_open": False,
            "last_card": {},
        }
        self.pairing = False
        self.authenticated = True

    async def close(self):
        await self.runner.cleanup()

    async def rotate_certificate(self):
        await self.close()
        self.tls = None
        await self.start(self.port)

    async def start(self, port=0):
        if not self.plain and self.tls is None:
            self.tls = await asyncio.to_thread(tls_identity)
        context, self.cert_sha256, self.pin_sha256 = self.tls or (None, None, None)
        app = web.Application(client_max_size=4194305)
        app.router.add_route("*", "/v1/{tail:.*}", self.handle)
        self.runner = web.AppRunner(app, access_log=None, shutdown_timeout=0.1)
        await self.runner.setup()
        site = web.TCPSite(self.runner, "127.0.0.1", port, ssl_context=context)
        await site.start()
        self.port = self.runner.addresses[0][1]
        return self

    def emit(self, event_type, **fields):
        if event_type == "card.ended" and fields.get("reason") != "replaced":
            cid = fields.get("id")
            if isinstance(cid, str) and cid in self.cards:
                self.cards[cid] = {**self.cards[cid], "state": "ended", "reason": fields.get("reason")}
        if event_type == "card.media" and fields.get("kind") == "video" and self.flags.get("diagnostics_v1") is True:
            if "diagnostic_seq" not in fields:
                self._diagnostic_seq += 1
                fields["diagnostic_seq"] = self._diagnostic_seq
            elif fields["diagnostic_seq"] is None:
                fields.pop("diagnostic_seq")
            elif type(fields["diagnostic_seq"]) is int and fields["diagnostic_seq"] > self._diagnostic_seq:
                self._diagnostic_seq = fields["diagnostic_seq"]
        self.events.append(
            {
                "seq": len(self.events) + 1,
                "time": int(time.time() * 1000),
                "type": event_type,
                **fields,
            }
        )
        self.wake.set()
        self.wake = asyncio.Event()

    def screen(self, on):
        """The TV's screen goes on or off. Remembers when, for the ADB power report."""
        self.flags["screen_on"] = on
        self.screen_at = time.monotonic()
        self.emit("screen", on=on)

    def restart(self):
        self.stream = secrets.token_hex(8)
        self.events.clear()
        self.diagnostics_attempts.clear()
        self.diagnostics_last_probe = None
        self._diagnostic_seq = 0
        self.wake.set()
        self.wake = asyncio.Event()

    def policy(self, baseline="current", license="free", platform="android_tv"):
        """Opt a fixture into the exact authenticated Release 1 wire contract."""
        cases = json.loads((Path(__file__).parents[1] / "fixtures/paid_r1.json").read_text())["cases"]
        expected = next(c["expect"] for c in cases if (c["platform"], c["baseline"], c["license"]) ==
                        (platform, baseline, license))
        return dict(allowances_v1=expected["allowances_v1"], max_card_buttons=6,
                    free_card_buttons=4 if baseline == "existing" else 2,
                    pro=license in ("pro", "complete"), companion_pro=license == "complete",
                    pro_source="license" if license in ("pro", "complete") else "free")

    def license_report(self):
        """The fields a 0.9 TV adds to its license replies and events."""
        report = {"companion_pro": bool(self.flags["companion_pro"])} if "companion_pro" in self.flags else {}
        if "pro_expires_at" in self.flags:
            report["expires_at"] = self.flags["pro_expires_at"]
        return report

    def license_claims(self):
        """What GET /v1/license adds for an installed license, on 0.8 and 0.9 alike."""
        if not self.license_token or self.flags.get("pro") is False:
            return {}
        payload = self.license_token.split(".")[1]
        claims = json.loads(base64.urlsafe_b64decode(payload + "=" * (-len(payload) % 4)))
        out = {"id": claims["id"], "issued_at": claims["iat"]}
        if "exp" in claims:
            out["expires_at"] = claims["exp"]
        return out

    def install_license(self, token):
        """Activate a license and announce it. Like a TV before 0.9, this takes any license it is offered."""
        payload = token.split(".")[1]
        claims = json.loads(base64.urlsafe_b64decode(payload + "=" * (-len(payload) % 4)))
        self.license_token = token
        self.flags.update(pro=True, pro_source="license")
        self.flags.pop("pro_expires_at", None)
        if "companion_pro" in self.flags:
            self.flags["companion_pro"] = claims.get("companion") is True or claims["iat"] < 1798761600
            if "exp" in claims:
                self.flags["pro_expires_at"] = claims["exp"]
        self.emit("license.changed", pro=True, source="license", **self.license_report())

    def seen(self, method, path):
        return [body for m, p, body in self.calls if m == method and p == path]

    async def handle(self, req):
        self.request_count += 1
        path = req.match_info["tail"]
        method = req.method

        def ok(**data):
            return web.json_response({"ok": True, **data})

        def fail(status, reason):
            return web.json_response({"ok": False, "error": reason}, status=status)

        group, sep, key = path.partition("/")
        limit = {
            ("POST", "cards"): 1572864,
            ("POST", "announce"): 3145728,
            ("POST", "streams"): 524288,
            ("PUT", "clips"): 4194304,
            ("PUT", "images"): 2097152,
        }.get((method, group), 65536)
        if (req.content_length or 0) > limit:
            return fail(413, "body too large")
        public = (method, path) in {
            ("GET", "info"),
            ("POST", "pair/start"),
            ("POST", "pair/finish"),
            ("POST", "pair/redeem"),
        }
        if public and "Authorization" in req.headers:
            self.public_auth_seen = True
        if not public:
            bearer, _, token = req.headers.get("Authorization", "").partition(" ")
            if (
                not self.authenticated
                or bearer.lower() != "bearer"
                or token != self.token
            ):
                return fail(401, "unauthorized")
        allowed = {
            "info": {"GET"},
            "pair/start": {"POST"},
            "pair/finish": {"POST"},
            "pair/redeem": {"POST"},
            "clients": {"GET"},
            "clients/invite": {"POST"},
            "clients/invites": {"GET", "DELETE"},
            "clients/self": {"DELETE"},
            "status": {"GET"},
            "events": {"GET"},
            "buttons/confirm": {"POST"},
            "buttons/reply": {"POST"},
            "monitors/focus": {"POST"},
            "monitors": {"POST"},
            "tours": {"GET"} if self.flags.get("tours_v1") else None,
            "tours/run": {"POST"} if self.flags.get("tours_v1") else None,
            "panels": {"GET", "PUT", "DELETE"} if self.flags.get("panels_v1") else None,
            "panels/active": {"PUT"} if self.flags.get("panels_v1") else None,
            "panels/select": {"DELETE"} if self.flags.get("panels_v1") else None,
            "viewing": {"GET", "PUT"} if self.flags.get("viewing_v1") else None,
            "viewing/publisher": {"PUT"} if self.flags.get("viewing_v1") else None,
            "viewing/context": {"POST", "DELETE"} if self.flags.get("viewing_v1") else None,
            "hud": {"PUT"},
            "cards": {"GET", "POST"},
            "cards/clear": {"GET", "POST", "DELETE"},
            "chips": {"GET", "PUT"},
            "settings": {"GET", "PUT"},
            "categories": {"GET"},
            "looks": {"GET"},
            "announce": {"POST"},
            "stop": {"POST"},
            "webrtc": {"GET"},
            "streams": {"GET"},
            "license": {"GET", "POST", "DELETE"},
            "license/export": {"GET"},
            "remote_keys": {"GET", "PUT"},
            "remote_keys/learn": {"POST"},
            "remote_keys/pause": {"PUT"},
            "remote_keys/labels": {"GET", "PUT"},
            "tv/apps": {"GET"},
            "tv/artwork": {"GET"},
            "tv/launch": {"POST"},
            "tv/media": {"POST"},
            "diagnostics": {"GET"} if self.flags.get("diagnostics_v1") else None,
            "diagnostics/probe": {"POST"} if self.flags.get("diagnostics_v1") else None,
        }.get(path)
        if allowed is None and sep and key and "/" not in key:
            allowed = {
                "images": {"GET", "PUT"},
                "clips": {"GET", "PUT"},
                "cards": {"GET", "DELETE"},
                "categories": {"DELETE", "PUT"},
                "looks": {"DELETE", "PUT"},
                "chips": {"DELETE", "PUT"},
                "webrtc": {"GET", "POST"},
            }.get(group)
        if allowed is None and group == "monitors" and re.fullmatch(r"[A-Za-z0-9_-][A-Za-z0-9_.-]{0,63}/focus", key):
            allowed = {"POST"}
        if allowed is None and group == "monitors" and re.fullmatch(r"[A-Za-z0-9_-][A-Za-z0-9_.-]{0,63}/select", key):
            allowed = {"POST"} if self.flags.get("monitor_select_v1") else None
        if allowed is None and group == "monitors" and re.fullmatch(r"[A-Za-z0-9_-][A-Za-z0-9_.-]{0,63}/motion", key):
            allowed = {"POST"} if self.flags.get("monitor_motion_v1") else None
        if allowed is None and re.fullmatch(r"clients/invites/[0-9a-f]{8}", path):
            allowed = {"DELETE"}
        if allowed is None and group == "streams" and re.fullmatch(r"[A-Za-z0-9_-]{22,64}/frame", key):
            allowed = {"POST"}
        if not allowed:
            return fail(404, "unknown path")
        if method not in allowed:
            return fail(405, "method not allowed")
        if group in {"images", "clips"} and not re.fullmatch(
            r"[a-zA-Z0-9_-][a-zA-Z0-9_.-]{0,159}"
            if group == "clips"
            else r"[a-zA-Z0-9_-][a-zA-Z0-9_.-]{0,63}",
            key,
        ):
            return fail(400, "bad key")
        raw = await req.read()
        try:
            body = (
                await req.json()
                if raw and req.content_type == "application/json"
                else raw
            )
        except ValueError:
            return fail(400, "bad json")
        self.calls.append(
            (method, path, None if path.startswith("pair/") else deepcopy(body))
        )

        if (method, path) in self.drop_after_read:
            self.drop_after_read.remove((method, path))
            req.transport.close()
            return web.Response()
        if delay := self.delays.get((method, path)):
            await asyncio.sleep(delay)
        if preset := self.next.pop((method, path), None) or self.broken.get((method, path)):
            return web.json_response(preset[1], status=preset[0])
        from custom_components.herald.quick_controls import BUILTIN_LOOKS as builtins

        if isinstance(body, dict) and method in ("POST", "PUT"):
            # The receiver never resolves display names for these requests.
            chips = [body] if path.startswith("chips/") else body.get("chips") if path in ("chips", "panels/active") else []
            for chip in chips or []:
                if field := tile_media_error(chip):
                    return fail(400, f"bad chip {field}")
                if any(chip.get(f) is not None and self.flags.get(f"chip_{f}_v1") is not True for f in ("picture", "graph")):
                    return fail(400, "bad json")
                if (chip.get("picture") or chip.get("graph")) and not self.flags.get("pro"):
                    return fail(402, "Herald Pro required for tile pictures and graphs")
            ref = None
            if path in ("cards", "monitors") or path.startswith("chips/"):
                ref = body.get("look")
            elif path == "settings":
                ref = (body.get("display") or {}).get("chip_look")
            if ref and ref not in builtins and not any(row.get("id") == ref for row in self.settings["looks"]):
                return fail(400, "bad look")
        if path == "info" and method == "GET":
            info_ed = {"edition": self.flags["edition"]} if "edition" in self.flags else {}
            return ok(
                app="herald",
                api=1 if self.plain else 2,
                version=self.version,
                id=self.identity,
                name=self.name,
                model="Fixture",
                pairing=True,
                **info_ed,
                **(
                    {}
                    if self.plain
                    else {
                        "tls": True,
                        "cert_sha256": self.cert_sha256,
                        "pin_sha256": self.pin_sha256,
                        **({"remote_pairing_v1": True} if self.remote_pairing else {}),
                    }
                ),
            )
        if path == "pair/start" and method == "POST":
            self.pairing = True
            return ok(expires_in=120)
        if path == "pair/finish" and method == "POST":
            if not self.pairing:
                return fail(404, "no pairing")
            if body.get("code") != self.code:
                return fail(403, "wrong code")
            self.pairing = False
            self.authenticated = True
            return ok(id=self.identity, token=self.token)
        if path == "pair/redeem" and method == "POST":
            client_name = body.get("client") if isinstance(body, dict) else None
            secret = body.get("secret") if isinstance(body, dict) else None
            if not isinstance(client_name, str) or not client_name.strip() or len(client_name.strip()) > 64:
                return fail(400, "bad client")
            if not isinstance(secret, str) or not re.fullmatch(r"h[bi]_[A-Za-z0-9_-]{43}", secret):
                return fail(400, "bad secret")
            if secret.startswith("hb_"):
                if self.authenticated:
                    return fail(409, "already paired")
                if not self.bootstrap_secret:
                    return fail(404, "no pairing")
                if not secrets.compare_digest(secret, self.bootstrap_secret):
                    return fail(403, "wrong secret")
                self.bootstrap_secret = None
                self.authenticated = True
                return ok(id=self.identity, token=self.token, method="bootstrap")
            matched_id = None
            for inv_id, inv in list(self.invites.items()):
                if secrets.compare_digest(secret, inv["secret"]):
                    matched_id = inv_id
                    break
            if not self.invites:
                return fail(404, "no pairing")
            if matched_id is None:
                return fail(403, "wrong secret")
            inv = self.invites[matched_id]
            if inv.get("client") and inv["client"] != client_name.strip():
                return fail(403, "wrong secret")
            self.invites.pop(matched_id)
            self.authenticated = True
            resp = {"id": self.identity, "token": self.token, "method": "invite"}
            if inv["role"] != "admin":
                resp["role"] = inv["role"]
            return ok(**resp)
        if path == "clients/invite" and method == "POST":
            role = body.get("role") if isinstance(body, dict) else None
            if role not in ("sender", "household", "manager", "admin"):
                return fail(400, "bad role")
            ttl = body.get("ttl", 300)
            if type(ttl) is not int or not (30 <= ttl <= 600):
                return fail(400, "bad request")
            bound = body.get("client")
            if bound is not None and (not isinstance(bound, str) or not bound.strip() or len(bound.strip()) > 64):
                return fail(400, "bad client")
            if len(self.invites) >= 4:
                return fail(409, "too many invites")
            secret = "hi_" + base64.urlsafe_b64encode(secrets.token_bytes(32)).rstrip(b"=").decode("ascii")
            inv_id = secrets.token_hex(4)
            self.invites[inv_id] = {"secret": secret, "role": role, "client": bound.strip() if bound else None, "ttl": ttl}
            fp = " ".join(self.cert_sha256[i : i + 4].upper() for i in range(0, 16, 4))
            extra = {"client": bound.strip()} if bound else {}
            return ok(id=inv_id, invite=secret, role=role, expires_in=ttl, cert_sha256=self.cert_sha256, fingerprint=fp, **extra)
        if path == "clients/invites" and method == "GET":
            rows = [
                {"id": k, "role": v["role"], "expires_in": v["ttl"], **({"client": v["client"]} if v.get("client") else {})}
                for k, v in self.invites.items()
            ]
            return ok(invites=rows)
        if path == "clients/invites" and method == "DELETE":
            count = len(self.invites)
            self.invites.clear()
            return ok(revoked=count)
        if re.fullmatch(r"clients/invites/[0-9a-f]{8}", path) and method == "DELETE":
            inv_id = path.rsplit("/", 1)[1]
            if inv_id not in self.invites:
                return fail(404, "unknown invite")
            self.invites.pop(inv_id)
            return ok()
        if method == "GET" and path == "status":
            status_body = dict(
                id=self.identity,
                api=1 if self.plain else 2,
                name=self.name,
                version=self.version,
                stream=self.stream,
                event_seq=len(self.events),
                quiet_seconds=4,
                battery_exempt=True,
                tts_ready=True,
                outputs=["tv", "speaker"],
                audio_busy=False,
                last_audio="played",
                temp_files=0,
                cards_visible=len(self.cards),
                cards_queued=0,
                chips=len(self.chips),
                clips=len(self.clips),
                images=len(self.images),
                settings_revision=self.settings["revision"],
                mqtt="off",
                compat="off",
            )
            if self.flags.get("viewing_v1") is True:
                mode = self.viewing["mode"]
                selection = self.viewing["selection"]
                source = self.viewing.get("mode_source") or (
                    "guest"
                    if mode == "guest"
                    else "default"
                    if mode == "normal"
                    else "manual"
                )
                status_body.update(
                    viewing_mode=mode,
                    viewing_source=source,
                    viewing_selection=selection,
                )
            status_body.update(self.flags)
            return ok(**status_body)
        if path == "events":
            after = int(req.query["after"])
            if after == len(self.events) and int(req.query["wait"]):
                try:
                    await asyncio.wait_for(self.wake.wait(), int(req.query["wait"]))
                except TimeoutError:
                    pass
            return ok(
                stream=self.stream,
                seq=len(self.events),
                gap=after < len(self.events) - 256,
                reset=after > len(self.events),
                events=self.events[max(after, len(self.events) - 256) :],
            )
        if path == "license":
            if method == "GET":
                return ok(**{"pro": bool(self.flags.get("pro", True)), "source": self.flags.get("pro_source", "license"),
                             **self.license_claims(), **self.license_report()})
            if method == "DELETE":
                self.license_token = None
                self.flags["pro"] = False
                self.flags["pro_source"] = "free"
                self.flags.pop("pro_expires_at", None)
                if "companion_pro" in self.flags:
                    self.flags["companion_pro"] = False
                self.emit("license.changed", pro=False, source="free", **self.license_report())
                return ok(pro=False, source="free", **self.license_report())
            if method == "POST":
                tok = (body or {}).get("token")
                if not isinstance(tok, str) or not tok.startswith("HRLD1."):
                    return fail(400, "invalid license")
                self.install_license(tok)
                return ok(pro=True, source="license", **self.license_report())
        if path == "license/export" and method == "GET":
            return ok(token=self.license_token)
        if path == "remote_keys":
            if not self.flags.get("remote_keys_v1"):
                return fail(404, "not available")
            if method == "PUT":
                if not isinstance(body, dict) or body.get("revision") != self.remote_keys_revision:
                    return fail(409, "revision changed")
                self.remote_keys = deepcopy(body.get("keys") or [])
                self.remote_keys_revision += 1
                self.emit("remote_keys.changed", revision=self.remote_keys_revision)
            pro_required = len(self.remote_keys) > 1 or any(
                "event" in (k.get("press"), k.get("hold"), k.get("double"))
                or sum(a not in (None, "none") for a in (k.get("press"), k.get("hold"), k.get("double"))) > 1
                for k in self.remote_keys
            )
            return ok(
                revision=self.remote_keys_revision,
                keys=deepcopy(self.remote_keys),
                learning=False,
                pro_required=pro_required,
            )
        if path == "remote_keys/labels":
            if not (self.flags.get("remote_keys_v1") and self.flags.get("remote_key_labels_v1")):
                return fail(404, "not available")
            if method == "PUT":
                rows = body.get("labels") if isinstance(body, dict) and set(body) == {"labels"} else None
                if not isinstance(rows, dict) or len(rows) > 16 or not all(
                    re.fullmatch(r"[a-z0-9_]{1,32}", key) and isinstance(texts, dict) and texts
                    and set(texts) <= {"press", "hold", "double"}
                    and all(isinstance(t, str) and t.strip() and len(t) <= 60 and t.isprintable() for t in texts.values())
                    for key, texts in rows.items()
                ):
                    return fail(400, "bad remote key")
                self.remote_key_labels = deepcopy(rows)
            return ok(labels=deepcopy(self.remote_key_labels))
        if path == "remote_keys/pause" and method == "PUT":
            shortcut = self.flags.get("remote_shortcut", {})
            if not self.flags.get("remote_keys_v1") or "paused" not in shortcut:
                return fail(404, "not available")
            if not isinstance(body, dict) or set(body) != {"paused"} or type(body["paused"]) is not bool:
                return fail(400, "bad json")
            paused = body["paused"]
            shortcut.update(paused=paused, filtering=False, filter_reason="paused" if paused else "idle")
            return ok(paused=paused)
        if path == "remote_keys/learn" and method == "POST":
            if not self.flags.get("remote_keys_v1"):
                return fail(404, "not available")
            return fail(408, "no key")
        if path == "tv/apps" and method == "GET":
            return ok(apps=deepcopy(self.tv_apps))
        if path == "tv/artwork" and method == "GET":
            if not self.tv_artwork:
                return fail(404, "no artwork")
            return web.Response(body=self.tv_artwork, content_type="image/jpeg")
        if path == "tv/launch" and method == "POST":
            if self.flags.get("pro") is False:
                suffix = "" if self.flags.get("edition") == "play" else " (https://herald.tbrkr.co)"
                return fail(402, f"Herald Pro required for TV app launch{suffix}")
            pkg = body.get("package") or "com.example.stream"
            return ok(package=pkg, component=f"{pkg}/.MainActivity", uri=body.get("uri"))
        if path == "tv/media" and method == "POST":
            if self.flags.get("pro") is False:
                suffix = "" if self.flags.get("edition") == "play" else " (https://herald.tbrkr.co)"
                return fail(402, f"Herald Pro required for TV media control{suffix}")
            if body.get("command") == "wake":
                if self.flags.get("screen_wake_v1") is not True:
                    return fail(409, "wake not supported")
                self.screen(True)
            state = self.flags["tv"]
            if body.get("command") == "seek":
                if state.get("can_seek") is not True:
                    return fail(409, "seek not supported")
                if type(body.get("position_ms")) is not int or not 0 <= body["position_ms"] <= 86400000:
                    return fail(400, "bad command")
            if body.get("command") == "volume_set":
                if state.get("volume_set_supported") is not True:
                    return fail(409, "volume not supported")
                if type(body.get("level")) is not int or not 0 <= body["level"] <= 100:
                    return fail(400, "bad command")
                state["volume_level"] = body["level"]
            extra = {} if self.media_confirmed is None else {"confirmed": self.media_confirmed}
            if body.get("command") == "volume_set":
                extra["volume_level"] = body["level"]
            return ok(command=body.get("command"), method="transport", package=body.get("package"), **extra)
        if group == "tours":
            if self.flags.get("viewing_mode") == "guest":
                if method == "GET":
                    return ok(revision=self.tours["revision"], items=[], active="", state="idle", reason="privacy")
                return fail(409, "privacy")
            if method == "GET":
                return ok(**self.tours)
            tour, operation = body["id"], body["action"]
            if not self.flags.get("pro") and operation not in ("stop", "previous", "next"):
                return fail(402, "Herald Pro required for named camera tours")
            if operation == "start":
                if "monitor" not in body and not any(t["id"] == tour for t in self.tours["items"]):
                    return fail(404, "unknown tour")
                self.tours.update(active=tour, state="running")
            elif self.tours["active"] != tour:
                return fail(409, "tour inactive")
            elif operation == "stop":
                self.tours.update(active="", state="idle")
            elif operation in ("pause", "resume"):
                self.tours["state"] = "paused" if operation == "pause" else "running"
            if (method, path) in self.drops:
                self.drops.remove((method, path))
                req.transport.close()
            return ok(**self.tours)
        if group == "panels":
            p = self.panels
            if method == "GET":
                if self.flags.get("viewing_mode") == "guest":
                    return ok(**{**p, "items": [], "active": "", "pending": False})
                return ok(**p)
            if p["publisher"] == "other":
                return fail(403, "access denied")
            if body["revision"] != p["revision"]:
                return fail(409, "revision conflict")
            if method == "DELETE":
                p.pop("request_id", None)
                p.pop("requested", None)
                p.update(pending=False, outcome="unavailable")
                if path == "panels":
                    self.chips = {i: c for i, c in self.chips.items() if not i.startswith("qp_")}
                    p.update(revision=p["revision"] + 1, publisher="none", items=[], active="")
                return ok(**p)
            if not self.flags.get("pro"):
                return fail(402, "Herald Pro required for panels")
            if path == "panels":
                if (p["active"] and body["active"] != p["active"]
                        or body["active"] not in {i["id"] for i in body["items"]}):
                    return fail(409, "panel conflict")
                p.update(items=body["items"], active=body["active"], publisher="self", revision=p["revision"] + 1)
            else:
                generation = body["generation"]
                if (p["publisher"] != "self" or generation <= p["generation"]
                        or body.get("request_id") != p.get("request_id")
                        or p["pending"] and p.get("requested") != body["id"]
                        or body["id"] not in {i["id"] for i in p["items"]}):
                    return fail(409, "panel conflict")
                assert all(c["id"].startswith(f"qp_{generation}_") and c["source"] == "quick_controls"
                           and c["visibility"] == "on_demand" for c in body["chips"])
                self.chips = {i: c for i, c in self.chips.items()
                              if not (i.startswith(("qp_", "qc_")) and c.get("source") == "quick_controls")}
                self.chips.update({c["id"]: c for c in body["chips"]})
                p.pop("request_id", None)
                p.pop("requested", None)
                p.update(generation=generation, active=body["id"], revision=p["revision"] + 1,
                         pending=False, outcome="confirmed")
            if (method, path) in self.drops:
                self.drops.remove((method, path))
                req.transport.close()
            return ok(**p)
        if group == "viewing":
            state = self.viewing
            if method == "PUT":
                if body["revision"] != state["revision"]:
                    return fail(409, "revision conflict")
                if body.get("selection") != "normal" and not self.flags["pro"]:
                    return fail(402, "Herald Pro required for viewing profiles")
                if path == "viewing/publisher":
                    state.update(publisher=body["id"], context_epoch=uuid4().hex, last_seq=0, context_active=False)
                    state["revision"] += 1
                else:
                    sel = body["selection"]
                    prev_mode = state["mode"]
                    next_mode = "normal" if sel == "auto" else sel
                    state.pop("mode_source", None)
                    state.update(mode=next_mode, selection=sel)
                    state["revision"] += 1
                    if next_mode != prev_mode:
                        self.emit("viewing.changed", mode=next_mode, revision=state["revision"])
            elif path == "viewing/context":
                if state["publisher"] != "self":
                    return fail(403, "access denied")
                if body["epoch"] != state["context_epoch"]:
                    return fail(409, "stale context")
                if method == "DELETE":
                    state.update(context_epoch=uuid4().hex, last_seq=0, context_active=False)
                elif body["seq"] <= state["last_seq"]:
                    return fail(409, "stale context")
                else:
                    state.update(last_seq=body["seq"], context_active=True)
            return ok(**state)
        if path == "hud" and method == "PUT":
            self.flags["hud_open"] = bool(body["open"])
            self.emit("hud", open=self.flags["hud_open"])
            return ok(open=body["open"], monitor_state="none")
        if path == "webrtc":
            return ok(stream=self.webrtc_list_stream or self.stream, tokens=self.webrtc_live)
        if path == "streams":
            return ok(stream=self.stream_list_stream or self.stream, tokens=self.stream_live)
        if group == "streams" and key.endswith("/frame") and method == "POST":
            stream_tok = key[:-6]
            if stream_tok not in self.stream_live:
                return fail(404, "unknown token")
            active_attempt = self.stream_live[stream_tok]
            if active_attempt is None:
                return fail(409, "try later")
            raw_attempt = req.query.get("attempt")
            if raw_attempt is not None:
                if not re.fullmatch(r"[0-9]+", raw_attempt) or int(raw_attempt) <= 0:
                    return fail(400, "bad frame")
                if int(raw_attempt) != active_attempt:
                    return fail(409, "stale attempt")
            if not isinstance(raw, (bytes, bytearray)) or not (4 <= len(raw) <= 524288):
                return fail(400, "bad frame")
            if raw[0] != 0xFF or raw[1] != 0xD8 or b"\xff\xd9" not in raw[max(2, len(raw) - 64):]:
                return fail(400, "bad frame")
            self.stream_frames.append((stream_tok, active_attempt, bytes(raw)))
            return ok(attempt=active_attempt, size=len(raw))
        if group == "webrtc":
            if key not in self.webrtc_offers:
                return fail(404, "unknown token")
            attempt = self.webrtc_attempts.get(key, 1)
            if method == "GET":
                reply = {"sdp": self.webrtc_offers[key], "attempt": attempt}
                if key in self.webrtc_muted:
                    reply["muted"] = bool(self.webrtc_muted[key])
                return ok(**reply)
            if body.get("attempt") != attempt:
                return fail(409, "stale attempt")
            self.webrtc_posts.append((key, {k: v for k, v in body.items() if k != "attempt"}))
            return ok()
        if group == "monitors" and key.endswith("/motion") and method == "POST":
            if not self.flags.get("pro", True):
                return fail(402, "Herald Pro required for switching monitor feeds")
            mid = key.rpartition("/")[0]
            previous = self.motion.get(mid)
            if previous and (previous["owner"] != body["owner"] or "streams" in body):
                return fail(409, "monitor conflict")
            if body.get("close") is True:
                return ok(closed=self.motion.pop(mid, None) is not None)
            if "hold_seconds" in body and "index" not in body:
                return ok(renewed=previous is not None)
            if not previous and "streams" not in body:
                return fail(404, "unknown monitor")
            self.motion[mid] = {**(previous or {}), **body}
            return ok(id=mid, state="showing", stream_index=body["index"])
        if group == "monitors" and (key == "focus" or key.endswith("/focus")) and method == "POST":
            mid = key.rpartition("/")[0] or next(reversed(self.cards), "")
            if self.cards.get(mid, {}).get("state") != "showing":
                return fail(409, "monitor unavailable")
            return ok(id=mid, category="camera", state="showing")
        if group == "monitors" and key.endswith("/select") and method == "POST":
            if not self.flags.get("pro", True):
                return fail(402, "Herald Pro required for switching monitor feeds (https://herald.tbrkr.co)")
            mid = key.rpartition("/")[0]
            return ok(id=mid, category="camera", state="showing", reason=None, stream_index=body.get("index"))
        if path == "monitors" and method == "POST":
            state = "hidden" if body.get("visibility") == "hud" else "showing"
            mid = body.get("id")
            if isinstance(mid, str) and mid:
                self.cards[mid] = {
                    "id": mid,
                    "category": body.get("category", "camera"),
                    "state": state,
                    "reason": None,
                }
            if "max_card_buttons" in self.flags:
                return ok(state=state, event_seq=len(self.events))
            return ok(state=state)
        if path == "settings":
            if method == "PUT":
                patch = deepcopy(body)
                if "replace" in patch and type(patch["replace"]) is not bool:
                    return fail(400, "bad settings")
                replace_full = patch.pop("replace", False)
                pos_map_keys = (
                    "chip_layouts", "chip_docks", "chip_dock_titles",
                    "chip_dock_clocks", "chip_dock_colors", "chip_dock_opacities",
                    "chip_dock_transitions", "chip_grid_rows",
                )
                if replace_full and "display" not in patch:
                    disp = self.settings.setdefault("display", {})
                    for map_key in pos_map_keys:
                        disp[map_key] = {}
                for k, v in patch.items():
                    if k == "categories":
                        builtins = {
                            r["id"] for r in self.settings[k] if r.get("builtin")
                        }
                        self.settings[k] = [
                            dict(r, builtin=r["id"] in builtins) for r in v
                        ]
                    elif isinstance(v, dict):
                        if k == "mqtt" and "password" in v:
                            self.password = v.pop("password") or self.password
                        if k == "display":
                            for map_key in pos_map_keys:
                                if isinstance(v.get(map_key), dict):
                                    merged = {} if replace_full else dict(self.settings.setdefault(k, {}).get(map_key) or {})
                                    for pos, mode in v.pop(map_key).items():
                                        if mode is None:
                                            merged.pop(pos, None)
                                        else:
                                            merged[pos] = mode
                                    self.settings[k][map_key] = merged
                                elif replace_full:
                                    self.settings.setdefault(k, {})[map_key] = {}
                        if k == "audio":
                            for vol_key in ("volume_tv", "volume_speaker"):
                                if vol_key in v and (
                                    type(v[vol_key]) is not int
                                    or not 0 <= v[vol_key] <= 100
                                ):
                                    return fail(400, "bad settings")
                            if "chime" in v and type(v["chime"]) is not bool:
                                return fail(400, "bad settings")
                            if "speaker_at_night" in v and v["speaker_at_night"] not in (
                                "always",
                                "urgent",
                                "never",
                            ):
                                return fail(400, "bad settings")
                        self.settings.setdefault(k, {}).update(v)
                    else:
                        self.settings[k] = v
                self.settings["revision"] += 1
                self.emit("settings.changed", revision=self.settings["revision"])
            return ok(**self.settings)
        if group == "looks":
            rows = self.settings["looks"]
            if not sep:
                return ok(
                    looks=[
                        *[dict(id=k, name=k, style={}, builtin=True) for k in builtins],
                        *[dict(r, builtin=False) for r in rows],
                    ]
                )
            if key in builtins:
                return fail(409, "built-in look")
            old = next((r for r in rows if r["id"] == key), None)
            if old:
                rows.remove(old)
            if method == "DELETE":
                return ok() if old else fail(404, "unknown look")
            row = {"id": key, "name": body.get("name", key), "style": body["style"]}
            rows.append(row)
            return ok(look=dict(row, builtin=False))
        if path == "categories":
            return ok(
                categories=[
                    dict(r, effective={**GENERAL_STYLE, **r.get("style", {})})
                    for r in self.settings["categories"]
                ]
            )
        if path.startswith("categories/"):
            rows = self.settings["categories"]
            key = path.split("/")[1]
            rows[:] = [row for row in rows if row["id"] != key]
            if method == "DELETE":
                return ok()
            row = {
                "id": key,
                "name": key,
                "builtin": False,
                "look": "glass",
                "announce": False,
                "style": {},
                **body,
            }
            rows.append(row)
            return ok(category=row)
        if path == "clients":
            return ok(
                clients=[{"client": "Home Assistant", "created": 10, "last_used": 20}]
            )
        if path == "clients/self" and method == "DELETE":
            self.authenticated = False
            return ok()
        if path.startswith(("images/", "clips/")):
            kind, key = path.split("/")
            cache = getattr(self, kind)
            if method == "PUT":
                cache[key] = body
            if key not in cache:
                return fail(404, "not cached")
            return ok(size=len(cache[key]))
        if path == "cards/clear" and method == "POST":
            keys = [
                k
                for k, v in self.cards.items()
                if body.get("all") or v["category"] == body.get("category")
            ]
            for key in keys:
                self.cards.pop(key)
            return ok(cleared=len(keys))
        if path.startswith("cards/"):
            key = path.split("/")[1]
            if method == "DELETE":
                return ok(found=self.cards.pop(key, None) is not None)
            if key not in self.cards:
                return fail(404, "unknown card")
            return ok(**{"reason": None, "button": None, **self.cards[key]})
        if path == "buttons/reply" and method == "POST":
            if not self.flags.get("shared_replies_v1"):
                return fail(404, "unknown")
            return ok(applied=body["id"] in self.cards and self.flags.get("pro", False))
        if path == "buttons/confirm" and method == "POST":
            return ok(applied=True) if self.flags.get("button_receipts_v1") else fail(404, "unknown")
        if path == "cards":
            if method == "GET":
                return ok(cards=list(self.cards.values()))
            announce_present = "announce" in body
            speech = body.get("announce")
            if not announce_present:
                cats = {
                    r["id"]: r
                    for r in self.settings.get("categories", [])
                    if isinstance(r, dict) and isinstance(r.get("id"), str)
                }
                raw_cat = body.get("category")
                cat_id = raw_cat if isinstance(raw_cat, str) and raw_cat in cats else "general"
                cat_row = cats.get(cat_id) or cats.get("general") or {}
                if cat_row.get("announce") is True:
                    speech = True
            wants_speech = speech is True or isinstance(speech, dict)
            if wants_speech:
                if body.get("delivery", "now") != "now":
                    return fail(400, "bad delivery")
                speech_opts = {} if speech is True else speech
                if not any(k in speech_opts for k in ("text", "clip", "audio")):
                    title_txt = (
                        body.get("title", "").strip()
                        if isinstance(body.get("title"), str)
                        else ""
                    )
                    msg_txt = (
                        body.get("message", "").strip()
                        if isinstance(body.get("message"), str)
                        else ""
                    )
                    if not title_txt and not msg_txt:
                        return fail(400, "text is empty")
            else:
                speech_opts = None
            spoken = speech_opts is not None and self.announce_supported
            rid = speech_opts.get("request_id") if spoken else None
            key = body.get("id") or rid or uuid4().hex[:16]
            row = {
                "id": key,
                "category": body.get("category", "general"),
                "state": "showing",
                "priority": body.get("priority", "normal"),
                "remaining_s": 10,
            }
            self.cards[key] = row
            if body.get("wake") is True and self.flags.get("screen_on") is False:
                self.screen(True)
            self.emit("card.shown", id=key, category=row["category"], ms=1)
            reply = dict(id=key, category=row["category"], state="showing", reason=None)
            if body.get("buttons") and "max_card_buttons" in self.flags:
                reply["event_seq"] = len(self.events)
            if spoken:
                duplicate = rid is not None and rid in self.jobs
                job = (
                    self.jobs.setdefault(rid, str(uuid4()))
                    if rid is not None
                    else str(uuid4())
                )
                reply["announce"] = dict(ok=True, job=job)
                if duplicate:
                    reply["announce"].update(duplicate=True, outcome="played")
                if speech_opts.get("timing") != "now":
                    reply["state"] = "pending_voice"
            if (method, path) in self.drops:
                self.drops.remove((method, path))
                req.transport.close()
            return ok(**reply)
        if path == "chips":
            if method == "PUT":
                self.chips = {r["id"]: r for r in body["chips"]}
                return ok()
            return ok(chips=list(self.chips.values()))
        if path.startswith("chips/"):
            key = path.split("/")[1]
            if key.startswith("qp_") and (key not in self.chips or method == "DELETE"):
                return fail(409, "panel conflict")
            if method == "DELETE":
                return ok(found=self.chips.pop(key, None) is not None)
            self.chips[key] = {
                "id": key,
                "text": "",
                "icon": "none",
                "color": "#ffffff",
                "look": None,
                "position": None,
                "priority": "normal",
                **{k: v for k, v in body.items() if k != "expires"},
                "expires_at": int(time.time()) + body["expires"]
                if body.get("expires")
                else None,
            }
            return ok()
        if path == "announce":
            if (
                not isinstance(body, dict)
                or sum(k in body for k in ("clip", "text", "audio", "url")) != 1
            ):
                return fail(400, "bad source")
            rid = body.get("request_id", uuid4().hex)
            dup = rid in self.jobs
            if not dup and "clip" in body and body["clip"] not in self.clips:
                return fail(404, "not cached")
            job = self.jobs.setdefault(rid, uuid4().hex[:16])
            if (method, path) in self.drops:
                self.drops.remove((method, path))
                req.transport.close()
            return ok(
                job=job, **({"duplicate": True, "outcome": "played"} if dup else {})
            )
        if path == "stop":
            return ok()
        if path == "diagnostics" and method == "GET":
            if self.diagnostics_oversized:
                return web.json_response(
                    {
                        "ok": True,
                        "schema": "herald_diag_v1",
                        "uptime_s": 1,
                        "platform": {},
                        "media_attempts": [],
                        "last_probe": None,
                        "pad": "x" * 20000,
                    }
                )
            if self.diagnostics_payload is not None:
                return web.json_response(deepcopy(self.diagnostics_payload))
            return ok(
                schema="herald_diag_v1",
                uptime_s=42,
                platform={
                    "os": "android",
                    "os_version": "14",
                    "api_level": 34,
                    "arch": "arm64",
                    "edition": self.flags.get("edition", "remote_shortcut"),
                    "webview_available": True,
                    "webview_major": 120,
                    "codecs": {"probed": True, "h264": True, "h264_hw": True},
                    "surface_paths": ["TextureView", "WebView", "ImageView"],
                },
                media_attempts=deepcopy(self.diagnostics_attempts[-5:]),
                last_probe=deepcopy(self.diagnostics_last_probe),
            )
        if path == "diagnostics/probe" and method == "POST":
            if raw:
                if not isinstance(body, dict):
                    return fail(400, "bad json")
                if body:
                    return fail(400, "bad request")
            mode = self.diagnostics_probe_mode
            if mode == "busy":
                return fail(409, "busy")
            if mode == "oversized":
                return web.json_response(
                    {
                        "ok": True,
                        "schema": "herald_diag_v1",
                        "probe": {
                            "age_s": 0,
                            "ok": True,
                            "elapsed_ms": 5,
                            "checks": {},
                            "pad": "x" * 20000,
                        },
                    }
                )
            if isinstance(mode, dict):
                probe_obj = deepcopy(mode)
            elif mode == "failed":
                probe_obj = {
                    "age_s": 0,
                    "ok": False,
                    "elapsed_ms": 25,
                    "failure_reason": "decode",
                    "checks": {"decoder_h264": "failed", "webview": "ok", "error_code": -32},
                }
            elif mode == "skipped":
                probe_obj = {
                    "age_s": 0,
                    "ok": True,
                    "elapsed_ms": 0,
                    "checks": {"ui_connected": False, "webrtc_offer": "skipped"},
                }
            else:
                probe_obj = {
                    "age_s": 0,
                    "ok": True,
                    "elapsed_ms": 14,
                    "checks": {"decoder_h264": "hw", "webview": "ok"},
                }
            self.diagnostics_last_probe = deepcopy(probe_obj)
            return ok(schema="herald_diag_v1", probe=probe_obj)
        return fail(404, "unknown path")


async def add_without_setup(hass, entry):
    """Add another integration's entry without running its code, which needs a real TV.

    The entry stays enabled: Home Assistant 2026.12 counts entities of a disabled entry as disabled.
    """
    from unittest.mock import AsyncMock, patch

    with patch.object(hass.config_entries, "async_setup", AsyncMock(return_value=True)):
        await hass.config_entries.async_add(entry)


async def fixture_entry(hass, domain):
    from types import MappingProxyType

    from homeassistant.config_entries import ConfigEntry

    entry = ConfigEntry(
        domain=domain,
        version=1,
        minor_version=1,
        source="user",
        unique_id=domain,
        title=domain,
        data={},
        options={},
        subentries_data=(),
        discovery_keys=MappingProxyType({}),
    )
    await hass.config_entries.async_add(entry)
    assert entry.state.value == "loaded", (domain, entry.state)
    return entry


@asynccontextmanager
async def environment(root, *, cast=False, port=18123, config=None):
    from unittest.mock import patch

    from homeassistant import bootstrap, loader
    from homeassistant.core import HomeAssistant

    directory = root / "ha"
    media = root / "media"
    media.mkdir(exist_ok=True)
    target = directory / "custom_components"
    target.mkdir(parents=True, exist_ok=True)
    shutil.copytree(
        ROOT / "custom_components/herald", target / "herald", dirs_exist_ok=True
    )
    fixtures = ["herald_test_tts", "herald_test_camera"] + (["fake_cast"] if cast else [])
    for component in fixtures:
        shutil.copytree(
            Path(__file__).parent / "fixtures" / component,
            target / component,
            dirs_exist_ok=True,
        )
    hass = HomeAssistant(str(directory))
    hass.config.skip_pip = True
    loader.async_setup(hass)
    config = {
        **(config or {}),
        "homeassistant": {
            "time_zone": "UTC",
            "internal_url": f"http://127.0.0.1:{port}",
            "allowlist_external_dirs": [str(media)],
            "media_dirs": {"local": str(media)},
        },
        "http": {"server_host": "127.0.0.1", "server_port": port},
        "media_source": {},
        "herald": {},
    }
    try:
        # From 2026.12 Home Assistant's own marketplace looks online at every start. Without a network that
        # holds async_block_till_done for 15 s, as long as a kept press stays valid. Herald never uses it.
        with patch.object(bootstrap, "DEFAULT_INTEGRATIONS",
                          bootstrap.DEFAULT_INTEGRATIONS - {"marketplace"}):
            assert await bootstrap.async_from_config_dict(config, hass) is hass
        await hass.async_start()
        for component in fixtures:
            if not hass.config_entries.async_entries(component):
                await fixture_entry(hass, component)
        yield hass
    finally:
        await hass.async_stop()


async def step(hass, flow, inputs):
    return await hass.config_entries.flow.async_configure(flow["flow_id"], inputs)


async def begin(hass, host, port):
    flow = await hass.config_entries.flow.async_init(
        "herald", context={"source": "user"}
    )
    flow = await step(hass, flow, {"next_step_id": "box"})
    return await step(hass, flow, {"host": host, "port": port})


async def pair(hass, box):
    flow = await begin(hass, "127.0.0.1", box.port)
    assert flow.get("step_id") == "code", flow.get("errors")
    flow = await step(hass, flow, {"code": box.code})
    assert flow["type"] == "create_entry"
    entry = flow["result"]
    assert entry.state.value == "loaded", entry.state
    return entry


async def action(hass, service, **data):
    return await hass.services.async_call(
        "herald", service, data, blocking=True, return_response=True
    )


@contextmanager
def broken_storage(key, *, writes=False, reads=False):
    """The disk refuses one .storage file. Home Assistant's real Store sees it, and hides a failed write."""
    from unittest.mock import patch

    from homeassistant.exceptions import HomeAssistantError
    from homeassistant.helpers import storage
    from homeassistant.util.file import WriteError

    def on(fails, real, error):
        def call(path, *args, **kwargs):
            if fails and Path(path).name == key:
                raise error("the disk refused it")
            return real(path, *args, **kwargs)
        return call

    with (
        patch.object(storage, "write_utf8_file", on(writes, storage.write_utf8_file, WriteError)),
        patch.object(storage, "write_utf8_file_atomic", on(writes, storage.write_utf8_file_atomic, WriteError)),
        patch.object(storage.json_util, "load_json", on(reads, storage.json_util.load_json, HomeAssistantError)),
    ):
        yield


async def until(condition, timeout=60):
    """Wait for something that will happen; the limit only decides how late a real failure is reported."""
    async with asyncio.timeout(timeout):
        while not condition():
            await asyncio.sleep(0.02)


@contextmanager
def away(box, *, listed=True):
    """A TV that keeps Home Assistant waiting until the test opens the gate. It then fails, or answers when `back`.

    listed: Home Assistant already shows it as unavailable. Otherwise the TV has only just gone.
    """
    from unittest.mock import patch

    from custom_components.herald.client import ApiError

    real = box.request
    gate = SimpleNamespace(open=asyncio.Event(), back=False, pending=0)

    async def request(method, path, *args, **kwargs):
        if path == "events":
            return await real(method, path, *args, **kwargs)
        gate.pending += 1
        try:
            await gate.open.wait()
        finally:
            gate.pending -= 1
        if not gate.back:
            raise ApiError(error="connection timed out")
        return await real(method, path, *args, **kwargs)

    with patch.object(box, "request", request), patch.object(box, "last_update_success", not listed):
        yield gate


def run(exercise, *, cast=False, config=None):
    """Run a test with two TVs. `config` adds integrations that Home Assistant only accepts at startup."""
    async def main(root):
        boxes = [await FakeHerald(n).start() for n in ("East", "West")]
        try:
            async with AsyncExitStack() as stack:

                async def start_hass():
                    return await stack.enter_async_context(environment(root, cast=cast, config=config))

                hass = await start_hass()
                if cast:

                    async def restart():
                        await stack.aclose()
                        return await start_hass()

                    await exercise(hass, *boxes, root, restart)
                else:
                    await exercise(hass, *boxes, root)
        finally:
            for box in boxes:
                await box.close()

    from unittest.mock import patch

    from aiohttp import ThreadedResolver

    class LoopbackResolver(ThreadedResolver):
        real_close = ThreadedResolver.close

    # --network none has loopback only and cannot join a multicast group.
    with (
        patch(
            "homeassistant.helpers.aiohttp_client._async_make_resolver",
            lambda hass: LoopbackResolver(),
        ),
        tempfile.TemporaryDirectory() as tmp,
    ):
        asyncio.run(main(Path(tmp)))
