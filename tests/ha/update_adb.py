"""Offline tests for Track 2 Play-Protect-safe LAN ADB updater (adb_updater.py)."""

import asyncio
import datetime
import hashlib
import json
import struct
import tempfile
import threading
import zipfile
from pathlib import Path
from unittest.mock import AsyncMock, patch

from aiohttp import web
from cryptography import x509
from cryptography.hazmat.primitives import hashes
from cryptography.hazmat.primitives.asymmetric import ec, padding, rsa
from cryptography.hazmat.primitives.serialization import Encoding, PublicFormat
from cryptography.x509.oid import NameOID
from fake_herald import pair, run


def make_test_cert(kind: str = "rsa"):
    if kind == "ec":
        key = ec.generate_private_key(ec.SECP256R1())
    else:
        key = rsa.generate_private_key(public_exponent=65537, key_size=2048)
    subject = x509.Name([x509.NameAttribute(NameOID.COMMON_NAME, f"herald-test-{kind}")])
    now = datetime.datetime.now(datetime.timezone.utc)
    cert = (
        x509.CertificateBuilder()
        .subject_name(subject)
        .issuer_name(subject)
        .public_key(key.public_key())
        .serial_number(x509.random_serial_number())
        .not_valid_before(now - datetime.timedelta(days=1))
        .not_valid_after(now + datetime.timedelta(days=30))
        .sign(key, hashes.SHA256())
    )
    cert_sha = hashlib.sha256(cert.public_bytes(Encoding.DER)).hexdigest()
    return key, cert, cert_sha


def _lp(b: bytes) -> bytes:
    return struct.pack("<I", len(b)) + b


def _compute_chunked_digest(sections: tuple[bytes, ...], hash_name: str = "sha256") -> bytes:
    chunk_digests = []
    for sec in sections:
        if not sec:
            chunk_digests.append(hashlib.new(hash_name, b"\xa5" + struct.pack("<I", 0)).digest())
            continue
        for off in range(0, len(sec), 1024 * 1024):
            chunk = sec[off : off + 1024 * 1024]
            chunk_digests.append(
                hashlib.new(hash_name, b"\xa5" + struct.pack("<I", len(chunk)) + chunk).digest()
            )
    return hashlib.new(
        hash_name, b"\x5a" + struct.pack("<I", len(chunk_digests)) + b"".join(chunk_digests)
    ).digest()


def build_axml_manifest(
    package: str = "co.tbrkr.herald",
    version_name: str = "0.8.0",
    *,
    has_shortcut: bool = True,
    request_install: bool = False,
    has_tv_state_listener: bool = False,
    usage_stats: bool = False,
    service_permission: str | None = None,
    declared_permissions: tuple[str, ...] = (),
    uses_permissions: tuple[str, ...] = (),
    activities: tuple[str, ...] = (),
    services: tuple[tuple[str, str | None], ...] = (),
) -> bytes:
    """Build a minimal valid Android binary XML (AXML) AndroidManifest.xml.

    declared_permissions are <permission> elements, uses_permissions extra <uses-permission> elements,
    activities extra <activity> elements and services extra (name, permission or None) <service> elements.
    """
    android_ns = "http://schemas.android.com/apk/res/android"
    # First 3 strings map to Android resource IDs (name, versionName, permission).
    strings = ["name", "versionName", "permission", android_ns, "manifest", "package", package, version_name, "application", "service", ".HeraldService"]
    res_ids = [0x01010003, 0x0101021C, 0x01010006]

    def idx(s: str) -> int:
        if s not in strings:
            strings.append(s)
        return strings.index(s)

    if has_shortcut:
        idx(".MonitorShortcut")
    if has_tv_state_listener:
        idx(".TvStateNotificationListener")
    if service_permission:
        idx(service_permission)
        if not has_tv_state_listener:
            idx(".ExtraService")
    if request_install:
        idx("uses-permission")
        idx("android.permission.REQUEST_INSTALL_PACKAGES")
    if usage_stats:
        idx("uses-permission")
        idx("android.permission.PACKAGE_USAGE_STATS")
    for name in declared_permissions:
        idx("permission")
        idx(name)
    for name in uses_permissions:
        idx("uses-permission")
        idx(name)
    for name in activities:
        idx("activity")
        idx(name)
    for name, permission in services:
        idx(name)
        if permission:
            idx(permission)

    # Build UTF-16LE string pool
    encoded = []
    offsets = []
    cur = 0
    for s in strings:
        offsets.append(cur)
        u16 = s.encode("utf-16le")
        entry = struct.pack("<H", len(s)) + u16 + b"\x00\x00"
        encoded.append(entry)
        cur += len(entry)
    pool_data = b"".join(encoded)
    while len(pool_data) % 4:
        pool_data += b"\x00"
    sp_hdr_size = 28
    str_start = sp_hdr_size + 4 * len(strings)
    sp_size = str_start + len(pool_data)
    sp_chunk = (
        struct.pack("<HHI", 0x0001, sp_hdr_size, sp_size)
        + struct.pack("<IIIII", len(strings), 0, 0, str_start, 0)
        + struct.pack(f"<{len(strings)}I", *offsets)
        + pool_data
    )

    rm_chunk = struct.pack("<HHI", 0x0180, 8, 8 + 4 * len(res_ids)) + struct.pack(f"<{len(res_ids)}I", *res_ids)

    def start_el(tag: str, attrs: list[tuple[int, int, int]]) -> bytes:
        # attrs: (ns_idx, name_idx, val_str_idx)
        attr_bytes = b"".join(
            struct.pack("<iiiHBBI", ns_i, nm_i, val_i, 8, 0, 0x03, val_i) for ns_i, nm_i, val_i in attrs
        )
        hdr = struct.pack("<HHI", 0x0102, 16, 36 + len(attr_bytes)) + struct.pack("<Ii", 1, -1)
        ext = struct.pack("<iiHHHHHH", -1, idx(tag), 20, 20, len(attrs), 0, 0, 0)
        return hdr + ext + attr_bytes

    def end_el(tag: str) -> bytes:
        return struct.pack("<HHI", 0x0103, 16, 24) + struct.pack("<Ii", 1, -1) + struct.pack("<ii", -1, idx(tag))

    ns_i = idx(android_ns)
    body = bytearray()
    body += start_el("manifest", [(-1, idx("package"), idx(package)), (ns_i, idx("versionName"), idx(version_name))])
    if request_install:
        body += start_el("uses-permission", [(ns_i, idx("name"), idx("android.permission.REQUEST_INSTALL_PACKAGES"))])
        body += end_el("uses-permission")
    if usage_stats:
        body += start_el("uses-permission", [(ns_i, idx("name"), idx("android.permission.PACKAGE_USAGE_STATS"))])
        body += end_el("uses-permission")
    for name in declared_permissions:
        body += start_el("permission", [(ns_i, idx("name"), idx(name))])
        body += end_el("permission")
    for name in uses_permissions:
        body += start_el("uses-permission", [(ns_i, idx("name"), idx(name))])
        body += end_el("uses-permission")
    body += start_el("application", [])
    for name in activities:
        body += start_el("activity", [(ns_i, idx("name"), idx(name))])
        body += end_el("activity")
    body += start_el("service", [(ns_i, idx("name"), idx(".HeraldService"))])
    body += end_el("service")
    if has_shortcut:
        body += start_el("service", [(ns_i, idx("name"), idx(".MonitorShortcut"))])
        body += end_el("service")
    if has_tv_state_listener:
        svc_attrs = [(ns_i, idx("name"), idx(".TvStateNotificationListener"))]
        if service_permission:
            svc_attrs.append((ns_i, idx("permission"), idx(service_permission)))
        body += start_el("service", svc_attrs)
        body += end_el("service")
    elif service_permission:
        body += start_el("service", [(ns_i, idx("name"), idx(".ExtraService")), (ns_i, idx("permission"), idx(service_permission))])
        body += end_el("service")
    for name, permission in services:
        svc_attrs = [(ns_i, idx("name"), idx(name))]
        if permission:
            svc_attrs.append((ns_i, idx("permission"), idx(permission)))
        body += start_el("service", svc_attrs)
        body += end_el("service")
    body += end_el("application")
    body += end_el("manifest")

    total_sz = 8 + len(sp_chunk) + len(rm_chunk) + len(body)
    return struct.pack("<HHI", 0x0003, 8, total_sz) + sp_chunk + rm_chunk + bytes(body)


def _sign_alg(key, alg_id: int, signed_data: bytes) -> bytes:
    if alg_id == 0x0101:
        return key.sign(signed_data, padding.PSS(mgf=padding.MGF1(hashes.SHA256()), salt_length=32), hashes.SHA256())
    if alg_id == 0x0103:
        return key.sign(signed_data, padding.PKCS1v15(), hashes.SHA256())
    if alg_id == 0x0201:
        return key.sign(signed_data, ec.ECDSA(hashes.SHA256()))
    raise ValueError(f"unsupported test alg {alg_id:#x}")


def _make_signer(
    key,
    cert,
    top_digest: bytes,
    *,
    scheme: str,
    alg_ids: tuple[int, ...] = (0x0103,),
    digest_alg_ids: tuple[int, ...] | None = None,
    outer_sdk: tuple[int, int] = (24, 0x7FFFFFFF),
    signed_sdk: tuple[int, int] = (24, 0x7FFFFFFF),
    attrs: bytes = b"",
    v2_trailer: bytes = b"\x00\x00\x00\x00",
) -> bytes:
    d_algs = digest_alg_ids if digest_alg_ids is not None else alg_ids
    digests = _lp(b"".join(_lp(struct.pack("<I", a) + _lp(top_digest)) for a in d_algs))
    certs = _lp(_lp(cert.public_bytes(Encoding.DER)))
    if scheme == "v3":
        signed_data = digests + certs + struct.pack("<ii", *signed_sdk) + _lp(attrs)
    else:
        signed_data = digests + certs + _lp(attrs) + v2_trailer
    signatures = _lp(b"".join(_lp(struct.pack("<I", a) + _lp(_sign_alg(key, a, signed_data))) for a in alg_ids))
    pub_der = cert.public_key().public_bytes(Encoding.DER, PublicFormat.SubjectPublicKeyInfo)
    if scheme == "v3":
        return _lp(signed_data) + struct.pack("<ii", *outer_sdk) + signatures + _lp(pub_der)
    return _lp(signed_data) + signatures + _lp(pub_der)


def build_signed_apk(
    dest: Path,
    key,
    cert,
    *,
    extra_bytes: bytes = b"dex",
    package: str = "co.tbrkr.herald",
    version_name: str = "0.8.0",
    has_shortcut: bool = True,
    request_install: bool = False,
    has_tv_state_listener: bool = False,
    usage_stats: bool = False,
    service_permission: str | None = None,
    declared_permissions: tuple[str, ...] = (),
    uses_permissions: tuple[str, ...] = (),
    activities: tuple[str, ...] = (),
    services: tuple[tuple[str, str | None], ...] = (),
    schemes: tuple[str, ...] = ("v2", "v3"),
    alg_ids: tuple[int, ...] | None = None,
    digest_alg_ids: tuple[int, ...] | None = None,
    v3_outer_sdk: tuple[int, int] = (24, 0x7FFFFFFF),
    v3_signed_sdk: tuple[int, int] = (24, 0x7FFFFFFF),
    v3_key_cert=None,
    extra_v2_signer=None,
    duplicate_block_id: int | None = None,
    inject_v31: bool = False,
    v2_strip_attr: bool = False,
) -> str:
    """Build a valid ZIP APK with real binary AndroidManifest.xml and cryptographic v2/v3 blocks."""
    raw_zip = dest.with_suffix(".unsigned.apk")
    manifest_bytes = build_axml_manifest(
        package=package,
        version_name=version_name,
        has_shortcut=has_shortcut,
        request_install=request_install,
        has_tv_state_listener=has_tv_state_listener,
        usage_stats=usage_stats,
        service_permission=service_permission,
        declared_permissions=declared_permissions,
        uses_permissions=uses_permissions,
        activities=activities,
        services=services,
    )
    with zipfile.ZipFile(raw_zip, "w", compression=zipfile.ZIP_STORED) as zf:
        zf.writestr("AndroidManifest.xml", manifest_bytes)
        zf.writestr("classes.dex", extra_bytes)
    data = raw_zip.read_bytes()
    raw_zip.unlink()

    eocd_off = data.rfind(b"PK\x05\x06")
    _cd_size, cd_off = struct.unpack_from("<II", data, eocd_off + 12)
    contents = data[:cd_off]
    central_dir = data[cd_off:eocd_off]
    eocd = bytearray(data[eocd_off:])
    digest_eocd = bytearray(eocd)
    struct.pack_into("<I", digest_eocd, 16, cd_off)
    top_digest = _compute_chunked_digest((contents, central_dir, bytes(digest_eocd)))

    if alg_ids is None:
        alg_ids = (0x0201,) if isinstance(key, ec.EllipticCurvePrivateKey) else (0x0103,)

    pairs = []
    if "v2" in schemes:
        v2_attrs = _lp(struct.pack("<II", 0xBEEFF00D, 3)) if ("v3" in schemes or v2_strip_attr) else b""
        s_list = [
            _make_signer(
                key,
                cert,
                top_digest,
                scheme="v2",
                alg_ids=alg_ids,
                digest_alg_ids=digest_alg_ids,
                attrs=v2_attrs,
            )
        ]
        if extra_v2_signer is not None:
            ek, ecrt = extra_v2_signer
            e_alg = (0x0201,) if isinstance(ek, ec.EllipticCurvePrivateKey) else (0x0103,)
            s_list.append(_make_signer(ek, ecrt, top_digest, scheme="v2", alg_ids=e_alg))
        v2_val = _lp(b"".join(_lp(s) for s in s_list))
        pairs.append((0x7109871A, v2_val))
        if duplicate_block_id == 0x7109871A:
            pairs.append((0x7109871A, v2_val))

    if "v3" in schemes:
        vk, vc = v3_key_cert if v3_key_cert is not None else (key, cert)
        v3_algs = alg_ids if v3_key_cert is None else ((0x0201,) if isinstance(vk, ec.EllipticCurvePrivateKey) else (0x0103,))
        v3_s = _make_signer(
            vk,
            vc,
            top_digest,
            scheme="v3",
            alg_ids=v3_algs,
            digest_alg_ids=digest_alg_ids if v3_key_cert is None else None,
            outer_sdk=v3_outer_sdk,
            signed_sdk=v3_signed_sdk,
        )
        v3_val = _lp(_lp(v3_s))
        pairs.append((0xF05368C0, v3_val))
        if duplicate_block_id == 0xF05368C0:
            pairs.append((0xF05368C0, v3_val))

    if inject_v31:
        pairs.append((0x1B93AD61, b"\x00\x00\x00\x00"))

    pair_bytes = b"".join(struct.pack("<QI", 4 + len(v), pid) + v for pid, v in pairs)
    blk_size = len(pair_bytes) + 24
    sig_block = struct.pack("<Q", blk_size) + pair_bytes + struct.pack("<Q", blk_size) + b"APK Sig Block 42"

    new_cd_off = len(contents) + len(sig_block)
    struct.pack_into("<I", eocd, 16, new_cd_off)
    final_bytes = contents + sig_block + central_dir + bytes(eocd)
    dest.write_bytes(final_bytes)
    return hashlib.sha256(final_bytes).hexdigest()


async def release_checks(hass):
    from custom_components.herald import adb_updater as adb

    def release(tag, *editions, **options):
        version = tag[1:].split("-")[0]
        assets = []
        for edition in editions:
            name = adb.apk_filename(version, edition)
            for suffix in ("", ".sha256"):
                assets.append({"name": name + suffix, "state": "uploaded",
                               "browser_download_url": "https://untrusted.invalid/ignored"})
        return {"tag_name": tag, "published_at": "2026-12-01T00:00:00Z", "draft": False,
                "assets": assets, **options}

    standard, remote = "standard", "remote_shortcut"
    missing = release("v0.12.0", standard)
    missing["assets"].pop()
    incomplete = release("v0.13.0", remote)
    incomplete["assets"][0]["state"] = "new"
    index = [
        release("v0.10.2", standard, prerelease=True), release("v0.9.9", standard, remote),
        release("v0.11.0-rc.1", remote, prerelease=True), missing, incomplete,
        release("v1.0.0", standard, remote, draft=True), release("v2.0.0", standard, published_at=None),
        release("v3.0.0-rc/other", standard, prerelease=True), None, {"tag_name": "latest"},
        release("v4.0.0", assets=[{"name": "herald-4.0.0-remote-keys.apk", "state": "uploaded"}]),
    ]
    expected = {standard: adb.PublishedApk("0.10.2", "v0.10.2"),
                remote: adb.PublishedApk("0.11.0", "v0.11.0-rc.1")}
    assert adb._published_apks(index) == adb._published_apks(index[::-1]) == expected
    assert adb._published_apks(index + [release("v0.11.0", remote)])[remote].tag == "v0.11.0"
    for value in (None, "v0.8.0", "0.8", "0.8.0-rc.1", "0.8.0\n", "0.8.99999"):
        assert adb.version_parts(value) is None, value

    class Feed:
        status = 200
        calls = 0
        payload = json.dumps(index).encode()

        def get(self, url, **kwargs):
            assert url == "https://api.github.com/repos/iwinties/herald/releases?per_page=30"
            assert kwargs["allow_redirects"] is False and kwargs["timeout"].total == 20
            self.calls += 1
            return self

        async def __aenter__(self):
            self.content = self
            return self

        async def __aexit__(self, *args):
            pass

        async def iter_chunked(self, size):
            for i in range(0, len(self.payload), size):
                await asyncio.sleep(0)
                yield self.payload[i:i + size]

    feed = Feed()
    with patch.object(adb, "async_get_clientsession", return_value=feed):
        results = await asyncio.gather(*(adb.async_latest_apk(hass, ed) for ed in (standard, remote)))
        assert results == list(expected.values()) and feed.calls == 1
        hass.data["herald"].pop("apk_feed")
        for feed.status, feed.payload in ((302, b""), (429, b""), (200, b"{"), (200, b"{}"),
                                          (200, b"x" * (adb.MAX_RELEASES_BYTES + 1)), (200, b"[]")):
            try:
                await adb.async_latest_apk(hass, remote)
                raise AssertionError("invalid or incomplete release response")
            except adb.AdbUpdateError as exc:
                assert exc.code == "download_failed", exc.code
        hass.data["herald"].pop("apk_feed", None)
    print("PASS shared bounded official release feed, published prereleases, per-edition APK and checksum")


async def schedule_checks(hass, box):
    from homeassistant.helpers.entity_platform import async_get_platforms
    from homeassistant.util import dt as dt_util
    from custom_components.herald import adb_remote, adb_updater as adb, update

    entity = next(e for platform in async_get_platforms(hass, "herald") for e in platform.entities.values()
                  if isinstance(e, update.AppUpdate) and e.coordinator is box)
    saved_options, saved_data = box.entry.options, box.data
    original = entity.latest_version
    options = {**saved_options, "adb_update_enabled": True, "adb_edition": "standard"}

    async def configure(opts, edition="remote_shortcut", version="0.9.1"):
        box.data = {**saved_data, "edition": edition, "version": version}
        hass.config_entries.async_update_entry(box.entry, options=opts)
        box.async_update_listeners()
        await hass.async_block_till_done()

    def attributes():
        state = hass.states.get(entity.entity_id)
        if not box.last_update_success:
            # HA hides extra attributes on unavailable entities.
            assert state.state == "unavailable"
            return entity.extra_state_attributes
        return state.attributes

    def due_in(seconds):
        next_time = attributes()["next_automatic_check"]
        remaining = (dt_util.parse_datetime(next_time) - dt_util.utcnow()).total_seconds()
        assert seconds - 15 < remaining <= seconds, remaining

    async def fire(result, seconds=86400):
        entity._timer()
        entity._start_check(None)
        await entity._task
        assert attributes()["automatic_update_status"] == result, attributes()
        due_in(seconds)

    target = adb.PublishedApk("9.1.0", "v9.1.0-rc.1")
    try:
        with (patch.object(adb, "async_latest_apk", return_value=target) as lookup,
              patch.object(adb, "async_install_release") as install,
              patch.object(box, "async_refresh")):
            binding = {"host": box.entry.data["host"], "port": 5555, "node": "event1",
                       "identity": "a" * 64, "keys": ["KEY_RED"]}
            for opts in ({"adb_recovery_enabled": True}, {adb_remote.OPTION: binding},
                         {**options, "adb_auto_update_enabled": False}, {"adb_update_enabled": False}):
                await configure(opts)
                if adb_remote.OPTION in opts:
                    assert adb_remote.configured(box)
                assert not entity.auto_update and entity._timer is None
            for ed in ("play", "tizen", "webos", None, "unknown"):
                await configure(options, ed)
                assert not entity.auto_update and entity._timer is None, ed
            await configure(options)
            assert entity.auto_update and entity._timer is not None
            due_in(60)
            # A pre-existing entry has no automatic option. Keep its actual edition
            # even if the user has chosen the other edition for a manual install.
            await fire("updated")
            lookup.assert_awaited_once_with(hass, "remote_shortcut")
            install.assert_awaited_once()
            assert install.await_args.args[2:4] == ("9.1.0", "remote_shortcut")
            assert install.await_args.kwargs["release_tag"] == target.tag
            assert install.await_args.kwargs["automatic_allowed"]()
            assert entity.release_url.endswith("/v9.1.0-rc.1") and entity.latest_version == target.version
            assert entity.latest_version != original
            install.reset_mock()
            await entity.async_skip()
            await fire("skipped")
            await entity.async_clear_skipped()
            for version in ("9.1.0", "10.0.0"):
                await configure(options, version=version)
                await fire("current")
            await configure(options, version="unreported")
            await fire("attention")

            # Herald shows something: look again every 10 minutes, ask GitHub once, give up waiting after 24 hours.
            await configure(options)
            lookup.reset_mock()
            install.reset_mock()
            install.side_effect = adb.AdbUpdateError("tv_busy", "showing")
            await fire("waiting", 600)
            first = entity._waiting_since
            await fire("waiting", 600)
            assert entity._waiting_since == first and lookup.await_count == 1
            assert install.await_args.kwargs["wait_while_busy"] is True
            install.side_effect = adb.AdbUpdateError("adb_connect_failed", "gone")
            with patch.object(box, "async_note_adb"):
                await fire("retry", 3600)
            assert entity._waiting_since == first, "an unreachable TV does not start the 24 hours again"
            install.side_effect = None
            entity._waiting_since = first - datetime.timedelta(hours=24)
            await fire("updated")
            assert install.await_args.kwargs["wait_while_busy"] is False and entity._waiting_since is None
            # One automatic install at a time across TVs.
            install.reset_mock()
            async with hass.data["herald"]["adb_update_lock"]:
                entity._timer()
                entity._start_check(None)
                await asyncio.sleep(0.05)
                install.assert_not_awaited()
            await entity._task
            install.assert_awaited_once()
            install.reset_mock()
            await configure(options, "standard")
            lookup.reset_mock()
            box.last_update_success = False
            await fire("retry", 3600)
            box.last_update_success = True
            async with entity._install_lock:
                await fire("retry", 3600)
            lookup.assert_not_awaited()
            lookup.side_effect = adb.AdbUpdateError("download_failed", "unavailable")
            await fire("retry", 3600)
            lookup.side_effect = None
            with patch.object(adb, "ensure_adb_key", side_effect=adb.AdbUpdateError("invalid_adb_key", "missing")) as key:
                await fire("attention")
                assert key.await_args.kwargs["create"] is False
            install.assert_not_awaited()
            await fire("updated")
            assert install.await_args.args[3] == "standard"
            install.reset_mock()

            async def revoke(*_args):
                await configure({**options, "adb_auto_update_enabled": False})
                return target

            lookup.side_effect = revoke
            entity._timer()
            entity._start_check(None)
            await entity._task
            assert not entity.auto_update and entity._timer is None and entity._next_check is None
            assert entity.latest_version == original
            install.assert_not_awaited()
            await entity.async_install(None, False)
            assert install.await_args.args[2:4] == (original, "standard")
            assert install.await_args.kwargs["automatic_allowed"] is None
            assert install.await_args.kwargs["wait_while_busy"] is False
    finally:
        box.data, box.last_update_success = saved_data, True
        hass.config_entries.async_update_entry(box.entry, options=saved_options)
        box.async_update_listeners()
        await hass.async_block_till_done()
    print("PASS default-on ADB schedule, opt-out, edition preservation, skip, exclusions, retries and manual fallback")


async def reload_checks(hass, entry):
    from homeassistant.helpers.entity_platform import async_get_platforms
    from custom_components.herald import adb_updater as adb, update

    def current_entity():
        return next(e for p in async_get_platforms(hass, "herald") for e in p.entities.values()
                    if isinstance(e, update.AppUpdate) and e.coordinator.entry is entry)

    saved = entry.options
    options = {**saved, "adb_update_enabled": True}
    hass.config_entries.async_update_entry(entry, options=options)
    await hass.async_block_till_done()
    release = adb.PublishedApk("8.2.0", "v8.2.0-preview")
    old = current_entity()
    old._release = release
    await old.async_skip()
    assert old._timer and hass.states.get(old.entity_id).attributes["skipped_version"] == release.version
    assert await hass.config_entries.async_reload(entry.entry_id)
    await hass.async_block_till_done()
    entity = current_entity()
    assert entity is not old and old._timer is None and not old._attached
    assert entity.auto_update and entity._timer and entity.latest_version == release.version
    assert entity.release_url.endswith(release.tag)
    with (patch.object(adb, "async_latest_apk", return_value=release),
          patch.object(adb, "async_install_release") as install):
        entity._timer()
        entity._start_check(None)
        await entity._task
        assert entity.extra_state_attributes["automatic_update_status"] == "skipped"
        install.assert_not_awaited()
    await entity.async_clear_skipped()
    hass.config_entries.async_update_entry(entry, options={**options, "adb_auto_update_enabled": False})
    await hass.async_block_till_done()
    assert entity._timer is None
    assert await hass.config_entries.async_reload(entry.entry_id)
    await hass.async_block_till_done()
    assert not current_entity().auto_update and current_entity()._timer is None
    hass.config_entries.async_update_entry(entry, options=saved)
    await hass.async_block_till_done()
    print("PASS skipped prerelease and explicit opt-out survive HA reload and old timers are cancelled")


async def exercise(hass, a, b, root):
    from custom_components.herald import adb_updater, pro

    box = (await pair(hass, a)).runtime_data
    key_a, cert_a, cert_a_sha = make_test_cert("rsa")
    key_b, cert_b, _cert_b_sha = make_test_cert("rsa")
    key_ec, cert_ec, cert_ec_sha = make_test_cert("ec")

    # 1. Edition resolution rules (fail closed on Play and unknown auto)
    assert adb_updater.resolve_edition("auto", "remote_shortcut") == "remote_shortcut"
    assert adb_updater.resolve_edition("auto", "standard") == "standard"
    assert adb_updater.resolve_edition("standard", None) == "standard"
    for cfg, tv_ed, want_code in [
        ("auto", "play", "unsupported_edition"),
        ("standard", "play", "unsupported_edition"),
        ("auto", None, "edition_unknown"),
    ]:
        try:
            adb_updater.resolve_edition(cfg, tv_ed)
            assert False, f"expected {want_code}"
        except adb_updater.AdbUpdateError as exc:
            assert exc.code == want_code, exc.code
            if want_code == "edition_unknown":
                assert "pre-0.7.0" in exc.message, exc.message
    print("PASS adb_updater resolves editions and fails closed on play or pre-0.7.0 auto")

    # 2. Lazy fingerprint read, serialized concurrent keygen + MD5 fingerprint, and config-dir allowlist
    await release_checks(hass)
    try:
        await adb_updater.ensure_adb_key(hass, create=False)
        raise AssertionError("background updates must not generate keys")
    except adb_updater.AdbUpdateError as exc:
        assert exc.code == "invalid_adb_key"
    assert await adb_updater.read_existing_key_fingerprint(hass) is None
    results = await asyncio.gather(
        adb_updater.ensure_adb_key(hass),
        adb_updater.ensure_adb_key(hass),
        adb_updater.ensure_adb_key(hass),
    )
    key_path, fp = results[0]
    assert all(r == (key_path, fp) for r in results), results
    assert Path(key_path).is_file() and Path(f"{key_path}.pub").is_file()
    assert (Path(key_path).stat().st_mode & 0o777) == 0o600
    assert (Path(f"{key_path}.pub").stat().st_mode & 0o777) == 0o644
    assert not list(Path(key_path).parent.glob(".herald_adbkey*.tmp*"))
    assert len(fp.split(":")) == 16 and fp == fp.upper(), fp
    assert await adb_updater.read_existing_key_fingerprint(hass) == fp
    key_path2, fp2 = await adb_updater.ensure_adb_key(hass, key_path)
    assert (key_path2, fp2) == (key_path, fp)
    for bad_path in ("/etc/passwd", "/nonexistent/adbkey", str(Path(hass.config.path(".storage/missing")))):
        try:
            await adb_updater.ensure_adb_key(hass, bad_path)
            assert False, f"expected invalid_adb_key for {bad_path}"
        except adb_updater.AdbUpdateError as exc:
            assert exc.code == "invalid_adb_key", exc.code
    print("PASS adb_updater serializes concurrent 0600 ADB keygen and enforces config-dir allowlist")

    # 3. Independent Android apksigner-generated v2/v3 fixtures + real built out/*.apk positive & swapped-edition checks
    fixtures_dir = Path(__file__).resolve().parent / "fixtures"
    for fname, edition in [
        ("apksigner-v2v3-rsa-standard.apk", "standard"),
        ("apksigner-v2v3-ec-shortcut.apk", "remote_shortcut"),
    ]:
        fpath = fixtures_dir / fname
        fcert = (fixtures_dir / f"{fpath.stem}.cert_sha256").read_text(encoding="utf-8").strip()
        fsha = hashlib.sha256(fpath.read_bytes()).hexdigest()
        assert (
            adb_updater.verify_apk_file(
                fpath, fsha, fcert, expected_version="0.8.0", expected_edition=edition
            )
            == fsha
        )
        wrong_ed = "remote_shortcut" if edition == "standard" else "standard"
        try:
            adb_updater.verify_apk_file(
                fpath, fsha, fcert, expected_version="0.8.0", expected_edition=wrong_ed
            )
            assert False, f"expected manifest_mismatch for swapped edition on {fname}"
        except adb_updater.AdbUpdateError as exc:
            assert exc.code == "manifest_mismatch", exc.code

    def _extract_v2_leaf_cert_sha256(apk_bytes: bytes) -> str:
        eocd_off = apk_bytes.rfind(b"PK\x05\x06")
        _cd_sz, cd_off = struct.unpack_from("<II", apk_bytes, eocd_off + 12)
        blk_sz = struct.unpack_from("<Q", apk_bytes, cd_off - 24)[0]
        p = cd_off - (blk_sz + 8) + 8
        end = cd_off - 24
        while p < end:
            plen = struct.unpack_from("<Q", apk_bytes, p)[0]
            p += 8
            pid = struct.unpack_from("<I", apk_bytes, p)[0]
            pval = apk_bytes[p + 4 : p + plen]
            p += plen
            if pid == 0x7109871A:
                s_buf, _ = adb_updater._read_len_prefixed(pval, 0)
                signer0 = adb_updater._iter_len_prefixed(s_buf)[0]
                sd, _ = adb_updater._read_len_prefixed(signer0, 0)
                _, dp = adb_updater._read_len_prefixed(sd, 0)
                certs_buf, _ = adb_updater._read_len_prefixed(sd, dp)
                return hashlib.sha256(adb_updater._iter_len_prefixed(certs_buf)[0]).hexdigest()
        raise AssertionError("built APK missing v2 signing block")

    repo_root = Path(__file__).resolve().parents[2]
    has_release_manifest = any((repo_root / "out").glob("herald-*.release.json"))
    for built_name, built_ed in [("herald.apk", "standard"), ("herald-remote-shortcut.apk", "remote_shortcut")]:
        bpath = repo_root / "out" / built_name
        if bpath.is_file():
            raw = bpath.read_bytes()
            bsha = hashlib.sha256(raw).hexdigest()
            built_cert = _extract_v2_leaf_cert_sha256(raw)
            if has_release_manifest:
                assert built_cert == adb_updater.RELEASE_CERT_SHA256, "release build must use pinned cert"
            elif built_cert != adb_updater.RELEASE_CERT_SHA256:
                # Ephemeral CI signing keys MUST be rejected against the pinned release certificate.
                try:
                    adb_updater.verify_apk_file(
                        bpath, bsha, adb_updater.RELEASE_CERT_SHA256, expected_edition=built_ed
                    )
                    assert False, f"expected signature_mismatch for ephemeral-signed {built_name}"
                except adb_updater.AdbUpdateError as exc:
                    assert exc.code == "signature_mismatch", exc.code
            assert (
                adb_updater.verify_apk_file(bpath, bsha, built_cert, expected_edition=built_ed)
                == bsha
            )
            wrong_ed = "remote_shortcut" if built_ed == "standard" else "standard"
            try:
                adb_updater.verify_apk_file(bpath, bsha, built_cert, expected_edition=wrong_ed)
                assert False, f"expected manifest_mismatch on real {built_name}"
            except adb_updater.AdbUpdateError as exc:
                assert exc.code == "manifest_mismatch", exc.code
    print("PASS adb_updater verifies real apksigner v2/v3 RSA & EC fixtures and real built APKs")

    # 4. Strict single-signer APK v2/v3 policy & manifest negative cases
    with tempfile.TemporaryDirectory() as td:
        td_path = Path(td)
        good_apk = td_path / "herald-0.8.0-remote-shortcut.apk"
        good_sha = build_signed_apk(good_apk, key_a, cert_a, extra_bytes=b"dex" * 20000, has_shortcut=True)
        assert (
            adb_updater.verify_apk_file(
                good_apk, good_sha, cert_a_sha, expected_version="0.8.0", expected_edition="remote_shortcut"
            )
            == good_sha
        )

        # PLAN-20261215-remote-keys-addon T06: Herald with the Remote Keys bridge is still a Herald update;
        # the Herald Remote Keys add-on (co.tbrkr.herald.remote) is never accepted as one.
        bridge = "co.tbrkr.herald.permission.REMOTE_BRIDGE"
        host_bridge = {
            "declared_permissions": (bridge,),
            "uses_permissions": (bridge,),
            "activities": (".SettingsActivity", ".ShortcutActivity"),
            "services": ((".RemoteBridgeService", bridge),),
        }
        for has_shortcut, edition in ((False, "standard"), (True, "remote_shortcut")):
            bridged_apk = td_path / f"bridged-{edition}.apk"
            bridged_sha = build_signed_apk(bridged_apk, key_a, cert_a, has_shortcut=has_shortcut, **host_bridge)
            for want in (None, edition):
                assert adb_updater.verify_apk_file(
                    bridged_apk, bridged_sha, cert_a_sha, expected_version="0.8.0", expected_edition=want
                ) == bridged_sha
        addon_apk = td_path / "herald-0.8.0-remote-keys.apk"
        addon_sha = build_signed_apk(
            addon_apk, key_a, cert_a,
            package="co.tbrkr.herald.remote",
            has_shortcut=False,
            uses_permissions=(bridge,),
            activities=(".SetupActivity",),
            services=((".RemoteKeysService", "android.permission.BIND_ACCESSIBILITY_SERVICE"),),
        )
        for want in (None, "standard", "remote_shortcut"):
            try:
                adb_updater.verify_apk_file(
                    addon_apk, addon_sha, cert_a_sha, expected_version="0.8.0", expected_edition=want
                )
                assert False, f"expected manifest_mismatch for the add-on APK as a Herald update ({want})"
            except adb_updater.AdbUpdateError as exc:
                assert exc.code == "manifest_mismatch" and "co.tbrkr.herald.remote" in exc.message, exc.message
        print("PASS a Herald APK with the Remote Keys bridge verifies; the add-on APK is refused as a Herald update")

        # Positive RSA-PSS and ECDSA P-256 v2+v3 builds
        pss_apk = td_path / "pss.apk"
        pss_sha = build_signed_apk(pss_apk, key_a, cert_a, alg_ids=(0x0101, 0x0103), has_shortcut=False)
        assert (
            adb_updater.verify_apk_file(
                pss_apk, pss_sha, cert_a_sha, expected_version="0.8.0", expected_edition="standard"
            )
            == pss_sha
        )
        ec_apk = td_path / "ec.apk"
        ec_sha = build_signed_apk(ec_apk, key_ec, cert_ec, has_shortcut=True)
        assert (
            adb_updater.verify_apk_file(
                ec_apk, ec_sha, cert_ec_sha, expected_version="0.8.0", expected_edition="remote_shortcut"
            )
            == ec_sha
        )

        # Negative signature policy tests
        sig_cases = [
            ("wrong_cert", dict(key=key_b, cert=cert_b)),
            ("v3_sdk_mismatch", dict(key=key_a, cert=cert_a, v3_outer_sdk=(24, 0x7FFFFFFF), v3_signed_sdk=(28, 0x7FFFFFFF))),
            ("v3_narrow_max_sdk", dict(key=key_a, cert=cert_a, v3_outer_sdk=(24, 30), v3_signed_sdk=(24, 30))),
            ("alg_order_mismatch", dict(key=key_a, cert=cert_a, alg_ids=(0x0101, 0x0103), digest_alg_ids=(0x0103, 0x0101))),
            ("untrusted_v3_fallback", dict(key=key_a, cert=cert_a, v3_key_cert=(key_b, cert_b))),
            ("untrusted_v2_with_pinned_v3", dict(key=key_b, cert=cert_b, v3_key_cert=(key_a, cert_a))),
            ("multi_signer_v2", dict(key=key_a, cert=cert_a, schemes=("v2",), extra_v2_signer=(key_b, cert_b))),
            ("dup_v2", dict(key=key_a, cert=cert_a, duplicate_block_id=0x7109871A)),
            ("dup_v3", dict(key=key_a, cert=cert_a, duplicate_block_id=0xF05368C0)),
            ("v31_injected", dict(key=key_a, cert=cert_a, inject_v31=True)),
            ("v3_stripped", dict(key=key_a, cert=cert_a, schemes=("v2",), v2_strip_attr=True)),
        ]
        for label, kw in sig_cases:
            p = td_path / f"{label}.apk"
            s = build_signed_apk(p, **kw)
            try:
                adb_updater.verify_apk_file(p, s, cert_a_sha)
                assert False, f"expected signature_mismatch for {label}"
            except adb_updater.AdbUpdateError as exc:
                assert exc.code == "signature_mismatch", (label, exc.code, exc.message)

        # Positive remote-shortcut APK carrying TV-state permission and notification listener service
        sc_tv_apk = td_path / "shortcut_tv_state.apk"
        sc_tv_sha = build_signed_apk(
            sc_tv_apk,
            key_a,
            cert_a,
            has_shortcut=True,
            usage_stats=True,
            has_tv_state_listener=True,
            service_permission="android.permission.BIND_NOTIFICATION_LISTENER_SERVICE",
        )
        assert (
            adb_updater.verify_apk_file(
                sc_tv_apk, sc_tv_sha, cert_a_sha, expected_version="0.8.0", expected_edition="remote_shortcut"
            )
            == sc_tv_sha
        )

        # Negative manifest tests
        for label, kw, exp_ver, exp_ed in [
            ("wrong_pkg", dict(package="com.evil.herald"), "0.8.0", "remote_shortcut"),
            ("wrong_ver", dict(version_name="0.9.0"), "0.8.0", "remote_shortcut"),
            ("swapped_std", dict(has_shortcut=False), "0.8.0", "remote_shortcut"),
            ("swapped_sc", dict(has_shortcut=True), "0.8.0", "standard"),
            ("forbidden_perm", dict(request_install=True), "0.8.0", "remote_shortcut"),
            ("std_usage_stats", dict(has_shortcut=False, usage_stats=True), "0.8.0", "standard"),
            ("std_watch_next", dict(has_shortcut=False, uses_permissions=("android.permission.READ_TV_LISTINGS",)), "0.8.0", "standard"),
            ("std_tv_listener", dict(has_shortcut=False, has_tv_state_listener=True), "0.8.0", "standard"),
            (
                "std_notif_listener_perm",
                dict(has_shortcut=False, service_permission="android.permission.BIND_NOTIFICATION_LISTENER_SERVICE"),
                "0.8.0",
                "standard",
            ),
        ]:
            p = td_path / f"{label}.apk"
            s = build_signed_apk(p, key_a, cert_a, **kw)
            try:
                adb_updater.verify_apk_file(p, s, cert_a_sha, expected_version=exp_ver, expected_edition=exp_ed)
                assert False, f"expected manifest_mismatch for {label}"
            except adb_updater.AdbUpdateError as exc:
                assert exc.code == "manifest_mismatch", (label, exc.code)

        # Tampered byte & unsigned copied-cert ZIP fail
        tampered_apk = td_path / "tampered.apk"
        tbytes = bytearray(good_apk.read_bytes())
        idx = tbytes.find(b"dexdex")
        assert idx > 0
        tbytes[idx] ^= 0xFF
        tampered_apk.write_bytes(bytes(tbytes))
        try:
            adb_updater.verify_apk_file(tampered_apk, hashlib.sha256(bytes(tbytes)).hexdigest(), cert_a_sha)
            assert False, "expected signature_mismatch on tampered APK"
        except adb_updater.AdbUpdateError as exc:
            assert exc.code == "signature_mismatch", exc.code

        copied_cert_apk = td_path / "copied-cert.apk"
        with zipfile.ZipFile(copied_cert_apk, "w") as zf:
            zf.writestr("AndroidManifest.xml", build_axml_manifest())
            zf.writestr("META-INF/HERALD.RSA", cert_a.public_bytes(Encoding.DER))
        try:
            adb_updater.verify_apk_file(copied_cert_apk, hashlib.sha256(copied_cert_apk.read_bytes()).hexdigest(), cert_a_sha)
            assert False, "expected signature_mismatch on unsigned ZIP"
        except adb_updater.AdbUpdateError as exc:
            assert exc.code == "signature_mismatch", exc.code
        print("PASS adb_updater enforces strict single-signer v2/v3 policy and signed AXML manifest checks")

        # 5. Pre-request redirect enforcement (download + Pro exchange), partial sidecar reads, and size cap
        state = {"oversized": False, "redirect_mode": None, "trap_hits": 0, "chunked_sidecar": False}
        apk_bytes = good_apk.read_bytes()
        sidecar_text = f"{good_sha}  herald-0.8.0-remote-shortcut.apk\n"

        async def handle_release(req):
            name = req.match_info["name"]
            if state["redirect_mode"] == "downgrade":
                return web.Response(status=302, headers={"Location": f"http://127.0.0.1:{port}/trap"})
            if state["redirect_mode"] == "loop":
                return web.Response(status=302, headers={"Location": req.path})
            if state["redirect_mode"] == "hop" and not req.path.startswith("/hopped/"):
                return web.Response(status=302, headers={"Location": f"/hopped{req.path}"})
            if name.endswith(".sha256"):
                if state["chunked_sidecar"]:
                    resp = web.StreamResponse(status=200)
                    await resp.prepare(req)
                    for i in range(0, len(sidecar_text), 7):
                        await resp.write(sidecar_text[i : i + 7].encode("utf-8"))
                        await asyncio.sleep(0)
                    await resp.write_eof()
                    return resp
                return web.Response(text=sidecar_text)
            if state["oversized"]:
                resp = web.StreamResponse(status=200)
                await resp.prepare(req)
                chunk = b"x" * (1024 * 1024)
                for _ in range(26):
                    await resp.write(chunk)
                await resp.write_eof()
                return resp
            return web.Response(body=apk_bytes)

        async def handle_trap(req):
            state["trap_hits"] += 1
            return web.Response(status=200, text="trap")

        async def handle_pro_redirect(req):
            return web.Response(status=307, headers={"Location": f"http://127.0.0.1:{port}/trap"})

        app = web.Application()
        app.router.add_get("/v{ver}/{name}", handle_release)
        app.router.add_get("/hopped/v{ver}/{name}", handle_release)
        app.router.add_get("/trap", handle_trap)
        app.router.add_post("/trap", handle_trap)
        app.router.add_post("/v1/exchange", handle_pro_redirect)
        runner = web.AppRunner(app)
        await runner.setup()
        site = web.TCPSite(runner, "127.0.0.1", 0)
        await site.start()
        port = site._server.sockets[0].getsockname()[1]
        base_url = f"http://127.0.0.1:{port}"
        try:
            # Pro license exchange rejects redirects BEFORE forwarding the key
            orig_pro_url = pro.PRO_BASE_URL
            pro.PRO_BASE_URL = base_url
            try:
                try:
                    await pro.async_exchange_key(hass, "POLAR-SECRET-KEY-123")
                    assert False, "expected cannot_connect on exchange redirect"
                except ValueError as exc:
                    assert str(exc) == "cannot_connect", exc
                assert state["trap_hits"] == 0, "Pro exchange followed redirect!"
            finally:
                pro.PRO_BASE_URL = orig_pro_url

            # Download pre-request redirect checks (unit check on _open_checked_download enforcing HTTPS/GitHub BEFORE next GET)
            from homeassistant.helpers.aiohttp_client import async_get_clientsession

            sess = async_get_clientsession(hass)
            # First hop is local http (require_https=False), redirects to http://127.0.0.1/trap; with check_github_host=True on redirect:
            state["redirect_mode"] = "downgrade"
            try:
                async with adb_updater._open_checked_download(
                    sess,
                    f"{base_url}/v0.8.0/herald-0.8.0-remote-shortcut.apk.sha256",
                    timeout=adb_updater.aiohttp.ClientTimeout(total=10),
                    require_https=False,
                    check_github_host=False,
                    label="Test",
                ) as _:
                    pass
                # Now verify that when _validate_download_url rejects the Location target, trap gets 0 hits!
                state["trap_hits"] = 0
                orig_validate = adb_updater._validate_download_url

                def _reject_trap(u, **kw):
                    if u.endswith("/trap"):
                        raise adb_updater.AdbUpdateError("download_failed", "blocked redirect")
                    return orig_validate(u, **kw)

                adb_updater._validate_download_url = _reject_trap
                try:
                    async with adb_updater._open_checked_download(
                        sess,
                        f"{base_url}/v0.8.0/herald-0.8.0-remote-shortcut.apk.sha256",
                        timeout=adb_updater.aiohttp.ClientTimeout(total=10),
                        require_https=False,
                        check_github_host=False,
                        label="Checksum",
                    ) as _:
                        assert False, "expected blocked redirect"
                except adb_updater.AdbUpdateError as exc:
                    assert exc.code == "download_failed", exc.code
                finally:
                    adb_updater._validate_download_url = orig_validate
                assert state["trap_hits"] == 0, "Rejected download redirect still hit target!"
            finally:
                state["redirect_mode"] = None

            # Direct HTTPS/GitHub URL validation rejects non-GitHub hosts and HTTP downgrades
            for bad_u in ("http://github.com/iwinties/herald/a", "https://evil.example/a"):
                try:
                    adb_updater._validate_download_url(bad_u, require_https=True, check_github_host=True, label="APK")
                    assert False, f"expected rejection for {bad_u}"
                except adb_updater.AdbUpdateError as exc:
                    assert exc.code == "download_failed", exc.code

            # Redirect loop fails cleanly
            state["redirect_mode"] = "loop"
            try:
                await adb_updater.async_download_verified_apk(
                    hass, "0.8.0", "remote_shortcut", td_path, base_url=base_url, expected_cert_sha256=cert_a_sha
                )
                assert False, "expected download_failed on redirect loop"
            except adb_updater.AdbUpdateError as exc:
                assert exc.code == "download_failed", exc.code
            state["redirect_mode"] = None

            # Chunked multi-packet sidecar + valid redirect hop succeed
            state["redirect_mode"] = "hop"
            state["chunked_sidecar"] = True
            dl_path, dl_sha = await adb_updater.async_download_verified_apk(
                hass, "0.8.0", "remote_shortcut", td_path, base_url=base_url, expected_cert_sha256=cert_a_sha
            )
            assert dl_sha == good_sha and dl_path.is_file()
            state["redirect_mode"] = None
            state["chunked_sidecar"] = False

            # Oversized APK rejected
            state["oversized"] = True
            try:
                await adb_updater.async_download_verified_apk(
                    hass, "0.8.0", "remote_shortcut", td_path, base_url=base_url, expected_cert_sha256=cert_a_sha
                )
                assert False, "expected download_failed on oversized APK"
            except adb_updater.AdbUpdateError as exc:
                assert exc.code == "download_failed", exc.code
            state["oversized"] = False
            print("PASS downloads & Pro exchange enforce pre-request redirect policy and full sidecar reads")

            # 6. Pre-push TV identity binding, legacy 0.6.3 explicit edition upgrade, and post-install confirmation
            commands = []
            progress = []
            expected_tv_id = box.entry.unique_id
            orig_request = box.request

            class TcpTimeoutException(Exception):
                pass

            class FakeAdbDevice:
                connect_count = 0
                push_count = 0

                def __init__(self, host, port_num, fail_install=False, fail_push=False, fail_auth=False, timeout_connect=False):
                    self.host = host
                    self.port = port_num
                    self.fail_install = fail_install
                    self.fail_push = fail_push
                    self.fail_auth = fail_auth
                    self.timeout_connect = timeout_connect
                    self.closed = False

                async def connect(self, **kwargs):
                    FakeAdbDevice.connect_count += 1
                    if self.timeout_connect:
                        raise TcpTimeoutException("Reading from 127.0.0.1:5555 timed out (15.0 seconds)")
                    if self.fail_auth:
                        return False
                    return True

                async def push(self, local_path, device_path, progress_callback=None, **kwargs):
                    FakeAdbDevice.push_count += 1
                    commands.append(("push", device_path))
                    size = Path(local_path).stat().st_size
                    first_half = size // 2
                    second_half = size - first_half
                    if progress_callback:
                        await progress_callback(device_path, first_half, size)
                    if self.fail_push:
                        raise RuntimeError("socket reset mid-push")
                    if progress_callback:
                        await progress_callback(device_path, second_half, size)

                async def shell(self, cmd, **kwargs):
                    commands.append(("shell", cmd))
                    if cmd.startswith("pm install"):
                        return "Failure [INSTALL_FAILED_TEST]" if self.fail_install else "Success\n"
                    if cmd.startswith("pm path"):
                        return "package:/data/app/co.tbrkr.herald/base.apk\n"
                    if cmd.startswith("sha256sum"):
                        return f"{good_sha}  /data/app/co.tbrkr.herald/base.apk\n"
                    if "am broadcast" in cmd:
                        return "Broadcast completed: result=-1\n"
                    return ""

                async def close(self):
                    self.closed = True

            loop_thread = threading.get_ident()

            class StagingDirectory(tempfile.TemporaryDirectory):
                def __init__(self, *args, **kwargs):
                    super().__init__(*args, **kwargs)
                    staging.append(("created", threading.get_ident()))

                def cleanup(self):
                    super().cleanup()
                    assert not Path(self.name).exists()
                    staging.append(("removed", threading.get_ident()))

            async def automatic_install(versions, edition="remote_shortcut", *, revoke=False, busy=(), wait=True):
                commands.clear()
                shows = iter(busy)
                checks = iter(versions)
                staging.clear()

                async def fresh_info(method, path, *args, **kwargs):
                    assert (method, path) == ("GET", "info")
                    info = {"app": "herald", "id": expected_tv_id, "version": next(checks), "edition": edition}
                    shown = next(shows, None)
                    return info if shown is None else {**info, "busy": shown}

                def device(host, port):
                    assert box.adb_remote._suspended == 1
                    return FakeAdbDevice(host, port)

                try:
                    with patch.object(box, "request", side_effect=fresh_info), patch.object(
                        adb_updater.tempfile, "TemporaryDirectory", StagingDirectory
                    ):
                        return await adb_updater.async_install_release(
                            hass, box, "0.8.0", "remote_shortcut", 5555, key_path,
                            base_url=base_url, expected_cert_sha256=cert_a_sha,
                            device_factory=device, wait_timeout_s=2,
                            automatic_allowed=lambda: not (revoke and any(op == "push" for op, _ in commands)),
                            wait_while_busy=wait,
                        )
                finally:
                    assert box.adb_remote._suspended == 0
                    if staging:
                        assert [event for event, _ in staging] == ["created", "removed"], staging
                        # good-test: cleanup used to call scandir on the HA loop.
                        assert all(thread != loop_thread for _, thread in staging), staging

            staging = []
            assert await automatic_install(["0.7.0"] * 3 + ["0.8.0"]) == good_sha
            assert staging
            assert sum(cmd.startswith("pm install -r") for _, cmd in commands) == 1
            sent = [cmd for op, cmd in commands if op == "shell"]
            installed = next(i for i, cmd in enumerate(sent) if cmd.startswith("pm install"))
            assert list(adb_updater.KEEP_RUNNING_COMMANDS) == [
                "cmd appops set --user 0 co.tbrkr.herald android:auto_start allow", "dumpsys deviceidle whitelist +co.tbrkr.herald"]
            assert all(cmd in sent[installed:] for cmd in adb_updater.KEEP_RUNNING_COMMANDS), sent
            # A card, camera or speech on the TV holds an automatic update, also when it starts during the transfer.
            for busy, pushed in (([True], False), ([False, True], False), ([False, False, True], True)):
                try:
                    await automatic_install(["0.7.0"] * 3, busy=busy)
                    raise AssertionError(f"installed while busy {busy}")
                except adb_updater.AdbUpdateError as exc:
                    assert exc.code == "tv_busy", exc.code
                assert not any(cmd.startswith("pm install") for _, cmd in commands)
                assert any(op == "push" for op, _ in commands) is pushed, busy
            assert await automatic_install(["0.7.0"] * 3 + ["0.8.0"], busy=[True] * 4, wait=False) == good_sha
            for versions, ed, revoke in [
                (["0.7.0"], "standard", False), (["unknown"], "remote_shortcut", False),
                (["0.8.0"], "remote_shortcut", False), (["0.9.0"], "remote_shortcut", False),
                (["0.7.0", "0.9.0"], "remote_shortcut", False),
                (["0.7.0"] * 2 + ["0.8.0"], "remote_shortcut", False),
                (["0.7.0"] * 2, "remote_shortcut", True),
            ]:
                try:
                    await automatic_install(versions, ed, revoke=revoke)
                    raise AssertionError("no stale, wrong-edition or revoked automatic installation")
                except adb_updater.AdbUpdateError as exc:
                    assert exc.code == "update_changed", exc.code
                assert not any(cmd.startswith("pm install") for _, cmd in commands)
                if revoke or len(versions) == 3:
                    assert any(op == "push" for op, _ in commands)
                    assert commands[-1] == ("shell", f"rm -f {adb_updater.REMOTE_TMP_APK}")
                else:
                    assert not any(op == "push" for op, _ in commands)
            commands.clear()
            print("PASS automatic signed upgrade, fresh version and edition guards, opt-out during transfer")

            # 6a. Stale / reassigned IP (different TV id) aborts BEFORE ADB connect or push
            FakeAdbDevice.connect_count = 0
            FakeAdbDevice.push_count = 0

            async def wrong_tv_info(method, path, *args, **kwargs):
                if method == "GET" and path == "info":
                    return {"ok": True, "app": "herald", "id": "other-tv-999", "version": "0.7.0", "edition": "remote_shortcut"}
                return await orig_request(method, path, *args, **kwargs)

            box.request = wrong_tv_info
            try:
                try:
                    await adb_updater.async_install_release(
                        hass, box, "0.8.0", "auto", 5555, key_path,
                        base_url=base_url, expected_cert_sha256=cert_a_sha,
                        device_factory=lambda h, p: FakeAdbDevice(h, p),
                    )
                    assert False, "expected identity_mismatch on reassigned IP"
                except adb_updater.AdbUpdateError as exc:
                    assert exc.code == "identity_mismatch", exc.code
                assert FakeAdbDevice.connect_count == 0 and FakeAdbDevice.push_count == 0
            finally:
                box.request = orig_request

            # 6b. IP swapped mid-download aborts right BEFORE push
            FakeAdbDevice.push_count = 0
            swap_hits = {"n": 0}

            async def swap_mid_download(method, path, *args, **kwargs):
                if method == "GET" and path == "info":
                    swap_hits["n"] += 1
                    if swap_hits["n"] == 1:
                        return {"ok": True, "app": "herald", "id": expected_tv_id, "version": "0.7.0", "edition": "remote_shortcut"}
                    return {"ok": True, "app": "herald", "id": "swapped-tv", "version": "0.7.0", "edition": "remote_shortcut"}
                return await orig_request(method, path, *args, **kwargs)

            box.request = swap_mid_download
            try:
                try:
                    await adb_updater.async_install_release(
                        hass, box, "0.8.0", "auto", 5555, key_path,
                        base_url=base_url, expected_cert_sha256=cert_a_sha,
                        device_factory=lambda h, p: FakeAdbDevice(h, p),
                    )
                    assert False, "expected identity_mismatch on mid-download IP swap"
                except adb_updater.AdbUpdateError as exc:
                    assert exc.code == "identity_mismatch", exc.code
                assert FakeAdbDevice.push_count == 0
            finally:
                box.request = orig_request

            # 6c. Same-version wrong edition post-install fails confirmation
            post_hits = {"n": 0}

            async def swapped_edition_post(method, path, *args, **kwargs):
                if method == "GET" and path == "info":
                    post_hits["n"] += 1
                    if post_hits["n"] <= 2:
                        return {"ok": True, "app": "herald", "id": expected_tv_id, "version": "0.7.0", "edition": "remote_shortcut"}
                    return {"ok": True, "app": "herald", "id": expected_tv_id, "version": "0.8.0", "edition": "standard"}
                return await orig_request(method, path, *args, **kwargs)

            box.request = swapped_edition_post
            try:
                try:
                    await adb_updater.async_install_release(
                        hass, box, "0.8.0", "auto", 5555, key_path,
                        base_url=base_url, expected_cert_sha256=cert_a_sha,
                        device_factory=lambda h, p: FakeAdbDevice(h, p),
                        wait_timeout_s=1.0,
                    )
                    assert False, "expected verify_failed on post-install edition mismatch"
                except adb_updater.AdbUpdateError as exc:
                    assert exc.code == "verify_failed", exc.code
            finally:
                box.request = orig_request

            # 6d. Full happy path from legacy pre-0.7.0 TV (explicit edition, async chunk-delta progress + ENABLE_RECEIVING nudge)
            commands.clear()
            progress.clear()
            info_hits = {"n": 0}

            async def legacy_upgrade_info(method, path, *args, **kwargs):
                if method == "GET" and path == "info":
                    info_hits["n"] += 1
                    if info_hits["n"] <= 2:
                        # Legacy 0.6.3 TV omits 'edition'
                        return {"ok": True, "app": "herald", "id": expected_tv_id, "version": "0.6.3"}
                    if info_hits["n"] < 6:
                        from custom_components.herald.client import ApiError
                        raise ApiError("restarting")
                    return {"ok": True, "app": "herald", "id": expected_tv_id, "version": "0.8.0", "edition": "remote_shortcut"}
                return await orig_request(method, path, *args, **kwargs)

            box.request = legacy_upgrade_info
            try:
                sha = await adb_updater.async_install_release(
                    hass,
                    box,
                    "0.8.0",
                    "remote_shortcut",
                    5555,
                    key_path,
                    progress_cb=progress.append,
                    base_url=base_url,
                    expected_cert_sha256=cert_a_sha,
                    device_factory=lambda h, p: FakeAdbDevice(h, p),
                    wait_timeout_s=3.0,
                )
            finally:
                box.request = orig_request

            assert sha == good_sha
            assert progress[0] == 2 and 40 in progress and 70 in progress and progress[-1] == 100, progress
            assert ("push", adb_updater.REMOTE_TMP_APK) in commands
            assert ("shell", f"pm install -r {adb_updater.REMOTE_TMP_APK}") in commands
            assert ("shell", f"rm -f {adb_updater.REMOTE_TMP_APK}") in commands
            assert ("shell", adb_updater.RESTART_COMMAND) in commands, commands
            print("PASS adb_updater binds TV identity pre-push, supports legacy 0.6.3 explicit edition upgrade, and confirms ID/version/edition")

            # 7. Failed push AND failed pm install BOTH clean up REMOTE_TMP_APK; TcpTimeoutException maps to adb_auth_required
            async def ok_pre_info(method, path, *args, **kwargs):
                if method == "GET" and path == "info":
                    return {"ok": True, "app": "herald", "id": expected_tv_id, "version": "0.7.0", "edition": "remote_shortcut"}
                return await orig_request(method, path, *args, **kwargs)

            box.request = ok_pre_info
            try:
                for kwargs in ({"fail_push": True}, {"fail_install": True}):
                    commands.clear()
                    try:
                        await adb_updater.async_install_release(
                            hass,
                            box,
                            "0.8.0",
                            "auto",
                            5555,
                            key_path,
                            base_url=base_url,
                            expected_cert_sha256=cert_a_sha,
                            device_factory=lambda h, p, kw=kwargs: FakeAdbDevice(h, p, **kw),
                        )
                        assert False, f"expected install_failed for {kwargs}"
                    except adb_updater.AdbUpdateError as exc:
                        assert exc.code == "install_failed", exc.code
                    assert ("shell", f"rm -f {adb_updater.REMOTE_TMP_APK}") in commands, (kwargs, commands)
            finally:
                box.request = orig_request

            for kwargs in ({"fail_auth": True}, {"timeout_connect": True}):
                try:
                    await adb_updater.test_adb_connection(
                        hass, "127.0.0.1", 5555, key_path, device_factory=lambda h, p, kw=kwargs: FakeAdbDevice(h, p, **kw)
                    )
                    assert False, f"expected adb_auth_required for {kwargs}"
                except adb_updater.AdbUpdateError as exc:
                    assert exc.code == "adb_auth_required", exc.code
            print("PASS adb_updater cleans up temp APK on push/install failure and maps auth + TcpTimeoutException cleanly")

            # PLAN-20261209-reliability-pack T02/T03: shortcut re-enable and receiver restart over ADB.
            from custom_components.herald import const as herald_const

            class RefusingAdb(FakeAdbDevice):
                async def shell(self, cmd, **kwargs):
                    commands.append(("shell", cmd))
                    return "Broadcast completed: result=0\n"

            class ListedAdb(FakeAdbDevice):
                async def shell(self, cmd, **kwargs):
                    commands.append(("shell", cmd))
                    return "com.other/.Svc\n" if cmd.startswith("settings get") else ""

            commands.clear()
            assert await adb_updater.restart_receiver_over_adb(
                hass, "127.0.0.1", 5555, key_path, device_factory=lambda h, p: FakeAdbDevice(h, p)) == "ok"
            assert commands[:2] == [("shell", cmd) for cmd in adb_updater.KEEP_RUNNING_COMMANDS], commands
            assert commands[2:] == [("shell", "cmd deviceidle tempwhitelist -d 10000 co.tbrkr.herald; "
                                          "am broadcast -a co.tbrkr.herald.action.ENABLE_RECEIVING "
                                          "-n co.tbrkr.herald/.ShellReceiver -f 32")], commands
            assert await adb_updater.restart_receiver_over_adb(
                hass, "127.0.0.1", 5555, key_path, device_factory=lambda h, p: RefusingAdb(h, p)) == "refused"
            commands.clear()
            await adb_updater.enable_shortcut_over_adb(
                hass, "127.0.0.1", 5555, key_path, device_factory=lambda h, p: ListedAdb(h, p))
            assert commands[1:] == [("shell", "settings put secure enabled_accessibility_services "
                                              "com.other/.Svc:co.tbrkr.herald/co.tbrkr.herald.MonitorShortcut"
                                              " && settings put secure accessibility_enabled 1")], commands

            # Listed but unbound: Herald is dropped and added back so Android sees a change and rebinds.
            class StaleAdb(FakeAdbDevice):
                listed = "com.other/.Svc:co.tbrkr.herald/.MonitorShortcut"

                async def shell(self, cmd, **kwargs):
                    commands.append(("shell", cmd))
                    return StaleAdb.listed + "\n" if cmd.startswith("settings get") else ""

            for listed, first in (
                ("com.other/.Svc:co.tbrkr.herald/.MonitorShortcut",
                 "settings put secure enabled_accessibility_services com.other/.Svc"),
                ("co.tbrkr.herald/co.tbrkr.herald.MonitorShortcut",
                 "settings delete secure enabled_accessibility_services"),
            ):
                StaleAdb.listed = listed
                commands.clear()
                await adb_updater.enable_shortcut_over_adb(
                    hass, "127.0.0.1", 5555, key_path, device_factory=lambda h, p: StaleAdb(h, p))
                full = "co.tbrkr.herald/co.tbrkr.herald.MonitorShortcut"
                if listed.startswith("com.other"):
                    full = "com.other/.Svc:" + full
                # Drop, pause and re-add go in one shell call so an ADB drop can't leave the shortcut removed.
                assert commands[1:] == [("shell", f"{first}; sleep 1; settings put secure enabled_accessibility_services "
                                                  f"{full} && settings put secure accessibility_enabled 1")], commands
            print("PASS ADB helpers re-enable only Herald's shortcut and restart the receiver (temp allowlist, -f 32)")

            # PLAN-20261215-remote-keys-addon T06: the add-on's service, fresh and stale, and unknown providers.
            addon = "co.tbrkr.herald.remote/co.tbrkr.herald.remote.RemoteKeysService"
            builtin = "co.tbrkr.herald/co.tbrkr.herald.MonitorShortcut"
            StaleAdb.listed = f"com.other/.Svc:{builtin}"
            commands.clear()
            await adb_updater.enable_shortcut_over_adb(
                hass, "127.0.0.1", 5555, key_path, provider="addon", device_factory=lambda h, p: StaleAdb(h, p))
            # Fresh: other services (Herald's own included) stay and the add-on is appended without a drop.
            assert commands[1:] == [("shell", "settings put secure enabled_accessibility_services "
                                              f"com.other/.Svc:{builtin}:{addon}"
                                              " && settings put secure accessibility_enabled 1")], commands
            for listed, first, kept in (
                (f"com.other/.Svc:co.tbrkr.herald.remote/.RemoteKeysService:{builtin}",
                 f"settings put secure enabled_accessibility_services com.other/.Svc:{builtin}",
                 f"com.other/.Svc:{builtin}:"),
                (addon, "settings delete secure enabled_accessibility_services", ""),
            ):
                StaleAdb.listed = listed
                commands.clear()
                await adb_updater.enable_shortcut_over_adb(
                    hass, "127.0.0.1", 5555, key_path, provider="addon", device_factory=lambda h, p: StaleAdb(h, p))
                assert commands[1:] == [("shell", f"{first}; sleep 1; settings put secure enabled_accessibility_services "
                                                  f"{kept}{addon} && settings put secure accessibility_enabled 1")], commands
            # The builtin provider leaves a listed add-on alone.
            StaleAdb.listed = addon
            commands.clear()
            await adb_updater.enable_shortcut_over_adb(
                hass, "127.0.0.1", 5555, key_path, provider="builtin", device_factory=lambda h, p: StaleAdb(h, p))
            assert commands[1:] == [("shell", "settings put secure enabled_accessibility_services "
                                              f"{addon}:{builtin} && settings put secure accessibility_enabled 1")], commands
            for bad in ("", "Addon", "co.tbrkr.herald.remote", None, 1):
                commands.clear()
                try:
                    await adb_updater.enable_shortcut_over_adb(
                        hass, "127.0.0.1", 5555, key_path, provider=bad, device_factory=lambda h, p: StaleAdb(h, p))
                    assert False, f"expected invalid_provider for {bad!r}"
                except adb_updater.AdbUpdateError as exc:
                    assert exc.code == "invalid_provider", exc.code
                assert commands == [], "an unknown provider never opens ADB"
            print("PASS the shortcut repair re-enables the Herald Remote Keys add-on (fresh and stale) and refuses unknown providers")

            # PLAN-20261209-fire-tv-support T03: overlay grant over ADB (Fire OS has no setting for it).
            class OverlayAdb(FakeAdbDevice):
                verdict = "SYSTEM_ALERT_WINDOW: allow"
                flush_fails = False

                async def shell(self, cmd, **kwargs):
                    commands.append(("shell", cmd))
                    if cmd == "cmd appops write-settings" and OverlayAdb.flush_fails:
                        raise RuntimeError("write-settings unsupported")
                    if cmd.startswith("appops get"):
                        return OverlayAdb.verdict + "\n"
                    return ""

            commands.clear()
            await adb_updater.grant_overlay_over_adb(
                hass, "127.0.0.1", 5555, key_path, device_factory=lambda h, p: OverlayAdb(h, p))
            # Always pass --user 0 so multi-profile / Kids-profile TVs target the primary user.
            assert commands == [
                ("shell", "appops set --user 0 co.tbrkr.herald SYSTEM_ALERT_WINDOW allow"),
                ("shell", "cmd appops write-settings"),
                ("shell", "appops get --user 0 co.tbrkr.herald SYSTEM_ALERT_WINDOW"),
            ], commands
            OverlayAdb.flush_fails = True
            await adb_updater.grant_overlay_over_adb(
                hass, "127.0.0.1", 5555, key_path, device_factory=lambda h, p: OverlayAdb(h, p))
            OverlayAdb.flush_fails = False
            OverlayAdb.verdict = "SYSTEM_ALERT_WINDOW: ignore"
            try:
                await adb_updater.grant_overlay_over_adb(
                    hass, "127.0.0.1", 5555, key_path, device_factory=lambda h, p: OverlayAdb(h, p))
            except adb_updater.AdbUpdateError as exc:
                assert exc.code == "adb_grant_failed", exc.code
            else:
                raise AssertionError("an unconfirmed grant must fail")
            print("PASS ADB helper grants and verifies SYSTEM_ALERT_WINDOW with write-settings flush")

            calls = []
            orig_restart = adb_updater.restart_receiver_over_adb
            orig_probe = adb_updater.probe_tcp

            async def fake_restart(hass_, host, port, key, **kwargs):
                calls.append((host, port))
                return "ok"

            adb_updater.restart_receiver_over_adb = fake_restart
            saved_options = dict(box.entry.options)
            import time as _time
            from homeassistant.helpers import issue_registry as ir

            async def fail_poll(ago):
                box.unreachable_since = _time.monotonic() - ago
                a.next["GET", "status"] = (500, {"ok": False, "error": "request failed"})
                await box.async_refresh()
                await hass.async_block_till_done()
                if box._adb_restart_task is not None:
                    await box._adb_restart_task

            try:
                box.data["screen_on"] = True
                box._adb_restart_at = None
                hass.config_entries.async_update_entry(box.entry, options={**saved_options, "adb_update_enabled": False})
                await fail_poll(herald_const.ADB_RESTART_AFTER + 1)
                assert calls == [], "no ADB without adb_update_enabled"
                hass.config_entries.async_update_entry(
                    box.entry, options={**saved_options, "adb_update_enabled": True, "adb_restart_enabled": True})
                await fail_poll(herald_const.ADB_RESTART_AFTER - 30)
                assert calls == [], "not before ADB_RESTART_AFTER"
                await fail_poll(herald_const.ADB_RESTART_AFTER + 1)
                assert len(calls) == 1, calls
                assert calls[0][1] == int(saved_options.get("adb_port") or 5555), calls
                assert box.adb_restart["result"] == "ok", box.adb_restart
                await fail_poll(herald_const.ADB_RESTART_AFTER + 61)
                assert len(calls) == 1, "at most every ADB_RESTART_EVERY seconds"
                box._adb_restart_at = None
                hass.config_entries.async_update_entry(
                    box.entry, options={**saved_options, "adb_update_enabled": True, "adb_restart_enabled": False})
                await fail_poll(herald_const.ADB_RESTART_AFTER + 1)
                assert len(calls) == 1, "adb_restart_enabled false sends nothing"
                box._adb_restart_at = None
                box.data["screen_on"] = False
                hass.config_entries.async_update_entry(
                    box.entry, options={**saved_options, "adb_update_enabled": True, "adb_restart_enabled": True})
                await fail_poll(herald_const.ADB_RESTART_AFTER + 1)
                assert len(calls) == 1, "a TV that was off is left alone"

                # PLAN-20261210-ha-repairs T01: adb_unavailable repair and AdbRepair flow.
                async def fail_restart(hass_, host, port, key, **kwargs):
                    raise adb_updater.AdbUpdateError("adb_auth_required", "x")

                box.data["screen_on"] = True
                box._adb_restart_at = None
                adb_updater.restart_receiver_over_adb = fail_restart
                adb_updater.probe_tcp = AsyncMock(return_value="open")
                await fail_poll(herald_const.ADB_RESTART_AFTER + 1)
                adb_issue = ir.async_get(hass).async_get_issue("herald", box.adb_issue_id())
                assert adb_issue is not None and adb_issue.is_fixable is True and adb_issue.translation_key == "adb_unavailable", adb_issue

                ir.async_delete_issue(hass, "herald", box.adb_issue_id())
                adb_updater.probe_tcp = AsyncMock(return_value="unreachable")
                box._adb_restart_at = None
                await fail_poll(herald_const.ADB_RESTART_AFTER + 1)
                assert ir.async_get(hass).async_get_issue("herald", box.adb_issue_id()) is None

                adb_updater.probe_tcp = AsyncMock(return_value="open")
                box._adb_restart_at = None
                await fail_poll(herald_const.ADB_RESTART_AFTER + 1)
                assert ir.async_get(hass).async_get_issue("herald", box.adb_issue_id()) is not None
                adb_updater.restart_receiver_over_adb = fake_restart
                box._adb_restart_at = None
                await fail_poll(herald_const.ADB_RESTART_AFTER + 1)
                assert ir.async_get(hass).async_get_issue("herald", box.adb_issue_id()) is None

                adb_updater.restart_receiver_over_adb = fail_restart
                box._adb_restart_at = None
                await fail_poll(herald_const.ADB_RESTART_AFTER + 1)
                assert ir.async_get(hass).async_get_issue("herald", box.adb_issue_id()) is not None
                from homeassistant.components.repairs.issue_handler import RepairsFlowManager

                repairs_mgr = RepairsFlowManager(hass)
                with patch.object(adb_updater, "ensure_adb_key", AsyncMock(return_value=("/tmp/adbkey", None))) as key_mock, \
                        patch.object(adb_updater, "test_adb_connection", AsyncMock(return_value="/data/app/base.apk")) as conn_mock:
                    opened_adb = await repairs_mgr.async_init("herald", context={"issue_id": box.adb_issue_id()})
                    assert opened_adb["type"] == "form" and opened_adb["errors"] == {}, opened_adb
                    assert key_mock.await_count == 0 and conn_mock.await_count == 0
                    with patch.object(
                        adb_updater,
                        "test_adb_connection",
                        AsyncMock(side_effect=adb_updater.AdbUpdateError("adb_auth_required", "x")),
                    ):
                        res = await repairs_mgr.async_configure(opened_adb["flow_id"], {})
                        assert res["type"] == "form" and res["errors"] == {"base": "auth_required"}, res
                    res = await repairs_mgr.async_configure(opened_adb["flow_id"], {})
                    assert res["type"] == "create_entry", res
                    assert conn_mock.await_count == 1
                assert ir.async_get(hass).async_get_issue("herald", box.adb_issue_id()) is None

                await box.async_note_adb(adb_updater.AdbUpdateError("adb_auth_required", "x"))
                assert ir.async_get(hass).async_get_issue("herald", box.adb_issue_id()) is not None
                hass.config_entries.async_update_entry(
                    box.entry, options={**saved_options, "adb_update_enabled": False}
                )
                await box.async_refresh()
                assert ir.async_get(hass).async_get_issue("herald", box.adb_issue_id()) is None
            finally:
                adb_updater.probe_tcp = orig_probe
                adb_updater.restart_receiver_over_adb = orig_restart
                hass.config_entries.async_update_entry(box.entry, options=saved_options)
                await box.async_refresh()
                box._adb_restart_at = None
            print("PASS HA restarts Herald over ADB when it stops answering")
            print("PASS a failed ADB attempt on a TV still on the network raises adb_unavailable, and its fix reconnects")

            # PLAN-20261210-tv-control-v1 T07: ADB helpers for GET_USAGE_STATS and TvStateNotificationListener.
            class UsageStatsAdb(FakeAdbDevice):
                verdict = "GET_USAGE_STATS: allow"
                flush_fails = False

                async def shell(self, cmd, **kwargs):
                    commands.append(("shell", cmd))
                    if cmd == "cmd appops write-settings" and UsageStatsAdb.flush_fails:
                        raise RuntimeError("write-settings unsupported")
                    if cmd.startswith("appops get"):
                        return UsageStatsAdb.verdict + "\n"
                    return ""

            commands.clear()
            await adb_updater.grant_usage_stats_over_adb(
                hass, "127.0.0.1", 5555, key_path, device_factory=lambda h, p: UsageStatsAdb(h, p)
            )
            assert commands == [
                ("shell", "appops set --user 0 co.tbrkr.herald GET_USAGE_STATS allow"),
                ("shell", "cmd appops write-settings"),
                ("shell", "appops get --user 0 co.tbrkr.herald GET_USAGE_STATS"),
            ], commands
            UsageStatsAdb.flush_fails = True
            await adb_updater.grant_usage_stats_over_adb(
                hass, "127.0.0.1", 5555, key_path, device_factory=lambda h, p: UsageStatsAdb(h, p)
            )
            UsageStatsAdb.flush_fails = False
            UsageStatsAdb.verdict = "GET_USAGE_STATS: default"
            try:
                await adb_updater.grant_usage_stats_over_adb(
                    hass, "127.0.0.1", 5555, key_path, device_factory=lambda h, p: UsageStatsAdb(h, p)
                )
            except adb_updater.AdbUpdateError as exc:
                assert exc.code == "adb_grant_failed", exc.code
            else:
                raise AssertionError("unconfirmed GET_USAGE_STATS grant must fail")

            class MediaListenerAdb(FakeAdbDevice):
                mode = "primary"
                existing = "com.other/.Listener"
                stored = ""

                async def shell(self, cmd, **kwargs):
                    commands.append(("shell", cmd))
                    if cmd.startswith("cmd notification allow_listener "):
                        if MediaListenerAdb.mode == "primary":
                            MediaListenerAdb.stored = (
                                f"{MediaListenerAdb.existing}:{adb_updater.MEDIA_LISTENER_COMPONENT}"
                            )
                        return ""
                    if cmd.startswith("settings put secure enabled_notification_listeners "):
                        if MediaListenerAdb.mode == "fallback":
                            MediaListenerAdb.stored = cmd.split(
                                "settings put secure enabled_notification_listeners ", 1
                            )[1].strip("'\"")
                        return ""
                    if cmd == "settings get secure enabled_notification_listeners":
                        return (MediaListenerAdb.stored or MediaListenerAdb.existing) + "\n"
                    if cmd == "dumpsys notification":
                        return ""
                    return ""

            # Primary cmd notification allow_listener succeeds.
            MediaListenerAdb.mode = "primary"
            MediaListenerAdb.stored = ""
            commands.clear()
            await adb_updater.grant_media_listener_over_adb(
                hass, "127.0.0.1", 5555, key_path, device_factory=lambda h, p: MediaListenerAdb(h, p)
            )
            assert commands[0] == (
                "shell",
                f"cmd notification allow_listener {adb_updater.MEDIA_LISTENER_COMPONENT}",
            ), commands
            assert not any("settings put" in c for _, c in commands), commands

            # Fallback settings put secure preserves existing listeners when primary does not register.
            MediaListenerAdb.mode = "fallback"
            MediaListenerAdb.stored = ""
            commands.clear()
            await adb_updater.grant_media_listener_over_adb(
                hass, "127.0.0.1", 5555, key_path, device_factory=lambda h, p: MediaListenerAdb(h, p)
            )
            puts = [c for _, c in commands if c.startswith("settings put secure enabled_notification_listeners ")]
            assert len(puts) == 1, commands
            assert "com.other/.Listener:" in puts[0] and adb_updater.MEDIA_LISTENER_COMPONENT in puts[0], puts[0]

            # Both primary and fallback fail -> adb_grant_failed.
            MediaListenerAdb.mode = "fail"
            MediaListenerAdb.stored = ""
            try:
                await adb_updater.grant_media_listener_over_adb(
                    hass, "127.0.0.1", 5555, key_path, device_factory=lambda h, p: MediaListenerAdb(h, p)
                )
            except adb_updater.AdbUpdateError as exc:
                assert exc.code == "adb_grant_failed", exc.code
            else:
                raise AssertionError("unconfirmed media listener grant must fail")
            print("PASS ADB helpers grant and verify GET_USAGE_STATS and TvStateNotificationListener (primary + fallback)")

            await schedule_checks(hass, box)

            # T05: Independently versioned Tizen (0.3.0) and webOS (0.1.0) receivers report update state "off"
            # (latest_version == installed_version, release_url None), while Android editions still compare against HA.
            orig_ver = a.version
            orig_ed = a.flags.get("edition")
            try:
                for ed, ver in (("tizen", "0.3.0"), ("webos", "0.1.0")):
                    a.flags["edition"] = ed
                    a.version = ver
                    await box.async_refresh()
                    await hass.async_block_till_done()
                    st = hass.states.get("update.east_herald_app")
                    assert st is not None and st.state == "off", (ed, st.state if st else None, st.attributes if st else None)
                    assert st.attributes["installed_version"] == ver, (ed, st.attributes)
                    assert st.attributes["latest_version"] == ver, (ed, st.attributes)
                    assert st.attributes.get("release_url") is None, (ed, st.attributes)
                a.flags["edition"] = "remote_shortcut"
                a.version = "0.3.0"
                await box.async_refresh()
                await hass.async_block_till_done()
                st_android = hass.states.get("update.east_herald_app")
                assert st_android is not None and st_android.state == "on", (st_android.state, st_android.attributes)
                assert st_android.attributes["installed_version"] == "0.3.0", st_android.attributes
                assert st_android.attributes["latest_version"] != "0.3.0", st_android.attributes
                assert st_android.attributes.get("release_url") is not None, st_android.attributes
            finally:
                a.version = orig_ver
                if orig_ed is None:
                    a.flags.pop("edition", None)
                else:
                    a.flags["edition"] = orig_ed
                await box.async_refresh()
            print("PASS AppUpdate suppresses false update prompt on Tizen/webOS while preserving Android version comparison")
            await reload_checks(hass, box.entry)
        finally:
            await runner.cleanup()


run(exercise)
