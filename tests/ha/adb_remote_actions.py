"""Remote buttons (ADB) → Button actions: a button press or hold runs a tile or an action
(PLAN-20261224-quick-controls-more). Offline Home Assistant and a fake transport, never a live ADB connection."""

import asyncio
from unittest.mock import AsyncMock, patch

from adb_remote import CAPS, Device
from fake_herald import pair, run, until

TILE_DEN = {"type": "tile", "entity_id": "light.den"}
CAMERAS = {"type": "action", "entity_id": "script.cameras"}
NIGHT = {"type": "herald", "action": "set_viewing_mode:night"}


def fields(flow):
    return {str(marker): (marker, value) for marker, value in flow["data_schema"].schema.items()}


async def exercise(hass, east, west, root):
    from custom_components.herald import adb_remote as remote, adb_updater, remote_actions
    from homeassistant.data_entry_flow import InvalidData

    hass.states.async_set("light.den", "on", {"friendly_name": "Den"})
    hass.states.async_set("script.cameras", "off", {"friendly_name": "Cameras"})
    east.flags.update(edition="play", remote_keys_v1=False)
    east.flags["viewing_v1"] = True
    entry = await pair(hass, east)
    box = entry.runtime_data
    hass.config_entries.async_update_entry(entry, options={**entry.options, "quick_controls": ["light.den"]})
    await hass.async_block_till_done()
    await until(lambda: box.quick_controls._entities == ["light.den"])

    calls, events, devices = [], [], []

    async def called(call):
        calls.append((call.domain, call.service, dict(call.data)))

    for domain, service in (("homeassistant", "toggle"), ("script", "turn_on")):
        hass.services.async_register(domain, service, called)
    cancel = hass.bus.async_listen(remote.EVENT, lambda event: events.append(event.data))

    async def connect(hass, host, port, path):
        device = Device(inventory=CAPS, port=port)
        devices.append(device)
        return device

    found = remote.sources(CAPS.decode())
    monitored = {"host": entry.data["host"], "port": 5557, "node": "event32",
                 "identity": found["event32"].identity, "keys": ["KEY_BACK", "KEY_RED"]}

    with patch.object(adb_updater, "read_existing_key_fingerprint", new=AsyncMock(return_value="11:22:33:44")), \
         patch.object(adb_updater, "ensure_adb_key", new=AsyncMock(return_value=("fixture", "11:22:33:44"))), \
         patch.object(adb_updater, "_connect_adb", side_effect=connect):
        hass.config_entries.async_update_entry(entry, options={
            **entry.options, remote.OPTION: monitored,
            remote_actions.ADB_OPTION: {"red": {"press": TILE_DEN, "hold": CAMERAS}},
        })
        await until(lambda: devices and len(devices[-1].commands) == 2 and box.adb_remote.state == "listening")

        async def stream(chunk, *, held=False):
            before = len(events)
            await devices[-1].queue.put(chunk)
            if held:
                await until(lambda: len(events) > before)
                await devices[-1].queue.put(b"KEY_RED UP\n")
                await until(lambda: len(events) > before + 1)
            else:
                await until(lambda: len(events) > before)
            await hass.async_block_till_done()

        # (1) A press runs the tile, a hold runs the script once; the button event still fires.
        await stream(b"KEY_RED DOWN\nKEY_RED UP\n")
        await until(lambda: len(calls) == 1)
        assert calls[-1] == ("homeassistant", "toggle", {"entity_id": "light.den"}), calls
        assert events[-1]["key"] == "red" and events[-1]["gesture"] == "single_press"
        await stream(b"KEY_RED DOWN\n", held=True)
        await until(lambda: len(calls) == 2)
        assert calls[-1] == ("script", "turn_on", {"entity_id": "script.cameras"}), calls
        assert [e["gesture"] for e in events[-2:]] == ["long_press_start", "long_press_end"]
        await asyncio.sleep(0.3)
        assert len(calls) == 2, calls
        await stream(b"KEY_BACK DOWN\nKEY_BACK UP\n")
        await asyncio.sleep(0.3)
        assert len(calls) == 2, calls
        print("PASS a bound button press runs its tile, a hold runs its script once and the event still fires")

        # (2) Guest, Free and a button that is no longer monitored run nothing.
        with patch.dict(box.data, {"viewing_mode": "guest"}):
            assert remote_actions.dispatch_adb(box, "red", "single_press") is False
        with patch.dict(box.data, {"pro": False}):
            assert remote_actions.dispatch_adb(box, "red", "single_press") is False
        hass.config_entries.async_update_entry(entry, options={
            **entry.options, remote_actions.ADB_OPTION: {"red": {"press": TILE_DEN}, "menu": {"press": CAMERAS}},
        })
        await hass.async_block_till_done()
        assert remote_actions.dispatch_adb(box, "menu", "single_press") is False
        assert remote_actions.dispatch_adb(box, "red", "long_press_end") is False
        assert remote_actions.dispatch_adb(box, "red", "multi_press") is False
        await hass.async_block_till_done()
        assert len(calls) == 2, calls
        print("PASS Guest, Free, an unmonitored button and gestures without a slot run nothing")

        # (3) The options flow saves and removes a button's actions.
        hass.config_entries.async_update_entry(entry, options={
            **entry.options, remote_actions.ADB_OPTION: {"red": {"press": TILE_DEN}},
        })
        await hass.async_block_till_done()
        manager = hass.config_entries.options

        async def open_actions():
            flow = await manager.async_init(entry.entry_id)
            flow = await manager.async_configure(flow["flow_id"], {"next_step_id": "tv_settings"})
            flow = await manager.async_configure(flow["flow_id"], {"next_step_id": "adb_remote"})
            assert flow["step_id"] == "adb_remote_menu", flow
            assert flow["menu_options"].index("adb_remote_actions") == flow["menu_options"].index("adb_remote_remove") + 1
            flow = await manager.async_configure(flow["flow_id"], {"next_step_id": "adb_remote_actions"})
            assert flow["step_id"] == "adb_remote_actions", flow
            return flow

        flow = await open_actions()
        offered = [(o["value"], o["label"]) for o in fields(flow)["button"][1].config["options"]]
        assert offered == [("red", "Red ✓"), ("back", "Back")], offered
        flow = await manager.async_configure(flow["flow_id"], {"button": "red"})
        assert flow["step_id"] == "adb_remote_actions_kinds", flow
        assert fields(flow)["press"][0].default() == "tile" and fields(flow)["hold"][0].default() == "none"
        flow = await manager.async_configure(flow["flow_id"], {"press": "herald", "hold": "none"})
        assert flow["step_id"] == "adb_remote_actions_targets" and set(fields(flow)) == {"press"}, flow
        values = [o["value"] for o in fields(flow)["press"][1].config["options"]]
        assert "set_viewing_mode:night" in values, values
        try:
            await manager.async_configure(flow["flow_id"], {"press": "set_viewing_mode:bogus"})
        except InvalidData:
            pass
        else:
            raise AssertionError("an action the TV does not offer was accepted")
        flow = await manager.async_configure(flow["flow_id"], {"press": "set_viewing_mode:night"})
        assert flow["type"] == "create_entry", flow
        assert entry.options[remote_actions.ADB_OPTION] == {"red": {"press": NIGHT}}, entry.options
        flow = await open_actions()
        flow = await manager.async_configure(flow["flow_id"], {"button": "red"})
        flow = await manager.async_configure(flow["flow_id"], {"press": "none", "hold": "none"})
        assert flow["type"] == "create_entry", flow
        assert remote_actions.ADB_OPTION not in entry.options, entry.options
        print("PASS Button actions saves a Herald action for Press and removes the option when nothing is left")

        # (4) Malformed bindings are dropped.
        def kept(raw):
            return remote_actions.adb_bindings({remote_actions.ADB_OPTION: raw})

        assert kept("red") == {} and kept({"KEY_RED": {"press": TILE_DEN}}) == {}
        assert kept({"zzz": {"press": TILE_DEN}}) == {}
        assert kept({"red": {"double": TILE_DEN}}) == {}
        assert kept({"red": {"press": {"type": "action", "entity_id": "lock.front"}}}) == {}
        assert kept({"red": {"press": {"type": "herald", "action": "set_hud:open"}}}) == {}
        assert kept({"red": {"press": TILE_DEN, "hold": {"type": "macro"}}}) == {"red": {"press": TILE_DEN}}
        print("PASS unknown buttons, unknown gestures and invalid targets are dropped")

        assert await hass.config_entries.async_unload(entry.entry_id)
        await until(lambda: devices[-1].closed)
    cancel()


if __name__ == "__main__":
    run(exercise)
