import asyncio

from homeassistant.components.update import UpdateEntity, UpdateEntityFeature
from homeassistant.exceptions import HomeAssistantError
from homeassistant.loader import async_get_integration

from . import adb_updater
from .const import DOMAIN
from .coordinator import BoxEntity

RELEASE_URL = "https://github.com/iwinties/herald/releases/tag/v{}"


class AppUpdate(BoxEntity, UpdateEntity):
    """Reports whether the TV app is older than this integration, with opt-in LAN ADB install."""

    def __init__(self, box, latest):
        super().__init__(box, "herald_app")
        self._attr_name = "Herald app"
        self._attr_title = "Herald TV app"
        self._attr_latest_version = latest
        self._attr_release_url = RELEASE_URL.format(latest)
        self._attr_in_progress = False
        self._install_lock = asyncio.Lock()

    @property
    def installed_version(self):
        version = self.coordinator.data.get("version")
        return version if isinstance(version, str) else None

    @property
    def supported_features(self) -> UpdateEntityFeature:
        opts = self.coordinator.entry.options or {}
        data = self.coordinator.data if isinstance(self.coordinator.data, dict) else {}
        if opts.get("adb_update_enabled") is True and data.get("edition") not in ("play", "tizen"):
            return UpdateEntityFeature.INSTALL | UpdateEntityFeature.PROGRESS
        return UpdateEntityFeature(0)

    @property
    def extra_state_attributes(self):
        opts = self.coordinator.entry.options or {}
        data = self.coordinator.data if isinstance(self.coordinator.data, dict) else {}
        return {
            "edition": data.get("edition"),
            "adb_update_enabled": bool(opts.get("adb_update_enabled")),
        }

    async def async_install(self, version, backup, **kwargs):
        opts = self.coordinator.entry.options or {}
        if opts.get("adb_update_enabled") is not True:
            raise HomeAssistantError(
                "On this TV, open Configure → TV settings → TV app updates (ADB) to allow updates from Home Assistant."
            )
        if isinstance(self.coordinator.data, dict) and self.coordinator.data.get("edition") == "play":
            raise HomeAssistantError(
                "Google Play builds of Herald update through Google Play, not LAN ADB."
            )
        if isinstance(self.coordinator.data, dict) and self.coordinator.data.get("edition") == "tizen":
            raise HomeAssistantError(
                "Herald for Tizen updates with Tizen tools, not LAN ADB."
            )
        if self._install_lock.locked():
            raise HomeAssistantError("An update is already in progress for this TV.")

        async with self._install_lock:
            self._attr_in_progress = 1
            self.async_write_ha_state()
            try:
                target_version = version or self.latest_version
                configured_edition = opts.get("adb_edition") or "auto"
                key_path, _ = await adb_updater.ensure_adb_key(
                    self.hass, opts.get("adb_key_path") or None
                )
                adb_port = int(opts.get("adb_port") or 5555)

                def _on_progress(pct: int) -> None:
                    self._attr_in_progress = pct
                    self.async_write_ha_state()

                await adb_updater.async_install_release(
                    self.hass,
                    self.coordinator,
                    target_version,
                    configured_edition,
                    adb_port,
                    key_path,
                    progress_cb=_on_progress,
                )
                await self.coordinator.async_refresh()
            except adb_updater.AdbUpdateError as exc:
                raise HomeAssistantError(exc.message) from None
            finally:
                self._attr_in_progress = False
                self.async_write_ha_state()


async def async_setup_entry(hass, entry, async_add_entities):
    integration = await async_get_integration(hass, DOMAIN)
    async_add_entities([AppUpdate(entry.runtime_data, str(integration.version))])
