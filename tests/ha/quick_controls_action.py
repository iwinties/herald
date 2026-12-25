"""herald.set_quick_controls writes the Configure → Quick Controls settings and restyles the TV."""

import asyncio
import re
import sys
from pathlib import Path

import yaml
from fake_herald import action, pair, run, until
from homeassistant.exceptions import ServiceValidationError

LIGHTS = ["light.den", "light.porch"]
START = {
    "quick_controls": LIGHTS,
    "quick_controls_appearance": "quick_control",
    "quick_controls_position": "bottom_left",
    "quick_controls_layout": "grid",
    "quick_controls_dock": "panel",
    "quick_controls_title": "Den",
}


async def exercise(hass, a, b, root):
    from custom_components.herald import quick_controls as qc
    from homeassistant.helpers import entity_registry as er
    from homeassistant.setup import async_setup_component
    import voluptuous as vol  # after Home Assistant, which installs its validation module on import

    for entity_id in LIGHTS:
        hass.states.async_set(entity_id, "on", {"friendly_name": entity_id.split(".")[1].title(), "brightness": 128,
                                                "supported_color_modes": ["brightness"], "color_mode": "brightness"})
    east, west = await pair(hass, a), await pair(hass, b)
    ids = [qc.chip_id_for(entity_id) for entity_id in LIGHTS]
    for entry, tv in ((east, a), (west, b)):
        hass.config_entries.async_update_entry(entry, options=dict(START))
        await until(lambda tv=tv: all(i in tv.chips and tv.chips[i].get("variant") == "quick_control" for i in ids))
    x = east.runtime_data
    east_id, west_id = x.device_id, west.runtime_data.device_id

    async def call(target, **fields):
        data = dict(fields) if target is None else {"device_id": target, **fields}
        return await action(hass, "set_quick_controls", **data)

    # (1) One field on one TV. The TV has the new shape when the action returns.
    reply = (await call(east_id, appearance="square"))[east_id]
    assert reply == {"ok": True, "stage": "request", "status": 200, "changed": ["quick_controls_appearance"], "error": None}, reply
    assert [a.chips[i]["variant"] for i in ids] == ["square", "square"], a.chips
    assert dict(east.options) == {**START, "quick_controls_appearance": "square"}, east.options
    assert dict(west.options) == START and all(b.chips[i]["variant"] == "quick_control" for i in ids)
    print("PASS one field changes one TV, keeps the other settings and is on the TV when the action returns")

    # (2) Every field at once, normalized like the options screen.
    reply = (await call(east_id, dock="none", layout="row", title=" Movie night ", show_clock=True, look="pit-lane",
                        on_color="Amber", dock_color="#112233", dock_opacity=42, transition="fade", grid_rows="even", position="bottom"))[east_id]
    assert reply["ok"] and len(reply["changed"]) == 11, reply
    stored = {key[len("quick_controls_"):]: value for key, value in east.options.items() if key != "quick_controls"}
    assert stored == {"appearance": "square", "position": "bottom", "layout": "row", "dock": "none", "title": "Movie night",
                      "show_clock": True, "look": "pit-lane", "on_color": "amber", "dock_color": "#112233",
                      "dock_opacity": 40, "transition": "fade", "grid_rows": "even"}, stored
    assert east.options["quick_controls"] == LIGHTS
    assert [a.chips[i]["position"] for i in ids] == ["bottom", "bottom"], a.chips
    assert (await call(east_id, dock_opacity="88", on_color="#80ff0000"))[east_id]["ok"]
    assert (east.options["quick_controls_dock_opacity"], east.options["quick_controls_on_color"]) == (90, "#80FF0000")
    print("PASS all fields are stored the way Configure stores them")

    # (3) The values that clear a setting.
    reply = (await call(east_id, look="inherit", title="", dock_opacity="auto", dock_color="auto", on_color="auto"))[east_id]
    assert reply["ok"], reply
    assert (east.options["quick_controls_look"], east.options["quick_controls_title"],
            east.options["quick_controls_dock_color"], east.options["quick_controls_on_color"]) == ("", "", "", "auto")
    assert "quick_controls_dock_opacity" not in east.options
    print("PASS inherit, an empty title and auto clear their settings")

    # (4) A repeat changes nothing and writes nothing.
    before = east.modified_at
    reply = (await call(east_id, look="inherit", title="", dock_opacity="auto"))[east_id]
    assert reply == {"ok": True, "stage": "request", "status": 200, "changed": [], "error": None}, reply
    assert east.modified_at == before
    print("PASS a call that changes nothing does not write the entry")

    # (5) No target reaches every paired TV.
    replies = await call(None, appearance="icon")
    assert set(replies) == {east_id, west_id} and all(r["ok"] for r in replies.values()), replies
    assert all(tv.chips[i]["variant"] == "icon" for tv in (a, b) for i in ids)
    print("PASS no target changes every paired TV")

    # The script in docs/QUICK_CONTROLS.md runs as written, addressed by the TV's notify entity.
    text = (Path(__file__).parents[2] / "docs/QUICK_CONTROLS.md").read_text()
    [example] = [block for block in re.findall(r"^```yaml\n(.*?)\n```", text, re.M | re.S) if "herald.set_quick_controls" in block]
    tv = next(row.entity_id for row in er.async_entries_for_config_entry(er.async_get(hass), east.entry_id)
              if row.domain == "notify")
    assert "notify.living_room_tv" in example
    scripts = yaml.safe_load(example.replace("notify.living_room_tv", tv))
    path = Path(hass.config.config_dir) / "configuration.yaml"
    config = (yaml.safe_load(path.read_text()) if path.exists() else {}) or {}
    config.update(script=scripts)
    path.write_text(yaml.safe_dump(config))
    if "script" in hass.config.components:
        await hass.services.async_call("script", "reload", blocking=True)
    else:
        assert await async_setup_component(hass, "script", {"script": scripts})
    await hass.async_block_till_done()
    await hass.services.async_call("script", "movie_panel", {"movie": True}, blocking=True)
    shown = {key: east.options[f"quick_controls_{key}"] for key in ("appearance", "position", "layout", "dock")}
    assert shown == {"appearance": "icon", "position": "bottom", "layout": "row", "dock": "none"}, shown
    await hass.services.async_call("script", "movie_panel", {"movie": False}, blocking=True)
    shown = {key: east.options[f"quick_controls_{key}"] for key in ("appearance", "position", "layout", "dock", "title")}
    assert shown == {"appearance": "quick_control", "position": "bottom_right", "layout": "grid", "dock": "panel",
                     "title": "Living Room"}, shown
    assert all(a.chips[i]["variant"] == "quick_control" and a.chips[i]["position"] == "bottom_right" for i in ids)
    assert west.options["quick_controls_appearance"] == "icon"
    print("PASS the documented script switches one TV's panel both ways")

    # (6) Refusals leave the settings alone.
    kept = dict(east.options)
    for fields, text in (({}, "choose at least one Quick Controls setting"),
                         ({"title": "two\nlines"}, "title must be one line"),
                         ({"on_color": "nope"}, "on_color must be"),
                         ({"dock_color": "nope"}, "dock_color must be")):
        reply = (await call(east_id, **fields))[east_id]
        assert not reply["ok"] and reply["stage"] == "prepare" and text in reply["error"], reply
    for fields in ({"appearance": "round"}, {"position": "middle"}, {"layout": "pile"}, {"dock": "glass"},
                   {"transition": "spin"}, {"grid_rows": "odd"}, {"title": "x" * 41}, {"dock_opacity": 101}, {"show_clock": "yes"}):
        try:
            await call(east_id, **fields)
        except (vol.Invalid, ServiceValidationError):
            pass
        else:
            raise AssertionError(fields)
    assert dict(east.options) == kept
    print("PASS an empty call and invalid values are refused without a change")

    # A TV app that doesn't know the rows of a grid never gets them, and does once it is updated.
    def rows():
        return [body["display"]["chip_grid_rows"] for body in b.seen("PUT", "settings") if "chip_grid_rows" in body.get("display", {})]

    b.flags["chip_grid_rows_v1"] = False
    await west.runtime_data.async_refresh()
    reply = (await call(west_id, grid_rows="even"))[west_id]
    assert reply["ok"] and west.options["quick_controls_grid_rows"] == "even" and not rows(), (reply, rows())
    refused = await action(hass, "set_display", device_id=west_id, chip_grid_rows={"top": "even"})
    assert not refused[west_id]["ok"] and "update the TV app" in refused[west_id]["error"], refused
    b.flags["chip_grid_rows_v1"] = True
    await west.runtime_data.async_refresh()
    await west.runtime_data.quick_controls.async_sync_all(force=True)
    assert rows() == [{"bottom_left": "even"}], rows()
    assert (await call(west_id, grid_rows="staggered"))[west_id]["ok"]
    assert "bottom_left" not in b.settings["display"]["chip_grid_rows"], b.settings["display"]
    print("PASS grid rows reach only a TV app that knows them, and staggered clears them")

    # (7) Pro only.
    a.flags["pro"] = False
    a.flags["edition"] = "remote_shortcut"
    await x.async_refresh()
    reply = (await call(east_id, appearance="square"))[east_id]
    assert not reply["ok"] and reply["status"] == 402 and reply["stage"] == "prepare", reply
    assert "Herald Pro required for Quick Controls automation" in reply["error"], reply
    assert dict(east.options) == kept
    assert (await call(west_id, appearance="square"))[west_id]["ok"]
    print("PASS a Free TV refuses with the Pro message and keeps its settings")

    # (8) Pro must be known: a TV whose status has no answer yet is refused as well.
    y = west.runtime_data
    y.data = {key: value for key, value in y.data.items() if key != "pro"}
    kept_west = dict(west.options)
    reply = (await call(west_id, appearance="icon"))[west_id]
    assert not reply["ok"] and reply["status"] == 402 and reply["stage"] == "prepare", reply
    assert dict(west.options) == kept_west
    await y.async_refresh()
    assert y.data["pro"] is True
    print("PASS a TV without a known Pro status refuses the action")

    # (9) A TV that can't take the new panel reports it, and the next reconnect sends it again.
    for chip_id in ids:
        b.next["PUT", f"chips/{chip_id}"] = (503, {"ok": False, "error": "busy"})
    reply = (await call(west_id, appearance="icon"))[west_id]
    assert not reply["ok"] and reply["stage"] == "request" and reply["status"] == 503, reply
    assert reply["changed"] == ["quick_controls_appearance"] and "did not take" in reply["error"], reply
    assert west.options["quick_controls_appearance"] == "icon"
    assert y.quick_controls.has_dirty()
    await y.quick_controls.async_retry_dirty()
    assert all(b.chips[i]["variant"] == "icon" for i in ids) and not y.quick_controls.has_dirty(), b.chips
    reply = (await call(west_id, appearance="square"))[west_id]
    assert reply["ok"] and all(b.chips[i]["variant"] == "square" for i in ids), reply
    print("PASS an action the TV could not take returns ok: false instead of success")

    # (10) The same call again after a failed delivery changes no option, but the TV still needs the panel:
    # it is sent again, and the reply stays 503 until the TV has it.
    for chip_id in ids:
        b.broken["PUT", f"chips/{chip_id}"] = (503, {"ok": False, "error": "busy"})
    reply = (await call(west_id, appearance="icon"))[west_id]
    assert not reply["ok"] and reply["status"] == 503 and reply["changed"] == ["quick_controls_appearance"], reply
    tried = len(b.seen("PUT", f"chips/{ids[0]}"))
    reply = (await call(west_id, appearance="icon"))[west_id]
    assert not reply["ok"] and reply["stage"] == "request" and reply["status"] == 503, reply
    assert reply["changed"] == [] and "did not take" in reply["error"], reply
    assert len(b.seen("PUT", f"chips/{ids[0]}")) > tried, "the repeated call must try the TV again"
    assert y.quick_controls.has_dirty() and all(b.chips[i]["variant"] == "square" for i in ids), b.chips
    b.broken.clear()
    reply = (await call(west_id, appearance="icon"))[west_id]
    assert reply == {"ok": True, "stage": "request", "status": 200, "changed": [], "error": None}, reply
    assert all(b.chips[i]["variant"] == "icon" for i in ids) and not y.quick_controls.has_dirty(), b.chips
    print("PASS repeating a call the TV could not take sends the panel again and answers 503 until it arrives")

    # (11) Overlapping identical calls while delivery is failing both report 503 (never 200 on the second call).
    for chip_id in ids:
        b.broken["PUT", f"chips/{chip_id}"] = (503, {"ok": False, "error": "busy"})
    b.delays["PUT", f"chips/{ids[0]}"] = 0.25
    try:
        r1, r2 = await asyncio.gather(
            call(west_id, appearance="square"),
            call(west_id, appearance="square"),
        )
        assert not r1[west_id]["ok"] and r1[west_id]["status"] == 503, r1
        assert not r2[west_id]["ok"] and r2[west_id]["status"] == 503, r2
        assert y.quick_controls.has_dirty() and all(b.chips[i]["variant"] == "icon" for i in ids), b.chips
    finally:
        b.delays.pop(("PUT", f"chips/{ids[0]}"), None)
        b.broken.clear()
    reply = (await call(west_id, appearance="square"))[west_id]
    assert reply["ok"] and all(b.chips[i]["variant"] == "square" for i in ids), reply
    print("PASS overlapping identical calls during a failed delivery both return 503")

    # (12) Persistent 400, 409 and 429 refusals keep dirty state so both first and repeated calls return 503.
    for code, target_app in ((400, "icon"), (409, "square"), (429, "icon")):
        for chip_id in ids:
            b.broken["PUT", f"chips/{chip_id}"] = (code, {"ok": False, "error": f"refused {code}"})
        first = (await call(west_id, appearance=target_app))[west_id]
        assert not first["ok"] and first["status"] == 503, (code, first)
        assert y.quick_controls.has_dirty(), code
        tried = len(b.seen("PUT", f"chips/{ids[0]}"))
        again = (await call(west_id, appearance=target_app))[west_id]
        assert not again["ok"] and again["status"] == 503, (code, again)
        assert len(b.seen("PUT", f"chips/{ids[0]}")) > tried, (code, "repeated call must retry the TV")
        b.broken.clear()
        ok = (await call(west_id, appearance=target_app))[west_id]
        assert ok["ok"] and not y.quick_controls.has_dirty(), (code, ok)
    print("PASS persistent 400, 409 and 429 chip refusals return 503 and retry on repeat")


if __name__ == "__main__":
    run(exercise)
    sys.stdout.flush()
    sys.stderr.flush()
