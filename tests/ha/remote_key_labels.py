"""The TV's Remote keys screen gets the names of what Home Assistant runs (PLAN-20261224-tile-pictures-graphs)."""

import asyncio

from fake_herald import pair, run, until

RED = {"id": "red", "name": "Red", "key_code": 183, "device": None, "device_name": None,
       "press": "event", "hold": "event", "double": "event", "keep_normal": False}
BLUE = {**RED, "id": "blue", "name": "Blue", "key_code": 186, "hold": "hud", "double": "none"}


async def exercise(hass, a, b, root):
    from custom_components.herald import remote_actions

    hass.states.async_set("light.den", "on", {"friendly_name": "Den"})
    hass.states.async_set("script.cameras", "off", {"friendly_name": "Cameras"})
    a.flags.update(remote_keys_v1=True, remote_key_labels_v1=True)
    a.remote_keys = [dict(RED), dict(BLUE)]
    entry = await pair(hass, a)
    box = entry.runtime_data

    def sent():
        return [body["labels"] for method, path, body in a.calls if (method, path) == ("PUT", "remote_keys/labels")]

    def options(red=None, blue=None, **more):
        bound = {key_id: {"key_code": code, "device": None, **slots}
                 for key_id, code, slots in (("red", 183, red), ("blue", 186, blue)) if slots}
        hass.config_entries.async_update_entry(entry, options={**entry.options, remote_actions.OPTION: bound, **more})

    async def quiet(count):
        await hass.async_block_till_done()
        await asyncio.sleep(0.3)
        assert len(sent()) == count, sent()

    # (1) A tile, an action and a Herald action.
    await until(lambda: box.remote_keys_ready and sent() == [{}])
    red = {"press": {"type": "tile", "entity_id": "light.den"},
           "hold": {"type": "action", "entity_id": "script.cameras"},
           "double": {"type": "herald", "action": "set_viewing_mode:cinema"}}
    options(red, quick_controls=["light.den"])
    want = {"red": {"press": "Tile: Den", "hold": "Cameras", "double": "Viewing mode: Cinema"}}
    await until(lambda: a.remote_key_labels == want)
    print("PASS a tile, an action and a Herald action are named on the TV")

    # (2) Only changes are sent.
    await hass.async_block_till_done()
    count = len(sent())
    options(red, quick_controls_title="Den")
    await quiet(count)
    options(red, quick_controls_overrides={"light.den": {"name": "Desk\nlamp " + "x" * 80}})
    await until(lambda: a.remote_key_labels["red"]["press"].startswith("Tile: Desk lamp xxx"))
    assert len(a.remote_key_labels["red"]["press"]) == 60
    options(red, quick_controls_overrides={})
    await until(lambda: a.remote_key_labels == want)
    print("PASS a renamed tile is sent again, on one line and at most 60 characters; the same names are not")

    # (3) Only gestures that Home Assistant runs, on the same button.
    gone = {"press": {"type": "action", "entity_id": "script.gone"}, "hold": {"type": "action", "entity_id": "script.cameras"}}
    options(red, gone)
    await until(lambda: a.remote_key_labels == {**want, "blue": {"press": "script.gone"}})
    options(None, gone)
    await until(lambda: a.remote_key_labels == {"blue": {"press": "script.gone"}})
    a.remote_keys[1]["key_code"] = 185
    a.emit("remote_keys.changed", revision=9)
    await until(lambda: a.remote_key_labels == {})
    a.remote_keys[1]["key_code"] = 186
    a.emit("remote_keys.changed", revision=10)
    await until(lambda: a.remote_key_labels == {"blue": {"press": "script.gone"}})
    print("PASS a removed action, a gesture the TV runs itself and a relearned button have no label")

    # (4) A failed request is tried again with the next change.
    a.next["PUT", "remote_keys/labels"] = (500, {"ok": False, "error": "store failed"})
    options(red)
    await until(lambda: box.remote_labels_sent is None)
    assert a.remote_key_labels == {"blue": {"press": "script.gone"}}
    a.emit("remote_keys.changed", revision=11)
    await until(lambda: a.remote_key_labels == want)
    print("PASS labels the TV could not save are sent with the next change")

    # (5) An older app gets nothing. After its update, or after a restart, it gets them all.
    await hass.async_block_till_done()
    a.flags.pop("remote_key_labels_v1")
    a.remote_key_labels = {}
    a.restart()
    await until(lambda: "remote_key_labels_v1" not in box.data)
    count = len(sent())
    options({"press": red["press"]})
    await quiet(count)
    a.flags["remote_key_labels_v1"] = True
    a.restart()
    await until(lambda: a.remote_key_labels == {"red": {"press": "Tile: Den"}})
    print("PASS an older TV app is left alone, and gets the labels once it is updated")


if __name__ == "__main__":
    run(exercise)
