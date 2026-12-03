from homeassistant.components.binary_sensor import BinarySensorEntity
from homeassistant.const import EntityCategory

from .coordinator import BoxEntity


class Flag(BoxEntity, BinarySensorEntity):
    @property
    def is_on(self):
        return self.coordinator.data.get(self.key)

    @property
    def extra_state_attributes(self):
        if self.key == "screen_on":
            return {"chip_actions_v1": self.coordinator.data.get("chip_actions_v1") is True}
        return super().extra_state_attributes


async def async_setup_entry(hass, entry, async_add_entities):
    entities = [
        Flag(entry.runtime_data, k)
        for k in ("screen_on", "sound_playing", "overlay_allowed")
    ]
    entities[-1]._attr_entity_category = EntityCategory.DIAGNOSTIC
    async_add_entities(entities)
