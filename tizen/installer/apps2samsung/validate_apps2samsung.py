#!/usr/bin/env python3
"""Offline validator and test suite for Herald Apps2Samsung catalog & Format v1 repo tooling.

Validates:
  1. `iwinties__herald.json` against every `Apps2Samsung/tizen-community-packages`
     `packages.schema.json` and `data/categories.json` constraint.
  2. End-to-end `generate_repo.py` `keygen` + `build` + `verify` against a synthetic
     7-file Herald `.tpk`, including negative security/schema tests.

Zero third-party pip packages; Python 3 stdlib + `openssl` CLI only.
"""

from __future__ import annotations

import base64
import copy
from datetime import datetime, timedelta, timezone
import hashlib
import json
from pathlib import Path
import re
import stat
import subprocess
import sys
import tempfile
from typing import Any
import zipfile

SCRIPT_DIR = Path(__file__).resolve().parent
if str(SCRIPT_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPT_DIR))

import generate_repo  # noqa: E402
from generate_repo import (  # noqa: E402
    MAX_SIG_LINE_BYTES,
    MAX_SIGNED_BYTES,
    RepoVerificationError,
    build_manifest,
    sign_manifest,
    spki_fingerprint_sha256,
    validate_repository_manifest as _validate_repo_manifest,
    verify_signed_manifest,
)

# Official Apps2Samsung/tizen-community-packages categories (data/categories.json)
OFFICIAL_CATEGORIES = frozenset(
    {"media", "iptv", "streaming", "games", "casting", "home", "tools", "other"}
)

ALLOWED_PACKAGE_KEYS = frozenset(
    {
        "name",
        "description",
        "category",
        "group",
        "variant",
        "repo",
        "host",
        "repo_label",
        "enabled",
        "removed",
        "adult",
        "source",
        "branch",
        "beta_branch",
        "project_path",
        "skip_npm",
        "pre_build",
        "overlay",
        "url",
        "output_name",
        "release_tag_prefix",
        "beta",
        "extract",
        "assets",
        "moved_to",
        "cert_level",
        "preview_image",
        "flags",
        "user_settings",
    }
)

REQUIRED_PACKAGE_KEYS = ("name", "description", "category", "repo", "source")

VALID_SOURCES = frozenset({"build", "release", "direct"})
VALID_HOSTS = frozenset({"github", "gitlab"})
VALID_CERT_LEVELS = frozenset({"public", "partner"})
VALID_PACKAGE_FLAGS = frozenset(
    {"root", "closed-source", "self-updating", "paid", "freemium"}
)
VALID_REMOVED_REASONS = frozenset(
    {
        "unlicensed-content",
        "unlicensed-service",
        "unlicensed-game-data",
        "takedown",
        "superseded",
        "upstream-gone",
    }
)

RE_NO_PIPE_NEWLINE = re.compile(r"[^|\n]+")
RE_CATEGORY = re.compile(r"[a-z0-9][a-z0-9_-]{0,31}")
RE_REPO = re.compile(r"[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+")
RE_OVERLAY = re.compile(r"[A-Za-z0-9._-]+")
RE_HTTP_OR_HTTPS = re.compile(r"https?://.*")
RE_OUTPUT_NAME = re.compile(r".+\.(?:wgt|tpk)")
RE_RELEASE_TAG_PREFIX = re.compile(r"[A-Za-z0-9._/-]+")
RE_MOVED_TO_URL = re.compile(r"https://[^\s/@:]+(?::\d+)?/[^\s]*\.signed")
RE_PREVIEW_IMAGE_URL = re.compile(r"https://[^\s/@:]+(?::\d+)?/[^\s]*")
RE_HEX_64 = re.compile(r"[0-9a-f]{64}")
RE_PACKAGE_PATH = re.compile(r"[A-Za-z0-9_./-]+")
RE_SETTING_KEY = re.compile(r"[a-z][a-z0-9_]*")
RE_REMOVED_PKG_ID = re.compile(r"[A-Za-z0-9]{10}")
RE_REMOVED_APP_ID = re.compile(r"[A-Za-z0-9]{10}\.[A-Za-z0-9]+")


def _is_strict_int(value: Any) -> bool:
    return isinstance(value, int) and not isinstance(value, bool)


def _validate_package_path(val: Any, field: str) -> list[str]:
    if not isinstance(val, str) or not RE_PACKAGE_PATH.fullmatch(val):
        return [f"{field} must match ^[A-Za-z0-9_./-]+$"]
    if val.startswith("/") or ".." in val:
        return [f"{field} must not start with '/' or contain '..'"]
    return []


def validate_community_package_manifest(
    manifest: Any,
    *,
    filename: str | None = None,
) -> list[str]:
    """Validate an Apps2Samsung/tizen-community-packages manifest against packages.schema.json."""
    if not isinstance(manifest, dict):
        return ["Manifest root must be a JSON object"]

    errors: list[str] = []

    unknown_keys = sorted(set(manifest.keys()) - ALLOWED_PACKAGE_KEYS)
    if unknown_keys:
        errors.append(f"Unknown keys (additionalProperties=false): {unknown_keys}")

    for req in REQUIRED_PACKAGE_KEYS:
        if req not in manifest:
            errors.append(f"Missing required field {req!r}")

    for field in ("name", "description", "group", "variant", "repo_label"):
        if field in manifest:
            val = manifest[field]
            if not isinstance(val, str) or not val or not RE_NO_PIPE_NEWLINE.fullmatch(val):
                errors.append(f"{field} must be a non-empty string with no '|' or newlines")

    if "category" in manifest:
        cat = manifest["category"]
        if not isinstance(cat, str) or not RE_CATEGORY.fullmatch(cat):
            errors.append("category must match ^[a-z0-9][a-z0-9_-]{0,31}$")
        elif cat not in OFFICIAL_CATEGORIES:
            errors.append(
                f"category {cat!r} is not in official data/categories.json: {sorted(OFFICIAL_CATEGORIES)}"
            )

    if "repo" in manifest:
        repo = manifest["repo"]
        if not isinstance(repo, str) or not RE_REPO.fullmatch(repo):
            errors.append("repo must match ^[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+$")
        elif filename is not None:
            expected_base = repo.replace("/", "__")
            if filename != f"{expected_base}.json" and not (
                filename.startswith(f"{expected_base}__") and filename.endswith(".json")
            ):
                errors.append(
                    f"filename {filename!r} does not match repo {repo!r} ({expected_base}.json)"
                )

    if "host" in manifest:
        if manifest["host"] not in VALID_HOSTS:
            errors.append(f"host must be one of {sorted(VALID_HOSTS)}")

    for bool_field in ("enabled", "adult", "skip_npm", "beta"):
        if bool_field in manifest and type(manifest[bool_field]) is not bool:
            errors.append(f"{bool_field} must be a boolean")

    source = manifest.get("source")
    if "source" in manifest and source not in VALID_SOURCES:
        errors.append(f"source must be one of {sorted(VALID_SOURCES)}")

    for nonempty_str in ("branch", "beta_branch", "extract"):
        if nonempty_str in manifest:
            val = manifest[nonempty_str]
            if not isinstance(val, str) or len(val) < 1:
                errors.append(f"{nonempty_str} must be a non-empty string")

    for any_str in ("project_path", "pre_build"):
        if any_str in manifest and not isinstance(manifest[any_str], str):
            errors.append(f"{any_str} must be a string")

    if "overlay" in manifest:
        val = manifest["overlay"]
        if not isinstance(val, str) or not RE_OVERLAY.fullmatch(val):
            errors.append("overlay must match ^[A-Za-z0-9._-]+$")

    if "url" in manifest:
        val = manifest["url"]
        if not isinstance(val, str) or not RE_HTTP_OR_HTTPS.fullmatch(val):
            errors.append("url must start with http:// or https://")

    if "output_name" in manifest:
        val = manifest["output_name"]
        if not isinstance(val, str) or not RE_OUTPUT_NAME.fullmatch(val):
            errors.append("output_name must end in .wgt or .tpk")

    if "release_tag_prefix" in manifest:
        val = manifest["release_tag_prefix"]
        if not isinstance(val, str) or not RE_RELEASE_TAG_PREFIX.fullmatch(val):
            errors.append("release_tag_prefix must match ^[A-Za-z0-9._/-]+$")

    if "assets" in manifest:
        assets = manifest["assets"]
        if not isinstance(assets, list) or len(assets) < 1:
            errors.append("assets must be a non-empty array")
        else:
            allowed_asset_keys = {"match", "variant", "output_name", "extract"}
            for idx, item in enumerate(assets):
                prefix = f"assets[{idx}]"
                if not isinstance(item, dict):
                    errors.append(f"{prefix} must be an object")
                    continue
                extra = sorted(set(item.keys()) - allowed_asset_keys)
                if extra:
                    errors.append(f"{prefix} has unknown keys: {extra}")
                for req in ("match", "output_name"):
                    if req not in item:
                        errors.append(f"{prefix}.{req} is required")
                if "match" in item:
                    m = item["match"]
                    if not isinstance(m, str) or len(m) < 1:
                        errors.append(f"{prefix}.match must be a non-empty string")
                    else:
                        try:
                            re.compile(m)
                        except re.error as exc:
                            errors.append(f"{prefix}.match is not a valid regex: {exc}")
                if "output_name" in item:
                    out = item["output_name"]
                    if not isinstance(out, str) or not RE_OUTPUT_NAME.fullmatch(out):
                        errors.append(f"{prefix}.output_name must end in .wgt or .tpk")
                if "variant" in item:
                    var = item["variant"]
                    if not isinstance(var, str) or not RE_NO_PIPE_NEWLINE.fullmatch(var):
                        errors.append(f"{prefix}.variant must be a non-empty string with no '|' or newlines")
                if "extract" in item:
                    ext = item["extract"]
                    if not isinstance(ext, str) or len(ext) < 1:
                        errors.append(f"{prefix}.extract must be a non-empty string")

    if "cert_level" in manifest:
        if manifest["cert_level"] not in VALID_CERT_LEVELS:
            errors.append(f"cert_level must be one of {sorted(VALID_CERT_LEVELS)}")

    if "preview_image" in manifest:
        pi = manifest["preview_image"]
        if (
            not isinstance(pi, str)
            or len(pi) > 2048
            or not RE_PREVIEW_IMAGE_URL.fullmatch(pi)
        ):
            errors.append("preview_image must be a valid HTTPS URL (<= 2048 chars)")

    if "flags" in manifest:
        flags = manifest["flags"]
        if not isinstance(flags, list) or len(flags) < 1:
            errors.append("flags must be a non-empty array")
        else:
            if len(flags) != len(set(flags)):
                errors.append("flags must contain unique items")
            for flag in flags:
                if not isinstance(flag, str) or flag not in VALID_PACKAGE_FLAGS:
                    errors.append(
                        f"flags contains invalid value {flag!r}; allowed: {sorted(VALID_PACKAGE_FLAGS)}"
                    )
            if "paid" in flags and "freemium" in flags:
                errors.append("flags must not combine 'paid' and 'freemium'")

    if "moved_to" in manifest:
        mt = manifest["moved_to"]
        if not isinstance(mt, dict):
            errors.append("moved_to must be an object")
        else:
            extra = sorted(set(mt.keys()) - {"url", "fingerprint"})
            if extra:
                errors.append(f"moved_to has unknown keys: {extra}")
            for req in ("url", "fingerprint"):
                if req not in mt:
                    errors.append(f"moved_to.{req} is required")
            if "url" in mt and (
                not isinstance(mt["url"], str) or not RE_MOVED_TO_URL.fullmatch(mt["url"])
            ):
                errors.append("moved_to.url must be an HTTPS URL ending in .signed")
            if "fingerprint" in mt and (
                not isinstance(mt["fingerprint"], str)
                or not RE_HEX_64.fullmatch(mt["fingerprint"])
            ):
                errors.append("moved_to.fingerprint must be 64 lowercase hex characters")

    if "removed" in manifest:
        rem = manifest["removed"]
        if not isinstance(rem, dict):
            errors.append("removed must be an object")
        else:
            extra = sorted(set(rem.keys()) - {"reason", "note", "package_ids", "app_ids"})
            if extra:
                errors.append(f"removed has unknown keys: {extra}")
            if "reason" not in rem or rem["reason"] not in VALID_REMOVED_REASONS:
                errors.append(
                    f"removed.reason must be one of {sorted(VALID_REMOVED_REASONS)}"
                )
            if "note" in rem:
                note = rem["note"]
                if (
                    not isinstance(note, str)
                    or not (1 <= len(note) <= 200)
                    or not RE_NO_PIPE_NEWLINE.fullmatch(note)
                ):
                    errors.append("removed.note must be 1..200 chars with no '|' or newlines")
            for id_field, pattern in (
                ("package_ids", RE_REMOVED_PKG_ID),
                ("app_ids", RE_REMOVED_APP_ID),
            ):
                if id_field in rem:
                    vals = rem[id_field]
                    if not isinstance(vals, list) or len(vals) < 1 or len(vals) != len(set(vals)):
                        errors.append(f"removed.{id_field} must be a non-empty unique array")
                    else:
                        for v in vals:
                            if not isinstance(v, str) or not pattern.fullmatch(v):
                                errors.append(f"removed.{id_field} contains invalid id {v!r}")

    if "user_settings" in manifest:
        us = manifest["user_settings"]
        if not isinstance(us, dict):
            errors.append("user_settings must be an object")
        else:
            extra = sorted(set(us.keys()) - {"help_url", "file", "fields"})
            if extra:
                errors.append(f"user_settings has unknown keys: {extra}")
            if "help_url" in us and (
                not isinstance(us["help_url"], str) or not us["help_url"].startswith("https://")
            ):
                errors.append("user_settings.help_url must start with https://")
            has_file = "file" in us
            if has_file:
                errors.extend(_validate_package_path(us["file"], "user_settings.file"))
            fields = us.get("fields")
            if not isinstance(fields, list) or len(fields) < 1:
                errors.append("user_settings.fields must be a non-empty array")
            else:
                allowed_field_keys = {
                    "key",
                    "label",
                    "type",
                    "required",
                    "pattern",
                    "default",
                    "min",
                    "max",
                    "disallow",
                    "find",
                    "replace",
                    "targets",
                }
                for idx, fld in enumerate(fields):
                    fp = f"user_settings.fields[{idx}]"
                    if not isinstance(fld, dict):
                        errors.append(f"{fp} must be an object")
                        continue
                    extra_f = sorted(set(fld.keys()) - allowed_field_keys)
                    if extra_f:
                        errors.append(f"{fp} has unknown keys: {extra_f}")
                    for req in ("key", "label", "type"):
                        if req not in fld:
                            errors.append(f"{fp}.{req} is required")
                    if "key" in fld and (
                        not isinstance(fld["key"], str) or not RE_SETTING_KEY.fullmatch(fld["key"])
                    ):
                        errors.append(f"{fp}.key must match ^[a-z][a-z0-9_]*$")
                    if "type" in fld and fld["type"] not in ("number", "text"):
                        errors.append(f"{fp}.type must be 'number' or 'text'")
                    if fld.get("type") == "text":
                        for num_only in ("min", "max", "disallow"):
                            if num_only in fld:
                                errors.append(f"{fp}.{num_only} is forbidden for type='text'")
                    if has_file:
                        if "find" not in fld or "replace" not in fld or "targets" in fld:
                            errors.append(
                                f"{fp} must specify find+replace (and not targets) when user_settings.file is set"
                            )
                    else:
                        if "targets" not in fld or "find" in fld or "replace" in fld:
                            errors.append(
                                f"{fp} must specify targets (and not find/replace) when user_settings.file is absent"
                            )
                    if "replace" in fld and (
                        not isinstance(fld["replace"], str) or "{value}" not in fld["replace"]
                    ):
                        errors.append(f"{fp}.replace must contain '{{value}}'")
                    if "targets" in fld:
                        targets = fld["targets"]
                        if not isinstance(targets, list) or len(targets) < 1:
                            errors.append(f"{fp}.targets must be a non-empty array")
                        else:
                            for t_idx, tgt in enumerate(targets):
                                tp = f"{fp}.targets[{t_idx}]"
                                if not isinstance(tgt, dict) or set(tgt.keys()) != {
                                    "file",
                                    "find",
                                    "replace",
                                }:
                                    errors.append(f"{tp} must have exact keys file, find, replace")
                                else:
                                    errors.extend(_validate_package_path(tgt["file"], f"{tp}.file"))
                                    if not isinstance(tgt["replace"], str) or "{value}" not in tgt["replace"]:
                                        errors.append(f"{tp}.replace must contain '{{value}}'")

    # Conditional allOf constraints from packages.schema.json
    if "removed" in manifest:
        if manifest.get("enabled") is not False:
            errors.append("removed requires enabled=false")
        if "moved_to" in manifest:
            errors.append("removed cannot be combined with moved_to")

    if "assets" in manifest and "variant" in manifest:
        errors.append("variant is forbidden when assets[] is present")

    if source == "build":
        for req in ("branch", "output_name"):
            if req not in manifest:
                errors.append(f"source='build' requires {req!r}")
        for forbidden in ("url", "assets", "extract", "release_tag_prefix", "beta"):
            if forbidden in manifest:
                errors.append(f"source='build' forbids {forbidden!r}")
    elif source == "release":
        if "branch" not in manifest:
            errors.append("source='release' requires 'branch'")
        for forbidden in (
            "url",
            "skip_npm",
            "pre_build",
            "project_path",
            "overlay",
            "host",
            "beta_branch",
        ):
            if forbidden in manifest:
                errors.append(f"source='release' forbids {forbidden!r}")
        has_output_name = "output_name" in manifest
        has_assets = "assets" in manifest
        if has_output_name == has_assets:
            errors.append("source='release' requires exactly one of 'output_name' or 'assets'")
        if has_assets and "extract" in manifest:
            errors.append("source='release' forbids top-level 'extract' when 'assets' is used")
    elif source == "direct":
        for req in ("url", "output_name"):
            if req not in manifest:
                errors.append(f"source='direct' requires {req!r}")
        for forbidden in (
            "branch",
            "assets",
            "skip_npm",
            "pre_build",
            "project_path",
            "overlay",
            "host",
            "release_tag_prefix",
            "beta",
            "beta_branch",
        ):
            if forbidden in manifest:
                errors.append(f"source='direct' forbids {forbidden!r}")

    return errors


def validate_repository_manifest(
    manifest: Any,
    *,
    now: datetime | None = None,
    max_age_days: int = generate_repo.DEFAULT_MAX_AGE_DAYS,
    not_before: datetime | None = None,
    check_freshness: bool = True,
) -> list[str]:
    """Validate an Apps2Samsung Format v1 repository manifest."""
    return _validate_repo_manifest(
        manifest,
        now=now,
        max_age_days=max_age_days,
        not_before=not_before,
        check_freshness=check_freshness,
    )


def _create_synthetic_herald_tpk(dest: Path) -> Path:
    """Create a synthetic 7-file unsigned Herald .tpk matching tizen/receiver/build.sh."""
    manifest_xml = """<?xml version="1.0" encoding="UTF-8"?>
<manifest xmlns="http://tizen.org/ns/packages" package="co.tbrkr.herald" version="0.3.0" api-version="9.0">
  <profile name="tv"/>
  <ui-application appid="co.tbrkr.herald.tv" exec="Herald.Receiver.Tizen.dll" type="dotnet" multiple="false" taskmanage="true">
    <label>Herald</label>
    <icon>Herald.png</icon>
  </ui-application>
  <privileges>
    <privilege>http://tizen.org/privilege/window.priority.set</privilege>
    <privilege>http://tizen.org/privilege/internet</privilege>
    <privilege>http://tizen.org/privilege/appmanager.launch</privilege>
    <privilege>http://tizen.org/privilege/mediacontroller.client</privilege>
    <privilege>http://tizen.org/privilege/volume.set</privilege>
  </privileges>
</manifest>
""".encode("utf-8")

    deps_json = json.dumps(
        {"libraries": {"Tizen.NET.API9/9.0.0.16760": {"type": "package"}}},
        indent=2,
    ).encode("utf-8")

    # Minimal valid 1x1 PNG header + bytes for synthetic icon.
    png_stub = (
        b"\x89PNG\r\n\x1a\n\x00\x00\x00\rIHDR\x00\x00\x00\x01\x00\x00\x00\x01"
        b"\x08\x06\x00\x00\x00\x1f\x15\xc4\x89\x00\x00\x00\x0bIDATx\x9cc`\x00"
        b"\x02\x00\x00\x05\x00\x01\r\n-\xb4\x00\x00\x00\x00IEND\xaeB`\x82"
    )

    entries = {
        "tizen-manifest.xml": manifest_xml,
        "Herald.Receiver.Tizen.deps.json": deps_json,
        "bin/Herald.Receiver.Tizen.dll": b"MZ\x90\x00HERALD_SYNTHETIC_DLL_PAYLOAD",
        "shared/res/Herald.png": png_stub,
        "res/fonts/mdi.ttf": b"\x00\x01\x00\x00SYNTHETIC_MDI_FONT",
        "res/licenses/mdi_license.txt": b"Apache-2.0 synthetic license stub\n",
        "res/web/webrtc.html": b"<!doctype html><title>Herald WebRTC</title>\n",
    }
    assert len(entries) == 7

    with zipfile.ZipFile(dest, "w") as zf:
        for name in sorted(entries):
            info = zipfile.ZipInfo(name)
            info.external_attr = 0o100644 << 16
            zf.writestr(info, entries[name], compress_type=zipfile.ZIP_DEFLATED)
    return dest


def _run_cli(args: list[str]) -> subprocess.CompletedProcess[str]:
    return subprocess.run(
        [sys.executable, str(SCRIPT_DIR / "generate_repo.py"), *args],
        capture_output=True,
        text=True,
        check=False,
    )


def _expect_verification_error(fn, expected_reason: str, label: str) -> None:
    try:
        fn()
    except RepoVerificationError as exc:
        assert exc.reason == expected_reason, (
            f"{label}: expected reason {expected_reason!r}, got {exc.reason!r} ({exc})"
        )
        return
    raise AssertionError(f"{label}: expected RepoVerificationError({expected_reason!r}) but succeeded")


def run_tests(*, verbose: bool = True) -> bool:
    """Run all offline community-package and Format v1 signed-repository checks."""
    passed: list[str] = []

    def record(name: str) -> None:
        passed.append(name)
        if verbose:
            print(f"PASS {name}")

    # 1. Validate real iwinties__herald.json
    pkg_path = SCRIPT_DIR / "iwinties__herald.json"
    pkg_doc = json.loads(pkg_path.read_text(encoding="utf-8"))
    pkg_errors = validate_community_package_manifest(pkg_doc, filename=pkg_path.name)
    assert not pkg_errors, f"iwinties__herald.json validation failed: {pkg_errors}"
    assert pkg_doc["name"] == "Herald"
    assert pkg_doc["category"] == "home"
    assert pkg_doc["repo"] == "iwinties/herald"
    assert pkg_doc["repo_label"] == "iwinties"
    assert pkg_doc["source"] == "release"
    assert pkg_doc["branch"] == "main"
    assert pkg_doc["cert_level"] == "public"
    assert pkg_doc["flags"] == ["closed-source", "freemium"]
    assert "Free" in pkg_doc["description"] and "optional TV Pro" in pkg_doc["description"]
    modern, legacy = pkg_doc["assets"]
    assert (modern["variant"], modern["output_name"]) == ("Tizen 9+", "Herald.tpk")
    assert (legacy["variant"], legacy["output_name"]) == ("Tizen 4-8", "Herald-tizen40.tpk")
    for version in ("0.4.3", "v1.2.3"):
        for suffix, expected in (("", modern), ("-tizen40", legacy)):
            filename = f"HeraldReceiver-{version}{suffix}-unsigned.tpk"
            matches = [a for a in pkg_doc["assets"] if re.search(a["match"], filename)]
            assert matches == [expected]
            for bad in ("Herald.wgt", filename + ".sha256", "other-" + filename,
                        filename.replace(version, "debug"), filename.replace("-unsigned", "")):
                assert not any(re.search(a["match"], bad) for a in pkg_doc["assets"]), bad
    record("community_manifest_iwinties__herald_valid")

    # 2. Negative tests for packages.schema.json
    forbidden_release_keys = {
        "url": "https://example.com/Herald.tpk",
        "skip_npm": True,
        "pre_build": "npm run build",
        "project_path": "app",
        "overlay": "herald",
        "host": "github",
        "beta_branch": "develop",
        "output_name": "Herald.tpk",
        "extract": "Herald.tpk",
        "variant": "Tizen 9",
    }
    for key, val in forbidden_release_keys.items():
        bad = copy.deepcopy(pkg_doc)
        bad[key] = val
        errs = validate_community_package_manifest(bad)
        assert errs, f"Expected forbidden release key {key!r} to fail validation"

    bad_extra = copy.deepcopy(pkg_doc)
    bad_extra["unexpected_field"] = 123
    assert validate_community_package_manifest(bad_extra)

    bad_cat = copy.deepcopy(pkg_doc)
    bad_cat["category"] = "smart-home"
    assert validate_community_package_manifest(bad_cat)

    bad_pipe = copy.deepcopy(pkg_doc)
    bad_pipe["description"] = "Herald | Tizen"
    assert validate_community_package_manifest(bad_pipe)

    bad_nl = copy.deepcopy(pkg_doc)
    bad_nl["name"] = "Herald\n"
    assert validate_community_package_manifest(bad_nl)

    bad_flags = copy.deepcopy(pkg_doc)
    bad_flags["flags"] = ["paid", "freemium"]
    assert validate_community_package_manifest(bad_flags)

    bad_cert = copy.deepcopy(pkg_doc)
    bad_cert["cert_level"] = "platform"
    assert validate_community_package_manifest(bad_cert)

    assert validate_community_package_manifest(pkg_doc, filename="other__herald.json")
    record("community_manifest_negative_constraints")

    # 3. End-to-end keygen + build + verify against synthetic 7-file Herald .tpk
    with tempfile.TemporaryDirectory(prefix="herald-a2s-test-") as tmp_dir:
        tmp = Path(tmp_dir)
        tpk_path = _create_synthetic_herald_tpk(tmp / "HeraldReceiver-0.3.0-unsigned.tpk")
        tpk_bytes = tpk_path.read_bytes()
        expected_digest = f"sha256:{hashlib.sha256(tpk_bytes).hexdigest()}"

        priv_key = tmp / "keys" / "repo-private.pem"
        pub_key = tmp / "keys" / "repository.pem"
        kg = _run_cli(["keygen", "--out-key", str(priv_key), "--out-pub", str(pub_key), "--bits", "4096"])
        assert kg.returncode == 0, f"keygen failed: {kg.stderr}"
        keygen_fp = kg.stdout.strip()
        assert RE_HEX_64.fullmatch(keygen_fp), f"Invalid fingerprint: {keygen_fp!r}"
        assert stat.S_IMODE(priv_key.stat().st_mode) == 0o600, "Private key must be mode 0600"
        assert spki_fingerprint_sha256(pub_key) == keygen_fp
        # Cross-check fingerprint via independent openssl pkey -pubin -outform DER
        der_proc = subprocess.run(
            ["openssl", "pkey", "-pubin", "-in", str(pub_key), "-outform", "DER"],
            capture_output=True,
            check=True,
        )
        assert hashlib.sha256(der_proc.stdout).hexdigest() == keygen_fp
        record("keygen_4096_mode_0600_and_spki_fingerprint")

        out_dir = tmp / "site"
        download_url = (
            "https://github.com/iwinties/herald/releases/download/"
            "v0.3.0/HeraldReceiver-0.3.0-unsigned.tpk"
        )
        bld = _run_cli(
            [
                "build",
                "--tpk",
                str(tpk_path),
                "--tag",
                "v0.3.0",
                "--download-url",
                download_url,
                "--out-dir",
                str(out_dir),
                "--key",
                str(priv_key),
                "--repo-id",
                "co.tbrkr.herald.tizen",
            ]
        )
        assert bld.returncode == 0, f"build failed: {bld.stderr}"
        assert expected_digest in bld.stdout
        assert keygen_fp in bld.stdout

        repo_json_path = out_dir / "repository.json"
        repo_pub_path = out_dir / "repository.pem"
        repo_signed_path = out_dir / "repository.json.signed"
        assert repo_json_path.is_file()
        assert repo_pub_path.is_file()
        assert repo_signed_path.is_file()

        payload_bytes = repo_json_path.read_bytes()
        signed_bytes = repo_signed_path.read_bytes()
        nl_idx = signed_bytes.find(b"\n")
        assert 0 < nl_idx < MAX_SIG_LINE_BYTES
        assert signed_bytes[nl_idx + 1 :] == payload_bytes

        manifest = json.loads(payload_bytes.decode("utf-8"))
        repo_errors = validate_repository_manifest(manifest)
        assert not repo_errors, f"repository.json validation failed: {repo_errors}"
        assert manifest["schemaVersion"] == 1
        assert manifest["repository"]["id"] == "co.tbrkr.herald.tizen"
        prov = manifest["providers"][0]
        assert prov["flags"] == ["closed-source"]
        assert prov["cert_level"] == "public"
        rel = prov["releases"][0]
        assert rel["draft"] is False
        assert rel["tag_name"] == "v0.3.0"
        asset = rel["assets"][0]
        assert asset["name"] == "HeraldReceiver-0.3.0-unsigned.tpk"
        assert asset["browser_download_url"] == download_url
        assert asset["size"] == len(tpk_bytes)
        assert asset["digest"] == expected_digest
        assert asset["package_id"] == "co.tbrkr.herald"
        assert asset["app_id"] == "co.tbrkr.herald.tv"
        assert asset["package_version"] == "0.3.0"
        assert asset["required_version"] == "9.0"
        record("build_synthetic_7file_tpk_format_v1")

        ver = _run_cli(["verify", "--signed", str(repo_signed_path), "--pub", str(repo_pub_path)])
        assert ver.returncode == 0, f"verify failed: {ver.stderr}"
        assert ver.stdout.strip() == keygen_fp
        record("verify_roundtrip_passes")

        # 4. Negative test: tampered JSON byte fails verify
        tampered_path = tmp / "tampered.json.signed"
        tampered = bytearray(signed_bytes)
        target_idx = signed_bytes.index(b"co.tbrkr.herald")
        tampered[target_idx] ^= 0x01
        tampered_path.write_bytes(bytes(tampered))
        ver_tampered = _run_cli(["verify", "--signed", str(tampered_path), "--pub", str(repo_pub_path)])
        assert ver_tampered.returncode != 0, "Tampered JSON must fail CLI verify"
        _expect_verification_error(
            lambda: verify_signed_manifest(tampered_path, repo_pub_path),
            "signature",
            "tampered JSON byte",
        )
        record("negative_tampered_json_rejected")

        # 5. Negative test: 2048-bit key rejected in keygen, build, and verify (+ Ed25519 rejected)
        weak_kg = _run_cli(
            [
                "keygen",
                "--out-key",
                str(tmp / "weak.pem"),
                "--out-pub",
                str(tmp / "weak.pub"),
                "--bits",
                "2048",
            ]
        )
        assert weak_kg.returncode != 0, "2048-bit keygen must be rejected"

        weak_priv = tmp / "weak2048.pem"
        weak_pub = tmp / "weak2048.pub.pem"
        subprocess.run(
            ["openssl", "genpkey", "-algorithm", "RSA", "-pkeyopt", "rsa_keygen_bits:2048", "-out", str(weak_priv)],
            capture_output=True,
            check=True,
        )
        subprocess.run(
            ["openssl", "pkey", "-in", str(weak_priv), "-pubout", "-out", str(weak_pub)],
            capture_output=True,
            check=True,
        )
        weak_bld = _run_cli(
            [
                "build",
                "--tpk",
                str(tpk_path),
                "--tag",
                "v0.3.0",
                "--download-url",
                download_url,
                "--out-dir",
                str(tmp / "weak_out"),
                "--key",
                str(weak_priv),
            ]
        )
        assert weak_bld.returncode != 0, "2048-bit private key must be rejected by build"

        weak_sig_raw = subprocess.run(
            ["openssl", "dgst", "-sha256", "-sign", str(weak_priv)],
            input=payload_bytes,
            capture_output=True,
            check=True,
        ).stdout
        weak_signed_path = tmp / "weak2048.json.signed"
        weak_signed_path.write_bytes(base64.b64encode(weak_sig_raw) + b"\n" + payload_bytes)
        weak_ver = _run_cli(["verify", "--signed", str(weak_signed_path), "--pub", str(weak_pub)])
        assert weak_ver.returncode != 0, "2048-bit key must fail CLI verify"
        _expect_verification_error(
            lambda: verify_signed_manifest(weak_signed_path, weak_pub),
            "key",
            "2048-bit RSA key",
        )

        ed_priv = subprocess.run(
            ["openssl", "genpkey", "-algorithm", "ED25519"],
            capture_output=True,
            check=True,
        ).stdout
        ed_pub = subprocess.run(
            ["openssl", "pkey", "-pubout"],
            input=ed_priv,
            capture_output=True,
            check=True,
        ).stdout
        _expect_verification_error(
            lambda: verify_signed_manifest(signed_bytes, ed_pub),
            "key",
            "Ed25519 non-RSA key",
        )
        record("negative_weak_2048_and_non_rsa_keys_rejected")

        # 6. Negative test: >7-day stale generatedAt, future generatedAt, and rollback rejected
        stale_ts = (datetime.now(timezone.utc) - timedelta(days=8)).strftime("%Y-%m-%dT%H:%M:%SZ")
        stale_manifest = build_manifest(
            tpk_path,
            "v0.3.0",
            download_url,
            generated_at=stale_ts,
            published_at=stale_ts,
        )
        _, stale_pub_bytes, stale_signed_bytes = sign_manifest(stale_manifest, priv_key)
        stale_signed_path = tmp / "stale.json.signed"
        stale_signed_path.write_bytes(stale_signed_bytes)
        stale_ver = _run_cli(
            ["verify", "--signed", str(stale_signed_path), "--pub", str(repo_pub_path)]
        )
        assert stale_ver.returncode != 0, ">7-day stale generatedAt must fail CLI verify"
        _expect_verification_error(
            lambda: verify_signed_manifest(stale_signed_bytes, stale_pub_bytes, max_age_days=7),
            "expired",
            ">7-day stale generatedAt",
        )

        future_ts = (datetime.now(timezone.utc) + timedelta(hours=2)).strftime("%Y-%m-%dT%H:%M:%SZ")
        future_manifest = build_manifest(tpk_path, "v0.3.0", download_url, generated_at=future_ts)
        _, future_pub, future_signed = sign_manifest(future_manifest, priv_key)
        _expect_verification_error(
            lambda: verify_signed_manifest(future_signed, future_pub),
            "future",
            "future generatedAt",
        )

        _expect_verification_error(
            lambda: verify_signed_manifest(
                signed_bytes,
                repo_pub_path,
                not_before=datetime.now(timezone.utc) + timedelta(minutes=5),
            ),
            "rollback",
            "rollback not_before",
        )
        record("negative_stale_future_and_rollback_rejected")

        # 7. Negative test: non-https:// and unsafe URLs rejected
        bad_http_bld = _run_cli(
            [
                "build",
                "--tpk",
                str(tpk_path),
                "--tag",
                "v0.3.0",
                "--download-url",
                "http://example.com/HeraldReceiver-0.3.0-unsigned.tpk",
                "--out-dir",
                str(tmp / "http_out"),
                "--key",
                str(priv_key),
            ]
        )
        assert bad_http_bld.returncode != 0, "Non-HTTPS download URL must be rejected by build"

        for bad_url in (
            "http://example.com/Herald.tpk",
            "https://127.0.0.1/Herald.tpk",
            "https://127.1/Herald.tpk",
            "https://127.0.1/Herald.tpk",
            "https://0177.0.0.1/Herald.tpk",
            "https://0177.1/Herald.tpk",
            "https://0x7f.0.0.1/Herald.tpk",
            "https://0x7f.1/Herald.tpk",
            "https://2130706433/Herald.tpk",
            "https://0x7f000001/Herald.tpk",
            "https://127.0.0.0x1/Herald.tpk",
            "https://localhost/Herald.tpk",
            "https://tv.local/Herald.tpk",
            "https://nas.internal/Herald.tpk",
            "https://store.test/Herald.tpk",
            "https://store.invalid/Herald.tpk",
            "https://store.example/Herald.tpk",
            "https://store.lan/Herald.tpk",
            "https://box.home/Herald.tpk",
            "https://foo.corp/Herald.tpk",
            "https://intranet/Herald.tpk",
            "https://user:pass@example.com/Herald.tpk",
            "https://[::1]/Herald.tpk",
        ):
            bad_doc = copy.deepcopy(manifest)
            bad_doc["providers"][0]["releases"][0]["assets"][0]["browser_download_url"] = bad_url
            assert validate_repository_manifest(bad_doc), f"Expected unsafe URL {bad_url!r} to be rejected"
        record("negative_non_https_and_unsafe_urls_rejected")

        # 7b. M7 regression: failed build (expired generatedAt) MUST preserve previously published files untouched
        prev_json_bytes = repo_json_path.read_bytes()
        prev_pub_bytes = repo_pub_path.read_bytes()
        prev_signed_bytes = repo_signed_path.read_bytes()
        expired_bld = _run_cli(
            [
                "build",
                "--tpk",
                str(tpk_path),
                "--tag",
                "v0.3.1",
                "--download-url",
                download_url,
                "--out-dir",
                str(out_dir),
                "--key",
                str(priv_key),
                "--generated-at",
                stale_ts,
            ]
        )
        assert expired_bld.returncode != 0, "Expired build must fail with non-zero exit"
        assert repo_json_path.read_bytes() == prev_json_bytes, "Failed build MUST preserve previous repository.json"
        assert repo_pub_path.read_bytes() == prev_pub_bytes, "Failed build MUST preserve previous repository.pem"
        assert repo_signed_path.read_bytes() == prev_signed_bytes, "Failed build MUST preserve previous repository.json.signed"
        leftover_stage = [p.name for p in out_dir.iterdir() if p.name.startswith(".herald-repo-stage-")]
        assert not leftover_stage, f"Staging directory leaked in out_dir: {leftover_stage}"

        # 7c. M7 rollback regression: simulated failure on final os.replace restores ALL prior files (no mixed generation)
        with tempfile.TemporaryDirectory(prefix=".herald-rollback-stage-", dir=out_dir) as rb_stage_str:
            rb_stage = Path(rb_stage_str)
            new_pub = rb_stage / "repository.pem"
            new_json = rb_stage / "repository.json"
            new_signed = rb_stage / "repository.json.signed"
            new_pub.write_bytes(b"NEW-PUB-KEY-GEN-2\n")
            new_json.write_bytes(b"{\"gen\":2}\n")
            new_signed.write_bytes(b"NEW-SIG\n{\"gen\":2}\n")

            call_count = 0

            def failing_replace(src: Path, dst: Path) -> None:
                nonlocal call_count
                call_count += 1
                if call_count == 3:
                    raise OSError("Simulated disk failure on final replace")
                generate_repo.os.replace(src, dst)

            try:
                generate_repo._publish_staged_files(
                    [
                        (new_pub, repo_pub_path),
                        (new_json, repo_json_path),
                        (new_signed, repo_signed_path),
                    ],
                    rb_stage,
                    replace_fn=failing_replace,
                )
                raise AssertionError("Expected simulated os.replace failure to raise OSError")
            except OSError:
                pass

        assert repo_pub_path.read_bytes() == prev_pub_bytes, "Rollback MUST restore previous repository.pem"
        assert repo_json_path.read_bytes() == prev_json_bytes, "Rollback MUST restore previous repository.json"
        assert repo_signed_path.read_bytes() == prev_signed_bytes, "Rollback MUST restore previous repository.json.signed"
        verify_signed_manifest(repo_signed_path, repo_pub_path, expected_fingerprint=keygen_fp)

        # 7d. M7 double-failure regression: error during rollback raises RuntimeError and preserves backups outside stage_dir
        double_fail_dir = tmp / "double_fail_site"
        double_fail_dir.mkdir(parents=True, exist_ok=True)
        df_pub = double_fail_dir / "repository.pem"
        df_json = double_fail_dir / "repository.json"
        df_signed = double_fail_dir / "repository.json.signed"
        df_pub.write_bytes(prev_pub_bytes)
        df_json.write_bytes(prev_json_bytes)
        df_signed.write_bytes(prev_signed_bytes)

        with tempfile.TemporaryDirectory(prefix=".herald-df-stage-", dir=double_fail_dir) as df_stage_str:
            df_stage = Path(df_stage_str)
            s_pub = df_stage / "repository.pem"
            s_json = df_stage / "repository.json"
            s_signed = df_stage / "repository.json.signed"
            s_pub.write_bytes(b"GEN2-PUB\n")
            s_json.write_bytes(b"{\"gen\":2}\n")
            s_signed.write_bytes(b"GEN2-SIG\n{\"gen\":2}\n")

            pub_calls = 0

            def fail_third_publish(src: Path, dst: Path) -> None:
                nonlocal pub_calls
                pub_calls += 1
                if pub_calls == 3:
                    raise OSError("Simulated publish failure on 3rd file")
                generate_repo.os.replace(src, dst)

            def fail_rollback(_src: Path, _dst: Path) -> None:
                raise OSError("Simulated rollback failure")

            raised_msg = None
            try:
                generate_repo._publish_staged_files(
                    [(s_pub, df_pub), (s_json, df_json), (s_signed, df_signed)],
                    df_stage,
                    replace_fn=fail_third_publish,
                    rollback_replace_fn=fail_rollback,
                )
            except RuntimeError as exc:
                raised_msg = str(exc)

            assert raised_msg is not None and "rollback was incomplete" in raised_msg, (
                f"Double-failure rollback must raise explicit RuntimeError, got: {raised_msg!r}"
            )

        recovery_dirs = [p for p in double_fail_dir.iterdir() if p.name.startswith(".herald-repo-recovery-")]
        assert len(recovery_dirs) == 1, f"Expected durable recovery dir outside stage_dir, found: {recovery_dirs}"
        assert (recovery_dirs[0] / "repository.pem").read_bytes() == prev_pub_bytes
        assert (recovery_dirs[0] / "repository.json").read_bytes() == prev_json_bytes
        record("negative_failed_build_preserves_previous_generation")

        # 8. Additional Format v1 envelope, fingerprint, schema, and duplicate constraints
        oversized_sig = b"A" * (MAX_SIG_LINE_BYTES + 4) + b"\n" + payload_bytes
        _expect_verification_error(
            lambda: verify_signed_manifest(oversized_sig, repo_pub_path),
            "no-signature",
            "signature line > 4096 bytes",
        )

        oversized_file = signed_bytes + b" " * (MAX_SIGNED_BYTES - len(signed_bytes) + 1)
        _expect_verification_error(
            lambda: verify_signed_manifest(oversized_file, repo_pub_path),
            "size",
            "signed file > 8 MiB",
        )

        _expect_verification_error(
            lambda: verify_signed_manifest(
                signed_bytes,
                repo_pub_path,
                expected_fingerprint="0" * 64,
            ),
            "fingerprint",
            "fingerprint mismatch",
        )

        bad_sv = copy.deepcopy(manifest)
        bad_sv["schemaVersion"] = 2
        _, _, bad_sv_signed = sign_manifest(bad_sv, priv_key)
        _expect_verification_error(
            lambda: verify_signed_manifest(bad_sv_signed, repo_pub_path),
            "schema-version",
            "unsupported schemaVersion",
        )

        bad_draft = copy.deepcopy(manifest)
        bad_draft["providers"][0]["releases"][0]["draft"] = True
        assert validate_repository_manifest(bad_draft)

        bad_icon = copy.deepcopy(manifest)
        bad_icon["providers"][0]["releases"][0]["assets"][0]["icon"] = "https://herald.tbrkr.co/icon.png"
        assert validate_repository_manifest(bad_icon)

        dup_prov = copy.deepcopy(manifest)
        dup_prov["providers"].append(copy.deepcopy(manifest["providers"][0]))
        dup_errors = validate_repository_manifest(dup_prov)
        assert any("[duplicate]" in e for e in dup_errors), f"Expected duplicate provider error: {dup_errors}"

        dup_pkg = copy.deepcopy(manifest)
        second = copy.deepcopy(manifest["providers"][0])
        second["id"] = "herald-alt"
        dup_pkg["providers"].append(second)
        dup_pkg_errors = validate_repository_manifest(dup_pkg)
        assert any("[duplicate]" in e for e in dup_pkg_errors), f"Expected duplicate package error: {dup_pkg_errors}"
        record("negative_envelope_schema_fingerprint_and_duplicates_rejected")

    if verbose:
        print(f"ALL {len(passed)} APPS2SAMSUNG VALIDATION CHECKS PASSED")
    return True


def main() -> int:
    try:
        run_tests(verbose=True)
        return 0
    except AssertionError as exc:
        print(f"FAIL: {exc}", file=sys.stderr)
        return 1


if __name__ == "__main__":
    raise SystemExit(main())
