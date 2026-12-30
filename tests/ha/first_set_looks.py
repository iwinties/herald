"""Offline Home Assistant tests for the 15 First-Set sculpted Pro Looks, motif keys,
optional Quick Controls navigation (look/radial/paged), and older receiver look_motifs_v1 fallback."""

import json
from pathlib import Path
from types import SimpleNamespace

import yaml

from fake_herald import action, pair, run, until


FIRST_SET_IDS = (
    "fanfare", "porcelain", "index", "canopy", "whisper",
    "stereo", "odeon", "koi", "departures", "aperture",
    "bonbon", "extra-life", "cutout", "louver", "form-club",
)


async def exercise(hass, east, west, root):
    from custom_components.herald import layout_import, pro, quick_controls as qc
    from custom_components.herald.editor_fields import MOTIFS, NAV_LAYOUTS, uses_motifs

    # 1. Catalog counts, tiers, and 15 First-Set IDs
    assert len(qc.BUILTIN_LOOKS) == 84, len(qc.BUILTIN_LOOKS)
    assert sorted(qc.PICKER_LOOKS) == sorted(qc.BUILTIN_LOOKS)
    assert qc.PICKER_LOOKS[:7] == ("aperture", "aurora-glass", "index", "porcelain", "stereo", "satsuma", "whisper")
    assert len(pro.FREE_LOOKS) == 10, len(pro.FREE_LOOKS)
    assert len(pro.PRO_BUILTIN_LOOKS) == 74, len(pro.PRO_BUILTIN_LOOKS)
    assert pro.FREE_LOOKS.isdisjoint(pro.PRO_BUILTIN_LOOKS)
    assert set(qc.BUILTIN_LOOKS) == pro.FREE_LOOKS | pro.PRO_BUILTIN_LOOKS
    for lid in FIRST_SET_IDS:
        assert lid in pro.PRO_BUILTIN_LOOKS, lid
        assert lid in pro.FIRST_SET_LOOKS, lid
        assert lid in qc.BUILTIN_LOOK_LABELS, lid
    for key in MOTIFS:
        assert key in pro.PRO_STYLE_KEYS, key
    print("PASS first-set catalog: 84 built-in Looks (10 Free + 74 Pro) and motif schema keys")

    # 2. Studio design import round-trip: Index plum #803AA6 + tile override #153732 + paged layout
    index_design = {
        "v": 1,
        "kind": "controls",
        "name": "Plum Index",
        "style": {
            "motif": "index",
            "motif_color": "#803AA6",
            "motif_secondary_color": "#FF7749",
            "motif_navigation": "paged",
            "background": "#F9FBFF",
            "opacity": 100,
        },
        "panel": {"layout": "paged", "dock": "panel", "appearance": "quick_control"},
        "labels": ["Lamps", "Shades", "Fan", "Sound"],
        "tiles": [{"background": "#153732"}, {}, {}, {}],
    }
    raw_idx = json.dumps(index_design)
    parsed = layout_import.parse_design(raw_idx, is_pro=True)
    assert layout_import.uses_design_motifs(parsed)
    bound = layout_import.bind_controls(
        parsed,
        ["light.lamps", "cover.shades", "fan.room", "media_player.sound"],
        {},
    )
    assert bound["quick_controls_layout"] == "paged", bound
    assert bound["quick_controls_style"]["motif"] == "index", bound
    assert bound["quick_controls_style"]["motif_color"] == "#803AA6", bound
    assert bound["quick_controls_overrides"]["light.lamps"]["style"]["background"] == "#153732", bound

    # A shared background in a Studio export is part of the panel, not a
    # request to replace every illustrated button with a flat rectangle.
    state = SimpleNamespace(state="on", attributes={"friendly_name": "Lights", "brightness": 179})
    illustrations = "monument matcha signal_box postcard deep_sea lilac_press speedway rosewater nocturne ink_wash".split()
    assert {key.replace("_", "-") for key in illustrations} == pro.ILLUSTRATED_LOOKS
    for look in pro.MOTIF_LOOKS:
        motif = look.replace("-", "_")
        design = {
            "v": 1, "kind": "controls", "name": "Essentials",
            "panel": {"layout": "look", "appearance": "quick_control", "dock": "panel", "show_clock": True},
            "style": {"motif": motif, "background": "#153732", "icon_color": "#64F7E3", "text_color": "#E2EFEE"},
            "labels": ["Lights", "Porch", "Fan"], "tiles": [{}, {"background": "#803AA6"}, {}],
        }
        panel = layout_import.bind_controls(layout_import.parse_design(json.dumps(design), is_pro=True),
                                            ["light.lamps", "light.porch", "fan.room"], {})
        def payload(entity):
            return qc.build_chip_payload(
                entity, state, "bottom_right", panel["quick_controls_overrides"][entity],
                appearance=panel["quick_controls_appearance"], bar_style=panel["quick_controls_style"],
                bar_look=panel["quick_controls_look"],
            )
        normal = payload("light.lamps")
        custom = payload("light.porch")
        assert normal.get("look") == look, (look, normal)
        if look in pro.ILLUSTRATED_LOOKS:
            try:
                layout_import.parse_design(json.dumps(design), is_pro=False)
            except PermissionError:
                pass
            else:
                raise AssertionError(f"Free accepted illustrated motif {look}")
        assert normal["style"]["motif"] == motif and normal["style"]["background"] == "#153732"
        assert custom.get("look") == look and custom["style"]["background"] == "#803AA6"
        assert "motif" not in custom["style"]
    print("PASS Studio panels preserve built-in motif palettes and individual backgrounds")

    # Free tier refuses motif designs and optional layouts
    for layout in NAV_LAYOUTS:
        assert layout in qc.VALID_LAYOUTS, layout
        d = {
            "v": 1, "kind": "controls", "name": f"Test {layout}",
            "style": {"background": "#141321"},
            "panel": {"layout": layout},
            "labels": ["Lamps", "Shades"],
        }
        p_pro = layout_import.parse_design(json.dumps(d), is_pro=True)
        assert layout_import.uses_design_motifs(p_pro)
        try:
            layout_import.parse_design(json.dumps(d), is_pro=False)
        except PermissionError:
            pass
        else:
            raise AssertionError(f"Free should refuse layout {layout}")

    try:
        layout_import.parse_design(raw_idx, is_pro=False)
    except PermissionError:
        pass
    else:
        raise AssertionError("Free should refuse motif design")

    # Whisper pine #153732 AND separate 85% opacity round-trip
    wh_pine = qc.normalize_style({"motif": "whisper", "background": "#153732", "opacity": 95})
    assert wh_pine["motif"] == "whisper" and wh_pine["background"] == "#153732" and wh_pine["opacity"] == 95
    wh_85 = qc.normalize_style({"motif": "whisper", "background": "#14131F", "opacity": 85})
    assert wh_85["motif"] == "whisper" and wh_85["background"] == "#14131F" and wh_85["opacity"] == 85
    assert uses_motifs(wh_85)
    print("PASS Studio import round-trip: Index plum + tile override, Whisper pine + 85%, radial/look/paged Pro gate")

    # 3. Capability gating: East supports look_motifs_v1=True; West simulates an older receiver (look_motifs_v1=False)
    east.flags["look_motifs_v1"] = True
    west.flags["look_motifs_v1"] = False
    hass.states.async_set("light.lamps", "on", {
        "friendly_name": "Lamps", "brightness": 179,
        "supported_color_modes": ["brightness"], "color_mode": "brightness",
    })
    east_entry, west_entry = await pair(hass, east), await pair(hass, west)
    east_dev = east_entry.runtime_data.device_id
    west_dev = west_entry.runtime_data.device_id

    # 3a. herald.show_card with First-Set Look + motif_color succeeds on East
    res_east = await action(
        hass, "show_card",
        device_id=east_dev,
        title="Movie night",
        message="Dim the lamps and close the shades?",
        look="index",
        style={"motif": "index", "motif_color": "#803AA6"},
    )
    assert res_east[east_dev]["ok"] is True, res_east
    card_posts = [b for m, p, b in east.calls if m == "POST" and p == "cards"]
    assert card_posts, east.calls
    last_card = card_posts[-1]
    assert last_card["look"] == "index", last_card
    assert last_card["style"].get("motif_color") == "#803AA6", last_card

    # 3b. herald.show_card with First-Set Look or motif fields is refused cleanly on older receiver West
    res_west = await action(
        hass, "show_card",
        device_id=west_dev,
        title="Movie night",
        message="Dim the lamps",
        look="fanfare",
    )
    assert res_west[west_dev]["ok"] is False, res_west

    res_west_m = await action(
        hass, "show_card",
        device_id=west_dev,
        title="Movie night",
        message="Dim the lamps",
        style={"motif": "whisper", "background": "#153732"},
    )
    assert res_west_m[west_dev]["ok"] is False, res_west_m
    print("PASS herald.show_card capability gate: succeeds on look_motifs_v1 TV, refuses cleanly on older TV")

    # 4. Quick Controls sync on East (preserves motif + radial layout) vs West (strips motif keys & falls back to row)
    chip_id = qc.chip_id_for("light.lamps")
    qc_opts = {
        "quick_controls": ["light.lamps"],
        "quick_controls_appearance": "quick_control",
        "quick_controls_position": "bottom_right",
        "quick_controls_layout": "radial",
        "quick_controls_dock": "panel",
        "quick_controls_look": "aperture",
        "quick_controls_style": {"motif": "aperture", "motif_color": "#803AA6", "motif_navigation": "radial"},
    }
    hass.config_entries.async_update_entry(east_entry, options=dict(qc_opts))
    hass.config_entries.async_update_entry(west_entry, options=dict(qc_opts))
    await until(lambda: chip_id in east.chips and chip_id in west.chips)

    east_chip = east.chips[chip_id]
    assert east_chip.get("look") == "aperture", east_chip
    assert east_chip.get("style", {}).get("motif") == "aperture", east_chip
    assert east_chip.get("style", {}).get("motif_color") == "#803AA6", east_chip
    assert east.settings["display"]["chip_layouts"].get("bottom_right") == "radial", east.settings["display"]

    west_chip = west.chips[chip_id]
    assert west_chip.get("look") != "aperture", west_chip
    assert "motif" not in (west_chip.get("style") or {}), west_chip
    assert "motif_color" not in (west_chip.get("style") or {}), west_chip
    assert west.settings["display"]["chip_layouts"].get("bottom_right") in ("row", "grid"), west.settings["display"]
    print("PASS Quick Controls fallback: look_motifs_v1 TV gets radial+aperture, older TV falls back cleanly to grid/row without motif keys")

    # Exercise the public example from a default square row on an updated TV.
    docs = (Path(__file__).parents[2] / "docs/EXAMPLES.md").read_text()
    snippet = docs.split("### Try the dial or the slats", 1)[1].split("```yaml\n", 1)[1].split("\n```", 1)[0]
    data = yaml.safe_load(snippet)["data"]
    data.pop("entity_id")
    hass.config_entries.async_update_entry(east_entry, options={"quick_controls": ["light.lamps"]})
    await until(lambda: east.chips.get(chip_id, {}).get("variant") == "square")
    for look in [data["look"], "louver", "whisper"]:
        result = await action(hass, "set_quick_controls", device_id=east_dev, **{**data, "look": look})
        assert result[east_dev]["ok"], result
        assert east.settings["display"]["chip_layouts"]["bottom_right"] == "look", east.settings["display"]
        assert east.chips[chip_id]["variant"] == "quick_control" and east.chips[chip_id]["look"] == look
    print("PASS guide YAML switches a square row to filled Aperture, Louver and Whisper panels")


if __name__ == "__main__":
    run(exercise)
