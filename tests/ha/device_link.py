"""The Herald device names the TV's own device under Connected via, and shares nothing else with it."""

from types import MappingProxyType

from fake_herald import add_without_setup, pair, run


async def exercise(hass, east, west, root):
    from homeassistant.config_entries import ConfigEntry
    from homeassistant.const import EVENT_HOMEASSISTANT_STARTED
    from homeassistant.core import CoreState
    from homeassistant.helpers import device_registry as dr
    from homeassistant.helpers import entity_registry as er

    devices, entities = dr.async_get(hass), er.async_get(hass)

    async def other(platform, mac):
        entry = ConfigEntry(
            domain=platform, version=1, minor_version=1, source="user", unique_id=f"{platform}-1", title=platform,
            data={"host": "127.0.0.1"}, options={}, subentries_data=(), discovery_keys=MappingProxyType({}))
        await add_without_setup(hass, entry)
        device = devices.async_get_or_create(
            config_entry_id=entry.entry_id, identifiers={(platform, "tv")},
            connections={(dr.CONNECTION_NETWORK_MAC, mac)}, name=platform)
        item = entities.async_get_or_create(
            "media_player", platform, "tv", config_entry=entry, device_id=device.id)
        return device.id, item.entity_id

    def herald(entry):
        device = devices.async_get(entry.runtime_data.device_id)
        assert device.identifiers == {("herald", entry.unique_id)} and device.connections == set(), device
        assert device.config_entry_id == entry.entry_id, device
        return device

    async def options(entry, **values):
        hass.config_entries.async_update_entry(entry, options=values)
        await hass.async_block_till_done()

    entry = await pair(hass, east)
    assert herald(entry).via_device_id is None
    print("PASS a TV that no other integration knows has no link")

    # Home Assistant is still starting and the other integration comes last.
    hass.set_state(CoreState.starting)
    assert await hass.config_entries.async_reload(entry.entry_id)
    remote, remote_player = await other("androidtv_remote", "00:00:5e:00:53:01")
    assert herald(entry).via_device_id is None
    hass.set_state(CoreState.running)
    hass.bus.async_fire(EVENT_HOMEASSISTANT_STARTED)
    await hass.async_block_till_done()
    assert herald(entry).via_device_id == remote
    before = devices.async_get(remote)
    assert before.identifiers == {("androidtv_remote", "tv")} and before.config_entry_id != entry.entry_id
    print("PASS the link is made once Home Assistant has started, when the other integration loads later")

    assert await hass.config_entries.async_reload(entry.entry_id)
    assert herald(entry).via_device_id == remote
    second = await pair(hass, west)
    assert herald(second).via_device_id == remote, "linked while pairing"
    print("PASS the link is there after pairing and after a reload, and both devices stay separate")

    samsung, samsung_player = await other("samsungtv", "00:00:5e:00:53:02")
    await options(entry, tv_power_entity=remote_player)
    assert herald(entry).via_device_id == remote
    await options(entry, tv_power_entity=samsung_player)
    assert herald(entry).via_device_id == samsung
    print("PASS choosing another TV entity moves the link right away")

    # No device, no such entity, and an entity on the Herald device itself.
    hass.states.async_set("switch.tv_plug", "on")
    loose = entities.async_get_or_create("switch", "template", "plug").entity_id
    same = entities.async_get_or_create("switch", "template", "same", device_id=entry.runtime_data.device_id).entity_id
    for entity_id in ("switch.tv_plug", loose, same):
        await options(entry, tv_power_entity=samsung_player)
        assert herald(entry).via_device_id == samsung
        await options(entry, tv_power_entity=entity_id)
        assert herald(entry).via_device_id is None, entity_id
    print("PASS an entity without a device, or on the Herald device itself, makes no link")

    await options(entry, tv_power_entity=samsung_player)
    devices.async_remove_device(samsung)
    await hass.async_block_till_done()
    entry.runtime_data.link_device()
    assert herald(entry).via_device_id in (None, remote)
    print("PASS removing the TV's device leaves a working Herald device")


if __name__ == "__main__":
    run(exercise)
