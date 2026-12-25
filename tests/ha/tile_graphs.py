"""Graphs on sensor tiles, read from Home Assistant's Recorder, and both kinds of media on a saved panel."""

import asyncio
from datetime import timedelta
from io import BytesIO
import time
from types import SimpleNamespace
from unittest.mock import patch

from PIL import Image

from fake_herald import action, pair, run, until


async def exercise(hass, a, b, root):
    from homeassistant.components import recorder
    from homeassistant.components.recorder.db_schema import Statistics, StatisticsShortTerm
    from homeassistant.components.recorder.models import StatisticMeanType
    from homeassistant.components.recorder.tasks import ImportStatisticsTask
    from homeassistant.util import dt as dt_util

    from custom_components.herald import tile_media as tm

    out = BytesIO()
    Image.new("RGB", (64, 48), (200, 60, 40)).save(out, "JPEG")
    attrs = {"friendly_name": "Temperature", "unit_of_measurement": "°C"}
    hass.states.async_set("light.den", "on", {"friendly_name": "Lamp"})
    hass.states.async_set("switch.fan", "off", {"friendly_name": "Fan"})
    a.flags.update(a.policy(license="pro"), panels_v1=True, viewing_v1=True, viewing_mode="normal")
    entry = await pair(hass, a)
    box = entry.runtime_data
    quick, media = box.quick_controls, box.tile_media
    overrides = {"light.den": {"picture": {"source": "camera", "camera": "camera.door"}}, "sensor.temp": {"graph": "1h"}}

    def chip(entity_id):
        return a.chips.get(quick._chip_id(entity_id)) or {}

    async def idle():
        await hass.async_block_till_done()
        await until(lambda: all(t.task is None or t.task.done() for t in media._tiles.values()))
        await hass.async_block_till_done()

    def options(overrides, tiles=("light.den", "sensor.temp")):
        hass.config_entries.async_update_entry(entry, options={
            **entry.options, "quick_controls": list(tiles), "quick_controls_overrides": overrides,
            "quick_controls_appearance": "quick_control"})

    async def snapshot(_hass, _entity_id, **_kw):
        return SimpleNamespace(content=out.getvalue())

    with patch.object(tm.camera, "async_get_image", snapshot):
        # (1) Graphs from the Recorder.
        instance = recorder.get_instance(hass)
        now = time.time()
        for minutes, value in ((50, "10"), (40, "20"), (30, "unavailable"), (20, "30"), (10, "20"), (1, "20.5")):
            hass.states.async_set("sensor.temp", value, attrs, timestamp=now - minutes * 60)
        await hass.async_block_till_done()
        await instance.async_block_till_done()
        options(overrides)
        await until(lambda: chip("sensor.temp").get("graph"))
        points = chip("sensor.temp")["graph"]["points"]
        assert len(points) == 48 and points[0] is None and {0, 500, 1000} <= set(points), points
        # A quarter of the hour without a value.
        assert None in points[24:32] and points[8] == 0 and points[-3] == 500, points
        assert chip("sensor.temp")["tile_size"] == "medium" and "meter" not in chip("sensor.temp")
        await idle()
        with patch.object(tm, "_read_graph", side_effect=AssertionError("read too early")):
            media.refresh()
            await idle()
        assert chip("sensor.temp")["graph"]["points"] == points
        print("PASS a sensor's last hour is drawn from recorded states, with a gap where it was unavailable")

        meta = {"mean_type": StatisticMeanType.ARITHMETIC, "has_sum": False, "name": None, "source": "recorder",
                "statistic_id": "sensor.temp", "unit_class": "temperature", "unit_of_measurement": "°C"}
        hour = dt_util.utcnow().replace(minute=0, second=0, microsecond=0)
        week = [{"start": hour - timedelta(hours=h), "mean": float(168 - h)} for h in range(1, 168)]
        day = [{"start": hour - timedelta(minutes=5 * m), "mean": float(m % 7)} for m in range(1, 280)]
        instance.queue_task(ImportStatisticsTask(meta, week, Statistics))
        instance.queue_task(ImportStatisticsTask(meta, day, StatisticsShortTerm))
        await instance.async_block_till_done()
        for period, check in (("7d", lambda p: p == sorted(p) and p[0] == 0 and p[-1] == 1000),
                              ("24h", lambda p: p.count(None) <= 3 and 1000 in p)):
            options({**overrides, "sensor.temp": {"graph": period}})
            await until(lambda: media._tiles["sensor.temp"].period == period and media._tiles["sensor.temp"].points)
            await idle()
            got = chip("sensor.temp")["graph"]["points"]
            assert len(got) == 48 and check(got), (period, got)
        # A meter that only counts up has a state and no mean.
        meter = {**meta, "mean_type": StatisticMeanType.NONE, "has_sum": True, "statistic_id": "sensor.energy",
                 "unit_class": "energy", "unit_of_measurement": "kWh"}
        rows = [{"start": row["start"], "state": row["mean"], "sum": row["mean"]} for row in week]
        instance.queue_task(ImportStatisticsTask(meter, rows, Statistics))
        for _ in range(100):  # The recorder does not say when an import is stored.
            points = await instance.async_add_executor_job(tm._read_graph, hass, "sensor.energy", "7d")
            if points:
                break
            await asyncio.sleep(0.05)
        assert points and points == sorted(points) and points[0] == 0 and points[-1] == 1000, points
        print("PASS a day and a week are drawn from statistics, also for a meter that only counts up")

        # (2) No graph: text, dates, an unavailable sensor, a database that fails.
        hass.states.async_set("sensor.temp", "unavailable", attrs)
        await until(lambda: chip("sensor.temp").get("graph") is None)
        for value, more in (("raining", {}), ("5", {"device_class": "timestamp"})):
            hass.states.async_set("sensor.temp", value, {**attrs, **more})
            media._tiles["sensor.temp"].graph_at = None
            media.refresh()
            await idle()
            assert "graph" not in chip("sensor.temp"), chip("sensor.temp")
        hass.states.async_set("sensor.temp", "21", attrs)
        with patch.object(tm, "_read_graph", side_effect=RuntimeError("database is locked")):
            media.refresh()
            await idle()
            assert "graph" not in chip("sensor.temp")
        media._tiles["sensor.temp"].graph_at = None
        media.refresh()
        await until(lambda: chip("sensor.temp").get("graph"))
        print("PASS a sensor without numbers has no graph, and a database error only hides it")

        # (3) Saved panels carry both from their first moment on the TV.
        await idle()

        def activated():
            bodies = [body for method, path, body in a.calls if (method, path) == ("PUT", "panels/active")]
            return {row["id"]: row for row in bodies[-1]["chips"]} if bodies else {}

        panels = quick.panels
        await panels.edit("save_as", panels.describe()["revision"], panel_id="night", name="Night")
        await until(lambda: quick._chip_id("sensor.temp").startswith("qp_"))
        for step in ("night", "default"):
            if step == "default":
                await action(hass, "select_quick_controls_panel", device_id=[box.device_id], panel_id="default")
            assert panels.describe()["active"] == step
            assert activated()[quick._chip_id("light.den")]["picture"], (step, activated())
            assert activated()[quick._chip_id("sensor.temp")]["graph"], (step, activated())
            await idle()
            assert chip("light.den").get("picture") and chip("sensor.temp").get("graph")
        print("PASS a saved panel is sent with its pictures and graphs already on it")

        # (4) Turning everything off stops the work.
        options({})
        await until(lambda: not media._tiles and not media._unsub)
        await until(lambda: chip("light.den") and not any(r.get("picture") or r.get("graph") for r in a.chips.values()))
        assert await hass.config_entries.async_unload(entry.entry_id)
        assert not media._unsub
        print("PASS without pictures and graphs nothing is watched, and unloading leaves nothing behind")


if __name__ == "__main__":
    run(exercise, config={"recorder": {"commit_interval": 0}})
