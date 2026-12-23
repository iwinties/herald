#!/usr/bin/env node
/**
 * Offline validation suite for webos/installer/homebrew-repo/:
 * - Validates co.tbrkr.herald.yml schema and public HTTPS URLs
 * - Verifies all required exports of generate_repo.mjs
 * - Tests full keygen (0o600/0o644) -> build -> verify round-trip with --ipk and --pub
 * - Tests negative rejections: tampered .ipk, tampered repo.json, tampered
 *   co.tbrkr.herald.json, invalid Ed25519 signature, missing signature with --pub,
 *   http:// URL, IP-literal URL, reserved non-public TLDs (tv.local, etc.),
 *   invalid package id, malformed/unsafe .ipk archives, and failed-rename atomic
 *   rollback preserving previously published repo.json.
 *
 * Exits 0 on all pass, 1 on any failure. Pure Node.js (>= 20), zero npm deps.
 */

import assert from "node:assert/strict";
import { spawnSync } from "node:child_process";
import crypto from "node:crypto";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { fileURLToPath } from "node:url";
import zlib from "node:zlib";

import * as repoGen from "./generate_repo.mjs";
import {
  RESERVED_NON_PUBLIC_TLDS,
  buildPackageManifest,
  buildRepoIndex,
  generateEd25519Keypair,
  inspectIpkMetadata,
  main as runRepoCli,
  publishRepoFilesAtomically,
  signPayloadEd25519,
  validatePublicHttpsUrl,
  verifyPayloadEd25519,
  verifyRepoDirectory,
} from "./generate_repo.mjs";

const THIS_DIR = path.dirname(fileURLToPath(import.meta.url));
const YAML_PATH = path.join(THIS_DIR, "co.tbrkr.herald.yml");
const GENERATOR_PATH = path.join(THIS_DIR, "generate_repo.mjs");

// ---------------------------------------------------------------------------
// Minimal deterministic USTAR tar.gz + Debian/opkg ar (.ipk) fixture builder
// ---------------------------------------------------------------------------

function createTarHeader(entry) {
  const header = Buffer.alloc(512, 0);
  const nameBytes = Buffer.from(entry.name, "utf8");
  assert.ok(nameBytes.length <= 100, `Fixture tar name too long: ${entry.name}`);
  nameBytes.copy(header, 0);

  const modeStr = `${(entry.mode ?? (entry.typeflag === "5" ? 0o755 : 0o644)).toString(8).padStart(7, "0")}\0`;
  header.write(modeStr, 100, 8, "ascii");
  header.write("0000000\0", 108, 8, "ascii"); // uid
  header.write("0000000\0", 116, 8, "ascii"); // gid

  const size = entry.data ? entry.data.length : 0;
  header.write(`${size.toString(8).padStart(11, "0")}\0`, 124, 12, "ascii");
  header.write("00000000000\0", 136, 12, "ascii"); // deterministic mtime
  header.fill(0x20, 148, 156); // checksum placeholder spaces

  const typeflag = entry.typeflag ?? "0";
  header[156] = typeflag.charCodeAt(0);

  if (entry.linkname) {
    Buffer.from(entry.linkname, "utf8").copy(header, 157, 0, 100);
  }

  header.write("ustar\0", 257, 6, "ascii");
  header.write("00", 263, 2, "ascii");

  let checksum = 0;
  for (let i = 0; i < 512; i += 1) {
    checksum += header[i];
  }
  header.write(`${checksum.toString(8).padStart(6, "0")}\0 `, 148, 8, "ascii");
  return header;
}

function createTarBuffer(entries) {
  const chunks = [];
  for (const entry of entries) {
    const data = entry.data ? (Buffer.isBuffer(entry.data) ? entry.data : Buffer.from(entry.data, "utf8")) : Buffer.alloc(0);
    chunks.push(createTarHeader({ ...entry, data }));
    if (data.length > 0) {
      chunks.push(data);
      const pad = (512 - (data.length % 512)) % 512;
      if (pad > 0) {
        chunks.push(Buffer.alloc(pad, 0));
      }
    }
  }
  chunks.push(Buffer.alloc(1024, 0)); // two 512-byte EOF blocks
  return Buffer.concat(chunks);
}

function createArBuffer(members) {
  const chunks = [Buffer.from("!<arch>\n", "ascii")];
  for (const member of members) {
    const data = Buffer.isBuffer(member.data) ? member.data : Buffer.from(member.data, "utf8");
    const header = Buffer.alloc(60, 0x20);
    Buffer.from(member.name, "ascii").copy(header, 0, 0, 16);
    Buffer.from("0", "ascii").copy(header, 16); // mtime
    Buffer.from("0", "ascii").copy(header, 28); // uid
    Buffer.from("0", "ascii").copy(header, 34); // gid
    Buffer.from("100644", "ascii").copy(header, 40); // mode
    Buffer.from(String(data.length), "ascii").copy(header, 48);
    header[58] = 0x60;
    header[59] = 0x0a;
    chunks.push(header, data);
    if (data.length % 2 === 1) {
      chunks.push(Buffer.from("\n", "ascii"));
    }
  }
  return Buffer.concat(chunks);
}

function buildSyntheticIpk(
  outPath,
  {
    id = "co.tbrkr.herald",
    controlPackage = id,
    version = "0.1.0",
    controlVersion = version,
    title = "Herald",
    type = "web",
    debianBinary = "2.0\n",
    memberOrder = ["debian-binary", "control.tar.gz", "data.tar.gz"],
    extraDataEntries = [],
  } = {},
) {
  const controlText = [
    `Package: ${controlPackage}`,
    `Version: ${controlVersion}`,
    "Section: misc",
    "Priority: optional",
    "Architecture: all",
    "Maintainer: Herald Maintainers",
    "Description: Herald webOS receiver synthetic test package",
    "",
  ].join("\n");

  const appinfo = {
    id,
    version,
    vendor: "Herald",
    type,
    main: "index.html",
    title,
    resolution: "1920x1080",
    defaultWindowType: "overlay",
    transparent: true,
  };

  const controlTarGz = zlib.gzipSync(
    createTarBuffer([
      { name: "./", typeflag: "5" },
      { name: "./control", typeflag: "0", data: controlText },
    ]),
  );

  const dataTarGz = zlib.gzipSync(
    createTarBuffer([
      { name: "./", typeflag: "5" },
      { name: `./usr/palm/applications/${id}/`, typeflag: "5" },
      {
        name: `./usr/palm/applications/${id}/appinfo.json`,
        typeflag: "0",
        data: `${JSON.stringify(appinfo, null, 2)}\n`,
      },
      {
        name: `./usr/palm/applications/${id}/index.html`,
        typeflag: "0",
        data: "<!doctype html><html><body>Herald</body></html>\n",
      },
      ...extraDataEntries,
    ]),
  );

  const memberMap = {
    "debian-binary": Buffer.from(debianBinary, "utf8"),
    "control.tar.gz": controlTarGz,
    "data.tar.gz": dataTarGz,
  };

  const ipkBuf = createArBuffer(memberOrder.map((name) => ({ name, data: memberMap[name] })));
  fs.writeFileSync(outPath, ipkBuf);
  return {
    path: outPath,
    size: ipkBuf.length,
    sha256: crypto.createHash("sha256").update(ipkBuf).digest("hex"),
  };
}

// ---------------------------------------------------------------------------
// Minimal pure-Node YAML parser for webosbrew/apps-repo package descriptors
// ---------------------------------------------------------------------------

function parsePackageYaml(yamlText) {
  const lines = yamlText.split(/\r?\n/);
  const result = Object.create(null);
  let i = 0;

  while (i < lines.length) {
    const line = lines[i];
    if (line.trim() === "" || line.trim().startsWith("#")) {
      i += 1;
      continue;
    }
    const match = /^([A-Za-z][A-Za-z0-9_]*):(.*)$/.exec(line);
    assert.ok(match, `Invalid YAML line ${i + 1}: ${line}`);
    const key = match[1];
    const rest = match[2].trim();

    if (rest === "|" || rest === "|-" || rest === ">") {
      i += 1;
      const blockLines = [];
      let blockIndent = null;
      while (i < lines.length) {
        const nextLine = lines[i];
        if (nextLine.trim() === "") {
          blockLines.push("");
          i += 1;
          continue;
        }
        const indentMatch = /^( +)/.exec(nextLine);
        if (!indentMatch) {
          break;
        }
        if (blockIndent === null) {
          blockIndent = indentMatch[1].length;
        }
        assert.ok(
          indentMatch[1].length >= blockIndent,
          `Inconsistent YAML indentation at line ${i + 1}`,
        );
        blockLines.push(nextLine.slice(blockIndent));
        i += 1;
      }
      result[key] = blockLines.join("\n").trim();
    } else if (rest === "") {
      // Nested mapping or list: keep its lines as written.
      const nested = [];
      i += 1;
      while (i < lines.length && /^ +\S/.test(lines[i])) {
        nested.push(lines[i]);
        i += 1;
      }
      assert.ok(nested.length > 0, `Empty YAML value for ${key}`);
      result[key] = nested;
    } else {
      let val = rest;
      if (
        (val.startsWith('"') && val.endsWith('"')) ||
        (val.startsWith("'") && val.endsWith("'"))
      ) {
        val = val.slice(1, -1);
      }
      result[key] = val;
      i += 1;
    }
  }

  return result;
}

function captureCli(argv) {
  let stdout = "";
  let stderr = "";
  const code = runRepoCli(argv, {
    stdout: (chunk) => {
      stdout += chunk;
    },
    stderr: (chunk) => {
      stderr += chunk;
    },
  });
  return { code, stdout, stderr };
}

function copyDirShallow(srcDir, dstDir) {
  fs.mkdirSync(dstDir, { recursive: true });
  for (const name of fs.readdirSync(srcDir)) {
    const src = path.join(srcDir, name);
    const dst = path.join(dstDir, name);
    if (fs.lstatSync(src).isFile()) {
      fs.copyFileSync(src, dst);
    }
  }
}

// ---------------------------------------------------------------------------
// Test harness
// ---------------------------------------------------------------------------

const tests = [];
function check(name, fn) {
  tests.push({ name, fn });
}

function runAll() {
  const scratchRoot = fs.mkdtempSync(path.join(os.tmpdir(), "herald-homebrew-repo-test-"));
  let passed = 0;
  let failed = 0;

  try {
    // Prepare shared synthetic fixtures inside scratchRoot
    const ipkV010Path = path.join(scratchRoot, "co.tbrkr.herald_0.1.0_all.ipk");
    const ipkV010 = buildSyntheticIpk(ipkV010Path, { id: "co.tbrkr.herald", version: "0.1.0" });

    const ipkV020Path = path.join(scratchRoot, "co.tbrkr.herald_0.2.0_all.ipk");
    const ipkV020 = buildSyntheticIpk(ipkV020Path, { id: "co.tbrkr.herald", version: "0.2.0" });

    const validIpkUrl =
      "https://github.com/iwinties/herald/releases/download/v0.1.0/co.tbrkr.herald_0.1.0_all.ipk";
    const validIconUrl =
      "https://raw.githubusercontent.com/iwinties/herald/main/custom_components/herald/brand/icon.png";
    const validManifestUrl =
      "https://github.com/iwinties/herald/releases/latest/download/co.tbrkr.herald.json";

    const keyDir = path.join(scratchRoot, "keys");
    const privKeyPath = path.join(keyDir, "repo-signing.key.pem");
    const pubKeyPath = path.join(keyDir, "repo.pub.pem");
    const signedOutDir = path.join(scratchRoot, "repo-signed");
    const unsignedOutDir = path.join(scratchRoot, "repo-unsigned");

    // 1. Required exports check
    check("generate_repo.mjs exports all required T04 symbols", () => {
      const requiredSymbols = [
        "validatePublicHttpsUrl",
        "RESERVED_NON_PUBLIC_TLDS",
        "inspectIpkMetadata",
        "buildPackageManifest",
        "buildRepoIndex",
        "generateEd25519Keypair",
        "signPayloadEd25519",
        "verifyPayloadEd25519",
        "publishRepoFilesAtomically",
        "verifyRepoDirectory",
        "main",
      ];
      for (const sym of requiredSymbols) {
        assert.ok(sym in repoGen, `Missing export: ${sym}`);
      }
      assert.deepEqual(
        [...RESERVED_NON_PUBLIC_TLDS],
        ["local", "localhost", "internal", "lan", "home", "arpa", "localdomain", "invalid", "test", "example"],
      );
    });

    // 2. co.tbrkr.herald.yml schema & public HTTPS URL validation
    check("co.tbrkr.herald.yml required fields and public HTTPS URLs", () => {
      const yamlRaw = fs.readFileSync(YAML_PATH, "utf8");
      const doc = parsePackageYaml(yamlRaw);
      assert.equal(doc.title, "Herald");
      assert.equal(
        doc.iconUri,
        "https://raw.githubusercontent.com/iwinties/herald/main/custom_components/herald/brand/icon.png",
      );
      assert.equal(
        doc.manifestUrl,
        "https://github.com/iwinties/herald/releases/latest/download/co.tbrkr.herald.json",
      );
      assert.equal(doc.category, "utility");
      assert.equal(doc.pool, "non-free");
      assert.ok(
        typeof doc.shortDescription === "string" &&
          doc.shortDescription.length >= 10 &&
          doc.shortDescription.length <= 80,
      );
      assert.ok(typeof doc.description === "string" && doc.description.includes("Herald"));
      assert.equal(validatePublicHttpsUrl(doc.iconUri), doc.iconUri);
      assert.equal(validatePublicHttpsUrl(doc.manifestUrl), doc.manifestUrl);
      // Without a range the catalog checks releases older than webOS 7 and refuses the package.
      assert.deepEqual(doc.requirements, ["  webosRelease: '>=7.0'"]);
      // Each screenshot is a commit-pinned URL followed by its caption.
      assert.ok(doc.screenshots.length >= 2 && doc.screenshots.length % 2 === 0);
      for (let n = 0; n < doc.screenshots.length; n += 2) {
        const url = /^  - url: (\S+)$/.exec(doc.screenshots[n])?.[1];
        assert.match(url ?? "", /^https:\/\/raw\.githubusercontent\.com\/iwinties\/[\w-]+\/[0-9a-f]{40}\/\S+\.jpg$/);
        assert.equal(validatePublicHttpsUrl(url), url);
        assert.match(doc.screenshots[n + 1], /^    caption: .{10,}$/);
      }
    });

    // 3. keygen (0o600 private key, 0o644 public key, no-clobber & --force)
    let keygenFingerprint = "";
    check("keygen writes 0o600 Ed25519 private key, 0o644 SPKI pubkey, and enforces --force", () => {
      const res = captureCli(["keygen", "--out-key", privKeyPath, "--out-pub", pubKeyPath]);
      assert.equal(res.code, 0, `keygen failed: ${res.stderr}`);
      keygenFingerprint = res.stdout.trim();
      assert.match(keygenFingerprint, /^[0-9a-f]{64}$/);

      const privStat = fs.lstatSync(privKeyPath);
      const pubStat = fs.lstatSync(pubKeyPath);
      assert.equal(privStat.mode & 0o777, 0o600, "Private key must be mode 0o600");
      assert.equal(pubStat.mode & 0o777, 0o644, "Public key must be mode 0o644");

      const pubDer = crypto.createPublicKey(fs.readFileSync(pubKeyPath)).export({
        type: "spki",
        format: "der",
      });
      const expectedFp = crypto.createHash("sha256").update(pubDer).digest("hex");
      assert.equal(keygenFingerprint, expectedFp);

      // Re-running without --force must fail closed
      const noForce = captureCli(["keygen", "--out-key", privKeyPath, "--out-pub", pubKeyPath]);
      assert.equal(noForce.code, 1, "keygen without --force must refuse overwrite");

      // Re-running with --force into a scratch pair succeeds
      const forceKey = path.join(keyDir, "force.key.pem");
      const forcePub = path.join(keyDir, "force.pub.pem");
      assert.equal(captureCli(["keygen", "--out-key", forceKey, "--out-pub", forcePub]).code, 0);
      assert.equal(
        captureCli(["keygen", "--out-key", forceKey, "--out-pub", forcePub, "--force"]).code,
        0,
      );
      assert.equal(fs.lstatSync(forceKey).mode & 0o777, 0o600);
    });

    // 4. Full build (signed) -> verify round-trip with --ipk and --pub
    check("build (signed) -> verify round-trip with --ipk and --pub", () => {
      const buildRes = captureCli([
        "build",
        "--ipk",
        ipkV010Path,
        "--ipk-url",
        validIpkUrl,
        "--icon-url",
        validIconUrl,
        "--manifest-url",
        validManifestUrl,
        "--out-dir",
        signedOutDir,
        "--root-required",
        "false",
        "--sign-key",
        privKeyPath,
      ]);
      assert.equal(buildRes.code, 0, `build failed: ${buildRes.stderr}`);

      for (const expectedFile of [
        "repo.json",
        "co.tbrkr.herald.json",
        "SHA256SUMS",
        "repo.json.sig",
        "co.tbrkr.herald.json.sig",
        "repo.pub.pem",
      ]) {
        const p = path.join(signedOutDir, expectedFile);
        assert.ok(fs.existsSync(p), `Missing output file: ${expectedFile}`);
        assert.equal(fs.lstatSync(p).mode & 0o777, 0o644, `${expectedFile} should have mode 0o644`);
      }

      const repo = JSON.parse(fs.readFileSync(path.join(signedOutDir, "repo.json"), "utf8"));
      const manifest = JSON.parse(
        fs.readFileSync(path.join(signedOutDir, "co.tbrkr.herald.json"), "utf8"),
      );

      assert.deepEqual(repo.paging, {
        page: 1,
        count: 1,
        maxPage: 1,
        itemsTotal: 1,
        prevUrl: null,
        nextUrl: null,
      });
      assert.equal(repo.packages.length, 1);
      assert.equal(repo.packages[0].id, "co.tbrkr.herald");
      assert.equal(repo.packages[0].pool, "non-free");
      assert.equal(repo.packages[0].category, "utility");
      assert.equal(repo.packages[0].fullDescriptionUrl, new URL("co.tbrkr.herald.html", validManifestUrl).href);
      assert.match(fs.readFileSync(path.join(signedOutDir, "co.tbrkr.herald.html"), "utf8"), /boot persistence/);
      assert.deepEqual(repo.packages[0].manifest, manifest);
      assert.equal(manifest.ipkHash.sha256, ipkV010.sha256);
      assert.equal(manifest.ipkSize, ipkV010.size);
      assert.equal(manifest.rootRequired, false);
      assert.equal(manifest.type, "web");
      assert.equal(manifest.sourceUrl, "https://github.com/iwinties/herald");

      const shaSums = fs.readFileSync(path.join(signedOutDir, "SHA256SUMS"), "utf8");
      assert.ok(shaSums.includes("  repo.json\n"));
      assert.ok(shaSums.includes("  co.tbrkr.herald.json\n"));
      assert.ok(shaSums.includes(`${ipkV010.sha256}  co.tbrkr.herald_0.1.0_all.ipk\n`));

      // Direct Ed25519 sign/verify helper check
      const pubPem = fs.readFileSync(pubKeyPath, "utf8");
      assert.equal(
        verifyPayloadEd25519(
          fs.readFileSync(path.join(signedOutDir, "repo.json")),
          fs.readFileSync(path.join(signedOutDir, "repo.json.sig"), "utf8"),
          pubPem,
        ),
        true,
      );

      const verifyRes = captureCli([
        "verify",
        "--dir",
        signedOutDir,
        "--ipk",
        ipkV010Path,
        "--pub",
        pubKeyPath,
      ]);
      assert.equal(verifyRes.code, 0, `verify failed: ${verifyRes.stderr}`);
      assert.ok(verifyRes.stdout.includes(`fingerprint=${keygenFingerprint}`));

      // Subprocess CLI sanity check
      const subProc = spawnSync(
        process.execPath,
        [
          GENERATOR_PATH,
          "verify",
          "--dir",
          signedOutDir,
          "--ipk",
          ipkV010Path,
          "--pub",
          pubKeyPath,
        ],
        { encoding: "utf8" },
      );
      assert.equal(subProc.status, 0, `subprocess verify failed: ${subProc.stderr}`);
    });

    // 5. Unsigned build -> verify round-trip
    check("unsigned build -> verify succeeds when no pubkey/signatures exist", () => {
      const buildRes = captureCli([
        "build",
        "--ipk",
        ipkV010Path,
        "--ipk-url",
        validIpkUrl,
        "--icon-url",
        validIconUrl,
        "--manifest-url",
        validManifestUrl,
        "--out-dir",
        unsignedOutDir,
      ]);
      assert.equal(buildRes.code, 0, `unsigned build failed: ${buildRes.stderr}`);
      assert.equal(fs.existsSync(path.join(unsignedOutDir, "repo.pub.pem")), false);
      assert.equal(fs.existsSync(path.join(unsignedOutDir, "repo.json.sig")), false);

      const verifyRes = captureCli(["verify", "--dir", unsignedOutDir, "--ipk", ipkV010Path]);
      assert.equal(verifyRes.code, 0, `unsigned verify failed: ${verifyRes.stderr}`);
    });

    // 6. Negative: tampered .ipk byte
    check("negative: tampered .ipk byte is rejected by verify", () => {
      const tamperedIpkPath = path.join(scratchRoot, "co.tbrkr.herald_0.1.0_tampered.ipk");
      const raw = Buffer.from(fs.readFileSync(ipkV010Path));
      raw[raw.length - 1] ^= 0x01;
      fs.writeFileSync(tamperedIpkPath, raw);

      const res = captureCli([
        "verify",
        "--dir",
        signedOutDir,
        "--ipk",
        tamperedIpkPath,
        "--pub",
        pubKeyPath,
      ]);
      assert.equal(res.code, 1, "tampered .ipk must fail verify");
      assert.match(res.stderr, /IPK_SHA256_MISMATCH/);
    });

    // 7. Negative: tampered repo.json
    check("negative: tampered repo.json is rejected by verify", () => {
      const dir = path.join(scratchRoot, "neg-tampered-repo");
      copyDirShallow(signedOutDir, dir);
      const repoPath = path.join(dir, "repo.json");
      const text = fs.readFileSync(repoPath, "utf8");
      fs.writeFileSync(repoPath, text.replace('"utility"', '"multimedia"'));

      const res = captureCli(["verify", "--dir", dir, "--ipk", ipkV010Path, "--pub", pubKeyPath]);
      assert.equal(res.code, 1, "tampered repo.json must fail verify");
    });

    // 8. Negative: tampered co.tbrkr.herald.json (both standalone and coordinated with SHA256SUMS)
    check("negative: tampered co.tbrkr.herald.json is rejected by verify", () => {
      const dir = path.join(scratchRoot, "neg-tampered-manifest");
      copyDirShallow(signedOutDir, dir);
      const manifestPath = path.join(dir, "co.tbrkr.herald.json");
      const manifest = JSON.parse(fs.readFileSync(manifestPath, "utf8"));
      manifest.appDescription = "Tampered description";
      const modifiedBytes = Buffer.from(`${JSON.stringify(manifest, null, 2)}\n`, "utf8");
      fs.writeFileSync(manifestPath, modifiedBytes);

      const res = captureCli(["verify", "--dir", dir, "--ipk", ipkV010Path, "--pub", pubKeyPath]);
      assert.equal(res.code, 1, "tampered co.tbrkr.herald.json must fail verify");
      assert.match(res.stderr, /MANIFEST_MISMATCH/);

      // Even if an attacker edits BOTH repo.json and co.tbrkr.herald.json AND rewrites SHA256SUMS,
      // the detached Ed25519 signature check MUST still reject the tamper!
      const repoPath = path.join(dir, "repo.json");
      const repoObj = JSON.parse(fs.readFileSync(repoPath, "utf8"));
      repoObj.packages[0].manifest.appDescription = "Tampered description";
      const modifiedRepoBytes = Buffer.from(`${JSON.stringify(repoObj, null, 2)}\n`, "utf8");
      fs.writeFileSync(repoPath, modifiedRepoBytes);
      const html = fs.readFileSync(path.join(dir, "co.tbrkr.herald.html"));
      const recomputedSums = [
        crypto.createHash("sha256").update(html).digest("hex") + "  co.tbrkr.herald.html",
        `${crypto.createHash("sha256").update(modifiedRepoBytes).digest("hex")}  repo.json`,
        `${crypto.createHash("sha256").update(modifiedBytes).digest("hex")}  co.tbrkr.herald.json`,
        `${ipkV010.sha256}  co.tbrkr.herald_0.1.0_all.ipk`,
        "",
      ].join("\n");
      fs.writeFileSync(path.join(dir, "SHA256SUMS"), recomputedSums);

      const resCoord = captureCli(["verify", "--dir", dir, "--ipk", ipkV010Path, "--pub", pubKeyPath]);
      assert.equal(resCoord.code, 1, "coordinated manifest+SHA256SUMS tamper must fail Ed25519 verify");
      assert.match(resCoord.stderr, /INVALID_SIGNATURE/);
    });

    // 9. Negative: invalid Ed25519 signature (corrupted sig and wrong-key sig)
    check("negative: invalid Ed25519 signature is rejected by verify", () => {
      // 9a: flipped bit in repo.json.sig
      const dirA = path.join(scratchRoot, "neg-bad-sig-corrupt");
      copyDirShallow(signedOutDir, dirA);
      const sigPath = path.join(dirA, "repo.json.sig");
      const sigBytes = Buffer.from(fs.readFileSync(sigPath, "utf8").trim(), "base64");
      sigBytes[0] ^= 0xff;
      fs.writeFileSync(sigPath, `${sigBytes.toString("base64")}\n`);

      const resA = captureCli(["verify", "--dir", dirA, "--pub", pubKeyPath]);
      assert.equal(resA.code, 1, "corrupted Ed25519 signature must fail verify");
      assert.match(resA.stderr, /INVALID_SIGNATURE/);

      // 9b: signature produced by a different Ed25519 keypair
      const dirB = path.join(scratchRoot, "neg-bad-sig-wrong-key");
      copyDirShallow(signedOutDir, dirB);
      const otherKp = generateEd25519Keypair();
      const rogueSig = signPayloadEd25519(
        fs.readFileSync(path.join(dirB, "co.tbrkr.herald.json")),
        otherKp.privateKeyPem,
      );
      fs.writeFileSync(path.join(dirB, "co.tbrkr.herald.json.sig"), `${rogueSig}\n`);

      const resB = captureCli(["verify", "--dir", dirB, "--pub", pubKeyPath]);
      assert.equal(resB.code, 1, "wrong-key Ed25519 signature must fail verify");
      assert.match(resB.stderr, /INVALID_SIGNATURE/);
    });

    // 10. Negative: missing signature when --pub supplied (and when repo.pub.pem exists)
    check("negative: missing signature when --pub supplied is rejected", () => {
      // Unsigned repo verified with --pub
      const resUnsigned = captureCli(["verify", "--dir", unsignedOutDir, "--pub", pubKeyPath]);
      assert.equal(resUnsigned.code, 1, "unsigned repo verified with --pub must fail");
      assert.match(resUnsigned.stderr, /MISSING_SIGNATURE/);

      // Signed repo with co.tbrkr.herald.json.sig deleted
      const dirMissing = path.join(scratchRoot, "neg-missing-sig");
      copyDirShallow(signedOutDir, dirMissing);
      fs.rmSync(path.join(dirMissing, "co.tbrkr.herald.json.sig"));

      const resMissing = captureCli(["verify", "--dir", dirMissing, "--pub", pubKeyPath]);
      assert.equal(resMissing.code, 1, "deleted .sig must fail verify");
      assert.match(resMissing.stderr, /MISSING_SIGNATURE/);
    });

    // 11. Negative: http:// URL rejection
    check("negative: http:// URL is rejected by validatePublicHttpsUrl and build", () => {
      const httpUrl = "http://github.com/iwinties/herald/releases/download/v0.1.0/co.tbrkr.herald_0.1.0_all.ipk";
      assert.throws(() => validatePublicHttpsUrl(httpUrl), /https:/);

      const res = captureCli([
        "build",
        "--ipk",
        ipkV010Path,
        "--ipk-url",
        httpUrl,
        "--icon-url",
        validIconUrl,
        "--manifest-url",
        validManifestUrl,
        "--out-dir",
        path.join(scratchRoot, "neg-http-out"),
      ]);
      assert.equal(res.code, 1, "http:// URL must be rejected by build");
    });

    // 12. Negative: IP-literal URL rejection (IPv4 & IPv6)
    check("negative: IP-literal https://192.0.2.50/... URL is rejected", () => {
      for (const badUrl of [
        "https://192.0.2.50/co.tbrkr.herald_0.1.0_all.ipk",
        "https://10.0.0.50/co.tbrkr.herald_0.1.0_all.ipk",
        "https://127.0.0.1/co.tbrkr.herald.json",
        "https://127.1/co.tbrkr.herald.json",
        "https://[::1]/co.tbrkr.herald.json",
        "https://[2001:db8::1]/co.tbrkr.herald.json",
      ]) {
        assert.throws(() => validatePublicHttpsUrl(badUrl), /INVALID_URL/, `Expected reject: ${badUrl}`);
      }

      const res = captureCli([
        "build",
        "--ipk",
        ipkV010Path,
        "--ipk-url",
        "https://192.0.2.50/co.tbrkr.herald_0.1.0_all.ipk",
        "--icon-url",
        validIconUrl,
        "--manifest-url",
        validManifestUrl,
        "--out-dir",
        path.join(scratchRoot, "neg-ip-out"),
      ]);
      assert.equal(res.code, 1, "IP-literal URL must be rejected by build");
    });

    // 13. Negative: https://tv.local/... and all reserved non-public TLDs / userinfo / undotted hosts
    check("negative: https://tv.local/... and all reserved non-public TLDs are rejected", () => {
      assert.throws(
        () => validatePublicHttpsUrl("https://tv.local/co.tbrkr.herald_0.1.0_all.ipk"),
        /Reserved non-public TLD/,
      );
      for (const tld of RESERVED_NON_PUBLIC_TLDS) {
        assert.throws(
          () => validatePublicHttpsUrl(`https://herald.${tld}/co.tbrkr.herald.json`),
          /INVALID_URL/,
          `Expected rejection for .${tld}`,
        );
      }
      for (const badUrl of [
        "https://localhost/co.tbrkr.herald.json",
        "https://intranet/co.tbrkr.herald.json",
        "https://tv.local./co.tbrkr.herald.json",
        "https://user:pass@github.com/iwinties/herald/co.tbrkr.herald.json",
        "https://@github.com/iwinties/herald/co.tbrkr.herald.json",
      ]) {
        assert.throws(() => validatePublicHttpsUrl(badUrl), /INVALID_URL/, `Expected reject: ${badUrl}`);
      }

      const res = captureCli([
        "build",
        "--ipk",
        ipkV010Path,
        "--ipk-url",
        validIpkUrl,
        "--icon-url",
        "https://tv.local/icon.png",
        "--manifest-url",
        validManifestUrl,
        "--out-dir",
        path.join(scratchRoot, "neg-local-out"),
      ]);
      assert.equal(res.code, 1, "https://tv.local/... must be rejected by build");
    });

    // 14. Negative: invalid package id
    check("negative: invalid id is rejected by manifest builder, ipk inspector, and verify", () => {
      for (const badId of ["../evil", "CO.TBRKR.HERALD", "-bad.id", "a", "co/tbrkr/herald"]) {
        assert.throws(
          () =>
            buildPackageManifest({
              id: badId,
              title: "Herald",
              version: "0.1.0",
              type: "web",
              iconUri: validIconUrl,
              ipkUrl: validIpkUrl,
              sha256: ipkV010.sha256,
              ipkSize: ipkV010.size,
            }),
          /INVALID_PACKAGE_ID/,
          `Expected invalid id rejection for ${badId}`,
        );
      }

      // Corrupt repo.json packages[0].id to invalid id and verify fails closed
      const dir = path.join(scratchRoot, "neg-bad-id");
      copyDirShallow(unsignedOutDir, dir);
      const repoPath = path.join(dir, "repo.json");
      const repo = JSON.parse(fs.readFileSync(repoPath, "utf8"));
      repo.packages[0].id = "../evil";
      repo.packages[0].manifest.id = "../evil";
      fs.writeFileSync(repoPath, `${JSON.stringify(repo, null, 2)}\n`);
      assert.throws(() => verifyRepoDirectory(dir), /INVALID_PACKAGE_ID/);
    });

    // 15. Negative: .ipk archive safety checks (bad order, symlink, traversal, mismatch)
    check("negative: unsafe or malformed .ipk archives are rejected by inspectIpkMetadata", () => {
      // Bad member order
      const badOrderPath = path.join(scratchRoot, "bad-order.ipk");
      buildSyntheticIpk(badOrderPath, {
        memberOrder: ["debian-binary", "data.tar.gz", "control.tar.gz"],
      });
      assert.throws(() => inspectIpkMetadata(badOrderPath), /IPK_AR_INVALID/);

      // Bad debian-binary
      const badDebPath = path.join(scratchRoot, "bad-deb.ipk");
      buildSyntheticIpk(badDebPath, { debianBinary: "3.0\n" });
      assert.throws(() => inspectIpkMetadata(badDebPath), /IPK_AR_INVALID/);

      // Symlink inside data.tar.gz
      const symlinkIpkPath = path.join(scratchRoot, "symlink.ipk");
      buildSyntheticIpk(symlinkIpkPath, {
        extraDataEntries: [
          {
            name: "./usr/palm/applications/co.tbrkr.herald/escape",
            typeflag: "2",
            linkname: "/etc/passwd",
          },
        ],
      });
      assert.throws(() => inspectIpkMetadata(symlinkIpkPath), /IPK_UNSAFE_ENTRY/);

      // Path traversal inside data.tar.gz
      const traversalIpkPath = path.join(scratchRoot, "traversal.ipk");
      buildSyntheticIpk(traversalIpkPath, {
        extraDataEntries: [
          {
            name: "./usr/palm/applications/../../evil.txt",
            typeflag: "0",
            data: "evil",
          },
        ],
      });
      assert.throws(() => inspectIpkMetadata(traversalIpkPath), /IPK_UNSAFE_ENTRY/);

      // control Package vs appinfo.json id mismatch
      const mismatchIpkPath = path.join(scratchRoot, "mismatch.ipk");
      buildSyntheticIpk(mismatchIpkPath, {
        id: "co.tbrkr.herald",
        controlPackage: "co.tbrkr.other",
      });
      assert.throws(() => inspectIpkMetadata(mismatchIpkPath), /IPK_APPINFO_INVALID/);
    });

    // 16. Negative: failed-rename atomic rollback preserving previously published repo.json
    check("negative: failed-rename atomic rollback preserves previously published repo.json", () => {
      const rollbackDir = path.join(scratchRoot, "atomic-rollback");
      // First publish valid v0.1.0 signed repo
      const initialBuild = captureCli([
        "build",
        "--ipk",
        ipkV010Path,
        "--ipk-url",
        validIpkUrl,
        "--icon-url",
        validIconUrl,
        "--manifest-url",
        validManifestUrl,
        "--out-dir",
        rollbackDir,
        "--sign-key",
        privKeyPath,
      ]);
      assert.equal(initialBuild.code, 0, `initial rollback setup failed: ${initialBuild.stderr}`);

      const priorFiles = new Map();
      for (const name of [
        "repo.json",
        "co.tbrkr.herald.json",
        "SHA256SUMS",
        "repo.json.sig",
        "co.tbrkr.herald.json.sig",
        "repo.pub.pem",
      ]) {
        priorFiles.set(name, fs.readFileSync(path.join(rollbackDir, name)));
      }

      // Prepare v0.2.0 replacement generation
      const manifestV020 = buildPackageManifest({
        id: "co.tbrkr.herald",
        title: "Herald",
        version: "0.2.0",
        type: "web",
        iconUri: validIconUrl,
        ipkUrl:
          "https://github.com/iwinties/herald/releases/download/v0.2.0/co.tbrkr.herald_0.2.0_all.ipk",
        sha256: ipkV020.sha256,
        ipkSize: ipkV020.size,
      });
      const repoV020 = buildRepoIndex({
        manifest: manifestV020,
        manifestUrl: validManifestUrl,
      });
      const repoV020Bytes = Buffer.from(`${JSON.stringify(repoV020, null, 2)}\n`, "utf8");
      const manifestV020Bytes = Buffer.from(`${JSON.stringify(manifestV020, null, 2)}\n`, "utf8");
      const privPem = fs.readFileSync(privKeyPath, "utf8");
      const pubPem = fs.readFileSync(pubKeyPath, "utf8");

      const nextGeneration = [
        { name: "repo.json", content: repoV020Bytes, mode: 0o644 },
        { name: "co.tbrkr.herald.json", content: manifestV020Bytes, mode: 0o644 },
        { name: "extra-new-file.txt", content: Buffer.from("should-be-cleaned-on-rollback\n"), mode: 0o644 },
        {
          name: "SHA256SUMS",
          content: Buffer.from(
            `${crypto.createHash("sha256").update(repoV020Bytes).digest("hex")}  repo.json\n`,
          ),
          mode: 0o644,
        },
        {
          name: "repo.json.sig",
          content: Buffer.from(`${signPayloadEd25519(repoV020Bytes, privPem)}\n`),
          mode: 0o644,
        },
        {
          name: "co.tbrkr.herald.json.sig",
          content: Buffer.from(`${signPayloadEd25519(manifestV020Bytes, privPem)}\n`),
          mode: 0o644,
        },
        { name: "repo.pub.pem", content: Buffer.from(pubPem, "utf8"), mode: 0o644 },
      ];

      // Allow repo.json, co.tbrkr.herald.json, and extra-new-file.txt renames to succeed,
      // then fail on SHA256SUMS to prove mid-flight rollback restores prior state!
      let repoJsonWasOverwrittenDuringPublish = false;
      assert.throws(
        () =>
          publishRepoFilesAtomically(rollbackDir, nextGeneration, {
            renameFn(src, dst) {
              const targetName = path.basename(dst);
              if (targetName === "SHA256SUMS") {
                const currentRepo = fs.readFileSync(path.join(rollbackDir, "repo.json"), "utf8");
                repoJsonWasOverwrittenDuringPublish = currentRepo.includes('"0.2.0"');
                const err = new Error("Simulated EIO rename failure on SHA256SUMS");
                err.code = "EIO";
                throw err;
              }
              fs.renameSync(src, dst);
            },
          }),
        /Simulated EIO rename failure/,
      );

      assert.equal(
        repoJsonWasOverwrittenDuringPublish,
        true,
        "Test precondition: repo.json must have been replaced before simulated failure",
      );

      // Every previously published file (including repo.json) must be byte-identical to v0.1.0
      for (const [name, expectedBuf] of priorFiles.entries()) {
        const actualBuf = fs.readFileSync(path.join(rollbackDir, name));
        assert.ok(
          actualBuf.equals(expectedBuf),
          `Rollback failed to restore byte-identical ${name}`,
        );
      }

      // Newly introduced file from aborted generation must have been removed
      assert.equal(
        fs.existsSync(path.join(rollbackDir, "extra-new-file.txt")),
        false,
        "Rollback must remove newly created files from aborted publish",
      );

      // No leftover stage directories
      const remainingEntries = fs.readdirSync(rollbackDir);
      assert.equal(
        remainingEntries.some((entry) => entry.startsWith(".herald-repo-stage-")),
        false,
        "No staging directories may remain after rollback",
      );

      // Previously published v0.1.0 repo must still verify cleanly
      const verifiedAfterRollback = verifyRepoDirectory(rollbackDir, {
        ipkPath: ipkV010Path,
        pubPath: pubKeyPath,
      });
      assert.equal(verifiedAfterRollback.version, "0.1.0");
      assert.equal(verifiedAfterRollback.signed, true);
    });

    // 17. Review regressions: atomic keygen rotation, post-publish rollback, strict ipkHash, SHA256SUMS basename, schema bounds
    check("review regressions: atomic forced keygen, post-publish rollback, strict ipkHash, SHA256SUMS basename, schema", () => {
      // 17a. Deterministic fault-injected --force keygen rotation (works under root & non-root):
      //      single failure restores original pair; double failure preserves 0600 backup & reports rollback error;
      //      symlinked parent alias pointing to same key file is refused.
      const rotDir = path.join(scratchRoot, "rot-keys");
      const rotPubDir = path.join(rotDir, "pub");
      fs.mkdirSync(rotPubDir, { recursive: true });
      const rotKey = path.join(rotDir, "secret.pem");
      const rotPub = path.join(rotPubDir, "public.pem");
      assert.equal(captureCli(["keygen", "--out-key", rotKey, "--out-pub", rotPub]).code, 0);
      const origPriv = fs.readFileSync(rotKey);
      const origPubDer = crypto.createPublicKey(fs.readFileSync(rotPub)).export({ type: "spki", format: "der" });

      // Deterministic single-failure rollback via renameSync fault injection (independent of UID/root)
      const realRename = fs.renameSync;
      let renameCalls = 0;
      fs.renameSync = (from, to) => {
        renameCalls += 1;
        if (renameCalls === 2) {
          throw Object.assign(new Error("Simulated EIO on public key replace"), { code: "EIO" });
        }
        return realRename(from, to);
      };
      try {
        const failedRot = captureCli(["keygen", "--out-key", rotKey, "--out-pub", rotPub, "--force"]);
        assert.equal(failedRot.code, 1, "forced keygen with failed pub rename must fail");
      } finally {
        fs.renameSync = realRename;
      }
      assert.ok(fs.readFileSync(rotKey).equals(origPriv), "original private key must be restored");
      assert.ok(
        crypto.createPublicKey(fs.readFileSync(rotKey)).export({ type: "spki", format: "der" }).equals(origPubDer),
        "private and public keys must still match after failed forced rotation",
      );

      // Double-failure rollback must preserve backup file on disk and report rollback failure
      const dblDir = path.join(scratchRoot, "rot-double");
      fs.mkdirSync(dblDir, { recursive: true });
      const dblKey = path.join(dblDir, "secret.pem");
      const dblPub = path.join(dblDir, "public.pem");
      assert.equal(captureCli(["keygen", "--out-key", dblKey, "--out-pub", dblPub]).code, 0);
      const dblOrigPriv = fs.readFileSync(dblKey);
      let dblCalls = 0;
      fs.renameSync = (from, to) => {
        dblCalls += 1;
        if (dblCalls === 2 || dblCalls === 3) {
          throw Object.assign(new Error(`Simulated EIO #${dblCalls}`), { code: "EIO" });
        }
        return realRename(from, to);
      };
      let dblRes;
      try {
        dblRes = captureCli(["keygen", "--out-key", dblKey, "--out-pub", dblPub, "--force"]);
      } finally {
        fs.renameSync = realRename;
      }
      assert.equal(dblRes.code, 1);
      assert.match(dblRes.stderr, /KEYGEN_ROLLBACK_FAILED/);
      assert.ok(
        fs.readdirSync(dblDir).some((name) => fs.readFileSync(path.join(dblDir, name)).equals(dblOrigPriv)),
        "double-failure rollback must preserve original private key backup on disk",
      );

      // Symlinked parent directory aliasing the same key file must be refused
      const aliasDir = path.join(scratchRoot, "rot-alias");
      fs.mkdirSync(path.join(aliasDir, "real"), { recursive: true });
      fs.symlinkSync("real", path.join(aliasDir, "alias"), "dir");
      const aliasRes = captureCli([
        "keygen",
        "--out-key",
        path.join(aliasDir, "real", "key.pem"),
        "--out-pub",
        path.join(aliasDir, "alias", "key.pem"),
      ]);
      assert.equal(aliasRes.code, 1, "symlinked parent alias for same key path must be refused");
      assert.equal(fs.existsSync(path.join(aliasDir, "real", "key.pem")), false);

      // 17f. Paging URL validation and repo.json additionalProperties rejection
      const badRootDir = path.join(scratchRoot, "neg-extra-root");
      copyDirShallow(unsignedOutDir, badRootDir);
      const extraRootRepo = JSON.parse(fs.readFileSync(path.join(badRootDir, "repo.json"), "utf8"));
      extraRootRepo.unexpected = "extra";
      const extraRootBuf = Buffer.from(`${JSON.stringify(extraRootRepo, null, 2)}\n`, "utf8");
      const origManBuf = fs.readFileSync(path.join(badRootDir, "co.tbrkr.herald.json"));
      fs.writeFileSync(path.join(badRootDir, "repo.json"), extraRootBuf);
      fs.writeFileSync(
        path.join(badRootDir, "SHA256SUMS"),
        [
          `${crypto.createHash("sha256").update(extraRootBuf).digest("hex")}  repo.json`,
          `${crypto.createHash("sha256").update(origManBuf).digest("hex")}  co.tbrkr.herald.json`,
          `${ipkV010.sha256}  co.tbrkr.herald_0.1.0_all.ipk`,
          "",
        ].join("\n"),
      );
      assert.equal(captureCli(["verify", "--dir", badRootDir, "--ipk", ipkV010Path]).code, 1);

      const badPagingDir = path.join(scratchRoot, "neg-bad-paging");
      copyDirShallow(unsignedOutDir, badPagingDir);
      const badPagingRepo = JSON.parse(fs.readFileSync(path.join(badPagingDir, "repo.json"), "utf8"));
      badPagingRepo.paging.nextUrl = "https://tv.local/page2.json";
      const badPagingBuf = Buffer.from(`${JSON.stringify(badPagingRepo, null, 2)}\n`, "utf8");
      fs.writeFileSync(path.join(badPagingDir, "repo.json"), badPagingBuf);
      fs.writeFileSync(
        path.join(badPagingDir, "SHA256SUMS"),
        [
          `${crypto.createHash("sha256").update(badPagingBuf).digest("hex")}  repo.json`,
          `${crypto.createHash("sha256").update(origManBuf).digest("hex")}  co.tbrkr.herald.json`,
          `${ipkV010.sha256}  co.tbrkr.herald_0.1.0_all.ipk`,
          "",
        ].join("\n"),
      );
      assert.equal(captureCli(["verify", "--dir", badPagingDir, "--ipk", ipkV010Path]).code, 1);

      // 17b. Failed rebuild over outDir containing stale v0.1.0 .ipk rolls back all published repo files
      const rebuildDir = path.join(scratchRoot, "rebuild-rollback");
      const v010Copy = path.join(scratchRoot, "sample.ipk");
      fs.copyFileSync(ipkV010Path, v010Copy);
      assert.equal(
        captureCli([
          "build",
          "--ipk",
          v010Copy,
          "--ipk-url",
          "https://github.com/iwinties/herald/releases/download/v0.1.0/sample.ipk",
          "--icon-url",
          validIconUrl,
          "--manifest-url",
          validManifestUrl,
          "--out-dir",
          rebuildDir,
          "--sign-key",
          privKeyPath,
        ]).code,
        0,
      );
      fs.copyFileSync(ipkV010Path, path.join(rebuildDir, "sample.ipk"));
      const beforeRebuild = new Map(
        fs.readdirSync(rebuildDir).map((f) => [f, fs.readFileSync(path.join(rebuildDir, f))]),
      );
      fs.copyFileSync(ipkV020Path, v010Copy);
      const failedRebuild = captureCli([
        "build",
        "--ipk",
        v010Copy,
        "--ipk-url",
        "https://github.com/iwinties/herald/releases/download/v0.2.0/sample.ipk",
        "--icon-url",
        validIconUrl,
        "--manifest-url",
        validManifestUrl,
        "--out-dir",
        rebuildDir,
        "--sign-key",
        privKeyPath,
      ]);
      assert.equal(failedRebuild.code, 1, "rebuild must fail when outDir contains conflicting stale .ipk");
      for (const [name, buf] of beforeRebuild.entries()) {
        assert.ok(fs.readFileSync(path.join(rebuildDir, name)).equals(buf), `${name} must be rolled back`);
      }

      // 17c. Extra ipkHash key (e.g. conflicting sha512) is rejected
      const badHashDir = path.join(scratchRoot, "neg-extra-ipkhash");
      copyDirShallow(unsignedOutDir, badHashDir);
      const badRepo = JSON.parse(fs.readFileSync(path.join(badHashDir, "repo.json"), "utf8"));
      const badMan = JSON.parse(fs.readFileSync(path.join(badHashDir, "co.tbrkr.herald.json"), "utf8"));
      badRepo.packages[0].manifest.ipkHash.sha512 = "0".repeat(128);
      badMan.ipkHash.sha512 = "1".repeat(128);
      const badRepoBuf = Buffer.from(`${JSON.stringify(badRepo, null, 2)}\n`, "utf8");
      const badManBuf = Buffer.from(`${JSON.stringify(badMan, null, 2)}\n`, "utf8");
      fs.writeFileSync(path.join(badHashDir, "repo.json"), badRepoBuf);
      fs.writeFileSync(path.join(badHashDir, "co.tbrkr.herald.json"), badManBuf);
      fs.writeFileSync(
        path.join(badHashDir, "SHA256SUMS"),
        [
          `${crypto.createHash("sha256").update(badRepoBuf).digest("hex")}  repo.json`,
          `${crypto.createHash("sha256").update(badManBuf).digest("hex")}  co.tbrkr.herald.json`,
          `${ipkV010.sha256}  co.tbrkr.herald_0.1.0_all.ipk`,
          "",
        ].join("\n"),
      );
      assert.equal(captureCli(["verify", "--dir", badHashDir, "--ipk", ipkV010Path]).code, 1);

      // 17d. SHA256SUMS .ipk filename mismatch against --ipk basename is rejected
      const badSumNameDir = path.join(scratchRoot, "neg-sum-name");
      copyDirShallow(signedOutDir, badSumNameDir);
      const sumPath = path.join(badSumNameDir, "SHA256SUMS");
      fs.writeFileSync(
        sumPath,
        fs.readFileSync(sumPath, "utf8").replace("  co.tbrkr.herald_0.1.0_all.ipk", "  other.ipk"),
      );
      const badSumRes = captureCli([
        "verify",
        "--dir",
        badSumNameDir,
        "--ipk",
        ipkV010Path,
        "--pub",
        pubKeyPath,
      ]);
      assert.equal(badSumRes.code, 1);
      assert.match(badSumRes.stderr, /SHA256SUMS_MISMATCH/);

      // 17e. shortDescription > 80 chars and invalid category ("utilities") are rejected
      assert.throws(
        () =>
          buildPackageManifest({
            id: "co.tbrkr.herald",
            title: "Herald",
            version: "0.1.0",
            type: "web",
            iconUri: validIconUrl,
            ipkUrl: validIpkUrl,
            sha256: ipkV010.sha256,
            ipkSize: ipkV010.size,
            shortDescription: "x".repeat(81),
          }),
        /INVALID_FIELD/,
      );
      assert.throws(
        () =>
          buildRepoIndex({
            manifest: JSON.parse(fs.readFileSync(path.join(unsignedOutDir, "co.tbrkr.herald.json"), "utf8")),
            manifestUrl: validManifestUrl,
            category: "utilities",
          }),
        /INVALID_SCHEMA/,
      );
    });

    for (const testCase of tests) {
      try {
        testCase.fn();
        passed += 1;
        process.stdout.write(`PASS: ${testCase.name}\n`);
      } catch (err) {
        failed += 1;
        process.stderr.write(`FAIL: ${testCase.name}\n  ${err instanceof Error ? err.stack || err.message : String(err)}\n`);
      }
    }
  } finally {
    try {
      fs.rmSync(scratchRoot, { recursive: true, force: true });
    } catch {
      // ignore cleanup errors
    }
  }

  if (failed > 0) {
    process.stderr.write(`FAILED: ${failed}/${passed + failed} checks failed\n`);
    process.exitCode = 1;
    return;
  }
  process.stdout.write(`OK: ${passed}/${passed} Homebrew repository validation checks passed\n`);
}

runAll();
