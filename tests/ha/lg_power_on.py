"""Run the published LG power-on blueprint in real offline HA with a stand-in LG integration."""

import asyncio
from pathlib import Path
import shutil

import yaml
from homeassistant.setup import async_setup_component

from fake_herald import run, until

NAME = "lg_start_herald_on_power.yaml"
TV = "media_player.lg_tv"


async def exercise(hass, east, west, root):
    import voluptuous as vol
    from homeassistant.helpers import config_validation as cv

    calls = []

    async def command(call):
        calls.append(dict(call.data))

    # The real integration accepts an entity, a command and an optional payload mapping.
    hass.services.async_register("webostv", "command", command, schema=vol.Schema({
        vol.Required("entity_id"): cv.comp_entity_ids, vol.Required("command"): cv.string,
        vol.Optional("payload"): dict}))
    hass.states.async_set(TV, "off")

    directory = Path(hass.config.config_dir)
    folder = directory / "blueprints/automation/herald_setup"
    folder.mkdir(parents=True, exist_ok=True)
    shutil.copy2(Path(__file__).parents[2] / "blueprints/automation/herald_setup" / NAME, folder)
    config_path = directory / "configuration.yaml"
    config = yaml.safe_load(config_path.read_text()) if config_path.exists() else {}
    config["automation"] = [{"id": "lg_power", "alias": "LG power",
                             "use_blueprint": {"path": "herald_setup/" + NAME, "input": {"lg_tv": TV, "delay_s": 1}}}]
    config_path.write_text(yaml.safe_dump(config))
    if "automation" in hass.config.components:
        await hass.services.async_call("automation", "reload", blocking=True)
    else:
        assert await async_setup_component(hass, "automation", config)
    await hass.async_block_till_done()
    assert hass.states.is_state("automation.lg_power", "on"), hass.states.async_all("automation")

    hass.states.async_set(TV, "on")
    await until(lambda: len(calls) == 1)
    assert calls[0] == {"entity_id": [TV], "command": "system.launcher/launch",
                        "payload": {"id": "co.tbrkr.herald", "params": {"wake": True}}}, calls[0]
    print("PASS power-on opens Herald with the quiet wake parameter through the LG integration")

    hass.states.async_set(TV, "off")
    await hass.async_block_till_done()
    hass.states.async_set(TV, "on")
    await asyncio.sleep(0.2)
    hass.states.async_set(TV, "off")
    await asyncio.sleep(1.5)
    assert len(calls) == 1, "a TV switched off during the wait must not be launched"
    hass.states.async_set(TV, "unavailable")
    await hass.async_block_till_done()
    hass.states.async_set(TV, "on")
    await until(lambda: len(calls) == 2)
    hass.states.async_set(TV, "on", {"source": "HDMI 1"})
    await asyncio.sleep(1.5)
    assert len(calls) == 2, "an attribute change is not a power-on"
    print("PASS a TV switched off while waiting is left alone and each later power-on launches once")


if __name__ == "__main__":
    run(exercise)
