/**
 * Offline node:test verification suite for `webos/installer/transport/*`.
 *
 * Covers:
 *   1. `.ipk` archive inspection (overlay & store profiles, USTAR prefix, GNU LongLink,
 *      and every negative archive/traversal/symlink/manifest/size bound).
 *   2. GitHub Release client & SHA-256 verification against a loopback HTTP server
 *      (allowlisted redirects, timingSafeEqual pass/mismatch, fail-closed MISSING_CHECKSUM,
 *      foreign/non-HTTPS redirect rejection, redirect hop cap).
 *   3. Hardened POSIX `/bin/sh` `INITD_HERALD_RECEIVER_SCRIPT` invariants (`sh -n`, `shellcheck -s sh`).
 *   4. Real host `/usr/bin/ssh -G` validation of `buildSshBaseArgs` (accept-new -> yes, +ssh-rsa).
 *   5. Deterministic mock `ssh` + `sftp` harness for DevMode (`prisoner@9922`) and
 *      Rooted Homebrew Channel (`root@22`).
 */

import assert from "node:assert/strict";
import { execFile, spawnSync } from "node:child_process";
import { promisify } from "node:util";
import https from "node:https";
import crypto from "node:crypto";
import fs from "node:fs";
import http from "node:http";
import os from "node:os";
import path from "node:path";
import { after, before, describe, test } from "node:test";
import zlib from "node:zlib";

import {
  HERALD_APP_ID,
  HERALD_SERVICE_ID,
  INITD_HERALD_RECEIVER_SCRIPT,
  WEBOSBREW_ELEVATE_BIN,
  WEBOSBREW_INITD_PATH,
} from "../transport/homebrew_scripts.mjs";
import {
  MAX_IPK_BYTES,
  MAX_TAR_ENTRIES,
  MAX_UNCOMPRESSED_BYTES,
  PACKAGE_ID_REGEX,
  inspectIpkFile,
  parseArArchive,
  parseTarArchive,
} from "../transport/ipk_inspector.mjs";
import {
  ALLOWED_RELEASE_HOSTS,
  DEFAULT_RELEASE_REPO,
  HeraldWebosReleaseClient,
  IPK_ASSET_PATTERNS,
} from "../transport/release_client.mjs";
import {
  SSH_ERROR_CODES,
  WebosSshTransport,
  buildSshBaseArgs,
  classifyLunaInstallOutput,
  classifyLunaRemoveOutput,
  escapeSftpPath,
  parseLunaJsonStream,
  shellQuotePosix,
  stripBenignSshWarnings,
} from "../transport/ssh_transport.mjs";

// ---------------------------------------------------------------------------
// Synthetic deterministic ar / USTAR tar / .ipk builders for offline tests
// ---------------------------------------------------------------------------

function makeTarHeader({
  name,
  size = 0,
  typeflag = "0",
  mode = 0o644,
  prefix = "",
  linkname = "",
}) {
  const header = Buffer.alloc(512, 0);
  Buffer.from(name, "utf8").copy(header, 0, 0, 100);
  Buffer.from(`${mode.toString(8).padStart(7, "0")}\0`, "ascii").copy(header, 100);
  Buffer.from("0000000\0", "ascii").copy(header, 108);
  Buffer.from("0000000\0", "ascii").copy(header, 116);
  Buffer.from(`${size.toString(8).padStart(11, "0")}\0`, "ascii").copy(header, 124);
  Buffer.from("00000000000\0", "ascii").copy(header, 136);
  header.fill(0x20, 148, 156);
  header[156] = typeflag.charCodeAt(0);
  if (linkname) {
    Buffer.from(linkname, "utf8").copy(header, 157, 0, 100);
  }
  Buffer.from("ustar\0", "ascii").copy(header, 257);
  Buffer.from("00", "ascii").copy(header, 263);
  if (prefix) {
    Buffer.from(prefix, "utf8").copy(header, 345, 0, 155);
  }

  let chksum = 0;
  for (let i = 0; i < 512; i += 1) {
    chksum += header[i];
  }
  Buffer.from(`${chksum.toString(8).padStart(6, "0")}\0 `, "ascii").copy(header, 148);
  return header;
}

function buildTarBuffer(entries) {
  const blocks = [];
  for (const entry of entries) {
    const typeflag = entry.typeflag ?? "0";
    const data = entry.data ? Buffer.from(entry.data) : Buffer.alloc(0);

    if (entry.useLongLink) {
      const longNameBuf = Buffer.from(`${entry.name}\0`, "utf8");
      blocks.push(
        makeTarHeader({
          name: "././@LongLink",
          size: longNameBuf.length,
          typeflag: "L",
          mode: 0o644,
        }),
      );
      blocks.push(longNameBuf);
      const longPad = (512 - (longNameBuf.length % 512)) % 512;
      if (longPad > 0) {
        blocks.push(Buffer.alloc(longPad, 0));
      }
      blocks.push(
        makeTarHeader({
          name: entry.name.slice(0, 99),
          size: data.length,
          typeflag,
          mode: entry.mode ?? (typeflag === "5" ? 0o755 : 0o644),
          linkname: entry.linkname ?? "",
        }),
      );
    } else {
      blocks.push(
        makeTarHeader({
          name: entry.name,
          prefix: entry.prefix ?? "",
          size: data.length,
          typeflag,
          mode: entry.mode ?? (typeflag === "5" ? 0o755 : 0o644),
          linkname: entry.linkname ?? "",
        }),
      );
    }

    if (data.length > 0) {
      blocks.push(data);
      const pad = (512 - (data.length % 512)) % 512;
      if (pad > 0) {
        blocks.push(Buffer.alloc(pad, 0));
      }
    }
  }
  // Two 512-byte EOF zero blocks.
  blocks.push(Buffer.alloc(1024, 0));
  return Buffer.concat(blocks);
}

function buildArBuffer(members) {
  const parts = [Buffer.from("!<arch>\n", "ascii")];
  for (const member of members) {
    const data = Buffer.from(member.data);
    const header = Buffer.alloc(60, 0x20);
    Buffer.from(member.name, "ascii").copy(header, 0, 0, 16);
    Buffer.from("0", "ascii").copy(header, 16);
    Buffer.from("0", "ascii").copy(header, 28);
    Buffer.from("0", "ascii").copy(header, 34);
    Buffer.from("100644", "ascii").copy(header, 40);
    Buffer.from(String(data.length), "ascii").copy(header, 48);
    header[58] = 0x60;
    header[59] = 0x0a;
    parts.push(header);
    parts.push(data);
    if (data.length % 2 === 1) {
      parts.push(Buffer.from("\n", "ascii"));
    }
  }
  return Buffer.concat(parts);
}

function buildSyntheticIpkBuffer({
  profile = "overlay",
  appId = HERALD_APP_ID,
  dirAppId = appId,
  controlPackage = appId,
  version = "0.1.0",
  controlVersion = version,
  debianBinary = "2.0\n",
  memberOrder = ["debian-binary", "control.tar.gz", "data.tar.gz"],
  extraDataEntries = [],
  includeService = profile === "overlay",
} = {}) {
  const controlText = [
    `Package: ${controlPackage}`,
    `Version: ${controlVersion}`,
    "Architecture: all",
    "Installed-Size: 64",
    "Maintainer: Herald Maintainers",
    "Description: Herald webOS receiver",
    "",
  ].join("\n");

  const appinfo =
    profile === "overlay"
      ? {
          id: appId,
          version,
          vendor: "Herald",
          type: "web",
          main: "index.html",
          title: "Herald",
          defaultWindowType: "overlay",
          transparent: true,
          requiredPermissions: [
            "applications.launch",
            "notification.operation",
            "audio.operation",
          ],
        }
      : {
          id: appId,
          version,
          vendor: "Herald",
          type: "web",
          main: "index.html",
          title: "Herald",
          defaultWindowType: "card",
          transparent: false,
          requiredACG: [],
        };

  const controlTarGz = zlib.gzipSync(
    buildTarBuffer([
      { name: "./control", data: Buffer.from(controlText, "utf8") },
    ]),
  );

  const dataEntries = [
    { name: "./usr/", typeflag: "5" },
    {
      name: `./usr/palm/applications/${dirAppId}/appinfo.json`,
      data: Buffer.from(JSON.stringify(appinfo, null, 2), "utf8"),
    },
    {
      name: `./usr/palm/applications/${dirAppId}/index.html`,
      data: Buffer.from("<!doctype html><html><body>Herald</body></html>", "utf8"),
    },
  ];

  if (includeService) {
    dataEntries.push({
      name: `./usr/palm/services/${HERALD_SERVICE_ID}/services.json`,
      data: Buffer.from(
        JSON.stringify({
          id: HERALD_SERVICE_ID,
          description: "Herald webOS background receiver service",
          services: [{ name: HERALD_SERVICE_ID }],
        }),
        "utf8",
      ),
    });
    dataEntries.push({
      name: `./usr/palm/services/${HERALD_SERVICE_ID}/service.js`,
      data: Buffer.from("'use strict';\n", "utf8"),
    });
  }

  for (const extra of extraDataEntries) {
    dataEntries.push(extra);
  }

  const dataTarGz = zlib.gzipSync(buildTarBuffer(dataEntries));

  const memberMap = {
    "debian-binary": Buffer.from(debianBinary, "ascii"),
    "control.tar.gz": controlTarGz,
    "data.tar.gz": dataTarGz,
  };

  return buildArBuffer(
    memberOrder.map((name) => ({
      name,
      data: memberMap[name],
    })),
  );
}

// ---------------------------------------------------------------------------
// 1. `.ipk` Inspector tests
// ---------------------------------------------------------------------------

describe("ipk_inspector", () => {
  let tmpDir;

  before(() => {
    tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), "herald-ipk-test-"));
  });

  after(() => {
    fs.rmSync(tmpDir, { recursive: true, force: true });
  });

  test("exports expected limits and inspects valid overlay and store .ipk archives", () => {
    assert.equal(MAX_IPK_BYTES, 67_108_864);
    assert.equal(MAX_UNCOMPRESSED_BYTES, 134_217_728);
    assert.equal(MAX_TAR_ENTRIES, 4096);
    assert.ok(PACKAGE_ID_REGEX.test("co.tbrkr.herald"));
    assert.ok(!PACKAGE_ID_REGEX.test("../evil"));

    const overlayBuf = buildSyntheticIpkBuffer({ profile: "overlay" });
    const overlayPath = path.join(tmpDir, "co.tbrkr.herald_0.1.0_all.ipk");
    fs.writeFileSync(overlayPath, overlayBuf);

    const overlayMeta = inspectIpkFile(overlayPath);
    const expectedOverlaySha = crypto.createHash("sha256").update(overlayBuf).digest("hex");
    assert.equal(overlayMeta.path, path.resolve(overlayPath));
    assert.equal(overlayMeta.sizeBytes, overlayBuf.length);
    assert.equal(overlayMeta.sha256, expectedOverlaySha);
    assert.equal(overlayMeta.id, "co.tbrkr.herald");
    assert.equal(overlayMeta.version, "0.1.0");
    assert.equal(overlayMeta.title, "Herald");
    assert.equal(overlayMeta.vendor, "Herald");
    assert.equal(overlayMeta.type, "web");
    assert.equal(overlayMeta.defaultWindowType, "overlay");
    assert.equal(overlayMeta.transparent, true);
    assert.equal(overlayMeta.profileKind, "overlay");
    assert.deepEqual(overlayMeta.serviceIds, ["co.tbrkr.herald.service"]);
    assert.deepEqual(overlayMeta.requiredPermissions, [
      "applications.launch",
      "notification.operation",
      "audio.operation",
    ]);
    assert.deepEqual(overlayMeta.requiredACG, []);
    assert.equal(overlayMeta.control.Package, "co.tbrkr.herald");
    assert.equal(overlayMeta.control.Version, "0.1.0");
    assert.ok(overlayMeta.entryCount >= 5);
    assert.ok(overlayMeta.uncompressedBytes > 0);

    const storeBuf = buildSyntheticIpkBuffer({ profile: "store" });
    const storePath = path.join(tmpDir, "co.tbrkr.herald-store_0.1.0_all.ipk");
    fs.writeFileSync(storePath, storeBuf);

    const storeMeta = inspectIpkFile(storePath);
    assert.equal(storeMeta.id, "co.tbrkr.herald");
    assert.equal(storeMeta.version, "0.1.0");
    assert.equal(storeMeta.defaultWindowType, "card");
    assert.equal(storeMeta.transparent, false);
    assert.equal(storeMeta.profileKind, "store");
    assert.deepEqual(storeMeta.serviceIds, []);
  });

  test("parseArArchive handles GNU trailing slash + odd-byte alignment and rejects bad headers", () => {
    const ar = buildArBuffer([
      { name: "debian-binary/", data: Buffer.from("2.0\n", "ascii") },
      { name: "odd.bin/", data: Buffer.from("abc", "ascii") },
    ]);
    const members = parseArArchive(ar);
    assert.equal(members.length, 2);
    assert.equal(members[0].name, "debian-binary");
    assert.equal(members[1].name, "odd.bin");
    assert.equal(members[1].data.toString("ascii"), "abc");

    assert.throws(() => parseArArchive(Buffer.from("NOT_AR")), { code: "IPK_AR_INVALID" });
    assert.throws(() => parseArArchive(ar.subarray(0, 20)), { code: "IPK_AR_INVALID" });
  });

  test("PAX paths are local, bounded and subject to the regular archive checks", () => {
    const pax = (body, typeflag = "x") => {
      const record = " " + body + "\n";
      let len = Buffer.byteLength(record);
      while (len !== Buffer.byteLength(len + record)) len = Buffer.byteLength(len + record);
      return { name: "PaxHeader", typeflag, data: Buffer.from(len + record) };
    };
    const file = { name: "fallback", data: Buffer.from("ok") };
    const entries = parseTarArchive(buildTarBuffer([pax("path=usr/long"), file, file]));
    assert.deepEqual(entries.map(e => e.name), ["usr/long", "fallback"]);
    for (const bad of [pax("path=../outside"), pax("path=usr/bad", "g"), pax("size=7"), pax("linkpath=usr")]) {
      assert.throws(() => parseTarArchive(buildTarBuffer([bad, file])));
    }
    assert.throws(() => parseTarArchive(buildTarBuffer([pax("path=usr/file")])), { code: "IPK_TAR_INVALID" });
  });

  test("parseTarArchive supports POSIX prefix and GNU LongLink", () => {
    const longPath =
      "./usr/palm/applications/co.tbrkr.herald/assets/deep/nested/directory/with/a/very-long-filename-exceeding-one-hundred-characters-0123456789.txt";
    const tar = buildTarBuffer([
      {
        prefix: "usr/palm/applications/co.tbrkr.herald",
        name: "prefixed.txt",
        data: Buffer.from("via-prefix", "utf8"),
      },
      {
        name: longPath,
        useLongLink: true,
        data: Buffer.from("via-longlink", "utf8"),
      },
    ]);
    const entries = parseTarArchive(tar);
    assert.equal(entries.length, 2);
    assert.equal(entries[0].normalizedPath, "usr/palm/applications/co.tbrkr.herald/prefixed.txt");
    assert.equal(entries[0].data.toString("utf8"), "via-prefix");
    assert.equal(entries[1].normalizedPath, longPath.slice(2));
    assert.equal(entries[1].data.toString("utf8"), "via-longlink");
  });

  test("rejects bad member order, bad debian-binary, traversal, symlinks/devices, manifest mismatches, and size/entry caps", () => {
    // 1. Bad member order
    const badOrderPath = path.join(tmpDir, "bad-order.ipk");
    fs.writeFileSync(
      badOrderPath,
      buildSyntheticIpkBuffer({
        memberOrder: ["debian-binary", "data.tar.gz", "control.tar.gz"],
      }),
    );
    assert.throws(() => inspectIpkFile(badOrderPath), { code: "IPK_INVALID_STRUCTURE" });

    // 2. Bad debian-binary
    const badDebPath = path.join(tmpDir, "bad-deb.ipk");
    fs.writeFileSync(badDebPath, buildSyntheticIpkBuffer({ debianBinary: "2.1\n" }));
    assert.throws(() => inspectIpkFile(badDebPath), { code: "IPK_INVALID_DEBIAN_BINARY" });

    // 3. Path traversal (`../evil`, leading `/`, backslash, embedded NUL)
    const traversalPath = path.join(tmpDir, "traversal.ipk");
    fs.writeFileSync(
      traversalPath,
      buildSyntheticIpkBuffer({
        extraDataEntries: [{ name: "../evil.sh", data: Buffer.from("bad") }],
      }),
    );
    assert.throws(() => inspectIpkFile(traversalPath), { code: "IPK_PATH_TRAVERSAL" });

    const absPathTar = buildTarBuffer([{ name: "/etc/passwd", data: Buffer.from("x") }]);
    assert.throws(() => parseTarArchive(absPathTar), { code: "IPK_PATH_TRAVERSAL" });

    const backslashTar = buildTarBuffer([{ name: "usr\\evil", data: Buffer.from("x") }]);
    assert.throws(() => parseTarArchive(backslashTar), { code: "IPK_PATH_TRAVERSAL" });

    const embeddedNulTar = buildTarBuffer([
      { name: "usr/good\0../evil", useLongLink: true, data: Buffer.from("x") },
    ]);
    assert.throws(() => parseTarArchive(embeddedNulTar), { code: "IPK_PATH_TRAVERSAL" });

    // 4. Symlink, hardlink, char/block/FIFO devices
    const symlinkPath = path.join(tmpDir, "symlink.ipk");
    fs.writeFileSync(
      symlinkPath,
      buildSyntheticIpkBuffer({
        extraDataEntries: [
          {
            name: "./usr/palm/applications/co.tbrkr.herald/link",
            typeflag: "2",
            linkname: "/etc/shadow",
          },
        ],
      }),
    );
    assert.throws(() => inspectIpkFile(symlinkPath), { code: "IPK_UNSAFE_ENTRY" });

    for (const badType of ["1", "3", "4", "6"]) {
      const badEntryTar = buildTarBuffer([{ name: "usr/node", typeflag: badType }]);
      assert.throws(() => parseTarArchive(badEntryTar), { code: "IPK_UNSAFE_ENTRY" });
    }

    // 5. control / appinfo.json mismatches (Package, Version, dirAppId)
    const badPkgPath = path.join(tmpDir, "bad-pkg.ipk");
    fs.writeFileSync(
      badPkgPath,
      buildSyntheticIpkBuffer({ controlPackage: "co.tbrkr.other" }),
    );
    assert.throws(() => inspectIpkFile(badPkgPath), { code: "IPK_MANIFEST_MISMATCH" });

    const badVerPath = path.join(tmpDir, "bad-ver.ipk");
    fs.writeFileSync(badVerPath, buildSyntheticIpkBuffer({ controlVersion: "9.9.9" }));
    assert.throws(() => inspectIpkFile(badVerPath), { code: "IPK_MANIFEST_MISMATCH" });

    const badDirPath = path.join(tmpDir, "bad-dir.ipk");
    fs.writeFileSync(badDirPath, buildSyntheticIpkBuffer({ dirAppId: "co.tbrkr.other" }));
    assert.throws(() => inspectIpkFile(badDirPath), { code: "IPK_MANIFEST_MISMATCH" });

    // 6. > 64 MiB .ipk file (sparse truncate)
    const oversizedPath = path.join(tmpDir, "oversized.ipk");
    fs.writeFileSync(oversizedPath, Buffer.alloc(0));
    fs.truncateSync(oversizedPath, MAX_IPK_BYTES + 1);
    assert.throws(() => inspectIpkFile(oversizedPath), { code: "IPK_TOO_LARGE" });

    // 7. > MAX_TAR_ENTRIES
    const tooManyEntries = Array.from({ length: 12 }, (_, idx) => ({
      name: `file-${idx}.txt`,
      data: Buffer.from("a"),
    }));
    const manyTar = buildTarBuffer(tooManyEntries);
    assert.throws(() => parseTarArchive(manyTar, { maxEntries: 10 }), {
      code: "IPK_TOO_MANY_ENTRIES",
    });

    // 8. Gzip decompression bomb exceeding 128 MiB uncompressed cap
    const bombTarGz = zlib.gzipSync(Buffer.alloc(MAX_UNCOMPRESSED_BYTES + 1024, 0));
    const controlTarGz = zlib.gzipSync(
      buildTarBuffer([{ name: "./control", data: Buffer.from("Package: co.tbrkr.herald\nVersion: 0.1.0\n") }]),
    );
    const bombPath = path.join(tmpDir, "bomb.ipk");
    fs.writeFileSync(
      bombPath,
      buildArBuffer([
        { name: "debian-binary", data: Buffer.from("2.0\n") },
        { name: "control.tar.gz", data: controlTarGz },
        { name: "data.tar.gz", data: bombTarGz },
      ]),
    );
    assert.throws(() => inspectIpkFile(bombPath), { code: "IPK_TOO_LARGE" });
  });

  test("interoperates with real host GNU ar + tar --format=ustar .ipk archives when installed", () => {
    const arCheck = spawnSync("ar", ["--version"], { encoding: "utf8" });
    const tarCheck = spawnSync("tar", ["--version"], { encoding: "utf8" });
    if (arCheck.status !== 0 || tarCheck.status !== 0) {
      return;
    }

    const stageDir = fs.mkdtempSync(path.join(tmpDir, "gnu-ipk-"));
    const ctrlDir = path.join(stageDir, "ctrl");
    const dataDir = path.join(stageDir, "data");
    fs.mkdirSync(ctrlDir, { recursive: true });
    fs.mkdirSync(path.join(dataDir, "usr/palm/applications/co.tbrkr.herald"), { recursive: true });
    fs.mkdirSync(path.join(dataDir, "usr/palm/services/co.tbrkr.herald.service"), {
      recursive: true,
    });

    fs.writeFileSync(
      path.join(ctrlDir, "control"),
      "Package: co.tbrkr.herald\nVersion: 0.1.0\nArchitecture: all\nDescription: Herald\n",
    );
    fs.writeFileSync(
      path.join(dataDir, "usr/palm/applications/co.tbrkr.herald/appinfo.json"),
      JSON.stringify({
        id: "co.tbrkr.herald",
        version: "0.1.0",
        vendor: "Herald",
        type: "web",
        main: "index.html",
        title: "Herald",
        defaultWindowType: "overlay",
        transparent: true,
      }),
    );
    fs.writeFileSync(
      path.join(dataDir, "usr/palm/applications/co.tbrkr.herald/index.html"),
      "<!doctype html>",
    );
    fs.writeFileSync(
      path.join(dataDir, "usr/palm/services/co.tbrkr.herald.service/services.json"),
      JSON.stringify({ id: "co.tbrkr.herald.service", services: [{ name: "co.tbrkr.herald.service" }] }),
    );
    fs.writeFileSync(path.join(stageDir, "debian-binary"), "2.0\n");

    const tarCtrl = spawnSync(
      "tar",
      ["--format=ustar", "-czf", path.join(stageDir, "control.tar.gz"), "-C", ctrlDir, "./control"],
      { encoding: "utf8" },
    );
    assert.equal(tarCtrl.status, 0, tarCtrl.stderr);

    const tarData = spawnSync(
      "tar",
      ["--format=ustar", "-czf", path.join(stageDir, "data.tar.gz"), "-C", dataDir, "./usr"],
      { encoding: "utf8" },
    );
    assert.equal(tarData.status, 0, tarData.stderr);

    const gnuIpkPath = path.join(stageDir, "gnu_overlay.ipk");
    const arBuild = spawnSync(
      "ar",
      ["rc", gnuIpkPath, "debian-binary", "control.tar.gz", "data.tar.gz"],
      { cwd: stageDir, encoding: "utf8" },
    );
    assert.equal(arBuild.status, 0, arBuild.stderr);

    const meta = inspectIpkFile(gnuIpkPath);
    assert.equal(meta.id, "co.tbrkr.herald");
    assert.equal(meta.version, "0.1.0");
    assert.equal(meta.profileKind, "overlay");
    assert.deepEqual(meta.serviceIds, ["co.tbrkr.herald.service"]);
  });
});

// ---------------------------------------------------------------------------
// 2. GitHub Release Fetcher & SHA-256 verification tests
// ---------------------------------------------------------------------------

describe("release_client", () => {
  let tmpDir;
  let server;
  let baseUrl;
  let overlayBuf;
  let overlaySha;
  let storeBuf;
  let storeSha;

  before(async () => {
    tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), "herald-release-test-"));
    overlayBuf = buildSyntheticIpkBuffer({ profile: "overlay", version: "0.2.0" });
    overlaySha = crypto.createHash("sha256").update(overlayBuf).digest("hex");
    storeBuf = buildSyntheticIpkBuffer({ profile: "store", version: "0.2.0" });
    storeSha = crypto.createHash("sha256").update(storeBuf).digest("hex");

    server = http.createServer((req, res) => {
      const urlPath = req.url || "/";

      if (urlPath === "/repos/iwinties/herald/releases?per_page=10&page=1" || urlPath === "/repos/iwinties/herald/releases/tags/v0.2.0") {
        const payload = [
          {
            tag_name: "v0.3.0-draft",
            name: "Draft Release",
            draft: true,
            published_at: "2026-12-20T00:00:00Z",
            assets: [
              {
                name: "co.tbrkr.herald_0.3.0_all.ipk",
                browser_download_url: `${baseUrl}/cdn/overlay.ipk`,
                size: overlayBuf.length,
              },
            ],
          },
          {
            tag_name: "v0.2.0",
            name: "Herald 0.2.0",
            draft: false,
            published_at: "2026-12-17T00:00:00Z",
            assets: [
              {
                name: "co.tbrkr.herald_0.2.0_all.ipk",
                browser_download_url: `${baseUrl}/redirect/overlay.ipk`,
                size: overlayBuf.length,
              },
              {
                name: "co.tbrkr.herald_0.2.0_all.ipk.sha256",
                browser_download_url: `${baseUrl}/cdn/overlay.ipk.sha256`,
                size: 128,
              },
              {
                name: "co.tbrkr.herald-store_0.2.0_all.ipk",
                browser_download_url: `${baseUrl}/cdn/store.ipk`,
                size: storeBuf.length,
              },
              {
                name: "co.tbrkr.herald-store_0.2.0_all.ipk.sha256",
                browser_download_url: `${baseUrl}/cdn/store.ipk.sha256`,
                size: 128,
              },
            ],
          },
        ];
        res.writeHead(200, { "Content-Type": "application/json" });
        res.end(JSON.stringify(urlPath.includes("/tags/") ? payload[1] : payload));
        return;
      }

      if (urlPath === "/redirect/overlay.ipk") {
        res.writeHead(302, { Location: `${baseUrl}/cdn/overlay.ipk` });
        res.end();
        return;
      }

      if (urlPath === "/cdn/overlay.ipk") {
        res.writeHead(200, { "Content-Length": String(overlayBuf.length) });
        res.end(overlayBuf);
        return;
      }

      if (urlPath === "/cdn/overlay.ipk.sha256") {
        res.writeHead(200, { "Content-Type": "text/plain" });
        res.end(`${overlaySha}  co.tbrkr.herald_0.2.0_all.ipk\n`);
        return;
      }

      if (urlPath === "/cdn/store.ipk") {
        res.writeHead(200, { "Content-Length": String(storeBuf.length) });
        res.end(storeBuf);
        return;
      }

      if (urlPath === "/cdn/store.ipk.sha256") {
        res.writeHead(200, { "Content-Type": "text/plain" });
        res.end(`${storeSha}\n`);
        return;
      }

      if (urlPath === "/cdn/bad.sha256") {
        res.writeHead(200, { "Content-Type": "text/plain" });
        res.end(`${"0".repeat(64)}  co.tbrkr.herald_0.2.0_all.ipk\n`);
        return;
      }

      if (urlPath === "/cdn/malformed.sha256") {
        res.writeHead(200, { "Content-Type": "text/plain" });
        res.end("not-a-valid-sha256\n");
        return;
      }

      if (urlPath === "/redirect/foreign") {
        res.writeHead(302, { Location: "https://evil.example/co.tbrkr.herald_0.2.0_all.ipk" });
        res.end();
        return;
      }

      if (urlPath === "/redirect/downgrade") {
        res.writeHead(302, { Location: "http://github.com/iwinties/herald/releases/download/v0.2.0/x.ipk" });
        res.end();
        return;
      }

      if (urlPath.startsWith("/redirect/loop/")) {
        const hop = Number.parseInt(urlPath.split("/").pop() || "0", 10);
        res.writeHead(302, { Location: `${baseUrl}/redirect/loop/${hop + 1}` });
        res.end();
        return;
      }

      res.writeHead(404);
      res.end("not found");
    });

    await new Promise((resolve) => server.listen(0, "127.0.0.1", resolve));
    const addr = server.address();
    baseUrl = `http://127.0.0.1:${addr.port}`;
  });

  after(async () => {
    await new Promise((resolve) => server.close(resolve));
    fs.rmSync(tmpDir, { recursive: true, force: true });
  });

  test("exports canonical constants and enforces allowlisted HTTPS hosts by default", () => {
    assert.equal(DEFAULT_RELEASE_REPO, "iwinties/herald");
    assert.ok(ALLOWED_RELEASE_HOSTS.has("api.github.com"));
    assert.ok(ALLOWED_RELEASE_HOSTS.has("github.com"));
    assert.ok(ALLOWED_RELEASE_HOSTS.has("objects.githubusercontent.com"));
    assert.ok(ALLOWED_RELEASE_HOSTS.has("release-assets.githubusercontent.com"));
    assert.ok(IPK_ASSET_PATTERNS.overlay.test("co.tbrkr.herald_0.1.0_all.ipk"));
    assert.ok(IPK_ASSET_PATTERNS.store.test("co.tbrkr.herald-store_0.1.0_all.ipk"));

    assert.throws(
      () => new HeraldWebosReleaseClient({ apiBaseUrl: "http://127.0.0.1:8080" }),
      { code: "INSECURE_RELEASE_URL" },
    );
    assert.throws(
      () => new HeraldWebosReleaseClient({ apiBaseUrl: "https://evil.example" }),
      { code: "DISALLOWED_RELEASE_HOST" },
    );
  });

  test("release discovery revalidates metadata and skips nonnumeric IPK names across pages", async () => {
    const requests = [];
    const local = http.createServer((req, res) => {
      requests.push(req.headers["if-none-match"] || req.url);
      if (req.headers["if-none-match"] === '"first"') {
        res.writeHead(304);
        res.end();
        return;
      }
      const first = req.url.endsWith("page=1");
      if (first) res.setHeader("ETag", '"first"');
      const name = first ? "co.tbrkr.herald_0.3.0-rc1_all.ipk" : "co.tbrkr.herald_0.3.0_all.ipk";
      res.end(JSON.stringify(Array(first ? 10 : 1).fill({ tag_name: "test-preview", prerelease: true,
        assets: [{ name, browser_download_url: baseUrl + "/cdn/" + name, size: 1200 }] })));
    });
    await new Promise(resolve => local.listen(0, "127.0.0.1", resolve));
    try {
      const client = new HeraldWebosReleaseClient({ allowLoopbackHttp: true, apiBaseUrl: "http://127.0.0.1:" + local.address().port });
      for (let i = 0; i < 2; i++) assert.equal((await client.fetchLatestRelease()).assetName, "co.tbrkr.herald_0.3.0_all.ipk");
      assert.equal(requests[2], '"first"');
      assert.match(requests[1], /page=2$/);
    } finally { local.close(); }
  });

  test("a missing exact tag retains RELEASE_NOT_FOUND without hiding other HTTP failures", async () => {
    const client = new HeraldWebosReleaseClient({ apiBaseUrl: baseUrl, allowLoopbackHttp: true });
    await assert.rejects(client.fetchLatestRelease({ tag: "v99.99.99" }), { code: "RELEASE_NOT_FOUND" });
    await assert.rejects(client.fetchLatestRelease({ repo: "missing/repo" }), { code: "RELEASE_HTTP_ERROR", statusCode: 404 });
  });

  test("fetches latest non-draft overlay/store release and downloads SHA-256-verified .ipk across allowlisted redirect", async () => {
    const client = new HeraldWebosReleaseClient({
      apiBaseUrl: baseUrl,
      allowLoopbackHttp: true,
    });

    const overlayRelease = await client.fetchLatestRelease({ profile: "overlay" });
    assert.equal(overlayRelease.tag, "v0.2.0");
    assert.equal(overlayRelease.assetName, "co.tbrkr.herald_0.2.0_all.ipk");
    assert.equal(overlayRelease.sha256AssetName, "co.tbrkr.herald_0.2.0_all.ipk.sha256");

    const destPath = path.join(tmpDir, "verified-overlay.ipk");
    const result = await client.downloadVerifiedIpk({
      ipkUrl: overlayRelease.ipkUrl,
      sha256Url: overlayRelease.sha256Url,
      destPath,
    });

    assert.equal(result.path, destPath);
    assert.equal(result.sha256, overlaySha);
    assert.equal(result.sizeBytes, overlayBuf.length);
    assert.equal(result.finalUrl, `${baseUrl}/cdn/overlay.ipk`);
    assert.deepEqual(fs.readFileSync(destPath), overlayBuf);
    assert.equal(inspectIpkFile(destPath).version, "0.2.0");

    const storeRelease = await client.fetchLatestRelease({ tag: "v0.2.0", profile: "store" });
    assert.equal(storeRelease.assetName, "co.tbrkr.herald-store_0.2.0_all.ipk");
    const storeDest = path.join(tmpDir, "verified-store.ipk");
    const storeRes = await client.downloadVerifiedIpk({
      ipkUrl: storeRelease.ipkUrl,
      expectedSha256: storeSha,
      destPath: storeDest,
    });
    assert.equal(storeRes.sha256, storeSha);
  });

  test("fails closed on SHA-256 mismatch, missing/malformed checksum, foreign/non-HTTPS redirect, and >5 redirects", async () => {
    const client = new HeraldWebosReleaseClient({
      apiBaseUrl: baseUrl,
      allowLoopbackHttp: true,
    });

    // 1. Checksum mismatch deletes temp file and never writes destPath
    const mismatchDest = path.join(tmpDir, "mismatch.ipk");
    await assert.rejects(
      () =>
        client.downloadVerifiedIpk({
          ipkUrl: `${baseUrl}/cdn/overlay.ipk`,
          sha256Url: `${baseUrl}/cdn/bad.sha256`,
          destPath: mismatchDest,
        }),
      { code: "CHECKSUM_MISMATCH" },
    );
    assert.equal(fs.existsSync(mismatchDest), false);
    const leftoverTmps = fs.readdirSync(tmpDir).filter((f) => f.endsWith(".tmp"));
    assert.deepEqual(leftoverTmps, []);

    // 2. Missing checksum (neither expectedSha256 nor sha256Url)
    await assert.rejects(
      () =>
        client.downloadVerifiedIpk({
          ipkUrl: `${baseUrl}/cdn/overlay.ipk`,
          destPath: path.join(tmpDir, "no-sum.ipk"),
        }),
      { code: "MISSING_CHECKSUM" },
    );

    // 3. Malformed sidecar checksum
    await assert.rejects(
      () =>
        client.downloadVerifiedIpk({
          ipkUrl: `${baseUrl}/cdn/overlay.ipk`,
          sha256Url: `${baseUrl}/cdn/malformed.sha256`,
          destPath: path.join(tmpDir, "bad-sum.ipk"),
        }),
      { code: "MISSING_CHECKSUM" },
    );

    // 4. Foreign redirect rejected
    await assert.rejects(
      () =>
        client.downloadVerifiedIpk({
          ipkUrl: `${baseUrl}/redirect/foreign`,
          expectedSha256: overlaySha,
          destPath: path.join(tmpDir, "foreign.ipk"),
        }),
      { code: "DISALLOWED_RELEASE_HOST" },
    );

    // 5. Non-HTTPS downgrade redirect rejected
    await assert.rejects(
      () =>
        client.downloadVerifiedIpk({
          ipkUrl: `${baseUrl}/redirect/downgrade`,
          expectedSha256: overlaySha,
          destPath: path.join(tmpDir, "downgrade.ipk"),
        }),
      { code: "INSECURE_RELEASE_URL" },
    );

    // 6. Redirect loop (> 5 hops) rejected
    await assert.rejects(
      () =>
        client.downloadVerifiedIpk({
          ipkUrl: `${baseUrl}/redirect/loop/0`,
          expectedSha256: overlaySha,
          destPath: path.join(tmpDir, "loop.ipk"),
        }),
      { code: "TOO_MANY_REDIRECTS" },
    );
  });
});

// ---------------------------------------------------------------------------
// 3. Homebrew constants & hardened POSIX init.d script tests
// ---------------------------------------------------------------------------

describe("homebrew_scripts", () => {
  test("writable Homebrew release uses only the verified private bytes across a source replacement", () => {
    const dir = fs.mkdtempSync(path.join(os.tmpdir(), "herald-release-"));
    const service = path.join(dir, HERALD_SERVICE_ID);
    const runDir = path.join(dir, "run");
    const parent = path.join(dir, "homebrew");
    const wrapper = path.join(parent, "run-js-service");
    const hook = path.join(dir, "hook");
    const stock = path.join(dir, "stock");
    const calls = path.join(dir, "calls");
    const snapshot = path.join(runDir, "verified-run-js-service");
    const pidFile = path.join(runDir, "herald-receiver.pid");
    const run = action => spawnSync(hook, [action], {
      encoding: "utf8", timeout: 15_000, env: { ...process.env, PATH: dir + ":" + process.env.PATH },
    });
    const sample = [
      "#!/bin/sh",
      'test "$1" = -n && test "$2" = "$PWD" || exit 2',
      'printf "%s %s\\n" "$0" "$(stat -c %a "$0")" >> "' + calls + '"',
      "exec node -e 'process.title = \"co.tbrkr.herald.service\"; setInterval(() => {}, 1000)'",
    ].join("\n");
    const digest = crypto.createHash("sha256").update(sample).digest("hex");
    const changed = '#!/bin/sh\necho changed >> "' + calls + '"\nexit 1\n';
    try {
      fs.mkdirSync(parent);
      fs.mkdirSync(service);
      fs.writeFileSync(path.join(service, "service.js"), "// stub");
      fs.writeFileSync(stock, "#!/bin/sh\nexit 1\n", { mode: 0o755 });
      fs.writeFileSync(wrapper, sample);
      fs.chmodSync(parent, 0o777);
      fs.chmodSync(wrapper, 0o777);
      // Swap the original after validation and before exec, without timing assumptions.
      fs.writeFileSync(path.join(dir, "nohup"), '#!/bin/sh\ncp "' + dir + '/changed" "' + wrapper +
        '"\nexec "$@"\n', { mode: 0o755 });
      fs.writeFileSync(path.join(dir, "changed"), changed);
      fs.writeFileSync(path.join(dir, "luna-send"), '#!/bin/sh\necho luna >> "' + calls +
        '"\necho \'{"returnValue":true,"ok":true}\'\n', { mode: 0o755 });
      fs.writeFileSync(path.join(service, "package.json"), JSON.stringify({ name: HERALD_SERVICE_ID, version: "0.2.0" }));
      fs.writeFileSync(hook, INITD_HERALD_RECEIVER_SCRIPT
        .replace("c4a05eb8a57732bded081c22d3e33d4cdb8bf6a5104e6b167773b8c715c77ae3", digest)
        .replace(/^TRUST_ROOT=.*$/m, 'TRUST_ROOT="' + dir + '"')
        .replace("/proc/net/tcp /proc/net/tcp6", "/dev/null")
        .replace(/^HBC_RUNNER=.*$/m, 'HBC_RUNNER="' + wrapper + '"')
        .replace(/^RUNNER=.*$/m, 'RUNNER="' + stock + '"')
        .replace(/^RUN_DIR=.*$/m, 'RUN_DIR="' + runDir + '"')
        .replace(/^SERVICE_DIR=.*$/m, 'SERVICE_DIR="' + service + '"'), { mode: 0o755 });
      const start = run("start");
      assert.equal(start.status, 0, start.stderr);
      assert.equal(fs.readFileSync(wrapper, "utf8"), changed);
      assert.equal(fs.readFileSync(calls, "utf8"), snapshot + " 500\n");
      assert.equal(fs.existsSync(snapshot), false);
      assert.equal(run("status").status, 0);
      assert.equal(run("stop").status, 0);
      assert.equal(fs.existsSync(pidFile), false);
      fs.writeFileSync(wrapper, sample + "\n");
      assert.equal(run("start").status, 1);
      fs.writeFileSync(wrapper, sample);
      fs.chmodSync(stock, 0o777);
      assert.equal(run("start").status, 1);
      assert.equal(fs.readFileSync(calls, "utf8"), snapshot + " 500\nluna\nluna\n");
      assert.equal(fs.existsSync(snapshot), false);
    } finally {
      if (fs.existsSync(pidFile)) run("stop");
      fs.rmSync(dir, { recursive: true, force: true });
    }
  });

  test("Luna boot survives a permission reset, verifies TLS and stays passive on status and stop", async () => {
    const dir = fs.mkdtempSync(path.join(os.tmpdir(), "herald-luna-"));
    const runDir = path.join(dir, "run");
    const wrapperDir = path.join(dir, "homebrew");
    const wrapper = path.join(wrapperDir, "run-js-service");
    const service = path.join(dir, HERALD_SERVICE_ID);
    const hook = path.join(dir, "boot");
    const log = path.join(runDir, "herald-receiver.log");
    const calls = path.join(dir, "calls");
    const delays = path.join(dir, "delays");
    const readCalls = () => fs.readFileSync(calls, "utf8").trim().split("\n").filter(Boolean);
    const run = (action, env = {}) => promisify(execFile)(hook, action ? [action] : [], {
      env: { ...process.env, PATH: dir + ":" + process.env.PATH, ...env }, timeout: 24_000,
    });
    let server;
    try {
      fs.mkdirSync(wrapperDir);
      fs.mkdirSync(service);
      fs.writeFileSync(calls, "");
      fs.writeFileSync(path.join(service, "service.js"), "// stub");
      fs.writeFileSync(path.join(service, "package.json"), JSON.stringify({name: HERALD_SERVICE_ID, version: "0.2.0"}));
      fs.writeFileSync(wrapper, '#!/bin/sh\necho wrapper >> "' + calls + '"\nexit 1\n', { mode: 0o755 });
      fs.chmodSync(wrapper, 0o777);
      fs.chmodSync(wrapperDir, 0o777);
      fs.writeFileSync(path.join(dir, "luna-send"), [
        "#!/bin/sh",
        'echo "$*" >> "' + calls + '"',
        'if [ "$(wc -l < "' + calls + '")" -lt "${READY_ON_CALL:-0}" ]; then exit 1; fi',
        'cat "' + dir + '/reply"',
      ].join("\n"), { mode: 0o755 });
      // The fake bus is ready on a given attempt. Advance just its retry
      // clock, recording the requested delays. The TLS server and the
      // per-attempt timeouts still use real time.
      const shell = INITD_HERALD_RECEIVER_SCRIPT
        .replace('const { performance } = require("perf_hooks");', [
          'const clock = require("perf_hooks").performance;',
          'let elapsed = 0;',
          'const performance = { now: () => clock.now() + elapsed };',
          'Atomics.wait = (_, index, value, ms) => {',
          '  elapsed += ms;',
          '  fs.appendFileSync(' + JSON.stringify(delays) + ', ms + "\\n");',
          '};',
        ].join("\n"))
        .replace(/^SERVICE_DIR=.*$/m, 'SERVICE_DIR="' + service + '"')
        .replace(/^HBC_RUNNER=.*$/m, 'HBC_RUNNER="' + wrapper + '"')
        .replace(/^RUNNER=.*$/m, 'RUNNER="' + dir + '/missing"')
        .replace(/^RUN_DIR=.*$/m, 'RUN_DIR="' + runDir + '"')
        .replace(/^TRUST_ROOT=.*$/m, 'TRUST_ROOT="' + dir + '"')
        .replace("/proc/net/tcp /proc/net/tcp6", '"' + dir + '/tcp"')
        .replace(/^check_owner\(\) \{/m, [
          'stat() {',
          '  if [ "$3" = "' + wrapper + '" ] && [ -n "${MOCK_OWNER:-}" ] && [ "$2" = "%u" ]; then',
          '    echo "$MOCK_OWNER"',
          '  else command stat "$@"; fi',
          '}',
          'check_owner() {',
        ].join("\n"));
      fs.writeFileSync(hook, shell, {mode: 0o755});
      await promisify(execFile)("openssl", ["req", "-x509", "-newkey", "ec", "-pkeyopt", "ec_paramgen_curve:P-256",
        "-nodes", "-days", "1", "-subj", "/CN=localhost", "-keyout", "key", "-out", "cert"], { cwd: dir });
      const cert = fs.readFileSync(path.join(dir, "cert"));
      const pin = crypto.createHash("sha256").update(new crypto.X509Certificate(cert).raw).digest("hex");
      const info = { ok: true, app: "herald", edition: "webos", version: "0.2.0", id: "tv-a", cert_sha256: pin };
      server = https.createServer({ cert, key: fs.readFileSync(path.join(dir, "key")) }, (req, res) => {
        assert.equal(req.url, "/v1/info");
        res.end(JSON.stringify(info));
      });
      await new Promise(resolve => server.listen(0, "127.0.0.1", resolve));
      const reply = { returnValue: true, ok: true, id: info.id, port: server.address().port, cert_sha256: pin };
      const respond = r => fs.writeFileSync(path.join(dir, "reply"), JSON.stringify(r));
      respond(reply);
      const started = await run("start", { MOCK_OWNER: "1001" });
      assert.match(started.stdout, /running \(Luna\)/);
      assert.match(fs.readFileSync(log, "utf8"), /1001.*777.*Luna/);
      assert.equal(fs.statSync(log).mode & 0o777, 0o600);
      assert.equal(fs.existsSync(path.join(runDir, "herald-receiver.pid")), false);
      assert.match((await run("status")).stdout, /running \(Luna\)/);
      await run("start");
      assert.deepEqual(readCalls(), ["-n 1 luna://" + HERALD_SERVICE_ID + "/status {}"]);
      info.version = "0.1.3";
      await assert.rejects(run("status"), { code: 3 });
      info.version = "0.2.0";
      info.ok = 1;
      await assert.rejects(run("status"), { code: 3 });
      info.ok = true;
      info.cert_sha256 = pin.toUpperCase();
      fs.writeFileSync(path.join(dir, "tcp"), "0: 00000000:1F2B 00000000:0000 0A\n");
      assert.match((await run("restart")).stdout, /running \(Luna\)/);
      assert.match((await run("stop")).stdout, /left running/);
      assert.match((await run("status")).stdout, /running \(Luna\)/);
      fs.writeFileSync(path.join(dir, "tcp"), "");
      assert.equal(readCalls().length, 1, "status and stop never wake the service");
      assert.ok(server.listening);
      fs.rmSync(runDir, { recursive: true });
      await run("start"); // Owner is now trusted, mode reset to 0777 at boot.
      assert.match(fs.readFileSync(log, "utf8"), /777.*Luna/);
      fs.chmodSync(wrapper, 0o755);
      fs.rmSync(path.join(runDir, "luna.json"));
      await run("restart"); // Parent alone remains writable.
      assert.match(fs.readFileSync(log, "utf8"), /homebrew .*777.*Luna/);
      assert.equal(readCalls().length, 3);
      fs.rmSync(path.join(runDir, "luna.json"));
      fs.writeFileSync(path.join(dir, "tcp"), "0: 00000000:1F2B 00000000:0000 0A\n");
      await assert.rejects(run("start"), { code: 4 });
      assert.equal(readCalls().length, 3, "an existing listener must never be adopted");
      fs.writeFileSync(path.join(dir, "tcp"), "");
      respond({ ...reply, cert_sha256: "0".repeat(64) });
      await assert.rejects(run("start"), { code: 1 });
      await assert.rejects(run("status"), { code: 3 });
      assert.match(fs.readFileSync(log, "utf8"), /HTTPS/);
      assert.ok(readCalls().every(line => line.startsWith("-n 1 luna://")));
      assert.equal(fs.statSync(wrapperDir).mode & 0o777, 0o777);
      assert.equal(fs.statSync(wrapper).mode & 0o777, 0o755);
      respond({returnValue: false, errorText: "test bus details"});
      const before = readCalls().length;
      await assert.rejects(run("start"), { code: 1 });
      assert.equal(readCalls().length, before + 5, "denied activation is bounded");
      assert.deepEqual(fs.readFileSync(delays, "utf8").trim().split("\n").map(Number),
        [1000, 2000, 3000, 4000], "the retries back off");
      fs.writeFileSync(delays, "");
      assert.doesNotMatch(fs.readFileSync(log, "utf8"), /test bus details/);
      respond(reply);
      const ready = readCalls().length + 4;
      await run("start", { READY_ON_CALL: String(ready) });
      assert.equal(readCalls().length, ready, "retry through three immediate bus failures");
      assert.deepEqual(fs.readFileSync(delays, "utf8").trim().split("\n").map(Number), [1000, 2000, 3000]);
      assert.equal(fs.statSync(path.join(runDir, "luna.json")).mode & 0o777, 0o600);
      await new Promise(resolve => server.close(resolve));
      await assert.rejects(run("status"), { code: 3 });
      assert.equal(readCalls().length, ready, "a stale receipt must not wake the receiver");
    } finally {
      if (server) server.close();
      fs.rmSync(dir, { recursive: true, force: true });
    }
  });

  test("listener guard checks the default port even without Node or valid settings and honors custom ports", () => {
    const dir = fs.mkdtempSync(path.join(os.tmpdir(), "herald-listener-"));
    try {
      const data = path.join(dir, "data");
      fs.mkdirSync(data);
      const tcp = path.join(dir, "tcp");
      const tcp6 = path.join(dir, "tcp6");
      fs.writeFileSync(tcp, "0: 00000000:1F2B 00000000:0000 0A\n");
      fs.writeFileSync(tcp6, "0: 00000000000000000000000000000000:2000 00000000:0000 0A\n");
      const script = INITD_HERALD_RECEIVER_SCRIPT.slice(0, INITD_HERALD_RECEIVER_SCRIPT.indexOf("do_start()"))
        .replace(/^SERVICE_DIR=.*$/m, 'SERVICE_DIR="' + dir + '"')
        .replaceAll("/home/root", dir + "/root")
        .replaceAll("/media/internal", dir + "/media")
        .replace("/proc/net/tcp /proc/net/tcp6", '"' + tcp + '" "' + tcp6 + '"');
      const check = (settings, prefix = "") => {
        fs.writeFileSync(path.join(data, "settings.json"), settings);
        const result = spawnSync("sh", ["-c", script + '\n' + prefix + '\nlistener_present && echo "$port"'], {
          encoding: "utf8", env: { ...process.env, HOME: "/" },
        });
        return result.stdout.trim();
      };
      const custom = '{"schema":2,"device":{"port":8192}}';
      assert.equal(check(custom), "8192");
      assert.equal(check(custom, "node() { return 127; }"), "7979");
      for (const bad of ["{", "{}", '{"schema":2,"device":{}}', '{"schema":2,"device":{"port":80}}']) {
        assert.equal(check(bad), "7979");
      }
      fs.writeFileSync(tcp, "0: 00000000:1F2B 00000000:0000 01\n");
      assert.equal(check("{}"), "");
    } finally { fs.rmSync(dir, { recursive: true, force: true }); }
  });

  test("Homebrew -n survives exec and LG title changes, and stale process identities fail closed", () => {
    const dir = fs.mkdtempSync(path.join(os.tmpdir(), "herald-hbc-"));
    const service = path.join(dir, HERALD_SERVICE_ID);
    const runtime = path.join(dir, "run");
    const runner = path.join(dir, "run-js-service");
    const system = path.join(dir, "stock");
    const script = path.join(dir, "hook");
    const pidFile = path.join(runtime, "herald-receiver.pid");
    const run = (action = "start") => spawnSync(script, [action], { encoding: "utf8", timeout: 20_000 });
    let child;
    try {
      fs.mkdirSync(service);
      fs.writeFileSync(path.join(service, "service.js"), "// stub");
      fs.writeFileSync(system, "#!/bin/sh\ntouch fallback-called\nexit 1\n", { mode: 0o755 });
      const sockets = path.join(dir, "tcp");
      fs.writeFileSync(sockets, "");
      fs.writeFileSync(script, INITD_HERALD_RECEIVER_SCRIPT
        .replace(/^TRUST_ROOT=.*$/m, 'TRUST_ROOT="' + dir + '"')
        .replace("/proc/net/tcp /proc/net/tcp6", '"' + sockets + '"')
        .replace(/^HBC_RUNNER=.*$/m, 'HBC_RUNNER="' + runner + '"')
        .replace(/^RUNNER=.*$/m, 'RUNNER="' + system + '"')
        .replace(/^RUN_DIR=.*$/m, 'RUN_DIR="' + runtime + '"')
        .replace(/^SERVICE_DIR=.*$/m, 'SERVICE_DIR="' + service + '"'), { mode: 0o755 });
      fs.writeFileSync(runner, "#!/bin/sh\nexit 1\n", { mode: 0o600 });
      assert.equal(run().status, 1);
      fs.chmodSync(runner, 0o777);
      assert.match(run().stderr, /refusing writable/);
      fs.chmodSync(runner, 0o755);
      assert.equal(run().status, 1);
      assert.equal(run("status").status, 3);
      assert.equal(fs.existsSync(pidFile), false);
      assert.equal(fs.existsSync(path.join(service, "fallback-called")), false);
      fs.writeFileSync(sockets, "0: 00000000:1F2B 00000000:0000 0A\n");
      const deferred = run("restart");
      assert.equal(deferred.status, 4);
      assert.match(deferred.stderr, /startup deferred until reboot/);
      assert.equal(fs.existsSync(pidFile), false);
      fs.writeFileSync(sockets, "");
      // A short-lived wrapper can outlast the first status sample.
      fs.writeFileSync(runner, "#!/bin/sh\nsleep 1.5\nexit 1\n");
      assert.equal(run().status, 1);
      assert.equal(fs.existsSync(pidFile), false);
      // A live child that fails verification must be rolled back, not orphaned.
      fs.writeFileSync(runner, [
        "#!/bin/sh",
        "echo $$ > child",
        "cd ..",
        "exec node -e 'process.title = \"co.tbrkr.herald.service\"; setInterval(() => {}, 1000)'",
      ].join("\n"));
      assert.equal(run().status, 1);
      child = Number(fs.readFileSync(path.join(service, "child"), "utf8"));
      assert.equal(fs.existsSync(pidFile), false);
      assert.equal(fs.existsSync("/proc/" + child + "/exe"), false);
      child = null;
      const lock = path.join(runtime, "control.lock");
      fs.mkdirSync(lock);
      assert.match(run("start").stderr, /in progress/);
      const owner = path.join(lock, "owner.99999999.1");
      fs.mkdirSync(owner);
      assert.equal(run("stop").status, 0);
      assert.equal(fs.existsSync(lock), false, "reclaims only a confirmed stale lock");
      fs.writeFileSync(runner, [
        "#!/bin/sh",
        'test "$1" = -n && test "$2" = "$PWD" || exit 2',
        "exec node -e 'process.title = \"co.tbrkr.herald.service\"; setInterval(() => {}, 1000)'",
      ].join("\n"));
      // Losing the caller's stdout after publishing the pidfile must not
      // trigger cleanup of the verified receiver.
      const start = spawnSync("sh", ["-c", 'exec "$1" start >&-', "test", script],
        { encoding: "utf8", timeout: 20_000 });
      assert.ok(fs.existsSync(pidFile), start.stderr);
      const record = fs.readFileSync(pidFile, "utf8");
      assert.match(record, /^\d+ \d+\n$/);
      child = Number(record.split(" ")[0]);
      assert.equal(fs.statSync(pidFile).mode & 0o777, 0o600);
      assert.equal(fs.statSync(runtime).mode & 0o777, 0o700);
      assert.equal(run("status").status, 0, start.stderr);
      assert.equal(start.status, 0, start.stderr);
      const again = spawnSync("sh", ["-c", 'exec "$1" start >&-', "test", script], { encoding: "utf8", timeout: 20_000 });
      assert.equal(again.status, 0, again.stderr);
      assert.equal(run("start").status, 0);
      assert.equal(fs.readFileSync(pidFile, "utf8"), record);
      fs.writeFileSync(pidFile, child + " 0\n");
      assert.equal(run("status").status, 3);
      assert.equal(run("stop").status, 0);
      assert.doesNotThrow(() => process.kill(child, 0));
      fs.writeFileSync(pidFile, record.trimEnd(), { mode: 0o600 });
      assert.equal(run("status").status, 0);
      // Package replacement can delete and recreate the service directory.
      fs.rmSync(service, { recursive: true });
      fs.mkdirSync(service);
      fs.writeFileSync(path.join(service, "service.js"), "// replacement");
      assert.equal(run("stop").status, 0);
      assert.equal(fs.existsSync("/proc/" + child + "/exe"), false);
      assert.equal(run("status").status, 3);
      assert.equal(fs.existsSync(pidFile), false);
      child = null;
    } finally {
      if (child) {
        try { process.kill(child, "SIGKILL"); } catch {}
      }
      fs.rmSync(dir, { recursive: true, force: true });
    }
  });

  test("exports canonical constants and hardened POSIX /bin/sh init.d script passing sh -n and shellcheck -s sh", () => {
    assert.equal(HERALD_APP_ID, "co.tbrkr.herald");
    assert.equal(HERALD_SERVICE_ID, "co.tbrkr.herald.service");
    assert.equal(
      WEBOSBREW_ELEVATE_BIN,
      "/media/developer/apps/usr/palm/services/org.webosbrew.hbchannel.service/elevate-service",
    );
    assert.equal(WEBOSBREW_INITD_PATH, "/var/lib/webosbrew/init.d/herald-receiver");

    assert.ok(INITD_HERALD_RECEIVER_SCRIPT.startsWith("#!/bin/sh\nset -eu\n"));
    assert.ok(!INITD_HERALD_RECEIVER_SCRIPT.includes("\r"), "must use LF line endings only");
    assert.ok(INITD_HERALD_RECEIVER_SCRIPT.includes('RUN_DIR="/var/run/herald-receiver"'));
    assert.ok(INITD_HERALD_RECEIVER_SCRIPT.includes('PIDFILE="$RUN_DIR/herald-receiver.pid"'));
    assert.ok(INITD_HERALD_RECEIVER_SCRIPT.includes('LOGFILE="$RUN_DIR/herald-receiver.log"'));
    assert.ok(INITD_HERALD_RECEIVER_SCRIPT.includes("stat -c '%u'"));
    assert.ok(INITD_HERALD_RECEIVER_SCRIPT.includes('[ "$arg" = "$SERVICE_DIR" ]'));

    const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), "herald-initd-lint-"));
    try {
      const scriptPath = path.join(tmpDir, "herald-receiver");
      fs.writeFileSync(scriptPath, INITD_HERALD_RECEIVER_SCRIPT, { encoding: "utf8", mode: 0o755 });

      const shCheck = spawnSync("/bin/sh", ["-n", scriptPath], { encoding: "utf8" });
      assert.equal(shCheck.status, 0, `sh -n failed: ${shCheck.stderr}`);

      const scCheck = spawnSync("shellcheck", ["-s", "sh", scriptPath], { encoding: "utf8" });
      if (scCheck.error?.code !== "ENOENT") {
        assert.equal(
          scCheck.status,
          0,
          `shellcheck -s sh failed:\n${scCheck.stdout}\n${scCheck.stderr}`,
        );
      }
    } finally {
      fs.rmSync(tmpDir, { recursive: true, force: true });
    }
  });
});

// ---------------------------------------------------------------------------
// 4. OpenSSH option validation (real /usr/bin/ssh -G) & mock ssh/sftp harness
// ---------------------------------------------------------------------------

function createMockSshHarness(harnessDir) {
  const remoteRoot = path.join(harnessDir, "remote_fs");
  const auditLog = path.join(harnessDir, "audit.jsonl");
  const statePath = path.join(harnessDir, "state.json");

  fs.mkdirSync(path.join(remoteRoot, "media/developer/temp"), { recursive: true });
  fs.mkdirSync(path.join(remoteRoot, "tmp"), { recursive: true });
  fs.mkdirSync(path.join(remoteRoot, "var/lib/webosbrew/init.d"), { recursive: true });
  fs.mkdirSync(path.join(remoteRoot, "var/luna/preferences"), { recursive: true });

  const initialState = {
    hostKeyMismatch: false,
    installBehavior: "success", // "success" | "ipkg_fail" | "fallback_127" | "incomplete"
    listAppsMode: "dev_listApps", // "dev_listApps" | "launchPoints_fallback"
    launchBehavior: "success", // "success" | "fail"
    devmodeToken: "MockDevModeToken_AbCdEf0123456789",
    initdStatusRunning: true,
    uploadedSnapshots: {},
  };
  fs.writeFileSync(statePath, JSON.stringify(initialState, null, 2));

  const mockSshPath = path.join(harnessDir, "mock-ssh");
  const mockSftpPath = path.join(harnessDir, "mock-sftp");

  const mockSshSource = `#!/usr/bin/env node
import crypto from "node:crypto";
import fs from "node:fs";
import path from "node:path";

const REMOTE_ROOT = ${JSON.stringify(remoteRoot)};
const AUDIT_LOG = ${JSON.stringify(auditLog)};
const STATE_PATH = ${JSON.stringify(statePath)};

const argv = process.argv.slice(2);
const state = JSON.parse(fs.readFileSync(STATE_PATH, "utf8"));

function logAudit(entry) {
  fs.appendFileSync(AUDIT_LOG, JSON.stringify(entry) + "\\n");
}

function getOption(name) {
  for (let i = 0; i < argv.length - 1; i += 1) {
    if (argv[i] === "-o" && argv[i + 1].startsWith(name + "=")) {
      return argv[i + 1].slice(name.length + 1).replace(/^"|"$/g, "");
    }
  }
  return null;
}

const dashDashIdx = argv.indexOf("--");
const target = dashDashIdx >= 0 ? argv[dashDashIdx + 1] : "";
const remoteCmd = dashDashIdx >= 0 ? argv.slice(dashDashIdx + 2).join(" ") : "";
const strictCheck = getOption("StrictHostKeyChecking");
const knownHosts = getOption("UserKnownHostsFile");

logAudit({ bin: "ssh", argv, dashDashIdx, target, remoteCmd, strictCheck, knownHosts });

if (state.hostKeyMismatch) {
  process.stderr.write("@@@@@@@@@@@@@@@@@@@@@@@@@@@@@@@@@@@@@@@@@@@@@@@@@@@@@@@@@@@\\n");
  process.stderr.write("@    WARNING: REMOTE HOST IDENTIFICATION HAS CHANGED!     @\\n");
  process.stderr.write("@@@@@@@@@@@@@@@@@@@@@@@@@@@@@@@@@@@@@@@@@@@@@@@@@@@@@@@@@@@\\n");
  process.stderr.write("Host key verification failed.\\n");
  process.exit(255);
}

// Simulate TOFU pinning on accept-new.
if (strictCheck === "accept-new" && knownHosts) {
  fs.writeFileSync(knownHosts, "[192.0.2.10]:9922 ssh-rsa AAAAB3NzaC1yc2EAAAADAQABAAABAQMockKey\\n", { mode: 0o600 });
}

// Handle rm -f -- '<path>'
const rmMatch = /^rm -f -- '([^']+)'$/.exec(remoteCmd);
if (rmMatch) {
  const remotePath = rmMatch[1];
  const mapped = path.join(REMOTE_ROOT, remotePath.replace(/^\\//, ""));
  try { fs.unlinkSync(mapped); } catch {}
  process.exit(0);
}

// Handle cat /var/luna/preferences/devmode_enabled
if (remoteCmd === "cat /var/luna/preferences/devmode_enabled") {
  process.stdout.write(state.devmodeToken + "\\n");
  process.exit(0);
}

if (remoteCmd.includes("chmod 1777")) process.exit(0);
if (remoteCmd.includes("chmod 0644")) {
  const filename = remoteCmd.split("'")[1];
  fs.chmodSync(path.join(REMOTE_ROOT, filename), 0o644);
  process.exit(0);
}
if (remoteCmd.includes("echo standard")) {
  const hook = path.join(REMOTE_ROOT, "var/lib/webosbrew/init.d/herald-receiver");
  const digest = fs.existsSync(hook) ? crypto.createHash("sha256").update(fs.readFileSync(hook)).digest("hex") : "absent";
  process.stdout.write(digest + "\\nelevated\\n");
  process.exit(0);
}
// Handle elevate-service
if (remoteCmd.includes("elevate-service")) {
  process.stdout.write("Elevated co.tbrkr.herald.service\\n");
  process.exit(0);
}

// Handle init.d chmod + restart
if (remoteCmd.includes("/var/lib/webosbrew/init.d/herald-receiver") && remoteCmd.includes("restart")) {
  const mapped = path.join(REMOTE_ROOT, "var/lib/webosbrew/init.d/herald-receiver");
  const tmp = /[.]herald-receiver[.]tmp-[a-f0-9]+/.exec(remoteCmd);
  if (tmp) fs.renameSync(path.join(path.dirname(mapped),tmp[0]), mapped);
  if (!fs.existsSync(mapped)) {
    process.stderr.write("init.d script not uploaded\\n");
    process.exit(1);
  }
  fs.chmodSync(mapped, 0o755);
  process.stdout.write("herald-receiver: running (pid 4242)\\n");
  process.exit(0);
}

// Handle init.d status
if (remoteCmd.includes("/var/lib/webosbrew/init.d/herald-receiver") && remoteCmd.includes("status")) {
  if (state.initdStatusRunning) {
    process.stdout.write(state.lunaManaged ? "herald-receiver: running (Luna)\\n" : "herald-receiver: running (pid 4242)\\n");
    process.exit(0);
  }
  process.stdout.write("herald-receiver: stopped\\n");
  process.exit(3);
}

// Handle luna-send-pub / luna-send
const isPub = remoteCmd.startsWith("luna-send-pub ");
if (remoteCmd.includes("dev/install")) {
  if (state.installBehavior === "fallback_127" && isPub) {
    process.stderr.write("sh: luna-send-pub: not found\\n");
    process.exit(127);
  }

  process.stdout.write(JSON.stringify({ returnValue: true, subscribed: true }, null, 2) + "\\n");

  if (state.installBehavior === "incomplete") {
    process.exit(0);
  }

  setTimeout(() => {
    process.stdout.write(JSON.stringify({
      id: "co.tbrkr.herald",
      details: { state: "installing", progress: 50 },
      statusValue: 25
    }, null, 2) + "\\n");
  }, 20);

  setTimeout(() => {
    if (state.installBehavior === "ipkg_fail") {
      process.stdout.write(JSON.stringify({
        id: "co.tbrkr.herald",
        details: { state: "install failed", reason: "FAILED_IPKG_INSTALL", errorCode: -11 },
        statusValue: 24
      }, null, 2) + "\\n");
    } else {
      process.stdout.write(JSON.stringify({
        id: "co.tbrkr.herald",
        details: { state: "installed", packageId: "co.tbrkr.herald" },
        statusValue: 30
      }, null, 2) + "\\n");
    }
    // Keep open like real luna-send -i subscription until SIGTERM arrives!
    setTimeout(() => process.exit(0), 30000);
  }, 45);
  process.on("SIGTERM", () => process.exit(0));
} else if (remoteCmd.includes("dev/remove")) {
  process.stdout.write(JSON.stringify({ returnValue: true, subscribed: true }) + "\\n");
  setTimeout(() => {
    process.stdout.write(JSON.stringify({
      id: "co.tbrkr.herald",
      details: { state: "removed" },
      statusValue: 31
    }) + "\\n");
    setTimeout(() => process.exit(0), 30000);
  }, 20);
  process.on("SIGTERM", () => process.exit(0));
} else if (remoteCmd.includes("applicationManager/launch")) {
  if (state.launchBehavior === "success") {
    process.stdout.write(JSON.stringify({ returnValue: true, processId: "1001" }) + "\\n");
  } else {
    process.stdout.write(JSON.stringify({ returnValue: false, errorText: "App not installed" }) + "\\n");
  }
  process.exit(0);
} else if (remoteCmd.includes("dev/listApps")) {
  if (state.listAppsMode === "dev_listApps") {
    process.stdout.write(JSON.stringify({
      returnValue: true,
      apps: [{ id: "co.tbrkr.herald", title: "Herald", version: "0.1.0", type: "web" }]
    }) + "\\n");
  } else {
    process.stdout.write(JSON.stringify({
      returnValue: false,
      errorCode: -1,
      errorText: "Denied method call for dev/listApps"
    }) + "\\n");
  }
  process.exit(0);
} else if (remoteCmd.includes("listLaunchPoints")) {
  process.stdout.write(JSON.stringify({
    returnValue: true,
    launchPoints: [{ id: "co.tbrkr.herald", title: "Herald", version: "0.1.0", type: "web" }]
  }) + "\\n");
  process.exit(0);
} else {
  process.stderr.write("Unhandled mock ssh command: " + remoteCmd + "\\n");
  process.exit(1);
}
`;

  const mockSftpSource = `#!/usr/bin/env node
import crypto from "node:crypto";
import fs from "node:fs";
import path from "node:path";

const REMOTE_ROOT = ${JSON.stringify(remoteRoot)};
const AUDIT_LOG = ${JSON.stringify(auditLog)};
const STATE_PATH = ${JSON.stringify(statePath)};

const argv = process.argv.slice(2);
const state = JSON.parse(fs.readFileSync(STATE_PATH, "utf8"));

function unescapeSftpQuoted(token) {
  const inner = token.startsWith('"') && token.endsWith('"') ? token.slice(1, -1) : token;
  return inner.replace(/\\\\"/g, '"').replace(/\\\\\\\\/g, "\\\\");
}

function tokenizeLine(line) {
  const tokens = [];
  const regex = /"((?:\\\\.|[^"\\\\])*)"|(\\S+)/g;
  let match;
  while ((match = regex.exec(line)) !== null) {
    tokens.push(match[1] !== undefined ? unescapeSftpQuoted('"' + match[1] + '"') : match[2]);
  }
  return tokens;
}

const stdin = fs.readFileSync(0, "utf8");
fs.appendFileSync(AUDIT_LOG, JSON.stringify({ bin: "sftp", argv, stdin }) + "\\n");

if (state.hostKeyMismatch) {
  process.stderr.write("Host key verification failed.\\n");
  process.exit(255);
}

for (const rawLine of stdin.split(/\\r?\\n/)) {
  const line = rawLine.trim();
  if (!line) continue;
  const parts = tokenizeLine(line);
  const cmd = parts[0];
  if (cmd === "-mkdir" || cmd === "mkdir") {
    const mapped = path.join(REMOTE_ROOT, parts[1].replace(/^\\//, ""));
    fs.mkdirSync(mapped, { recursive: true });
  } else if (cmd === "put") {
    const localSrc = parts[1];
    const remoteDst = parts[2];
    const mapped = path.join(REMOTE_ROOT, remoteDst.replace(/^\\//, ""));
    fs.mkdirSync(path.dirname(mapped), { recursive: true });
    const bytes = fs.readFileSync(localSrc);
    fs.writeFileSync(mapped, bytes);
    const sha256 = crypto.createHash("sha256").update(bytes).digest("hex");
    state.uploadedSnapshots[remoteDst] = { sha256, sizeBytes: bytes.length };
    fs.writeFileSync(STATE_PATH, JSON.stringify(state, null, 2));
  }
}
process.exit(0);
`;

  fs.writeFileSync(mockSshPath, mockSshSource, { encoding: "utf8", mode: 0o755 });
  fs.writeFileSync(mockSftpPath, mockSftpSource, { encoding: "utf8", mode: 0o755 });

  return {
    mockSshPath,
    mockSftpPath,
    remoteRoot,
    auditLog,
    statePath,
    readState() {
      return JSON.parse(fs.readFileSync(statePath, "utf8"));
    },
    updateState(patch) {
      const current = JSON.parse(fs.readFileSync(statePath, "utf8"));
      Object.assign(current, patch);
      fs.writeFileSync(statePath, JSON.stringify(current, null, 2));
    },
    readAudit() {
      if (!fs.existsSync(auditLog)) {
        return [];
      }
      return fs
        .readFileSync(auditLog, "utf8")
        .trim()
        .split("\n")
        .filter(Boolean)
        .map((line) => JSON.parse(line));
    },
  };
}

describe("ssh_transport", () => {
  let tmpDir;
  let keyPath;
  let knownHostsPath;

  before(() => {
    tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), "herald-ssh-test-"));
    keyPath = path.join(tmpDir, "webos_rsa.key");
    knownHostsPath = path.join(tmpDir, "known_hosts");
    fs.writeFileSync(keyPath, "DUMMY-TEST-KEY-PLACEHOLDER\n", { mode: 0o600 });
    fs.chmodSync(keyPath, 0o600);
  });

  after(() => {
    fs.rmSync(tmpDir, { recursive: true, force: true });
  });

  test("validates quoting, SFTP escaping, Luna JSON stream parsing, and install output classification", () => {
    assert.equal(shellQuotePosix("hello"), "'hello'");
    assert.equal(shellQuotePosix("a'b$c`d`"), `'a'"'"'b$c\`d\`'`);
    assert.throws(() => shellQuotePosix("bad\0arg"), { code: SSH_ERROR_CODES.INVALID_ARGUMENT });

    assert.equal(escapeSftpPath("/tmp/a\"b\\c.ipk"), '"/tmp/a\\"b\\\\c.ipk"');
    assert.throws(() => escapeSftpPath("/tmp/bad\nline"), { code: SSH_ERROR_CODES.INVALID_ARGUMENT });
    assert.throws(() => escapeSftpPath("/tmp/bad\0nul"), { code: SSH_ERROR_CODES.INVALID_ARGUMENT });

    const prettyStream = [
      "{",
      '  "returnValue": true,',
      '  "subscribed": true,',
      '  "note": "brace { inside \\"string\\" } ok"',
      "}",
      '{"details":{"state":"installed","packageId":"co.tbrkr.herald"},"statusValue":30}',
    ].join("\n");
    const parsed = parseLunaJsonStream(prettyStream);
    assert.equal(parsed.length, 2);
    assert.equal(parsed[0].subscribed, true);
    assert.equal(parsed[1].statusValue, 30);

    // Installed
    const okRes = classifyLunaInstallOutput(parsed, "", 0);
    assert.equal(okRes.ok, true);
    assert.equal(okRes.terminal, true);
    assert.equal(okRes.state, "installed");

    // Incomplete (subscription ack only) fails closed
    const incompleteRes = classifyLunaInstallOutput([parsed[0]], "", 0);
    assert.equal(incompleteRes.ok, false);
    assert.equal(incompleteRes.terminal, false);
    assert.equal(incompleteRes.code, SSH_ERROR_CODES.INSTALL_FAILED);

    // IPKG failure
    const ipkgFail = classifyLunaInstallOutput(
      [{ details: { state: "install failed", reason: "FAILED_IPKG_INSTALL" }, statusValue: 31 }],
      "",
      0,
    );
    assert.equal(ipkgFail.ok, false);
    assert.equal(ipkgFail.code, SSH_ERROR_CODES.IPKG_INSTALL_FAILED);

    // Insufficient storage
    const storageFail = classifyLunaInstallOutput(
      [{ details: { state: "install failed", reason: "INSUFFICIENT_STORAGE" }, statusValue: 31 }],
      "",
      0,
    );
    assert.equal(storageFail.code, SSH_ERROR_CODES.INSUFFICIENT_STORAGE);

    // DevMode permission denied
    const permFail = classifyLunaInstallOutput(
      [{ returnValue: false, errorCode: -1, errorText: "Denied method call" }],
      "",
      0,
    );
    assert.equal(permFail.code, SSH_ERROR_CODES.DEVMODE_PERMISSION_DENIED);

    // Host key mismatch from stderr
    const hkFail = classifyLunaInstallOutput([], "Host key verification failed.\n", 255);
    assert.equal(hkFail.code, SSH_ERROR_CODES.HOST_KEY_MISMATCH);
  });

  test("validates buildSshBaseArgs options against real host /usr/bin/ssh -G and enforces key/symlink/host guards", () => {
    const kh = path.join(tmpDir, "real_ssh_g_known_hosts");
    const devArgs = buildSshBaseArgs({
      port: 9922,
      keyPath,
      knownHostsPath: kh,
      authMode: "key",
      connectTimeoutSec: 10,
      forSftp: false,
    });
    assert.ok(devArgs.includes("StrictHostKeyChecking=accept-new"));
    assert.ok(devArgs.includes("HostKeyAlgorithms=+ssh-rsa"));
    assert.ok(devArgs.includes("PubkeyAcceptedAlgorithms=+ssh-rsa"));
    assert.ok(devArgs.includes("IgnoreUnknown=WarnWeakCrypto"));
    assert.ok(devArgs.includes("WarnWeakCrypto=no-pq-kex"));
    assert.ok(
      devArgs.indexOf("IgnoreUnknown=WarnWeakCrypto") < devArgs.indexOf("WarnWeakCrypto=no-pq-kex"),
      "IgnoreUnknown=WarnWeakCrypto must precede WarnWeakCrypto=no-pq-kex",
    );

    const sshBin = fs.existsSync("/usr/bin/ssh") ? "/usr/bin/ssh" : "ssh";
    const sshG = spawnSync(sshBin, ["-G", ...devArgs, "--", "prisoner@192.0.2.10"], {
      encoding: "utf8",
    });
    assert.equal(sshG.status, 0, `/usr/bin/ssh -G failed: ${sshG.stderr}`);
    assert.match(sshG.stdout, /^port 9922$/m);
    assert.match(sshG.stdout, /^batchmode yes$/m);
    assert.match(sshG.stdout, /^identitiesonly yes$/m);
    assert.match(sshG.stdout, /^stricthostkeychecking accept-new$/m);
    assert.match(sshG.stdout, /^globalknownhostsfile \/dev\/null$/m);
    assert.match(sshG.stdout, /^hostkeyalgorithms .*ssh-rsa/m);
    assert.match(sshG.stdout, /^pubkeyacceptedalgorithms .*ssh-rsa/m);

    // Populating known_hosts switches TOFU accept-new -> yes
    fs.writeFileSync(kh, "[192.0.2.10]:9922 ssh-rsa AAAAB3NzaC1yc2EAAAADAQABAAABAQTest\n", {
      mode: 0o600,
    });
    const pinnedArgs = buildSshBaseArgs({
      port: 9922,
      keyPath,
      knownHostsPath: kh,
      authMode: "key",
    });
    assert.ok(pinnedArgs.includes("StrictHostKeyChecking=yes"));
    const sshGPinned = spawnSync(sshBin, ["-G", ...pinnedArgs, "--", "prisoner@192.0.2.10"], {
      encoding: "utf8",
    });
    assert.equal(sshGPinned.status, 0, `/usr/bin/ssh -G (pinned) failed: ${sshGPinned.stderr}`);
    assert.match(sshGPinned.stdout, /^stricthostkeychecking (yes|true)$/m);

    // root_none mode also passes real ssh -G
    const rootArgs = buildSshBaseArgs({
      port: 22,
      knownHostsPath: kh,
      authMode: "root_none",
    });
    const sshGRoot = spawnSync(sshBin, ["-G", ...rootArgs, "--", "root@192.0.2.10"], {
      encoding: "utf8",
    });
    assert.equal(sshGRoot.status, 0, `/usr/bin/ssh -G (root_none) failed: ${sshGRoot.stderr}`);
    assert.match(sshGRoot.stdout, /^preferredauthentications none,publickey$/m);

    // sftp uses -P instead of -p
    const sftpArgs = buildSshBaseArgs({
      port: 9922,
      keyPath,
      knownHostsPath: kh,
      authMode: "key",
      forSftp: true,
    });
    assert.equal(sftpArgs[0], "-P");
    assert.equal(sftpArgs[1], "9922");

    // 0644 private key rejected
    const badPermKey = path.join(tmpDir, "bad_perm.key");
    fs.writeFileSync(badPermKey, "DUMMY\n", { mode: 0o644 });
    fs.chmodSync(badPermKey, 0o644);
    assert.throws(
      () => buildSshBaseArgs({ port: 9922, keyPath: badPermKey, knownHostsPath: kh }),
      { code: SSH_ERROR_CODES.INVALID_ARGUMENT },
    );

    // Symlink private key rejected
    const symlinkKey = path.join(tmpDir, "symlink.key");
    fs.symlinkSync(keyPath, symlinkKey);
    assert.throws(
      () => buildSshBaseArgs({ port: 9922, keyPath: symlinkKey, knownHostsPath: kh }),
      { code: SSH_ERROR_CODES.INVALID_ARGUMENT },
    );

    // Symlink known_hosts rejected
    const symlinkKh = path.join(tmpDir, "symlink_kh");
    fs.symlinkSync(kh, symlinkKh);
    assert.throws(
      () => buildSshBaseArgs({ port: 9922, keyPath, knownHostsPath: symlinkKh }),
      { code: SSH_ERROR_CODES.INVALID_ARGUMENT },
    );

    // Host argument injection rejected
    assert.throws(
      () =>
        new WebosSshTransport({
          mode: "devmode",
          host: "-oProxyCommand=id",
          port: 9922,
          user: "prisoner",
          keyPath,
          knownHostsPath: kh,
        }),
      { code: SSH_ERROR_CODES.INVALID_ARGUMENT },
    );
  });

  test("Luna status numbers are operation-specific and errors take precedence", () => {
    for (const event of [{ errorCode: 401 }, { details: { errorCode: 403 } }]) {
      assert.equal(classifyLunaInstallOutput([{ statusValue: 30, ...event }]).ok, false);
    }
    assert.equal(classifyLunaInstallOutput([{ details: { reason: "FAILED_IPKG_INSTALL", errorCode: -5 } }]).code,
      SSH_ERROR_CODES.INSUFFICIENT_STORAGE);
    for (const statusValue of [22, 23, 24]) assert.equal(classifyLunaInstallOutput([{ statusValue }]).ok, false);
    assert.equal(classifyLunaRemoveOutput([{ statusValue: 31 }]).ok, true);
    assert.equal(classifyLunaRemoveOutput([{ statusValue: 31, returnValue: false }]).ok, false);
    assert.equal(classifyLunaRemoveOutput([{ statusValue: 25, details: { state: "removed" } }]).ok, false);
    assert.equal(classifyLunaRemoveOutput([{ statusValue: 30 }]).terminal, false);
    assert.equal(classifyLunaInstallOutput([{ statusValue: 31 }]).terminal, false);
    assert.equal(classifyLunaRemoveOutput([{ details: { state: "removed" } }]).ok, true);
  });

  test("executes DevMode SFTP upload, streaming dev/install early termination, finally cleanup, TOFU, remove, launch, listApps fallback, token read, and ROOT_REQUIRED guard", async () => {
    const harnessDir = fs.mkdtempSync(path.join(tmpDir, "devmode-harness-"));
    const harness = createMockSshHarness(harnessDir);
    const tvKnownHosts = path.join(harnessDir, "known_hosts");

    const ipkBuf = buildSyntheticIpkBuffer({ profile: "overlay" });
    const ipkSha = crypto.createHash("sha256").update(ipkBuf).digest("hex");
    const localIpk = path.join(harnessDir, "co.tbrkr.herald_0.1.0_all.ipk");
    fs.writeFileSync(localIpk, ipkBuf);

    const transport = new WebosSshTransport({
      mode: "devmode",
      host: "192.0.2.10",
      port: 9922,
      user: "prisoner",
      keyPath,
      knownHostsPath: tvKnownHosts,
      sshBin: harness.mockSshPath,
      sftpBin: harness.mockSftpPath,
    });

    // 1. First install: TOFU accept-new -> populates known_hosts, byte-identical SFTP upload,
    // streaming progress + early SIGTERM termination, and finally remote temp cleanup.
    const progressEvents = [];
    const startedMs = Date.now();
    const installRes = await transport.installIpk(localIpk, HERALD_APP_ID, {
      onProgress: (ev) => progressEvents.push(ev),
    });
    const elapsedMs = Date.now() - startedMs;

    assert.equal(installRes.ok, true);
    assert.equal(installRes.state, "installed");
    assert.ok(installRes.remotePath.startsWith("/media/developer/temp/herald-"));
    assert.ok(elapsedMs < 5000, `Expected early SIGTERM termination, took ${elapsedMs} ms`);
    assert.equal(progressEvents.length, 3);
    assert.equal(progressEvents[2].statusValue, 30);

    // Byte-identical SFTP upload verified before cleanup deleted the staged file.
    const stateAfterInstall = harness.readState();
    assert.equal(stateAfterInstall.uploadedSnapshots[installRes.remotePath].sha256, ipkSha);
    assert.equal(stateAfterInstall.uploadedSnapshots[installRes.remotePath].sizeBytes, ipkBuf.length);

    // Remote temp file MUST be deleted by finally cleanup.
    const stagedOnRemote = path.join(harness.remoteRoot, installRes.remotePath.replace(/^\//, ""));
    assert.equal(fs.existsSync(stagedOnRemote), false, "Remote temp .ipk must be cleaned up");

    // Audit check: first ssh used accept-new + "--" before target; subsequent cleanup ssh used yes!
    const sshAudits = harness.readAudit().filter((e) => e.bin === "ssh");
    assert.ok(sshAudits.length >= 2);
    assert.equal(sshAudits[0].strictCheck, "accept-new");
    assert.equal(sshAudits[0].target, "prisoner@192.0.2.10");
    assert.ok(sshAudits[0].dashDashIdx > 0);
    assert.equal(sshAudits[1].strictCheck, "yes");

    // 2. Failed install still deletes remote temp file in finally.
    harness.updateState({ installBehavior: "ipkg_fail" });
    await assert.rejects(
      () => transport.installIpk(localIpk, HERALD_APP_ID),
      { code: SSH_ERROR_CODES.IPKG_INSTALL_FAILED },
    );
    const remainingDevTemp = fs.readdirSync(path.join(harness.remoteRoot, "media/developer/temp"));
    assert.deepEqual(remainingDevTemp, [], "Failed install must still clean up remote temp .ipk");

    // 3. luna-send-pub exit 127 falls back to luna-send cleanly.
    harness.updateState({ installBehavior: "fallback_127" });
    const fallbackRes = await transport.installIpk(localIpk, HERALD_APP_ID);
    assert.equal(fallbackRes.ok, true);

    // 4. Incomplete stream (no terminal installed message) fails closed.
    harness.updateState({ installBehavior: "incomplete" });
    await assert.rejects(
      () => transport.installIpk(localIpk, HERALD_APP_ID),
      { code: SSH_ERROR_CODES.INSTALL_FAILED },
    );
    harness.updateState({ installBehavior: "success" });

    // 5. launchApp succeeds on returnValue: true and fails closed on returnValue: false.
    const launchOk = await transport.launchApp(HERALD_APP_ID);
    assert.equal(launchOk.ok, true);
    harness.updateState({ launchBehavior: "fail" });
    await assert.rejects(() => transport.launchApp(HERALD_APP_ID), {
      code: SSH_ERROR_CODES.LAUNCH_FAILED,
    });
    harness.updateState({ launchBehavior: "success" });

    // Launch parameters reach Luna unchanged, survive shell quoting and stay small.
    assert.equal((await transport.launchApp(HERALD_APP_ID, { params: { wake: true } })).ok, true);
    const lunaRequests = [];
    const runLuna = transport._runLunaSingleShot;
    transport._runLunaSingleShot = async (uri, payload) => {
      lunaRequests.push([uri, payload]);
      return { events: [{ returnValue: true }], stdout: "", stderr: "", exitCode: 0 };
    };
    await transport.launchApp(HERALD_APP_ID, { params: { wake: true } });
    await transport.launchApp(HERALD_APP_ID);
    assert.deepEqual(lunaRequests, [
      ["luna://com.webos.applicationManager/launch", { id: HERALD_APP_ID, params: { wake: true } }],
      ["luna://com.webos.applicationManager/launch", { id: HERALD_APP_ID }],
    ]);
    for (const params of [null, [], "wake", { pad: "x".repeat(1024) }]) {
      await assert.rejects(() => transport.launchApp(HERALD_APP_ID, { params }), TypeError);
    }
    assert.equal(lunaRequests.length, 2);
    transport._runLunaSingleShot = runLuna;

    // 6. listApps works via dev/listApps and falls back to listLaunchPoints.
    const list1 = await transport.listApps();
    assert.equal(list1.source, "luna://com.webos.applicationManager/dev/listApps");
    assert.equal(list1.apps[0].id, HERALD_APP_ID);

    harness.updateState({ listAppsMode: "launchPoints_fallback" });
    const list2 = await transport.listApps();
    assert.equal(list2.source, "luna://com.webos.applicationManager/listLaunchPoints");
    assert.equal(list2.apps[0].id, HERALD_APP_ID);

    // 7. uninstallApp terminates early on removed.
    const rmStart = Date.now();
    const removeRes = await transport.uninstallApp(HERALD_APP_ID);
    assert.equal(removeRes.ok, true);
    assert.equal(removeRes.state, "removed");
    assert.ok(Date.now() - rmStart < 5000);

    // 8. readDevModeSessionToken returns valid token and redacts invalid token.
    const token = await transport.readDevModeSessionToken();
    assert.equal(token, "MockDevModeToken_AbCdEf0123456789");

    harness.updateState({ devmodeToken: "INVALID TOKEN DO_NOT_LEAK_ME" });
    await assert.rejects(
      () => transport.readDevModeSessionToken(),
      (err) => {
        assert.equal(err.code, SSH_ERROR_CODES.INVALID_ARGUMENT);
        assert.ok(!err.message.includes("DO_NOT_LEAK_ME"), "Error message must never leak token");
        return true;
      },
    );

    // 9. ROOT_REQUIRED fails closed in devmode before spawning any ssh/sftp.
    const auditCountBeforeRootChecks = harness.readAudit().length;
    await assert.rejects(() => transport.elevateHeraldService(), {
      code: SSH_ERROR_CODES.ROOT_REQUIRED,
    });
    await assert.rejects(() => transport.installBootInitScript(), {
      code: SSH_ERROR_CODES.ROOT_REQUIRED,
    });
    assert.equal(harness.readAudit().length, auditCountBeforeRootChecks);

    // 10. HOST_KEY_MISMATCH detected cleanly.
    harness.updateState({ hostKeyMismatch: true });
    await assert.rejects(() => transport.launchApp(HERALD_APP_ID), {
      code: SSH_ERROR_CODES.HOST_KEY_MISMATCH,
    });
  });

  test("validates runtime, operator-owned hooks and version-bearing root listings", async () => {
    const transport = new WebosSshTransport({
      host: "192.0.2.50", mode: "homebrew_root", user: "root", authMode: "root_none",
      knownHostsPath: path.join(tmpDir, "field-hooks"),
    });
    let output = "v8.12.0";
    transport._runSsh = async () => ({ exitCode: 0, stdout: output, stderr: "" });
    await assert.rejects(transport.checkReceiverRuntime(), { code: "UNSUPPORTED_RUNTIME" });
    output = "legacy-storage";
    await assert.rejects(transport.checkReceiverRuntime(), { code: "UPDATE_BLOCKED" });
    await assert.rejects(transport.checkReceiverRuntime({ requireNode: false }), { code: "UPDATE_BLOCKED" });
    output = "storage-ok";
    assert.equal(await transport.checkReceiverRuntime({ requireNode: false }), null);
    output = "v12.21.0";
    assert.equal(await transport.checkReceiverRuntime(), output);
    output = "TV shell notice\nv16.20.2-webos";
    assert.equal(await transport.checkReceiverRuntime(), "v16.20.2-webos");
    output = "v12.21.0+lg1";
    assert.equal(await transport.checkReceiverRuntime(), output);
    output = "v12.20.0-webos";
    await assert.rejects(transport.checkReceiverRuntime(), { code: "UNSUPPORTED_RUNTIME" });
    for (const warning of ["missing", "failsafe"]) {
      output = "absent\n" + warning + "\nelevated";
      assert.match((await transport.inspectRootedSetup()).bootWarning, /Homebrew/);
    }
    output = "custom\nstandard";
    await assert.rejects(transport.installBootInitScript(), /left untouched/);
    await assert.rejects(transport.removeBootInitScript("custom"), /unverified/);
    await assert.rejects(transport.elevateHeraldService(), /without configuring/);
    const digest = crypto.createHash("sha256").update(INITD_HERALD_RECEIVER_SCRIPT).digest("hex");
    output = digest + "\nelevated";
    assert.deepEqual(await transport.inspectRootedSetup(), { hook: digest, elevated: true });
    await assert.rejects(transport.installBootInitScript({ expectedHook: null }), /left untouched/);
    let removed = false;
    transport._runSsh = async cmd => {
      assert.ok(cmd.includes(digest) && cmd.includes('"$hook" stop') && cmd.includes('rm -f -- "$hook"'));
      removed = true;
      return { exitCode: 0, stdout: "", stderr: "" };
    };
    await transport.removeBootInitScript(digest);
    assert.equal(removed, true);

    transport._runLunaSingleShot = async uri => {
      const app = { id: HERALD_APP_ID };
      if (uri.endsWith("applicationManager/listApps")) app.version = "0.1.3";
      return { events: [{ returnValue: true, apps: [app] }], stderr: "" };
    };
    const listing = await transport.listApps();
    transport._runSsh = async (cmd, options) => {
      if (cmd.includes("elevate-service")) {
        assert.equal(options.timeoutMs, 90000);
        assert.match(cmd, /cryptofs/);
        throw Object.assign(new Error("simulated timeout"), { code: "CONNECTION_TIMEOUT" });
      }
      return { exitCode: 0, stdout: "absent\nready\nelevated", stderr: "" };
    };
    assert.equal((await transport.elevateHeraldService()).verifiedAfterTimeout, true);
    assert.equal(listing.apps[0].version, "0.1.3");
    assert.equal(listing.source, "luna://com.webos.applicationManager/listApps");
  });

  test("executes Rooted Homebrew Channel install, elevateHeraldService, and installBootInitScript", async () => {
    const harnessDir = fs.mkdtempSync(path.join(tmpDir, "homebrew-harness-"));
    const harness = createMockSshHarness(harnessDir);
    const rootKnownHosts = path.join(harnessDir, "known_hosts");

    const ipkBuf = buildSyntheticIpkBuffer({ profile: "overlay" });
    const localIpk = path.join(harnessDir, "co.tbrkr.herald_0.1.0_all.ipk");
    fs.writeFileSync(localIpk, ipkBuf);

    const transport = new WebosSshTransport({
      mode: "homebrew_root",
      host: "192.0.2.20",
      port: 22,
      user: "root",
      authMode: "root_none",
      knownHostsPath: rootKnownHosts,
      sshBin: harness.mockSshPath,
      sftpBin: harness.mockSftpPath,
    });

    // Both modes use the LG package staging directory and clean up
    const installRes = await transport.installIpk(localIpk, HERALD_APP_ID);
    assert.equal(installRes.ok, true);
    assert.ok(installRes.remotePath.startsWith("/media/developer/temp/herald-"));
    assert.deepEqual(fs.readdirSync(path.join(harness.remoteRoot, "media/developer/temp")), []);

    // Elevate bundled JS service
    const elevRes = await transport.elevateHeraldService();
    assert.equal(elevRes.ok, true);
    assert.equal(elevRes.serviceId, HERALD_SERVICE_ID);

    // Install init.d boot script (byte-identical upload, chmod 0755, restart, status running)
    const initdRes = await transport.installBootInitScript();
    assert.equal(initdRes.ok, true);
    assert.equal(initdRes.remotePath, WEBOSBREW_INITD_PATH);
    assert.match(initdRes.statusOutput, /running/i);

    const uploadedInitd = path.join(
      harness.remoteRoot,
      WEBOSBREW_INITD_PATH.replace(/^\//, ""),
    );
    assert.equal(fs.readFileSync(uploadedInitd, "utf8"), INITD_HERALD_RECEIVER_SCRIPT);
    assert.equal(fs.statSync(uploadedInitd).mode & 0o777, 0o755);

    harness.updateState({ lunaManaged: true });
    assert.equal((await transport.installBootInitScript()).statusOutput, "herald-receiver: running (Luna)");
    // Fails closed if init.d status reports stopped
    harness.updateState({ initdStatusRunning: false });
    await assert.rejects(() => transport.installBootInitScript(), {
      code: SSH_ERROR_CODES.INSTALL_FAILED,
    });
  });

  test("recognizes the 0.11.0 hook and stages an atomic, consent-checked upgrade without restart", async () => {
    const transport = new WebosSshTransport({
      host: "192.0.2.50", mode: "homebrew_root", user: "root", authMode: "root_none",
      knownHostsPath: path.join(tmpDir, "boot-refresh"),
    });
    const previous = "a3aab4513cae34b11a9757e6f2cfb2f9ab06f5afc904ddc028e4858a7a227943";
    const digest = crypto.createHash("sha256").update(INITD_HERALD_RECEIVER_SCRIPT).digest("hex");
    let installed = previous;
    let failure = "";
    const calls = [];
    transport._runSsh = async command => {
      if (command.includes("echo standard")) return { exitCode: 0, stdout: installed + "\nelevated\n", stderr: "" };
      assert.ok(command.includes("mv -f") && command.includes(previous) && command.includes(digest));
      assert.doesNotMatch(command, / restart| stop| start/);
      calls.push("commit");
      if (failure) return { exitCode: 255, stdout: "", stderr: failure };
      return { exitCode: installed === previous ? 0 : 1, stdout: "", stderr: "" };
    };
    transport.uploadFile = async (file, dir, name) => {
      assert.match(name, /^[.]herald-receiver[.]tmp-[a-f0-9]+$/);
      assert.equal(fs.readFileSync(file, "utf8"), INITD_HERALD_RECEIVER_SCRIPT);
      calls.push("upload");
    };
    transport._cleanupRemoteFile = async () => calls.push("cleanup");
    const opts = { stageOnly: true, expectedHook: previous, beforeReplace: async () => calls.push("consent") };
    assert.equal((await transport.installBootInitScript(opts)).staged, true);
    assert.deepEqual(calls.splice(0), ["upload", "consent", "commit", "cleanup"]);
    for (const [stderr, code] of [["Host key verification failed", "HOST_KEY_MISMATCH"], ["Permission denied", "AUTH_FAILED"]]) {
      failure = stderr;
      await assert.rejects(transport.installBootInitScript(opts), { code });
      assert.deepEqual(calls.splice(0), ["upload", "consent", "commit", "cleanup"]);
    }
    failure = "";
    await assert.rejects(transport.installBootInitScript({ ...opts, beforeReplace: async () => { throw new Error("opted out"); } }), /opted out/);
    assert.deepEqual(calls.splice(0), ["upload", "cleanup"]);
    await assert.rejects(transport.installBootInitScript({ ...opts, beforeReplace: async () => { installed = "custom"; } }), /verify boot script/);
    assert.deepEqual(calls.splice(0), ["upload", "commit", "cleanup"]);
    await assert.rejects(transport.installBootInitScript(opts), /left untouched/);
    await assert.rejects(transport.installBootInitScript({ ...opts, expectedHook: null }), /previous boot script/);
    assert.deepEqual(calls, []);
  });

  test("review regressions: no-arg init.d boot default, high-bit debian-binary, final odd ar pad, token timeout redaction, throwing onProgress cleanup", async () => {
    // 1. init.d script defaults absent argument to `start` (for webosbrew run-parts)
    assert.match(INITD_HERALD_RECEIVER_SCRIPT, /case "\$\{1:-start\}" in/);
    const bootDir = fs.mkdtempSync(path.join(tmpDir, "initd-boot-"));
    const fakeSvcDir = path.join(bootDir, "svc");
    const fakeRunDir = path.join(bootDir, "run");
    const fakeRunner = path.join(bootDir, "run-js-service");
    const scriptPath = path.join(bootDir, "herald-receiver");
    fs.mkdirSync(fakeSvcDir, { recursive: true });
    fs.writeFileSync(path.join(fakeSvcDir, "service.js"), "// stub\n");
    fs.writeFileSync(fakeRunner, '#!/bin/sh\n[ "$1" = -k ] && [ "$2" = "$PWD" ] || exit 2\nwhile true; do sleep 1; done\n', { mode: 0o755 });
    const patchedInitd = INITD_HERALD_RECEIVER_SCRIPT
      .replace(/^TRUST_ROOT=.*$/m, 'TRUST_ROOT="' + bootDir + '"')
      .replace(/^HBC_RUNNER=.*$/m, 'HBC_RUNNER="' + bootDir + '/missing"')
      .replace('SERVICE_DIR="/media/developer/apps/usr/palm/services/co.tbrkr.herald.service"', `SERVICE_DIR="${fakeSvcDir}"`)
      .replace('RUNNER="/usr/bin/run-js-service"', `RUNNER="${fakeRunner}"`)
      .replace('RUN_DIR="/var/run/herald-receiver"', `RUN_DIR="${fakeRunDir}"`);
    fs.writeFileSync(scriptPath, patchedInitd, { mode: 0o755 });
    try {
      const noArgStart = spawnSync(scriptPath, [], { encoding: "utf8" });
      assert.equal(noArgStart.status, 0, `no-arg boot invocation must succeed: ${noArgStart.stderr}`);
      for (let i = 0; i < 70 && !fs.existsSync(path.join(fakeRunDir, "herald-receiver.pid")); i++) {
        await new Promise(resolve => setTimeout(resolve, 100));
      }
      const statusRes = spawnSync(scriptPath, ["status"], { encoding: "utf8" });
      assert.equal(statusRes.status, 0);
      assert.match(statusRes.stdout, /running/i);
      assert.equal(spawnSync(scriptPath, ["start", "extra"], { encoding: "utf8" }).status, 2);
    } finally {
      spawnSync(scriptPath, ["stop"], { encoding: "utf8" });
    }

    // 2. High-bit corrupted debian-binary (0x32 ^ 0x80) is rejected with IPK_INVALID_DEBIAN_BINARY
    const corruptedDeb = Buffer.from([0x32 ^ 0x80, 0x2e, 0x30, 0x0a]);
    const badDebIpk = buildSyntheticIpkBuffer({ debianBinary: corruptedDeb });
    const badDebPath = path.join(bootDir, "corrupt-deb.ipk");
    fs.writeFileSync(badDebPath, badDebIpk);
    assert.throws(() => inspectIpkFile(badDebPath), { code: "IPK_INVALID_DEBIAN_BINARY" });

    // 3. Odd-length final ar member missing trailing '\n' alignment byte is rejected
    const oddMemberBuf = buildArBuffer([{ name: "odd", data: Buffer.from("abc", "ascii") }]);
    assert.equal(oddMemberBuf.at(-1), 0x0a);
    assert.equal(parseArArchive(oddMemberBuf)[0].size, 3);
    assert.throws(() => parseArArchive(oddMemberBuf.subarray(0, -1)), { code: "IPK_AR_INVALID" });

    // 4. Token-read timeout strips captured stdout from error properties & message
    const leakDir = fs.mkdtempSync(path.join(tmpDir, "leak-"));
    const marker = "SensitiveTokenMarker999";
    const dummyKey = path.join(leakDir, "id_rsa");
    fs.writeFileSync(dummyKey, "dummy", { mode: 0o600 });
    const leakMock = path.join(leakDir, "mock-ssh.mjs");
    fs.writeFileSync(
      leakMock,
      `#!/usr/bin/env node
const cmd = process.argv[process.argv.length - 1] || "";
if (cmd.includes("devmode_enabled")) {
  process.stdout.write(${JSON.stringify(marker + "\n")});
  setTimeout(() => {}, 10000);
} else if (cmd.includes("rm -f --")) {
  const fs = await import("node:fs");
  fs.writeFileSync(${JSON.stringify(path.join(leakDir, "cleaned"))}, "yes");
  process.exit(0);
} else if (cmd.includes("luna-send")) {
  process.stdout.write(JSON.stringify({ statusValue: 1, details: { state: "installing" } }) + "\\n");
  setTimeout(() => {}, 10000);
} else {
  process.exit(0);
}
`,
      { mode: 0o755 },
    );
    const transport = new WebosSshTransport({
      host: "192.0.2.99",
      keyPath: dummyKey,
      knownHostsPath: path.join(leakDir, "known_hosts"),
      sshBin: leakMock,
      sftpBin: leakMock,
    });
    let timeoutErr = null;
    try {
      await transport.readDevModeSessionToken({ timeoutMs: 150 });
    } catch (err) {
      timeoutErr = err;
    }
    assert.ok(timeoutErr, "timeout error must be thrown");
    assert.equal(timeoutErr.code, SSH_ERROR_CODES.CONNECTION_TIMEOUT);
    assert.equal(timeoutErr.message.includes(marker), false);
    for (const k of Object.keys(timeoutErr)) {
      assert.equal(String(timeoutErr[k]).includes(marker), false, `error.${k} leaked token`);
    }

    // 5. Synchronous throw inside onProgress rejects cleanly and still runs finally cleanup
    const fakeIpkPath = path.join(leakDir, "pkg.ipk");
    fs.writeFileSync(fakeIpkPath, buildSyntheticIpkBuffer({ profile: "overlay" }));
    await assert.rejects(
      () =>
        transport.installIpk(fakeIpkPath, HERALD_APP_ID, {
          timeoutMs: 1500,
          onProgress() {
            throw new Error("progress sink closed");
          },
        }),
      /progress sink closed/,
    );
    assert.equal(fs.existsSync(path.join(leakDir, "cleaned")), true, "finally cleanup must run after onProgress throw");

    // 6. Throwing non-Error falsy values including `null` and `undefined` in onProgress still rejects with original value and cleans up
    for (const thrownVal of [null, undefined, false, ""]) {
      fs.rmSync(path.join(leakDir, "cleaned"), { force: true });
      let cbCalls = 0;
      let caughtSentinel = Symbol("not-caught");
      try {
        await transport.installIpk(fakeIpkPath, HERALD_APP_ID, {
          timeoutMs: 1500,
          onProgress() {
            cbCalls += 1;
            throw thrownVal;
          },
        });
      } catch (err) {
        caughtSentinel = err;
      }
      assert.strictEqual(caughtSentinel, thrownVal, `must reject with exact thrown value (${String(thrownVal)})`);
      assert.equal(cbCalls, 1, "subsequent onProgress callbacks must be suppressed after throw");
      assert.equal(fs.existsSync(path.join(leakDir, "cleaned")), true, "cleanup must run after falsy throw");
    }
  });

  test("issue #15 regressions: luna-send stdin EOF handling, OpenSSH PQ warning filtering, SUCCESS state, and SFTP stream fallback", async () => {
    const pqWarning = [
      "** WARNING: connection is not using a post-quantum key exchange algorithm.",
      '** This session may be vulnerable to "store now, decrypt later" attacks.',
      "** The server may need to be upgraded. See https://openssh.com/pq.html",
    ].join("\n");
    const tofuWarning = "Warning: Permanently added '[192.0.2.10]:9922' (RSA) to the list of known hosts.";

    // 1. stripBenignSshWarnings drops PQ + TOFU advisories while keeping real stderr errors
    assert.equal(stripBenignSshWarnings(`${pqWarning}\n${tofuWarning}\n`), "");
    assert.equal(
      stripBenignSshWarnings(`${pqWarning}\n${tofuWarning}\nsh: luna-send-pub: not found\n`),
      "sh: luna-send-pub: not found",
    );

    // 2. Incomplete dev/install with only benign OpenSSH warnings never surfaces PQ warning as the error
    const maskedRes = classifyLunaInstallOutput([], `${pqWarning}\n${tofuWarning}\n`, 0);
    assert.equal(maskedRes.ok, false);
    assert.equal(maskedRes.code, SSH_ERROR_CODES.INSTALL_FAILED);
    assert.match(maskedRes.message, /ended without a terminal installed event \(exit code 0\)/);
    assert.equal(maskedRes.message.includes("post-quantum"), false);
    assert.equal(maskedRes.message.includes("Permanently added"), false);

    // Real stderr details are appended after the incomplete summary, with benign warnings stripped
    const realDiagRes = classifyLunaInstallOutput([], `${pqWarning}\nluna bus disconnected unexpectedly\n`, 1);
    assert.match(realDiagRes.message, /ended without a terminal installed event \(exit code 1\): luna bus disconnected unexpectedly/);
    assert.equal(realDiagRes.message.includes("post-quantum"), false);

    // 3. SUCCESS state matches upstream ares-cli / dev-manager / ares-cli-rs behavior
    const successStateRes = classifyLunaInstallOutput(
      [{ details: { state: "SUCCESS" } }],
      "",
      0,
    );
    assert.equal(successStateRes.ok, true);
    assert.equal(successStateRes.terminal, true);

    // 4. Faithful luna-send.cpp stdin-EOF mock:
    //    - Interactive `-i` quits 0 with empty stdout if stdin closes before reply; exits 0 cleanly on EOF after terminal event.
    //    - Single-shot `-n 1` requires `</dev/null` so SSH pipe EOF does not trigger immediate G_IO_HUP exit.
    //    - SFTP returns subsystem failure so uploadFile falls back to `ssh` `mkdir -p && cat >` stream upload.
    const simDir = fs.mkdtempSync(path.join(tmpDir, "issue15-sim-"));
    const remoteRoot = path.join(simDir, "remote");
    const eventsLog = path.join(simDir, "events.jsonl");
    const simKey = path.join(simDir, "webos_rsa.key");
    const simKh = path.join(simDir, "known_hosts");
    const simIpk = path.join(simDir, "herald.ipk");
    const ipkBuf = buildSyntheticIpkBuffer({ profile: "overlay", version: "0.1.1" });
    const expectedSha = crypto.createHash("sha256").update(ipkBuf).digest("hex");
    fs.mkdirSync(remoteRoot, { recursive: true });
    fs.writeFileSync(simKey, "DUMMY-KEY\n", { mode: 0o600 });
    fs.writeFileSync(simIpk, ipkBuf);

    const simSftp = path.join(simDir, "sim-sftp");
    const simSsh = path.join(simDir, "sim-ssh");
    fs.writeFileSync(
      simSftp,
      `#!/usr/bin/env node
process.stderr.write(${JSON.stringify(pqWarning + "\nsubsystem request failed on channel 0\nConnection closed\n")});
process.exit(255);
`,
      { mode: 0o755 },
    );
    fs.writeFileSync(
      simSsh,
      `#!/usr/bin/env node
import crypto from "node:crypto";
import fs from "node:fs";
import path from "node:path";

const REMOTE_ROOT = ${JSON.stringify(remoteRoot)};
const EVENTS_LOG = ${JSON.stringify(eventsLog)};
const argv = process.argv.slice(2);
const idx = argv.indexOf("--");
const cmd = idx >= 0 ? argv.slice(idx + 2).join(" ") : "";

function record(obj) {
  fs.appendFileSync(EVENTS_LOG, JSON.stringify(obj) + "\\n");
}

if (cmd.includes("chmod 1777") || cmd.includes("chmod 0644")) { process.exit(0); }
// Handle stream upload fallback: mkdir -p -- '<dir>' && cat > '<path>'
const streamMatch = /^mkdir -p -- '([^']+)' && cat > '([^']+)'$/.exec(cmd);
if (streamMatch) {
  const chunks = [];
  process.stdin.on("data", (c) => chunks.push(c));
  process.stdin.on("end", () => {
    const data = Buffer.concat(chunks);
    const dst = path.join(REMOTE_ROOT, streamMatch[2].replace(/^\\//, ""));
    fs.mkdirSync(path.dirname(dst), { recursive: true });
    fs.writeFileSync(dst, data);
    record({
      op: "stream_put",
      remotePath: streamMatch[2],
      sha256: crypto.createHash("sha256").update(data).digest("hex"),
      size: data.length,
    });
    process.exit(0);
  });
  process.stdin.resume();
} else if (/^rm -f -- '([^']+)'$/.test(cmd)) {
  const rmPath = /^rm -f -- '([^']+)'$/.exec(cmd)[1];
  try { fs.unlinkSync(path.join(REMOTE_ROOT, rmPath.replace(/^\\//, ""))); } catch {}
  record({ op: "rm", remotePath: rmPath });
  process.exit(0);
} else if (cmd.includes("luna-send-pub") && cmd.includes("dev/install")) {
  // Real luna-send -i quits immediately on stdin EOF before receiving Luna replies!
  let emittedTerminal = false;
  process.stdin.resume();
  process.stdin.on("end", () => {
    record({ op: "install_stdin_eof", afterTerminal: emittedTerminal });
    process.exit(0);
  });
  process.on("SIGTERM", () => {
    record({ op: "install_sigterm" });
    process.exit(0);
  });
  setTimeout(() => {
    process.stdout.write(JSON.stringify({ returnValue: true, subscribed: true }) + "\\n");
    setTimeout(() => {
      emittedTerminal = true;
      process.stdout.write(JSON.stringify({
        id: "co.tbrkr.herald",
        details: { state: "installed", packageId: "co.tbrkr.herald" },
        statusValue: 30,
      }) + "\\n");
    }, 30);
  }, 30);
} else if (cmd.includes("luna-send-pub") && cmd.includes("dev/remove")) {
  let emittedTerminal = false;
  process.stdin.resume();
  process.stdin.on("end", () => {
    record({ op: "remove_stdin_eof", afterTerminal: emittedTerminal });
    process.exit(0);
  });
  setTimeout(() => {
    emittedTerminal = true;
    process.stdout.write(JSON.stringify({ id: "co.tbrkr.herald", details: { state: "removed" }, statusValue: 31 }) + "\\n");
  }, 30);
} else if (cmd.includes("luna-send-pub") && (cmd.includes("applicationManager/launch") || cmd.includes("dev/listApps") || cmd.includes("co.tbrkr.herald.service/ping") || cmd.includes("co.tbrkr.denied.service/ping"))) {
  // Real luna-send -n 1 ALSO sets interactive=true and quits with empty stdout if stdin is a closed pipe without </dev/null.
  if (!cmd.includes("</dev/null")) {
    process.stdin.resume();
    process.stdin.on("end", () => process.exit(0));
    setTimeout(() => process.exit(0), 200);
  } else if (cmd.includes("applicationManager/launch")) {
    process.stdout.write(JSON.stringify({ returnValue: true, processId: "2002" }) + "\\n");
    process.exit(0);
  } else if (cmd.includes("co.tbrkr.herald.service/ping")) {
    process.stdout.write(JSON.stringify({ returnValue: true, ok: true, service: "co.tbrkr.herald.service", uptime_s: 1 }) + "\\n");
    process.exit(0);
  } else if (cmd.includes("co.tbrkr.denied.service/ping")) {
    process.stdout.write(JSON.stringify({ returnValue: false, errorCode: -1, errorText: "Denied method call \\"ping\\" for category \\"/\\"" }) + "\\n");
    process.exit(0);
  } else {
    process.stdout.write(JSON.stringify({ returnValue: true, apps: [{ id: "co.tbrkr.herald", version: "0.1.1" }] }) + "\\n");
    process.exit(0);
  }
} else {
  process.stderr.write("Unexpected mock ssh cmd: " + cmd + "\\n");
  process.exit(1);
}
`,
      { mode: 0o755 },
    );

    const transport = new WebosSshTransport({
      mode: "devmode",
      host: "192.0.2.10",
      port: 9922,
      user: "prisoner",
      keyPath: simKey,
      knownHostsPath: simKh,
      sshBin: simSsh,
      sftpBin: simSftp,
    });

    const installRes = await transport.installIpk(simIpk, HERALD_APP_ID);
    assert.equal(installRes.ok, true);
    assert.equal(installRes.state, "installed");

    const launchRes = await transport.launchApp(HERALD_APP_ID);
    assert.equal(launchRes.ok, true);

    const listRes = await transport.listApps();
    assert.equal(listRes.ok, true);
    assert.equal(listRes.apps[0].version, "0.1.1");

    const pingOkRes = await transport.pingService();
    assert.equal(pingOkRes.ok, true);
    assert.equal(pingOkRes.permissionDenied, false);
    assert.equal(pingOkRes.response.service, HERALD_SERVICE_ID);

    const pingDeniedRes = await transport.pingService("co.tbrkr.denied.service");
    assert.equal(pingDeniedRes.ok, false);
    assert.equal(pingDeniedRes.permissionDenied, true);

    const pingFailRes = await transport.pingService("co.tbrkr.other.service");
    assert.equal(pingFailRes.ok, false);
    assert.equal(pingFailRes.permissionDenied, false);
    assert.ok(typeof pingFailRes.error === "string" && pingFailRes.error.length > 0);

    const removeRes = await transport.uninstallApp(HERALD_APP_ID);
    assert.equal(removeRes.ok, true);

    const events = fs
      .readFileSync(eventsLog, "utf8")
      .trim()
      .split("\n")
      .map((line) => JSON.parse(line));
    const putEv = events.find((e) => e.op === "stream_put");
    assert.ok(putEv, "expected SFTP-unavailable fallback to stream upload over SSH");
    assert.equal(putEv.sha256, expectedSha);
    assert.equal(putEv.size, ipkBuf.length);

    const installEof = events.find((e) => e.op === "install_stdin_eof");
    assert.ok(installEof, "streaming dev/install should terminate cleanly via stdin EOF");
    assert.equal(installEof.afterTerminal, true);
    assert.equal(
      events.some((e) => e.op === "install_sigterm"),
      false,
      "when luna-send exits cleanly on stdin EOF, SIGTERM fallback should not fire",
    );

    const removeEof = events.find((e) => e.op === "remove_stdin_eof");
    assert.ok(removeEof && removeEof.afterTerminal === true);

    // 5. SFTP HOST_KEY_MISMATCH fails closed immediately and never attempts stream fallback
    const hkSftp = path.join(simDir, "hk-sftp");
    const failSsh = path.join(simDir, "fail-ssh");
    fs.writeFileSync(
      hkSftp,
      `#!/usr/bin/env node
process.stderr.write("Host key verification failed.\\nsubsystem request failed on channel 0\\n");
process.exit(255);
`,
      { mode: 0o755 },
    );
    fs.writeFileSync(
      failSsh,
      `#!/usr/bin/env node
process.stderr.write("SSH fallback must not be called on HOST_KEY_MISMATCH\\n");
process.exit(99);
`,
      { mode: 0o755 },
    );
    const hkTransport = new WebosSshTransport({
      mode: "devmode",
      host: "192.0.2.10",
      port: 9922,
      user: "prisoner",
      keyPath: simKey,
      knownHostsPath: simKh,
      sshBin: failSsh,
      sftpBin: hkSftp,
    });
    await assert.rejects(
      () => hkTransport.uploadFile(simIpk, "/media/developer/temp", "test.ipk"),
      { code: SSH_ERROR_CODES.HOST_KEY_MISMATCH },
    );

    // 6. Non-subsystem SFTP error strips PQ warning from thrown error message
    const permSftp = path.join(simDir, "perm-sftp");
    fs.writeFileSync(
      permSftp,
      `#!/usr/bin/env node
process.stderr.write(${JSON.stringify(pqWarning + "\nCouldn't open remote file: Failure\n")});
process.exit(1);
`,
      { mode: 0o755 },
    );
    const permTransport = new WebosSshTransport({
      mode: "devmode",
      host: "192.0.2.10",
      port: 9922,
      user: "prisoner",
      keyPath: simKey,
      knownHostsPath: simKh,
      sshBin: failSsh,
      sftpBin: permSftp,
    });
    await assert.rejects(
      () => permTransport.uploadFile(simIpk, "/media/developer/temp", "test.ipk"),
      (err) => {
        assert.equal(err.code, SSH_ERROR_CODES.INSTALL_FAILED);
        assert.match(err.message, /Couldn't open remote file: Failure/);
        assert.equal(err.message.includes("post-quantum"), false);
        return true;
      },
    );
  });
});
