"""Verify the shared offline receiver contracts, independent of any receiver build."""
import argparse
import copy
import itertools
import json
from pathlib import Path

PLATFORMS = ("android_tv", "fire_tv", "tizen4", "tizen9", "webos")
LICENSES = ("free", "pro", "complete", "expired", "deactivated")
BASELINES = ("current", "existing")


def require(ok, message):
    if not ok:
        raise ValueError(message)


def exact(a, b):
    # Python normally accepts True == 1.
    return json.dumps(a, sort_keys=True) == json.dumps(b, sort_keys=True)


def unique(pairs):
    result = dict(pairs)
    require(len(pairs) == len(result), "duplicate JSON key")
    return result


def expected(platform, baseline, license_state):
    old = baseline == "existing"
    paid = license_state in ("pro", "complete")
    wide = old or paid
    counts = ((12, 10, 32, 6, 4, 9, 8) if paid else
              (12, 3, 32, 4, 4, 9, 1) if old else (3, 2, 3, 2, 2, 4, 1))
    keys = ("status_chips", "quick_controls", "custom_looks", "card_buttons",
            "phone_replies", "wall_cells", "panels")
    limits = dict(zip(keys, counts))
    limits.update(baseline=baseline, rotation=wide, timed_pages=wide, preload_all=wide)
    over = {k: 402 for k in keys[:-1]}
    if wide:
        over.update(status_chips=409, custom_looks=409, phone_replies=400, wall_cells=400)
    if paid:
        over.update(quick_controls=409, card_buttons=400)
    receipt = {"android_tv": "phone", "fire_tv": "phone", "webos": "separate"}.get(platform, "shared")
    return dict(allowances_v1=limits, free_card_buttons=4 if old else 2, max_card_buttons=6,
                reply_limit=counts[4], status=200, receipt=receipt, over=over,
                four_replies=200 if wide else 402, timed_wall=200 if wide else 402)


def validate(doc, release):
    require(set(doc) == {"release", "cases", "scenarios"} and exact(doc["release"], release), "version")
    missing = set(itertools.product(PLATFORMS, BASELINES, LICENSES))
    ids = set()
    for row in doc["cases"]:
        require(set(row) == {"case", "platform", "baseline", "license", "before", "operation",
                             "expect", "after"}, "case schema")
        key = (row["platform"], row["baseline"], row["license"])
        require(key in missing and row["case"] not in ids, "missing or duplicate case")
        ids.add(row["case"])
        missing.remove(key)
        require(exact(row["before"], {"initialized": key[1] == "existing"})
                and exact(row["after"], {"baseline": key[1]})
                and row["operation"] == "exercise_matrix", row["case"])
        require(exact(row["expect"], expected(*key)), row["case"] + " incorrect result")
    require(not missing, "missing cases")
    library = {x["id"]: x for x in doc["scenarios"]}
    require(len(library) == len(doc["scenarios"]), "duplicate scenario")
    required = {"legacy_four", "legacy_wall", "old_manual", "old_reply_status", "invalid_camera",
                "capacity", "order", "mixed", "precedence", "pre_policy", "update", "import"}
    require(required <= library.keys(), "incomplete scenario library")
    require(len(library["legacy_four"]["body"]["buttons"]) == 4
            and library["legacy_wall"]["body"]["interval"] == 15, "legacy request")
    for name, route, result in (
        ("legacy_four", "POST /v1/companion/cards", "four_replies"),
        ("legacy_wall", "POST /v1/monitors", "timed_wall"),
        ("old_manual", "POST /v1/monitors", 200),
        ("old_reply_status", "GET /v1/companion", 200),
        ("invalid_camera", "POST /v1/monitors", 400),
    ):
        request = library[name]
        require(request["route"] == route and exact(request["expect"], result), name)
    require(library["mixed"]["targets"] == [
        {"tv": "a", "baseline": "existing", "reply_limit": 4},
        {"tv": "b", "baseline": "current", "reply_limit": 2}], "mixed TVs")
    require(library["mixed"]["select"] == min(tv["reply_limit"] for tv in library["mixed"]["targets"])
            and library["mixed"]["send_on_mismatch"] == 0, "mixed TV selection")
    require(library["order"]["current_visible"] == library["order"]["stored"][:3]
            and library["order"]["restored"] == library["order"]["stored"], "order")
    require(library["capacity"]["methods"] == ["single", "bulk"]
            and library["capacity"]["vectors"] == ["at_limit", "over", "update_same_id", "expired_slot",
                "over_after_downgrade", "reduce", "reject_no_side_effects"]
            and exact(library["import"]["adjust"], [True, False])
            and library["import"]["hours"] == [23, 24]
            and library["import"]["delete_refunds"] is False, "operation coverage")
    require(exact(library["pre_policy"]["fallback"],
                  dict(free_card_buttons=3, reply_limit=4, shared_chips=True)), "old device")
    require(library["precedence"]["errors"] == [400, 413, 401, 403, 405, 400, 402, 409, 429, 500],
            "failure order")
    require(library["update"]["paths"] == [["0.10.3", "r1", "r2", "existing"],
            ["0.10.3", "r2", "existing"], ["r1", "r2", "current"]], "upgrade paths")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--release", type=int, required=True, choices=[1, 2])
    release = parser.parse_args().release
    path = Path(__file__).with_name(f"paid_r{release}.json")
    doc = json.loads(path.read_text(encoding="utf-8"), object_pairs_hook=unique)
    validate(doc, release)
    for mutation in ("drop", "duplicate", "old", "type"):
        broken = copy.deepcopy(doc)
        rows = broken["cases"]
        limits = next(x for x in rows if x["license"] == "free" and
                      x["baseline"] == "current")["expect"]["allowances_v1"]
        if mutation == "drop":
            rows.pop()
        elif mutation == "duplicate":
            rows[-1] = rows[0]
        elif mutation == "old":
            limits.update(status_chips=12, card_buttons=4, quick_controls=3)
        else:
            limits["rotation"] = 0
        try:
            validate(broken, release)
        except ValueError:
            continue
        raise AssertionError("accepted " + mutation)
    print(f"R{release}: {len(doc['cases'])} cases, {len(doc['scenarios'])} scenarios, four negative checks passed")


if __name__ == "__main__":
    main()
