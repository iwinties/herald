import asyncio
import os
import sys
import time

from fake_herald import pair, run, until


async def lost_connection(hass):
    """Home Assistant listens to a TV again as soon as anything reaches it, not when a long wait runs out."""
    from unittest.mock import patch

    from custom_components.herald import client as herald_client, coordinator
    from fake_herald import FakeHerald

    tv = await FakeHerald("Attic").start()
    try:
        entry = await pair(hass, tv)
        box, real = entry.runtime_data, entry.runtime_data.client.request
        polls, down, settings_down, stuck = [], True, False, None

        async def request(method, path, *args, **kwargs):
            if path == "events":
                polls.append(kwargs["after"])
                if stuck is not None:
                    await stuck
                if down:
                    raise herald_client.ApiError(error="connection refused")
            if path == "settings" and settings_down:
                raise herald_client.ApiError(error="connection dropped")
            return await real(method, path, *args, **kwargs)

        async def waiting(seconds):
            await until(lambda: box.health.backoff >= seconds)
            return len(polls)

        presses = []
        unsub = hass.bus.async_listen("herald_event", lambda e: presses.append(e.data.get("id"))
                                      if e.data["device_id"] == box.device_id and e.data["type"] == "card.button" else None)
        # create: the same steps also run against a coordinator without this schedule, where they fail.
        with patch.object(box.client, "request", request), \
                patch.object(coordinator, "LOST_RETRY_S", (0.01, 600), create=True):
            tv.emit("screen", on=True)  # ends the poll that is still open
            tried = await waiting(10)
            down = False
            tv.emit("card.button", id="while_away", button="y")
            assert len(polls) == tried and not presses
            await box.request("GET", "status")
            await until(lambda: presses == ["while_away"], timeout=5)
            assert len(polls) >= tried + 1 and box.health.backoff == 0
            print("PASS a request that reaches the TV again ends the wait for its events at once")

            # The answer may come while a poll is still trying to connect: that poll's failure starts no long wait.
            down = True
            tv.emit("screen", on=True)
            tried = await waiting(600)
            stuck = gate = hass.loop.create_future()
            await box.request("GET", "status")
            await until(lambda: len(polls) > tried)
            await box.request("GET", "status")
            tried, stuck = len(polls), None
            gate.set_result(None)
            await until(lambda: len(polls) > tried, timeout=5)
            print("PASS an answer that arrives during a failing poll counts")

            # The loop's own requests say nothing new: an event it cannot finish must not be polled in a tight circle.
            tried = await waiting(600)
            down, settings_down = False, True
            tv.emit("settings.changed", revision=2)
            await box.request("GET", "status")
            await until(lambda: len(polls) > tried and box.health.backoff == 600)
            tried = len(polls)
            await asyncio.sleep(0.3)
            assert len(polls) == tried and box.health.backoff == 600
            print("PASS the event loop's own requests never shorten its wait")

            # A TV that answers everything but the polls is not polled once per answer: the waits grow again.
            down, settings_down, tried = True, False, len(polls)
            async with asyncio.timeout(20):
                for _ in range(100):
                    await box.request("GET", "status")
                    await asyncio.sleep(0.02)
            assert 2 <= len(polls) - tried <= 12, len(polls) - tried
            print("PASS answers that keep coming while every poll fails do not turn into a poll each")

            task = box.event_task
            await waiting(600)
            assert await hass.config_entries.async_unload(entry.entry_id)
            await until(task.done)
            assert task.cancelled() and box.health.backoff == 0
            print("PASS unloading a TV ends the wait for a lost connection")
        unsub()

        # A TV without power takes no connection. Here the TCP connection stands, the TLS handshake never comes.
        silent = await hass.loop.create_server(asyncio.Protocol, "127.0.0.1", 0)
        with patch.object(box.client, "base", box.client.base.with_port(silent.sockets[0].getsockname()[1])), \
                patch.object(herald_client, "EVENTS_CONNECT_SECONDS", 0.2, create=True):
            async with asyncio.timeout(5):
                try:
                    await real("GET", "events", after=0, wait=25)
                    raise AssertionError("a TV that takes no connection answered")
                except herald_client.ApiError as exc:
                    assert exc.error == "connection timed out", exc.error
        silent.close()
        await hass.config_entries.async_remove(entry.entry_id)
        print("PASS a poll gives up early on a TV that takes no connection")
    finally:
        await tv.close()


async def power_cut(hass):
    """A TV that lost power for a moment: what Home Assistant sends it next works, and the cut is noticed soon."""
    import socket
    from unittest.mock import patch

    import aiohttp

    from fake_herald import FakeHerald, action

    tv = await FakeHerald("Cellar").start()
    connections, check = [], aiohttp.Fingerprint.check

    def connected(self, transport):
        connections.append(transport.get_extra_info("socket"))
        return check(self, transport)

    try:
        with patch.object(aiohttp.Fingerprint, "check", connected):
            entry = await pair(hass, tv)
            box, real = entry.runtime_data, entry.runtime_data.client.request
        # Nothing tells Home Assistant that the TV is gone while its poll waits. Only a probe finds out, once the TV
        # is back. A TV that sleeps answers no probe either, and keeps the poll's whole 35 s.
        for sock in connections:
            assert sock.getsockopt(socket.SOL_SOCKET, socket.SO_KEEPALIVE)
            idle, every, count = (sock.getsockopt(socket.IPPROTO_TCP, getattr(socket, name))
                                  for name in ("TCP_KEEPIDLE", "TCP_KEEPINTVL", "TCP_KEEPCNT"))
            assert idle + every <= 10 and idle + every * count > 35, (idle, every, count)
        assert connections
        print("PASS a quiet connection to a TV is probed, and a TV that doesn't answer is given its full time")

        pressed, held, back = {}, asyncio.Event(), asyncio.Event()
        unsub = hass.bus.async_listen("herald_event", lambda e: pressed.update({e.data["id"]: e.data})
                                      if e.data["device_id"] == box.device_id and e.data["type"] == "card.button" else None)

        async def request(method, path, *args, **kwargs):
            if path == "events":
                held.set()
                await back.wait()
            return await real(method, path, *args, **kwargs)

        async def show(ident):
            reply = await action(hass, "show_card", device_id=box.device_id, id=ident, message="Someone is here",
                                 video={"url": "rtsp://camera.example/live"}, camera_controls=[{"id": "wait", "label": "Wait"}])
            assert reply[box.device_id]["ok"], reply

        with patch.object(box.client, "request", request):
            await show("before")
            tv.emit("screen", on=True)  # ends the poll that is still open
            await asyncio.wait_for(held.wait(), timeout=20)
            tv.cards.clear()
            tv.restart()
            await show("after")  # before Home Assistant has noticed the restart
            back.set()
            await until(lambda: box.event_stream == tv.stream and box.health.counts["receiver_restarts"] == 1)
            for ident in ("before", "after"):
                tv.emit("card.button", id=ident, button="wait")
            await until(lambda: len(pressed) == 2)
        unsub()
        assert pressed["after"].get("camera_control") is True, "the reply button of the new card was forgotten"
        assert "camera_control" not in pressed["before"], "a card the TV lost has no buttons"
        await hass.config_entries.async_remove(entry.entry_id)
        print("PASS a card sent right after a TV restarted keeps its reply buttons")
    finally:
        await tv.close()


# good-test: caught a real mistake, 2026-12-23
async def exercise(hass, a, b, root):
    # Old events must already be behind the first cursor when the entity loads.
    a.emit("card.button", id="historical", button="go")
    box = (await pair(hass, a)).runtime_data
    await pair(hass, b)
    observed = []
    activated = set()
    from homeassistant.core import callback

    @callback
    def receive(event):
        if event.data.get("type") == "license.changed" and event.data.get("pro") is True:
            activated.add(event.data["device_id"])
        if event.data["device_id"] == box.device_id:
            observed.append(event.data)

    hass.bus.async_listen("herald_event", receive)

    def state(domain, suffix):
        return hass.states.get(f"{domain}.east_{suffix}")

    a.emit("sound", playing=True)
    a.emit("screen", on=False)
    await until(
        lambda: (
            state("binary_sensor", "sound_playing").state == "on"
            and state("binary_sensor", "screen_on").state == "off"
        )
    )
    print("PASS events update sound_playing and screen_on at once")
    from homeassistant.loader import async_get_integration

    latest = str((await async_get_integration(hass, "herald")).version)
    update = state("update", "herald_app")
    assert update.state == "on"
    assert update.attributes["installed_version"] == "0.3.0"
    assert update.attributes["latest_version"] == latest
    assert (
        update.attributes["release_url"]
        == f"https://github.com/iwinties/herald/releases/tag/v{latest}"
    )
    a.version = latest
    await box.async_refresh()
    await until(lambda: state("update", "herald_app").state == "off")
    print("PASS the update entity compares the TV app with the integration")
    # T03: Update entity advertises INSTALL | PROGRESS only when adb_update_enabled=True and edition != "play"
    from unittest.mock import AsyncMock, patch
    from custom_components.herald import adb_updater as _ev_adb
    assert state("update", "herald_app").attributes.get("supported_features", 0) == 0
    assert state("update", "herald_app").attributes.get("edition") == "remote_shortcut"
    a.version = "0.6.3"
    await box.async_refresh()
    hass.config_entries.async_update_entry(
        box.entry,
        options={**(box.entry.options or {}), "adb_update_enabled": True, "adb_port": 5555, "adb_edition": "auto"},
    )
    await until(lambda: state("update", "herald_app").attributes.get("supported_features", 0) != 0)
    # Play edition forces supported_features back to 0 even with adb_update_enabled=True
    a.flags["edition"] = "play"
    await box.async_refresh()
    await until(lambda: state("update", "herald_app").attributes.get("supported_features", 0) == 0)
    a.flags["edition"] = "remote_shortcut"
    await box.async_refresh()
    await until(lambda: state("update", "herald_app").attributes.get("supported_features", 0) != 0)

    async def _fake_adb_install(
        _hass, _box, ver, ed, port, key_path, progress_cb=None, *, release_tag=None, automatic_allowed=None,
        wait_while_busy=False
    ):
        assert release_tag is None and automatic_allowed is None and not wait_while_busy
        assert ver == latest and ed == "auto" and port == 5555
        tv_id, resolved_ed = await _ev_adb._verify_paired_tv_identity(_box, ed)
        assert tv_id == _box.entry.unique_id and resolved_ed == "remote_shortcut"
        if progress_cb:
            progress_cb(50)
        a.version = ver
        return "0" * 64

    with patch.object(_ev_adb, "async_install_release", new=_fake_adb_install):
        await hass.services.async_call(
            "update", "install", {"entity_id": "update.east_herald_app"}, blocking=True
        )
    await until(lambda: state("update", "herald_app").state == "off")
    assert state("update", "herald_app").attributes.get("in_progress") is False
    hass.config_entries.async_update_entry(
        box.entry,
        options={**(box.entry.options or {}), "adb_update_enabled": False},
    )
    print("PASS update entity opt-in LAN ADB install updates installed_version, blocks play builds, and clears in_progress")
    from custom_components.herald import const as herald_const
    from custom_components.herald.diagnostics import receiver_status
    from homeassistant.helpers import issue_registry as ir

    report = receiver_status(
        {"last_stop": {"reason": "low memory", "at": 5, "restart": "watchdog"}}
    )
    assert report["last_stop"] == {"reason": "low memory", "restart": "watchdog"}
    report = receiver_status({"last_stop": {"reason": "x", "restart": "open"}})
    assert report["last_stop"] == {"reason": "other", "restart": "open"}
    print("PASS diagnostics report the last stop reason and restart cause")
    setup = {"rtsp_setup": "added", "rtsp_setup_ms": 4800, "rtsp_audio_dropped": True,
             "rtsp_setup_failure": "timeout"}
    assert receiver_status({"last_camera": setup})["last_camera"] == setup
    odd = receiver_status({"last_camera": {"rtsp_setup": "weird", "rtsp_setup_failure": "rtsp://u:p@cam/x",
                                           "rtsp_setup_ms": -1}})["last_camera"]
    assert odd == {"rtsp_setup": "other", "rtsp_setup_failure": "other"}, odd
    print("PASS diagnostics keep the RTSP setup outcome as typed fields")
    from custom_components.herald import repairs as _ev_repairs

    await box.async_refresh()
    herald_const.NOT_RECEIVING_AFTER = 0
    saved_nr_options = dict(box.entry.options or {})
    orig_settle = _ev_repairs.RESTART_SETTLE_S
    try:
        a.next["GET", "status"] = (500, {"ok": False, "error": "request failed"})
        await box.async_refresh()
        issue = ir.async_get(hass).async_get_issue("herald", box.issue_id())
        assert issue is not None and issue.translation_key == "not_receiving"
        assert issue.is_fixable is True and issue.data == {"entry_id": box.entry.entry_id}, issue

        _ev_repairs.RESTART_SETTLE_S = 0
        flow = await _ev_repairs.async_create_fix_flow(hass, box.issue_id(), issue.data)
        flow.hass = hass
        # Opening via RepairsFlowManager passes {"issue_id": ...}: must render cleanly without probing.
        with patch.object(_ev_adb, "probe_tcp", AsyncMock(return_value="unreachable")) as open_probe:
            opened = await flow.async_step_init({"issue_id": box.issue_id()})
            assert opened["type"] == "form" and opened["errors"] == {}, opened
            assert open_probe.await_count == 0

        with patch.object(_ev_adb, "probe_tcp", AsyncMock(return_value="unreachable")):
            a.next["GET", "status"] = (500, {"ok": False, "error": "request failed"})
            res = await flow.async_step_init({})
            assert res["type"] == "form" and res["errors"] == {"base": "offline"}, res

        hass.config_entries.async_update_entry(
            box.entry, options={**saved_nr_options, "adb_update_enabled": False}
        )
        with patch.object(_ev_adb, "probe_tcp", AsyncMock(return_value="refused")), \
                patch.object(_ev_adb, "restart_receiver_over_adb", AsyncMock(return_value="ok")) as nr_restart:
            a.next["GET", "status"] = (500, {"ok": False, "error": "request failed"})
            res = await flow.async_step_init({})
            assert res["type"] == "form" and res["errors"] == {"base": "not_running"}, res
            assert nr_restart.await_count == 0

        hass.config_entries.async_update_entry(
            box.entry, options={**saved_nr_options, "adb_update_enabled": True, "adb_restart_enabled": True}
        )

        async def _restart_and_recover(*_args, **_kwargs):
            a.next.pop(("GET", "status"), None)
            return "ok"

        with patch.object(_ev_adb, "probe_tcp", AsyncMock(return_value="refused")), \
                patch.object(_ev_adb, "ensure_adb_key", AsyncMock(return_value=("/tmp/adbkey", None))), \
                patch.object(_ev_adb, "restart_receiver_over_adb", AsyncMock(side_effect=_restart_and_recover)) as nr_restart:
            a.next["GET", "status"] = (500, {"ok": False, "error": "request failed"})
            res = await flow.async_step_init({})
            assert res["type"] == "create_entry", res
            assert nr_restart.await_count == 1
        print("PASS the not_receiving repair checks again, tells offline from stopped, and restarts Herald over ADB")

        await box.async_refresh()
        assert ir.async_get(hass).async_get_issue("herald", box.issue_id()) is None

        # Disabling offline warnings via HA's real RepairsFlowManager:
        # 1) async_init renders cleanly without probing or erroring;
        # 2) submitting disable_offline_warnings=True saves False without probing/ADB and clears the issue.
        from homeassistant.components.repairs.issue_handler import RepairsFlowManager

        a.next["GET", "status"] = (500, {"ok": False, "error": "request failed"})
        await box.async_refresh()
        issue2 = ir.async_get(hass).async_get_issue("herald", box.issue_id())
        assert issue2 is not None and issue2.translation_key == "not_receiving", issue2
        repairs_mgr = RepairsFlowManager(hass)
        with patch.object(_ev_adb, "probe_tcp", AsyncMock(return_value="unreachable")) as disable_probe, \
                patch.object(_ev_adb, "restart_receiver_over_adb", AsyncMock(return_value="ok")) as disable_restart:
            opened_mgr = await repairs_mgr.async_init("herald", context={"issue_id": box.issue_id()})
            assert opened_mgr["type"] == "form" and opened_mgr["errors"] == {}, opened_mgr
            assert disable_probe.await_count == 0 and disable_restart.await_count == 0
            res = await repairs_mgr.async_configure(opened_mgr["flow_id"], {"disable_offline_warnings": True})
            await hass.async_block_till_done()
            assert res["type"] == "create_entry", res
            assert disable_probe.await_count == 0 and disable_restart.await_count == 0
        assert box.entry.options.get("offline_warnings_enabled") is False
        assert ir.async_get(hass).async_get_issue("herald", box.issue_id()) is None

        # Subsequent offline polls do not re-create not_receiving while disabled (but still track unreachable_since).
        a.next["GET", "status"] = (500, {"ok": False, "error": "request failed"})
        await box.async_refresh()
        assert box.unreachable_since is not None
        assert ir.async_get(hass).async_get_issue("herald", box.issue_id()) is None

        # Re-enabling offline warnings allows not_receiving again; turning it off via options immediately clears it.
        hass.config_entries.async_update_entry(
            box.entry, options={**saved_nr_options, "offline_warnings_enabled": True}
        )
        await hass.async_block_till_done()
        a.next["GET", "status"] = (500, {"ok": False, "error": "request failed"})
        await box.async_refresh()
        assert ir.async_get(hass).async_get_issue("herald", box.issue_id()) is not None
        hass.config_entries.async_update_entry(
            box.entry, options={**saved_nr_options, "offline_warnings_enabled": False}
        )
        await hass.async_block_till_done()
        assert ir.async_get(hass).async_get_issue("herald", box.issue_id()) is None
        print("PASS per-TV offline_warnings_enabled suppresses not_receiving, clears open issues immediately, and disables cleanly from the repair")
    finally:
        _ev_repairs.RESTART_SETTLE_S = orig_settle
        herald_const.NOT_RECEIVING_AFTER = 900
        hass.config_entries.async_update_entry(box.entry, options=saved_nr_options)
        await hass.async_block_till_done()
        await box.async_refresh()
    print("PASS a TV that stops answering while on raises a repair that clears when it answers")
    a.emit("card.button", id="new", button="ok")
    await until(
        lambda: state("event", "button").attributes.get("event_type") == "button"
    )
    assert state("event", "button").attributes["card"] == "new"
    assert [e["id"] for e in observed if e["type"] == "card.button"] == ["new"]
    print("PASS a button event fires herald_event and changes the event entity's state")
    a.emit("card.button", id="cams", button="cycle_mode", mode="wall", stream_index=1)
    await until(lambda: state("event", "button").attributes.get("card") == "cams")
    attrs = state("event", "button").attributes
    assert (attrs["button"], attrs["mode"], attrs["stream_index"]) == ("cycle_mode", "wall", 1), attrs
    print("PASS a monitor button event entity carries the monitor's mode and feed")
    assert state("binary_sensor","screen_on").attributes["chip_actions_v1"] is True
    # Phase 3: HA control entities (switch clock/dnd/hud, select chip_visibility, number screen_dim).
    assert state("switch", "clock").state == "off"
    assert state("switch", "do_not_disturb").state == "off"
    assert state("switch", "hud").state == "off"
    assert state("select", "chip_visibility").state == "always"
    assert float(state("number", "screen_dim").state) == 0.0
    await hass.services.async_call("switch", "turn_on", {"entity_id": state("switch", "clock").entity_id}, blocking=True)
    assert a.settings["display"]["clock_enabled"] is True and state("switch", "clock").state == "on"
    await hass.services.async_call("switch", "turn_on", {"entity_id": state("switch", "do_not_disturb").entity_id}, blocking=True)
    assert a.settings["display"]["dnd"] is True and state("switch", "do_not_disturb").state == "on"
    await hass.services.async_call("switch", "turn_off", {"entity_id": state("switch", "do_not_disturb").entity_id}, blocking=True)
    assert a.settings["display"]["dnd"] is False and state("switch", "do_not_disturb").state == "off"
    await hass.services.async_call("switch", "turn_on", {"entity_id": state("switch", "hud").entity_id}, blocking=True)
    assert a.flags["hud_open"] is True and state("switch", "hud").state == "on"
    a.emit("hud", open=False)
    await until(lambda: state("switch", "hud").state == "off")
    await hass.services.async_call("select", "select_option", {"entity_id": state("select", "chip_visibility").entity_id, "option": "on_demand"}, blocking=True)
    assert a.settings["display"]["chip_visibility"] == "on_demand" and state("select", "chip_visibility").state == "on_demand"
    await hass.services.async_call("number", "set_value", {"entity_id": state("number", "screen_dim").entity_id, "value": 35}, blocking=True)
    assert a.settings["display"]["tint_opacity"] == 35 and float(state("number", "screen_dim").state) == 35.0
    print("PASS HA control entities (clock, dnd, hud, chip_visibility, screen_dim) control TV and sync live")
    # Phase 5: HUD Quick Controls auto-mirror entity state and handle remote OK toggle presses.
    toggled = []
    lock_calls = []
    async def fake_toggle(call):
        toggled.append(call.data["entity_id"])
    async def fake_lock(call):
        lock_calls.append(("lock", call.data["entity_id"]))
    async def fake_unlock(call):
        lock_calls.append(("unlock", call.data["entity_id"]))
    hass.services.async_register("homeassistant", "toggle", fake_toggle)
    hass.services.async_register("lock", "lock", fake_lock)
    hass.services.async_register("lock", "unlock", fake_unlock)
    hass.states.async_set("light.living_room", "off", {"friendly_name": "Living Room"})
    hass.states.async_set("lock.front_door", "unavailable", {"friendly_name": "Front Door"})
    hass.states.async_set("cover.garage", "closed", {"friendly_name": "Garage"})
    hass.config_entries.async_update_entry(
        box.entry,
        options={"quick_controls": ["light.living_room", "lock.front_door", "cover.garage"], "quick_controls_position": "bottom_left"},
    )
    await until(lambda: any(p == "chips/qc_light_living_room" and m == "PUT" for m, p, _ in a.calls))
    await until(lambda: any(p == "chips/qc_lock_front_door" and m == "PUT" for m, p, _ in a.calls))
    qc_off = [b for m, p, b in a.calls if m == "PUT" and p == "chips/qc_light_living_room"][-1]
    assert qc_off["state"] == "off" and qc_off["kind"] == "control" and qc_off["visibility"] == "on_demand"
    # Attribute-only update that does not change the rendered chip payload is cached (no redundant PUT).
    puts_before_attr = len([1 for m, p, _ in a.calls if m == "PUT" and p == "chips/qc_light_living_room"])
    hass.states.async_set("light.living_room", "off", {"friendly_name": "Living Room", "brightness": 42})
    await asyncio.sleep(0.05)
    assert len([1 for m, p, _ in a.calls if m == "PUT" and p == "chips/qc_light_living_room"]) == puts_before_attr
    hass.states.async_set("light.living_room", "on", {"friendly_name": "Living Room"})
    await until(lambda: [b for m, p, b in a.calls if m == "PUT" and p == "chips/qc_light_living_room"][-1]["state"] == "on")
    a.emit("chip.button", id="qc_light_living_room", button="toggle")
    await until(lambda: "light.living_room" in toggled)
    # Lock quick control uses explicit lock/unlock button IDs (no TOCTOU toggle) and omits button when unavailable/transitioning.
    for unsafe_state in ("unavailable", "unknown", "opening"):
        hass.states.async_set("lock.front_door", unsafe_state, {"friendly_name": "Front Door"})
        await asyncio.sleep(0.03)
        a.emit("chip.button", id="qc_lock_front_door", button="unlock")
        a.emit("chip.button", id="qc_lock_front_door", button="toggle")
    assert "button" not in a.chips["qc_lock_front_door"], a.chips["qc_lock_front_door"]
    for lockable_state in ("jammed", "open"):
        hass.states.async_set("lock.front_door", lockable_state, {"friendly_name": "Front Door"})
        await until(lambda: (a.chips["qc_lock_front_door"].get("button") or {}).get("id") == "lock")
        a.emit("chip.button", id="qc_lock_front_door", button="lock")
    await until(lambda: lock_calls.count(("lock", "lock.front_door")) == 2)
    assert all(svc != "unlock" for svc, _ in lock_calls), f"lock unlocked from unsafe state: {lock_calls}"
    lock_calls.clear()
    # Lock quick control: default confirm on unlock, and stale button press never unlocks.
    hass.states.async_set("lock.front_door", "locked", {"friendly_name": "Front Door"})
    await until(lambda: (a.chips["qc_lock_front_door"].get("button") or {}).get("id") == "unlock")
    assert a.chips["qc_lock_front_door"]["button"].get("confirm") is True, a.chips["qc_lock_front_door"]
    # A stale "lock" press arriving after the door was already locked elsewhere must NEVER unlock it.
    a.emit("chip.button", id="qc_lock_front_door", button="lock")
    await asyncio.sleep(0.04)
    assert not lock_calls, f"stale lock button triggered action on locked door: {lock_calls}"
    a.emit("chip.button", id="qc_lock_front_door", button="unlock")
    await until(lambda: ("unlock", "lock.front_door") in lock_calls)
    # A missing service (e.g. cover.toggle unregistered) must NOT kill the TV event loop.
    a.emit("chip.button", id="qc_cover_garage", button="toggle")
    a.emit("screen", on=False)
    await until(lambda: state("binary_sensor", "screen_on").state == "off")
    a.emit("screen", on=True)
    await until(lambda: state("binary_sensor", "screen_on").state == "on")
    # Older TVs without hud_open mark the HUD switch unavailable.
    del a.flags["hud_open"]
    await box.async_refresh()
    assert state("switch", "hud").state == "unavailable"
    a.flags["hud_open"] = False
    await box.async_refresh()
    assert state("switch", "hud").state == "off"
    hass.config_entries.async_update_entry(box.entry, options={"quick_controls": []})
    await until(lambda: any(p == "chips/qc_light_living_room" and m == "DELETE" for m, p, _ in a.calls))
    # Quick Controls additions: live values, step controls, extra domains (media_player/button/sensor/binary_sensor),
    # per-position column layout, and custom short labels/icons.
    step_calls = []
    def make_rec(dom, svc):
        async def _handler(call):
            step_calls.append((dom, svc, dict(call.data)))
        return _handler
    for dom, svc in (
        ("light", "turn_on"),
        ("fan", "set_percentage"),
        ("cover", "set_cover_position"),
        ("climate", "set_temperature"),
        ("media_player", "media_play_pause"),
        ("media_player", "volume_set"),
        ("button", "press"),
    ):
        hass.services.async_register(dom, svc, make_rec(dom, svc))
    hass.states.async_set(
        "light.living_room", "on",
        {"friendly_name": "Living Room Lamp", "brightness": 128, "rgb_color": [120, 180, 255], "supported_color_modes": ["rgb"]},
    )
    hass.states.async_set(
        "fan.bedroom", "on",
        {"friendly_name": "Bedroom Fan", "percentage": 50, "percentage_step": 25, "supported_features": 1},
    )
    hass.states.async_set(
        "cover.blinds", "open",
        {"friendly_name": "Blinds", "device_class": "blind", "current_position": 45, "supported_features": 4},
    )
    hass.states.async_set(
        "climate.hallway", "heat",
        {"friendly_name": "Hallway", "temperature": 70, "current_temperature": 68, "min_temp": 60, "max_temp": 72, "supported_features": 1},
    )
    hass.states.async_set(
        "media_player.sonos", "playing",
        {"friendly_name": "Sonos", "media_title": "Kind of Blue", "volume_level": 0.4, "supported_features": 5},
    )
    hass.states.async_set("button.doorbell_chime", "unknown", {"friendly_name": "Test Chime"})
    hass.states.async_set(
        "sensor.patio_temp", "72.4",
        {"friendly_name": "Patio", "device_class": "temperature", "unit_of_measurement": "°F"},
    )
    hass.states.async_set(
        "binary_sensor.back_door", "on",
        {"friendly_name": "Back Door", "device_class": "door"},
    )
    # 1. Tile mode (default) with independent look, dock panel, bar style, RGB light color, meter styles, custom step, and confirm guard.
    hass.config_entries.async_update_entry(
        box.entry,
        options={
            "quick_controls": [
                "light.living_room",
                "fan.bedroom",
                "cover.blinds",
                "climate.hallway",
                "media_player.sonos",
                "button.doorbell_chime",
                "sensor.patio_temp",
                "binary_sensor.back_door",
            ],
            "quick_controls_position": "bottom_left",
            "quick_controls_layout": "column",
            "quick_controls_appearance": "tile",
            "quick_controls_dock": "panel",
            "quick_controls_look": "vfd",
            "quick_controls_style": {"opacity": 95, "chip_tooltip_background": "#0A1018"},
            "quick_controls_overrides": {
                "light.living_room": {"name": "Lamps", "icon": "mdi:floor-lamp", "step": 5, "meter_style": "bar"},
                "cover.blinds": {"confirm": True, "confirm_label": "Press OK again to move Blinds"},
                "fan.bedroom": {"look": "classic", "style": {"opacity": 90}},
            },
        },
    )
    await until(
        lambda: "qc_binary_sensor_back_door" in a.chips
        and a.settings["display"]["chip_layouts"].get("bottom_left") == "column"
        and a.settings["display"]["chip_docks"].get("bottom_left") == "panel"
    )
    lamp_chip = a.chips["qc_light_living_room"]
    assert lamp_chip["text"] == "Lamps" and lamp_chip["variant"] == "tile" and lamp_chip["indicator"] == "level", lamp_chip
    assert lamp_chip["icon"] == "mdi:floor-lamp" and lamp_chip["color"] == "#78B4FF" and lamp_chip["order"] == 0, lamp_chip
    assert lamp_chip["look"] == "vfd" and lamp_chip["style"]["chip_tooltip_background"] == "#0A1018", lamp_chip
    assert lamp_chip["meter"] == {"value": 50, "min": 0, "max": 100, "step": 5, "unit": "%", "style": "bar"}, lamp_chip
    assert lamp_chip["button"]["step"] is True and lamp_chip["button"]["step_hint"] == "Brightness", lamp_chip
    fan_chip = a.chips["qc_fan_bedroom"]
    assert fan_chip["look"] == "classic" and fan_chip["style"]["opacity"] == 90 and fan_chip["meter"]["style"] == "ticks", fan_chip
    blinds_chip = a.chips["qc_cover_blinds"]
    assert blinds_chip["icon"] == "mdi:blinds-open" and blinds_chip["button"]["confirm"] is True
    assert blinds_chip["button"]["confirm_label"] == "Press OK again to move Blinds"
    clim_chip = a.chips["qc_climate_hallway"]
    assert clim_chip["color"] == "#FF7043" and clim_chip["sublabel"] == "Heat · now 68°" and clim_chip["meter"]["value"] == 70.0, clim_chip
    sonos_chip = a.chips["qc_media_player_sonos"]
    assert sonos_chip["sublabel"] == "Kind of Blue" and sonos_chip["meter"]["style"] == "segmented" and sonos_chip["meter"]["value"] == 40, sonos_chip
    assert a.chips["qc_button_doorbell_chime"]["indicator"] == "action"
    assert a.chips["qc_sensor_patio_temp"]["kind"] == "status" and "button" not in a.chips["qc_sensor_patio_temp"]
    assert a.chips["qc_sensor_patio_temp"]["sublabel"] == "72.4°F" and a.chips["qc_sensor_patio_temp"]["icon"] == "mdi:thermometer"
    assert a.chips["qc_binary_sensor_back_door"]["kind"] == "status" and a.chips["qc_binary_sensor_back_door"]["sublabel"] == "Open"
    # Step & extra domain presses (light uses overridden step=5!)
    a.emit("chip.button", id="qc_light_living_room", button="step_up")
    a.emit("chip.button", id="qc_fan_bedroom", button="step_down")
    a.emit("chip.button", id="qc_cover_blinds", button="step_up")
    a.emit("chip.button", id="qc_climate_hallway", button="step_up")
    a.emit("chip.button", id="qc_media_player_sonos", button="toggle")
    a.emit("chip.button", id="qc_media_player_sonos", button="step_up")
    a.emit("chip.button", id="qc_button_doorbell_chime", button="toggle")
    a.emit("chip.button", id="qc_sensor_patio_temp", button="toggle")  # read-only ignored
    await until(lambda: len(step_calls) == 7)
    assert ("light", "turn_on", {"entity_id": "light.living_room", "brightness_step_pct": 5}) in step_calls, step_calls
    assert ("fan", "set_percentage", {"entity_id": "fan.bedroom", "percentage": 25}) in step_calls, step_calls
    assert ("cover", "set_cover_position", {"entity_id": "cover.blinds", "position": 55}) in step_calls, step_calls
    assert ("climate", "set_temperature", {"entity_id": "climate.hallway", "temperature": 71}) in step_calls, step_calls
    assert ("media_player", "media_play_pause", {"entity_id": "media_player.sonos"}) in step_calls, step_calls
    assert ("media_player", "volume_set", {"entity_id": "media_player.sonos", "volume_level": 0.45}) in step_calls, step_calls
    assert ("button", "press", {"entity_id": "button.doorbell_chime"}) in step_calls, step_calls
    # 2. Classic chip appearance keeps inline live suffix values and moving position cleans up old chip_layouts & chip_docks.
    hass.config_entries.async_update_entry(
        box.entry,
        options={
            "quick_controls": ["light.living_room", "sensor.patio_temp"],
            "quick_controls_position": "bottom_right",
            "quick_controls_layout": "column",
            "quick_controls_appearance": "chip",
            "quick_controls_dock": "scrim",
            "quick_controls_style": {"chip_text_scale": 110},
            "quick_controls_overrides": {
                "light.living_room": {"name": "Lamps", "step": False},
                "sensor.patio_temp": {"style": {"chip_font": "mono", "chip_font_weight": "medium"}},
            },
        },
    )
    # Each chip is written separately. Wait for the sensor's own style before checking its inline text.
    await until(
        lambda: a.settings["display"]["chip_layouts"] == {"bottom_right": "column"}
        and a.settings["display"]["chip_docks"] == {"bottom_right": "scrim"}
        and a.chips.get("qc_light_living_room", {}).get("text") == "Lamps 50%"
        and a.chips.get("qc_sensor_patio_temp", {}).get("style", {}).get("chip_font") == "mono"
    )
    assert "step" not in a.chips["qc_light_living_room"]["button"] and "meter" not in a.chips["qc_light_living_room"]
    assert a.chips["qc_sensor_patio_temp"]["text"] == "Patio 72.4°F"
    assert a.chips["qc_light_living_room"]["style"] == {"chip_text_scale": 110}
    assert a.chips["qc_sensor_patio_temp"]["style"] == {
        "chip_text_scale": 110, "chip_font": "mono", "chip_font_weight": "medium",
    }
    # 3. Grid + square/icon variants, HA entity icon inheritance, number/select/source, dual-setpoint climate,
    #    unavailable/unknown/missing entities, relative timestamp sensor, default confirm opt-out,
    #    held-key step coalescing, and rejected-chip 400 fallback retry.
    from datetime import UTC, datetime, timedelta
    extra_calls = []
    def make_extra(dom, svc):
        async def _handler(call):
            extra_calls.append((dom, svc, dict(call.data)))
        return _handler
    for dom, svc in (
        ("number", "set_value"),
        ("select", "select_next"),
        ("select", "select_previous"),
        ("media_player", "select_source"),
    ):
        hass.services.async_register(dom, svc, make_extra(dom, svc))
    hass.states.async_set(
        "number.accent_level", "40",
        {"friendly_name": "Accent Level", "min": 0, "max": 100, "step": 10, "unit_of_measurement": "%", "icon": "mdi:brightness-percent"},
    )
    hass.states.async_set(
        "select.tv_scene", "Movie",
        {"friendly_name": "TV Mode", "options": ["Movie", "Sports", "Game"]},
    )
    hass.states.async_set(
        "media_player.avr", "on",
        {"friendly_name": "Receiver", "source": "Apple TV", "source_list": ["Apple TV", "PS5", "Vinyl"]},
    )
    hass.states.async_set(
        "climate.dual_zone", "heat_cool",
        {"friendly_name": "Upstairs", "target_temp_low": 68, "target_temp_high": 74, "current_temperature": 71, "supported_features": 2},
    )
    hass.states.async_set(
        "cover.garage_main", "unknown",
        {"friendly_name": "Garage Main", "device_class": "garage"},
    )
    hass.states.async_set(
        "cover.side_gate", "closed",
        {"friendly_name": "Side Gate", "device_class": "gate"},
    )
    hass.states.async_set(
        "sensor.last_motion", (datetime.now(UTC) - timedelta(minutes=12)).isoformat(),
        {"friendly_name": "Front Porch", "device_class": "timestamp"},
    )
    hass.config_entries.async_update_entry(
        box.entry,
        options={
            "quick_controls": [
                "number.accent_level",
                "select.tv_scene",
                "media_player.avr",
                "climate.dual_zone",
                "cover.garage_main",
                "cover.side_gate",
                "sensor.last_motion",
                "sensor.nonexistent_sensor",
            ],
            "quick_controls_position": "bottom",
            "quick_controls_layout": "grid",
            "quick_controls_appearance": "square",
            "quick_controls_dock": "panel",
            "quick_controls_overrides": {
                "media_player.avr": {"step": "source", "variant": "icon"},
                "cover.side_gate": {"confirm": False},
            },
        },
    )
    await until(
        lambda: "qc_sensor_nonexistent_sensor" in a.chips
        and a.settings["display"]["chip_layouts"] == {"bottom": "grid"}
    )
    num_chip = a.chips["qc_number_accent_level"]
    assert num_chip["variant"] == "square" and num_chip["icon"] == "mdi:brightness-percent", num_chip
    assert num_chip["meter"]["value"] == 40.0 and num_chip["button"]["step"] is True, num_chip
    sel_chip = a.chips["qc_select_tv_scene"]
    assert sel_chip["sublabel"] == "Movie" and sel_chip["button"]["step_hint"] == "Option", sel_chip
    avr_chip = a.chips["qc_media_player_avr"]
    assert avr_chip["variant"] == "icon" and avr_chip["button"]["step_hint"] == "Source" and "meter" not in avr_chip, avr_chip
    dual_chip = a.chips["qc_climate_dual_zone"]
    assert "68–74°" in dual_chip["sublabel"] and "step" not in dual_chip["button"] and "meter" not in dual_chip, dual_chip
    garage_unknown = a.chips["qc_cover_garage_main"]
    assert garage_unknown["sublabel"] == "Unknown" and "button" not in garage_unknown and garage_unknown["color"] == "#94A3B8", garage_unknown
    gate_chip = a.chips["qc_cover_side_gate"]
    assert "confirm" not in gate_chip["button"], gate_chip  # explicit confirm: False opted out
    ts_chip = a.chips["qc_sensor_last_motion"]
    assert ts_chip["sublabel"].endswith("m ago"), ts_chip
    missing_chip = a.chips["qc_sensor_nonexistent_sensor"]
    assert missing_chip["sublabel"] == "Unavailable" and "button" not in missing_chip, missing_chip
    # Dual-setpoint step must NOT send climate.set_temperature; unknown cover press must be ignored.
    before_step = len(step_calls)
    a.emit("chip.button", id="qc_climate_dual_zone", button="step_up")
    a.emit("chip.button", id="qc_cover_garage_main", button="toggle")
    # Number, select, and media source actions work cleanly.
    a.emit("chip.button", id="qc_number_accent_level", button="step_up")
    a.emit("chip.button", id="qc_select_tv_scene", button="step_down")
    a.emit("chip.button", id="qc_select_tv_scene", button="toggle")
    a.emit("chip.button", id="qc_media_player_avr", button="step_up")
    await until(lambda: len(extra_calls) == 4)
    assert ("number", "set_value", {"entity_id": "number.accent_level", "value": 50}) in extra_calls, extra_calls
    assert ("select", "select_previous", {"entity_id": "select.tv_scene", "cycle": True}) in extra_calls, extra_calls
    assert ("select", "select_next", {"entity_id": "select.tv_scene", "cycle": True}) in extra_calls, extra_calls
    assert ("media_player", "select_source", {"entity_id": "media_player.avr", "source": "PS5"}) in extra_calls, extra_calls
    assert len(step_calls) == before_step, f"dual setpoint climate unexpectedly stepped: {step_calls[before_step:]}"
    # Held-key coalescing: 3 rapid step_downs on climate at 70° accumulate pending target to 67° without losing steps.
    step_calls.clear()
    hass.config_entries.async_update_entry(
        box.entry,
        options={"quick_controls": ["climate.hallway"], "quick_controls_position": "bottom_left"},
    )
    await until(lambda: "qc_climate_hallway" in a.chips)
    a.emit("chip.button", id="qc_climate_hallway", button="step_down")
    a.emit("chip.button", id="qc_climate_hallway", button="step_down")
    a.emit("chip.button", id="qc_climate_hallway", button="step_down")
    await until(lambda: any(c == ("climate", "set_temperature", {"entity_id": "climate.hallway", "temperature": 67}) for c in step_calls))
    assert len(step_calls) <= 2, f"expected coalesced rapid steps (<=2 calls), got {step_calls}"
    # Light brightness step coalescing: 3 rapid step_ups send +10 immediately and coalesce the next two into +20.
    step_calls.clear()
    hass.config_entries.async_update_entry(
        box.entry,
        options={"quick_controls": ["light.living_room"], "quick_controls_position": "bottom_left"},
    )
    await until(lambda: "qc_light_living_room" in a.chips)
    a.emit("chip.button", id="qc_light_living_room", button="step_up")
    a.emit("chip.button", id="qc_light_living_room", button="step_up")
    a.emit("chip.button", id="qc_light_living_room", button="step_up")
    await until(
        lambda: sum(
            c[2].get("brightness_step_pct", 0)
            for c in step_calls
            if c[0] == "light" and c[1] == "turn_on" and c[2].get("entity_id") == "light.living_room"
        ) == 30
    )
    light_step_calls = [c for c in step_calls if c[0] == "light" and c[1] == "turn_on"]
    assert len(light_step_calls) == 2 and light_step_calls[0][2]["brightness_step_pct"] == 10 and light_step_calls[1][2]["brightness_step_pct"] == 20, light_step_calls
    # Blocker 5 regression: external on->off during coalescing window MUST cancel the queued light.turn_on step!
    step_calls.clear()
    await asyncio.sleep(0.30)
    hass.states.async_set("light.living_room", "on", {"friendly_name": "Living Room Lamp", "brightness": 128, "supported_color_modes": ["brightness"]})
    a.emit("chip.button", id="qc_light_living_room", button="step_up")
    await until(lambda: len(step_calls) == 1)
    a.emit("chip.button", id="qc_light_living_room", button="step_up")  # queued in 250ms coalesce window
    await until(lambda: box.quick_controls._step_pending.get("light.living_room", {}).get("delta") == 10)
    hass.states.async_set("light.living_room", "off", {"friendly_name": "Living Room Lamp", "supported_color_modes": ["brightness"]})
    await asyncio.sleep(0.35)
    assert len(step_calls) == 1, f"queued brightness step undid external off: {step_calls}"
    # Rapid direction reversal at brightness limit (+10, +10, -10) flushes +10 before queueing -10 instead of netting to 0.
    step_calls.clear()
    hass.states.async_set("light.living_room", "on", {"friendly_name": "Living Room Lamp", "brightness": 242, "supported_color_modes": ["brightness"]})
    await until(lambda: a.chips.get("qc_light_living_room", {}).get("state") == "on")
    a.emit("chip.button", id="qc_light_living_room", button="step_up")
    await until(lambda: len(step_calls) == 1)
    a.emit("chip.button", id="qc_light_living_room", button="step_up")
    a.emit("chip.button", id="qc_light_living_room", button="step_down")
    await until(lambda: len(step_calls) == 3)
    deltas = [c[2]["brightness_step_pct"] for c in step_calls]
    assert deltas == [10, 10, -10], f"expected ordered [10, 10, -10] on reversal, got {deltas}"
    # Per-chip parallel action dispatch: a slow blocking toggle on switch.slow_a must NOT stall switch.fast_b.
    slow_started = asyncio.Event()
    slow_release = asyncio.Event()
    fast_done = asyncio.Event()
    async def parallel_toggle(call):
        eid = call.data["entity_id"]
        if eid == "switch.slow_a":
            slow_started.set()
            await slow_release.wait()
        elif eid == "switch.fast_b":
            fast_done.set()
        toggled.append(eid)
    hass.services.async_register("homeassistant", "toggle", parallel_toggle)
    hass.states.async_set("switch.slow_a", "off", {"friendly_name": "Slow A"})
    hass.states.async_set("switch.fast_b", "off", {"friendly_name": "Fast B"})
    hass.config_entries.async_update_entry(
        box.entry,
        options={"quick_controls": ["switch.slow_a", "switch.fast_b"], "quick_controls_position": "bottom_left"},
    )
    await until(lambda: "qc_switch_slow_a" in a.chips and "qc_switch_fast_b" in a.chips)
    a.emit("chip.button", id="qc_switch_slow_a", button="toggle")
    await asyncio.wait_for(slow_started.wait(), timeout=30)
    a.emit("chip.button", id="qc_switch_fast_b", button="toggle")
    await asyncio.wait_for(fast_done.wait(), timeout=30)
    assert not slow_release.is_set()
    slow_release.set()
    await until(lambda: "switch.slow_a" in toggled and "switch.fast_b" in toggled)
    hass.services.async_register("homeassistant", "toggle", fake_toggle)
    # Rejected chip (HTTP 400): tier-1 keeps look/style with domain default icon (and caches fallback level);
    # tier-2 (when look itself is rejected) strips look/style and falls back to built-in icon.
    a.next["PUT", "chips/qc_light_living_room"] = (400, {"ok": False, "error": "bad icon"})
    hass.config_entries.async_update_entry(
        box.entry,
        options={
            "quick_controls": ["light.living_room"],
            "quick_controls_position": "bottom_left",
            "quick_controls_look": "vfd",
            "quick_controls_overrides": {"light.living_room": {"icon": "mdi:unknown-custom-glyph"}},
        },
    )
    await until(lambda: "qc_light_living_room" in a.chips and a.chips["qc_light_living_room"].get("icon") == "mdi:lightbulb")
    assert a.chips["qc_light_living_room"].get("look") == "vfd", a.chips["qc_light_living_room"]
    # Subsequent state change uses cached tier-1 fallback directly (no repeated failing custom icon PUT).
    before_puts = len(a.seen("PUT", "chips/qc_light_living_room"))
    hass.states.async_set(
        "light.living_room", "on",
        {"friendly_name": "Living Room Lamp", "brightness": 200, "supported_color_modes": ["brightness"]},
    )
    await until(lambda: len(a.seen("PUT", "chips/qc_light_living_room")) == before_puts + 1)
    assert a.seen("PUT", "chips/qc_light_living_room")[-1]["icon"] == "mdi:lightbulb"
    # N1-N5 & S4 edge cases: astral emoji UTF-16 trim, number at min/step=False/sub-0.01, guarded garage cover no-step,
    # and optimistic assumed_state unknown switch stays toggleable.
    from custom_components.herald.quick_controls import build_chip_payload
    from types import SimpleNamespace
    emoji_chip = build_chip_payload(
        "light.emoji",
        SimpleNamespace(state="on", attributes={"friendly_name": "🔥" * 25, "supported_color_modes": ["onoff"]}),
        "bottom_left",
    )
    assert len(emoji_chip["text"].encode("utf-16-le")) // 2 <= 40, emoji_chip
    # PLAN-20261209-quick-controls-chip-budget T02: Quick Controls chips use their own TV budget.
    assert emoji_chip["source"] == "quick_controls", emoji_chip
    assert a.seen("PUT", "chips/qc_light_living_room")[-1]["source"] == "quick_controls"
    assert len(emoji_chip["button"]["label"].encode("utf-16-le")) // 2 <= 40, emoji_chip
    num_min = build_chip_payload(
        "number.min_test",
        SimpleNamespace(state="0", attributes={"friendly_name": "Min Num", "min": 0, "max": 10, "step": 0.005}),
        "bottom_left",
        appearance="tile",
    )
    assert "state" not in num_min and num_min["meter"]["value"] == 0.0, num_min
    num_nostep = build_chip_payload(
        "number.min_test",
        SimpleNamespace(state="5", attributes={"friendly_name": "Min Num", "min": 0, "max": 10, "step": 1}),
        "bottom_left",
        {"step": False},
        appearance="tile",
    )
    assert "button" not in num_nostep, num_nostep
    garage_pos = build_chip_payload(
        "cover.pos_garage",
        SimpleNamespace(state="closed", attributes={"friendly_name": "Main Garage", "device_class": "garage", "supported_features": 4, "current_position": 0}),
        "bottom_left",
        appearance="tile",
    )
    assert garage_pos["button"]["confirm"] is True and "step" not in garage_pos["button"] and "meter" not in garage_pos, garage_pos
    assumed_sw = build_chip_payload(
        "switch.rf_plug",
        SimpleNamespace(state="unknown", attributes={"friendly_name": "RF Plug", "assumed_state": True}),
        "bottom_left",
        appearance="tile",
    )
    assert assumed_sw["sublabel"] == "Unknown" and assumed_sw["button"]["id"] == "toggle", assumed_sw
    # Auto-raise chip_max_visible when >5 quick controls are configured, without clobbering a later manual TV lowering.
    a.settings["display"]["chip_max_visible"] = 5
    await box.snapshot()
    eight = [f"light.qc_auto_{i}" for i in range(8)]
    for eid in eight:
        hass.states.async_set(eid, "off", {"friendly_name": eid})
    hass.config_entries.async_update_entry(box.entry, options={"quick_controls": eight})
    await until(
        lambda: a.settings["display"].get("chip_max_visible") == 8
        and a.settings["display"]["chip_layouts"] == {"bottom_right": "grid"}
        and a.settings["display"]["chip_docks"] == {"bottom_right": "panel"}
    )
    a.settings["display"]["chip_max_visible"] = 6
    await box.snapshot()
    await box.quick_controls.async_reload()
    assert a.settings["display"]["chip_max_visible"] == 6, a.settings["display"]
    a.settings["display"].pop("chip_max_visible", None)
    await box.snapshot()
    # 4. Quick Controls parity: quick_control variant, animated fan/climate/camera, room temp badge, on_color,
    #    icon_on/icon_off, real camera-on-tap -> POST monitors, alarm_control_panel (code_arm_required & ARM_AWAY),
    #    lock code_format, custom tap confirm/label, failed service skips auto-close, long entity IDs,
    #    orphan qc_* pruning, restart-safe chip_dock_* clearing, and fallback_level=2 stripping.
    from custom_components.herald.quick_controls import QuickControls, chip_id_for
    long_a = "light." + "zwave_living_room_recessed_dimmer_channel_one_" * 2 + "a"
    long_b = "light." + "zwave_living_room_recessed_dimmer_channel_one_" * 2 + "b"
    assert chip_id_for(long_a) != chip_id_for(long_b) and len(chip_id_for(long_a)) <= 60
    # H9: fallback_level=2 strips v3-only fields cleanly.
    fb2 = build_chip_payload(
        "climate.fb_test",
        SimpleNamespace(state="cool", attributes={"friendly_name": "AC", "temperature": 72, "current_temperature": 75}),
        "bottom_right",
        appearance="quick_control",
        fallback_level=2,
    )
    assert "variant" not in fb2 and "indicator" not in fb2 and "sublabel" not in fb2 and "meter" not in fb2 and "badge" not in fb2, fb2
    # Cover closing state shows Closing…
    closing_cov = build_chip_payload(
        "cover.closing_garage",
        SimpleNamespace(state="closing", attributes={"friendly_name": "Garage", "device_class": "garage"}),
        "bottom_right",
        appearance="quick_control",
    )
    assert closing_cov["sublabel"] == "Closing…" and closing_cov["icon"] == "mdi:garage-open", closing_cov
    # H4: locked lock with code_format omits unlock button and shows Code needed.
    pin_lock = build_chip_payload(
        "lock.pin_door",
        SimpleNamespace(state="locked", attributes={"friendly_name": "Side Door", "code_format": "^\\d{4}$"}),
        "bottom_right",
        appearance="quick_control",
    )
    assert "button" not in pin_lock and pin_lock["sublabel"] == "Code needed", pin_lock
    # H5: custom tap on alarm/lock defaults to confirm: True and honors tap_label.
    custom_alarm = build_chip_payload(
        "alarm_control_panel.armed_house",
        SimpleNamespace(state="armed_home", attributes={"friendly_name": "House Alarm"}),
        "bottom_right",
        {"tap_service": "script.disarm_helper", "tap_label": "Run disarm helper"},
        appearance="quick_control",
    )
    assert custom_alarm["button"]["confirm"] is True and custom_alarm["button"]["label"] == "Run disarm helper", custom_alarm
    # Unified Look theming: themed look with auto on_color omits on_color for generic entities so TV Look drives it,
    # while preserving semantic climate cool/heat and live RGB light colors.
    vp_switch = build_chip_payload(
        "switch.porch",
        SimpleNamespace(state="on", attributes={"friendly_name": "Porch"}),
        "bottom_left",
        appearance="quick_control",
        bar_look="viewport",
    )
    assert vp_switch.get("look") == "viewport" and "on_color" not in vp_switch, vp_switch
    vp_clim = build_chip_payload(
        "climate.ac",
        SimpleNamespace(state="cool", attributes={"friendly_name": "AC", "temperature": 70, "current_temperature": 72}),
        "bottom_left",
        appearance="quick_control",
        bar_look="viewport",
    )
    assert vp_clim.get("on_color") == "#4FC3F7", vp_clim
    vp_rgb = build_chip_payload(
        "light.strip",
        SimpleNamespace(state="on", attributes={"friendly_name": "Strip", "rgb_color": [200, 80, 255], "supported_color_modes": ["rgb"]}),
        "bottom_left",
        appearance="quick_control",
        bar_look="viewport",
    )
    assert vp_rgb.get("on_color") == "#C850FF", vp_rgb
    inherit_switch = build_chip_payload(
        "switch.porch",
        SimpleNamespace(state="on", attributes={"friendly_name": "Porch"}),
        "bottom_left",
        appearance="quick_control",
    )
    assert inherit_switch.get("on_color") == "#87D1EB", inherit_switch
    # SF6: inherited non-default TV chip_look omits on_color so TV Look themes ON tiles consistently with dock/OFF tiles.
    ember_inherited = build_chip_payload(
        "switch.porch",
        SimpleNamespace(state="on", attributes={"friendly_name": "Porch"}),
        "bottom_left",
        appearance="quick_control",
        tv_chip_look="ember",
    )
    assert "on_color" not in ember_inherited, ember_inherited
    # SF2: off thermostat with retained numeric target temperature omits step and requires confirm.
    off_clim = build_chip_payload(
        "climate.ac",
        SimpleNamespace(state="off", attributes={"friendly_name": "AC", "temperature": 70, "current_temperature": 72}),
        "bottom_left",
        appearance="quick_control",
    )
    assert off_clim["button"]["id"] == "toggle" and off_clim["button"].get("confirm") is True and "step" not in off_clim["button"], off_clim
    # SF3: fallback level 2 on active climate omits unusable adjust button instead of sending a dead action.
    fb_clim = build_chip_payload(
        "climate.ac",
        SimpleNamespace(state="cool", attributes={"friendly_name": "AC", "temperature": 70, "current_temperature": 72}),
        "bottom_left",
        appearance="quick_control",
        fallback_level=2,
    )
    assert "button" not in fb_clim, fb_clim

    qb_calls = []
    def make_qb_spy(dom, svc, fail=False):
        async def _handler(call):
            if fail:
                raise RuntimeError("boom")
            qb_calls.append((dom, svc, dict(call.data)))
        return _handler
    hass.services.async_register("alarm_control_panel", "alarm_arm_home", make_qb_spy("alarm_control_panel", "alarm_arm_home"))
    hass.services.async_register("alarm_control_panel", "alarm_arm_away", make_qb_spy("alarm_control_panel", "alarm_arm_away"))
    hass.services.async_register("climate", "turn_off", make_qb_spy("climate", "turn_off"))
    hass.services.async_register("climate", "turn_on", make_qb_spy("climate", "turn_on"))
    hass.services.async_register("climate", "set_hvac_mode", make_qb_spy("climate", "set_hvac_mode"))
    hass.services.async_register("script", "toggle_porch", make_qb_spy("script", "toggle_porch"))
    hass.services.async_register("script", "failing_script", make_qb_spy("script", "failing_script", fail=True))

    # Plant both an integration-owned orphan (must be pruned) and a manual qc_ chip + manual panel (must survive B1!).
    a.chips["qc_stale_orphan"] = {"id": "qc_stale_orphan", "text": "Old"}
    a.chips["qc_my_manual_status"] = {"id": "qc_my_manual_status", "text": "Manual"}
    box.quick_controls._owned_chips.add("qc_stale_orphan")
    await box.quick_controls._save_owned()
    a.settings["display"]["chip_dock_titles"] = {"top_left": "Manual Panel"}
    await box.snapshot()
    pre_qc_snap_id = box.snapshots[-1]["id"]
    pre_qc_snap_titles = dict(box.snapshots[-1]["settings"]["display"]["chip_dock_titles"])
    # Register a real test camera entity so camera-on-tap exercises the real herald.show_monitor schema & POST monitors!
    from unittest.mock import patch
    cam_ent = "camera.fixture"
    hass.states.async_set(cam_ent, "recording", {"friendly_name": "Front Door Cam"})
    hass.states.async_set(
        "climate.living_room", "heat",
        {"friendly_name": "Living Room AC", "temperature": 71, "current_temperature": 68, "hvac_action": "heating", "min_temp": 60, "max_temp": 85},
    )
    hass.states.async_set(
        "fan.ceiling", "on",
        {"friendly_name": "Ceiling Fan", "percentage": 75, "supported_features": 1},
    )
    hass.states.async_set(
        "light.sconces", "on",
        {"friendly_name": "Sconces", "brightness": 180, "supported_color_modes": ["brightness"]},
    )
    hass.states.async_set(
        "alarm_control_panel.home_alarm", "disarmed",
        {"friendly_name": "Home Alarm", "code_arm_required": False, "code_format": "number", "supported_features": 1},
    )
    hass.states.async_set(
        "alarm_control_panel.away_alarm", "disarmed",
        {"friendly_name": "Away Alarm", "code_arm_required": False, "supported_features": 2},
    )
    hass.states.async_set(
        "alarm_control_panel.pin_alarm", "disarmed",
        {"friendly_name": "PIN Alarm", "code_arm_required": True, "code_format": "number"},
    )
    hass.states.async_set(
        "sensor.porch_temp", "74",
        {"friendly_name": "Porch Temp", "unit_of_measurement": "°F", "device_class": "temperature"},
    )
    hass.states.async_set(
        "script.failing_script", "off",
        {"friendly_name": "Broken Script"},
    )
    hass.config_entries.async_update_entry(
        box.entry,
        options={
            "quick_controls": [
                "climate.living_room",
                "fan.ceiling",
                "light.sconces",
                cam_ent,
                "alarm_control_panel.home_alarm",
                "alarm_control_panel.away_alarm",
                "alarm_control_panel.pin_alarm",
                "sensor.porch_temp",
                "script.failing_script",
            ],
            "quick_controls_position": "bottom_right",
            "quick_controls_layout": "grid",
            "quick_controls_appearance": "quick_control",
            "quick_controls_dock": "panel",
            "quick_controls_title": "Living Room",
            "quick_controls_show_clock": True,
            "quick_controls_on_color": "sky",
            "quick_controls_dock_color": "#0F1416",
            "quick_controls_dock_opacity": 90,
            "quick_controls_transition": "slide",
            "quick_controls_grid_rows": "even",
            "quick_controls_auto_close": 45,
            "quick_controls_auto_close_domains": ["camera", "script"],
            "quick_controls_overrides": {
                "light.sconces": {"icon_on": "mdi:wall-sconce-flat", "icon_off": "mdi:wall-sconce-flat-outline"},
                cam_ent: {"expanded": True, "camera_look": "glass", "camera_close_after": 120},
                "sensor.porch_temp": {"tap_service": "script.toggle_porch", "tap_data": {"source": "hud"}, "tap_label": "Toggle porch"},
                "script.failing_script": {"tap_service": "script.failing_script"},
            },
        },
    )
    await until(
        lambda: "qc_script_failing_script" in a.chips
        and "qc_stale_orphan" not in a.chips
        and "qc_my_manual_status" in a.chips
        and a.settings["display"]["chip_dock_titles"] == {"top_left": "Manual Panel", "bottom_right": "Living Room"}
        and a.settings["display"]["chip_dock_clocks"] == {"bottom_right": True}
        and a.settings["display"]["chip_dock_colors"] == {"bottom_right": "#0F1416"}
        and a.settings["display"]["chip_dock_opacities"] == {"bottom_right": 90}
        and a.settings["display"]["chip_dock_transitions"] == {"bottom_right": "slide"}
        and a.settings["display"]["chip_grid_rows"] == {"bottom_right": "even"}
        and a.settings["display"]["hud_idle_timeout"] == 45
    )
    # B2: Quick Controls settings write must NOT mutate existing restore snapshot in place!
    pre_snap_now = next((s for s in box.snapshots if s["id"] == pre_qc_snap_id), None)
    assert pre_snap_now is not None and pre_snap_now["settings"]["display"]["chip_dock_titles"] == pre_qc_snap_titles, (
        pre_snap_now, pre_qc_snap_titles
    )
    # PLAN-20261209-button-color-alpha T03: a TV without style_v5 gets #AARRGGBB cut to #RRGGBB; message text is left alone.
    saved_data = box.data
    box.data = dict(saved_data or {}, style_v5=False)
    old_tv = box.quick_controls._tv_colors(
        {"color": "#80FF0000", "on_color": "#66FFB74D", "meter": {"color": "#CC00FF00", "value": 3},
         "style": {"text_color": "#80FFFFFF"}, "text": "#12345678", "chip_dock_colors": {"bottom_right": "#80112233"}}
    )
    assert old_tv == {"color": "#FF0000", "on_color": "#FFB74D", "meter": {"color": "#00FF00", "value": 3},
                      "style": {"text_color": "#FFFFFF"}, "text": "#12345678",
                      "chip_dock_colors": {"bottom_right": "#112233"}}, old_tv
    box.data = dict(saved_data or {}, style_v5=True)
    assert box.quick_controls._tv_colors({"color": "#80FF0000"}) == {"color": "#80FF0000"}
    box.data = saved_data
    # The dock colour reaches PUT settings through _sync_bar_settings: six digits for a TV without style_v5.
    dock_options = dict(box.entry.options)
    a.flags["style_v5"] = False
    await box.async_refresh()
    hass.config_entries.async_update_entry(box.entry, options=dict(dock_options, quick_controls_dock_color="#80112233"))
    await until(lambda: a.settings["display"]["chip_dock_colors"] == {"bottom_right": "#112233"})
    a.flags["style_v5"] = True
    await box.async_refresh()
    hass.config_entries.async_update_entry(box.entry, options=dict(dock_options, quick_controls_dock_color="#80112244"))
    await until(lambda: a.settings["display"]["chip_dock_colors"] == {"bottom_right": "#80112244"})
    hass.config_entries.async_update_entry(box.entry, options=dock_options)
    await until(lambda: a.settings["display"]["chip_dock_colors"] == {"bottom_right": "#0F1416"})
    print("PASS Quick Controls send six-digit colours to TVs without style_v5")
    qb_clim = a.chips["qc_climate_living_room"]
    assert qb_clim["variant"] == "quick_control" and qb_clim["tile_size"] == "tall", qb_clim
    assert qb_clim["badge"] == "68°" and qb_clim["icon_animation"] == "pulse", qb_clim
    assert qb_clim["button"]["id"] == "adjust" and qb_clim["button"]["step"] is True, qb_clim
    # Climate safety: adjust button never toggles power; turning back on from off restores last mode ("cool") with confirm guard.
    hass.states.async_set(
        "climate.living_room", "cool",
        {"friendly_name": "Living Room AC", "temperature": 70, "current_temperature": 72, "hvac_modes": ["off", "cool", "heat"], "min_temp": 60, "max_temp": 85},
    )
    await until(lambda: a.chips["qc_climate_living_room"]["sublabel"] == "Cool")
    a.emit("chip.button", id="qc_climate_living_room", button="adjust")
    await asyncio.sleep(0.1)
    assert not any(dom == "climate" for dom, _, _ in qb_calls), qb_calls
    hass.states.async_set(
        "climate.living_room", "off",
        {"friendly_name": "Living Room AC", "temperature": 70, "current_temperature": 72, "hvac_modes": ["off", "cool", "heat"], "min_temp": 60, "max_temp": 85},
    )
    await until(lambda: a.chips["qc_climate_living_room"]["button"]["id"] == "toggle")
    assert a.chips["qc_climate_living_room"]["button"]["confirm"] is True, a.chips["qc_climate_living_room"]
    assert "step" not in a.chips["qc_climate_living_room"]["button"], a.chips["qc_climate_living_room"]
    # SF2: stepping while off must be rejected even if a temperature attribute is still present.
    assert await box.quick_controls.async_handle_chip_button({"id": "qc_climate_living_room", "button": "step_up"}) is False
    a.emit("chip.button", id="qc_climate_living_room", button="toggle")
    await until(lambda: ("climate", "set_hvac_mode", {"entity_id": "climate.living_room", "hvac_mode": "cool"}) in qb_calls)
    assert not any(svc == "turn_on" for dom, svc, _ in qb_calls if dom == "climate"), qb_calls
    qb_calls.clear()
    qb_fan = a.chips["qc_fan_ceiling"]
    assert qb_fan["variant"] == "quick_control" and qb_fan["tile_size"] == "medium", qb_fan
    assert qb_fan["icon_animation"] == "spin" and qb_fan["on_color"] == "#87D1EB", qb_fan
    qb_light = a.chips["qc_light_sconces"]
    assert qb_light["icon"] == "mdi:wall-sconce-flat" and qb_light["on_color"] == "#87D1EB", qb_light
    hass.states.async_set(
        "light.sconces", "off",
        {"friendly_name": "Sconces", "supported_color_modes": ["brightness"]},
    )
    await until(lambda: a.chips["qc_light_sconces"]["icon"] == "mdi:wall-sconce-flat-outline")
    cam_cid = chip_id_for(cam_ent)
    qb_cam = a.chips[cam_cid]
    assert qb_cam["icon"] == "mdi:cctv" and qb_cam["button"]["id"] == "show", qb_cam
    # H3: code_arm_required=False with code_format still arms home; ARM_AWAY-only panel arms away.
    qb_alarm = a.chips["qc_alarm_control_panel_home_alarm"]
    assert qb_alarm["button"]["id"] == "arm_home" and qb_alarm["button"]["confirm"] is True, qb_alarm
    qb_away = a.chips["qc_alarm_control_panel_away_alarm"]
    assert qb_away["button"]["id"] == "arm_away" and qb_away["button"]["confirm"] is True, qb_away
    assert "button" not in a.chips["qc_alarm_control_panel_pin_alarm"]
    qb_sensor = a.chips["qc_sensor_porch_temp"]
    assert qb_sensor["kind"] == "control" and qb_sensor["button"]["id"] == "tap" and qb_sensor["button"]["label"] == "Toggle porch", qb_sensor
    # H7: failing script must NOT auto-close HUD.
    a.flags["hud_open"] = True
    a.emit("chip.button", id="qc_script_failing_script", button="tap")
    await asyncio.sleep(0.15)
    assert a.flags["hud_open"] is True
    # Real camera tap goes through herald.show_monitor -> POST monitors and auto-closes HUD!
    before_mons = len(a.seen("POST", "monitors"))
    with patch("homeassistant.components.camera.async_get_stream_source", return_value="rtsp://127.0.0.1:8554/front"):
        a.emit("chip.button", id=cam_cid, button="show")
        a.emit("chip.button", id="qc_alarm_control_panel_home_alarm", button="arm_home")
        a.emit("chip.button", id="qc_alarm_control_panel_away_alarm", button="arm_away")
        a.emit("chip.button", id="qc_sensor_porch_temp", button="tap")
        await until(lambda: len(a.seen("POST", "monitors")) == before_mons + 1 and len(qb_calls) == 3 and a.flags["hud_open"] is False)
    mon_body = a.seen("POST", "monitors")[-1]
    assert mon_body["id"] == "qc_camera" and mon_body["look"] == "glass" and mon_body["start"] == "expanded", mon_body
    assert mon_body["style"] == {"sticky_cap": 120}, mon_body
    # The tile shows that its camera is open. Tapping it again closes the HUD, then gives the camera the remote.
    await until(lambda: a.chips[cam_cid]["sublabel"] == "Showing" and a.chips[cam_cid]["button"]["label"] == "Go to Front Door Cam")
    before_del = len(a.seen("DELETE", "cards/qc_camera"))
    a.flags["hud_open"] = True
    start = len(a.calls)
    a.emit("chip.button", id=cam_cid, button="show")
    await until(lambda: a.seen("POST", "monitors/qc_camera/focus"))
    order = [(r[0], r[1]) for r in a.calls[start:]]
    assert order.index(("PUT", "hud")) < order.index(("POST", "monitors/qc_camera/focus")), order
    await asyncio.sleep(0.05)
    assert a.flags["hud_open"] is False and len(a.seen("DELETE", "cards/qc_camera")) == before_del
    assert a.chips[cam_cid]["button"]["label"] == "Go to Front Door Cam"
    # A camera that can't take the remote is closed by its tile, as before.
    a.next["POST", "monitors/qc_camera/focus"] = (409, {"ok": False, "error": "monitor unavailable"})
    a.emit("chip.button", id=cam_cid, button="show")
    await until(lambda: len(a.seen("DELETE", "cards/qc_camera")) == before_del + 1)
    await until(lambda: a.chips[cam_cid]["button"]["label"] == "Show Front Door Cam")
    # A camera that has to wait is called off by its tile. Once it is on screen, the tile leads to it.
    a.next["POST", "monitors"] = (200, {"ok": True, "id": "qc_camera", "state": "queued", "reason": None})
    with patch("homeassistant.components.camera.async_get_stream_source", return_value="rtsp://127.0.0.1:8554/front"):
        a.emit("chip.button", id=cam_cid, button="show")
        await until(lambda: a.chips[cam_cid]["sublabel"] == "Queued" and a.chips[cam_cid]["button"]["label"] == "Close Front Door Cam")
    a.emit("card.shown", id="qc_camera", category="camera", ms=5)
    await until(lambda: a.chips[cam_cid]["sublabel"] == "Showing" and a.chips[cam_cid]["button"]["label"] == "Go to Front Door Cam")
    # Nobody may have heard about it: the tile asks the TV before it acts.
    box.quick_controls._open_camera_state = "queued"
    a.cards["qc_camera"] = {"id": "qc_camera", "category": "camera", "state": "showing", "reason": None}
    focused = len(a.seen("POST", "monitors/qc_camera/focus"))
    a.emit("chip.button", id=cam_cid, button="show")
    await until(lambda: len(a.seen("POST", "monitors/qc_camera/focus")) == focused + 1)
    # A TV that doesn't answer keeps its camera.
    from custom_components.herald.client import ApiError as NoAnswer
    with patch.object(box.quick_controls.box, "request", AsyncMock(side_effect=NoAnswer())):
        assert await box.quick_controls._handle_button({"id": cam_cid, "button": "show"}) is False
    assert box.quick_controls._open_camera and len(a.seen("DELETE", "cards/qc_camera")) == before_del + 1
    a.emit("card.ended", id="qc_camera", reason="dismissed")
    a.cards.pop("qc_camera", None)
    await until(lambda: a.chips[cam_cid]["button"]["label"] == "Show Front Door Cam")
    # Re-opening camera then dismissing on TV (card.ended) also resets the Quick Controls camera tile.
    with patch("homeassistant.components.camera.async_get_stream_source", return_value="rtsp://127.0.0.1:8554/front"):
        a.emit("chip.button", id=cam_cid, button="show")
        await until(lambda: a.chips[cam_cid]["sublabel"] == "Showing")
    # A card.ended(reason="replaced") event must NOT clear the active camera tile.
    a.emit("card.ended", id="qc_camera", reason="replaced")
    await asyncio.sleep(0.05)
    assert a.chips[cam_cid]["sublabel"] == "Showing", a.chips[cam_cid]
    a.emit("card.ended", id="qc_camera", reason="dismissed")
    await until(lambda: a.chips[cam_cid]["button"]["label"] == "Show Front Door Cam")
    # A DND-skipped monitor response (state="skipped") must NOT label the camera tile "Showing".
    a.next["POST", "monitors"] = (200, {"ok": True, "id": "qc_camera", "state": "skipped", "reason": "dnd"})
    with patch("homeassistant.components.camera.async_get_stream_source", return_value="rtsp://127.0.0.1:8554/front"):
        before_skip_mon = len(a.seen("POST", "monitors"))
        a.emit("chip.button", id=cam_cid, button="show")
        await until(lambda: len(a.seen("POST", "monitors")) == before_skip_mon + 1)
    await asyncio.sleep(0.05)
    assert a.chips[cam_cid]["sublabel"] != "Showing" and a.chips[cam_cid]["button"]["label"] == "Show Front Door Cam", a.chips[cam_cid]
    assert ("alarm_control_panel", "alarm_arm_home", {"entity_id": "alarm_control_panel.home_alarm"}) in qb_calls, qb_calls
    assert ("alarm_control_panel", "alarm_arm_away", {"entity_id": "alarm_control_panel.away_alarm"}) in qb_calls, qb_calls
    assert ("script", "toggle_porch", {"source": "hud"}) in qb_calls, qb_calls
    # H2 + B1: Simulate HA restart (fresh QuickControls loads persisted ownership) then clear QC — manual panel & chip stay!
    box.quick_controls.async_stop()
    box.quick_controls = QuickControls(hass, box)
    await box.snapshot()
    hass.config_entries.async_update_entry(box.entry, options={"quick_controls": []})
    await box.quick_controls.async_start()
    await until(
        lambda: a.settings["display"]["chip_layouts"] == {}
        and a.settings["display"]["chip_docks"] == {}
        and a.settings["display"]["chip_dock_titles"] == {"top_left": "Manual Panel"}
        and a.settings["display"]["chip_dock_clocks"] == {}
        and a.settings["display"]["chip_dock_colors"] == {}
        and a.settings["display"]["chip_dock_opacities"] == {}
        and a.settings["display"]["chip_dock_transitions"] == {}
        and a.settings["display"]["chip_grid_rows"] == {}
        and a.settings["display"]["hud_idle_timeout"] == 0
    )
    assert "qc_my_manual_status" in a.chips, "manual qc_ chip must survive clear"
    # B1: Empty-options startup and async_remove_entry never delete manual qc_ chips or manual panels,
    # while async_remove_entry DOES clean up chips & display keys owned by that entry.
    from custom_components.herald import async_remove_entry
    from custom_components.herald.quick_controls import owned_store_for
    a.chips["qc_owned_by_removed"] = {"id": "qc_owned_by_removed", "text": "Owned"}
    a.settings["display"]["chip_docks"] = {"bottom_right": "panel", "top_left": "scrim"}
    a.settings["display"]["hud_idle_timeout"] = 60
    rem_store = owned_store_for(hass, "removed_entry_id")
    await rem_store.async_save(
        {
            "chips": ["qc_owned_by_removed"],
            "positions": {"chip_docks": ["bottom_right", "panel"]},
            "idle": 60,
        }
    )
    await async_remove_entry(
        hass,
        SimpleNamespace(entry_id="removed_entry_id", unique_id="removed_uid", data=dict(box.entry.data)),
    )
    assert "qc_owned_by_removed" not in a.chips, a.chips
    assert "qc_my_manual_status" in a.chips, a.chips
    assert a.settings["display"]["chip_docks"] == {"top_left": "scrim"}, a.settings["display"]["chip_docks"]
    assert a.settings["display"]["chip_dock_titles"] == {"top_left": "Manual Panel"}, a.settings["display"]["chip_dock_titles"]
    assert a.settings["display"]["hud_idle_timeout"] == 0, a.settings["display"]
    # Additional Astra re-review regression probes:
    # 1. Older TV (style_v3=False): selecting & clearing an entity NEVER deletes a pre-existing manual chip at that ID.
    a.chips["qc_switch_porch"] = {"id": "qc_switch_porch", "text": "Manual Porch"}
    hass.states.async_set("switch.porch", "off", {"friendly_name": "Porch"})
    a.flags["style_v3"] = False
    await box.async_refresh()
    hass.config_entries.async_update_entry(box.entry, options={"quick_controls": ["switch.porch"]})
    await asyncio.sleep(0.05)
    hass.config_entries.async_update_entry(box.entry, options={"quick_controls": []})
    await asyncio.sleep(0.05)
    assert "qc_switch_porch" in a.chips, "older TV clear must never delete unowned manual chip"
    a.flags["style_v3"] = True
    await box.async_refresh()
    a.chips.pop("qc_switch_porch", None)
    # 2. SF11: 40-emoji title (40 code points, 80 UTF-16 units) is preserved intact, not truncated to 20.
    emoji_title = "🏠" * 40
    hass.config_entries.async_update_entry(
        box.entry,
        options={
            "quick_controls": ["switch.porch"],
            "quick_controls_position": "bottom_right",
            "quick_controls_appearance": "square",
            "quick_controls_dock": "panel",
            "quick_controls_title": emoji_title,
            "quick_controls_overrides": {"switch.porch": {"variant": "quick_control"}},
        },
    )
    await until(lambda: a.settings["display"]["chip_dock_titles"].get("bottom_right") == emoji_title and "qc_switch_porch" in a.chips)
    assert a.chips["qc_switch_porch"].get("on_color") == "#87D1EB" or a.chips["qc_switch_porch"]["variant"] == "quick_control"
    # 3. SF6: square bar with per-entity variant=quick_control override resyncs when TV chip_look changes to ember.
    hass.states.async_set("switch.porch", "on", {"friendly_name": "Porch"})
    await until(lambda: a.chips["qc_switch_porch"].get("on_color") == "#87D1EB")
    a.settings["display"]["chip_look"] = "ember"
    a.emit("settings.changed", revision=a.settings["revision"] + 1)
    await until(lambda: "on_color" not in a.chips["qc_switch_porch"])
    a.settings["display"]["chip_look"] = "glass"
    a.emit("settings.changed", revision=a.settings["revision"] + 1)
    await until(lambda: a.chips["qc_switch_porch"].get("on_color") == "#87D1EB")
    # 4. B1 manual panel edit preserved on clear: user changes bottom_right dock from panel -> scrim manually, then clears QC.
    a.settings["display"]["chip_docks"]["bottom_right"] = "scrim"
    a.emit("settings.changed", revision=a.settings["revision"] + 1)
    await until(lambda: box.display.get("chip_docks", {}).get("bottom_right") == "scrim")
    # 5. B1 in-flight PUT race: hold a PUT in flight, clear options, release PUT -> chip must NOT reappear!
    put_started = asyncio.Event()
    release_put = asyncio.Event()
    orig_req = box.request
    async def slow_put(method, path, body=None, **kw):
        if method == "PUT" and path == "chips/qc_switch_porch":
            put_started.set()
            await release_put.wait()
        return await orig_req(method, path, body, **kw)
    box.request = slow_put
    try:
        hass.states.async_set("switch.porch", "off", {"friendly_name": "Porch"})
        await asyncio.wait_for(put_started.wait(), timeout=30)
        hass.config_entries.async_update_entry(box.entry, options={"quick_controls": []})
        await asyncio.sleep(0.05)
        release_put.set()
        await until(lambda: "qc_switch_porch" not in a.chips and "qc_switch_porch" not in box.quick_controls._owned_chips and not box.quick_controls._entities)
        await asyncio.sleep(0.05)
    finally:
        box.request = orig_req
    assert a.settings["display"]["chip_docks"].get("bottom_right") == "scrim", "manual dock edit must survive clear"
    # 6. Queued action >30s expired at dequeue is dropped without calling HA service.
    hass.config_entries.async_update_entry(box.entry, options={"quick_controls": ["switch.porch"]})
    await until(lambda: "qc_switch_porch" in a.chips)
    stale_calls = []
    hass.services.async_register("homeassistant", "toggle", lambda call: stale_calls.append(dict(call.data)))
    box.quick_controls.enqueue_chip_button(
        {"id": "qc_switch_porch", "button": "toggle", "time": int(time.time() * 1000) - 35000}
    )
    await asyncio.sleep(0.1)
    assert not stale_calls, f"stale queued press should be dropped: {stale_calls}"
    # 7. SF2 deferred climate step callback rechecks OFF state before firing set_temperature.
    temp_calls = []
    hass.services.async_register("climate", "set_temperature", lambda call: temp_calls.append(dict(call.data)))
    hass.states.async_set(
        "climate.living_room", "cool",
        {"friendly_name": "Living Room AC", "temperature": 70, "current_temperature": 72, "min_temp": 60, "max_temp": 85},
    )
    hass.config_entries.async_update_entry(box.entry, options={"quick_controls": ["climate.living_room"]})
    await until(lambda: "qc_climate_living_room" in a.chips)
    assert await box.quick_controls.async_handle_chip_button({"id": "qc_climate_living_room", "button": "step_up"}) is True
    assert await box.quick_controls.async_handle_chip_button({"id": "qc_climate_living_room", "button": "step_up"}) is True
    # Immediately turn climate off before the 0.35s coalesced step timer fires.
    hass.states.async_set(
        "climate.living_room", "off",
        {"friendly_name": "Living Room AC", "temperature": 71, "current_temperature": 72, "min_temp": 60, "max_temp": 85},
    )
    await asyncio.sleep(0.5)
    assert len(temp_calls) == 1 and temp_calls[0]["temperature"] == 71, f"deferred step fired while off: {temp_calls}"
    # 8. SF1 dirty chip retries on healthy poll even without disconnect/reconcile.
    a.next["PUT", "chips/qc_switch_porch"] = (500, {"ok": False})
    hass.config_entries.async_update_entry(box.entry, options={"quick_controls": ["switch.porch"]})
    await until(lambda: "switch.porch" in box.quick_controls._dirty_entities)
    assert "qc_switch_porch" not in a.chips
    a.next["GET", "events"] = (200, {"ok": True, "stream": a.stream, "gap": False, "reset": False, "seq": a.events[-1]["seq"], "events": []})
    a.wake.set()
    a.wake = asyncio.Event()
    await until(lambda: "qc_switch_porch" in a.chips and "switch.porch" not in box.quick_controls._dirty_entities)
    hass.config_entries.async_update_entry(box.entry, options={"quick_controls": []})
    await until(lambda: "qc_switch_porch" not in a.chips)
    # 9. Herald Pro Free-tier cap (3 entities, row/square/scrim, custom Look preserved, Pro Look stripped)
    #    + live license.changed unlock + Pro->Free downgrade with failed excess delete retry + independent household sync.
    from custom_components.herald import async_remove_entry, pro as herald_pro
    from custom_components.herald.quick_controls import owned_store_for
    from fake_herald import make_test_pro_keypair, sign_test_pro_token

    test_priv, test_pub_der = make_test_pro_keypair()
    orig_pub_der = herald_pro._PUBLIC_KEY_DER
    herald_pro._PUBLIC_KEY_DER = test_pub_der
    try:
        good_pro_token = sign_test_pro_token(test_priv, "ord_events_household")
        for i in range(4):
            hass.states.async_set(f"light.free_{i}", "on", {"friendly_name": f"Free {i}", "brightness": 180, "supported_color_modes": ["brightness"]})
        a.flags["pro"] = False
        a.flags["pro_source"] = "free"
        await box.async_refresh()
        # User custom Look survives on Free; Pro built-in Look (ember) is stripped.
        a.settings["looks"].append({"id": "my_custom_look", "name": "My custom Look", "style": {"font": "serif"}})
        hass.config_entries.async_update_entry(
            box.entry,
            options={
                "quick_controls": [f"light.free_{i}" for i in range(4)],
                "quick_controls_position": "bottom_left",
                "quick_controls_layout": "grid",
                "quick_controls_appearance": "quick_control",
                "quick_controls_dock": "panel",
                "quick_controls_title": "Should Hide On Free",
                "quick_controls_look": "my_custom_look",
            },
        )
        await until(lambda: "qc_light_free_2" in a.chips)
        assert a.chips["qc_light_free_0"].get("look") == "my_custom_look", a.chips["qc_light_free_0"]
        hass.config_entries.async_update_entry(
            box.entry,
            options={
                "quick_controls": [f"light.free_{i}" for i in range(4)],
                "quick_controls_position": "bottom_left",
                "quick_controls_layout": "grid",
                "quick_controls_appearance": "quick_control",
                "quick_controls_dock": "panel",
                "quick_controls_title": "Should Hide On Free",
                "quick_controls_style": {"chip_font": "mono", "chip_text_scale": 115, "font": "serif",
                                         "pattern": "custom", "pattern_tile": "pt1:" + "1b" * 144},
                "quick_controls_overrides": {"light.free_0": {"style": {"chip_font_weight": "black",
                                                                        "stripe": "right", "stripe_width": "double"}},
                                             "light.free_1": {"look": "pink-press"}},
                "quick_controls_look": "ember",
            },
        )
        await until(lambda: a.chips.get("qc_light_free_0", {}).get("look") is None)
        assert "qc_light_free_3" not in a.chips, "Free tier caps Quick Controls at 3 entities"
        assert all(a.chips[f"qc_light_free_{i}"]["source"] == "quick_controls" for i in range(3)), a.chips
        assert a.chips["qc_light_free_0"]["variant"] == "square", a.chips["qc_light_free_0"]
        assert "step" not in (a.chips["qc_light_free_0"].get("button") or {}), a.chips["qc_light_free_0"]
        assert a.settings["display"]["chip_layouts"].get("bottom_left") == "row", a.settings["display"]
        assert a.settings["display"]["chip_docks"].get("bottom_left") == "scrim", a.settings["display"]
        assert "bottom_left" not in a.settings["display"].get("chip_dock_titles", {}), a.settings["display"]
        assert a.chips["qc_light_free_0"]["style"] == {"font": "serif"}
        # Simulate TV QR unlock -> license.changed persists to independent store (even with NO Herald settings entry!) & expands!
        a.license_token = good_pro_token
        a.flags["pro"] = True
        a.flags["pro_source"] = "license"
        a.emit("license.changed", pro=True, source="license")
        await until(
            lambda: "qc_light_free_3" in a.chips
            and a.chips["qc_light_free_0"]["variant"] == "quick_control"
            and a.settings["display"]["chip_layouts"].get("bottom_left") == "grid"
            and a.settings["display"]["chip_docks"].get("bottom_left") == "panel"
            and a.settings["display"]["chip_dock_titles"].get("bottom_left") == "Should Hide On Free"
        )
        assert await herald_pro.async_stored_token(hass) == good_pro_token

        assert a.chips["qc_light_free_0"]["style"] == {
            "font": "serif", "chip_font": "mono", "chip_font_weight": "black", "chip_text_scale": 115,
            "pattern": "custom", "pattern_tile": "pt1:" + "1b" * 144,
            "stripe": "right", "stripe_width": "double",
        }
        assert "chip_font_weight" not in a.chips["qc_light_free_1"]["style"]
        assert a.chips["qc_light_free_1"]["look"] == "pink-press"
        box.data["surface_detail_v1"] = False
        _, _, _, _, _, _, bar_style, per_entity, *_ = box.quick_controls._configured()
        assert "pattern" not in bar_style and "stripe" not in per_entity["light.free_0"]["style"]
        assert "look" not in per_entity["light.free_1"]
        assert box.entry.options["quick_controls_overrides"]["light.free_0"]["style"]["stripe_width"] == "double"
        box.data["typography_v1"] = False
        _, _, _, _, _, _, bar_style, per_entity, *_ = box.quick_controls._configured()
        assert bar_style == {"font": "serif"} and not per_entity["light.free_0"].get("style")
        assert box.entry.options["quick_controls_style"]["chip_text_scale"] == 115
        box.data["typography_v1"] = True
        box.data["surface_detail_v1"] = True
        # Legacy pre-rename HA options migrate cleanly while preserving a genuine custom "quickbars" Look.
        from custom_components.herald.quick_controls import (
            normalize_appearance,
            normalize_look_id,
            normalize_overrides,
        )
        assert normalize_appearance("quickbar") == "quick_control"
        assert normalize_look_id("quickbars") == "quick-controls"
        assert normalize_look_id("quickbars", frozenset({"quickbars"})) == "quickbars"
        migrated_ov = normalize_overrides({"light.free_0": {"variant": "quickbar", "look": "quickbars"}})
        assert migrated_ov["light.free_0"]["variant"] == "quick_control"
        assert migrated_ov["light.free_0"]["look"] == "quick-controls"
        custom_ov = normalize_overrides(
            {"light.free_0": {"variant": "quickbar", "look": "quickbars"}},
            frozenset({"quickbars"}),
        )
        assert custom_ov["light.free_0"]["look"] == "quickbars"

        # Same-position Free downgrade protects a manual TV edit at that same position (grid -> manual column stays column).
        a.settings["display"]["chip_layouts"]["bottom_left"] = "column"

        # Pro -> Free downgrade with a failed excess-chip DELETE retries orphan cleanup cleanly on next healthy poll.
        a.next["DELETE", "chips/qc_light_free_3"] = (503, {"ok": False, "error": "busy"})
        a.license_token = None
        a.flags["pro"] = False
        a.flags["pro_source"] = "free"
        a.emit("license.changed", pro=False, source="free")
        await until(lambda: a.chips.get("qc_light_free_0", {}).get("variant") == "square")
        assert a.settings["display"]["chip_layouts"].get("bottom_left") == "column", (
            "Same-position Free downgrade must preserve manual TV edit"
        )
        assert a.settings["display"]["chip_docks"].get("bottom_left") == "scrim", (
            "Unchanged Pro dock downgrades cleanly to scrim"
        )
        assert a.chips["qc_light_free_0"]["style"] == {"font": "serif"}
        assert box.entry.options["quick_controls_overrides"]["light.free_0"]["style"]["chip_font_weight"] == "black"
        print("PASS Quick Controls restore individual text on Pro and keep settings on Free and older TVs")
        # Runtime stepping is gated on Free even if a step event arrives.
        assert await box.quick_controls.async_handle_chip_button({"id": "qc_light_free_0", "button": "step_up"}) is False
        # B2: Free-tier climate tile stays focusable/toggleable when active (does not strip button to None).
        from custom_components.herald.quick_controls import build_chip_payload
        free_clim_st = SimpleNamespace(
            state="heat",
            attributes={"friendly_name": "Hallway Thermostat", "temperature": 71.0, "current_temperature": 69.0},
        )
        free_clim_chip = build_chip_payload("climate.hallway", free_clim_st, "bottom_left", allow_step=False)
        assert free_clim_chip.get("button", {}).get("id") == "toggle", free_clim_chip
        assert "step" not in free_clim_chip.get("button", {}), free_clim_chip
        assert free_clim_chip["button"].get("confirm") is True, free_clim_chip
        # Explicit TV deactivation opts that TV out of automatic HA re-activation on reconnect.
        await herald_pro.async_reconcile_box(hass, box)
        assert a.flags.get("pro") is False and a.license_token is None, (
            "Explicit TV deactivation must not be undone by reconnect reconcile"
        )
        # B5: Failed Pro household store load must NOT clobber household_opt_out or adopt a Pro TV's token.
        orig_store_fn = herald_pro._license_store
        store_state = {"household_opt_out": True}
        load_attempts = [0]
        saved_writes = []
        class _FlakyStore:
            async def async_load(self):
                load_attempts[0] += 1
                if load_attempts[0] == 1:
                    raise OSError("disk busy")
                return dict(store_state)
            async def async_save(self, payload):
                saved_writes.append(dict(payload))
                store_state.clear()
                store_state.update(payload)
            async def async_remove(self):
                store_state.clear()
        saved_pro_cache = {k: hass.data["herald"].get(k) for k in ("pro_token", "pro_token_loaded", "pro_store_load_failed", "pro_opted_out", "pro_household_opt_out")}
        try:
            herald_pro._license_store = lambda _h: _FlakyStore()
            for k in ("pro_token", "pro_token_loaded", "pro_store_load_failed", "pro_opted_out", "pro_household_opt_out"):
                hass.data["herald"].pop(k, None)
            class _ProTvBox:
                device_id = "pro-tv-b5"
                data = {"pro": True, "pro_source": "license"}
                async def request(self, method, path, body=None):
                    assert path == "license/export"
                    return {"ok": True, "token": good_pro_token}
            retry_needed = await herald_pro.async_reconcile_box(hass, _ProTvBox())
            assert retry_needed is True and saved_writes == [] and store_state == {"household_opt_out": True}
            # Next reconcile succeeds on read, honors household_opt_out=True, and still does NOT adopt token.
            retry_needed2 = await herald_pro.async_reconcile_box(hass, _ProTvBox())
            assert retry_needed2 is False and saved_writes == [] and store_state == {"household_opt_out": True}
            assert load_attempts[0] == 2
        finally:
            herald_pro._license_store = orig_store_fn
            for k, v in saved_pro_cache.items():
                if v is None:
                    hass.data["herald"].pop(k, None)
                else:
                    hass.data["herald"][k] = v
        # HTTP 402 from TV surfaces a clear Herald Pro error rather than generic 'request failed'.
        from custom_components.herald.client import ApiError as HeraldApiError
        a.next["POST", "cards"] = (
            402,
            {"ok": False, "error": "Herald Pro required for metrics cards (https://herald.tbrkr.co)"},
        )
        try:
            await box.request("POST", "cards", {"title": "CPU"})
            assert False, "expected 402 ApiError"
        except HeraldApiError as exc:
            assert exc.status == 402 and "Herald Pro required for metrics cards" in exc.error, exc.error

        # Household fan-out skips legacy 0.6.3 TVs that do not advertise 'pro' in /v1/status.
        legacy_hits = []
        class _LegacyBox:
            device_id = "legacy-063-tv"
            data = {"ok": True, "screen_on": True}
            entry = SimpleNamespace(title="Legacy TV")
            async def request(self, *args, **kwargs):
                legacy_hits.append((args, kwargs))
                raise AssertionError("must not POST /v1/license to 0.6.3 TV")
        hass.data["herald"]["boxes"]["legacy-063-tv"] = _LegacyBox()
        try:
            await herald_pro.async_sync_license_to_all_boxes(hass, good_pro_token)
            assert legacy_hits == []
        finally:
            hass.data["herald"]["boxes"].pop("legacy-063-tv", None)

        assert "qc_light_free_3" in a.chips and box.quick_controls.has_dirty(), "Failed excess delete stays dirty for retry"
        a.next["GET", "events"] = (200, {"ok": True, "stream": a.stream, "gap": False, "reset": False, "seq": a.events[-1]["seq"], "events": []})
        a.wake.set()
        a.wake = asyncio.Event()
        await until(lambda: "qc_light_free_3" not in a.chips)

        # Manual edit directly on TV WITHOUT waiting for HA snapshot is still protected on clear (live GET /v1/settings check!).
        a.settings["display"]["chip_docks"]["bottom_left"] = "panel"
        hass.config_entries.async_update_entry(box.entry, options={"quick_controls": []})
        await until(lambda: "qc_light_free_0" not in a.chips)
        assert a.settings["display"]["chip_docks"].get("bottom_left") == "panel", "Unseen manual TV edit preserved on clear"

        # Two-receiver household sync WITHOUT Herald settings entry:
        #   - Free TV B paired AFTER Pro TV A gets auto-unlocked on start from independent store.
        #   - Sleeping/offline TV B receives stored token when its coordinator recovers.
        from fake_herald import FakeHerald

        b_free = await FakeHerald("Bedroom").start()
        try:
            b_free.flags["pro"] = False
            b_free.flags["pro_source"] = "free"
            b_entry = await pair(hass, b_free)
            await until(lambda: b_free.flags.get("pro") is True and b_free.license_token == good_pro_token)
            # Pairing finishes when the TV accepts the token. Drain the separate
            # activation event before staging a later loss on that same TV.
            await until(lambda: b_entry.runtime_data.device_id in activated)
            # Now simulate B losing license while offline and recovering -> reconcile_due re-pushes stored household license.
            b_free.license_token = None
            b_free.flags["pro"] = False
            b_free.flags["pro_source"] = "free"
            b_box = b_entry.runtime_data
            b_box.data = {**b_box.data, "pro": False, "pro_source": "free"}
            retries_before = b_box.health.counts["retries"]
            b_free.next["GET", "events"] = (503, {"ok": False, "error": "sleeping"})
            b_free.wake.set()
            b_free.wake = asyncio.Event()
            await until(lambda: b_box.health.counts["retries"] > retries_before)
            # Wake the post-backoff events poll immediately once the TV comes back online.
            b_free.emit("screen", on=True)
            await until(lambda: b_free.flags.get("pro") is True and b_free.license_token == good_pro_token)
            await hass.config_entries.async_unload(b_entry.entry_id)
        finally:
            await b_free.close()

        # B1: Legacy position-only / idle:true records must NOT clobber TV settings on async_remove_entry,
        # and missing connection data must retain non-empty ownership store.
        legacy_store = owned_store_for(hass, "legacy-entry-1")
        await legacy_store.async_save({"chips": [], "positions": {"chip_docks": "bottom_left"}, "idle": True})
        a.settings["display"]["chip_docks"]["bottom_left"] = "panel"
        a.settings["display"]["hud_idle_timeout"] = 45
        await async_remove_entry(
            hass,
            SimpleNamespace(entry_id="legacy-entry-1", unique_id="legacy-box-1", data=dict(box.entry.data)),
        )
        assert a.settings["display"]["chip_docks"].get("bottom_left") == "panel"
        assert a.settings["display"].get("hud_idle_timeout") == 45

        # S4: async_remove_entry clears an open qc_camera monitor recorded in the ownership store.
        cam_remove_store = owned_store_for(hass, "cam-remove-entry-1")
        await cam_remove_store.async_save({"chips": [], "positions": {}, "idle": None, "open_camera": "camera.front_door"})
        a.cards["qc_camera"] = {"id": "qc_camera", "category": "camera", "state": "showing", "reason": None}
        before_cam_rm = len(a.seen("DELETE", "cards/qc_camera"))
        await async_remove_entry(
            hass,
            SimpleNamespace(entry_id="cam-remove-entry-1", unique_id="cam-remove-box-1", data=dict(box.entry.data)),
        )
        assert len(a.seen("DELETE", "cards/qc_camera")) == before_cam_rm + 1
        assert await cam_remove_store.async_load() is None

        nodata_store = owned_store_for(hass, "nodata-entry-1")
        await nodata_store.async_save({"chips": ["qc_switch_porch"], "positions": {}, "idle": None})
        await async_remove_entry(
            hass,
            SimpleNamespace(entry_id="nodata-entry-1", unique_id="nodata-box-1", data={}),
        )
        assert (await nodata_store.async_load()) == {"chips": ["qc_switch_porch"], "positions": {}, "idle": None}
        await nodata_store.async_remove()

        await herald_pro.async_save_stored_token(hass, None)
        a.flags["pro"] = True
        a.flags["pro_source"] = "license"
        a.license_token = None
        await box.async_refresh()
    finally:
        herald_pro._PUBLIC_KEY_DER = orig_pub_der
    a.chips.pop("qc_my_manual_status", None)
    a.settings["display"]["chip_docks"] = {}
    a.settings["display"]["chip_dock_titles"] = {}
    a.settings["display"]["hud_idle_timeout"] = 0
    observed.clear()
    print("PASS HUD quick controls support Quick Controls parity, real camera-on-tap, alarm/lock safety, restart-safe clear, orphan pruning, and 400 fallback")
    for flag in (None, False):
        if flag is None:
            del a.flags["chip_actions_v1"]
        else:
            a.flags["chip_actions_v1"] = flag
        await box.async_refresh()
        assert state("binary_sensor","screen_on").attributes["chip_actions_v1"] is False
    a.flags["chip_actions_v1"] = True
    card_before_chip = state("event","button").attributes["card"]
    assert card_before_chip == "qc_camera", card_before_chip
    a.emit("chip.button", id="old-load", button="done", time=int(time.time()*1000)-31000)
    a.emit("chip.button", id="load", button="done", occurrence="load-203")
    await until(lambda: any(e.get("id") == "load" for e in observed))
    receipt, = [e for e in observed if e["type"] == "chip.button"]
    assert (receipt["button"],receipt["occurrence"],receipt["entry_id"],receipt["device_id"]) == (
        "done","load-203",box.entry.entry_id,box.device_id)
    assert isinstance(receipt["seq"],int) and state("event","button").attributes["card"] == card_before_chip
    print("PASS only fresh chip actions reach the HA bus with TV identity and leave the card button entity alone")
    from custom_components.herald.diagnostics import async_get_config_entry_diagnostics

    async def report():
        return await async_get_config_entry_diagnostics(hass, box.entry)

    # Older receivers also supply enough to join the observations without another request.
    from custom_components.herald.diagnostics import CARD_REASONS
    assert "dnd" in CARD_REASONS
    a.flags["diagnostics_v1"] = False
    a.emit("card.shown", id="private-feed", ms=17)
    a.emit("card.media", id="private-feed", kind="image", state="shown", ms=32)
    a.emit("card.media", id="private-feed", kind="video", state="playing", ms=1200)
    a.emit("card.ended", id="private-feed", reason="expired")
    a.emit("card.shown", id="private-unrelated", ms=3)
    await until(lambda: box.data["last_card"].get("id") == "private-unrelated")
    await box.async_refresh()
    calls = len(a.calls)
    exported = await report()
    assert calls == len(a.calls)
    a.flags["diagnostics_v1"] = True
    await box.async_refresh()
    assert exported["status"]["last_camera"] == {
        "state": "ended", "reason": "expired", "display_ms": 17, "still_ms": 32,
        "first_frame_ms": 1200, "playback": "playing",
    }
    assert "private-" not in str(exported)
    assert exported["connection"]["last_status_age_s"] <= 1
    assert exported["connection"]["last_contact_age_s"] <= 1
    assert exported["connection"]["last_response_ms"] >= 0
    from custom_components.herald.support import ConnectionHealth
    from custom_components.herald.client import ApiError
    sample = ConnectionHealth()
    for _ in range(23):
        sample.observe("monitors/private-id/select", time.monotonic(), ApiError(error="private-token"))
    sample.observe("status", time.monotonic())
    sample.restarted()
    health = sample.snapshot()
    assert len(health["recent"]) == 20 and "private-" not in str(health)
    assert [row["outcome"] for row in health["recent"][-2:]] == ["recovered", "receiver restarted"]
    with patch("custom_components.herald.support.monotonic", return_value=100):
        sample.screen(True, 12)
        sample.observe("status", 100, ApiError(error="connection refused"))
    with patch("custom_components.herald.support.monotonic", return_value=106):
        health = sample.snapshot()
        assert health["last_screen_on"] and health["last_screen_age_s"] == 6 and health["screen_changed_s"] == 18
        assert health["recent"][-1]["screen_changed_s"] == 12
        # A receiver can restart or miss an off/on cycle between identical states.
        # A newer report without timing must not perpetuate the previous wake time.
        sample.screen(True)
        assert "screen_changed_s" not in sample.snapshot()
        assert sample.snapshot()["recent"][-1]["screen_changed_s"] == 12
        sample.screen(True, 1)
        sample.screen(False)
        assert "screen_changed_s" not in sample.snapshot()
        for age in (-1, True, "45", 315360001):
            sample.screen(True, 2)
            sample.screen(True, age)
            assert "screen_changed_s" not in sample.snapshot()
    print("PASS bounded per-TV history only exports fixed connection categories")
    before = box.health.events_at
    a.next["GET", "events"] = (200, {"ok": True, "stream": a.stream, "gap": False, "reset": False,
                                    "seq": a.events[-1]["seq"], "events": []})
    a.wake.set()
    a.wake = asyncio.Event()
    await until(lambda: ("GET", "events") not in a.next and box.health.events_at > before)
    print("PASS expired legacy camera retains all three timings and idle polls count as fresh")
    a.emit("card.shown", id="private-failing", ms=5)
    a.emit("card.media", id="private-failing", kind="video", state="failed", ms=900, failure="host")
    await until(lambda: (box.camera_events.last or {}).get("failure") == "host")
    camera = (await report())["status"]["last_camera"]
    assert (camera["playback"], camera["failure"], camera["failure_ms"]) == ("failed_before_frame", "host", 900), camera
    a.emit("card.shown", id="private-odd", ms=6)
    a.emit("card.media", id="private-odd", kind="video", state="failed", ms=901, failure="private detail")
    await until(lambda: (box.camera_events.last or {}).get("failure_ms") == 901)
    assert (await report())["status"]["last_camera"]["failure"] == "other"
    assert "private-" not in str(await report()) and "private detail" not in str(await report())
    print("PASS a camera failure reason reaches diagnostics, and an unknown one reads other")

    from custom_components.herald import camera_health

    camera_health.remember_card(box, "cam-repair", "camera.repair_test")
    for _ in range(2):
        a.emit("card.media", id="cam-repair", kind="video", state="failed", failure="host")
    await until(lambda: hass.data["herald"].get("camera_health", {}).get("camera.repair_test") == 2)
    assert ir.async_get(hass).async_get_issue("herald", "camera_stream_camera.repair_test") is None
    a.emit("card.media", id="cam-repair", kind="video", state="failed", failure="host")
    await until(lambda: ir.async_get(hass).async_get_issue("herald", "camera_stream_camera.repair_test") is not None)
    cam_issue = ir.async_get(hass).async_get_issue("herald", "camera_stream_camera.repair_test")
    assert cam_issue.translation_key == "camera_unreachable", cam_issue
    assert cam_issue.is_fixable is False, cam_issue
    assert cam_issue.translation_placeholders == {
        "camera": "camera.repair_test",
        "failure": "host",
        "count": "3",
    }, cam_issue
    assert cam_issue.learn_more_url == camera_health.LEARN_MORE_URL, cam_issue
    a.emit("card.media", id="cam-repair", kind="video", state="playing", fallback="host")
    await until(lambda: box.data["last_card"].get("fallback") == "host")
    assert ir.async_get(hass).async_get_issue("herald", "camera_stream_camera.repair_test") is not None
    a.emit("card.media", id="cam-repair", kind="video", state="playing")
    await until(
        lambda: ir.async_get(hass).async_get_issue("herald", "camera_stream_camera.repair_test") is None
        and "camera.repair_test" not in hass.data["herald"].get("camera_health", {})
    )
    for reason, expected_key in (
        ("login", "camera_login"),
        ("decode", "camera_format"),
        ("relay", "camera_relay"),
        ("tls", "camera_certificate"),
        ("private detail", "camera_failed"),
    ):
        assert camera_health.translation_key_for(reason) == expected_key, (reason, expected_key)
    for i in range(65):
        camera_health.remember_card(box, f"cap-{i}", f"camera.cap_{i}")
    assert len(box.camera_cards) == 64
    assert "cap-0" not in box.camera_cards and "cap-1" in box.camera_cards and "cap-64" in box.camera_cards
    print("PASS three straight failed plays of one camera raise its repair, and a clean play clears it")

    for flag in ("gap", "reset"):
        before = len(a.seen("GET", "status"))
        a.next["GET", "events"] = (
            200,
            {
                "ok": True,
                "stream": a.stream,
                "gap": flag == "gap",
                "reset": flag == "reset",
                "seq": 0,
                "events": [],
            },
        )
        a.emit("screen", on=True)
        await until(lambda: len(a.seen("GET", "status")) > before)
    print("PASS a gap or reset refreshes status")
    before = len(a.seen("GET", "status"))
    a.restart()
    await until(lambda: box.data["stream"] == a.stream)
    assert len(a.seen("GET", "status")) > before
    a.emit("card.button", id="after-restart", button="yes")
    await until(
        lambda: state("event", "button").attributes.get("card") == "after-restart"
    )
    counts = (await report())["connection"]["since_load"]
    assert (await report())["connection"]["last_resync_age_s"] <= 2
    assert counts["gaps"] >= 1 and counts["resets"] >= 1 and counts["receiver_restarts"] == 1
    assert "last_camera" not in (await report())["status"]
    assert any(e["type"] == "receiver.started" for e in observed), "automations hear about a new receiver run"
    print("PASS a new stream id resets the cursor and fires receiver.started")
    for kind, fields in [
        ("card.button", {"button": "x"}),
        ("card.ended", {"reason": "dismissed"}),
    ]:
        a.emit(kind, id="stale-" + kind, time=int(time.time() * 1000) - 31000, **fields)
        await until(lambda: box.data["last_card"].get("id") == "stale-" + kind)
    assert state("event", "button").attributes["card"] == "after-restart"
    assert all(not e.get("id", "").startswith("stale") for e in observed)
    print("PASS stale button events are dropped in every batch")
    from homeassistant.helpers import entity_registry as er

    rk_netflix = {
        "id": "netflix",
        "name": "Netflix",
        "key_code": 191,
        "device": None,
        "device_name": "G20 remote",
        "press": "event",
        "hold": "event",
        "double": "none",
        "keep_normal": False,
    }
    rk_hud = {
        "id": "menu",
        "name": "Menu",
        "key_code": 82,
        "device": None,
        "device_name": "G20 remote",
        "press": "hud",
        "hold": "none",
        "double": "none",
        "keep_normal": False,
    }
    a.flags["remote_keys_v1"] = True
    a.next["GET", "remote_keys"] = (
        200,
        {"ok": True, "revision": 1, "keys": [rk_netflix, rk_hud], "learning": False, "pro_required": True},
    )
    await box.async_refresh()
    await until(lambda: state("event", "netflix") is not None)
    assert state("event", "menu") is None
    rk_state = state("event", "netflix")
    assert rk_state.attributes["device_class"] == "button", rk_state.attributes
    assert rk_state.attributes["event_types"] == [
        "single_press",
        "long_press_start",
        "long_press_end",
    ], rk_state.attributes
    rk_reg = er.async_get(hass).async_get("event.east_netflix")
    assert rk_reg is not None and rk_reg.unique_id == f"{box.entry.entry_id}_remote_key_netflix"
    rk_report = await report()
    assert rk_report["remote_keys"] == {
        "learning": False,
        "pro_required": True,
        "revision": 1,
        "key_count": 2,
    }, rk_report["remote_keys"]
    assert "Netflix" not in str(rk_report) and "G20 remote" not in str(rk_report)
    a.emit("remote.key", key="netflix", name="Netflix", gesture="single_press")
    await until(lambda: state("event", "netflix").attributes.get("event_type") == "single_press")
    a.emit(
        "remote.key",
        key="netflix",
        name="Netflix",
        gesture="long_press_start",
        time=int(time.time() * 1000) - 31000,
    )
    a.emit("screen", on=False)
    await until(lambda: state("binary_sensor", "screen_on").state == "off")
    a.emit("screen", on=True)
    await until(lambda: state("binary_sensor", "screen_on").state == "on")
    assert state("event", "netflix").attributes.get("event_type") == "single_press"
    assert not any(
        e.get("type") == "remote.key" and e.get("gesture") == "long_press_start"
        for e in observed
    )
    a.next["GET", "remote_keys"] = (
        200,
        {
            "ok": True,
            "revision": 2,
            "keys": [{**rk_netflix, "double": "event"}, rk_hud],
            "learning": False,
            "pro_required": True,
        },
    )
    a.emit("remote_keys.changed", revision=2)
    await until(
        lambda: "multi_press" in (state("event", "netflix").attributes.get("event_types") or ())
    )
    a.emit("remote.key", key="netflix", name="Netflix", gesture="multi_press", count=2)
    await until(lambda: state("event", "netflix").attributes.get("event_type") == "multi_press")
    assert state("event", "netflix").attributes.get("multi_press_count") == 2
    a.next["GET", "remote_keys"] = (
        200,
        {"ok": True, "revision": 3, "keys": [rk_hud], "learning": False, "pro_required": False},
    )
    a.emit("remote_keys.changed", revision=3)
    await until(lambda: state("event", "netflix") is None)
    assert er.async_get(hass).async_get("event.east_netflix") is None
    print("PASS remote keys appear as button event entities and follow remote_keys.changed")

    # PLAN-20261215-remote-keys-addon T06: the add-on arrives after setup, goes away and comes back.
    assert state("binary_sensor", "remote_shortcut") is None
    addon_on = {"enabled": True, "bound": True, "mode": "hold_back", "target": "hud", "filtering": True,
                "keys": 2, "active": 2, "provider": "addon"}
    rk_guide = {**rk_netflix, "id": "guide", "name": "Guide", "key_code": 172, "hold": "none"}
    a.flags["remote_shortcut"] = dict(addon_on)
    # The add-on naming itself as the provider starts a new generation: its keys are fetched again.
    a.next["GET", "remote_keys"] = (
        200,
        {"ok": True, "revision": 4, "keys": [rk_netflix, rk_hud], "learning": False, "pro_required": True},
    )
    await box.async_refresh()
    await until(lambda: state("binary_sensor", "remote_shortcut") is not None)
    shortcut_state = state("binary_sensor", "remote_shortcut")
    assert shortcut_state.state == "on" and shortcut_state.attributes["provider"] == "addon", shortcut_state
    await until(lambda: state("event", "netflix") is not None and state("event", "netflix").state != "unavailable")
    assert box.remote_keys["revision"] == 4
    # The provider already exists on an older TV. A receiver update adds pause without a reload.
    from homeassistant.exceptions import HomeAssistantError

    assert state("switch", "pause_remote_shortcuts") is None
    shortcut = {**addon_on, "paused": False, "filter_reason": "idle", "mode": "off",
                "active": 0, "filtering": False}
    a.flags["remote_shortcut"] = shortcut
    await box.async_refresh()
    await until(lambda: state("switch", "pause_remote_shortcuts") is not None)
    pause_id = state("switch", "pause_remote_shortcuts").entity_id
    assert hass.states.get(pause_id).state == "off"
    assert state("binary_sensor", "remote_shortcut").state == "on"
    assert state("binary_sensor", "remote_shortcut").attributes["filter_reason"] == "idle"
    for command, value in (("turn_on", True), ("turn_off", False)):
        await hass.services.async_call("switch", command, {"entity_id": pause_id}, blocking=True)
        assert a.seen("PUT", "remote_keys/pause")[-1] == {"paused": value}
        assert hass.states.get(pause_id).state == ("on" if value else "off")
        health = state("binary_sensor", "remote_shortcut")
        assert health.state == "on" and health.attributes["paused"] is value
        assert health.attributes["active"] == 0 and health.attributes["keys"] == 2
        assert health.attributes["filtering"] is False and box.remote_keys["revision"] == 4
    a.next["PUT", "remote_keys/pause"] = (409, {"ok": False, "error": "shortcut off"})
    try:
        await hass.services.async_call("switch", "turn_on", {"entity_id": pause_id}, blocking=True)
        raise AssertionError("failed pause must surface")
    except HomeAssistantError:
        assert hass.states.get(pause_id).state == "off"
    shortcut.update(paused=True, mode="hold_back", enabled=False, bound=False, filter_reason="paused")
    a.emit("remote_shortcut.changed", paused=True)
    await until(lambda: hass.states.get(pause_id).state == "on")
    assert state("binary_sensor", "remote_shortcut").state == "off"
    assert box.shortcut_off_since is None and not box._shortcut_needs_service(shortcut)
    print("PASS pause switch on upgrade, idle diagnostics, resume, failure and TV-side pause")
    # Gone (add-on uninstalled): the cache is dropped and the entities stay, unavailable.
    fetches = len(a.seen("GET", "remote_keys"))
    a.flags["remote_keys_v1"] = False
    del a.flags["remote_shortcut"]
    await box.async_refresh()
    await until(lambda: state("event", "netflix").state == "unavailable")
    assert box.remote_keys is None
    assert hass.states.get(pause_id).state == "unavailable"
    assert state("binary_sensor", "remote_shortcut").state == "unavailable"
    assert er.async_get(hass).async_get("event.east_netflix") is not None, "automations keep their entity"
    await box.async_refresh()
    assert len(a.seen("GET", "remote_keys")) == fetches, "no key fetches while the TV has no remote keys"
    # Back with other keys: fetched again without a reload, renamed, added and removed to match.
    a.flags["remote_keys_v1"] = True
    a.flags["remote_shortcut"] = dict(addon_on)
    a.next["GET", "remote_keys"] = (
        200,
        {"ok": True, "revision": 5, "keys": [{**rk_netflix, "name": "Films"}, rk_guide], "learning": False,
         "pro_required": True},
    )
    await box.async_refresh()
    await until(lambda: state("event", "guide") is not None)
    await until(lambda: state("event", "netflix").state != "unavailable")
    assert state("event", "netflix").attributes["friendly_name"].endswith("Films"), state("event", "netflix")
    assert state("binary_sensor", "remote_shortcut").state == "on"
    assert [e for e in hass.states.async_entity_ids("binary_sensor") if "remote_shortcut" in e] == [
        "binary_sensor.east_remote_shortcut"
    ], "the sensor is added once"
    a.emit("remote.key", key="guide", name="Guide", gesture="single_press")
    await until(lambda: state("event", "guide").attributes.get("event_type") == "single_press")
    # A provider switch refetches the keys too.
    fetches = len(a.seen("GET", "remote_keys"))
    a.next["GET", "remote_keys"] = (
        200,
        {"ok": True, "revision": 6, "keys": [{**rk_netflix, "name": "Films"}, rk_guide], "learning": False,
         "pro_required": True},
    )
    a.flags["remote_shortcut"] = {**addon_on, "provider": "builtin"}
    await box.async_refresh()
    await until(lambda: len(a.seen("GET", "remote_keys")) > fetches)
    await until(lambda: isinstance(box.remote_keys, dict))
    assert box.remote_keys["revision"] == 6
    assert state("binary_sensor", "remote_shortcut").attributes["provider"] == "builtin"
    a.emit("remote.key", key="netflix", name="Films", gesture="long_press_start")
    await until(lambda: state("event", "netflix").attributes.get("event_type") == "long_press_start")
    print("PASS remote keys and the shortcut sensor follow the add-on arriving, leaving and returning without a reload")

    # Review finding #8: remote keys replies belong to one (provider, generation). An older reply never
    # overwrites a newer one, and key entities stay unavailable until the current provider's keys are in.
    from unittest.mock import patch

    gates = []
    plain_request = box.request

    async def gated_request(method, path, *args, **kwargs):
        if (method, path) == ("GET", "remote_keys"):
            gate = hass.loop.create_future()
            gates.append(gate)
            return await gate
        return await plain_request(method, path, *args, **kwargs)

    def keys_doc(revision, *keys):
        return {"ok": True, "revision": revision, "keys": list(keys), "learning": False, "pro_required": True}

    def unavailable(name):
        return state("event", name) is not None and state("event", name).state == "unavailable"

    with patch.object(box, "request", gated_request):
        # (a) A fetch for the built-in shortcut is still out when the TV switches to the add-on.
        old = hass.async_create_task(box.async_refresh_remote_keys())
        await until(lambda: len(gates) == 1)
        a.flags["remote_shortcut"] = dict(addon_on)
        await box.async_refresh()
        await until(lambda: len(gates) == 2)
        assert unavailable("netflix") and unavailable("guide"), "the add-on's keys are not in yet"
        assert box.remote_keys is None and box.remote_keys_ready is False
        gates[1].set_result(keys_doc(8, {**rk_netflix, "name": "Add-on Netflix"}, rk_guide))
        await until(lambda: not unavailable("netflix"))
        assert box.remote_keys_ready is True and not unavailable("guide")
        assert box.remote_keys["revision"] == 8
        gates[0].set_result(keys_doc(7, {**rk_netflix, "name": "Built-in Netflix"}))  # arrives last, out of date
        await old
        await hass.async_block_till_done()
        assert box.remote_keys["revision"] == 8, "the previous provider's late reply is dropped"
        assert state("event", "netflix").attributes["friendly_name"].endswith("Add-on Netflix")
        assert state("event", "guide") is not None and not unavailable("guide")
        print("PASS a late remote keys reply from the previous provider never overwrites the new provider's keys")
        # (b) Capability lost and back while a fetch is out; the fetch for the return lands first.
        gates.clear()
        old = hass.async_create_task(box.async_refresh_remote_keys())
        await until(lambda: len(gates) == 1)
        a.flags["remote_keys_v1"] = False
        await box.async_refresh()
        assert unavailable("netflix") and box.remote_keys is None
        a.flags["remote_keys_v1"] = True
        await box.async_refresh()
        await until(lambda: len(gates) == 2)
        assert unavailable("netflix"), "back, but this generation's keys are not in yet"
        gates[1].set_result(keys_doc(10, {**rk_netflix, "name": "Returned"}, rk_guide))
        await until(lambda: not unavailable("netflix"))
        gates[0].set_result(keys_doc(9, {**rk_netflix, "name": "Before loss"}))
        await old
        await hass.async_block_till_done()
        assert box.remote_keys["revision"] == 10, "the reply from before the loss is dropped"
        assert state("event", "netflix").attributes["friendly_name"].endswith("Returned")
        assert not unavailable("guide")
        print("PASS a remote keys reply from before the capability went away and came back is dropped")
        # (c) Same provider: two overlapping refreshes, the newer answers first. Entities stay available.
        gates.clear()
        first = hass.async_create_task(box.async_refresh_remote_keys())
        second = hass.async_create_task(box.async_refresh_remote_keys())
        await until(lambda: len(gates) == 2)
        assert not unavailable("netflix"), "a routine refetch keeps the entities available"
        gates[1].set_result(keys_doc(12, {**rk_netflix, "name": "Newer"}, rk_guide))
        await second
        gates[0].set_result(keys_doc(11, {**rk_netflix, "name": "Older"}, rk_guide))
        await first
        await hass.async_block_till_done()
        assert box.remote_keys["revision"] == 12
        assert state("event", "netflix").attributes["friendly_name"].endswith("Newer")
        # In order, both are kept and the later one wins.
        gates.clear()
        first = hass.async_create_task(box.async_refresh_remote_keys())
        second = hass.async_create_task(box.async_refresh_remote_keys())
        await until(lambda: len(gates) == 2)
        gates[0].set_result(keys_doc(13, {**rk_netflix, "name": "Thirteen"}, rk_guide))
        await first
        assert box.remote_keys["revision"] == 13
        gates[1].set_result(keys_doc(14, {**rk_netflix, "name": "Films"}, rk_guide))
        await second
        await hass.async_block_till_done()
        assert box.remote_keys["revision"] == 14 and not unavailable("netflix")
        # (d) Connection probe recovery after a failed refresh reconciles a provider switch before exposing entities.
        gates.clear()
        a.flags["remote_shortcut"] = {**addon_on, "provider": "builtin"}
        await box.async_refresh()
        await until(lambda: len(gates) == 1)
        gates[0].set_result(keys_doc(15, {**rk_netflix, "name": "Built-in Before Drop"}, rk_guide))
        await until(lambda: box.remote_keys_ready is True and not unavailable("netflix"))
        gates.clear()
        a.next["GET", "status"] = (503, {"ok": False, "error": "offline"})
        await box.async_refresh()
        assert box.last_update_success is False and unavailable("netflix")
        a.flags["remote_shortcut"] = dict(addon_on)
        await box.probe_connection()
        await until(lambda: len(gates) == 1)
        assert box.last_update_success is True
        assert box.remote_keys is None and box.remote_keys_ready is False
        assert unavailable("netflix"), "probe recovery must not expose stale builtin keys while addon fetch is pending"
        gates[0].set_result(keys_doc(16, {**rk_netflix, "name": "Add-on Recovered"}, rk_guide))
        await until(lambda: box.remote_keys_ready is True and not unavailable("netflix"))
        assert box.remote_keys["revision"] == 16
        assert state("event", "netflix").attributes["friendly_name"].endswith("Add-on Recovered")
        # (e) A healthy probe (last_update_success True) observing capability loss reconciles immediately too.
        gates.clear()
        assert box.last_update_success is True
        a.flags["remote_keys_v1"] = False
        a.flags.pop("remote_shortcut", None)
        await box.probe_connection()
        assert box.remote_keys is None and box.remote_keys_ready is False and unavailable("netflix")
        a.flags["remote_keys_v1"] = True
        a.flags["remote_shortcut"] = dict(addon_on)
        await box.probe_connection()
        await until(lambda: len(gates) == 1)
        assert unavailable("netflix") and box.remote_keys_ready is False
        gates[0].set_result(keys_doc(17, {**rk_netflix, "name": "Probe Returned"}, rk_guide))
        await until(lambda: box.remote_keys_ready is True and not unavailable("netflix"))
        assert box.remote_keys["revision"] == 17
        assert state("event", "netflix").attributes["friendly_name"].endswith("Probe Returned")
        # (f) Out-of-order intervening removal (started earlier, completes after newer returned status)
        #     invalidates cached rev 17 and advances generation to fetch rev 18.
        gates.clear()
        status_gate = hass.loop.create_future()
        status_started = False

        async def gated_status_and_keys(method, path, *args, **kwargs):
            nonlocal status_started
            if (method, path) == ("GET", "status") and not status_started:
                status_started = True
                return await status_gate
            return await gated_request(method, path, *args, **kwargs)

        with patch.object(box, "request", gated_status_and_keys):
            removed = {k: v for k, v in (box.data or {}).items() if k not in ("remote_shortcut", "remote_keys_v1")}
            removed["remote_keys_v1"] = False
            early_removal = hass.async_create_task(box.async_refresh())
            await until(lambda: status_started)
            await box.probe_connection()
            assert box.remote_keys["revision"] == 17
            status_gate.set_result(removed)
            await early_removal
            await until(lambda: len(gates) == 1)
            assert box.remote_keys is None and box.remote_keys_ready is False and unavailable("netflix")
            gates[0].set_result(keys_doc(18, {**rk_netflix, "name": "Reconciled After Out-of-Order Removal"}, rk_guide))
            await until(lambda: box.remote_keys_ready is True and not unavailable("netflix"))
            assert box.remote_keys["revision"] == 18
        # (g) Out-of-order capability-only drop (provider="addon" kept, remote_keys_v1=False) also
        #     invalidates cached rev 18 and reconciles rev 19.
        gates.clear()
        status_gate = hass.loop.create_future()
        status_started = False
        with patch.object(box, "request", gated_status_and_keys):
            cap_drop = dict(box.data or {})
            cap_drop["remote_keys_v1"] = False
            early_drop = hass.async_create_task(box.async_refresh())
            await until(lambda: status_started)
            await box.probe_connection()
            assert box.remote_keys["revision"] == 18
            status_gate.set_result(cap_drop)
            await early_drop
            await until(lambda: len(gates) == 1)
            assert box.remote_keys is None and box.remote_keys_ready is False and unavailable("netflix")
            gates[0].set_result(keys_doc(19, {**rk_netflix, "name": "Reconciled After Cap Drop"}, rk_guide))
            await until(lambda: box.remote_keys_ready is True and not unavailable("netflix"))
            assert box.remote_keys["revision"] == 19
        print("PASS connection probe reconciles provider switches, out-of-order removals, capability drops and capability loss")
    a.emit("remote.key", key="netflix", name="Films", gesture="single_press")
    await until(lambda: state("event", "netflix").attributes.get("event_type") == "single_press")
    print("PASS overlapping remote keys refreshes keep the newest reply and key entities wait for reconciliation")
    a.next["GET", "events"] = (500, {"ok": False})
    a.emit("screen", on=True)
    await until(lambda: ("GET", "events") not in a.next)
    await until(lambda: box.health.backoff == 5)
    assert (await report())["connection"]["listener_backoff_s"] == 5
    start = time.monotonic()
    # A TV that answers polls with an error is left alone for the whole wait, whatever else it accepts.
    await box.request("GET", "status")
    a.emit("card.button", id="recovered", button="y")
    await until(lambda: state("event", "button").attributes.get("card") == "recovered")
    assert time.monotonic() - start >= 4.8
    health = (await report())["connection"]
    assert health["listener_backoff_s"] == 0 and health["since_load"]["recoveries"] == 1
    assert health["last_recovery_age_s"] <= 2
    print("PASS a TV that answers with an error backs off and recovers")
    await lost_connection(hass)
    await power_cut(hass)
    for i in range(4):
        a.settings["device"]["name"] = str(i)
        a.emit("settings.changed", revision=i + 2)
        await until(lambda: box.snapshots[-1]["settings"]["device"]["name"] == str(i))
    old = [s["id"] for s in box.snapshots]
    a.settings["revision"] += 1
    a.emit("settings.changed", revision=20)
    await until(lambda: any(e.get("revision") == 20 for e in observed))
    assert (
        len(old) == 3
        and [s["id"] for s in box.snapshots] == old
        and await box.store.async_load() == box.snapshots
    )
    print(
        "PASS settings.changed stores a snapshot, keeps three and skips identical ones"
    )
    await hass.services.async_call(
        "notify",
        "send_message",
        {"entity_id": "notify.east_notify", "title": "Header", "message": "Body"},
        blocking=True,
    )
    assert a.seen("POST", "cards")[-1] == {
        "title": "Header",
        "message": "Body",
        "category": "general",
    }
    print("PASS the notify entity shows a general card with its title")

    # PLAN-20261210-tv-control-v1 T07: live tv.app and tv.media events update entities; diagnostics stay sanitized.
    a.emit("tv.app", package="com.example.stream", label="Stream")
    await until(lambda: state("sensor", "current_app").state == "Stream")
    cur_app = state("sensor", "current_app")
    assert cur_app.attributes["package"] == "com.example.stream", cur_app.attributes
    assert cur_app.attributes["label"] == "Stream", cur_app.attributes

    a.emit(
        "tv.media",
        active=True,
        package="com.example.stream",
        label="Stream",
        state="playing",
        title="SENTINEL-TV-TITLE",
        artist="SENTINEL-TV-ARTIST",
        album="Season 1",
        duration_ms=1800000,
        position_ms=120000,
        updated_at_ms=1733820000000,
        playback_speed=1.0,
        artwork_hash="a1b2c3d4e5f60718",
        artwork_url=None,
    )
    await until(
        lambda: hass.states.get("media_player.east") is not None
        and hass.states.get("media_player.east").state == "playing"
        and state("sensor", "now_playing").state == "playing"
    )
    mp = hass.states.get("media_player.east")
    assert mp.attributes["app_id"] == "com.example.stream", mp.attributes
    assert mp.attributes["app_name"] == "Stream", mp.attributes
    assert mp.attributes["media_title"] == "SENTINEL-TV-TITLE", mp.attributes
    assert mp.attributes["media_artist"] == "SENTINEL-TV-ARTIST", mp.attributes
    assert mp.attributes["media_album_name"] == "Season 1", mp.attributes
    assert mp.attributes["media_duration"] == 1800, mp.attributes
    assert mp.attributes["media_position"] == 120, mp.attributes
    assert hass.data["entity_components"]["media_player"].get_entity("media_player.east").media_image_hash == "a1b2c3d4e5f60718"
    np_sensor = state("sensor", "now_playing")
    assert np_sensor.attributes["title"] == "SENTINEL-TV-TITLE", np_sensor.attributes
    assert np_sensor.attributes["artwork_hash"] == "a1b2c3d4e5f60718", np_sensor.attributes

    diag_tv = await report()
    assert diag_tv["status"]["tv_state_v1"] is True
    assert diag_tv["status"]["tv_control_v1"] is True
    assert set(diag_tv["status"]["tv"].keys()) == {
        "usage_stats_supported",
        "usage_stats_allowed",
        "notification_listener_supported",
        "notification_listener_connected",
        "app_launch_supported",
        "volume_fixed",
        "app_reported",
        "media_reported",
        "navigation_supported",
    }, diag_tv["status"]["tv"]
    diag_blob = str(diag_tv)
    assert "SENTINEL-TV-TITLE" not in diag_blob
    assert "SENTINEL-TV-ARTIST" not in diag_blob
    assert "com.example.stream" not in diag_blob

    assert diag_tv["status"]["tv"]["app_reported"] and diag_tv["status"]["tv"]["media_reported"]
    snapshot = box.data
    for permission in ("notification_listener_connected", "notification_listener_allowed", "notification_listener_supported"):
        denied = {**snapshot["tv"], "usage_stats_allowed": False, permission: False}
        box.async_set_updated_data({**snapshot, "tv": denied})
        await hass.async_block_till_done()
        for sensor in ("current_app", "now_playing"):
            ent = state("sensor", sensor)
            assert ent.state == "unknown" and ent.attributes.get("package") is None
        silent = hass.states.get("media_player.east")
        assert silent.state == "on" and not silent.attributes.get("media_title") and not silent.attributes.get("app_id")
        denied_diag = (await report())["status"]["tv"]
        assert denied_diag["app_reported"] is False and denied_diag["media_reported"] is False
    box.async_set_updated_data(snapshot)
    a.emit("tv.media", active=False, state="idle")
    await until(
        lambda: hass.states.get("media_player.east").state == "idle"
        and state("sensor", "now_playing").state == "idle"
    )
    assert hass.states.get("media_player.east").attributes.get("media_title") is None
    print("PASS tv.app and tv.media live events update sensors and media_player while diagnostics redact TV media")

    from custom_components.herald.button_receipts import ButtonReceipts
    store = ButtonReceipts()
    token = lambda n: "h_" + f"{n:032x}"
    with patch("custom_components.herald.button_receipts.monotonic", return_value=100):
        for i in range(1, 66):
            assert store.observe({"seq": i, "id": str(i)}, token(i))
        assert not store.take(token(1)) and store.take(token(2)) == 15
        assert not store.observe({"seq": 2, "id": "2"}, token(2))
        assert store.observe({"seq": 66, "id": "65"}, token(66))
        assert not store.take(token(65))
    with patch("custom_components.herald.button_receipts.monotonic", return_value=115):
        assert not store.take(token(66))

    async def confirm(device_id, n):
        await hass.services.async_call("herald", "confirm_button",
            {"device_id": device_id, "receipt": token(n)}, blocking=True)

    dest = next(key for key in hass.data["herald"]["boxes"] if key != box.device_id)
    async def push(seq, value):
        await box.process_event({"type": "card.button", "id": "test", "button": "test",
            "seq": seq, "time": int(time.time() * 1000), "receipt": value, "button_receipt": "spoofed"})
        await hass.async_block_till_done()
        assert "receipt" not in observed[-1] and "receipt" not in str(box.data["last_card"])

    await push(700, token(700))
    assert observed[-1]["button_receipt"] == token(700)
    assert token(700) not in str(await report())
    await confirm(dest, 700)
    await confirm("unloaded", 700)
    assert not b.seen("POST", "buttons/confirm") and not a.seen("POST", "buttons/confirm")
    await confirm(box.device_id, 700)
    await confirm(box.device_id, 700)
    assert a.seen("POST", "buttons/confirm") == [{"receipt": token(700)}]
    await push(701, "bad")
    assert "button_receipt" not in observed[-1]
    await push(702, token(702))
    with patch.object(box, "request", side_effect=ApiError(error="connection dropped", lost=True)) as lost:
        await confirm(box.device_id, 702)
        await confirm(box.device_id, 702)
        assert lost.await_count == 1 and lost.await_args.args[:2] == ("POST", "buttons/confirm")
    print("PASS single-use, bounded, source-specific HA button receipts without stale metadata or write retries")

    # T04: Honest video_transports gating (Option 4) + outbound stream_push_v1 relay (Option 3).
    from types import SimpleNamespace
    from homeassistant.components.camera import Camera, CameraCapabilities, StreamType
    from custom_components.herald import push_stream as ps, webrtc as rtc

    sample_jpeg = b"\xff\xd8\xff\xe0\x00\x10JFIF\x00\x01\xff\xd9"

    class _FakeWebRtcOnlyCam(Camera):
        def __init__(self):
            super().__init__()
            self.entity_id = "camera.ring_doorbell_test"
            self._attr_name = "Ring Doorbell"

        @property
        def camera_capabilities(self):
            return CameraCapabilities({StreamType.WEB_RTC})

        def async_get_webrtc_client_configuration(self):
            return SimpleNamespace(to_frontend_dict=lambda: {"configuration": {"iceServers": []}})

    fake_cam = _FakeWebRtcOnlyCam()
    hass.states.async_set(fake_cam.entity_id, "idle", {"friendly_name": "Ring Doorbell"})
    saved_transports = a.flags.get("video_transports")
    saved_b_transports = b.flags.get("video_transports")
    try:
        # (1) TV omitting "webrtc" in video_transports auto-cascades WebRTC-only camera to push (never sends webrtc)
        #     and rejects explicit transport=webrtc.
        a.flags["video_transports"] = ["direct", "push", "mjpeg", "snapshot", "fallback"]
        await box.async_refresh()
        with patch("custom_components.herald.webrtc.get_camera_from_entity_id", return_value=fake_cam), \
             patch("homeassistant.components.camera.async_get_stream_source", new=AsyncMock(return_value=None)):
            res_auto = await hass.services.async_call(
                "herald",
                "show_card",
                {
                    "device_id": box.device_id,
                    "id": "push_auto_1",
                    "title": "Front Door",
                    "video": {"camera": fake_cam.entity_id, "transport": "auto"},
                },
                blocking=True,
                return_response=True,
            )
            assert res_auto[box.device_id]["ok"] is True, res_auto
            sent_auto = a.seen("POST", "cards")[-1]["video"]
            assert "push" in sent_auto and "token" in sent_auto["push"] and "webrtc" not in sent_auto, sent_auto

            res_bad_rtc = await hass.services.async_call(
                "herald",
                "show_card",
                {
                    "device_id": box.device_id,
                    "id": "push_bad_rtc",
                    "title": "Front Door",
                    "video": {"camera": fake_cam.entity_id, "transport": "webrtc"},
                },
                blocking=True,
                return_response=True,
            )
            assert res_bad_rtc[box.device_id]["ok"] is False, res_bad_rtc
            assert "WebRTC" in res_bad_rtc[box.device_id]["error"], res_bad_rtc

        # (2) Timed card with webrtc + push + fallback attaches fallback.push and pumps JPEG frames on stream.opened,
        #     then stops cleanly on stream.closed and forgets token on stream.retired.
        a.flags["video_transports"] = ["direct", "webrtc", "whep", "push", "mjpeg", "snapshot", "fallback"]
        await box.async_refresh()
        with patch("custom_components.herald.webrtc.get_camera_from_entity_id", return_value=fake_cam), \
             patch("homeassistant.components.camera.async_get_stream_source", new=AsyncMock(return_value=None)), \
             patch("homeassistant.components.camera.async_get_image", new=AsyncMock(return_value=SimpleNamespace(content=sample_jpeg))):
            res_fb = await hass.services.async_call(
                "herald",
                "show_card",
                {
                    "device_id": box.device_id,
                    "id": "rtc_fb_push",
                    "title": "Front Door",
                    "style": {"duration": 20},
                    "video": {"camera": fake_cam.entity_id, "transport": "auto"},
                },
                blocking=True,
                return_response=True,
            )
            assert res_fb[box.device_id]["ok"] is True, res_fb
            sent_fb = a.seen("POST", "cards")[-1]["video"]
            assert "webrtc" in sent_fb and "token" in sent_fb["webrtc"], sent_fb
            fb_tok = sent_fb["fallback"]["push"]["token"]
            assert isinstance(fb_tok, str) and len(fb_tok) >= 22, sent_fb

            a.stream_live[fb_tok] = 1
            a.stream_frames.clear()
            a.emit("stream.opened", id="rtc_fb_push", token=fb_tok, attempt=1)
            await until(lambda: any(tok == fb_tok and att == 1 and data == sample_jpeg for tok, att, data in a.stream_frames))

            a.emit("stream.closed", id="rtc_fb_push", token=fb_tok, attempt=1)
            await until(lambda: box.push_streams.get(fb_tok, {}).get("task") is None)
            a.emit("stream.retired", tokens=[fb_tok])
            await until(lambda: fb_tok not in box.push_streams)

        # (2b) ffmpeg stream-to-JPEG pump path posts extracted JPEG frames and terminates subprocess cleanly.
        class _FakeStdout:
            def __init__(self, payload):
                self._chunks = [payload, b""]

            async def read(self, _n):
                if self._chunks:
                    return self._chunks.pop(0)
                return b""

        class _FakeProc:
            def __init__(self, payload):
                self.stdout = _FakeStdout(payload)
                self.returncode = None
                self.terminated = False

            def terminate(self):
                self.terminated = True
                self.returncode = 0

            def kill(self):
                self.terminated = True
                self.returncode = -9

            async def wait(self):
                self.returncode = 0
                return 0

        fake_proc = _FakeProc(sample_jpeg + sample_jpeg)
        ff_tok = ps.bind(box, {"push": {"camera": fake_cam.entity_id}})["push"]["token"]
        a.stream_live[ff_tok] = 2
        a.stream_frames.clear()
        with patch("homeassistant.components.camera.async_get_stream_source", new=AsyncMock(return_value="rtsp://10.0.0.9/live")), \
             patch("custom_components.herald.push_stream.shutil.which", return_value="/usr/bin/ffmpeg"), \
             patch("asyncio.create_subprocess_exec", new=AsyncMock(return_value=fake_proc)):
            a.emit("stream.opened", id="ff_test", token=ff_tok, attempt=2)
            await until(lambda: any(tok == ff_tok and att == 2 and data == sample_jpeg for tok, att, data in a.stream_frames))
            await until(lambda: box.push_streams.get(ff_tok, {}).get("task") is None)
            assert fake_proc.terminated or fake_proc.returncode == 0
        a.emit("stream.retired", tokens=[ff_tok])
        await until(lambda: ff_tok not in box.push_streams)

        # (3) Explicit transport=push works on both show_card and show_monitor.
        with patch("custom_components.herald.webrtc.get_camera_from_entity_id", return_value=fake_cam):
            res_card_push = await hass.services.async_call(
                "herald",
                "show_card",
                {
                    "device_id": box.device_id,
                    "id": "explicit_push_card",
                    "title": "Push Card",
                    "video": {"camera": fake_cam.entity_id, "transport": "push"},
                },
                blocking=True,
                return_response=True,
            )
            assert res_card_push[box.device_id]["ok"] is True, res_card_push
            assert "push" in a.seen("POST", "cards")[-1]["video"]

            res_mon_push = await hass.services.async_call(
                "herald",
                "show_monitor",
                {
                    "device_id": box.device_id,
                    "id": "explicit_push_mon",
                    "streams": [{"camera": fake_cam.entity_id, "transport": "push"}],
                },
                blocking=True,
                return_response=True,
            )
            assert res_mon_push[box.device_id]["ok"] is True, res_mon_push
            mon_streams = a.seen("POST", "monitors")[-1]["streams"]
            assert len(mon_streams) == 1 and "push" in mon_streams[0] and "token" in mon_streams[0]["push"], mon_streams
        print("PASS honest video_transports gating, fallback.push, ffmpeg/snapshot push pumps, and explicit transport=push")

        # (4) push_stream stats transitions: ffmpeg, snapshot fallback, duplicate/cancelled/replaced runs,
        #     expected 'stop' (404/409) vs transport 'error' (500), stale-run guard, and zero PII leakage.
        from custom_components.herald.diagnostics import push_stream_summary

        box.push_stream_stats = ps.stats()
        ps.close_all(box)
        await asyncio.sleep(0.05)
        assert push_stream_summary(box.push_stream_stats, box.push_streams) is None

        # (4a) ffmpeg run -> opens=1, ffmpeg_runs=1, snapshot_fallbacks=0, frames_sent>=1, closes=1, last_mode=ffmpeg
        st_tok = ps.bind(box, {"push": {"camera": fake_cam.entity_id}})["push"]["token"]
        a.stream_live[st_tok] = 1
        a.stream_frames.clear()
        proc_ok = _FakeProc(sample_jpeg)
        with patch("homeassistant.components.camera.async_get_stream_source", new=AsyncMock(return_value="rtsp://user:secret@10.0.0.9/live")), \
             patch("custom_components.herald.push_stream.shutil.which", return_value="/usr/bin/ffmpeg"), \
             patch("asyncio.create_subprocess_exec", new=AsyncMock(return_value=proc_ok)):
            ps.start_opened(box, {"token": st_tok, "attempt": 1})
            # Duplicate/stale attempt must NOT increment opens or closes.
            ps.start_opened(box, {"token": st_tok, "attempt": 1})
            ps.start_opened(box, {"token": st_tok, "attempt": 0})
            ps.start_opened(box, {"token": "unknown_token_not_bound", "attempt": 1})
            await until(lambda: box.push_stream_stats["frames_sent"] >= 1 and box.push_streams[st_tok]["task"] is None)
        st = box.push_stream_stats
        assert st["opens"] == 1 and st["closes"] == 1 and st["ffmpeg_runs"] == 1 and st["snapshot_fallbacks"] == 0, st
        assert st["frames_sent"] == 1 and st["frame_errors"] == 0, st
        assert st["last_mode"] == "ffmpeg" and st["last_error"] is None, st
        assert type(st["last_first_frame_ms"]) is int and st["last_first_frame_ms"] >= 0, st

        # (4b) ffmpeg missing -> snapshot fallback increments snapshot_fallbacks (NOT ffmpeg_runs) and tracks last_first_frame_ms from pump start
        a.stream_live[st_tok] = 2
        with patch("homeassistant.components.camera.async_get_stream_source", new=AsyncMock(return_value="rtsp://user:secret@10.0.0.9/live")), \
             patch("custom_components.herald.push_stream.shutil.which", return_value=None), \
             patch("homeassistant.components.camera.async_get_image", new=AsyncMock(return_value=SimpleNamespace(content=sample_jpeg))):
            ps.start_opened(box, {"token": st_tok, "attempt": 2})
            await until(lambda: box.push_stream_stats["frames_sent"] >= 2)
            ps.handle_closed(box, {"token": st_tok, "attempt": 2})
            await until(lambda: box.push_streams[st_tok]["task"] is None)
        assert st["opens"] == 2 and st["closes"] == 2 and st["ffmpeg_runs"] == 1 and st["snapshot_fallbacks"] == 1, st
        assert st["last_mode"] == "snapshot" and st["last_error"] is None and st["frame_errors"] == 0, st
        assert type(st["last_first_frame_ms"]) is int and st["last_first_frame_ms"] >= 0, st

        # (4c) Expected 'stop' (HTTP 404) does NOT increment frame_errors and records last_error='stopped'
        a.stream_live.pop(st_tok, None)  # causes 404 unknown token -> _post_frame returns 'stop'
        with patch("homeassistant.components.camera.async_get_stream_source", new=AsyncMock(return_value=None)), \
             patch("homeassistant.components.camera.async_get_image", new=AsyncMock(return_value=SimpleNamespace(content=sample_jpeg))):
            ps.start_opened(box, {"token": st_tok, "attempt": 3})
            await until(lambda: box.push_streams[st_tok]["task"] is None)
        assert st["opens"] == 3 and st["closes"] == 3 and st["frame_errors"] == 0 and st["last_error"] == "stopped", st

        # (4d) Transport error (HTTP 500) increments frame_errors and records last_error='frame_post_failed'
        a.stream_live[st_tok] = 4
        a.broken["POST", f"streams/{st_tok}/frame"] = (500, {"ok": False, "error": "request failed"})
        try:
            with patch("homeassistant.components.camera.async_get_stream_source", new=AsyncMock(return_value=None)), \
                 patch("homeassistant.components.camera.async_get_image", new=AsyncMock(return_value=SimpleNamespace(content=sample_jpeg))), \
                 patch.object(ps, "SNAPSHOT_INTERVAL", 0.01):
                ps.start_opened(box, {"token": st_tok, "attempt": 4})
                await until(lambda: box.push_streams[st_tok]["task"] is None)
        finally:
            a.broken.pop(("POST", f"streams/{st_tok}/frame"), None)
        assert st["opens"] == 4 and st["closes"] == 4 and st["frame_errors"] >= 3 and st["last_error"] == "frame_post_failed", st

        # (4e) Replaced/cancelled older run increments closes once per admitted run and NEVER overwrites newer run's last_*
        slow_started = asyncio.Event()
        release_slow = asyncio.Event()

        async def slow_src(hass_arg, ent):
            slow_started.set()
            await release_slow.wait()
            raise RuntimeError("late old run failure")

        a.stream_live[st_tok] = 6
        with patch("homeassistant.components.camera.async_get_stream_source", side_effect=slow_src):
            ps.start_opened(box, {"token": st_tok, "attempt": 5})
            await asyncio.wait_for(slow_started.wait(), timeout=30)
        # Replace attempt 5 with attempt 6 running ffmpeg cleanly:
        proc_rep = _FakeProc(sample_jpeg)
        with patch("homeassistant.components.camera.async_get_stream_source", new=AsyncMock(return_value="rtsp://10.0.0.9/live")), \
             patch("custom_components.herald.push_stream.shutil.which", return_value="/usr/bin/ffmpeg"), \
             patch("asyncio.create_subprocess_exec", new=AsyncMock(return_value=proc_rep)):
            ps.start_opened(box, {"token": st_tok, "attempt": 6})
            release_slow.set()
            await until(lambda: box.push_streams[st_tok]["task"] is None)
            await asyncio.sleep(0.05)
        assert st["opens"] == 6 and st["closes"] == 6, st
        assert st["last_mode"] == "ffmpeg" and st["last_error"] is None, st

        ps_summary = push_stream_summary(box.push_stream_stats, box.push_streams)
        assert ps_summary is not None and ps_summary["opens"] == 6 and ps_summary["closes"] == 6, ps_summary
        assert fake_cam.entity_id not in str(ps_summary) and st_tok not in str(ps_summary) and "10.0.0.9" not in str(ps_summary)
        ps.handle_retired(box, {"tokens": [st_tok]})
        print("PASS push_stream stats counters, replacement/stale-run guard, stop vs error, and privacy")

        # (5) Bounded fair waiting in push_stream: never displace healthy siblings on 3rd open,
        #     FIFO promotion, close/retire/stale attempts, wait expiry, MAX_WAITERS cap, reconcile, and reset.
        box.push_stream_stats = ps.stats()
        ps.close_all(box)
        await asyncio.sleep(0)
        pump_gate = asyncio.Event()

        async def _waiting_pump(box_arg, token, entry, attempt, run):
            try:
                await pump_gate.wait()
            finally:
                ps._mark_closed(box_arg, run)

        with patch.object(ps, "_pump_stream", side_effect=_waiting_pump):
            try:
                toks = [ps.bind(box, {"push": {"camera": fake_cam.entity_id}}, owner=f"p{i}")["push"]["token"] for i in range(6)]
                # Two live pumps then 3rd and 4th wait in FIFO order without displacing t0/t1.
                ps.start_opened(box, {"token": toks[0], "attempt": 1})
                ps.start_opened(box, {"token": toks[1], "attempt": 1})
                ps.start_opened(box, {"token": toks[2], "attempt": 1})
                ps.start_opened(box, {"token": toks[3], "attempt": 1})
                await asyncio.sleep(0)
                assert {t for t, _ in ps._active_entries(box.push_streams)} == {toks[0], toks[1]}
                assert list(box.push_stream_waiters) == [toks[2], toks[3]]
                assert push_stream_summary(box.push_stream_stats, box.push_streams)["active_pumps"] == 2
                assert box.push_stream_stats["opens"] == 2 and box.push_stream_stats["closes"] == 0

                # Stale close/open ignored; newer attempt on active token keeps its slot; close on waiter cancels cleanly.
                ps.handle_closed(box, {"token": toks[3], "attempt": 0})
                assert toks[3] in box.push_stream_waiters
                ps.start_opened(box, {"token": toks[2], "attempt": 1})
                ps.start_opened(box, {"token": toks[1], "attempt": 2})
                await asyncio.sleep(0)
                assert {t for t, _ in ps._active_entries(box.push_streams)} == {toks[0], toks[1]}
                assert box.push_streams[toks[1]]["attempt"] == 2
                ps.handle_closed(box, {"token": toks[3], "attempt": 1})
                assert toks[3] not in box.push_stream_waiters and box.push_streams[toks[3]]["attempt"] is None

                # Closing t0 promotes t2 (FIFO); retiring active t1 promotes waiting t4.
                ps.start_opened(box, {"token": toks[4], "attempt": 1})
                ps.handle_closed(box, {"token": toks[0], "attempt": 1})
                await asyncio.sleep(0)
                assert {t for t, _ in ps._active_entries(box.push_streams)} == {toks[1], toks[2]}
                ps.handle_retired(box, {"tokens": [toks[1]]})
                await asyncio.sleep(0)
                assert {t for t, _ in ps._active_entries(box.push_streams)} == {toks[2], toks[4]}
                assert toks[1] not in box.push_streams

                # Bounded wait expiry: expired waiter is dropped rather than promoted; newer attempt retries cleanly.
                with patch.object(ps, "WAIT_TIMEOUT", 0.03):
                    ps.start_opened(box, {"token": toks[5], "attempt": 1})
                    assert toks[5] in box.push_stream_waiters
                    await asyncio.sleep(0.05)
                    ps.handle_closed(box, {"token": toks[2], "attempt": 1})
                    await asyncio.sleep(0)
                    assert {t for t, _ in ps._active_entries(box.push_streams)} == {toks[4]}
                    assert not box.push_stream_waiters and box.push_streams[toks[5]]["attempt"] is None
                    ps.start_opened(box, {"token": toks[5], "attempt": 2})
                    await asyncio.sleep(0)
                    assert {t for t, _ in ps._active_entries(box.push_streams)} == {toks[4], toks[5]}

                # MAX_WAITERS cap bounds queue size without displacing earlier waiters.
                with patch.object(ps, "MAX_WAITERS", 1):
                    ps.start_opened(box, {"token": toks[0], "attempt": 2})
                    ps.start_opened(box, {"token": toks[2], "attempt": 2})
                    assert list(box.push_stream_waiters) == [toks[0]]
                    assert box.push_streams[toks[2]]["attempt"] is None

                # Two-pass reconcile stops dead active + dead waiter before promoting surviving waiter & live opens.
                a.stream_live.clear()
                a.stream_live.update({toks[4]: None, toks[5]: 2, toks[0]: None, toks[3]: 2})
                await ps.reconcile(box)
                await asyncio.sleep(0)
                assert {t for t, _ in ps._active_entries(box.push_streams)} == {toks[5], toks[3]}
                assert not box.push_stream_waiters

                # Receiver restart clears waiters, stops active pumps, and resets seen counters.
                ps.start_opened(box, {"token": toks[0], "attempt": 3})
                assert toks[0] in box.push_stream_waiters
                ps.receiver_restarted(box)
                await asyncio.sleep(0)
                assert not box.push_stream_waiters and not ps._active_entries(box.push_streams)
                assert all(e["seen"] == 0 for e in box.push_streams.values())
                assert box.push_stream_stats["opens"] == box.push_stream_stats["closes"]
            finally:
                pump_gate.set()
                a.stream_live.clear()
                ps.close_all(box)
                await asyncio.sleep(0)
        print("PASS push_stream bounded FIFO waiting, sibling preservation, expiry, reconcile and reset")
    finally:
        if saved_transports is None:
            a.flags.pop("video_transports", None)
        else:
            a.flags["video_transports"] = saved_transports
        if saved_b_transports is None:
            b.flags.pop("video_transports", None)
        else:
            b.flags["video_transports"] = saved_b_transports
        await box.async_refresh()
        ps.close_all(box)

    # sensor.<tv>_last_card lifecycle vs media state normalization across events, polls, and restarts
    # (PLAN-20261228-card-toggle-last-card T02).
    saved_last_card = a.flags.get("last_card")
    saved_stream = a.stream
    try:
        a.flags["last_card"] = {"id": "energy", "category": "general", "state": "showing"}
        a.emit("card.shown", id="energy", category="general", ms=18)
        await until(lambda: box.data.get("last_card", {}).get("id") == "energy"
                    and box.data["last_card"].get("type") == "card.shown")
        card_state = state("sensor", "last_card")
        assert card_state.state == "energy", card_state
        assert card_state.attributes["state"] == "showing" and card_state.attributes["visible"] is True, card_state.attributes
        assert card_state.attributes["category"] == "general" and card_state.attributes["ms"] == 18

        a.emit("card.media", id="energy", kind="image", state="shown", ms=350)
        await until(lambda: box.data["last_card"].get("type") == "card.media"
                    and box.data["last_card"].get("media_state") == "shown")
        card_state = state("sensor", "last_card")
        assert card_state.attributes["state"] == "showing" and card_state.attributes["visible"] is True, card_state.attributes
        assert card_state.attributes["category"] == "general"
        assert card_state.attributes["media_kind"] == "image" and card_state.attributes["media_state"] == "shown"
        assert card_state.attributes["ms"] == 350 and "kind" not in card_state.attributes

        a.emit("card.media", id="energy", kind="video", state="failed", ms=900, failure="host")
        await until(lambda: box.data["last_card"].get("media_state") == "failed")
        card_state = state("sensor", "last_card")
        assert card_state.attributes["state"] == "showing" and card_state.attributes["visible"] is True
        assert card_state.attributes["media_kind"] == "video" and card_state.attributes["failure"] == "host"

        a.emit("card.media", id="energy", kind="video", state="playing", ms=1100)
        await until(lambda: box.data["last_card"].get("media_state") == "playing")
        card_state = state("sensor", "last_card")
        assert card_state.attributes["state"] == "showing" and card_state.attributes["visible"] is True
        assert "failure" not in card_state.attributes

        # 30-second status poll for the same card & lifecycle state keeps media metadata instead of flip-flopping.
        await box.async_refresh()
        card_state = state("sensor", "last_card")
        assert card_state.attributes["state"] == "showing" and card_state.attributes["visible"] is True
        assert card_state.attributes["type"] == "card.media"
        assert card_state.attributes["media_kind"] == "video" and card_state.attributes["media_state"] == "playing"

        a.flags["last_card"] = {"id": "energy", "category": "general", "state": "ended"}
        a.emit("card.ended", id="energy", reason="expired")
        await until(lambda: box.data["last_card"].get("state") == "ended")
        card_state = state("sensor", "last_card")
        assert card_state.attributes["state"] == "ended" and card_state.attributes["visible"] is False
        assert card_state.attributes["reason"] == "expired" and card_state.attributes["category"] == "general"
        assert card_state.attributes["media_kind"] == "video" and card_state.attributes["media_state"] == "playing"

        await box.async_refresh()
        card_state = state("sensor", "last_card")
        assert card_state.attributes["state"] == "ended" and card_state.attributes["visible"] is False
        assert card_state.attributes["reason"] == "expired" and card_state.attributes["type"] == "card.ended"

        # Stale in-flight /v1/status snapshot with an older event_seq must not revert ended back to showing.
        stale_status = {
            **box.data,
            "ok": True,
            "stream": a.stream,
            "event_seq": len(a.events) - 1,
            "last_card": {"id": "energy", "category": "general", "state": "showing"},
        }
        a.next["GET", "status"] = (200, stale_status)
        await box.async_refresh()
        card_state = state("sensor", "last_card")
        assert card_state.attributes["state"] == "ended" and card_state.attributes["visible"] is False

        # Receiver restart (new stream) with the same card ID drops stale media_state from the previous run.
        a.stream = "restarted-stream-last-card"
        a.flags["last_card"] = {"id": "energy", "category": "general", "state": "showing"}
        await box.async_refresh()
        card_state = state("sensor", "last_card")
        assert card_state.attributes["state"] == "showing" and card_state.attributes["visible"] is True
        assert "media_state" not in card_state.attributes and "reason" not in card_state.attributes

        # Guest mode / empty status clears sensor.<tv>_last_card cleanly.
        for cleared in (None, {}):
            a.flags["last_card"] = cleared
            await box.async_refresh()
            card_state = state("sensor", "last_card")
            assert card_state.state == "unknown", (cleared, card_state)
            assert "state" not in card_state.attributes and "visible" not in card_state.attributes

        # card.skipped and card.updated keep lifecycle accurate and clear stale media/reason keys.
        a.stream = saved_stream
        a.flags["last_card"] = {}
        await box.async_refresh()
        a.emit("card.shown", id="energy", category="general", ms=9)
        a.emit("card.media", id="energy", kind="image", state="shown", ms=200)
        a.emit("card.updated", id="energy")
        await until(lambda: box.data["last_card"].get("type") == "card.updated")
        card_state = state("sensor", "last_card")
        assert card_state.attributes["state"] == "showing" and card_state.attributes["visible"] is True
        assert card_state.attributes["category"] == "general"
        assert "media_state" not in card_state.attributes and "reason" not in card_state.attributes

        a.emit("card.skipped", id="quiet_card", reason="dnd")
        await until(lambda: box.data["last_card"].get("id") == "quiet_card")
        card_state = state("sensor", "last_card")
        assert card_state.state == "quiet_card"
        assert card_state.attributes["state"] == "skipped" and card_state.attributes["visible"] is False
        assert card_state.attributes["reason"] == "dnd"
        print("PASS sensor.last_card keeps lifecycle, visible, and media_state consistent across events, polls, and restarts")
    finally:
        a.next.pop(("GET", "status"), None)
        a.stream = saved_stream
        a.flags["last_card"] = {} if saved_last_card is None else saved_last_card
        await box.async_refresh()


async def restart_permission(hass, tv):
    """The not_receiving repair stops as soon as ADB or its restart permission is turned off."""
    from unittest.mock import AsyncMock, patch

    from custom_components.herald import adb_updater, repairs

    box = next(box for box in hass.data["herald"]["boxes"].values() if box.entry.data["port"] == tv.port)
    entry, saved = box.entry, dict(box.entry.options)
    allowed = {**saved, "adb_update_enabled": True, "adb_restart_enabled": True, "adb_key_path": "/tmp/old-adbkey"}
    flow = repairs.NotReceivingRepair({"entry_id": entry.entry_id})
    flow.hass = hass

    def change(**options):
        hass.config_entries.async_update_entry(entry, options={**entry.options, **options})

    async def submit(**mocks):
        change(**allowed)
        tv.broken["GET", "status"] = (500, {"ok": False, "error": "request failed"})
        with patch.multiple(adb_updater, **mocks), patch.object(repairs, "RESTART_SETTLE_S", 0):
            result = await flow.async_step_init({})
        return result

    async def probe_then(**options):
        change(**options)
        return "refused"

    stopped = {"base": "not_running"}
    try:
        # While the TV's port is checked.
        key = AsyncMock(return_value=("/tmp/old-adbkey", None))
        restart = AsyncMock(return_value="ok")
        res = await submit(probe_tcp=lambda *_: probe_then(adb_restart_enabled=False),
                           ensure_adb_key=key, restart_receiver_over_adb=restart)
        assert res["errors"] == stopped and not key.await_count and not restart.await_count, res

        # While the key is read. The key chosen during the check is the one used.
        keys = []

        async def key_then_off(_hass, path=None, **_kwargs):
            keys.append(path)
            change(adb_update_enabled=False)
            return path, None

        res = await submit(probe_tcp=lambda *_: probe_then(adb_key_path="/tmp/new-adbkey"),
                           ensure_adb_key=key_then_off, restart_receiver_over_adb=restart)
        assert res["errors"] == stopped and keys == ["/tmp/new-adbkey"] and not restart.await_count, (res, keys)

        # With the real restart: while ADB connects, and between its commands.
        steps = [*adb_updater.KEEP_RUNNING_COMMANDS, adb_updater.RESTART_COMMAND]
        for turned_off in (
            {"adb_restart_enabled": False}, {"adb_update_enabled": False}, {"adb_key_path": "/tmp/new-adbkey"},
        ):
            for allowed_commands in range(4):
                ran, closed = [], []

                class Device:
                    async def shell(self, command, **_kwargs):
                        ran.append(command)
                        if len(ran) == allowed_commands:
                            change(**turned_off)
                        if command == adb_updater.RESTART_COMMAND:
                            del tv.broken["GET", "status"]
                        return "Broadcast completed: result=-1"

                    async def close(self):
                        closed.append(True)

                async def connect(*_args, **_kwargs):
                    if not allowed_commands:
                        change(**turned_off)
                    return Device()

                noted = AsyncMock()
                with patch.object(box, "async_note_adb", noted):
                    res = await submit(probe_tcp=AsyncMock(return_value="refused"),
                                       ensure_adb_key=AsyncMock(return_value=("/tmp/old-adbkey", None)),
                                       _connect_adb=connect)
                case = (turned_off, allowed_commands, ran, res)
                assert ran == steps[:allowed_commands] and closed == [True], case
                # Only a restart that was really asked for is noted, and followed by another look at the TV.
                asked = allowed_commands == 3
                assert noted.await_count == asked and res["type"] == ("create_entry" if asked else "form"), case
        print("PASS turning ADB off during the not_receiving repair stops it before its next command")
    finally:
        hass.config_entries.async_update_entry(entry, options=saved)
        tv.broken.pop(("GET", "status"), None)
        await box.async_refresh()


async def automatic_restart_permission(hass, tv):
    """Herald's own ADB restart, also one that opening the repair starts, asks for the same permission each time."""
    from unittest.mock import AsyncMock, patch

    from custom_components.herald import adb_updater, const, repairs

    box = next(box for box in hass.data["herald"]["boxes"].values() if box.entry.data["port"] == tv.port)
    entry, saved = box.entry, dict(box.entry.options)
    flow = repairs.NotReceivingRepair({"entry_id": entry.entry_id})
    flow.hass = hass
    ran, closed, changes = [], [], {}

    def step(number):
        if number in changes:
            hass.config_entries.async_update_entry(entry, options={**entry.options, **changes[number]})

    class Device:
        async def shell(self, command, **_kwargs):
            ran.append(command)
            step(f"command {len(ran)}")
            return "Broadcast completed: result=-1"

        async def close(self):
            closed.append(True)

    async def key(*_args, **_kwargs):
        step("key")
        return "/tmp/adbkey", None

    connecting, connect = asyncio.Event(), asyncio.Event()

    async def open_device(*_args, **_kwargs):
        connecting.set()
        await connect.wait()
        step("connect")
        return Device()

    def due(**meanwhile):
        ran.clear(), closed.clear(), changes.clear(), connecting.clear(), connect.clear()
        changes.update({name.replace("_", " "): options for name, options in meanwhile.items()})
        hass.config_entries.async_update_entry(entry, options={
            **saved, "adb_update_enabled": True, "adb_restart_enabled": True, "adb_key_path": "/tmp/adbkey"})
        box.data["screen_on"] = True
        box.unreachable_since = time.monotonic() - const.ADB_RESTART_AFTER - 1
        box.adb_restart = box._adb_restart_at = box._adb_restart_task = None

    steps = [*adb_updater.KEEP_RUNNING_COMMANDS, adb_updater.RESTART_COMMAND]
    noted, off = AsyncMock(), {"adb_restart_enabled": False}
    tv.broken["GET", "status"] = (500, {"ok": False, "error": "request failed"})
    try:
        with patch.multiple(adb_updater, ensure_adb_key=key, _connect_adb=open_device), \
                patch.object(box, "async_note_adb", noted):
            # The repair looks at the TV first. That starts the restart that was due, and it is still connecting
            # when the permission ends.
            due()

            async def off_during_probe(*_args):
                await connecting.wait()
                hass.config_entries.async_update_entry(entry, options={**entry.options, **off})
                return "refused"

            with patch.object(adb_updater, "probe_tcp", off_during_probe):
                res = await flow.async_step_init({})
            assert res["errors"] == {"base": "not_running"}, res
            connect.set()
            await box._adb_restart_task
            assert (ran, closed, box.adb_restart, noted.await_count) == ([], [True], None, 0), (ran, box.adb_restart)

            # The permission, the key or the address changes at any other point.
            for change in (off, {"adb_update_enabled": False}, {"adb_key_path": "/tmp/other"}, {"adb_port": 5556}):
                for at, sent in (("key", None), ("connect", 0), ("command_1", 1), ("command_2", 2)):
                    due(**{at: change})
                    connect.set()
                    await box.async_refresh()
                    await box._adb_restart_task
                    case = (change, at, ran, box.adb_restart, noted.await_count)
                    assert ran == steps[:sent or 0] and closed == ([] if sent is None else [True]), case
                    assert box.adb_restart is None and not noted.await_count, case

            # It never prepares a key for a TV that was set up again before the restart began.
            due()
            with patch.object(adb_updater, "ensure_adb_key", AsyncMock()) as unused:
                setup = box.adb_restart_setup()
                hass.config_entries.async_update_entry(entry, options={**entry.options, **off})
                await box._restart_over_adb(setup)
            assert not unused.await_count and box.adb_restart is None

            # Still allowed: it is sent and recorded.
            due()
            connect.set()
            await box.async_refresh()
            await box._adb_restart_task
            assert ran == steps and box.adb_restart["result"] == "ok" and noted.await_count == 1, (ran, box.adb_restart)
        print("PASS turning ADB off stops Herald's own restart before its next command, also during a repair")
    finally:
        tv.broken.pop(("GET", "status"), None)
        hass.config_entries.async_update_entry(entry, options=saved)
        await box.async_refresh()


async def main(hass, a, b, root):
    await exercise(hass, a, b, root)
    await restart_permission(hass, a)
    await automatic_restart_permission(hass, a)


if __name__ == "__main__":
    run(main)
    sys.stdout.flush()
    sys.stderr.flush()
    # CPython 3.14 segfaults in GC at interpreter shutdown after the HA fixtures stop.
    os._exit(0)
