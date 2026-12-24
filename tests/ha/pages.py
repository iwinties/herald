"""Pinned web pages through the real options flow, entities, event loop and restarts."""

import json
import logging
from unittest.mock import patch

from fake_herald import pair, run, until

KEY = "SENTINEL-PAGE-KEY"
CLOCK = "https://example.com/clock?key=" + KEY
MAP = "https://example.com/map?key=" + KEY


class Lines(logging.Handler):
    """Everything Home Assistant logs during the test, with tracebacks."""

    def __init__(self):
        super().__init__(logging.DEBUG)
        self.setFormatter(logging.Formatter("%(name)s %(message)s"))
        self.lines = []
        self.errors = []

    def emit(self, record):
        line = self.format(record)
        self.lines.append(line)
        if record.levelno >= logging.ERROR:
            self.errors.append(line)


async def exercise(hass, tv, other, root, restart):
    from homeassistant.exceptions import HomeAssistantError
    from homeassistant.helpers import entity_registry as er

    from custom_components.herald import pages, pro
    from custom_components.herald.diagnostics import async_get_config_entry_diagnostics

    logs = Lines()
    logging.getLogger().addHandler(logs)
    logging.getLogger().setLevel(logging.DEBUG)

    tv.flags.update(web_cards_v2=True, card_width_v1=True, webview_available=True)
    entry = await pair(hass, tv)
    entry_id = entry.entry_id

    def box():
        return hass.config_entries.async_get_entry(entry_id).runtime_data

    async def step(step_id, user_input=None):
        """Walk the options menus to one step and fill it in, if there is input."""
        manager = hass.config_entries.options
        flow = await manager.async_init(entry_id)
        for name in ("tv_settings", "pages", step_id):
            flow = await manager.async_configure(flow["flow_id"], {"next_step_id": name})
        if user_input is not None:
            flow = await manager.async_configure(flow["flow_id"], user_input)
        return flow

    async def add(name, url):
        flow = await step("pages_add", {"name": name, "url": url})
        assert flow["type"] == "create_entry", flow
        await hass.async_block_till_done()

    def entities(name=None):
        """Entity IDs of the page entities, by the end of their unique ID."""
        rows = er.async_entries_for_config_entry(er.async_get(hass), entry_id)
        found = {}
        for row in rows:
            _, sep, rest = row.unique_id.partition("_page_")
            if sep:
                key, _, kind = rest.partition("_")
                if name is None or box().pages.names.get(key) == name:
                    found[kind or "switch"] = row.entity_id
        return found

    async def call(domain, service, entity_id, **data):
        await hass.services.async_call(domain, service, {"entity_id": entity_id, **data}, blocking=True)

    async def refused(domain, service, entity_id, text, **data):
        try:
            await call(domain, service, entity_id, **data)
        except HomeAssistantError as exc:
            assert text in str(exc), str(exc)
            assert KEY not in str(exc) and "example.com" not in str(exc), str(exc)
            return
        raise AssertionError(f"{service} was accepted")

    def state(entity_id):
        return hass.states.get(entity_id).state

    def page_calls():
        """What the TV got for pinned pages, in order: + for a card, - for closing one."""
        out = []
        for method, path, body in tv.calls:
            if method == "POST" and path == "cards" and str(body.get("id")).startswith("herald_page_"):
                out.append("+" + body["id"][-1])
            elif method == "DELETE" and path.startswith("cards/herald_page_"):
                out.append("-" + path[-1])
        return out

    # The options steps.

    menu = await hass.config_entries.options.async_init(entry_id)
    menu = await hass.config_entries.options.async_configure(menu["flow_id"], {"next_step_id": "tv_settings"})
    menu = await hass.config_entries.options.async_configure(menu["flow_id"], {"next_step_id": "pages"})
    assert menu["menu_options"] == ["pages_add", "tv_settings"], menu
    for user_input, errors in (
        ({"name": "Clock", "url": "ftp://example.com/x"}, {"url": "page_url"}),
        ({"name": "Clock", "url": "example.com/x"}, {"url": "page_url"}),
        ({"name": "Clock", "url": "https://example.com/a b"}, {"url": "page_url"}),
        ({"name": "Clock", "url": "https://example.com/" + "x" * 2048}, {"url": "page_url"}),
        ({"name": " ", "url": CLOCK}, {"name": "page_name"}),
        ({"name": "x" * 41, "url": CLOCK}, {"name": "page_name"}),
    ):
        flow = await step("pages_add", user_input)
        assert flow["type"] == "form" and flow["errors"] == errors, (user_input, flow)
    assert not entities()

    async def blocked(error, **data):
        with patch.dict(box().data, data):
            for user_input in (None, {"name": "Clock", "url": CLOCK}):
                flow = await step("pages_add", user_input)
                assert flow["type"] == "form" and flow["errors"] == {"base": error}, flow

    await blocked("pages_pro", pro=False)
    await blocked("pages_update", card_width_v1=False)
    await blocked("pages_update", web_cards_v2=None)
    await blocked("pages_no_web", webview_available=False)
    assert not entities()
    print("PASS the options step explains a wrong name, address, missing Pro, an old TV app and a TV without web")

    await add("Clock", " " + CLOCK + " ")
    clock = entities("Clock")
    assert set(clock) == {"switch", "position", "width"}, clock
    assert state(clock["switch"]) == "off" and state(clock["position"]) == "bottom_right"
    assert float(state(clock["width"])) == 30
    width = hass.states.get(clock["width"]).attributes
    assert (width["min"], width["max"], width["step"]) == (20, 60, 5), width
    await add("Weather map", MAP)
    weather = entities("Weather map")
    assert set(weather) == {"switch", "position", "width"} and not set(weather.values()) & set(clock.values())
    flow = await step("pages_add", {"name": "clock", "url": MAP})
    assert flow["errors"] == {"name": "page_name_taken"}, flow
    assert not page_calls()
    print("PASS a new page gets a switch, a position and a width, and nothing is sent to the TV yet")

    # Showing, switching, moving.

    await call("switch", "turn_on", clock["switch"])
    assert state(clock["switch"]) == "on" and page_calls() == ["+1"], page_calls()
    card = tv.seen("POST", "cards")[-1]
    assert card["id"] == "herald_page_1" and card["web"]["url"] == CLOCK and card["announce"] is False, card
    style = card["style"]
    assert style["duration"] == 0 and style["sticky_cap"] == 0 and style["focus"] == "never", style
    assert style["placement"] == "bottom_right" and style["width"] == 30 and type(style["width"]) is int, style
    assert card["category"] == "system" and "wake" not in card and "title" not in card, card
    print("PASS a page is a silent card without an end that never takes the focus or wakes the TV")

    tv.calls.clear()
    await call("switch", "turn_on", weather["switch"])
    assert page_calls() == ["-1", "+2"], page_calls()
    assert state(clock["switch"]) == "off" and state(weather["switch"]) == "on"
    assert "herald_page_1" not in tv.cards and "herald_page_2" in tv.cards
    print("PASS a second page closes the first one before it opens")

    tv.calls.clear()
    await call("select", "select_option", weather["position"], option="top_left")
    await call("number", "set_value", weather["width"], value=45)
    assert page_calls() == ["+2", "+2"], page_calls()
    moved, resized = tv.seen("POST", "cards")
    assert moved["style"]["placement"] == "top_left" and moved["style"]["width"] == 30, moved
    assert resized["style"]["placement"] == "top_left" and resized["style"]["width"] == 45, resized
    tv.calls.clear()
    await call("number", "set_value", clock["width"], value=60)
    await call("select", "select_option", clock["position"], option="center")
    assert not page_calls() and state(clock["position"]) == "center" and float(state(clock["width"])) == 60
    print("PASS a new position or width updates the same card, and a page that is off only remembers it")

    tv.calls.clear()
    await call("switch", "turn_on", weather["switch"])
    assert state(weather["switch"]) == "on" and "-2" not in page_calls(), page_calls()
    await call("switch", "turn_off", weather["switch"])
    assert state(weather["switch"]) == "off" and page_calls()[-1] == "-2" and not tv.cards
    print("PASS turning a page off closes its card")

    # Closed on the TV.

    await call("switch", "turn_on", clock["switch"])
    tv.emit("card.ended", id="herald_page_1", reason="dismissed")
    await until(lambda: state(clock["switch"]) == "off")
    await call("switch", "turn_on", clock["switch"])
    tv.calls.clear()
    tv.events.append({"seq": len(tv.events) + 1, "time": 0, "type": "card.ended",
                      "id": "herald_page_1", "reason": "dismissed"})
    tv.emit("card.ended", id="other", reason="timeout")
    await until(lambda: ("GET", "cards/herald_page_1", None) in
                [(m, p, None) for m, p, _ in tv.calls])
    await hass.async_block_till_done()
    assert state(clock["switch"]) == "on" and not page_calls(), page_calls()
    print("PASS closing a page on the TV turns its switch off, and a report about an earlier card does not")

    # The TV restarts, then is away.

    tv.calls.clear()
    tv.cards.clear()
    tv.restart()
    await until(lambda: page_calls() == ["+1"])
    await hass.async_block_till_done()
    assert state(clock["switch"]) == "on" and tv.seen("POST", "cards")[-1]["style"]["width"] == 60
    print("PASS a page comes back after the TV restarted")

    port = tv.port
    await tv.close()
    await box().async_refresh()  # The regular check would take up to 30 seconds.
    assert state(clock["switch"]) == "unavailable"
    tv.cards.clear()
    tv.calls.clear()
    tv.restart()
    await tv.start(port)
    await until(lambda: state(clock["switch"]) == "on" and page_calls() == ["+1"], 40)
    print("PASS a page comes back after the TV was away")

    tv.broken[("DELETE", "cards/herald_page_1")] = (503, {"ok": False, "error": "TV is busy"})
    await call("switch", "turn_off", clock["switch"])
    assert state(clock["switch"]) == "off" and "herald_page_1" in tv.cards
    tv.broken.clear()
    box().pages._retry_at = 0
    tv.emit("card.ended", id="other", reason="timeout")
    await until(lambda: "herald_page_1" not in tv.cards)
    print("PASS a page the TV could not close yet is closed on the next try")

    # Home Assistant restarts.

    await call("switch", "turn_on", clock["switch"])
    tv.calls.clear()
    hass = await restart()
    await until(lambda: hass.states.get(clock["switch"]) is not None and state(clock["switch"]) != "unavailable")
    assert state(clock["switch"]) == "on" and state(clock["position"]) == "center", state(clock["switch"])
    assert not page_calls() and float(state(clock["width"])) == 60
    assert entities("Clock") == clock and entities("Weather map") == weather
    print("PASS after a Home Assistant restart an open page stays as it is")

    hass.states.async_set("sensor.fixture", "1")
    tv.calls.clear()
    tv.cards.clear()
    hass = await restart()
    await until(lambda: hass.states.get(clock["switch"]) is not None and state(clock["switch"]) == "off")
    assert not page_calls(), page_calls()
    print("PASS a page closed while Home Assistant was off stays closed")

    await call("switch", "turn_on", clock["switch"])
    tv.calls.clear()
    tv.cards.clear()
    tv.restart()
    hass = await restart()
    await until(lambda: hass.states.get(clock["switch"]) is not None and page_calls() == ["+1"])
    await hass.async_block_till_done()
    assert state(clock["switch"]) == "on"
    print("PASS a page comes back when the TV and Home Assistant both restarted")

    # What the TV or its license doesn't allow.

    await call("switch", "turn_off", clock["switch"])
    tv.calls.clear()
    message = pro.pro_required_message(box(), "pinned web pages")
    with patch.dict(box().data, pro=False):
        await refused("switch", "turn_on", clock["switch"], message)
    with patch.dict(box().data, webview_available=False):
        await refused("switch", "turn_on", clock["switch"], "")
    tv.flags["card_width_v1"] = False
    await box().async_refresh()
    await refused("switch", "turn_on", clock["switch"], pages.UPDATE_MESSAGE)
    tv.flags["card_width_v1"] = True
    await box().async_refresh()
    assert not page_calls() and state(clock["switch"]) == "off"
    print("PASS without Pro, without web support or with an old TV app the switch says why and stays off")

    tv.next[("POST", "cards")] = (200, {"ok": True, "id": "herald_page_1", "state": "skipped", "reason": "dnd"})
    await refused("switch", "turn_on", clock["switch"], "Do Not Disturb is on")
    assert state(clock["switch"]) == "off"
    tv.next[("POST", "cards")] = (400, {"ok": False, "error": "bad web url " + CLOCK})
    await refused("switch", "turn_on", clock["switch"], "Check its address")
    assert state(clock["switch"]) == "off"
    await call("switch", "turn_on", clock["switch"])
    tv.next[("POST", "cards")] = (400, {"ok": False, "error": "bad width"})
    tv.calls.clear()
    await refused("number", "set_value", clock["width"], "did not accept", value=50)
    assert state(clock["switch"]) == "off" and page_calls() == ["+1", "-1"], page_calls()
    await call("switch", "turn_on", clock["switch"])
    tv.next[("POST", "cards")] = (200, {"ok": True, "id": "herald_page_1", "state": "skipped", "reason": "privacy"})
    await refused("switch", "turn_on", clock["switch"], "Guest mode is on")
    assert state(clock["switch"]) == "off" and not tv.cards, tv.cards
    print("PASS a page the TV refuses turns off and says why, without its address")

    # Changing and removing.

    await call("switch", "turn_on", clock["switch"])
    tv.calls.clear()
    flow = await step("pages_edit", {"page": "1"})
    assert flow["step_id"] == "pages_change" and not flow["errors"], flow
    flow = await hass.config_entries.options.async_configure(
        flow["flow_id"], {"name": "Hall clock", "url": "https://example.com/hall?key=" + KEY})
    assert flow["type"] == "create_entry", flow
    await until(lambda: (hass.states.get(clock["switch"]) or None) is not None
                and hass.states.get(clock["switch"]).name.endswith("Hall clock"))
    await hass.async_block_till_done()
    assert entities("Hall clock") == clock and state(clock["switch"]) == "on"
    assert "Hall clock" in hass.states.get(clock["width"]).name, hass.states.get(clock["width"]).name
    assert page_calls() == ["+1"] and "/hall?" in tv.seen("POST", "cards")[-1]["web"]["url"], page_calls()
    print("PASS a page keeps its entities with a new name, and a new address goes to the TV")

    for name in ("Third", "Fourth"):
        await add(name, "https://example.com/" + name)
    full = await hass.config_entries.options.async_init(entry_id)
    for name in ("tv_settings", "pages"):
        full = await hass.config_entries.options.async_configure(full["flow_id"], {"next_step_id": name})
    assert full["menu_options"] == ["pages_edit", "pages_remove", "tv_settings"], full
    assert len(entry_options(hass, entry_id)) == 4
    print("PASS a TV holds four pages")

    # How many pages at once. The TV says so in its status.

    for reported, expected in ((None, 1), ("2", 1), (2.0, 1), (True, 1), (-1, 1), (0, 0), (1, 1), (2, 2), (3, 3), (9, 3)):
        with patch.dict(box().data, web_pages=reported):
            assert pages.limit(box()) == expected, reported
    assert "web_pages" not in box().data and pages.limit(box()) == 1

    async def reports(value):
        tv.flags["web_pages"] = value
        await box().async_refresh()

    third, fourth = entities("Third"), entities("Fourth")
    sets = (clock, weather, third, fourth)

    def on():
        return [n for n, page in enumerate(sets, 1) if state(page["switch"]) == "on"]

    assert on() == [1]
    await reports(2)
    tv.calls.clear()
    await call("switch", "turn_on", fourth["switch"])
    assert on() == [1, 4] and page_calls() == ["+4"], page_calls()
    await call("switch", "turn_on", weather["switch"])
    assert on() == [2, 4] and page_calls() == ["+4", "-1", "+2"], page_calls()
    await call("switch", "turn_on", third["switch"])
    assert on() == [2, 3] and page_calls()[3:] == ["-4", "+3"], page_calls()
    print("PASS a TV that keeps two pages gets two, and the one turned on first makes way for a third")

    await reports(1)
    tv.calls.clear()
    await box().pages.async_reconcile()
    await call("select", "select_option", weather["position"], option="left")
    assert on() == [2, 3] and page_calls() == ["+2"], page_calls()
    await reports(0)
    for page in (clock, weather):
        try:
            await call("switch", "turn_on", page["switch"])
        except HomeAssistantError as exc:
            assert exc.translation_key == "pages_unavailable" and "web pages now" in str(exc), str(exc)
        else:
            raise AssertionError("a page was turned on")
    assert on() == [2, 3] and page_calls() == ["+2"], page_calls()
    print("PASS a lower limit closes nothing by itself, and a TV that can't show pages now refuses a new one")

    await reports(1)
    await call("switch", "turn_on", clock["switch"])
    assert on() == [1] and page_calls()[1:] == ["-2", "-3", "+1"], page_calls()
    await reports(3)
    for page in (fourth, weather):
        await call("switch", "turn_on", page["switch"])

    async def both_restart(value):
        nonlocal hass
        tv.flags["web_pages"] = value
        tv.calls.clear()
        tv.cards.clear()
        tv.restart()
        hass = await restart()
        await until(lambda: hass.states.get(weather["switch"]) is not None and page_calls())
        await hass.async_block_till_done()

    await both_restart(3)
    assert on() == [1, 2, 4] and page_calls() == ["+1", "+4", "+2"], (on(), page_calls())
    await both_restart(2)
    assert on() == [2, 4] and page_calls() == ["-1", "+4", "+2"], (on(), page_calls())
    print("PASS after a restart the pages come back in the order they were turned on, within the limit")

    tv.flags["web_pages"] = 0
    tv.calls.clear()
    tv.cards.clear()
    tv.restart()
    await until(lambda: on() == [])
    assert "+" not in "".join(page_calls()), page_calls()
    del tv.flags["web_pages"]
    await box().async_refresh()
    await call("switch", "turn_on", fourth["switch"])
    await call("switch", "turn_on", clock["switch"])
    assert on() == [1] and page_calls()[-3:] == ["+4", "-4", "+1"], page_calls()
    print("PASS a TV that no longer reports a limit is back to one page")

    everything = json.dumps(await async_get_config_entry_diagnostics(
        hass, hass.config_entries.async_get_entry(entry_id)), default=str)
    everything += json.dumps([s.as_dict() for s in hass.states.async_all()], default=str)
    assert state(clock["switch"]) == "on" and KEY not in everything and "example.com" not in everything

    tv.calls.clear()
    before = set(entities().values())
    flow = await step("pages_remove", {"page": "1"})
    assert flow["type"] == "create_entry", flow
    await until(lambda: page_calls() == ["-1"])
    await hass.async_block_till_done()
    registry = er.async_get(hass)
    for entity_id in clock.values():
        assert registry.async_get(entity_id) is None and hass.states.get(entity_id) is None, entity_id
    assert len(entity_ids(hass, entry_id)) == 9, entity_ids(hass, entry_id)
    assert "herald_page_1" not in tv.cards
    print("PASS removing a page closes it and removes its three entities")

    await add("Clock", CLOCK)
    again = entities("Clock")
    assert state(again["switch"]) == "off" and state(again["position"]) == "bottom_right"
    await call("switch", "turn_on", again["switch"])
    assert tv.seen("POST", "cards")[-1]["id"] == "herald_page_1"
    tv.calls.clear()
    await hass.config_entries.async_remove(entry_id)
    await hass.async_block_till_done()
    assert "-1" in page_calls() and "herald_page_1" not in tv.cards, page_calls()
    print("PASS a new page starts with its own settings, and removing the TV closes its page")

    leaks = [line for line in logs.lines if KEY in line]
    assert len(logs.lines) > 100 and not leaks, (len(logs.lines), leaks[:3])
    # The harness sets Herald up from YAML, and the TV was away once.
    unexpected = [line for line in logs.errors
                  if "does not support YAML setup" not in line and "Error fetching herald data" not in line]
    assert not unexpected, unexpected[:3]
    print(f"PASS the page address is in no log line ({len(logs.lines)} checked), attribute or diagnostics")


def entry_options(hass, entry_id):
    return hass.config_entries.async_get_entry(entry_id).options["pages"]


def entity_ids(hass, entry_id):
    from homeassistant.helpers import entity_registry as er

    return [row.entity_id for row in er.async_entries_for_config_entry(er.async_get(hass), entry_id)
            if "_page_" in row.unique_id]


run(exercise, cast=True)
