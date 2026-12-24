from homeassistant.components.binary_sensor import BinarySensorEntity
from homeassistant.const import EntityCategory
from homeassistant.core import callback
from homeassistant.helpers.dispatcher import async_dispatcher_connect

from . import tv_power
from .coordinator import BoxEntity, shortcut_in_use, shortcut_signal


class Flag(BoxEntity, BinarySensorEntity):
    def __init__(self, box, key):
        super().__init__(box, key)
        self._attr_icon = {
            "screen_on": "mdi:television",
            "sound_playing": "mdi:music-note-outline",
            "overlay_allowed": "mdi:picture-in-picture-bottom-right-outline",
        }[key]

    @property
    def is_on(self):
        if self.key == "screen_on" and tv_power.linked_off(self.coordinator):
            return False
        return self.coordinator.data.get(self.key)

    @property
    def extra_state_attributes(self):
        if self.key == "screen_on":
            return {"chip_actions_v1": self.coordinator.data.get("chip_actions_v1") is True}
        return super().extra_state_attributes


class ShortcutFlag(BoxEntity, BinarySensorEntity):
    """Remote shortcut health on remote-shortcut TVs (PLAN-20261209-reliability-pack T02)."""

    _attr_icon = "mdi:remote-tv"
    _attr_entity_category = EntityCategory.DIAGNOSTIC

    def __init__(self, box):
        super().__init__(box, "remote_shortcut")

    @property
    def _shortcut(self):
        value = (self.coordinator.data or {}).get("remote_shortcut")
        return value if isinstance(value, dict) else {}

    @property
    def available(self):
        # New receivers report service health independently of whether a key is assigned.
        return super().available and (
            isinstance(self._shortcut.get("paused"), bool) or shortcut_in_use(self._shortcut)
        )

    @property
    def is_on(self):
        shortcut = self._shortcut
        return shortcut.get("enabled") is True and shortcut.get("bound") is True

    @property
    def extra_state_attributes(self):
        shortcut = self._shortcut
        attributes = {k: shortcut.get(k) for k in ("mode", "target", "enabled", "bound", "filtering")}
        # builtin (Herald's own) or addon (Herald Remote Keys); TVs before the add-on don't report it.
        if "provider" in shortcut:
            attributes["provider"] = shortcut["provider"]
        if isinstance(shortcut.get("paused"), bool):
            for field in ("keys", "active", "paused", "filter_reason"):
                if field in shortcut:
                    attributes[field] = shortcut[field]
        return attributes


async def async_setup_entry(hass, entry, async_add_entities):
    box = entry.runtime_data
    entities = [
        Flag(box, k)
        for k in ("screen_on", "sound_playing", "overlay_allowed")
    ]
    entities[-1]._attr_entity_category = EntityCategory.DIAGNOSTIC
    shortcut_added = isinstance((box.data or {}).get("remote_shortcut"), dict)
    if shortcut_added:
        entities.append(ShortcutFlag(box))
    async_add_entities(entities)

    @callback
    def shortcut_appeared():
        # The TV started reporting remote_shortcut after setup (an add-on installed, an app update).
        nonlocal shortcut_added
        if shortcut_added:
            return
        shortcut_added = True
        async_add_entities([ShortcutFlag(box)])

    entry.async_on_unload(
        async_dispatcher_connect(hass, shortcut_signal(entry.entry_id), shortcut_appeared)
    )
