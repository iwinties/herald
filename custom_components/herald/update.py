from homeassistant.components.update import UpdateEntity
from homeassistant.loader import async_get_integration

from .const import DOMAIN
from .coordinator import BoxEntity

RELEASE_URL = "https://github.com/iwinties/herald/releases/tag/v{}"


class AppUpdate(BoxEntity, UpdateEntity):
    """Reports whether the TV app is older than this integration. It never installs."""

    def __init__(self, box, latest):
        super().__init__(box, "herald_app")
        self._attr_name = "Herald app"
        self._attr_title = "Herald TV app"
        self._attr_latest_version = latest
        self._attr_release_url = RELEASE_URL.format(latest)

    @property
    def installed_version(self):
        version = self.coordinator.data.get("version")
        return version if isinstance(version, str) else None


async def async_setup_entry(hass, entry, async_add_entities):
    integration = await async_get_integration(hass, DOMAIN)
    async_add_entities([AppUpdate(entry.runtime_data, str(integration.version))])
