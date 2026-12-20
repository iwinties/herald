"""Run the guide snippets verbatim except for each installation's notify ID."""

from pathlib import Path
import re
from unittest.mock import patch

import yaml
from homeassistant.helpers import entity_registry as er

from fake_herald import action, pair, run, until


async def exercise(hass, a, b, root):
    a.flags.update(a.policy(license="pro"), viewing_v1=True, viewing_mode="normal", tours_v1=True, panels_v1=True)
    b.flags.update(b.policy())
    east, west = await pair(hass, a), await pair(hass, b)
    box = east.runtime_data

    def examples(file, heading, entry):
        tv = next(e.entity_id for e in er.async_entries_for_config_entry(
            er.async_get(hass), entry.entry_id) if e.domain == "notify")
        doc = (Path(__file__).parents[2] / "docs" / (file + ".md")).read_text()
        section = re.split(r"^##+ ", doc.split(heading + "\n", 1)[1], maxsplit=1, flags=re.M)[0]
        for item in re.findall(r"^```yaml\n(.*?)\n```", section, re.M | re.S):
            example = yaml.safe_load(item)
            assert example["data"]["entity_id"] in ("notify.living_room_tv", "notify.living_room_herald")
            example["data"]["entity_id"] = tv
            yield example

    async def send(example):
        domain, service = example["action"].split(".")
        assert domain == "herald"
        result = await action(hass, service, **example["data"])
        assert len(result) == 1 and next(iter(result.values()))["ok"], result

    player = "media_player.movie_player"
    hass.states.async_set(player, "playing", {"media_title": "Sensitive title"})
    context, cinema, laundry = examples("HOME_ASSISTANT", "### Viewing modes", east)
    for step in (context, cinema, laundry):
        await send(step)
    signal, = a.seen("POST", "viewing/context")
    assert signal["playback"] == "playing" and signal["ttl_s"] == 60 and "Sensitive" not in repr(signal)
    assert a.viewing["selection"] == "cinema" and a.viewing["publisher"] == "self"
    card, = a.seen("POST", "cards")
    assert card["id"] == "laundry" and card["delivery"] == "on_pause" and card["wait_s"] == 120
    assert card["announce"] is False and not b.seen("GET", "viewing") and not b.seen("POST", "cards")
    print("PASS viewing guide publishes only playback, selects Cinema and sends the two-minute reminder")

    lamp = "light.movie"
    hass.states.async_set(lamp, "on")
    hass.config_entries.async_update_entry(east, options={"quick_controls": [lamp]})
    await until(lambda: a.chips)
    await box.quick_controls.async_wait_idle()
    panels = box.quick_controls.panels
    await panels.edit("save_as", panels.describe()["revision"], panel_id="movie", name="Movie")
    select, = examples("QUICK_CONTROLS", "## Saved panels", east)
    assert a.panels["active"] == "movie"
    await panels.edit("choose", panels.describe()["revision"], panel_id="default")
    assert a.panels["active"] == "default"
    await send(select)
    assert a.panels["active"] == "movie" and not b.seen("PUT", "panels/active")
    print("PASS saved panel guide selects only the named TV and confirms the Movie panel")

    feeds = ["camera.front_door", "camera.driveway", "camera.side"]
    for entity in feeds:
        hass.states.async_set(entity, "idle")
    await box.tours.save(0, [{"id": "watch_three", "name": "Perimeter", "mode": "rotate",
                              "feeds": feeds, "interval": 15, "preload": "next", "start": "minimized"}])
    start, = examples("CAMERAS", "## Saved camera tours", east)
    doorbell, = examples("CAMERAS", "## Frame a camera", west)
    with patch("homeassistant.components.camera.async_get_stream_source", return_value="rtsp://fixture.test/live"):
        await send(start)
        await send(doorbell)
    run_request, = a.seen("POST", "tours/run")
    assert len(run_request["monitor"]["streams"]) == 3 and not b.seen("POST", "tours/run")
    assert "camera.front_door" not in repr(run_request)
    visitor, = b.seen("POST", "cards")
    assert [button["id"] for button in visitor["buttons"]] == ["dismiss", "coming"]
    assert visitor["video"]["crop"] == {"x": 40, "y": 55, "zoom": 140}
    assert a.seen("POST", "cards") == [card]
    print("PASS tour guide binds three fresh streams and Free camera guide keeps Dismiss and Coming")


run(exercise)
