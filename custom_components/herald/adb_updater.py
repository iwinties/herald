"""Opt-in Play-Protect-safe LAN ADB updater for sideloaded Herald TV editions.

Herald APKs never declare REQUEST_INSTALL_PACKAGES. When a user opts in per TV
under Configure → TV settings → TV app updates (ADB), Home Assistant binds the target TV over
pinned HTTPS (/v1/info), resolves the edition, downloads the exact edition-matched
APK and .sha256 sidecar from GitHub Releases (enforcing redirect policy before
each hop), verifies the SHA-256 digest, cryptographically verifies Android APK
Signature Scheme v2/v3 against Herald's single pinned release signing certificate,
verifies the signed AndroidManifest.xml package/version/edition, installs over LAN
ADB (`pm install -r`), verifies the installed on-device SHA-256, and confirms the
paired TV's ID, version, and edition over pinned HTTPS (`/v1/info`).
"""

from __future__ import annotations

import asyncio
import base64
from collections.abc import Mapping
from contextlib import AsyncExitStack, asynccontextmanager
from dataclasses import dataclass
import hashlib
import json
import logging
import os
from pathlib import Path
import re
import shlex
import struct
import sys
import tempfile
import time
from typing import Callable
from urllib.parse import urljoin, urlsplit
import zipfile

import aiohttp
from cryptography import x509
from cryptography.hazmat.primitives import hashes
from cryptography.hazmat.primitives.asymmetric import ec, padding, rsa
from cryptography.hazmat.primitives.serialization import Encoding, PublicFormat
from homeassistant.helpers.aiohttp_client import async_get_clientsession

from .client import ApiError, probe_when_quiet
from .const import DOMAIN

_LOGGER = logging.getLogger(__name__)

# Public signing certificate SHA-256 pinned in tools/release.sh.
RELEASE_CERT_SHA256 = (
    "3e59763a834ee2ede1b97c8b641ddc10c35cee1fe6bcfcedd0234aa4f126e5ed"
)
RELEASE_DOWNLOAD_BASE = "https://github.com/iwinties/herald/releases/download"
RELEASES_API = "https://api.github.com/repos/iwinties/herald/releases?per_page=30"
MAX_RELEASES_BYTES = 2 * 1024 * 1024
MAX_APK_BYTES = 25 * 1024 * 1024
MAX_SIDECAR_BYTES = 1024
MAX_DOWNLOAD_REDIRECTS = 5
DOWNLOAD_TIMEOUT_S = 60.0
ADB_AUTH_TIMEOUT_S = 15.0
ADB_INSTALL_TIMEOUT_S = 90.0
POST_INSTALL_WAIT_S = 25.0
REMOTE_TMP_APK = "/data/local/tmp/herald-update.apk"

ADB_MODE_CLASSIC = "classic"
ADB_MODE_WIRELESS = "wireless"
ADB_MODES = frozenset({ADB_MODE_CLASSIC, ADB_MODE_WIRELESS})
_POST_PAIR_INITIAL_DELAY_S = 1.5
_POST_PAIR_RETRY_DELAYS = (1.0, 1.5, 2.0)

_VERSION_RE = re.compile(r"^\d{1,4}\.\d{1,4}\.\d{1,4}$")
_SHA256_RE = re.compile(r"^[0-9a-f]{64}$")
_REMOTE_APK_PATH_RE = re.compile(r"^/[A-Za-z0-9._/+=~-]+$")
_PACKAGE_ID = "co.tbrkr.herald"
# Herald Remote Keys: the Accessibility add-on for Play and Standard Herald (PLAN-20261215-remote-keys-addon T06).
# Home Assistant only turns its service back on; it never installs or updates this package.
_ADDON_PACKAGE_ID = "co.tbrkr.herald.remote"
# provider (remote_shortcut.provider in /v1/status) -> (full component, short component) in enabled_accessibility_services.
_SHORTCUT_COMPONENTS = {
    "builtin": (f"{_PACKAGE_ID}/{_PACKAGE_ID}.MonitorShortcut", f"{_PACKAGE_ID}/.MonitorShortcut"),
    "addon": (
        f"{_ADDON_PACKAGE_ID}/{_ADDON_PACKAGE_ID}.RemoteKeysService",
        f"{_ADDON_PACKAGE_ID}/.RemoteKeysService",
    ),
}
_SHORTCUT_SERVICE_NAMES = frozenset({".MonitorShortcut", "MonitorShortcut", f"{_PACKAGE_ID}.MonitorShortcut"})
_FORBIDDEN_INSTALL_PERMISSION = "android.permission.REQUEST_INSTALL_PACKAGES"
_TV_STATE_SERVICE_NAMES = frozenset({
    ".TvStateNotificationListener",
    "TvStateNotificationListener",
    f"{_PACKAGE_ID}.TvStateNotificationListener",
})
_FORBIDDEN_STANDARD_PERMISSIONS = frozenset({
    "android.permission.PACKAGE_USAGE_STATS",
    "android.permission.READ_TV_LISTINGS",
    "android.permission.BIND_NOTIFICATION_LISTENER_SERVICE",
    "android.permission.BIND_ACCESSIBILITY_SERVICE",
})

_APK_SIG_BLOCK_MAGIC = b"APK Sig Block 42"
_APK_SIG_V2_ID = 0x7109871A
_APK_SIG_V3_ID = 0xF05368C0
_APK_SIG_V31_ID = 0x1B93AD61
_V2_STRIPPING_ATTR_ID = 0xBEEFF00D
_V3_PROOF_OF_ROTATION_ATTR_ID = 0x3BA06F8C
_ANDROID_MAX_SDK = 0x7FFFFFFF
_APK_CHUNK_SIZE = 1024 * 1024
_SUPPORTED_SIG_ALGS = {
    0x0101: ("rsa_pss", hashes.SHA256, 32),
    0x0102: ("rsa_pss", hashes.SHA512, 64),
    0x0103: ("rsa_pkcs1", hashes.SHA256, 0),
    0x0104: ("rsa_pkcs1", hashes.SHA512, 0),
    0x0201: ("ecdsa", hashes.SHA256, 0),
    0x0202: ("ecdsa", hashes.SHA512, 0),
}

_ANDROID_NS = "http://schemas.android.com/apk/res/android"
_ATTR_ID_NAME = 0x01010003
_ATTR_ID_VERSION_NAME = 0x0101021C
_ATTR_ID_PERMISSION = 0x01010006
_REDIRECT_STATUSES = frozenset({301, 302, 303, 307, 308})
_FALLBACK_KEY_LOCK = asyncio.Lock()


class AdbUpdateError(Exception):
    """Structured error raised by the LAN ADB updater."""

    def __init__(self, code: str, message: str) -> None:
        super().__init__(message)
        self.code = code
        self.message = message


@dataclass(frozen=True)
class AdbTarget:
    """Resolved ADB target parameters for classic TCP (5555) or Android 11+ Wireless debugging."""

    host: str
    mode: str = ADB_MODE_CLASSIC
    port: int = 5555
    tls_port: int | None = None
    tls_guid: str | None = None


def normalize_adb_mode(value: object) -> str:
    return ADB_MODE_WIRELESS if value == ADB_MODE_WIRELESS else ADB_MODE_CLASSIC


def parse_optional_port(value: object) -> int | None:
    if value is None or isinstance(value, bool):
        return None
    if isinstance(value, int):
        return value if 1 <= value <= 65535 else None
    if isinstance(value, str):
        stripped = value.strip()
        if not stripped or len(stripped) > 5 or not stripped.isascii() or not stripped.isdigit():
            return None
        parsed = int(stripped)
        return parsed if 1 <= parsed <= 65535 else None
    return None


def adb_target_from_options(host: str, options: Mapping | None) -> AdbTarget:
    opts = options if isinstance(options, Mapping) else {}
    raw_mode = opts.get("adb_connection_mode")
    if raw_mode in ADB_MODES:
        mode = raw_mode
    else:
        remote_cfg = opts.get("adb_remote")
        # If Remote buttons (ADB) is the only configured ADB feature and uses wireless, repairs share it.
        if (
            isinstance(remote_cfg, Mapping)
            and remote_cfg.get("mode") == ADB_MODE_WIRELESS
            and not opts.get("adb_update_enabled")
            and not opts.get("adb_recovery_enabled")
        ):
            mode = ADB_MODE_WIRELESS
        else:
            mode = ADB_MODE_CLASSIC
    raw_port = parse_optional_port(opts.get("adb_port"))
    port = raw_port if raw_port is not None else 5555
    tls_port = parse_optional_port(opts.get("adb_tls_port"))
    raw_guid = opts.get("adb_tls_guid")
    tls_guid = raw_guid.strip() if isinstance(raw_guid, str) and raw_guid.strip() else None
    return AdbTarget(
        host=host,
        mode=mode,
        port=port,
        tls_port=tls_port,
        tls_guid=tls_guid,
    )


def adb_target_from_entry(entry) -> AdbTarget:
    data = getattr(entry, "data", None) or {}
    host = data.get("host") if isinstance(data, Mapping) else ""
    options = getattr(entry, "options", None)
    return adb_target_from_options(host if isinstance(host, str) else "", options)


def wireless_kwargs(target: AdbTarget) -> dict:
    """Keyword args for adb_updater helpers: empty in classic mode so classic call signatures stay unchanged."""
    if target.mode != ADB_MODE_WIRELESS:
        return {}
    return {
        "mode": ADB_MODE_WIRELESS,
        "tls_port": target.tls_port,
        "tls_guid": target.tls_guid,
    }


async def async_pair_wireless_adb(
    hass,
    host: str,
    pairing_port: int,
    pairing_code: str,
    key_path: str,
    *,
    timeout_s: float = ADB_AUTH_TIMEOUT_S,
) -> str:
    """Pair Herald's ADB RSA key with an Android 11+ TV over Wireless debugging."""
    from . import adb_tls

    return await adb_tls.async_pair_wireless(
        hass, host, pairing_port, pairing_code, key_path, timeout_s=timeout_s
    )


def resolve_edition(configured: str, tv_edition: str | None) -> str:
    """Resolve target APK edition ('standard' or 'remote_shortcut') or fail closed."""
    if tv_edition == "play":
        raise AdbUpdateError(
            "unsupported_edition",
            "This TV runs the Google Play edition. Update Herald through Google Play.",
        )
    if tv_edition == "tizen":
        raise AdbUpdateError(
            "unsupported_edition",
            "This TV runs Herald for Tizen. Update Herald with Tizen tools rather than LAN ADB.",
        )
    if tv_edition == "webos":
        raise AdbUpdateError(
            "unsupported_edition",
            "This TV runs Herald for webOS. Update Herald with webOS tools rather than LAN ADB.",
        )
    if configured in ("standard", "remote_shortcut"):
        return configured
    if configured == "auto":
        if tv_edition in ("standard", "remote_shortcut"):
            return tv_edition
        raise AdbUpdateError(
            "edition_unknown",
            "The TV didn’t report its edition (pre-0.7.0 app). Choose Standard or Remote shortcut for this update.",
        )
    raise AdbUpdateError("unsupported_edition", f"Unsupported edition selection: {configured}")


def apk_filename(version: str, edition: str) -> str:
    """Return the canonical GitHub release APK asset filename."""
    if not isinstance(version, str) or not _VERSION_RE.match(version):
        raise AdbUpdateError("invalid_version", f"Invalid release version: {version!r}")
    if edition == "remote_shortcut":
        return f"herald-{version}-remote-shortcut.apk"
    if edition == "standard":
        return f"herald-{version}.apk"
    raise AdbUpdateError("unsupported_edition", f"Unsupported edition: {edition!r}")


def version_parts(value: object) -> tuple[int, ...] | None:
    """Compare receiver versions numerically using the release tool's three-part format."""
    if not isinstance(value, str) or not value.isascii() or not _VERSION_RE.fullmatch(value):
        return None
    return tuple(map(int, value.split(".")))


@dataclass(frozen=True)
class PublishedApk:
    version: str
    tag: str


def valid_release_tag(tag: str, version: str) -> bool:
    # Only the tag may carry a prerelease suffix. APK filenames and manifests use versionName.
    return bool(version_parts(version) and re.fullmatch(
        rf"v{re.escape(version)}(?:-[a-zA-Z0-9][a-zA-Z0-9.-]{{0,63}})?", tag
    ))


def _published_apks(releases: object) -> dict[str, PublishedApk]:
    """Pick the highest published version with the exact APK and checksum pair for each edition."""
    if not isinstance(releases, list) or len(releases) > 30:
        raise AdbUpdateError("download_failed", "Unexpected Herald release list")
    latest = {}
    for item in releases:
        if not isinstance(item, dict) or item.get("draft") is not False or not item.get("published_at"):
            continue
        tag, assets = item.get("tag_name"), item.get("assets")
        if not isinstance(tag, str) or not isinstance(assets, list) or len(assets) > 100:
            continue
        version = tag.removeprefix("v").split("-", 1)[0]
        if not valid_release_tag(tag, version) or ("-" in tag and item.get("prerelease") is not True):
            continue
        names = [a.get("name") for a in assets if isinstance(a, dict) and a.get("state") == "uploaded"]
        for edition in ("standard", "remote_shortcut"):
            filename = apk_filename(version, edition)
            if names.count(filename) != 1 or names.count(filename + ".sha256") != 1:
                continue
            previous = latest.get(edition)
            if previous is None or version_parts(version) > version_parts(previous.version) or (
                version == previous.version and tag == f"v{version}"
            ):
                latest[edition] = PublishedApk(version, tag)
    return latest


async def async_latest_apk(hass, edition: str) -> PublishedApk:
    """Share a bounded, public release index among simultaneous checks. Never follow asset URLs from it."""
    data = hass.data[DOMAIN]
    async with data.setdefault("apk_feed_lock", asyncio.Lock()):
        cached = data.get("apk_feed")
        if not cached or time.monotonic() >= cached[0]:
            session = async_get_clientsession(hass)
            try:
                async with session.get(
                    RELEASES_API, allow_redirects=False, timeout=aiohttp.ClientTimeout(total=20),
                    headers={"Accept": "application/vnd.github+json"},
                ) as response:
                    if response.status != 200:
                        raise AdbUpdateError("download_failed", f"Herald release list returned HTTP {response.status}")
                    content = bytearray()
                    async for block in response.content.iter_chunked(65536):
                        content.extend(block)
                        if len(content) > MAX_RELEASES_BYTES:
                            raise AdbUpdateError("download_failed", "Herald release list exceeds the size limit")
                releases = _published_apks(json.loads(content))
            except (aiohttp.ClientError, TimeoutError, ValueError, RecursionError) as exc:
                raise AdbUpdateError("download_failed", "Could not read Herald releases") from exc
            cached = data["apk_feed"] = (time.monotonic() + 300, releases)
        target = cached[1].get(edition)
        if target is None:
            raise AdbUpdateError("download_failed", "No published Herald APK and checksum for this edition")
        return target


def key_md5_fingerprint(pub_path: Path) -> str:
    """Compute Android's colon-separated uppercase MD5 fingerprint for an ADB .pub file."""
    raw = pub_path.read_text(encoding="utf-8").strip()
    token = raw.split()[0] if raw else ""
    if not token:
        raise AdbUpdateError("invalid_adb_key", "ADB public key file is empty")
    try:
        key_bytes = base64.b64decode(token, validate=True)
    except Exception as exc:
        raise AdbUpdateError("invalid_adb_key", "ADB public key is not valid base64") from exc
    digest = hashlib.md5(key_bytes).hexdigest().upper()
    return ":".join(digest[i : i + 2] for i in range(0, len(digest), 2))


def _get_adb_key_lock(hass) -> asyncio.Lock:
    data = getattr(hass, "data", None)
    if isinstance(data, dict):
        bucket = data.setdefault(DOMAIN, {})
        if isinstance(bucket, dict):
            lock = bucket.get("adb_key_lock")
            if isinstance(lock, asyncio.Lock):
                return lock
            lock = asyncio.Lock()
            bucket["adb_key_lock"] = lock
            return lock
    return _FALLBACK_KEY_LOCK


def _resolve_allowed_custom_key_path(
    config_dir: Path,
    custom_path: str,
    is_allowed_path: Callable[[str], bool] | None = None,
) -> Path:
    raw = custom_path.strip()
    candidate = Path(raw)
    if not candidate.is_absolute():
        candidate = config_dir / candidate
    try:
        resolved = candidate.resolve()
        cfg_root = config_dir.resolve()
    except OSError as exc:
        raise AdbUpdateError("invalid_adb_key", f"Invalid ADB key path: {exc}") from exc

    allowed = False
    try:
        resolved.relative_to(cfg_root)
        allowed = True
    except ValueError:
        if is_allowed_path is not None:
            try:
                allowed = bool(is_allowed_path(str(resolved)))
            except Exception:
                allowed = False
    if not allowed:
        raise AdbUpdateError(
            "invalid_adb_key",
            "Custom ADB key path must reside inside the Home Assistant configuration directory or an allowed external directory",
        )
    return resolved


def _read_existing_key_fingerprint_sync(
    config_dir: Path,
    default_key_path: Path,
    custom_path: str | None,
    is_allowed_path: Callable[[str], bool] | None,
) -> str | None:
    def _fp_for_key(key_path: Path) -> str:
        pub_path = Path(f"{key_path}.pub")
        if pub_path.is_file():
            return key_md5_fingerprint(pub_path)
        from . import adb_tls

        pub_text = adb_tls.encode_adb_public_key(key_path)
        return _key_md5_from_b64(pub_text.split()[0])

    if custom_path and custom_path.strip():
        key_path = _resolve_allowed_custom_key_path(config_dir, custom_path, is_allowed_path)
        if not key_path.is_file():
            raise AdbUpdateError("invalid_adb_key", f"ADB private key not found: {key_path}")
        return _fp_for_key(key_path)

    if default_key_path.is_file():
        return _fp_for_key(default_key_path)
    return None


async def read_existing_key_fingerprint(hass, custom_path: str | None = None) -> str | None:
    """Read an existing ADB key's MD5 fingerprint without generating a new key on disk."""
    default_path = Path(hass.config.path(".storage", "herald_adbkey"))
    config_dir = Path(hass.config.path())
    is_allowed = getattr(hass.config, "is_allowed_path", None)
    return await hass.async_add_executor_job(
        _read_existing_key_fingerprint_sync, config_dir, default_path, custom_path, is_allowed
    )


def _key_md5_from_b64(token: str) -> str:
    try:
        key_bytes = base64.b64decode(token, validate=True)
    except Exception as exc:
        raise AdbUpdateError("invalid_adb_key", "ADB public key is not valid base64") from exc
    digest = hashlib.md5(key_bytes).hexdigest().upper()
    return ":".join(digest[i : i + 2] for i in range(0, len(digest), 2))


def _ensure_adb_key_sync(
    config_dir: Path,
    default_key_path: Path,
    custom_path: str | None,
    is_allowed_path: Callable[[str], bool] | None,
    create: bool = True,
    require_pub: bool = True,
) -> tuple[str, str]:
    from adb_shell.auth.keygen import keygen
    from adb_shell.auth.sign_pythonrsa import PythonRSASigner

    def _validate_private_only(key_path: Path) -> str:
        from . import adb_tls

        pub_text = adb_tls.encode_adb_public_key(key_path)
        return _key_md5_from_b64(pub_text.split()[0])

    if custom_path and custom_path.strip():
        key_path = _resolve_allowed_custom_key_path(config_dir, custom_path, is_allowed_path)
        pub_path = Path(f"{key_path}.pub")
        if not key_path.is_file():
            raise AdbUpdateError("invalid_adb_key", f"ADB private key not found: {key_path}")
        if not require_pub:
            return str(key_path), _validate_private_only(key_path)
        try:
            PythonRSASigner.FromRSAKeyPath(str(key_path))
        except Exception as exc:
            raise AdbUpdateError("invalid_adb_key", f"Could not load ADB key: {exc}") from exc
        fp = key_md5_fingerprint(pub_path) if pub_path.is_file() else "unknown"
        return str(key_path), fp

    if create:
        default_key_path.parent.mkdir(parents=True, exist_ok=True)
    pub_path = Path(f"{default_key_path}.pub")
    if not require_pub and default_key_path.is_file():
        os.chmod(default_key_path, 0o600)
        return str(default_key_path), _validate_private_only(default_key_path)
    if not default_key_path.is_file() or not pub_path.is_file():
        if not create:
            raise AdbUpdateError("invalid_adb_key", "Configure the TV app update connection again")
        tmp_base = default_key_path.parent / f".{default_key_path.name}.{os.getpid()}.{time.monotonic_ns()}.tmp"
        tmp_pub = Path(f"{tmp_base}.pub")
        try:
            keygen(str(tmp_base))
            os.chmod(tmp_base, 0o600)
            os.chmod(tmp_pub, 0o644)
            PythonRSASigner.FromRSAKeyPath(str(tmp_base))
            fp = key_md5_fingerprint(tmp_pub)
            os.replace(tmp_pub, pub_path)
            os.replace(tmp_base, default_key_path)
            return str(default_key_path), fp
        except AdbUpdateError:
            tmp_base.unlink(missing_ok=True)
            tmp_pub.unlink(missing_ok=True)
            raise
        except Exception as exc:
            tmp_base.unlink(missing_ok=True)
            tmp_pub.unlink(missing_ok=True)
            raise AdbUpdateError("invalid_adb_key", f"Could not generate Herald ADB key: {exc}") from exc

    os.chmod(default_key_path, 0o600)
    os.chmod(pub_path, 0o644)
    try:
        PythonRSASigner.FromRSAKeyPath(str(default_key_path))
    except Exception as exc:
        raise AdbUpdateError("invalid_adb_key", f"Could not load Herald ADB key: {exc}") from exc
    return str(default_key_path), key_md5_fingerprint(pub_path)


async def ensure_adb_key(
    hass,
    custom_path: str | None = None,
    *,
    create: bool = True,
    require_pub: bool = True,
) -> tuple[str, str]:
    """Ensure a usable ADB RSA key exists and return (key_path, md5_fingerprint)."""
    default_path = Path(hass.config.path(".storage", "herald_adbkey"))
    config_dir = Path(hass.config.path())
    is_allowed = getattr(hass.config, "is_allowed_path", None)
    async with _get_adb_key_lock(hass):
        return await hass.async_add_executor_job(
            _ensure_adb_key_sync, config_dir, default_path, custom_path, is_allowed, create, require_pub
        )


def _read_len_prefixed(buf: bytes, pos: int) -> tuple[bytes, int]:
    if pos + 4 > len(buf):
        raise ValueError("truncated length prefix")
    length = struct.unpack_from("<I", buf, pos)[0]
    pos += 4
    if pos + length > len(buf):
        raise ValueError("truncated length-prefixed value")
    return buf[pos : pos + length], pos + length


def _iter_len_prefixed(buf: bytes) -> list[bytes]:
    items: list[bytes] = []
    pos = 0
    while pos < len(buf):
        item, pos = _read_len_prefixed(buf, pos)
        items.append(item)
    return items


def _compute_apk_chunked_digest(
    data: bytes, blk_off: int, cd_off: int, eocd_off: int, hash_cls
) -> bytes:
    """Compute AOSP APK Signature Scheme v2/v3 1 MiB chunked Merkle digest."""
    eocd = bytearray(data[eocd_off:])
    struct.pack_into("<I", eocd, 16, blk_off)
    sections = (
        memoryview(data)[0:blk_off],
        memoryview(data)[cd_off:eocd_off],
        memoryview(eocd),
    )
    chunk_digests: list[bytes] = []
    hash_name = hash_cls.name
    for sec in sections:
        total = len(sec)
        if total == 0:
            h = hashlib.new(hash_name)
            h.update(b"\xa5" + struct.pack("<I", 0))
            chunk_digests.append(h.digest())
            continue
        offset = 0
        while offset < total:
            chunk = sec[offset : offset + _APK_CHUNK_SIZE]
            h = hashlib.new(hash_name)
            h.update(b"\xa5" + struct.pack("<I", len(chunk)))
            h.update(chunk)
            chunk_digests.append(h.digest())
            offset += len(chunk)
    top = hashlib.new(hash_name)
    top.update(b"\x5a" + struct.pack("<I", len(chunk_digests)))
    for cd in chunk_digests:
        top.update(cd)
    return top.digest()


def _verify_signer_signature(
    pub_key, alg_id: int, sig: bytes, signed_data: bytes
) -> bool:
    spec = _SUPPORTED_SIG_ALGS.get(alg_id)
    if spec is None:
        return False
    kind, hash_cls, salt_len = spec
    try:
        if kind == "rsa_pss":
            if not isinstance(pub_key, rsa.RSAPublicKey):
                return False
            pub_key.verify(
                sig,
                signed_data,
                padding.PSS(mgf=padding.MGF1(hash_cls()), salt_length=salt_len),
                hash_cls(),
            )
            return True
        if kind == "rsa_pkcs1":
            if not isinstance(pub_key, rsa.RSAPublicKey):
                return False
            pub_key.verify(sig, signed_data, padding.PKCS1v15(), hash_cls())
            return True
        if kind == "ecdsa":
            if not isinstance(pub_key, ec.EllipticCurvePublicKey):
                return False
            pub_key.verify(sig, signed_data, ec.ECDSA(hash_cls()))
            return True
    except Exception:
        return False
    return False


def _verify_apk_v2_v3_signature(data: bytes, want_cert_sha256: str) -> None:
    """Cryptographically verify APK Signature Scheme v2/v3 under Herald's single-signer policy."""
    search_start = max(0, len(data) - 65557)
    eocd_off = -1
    pos = len(data) - 22
    while pos >= search_start:
        idx = data.rfind(b"PK\x05\x06", search_start, pos + 4)
        if idx < 0:
            break
        comment_len = struct.unpack_from("<H", data, idx + 20)[0]
        if idx + 22 + comment_len == len(data):
            eocd_off = idx
            break
        pos = idx - 1
    if eocd_off < 0:
        raise AdbUpdateError("signature_mismatch", "APK is missing a valid ZIP EOCD record")

    cd_size, cd_off = struct.unpack_from("<II", data, eocd_off + 12)
    if cd_off + cd_size != eocd_off or cd_off < 32:
        raise AdbUpdateError("signature_mismatch", "APK ZIP central directory layout is invalid")

    if data[cd_off - 16 : cd_off] != _APK_SIG_BLOCK_MAGIC:
        raise AdbUpdateError("signature_mismatch", "APK is missing APK Signature Scheme v2/v3 block")

    blk_size_footer = struct.unpack_from("<Q", data, cd_off - 24)[0]
    blk_off = cd_off - (blk_size_footer + 8)
    if blk_off < 0 or blk_size_footer < 24:
        raise AdbUpdateError("signature_mismatch", "APK Signing Block size is out of bounds")
    blk_size_header = struct.unpack_from("<Q", data, blk_off)[0]
    if blk_size_header != blk_size_footer:
        raise AdbUpdateError("signature_mismatch", "APK Signing Block header/footer mismatch")

    scheme_blocks: dict[int, bytes] = {}
    pair_pos = blk_off + 8
    pair_end = cd_off - 24
    while pair_pos < pair_end:
        if pair_pos + 12 > pair_end:
            raise AdbUpdateError("signature_mismatch", "Truncated APK Signing Block entry")
        pair_len = struct.unpack_from("<Q", data, pair_pos)[0]
        pair_pos += 8
        if pair_len < 4 or pair_pos + pair_len > pair_end:
            raise AdbUpdateError("signature_mismatch", "Malformed APK Signing Block entry")
        pair_id = struct.unpack_from("<I", data, pair_pos)[0]
        pair_val = data[pair_pos + 4 : pair_pos + pair_len]
        pair_pos += pair_len
        if pair_id == _APK_SIG_V31_ID:
            raise AdbUpdateError("signature_mismatch", "Unexpected APK Signature Scheme v3.1 block")
        if pair_id in (_APK_SIG_V2_ID, _APK_SIG_V3_ID):
            if pair_id in scheme_blocks:
                raise AdbUpdateError("signature_mismatch", "Duplicate APK signature scheme block")
            scheme_blocks[pair_id] = pair_val

    ordered_schemes = [sid for sid in (_APK_SIG_V3_ID, _APK_SIG_V2_ID) if sid in scheme_blocks]
    if not ordered_schemes:
        raise AdbUpdateError("signature_mismatch", "APK has no v2 or v3 signature block")

    digest_cache: dict[str, bytes] = {}

    # Every present scheme that supported Android TVs (API 26+) could select MUST verify cleanly
    # under Herald's single-release-signer policy; no untrusted scheme may fall through.
    for scheme_id in ordered_schemes:
        block = scheme_blocks[scheme_id]
        signers_buf, end_pos = _read_len_prefixed(block, 0)
        if end_pos != len(block):
            raise AdbUpdateError("signature_mismatch", "Trailing bytes in APK signers block")
        signers = _iter_len_prefixed(signers_buf)
        if len(signers) != 1:
            raise AdbUpdateError(
                "signature_mismatch",
                f"APK signature block must have exactly one signer (found {len(signers)})",
            )

        signer = signers[0]
        sd_bytes, sp = _read_len_prefixed(signer, 0)
        outer_sdk: tuple[int, int] | None = None
        if scheme_id == _APK_SIG_V3_ID:
            if sp + 8 > len(signer):
                raise AdbUpdateError("signature_mismatch", "Truncated v3 signer SDK bounds")
            outer_sdk = struct.unpack_from("<ii", signer, sp)
            sp += 8
        sigs_buf, sp = _read_len_prefixed(signer, sp)
        pub_der, sp = _read_len_prefixed(signer, sp)
        if sp != len(signer):
            raise AdbUpdateError("signature_mismatch", "Trailing bytes in APK signer entry")

        digs_buf, dp = _read_len_prefixed(sd_bytes, 0)
        certs_buf, dp = _read_len_prefixed(sd_bytes, dp)
        if scheme_id == _APK_SIG_V3_ID:
            if dp + 8 > len(sd_bytes):
                raise AdbUpdateError("signature_mismatch", "Truncated v3 signed SDK bounds")
            signed_sdk = struct.unpack_from("<ii", sd_bytes, dp)
            dp += 8
            if signed_sdk != outer_sdk:
                raise AdbUpdateError("signature_mismatch", "APK v3 outer and signed SDK bounds disagree")
            signed_min_sdk, signed_max_sdk = signed_sdk
            if signed_min_sdk < 1 or signed_min_sdk > 28 or signed_max_sdk != _ANDROID_MAX_SDK:
                raise AdbUpdateError(
                    "signature_mismatch",
                    f"APK v3 signer SDK range ({signed_min_sdk}..{signed_max_sdk}) does not cover supported Android TVs",
                )
        attrs_buf, dp = _read_len_prefixed(sd_bytes, dp)
        if scheme_id == _APK_SIG_V3_ID:
            if dp != len(sd_bytes):
                raise AdbUpdateError("signature_mismatch", "Trailing bytes in APK v3 signed data")
        else:
            if dp != len(sd_bytes) and sd_bytes[dp:] != b"\x00\x00\x00\x00":
                raise AdbUpdateError("signature_mismatch", "Trailing bytes in APK v2 signed data")

        for attr in _iter_len_prefixed(attrs_buf):
            if len(attr) < 4:
                raise AdbUpdateError("signature_mismatch", "Truncated APK signed attribute")
            attr_id = struct.unpack_from("<I", attr, 0)[0]
            attr_val = attr[4:]
            if scheme_id == _APK_SIG_V2_ID and attr_id == _V2_STRIPPING_ATTR_ID:
                if len(attr_val) < 4:
                    raise AdbUpdateError("signature_mismatch", "Malformed v2 stripping protection attribute")
                req_scheme = struct.unpack_from("<I", attr_val, 0)[0]
                if req_scheme >= 3 and _APK_SIG_V3_ID not in scheme_blocks:
                    raise AdbUpdateError(
                        "signature_mismatch",
                        "APK v2 stripping protection requires a verified v3 block",
                    )
            if scheme_id == _APK_SIG_V3_ID and attr_id == _V3_PROOF_OF_ROTATION_ATTR_ID:
                raise AdbUpdateError(
                    "signature_mismatch",
                    "Unexpected v3 key rotation lineage under single-signer policy",
                )

        certs = _iter_len_prefixed(certs_buf)
        if not certs:
            raise AdbUpdateError("signature_mismatch", "APK signer has no X.509 certificate")

        leaf_cert_der = certs[0]
        if hashlib.sha256(leaf_cert_der).hexdigest() != want_cert_sha256:
            raise AdbUpdateError(
                "signature_mismatch",
                "APK signing certificate does not match Herald's pinned release key",
            )
        cert = x509.load_der_x509_certificate(leaf_cert_der)
        pub_key = cert.public_key()
        if pub_key.public_bytes(Encoding.DER, PublicFormat.SubjectPublicKeyInfo) != pub_der:
            raise AdbUpdateError("signature_mismatch", "APK signer public key does not match certificate")

        # Parse digests and signatures preserving exact algorithm order (matching Android's rules).
        digest_algs: list[int] = []
        signed_digests: dict[int, bytes] = {}
        for d_item in _iter_len_prefixed(digs_buf):
            if len(d_item) < 8:
                raise AdbUpdateError("signature_mismatch", "Truncated APK digest entry")
            d_alg = struct.unpack_from("<I", d_item, 0)[0]
            d_val, d_end = _read_len_prefixed(d_item, 4)
            if d_end != len(d_item):
                raise AdbUpdateError("signature_mismatch", "Malformed APK digest entry")
            if d_alg in signed_digests:
                raise AdbUpdateError("signature_mismatch", "Duplicate APK digest algorithm")
            digest_algs.append(d_alg)
            signed_digests[d_alg] = d_val

        sig_algs: list[int] = []
        sig_entries: list[tuple[int, bytes]] = []
        seen_sig_algs: set[int] = set()
        for s_item in _iter_len_prefixed(sigs_buf):
            if len(s_item) < 8:
                raise AdbUpdateError("signature_mismatch", "Truncated APK signature entry")
            s_alg = struct.unpack_from("<I", s_item, 0)[0]
            sig_bytes, s_end = _read_len_prefixed(s_item, 4)
            if s_end != len(s_item):
                raise AdbUpdateError("signature_mismatch", "Malformed APK signature entry")
            if s_alg in seen_sig_algs:
                raise AdbUpdateError("signature_mismatch", "Duplicate APK signature algorithm")
            seen_sig_algs.add(s_alg)
            sig_algs.append(s_alg)
            sig_entries.append((s_alg, sig_bytes))

        if not sig_algs or sig_algs != digest_algs:
            raise AdbUpdateError(
                "signature_mismatch",
                "APK signature and digest algorithm lists do not match",
            )

        verified_algs = 0
        for s_alg, sig_bytes in sig_entries:
            if s_alg not in _SUPPORTED_SIG_ALGS:
                continue
            if not _verify_signer_signature(pub_key, s_alg, sig_bytes, sd_bytes):
                raise AdbUpdateError("signature_mismatch", "APK cryptographic signature verification failed")

            _, hash_cls, _ = _SUPPORTED_SIG_ALGS[s_alg]
            hname = hash_cls.name
            if hname not in digest_cache:
                digest_cache[hname] = _compute_apk_chunked_digest(
                    data, blk_off, cd_off, eocd_off, hash_cls
                )
            if digest_cache[hname] != signed_digests[s_alg]:
                raise AdbUpdateError("signature_mismatch", "APK content digest does not match signature")
            verified_algs += 1

        if verified_algs == 0:
            raise AdbUpdateError("signature_mismatch", "APK has no supported v2/v3 signature algorithm")


def _parse_apk_manifest(raw: bytes) -> tuple[str, str, set[str], set[str]]:
    """Parse Android binary XML (AXML) AndroidManifest.xml into (package, versionName, services, permissions)."""
    if len(raw) < 8:
        raise ValueError("truncated AXML header")
    ctype, hdr_sz, file_sz = struct.unpack_from("<HHI", raw, 0)
    if ctype != 0x0003 or hdr_sz < 8 or file_sz > len(raw):
        raise ValueError("invalid AXML header")

    pos = hdr_sz
    end = file_sz
    strings: list[str] = []
    res_ids: list[int] = []
    stack: list[str] = []
    manifest_seen = 0
    package: str | None = None
    version_name: str | None = None
    services: set[str] = set()
    permissions: set[str] = set()

    def _str(idx: int) -> str | None:
        if 0 <= idx < len(strings):
            return strings[idx]
        return None

    while pos + 8 <= end:
        t, hsz, csz = struct.unpack_from("<HHI", raw, pos)
        if hsz < 8 or csz < hsz or pos + csz > end:
            raise ValueError("malformed AXML chunk")
        if t == 0x0001:  # RES_STRING_POOL_TYPE
            if csz < 28:
                raise ValueError("truncated AXML string pool")
            str_cnt, _style_cnt, flags, str_start, _style_start = struct.unpack_from("<IIIII", raw, pos + 8)
            utf8 = bool(flags & (1 << 8))
            off_end = pos + hsz + str_cnt * 4
            if off_end > pos + csz:
                raise ValueError("truncated AXML string offsets")
            offsets = struct.unpack_from(f"<{str_cnt}I", raw, pos + hsz)
            pool_base = pos + str_start
            chunk_end = pos + csz
            for off in offsets:
                p = pool_base + off
                if p >= chunk_end:
                    raise ValueError("AXML string offset out of bounds")
                if utf8:
                    b0 = raw[p]
                    p += 1
                    if b0 & 0x80:
                        p += 1
                    if p >= chunk_end:
                        raise ValueError("truncated UTF-8 AXML string length")
                    blen = raw[p]
                    p += 1
                    if blen & 0x80:
                        if p >= chunk_end:
                            raise ValueError("truncated UTF-8 AXML string length")
                        blen = ((blen & 0x7F) << 8) | raw[p]
                        p += 1
                    if p + blen > chunk_end:
                        raise ValueError("truncated UTF-8 AXML string")
                    strings.append(raw[p : p + blen].decode("utf-8"))
                else:
                    if p + 2 > chunk_end:
                        raise ValueError("truncated UTF-16 AXML string length")
                    clen = struct.unpack_from("<H", raw, p)[0]
                    p += 2
                    if clen & 0x8000:
                        if p + 2 > chunk_end:
                            raise ValueError("truncated UTF-16 AXML string length")
                        clen = ((clen & 0x7FFF) << 16) | struct.unpack_from("<H", raw, p)[0]
                        p += 2
                    if p + clen * 2 > chunk_end:
                        raise ValueError("truncated UTF-16 AXML string")
                    strings.append(raw[p : p + clen * 2].decode("utf-16le"))
        elif t == 0x0180:  # RES_XML_RESOURCE_MAP_TYPE
            cnt = (csz - hsz) // 4
            res_ids = list(struct.unpack_from(f"<{cnt}I", raw, pos + hsz))
        elif t == 0x0102:  # RES_XML_START_ELEMENT_TYPE
            if pos + hsz + 20 > pos + csz:
                raise ValueError("truncated AXML start element")
            _ns_idx, name_idx, attr_start, attr_size, attr_cnt = struct.unpack_from("<iiHHH", raw, pos + hsz)
            tag = _str(name_idx) or ""
            ap = pos + hsz + attr_start
            if attr_size < 20 or ap + attr_size * attr_cnt > pos + csz:
                raise ValueError("truncated AXML attributes")

            def _read_attrs() -> list[tuple[str | None, str, int | None, str | None]]:
                parsed = []
                cur = ap
                for _ in range(attr_cnt):
                    a_ns, a_name, a_raw, _a_sz, _zero, a_type, a_data = struct.unpack_from("<iiiHBBI", raw, cur)
                    cur += attr_size
                    ns_str = _str(a_ns) if a_ns >= 0 else None
                    name_str = _str(a_name) or ""
                    rid = res_ids[a_name] if 0 <= a_name < len(res_ids) else None
                    val: str | None = None
                    if a_type == 0x03:
                        val = _str(a_data)
                    elif a_raw >= 0:
                        val = _str(a_raw)
                    parsed.append((ns_str, name_str, rid, val))
                return parsed

            if not stack and tag == "manifest":
                manifest_seen += 1
                for ns_str, name_str, rid, val in _read_attrs():
                    if ns_str is None and name_str == "package" and isinstance(val, str):
                        package = val
                    elif (rid == _ATTR_ID_VERSION_NAME or (ns_str == _ANDROID_NS and name_str == "versionName")) and isinstance(val, str):
                        version_name = val
            elif stack == ["manifest"] and tag == "uses-permission":
                for ns_str, name_str, rid, val in _read_attrs():
                    if (rid == _ATTR_ID_NAME or (ns_str == _ANDROID_NS and name_str == "name")) and isinstance(val, str):
                        permissions.add(val)
            elif stack == ["manifest", "application"] and tag == "service":
                for ns_str, name_str, rid, val in _read_attrs():
                    if (rid == _ATTR_ID_NAME or (ns_str == _ANDROID_NS and name_str == "name")) and isinstance(val, str):
                        services.add(val)
                    elif (rid == _ATTR_ID_PERMISSION or (ns_str == _ANDROID_NS and name_str == "permission")) and isinstance(val, str):
                        permissions.add(val)
            stack.append(tag)
        elif t == 0x0103:  # RES_XML_END_ELEMENT_TYPE
            if stack:
                stack.pop()
        pos += csz

    if manifest_seen != 1 or not package or not version_name:
        raise ValueError("APK AndroidManifest.xml is missing manifest package or versionName")
    return package, version_name, services, permissions


def verify_apk_file(
    apk_path: Path,
    expected_sha256: str,
    expected_cert_sha256: str = RELEASE_CERT_SHA256,
    *,
    expected_version: str | None = None,
    expected_edition: str | None = None,
) -> str:
    """Verify downloaded APK SHA-256, cryptographic v2/v3 release signature, and signed manifest."""
    expected = (expected_sha256 or "").strip().lower()
    if not _SHA256_RE.match(expected):
        raise AdbUpdateError("checksum_mismatch", "Invalid expected SHA-256 digest")

    data = apk_path.read_bytes()
    actual = hashlib.sha256(data).hexdigest()
    if actual != expected:
        raise AdbUpdateError(
            "checksum_mismatch",
            f"APK SHA-256 mismatch (expected {expected[:12]}…, got {actual[:12]}…)",
        )

    try:
        _verify_apk_v2_v3_signature(data, expected_cert_sha256.strip().lower())
    except AdbUpdateError:
        raise
    except Exception as exc:
        raise AdbUpdateError("signature_mismatch", f"Could not verify APK signature: {exc}") from exc

    try:
        with zipfile.ZipFile(apk_path, "r") as zf:
            manifest_infos = [info for info in zf.infolist() if info.filename == "AndroidManifest.xml"]
            if len(manifest_infos) != 1:
                raise AdbUpdateError(
                    "manifest_mismatch",
                    f"APK must contain exactly one AndroidManifest.xml (found {len(manifest_infos)})",
                )
            manifest_raw = zf.read(manifest_infos[0])
        pkg, ver_name, services, permissions = _parse_apk_manifest(manifest_raw)
    except AdbUpdateError:
        raise
    except Exception as exc:
        raise AdbUpdateError("manifest_mismatch", f"Could not parse signed AndroidManifest.xml: {exc}") from exc

    if pkg != _PACKAGE_ID:
        raise AdbUpdateError("manifest_mismatch", f"APK package mismatch (got {pkg!r}, expected {_PACKAGE_ID!r})")
    if _FORBIDDEN_INSTALL_PERMISSION in permissions:
        raise AdbUpdateError("manifest_mismatch", "APK unexpectedly declares REQUEST_INSTALL_PACKAGES")
    if expected_version is not None and ver_name != expected_version:
        raise AdbUpdateError(
            "manifest_mismatch",
            f"APK version mismatch (got {ver_name!r}, expected {expected_version!r})",
        )
    if expected_edition is not None:
        has_shortcut = bool(services & _SHORTCUT_SERVICE_NAMES)
        if expected_edition == "remote_shortcut" and not has_shortcut:
            raise AdbUpdateError(
                "manifest_mismatch",
                "Expected Remote shortcut edition APK, but MonitorShortcut service is absent",
            )
        if expected_edition == "standard" and has_shortcut:
            raise AdbUpdateError(
                "manifest_mismatch",
                "Expected Standard edition APK, but MonitorShortcut service is present",
            )
        if expected_edition == "standard":
            if bool(services & _TV_STATE_SERVICE_NAMES):
                raise AdbUpdateError(
                    "manifest_mismatch",
                    "Expected Standard edition APK, but TvStateNotificationListener service is present",
                )
            forbidden_std = sorted(permissions & _FORBIDDEN_STANDARD_PERMISSIONS)
            if forbidden_std:
                raise AdbUpdateError(
                    "manifest_mismatch",
                    f"Expected Standard edition APK, but restricted permission is present: {forbidden_std[0]}",
                )

    return actual


def _parse_sidecar(text: str, filename: str) -> str:
    for line in text.splitlines():
        stripped = line.strip()
        if not stripped:
            continue
        parts = stripped.split()
        if len(parts) >= 2:
            digest = parts[0].lower()
            name = parts[-1].lstrip("*")
            if _SHA256_RE.match(digest) and name == filename:
                return digest
    raise AdbUpdateError("checksum_mismatch", f"Checksum sidecar did not list {filename}")


def _validate_download_url(url: str, *, require_https: bool, check_github_host: bool, label: str) -> None:
    parsed = urlsplit(url)
    scheme = (parsed.scheme or "").lower()
    host = (parsed.hostname or "").lower()
    if scheme not in ("http", "https") or not host:
        raise AdbUpdateError("download_failed", f"{label} URL is invalid")
    if require_https and scheme != "https":
        raise AdbUpdateError("download_failed", f"{label} redirect downgraded from HTTPS")
    if check_github_host:
        if host != "github.com" and not host.endswith(".githubusercontent.com"):
            raise AdbUpdateError("download_failed", f"{label} redirected outside GitHub ({host})")


@asynccontextmanager
async def _open_checked_download(
    session,
    url: str,
    *,
    timeout: aiohttp.ClientTimeout,
    require_https: bool,
    check_github_host: bool,
    label: str,
    max_redirects: int = MAX_DOWNLOAD_REDIRECTS,
):
    """Issue a GET enforcing scheme/host policy BEFORE sending each redirect hop."""
    current = url
    hops = 0
    while True:
        _validate_download_url(
            current,
            require_https=require_https,
            check_github_host=check_github_host,
            label=label,
        )
        resp = await session.get(current, timeout=timeout, allow_redirects=False)
        if resp.status in _REDIRECT_STATUSES:
            loc = (resp.headers.get("Location") or "").strip()
            resp.close()
            if not loc:
                raise AdbUpdateError("download_failed", f"{label} redirect missing Location header")
            hops += 1
            if hops > max_redirects:
                raise AdbUpdateError("download_failed", f"{label} exceeded redirect limit")
            current = urljoin(current, loc)
            continue
        try:
            yield resp
        finally:
            resp.close()
        return


async def async_download_verified_apk(
    hass,
    version: str,
    edition: str,
    dest_dir: Path,
    *,
    base_url: str = RELEASE_DOWNLOAD_BASE,
    expected_cert_sha256: str = RELEASE_CERT_SHA256,
    release_tag: str | None = None,
) -> tuple[Path, str]:
    """Download APK + .sha256 sidecar from GitHub Releases and verify both before returning."""
    filename = apk_filename(version, edition)
    base = base_url.rstrip("/")
    require_https = base.startswith("https://")
    check_github_host = base == RELEASE_DOWNLOAD_BASE
    tag = release_tag or f"v{version}"
    if not valid_release_tag(tag, version):
        raise AdbUpdateError("invalid_version", "Invalid release tag")
    sidecar_url = f"{base}/{tag}/{filename}.sha256"
    apk_url = f"{base}/{tag}/{filename}"
    session = async_get_clientsession(hass)
    timeout = aiohttp.ClientTimeout(total=DOWNLOAD_TIMEOUT_S)

    try:
        async with _open_checked_download(
            session,
            sidecar_url,
            timeout=timeout,
            require_https=require_https,
            check_github_host=check_github_host,
            label="Checksum",
        ) as resp:
            if resp.status != 200:
                raise AdbUpdateError(
                    "download_failed",
                    f"Could not download release checksum (HTTP {resp.status})",
                )
            sidecar_buf = bytearray()
            async for chunk in resp.content.iter_chunked(1024):
                sidecar_buf.extend(chunk)
                if len(sidecar_buf) > MAX_SIDECAR_BYTES:
                    raise AdbUpdateError("download_failed", "Checksum sidecar exceeds size limit")
            expected_sha = _parse_sidecar(sidecar_buf.decode("utf-8", errors="strict"), filename)
    except AdbUpdateError:
        raise
    except (aiohttp.ClientError, TimeoutError, UnicodeDecodeError) as exc:
        raise AdbUpdateError("download_failed", f"Checksum download failed: {exc}") from exc

    dest_path = dest_dir / filename
    try:
        async with _open_checked_download(
            session,
            apk_url,
            timeout=timeout,
            require_https=require_https,
            check_github_host=check_github_host,
            label="APK",
        ) as resp:
            if resp.status != 200:
                raise AdbUpdateError(
                    "download_failed",
                    f"Could not download release APK (HTTP {resp.status})",
                )
            total = 0
            fd = os.open(dest_path, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
            try:
                with os.fdopen(fd, "wb") as out:
                    async for chunk in resp.content.iter_chunked(65536):
                        total += len(chunk)
                        if total > MAX_APK_BYTES:
                            raise AdbUpdateError("download_failed", "Release APK exceeds 25 MiB limit")
                        out.write(chunk)
            except Exception:
                dest_path.unlink(missing_ok=True)
                raise
    except AdbUpdateError:
        raise
    except (aiohttp.ClientError, TimeoutError, OSError) as exc:
        dest_path.unlink(missing_ok=True)
        raise AdbUpdateError("download_failed", f"APK download failed: {exc}") from exc

    verified_sha = await hass.async_add_executor_job(
        lambda: verify_apk_file(
            dest_path,
            expected_sha,
            expected_cert_sha256,
            expected_version=version,
            expected_edition=edition,
        )
    )
    return dest_path, verified_sha


class AdbConnectionClosed(ConnectionError):
    """The other end closed the ADB connection."""


def closed_by_peer(exc: BaseException) -> bool:
    """True for AdbConnectionClosed, and for the AdbUpdateError that `_connect_adb` raised from one."""
    return isinstance(exc, AdbConnectionClosed) or isinstance(exc.__cause__, AdbConnectionClosed)


def adb_shell_version() -> str | None:
    """The version of the adb-shell library in use, or None while no ADB connection has loaded it."""
    version = getattr(sys.modules.get("adb_shell"), "__version__", None)
    return version if isinstance(version, str) else None


def _default_device_factory(host: str, port: int):
    from adb_shell.adb_device_async import AdbDeviceAsync
    from adb_shell.transport.tcp_transport_async import TcpTransportAsync

    class _Transport(TcpTransportAsync):
        async def connect(self, transport_timeout_s):
            await super().connect(transport_timeout_s)
            # A connection can die without a word, for example in a router. Nothing else ends the button stream then.
            probe_when_quiet(getattr(self, "_writer", None))

        async def bulk_read(self, numbytes, transport_timeout_s):
            data = await super().bulk_read(numbytes, transport_timeout_s)
            if numbytes > 0 and not data:
                # adb-shell 0.4.4 repeats an empty read at once, without yielding, until its read timeout:
                # that stops Home Assistant's event loop (issue 20). No data means the other end closed.
                raise AdbConnectionClosed("ADB connection closed")
            return data

    return AdbDeviceAsync(_Transport(host, port))


def _load_signer(key_path: str):
    from adb_shell.auth.sign_pythonrsa import PythonRSASigner

    try:
        return PythonRSASigner.FromRSAKeyPath(key_path)
    except Exception as exc:
        raise AdbUpdateError("invalid_adb_key", f"Could not load ADB key: {exc}") from exc


async def _connect_adb_wireless(
    hass,
    host: str,
    key_path: str,
    *,
    tls_port: int | None = None,
    tls_guid: str | None = None,
    retry_after_pair: bool = False,
    device_factory=None,
):
    from . import adb_tls

    if retry_after_pair and _POST_PAIR_INITIAL_DELAY_S > 0:
        # Give Android's AdbDebuggingManager time to flush /data/misc/adb/adb_keys before the first TLS connect.
        await asyncio.sleep(_POST_PAIR_INITIAL_DELAY_S)

    async def _connect_once(exclude_ports: frozenset[int]):
        resolved_port, source = await adb_tls.async_resolve_wireless_port(
            hass,
            host,
            guid=tls_guid,
            manual_port=tls_port,
            exclude_ports=exclude_ports,
        )
        try:
            return await adb_tls.async_connect_stls(
                hass,
                host,
                resolved_port,
                key_path,
                transport_timeout_s=10.0,
                read_timeout_s=15.0,
                device_factory=device_factory,
            ), resolved_port
        except AdbUpdateError as exc:
            if exc.code == "adb_connect_failed" and not closed_by_peer(exc):
                # Android changes the port whenever Wireless debugging starts, so a cached or typed port can be dead.
                # Try one fresh discovery without it, then the manual port.
                refreshed = await adb_tls.async_discover_wireless_port(
                    hass,
                    host,
                    guid=tls_guid,
                    exclude_ports=exclude_ports | {resolved_port},
                )
                if refreshed is not None:
                    return await adb_tls.async_connect_stls(
                        hass,
                        host,
                        refreshed,
                        key_path,
                        transport_timeout_s=10.0,
                        read_timeout_s=15.0,
                        device_factory=device_factory,
                    ), refreshed
                if tls_port is not None and tls_port != resolved_port and tls_port not in exclude_ports:
                    return await adb_tls.async_connect_stls(
                        hass,
                        host,
                        tls_port,
                        key_path,
                        transport_timeout_s=10.0,
                        read_timeout_s=15.0,
                        device_factory=device_factory,
                    ), tls_port
            exc._wireless_port = resolved_port  # internal only, never logged or exposed
            raise

    delays = _POST_PAIR_RETRY_DELAYS if retry_after_pair else ()
    failed_mdns_ports: set[int] = set()
    for idx in range(len(delays) + 1):
        try:
            dev, _used = await _connect_once(frozenset(failed_mdns_ports))
            return dev
        except AdbUpdateError as exc:
            if (
                not retry_after_pair
                or idx >= len(delays)
                or exc.code not in ("adb_auth_required", "adb_connect_failed", "adb_wireless_not_found")
            ):
                raise
            failed_port = getattr(exc, "_wireless_port", None)
            if (
                exc.code == "adb_connect_failed"
                and isinstance(failed_port, int)
                and failed_port != tls_port
            ):
                failed_mdns_ports.add(failed_port)
            await asyncio.sleep(delays[idx])


async def _connect_adb(
    hass,
    host: str,
    port: int,
    key_path: str,
    device_factory=None,
    *,
    mode: str = ADB_MODE_CLASSIC,
    tls_port: int | None = None,
    tls_guid: str | None = None,
    retry_after_pair: bool = False,
):
    if normalize_adb_mode(mode) == ADB_MODE_WIRELESS:
        return await _connect_adb_wireless(
            hass,
            host,
            key_path,
            tls_port=tls_port,
            tls_guid=tls_guid,
            retry_after_pair=retry_after_pair,
            device_factory=device_factory,
        )

    signer = await hass.async_add_executor_job(_load_signer, key_path)
    factory = device_factory or _default_device_factory
    dev = factory(host, port)
    try:
        ok = await dev.connect(
            rsa_keys=[signer],
            transport_timeout_s=10.0,
            auth_timeout_s=ADB_AUTH_TIMEOUT_S,
            read_timeout_s=15.0,
        )
    except asyncio.CancelledError:
        await _close_adb(dev)
        raise
    except (TimeoutError, asyncio.TimeoutError) as exc:
        await _close_adb(dev)
        raise AdbUpdateError(
            "adb_auth_required",
            "ADB connection timed out. Accept 'Allow USB debugging?' on your TV (or close any competing ADB connection) and retry.",
        ) from exc
    except Exception as exc:
        await _close_adb(dev)
        msg = str(exc).lower()
        if type(exc).__name__ == "TcpTimeoutException" or "timed out" in msg:
            raise AdbUpdateError(
                "adb_auth_required",
                "ADB connection timed out. Accept 'Allow USB debugging?' on your TV (or close any competing ADB connection) and retry.",
            ) from exc
        if "auth" in msg or "rsa" in msg or "sign" in msg:
            raise AdbUpdateError(
                "adb_auth_required",
                "TV rejected ADB authorization. Accept 'Allow USB debugging?' on your TV and retry.",
            ) from exc
        raise AdbUpdateError(
            "adb_connect_failed",
            f"Could not connect to ADB on {host}:{port}: {exc}. If this TV only offers Wireless debugging, choose Wireless debugging instead.",
        ) from exc

    if not ok:
        await _close_adb(dev)
        raise AdbUpdateError(
            "adb_auth_required",
            "TV did not authorize the ADB connection. Accept 'Allow USB debugging?' on your TV and retry.",
        )
    return dev


async def _close_adb(dev) -> None:
    try:
        await dev.close()
    except Exception:
        pass


async def probe_tcp(host: str, port: int, timeout: float = 5.0) -> str:
    """Open and close a plain TCP connection: "open", "refused" (host up, nothing listening) or "unreachable"."""
    try:
        _reader, writer = await asyncio.wait_for(asyncio.open_connection(host, port), timeout)
    except ConnectionRefusedError:
        return "refused"
    except (OSError, asyncio.TimeoutError, TimeoutError, ValueError):
        return "unreachable"
    writer.close()
    try:
        await writer.wait_closed()
    except Exception:
        pass
    return "open"


async def _verify_paired_tv_identity(
    box, configured_edition: str, *, upgrade_to: str | None = None, wait_while_busy: bool = False
) -> tuple[str, str]:
    """Perform a fresh pinned /v1/info check confirming paired TV identity and resolving edition."""
    expected_id = getattr(box.entry, "unique_id", None)
    if not isinstance(expected_id, str) or not expected_id:
        raise AdbUpdateError("identity_mismatch", "TV entry is missing its paired device identifier")
    try:
        info = await box.request("GET", "info")
    except ApiError as exc:
        raise AdbUpdateError(
            "identity_mismatch",
            f"Could not verify paired TV identity over pinned HTTPS before updating: {exc.error}",
        ) from exc
    if not isinstance(info, dict) or info.get("app") != "herald" or info.get("id") != expected_id:
        raise AdbUpdateError(
            "identity_mismatch",
            "The device at this TV's address did not match the paired Herald TV identity",
        )
    edition = resolve_edition(configured_edition, info.get("edition"))
    if upgrade_to is not None:
        installed, candidate = version_parts(info.get("version")), version_parts(upgrade_to)
        if info.get("edition") != configured_edition or not installed or not candidate or installed >= candidate:
            raise AdbUpdateError("update_changed", "The TV edition changed or the update is no longer newer")
    # Older TV apps don't report busy.
    if wait_while_busy and info.get("busy") is True:
        raise AdbUpdateError("tv_busy", "Herald is showing or playing something on this TV")
    return expected_id, edition


# TCL closes apps in the background and blocks their start at boot unless both are allowed.
# Other brands know neither or only the second one, so the answers don't matter.
KEEP_RUNNING_COMMANDS = (
    f"cmd appops set {_PACKAGE_ID} android:auto_start allow",
    f"dumpsys deviceidle whitelist +{_PACKAGE_ID}",
)


async def _keep_running(dev) -> None:
    for command in KEEP_RUNNING_COMMANDS:
        try:
            await dev.shell(command, read_timeout_s=10.0)
        except Exception as exc:
            _LOGGER.debug("Herald background permission not set (%s)", type(exc).__name__)


# Android 12+ refuses a foreground-service start from a broadcast to a stopped app
# (ForegroundServiceStartNotAllowedException); a 10 s deviceidle temp allowlist from the shell lifts that.
# ";" so older Android, where the allowlist is not needed, still gets the broadcast.
RESTART_COMMAND = (
    f"cmd deviceidle tempwhitelist -d 10000 {_PACKAGE_ID}; "
    f"am broadcast -a {_PACKAGE_ID}.action.ENABLE_RECEIVING -n {_PACKAGE_ID}/.ShellReceiver -f 32"
)


def _safe_adb_error(exc: Exception, mode: str, prefix: str) -> str:
    if normalize_adb_mode(mode) != ADB_MODE_WIRELESS:
        return f"{prefix}: {exc}"
    if isinstance(exc, AdbConnectionClosed):
        return f"{prefix}: ADB connection closed"
    return f"{prefix} ({type(exc).__name__})"


async def restart_receiver_over_adb(
    hass,
    host: str,
    port: int,
    key_path: str,
    *,
    mode: str = ADB_MODE_CLASSIC,
    tls_port: int | None = None,
    tls_guid: str | None = None,
    device_factory=None,
) -> str:
    """Ask Herald to start receiving again; -f 32 (FLAG_INCLUDE_STOPPED_PACKAGES) reaches a force-stopped app."""
    dev = await _connect_adb(
        hass,
        host,
        port,
        key_path,
        device_factory=device_factory,
        mode=mode,
        tls_port=tls_port,
        tls_guid=tls_guid,
    )
    try:
        await _keep_running(dev)
        out = await dev.shell(RESTART_COMMAND, read_timeout_s=15.0)
        return "ok" if "result=-1" in (out or "") else "refused"
    except AdbUpdateError:
        raise
    except Exception as exc:
        cause = exc if isinstance(exc, AdbConnectionClosed) or normalize_adb_mode(mode) != ADB_MODE_WIRELESS else None
        raise AdbUpdateError("adb_connect_failed", _safe_adb_error(exc, mode, "ADB shell failed")) from cause
    finally:
        await _close_adb(dev)


async def enable_shortcut_over_adb(
    hass,
    host: str,
    port: int,
    key_path: str,
    *,
    provider: str = "builtin",
    mode: str = ADB_MODE_CLASSIC,
    tls_port: int | None = None,
    tls_guid: str | None = None,
    device_factory=None,
) -> None:
    """Add the remote shortcut's service to Android's enabled accessibility services (shortcut_off repair).

    provider "builtin" is Herald's own MonitorShortcut (Remote shortcut edition); "addon" is the
    Herald Remote Keys add-on's RemoteKeysService. Any other provider is refused before connecting.
    """
    if not isinstance(provider, str) or provider not in _SHORTCUT_COMPONENTS:
        raise AdbUpdateError("invalid_provider", f"Unknown remote shortcut provider: {provider!r}")
    component, short = _SHORTCUT_COMPONENTS[provider]
    dev = await _connect_adb(
        hass,
        host,
        port,
        key_path,
        device_factory=device_factory,
        mode=mode,
        tls_port=tls_port,
        tls_guid=tls_guid,
    )
    try:
        out = await dev.shell("settings get secure enabled_accessibility_services", read_timeout_s=10.0)
        entries = [e for e in (out or "").strip().split(":") if e and e != "null"]
        others = [e for e in entries if e not in (component, short)]
        command = (
            f"settings put secure enabled_accessibility_services {shlex.quote(':'.join([*others, component]))}"
            " && settings put secure accessibility_enabled 1"
        )
        if len(others) != len(entries):
            # Android rebinds only when the value changes, so a listed but unbound shortcut is dropped first.
            # One shell call, so a dropped ADB connection can't stop between the drop and the re-add, and a
            # short pause so Android sees the drop before the shortcut comes back.
            drop = (
                f"settings put secure enabled_accessibility_services {shlex.quote(':'.join(others))}"
                if others
                else "settings delete secure enabled_accessibility_services"
            )
            command = f"{drop}; sleep 1; {command}"
        await dev.shell(command, read_timeout_s=15.0)
    except AdbUpdateError:
        raise
    except Exception as exc:
        cause = exc if isinstance(exc, AdbConnectionClosed) or normalize_adb_mode(mode) != ADB_MODE_WIRELESS else None
        raise AdbUpdateError("adb_connect_failed", _safe_adb_error(exc, mode, "ADB shell failed")) from cause
    finally:
        await _close_adb(dev)


OVERLAY_GRANT_COMMAND = f"appops set {_PACKAGE_ID} SYSTEM_ALERT_WINDOW allow"


async def grant_overlay_over_adb(
    hass,
    host: str,
    port: int,
    key_path: str,
    *,
    mode: str = ADB_MODE_CLASSIC,
    tls_port: int | None = None,
    tls_guid: str | None = None,
    device_factory=None,
) -> None:
    """Allow Herald's overlay over ADB, where Fire OS has no setting for it (overlay_missing repair)."""
    dev = await _connect_adb(
        hass,
        host,
        port,
        key_path,
        device_factory=device_factory,
        mode=mode,
        tls_port=tls_port,
        tls_guid=tls_guid,
    )
    try:
        await dev.shell(OVERLAY_GRANT_COMMAND, read_timeout_s=10.0)
        try:
            # Write the app-op to disk now, so a power cut soon after doesn't lose it.
            await dev.shell("cmd appops write-settings", read_timeout_s=10.0)
        except Exception:
            pass
        out = await dev.shell(f"appops get {_PACKAGE_ID} SYSTEM_ALERT_WINDOW", read_timeout_s=10.0)
        if "allow" not in (out or "").lower():
            raise AdbUpdateError("adb_grant_failed", "TV did not confirm SYSTEM_ALERT_WINDOW allow")
    except AdbUpdateError:
        raise
    except Exception as exc:
        cause = exc if isinstance(exc, AdbConnectionClosed) or normalize_adb_mode(mode) != ADB_MODE_WIRELESS else None
        raise AdbUpdateError("adb_connect_failed", _safe_adb_error(exc, mode, "ADB shell failed")) from cause
    finally:
        await _close_adb(dev)


USAGE_STATS_GRANT_COMMAND = f"appops set {_PACKAGE_ID} GET_USAGE_STATS allow"
MEDIA_LISTENER_COMPONENT = f"{_PACKAGE_ID}/{_PACKAGE_ID}.TvStateNotificationListener"


async def grant_usage_stats_over_adb(
    hass,
    host: str,
    port: int,
    key_path: str,
    *,
    mode: str = ADB_MODE_CLASSIC,
    tls_port: int | None = None,
    tls_guid: str | None = None,
    device_factory=None,
) -> None:
    """Allow Herald's foreground app tracking over ADB (usage_stats_missing repair)."""
    dev = await _connect_adb(
        hass,
        host,
        port,
        key_path,
        device_factory=device_factory,
        mode=mode,
        tls_port=tls_port,
        tls_guid=tls_guid,
    )
    try:
        await dev.shell(USAGE_STATS_GRANT_COMMAND, read_timeout_s=10.0)
        try:
            await dev.shell("cmd appops write-settings", read_timeout_s=10.0)
        except Exception:
            pass
        out = await dev.shell(f"appops get {_PACKAGE_ID} GET_USAGE_STATS", read_timeout_s=10.0)
        if "allow" not in (out or "").lower():
            raise AdbUpdateError("adb_grant_failed", "TV did not confirm GET_USAGE_STATS allow")
    except AdbUpdateError:
        raise
    except Exception as exc:
        cause = exc if isinstance(exc, AdbConnectionClosed) or normalize_adb_mode(mode) != ADB_MODE_WIRELESS else None
        raise AdbUpdateError("adb_connect_failed", _safe_adb_error(exc, mode, "ADB shell failed")) from cause
    finally:
        await _close_adb(dev)


def _has_media_listener(text: str | None) -> bool:
    raw = (text or "").strip()
    if not raw or raw == "null":
        return False
    return "TvStateNotificationListener" in raw


async def grant_media_listener_over_adb(
    hass,
    host: str,
    port: int,
    key_path: str,
    *,
    mode: str = ADB_MODE_CLASSIC,
    tls_port: int | None = None,
    tls_guid: str | None = None,
    device_factory=None,
) -> None:
    """Allow Herald's media-session listener over ADB (media_listener_missing repair)."""
    dev = await _connect_adb(
        hass,
        host,
        port,
        key_path,
        device_factory=device_factory,
        mode=mode,
        tls_port=tls_port,
        tls_guid=tls_guid,
    )
    try:
        try:
            await dev.shell(f"cmd notification allow_listener {MEDIA_LISTENER_COMPONENT}", read_timeout_s=10.0)
        except Exception:
            pass
        listed = await dev.shell("settings get secure enabled_notification_listeners", read_timeout_s=10.0)
        confirmed = _has_media_listener(listed)
        if not confirmed:
            try:
                dump = await dev.shell("dumpsys notification", read_timeout_s=10.0)
                confirmed = _has_media_listener(dump)
            except Exception:
                confirmed = False
        if not confirmed:
            entries = [e for e in (listed or "").strip().split(":") if e and e != "null"]
            short = f"{_PACKAGE_ID}/.TvStateNotificationListener"
            if MEDIA_LISTENER_COMPONENT not in entries and short not in entries:
                entries.append(MEDIA_LISTENER_COMPONENT)
            await dev.shell(
                f"settings put secure enabled_notification_listeners {shlex.quote(':'.join(entries))}",
                read_timeout_s=10.0,
            )
            listed = await dev.shell("settings get secure enabled_notification_listeners", read_timeout_s=10.0)
            confirmed = _has_media_listener(listed)
            if not confirmed:
                try:
                    dump = await dev.shell("dumpsys notification", read_timeout_s=10.0)
                    confirmed = _has_media_listener(dump)
                except Exception:
                    confirmed = False
        if not confirmed:
            raise AdbUpdateError("adb_grant_failed", "TV did not confirm TvStateNotificationListener access")
    except AdbUpdateError:
        raise
    except Exception as exc:
        cause = exc if isinstance(exc, AdbConnectionClosed) or normalize_adb_mode(mode) != ADB_MODE_WIRELESS else None
        raise AdbUpdateError("adb_connect_failed", _safe_adb_error(exc, mode, "ADB shell failed")) from cause
    finally:
        await _close_adb(dev)


async def test_adb_connection(
    hass,
    host: str,
    port: int,
    key_path: str,
    *,
    mode: str = ADB_MODE_CLASSIC,
    tls_port: int | None = None,
    tls_guid: str | None = None,
    retry_after_pair: bool = False,
    device_factory=None,
) -> str:
    """Verify LAN ADB connectivity and that Herald is installed on the target TV."""
    dev = await _connect_adb(
        hass,
        host,
        port,
        key_path,
        device_factory=device_factory,
        mode=mode,
        tls_port=tls_port,
        tls_guid=tls_guid,
        retry_after_pair=retry_after_pair,
    )
    try:
        out = await dev.shell(f"pm path {_PACKAGE_ID}", read_timeout_s=15.0)
        line = (out or "").strip().splitlines()[0].strip() if (out or "").strip() else ""
        if not line.startswith("package:/"):
            peer = host if normalize_adb_mode(mode) == ADB_MODE_WIRELESS else f"{host}:{port}"
            raise AdbUpdateError(
                "adb_connect_failed",
                f"Herald package ({_PACKAGE_ID}) was not found on {peer}",
            )
        return line[len("package:") :]
    except AdbUpdateError:
        raise
    except Exception as exc:
        cause = exc if isinstance(exc, AdbConnectionClosed) or normalize_adb_mode(mode) != ADB_MODE_WIRELESS else None
        raise AdbUpdateError("adb_connect_failed", _safe_adb_error(exc, mode, "ADB shell check failed")) from cause
    finally:
        await _close_adb(dev)


async def async_install_release(
    hass,
    box,
    version: str,
    configured_edition: str,
    adb_port: int,
    key_path: str,
    progress_cb: Callable[[int], None] | None = None,
    *,
    base_url: str = RELEASE_DOWNLOAD_BASE,
    expected_cert_sha256: str = RELEASE_CERT_SHA256,
    device_factory=None,
    wait_timeout_s: float = POST_INSTALL_WAIT_S,
    release_tag: str | None = None,
    automatic_allowed: Callable[[], bool] | None = None,
    wait_while_busy: bool = False,
    mode: str = ADB_MODE_CLASSIC,
    tls_port: int | None = None,
    tls_guid: str | None = None,
) -> str:
    """Verify paired TV identity, download & verify release APK, install via ADB, and confirm."""

    def report(pct: int) -> None:
        if progress_cb is not None:
            progress_cb(max(1, min(100, int(pct))))

    host = (box.entry.data or {}).get("host")
    if not isinstance(host, str) or not host:
        raise AdbUpdateError("adb_connect_failed", "TV entry is missing its network address")

    def check_permission() -> None:
        if automatic_allowed is not None and not automatic_allowed():
            raise AdbUpdateError("update_changed", "Automatic update cancelled")

    async def verify_target():
        check_permission()
        identity = await _verify_paired_tv_identity(
            box, configured_edition, upgrade_to=version if automatic_allowed is not None else None,
            wait_while_busy=wait_while_busy,
        )
        check_permission()
        return identity

    report(2)
    expected_id, edition = await verify_target()

    report(5)
    async with AsyncExitStack() as resources:
        tmp = resources.enter_context(tempfile.TemporaryDirectory(prefix="herald-adb-upd-"))
        apk_path, verified_sha = await async_download_verified_apk(
            hass,
            version,
            edition,
            Path(tmp),
            base_url=base_url,
            expected_cert_sha256=expected_cert_sha256,
            release_tag=release_tag,
        )
        check_permission()
        # Free the monitor's long-lived ADB connection only for the TV transfer.
        # Fire TV may accept just one ADB client. Resume on every exit path.
        if (monitor := getattr(box, "adb_remote", None)) is not None:
            await resources.enter_async_context(monitor.suspend())
            check_permission()
        report(10)
        dev = await _connect_adb(
            hass,
            host,
            adb_port,
            key_path,
            device_factory=device_factory,
            mode=mode,
            tls_port=tls_port,
            tls_guid=tls_guid,
        )
        try:
            # Verify Herald is installed on this ADB peer and re-verify paired TV identity before pushing.
            try:
                pre_path_out = await dev.shell(f"pm path {_PACKAGE_ID}", read_timeout_s=15.0)
            except Exception as exc:
                cause = exc if isinstance(exc, AdbConnectionClosed) or normalize_adb_mode(mode) != ADB_MODE_WIRELESS else None
                raise AdbUpdateError("adb_connect_failed", _safe_adb_error(exc, mode, "ADB pre-check failed")) from cause
            pre_path_line = (
                (pre_path_out or "").strip().splitlines()[0].strip() if (pre_path_out or "").strip() else ""
            )
            if not pre_path_line.startswith("package:/"):
                peer = host if normalize_adb_mode(mode) == ADB_MODE_WIRELESS else f"{host}:{adb_port}"
                raise AdbUpdateError(
                    "identity_mismatch",
                    f"Herald package ({_PACKAGE_ID}) is not installed on ADB peer {peer}",
                )
            recheck_id, recheck_edition = await verify_target()
            if recheck_id != expected_id or recheck_edition != edition:
                raise AdbUpdateError(
                    "identity_mismatch",
                    "Update stopped before the ADB transfer. The paired TV identity or edition changed.",
                )

            pushed_bytes = 0

            async def _push_progress(
                _device_path: str, bytes_written: int, total_bytes: int
            ) -> None:
                nonlocal pushed_bytes
                # adb_shell's AdbDeviceAsync._push passes per-chunk delta bytes_written and awaits this callback.
                if total_bytes > 0 and bytes_written > 0:
                    pushed_bytes += bytes_written
                    pct = 10 + int(60 * min(1.0, pushed_bytes / total_bytes))
                    report(pct)

            try:
                try:
                    await dev.push(
                        str(apk_path),
                        REMOTE_TMP_APK,
                        progress_callback=_push_progress,
                        read_timeout_s=30.0,
                    )
                except Exception as exc:
                    cause = exc if normalize_adb_mode(mode) != ADB_MODE_WIRELESS else None
                    raise AdbUpdateError("install_failed", _safe_adb_error(exc, mode, "Failed to push APK to TV")) from cause

                report(72)
                if automatic_allowed is not None and await verify_target() != (expected_id, edition):
                    raise AdbUpdateError("identity_mismatch", "TV changed before installation")
                try:
                    install_out = await dev.shell(
                        f"pm install -r {REMOTE_TMP_APK}",
                        read_timeout_s=ADB_INSTALL_TIMEOUT_S,
                        timeout_s=ADB_INSTALL_TIMEOUT_S,
                    )
                except Exception as exc:
                    cause = exc if normalize_adb_mode(mode) != ADB_MODE_WIRELESS else None
                    raise AdbUpdateError("install_failed", _safe_adb_error(exc, mode, "pm install failed")) from cause
            finally:
                try:
                    await dev.shell(f"rm -f {REMOTE_TMP_APK}", read_timeout_s=10.0)
                except Exception:
                    pass

            if "Success" not in (install_out or ""):
                detail = (install_out or "no output").strip().splitlines()[-1][:160]
                raise AdbUpdateError("install_failed", f"TV refused package install: {detail}")

            report(85)
            try:
                path_out = await dev.shell(f"pm path {_PACKAGE_ID}", read_timeout_s=15.0)
            except Exception as exc:
                cause = exc if normalize_adb_mode(mode) != ADB_MODE_WIRELESS else None
                raise AdbUpdateError("verify_failed", _safe_adb_error(exc, mode, "Failed to locate installed APK over ADB")) from cause
            path_line = (path_out or "").strip().splitlines()[0].strip() if (path_out or "").strip() else ""
            if not path_line.startswith("package:/"):
                raise AdbUpdateError("verify_failed", "Could not locate installed Herald APK after update")
            remote_apk = path_line[len("package:") :]
            if not _REMOTE_APK_PATH_RE.match(remote_apk):
                raise AdbUpdateError("verify_failed", "Installed Herald APK path failed safety check")
            try:
                sum_out = await dev.shell(f"sha256sum {shlex.quote(remote_apk)}", read_timeout_s=20.0)
            except Exception as exc:
                cause = exc if normalize_adb_mode(mode) != ADB_MODE_WIRELESS else None
                raise AdbUpdateError("verify_failed", _safe_adb_error(exc, mode, "Failed to checksum installed APK over ADB")) from cause
            remote_sha = ((sum_out or "").strip().split() or [""])[0].lower()
            if remote_sha != verified_sha:
                raise AdbUpdateError(
                    "verify_failed",
                    "Installed APK checksum on TV did not match the verified release",
                )

            await _keep_running(dev)
            report(92)
            deadline = time.monotonic() + max(1.0, wait_timeout_s)
            nudged = False
            start_ts = time.monotonic()
            while time.monotonic() < deadline:
                try:
                    info = await box.request("GET", "info")
                    if (
                        isinstance(info, dict)
                        and info.get("app") == "herald"
                        and info.get("id") == expected_id
                        and info.get("version") == version
                        and info.get("edition") == edition
                    ):
                        report(100)
                        return verified_sha
                except ApiError:
                    pass
                if not nudged and (time.monotonic() - start_ts) >= min(5.0, wait_timeout_s / 3.0):
                    nudged = True
                    try:
                        await dev.shell(RESTART_COMMAND, read_timeout_s=10.0)
                    except Exception:
                        pass
                await asyncio.sleep(0.5)
            raise AdbUpdateError(
                "verify_failed",
                f"APK installed on TV, but Herald did not confirm v{version} ({edition}) over HTTPS within {int(wait_timeout_s)}s",
            )
        finally:
            await _close_adb(dev)
