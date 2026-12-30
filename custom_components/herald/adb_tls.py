"""Pure-Python Android 11+ Wireless debugging (SPAKE25519 pairing, mDNS discovery, STLS TLS 1.3).

Uses only the Python standard library plus packages already shipped with Home Assistant Core
(pyOpenSSL, cryptography, zeroconf) and Herald's existing adb-shell dependency.

Protocol details match AOSP packages/modules/adb and BoringSSL:
- Pairing: TLS 1.3 over pyOpenSSL memory BIOs, RFC 5705 export_keying_material with label
  b"adb-label\\x00" (64 bytes), BoringSSL SPAKE25519 over Edwards25519 with cofactor-8
  clearing and null-terminated party names, HKDF-SHA256 + AES-128-GCM 8192-byte PeerInfo
  exchange (ADB_RSA_PUB_KEY -> ADB_DEVICE_GUID).
- Discovery: mDNS _adb-tls-connect._tcp.local. pinned to the paired ADB_DEVICE_GUID
  (or auto-renamed "<guid> (N)") and the TV entry's resolved host IP address(es), with
  optional manual port fallback.
- Connection: ADB A_CNXN -> A_STLS -> TLS 1.3 in-place upgrade (fail closed if the peer
  does not negotiate STLS), presenting a self-signed X.509v3 certificate backed by
  Herald's ADB RSA key, while preserving TCP keepalive probes and the closed-socket guard.
"""

from __future__ import annotations

import asyncio
import base64
from collections.abc import Iterable
from contextlib import suppress
import datetime
import hashlib
import ipaddress
import logging
from pathlib import Path
import re
import secrets
import socket
import ssl
import struct
import tempfile
import time

from cryptography import x509
from cryptography.exceptions import InvalidTag
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import rsa
from cryptography.hazmat.primitives.ciphers.aead import AESGCM
from cryptography.hazmat.primitives.kdf.hkdf import HKDF
from cryptography.x509.oid import NameOID

from .adb_updater import AdbConnectionClosed, AdbUpdateError
from .client import probe_when_quiet

_LOGGER = logging.getLogger(__name__)

# ---- AOSP Wireless ADB protocol constants ----
ADB_TLS_CONNECT_SERVICE = "_adb-tls-connect._tcp.local."
MDNS_DISCOVERY_TIMEOUT_S = 3.0
PAIR_TIMEOUT_S = 15.0
TLS_SHUTDOWN_TIMEOUT_S = 2.0

_PAIR_HEADER_VERSION = 1
_PAIR_TYPE_SPAKE2_MSG = 0
_PAIR_TYPE_PEER_INFO = 1
_PAIR_MAX_PAYLOAD = 16384
_PAIR_EXPORT_LABEL = b"adb-label\x00"
_PAIR_EXPORT_LEN = 64
_PAIR_HKDF_INFO = b"adb pairing_auth aes-128-gcm key"
_PEER_INFO_SIZE = 8192
_PEER_INFO_MAX_DATA = _PEER_INFO_SIZE - 1
_PEER_INFO_ADB_RSA_PUB_KEY = 0
_PEER_INFO_ADB_DEVICE_GUID = 1

A_STLS = 0x534C5453
A_STLS_VERSION = 0x01000000
_MAX_CNXN_BANNER_BYTES = 65536

_PAIR_CODE_RE = re.compile(r"^[0-9]{6}$")
_GUID_RE = re.compile(r"^[\x21-\x7e]{1,63}$")
_TLS_AUTH_ERROR_MARKERS = (
    "certificate",
    "bad_certificate",
    "certificate_unknown",
    "certificate_required",
    "unknown_ca",
    "unknown ca",
    "access_denied",
    "access denied",
    "handshake_failure",
    "handshake failure",
)

# ---- Edwards25519 & BoringSSL SPAKE25519 ----
_P = (1 << 255) - 19
_L = (1 << 252) + 27742317777372353535851937790883648493
_D = (-121665 * pow(121666, _P - 2, _P)) % _P
_I_SQRT = pow(2, (_P - 1) // 4, _P)


def _xrecover(y: int) -> int:
    xx = (y * y - 1) * pow(_D * y * y + 1, _P - 2, _P) % _P
    x = pow(xx, (_P + 3) // 8, _P)
    if (x * x - xx) % _P != 0:
        x = (x * _I_SQRT) % _P
    if (x * x - xx) % _P != 0:
        raise ValueError("point not on Edwards25519")
    if x & 1:
        x = _P - x
    return x


_BY = (4 * pow(5, _P - 2, _P)) % _P
_BX = _xrecover(_BY)
_B_EXT = (_BX, _BY, 1, (_BX * _BY) % _P)

# BoringSSL SPAKE25519 M and N generator points (crypto/curve25519/spake25519.cc).
_M_HEX = "5ada7e4bf6ddd9adb6626d32131c6b5c51a1e347a3478f53cfcf441b88eed12e"
_N_HEX = "10e3df0ae37d8e7a99b5fe74b44672103dbddcbd06af680d71329a11693bc778"


def _ed_add(
    p1: tuple[int, int, int, int], p2: tuple[int, int, int, int]
) -> tuple[int, int, int, int]:
    x1, y1, z1, t1 = p1
    x2, y2, z2, t2 = p2
    a = ((y1 - x1) * (y2 - x2)) % _P
    b = ((y1 + x1) * (y2 + x2)) % _P
    c = (2 * _D * t1 * t2) % _P
    d = (2 * z1 * z2) % _P
    e = (b - a) % _P
    f = (d - c) % _P
    g = (d + c) % _P
    h = (b + a) % _P
    return ((e * f) % _P, (g * h) % _P, (f * g) % _P, (e * h) % _P)


def _ed_double(p: tuple[int, int, int, int]) -> tuple[int, int, int, int]:
    x1, y1, z1, _ = p
    a = (x1 * x1) % _P
    b = (y1 * y1) % _P
    c = (2 * z1 * z1) % _P
    h = (a + b) % _P
    e = (h - pow(x1 + y1, 2, _P)) % _P
    g = (a - b) % _P
    f = (c + g) % _P
    return ((e * f) % _P, (g * h) % _P, (f * g) % _P, (e * h) % _P)


def _ed_neg(p: tuple[int, int, int, int]) -> tuple[int, int, int, int]:
    x, y, z, t = p
    return ((-x) % _P, y, z, (-t) % _P)


def _ed_scalarmult(p: tuple[int, int, int, int], e: int) -> tuple[int, int, int, int]:
    acc = (0, 1, 1, 0)
    addend = p
    while e > 0:
        if e & 1:
            acc = _ed_add(acc, addend)
        addend = _ed_double(addend)
        e >>= 1
    return acc


def _ed_encode(p: tuple[int, int, int, int]) -> bytes:
    x, y, z, _ = p
    zi = pow(z, _P - 2, _P)
    x = (x * zi) % _P
    y = (y * zi) % _P
    bits = y | ((x & 1) << 255)
    return bits.to_bytes(32, "little")


def _ed_decode(data: bytes) -> tuple[int, int, int, int]:
    if len(data) != 32:
        raise ValueError("invalid Edwards25519 point length")
    bits = int.from_bytes(data, "little")
    sign = (bits >> 255) & 1
    y = bits & ((1 << 255) - 1)
    if y >= _P:
        raise ValueError("Edwards25519 coordinate out of field")
    x = _xrecover(y)
    if x == 0 and sign == 1:
        raise ValueError("invalid zero sign bit")
    if (x & 1) != sign:
        x = _P - x
    return (x, y, 1, (x * y) % _P)


_M_EXT = _ed_decode(bytes.fromhex(_M_HEX))
_N_EXT = _ed_decode(bytes.fromhex(_N_HEX))


def _len_prefix_le64(data: bytes) -> bytes:
    return struct.pack("<Q", len(data)) + data


class Spake25519:
    """BoringSSL-compatible SPAKE2 over Edwards25519 for Android ADB pairing."""

    CLIENT_NAME = b"adb pair client\x00"
    SERVER_NAME = b"adb pair server\x00"

    def __init__(
        self,
        password: bytes,
        *,
        role: str = "client",
        _private_scalar: int | None = None,
    ) -> None:
        if role not in ("client", "server"):
            raise ValueError(f"Unsupported SPAKE25519 role: {role!r}")
        self.role = role
        if _private_scalar is None:
            priv = int.from_bytes(secrets.token_bytes(64), "little") % _L
        else:
            priv = _private_scalar % _L
        if priv == 0:
            priv = 1
        # Cofactor-8 clearing matches BoringSSL SPAKE2_generate_msg.
        self._private_key = priv << 3
        self._password_hash = hashlib.sha512(password).digest()
        pw = int.from_bytes(self._password_hash, "little") % _L
        if pw & 1:
            pw += _L
        if pw & 2:
            pw += 2 * _L
        if pw & 4:
            pw += 4 * _L
        self._password_scalar = pw

        p_pt = _ed_scalarmult(_B_EXT, self._private_key)
        mask_base = _M_EXT if role == "client" else _N_EXT
        mask = _ed_scalarmult(mask_base, self._password_scalar)
        self.message = _ed_encode(_ed_add(p_pt, mask))

    def process_message(self, their_msg: bytes) -> bytes:
        """Process the peer's 32-byte SPAKE2 message and return the 64-byte shared key."""
        q_star = _ed_decode(their_msg)
        peer_mask_base = _N_EXT if self.role == "client" else _M_EXT
        peer_mask = _ed_scalarmult(peer_mask_base, self._password_scalar)
        q = _ed_add(q_star, _ed_neg(peer_mask))
        dh_pt = _ed_scalarmult(q, self._private_key)
        if dh_pt[0] % _P == 0 and (dh_pt[1] - dh_pt[2]) % _P == 0:
            raise ValueError("degenerate SPAKE25519 shared point")
        dh = _ed_encode(dh_pt)

        transcript = hashlib.sha512()
        transcript.update(_len_prefix_le64(self.CLIENT_NAME))
        transcript.update(_len_prefix_le64(self.SERVER_NAME))
        if self.role == "client":
            transcript.update(_len_prefix_le64(self.message))
            transcript.update(_len_prefix_le64(their_msg))
        else:
            transcript.update(_len_prefix_le64(their_msg))
            transcript.update(_len_prefix_le64(self.message))
        transcript.update(_len_prefix_le64(dh))
        transcript.update(_len_prefix_le64(self._password_hash))
        return transcript.digest()


def derive_pairing_aead(key_material: bytes) -> AESGCM:
    """Derive the AES-128-GCM AEAD used for ADB pairing PeerInfo frames."""
    key = HKDF(
        algorithm=hashes.SHA256(),
        length=16,
        salt=None,
        info=_PAIR_HKDF_INFO,
    ).derive(key_material)
    return AESGCM(key)


def _load_rsa_2048_private_key(priv_pem: bytes) -> rsa.RSAPrivateKey:
    try:
        priv_key = serialization.load_pem_private_key(priv_pem, password=None)
    except Exception as exc:
        raise AdbUpdateError("invalid_adb_key", "Could not load ADB private key") from exc
    if not isinstance(priv_key, rsa.RSAPrivateKey):
        raise AdbUpdateError("invalid_adb_key", "ADB private key must be an RSA key")
    if priv_key.key_size != 2048:
        raise AdbUpdateError("invalid_adb_key", "ADB RSA key must be 2048-bit")
    return priv_key


def build_adb_x509_pem(priv_pem: bytes) -> bytes:
    """Build AOSP's self-signed X.509v3 certificate for the ADB RSA private key."""
    priv_key = _load_rsa_2048_private_key(priv_pem)
    name = x509.Name(
        [
            x509.NameAttribute(NameOID.COUNTRY_NAME, "US"),
            x509.NameAttribute(NameOID.ORGANIZATION_NAME, "Android"),
            x509.NameAttribute(NameOID.COMMON_NAME, "Adb"),
        ]
    )
    now = datetime.datetime.now(datetime.timezone.utc)
    cert = (
        x509.CertificateBuilder()
        .subject_name(name)
        .issuer_name(name)
        .public_key(priv_key.public_key())
        .serial_number(1)
        .not_valid_before(now - datetime.timedelta(minutes=5))
        .not_valid_after(now + datetime.timedelta(days=3650))
        .add_extension(x509.BasicConstraints(ca=True, path_length=None), critical=True)
        .add_extension(
            x509.KeyUsage(
                digital_signature=True,
                content_commitment=False,
                key_encipherment=False,
                data_encipherment=False,
                key_agreement=False,
                key_cert_sign=True,
                crl_sign=True,
                encipher_only=False,
                decipher_only=False,
            ),
            critical=True,
        )
        .add_extension(
            x509.SubjectKeyIdentifier.from_public_key(priv_key.public_key()),
            critical=False,
        )
        .sign(priv_key, hashes.SHA256())
    )
    return cert.public_bytes(serialization.Encoding.PEM)


def derive_adb_public_key_b64(priv_pem: bytes) -> str:
    """Derive Android's base64 RSAPublicKey payload directly from a 2048-bit RSA private key."""
    priv_key = _load_rsa_2048_private_key(priv_pem)
    pub_numbers = priv_key.public_key().public_numbers()
    n = pub_numbers.n
    e = pub_numbers.e
    if e <= 0 or e >= (1 << 32):
        raise AdbUpdateError("invalid_adb_key", "ADB RSA key has an unsupported exponent")
    modulus_words = 64
    r32 = 1 << 32
    n0inv = (r32 - pow(n % r32, -1, r32)) % r32
    rr = pow(1 << 2048, 2, n)
    raw = bytearray()
    raw.extend(struct.pack("<II", modulus_words, n0inv))
    raw.extend(n.to_bytes(256, "little"))
    raw.extend(rr.to_bytes(256, "little"))
    raw.extend(struct.pack("<I", e))
    return base64.b64encode(bytes(raw)).decode("ascii")


def encode_adb_public_key(key_path: str | Path) -> str:
    """Derive the Android ADB public key from key_path and verify any .pub sidecar matches."""
    path = Path(key_path)
    try:
        priv_pem = path.read_bytes()
    except OSError as exc:
        raise AdbUpdateError("invalid_adb_key", "ADB private key file could not be read") from exc
    derived_b64 = derive_adb_public_key_b64(priv_pem)

    pub_path = Path(f"{path}.pub")
    if pub_path.is_file():
        try:
            text = pub_path.read_text(encoding="utf-8").strip()
        except OSError as exc:
            raise AdbUpdateError("invalid_adb_key", "ADB public key file could not be read") from exc
        token = text.split()[0] if text else ""
        if not token or not text.isascii() or token != derived_b64:
            raise AdbUpdateError(
                "invalid_adb_key",
                "ADB public key file does not match the private key",
            )
        return text

    return f"{derived_b64} herald@homeassistant"


class AsyncBioTls:
    """Async TLS 1.3 stream driven through pyOpenSSL memory BIOs (supports export_keying_material)."""

    def __init__(
        self,
        ctx,
        reader: asyncio.StreamReader,
        writer: asyncio.StreamWriter,
        *,
        server: bool = False,
    ) -> None:
        from OpenSSL import SSL as OSSL

        self._ossl = OSSL
        self.conn = OSSL.Connection(ctx, None)
        if server:
            self.conn.set_accept_state()
        else:
            self.conn.set_connect_state()
        self.reader = reader
        self.writer = writer

    async def _flush_out(self) -> None:
        while True:
            try:
                out = self.conn.bio_read(65536)
            except self._ossl.WantReadError:
                break
            if not out:
                break
            self.writer.write(out)
        await self.writer.drain()

    async def _feed_in(self) -> None:
        data = await self.reader.read(65536)
        if not data:
            raise EOFError("TLS peer closed connection")
        self.conn.bio_write(data)

    async def handshake(self) -> None:
        while True:
            try:
                self.conn.do_handshake()
                await self._flush_out()
                return
            except self._ossl.WantReadError:
                await self._flush_out()
                await self._feed_in()
            except self._ossl.WantWriteError:
                await self._flush_out()

    async def write_all(self, data: bytes) -> None:
        view = memoryview(data)
        sent = 0
        while sent < len(view):
            try:
                n = self.conn.send(view[sent:])
                sent += n
                await self._flush_out()
            except self._ossl.WantReadError:
                await self._flush_out()
                await self._feed_in()
            except self._ossl.WantWriteError:
                await self._flush_out()

    async def read_exact(self, n: int) -> bytes:
        buf = bytearray()
        while len(buf) < n:
            try:
                chunk = self.conn.recv(n - len(buf))
                if not chunk:
                    raise EOFError("TLS peer closed connection")
                buf.extend(chunk)
            except self._ossl.ZeroReturnError as exc:
                raise EOFError("TLS peer closed cleanly") from exc
            except self._ossl.WantReadError:
                await self._flush_out()
                await self._feed_in()
            except self._ossl.WantWriteError:
                await self._flush_out()
        return bytes(buf)

    async def close(self) -> None:
        try:
            with suppress(Exception):
                async with asyncio.timeout(TLS_SHUTDOWN_TIMEOUT_S):
                    self.conn.shutdown()
                    await self._flush_out()
        finally:
            with suppress(Exception):
                self.writer.close()
                async with asyncio.timeout(TLS_SHUTDOWN_TIMEOUT_S):
                    await self.writer.wait_closed()


def _load_pairing_material_sync(key_path: str):
    from OpenSSL import SSL as OSSL, crypto as ocrypto

    try:
        priv_pem = Path(key_path).read_bytes()
    except OSError as exc:
        raise AdbUpdateError("invalid_adb_key", "ADB private key file could not be read") from exc
    cert_pem = build_adb_x509_pem(priv_pem)
    pub_text = encode_adb_public_key(key_path)

    ctx = OSSL.Context(OSSL.TLS_CLIENT_METHOD)
    ctx.set_min_proto_version(OSSL.TLS1_3_VERSION)
    ctx.set_max_proto_version(OSSL.TLS1_3_VERSION)
    ctx.use_certificate(ocrypto.load_certificate(ocrypto.FILETYPE_PEM, cert_pem))
    ctx.use_privatekey(ocrypto.load_privatekey(ocrypto.FILETYPE_PEM, priv_pem))
    # Pairing authenticates the peer via SPAKE25519 bound to the TLS 1.3 exported keying material.
    ctx.set_verify(OSSL.VERIFY_NONE, lambda *args: True)
    return ctx, pub_text


def _build_stls_ssl_context_sync(key_path: str) -> ssl.SSLContext:
    try:
        priv_pem = Path(key_path).read_bytes()
    except OSError as exc:
        raise AdbUpdateError("invalid_adb_key", "ADB private key file could not be read") from exc
    cert_pem = build_adb_x509_pem(priv_pem)

    ssl_ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT)
    ssl_ctx.minimum_version = ssl.TLSVersion.TLSv1_3
    ssl_ctx.maximum_version = ssl.TLSVersion.TLSv1_3
    # Android adbd uses an ephemeral self-signed server cert; TV identity is pinned by Herald's
    # paired HTTPS certificate (/v1/info) and saved ADB_DEVICE_GUID + IP mDNS binding.
    ssl_ctx.check_hostname = False
    ssl_ctx.verify_mode = ssl.CERT_NONE
    # Write only the public certificate to the temporary directory and read the private key in place.
    with tempfile.TemporaryDirectory(prefix="herald-adb-tls-") as td:
        cert_file = Path(td) / "cert.pem"
        cert_file.write_bytes(cert_pem)
        try:
            ssl_ctx.load_cert_chain(certfile=str(cert_file), keyfile=str(key_path))
        except (OSError, ssl.SSLError) as exc:
            raise AdbUpdateError("invalid_adb_key", "Could not load ADB key for Wireless debugging TLS") from exc
    return ssl_ctx


async def _run_sync(hass, func, *args):
    if hass is not None and hasattr(hass, "async_add_executor_job"):
        return await hass.async_add_executor_job(func, *args)
    return func(*args)


def _create_spake_client(password: bytes) -> Spake25519:
    return Spake25519(password, role="client")


def _finish_spake_and_encrypt(spake: Spake25519, their_spake: bytes, peer_info: bytes) -> tuple[AESGCM, bytes]:
    km = spake.process_message(their_spake)
    aead = derive_pairing_aead(km)
    nonce0 = struct.pack("<Q", 0) + b"\x00\x00\x00\x00"
    return aead, aead.encrypt(nonce0, peer_info, b"")


async def async_pair_wireless(
    hass,
    host: str,
    port: int,
    pairing_code: str,
    key_path: str,
    *,
    timeout_s: float = PAIR_TIMEOUT_S,
) -> str:
    """Pair Herald's ADB RSA key with an Android 11+ device over Wireless debugging.

    Returns the TV's ADB_DEVICE_GUID. Never logs or embeds the pairing code, pairing port, or private key.
    """
    from OpenSSL import SSL as OSSL

    clean_code = pairing_code.strip() if isinstance(pairing_code, str) else ""
    if not _PAIR_CODE_RE.fullmatch(clean_code):
        raise AdbUpdateError(
            "adb_pair_invalid_code",
            "Enter the 6-digit pairing code shown on the TV.",
        )
    if not isinstance(port, int) or isinstance(port, bool) or not (1 <= port <= 65535):
        raise AdbUpdateError(
            "adb_connect_failed",
            "Wireless debugging pairing port must be between 1 and 65535.",
        )

    ctx, pub_text = await _run_sync(hass, _load_pairing_material_sync, key_path)
    pub_bytes = pub_text.encode("ascii") + b"\x00"
    if len(pub_bytes) > _PEER_INFO_MAX_DATA:
        raise AdbUpdateError("invalid_adb_key", "ADB public key exceeds pairing frame limit")
    peer_info = bytes([_PEER_INFO_ADB_RSA_PUB_KEY]) + pub_bytes + bytes(_PEER_INFO_MAX_DATA - len(pub_bytes))

    tls: AsyncBioTls | None = None
    phase = "connect"
    try:
        async with asyncio.timeout(timeout_s):
            reader, writer = await asyncio.open_connection(host, port)
            tls = AsyncBioTls(ctx, reader, writer, server=False)
            await tls.handshake()

            phase = "pair"
            ekm = tls.conn.export_keying_material(_PAIR_EXPORT_LABEL, _PAIR_EXPORT_LEN, None)
            spake = await _run_sync(hass, _create_spake_client, clean_code.encode("ascii") + ekm)

            await tls.write_all(
                struct.pack(">BBI", _PAIR_HEADER_VERSION, _PAIR_TYPE_SPAKE2_MSG, len(spake.message))
                + spake.message
            )

            ver, ptype, plen = struct.unpack(">BBI", await tls.read_exact(6))
            if ver != _PAIR_HEADER_VERSION or ptype != _PAIR_TYPE_SPAKE2_MSG or plen == 0 or plen > _PAIR_MAX_PAYLOAD:
                raise AdbUpdateError(
                    "adb_pair_failed",
                    "TV returned an unexpected Wireless debugging pairing response.",
                )
            their_spake = await tls.read_exact(plen)
            aead, enc = await _run_sync(hass, _finish_spake_and_encrypt, spake, their_spake, peer_info)
            await tls.write_all(
                struct.pack(">BBI", _PAIR_HEADER_VERSION, _PAIR_TYPE_PEER_INFO, len(enc)) + enc
            )

            ver, ptype, plen = struct.unpack(">BBI", await tls.read_exact(6))
            if ver != _PAIR_HEADER_VERSION or ptype != _PAIR_TYPE_PEER_INFO or plen == 0 or plen > _PAIR_MAX_PAYLOAD:
                raise AdbUpdateError(
                    "adb_pair_failed",
                    "Wireless pairing was rejected by the TV. Check the 6-digit code and pairing port and try again.",
                )
            their_enc = await tls.read_exact(plen)
            nonce0 = struct.pack("<Q", 0) + b"\x00\x00\x00\x00"
            their_plain = aead.decrypt(nonce0, their_enc, b"")
            if len(their_plain) != _PEER_INFO_SIZE or their_plain[0] != _PEER_INFO_ADB_DEVICE_GUID:
                raise AdbUpdateError(
                    "adb_pair_failed",
                    "TV returned an invalid pairing peer record.",
                )
            guid = their_plain[1:].split(b"\x00", 1)[0].decode("utf-8", errors="strict").strip()
            if not _GUID_RE.fullmatch(guid):
                raise AdbUpdateError(
                    "adb_pair_failed",
                    "TV returned an invalid Wireless debugging device identifier.",
                )
            return guid
    except asyncio.CancelledError:
        raise
    except AdbUpdateError:
        raise
    except (InvalidTag, ValueError, UnicodeDecodeError):
        raise AdbUpdateError(
            "adb_pair_failed",
            "Wireless pairing was rejected by the TV. Check the 6-digit code and pairing port on the TV and try again.",
        ) from None
    except (EOFError, OSSL.Error):
        if phase == "pair":
            raise AdbUpdateError(
                "adb_pair_failed",
                "Wireless pairing was rejected by the TV. Check the 6-digit code and pairing port on the TV and try again.",
            ) from None
        raise AdbUpdateError(
            "adb_pair_failed",
            f"Could not start Wireless debugging pairing on {host}. Keep the pairing dialog open on the TV, check the pairing port, and try again.",
        ) from None
    except (OSError, TimeoutError, asyncio.TimeoutError):
        raise AdbUpdateError(
            "adb_pair_failed",
            f"Could not reach Wireless debugging pairing on {host}. Keep the pairing dialog open on the TV, check the pairing port, and try again.",
        ) from None
    finally:
        if tls is not None:
            await tls.close()


# ---- mDNS discovery (_adb-tls-connect._tcp.local.) ----


def _normalize_ip(addr: str) -> str | None:
    text = addr.strip()
    ip_part, sep, scope = text.partition("%")
    try:
        ip = ipaddress.ip_address(ip_part)
    except ValueError:
        return None
    if isinstance(ip, ipaddress.IPv6Address) and ip.ipv4_mapped is not None:
        return ip.ipv4_mapped.compressed
    if isinstance(ip, ipaddress.IPv6Address) and ip.is_link_local and sep and scope.strip():
        return f"{ip.compressed}%{scope.strip().lower()}"
    return ip.compressed


async def _resolve_host_ips(host: str) -> set[str]:
    direct = _normalize_ip(host)
    if direct is not None:
        return {direct}
    try:
        infos = await asyncio.get_running_loop().getaddrinfo(
            host, None, type=socket.SOCK_STREAM
        )
    except OSError:
        return set()
    ips: set[str] = set()
    for _family, _kind, _proto, _canon, sockaddr in infos:
        if not sockaddr:
            continue
        raw_addr = str(sockaddr[0])
        if len(sockaddr) >= 4 and sockaddr[3] and "%" not in raw_addr:
            raw_addr = f"{raw_addr}%{sockaddr[3]}"
        norm = _normalize_ip(raw_addr)
        if norm is not None:
            ips.add(norm)
    return ips


def _extract_service_ips(info) -> set[str]:
    ips: set[str] = set()
    addrs: list[str] = []
    if hasattr(info, "parsed_scoped_addresses"):
        with suppress(Exception):
            addrs = list(info.parsed_scoped_addresses())
    if not addrs and hasattr(info, "parsed_addresses"):
        with suppress(Exception):
            addrs = list(info.parsed_addresses())
    for raw in addrs:
        norm = _normalize_ip(str(raw))
        if norm is not None:
            ips.add(norm)
    return ips


def _guid_name_pattern(guid: str) -> re.Pattern[str]:
    return re.compile(
        rf"^{re.escape(guid)}(?: \(\d+\))?\.{re.escape(ADB_TLS_CONNECT_SERVICE)}$",
        re.IGNORECASE,
    )


def _service_info_port(
    info,
    target_ips: set[str],
    expected_name: str | None = None,
    *,
    name_pattern: re.Pattern[str] | None = None,
    exclude_ports: frozenset[int] = frozenset(),
) -> int | None:
    if info is None:
        return None
    port = getattr(info, "port", None)
    if (
        not isinstance(port, int)
        or isinstance(port, bool)
        or not (1 <= port <= 65535)
        or port in exclude_ports
    ):
        return None
    name = getattr(info, "name", None)
    if expected_name is not None:
        if not isinstance(name, str) or name.lower() != expected_name.lower():
            return None
    elif name_pattern is not None:
        if not isinstance(name, str) or not name_pattern.fullmatch(name):
            return None
    service_ips = _extract_service_ips(info)
    if not (service_ips & target_ips):
        return None
    return port


async def _get_async_zeroconf(hass):
    if hass is None:
        return None
    try:
        from homeassistant.components import zeroconf as ha_zeroconf

        return await ha_zeroconf.async_get_async_instance(hass)
    except Exception as exc:
        _LOGGER.debug("Home Assistant zeroconf unavailable for wireless ADB discovery: %s", type(exc).__name__)
        return None


def _load_cached_info(zc, full_name: str):
    from zeroconf.asyncio import AsyncServiceInfo

    try:
        info = AsyncServiceInfo(ADB_TLS_CONNECT_SERVICE, full_name)
        info.load_from_cache(zc)
    except Exception:
        return None
    # Wireless ADB discovery only needs SRV (port) and A/AAAA addresses; TXT may be absent in cache.
    return info if info.port and _extract_service_ips(info) else None


def _discover_from_cache(
    aiozc,
    target_ips: set[str],
    expected_name: str | None,
    *,
    name_pattern: re.Pattern[str] | None = None,
    exclude_ports: frozenset[int] = frozenset(),
) -> int | None:
    zc = getattr(aiozc, "zeroconf", None)
    if zc is None or getattr(zc, "cache", None) is None:
        return None
    if expected_name is not None:
        info = _load_cached_info(zc, expected_name)
        exact = _service_info_port(info, target_ips, expected_name, exclude_ports=exclude_ports)
        if exact is not None:
            return exact

    try:
        entries = list(zc.cache.entries_with_name(ADB_TLS_CONNECT_SERVICE))
    except Exception:
        return None
    matched_instances: dict[str, int] = {}
    for entry in entries:
        alias = getattr(entry, "alias", None)
        if not isinstance(alias, str) or not alias:
            continue
        if name_pattern is not None and not name_pattern.fullmatch(alias):
            continue
        info = _load_cached_info(zc, alias)
        port = _service_info_port(
            info,
            target_ips,
            name_pattern=name_pattern,
            exclude_ports=exclude_ports,
        )
        if port is not None:
            matched_instances[alias.lower()] = port
    return next(iter(matched_instances.values())) if len(matched_instances) == 1 else None


async def async_discover_wireless_port(
    hass,
    host: str,
    *,
    guid: str | None = None,
    timeout_s: float = MDNS_DISCOVERY_TIMEOUT_S,
    cache_only: bool = False,
    exclude_ports: Iterable[int] = (),
) -> int | None:
    """Find the TV's current Wireless debugging port via _adb-tls-connect._tcp.local. mDNS.

    When guid is given, requires BOTH exact service instance name (<guid>._adb-tls-connect._tcp.local.
    or auto-renamed <guid> (N)._adb-tls-connect._tcp.local.) AND IP overlap with the resolved TV host.
    When guid is omitted, requires a single matching service instance for the TV host's IP(s) and
    returns None if ambiguous.
    """
    target_ips = await _resolve_host_ips(host)
    if not target_ips:
        return None
    aiozc = await _get_async_zeroconf(hass)
    if aiozc is None:
        return None

    excluded = frozenset(p for p in exclude_ports if isinstance(p, int) and not isinstance(p, bool))
    clean_guid = guid.strip() if isinstance(guid, str) and _GUID_RE.fullmatch(guid.strip()) else None
    expected_name = f"{clean_guid}.{ADB_TLS_CONNECT_SERVICE}" if clean_guid else None
    name_pattern = _guid_name_pattern(clean_guid) if clean_guid else None

    cached = _discover_from_cache(
        aiozc,
        target_ips,
        expected_name,
        name_pattern=name_pattern,
        exclude_ports=excluded,
    )
    if cached is not None or cache_only:
        return cached

    timeout_ms = max(200, int(timeout_s * 1000))
    if expected_name is not None:
        try:
            info = await aiozc.async_get_service_info(
                ADB_TLS_CONNECT_SERVICE, expected_name, timeout=timeout_ms
            )
        except Exception as exc:
            _LOGGER.debug("mDNS lookup for wireless ADB failed: %s", type(exc).__name__)
            info = None
        port = _service_info_port(info, target_ips, expected_name, exclude_ports=excluded)
        if port is not None:
            return port
        # zeroconf can return None when SRV+A arrived without TXT; recheck cache immediately.
        cached_after = _discover_from_cache(
            aiozc,
            target_ips,
            expected_name,
            name_pattern=name_pattern,
            exclude_ports=excluded,
        )
        if cached_after is not None:
            return cached_after

    zc = getattr(aiozc, "zeroconf", None)
    if zc is None:
        return None

    from zeroconf import ServiceStateChange
    from zeroconf.asyncio import AsyncServiceBrowser

    matched_instances: dict[str, int] = {}
    first_match = asyncio.Event()
    ambiguous = asyncio.Event()
    tasks: set[asyncio.Task] = set()
    deadline = time.monotonic() + max(0.1, timeout_s)

    async def _inspect(service_type: str, name: str) -> None:
        if name_pattern is not None and not name_pattern.fullmatch(name):
            return
        rem = max(0.1, deadline - time.monotonic())
        info = None
        try:
            info = await aiozc.async_get_service_info(
                service_type, name, timeout=max(100, int(rem * 1000))
            )
        except Exception:
            info = None
        if info is None:
            info = _load_cached_info(zc, name)
        port = _service_info_port(
            info,
            target_ips,
            name_pattern=name_pattern,
            exclude_ports=excluded,
        )
        if port is not None:
            matched_instances[name.lower()] = port
            first_match.set()
            if len(matched_instances) > 1:
                ambiguous.set()

    def _on_state_change(zeroconf, service_type: str, name: str, state_change) -> None:
        if state_change not in (ServiceStateChange.Added, ServiceStateChange.Updated):
            return
        task = asyncio.create_task(_inspect(service_type, name))
        tasks.add(task)
        task.add_done_callback(tasks.discard)

    browser = None
    try:
        browser = AsyncServiceBrowser(zc, [ADB_TLS_CONNECT_SERVICE], handlers=[_on_state_change])
        with suppress(TimeoutError, asyncio.TimeoutError):
            await asyncio.wait_for(first_match.wait(), timeout=max(0.1, timeout_s))
        if first_match.is_set() and not ambiguous.is_set():
            # Wait briefly for any sibling announcement on the same IP so we never pick ambiguously.
            settle = min(0.25, max(0.0, deadline - time.monotonic()))
            if settle > 0:
                with suppress(TimeoutError, asyncio.TimeoutError):
                    await asyncio.wait_for(ambiguous.wait(), timeout=settle)
        if tasks:
            rem = max(0.05, deadline - time.monotonic())
            await asyncio.wait(tasks, timeout=rem)
    except Exception as exc:
        _LOGGER.debug("mDNS browse for wireless ADB failed: %s", type(exc).__name__)
        return None
    finally:
        if browser is not None:
            with suppress(Exception):
                await browser.async_cancel()
        for task in list(tasks):
            task.cancel()
        if tasks:
            await asyncio.gather(*tasks, return_exceptions=True)

    return next(iter(matched_instances.values())) if len(matched_instances) == 1 else None


async def async_resolve_wireless_port(
    hass,
    host: str,
    *,
    guid: str | None = None,
    manual_port: int | None = None,
    timeout_s: float = MDNS_DISCOVERY_TIMEOUT_S,
    exclude_ports: Iterable[int] = (),
) -> tuple[int, str]:
    """Resolve the TV's Wireless debugging port via mDNS or explicit manual fallback.

    Returns (port, source) where source is "mdns" or "manual".
    When manual_port is provided, checks the mDNS cache without waiting so setups without
    mDNS (Docker bridge / separate subnets) connect immediately without a discovery delay.
    """
    excluded = frozenset(p for p in exclude_ports if isinstance(p, int) and not isinstance(p, bool))
    valid_manual = (
        manual_port
        if (
            isinstance(manual_port, int)
            and not isinstance(manual_port, bool)
            and 1 <= manual_port <= 65535
            and manual_port not in excluded
        )
        else None
    )
    discovered = await async_discover_wireless_port(
        hass,
        host,
        guid=guid,
        timeout_s=timeout_s,
        cache_only=valid_manual is not None,
        exclude_ports=excluded,
    )
    if discovered is not None:
        return discovered, "mdns"
    if valid_manual is not None:
        return valid_manual, "manual"
    raise AdbUpdateError(
        "adb_wireless_not_found",
        f"Could not find Wireless debugging for {host} over mDNS. Confirm Wireless debugging is turned on "
        "on the TV (Android requires Wi-Fi and may turn it off after a restart or Wi-Fi change), or enter "
        "the current Wireless debugging port manually.",
    )


# ---- STLS TLS 1.3 ADB transport ----


def _make_stls_transport_class():
    from adb_shell.exceptions import TcpTimeoutException
    from adb_shell.transport.tcp_transport_async import TcpTransportAsync

    class StlsTcpTransportAsync(TcpTransportAsync):
        """TcpTransportAsync upgraded in-place to TLS 1.3 after ADB's A_STLS handshake."""

        def __init__(self, host: str, port: int, ssl_ctx: ssl.SSLContext) -> None:
            super().__init__(host, port)
            self._ssl_ctx = ssl_ctx

        async def connect(self, transport_timeout_s):
            try:
                await super().connect(transport_timeout_s)
            except TcpTimeoutException:
                raise TcpTimeoutException("Wireless ADB connection timed out") from None
            probe_when_quiet(getattr(self, "_writer", None))

        async def upgrade_to_tls(self, timeout_s: float) -> None:
            if self._writer is None:
                raise AdbConnectionClosed("ADB connection closed")
            await self._writer.start_tls(
                self._ssl_ctx,
                ssl_handshake_timeout=timeout_s,
                ssl_shutdown_timeout=TLS_SHUTDOWN_TIMEOUT_S,
            )

        async def bulk_read(self, numbytes, transport_timeout_s):
            try:
                data = await super().bulk_read(numbytes, transport_timeout_s)
            except TcpTimeoutException:
                raise TcpTimeoutException("Wireless ADB read timed out") from None
            if numbytes > 0 and not data:
                raise AdbConnectionClosed("ADB connection closed")
            return data

        async def bulk_write(self, data, transport_timeout_s):
            try:
                return await super().bulk_write(data, transport_timeout_s)
            except TcpTimeoutException:
                raise TcpTimeoutException("Wireless ADB write timed out") from None

        async def close(self):
            writer = self._writer
            self._reader = None
            self._writer = None
            if writer:
                with suppress(OSError, ssl.SSLError, RuntimeError, TimeoutError, asyncio.TimeoutError):
                    writer.close()
                    async with asyncio.timeout(TLS_SHUTDOWN_TIMEOUT_S + 0.5):
                        await writer.wait_closed()

    return StlsTcpTransportAsync


_STLS_TRANSPORT_CLS = None


def StlsTcpTransportAsync(host: str, port: int, ssl_ctx: ssl.SSLContext):
    """Construct an StlsTcpTransportAsync (lazily importing adb_shell on first use)."""
    global _STLS_TRANSPORT_CLS
    if _STLS_TRANSPORT_CLS is None:
        _STLS_TRANSPORT_CLS = _make_stls_transport_class()
    return _STLS_TRANSPORT_CLS(host, port, ssl_ctx)


async def _read_exact_transport(transport, n: int, timeout_s: float) -> bytes:
    buf = bytearray()
    while len(buf) < n:
        chunk = await transport.bulk_read(n - len(buf), timeout_s)
        if not chunk:
            raise AdbConnectionClosed("ADB connection closed")
        buf.extend(chunk)
    return bytes(buf)


def _is_tls_auth_error(exc: ssl.SSLError) -> bool:
    msg = str(exc).lower()
    if "wrong version" in msg or "unsupported protocol" in msg or "protocol version" in msg:
        return False
    return any(marker in msg for marker in _TLS_AUTH_ERROR_MARKERS)


async def async_connect_stls(
    hass,
    host: str,
    port: int,
    key_path: str,
    *,
    transport_timeout_s: float = 10.0,
    read_timeout_s: float = 15.0,
    device_factory=None,
):
    """Open an ADB-over-TLS 1.3 (STLS) connection and return a ready AdbDeviceAsync.

    Fails closed if the peer does not respond with A_STLS (never downgrades to plaintext ADB).
    Never interpolates the wireless port or raw transport errors into raised messages.
    """
    from adb_shell import constants
    from adb_shell.adb_device_async import AdbDeviceAsync
    from adb_shell.adb_message import AdbMessage

    transport = None
    try:
        ssl_ctx = await _run_sync(hass, _build_stls_ssl_context_sync, key_path)
        transport = StlsTcpTransportAsync(host, port, ssl_ctx)
        dev = (
            device_factory(transport)
            if device_factory is not None
            else AdbDeviceAsync(transport, banner=b"herald")
        )
        await transport.connect(transport_timeout_s)
        banner = b"host::herald\x00"
        cnxn = AdbMessage(constants.CNXN, constants.VERSION, constants.MAX_ADB_DATA, banner)
        await transport.bulk_write(cnxn.pack(), transport_timeout_s)
        await transport.bulk_write(banner, transport_timeout_s)

        hdr = await _read_exact_transport(transport, 24, read_timeout_s)
        cmd, _arg0, _arg1, _data_len, _data_chk, magic = struct.unpack("<6I", hdr)
        if (cmd ^ 0xFFFFFFFF) != magic:
            raise AdbUpdateError(
                "adb_connect_failed",
                f"Invalid Wireless ADB header received from {host}.",
            )
        if cmd != A_STLS:
            raise AdbUpdateError(
                "adb_connect_failed",
                f"ADB service on {host} did not negotiate Wireless debugging TLS (STLS). "
                "Switch to classic network debugging if this TV uses port 5555.",
            )

        stls_pkt = struct.pack("<6I", A_STLS, A_STLS_VERSION, 0, 0, 0, A_STLS ^ 0xFFFFFFFF)
        await transport.bulk_write(stls_pkt, transport_timeout_s)
        await transport.upgrade_to_tls(transport_timeout_s)

        hdr = await _read_exact_transport(transport, 24, read_timeout_s)
        cmd, _arg0, maxdata, data_len, _data_chk, magic = struct.unpack("<6I", hdr)
        if (cmd ^ 0xFFFFFFFF) != magic or data_len > _MAX_CNXN_BANNER_BYTES:
            raise AdbUpdateError(
                "adb_connect_failed",
                f"Invalid encrypted Wireless ADB header received from {host}.",
            )
        if data_len:
            await _read_exact_transport(transport, data_len, read_timeout_s)
        if cmd != constants.ID_TO_WIRE[constants.CNXN]:
            raise AdbUpdateError(
                "adb_auth_required",
                "TV did not authorize the Wireless debugging connection. Pair Herald with the TV again under Wireless debugging.",
            )

        dev._available = True
        dev._maxdata = maxdata if maxdata > 0 else constants.MAX_PUSH_DATA
        if hasattr(dev, "_io_manager") and hasattr(dev._io_manager, "_packet_store"):
            dev._io_manager._packet_store.clear_all()
        return dev
    except asyncio.CancelledError:
        if transport is not None:
            await transport.close()
        raise
    except AdbUpdateError:
        if transport is not None:
            await transport.close()
        raise
    except AdbConnectionClosed as exc:
        if transport is not None:
            await transport.close()
        raise AdbUpdateError(
            "adb_connect_failed",
            f"Could not connect to Wireless ADB on {host}: ADB connection closed",
        ) from exc
    except ssl.SSLError as exc:
        if transport is not None:
            await transport.close()
        if _is_tls_auth_error(exc):
            raise AdbUpdateError(
                "adb_auth_required",
                "TV rejected the Wireless debugging key. Pair Herald with the TV again under Wireless debugging.",
            ) from None
        raise AdbUpdateError(
            "adb_connect_failed",
            f"Wireless ADB TLS handshake failed on {host}.",
        ) from None
    except (TimeoutError, asyncio.TimeoutError):
        if transport is not None:
            await transport.close()
        raise AdbUpdateError(
            "adb_connect_failed",
            f"Timed out connecting to Wireless ADB on {host}.",
        ) from None
    except Exception as exc:
        if transport is not None:
            await transport.close()
        if type(exc).__name__ == "TcpTimeoutException":
            raise AdbUpdateError(
                "adb_connect_failed",
                f"Timed out connecting to Wireless ADB on {host}.",
            ) from None
        raise AdbUpdateError(
            "adb_connect_failed",
            f"Could not connect to Wireless ADB on {host}. Check that Wireless debugging is turned on.",
        ) from None
