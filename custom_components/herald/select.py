from homeassistant.components.select import SelectEntity
from homeassistant.const import EntityCategory
from homeassistant.core import callback
from homeassistant.exceptions import HomeAssistantError

from . import pages, viewing
from .client import ApiError
from .coordinator import BoxEntity
from .services import Failure

CHIP_VISIBILITY_OPTIONS = ["always", "with_cards", "on_demand"]
VIDEO_DECODER_OPTIONS = ["auto", "hardware", "software"]
SPEAKER_AT_NIGHT_OPTIONS = ["always", "urgent", "never"]
VIEWING_MODE_OPTIONS = list(viewing.MODES)


def _has_speaker(box):
    data = box.data
    outputs = data.get("outputs") if isinstance(data, dict) else None
    return isinstance(outputs, (list, tuple)) and "speaker" in outputs


def _has_viewing(box):
    data = box.data
    return isinstance(data, dict) and data.get("viewing_v1") is True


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


class HeraldSpeakerAtNightSelect(BoxEntity, SelectEntity):
    _attr_entity_category = EntityCategory.CONFIG
    _attr_options = SPEAKER_AT_NIGHT_OPTIONS
    _attr_icon = "mdi:weather-night"

    def __init__(self, box):
        super().__init__(box, "speaker_at_night", translated=True)

    @property
    def available(self):
        return (
            super().available
            and _has_speaker(self.coordinator)
            and "speaker_at_night" in self.coordinator.audio
        )

    @property
    def current_option(self):
        value = self.coordinator.audio.get("speaker_at_night")
        return value if value in SPEAKER_AT_NIGHT_OPTIONS else None

    async def async_select_option(self, option):
        try:
            await self.coordinator.request(
                "PUT", "settings", {"audio": {"speaker_at_night": option}}
            )
            await self.coordinator.snapshot()
            self.coordinator.async_update_listeners()
        except ApiError as exc:
            raise HomeAssistantError(exc.error) from None


class HeraldViewingModeSelect(BoxEntity, SelectEntity):
    _attr_options = VIEWING_MODE_OPTIONS
    _attr_icon = "mdi:television-ambient-light"

    def __init__(self, box):
        super().__init__(box, "viewing_mode", translated=True)

    @property
    def available(self):
        return super().available and _has_viewing(self.coordinator)

    @property
    def current_option(self):
        data = self.coordinator.data
        if not isinstance(data, dict):
            return None
        value = data.get("viewing_selection") or data.get("viewing_mode")
        return value if value in VIEWING_MODE_OPTIONS else None

    async def async_select_option(self, option):
        try:
            await self.coordinator.viewing.apply(
                "set_viewing_mode",
                {"mode": option, "exit_guest": option == "normal"},
            )
        except Failure as exc:
            raise HomeAssistantError(exc.reply["error"]) from None
        except ApiError as exc:
            raise HomeAssistantError(exc.error) from None
        await self.coordinator.async_request_refresh()


class PinnedPagePositionSelect(BoxEntity, SelectEntity):
    _attr_entity_category = EntityCategory.CONFIG
    _attr_options = pages.POSITIONS
    _attr_icon = "mdi:arrow-all"

    def __init__(self, box, page, name):
        super().__init__(box, f"page_{page}_position", translated=True)
        self._attr_translation_key = "page_position"
        self._attr_translation_placeholders = {"page": name}
        self._page = page

    @property
    def current_option(self):
        return self.coordinator.pages.value(self._page, "position")

    async def async_select_option(self, option):
        await self.coordinator.pages.async_change(self._page, "position", option)


async def async_setup_entry(hass, entry, async_add_entities):
    box = entry.runtime_data
    async_add_entities(
        [
            HeraldChipVisibilitySelect(box),
            HeraldVideoDecoderSelect(box),
        ]
    )
    pages.track(entry, async_add_entities, "select", PinnedPagePositionSelect)
    added_speaker = False
    added_viewing = False

    @callback
    def discover_speaker_at_night():
        nonlocal added_speaker
        if not added_speaker and _has_speaker(box) and "speaker_at_night" in box.audio:
            added_speaker = True
            async_add_entities([HeraldSpeakerAtNightSelect(box)])

    @callback
    def discover_viewing_mode():
        nonlocal added_viewing
        if not added_viewing and _has_viewing(box):
            added_viewing = True
            async_add_entities([HeraldViewingModeSelect(box)])

    discover_speaker_at_night()
    if not added_speaker:
        entry.async_on_unload(box.async_add_listener(discover_speaker_at_night))

    discover_viewing_mode()
    if not added_viewing:
        entry.async_on_unload(box.async_add_listener(discover_viewing_mode))
