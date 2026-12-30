import asyncio
from datetime import timedelta
import logging

from homeassistant.components.update import UpdateEntity, UpdateEntityFeature
from homeassistant.const import STATE_ON
from homeassistant.core import callback
from homeassistant.exceptions import HomeAssistantError
from homeassistant.helpers.event import async_call_later
from homeassistant.loader import async_get_integration
from homeassistant.util import dt as dt_util

from . import adb_updater
from .client import valid_pin
from .const import DOMAIN
from .coordinator import BoxEntity, is_non_android_edition

_LOGGER = logging.getLogger(__name__)
FIRST_CHECK = 60
RETRY_INTERVAL = 3600
CHECK_INTERVAL = 24 * 3600
# An automatic update waits while Herald shows or plays something. A page or card that never closes can't hold it.
BUSY_INTERVAL = 600
BUSY_LIMIT = timedelta(hours=24)
RELEASE_URL = "https://github.com/iwinties/herald/releases/tag/v{}"


class AppUpdate(BoxEntity, UpdateEntity):
    """Report TV releases and update authorized sideloaded editions over local ADB."""

    def __init__(self, box, latest):
        super().__init__(box, "herald_app")
        self._attr_name = "Herald app"
        self._attr_title = "Herald TV app"
        self._attr_latest_version = latest
        self._attr_release_url = RELEASE_URL.format(latest)
        self._attr_in_progress = False
        self._install_lock = asyncio.Lock()
        self._release = None
        self._timer = None
        self._task = None
        self._attached = False
        self._settings = None
        self._revision = 0
        self._next_check = None
        self._outcome = None
        self._waiting_since = None

    def _automatic_settings(self):
        box = self.coordinator
        entry = box.entry
        opts = entry.options or {}
        edition = box.data.get("edition") if isinstance(box.data, dict) else None
        if (
            opts.get("adb_update_enabled") is not True
            or opts.get("adb_auto_update_enabled", True) is not True
            or edition not in ("standard", "remote_shortcut")
            or not entry.unique_id or not valid_pin(entry.data.get("cert_sha256"))
        ):
            return None
        target = adb_updater.adb_target_from_entry(entry)
        return (
            edition, entry.unique_id, entry.data.get("host"), entry.data.get("cert_sha256"),
            target.mode, target.port, target.tls_port, target.tls_guid,
            opts.get("adb_key_path", ""),
        )

    @property
    def auto_update(self):
        return self._automatic_settings() is not None

    async def async_added_to_hass(self):
        await super().async_added_to_hass()
        self._attached = True
        self._sync_schedule()
        # HA clears a restored skip if our first state advertises the integration
        # version instead of the skipped APK. Keep the skip until a fresh lookup.
        if self.auto_update and (previous := await self.async_get_last_state()):
            skipped = previous.attributes.get("skipped_version")
            if adb_updater.version_parts(skipped):
                tag = str(previous.attributes.get("release_url")).rsplit("/", 1)[-1]
                if not adb_updater.valid_release_tag(tag, skipped):
                    tag = f"v{skipped}"
                self._release = adb_updater.PublishedApk(skipped, tag)

    async def async_will_remove_from_hass(self):
        self._attached = False
        self._sync_schedule()
        if self._task:
            self._task.cancel()
            await asyncio.gather(self._task, return_exceptions=True)
        await super().async_will_remove_from_hass()

    @callback
    def _handle_coordinator_update(self):
        self._sync_schedule()
        super()._handle_coordinator_update()

    @callback
    def _sync_schedule(self):
        settings = self._automatic_settings() if self._attached else None
        if self._settings == settings:
            return
        self._settings = settings
        self._revision += 1
        self._release = self._outcome = self._waiting_since = None
        if self._timer:
            self._timer()
            self._timer = None
        self._next_check = None
        if settings:
            self._schedule(FIRST_CHECK)

    @callback
    def _schedule(self, seconds):
        if self._timer:
            self._timer()
        self._next_check = (dt_util.utcnow() + timedelta(seconds=seconds)).isoformat()
        self._timer = async_call_later(self.hass, seconds, self._start_check)

    @callback
    def _start_check(self, _now):
        self._timer = self._next_check = None
        if not self._attached or not self.auto_update:
            return
        if self._task and not self._task.done():
            self._schedule(RETRY_INTERVAL)
            return
        self._task = self.coordinator.entry.async_create_background_task(
            self.hass, self._check_updates(), "Herald automatic TV update"
        )

    async def _check_updates(self):
        settings, revision = self._settings, self._revision
        if settings is None:
            return

        def authorized():
            return self._attached and self._revision == revision and self._automatic_settings() == settings

        def still_allowed():
            return (authorized() and self.state == STATE_ON
                    and self.coordinator.last_update_success and not self.coordinator.auth_failed)

        outcome = "retry"
        try:
            if (not authorized() or self._install_lock.locked() or self.coordinator.auth_failed
                    or not self.coordinator.last_update_success):
                return
            edition = settings[0]
            current = adb_updater.version_parts(self.installed_version)
            if not current:
                outcome = "attention"
                return
            waiting = self._waiting_since
            target = self._release if waiting else await adb_updater.async_latest_apk(self.hass, edition)
            if not authorized() or self._install_lock.locked():
                return
            self._release = target
            self.async_write_ha_state()
            if adb_updater.version_parts(target.version) <= current:
                outcome = "current"
            elif self.state != STATE_ON:
                # Home Assistant's update entity tracks the user's skipped version.
                outcome = "skipped"
            elif still_allowed():
                # One TV at a time, so an alert during an update still reaches the others.
                async with self.hass.data[DOMAIN].setdefault("adb_update_lock", asyncio.Lock()):
                    await self._install(
                        target.version, edition, automatic_allowed=still_allowed,
                        wait_while_busy=not waiting or dt_util.utcnow() - waiting < BUSY_LIMIT,
                    )
                outcome = "updated"
        except adb_updater.AdbUpdateError as exc:
            if exc.code == "tv_busy":
                outcome = "waiting"
            elif exc.code not in (
                "download_failed", "adb_connect_failed", "adb_wireless_not_found",
                "identity_mismatch", "update_changed",
            ):
                outcome = "attention"
            if authorized() and exc.code in (
                "adb_connect_failed", "adb_auth_required", "adb_wireless_not_found",
            ):
                await self.coordinator.async_note_adb(exc)
        except Exception as exc:
            # Do not persist connection details, command output or paths in HA state.
            _LOGGER.warning("Herald automatic TV update failed (%s)", type(exc).__name__)
        finally:
            if authorized():
                self._outcome = outcome
                if outcome == "waiting":
                    self._waiting_since = self._waiting_since or dt_util.utcnow()
                elif outcome != "retry":
                    self._waiting_since = None
                self._schedule({"retry": RETRY_INTERVAL, "waiting": BUSY_INTERVAL}.get(outcome, CHECK_INTERVAL))
                self.async_write_ha_state()

    def _is_independently_versioned(self) -> bool:
        return is_non_android_edition(self.coordinator.data)

    @property
    def installed_version(self):
        data = self.coordinator.data if isinstance(self.coordinator.data, dict) else {}
        version = data.get("version")
        return version if isinstance(version, str) else None

    @property
    def latest_version(self):
        if self._is_independently_versioned():
            return self.installed_version
        if self.auto_update and self._release:
            return self._release.version
        return self._attr_latest_version

    @property
    def release_url(self):
        if self._is_independently_versioned():
            return None
        if self.auto_update and self._release:
            return f"https://github.com/iwinties/herald/releases/tag/{self._release.tag}"
        return self._attr_release_url

    @property
    def supported_features(self) -> UpdateEntityFeature:
        opts = self.coordinator.entry.options or {}
        data = self.coordinator.data if isinstance(self.coordinator.data, dict) else {}
        if opts.get("adb_update_enabled") is True and data.get("edition") not in ("play", "tizen", "webos"):
            return UpdateEntityFeature.INSTALL | UpdateEntityFeature.PROGRESS
        return UpdateEntityFeature(0)

    @property
    def extra_state_attributes(self):
        opts = self.coordinator.entry.options or {}
        data = self.coordinator.data if isinstance(self.coordinator.data, dict) else {}
        return {
            "edition": data.get("edition"),
            "adb_update_enabled": bool(opts.get("adb_update_enabled")),
            "automatic_update_status": self._outcome,
            "next_automatic_check": self._next_check,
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
        if isinstance(self.coordinator.data, dict) and self.coordinator.data.get("edition") == "webos":
            raise HomeAssistantError(
                "Herald for webOS updates with webOS tools, not LAN ADB."
            )
        if self._install_lock.locked():
            raise HomeAssistantError("An update is already in progress for this TV.")

        try:
            await self._install(version or self.latest_version, opts.get("adb_edition") or "auto")
        except adb_updater.AdbUpdateError as exc:
            raise HomeAssistantError(exc.message) from None

    async def _install(self, target_version, configured_edition, *, automatic_allowed=None, wait_while_busy=False):
        opts = self.coordinator.entry.options or {}
        release = self._release
        async with self._install_lock:
            self._attr_in_progress = True
            self._attr_update_percentage = 1
            self.async_write_ha_state()
            try:
                target = adb_updater.adb_target_from_entry(self.coordinator.entry)
                key_kwargs = {"require_pub": False} if target.mode == adb_updater.ADB_MODE_WIRELESS else {}
                key_path, _ = await adb_updater.ensure_adb_key(
                    self.hass,
                    opts.get("adb_key_path") or None,
                    create=automatic_allowed is None,
                    **key_kwargs,
                )

                def _on_progress(pct: int) -> None:
                    self._attr_update_percentage = pct
                    self.async_write_ha_state()

                await adb_updater.async_install_release(
                    self.hass,
                    self.coordinator,
                    target_version,
                    configured_edition,
                    target.port,
                    key_path,
                    progress_cb=_on_progress,
                    release_tag=release.tag if release and target_version == release.version else None,
                    automatic_allowed=automatic_allowed,
                    wait_while_busy=wait_while_busy,
                    **adb_updater.wireless_kwargs(target),
                )
                await self.coordinator.async_note_adb()
                await self.coordinator.async_refresh()
            finally:
                self._attr_in_progress = False
                self._attr_update_percentage = None
                self.async_write_ha_state()


async def async_setup_entry(hass, entry, async_add_entities):
    integration = await async_get_integration(hass, DOMAIN)
    async_add_entities([AppUpdate(entry.runtime_data, str(integration.version))])
