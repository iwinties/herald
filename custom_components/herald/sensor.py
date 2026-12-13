from homeassistant.components.sensor import SensorEntity

from .coordinator import BoxEntity


class Reading(BoxEntity, SensorEntity):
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

    def _tv(self):
        data = self.coordinator.data
        tv = data.get("tv") if isinstance(data, dict) else None
        return tv if isinstance(tv, dict) else {}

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

    def _tv(self):
        data = self.coordinator.data
        tv = data.get("tv") if isinstance(data, dict) else None
        return tv if isinstance(tv, dict) else {}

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


async def async_setup_entry(hass, entry, async_add_entities):
    box = entry.runtime_data
    entities = [Reading(box, k) for k in ("quiet_seconds", "last_card", "last_audio")]
    if isinstance(box.data, dict) and box.data.get("tv_state_v1") is True:
        entities.extend([CurrentAppSensor(box), NowPlayingSensor(box)])
    async_add_entities(entities)
