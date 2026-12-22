"""Offline tests for Home Assistant optional anonymous usage statistics (Phases 3-4)."""
import asyncio
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[2]))

from custom_components.herald import usage  # noqa: E402


class FakeStore:
    def __init__(self):
        self.data = None

    async def async_load(self):
        return self.data

    async def async_save(self, data):
        self.data = dict(data)


class FakeHass:
    def __init__(self, boxes=None):
        self.data = {"herald": {"boxes": boxes or {}}}


class FakeBox:
    def __init__(self, is_pro=False):
        self.data = {"pro": is_pro}


async def run():
    assert usage.household_bucket(0) is None
    assert usage.household_bucket(1) == "1"
    assert usage.household_bucket(2) == "2"
    assert usage.household_bucket(3) == "3"
    assert usage.household_bucket(4) == "4+"
    assert usage.household_bucket(9) == "4+"
    assert usage.format_ha_os_major("2026.12.1") == "ha_2026_12"
    assert usage.format_ha_os_major("2026.3.0b1") == "ha_2026_3"
    assert usage.format_ha_os_major("invalid") is None

    hass = FakeHass(boxes={"tv1": FakeBox(is_pro=True), "tv2": FakeBox(is_pro=False)})
    store = FakeStore()
    sent = []
    now_box = [1796126400]  # 2026-12-01T12:00:00Z

    async def fake_send(payload):
        sent.append(payload)

    t = usage.UsageTracker(hass, store=store, sender=fake_send, clock=lambda: now_box[0])
    assert await t.async_is_enabled() is False

    # Disabled by default -> zero network calls
    await t.async_record_setup()
    await t.async_record_activity("camera_alert")
    assert sent == []

    # Opt in -> sends setup_complete once with household_tvs="2" and tier="pro"
    assert await t.async_set_enabled(True) is True
    assert len(sent) == 1
    assert sent[0]["v"] == 1
    assert sent[0]["event"] == "setup_complete"
    assert sent[0]["platform"] == "home_assistant"
    assert sent[0]["edition"] == "integration"
    assert sent[0]["tier"] == "pro"
    assert sent[0]["household_tvs"] == "2"
    assert "device_id" not in sent[0]

    # First real activity -> first_delivery + active_month (carrying camera_alert) + active_week
    sent.clear()
    now_box[0] += 120
    await t.async_record_activity("camera_alert")
    assert [p["event"] for p in sent] == ["first_delivery", "active_month", "active_week"]
    assert sent[1]["features"] == ["camera_alert"]
    assert "features" not in sent[2]

    # Week 2 (+8 days): retained_7d + active_week; buffer quick_controls for week 3
    sent.clear()
    now_box[0] += 8 * usage.DAY
    await t.async_record_activity("camera_alert")
    await t.async_record_activity("quick_controls")
    assert [p["event"] for p in sent] == ["retained_7d", "active_week"]
    assert "features" not in sent[1]

    # Week 3 (+15 days): active_week carries newly used month features once
    sent.clear()
    now_box[0] += 7 * usage.DAY
    await t.async_record_activity("timers")
    assert [p["event"] for p in sent] == ["active_week"]
    assert sent[0]["features"] == ["quick_controls", "timers"]

    # +35 days total (new month): retained_30d + active_month (month reset counts camera_alert) + active_week
    sent.clear()
    now_box[0] += 20 * usage.DAY
    await t.async_record_activity("camera_alert")
    assert [p["event"] for p in sent] == ["retained_30d", "active_month", "active_week"]
    assert sent[1]["features"] == ["camera_alert"]

    # Opt out -> persists disabled and clears features across reload
    sent.clear()
    assert await t.async_set_enabled(False) is True
    t2 = usage.UsageTracker(hass, store=store, sender=fake_send, clock=lambda: now_box[0])
    assert await t2.async_is_enabled() is False
    await t2.async_record_activity("camera_wall")
    assert sent == []
    print("PASS Home Assistant opt-in UsageTracker milestones, retention, household_tvs, monthly feature dedupe, and opt-out")


asyncio.run(run())
