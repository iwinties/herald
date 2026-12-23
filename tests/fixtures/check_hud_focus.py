#!/usr/bin/env python3
"""Reference solver for hud_focus_r1.json (PLAN-20261222-hud-focus).

Android, Samsung and LG each implement these rules. This checks the fixture itself and that focus can
reach every target from every other one.
"""
import json
import sys
from pathlib import Path

KEYS = ("up", "down", "left", "right")


def solve(targets, height, source, key, remembered=None):
    """The target that key moves to, or source when nothing lies in that direction."""
    by_id = {t["id"]: t for t in targets}
    ax, ay, aw, ah = by_id[source]["rect"]
    slop = max(1, height // 135)
    best = None
    for order, target in enumerate(targets):
        if target["id"] == source:
            continue
        bx, by, bw, bh = target["rect"]
        gap = {"right": bx - ax - aw, "left": ax - bx - bw, "down": by - ay - ah, "up": ay - by - bh}[key]
        if gap < -slop:
            continue
        if key in ("left", "right"):
            a, al, b, bl = ay, ah, by, bh
        else:
            a, al, b, bl = ax, aw, bx, bw
        cross = max(0, b - a - al, a - b - bl)
        off = abs(2 * b + bl - 2 * a - al)
        score = (cross > 0, max(0, gap) + 2 * cross, off, order)
        if best is None or score < best[0]:
            best = (score, target)
    if best is None:
        # Nothing lies past the edge: an item this one overlaps counts by its middle.
        axis, sign = (0 if key in ("left", "right") else 1), (1 if key in ("right", "down") else -1)
        mid = lambda r: (2 * r[0] + r[2], 2 * r[1] + r[3])
        here = mid(by_id[source]["rect"])
        for order, target in enumerate(targets):
            bx, by, bw, bh = target["rect"]
            there = mid(target["rect"])
            ahead = sign * (there[axis] - here[axis])
            if ahead > 0 and bx < ax + aw and ax < bx + bw and by < ay + ah and ay < by + bh:
                score = (ahead + abs(there[1 - axis] - here[1 - axis]), order)
                if best is None or score < best[0]:
                    best = (score, target)
    if best is None:
        return source
    target = best[1]
    if target["group"] != by_id[source]["group"]:
        last = by_id.get((remembered or {}).get(target["group"]))
        if last and last["group"] == target["group"]:
            return last["id"]
    return target["id"]


def start(targets):
    """The first Quick Controls item, or None to keep the receiver's usual start."""
    # "square" is a Quick Control on a Free TV: another tile shape, the same source.
    return next((t["id"] for t in targets if t.get("quick")), None)


def line(edge, center, corners, gap):
    """How far the center row moves away from its edge so it clears these corner rows."""
    return max([cy + ch + gap - center[1] if edge == "top" else center[1] + center[3] + gap - cy
                for _, cy, _, ch in corners], default=0)


def slide(box, others, width, gap, chip=None):
    """The shortest way sideways to a free spot, or None. The left one wins a tie. A bubble stays under its chip."""
    x, y, w, h = box
    near = [(ox, ow) for ox, oy, ow, oh in others if y < oy + oh and oy < y + h]
    spots = []
    for at in {x, *range(gap, width - gap - w + 1)}:
        if any(at < ox + ow + gap and ox < at + w + gap for ox, ow in near):
            continue
        if chip and 2 * (min(at + w, chip[0] + chip[2]) - max(at, chip[0])) < min(w, chip[2]):
            continue
        spots.append((abs(at - x), at - x))
    return min(spots)[1] if spots else None


def row(edge, center, corners, cameras, width, height):
    """Where the center row goes, [sideways, away from its edge]: past the corner rows, then beside the cameras."""
    gap = height // 100
    x, y, w, h = center
    touched = [c for c in corners if x < c[0] + c[2] + gap and c[0] < x + w + gap and y < c[1] + c[3] and c[1] < y + h]
    first = max(0, line(edge, center, touched, gap))
    if not cameras:
        return [0, first]
    for move in (first, max(first, line(edge, center, corners, gap))):
        side = slide([x, y + move if edge == "top" else y - move, w, h], corners + cameras, width, gap)
        if side is not None:
            return [side, move]
    return [0, first]


def close_spots(taken, rows):
    """Where "Back · Close HUD" can go, best first."""
    free = {"bottom_center": "bottom" not in taken and not {"bottom_left", "bottom_right"} & set(rows),
            "bottom_right": "bottom_right" not in taken, "bottom_left": "bottom_left" not in taken, "top": True}
    return [spot for spot, ok in free.items() if ok]


def close_box(spots, size, others, width, height):
    """The first of these spots where the hint covers nothing, or None."""
    (w, h), gap, left, edge = size, height // 100, round(width * .03), round(height * .03)
    for spot in spots:
        x = {"bottom_left": left, "bottom_right": width - left - w}.get(spot, (width - w) // 2)
        y = edge if spot == "top" else height - edge - h
        if all(x >= ox + ow + gap or ox >= x + w + gap or y >= oy + oh + gap or oy >= y + h + gap for ox, oy, ow, oh in others):
            return [x, y, w, h]
    return None


def label(mode, source):
    text = "Mode: " + mode.capitalize()
    return text + " · Auto" if source in ("rule", "default") else text


def main():
    doc = json.loads(Path(__file__).with_name("hud_focus_r1.json").read_text(encoding="utf-8"))
    width, height, errors = doc["width"], doc["height"], []

    def expect(where, got, want):
        if got != want:
            errors.append(f"{where}: got {got!r}, expected {want!r}")

    for name, layout in doc["layouts"].items():
        ids = [t["id"] for t in layout["targets"]]
        for first in ids:
            seen, queue = {first}, [first]
            while queue:
                at = queue.pop()
                for key in KEYS:
                    to = solve(layout["targets"], height, at, key)
                    if to not in seen:
                        seen.add(to)
                        queue.append(to)
            if len(seen) != len(ids):
                errors.append(f"{name}: {sorted(set(ids) - seen)} cannot be reached from {first}")
    for m in doc["moves"]:
        got = solve(doc["layouts"][m["layout"]]["targets"], height, m["from"], m["key"], m.get("remembered"))
        expect(f"{m['layout']} {m['from']} {m['key']}", got, m["to"])
    for s in doc["starts"]:
        expect(f"start {s['layout']}", start(doc["layouts"][s["layout"]]["targets"]), s["to"])
    for i, r in enumerate(doc["rows"]):
        expect(f"rows[{i}]", row(r["edge"], r["center"], r["corners"], r.get("cameras", []), width, height), r["move"])
    for i, b in enumerate(doc["bubbles"]):
        expect(f"bubbles[{i}]", slide(b["bubble"], [b["center"]], width, height // 100, b["chip"]) or 0, b["move"])
    for item in doc["labels"]:
        expect(f"label {item['mode']} {item['source']}", label(item["mode"], item["source"]), item["text"])
    for i, c in enumerate(doc["close_hint"]):
        expect(f"close_hint[{i}]", close_spots(c["taken"], c["rows"]), c["spots"])
        if "box" in c:
            expect(f"close_hint[{i}] box", close_box(c["spots"], c["size"], c["others"], width, height), c["box"])
    if errors:
        sys.exit("\n".join(errors))
    print(f"PASS hud focus fixture: {len(doc['moves'])} moves, {len(doc['layouts'])} layouts fully reachable, "
          f"{len(doc['starts'])} starts, {len(doc['rows'])} rows, "
          f"{len(doc['bubbles'])} bubbles, {len(doc['labels'])} labels, {len(doc['close_hint'])} close hints")


if __name__ == "__main__":
    main()
