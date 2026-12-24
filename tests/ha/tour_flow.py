"""Real offline Home Assistant tests for tour_catalog and Options > Camera tours."""

from copy import deepcopy
from types import MappingProxyType
from unittest.mock import patch

import yaml
from homeassistant.helpers import translation

from fake_herald import pair, run, step

ALL_TOUR_ERRORS = (
    "tour_invalid",
    "tour_missing",
    "tour_unavailable",
    "tour_conflict",
    "tour_locked",
    "tour_denied",
    "tour_busy",
)


def _schema_options(schema, field_name):
    for key, val in schema.schema.items():
        if getattr(key, "schema", key) == field_name:
            return val.config["options"]
    raise AssertionError(f"field {field_name!r} not in schema {schema}")


def _suggested_value(schema, field_name):
    for key in schema.schema:
        if getattr(key, "schema", key) == field_name:
            desc = getattr(key, "description", None)
            if isinstance(desc, dict) and "suggested_value" in desc:
                return desc["suggested_value"]
            return None
    raise AssertionError(f"field {field_name!r} not in schema {schema}")


def _pro_allowances():
    return {
        "baseline": "current",
        "status_chips": 12,
        "quick_controls": 10,
        "custom_looks": 32,
        "card_buttons": 6,
        "phone_replies": 4,
        "wall_cells": 9,
        "rotation": True,
        "timed_pages": True,
        "preload_all": True,
        "panels": 8,
    }


def _free_allowances(baseline="current"):
    existing = baseline == "existing"
    return {
        "baseline": baseline,
        "status_chips": 12 if existing else 3,
        "quick_controls": 3 if existing else 2,
        "custom_looks": 32 if existing else 3,
        "card_buttons": 4 if existing else 2,
        "phone_replies": 4 if existing else 2,
        "wall_cells": 9 if existing else 4,
        "rotation": existing,
        "timed_pages": existing,
        "preload_all": existing,
        "panels": 1,
    }


class SyntheticTourManager:
    """In-memory synthetic box.tours manager obeying the T15 parent interface."""

    def __init__(self, *, supported=True, paid=False, guest=False, items=None):
        self._supported = supported
        self._paid = paid
        self._guest = guest
        self.revision = 0
        self.items = deepcopy(items) if items else []
        self.save_calls = []
        self.next_snapshot_error = None
        self.next_save_error = None
        self.flip_guest_on_save_error = False

    @property
    def supported(self) -> bool:
        return self._supported

    @supported.setter
    def supported(self, value: bool) -> None:
        self._supported = bool(value)

    @property
    def paid(self) -> bool:
        return self._paid

    @paid.setter
    def paid(self, value: bool) -> None:
        self._paid = bool(value)

    @property
    def guest(self) -> bool:
        return self._guest

    @guest.setter
    def guest(self, value: bool) -> None:
        self._guest = bool(value)

    def _is_pure_deletion_or_same(self, candidate):
        if len(candidate) > len(self.items):
            return False
        pos = 0
        for row in candidate:
            while pos < len(self.items) and self.items[pos]["id"] != row["id"]:
                pos += 1
            if pos == len(self.items) or self.items[pos] != row:
                return False
            pos += 1
        return True

    def snapshot(self):
        from custom_components.herald.tour_catalog import TourError, validate

        if self.next_snapshot_error is not None:
            key = self.next_snapshot_error
            self.next_snapshot_error = None
            raise TourError(key)
        return validate({"v": 1, "revision": self.revision, "items": self.items})

    async def save(self, revision, items):
        from custom_components.herald.tour_catalog import TourError, validate

        self.save_calls.append({"revision": revision, "items": deepcopy(items)})
        if self.next_save_error is not None:
            key = self.next_save_error
            self.next_save_error = None
            if self.flip_guest_on_save_error:
                self.flip_guest_on_save_error = False
                self._guest = True
            raise TourError(key)
        if not self._supported:
            raise TourError("tour_unavailable")
        if self._guest:
            raise TourError("tour_denied")
        if type(revision) is not int or revision != self.revision:
            raise TourError("tour_conflict")
        candidate = validate({"v": 1, "revision": revision, "items": items})
        if not self._paid and not self._is_pure_deletion_or_same(candidate["items"]):
            raise TourError("tour_locked")
        self.items = deepcopy(candidate["items"])
        self.revision += 1
        return validate({"v": 1, "revision": self.revision, "items": self.items})


def _assert_tour_error(fn, expected_key=None):
    from custom_components.herald.tour_catalog import TourError

    try:
        fn()
    except TourError as exc:
        if expected_key is not None:
            assert exc.translation_key == expected_key, (expected_key, exc.translation_key)
        assert exc.translation_domain == "herald"
        return exc
    raise AssertionError(f"Expected TourError({expected_key!r}) but succeeded")


def _test_catalog_pure():
    from custom_components.herald import tour_catalog as tc

    assert tc.COLLECTION == "herald_tours"

    # TourError sets translation_key for every known key and falls back safely.
    for key in ALL_TOUR_ERRORS:
        err = tc.TourError(key)
        assert err.translation_domain == "herald"
        assert err.translation_key == key
        assert tc.tour_error_key(err) == key
    unknown = tc.TourError("rtsp://secret@10.0.0.1/live")
    assert unknown.translation_key == "tour_unavailable"
    assert "rtsp" not in str(unknown)

    # collection() default and deep copy.
    d1 = tc.collection(None)
    assert d1 == {"v": 1, "revision": 0, "items": []}
    d1["items"].append({"mutated": True})
    assert tc.collection({}) == {"v": 1, "revision": 0, "items": []}
    assert tc.collection({tc.COLLECTION: None}) == {"v": 1, "revision": 0, "items": []}
    _assert_tour_error(lambda: tc.collection(["not-a-mapping"]), "tour_invalid")

    valid_rotate = {
        "id": "watch_three",
        "name": "  Porch & Yard  ",
        "mode": "rotate",
        "feeds": ["camera.porch", "camera.driveway", "camera.yard"],
        "interval": 15,
        "preload": "next",
        "start": "minimized",
    }
    valid_wall_default_max = {
        "id": "Wall-01.main",
        "name": "All Outside",
        "mode": "wall",
        "feeds": ["camera.porch", "camera.driveway"],
        "interval": 60,
        "preload": "on_demand",
        "start": "expanded",
    }
    book_in = {"v": 1, "revision": 2147483647, "items": [valid_rotate, valid_wall_default_max]}
    out = tc.validate(book_in)
    assert out["items"][0]["name"] == "Porch & Yard"
    assert "max" not in out["items"][0]
    assert out["items"][1]["max"] == 4
    # Deep copy check: mutating out must not affect input.
    out["items"][0]["feeds"].append("camera.extra")
    assert len(book_in["items"][0]["feeds"]) == 3

    # Works on MappingProxyType (HA ConfigEntry.options).
    proxied = MappingProxyType({tc.COLLECTION: deepcopy(book_in)})
    from_proxy = tc.collection(proxied)
    assert from_proxy["items"][0]["id"] == "watch_three"

    # Strict closed v1 and revision bounds (exclude booleans!).
    for bad_book in (
        None,
        [],
        {"v": 1, "revision": 0, "items": [], "extra": 1},
        {"v": 2, "revision": 0, "items": []},
        {"v": True, "revision": 0, "items": []},
        {"v": 1, "revision": True, "items": []},
        {"v": 1, "revision": False, "items": []},
        {"v": 1, "revision": -1, "items": []},
        {"v": 1, "revision": 2147483648, "items": []},
        {"v": 1, "revision": 1.0, "items": []},
        {"v": 1, "revision": 0, "items": "bad"},
    ):
        _assert_tour_error(lambda b=bad_book: tc.validate(b), "tour_invalid")

    # Duplicate IDs and >8 tours -> tour_conflict.
    dup_book = {"v": 1, "revision": 1, "items": [deepcopy(valid_rotate), deepcopy(valid_rotate)]}
    _assert_tour_error(lambda: tc.validate(dup_book), "tour_conflict")

    nine_items = [{**deepcopy(valid_rotate), "id": f"tour_{i}", "name": f"Tour {i}"} for i in range(9)]
    _assert_tour_error(lambda: tc.validate({"v": 1, "revision": 0, "items": nine_items}), "tour_conflict")
    assert len(tc.validate({"v": 1, "revision": 0, "items": nine_items[:8]})["items"]) == 8

    # Strict item field checks.
    def item_with(**changes):
        base = deepcopy(valid_rotate)
        base.update(changes)
        return {"v": 1, "revision": 0, "items": [base]}

    for bad_item_book in (
        item_with(extra="nope"),
        item_with(id=""),
        item_with(id=".leading_dot"),
        item_with(id="a" * 65),
        item_with(id="bad id"),
        item_with(id="bad\n"),
        item_with(name=""),
        item_with(name="   "),
        item_with(name="a" * 41),
        item_with(name="\U0001F3E0" * 21),  # 42 UTF-16 code units
        item_with(name="Front\nYard"),
        item_with(name="Front\u200bYard"),  # invisible ZWSP
        item_with(name="Front\u202eYard"),  # bidi override
        item_with(name="Front\ufeffYard"),  # BOM
        item_with(name="Front\u00adYard"),  # soft hyphen
        item_with(name="Front\ud800Yard"),  # lone surrogate
        item_with(name="<b>Porch</b>"),
        item_with(name="[Porch](x)"),
        item_with(name="Porch *1*"),
        item_with(name="user@host"),
        item_with(name="https://cam.local/live"),
        item_with(name="rtsp://10.0.0.2/h264"),
        item_with(name="HRLD1.payload.sig"),
        item_with(name="Bearer secret123"),
        item_with(name="password=abc"),
        item_with(name="token = xyz"),
        item_with(mode="single"),
        item_with(feeds=[]),
        item_with(feeds=["camera.a"] * 2),
        item_with(feeds=[f"camera.c{i}" for i in range(17)]),
        item_with(feeds=["light.porch"]),
        item_with(feeds=["rtsp://10.0.0.1/live"]),
        item_with(feeds=["camera.Front"]),
        item_with(feeds=["camera.front\n"]),
        item_with(feeds=("camera.front",)),
        item_with(interval=4),
        item_with(interval=601),
        item_with(interval=True),
        item_with(interval=15.0),
        item_with(preload="fast"),
        item_with(max=4),  # rotate cannot carry max
        item_with(max=None),
        item_with(start="fullscreen"),
    ):
        _assert_tour_error(lambda b=bad_item_book: tc.validate(b), "tour_invalid")

    # 20 astral emoji = exactly 40 UTF-16 code units -> allowed!
    assert tc.validate(item_with(name="\U0001F3E0" * 20))["items"][0]["name"] == "\U0001F3E0" * 20

    # Wall preload/max validation.
    def wall_with(**changes):
        base = deepcopy(valid_wall_default_max)
        base.update(changes)
        return {"v": 1, "revision": 0, "items": [base]}

    assert tc.validate(wall_with(max=1))["items"][0]["max"] == 1
    assert tc.validate(wall_with(max=9))["items"][0]["max"] == 9
    for bad_wall in (
        wall_with(preload="next"),
        wall_with(preload="all"),
        wall_with(max=0),
        wall_with(max=10),
        wall_with(max=True),
        wall_with(max=4.0),
        wall_with(max=None),
    ):
        _assert_tour_error(lambda b=bad_wall: tc.validate(b), "tour_invalid")

    # 65,536-byte JSON cap enforcement.
    huge_feeds = [f"camera.{'x' * 500}_{i}" for i in range(16)]
    huge_items = [
        {**deepcopy(valid_rotate), "id": f"big_{j}", "name": f"Big {j}", "feeds": huge_feeds}
        for j in range(8)
    ]
    _assert_tour_error(lambda: tc.validate({"v": 1, "revision": 0, "items": huge_items}), "tour_invalid")
    print("PASS pure tour_catalog schema, UTF-16, security, deep-copy and 64 KiB checks")


async def exercise(hass, a, b, root):
    from custom_components.herald import tour_catalog as tc

    _test_catalog_pure()

    entry = await pair(hass, a)
    box = entry.runtime_data
    options_mgr = hass.config_entries.options

    # Register synthetic cameras in HA state machine (never acquired/streamed).
    for cam, friendly in (
        ("camera.porch", "Porch"),
        ("camera.driveway", "Driveway"),
        ("camera.yard", "Backyard"),
        ("camera.garage", "Garage"),
    ):
        hass.states.async_set(cam, "idle", {"friendly_name": friendly})

    # Record baseline TV HTTP traffic so we prove zero remote/camera calls from this flow.
    baseline_tv_calls = len(a.calls)
    with (
        patch.object(box, "tours", None),
        patch(
            "homeassistant.components.camera.async_get_stream_source",
            side_effect=AssertionError("Camera tours flow must never acquire streams"),
        ),
        patch(
            "homeassistant.components.camera.async_get_image",
            side_effect=AssertionError("Camera tours flow must never fetch camera images"),
        ),
    ):
        await _exercise_flows(hass, a, entry, box, options_mgr, tc, baseline_tv_calls)


async def _exercise_flows(hass, a, entry, box, options_mgr, tc, baseline_tv_calls):
    async def open_options(target_entry=entry, *, context=None):
        return await options_mgr.async_init(target_entry.entry_id, context=context)

    async def configure(flow, payload):
        return await options_mgr.async_configure(flow["flow_id"], payload)

    # 1. Route gating: hidden without tours_v1, without box.tours, when unsupported, or on Speakers.
    init_legacy = await open_options()
    assert "camera_tours" not in init_legacy["menu_options"], init_legacy
    options_mgr.async_abort(init_legacy["flow_id"])

    box.data["tours_v1"] = True
    init_no_mgr = await open_options()
    assert "camera_tours" not in init_no_mgr["menu_options"], init_no_mgr
    options_mgr.async_abort(init_no_mgr["flow_id"])

    mgr = SyntheticTourManager(supported=False, paid=True)
    box.tours = mgr
    init_unsupported = await open_options()
    assert "camera_tours" not in init_unsupported["menu_options"], init_unsupported
    options_mgr.async_abort(init_unsupported["flow_id"])

    mgr.supported = True
    box.data["tours_v1"] = False
    init_flag_false = await open_options()
    assert "camera_tours" not in init_flag_false["menu_options"], init_flag_false
    options_mgr.async_abort(init_flag_false["flow_id"])

    speakers_flow = await hass.config_entries.flow.async_init(
        "herald", context={"source": "user"}
    )
    speakers_entry = (await step(hass, speakers_flow, {"next_step_id": "speakers"}))["result"]
    speakers_init = await open_options(speakers_entry)
    assert set(speakers_init["menu_options"]) == {"speakers", "voice", "pro"}
    options_mgr.async_abort(speakers_init["flow_id"])

    box.data["tours_v1"] = True
    init_ready = await open_options()
    assert "camera_tours" in init_ready["menu_options"], init_ready
    assert "quick_controls" in init_ready["menu_options"]
    assert "studio" in init_ready["menu_options"]
    options_mgr.async_abort(init_ready["flow_id"])
    print("PASS route gating hides Camera tours on unsupported TVs and Speakers")

    # 2. Free tier: both New Free and Existing/Original Free show inline preview, Play-safe copy, no writes.
    external_marker = {"keep": "untouched"}
    hass.config_entries.async_update_entry(
        entry, options={"quick_controls": ["light.lamp"], "external_marker": external_marker}
    )
    await hass.async_block_till_done()
    before_options = dict(entry.options)
    baseline_tv_calls = len(a.calls)

    mgr.paid = False
    box.data["pro"] = False
    box.data["edition"] = "standard"
    box.data["allowances_v1"] = _free_allowances("current")
    box.data["free_card_buttons"] = 2
    box.data["max_card_buttons"] = 6

    f_init = await open_options()
    free_new = await configure(f_init, {"next_step_id": "camera_tours"})
    assert free_new["type"] == "menu" and free_new["step_id"] == "tours_free", free_new
    assert free_new["menu_options"] == ["pro", "init"]
    assert "watch_three" in free_new["description_placeholders"]["summary"]
    assert "herald.run_camera_tour" in free_new["description_placeholders"]["summary"]
    assert "herald.tbrkr.co" in free_new["description_placeholders"]["pro_hint"]
    assert mgr.save_calls == [] and dict(entry.options) == before_options
    options_mgr.async_abort(free_new["flow_id"])

    # Original/Existing Free STILL requires TV Pro for HA-owned named tours.
    box.data["allowances_v1"] = _free_allowances("existing")
    box.data["free_card_buttons"] = 4
    f_exist_init = await open_options()
    free_exist = await configure(f_exist_init, {"next_step_id": "camera_tours"})
    assert free_exist["step_id"] == "tours_free"
    assert free_exist["menu_options"] == ["pro", "init"]
    assert "original Free" in free_exist["description_placeholders"]["summary"]
    options_mgr.async_abort(free_exist["flow_id"])

    # Play edition has Google Play copy with no external pay link.
    box.data["edition"] = "play"
    f_play_init = await open_options()
    free_play = await configure(f_play_init, {"next_step_id": "camera_tours"})
    assert free_play["step_id"] == "tours_free"
    assert "Google Play" in free_play["description_placeholders"]["pro_hint"]
    assert "herald.tbrkr.co" not in free_play["description_placeholders"]["pro_hint"]
    options_mgr.async_abort(free_play["flow_id"])
    box.data["edition"] = "standard"

    # Damaged allowances_v1 refreshes once and fails closed with refresh_tv without claiming payment.
    a.flags["tours_v1"] = True
    a.flags["allowances_v1"] = "damaged"
    box.data["allowances_v1"] = "damaged"
    bad_init = await open_options()
    bad_step = await configure(bad_init, {"next_step_id": "camera_tours"})
    assert bad_step["type"] == "form" and bad_step["step_id"] == "tours_unavailable"
    assert bad_step["errors"]["base"] == "refresh_tv"
    back_from_bad = await configure(bad_step, {})
    assert back_from_bad["type"] == "menu" and back_from_bad["step_id"] == "init"
    options_mgr.async_abort(back_from_bad["flow_id"])
    a.flags.pop("allowances_v1", None)
    print("PASS New Free, Original Free, Play copy and damaged allowance guard")

    # 3. Enable Pro and exercise Three-camera watch starter, create, edit/rename, reorder, duplicate, YAML, delete.
    mgr.paid = True
    box.data["pro"] = True
    box.data["allowances_v1"] = _pro_allowances()
    box.data["free_card_buttons"] = 2
    box.data["max_card_buttons"] = 6
    box.data["viewing_mode"] = "normal"

    pro_init = await open_options()
    overview = await configure(pro_init, {"next_step_id": "camera_tours"})
    assert overview["type"] == "menu" and overview["step_id"] == "camera_tours"
    assert overview["menu_options"] == ["tours_create", "tours_starter", "init"]

    # 3a. Three-camera watch starter: pre-filled defaults, EMPTY camera picker, never auto-binds entities!
    starter_form = await configure(overview, {"next_step_id": "tours_starter"})
    assert starter_form["type"] == "form" and starter_form["step_id"] == "tours_starter"
    assert _suggested_value(starter_form["data_schema"], "tour_id") == "watch_three"
    assert _suggested_value(starter_form["data_schema"], "name") == "Three-camera watch"
    assert _suggested_value(starter_form["data_schema"], "mode") == "rotate"
    assert _suggested_value(starter_form["data_schema"], "interval") == 15
    assert _suggested_value(starter_form["data_schema"], "preload") == "next"
    assert _suggested_value(starter_form["data_schema"], "start") == "minimized"
    assert _suggested_value(starter_form["data_schema"], "feeds") is None

    # Submitting starter with empty cameras fails validation cleanly without calling save.
    empty_feeds = await configure(
        starter_form,
        {
            "name": "Three-camera watch",
            "tour_id": "watch_three",
            "feeds": [],
            "mode": "rotate",
            "interval": 15,
            "max": 4,
            "preload": "next",
            "start": "minimized",
        },
    )
    assert empty_feeds["errors"] == {"feeds": "tour_invalid"}
    assert mgr.save_calls == []

    # Save starter with 3 chosen cameras -> omits max on rotate, preserves exact order, passes revision 0.
    after_starter = await configure(
        empty_feeds,
        {
            "name": "Three-camera watch",
            "tour_id": "watch_three",
            "feeds": ["camera.porch", "camera.driveway", "camera.yard"],
            "mode": "rotate",
            "interval": 15.0,  # HA NumberSelector float
            "max": 4.0,
            "preload": "next",
            "start": "minimized",
        },
    )
    assert after_starter["type"] == "menu" and after_starter["step_id"] == "camera_tours"
    assert len(mgr.save_calls) == 1
    assert mgr.save_calls[-1]["revision"] == 0
    assert mgr.items == [
        {
            "id": "watch_three",
            "name": "Three-camera watch",
            "mode": "rotate",
            "feeds": ["camera.porch", "camera.driveway", "camera.yard"],
            "interval": 15,
            "preload": "next",
            "start": "minimized",
        }
    ]
    assert dict(entry.options) == before_options  # No direct config entry writes!

    # 3b. Create custom wall tour with validation checks (secrets, bad ID, duplicate ID, missing camera, wall preload).
    create_form = await configure(after_starter, {"next_step_id": "tours_create"})
    assert create_form["step_id"] == "tours_create"

    bad_secret = await configure(
        create_form,
        {
            "name": "HRLD1.secret.token",
            "tour_id": "https://evil.example/x",
            "feeds": ["camera.porch"],
            "mode": "rotate",
            "interval": 15,
            "max": 4,
            "preload": "next",
            "start": "minimized",
        },
    )
    assert bad_secret["errors"] == {"name": "tour_invalid", "tour_id": "tour_invalid"}
    assert "HRLD1" not in str(bad_secret) and "evil.example" not in str(bad_secret)

    bad_dup_id = await configure(
        bad_secret,
        {
            "name": "Yard Wall",
            "tour_id": "watch_three",
            "feeds": ["camera.porch", "camera.driveway"],
            "mode": "wall",
            "interval": 30,
            "max": 6,
            "preload": "next",
            "start": "expanded",
        },
    )
    assert bad_dup_id["errors"] == {"tour_id": "tour_conflict", "preload": "tour_wall_preload"}

    bad_missing_cam = await configure(
        bad_dup_id,
        {
            "name": "Yard Wall",
            "tour_id": "yard_wall",
            "feeds": ["camera.porch", "camera.ghost_cam"],
            "mode": "wall",
            "interval": 30,
            "max": 6,
            "preload": "on_demand",
            "start": "expanded",
        },
    )
    assert bad_missing_cam["errors"] == {"feeds": "tour_camera_missing"}

    # Auto-generated ID from name + valid wall max 6 + on_demand succeeds.
    after_wall = await configure(
        bad_missing_cam,
        {
            "name": "Yard Wall",
            "feeds": ["camera.porch", "camera.driveway", "camera.yard", "camera.garage"],
            "mode": "wall",
            "interval": 30,
            "max": 6,
            "preload": "on_demand",
            "start": "expanded",
        },
    )
    assert after_wall["step_id"] == "camera_tours"
    assert mgr.save_calls[-1]["revision"] == 1
    assert mgr.items[1] == {
        "id": "yard_wall",
        "name": "Yard Wall",
        "mode": "wall",
        "feeds": ["camera.porch", "camera.driveway", "camera.yard", "camera.garage"],
        "interval": 30,
        "preload": "on_demand",
        "start": "expanded",
        "max": 6,
    }

    # 3c. Edit & rename preserves stable automation ID.
    edit_pick = await configure(after_wall, {"next_step_id": "tours_edit"})
    assert edit_pick["step_id"] == "tours_edit"
    edit_form = await configure(edit_pick, {"tour_id": "watch_three"})
    assert edit_form["step_id"] == "tours_edit_form"
    assert edit_form["description_placeholders"]["tour_id"] == "watch_three"
    after_edit = await configure(
        edit_form,
        {
            "name": "Front Perimeter",
            "feeds": ["camera.porch", "camera.driveway", "camera.yard"],
            "mode": "rotate",
            "interval": 20,
            "max": 4,
            "preload": "all",
            "start": "expanded",
        },
    )
    assert after_edit["step_id"] == "camera_tours"
    assert mgr.save_calls[-1]["revision"] == 2
    assert mgr.items[0] == {
        "id": "watch_three",  # Stable automation ID!
        "name": "Front Perimeter",
        "mode": "rotate",
        "feeds": ["camera.porch", "camera.driveway", "camera.yard"],
        "interval": 20,
        "preload": "all",
        "start": "expanded",
    }

    # 3d. Reorder selected feeds (duplicate check + real permutation).
    reorder_pick = await configure(after_edit, {"next_step_id": "tours_reorder"})
    assert reorder_pick["step_id"] == "tours_reorder"
    reorder_form = await configure(reorder_pick, {"tour_id": "watch_three"})
    assert reorder_form["step_id"] == "tours_reorder_form"
    bad_reorder = await configure(
        reorder_form,
        {
            "camera_1": "camera.yard",
            "camera_2": "camera.yard",
            "camera_3": "camera.porch",
        },
    )
    assert bad_reorder["errors"] == {"camera_2": "tour_duplicate_camera"}

    after_reorder = await configure(
        bad_reorder,
        {
            "camera_1": "camera.yard",
            "camera_2": "camera.porch",
            "camera_3": "camera.driveway",
        },
    )
    assert after_reorder["step_id"] == "camera_tours"
    assert mgr.save_calls[-1]["revision"] == 3
    assert mgr.items[0]["feeds"] == ["camera.yard", "camera.porch", "camera.driveway"]

    # 3e. Duplicate tour into a new slot.
    dup_form = await configure(after_reorder, {"next_step_id": "tours_duplicate"})
    assert dup_form["step_id"] == "tours_duplicate"
    after_dup = await configure(
        dup_form,
        {"source": "watch_three", "name": "Night Patrol", "tour_id": "night_patrol"},
    )
    assert after_dup["step_id"] == "camera_tours"
    assert mgr.save_calls[-1]["revision"] == 4
    assert [t["id"] for t in mgr.items] == ["watch_three", "yard_wall", "night_patrol"]
    assert mgr.items[2]["feeds"] == ["camera.yard", "camera.porch", "camera.driveway"]

    # 3f. Copyable YAML for every action with explicit device target.
    for tour_action in tc.TOUR_ACTIONS:
        yaml_pick = await configure(after_dup, {"next_step_id": "tours_yaml"})
        assert yaml_pick["step_id"] == "tours_yaml"
        yaml_show = await configure(
            yaml_pick, {"tour_id": "watch_three", "action": tour_action}
        )
        assert yaml_show["step_id"] == "tours_yaml_show"
        raw_yaml = yaml_show["description_placeholders"]["yaml"]
        parsed = yaml.safe_load(raw_yaml.split("```yaml\n")[1].split("```")[0])
        assert parsed == {
            "action": "herald.run_camera_tour",
            "target": {"device_id": box.device_id},
            "data": {"tour_id": "watch_three", "action": tour_action},
        }
        after_dup = await configure(yaml_show, {})
        assert after_dup["step_id"] == "camera_tours"

    # 3g. Delete requires explicit confirmation checkbox.
    del_pick = await configure(after_dup, {"next_step_id": "tours_delete"})
    del_confirm = await configure(del_pick, {"tour_id": "night_patrol"})
    assert del_confirm["step_id"] == "tours_delete_confirm"
    assert del_confirm["description_placeholders"]["tour_id"] == "night_patrol"
    no_confirm = await configure(del_confirm, {"confirm": False})
    assert no_confirm["errors"] == {"confirm": "tour_confirm"}
    assert len(mgr.items) == 3

    after_del = await configure(no_confirm, {"confirm": True})
    assert after_del["step_id"] == "camera_tours"
    assert mgr.save_calls[-1]["revision"] == 5
    assert [t["id"] for t in mgr.items] == ["watch_three", "yard_wall"]
    options_mgr.async_abort(after_del["flow_id"])
    print("PASS starter, create, edit/rename, reorder, duplicate, YAML and confirmed delete")

    # 4. Missing camera in an existing tour displays warning cleanly and never blocks unrelated edits/deletes.
    hass.states.async_remove("camera.garage")
    mc_init = await open_options()
    mc_view = await configure(mc_init, {"next_step_id": "camera_tours"})
    assert "camera.garage" in mc_view["description_placeholders"]["summary"]
    assert "Unavailable" in mc_view["description_placeholders"]["summary"]
    # Duplicating the tour with a missing camera is blocked cleanly.
    mc_dup = await configure(mc_view, {"next_step_id": "tours_duplicate"})
    mc_dup_err = await configure(mc_dup, {"source": "yard_wall", "name": "Broken Copy"})
    assert mc_dup_err["errors"] == {"source": "tour_camera_missing"}
    options_mgr.async_abort(mc_dup_err["flow_id"])
    hass.states.async_set("camera.garage", "idle", {"friendly_name": "Garage"})

    # 5. 8-tour cap hides create/starter/duplicate and displays limit.
    saved_items_backup = deepcopy(mgr.items)
    while len(mgr.items) < 8:
        n = len(mgr.items) + 1
        mgr.items.append(
            {
                "id": f"slot_{n}",
                "name": f"Slot {n}",
                "mode": "rotate",
                "feeds": ["camera.porch"],
                "interval": 15,
                "preload": "on_demand",
                "start": "minimized",
            }
        )
    cap_init = await open_options()
    cap_view = await configure(cap_init, {"next_step_id": "camera_tours"})
    assert "tours_create" not in cap_view["menu_options"]
    assert "tours_starter" not in cap_view["menu_options"]
    assert "tours_duplicate" not in cap_view["menu_options"]
    assert "8" in cap_view["description_placeholders"]["summary"]
    options_mgr.async_abort(cap_view["flow_id"])
    mgr.items = saved_items_backup

    # 6. Stale revision conflict: preserves draft, sends original displayed revision, NEVER silently rebases!
    stale_init = await open_options()
    stale_menu = await configure(stale_init, {"next_step_id": "camera_tours"})
    stale_pick = await configure(stale_menu, {"next_step_id": "tours_edit"})
    stale_form = await configure(stale_pick, {"tour_id": "watch_three"})
    displayed_rev = mgr.revision
    # Concurrent mutation elsewhere bumps revision and changes yard_wall.
    mgr.revision += 3
    mgr.items[1]["name"] = "Edited Elsewhere"

    stale_submit_1 = await configure(
        stale_form,
        {
            "name": "My Unsaved Draft",
            "feeds": ["camera.yard", "camera.porch"],
            "mode": "rotate",
            "interval": 45,
            "max": 4,
            "preload": "next",
            "start": "minimized",
        },
    )
    assert stale_submit_1["type"] == "form" and stale_submit_1["step_id"] == "tours_edit_form"
    assert stale_submit_1["errors"]["base"] == "tour_conflict"
    assert mgr.save_calls[-1]["revision"] == displayed_rev
    # Draft preserved in suggested values!
    assert _suggested_value(stale_submit_1["data_schema"], "name") == "My Unsaved Draft"
    assert _suggested_value(stale_submit_1["data_schema"], "interval") == 45

    # Re-submitting on the stale form MUST still pass displayed_rev (NO silent rebase onto displayed_rev + 3!).
    stale_submit_2 = await configure(
        stale_submit_1,
        {
            "name": "My Unsaved Draft",
            "feeds": ["camera.yard", "camera.porch"],
            "mode": "rotate",
            "interval": 45,
            "max": 4,
            "preload": "next",
            "start": "minimized",
        },
    )
    assert stale_submit_2["errors"]["base"] == "tour_conflict"
    assert mgr.save_calls[-1]["revision"] == displayed_rev
    assert mgr.items[1]["name"] == "Edited Elsewhere"  # Concurrent edit untouched!
    options_mgr.async_abort(stale_submit_2["flow_id"])
    print("PASS stale revision preserves draft and never silently rebases")

    # 7. Guest mode NEVER surfaces tour names, tour IDs, camera entity IDs, or user drafts!
    mgr.items[0]["name"] = "Private Nursery"
    mgr.items[1]["name"] = "Secret Bedroom"
    hass.states.async_set("camera.nursery_cam", "idle", {"friendly_name": "Nursery"})

    # 7a. Opening Camera tours in Guest mode (via manager.guest AND via viewing_mode == guest).
    mgr.guest = True
    g_init = await open_options()
    g_view = await configure(g_init, {"next_step_id": "camera_tours"})
    assert g_view["type"] == "form" and g_view["step_id"] == "tours_guest"
    g_blob = str(g_view)
    for forbidden in ("Private Nursery", "Secret Bedroom", "watch_three", "yard_wall", "camera.porch", "camera.yard"):
        assert forbidden not in g_blob, (forbidden, g_blob)
    g_back = await configure(g_view, {})
    assert g_back["step_id"] == "init"
    options_mgr.async_abort(g_back["flow_id"])

    # Also verified via box.data["viewing_mode"] == "guest" even if manager.guest is False.
    mgr.guest = False
    box.data["viewing_mode"] = "guest"
    g2_init = await open_options()
    g2_view = await configure(g2_init, {"next_step_id": "camera_tours"})
    assert g2_view["step_id"] == "tours_guest"
    assert "Private Nursery" not in str(g2_view)
    options_mgr.async_abort(g2_view["flow_id"])
    box.data["viewing_mode"] = "normal"

    # 7b. Mid-flow Guest activation scrubs drafts and never saves!
    gm_init = await open_options()
    gm_menu = await configure(gm_init, {"next_step_id": "camera_tours"})
    gm_create = await configure(gm_menu, {"next_step_id": "tours_create"})
    before_calls = len(mgr.save_calls)
    mgr.guest = True
    gm_res = await configure(
        gm_create,
        {
            "name": "Top Secret Draft",
            "tour_id": "secret_draft_id",
            "feeds": ["camera.nursery_cam"],
            "mode": "rotate",
            "interval": 15,
            "max": 4,
            "preload": "next",
            "start": "minimized",
        },
    )
    assert gm_res["type"] == "form" and gm_res["step_id"] == "tours_guest"
    assert gm_res["errors"] == {"base": "tour_denied"}
    assert len(mgr.save_calls) == before_calls
    gm_blob = str(gm_res)
    for forbidden in ("Top Secret Draft", "secret_draft_id", "camera.nursery_cam", "Private Nursery"):
        assert forbidden not in gm_blob, (forbidden, gm_blob)
    options_mgr.async_abort(gm_res["flow_id"])
    mgr.guest = False

    # 7c. Race where Guest flips during save() -> scrubs draft on error!
    gr_init = await open_options()
    gr_menu = await configure(gr_init, {"next_step_id": "camera_tours"})
    gr_create = await configure(gr_menu, {"next_step_id": "tours_create"})
    mgr.next_save_error = "tour_denied"
    mgr.flip_guest_on_save_error = True
    gr_res = await configure(
        gr_create,
        {
            "name": "Race Secret Draft",
            "tour_id": "race_secret",
            "feeds": ["camera.nursery_cam"],
            "mode": "rotate",
            "interval": 15,
            "max": 4,
            "preload": "next",
            "start": "minimized",
        },
    )
    assert gr_res["step_id"] == "tours_guest"
    assert gr_res["errors"] == {"base": "tour_denied"}
    assert "Race Secret Draft" not in str(gr_res) and "camera.nursery_cam" not in str(gr_res)
    options_mgr.async_abort(gr_res["flow_id"])
    mgr.guest = False
    print("PASS Guest mode hides names, IDs, camera entities and scrubs drafts")

    # 8. Pro expiry: mid-flow edit locked; expired Free screen allows deletion with confirmation!
    exp_mid_init = await open_options()
    exp_mid_menu = await configure(exp_mid_init, {"next_step_id": "camera_tours"})
    exp_mid_pick = await configure(exp_mid_menu, {"next_step_id": "tours_edit"})
    exp_mid_form = await configure(exp_mid_pick, {"tour_id": "watch_three"})
    before_calls = len(mgr.save_calls)
    mgr.paid = False
    box.data["pro"] = False
    box.data["allowances_v1"] = _free_allowances("current")
    locked_res = await configure(
        exp_mid_form,
        {
            "name": "Blocked After Expiry",
            "feeds": ["camera.yard", "camera.porch"],
            "mode": "rotate",
            "interval": 15,
            "max": 4,
            "preload": "next",
            "start": "minimized",
        },
    )
    assert locked_res["type"] == "form" and locked_res["errors"]["base"] == "tour_locked"
    assert len(mgr.save_calls) == before_calls
    options_mgr.async_abort(locked_res["flow_id"])

    # Expired Free menu shows saved tours read-only + delete + YAML, and deletion SUCCEEDS after expiry!
    exp_init = await open_options()
    exp_free = await configure(exp_init, {"next_step_id": "camera_tours"})
    assert exp_free["type"] == "menu" and exp_free["step_id"] == "tours_free"
    assert exp_free["menu_options"] == ["tours_delete", "tours_yaml", "pro", "init"]
    assert "2" in exp_free["description_placeholders"]["summary"]

    exp_del_pick = await configure(exp_free, {"next_step_id": "tours_delete"})
    exp_del_confirm = await configure(exp_del_pick, {"tour_id": "yard_wall"})
    exp_after_del = await configure(exp_del_confirm, {"confirm": True})
    assert exp_after_del["step_id"] == "tours_free"
    assert [t["id"] for t in mgr.items] == ["watch_three"]

    # Delete the last remaining expired tour -> returns cleanly to 0-tour Free preview.
    exp_del_pick2 = await configure(exp_after_del, {"next_step_id": "tours_delete"})
    exp_del_confirm2 = await configure(exp_del_pick2, {"tour_id": "watch_three"})
    exp_after_del2 = await configure(exp_del_confirm2, {"confirm": True})
    assert exp_after_del2["step_id"] == "tours_free"
    assert exp_after_del2["menu_options"] == ["pro", "init"]
    assert mgr.items == []
    options_mgr.async_abort(exp_after_del2["flow_id"])
    print("PASS Pro expiry locks edits and allows confirmed deletion to completion")

    # Restore Pro with one tour for error, role, and unsupported mid-flow checks.
    mgr.paid = True
    box.data["pro"] = True
    box.data["allowances_v1"] = _pro_allowances()
    mgr.items = [
        {
            "id": "watch_three",
            "name": "Front Watch",
            "mode": "rotate",
            "feeds": ["camera.porch", "camera.driveway"],
            "interval": 15,
            "preload": "next",
            "start": "minimized",
        }
    ]

    # 9. Role enforcement: non-admin HA user context denied + manager TourError keys surface cleanly.
    from homeassistant.auth.const import GROUP_ID_ADMIN, GROUP_ID_USER

    admin_user = await hass.auth.async_create_user("Owner", group_ids=[GROUP_ID_ADMIN])
    non_admin = await hass.auth.async_create_user(
        "Household Member", group_ids=[GROUP_ID_USER]
    )
    assert admin_user.is_admin and not non_admin.is_admin
    role_init = await open_options(context={"user_id": non_admin.id})
    role_step = await configure(role_init, {"next_step_id": "camera_tours"})
    assert role_step["type"] == "form" and role_step["step_id"] == "tours_unavailable"
    assert role_step["errors"] == {"base": "tour_denied"}
    assert "Front Watch" not in str(role_step)
    options_mgr.async_abort(role_step["flow_id"])

    # Admin user context succeeds cleanly.
    admin_init = await open_options(context={"user_id": admin_user.id})
    admin_view = await configure(admin_init, {"next_step_id": "camera_tours"})
    assert admin_view["type"] == "menu" and admin_view["step_id"] == "camera_tours"
    options_mgr.async_abort(admin_view["flow_id"])

    # Mid-flow unsupported TV check.
    unsup_init = await open_options()
    unsup_menu = await configure(unsup_init, {"next_step_id": "camera_tours"})
    unsup_create = await configure(unsup_menu, {"next_step_id": "tours_create"})
    mgr.supported = False
    before_calls = len(mgr.save_calls)
    unsup_res = await configure(
        unsup_create,
        {
            "name": "Late Tour",
            "feeds": ["camera.porch"],
            "mode": "rotate",
            "interval": 15,
            "max": 4,
            "preload": "next",
            "start": "minimized",
        },
    )
    assert unsup_res["step_id"] == "tours_unavailable"
    assert unsup_res["errors"] == {"base": "tour_unavailable"}
    assert len(mgr.save_calls) == before_calls
    options_mgr.async_abort(unsup_res["flow_id"])
    mgr.supported = True

    # Every one of the 7 agreed TourError keys surfaces cleanly on save and snapshot.
    for key in ALL_TOUR_ERRORS:
        e_init = await open_options()
        e_menu = await configure(e_init, {"next_step_id": "camera_tours"})
        e_pick = await configure(e_menu, {"next_step_id": "tours_delete"})
        e_confirm = await configure(e_pick, {"tour_id": "watch_three"})
        mgr.next_save_error = key
        e_res = await configure(e_confirm, {"confirm": True})
        assert e_res["type"] == "form" and e_res["errors"]["base"] == key, (key, e_res)
        options_mgr.async_abort(e_res["flow_id"])

    for key in ("tour_unavailable", "tour_denied"):
        mgr.next_snapshot_error = key
        s_init = await open_options()
        s_res = await configure(s_init, {"next_step_id": "camera_tours"})
        assert s_res["type"] == "form" and s_res["step_id"] == "tours_unavailable"
        assert s_res["errors"] == {"base": key}
        options_mgr.async_abort(s_res["flow_id"])
    print("PASS role enforcement, mid-flow unsupported guard and all 7 TourError keys")

    # 10. Existing options, monitor guide, Quick Controls and panels stay preserved; zero remote/camera calls.
    assert dict(entry.options) == before_options
    unexpected_tv_calls = [
        (method, path)
        for method, path, _ in a.calls[baseline_tv_calls:]
        if not (method == "GET" and path in ("status", "events"))
    ]
    assert unexpected_tv_calls == [], unexpected_tv_calls

    box.data["panels_v1"] = True
    both_init = await open_options()
    assert "quick_controls_panels" in both_init["menu_options"]
    assert "camera_tours" in both_init["menu_options"]
    assert "quick_controls" in both_init["menu_options"]
    assert "studio" in both_init["menu_options"]
    options_mgr.async_abort(both_init["flow_id"])
    box.data.pop("panels_v1", None)

    st_init = await open_options()
    st_menu = await configure(st_init, {"next_step_id": "studio"})
    assert "monitor_guide" in st_menu["menu_options"]
    mg = await configure(st_menu, {"next_step_id": "monitor_guide"})
    assert mg["step_id"] == "monitor_guide"
    options_mgr.async_abort(mg["flow_id"])

    # 11. All 8 locales load cleanly in real HA, starter names validate, and German runtime UI renders.
    for lang in ("de", "en", "es", "fr", "it", "nl", "ru", "sl"):
        exc_tr = await translation.async_get_translations(
            hass, lang, "exceptions", ["herald"]
        )
        opt_tr = await translation.async_get_translations(
            hass, lang, "options", ["herald"]
        )
        com_tr = await translation.async_get_translations(
            hass, lang, "common", ["herald"]
        )
        for key in ALL_TOUR_ERRORS:
            assert f"component.herald.exceptions.{key}.message" in exc_tr, (lang, key)
            assert f"component.herald.options.error.{key}" in opt_tr, (lang, key)
        starter_name = com_tr["component.herald.common.tour_starter_name"]
        assert tc.normalize_tour_name(starter_name) == starter_name, (lang, starter_name)
        assert "component.herald.options.step.init.menu_options.camera_tours" in opt_tr, lang
        assert "component.herald.options.step.camera_tours.title" in opt_tr, lang

    de_init = await open_options(context={"language": "de"})
    de_view = await configure(de_init, {"next_step_id": "camera_tours"})
    de_summary = de_view["description_placeholders"]["summary"]
    assert "Gespeicherte Kameratouren" in de_summary and "Wechseln" in de_summary, de_summary
    de_starter = await configure(de_view, {"next_step_id": "tours_starter"})
    assert _suggested_value(de_starter["data_schema"], "name") == "Drei-Kamera-Überwachung"
    assert _suggested_value(de_starter["data_schema"], "tour_id") == "watch_three_2"
    options_mgr.async_abort(de_starter["flow_id"])
    print("PASS preservation, zero remote/camera calls and 8-locale HA runtime checks")


run(exercise)
