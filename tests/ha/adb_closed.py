"""An ADB connection ends: closed by the other end (issue 20), or silently. Real adb-shell over loopback TCP
against a fake ADB daemon.

adb-shell 0.4.4 repeats an empty read without yielding until its read timeout, which stops Home Assistant's
event loop. Every read timeout here is SPIN_S, so a regression stops the loop for seconds, not for half an hour.
Only `silent` reads for longer: nothing is closed there.

usage: adb_closed.py [handshake] [working] [connect] [monitor] [silent]    no name: all, in this order
"""

import asyncio
import socket
import struct
import sys
import threading
import time
from contextlib import asynccontextmanager
from unittest.mock import patch

from fake_herald import pair, run, until

SPIN_S = 3.0  # every read timeout in this file, except:
QUIET_S = 20  # how long the stream of `silent` may be quiet; longer than the test waits for the probes
IP_MINTTL = 21  # Linux: drop what arrives with a lower TTL; Python has no name for it
GAP_LIMIT_S = 1.5  # the longest pause of the event loop that still passes
CMD = {n: int.from_bytes(n.encode(), "little") for n in ("CNXN", "AUTH", "OPEN", "OKAY", "WRTE", "CLSE")}
NAME = {v: k for k, v in CMD.items()}
CAPS = b"""add device 1: /dev/input/event2
  name:     "Remote"
  events:
    KEY (0001): KEY_UP KEY_LEFT KEY_RIGHT KEY_DOWN KEY_BACK KEY_MENU KEY_INFO
"""


def packet(cmd, a, b, data=b""):
    return struct.pack("<6I", CMD[cmd], a, b, len(data), sum(data) & 0xFFFFFFFF, CMD[cmd] ^ 0xFFFFFFFF) + data


def exact(sock, n):
    data = b""
    while len(data) < n:
        part = sock.recv(n - len(data))
        if not part:
            raise EOFError
        data += part
    return data


def receive(sock):
    cmd, a, b, n, _, _ = struct.unpack("<6I", exact(sock, 24))
    return NAME[cmd], a, b, exact(sock, n) if n else b""


class Peer:
    """An ADB daemon on its own threads: it goes on while the event loop under test does not."""

    def __init__(self):
        self.listener = socket.create_server(("127.0.0.1", 0))
        self.port = self.listener.getsockname()[1]
        self.hang_up = False  # True: a new connection is accepted, its first packet read, then closed
        self.stream = None
        threading.Thread(target=self.serve, daemon=True).start()

    def serve(self):
        while True:
            try:
                sock, _ = self.listener.accept()
            except OSError:
                return
            threading.Thread(target=self.one, args=(sock,), daemon=True).start()

    def one(self, sock):
        try:
            if self.hang_up:
                receive(sock)  # unread data would turn the close into a reset
                sock.close()
                return
            while True:
                cmd, local, _, data = receive(sock)
                if cmd == "CNXN":
                    sock.sendall(packet("AUTH", 1, 0, b"\x07" * 20))
                elif cmd == "AUTH":
                    sock.sendall(packet("CNXN", 0x01000000, 4096, b"device::ro.product.name=fake;\0"))
                elif cmd == "OPEN":
                    sock.sendall(packet("OKAY", 7, local))
                    if b"getevent -lp" in data or b"echo ok" in data:
                        sock.sendall(packet("WRTE", 7, local, CAPS if b"getevent" in data else b"ok\n"))
                        receive(sock)
                        sock.sendall(packet("CLSE", 7, local))
                    elif b"getevent -ql" in data:
                        self.stream = (sock, local)
                    else:
                        if b"mid-header" in data:
                            sock.sendall(packet("WRTE", 7, local, b"x")[:10])
                        elif b"mid-payload" in data:
                            sock.sendall(packet("WRTE", 7, local, b"0123456789")[:28])
                        sock.close()  # b"closed": straight after OKAY
                        return
        except (EOFError, OSError):
            pass

    def press(self):
        sock, local = self.stream
        sock.sendall(packet("WRTE", 7, local, b"KEY_INFO DOWN\nKEY_INFO UP\n"))

    def close_stream(self):
        sock, _ = self.stream
        sock.shutdown(socket.SHUT_RDWR)
        sock.close()

    def mute_stream(self):
        """From now on the kernel drops what arrives on this connection: no answer, no close, no reset."""
        sock, _ = self.stream
        self.stream = None
        sock.setsockopt(socket.IPPROTO_IP, IP_MINTTL, 255)  # packets from this machine arrive with 64
        self.muted = sock  # stays open

    def refuse(self):
        self.listener.shutdown(socket.SHUT_RDWR)  # wakes accept(); close() alone lets one more connection in
        self.listener.close()


async def watched(work):
    """Run `work`. Returns the longest time the event loop did not run meanwhile, and the result or the exception."""
    worst, last = 0.0, time.monotonic()
    beaten = asyncio.Event()

    async def beat():
        nonlocal worst, last
        while True:
            now = time.monotonic()
            worst, last = max(worst, now - last), now
            beaten.set()
            await asyncio.sleep(0.01)

    task = asyncio.create_task(beat())
    try:
        await beaten.wait()
        try:
            out = await work
        except Exception as exc:
            out = exc
        # One more beat after the work: it measures a pause that lasted until the work ended.
        beaten.clear()
        await beaten.wait()
    finally:
        task.cancel()
        await asyncio.gather(task, return_exceptions=True)
    return worst, out


class Brief:
    """Herald's device, with SPIN_S in place of the 15 s `_connect_adb` allows for the handshake."""

    def __init__(self, device):
        self.device = device

    async def connect(self, **kwargs):
        limits = dict.fromkeys(("transport_timeout_s", "auth_timeout_s", "read_timeout_s"), SPIN_S)
        return await self.device.connect(**{**kwargs, **limits})

    def __getattr__(self, name):
        return getattr(self.device, name)


async def exercise(hass, east, west, root):
    from custom_components.herald import adb_remote as remote, adb_updater

    assert adb_updater.closed_by_peer(adb_updater.AdbConnectionClosed("x"))
    assert not adb_updater.closed_by_peer(ConnectionResetError("x"))
    factory = adb_updater._default_device_factory
    key_path, _ = await adb_updater.ensure_adb_key(hass)
    signer = adb_updater._load_signer(key_path)
    limits = dict.fromkeys(("transport_timeout_s", "auth_timeout_s", "read_timeout_s"), SPIN_S)

    chosen = sys.argv[1:] or ["handshake", "working", "connect", "monitor", "silent"]
    assert set(chosen) <= {"handshake", "working", "connect", "monitor", "silent"}, chosen
    peer = Peer()

    if "handshake" in chosen:
        await handshake(adb_updater, factory, peer, signer, limits)
    if "working" in chosen:
        await working(adb_updater, factory, peer, signer, limits)
    if "connect" in chosen:
        await connect(hass, adb_updater, factory, peer, key_path)
    if "monitor" in chosen:
        await monitor(hass, east, remote, adb_updater, factory, peer)
    if "silent" in chosen:
        await silent(hass, west, remote, adb_updater, factory, Peer())


async def handshake(adb_updater, factory, peer, signer, limits):
    """Closed during the handshake."""
    peer.hang_up = True
    dev = factory("127.0.0.1", peer.port)
    gap, out = await watched(dev.connect(rsa_keys=[signer], **limits))
    await dev.close()
    assert isinstance(out, adb_updater.AdbConnectionClosed), f"closed during the handshake: {out!r}"
    assert str(out) == "ADB connection closed" and gap < GAP_LIMIT_S, (str(out), gap)
    print("PASS a connection closed during the ADB handshake ends at once")


async def working(adb_updater, factory, peer, signer, limits):
    """A connection that works, then is closed: after OKAY, inside a header, inside a payload."""
    peer.hang_up = False
    ended, gaps = {}, {}
    for command in ("closed", "mid-header", "mid-payload"):
        dev = factory("127.0.0.1", peer.port)
        assert await dev.connect(rsa_keys=[signer], **limits)
        assert await dev.shell("echo ok", read_timeout_s=SPIN_S) == "ok\n"
        gaps[command], out = await watched(dev.shell(command, read_timeout_s=SPIN_S))
        await dev.close()
        ended[command] = type(out).__name__
    assert set(ended.values()) == {"AdbConnectionClosed"}, f"working connection, then closed: {ended}"
    assert max(gaps.values()) < GAP_LIMIT_S, gaps
    print("PASS a working ADB connection closed after OKAY, inside a header or inside a payload ends at once")


async def connect(hass, adb_updater, factory, peer, key_path):
    """Herald's own connect: the error code, and a message the classifier cannot take for a lost authorization."""
    peer.hang_up = True
    gap, out = await watched(adb_updater._connect_adb(
        hass, "127.0.0.1", peer.port, key_path, device_factory=lambda host, port: Brief(factory(host, port))))
    assert isinstance(out, adb_updater.AdbUpdateError) and out.code == "adb_connect_failed", repr(out)
    cause = out.__cause__
    assert isinstance(cause, adb_updater.AdbConnectionClosed), f"_connect_adb, closed handshake: {cause!r}"
    assert out.message.endswith(": ADB connection closed") and gap < GAP_LIMIT_S, (out.message, gap)
    assert adb_updater.closed_by_peer(out)
    print("PASS _connect_adb reports a closed handshake as adb_connect_failed")



@asynccontextmanager
async def buttons(hass, tv, remote, adb_updater, factory, peer, read_timeout_s):
    """The button monitor of `tv` listens to `peer`, and a first press has arrived. Yields the box and the presses."""
    peer.hang_up, peer.stream = False, None
    tv.flags.update(edition="play", remote_keys_v1=False)
    entry = await pair(hass, tv)
    box = entry.runtime_data
    source = remote.sources(CAPS.decode())["event2"]
    presses = []
    stop = hass.bus.async_listen(remote.EVENT, lambda event: presses.append(event.data["key"]))
    with (patch.object(remote, "STREAM_READ_TIMEOUT_S", read_timeout_s),
          patch.object(adb_updater, "_default_device_factory", lambda host, port: Brief(factory(host, port)))):
        hass.config_entries.async_update_entry(entry, options={**entry.options, remote.OPTION: remote.serialize_config(
            entry.data["host"], peer.port,
            [remote.Binding("event2", source.identity, frozenset({"KEY_INFO"}), source.name)])})
        # "listening" is set before the stream is opened: wait for the peer to have it too.
        await until(lambda: box.adb_remote.state == "listening" and peer.stream is not None)
        peer.press()
        await until(lambda: presses == ["info"])
        yield entry, box, presses
        assert await hass.config_entries.async_unload(entry.entry_id)
    stop()


async def monitor(hass, tv, remote, adb_updater, factory, peer):
    """The button monitor: the stream is closed while the TV still looks on, then the reconnect is closed too."""
    async with buttons(hass, tv, remote, adb_updater, factory, peer, SPIN_S) as (entry, box, _):
        before = box.adb_remote.reconnects
        assert box.adb_remote.status_snapshot()["peer_closed"] == 0
        peer.hang_up = True

        async def closed_twice():
            peer.close_stream()
            await until(lambda: box.adb_remote.reconnects == before + 1, timeout=3 * SPIN_S)
            first = (box.adb_remote.last_error, box.adb_remote.peer_closed)
            await until(lambda: box.adb_remote.reconnects == before + 2, timeout=3 * SPIN_S + 2)
            return first, (box.adb_remote.last_error, box.adb_remote.peer_closed)

        gap, out = await watched(closed_twice())
        peer.refuse()
        # Counted once when the stream is closed and once when the reconnect is closed.
        assert out == (("stream_error", 1), ("adb_connect_failed", 2)), f"monitor, stream then reconnect closed: {out!r}"
        assert gap < GAP_LIMIT_S and box.data["screen_on"] is True, gap
        import adb_shell
        from custom_components.herald.diagnostics import async_get_config_entry_diagnostics

        diag = (await async_get_config_entry_diagnostics(hass, entry))["adb_remote"]
        assert diag["peer_closed"] == 2 and diag["adb_shell"] == adb_shell.__version__, diag
        # The next reconnect is refused: an error, but not a connection closed by the other end.
        await until(lambda: box.adb_remote.reconnects == before + 3, timeout=10)
        assert box.adb_remote.peer_closed == 2 and box.adb_remote.last_error == "adb_connect_failed"
    print("PASS the button monitor survives a closed stream and a closed reconnect, and diagnostics count both")


async def silent(hass, tv, remote, adb_updater, factory, peer):
    """The connection of the button stream dies without a word, while the TV still answers every status read."""
    from custom_components.herald import client

    with patch.dict(client.KEEPALIVE, {"TCP_KEEPIDLE": 1, "TCP_KEEPINTVL": 1, "TCP_KEEPCNT": 2}):
        async with buttons(hass, tv, remote, adb_updater, factory, peer, QUIET_S) as (_, box, presses):
            before = box.adb_remote.reconnects
            peer.mute_stream()
            await box.async_refresh()
            assert box.last_update_success, "the TV itself must still answer"
            try:
                await until(lambda: box.adb_remote.reconnects == before + 1, timeout=15)
            except TimeoutError:
                raise AssertionError(f"silent stream: still {box.adb_remote.state!r} after 15 s") from None
            assert (box.adb_remote.last_error, box.adb_remote.peer_closed) == ("stream_error", 0)
            await until(lambda: box.adb_remote.state == "listening" and peer.stream is not None)
            peer.press()
            await until(lambda: presses == ["info", "info"])
            assert box.last_update_success and box.data["screen_on"] is True
    print("PASS a button stream that dies silently is noticed and opened again, and the next press arrives")


if __name__ == "__main__":
    run(exercise)
