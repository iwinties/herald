#!/usr/bin/env python3
"""Measure Herald's bundled camera player with generated loopback WebRTC video."""

import argparse
import collections
import hashlib
import json
import math
import os
from pathlib import Path
import random
import re
import shutil
import signal
import subprocess
import sys
import tempfile
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

from fixtures import SEED, checked_aspect, browser_geometry, encoded_geometry, generate_fixtures

ROOT = Path(__file__).resolve().parent.parent.parent
PAGE = "app/res/raw/webrtc.html"
SLOT_KEYS = set(
    """
slot sent encoded tail_gap_ms steady_sent steady_encoded initial_width initial_height final_width final_height steady_emitted steady_presented steady_duration_ms steady_decoded steady_received steady_stalls steady_missed_callbacks peer_state offer_candidates answer_candidates start_ms answer_ms first_ms first_packet_ms first_decode_ms observed_inbound packets received decoded
keyframes codec presented page_callbacks starts emitted sender_ms duration_ms gap_p95_ms gap_max_ms sample_max_ms failed
""".split()
)


def percentile(values, fraction):
    ordered = sorted(values)
    return ordered[max(0, math.ceil(fraction * len(ordered)) - 1)] if ordered else None


def classify(s):
    """Latest independently observed stage. Absence of a statistic is unknown."""
    if s["first_ms"] is not None:
        return "presented"
    if s["decoded"] and s["decoded"] > 0:
        return "awaiting_presentation"
    if s["packets"] and s["packets"] > 0:
        return "awaiting_decode"
    if s["answer_ms"] is not None:
        return "awaiting_video_or_unobserved"
    return "awaiting_answer"


def partition(rows):
    groups = collections.defaultdict(list)
    for row in rows:
        job = row["job"]
        groups[
            (
                job["variant"],
                job["count"],
                job["warm"],
                job["reverse"],
                job["fault"],
                job["steady_ms"],
                job.get("treatment", "control"),
                job.get("phase", "startup"),
            )
        ].append(row["result"])
    summaries = []
    for key, results in sorted(groups.items()):
        successes = [
            v["all_ready_ms"] for v in results if v["all_ready_ms"] is not None
        ]
        tiles = collections.defaultdict(list)
        for r in results:
            for tile in r["slots"]:
                tiles[tile["slot"]].append(tile)
        by_slot = []
        for index, items in sorted(tiles.items()):
            latencies = [t["first_ms"] for t in items if t["first_ms"] is not None]
            by_slot.append(
                dict(
                    slot=index,
                    ready=len(latencies),
                    attempts=len(items)
                    + sum(
                        t["slot"] == index
                        for r in results
                        for t in r.get("retired", [])
                    ),
                    failed_attempts=sum(t["first_ms"] is None for t in items)
                    + sum(
                        t["slot"] == index and t["first_ms"] is None
                        for r in results
                        for t in r.get("retired", [])
                    ),
                    presented_fps_p05=percentile([t["steady_presented"] * 1000 / t["steady_duration_ms"]
                        for t in items if t.get("steady_presented") is not None and t.get("steady_duration_ms")], .05),
                    presentation_ratio=percentile(
                        [
                            t["steady_presented"] / t["steady_emitted"]
                            for t in items
                            if t.get("steady_presented") is not None
                            and t.get("steady_emitted")
                        ],
                        0.5,
                    ),
                    p95_of_trial_gap_p95_ms=percentile(
                        [
                            t["gap_p95_ms"]
                            for t in items
                            if t.get("gap_p95_ms") is not None
                        ],
                        0.95,
                    ),
                    total=len(results),
                    first_p50_ms=percentile(latencies, 0.50),
                    first_p95_ms=percentile(latencies, 0.95),
                    stages=dict(collections.Counter(classify(t) for t in items)),
                    observed_stalls=sum(t.get("steady_stalls", 0) or 0 for t in items)
                    if any(t.get("steady_stalls") is not None for t in items)
                    else None,
                )
            )
        variant, count, warm, reverse, fault, steady, treatment, phase = key
        firsts = [
            min(times)
            for r in results
            if (
                times := [
                    t["first_ms"] for t in r["slots"] if t["first_ms"] is not None
                ]
            )
        ]
        summaries.append(
            dict(
                variant=variant,
                count=count,
                warm=warm,
                reverse=reverse,
                fault=fault,
                steady_ms=steady, treatment=treatment, phase=phase,
                trials=len(results),
                ready=len(successes),
                ready_by_deadline=sum(
                    t <= (90000 if fault else 45000) for t in successes
                ),
                first_tile_p95_ms=percentile(firsts, 0.95),
                all_p50_ms=percentile(successes, 0.5),
                all_p95_ms=percentile(successes, 0.95),
                tiles=by_slot,
            )
        )
    return summaries


def compare(before, after):
    """Score startup and visible-frame movement; device promotion needs separate resource evidence."""

    def groups(report, variant):
        rows = [r for r in report["trials"] if r["job"]["variant"] == variant and r["job"].get("phase", "startup") == "startup"]
        return {
            (r["count"], r["warm"], r["reverse"], r["fault"], r["steady_ms"]): r
            for r in partition(rows)
        }

    if any(
        before.get(field) != after.get(field)
        for field in ("schema", "seed", "browser_sha256", "resource_scope", "receiver_diagnostics", "source_audio", "harness_sha256")
    ):
        raise ValueError("incomparable receiver or fixture configuration")
    left = groups(before, "A")
    variant = "B" if any(r["job"]["variant"] == "B" for r in after["trials"]) else "A"
    right = groups(after, variant)
    if not left or left.keys() != right.keys():
        raise ValueError("incomparable layouts")
    decisions = []
    for key in sorted(left):
        control, candidate = left[key], right[key]
        old, new = control["all_p95_ms"], candidate["all_p95_ms"]
        gain = None if old is None or new is None else old - new
        healthy = (
            control["trials"] == candidate["trials"]
            and candidate["ready"] == candidate["trials"]
        )
        enough = healthy and candidate["trials"] >= 30
        slot_decisions = []
        for a, b in zip(control["tiles"], candidate["tiles"], strict=True):
            ga, gb = a["p95_of_trial_gap_p95_ms"], b["p95_of_trial_gap_p95_ms"]
            ra, rb = a["presentation_ratio"], b["presentation_ratio"]
            measured = all(v is not None for v in (ga, gb, ra, rb))
            slot_decisions.append(
                dict(
                    slot=b["slot"],
                    rendering_gain=bool(
                        enough
                        and measured
                        and (ga > 0 and gb <= ga * 0.8 or rb - ra >= 0.05)
                    ),
                    sustained_target=bool(
                        measured
                        and key[4] >= 900000
                        and b.get("presented_fps_p05") is not None
                        and b["presented_fps_p05"] >= 14.25
                        and rb >= 0.95
                        and gb <= 2 * 1000 / 15
                    ),
                    new_failed_attempts=b["failed_attempts"] - a["failed_attempts"],
                )
            )
        decisions.append(
            dict(
                count=key[0],
                warm=key[1],
                reverse=key[2],
                fault=key[3],
                steady_ms=key[4],
                trials=candidate["trials"],
                ready=candidate["ready"],
                gain_ms=gain,
                startup_gate=bool(
                    enough
                    and gain is not None
                    and old
                    and gain >= 150
                    and gain / old >= 0.15
                ),
                recovery_time_gate=bool(
                    enough and key[3] and gain is not None and gain >= 3000
                ),
                deadline_gate=bool(
                    enough and candidate["ready_by_deadline"] == candidate["trials"]
                ),
                slots=slot_decisions,
                unaffected_regression=bool(
                    gain is not None and -gain > max(100, old * 0.05)
                ),
                all_ready_target=bool(
                    enough
                    and new is not None
                    and new <= (2000 if key[0] == 1 else 4000)
                ),
                hardware_qualification="unverified",
            )
        )
    return decisions


def check_result(result, job):
    expected = {
        "slots",
        "retired",
        "sibling_gain",
        "all_ready_ms",
        "status",
        "elapsed_ms",
        "attempts",
    }
    expected.add("lifecycle")
    life = result.get("lifecycle")
    if (
        not isinstance(life, dict)
        or set(life) != {"opened", "closed", "peak_open", "unclosed", "stills"}
        or any(type(v) is not int or not 0 <= v < 100000 for v in life.values())
        or life["opened"] != life["closed"]
        or life["unclosed"]
        or life["peak_open"] > life["opened"]
    ):
        raise ValueError("unbalanced fixture lifecycle")
    if job.get("treatment") == "no_still" and life["stills"]:
        raise ValueError("suppressed still was encoded")
    if set(result) != expected or result["status"] not in {"timeout", "ready"}:
        raise ValueError("invalid trial result")

    def number(x):
        return (
            x is None
            or type(x) in (int, float)
            and math.isfinite(x)
            and 0 <= x <= 2**53
        )

    if not all(number(result[k]) for k in ["all_ready_ms", "elapsed_ms", "attempts"]):
        raise ValueError("invalid trial timing")
    for name in ("slots", "retired"):
        tiles = result[name]
        if not isinstance(tiles, list) or len(tiles) > (
            1 if name == "retired" else job["count"]
        ):
            raise ValueError("invalid slot count")
        unique = set()
        for t in tiles:
            if t["peer_state"] not in {
                "new",
                "connecting",
                "connected",
                "disconnected",
                "failed",
                "closed",
            }:
                raise ValueError("invalid peer state")
            if set(t) != SLOT_KEYS or t["codec"] not in {
                None,
                "vp8",
                "vp9",
                "av1",
                "h264",
                "h265",
            }:
                raise ValueError("invalid metric keys or codec")
            if (
                type(t["slot"]) is not int
                or not 0 <= t["slot"] < job["count"]
                or t["slot"] in unique
            ):
                raise ValueError("invalid slot identity")
            unique.add(t["slot"])
            if not all(type(t[k]) is bool for k in ["failed", "observed_inbound"]):
                raise ValueError("invalid metric flags")
            if not all(
                number(t[k])
                for k in SLOT_KEYS
                - {"codec", "peer_state", "failed", "observed_inbound"}
            ):
                raise ValueError("invalid numeric metric")
    gains = result["sibling_gain"]
    if gains is not None and (
        not isinstance(gains, list)
        or len(gains) != job["count"]
        or not all(map(number, gains))
    ):
        raise ValueError("invalid sibling observation")
    if result["status"] == "ready" and (
        result["all_ready_ms"] is None
        or len(result["slots"]) != job["count"]
        or any(
            t["first_ms"] is None or not t["decoded"] or not t["presented"]
            for t in result["slots"]
        )
    ):
        raise ValueError("first frame lacked real decoded and presented video")
    if job.get("treatment") == "resize" and result["status"] == "ready":
        tile = result["slots"][0]
        iw, ih = tile["initial_width"], tile["initial_height"]
        fw, fh = tile["final_width"], tile["final_height"]
        # WebRTC adapts coded resolution under CPU or bandwidth pressure; the display
        # aspect and peer lifetime are the two invariants of this fixture.
        if (
            not all((iw, ih, fw, fh))
            or abs(iw - ih * 16 / 9) > 2
            or abs(fw - fh * 9 / 16) > 2
            or tile["starts"] != 1
        ):
            raise ValueError(
                f"unexpected live aspect or negotiation count: {iw}x{ih} to {fw}x{fh}, {tile['starts']} offers"
            )
    if job.get("treatment") == "mixed" and result["status"] == "ready":
        for tile in result["slots"]:
            aspect = (16/9, 4/3, 1, 9/16)[tile["slot"]]
            width, height = tile["final_width"], tile["final_height"]
            if not height or not width or abs(width - aspect*height) > 2 or tile["starts"] != 1:
                raise ValueError("mixed wall lost the source aspect or reopened a peer")
    if job.get("treatment") == "stagger" and result["status"] == "ready":
        if max(t["start_ms"] for t in result["slots"] if t["slot"] != 0) > 2500:
            raise ValueError("slow first cell blocked a sibling's admission")
    if job["fault"]:
        dead = result["retired"]
        if (
            len(dead) != 1
            or dead[0]["first_ms"] is not None
            or dead[0]["packets"]
            or dead[0]["answer_ms"] is None
        ):
            raise ValueError("silent fixture did not negotiate and withhold video")
        if (
            not gains
            or len([x for x in gains if x is not None and x > 0]) != job["count"] - 1
        ):
            raise ValueError("healthy siblings failed to advance")


def self_test():
    """Deterministic stage replay; the Android timer here is a model."""
    assert percentile([], 0.95) is None and percentile(range(1, 21), 0.95) == 19

    def replay(events):
        tile = dict(first_ms=None, decoded=None, packets=None, answer_ms=None)
        seen = []
        closed = False
        generation = 0
        last_presentation = None
        for ms, gen, event in events:
            if gen != generation:
                continue
            if event == "close":
                closed = True
                continue
            if event == "retry":
                generation += 1
                closed = False
                last_presentation = None
                tile = dict.fromkeys(tile)
                continue
            if closed:
                continue
            if event == "error":
                seen.append((ms, "failed"))
                closed = True
                continue
            if event == "answer":
                tile["answer_ms"] = ms
            if event == "packet":
                tile["packets"] = (tile["packets"] or 0) + 1
            if event == "decode":
                tile["decoded"] = (tile["decoded"] or 0) + 1
            if event == "present":
                if tile["first_ms"] is None:
                    tile["first_ms"] = ms
                last_presentation = ms
            if (
                event == "tick"
                and tile["first_ms"] is not None
                and last_presentation is not None
                and ms - last_presentation >= 4000
            ):
                seen.append((ms, "stall"))
                continue
            seen.append((ms, classify(tile)))
        return seen

    events = [
        (0, 0, "candidate"),
        (1500, 0, "answer"),
        (35000, 0, "tick"),
        (35000, 0, "close"),
        (35005, 0, "decode"),
        (40000, 0, "retry"),
        (40100, 1, "answer"),
        (40300, 1, "packet"),
        (41100, 1, "decode"),
        (41500, 1, "present"),
        (46000, 1, "tick"),
    ]
    assert [s for _, s in replay(events)] == [
        "awaiting_answer",
        "awaiting_video_or_unobserved",
        "awaiting_video_or_unobserved",
        "awaiting_video_or_unobserved",
        "awaiting_decode",
        "awaiting_presentation",
        "presented",
        "stall",
    ]
    assert replay([(0, 0, "error"), (1, 0, "answer")]) == [(0, "failed")]
    assert replay([(0, 0, "close"), (1, 0, "answer")]) == []
    assert replay(
        [(0, 0, "packet"), (1, 0, "retry"), (3, 0, "decode"), (4, 1, "candidate")]
    )[-1] == (4, "awaiting_answer")
    starts = [0]
    for delay in (5000, 15000, 30000, 60000, 60000):
        starts.append(starts[-1] + 35000 + delay)
    assert starts == [0, 40000, 90000, 155000, 250000, 345000]

    def tile(i, ms):
        return dict(slot=i, first_ms=ms, decoded=3, packets=5, answer_ms=200)

    j = dict(
        count=2, warm=False, reverse=False, fault=False, variant="A", steady_ms=1000
    )
    rows = [
        dict(job=j, result=dict(all_ready_ms=400, slots=[tile(0, 300), tile(1, 400)])),
        dict(
            job=j, result=dict(all_ready_ms=None, slots=[tile(0, 300), tile(1, None)])
        ),
    ]
    s = partition(rows)[0]
    assert s["trials"] == 2 and s["ready"] == 1 and s["tiles"][1]["ready"] == 1
    assert not compare({"trials": rows}, {"trials": rows})[0]["startup_gate"]
    assert len(partition(rows + [dict(rows[0], job=dict(j, warm=True))])) == 2
    slot = dict(slot=0, steady_emitted=10800, steady_presented=10530,
                steady_duration_ms=900000, gap_p95_ms=100, steady_stalls=0)
    soak = {"job": {"count": 1, "steady_ms": 900000},
            "result": {"status": "ready", "slots": [slot], "lifecycle": {}}}
    slow = summarize_soak(soak)
    assert slow["slots"][0]["fps"]["presented"] == 11.7
    assert slow["slots"][0]["pacing_target"] is False and not slow["resource_coverage"]
    assert not endurance_coverage([slow])["complete"]
    slot.update(steady_emitted=13500, steady_presented=13500)
    assert summarize_soak(soak)["slots"][0]["pacing_target"]
    soak["result"]["status"] = "timeout"
    assert not summarize_soak(soak)["full_duration"]
    soak["result"]["status"] = "ready"
    soak["job"]["steady_ms"] = slot["steady_duration_ms"] = 1800000
    soak["resources"] = [dict(monotonic_ms=i*15000, cpu_us=i*1000, memory_bytes=1,
                              pss_kib=101 if i < 60 else 120, nr_throttled=i,
                              throttled_usec=50*i) for i in range(120)]
    measured = summarize_soak(soak)
    assert measured["resource_coverage"] and measured["pss_final_three_within_10pct"] is False
    assert measured["throttling"]["nr_throttled"] == 119
    assert measured["throttling_5min"][0]["throttled_usec"] == 950
    contract = dict(width=720, height=576, sar="16/15")
    assert checked_aspect(contract, dict(width=720, height=576, sample_aspect_ratio="16:15")) == 4/3
    try:
        checked_aspect(contract, dict(width=720, height=576, sample_aspect_ratio="1:1"))
    except ValueError:
        pass
    else:
        raise AssertionError("square-pixel metadata passed the anamorphic contract")
    print(
        json.dumps(
            {"schema": "bench_v1", "deterministic_replay": "pass", "timer": "modeled"}
        )
    )


def executable(spec):
    if spec:
        p = Path(spec).expanduser()
    else:
        shells = list(
            (Path.home() / ".cache/ms-playwright").glob(
                "chromium_headless_shell-*/chrome-headless-shell-linux64/chrome-headless-shell"
            )
        )
        found = shutil.which("chromium") or shutil.which("google-chrome")
        p = (
            max(shells, key=lambda s: int(s.parents[1].name.split("-")[-1]))
            if shells
            else Path(found or "/missing")
        )
    if not p.is_file() or not os.access(p, os.X_OK):
        raise ValueError("supply a local executable with --browser")
    return p.resolve()


def player(rev):
    if rev == "worktree":
        return (ROOT / PAGE).read_bytes(), subprocess.check_output(
            ["git", "rev-parse", "HEAD"], cwd=ROOT, text=True
        ).strip()
    sha = subprocess.check_output(
        ["git", "rev-parse", "--verify", "--end-of-options", rev + "^{commit}"],
        cwd=ROOT,
        text=True,
    ).strip()
    return subprocess.check_output(["git", "show", sha + ":" + PAGE], cwd=ROOT), sha


def jobs(matrix, variants):
    rng = random.Random(SEED)
    queue = []
    for n in range(30 if matrix else 3):
        layouts = [(1, False), (4, False), (4, True)]
        if matrix:
            rng.shuffle(layouts)
        for size, rev in layouts:
            for warm in [False, True] if matrix else [False]:
                pair = list(variants)
                if n % 2:
                    pair.reverse()
                queue.extend(
                    dict(
                        count=size,
                        warm=warm,
                        reverse=rev,
                        variant=v,
                        fault=False,
                        steady_ms=1200,
                    )
                    for v in pair
                )
    for v in variants:
        queue.append(
            dict(
                count=4, warm=False, reverse=True, variant=v, fault=True, steady_ms=1800
            )
        )
    return queue


def wall_jobs(shard):
    def job(count, treatment="control", ms=6500, reverse=False, fault=False):
        return dict(
            count=count,
            treatment=treatment,
            phase="wall",
            variant="A",
            warm=False,
            reverse=reverse,
            fault=fault,
            steady_ms=ms,
        )

    short = [job(1), job(2)]
    for reverse in (False, True):
        for treatment in ("control", "stagger", "shared", "no_still"):
            short.append(job(4, treatment, reverse=reverse))
    short.extend(
        [job(2, "resize"), job(4, "mixed"), job(6), job(9), job(4, "stagger", ms=1800, fault=True)]
    )
    sustained = [job(n, ms=900000) for n in (1, 2, 4)] + [job(4, ms=1800000)]
    return (
        short
        if shard == "short"
        else sustained
        if shard == "steady"
        else short + sustained
    )


def isolated_run(args, binary, pages):
    """Use an offline, unprivileged container on Linux hosts that cannot sandbox Chromium."""
    with tempfile.TemporaryDirectory(prefix="herald-bench-input-") as tmp:
        staging = Path(tmp)
        for variant, (page, sha) in pages.items():
            (staging / (variant + ".html")).write_bytes(page)
            (staging / (variant + ".rev")).write_text(sha)
        for name in ("loopback.html", "bench.py", "fixtures.py"):
            shutil.copy(Path(__file__).with_name(name), staging / name)
        output = staging / "result"
        output.mkdir()
        command = [
            "sudo",
            "-n",
            "docker",
            "run",
            "--rm",
            "--pull=never",
            "--network",
            "none",
            "--read-only",
            "--cap-drop",
            "ALL",
            "--security-opt",
            "no-new-privileges",
            "--cap-add=NET_ADMIN",
            "--cap-add=SETUID",
            "--cap-add=SETGID",
            "--cap-add=SETPCAP",
            "--tmpfs",
            "/tmp:rw,nosuid,nodev",
            "--shm-size",
            "256m",
            "-e",
            "HOME=/tmp",
            "-v",
            "/usr:/usr:ro",
            "-v",
            "/lib:/lib:ro",
            "-v",
            "/lib64:/lib64:ro",
            "-v",
            f"{binary.parent}:/opt/browser:ro",
            "-v",
            f"{staging}:/input:ro",
            "-v",
            f"{output}:/results:rw",
            "python:3.12-slim",
            "sh",
            "-ec",
            "ip link add fixture type dummy; ip addr add 192.0.2.1/32 dev fixture; "
            "ip link set fixture up; ip route add default dev fixture src 192.0.2.1; "
            'uid=$1; gid=$2; shift 2; exec setpriv --reuid="$uid" --regid="$gid" '
            '--clear-groups --inh-caps=-all --ambient-caps=-all --bounding-set=-all --no-new-privs "$@"',
            "fixture-init",
            str(os.getuid()),
            str(os.getgid()),
            "/usr/bin/python3",
            "/input/bench.py",
            "--browser",
            "/opt/browser/" + binary.name,
            "--smoke" if args.smoke else "--matrix",
            "--output",
            "/results/bench.json",
        ]
        if args.wall_shard != "full":
            command.extend(["--wall-shard", args.wall_shard])
        if args.light_host:
            command[command.index("--rm") : command.index("--rm")] = [
                "--cpus=0.75",
                "--memory=768m",
                "--pids-limit=256",
            ]
            command.append("--light-host")
        # A dummy NIC supplies ICE with a default-route address. It has no link
        # to the host, LAN or internet. Drop setup privileges before Python/Chromium.
        if args.perf:
            command.append("--perf")
        if args.fixture_audio:
            command.append("--fixture-audio")
        subprocess.run(command, check=True)
        if args.output:
            with os.fdopen(
                os.open(args.output, os.O_CREAT | os.O_TRUNC | os.O_WRONLY, 0o600), "wb"
            ) as f:
                f.write((output / "bench.json").read_bytes())


def browser_resources(group):
    """Bounded host measurements for the isolated fixture; cell decoders are not independently attributed."""
    result = dict(
        monotonic_ms=round(time.monotonic() * 1000),
        cpu_us=None,
        memory_bytes=None,
        pss_kib=None,
    )
    try:
        cgroup = Path("/sys/fs/cgroup")
        counters = dict(line.split() for line in (cgroup / "cpu.stat").read_text().splitlines())
        result["cpu_us"] = int(counters["usage_usec"])
        for key in ("nr_throttled", "throttled_usec"):
            result[key] = int(counters[key]) if key in counters else None
        result["memory_bytes"] = int((cgroup / "memory.current").read_text())
    except (OSError, KeyError, ValueError):
        pass
    pss = []
    try:
        for proc in Path("/proc").iterdir():
            if not proc.name.isdecimal():
                continue
            try:
                if os.getpgid(int(proc.name)) != group:
                    continue
                match = re.search(
                    r"^Pss:\s+(\d+)", (proc / "smaps_rollup").read_text(), re.M
                )
            except (ProcessLookupError, FileNotFoundError):
                continue
            if match is None:
                return result
            pss.append(int(match[1]))
        result["pss_kib"] = sum(pss) if pss else None
    except (OSError, ValueError):
        pass
    return result


def summarize_soak(trial):
    """Use complete intervals, expressed as percentages of one logical CPU and KiB."""
    samples = trial.get("resources", [])
    first_ms = samples[0]["monotonic_ms"] if samples else 0
    windows = collections.defaultdict(list)
    for sample in samples:
        if sample["pss_kib"] is not None:
            window = (sample["monotonic_ms"] - first_ms) // 300000
            windows[window].append(sample["pss_kib"])
    duration = trial["job"]["steady_ms"]
    # Exclude partial windows, including the tail after the last five-minute boundary.
    means = [
        round(sum(windows[i]) / len(windows[i])) if len(windows[i]) >= 18 else None
        for i in range(duration // 300000)
    ]
    cpu = []
    for before, after in zip(samples, samples[1:]):
        elapsed_ms = after["monotonic_ms"] - before["monotonic_ms"]
        if (
            elapsed_ms > 0
            and before["cpu_us"] is not None
            and after["cpu_us"] is not None
        ):
            cpu.append((after["cpu_us"] - before["cpu_us"]) / (10 * elapsed_ms))
    count = trial["job"]["count"]
    result = trial["result"]
    ready = result["status"] == "ready" and {s["slot"] for s in result["slots"]} == set(range(count))
    full_duration = ready and all((s.get("steady_duration_ms") or 0) >= duration for s in result["slots"])
    resource_coverage = bool(means) and all(value is not None for value in means) and all(
        sample.get("cpu_us") is not None and sample.get("memory_bytes") is not None for sample in samples
    ) and all(0 < after["monotonic_ms"] - before["monotonic_ms"] <= 45000
              for before, after in zip(samples, samples[1:]))
    trend = None
    if resource_coverage and len(means) >= 4 and means[0] > 0:
        trend = max(means[-3:]) <= means[0] * 1.10

    def throttle_delta(group):
        out = {}
        for key in ("nr_throttled", "throttled_usec"):
            values = [s.get(key) for s in group]
            out[key] = (values[-1] - values[0] if len(values) > 1 and None not in values
                        and values[-1] >= values[0] else None)
        return out

    slots = []
    for s in result["slots"]:
        emitted, shown = s.get("steady_emitted"), s.get("steady_presented")
        ratio = shown / emitted if emitted and shown is not None else None
        gap, stalls = s.get("gap_p95_ms"), s.get("steady_stalls")
        elapsed = s.get("steady_duration_ms")
        rates = {k: (s["steady_"+k] * 1000 / elapsed if elapsed and s.get("steady_"+k) is not None else None)
                 for k in ("emitted", "encoded", "sent", "received", "decoded", "presented")}
        sent = s.get("steady_sent")
        slots.append(
            dict(
                slot=s["slot"], fps=rates, nominal_fps=15,
                presented_per_sent=shown/sent if sent and shown is not None else None,
                emitted=emitted,
                presented=shown,
                decoded=s.get("steady_decoded"),
                received=s.get("steady_received"),
                ratio=ratio,
                gap_p95_ms=gap,
                stalls=stalls,
                pacing_target=(full_duration and rates["presented"] >= 15 * .95 and ratio >= .95
                               and gap <= 2000 / 15 and stalls == 0)
                if None not in (rates["presented"], ratio, gap, stalls)
                else None,
            )
        )
    return dict(
        count=trial["job"]["count"],
        duration_ms=duration,
        ready=ready, full_duration=full_duration, resource_coverage=resource_coverage,
        pss_final_three_within_10pct=trend,
        throttling=throttle_delta(samples),
        throttling_5min=[throttle_delta([s for s in samples if (s["monotonic_ms"]-first_ms)//300000 == i])
                         for i in range(duration//300000)],
        resource_samples=len(samples),
        cpu_p95_pct=percentile(cpu, 0.95),
        memory_high_bytes=max(
            (s["memory_bytes"] for s in samples if s["memory_bytes"] is not None),
            default=None,
        ),
        pss_high_kib=max(
            (s["pss_kib"] for s in samples if s["pss_kib"] is not None), default=None
        ),
        pss_5min_means_kib=means,
        lifecycle=trial["result"]["lifecycle"],
        slots=slots,
        hardware_decode=None,
        panel_scanout=None,
        ui_missed_deadlines=None,
        thermal=None,
    )


def endurance_coverage(soaks):
    required = {(1, 900000), (2, 900000), (4, 900000), (4, 1800000)}
    complete = {(s["count"], s["duration_ms"]) for s in soaks
                if s["full_duration"] and s["resource_coverage"]}
    missing = sorted(required - complete)
    return {"complete": not missing, "missing_or_incomplete": missing}


def measure(args):
    binary = executable(args.browser)
    isolated = (
        Path(__file__).resolve() == Path("/input/bench.py")
        and Path("/.dockerenv").exists()
    )
    if isolated:
        pages = {
            k: (
                (Path("/input") / (k + ".html")).read_bytes(),
                (Path("/input") / (k + ".rev")).read_text(),
            )
            for k in ("A", "B")
            if (Path("/input") / (k + ".html")).exists()
        }
    else:
        pages = {"A": player(args.revision)}
        if args.candidate_revision or (args.matrix and args.wall_shard in {"full", "startup"}):
            pages["B"] = player(args.candidate_revision or "worktree")
        if args.light_host:
            return isolated_run(args, binary, pages)
        probe = subprocess.run(
            [binary, "--headless", "--dump-dom", "about:blank"],
            capture_output=True,
            timeout=20,
        )
        if probe.returncode and b"No usable sandbox" in probe.stderr:
            return isolated_run(args, binary, pages)
        probe.check_returncode()
    with binary.open("rb") as handle:
        binary_digest = hashlib.file_digest(handle, "sha256").hexdigest()
    browser_version = subprocess.check_output([binary, "--version"], text=True).strip()
    report = dict(
        schema="bench_v1",
        seed=SEED,
        browser=browser_version,
        browser_sha256=binary_digest,
        players={
            k: dict(commit=v[1], page_sha256=hashlib.sha256(v[0]).hexdigest())
            for k, v in pages.items()
        },
        trials=[],
    )
    queue = jobs(args.matrix, pages) if args.wall_shard in {"full", "startup"} else []
    if (args.matrix or args.wall) and args.wall_shard != "startup":
        queue.extend(wall_jobs(args.wall_shard))
    pending = collections.deque(queue)
    report["resource_scope"] = "0.75 CPU, 768 MiB" if args.light_host else "host"
    report["wall_shard"] = args.wall_shard
    report["harness_sha256"] = {
        name: hashlib.sha256(Path(__file__).with_name(name).read_bytes()).hexdigest()
        for name in ("loopback.html", "bench.py", "fixtures.py")
    }
    if args.wall_shard == "short" or (args.matrix and args.wall_shard == "full"):
        with tempfile.TemporaryDirectory(prefix="herald-wall-") as tmp:
            directory = Path(tmp)
            manifest = generate_fixtures(directory)
            report["encoded_geometry"] = encoded_geometry(directory, manifest)
            report["live_geometry"], report["url_geometry"] = browser_geometry(
                binary, pages["A"][0], isolated, directory / "anamorphic.mp4")
            report["encoded_manifest"] = manifest
    for job in pending:
        job["with_audio"] = args.fixture_audio
        job["perf"] = args.perf
    state = {"job": None, "deadline": time.monotonic() + 30, "error": None}
    html = Path(__file__).with_name("loopback.html").read_bytes()
    report["receiver_diagnostics"] = args.perf
    report["source_audio"] = args.fixture_audio
    report["physical_counters"] = dict(hardware_decoders=None, android_ui_missed_deadlines=None,
                                       android_thermal=None, panel_scanout=None)


    class Handler(BaseHTTPRequestHandler):
        def reply(self, code, body=b"", mime="application/json"):
            self.send_response(code)
            self.send_header("Content-Type", mime)
            self.send_header("Cache-Control", "no-store")
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)

        def do_GET(self):
            if self.headers.get("Host") != authority:
                return self.reply(403)
            if self.path == "/":
                return self.reply(200, html, "text/html; charset=utf-8")
            if self.path.startswith("/player/"):
                parts = self.path[8:].split("/")
                if parts[0] not in pages or parts[1:] not in ([], ["no-still"]):
                    return self.reply(404)
                body = pages[parts[0]][0]
                if parts[1:]:
                    marker = b"if (++ticks % 5"
                    if body.count(marker) != 1:
                        raise ValueError("still-capture anchor changed")
                    body = body.replace(marker, b"if (true || ++ticks % 5")
                return self.reply(200, body, "text/html; charset=utf-8")
            if self.path == "/job" and state["job"] is None:
                state["job"] = pending.popleft() if pending else None
                j = state["job"]
                state["resources"] = []
                state["resource_due"] = 0
                if j:
                    state["deadline"] = (
                        time.monotonic()
                        + (95 if j["fault"] else 50)
                        + (50 if j["warm"] else 0)
                        + j["steady_ms"] / 1000
                    )
                self.reply(200, json.dumps(j).encode())
                if j is None:
                    state["finished"] = True
                return
            self.reply(404)

        def do_POST(self):
            if (
                self.path != "/result"
                or self.headers.get("Host") != authority
                or self.headers.get("Origin") != "http://" + authority
                or state["job"] is None
            ):
                return self.reply(403)
            try:
                length = int(self.headers.get("Content-Length", "0"))
                if not 1 <= length <= 32768:
                    raise ValueError("invalid report length")
                result = json.loads(self.rfile.read(length))
                check_result(result, state["job"])
            except (ValueError, TypeError, KeyError) as err:
                state["error"] = str(err)
                self.reply(400)
                return
            trial = dict(job=state["job"], result=result)
            if state.get("resources"):
                trial["resources"] = state["resources"]
            report["trials"].append(trial)
            print(
                "trial",
                len(report["trials"]),
                state["job"]["count"],
                result["status"],
                result["all_ready_ms"],
                file=sys.stderr,
                flush=True,
            )
            if args.smoke and result["status"] != "ready":
                print(json.dumps(result), file=sys.stderr)
                state["error"] = "smoke trial missed its deadline"
            state["job"] = None
            state["deadline"] = time.monotonic() + 30
            self.reply(200, b"{}")

        def log_message(self, *_):
            pass

    with (
        ThreadingHTTPServer(("127.0.0.1", 0), Handler) as server,
        tempfile.TemporaryDirectory(prefix="herald-camera-") as profile,
    ):
        authority = "127.0.0.1:" + str(server.server_port)
        server.timeout = 0.5
        command = [
            str(binary),
            "--headless",
            "--disable-background-networking",
            "--allow-loopback-in-peer-connection",
            "--disable-features=WebRtcHideLocalIpsWithMdns",
            "--disable-background-timer-throttling",
            "--disable-renderer-backgrounding",
            "--autoplay-policy=no-user-gesture-required",
            "--window-size=1440,900",
            "--disable-dev-shm-usage",
            "--user-data-dir=" + profile,
            "http://" + authority + "/",
        ]
        if isolated:
            command.insert(1, "--no-sandbox")
        process = subprocess.Popen(
            command,
            stdin=subprocess.DEVNULL,
            stdout=subprocess.DEVNULL,
            stderr=subprocess.DEVNULL,
            start_new_session=True,
        )
        try:
            while not state.get("finished"):
                if process.poll() is not None:
                    raise RuntimeError("local browser exited")
                if time.monotonic() > state["deadline"]:
                    raise TimeoutError("browser exceeded trial watchdog")
                server.handle_request()
                job = state["job"]
                if (
                    isolated
                    and args.light_host
                    and job
                    and job["steady_ms"] >= 60000
                    and time.monotonic() >= state["resource_due"]
                ):
                    state["resources"].append(browser_resources(process.pid))
                    state["resource_due"]=time.monotonic()+15
                if state["error"]:
                    raise ValueError(state["error"])
        finally:
            try:
                os.killpg(process.pid, signal.SIGTERM)
            except ProcessLookupError:
                pass
            try:
                process.wait(5)
            except subprocess.TimeoutExpired:
                os.killpg(process.pid, signal.SIGKILL)
                process.wait()
    report["summaries"] = partition(report["trials"])
    report["soaks"] = [summarize_soak(t) for t in report["trials"] if t["job"]["steady_ms"] >= 900000]
    if args.matrix and args.wall_shard in {"steady", "full"}:
        report["endurance_coverage"] = endurance_coverage(report["soaks"])
    if args.output:
        fd = os.open(args.output, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
        with os.fdopen(fd, "w") as f:
            json.dump(report, f)
    print(json.dumps({k: v for k, v in report.items() if k != "trials"}))
    if any(
        r["result"]["status"] != "ready"
        for r in report["trials"]
        if args.smoke or r["job"]["count"] <= 4
    ):
        raise SystemExit(
            "synthetic smoke missed a healthy first frame or failed recovery"
        )
    if report.get("endurance_coverage", {}).get("complete") is False:
        raise SystemExit("incomplete endurance run or missing resource observations")
    if report.get("url_geometry", {}).get("status") == "unsupported":
        raise SystemExit("generated URL geometry unavailable on this browser")


def startup():
    """Replay both private lab variants against their exact, reviewed control in a disposable export."""
    self_test()
    plan = ROOT / ".ai/plans/PLAN-20261202-camera-playback-performance/evidence"
    patch = plan / "T03-lab.patch"
    if not patch.is_file():
        raise SystemExit("The startup comparison requires the private lab candidate patch.")
    match = re.fullmatch(r"# control ([0-9a-f]{40})", patch.read_text().splitlines()[0])
    if match is None:
        raise ValueError("lab patch must identify its exact control revision")
    base = match.group(1)
    java_dir = Path("app/src/co/tbrkr/herald")
    paths = [Path(PAGE)] + [java_dir / (name + ".java") for name in (
        "MediaState", "StallWatch", "WebRtcPlayer", "VideoCard", "WallCell")]
    with tempfile.TemporaryDirectory(prefix="herald-startup-") as name:
        temp = Path(name)
        for path in paths:
            (temp / path).parent.mkdir(parents=True, exist_ok=True)
            (temp / path).write_bytes(subprocess.check_output(["git", "show", base + ":" + str(path)], cwd=ROOT))
        before = track_cases((temp / PAGE).read_text(), False)
        retry_cases(temp / java_dir / "StallWatch.java", False)
        subprocess.run(["git", "apply", "--check", str(patch)], cwd=temp, check=True)
        subprocess.run(["git", "apply", str(patch)], cwd=temp, check=True)
        after = track_cases((temp / PAGE).read_text(), True)
        retry_cases(temp / java_dir / "StallWatch.java", True)
        assert before["trials"] == after["trials"] == 32
        assert after["attachments"] < before["attachments"]
        assert before["audio_only_estimates"] > 0 and after["audio_only_estimates"] == 0
        print(json.dumps({"control": before, "candidate": after}))


def track_cases(html, stable):
    fixture = r"""
const vm=require("node:vm"),assert=require("node:assert/strict");
const source=require("node:fs").readFileSync(0,"utf8"),stable=process.argv[1]==="B";
const result={trials:0,attachments:0,first_video:0,first_estimate:0,audio_only_estimates:0};
async function run(audioFirst,grouped,muted,rvfc,cancel) {
  const frames=new Map(), events=new Map(), timers=new Set(), callbacks=[];
  let installed=null,attached=0,first=0,next=0,peer;
  function event(s){for(const f of [...(events.get(s)||[])]) f();}
  const v={videoWidth:0,videoHeight:0,paused:false, muted, play:async()=>{},
    addEventListener(s,fn){if(!events.has(s))events.set(s,new Set());events.get(s).add(fn);},
    removeEventListener(s,f){events.get(s)?.delete(f);},
    get srcObject(){return installed;},set srcObject(x){installed=x;if(x)attached++;}};
  if(rvfc){v.requestVideoFrameCallback=f=>{frames.set(++next,f);return next;};
    v.cancelVideoFrameCallback=id=>frames.delete(id);}
  class MediaStream {constructor(tracks=[]){this.tracks=[...tracks];}getTracks(){return [...this.tracks];}
    getVideoTracks(){return this.tracks.filter(t=>t.kind==="video");}addTrack(t){this.tracks.push(t);}
    removeTrack(t){this.tracks=this.tracks.filter(x=>x!==t);}}
  const h={offer(){},log(){},size(){},firstFrame(){first++;},failed(){},peerFailed(){}};
  const ctx={herald:h,document:{getElementById:()=>v},MediaStream,performance:{now:()=>0},clearTimeout,setTimeout,
    setInterval(f){timers.add(f);return f;}, clearInterval(f){timers.delete(f);},
    RTCPeerConnection:function(){peer=this;this.addTransceiver=()=>{};
      this.createOffer=async()=>({sdp:"fixture"});this.setLocalDescription=async x=>{this.localDescription=x;};
      this.iceGatheringState="complete";this.close=()=>{};}};
  vm.createContext(ctx);vm.runInContext(source,ctx);await ctx.start("webrtc","",[],null,muted,false);
  const video={kind:"video",id:"1"},audio={kind:"audio",id:"2"},replacement={kind:"video",id:"3"};
  const tx={video:{},audio:{}}, group=new MediaStream([video,audio]);
  function send(t){peer.ontrack({track:t,transceiver:tx[t.kind],streams:grouped?[group]:[]});}
  if(audioFirst){send(audio);event("playing");assert.equal(first,0);send(video);}
  else {send(video);send(audio);}
  const old=[...frames.values()];
  send(video);send(replacement);
  if(cancel)ctx.stop();
  // A playing event can come from audio while video dimensions are still zero.
  if(!rvfc && !cancel && !audioFirst){
    event("playing");
    result.audio_only_estimates+=first;
    if(stable)assert.equal(first,0);
  }
  v.videoWidth=640;v.videoHeight=360;
  for(const f of old)f(0,{presentedFrames:1});
  if(stable)assert.equal(first,0,"stale callback cannot qualify the replacement");
  for(const f of [...frames.values()])f(1,{presentedFrames:2});
  event("playing");
  assert.equal(first,cancel?0:1);
  if(!cancel){assert.equal(v.srcObject.getAudioTracks?.().length??v.srcObject.getTracks().filter(x=>x.kind==="audio").length,1);
    if(stable)assert.equal(v.srcObject.getVideoTracks().length,1);
    ctx.stop();}
  if(stable)assert.equal(attached,1);
  assert.equal(v.srcObject,null);
  result.trials++;result.attachments+=attached;if(!cancel)result[rvfc?"first_video":"first_estimate"]++;
}
(async()=>{for(const a of [true,false])for(const g of [true,false])for(const m of [true,false])
  for(const v of [true,false])for(const c of [true,false])await run(a,g,m,v,c);
  console.log(JSON.stringify(result));})().catch(e=>{console.error(e);process.exitCode=1;});
"""
    script = html.split("<script>", 1)[1].split("</script>", 1)[0]
    return json.loads(subprocess.check_output(["node", "-e", fixture, "B" if stable else "A"], input=script, text=True))


def retry_cases(source, fast):
    """Compile the actual private lab retry policy with a deterministic lifecycle driver."""
    driver = r"""
package co.tbrkr.herald;
class RecoveryFixture {
    public static void main(String[] args) {
        int retries = 0;
        long[] expected = {FIRST,15000,30000,60000,60000};
        for (int cycle=0; cycle<30; cycle++) {
            POLICY
            int siblings=0;
            for (int fail=0;fail<expected.length;fail++) {
                long ms=DELAY;
                if(ms!=expected[fail]) throw new AssertionError("retry budget");
                siblings+=ms/1000; retries++;
            }
            if(siblings<160) throw new AssertionError("sibling clock");
            if(AGAIN!=5000) throw new AssertionError("accelerated twice per visible occurrence");
            if(StallWatch.retryMs(0)!=5000) throw new AssertionError("silent response deadline changed");
        }
        System.out.println("30 occurrences, 30 initial offers + "+retries+" timed retries, first delay FIRST ms, subsequent 15/30/60/60 s");
    }
}
"""
    driver = (driver.replace("FIRST", "1000" if fast else "5000")
              .replace("POLICY", "StallWatch.Retry r=new StallWatch.Retry();" if fast else "")
              .replace("DELAY", "r.delay(fail,true)" if fast else "StallWatch.retryMs(fail)")
              .replace("AGAIN", "r.delay(0,true)" if fast else "StallWatch.retryMs(0)"))
    if fast:
        driver = driver.replace("        int retries = 0;", """
        StallWatch.Retry persistent=new StallWatch.Retry();
        java.util.TreeMap<Long,Integer> edges=new java.util.TreeMap<>();
        long normal=0, candidate=0;
        for(int index=0;index<60;index++) {
            normal+=2000+StallWatch.retryMs(index);
            candidate+=2000+persistent.delay(index,true);
            if(normal-candidate!=4000) throw new AssertionError("unbounded retry advance");
            edges.merge(candidate,1,Integer::sum);edges.merge(normal,-1,Integer::sum);
        }
        int extra=0;
        for(int delta:edges.values()) {
            extra+=delta;
            if(extra<0 || extra>1) throw new AssertionError("more than one extra offer in a window");
        }
        if(extra!=0) throw new AssertionError("long-run offer count");
        StallWatch.Retry policy=new StallWatch.Retry();
        if(policy.delay(0,false)!=5000 || policy.delay(1,true)!=15000)
            throw new AssertionError("an unclassified failure or a later slot was accelerated");
        class Output implements MediaState.Output {
            int releases, receipts;
            public void releasePlayer(){releases++;}
            public void show(boolean playing,String caption){}
            public void receipt(String status,boolean after){receipts++;}
        }
        Output out=new Output();
        MediaState state=new MediaState(new CardSpec(),(g,v)->{},out);
        state.peerFailed(state.generation+1);
        if(state.peerFailure || out.releases!=0) throw new AssertionError("stale failure");
        state.peerFailed(state.generation); state.peerFailed(state.generation);
        if(!state.peerFailure || out.releases!=1 || out.receipts!=1) throw new AssertionError("replayed failure");
        state=new MediaState(new CardSpec(),(g,v)->{},out);state.timeout(state.generation);
        if(state.peerFailure) throw new AssertionError("silent timeout");
        state=new MediaState(new CardSpec(),(g,v)->{},out);state.release();state.peerFailed(state.generation);
        if(state.peerFailure) throw new AssertionError("failure after close");
        int retries = 0;""")
    with tempfile.TemporaryDirectory(prefix="herald-retry-") as work:
        wd = Path(work)
        shutil.copy(source, wd / source.name)
        if fast:
            shutil.copy(source.with_name("MediaState.java"), wd / "MediaState.java")
            (wd / "FixtureTypes.java").write_text("""
package co.tbrkr.herald;
interface Backend { void ownVideoAudio(long generation, boolean value); }
class CardSpec {
    static class Style { java.util.Map<String,Object> fields=new java.util.HashMap<>(); }
    java.util.Map<String,Object> video=new java.util.HashMap<>();
    Style style=new Style();
}
""")
        (wd / "RecoveryFixture.java").write_text(driver)
        if shutil.which("javac"):
            subprocess.run(["javac", "-d", ".", *(f.name for f in wd.glob("*.java"))], cwd=wd, check=True)
            subprocess.run(["java", "-cp", ".", "co.tbrkr.herald.RecoveryFixture"], cwd=wd, check=True)
        else:
            subprocess.run(["sudo", "-n", "docker", "run", "--rm", "--pull=never", "--network", "none",
                            "-v", str(wd) + ":/fixture:ro", "herald-build:36-m3-1.11.1-bt1.18.3", "sh", "-ec",
                            "javac -d /tmp /fixture/*.java && java -cp /tmp co.tbrkr.herald.RecoveryFixture"], check=True)


def diagnostics():
    """Drive the bundled script with deterministic peer, frame and timer callbacks."""
    script = (ROOT / PAGE).read_text().split("<script>", 1)[1].split("</script>", 1)[0]
    fixture = r"""
const assert = require("node:assert/strict"), vm = require("node:vm");
const source = require("node:fs").readFileSync(0,"utf8");
const allowed = new Set("dt origin hw efficient width height fps codec jitter_us packets bytes received decoded dropped keys lost freezes buffer_us decode_us shown missed reset g33 g67 g133 g250 g500 g1000 g4000 glong".split(" "));
function setup(on, quality=false) {
  let now=0, rows=new Map(), deferred, reads=0, frame, first=0, added=0, answer=0;
  const ticks=new Set(), stages=[], intervals=[], events={};
  const video={muted:true, addEventListener(){}, play(){return Promise.resolve();}};
  if (quality) video.getVideoPlaybackQuality=()=>({totalVideoFrames:10,droppedVideoFrames:3});
  else { video.requestVideoFrameCallback=(f)=>{frame=f;return 1;};video.cancelVideoFrameCallback=()=>{frame=null;}; }
  const peer={getTransceivers:()=>[{mid:"0",receiver:{track:{kind:"video",id:"PRIVATE_TRACK"}}}],
    getStats(){reads++;return deferred?.promise ?? Promise.resolve(rows);},
    close(){}, addTransceiver(){}, createOffer:async()=>({sdp:"PRIVATE_SDP"}),
    setLocalDescription:async function(x){this.localDescription=x;}, iceGatheringState:"complete",
    setRemoteDescription:async()=>{answer++;}, addIceCandidate:async()=>{added++;}};
  const env={performance:{now:()=>now},document:{getElementById:()=>video,addEventListener(n,fn){events[n]=fn;},
    removeEventListener(n){delete events[n];}}, RTCPeerConnection:function(){return peer;},
    setInterval(fn){ticks.add(fn);return fn;},clearInterval(fn){ticks.delete(fn);},setTimeout,clearTimeout,
    herald:{offer(){}, log(){}, failed(){}, firstFrame(){first++;},perfStage(name){stages.push(name);},
      perfSample(line){assert(line.length<=1024 && !line.includes("PRIVATE"));let m=JSON.parse(line);
      assert(Object.keys(m).every(k=>allowed.has(k)));intervals.push(m);}}};
  vm.createContext(env);vm.runInContext(source,env);
  const media=(id,ssrc,p,r,d)=>({id,ssrc,type:"inbound-rtp",mid:"0",trackIdentifier:"PRIVATE_TRACK",
      kind:"video",codecId:"PRIVATE_CODEC",packetsReceived:p,framesReceived:r,framesDecoded:d});
  return {env, intervals,stages,peer,ticks,events,
    open:()=>env.start("webrtc","https://PRIVATE_URL/?signed=PRIVATE",[],null,true,on),
    stats(items){rows=new Map(items.map(r=>[r.id,r]));rows.set("PRIVATE_CODEC",{mimeType:"video/VP8"});},
    advance:async()=>{now+=1000;await Promise.all([...ticks].map(fn=>fn()));},
    media,frame:(t,n)=>frame(t,{presentedFrames:n}), pending(){let finish;
      const promise=new Promise(f=>{finish=f;});deferred={promise};return ()=>finish(rows);},
    reads:()=>reads, applied:()=>answer, candidates:()=>added};
}
(async()=>{
  const off=setup(false);await off.open();await off.advance();assert.equal(off.reads(),0);assert.equal(off.stages.length,0);
  for(let stage=0;stage<4;stage++){
    const x=setup(true);await x.open(); x.env.candidate({candidate:"PRIVATE_CANDIDATE"});
    x.env.answer("PRIVATE_SDP");x.env.answer("PRIVATE_SDP");await x.env.chain;
    assert.equal(x.applied(),1);assert.equal(x.candidates(),1);
    if(stage>0)x.stats([x.media("PRIVATE_REPORT",1,2,stage>1?1:0,stage>1?1:0)]);
    await x.advance(); if(stage>2){x.frame(1100,11);x.frame(1260,14);}
    await x.advance();
    assert.equal(x.stages.includes("packet"),stage>0);
    assert.equal(x.stages.includes("decoded"),stage>1);
    assert.equal(x.stages.includes("presented"),stage>2);
    assert.equal(x.stages.filter(n=>n==="answer").length,1);
    if(stage===3){const z=x.intervals.at(-1);assert.equal(z.g250,1);assert.equal(z.missed,2);}
    x.env.stop();assert.equal(x.ticks.size,0);
  }
  const x=setup(true,true); await x.open();
  const a=x.media("a",20,10,6,3), b=x.media("b",21,7,3,1), foreign={...a,id:"other",mid:"1",packetsReceived:999};
  x.stats([a,b,foreign]);await x.advance();assert.equal(x.intervals.at(-1).decoded,null);
  x.stats([{...a,packetsReceived:12,framesDecoded:5},{...b,packetsReceived:8,framesDecoded:2},foreign]);
  await x.advance();let z=x.intervals.at(-1);assert.equal(z.packets,3);assert.equal(z.decoded,3);assert.equal(z.origin,2);
  assert.equal(z.missed,null);assert.equal(z.buffer_us,null);assert.equal(z.codec,2);
  x.stats([{...a,packetsReceived:1},b]);await x.advance();assert.equal(x.intervals.at(-1).packets,null);
  x.stats([{...a,ssrc:99},b]);await x.advance();assert.equal(x.intervals.at(-1).reset,1);
  x.events.visibilitychange();await x.advance();assert.equal(x.intervals.at(-1).decoded,null);
  const finish=x.pending(), n=x.reads(), count=x.intervals.length, sample=x.advance();
  await x.advance();assert.equal(x.reads(),n+1);x.env.stop();finish();await sample;
  assert.equal(x.intervals.length,count);assert.equal(x.ticks.size,0);
  console.log("PASS disabled, silent answer, packet-only, decode-only, presentation gaps, quality fallback, SSRC/reset, duplicate answer and in-flight close");
})().catch(e=>{console.error(e);process.exitCode=1;});
"""
    subprocess.run(["node", "-e", fixture], input=script, text=True, check=True)


def main():
    cli = argparse.ArgumentParser(description=__doc__)
    mode = cli.add_mutually_exclusive_group(required=True)
    for label in ("self-test", "diagnostics", "startup", "smoke", "matrix", "wall"):
        mode.add_argument("--" + label, action="store_true")
    mode.add_argument("--compare", nargs=2, type=Path)
    mode.add_argument("--generate", type=Path, metavar="DIRECTORY")
    cli.add_argument("--fixture-audio", action="store_true", help="send a second, silent audio track")
    cli.add_argument("--perf", action="store_true", help="enable the bundled player diagnostic bridge during measurement")
    cli.add_argument(
        "--light-host",
        action="store_true",
        help="run offline Chromium within 0.75 CPU and 768 MiB",
    )
    cli.add_argument(
        "--wall-shard",
        choices=["short", "steady", "startup", "full"],
        default="full",
        help="run only these wall cases; full matrix includes the startup qualification",
    )
    cli.add_argument("--browser")
    cli.add_argument("--revision", default="HEAD")
    cli.add_argument("--candidate-revision")
    cli.add_argument("--output", type=Path)
    args = cli.parse_args()
    if args.matrix and args.wall_shard in {"steady", "full"}:
        args.light_host = True
    if args.generate:
        print(json.dumps(generate_fixtures(args.generate)))
    elif args.wall:
        args.wall_shard = "short"
        args.light_host = True
        measure(args)
    elif args.self_test:
        self_test()
    elif args.startup:
        startup()
    elif args.diagnostics:
        diagnostics()
    elif args.compare:
        print(json.dumps(compare(*(json.loads(p.read_text()) for p in args.compare))))
    else:
        measure(args)


if __name__ == "__main__":
    main()
