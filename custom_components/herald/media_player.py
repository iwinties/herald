"""Media player entity for Herald TV state (Free) and TV control (Herald Pro)."""

from __future__ import annotations

from homeassistant.components.media_player import (
    MediaPlayerDeviceClass,
    MediaPlayerEntity,
    MediaPlayerEntityFeature,
    MediaPlayerState,
    MediaType,
)
from homeassistant.exceptions import HomeAssistantError
from homeassistant.util import dt

from . import pro, tv_power
from .client import ApiError
from .coordinator import BoxEntity
from .services import note_unconfirmed

_BASE_CONTROL_FEATURES = (
    MediaPlayerEntityFeature.PLAY
    | MediaPlayerEntityFeature.PAUSE
    | MediaPlayerEntityFeature.STOP
    | MediaPlayerEntityFeature.NEXT_TRACK
    | MediaPlayerEntityFeature.PREVIOUS_TRACK
)
_LAUNCH_FEATURES = (
    MediaPlayerEntityFeature.SELECT_SOURCE | MediaPlayerEntityFeature.PLAY_MEDIA
)
_VOLUME_FEATURES = (
    MediaPlayerEntityFeature.VOLUME_STEP | MediaPlayerEntityFeature.VOLUME_MUTE
)


class HeraldMediaPlayer(BoxEntity, MediaPlayerEntity):
    """Represents a paired Herald TV as a Home Assistant media player."""

    _attr_device_class = MediaPlayerDeviceClass.TV

    def __init__(self, box):
        super().__init__(box, "tv")
        self._attr_name = None

    def _data(self) -> dict:
        return self.coordinator.data if isinstance(self.coordinator.data, dict) else {}

    def _app(self) -> dict:
        app = self._tv().get("app")
        return app if isinstance(app, dict) else {}

    def _media(self) -> dict:
        media = self._tv().get("media")
        return media if isinstance(media, dict) else {}

    def _detail(self, key: str):
        """What the player says, else the launcher's Watch Next row for the same app in front."""
        media, row, app = self._media(), self._tv().get("watch_next"), self.app_id
        value = media.get(key)
        empty = (None, "", 0) if key == "duration_ms" else (None, "")
        if value not in empty or not isinstance(row, dict):
            return value
        if app is None or row.get("package") != app or media.get("package") not in (None, "", app):
            return value
        return row.get(key)

    def _text(self, key: str) -> str | None:
        value = self._detail(key)
        return value if isinstance(value, str) and value else None

    def _number(self, key: str) -> str | None:
        value = self._detail(key)
        if isinstance(value, int) and not isinstance(value, bool) and value >= 0:
            return str(value)
        return value if isinstance(value, str) and value else None

    @property
    def available(self) -> bool:
        data = self._data()
        return (super().available or tv_power.is_off_but_wakeable(self.coordinator)) and (
            data.get("tv_state_v1") is True or data.get("tv_control_v1") is True
        )

    @property
    def state(self) -> MediaPlayerState | None:
        data = self._data()
        if not tv_power.is_on(self.coordinator):
            return MediaPlayerState.OFF
        media_state = self._media().get("state")
        if media_state == "playing":
            return MediaPlayerState.PLAYING
        if media_state == "paused":
            return MediaPlayerState.PAUSED
        if media_state in ("buffering", "connecting"):
            return MediaPlayerState.BUFFERING
        # A disconnected listener cannot tell us whether the TV is idle.
        if (
            data.get("tv_state_v1") is not True
            or self._tv().get("notification_listener_connected") is not True
        ):
            return MediaPlayerState.ON
        return MediaPlayerState.IDLE

    @property
    def app_id(self) -> str | None:
        pkg = self._app().get("package")
        return pkg if isinstance(pkg, str) and pkg else None

    @property
    def app_name(self) -> str | None:
        app = self._app()
        label = app.get("label")
        if isinstance(label, str) and label:
            return label
        pkg = app.get("package")
        return pkg if isinstance(pkg, str) and pkg else None

    @property
    def source(self) -> str | None:
        return self.app_name

    @property
    def source_list(self) -> list[str]:
        apps = getattr(self.coordinator, "tv_apps", None) or []
        labels = [
            row["label"]
            for row in apps
            if isinstance(row, dict)
            and isinstance(row.get("label"), str)
            and row["label"]
        ]
        return list(dict.fromkeys(labels))

    @property
    def media_title(self) -> str | None:
        return self._text("title")

    @property
    def media_series_title(self) -> str | None:
        return self._text("series")

    @property
    def media_season(self) -> str | None:
        return self._number("season")

    @property
    def media_episode(self) -> str | None:
        return self._number("episode")

    @property
    def media_content_type(self) -> str | None:
        # Home Assistant shows the series and episode only for this type.
        return MediaType.TVSHOW if self.media_series_title else None

    @property
    def volume_level(self) -> float | None:
        raw = self._tv().get("volume_level")
        if isinstance(raw, int) and not isinstance(raw, bool) and 0 <= raw <= 100:
            return raw / 100
        return None

    @property
    def is_volume_muted(self) -> bool | None:
        raw = self._tv().get("muted")
        return raw if isinstance(raw, bool) else None

    @property
    def media_artist(self) -> str | None:
        val = self._media().get("artist")
        return val if isinstance(val, str) and val else None

    @property
    def media_album_name(self) -> str | None:
        val = self._media().get("album")
        return val if isinstance(val, str) and val else None

    @property
    def media_duration(self) -> int | None:
        raw = self._detail("duration_ms")
        if isinstance(raw, (int, float)) and not isinstance(raw, bool) and raw > 0:
            return int(raw // 1000)
        return None

    @property
    def media_position(self) -> int | None:
        raw = self._media().get("position_ms")
        if isinstance(raw, (int, float)) and not isinstance(raw, bool) and raw >= 0:
            return int(raw // 1000)
        return None

    @property
    def media_position_updated_at(self):
        raw = self._media().get("updated_at_ms")
        if isinstance(raw, (int, float)) and not isinstance(raw, bool) and raw > 0:
            return dt.utc_from_timestamp(raw / 1000.0)
        return None

    def _artwork_hash(self) -> str | None:
        raw = self._media().get("artwork_hash")
        return raw if isinstance(raw, str) and raw else None

    @property
    def media_image_hash(self) -> str | None:
        # Without TV artwork, Home Assistant hashes the https artwork_url and proxies it.
        return self._artwork_hash() or super().media_image_hash

    @property
    def media_image_url(self) -> str | None:
        if self._artwork_hash() is not None:
            return None
        raw = self._detail("artwork_url")
        if isinstance(raw, str) and raw.startswith("https://"):
            return raw
        return None

    async def async_get_media_image(self) -> tuple[bytes | None, str | None]:
        if not self._artwork_hash():
            # Home Assistant fetches and caches the https artwork_url; the TV never does.
            return await super().async_get_media_image()
        try:
            return await self.coordinator.client.request_bytes("GET", "tv/artwork")
        except ApiError:
            return None, None

    @property
    def supported_features(self) -> MediaPlayerEntityFeature:
        features = MediaPlayerEntityFeature(0)
        if tv_power.can_turn_on(self.coordinator):
            features |= MediaPlayerEntityFeature.TURN_ON
        if tv_power.can_turn_off(self.coordinator):
            features |= MediaPlayerEntityFeature.TURN_OFF
        if self._data().get("tv_control_v1") is not True:
            return features
        tv = self._tv()
        if tv.get("media_control_supported") is not False:
            features |= _BASE_CONTROL_FEATURES
        if tv.get("app_launch_supported") is not False:
            features |= _LAUNCH_FEATURES
        if tv.get("can_seek") is True:
            features |= MediaPlayerEntityFeature.SEEK
        options = self.coordinator.entry.options or {}
        if options.get("tv_volume_enabled") is True and tv.get("volume_set_supported") is True:
            features |= MediaPlayerEntityFeature.VOLUME_SET
        if (
            options.get("tv_volume_enabled") is True
            and tv.get("volume_fixed") is not True
            and tv.get("volume_supported") is not False
        ):
            features |= _VOLUME_FEATURES
        return features

    def _require_pro(self, feature: str) -> None:
        if (
            not pro.box_has_pro(self.coordinator)
            and self._data().get("pro") is False
        ):
            raise HomeAssistantError(
                pro.pro_required_message(self.coordinator, feature)
            )

    async def _send_control(self, path: str, body: dict, feature: str) -> dict:
        if self._data().get("tv_control_v1") is not True:
            raise HomeAssistantError(
                "Update the TV app to control this TV from Home Assistant"
            )
        self._require_pro(feature)
        tv_power.touched([self.coordinator])
        try:
            reply = await self.coordinator.request("POST", path, body)
        except ApiError as exc:
            raise HomeAssistantError(exc.error) from None
        note_unconfirmed(self.coordinator, reply)
        return reply if isinstance(reply, dict) else {}

    async def _send_volume(self, body: dict) -> None:
        reply = await self._send_control("tv/media", body, "TV media control")
        level = reply.get("volume_level")
        if isinstance(level, int) and not isinstance(level, bool):
            self.coordinator.note_tv({"volume_level": level})
        # The TV sends no event for the volume or mute.
        await self.coordinator.async_request_refresh()

    async def async_turn_on(self) -> None:
        self._require_pro("TV media control")
        await tv_power.async_turn_on(self.coordinator)

    async def async_turn_off(self) -> None:
        self._require_pro("TV media control")
        await tv_power.async_turn_off(self.coordinator)

    async def async_media_seek(self, position: float) -> None:
        position_ms = min(86_400_000, max(0, round(position * 1000)))
        await self._send_control(
            "tv/media", {"command": "seek", "position_ms": position_ms}, "TV media control"
        )
        if media := self._media():
            # The TV sends no event for a new position, and the bar would jump back until the next check.
            self.coordinator.note_tv({"media": {
                **media, "position_ms": position_ms, "updated_at_ms": int(dt.utcnow().timestamp() * 1000)
            }})

    async def async_set_volume_level(self, volume: float) -> None:
        await self._send_volume({"command": "volume_set", "level": round(volume * 100)})

    async def async_media_play(self) -> None:
        await self._send_control("tv/media", {"command": "play"}, "TV media control")

    async def async_media_pause(self) -> None:
        await self._send_control("tv/media", {"command": "pause"}, "TV media control")

    async def async_media_play_pause(self) -> None:
        await self._send_control(
            "tv/media", {"command": "play_pause"}, "TV media control"
        )

    async def async_media_stop(self) -> None:
        await self._send_control("tv/media", {"command": "stop"}, "TV media control")

    async def async_media_next_track(self) -> None:
        await self._send_control("tv/media", {"command": "next"}, "TV media control")

    async def async_media_previous_track(self) -> None:
        await self._send_control(
            "tv/media", {"command": "previous"}, "TV media control"
        )

    async def async_volume_up(self) -> None:
        await self._send_volume({"command": "volume_up"})

    async def async_volume_down(self) -> None:
        await self._send_volume({"command": "volume_down"})

    async def async_mute_volume(self, mute: bool) -> None:
        # The TV's command switches mute over, so send it only when that gives what was asked for.
        if self.is_volume_muted is not mute:
            await self._send_volume({"command": "mute"})

    async def async_select_source(self, source: str) -> None:
        if self._data().get("tv_control_v1") is not True:
            raise HomeAssistantError(
                "Update the TV app to launch TV apps from Home Assistant"
            )
        self._require_pro("TV app launch")
        apps = getattr(self.coordinator, "tv_apps", None) or []
        pkg = None
        for row in apps:
            if isinstance(row, dict) and row.get("label") == source:
                pkg = row.get("package")
                break
        if not pkg:
            for row in apps:
                if isinstance(row, dict) and row.get("package") == source:
                    pkg = row.get("package")
                    break
        if not isinstance(pkg, str) or not pkg:
            raise HomeAssistantError("Unknown TV app")
        await self._send_control("tv/launch", {"package": pkg}, "TV app launch")

    async def async_play_media(self, media_type, media_id, **kwargs) -> None:
        media_str = str(media_id)
        if media_type == "app" or "://" not in media_str:
            payload = {"package": media_str}
        else:
            payload = {"uri": media_str}
            extra = kwargs.get("extra")
            if (
                isinstance(extra, dict)
                and isinstance(extra.get("package"), str)
                and extra["package"]
            ):
                payload["package"] = extra["package"]
        await self._send_control("tv/launch", payload, "TV app launch")


async def async_setup_entry(hass, entry, async_add_entities):
    async_add_entities([HeraldMediaPlayer(entry.runtime_data)])
