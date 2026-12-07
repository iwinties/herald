from homeassistant.components.select import SelectEntity
from homeassistant.const import EntityCategory
from homeassistant.exceptions import HomeAssistantError

from .client import ApiError
from .coordinator import BoxEntity

CHIP_VISIBILITY_OPTIONS = ["always", "with_cards", "on_demand"]
VIDEO_DECODER_OPTIONS = ["auto", "hardware", "software"]


class HeraldChipVisibilitySelect(BoxEntity, SelectEntity):
    _attr_entity_category = EntityCategory.CONFIG
    _attr_options = CHIP_VISIBILITY_OPTIONS

    def __init__(self, box):
        super().__init__(box, "chip_visibility")
        self._attr_name = "Chip visibility"
        self._attr_icon = "mdi:label-multiple-outline"

    @property
    def available(self):
        return super().available and "chip_visibility" in self.coordinator.display

    @property
    def current_option(self):
        value = self.coordinator.display.get("chip_visibility")
        return value if value in CHIP_VISIBILITY_OPTIONS else None

    async def async_select_option(self, option):
        try:
            await self.coordinator.request(
                "PUT", "settings", {"display": {"chip_visibility": option}}
            )
            await self.coordinator.snapshot()
            self.coordinator.async_update_listeners()
        except ApiError as exc:
            raise HomeAssistantError(exc.error) from None


class HeraldVideoDecoderSelect(BoxEntity, SelectEntity):
    _attr_entity_category = EntityCategory.CONFIG
    _attr_options = VIDEO_DECODER_OPTIONS

    def __init__(self, box):
        super().__init__(box, "video_decoder")
        self._attr_name = "Video decoder"
        self._attr_icon = "mdi:chip"

    @property
    def available(self):
        return super().available and "video_decoder" in self.coordinator.display

    @property
    def current_option(self):
        value = self.coordinator.display.get("video_decoder")
        return value if value in VIDEO_DECODER_OPTIONS else None

    async def async_select_option(self, option):
        try:
            await self.coordinator.request(
                "PUT", "settings", {"display": {"video_decoder": option}}
            )
            await self.coordinator.snapshot()
            self.coordinator.async_update_listeners()
        except ApiError as exc:
            raise HomeAssistantError(exc.error) from None


async def async_setup_entry(hass, entry, async_add_entities):
    async_add_entities(
        [
            HeraldChipVisibilitySelect(entry.runtime_data),
            HeraldVideoDecoderSelect(entry.runtime_data),
        ]
    )
