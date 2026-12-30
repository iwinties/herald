"""Turning a TV on for a card and off afterwards: fake TVs, a fake TV entity and a fake ADB connection."""

import asyncio
import logging
import time
from contextlib import contextmanager
from pathlib import Path
from types import MappingProxyType
from unittest.mock import AsyncMock, patch

from fake_herald import action, add_without_setup, pair, run, until

DOWN = (503, {"ok": False, "error": "busy"})
SAMPLES = Path(__file__).parents[1] / "fixtures/dumpsys_power"
HOME = "com.example.home"
FEATURES = 128 | 256  # media player: turn on, turn off
BOOT = 5000.0  # the fake TV's clock runs this far behind this machine's


def samples(tv_power):
    """Every report in the folder, so real ones can be added next to the made-up ones.

    A name that ends in _unused, _used, _asleep or _unreadable says what has to come out. Any other
    report only has to be readable.
    """
    names = sorted(SAMPLES.glob("*.txt"))
    assert len(names) >= 11, names
    for path in names:
        reading = tv_power.read_power(path.read_text())
        expect = path.stem.rpartition("_")[2]
        if expect == "unreadable":
            assert reading is None, path.name
            continue
        assert reading is not None, path.name
        if expect == "asleep":
            assert not reading.awake, path.name
        if expect in ("used", "unused"):
            assert reading.awake, path.name
            assert (reading.used_after_wake_ms > tv_power.USED_AFTER_MS) is (expect == "used"), path.name
    good = (SAMPLES / "synthetic_api28_unused.txt").read_text()
    for broken in (None, b"x", "", "Permission Denial: can't dump power", good.replace("Awake", "Awake?"),
                   good.replace("mLastWakeTime", "mWakeTime"), good.replace("(42000 ms ago)", "(in 42000 ms)"),
                   good + "  mWakefulness=Dozing\n", good + "  mLastUserActivityTime=soon\n"):
        assert tv_power.read_power(broken) is None, str(broken)[:60]
    print(f"PASS {len(names)} power reports are read as expected and unknown forms count as unreadable")


def addresses(tv_power):
    assert tv_power.clean_mac(" 00-00-5E-00-53-0A ") == "00:00:5e:00:53:0a"
    assert tv_power.clean_mac("0000.5e00.530a") == "00:00:5e:00:53:0a"
    for bad in (None, 5, "", "00:00:5e:00:53", "00:00:5e:00:53:zz", "00:00:00:00:00:00", "ff:ff:ff:ff:ff:ff",
                "01:00:5e:00:53:01"):
        assert tv_power.clean_mac(bad) is None, bad
    sent = []

    class Socket:
        def __init__(self, *_): pass
        def __enter__(self): return self
        def __exit__(self, *_): pass
        def setsockopt(self, *_): pass
        def sendto(self, packet, target):
            if target[0] == "198.51.100.255":
                raise OSError("no route")
            sent.append((packet, target))

    with patch.object(tv_power.socket, "socket", Socket):
        assert tv_power.send_packets(["00:00:5e:00:53:0a"], ["192.0.2.255", "198.51.100.255"])
        assert not tv_power.send_packets(["00:00:5e:00:53:0a"], ["198.51.100.255"])
    assert sent == [(b"\xff" * 6 + bytes.fromhex("00005e00530a") * 16, ("192.0.2.255", 9))], sent
    print("PASS network addresses are checked and a Wake-on-LAN packet has the standard form")


class Logs(logging.Handler):
    def __init__(self):
        super().__init__(logging.DEBUG)
        self.rows = []

    def emit(self, record):
        self.rows.append((record.levelno, record.getMessage()))


class Adb:
    """The TV's shell. Reports what the fake TV's screen did."""

    def __init__(self, tv):
        self.tv = tv
        self.commands = []
        self.used = 0.0  # seconds after the wake
        self.report = None
        self.woke = None

    async def shell(self, command, read_timeout_s=None):
        self.commands.append(command)
        if command != "dumpsys power":
            return ""
        if self.report is not None:
            return self.report
        now = time.monotonic()
        woke = self.tv.screen_at if self.woke is None else self.woke

        def line(at):
            return f"{int((at + BOOT) * 1000)} ({int((now - at) * 1000)} ms ago)"

        return (f"  mWakefulness=Awake\n  mLastWakeTime={line(woke)}\n"
                f"  mLastUserActivityTime={line(woke + self.used)}\n")

    async def close(self):
        pass


async def exercise(hass, east, west, root):
    from homeassistant.config_entries import ConfigEntry
    from homeassistant.data_entry_flow import InvalidData
    from homeassistant.exceptions import HomeAssistantError, ServiceValidationError
    from homeassistant.helpers import device_registry as dr
    from homeassistant.helpers import entity_registry as er
    from homeassistant.setup import async_setup_component

    from custom_components.herald import adb_updater, diagnostics, tv_power

    samples(tv_power)
    addresses(tv_power)

    # Quick versions of the waits. The order of the steps is what counts here.
    for name, value in dict(WAIT=1.2, POLL=0.03, PACKET_GAP=0.02, SCREEN_LIMIT=0.6, SETTLE=0.05, SETTLE_LIMIT=0.3,
                            CHECK=0.03, CARD_LIMIT=20, OFF_LIMIT=0.5, COMMAND_LIMIT=0.3, SLACK=0.3,
                            LG_LAUNCH_EVERY=0.2, USED_AFTER_MS=200).items():
        assert hasattr(tv_power, name)
        setattr(tv_power, name, value)

    logs = Logs()
    logger = logging.getLogger("custom_components.herald")
    logger.addHandler(logs)
    logger.setLevel(logging.DEBUG)

    # ---- The other integration's TV ----
    registry, devices = er.async_get(hass), dr.async_get(hass)
    others = {}

    async def other(platform, *domains, mac=None, host="127.0.0.1"):
        entry = ConfigEntry(domain=platform, version=1, minor_version=1, source="user", unique_id=f"{platform}-1",
                            title=platform, data={"host": host}, options={}, subentries_data=(),
                            discovery_keys=MappingProxyType({}))
        await add_without_setup(hass, entry)
        device = devices.async_get_or_create(
            config_entry_id=entry.entry_id, identifiers={(platform, "tv")},
            connections={(dr.CONNECTION_NETWORK_MAC, mac)} if mac else set())
        others[platform] = entry
        return [registry.async_get_or_create(d, platform, "tv", config_entry=entry, device_id=device.id).entity_id
                for d in domains]

    tvs = {}  # entity -> what happens when it is switched
    pressed = []

    async def switched(call):
        for entity_id in call.data["entity_id"] if isinstance(call.data["entity_id"], list) else [call.data["entity_id"]]:
            pressed.append((call.service, entity_id))
            await tvs[entity_id](call.service)

    for domain in ("media_player", "remote", "switch"):
        await async_setup_component(hass, domain, {})
        for service in ("turn_on", "turn_off"):
            hass.services.async_register(domain, service, switched)

    entry = await pair(hass, east)
    box = entry.runtime_data
    entry2 = await pair(hass, west)
    box2 = entry2.runtime_data

    def options(target, **changes):
        merged = {**target.options, **changes}
        hass.config_entries.async_update_entry(target, options={k: v for k, v in merged.items() if v is not None})

    # ---- Which entity belongs to the TV ----
    assert tv_power.linked_entity(hass, entry) is None and not tv_power.can_turn_on(box)
    adb_player, = await other("androidtv", "media_player")
    assert tv_power.linked_entity(hass, entry) == adb_player
    remote, google = await other("androidtv_remote", "remote", "media_player", mac="00:00:5e:00:53:01")
    assert tv_power.linked_entity(hass, entry) == google, "androidtv_remote before androidtv, media player first"
    registry.async_update_entity(google, disabled_by=er.RegistryEntryDisabler.USER)
    assert tv_power.linked_entity(hass, entry) == remote, "a disabled entity cannot be used"
    registry.async_update_entity(google, disabled_by=None)
    lg_tv, = await other("webostv", "media_player", host="192.0.2.7")
    assert tv_power.linked_entity(hass, entry) == google, "another address is another TV"
    own = registry.async_get_entity_id("media_player", "herald", f"{entry.unique_id}_tv")
    options(entry, tv_power_entity=own)
    assert tv_power.linked_entity(hass, entry) == google, "Herald's own player would ask itself"
    options(entry, tv_power_entity=lg_tv)
    assert tv_power.linked_entity(hass, entry) == lg_tv
    options(entry, tv_power_entity=None)
    options(entry2, tv_power_entity="switch.west")
    print("PASS the TV entity is the chosen one, else the enabled one at the same address in a fixed order")

    # ---- Turning on ----
    def down(tv, value=True):
        if value:
            tv.broken[("GET", "status")] = DOWN
        else:
            tv.broken.pop(("GET", "status"), None)

    def screen(tv, on):
        tv.screen(on)
        tv.flags["cards_visible"] = 0

    def cards(tv):
        return tv.seen("POST", "cards")

    async def east_switch(service):
        hass.states.async_set(google, service.removeprefix("turn_"), {"supported_features": FEATURES})
        down(east, False)
        screen(east, service == "turn_on")

    tvs[google] = east_switch

    def reset(tv=east):
        pressed.clear()
        logs.rows.clear()
        tv.calls.clear()
        tv.cards.clear()

    async def show(*targets, service="show_card", **data):
        data.setdefault("message", "Door") if service == "show_card" else None
        return await action(hass, service, device_id=[t.device_id for t in targets or (box,)], **data)

    hass.states.async_set(google, "on", {"supported_features": FEATURES})
    east.flags["screen_wake_v1"] = True
    reply = (await show(wake=True))[box.device_id]
    assert reply["ok"] and pressed == [] and cards(east)[-1]["wake"] is True, (reply, pressed)
    reset()
    screen(east, False)
    reply = (await show(wake=True))[box.device_id]
    assert reply["ok"] and pressed == [] and cards(east)[-1]["wake"] is True and east.flags["screen_on"] is True
    reset()
    await show(service="show_monitor", urls=["rtsp://192.0.2.9/live"], wake=True)
    assert east.seen("POST", "monitors")[-1]["wake"] is True
    reset()
    await show()
    assert "wake" not in cards(east)[-1] and pressed == []
    print("PASS a TV that is on is left alone and an Android TV in standby turns itself on for the card")

    # An older TV app: the entity turns it on, and the card has no field the app does not know.
    east.flags.pop("screen_wake_v1")
    screen(east, False)
    hass.states.async_set(google, "off", {"supported_features": FEATURES})
    reset()
    reply = (await show(wake=True))[box.device_id]
    assert reply["ok"] and pressed == [("turn_on", google)], (reply, pressed)
    assert "wake" not in cards(east)[-1] and len(cards(east)) == 1
    reset()
    reply = (await show(wake=True))[box.device_id]
    assert reply["ok"] and pressed == [] and "wake" not in cards(east)[-1]
    print("PASS an older TV app is turned on through the linked entity and never gets an unknown field")

    # Off the network. Two calls at once must not press an on/off key twice.
    down(east)
    screen(east, False)
    hass.states.async_set(google, "off", {"supported_features": FEATURES})
    reset()

    async def slow(service):
        await asyncio.sleep(0.1)
        await east_switch(service)

    tvs[google] = slow
    both = await asyncio.gather(show(wake=True, id="one"), show(wake=True, id="two"))
    assert all(r[box.device_id]["ok"] for r in both) and pressed == [("turn_on", google)], pressed
    print("PASS a TV that is off the network is turned on once for two cards and gets both")

    # Its entity says it is on: pressing an on/off key now would turn it off.
    down(east)
    hass.states.async_set(google, "on", {"supported_features": FEATURES})
    reset()
    reply = (await show(wake=True))[box.device_id]
    assert reply["error"] == tv_power.NO_ANSWER and pressed == [] and cards(east) == [], (reply, pressed)
    task = hass.async_create_task(show(wake=True))
    await asyncio.sleep(0.15)
    assert pressed == []
    hass.states.async_set(google, "off", {"supported_features": FEATURES})
    assert (await task)[box.device_id]["ok"] and pressed == [("turn_on", google)]
    print("PASS a TV that is on without Herald is never switched, until its entity says it went off")

    # Wake-on-LAN: the entity cannot turn it on, refuses, or is not there.
    packets = []
    broadcasts = AsyncMock(return_value={"192.0.2.255", "198.51.100.255"})

    def packet(macs, targets):
        packets.append((macs, targets))
        if len(packets) == 3:
            down(east, False)
            screen(east, True)
        return True

    async def refuses(service):
        raise HomeAssistantError("no")

    with patch.object(tv_power, "send_packets", packet), \
            patch.object(tv_power.network, "async_get_ipv4_broadcast_addresses", broadcasts):
        for state, features, tried, mac in (
                ("off", 256, [], None), ("off", FEATURES, [("turn_on", google)], None),
                ("unavailable", FEATURES, [], "00:00:5e:00:53:02")):
            down(east)
            screen(east, False)
            tvs[google] = refuses
            hass.states.async_set(google, state, {"supported_features": features})
            options(entry, tv_power_mac=mac)
            packets.clear()
            reset()
            assert tv_power.can_turn_on(box)
            reply = (await show(wake=True))[box.device_id]
            assert reply["ok"] and pressed == tried, (state, reply, pressed)
            assert packets == [([mac or "00:00:5e:00:53:01"], ["192.0.2.255", "198.51.100.255"])] * 3, packets
        packets.clear()

        async def hangs(service):
            await asyncio.sleep(5)

        down(east)
        tvs[google] = hangs
        hass.states.async_set(google, "off", {"supported_features": FEATURES})
        options(entry, tv_power_mac=None)
        reply = (await show(wake=True))[box.device_id]
        assert reply["error"] == tv_power.NO_ANSWER and packets == [], "a command that hangs may still have worked"
    print("PASS Wake-on-LAN goes out three times to the chosen address, else to the one Home Assistant knows")

    # Two TVs, one without any way to turn it on.
    tvs[google] = east_switch
    down(east)
    down(west)
    hass.states.async_set(google, "off", {"supported_features": FEATURES})
    reset()
    reset(west)
    reply = await show(box, box2, wake=True)
    assert reply[box.device_id]["ok"], reply
    assert reply[box2.device_id] == {"ok": False, "stage": "prepare", "status": 0, "error": tv_power.NO_WAY_ON}
    assert list(reply) == [box.device_id, box2.device_id] and len(cards(east)) == 1 and cards(west) == []
    logs.rows.clear()
    down(east)
    hass.states.async_set(google, "off", {"supported_features": FEATURES})
    await hass.services.async_call("herald", "show_card", {
        "device_id": [box.device_id, box2.device_id], "message": "Door", "wake": True}, blocking=True)
    assert any(level == logging.WARNING and "West" in text and tv_power.NO_WAY_ON in text
               for level, text in logs.rows), logs.rows
    try:
        await hass.services.async_call("herald", "show_card", {
            "device_id": [box2.device_id], "message": "Door", "wake": True}, blocking=True)
    except ServiceValidationError as exc:
        assert tv_power.NO_WAY_ON in str(exc)
    else:
        raise AssertionError("an action that reached no TV must fail")
    print("PASS one TV that can't be turned on is reported and the other one shows the card")

    # Two TVs at once: both are asked before either answers.
    async def west_switch(service):
        hass.states.async_set("switch.west", service.removeprefix("turn_"))
        down(west, False)
        screen(west, service == "turn_on")

    order = []

    def together(name, then):
        async def switch(service):
            order.append(name)
            await until(lambda: len(order) == 2, 2)
            await then(service)
        return switch

    tvs[google], tvs["switch.west"] = together("east", east_switch), together("west", west_switch)
    down(east)
    hass.states.async_set(google, "off", {"supported_features": FEATURES})
    hass.states.async_set("switch.west", "off")
    with patch.object(tv_power, "COMMAND_LIMIT", 3):
        reply = await show(box, box2, wake=True)
    assert reply[box.device_id]["ok"] and reply[box2.device_id]["ok"] and sorted(order) == ["east", "west"], reply
    tvs[google], tvs["switch.west"] = east_switch, west_switch
    print("PASS two TVs are turned on at the same time")

    # One TV is on, and Home Assistant lists the other as unavailable. The card doesn't wait until that one is on too.
    started = asyncio.Event()

    async def slowly(service):
        await started.wait()
        await west_switch(service)

    tvs["switch.west"] = slowly
    down(east, False)
    screen(east, True)
    await box.async_refresh()
    down(west)
    await box2.async_refresh()
    assert tv_power.is_on(box) and not box2.last_update_success
    hass.states.async_set("switch.west", "off")
    reset()
    reset(west)
    with patch.object(tv_power, "COMMAND_LIMIT", 5), patch.object(box2.power, "follow") as follow:
        job = hass.async_create_task(show(box, box2, wake=True, turn_off_after=True))
        await until(lambda: cards(east) and pressed)
        assert pressed == [("turn_on", "switch.west")] and not job.done() and cards(west) == []
        follow.assert_not_called()
        started.set()
        reply = await job
    assert list(reply) == [box.device_id, box2.device_id] and all(r["ok"] for r in reply.values()), reply
    assert len(cards(east)) == len(cards(west)) == 1 and cards(east)[0]["id"] == cards(west)[0]["id"]
    wake, card_id = follow.call_args.args
    assert isinstance(wake, tv_power.Wake) and wake.seen_off and card_id == cards(west)[0]["id"]
    tv_power.touched([box, box2])
    tvs["switch.west"] = west_switch
    print("PASS a TV that is on shows the card while another one is still being turned on")

    # A monitor the TV will refuse does not turn it on. Free has no shorter form of preloading every camera.
    saved = dict(west.flags)
    west.flags.update(west.policy())
    await box2.async_refresh()
    down(west)
    await box2.async_refresh()
    assert not box2.last_update_success
    hass.states.async_set("switch.west", "off")
    reset(west)
    reply = (await show(box2, service="show_monitor", wake=True, streams=["rtsp://fixture.invalid/front"],
                        preload="all"))[box2.device_id]
    assert reply["status"] == 402 and pressed == [], (reply, pressed)
    print("PASS a monitor Free refuses does not turn the TV on")

    # A card over a Free limit is cut and shown (free_limits.py), so it turns the TV on like any other card.
    reply = (await show(box2, wake=True, buttons=[{"id": str(i), "text": str(i)} for i in range(6)]))[box2.device_id]
    assert reply["trimmed"] == [{"kind": "buttons", "left_out": 4}], reply
    assert pressed == [("turn_on", "switch.west")], pressed
    west.flags.clear()
    west.flags.update(saved)
    down(west, False)
    await box2.async_refresh()
    print("PASS a card cut to the TV's limits turns the TV on")

    # ---- Turning off afterwards ----
    for data in ({"turn_off_after": True}, {"turn_off_after": True, "wake": False},
                 {"turn_off_after": True, "wake": True, "style": {"duration": 0}}):
        reset()
        try:
            await show(**data)
        except ServiceValidationError as exc:
            assert "turn_off_after needs" in str(exc)
        else:
            raise AssertionError(data)
        assert east.calls == []
    east.settings["categories"].append({"id": "stays", "name": "Stays", "style": {"duration": 0}, "announce": False})
    await box.snapshot()
    try:
        await show(turn_off_after=True, wake=True, category="stays")
    except ServiceValidationError:
        pass
    else:
        raise AssertionError("a category can keep a card open too")
    print("PASS turn_off_after needs wake and a card that closes by itself")

    adb = Adb(east)
    connect = AsyncMock(return_value=adb)

    @contextmanager
    def shell():
        with patch.object(adb_updater, "ensure_adb_key", AsyncMock(return_value=("key", "11:22"))) as key, \
                patch.object(adb_updater, "_connect_adb", connect):
            yield key

    def reasons():
        return [text.partition("(")[2][:-1] for level, text in logs.rows
                if level == logging.INFO and "stays on after the card" in text]

    async def asleep(tv, target, *, wakes=True):
        """The TV is in standby and nothing is pending."""
        tv_power.touched([target])
        tv.flags["tv"].update(app={"package": HOME, "label": "Home"}, media=None, notification_listener_connected=True)
        for key in ("hud_open", "sound_playing"):
            tv.flags[key] = False
        tv.flags["cards_queued"] = 0
        if wakes:
            tv.flags["screen_wake_v1"] = True
        down(tv, False)
        screen(tv, False)
        await target.async_refresh()
        reset(tv)
        adb.__init__(tv)
        connect.reset_mock(side_effect=True)

    async def card(target=None, tv=east, **data):
        target = target or box
        reply = (await show(target, wake=True, turn_off_after=True, **data))[target.device_id]
        assert reply["ok"], reply
        return cards(tv)[-1]["id"]

    async def settled(target=None):
        await until(lambda: (target or box).power._watch is None)

    east.flags["edition"] = "standard"
    options(entry, adb_update_enabled=True, adb_port=5577, adb_key_path="/config/adbkey")
    with shell() as key:
        await asleep(east, box)
        cid = await card()
        sent = cards(east)[-1]
        assert cid.startswith("wake_") and sent["wake"] is True and "turn_off_after" not in sent, sent
        await asyncio.sleep(0.3)
        assert adb.commands == [], "the card is still up"
        east.emit("card.ended", id=cid, reason="expired")
        await settled()
        assert adb.commands == ["dumpsys power", tv_power.SLEEP_COMMAND], (adb.commands, logs.rows)
        assert connect.await_args.args[1:4] == ("127.0.0.1", 5577, "key")
        assert key.await_args.args[1] == "/config/adbkey" and key.await_args.kwargs == {"create": False}
        assert reasons() == [] and pressed == []
        print("PASS an unused Android TV is turned off over ADB when the card has expired")

        # Every reason to leave it on. Each case changes one thing in the run above.
        def event(kind, **fields):
            return lambda cid: east.emit(kind, **{k: cid if v is ... else v for k, v in fields.items()})

        def flag(**values):
            return lambda cid: east.flags.update(values)

        def tv(**values):
            return lambda cid: east.flags["tv"].update(values)

        def device(**values):
            def change(cid):
                for name, value in values.items():
                    setattr(adb, name, value)
            return change

        ended = event("card.ended", id=..., reason="expired")
        cases = [
            ("button on the card", [event("card.button", id=..., button="ok")], "somebody pressed a button"),
            ("remote key", [event("remote.key", key="red"), ended], "somebody pressed a button"),
            ("chip button", [event("chip.button", id="c", button="ok"), ended], "somebody pressed a button"),
            ("dismissed", [event("card.ended", id=..., reason="dismissed")], "somebody pressed a button"),
            ("closed by an action or replaced", [event("card.ended", id=..., reason="cleared")],
             "the card was closed early"),
            ("HUD", [event("hud", open=True), ended], "the HUD was opened"),
            ("another card", [event("card.shown", id="other"), ended], "another card was shown"),
            ("screen off and on", [event("screen", on=False), event("screen", on=True), ended],
             "the screen was turned off or on"),
            ("another app", [event("tv.app", package="com.example.stream"), ended], "another app was opened"),
            ("another app without an event", [tv(app={"package": "com.example.stream"}), ended],
             "another app was opened"),
            ("playing", [event("tv.media", active=True, state="playing"), ended], "something is playing"),
            ("playing without an event", [tv(media={"state": "buffering"}), ended], "something is playing"),
            ("unknown media state", [tv(media={"state": "new"}), ended], "something is playing"),
            ("no media access", [tv(notification_listener_connected=False), ended],
             "Herald can’t see whether something is playing"),
            ("app not known any more", [tv(app=None), ended], "the app on the screen is not known"),
            ("other cards", [flag(cards_visible=1), ended], "Herald was still showing or playing something"),
            ("queued cards", [flag(cards_queued=1), ended], "Herald was still showing or playing something"),
            ("unknown card count", [flag(cards_visible=None), ended], "Herald was still showing or playing something"),
            ("sound", [flag(sound_playing=True), ended], "Herald was still showing or playing something"),
            ("no answer after the card", [ended, lambda cid: down(east)], "the TV did not answer"),
            ("Herald restarted", [lambda cid: east.restart()], "Herald restarted on the TV"),
            ("used", [device(used=0.25), ended], "somebody used the remote"),
            ("unreadable", [device(report="Permission Denial"), ended],
             "ADB could not tell whether somebody used the remote"),
            ("asleep", [device(report=(SAMPLES / "synthetic_api28_asleep.txt").read_text()), ended],
             "it was turned off already"),
            ("woken before", [device(woke=time.monotonic() - 600), ended], "somebody else turned it on"),
            ("woken later", [lambda cid: device(woke=time.monotonic())(cid), ended], "somebody else turned it on"),
            ("ADB refused", [lambda cid: setattr(connect, "side_effect", adb_updater.AdbUpdateError(
                "adb_auth_required", "Accept it on your TV")), ended], "ADB did not answer (AdbUpdateError)"),
        ]
        for name, changes, reason in cases:
            await asleep(east, box)
            cid = await card()
            await until(lambda: box.power._wake is None or box.power._wake.app is not None)
            if name in ("used", "woken later"):
                await asyncio.sleep(0.5)
            for change in changes:
                change(cid)
            await settled()
            assert reasons() == [reason], (name, reasons(), logs.rows)
            assert tv_power.SLEEP_COMMAND not in adb.commands and pressed == [], (name, adb.commands)
        down(east, False)
        # Used just inside the limit is the wake itself.
        await asleep(east, box)
        cid = await card()
        adb.used = 0.15
        await asyncio.sleep(0.2)
        ended(cid)
        await settled()
        assert adb.commands[-1] == tv_power.SLEEP_COMMAND
        print(f"PASS {len(cases)} signs of use, unknown values and failed reads each leave the TV on and say why")

        # What rules turning off out before the card is over.
        async def stays(reason):
            await until(lambda: reasons() == [reason])
            assert box.power._watch is None and tv_power.SLEEP_COMMAND not in adb.commands and pressed == []

        await asleep(east, box)
        screen(east, True)
        await card()
        await stays("it was on already")
        await asleep(east, box)
        options(entry, adb_update_enabled=False)
        await card()
        await stays("only ADB can tell whether somebody used the remote")
        options(entry, adb_update_enabled=True)
        await asleep(east, box)
        east.flags["edition"] = "play"
        await box.async_refresh()
        await card()
        await stays("only ADB can tell whether somebody used the remote")
        east.flags["edition"] = "standard"
        await asleep(east, box)
        east.flags["tv"]["app"] = None
        await card()
        await stays("the app on the screen is not known")
        await asleep(east, box)
        east.next[("POST", "cards")] = (400, {"ok": False, "error": "bad card"})
        assert not (await show(wake=True, turn_off_after=True))[box.device_id]["ok"]
        await stays("the card was not shown")
        await asleep(east, box)
        with patch.object(east, "screen", lambda on: None):
            await card()
            await stays("it did not turn on for the card")
        print("PASS a TV that was on, has no ADB, hides its app, refused the card or stayed dark is left alone")

        # Anything Herald does later on this TV cancels it. Another TV does not matter.
        for later in (lambda: show(), lambda: show(wake=True), lambda: show(service="stop"),
                      lambda: show(service="set_hud", state="closed"),
                      lambda: hass.services.async_call("herald", "follow_motion", {
                          "device_id": [box.device_id], "phase": "quiet", "behavior": "existing",
                          "automation": "automation.motion", "index": 0, "sensors": ["binary_sensor.motion"]},
                          blocking=True, return_response=True)):
            await asleep(east, box)
            cid = await card()
            await show(box2)
            assert box.power._watch is not None
            await later()
            await stays("another Herald action used this TV")
            ended(cid)
            await asyncio.sleep(0.15)
            assert adb.commands == []
        print("PASS a later Herald action or a second wake on the same TV cancels it")

        # A reload is what a restart of Home Assistant does to this entry: nothing is remembered.
        await asleep(east, box)
        cid = await card()
        watch = box.power._watch
        assert await hass.config_entries.async_reload(entry.entry_id)
        assert watch.done() and entry.runtime_data is not box
        box = entry.runtime_data
        assert box.power._watch is None
        ended(cid)
        await asyncio.sleep(0.2)
        assert adb.commands == [] and pressed == []
        print("PASS a restart forgets the pending turn-off")

        # A spoken card has no card ID in its answer, so Herald picks the ID itself.
        await asleep(east, box)
        hass.states.async_set(google, "off", {"supported_features": FEATURES})
        reply = await show(wake=True, turn_off_after=True, announce=True, id="bell", message="Someone is at the door")
        assert reply[box.device_id]["ok"], reply
        assert cards(east)[-1]["wake"] is True and cards(east)[-1]["announce"], cards(east)[-1]
        ended("bell")
        await settled()
        assert adb.commands[-1:] == [tv_power.SLEEP_COMMAND], logs.rows
        print("PASS a spoken card can turn the TV on and off too")

        # B23 (Android): disabling adb_update_enabled while a turn-off watch is pending cancels it
        # and prevents any dumpsys power or SLEEP_COMMAND execution.
        await asleep(east, box)
        cid = await card()
        assert box.power._watch is not None
        options(entry, adb_update_enabled=False)
        await stays("ADB was turned off")
        ended(cid)
        await asyncio.sleep(0.15)
        assert adb.commands == [], adb.commands
        # Even if _turn_off_unused is invoked directly after ADB is revoked, _adb refuses to run.
        direct_wake = tv_power.Wake(turn=box.power._turn, seen_off=True)
        try:
            await box.power._turn_off_unused(direct_wake)
            assert False, "expected _Stay when ADB is disabled"
        except tv_power._Stay as stay:
            assert str(stay) == "ADB was turned off", stay
        assert adb.commands == [], adb.commands
        options(entry, adb_update_enabled=True)
        print("PASS disabling ADB cancels a pending Android turn-off watch and blocks ADB sleep")

    # ---- LG: no ADB, the linked entity turns it off, and only from the Home screen ----
    west.flags["edition"] = "webos"
    west.flags["tv"].pop("notification_listener_connected")
    west.flags.pop("screen_wake_v1", None)
    await box2.async_refresh()
    launches = []

    async def launch(call_entry):
        launches.append(call_entry.entry_id)
        return True

    async def lg_starts(service):
        hass.states.async_set("switch.west", service.removeprefix("turn_"))
        if service == "turn_on":
            west.restart()
        else:
            down(west)

    tvs["switch.west"] = lg_starts

    async def lg(app=tv_power.LG_HOME, *, restarts=True):
        tv_power.touched([box2])
        west.flags["tv"].update(app={"package": app}, media=None)
        west.flags["cards_queued"] = west.flags["cards_visible"] = 0
        west.flags["screen_on"] = True
        down(west)
        hass.states.async_set("switch.west", "off")
        launches.clear()
        reset(west)
        task = hass.async_create_task(card(box2, west, id="lg"))
        await until(lambda: launches)
        assert not task.done() and pressed == [("turn_on", "switch.west")]
        if not restarts:
            west.stream, west.events[:] = stream, []
        down(west, False)
        await task
        west.emit("card.ended", id="lg", reason="expired")
        await settled(box2)

    with patch.object(hass.data["herald"]["lg_wake"], "async_wake_now", launch):
        await lg()
        assert pressed == [("turn_on", "switch.west"), ("turn_off", "switch.west")], (pressed, logs.rows)
        assert set(launches) == {entry2.entry_id}
        await lg("com.example.stream")
        assert pressed == [("turn_on", "switch.west")] and reasons() == ["an app is open"], reasons()
        await box2.async_refresh()
        stream = west.stream
        await lg(restarts=False)
        assert pressed == [("turn_on", "switch.west")], pressed
        assert reasons() == ["Home Assistant did not see it off before"], reasons()

        # B23 (LG): changing tv_power_entity from switch.west to switch.other while a timed card is active
        # cancels the pending watch and never turns off the newly selected entity.
        hass.states.async_set("switch.other", "on")

        async def other_switch(service):
            hass.states.async_set("switch.other", service.removeprefix("turn_"))

        tvs["switch.other"] = other_switch
        tv_power.touched([box2])
        west.flags["tv"].update(app={"package": tv_power.LG_HOME}, media=None)
        west.flags["cards_queued"] = west.flags["cards_visible"] = 0
        west.flags["screen_on"] = True
        down(west)
        hass.states.async_set("switch.west", "off")
        launches.clear()
        reset(west)
        task = hass.async_create_task(card(box2, west, id="lg-swap"))
        await until(lambda: launches)
        down(west, False)
        await task
        assert box2.power._watch is not None
        options(entry2, tv_power_entity="switch.other")
        await settled(box2)
        west.emit("card.ended", id="lg-swap", reason="expired")
        await asyncio.sleep(0.15)
        assert ("turn_off", "switch.other") not in pressed and ("turn_off", "switch.west") not in pressed, pressed
        assert reasons() == ["TV power settings changed"], reasons()
        # Direct _turn_off_unused guard also refuses to power off a mismatched entity.
        stale_wake = tv_power.Wake(turn=box2.power._turn, seen_off=True, entity_id="switch.west")
        try:
            await box2.power._turn_off_unused(stale_wake)
            assert False, "expected _Stay when tv_power_entity changed"
        except tv_power._Stay as stay:
            assert str(stay) == "TV power settings changed", stay
        assert ("turn_off", "switch.other") not in pressed, pressed
        options(entry2, tv_power_entity="switch.west")
        tvs.pop("switch.other", None)
    print("PASS an LG TV gets a quiet launch, turns off from its Home screen only and not if Herald never stopped")

    # ---- Samsung: the entity knows whether the screen is on ----
    west.flags["edition"] = "tizen"
    west.flags["tv"].update(app=None, notification_listener_connected=True)
    await box2.async_refresh()
    sensor = registry.async_get_entity_id("binary_sensor", "herald", f"{entry2.unique_id}_screen_on")
    hass.states.async_set("switch.west", "on")
    box2.async_update_listeners()
    assert tv_power.is_on(box2) and hass.states.get(sensor).state == "on"
    hass.states.async_set("switch.west", "off")
    box2.async_update_listeners()
    assert not tv_power.is_on(box2) and hass.states.get(sensor).state == "off"
    hass.states.async_set("switch.west", "unavailable")
    box2.async_update_listeners()
    assert tv_power.is_on(box2) and hass.states.get(sensor).state == "on"
    hass.states.async_set(google, "off")
    assert tv_power.is_on(box), "only Samsung takes the screen state from its entity"
    hass.states.async_set("switch.west", "off")
    tvs["switch.west"] = west_switch
    reset(west)
    await card(box2, west)
    await until(lambda: reasons())
    assert pressed == [("turn_on", "switch.west")] and len(cards(west)) == 1
    await settled(box2)
    print("PASS a Samsung TV counts as off when its entity says so, and stays on after a card")

    # ---- The Power step and diagnostics ----
    flows = hass.config_entries.options

    async def power_step():
        flow = await flows.async_init(entry.entry_id)
        for name in ("tv_settings", "tv_power"):
            assert name in flow["menu_options"], flow
            flow = await flows.async_configure(flow["flow_id"], {"next_step_id": name})
        assert flow["type"] == "form" and flow["step_id"] == "tv_power", flow
        return flow

    form = await power_step()
    picker = next(v for k, v in form["data_schema"].schema.items() if k == "tv_power_entity")
    assert set(picker.config["domain"]) == {"media_player", "remote", "switch"}
    assert own in picker.config["exclude_entities"] and google not in picker.config["exclude_entities"]
    assert next(k for k in form["data_schema"].schema if k == "tv_power_entity").description == {
        "suggested_value": google}
    try:
        await flows.async_configure(form["flow_id"], {"tv_power_entity": own})
    except InvalidData:
        pass
    else:
        raise AssertionError("Herald's own media player can't be chosen")
    wrong = await flows.async_configure(form["flow_id"], {"tv_power_entity": google, "tv_power_mac": "00:00:5e:00:53"})
    assert wrong["type"] == "form" and wrong["errors"] == {"tv_power_mac": "invalid_mac"}
    done = await flows.async_configure(form["flow_id"], {"tv_power_entity": google, "tv_power_mac": "00-00-5E-00-53-0B"})
    assert done["type"] == "create_entry" and entry.options["tv_power_mac"] == "00:00:5e:00:53:0b"
    assert "tv_power_entity" not in entry.options and entry.options["adb_update_enabled"] is True, "other settings stay"
    form = await power_step()
    await flows.async_configure(form["flow_id"], {"tv_power_entity": remote})
    assert entry.options["tv_power_entity"] == remote and "tv_power_mac" not in entry.options
    options(entry, tv_power_entity=remote, tv_power_mac="00:00:5e:00:53:0b")
    report = await diagnostics.async_get_config_entry_diagnostics(hass, entry)
    assert report["tv_power"] == {"entity_set": True, "mac_set": True}
    assert "00:00:5e" not in str(report) and remote not in str(report)
    print("PASS the Power step checks and saves both settings and diagnostics only say that they are set")

    # ---- Direct use by the media player ----
    options(entry, tv_power_entity=None, tv_power_mac=None)
    tvs[google] = east_switch
    screen(east, False)
    await box.async_refresh()
    reset()
    await tv_power.async_turn_on(box)
    assert east.seen("POST", "tv/media") == [{"command": "wake"}] and pressed == []
    with shell():
        adb.commands.clear()
        await tv_power.async_turn_off(box)
        assert adb.commands == [tv_power.SLEEP_COMMAND] and pressed == []
        connect.side_effect = adb_updater.AdbUpdateError("adb_connect_failed", "Could not connect")
        hass.states.async_set(google, "on", {"supported_features": FEATURES})
        await tv_power.async_turn_off(box)
        assert pressed == [("turn_off", google)]
        await box.async_refresh()
        await tv_power.async_turn_off(box)
        assert len(pressed) == 1, "a TV that is off already is left alone"
    print("PASS turning on and off by hand uses the TV, ADB, then the linked entity")
    logger.removeHandler(logs)


if __name__ == "__main__":
    run(exercise)
