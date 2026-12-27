"""Herald's v1 API. Only documented errors cross the transport boundary."""

import asyncio
import errno
import json
import socket
import re
from contextlib import suppress
from contextvars import ContextVar

import aiohttp
from homeassistant.helpers.aiohttp_client import async_get_clientsession
from yarl import URL

MAX_DIAGNOSTICS_BYTES = 16384

SAFE_ERRORS = {
    "access denied",
    "already paired",
    "app not found",
    "media session unavailable",
    "audio too large",
    "bad announce",
    "bad audio",
    "bad buttons",
    "bad card",
    "bad category",
    "bad chip",
    "bad clear",
    "bad client",
    "bad command",
    "bad frame",
    "bad id",
    "bad image",
    "bad json",
    "bad key",
    "bad look",
    "bad output",
    "bad package",
    "bad priority",
    "bad remote key",
    "bad request id",
    "bad request",
    "bad role",
    "bad secret",
    "bad settings",
    "bad source",
    "bad streams",
    "bad monitor",
    "bad style",
    "bad uri",
    "bad url",
    "bad video",
    "body too large",
    "built-in category",
    "built-in look",
    "busy",
    "certificate changed",
    "credential store failed",
    "dnd",
    "empty card",
    "herald pro required",
    "learning",
    "method not allowed",
    "no artwork",
    "no key",
    "no pairing",
    "not available",
    "not cached",
    "output not available",
    "overlay not allowed",
    "pairing disabled",
    "pairing expired",
    "pairing in progress",
    "queue full",
    "quiet",
    "quiet hours",
    "request id conflict",
    "revision conflict",
    "stale context",
    "playback unavailable",
    "bad context",
    "bad viewing",
    "bad tour",
    "camera missing",
    "tour inactive",
    "tour conflict",
    "unknown tour",
    "privacy",
    "bad panel",
    "unknown panel",
    "panel conflict",
    "bad delivery",
    "bad wait_s",
    "revision changed",
    "screen off",
    "seek not supported",
    "settings store failed",
    "shortcut off",
    "shortcuts paused",
    "speech engine not ready",
    "store failed",
    "text is empty",
    "too many cards",
    "too many chips",
    "too many clients",
    "too many invites",
    "too many looks",
    "too many request ids",
    "too many waiters",
    "try later",
    "unauthorized",
    "monitor unavailable",
    "another card expanded",
    "unknown monitor",
    "monitor conflict",
    "unknown card",
    "unknown category",
    "unknown invite",
    "unknown look",
    "unknown path",
    "volume not changed",
    "volume not supported",
    "wake not supported",
    "wrong code",
    "wrong secret",
}


RETRYABLE = ("connection refused", "network unreachable", "connection timed out", "connection dropped", "host lookup failed")


def network_error(exc):
    """Only these fixed descriptions may leave the network layer."""
    cause = getattr(exc, "os_error", exc)
    code = getattr(cause, "errno", None)
    if isinstance(cause, socket.gaierror):
        return "host lookup failed"
    if isinstance(cause, ConnectionRefusedError) or code == errno.ECONNREFUSED:
        return "connection refused"
    if code in (errno.EHOSTUNREACH, errno.ENETUNREACH, errno.ENETDOWN, errno.EHOSTDOWN):
        return "network unreachable"
    if isinstance(exc, TimeoutError) or isinstance(cause, TimeoutError) or code == errno.ETIMEDOUT:
        return "connection timed out"
    if isinstance(exc, (aiohttp.ServerDisconnectedError, aiohttp.ClientPayloadError, ConnectionResetError,
                        ConnectionAbortedError, BrokenPipeError)) or code in (errno.ECONNRESET, errno.EPIPE):
        return "connection dropped"
    return "cannot connect"


class ApiError(Exception):
    def __init__(self, status=0, error="cannot connect", lost=False):
        super().__init__(error)
        self.status = status
        self.error = error
        self.lost = lost

    @property
    def requires_reauth(self):
        return self.status == 401 or (
            self.status == 0 and self.error == "certificate changed"
        )


def valid_pin(value):
    return (
        isinstance(value, str) and re.fullmatch(r"[0-9a-fA-F]{64}", value) is not None
    )


class AnnouncementPayload(aiohttp.payload.JsonPayload):
    sent = False

    async def write_with_length(self, writer, content_length):
        await super().write_with_length(writer, content_length)
        self.sent = True


class CallToAll:
    """Marks the requests of one call that names no TV. Tasks started by the call copy the marker, so it ends here."""

    current = ContextVar("herald_call_to_all", default=None)

    def __enter__(self):
        self.active = True
        self._token = self.current.set(self)
        return self

    def __exit__(self, *_):
        self.active = False
        self.current.reset(self._token)

    @classmethod
    def running(cls):
        call = cls.current.get()
        return call is not None and call.active


# How long a call to every TV waits for one that Home Assistant already lists as unavailable. An awake
# TV on the network connects well within this. Calls that name the TV and status checks wait longer.
OFFLINE_CONNECT_SECONDS = 1
# How long the events long poll waits for a connection, TLS included. A TV without power never answers, and
# without this limit the poll would wait its full 35 s for it.
EVENTS_CONNECT_SECONDS = 5


# A TV that lost power closes no connection. Back on the network it answers a probe with a reset, so a quiet
# connection is probed: after 5 s, then every 5 s. No answer at all never ends a request before its own deadline.
# It does end the button stream over ADB, which may be quiet for 30 minutes: after about a minute.
KEEPALIVE = {"TCP_KEEPIDLE": 5, "TCP_KEEPINTVL": 5, "TCP_KEEPCNT": 12}


def probe_when_quiet(connection):
    """Turn on the probes of a connection to a TV (an asyncio transport or StreamWriter)."""
    # Only a faster notice depends on this, and not every system has each option.
    with suppress(OSError, AttributeError):
        sock = connection.get_extra_info("socket")
        sock.setsockopt(socket.SOL_SOCKET, socket.SO_KEEPALIVE, 1)
        for name, value in KEEPALIVE.items():
            sock.setsockopt(socket.IPPROTO_TCP, getattr(socket, name), value)


class PinnedTv(aiohttp.Fingerprint):
    """Checks the certificate of each new connection to a TV and turns on its probes."""

    def check(self, transport):
        super().check(transport)
        probe_when_quiet(transport)


class HeraldClient:
    # The coordinator keeps this current. It only shortens the wait in a CallToAll.
    offline = False

    def __init__(self, hass, host, port, token=None, pin=None):
        if not re.fullmatch(r"[a-zA-Z0-9:.%_-]+", host):
            raise ApiError()
        self.base = URL.build(scheme="https", host=host, port=port)
        self.session = async_get_clientsession(hass)
        if pin is not None and not valid_pin(pin):
            raise ApiError()
        self.fingerprint = (
            PinnedTv(bytes.fromhex(pin)) if pin is not None else None
        )
        self.token = token

    async def request(self, method, path, body=None, **params):
        if self.fingerprint is None and (
            method != "GET" or path != "info" or body is not None or params
        ):
            raise ApiError()
        headers = (
            {"Authorization": f"Bearer {self.token}"}
            if self.fingerprint and self.token
            else {}
        )
        kwargs = {"data": body} if isinstance(body, bytes) else {"json": body}
        announcement = None
        if method == "POST" and (
            path == "announce"
            or path == "cards"
            and isinstance(body, dict)
            and "announce" in body
        ):
            announcement = AnnouncementPayload(body)
            kwargs = {"data": announcement}
        deadline = (
            35
            if path == "events"
            else 30
            if path == "remote_keys/learn"
            else 15
            if path == "diagnostics/probe"
            else 10
        )
        connect = (
            OFFLINE_CONNECT_SECONDS
            if self.offline and CallToAll.running()
            else EVENTS_CONNECT_SECONDS
            if path == "events"
            else None
        )
        try:
            async with self.session.request(
                method,
                self.base / "v1" / path,
                params=params,
                headers=headers,
                ssl=self.fingerprint or False,
                allow_redirects=False,
                timeout=aiohttp.ClientTimeout(total=deadline, sock_connect=connect),
                **kwargs,
            ) as response:
                if path in ("diagnostics", "diagnostics/probe"):
                    if (
                        response.content_length is not None
                        and response.content_length > MAX_DIAGNOSTICS_BYTES
                    ):
                        raise ApiError(response.status, "request failed")
                    buf = bytearray()
                    async for chunk in response.content.iter_chunked(4096):
                        if len(buf) + len(chunk) > MAX_DIAGNOSTICS_BYTES:
                            raise ApiError(response.status, "request failed")
                        buf.extend(chunk)
                    try:
                        data = json.loads(buf.decode("utf-8"))
                    except (UnicodeDecodeError, ValueError):
                        data = {}
                else:
                    try:
                        data = await response.json(content_type=None)
                    except ValueError:
                        data = {}
                if not isinstance(data, dict) or not (
                    200 <= response.status < 300 and data.get("ok") is True
                ):
                    error = data.get("error") if isinstance(data, dict) else None
                    if response.status == 402:
                        pro_msg = (
                            error
                            if isinstance(error, str)
                            and re.fullmatch(
                                r"Herald Pro required for [A-Za-z0-9 _.-]{1,64}(?: \(https://herald\.tbrkr\.co\))?",
                                error,
                            )
                            else "Herald Pro required. Open Herald Pro on your TV to activate it."
                        )
                        raise ApiError(402, pro_msg)
                    raise ApiError(
                        response.status,
                        error
                        if isinstance(error, str) and error in SAFE_ERRORS
                        else "request failed",
                    )
                return data
        except aiohttp.ServerFingerprintMismatch:
            raise ApiError(0, "certificate changed") from None
        except aiohttp.ClientSSLError:
            # A plain-HTTP app (PiPup also uses 7979) on the port fails the TLS handshake.
            raise ApiError(0, "not https") from None
        except (ValueError, aiohttp.ClientError, OSError) as exc:
            uncertain = isinstance(exc, (
                aiohttp.ServerDisconnectedError, aiohttp.ClientConnectionResetError,
                aiohttp.ClientPayloadError, asyncio.TimeoutError,
            )) and not isinstance(exc, aiohttp.ConnectionTimeoutError)
            raise ApiError(
                error=network_error(exc),
                lost=uncertain and announcement is not None and announcement.sent,
            ) from None

    async def request_bytes(self, method, path, *, max_bytes=262144):
        if self.fingerprint is None:
            raise ApiError()
        headers = (
            {"Authorization": f"Bearer {self.token}"}
            if self.fingerprint and self.token
            else {}
        )
        try:
            async with self.session.request(
                method,
                self.base / "v1" / path,
                headers=headers,
                ssl=self.fingerprint or False,
                allow_redirects=False,
                timeout=aiohttp.ClientTimeout(total=10),
            ) as response:
                if response.status != 200:
                    try:
                        data = await response.json(content_type=None)
                    except ValueError:
                        data = {}
                    error = data.get("error") if isinstance(data, dict) else None
                    if response.status == 402:
                        pro_msg = (
                            error
                            if isinstance(error, str)
                            and re.fullmatch(
                                r"Herald Pro required for [A-Za-z0-9 _.-]{1,64}(?: \(https://herald\.tbrkr\.co\))?",
                                error,
                            )
                            else "Herald Pro required. Open Herald Pro on your TV to activate it."
                        )
                        raise ApiError(402, pro_msg)
                    raise ApiError(
                        response.status,
                        error
                        if isinstance(error, str) and error in SAFE_ERRORS
                        else "request failed",
                    )
                if response.content_length is not None and response.content_length > max_bytes:
                    raise ApiError(413, "body too large")
                buf = bytearray()
                async for chunk in response.content.iter_chunked(16384):
                    if len(buf) + len(chunk) > max_bytes:
                        raise ApiError(413, "body too large")
                    buf.extend(chunk)
                return bytes(buf), (response.content_type or "application/octet-stream")
        except ApiError:
            raise
        except aiohttp.ServerFingerprintMismatch:
            raise ApiError(0, "certificate changed") from None
        except aiohttp.ClientSSLError:
            raise ApiError(0, "not https") from None
        except (ValueError, aiohttp.ClientError, OSError) as exc:
            raise ApiError(error=network_error(exc)) from None
