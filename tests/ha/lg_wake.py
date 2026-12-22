"""Home Assistant opens Herald quietly on an LG TV through a stand-in LG webOS TV integration."""

import asyncio
from types import MappingProxyType

from fake_herald import run, until

LG_OTHER = "media_player.den_lg"
LAUNCH = {"command": "system.launcher/launch", "payload": {"id": "co.tbrkr.herald", "params": {"wake": True}}}
DOWN = (503, {"ok": False, "error": "busy"})


async def exercise(hass, east, west, root):
    import voluptuous as vol
    from homeassistant.config_entries import ConfigEntry, ConfigEntryDisabler, ConfigEntryState
    from homeassistant.exceptions import HomeAssistantError
    from homeassistant.helpers import config_validation as cv
    from homeassistant.helpers import entity_registry as er

    from custom_components.herald import config_flow, diagnostics, lg_wake, repairs
    from custom_components.herald import const as herald_const

    calls = []
    behaviour = {"fail": False, "starts_herald": False}

    async def command(call):
        calls.append(dict(call.data))
        if behaviour["fail"]:
            raise HomeAssistantError("TV refused")
        if behaviour["starts_herald"]:
            east.broken.pop(("GET", "status"), None)

    # A disabled entry keeps Home Assistant from loading the real LG integration, which needs a TV.
    lg = ConfigEntry(
        domain="webostv", version=1, minor_version=1, source="user", unique_id="lg-east", title="LG",
        data={"host": "127.0.0.1"}, options={}, subentries_data=(), discovery_keys=MappingProxyType({}),
        disabled_by=ConfigEntryDisabler.USER)
    await hass.config_entries.async_add(lg)
    lg_tv = er.async_get(hass).async_get_or_create("media_player", "webostv", "lg-east", config_entry=lg).entity_id
    hass.states.async_set(lg_tv, "on")
    # Registered after the entry, so it replaces whatever the real integration set up.
    # The real action accepts an entity, a command and an optional payload mapping.
    hass.services.async_register("webostv", "command", command, schema=vol.Schema({
        vol.Required("entity_id"): cv.comp_entity_ids, vol.Required("command"): cv.string,
        vol.Optional("payload"): dict}))

    east.version = "0.2.5"
    east.flags["edition"] = "webos"
    east.flags.pop("remote_shortcut", None)
    from fake_herald import pair
    entry = await pair(hass, east)
    box = entry.runtime_data
    waker = lg_wake.get(hass)
    assert lg_wake.matched_entity(hass, entry) == lg_tv and lg_wake.lg_entity(hass, entry) == lg_tv
    assert await waker.async_target(entry) == lg_tv

    def sent(target=lg_tv):
        return {"entity_id": [target], **LAUNCH}

    async def launched(count, also=lambda: True):
        """Wait for a launch, then for its own follow-up status read, before the next step."""
        await until(lambda: len(calls) == count and also())
        await until(lambda: waker._tries[entry.entry_id]["task"].done())

    await box.async_refresh()
    assert box.last_update_success and calls == []
    print("PASS a TV at the LG integration's address is matched and an answering Herald is left alone")

    saved = (lg_wake.ON_FOR, lg_wake.GAPS, lg_wake.SETTLE)
    lg_wake.SETTLE = 0.05
    try:
        east.broken[("GET", "status")] = DOWN
        await box.async_refresh()
        assert not box.last_update_success and calls == [], "a TV that only just turned on is not launched yet"
        lg_wake.ON_FOR = 0
        await box.async_refresh()
        await launched(1)
        assert calls[0] == sent(), calls[0]
        await asyncio.sleep(0.3)
        await box.async_refresh()
        assert len(calls) == 1, "the next launch waits for its gap"
        assert waker.last[entry.entry_id]["result"] == "sent"
        print("PASS an LG TV that is on but not answering gets one quiet launch, then a pause")

        lg_wake.GAPS = (0, 0, 0)
        for _ in range(6):
            await box.async_refresh()
            await asyncio.sleep(0.15)
        assert len(calls) == 3, len(calls)
        hass.states.async_set(lg_tv, "on", {"source": "HDMI 1"})
        await box.async_refresh()
        await asyncio.sleep(0.15)
        assert len(calls) == 3, "an attribute change is not a new TV start"
        hass.states.async_set(lg_tv, "off")
        await box.async_refresh()
        await asyncio.sleep(0.15)
        assert len(calls) == 3, "a TV that is off is never launched"
        hass.states.async_set(lg_tv, "on")
        await box.async_refresh()
        await launched(4)
        print("PASS three launches per TV start, none while the TV is off, and a fresh round after it turns on again")

        # The launch starts the receiver: the status read that follows succeeds without waiting for the poll.
        hass.states.async_set(lg_tv, "off")
        hass.states.async_set(lg_tv, "on")
        behaviour["starts_herald"] = True
        await box.async_refresh()
        await launched(5, lambda: box.last_update_success)
        behaviour["starts_herald"] = False
        print("PASS a launch that starts the receiver is followed by a successful status read")

        # An older receiver would open Settings on any launch.
        east.version = "0.2.4"
        await box.async_refresh()
        assert box.last_update_success
        east.broken[("GET", "status")] = DOWN
        hass.states.async_set(lg_tv, "off")
        hass.states.async_set(lg_tv, "on")
        await box.async_refresh()
        await asyncio.sleep(0.15)
        assert len(calls) == 5 and await waker.async_target(entry) is None
        east.broken.pop(("GET", "status"))
        east.version = "0.2.5"
        await box.async_refresh()
        assert await waker.async_target(entry) == lg_tv
        print("PASS a receiver older than 0.2.5 is never launched")

        # The setting, the picker and what diagnostics show.
        opts = config_flow.SpeakerOptions()
        opts.hass = hass
        opts.handler = entry.entry_id
        assert "lg_wake" in opts._tv_settings()
        form = await opts.async_step_lg_wake(None)
        assert form["type"] == "form" and form["step_id"] == "lg_wake", form
        off = await opts.async_step_lg_wake({"lg_wake_enabled": False, "lg_wake_entity": lg_tv})
        assert off["data"]["lg_wake_enabled"] is False and "lg_wake_entity" not in off["data"], off["data"]
        hass.config_entries.async_update_entry(entry, options=off["data"])
        await hass.async_block_till_done()
        east.broken[("GET", "status")] = DOWN
        hass.states.async_set(lg_tv, "off")
        hass.states.async_set(lg_tv, "on")
        await box.async_refresh()
        await asyncio.sleep(0.15)
        assert len(calls) == 5, "turned off for this TV"
        hass.states.async_set(LG_OTHER, "on")
        picked = await opts.async_step_lg_wake({"lg_wake_enabled": True, "lg_wake_entity": LG_OTHER})
        assert picked["data"]["lg_wake_entity"] == LG_OTHER, picked["data"]
        hass.config_entries.async_update_entry(entry, options=picked["data"])
        await hass.async_block_till_done()
        await box.async_refresh()
        await launched(6)
        assert calls[5] == sent(LG_OTHER), calls[5]
        report = await diagnostics.async_get_config_entry_diagnostics(hass, entry)
        assert report["lg_wake"]["enabled"] is True and report["lg_wake"]["linked"] is True, report["lg_wake"]
        assert report["lg_wake"]["last"]["result"] == "sent" and "media_player" not in str(report["lg_wake"])
        cleared = await opts.async_step_lg_wake({"lg_wake_enabled": True})
        assert "lg_wake_entity" not in cleared["data"], cleared["data"]
        hass.config_entries.async_update_entry(entry, options=cleared["data"])
        await hass.async_block_till_done()
        print("PASS the per-TV setting turns it off, a chosen LG TV overrides the match, diagnostics name no entity")

        # A refusal from the TV is recorded and never breaks the status read.
        behaviour["fail"] = True
        hass.states.async_set(lg_tv, "off")
        hass.states.async_set(lg_tv, "on")
        await box.async_refresh()
        await launched(7)
        await asyncio.sleep(0.1)
        assert waker.last[entry.entry_id]["result"] == "failed" and not box.last_update_success
        behaviour["fail"] = False
        print("PASS a launch the TV refuses is recorded as failed")

        # The repair's Submit launches once and clears when the receiver answers.
        orig_after = herald_const.NOT_RECEIVING_AFTER
        herald_const.NOT_RECEIVING_AFTER = 0
        try:
            box.data["screen_on"] = True
            lg_wake.GAPS = (3600, 3600, 3600)
            await box.async_refresh()
            behaviour["starts_herald"] = True
            before = len(calls)
            fix = repairs.NotReceivingRepair({"entry_id": entry.entry_id})
            fix.hass = hass
            done = await fix.async_step_init({})
            assert done["type"] == "create_entry", done
            assert len(calls) == before + 1 and box.last_update_success
            behaviour["starts_herald"] = False
        finally:
            herald_const.NOT_RECEIVING_AFTER = orig_after
        print("PASS the stopped-answering repair opens Herald through the LG integration and clears")

        # Home Assistant restarted while Herald was down: the remembered version allows a launch during setup.
        lg_wake.GAPS = (0, 0, 0)
        assert await hass.config_entries.async_unload(entry.entry_id)
        east.broken[("GET", "status")] = DOWN
        behaviour["starts_herald"] = True
        hass.states.async_set(lg_tv, "off")
        hass.states.async_set(lg_tv, "on")
        before = len(calls)
        await hass.config_entries.async_setup(entry.entry_id)
        assert entry.state is ConfigEntryState.SETUP_RETRY, entry.state
        await until(lambda: len(calls) == before + 1 and entry.state is ConfigEntryState.LOADED)
        print("PASS a TV whose setup failed is launched from the remembered version and set up again at once")
    finally:
        lg_wake.ON_FOR, lg_wake.GAPS, lg_wake.SETTLE = saved


if __name__ == "__main__":
    run(exercise)
