from homeassistant.components.binary_sensor import BinarySensorEntity
from homeassistant.const import EntityCategory

from .coordinator import BoxEntity, shortcut_in_use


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
        return super().available and shortcut_in_use(self._shortcut)

    @property
    def is_on(self):
        shortcut = self._shortcut
        return shortcut.get("enabled") is True and shortcut.get("bound") is True

    @property
    def extra_state_attributes(self):
        shortcut = self._shortcut
        return {k: shortcut.get(k) for k in ("mode", "target", "enabled", "bound", "filtering")}


async def async_setup_entry(hass, entry, async_add_entities):
    box = entry.runtime_data
    entities = [
        Flag(box, k)
        for k in ("screen_on", "sound_playing", "overlay_allowed")
    ]
    entities[-1]._attr_entity_category = EntityCategory.DIAGNOSTIC
    if isinstance((box.data or {}).get("remote_shortcut"), dict):
        entities.append(ShortcutFlag(box))
    async_add_entities(entities)
