"""Offline end-to-end tests for Android 11+ Wireless debugging (SPAKE25519 pairing, mDNS, STLS TLS 1.3).

Uses real pyOpenSSL TLS 1.3 pairing servers, real stdlib ssl STLS ADB daemons over loopback TCP,
real adb-shell, real zeroconf DNSCache records, and the native Home Assistant harness.
"""

from __future__ import annotations

import asyncio
import datetime
import ipaddress
import json
from pathlib import Path
import socket
import ssl
import struct
import tempfile
import threading
import time
from types import SimpleNamespace
from unittest.mock import AsyncMock, patch

from cryptography import x509
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import rsa
from cryptography.x509.oid import NameOID
from OpenSSL import SSL as OSSL, crypto as ocrypto
from zeroconf import DNSAddress, DNSCache, DNSPointer, DNSService, ServiceStateChange
from zeroconf.const import _CLASS_IN, _TYPE_A, _TYPE_AAAA, _TYPE_PTR, _TYPE_SRV

from fake_herald import pair, run, until

CMD = {
    n: int.from_bytes(n.encode(), "little")
    for n in ("CNXN", "STLS", "AUTH", "OPEN", "OKAY", "WRTE", "CLSE")
}
NAME = {v: k for k, v in CMD.items()}

CAPS = b"""add device 1: /dev/input/event2
  name:     "WirelessRemote"
  events:
    KEY (0001): KEY_UP KEY_LEFT KEY_RIGHT KEY_DOWN KEY_BACK KEY_MENU KEY_INFO
"""


def _make_server_rsa_cert():
    priv = rsa.generate_private_key(public_exponent=65537, key_size=2048)
    priv_pem = priv.private_bytes(
        serialization.Encoding.PEM,
        serialization.PrivateFormat.PKCS8,
        serialization.NoEncryption(),
    )
    name = x509.Name([x509.NameAttribute(NameOID.COMMON_NAME, "fake-adbd")])
    now = datetime.datetime.now(datetime.timezone.utc)
    cert = (
        x509.CertificateBuilder()
        .subject_name(name)
        .issuer_name(name)
        .public_key(priv.public_key())
        .serial_number(x509.random_serial_number())
        .not_valid_before(now - datetime.timedelta(minutes=5))
        .not_valid_after(now + datetime.timedelta(days=1))
        .sign(priv, hashes.SHA256())
    )
    return cert.public_bytes(serialization.Encoding.PEM), priv_pem


def _adb_packet(cmd: str, a: int, b: int, data: bytes = b"") -> bytes:
    w = CMD[cmd]
    return struct.pack("<6I", w, a, b, len(data), sum(data) & 0xFFFFFFFF, w ^ 0xFFFFFFFF) + data


def _recv_exact(sock, n: int) -> bytes:
    buf = bytearray()
    while len(buf) < n:
        chunk = sock.recv(n - len(buf))
        if not chunk:
            raise EOFError("peer closed")
        buf.extend(chunk)
    return bytes(buf)


def _recv_adb(sock):
    cmd, a, b, n, _, _ = struct.unpack("<6I", _recv_exact(sock, 24))
    return NAME[cmd], a, b, _recv_exact(sock, n) if n else b""


class FakePairingServer:
    """Real loopback TLS 1.3 + BoringSSL SPAKE25519 + AES-128-GCM ADB pairing server."""

    def __init__(self, code: str, guid: str) -> None:
        self.code = code
        self.guid = guid
        self.received_pubkeys: list[str] = []
        self.send_malformed_header = False
        self.hang_after_handshake = False
        self._cert_pem, self._priv_pem = _make_server_rsa_cert()
        self._server: asyncio.Server | None = None
        self.port: int = 0

    async def start(self) -> None:
        self._server = await asyncio.start_server(self._handle, "127.0.0.1", 0)
        self.port = self._server.sockets[0].getsockname()[1]

    async def close(self) -> None:
        if self._server is not None:
            self._server.close()
            await self._server.wait_closed()

    async def _handle(self, reader: asyncio.StreamReader, writer: asyncio.StreamWriter) -> None:
        from custom_components.herald import adb_tls

        ctx = OSSL.Context(OSSL.TLS_SERVER_METHOD)
        ctx.set_min_proto_version(OSSL.TLS1_3_VERSION)
        ctx.set_max_proto_version(OSSL.TLS1_3_VERSION)
        ctx.use_certificate(ocrypto.load_certificate(ocrypto.FILETYPE_PEM, self._cert_pem))
        ctx.use_privatekey(ocrypto.load_privatekey(ocrypto.FILETYPE_PEM, self._priv_pem))
        ctx.set_verify(OSSL.VERIFY_NONE, lambda *args: True)

        tls = adb_tls.AsyncBioTls(ctx, reader, writer, server=True)
        try:
            await tls.handshake()
            if self.hang_after_handshake:
                await asyncio.sleep(10)
                return
            ekm = tls.conn.export_keying_material(b"adb-label\x00", 64, None)
            spake = adb_tls.Spake25519(self.code.encode("ascii") + ekm, role="server")

            ver, ptype, plen = struct.unpack(">BBI", await tls.read_exact(6))
            assert ver == 1 and ptype == 0 and 0 < plen <= 16384
            client_msg = await tls.read_exact(plen)

            if self.send_malformed_header:
                await tls.write_all(struct.pack(">BBI", 9, 99, 4) + b"bad!")
                return

            await tls.write_all(struct.pack(">BBI", 1, 0, len(spake.message)) + spake.message)
            km = spake.process_message(client_msg)
            aead = adb_tls.derive_pairing_aead(km)

            ver, ptype, plen = struct.unpack(">BBI", await tls.read_exact(6))
            assert ver == 1 and ptype == 1 and 0 < plen <= 16384
            client_enc = await tls.read_exact(plen)
            nonce0 = struct.pack("<Q", 0) + b"\x00\x00\x00\x00"
            plain = aead.decrypt(nonce0, client_enc, b"")
            assert len(plain) == 8192 and plain[0] == 0
            pubkey = plain[1:].split(b"\x00", 1)[0].decode("ascii")
            self.received_pubkeys.append(pubkey)

            guid_bytes = self.guid.encode("ascii") + b"\x00"
            reply = bytes([1]) + guid_bytes + bytes(8191 - len(guid_bytes))
            enc_reply = aead.encrypt(nonce0, reply, b"")
            await tls.write_all(struct.pack(">BBI", 1, 1, len(enc_reply)) + enc_reply)
        except Exception:
            pass
        finally:
            await tls.close()


class FakeStlsDaemon:
    """Real loopback STLS + TLS 1.3 ADB daemon supporting shell, streaming_shell, and push."""

    def __init__(self) -> None:
        self._cert_pem, self._priv_pem = _make_server_rsa_cert()
        self._tmp = tempfile.TemporaryDirectory(prefix="herald-stls-srv-")
        cf = Path(self._tmp.name) / "srv.crt"
        kf = Path(self._tmp.name) / "srv.key"
        cf.write_bytes(self._cert_pem)
        kf.write_bytes(self._priv_pem)
        self._cert_file = str(cf)
        self._key_file = str(kf)

        self.reject_cert_count = 0
        self.always_reject_cert = False
        self.downgrade_to_plaintext = False
        self.downgrade_command = "AUTH"
        self.tls12_only = False
        self.hang_after_tls = False
        self.hang_on_shell = False
        self.silent_close = False
        self.close_after_okay = False
        self.on_cert_rejected = None
        self.commands: list[str] = []
        self.pushed: dict[str, bytes] = {}
        self.stream = None
        self.stream_ready = threading.Event()
        self.accessibility_services = ""
        self._silent_release = threading.Event()

        self._listener = socket.create_server(("127.0.0.1", 0))
        self.port = self._listener.getsockname()[1]
        self._thread = threading.Thread(target=self._serve, daemon=True)
        self._thread.start()

    def close(self) -> None:
        self._silent_release.set()
        try:
            self._listener.shutdown(socket.SHUT_RDWR)
        except OSError:
            pass
        self._listener.close()
        self._tmp.cleanup()

    def _make_ssl_ctx(self, reject: bool) -> ssl.SSLContext:
        ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
        if self.tls12_only:
            ctx.minimum_version = ssl.TLSVersion.TLSv1_2
            ctx.maximum_version = ssl.TLSVersion.TLSv1_2
        else:
            ctx.minimum_version = ssl.TLSVersion.TLSv1_3
            ctx.maximum_version = ssl.TLSVersion.TLSv1_3
        ctx.load_cert_chain(certfile=self._cert_file, keyfile=self._key_file)
        if reject:
            # CERT_REQUIRED with empty verify locations causes TLS 1.3 post-handshake certificate_unknown alert.
            ctx.verify_mode = ssl.CERT_REQUIRED
        else:
            ctx.verify_mode = ssl.CERT_NONE
        return ctx

    def _serve(self) -> None:
        while True:
            try:
                sock, _ = self._listener.accept()
            except OSError:
                return
            threading.Thread(target=self._handle_conn, args=(sock,), daemon=True).start()

    def _handle_conn(self, sock: socket.socket) -> None:
        conn = sock
        try:
            cmd, _a, _b, _data = _recv_adb(conn)
            if cmd != "CNXN":
                return
            if self.downgrade_to_plaintext:
                if self.downgrade_command == "CNXN":
                    conn.sendall(_adb_packet("CNXN", 0x01000000, 1048576, b"device::plain=1;\0"))
                else:
                    conn.sendall(_adb_packet("AUTH", 1, 0, b"\x05" * 20))
                return
            conn.sendall(_adb_packet("STLS", 0x01000000, 0))
            cmd, _a, _b, _data = _recv_adb(conn)
            if cmd != "STLS":
                return
            reject = self.always_reject_cert
            if not reject and self.reject_cert_count > 0:
                self.reject_cert_count -= 1
                reject = True
            try:
                tls_sock = self._make_ssl_ctx(reject).wrap_socket(conn, server_side=True)
            except (OSError, ssl.SSLError):
                if reject and callable(self.on_cert_rejected):
                    self.on_cert_rejected()
                raise
            conn = tls_sock
            if self.hang_after_tls:
                self._silent_release.wait(timeout=10.0)
                return
            conn.sendall(_adb_packet("CNXN", 0x01000000, 1048576, b"device::ro.product.name=wireless_tv;\0"))
            self._serve_adb(conn)
        except (EOFError, OSError, ssl.SSLError):
            pass
        finally:
            try:
                conn.close()
            except OSError:
                pass

    def _serve_adb(self, conn) -> None:
        sync_streams: dict[int, bytearray] = {}
        while True:
            cmd, local, _remote, data = _recv_adb(conn)
            if cmd == "OPEN":
                target = data.rstrip(b"\x00").decode("utf-8", "replace")
                conn.sendall(_adb_packet("OKAY", 9, local))
                if self.close_after_okay:
                    conn.close()
                    return
                if target == "sync:":
                    sync_streams[local] = bytearray()
                    continue
                if target.startswith("shell:"):
                    shell_cmd = target[len("shell:"):]
                    self.commands.append(shell_cmd)
                    if self.hang_on_shell:
                        self._silent_release.wait(timeout=10.0)
                        return
                    if "UNSUPPORTED" in shell_cmd and "getevent -ql" in shell_cmd:
                        conn.sendall(_adb_packet("WRTE", 9, local, b"event2 KEY_INFO\n"))
                        _recv_adb(conn)
                        conn.sendall(_adb_packet("CLSE", 9, local))
                        continue
                    if "getevent -ql" in shell_cmd:
                        self.stream = (conn, local)
                        self.stream_ready.set()
                        continue
                    reply = self._run_shell(shell_cmd)
                    if reply:
                        conn.sendall(_adb_packet("WRTE", 9, local, reply.encode("utf-8")))
                        _recv_adb(conn)
                    conn.sendall(_adb_packet("CLSE", 9, local))
                    if self.silent_close:
                        # Hold TCP socket open without replying to TLS close_notify.
                        self._silent_release.wait(timeout=10.0)
                        return
            elif cmd == "WRTE" and local in sync_streams:
                conn.sendall(_adb_packet("OKAY", 9, local))
                buf = sync_streams[local]
                buf.extend(data)
                if self._process_sync(conn, local, buf):
                    sync_streams.pop(local, None)
            elif cmd == "CLSE":
                sync_streams.pop(local, None)
                conn.sendall(_adb_packet("CLSE", 9, local))

    def _process_sync(self, conn, local: int, buf: bytearray) -> bool:
        pos = 0
        dest = None
        payload = bytearray()
        while pos + 8 <= len(buf):
            tag = bytes(buf[pos : pos + 4])
            length = struct.unpack_from("<I", buf, pos + 4)[0]
            if tag == b"SEND":
                if pos + 8 + length > len(buf):
                    return False
                dest = bytes(buf[pos + 8 : pos + 8 + length]).decode("utf-8").split(",", 1)[0]
                pos += 8 + length
            elif tag == b"DATA":
                if pos + 8 + length > len(buf):
                    return False
                payload.extend(buf[pos + 8 : pos + 8 + length])
                pos += 8 + length
            elif tag == b"DONE":
                if dest is not None:
                    self.pushed[dest] = bytes(payload)
                conn.sendall(_adb_packet("WRTE", 9, local, b"OKAY" + struct.pack("<I", 0)))
                return True
            else:
                return False
        return False

    def _run_shell(self, cmd: str) -> str:
        if "pm path co.tbrkr.herald" in cmd:
            return "package:/data/app/co.tbrkr.herald/base.apk\n"
        if "getevent -lp" in cmd:
            return CAPS.decode("utf-8")
        if "ENABLE_RECEIVING" in cmd:
            return "Broadcasting: Intent\nBroadcast completed: result=-1\n"
        if "appops get --user 0 co.tbrkr.herald SYSTEM_ALERT_WINDOW" in cmd:
            return "SYSTEM_ALERT_WINDOW: allow\n"
        if "appops get --user 0 co.tbrkr.herald GET_USAGE_STATS" in cmd:
            return "GET_USAGE_STATS: allow\n"
        if "enabled_notification_listeners" in cmd:
            return "co.tbrkr.herald/co.tbrkr.herald.TvStateNotificationListener\n"
        if "settings get secure enabled_accessibility_services" in cmd:
            return self.accessibility_services + "\n"
        if "settings put secure enabled_accessibility_services" in cmd:
            self.accessibility_services = "co.tbrkr.herald/co.tbrkr.herald.MonitorShortcut"
            return ""
        if "dumpsys power" in cmd:
            return (
                "  mWakefulness=Awake\n"
                "  mLastWakeTime=50000 (1000 ms ago)\n"
                "  mLastUserActivityTime=50500 (500 ms ago)\n"
            )
        if cmd.startswith("echo "):
            return cmd[5:] + "\n"
        return ""

    def press_info(self) -> None:
        assert self.stream is not None
        conn, local = self.stream
        conn.sendall(_adb_packet("WRTE", 9, local, b"KEY_INFO DOWN\nKEY_INFO UP\n"))


class FakeAsyncZeroconf:
    """In-memory AsyncZeroconf backed by a real zeroconf.DNSCache (zero multicast sockets)."""

    def __init__(self) -> None:
        self.cache = DNSCache()
        self.zeroconf = SimpleNamespace(cache=self.cache)
        self.active_queries: list[tuple[str, str]] = []
        self._active_infos: dict[str, object] = {}
        self.active_side_effect = None

    def clear(self) -> None:
        self.cache = DNSCache()
        self.zeroconf.cache = self.cache
        self._active_infos.clear()
        self.active_queries.clear()
        self.active_side_effect = None

    def add_cached(
        self,
        guid: str,
        ip: str,
        port: int,
        *,
        server_host: str | None = None,
        raw_full_name: str | None = None,
    ) -> None:
        svc_type = "_adb-tls-connect._tcp.local."
        full_name = raw_full_name or f"{guid}.{svc_type}"
        host = server_host or f"{guid}.local."
        now = time.time() * 1000.0
        addr = ipaddress.ip_address(ip.split("%", 1)[0])
        rtype = _TYPE_AAAA if addr.version == 6 else _TYPE_A
        self.cache.async_add_records(
            [
                DNSPointer(svc_type, _TYPE_PTR, _CLASS_IN, 120, full_name, created=now),
                DNSService(full_name, _TYPE_SRV, _CLASS_IN, 120, 0, 0, port, host, created=now),
                DNSAddress(
                    host,
                    rtype,
                    _CLASS_IN,
                    120,
                    addr.packed,
                    created=now,
                ),
            ]
        )

    def set_active_response(self, guid: str, ip: str, port: int, *, raw_full_name: str | None = None) -> None:
        svc_type = "_adb-tls-connect._tcp.local."
        full_name = raw_full_name or f"{guid}.{svc_type}"
        self._active_infos[full_name.lower()] = SimpleNamespace(
            name=full_name,
            port=port,
            parsed_scoped_addresses=lambda ip=ip: [ip],
        )

    async def async_get_service_info(self, type_: str, name: str, timeout: int = 3000):
        self.active_queries.append((type_, name))
        if callable(self.active_side_effect):
            self.active_side_effect(type_, name)
        return self._active_infos.get(name.lower())


async def exercise(hass, east, west, root):
    from custom_components.herald import (
        adb_remote,
        adb_tls,
        adb_updater,
        diagnostics,
        repairs,
        tv_power,
        update as herald_update,
    )
    from custom_components.herald.const import DOMAIN
    from homeassistant.helpers import issue_registry as ir

    # ---- 1. SPAKE25519 deterministic vector, small-order rejection, private-only & mismatched keys ----
    c_vec = adb_tls.Spake25519(b"592781" + b"\x42" * 64, role="client", _private_scalar=12345)
    s_vec = adb_tls.Spake25519(b"592781" + b"\x42" * 64, role="server", _private_scalar=67890)
    assert c_vec.message.hex() == "1726f61ef8c1153abf7de5e95641b8e36fb3aa9d1bb2ce92ef0603b87a573726"
    assert s_vec.message.hex() == "98b14266df18780b77611c34cd0a2cc25f9fd24083485e870766e5a62e4d43a0"
    vec_key = c_vec.process_message(s_vec.message)
    assert vec_key == s_vec.process_message(c_vec.message)
    assert vec_key.hex().startswith("eb460e630fbb584d549394b1e465093f")

    # Malformed encodings and small-order attack points (peer_mask + torsion Q) must be rejected
    bad_client = adb_tls.Spake25519(b"592781" + b"\x42" * 64, role="client")
    peer_mask = adb_tls._ed_scalarmult(adb_tls._N_EXT, bad_client._password_scalar)
    torsion_pts = (
        (0, 1, 1, 0),
        adb_tls._ed_decode(bytes(32)),
        adb_tls._ed_decode(b"\xec" + b"\xff" * 30 + b"\x7f"),
    )
    bad_msgs = [
        b"\x00" * 31,
        b"\xff" * 32,
        b"\x01" + bytes(30) + b"\x80",
        *[adb_tls._ed_encode(adb_tls._ed_add(peer_mask, q)) for q in torsion_pts],
    ]
    for bad_pt in bad_msgs:
        try:
            bad_client.process_message(bad_pt)
        except ValueError:
            pass
        else:
            raise AssertionError(f"SPAKE25519 must reject invalid/small-order point {bad_pt.hex()}")

    c1 = adb_tls.Spake25519(b"123456" + b"\x42" * 64, role="client")
    s1 = adb_tls.Spake25519(b"123456" + b"\x42" * 64, role="server")
    assert len(c1.message) == 32 and len(s1.message) == 32
    assert c1.process_message(s1.message) == s1.process_message(c1.message)

    c_bad = adb_tls.Spake25519(b"000000" + b"\x42" * 64, role="client")
    assert c_bad.process_message(s1.message) != s1.process_message(c_bad.message)

    # Huge digit-only port strings must fail cleanly without ValueError
    assert adb_updater.parse_optional_port("9" * 5000) is None
    assert adb_updater.parse_optional_port("65536") is None
    assert adb_updater.parse_optional_port("5555") == 5555

    key_path, default_fp = await adb_updater.ensure_adb_key(hass)
    pub_from_file = adb_tls.encode_adb_public_key(key_path)
    with tempfile.TemporaryDirectory(dir=hass.config.config_dir) as td:
        solo_key = Path(td) / "solo_adbkey"
        orig_bytes = Path(key_path).read_bytes()
        solo_key.write_bytes(orig_bytes)
        pub_derived = adb_tls.encode_adb_public_key(solo_key)
        assert pub_derived.split()[0] == pub_from_file.split()[0], "derived RSAPublicKey must match keygen .pub"

        # good-test: wireless ensure_adb_key(require_pub=False) accepts private-only key without regenerating it.
        ensured_path, ensured_fp = await adb_updater.ensure_adb_key(hass, str(solo_key), require_pub=False)
        assert ensured_path == str(solo_key) and ensured_fp == default_fp
        assert solo_key.read_bytes() == orig_bytes
        assert await adb_updater.read_existing_key_fingerprint(hass, str(solo_key)) == default_fp

        # Mismatched .pub sidecar must be rejected rather than pairing the wrong public key
        other_priv = rsa.generate_private_key(public_exponent=65537, key_size=2048)
        other_path = Path(td) / "other_adbkey"
        other_path.write_bytes(
            other_priv.private_bytes(
                serialization.Encoding.PEM,
                serialization.PrivateFormat.PKCS8,
                serialization.NoEncryption(),
            )
        )
        mismatched_pub = adb_tls.encode_adb_public_key(other_path)
        Path(f"{solo_key}.pub").write_text(mismatched_pub + "\n", encoding="utf-8")
        try:
            await adb_updater.ensure_adb_key(hass, str(solo_key), require_pub=False)
        except adb_updater.AdbUpdateError as exc:
            assert exc.code == "invalid_adb_key", exc.code
        else:
            raise AssertionError("mismatched .pub sidecar must raise invalid_adb_key")
        Path(f"{solo_key}.pub").unlink()

        # Non-2048-bit RSA key must be rejected
        small_priv = rsa.generate_private_key(public_exponent=65537, key_size=1024)
        small_path = Path(td) / "small_adbkey"
        small_path.write_bytes(
            small_priv.private_bytes(
                serialization.Encoding.PEM,
                serialization.PrivateFormat.PKCS8,
                serialization.NoEncryption(),
            )
        )
        try:
            await adb_updater.ensure_adb_key(hass, str(small_path), require_pub=False)
        except adb_updater.AdbUpdateError as exc:
            assert exc.code == "invalid_adb_key", exc.code
        else:
            raise AssertionError("1024-bit RSA key must raise invalid_adb_key")
    print("PASS BoringSSL SPAKE25519 vectors/rejection, port bounds, private-only & mismatched key checks")

    # ---- 2. Real loopback TLS 1.3 + SPAKE25519 wireless pairing ----
    pairing_code = "654321"
    test_guid = "adb-TESTGUID-001"
    pair_srv = FakePairingServer(pairing_code, test_guid)
    await pair_srv.start()
    try:
        guid = await adb_updater.async_pair_wireless_adb(
            hass, "127.0.0.1", pair_srv.port, pairing_code, key_path
        )
        assert guid == test_guid
        assert pair_srv.received_pubkeys and pair_srv.received_pubkeys[-1].split()[0] == pub_from_file.split()[0]

        # Wrong 6-digit code -> adb_pair_failed, never leaks code.
        wrong_code = "999888"
        try:
            await adb_updater.async_pair_wireless_adb(
                hass, "127.0.0.1", pair_srv.port, wrong_code, key_path
            )
        except adb_updater.AdbUpdateError as exc:
            assert exc.code == "adb_pair_failed", exc.code
            assert wrong_code not in exc.message and pairing_code not in exc.message
        else:
            raise AssertionError("wrong pairing code must fail")

        # Invalid code format (including Unicode digits) -> adb_pair_invalid_code, never echoes input.
        for bad_input in ("secret-not-6", "\u0661\u0662\u0663\u0664\u0665\u0666"):
            try:
                await adb_updater.async_pair_wireless_adb(
                    hass, "127.0.0.1", pair_srv.port, bad_input, key_path
                )
            except adb_updater.AdbUpdateError as exc:
                assert exc.code == "adb_pair_invalid_code", exc.code
                assert bad_input not in exc.message
            else:
                raise AssertionError(f"invalid pairing code format must fail: {bad_input!r}")

        # good-test: refused pairing port raises adb_pair_failed and never leaks the pairing port.
        closed_pair_sock = socket.create_server(("127.0.0.1", 0))
        closed_pair_port = closed_pair_sock.getsockname()[1]
        closed_pair_sock.close()
        try:
            await adb_updater.async_pair_wireless_adb(
                hass, "127.0.0.1", closed_pair_port, pairing_code, key_path
            )
        except adb_updater.AdbUpdateError as exc:
            assert exc.code == "adb_pair_failed", exc.code
            assert str(closed_pair_port) not in exc.message and str(closed_pair_port) not in str(exc)
        else:
            raise AssertionError("refused pairing port must fail with adb_pair_failed")

        # Malformed pairing frame -> adb_pair_failed without leaking port or code.
        pair_srv.send_malformed_header = True
        try:
            await adb_updater.async_pair_wireless_adb(
                hass, "127.0.0.1", pair_srv.port, pairing_code, key_path
            )
        except adb_updater.AdbUpdateError as exc:
            assert exc.code == "adb_pair_failed", exc.code
            assert str(pair_srv.port) not in exc.message and pairing_code not in exc.message
        else:
            raise AssertionError("malformed pairing header must raise adb_pair_failed")
        finally:
            pair_srv.send_malformed_header = False

        # Cancellation during pairing exits promptly without hanging.
        pair_srv.hang_after_handshake = True
        try:
            pair_task = asyncio.create_task(
                adb_updater.async_pair_wireless_adb(
                    hass, "127.0.0.1", pair_srv.port, pairing_code, key_path, timeout_s=5.0
                )
            )
            await asyncio.sleep(0.05)
            pair_task.cancel()
            try:
                await pair_task
            except asyncio.CancelledError:
                pass
            else:
                raise AssertionError("cancelled pairing task must raise CancelledError")
        finally:
            pair_srv.hang_after_handshake = False
        print("PASS wireless TLS 1.3 + SPAKE25519 pairing (success, wrong/unicode code, refusal/port redaction, malformed frame, cancel)")

        # ---- 3. mDNS discovery pinning + manual port fallback ----
        fake_zc = FakeAsyncZeroconf()
        with patch.object(adb_tls, "_get_async_zeroconf", AsyncMock(return_value=fake_zc)):
            # good-test: zeroconf load_from_cache returns False without TXT even when SRV+A populated.
            fake_zc.add_cached(test_guid, "127.0.0.1", 41235)
            assert await adb_tls.async_discover_wireless_port(hass, "127.0.0.1", guid=test_guid) == 41235

            # Matching GUID + wrong IP -> rejected
            fake_zc.clear()
            fake_zc.add_cached(test_guid, "192.0.2.99", 41235)
            assert await adb_tls.async_discover_wireless_port(
                hass, "127.0.0.1", guid=test_guid, timeout_s=0.2
            ) is None

            # Wrong GUID + matching IP -> rejected when GUID pinned
            fake_zc.clear()
            fake_zc.add_cached("adb-OTHER-999", "127.0.0.1", 41236)
            assert await adb_tls.async_discover_wireless_port(
                hass, "127.0.0.1", guid=test_guid, timeout_s=0.2
            ) is None

            # Unpinned unique IP match -> accepted
            assert await adb_tls.async_discover_wireless_port(
                hass, "127.0.0.1", guid=None, cache_only=True
            ) == 41236

            # Unpinned ambiguous IP (two distinct instances, even on the SAME port) -> rejected
            fake_zc.clear()
            fake_zc.add_cached("adb-FIRST-111", "127.0.0.1", 41236)
            fake_zc.add_cached("adb-SECOND-222", "127.0.0.1", 41236)
            assert await adb_tls.async_discover_wireless_port(
                hass, "127.0.0.1", guid=None, cache_only=True
            ) is None

            # Auto-renamed <guid> (2) service with matching IP -> accepted; wrong IP -> rejected
            fake_zc.clear()
            fake_zc.add_cached(
                test_guid,
                "127.0.0.1",
                41299,
                raw_full_name=f"{test_guid} (2)._adb-tls-connect._tcp.local.",
            )
            assert await adb_tls.async_discover_wireless_port(
                hass, "127.0.0.1", guid=test_guid, cache_only=True
            ) == 41299
            assert await adb_tls.async_discover_wireless_port(
                hass, "192.0.2.55", guid=test_guid, cache_only=True
            ) is None

            # exclude_ports skips dead cached port
            assert await adb_tls.async_discover_wireless_port(
                hass, "127.0.0.1", guid=test_guid, cache_only=True, exclude_ports={41299}
            ) is None

            # Malformed >63-byte DNS label in cache does not crash discovery
            fake_zc.clear()
            bad_label = "a" * 70
            fake_zc.add_cached(
                "good",
                "127.0.0.1",
                41288,
                raw_full_name=f"{bad_label}._adb-tls-connect._tcp.local.",
            )
            fake_zc.add_cached(test_guid, "127.0.0.1", 41289)
            assert await adb_tls.async_discover_wireless_port(
                hass, "127.0.0.1", guid=None, cache_only=True
            ) == 41289

            # IPv6 link-local scope isolation (fe80::1%eth0 != fe80::1%eth1)
            assert adb_tls._normalize_ip("fe80::1%eth0") == "fe80::1%eth0"
            assert adb_tls._normalize_ip("fe80::1%eth1") == "fe80::1%eth1"
            assert adb_tls._normalize_ip("fe80::1%eth0") != adb_tls._normalize_ip("fe80::1%eth1")
            fake_zc.clear()
            fake_zc.set_active_response(test_guid, "fe80::1%eth1", 44111)
            assert await adb_tls.async_discover_wireless_port(
                hass, "fe80::1%eth0", guid=test_guid, timeout_s=0.1
            ) is None
            fake_zc.clear()
            fake_zc.set_active_response(test_guid, "fe80::1%eth0", 44112)
            assert await adb_tls.async_discover_wireless_port(
                hass, "fe80::1%eth0", guid=test_guid, timeout_s=0.2
            ) == 44112

            # Active lookup returning None while populating TXT-less SRV+A in cache -> cache recheck hits!
            fake_zc.clear()
            fake_zc.active_side_effect = lambda _t, _n: fake_zc.add_cached(test_guid, "127.0.0.1", 44222)
            assert await adb_tls.async_discover_wireless_port(
                hass, "127.0.0.1", guid=test_guid, timeout_s=0.2
            ) == 44222

            # AsyncServiceBrowser callback path (pinned auto-rename + unpinned unique)
            fake_zc.clear()
            created_browsers = []

            class FakeBrowser:
                def __init__(self, _zc, types, handlers):
                    self.handlers = handlers
                    self.cancelled = False
                    created_browsers.append(self)
                    loop = asyncio.get_running_loop()
                    renamed = f"{test_guid} (3)._adb-tls-connect._tcp.local."
                    fake_zc.set_active_response(test_guid, "127.0.0.1", 44333, raw_full_name=renamed)
                    for h in handlers:
                        loop.call_soon(h, _zc, "_adb-tls-connect._tcp.local.", renamed, ServiceStateChange.Added)

                async def async_cancel(self):
                    self.cancelled = True

            with patch("zeroconf.asyncio.AsyncServiceBrowser", FakeBrowser):
                found_port = await adb_tls.async_discover_wireless_port(
                    hass, "127.0.0.1", guid=test_guid, timeout_s=0.5
                )
            assert found_port == 44333
            assert created_browsers and created_browsers[-1].cancelled is True

            # Manual port with empty mDNS cache -> returns manual immediately with zero active queries
            fake_zc.clear()
            resolved_port, source = await adb_tls.async_resolve_wireless_port(
                hass, "127.0.0.1", guid=test_guid, manual_port=42000
            )
            assert (resolved_port, source) == (42000, "manual")
            assert fake_zc.active_queries == [], "manual port must not stall on active mDNS queries"

            # Manual port with fresh cached mDNS record -> returns mDNS immediately with zero active queries
            fake_zc.add_cached(test_guid, "127.0.0.1", 43000)
            resolved_port, source = await adb_tls.async_resolve_wireless_port(
                hass, "127.0.0.1", guid=test_guid, manual_port=42000
            )
            assert (resolved_port, source) == (43000, "mdns")
            assert fake_zc.active_queries == []

            # Active mDNS lookup when cache misses and no manual port
            fake_zc.clear()
            fake_zc.set_active_response(test_guid, "127.0.0.1", 44000)
            resolved_port, source = await adb_tls.async_resolve_wireless_port(
                hass, "127.0.0.1", guid=test_guid, manual_port=None
            )
            assert (resolved_port, source) == (44000, "mdns")
            assert len(fake_zc.active_queries) == 1

            # Neither mDNS nor manual port -> adb_wireless_not_found
            fake_zc.clear()
            try:
                await adb_tls.async_resolve_wireless_port(
                    hass, "127.0.0.1", guid=test_guid, manual_port=None, timeout_s=0.2
                )
            except adb_updater.AdbUpdateError as exc:
                assert exc.code == "adb_wireless_not_found", exc.code
            else:
                raise AssertionError("missing mDNS and manual port must raise adb_wireless_not_found")
        print("PASS mDNS pinning, same-port ambiguity, <guid>(N) rename, >63B guard, IPv6 scope, TXT-less recheck, browser")

        # ---- 4. Real STLS TLS 1.3 transport (shell, streaming_shell, push, downgrade refusal, auth retry, EOF guard) ----
        daemon = FakeStlsDaemon()
        try:
            with patch.object(adb_tls, "_get_async_zeroconf", AsyncMock(return_value=fake_zc)):
                fake_zc.clear()
                fake_zc.add_cached(test_guid, "127.0.0.1", daemon.port)

                # Keepalive hook must enable SO_KEEPALIVE on the STLS socket
                dev = await adb_updater._connect_adb(
                    hass, "127.0.0.1", 0, key_path, mode=adb_updater.ADB_MODE_WIRELESS, tls_guid=test_guid
                )
                try:
                    raw_sock = dev._io_manager._transport._writer.get_extra_info("socket")
                    assert raw_sock is not None and raw_sock.getsockopt(socket.SOL_SOCKET, socket.SO_KEEPALIVE) != 0
                    assert (await dev.shell("echo hello-tls")).strip() == "hello-tls"
                    chunks = []
                    async for chunk in dev.streaming_shell("echo stream-ok", decode=True):
                        chunks.append(chunk)
                    assert "".join(chunks).strip() == "stream-ok"
                    with tempfile.NamedTemporaryFile(delete=False) as tf:
                        tf.write(b"HERALD-WIRELESS-APK-PAYLOAD")
                        local_push = tf.name
                    try:
                        await dev.push(local_push, adb_updater.REMOTE_TMP_APK)
                    finally:
                        Path(local_push).unlink(missing_ok=True)
                    assert daemon.pushed.get(adb_updater.REMOTE_TMP_APK) == b"HERALD-WIRELESS-APK-PAYLOAD"
                finally:
                    await adb_updater._close_adb(dev)

                # Refuse plaintext downgrade in wireless mode (both AUTH and CNXN)
                for plain_cmd in ("AUTH", "CNXN"):
                    daemon.downgrade_to_plaintext = True
                    daemon.downgrade_command = plain_cmd
                    try:
                        await adb_updater._connect_adb(
                            hass, "127.0.0.1", 0, key_path, mode=adb_updater.ADB_MODE_WIRELESS, tls_port=daemon.port
                        )
                    except adb_updater.AdbUpdateError as exc:
                        assert exc.code == "adb_connect_failed" and "STLS" in exc.message, exc.message
                        assert str(daemon.port) not in exc.message
                    else:
                        raise AssertionError(f"wireless mode must refuse plaintext {plain_cmd} downgrade")
                daemon.downgrade_to_plaintext = False

                # Non-cert TLS protocol alert (TLS 1.2 peer) -> adb_connect_failed, NOT adb_auth_required
                daemon.tls12_only = True
                try:
                    await adb_updater._connect_adb(
                        hass, "127.0.0.1", 0, key_path, mode=adb_updater.ADB_MODE_WIRELESS, tls_port=daemon.port
                    )
                except adb_updater.AdbUpdateError as exc:
                    assert exc.code == "adb_connect_failed", (exc.code, exc.message)
                    assert str(daemon.port) not in exc.message
                else:
                    raise AssertionError("TLS 1.2 protocol alert must raise adb_connect_failed")
                daemon.tls12_only = False

                # Post-TLS hang / timeout -> adb_connect_failed (not adb_auth_required) and no port leak
                daemon.hang_after_tls = True
                daemon._silent_release.clear()
                try:
                    await adb_tls.async_connect_stls(
                        hass, "127.0.0.1", daemon.port, key_path, read_timeout_s=0.3
                    )
                except adb_updater.AdbUpdateError as exc:
                    assert exc.code == "adb_connect_failed", (exc.code, exc.message)
                    assert str(daemon.port) not in exc.message
                else:
                    raise AssertionError("post-TLS timeout must raise adb_connect_failed")
                finally:
                    daemon.hang_after_tls = False
                    daemon._silent_release.set()

                # good-test: closing TLS connection to a silent peer finishes in ~2s (ssl_shutdown_timeout), not 30s.
                daemon.silent_close = True
                daemon._silent_release.clear()
                dev = await adb_updater._connect_adb(
                    hass, "127.0.0.1", 0, key_path, mode=adb_updater.ADB_MODE_WIRELESS, tls_port=daemon.port
                )
                assert (await dev.shell("echo before-silent-close")).strip() == "before-silent-close"
                t_close = time.monotonic()
                await adb_updater._close_adb(dev)
                close_elapsed = time.monotonic() - t_close
                daemon.silent_close = False
                daemon._silent_release.set()
                assert close_elapsed < 4.5, f"silent TLS close stalled for {close_elapsed:.2f}s"

                # TLS cert rejection -> adb_auth_required without leaking port
                daemon.always_reject_cert = True
                try:
                    await adb_updater._connect_adb(
                        hass, "127.0.0.1", 0, key_path, mode=adb_updater.ADB_MODE_WIRELESS, tls_port=daemon.port
                    )
                except adb_updater.AdbUpdateError as exc:
                    assert exc.code == "adb_auth_required", exc.code
                    assert str(daemon.port) not in exc.message
                else:
                    raise AssertionError("TLS cert rejection must raise adb_auth_required")
                daemon.always_reject_cert = False

                # Post-connection shell timeout in wireless mode must not leak the wireless port
                daemon.hang_on_shell = True
                daemon._silent_release.clear()
                dev = await adb_updater._connect_adb(
                    hass, "127.0.0.1", 0, key_path, mode=adb_updater.ADB_MODE_WIRELESS, tls_port=daemon.port
                )
                try:
                    try:
                        await dev.shell("echo hang", read_timeout_s=0.2)
                    except Exception as exc:
                        assert str(daemon.port) not in str(exc), f"port leaked in shell timeout: {exc}"
                    else:
                        raise AssertionError("hanging shell must time out")
                finally:
                    daemon.hang_on_shell = False
                    daemon._silent_release.set()
                    await adb_updater._close_adb(dev)

                # good-test: post-pairing retry handles Android adbd cert rejection -> crash -> port rotation.
                rot_old = FakeStlsDaemon()
                rot_old.always_reject_cert = True
                rot_new = FakeStlsDaemon()
                rotated_event = threading.Event()

                def _rotate_after_reject():
                    rot_old._listener.close()
                    fake_zc.clear()
                    fake_zc.add_cached(test_guid, "127.0.0.1", rot_new.port)
                    rotated_event.set()

                rot_old.on_cert_rejected = _rotate_after_reject
                fake_zc.clear()
                fake_zc.add_cached(test_guid, "127.0.0.1", rot_old.port)
                try:
                    with patch.object(adb_updater, "_POST_PAIR_INITIAL_DELAY_S", 0.01), \
                            patch.object(adb_updater, "_POST_PAIR_RETRY_DELAYS", (0.01, 0.01, 0.01)):
                        path_out = await adb_updater.test_adb_connection(
                            hass,
                            "127.0.0.1",
                            0,
                            key_path,
                            mode=adb_updater.ADB_MODE_WIRELESS,
                            tls_guid=test_guid,
                            retry_after_pair=True,
                        )
                    assert rotated_event.is_set()
                    assert path_out == "/data/app/co.tbrkr.herald/base.apk"
                finally:
                    rot_old.close()
                    rot_new.close()

                # Stale mDNS cache port (NO manual port) recovers via active refresh excluding dead port
                closed_sock = socket.create_server(("127.0.0.1", 0))
                dead_port = closed_sock.getsockname()[1]
                closed_sock.close()
                fake_zc.clear()
                fake_zc.add_cached(test_guid, "127.0.0.1", dead_port)
                fake_zc.set_active_response(test_guid, "127.0.0.1", daemon.port)
                path_out = await adb_updater.test_adb_connection(
                    hass,
                    "127.0.0.1",
                    0,
                    key_path,
                    mode=adb_updater.ADB_MODE_WIRELESS,
                    tls_guid=test_guid,
                )
                assert path_out == "/data/app/co.tbrkr.herald/base.apk"

                # Stale mDNS cache port falls back to explicit manual tls_port
                fake_zc.clear()
                fake_zc.add_cached(test_guid, "127.0.0.1", dead_port)
                path_out = await adb_updater.test_adb_connection(
                    hass,
                    "127.0.0.1",
                    0,
                    key_path,
                    mode=adb_updater.ADB_MODE_WIRELESS,
                    tls_port=daemon.port,
                    tls_guid=test_guid,
                )
                assert path_out == "/data/app/co.tbrkr.herald/base.apk"

                # Android changed the port and the typed one is dead: the TV is searched again.
                fake_zc.clear()
                fake_zc.set_active_response(test_guid, "127.0.0.1", daemon.port)
                path_out = await adb_updater.test_adb_connection(
                    hass,
                    "127.0.0.1",
                    0,
                    key_path,
                    mode=adb_updater.ADB_MODE_WIRELESS,
                    tls_port=dead_port,
                    tls_guid=test_guid,
                )
                assert path_out == "/data/app/co.tbrkr.herald/base.apk"

                # Closed-socket freeze guard over TLS (AdbConnectionClosed ends promptly)
                daemon.close_after_okay = True
                dev = await adb_updater._connect_adb(
                    hass, "127.0.0.1", 0, key_path, mode=adb_updater.ADB_MODE_WIRELESS, tls_port=daemon.port
                )
                t0 = time.monotonic()
                try:
                    await dev.shell("echo closed", read_timeout_s=5.0)
                except adb_updater.AdbConnectionClosed:
                    assert time.monotonic() - t0 < 4.5
                else:
                    raise AssertionError("closed TLS socket must raise AdbConnectionClosed promptly")
                finally:
                    await adb_updater._close_adb(dev)
                    daemon.close_after_okay = False
                print("PASS STLS TLS 1.3 keepalive, AUTH/CNXN refusal, TLS1.2 alert, 2s close, port rotation, stale cache, EOF guard")

                # ---- 5. End-to-end HA config flows, callers, repairs, diagnostics & classic compatibility ----
                east.flags.update(
                    edition="remote_shortcut",
                    pro=True,
                    tv_control_v1=True,
                    tv_state_v1=True,
                    screen_on=True,
                    overlay_allowed=True,
                    remote_shortcut={"provider": "builtin", "enabled": True, "bound": True, "mode": "hud"},
                )
                entry = await pair(hass, east)
                box = entry.runtime_data

                # good-test: ConfigEntry.data and ConfigEntry.options are MappingProxyType in HA, not dict.
                hass.config_entries.async_update_entry(
                    entry, options={**entry.options, "adb_port": 5577}
                )
                classic_target = adb_updater.adb_target_from_entry(entry)
                assert classic_target.host == "127.0.0.1" and classic_target.port == 5577
                assert classic_target.mode == adb_updater.ADB_MODE_CLASSIC

                manager = hass.config_entries.options

                async def open_tv_step(step_name: str):
                    flow = await manager.async_init(entry.entry_id)
                    flow = await manager.async_configure(flow["flow_id"], {"next_step_id": "tv_settings"})
                    return await manager.async_configure(flow["flow_id"], {"next_step_id": step_name})

                # 5a. adb_updates validation & pairing flows (with fast post-pair delay for offline test)
                with patch.object(adb_updater, "_POST_PAIR_INITIAL_DELAY_S", 0.01), \
                        patch.object(adb_updater, "_POST_PAIR_RETRY_DELAYS", (0.01, 0.01, 0.01)):
                    # Ticking adb_pair_wireless while adb_update_enabled=False -> adb_enable_first
                    f = await open_tv_step("adb_updates")
                    f = await manager.async_configure(
                        f["flow_id"],
                        {
                            "adb_update_enabled": False,
                            "adb_connection_mode": "wireless",
                            "adb_pair_wireless": True,
                            "adb_port": 5555,
                            "adb_tls_port": "",
                            "adb_edition": "auto",
                            "adb_key_path": "",
                        },
                    )
                    assert f["step_id"] == "adb_updates" and f["errors"]["base"] == "adb_enable_first", f

                    # adb_updates -> adb_pair (wrong code stays on adb_pair, then valid code succeeds via mDNS)
                    fake_zc.clear()
                    fake_zc.add_cached(test_guid, "127.0.0.1", daemon.port)
                    f = await open_tv_step("adb_updates")
                    assert f["step_id"] == "adb_updates"
                    f = await manager.async_configure(
                        f["flow_id"],
                        {
                            "adb_update_enabled": True,
                            "adb_auto_update_enabled": True,
                            "adb_restart_enabled": True,
                            "adb_connection_mode": "wireless",
                            "adb_port": 5555,
                            "adb_tls_port": "",
                            "adb_edition": "auto",
                            "adb_key_path": "",
                        },
                    )
                    assert f["step_id"] == "adb_pair", f
                    f = await manager.async_configure(
                        f["flow_id"],
                        {"pairing_port": pair_srv.port, "pairing_code": "111222", "adb_tls_port": ""},
                    )
                    assert f["step_id"] == "adb_pair" and f["errors"]["base"] == "adb_pair_failed", f

                    # If TV rejects cert after pairing, adb_pair stays on adb_pair (re-pairable)
                    daemon.always_reject_cert = True
                    f = await manager.async_configure(
                        f["flow_id"],
                        {"pairing_port": pair_srv.port, "pairing_code": pairing_code, "adb_tls_port": ""},
                    )
                    daemon.always_reject_cert = False
                    assert f["step_id"] == "adb_pair" and f["errors"]["base"] == "adb_auth_required", f

                    f = await manager.async_configure(
                        f["flow_id"],
                        {"pairing_port": pair_srv.port, "pairing_code": pairing_code, "adb_tls_port": ""},
                    )
                    assert f["type"] == "create_entry", f
                    assert entry.options["adb_connection_mode"] == "wireless"
                    assert entry.options["adb_tls_guid"] == test_guid
                    assert "adb_tls_port" not in entry.options
                    opts_json = json.dumps(dict(entry.options))
                    assert pairing_code not in opts_json and str(pair_srv.port) not in opts_json

                    # Diagnostics expose only safe enum/bool, never GUID/code/port/key
                    diag = await diagnostics.async_get_config_entry_diagnostics(hass, entry)
                    assert diag["adb_connection_mode"] == "wireless"
                    assert diag["adb_wireless_paired"] is True
                    diag_json = json.dumps(diag)
                    assert pairing_code not in diag_json
                    assert test_guid not in diag_json
                    assert str(daemon.port) not in diag_json
                    assert str(pair_srv.port) not in diag_json
                    print("PASS adb_updates wireless pairing, wrong-code/auth-required routing, and diagnostics redaction")

                    # Private-only custom key (no .pub) + key path change routes to adb_pair and succeeds
                    with tempfile.TemporaryDirectory(dir=hass.config.config_dir) as custom_td:
                        custom_solo_key = Path(custom_td) / "custom_solo_adbkey"
                        custom_solo_key.write_bytes(Path(key_path).read_bytes())
                        f = await open_tv_step("adb_updates")
                        f = await manager.async_configure(
                            f["flow_id"],
                            {
                                "adb_update_enabled": True,
                                "adb_connection_mode": "wireless",
                                "adb_tls_port": "",
                                "adb_pair_wireless": False,
                                "adb_edition": "auto",
                                "adb_key_path": str(custom_solo_key),
                            },
                        )
                        assert f["step_id"] == "adb_pair", "changing key path must route to adb_pair"
                        f = await manager.async_configure(
                            f["flow_id"],
                            {"pairing_port": pair_srv.port, "pairing_code": pairing_code, "adb_tls_port": ""},
                        )
                        assert f["type"] == "create_entry", f
                        assert entry.options["adb_key_path"] == str(custom_solo_key)
                        # Restore default key path via pairing
                        f = await open_tv_step("adb_updates")
                        f = await manager.async_configure(
                            f["flow_id"],
                            {
                                "adb_update_enabled": True,
                                "adb_connection_mode": "wireless",
                                "adb_tls_port": "",
                                "adb_pair_wireless": True,
                                "adb_edition": "auto",
                                "adb_key_path": "",
                            },
                        )
                        assert f["step_id"] == "adb_pair"
                        f = await manager.async_configure(
                            f["flow_id"],
                            {"pairing_port": pair_srv.port, "pairing_code": pairing_code, "adb_tls_port": ""},
                        )
                        assert f["type"] == "create_entry", f
                    print("PASS private-only custom key and key-path change re-pair through real options flow")

                    # good-test: live host change mid-pairing refuses to save against the changed TV
                    f = await open_tv_step("adb_updates")
                    f = await manager.async_configure(
                        f["flow_id"],
                        {
                            "adb_update_enabled": True,
                            "adb_connection_mode": "wireless",
                            "adb_tls_port": "",
                            "adb_pair_wireless": True,
                            "adb_edition": "auto",
                            "adb_key_path": "",
                        },
                    )
                    assert f["step_id"] == "adb_pair"
                    orig_host = entry.data["host"]
                    hass.config_entries.async_update_entry(entry, data={**entry.data, "host": "192.0.2.250"})
                    try:
                        f = await manager.async_configure(
                            f["flow_id"],
                            {"pairing_port": pair_srv.port, "pairing_code": pairing_code, "adb_tls_port": ""},
                        )
                        assert f["step_id"] == "adb_updates" and f["errors"]["base"] == "adb_connect_failed", f
                    finally:
                        hass.config_entries.async_update_entry(entry, data={**entry.data, "host": orig_host})
                    print("PASS live host change mid-pairing aborts cleanly without saving")

                    # 5b. adb_updates -> adb_pair -> adb_wireless_port fallback (when mDNS unavailable)
                    fake_zc.clear()
                    f = await open_tv_step("adb_updates")
                    f = await manager.async_configure(
                        f["flow_id"],
                        {
                            "adb_update_enabled": True,
                            "adb_connection_mode": "wireless",
                            "adb_tls_port": "",
                            "adb_pair_wireless": True,
                            "adb_edition": "auto",
                            "adb_key_path": "",
                        },
                    )
                    assert f["step_id"] == "adb_pair"
                    f = await manager.async_configure(
                        f["flow_id"],
                        {"pairing_port": pair_srv.port, "pairing_code": pairing_code, "adb_tls_port": ""},
                    )
                    assert f["step_id"] == "adb_wireless_port"
                    assert f["errors"]["base"] == "adb_wireless_not_found"
                    # auth_required from adb_wireless_port returns to adb_pair so user can re-pair
                    daemon.always_reject_cert = True
                    f = await manager.async_configure(f["flow_id"], {"adb_tls_port": str(daemon.port)})
                    daemon.always_reject_cert = False
                    assert f["step_id"] == "adb_pair" and f["errors"]["base"] == "adb_auth_required", f
                    # Re-pair and fall back to adb_wireless_port -> manual port succeeds
                    f = await manager.async_configure(
                        f["flow_id"],
                        {"pairing_port": pair_srv.port, "pairing_code": pairing_code, "adb_tls_port": ""},
                    )
                    assert f["step_id"] == "adb_wireless_port"
                    f = await manager.async_configure(f["flow_id"], {"adb_tls_port": str(daemon.port)})
                    assert f["type"] == "create_entry", f
                    assert entry.options["adb_tls_port"] == daemon.port
                    assert entry.options["adb_tls_guid"] == test_guid
                    print("PASS adb_wireless_port manual fallback and auth_required re-pair routing")

                # 5c. Callers: coordinator restart, tv_power, repairs (Overlay, UsageStats, MediaListener, Shortcut, AdbRepair), update
                daemon.commands.clear()
                await box._restart_over_adb(box.adb_restart_setup())
                assert box.adb_restart["result"] == "ok"
                assert any("ENABLE_RECEIVING" in c for c in daemon.commands)

                async with tv_power._adb(box) as dev:
                    out = await dev.shell("dumpsys power", read_timeout_s=5.0)
                    assert tv_power.read_power(out).awake is True

                # Overlay, UsageStats, MediaListener repairs over wireless TLS
                for repair_cls in (repairs.OverlayRepair, repairs.UsageStatsRepair, repairs.MediaListenerRepair):
                    rflow = repair_cls({"entry_id": entry.entry_id})
                    rflow.hass = hass
                    res = await rflow.async_step_init({})
                    assert res["type"] == "create_entry", (repair_cls.__name__, res)

                # ShortcutRepair over wireless TLS
                east.flags["remote_shortcut"] = {"provider": "builtin", "enabled": False, "bound": False, "mode": "hud"}
                await box.async_refresh()
                sflow = repairs.ShortcutRepair({"entry_id": entry.entry_id, "provider": "builtin"})
                sflow.hass = hass
                orig_enable = adb_updater.enable_shortcut_over_adb

                async def enable_and_flip(*args, **kwargs):
                    await orig_enable(*args, **kwargs)
                    east.flags["remote_shortcut"] = {"provider": "builtin", "enabled": True, "bound": True, "mode": "hud"}

                with patch.object(adb_updater, "enable_shortcut_over_adb", enable_and_flip), \
                        patch.object(repairs, "SHORTCUT_VERIFY_DELAY_S", 0.01):
                    res = await sflow.async_step_init({})
                assert res["type"] == "create_entry", res

                # coordinator.async_note_adb raises adb_unavailable on adb_wireless_not_found when TV is online,
                # and also falls back to probing Herald's HTTPS port when a stale manual tls_port drops packets.
                hass.config_entries.async_update_entry(
                    entry,
                    options={**entry.options, "adb_tls_port": dead_port},
                )
                with patch.object(
                    adb_updater,
                    "probe_tcp",
                    AsyncMock(side_effect=["unreachable", "open"]),
                ) as mock_probe:
                    await box.async_note_adb(adb_updater.AdbUpdateError("adb_connect_failed", "refused"))
                assert mock_probe.await_count == 2
                assert ir.async_get(hass).async_get_issue(DOMAIN, box.adb_issue_id()) is not None
                ir.async_delete_issue(hass, DOMAIN, box.adb_issue_id())

                hass.config_entries.async_update_entry(
                    entry,
                    options={k: v for k, v in entry.options.items() if k != "adb_tls_port"},
                )
                await box.async_note_adb(adb_updater.AdbUpdateError("adb_wireless_not_found", "not found"))
                assert ir.async_get(hass).async_get_issue(DOMAIN, box.adb_issue_id()) is not None

                aflow = repairs.AdbRepair({"entry_id": entry.entry_id})
                aflow.hass = hass
                step1 = await aflow.async_step_init({"issue_id": box.adb_issue_id()})
                assert step1["step_id"] == "wireless", step1
                err_step = await aflow.async_step_wireless({"adb_tls_port": ""})
                assert err_step["step_id"] == "wireless" and err_step["errors"]["base"] == "wireless_not_found"
                bad_port_step = await aflow.async_step_wireless({"adb_tls_port": "9" * 5000})
                assert bad_port_step["errors"]["base"] == "invalid_port"
                ok_step = await aflow.async_step_wireless({"adb_tls_port": str(daemon.port)})
                assert ok_step["type"] == "create_entry", ok_step
                assert entry.options["adb_tls_port"] == daemon.port
                assert ir.async_get(hass).async_get_issue(DOMAIN, box.adb_issue_id()) is None

                # good-test: revoking adb_update_enabled while AdbRepair awaits test_adb_connection must abort
                # with settings_changed and NEVER restore adb_update_enabled=True.
                await box.async_note_adb(adb_updater.AdbUpdateError("adb_wireless_not_found", "not found"))
                race_flow = repairs.AdbRepair({"entry_id": entry.entry_id})
                race_flow.hass = hass
                await race_flow.async_step_init({"issue_id": box.adb_issue_id()})

                async def revoke_during_test(*args, **kwargs):
                    hass.config_entries.async_update_entry(
                        entry,
                        options={**entry.options, "adb_update_enabled": False, "adb_auto_update_enabled": False},
                    )
                    return "/data/app/co.tbrkr.herald/base.apk"

                with patch.object(adb_updater, "test_adb_connection", revoke_during_test):
                    race_res = await race_flow.async_step_wireless({"adb_tls_port": str(daemon.port)})
                assert race_res["type"] == "abort" and race_res["reason"] == "settings_changed", race_res
                assert entry.options["adb_update_enabled"] is False
                assert entry.options["adb_auto_update_enabled"] is False
                hass.config_entries.async_update_entry(
                    entry,
                    options={**entry.options, "adb_update_enabled": True, "adb_auto_update_enabled": True},
                )
                ir.async_delete_issue(hass, DOMAIN, box.adb_issue_id())
                print("PASS AdbRepair stale-options revoke race aborts cleanly without restoring permissions")

                # NotReceivingRepair restarts Herald over wireless TLS when unreachable
                east.drops.add(("GET", "status"))
                nrflow = repairs.NotReceivingRepair({"entry_id": entry.entry_id})
                nrflow.hass = hass
                orig_restart = adb_updater.restart_receiver_over_adb

                async def restart_and_recover(*args, **kwargs):
                    res_code = await orig_restart(*args, **kwargs)
                    east.drops.discard(("GET", "status"))
                    return res_code

                with patch.object(adb_updater, "restart_receiver_over_adb", restart_and_recover), \
                        patch.object(repairs, "RESTART_SETTLE_S", 0.01):
                    nr_res = await nrflow.async_step_init({})
                assert nr_res["type"] == "create_entry", nr_res

                # update.AppUpdate wires wireless target fields via real HA update.install service
                upd = herald_update.AppUpdate(box, "0.14.2")
                s_before = upd._automatic_settings()
                assert s_before is not None and "wireless" in s_before and daemon.port in s_before
                upd_eids = [s.entity_id for s in hass.states.async_all("update") if s.entity_id.endswith("_herald_app")]
                assert upd_eids
                with patch.object(adb_updater, "async_install_release", new=AsyncMock(return_value="0" * 64)) as mock_inst:
                    await hass.services.async_call(
                        "update", "install", {"entity_id": upd_eids[0]}, blocking=True
                    )
                assert mock_inst.await_args.kwargs["mode"] == "wireless"
                assert mock_inst.await_args.kwargs["tls_port"] == daemon.port
                assert mock_inst.await_args.kwargs["tls_guid"] == test_guid
                # Manual update.install failure and tv_power.async_turn_off failure in wireless mode never leak port
                from homeassistant.exceptions import HomeAssistantError
                hass.config_entries.async_update_entry(
                    entry, options={**entry.options, "adb_tls_port": dead_port}
                )
                fake_zc.clear()
                try:
                    await hass.services.async_call(
                        "update", "install", {"entity_id": upd_eids[0]}, blocking=True
                    )
                except HomeAssistantError as exc:
                    assert str(dead_port) not in str(exc), f"port leaked in update.install error: {exc}"
                else:
                    raise AssertionError("dead wireless port must fail update.install")
                try:
                    await tv_power.async_turn_off(box)
                except tv_power.PowerError as exc:
                    assert str(dead_port) not in str(exc), f"port leaked in tv_power error: {exc}"
                else:
                    raise AssertionError("dead wireless port must fail tv_power.async_turn_off")
                with patch.object(
                    tv_power,
                    "_adb",
                    side_effect=RuntimeError(f"Connection to 127.0.0.1:{dead_port} timed out"),
                ):
                    try:
                        await tv_power.async_turn_off(box)
                    except tv_power.PowerError as exc:
                        assert str(dead_port) not in str(exc), f"port leaked in raw tv_power error: {exc}"
                    else:
                        raise AssertionError("raw tv_power failure must raise PowerError")
                hass.config_entries.async_update_entry(
                    entry, options={**entry.options, "adb_tls_port": daemon.port}
                )
                print("PASS coordinator, tv_power, all repairs (incl. wireless AdbRepair), and AppUpdate over TLS 1.3")

                # 5d. Full Remote buttons (ADB) wireless flow through HA flow manager:
                # detect -> save -> live Monitor press -> canonical port sync -> manual selection -> remove!
                fake_zc.clear()
                fake_zc.add_cached(test_guid, "127.0.0.1", daemon.port)
                hass.config_entries.async_update_entry(
                    entry,
                    options={k: v for k, v in entry.options.items() if k != "adb_tls_port"},
                )
                presses: list[str] = []
                unsub = hass.bus.async_listen(adb_remote.EVENT, lambda ev: presses.append(ev.data["key"]))
                try:
                    # Ticking pair without enabling remote monitoring -> adb_enable_first
                    f = await open_tv_step("adb_remote")
                    f = await manager.async_configure(
                        f["flow_id"],
                        {
                            "enabled": False,
                            "adb_connection_mode": "wireless",
                            "port": 5555,
                            "adb_tls_port": "",
                            "adb_pair_wireless": True,
                        },
                    )
                    assert f["step_id"] == "adb_remote" and f["errors"]["base"] == "adb_enable_first", f

                    # Real detect -> detected -> save flow over wireless TLS 1.3
                    f = await manager.async_configure(
                        f["flow_id"],
                        {
                            "enabled": True,
                            "adb_connection_mode": "wireless",
                            "port": 5555,
                            "adb_tls_port": "",
                            "adb_pair_wireless": False,
                        },
                    )
                    assert f["step_id"] == "adb_remote_detect", f
                    f = await manager.async_configure(f["flow_id"], {})
                    assert f["step_id"] == "adb_remote_detected", f
                    daemon.stream = None
                    daemon.stream_ready.clear()
                    f = await manager.async_configure(f["flow_id"], {"next_step_id": "adb_remote_save"})
                    assert f["type"] == "create_entry", f
                    # Single canonical wireless port/GUID: nested remote dict stores mode only (port=0, no tls_guid)
                    saved_remote = entry.options[adb_remote.OPTION]
                    assert saved_remote["mode"] == "wireless" and saved_remote["port"] == 0
                    assert "tls_guid" not in saved_remote
                    assert entry.options["adb_tls_guid"] == test_guid

                    await until(lambda: box.adb_remote.state == "listening" and daemon.stream_ready.is_set())
                    daemon.press_info()
                    await until(lambda: presses == ["info"])
                    snap = box.adb_remote.status_snapshot()
                    assert snap["connection_mode"] == "wireless" and snap["custom_port"] is False
                    diag2 = await diagnostics.async_get_config_entry_diagnostics(hass, entry)
                    assert diag2["adb_remote"]["connection_mode"] == "wireless"
                    assert test_guid not in json.dumps(diag2)

                    # Updating canonical adb_tls_port via AdbRepair immediately syncs to wireless adb_remote!
                    aflow2 = repairs.AdbRepair({"entry_id": entry.entry_id})
                    aflow2.hass = hass
                    await aflow2.async_step_init({"issue_id": box.adb_issue_id()})
                    ok2 = await aflow2.async_step_wireless({"adb_tls_port": str(daemon.port)})
                    assert ok2["type"] == "create_entry", ok2
                    synced_cfg = adb_remote.configured(box)
                    assert synced_cfg is not None and synced_cfg.port == daemon.port and synced_cfg.tls_guid == test_guid

                    # Manual button selection via real flow manager (adb_remote_menu -> adb_remote_manual -> source -> keys)
                    f = await open_tv_step("adb_remote")
                    assert f["step_id"] == "adb_remote_menu", f
                    f = await manager.async_configure(f["flow_id"], {"next_step_id": "adb_remote_manual"})
                    assert f["step_id"] == "adb_remote_source", f
                    f = await manager.async_configure(f["flow_id"], {"node": "event2"})
                    assert f["step_id"] == "adb_remote_keys", f
                    f = await manager.async_configure(f["flow_id"], {"keys": ["KEY_INFO", "KEY_MENU"]})
                    assert f["type"] == "create_entry", f
                    assert adb_remote.configured(box).bindings[0].keys == frozenset({"KEY_INFO", "KEY_MENU"})

                    # When ONLY wireless remote is configured (updates disabled/classic), adb_target_from_options uses wireless
                    only_remote_opts = {
                        adb_remote.OPTION: entry.options[adb_remote.OPTION],
                        "adb_tls_guid": test_guid,
                        "adb_tls_port": daemon.port,
                    }
                    remote_only_target = adb_updater.adb_target_from_options("127.0.0.1", only_remote_opts)
                    assert remote_only_target.mode == adb_updater.ADB_MODE_WIRELESS
                    assert remote_only_target.tls_guid == test_guid and remote_only_target.tls_port == daemon.port

                    # Remove all buttons via real flow manager (adb_remote_menu -> adb_remote_remove)
                    f = await open_tv_step("adb_remote")
                    f = await manager.async_configure(f["flow_id"], {"next_step_id": "adb_remote_remove"})
                    assert f["step_id"] == "adb_remote_remove", f
                    f = await manager.async_configure(f["flow_id"], {"keys": ["KEY_INFO", "KEY_MENU"]})
                    assert f["type"] == "create_entry", f
                    assert adb_remote.OPTION not in entry.options

                    # Wireless Monitor backs off 15 min (WIRELESS_AUTH_BACKOFF_S) on adb_auth_required
                    slept_delays = []
                    backoff_cfg = adb_remote.Config(
                        "127.0.0.1",
                        daemon.port,
                        (adb_remote.Binding("event2", "id", frozenset({"KEY_INFO"}), "Remote"),),
                        mode=adb_updater.ADB_MODE_WIRELESS,
                        tls_guid=test_guid,
                    )

                    async def capture_sleep(delay):
                        slept_delays.append(delay)
                        raise asyncio.CancelledError

                    with patch.object(
                        adb_remote,
                        "selection",
                        return_value=backoff_cfg,
                    ), patch.object(
                        adb_remote,
                        "connection",
                        side_effect=adb_updater.AdbUpdateError("adb_auth_required", "unauthorized"),
                    ), patch.object(adb_remote.asyncio, "sleep", capture_sleep):
                        mon = adb_remote.Monitor(box)
                        mon.selected = backoff_cfg
                        mon._task = asyncio.create_task(mon._run(backoff_cfg))
                        try:
                            await mon._task
                        except asyncio.CancelledError:
                            pass
                    assert slept_delays == [adb_remote.WIRELESS_AUTH_BACKOFF_S], slept_delays

                    # good-test: classic remote monitoring keeps Herald's default key even when custom adb_key_path is set,
                    # and reopening legacy classic remote setup (no "mode" key) defaults to classic even with wireless updates!
                    src = adb_remote.sources(CAPS.decode())["event2"]
                    legacy_classic_remote = {
                        "host": "127.0.0.1",
                        "port": 5555,
                        "sources": [{
                            "node": "event2",
                            "identity": src.identity,
                            "name": src.name,
                            "keys": ["KEY_INFO"],
                        }],
                    }
                    hass.config_entries.async_update_entry(
                        entry,
                        options={
                            **entry.options,
                            "adb_connection_mode": "wireless",
                            "adb_key_path": "/nonexistent/custom_only_key",
                            adb_remote.OPTION: legacy_classic_remote,
                        },
                    )
                    ensure_calls = []

                    async def spy_ensure_key(h, custom_path=None, **kwargs):
                        ensure_calls.append((custom_path, kwargs))
                        return key_path, default_fp

                    with patch.object(adb_updater, "ensure_adb_key", spy_ensure_key), \
                            patch.object(adb_updater, "_connect_adb", AsyncMock(return_value=SimpleNamespace())), \
                            patch.object(adb_updater, "_close_adb", AsyncMock()):
                        async with adb_remote.connection(box, "127.0.0.1", 5555, mode=adb_updater.ADB_MODE_CLASSIC):
                            pass
                    assert ensure_calls == [(None, {})], f"classic remote must use default key: {ensure_calls}"

                    f = await open_tv_step("adb_remote")
                    f = await manager.async_configure(f["flow_id"], {"next_step_id": "adb_remote_setup"})
                    assert f["step_id"] == "adb_remote_setup", f
                    mode_default = next(
                        k.default() for k in f["data_schema"].schema if getattr(k, "schema", None) == "adb_connection_mode"
                    )
                    assert mode_default == adb_updater.ADB_MODE_CLASSIC, f"legacy classic remote must default to classic: {mode_default}"

                    # Switching updates to classic (with no wireless remote left) clears canonical adb_tls_guid/port
                    hass.config_entries.async_update_entry(
                        entry,
                        options={
                            k: v for k, v in entry.options.items()
                            if k not in (adb_remote.OPTION, "adb_key_path")
                        },
                    )
                    f = await open_tv_step("adb_updates")
                    with patch.object(adb_updater, "test_adb_connection", AsyncMock(return_value="/data/app/base.apk")):
                        f = await manager.async_configure(
                            f["flow_id"],
                            {
                                "adb_update_enabled": True,
                                "adb_connection_mode": "classic",
                                "adb_port": 5555,
                                "adb_tls_port": "",
                                "adb_edition": "auto",
                                "adb_key_path": "",
                            },
                        )
                    assert f["type"] == "create_entry", f
                    assert "adb_connection_mode" not in entry.options
                    assert "adb_tls_guid" not in entry.options and "adb_tls_port" not in entry.options
                finally:
                    unsub()
                assert await hass.config_entries.async_unload(entry.entry_id)
                print("PASS Remote buttons wireless flow (detect/save/manual/remove), canonical sync, backoff, classic compat, cleanup")

                # 5e. Play TV with Remote Keys add-on: adb_recovery supports wireless pairing
                west.flags.update(
                    edition="play",
                    remote_keys_v1=True,
                    remote_shortcut={"provider": "addon", "enabled": True, "bound": True, "mode": "hud"},
                )
                play_entry = await pair(hass, west)
                fake_zc.clear()
                fake_zc.add_cached(test_guid, "127.0.0.1", daemon.port)
                with patch.object(adb_updater, "_POST_PAIR_INITIAL_DELAY_S", 0.01), \
                        patch.object(adb_updater, "_POST_PAIR_RETRY_DELAYS", (0.01, 0.01, 0.01)):
                    pf = await manager.async_init(play_entry.entry_id)
                    pf = await manager.async_configure(pf["flow_id"], {"next_step_id": "tv_settings"})
                    pf = await manager.async_configure(pf["flow_id"], {"next_step_id": "adb_recovery"})
                    assert pf["step_id"] == "adb_recovery"
                    pf = await manager.async_configure(
                        pf["flow_id"],
                        {
                            "adb_recovery_enabled": True,
                            "adb_connection_mode": "wireless",
                            "adb_port": 5555,
                            "adb_tls_port": "",
                            "adb_key_path": "",
                        },
                    )
                    assert pf["step_id"] == "adb_pair"
                    pf = await manager.async_configure(
                        pf["flow_id"],
                        {"pairing_port": pair_srv.port, "pairing_code": pairing_code, "adb_tls_port": ""},
                    )
                assert pf["type"] == "create_entry", pf
                assert play_entry.options["adb_recovery_enabled"] is True
                assert play_entry.options["adb_connection_mode"] == "wireless"
                assert play_entry.options["adb_tls_guid"] == test_guid
                assert "adb_update_enabled" not in play_entry.options
                assert await hass.config_entries.async_unload(play_entry.entry_id)
                print("PASS Play TV adb_recovery supports Wireless debugging pairing without update options")
        finally:
            daemon.close()
    finally:
        await pair_srv.close()


if __name__ == "__main__":
    run(exercise)
