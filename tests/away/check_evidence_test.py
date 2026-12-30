#!/usr/bin/env python3
"""Tests for tests/away/check_evidence.py, tests/away/check_keys_same.py, and bench contracts.

Run: python3 tests/away/check_evidence_test.py
"""
from __future__ import annotations

import copy
import hashlib
import json
import pathlib
import subprocess
import sys
import tempfile
import unittest

HERE = pathlib.Path(__file__).resolve().parent
ROOT = HERE.parents[1]
BENCH = HERE / "bench"
REFUSED_DIR = BENCH / "refused"
PUBLIC_EXCLUDE = ROOT / ".public-exclude"

sys.path.insert(0, str(HERE))
import check_evidence as ce
import check_keys_same as ck

PKG_SHA = "1a2b3c4d5e6f708192a3b4c5d6e7f8091a2b3c4d5e6f708192a3b4c5d6e7f809"
INST_SHA = "9f8e7d6c5b4a39281706f5e4d3c2b1a09f8e7d6c5b4a39281706f5e4d3c2b1a0"
REV = "b6cdbf85ae03e54306655a9069f99d18d48f670f"


def _run_cli(*args: str) -> subprocess.CompletedProcess[str]:
    return subprocess.run(
        [sys.executable, str(HERE / "check_evidence.py"), *args],
        capture_output=True,
        text=True,
        check=False,
    )


def _minimal_manifest() -> dict:
    """Self-contained manifest so public-export runs still exercise every checker rule."""
    return {
        "schema_version": 1,
        "manifest_id": "synthetic-tv",
        "package": "tizen90",
        "mode": "debug",
        "complete_bench_images": ["tv-10"],
        "blocked_diagnostic_images": ["tv-9"],
        "excluded_images": ["tv-6"],
        "package_relation_kind": "signed_from_built",
        "sign_source": "Display.StateChanged",
        "required_identity_fields": ["package", "model", "platform_version", "firmware"],
        "required_installation": None,
        "required_vectors": {"examples_passed": 12, "refusals_passed": 21, "self_check_ok": True},
        "scenes": [
            {
                "id": "A04",
                "name": "a_card",
                "steps": [
                    {"id": "a04.saved_before_ack", "type": "saved", "required_fields": ["message_label", "prev_save_generation", "save_generation", "stub_ack_count"]},
                    {"id": "a04.acked_at_stub", "type": "acknowledged", "required_fields": ["message_label", "ack_received"]},
                    {"id": "a04.first_draw", "type": "first_draw", "required_fields": ["message_label", "first_draw", "reveals"]},
                    {"id": "a04.shown_at_stub", "type": "received", "required_fields": ["message_label", "state"]},
                ],
                "relations": [
                    {"kind": "save_before_ack", "save_step": "a04.saved_before_ack", "ack_step": "a04.acked_at_stub"},
                    {"kind": "requires_before", "prerequisite": "a04.first_draw", "target": "a04.shown_at_stub"},
                    {"kind": "per_message_cardinality", "step": "a04.first_draw", "max_reveals": 1},
                    {"kind": "field_equals", "step": "a04.shown_at_stub", "field": "state", "expected": "shown"},
                ],
            },
            {
                "id": "A09",
                "name": "restart",
                "steps": [
                    {"id": "a09.app_restarted", "type": "restarted", "required_fields": ["restarted"]},
                ],
                "relations": [],
            },
        ],
    }


def _minimal_valid_evidence() -> dict:
    return {
        "schema_version": 1,
        "manifest_id": "synthetic-tv",
        "status": "pass",
        "partial": False,
        "binding": {
            "source_revision": REV,
            "package": "tizen90",
            "mode": "debug",
            "package_sha256": PKG_SHA,
            "installed_package_sha256": INST_SHA,
            "package_relation": {
                "kind": "signed_from_built",
                "unsigned_payload_sha256": PKG_SHA,
                "signer_profile": "emu-qa",
                "checked": True,
            },
            "runtime": ".NET 8.0.11",
            "image": "tv-10",
        },
        "identity": {
            "package": "tizen90",
            "model": "TV10-Emulator",
            "platform_version": "10.0",
            "firmware": "10.0.6",
        },
        "seal_vectors": {
            "examples_passed": 12,
            "refusals_passed": 21,
            "self_check_ok": True,
            "startup_decision": {"case": 1, "allowed": False, "reason": "not_in_shipping_list"},
            "runtime_version": "8.0.11",
            "provider": "OpenSslAesGcm",
        },
        "scenes": [
            {
                "id": "A04",
                "observations": [
                    {"step": "a04.saved_before_ack", "type": "saved", "seq": 1, "ts_ms": 100, "data": {"message_label": "m1", "prev_save_generation": 1, "save_generation": 2, "stub_ack_count": 0}},
                    {"step": "a04.acked_at_stub", "type": "acknowledged", "seq": 2, "ts_ms": 110, "data": {"message_label": "m1", "ack_received": True}},
                    {"step": "a04.first_draw", "type": "first_draw", "seq": 3, "ts_ms": 120, "data": {"message_label": "m1", "first_draw": True, "reveals": 1}},
                    {"step": "a04.shown_at_stub", "type": "received", "seq": 4, "ts_ms": 130, "data": {"message_label": "m1", "state": "shown"}},
                ],
            },
            {
                "id": "A09",
                "observations": [
                    {"step": "a09.app_restarted", "type": "restarted", "seq": 1, "ts_ms": 200, "data": {"restarted": True}},
                ],
            },
        ],
    }


def _build_valid_for_manifest(manifest: dict) -> dict:
    """Build a valid complete evidence payload for any of the four real bench manifests."""
    base = json.loads((REFUSED_DIR / "missing_scene.json").read_text(encoding="utf-8"))
    # Restore A09 from doubled_step.json (where A09 is untouched).
    other = json.loads((REFUSED_DIR / "doubled_step.json").read_text(encoding="utf-8"))
    a09 = next(s for s in other["scenes"] if s["id"] == "A09")
    base["scenes"].append(a09)
    base["scenes"].sort(key=lambda s: s["id"])

    mid = manifest["manifest_id"]
    base["manifest_id"] = mid
    base["binding"]["package"] = manifest["package"]
    base["binding"]["mode"] = manifest["mode"]
    base["binding"]["image"] = manifest["complete_bench_images"][0]
    base["identity"]["package"] = manifest["package"]

    if manifest["package_relation_kind"] == "identical":
        base["binding"]["installed_package_sha256"] = base["binding"]["package_sha256"]
        base["binding"]["package_relation"] = {"kind": "identical", "checked": True}

    a01 = next(s for s in base["scenes"] if s["id"] == "A01")
    a01_id = next(o for o in a01["observations"] if o["step"] == "a01.identity")
    a01_id["data"]["package"] = manifest["package"]

    if manifest["required_installation"] == "elevated":
        base["binding"]["runtime"] = "Node 20.12.2"
        base["identity"].update({"model": "LG26-Emu", "platform_version": "11.2.0", "firmware": "43.22.79", "installation": "elevated", "uid": 0, "service_path": "/media/developer/apps/usr/palm/services/co.example.herald.service"})
        a01_id["data"].update(base["identity"])
        a04 = next(s for s in base["scenes"] if s["id"] == "A04")
        a04["observations"][0]["data"] = {"service_sign": "lit", "page_report": "ready", "source": "luna_tvpower_dual"}
        a05 = next(s for s in base["scenes"] if s["id"] == "A05")
        a05["observations"] = [
            {"step": "a05.saver_waits", "type": "panel_interval", "seq": 1, "ts_ms": 25000, "data": {"message_label": "a05-wait", "panel_state": "screen_saver", "service_sign": "unknown", "page_report": "visible", "state": "waiting", "reveals": 0}},
            {"step": "a05.screen_off_waits", "type": "panel_interval", "seq": 2, "ts_ms": 25500, "data": {"message_label": "a05-wait", "panel_state": "screen_off", "service_sign": "dark", "page_report": "visible", "state": "waiting", "reveals": 0}},
            {"step": "a05.active_first_draw", "type": "first_draw", "seq": 3, "ts_ms": 26000, "data": {"message_label": "a05-wait", "service_sign": "lit", "first_draw": True, "reveals": 1}},
            {"step": "a05.active_shown", "type": "received", "seq": 4, "ts_ms": 26100, "data": {"message_label": "a05-wait", "state": "shown"}},
            {"step": "a05.short_exp_while_not_lit", "type": "expired", "seq": 5, "ts_ms": 27000, "data": {"message_label": "a05-exp", "state": "expired", "reveals": 0}},
        ]
    elif manifest["required_installation"] == "developer":
        base["binding"]["runtime"] = "Node 16.19.1"
        base["identity"].update({"model": "LG24-Emu", "platform_version": "9.2.4", "firmware": "23.23.30", "installation": "developer", "uid": 5000, "service_path": "/media/developer/apps/usr/palm/services/co.example.herald.service"})
        a01_id["data"].update(base["identity"])
        a04 = next(s for s in base["scenes"] if s["id"] == "A04")
        a04["observations"][0]["data"] = {"service_sign": "none", "page_report": "ready", "source": "none_page_draw_only"}
        a05 = next(s for s in base["scenes"] if s["id"] == "A05")
        a05["observations"] = [
            {"step": "a05.no_ready_page_launch_denied_waits", "type": "panel_interval", "seq": 1, "ts_ms": 25000, "data": {"message_label": "a05-wait", "service_sign": "none", "page_report": "absent", "toast_count": 0, "state": "waiting", "reveals": 0}},
            {"step": "a05.short_exp_while_no_page", "type": "expired", "seq": 2, "ts_ms": 26000, "data": {"message_label": "a05-exp", "state": "expired", "toast_count": 0, "reveals": 0}},
            {"step": "a05.known_limit_screen_off_visible_page", "type": "panel_interval", "seq": 3, "ts_ms": 26500, "data": {"message_label": "a05-limit", "panel_state": "screen_off", "service_sign": "none", "page_report": "visible", "known_limit_documented": True}},
            {"step": "a05.known_limit_first_draw", "type": "first_draw", "seq": 4, "ts_ms": 26600, "data": {"message_label": "a05-limit", "first_draw": True, "reveals": 1}},
            {"step": "a05.known_limit_shown", "type": "received", "seq": 5, "ts_ms": 26700, "data": {"message_label": "a05-limit", "state": "shown", "panel_state": "screen_off"}},
        ]
    elif mid == "tizen40":
        base["identity"].update({"model": "TV4-Emulator", "platform_version": "4.0", "firmware": "4.0.0"})
        a01_id["data"].update(base["identity"])
        a04 = next(s for s in base["scenes"] if s["id"] == "A04")
        a04["observations"][0]["data"]["source"] = "native_display_callback"

    return base


class EvidenceCheckerTests(unittest.TestCase):
    def _has_private_bench(self) -> bool:
        if BENCH.is_dir() != PUBLIC_EXCLUDE.is_file():
            self.fail(
                f"inconsistent private tree state: bench={BENCH.is_dir()}, .public-exclude={PUBLIC_EXCLUDE.is_file()}"
            )
        return BENCH.is_dir()

    def test_what_the_bench_scrubs_is_accepted(self) -> None:
        if not self._has_private_bench():
            self.skipTest("bench drivers are not part of this tree")
        sys.path.insert(0, str(BENCH))
        try:
            import _bench_common as bench
        finally:
            sys.path.remove(str(BENCH))
        raw = {"note": ["Bearer abcdefgh1234", "10.1.2.3", "/home/someone/out.png"], "token": "abc"}
        errors: list[dict[str, str]] = []
        ce._scan_privacy_and_placeholders(bench.sanitize_evidence(raw), "", errors)
        self.assertEqual(errors, [])

    def test_checker_refuses_a_missing_scene(self) -> None:
        if self._has_private_bench():
            proc = _run_cli(
                str(REFUSED_DIR / "missing_scene.json"),
                "--manifest", str(BENCH / "manifest-tizen90.json"),
                "--require-all", "--json",
            )
            self.assertEqual(proc.returncode, 1, proc.stdout + proc.stderr)
            out = json.loads(proc.stdout)
            self.assertEqual(out["verdict"], "refused")
            self.assertEqual([e["code"] for e in out["errors"]], ["missing_scene"])
        else:
            ev = _minimal_valid_evidence()
            ev["scenes"] = [s for s in ev["scenes"] if s["id"] != "A09"]
            res = ce.check_evidence(ev, _minimal_manifest(), require_all=True)
            self.assertEqual(res["verdict"], "refused")
            self.assertIn("missing_scene", [e["code"] for e in res["errors"]])

    def test_checker_refuses_a_doubled_step(self) -> None:
        if self._has_private_bench():
            proc = _run_cli(
                str(REFUSED_DIR / "doubled_step.json"),
                "--manifest", str(BENCH / "manifest-tizen90.json"),
                "--require-all", "--json",
            )
            self.assertEqual(proc.returncode, 1, proc.stdout + proc.stderr)
            out = json.loads(proc.stdout)
            self.assertEqual(out["verdict"], "refused")
            self.assertEqual([e["code"] for e in out["errors"]], ["doubled_step"])
        else:
            ev = _minimal_valid_evidence()
            dup = copy.deepcopy(ev["scenes"][0]["observations"][2])
            dup["seq"] = 5
            ev["scenes"][0]["observations"].append(dup)
            res = ce.check_evidence(ev, _minimal_manifest(), require_all=True)
            self.assertIn("doubled_step", [e["code"] for e in res["errors"]])

    def test_checker_refuses_a_swapped_digest(self) -> None:
        if self._has_private_bench():
            proc = _run_cli(
                str(REFUSED_DIR / "swapped_digest.json"),
                "--manifest", str(BENCH / "manifest-tizen90.json"),
                "--require-all", "--json",
            )
            self.assertEqual(proc.returncode, 1, proc.stdout + proc.stderr)
            out = json.loads(proc.stdout)
            self.assertEqual(out["verdict"], "refused")
            self.assertEqual([e["code"] for e in out["errors"]], ["swapped_digest"])

            # Also verify --package catches an artifact whose SHA-256 differs from binding.package_sha256.
            manifest = json.loads((BENCH / "manifest-tizen90.json").read_text(encoding="utf-8"))
            valid = _build_valid_for_manifest(manifest)
            with tempfile.TemporaryDirectory() as td:
                ev_path = pathlib.Path(td) / "ev.json"
                pkg_path = pathlib.Path(td) / "pkg.tpk"
                pkg_path.write_bytes(b"different-package-bytes")
                ev_path.write_text(json.dumps(valid), encoding="utf-8")
                p2 = _run_cli(str(ev_path), "--manifest", str(BENCH / "manifest-tizen90.json"), "--package", str(pkg_path), "--require-all", "--json")
                self.assertEqual(p2.returncode, 1)
                self.assertEqual([e["code"] for e in json.loads(p2.stdout)["errors"]], ["swapped_digest"])
        else:
            ev = _minimal_valid_evidence()
            ev["binding"]["package_relation"]["unsigned_payload_sha256"] = "a" * 64
            res = ce.check_evidence(ev, _minimal_manifest(), require_all=True)
            self.assertEqual([e["code"] for e in res["errors"]], ["swapped_digest"])

    def test_checker_refuses_shown_without_a_draw(self) -> None:
        if self._has_private_bench():
            proc = _run_cli(
                str(REFUSED_DIR / "shown_without_draw.json"),
                "--manifest", str(BENCH / "manifest-tizen90.json"),
                "--require-all", "--json",
            )
            self.assertEqual(proc.returncode, 1, proc.stdout + proc.stderr)
            out = json.loads(proc.stdout)
            self.assertEqual(out["verdict"], "refused")
            self.assertIn("shown_without_draw", [e["code"] for e in out["errors"]])

        # Even if a manifest didn't require the draw step, the global shown-requires-draw invariant still refuses!
        m = _minimal_manifest()
        m["scenes"][0]["steps"] = [s for s in m["scenes"][0]["steps"] if s["id"] != "a04.first_draw"]
        m["scenes"][0]["relations"] = [r for r in m["scenes"][0]["relations"] if r.get("prerequisite") != "a04.first_draw" and r.get("step") != "a04.first_draw"]
        ev = _minimal_valid_evidence()
        ev["scenes"][0]["observations"] = [o for o in ev["scenes"][0]["observations"] if o["step"] != "a04.first_draw"]
        res = ce.check_evidence(ev, m, require_all=True)
        self.assertEqual(res["verdict"], "refused")
        self.assertEqual([e["code"] for e in res["errors"]], ["shown_without_draw"])

    def test_checker_refuses_a_wrong_order(self) -> None:
        if self._has_private_bench():
            proc = _run_cli(
                str(REFUSED_DIR / "wrong_order.json"),
                "--manifest", str(BENCH / "manifest-tizen90.json"),
                "--require-all", "--json",
            )
            self.assertEqual(proc.returncode, 1, proc.stdout + proc.stderr)
            out = json.loads(proc.stdout)
            self.assertEqual(out["verdict"], "refused")
            self.assertEqual([e["code"] for e in out["errors"]], ["wrong_order"])
        else:
            ev = _minimal_valid_evidence()
            obs = ev["scenes"][0]["observations"]
            obs[0], obs[1] = obs[1], obs[0]
            obs[0]["seq"], obs[0]["ts_ms"] = 1, 100
            obs[1]["seq"], obs[1]["ts_ms"] = 2, 110
            res = ce.check_evidence(ev, _minimal_manifest(), require_all=True)
            self.assertEqual([e["code"] for e in res["errors"]], ["wrong_order"])

    def test_checker_refuses_a_summary_only_file(self) -> None:
        if self._has_private_bench():
            proc = _run_cli(
                str(REFUSED_DIR / "summary_only.json"),
                "--manifest", str(BENCH / "manifest-tizen90.json"),
                "--require-all", "--json",
            )
            self.assertEqual(proc.returncode, 1, proc.stdout + proc.stderr)
            out = json.loads(proc.stdout)
            self.assertEqual(out["verdict"], "refused")
            self.assertIn("summary_only", [e["code"] for e in out["errors"]])
        else:
            ev = _minimal_valid_evidence()
            ev["summary"] = {"passed": 2, "result": "ok"}
            ev["scenes"] = []
            res = ce.check_evidence(ev, _minimal_manifest(), require_all=True)
            self.assertIn("summary_only", [e["code"] for e in res["errors"]])

    def test_checker_never_counts_blocked(self) -> None:
        manifest = json.loads((BENCH / "manifest-tizen90.json").read_text(encoding="utf-8")) if self._has_private_bench() else _minimal_manifest()
        blocked = {
            "schema_version": 1,
            "manifest_id": manifest["manifest_id"],
            "status": "blocked",
            "binding": {
                "source_revision": REV,
                "package": "tizen90",
                "mode": "debug",
                "package_sha256": PKG_SHA,
                "installed_package_sha256": INST_SHA,
                "package_relation": {
                    "kind": "signed_from_built",
                    "unsigned_payload_sha256": PKG_SHA,
                    "signer_profile": "samsung-emu-qa",
                    "checked": True,
                },
                "runtime": ".NET 6.0.9",
                "image": "tv-9",
            },
            "identity": {
                "package": "tizen90",
                "model": "TV9-Emulator",
                "platform_version": "9.0",
                "firmware": "9.0.7",
            },
            "blocked_reason": "emulator image tv-9 terminates the receiver on signal 6 within 10 seconds, reproduced on clean main",
            "base_comparison": {
                "base_package_sha256": "b" * 64,
                "reproduced_on_base": True,
                "detail": "clean main package also exited on signal 6",
            },
        }
        # Valid blocked diagnostic -> verdict == "blocked", exit_code == 2 (neither 0 green nor 1 red!).
        for req_all in (False, True):
            res = ce.check_evidence(blocked, manifest, require_all=req_all)
            self.assertEqual(res["verdict"], "blocked")
            self.assertEqual(res["exit_code"], 2)
            self.assertNotEqual(res["exit_code"], 0)
            self.assertNotEqual(res["exit_code"], 1)

        # CLI also exits 2 (neither pass 0 nor refused 1).
        with tempfile.TemporaryDirectory() as td:
            ev_path = pathlib.Path(td) / "blocked.json"
            m_path = pathlib.Path(td) / "manifest.json"
            ev_path.write_text(json.dumps(blocked), encoding="utf-8")
            m_path.write_text(json.dumps(manifest), encoding="utf-8")
            proc = _run_cli(str(ev_path), "--manifest", str(m_path), "--require-all")
            self.assertEqual(proc.returncode, 2, proc.stdout + proc.stderr)
            self.assertTrue(proc.stdout.startswith("BLOCKED"))

        # Blocked image claiming status="pass" MUST be refused (exit 1)!
        bad_pass = _minimal_valid_evidence()
        bad_pass["manifest_id"] = manifest["manifest_id"]
        bad_pass["binding"]["image"] = "tv-9"
        res_bad = ce.check_evidence(bad_pass, manifest, require_all=True)
        self.assertEqual(res_bad["verdict"], "refused")
        self.assertEqual(res_bad["exit_code"], 1)
        self.assertIn("blocked_invalid", [e["code"] for e in res_bad["errors"]])

        # Blocked without base_comparison or on a complete-bench image is refused (exit 1).
        bad_blocked = copy.deepcopy(blocked)
        bad_blocked["binding"]["image"] = "tv-10"
        res_bad2 = ce.check_evidence(bad_blocked, manifest, require_all=True)
        self.assertEqual(res_bad2["exit_code"], 1)

    # good-test: caught test iterating code-under-test REQUIRED_TOP_SECTIONS instead of naming all 8 sections explicitly.
    def test_missing_any_top_level_section_is_refused(self) -> None:
        manifest = _minimal_manifest()
        for sec in ("schema_version", "manifest_id", "status", "partial", "binding", "identity", "seal_vectors", "scenes"):
            ev = _minimal_valid_evidence()
            del ev[sec]
            res = ce.check_evidence(ev, manifest, require_all=True)
            self.assertEqual(res["verdict"], "refused", f"missing {sec} must be refused")
            self.assertEqual(res["exit_code"], 1)

    def test_partial_run_rules_and_package_digest_match(self) -> None:
        manifest = _minimal_manifest()
        ev = _minimal_valid_evidence()
        ev["partial"] = True
        ev["scenes"] = [s for s in ev["scenes"] if s["id"] == "A04"]

        # Partial without --require-all succeeds as "partial".
        res_partial = ce.check_evidence(ev, manifest, require_all=False)
        self.assertEqual(res_partial["verdict"], "partial")
        self.assertEqual(res_partial["exit_code"], 0)

        # Partial WITH --require-all is refused.
        res_req = ce.check_evidence(ev, manifest, require_all=True)
        self.assertEqual(res_req["verdict"], "refused")
        codes = {e["code"] for e in res_req["errors"]}
        self.assertIn("partial_refused", codes)
        self.assertIn("missing_scene", codes)

        # Real package artifact SHA-256 passes when matching.
        with tempfile.TemporaryDirectory() as td:
            pkg = pathlib.Path(td) / "candidate.tpk"
            pkg.write_bytes(b"herald-test-package-payload")
            digest = hashlib.sha256(pkg.read_bytes()).hexdigest()
            full = _minimal_valid_evidence()
            full["binding"]["package_sha256"] = digest
            full["binding"]["package_relation"]["unsigned_payload_sha256"] = digest
            res_ok = ce.check_evidence(full, manifest, package_path=pkg, require_all=True)
            self.assertEqual(res_ok["verdict"], "pass", res_ok)

    def test_placeholders_contradictions_privacy_duplicates_and_host_evidence(self) -> None:
        manifest = _minimal_manifest()

        # Placeholder string rejected.
        ev = _minimal_valid_evidence()
        ev["identity"]["firmware"] = "TBD"
        res = ce.check_evidence(ev, manifest, require_all=True)
        self.assertIn("placeholder_value", [e["code"] for e in res["errors"]])

        # Wrong vector count rejected.
        ev = _minimal_valid_evidence()
        ev["seal_vectors"]["examples_passed"] = 11
        res = ce.check_evidence(ev, manifest, require_all=True)
        self.assertIn("invalid_vectors", [e["code"] for e in res["errors"]])

        # Save-before-ack generation/count violation rejected.
        ev = _minimal_valid_evidence()
        ev["scenes"][0]["observations"][0]["data"]["stub_ack_count"] = 1
        res = ce.check_evidence(ev, manifest, require_all=True)
        self.assertIn("save_before_ack_violated", [e["code"] for e in res["errors"]])

        # Cardinality > 1 reveal rejected.
        ev = _minimal_valid_evidence()
        ev["scenes"][0]["observations"][2]["data"]["reveals"] = 2
        res = ce.check_evidence(ev, manifest, require_all=True)
        self.assertIn("cardinality_violated", [e["code"] for e in res["errors"]])

        # Privacy leak: forbidden key and pass token value both rejected.
        ev = _minimal_valid_evidence()
        ev["scenes"][1]["observations"][0]["data"]["pairing_code"] = "123456"
        res = ce.check_evidence(ev, manifest, require_all=True)
        self.assertIn("privacy_leak", [e["code"] for e in res["errors"]])

        ev = _minimal_valid_evidence()
        ev["scenes"][1]["observations"][0]["data"]["note"] = "HRAP1.abc.def"
        res = ce.check_evidence(ev, manifest, require_all=True)
        self.assertIn("privacy_leak", [e["code"] for e in res["errors"]])

        ev = _minimal_valid_evidence()
        ev["scenes"][1]["observations"][0]["data"]["note"] = "http://10.0.0.5:7979"
        res = ce.check_evidence(ev, manifest, require_all=True)
        self.assertIn("privacy_leak", [e["code"] for e in res["errors"]])

        # Duplicate JSON key in raw file rejected.
        with tempfile.TemporaryDirectory() as td:
            p = pathlib.Path(td) / "dup.json"
            p.write_text('{"schema_version": 1, "schema_version": 1}', encoding="utf-8")
            m_path = pathlib.Path(td) / "m.json"
            m_path.write_text(json.dumps(manifest), encoding="utf-8")
            proc = _run_cli(str(p), "--manifest", str(m_path), "--json")
            self.assertEqual(proc.returncode, 1)
            self.assertEqual(json.loads(proc.stdout)["errors"][0]["code"], "duplicate_key")

        # Host evidence requires red_run and red_cause for every test.
        ev = _minimal_valid_evidence()
        ev["host_tests"] = [{"name": "test_one", "red_run": "assert failed", "red_cause": "removed guard"}]
        self.assertEqual(ce.check_evidence(ev, manifest, require_all=True)["verdict"], "pass")
        ev["host_tests"] = [{"name": "test_one", "red_run": "assert failed"}]
        self.assertIn("invalid_host_evidence", [e["code"] for e in ce.check_evidence(ev, manifest, require_all=True)["errors"]])

    # good-test: caught check_evidence.py treating LG Developer Mode's valid service_sign='none' as a placeholder.
    def test_all_four_manifests_and_probe_contract(self) -> None:
        if not self._has_private_bench():
            return
        expected_manifests = [
            "manifest-tizen90.json",
            "manifest-tizen40.json",
            "manifest-webos-elevated.json",
            "manifest-webos-developer.json",
        ]
        expected_scene_ids = [f"A{n:02}" for n in range(12)]
        for name in expected_manifests:
            manifest, err = ce.load_strict_json(BENCH / name)
            self.assertIsNone(err, f"{name}: {err}")
            self.assertEqual([s["id"] for s in manifest["scenes"]], expected_scene_ids, name)
            valid = _build_valid_for_manifest(manifest)
            res = ce.check_evidence(valid, manifest, require_all=True)
            self.assertEqual(res["verdict"], "pass", f"{name}: {res}")

        # Verify probe_contract.json covers all 10 required actions and limits of 7.2.
        contract, err = ce.load_strict_json(BENCH / "probe_contract.json")
        self.assertIsNone(err)
        self.assertEqual(contract["route"], "/v1/debug/away_probe")
        self.assertEqual(contract["auth"]["required_role"], "admin")
        self.assertEqual(contract["limits"]["barrier_auto_release_ms"], 60000)
        self.assertEqual(
            set(contract["actions"].keys()),
            {"qualify", "status", "observe", "sign", "barrier", "fail", "seal_vectors", "storage", "identity", "reset"},
        )

    def test_bench_paths_never_leave_the_repository(self) -> None:
        if not self._has_private_bench():
            return
        exclusions = []
        for raw in PUBLIC_EXCLUDE.read_text(encoding="utf-8").splitlines():
            line = raw.strip()
            if not line or line.startswith("#"):
                continue
            exclusions.append(line)

        def is_excluded(rel_path: str) -> bool:
            for ex in exclusions:
                if ex.endswith("/"):
                    if rel_path.startswith(ex):
                        return True
                elif rel_path == ex:
                    return True
            return False

        bench_files = sorted(p.relative_to(ROOT).as_posix() for p in BENCH.rglob("*") if p.is_file())
        self.assertGreaterEqual(len(bench_files), 11, "expected probe contract, 4 manifests, and 6 refused files")
        for rel in bench_files:
            self.assertTrue(is_excluded(rel), f"{rel} is NOT excluded by .public-exclude")

        # Also verify the exact git archive exclusion pathspec used by tools/export-public.sh omits every bench path.
        pathspecs = [f":(top,exclude,literal){ex.rstrip('/')}" for ex in exclusions]
        ls_proc = subprocess.run(
            ["git", "-C", str(ROOT), "ls-files", "--", ".", *pathspecs],
            capture_output=True,
            text=True,
            check=True,
        )
        exported_paths = set(ls_proc.stdout.splitlines())
        for rel in bench_files:
            self.assertNotIn(rel, exported_paths, f"git export pathspec failed to exclude {rel}")


class KeySyncCheckerTests(unittest.TestCase):
    def _copy_java_keys(self, tmp_root: pathlib.Path) -> dict[str, str]:
        src = ROOT / "app/src/co/tbrkr/herald/AwayKeys.java"
        dst = tmp_root / "app/src/co/tbrkr/herald/AwayKeys.java"
        dst.parent.mkdir(parents=True, exist_ok=True)
        text = src.read_text(encoding="utf-8")
        dst.write_text(text, encoding="utf-8")
        ref, errs = ck.extract_constants(text, "java")
        self.assertEqual(errs, [])
        return ref

    def test_android_only_passes(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            root = pathlib.Path(td)
            self._copy_java_keys(root)
            ok, checked, errs = ck.check_keys(root)
            self.assertTrue(ok, errs)
            self.assertEqual(checked, ["android (AwayKeys.java)"])

    def test_present_platform_requires_key_file(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            root = pathlib.Path(td)
            self._copy_java_keys(root)
            tizen_file = root / "tizen" / "receiver" / "core" / "AwayNative.cs"
            tizen_file.parent.mkdir(parents=True, exist_ok=True)
            tizen_file.write_text("static class AwayNative {}\n", encoding="utf-8")
            ok, _, errs = ck.check_keys(root)
            self.assertFalse(ok)
            self.assertTrue(any("AwayKeys.cs" in e for e in errs), errs)

        with tempfile.TemporaryDirectory() as td:
            root = pathlib.Path(td)
            self._copy_java_keys(root)
            lg_file = root / "webos" / "receiver" / "core" / "away_seal.js"
            lg_file.parent.mkdir(parents=True, exist_ok=True)
            lg_file.write_text("module.exports = {};\n", encoding="utf-8")
            ok, _, errs = ck.check_keys(root)
            self.assertFalse(ok)
            self.assertTrue(any("away_keys.js" in e for e in errs), errs)

    def test_matching_and_mismatched_keys_across_all_three_platforms(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            root = pathlib.Path(td)
            ref = self._copy_java_keys(root)
            cs_path = root / "tizen" / "receiver" / "core" / "AwayKeys.cs"
            cs_path.parent.mkdir(parents=True, exist_ok=True)
            cs_path.write_text(
                "\n".join([
                    "public static class AwayKeys {",
                    f'    public const string ProdHost = "{ref["PROD_HOST"]}";',
                    f'    public const string StagingHost = "{ref["STAGING_HOST"]}";',
                    f'    public const string ProdKey1Spki = "{ref["PROD_KEY_1_SPKI"]}";',
                    f'    public const string ProdKey2Spki = "{ref["PROD_KEY_2_SPKI"]}";',
                    f'    public const string StagingKey1Spki = "{ref["STAGING_KEY_1_SPKI"]}";',
                    "}",
                ]) + "\n",
                encoding="utf-8",
            )
            js_path = root / "webos" / "receiver" / "core" / "away_keys.js"
            js_path.parent.mkdir(parents=True, exist_ok=True)
            js_path.write_text(
                "\n".join([
                    f"const PROD_HOST = '{ref['PROD_HOST']}';",
                    f"const STAGING_HOST = '{ref['STAGING_HOST']}';",
                    f"const PROD_KEY_1_SPKI = '{ref['PROD_KEY_1_SPKI']}';",
                    f"const PROD_KEY_2_SPKI = '{ref['PROD_KEY_2_SPKI']}';",
                    f"const STAGING_KEY_1_SPKI = '{ref['STAGING_KEY_1_SPKI']}';",
                    "module.exports = { PROD_HOST, STAGING_HOST, PROD_KEY_1_SPKI, PROD_KEY_2_SPKI, STAGING_KEY_1_SPKI };",
                ]) + "\n",
                encoding="utf-8",
            )

            ok, checked, errs = ck.check_keys(root)
            self.assertTrue(ok, errs)
            self.assertEqual(len(checked), 3)

            # Flip one character in a C# key -> must fail.
            bad_key = ref["PROD_KEY_1_SPKI"][:-3] + ("B" if ref["PROD_KEY_1_SPKI"][-3] != "B" else "A") + "=="
            cs_path.write_text(cs_path.read_text(encoding="utf-8").replace(ref["PROD_KEY_1_SPKI"], bad_key), encoding="utf-8")
            ok, _, errs = ck.check_keys(root)
            self.assertFalse(ok)
            self.assertTrue(any("PROD_KEY_1_SPKI" in e for e in errs), errs)

            # Restore C# and comment out a JS key -> must fail (comments ignored).
            cs_path.write_text(cs_path.read_text(encoding="utf-8").replace(bad_key, ref["PROD_KEY_1_SPKI"]), encoding="utf-8")
            js_path.write_text(
                js_path.read_text(encoding="utf-8").replace("const STAGING_KEY_1_SPKI", "// const STAGING_KEY_1_SPKI"),
                encoding="utf-8",
            )
            ok, _, errs = ck.check_keys(root)
            self.assertFalse(ok)
            self.assertTrue(any("STAGING_KEY_1_SPKI" in e for e in errs), errs)


if __name__ == "__main__":
    unittest.main(verbosity=2)
