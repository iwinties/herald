"""The six newer tile kinds as the integration sends them, kept in tests/fixtures/tile_kinds_r1.json for tools/visual-parity.

Prints the current payloads with --write.
"""

import json
from pathlib import Path
import sys
from types import SimpleNamespace

from homeassistant.util import dt as dt_util

sys.path.insert(0, "/fixture")
from custom_components.herald.quick_controls import build_chip_payload

FIXTURE = Path("/fixture/tests/fixtures/tile_kinds_r1.json")
HUMIDIFIER = {"humidity": 45, "current_humidity": 38, "min_humidity": 30, "max_humidity": 80}
TANK = {"supported_features": 1 | 8, "temperature": 50, "current_temperature": 47, "min_temp": 40, "max_temp": 65,
        "target_temp_step": 1}
VACUUM = {"supported_features": 4 | 8 | 16 | 8192}
TILES = {
    "vacuum_cleaning": ("vacuum.robo", "Robo", "cleaning", VACUUM),
    "vacuum_docked": ("vacuum.robo", "Robo", "docked", VACUUM),
    "valve_open": ("valve.water", "Water", "open", {"supported_features": 1 | 2 | 4 | 8, "current_position": 60}),
    "valve_closed": ("valve.water", "Water", "closed", {"supported_features": 1 | 2 | 4 | 8, "current_position": 0}),
    "timer_active": ("timer.tea", "Tea", "active", {"duration": "0:05:00", "finishes_at": "2026-12-24T18:05:00+00:00"}),
    "timer_paused": ("timer.tea", "Tea", "paused", {"duration": "0:05:00", "remaining": "0:04:12"}),
    "automation_on": ("automation.porch", "Porch", "on", {}),
    "automation_off": ("automation.porch", "Porch", "off", {}),
    "humidifier_on": ("humidifier.bed", "Bedroom", "on", HUMIDIFIER),
    "humidifier_off": ("humidifier.bed", "Bedroom", "off", HUMIDIFIER),
    "water_heater_eco": ("water_heater.tank", "Tank", "eco", TANK),
    "water_heater_off": ("water_heater.tank", "Tank", "off", TANK),
}


def build():
    dt_util.set_default_time_zone(dt_util.UTC)
    return {
        appearance: {
            key: build_chip_payload(
                entity_id, SimpleNamespace(state=state, attributes={"friendly_name": name, **attrs}), "bottom_right",
                appearance=appearance, temperature_unit="°C",
            )
            for key, (entity_id, name, state, attrs) in TILES.items()
        }
        for appearance in ("square", "tile", "quick_control")
    }


text = json.dumps(build(), indent=1, ensure_ascii=False, sort_keys=True) + "\n"
if "--write" in sys.argv:
    print(text, end="")
else:
    assert FIXTURE.read_text(encoding="utf-8") == text, "run this module with --write and save what it prints"
    print("PASS tile kinds fixture matches the integration's payloads")
