"""Exercise the published Frigate zone automation against two fake TVs."""
from pathlib import Path
from unittest.mock import patch

import yaml
from homeassistant.helpers import entity_registry as er
from homeassistant.setup import async_setup_component

from fake_herald import pair, run


async def exercise(hass, a, b, root):
    entry = await pair(hass, a)
    await pair(hass, b)
    target = next(e.entity_id for e in er.async_entries_for_config_entry(
        er.async_get(hass), entry.entry_id) if e.domain == "notify")
    text = (Path(__file__).parents[2] / "examples/frigate-porch.yaml").read_text()
    automation = yaml.safe_load(text.replace("notify.living_room_tv", target))
    zone = "binary_sensor.porch_person_occupancy"
    hass.states.async_set(zone, "off")
    hass.states.async_set("camera.front_door", "idle")
    path = Path(hass.config.config_dir) / "configuration.yaml"
    config = yaml.safe_load(path.read_text()) if path.exists() else {}
    config["automation"] = [automation]
    path.write_text(yaml.safe_dump(config))
    if "automation" in hass.config.components:
        await hass.services.async_call("automation", "reload", blocking=True)
    else:
        assert await async_setup_component(hass, "automation", config)
    await hass.async_block_till_done()

    async def change(state, count):
        hass.states.async_set(zone, state, {"count": count})
        await hass.async_block_till_done()

    with patch("homeassistant.components.camera.async_get_stream_source",
               return_value="rtsp://fixture.test/live"):
        await change("on", 1)
        await change("on", 2)
        await change("on", 1)
        await change("unavailable", 0)
        cards = a.seen("POST", "cards")
        assert len(cards) == 1 and cards[0]["id"] == "frigate_porch", cards
        assert cards[0]["video"]["muted"] is True
        assert not a.seen("DELETE", "cards/frigate_porch")
        await change("off", 0)
        assert len(a.seen("DELETE", "cards/frigate_porch")) == 1
        assert not b.seen("POST", "cards") and not b.seen("DELETE", "cards/frigate_porch")
    print("PASS Frigate zone occupancy, attribute churn, unavailable, clear and target isolation")


run(exercise)
