from homeassistant.components.event import EventDeviceClass, EventEntity
from homeassistant.core import callback
from homeassistant.helpers import entity_registry as er
from homeassistant.helpers.dispatcher import async_dispatcher_connect

from . import adb_remote
from .const import DOMAIN
from .coordinator import BoxEntity, remote_keys_signal


def _remote_key_event_types(mapping):
    types = []
    if mapping.get("press") == "event":
        types.append("single_press")
    if mapping.get("double") == "event":
        types.append("multi_press")
    if mapping.get("hold") == "event":
        types.extend(("long_press_start", "long_press_end"))
    return types


class Button(BoxEntity, EventEntity):
    _attr_event_types = ["button", "dismissed"]

    async def async_added_to_hass(self):
        await super().async_added_to_hass()
        self.async_on_remove(self.hass.bus.async_listen("herald_event", self.handle))

    @callback
    def handle(self, event):
        data = event.data
        if data.get("entry_id") != self.coordinator.entry.entry_id:
            return
        if data.get("type") == "card.button" and data.get("id") and data.get("button"):
            # A monitor's press also names its layout and feed (PLAN-20261201-monitor-buttons).
            extra = {k: data[k] for k in ("mode", "stream_index") if k in data}
            self._trigger_event(
                "button", {"card": data["id"], "button": data["button"], **extra}
            )
        elif data.get("type") == "card.ended" and data.get("reason") == "dismissed":
            self._trigger_event("dismissed", {"card": data["id"]})
        else:
            return
        self.async_write_ha_state()


class RemoteKey(BoxEntity, EventEntity):
    _attr_device_class = EventDeviceClass.BUTTON

    def __init__(self, box, mapping):
        key_id = mapping["id"]
        super().__init__(box, f"remote_key_{key_id}")
        self._key_id = key_id
        self._attr_unique_id = f"{box.entry.entry_id}_remote_key_{key_id}"
        self._attr_name = mapping["name"]
        self._attr_event_types = _remote_key_event_types(mapping)

    @property
    def available(self):
        # A TV that stops offering remote keys (add-on removed, app downgraded) keeps the entity but can't fire it.
        # After a provider switch or the capability coming back, it waits until that provider's keys are in.
        return super().available and self.coordinator.remote_keys_ready

    def update_mapping(self, mapping):
        self._attr_name = mapping["name"]
        self._attr_event_types = _remote_key_event_types(mapping)
        if self.hass is not None and self.entity_id is not None:
            self.async_write_ha_state()

    async def async_added_to_hass(self):
        await super().async_added_to_hass()
        self.async_on_remove(self.hass.bus.async_listen("herald_event", self.handle))

    @callback
    def handle(self, event):
        data = event.data
        if (
            data.get("entry_id") != self.coordinator.entry.entry_id
            or data.get("type") != "remote.key"
            or data.get("key") != self._key_id
        ):
            return
        gesture = data.get("gesture")
        if gesture not in self._attr_event_types:
            return
        extra = (
            {"multi_press_count": data.get("count", 2)}
            if gesture == "multi_press"
            else {}
        )
        self._trigger_event(gesture, extra)
        self.async_write_ha_state()


class AdbRemoteButton(BoxEntity, EventEntity):
    _attr_device_class = EventDeviceClass.BUTTON
    _attr_icon = "mdi:remote-tv"
    _attr_event_types = ["single_press", "long_press_start", "long_press_end"]

    def __init__(self, box, key_code: str):
        slug = adb_remote.key_slug(key_code)
        super().__init__(box, f"adb_remote_{slug}")
        self._slug = slug
        self._attr_unique_id = f"{box.entry.entry_id}_adb_remote_{slug}"
        self._attr_name = f"{adb_remote.KEY_LABELS[key_code]} (ADB)"

    @property
    def available(self):
        return (
            super().available
            and adb_remote.eligible(self.coordinator)
            and adb_remote.configured(self.coordinator) is not None
        )

    async def async_added_to_hass(self):
        await super().async_added_to_hass()
        self.async_on_remove(self.hass.bus.async_listen(adb_remote.EVENT, self.handle))

    @callback
    def handle(self, event):
        data = event.data
        if (
            data.get("entry_id") != self.coordinator.entry.entry_id
            or data.get("key") != self._slug
        ):
            return
        gesture = data.get("gesture")
        if gesture not in self._attr_event_types:
            return
        self._trigger_event(gesture)
        self.async_write_ha_state()


async def async_setup_entry(hass, entry, async_add_entities):
    box = entry.runtime_data
    async_add_entities([Button(box, "button")])
    entities: dict[str, RemoteKey] = {}
    prefix = f"{entry.entry_id}_remote_key_"

    @callback
    def sync_remote_keys():
        doc = box.remote_keys
        if not isinstance(doc, dict):
            # Capability gone, provider switched or keys not fetched yet: keep the entities (unavailable until
            # the current provider's keys are in, see RemoteKey.available) and reconcile them when they come.
            for entity in entities.values():
                if entity.hass is not None and entity.entity_id is not None:
                    entity.async_write_ha_state()
            return
        raw_keys = doc.get("keys")
        if not isinstance(raw_keys, list):
            return
        wanted: dict[str, dict] = {}
        for item in raw_keys:
            if not isinstance(item, dict):
                continue
            kid = item.get("id")
            if isinstance(kid, str) and kid and _remote_key_event_types(item):
                wanted[kid] = item
        to_add = []
        for kid, item in wanted.items():
            if kid in entities:
                entities[kid].update_mapping(item)
            else:
                entity = RemoteKey(box, item)
                entities[kid] = entity
                to_add.append(entity)
        if to_add:
            async_add_entities(to_add)
        registry = er.async_get(hass)
        for kid in [k for k in entities if k not in wanted]:
            ent = entities.pop(kid)
            entity_id = ent.entity_id or registry.async_get_entity_id(
                "event", DOMAIN, ent.unique_id
            )
            if entity_id and registry.async_get(entity_id) is not None:
                registry.async_remove(entity_id)
        for reg_entry in list(
            er.async_entries_for_config_entry(registry, entry.entry_id)
        ):
            if (
                reg_entry.domain == "event"
                and reg_entry.unique_id.startswith(prefix)
                and reg_entry.unique_id[len(prefix) :] not in wanted
            ):
                registry.async_remove(reg_entry.entity_id)

    sync_remote_keys()
    entry.async_on_unload(
        async_dispatcher_connect(hass, remote_keys_signal(entry.entry_id), sync_remote_keys)
    )

    adb_entities: dict[str, AdbRemoteButton] = {}
    adb_prefix = f"{entry.entry_id}_adb_remote_"

    @callback
    def sync_adb_remote():
        cfg = adb_remote.configured(box)
        wanted_keys = sorted(cfg.keys) if cfg is not None else []
        wanted_by_slug = {adb_remote.key_slug(k): k for k in wanted_keys}
        to_add = []
        for slug, key_code in wanted_by_slug.items():
            if slug in adb_entities:
                ent = adb_entities[slug]
                if ent.hass is not None and ent.entity_id is not None:
                    ent.async_write_ha_state()
            else:
                entity = AdbRemoteButton(box, key_code)
                adb_entities[slug] = entity
                to_add.append(entity)
        if to_add:
            async_add_entities(to_add)
        registry = er.async_get(hass)
        for slug in [s for s in adb_entities if s not in wanted_by_slug]:
            ent = adb_entities.pop(slug)
            entity_id = ent.entity_id or registry.async_get_entity_id(
                "event", DOMAIN, ent.unique_id
            )
            if entity_id and registry.async_get(entity_id) is not None:
                registry.async_remove(entity_id)
        for reg_entry in list(
            er.async_entries_for_config_entry(registry, entry.entry_id)
        ):
            if (
                reg_entry.domain == "event"
                and reg_entry.unique_id.startswith(adb_prefix)
                and reg_entry.unique_id[len(adb_prefix) :] not in wanted_by_slug
            ):
                registry.async_remove(reg_entry.entity_id)

    sync_adb_remote()
    entry.async_on_unload(box.async_add_listener(sync_adb_remote))
