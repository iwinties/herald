from homeassistant.components.number import NumberEntity, NumberMode
from homeassistant.const import PERCENTAGE, EntityCategory
from homeassistant.core import callback
from homeassistant.exceptions import HomeAssistantError

from .client import ApiError
from .coordinator import BoxEntity


def _has_speaker(box):
    data = box.data
    outputs = data.get("outputs") if isinstance(data, dict) else None
    return isinstance(outputs, (list, tuple)) and "speaker" in outputs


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


class HeraldAnnouncementVolumeNumber(BoxEntity, NumberEntity):
    _attr_entity_category = EntityCategory.CONFIG
    _attr_native_min_value = 0
    _attr_native_max_value = 100
    _attr_native_step = 5
    _attr_native_unit_of_measurement = PERCENTAGE
    _attr_mode = NumberMode.SLIDER
    _attr_icon = "mdi:volume-high"

    def __init__(self, box):
        super().__init__(box, "announcement_volume", translated=True)

    @property
    def available(self):
        return super().available and "volume_tv" in self.coordinator.audio

    @property
    def native_value(self):
        val = self.coordinator.audio.get("volume_tv")
        return int(val) if isinstance(val, (int, float)) and not isinstance(val, bool) else None

    async def async_set_native_value(self, value):
        level = max(0, min(100, int(round(value))))
        try:
            await self.coordinator.request(
                "PUT", "settings", {"audio": {"volume_tv": level}}
            )
            await self.coordinator.snapshot()
            self.coordinator.async_update_listeners()
        except ApiError as exc:
            raise HomeAssistantError(exc.error) from None


class HeraldSpeakerVolumeNumber(BoxEntity, NumberEntity):
    _attr_entity_category = EntityCategory.CONFIG
    _attr_native_min_value = 0
    _attr_native_max_value = 100
    _attr_native_step = 5
    _attr_native_unit_of_measurement = PERCENTAGE
    _attr_mode = NumberMode.SLIDER
    _attr_icon = "mdi:speaker"

    def __init__(self, box):
        super().__init__(box, "speaker_volume", translated=True)

    @property
    def available(self):
        return (
            super().available
            and _has_speaker(self.coordinator)
            and "volume_speaker" in self.coordinator.audio
        )

    @property
    def native_value(self):
        val = self.coordinator.audio.get("volume_speaker")
        return int(val) if isinstance(val, (int, float)) and not isinstance(val, bool) else None

    async def async_set_native_value(self, value):
        level = max(0, min(100, int(round(value))))
        try:
            await self.coordinator.request(
                "PUT", "settings", {"audio": {"volume_speaker": level}}
            )
            await self.coordinator.snapshot()
            self.coordinator.async_update_listeners()
        except ApiError as exc:
            raise HomeAssistantError(exc.error) from None


async def async_setup_entry(hass, entry, async_add_entities):
    box = entry.runtime_data
    async_add_entities(
        [
            HeraldScreenDimNumber(box),
            HeraldAnnouncementVolumeNumber(box),
        ]
    )
    added = False

    @callback
    def discover_speaker():
        nonlocal added
        if not added and _has_speaker(box):
            added = True
            async_add_entities([HeraldSpeakerVolumeNumber(box)])

    discover_speaker()
    if not added:
        entry.async_on_unload(box.async_add_listener(discover_speaker))
