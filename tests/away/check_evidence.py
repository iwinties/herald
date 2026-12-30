#!/usr/bin/env python3
"""Validate Herald Anywhere TV bench evidence against a hand-written manifest.

Usage:
  python3 tests/away/check_evidence.py <evidence.json> --manifest <manifest.json> [--package <artifact>] [--require-all] [--json]

Exit codes:
  0  PASS (complete bench) or PARTIAL (when --require-all is omitted and partial=true)
  1  REFUSED (missing/doubled/contradictory/placeholder/privacy/order/digest error)
  2  BLOCKED (valid blocked diagnostic record; never counted as green or red)
"""
from __future__ import annotations

import argparse
import hashlib
import ipaddress
import json
import pathlib
import re
import sys
from typing import Any

HEX40_RE = re.compile(r"^[0-9a-f]{40}$")
HEX64_RE = re.compile(r"^[0-9a-f]{64}$")
PLACEHOLDER_EXACT = {
    "",
    "todo",
    "tbd",
    "fixme",
    "placeholder",
    "n/a",
    "na",
    "null",
    "unknown_fallback",
    "fallback",
    "dummy",
    "mock",
    "xxx",
    "changeme",
    "...",
    "0" * 40,
    "0" * 64,
}
PLACEHOLDER_RE = re.compile(r"^(?:<[^>]+>|\{\{[^}]+\}\}|TBD\b|TODO\b|FIXME\b|PLACEHOLDER\b)", re.IGNORECASE)

FORBIDDEN_KEYS = {
    "phone_id",
    "client_id",
    "tv_id",
    "device_id",
    "token",
    "auth_token",
    "pairing_code",
    "pair_code",
    "pass",
    "ticket",
    "secret",
    "key",
    "box_key",
    "card_title",
    "card_message",
    "title",
    "message",
    "raw_pairing",
    "authorization",
    "password",
    "private_key",
}
FORBIDDEN_VALUE_PATTERNS = [
    ("pass_token", re.compile(r"\bHRAP1\.[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+")),
    ("ticket_token", re.compile(r"\bHRAH1\.[A-Za-z0-9_-]+")),
    ("auth_header", re.compile(r"\b(?:Bearer|Herald)\s+[A-Za-z0-9._-]{8,}")),
    ("private_key_pem", re.compile(r"-----BEGIN [A-Z0-9 ]*PRIVATE KEY-----")),
    ("local_home_path", re.compile(r"/home/[A-Za-z0-9._-]+/")),
]
IPV4_RE = re.compile(r"\b(?:\d{1,3}\.){3}\d{1,3}\b")

REQUIRED_TOP_SECTIONS = (
    "schema_version",
    "manifest_id",
    "status",
    "partial",
    "binding",
    "identity",
    "seal_vectors",
    "scenes",
)


def _reject_duplicate_keys(pairs: list[tuple[str, Any]]) -> dict[str, Any]:
    out: dict[str, Any] = {}
    for k, v in pairs:
        if k in out:
            raise ValueError(f"duplicate JSON key: {k}")
        out[k] = v
    return out


def load_strict_json(path: pathlib.Path) -> tuple[Any | None, str | None]:
    try:
        raw = path.read_text(encoding="utf-8")
    except OSError as exc:
        return None, f"cannot read {path}: {exc}"
    try:
        return json.loads(raw, object_pairs_hook=_reject_duplicate_keys), None
    except ValueError as exc:
        return None, str(exc)


def sha256_file(path: pathlib.Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as fh:
        while True:
            chunk = fh.read(65536)
            if not chunk:
                break
            h.update(chunk)
    return h.hexdigest()


def _is_int(v: Any) -> bool:
    return isinstance(v, int) and not isinstance(v, bool)


def _is_num(v: Any) -> bool:
    return isinstance(v, (int, float)) and not isinstance(v, bool)


def _is_placeholder_string(v: Any) -> bool:
    if not isinstance(v, str):
        return False
    stripped = v.strip()
    if stripped.lower() in PLACEHOLDER_EXACT:
        return True
    return bool(PLACEHOLDER_RE.search(stripped))


def _exact_equal(actual: Any, expected: Any) -> bool:
    if type(actual) is not type(expected):
        return False
    if isinstance(actual, list):
        return len(actual) == len(expected) and all(_exact_equal(a, b) for a, b in zip(actual, expected))
    if isinstance(actual, dict):
        return actual.keys() == expected.keys() and all(_exact_equal(actual[k], expected[k]) for k in actual)
    return actual == expected


def _scan_privacy_and_placeholders(obj: Any, path: str, errors: list[dict[str, str]]) -> None:
    if isinstance(obj, dict):
        for k, v in obj.items():
            sub = f"{path}.{k}" if path else k
            if k in FORBIDDEN_KEYS:
                errors.append({"code": "privacy_leak", "detail": f"forbidden key '{k}' at {sub}"})
            _scan_privacy_and_placeholders(v, sub, errors)
    elif isinstance(obj, list):
        for i, item in enumerate(obj):
            _scan_privacy_and_placeholders(item, f"{path}[{i}]", errors)
    elif isinstance(obj, str):
        if _is_placeholder_string(obj):
            errors.append({"code": "placeholder_value", "detail": f"empty or placeholder string at {path}: {obj!r}"})
        for label, pattern in FORBIDDEN_VALUE_PATTERNS:
            if pattern.search(obj):
                errors.append({"code": "privacy_leak", "detail": f"forbidden {label} pattern at {path}"})
        for match in IPV4_RE.finditer(obj):
            try:
                ip = ipaddress.ip_address(match.group(0))
            except ValueError:
                continue
            if ip.is_private and not ip.is_loopback:
                errors.append({"code": "privacy_leak", "detail": f"forbidden private_lan_ip pattern at {path}"})


def check_evidence(
    evidence: Any,
    manifest: dict[str, Any],
    *,
    package_path: pathlib.Path | None = None,
    require_all: bool = False,
) -> dict[str, Any]:
    errors: list[dict[str, str]] = []

    def add_err(code: str, detail: str) -> None:
        errors.append({"code": code, "detail": detail})

    if not isinstance(evidence, dict):
        add_err("invalid_json", "evidence root must be a JSON object")
        return {"verdict": "refused", "exit_code": 1, "errors": errors}

    # Detect summary-only files immediately.
    scenes_val = evidence.get("scenes")
    if "summary" in evidence and (not isinstance(scenes_val, list) or len(scenes_val) == 0):
        add_err("summary_only", "evidence contains a summary without observation scenes")
    elif isinstance(scenes_val, list) and scenes_val and all(
        isinstance(sc, dict) and ("summary" in sc or "result" in sc) and not sc.get("observations")
        for sc in scenes_val
    ):
        add_err("summary_only", "scenes carry only summary/result lines without observations")

    # Privacy and placeholder scan over entire payload.
    _scan_privacy_and_placeholders(evidence, "", errors)

    # Required top-level sections.
    status = evidence.get("status")
    is_blocked = status == "blocked"
    required_sections = (
        ("schema_version", "manifest_id", "status", "binding", "identity", "blocked_reason", "base_comparison")
        if is_blocked
        else REQUIRED_TOP_SECTIONS
    )
    for sec in required_sections:
        if sec not in evidence or evidence[sec] is None:
            if sec == "scenes" and any(e["code"] == "summary_only" for e in errors):
                continue
            add_err("missing_section", f"missing required top-level section '{sec}'")

    if evidence.get("schema_version") != manifest.get("schema_version"):
        add_err(
            "manifest_mismatch",
            f"schema_version {evidence.get('schema_version')!r} != manifest {manifest.get('schema_version')!r}",
        )
    if evidence.get("manifest_id") != manifest.get("manifest_id"):
        add_err(
            "manifest_mismatch",
            f"manifest_id {evidence.get('manifest_id')!r} != manifest {manifest.get('manifest_id')!r}",
        )

    # Validate binding.
    binding = evidence.get("binding")
    if not isinstance(binding, dict):
        add_err("invalid_binding", "binding must be an object")
        binding = {}
    else:
        rev = binding.get("source_revision")
        if not isinstance(rev, str) or not HEX40_RE.match(rev):
            add_err("invalid_binding", f"source_revision must be a 40-char lowercase hex SHA, got {rev!r}")

        pkg_sha = binding.get("package_sha256")
        inst_sha = binding.get("installed_package_sha256")
        if not isinstance(pkg_sha, str) or not HEX64_RE.match(pkg_sha):
            add_err("swapped_digest", f"package_sha256 must be a 64-char lowercase hex SHA-256, got {pkg_sha!r}")
        if not isinstance(inst_sha, str) or not HEX64_RE.match(inst_sha):
            add_err("swapped_digest", f"installed_package_sha256 must be a 64-char lowercase hex SHA-256, got {inst_sha!r}")

        if package_path is not None:
            if not package_path.is_file():
                add_err("swapped_digest", f"package file not found: {package_path}")
            else:
                actual_sha = sha256_file(package_path)
                if actual_sha != pkg_sha:
                    add_err(
                        "swapped_digest",
                        f"package file SHA-256 {actual_sha} does not match binding.package_sha256 {pkg_sha}",
                    )

        rel = binding.get("package_relation")
        expected_rel_kind = manifest.get("package_relation_kind")
        if not isinstance(rel, dict):
            add_err("swapped_digest", "binding.package_relation must be an object")
        else:
            if rel.get("kind") != expected_rel_kind:
                add_err(
                    "swapped_digest",
                    f"package_relation.kind {rel.get('kind')!r} != manifest {expected_rel_kind!r}",
                )
            elif expected_rel_kind == "identical":
                if pkg_sha != inst_sha:
                    add_err("swapped_digest", "identical package_relation requires installed_package_sha256 == package_sha256")
                if rel.get("checked") is not True:
                    add_err("swapped_digest", "package_relation.checked must be true")
            elif expected_rel_kind == "signed_from_built":
                unsigned_sha = rel.get("unsigned_payload_sha256")
                if unsigned_sha != pkg_sha:
                    add_err(
                        "swapped_digest",
                        f"package_relation.unsigned_payload_sha256 {unsigned_sha!r} != binding.package_sha256 {pkg_sha!r}",
                    )
                if rel.get("checked") is not True:
                    add_err("swapped_digest", "package_relation.checked must be true")
                if not isinstance(rel.get("signer_profile"), str) or not rel["signer_profile"].strip():
                    add_err("invalid_binding", "signed_from_built requires non-empty signer_profile")

        if binding.get("package") != manifest.get("package"):
            add_err("invalid_binding", f"binding.package {binding.get('package')!r} != manifest {manifest.get('package')!r}")
        if binding.get("mode") != manifest.get("mode"):
            add_err("invalid_binding", f"binding.mode {binding.get('mode')!r} != manifest {manifest.get('mode')!r}")
        if not isinstance(binding.get("runtime"), str) or not binding["runtime"].strip():
            add_err("invalid_binding", "binding.runtime must be a non-empty string")

        image = binding.get("image")
        complete_images = set(manifest.get("complete_bench_images", []))
        blocked_images = set(manifest.get("blocked_diagnostic_images", []))
        excluded_images = set(manifest.get("excluded_images", []))
        if is_blocked:
            if image not in blocked_images:
                add_err(
                    "blocked_invalid",
                    f"blocked diagnostic only allowed on manifest blocked_diagnostic_images {sorted(blocked_images)}, got {image!r}",
                )
        else:
            if image in excluded_images:
                add_err("excluded_image", f"image {image!r} does not install and yields no bench result")
            elif image in blocked_images:
                add_err("blocked_invalid", f"image {image!r} is a blocked diagnostic image and can never count as pass")
            elif image not in complete_images:
                add_err("invalid_image", f"image {image!r} is not in manifest complete_bench_images {sorted(complete_images)}")

    # Validate identity (section 3.3).
    identity = evidence.get("identity")
    if not isinstance(identity, dict):
        add_err("invalid_identity", "identity must be an object")
        identity = {}
    else:
        for field in manifest.get("required_identity_fields", []):
            if field not in identity or identity[field] is None:
                add_err("invalid_identity", f"identity missing required field '{field}'")
            elif field == "uid":
                if not _is_int(identity[field]) or identity[field] < 0:
                    add_err("invalid_identity", f"identity.uid must be a non-negative integer, got {identity[field]!r}")
            else:
                if not isinstance(identity[field], str) or not identity[field].strip():
                    add_err("invalid_identity", f"identity.{field} must be a non-empty string")
        if identity.get("package") != manifest.get("package"):
            add_err("invalid_identity", f"identity.package {identity.get('package')!r} != manifest {manifest.get('package')!r}")
        req_inst = manifest.get("required_installation")
        if req_inst is not None:
            if identity.get("installation") != req_inst:
                add_err(
                    "invalid_identity",
                    f"identity.installation {identity.get('installation')!r} != required {req_inst!r}",
                )
            uid = identity.get("uid")
            if _is_int(uid):
                if req_inst == "elevated" and uid != 0:
                    add_err("invalid_identity", f"elevated installation requires uid 0, got {uid}")
                if req_inst == "developer" and uid == 0:
                    add_err("invalid_identity", "developer installation must not run as uid 0")

    # Handle blocked diagnostic records cleanly: never green (0), never red (1) when valid!
    if is_blocked:
        reason = evidence.get("blocked_reason")
        if not isinstance(reason, str) or not reason.strip():
            add_err("blocked_invalid", "blocked run requires non-empty blocked_reason")
        base_cmp = evidence.get("base_comparison")
        if not isinstance(base_cmp, dict) or not base_cmp.get("base_package_sha256") or not isinstance(base_cmp.get("reproduced_on_base"), bool):
            add_err("blocked_invalid", "blocked run requires base_comparison with base_package_sha256 and boolean reproduced_on_base")
        elif not isinstance(base_cmp.get("base_package_sha256"), str) or not HEX64_RE.match(base_cmp["base_package_sha256"]):
            add_err("blocked_invalid", "base_comparison.base_package_sha256 must be a 64-char hex SHA-256")
        if errors:
            return {"verdict": "refused", "exit_code": 1, "errors": errors}
        return {
            "verdict": "blocked",
            "exit_code": 2,
            "errors": [],
            "blocked_reason": reason,
            "image": binding.get("image"),
        }

    if status != "pass":
        add_err("contradiction", f"evidence status must be 'pass' or 'blocked', got {status!r}")

    partial = evidence.get("partial")
    if not isinstance(partial, bool):
        add_err("missing_section", "partial must be a boolean")
    elif partial and require_all:
        add_err("partial_refused", "partial evidence is refused under --require-all")

    # Validate seal vectors & real startup decision (3.7 & 7.4).
    vectors = evidence.get("seal_vectors")
    req_vec = manifest.get("required_vectors", {"examples_passed": 12, "refusals_passed": 21, "self_check_ok": True})
    if not isinstance(vectors, dict):
        add_err("invalid_vectors", "seal_vectors must be an object")
        vectors = {}
    else:
        ex = vectors.get("examples_passed")
        ref_n = vectors.get("refusals_passed")
        if not _is_int(ex) or ex != req_vec["examples_passed"]:
            add_err("invalid_vectors", f"seal_vectors.examples_passed must be {req_vec['examples_passed']}, got {ex!r}")
        if not _is_int(ref_n) or ref_n != req_vec["refusals_passed"]:
            add_err("invalid_vectors", f"seal_vectors.refusals_passed must be {req_vec['refusals_passed']}, got {ref_n!r}")
        if vectors.get("self_check_ok") is not req_vec["self_check_ok"]:
            add_err("invalid_vectors", f"seal_vectors.self_check_ok must be {req_vec['self_check_ok']!r}")
        if not isinstance(vectors.get("runtime_version"), str) or not vectors["runtime_version"].strip():
            add_err("invalid_vectors", "seal_vectors.runtime_version must be non-empty")
        if not isinstance(vectors.get("provider"), str) or not vectors["provider"].strip():
            add_err("invalid_vectors", "seal_vectors.provider must be non-empty")
        decision = vectors.get("startup_decision")
        if not isinstance(decision, dict):
            add_err("invalid_vectors", "seal_vectors.startup_decision must be an object")
        else:
            if not _is_int(decision.get("case")) or not (1 <= decision["case"] <= 5):
                add_err("invalid_vectors", f"startup_decision.case must be 1..5, got {decision.get('case')!r}")
            if not isinstance(decision.get("allowed"), bool):
                add_err("invalid_vectors", "startup_decision.allowed must be a boolean")
            if not isinstance(decision.get("reason"), str) or not decision["reason"].strip():
                add_err("invalid_vectors", "startup_decision.reason must be a non-empty string")

    # Validate optional host evidence red-run records (7.4).
    if "host_tests" in evidence and evidence["host_tests"] is not None:
        host_tests = evidence["host_tests"]
        if not isinstance(host_tests, list) or len(host_tests) == 0:
            add_err("invalid_host_evidence", "host_tests, when present, must be a non-empty list")
        else:
            seen_host: set[str] = set()
            for idx, entry in enumerate(host_tests):
                if not isinstance(entry, dict):
                    add_err("invalid_host_evidence", f"host_tests[{idx}] must be an object")
                    continue
                name = entry.get("name")
                red_run = entry.get("red_run")
                red_cause = entry.get("red_cause")
                if not isinstance(name, str) or not name.strip():
                    add_err("invalid_host_evidence", f"host_tests[{idx}].name missing")
                elif name in seen_host:
                    add_err("invalid_host_evidence", f"duplicate host test name '{name}'")
                else:
                    seen_host.add(name)
                if not isinstance(red_run, str) or not red_run.strip():
                    add_err("invalid_host_evidence", f"host_tests[{idx}] ({name}) missing red_run")
                if not isinstance(red_cause, str) or not red_cause.strip():
                    add_err("invalid_host_evidence", f"host_tests[{idx}] ({name}) missing red_cause")

    # Validate scenes, observations, types, ordering, and manifest relations.
    manifest_scenes = {s["id"]: s for s in manifest.get("scenes", [])}
    if not isinstance(scenes_val, list) or len(scenes_val) == 0:
        if not any(e["code"] == "summary_only" for e in errors):
            add_err("missing_scene", "scenes must be a non-empty list")
        return {"verdict": "refused", "exit_code": 1, "errors": errors}

    seen_scenes: set[str] = set()
    global_seen_steps: set[str] = set()
    a01_obs_by_step: dict[str, dict[str, Any]] = {}

    for sc_idx, sc in enumerate(scenes_val):
        if not isinstance(sc, dict):
            add_err("invalid_scene", f"scenes[{sc_idx}] must be an object")
            continue
        sc_id = sc.get("id")
        if not isinstance(sc_id, str) or not sc_id:
            add_err("invalid_scene", f"scenes[{sc_idx}] missing scene id")
            continue
        if sc_id in seen_scenes:
            add_err("duplicate_scene", f"scene '{sc_id}' appears more than once")
            continue
        seen_scenes.add(sc_id)
        if sc_id not in manifest_scenes:
            add_err("unknown_scene", f"scene '{sc_id}' is not in manifest '{manifest.get('manifest_id')}'")
            continue

        m_scene = manifest_scenes[sc_id]
        obs_list = sc.get("observations")
        if not isinstance(obs_list, list) or len(obs_list) == 0:
            add_err("summary_only", f"scene '{sc_id}' has no observations")
            continue

        m_steps = {st["id"]: st for st in m_scene.get("steps", [])}
        obs_by_step: dict[str, dict[str, Any]] = {}
        pos_by_step: dict[str, int] = {}
        last_seq: int | None = None
        last_ts: float | None = None
        drawn_labels_so_far: set[str] = set()
        any_draw_so_far = False

        for idx, obs in enumerate(obs_list):
            if not isinstance(obs, dict):
                add_err("invalid_observation", f"{sc_id}.observations[{idx}] must be an object")
                continue
            step_id = obs.get("step")
            obs_type = obs.get("type")
            seq = obs.get("seq")
            ts_ms = obs.get("ts_ms")
            data = obs.get("data")

            if not isinstance(step_id, str) or not step_id:
                add_err("invalid_observation", f"{sc_id}.observations[{idx}] missing step id")
                continue
            if step_id in obs_by_step or step_id in global_seen_steps:
                add_err("doubled_step", f"step '{step_id}' appears more than once")
                continue
            global_seen_steps.add(step_id)

            if step_id not in m_steps:
                add_err("unknown_step", f"step '{step_id}' is not declared in manifest scene '{sc_id}'")
                continue

            if not _is_int(seq) or seq <= 0:
                add_err("wrong_order", f"step '{step_id}' seq must be a positive integer, got {seq!r}")
            elif last_seq is not None and seq <= last_seq:
                add_err("wrong_order", f"step '{step_id}' seq {seq} is not strictly greater than previous {last_seq}")
            if _is_int(seq):
                last_seq = seq

            if not _is_num(ts_ms) or ts_ms < 0:
                add_err("wrong_order", f"step '{step_id}' ts_ms must be a non-negative number, got {ts_ms!r}")
            elif last_ts is not None and ts_ms < last_ts:
                add_err("wrong_order", f"step '{step_id}' ts_ms {ts_ms} precedes previous {last_ts}")
            if _is_num(ts_ms):
                last_ts = ts_ms

            expected_type = m_steps[step_id]["type"]
            if obs_type != expected_type:
                add_err("wrong_observation_type", f"step '{step_id}' has type {obs_type!r}, expected {expected_type!r}")

            if not isinstance(data, dict) or len(data) == 0:
                add_err("missing_field", f"step '{step_id}' data must be a non-empty object")
                data = {}
            else:
                if data.get("ok") is False or data.get("passed") is False:
                    add_err("contradiction", f"step '{step_id}' records ok/passed=false inside a passing run")
                for req_f in m_steps[step_id].get("required_fields", []):
                    if req_f not in data or data[req_f] is None:
                        add_err("missing_field", f"step '{step_id}' missing required data field '{req_f}'")

            obs_by_step[step_id] = obs
            pos_by_step[step_id] = idx

            # Track first_draw observations for global shown-requires-draw invariant.
            label = data.get("message_label")
            if obs_type == "first_draw":
                if data.get("first_draw") is not True:
                    add_err("contradiction", f"first_draw step '{step_id}' must have data.first_draw == true")
                any_draw_so_far = True
                if isinstance(label, str) and label:
                    drawn_labels_so_far.add(label)
            elif data.get("state") == "shown":
                if isinstance(label, str) and label:
                    if label not in drawn_labels_so_far:
                        add_err(
                            "shown_without_draw",
                            f"step '{step_id}' reports state='shown' for '{label}' without a preceding first_draw",
                        )
                elif not any_draw_so_far:
                    add_err(
                        "shown_without_draw",
                        f"step '{step_id}' reports state='shown' without any preceding first_draw",
                    )

        # Check all required steps of this scene exist.
        for req_step in m_steps:
            if req_step not in obs_by_step:
                add_err("missing_step", f"scene '{sc_id}' is missing required step '{req_step}'")

        # Check manifest relations for this scene.
        for rel in m_scene.get("relations", []):
            kind = rel.get("kind")
            if kind == "order":
                a, b = rel["before"], rel["after"]
                if a in pos_by_step and b in pos_by_step:
                    if pos_by_step[a] >= pos_by_step[b]:
                        add_err("wrong_order", f"relation order violated in {sc_id}: '{a}' must precede '{b}'")
                    elif obs_by_step[a]["seq"] >= obs_by_step[b]["seq"]:
                        add_err("wrong_order", f"relation seq order violated in {sc_id}: '{a}' must precede '{b}'")
                    elif obs_by_step[a]["ts_ms"] > obs_by_step[b]["ts_ms"]:
                        add_err("wrong_order", f"relation ts_ms order violated in {sc_id}: '{a}' must not follow '{b}'")
            elif kind == "requires_before":
                pre, tgt = rel["prerequisite"], rel["target"]
                is_draw_prereq = pre in m_steps and m_steps[pre]["type"] == "first_draw"
                if tgt in obs_by_step and pre not in obs_by_step:
                    code = "shown_without_draw" if is_draw_prereq else "missing_step"
                    add_err(code, f"scene '{sc_id}': '{tgt}' requires prerequisite '{pre}'")
                elif pre in pos_by_step and tgt in pos_by_step:
                    if pos_by_step[pre] >= pos_by_step[tgt] or obs_by_step[pre]["seq"] >= obs_by_step[tgt]["seq"] or obs_by_step[pre]["ts_ms"] > obs_by_step[tgt]["ts_ms"]:
                        add_err("wrong_order", f"scene '{sc_id}': prerequisite '{pre}' must precede '{tgt}'")
            elif kind == "save_before_ack":
                s_id, a_id = rel["save_step"], rel["ack_step"]
                if s_id in pos_by_step and a_id in pos_by_step:
                    if pos_by_step[s_id] >= pos_by_step[a_id] or obs_by_step[s_id]["seq"] >= obs_by_step[a_id]["seq"]:
                        add_err("wrong_order", f"scene '{sc_id}': save step '{s_id}' must precede ack step '{a_id}'")
                    s_data = obs_by_step[s_id].get("data", {})
                    prev_gen = s_data.get("prev_save_generation")
                    cur_gen = s_data.get("save_generation")
                    ack_cnt = s_data.get("stub_ack_count")
                    if not (_is_int(prev_gen) and _is_int(cur_gen) and cur_gen > prev_gen):
                        add_err("save_before_ack_violated", f"scene '{sc_id}': save_generation did not rise before ack in '{s_id}'")
                    if not (_is_int(ack_cnt) and ack_cnt == 0):
                        add_err("save_before_ack_violated", f"scene '{sc_id}': stub already had ack (count={ack_cnt!r}) at '{s_id}'")
            elif kind == "per_message_cardinality":
                st_id = rel["step"]
                if st_id in obs_by_step:
                    d = obs_by_step[st_id].get("data", {})
                    if "max_admissions" in rel:
                        adm = d.get("admissions")
                        if not _is_int(adm) or adm < 1 or adm > rel["max_admissions"]:
                            add_err("cardinality_violated", f"scene '{sc_id}' '{st_id}': admissions={adm!r} outside 1..{rel['max_admissions']}")
                    if "max_reveals" in rel:
                        rev_c = d.get("reveals")
                        if not _is_int(rev_c) or rev_c < 1 or rev_c > rel["max_reveals"]:
                            add_err("cardinality_violated", f"scene '{sc_id}' '{st_id}': reveals={rev_c!r} outside 1..{rel['max_reveals']}")
            elif kind == "field_equals":
                st_id, field, expected = rel["step"], rel["field"], rel["expected"]
                if st_id in obs_by_step:
                    actual = obs_by_step[st_id].get("data", {}).get(field)
                    if not _exact_equal(actual, expected):
                        add_err("contradiction", f"scene '{sc_id}' '{st_id}.{field}': got {actual!r}, expected {expected!r}")
            elif kind == "field_gte":
                st_id, field, min_v = rel["step"], rel["field"], rel["min"]
                if st_id in obs_by_step:
                    actual = obs_by_step[st_id].get("data", {}).get(field)
                    if not _is_num(actual) or actual < min_v:
                        add_err("contradiction", f"scene '{sc_id}' '{st_id}.{field}': got {actual!r}, expected >= {min_v!r}")

        if sc_id == "A01":
            a01_obs_by_step = obs_by_step

    # Cross-check top-level identity and seal_vectors against A01 when A01 is present.
    if "a01.seal_vectors" in a01_obs_by_step and isinstance(vectors, dict):
        v_obs = a01_obs_by_step["a01.seal_vectors"].get("data", {})
        for k in ("examples_passed", "refusals_passed", "self_check_ok", "runtime_version", "provider"):
            if k in v_obs and k in vectors and not _exact_equal(v_obs[k], vectors[k]):
                add_err("contradiction", f"a01.seal_vectors.{k} ({v_obs[k]!r}) disagrees with top-level seal_vectors.{k} ({vectors[k]!r})")
    if "a01.identity" in a01_obs_by_step and isinstance(identity, dict):
        id_obs = a01_obs_by_step["a01.identity"].get("data", {})
        for k in manifest.get("required_identity_fields", []):
            if k in id_obs and k in identity and not _exact_equal(id_obs[k], identity[k]):
                add_err("contradiction", f"a01.identity.{k} ({id_obs[k]!r}) disagrees with top-level identity.{k} ({identity[k]!r})")

    # Missing scenes check: required whenever --require-all is set OR partial is False.
    if require_all or partial is False:
        for req_sc in manifest_scenes:
            if req_sc not in seen_scenes:
                add_err("missing_scene", f"missing required scene '{req_sc}'")

    if errors:
        return {"verdict": "refused", "exit_code": 1, "errors": errors}

    if partial:
        return {
            "verdict": "partial",
            "exit_code": 0,
            "errors": [],
            "scenes_checked": sorted(seen_scenes),
        }

    return {
        "verdict": "pass",
        "exit_code": 0,
        "errors": [],
        "scenes_checked": sorted(seen_scenes),
    }


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="Validate Herald Anywhere TV bench evidence.")
    parser.add_argument("evidence", type=pathlib.Path, help="Path to evidence JSON file")
    parser.add_argument("--manifest", type=pathlib.Path, required=True, help="Path to hand-written manifest JSON file")
    parser.add_argument("--package", type=pathlib.Path, default=None, help="Optional built package file whose SHA-256 must match binding.package_sha256")
    parser.add_argument("--require-all", action="store_true", help="Refuse partial runs and require every scene in the manifest")
    parser.add_argument("--json", action="store_true", help="Emit machine-readable JSON result")
    args = parser.parse_args(argv)

    manifest, m_err = load_strict_json(args.manifest)
    if m_err or not isinstance(manifest, dict):
        result = {"verdict": "refused", "exit_code": 1, "errors": [{"code": "invalid_manifest", "detail": m_err or "manifest must be an object"}]}
    else:
        evidence, e_err = load_strict_json(args.evidence)
        if e_err is not None:
            code = "duplicate_key" if "duplicate JSON key" in e_err else "invalid_json"
            result = {"verdict": "refused", "exit_code": 1, "errors": [{"code": code, "detail": e_err}]}
        else:
            result = check_evidence(evidence, manifest, package_path=args.package, require_all=args.require_all)

    if args.json:
        print(json.dumps(result, indent=2))
    else:
        verdict = result["verdict"].upper()
        if verdict == "PASS":
            print(f"PASS ({len(result['scenes_checked'])} scenes verified against {args.manifest.name})")
        elif verdict == "PARTIAL":
            print(f"PARTIAL ({len(result['scenes_checked'])} scenes verified; pass --require-all to require complete bench)")
        elif verdict == "BLOCKED":
            print(f"BLOCKED ({result.get('image')}): {result.get('blocked_reason')}")
        else:
            print(f"REFUSED ({len(result['errors'])} error(s)):")
            for err in result["errors"]:
                print(f"  - [{err['code']}] {err['detail']}")
    return int(result["exit_code"])


if __name__ == "__main__":
    sys.exit(main())
