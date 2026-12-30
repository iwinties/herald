"""Offline tests for Home Assistant optional anonymous usage statistics (Phases 3-4)."""
import asyncio
import json
import sys
import tempfile
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[2]))

from custom_components.herald import usage  # noqa: E402
from fake_herald import broken_storage  # noqa: E402

KEY = "herald.usage_stats"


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

    # B21: Opting out while POST #1 is in flight stops remaining staged payloads immediately.
    race_store = FakeStore()
    race_store.data = {"enabled": True, "setup_sent": True}
    race_sent = []
    first_started = asyncio.Event()
    release_first = asyncio.Event()

    async def slow_send(payload):
        race_sent.append(payload)
        if len(race_sent) == 1:
            first_started.set()
            await release_first.wait()

    t_race = usage.UsageTracker(hass, store=race_store, sender=slow_send, clock=lambda: now_box[0])
    task = asyncio.create_task(t_race.async_record_activity("camera_alert"))
    await first_started.wait()
    assert await t_race.async_set_enabled(False) is True
    release_first.set()
    await task
    assert [p["event"] for p in race_sent] == ["first_delivery"], race_sent
    print("PASS Home Assistant opt-in UsageTracker milestones, retention, household_tvs, monthly feature dedupe, and opt-out")


async def storage_errors(root):
    """A choice counts only when Home Assistant's real Store has it on disk, and an opt-out always wins."""
    from homeassistant.core import HomeAssistant

    hass = HomeAssistant(root)
    hass.data["herald"] = {"boxes": {"tv1": FakeBox(is_pro=True)}}
    file = Path(hass.config.path(".storage", KEY))
    file.parent.mkdir(parents=True)
    sent = []

    async def send(payload):
        sent.append(payload["event"])

    def restart():
        return usage.UsageTracker(hass, sender=send, clock=lambda: 1796126400)

    def saved(enabled):
        file.write_text(json.dumps({"version": 1, "minor_version": 1, "key": KEY,
                                    "data": {"enabled": enabled, "setup_sent": True}}))

    def on_disk():
        return json.loads(file.read_text())["data"]["enabled"]

    try:
        # Home Assistant logs a failed write and returns normally. The next try writes again.
        saved(True)
        tracker = restart()
        assert await tracker.async_is_enabled() is True
        with broken_storage(KEY, writes=True):
            assert await tracker.async_set_enabled(False) is False
            assert await tracker.async_set_enabled(False) is False
        assert on_disk() is True
        await tracker.async_record_activity("camera_alert")
        assert sent == [] and await tracker.async_is_enabled() is False
        assert await tracker.async_set_enabled(False) is True and on_disk() is False
        assert await restart().async_is_enabled() is False
        print("PASS an opt-out that never reached the disk is reported, and the next try writes it")

        # Neither the first read nor the write works. Later the old opt-in can be read again.
        saved(True)
        tracker = restart()
        with broken_storage(KEY, writes=True, reads=True):
            assert await tracker.async_is_enabled() is False
            assert await tracker.async_set_enabled(False) is False
        await tracker.async_record_activity("camera_alert")
        await tracker.async_record_setup()
        assert sent == [] and await tracker.async_is_enabled() is False, sent
        assert await tracker.async_set_enabled(False) is True and on_disk() is False
        print("PASS an opt-out that could not be saved wins over the opt-in read later")

        # Saved, but it can't be read back: not certain, so it is not reported as saved.
        saved(True)
        tracker = restart()
        with broken_storage(KEY, reads=True):
            assert await tracker.async_set_enabled(False) is False
        assert await tracker.async_set_enabled(False) is True and on_disk() is False

        # A failed opt-in stays off, even when it did reach the disk. Then opting out must still write.
        saved(False)
        tracker = restart()
        assert await tracker.async_is_enabled() is False
        with broken_storage(KEY, writes=True):
            assert await tracker.async_set_enabled(True) is False
        await tracker.async_record_activity("camera_alert")
        with broken_storage(KEY, reads=True):
            assert await tracker.async_set_enabled(True) is False
        await tracker.async_record_activity("camera_alert")
        assert sent == [] and on_disk() is True
        assert await tracker.async_set_enabled(False) is True and on_disk() is False

        # Only opting in again ends it.
        assert await tracker.async_set_enabled(True) is True and on_disk() is True
        await tracker.async_record_activity("camera_alert")
        assert "first_delivery" in sent and await restart().async_is_enabled() is True
        print("PASS a failed opt-in stays off until a later one is saved")
    finally:
        await hass.async_stop(force=True)


asyncio.run(run())
with tempfile.TemporaryDirectory() as tmp:
    asyncio.run(storage_errors(tmp))
