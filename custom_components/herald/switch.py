from homeassistant.components.switch import SwitchEntity
from homeassistant.const import EntityCategory
from homeassistant.core import callback
from homeassistant.exceptions import HomeAssistantError

from . import pages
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


def _paused(box):
    data = box.data or {}
    shortcut = data.get("remote_shortcut")
    if data.get("remote_keys_v1") is True and isinstance(shortcut, dict):
        value = shortcut.get("paused")
        if isinstance(value, bool):
            return value
    return None


class RemotePauseSwitch(BoxEntity, SwitchEntity):
    """Suspend remote shortcuts without disabling Android Accessibility."""

    _attr_entity_category = EntityCategory.CONFIG
    _attr_icon = "mdi:pause-circle-outline"

    def __init__(self, box):
        super().__init__(box, "pause_remote_shortcuts")

    @property
    def available(self):
        return super().available and _paused(self.coordinator) is not None

    @property
    def is_on(self):
        return _paused(self.coordinator)

    async def _set(self, value):
        try:
            result = await self.coordinator.request("PUT", "remote_keys/pause", {"paused": value})
        except ApiError as exc:
            raise HomeAssistantError(exc.error) from None
        if result.get("paused") is not value:
            raise HomeAssistantError("TV did not confirm the shortcut setting")
        await self.coordinator.async_refresh()

    async def async_turn_on(self, **kwargs):
        await self._set(True)

    async def async_turn_off(self, **kwargs):
        await self._set(False)


class HeraldAnnouncementChimeSwitch(BoxEntity, SwitchEntity):
    _attr_entity_category = EntityCategory.CONFIG
    _attr_icon = "mdi:bell-ring-outline"

    def __init__(self, box):
        super().__init__(box, "announcement_chime", translated=True)

    @property
    def available(self):
        return super().available and "chime" in self.coordinator.audio

    @property
    def is_on(self):
        return bool(self.coordinator.audio.get("chime", False))

    async def _set(self, value):
        try:
            await self.coordinator.request(
                "PUT", "settings", {"audio": {"chime": value}}
            )
            await self.coordinator.snapshot()
            self.coordinator.async_update_listeners()
        except ApiError as exc:
            raise HomeAssistantError(exc.error) from None

    async def async_turn_on(self, **kwargs):
        await self._set(True)

    async def async_turn_off(self, **kwargs):
        await self._set(False)


class PinnedPageSwitch(BoxEntity, SwitchEntity):
    """On means wanted: a page comes back after a restart, and goes off once it was closed on the TV."""

    _attr_icon = "mdi:web"

    def __init__(self, box, page, name):
        super().__init__(box, f"page_{page}")
        self._attr_name = name
        self._page = page

    @property
    def is_on(self):
        return self.coordinator.pages.value(self._page, "on")

    async def async_turn_on(self, **kwargs):
        await self.coordinator.pages.async_turn_on(self._page)

    async def async_turn_off(self, **kwargs):
        await self.coordinator.pages.async_turn_off(self._page)


async def async_setup_entry(hass, entry, async_add_entities):
    box = entry.runtime_data
    async_add_entities(
        [
            HeraldDisplaySwitch(box, "clock", "clock_enabled", "Clock", "mdi:clock-outline"),
            HeraldDisplaySwitch(box, "dnd", "dnd", "Do not disturb", "mdi:movie-open-outline"),
            HeraldHudSwitch(box),
            HeraldAnnouncementChimeSwitch(box),
        ]
    )
    pages.track(entry, async_add_entities, "switch", PinnedPageSwitch)
    # An add-on or a receiver update can add pause support after initial pairing.
    added = False

    @callback
    def discover_pause():
        nonlocal added
        if not added and _paused(box) is not None:
            added = True
            async_add_entities([RemotePauseSwitch(box)])

    discover_pause()
    if not added:
        entry.async_on_unload(box.async_add_listener(discover_pause))
