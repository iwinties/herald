from homeassistant.components.number import NumberEntity, NumberMode
from homeassistant.const import PERCENTAGE, EntityCategory
from homeassistant.exceptions import HomeAssistantError

from .client import ApiError
from .coordinator import BoxEntity


class HeraldScreenDimNumber(BoxEntity, NumberEntity):
    _attr_entity_category = EntityCategory.CONFIG
    _attr_native_min_value = 0
    _attr_native_max_value = 60
    _attr_native_step = 5
    _attr_native_unit_of_measurement = PERCENTAGE
    _attr_mode = NumberMode.SLIDER

    def __init__(self, box):
        super().__init__(box, "screen_dim")
        self._attr_name = "Screen dim"
        self._attr_icon = "mdi:brightness-6"

    @property
    def available(self):
        return super().available and "tint_opacity" in self.coordinator.display

    @property
    def native_value(self):
        val = self.coordinator.display.get("tint_opacity")
        return int(val) if isinstance(val, (int, float)) else None

    async def async_set_native_value(self, value):
        stepped = max(0, min(60, int(round(value / 5.0)) * 5))
        try:
            await self.coordinator.request(
                "PUT", "settings", {"display": {"tint_opacity": stepped}}
            )
            await self.coordinator.snapshot()
            self.coordinator.async_update_listeners()
        except ApiError as exc:
            raise HomeAssistantError(exc.error) from None


async def async_setup_entry(hass, entry, async_add_entities):
    async_add_entities([HeraldScreenDimNumber(entry.runtime_data)])
