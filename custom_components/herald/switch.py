from homeassistant.components.switch import SwitchEntity
from homeassistant.const import EntityCategory
from homeassistant.exceptions import HomeAssistantError

from .client import ApiError
from .coordinator import BoxEntity


class HeraldDisplaySwitch(BoxEntity, SwitchEntity):
    _attr_entity_category = EntityCategory.CONFIG

    def __init__(self, box, key, setting_key, name, icon):
        super().__init__(box, key)
        self._setting_key = setting_key
        self._attr_name = name
        self._attr_icon = icon

    @property
    def available(self):
        return super().available and self._setting_key in self.coordinator.display

    @property
    def is_on(self):
        return bool(self.coordinator.display.get(self._setting_key, False))

    async def _set(self, value):
        try:
            await self.coordinator.request(
                "PUT", "settings", {"display": {self._setting_key: value}}
            )
            await self.coordinator.snapshot()
            self.coordinator.async_update_listeners()
        except ApiError as exc:
            raise HomeAssistantError(exc.error) from None

    async def async_turn_on(self, **kwargs):
        await self._set(True)

    async def async_turn_off(self, **kwargs):
        await self._set(False)


class HeraldHudSwitch(BoxEntity, SwitchEntity):
    def __init__(self, box):
        super().__init__(box, "hud")
        self._attr_name = "HUD"
        self._attr_icon = "mdi:television-guide"

    @property
    def available(self):
        return super().available and "hud_open" in (self.coordinator.data or {})

    @property
    def is_on(self):
        return bool((self.coordinator.data or {}).get("hud_open", False))

    async def _set(self, open_state):
        try:
            await self.coordinator.request("PUT", "hud", {"open": open_state})
            data = dict(self.coordinator.data or {})
            data["hud_open"] = open_state
            self.coordinator.data = data
            self.coordinator.async_update_listeners()
        except ApiError as exc:
            raise HomeAssistantError(exc.error) from None

    async def async_turn_on(self, **kwargs):
        await self._set(True)

    async def async_turn_off(self, **kwargs):
        await self._set(False)


async def async_setup_entry(hass, entry, async_add_entities):
    box = entry.runtime_data
    async_add_entities(
        [
            HeraldDisplaySwitch(box, "clock", "clock_enabled", "Clock", "mdi:clock-outline"),
            HeraldDisplaySwitch(box, "dnd", "dnd", "Do not disturb", "mdi:movie-open-outline"),
            HeraldHudSwitch(box),
        ]
    )
