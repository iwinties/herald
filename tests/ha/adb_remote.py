"""Offline Home Assistant + fake transport, never a live ADB connection."""

import asyncio
import json
from unittest.mock import AsyncMock, patch

from homeassistant.helpers import entity_registry as er

from fake_herald import pair, run, until

CAPS = b"""add device 1: /dev/input/event32
  name:     "Remote"
  events:
    KEY (0001): KEY_UP KEY_LEFT KEY_RIGHT KEY_DOWN
                KEY_RED KEY_MENU KEY_BACK KEY_VOLUMEUP KEY_POWER
add device 2: /dev/input/event4
  name:     "External"
  events:
    KEY (0001): KEY_UP KEY_LEFT KEY_RIGHT KEY_DOWN
                KEY_A KEY_B KEY_BLUE KEY_BACK
"""

SPLIT_CAPS = b"""add device 1: /dev/input/event32
  name:     "SecretRemoteNav"
  events:
    KEY (0001): KEY_UP KEY_LEFT KEY_RIGHT KEY_DOWN
                KEY_BACK KEY_POWER
add device 2: /dev/input/event33
  name:     "SecretConsumerControl"
  events:
    KEY (0001): KEY_MENU KEY_VOLUMEUP KEY_MUTE KEY_RED
add device 3: /dev/input/event5
  name:     "USB Keyboard"
  events:
    KEY (0001): KEY_MUTE KEY_VOLUMEUP
add device 4: /dev/input/event6
  name:     "Typing Pad"
  events:
    KEY (0001): KEY_A KEY_BACK
"""

XIAOMI_CAPS = b"""add device 1: /dev/input/event6
  name:     "virtual-remote"
  events:
    KEY (0001): KEY_UP KEY_LEFT KEY_RIGHT KEY_DOWN KEY_BACK KEY_MENU
                KEY_STOPCD KEY_PAUSECD KEY_SEARCH KEY_WWW KEY_INFO KEY_AUDIO
                KEY_CHANNELUP KEY_CHANNELDOWN KEY_SUBTITLE KEY_RED
add device 2: /dev/input/event4
  name:     "shanwan Android GamePad"
  events:
    KEY (0001): BTN_GAMEPAD BTN_EAST BTN_NORTH BTN_WEST
add device 3: /dev/input/event3
  name:     "Xiaomi RC Keyboard"
  events:
    KEY (0001): KEY_ESC KEY_1 KEY_2 KEY_ENTER KEY_BACKSPACE KEY_SPACE
add device 4: /dev/input/event2
  name:     "Xiaomi RC Consumer Control"
  events:
    KEY (0001): KEY_UP KEY_LEFT KEY_RIGHT KEY_DOWN KEY_BACK KEY_MENU
                KEY_VOLUMEUP KEY_VOLUMEDOWN KEY_MUTE KEY_STOPCD KEY_EJECTCD
                KEY_SHUFFLE KEY_SEARCH KEY_EXIT KEY_WWW KEY_INFO KEY_AUDIO
                KEY_CHANNELUP KEY_CHANNELDOWN KEY_SUBTITLE KEY_VOICECOMMAND KEY_ASSISTANT
add device 5: /dev/input/event5
  name:     "virtual-search"
  events:
    KEY (0001): KEY_UP KEY_LEFT KEY_RIGHT KEY_DOWN KEY_BACK KEY_MENU
                KEY_STOPCD KEY_PAUSECD KEY_SEARCH KEY_WWW KEY_INFO KEY_AUDIO
add device 6: /dev/input/event0
  name:     "MTK TV KEYPAD"
  events:
    KEY (0001): KEY_ENTER KEY_VOLUMEDOWN KEY_VOLUMEUP KEY_POWER KEY_MENU
                KEY_CHANNELUP KEY_CHANNELDOWN
add device 7: /dev/input/event1
  name:     "MStar Smart TV IR Receiver"
  events:
    KEY (0001): KEY_A KEY_B KEY_Z KEY_BACK KEY_MENU KEY_RED KEY_INFO
"""

GOOGLE_TV_CAPS = b"""add device 1: /dev/input/event4
  name:     "Chromecast Remote"
  events:
    KEY (0001): KEY_UP KEY_LEFT KEY_RIGHT KEY_DOWN KEY_MUTE KEY_VOLUMEDOWN KEY_VOLUMEUP
                KEY_POWER KEY_BACK KEY_HOMEPAGE KEY_SEARCH KEY_SELECT
add device 2: /dev/input/event6
  name:     "Google TV Remote Keyboard"
  events:
    KEY (0001): KEY_UP  KEY_LEFT  KEY_RIGHT  KEY_DOWN  KEY_MUTE  KEY_VOLUMEDOWN  KEY_VOLUMEUP
                KEY_POWER  KEY_BACK  KEY_HOMEPAGE  KEY_SEARCH  KEY_UNKNOWN  KEY_SELECT  KEY_SPREADSHEET
add device 3: /dev/input/event7
  name:     "G10 Keyboard"
  events:
    KEY (0001): KEY_UP KEY_LEFT KEY_RIGHT KEY_DOWN KEY_BACK KEY_VOLUMEUP
add device 4: /dev/input/event8
  name:     "USB Keyboard"
  events:
    KEY (0001): KEY_MUTE KEY_VOLUMEUP
add device 5: /dev/input/event9
  name:     "Full USB Keyboard"
  events:
    KEY (0001): KEY_UP KEY_LEFT KEY_RIGHT KEY_DOWN KEY_A KEY_BACK KEY_MUTE
add device 6: /dev/input/event10
  name:     "virtual-remote"
  events:
    KEY (0001): KEY_UP KEY_LEFT KEY_RIGHT KEY_DOWN KEY_BACK KEY_MENU
"""


class Device:
    def __init__(self, inventory=CAPS, port=5557):
        self.commands = []
        self.queue = asyncio.Queue()
        self.closed = False
        self.closing = asyncio.Event()
        self.close_gate = None
        self.inventory = inventory
        self.port = port

    async def streaming_shell(self, command, **kwargs):
        self.commands.append(command)
        if command == "getevent -lp 2>/dev/null | tr -d '*'":
            yield self.inventory[:15]
            yield self.inventory[15:]
            return
        while (chunk := await self.queue.get()) is not None:
            yield chunk

    async def close(self):
        self.closing.set()
        if self.close_gate is not None:
            await self.close_gate.wait()
        self.closed = True


async def exercise(hass, east, west, root):
    from custom_components.herald import adb_remote as remote, adb_updater
    from custom_components.herald.const import DOMAIN
    from custom_components.herald.diagnostics import async_get_config_entry_diagnostics

    assert len(remote.KEY_LABELS) == 39 and remote.KEYS == frozenset(remote.KEY_LABELS)
    assert len(set(remote.KEY_LABELS.values())) == 39
    assert len({remote.key_slug(k) for k in remote.KEYS}) == 39
    for expected_key in (
        "KEY_STOPCD", "KEY_EJECTCD", "KEY_SHUFFLE", "KEY_SEARCH",
        "KEY_EXIT", "KEY_WWW", "KEY_INFO", "KEY_AUDIO",
        "KEY_CHANNELUP", "KEY_SUBTITLE", "KEY_PAUSECD",
    ):
        assert expected_key in remote.KEYS, expected_key
    assert remote.key_slug("KEY_VOLUMEUP") == "volumeup"
    assert remote.key_slug("KEY_STOPCD") == "stopcd"
    try:
        remote.key_slug("KEY_A")
    except ValueError:
        pass
    else:
        raise AssertionError("invalid key slug accepted")

    found = remote.sources(CAPS.decode())
    assert list(found) == ["event32"]
    assert found["event32"].keys == {"KEY_RED", "KEY_VOLUMEUP", "KEY_MENU", "KEY_BACK"}
    assert found["event32"].has_dpad is True

    split_found = remote.sources(SPLIT_CAPS.decode())
    assert list(split_found) == ["event32", "event33"]
    assert split_found["event32"].has_dpad is True
    assert split_found["event32"].keys == {"KEY_BACK"}
    assert split_found["event33"].has_dpad is False
    assert split_found["event33"].keys == {"KEY_MENU", "KEY_VOLUMEUP", "KEY_MUTE", "KEY_RED"}

    # 16 eligible nodes pass; 17 fail closed.
    def make_nodes(count):
        return "".join(
            f'add device {i}: /dev/input/event{i}\n  name: "R{i}"\n  events:\n    KEY (0001): KEY_MENU\n'
            for i in range(1, count + 1)
        )

    assert len(remote.sources(make_nodes(16))) == 16
    assert remote.sources(make_nodes(17)) == {}
    assert not remote.sources(CAPS.decode() * 2)
    assert not remote.sources("x" * 65537)
    assert not remote.sources("getevent: Permission denied")

    # Diagnostics counts: eligible remotes and keyboard-like nodes that offered a supported key.
    assert remote.inventory_stats(SPLIT_CAPS.decode()) == {"eligible_sources": 2, "skipped_keyboard_sources": 2}
    assert remote.inventory_stats(CAPS.decode()) == {"eligible_sources": 1, "skipped_keyboard_sources": 1}
    assert remote.inventory_stats(make_nodes(16)) == {"eligible_sources": 16, "skipped_keyboard_sources": 0}
    empty_stats = {"eligible_sources": 0, "skipped_keyboard_sources": 0}
    for bad_report in (
        "x" * 65537,
        SPLIT_CAPS.decode() + "x" * 65536,
        SPLIT_CAPS.decode() * 2,
        make_nodes(17),
        SPLIT_CAPS.decode() + make_nodes(17),
    ):
        assert remote.inventory_stats(bad_report) == empty_stats

    for node, keys in [
        ("event32;id", ["KEY_RED"]),
        ("event0", ["KEY_A"]),
        ("event0", ["KEY_0"]),
        ("event0", ["KEY_ENTER"]),
        ("event0", ["KEY_UP"]),
        ("event0", ["KEY_HOME"]),
        ("event0", ["KEY_HOMEPAGE"]),
        ("event0", ["KEY_POWER"]),
        ("event0", []),
        ("event0", ["KEY_ASSIST"]),
        ("event0", ["KEY_ASSISTANT"]),
        ("event0", ["KEY_VOICECOMMAND"]),
    ]:
        try:
            remote.command(node, keys)
        except ValueError:
            continue
        raise AssertionError("unsafe remote selector accepted")

    async def detect_sh(script, feed):
        proc = await asyncio.create_subprocess_exec(
            "/bin/sh", "-c", "cat | " + script.split(" | ", 1)[1],
            stdin=asyncio.subprocess.PIPE, stdout=asyncio.subprocess.PIPE,
        )
        output, _ = await proc.communicate(feed)
        assert proc.returncode == 0, (proc.returncode, feed)
        return output

    # Single-node 2-arg and 1-arg command parity and TV-side shell filter.
    script = remote.command("event32", ["KEY_RED", "KEY_BACK"])
    b_single = remote.Binding("event32", found["event32"].identity, frozenset({"KEY_RED", "KEY_BACK"}), "Remote")
    assert remote.command([b_single]) == script
    assert "getevent -ql /dev/input/event32 " in script
    assert await detect_sh(
        script,
        b"EV_KEY KEY_RED DOWN  \nEV_KEY KEY_A DOWN\nEV_KEY KEY_RED REPEAT\n"
        b"EV_KEY KEY_BLUE UP\nEV_REL KEY_BACK UP\nEV_KEY KEY_RED UP\n",
    ) == b"KEY_RED DOWN\nKEY_RED UP\n"

    # Multi-node command filters each node strictly to its own keys.
    b_nav = remote.Binding("event32", split_found["event32"].identity, frozenset({"KEY_BACK"}), "SecretRemoteNav")
    b_cc = remote.Binding("event33", split_found["event33"].identity, frozenset({"KEY_MENU"}), "SecretConsumerControl")
    multi_script = remote.command([b_cc, b_nav])
    assert "getevent -ql 2>/dev/null |" in multi_script
    assert await detect_sh(
        multi_script,
        b"/dev/input/event32: EV_KEY KEY_BACK DOWN\n"
        b"/dev/input/event32: EV_KEY KEY_MENU DOWN\n"
        b"/dev/input/event33: EV_KEY KEY_MENU DOWN\n"
        b"/dev/input/event33: EV_KEY KEY_MENU REPEAT\n"
        b"/dev/input/event33: EV_KEY KEY_A DOWN\n"
        b"/dev/input/event99: EV_KEY KEY_BACK DOWN\n"
        b"/dev/input/event33: EV_KEY KEY_MENU DOWN extra\n"
        b"/dev/input/event32: EV_KEY KEY_BACK UP\n"
        b"/dev/input/event33: EV_KEY KEY_MENU UP\n",
    ) == b"KEY_BACK DOWN\nKEY_MENU DOWN\nKEY_BACK UP\nKEY_MENU UP\n"

    # Reject overlapping keys across bindings.
    try:
        remote.command([
            remote.Binding("event32", split_found["event32"].identity, frozenset({"KEY_BACK"})),
            remote.Binding("event33", split_found["event33"].identity, frozenset({"KEY_BACK"})),
        ])
    except ValueError:
        pass
    else:
        raise AssertionError("overlapping keys accepted")

    # Single-node and multi-node detect_command shell execution via /bin/sh.
    det_single = remote.detect_command({"event32": found["event32"]}, timeout_s=20)
    assert "timeout 20 getevent -ql /dev/input/event32 " in det_single
    assert await detect_sh(
        det_single,
        b"EV_KEY KEY_BACK UP\nEV_KEY KEY_A DOWN\nEV_KEY KEY_BACK REPEAT\n"
        b"EV_KEY KEY_BACK DOWN\nEV_KEY KEY_RED DOWN\n",
    ) == b"event32 KEY_BACK\n"

    det_multi = remote.detect_command(split_found, timeout_s=15)
    assert "timeout 15 getevent -ql 2>/dev/null |" in det_multi
    assert await detect_sh(
        det_multi,
        b"/dev/input/event32: EV_KEY KEY_MENU DOWN\n"
        b"/dev/input/event33: EV_KEY KEY_MENU UP\n"
        b"/dev/input/event33: EV_KEY KEY_MENU DOWN\n"
        b"/dev/input/event32: EV_KEY KEY_BACK DOWN\n",
    ) == b"event33 KEY_MENU\n"

    # An unsupported press on a listed remote node yields only the fixed word, after EOF.
    assert det_single.endswith('if [ "$saw" = 1 ]; then echo UNSUPPORTED; fi )')
    assert det_multi.endswith('if [ "$saw" = 1 ]; then echo UNSUPPORTED; fi )')
    assert await detect_sh(det_single, b"EV_KEY KEY_A DOWN\nEV_KEY KEY_POWER DOWN\n") == b"UNSUPPORTED\n"
    assert await detect_sh(det_single, b"EV_KEY 0000018e DOWN\nEV_KEY KEY_BACK DOWN\n") == b"event32 KEY_BACK\n"
    assert await detect_sh(det_single, b"") == b""
    assert await detect_sh(det_single, b"EV_KEY KEY_A UP\nEV_KEY KEY_BACK REPEAT\nEV_KEY KEY_A DOWN x\n") == b""
    assert await detect_sh(det_multi, b"/dev/input/event33: EV_KEY KEY_A DOWN\n") == b"UNSUPPORTED\n"
    assert await detect_sh(
        det_multi,
        b"/dev/input/event32: EV_KEY KEY_MENU DOWN\n/dev/input/event33: EV_KEY KEY_MUTE DOWN\n",
    ) == b"event33 KEY_MUTE\n"
    assert await detect_sh(det_multi, b"") == b""
    # Keyboard nodes (event5, event6) and unknown nodes are never listed, so never matched.
    assert await detect_sh(
        det_multi,
        b"/dev/input/event5: EV_KEY KEY_MUTE DOWN\n/dev/input/event6: EV_KEY KEY_A DOWN\n"
        b"/dev/input/event6: EV_KEY KEY_BACK DOWN\n/dev/input/event99: EV_KEY KEY_X DOWN\n",
    ) == b""
    print("PASS inventory_stats counts and detect_command's fixed UNSUPPORTED signal, never from keyboards")

    for bad_timeout in (0, 61, True, "20"):
        try:
            remote.detect_command(split_found, timeout_s=bad_timeout)
        except ValueError:
            continue
        raise AssertionError("invalid detect timeout accepted")

    # Binding merge & remove helpers.
    merged = remote.merge_detected_binding((), remote.DetectedButton("event32", "Nav", split_found["event32"].identity, "KEY_BACK"))
    merged = remote.merge_detected_binding(merged, remote.DetectedButton("event33", "CC", split_found["event33"].identity, "KEY_MENU"))
    assert len(merged) == 2 and merged[0].keys == {"KEY_BACK"} and merged[1].keys == {"KEY_MENU"}
    moved = remote.merge_detected_binding(merged, remote.DetectedButton("event33", "CC", split_found["event33"].identity, "KEY_BACK"))
    assert len(moved) == 1 and moved[0].node == "event33" and moved[0].keys == {"KEY_MENU", "KEY_BACK"}
    reset = remote.merge_detected_binding(moved, remote.DetectedButton("event33", "CC2", "f" * 64, "KEY_MUTE"))
    assert len(reset) == 1 and reset[0].keys == {"KEY_MUTE"} and reset[0].name == "CC2"
    assert remote.remove_keys_from_bindings(moved, {"KEY_MENU"})[0].keys == {"KEY_BACK"}
    assert remote.remove_keys_from_bindings(moved, {"KEY_MENU", "KEY_BACK"}) == ()

    # Xiaomi-shaped capability report, identity migration, and unique-identity node relocation.
    mi_found = remote.sources(XIAOMI_CAPS.decode())
    assert set(mi_found) == {"event0", "event2", "event5", "event6"}
    assert remote.inventory_stats(XIAOMI_CAPS.decode()) == {
        "eligible_sources": 4,
        "skipped_keyboard_sources": 1,
    }
    mi_cc = mi_found["event2"]
    for code in ("KEY_STOPCD", "KEY_EJECTCD", "KEY_SHUFFLE", "KEY_SEARCH", "KEY_EXIT", "KEY_WWW", "KEY_INFO", "KEY_AUDIO"):
        assert code in mi_cc.keys, code
    assert "KEY_VOICECOMMAND" not in mi_cc.keys and "KEY_ASSISTANT" not in mi_cc.keys

    migrated = remote.merge_detected_binding(
        (remote.Binding("event2", mi_cc.identity, frozenset({"KEY_BACK"}), mi_cc.name),),
        remote.DetectedButton("event7", mi_cc.name, mi_cc.identity, "KEY_INFO"),
    )
    assert len(migrated) == 1 and migrated[0].node == "event7" and migrated[0].keys == {"KEY_BACK", "KEY_INFO"}

    b_mi = remote.Binding("event2", mi_cc.identity, frozenset({"KEY_STOPCD", "KEY_INFO"}), mi_cc.name)
    res_exact, err_exact = remote.resolve_bindings((b_mi,), mi_found)
    assert err_exact is None and res_exact == (b_mi,)

    swapped_inv = {
        "event2": mi_found["event6"],
        "event7": mi_cc,
    }
    res_reloc, err_reloc = remote.resolve_bindings((b_mi,), swapped_inv)
    assert err_reloc is None and len(res_reloc) == 1 and res_reloc[0].node == "event7" and res_reloc[0].keys == b_mi.keys

    dup_inv = {"event7": mi_cc, "event8": mi_cc}
    assert remote.resolve_bindings((b_mi,), dup_inv) == (None, "source_changed")
    assert remote.resolve_bindings((b_mi,), {"event2": mi_found["event6"]}) == (None, "source_changed")
    assert remote.resolve_bindings((b_mi,), {"event6": mi_found["event6"]}) == (None, "source_missing")
    print("PASS split-node discovery, Xiaomi keys, unique-identity relocation, detect_command and binding helpers")

    # good-test: Google TV replacement remotes (iwinties/herald#24) get a Linux HID "Keyboard" suffix
    # despite having a full D-pad and no letter keys; keep skipping letter keyboards and non-D-pad keyboards.
    gtv_found = remote.sources(GOOGLE_TV_CAPS.decode())
    assert set(gtv_found) == {"event4", "event6", "event7", "event10"}, set(gtv_found)
    assert gtv_found["event6"].name == "Google TV Remote Keyboard"
    assert gtv_found["event6"].has_dpad is True
    assert gtv_found["event6"].keys == {
        "KEY_MUTE", "KEY_VOLUMEDOWN", "KEY_VOLUMEUP", "KEY_BACK", "KEY_SEARCH",
    }
    assert gtv_found["event6"].identity != gtv_found["event4"].identity
    assert remote.inventory_stats(GOOGLE_TV_CAPS.decode()) == {
        "eligible_sources": 4,
        "skipped_keyboard_sources": 2,
    }
    det_gtv = remote.detect_command(gtv_found, timeout_s=20)
    assert await detect_sh(
        det_gtv,
        b"/dev/input/event8: EV_KEY KEY_MUTE DOWN\n/dev/input/event9: EV_KEY KEY_BACK DOWN\n"
        b"/dev/input/event6: EV_KEY KEY_BACK DOWN\n",
    ) == b"event6 KEY_BACK\n"
    assert await detect_sh(det_gtv, b"/dev/input/event6: EV_KEY KEY_SPREADSHEET DOWN\n") == b"UNSUPPORTED\n"
    assert await detect_sh(
        det_gtv,
        b"/dev/input/event8: EV_KEY KEY_MUTE DOWN\n/dev/input/event9: EV_KEY KEY_BACK DOWN\n",
    ) == b""
    gtv_migrated = remote.merge_detected_binding(
        (remote.Binding("event4", gtv_found["event4"].identity, frozenset({"KEY_BACK"}), "Chromecast Remote"),),
        remote.DetectedButton("event6", gtv_found["event6"].name, gtv_found["event6"].identity, "KEY_BACK"),
    )
    assert len(gtv_migrated) == 1 and gtv_migrated[0].node == "event6" and gtv_migrated[0].keys == {"KEY_BACK"}
    print("PASS Google TV Remote Keyboard accepted (D-pad, no letters) while real/non-D-pad keyboards stay skipped")

    east.flags.update(edition="play", remote_keys_v1=False)
    entry = await pair(hass, east)
    box = entry.runtime_data
    assert box.adb_remote.state == "off"
    assert "skipped_keyboard_sources" not in box.adb_remote.status_snapshot()
    init_diag = await async_get_config_entry_diagnostics(hass, entry)
    assert "adb_remote" not in init_diag

    events = []
    cancel = hass.bus.async_listen(remote.EVENT, lambda event: events.append(event.data))
    devices = []
    expected_port = [5557]
    next_inventory = [SPLIT_CAPS]
    next_connect_error = [None]
    on_connect_hook = [None]
    manager = hass.config_entries.options
    registry = er.async_get(hass)

    def adb_entity_id(slug):
        return registry.async_get_entity_id("event", DOMAIN, f"{entry.entry_id}_adb_remote_{slug}")

    async def open_options():
        flow = await manager.async_init(entry.entry_id)
        flow = await manager.async_configure(flow["flow_id"], {"next_step_id": "tv_settings"})
        assert "adb_remote" in flow["menu_options"]
        return await manager.async_configure(flow["flow_id"], {"next_step_id": "adb_remote"})

    async def connect(hass, host, port, path):
        assert host == entry.data["host"] and port == expected_port[0]
        if on_connect_hook[0] is not None:
            on_connect_hook[0]()
        if next_connect_error[0] is not None:
            err = next_connect_error[0]
            next_connect_error[0] = None
            raise err
        device = Device(inventory=next_inventory[0], port=port)
        devices.append(device)
        return device

    with patch.object(adb_updater, "read_existing_key_fingerprint", new=AsyncMock(return_value="11:22:33:44")), \
         patch.object(adb_updater, "ensure_adb_key", new=AsyncMock(return_value=("fixture", "11:22:33:44"))) as key, \
         patch.object(adb_updater, "_connect_adb", side_effect=connect):
        # 1. First-time consent -> error re-render preserves fingerprint -> press-to-detect across 2 split nodes -> Save buttons.
        form = await open_options()
        assert form["step_id"] == "adb_remote"
        assert form["description_placeholders"]["fingerprint"] == "11:22:33:44"
        assert not key.called and not devices
        opts = dict(entry.options)

        next_connect_error[0] = adb_updater.AdbUpdateError("adb_auth_required", "auth")
        flow = await manager.async_configure(form["flow_id"], {"enabled": True, "port": 5557})
        assert flow["step_id"] == "adb_remote"
        assert flow["errors"] == {"base": "adb_auth_required"}
        assert flow["description_placeholders"]["fingerprint"] == "11:22:33:44"

        flow = await manager.async_configure(flow["flow_id"], {"enabled": True, "port": 5557})
        assert flow["step_id"] == "adb_remote_detect" and devices[0].closed
        assert flow["description_placeholders"]["buttons"] == "—"
        assert remote.OPTION not in entry.options

        # Screen-off form error on adb_remote_detect.
        box.data["screen_on"] = False
        flow = await manager.async_configure(flow["flow_id"], {})
        assert flow["step_id"] == "adb_remote_detect" and flow["errors"] == {"base": "tv_screen_off"}
        box.data["screen_on"] = True

        # Clean-EOF (20s timeout) form error on adb_remote_detect.
        before_devs = len(devices)

        async def feed_eof():
            await until(lambda: len(devices) > before_devs and len(devices[-1].commands) == 2)
            await devices[-1].queue.put(None)

        feeder = asyncio.create_task(feed_eof())
        flow = await manager.async_configure(flow["flow_id"], {})
        await feeder
        assert flow["step_id"] == "adb_remote_detect" and flow["errors"] == {"base": "no_adb_button"}
        assert devices[-1].closed

        # An unsupported press on a listed remote node is told apart from no press at all.
        before_devs = len(devices)

        async def feed_unsupported():
            await until(lambda: len(devices) > before_devs and len(devices[-1].commands) == 2)
            await devices[-1].queue.put(b"UNSUPPORTED\n")

        feeder = asyncio.create_task(feed_unsupported())
        flow = await manager.async_configure(flow["flow_id"], {})
        await feeder
        assert flow["step_id"] == "adb_remote_detect" and flow["errors"] == {"base": "unsupported_adb_button"}
        assert devices[-1].closed and remote.OPTION not in entry.options

        # ADB authorization during detect returns to the step that shows the MD5 fingerprint.
        before_devs = len(devices)
        next_connect_error[0] = adb_updater.AdbUpdateError("adb_auth_required", "auth")
        flow = await manager.async_configure(flow["flow_id"], {})
        assert flow["step_id"] == "adb_remote_setup", flow
        assert flow["errors"] == {"base": "adb_auth_required"}
        assert flow["description_placeholders"]["fingerprint"] == "11:22:33:44"
        assert len(devices) == before_devs and box.adb_remote._suspended == 0
        flow = await manager.async_configure(flow["flow_id"], {"enabled": True, "port": 5557})
        assert flow["step_id"] == "adb_remote_detect" and devices[-1].closed
        assert flow["description_placeholders"]["buttons"] == "—"
        print("PASS adb_remote_detect shows unsupported_adb_button and returns adb_auth_required to the fingerprint step")

        # Detect button 1 on node A (event32, KEY_BACK).
        before_devs = len(devices)

        async def feed_back():
            await until(lambda: len(devices) > before_devs and len(devices[-1].commands) == 2)
            await devices[-1].queue.put(b"event32 KEY_BACK\n")

        feeder = asyncio.create_task(feed_back())
        flow = await manager.async_configure(flow["flow_id"], {})
        await feeder
        assert flow["step_id"] == "adb_remote_detected"
        assert flow["description_placeholders"] == {
            "button": "Back",
            "remote": "SecretRemoteNav",
            "buttons": "Back",
        }
        assert flow["menu_options"] == ["adb_remote_save", "adb_remote_detect", "tv_settings"]
        assert remote.OPTION not in entry.options and devices[-1].closed

        # Detect another button on Consumer Control node B (event33, KEY_MENU).
        flow = await manager.async_configure(flow["flow_id"], {"next_step_id": "adb_remote_detect"})
        assert flow["step_id"] == "adb_remote_detect"
        assert flow["description_placeholders"]["buttons"] == "Back"
        before_devs = len(devices)

        async def feed_menu():
            await until(lambda: len(devices) > before_devs and len(devices[-1].commands) == 2)
            await devices[-1].queue.put(b"event33 KE")
            await devices[-1].queue.put(b"Y_MENU\n")

        feeder = asyncio.create_task(feed_menu())
        flow = await manager.async_configure(flow["flow_id"], {})
        await feeder
        assert flow["step_id"] == "adb_remote_detected"
        assert flow["description_placeholders"] == {
            "button": "Menu",
            "remote": "SecretConsumerControl",
            "buttons": "Back, Menu",
        }

        # Save buttons -> both AdbRemoteButton entities active and Monitor streams multi-node filter.
        flow = await manager.async_configure(flow["flow_id"], {"next_step_id": "adb_remote_save"})
        assert flow["type"] == "create_entry", flow
        assert {k: v for k, v in entry.options.items() if k != remote.OPTION} == opts
        assert len(entry.options[remote.OPTION]["bindings"]) == 2
        await until(lambda: len(devices[-1].commands) == 2 and devices[-1].commands[-1] == multi_script)
        await until(lambda: adb_entity_id("back") is not None and adb_entity_id("menu") is not None)
        back_eid = adb_entity_id("back")
        menu_eid = adb_entity_id("menu")
        assert hass.states.get(menu_eid).attributes["device_class"] == "button"
        assert hass.states.get(menu_eid).attributes["icon"] == "mdi:remote-tv"
        assert hass.states.get(menu_eid).attributes["event_types"] == [
            "single_press", "long_press_start", "long_press_end"
        ]
        assert box.adb_remote.state == "listening" and box.adb_remote.connects == 1

        # Deliver split-packet short tap + long hold over the active multi-node stream.
        dev = devices[-1]
        await dev.queue.put(b"KEY_MENU DOWN\r\nKEY_MENU DOWN\nKEY_ME")
        await dev.queue.put(b"NU UP\nKEY_BACK UP\nKEY_BACK DOWN\n")
        await until(lambda: len(events) >= 2)
        await dev.queue.put(b"KEY_BACK UP\n")
        await until(lambda: len(events) >= 3)
        assert [e["gesture"] for e in events] == ["single_press", "long_press_start", "long_press_end"]
        assert [e["key"] for e in events] == ["menu", "back", "back"]
        assert all(e["device_id"] == box.device_id and e["entry_id"] == entry.entry_id for e in events)
        await until(lambda: hass.states.get(menu_eid).attributes.get("event_type") == "single_press")
        await until(lambda: hass.states.get(back_eid).attributes.get("event_type") == "long_press_end")
        print("PASS press-to-detect multi-node flow, screen-off/timeout errors and EventEntity triggers")

        # 2. adb_remote_menu live status/entity/last-press readout + redacted diagnostics.
        menu_flow = await open_options()
        assert menu_flow["step_id"] == "adb_remote_menu"
        assert menu_flow["menu_options"] == [
            "adb_remote_detect", "adb_remote_remove", "adb_remote_actions", "adb_remote_manual", "adb_remote_setup", "tv_settings"
        ]
        status_text = menu_flow["description_placeholders"]["status"]
        status_lines = status_text.splitlines()
        assert status_lines[0] == "Listening"
        assert f"Back (SecretRemoteNav · `{back_eid}`)" in status_lines[1]
        assert f"Menu (SecretConsumerControl · `{menu_eid}`)" in status_lines[1]
        assert status_lines[2].startswith("Last press · Back (long_press_end, ")
        await manager.async_configure(menu_flow["flow_id"], {"next_step_id": "tv_settings"})

        diag = await async_get_config_entry_diagnostics(hass, entry)
        assert diag["adb_remote"]["configured"] is True
        assert diag["adb_remote"]["state"] == "listening"
        assert diag["adb_remote"]["source_count"] == 2
        assert diag["adb_remote"]["keys"] == ["back", "menu"]
        assert diag["adb_remote"]["events_fired"] == 3
        assert diag["adb_remote"]["last_event"]["key"] == "back"
        assert diag["adb_remote"]["last_event"]["gesture"] == "long_press_end"
        assert diag["adb_remote"]["skipped_keyboard_sources"] == 2
        assert box.adb_remote.status_snapshot()["skipped_keyboard_sources"] == 2
        diag_json = json.dumps(diag)
        assert "SecretRemoteNav" not in diag_json and "SecretConsumerControl" not in diag_json
        assert "USB Keyboard" not in diag_json and "Typing Pad" not in diag_json
        assert "event5" not in json.dumps(diag["adb_remote"]) and "event6" not in json.dumps(diag["adb_remote"])
        assert entry.data["host"] not in json.dumps(diag["adb_remote"])
        print("PASS adb_remote_menu live status/entity/last-press readout and redacted diagnostics")

        # 3. Monitor.suspend() closes active ADB device BEFORE detect_button opens a new connection.
        active_dev = devices[-1]
        assert not active_dev.closed
        suspended_verified = []

        def check_suspended():
            if not suspended_verified:
                assert active_dev.closed, "active monitor device was not closed before detect_button connected"
                assert box.adb_remote.state == "paused_setup"
                suspended_verified.append(True)

        on_connect_hook[0] = check_suspended
        before_devs = len(devices)

        async def feed_vol():
            await until(lambda: len(devices) > before_devs and len(devices[-1].commands) == 2)
            await devices[-1].queue.put(b"event33 KEY_VOLUMEUP\n")

        feeder = asyncio.create_task(feed_vol())
        det = await remote.detect_button(box, 5557, timeout_s=5)
        await feeder
        on_connect_hook[0] = None
        assert suspended_verified == [True]
        assert det == remote.DetectedButton(
            "event33", "SecretConsumerControl", split_found["event33"].identity, "KEY_VOLUMEUP"
        )
        # Monitor automatically resumes listening after suspend() exits.
        await until(lambda: not devices[-1].closed and box.adb_remote.state == "listening")

        # detect_button() reports the fixed unsupported signal, even split across packets.
        before_devs = len(devices)

        async def feed_unsupported_split():
            await until(lambda: len(devices) > before_devs and len(devices[-1].commands) == 2)
            await devices[-1].queue.put(b"UNSUPP")
            await devices[-1].queue.put(b"ORTED\r\n")

        feeder = asyncio.create_task(feed_unsupported_split())
        try:
            await remote.detect_button(box, 5557, timeout_s=5)
        except remote.AdbRemoteDetectError as exc:
            assert exc.code == "unsupported_adb_button"
        else:
            raise AssertionError("expected unsupported_adb_button from detect_button")
        await feeder
        await until(lambda: not devices[-1].closed and box.adb_remote.state == "listening")

        # Cancelling a detect_button() caller mid-suspend teardown resets _suspended and resumes Monitor.
        slow_dev = devices[-1]
        slow_dev.close_gate = asyncio.Event()
        cancelled_caller = asyncio.create_task(remote.detect_button(box, 5557, timeout_s=5))
        await slow_dev.closing.wait()
        assert box.adb_remote._suspended == 1 and box.adb_remote.state == "paused_setup"
        cancelled_caller.cancel()
        try:
            await cancelled_caller
        except asyncio.CancelledError:
            pass
        else:
            raise AssertionError("expected CancelledError from cancelled detect_button caller")
        slow_dev.close_gate.set()
        assert box.adb_remote._suspended == 0
        await until(
            lambda: devices[-1] is not slow_dev
            and not devices[-1].closed
            and box.adb_remote.state == "listening"
        )

        # detect_button() propagates AdbUpdateError('adb_auth_required') unchanged and resumes Monitor.
        next_connect_error[0] = adb_updater.AdbUpdateError("adb_auth_required", "auth")
        try:
            await remote.detect_button(box, 5557, timeout_s=5)
        except adb_updater.AdbUpdateError as exc:
            assert exc.code == "adb_auth_required"
        else:
            raise AssertionError("expected AdbUpdateError('adb_auth_required') from detect_button")
        assert box.adb_remote._suspended == 0
        await until(lambda: not devices[-1].closed and box.adb_remote.state == "listening")

        # detect_button() error precedence: remote_unavailable beats tv_screen_off.
        with patch.dict(box.data, {"screen_on": False, "pro": False}):
            try:
                await remote.detect_button(box, 5557, timeout_s=5)
            except remote.AdbRemoteDetectError as exc:
                assert exc.code == "remote_unavailable"
            else:
                raise AssertionError("expected remote_unavailable over tv_screen_off")
        print("PASS Monitor.suspend() socket release and detect_button error precedence")

        # 4. adb_remote_remove partial and last-button removal.
        menu_flow = await open_options()
        flow = await manager.async_configure(menu_flow["flow_id"], {"next_step_id": "adb_remote_remove"})
        assert flow["step_id"] == "adb_remote_remove"
        flow = await manager.async_configure(flow["flow_id"], {"keys": []})
        assert flow["step_id"] == "adb_remote_remove" and flow["errors"] == {"base": "select_adb_button"}
        flow = await manager.async_configure(flow["flow_id"], {"keys": ["KEY_BACK"]})
        assert flow["type"] == "create_entry"
        await until(lambda: adb_entity_id("back") is None and adb_entity_id("menu") is not None)
        assert len(entry.options[remote.OPTION]["bindings"]) == 1

        menu_flow = await open_options()
        flow = await manager.async_configure(menu_flow["flow_id"], {"next_step_id": "adb_remote_remove"})
        flow = await manager.async_configure(flow["flow_id"], {"keys": ["KEY_MENU"]})
        assert flow["type"] == "create_entry" and remote.OPTION not in entry.options
        await until(lambda: adb_entity_id("menu") is None and box.adb_remote.state == "off")
        print("PASS adb_remote_remove partial and last-button removal")

        # 5. adb_remote_manual friendly-label fallback, multi-node merge, and port update via adb_remote_setup.
        seed_cfg = remote.serialize_config(entry.data["host"], 5557, [b_nav])
        hass.config_entries.async_update_entry(entry, options={**opts, remote.OPTION: seed_cfg})
        await until(lambda: adb_entity_id("back") is not None and box.adb_remote.state == "listening")

        menu_flow = await open_options()
        flow = await manager.async_configure(menu_flow["flow_id"], {"next_step_id": "adb_remote_manual"})
        assert flow["step_id"] == "adb_remote_source"
        flow = await manager.async_configure(flow["flow_id"], {"node": "event33"})
        assert flow["step_id"] == "adb_remote_keys"
        # Verify friendly labels are offered instead of raw KEY_* codes.
        keys_selector = next(iter(flow["data_schema"].schema.values()))
        offered_labels = {opt["value"]: opt["label"] for opt in keys_selector.config["options"]}
        assert offered_labels["KEY_MENU"] == "Menu" and offered_labels["KEY_VOLUMEUP"] == "Volume up"
        flow = await manager.async_configure(flow["flow_id"], {"keys": ["KEY_MENU", "KEY_VOLUMEUP"]})
        assert flow["type"] == "create_entry"
        await until(
            lambda: adb_entity_id("back") is not None
            and adb_entity_id("menu") is not None
            and adb_entity_id("volumeup") is not None
        )

        # Updating port via adb_remote_setup keeps matching bindings and saves immediately.
        expected_port[0] = 5558
        menu_flow = await open_options()
        flow = await manager.async_configure(menu_flow["flow_id"], {"next_step_id": "adb_remote_setup"})
        assert flow["step_id"] == "adb_remote_setup"
        flow = await manager.async_configure(flow["flow_id"], {"enabled": True, "port": 5558})
        assert flow["type"] == "create_entry" and entry.options[remote.OPTION]["port"] == 5558
        await until(lambda: devices[-1].port == 5558 and box.adb_remote.state == "listening")

        # Mid-flow eligibility drop before adb_remote_save routes back to adb_remote_setup with error.
        menu_flow = await open_options()
        flow = await manager.async_configure(menu_flow["flow_id"], {"next_step_id": "adb_remote_detect"})
        before_devs = len(devices)

        async def feed_mute():
            await until(lambda: len(devices) > before_devs and len(devices[-1].commands) == 2)
            await devices[-1].queue.put(b"event33 KEY_MUTE\n")

        feeder = asyncio.create_task(feed_mute())
        flow = await manager.async_configure(flow["flow_id"], {})
        await feeder
        assert flow["step_id"] == "adb_remote_detected"
        box.data["pro"] = False
        box.async_update_listeners()
        await until(lambda: box.adb_remote.state == "paused_ineligible")
        flow = await manager.async_configure(flow["flow_id"], {"next_step_id": "adb_remote_save"})
        assert flow["step_id"] == "adb_remote_setup" and flow["errors"] == {"base": "remote_unavailable"}
        assert "KEY_MUTE" not in remote.configured(box).keys
        print("PASS adb_remote_manual friendly labels, port update and mid-flow eligibility guard")

        # 6. Post-downgrade disable via adb_remote_menu -> adb_remote_setup (entities stay unavailable until disabled).
        menu_eid = adb_entity_id("menu")
        assert menu_eid is not None and hass.states.get(menu_eid).state == "unavailable"
        menu_flow = await open_options()
        assert menu_flow["step_id"] == "adb_remote_menu"
        assert menu_flow["menu_options"] == ["adb_remote_setup", "tv_settings"]
        assert menu_flow["description_placeholders"]["status"].startswith(
            "Paused · Herald Pro or TV connection unavailable"
        )
        flow = await manager.async_configure(menu_flow["flow_id"], {"next_step_id": "adb_remote_setup"})
        assert flow["step_id"] == "adb_remote_setup"
        result = await manager.async_configure(flow["flow_id"], {"enabled": False, "port": 5558})
        assert result["type"] == "create_entry" and remote.OPTION not in entry.options
        await until(lambda: adb_entity_id("menu") is None and adb_entity_id("back") is None)
        assert box.adb_remote.state == "off"
        print("PASS post-downgrade disable via adb_remote_menu -> adb_remote_setup")

        # 7. Legacy v0.9.4 dict compatibility, malformed edge, stale timer, standby availability, source errors and unload.
        box.data["pro"] = True
        expected_port[0] = 5557
        next_inventory[0] = CAPS
        legacy_cfg = {
            "host": entry.data["host"],
            "port": 5557,
            "node": "event32",
            "identity": found["event32"].identity,
            "keys": ["KEY_BACK", "KEY_RED"],
        }
        hass.config_entries.async_update_entry(entry, options={**opts, remote.OPTION: legacy_cfg})
        await until(lambda: len(devices[-1].commands) == 2 and devices[-1].commands[-1] == script)
        await until(lambda: adb_entity_id("red") is not None and adb_entity_id("back") is not None)
        red_eid = adb_entity_id("red")
        menu_flow = await open_options()
        assert f"Red (`{red_eid}`)" in menu_flow["description_placeholders"]["status"]
        assert "()" not in menu_flow["description_placeholders"]["status"]
        await manager.async_configure(menu_flow["flow_id"], {"next_step_id": "tv_settings"})

        cur_dev = devices[-1]
        pre_events = len(events)
        await cur_dev.queue.put(b"KEY_RED DOWN\nKEY_A DOWN\n")
        await until(lambda: cur_dev.closed)
        await until(lambda: devices[-1] is not cur_dev and len(devices[-1].commands) == 2)
        assert len(events) == pre_events

        await devices[-1].queue.put(b"KEY_RED DOWN\n")
        await asyncio.sleep(0.06)
        box.data["screen_on"] = False
        box.async_update_listeners()
        await until(lambda: devices[-1].closed and box.adb_remote.state == "paused_screen_off")
        # Standby keeps entity available without churn.
        assert hass.states.get(red_eid).state != "unavailable"
        await asyncio.sleep(0.55)
        assert len(events) == pre_events

        box.data["screen_on"] = True
        for field, value in [("pro", False), ("edition", "tizen"), ("edition", "unknown")]:
            with patch.dict(box.data, {field: value}):
                assert remote.selection(box) is None
        box.async_update_listeners()
        await until(lambda: not devices[-1].closed and len(devices[-1].commands) == 2)

        before = len(devices)
        hass.config_entries.async_update_entry(
            entry, options={**opts, remote.OPTION: dict(legacy_cfg, identity="0" * 64)}
        )
        await until(lambda: len(devices) > before and devices[-1].closed and box.adb_remote.last_error == "source_changed")
        assert box.adb_remote.state == "error" and len(devices[-1].commands) == 1

        # Shifted node with the same live identity relocates and keeps listening on event32.
        before = len(devices)
        hass.config_entries.async_update_entry(
            entry, options={**opts, remote.OPTION: dict(legacy_cfg, node="event99")}
        )
        await until(
            lambda: len(devices) > before
            and len(devices[-1].commands) == 2
            and box.adb_remote.state == "listening"
        )
        assert "getevent -ql /dev/input/event32 " in devices[-1].commands[-1]
        pre_reloc_events = len(events)
        await devices[-1].queue.put(b"KEY_RED DOWN\nKEY_RED UP\n")
        await until(lambda: len(events) > pre_reloc_events)
        assert events[-1]["key"] == "red" and events[-1]["gesture"] == "single_press"

        # Missing node whose identity is also absent fails closed with source_missing.
        before = len(devices)
        hass.config_entries.async_update_entry(
            entry, options={**opts, remote.OPTION: dict(legacy_cfg, node="event99", identity="0" * 64)}
        )
        await until(lambda: len(devices) > before and devices[-1].closed and box.adb_remote.last_error == "source_missing")
        assert box.adb_remote.state == "error"

        # Xiaomi fixture: physical remote sorted first, KEY_STOPCD detects and emits stopcd, port update relocates shifted node.
        next_inventory[0] = XIAOMI_CAPS
        menu_flow = await open_options()
        flow = await manager.async_configure(menu_flow["flow_id"], {"next_step_id": "adb_remote_manual"})
        assert flow["step_id"] == "adb_remote_source"
        src_selector = next(iter(flow["data_schema"].schema.values()))
        ordered_nodes = [opt["value"] for opt in src_selector.config["options"]]
        assert ordered_nodes == ["event2", "event0", "event6", "event5"], ordered_nodes
        await manager.async_configure(flow["flow_id"], {"node": "event2"})

        before_devs = len(devices)

        async def feed_stopcd():
            await until(lambda: len(devices) > before_devs and len(devices[-1].commands) == 2)
            await devices[-1].queue.put(b"event2 KEY_STOPCD\n")

        feeder = asyncio.create_task(feed_stopcd())
        det_mi = await remote.detect_button(box, 5557, timeout_s=5)
        await feeder
        assert det_mi == remote.DetectedButton("event2", mi_cc.name, mi_cc.identity, "KEY_STOPCD")

        mi_shifted_cfg = remote.serialize_config(
            entry.data["host"],
            5557,
            [remote.Binding("event9", mi_cc.identity, frozenset({"KEY_STOPCD"}), mi_cc.name)],
        )
        before = len(devices)
        hass.config_entries.async_update_entry(entry, options={**opts, remote.OPTION: mi_shifted_cfg})
        await until(
            lambda: len(devices) > before
            and len(devices[-1].commands) == 2
            and box.adb_remote.state == "listening"
        )
        assert "getevent -ql /dev/input/event2 " in devices[-1].commands[-1]
        pre_mi_events = len(events)
        await devices[-1].queue.put(b"KEY_STOPCD DOWN\nKEY_STOPCD UP\n")
        await until(lambda: len(events) > pre_mi_events)
        assert events[-1]["key"] == "stopcd" and events[-1]["gesture"] == "single_press"
        assert adb_entity_id("stopcd") is not None

        expected_port[0] = 5559
        menu_flow = await open_options()
        flow = await manager.async_configure(menu_flow["flow_id"], {"next_step_id": "adb_remote_setup"})
        flow = await manager.async_configure(flow["flow_id"], {"enabled": True, "port": 5559})
        assert flow["type"] == "create_entry"
        assert entry.options[remote.OPTION]["port"] == 5559
        assert entry.options[remote.OPTION]["bindings"][0]["node"] == "event2"
        print("PASS Xiaomi detection/events, physical-first source ordering, and identity node relocation")

        # Google TV Remote Keyboard sorts ahead of virtual-remote and detects presses cleanly.
        next_inventory[0] = GOOGLE_TV_CAPS
        menu_flow = await open_options()
        flow = await manager.async_configure(menu_flow["flow_id"], {"next_step_id": "adb_remote_manual"})
        assert flow["step_id"] == "adb_remote_source", flow
        src_selector = next(iter(flow["data_schema"].schema.values()))
        gtv_ordered = [opt["value"] for opt in src_selector.config["options"]]
        assert gtv_ordered == ["event4", "event7", "event6", "event10"], gtv_ordered
        before_devs = len(devices)

        async def feed_gtv_back():
            await until(lambda: len(devices) > before_devs and len(devices[-1].commands) == 2)
            await devices[-1].queue.put(b"event6 KEY_BACK\n")

        feeder = asyncio.create_task(feed_gtv_back())
        det_gtv_btn = await remote.detect_button(box, 5559, timeout_s=5)
        await feeder
        assert det_gtv_btn == remote.DetectedButton(
            "event6", "Google TV Remote Keyboard", gtv_found["event6"].identity, "KEY_BACK"
        )
        expected_port[0] = 5557
        next_inventory[0] = CAPS
        print("PASS Google TV Remote Keyboard end-to-end detection and physical-first source ordering")

        before = len(devices)
        hass.config_entries.async_update_entry(entry, options={**opts, remote.OPTION: legacy_cfg})
        await until(lambda: len(devices) > before and len(devices[-1].commands) == 2 and box.adb_remote.state == "listening")
        assert box.adb_remote.status_snapshot()["skipped_keyboard_sources"] == 1

        # A clean EOF right after connecting is still a stream error with backoff.
        assert remote._CLEAN_ROLLOVER_MIN_S == 60.0
        cur_dev = devices[-1]
        before_reconnects = box.adb_remote.reconnects
        await cur_dev.queue.put(None)
        await until(lambda: cur_dev.closed)
        assert box.adb_remote.state == "error" and box.adb_remote.last_error == "stream_error"
        assert box.adb_remote.reconnects == before_reconnects + 1
        assert box.adb_remote.status_snapshot()["last_error"] == "stream_error"
        await until(lambda: devices[-1] is not cur_dev and len(devices[-1].commands) == 2
                    and box.adb_remote.state == "listening")
        assert box.adb_remote.last_error is None

        # A clean EOF after a healthy run is the routine rollover: reconnect, no error.
        with patch.object(remote, "_CLEAN_ROLLOVER_MIN_S", 0.0):
            cur_dev = devices[-1]
            before_reconnects = box.adb_remote.reconnects
            await cur_dev.queue.put(None)
            await until(lambda: cur_dev.closed)
            assert box.adb_remote.state == "connecting" and box.adb_remote.last_error is None
            assert box.adb_remote.reconnects == before_reconnects + 1
            assert "last_error" not in box.adb_remote.status_snapshot()
        await until(lambda: devices[-1] is not cur_dev and len(devices[-1].commands) == 2
                    and box.adb_remote.state == "listening")
        assert box.adb_remote.last_error is None
        print("PASS clean rollover reconnects without stream_error; an immediate clean EOF still backs off")
        assert await hass.config_entries.async_unload(entry.entry_id)
        await until(lambda: devices[-1].closed)
        cancel()
        print("PASS legacy v0.9.4 compat, reconnect, malformed edge, stale timer, standby, source errors and unload")


if __name__ == "__main__":
    run(exercise)
