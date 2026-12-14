"""Local monitor guide. Never open a stream, discover a camera URL or persist an entity choice."""

from time import monotonic

import voluptuous as vol
import yaml
from homeassistant.core import valid_entity_id
from homeassistant.helpers import selector

from .services import KEY

_MAX_IDS = 16


def _valid_id(value):
    if not isinstance(value, str):
        return False
    try:
        KEY(value)
    except vol.Invalid:
        return False
    return True


class MonitorReport:
    """One bounded status reading, separate from anonymized diagnostic exports."""

    def __init__(self):
        self.ids = {}
        self._at = None
        self._state = "No monitor report yet."

    def observe(self, result):
        self._at = monotonic()
        self.ids.clear()
        rows = result.get("active_monitors")
        if not isinstance(rows, list):
            self._state = "This TV didn’t report monitor IDs."
            return
        if not rows:
            self._state = "No active monitors reported."
            return
        partial = len(rows) > _MAX_IDS
        for row in rows[:_MAX_IDS]:
            key = row.get("id") if isinstance(row, dict) else None
            if not _valid_id(key) or key in self.ids:
                partial = True
                continue
            self.ids[key] = row.get("managed") is True
        self._state = "Some entries could not be shown." if partial else ""

    def summary(self):
        if self._at is None:
            return self._state
        age = max(0, int(monotonic() - self._at))
        prefix = f"**Monitor report** · {age} s ago. "
        items = ", ".join(f"`{key}`" + (" (managed)" if managed else "") for key, managed in self.ids.items())
        return prefix + ((items + ". ") if items else "") + self._state


def form():
    def entity(domain):
        return selector.EntitySelector({"domain": domain})

    return vol.Schema({
        vol.Required("monitor_id", default="front_watch"): selector.TextSelector(),
        vol.Required("camera_1"): entity("camera"),
        vol.Optional("sensor_1"): entity("binary_sensor"),
        vol.Required("camera_2"): entity("camera"),
        vol.Optional("sensor_2"): entity("binary_sensor"),
        vol.Optional("motion_only", default=False): selector.BooleanSelector(),
        vol.Optional("seconds", default=30): selector.NumberSelector({
            "min": 10, "max": 3600, "step": 1, "unit_of_measurement": "s", "mode": "box",
        }),
    })


def validate(hass, report, fields):
    errors = {}
    key = fields.get("monitor_id")
    if not _valid_id(key):
        errors["monitor_id"] = "monitor_id"
    elif key in report.ids and (fields.get("motion_only") or report.ids[key]):
        errors["monitor_id"] = "monitor_conflict"
    motion = fields.get("motion_only") or fields.get("sensor_1") or fields.get("sensor_2")
    for key, domain in (("camera", "camera"), ("sensor", "binary_sensor")):
        if key == "sensor" and not motion:
            continue
        for index in (1, 2):
            field = f"{key}_{index}"
            value = fields.get(field)
            if (not isinstance(value, str) or not valid_entity_id(value)
                    or not value.startswith(domain + ".") or hass.states.get(value) is None):
                errors[field] = "starter_camera" if key == "camera" else "monitor_sensor"
            elif index == 2 and fields.get(f"{key}_1") == value:
                errors[field] = "monitor_duplicate"
    seconds = fields.get("seconds", 30)
    if not 10 <= seconds <= 3600 or int(seconds) != seconds:
        errors["seconds"] = "monitor_seconds"
    return errors


def examples(fields, tv, device_id):
    """Generate complete blocks. Even the blueprint targets exactly one registered TV."""
    def block(value):
        text = yaml.safe_dump(value, sort_keys=False, allow_unicode=True, width=256)
        return f"```yaml\n{text}```"

    mid = fields["monitor_id"]
    scope = {"id": mid, "entity_id": tv}
    cameras = [fields["camera_1"], fields["camera_2"]]
    managed = fields.get("motion_only", False)
    sections = []
    if not managed:
        show = {
            **scope, "mode": "single",
            "streams": [{"camera": camera, "name": f"Camera {i}"} for i, camera in enumerate(cameras, 1)],
            "camera_controls": [], "style": {"duration": 0, "sound": "none", "audio_focus": "none"},
        }
        sections += [
            "**Show · Free**. Run on this TV only. This replaces any view with the same ID.",
            block({"action": "herald.show_monitor", "data": show}),
        ]
    if fields.get("sensor_1"):
        params = {
            "behavior": "motion_only" if managed else "existing", "monitor_id": mid,
            "target_tvs": [device_id], "motion_sensors": [fields["sensor_1"], fields["sensor_2"]],
            "return_seconds": int(fields.get("seconds", 30)), "restore_on_start": False,
        }
        if managed:
            params["cameras"] = cameras
        sections += [
            "**Follow motion · Pro**. " + ("New motion can open this monitor after Clear." if managed else
                "Run Show first or check that the existing monitor uses the same cameras in this order."),
            "Import the Follow motion blueprint as `herald/monitor_follow_motion.yaml`. "
            "In a new automation, choose Edit in YAML and paste this block.",
            block({"alias": "Herald follow motion " + mid, "use_blueprint": {
                "path": "herald/monitor_follow_motion.yaml", "input": params,
            }}),
        ]
    sections += ["**Clear · Free**", block({"action": "herald.clear_card", "data": scope})]
    return "\n\n".join(sections)
