"""Offline contract for choosing one TV, performing one action and reporting its outcome."""
from copy import deepcopy
import json
from pathlib import Path

LIMIT = 64 * 1024

# Independent of the fixture. Both clients must exercise each ID against their real
# runner. A lost reply still counts as one attempted mutation.
GROUPS = (
    ("cinema", "applied", 1, "mode-paid mode-linked tv-only-in-app lock-mode alias-collision mobile-grant"),
    ("cinema", "unchanged", 0, "mode-same"),
    ("cinema", "blocked", 0, "complete-only free sender household unsupported bad-flag "
                             "tv-only mobile-expired mobile-unknown mobile-lost re-pair forgotten revoked"),
    ("normal", "applied", 1, "expired-recovery guest-exit"),
    ("normal", "blocked", 0, "guest-normal"),
    ("night", "blocked", 0, "guest-mode"),
    ("gaming", "applied", 1, "partial"),
    ("panel", "blocked", 0, "guest panel-unlinked"),
    ("panel", "applied", 1, "lock-panel panel-confirm"),
    ("panel", "unchanged", 0, "panel-active"),
    ("panel", "unconfirmed", 1, "panel-timeout panel-stolen"),
    ("panel", "stale", 0, "stale"),
    ("start", "applied", 1, "lock-private"),
    ("start", "locked", 0, "lock-os"),
    ("start", "blocked", 0, "guest-tour"),
    ("start", "unconfirmed", 1, "tour-replaced"),
    ("pause", "blocked", 0, "tour-foreign"),
    ("cinema", "offline", 0, "offline"),
    ("cinema", "unconfirmed", 1, "ambiguous"),
    ("cinema", "busy", 1, "twice"),
    ("cinema", "sample", 0, "sample"),
    *((verb, "applied", 1, "tour-" + verb) for verb in "start pause resume previous next stop test".split()),
)
EXPECTED = {
    name: dict(id=name, tv="west" if name == "alias-collision" else "east",
               operation=operation, result=result, writes=writes)
    for operation, result, writes, names in GROUPS for name in names.split()
}


def unique(pairs):
    result = dict(pairs)
    if len(result) != len(pairs):
        raise ValueError("duplicate object key")
    return result


def check(raw):
    if len(raw) > LIMIT:
        raise ValueError("oversize fixture")
    data = json.loads(raw.decode("utf-8"), object_pairs_hook=unique)
    if (type(data) is not dict or data.keys() != {"v", "cases"} or type(data["v"]) is not int
            or data["v"] != 1 or type(data["cases"]) is not list or len(data["cases"]) != len(EXPECTED)):
        raise ValueError("invalid version, root or case count")
    for row, name in zip(data["cases"], sorted(EXPECTED)):
        if row != EXPECTED[name] or type(row["writes"]) is not int:
            raise ValueError(f"wrong fields, order or outcome for {name}")
    return data


def self_test(data):
    def reject(raw):
        try:
            check(raw)
        except ValueError:
            return
        raise AssertionError("accepted an invalid contract")

    raw = json.dumps(data).encode()
    reject(raw.replace(b'"v": 1', b'"v": 1, "v": 1', 1))
    reject(raw.replace(b'"writes": 1', b'"writes": 1, "writes": 1', 1))
    reject(raw + b" " * LIMIT)
    reject(b"\xff")
    rows = data["cases"]
    for candidate in (dict(data, v=True), dict(data, v=1.0), dict(data, role="manager"),
                      dict(data, cases=rows[1:]), dict(data, cases=[rows[1], *rows[1:]]),
                      dict(data, cases=rows[::-1])):
        reject(json.dumps(candidate).encode())
    for index, row in enumerate(rows):
        for change in ({"writes": bool(row["writes"])}, {"writes": 2}, {"writes": 1 - row["writes"]},
                       {"role": "manager"}, {"tv": "east" if row["tv"] == "west" else "west"},
                       {"result": "blocked" if row["result"] == "applied" else "applied"},
                       {"operation": "normal" if row["operation"] != "normal" else "cinema"}):
            candidate = deepcopy(data)
            candidate["cases"][index].update(change)
            reject(json.dumps(candidate).encode())


if __name__ == "__main__":
    with Path(__file__).with_name("phone_actions_v1.json").open("rb") as fixture:
        self_test(check(fixture.read(LIMIT + 1)))
    print(f"PASS {len(EXPECTED)} phone actions and negative controls")
