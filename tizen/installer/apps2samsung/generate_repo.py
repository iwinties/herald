#!/usr/bin/env python3
"""Apps2Samsung Independent Repository Format v1 generator, signer, and verifier.

Clean-room Python 3 stdlib + OpenSSL CLI implementation of the Apps2Samsung
Independent Repository Format v1 specification (`spec/repository.schema.json`
and `docs/repositories.md`) for Herald Samsung Tizen packages.

Zero third-party pip packages. Zero secrets stored in source control.
"""

from __future__ import annotations

import argparse
import base64
from datetime import datetime, timedelta, timezone
import hashlib
import hmac
import ipaddress
import json
import os
from pathlib import Path
import re
import secrets
import shutil
import subprocess
import sys
import tempfile
from typing import Any
from urllib.parse import urlsplit
from xml.etree import ElementTree as ET
import zipfile

SCHEMA_VERSION = 1
MIN_RSA_BITS = 3072
DEFAULT_RSA_BITS = 4096
MAX_RSA_BITS = 16384
MAX_SIGNED_BYTES = 8 * 1024 * 1024  # 8 MiB
MAX_SIG_LINE_BYTES = 4096
MAX_ASSET_BYTES = 536_870_912  # 512 MiB
MAX_ZIP_ENTRIES = 4096
MAX_MANIFEST_XML_BYTES = 1 * 1024 * 1024  # 1 MiB
MAX_FUTURE_SKEW = timedelta(hours=1)
DEFAULT_MAX_AGE_DAYS = 7

DEFAULT_REPO_ID = "co.tbrkr.herald.tizen"
DEFAULT_REPO_NAME = "Herald for Samsung Tizen"
DEFAULT_MAINTAINER = "Herald Maintainers"
DEFAULT_REPO_DESCRIPTION = (
    "Official signed Apps2Samsung and TV-Store repository for Herald "
    "on Samsung Tizen 9.0+ TVs."
)
DEFAULT_HOMEPAGE = "https://herald.tbrkr.co"
DEFAULT_PROVIDER_ID = "herald"
DEFAULT_CATEGORY = "home"
DEFAULT_RELEASES_API_URL = "https://api.github.com/repos/iwinties/herald/releases"
DEFAULT_APP_DESCRIPTION = (
    "Local smart-home notifications, live cameras, Quick Controls, and "
    "Home Assistant/Companion alerts overlay for Samsung Tizen 9.0+ TVs."
)

TIZEN_PACKAGES_NS = "{http://tizen.org/ns/packages}"
# DER encoding of OBJECT IDENTIFIER 1.2.840.113549.1.1.1 (rsaEncryption)
RSA_ENCRYPTION_OID_VALUE = bytes.fromhex("2a864886f70d010101")

RE_REPO_ID = re.compile(
    r"[a-z0-9]+(?:-[a-z0-9]+)*(?:\.[a-z0-9]+(?:-[a-z0-9]+)*)+"
)
RE_LINE = re.compile(r"[^\n\r|]+")
RE_DISPLAY_NAME = re.compile(r"[^\n\r|]*")
RE_HTTPS_URL = re.compile(r"https://[^\s/@:]+(?::\d+)?(?:/[^\s]*)?")
RE_SHA256_DIGEST = re.compile(r"sha256:[0-9a-f]{64}")
RE_HEX_64 = re.compile(r"[0-9a-f]{64}")
RE_ISO_DATETIME = re.compile(
    r"\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(?:\.\d+)?(?:Z|[+-]\d{2}:\d{2})"
)
RE_PROVIDER_ID = re.compile(r"[A-Za-z0-9][A-Za-z0-9_.-]{0,63}")
RE_CATEGORY = re.compile(r"[a-z0-9][a-z0-9_-]{0,31}")
RE_ASSET_NAME = re.compile(r"[^/\\]+\.(?:wgt|tpk)")
RE_REQUIRED_VERSION = re.compile(r"\d+(?:\.\d+)*")

VALID_REPO_FLAGS = frozenset({"root", "closed-source", "self-updating"})
VALID_CERT_LEVELS = frozenset({"public", "partner"})


class RepoVerificationError(ValueError):
    """Raised when a signed repository, key, or manifest fails validation."""

    def __init__(self, reason: str, message: str) -> None:
        self.reason = reason
        self.message = message
        super().__init__(f"[{reason}] {message}")


def _is_strict_int(value: Any) -> bool:
    return isinstance(value, int) and not isinstance(value, bool)


def _utc_now_iso() -> str:
    return datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")


def _parse_iso_datetime(raw: str) -> datetime:
    if not isinstance(raw, str) or not RE_ISO_DATETIME.fullmatch(raw):
        raise ValueError(f"Invalid ISO-8601 date-time with timezone: {raw!r}")
    normalized = raw[:-1] + "+00:00" if raw.endswith("Z") else raw
    parsed = datetime.fromisoformat(normalized)
    if parsed.tzinfo is None:
        raise ValueError(f"Timestamp is missing timezone offset: {raw!r}")
    return parsed.astimezone(timezone.utc)


def _run_openssl(args: list[str], *, input_bytes: bytes | None = None) -> bytes:
    try:
        proc = subprocess.run(
            ["openssl", *args],
            input=input_bytes,
            capture_output=True,
            check=False,
        )
    except FileNotFoundError as exc:
        raise RuntimeError("openssl CLI is required on PATH") from exc
    if proc.returncode != 0:
        err = proc.stderr.decode("utf-8", errors="replace").strip()
        raise RuntimeError(
            f"openssl {' '.join(args[:3])} failed (exit {proc.returncode}): {err}"
        )
    return proc.stdout


def _read_pem_bytes(source: Path | str | bytes) -> bytes:
    if isinstance(source, (bytes, bytearray)):
        return bytes(source)
    if isinstance(source, Path):
        return source.read_bytes()
    if isinstance(source, str):
        if "-----BEGIN " in source:
            return source.encode("utf-8")
        return Path(source).read_bytes()
    raise TypeError(f"Unsupported PEM input type: {type(source).__name__}")


def _read_der_tlv(buf: bytes, offset: int) -> tuple[int, bytes, int]:
    if offset >= len(buf):
        raise ValueError("Unexpected end of DER input")
    tag = buf[offset]
    offset += 1
    if offset >= len(buf):
        raise ValueError("Truncated DER length")
    first = buf[offset]
    offset += 1
    if first < 0x80:
        length = first
    elif first == 0x80:
        raise ValueError("Indefinite DER length is not permitted")
    else:
        num_octets = first & 0x7F
        if num_octets > 4 or offset + num_octets > len(buf):
            raise ValueError("Invalid DER length encoding")
        length_bytes = buf[offset : offset + num_octets]
        if length_bytes[0] == 0:
            raise ValueError("Non-canonical DER length encoding")
        length = int.from_bytes(length_bytes, "big")
        if length < 0x80:
            raise ValueError("Non-minimal DER length encoding")
        offset += num_octets
    end = offset + length
    if end > len(buf):
        raise ValueError("DER value exceeds buffer length")
    return tag, buf[offset:end], end


def _parse_spki_rsa_bits(spki_der: bytes) -> int:
    """Parse DER SubjectPublicKeyInfo and return RSA modulus bit length."""
    try:
        tag, spki_body, end = _read_der_tlv(spki_der, 0)
        if tag != 0x30 or end != len(spki_der):
            raise ValueError("SubjectPublicKeyInfo is not a single DER SEQUENCE")

        alg_tag, alg_body, pos = _read_der_tlv(spki_body, 0)
        if alg_tag != 0x30:
            raise ValueError("AlgorithmIdentifier is not a DER SEQUENCE")

        oid_tag, oid_val, alg_pos = _read_der_tlv(alg_body, 0)
        if oid_tag != 0x06 or oid_val != RSA_ENCRYPTION_OID_VALUE:
            raise RepoVerificationError(
                "key",
                "Public key algorithm must be RSA (rsaEncryption 1.2.840.113549.1.1.1)",
            )
        if alg_pos < len(alg_body):
            null_tag, null_val, alg_pos = _read_der_tlv(alg_body, alg_pos)
            if null_tag != 0x05 or null_val != b"" or alg_pos != len(alg_body):
                raise ValueError("Invalid AlgorithmIdentifier parameters for RSA")

        bitstr_tag, bitstr_val, pos = _read_der_tlv(spki_body, pos)
        if bitstr_tag != 0x03 or pos != len(spki_body):
            raise ValueError("subjectPublicKey is not a DER BIT STRING")
        if len(bitstr_val) < 2 or bitstr_val[0] != 0x00:
            raise ValueError("Invalid BIT STRING unused-bits prefix")

        rsa_der = bitstr_val[1:]
        rsa_tag, rsa_body, rsa_end = _read_der_tlv(rsa_der, 0)
        if rsa_tag != 0x30 or rsa_end != len(rsa_der):
            raise ValueError("RSAPublicKey is not a DER SEQUENCE")

        mod_tag, mod_bytes, rsa_pos = _read_der_tlv(rsa_body, 0)
        exp_tag, exp_bytes, rsa_pos = _read_der_tlv(rsa_body, rsa_pos)
        if mod_tag != 0x02 or exp_tag != 0x02 or rsa_pos != len(rsa_body):
            raise ValueError("RSAPublicKey must contain modulus and publicExponent INTEGERs")
        if not mod_bytes or (mod_bytes[0] & 0x80) != 0:
            raise ValueError("RSA modulus must be a positive INTEGER")
        if not exp_bytes or (exp_bytes[0] & 0x80) != 0:
            raise ValueError("RSA public exponent must be a positive INTEGER")

        modulus = int.from_bytes(mod_bytes, "big")
        exponent = int.from_bytes(exp_bytes, "big")
        if modulus <= 0 or exponent < 3 or (exponent % 2) == 0:
            raise ValueError("Invalid RSA modulus or public exponent")
        return modulus.bit_length()
    except RepoVerificationError:
        raise
    except ValueError as exc:
        raise RepoVerificationError("key", f"Malformed SPKI RSA public key: {exc}") from exc


def _public_key_spki_der(pub_pem: Path | str | bytes) -> bytes:
    pem_bytes = _read_pem_bytes(pub_pem)
    try:
        return _run_openssl(["pkey", "-pubin", "-outform", "DER"], input_bytes=pem_bytes)
    except RuntimeError as exc:
        raise RepoVerificationError("key", f"Unable to parse public key PEM: {exc}") from exc


def spki_fingerprint_sha256(pub_pem: Path | str | bytes) -> str:
    """Return 64-char lowercase hex SHA-256 of the DER SubjectPublicKeyInfo."""
    der = _public_key_spki_der(pub_pem)
    return hashlib.sha256(der).hexdigest()


def inspect_rsa_public_key(pub_pem: Path | str | bytes) -> tuple[int, str]:
    """Validate an RSA >= 3072-bit public key and return (bits, sha256_fingerprint)."""
    der = _public_key_spki_der(pub_pem)
    bits = _parse_spki_rsa_bits(der)
    if bits < MIN_RSA_BITS:
        raise RepoVerificationError(
            "key",
            f"RSA public key is {bits} bits; Format v1 requires at least {MIN_RSA_BITS} bits",
        )
    return bits, hashlib.sha256(der).hexdigest()


def _write_atomic(path: Path, data: bytes, mode: int) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    fd, tmp_name = tempfile.mkstemp(prefix=f".{path.name}.", dir=str(path.parent))
    tmp_path = Path(tmp_name)
    try:
        os.chmod(fd, mode)
        with os.fdopen(fd, "wb") as handle:
            handle.write(data)
            handle.flush()
            os.fsync(handle.fileno())
        os.chmod(tmp_path, mode)
        os.replace(tmp_path, path)
    except BaseException:
        try:
            tmp_path.unlink(missing_ok=True)
        except OSError:
            pass
        raise


def generate_keypair(out_key: Path, out_pub: Path, bits: int = DEFAULT_RSA_BITS) -> str:
    """Generate an RSA (>= 3072-bit) private key (0600) and SPKI public key."""
    if not _is_strict_int(bits) or bits < MIN_RSA_BITS or bits > MAX_RSA_BITS:
        raise ValueError(
            f"RSA key size must be between {MIN_RSA_BITS} and {MAX_RSA_BITS} bits "
            f"(got {bits!r}); TV-Store Format v1 requires >= {MIN_RSA_BITS} bits"
        )
    priv_pem = _run_openssl(
        ["genpkey", "-algorithm", "RSA", "-pkeyopt", f"rsa_keygen_bits:{bits}"]
    )
    pub_pem = _run_openssl(["pkey", "-pubout"], input_bytes=priv_pem)
    actual_bits, fingerprint = inspect_rsa_public_key(pub_pem)
    if actual_bits < MIN_RSA_BITS:
        raise RuntimeError(f"Generated RSA key too small: {actual_bits} bits")
    _write_atomic(out_key, priv_pem, 0o600)
    _write_atomic(out_pub, pub_pem, 0o644)
    return fingerprint


RESERVED_NON_PUBLIC_TLDS = frozenset(
    {
        "localhost",
        "local",
        "localdomain",
        "internal",
        "home",
        "arpa",
        "lan",
        "corp",
        "mail",
        "test",
        "example",
        "invalid",
        "intranet",
        "private",
        "localnet",
        "onion",
        "alt",
    }
)


def _is_whatwg_ipv4_number(label: str) -> bool:
    """Return True if label parses as a WHATWG URL IPv4 numeric component (dec, oct, hex)."""
    return bool(re.fullmatch(r"(?:0[xX][0-9a-fA-F]+|\d+)", label))


def _validate_https_url(url: Any, field: str) -> list[tuple[str, str]]:
    """Validate an HTTPS URL against repository.schema.json and docs/repositories.md."""
    if not isinstance(url, str):
        return [("schema", f"{field} must be a string")]
    if len(url) > 2048:
        return [("schema", f"{field} exceeds maximum length 2048")]
    if not RE_HTTPS_URL.fullmatch(url):
        if url.startswith("http://"):
            return [("schema", f"{field} must use https:// (got {url!r})")]
        parsed_raw = urlsplit(url)
        if parsed_raw.username is not None or parsed_raw.password is not None:
            return [("url", f"{field} must not contain credentials")]
        return [("schema", f"{field} is not a valid HTTPS URL: {url!r}")]

    parsed = urlsplit(url)
    if parsed.scheme != "https":
        return [("schema", f"{field} must use https://")]
    if parsed.username is not None or parsed.password is not None:
        return [("url", f"{field} must not contain username or password")]
    try:
        port = parsed.port
    except ValueError:
        return [("schema", f"{field} has invalid port")]
    if port is not None and not (1 <= port <= 65535):
        return [("schema", f"{field} port out of range: {port}")]

    raw_host = (parsed.hostname or "").lower()
    if not raw_host:
        return [("url", f"{field} is missing a hostname")]
    if raw_host.endswith(".."):
        return [("url", f"{field} has invalid empty hostname label ({raw_host})")]
    host = raw_host[:-1] if raw_host.endswith(".") else raw_host
    if not host:
        return [("url", f"{field} is missing a hostname")]
    if (
        host == "localhost"
        or host.endswith(".localhost")
        or host.endswith(".local")
        or host.endswith(".internal")
        or host == "home.arpa"
        or host.endswith(".home.arpa")
    ):
        return [("url", f"{field} must not point to localhost or local/private domains ({host})")]
    try:
        ipaddress.ip_address(host)
        return [("url", f"{field} must not point to a literal IP address ({host})")]
    except ValueError:
        pass

    labels = host.split(".")
    if any(not lbl for lbl in labels):
        return [("url", f"{field} has empty hostname label ({host})")]
    # Reject single-label hosts and any WHATWG/Node-URL numeric or abbreviated IPv4 host
    # (e.g. 127.1, 127.0.1, 0177.0.0.1, 0x7f.1, 2130706433, 0x7f000001).
    if len(labels) < 2:
        return [("url", f"{field} must use a public fully-qualified domain name ({host})")]
    if _is_whatwg_ipv4_number(labels[-1]) or all(_is_whatwg_ipv4_number(lbl) for lbl in labels):
        return [("url", f"{field} must not use a numeric or abbreviated IP host ({host})")]
    if labels[-1] in RESERVED_NON_PUBLIC_TLDS:
        return [("url", f"{field} must not use a reserved or non-public TLD (.{labels[-1]})")]
    if not re.fullmatch(r"(?:[a-z]{2,63}|xn--[a-z0-9-]{1,59})", labels[-1]):
        return [("url", f"{field} must end in a valid DNS TLD ({host})")]
    return []


def _validate_line(value: Any, field: str, max_length: int) -> list[tuple[str, str]]:
    if not isinstance(value, str) or len(value) < 1:
        return [("schema", f"{field} must be a non-empty string")]
    if len(value) > max_length:
        return [("schema", f"{field} exceeds maximum length {max_length}")]
    if not RE_LINE.fullmatch(value):
        return [("schema", f"{field} must be a single line without '|' or line breaks")]
    return []


def _validate_asset(asset: Any, prefix: str) -> list[tuple[str, str]]:
    issues: list[tuple[str, str]] = []
    if not isinstance(asset, dict):
        return [("schema", f"{prefix} must be an object")]

    for req in ("name", "browser_download_url", "size", "digest"):
        if req not in asset:
            issues.append(("schema", f"{prefix}.{req} is required"))

    if "name" in asset:
        name = asset["name"]
        if (
            not isinstance(name, str)
            or len(name) > 200
            or not RE_ASSET_NAME.fullmatch(name)
        ):
            issues.append(
                ("schema", f"{prefix}.name must end in .tpk or .wgt without slashes")
            )

    if "browser_download_url" in asset:
        issues.extend(
            _validate_https_url(
                asset["browser_download_url"], f"{prefix}.browser_download_url"
            )
        )

    if "size" in asset:
        size = asset["size"]
        if not _is_strict_int(size) or not (1 <= size <= MAX_ASSET_BYTES):
            issues.append(
                ("schema", f"{prefix}.size must be an integer in 1..{MAX_ASSET_BYTES}")
            )

    if "digest" in asset:
        digest = asset["digest"]
        if not isinstance(digest, str) or not RE_SHA256_DIGEST.fullmatch(digest):
            issues.append(("schema", f"{prefix}.digest must match sha256:<64hex>"))

    for key, max_len in (
        ("package_version", 64),
        ("app_id", 128),
        ("package_id", 128),
    ):
        if key in asset:
            val = asset[key]
            if not isinstance(val, str) or len(val) > max_len:
                issues.append(
                    ("schema", f"{prefix}.{key} must be a string <= {max_len} chars")
                )

    if "required_version" in asset:
        rv = asset["required_version"]
        if not isinstance(rv, str) or not RE_REQUIRED_VERSION.fullmatch(rv):
            issues.append(
                ("schema", f"{prefix}.required_version must match ^\\d+(?:\\.\\d+)*$")
            )

    has_icon = "icon" in asset
    has_icon_digest = "icon_digest" in asset
    if has_icon != has_icon_digest:
        issues.append(
            ("schema", f"{prefix}.icon and {prefix}.icon_digest must be provided together")
        )
    if has_icon:
        issues.extend(_validate_https_url(asset["icon"], f"{prefix}.icon"))
    if has_icon_digest:
        idig = asset["icon_digest"]
        if not isinstance(idig, str) or not RE_SHA256_DIGEST.fullmatch(idig):
            issues.append(("schema", f"{prefix}.icon_digest must match sha256:<64hex>"))

    return issues


def _validate_release(release: Any, prefix: str) -> list[tuple[str, str]]:
    issues: list[tuple[str, str]] = []
    if not isinstance(release, dict):
        return [("schema", f"{prefix} must be an object")]

    for req in ("tag_name", "assets"):
        if req not in release:
            issues.append(("schema", f"{prefix}.{req} is required"))

    if "url" in release:
        issues.extend(_validate_https_url(release["url"], f"{prefix}.url"))

    if "name" in release:
        if not isinstance(release["name"], str) or len(release["name"]) > 200:
            issues.append(("schema", f"{prefix}.name must be a string <= 200 chars"))

    if "tag_name" in release:
        tag = release["tag_name"]
        if not isinstance(tag, str) or not (1 <= len(tag) <= 200):
            issues.append(("schema", f"{prefix}.tag_name must be a string (1..200 chars)"))

    if "published_at" in release:
        try:
            _parse_iso_datetime(release["published_at"])
        except ValueError as exc:
            issues.append(("schema", f"{prefix}.published_at: {exc}"))

    if "draft" in release:
        if type(release["draft"]) is not bool or release["draft"] is not False:
            issues.append(("schema", f"{prefix}.draft must be false"))

    if "assets" in release:
        assets = release["assets"]
        if not isinstance(assets, list) or not (1 <= len(assets) <= 50):
            issues.append(("schema", f"{prefix}.assets must contain 1..50 items"))
        else:
            for idx, asset in enumerate(assets):
                issues.extend(_validate_asset(asset, f"{prefix}.assets[{idx}]"))

    return issues


def validate_repository_manifest_issues(
    manifest: Any,
    *,
    now: datetime | None = None,
    max_age_days: int = DEFAULT_MAX_AGE_DAYS,
    not_before: datetime | None = None,
    check_freshness: bool = True,
) -> list[tuple[str, str]]:
    """Validate a Format v1 repository manifest, returning (reason, message) tuples."""
    if not isinstance(manifest, dict):
        return [("schema", "Manifest root must be a JSON object")]

    issues: list[tuple[str, str]] = []

    if "schemaVersion" not in manifest:
        issues.append(("schema-version", "schemaVersion is required"))
    elif not _is_strict_int(manifest["schemaVersion"]) or manifest["schemaVersion"] != SCHEMA_VERSION:
        issues.append(
            (
                "schema-version",
                f"Unsupported schemaVersion {manifest['schemaVersion']!r}; expected {SCHEMA_VERSION}",
            )
        )

    for req in ("repository", "generatedAt", "providers"):
        if req not in manifest:
            issues.append(("schema", f"Missing required top-level field {req!r}"))

    repo = manifest.get("repository")
    if repo is not None:
        if not isinstance(repo, dict):
            issues.append(("schema", "repository must be an object"))
        else:
            for req in ("id", "name", "maintainer"):
                if req not in repo:
                    issues.append(("schema", f"repository.{req} is required"))
            if "id" in repo:
                rid = repo["id"]
                if (
                    not isinstance(rid, str)
                    or len(rid) > 128
                    or not RE_REPO_ID.fullmatch(rid)
                ):
                    issues.append(
                        (
                            "schema",
                            "repository.id must be a lowercase reverse-DNS identifier (<= 128 chars)",
                        )
                    )
            if "name" in repo:
                issues.extend(_validate_line(repo["name"], "repository.name", 80))
            if "maintainer" in repo:
                issues.extend(
                    _validate_line(repo["maintainer"], "repository.maintainer", 80)
                )
            if "description" in repo:
                issues.extend(
                    _validate_line(repo["description"], "repository.description", 300)
                )
            if "homepage" in repo:
                issues.extend(_validate_https_url(repo["homepage"], "repository.homepage"))

    if "generatedAt" in manifest:
        try:
            gen_dt = _parse_iso_datetime(manifest["generatedAt"])
        except ValueError as exc:
            issues.append(("schema", f"generatedAt: {exc}"))
        else:
            if check_freshness:
                ref_now = (
                    now.astimezone(timezone.utc)
                    if now is not None
                    else datetime.now(timezone.utc)
                )
                if gen_dt > ref_now + MAX_FUTURE_SKEW:
                    issues.append(
                        (
                            "future",
                            f"generatedAt ({manifest['generatedAt']}) is more than 1 hour in the future",
                        )
                    )
                if ref_now - gen_dt > timedelta(days=max_age_days):
                    issues.append(
                        (
                            "expired",
                            f"generatedAt ({manifest['generatedAt']}) is older than {max_age_days} days",
                        )
                    )
                if not_before is not None:
                    nb_utc = not_before.astimezone(timezone.utc)
                    if gen_dt < nb_utc:
                        issues.append(
                            (
                                "rollback",
                                f"generatedAt ({manifest['generatedAt']}) predates last accepted timestamp",
                            )
                        )

    providers = manifest.get("providers")
    if providers is not None:
        if not isinstance(providers, list) or not (1 <= len(providers) <= 500):
            issues.append(("schema", "providers must be an array of 1..500 entries"))
        else:
            seen_provider_ids: set[str] = set()
            seen_pkg_versions: dict[tuple[str, str], str] = {}
            for p_idx, prov in enumerate(providers):
                prefix = f"providers[{p_idx}]"
                if not isinstance(prov, dict):
                    issues.append(("schema", f"{prefix} must be an object"))
                    continue
                for req in ("id", "category", "url", "releases"):
                    if req not in prov:
                        issues.append(("schema", f"{prefix}.{req} is required"))

                pid = prov.get("id")
                if pid is not None:
                    if not isinstance(pid, str) or not RE_PROVIDER_ID.fullmatch(pid):
                        issues.append(
                            ("schema", f"{prefix}.id must match ^[A-Za-z0-9][A-Za-z0-9_.-]{{0,63}}$")
                        )
                    elif pid in seen_provider_ids:
                        issues.append(("duplicate", f"Duplicate provider id {pid!r}"))
                    else:
                        seen_provider_ids.add(pid)

                if "category" in prov:
                    cat = prov["category"]
                    if not isinstance(cat, str) or not RE_CATEGORY.fullmatch(cat):
                        issues.append(
                            ("schema", f"{prefix}.category must match ^[a-z0-9][a-z0-9_-]{{0,31}}$")
                        )

                if "url" in prov:
                    issues.extend(_validate_https_url(prov["url"], f"{prefix}.url"))

                if "displayName" in prov:
                    dn = prov["displayName"]
                    if (
                        not isinstance(dn, str)
                        or len(dn) > 80
                        or not RE_DISPLAY_NAME.fullmatch(dn)
                    ):
                        issues.append(
                            ("schema", f"{prefix}.displayName must be <= 80 chars with no '|' or newlines")
                        )

                if "prefix" in prov:
                    if not isinstance(prov["prefix"], str) or len(prov["prefix"]) > 80:
                        issues.append(("schema", f"{prefix}.prefix must be a string <= 80 chars"))

                if "take" in prov:
                    take = prov["take"]
                    if not _is_strict_int(take) or not (1 <= take <= 20):
                        issues.append(("schema", f"{prefix}.take must be an integer in 1..20"))

                if "buildInfo" in prov:
                    bi = prov["buildInfo"]
                    if not isinstance(bi, dict):
                        issues.append(("schema", f"{prefix}.buildInfo must be an object"))
                    else:
                        if "name" in bi:
                            issues.extend(_validate_line(bi["name"], f"{prefix}.buildInfo.name", 80))
                        if "description" in bi:
                            issues.extend(
                                _validate_line(bi["description"], f"{prefix}.buildInfo.description", 300)
                            )
                        if "previewImage" in bi:
                            issues.extend(
                                _validate_https_url(
                                    bi["previewImage"], f"{prefix}.buildInfo.previewImage"
                                )
                            )

                if "source_url" in prov:
                    issues.extend(
                        _validate_https_url(prov["source_url"], f"{prefix}.source_url")
                    )

                if "adult" in prov and type(prov["adult"]) is not bool:
                    issues.append(("schema", f"{prefix}.adult must be a boolean"))

                if "flags" in prov:
                    flags = prov["flags"]
                    if not isinstance(flags, list):
                        issues.append(("schema", f"{prefix}.flags must be an array"))
                    else:
                        if len(flags) != len(set(flags)):
                            issues.append(("schema", f"{prefix}.flags items must be unique"))
                        for flag in flags:
                            if not isinstance(flag, str) or flag not in VALID_REPO_FLAGS:
                                issues.append(
                                    (
                                        "schema",
                                        f"{prefix}.flags contains invalid flag {flag!r}",
                                    )
                                )

                if "cert_level" in prov:
                    cl = prov["cert_level"]
                    if not isinstance(cl, str) or cl not in VALID_CERT_LEVELS:
                        issues.append(
                            ("schema", f"{prefix}.cert_level must be 'public' or 'partner'")
                        )

                if "ok" in prov and type(prov["ok"]) is not bool:
                    issues.append(("schema", f"{prefix}.ok must be a boolean"))

                if "latestTag" in prov and not isinstance(prov["latestTag"], str):
                    issues.append(("schema", f"{prefix}.latestTag must be a string"))

                release_entries: list[tuple[str, Any]] = []
                if "releases" in prov:
                    rels = prov["releases"]
                    if not isinstance(rels, list) or len(rels) > 20:
                        issues.append(("schema", f"{prefix}.releases must be an array of at most 20 items"))
                    else:
                        for r_idx, rel in enumerate(rels):
                            r_prefix = f"{prefix}.releases[{r_idx}]"
                            issues.extend(_validate_release(rel, r_prefix))
                            release_entries.append((r_prefix, rel))

                if "beta" in prov:
                    issues.extend(_validate_release(prov["beta"], f"{prefix}.beta"))
                    release_entries.append((f"{prefix}.beta", prov["beta"]))

                if isinstance(pid, str):
                    for _, rel in release_entries:
                        if not isinstance(rel, dict) or not isinstance(rel.get("assets"), list):
                            continue
                        for asset in rel["assets"]:
                            if not isinstance(asset, dict):
                                continue
                            pkg_id = asset.get("package_id")
                            pkg_ver = asset.get("package_version")
                            if isinstance(pkg_id, str) and isinstance(pkg_ver, str) and pkg_id and pkg_ver:
                                key = (pkg_id, pkg_ver)
                                owner = seen_pkg_versions.get(key)
                                if owner is not None and owner != pid:
                                    issues.append(
                                        (
                                            "duplicate",
                                            f"Package {pkg_id} version {pkg_ver} offered by multiple providers ({owner!r} and {pid!r})",
                                        )
                                    )
                                else:
                                    seen_pkg_versions[key] = pid

    return issues


def validate_repository_manifest(
    manifest: Any,
    *,
    now: datetime | None = None,
    max_age_days: int = DEFAULT_MAX_AGE_DAYS,
    not_before: datetime | None = None,
    check_freshness: bool = True,
) -> list[str]:
    """Validate a Format v1 repository manifest, returning formatted error strings."""
    return [
        f"[{reason}] {message}"
        for reason, message in validate_repository_manifest_issues(
            manifest,
            now=now,
            max_age_days=max_age_days,
            not_before=not_before,
            check_freshness=check_freshness,
        )
    ]


def inspect_tpk(tpk_path: Path) -> dict[str, Any]:
    """Safely inspect a Tizen .tpk archive and return package metadata, size, and SHA-256."""
    if not tpk_path.is_file():
        raise FileNotFoundError(f"TPK file not found: {tpk_path}")

    size = tpk_path.stat().st_size
    if not (1 <= size <= MAX_ASSET_BYTES):
        raise ValueError(f"TPK size {size} bytes is outside 1..{MAX_ASSET_BYTES}")

    digest_hash = hashlib.sha256()
    with tpk_path.open("rb") as handle:
        while True:
            chunk = handle.read(65536)
            if not chunk:
                break
            digest_hash.update(chunk)
    digest = f"sha256:{digest_hash.hexdigest()}"

    with zipfile.ZipFile(tpk_path, "r") as zf:
        infos = zf.infolist()
        if len(infos) > MAX_ZIP_ENTRIES:
            raise ValueError(f"TPK contains too many zip entries ({len(infos)} > {MAX_ZIP_ENTRIES})")

        total_uncompressed = 0
        for info in infos:
            name = info.filename
            if (
                not name
                or name.startswith("/")
                or "\\" in name
                or "\x00" in name
                or ".." in name.split("/")
            ):
                raise ValueError(f"Unsafe zip entry path in TPK: {name!r}")
            unix_mode = (info.external_attr >> 16) & 0o170000
            if unix_mode == 0o120000:
                raise ValueError(f"Symlink entry not allowed in TPK: {name!r}")
            total_uncompressed += info.file_size
            if total_uncompressed > MAX_ASSET_BYTES:
                raise ValueError("TPK uncompressed size exceeds maximum allowed limit")

        bad_entry = zf.testzip()
        if bad_entry is not None:
            raise ValueError(f"Corrupted zip entry in TPK: {bad_entry}")

        try:
            manifest_info = zf.getinfo("tizen-manifest.xml")
        except KeyError as exc:
            raise ValueError("TPK is missing tizen-manifest.xml") from exc
        if manifest_info.file_size > MAX_MANIFEST_XML_BYTES:
            raise ValueError("tizen-manifest.xml exceeds 1 MiB safety limit")

        raw_xml = zf.read(manifest_info)

    if b"<!DOCTYPE" in raw_xml or b"<!ENTITY" in raw_xml:
        raise ValueError("tizen-manifest.xml must not contain DOCTYPE or ENTITY declarations")

    try:
        root = ET.fromstring(raw_xml)
    except ET.ParseError as exc:
        raise ValueError(f"Invalid tizen-manifest.xml: {exc}") from exc

    if root.tag == f"{TIZEN_PACKAGES_NS}manifest":
        ns = TIZEN_PACKAGES_NS
    elif root.tag == "manifest":
        ns = ""
    else:
        raise ValueError(f"Unexpected root element in tizen-manifest.xml: {root.tag!r}")

    package_id = (root.get("package") or "").strip()
    package_version = (root.get("version") or "").strip()
    required_version = (root.get("api-version") or "").strip()

    ui_app = root.find(f"{ns}ui-application")
    if ui_app is None:
        raise ValueError("tizen-manifest.xml is missing <ui-application>")
    app_id = (ui_app.get("appid") or "").strip()
    label = (ui_app.findtext(f"{ns}label") or "Herald").strip() or "Herald"

    if not package_id:
        raise ValueError("tizen-manifest.xml is missing manifest/@package")
    if not package_version:
        raise ValueError("tizen-manifest.xml is missing manifest/@version")
    if not required_version or not RE_REQUIRED_VERSION.fullmatch(required_version):
        raise ValueError(
            f"tizen-manifest.xml has invalid manifest/@api-version: {required_version!r}"
        )
    if not app_id:
        raise ValueError("tizen-manifest.xml is missing ui-application/@appid")

    return {
        "size": size,
        "digest": digest,
        "package_id": package_id,
        "package_version": package_version,
        "required_version": required_version,
        "app_id": app_id,
        "label": label,
    }


def build_manifest(
    tpk_path: Path | str,
    tag: str,
    download_url: str,
    *,
    repo_id: str = DEFAULT_REPO_ID,
    published_at: str | None = None,
    generated_at: str | None = None,
    asset_name: str | None = None,
    repo_name: str = DEFAULT_REPO_NAME,
    maintainer: str = DEFAULT_MAINTAINER,
    repo_description: str = DEFAULT_REPO_DESCRIPTION,
    homepage: str = DEFAULT_HOMEPAGE,
    provider_id: str = DEFAULT_PROVIDER_ID,
    category: str = DEFAULT_CATEGORY,
    releases_api_url: str = DEFAULT_RELEASES_API_URL,
    release_url: str | None = None,
    app_description: str = DEFAULT_APP_DESCRIPTION,
    icon_url: str | None = None,
    icon_digest: str | None = None,
) -> dict[str, Any]:
    """Inspect a .tpk and build a Format v1 Apps2Samsung repository manifest dict."""
    tpk = Path(tpk_path)
    meta = inspect_tpk(tpk)

    gen_ts = generated_at if generated_at is not None else _utc_now_iso()
    pub_ts = published_at if published_at is not None else gen_ts
    # Validate timestamps early.
    gen_dt = _parse_iso_datetime(gen_ts)
    _parse_iso_datetime(pub_ts)

    resolved_asset_name = asset_name
    if not resolved_asset_name:
        if RE_ASSET_NAME.fullmatch(tpk.name):
            resolved_asset_name = tpk.name
        else:
            url_basename = Path(urlsplit(download_url).path).name
            resolved_asset_name = (
                url_basename if RE_ASSET_NAME.fullmatch(url_basename) else "Herald.tpk"
            )

    resolved_release_url = (
        release_url
        if release_url is not None
        else f"https://github.com/iwinties/herald/releases/tag/{tag}"
    )

    asset: dict[str, Any] = {
        "name": resolved_asset_name,
        "browser_download_url": download_url,
        "size": meta["size"],
        "digest": meta["digest"],
        "package_version": meta["package_version"],
        "app_id": meta["app_id"],
        "package_id": meta["package_id"],
        "required_version": meta["required_version"],
    }
    if icon_url is not None:
        asset["icon"] = icon_url
    if icon_digest is not None:
        asset["icon_digest"] = icon_digest

    display_name = meta["label"]
    manifest: dict[str, Any] = {
        "schemaVersion": SCHEMA_VERSION,
        "repository": {
            "id": repo_id,
            "name": repo_name,
            "maintainer": maintainer,
            "description": repo_description,
            "homepage": homepage,
        },
        "generatedAt": gen_ts,
        "providers": [
            {
                "id": provider_id,
                "category": category,
                "url": releases_api_url,
                "displayName": display_name,
                "take": 1,
                "buildInfo": {
                    "name": display_name,
                    "description": app_description,
                },
                "flags": ["closed-source"],
                "cert_level": "public",
                "ok": True,
                "latestTag": tag,
                "releases": [
                    {
                        "url": resolved_release_url,
                        "name": f"{display_name} {tag}",
                        "tag_name": tag,
                        "published_at": pub_ts,
                        "draft": False,
                        "assets": [asset],
                    }
                ],
            }
        ],
    }

    # Check structural, schema, URL, and duplicate constraints (freshness is evaluated at verify).
    issues = validate_repository_manifest_issues(
        manifest, now=gen_dt, check_freshness=False
    )
    if issues:
        reason, message = issues[0]
        raise RepoVerificationError(reason, message)

    return manifest


def sign_manifest(
    manifest: dict[str, Any] | bytes,
    private_key_path: Path | str,
) -> tuple[bytes, bytes, bytes]:
    """Sign a Format v1 manifest using RSASSA-PKCS1-v1_5 SHA-256.

    Returns (payload_json_bytes, spki_pub_pem_bytes, signed_envelope_bytes).
    """
    key_path = Path(private_key_path)
    if not key_path.is_file():
        raise FileNotFoundError(f"Private key not found: {key_path}")

    pub_pem = _run_openssl(["pkey", "-in", str(key_path), "-pubout"])
    # Enforce RSA >= 3072-bit before signing.
    inspect_rsa_public_key(pub_pem)

    if isinstance(manifest, (bytes, bytearray)):
        payload_bytes = bytes(manifest)
    elif isinstance(manifest, dict):
        payload_bytes = (
            json.dumps(manifest, indent=2, ensure_ascii=False).encode("utf-8") + b"\n"
        )
    else:
        raise TypeError(f"manifest must be dict or bytes, got {type(manifest).__name__}")

    sig_raw = _run_openssl(
        ["dgst", "-sha256", "-sign", str(key_path)],
        input_bytes=payload_bytes,
    )
    sig_line = base64.b64encode(sig_raw)
    if len(sig_line) + 1 > MAX_SIG_LINE_BYTES:
        raise RepoVerificationError(
            "no-signature",
            f"Encoded signature line exceeds {MAX_SIG_LINE_BYTES} bytes",
        )

    signed_bytes = sig_line + b"\n" + payload_bytes
    if len(signed_bytes) > MAX_SIGNED_BYTES:
        raise RepoVerificationError(
            "size",
            f"Signed manifest size {len(signed_bytes)} bytes exceeds 8 MiB limit",
        )

    return payload_bytes, pub_pem, signed_bytes


def verify_signed_manifest(
    signed_input: Path | str | bytes,
    pub_pem: Path | str | bytes,
    *,
    max_age_days: int = DEFAULT_MAX_AGE_DAYS,
    expected_fingerprint: str | None = None,
    now: datetime | None = None,
    not_before: datetime | None = None,
) -> dict[str, Any]:
    """Verify a Format v1 repository.json.signed file against repository.pem."""
    if isinstance(signed_input, (bytes, bytearray)):
        raw_signed = bytes(signed_input)
    else:
        signed_path = Path(signed_input)
        if not signed_path.is_file():
            raise FileNotFoundError(f"Signed manifest not found: {signed_path}")
        file_size = signed_path.stat().st_size
        if file_size > MAX_SIGNED_BYTES:
            raise RepoVerificationError(
                "size",
                f"Signed manifest is {file_size} bytes; maximum is {MAX_SIGNED_BYTES} bytes",
            )
        raw_signed = signed_path.read_bytes()

    if len(raw_signed) == 0 or len(raw_signed) > MAX_SIGNED_BYTES:
        raise RepoVerificationError(
            "size",
            f"Signed manifest size {len(raw_signed)} bytes is outside 1..{MAX_SIGNED_BYTES}",
        )

    nl_idx = raw_signed.find(b"\n")
    if nl_idx <= 0 or (nl_idx + 1) > MAX_SIG_LINE_BYTES:
        raise RepoVerificationError(
            "no-signature",
            f"Signature line must terminate with '\\n' within the first {MAX_SIG_LINE_BYTES} bytes",
        )

    sig_line_bytes = raw_signed[:nl_idx]
    payload_bytes = raw_signed[nl_idx + 1 :]
    if not payload_bytes:
        raise RepoVerificationError("json", "Manifest payload after signature line is empty")

    if any(b in sig_line_bytes for b in (b"\r", b" ", b"\t")):
        raise RepoVerificationError("no-signature", "Signature line must be raw single-line base64")
    try:
        sig_raw = base64.b64decode(sig_line_bytes, validate=True)
    except (ValueError, base64.binascii.Error) as exc:
        raise RepoVerificationError("no-signature", f"Invalid base64 signature line: {exc}") from exc
    if not sig_raw:
        raise RepoVerificationError("no-signature", "Decoded signature is empty")

    pub_pem_bytes = _read_pem_bytes(pub_pem)
    key_bits, fingerprint = inspect_rsa_public_key(pub_pem_bytes)

    if expected_fingerprint is not None:
        exp = expected_fingerprint.strip().lower()
        if not RE_HEX_64.fullmatch(exp) or not hmac.compare_digest(fingerprint, exp):
            raise RepoVerificationError(
                "fingerprint",
                f"Public key fingerprint {fingerprint} does not match expected {expected_fingerprint!r}",
            )

    with tempfile.TemporaryDirectory(prefix="herald-a2s-verify-") as tmp_dir:
        tmp = Path(tmp_dir)
        sig_file = tmp / "manifest.sig"
        pub_file = tmp / "repository.pem"
        sig_file.write_bytes(sig_raw)
        pub_file.write_bytes(pub_pem_bytes)
        proc = subprocess.run(
            [
                "openssl",
                "dgst",
                "-sha256",
                "-verify",
                str(pub_file),
                "-signature",
                str(sig_file),
            ],
            input=payload_bytes,
            capture_output=True,
            check=False,
        )
        if proc.returncode != 0 or b"Verified OK" not in proc.stdout:
            err = (proc.stderr or proc.stdout).decode("utf-8", errors="replace").strip()
            raise RepoVerificationError(
                "signature",
                f"RSASSA-PKCS1-v1_5 SHA-256 signature verification failed: {err}",
            )

    try:
        manifest = json.loads(payload_bytes.decode("utf-8"))
    except (UnicodeDecodeError, json.JSONDecodeError) as exc:
        raise RepoVerificationError("json", f"Payload is not valid UTF-8 JSON: {exc}") from exc

    issues = validate_repository_manifest_issues(
        manifest,
        now=now,
        max_age_days=max_age_days,
        not_before=not_before,
        check_freshness=True,
    )
    if issues:
        reason, message = issues[0]
        raise RepoVerificationError(reason, message)

    return {
        "fingerprint": fingerprint,
        "key_bits": key_bits,
        "repository_id": manifest["repository"]["id"],
        "generated_at": manifest["generatedAt"],
        "provider_count": len(manifest["providers"]),
        "manifest": manifest,
    }


def _cmd_keygen(args: argparse.Namespace) -> int:
    fingerprint = generate_keypair(Path(args.out_key), Path(args.out_pub), bits=args.bits)
    print(fingerprint)
    return 0


def _publish_staged_files(
    staged_to_dest: list[tuple[Path, Path]],
    stage_dir: Path,
    replace_fn=os.replace,
    rollback_replace_fn=None,
) -> None:
    """Publish staged repository files as one generation, rolling back all targets if any replace fails.

    If rollback itself encounters an error, remaining backup snapshots are preserved in a durable
    recovery directory alongside the output targets and an explicit RuntimeError is raised.
    """
    if rollback_replace_fn is None:
        rollback_replace_fn = replace_fn

    backups: dict[Path, Path | None] = {}
    for idx, (_src, dst) in enumerate(staged_to_dest):
        if dst.exists():
            backup_path = stage_dir / f".backup-{idx}-{dst.name}"
            _write_atomic(backup_path, dst.read_bytes(), 0o644)
            backups[dst] = backup_path
        else:
            backups[dst] = None

    replaced: list[Path] = []
    try:
        for src, dst in staged_to_dest:
            replace_fn(src, dst)
            replaced.append(dst)
    except BaseException as publish_exc:
        rollback_errors: list[str] = []
        unrestored_backups: list[tuple[Path, Path]] = []
        for dst in reversed(replaced):
            backup_path = backups.get(dst)
            try:
                if backup_path is not None and backup_path.exists():
                    rollback_replace_fn(backup_path, dst)
                else:
                    dst.unlink(missing_ok=True)
            except OSError as rb_exc:
                rollback_errors.append(f"{dst.name}: {rb_exc}")
                if backup_path is not None and backup_path.exists():
                    unrestored_backups.append((dst, backup_path))

        if rollback_errors:
            recovery_dir: Path | None = None
            if unrestored_backups:
                out_parent = staged_to_dest[0][1].parent
                recovery_dir = out_parent / f".herald-repo-recovery-{secrets.token_hex(6)}"
                try:
                    recovery_dir.mkdir(parents=True, exist_ok=True)
                    for dst, backup_path in unrestored_backups:
                        shutil.copy2(backup_path, recovery_dir / dst.name)
                except OSError as rec_exc:
                    rollback_errors.append(f"recovery backup copy failed: {rec_exc}")
                    recovery_dir = None

            recovery_note = (
                f" Preserved prior backups in '{recovery_dir}'."
                if recovery_dir is not None
                else ""
            )
            raise RuntimeError(
                f"Repository publish failed ({publish_exc}) AND rollback was incomplete "
                f"({'; '.join(rollback_errors)}).{recovery_note}"
            ) from publish_exc
        raise


def _cmd_build(args: argparse.Namespace) -> int:
    manifest = build_manifest(
        tpk_path=Path(args.tpk),
        tag=args.tag,
        download_url=args.download_url,
        repo_id=args.repo_id,
        published_at=args.published_at,
        generated_at=args.generated_at,
        asset_name=args.asset_name,
        repo_name=args.repo_name,
        maintainer=args.maintainer,
        repo_description=args.repo_description,
        homepage=args.homepage,
        provider_id=args.provider_id,
        releases_api_url=args.releases_api_url,
        release_url=args.release_url,
        icon_url=args.icon_url,
        icon_digest=args.icon_digest,
    )
    payload_bytes, pub_pem_bytes, signed_bytes = sign_manifest(manifest, Path(args.key))

    out_dir = Path(args.out_dir)
    out_dir.mkdir(parents=True, exist_ok=True)
    json_path = out_dir / "repository.json"
    pub_path = out_dir / "repository.pem"
    signed_path = out_dir / "repository.json.signed"

    # Stage and self-verify in an isolated sibling temp directory BEFORE publishing so any
    # verification failure (e.g. expired generatedAt) preserves previously published files untouched.
    with tempfile.TemporaryDirectory(prefix=".herald-repo-stage-", dir=out_dir) as stage_str:
        stage_dir = Path(stage_str)
        staged_json = stage_dir / "repository.json"
        staged_pub = stage_dir / "repository.pem"
        staged_signed = stage_dir / "repository.json.signed"

        _write_atomic(staged_json, payload_bytes, 0o644)
        _write_atomic(staged_pub, pub_pem_bytes, 0o644)
        _write_atomic(staged_signed, signed_bytes, 0o644)

        result = verify_signed_manifest(staged_signed, staged_pub, max_age_days=DEFAULT_MAX_AGE_DAYS)

        _publish_staged_files(
            [
                (staged_pub, pub_path),
                (staged_json, json_path),
                (staged_signed, signed_path),
            ],
            stage_dir,
        )

    asset = manifest["providers"][0]["releases"][0]["assets"][0]
    print(f"Wrote {json_path}")
    print(f"Wrote {pub_path}")
    print(f"Wrote {signed_path}")
    print(f"digest: {asset['digest']}")
    print(f"fingerprint: {result['fingerprint']}")
    return 0


def _cmd_verify(args: argparse.Namespace) -> int:
    now_dt = _parse_iso_datetime(args.now) if args.now else None
    not_before_dt = _parse_iso_datetime(args.not_before) if args.not_before else None
    result = verify_signed_manifest(
        Path(args.signed),
        Path(args.pub),
        max_age_days=args.max_age_days,
        expected_fingerprint=args.expected_fingerprint,
        now=now_dt,
        not_before=not_before_dt,
    )
    print(result["fingerprint"])
    return 0


def _build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        prog="generate_repo.py",
        description=(
            "Generate, sign, and verify Apps2Samsung Independent Repository Format v1 "
            "manifests for Herald."
        ),
    )
    subparsers = parser.add_subparsers(dest="command", required=True)

    p_keygen = subparsers.add_parser(
        "keygen",
        help="Generate an RSA (>= 3072-bit) keypair and print its SPKI SHA-256 fingerprint.",
    )
    p_keygen.add_argument("--out-key", required=True, help="Output path for private key PEM (mode 0600).")
    p_keygen.add_argument("--out-pub", required=True, help="Output path for SPKI public key PEM (repository.pem).")
    p_keygen.add_argument(
        "--bits",
        type=int,
        default=DEFAULT_RSA_BITS,
        help=f"RSA modulus size in bits (default: {DEFAULT_RSA_BITS}, minimum: {MIN_RSA_BITS}).",
    )
    p_keygen.set_defaults(func=_cmd_keygen)

    p_build = subparsers.add_parser(
        "build",
        help="Inspect a .tpk, build repository.json, sign repository.json.signed, and self-verify.",
    )
    p_build.add_argument("--tpk", required=True, help="Path to the unsigned Herald .tpk archive.")
    p_build.add_argument("--tag", required=True, help="Release tag (e.g. v0.3.0).")
    p_build.add_argument(
        "--download-url",
        required=True,
        help="Public HTTPS download URL for the .tpk asset.",
    )
    p_build.add_argument(
        "--out-dir",
        required=True,
        help="Output directory for repository.json, repository.pem, and repository.json.signed.",
    )
    p_build.add_argument("--key", required=True, help="Path to RSA (>= 3072-bit) private key PEM.")
    p_build.add_argument(
        "--repo-id",
        default=DEFAULT_REPO_ID,
        help=f"Stable reverse-DNS repository ID (default: {DEFAULT_REPO_ID}).",
    )
    p_build.add_argument(
        "--published-at",
        default=None,
        help="Release published_at ISO-8601 UTC timestamp (default: current UTC time).",
    )
    p_build.add_argument(
        "--generated-at",
        default=None,
        help="Manifest generatedAt ISO-8601 UTC timestamp (default: current UTC time).",
    )
    p_build.add_argument("--asset-name", default=None, help="Override asset filename (must end in .tpk or .wgt).")
    p_build.add_argument("--repo-name", default=DEFAULT_REPO_NAME, help="Repository display name.")
    p_build.add_argument("--maintainer", default=DEFAULT_MAINTAINER, help="Repository maintainer name.")
    p_build.add_argument("--repo-description", default=DEFAULT_REPO_DESCRIPTION, help="Repository one-line description.")
    p_build.add_argument("--homepage", default=DEFAULT_HOMEPAGE, help="Repository HTTPS homepage.")
    p_build.add_argument("--provider-id", default=DEFAULT_PROVIDER_ID, help="Provider identifier.")
    p_build.add_argument("--releases-api-url", default=DEFAULT_RELEASES_API_URL, help="Informational releases API URL.")
    p_build.add_argument("--release-url", default=None, help="Informational release page HTTPS URL.")
    p_build.add_argument("--icon-url", default=None, help="Optional HTTPS URL for app icon.")
    p_build.add_argument("--icon-digest", default=None, help="Optional sha256:<64hex> digest for app icon.")
    p_build.set_defaults(func=_cmd_build)

    p_verify = subparsers.add_parser(
        "verify",
        help="Verify repository.json.signed against repository.pem and print its SPKI fingerprint.",
    )
    p_verify.add_argument("--signed", required=True, help="Path to repository.json.signed.")
    p_verify.add_argument("--pub", required=True, help="Path to repository.pem.")
    p_verify.add_argument(
        "--max-age-days",
        type=int,
        default=DEFAULT_MAX_AGE_DAYS,
        help=f"Maximum allowed generatedAt age in days (default: {DEFAULT_MAX_AGE_DAYS}).",
    )
    p_verify.add_argument(
        "--expected-fingerprint",
        default=None,
        help="Optional expected 64-hex lowercase DER SPKI SHA-256 fingerprint.",
    )
    p_verify.add_argument("--not-before", default=None, help="Optional ISO-8601 rollback floor.")
    p_verify.add_argument("--now", default=None, help="Optional ISO-8601 reference timestamp.")
    p_verify.set_defaults(func=_cmd_verify)

    return parser


def main(argv: list[str] | None = None) -> int:
    parser = _build_parser()
    args = parser.parse_args(argv)
    try:
        return args.func(args)
    except (RepoVerificationError, ValueError, FileNotFoundError, RuntimeError) as exc:
        print(f"ERROR: {exc}", file=sys.stderr)
        return 1


if __name__ == "__main__":
    raise SystemExit(main())
