"""Pictures on Quick Controls tiles, with Pro and as Free previews (PLAN-20261224-tile-pictures-graphs)."""

import asyncio
from io import BytesIO
import logging
import sys
from types import SimpleNamespace
from unittest.mock import patch

from aiohttp import web
from PIL import Image

from fake_herald import pair, run, until

TILES = ["media_player.den", "light.den", "sensor.temp", "switch.fan", "person.sam"]


def image(color=(200, 60, 40), size=(64, 48), kind="JPEG", mode="RGB", **save):
    out = BytesIO()
    Image.new(mode, size, color).save(out, kind, **save)
    return out.getvalue()


def rules(tm):
    good = tm.normalize_picture
    assert good({"source": "entity"}) == {"source": "entity", "fit": "icon"}
    assert good({"source": "entity", "fit": "background", "shape": "square", "extra": 1}) == {
        "source": "entity", "fit": "background", "shape": "square"}
    assert good({"source": "camera", "camera": "camera.door"})["camera"] == "camera.door"
    assert good({"source": "url", "url": "https://example.com/a.png"})["url"] == "https://example.com/a.png"
    for bad in (
        None, "entity", {}, {"source": "file"}, {"source": "entity", "fit": "cover"},
        {"source": "entity", "shape": "star"}, {"source": "camera"}, {"source": "camera", "camera": "light.den"},
        {"source": "camera", "camera": "camera.Bad Name"}, {"source": "url"}, {"source": "url", "url": 5},
        {"source": "url", "url": "ftp://example.com/a.png"}, {"source": "url", "url": "/local/a.png"},
        {"source": "url", "url": "http://me:secret@example.com/a.png"}, {"source": "url", "url": "http://"},
        {"source": "url", "url": "http://example.com/" + "a" * 1024},
    ):
        assert good(bad) is None, bad
    assert [tm.normalize_graph(v) for v in ("1h", "6h", "24h", "7d", "2h", None, 24, ["1h"])] == [
        "1h", "6h", "24h", "7d", None, None, None, None]
    print("PASS a saved picture or graph is kept only when every part of it is valid")

    def opened(content):
        with Image.open(BytesIO(content)) as shrunk:
            return shrunk.format, shrunk.size

    assert opened(tm.shrink(image(size=(4000, 3000)))) == ("JPEG", (640, 480))
    assert opened(tm.shrink(image(size=(100, 50)))) == ("JPEG", (100, 50))
    clear = Image.new("RGBA", (900, 900), (0, 0, 0, 0))
    clear.paste((255, 0, 0, 255), (0, 0, 300, 300))
    out = BytesIO()
    clear.save(out, "PNG")
    assert opened(tm.shrink(out.getvalue())) == ("PNG", (640, 640))
    assert opened(tm.shrink(image((1, 2, 3, 255), kind="PNG", mode="RGBA"))) == ("JPEG", (64, 48))
    sideways = Image.Exif()
    sideways[274] = 6
    assert opened(tm.shrink(image(size=(80, 40), exif=sideways))) == ("JPEG", (40, 80))
    frames = [Image.new("RGB", (20, 20), c) for c in ("red", "blue")]
    out = BytesIO()
    frames[0].save(out, "GIF", save_all=True, append_images=frames[1:])
    assert opened(tm.shrink(out.getvalue()))[1] == (20, 20)
    assert tm.shrink(b"not a picture") is None and tm.shrink(b"") is None
    with patch.object(tm, "MAX_PIXELS", 1000):
        assert tm.shrink(image()) is None
    with patch.dict(sys.modules, {"PIL": None}):
        assert tm.shrink(b"as it came") == b"as it came"
        assert tm.shrink(b"x" * (tm.MAX_IMAGE + 1)) is None
    print("PASS pictures are turned upright and shrunk to 640 pixels; broken or huge ones are refused")

    n = tm.bucket
    assert n([(0, 0), (1, 5), (2, 10), (3, 5)], 0, 4, 4) == [0, 500, 1000, 500]
    assert n([(-5, 1), (2, 3)], 0, 4, 4) == [0, 0, 1000, 1000]
    assert n([(1, 1), (3, 3)], 0, 4, 4) == [None, 0, 0, 1000]
    assert n([(0, 1), (1, None), (3, 2)], 0, 4, 4) == [0, None, None, 1000]
    assert n([(0, 1), (3, 2)], 0, 4, 4, carry=False) == [0, None, None, 1000]
    assert n([(0, 7), (1, 7)], 0, 4, 4) == [500, 500, 500, 500]
    assert n([(0, 0), (0.5, 2), (1, 3)], 0, 2, 2) == [0, 1000]
    assert n([(4, 1), (4, 1)], 0, 4, 4) is None and n([], 0, 4, 4) is None and n([(0, 1)], 4, 4, 4) is None
    assert len(n([(0, 1), (100, 2)], 0, 100)) == tm.POINTS == 48
    print("PASS readings become 48 points from 0 to 1000, with gaps where a sensor had no value")


async def during_a_panel_change(hass, tv, shots):
    """A picture that arrives while the TV changes panels is on the new panel's tile."""
    tv.flags.update(tv.policy(license="pro"), panels_v1=True, viewing_v1=True, viewing_mode="normal")
    entry = await pair(hass, tv)
    box = entry.runtime_data
    quick, media = box.quick_controls, box.tile_media
    hass.config_entries.async_update_entry(entry, options={
        **entry.options, "quick_controls": ["light.den"],
        "quick_controls_overrides": {"light.den": {"picture": {"source": "camera", "camera": "camera.door"}}}})

    def shown():
        return (tv.chips.get(quick._chip_id("light.den")) or {}).get("picture", {}).get("key")

    async def edit(operation, **fields):
        return await quick.panels.edit(operation, quick.panels.describe()["revision"], **fields)

    await until(shown)
    await edit("connect")
    await edit("duplicate", source="default", panel_id="other", name="Other")
    wire, held, go = box.request, asyncio.Event(), asyncio.Event()

    async def request(method, path, *args, **kwargs):
        if path == "panels/active":
            held.set()
            await go.wait()
        return await wire(method, path, *args, **kwargs)

    before = shown()
    with patch.object(box, "request", request):
        change = asyncio.create_task(edit("choose", panel_id="other"))
        await asyncio.wait_for(held.wait(), timeout=20)
        shots["camera.door"] = image((250, 1, 1))
        media.refresh()
        tile = media._tiles["light.den"]
        await until(lambda: tile.key != before and tile.task.done())
        go.set()
        await change
    await until(lambda: shown() == tile.key, timeout=10)
    await hass.config_entries.async_remove(entry.entry_id)
    print("PASS a picture that arrives during a panel change is on the new panel")


async def exercise(hass, a, b, root):
    from homeassistant.exceptions import HomeAssistantError

    from custom_components.herald import tile_media as tm

    rules(tm)

    # A web server for the pictures, with its own count of requests.
    asked, pictures = [], {"art1": image((10, 90, 200)), "art2": image((90, 200, 10)), "web": image((5, 5, 5)),
                           "art3": image((200, 10, 200)), "art4": image((10, 200, 200)),
                           "sam": image((250, 250, 0)), "broken": b"no picture"}

    async def serve(request):
        name = request.match_info["name"]
        asked.append(name)
        during.pop(name, lambda: None)()
        if name == "moved":
            raise web.HTTPFound("/web")
        if name not in pictures:
            raise web.HTTPNotFound
        return web.Response(body=pictures[name], content_type="image/jpeg")

    during = {}  # what happens while a picture is on its way
    app = web.Application()
    app.router.add_get("/{name}", serve)
    runner = web.AppRunner(app)
    await runner.setup()
    site = web.TCPSite(runner, "127.0.0.1", 0)
    await site.start()
    base = f"http://127.0.0.1:{site._server.sockets[0].getsockname()[1]}/"

    logs = []
    handler = logging.Handler()
    handler.emit = lambda record: logs.append(record.getMessage())
    logger = logging.getLogger(tm.__name__)
    logger.addHandler(handler)
    logger.setLevel(logging.DEBUG)

    shots = {"camera.door": image((1, 200, 1))}
    snapped = []

    async def snapshot(_hass, entity_id, **_kw):
        snapped.append(entity_id)
        if entity_id not in shots:
            raise HomeAssistantError("camera is off")
        return SimpleNamespace(content=shots[entity_id])

    def art(name):
        hass.states.async_set("media_player.den", "playing", {
            "friendly_name": "Den", **({"entity_picture": base + name} if name else {})})

    art("art1")
    hass.states.async_set("light.den", "on", {"friendly_name": "Lamp"})
    hass.states.async_set("sensor.temp", "20.5", {"friendly_name": "Temperature", "unit_of_measurement": "°C"})
    hass.states.async_set("switch.fan", "off", {"friendly_name": "Fan"})
    hass.states.async_set("person.sam", "home", {"friendly_name": "Sam", "entity_picture": base + "sam"})
    entry = await pair(hass, a)
    box = entry.runtime_data
    quick, media = box.quick_controls, box.tile_media

    def chip(entity_id):
        return a.chips.get(quick._chip_id(entity_id)) or {}

    def uploads():
        return [path for method, path, _ in a.calls if method == "PUT" and path.startswith("images/tile-")]

    async def idle():
        await hass.async_block_till_done()
        await until(lambda: all(t.task is None or t.task.done() for t in media._tiles.values()))
        await hass.async_block_till_done()

    def options(overrides, tiles=TILES, **more):
        hass.config_entries.async_update_entry(entry, options={
            **entry.options, "quick_controls": list(tiles), "quick_controls_overrides": overrides, **more})

    with patch.object(tm.camera, "async_get_image", snapshot):
        # (1) Every source reaches the TV, and the tile keeps the rest of what it shows.
        overrides = {
            "media_player.den": {"picture": {"source": "entity", "fit": "background"}},
            "light.den": {"picture": {"source": "camera", "camera": "camera.door", "shape": "square"}},
            "switch.fan": {"picture": {"source": "url", "url": base + "web"}},
            "person.sam": {"picture": {"source": "entity"}},
            "sensor.temp": {"graph": "1h"},
        }
        options(overrides, quick_controls_appearance="quick_control")
        await until(lambda: all(chip(e).get("picture") for e in overrides if e != "sensor.temp"))
        await idle()
        assert chip("media_player.den")["picture"]["fit"] == "background"
        assert chip("media_player.den")["tile_size"] == "medium", chip("media_player.den")
        assert chip("light.den")["picture"]["shape"] == "square", chip("light.den")
        assert chip("light.den")["tile_size"] == "compact", chip("light.den")
        assert chip("switch.fan")["picture"] == {"key": media._tiles["switch.fan"].key, "fit": "icon", "shape": "rounded"}
        assert chip("person.sam")["picture"]["shape"] == "circle"
        assert chip("light.den")["button"]["id"] == "toggle" and chip("light.den")["text"] == "Lamp"
        assert len(uploads()) == len(set(uploads())) == 4, uploads()
        for path in uploads():
            Image.open(BytesIO(a.images[path.split("/")[1]])).verify()
        assert "graph" not in chip("sensor.temp") and "picture" not in chip("sensor.temp")
        print("PASS artwork, a camera, a web image and a person's picture reach the TV; no Recorder means no graph")

        # (2) New artwork gets the other key, back and forth.
        first = chip("media_player.den")["picture"]["key"]
        assert first.endswith("-a"), first
        art("art2")
        await until(lambda: chip("media_player.den")["picture"]["key"] == first[:-1] + "b")
        await idle()
        art("art1")
        await until(lambda: chip("media_player.den")["picture"]["key"] == first)
        await idle()
        print("PASS each new artwork uses the tile's other key, so the TV never shows an old one")

        # (2b) Artwork that changes while the last one is on its way. The TV is told of each, so it never keeps the old one.
        den = f"chips/{quick._chip_id('media_player.den')}"

        def newest(name):
            shown = chip("media_player.den").get("picture")
            return shown and a.images[shown["key"]] == tm.shrink(pictures[name])

        told = len(a.seen("PUT", den))
        during.update(art2=lambda: art("art3"), art3=lambda: art("art4"))
        art("art2")
        await until(lambda: asked[-1] == "art4")
        await idle()
        assert [body["picture"]["key"][-1] for body in a.seen("PUT", den)[told:]] == ["b", "a", "b"] and newest("art4"), asked
        art("art1")
        await until(lambda: newest("art1"))
        await idle()
        print("PASS artwork that changes again and again while it is on its way reaches the tile")

        # (3) While the HUD is closed nothing is fetched; opening it and each minute refresh what is due.
        count, seen, sent = len(asked), len(snapped), len(uploads())
        box.data["hud_open"] = False
        media._tick(None)
        await idle()
        assert (len(asked), len(snapped)) == (count, seen)
        a.emit("hud", open=True)
        await until(lambda: len(snapped) == seen + 1)
        await idle()
        media._tick(None)
        await until(lambda: len(snapped) == seen + 2)
        await idle()
        assert len(asked) == count and len(uploads()) == sent, "an unchanged picture was sent again"
        shots["camera.door"] = image((1, 1, 250))
        media._tick(None)
        await until(lambda: chip("light.den")["picture"]["key"].endswith("-b"))
        await idle()
        media._tiles["switch.fan"].picture_at -= tm.URL_EVERY
        media._tick(None)
        await until(lambda: len(asked) == count + 1)
        await idle()
        assert asked[-1] == "web" and len(uploads()) == sent + 1
        print("PASS a camera refreshes each minute and a web image every 15, only while the panel is open")

        # (3b) Artwork that keeps changing while the HUD is closed is not fetched each time. The HUD opens on the newest.
        a.emit("hud", open=False)
        await until(lambda: box.data["hud_open"] is False)
        with patch.object(tm, "CLOSED_EVERY", 300, create=True):  # nothing here waits for it
            count = len(asked)
            art("art2")
            await until(lambda: newest("art2"))  # the first change goes out at once
            await idle()
            for name in ("art3", "art4", "art3", "art4"):
                art(name)
                await asyncio.sleep(0.05)
                await idle()
            assert asked[count:] == ["art2"], asked[count:]
            told = len(a.seen("PUT", den))
            a.emit("hud", open=True)
            await until(lambda: newest("art4"))
            await idle()
            assert asked[count:] == ["art2", "art4"] and len(a.seen("PUT", den)) == told + 1, asked[count:]
            for name in ("art3", "art1"):
                art(name)
                await until(lambda: newest(name))
                await idle()
        print("PASS artwork that keeps changing behind a closed HUD waits, and the HUD opens on the newest one")

        # (4) A picture the TV dropped is sent again.
        key = media._tiles["person.sam"].key
        a.images.pop(key)
        media.refresh()
        await until(lambda: chip("person.sam")["picture"]["key"] == key[:-1] + "b")
        await idle()
        assert key[:-1] + "b" in a.images
        print("PASS a picture the TV no longer has is sent again")

        # (5) What fails: the camera keeps its last snapshot, artwork that is gone gives the icon back.
        key = chip("light.den")["picture"]["key"]
        good = shots.pop("camera.door")
        media._tick(None)
        await idle()
        assert chip("light.den")["picture"]["key"] == key
        shots["camera.door"] = good
        art(None)
        await until(lambda: "picture" not in chip("media_player.den"))
        await idle()
        for name in ("broken", "missing", "moved"):
            hass.states.async_set("person.sam", "home", {"friendly_name": "Sam", "entity_picture": base + name})
            await until(lambda: "picture" not in chip("person.sam") and asked[-1] == name)
            await idle()
        assert not any(base in line or "127.0.0.1" in line for line in logs) and logs, logs
        art("art1")
        hass.states.async_set("person.sam", "home", {"friendly_name": "Sam", "entity_picture": base + "sam"})
        await until(lambda: chip("person.sam").get("picture") and chip("media_player.den").get("picture"))
        await idle()
        print("PASS a failing camera keeps its snapshot, other failures show the icon, and no log line has the address")

        # (6) After a restart the first upload does not reuse the key the TV shows now.
        shown = chip("media_player.den")["picture"]["key"]
        assert await hass.config_entries.async_reload(entry.entry_id)
        box = entry.runtime_data
        quick, media = box.quick_controls, box.tile_media
        await until(lambda: chip("media_player.den").get("picture", {}).get("key") not in (None, shown))
        await idle()
        assert chip("media_player.den")["picture"]["key"][:-1] == shown[:-1]
        print("PASS after a restart a tile's first picture uses the key the TV is not showing")

        # (7) On Free the tile stays, with a Pro badge; nothing is fetched or sent.
        a.flags["pro"] = False
        await box.async_refresh()
        await until(lambda: chip("light.den").get("badge") == "Pro" and chip("sensor.temp").get("badge") == "Pro")
        await idle()
        assert not any(row.get("picture") or row.get("graph") for row in a.chips.values()), a.chips
        assert chip("light.den")["button"]["id"] == "toggle"
        toggled = []

        async def toggle(call):
            toggled.append(dict(call.data))

        hass.services.async_register("homeassistant", "toggle", toggle)
        a.emit("chip.button", id=quick._chip_id("light.den"), button="toggle")
        await until(lambda: toggled == [{"entity_id": "light.den"}])
        count, seen, sent = len(asked), len(snapped), len(uploads())
        art("art2")
        media.refresh()
        await idle()
        assert (len(asked), len(snapped), len(uploads())) == (count, seen, sent)
        print("PASS on Free the tile works as before with a Pro badge, and no picture is fetched")

        # (8) An older TV app gets neither the fields nor the badge. Updating it starts it again.
        for flag in (tm.PICTURE_FLAG, tm.GRAPH_FLAG):
            a.flags[flag] = False
        a.restart()
        await until(lambda: chip("light.den") and "badge" not in chip("light.den") and "badge" not in chip("sensor.temp"))
        assert quick._entities == TILES[:3]
        a.flags["pro"] = True
        await box.async_refresh()
        await until(lambda: quick._entities == TILES)
        await idle()
        assert not any(row.get("picture") or row.get("graph") for row in a.chips.values()), a.chips
        assert (len(asked), len(snapped), len(uploads())) == (count, seen, sent)
        for flag in (tm.PICTURE_FLAG, tm.GRAPH_FLAG):
            a.flags[flag] = True
        a.restart()
        await until(lambda: all(chip(e).get("picture") for e in overrides if e != "sensor.temp"))
        await idle()
        print("PASS a TV app without the feature gets plain tiles, and the pictures as soon as it is updated")
        print("PASS every tile returns when a status check finds Pro on the TV")
        await during_a_panel_change(hass, b, shots)
    logger.removeHandler(handler)
    await runner.cleanup()


if __name__ == "__main__":
    run(exercise)
