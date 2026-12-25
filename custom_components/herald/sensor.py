from homeassistant.components.sensor import SensorDeviceClass, SensorEntity
from homeassistant.core import callback

from . import viewing
from .coordinator import BoxEntity


class Reading(BoxEntity, SensorEntity):
    def __init__(self, box, key):
        super().__init__(box, key)
        self._attr_icon = {
            "quiet_seconds": "mdi:timer-outline",
            "last_card": "mdi:card-text-outline",
            "last_audio": "mdi:volume-high",
        }[key]

    @property
    def native_value(self):
        value = self.coordinator.data.get(self.key)
        return (
            value.get("id") or value.get("result") if isinstance(value, dict) else value
        )

    @property
    def extra_state_attributes(self):
        value = self.coordinator.data.get(self.key)
        return value if isinstance(value, dict) else {}


class CurrentAppSensor(BoxEntity, SensorEntity):
    _attr_icon = "mdi:apps"

    def __init__(self, box):
        super().__init__(box, "current_app")

    @property
    def available(self):
        data = self.coordinator.data
        return (
            super().available
            and isinstance(data, dict)
            and data.get("tv_state_v1") is True
        )

    @property
    def native_value(self):
        app = self._tv().get("app")
        if not isinstance(app, dict):
            return None
        return app.get("label") or app.get("package")

    @property
    def extra_state_attributes(self):
        tv = self._tv()
        app = tv.get("app") if isinstance(tv.get("app"), dict) else {}
        return {
            "package": app.get("package"),
            "label": app.get("label"),
            "usage_stats_allowed": tv.get("usage_stats_allowed"),
        }


class NowPlayingSensor(BoxEntity, SensorEntity):
    _attr_icon = "mdi:play-circle-outline"

    def __init__(self, box):
        super().__init__(box, "now_playing")

    @property
    def available(self):
        data = self.coordinator.data
        return (
            super().available
            and isinstance(data, dict)
            and data.get("tv_state_v1") is True
        )

    @property
    def native_value(self):
        tv = self._tv()
        media = tv.get("media")
        if isinstance(media, dict):
            return media.get("state")
        if tv.get("notification_listener_connected") is True:
            return "idle"
        return None

    @property
    def extra_state_attributes(self):
        tv = self._tv()
        media = tv.get("media") if isinstance(tv.get("media"), dict) else {}
        return {
            "title": media.get("title"),
            "artist": media.get("artist"),
            "album": media.get("album"),
            "package": media.get("package"),
            "label": media.get("label"),
            "duration_ms": media.get("duration_ms"),
            "position_ms": media.get("position_ms"),
            "artwork_hash": media.get("artwork_hash"),
            "notification_listener_allowed": tv.get("notification_listener_allowed"),
            "notification_listener_connected": tv.get(
                "notification_listener_connected"
            ),
        }


class HeraldViewingModeSensor(BoxEntity, SensorEntity):
    _attr_device_class = SensorDeviceClass.ENUM
    _attr_options = list(viewing.MODES)
    _attr_icon = "mdi:eye-outline"

    def __init__(self, box):
        super().__init__(box, "viewing_mode", translated=True)

    @property
    def available(self):
        data = self.coordinator.data
        return (
            super().available
            and isinstance(data, dict)
            and data.get("viewing_v1") is True
        )

    @property
    def native_value(self):
        data = self.coordinator.data
        if not isinstance(data, dict):
            return None
        value = data.get("viewing_mode")
        return value if value in viewing.MODES else None

    @property
    def extra_state_attributes(self):
        data = self.coordinator.data
        if not isinstance(data, dict):
            return {}
        return {
            "source": data.get("viewing_source"),
            "selection": data.get("viewing_selection"),
        }


async def async_setup_entry(hass, entry, async_add_entities):
    box = entry.runtime_data
    entities = [Reading(box, k) for k in ("quiet_seconds", "last_card", "last_audio")]
    async_add_entities(entities)
    added_state = False

    @callback
    def discover_tv_state():
        # A TV that was off when Home Assistant started, or whose app was updated since, reports this later.
        nonlocal added_state
        if not added_state and isinstance(box.data, dict) and box.data.get("tv_state_v1") is True:
            added_state = True
            async_add_entities([CurrentAppSensor(box), NowPlayingSensor(box)])

    discover_tv_state()
    entry.async_on_unload(box.async_add_listener(discover_tv_state))
    added_viewing = False

    @callback
    def discover_viewing_mode():
        nonlocal added_viewing
        if (
            not added_viewing
            and isinstance(box.data, dict)
            and box.data.get("viewing_v1") is True
        ):
            added_viewing = True
            async_add_entities([HeraldViewingModeSensor(box)])

    discover_viewing_mode()
    if not added_viewing:
        entry.async_on_unload(box.async_add_listener(discover_viewing_mode))
