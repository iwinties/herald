/**
 * Offline node:test verification suite for `webos/installer/app/*`, `wwwroot/*`,
 * `ha-addon/*`, and container packaging (T03).
 *
 * Pure Node.js (>= 20) built-ins only; zero external dependencies or network access.
 */

import assert from "node:assert/strict";
import { spawnSync } from "node:child_process";
import crypto from "node:crypto";
import fs from "node:fs";
import http from "node:http";
import https from "node:https";
import net from "node:net";
import os from "node:os";
import path from "node:path";
import { after, before, describe, test } from "node:test";
import { fileURLToPath } from "node:url";
import vm from "node:vm";
import zlib from "node:zlib";

import { parseCliArgs, resolveDefaultDataDir, runCli } from "../app/cli.mjs";
import {
  DEFAULT_INGRESS_PORT,
  DEFAULT_STANDALONE_PORT,
  WebWizardServer,
  isAllowedIngressRemote,
  isLoopbackRemote,
  parseRawQuerySha256,
} from "../app/wizard_server.mjs";
import { InstallerWorkflow, canonicalizeTvLockKey, summarizeInstallerState } from "../app/workflow.mjs";
import { TvProfileStore } from "../devmode/key_store.mjs";
import { DevModeRenewalScheduler, DevModeSessionClient } from "../devmode/session_renewer.mjs";
import { HERALD_APP_ID, HERALD_SERVICE_ID, INITD_HERALD_RECEIVER_SCRIPT } from "../transport/homebrew_scripts.mjs";
import { MAX_IPK_BYTES } from "../transport/ipk_inspector.mjs";
import { HeraldWebosReleaseClient } from "../transport/release_client.mjs";
import { WebosSshTransport } from "../transport/ssh_transport.mjs";

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const INSTALLER_ROOT = path.resolve(__dirname, "..");
const REPO_ROOT = path.resolve(INSTALLER_ROOT, "../..");
const CLI_PATH = path.join(INSTALLER_ROOT, "app/cli.mjs");

// ---------------------------------------------------------------------------
// Synthetic deterministic .ipk builder & self-signed X.509 cert generator
// ---------------------------------------------------------------------------

function makeTarHeader({ name, size = 0, typeflag = "0", mode = 0o644 }) {
  const header = Buffer.alloc(512, 0);
  Buffer.from(name, "utf8").copy(header, 0, 0, 100);
  Buffer.from(`${mode.toString(8).padStart(7, "0")}\0`, "ascii").copy(header, 100);
  Buffer.from("0000000\0", "ascii").copy(header, 108);
  Buffer.from("0000000\0", "ascii").copy(header, 116);
  Buffer.from(`${size.toString(8).padStart(11, "0")}\0`, "ascii").copy(header, 124);
  Buffer.from("00000000000\0", "ascii").copy(header, 136);
  header.fill(0x20, 148, 156);
  header[156] = typeflag.charCodeAt(0);
  Buffer.from("ustar\0", "ascii").copy(header, 257);
  Buffer.from("00", "ascii").copy(header, 263);

  let sum = 0;
  for (let i = 0; i < 512; i += 1) {
    sum += header[i];
  }
  Buffer.from(`${sum.toString(8).padStart(6, "0")}\0 `, "ascii").copy(header, 148);
  return header;
}

function buildTar(entries) {
  const blocks = [];
  for (const e of entries) {
    const data = e.data ? Buffer.from(e.data) : Buffer.alloc(0);
    blocks.push(makeTarHeader({ name: e.name, size: data.length, typeflag: e.typeflag || "0" }));
    if (data.length > 0) {
      blocks.push(data);
      const pad = (512 - (data.length % 512)) % 512;
      if (pad > 0) {
        blocks.push(Buffer.alloc(pad, 0));
      }
    }
  }
  blocks.push(Buffer.alloc(1024, 0));
  return Buffer.concat(blocks);
}

function buildAr(members) {
  const parts = [Buffer.from("!<arch>\n", "ascii")];
  for (const m of members) {
    const data = Buffer.from(m.data);
    const hdr = Buffer.alloc(60, 0x20);
    Buffer.from(m.name, "ascii").copy(hdr, 0, 0, 16);
    Buffer.from("0", "ascii").copy(hdr, 16);
    Buffer.from("0", "ascii").copy(hdr, 28);
    Buffer.from("0", "ascii").copy(hdr, 34);
    Buffer.from("100644", "ascii").copy(hdr, 40);
    Buffer.from(String(data.length), "ascii").copy(hdr, 48);
    hdr[58] = 0x60;
    hdr[59] = 0x0a;
    parts.push(hdr, data);
    if (data.length % 2 === 1) {
      parts.push(Buffer.from("\n", "ascii"));
    }
  }
  return Buffer.concat(parts);
}

function createSyntheticOverlayIpk(version = "0.1.0", store = false) {
  const controlText = [
    `Package: ${HERALD_APP_ID}`,
    `Version: ${version}`,
    "Architecture: all",
    "Maintainer: Herald Maintainers",
    "Description: Herald webOS Receiver",
    "",
  ].join("\n");

  const appinfo = JSON.stringify({
    id: HERALD_APP_ID,
    version,
    vendor: "Herald",
    type: "web",
    main: "index.html",
    title: "Herald",
    defaultWindowType: store ? "card" : "overlay",
    transparent: true,
  });

  const servicesJson = JSON.stringify({
    id: HERALD_SERVICE_ID,
    description: "Herald webOS Service",
    services: [{ name: HERALD_SERVICE_ID }],
  });

  const controlTarGz = zlib.gzipSync(buildTar([{ name: "./control", data: controlText }]));
  const dataTarGz = zlib.gzipSync(
    buildTar([
      { name: `./usr/palm/applications/${HERALD_APP_ID}/appinfo.json`, data: appinfo },
      { name: `./usr/palm/applications/${HERALD_APP_ID}/index.html`, data: "<html></html>" },
      ...(store ? [] : [
        { name: `./usr/palm/services/${HERALD_SERVICE_ID}/services.json`, data: servicesJson },
        { name: `./usr/palm/services/${HERALD_SERVICE_ID}/service.js`, data: "// service\n" },
      ]),
    ]),
  );

  const ipkBuf = buildAr([
    { name: "debian-binary", data: "2.0\n" },
    { name: "control.tar.gz", data: controlTarGz },
    { name: "data.tar.gz", data: dataTarGz },
  ]);
  const sha256 = crypto.createHash("sha256").update(ipkBuf).digest("hex").toLowerCase();
  return { ipkBuf, sha256 };
}

function derLength(len) {
  if (len < 0x80) {
    return Buffer.from([len]);
  }
  const bytes = [];
  let n = len;
  while (n > 0) {
    bytes.unshift(n & 0xff);
    n = Math.floor(n / 256);
  }
  bytes.unshift(0x80 | bytes.length);
  return Buffer.from(bytes);
}

function derTag(tag, content) {
  const body = Buffer.isBuffer(content) ? content : Buffer.from(content);
  return Buffer.concat([Buffer.from([tag]), derLength(body.length), body]);
}

function derSequence(items) {
  return derTag(0x30, Buffer.concat(items));
}

function derSet(items) {
  return derTag(0x31, Buffer.concat(items));
}

function derInteger(bufOrNum) {
  let buf = Buffer.isBuffer(bufOrNum) ? bufOrNum : Buffer.from([bufOrNum]);
  let start = 0;
  while (start < buf.length - 1 && buf[start] === 0) {
    start += 1;
  }
  let trimmed = buf.subarray(start);
  if ((trimmed[0] & 0x80) !== 0) {
    trimmed = Buffer.concat([Buffer.from([0x00]), trimmed]);
  }
  return derTag(0x02, trimmed);
}

function derOid(oidStr) {
  const parts = oidStr.split(".").map((p) => Number.parseInt(p, 10));
  const out = [parts[0] * 40 + parts[1]];
  for (let i = 2; i < parts.length; i += 1) {
    let arc = parts[i];
    if (arc < 0x80) {
      out.push(arc);
    } else {
      const stack = [arc & 0x7f];
      arc = Math.floor(arc / 128);
      while (arc > 0) {
        stack.unshift((arc & 0x7f) | 0x80);
        arc = Math.floor(arc / 128);
      }
      out.push(...stack);
    }
  }
  return derTag(0x06, Buffer.from(out));
}

function generateSelfSignedCert() {
  const { publicKey, privateKey } = crypto.generateKeyPairSync("ec", {
    namedCurve: "prime256v1",
  });
  const spkiDer = publicKey.export({ type: "spki", format: "der" });
  const keyPem = privateKey.export({ type: "pkcs8", format: "pem" });
  const sigAlg = derSequence([derOid("1.2.840.10045.4.3.2")]);
  const serial = derInteger(crypto.randomBytes(8));
  const cnAttr = derSequence([derOid("2.5.4.3"), derTag(0x0c, Buffer.from("Herald Test TV", "utf8"))]);
  const name = derSequence([derSet([cnAttr])]);
  const now = new Date(Date.now() - 60_000);
  const later = new Date(Date.now() + 86_400_000 * 30);
  const utc = (d) => {
    const p = (n) => String(n).padStart(2, "0");
    return derTag(
      0x17,
      Buffer.from(
        `${p(d.getUTCFullYear() % 100)}${p(d.getUTCMonth() + 1)}${p(d.getUTCDate())}${p(d.getUTCHours())}${p(d.getUTCMinutes())}${p(d.getUTCSeconds())}Z`,
        "ascii",
      ),
    );
  };
  const tbs = derSequence([
    derTag(0xa0, derInteger(2)),
    serial,
    sigAlg,
    name,
    derSequence([utc(now), utc(later)]),
    name,
    spkiDer,
  ]);
  const signature = crypto.sign("sha256", tbs, privateKey);
  const certDer = derSequence([tbs, sigAlg, derTag(0x03, Buffer.concat([Buffer.from([0x00]), signature]))]);
  const certPem = [
    "-----BEGIN CERTIFICATE-----",
    certDer.toString("base64").replace(/(.{64})/g, "$1\n"),
    "-----END CERTIFICATE-----",
    "",
  ].join("\n");
  const certSha256 = crypto.createHash("sha256").update(certDer).digest("hex").toLowerCase();
  return { certPem, keyPem, certSha256 };
}

function listenServer(server, host = "127.0.0.1") {
  return new Promise((resolve, reject) => {
    server.once("error", reject);
    server.listen(0, host, () => {
      const addr = server.address();
      resolve(addr.port);
    });
  });
}

function closeServer(server) {
  if (!server) {
    return Promise.resolve();
  }
  return new Promise((resolve) => {
    server.close(() => resolve());
    if (typeof server.closeIdleConnections === "function") {
      server.closeIdleConnections();
    }
  });
}

function httpRequestRaw(port, { method = "GET", path: reqPath = "/", headers = {}, body = null } = {}) {
  return new Promise((resolve, reject) => {
    const req = http.request({
      host: "127.0.0.1",
      port,
      method,
      path: reqPath,
      headers,
    });
    req.on("response", (res) => {
      const chunks = [];
      res.on("data", (c) => chunks.push(c));
      res.on("end", () => {
        const text = Buffer.concat(chunks).toString("utf8");
        let json = null;
        try {
          json = JSON.parse(text);
        } catch {
          json = null;
        }
        resolve({ status: res.statusCode, headers: res.headers, text, json });
      });
    });
    req.on("error", reject);
    if (body !== null && body !== undefined) {
      req.write(body);
    }
    req.end();
  });
}

function buildMultipartPayload(boundary, parts) {
  const bufs = [];
  for (const part of parts) {
    bufs.push(Buffer.from(`--${boundary}\r\n`, "ascii"));
    const disp = part.filename !== undefined
      ? `Content-Disposition: form-data; name="${part.name}"; filename="${part.filename}"\r\n`
      : `Content-Disposition: form-data; name="${part.name}"\r\n`;
    bufs.push(Buffer.from(disp, "utf8"));
    if (part.contentType) {
      bufs.push(Buffer.from(`Content-Type: ${part.contentType}\r\n`, "utf8"));
    }
    bufs.push(Buffer.from("\r\n", "ascii"));
    bufs.push(Buffer.isBuffer(part.data) ? part.data : Buffer.from(String(part.data), "utf8"));
    bufs.push(Buffer.from("\r\n", "ascii"));
  }
  bufs.push(Buffer.from(`--${boundary}--\r\n`, "ascii"));
  return Buffer.concat(bufs);
}

// ---------------------------------------------------------------------------
// Mock SSH / SFTP executables for offline end-to-end tests
// ---------------------------------------------------------------------------

function createMockSshBinaries(binDir, { sessionToken, stateFile, delayFile }) {
  const sftpBin = path.join(binDir, "mock-sftp");
  const sshBin = path.join(binDir, "mock-ssh");

  const sftpScript = `#!/usr/bin/env node
const fs = require("node:fs");
const path = require("node:path");
const stateFile = ${JSON.stringify(stateFile)};
const chunks = [];
process.stdin.on("data", (c) => chunks.push(c));
process.stdin.on("end", () => {
  const script = Buffer.concat(chunks).toString("utf8");
  const state = JSON.parse(fs.readFileSync(stateFile, "utf8"));
  state.timeline = state.timeline || [];
  state.sftpCalls.push({ argv: process.argv.slice(2), script });
  const putMatch = /put\\s+"([^"]+)"\\s+"([^"]+)"/.exec(script);
  if (putMatch) {
    const localPath = putMatch[1];
    const remotePath = putMatch[2];
    const data = fs.readFileSync(localPath);
    state.uploadedFiles[remotePath] = {
      size: data.length,
      sha256: require("node:crypto").createHash("sha256").update(data).digest("hex"),
      text: data.length <= 2048 ? data.toString("utf8") : null
    };
    state.timeline.push("sftp:put:" + remotePath);
  }
  fs.writeFileSync(stateFile, JSON.stringify(state));
  process.exit(0);
});
`;

  const sshScript = `#!/usr/bin/env node
const fs = require("node:fs");
const stateFile = ${JSON.stringify(stateFile)};
const delayFile = ${JSON.stringify(delayFile)};
const sessionToken = ${JSON.stringify(sessionToken)};

const argv = process.argv.slice(2);
const sepIdx = argv.indexOf("--");
const target = sepIdx >= 0 ? argv[sepIdx + 1] : "";
const remoteCmd = sepIdx >= 0 ? argv[sepIdx + 2] : "";

const state = JSON.parse(fs.readFileSync(stateFile, "utf8"));
state.timeline = state.timeline || [];
state.sshCalls.push({ argv, target, remoteCmd });
state.timeline.push("ssh:" + remoteCmd);
fs.writeFileSync(stateFile, JSON.stringify(state));

const delayMs = fs.existsSync(delayFile) ? Number.parseInt(fs.readFileSync(delayFile, "utf8").trim(), 10) || 0 : 0;

function run() {
  if (remoteCmd.includes("node --version")) { console.log("v12.21.0"); process.exit(0); }
  if (remoteCmd.includes("echo standard")) { console.log("absent\\nelevated"); process.exit(0); }
  if (remoteCmd.includes("chmod 1777") || remoteCmd.includes("chmod 0644")) process.exit(0);
  if (remoteCmd.startsWith("test -f") && remoteCmd.includes("bootstrap.accepted")) {
    const uploaded = Object.entries(state.uploadedFiles).find(([key]) =>
      key.endsWith("/bootstrap.json") && remoteCmd.includes(key.replace("bootstrap.json", "bootstrap.accepted")));
    process.exit(uploaded && remoteCmd.includes(JSON.parse(uploaded[1].text).nonce) ? 0 : 1);
  }
  if (remoteCmd.includes("/var/luna/preferences/devmode_enabled")) {
    process.stdout.write(sessionToken + "\\n");
    process.exit(0);
  }
  if (remoteCmd.includes(".herald-webos") && remoteCmd.includes("mkdir -p")) {
    const remoteHome = target.startsWith("root@") ? "/home/root" : "/media/developer";
    process.stdout.write(remoteHome + "/.herald-webos\\n");
    process.exit(0);
  }
  if (remoteCmd.includes("chmod 0600") && remoteCmd.includes("bootstrap.json")) {
    process.exit(0);
  }
  if (remoteCmd.includes("com.webos.appInstallService/dev/install")) {
    process.stdout.write(JSON.stringify({ subscribed: true, returnValue: true }) + "\\n");
    setTimeout(() => {
      process.stdout.write(JSON.stringify({ statusValue: 30, details: { state: "installed" } }) + "\\n");
      setTimeout(() => process.exit(0), 250);
    }, Math.max(15, delayMs));
    return;
  }
  if (remoteCmd.includes("com.webos.appInstallService/dev/remove")) {
    process.stdout.write(JSON.stringify({ subscribed: true, returnValue: true }) + "\\n");
    process.stdout.write(JSON.stringify({ statusValue: 31, details: { state: "removed" } }) + "\\n");
    process.exit(0);
  }
  if (remoteCmd.includes("com.webos.applicationManager/launch")) {
    process.stdout.write(JSON.stringify({ returnValue: true, processId: "1001" }) + "\\n");
    process.exit(0);
  }
  if (remoteCmd.includes("rm -f --")) {
    process.exit(0);
  }
  if (remoteCmd.includes("elevate-service")) {
    process.stdout.write("elevated ok\\n");
    process.exit(0);
  }
  if (remoteCmd.includes("herald-receiver") && remoteCmd.includes("restart")) {
    process.stdout.write("herald-receiver: running (pid 4242)\\n");
    process.exit(0);
  }
  if (remoteCmd.includes("herald-receiver") && remoteCmd.includes("status")) {
    process.stdout.write("herald-receiver: running (pid 4242)\\n");
    process.exit(0);
  }
  process.stderr.write("Unsupported mock command: " + remoteCmd + "\\n");
  process.exit(1);
}

run();
`;

  fs.writeFileSync(sftpBin, sftpScript, { mode: 0o755 });
  fs.writeFileSync(sshBin, sshScript, { mode: 0o755 });
  return { sshBin, sftpBin };
}

// ---------------------------------------------------------------------------
// Browser-free Web Wizard harness: runs wwwroot/app.js against a minimal fake DOM.
// ---------------------------------------------------------------------------

function createFakeElement(tagName, id = null, ownerDocument = null) {
  const classes = new Set();
  const registerTree = (node) => {
    if (!ownerDocument || !node) {
      return;
    }
    if (node.id) {
      ownerDocument._registerElement(node);
    }
    for (const child of node.children || []) {
      registerTree(child);
    }
  };
  const element = {
    tagName,
    id,
    parentNode: null,
    children: [],
    attributes: {},
    style: {},
    textContent: "",
    value: "",
    get className() {
      return Array.from(classes).join(" ");
    },
    set className(value) {
      classes.clear();
      for (const name of String(value).split(/\s+/)) {
        if (name) {
          classes.add(name);
        }
      }
    },
    classList: {
      add: (...names) => names.forEach((name) => classes.add(name)),
      remove: (...names) => names.forEach((name) => classes.delete(name)),
      contains: (name) => classes.has(name),
      toggle: (name, force) => {
        const on = force === undefined ? !classes.has(name) : Boolean(force);
        if (on) {
          classes.add(name);
        } else {
          classes.delete(name);
        }
        return on;
      },
    },
    get firstChild() {
      return element.children[0] || null;
    },
    replaceChildren(...children) {
      element.children = [];
      element.append(...children);
    },
    append(...children) {
      for (const child of children) {
        element.appendChild(typeof child === "string" ? {textContent:child} : child);
      }
    },
    appendChild(child) {
      child.parentNode = element;
      element.children.push(child);
      registerTree(child);
      return child;
    },
    insertBefore(child, ref) {
      child.parentNode = element;
      const idx = ref ? element.children.indexOf(ref) : -1;
      if (idx >= 0) {
        element.children.splice(idx, 0, child);
      } else {
        element.children.push(child);
      }
      registerTree(child);
      return child;
    },
    removeChild(child) {
      const idx = element.children.indexOf(child);
      if (idx >= 0) {
        element.children.splice(idx, 1);
      }
      child.parentNode = null;
      return child;
    },
    focus() {
      if (ownerDocument) {
        ownerDocument.activeElement = element;
      }
    },
    setAttribute(name, value) {
      element.attributes[name] = String(value);
    },
    listeners: {},
    addEventListener(type, listener) { element.listeners[type] = listener; },
  };
  return element;
}

function loadWizardScript({ confirm, responses = {}, fetchImpl = null, setIntervalImpl = null, clearIntervalImpl = null, secure = true } = {}) {
  const elements = new Map();
  const document = {
    activeElement: null,
    _registerElement: (el) => {
      if (el && el.id) {
        elements.set(el.id, el);
      }
    },
    createElement: (tagName) => createFakeElement(tagName, null, document),
    getElementById: (id) => {
      if (!elements.has(id)) {
        elements.set(id, createFakeElement("div", id, document));
      }
      return elements.get(id);
    },
    addEventListener() {},
  };
  const sandbox = {
    confirm,
    window: { isSecureContext: secure },
    module: { exports: {} },
    setInterval: setIntervalImpl || (() => 1),
    clearInterval: clearIntervalImpl || (() => {}),
    setTimeout: () => 1,
    clearTimeout: () => {},
    fetch: fetchImpl || (async (relPath) => {
      assert.ok(Object.hasOwn(responses, relPath), `unexpected wizard request ${relPath}`);
      return { ok: true, status: 200, text: async () => JSON.stringify(responses[relPath]) };
    }),
  };
  const source = fs.readFileSync(path.join(INSTALLER_ROOT, "app/wwwroot/app.js"), "utf8");
  // Load without a document so init() never runs, then attach the fake DOM for rendering.
  vm.runInNewContext(source, sandbox, { filename: "app.js" });
  sandbox.document = document;
  return { ...sandbox.module.exports, document, element: (id) => document.getElementById(id) };
}

const renderedLines = (container) => container.children.map((row) => row.textContent);

// ---------------------------------------------------------------------------
// 1. Unit tests: canonicalizeTvLockKey, peer IP guards, parseRawQuerySha256, CLI parser
// ---------------------------------------------------------------------------

describe("T03 unit helpers & security parsers", () => {
  test("wizard describes background recovery and distinguishes verified startup from pending", async () => {
    let prompt;
    const wizard = loadWizardScript({
      confirm: message => { prompt = message; return false; },
      responses: {"./api/auto-updates": {ok:true, updates:["recovered", "retry"].map(recovery => ({
        tv:"test", host:"192.0.2.1", status:"pending", version:"0.2.1", nextCheck:0, recovery
      }))}}
    });
    wizard.element("manualIp").value = "192.0.2.1";
    wizard.bindAutomaticUpdates();
    await new Promise(resolve => setImmediate(resolve));
    const rows = wizard.element("updateList").children;
    assert.equal(rows.length, 2, wizard.element("updateNotice").textContent);
    const lines = rows.map(row => renderedLines(row.children[0]).join(" "));
    assert.match(lines[0], /started and verified/);
    assert.doesNotMatch(lines[0], /Verify receiver startup/);
    assert.match(lines[1], /Verify receiver startup/);
    wizard.element("enableUpdates").listeners.click();
    assert.match(prompt, /every minute.*start the background receiver/);
  });

  test("wizard submits only key contents over a secure context, clears selection and bounds reads", async () => {
    for (const [secure, size, uploads] of [[true, 20, 1], [false, 20, 0], [true, 32769, 0]]) {
      let reads = 0;
      let submits = 0;
      const wizard = loadWizardScript({ secure, fetchImpl: async (url, opts) => {
        if (url === "./api/tvs") return { ok: true, text: async () => '{"tvs":[]}' };
        assert.equal(url, "./api/tvs/enroll-root");
        assert.equal(opts.headers["X-Herald-Wizard"], "1");
        assert.deepEqual(JSON.parse(opts.body), {
          host: "192.0.2.41", sshPort: 22, heraldPort: 7979, authMode: "key", privateKey: "synthetic contents",
        });
        submits++;
        return { ok: true, text: async () => JSON.stringify({
          tvId: "test", profile: { host: "192.0.2.41", authMode: "key", sshPort: 22 },
        }) };
      } });
      wizard.bindEvents();
      const input = wizard.element("rootKey");
      for (const id of ["rootHost", "manualIp", "rootSshPort"]) {
        input.value = "fake-path";
        wizard.element(id).listeners.input();
        assert.equal(input.value, "");
      }
      input.files = [{ size, text: async () => { reads++; return "synthetic contents"; } }];
      input.value = "fake-path";
      wizard.element("rootSshPort").value = "22";
      wizard.element("rootHost").value = "192.0.2.41";
      await wizard.element("enrollRootBtn").listeners.click();
      assert.equal(input.value, "");
      assert.equal(reads, uploads);
      assert.equal(submits, uploads);
      assert.doesNotMatch(wizard.element("rootStatusMsg").textContent, /synthetic contents|fake-path/);
    }
  });

  test("plain HTTP Ingress can generate and test a TV key without reading a private file", async () => {
    const host = "192.0.2.76";
    const profile = { id: "new-tv", host, sshPort: 22, mode: "homebrew_root", authMode: "key", heraldPort: 8778 };
    const calls = [];
    const wizard = loadWizardScript({ secure: false, fetchImpl: async (url, options) => {
      if (options.body) calls.push([url, JSON.parse(options.body)]);
      const result = url === "./api/tvs" ? { tvs: [profile] } :
        { ok: true, tvId: profile.id, profile, publicKey: "ssh-ed25519 example" };
      return { ok: true, text: async () => JSON.stringify(result) };
    } });
    wizard.bindEvents();
    const el = wizard.element;
    assert.ok(el("rootKey").disabled);
    el("rootHost").value = host;
    el("heraldPort").value = "8778";
    await el("generateRootBtn").listeners.click();
    assert.deepEqual(calls[0], ["./api/tvs/enroll-root", { host, authMode: "generate", heraldPort: 8778 }]);
    assert.equal(el("rootPublicKey").value, "ssh-ed25519 example");
    await el("testRootBtn").listeners.click();
    assert.deepEqual(calls[1], ["./api/tvs/test-root", { tv: "new-tv" }]);
    el("rootHost").listeners.input();
    assert.equal(el("rootPublicKey").value, "");
  });

  test("wizard keeps same-host profiles distinct and uses the selected mode, ID and port", async () => {
    const host = "192.0.2.50";
    const tvs = [
      { host, id: "a-dev", mode: "devmode", sshPort: 9922 },
      { host, id: "b-root", mode: "homebrew_root", sshPort: 2222 },
    ];
    const requests = [];
    const wizard = loadWizardScript({ fetchImpl: async (url, opts) => {
      if (opts.body) requests.push(JSON.parse(opts.body));
      const response = url === "./api/tvs/enroll-root" ? { tvId: "b-root", profile: tvs[1] } : { tvs };
      return { ok: true, text: async () => JSON.stringify(response) };
    } });
    wizard.bindEvents();
    const el = wizard.element;
    await el("refreshTvsBtn").listeners.click();
    assert.equal(el("tvList").children.length, 2);
    el("tvList").children[1].listeners.click();
    assert.equal(el("rootSshPort").value, "2222");
    for (const invalid of ["abc", "0", "65536", "1.5"]) {
      el("rootSshPort").value = invalid;
      await el("enrollRootBtn").listeners.click();
    }
    assert.equal(requests.length, 0);
    el("rootSshPort").value = "";
    await el("enrollRootBtn").listeners.click();
    assert.deepEqual(requests.pop(), { host, tvId: "b-root", heraldPort: 7979, authMode: "root_none" });
    assert.match(el("rootStatusMsg").textContent, /:2222/);
    assert.equal(el("elevateAfterInstall").checked, false);
    assert.equal(el("installInitdAfterInstall").checked, false);
    el("rootSshPort").value = "2223";
    await el("installReleaseBtn").listeners.click();
    assert.equal(requests.length, 0);
    assert.match(el("progressLabel").textContent, /Save the TV/);
    el("rootSshPort").value = "2222";
    await el("installReleaseBtn").listeners.click();
    assert.equal(requests.at(-1).tv, "b-root");
    assert.equal(requests.at(-1).mode, "homebrew_root");
    el("tvList").children[0].listeners.click();
    assert.equal(el("rootSshPort").value, "22");
  });

  test("canonicalizeTvLockKey normalizes loopback aliases and IPv4-mapped IPv6", () => {
    const expected = "127.0.0.1:9922";
    for (const host of [
      "127.0.0.1",
      "localhost",
      "LOCALHOST",
      "localhost.",
      "::1",
      "[::1]",
      "0:0:0:0:0:0:0:1",
      "::ffff:127.0.0.1",
      "[::ffff:127.0.0.1]",
      "127.1",
    ]) {
      assert.equal(canonicalizeTvLockKey(host, 9922), expected, `Failed for ${host}`);
    }
    assert.equal(canonicalizeTvLockKey("::ffff:192.0.2.50", 22), "192.0.2.50:22");
    assert.equal(canonicalizeTvLockKey("192.0.2.50", 22), "192.0.2.50:22");
  });

  test("isLoopbackRemote and isAllowedIngressRemote enforce strict trust boundaries", () => {
    assert.equal(isLoopbackRemote("127.0.0.1"), true);
    assert.equal(isLoopbackRemote("::1"), true);
    assert.equal(isLoopbackRemote("::ffff:127.0.0.1"), true);
    assert.equal(isLoopbackRemote("172.30.32.2"), false);
    assert.equal(isLoopbackRemote("192.0.2.10"), false);
    assert.equal(isLoopbackRemote(null), false);

    assert.equal(isAllowedIngressRemote("172.30.32.2"), true);
    assert.equal(isAllowedIngressRemote("::ffff:172.30.32.2"), true);
    assert.equal(isAllowedIngressRemote("127.0.0.1"), true);
    assert.equal(isAllowedIngressRemote("::ffff:127.0.0.1"), true);
    assert.equal(isAllowedIngressRemote("::1"), true);
    assert.equal(isAllowedIngressRemote("172.30.32.99"), false);
    assert.equal(isAllowedIngressRemote("192.0.2.50"), false);
  });

  test("parseRawQuerySha256 accepts valid 64-hex and fails closed on bare/empty/duplicate", () => {
    const valid = "a".repeat(64);
    assert.deepEqual(parseRawQuerySha256(""), { present: false, value: null });
    assert.deepEqual(parseRawQuerySha256("tv=127.0.0.1"), { present: false, value: null });
    assert.deepEqual(parseRawQuerySha256(`tv=127.0.0.1&sha256=${valid.toUpperCase()}`), {
      present: true,
      value: valid,
    });

    for (const bad of [
      "tv=127.0.0.1&sha256",
      "sha256",
      "tv=127.0.0.1&sha256=",
      "tv=127.0.0.1&sha256=%20",
      "tv=127.0.0.1&sha256=deadbeef",
      `tv=127.0.0.1&sha256=${valid}&sha256=${valid}`,
    ]) {
      assert.throws(() => parseRawQuerySha256(bad), { code: "INVALID_SHA256" }, `Should reject: ${bad}`);
    }
  });

  test("parseCliArgs fails closed on bare/empty/duplicate --sha256 and resolves data-dir priority", () => {
    assert.equal(
      resolveDefaultDataDir({ HERALD_WEBOS_DATA_DIR: "/custom/data" }, () => true),
      "/custom/data",
    );
    assert.equal(resolveDefaultDataDir({}, (p) => p === "/data/options.json"), "/data");
    assert.equal(
      resolveDefaultDataDir({}, () => false),
      path.join(os.homedir(), ".config", "herald-webos-installer"),
    );

    for (const badArgv of [
      ["install", "--tv", "127.0.0.1", "--sha256"],
      ["install", "--tv", "127.0.0.1", "--sha256", "--no-launch"],
      ["install", "--tv", "127.0.0.1", "--sha256="],
      ["install", "--tv", "127.0.0.1", "--sha256", ""],
      ["install", "--tv", "127.0.0.1", "--sha256", "not-a-sha"],
      ["install", "--tv", "127.0.0.1", "--sha256", "a".repeat(64), "--sha256", "b".repeat(64)],
    ]) {
      assert.throws(() => parseCliArgs(badArgv), { code: "INVALID_SHA256", exitCode: 2 });
    }

    // Verify direct process execution fails closed with exit code 2.
    const proc = spawnSync(process.execPath, [CLI_PATH, "install", "--tv", "127.0.0.1", "--sha256"], {
      encoding: "utf8",
    });
    assert.equal(proc.status, 2);
  });

  test("CLI help and installer guide warn about uninstall data loss, in-place updates and Developer Mode expiry", async () => {
    for (const argv of [[], ["--help"], ["-h"], ["help"], ["uninstall", "--help"]]) {
      let out = "";
      let err = "";
      const code = await runCli(argv, {
        stdout: { write: (s) => { out += s; } },
        stderr: { write: (s) => { err += s; } },
      });
      assert.equal(code, 0, err);
      assert.equal(err, "");
      assert.match(out, /uninstall\s+Remove Herald from TV \(--tv <id\|host>\)/);
      assert.ok(
        out.includes("Removing Herald can erase this TV's original Free limits, settings and pairings."),
        `Help for ${JSON.stringify(argv)} must include uninstall data-loss warning`,
      );
      assert.ok(
        out.includes("Update in place to keep them."),
        `Help for ${JSON.stringify(argv)} must advise updating in place`,
      );
    }

    const proc = spawnSync(process.execPath, [CLI_PATH, "--help"], { encoding: "utf8" });
    assert.equal(proc.status, 0, proc.stderr);
    assert.ok(proc.stdout.includes("Removing Herald can erase this TV's original Free limits, settings and pairings."));
    assert.ok(proc.stdout.includes("Update in place to keep them."));

    const readme = fs.readFileSync(path.join(INSTALLER_ROOT, "README.md"), "utf8");
    assert.ok(readme.includes("Developer Mode renewal is separate."));
    assert.ok(readme.includes("Removing Herald can erase this TV's original Free limits, settings and pairings."));
    assert.match(readme, /update in place to keep this TV's original Free limits, settings and pairings/i);
    assert.match(readme, /keeps \*\*Cancel\*\* as the safe choice/i);
    assert.match(readme, /If the Developer Mode session expires, LG can remove the app\./);
    assert.match(readme, /A removed installation has no guaranteed local recovery\./);
  });

  test("a typed TV address reaches step 2, and removing a TV refreshes its update status", async () => {
    const calls = [];
    const tvs = [{ id: "old", host: "192.0.2.50", name: "Old TV", mode: "devmode", sshPort: 9922 }];
    const wizard = loadWizardScript({
      confirm: () => true,
      fetchImpl: async (url, opts = {}) => {
        calls.push(`${opts.method || "GET"} ${url}`);
        return { ok: true, status: 200, text: async () => JSON.stringify({ ok: true, tvs, updates: [], appId: HERALD_APP_ID, host: "192.0.2.50" }) };
      },
    });
    const el = wizard.element;
    const settled = () => new Promise(resolve => setTimeout(resolve, 5));
    // Several parts of the page listen to this field, and the fake DOM keeps only the last listener.
    const heard = [];
    el("manualIp").addEventListener = (type, listener) => heard.push(listener);
    wizard.bindAutomaticUpdates();
    wizard.bindEvents();
    await el("refreshTvsBtn").listeners.click();
    await settled();
    el("tvList").children[0].listeners.click();
    assert.equal(el("devModeHost").value, "192.0.2.50");
    el("manualIp").value = "192.0.2.77";
    heard.forEach(listener => listener());
    assert.equal(el("devModeHost").value, "192.0.2.77", "The passphrase would go to the old TV");
    assert.equal(el("rootHost").value, "192.0.2.77");

    calls.length = 0;
    const forget = el("tvList").children[0].children[1].children.find(child => child.textContent === "Forget");
    await forget.listeners.click({ stopPropagation() {} });
    await settled();
    assert.deepEqual(calls.filter(call => /DELETE|auto-updates/.test(call)), ["DELETE ./api/tvs/old", "GET ./api/auto-updates"]);
  });

  test("wizard uninstall confirmation warns, focuses Cancel, cancels with zero removal calls and removes only when confirmed", async () => {
    const tvs = [
      { id: "living-room", host: "192.0.2.50", name: "Living Room", mode: "devmode", sshPort: 9922 },
      { id: "den-tv", host: "192.0.2.51", mode: "homebrew_root", sshPort: 22 },
    ];
    const uninstallCalls = [];
    let failNextUninstall = false;
    const wizard = loadWizardScript({
      fetchImpl: async (url, opts = {}) => {
        if (url === "./api/tvs") {
          return { ok: true, status: 200, text: async () => JSON.stringify({ tvs }) };
        }
        if (url === "./api/devmode/status") {
          return { ok: true, status: 200, text: async () => JSON.stringify({ ok: true, tvs: [] }) };
        }
        if (url === "./api/tv/uninstall") {
          assert.equal(opts.method, "POST");
          assert.equal(opts.headers["X-Herald-Wizard"], "1");
          const body = JSON.parse(opts.body);
          uninstallCalls.push(body);
          if (failNextUninstall) {
            failNextUninstall = false;
            return { ok: false, status: 500, text: async () => JSON.stringify({ error: "TV unreachable" }) };
          }
          return {
            ok: true,
            status: 200,
            text: async () => JSON.stringify({ ok: true, appId: HERALD_APP_ID, host: body.tv }),
          };
        }
        assert.fail(`Unexpected wizard request: ${url}`);
      },
    });
    const el = wizard.element;
    el("step4").appendChild(el("actionStatusMsg"));
    wizard.bindEvents();

    // Clicking Uninstall without a selected TV shows guidance and never calls the API.
    el("uninstallBtn").listeners.click();
    assert.equal(uninstallCalls.length, 0);
    assert.equal(el("actionStatusMsg").textContent, "Select or enter a TV first.");

    await el("refreshTvsBtn").listeners.click();
    assert.equal(el("tvList").children.length, 2);

    // Clicking Uninstall opens the warning dialog with Cancel as the primary focused choice.
    el("uninstallBtn").listeners.click();
    assert.equal(uninstallCalls.length, 0);
    const panel = el("uninstallConfirmPanel");
    const cancelBtn = el("cancelUninstallBtn");
    const confirmBtn = el("confirmUninstallBtn");
    assert.equal(panel.classList.contains("hidden"), false);
    assert.equal(panel.attributes.role, "alertdialog");
    assert.equal(panel.attributes["aria-labelledby"], "uninstallConfirmTitle");
    assert.equal(panel.attributes["aria-describedby"], "uninstallConfirmMessage");
    assert.equal(el("uninstallBtn").attributes["aria-expanded"], "true");
    assert.equal(el("uninstallConfirmTitle").textContent, "Uninstall Herald from Living Room (192.0.2.50)?");
    assert.equal(
      el("uninstallConfirmMessage").textContent,
      "Removing Herald can erase this TV's original Free limits, settings and pairings. Update in place to keep them.",
    );
    const actionsRow = panel.children[2];
    assert.equal(actionsRow.children[0], cancelBtn);
    assert.equal(actionsRow.children[1], confirmBtn);
    assert.equal(cancelBtn.textContent, "Cancel");
    assert.equal(cancelBtn.classList.contains("btn-primary"), true);
    assert.equal(confirmBtn.classList.contains("btn-danger"), true);
    assert.equal(wizard.document.activeElement, cancelBtn);
    assert.equal(el("step4").children.indexOf(panel) < el("step4").children.indexOf(el("actionStatusMsg")), true);

    // Real cancellation via Cancel button makes zero removal calls and restores focus.
    cancelBtn.listeners.click();
    assert.equal(uninstallCalls.length, 0);
    assert.equal(panel.classList.contains("hidden"), true);
    assert.equal(el("uninstallBtn").attributes["aria-expanded"], "false");
    assert.equal(wizard.document.activeElement, el("uninstallBtn"));
    assert.equal(el("actionStatusMsg").textContent, "Uninstall canceled.");

    // Real cancellation via Escape key makes zero removal calls.
    el("uninstallBtn").listeners.click();
    assert.equal(panel.classList.contains("hidden"), false);
    let prevented = false;
    panel.listeners.keydown({ key: "Escape", preventDefault: () => { prevented = true; } });
    assert.equal(prevented, true);
    assert.equal(uninstallCalls.length, 0);
    assert.equal(panel.classList.contains("hidden"), true);
    assert.equal(wizard.document.activeElement, el("uninstallBtn"));
    assert.equal(el("actionStatusMsg").textContent, "Uninstall canceled.");

    // Changing the selected TV closes a stale confirmation and blocks stale confirm triggers.
    el("uninstallBtn").listeners.click();
    assert.equal(panel.classList.contains("hidden"), false);
    el("tvList").children[1].listeners.click();
    assert.equal(panel.classList.contains("hidden"), true);
    await confirmBtn.listeners.click();
    assert.equal(uninstallCalls.length, 0);

    // Editing manualIp also closes an open confirmation.
    el("uninstallBtn").listeners.click();
    assert.equal(panel.classList.contains("hidden"), false);
    el("manualIp").listeners.input();
    assert.equal(panel.classList.contains("hidden"), true);
    await confirmBtn.listeners.click();
    assert.equal(uninstallCalls.length, 0);

    // A saved ID can survive an address change during an open confirmation.
    el("uninstallBtn").listeners.click();
    tvs[1].host = "192.0.2.52";
    await el("refreshTvsBtn").listeners.click();
    await confirmBtn.listeners.click();
    assert.equal(uninstallCalls.length, 0);
    assert.equal(panel.classList.contains("hidden"), true);
    assert.match(el("actionStatusMsg").textContent, /selected TV changed/);
    tvs[1].host = "192.0.2.51";
    await el("refreshTvsBtn").listeners.click();

    // Confirming removal sends POST ./api/tv/uninstall for the confirmed target.
    el("uninstallBtn").listeners.click();
    assert.equal(el("uninstallConfirmTitle").textContent, "Uninstall Herald from den-tv (192.0.2.51)?");
    await confirmBtn.listeners.click();
    assert.deepEqual(uninstallCalls, [{ tv: "den-tv" }]);
    assert.equal(panel.classList.contains("hidden"), true);
    assert.equal(el("uninstallBtn").disabled, false);
    assert.match(el("actionStatusMsg").textContent, /Uninstalled co\.tbrkr\.herald/);

    // Failed removal re-enables the button and reports the error.
    failNextUninstall = true;
    el("uninstallBtn").listeners.click();
    await confirmBtn.listeners.click();
    assert.equal(uninstallCalls.length, 2);
    assert.equal(el("uninstallBtn").disabled, false);
    assert.equal(el("actionStatusMsg").textContent, "TV unreachable");
  });
});

// ---------------------------------------------------------------------------
// 2. Full offline CLI + WebWizardServer E2E suite against mock servers
// ---------------------------------------------------------------------------

describe("T03 CLI & WebWizardServer offline E2E + security invariants", () => {
  const TEST_PASSPHRASE = "AB12CD";
  const TEST_SESSION_TOKEN = "MockDevModeToken_9876543210ABCDEF";

  let tmpRoot;
  let ipkPath;
  let ipkBuf;
  let ipkSha256;
  let sshBin;
  let sftpBin;
  let stateFile;
  let delayFile;

  let keyServer;
  let keyServerPort;
  let devModeTcpServer;
  let devModeSshPort;
  let rootTcpServer;
  let rootSshPort;
  let heraldServer;
  let heraldPort;
  let heraldCertSha256;
  let lgeServer;
  let lgePort;
  let releaseServer;
  let releasePort;

  let lgeStats;

  before(async () => {
    tmpRoot = fs.mkdtempSync(path.join(os.tmpdir(), "herald-webos-t03-"));
    const binDir = path.join(tmpRoot, "bin");
    fs.mkdirSync(binDir, { mode: 0o700 });

    const synth = createSyntheticOverlayIpk("0.1.0");
    ipkBuf = synth.ipkBuf;
    ipkSha256 = synth.sha256;
    ipkPath = path.join(tmpRoot, "co.tbrkr.herald_0.1.0_all.ipk");
    fs.writeFileSync(ipkPath, ipkBuf);

    stateFile = path.join(tmpRoot, "ssh-state.json");
    delayFile = path.join(tmpRoot, "ssh-delay.txt");
    fs.writeFileSync(stateFile, JSON.stringify({ sshCalls: [], sftpCalls: [], uploadedFiles: {} }));

    ({ sshBin, sftpBin } = createMockSshBinaries(binDir, {
      sessionToken: TEST_SESSION_TOKEN,
      stateFile,
      delayFile,
    }));

    // 1. Mock LG Developer Mode Key Server (:9991) serving AES-128-CBC encrypted RSA key.
    const { privateKey } = crypto.generateKeyPairSync("rsa", { modulusLength: 2048 });
    const encryptedPem = privateKey.export({
      type: "pkcs1",
      format: "pem",
      cipher: "aes-128-cbc",
      passphrase: TEST_PASSPHRASE,
    });
    keyServer = http.createServer((req, res) => {
      if (req.url === "/webos_rsa") {
        res.writeHead(200, { "Content-Type": "text/plain" });
        res.end(encryptedPem);
        return;
      }
      res.writeHead(404);
      res.end();
    });
    keyServerPort = await listenServer(keyServer);

    // 2. Mock TCP SSH banner servers for DevMode (:9922) and Homebrew Root (:22).
    devModeTcpServer = net.createServer((sock) => {
      sock.write("SSH-2.0-dropbear_2022.83\r\n");
      sock.end();
    });
    devModeSshPort = await listenServer(devModeTcpServer);

    rootTcpServer = net.createServer((sock) => {
      sock.write("SSH-2.0-OpenSSH_9.6\r\n");
      sock.end();
    });
    rootSshPort = await listenServer(rootTcpServer);

    // 3. Mock Herald webOS HTTPS Receiver (:7979/v1/info) with matching leaf cert_sha256.
    const certInfo = generateSelfSignedCert();
    heraldCertSha256 = certInfo.certSha256;
    heraldServer = https.createServer({ cert: certInfo.certPem, key: certInfo.keyPem }, (req, res) => {
      if (req.url === "/v1/info") {
        res.writeHead(200, { "Content-Type": "application/json" });
        res.end(
          JSON.stringify({
            app: "herald",
            edition: "webos",
            version: "0.1.0",
            id: "herald-webos-test",
            name: "Test LG OLED",
            cert_sha256: heraldCertSha256,
          }),
        );
        return;
      }
      res.writeHead(404);
      res.end();
    });
    heraldPort = await listenServer(heraldServer);

    // 4. Mock developer.lge.com Check/ResetDevModeSession.dev server.
    lgeStats = { checks: 0, resets: 0 };
    lgeServer = http.createServer((req, res) => {
      const parsed = new URL(req.url, "http://127.0.0.1");
      const token = parsed.searchParams.get("sessionToken");
      if (token !== TEST_SESSION_TOKEN) {
        res.writeHead(200, { "Content-Type": "application/json" });
        res.end(JSON.stringify({ result: "fail", errorCode: "401", errorMsg: "Session expired" }));
        return;
      }
      if (parsed.pathname === "/secure/CheckDevModeSession.dev") {
        lgeStats.checks += 1;
        res.writeHead(200, { "Content-Type": "application/json" });
        res.end(JSON.stringify({ result: "success", errorCode: "200", errorMsg: "999:58:40" }));
        return;
      }
      if (parsed.pathname === "/secure/ResetDevModeSession.dev") {
        lgeStats.resets += 1;
        res.writeHead(200, { "Content-Type": "application/json" });
        res.end(JSON.stringify({ result: "success", errorCode: "200", errorMsg: "GNL" }));
        return;
      }
      res.writeHead(404);
      res.end();
    });
    lgePort = await listenServer(lgeServer);

    // 5. Mock GitHub Release API + asset server.
    releaseServer = http.createServer((req, res) => {
      if (req.url === "/repos/iwinties/herald/releases?per_page=10&page=1") {
        res.writeHead(200, { "Content-Type": "application/json" });
        res.end(
          JSON.stringify([
            {
              tag_name: "v0.1.0",
              name: "Herald webOS 0.1.0",
              draft: false,
              prerelease: false,
              published_at: "2026-12-17T00:00:00Z",
              assets: [
                {
                  name: "co.tbrkr.herald_0.1.0_all.ipk",
                  size: ipkBuf.length,
                  browser_download_url: `http://127.0.0.1:${releasePort}/dl/co.tbrkr.herald_0.1.0_all.ipk`,
                },
                {
                  name: "co.tbrkr.herald_0.1.0_all.ipk.sha256",
                  size: 100,
                  browser_download_url: `http://127.0.0.1:${releasePort}/dl/co.tbrkr.herald_0.1.0_all.ipk.sha256`,
                },
              ],
            },
          ]),
        );
        return;
      }
      if (req.url === "/dl/co.tbrkr.herald_0.1.0_all.ipk") {
        res.writeHead(200, { "Content-Type": "application/octet-stream", "Content-Length": String(ipkBuf.length) });
        res.end(ipkBuf);
        return;
      }
      if (req.url === "/dl/co.tbrkr.herald_0.1.0_all.ipk.sha256") {
        res.writeHead(200, { "Content-Type": "text/plain" });
        res.end(`${ipkSha256}  co.tbrkr.herald_0.1.0_all.ipk\n`);
        return;
      }
      res.writeHead(404);
      res.end();
    });
    releasePort = await listenServer(releaseServer);
  });

  after(async () => {
    await Promise.all([
      closeServer(keyServer),
      closeServer(devModeTcpServer),
      closeServer(rootTcpServer),
      closeServer(heraldServer),
      closeServer(lgeServer),
      closeServer(releaseServer),
    ]);
    if (tmpRoot) {
      fs.rmSync(tmpRoot, { recursive: true, force: true });
    }
  });

  function buildTestWorkflow(dataDir) {
    const store = new TvProfileStore(dataDir);
    const sessionClient = new DevModeSessionClient({
      checkUrl: `http://127.0.0.1:${lgePort}/secure/CheckDevModeSession.dev`,
      resetUrl: `http://127.0.0.1:${lgePort}/secure/ResetDevModeSession.dev`,
      allowLoopbackHttp: true,
    });
    const scheduler = new DevModeRenewalScheduler({
      store,
      client: sessionClient,
      intervalMs: 86_400_000,
    });
    const releaseClient = new HeraldWebosReleaseClient({
      apiBaseUrl: `http://127.0.0.1:${releasePort}`,
      allowLoopbackHttp: true,
    });
    return new InstallerWorkflow({
      dataDir,
      store,
      sessionClient,
      scheduler,
      releaseClient,
      transportFactory: (opts) => new WebosSshTransport({ ...opts, sshBin, sftpBin }),
      probeOptions: {
        ssapHttpPort: null,
        ssapHttpsPort: null,
        keyServerPort,
        devModeSshPort,
        homebrewSshPort: rootSshPort,
        heraldPort,
      },
      heraldProbeRetryAttempts: 2,
      heraldProbeRetryDelayMs: 50,
      heraldProbeMaxTotalMs: 2000,
    });
  }

  function assertNoSecrets(serialized) {
    assert.equal(serialized.includes(TEST_PASSPHRASE), false, "Response leaked passphrase!");
    assert.equal(serialized.includes(TEST_SESSION_TOKEN), false, "Response leaked session token!");
    assert.equal(serialized.includes("-----BEGIN"), false, "Response leaked private key PEM!");
  }

  test("receiver verification requires matching version and edition even after a successful upload", async () => {
    const w = buildTestWorkflow(path.join(tmpRoot, "field-health"));
    const tv = "health";
    await w.enrollRootedTv({ host: "127.0.0.1", tvId: tv });
    const calls = [];
    let prior = { hook: "verified", elevated: true };
    let defer = false;
    w.transportFactory = () => ({
      checkReceiverRuntime: async () => calls.push("runtime"),
      inspectRootedSetup: async () => prior,
      installIpk: async () => { calls.push("install"); return { ok: true }; },
      elevateHeraldService: async () => { calls.push("elevate"); return { ok: true }; },
      installBootInitScript: async ({ expectedHook }) => {
        assert.equal(expectedHook, prior.hook);
        calls.push("boot");
        return defer ? { deferred: true, message: "Reboot TV" } : { ok: true };
      },
      launchApp: async () => calls.push("launch"),
      pingService: async () => { calls.push("ping"); return { permissionDenied: true }; },
    });
    const good = { ok: true, edition: "webos", version: "0.1.0" };
    let response = good;
    w.probeHeraldReceiverFn = async () => { calls.push("probe"); return response; };
    const opts = { tv, ipkPath };
    const updated = await w.update(opts);
    assert.equal(updated.receiverStatus, "verified");
    assert.deepEqual(calls, ["runtime", "install", "elevate", "boot", "launch", "probe"]);
    calls.length = 0;
    defer = true;
    const deferred = await w.update(opts);
    assert.match(deferred.attention, /Reboot/);
    assert.equal(deferred.ok, false);
    assert.ok(!calls.includes("launch"));
    prior = { hook: "custom", elevated: false };
    calls.length = 0;
    await assert.rejects(w.update(opts), { code: "UPDATE_BLOCKED" });
    assert.deepEqual(calls, ["runtime"]);
    calls.length = 0;
    await w.install({ ...opts, preserveSetup: "managed" });
    assert.ok(calls.includes("install") && !calls.includes("boot"), "wizard must leave custom hooks untouched");
    prior = { hook: null, elevated: false };
    for (response of [{ ...good, version: "0.0.9" }, { ...good, edition: "android" }, { ok: false }]) {
      calls.length = 0;
      const pending = await w.update({ ...opts, launch: false, automatic: { beforeInstall: async () => {} } });
      assert.equal(pending.installed, true);
      assert.equal(pending.ok, false);
      assert.equal(pending.receiverStatus, "pending");
      assert.equal(pending.herald.ok, false);
      assert.ok(pending.attention);
      assert.deepEqual(calls, ["runtime", "install", "ping", "probe", "probe"]);
    }
    response = good;
    calls.length = 0;
    assert.equal((await w.install({ ...opts, launch: false })).receiverStatus, "not_checked");
    assert.deepEqual(calls, ["runtime", "install"]);
    assert.equal((await w.install(opts)).receiverStatus, "verified");
    w._provisionBootstrap = async () => "/home/root/.herald-webos/bootstrap.accepted";
    const factory = w.transportFactory;
    w.transportFactory = () => ({ ...factory(), _runSsh: async () => ({ exitCode: 1 }) });
    await assert.rejects(w.install({ ...opts, bootstrap: true }), { code: "UPDATE_BLOCKED" });
    defer = false;
    const bootOnly = await w.install({ ...opts, installInitd: true });
    assert.equal(bootOnly.bootPersistenceEnabled, null);
    assert.match(bootOnly.attention, /without elevation/);
    const unconfirmed = await w.install({ ...opts, bootstrap: true, elevate: true });
    assert.equal(Object.hasOwn(unconfirmed, "bootstrapSecret"), false);
    assert.match(unconfirmed.attention, /confirm bootstrap/);
  });

  test("bootstrap selection recognizes root HOME aliases and rejects conflicting data and leaf symlinks", async () => {
    const base = fs.mkdtempSync(path.join(tmpRoot, "home-selection-"));
    const w = buildTestWorkflow(path.join(base, "installer"));
    const root = path.join(base, "root");
    const alias = path.join(base, "alias");
    const data = path.join(root, ".herald-webos");
    const media = path.join(base, "internal", "co.tbrkr.herald");
    const tvMedia = "/media/internal/co.tbrkr.herald";
    const physical = path.join(base, "physical");
    fs.mkdirSync(physical);
    fs.symlinkSync(physical, path.dirname(media));
    fs.mkdirSync(data, { recursive: true });
    fs.writeFileSync(path.join(data, "auth.json"), "{}");
    fs.symlinkSync(root, alias);
    async function prepare(home, uid = 0) {
      return w._provisionBootstrap({
        async _runSsh(cmd) {
          const script = cmd.replaceAll("/home/root", root).replaceAll(tvMedia, media)
            .replace("$(id -u)", String(uid));
          const run = spawnSync("sh", ["-c", script], { env: { ...process.env, HOME: home }, encoding: "utf8" });
          return { exitCode: run.status, stdout: run.stdout.replace(media, tvMedia), stderr: run.stderr };
        },
        async uploadFile(src, folder, name) {
          assert.ok(folder === data || folder === tvMedia);
          fs.copyFileSync(src, path.join(folder === tvMedia ? media : data, name));
        },
      }, { manifestJson: "{}" }, () => {});
    }
    for (const home of [alias, "/", ""]) {
      assert.equal(await prepare(home), path.join(data, "bootstrap.accepted"));
    }
    await assert.rejects(prepare("/", 1000), { code: "BOOTSTRAP_FAILED" });
    fs.mkdirSync(media);
    fs.writeFileSync(path.join(media, "settings.json"), "{}");
    await assert.rejects(prepare(alias), { code: "BOOTSTRAP_FAILED" });
    fs.unlinkSync(path.join(data, "auth.json"));
    assert.equal(await prepare(alias), tvMedia + "/bootstrap.accepted");
    assert.equal(fs.readFileSync(path.join(media, "bootstrap.json"), "utf8"), "{}");
    fs.unlinkSync(path.join(media, "settings.json"));
    fs.unlinkSync(alias);
    fs.mkdirSync(alias);
    fs.symlinkSync(data, path.join(alias, ".herald-webos"));
    await assert.rejects(prepare(alias), { code: "BOOTSTRAP_FAILED" });
  });

  test("Store preview requires an explicit profile and never runs service-only steps", async () => {
    const w = buildTestWorkflow(path.join(tmpRoot, "store-preview"));
    const tv = "preview";
    await w.enrollRootedTv({ host: "127.0.0.1", tvId: tv });
    const file = path.join(tmpRoot, "store.ipk");
    fs.writeFileSync(file, createSyntheticOverlayIpk("0.1.0", true).ipkBuf);
    const calls = [];
    w.transportFactory = () => ({
      checkReceiverRuntime: async ({ requireNode }) => { assert.equal(requireNode, false); calls.push("storage"); },
      inspectRootedSetup: async () => ({ hook: null, elevated: false }),
      installIpk: async () => { calls.push("install"); return { ok: true }; },
      launchApp: async () => calls.push("launch"),
    });
    w.probeHeraldReceiverFn = () => assert.fail("Store preview has no receiver");
    const opts = { tv, ipkPath: file, profile: "store" };
    for (const invalid of [{ profile: "overlay" }, { installInitd: true }, { elevate: true }, { bootstrap: true }, { ipkPath: null }]) {
      await assert.rejects(w.install({ ...opts, ...invalid }), { code: "INVALID_PROFILE" });
    }
    assert.deepEqual(calls, []);
    const result = await w.install(opts);
    assert.deepEqual(calls, ["storage", "install", "launch"]);
    assert.equal(result.receiverStatus, "not_applicable");
    assert.equal(result.herald, null);
    assert.equal(w.store.hasUpdateChoice(tv), true);
    assert.equal(w.store.readUpdateSettings(tv), null);
  });

  test("rooted removal clears updates only after success and never removes an unknown hook", async () => {
    const w = buildTestWorkflow(path.join(tmpRoot, "uninstall-cleanup"));
    const tv = "uninstall-test";
    await w.enrollRootedTv({ host: "127.0.0.1", tvId: tv });
    const removed = [];
    let hook = "verified";
    let fail = true;
    w.transportFactory = () => ({
      inspectRootedSetup: async () => ({ hook }),
      uninstallApp: async () => {
        if (fail) throw new Error("remove declined");
        return { ok: true };
      },
      removeBootInitScript: async digest => removed.push(digest),
    });
    await assert.rejects(w.uninstall({ tv }), /declined/);
    assert.equal(w.store.hasUpdateChoice(tv), false);
    fail = false;
    assert.equal((await w.uninstall({ tv })).ok, true);
    assert.equal(w.store.hasUpdateChoice(tv), true);
    assert.deepEqual(removed, ["verified"]);
    hook = "custom";
    assert.match((await w.uninstall({ tv })).attention, /untouched/);
    assert.deepEqual(removed, ["verified"]);
  });

  test("new and existing verified TVs default on and remember opt-out across restarts", async () => {
    const w = buildTestWorkflow(path.join(tmpRoot, "automatic-existing"));
    const tv = "existing-tv";
    await w.enrollRootedTv({ host: "127.0.0.1", tvId: tv, sshPort: rootSshPort, authMode: "root_none" });
    const server = new WebWizardServer({ workflow: w, port: 0 });
    let now = Date.now(), available = false, installed = false, probes = 0;
    const updates = server.updates;
    updates.now = () => now;
    w.transportFactory = () => ({
      checkReceiverRuntime: async () => "v12.21.0",
      inspectRootedSetup: async () => ({ hook: null, elevated: false }),
      listApps: async () => {
        probes++;
        if (!available) throw new Error("Offline");
        return { ok: true, apps: installed ? [{ id: "co.tbrkr.herald", version: "0.1.0" }] : [] };
      },
      installIpk: async (file, appId) => { installed = true; return { ok: true, appId }; },
    });
    await updates.discover();
    assert.equal(probes, 0, "No automatic connection without a saved host key");
    fs.writeFileSync(w.store.getKnownHostsPath(tv), "paired TV", { mode: 0o600 });
    now += 3600000;
    await updates.discover();
    assert.equal(probes, 1);
    available = true;
    await updates.discover();
    assert.equal(probes, 1, "hourly retry");
    now += 3600000;
    await updates.discover();
    assert.deepEqual(updates.list(), [], "No first install");
    installed = true;
    now += 3600000;
    await updates.runDue();
    assert.equal(updates.list()[0].status, "current", "Automatic migration without browser");
    await updates.configure(tv, false);
    const restart = new WebWizardServer({ workflow: w, port: 0 }).updates;
    await restart.runDue();
    assert.deepEqual(restart.list(), []);
    assert.equal(restart.disabled()[0].tv, tv);
    await restart.configure(tv, true);
    assert.equal(restart.list().length, 1);
    assert.deepEqual(restart.disabled(), []);
    await w.resetHostKey({ tv });
    fs.writeFileSync(w.store.getKnownHostsPath(tv), "replacement", { mode: 0o600 });
    await new WebWizardServer({ workflow: w, port: 0 }).updates.runDue();
    assert.deepEqual(restart.list(), [], "Host-key reset requires an explicit re-enable");
  });

  test("an opt-out during automatic eligibility checks wins over enrollment", async () => {
    const w = buildTestWorkflow(path.join(tmpRoot, "disable-during-enrollment"));
    const tv = "existing-tv";
    await w.enrollRootedTv({ host: "127.0.0.1", tvId: tv, sshPort: rootSshPort, authMode: "root_none" });
    fs.writeFileSync(w.store.getKnownHostsPath(tv), "verified key", { mode: 0o600 });
    const { updates } = new WebWizardServer({ workflow: w, port: 0 });
    w.transportFactory = () => ({
      checkReceiverRuntime: async () => "v12.21.0",
      inspectRootedSetup: async () => ({ hook: null, elevated: false }),
      listApps: async () => {
        await updates.configure(tv, false);
        return { ok: true, apps: [{ id: "co.tbrkr.herald", version: "0.1.0" }] };
      },
    });
    await updates.discover();
    assert.equal(updates.disabled()[0].tv, tv);
    assert.deepEqual(updates.list(), []);
  });

  test("a verified official wizard install enables updates even after the browser closes", async () => {
    const w = buildTestWorkflow(path.join(tmpRoot, "automatic-install"));
    const tv = "new-tv";
    await w.enrollRootedTv({ host: "127.0.0.1", tvId: tv, sshPort: rootSshPort, authMode: "root_none" });
    fs.writeFileSync(w.store.getKnownHostsPath(tv), "verified key", { mode: 0o600 });
    w.transportFactory = () => ({
      checkReceiverRuntime: async () => "v12.21.0",
      inspectRootedSetup: async () => ({ hook: null, elevated: false }),
      listApps: async () => ({ ok: true, apps: [{ id: "co.tbrkr.herald", version: "0.1.0" }] }),
      installIpk: async (file, appId) => ({ ok: true, appId }),
    });
    const server = new WebWizardServer({ workflow: w, port: 0 });
    const { port } = await server.start();
    async function install(options = {}) {
      const res = await httpRequestRaw(port, {
        path: "/api/install", method: "POST", body: JSON.stringify({ tv, launch: false, ...options }),
        headers: { "Content-Type": "application/json", "X-Herald-Wizard": "1" }
      });
      assert.equal(res.status, 202, res.text);
      for (let i = 0; i < 100; i++) {
        const done = await httpRequestRaw(port, { path: "/api/jobs/" + res.json.jobId, method: "GET" });
        const job = done.json.job;
        assert.notEqual(job.status, "failed", job.error);
        if (job.status === "done") return job.result.updateStatus;
        await new Promise(r => setTimeout(r, 30));
      }
      assert.fail("Timed out waiting for wizard install");
    }
    try {
      assert.equal(await install(), "enabled");
      assert.equal(server.updates.list().length, 1);
      assert.equal(await install({ autoUpdates: false }), "off");
      assert.equal(await install({ autoUpdates: true }), "off", "Saved opt-out wins");
      await server.updates.configure(tv, true);
      assert.equal(server.updates.list().length, 1);
      await server.updates.discover();
      assert.equal(server.updates.list().length, 1);
    } finally { await server.close(); }
  });

  test("daily automatic updates require verified identity and a newer overlay", async () => {
    const w = buildTestWorkflow(path.join(tmpRoot, "updates-test"));
    const tv = "paired-tv";
    await w.enrollRootedTv({ host: "127.0.0.1", tvId: tv, sshPort: rootSshPort, authMode: "root_none" });
    const pinFile = w.store.getKnownHostsPath(tv);
    const initial = new WebWizardServer({ workflow: w, port: 0 });
    const { port } = await initial.start();
    const toggle = (enabled, withHeader = true) => httpRequestRaw(port, {
      path: "/api/auto-updates", method: "POST", body: JSON.stringify({ tv, enabled }),
      headers: { "Content-Type": "application/json", ...(withHeader ? { "X-Herald-Wizard": "1" } : {}) },
    });
    let version = null;
    let offline = false;
    let installs = 0;
    let revoke = false;
    w.transportFactory = () => ({
      checkReceiverRuntime: async () => "v12.21.0",
      inspectRootedSetup: async () => ({ hook: null, elevated: false }),
      listApps: async () => {
        if (offline) throw new Error("Offline");
        if (revoke && w.activeTvLocks.size) await w.store.writeUpdateSettings(tv, null);
        return { ok: true, apps: version ? [{ id: "co.tbrkr.herald", version }] : [] };
      },
      installIpk: async (file, appId) => {
        assert.equal(appId, "co.tbrkr.herald");
        assert.deepEqual(fs.readFileSync(file), ipkBuf);
        installs++;
        return { ok: true, appId };
      },
    });
    try {
      assert.deepEqual(initial.updates.list(), []);
      assert.equal((await toggle(true, false)).status, 403);
      assert.equal((await toggle(true)).status, 409);
      fs.writeFileSync(pinFile, "existing host key", { mode: 0o600 });
      assert.equal((await toggle(true)).status, 409, "no first install");
      version = "0.0.12";
      const res = await toggle(true);
      assert.equal(res.status, 200, res.text);
      assert.ok(!res.text.includes("pin") && !res.text.includes("consent"));
      let time = Date.now() + 60_000;
      const updates = new WebWizardServer({ workflow: w, port: 0 }).updates;
      updates.now = () => time;
      assert.equal(updates.list()[0].status, "scheduled");
      offline = true;
      await updates.runDue();
      assert.equal(updates.list()[0].status, "retry");
      offline = false;
      await updates.runDue();
      assert.equal(installs, 0);
      time = updates.list()[0].nextCheck;
      fs.writeFileSync(pinFile, "different TV");
      await updates.runDue();
      assert.equal(updates.list()[0].status, "attention");
      assert.equal(installs, 0);
      fs.writeFileSync(pinFile, "existing host key");
      time = updates.list()[0].nextCheck;
      const fetch = w.releaseClient.fetchLatestRelease.bind(w.releaseClient);
      w.releaseClient.fetchLatestRelease = async options => ({ ...await fetch(options), prerelease: true });
      await Promise.all([updates.runDue(), updates.runDue()]);
      assert.equal(updates.list()[0].status, "updated");
      assert.equal(installs, 1);
      assert.equal(updates.list()[0].nextCheck, time + 86_400_000);
      time += 86_400_000;
      await updates.runDue();
      assert.equal(updates.list()[0].status, "current");
      assert.equal(installs, 1, "no repeated installs on a stale version");
      version = "0.11.0";
      time += 86_400_000;
      await updates.runDue();
      assert.equal(installs, 1, "no downgrade");
      offline = true;
      assert.equal((await toggle(false)).status, 200);
      assert.deepEqual(updates.list(), []);
      offline = false;
      version = "0.0.12";
      assert.equal((await toggle(true)).status, 200);
      w.releaseClient.fetchLatestRelease = async options => ({ ...await fetch(options), sha256Url: null });
      await updates.runDue();
      assert.equal(updates.list()[0].status, "attention");
      assert.equal(installs, 1, "unsigned metadata is skipped");
      time += 86_400_000;
      w.releaseClient.fetchLatestRelease = async options => {
        const release = await fetch(options);
        const assetName = "co.tbrkr.herald_0.1.1_all.ipk";
        return { ...release, assetName, sha256AssetName: assetName + ".sha256" };
      };
      await updates.runDue();
      assert.equal(updates.list()[0].status, "attention", "IPK manifest must agree with advertised version");
      assert.equal(installs, 1);
      time += 86_400_000;
      w.releaseClient.fetchLatestRelease = fetch;
      revoke = true;
      await updates.runDue();
      assert.equal(installs, 1, "revocation during preflight cancels the install");
      assert.deepEqual(updates.list(), []);
    } finally { await initial.close(); }
  });

  test("an update waits while Herald shows something, for at most 24 hours", async () => {
    const w = buildTestWorkflow(path.join(tmpRoot, "auto-busy"));
    const tv = "busy-tv", minute = 60_000, day = 86_400_000;
    await w.enrollRootedTv({ host: "127.0.0.1", tvId: tv, sshPort: rootSshPort, authMode: "root_none" });
    fs.writeFileSync(w.store.getKnownHostsPath(tv), "paired TV", { mode: 0o600 });
    let installs = 0, installed = "0.0.12", answers = [];
    w.transportFactory = () => ({
      checkReceiverRuntime: async () => "v12.21.0",
      inspectRootedSetup: async () => ({ hook: null, elevated: false }),
      listApps: async () => ({ ok: true, apps: [{ id: HERALD_APP_ID, version: installed }] }),
      installIpk: async (file, appId) => { installs++; return { ok: true, appId }; },
    });
    // One answer for each question, the last one stays.
    w.probeHeraldReceiverFn = async () => answers.length > 1 ? answers.shift() : answers[0];
    const showing = { ok: true, edition: "webos", version: installed, busy: true };
    const idle = { ...showing, busy: false };
    const updates = new WebWizardServer({ workflow: w, port: 0 }).updates;
    let time = Date.now() + minute;
    updates.now = () => time;
    const enroll = async () => {
      installs = 0;
      await updates.configure(tv, false);
      await updates.configure(tv, true);
      await w.store.writeUpdateSettings(tv, { ...w.store.readUpdateSettings(tv), nextCheck: 0 });
    };
    const run = async (...probes) => { answers = probes; await updates.sweep(); return updates.list()[0]; };

    await enroll();
    const start = time;
    let row = await run(showing);
    assert.deepEqual([row.status, row.nextCheck - time, installs], ["waiting", 10 * minute, 0]);
    time += 5 * minute;
    await run(idle);
    assert.equal(installs, 0, "not before the next look");
    time = start + 10 * minute;
    row = await run(idle, showing);
    assert.deepEqual([row.status, installs], ["waiting", 0], "a card that opens during the download still counts");
    time = start + day - minute;
    assert.equal((await run(showing)).status, "waiting");
    assert.equal(w.store.readUpdateSettings(tv).waitingSince, start, "the 24 hours run from the first wait");
    time = start + day + 10 * minute;
    await run(showing);
    assert.equal(installs, 1, "a page that never closes can't hold an update");
    assert.equal(w.store.readUpdateSettings(tv).waitingSince, undefined);

    for (const [answer, note] of [
      [idle, "idle"], [{ ...showing, busy: undefined }, "an older TV app says nothing"],
      [{ ok: false, error: "ECONNREFUSED" }, "Herald isn't running"],
    ]) {
      await enroll();
      await run(answer);
      assert.equal(installs, 1, note);
    }

    // A pending verification survives the wait.
    await enroll();
    await w.store.writeUpdateSettings(tv, { ...w.store.readUpdateSettings(tv), status: "pending" });
    await run(showing);
    assert.equal(w.store.readUpdateSettings(tv).verifyPending, true);
  });

  test("blocked updates need attention even while receiver verification is pending", async () => {
    const w = buildTestWorkflow(path.join(tmpRoot, "auto-blocked"));
    const tv = "blocked";
    await w.enrollRootedTv({ host: "127.0.0.1", tvId: tv });
    fs.writeFileSync(w.store.getKnownHostsPath(tv), "paired TV", { mode: 0o600 });
    w.transportFactory = () => ({
      inspectRootedSetup: async () => ({ hook: null, elevated: false }),
      listApps: async () => ({ ok: true, apps: [{ id: HERALD_APP_ID, version: "0.1.0" }] }),
    });
    const updates = new WebWizardServer({ workflow: w, port: 0 }).updates;
    await updates.configure(tv, true);
    const saved = w.store.readUpdateSettings(tv);
    const pending = { ...saved, status: "pending", nextCheck: 0 };
    await w.store.writeUpdateSettings(tv, pending);
    fs.writeFileSync(w.store.getKnownHostsPath(tv), "different TV");
    await updates.runDue();
    assert.equal(updates.list()[0].status, "attention");
    fs.writeFileSync(w.store.getKnownHostsPath(tv), "paired TV");
    const retryAt = updates.list()[0].nextCheck;
    updates.now = () => retryAt;
    let probes = 0;
    w.probeHeraldReceiverFn = async () => { probes++; return { ok: false }; };
    await updates.runDue();
    assert.ok(probes > 0, "restored access must reach HTTPS verification");
    assert.equal(updates.list()[0].status, "pending", "restored SSH access still requires HTTPS verification");
    for (const [code, status] of [
      ["UNSUPPORTED_RUNTIME", "attention"], ["INVALID_PROFILE", "attention"],
      ["HOST_KEY_MISMATCH", "attention"], ["AUTH_FAILED", "attention"], ["DEVMODE_PERMISSION_DENIED", "attention"],
      ["LEGACY_SSH_NEGOTIATION_FAILED", "attention"], ["CONNECTION_TIMEOUT", "pending"],
    ]) {
      await w.store.writeUpdateSettings(tv, pending);
      updates.check = async () => { throw Object.assign(new Error("check failed"), { code }); };
      await updates.runDue();
      assert.equal(updates.list()[0].status, status, code);
    }
  });

  test("current rooted TV stages only an older managed hook, respecting host, version and opt-out changes", async () => {
    const w = buildTestWorkflow(path.join(tmpRoot, "hook-refresh"));
    const tv = "boot-tv";
    await w.enrollRootedTv({ host: "127.0.0.1", tvId: tv });
    const hosts = w.store.getKnownHostsPath(tv);
    fs.writeFileSync(hosts, "paired TV", { mode: 0o600 });
    const updates = new WebWizardServer({ workflow: w, port: 0 }).updates;
    const legacy = "a3aab4513cae34b11a9757e6f2cfb2f9ab06f5afc904ddc028e4858a7a227943";
    const current = crypto.createHash("sha256").update(INITD_HERALD_RECEIVER_SCRIPT).digest("hex");
    let hook = legacy, staged = 0, mode = "", version = "0.2.0";
    const assetName = "co.tbrkr.herald_0.2.0_all.ipk";
    w.releaseClient.fetchLatestRelease = async () => ({ assetName, sha256Url: "fixture", sha256AssetName: assetName + ".sha256" });
    w.transportFactory = () => ({
      listApps: async () => ({ ok: true, apps: [{ id: HERALD_APP_ID, version }] }),
      inspectRootedSetup: async () => ({ hook, elevated: true }),
      checkReceiverRuntime: async () => "v12.21.0",
      installBootInitScript: async opts => {
        assert.equal(opts.expectedHook, legacy);
        assert.ok(opts.stageOnly);
        assert.equal(w.activeTvLocks.size, 1);
        if (mode === "disable") await updates.configure(tv, false);
        if (mode === "replace") fs.writeFileSync(hosts, "new host");
        if (mode === "downgrade") version = "0.1.3";
        await opts.beforeReplace();
        staged++;
        hook = current;
        return { ok: true, staged: true };
      },
    });
    await updates.configure(tv, true);
    const sweep = async () => {
      const when = updates.list()[0].nextCheck;
      updates.now = () => when;
      await updates.runDue();
      assert.equal(w.activeTvLocks.size, 0);
      return updates.list()[0]?.status;
    };
    assert.equal(await sweep(), "boot_staged");
    assert.equal(staged, 1);
    assert.equal(await sweep(), "current");
    for (hook of [null, "custom", "a".repeat(64)]) await sweep();
    assert.equal(staged, 1);
    hook = legacy;
    await w.store.writeUpdateSettings(tv, { ...w.store.readUpdateSettings(tv), status: "pending" });
    let probedPort;
    await w.store.upsertTv(tv, { heraldPort: 8765 });
    w._probeHeraldWithRetry = async (_host, _emit, _version, port) => { probedPort = port; return { ok: false }; };
    assert.equal(await sweep(), "boot_staged");
    assert.equal(probedPort, 8765);
    assert.equal(w.store.readUpdateSettings(tv).verifyPending, true);
    assert.equal(await sweep(), "boot_staged");
    w._probeHeraldWithRetry = async () => ({ ok: true });
    assert.equal(await sweep(), "current");
    assert.equal(w.store.readUpdateSettings(tv).verifyPending, false);
    hook = legacy;
    mode = "downgrade";
    assert.equal(await sweep(), "attention");
    version = "0.2.0";
    mode = "replace";
    assert.equal(await sweep(), "attention");
    fs.writeFileSync(hosts, "paired TV");
    mode = "disable";
    assert.equal(await sweep(), undefined);
    assert.equal(staged, 2);
    assert.equal(updates.disabled()[0].tv, tv);
  });

  test("pending updates accept a newer manual install only after matching HTTPS verification", async () => {
    const w = buildTestWorkflow(path.join(tmpRoot, "manual-recovery"));
    const tv = "manual-recovery";
    await w.enrollRootedTv({ host: "127.0.0.1", tvId: tv });
    fs.writeFileSync(w.store.getKnownHostsPath(tv), "paired TV", { mode: 0o600 });
    let version = "0.1.3";
    let running = version;
    w.transportFactory = () => ({
      inspectRootedSetup: async () => ({ hook: null, elevated: false }),
      listApps: async () => ({ ok: true, apps: [{ id: HERALD_APP_ID, version }] }),
    });
    w.probeHeraldReceiverFn = async () => ({ ok: true, edition: "webos", version: running });
    w.releaseClient.fetchLatestRelease = async () => {
      const assetName = "co.tbrkr.herald_" + version + "_all.ipk";
      return { assetName, sha256AssetName: assetName + ".sha256", sha256Url: "fixture" };
    };
    const updates = new WebWizardServer({ workflow: w, port: 0 }).updates;
    await updates.configure(tv, true);
    const saved = w.store.readUpdateSettings(tv);
    await w.store.writeUpdateSettings(tv, { ...saved, status: "pending" });
    const check = async (expectedStatus, expectedVersion) => {
      const when = updates.list()[0].nextCheck;
      updates.now = () => when;
      await updates.runDue();
      const record = w.store.readUpdateSettings(tv);
      assert.equal(record.status, expectedStatus);
      assert.equal(record.version, expectedVersion);
      assert.equal(record.consent, saved.consent);
    };
    version = running = "0.1.2";
    await check("pending", "0.1.3");
    version = "0.1.4";
    await check("pending", "0.1.3");
    running = version;
    await check("current", version);
  });

  test("a package-only automatic update stays pending until verified and a failed repair stays paused", async () => {
    const w = buildTestWorkflow(path.join(tmpRoot, "auto-recovery"));
    const tv = "recovery";
    await w.enrollRootedTv({ host: "127.0.0.1", tvId: tv });
    fs.writeFileSync(w.store.getKnownHostsPath(tv), "paired TV", { mode: 0o600 });
    let version = "0.0.9", installs = 0, fail = false;
    w.transportFactory = () => ({
      listApps: async () => ({ ok: true, apps: [{ id: HERALD_APP_ID, version }] }),
      checkReceiverRuntime: async () => "v12.21.0",
      inspectRootedSetup: async () => ({ hook: null, elevated: fail }),
      installIpk: async () => { installs++; version = "0.1.0"; return { ok: true }; },
      elevateHeraldService: async () => { throw new Error("missing descriptor"); },
    });
    const updates = new WebWizardServer({ workflow: w, port: 0 }).updates;
    w.probeHeraldReceiverFn = async () => ({ ok: false });
    await updates.configure(tv, true);
    await updates.runDue();
    assert.equal(updates.list()[0].status, "pending");
    const next = async () => {
      const when = updates.list()[0].nextCheck;
      updates.now = () => when;
      await updates.runDue();
    };
    await next();
    assert.equal(updates.list()[0].status, "pending");
    w.probeHeraldReceiverFn = async () => ({ ok: true, version, edition: "webos" });
    await next();
    assert.equal(updates.list()[0].status, "current");
    assert.equal(installs, 1);
    await updates.configure(tv, false);
    version = "0.0.9";
    fail = true;
    await updates.configure(tv, true);
    await next();
    await next();
    assert.equal(installs, 2);
    assert.equal(updates.list()[0].status, "repair");
    const target = w.resolveTvTarget({ tv });
    const opts = { autoUpdates: true, source: "release", repo: "iwinties/herald" };
    const result = { install: { ok: true }, receiverStatus: "verified",
      package: { id: HERALD_APP_ID, profileKind: "overlay", version } };
    assert.equal(await updates.afterInstall(target, opts, result), "repair");
    assert.equal(await updates.afterInstall(target, { ...opts, repo: "Iwinties/Herald" }, result), "repair");
    assert.equal(updates.list()[0].status, "repair");
    await updates.configure(tv, false);
    await updates.configure(tv, true);
    assert.equal(await updates.afterInstall(target, opts, result), "enabled");
  });

  test("Developer Mode recovers only a verified installed receiver after late boot", async () => {
    const w = buildTestWorkflow(path.join(tmpRoot, "dev-recovery"));
    const tv = "dev-recovery";
    const version = "0.2.0";
    const app = { id: "co.tbrkr.herald", version };
    await w.pairKey({ tvId: tv, host: "127.0.0.1", keyServerPort, sshPort: devModeSshPort,
      passphrase: TEST_PASSPHRASE, heraldPort: 8989 });
    const hostFile = w.store.getKnownHostsPath(tv);
    fs.writeFileSync(hostFile, "paired TV", { mode: 0o600 });
    await w.store.saveDevModeSession(tv, { lastStatus: "ok", remainSeconds: 600 });
    const updates = new WebWizardServer({ workflow: w, port: 0 }).updates;
    let now = Date.now(), ready = false, online = false, revoke = false, wake = false;
    let pings = 0, checks = 0, launches = 0, apps = [app], offlineError = "ECONNREFUSED";
    const ports = [], services = [];
    updates.now = () => now;
    updates.probePort = async () => ({open: ready});
    w.probeHeraldReceiverFn = async (_, {port}) => {
      ports.push(port);
      return online ? {ok:true, edition:"webos", version} : {ok:false, error:offlineError};
    };
    w.transportFactory = () => ({
      listApps: async () => {
        checks++;
        if (revoke) await updates.configure(tv, false);
        return {ok:true, apps};
      },
      pingService: async id => {
        services.push(id);
        pings++;
        online = wake;
        return {ok:false, permissionDenied:true};
      },
      launchApp: async () => { launches++; },
    });
    await updates.configure(tv, true);
    const record = w.store.readUpdateSettings(tv);
    await w.store.writeUpdateSettings(tv, {...record, nextCheck: now + 86400000}, record);
    await updates.runDue();
    assert.equal(updates.list()[0].recovery, "waiting");
    assert.equal(checks, 1);
    ready = true;
    offlineError = "CERT_SHA256_MISMATCH";
    await updates.runDue();
    assert.equal(pings, 0);
    offlineError = "ECONNREFUSED";
    wake = true;
    await Promise.all([updates.runDue(), updates.runDue()]);
    assert.equal(updates.list()[0].recovery, "recovered");
    assert.deepEqual(services, ["co.tbrkr.herald.service"]);
    assert.ok(ports.length && ports.every(port => port === 8989));
    await updates.runDue();
    assert.equal(updates.list()[0].recovery, "online");
    assert.equal(pings, 1);
    online = wake = false;
    for (const wait of [60, 60, 60, 120]) {
      now += wait * 1000;
      await updates.runDue();
      assert.equal(updates.list()[0].recovery, "retry");
    }
    assert.equal(pings, 5);
    now += 180000;
    await updates.runDue();
    assert.equal(pings, 5, "the fourth wait lasts four minutes");
    now += 60000;
    await updates.runDue();
    assert.equal(pings, 6);
    assert.equal(updates.list()[0].recovery, "cooldown");
    now += 60000;
    await updates.runDue();
    assert.equal(pings, 6);
    now += 1800000;
    apps = [];
    await updates.runDue();
    assert.equal(pings, 6, "never reinstall or wake an absent app");
    apps = [app];
    now += 60000;
    fs.writeFileSync(hostFile, "different TV");
    await updates.runDue();
    assert.equal(pings, 6);
    fs.writeFileSync(hostFile, "paired TV");
    revoke = true;
    await updates.runDue();
    assert.deepEqual(updates.list(), []);
    assert.equal(pings, 6, "check consent again after SSH");
    assert.equal(launches, 0, "a receiver older than 0.2.5 would open Settings");
    assert.equal(w.activeTvLocks.size, 0);
    await updates.stop();
  });

  test("Developer Mode falls back to a quiet app launch and gives each TV start a fresh budget", async () => {
    const w = buildTestWorkflow(path.join(tmpRoot, "dev-quiet-wake"));
    const tv = "dev-quiet-wake";
    const version = "0.2.5";
    await w.pairKey({ tvId: tv, host: "127.0.0.1", keyServerPort, sshPort: devModeSshPort,
      passphrase: TEST_PASSPHRASE });
    fs.writeFileSync(w.store.getKnownHostsPath(tv), "paired TV", { mode: 0o600 });
    await w.store.saveDevModeSession(tv, { lastStatus: "ok", remainSeconds: 600 });
    const updates = new WebWizardServer({ workflow: w, port: 0 }).updates;
    let now = Date.now(), ready = true, online = false, startsOnLaunch = true, denyLaunch = false;
    const order = [], launches = [];
    updates.now = () => now;
    updates.probePort = async () => ({open: ready});
    w.probeHeraldReceiverFn = async () => online ? {ok:true, edition:"webos", version} : {ok:false, error:"ECONNREFUSED"};
    w._probeHeraldWithRetry = async () => online ? {ok:true} : {ok:false};
    w.transportFactory = () => ({
      listApps: async () => ({ok:true, apps:[{ id: "co.tbrkr.herald", version }]}),
      pingService: async () => { order.push("ping"); return {ok:false, permissionDenied:true}; },
      launchApp: async (id, options) => {
        order.push("launch");
        launches.push([id, options]);
        if (denyLaunch) throw Object.assign(new Error("launch failed"), {code:"LAUNCH_FAILED"});
        online = startsOnLaunch;
      },
    });
    await updates.configure(tv, true);
    const record = w.store.readUpdateSettings(tv);
    await w.store.writeUpdateSettings(tv, {...record, nextCheck: now + 86400000}, record);
    await updates.runDue();
    assert.equal(updates.list()[0].recovery, "recovered");
    assert.deepEqual(order, ["ping", "launch"], "the service ping always comes first");
    assert.deepEqual(launches, [["co.tbrkr.herald", {params:{wake:true}}]]);

    online = startsOnLaunch = false;
    denyLaunch = true;
    for (const wait of [60, 60, 60, 120, 240]) {
      now += wait * 1000;
      await updates.runDue();
    }
    assert.equal(updates.list()[0].recovery, "cooldown");
    assert.equal(launches.length, 6);
    now += 60000;
    await updates.runDue();
    assert.equal(launches.length, 6, "the cooldown holds while the TV stays up");
    ready = false;
    now += 60000;
    await updates.runDue();
    assert.equal(updates.list()[0].recovery, "waiting");
    ready = true;
    denyLaunch = false;
    startsOnLaunch = true;
    now += 60000;
    await updates.runDue();
    assert.equal(updates.list()[0].recovery, "recovered", "a restarted TV does not wait out the cooldown");
    assert.equal(launches.length, 7);
    assert.equal(w.activeTvLocks.size, 0);
    await updates.stop();
  });

  test("wizard persists pauses or a pending official upgrade before a failed launch", async () => {
    for (const tv of ["paused-upload", "paused-official", "pending-official", "expired-official"]) {
      const upload = tv === "paused-upload";
      const expired = tv === "expired-official";
      const managed = tv === "pending-official" || expired;
      const w = buildTestWorkflow(path.join(tmpRoot, tv));
      await w.pairKey({ tvId:tv, host:"127.0.0.1", keyServerPort, sshPort:devModeSshPort,
        passphrase:TEST_PASSPHRASE });
      fs.writeFileSync(w.store.getKnownHostsPath(tv), "paired TV", {mode:0o600});
      await w.store.saveDevModeSession(tv, {lastStatus:"ok", remainSeconds:600});
      let pings = 0, installed = false, recordedAtLaunch = false;
      w.transportFactory = () => ({
        checkReceiverRuntime: async () => "v12.21.0",
        listApps: async () => ({ok:true, apps:installed || !upload ? [{id:HERALD_APP_ID, version:installed ? "0.1.0" : "0.0.9"}] : []}),
        installIpk: async (_, appId) => { installed = true; return {ok:true, appId}; },
        launchApp: async () => {
          const choice = w.store.readUpdateSettings(tv);
          recordedAtLaunch = w.activeTvLocks.size === 1 && w.store.hasUpdateChoice(tv) &&
            (managed ? choice?.status === "pending" && choice.version === "0.1.0" : !choice);
          throw Object.assign(new Error("launch failed"), {code:"LAUNCH_FAILED"});
        },
        pingService: async () => { pings++; },
      });
      const server = new WebWizardServer({workflow:w, port:0});
      if (!upload) await server.updates.configure(tv, true);
      if (expired) await w.store.saveDevModeSession(tv, {lastStatus:"expired", remainSeconds:0});
      const {port} = await server.start();
      try {
        const res = await httpRequestRaw(port, {
          method:"POST", path:upload ? `/api/install?tv=${tv}&sha256=${ipkSha256}` : "/api/install",
          headers:{"X-Herald-Wizard":"1", "Content-Type":upload ? "application/octet-stream" : "application/json"},
          body:upload ? ipkBuf : JSON.stringify({tv, autoUpdates:managed})
        });
        assert.equal(res.status, 202, res.text);
        let job;
        for (let n=0; n<100; n++) {
          job = (await httpRequestRaw(port, {path:"/api/jobs/" + res.json.jobId, method:"GET"})).json.job;
          if (job.status === "failed" || job.status === "done") break;
          await new Promise(resolve => setTimeout(resolve, 30));
        }
        assert.equal(job.errorCode, "LAUNCH_FAILED", job.error);
        assert.ok(recordedAtLaunch);
        const restart = new WebWizardServer({workflow:w, port:0}).updates;
        restart.probePort = async () => ({open:true});
        w.probeHeraldReceiverFn = async () => ({ok:false,error:"ECONNREFUSED"});
        w._probeHeraldWithRetry = async () => ({ok:false});
        await restart.runDue();
        if (managed) assert.equal(restart.list()[0].version, "0.1.0");
        else assert.equal(restart.disabled()[0].tv, tv);
        assert.equal(pings, managed && !expired ? 1 : 0);
      } finally { await server.close(); }
    }
  });

  test("verified DevMode upgrades survive stale sweeps and recovery respects boot delay and conflicting listeners", async () => {
    const tv = "pending-upgrade";
    const w = buildTestWorkflow(path.join(tmpRoot, tv));
    await w.pairKey({tvId:tv, host:"127.0.0.1", keyServerPort, sshPort:devModeSshPort, passphrase:TEST_PASSPHRASE});
    fs.writeFileSync(w.store.getKnownHostsPath(tv), "paired TV", {mode:0o600});
    await w.store.saveDevModeSession(tv, {lastStatus:"ok", remainSeconds:600});
    const updates = new WebWizardServer({workflow:w, port:0}).updates;
    let minute = 0, version = "0.1.3", booting = false;
    const calls = [];
    updates.now = () => minute * 60000;
    updates.probePort = async () => ({open:true});
    w.probeHeraldReceiverFn = async () => minute === 2 ? {ok:false,error:"LISTENER_TIMEOUT"} :
      minute % 2 === 0 ? {ok:true,edition:minute === 4 ? "webos" : "android", version:"0.1.3"} :
        {ok:false,error:"ECONNREFUSED"};
    w._probeHeraldWithRetry = async () => ({ok:false});
    w.transportFactory = () => ({
      listApps:async () => ({ok:true,apps:booting || [{id:HERALD_APP_ID, version}]}),
      pingService:async () => { calls.push(minute); },
    });
    const target = w.resolveTvTarget({tv});
    const opts = {autoUpdates:true, source:"release"};
    const result = value => ({install:{ok:true}, receiverStatus:"verified",
      package:{id:HERALD_APP_ID, profileKind:"overlay", version:value}});
    await updates.configure(tv,true);
    const pending = {...w.store.readUpdateSettings(tv), status:"pending", verifyPending:true};
    await w.store.writeUpdateSettings(tv, pending);
    version = "0.2.1";
    assert.equal(await updates.afterInstall(target,opts,result(version),pending), "enabled");
    assert.equal(await w.store.writeUpdateSettings(tv, pending, pending), false);
    await updates.afterInstall(target,opts,result("0.1.2"),pending);
    assert.equal(updates.list()[0].version, version);
    assert.equal(w.store.readUpdateSettings(tv).verifyPending, false);
    for (const inventory of [[], [{id:"other", version}], [{id:HERALD_APP_ID,version:""}]]) {
      booting = inventory;
      const record = w.store.readUpdateSettings(tv);
      await w.store.writeUpdateSettings(tv, {...record, nextCheck:0}, record);
      await updates.runDue();
      assert.equal(updates.list()[0].status, "retry");
      assert.deepEqual(calls, []);
    }
    booting = false;
    for (minute=1; minute<=11; minute++) await updates.runDue();
    assert.deepEqual(calls, [1,3,5,7,11]);
    assert.equal(w.activeTvLocks.size, 0);
    await updates.configure(tv,false);
    await updates.configure(tv,true);
    await updates.afterInstall(target,opts,result("0.3.0"),pending);
    assert.equal(updates.list()[0].version, version, "old completion cannot alter fresh consent");
    for (const receiverStatus of ["not_checked", "pending"]) {
      const prior = w.store.readUpdateSettings(tv);
      version = receiverStatus === "pending" ? "0.2.3" : "0.2.2";
      await updates.afterInstall(target,opts,{...result(version),receiverStatus},prior);
      const saved = w.store.readUpdateSettings(tv);
      assert.equal(saved.version, version);
      assert.equal(saved.status, "pending");
      assert.equal(saved.consent, prior.consent);
      minute += 2;
      w.probeHeraldReceiverFn = async () => ({ok:false, error:"ECONNREFUSED"});
      await updates.recoverEnrolled();
      assert.equal(calls.at(-1), minute);
    }
  });

  test("Developer Mode auto-update skips expired access and forgets consent with the host key", async () => {
    const w = buildTestWorkflow(path.join(tmpRoot, "dev-updates-test"));
    const tv = "dev-tv";
    await w.pairKey({ tvId: tv, host: "127.0.0.1", keyServerPort, sshPort: devModeSshPort, passphrase: TEST_PASSPHRASE });
    fs.writeFileSync(w.store.getKnownHostsPath(tv), "paired TV", { mode: 0o600 });
    let installs = 0;
    w.transportFactory = () => ({
      checkReceiverRuntime: async () => "v12.21.0",
      inspectRootedSetup: async () => ({ hook: null, elevated: false }),
      listApps: async () => ({ ok: true, apps: [{ id: "co.tbrkr.herald", version: "0.0.8" }] }),
      installIpk: async () => { installs++; return { ok: true }; },
    });
    const updates = new WebWizardServer({ workflow: w, port: 0 }).updates;
    await w.store.saveDevModeSession(tv, { lastStatus: "ok", remainSeconds: 600 });
    await updates.configure(tv, true);
    const key = w.store.getKeyPath(tv);
    fs.renameSync(key, key + ".offline");
    await updates.runDue();
    assert.equal(updates.list()[0].status, "attention", "missing saved SSH key");
    assert.equal(installs, 0);
    fs.renameSync(key + ".offline", key);
    const nextAfterKey = updates.list()[0].nextCheck;
    updates.now = () => nextAfterKey;
    await w.store.saveDevModeSession(tv, { lastStatus: "expired", remainSeconds: 0 });
    await updates.runDue();
    assert.equal(updates.list()[0].status, "attention");
    assert.equal(installs, 0);
    await w.store.saveDevModeSession(tv, { lastStatus: "ok", remainSeconds: 600 });
    const next = updates.list()[0].nextCheck;
    updates.now = () => next;
    await updates.runDue();
    assert.equal(updates.list()[0].status, "updated");
    assert.equal(installs, 1);
    await w.resetHostKey({ tv });
    assert.deepEqual(updates.list(), []);
    assert.equal(w.store.getPublicDevModeStatus(tv).lastStatus, "ok");
  });

  test("enroll-root imports OpenSSH identities, enforces local permissions and uses the stored key", async () => {
    const dir = path.join(tmpRoot, "root-keys");
    const workflow = buildTestWorkflow(dir);
    const source = path.join(tmpRoot, "dedicated identity");
    const args = ["enroll-root", "--host", "127.0.0.1", "--tv-id", "root-key", "--ssh-port", String(rootSshPort)];
    let output = "";
    const stream = { write: s => { output += s; } };
    const cli = argv => runCli(argv, { workflow, stdout: stream, stderr: stream });
    const keyArgs = [...args, "--key", source];
    const generate = (type, file, pass = "") => {
      const gen = spawnSync("ssh-keygen", ["-q", "-t", type, "-N", pass, "-C", "synthetic", "-f", file]);
      assert.equal(gen.status, 0);
    };
    generate("ed25519", source);
    const original = fs.readFileSync(source, "utf8");
    assert.equal(await cli([...keyArgs, "--json"]), 0);
    const profile = JSON.parse(output).profile;
    assert.equal(profile.authMode, "key");
    assert.equal(profile.sshPort, rootSshPort);
    assert.match(profile.keyFingerprintSha256, /^[0-9a-f]{64}$/);
    const stored = workflow.store.getKeyPath("root-key");
    assert.notEqual(stored, source);
    assert.equal(fs.statSync(stored).mode & 0o777, 0o600);
    assert.ok(fs.readFileSync(stored, "utf8") === original);
    assert.throws(() => workflow.resolveTvTarget({ tv: "root-key", mode: "devmode" }), { code: "NO_STORED_KEY" });
    assert.throws(() => workflow.resolveTvTarget({ tv: "root-key", sshPort: rootSshPort === 22 ? 23 : 22 }), { code: "INVALID_KEY_TARGET" });
    assert.equal(await cli(["enroll-root", "--host", "127.0.0.1"]), 0);
    assert.equal(workflow.resolveTvTarget({ tv: "root-key" }).keyPath, stored);
    const renamed = await workflow.store.upsertTv("root-key", { mode: "homebrew_root", name: "Renamed" });
    assert.equal(renamed.sshPort, rootSshPort);
    await assert.rejects(workflow.store.upsertTv("root-key", { host: "192.0.2.40" }), { code: "INVALID_KEY_TARGET" });
    await assert.rejects(workflow.store.upsertTv("root-key", { sshPort: 0 }), { code: "INVALID_KEY_TARGET" });
    const dev = await workflow.pairKey({ host: profile.host, passphrase: TEST_PASSPHRASE, keyServerPort, sshPort: devModeSshPort });
    assert.notEqual(dev.tvId, "root-key");
    assert.equal(workflow.resolveTvTarget({ tv: profile.host, mode: "homebrew_root" }).keyPath, stored);
    assert.equal(workflow.resolveTvTarget({ tv: profile.host, mode: "devmode" }).tvId, dev.tvId);
    assert.throws(() => workflow.resolveTvTarget({ tv: dev.tvId, mode: "homebrew_root" }), { code: "INVALID_KEY_TARGET" });
    await assert.rejects(workflow.elevate({ tv: dev.tvId }), { code: "ROOT_REQUIRED" });
    assert.throws(() => workflow.resolveTvTarget({ tv: profile.host }), { code: "INVALID_KEY_TARGET" });
    assert.equal((await workflow.enrollRootedTv({ host: profile.host })).tvId, "root-key");
    delete workflow.probeOptions.homebrewSshPort;
    assert.equal((await workflow.status({ tv: "root-key" })).sshRoot.open, true);
    fs.chmodSync(source, 0o644);
    assert.equal(await cli(keyArgs), 1);
    assert.match(output, /INSECURE_KEY_PERMISSIONS/);
    fs.chmodSync(source, 0o600);
    fs.symlinkSync(source, source + ".link");
    assert.equal(await cli([...args, "--key", source + ".link"]), 1);
    assert.equal(await cli([...args, "--key"]), 2);
    assert.equal(await cli([...keyArgs, "--key", source]), 2);
    assert.equal(await cli(["install", "--key", source]), 2);
    assert.equal(await cli([...args, "--passphrase", TEST_PASSPHRASE]), 2);
    generate("ed25519", source + ".locked", "fixture-only");
    assert.equal(await cli([...args, "--key", source + ".locked"]), 1);
    assert.ok(fs.readFileSync(stored, "utf8") === original);
    fs.unlinkSync(source);
    assert.equal(await cli(["elevate", "--tv", "root-key"]), 0);
    const last = JSON.parse(fs.readFileSync(stateFile, "utf8")).sshCalls.at(-1);
    assert.equal(last.target, "root@127.0.0.1");
    assert.equal(last.argv[last.argv.indexOf("-i") + 1], stored);
    assert.ok(last.argv.includes("IdentitiesOnly=yes") && last.argv.includes("BatchMode=yes"));
    generate("rsa", source);
    assert.equal(await cli(keyArgs), 0);
    assert.notEqual(workflow.store.getTv("root-key").keyFingerprintSha256, profile.keyFingerprintSha256);
    assertNoSecrets(output);
    assert.ok(!output.includes(source));
  });

  test("root key API accepts a bounded PEM in standalone and ingress, preserving credentials on rejected changes", async () => {
    const pem = crypto.generateKeyPairSync("rsa", { modulusLength: 2048 }).privateKey
      .export({ type: "pkcs8", format: "pem" }).toString();
    for (const ingress of [false, true]) {
      const workflow = buildTestWorkflow(path.join(tmpRoot, "root-api-" + ingress));
      const server = new WebWizardServer({ workflow, bindHost: "127.0.0.1", port: 0, ingress });
      const { port } = await server.start();
      const headers = { "Content-Type": "application/json", "X-Herald-Wizard": "1" };
      const host = "192.0.2.44";
      const post = async (patch, expected, hdr = headers) => {
        const res = await httpRequestRaw(port, {
          method: "POST", path: "/api/tvs/enroll-root", headers: hdr,
          body: JSON.stringify({ host, tvId: "key-tv", authMode: "key", ...patch }),
        });
        assertNoSecrets(res.text);
        assert.ok(!res.text.includes("not-a-real-path") && !res.text.includes("marker-16"));
        assert.equal(res.status, expected, res.json?.code);
        return res.json;
      };
      try {
        const generated = await post({ host: "192.0.2.49", tvId: "new-tv", authMode: "generate", heraldPort: 8567 }, 200);
        assert.match(generated.publicKey, /^ssh-ed25519 [A-Za-z0-9+/=]+ Herald$/);
        assert.equal(generated.profile.authMode, "key");
        assert.equal(workflow.resolveTvTarget({ tv: "new-tv" }).heraldPort, 8567);
        assert.equal(fs.statSync(workflow.store.getKeyPath("new-tv")).mode & 0o777, 0o600);
        await post({ host: "192.0.2.49", tvId: "new-tv", authMode: "generate" }, 400);
        assert.equal(workflow.store.getTv("new-tv").keyFingerprintSha256, generated.profile.keyFingerprintSha256);
        await post({ authMode: "generate", privateKey: pem }, 400);
        const factory = workflow.transportFactory;
        workflow.transportFactory = () => ({ _checkedCommand: async cmd => cmd === "id -u" ? "0" : "wrong" });
        const checked = await httpRequestRaw(port, { method: "POST", path: "/api/tvs/test-root", headers,
          body: JSON.stringify({ tv: "new-tv" }) });
        assert.equal(checked.status, 200);
        assert.equal(checked.json.ok, true);
        workflow.transportFactory = factory;
        await post({ privateKey: pem }, 403, {});
        await post({ keyPath: "not-a-real-path" }, 400);
        for (const sshPort of [null, "", 0, 65536, [22]]) await post({ privateKey: pem, sshPort }, 400);
        await post({ authMode: "root_none", privateKey: pem }, 400);
        await post({ authMode: "password", password: "marker-16" }, 400);
        await post({ privateKey: "x".repeat(32769) }, 413);
        await post({ privateKey: pem + pem }, 400);
        const duplicate = await httpRequestRaw(port, {
          method: "POST", path: "/api/tvs/enroll-root", headers,
          body: '{"host":"192.0.2.1","host":"192.0.2.2","authMode":"root_none"}',
        });
        assert.equal(duplicate.status, 400);
        assert.equal(workflow.store.getTv("key-tv"), null);
        const initial = await post({ privateKey: pem }, 200);
        const stored = workflow.store.getKeyPath("key-tv");
        const pin = workflow.store.getKnownHostsPath("key-tv");
        fs.writeFileSync(pin, "synthetic host pin", { mode: 0o600 });
        const repeat = await post({ authMode: "root_none" }, 200);
        assert.equal(repeat.profile.authMode, "key");
        assert.equal(repeat.profile.keyFingerprintSha256, initial.profile.keyFingerprintSha256);
        await post({ privateKey: "marker-16" }, 400);
        await post({ privateKey: pem, host: "192.0.2.45" }, 400);
        await post({ authMode: "root_none", sshPort: 2222 }, 400);
        await post({ keyPath: "not-a-real-path", privateKey: pem }, 400);
        assert.ok(fs.readFileSync(stored, "utf8") === pem);
        assert.equal(fs.readFileSync(pin, "utf8"), "synthetic host pin");
        assert.equal(workflow.resolveTvTarget({ tv: host }).keyPath, stored);
        assertNoSecrets((await httpRequestRaw(port, { path: "/api/tvs" })).text);
      } finally {
        await server.close();
      }
    }
  });

  test("CLI subcommands (status, pair-key, renew-devmode, install local & release, update, elevate, launch, uninstall)", async () => {
    const cliDataDir = path.join(tmpRoot, "cli-data");
    const workflow = buildTestWorkflow(cliDataDir);

    const execCli = async (argv) => {
      let out = "";
      let err = "";
      const code = await runCli(argv, {
        workflow,
        stdout: { write: (s) => { out += s; } },
        stderr: { write: (s) => { err += s; } },
      });
      assertNoSecrets(out);
      assertNoSecrets(err);
      return { code, out, err, json: out.trim().startsWith("{") ? JSON.parse(out) : null };
    };

    // 1. pair-key (fetches encrypted RSA key, decrypts with passphrase, syncs DevMode token)
    const pairRes = await execCli([
      "pair-key",
      "--host",
      "127.0.0.1",
      "--tv-id",
      "living-room",
      "--passphrase",
      TEST_PASSPHRASE,
      "--key-port",
      String(keyServerPort),
      "--ssh-port",
      String(devModeSshPort),
      "--json",
    ]);
    assert.equal(pairRes.code, 0, pairRes.err);
    assert.equal(pairRes.json.ok, true);
    assert.equal(pairRes.json.tvId, "living-room");
    assert.equal(pairRes.json.tokenSynced, true);
    assert.equal(pairRes.json.devMode.remainTimeText, "999:58:40");

    // 2. status
    const statusRes = await execCli(["status", "--tv", "living-room", "--json"]);
    assert.equal(statusRes.code, 0, statusRes.err);
    assert.equal(statusRes.json.readinessState, "herald_installed");
    assert.equal(statusRes.json.herald.certSha256, heraldCertSha256);
    // A one-shot CLI command reports install state separately from renewal and boot persistence.
    assert.equal(statusRes.json.installed, true);
    assert.equal(statusRes.json.autoRenewalActive, false);
    assert.equal(statusRes.json.bootPersistenceEnabled, false);

    const statusText = await execCli(["status", "--tv", "living-room"]);
    assert.equal(statusText.code, 0, statusText.err);
    assert.ok(statusText.out.split("\n").includes("Installed: yes (Herald answered on :" + heraldPort + ")"));
    assert.match(statusText.out, /Both SSH ports are open/);
    assert.match(statusText.out, /^Automatic DevMode renewal: inactive \(this one-shot command does not renew/m);
    assert.match(statusText.out, /^Boot persistence: off \(rooted webOS opt-in only\)$/m);

    // Web Wizard users see the exact three lines the CLI prints for the same TV.
    const wizard = loadWizardScript();
    wizard.renderReadiness({ host: "127.0.0.1", ...statusRes.json });
    const statusSummary = wizard.element("readinessPanel").children.find((c) => c.className === "status-summary");
    assert.ok(statusSummary, "readiness panel must include the status summary");
    assert.deepEqual(renderedLines(statusSummary), statusText.out.trimEnd().split("\n").slice(-3));

    // Renewal is active only while this process keeps the scheduler running (Web Wizard / add-on daemon).
    workflow.scheduler.start();
    try {
      const daemonStatus = await execCli(["status", "--tv", "living-room", "--json"]);
      assert.equal(daemonStatus.json.autoRenewalActive, true);
      assert.ok(
        daemonStatus.json.statusLines.includes(
          "Automatic DevMode renewal: active (every 24 h while this Web Wizard or the Home Assistant add-on keeps running)",
        ),
      );
    } finally {
      workflow.scheduler.stop();
    }

    // 3. renew-devmode
    const renewRes = await execCli(["renew-devmode", "--tv", "living-room", "--json"]);
    assert.equal(renewRes.code, 0, renewRes.err);
    assert.equal(renewRes.json.ok, true);
    assert.equal(renewRes.json.status.lastStatus, "ok");
    assert.ok(lgeStats.resets >= 1);

    // 4. install local .ipk with verified --sha256
    const localInstallRes = await execCli([
      "install",
      "--tv",
      "living-room",
      "--ipk",
      ipkPath,
      "--sha256",
      ipkSha256,
      "--json",
    ]);
    assert.equal(localInstallRes.code, 0, localInstallRes.err);
    assert.equal(localInstallRes.json.ok, true);
    assert.equal(localInstallRes.json.package.id, HERALD_APP_ID);
    assert.equal(localInstallRes.json.herald.certSha256, heraldCertSha256);
    assert.equal(localInstallRes.json.installed, true);
    assert.equal(localInstallRes.json.autoRenewalActive, false);
    assert.equal(localInstallRes.json.bootPersistenceEnabled, false);
    assert.equal(localInstallRes.json.statusLines.length, 3);

    // 5. install release mode (GitHub Release mock + sidecar SHA-256)
    const releaseInstallRes = await execCli([
      "update",
      "--tv",
      "living-room",
      "--repo",
      "iwinties/herald",
      "--profile",
      "overlay",
      "--json",
    ]);
    assert.equal(releaseInstallRes.code, 0, releaseInstallRes.err);
    assert.equal(releaseInstallRes.json.ok, true);
    assert.equal(releaseInstallRes.json.release.tag, "v0.1.0");

    // 6. launch & uninstall
    const launchRes = await execCli(["launch", "--tv", "living-room", "--json"]);
    assert.equal(launchRes.code, 0, launchRes.err);
    assert.equal(launchRes.json.launch.ok, true);

    const uninstallRes = await execCli(["uninstall", "--tv", "living-room", "--json"]);
    assert.equal(uninstallRes.code, 0, uninstallRes.err);
    assert.equal(uninstallRes.json.uninstall.ok, true);

    // 7. Rooted Homebrew enrollment + elevate + init.d
    await workflow.enrollRootedTv({
      host: "127.0.0.1",
      tvId: "rooted-tv",
      sshPort: rootSshPort,
      authMode: "root_none",
    });
    const elevateRes = await execCli(["elevate", "--tv", "rooted-tv", "--json"]);
    assert.equal(elevateRes.code, 0, elevateRes.err);
    assert.equal(elevateRes.json.elevate.ok, true);
    assert.equal(elevateRes.json.initd.ok, true);

    // A rooted TV never uses the DevMode timer; a status probe cannot see init.d without root SSH.
    const rootedStatus = await execCli(["status", "--tv", "rooted-tv", "--json"]);
    assert.equal(rootedStatus.code, 0, rootedStatus.err);
    assert.equal(rootedStatus.json.autoRenewalActive, false);
    assert.equal(rootedStatus.json.bootPersistenceEnabled, null);
    assert.ok(rootedStatus.json.statusLines.includes(
      "Automatic DevMode renewal: not needed (rooted Homebrew Channel TVs do not use the Developer Mode timer)",
    ));
    assert.ok(rootedStatus.json.statusLines.some((line) => line.startsWith("Boot persistence: not checked")));
    const second = buildTestWorkflow(path.join(tmpRoot, "same-host"));
    const same = { host: "127.0.0.1", keyServerPort, sshPort: devModeSshPort, passphrase: TEST_PASSPHRASE };
    const dev = await second.pairKey(same);
    const root = await second.enrollRootedTv({ host: same.host, sshPort: rootSshPort });
    assert.notEqual(dev.tvId, root.tvId);
    assert.equal((await second.pairKey(same)).tvId, dev.tvId);
    assert.equal((await second.enrollRootedTv({ host: same.host })).tvId, root.tvId);
    assert.equal(second.resolveTvTarget({ tv: same.host, sshPort: rootSshPort }).mode, "homebrew_root");
    assert.equal(second.resolveTvTarget({ tv: same.host, sshPort: devModeSshPort }).mode, "devmode");
  });

  test("summarizeInstallerState keeps installed, renewal and boot persistence separate", () => {
    const oneShot = summarizeInstallerState({
      installed: true,
      installedDetail: "co.tbrkr.herald v0.1.0",
      mode: "devmode",
      hasSessionToken: true,
      renewalRunning: false,
    });
    assert.deepEqual(
      { installed: oneShot.installed, autoRenewalActive: oneShot.autoRenewalActive, boot: oneShot.bootPersistenceEnabled },
      { installed: true, autoRenewalActive: false, boot: false },
    );
    assert.equal(oneShot.statusLines[0], "Installed: yes (co.tbrkr.herald v0.1.0)");
    assert.match(oneShot.statusLines[1], /^Automatic DevMode renewal: inactive \(this one-shot command/);
    assert.equal(oneShot.statusLines[2], "Boot persistence: off (rooted webOS opt-in only)");

    const daemon = summarizeInstallerState({
      installed: true,
      mode: "devmode",
      hasSessionToken: true,
      renewalRunning: true,
      renewalIntervalHours: 12,
    });
    assert.equal(daemon.autoRenewalActive, true);
    assert.match(daemon.statusLines[1], /every 12 h while this Web Wizard/);

    const unpaired = summarizeInstallerState({ mode: "devmode", hasSessionToken: false, renewalRunning: true });
    assert.equal(unpaired.autoRenewalActive, false);
    assert.equal(unpaired.statusLines[0], "Installed: not detected");
    assert.match(unpaired.statusLines[1], /no enrolled Developer Mode session/);

    const rooted = summarizeInstallerState({
      installed: true,
      mode: "homebrew_root",
      renewalRunning: true,
      bootPersistenceEnabled: true,
    });
    assert.equal(rooted.autoRenewalActive, false);
    assert.equal(rooted.bootPersistenceEnabled, true);
    assert.equal(rooted.statusLines[2], "Boot persistence: on (rooted webosbrew init.d starts Herald at boot)");

    const rootedNoInitd = summarizeInstallerState({ installed: true, mode: "homebrew_root", bootPersistenceEnabled: false });
    assert.match(rootedNoInitd.statusLines[2], /^Boot persistence: off \(rooted webOS opt-in; run `elevate`/);
  });

  test("Web Wizard defaults: standalone 8798, Home Assistant Ingress 8098 (Tizen add-on keeps 8099)", () => {
    const workflow = buildTestWorkflow(path.join(tmpRoot, "port-defaults-data"));
    assert.equal(DEFAULT_STANDALONE_PORT, 8798);
    assert.equal(DEFAULT_INGRESS_PORT, 8098);
    assert.equal(new WebWizardServer({ workflow, ingress: false }).port, 8798);
    assert.equal(new WebWizardServer({ workflow, ingress: true }).port, 8098);
    assert.equal(new WebWizardServer({ workflow, ingress: true, port: 0 }).port, 0);
  });

  test("WebWizardServer rejects non-loopback standalone bind and enforces --ingress 403 peer IP guard", async () => {
    const workflow = buildTestWorkflow(path.join(tmpRoot, "bind-guard-data"));

    assert.throws(
      () => new WebWizardServer({ workflow, ingress: false, bindHost: "0.0.0.0", port: 0 }),
      { code: "INVALID_BIND_HOST" },
    );
    assert.throws(
      () => new WebWizardServer({ workflow, ingress: false, bindHost: "192.0.2.10", port: 0 }),
      { code: "INVALID_BIND_HOST" },
    );

    // Ingress server restricted strictly to HA Supervisor IP 172.30.32.2 must reject 127.0.0.1 with 403.
    const ingressServer = new WebWizardServer({
      workflow,
      ingress: true,
      bindHost: "127.0.0.1",
      port: 0,
      allowedIngressIps: ["172.30.32.2"],
    });
    const addr = await ingressServer.start();
    try {
      const blockedGet = await httpRequestRaw(addr.port, { method: "GET", path: "/api/info" });
      assert.equal(blockedGet.status, 403);
      assert.equal(blockedGet.json.code, "FORBIDDEN_ORIGIN");

      const blockedUi = await httpRequestRaw(addr.port, { method: "GET", path: "/" });
      assert.equal(blockedUi.status, 403);
    } finally {
      await ingressServer.close();
    }
  });

  // good-test: 2026-12-18 — the installer must handle requests across the full setup flow.
  test("WebWizardServer full 4-step HTTP API, CSRF 403, 405, 400 sha256, 409 lock conflict, 413 cap, zero secret echo", async () => {
    const wizardDataDir = path.join(tmpRoot, "wizard-data");
    const workflow = buildTestWorkflow(wizardDataDir);
    const server = new WebWizardServer({
      workflow,
      ingress: false,
      bindHost: "127.0.0.1",
      port: 0,
    });
    const addr = await server.start();
    const csrf = { "X-Herald-Wizard": "1" };
    const jsonCsrf = { "X-Herald-Wizard": "1", "Content-Type": "application/json" };
    const allResponses = [];

    const req = async (opts) => {
      const r = await httpRequestRaw(addr.port, opts);
      allResponses.push(r.text);
      return r;
    };

    try {
      // Security headers on static UI & API
      const uiRes = await req({ method: "GET", path: "/" });
      assert.equal(uiRes.status, 200);
      assert.equal(uiRes.headers["x-content-type-options"], "nosniff");
      assert.equal(
        uiRes.headers["content-security-policy"],
        "default-src 'self'; img-src 'self' data:; style-src 'self'; script-src 'self'",
      );

      const infoRes = await req({ method: "GET", path: "/api/info" });
      assert.equal(infoRes.status, 200);
      assert.equal(infoRes.headers["cache-control"], "no-store");
      assert.equal(infoRes.headers["x-content-type-options"], "nosniff");
      assert.equal(infoRes.json.mode, "standalone");
      assert.equal(infoRes.json.devModeRenewal.running, true);

      // 405 Method Not Allowed checks
      assert.equal((await req({ method: "POST", path: "/api/info", headers: csrf })).status, 405);
      assert.equal((await req({ method: "GET", path: "/api/install" })).status, 405);
      assert.equal((await req({ method: "GET", path: "/api/tvs/living-room" })).status, 405);
      assert.equal((await req({ method: "POST", path: "/" })).status, 405);

      // 403 CSRF header guard across EVERY POST and DELETE route
      const mutatingRoutes = [
        ["POST", "/api/scan"],
        ["POST", "/api/probe"],
        ["POST", "/api/tvs/pair-key"],
        ["POST", "/api/tvs/enroll-root"],
        ["POST", "/api/tvs/reset-host-key"],
        ["DELETE", "/api/tvs/tv-1"],
        ["POST", "/api/devmode/renew"],
        ["POST", "/api/install"],
        ["POST", "/api/tv/elevate"],
        ["POST", "/api/tv/launch"],
        ["POST", "/api/tv/uninstall"],
      ];
      for (const [method, routePath] of mutatingRoutes) {
        const resNoCsrf = await req({ method, path: routePath });
        assert.equal(resNoCsrf.status, 403, `Expected 403 without CSRF on ${method} ${routePath}`);
        assert.equal(resNoCsrf.json.code, "CSRF_HEADER_REQUIRED");
      }

      // Step 1: Probe TV
      const probeRes = await req({
        method: "POST",
        path: "/api/probe",
        headers: jsonCsrf,
        body: JSON.stringify({ host: "127.0.0.1" }),
      });
      assert.equal(probeRes.status, 200);
      assert.equal(probeRes.json.readinessState, "herald_installed");

      // Step 2: Pair DevMode key + check DevMode status + manual renew
      const pairRes = await req({
        method: "POST",
        path: "/api/tvs/pair-key",
        headers: jsonCsrf,
        body: JSON.stringify({
          host: "127.0.0.1",
          tvId: "wizard-tv",
          passphrase: TEST_PASSPHRASE,
          keyServerPort,
          sshPort: devModeSshPort,
        }),
      });
      assert.equal(pairRes.status, 200);
      assert.equal(pairRes.json.tvId, "wizard-tv");
      assert.equal(pairRes.json.tokenSynced, true);

      const tvsRes = await req({ method: "GET", path: "/api/tvs" });
      assert.equal(tvsRes.status, 200);
      assert.equal(tvsRes.json.tvs.length, 1);

      const dmStatus = await req({ method: "GET", path: "/api/devmode/status" });
      assert.equal(dmStatus.status, 200);
      assert.equal(dmStatus.json.tvs[0].devMode.hasSessionToken, true);

      const dmRenew = await req({
        method: "POST",
        path: "/api/devmode/renew",
        headers: jsonCsrf,
        body: JSON.stringify({ tv: "wizard-tv" }),
      });
      assert.equal(dmRenew.status, 200);
      assert.equal(dmRenew.json.ok, true);

      // Helper to poll job to completion
      const pollJobDone = async (jobId) => {
        for (let i = 0; i < 60; i += 1) {
          const jr = await req({ method: "GET", path: `/api/jobs/${encodeURIComponent(jobId)}` });
          assert.equal(jr.status, 200);
          if (jr.json.job.status === "done" || jr.json.job.status === "failed") {
            return jr.json.job;
          }
          await new Promise((r) => setTimeout(r, 30));
        }
        throw new Error(`Timed out polling job ${jobId}`);
      };

      // Step 3a: Install from mock GitHub Release (JSON body)
      const relStart = await req({
        method: "POST",
        path: "/api/install",
        headers: jsonCsrf,
        body: JSON.stringify({ tv: "wizard-tv", repo: "iwinties/herald", profile: "overlay" }),
      });
      assert.equal(relStart.status, 202);
      const relJob = await pollJobDone(relStart.json.jobId);
      assert.equal(relJob.status, "done", relJob.error);
      assert.equal(relJob.result.herald.ok, true);
      assert.equal(relJob.result.herald.certSha256, heraldCertSha256);

      // Step 3b: Raw octet-stream .ipk upload with valid query sha256
      const rawStart = await req({
        method: "POST",
        path: `/api/install?tv=wizard-tv&sha256=${ipkSha256}`,
        headers: { ...csrf, "Content-Type": "application/octet-stream" },
        body: ipkBuf,
      });
      assert.equal(rawStart.status, 202);
      const rawJob = await pollJobDone(rawStart.json.jobId);
      assert.equal(rawJob.status, "done", rawJob.error);

      // Step 3c: Multipart/form-data .ipk upload with strict RFC 7578 boundary + sha256
      const boundary = "----HeraldWebosTestBoundary77";
      const mpBody = buildMultipartPayload(boundary, [
        { name: "tv", data: "wizard-tv" },
        { name: "sha256", data: ipkSha256 },
        { name: "ipk", filename: "co.tbrkr.herald_0.1.0_all.ipk", contentType: "application/octet-stream", data: ipkBuf },
      ]);
      const mpStart = await req({
        method: "POST",
        path: "/api/install",
        headers: { ...csrf, "Content-Type": `multipart/form-data; boundary=${boundary}` },
        body: mpBody,
      });
      assert.equal(mpStart.status, 202);
      const mpJob = await pollJobDone(mpStart.json.jobId);
      assert.equal(mpJob.status, "done", mpJob.error);

      // Strict 400 checks on bare/empty/null/duplicate sha256
      for (const badQuery of [
        "/api/install?tv=wizard-tv&sha256",
        "/api/install?tv=wizard-tv&sha256=",
        `/api/install?tv=wizard-tv&sha256=${ipkSha256}&sha256=${ipkSha256}`,
      ]) {
        const badRes = await req({
          method: "POST",
          path: badQuery,
          headers: { ...csrf, "Content-Type": "application/octet-stream" },
          body: ipkBuf,
        });
        assert.equal(badRes.status, 400, `Expected 400 for ${badQuery}`);
        assert.equal(badRes.json.code, "INVALID_SHA256");
      }

      const nullShaJson = await req({
        method: "POST",
        path: "/api/install",
        headers: jsonCsrf,
        body: JSON.stringify({ tv: "wizard-tv", sha256: null }),
      });
      assert.equal(nullShaJson.status, 400);
      assert.equal(nullShaJson.json.code, "INVALID_SHA256");

      const dupShaJson = await req({
        method: "POST",
        path: "/api/install",
        headers: jsonCsrf,
        body: `{"tv":"wizard-tv","sha256":"${ipkSha256}","sha256":"${ipkSha256}"}`,
      });
      assert.equal(dupShaJson.status, 400);
      assert.equal(dupShaJson.json.code, "INVALID_SHA256");

      const dupMpBody = buildMultipartPayload(boundary, [
        { name: "tv", data: "wizard-tv" },
        { name: "sha256", data: ipkSha256 },
        { name: "sha256", data: ipkSha256 },
        { name: "ipk", filename: "test.ipk", data: ipkBuf },
      ]);
      const dupMpRes = await req({
        method: "POST",
        path: "/api/install",
        headers: { ...csrf, "Content-Type": `multipart/form-data; boundary=${boundary}` },
        body: dupMpBody,
      });
      assert.equal(dupMpRes.status, 400);
      assert.equal(dupMpRes.json.code, "INVALID_SHA256");

      // 409 Conflict on overlapping jobs targeting 127.0.0.1 vs localhost
      fs.writeFileSync(delayFile, "350");
      try {
        const firstJobStart = await req({
          method: "POST",
          path: "/api/install",
          headers: jsonCsrf,
          body: JSON.stringify({ tv: "127.0.0.1" }),
        });
        assert.equal(firstJobStart.status, 202);

        const conflictingStart = await req({
          method: "POST",
          path: "/api/install",
          headers: jsonCsrf,
          body: JSON.stringify({ tv: "localhost" }),
        });
        assert.equal(conflictingStart.status, 409);
        assert.equal(conflictingStart.json.code, "TV_JOB_CONFLICT");

        const finished = await pollJobDone(firstJobStart.json.jobId);
        assert.equal(finished.status, "done");
      } finally {
        fs.rmSync(delayFile, { force: true });
      }

      // 413 Payload Too Large on > 64 MiB upload and > 256 KiB JSON
      const oversizeUpload = await req({
        method: "POST",
        path: "/api/install?tv=wizard-tv",
        headers: {
          ...csrf,
          "Content-Type": "application/octet-stream",
          "Content-Length": String(MAX_IPK_BYTES + 1),
        },
        body: Buffer.alloc(16),
      });
      assert.equal(oversizeUpload.status, 413);
      assert.equal(oversizeUpload.json.code, "PAYLOAD_TOO_LARGE");

      const oversizeJson = await req({
        method: "POST",
        path: "/api/probe",
        headers: jsonCsrf,
        body: JSON.stringify({ host: "127.0.0.1", pad: "x".repeat(270_000) }),
      });
      assert.equal(oversizeJson.status, 413);
      assert.equal(oversizeJson.json.code, "PAYLOAD_TOO_LARGE");

      // Step 4 actions + Rooted enrollment & elevation + host key reset + delete
      assert.equal(
        (await req({ method: "POST", path: "/api/tv/launch", headers: jsonCsrf, body: JSON.stringify({ tv: "wizard-tv" }) })).status,
        200,
      );
      assert.equal(
        (await req({ method: "POST", path: "/api/tv/uninstall", headers: jsonCsrf, body: JSON.stringify({ tv: "wizard-tv" }) })).status,
        200,
      );
      assert.equal(
        (await req({ method: "POST", path: "/api/tv/elevate", headers: jsonCsrf, body: JSON.stringify({ tv: "wizard-tv" }) })).status,
        403,
      );
      assert.equal(
        (await req({ method: "POST", path: "/api/tvs/reset-host-key", headers: jsonCsrf, body: JSON.stringify({ tv: "wizard-tv" }) })).status,
        200,
      );

      const rootEnroll = await req({
        method: "POST",
        path: "/api/tvs/enroll-root",
        headers: jsonCsrf,
        body: JSON.stringify({ host: "127.0.0.1", tvId: "wizard-root", sshPort: rootSshPort }),
      });
      assert.equal(rootEnroll.status, 200);

      const rootElevate = await req({
        method: "POST",
        path: "/api/tv/elevate",
        headers: jsonCsrf,
        body: JSON.stringify({ tv: "wizard-root", installInitd: true }),
      });
      assert.equal(rootElevate.status, 200);
      assert.equal(rootElevate.json.elevate.ok, true);
      assert.equal(rootElevate.json.initd.ok, true);

      const delRes = await req({ method: "DELETE", path: "/api/tvs/wizard-root", headers: csrf });
      assert.equal(delRes.status, 200);
      assert.equal(delRes.json.deleted, true);

      // Confirm ZERO secrets appeared in ANY response body across the entire session.
      assertNoSecrets(allResponses.join("\n"));
    } finally {
      await server.close();
    }
  });

  test("wizard cancel-before-removal and regular in-place updates execute zero dev/remove calls end to end", async () => {
    const dataDir = path.join(tmpRoot, "inplace-cancel-data");
    const workflow = buildTestWorkflow(dataDir);
    const server = new WebWizardServer({
      workflow,
      ingress: false,
      bindHost: "127.0.0.1",
      port: 0,
    });
    const { port } = await server.start();

    const synth011 = createSyntheticOverlayIpk("0.1.1");
    const ipk011Path = path.join(tmpRoot, "co.tbrkr.herald_0.1.1_all.ipk");
    fs.writeFileSync(ipk011Path, synth011.ipkBuf);

    const execCli = async (argv) => {
      let out = "";
      let err = "";
      const code = await runCli(argv, {
        workflow,
        stdout: { write: (s) => { out += s; } },
        stderr: { write: (s) => { err += s; } },
      });
      assertNoSecrets(out);
      assertNoSecrets(err);
      return { code, out, err, json: out.trim().startsWith("{") ? JSON.parse(out) : null };
    };

    const resetSshState = () => {
      fs.writeFileSync(stateFile, JSON.stringify({ sshCalls: [], sftpCalls: [], uploadedFiles: {}, timeline: [] }));
    };
    const readSshCalls = () => JSON.parse(fs.readFileSync(stateFile, "utf8")).sshCalls;
    const countRemoves = () =>
      readSshCalls().filter((call) => call.remoteCmd.includes("com.webos.appInstallService/dev/remove")).length;
    const countInstalls = () =>
      readSshCalls().filter((call) => call.remoteCmd.includes("com.webos.appInstallService/dev/install")).length;

    const wizardFetch = async (relPath, opts = {}) => {
      const reqPath = relPath.replace(/^\./, "");
      const res = await httpRequestRaw(port, {
        method: opts.method || "GET",
        path: reqPath,
        headers: opts.headers || {},
        body: opts.body ?? null,
      });
      return {
        ok: res.status >= 200 && res.status < 300,
        status: res.status,
        text: async () => res.text,
      };
    };

    const waitForJobsDone = async () => {
      for (let i = 0; i < 100; i += 1) {
        const active = Array.from(server.jobs.values()).some((j) => j.status === "running");
        if (!active && server.jobs.size > 0) {
          return;
        }
        await new Promise((r) => setTimeout(r, 30));
      }
      assert.fail("Timed out waiting for wizard install job");
    };

    try {
      await workflow.pairKey({
        host: "127.0.0.1",
        tvId: "inplace-devmode",
        passphrase: TEST_PASSPHRASE,
        keyServerPort,
        sshPort: devModeSshPort,
      });
      await workflow.enrollRootedTv({
        host: "127.0.0.1",
        tvId: "inplace-rooted",
        sshPort: rootSshPort,
        authMode: "root_none",
      });

      const initialInstall = await execCli([
        "install",
        "--tv",
        "inplace-devmode",
        "--ipk",
        ipkPath,
        "--sha256",
        ipkSha256,
        "--json",
      ]);
      assert.equal(initialInstall.code, 0, initialInstall.err);

      // 1. Real wizard cancel-before-removal against live WebWizardServer executes zero removal calls.
      resetSshState();
      const wizard = loadWizardScript({ fetchImpl: wizardFetch });
      const el = wizard.element;
      el("step4").appendChild(el("actionStatusMsg"));
      el("ipkProfile").value = "overlay";
      el("releaseRepo").value = "iwinties/herald";
      el("autoUpdates").checked = true;
      el("launchAfterInstall").checked = true;
      wizard.bindEvents();

      await el("refreshTvsBtn").listeners.click();
      el("uninstallBtn").listeners.click();
      assert.equal(el("uninstallConfirmPanel").classList.contains("hidden"), false);
      assert.equal(wizard.document.activeElement, el("cancelUninstallBtn"));
      el("cancelUninstallBtn").listeners.click();
      assert.equal(el("uninstallConfirmPanel").classList.contains("hidden"), true);
      assert.equal(readSshCalls().length, 0);
      assert.equal(countRemoves(), 0);

      // 2. Regular CLI in-place update on Developer Mode and rooted TVs runs dev/install with zero dev/remove calls.
      const originalProbe = workflow.probeHeraldReceiverFn;
      workflow.probeHeraldReceiverFn = async () => ({
        ok: true,
        edition: "webos",
        version: "0.1.1",
        certSha256: heraldCertSha256,
      });
      try {
        const devUpdate = await execCli([
          "update",
          "--tv",
          "inplace-devmode",
          "--ipk",
          ipk011Path,
          "--sha256",
          synth011.sha256,
          "--json",
        ]);
        assert.equal(devUpdate.code, 0, devUpdate.err);
        assert.equal(devUpdate.json.ok, true);
        assert.equal(devUpdate.json.receiverStatus, "verified");
        assert.equal(devUpdate.json.package.version, "0.1.1");

        const rootUpdate = await execCli([
          "update",
          "--tv",
          "inplace-rooted",
          "--ipk",
          ipk011Path,
          "--sha256",
          synth011.sha256,
          "--json",
        ]);
        assert.equal(rootUpdate.code, 0, rootUpdate.err);
        assert.equal(rootUpdate.json.ok, true);
        assert.equal(rootUpdate.json.receiverStatus, "verified");
      } finally {
        workflow.probeHeraldReceiverFn = originalProbe;
      }
      assert.equal(countInstalls(), 2);
      assert.equal(countRemoves(), 0);

      // 3. Regular Web Wizard release update uses dev/install in place with zero dev/remove calls.
      resetSshState();
      await el("installReleaseBtn").listeners.click();
      await waitForJobsDone();
      const jobs = Array.from(server.jobs.values());
      assert.equal(jobs.at(-1).status, "done", jobs.at(-1).error);
      assert.equal(countInstalls(), 1);
      assert.equal(countRemoves(), 0);

      // 4. Explicit confirmation in the Web Wizard executes POST /api/tv/uninstall once.
      resetSshState();
      el("uninstallBtn").listeners.click();
      assert.equal(countRemoves(), 0);
      await el("confirmUninstallBtn").listeners.click();
      assert.equal(countRemoves(), 1);
      assert.match(el("actionStatusMsg").textContent, /Uninstalled co\.tbrkr\.herald/);
    } finally {
      await server.close();
    }
  });

  // good-test: caught a real mistake, 2026-12-20
  test("T04 remote_pairing_v1 SFTP bootstrap: workflow, CLI, WebWizard one-time read-and-wipe, expiry, and receiver interop", async () => {
    const bootDataDir = path.join(tmpRoot, "bootstrap-data");
    const workflow = buildTestWorkflow(bootDataDir);

    const execCli = async (argv) => {
      let out = "";
      let err = "";
      const code = await runCli(argv, {
        workflow,
        stdout: { write: (s) => { out += s; } },
        stderr: { write: (s) => { err += s; } },
      });
      assertNoSecrets(out);
      assertNoSecrets(err);
      return { code, out, err, json: out.trim().startsWith("{") ? JSON.parse(out) : null };
    };

    // Pair DevMode TV and enroll rooted TV.
    const pairRes = await execCli([
      "pair-key",
      "--host",
      "127.0.0.1",
      "--tv-id",
      "boot-devmode",
      "--passphrase",
      TEST_PASSPHRASE,
      "--key-port",
      String(keyServerPort),
      "--ssh-port",
      String(devModeSshPort),
      "--json",
    ]);
    assert.equal(pairRes.code, 0, pairRes.err);

    await workflow.enrollRootedTv({
      host: "127.0.0.1",
      tvId: "boot-rooted",
      sshPort: rootSshPort,
      authMode: "root_none",
    });

    // --bootstrap-client without --bootstrap fails closed with exit code 2.
    const badFlagRes = await execCli([
      "install",
      "--tv",
      "boot-devmode",
      "--ipk",
      ipkPath,
      "--bootstrap-client",
      "Home Assistant",
    ]);
    assert.equal(badFlagRes.code, 2);

    // 1. Workflow install with bootstrap=true + progress event redaction check + ordering check.
    fs.writeFileSync(stateFile, JSON.stringify({ sshCalls: [], sftpCalls: [], uploadedFiles: {}, timeline: [] }));
    const progressEvents = [];
    const wfRes = await workflow.install({
      tv: "boot-devmode",
      ipkPath,
      expectedSha256: ipkSha256,
      bootstrap: true,
      bootstrapClient: "Home Assistant",
      onProgress: (ev) => progressEvents.push(ev),
    });

    assert.match(wfRes.bootstrapSecret, /^hb_[A-Za-z0-9_-]{43}$/);
    assert.equal(wfRes.bootstrapExpiresInSeconds, 600);
    assert.equal(wfRes.bootstrapClient, "Home Assistant");

    // Plaintext secret MUST NOT appear in any progress event or SSH/SFTP log or uploaded file.
    assert.equal(JSON.stringify(progressEvents).includes(wfRes.bootstrapSecret), false);
    const sshState = JSON.parse(fs.readFileSync(stateFile, "utf8"));
    assert.equal(JSON.stringify(sshState).includes(wfRes.bootstrapSecret), false);

    const uploadedBoot = sshState.uploadedFiles["/media/developer/.herald-webos/bootstrap.json"];
    assert.ok(uploadedBoot, "Expected SFTP upload to /media/developer/.herald-webos/bootstrap.json");
    assert.ok(uploadedBoot.size <= 1024);
    assert.equal(uploadedBoot.text.includes(wfRes.bootstrapSecret), false);

    const parsedManifest = JSON.parse(uploadedBoot.text);
    const expectedHash = crypto
      .createHash("sha256")
      .update(Buffer.from(`bootstrap\0${wfRes.bootstrapSecret}`, "utf8"))
      .digest("hex");
    assert.equal(parsedManifest.v, 1);
    assert.equal(parsedManifest.hash, expectedHash);
    assert.match(parsedManifest.nonce, /^[0-9a-f]{32}$/);
    assert.equal(parsedManifest.expires_at - parsedManifest.issued_at, 600);
    assert.equal(parsedManifest.client, "Home Assistant");

    // Verify SFTP upload + chmod 0600 happen BEFORE applicationManager/launch.
    const putIdx = sshState.timeline.findIndex((e) => e === "sftp:put:/media/developer/.herald-webos/bootstrap.json");
    const chmodIdx = sshState.timeline.findIndex((e) => e.includes("chmod 0600") && e.includes("bootstrap.json"));
    const launchIdx = sshState.timeline.findIndex((e) => e.includes("com.webos.applicationManager/launch"));
    assert.ok(putIdx >= 0 && chmodIdx > putIdx && launchIdx > chmodIdx, `Unexpected order: ${JSON.stringify(sshState.timeline)}`);

    // Cryptographic interop: feed the exact SFTP-uploaded bootstrap.json into the real webOS receiver AuthStore.
    // The public repository has the installer without the receiver's source.
    if (fs.existsSync(path.join(INSTALLER_ROOT, "..", "receiver"))) {
      const { createRequire } = await import("node:module");
      const cjsRequire = createRequire(import.meta.url);
      const { AuthStore } = cjsRequire("../../receiver/core/auth_store.js");
      const receiverAuth = new AuthStore({ clockMs: () => parsedManifest.issued_at * 1000 });
      assert.equal(receiverAuth.armBootstrapFromJson(uploadedBoot.text), true);
      const redeemed = receiverAuth.redeemRemoteSecret("Home Assistant", wfRes.bootstrapSecret);
      assert.equal(redeemed.method, "bootstrap");
      assert.equal(redeemed.role, "admin");
      assert.equal(receiverAuth.authorize(`Bearer ${redeemed.token}`).name, "Home Assistant");
    }

    // 2. CLI install --bootstrap (human output includes one-time secret and TLS fingerprint; JSON output includes fields).
    const cliHumanRes = await execCli([
      "install",
      "--tv",
      "boot-devmode",
      "--ipk",
      ipkPath,
      "--bootstrap",
      "--bootstrap-client",
      "Home Assistant",
    ]);
    assert.equal(cliHumanRes.code, 0, cliHumanRes.err);
    assert.match(cliHumanRes.out, /One-time pairing secret: hb_[A-Za-z0-9_-]{43}/);
    assert.ok(cliHumanRes.out.includes(heraldCertSha256));

    // Rooted install with --elevate --install-initd --bootstrap uploads to /home/root/.herald-webos BEFORE init.d restart.
    fs.writeFileSync(stateFile, JSON.stringify({ sshCalls: [], sftpCalls: [], uploadedFiles: {}, timeline: [] }));
    const cliRootRes = await execCli([
      "install",
      "--tv",
      "boot-rooted",
      "--ipk",
      ipkPath,
      "--elevate",
      "--install-initd",
      "--bootstrap",
      "--json",
    ]);
    assert.equal(cliRootRes.code, 0, cliRootRes.err);
    assert.match(cliRootRes.json.bootstrapSecret, /^hb_[A-Za-z0-9_-]{43}$/);
    const rootState = JSON.parse(fs.readFileSync(stateFile, "utf8"));
    const rootPutIdx = rootState.timeline.findIndex((e) => e === "sftp:put:/home/root/.herald-webos/bootstrap.json");
    const rootChmodIdx = rootState.timeline.findIndex((e) => e.includes("chmod 0600") && e.includes("bootstrap.json"));
    const rootInitdIdx = rootState.timeline.findIndex((e) => e.includes("herald-receiver") && e.includes("restart"));
    assert.ok(rootPutIdx >= 0 && rootChmodIdx > rootPutIdx && rootInitdIdx > rootChmodIdx);

    // 3. WebWizardServer one-time read-and-wipe & 10-minute expiry & input validation.
    let fakeNowMs = 1_797_600_000_000;
    const server = new WebWizardServer({
      workflow,
      ingress: false,
      bindHost: "127.0.0.1",
      port: 0,
      clockMs: () => fakeNowMs,
    });
    const addr = await server.start();
    const csrf = { "X-Herald-Wizard": "1" };
    const jsonCsrf = { "X-Herald-Wizard": "1", "Content-Type": "application/json" };

    const pollJobDone = async (jobId) => {
      for (let i = 0; i < 60; i += 1) {
        const jr = await httpRequestRaw(addr.port, { method: "GET", path: `/api/jobs/${encodeURIComponent(jobId)}` });
        assert.equal(jr.status, 200);
        if (jr.json.job.status === "done" || jr.json.job.status === "failed") {
          return jr.json.job;
        }
        await new Promise((r) => setTimeout(r, 30));
      }
      throw new Error(`Timed out polling job ${jobId}`);
    };

    try {
      // Validation errors return 400 immediately.
      const badClientRes = await httpRequestRaw(addr.port, {
        method: "POST",
        path: "/api/install",
        headers: jsonCsrf,
        body: JSON.stringify({ tv: "boot-devmode", bootstrap: true, bootstrapClient: "x".repeat(65) }),
      });
      assert.equal(badClientRes.status, 400);
      assert.equal(badClientRes.json.code, "INVALID_ARGUMENT");

      const clientWithoutBootRes = await httpRequestRaw(addr.port, {
        method: "POST",
        path: "/api/install",
        headers: jsonCsrf,
        body: JSON.stringify({ tv: "boot-devmode", bootstrap: false, bootstrapClient: "Home Assistant" }),
      });
      assert.equal(clientWithoutBootRes.status, 400);
      assert.equal(clientWithoutBootRes.json.code, "INVALID_ARGUMENT");

      // JSON POST /api/install with bootstrap=true returns secret ONCE on first done poll, then wipes it.
      const bootStart = await httpRequestRaw(addr.port, {
        method: "POST",
        path: "/api/install",
        headers: jsonCsrf,
        body: JSON.stringify({
          tv: "boot-devmode",
          repo: "iwinties/herald",
          profile: "overlay",
          bootstrap: true,
          bootstrapClient: "Home Assistant",
        }),
      });
      assert.equal(bootStart.status, 202);
      const firstDone = await pollJobDone(bootStart.json.jobId);
      assert.equal(firstDone.status, "done", firstDone.error);
      assert.match(firstDone.result.bootstrapSecret, /^hb_[A-Za-z0-9_-]{43}$/);
      assert.equal(firstDone.result.bootstrapExpiresInSeconds, 600);
      assert.equal(firstDone.result.bootstrapClient, "Home Assistant");
      // Secret must NEVER appear in job progress events.
      assert.equal(JSON.stringify(firstDone.events).includes(firstDone.result.bootstrapSecret), false);

      // Second GET /api/jobs/<id> MUST NOT return bootstrapSecret.
      const secondPoll = await httpRequestRaw(addr.port, {
        method: "GET",
        path: `/api/jobs/${encodeURIComponent(bootStart.json.jobId)}`,
      });
      assert.equal(secondPoll.status, 200);
      assert.equal(secondPoll.json.job.status, "done");
      assert.equal(Object.hasOwn(secondPoll.json.job.result, "bootstrapSecret"), false);
      assert.equal(secondPoll.text.includes(firstDone.result.bootstrapSecret), false);

      // Multipart upload with bootstrap=true also returns secret once and wipes.
      const boundary = "----HeraldWebosBootBoundary99";
      const mpBody = buildMultipartPayload(boundary, [
        { name: "tv", data: "boot-devmode" },
        { name: "bootstrap", data: "true" },
        { name: "bootstrapClient", data: "Wizard HA" },
        { name: "ipk", filename: "co.tbrkr.herald_0.1.0_all.ipk", contentType: "application/octet-stream", data: ipkBuf },
      ]);
      const mpStart = await httpRequestRaw(addr.port, {
        method: "POST",
        path: "/api/install",
        headers: { ...csrf, "Content-Type": `multipart/form-data; boundary=${boundary}` },
        body: mpBody,
      });
      assert.equal(mpStart.status, 202);
      const mpFirst = await pollJobDone(mpStart.json.jobId);
      assert.equal(mpFirst.status, "done", mpFirst.error);
      assert.match(mpFirst.result.bootstrapSecret, /^hb_[A-Za-z0-9_-]{43}$/);
      assert.equal(mpFirst.result.bootstrapClient, "Wizard HA");
      const mpSecond = await httpRequestRaw(addr.port, {
        method: "GET",
        path: `/api/jobs/${encodeURIComponent(mpStart.json.jobId)}`,
      });
      assert.equal(Object.hasOwn(mpSecond.json.job.result, "bootstrapSecret"), false);

      // Unread bootstrapSecret expires and is wiped after 10 minutes.
      const expStart = await httpRequestRaw(addr.port, {
        method: "POST",
        path: "/api/install",
        headers: jsonCsrf,
        body: JSON.stringify({
          tv: "boot-devmode",
          repo: "iwinties/herald",
          profile: "overlay",
          bootstrap: true,
        }),
      });
      assert.equal(expStart.status, 202);
      // Wait for background job to finish WITHOUT polling /api/jobs/<id>.
      for (let i = 0; i < 60; i += 1) {
        const rec = server.jobs.get(expStart.json.jobId);
        if (rec && rec.status === "done") {
          break;
        }
        await new Promise((r) => setTimeout(r, 30));
      }
      assert.equal(server.jobs.get(expStart.json.jobId).status, "done");
      assert.equal(server._bootstrapSecrets.has(expStart.json.jobId), true);
      // Advance clock by 10 minutes -> first poll MUST NOT return bootstrapSecret.
      fakeNowMs += 600_000;
      const expiredPoll = await httpRequestRaw(addr.port, {
        method: "GET",
        path: `/api/jobs/${encodeURIComponent(expStart.json.jobId)}`,
      });
      assert.equal(expiredPoll.status, 200);
      assert.equal(Object.hasOwn(expiredPoll.json.job.result, "bootstrapSecret"), false);
      assert.equal(server._bootstrapSecrets.has(expStart.json.jobId), false);
    } finally {
      await server.close();
    }
  });
});

// ---------------------------------------------------------------------------
// 3. Static wwwroot zero-CDN/Ingress safety & HA Add-on packaging audits
// ---------------------------------------------------------------------------

describe("T03 wwwroot zero-CDN & HA Add-on packaging invariants", () => {
  test("wwwroot assets have zero external URLs, zero leading /api/ paths, and zero inline scripts/styles", () => {
    const wwwroot = path.join(INSTALLER_ROOT, "app/wwwroot");
    for (const filename of ["index.html", "app.js", "style.css"]) {
      const content = fs.readFileSync(path.join(wwwroot, filename), "utf8");
      assert.equal(/https?:\/\//i.test(content), false, `${filename} contains forbidden external URL`);
      assert.equal(/["'`]\/api\//.test(content), false, `${filename} contains leading /api/ path (breaks HA Ingress)`);
    }

    const html = fs.readFileSync(path.join(wwwroot, "index.html"), "utf8");
    assert.match(html, /href="\.\/style\.css"/);
    assert.match(html, /src="\.\/app\.js"/);
    assert.equal(/<style\b/i.test(html), false, "index.html must not contain inline <style>");
    assert.equal(/\son[a-z]+\s*=/i.test(html), false, "index.html must not contain inline event handlers");
    assert.equal(/<script(?![^>]*\bsrc="\.\/app\.js")/i.test(html), false, "index.html must not contain inline <script>");
  });

  test("HA add-on metadata, icon byte-identity, and Dockerfile COPY contexts are valid", () => {
    const addonDir = path.join(INSTALLER_ROOT, "ha-addon/herald_webos_installer");
    const repoIcon = fs.readFileSync(path.join(REPO_ROOT, "custom_components/herald/brand/icon.png"));
    const addonIcon = fs.readFileSync(path.join(addonDir, "icon.png"));
    assert.equal(Buffer.compare(repoIcon, addonIcon), 0, "Add-on icon.png must match brand icon.png byte-for-byte");

    const configYaml = fs.readFileSync(path.join(addonDir, "config.yaml"), "utf8");
    for (const required of [
      'slug: "herald_webos_installer"',
      'image: "ghcr.io/iwinties/herald-webos-installer-{arch}"',
      "boot: auto",
      "ingress: true",
      "ingress_port: 8098",
      "host_network: true",
      "devmode_renew_interval_hours: 24",
    ]) {
      assert.ok(configYaml.includes(required), `config.yaml missing: ${required}`);
    }
    // The Samsung Tizen installer add-on owns 8099; both use host_network on one Home Assistant host.
    assert.equal(configYaml.includes("ingress_port: 8099"), false);
    const runSh = fs.readFileSync(path.join(addonDir, "run.sh"), "utf8");
    assert.ok(runSh.includes("--port 8098"), "run.sh must listen on the Ingress port 8098");
    const tizenConfig = fs.readFileSync(
      path.join(REPO_ROOT, "tizen/installer/ha-addon/herald_tizen_installer/config.yaml"),
      "utf8",
    );
    assert.ok(tizenConfig.includes("ingress_port: 8099"), "Tizen add-on keeps 8099");

    // The Supervisor-discoverable top-level copy must match the add-on source byte for byte.
    const publicAddonDir = path.join(REPO_ROOT, "herald_webos_installer");
    const listFiles = (dir) => fs.readdirSync(dir, { recursive: true })
      .filter((rel) => fs.statSync(path.join(dir, rel)).isFile())
      .sort();
    assert.deepEqual(listFiles(publicAddonDir), listFiles(addonDir));
    for (const rel of listFiles(addonDir)) {
      assert.equal(
        Buffer.compare(fs.readFileSync(path.join(addonDir, rel)), fs.readFileSync(path.join(publicAddonDir, rel))),
        0,
        `herald_webos_installer/${rel} differs from ha-addon/herald_webos_installer/${rel}`,
      );
    }

    // Verify Supervisor-context Dockerfile only COPYs local paths within ha-addon/herald_webos_installer/
    const addonDockerfile = fs.readFileSync(path.join(addonDir, "Dockerfile"), "utf8");
    const copyLines = addonDockerfile
      .split("\n")
      .map((l) => l.trim())
      .filter((l) => /^COPY\s+/i.test(l) && !/--from=/i.test(l));
    assert.ok(copyLines.length >= 1);
    for (const line of copyLines) {
      const tokens = line.split(/\s+/).slice(1).filter((t) => !t.startsWith("--"));
      for (const src of tokens.slice(0, -1)) {
        const resolved = path.resolve(addonDir, src);
        assert.ok(resolved.startsWith(addonDir + path.sep), `COPY escapes context: ${line}`);
        assert.ok(fs.existsSync(resolved), `COPY source missing: ${src}`);
      }
    }

    // Verify zero node_modules and zero npm deps
    assert.equal(fs.existsSync(path.join(INSTALLER_ROOT, "node_modules")), false);
    const pkg = JSON.parse(fs.readFileSync(path.join(INSTALLER_ROOT, "package.json"), "utf8"));
    assert.equal(Object.keys(pkg.dependencies || {}).length, 0);
    assert.equal(Object.keys(pkg.devDependencies || {}).length, 0);
  });
});

// ---------------------------------------------------------------------------
// 4. Web Wizard readiness and install result show the CLI's three status lines
// ---------------------------------------------------------------------------

describe("Web Wizard 3-line status summary", () => {
  const daemon = summarizeInstallerState({
    installed: true,
    installedDetail: "co.tbrkr.herald v0.1.0",
    mode: "devmode",
    hasSessionToken: true,
    renewalRunning: true,
    renewalIntervalHours: 24,
  });

  test("statusSummaryLines keeps workflow lines verbatim and falls back to the three booleans", () => {
    const { statusSummaryLines } = loadWizardScript();
    assert.deepEqual(Array.from(statusSummaryLines(daemon)), daemon.statusLines);
    assert.deepEqual(Array.from(statusSummaryLines({ statusLines: ["", 3, ...daemon.statusLines] })), daemon.statusLines);

    assert.deepEqual(Array.from(statusSummaryLines({ installed: true, autoRenewalActive: true, bootPersistenceEnabled: false })), [
      "Installed: yes",
      "Automatic DevMode renewal: active",
      "Boot persistence: off",
    ]);
    assert.deepEqual(
      Array.from(statusSummaryLines({ installed: false, autoRenewalActive: false, bootPersistenceEnabled: null, profile: { mode: "homebrew_root" } })),
      ["Installed: not detected", "Automatic DevMode renewal: not needed", "Boot persistence: not checked"],
    );
    assert.deepEqual(Array.from(statusSummaryLines({ installed: true, autoRenewalActive: false, mode: "devmode" }))[1], "Automatic DevMode renewal: inactive");

    // Scan results and errors carry no install facts, so nothing is rendered.
    for (const empty of [null, undefined, "x", {}, { readinessState: "devmode_ready", host: "192.0.2.50" }]) {
      assert.equal(statusSummaryLines(empty).length, 0);
    }
  });

  test("readiness panel renders the three lines after the port grid and hides them when absent", () => {
    const wizard = loadWizardScript();
    wizard.renderReadiness({ host: "192.0.2.50", readinessState: "herald_installed", herald: { ok: true }, ...daemon });
    const panel = wizard.element("readinessPanel");
    assert.equal(panel.classList.contains("hidden"), false);
    assert.equal(panel.children[0].textContent, "192.0.2.50 · Herald Installed");
    assert.equal(panel.children[1].className, "port-grid");
    const summary = panel.children[2];
    assert.equal(summary.className, "status-summary");
    assert.equal(summary.attributes["aria-label"], "Installer status");
    assert.deepEqual(renderedLines(summary), daemon.statusLines);
    assert.ok(summary.children.every((row) => row.className === "status-line"));

    wizard.renderReadiness({ host: "192.0.2.51", readinessState: "devmode_ready" });
    assert.equal(panel.children.some((c) => c.className === "status-summary"), false);
    assert.equal(/\u2014/.test(panel.children[0].textContent), false);
  });

  test("a finished install job shows its three lines; a later failed job clears them", async () => {
    const rooted = summarizeInstallerState({
      installed: true,
      installedDetail: "co.tbrkr.herald v0.1.0",
      mode: "homebrew_root",
      bootPersistenceEnabled: true,
    });
    const job = (status, extra) => ({ ok: true, job: { id: "job-1", status, events: [{ stage: "done", message: "Completed" }], ...extra } });
    const settle = async () => {
      for (let i = 0; i < 10; i += 1) {
        await new Promise((resolve) => setImmediate(resolve));
      }
    };

    const wizard = loadWizardScript({
      responses: {
        "./api/jobs/job-1": job("done", { result: { ok: true, host: "192.0.2.60", mode: "homebrew_root", ...rooted } }),
        "./api/tvs": { ok: true, tvs: [] },
        "./api/devmode/status": { ok: true, running: true, intervalHours: 24, tvs: [] },
      },
    });
    const lines = wizard.element("installStatusLines");
    lines.classList.add("hidden");
    wizard.pollJob("job-1");
    await settle();
    assert.equal(wizard.element("progressLabel").textContent, "Package installed.");
    const pending = loadWizardScript({
      responses: {
        "./api/jobs/job-1": job("done", { result: { receiverStatus: "pending", attention: "Restart Herald." } }),
        "./api/tvs": { ok: true, tvs: [] },
        "./api/devmode/status": { ok: true, running: true, intervalHours: 24, tvs: [] },
      },
    });
    pending.pollJob("job-1");
    await settle();
    assert.equal(pending.element("progressLabel").textContent, "Restart Herald.");
    assert.equal(pending.element("progressBar").classList.contains("ok"), false);
    const repair = loadWizardScript({
      responses: {
        "./api/jobs/job-1": job("done", { result: { receiverStatus: "verified", updateStatus: "repair" } }),
        "./api/tvs": { ok: true, tvs: [] },
        "./api/devmode/status": { ok: true, running: true, intervalHours: 24, tvs: [] },
      },
    });
    repair.pollJob("job-1");
    await settle();
    assert.match(repair.element("progressLabel").textContent, /Updates remain paused/);
    assert.equal(repair.element("progressBar").classList.contains("ok"), false);
    assert.equal(lines.classList.contains("hidden"), false);
    assert.deepEqual(renderedLines(lines), rooted.statusLines);
    assert.deepEqual(renderedLines(lines), [
      "Installed: yes (co.tbrkr.herald v0.1.0)",
      "Automatic DevMode renewal: not needed (rooted Homebrew Channel TVs do not use the Developer Mode timer)",
      "Boot persistence: on (rooted webosbrew init.d starts Herald at boot)",
    ]);

    const failing = loadWizardScript({
      responses: { "./api/jobs/job-1": job("failed", { errorCode: "SSH_FAILED", error: "boom" }) },
    });
    const stale = failing.element("installStatusLines");
    failing.renderStatusSummary(stale, daemon);
    assert.equal(stale.children.length, 3);
    failing.pollJob("job-1");
    await settle();
    assert.match(failing.element("progressLabel").textContent, /^Install failed \(SSH_FAILED\)/);
    assert.equal(stale.children.length, 0);
    assert.equal(stale.classList.contains("hidden"), true);
  });

  test("index.html reserves the install status block next to the progress label and omits unproven bootstrap checkbox", () => {
    const html = fs.readFileSync(path.join(INSTALLER_ROOT, "app/wwwroot/index.html"), "utf8");
    assert.match(
      html,
      /id="progressLabel"[^>]*><\/div>\s*<div id="installStatusLines" class="status-summary hidden" role="status" aria-label="Installer status"><\/div>/,
    );
    assert.equal(html.includes('id="bootstrapPairing"'), false, "unproven DevMode bootstrap checkbox must stay hidden in wizard UI");
  });

  test("Store completion clears previous pairing data and a profile change updates applicable controls", async () => {
    const wizard = loadWizardScript({ responses: {
      "./api/jobs/store": { ok: true, job: { id: "store", status: "done", events: [],
        result: { host: "192.0.2.60", receiverStatus: "not_applicable", herald: null } } },
      "./api/tvs": { ok: true, tvs: [] },
      "./api/devmode/status": { ok: true, tvs: [] },
    } });
    wizard.bindEvents();
    const panel = wizard.element("pairPanel");
    wizard.renderPairPanel({ ok: true, certSha256: "a".repeat(64) }, "192.0.2.60", { bootstrapSecret: "old-value" });
    assert.match(renderedLines(panel).join(" "), /old-value/);
    wizard.pollJob("store");
    await new Promise(resolve => setImmediate(resolve));
    assert.doesNotMatch(renderedLines(panel).join(" "), /old-value|Fingerprint|Verified Herald/);
    assert.match(renderedLines(panel).join(" "), /no receiver/);
    const profile = wizard.element("ipkProfile");
    wizard.element("releaseRepo").value = "Iwinties/Herald";
    wizard.element("tabRooted").listeners.click();
    profile.value = "store";
    profile.listeners.change();
    assert.ok(wizard.element("installReleaseBtn").disabled);
    assert.ok(wizard.element("installInitdAfterInstall").disabled);
    profile.value = "overlay";
    profile.listeners.change();
    assert.equal(wizard.element("autoUpdates").disabled, false);
  });

  test("renderPairPanel shows short fingerprint, phone-first Companion handoff, permission-denied ping note, and serialized pollJob", async () => {
    const wizard = loadWizardScript();
    const sha = "abcdef0123456789".repeat(4);
    wizard.renderPairPanel(
      { ok: true, edition: "webos", version: "0.1.1", certSha256: sha },
      "192.0.2.50",
      { bootstrapSecret: "hb_" + "A".repeat(43), bootstrapExpiresInSeconds: 600 },
    );
    const panel = wizard.element("pairPanel");
    const text = panel.children.map((c) => c.textContent).join("\n");
    assert.ok(text.includes("ABCD-EF01-2345-6789"), "must render short grouped fingerprint");
    assert.ok(text.includes("hb_" + "A".repeat(43)), "must render one-time bootstrap secret when provided");
    assert.ok(text.includes("192.0.2.50"), "must include TV host for manual HA/phone entry");
    assert.ok(text.includes("Your phone starts pairing"), "phone handoff must describe phone-first Companion flow");
    assert.equal(text.includes("Settings -> Pair Companion Phone"), false, "must NOT tell users to initiate phone pairing from TV first");

    wizard.renderPairPanel(
      { ok: false, error: "ECONNREFUSED" },
      "192.0.2.50",
      { servicePing: { ok: false, permissionDenied: false, error: "Service not registered" } },
    );
    const errText = panel.children.map((c) => c.textContent).join("\n");
    assert.ok(errText.includes("ECONNREFUSED"));
    assert.ok(errText.includes("Service not registered"));

    wizard.renderPairPanel(
      { ok: false, error: "ECONNREFUSED" },
      "192.0.2.50",
      { servicePing: { ok: false, permissionDenied: true, error: "Denied method call" } },
    );
    const deniedText = panel.children.map((c) => c.textContent).join("\n");
    assert.ok(deniedText.includes("normal for private Luna methods"));

    // Serialized pollJob must not issue overlapping requests that consume & wipe a one-time secret
    let intervalFn = null;
    let fetchCalls = 0;
    let resolveFirst = null;
    const secret = "hb_" + "B".repeat(43);
    const serialWizard = loadWizardScript({
      setIntervalImpl: (fn) => { intervalFn = fn; return 42; },
      fetchImpl: async (relPath) => {
        if (relPath === "./api/jobs/job-race") {
          fetchCalls += 1;
          if (fetchCalls === 1) {
            return await new Promise((resolve) => { resolveFirst = resolve; });
          }
          return {
            ok: true,
            status: 200,
            text: async () => JSON.stringify({
              ok: true,
              job: { id: "job-race", status: "done", events: [{ stage: "done", message: "Done" }], result: { ok: true, host: "192.0.2.50", herald: { ok: true, certSha256: sha } } },
            }),
          };
        }
        return { ok: true, status: 200, text: async () => JSON.stringify({ ok: true, tvs: [], running: true, intervalHours: 24 }) };
      },
    });
    serialWizard.pollJob("job-race");
    assert.equal(fetchCalls, 1);
    // Fire interval tick while first request is still in flight -> MUST be skipped!
    intervalFn();
    assert.equal(fetchCalls, 1, "overlapping poll tick must not fire while request is in flight");
    resolveFirst({
      ok: true,
      status: 200,
      text: async () => JSON.stringify({
        ok: true,
        job: {
          id: "job-race",
          status: "done",
          events: [{ stage: "done", message: "Done" }],
          result: { ok: true, host: "192.0.2.50", herald: { ok: true, certSha256: sha }, bootstrapSecret: secret, bootstrapExpiresInSeconds: 600 },
        },
      }),
    });
    for (let i = 0; i < 10; i += 1) {
      await new Promise((resolve) => setImmediate(resolve));
    }
    const finalPairText = serialWizard.element("pairPanel").children.map((c) => c.textContent).join("\n");
    assert.ok(finalPairText.includes(secret), "one-time bootstrap secret must remain rendered without being wiped by a duplicate poll");
  });
});
