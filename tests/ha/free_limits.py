"""A request over a Free limit is cut to the limit, the answer says what was left out, and one repair tells the owner."""
import json
from pathlib import Path
import re
import unittest
from types import MappingProxyType
from unittest.mock import patch

from homeassistant.components.repairs.issue_handler import RepairsFlowManager
from homeassistant.config_entries import ConfigEntry
from homeassistant.exceptions import ServiceValidationError
from homeassistant.helpers import issue_registry as ir

from fake_herald import action, pair, run

STREAM = "rtsp://fixture.invalid/front"
LINK = "https://herald.tbrkr.co/?ref=ha_limit#pro"


def limit_issues(hass):
    return sorted(issue_id for domain, issue_id in ir.async_get(hass).issues
                  if domain == "herald" and issue_id.startswith("free_limit_"))


def issue(hass, kind):
    return ir.async_get(hass).async_get_issue("herald", "free_limit_" + kind)


async def fix(hass, kind):
    """The owner opens the repair and confirms its one step."""
    flows = RepairsFlowManager(hass)
    opened = await flows.async_init("herald", context={"issue_id": "free_limit_" + kind})
    assert opened["type"] == "form" and opened["step_id"] == "confirm", opened
    done = await flows.async_configure(opened["flow_id"], {})
    assert done["type"] == "create_entry", done
    return opened


async def exercise(hass, a, b, root, restart):
    from custom_components.herald import repairs

    x, y = [(await pair(hass, f)).runtime_data for f in (a, b)]
    east, west = x.device_id, y.device_id
    both = [east, west]
    check = unittest.TestCase()
    # East is a new Free TV with two buttons. West kept its original limits from before 0.11.0, with four.
    a.flags.update(a.policy())
    b.flags.update(b.policy("existing"))
    await x.async_refresh()
    await y.async_refresh()
    buttons = [{"id": name, "text": name.title()} for name in ("yes", "no", "later", "call", "never")]

    def sent(tv, path="cards"):
        return [body for method, route, body in tv.calls if method == "POST" and route == path]

    def shown(tv, path="cards"):
        return [button["id"] for button in sent(tv, path)[-1]["buttons"]]

    reply = await action(hass, "show_card", device_id=both, title="Door", buttons=buttons[:3])
    assert shown(a) == ["yes", "no"], "the new Free TV shows the first two, in the caller's order"
    assert shown(b) == ["yes", "no", "later"], "a TV with its original limits is not cut"
    assert reply[east]["ok"] and reply[east]["trimmed"] == [{"kind": "buttons", "left_out": 1}], reply
    assert reply[west]["ok"] and "trimmed" not in reply[west], reply
    first = issue(hass, "buttons")
    assert first.is_fixable and first.is_persistent and first.severity == ir.IssueSeverity.WARNING
    assert first.translation_placeholders == {
        "name": x.entry.title, "action": "herald.show_card", "sent": "3", "kept": "2"}
    assert first.learn_more_url == LINK
    print("PASS three buttons reach a new Free TV as the first two, and only that TV in a mixed household is cut")

    # Five buttons are over the original limits too. That TV is cut to its own four, never to two.
    reply = await action(hass, "show_card", device_id=both, title="Door", buttons=buttons)
    assert shown(a) == ["yes", "no"] and shown(b) == ["yes", "no", "later", "call"]
    assert reply[east]["trimmed"] == [{"kind": "buttons", "left_out": 3}]
    assert reply[west]["trimmed"] == [{"kind": "buttons", "left_out": 1}]
    assert limit_issues(hass) == ["free_limit_buttons"], "one repair, however many TVs and calls met the limit"
    assert issue(hass, "buttons") is first, "the repair keeps naming the first TV and action"
    # Home Assistant's own Ignore outlasts the next cut.
    ir.async_ignore_issue(hass, "herald", "free_limit_buttons", True)
    await action(hass, "show_card", device_id=east, title="Door", buttons=buttons[:3])
    assert issue(hass, "buttons").dismissed_version is not None
    print("PASS a second call and a second TV leave one repair, and an ignored one stays ignored")

    # The automation runs on: without a response variable the action no longer fails.
    await hass.services.async_call(
        "herald", "show_card", {"device_id": [east], "title": "Door", "buttons": buttons[:3]}, blocking=True)
    assert shown(a) == ["yes", "no"]
    # A spoken card takes another path to the TV and reports the cut all the same.
    spoken = await action(hass, "show_card", device_id=east, title="Door", message="Someone is at the door",
                          announce=True, tts=hass.data["speech_fixture"].entity_id, buttons=buttons[:3])
    assert shown(a) == ["yes", "no"] and spoken[east]["trimmed"] == [{"kind": "buttons", "left_out": 1}], spoken
    # So does the card of an announcement.
    told = await action(hass, "announce", device_id=east, message="Dinner", card={"title": "Dinner", "buttons": buttons[:3]})
    assert [n["id"] for n in sent(a, "announce")[-1]["card"]["buttons"]] == ["yes", "no"]
    assert told[east]["trimmed"] == [{"kind": "buttons", "left_out": 1}], told
    print("PASS a cut card does not stop an automation, spoken or silent")

    opened = await fix(hass, "buttons")
    assert opened["description_placeholders"] == first.translation_placeholders
    assert limit_issues(hass) == [], "the one step removes the repair"
    reply = await action(hass, "show_card", device_id=east, title="Door", buttons=buttons[:2])
    assert "trimmed" not in reply[east] and limit_issues(hass) == [], "a card inside the limit raises nothing"
    # It returns when the limit is met again. A TV installed from Google Play gets no web address.
    with patch.object(x, "data", {**x.data, "edition": "play"}):
        await action(hass, "show_card", device_id=east, title="Door", buttons=buttons[:3])
    assert issue(hass, "buttons").learn_more_url is None
    await fix(hass, "buttons")
    print("PASS the fix step removes the repair until the limit is met again, and a Google Play TV gets no link")

    # Camera replies: Dismiss stays, and only the reply that was shown can be pressed.
    replies = [{"id": f"r{n}", "label": str(n)} for n in range(3)]
    reply = await action(hass, "show_monitor", device_id=both, id="replies", streams=[STREAM], camera_controls=replies)
    assert shown(a, "monitors") == ["dismiss", "r0"] and shown(b, "monitors") == ["r0", "r1", "r2", "dismiss"]
    assert reply[east]["trimmed"] == [{"kind": "buttons", "left_out": 2}] and "trimmed" not in reply[west]
    assert x.camera_controls.active["replies"][1] == {"r0": None}
    assert set(y.camera_controls.active["replies"][1]) == {"r0", "r1", "r2"}
    # A monitor with its own buttons keeps its Dismiss, wherever the caller put it.
    own = [{"id": "gate", "text": "Gate"}, {"id": "light", "text": "Light"},
           {"id": "close", "text": "Close", "action": "dismiss"}]
    reply = await action(hass, "show_monitor", device_id=east, id="own", streams=[STREAM], buttons=own)
    assert shown(a, "monitors") == ["gate", "close"] and reply[east]["trimmed"] == [{"kind": "buttons", "left_out": 1}]
    # Buttons for single cameras need Pro on every TV, and are left off.
    feeds = [{"id": "gate", "label": "Gate", "feed": 0}, {"id": "door", "label": "Door", "feed": 1}]
    reply = await action(hass, "show_monitor", device_id=east, id="feeds", streams=[STREAM] * 2, camera_controls=feeds)
    monitor = sent(a, "monitors")[-1]
    assert not any("buttons" in stream for stream in monitor["streams"]) and shown(a, "monitors") == ["expand", "dismiss"]
    assert reply[east]["trimmed"] == [{"kind": "camera_buttons", "left_out": 2}]
    print("PASS camera replies and monitor buttons are cut around Dismiss, and per-camera buttons are left off")

    # Rotation falls back to the first camera, a timed wall to one turned by hand, a large wall to four at once.
    reply = await action(hass, "show_monitor", device_id=both, id="round", streams=[STREAM] * 3, mode="rotate", interval=20)
    monitor = sent(a, "monitors")[-1]
    assert monitor["mode"] == "single" and "interval" not in monitor and len(monitor["streams"]) == 3
    assert reply[east]["trimmed"] == [{"kind": "rotation", "left_out": 2}]
    assert sent(b, "monitors")[-1]["mode"] == "rotate" and "trimmed" not in reply[west], "rotation is an original limit"
    reply = await action(hass, "show_monitor", device_id=both, id="wall", streams=[STREAM] * 6, mode="wall", max=5, interval=20)
    monitor = sent(a, "monitors")[-1]
    assert monitor["mode"] == "wall" and monitor["max"] == 4 and "interval" not in monitor
    assert reply[east]["trimmed"] == [{"kind": "timed_pages", "left_out": 0}, {"kind": "wall_cameras", "left_out": 1}]
    kept = sent(b, "monitors")[-1]
    assert kept["max"] == 5 and kept["interval"] == 20 and "trimmed" not in reply[west]
    assert issue(hass, "wall_cameras").translation_placeholders["sent"] == "5"
    print("PASS rotation, timed pages and a large wall fall back on a new Free TV and stay on one with original limits")

    # A fourth status chip is left off. The three the TV has stay, and the automation runs on.
    chips = {f"c{n}": {"id": f"c{n}", "text": str(n)} for n in range(3)}
    with patch.object(a, "chips", dict(chips)):
        a.calls.clear()
        reply = await action(hass, "set_chip", device_id=both, id="four", text="Fourth")
        assert reply[east] == {"ok": True, "stage": "prepare", "error": None, "status": 200, "skipped": "free_limit",
                               "trimmed": [{"kind": "chips", "left_out": 1}]}, reply
        assert sorted(a.chips) == ["c0", "c1", "c2"] and not [c for c in a.calls if c[0] == "PUT"]
        assert reply[west]["ok"] and "four" in b.chips and "trimmed" not in reply[west]
        await hass.services.async_call("herald", "set_chip", {"device_id": [east], "id": "four", "text": "Fourth"},
                                       blocking=True)
        assert (await action(hass, "set_chip", device_id=east, id="c1", text="Same chip"))[east].get("skipped") is None
    assert issue(hass, "chips").translation_placeholders == {
        "name": x.entry.title, "action": "herald.set_chip", "sent": "4", "kept": "3"}
    # The same for a third chip that is a control.
    controls = {f"q{n}": {"id": f"q{n}", "text": str(n), "kind": "control"} for n in range(2)}
    with patch.object(a, "chips", dict(controls)):
        reply = await action(hass, "set_chip", device_id=east, id="q2", text="Third", kind="control")
        assert reply[east]["trimmed"] == [{"kind": "quick_controls", "left_out": 1}] and "q2" not in a.chips
    await action(hass, "clear_chip", device_id=west, id="four")
    print("PASS a chip over the limit is left off, reported and never sent")

    # Saving a Look is an editing step: its error is seen there, so it raises no repair.
    with patch.dict(a.settings, looks=[{"id": f"l{n}", "label": str(n)} for n in range(3)]):
        refused = await action(hass, "save_look", device_id=east, id="four", style={"padding": "compact"})
        assert refused[east]["status"] == 402 and not refused[east]["ok"], refused
        with check.assertRaises(ServiceValidationError):
            await hass.services.async_call(
                "herald", "save_look", {"device_id": [east], "id": "four", "style": {"padding": "compact"}}, blocking=True)
        assert all(look["id"] != "four" for look in a.settings["looks"])
    assert issue(hass, "pro_only") is None
    # What has nothing to cut keeps its error. The owner hears of it once.
    with patch("custom_components.herald.services.prepare_monitor") as prepared:
        refused = await action(hass, "show_monitor", device_id=east, streams=[STREAM], preload="all")
        prepared.assert_not_called()
    assert refused[east]["status"] == 402 and "preloading all cameras" in refused[east]["error"], refused
    assert issue(hass, "pro_only").translation_placeholders == {
        "name": x.entry.title, "action": "herald.show_monitor", "sent": "1", "kept": "0"}
    await fix(hass, "pro_only")
    # An automation that stops at the error leaves the repair behind as well.
    with check.assertRaises(ServiceValidationError):
        await hass.services.async_call("herald", "launch_app", {"device_id": [east], "package": "com.example.app"},
                                       blocking=True)
    assert issue(hass, "pro_only").translation_placeholders["action"] == "herald.launch_app"
    print("PASS a request that needs Pro keeps its error and raises one repair, and save_look raises none")

    # By now every kind of limit has been met once. Each repair has its texts, and they use only what it can fill in.
    texts = json.loads((Path(__file__).parents[2] / "custom_components/herald/strings.json").read_text())["issues"]
    assert limit_issues(hass) == sorted("free_limit_" + kind for kind in repairs.FREE_LIMIT_KINDS)
    for kind in repairs.FREE_LIMIT_KINDS:
        step = texts["free_limit_" + kind]["fix_flow"]["step"]["confirm"]
        used = set(re.findall(r"\{(\w+)\}", texts["free_limit_" + kind]["title"] + step["title"] + step["description"]))
        assert used <= {"name", "action", "sent", "kept"}, (kind, used)

    # The repairs stay through a restart, and the fix step still removes one.
    hass = await restart()
    x, y = (hass.data["herald"]["boxes"][key] for key in both)
    kept = issue(hass, "wall_cameras")
    assert kept.active and kept.is_fixable and kept.learn_more_url == LINK
    assert kept.translation_placeholders == {
        "name": x.entry.title, "action": "herald.show_monitor", "sent": "5", "kept": "4"}
    await fix(hass, "wall_cameras")
    assert issue(hass, "wall_cameras") is None and issue(hass, "chips") is not None
    print("PASS a repair survives a restart and its fix step still removes it")

    # Once every TV has Pro there is nothing left to tell. One TV with Pro is not enough.
    # Since the restart nothing watches the TVs. The next action does.
    a.flags.update(a.policy(license="pro"))
    await action(hass, "show_card", device_id=west, title="Door")
    await x.async_refresh()
    assert limit_issues(hass), "the other TV is still Free"
    # A discovered TV the owner chose to ignore never loads. It must not keep the repairs forever.
    await hass.config_entries.async_add(ConfigEntry(
        domain="herald", version=1, minor_version=1, source="ignore", unique_id="ignored-tv", title="Ignored",
        data={}, options={}, subentries_data=(), discovery_keys=MappingProxyType({})))
    b.flags.update(b.policy("existing", "pro"))
    await y.async_refresh()
    assert limit_issues(hass) == []
    print("PASS the repairs go when every TV reports Herald Pro")

    # A repair does not outlive the TVs it could be about. East is Free again and meets a limit.
    a.flags.update(a.policy())
    await x.async_refresh()
    await action(hass, "show_card", device_id=east, title="Door", buttons=buttons[:3])
    assert limit_issues(hass) == ["free_limit_buttons"]
    assert await hass.config_entries.async_remove(y.entry.entry_id)
    assert limit_issues(hass) == ["free_limit_buttons"], "the TV without Pro is still there"
    assert await hass.config_entries.async_remove(x.entry.entry_id)
    assert limit_issues(hass) == []
    print("PASS the repairs go with the last TV that had no Herald Pro")


run(exercise, cast=True)
