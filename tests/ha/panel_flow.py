"""Real offline Home Assistant tests for the saved Quick Controls panels UI."""

from homeassistant.exceptions import HomeAssistantError
from homeassistant.helpers import translation

from fake_herald import pair, run, step

ALL_PANEL_ERRORS = (
    "panel_invalid",
    "panel_conflict",
    "panel_missing",
    "panel_locked",
    "panel_unavailable",
    "panel_unlinked",
    "panel_denied",
    "panel_busy",
)


def _schema_options(schema, field_name):
    for key, val in schema.schema.items():
        if getattr(key, "schema", key) == field_name:
            return val.config["options"]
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


def _free_allowances():
    return {
        "baseline": "current",
        "status_chips": 3,
        "quick_controls": 2,
        "custom_looks": 3,
        "card_buttons": 2,
        "phone_replies": 2,
        "wall_cells": 4,
        "rotation": False,
        "timed_pages": False,
        "preload_all": False,
        "panels": 1,
    }


class StubPanelManager:
    """In-memory stub obeying the agreed T13 panel manager contract."""

    def __init__(self, hass, entry):
        self.hass = hass
        self.entry = entry
        self.controller = entry.runtime_data.quick_controls.panels
        self.revision = 1
        self.active = "default"
        self.items = [{"id": "default", "name": "Default"}]
        self.modes = {}
        self.pending = False
        self.linked = True
        self.calls = []
        self.next_describe_error = None
        self.next_edit_error = None

    def __getattr__(self, name):
        # Keep the real ownership, listener and cleanup paths for non-UI calls.
        return getattr(self.controller, name)

    def _snapshot(self):
        return {
            "revision": self.revision,
            "active": self.active,
            "items": [dict(item) for item in self.items],
            "modes": dict(self.modes),
            "pending": self.pending,
            "linked": self.linked,
        }

    def _persist(self):
        self.hass.config_entries.async_update_entry(
            self.entry,
            options={
                **self.entry.options,
                "panels_stub_state": {
                    "revision": self.revision,
                    "active": self.active,
                    "ids": [item["id"] for item in self.items],
                    "modes": dict(self.modes),
                    "linked": self.linked,
                },
            },
        )

    def describe(self):
        if self.next_describe_error is not None:
            key = self.next_describe_error
            self.next_describe_error = None
            raise HomeAssistantError(translation_domain="herald", translation_key=key)
        return self._snapshot()

    async def edit(
        self,
        operation,
        revision,
        *,
        panel_id="",
        name="",
        source="",
        mode="",
    ):
        self.calls.append(
            {
                "operation": operation,
                "revision": revision,
                "panel_id": panel_id,
                "name": name,
                "source": source,
                "mode": mode,
            }
        )
        if self.next_edit_error is not None:
            key = self.next_edit_error
            self.next_edit_error = None
            raise HomeAssistantError(translation_domain="herald", translation_key=key)
        if revision != self.revision:
            raise HomeAssistantError(
                translation_domain="herald", translation_key="panel_conflict"
            )

        ids = {item["id"] for item in self.items}
        if operation == "save_as":
            if len(self.items) >= 8 or panel_id in ids:
                raise HomeAssistantError(
                    translation_domain="herald", translation_key="panel_conflict"
                )
            self.items.append({"id": panel_id, "name": name})
            self.active = panel_id
        elif operation == "duplicate":
            if source not in ids:
                raise HomeAssistantError(
                    translation_domain="herald", translation_key="panel_missing"
                )
            if len(self.items) >= 8 or panel_id in ids:
                raise HomeAssistantError(
                    translation_domain="herald", translation_key="panel_conflict"
                )
            self.items.append({"id": panel_id, "name": name})
        elif operation == "rename":
            if panel_id not in ids:
                raise HomeAssistantError(
                    translation_domain="herald", translation_key="panel_missing"
                )
            for item in self.items:
                if item["id"] == panel_id:
                    item["name"] = name
        elif operation == "delete":
            if panel_id not in ids:
                raise HomeAssistantError(
                    translation_domain="herald", translation_key="panel_missing"
                )
            if len(self.items) <= 1 or panel_id == self.active:
                raise HomeAssistantError(
                    translation_domain="herald", translation_key="panel_conflict"
                )
            self.items = [item for item in self.items if item["id"] != panel_id]
            self.modes = {k: v for k, v in self.modes.items() if v != panel_id}
        elif operation == "choose":
            if panel_id not in ids:
                raise HomeAssistantError(
                    translation_domain="herald", translation_key="panel_missing"
                )
            self.active = panel_id
        elif operation == "link_mode":
            if mode not in ("normal", "cinema", "gaming", "night"):
                raise HomeAssistantError(
                    translation_domain="herald", translation_key="panel_invalid"
                )
            if panel_id == "":
                self.modes.pop(mode, None)
            elif panel_id not in ids:
                raise HomeAssistantError(
                    translation_domain="herald", translation_key="panel_missing"
                )
            else:
                self.modes[mode] = panel_id
        elif operation == "connect":
            if any((panel_id, name, source, mode)):
                raise AssertionError("connect must not pass extra kwargs")
            self.linked = True
        else:
            raise AssertionError(f"unexpected operation {operation!r}")

        self.revision += 1
        self._persist()
        return self._snapshot()


async def exercise(hass, a, b, root):
    from custom_components.herald.panel_flow import UNLINK_MODE_VALUE


    entry = await pair(hass, a)
    box = entry.runtime_data
    options_mgr = hass.config_entries.options

    async def open_options(target_entry=entry, *, context=None):
        return await options_mgr.async_init(target_entry.entry_id, context=context)

    async def configure(flow, payload):
        return await options_mgr.async_configure(flow["flow_id"], payload)

    # 1. Route gating: hidden on legacy/unadvertised TV, absent manager, or Speakers entry.
    init_legacy = await open_options()
    assert "quick_controls_panels" not in init_legacy["menu_options"], init_legacy
    options_mgr.async_abort(init_legacy["flow_id"])

    box.data["panels_v1"] = True
    real = box.quick_controls.panels
    box.quick_controls.panels = None
    init_no_mgr = await open_options()
    assert "quick_controls_panels" not in init_no_mgr["menu_options"], init_no_mgr
    options_mgr.async_abort(init_no_mgr["flow_id"])

    box.quick_controls.panels = real
    stub = StubPanelManager(hass, entry)
    box.quick_controls.panels = stub
    box.data["panels_v1"] = False
    init_false_flag = await open_options()
    assert "quick_controls_panels" not in init_false_flag["menu_options"], init_false_flag
    options_mgr.async_abort(init_false_flag["flow_id"])

    speakers_flow = await hass.config_entries.flow.async_init(
        "herald", context={"source": "user"}
    )
    speakers_entry = (await step(hass, speakers_flow, {"next_step_id": "speakers"}))["result"]
    speakers_init = await open_options(speakers_entry)
    assert set(speakers_init["menu_options"]) == {"speakers", "voice", "pro"}
    options_mgr.async_abort(speakers_init["flow_id"])

    box.data["panels_v1"] = True
    init_ready = await open_options()
    assert "quick_controls_panels" in init_ready["menu_options"], init_ready
    print("PASS route appears only on configured TVs with panels_v1 True and panel manager")

    # 2. Free preview: helpful preview, no mutations, Play-safe copy, expired read-only note.
    hass.config_entries.async_update_entry(
        entry, options={"quick_controls": ["light.lamp"]}
    )
    before_free_options = dict(entry.options)
    box.data["pro"] = False
    box.data["allowances_v1"] = _free_allowances()
    box.data["free_card_buttons"] = 2
    box.data["max_card_buttons"] = 6
    box.data["edition"] = "standard"

    free_step = await configure(init_ready, {"next_step_id": "quick_controls_panels"})
    assert free_step["type"] == "menu" and free_step["step_id"] == "panels_free", free_step
    assert free_step["menu_options"] == ["quick_controls", "pro", "init"]
    assert "Default" in free_step["description_placeholders"]["summary"]
    assert "`default`" in free_step["description_placeholders"]["summary"]
    assert "herald.tbrkr.co" in free_step["description_placeholders"]["pro_hint"]
    assert stub.calls == [] and dict(entry.options) == before_free_options
    options_mgr.async_abort(free_step["flow_id"])

    box.data["edition"] = "play"
    play_init = await open_options()
    play_free = await configure(play_init, {"next_step_id": "quick_controls_panels"})
    assert play_free["step_id"] == "panels_free"
    assert "Google Play" in play_free["description_placeholders"]["pro_hint"]
    assert "herald.tbrkr.co" not in play_free["description_placeholders"]["pro_hint"]
    options_mgr.async_abort(play_free["flow_id"])

    # Expired Pro TV with 2 stored panels stays read-only on Free.
    stub.items.append({"id": "movie", "name": "Movie Night"})
    exp_init = await open_options()
    exp_free = await configure(exp_init, {"next_step_id": "quick_controls_panels"})
    assert exp_free["step_id"] == "panels_free"
    assert "2" in exp_free["description_placeholders"]["summary"]
    assert stub.calls == []
    options_mgr.async_abort(exp_free["flow_id"])
    stub.items.pop()
    box.data["edition"] = "standard"

    # Damaged allowances_v1 refreshes once and reports refresh_tv without claiming payment.
    a.flags["panels_v1"] = True
    a.flags["allowances_v1"] = "damaged"
    box.data["allowances_v1"] = "damaged"
    bad_init = await open_options()
    bad_step = await configure(bad_init, {"next_step_id": "quick_controls_panels"})
    assert bad_step["type"] == "form" and bad_step["step_id"] == "panels_unavailable"
    assert bad_step["errors"]["base"] == "refresh_tv"
    assert stub.calls == []
    back_from_bad = await configure(bad_step, {})
    assert back_from_bad["type"] == "menu" and back_from_bad["step_id"] == "init"
    options_mgr.async_abort(back_from_bad["flow_id"])
    a.flags.pop("allowances_v1", None)
    print("PASS Free preview, Play copy, expired read-only view and damaged allowance guard")

    # 3. Enable Pro and test all 7 operations + live entry.options preservation.
    a.flags["pro"] = True
    a.flags["panels_v1"] = True
    a.flags["allowances_v1"] = _pro_allowances()
    a.flags["free_card_buttons"] = 2
    a.flags["max_card_buttons"] = 6
    box.data["panels_v1"] = True
    box.data["pro"] = True
    box.data["allowances_v1"] = _pro_allowances()
    box.data["free_card_buttons"] = 2
    box.data["max_card_buttons"] = 6
    box.data["viewing_mode"] = "normal"

    pro_init = await open_options()
    overview = await configure(pro_init, {"next_step_id": "quick_controls_panels"})
    assert overview["type"] == "menu" and overview["step_id"] == "quick_controls_panels"
    # Single panel cannot delete or choose; linked is True so no reconnect.
    assert "panels_delete" not in overview["menu_options"]
    assert "panels_choose" not in overview["menu_options"]
    assert "panels_connect" not in overview["menu_options"]
    assert "panels_save_as" in overview["menu_options"]
    assert "panels_duplicate" in overview["menu_options"]
    assert "panels_rename" in overview["menu_options"]
    assert "panels_link_modes" in overview["menu_options"]
    desc = overview["description_placeholders"]["summary"]
    assert "**Default** (`default`)" in desc
    assert "herald.select_quick_controls_panel" in desc
    assert a.token not in desc and a.cert_sha256 not in desc

    # 3a. Save as (auto ID + secret rejection + invalid ID rejection).
    save_form = await configure(overview, {"next_step_id": "panels_save_as"})
    assert save_form["type"] == "form" and save_form["step_id"] == "panels_save_as"
    bad_secret = await configure(save_form, {"name": "HRLD1.secret.token"})
    assert bad_secret["errors"] == {"name": "panel_invalid"}
    assert "HRLD1" not in str(bad_secret)
    bad_id = await configure(save_form, {"name": "Movie Night", "panel_id": ".leading_dot"})
    assert bad_id["errors"] == {"panel_id": "panel_invalid"}
    assert stub.calls == []

    after_save = await configure(save_form, {"name": "Movie Night"})
    assert after_save["type"] == "menu" and after_save["step_id"] == "quick_controls_panels"
    assert stub.calls[-1] == {
        "operation": "save_as",
        "revision": 1,
        "panel_id": "movie_night",
        "name": "Movie Night",
        "source": "",
        "mode": "",
    }
    assert entry.options["panels_stub_state"]["active"] == "movie_night"
    assert entry.options["panels_stub_state"]["revision"] == 2
    assert "**Movie Night** (`movie_night`)" in after_save["description_placeholders"]["summary"]
    assert "panels_choose" in after_save["menu_options"]
    assert "panels_delete" in after_save["menu_options"]

    # 3b. Duplicate chosen panel (without switching active).
    dup_form = await configure(after_save, {"next_step_id": "panels_duplicate"})
    assert dup_form["step_id"] == "panels_duplicate"
    after_dup = await configure(
        dup_form,
        {"source": "default", "name": "Gaming Room", "panel_id": "gaming_room"},
    )
    assert after_dup["step_id"] == "quick_controls_panels"
    assert stub.calls[-1] == {
        "operation": "duplicate",
        "revision": 2,
        "panel_id": "gaming_room",
        "name": "Gaming Room",
        "source": "default",
        "mode": "",
    }
    assert stub.active == "movie_night"
    assert entry.options["panels_stub_state"]["active"] == "movie_night"
    assert entry.options["panels_stub_state"]["ids"] == [
        "default",
        "movie_night",
        "gaming_room",
    ]

    # 3c. Rename panel.
    ren_form = await configure(after_dup, {"next_step_id": "panels_rename"})
    after_ren = await configure(
        ren_form, {"panel_id": "gaming_room", "name": "Arcade"}
    )
    assert after_ren["step_id"] == "quick_controls_panels"
    assert stub.calls[-1] == {
        "operation": "rename",
        "revision": 3,
        "panel_id": "gaming_room",
        "name": "Arcade",
        "source": "",
        "mode": "",
    }
    assert "**Arcade** (`gaming_room`)" in after_ren["description_placeholders"]["summary"]

    # 3d. Choose active panel.
    choose_form = await configure(after_ren, {"next_step_id": "panels_choose"})
    after_choose = await configure(choose_form, {"panel_id": "gaming_room"})
    assert after_choose["step_id"] == "quick_controls_panels"
    assert stub.calls[-1] == {
        "operation": "choose",
        "revision": 4,
        "panel_id": "gaming_room",
        "name": "",
        "source": "",
        "mode": "",
    }
    assert stub.active == "gaming_room"
    assert entry.options["panels_stub_state"]["active"] == "gaming_room"

    # 3e. Delete protects active panel in dropdown and deletes inactive panel.
    del_form = await configure(after_choose, {"next_step_id": "panels_delete"})
    del_values = [opt["value"] for opt in _schema_options(del_form["data_schema"], "panel_id")]
    assert "gaming_room" not in del_values
    assert set(del_values) == {"default", "movie_night"}
    after_del = await configure(del_form, {"panel_id": "default"})
    assert after_del["step_id"] == "quick_controls_panels"
    assert stub.calls[-1] == {
        "operation": "delete",
        "revision": 5,
        "panel_id": "default",
        "name": "",
        "source": "",
        "mode": "",
    }
    assert entry.options["panels_stub_state"]["ids"] == ["movie_night", "gaming_room"]

    # 3f. Link and unlink all four effective viewing modes via dropdown.
    modes_form = await configure(after_del, {"next_step_id": "panels_link_modes"})
    after_link = await configure(
        modes_form,
        {
            "normal": "gaming_room",
            "cinema": "movie_night",
            "gaming": "gaming_room",
            "night": "movie_night",
        },
    )
    assert after_link["step_id"] == "quick_controls_panels"
    assert [c["operation"] for c in stub.calls[-4:]] == ["link_mode"] * 4
    assert [c["revision"] for c in stub.calls[-4:]] == [6, 7, 8, 9]
    assert stub.modes == {
        "normal": "gaming_room",
        "cinema": "movie_night",
        "gaming": "gaming_room",
        "night": "movie_night",
    }
    assert entry.options["panels_stub_state"]["modes"] == stub.modes

    # Unlink cinema and night, leave normal and gaming unchanged.
    modes_form2 = await configure(after_link, {"next_step_id": "panels_link_modes"})
    after_unlink = await configure(
        modes_form2,
        {
            "normal": "gaming_room",
            "cinema": UNLINK_MODE_VALUE,
            "gaming": "gaming_room",
            "night": UNLINK_MODE_VALUE,
        },
    )
    assert after_unlink["step_id"] == "quick_controls_panels"
    assert stub.calls[-2:] == [
        {
            "operation": "link_mode",
            "revision": 10,
            "panel_id": "",
            "name": "",
            "source": "",
            "mode": "cinema",
        },
        {
            "operation": "link_mode",
            "revision": 11,
            "panel_id": "",
            "name": "",
            "source": "",
            "mode": "night",
        },
    ]
    assert stub.modes == {"normal": "gaming_room", "gaming": "gaming_room"}

    # No-op link_modes submit calls no edit.
    call_count = len(stub.calls)
    modes_noop = await configure(after_unlink, {"next_step_id": "panels_link_modes"})
    after_noop = await configure(
        modes_noop,
        {
            "normal": "gaming_room",
            "cinema": UNLINK_MODE_VALUE,
            "gaming": "gaming_room",
            "night": UNLINK_MODE_VALUE,
        },
    )
    assert after_noop["step_id"] == "quick_controls_panels"
    assert len(stub.calls) == call_count

    # 3g. Pending, offline, disconnected and explicit reconnect.
    stub.pending = True
    stub.linked = False
    box.last_update_success = False
    options_mgr.async_abort(after_noop["flow_id"])

    disc_init = await open_options()
    disc_view = await configure(disc_init, {"next_step_id": "quick_controls_panels"})
    disc_summary = disc_view["description_placeholders"]["summary"]
    assert disc_view["menu_options"][0] == "panels_connect"
    assert "Waiting" in disc_summary
    assert "Disconnected" in disc_summary
    assert "unreachable" in disc_summary

    box.last_update_success = True
    stub.pending = False
    conn_form = await configure(disc_view, {"next_step_id": "panels_connect"})
    assert conn_form["type"] == "form" and conn_form["step_id"] == "panels_connect"
    after_conn = await configure(conn_form, {})
    assert after_conn["step_id"] == "quick_controls_panels"
    assert stub.calls[-1] == {
        "operation": "connect",
        "revision": 12,
        "panel_id": "",
        "name": "",
        "source": "",
        "mode": "",
    }
    assert stub.linked is True
    assert "panels_connect" not in after_conn["menu_options"]
    assert entry.options["panels_stub_state"]["linked"] is True
    options_mgr.async_abort(after_conn["flow_id"])
    print("PASS save_as, duplicate, rename, choose, delete, link/unlink modes, status and reconnect")

    # 4. 8-panel cap hides save_as / duplicate and reports limit.
    while len(stub.items) < 8:
        n = len(stub.items) + 1
        stub.items.append({"id": f"slot_{n}", "name": f"Slot {n}"})
    cap_init = await open_options()
    cap_view = await configure(cap_init, {"next_step_id": "quick_controls_panels"})
    assert "panels_save_as" not in cap_view["menu_options"]
    assert "panels_duplicate" not in cap_view["menu_options"]
    assert "8" in cap_view["description_placeholders"]["summary"]
    options_mgr.async_abort(cap_view["flow_id"])
    stub.items = [
        {"id": "movie_night", "name": "Private Movie Den"},
        {"id": "gaming_room", "name": "Secret Kids Room"},
    ]
    stub.active = "gaming_room"
    stub.modes = {"cinema": "movie_night"}

    # 5. Guest mode hides ALL saved panel names across every screen and dropdown.
    box.data["viewing_mode"] = "guest"
    secret_names = ("Private Movie Den", "Secret Kids Room")

    guest_init = await open_options()
    guest_view = await configure(guest_init, {"next_step_id": "quick_controls_panels"})
    guest_summary = guest_view["description_placeholders"]["summary"]
    assert "Guest" in guest_summary
    assert "`gaming_room`" in guest_summary and "`movie_night`" in guest_summary
    for hidden in secret_names:
        assert hidden not in guest_summary, guest_summary

    for step_id, option_field in (
        ("panels_save_as", None),
        ("panels_duplicate", "source"),
        ("panels_rename", "panel_id"),
        ("panels_delete", "panel_id"),
        ("panels_choose", "panel_id"),
        ("panels_link_modes", "cinema"),
    ):
        g_init = await open_options()
        g_menu = await configure(g_init, {"next_step_id": "quick_controls_panels"})
        g_form = await configure(g_menu, {"next_step_id": step_id})
        placeholders = str(g_form.get("description_placeholders") or {})
        for hidden in secret_names:
            assert hidden not in placeholders, (step_id, placeholders)
        if option_field is not None:
            labels = [
                opt["label"]
                for opt in _schema_options(g_form["data_schema"], option_field)
            ]
            for hidden in secret_names:
                assert all(hidden not in label for label in labels), (step_id, labels)
        options_mgr.async_abort(g_form["flow_id"])

    # Also verify Guest mode + Free preview hides names.
    box.data["pro"] = False
    box.data["allowances_v1"] = _free_allowances()
    gf_init = await open_options()
    gf_view = await configure(gf_init, {"next_step_id": "quick_controls_panels"})
    assert gf_view["step_id"] == "panels_free"
    for hidden in secret_names:
        assert hidden not in gf_view["description_placeholders"]["summary"]
    options_mgr.async_abort(gf_view["flow_id"])

    box.data["pro"] = True
    box.data["allowances_v1"] = _pro_allowances()
    box.data["viewing_mode"] = "normal"
    print("PASS Guest mode suppresses panel names on overview, Free preview and every form")

    # 6. Stale revisions send original revision and never overwrite entry.options.
    stale_init = await open_options()
    stale_menu = await configure(stale_init, {"next_step_id": "quick_controls_panels"})
    stale_ren = await configure(stale_menu, {"next_step_id": "panels_rename"})
    original_rev = stub.revision
    stub.revision += 3  # concurrent update elsewhere
    external_marker = {"external": stub.revision}
    hass.config_entries.async_update_entry(
        entry, options={**entry.options, "external_marker": external_marker}
    )
    stale_res = await configure(
        stale_ren, {"panel_id": "movie_night", "name": "Stale Rename"}
    )
    assert stale_res["type"] == "form" and stale_res["errors"]["base"] == "panel_conflict"
    assert stub.calls[-1]["revision"] == original_rev
    assert entry.options["external_marker"] == external_marker
    # After conflict refresh, re-submitting now uses the refreshed revision and succeeds.
    retry_res = await configure(
        stale_res, {"panel_id": "movie_night", "name": "Fresh Rename"}
    )
    assert retry_res["step_id"] == "quick_controls_panels"
    assert stub.calls[-1]["revision"] == original_rev + 3
    assert entry.options["external_marker"] == external_marker
    options_mgr.async_abort(retry_res["flow_id"])

    # Stale delete when the only inactive panel disappeared concurrently still renders conflict form cleanly.
    sdel_init = await open_options()
    sdel_menu = await configure(sdel_init, {"next_step_id": "quick_controls_panels"})
    sdel_form = await configure(sdel_menu, {"next_step_id": "panels_delete"})
    sdel_rev = stub.revision
    stub.items = [{"id": "gaming_room", "name": "Secret Kids Room"}]
    stub.revision += 1
    sdel_err = await configure(sdel_form, {"panel_id": "movie_night"})
    assert sdel_err["type"] == "form" and sdel_err["errors"]["base"] == "panel_conflict"
    assert stub.calls[-1]["revision"] == sdel_rev
    sdel_back = await configure(sdel_err, {})
    assert sdel_back["step_id"] == "quick_controls_panels"
    options_mgr.async_abort(sdel_back["flow_id"])

    stub.items = [
        {"id": "movie_night", "name": "Fresh Rename"},
        {"id": "gaming_room", "name": "Secret Kids Room"},
    ]

    # Mid-flow Pro expiry gates submission without calling manager.edit.
    exp_mid_init = await open_options()
    exp_mid_menu = await configure(exp_mid_init, {"next_step_id": "quick_controls_panels"})
    exp_mid_form = await configure(exp_mid_menu, {"next_step_id": "panels_rename"})
    before_calls = len(stub.calls)
    box.data["pro"] = False
    box.data["allowances_v1"] = _free_allowances()
    locked_res = await configure(
        exp_mid_form, {"panel_id": "movie_night", "name": "Blocked"}
    )
    assert locked_res["type"] == "form" and locked_res["errors"]["base"] == "panel_locked"
    assert len(stub.calls) == before_calls
    options_mgr.async_abort(locked_res["flow_id"])

    box.data["pro"] = True
    box.data["allowances_v1"] = _pro_allowances()
    print("PASS stale revisions preserve original revision, external options and Pro lock")

    # 7. Every recognized manager error key surfaces cleanly on edit and describe.
    for key in ALL_PANEL_ERRORS:
        err_init = await open_options()
        err_menu = await configure(err_init, {"next_step_id": "quick_controls_panels"})
        err_form = await configure(err_menu, {"next_step_id": "panels_choose"})
        stub.next_edit_error = key
        err_res = await configure(err_form, {"panel_id": "movie_night"})
        assert err_res["type"] == "form" and err_res["errors"]["base"] == key, (key, err_res)
        options_mgr.async_abort(err_res["flow_id"])

    for key in ("panel_unavailable", "panel_unlinked"):
        stub.next_describe_error = key
        d_init = await open_options()
        d_res = await configure(d_init, {"next_step_id": "quick_controls_panels"})
        assert d_res["type"] == "form" and d_res["step_id"] == "panels_unavailable"
        assert d_res["errors"]["base"] == key
        options_mgr.async_abort(d_res["flow_id"])
    print("PASS all 8 panel error translation keys surface cleanly in options flow")

    # 8. Existing Quick Controls options flow stays intact and preserves manager options.
    qc_init = await open_options()
    qc_form = await configure(qc_init, {"next_step_id": "quick_controls"})
    assert qc_form["step_id"] == "quick_controls"
    qc_done = await configure(
        qc_form,
        {
            "quick_controls": ["light.lamp"],
            "quick_controls_position": "bottom_right",
            "quick_controls_appearance": "tile",
            "quick_controls_layout": "row",
            "quick_controls_look": "inherit",
            "panel_styling": {},
            "hud_behavior": {},
            "advanced_overrides": {},
        },
    )
    assert qc_done["type"] == "create_entry", qc_done
    assert entry.options["quick_controls"] == ["light.lamp"]
    assert entry.options["external_marker"] == external_marker
    print("PASS existing Quick Controls flow preserves unrelated panel options")

    # 9. Translations load in real HA for all 8 locales + German runtime flow check.
    for lang in ("de", "en", "es", "fr", "it", "nl", "ru", "sl"):
        exc_tr = await translation.async_get_translations(
            hass, lang, "exceptions", ["herald"]
        )
        opt_tr = await translation.async_get_translations(
            hass, lang, "options", ["herald"]
        )
        svc_tr = await translation.async_get_translations(
            hass, lang, "services", ["herald"]
        )
        com_tr = await translation.async_get_translations(
            hass, lang, "common", ["herald"]
        )
        for key in ALL_PANEL_ERRORS:
            assert f"component.herald.exceptions.{key}.message" in exc_tr, (lang, key)
            assert f"component.herald.options.error.{key}" in opt_tr, (lang, key)
        for field in ("device_id", "entity_id", "panel_id"):
            assert (
                f"component.herald.services.select_quick_controls_panel.fields.{field}.name"
                in svc_tr
            ), (lang, field)
        assert "component.herald.services.set_quick_controls.description" in svc_tr, lang
        assert "component.herald.common.panel_mode_cinema" in com_tr, lang

    de_init = await open_options(context={"language": "de"})
    de_view = await configure(de_init, {"next_step_id": "quick_controls_panels"})
    de_summary = de_view["description_placeholders"]["summary"]
    assert "Aktives Panel" in de_summary and "Kino" in de_summary, de_summary
    options_mgr.async_abort(de_view["flow_id"])
    box.quick_controls.panels = real
    print("PASS all 8 locales resolve service, exception, common and options panel strings in real HA")


run(exercise)
