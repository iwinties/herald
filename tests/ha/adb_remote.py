"""Offline Home Assistant + fake transport, never a live ADB connection."""

import asyncio
from unittest.mock import AsyncMock, patch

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


class Device:
    def __init__(self):
        self.commands = []
        self.queue = asyncio.Queue()
        self.closed = False
        self.inventory = CAPS

    async def streaming_shell(self, command, **kwargs):
        self.commands.append(command)
        if command == "getevent -lp 2>/dev/null | tr -d '*'":
            yield self.inventory[:15]
            yield self.inventory[15:]
            return
        while (chunk := await self.queue.get()) is not None:
            yield chunk

    async def close(self):
        self.closed = True


async def exercise(hass, east, west, root):
    from custom_components.herald import adb_remote as remote, adb_updater

    found = remote.sources(CAPS.decode())
    assert list(found) == ["event32"]
    assert found["event32"].keys == {"KEY_RED", "KEY_VOLUMEUP", "KEY_MENU", "KEY_BACK"}
    assert not remote.sources(CAPS.decode() * 2)
    assert not remote.sources("x" * 65537)
    assert not remote.sources("getevent: Permission denied")
    for node, keys in [("event32;id", ["KEY_RED"]), ("event0", ["KEY_A"]),
                       ("event0", ["KEY_POWER"]), ("event0", []), ("event0", ["KEY_ASSIST"])]:
        try:
            remote.command(node, keys)
        except ValueError:
            continue
        raise AssertionError("unsafe remote selector accepted")
    # Execute the same device-side filter with a fixture producer in place of Android.
    script = remote.command("event32", ["KEY_RED", "KEY_BACK"])
    assert "getevent -ql /dev/input/event32 " in script
    proc = await asyncio.create_subprocess_exec(
        "/bin/sh", "-c", "cat | " + script.split(" | ", 1)[1],
        stdin=asyncio.subprocess.PIPE, stdout=asyncio.subprocess.PIPE,
    )
    output, _ = await proc.communicate(
        b"EV_KEY KEY_RED DOWN  \nEV_KEY KEY_A DOWN\nEV_KEY KEY_RED REPEAT\n"
        b"EV_KEY KEY_BLUE UP\nEV_REL KEY_BACK UP\nEV_KEY KEY_RED UP\n"
    )
    assert proc.returncode == 0 and output == b"KEY_RED DOWN\nKEY_RED UP\n"
    print("PASS dedicated remote discovery, restricted commands and TV-side filtering")

    east.flags.update(edition="play", remote_keys_v1=False)
    entry = await pair(hass, east)
    box = entry.runtime_data
    events = []
    cancel = hass.bus.async_listen(remote.EVENT, lambda event: events.append(event.data))
    devices = []
    manager = hass.config_entries.options

    async def open_options():
        flow = await manager.async_init(entry.entry_id)
        flow = await manager.async_configure(flow["flow_id"], {"next_step_id": "tv_settings"})
        assert "adb_remote" in flow["menu_options"]
        return await manager.async_configure(flow["flow_id"], {"next_step_id": "adb_remote"})

    async def connect(hass, host, port, path):
        assert host == entry.data["host"] and port == 5557
        device = Device()
        devices.append(device)
        return device

    with patch.object(adb_updater, "ensure_adb_key", new=AsyncMock(return_value=("fixture", "test"))) as key, \
         patch.object(adb_updater, "_connect_adb", side_effect=connect):
        form = await open_options()
        assert not key.called and not devices
        opts = dict(entry.options)
        flow = await manager.async_configure(form["flow_id"], {"enabled": True, "port": 5557})
        assert flow["step_id"] == "adb_remote_source" and devices[0].closed
        flow = await manager.async_configure(flow["flow_id"], {"node": "event32"})
        assert flow["step_id"] == "adb_remote_keys" and not entry.options.get(remote.OPTION)
        flow = await manager.async_configure(flow["flow_id"], {"keys": ["KEY_RED", "KEY_BACK"]})
        assert flow["type"] == "create_entry", flow
        cfg = entry.options[remote.OPTION]
        assert {k: v for k, v in entry.options.items() if k != remote.OPTION} == opts
        await until(lambda: len(devices) == 2 and len(devices[-1].commands) == 2)
        dev = devices[-1]
        assert dev.commands[-1] == script
        await dev.queue.put(b"KEY_RED DOWN\r\nKEY_RED DOWN\nKEY_R")
        await dev.queue.put(b"ED UP\nKEY_BACK UP\nKEY_BACK DOWN\n")
        await until(lambda: len(events) >= 2)
        await dev.queue.put(b"KEY_BACK UP\n")
        await until(lambda: len(events) >= 3)
        assert [e["gesture"] for e in events] == ["single_press", "long_press_start", "long_press_end"]
        assert [e["key"] for e in events] == ["red", "back", "back"]
        assert all(e["device_id"] == box.device_id and e["entry_id"] == entry.entry_id for e in events)
        print("PASS Play without Accessibility, separate opt-in, paired short and held events")
        await dev.queue.put(b"KEY_RED DOWN\nKEY_A DOWN\n")
        await until(lambda: dev.closed)
        await until(lambda: len(devices) == 3 and len(devices[-1].commands) == 2)
        assert len(events) == 3
        await devices[-1].queue.put(b"KEY_RED DOWN\n")
        await asyncio.sleep(0.06)
        box.data["screen_on"] = False
        box.async_update_listeners()
        await until(lambda: devices[-1].closed)
        await asyncio.sleep(0.55)
        assert len(events) == 3
        box.data["screen_on"] = True
        for field, value in [("pro", False), ("edition", "tizen"), ("edition", "unknown")]:
            with patch.dict(box.data, {field: value}):
                assert remote.selection(box) is None
        box.async_update_listeners()
        await until(lambda: len(devices) == 4 and len(devices[-1].commands) == 2)
        box.data["pro"] = False
        box.async_update_listeners()
        await until(lambda: devices[-1].closed)
        form = await open_options()
        result = await manager.async_configure(form["flow_id"], {"enabled": False, "port": 5557})
        assert result["type"] == "create_entry" and remote.OPTION not in entry.options
        box.data["pro"] = True
        hass.config_entries.async_update_entry(entry, options={**opts, remote.OPTION: dict(cfg, identity="0"*64)})
        await until(lambda: len(devices) == 5 and devices[-1].closed)
        assert len(devices[-1].commands) == 1
        hass.config_entries.async_update_entry(entry, options={**opts, remote.OPTION: cfg})
        await until(lambda: len(devices) == 6 and len(devices[-1].commands) == 2)
        assert await hass.config_entries.async_unload(entry.entry_id)
        await until(lambda: devices[-1].closed)
        cancel()
        print("PASS reconnect, malformed edge, stale timer, screen, tier, downgrade disable, source change and unload")


if __name__ == "__main__":
    run(exercise)
