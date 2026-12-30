#!/usr/bin/env python3
"""Verify Herald Anywhere pass-signing key constants match byte for byte across platforms.

Canonical source: app/src/co/tbrkr/herald/AwayKeys.java.
A platform (Samsung Tizen, LG webOS) counts as present as soon as any of its
away core files exists; once present, its key file is required and every key and
host constant must match AwayKeys.java byte for byte.

Usage:
  python3 tests/away/check_keys_same.py [--root <repo_root>]
"""
from __future__ import annotations

import argparse
import base64
import pathlib
import re
import sys

# Expected ASN.1 SubjectPublicKeyInfo header for uncompressed ECDSA P-256 public key (26 bytes + 65 bytes = 91 bytes).
P256_SPKI_PREFIX = bytes.fromhex("3059301306072a8648ce3d020106082a8648ce3d03010703420004")

def _pascal_case(name: str) -> str:
    return "".join(part.capitalize() for part in name.split("_"))


CONSTANT_NAMES = (
    "PROD_HOST",
    "STAGING_HOST",
    "PROD_KEY_1_SPKI",
    "PROD_KEY_2_SPKI",
    "STAGING_KEY_1_SPKI",
)
CONSTANT_ALIASES: dict[str, tuple[str, ...]] = {
    name: (name, _pascal_case(name)) for name in CONSTANT_NAMES
}
SPKI_KEYS = ("PROD_KEY_1_SPKI", "PROD_KEY_2_SPKI", "STAGING_KEY_1_SPKI")


def strip_c_comments(source: str) -> str:
    """Remove // and /* */ comments while preserving string literals."""
    out: list[str] = []
    i = 0
    n = len(source)
    in_quote: str | None = None
    while i < n:
        ch = source[i]
        if in_quote is not None:
            out.append(ch)
            if ch == "\\" and i + 1 < n:
                out.append(source[i + 1])
                i += 2
                continue
            if ch == in_quote:
                in_quote = None
            i += 1
            continue
        if ch in ('"', "'"):
            in_quote = ch
            out.append(ch)
            i += 1
            continue
        if ch == "/" and i + 1 < n and source[i + 1] == "/":
            i += 2
            while i < n and source[i] != "\n":
                i += 1
            continue
        if ch == "/" and i + 1 < n and source[i + 1] == "*":
            i += 2
            while i + 1 < n and not (source[i] == "*" and source[i + 1] == "/"):
                if source[i] == "\n":
                    out.append("\n")
                i += 1
            i += 2
            continue
        out.append(ch)
        i += 1
    return "".join(out)


def _decode_string_expr(expr: str) -> str | None:
    """Parse one or more string literals concatenated with '+'."""
    tokens = re.findall(r'@?"(?:\\.|[^"\\])*"|\'(?:\\.|[^\'\\])*\'|\+|\S+', expr)
    if not tokens:
        return None
    parts: list[str] = []
    expect_str = True
    for tok in tokens:
        if expect_str:
            if tok.startswith('@"') and tok.endswith('"'):
                parts.append(tok[2:-1].replace('""', '"'))
            elif (tok.startswith('"') and tok.endswith('"')) or (tok.startswith("'") and tok.endswith("'")):
                inner = tok[1:-1]
                inner = inner.replace(r"\"", '"').replace(r"\'", "'").replace(r"\\", "\\")
                parts.append(inner)
            else:
                return None
            expect_str = False
        else:
            if tok != "+":
                return None
            expect_str = True
    if expect_str:
        return None
    return "".join(parts)


def extract_constants(source: str, lang: str) -> tuple[dict[str, str], list[str]]:
    clean = strip_c_comments(source)
    found: dict[str, str] = {}
    errors: list[str] = []

    for canonical, aliases in CONSTANT_ALIASES.items():
        alias_pat = "|".join(re.escape(a) for a in aliases)
        if lang == "java":
            pat = re.compile(
                rf"\bfinal\s+String\s+(?:{alias_pat})\s*=\s*([^;]+);",
                re.MULTILINE,
            )
        elif lang == "csharp":
            pat = re.compile(
                rf"\b(?:const|readonly)\s+string\s+(?:{alias_pat})\s*=\s*([^;]+);",
                re.MULTILINE,
            )
        elif lang == "js":
            pat = re.compile(
                rf"(?:\b(?:const|var|let)\s+(?:{alias_pat})\s*=\s*|\b(?:{alias_pat})\s*:\s*)"
                rf"((?:\"(?:\\.|[^\"\\])*\"|'(?:\\.|[^'\\])*')(?:\s*\+\s*(?:\"(?:\\.|[^\"\\])*\"|'(?:\\.|[^'\\])*'))*)",
                re.MULTILINE,
            )
        else:
            raise ValueError(f"unsupported lang: {lang}")

        matches = list(pat.finditer(clean))
        if not matches:
            errors.append(f"missing constant {canonical}")
            continue
        if len(matches) > 1:
            errors.append(f"duplicate definition of {canonical}")
            continue
        val = _decode_string_expr(matches[0].group(1).strip())
        if val is None:
            errors.append(f"could not parse literal for {canonical}")
            continue
        found[canonical] = val

    return found, errors


def validate_reference(ref: dict[str, str]) -> list[str]:
    errors: list[str] = []
    seen_keys: set[bytes] = set()
    for k in SPKI_KEYS:
        val = ref.get(k, "")
        try:
            der = base64.b64decode(val, validate=True)
        except Exception as exc:
            errors.append(f"reference {k} is not valid base64: {exc}")
            continue
        if base64.b64encode(der).decode("ascii") != val:
            errors.append(f"reference {k} is not canonical base64")
        if len(der) != 91 or not der.startswith(P256_SPKI_PREFIX):
            errors.append(f"reference {k} is not a 91-byte P-256 SPKI DER key")
        if der in seen_keys:
            errors.append(f"reference {k} duplicates another built-in key")
        seen_keys.add(der)
    prod_host = ref.get("PROD_HOST", "")
    staging_host = ref.get("STAGING_HOST", "")
    if not prod_host or not staging_host or prod_host == staging_host:
        errors.append("reference PROD_HOST and STAGING_HOST must be distinct non-empty hostnames")
    return errors


def platform_away_files(root: pathlib.Path) -> dict[str, list[pathlib.Path]]:
    tizen_core = root / "tizen" / "receiver" / "core"
    tizen_files: list[pathlib.Path] = []
    if tizen_core.is_dir():
        for p in sorted(tizen_core.iterdir()):
            if p.is_file() and (
                (p.name.startswith("Away") and p.suffix == ".cs") or p.name == "OpenSslAesGcm.cs"
            ):
                tizen_files.append(p)

    webos_core = root / "webos" / "receiver" / "core"
    webos_files: list[pathlib.Path] = []
    if webos_core.is_dir():
        for p in sorted(webos_core.iterdir()):
            if p.is_file() and p.name.startswith("away_") and p.suffix == ".js":
                webos_files.append(p)

    return {"samsung": tizen_files, "lg": webos_files}


def check_keys(root: pathlib.Path) -> tuple[bool, list[str], list[str]]:
    errors: list[str] = []
    checked: list[str] = []

    java_path = root / "app/src/co/tbrkr/herald/AwayKeys.java"
    if not java_path.is_file():
        return False, [], [f"missing canonical key file: {java_path}"]

    ref, ref_errs = extract_constants(java_path.read_text(encoding="utf-8"), "java")
    errors.extend(f"AwayKeys.java: {e}" for e in ref_errs)
    if not ref_errs:
        errors.extend(validate_reference(ref))
    checked.append("android (AwayKeys.java)")
    if errors:
        return False, checked, errors

    present = platform_away_files(root)
    targets = [
        ("samsung", present["samsung"], root / "tizen" / "receiver" / "core" / "AwayKeys.cs", "csharp"),
        ("lg", present["lg"], root / "webos" / "receiver" / "core" / "away_keys.js", "js"),
    ]

    for platform, files, key_path, lang in targets:
        if not files:
            continue
        if not key_path.is_file():
            names = ", ".join(p.name for p in files)
            errors.append(f"{platform}: away core files exist ({names}) but required key file is missing: {key_path.relative_to(root)}")
            continue
        vals, parse_errs = extract_constants(key_path.read_text(encoding="utf-8"), lang)
        errors.extend(f"{key_path.name}: {e}" for e in parse_errs)
        for name, expected in ref.items():
            if name not in vals:
                continue
            if vals[name].encode("utf-8") != expected.encode("utf-8"):
                errors.append(f"{key_path.name}: {name} differs from AwayKeys.java")
        checked.append(f"{platform} ({key_path.name})")

    return len(errors) == 0, checked, errors


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="Check Herald Anywhere key constants across platforms.")
    parser.add_argument(
        "--root",
        type=pathlib.Path,
        default=pathlib.Path(__file__).resolve().parents[2],
        help="Repository root directory",
    )
    args = parser.parse_args(argv)
    ok, checked, errors = check_keys(args.root)
    if ok:
        print(f"PASS keys identical across: {', '.join(checked)}")
        return 0
    print("FAIL key check:")
    for err in errors:
        print(f"  - {err}")
    return 1


if __name__ == "__main__":
    sys.exit(main())
