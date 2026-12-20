// Apache-2.0 offline node:test suite for webOS discovery, readiness classification,
// DevMode RSA key store, and automated DevMode session renewal.

import assert from "node:assert/strict";
import { execFile } from "node:child_process";
import crypto from "node:crypto";
import dgram from "node:dgram";
import fs from "node:fs";
import http from "node:http";
import https from "node:https";
import net from "node:net";
import os from "node:os";
import path from "node:path";
import test from "node:test";
import { fileURLToPath } from "node:url";
import { promisify } from "node:util";

const execFileAsync = promisify(execFile);
const KEY_STORE_MODULE_URL = new URL("../devmode/key_store.mjs", import.meta.url).href;

import {
  TV_READINESS_STATES,
  buildMdnsPtrQuery,
  classifyTvReadiness,
  getLocalLanAddresses,
  parseMdnsPacket,
  parseSsdpResponse,
  probeDevModeKeyServer,
  probeHeraldReceiver,
  probeSsapEndpoint,
  probeTcpPort,
  probeTvHost,
  scanNetwork,
} from "../discovery/tv_discovery.mjs";

import {
  TV_ID_REGEX,
  TvProfileStore,
  decryptWebosRsaPem,
  fetchWebosRsaPem,
  validatePassphrase,
  validateTvId,
} from "../devmode/key_store.mjs";

import {
  DEVMODE_SESSION_ENDPOINTS,
  DevModeRenewalScheduler,
  DevModeSessionClient,
  parseRemainTime,
  validateSessionToken,
} from "../devmode/session_renewer.mjs";

// ---------------------------------------------------------------------------
// Pure-Node self-signed X.509 certificate generator for offline HTTPS mocks
// ---------------------------------------------------------------------------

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
  let buf;
  if (Buffer.isBuffer(bufOrNum)) {
    buf = bufOrNum;
  } else if (bufOrNum === 0) {
    buf = Buffer.from([0]);
  } else {
    const arr = [];
    let n = bufOrNum;
    while (n > 0) {
      arr.unshift(n & 0xff);
      n = Math.floor(n / 256);
    }
    buf = Buffer.from(arr);
  }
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

function derBitString(buf) {
  return derTag(0x03, Buffer.concat([Buffer.from([0x00]), buf]));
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

function derUtcTime(date) {
  const pad = (n) => String(n).padStart(2, "0");
  const yy = pad(date.getUTCFullYear() % 100);
  const mm = pad(date.getUTCMonth() + 1);
  const dd = pad(date.getUTCDate());
  const hh = pad(date.getUTCHours());
  const mi = pad(date.getUTCMinutes());
  const ss = pad(date.getUTCSeconds());
  return derTag(0x17, Buffer.from(`${yy}${mm}${dd}${hh}${mi}${ss}Z`, "ascii"));
}

function generateSelfSignedCert(commonName = "Herald Test TV") {
  const { publicKey, privateKey } = crypto.generateKeyPairSync("ec", {
    namedCurve: "prime256v1",
  });
  const spkiDer = publicKey.export({ type: "spki", format: "der" });
  const keyPem = privateKey.export({ type: "pkcs8", format: "pem" });

  // ecdsa-with-SHA256: 1.2.840.10045.4.3.2
  const sigAlg = derSequence([derOid("1.2.840.10045.4.3.2")]);
  const serial = derInteger(crypto.randomBytes(8));
  const cnAttr = derSequence([
    derOid("2.5.4.3"),
    derTag(0x0c, Buffer.from(commonName, "utf8")),
  ]);
  const name = derSequence([derSet([cnAttr])]);

  const notBefore = new Date(Date.now() - 60_000);
  const notAfter = new Date(Date.now() + 365 * 86_400_000);
  const validity = derSequence([derUtcTime(notBefore), derUtcTime(notAfter)]);

  const tbs = derSequence([
    derTag(0xa0, derInteger(2)), // v3
    serial,
    sigAlg,
    name,
    validity,
    name,
    spkiDer,
  ]);

  const signature = crypto.sign("sha256", tbs, privateKey);
  const certDer = derSequence([tbs, sigAlg, derBitString(signature)]);
  const b64 = certDer.toString("base64").match(/.{1,64}/g).join("\n");
  const certPem = `-----BEGIN CERTIFICATE-----\n${b64}\n-----END CERTIFICATE-----\n`;
  const certSha256 = crypto.createHash("sha256").update(certDer).digest("hex").toLowerCase();
  const pinSha256 = crypto.createHash("sha256").update(spkiDer).digest("base64");

  return { certPem, keyPem, certDer, certSha256, pinSha256 };
}

function createTempDir(prefix) {
  return fs.mkdtempSync(path.join(os.tmpdir(), prefix));
}

function listenServer(server, host = "127.0.0.1") {
  return new Promise((resolve, reject) => {
    server.once("error", reject);
    server.listen(0, host, () => {
      server.off("error", reject);
      const addr = server.address();
      resolve(addr.port);
    });
  });
}

function closeServer(server) {
  return new Promise((resolve) => {
    if (!server) {
      resolve();
      return;
    }
    server.close(() => resolve());
  });
}

async function allocateClosedPort() {
  const srv = net.createServer();
  const port = await listenServer(srv);
  await closeServer(srv);
  return port;
}

// Build a synthetic RFC 6762 mDNS response packet with PTR, SRV, TXT, and A records
// exercising DNS compression pointers.
function buildMockMdnsResponse({
  instanceLabel = "LivingRoomTV",
  targetHost = "livingroom-tv.local",
  ipv4 = "10.0.1.55",
  port = 7979,
  txtPairs = ["id=tv-001", "version=0.1.0", "edition=webos", "port=7979"],
}) {
  const chunks = [];
  const header = Buffer.alloc(12);
  header.writeUInt16BE(0, 0);
  header.writeUInt16BE(0x8400, 2); // Standard response, authoritative
  header.writeUInt16BE(0, 4); // QDCOUNT
  header.writeUInt16BE(1, 6); // ANCOUNT (PTR)
  header.writeUInt16BE(0, 8); // NSCOUNT
  header.writeUInt16BE(3, 10); // ARCOUNT (SRV, TXT, A)
  chunks.push(header);

  const encodeLabels = (name) => {
    const parts = [];
    for (const label of name.split(".")) {
      const b = Buffer.from(label, "utf8");
      parts.push(Buffer.from([b.length]), b);
    }
    parts.push(Buffer.from([0]));
    return Buffer.concat(parts);
  };

  // Offset 12: "_herald._tcp.local"
  const serviceNameOffset = 12;
  const serviceNameBuf = encodeLabels("_herald._tcp.local");
  chunks.push(serviceNameBuf);

  // PTR RR header + RDATA (<instanceLabel> + compression pointer to serviceNameOffset)
  const instanceLabelBuf = Buffer.concat([
    Buffer.from([Buffer.byteLength(instanceLabel, "utf8")]),
    Buffer.from(instanceLabel, "utf8"),
  ]);
  const ptrToService = Buffer.from([0xc0 | ((serviceNameOffset >> 8) & 0x3f), serviceNameOffset & 0xff]);
  const ptrRdata = Buffer.concat([instanceLabelBuf, ptrToService]);

  const ptrMeta = Buffer.alloc(10);
  ptrMeta.writeUInt16BE(12, 0); // PTR
  ptrMeta.writeUInt16BE(1, 2); // IN
  ptrMeta.writeUInt32BE(120, 4);
  ptrMeta.writeUInt16BE(ptrRdata.length, 8);
  chunks.push(ptrMeta);

  const instanceNameOffset = Buffer.concat(chunks).length;
  chunks.push(ptrRdata);

  const ptrToInstance = Buffer.from([
    0xc0 | ((instanceNameOffset >> 8) & 0x3f),
    instanceNameOffset & 0xff,
  ]);

  // SRV RR (Additional #1)
  const targetNameBuf = encodeLabels(targetHost);
  const srvRdataPrefix = Buffer.alloc(6);
  srvRdataPrefix.writeUInt16BE(0, 0); // priority
  srvRdataPrefix.writeUInt16BE(0, 2); // weight
  srvRdataPrefix.writeUInt16BE(port, 4);
  const srvRdata = Buffer.concat([srvRdataPrefix, targetNameBuf]);
  const srvMeta = Buffer.alloc(10);
  srvMeta.writeUInt16BE(33, 0); // SRV
  srvMeta.writeUInt16BE(0x8001, 2); // IN + cache-flush
  srvMeta.writeUInt32BE(120, 4);
  srvMeta.writeUInt16BE(srvRdata.length, 8);
  chunks.push(ptrToInstance, srvMeta);
  const targetNameOffset = Buffer.concat(chunks).length + 6;
  chunks.push(srvRdata);

  // TXT RR (Additional #2)
  const txtParts = txtPairs.map((pair) => {
    const b = Buffer.from(pair, "utf8");
    return Buffer.concat([Buffer.from([b.length]), b]);
  });
  const txtRdata = Buffer.concat(txtParts);
  const txtMeta = Buffer.alloc(10);
  txtMeta.writeUInt16BE(16, 0); // TXT
  txtMeta.writeUInt16BE(0x8001, 2);
  txtMeta.writeUInt32BE(120, 4);
  txtMeta.writeUInt16BE(txtRdata.length, 8);
  chunks.push(ptrToInstance, txtMeta, txtRdata);

  // A RR (Additional #3) using compression pointer to targetNameOffset
  const ptrToTarget = Buffer.from([
    0xc0 | ((targetNameOffset >> 8) & 0x3f),
    targetNameOffset & 0xff,
  ]);
  const aRdata = Buffer.from(ipv4.split(".").map((n) => Number.parseInt(n, 10)));
  const aMeta = Buffer.alloc(10);
  aMeta.writeUInt16BE(1, 0); // A
  aMeta.writeUInt16BE(0x8001, 2);
  aMeta.writeUInt32BE(120, 4);
  aMeta.writeUInt16BE(4, 8);
  chunks.push(ptrToTarget, aMeta, aRdata);

  return Buffer.concat(chunks);
}

// ---------------------------------------------------------------------------
// 1. LAN interface filtering, SSDP/mDNS parsing, and scanNetwork tests
// ---------------------------------------------------------------------------

test("getLocalLanAddresses filters internal, link-local, and virtual bridge interfaces with fallback", () => {
  const mixed = {
    lo: [{ address: "127.0.0.1", family: "IPv4", internal: true }],
    docker0: [{ address: "172.17.0.1", family: "IPv4", internal: false }],
    "br-12345": [{ address: "172.18.0.1", family: "IPv4", internal: false }],
    veth0abc: [{ address: "10.88.0.5", family: "IPv4", internal: false }],
    tun0: [{ address: "10.99.0.1", family: "IPv4", internal: false }],
    eth0: [
      { address: "169.254.10.20", family: "IPv4", internal: false },
      { address: "10.0.50.10", family: "IPv4", internal: false },
      { address: "fe80::1", family: "IPv6", internal: false },
    ],
  };
  assert.deepEqual(getLocalLanAddresses(mixed), ["10.0.50.10"]);

  const virtualOnly = {
    lo: [{ address: "127.0.0.1", family: "IPv4", internal: true }],
    docker0: [{ address: "172.17.0.1", family: "IPv4", internal: false }],
    virbr0: [{ address: "10.0.122.1", family: "IPv4", internal: false }],
  };
  assert.deepEqual(getLocalLanAddresses(virtualOnly), ["172.17.0.1", "10.0.122.1"]);
});

test("SSDP and RFC 6762 mDNS packet building and parsing handle valid and malformed inputs", () => {
  const ssdpWebOs = [
    "HTTP/1.1 200 OK",
    "CACHE-CONTROL: max-age=1800",
    "LOCATION: http://10.0.1.44:1744/desc.xml",
    "SERVER: WebOS/6.3.0 UPnP/1.0 LGE WebOS TV/1.0",
    "ST: urn:lge-com:service:webos-second-screen:1",
    "USN: uuid:11111111-2222-3333-4444-555555555555::urn:lge-com:service:webos-second-screen:1",
    "",
    "",
  ].join("\r\n");
  const parsedSsdp = parseSsdpResponse(ssdpWebOs, "10.0.1.44");
  assert.equal(parsedSsdp.host, "10.0.1.44");
  assert.equal(parsedSsdp.isWebOsHint, true);
  assert.equal(parsedSsdp.st, "urn:lge-com:service:webos-second-screen:1");
  assert.equal(parseSsdpResponse("NOT HTTP GARBAGE", "10.0.1.44"), null);

  const query = buildMdnsPtrQuery("_herald._tcp.local");
  assert.equal(query.readUInt16BE(4), 1); // QDCOUNT = 1
  assert.equal(query.readUInt16BE(query.length - 4), 12); // QTYPE = PTR

  const mdnsResp = buildMockMdnsResponse({
    instanceLabel: "DenLG",
    targetHost: "den-lg.local",
    ipv4: "10.0.1.88",
    port: 7979,
    txtPairs: ["id=herald-webos-88", "version=0.1.0", "edition=webos", "port=7979"],
  });
  const parsedMdns = parseMdnsPacket(mdnsResp);
  assert.equal(parsedMdns.isResponse, true);
  assert.equal(parsedMdns.services.length, 1);
  assert.equal(parsedMdns.services[0].host, "10.0.1.88");
  assert.equal(parsedMdns.services[0].port, 7979);
  assert.equal(parsedMdns.services[0].txt.id, "herald-webos-88");
  assert.equal(parsedMdns.services[0].txt.version, "0.1.0");
  assert.equal(parsedMdns.services[0].txt.edition, "webos");
  assert.equal(parsedMdns.services[0].txt.port, 7979);

  // Pointer compression loop must fail safely without infinite loop
  const loopPkt = Buffer.alloc(16);
  loopPkt.writeUInt16BE(0x8400, 2);
  loopPkt.writeUInt16BE(1, 4); // 1 question
  loopPkt[12] = 0xc0;
  loopPkt[13] = 0x0c; // points right back to offset 12!
  assert.equal(parseMdnsPacket(loopPkt), null);
});

test("scanNetwork discovers loopback mock SSDP + mDNS responders, enforces private-LAN filtering and caps", async () => {
  const ssdpSrv = dgram.createSocket("udp4");
  const mdnsSrv = dgram.createSocket("udp4");

  await new Promise((resolve) => ssdpSrv.bind(0, "127.0.0.1", resolve));
  await new Promise((resolve) => mdnsSrv.bind(0, "127.0.0.1", resolve));
  const ssdpPort = ssdpSrv.address().port;
  const mdnsPort = mdnsSrv.address().port;

  ssdpSrv.on("message", (msg, rinfo) => {
    if (msg.toString("utf8").includes("M-SEARCH")) {
      const reply = Buffer.from(
        [
          "HTTP/1.1 200 OK",
          "LOCATION: http://127.0.0.1:3000/",
          "ST: urn:lge-com:service:webos-second-screen:1",
          "SERVER: WebOS/23 UPnP/1.0 LGE",
          "",
          "",
        ].join("\r\n"),
        "utf8",
      );
      ssdpSrv.send(reply, rinfo.port, rinfo.address);
    }
  });

  mdnsSrv.on("message", (_msg, rinfo) => {
    const reply = buildMockMdnsResponse({
      instanceLabel: "LoopbackTV",
      targetHost: "loopback-tv.local",
      ipv4: "127.0.0.1",
      port: 7979,
      txtPairs: ["id=tv-loop", "version=0.1.0", "edition=webos", "port=7979"],
    });
    mdnsSrv.send(reply, rinfo.port, rinfo.address);
  });

  try {
    const probedHosts = [];
    const scanRes = await scanNetwork({
      timeoutMs: 400,
      maxHosts: 64,
      concurrency: 4,
      ssdpPort,
      mdnsPort,
      ssdpMulticastAddr: "127.0.0.1",
      mdnsMulticastAddr: "127.0.0.1",
      allowLoopback: true,
      storedProfiles: [
        { id: "public-ignored", host: "8.8.8.8", hasKey: false },
        { id: "loop-tv", host: "127.0.0.1", mode: "devmode", hasKey: true },
      ],
      probeFn: async (host, opts) => {
        probedHosts.push(host);
        return {
          host,
          probedAtUtc: new Date().toISOString(),
          readinessState: opts.storedProfile?.hasKey
            ? TV_READINESS_STATES.DEVMODE_READY
            : TV_READINESS_STATES.UNREACHABLE,
          transportState: TV_READINESS_STATES.DEVMODE_READY,
          keyServerActive: false,
          guidanceSteps: [],
        };
      },
    });

    assert.deepEqual(probedHosts, ["127.0.0.1"]);
    assert.equal(scanRes.candidateCount, 1);
    assert.equal(scanRes.tvs.length, 1);
    assert.equal(scanRes.tvs[0].readinessState, TV_READINESS_STATES.DEVMODE_READY);
    assert.deepEqual(scanRes.tvs[0].discoverySources, ["mdns", "ssdp", "stored"]);
    assert.equal(scanRes.tvs[0].mdnsDiscovery.txt.edition, "webos");

    // Verify allowLoopback=false excludes 127.0.0.1 and maxHosts clamps to <= 64
    const manyProfiles = [];
    for (let i = 1; i <= 80; i += 1) {
      manyProfiles.push({ id: `tv-${i}`, host: `10.0.0.${i}` });
    }
    manyProfiles.push({ id: "loop", host: "127.0.0.1" });

    let active = 0;
    let maxObservedConcurrency = 0;
    const capRes = await scanNetwork({
      timeoutMs: 200,
      maxHosts: 999,
      concurrency: 99,
      ssdpPort,
      mdnsPort,
      ssdpMulticastAddr: "127.0.0.1",
      mdnsMulticastAddr: "127.0.0.1",
      allowLoopback: false,
      storedProfiles: manyProfiles,
      probeFn: async (host) => {
        active += 1;
        maxObservedConcurrency = Math.max(maxObservedConcurrency, active);
        await new Promise((r) => setTimeout(r, 5));
        active -= 1;
        return {
          host,
          readinessState: TV_READINESS_STATES.UNREACHABLE,
          transportState: TV_READINESS_STATES.UNREACHABLE,
          keyServerActive: false,
          guidanceSteps: [],
        };
      },
    });
    assert.equal(capRes.candidateCount, 64);
    assert.equal(capRes.truncated, true);
    assert.ok(maxObservedConcurrency <= 8);
    assert.ok(!capRes.tvs.some((t) => t.host === "127.0.0.1"));
  } finally {
    ssdpSrv.close();
    mdnsSrv.close();
  }
});

// ---------------------------------------------------------------------------
// 2. Loopback mock TV probes & all 6 TV_READINESS_STATES classifications
// ---------------------------------------------------------------------------

test("loopback mock TV servers exercise SSAP, key server, SSH banners, Herald cert pinning, and all 6 readiness states", async () => {
  // Generate runtime-only AES-128-CBC encrypted RSA PEM & self-signed HTTPS certs
  const rsaKp = crypto.generateKeyPairSync("rsa", { modulusLength: 2048 });
  const passphrase = `P${crypto.randomBytes(3).toString("hex").toUpperCase()}`;
  const encryptedPem = rsaKp.privateKey.export({
    type: "pkcs1",
    format: "pem",
    cipher: "aes-128-cbc",
    passphrase,
  });

  const ssapTls = generateSelfSignedCert("Mock LG SSAP");
  const heraldTls = generateSelfSignedCert("Mock Herald webOS");

  // 1) Mock SSAP WS server (:3000)
  const wsServer = http.createServer((_req, res) => {
    res.writeHead(426, { "Content-Type": "text/plain" });
    res.end("Upgrade Required");
  });
  wsServer.on("upgrade", (req, socket) => {
    const key = req.headers["sec-websocket-key"] || "";
    const accept = crypto
      .createHash("sha1")
      .update(`${key}258EAFA5-E914-47DA-95CA-C5AB0DC85B11`)
      .digest("base64");
    socket.write(
      [
        "HTTP/1.1 101 Switching Protocols",
        "Upgrade: websocket",
        "Connection: Upgrade",
        `Sec-WebSocket-Accept: ${accept}`,
        "",
        "",
      ].join("\r\n"),
    );
    socket.end();
  });

  // 2) Mock SSAP WSS server (:3001)
  const wssServer = https.createServer(
    { key: ssapTls.keyPem, cert: ssapTls.certPem },
    (_req, res) => {
      res.writeHead(426);
      res.end();
    },
  );
  wssServer.on("upgrade", (req, socket) => {
    const key = req.headers["sec-websocket-key"] || "";
    const accept = crypto
      .createHash("sha1")
      .update(`${key}258EAFA5-E914-47DA-95CA-C5AB0DC85B11`)
      .digest("base64");
    socket.write(
      [
        "HTTP/1.1 101 Switching Protocols",
        "Upgrade: websocket",
        "Connection: Upgrade",
        `Sec-WebSocket-Accept: ${accept}`,
        "",
        "",
      ].join("\r\n"),
    );
    socket.end();
  });

  // 3) Mock DevMode Key Server (:9991)
  const keyServer = http.createServer((req, res) => {
    if (req.url === "/webos_rsa") {
      res.writeHead(200, { "Content-Type": "text/plain" });
      res.end(encryptedPem);
      return;
    }
    res.writeHead(404);
    res.end("Not found");
  });

  // 4) Mock SSH DevMode (:9922) and Homebrew Root (:22) TCP banner servers
  const sshDevServer = net.createServer((socket) => {
    socket.write("SSH-2.0-dropbear_2020.81\r\n");
    socket.end();
  });
  const sshRootServer = net.createServer((socket) => {
    socket.write("SSH-2.0-OpenSSH_8.9p1 webosbrew\r\n");
    socket.end();
  });

  // 5) Mock Herald Receiver HTTPS server (:7979) with toggleable cert_sha256 & edition
  let heraldMode = "valid_webos";
  const heraldServer = https.createServer(
    { key: heraldTls.keyPem, cert: heraldTls.certPem },
    (req, res) => {
      if (req.url !== "/v1/info") {
        res.writeHead(404);
        res.end();
        return;
      }
      const payload =
        heraldMode === "valid_webos"
          ? {
              ok: true,
              app: "herald",
              edition: "webos",
              version: "0.1.0",
              id: "herald-lg-test",
              name: "Living Room LG",
              cert_sha256: heraldTls.certSha256,
              pin_sha256: heraldTls.pinSha256,
            }
          : heraldMode === "bad_cert_sha"
            ? {
                ok: true,
                app: "herald",
                edition: "webos",
                version: "0.1.0",
                id: "herald-lg-test",
                name: "Living Room LG",
                cert_sha256: "0".repeat(64),
                pin_sha256: heraldTls.pinSha256,
              }
            : {
                ok: true,
                app: "herald",
                edition: "android",
                version: "0.9.0",
                id: "herald-android-test",
                name: "Android Box",
                cert_sha256: heraldTls.certSha256,
                pin_sha256: heraldTls.pinSha256,
              };
      res.writeHead(200, { "Content-Type": "application/json" });
      res.end(JSON.stringify(payload));
    },
  );

  const [wsPort, wssPort, keyPort, sshDevPort, sshRootPort, heraldPort, closedPort] =
    await Promise.all([
      listenServer(wsServer),
      listenServer(wssServer),
      listenServer(keyServer),
      listenServer(sshDevServer),
      listenServer(sshRootServer),
      listenServer(heraldServer),
      allocateClosedPort(),
    ]);

  try {
    // Verify individual probes
    const ssapRes = await probeSsapEndpoint("127.0.0.1", {
      httpPort: wsPort,
      httpsPort: wssPort,
    });
    assert.equal(ssapRes.reachable, true);
    assert.equal(ssapRes.wsPort, wsPort);
    assert.equal(ssapRes.wssPort, wssPort);
    assert.equal(ssapRes.statusCode, 101);

    const keyProbe = await probeDevModeKeyServer("127.0.0.1", { port: keyPort });
    assert.equal(keyProbe.reachable, true);
    assert.equal(keyProbe.statusCode, 200);
    assert.equal(keyProbe.hasEncryptedPem, true);
    assert.ok(!JSON.stringify(keyProbe).includes("PRIVATE KEY"));
    assert.ok(!JSON.stringify(keyProbe).includes("DEK-Info"));

    const tcpDev = await probeTcpPort("127.0.0.1", sshDevPort);
    assert.equal(tcpDev.open, true);
    assert.match(tcpDev.banner, /^SSH-2\.0-dropbear/);

    const tcpRoot = await probeTcpPort("127.0.0.1", sshRootPort);
    assert.equal(tcpRoot.open, true);
    assert.match(tcpRoot.banner, /^SSH-2\.0-OpenSSH/);

    const heraldGood = await probeHeraldReceiver("127.0.0.1", { port: heraldPort });
    assert.equal(heraldGood.ok, true);
    assert.equal(heraldGood.app, "herald");
    assert.equal(heraldGood.edition, "webos");
    assert.equal(heraldGood.certSha256, heraldTls.certSha256);
    assert.equal(heraldGood.pinSha256, heraldTls.pinSha256);
    assert.equal(heraldGood.error, null);

    heraldMode = "bad_cert_sha";
    const heraldBadCert = await probeHeraldReceiver("127.0.0.1", { port: heraldPort });
    assert.equal(heraldBadCert.ok, false);
    assert.equal(heraldBadCert.error, "CERT_SHA256_MISMATCH");

    // Verify invalid host rejected cleanly
    await assert.rejects(() => probeTvHost("-oProxyCommand=id"), (err) => err.code === "INVALID_HOST");

    // --- State 1: herald_installed (with secondary transportState preserved) ---
    heraldMode = "valid_webos";
    const state1 = await probeTvHost("127.0.0.1", {
      ssapHttpPort: wsPort,
      ssapHttpsPort: wssPort,
      keyServerPort: keyPort,
      devModeSshPort: sshDevPort,
      homebrewSshPort: closedPort,
      heraldPort,
      storedProfile: { mode: "devmode", hasKey: true },
    });
    assert.equal(state1.readinessState, TV_READINESS_STATES.HERALD_INSTALLED);
    assert.equal(state1.transportState, TV_READINESS_STATES.DEVMODE_READY);
    assert.ok(state1.guidanceSteps.length >= 2);

    // Android Herald must NOT be classified as webOS herald_installed
    heraldMode = "android";
    const androidHerald = await probeTvHost("127.0.0.1", {
      ssapHttpPort: closedPort,
      ssapHttpsPort: closedPort,
      keyServerPort: closedPort,
      devModeSshPort: closedPort,
      homebrewSshPort: closedPort,
      heraldPort,
    });
    assert.equal(androidHerald.readinessState, TV_READINESS_STATES.UNREACHABLE);

    // --- State 2: homebrew_root_ready ---
    const state2a = await probeTvHost("127.0.0.1", {
      ssapHttpPort: wsPort,
      ssapHttpsPort: closedPort,
      keyServerPort: closedPort,
      devModeSshPort: closedPort,
      homebrewSshPort: sshRootPort,
      heraldPort: closedPort,
    });
    assert.equal(state2a.readinessState, TV_READINESS_STATES.HOMEBREW_ROOT_READY);
    assert.equal(state2a.transportState, TV_READINESS_STATES.HOMEBREW_ROOT_READY);

    // Both :22 and :9922 open, storedProfile.mode === "homebrew_root" -> homebrew_root_ready
    const state2b = await probeTvHost("127.0.0.1", {
      ssapHttpPort: wsPort,
      ssapHttpsPort: closedPort,
      keyServerPort: keyPort,
      devModeSshPort: sshDevPort,
      homebrewSshPort: sshRootPort,
      heraldPort: closedPort,
      storedProfile: { mode: "homebrew_root", hasKey: true },
    });
    assert.equal(state2b.readinessState, TV_READINESS_STATES.HOMEBREW_ROOT_READY);

    // --- State 3: devmode_ready ---
    const state3 = await probeTvHost("127.0.0.1", {
      ssapHttpPort: wsPort,
      ssapHttpsPort: closedPort,
      keyServerPort: keyPort,
      devModeSshPort: sshDevPort,
      homebrewSshPort: closedPort,
      heraldPort: closedPort,
      storedProfile: { mode: "devmode", hasKey: true },
    });
    assert.equal(state3.readinessState, TV_READINESS_STATES.DEVMODE_READY);
    assert.equal(state3.transportState, TV_READINESS_STATES.DEVMODE_READY);

    // --- State 4: devmode_key_needed (Key Server ON vs OFF guidance) ---
    const state4On = await probeTvHost("127.0.0.1", {
      ssapHttpPort: wsPort,
      ssapHttpsPort: closedPort,
      keyServerPort: keyPort,
      devModeSshPort: sshDevPort,
      homebrewSshPort: closedPort,
      heraldPort: closedPort,
      storedProfile: { mode: "devmode", hasKey: false },
    });
    assert.equal(state4On.readinessState, TV_READINESS_STATES.DEVMODE_KEY_NEEDED);
    assert.equal(state4On.keyServerActive, true);
    assert.ok(state4On.guidanceSteps.some((s) => s.includes("9991") && s.includes("active")));

    const state4Off = await probeTvHost("127.0.0.1", {
      ssapHttpPort: wsPort,
      ssapHttpsPort: closedPort,
      keyServerPort: closedPort,
      devModeSshPort: sshDevPort,
      homebrewSshPort: closedPort,
      heraldPort: closedPort,
      storedProfile: null,
    });
    assert.equal(state4Off.readinessState, TV_READINESS_STATES.DEVMODE_KEY_NEEDED);
    assert.equal(state4Off.keyServerActive, false);
    assert.ok(state4Off.guidanceSteps.some((s) => s.includes("toggle Key Server ON")));

    // --- State 5: devmode_off ---
    const state5 = await probeTvHost("127.0.0.1", {
      ssapHttpPort: wsPort,
      ssapHttpsPort: closedPort,
      keyServerPort: closedPort,
      devModeSshPort: closedPort,
      homebrewSshPort: closedPort,
      heraldPort: closedPort,
    });
    assert.equal(state5.readinessState, TV_READINESS_STATES.DEVMODE_OFF);
    assert.equal(state5.transportState, TV_READINESS_STATES.DEVMODE_OFF);

    // --- State 6: unreachable ---
    const state6 = await probeTvHost("127.0.0.1", {
      ssapHttpPort: closedPort,
      ssapHttpsPort: closedPort,
      keyServerPort: closedPort,
      devModeSshPort: closedPort,
      homebrewSshPort: closedPort,
      heraldPort: closedPort,
    });
    assert.equal(state6.readinessState, TV_READINESS_STATES.UNREACHABLE);
    assert.equal(state6.transportState, TV_READINESS_STATES.UNREACHABLE);

    // Direct classifyTvReadiness check: herald_installed with all transport ports closed -> transportState = devmode_off
    const heraldOnly = classifyTvReadiness({
      ssap: { reachable: false },
      keyServer: { reachable: false, hasEncryptedPem: false },
      sshDevMode: { open: false },
      sshRoot: { open: false },
      herald: { ok: true, edition: "webos" },
    });
    assert.equal(heraldOnly.readinessState, TV_READINESS_STATES.HERALD_INSTALLED);
    assert.equal(heraldOnly.transportState, TV_READINESS_STATES.DEVMODE_OFF);
  } finally {
    await Promise.all([
      closeServer(wsServer),
      closeServer(wssServer),
      closeServer(keyServer),
      closeServer(sshDevServer),
      closeServer(sshRootServer),
      closeServer(heraldServer),
    ]);
  }
});

// ---------------------------------------------------------------------------
// 3. key_store.mjs: fetchWebosRsaPem, decryptWebosRsaPem, TvProfileStore
// ---------------------------------------------------------------------------

test("fetchWebosRsaPem & decryptWebosRsaPem handle AES-128-CBC decrypt, wrong passphrase, redirects, and >32 KiB", async () => {
  const rsaKp = crypto.generateKeyPairSync("rsa", { modulusLength: 2048 });
  const passphrase = `K${crypto.randomBytes(3).toString("hex").toUpperCase()}`;
  const wrongPassphrase = `W${crypto.randomBytes(3).toString("hex").toUpperCase()}`;
  const pkcs1Aes128Pem = rsaKp.privateKey.export({
    type: "pkcs1",
    format: "pem",
    cipher: "aes-128-cbc",
    passphrase,
  });
  const pkcs8EncPem = rsaKp.privateKey.export({
    type: "pkcs8",
    format: "pem",
    cipher: "aes-256-cbc",
    passphrase,
  });
  assert.ok(pkcs1Aes128Pem.includes("Proc-Type: 4,ENCRYPTED"));
  assert.ok(pkcs1Aes128Pem.includes("DEK-Info: AES-128-CBC,"));

  const expectedSpkiSha256 = crypto
    .createHash("sha256")
    .update(rsaKp.publicKey.export({ type: "spki", format: "der" }))
    .digest("hex")
    .toLowerCase();

  let mode = "valid";
  let redirectTargetHit = false;
  const server = http.createServer((req, res) => {
    if (req.url === "/redirected") {
      redirectTargetHit = true;
      res.writeHead(200);
      res.end(pkcs1Aes128Pem);
      return;
    }
    if (mode === "valid") {
      res.writeHead(200, { "Content-Type": "text/plain" });
      res.end(pkcs1Aes128Pem);
    } else if (mode === "redirect") {
      res.writeHead(302, { Location: "/redirected" });
      res.end();
    } else if (mode === "http_500") {
      res.writeHead(500);
      res.end("Internal Error");
    } else if (mode === "oversized_cl") {
      const huge = "A".repeat(40_000);
      res.writeHead(200, { "Content-Length": String(huge.length) });
      res.end(huge);
    } else if (mode === "oversized_chunked") {
      res.writeHead(200, { "Transfer-Encoding": "chunked" });
      res.write(`${["-----BEGIN", "RSA PRIVATE KEY-----"].join(" ")}\n`);
      res.end("B".repeat(33_000));
    } else if (mode === "not_pem") {
      res.writeHead(200);
      res.end("<html>not a key</html>");
    }
  });

  const port = await listenServer(server);
  const closedPort = await allocateClosedPort();

  try {
    // Valid fetch + legacy AES-128-CBC decryption
    const fetchedPem = await fetchWebosRsaPem("127.0.0.1", { port });
    const dec1 = decryptWebosRsaPem(fetchedPem, passphrase);
    assert.ok(dec1.pkcs8Pem.startsWith(["-----BEGIN", "PRIVATE KEY-----"].join(" ")));
    assert.equal(dec1.keyFingerprintSha256, expectedSpkiSha256);

    // PKCS#8 encrypted PEM decryption
    const dec2 = decryptWebosRsaPem(pkcs8EncPem, passphrase);
    assert.equal(dec2.keyFingerprintSha256, expectedSpkiSha256);

    // Wrong passphrase -> INVALID_PASSPHRASE with ZERO secret leakage
    assert.throws(
      () => decryptWebosRsaPem(fetchedPem, wrongPassphrase),
      (err) => {
        assert.equal(err.code, "INVALID_PASSPHRASE");
        assert.ok(!err.message.includes(wrongPassphrase));
        assert.ok(!err.message.includes(passphrase));
        assert.ok(!err.message.includes("BEGIN"));
        return true;
      },
    );

    // Invalid passphrase format -> INVALID_PASSPHRASE_FORMAT without echoing passphrase
    const badPass = "bad pass\n";
    assert.throws(
      () => validatePassphrase(badPass),
      (err) => {
        assert.equal(err.code, "INVALID_PASSPHRASE_FORMAT");
        assert.ok(!err.message.includes(badPass));
        return true;
      },
    );

    // Non-RSA key rejected
    const ecKp = crypto.generateKeyPairSync("ec", { namedCurve: "prime256v1" });
    const ecPem = ecKp.privateKey.export({
      type: "pkcs8",
      format: "pem",
      cipher: "aes-256-cbc",
      passphrase,
    });
    assert.throws(
      () => decryptWebosRsaPem(ecPem, passphrase),
      (err) => err.code === "KEY_PEM_INVALID",
    );

    // Negative fetchWebosRsaPem cases
    mode = "redirect";
    await assert.rejects(
      () => fetchWebosRsaPem("127.0.0.1", { port }),
      (err) => err.code === "KEY_SERVER_REDIRECT",
    );
    assert.equal(redirectTargetHit, false);

    mode = "http_500";
    await assert.rejects(
      () => fetchWebosRsaPem("127.0.0.1", { port }),
      (err) => err.code === "KEY_SERVER_HTTP_ERROR",
    );

    mode = "oversized_cl";
    await assert.rejects(
      () => fetchWebosRsaPem("127.0.0.1", { port }),
      (err) => err.code === "KEY_TOO_LARGE",
    );

    mode = "oversized_chunked";
    await assert.rejects(
      () => fetchWebosRsaPem("127.0.0.1", { port }),
      (err) => err.code === "KEY_TOO_LARGE",
    );

    mode = "not_pem";
    await assert.rejects(
      () => fetchWebosRsaPem("127.0.0.1", { port }),
      (err) => err.code === "KEY_PEM_INVALID",
    );

    await assert.rejects(
      () => fetchWebosRsaPem("127.0.0.1", { port: closedPort }),
      (err) => err.code === "KEY_SERVER_OFF",
    );
  } finally {
    await closeServer(server);
  }
});

test("TvProfileStore enforces 0700/0600 permissions, tvId validation, symlink refusal, locking, and secret redaction", async () => {
  const tmpDir = createTempDir("herald-webos-store-");
  const store = new TvProfileStore(tmpDir);

  try {
    // TV_ID_REGEX & validateTvId traversal rejection
    assert.equal(TV_ID_REGEX.test("living_room-tv1"), true);
    for (const badId of ["../evil", "a/b", ".hidden", "UpperCase", "", "-leading-dash"]) {
      assert.throws(() => validateTvId(badId), (err) => err.code === "INVALID_TV_ID");
      await assert.rejects(() => store.upsertTv(badId, { host: "10.0.1.10" }), (err) => err.code === "INVALID_TV_ID");
    }

    // Generate runtime key & token
    const rsaKp = crypto.generateKeyPairSync("rsa", { modulusLength: 2048 });
    const pkcs8Pem = rsaKp.privateKey.export({ type: "pkcs8", format: "pem" });
    const fingerprint = crypto
      .createHash("sha256")
      .update(rsaKp.publicKey.export({ type: "spki", format: "der" }))
      .digest("hex")
      .toLowerCase();
    const syntheticToken = `tok_${crypto.randomBytes(16).toString("hex")}`;
    const syntheticPass = `P${crypto.randomBytes(3).toString("hex")}`;

    // Upsert attempting to smuggle secret fields into profile.json
    const profile = await store.upsertTv("living-tv", {
      name: "Living Room",
      host: "10.0.1.50",
      mode: "devmode",
      sshPort: 9922,
      sshUser: "prisoner",
      authMode: "key",
      modelName: "OLED C3",
      passphrase: syntheticPass,
      pkcs8Pem,
      sessionToken: syntheticToken,
    });
    assert.equal(profile.id, "living-tv");
    assert.equal(profile.hasKey, false);

    // Save decrypted key + DevMode session
    const afterKey = await store.saveDecryptedKey("living-tv", pkcs8Pem, fingerprint);
    assert.equal(afterKey.hasKey, true);
    assert.equal(afterKey.keyFingerprintSha256, fingerprint);

    await store.saveDevModeSession("living-tv", {
      sessionToken: syntheticToken,
      remainTimeText: "999:00:00",
      remainSeconds: 3_596_400,
      lastStatus: "ok",
      lastError: `debug leak ${syntheticToken}`,
    });

    // Verify 0700 TV directory and 0600 secret files
    const tvDir = path.join(tmpDir, "tvs", "living-tv");
    assert.equal(fs.lstatSync(tvDir).mode & 0o777, 0o700);
    assert.equal(fs.lstatSync(path.join(tvDir, "webos_rsa.key")).mode & 0o777, 0o600);
    assert.equal(fs.lstatSync(path.join(tvDir, "profile.json")).mode & 0o777, 0o600);
    assert.equal(fs.lstatSync(path.join(tvDir, "devmode_session.json")).mode & 0o777, 0o600);

    // Verify zero secrets in profile.json on disk
    const rawProfileText = fs.readFileSync(path.join(tvDir, "profile.json"), "utf8");
    assert.ok(!rawProfileText.includes(syntheticPass));
    assert.ok(!rawProfileText.includes(syntheticToken));
    assert.ok(!rawProfileText.includes("PRIVATE KEY"));

    // Verify getPublicDevModeStatus strictly redacts sessionToken
    const pubDevMode = store.getPublicDevModeStatus("living-tv");
    assert.equal(pubDevMode.hasSessionToken, true);
    assert.equal(Object.hasOwn(pubDevMode, "sessionToken"), false);
    assert.ok(!JSON.stringify(pubDevMode).includes(syntheticToken));
    assert.ok(pubDevMode.lastError.includes("[REDACTED]"));

    // Verify getDevModeSessionSecret returns stored token for internal callers
    const secretDevMode = store.getDevModeSessionSecret("living-tv");
    assert.equal(secretDevMode.sessionToken, syntheticToken);

    // Verify findByHost, listTvs, getKeyPath tightening, and known_hosts reset
    assert.equal(store.findByHost("10.0.1.50")?.id, "living-tv");
    assert.equal(store.findByHost("::ffff:10.0.1.50")?.id, "living-tv");
    assert.equal(store.listTvs().length, 1);

    const keyPath = store.getKeyPath("living-tv");
    fs.chmodSync(keyPath, 0o644);
    assert.equal(store.getKeyPath("living-tv"), keyPath);
    assert.equal(fs.lstatSync(keyPath).mode & 0o077, 0);

    const knownHostsPath = store.getKnownHostsPath("living-tv");
    fs.writeFileSync(knownHostsPath, "[10.0.1.50]:9922 ssh-rsa AAAAB3NzaC1yc2E=\n", { mode: 0o600 });
    const resetRes = await store.resetKnownHosts("living-tv");
    assert.equal(resetRes.reset, true);
    assert.equal(fs.existsSync(knownHostsPath), false);

    // Verify stale cross-process lockfile eviction (> 30 s) and concurrent mutation serialization
    const lockPath = path.join(tvDir, ".lock");
    fs.writeFileSync(lockPath, JSON.stringify({ pid: 999999, acquiredAt: Date.now() - 60_000 }), {
      mode: 0o600,
    });
    const staleDate = new Date(Date.now() - 45_000);
    fs.utimesSync(lockPath, staleDate, staleDate);

    await Promise.all([
      store.upsertTv("living-tv", { modelName: "OLED C3 Rev1" }),
      store.upsertTv("living-tv", { name: "Living Room Updated" }),
    ]);
    const afterConcurrent = store.getTv("living-tv");
    assert.equal(afterConcurrent.name, "Living Room Updated");
    assert.equal(fs.existsSync(lockPath), false);

    // Verify symlink refusal on secret files (webos_rsa.key, devmode_session.json, profile.json, known_hosts)
    const decoyPath = path.join(tmpDir, "decoy.txt");
    fs.writeFileSync(decoyPath, "decoy", { mode: 0o600 });

    fs.unlinkSync(keyPath);
    fs.symlinkSync(decoyPath, keyPath);
    assert.throws(() => store.getKeyPath("living-tv"), (err) => err.code === "SYMLINK_NOT_ALLOWED");
    await assert.rejects(
      () => store.saveDecryptedKey("living-tv", pkcs8Pem, fingerprint),
      (err) => err.code === "SYMLINK_NOT_ALLOWED",
    );
    fs.unlinkSync(keyPath);

    const sessionPath = path.join(tvDir, "devmode_session.json");
    fs.unlinkSync(sessionPath);
    fs.symlinkSync(decoyPath, sessionPath);
    assert.throws(
      () => store.getDevModeSessionSecret("living-tv"),
      (err) => err.code === "SYMLINK_NOT_ALLOWED",
    );
    assert.throws(
      () => store.getPublicDevModeStatus("living-tv"),
      (err) => err.code === "SYMLINK_NOT_ALLOWED",
    );
    await assert.rejects(
      () => store.saveDevModeSession("living-tv", { lastStatus: "ok" }),
      (err) => err.code === "SYMLINK_NOT_ALLOWED",
    );
    fs.unlinkSync(sessionPath);

    fs.symlinkSync(decoyPath, knownHostsPath);
    assert.throws(
      () => store.getKnownHostsPath("living-tv"),
      (err) => err.code === "SYMLINK_NOT_ALLOWED",
    );
    fs.unlinkSync(knownHostsPath);

    const profilePath = path.join(tvDir, "profile.json");
    fs.unlinkSync(profilePath);
    fs.symlinkSync(decoyPath, profilePath);
    assert.throws(() => store.getTv("living-tv"), (err) => err.code === "SYMLINK_NOT_ALLOWED");
    fs.unlinkSync(profilePath);

    // Delete TV cleanly
    const delRes = await store.deleteTv("living-tv");
    assert.equal(delRes.deleted, true);
    assert.equal(fs.existsSync(tvDir), false);
    assert.equal(store.getTv("living-tv"), null);
  } finally {
    fs.rmSync(tmpDir, { recursive: true, force: true });
  }
});

// ---------------------------------------------------------------------------
// 4. session_renewer.mjs: DevModeSessionClient + DevModeRenewalScheduler
// ---------------------------------------------------------------------------

test("LG success codes are optional and explicit errors still win", async () => {
  const client = new DevModeSessionClient();
  for (const [result, errorCode, ok] of [
    ["success", undefined, true], ["success", 0, true], ["success", "200", true],
    ["success", "401", false], ["failure", undefined, false],
  ]) {
    client._callEndpoint = async () => ({ result, errorCode, errorMsg: "01:00:00" });
    assert.equal((await client.checkSession("validToken123456")).ok, ok);
    assert.equal((await client.renewSession("validToken123456")).ok, ok);
  }
});

test("validateSessionToken, parseRemainTime, and DevModeSessionClient endpoint URL guards", () => {
  assert.equal(
    DEVMODE_SESSION_ENDPOINTS.checkUrl,
    "https://developer.lge.com/secure/CheckDevModeSession.dev",
  );
  assert.equal(
    DEVMODE_SESSION_ENDPOINTS.resetUrl,
    "https://developer.lge.com/secure/ResetDevModeSession.dev",
  );

  const goodTok = `session_${crypto.randomBytes(12).toString("hex")}`;
  assert.equal(validateSessionToken(`  ${goodTok}\n`), goodTok);

  const badTok = "bad token with spaces!";
  assert.throws(
    () => validateSessionToken(badTok),
    (err) => {
      assert.equal(err.code, "INVALID_SESSION_TOKEN");
      assert.ok(!err.message.includes(badTok));
      return true;
    },
  );

  assert.deepEqual(parseRemainTime("999:58:40"), {
    hours: 999,
    minutes: 58,
    seconds: 40,
    totalSeconds: 999 * 3600 + 58 * 60 + 40,
  });
  assert.deepEqual(parseRemainTime("0:05:09"), {
    hours: 0,
    minutes: 5,
    seconds: 9,
    totalSeconds: 309,
  });
  assert.equal(parseRemainTime("GNL"), null);
  assert.equal(parseRemainTime("999:60:00"), null);
  assert.equal(parseRemainTime(""), null);

  // HTTPS-only unless allowLoopbackHttp === true on 127.0.0.1 / [::1]
  assert.throws(
    () =>
      new DevModeSessionClient({
        checkUrl: "http://127.0.0.1:8080/CheckDevModeSession.dev",
        resetUrl: "http://127.0.0.1:8080/ResetDevModeSession.dev",
        allowLoopbackHttp: false,
      }),
    (err) => err.code === "INVALID_ENDPOINT_URL",
  );
  assert.throws(
    () =>
      new DevModeSessionClient({
        checkUrl: "http://10.0.1.50:8080/CheckDevModeSession.dev",
        resetUrl: "http://10.0.1.50:8080/ResetDevModeSession.dev",
        allowLoopbackHttp: true,
      }),
    (err) => err.code === "INVALID_ENDPOINT_URL",
  );
  assert.doesNotThrow(
    () =>
      new DevModeSessionClient({
        checkUrl: "http://[::1]:8080/CheckDevModeSession.dev",
        resetUrl: "http://[::1]:8080/ResetDevModeSession.dev",
        allowLoopbackHttp: true,
      }),
  );
});

test("DevModeSessionClient & DevModeRenewalScheduler verify Check/Reset, redirects, redaction, and periodic sweep", async () => {
  const tokValid = `valid_${crypto.randomBytes(12).toString("hex")}`;
  const tokExpired = `expired_${crypto.randomBytes(12).toString("hex")}`;
  const tokRedirect = `redir_${crypto.randomBytes(12).toString("hex")}`;
  const tokOversized = `huge_${crypto.randomBytes(12).toString("hex")}`;
  const tokFresh = `fresh_${crypto.randomBytes(12).toString("hex")}`;
  const tokLowRemain = `lowrem_${crypto.randomBytes(12).toString("hex")}`;

  const resetCalls = [];
  let redirectTargetReached = false;

  const mockCloud = http.createServer((req, res) => {
    const u = new URL(req.url, "http://127.0.0.1");
    const token = u.searchParams.get("sessionToken");

    if (u.pathname === "/evil-redirect") {
      redirectTargetReached = true;
      res.writeHead(200, { "Content-Type": "application/json" });
      res.end(JSON.stringify({ result: "success", errorCode: "200", errorMsg: "GNL" }));
      return;
    }

    if (token === tokRedirect) {
      res.writeHead(302, { Location: `/evil-redirect?sessionToken=${encodeURIComponent(token)}` });
      res.end();
      return;
    }

    if (token === tokOversized) {
      res.writeHead(200, { "Content-Type": "application/json" });
      res.end(JSON.stringify({ result: "success", errorCode: "200", pad: "X".repeat(20_000) }));
      return;
    }

    if (u.pathname === "/secure/CheckDevModeSession.dev") {
      if (token === tokExpired) {
        res.writeHead(200, { "Content-Type": "application/json" });
        res.end(
          JSON.stringify({
            result: "fail",
            errorCode: "401",
            errorMsg: `Session expired for ${token}`,
          }),
        );
        return;
      }
      res.writeHead(200, { "Content-Type": "application/json" });
      res.end(
        JSON.stringify({
          result: "success",
          errorCode: "200",
          errorMsg: "999:58:40",
        }),
      );
      return;
    }

    if (u.pathname === "/secure/ResetDevModeSession.dev") {
      resetCalls.push(token);
      if (token === tokExpired) {
        res.writeHead(200, { "Content-Type": "application/json" });
        res.end(
          JSON.stringify({
            result: "fail",
            errorCode: "401",
            errorMsg: `Invalid session token ${token}`,
          }),
        );
        return;
      }
      res.writeHead(200, { "Content-Type": "application/json" });
      res.end(
        JSON.stringify({
          result: "success",
          errorCode: "200",
          errorMsg: "GNL",
        }),
      );
      return;
    }

    res.writeHead(404);
    res.end();
  });

  const port = await listenServer(mockCloud);
  const tmpDir = createTempDir("herald-webos-renewer-");
  const store = new TvProfileStore(tmpDir);

  const client = new DevModeSessionClient({
    checkUrl: `http://127.0.0.1:${port}/secure/CheckDevModeSession.dev`,
    resetUrl: `http://127.0.0.1:${port}/secure/ResetDevModeSession.dev`,
    allowLoopbackHttp: true,
    timeoutMs: 3000,
    maxBytes: 16_384,
  });

  try {
    // 1) Direct CheckDevModeSession.dev ("999:58:40")
    const checkOk = await client.checkSession(tokValid);
    assert.equal(checkOk.ok, true);
    assert.equal(checkOk.result, "success");
    assert.equal(checkOk.errorCode, "200");
    assert.equal(checkOk.remainTimeText, "999:58:40");
    assert.equal(checkOk.remainSeconds, 999 * 3600 + 58 * 60 + 40);

    // 2) Direct ResetDevModeSession.dev ("GNL" + best-effort Check refresh)
    const renewOk = await client.renewSession(tokValid);
    assert.equal(renewOk.ok, true);
    assert.equal(renewOk.errorMsg, "GNL");
    assert.equal(renewOk.remainTimeText, "999:58:40");
    assert.equal(renewOk.remainSeconds, 999 * 3600 + 58 * 60 + 40);

    // 3) Expired token failure + token redaction in errorMsg
    const checkExp = await client.checkSession(tokExpired);
    assert.equal(checkExp.ok, false);
    assert.equal(checkExp.errorCode, "401");
    assert.ok(!checkExp.errorMsg.includes(tokExpired));
    assert.ok(checkExp.errorMsg.includes("[REDACTED]"));

    // 4) 302 Redirect fail-closed + zero token leak
    await assert.rejects(
      () => client.checkSession(tokRedirect),
      (err) => {
        assert.equal(err.code, "UNEXPECTED_REDIRECT");
        assert.ok(!err.message.includes(tokRedirect));
        return true;
      },
    );
    assert.equal(redirectTargetReached, false);

    // 5) Oversized >16384 B response rejection + zero token leak
    await assert.rejects(
      () => client.checkSession(tokOversized),
      (err) => {
        assert.equal(err.code, "RESPONSE_TOO_LARGE");
        assert.ok(!err.message.includes(tokOversized));
        return true;
      },
    );

    // 6) Scheduler interval clamping when allowShortIntervalForTest === false
    const clampedLow = new DevModeRenewalScheduler({ store, client, intervalMs: 1000 });
    assert.equal(clampedLow.getHealthSummary().intervalHours, 1);
    const clampedHigh = new DevModeRenewalScheduler({ store, client, intervalMs: 999_999_999 });
    assert.equal(clampedHigh.getHealthSummary().intervalHours, 168);

    // 7) Scheduler sweep: stale + low-remaining + expired (isolated) + fresh (skipped) + root (ignored)
    resetCalls.length = 0;
    let fakeNowMs = Date.parse("2026-12-17T12:00:00.000Z");

    await store.upsertTv("tv-stale", { host: "10.0.1.11", mode: "devmode" });
    await store.saveDevModeSession("tv-stale", {
      sessionToken: tokValid,
      lastRenewedUtc: new Date(fakeNowMs - 90_000_000).toISOString(), // > 24 h ago
      remainSeconds: 3_000_000,
    });

    await store.upsertTv("tv-low-remain", { host: "10.0.1.12", mode: "devmode" });
    await store.saveDevModeSession("tv-low-remain", {
      sessionToken: tokLowRemain,
      lastRenewedUtc: new Date(fakeNowMs - 60_000).toISOString(), // 1 min ago, but <48h left
      remainSeconds: 100_000,
    });

    await store.upsertTv("tv-expired", { host: "10.0.1.13", mode: "devmode" });
    await store.saveDevModeSession("tv-expired", {
      sessionToken: tokExpired,
      lastRenewedUtc: null,
    });

    await store.upsertTv("tv-fresh", { host: "10.0.1.14", mode: "devmode" });
    await store.saveDevModeSession("tv-fresh", {
      sessionToken: tokFresh,
      lastRenewedUtc: new Date(fakeNowMs - 3_600_000).toISOString(), // 1 h ago
      remainSeconds: 3_500_000,
    });

    await store.upsertTv("tv-no-token", { host: "10.0.1.15", mode: "devmode" });
    await store.upsertTv("tv-rooted", { host: "10.0.1.16", mode: "homebrew_root" });

    const events = [];
    const scheduler = new DevModeRenewalScheduler({
      store,
      client,
      intervalMs: 86_400_000,
      maxJitterMs: 0,
      nowFn: () => fakeNowMs,
      onEvent: (ev) => events.push(ev),
    });

    // Overlapping sweeps must serialize so stale TVs are renewed only once
    const [sweep1, sweep2] = await Promise.all([scheduler.runSweep(), scheduler.runSweep()]);

    assert.deepEqual(sweep1.renewed.sort(), ["tv-low-remain", "tv-stale"]);
    assert.equal(sweep1.failed.length, 1);
    assert.equal(sweep1.failed[0].tvId, "tv-expired");
    assert.equal(sweep1.failed[0].status, "expired");
    assert.ok(sweep1.skipped.some((s) => s.tvId === "tv-fresh" && s.reason === "fresh"));
    assert.ok(sweep1.skipped.some((s) => s.tvId === "tv-no-token" && s.reason === "no_token"));

    // Second serialized sweep skips now-fresh tv-stale & tv-low-remain (does NOT double-renew them)
    assert.deepEqual(sweep2.renewed, []);
    assert.ok(!resetCalls.includes(tokFresh));
    assert.equal(resetCalls.filter((t) => t === tokValid).length, 1);
    assert.equal(resetCalls.filter((t) => t === tokLowRemain).length, 1);

    // Persisted status & zero secret leakage across events, health summary, and public status
    const expiredStatus = store.getPublicDevModeStatus("tv-expired");
    assert.equal(expiredStatus.lastStatus, "expired");
    assert.equal(expiredStatus.lastRenewedUtc, null);
    assert.ok(!expiredStatus.lastError.includes(tokExpired));

    const health = scheduler.getHealthSummary();
    const allTokens = [tokValid, tokExpired, tokRedirect, tokOversized, tokFresh, tokLowRemain];
    const serializedAudit = JSON.stringify({ events, health, sweep1, sweep2 });
    for (const secret of allTokens) {
      assert.ok(!serializedAudit.includes(secret), "Secret token leaked into scheduler output");
    }

    // 8) Periodic start() / stop() timer test
    let periodicTicks = 0;
    const fastScheduler = new DevModeRenewalScheduler({
      store,
      client,
      intervalMs: 40,
      maxJitterMs: 0,
      allowShortIntervalForTest: true,
      nowFn: () => fakeNowMs,
      onEvent: (ev) => {
        if (ev.type === "sweep_complete") {
          periodicTicks += 1;
        }
      },
    });

    fastScheduler.start();
    const runningHealth = fastScheduler.getHealthSummary();
    assert.equal(runningHealth.running, true);
    assert.ok(typeof runningHealth.nextSweepUtc === "string");

    await new Promise((r) => setTimeout(r, 110));
    fastScheduler.stop();
    const stoppedHealth = fastScheduler.getHealthSummary();
    assert.equal(stoppedHealth.running, false);
    assert.equal(stoppedHealth.nextSweepUtc, null);
    assert.ok(periodicTicks >= 1, `Expected >= 1 periodic sweep, saw ${periodicTicks}`);
  } finally {
    await closeServer(mockCloud);
    fs.rmSync(tmpDir, { recursive: true, force: true });
  }
});

test("review regressions: stale-lock race, .lock dir, symlink dataDir, key rollback, redaction, corrupt profile isolation, inflight race, scheduler restart, mDNS RDATA bounds", async () => {
  const tmpDir = createTempDir("herald-webos-t01-reg-");
  try {
    // 1. Configured dataDir symlink is refused
    const realData = path.join(tmpDir, "real-data");
    const linkData = path.join(tmpDir, "link-data");
    fs.mkdirSync(realData);
    fs.symlinkSync(realData, linkData);
    const linkStore = new TvProfileStore(linkData);
    await assert.rejects(() => linkStore.upsertTv("tv", {}), { code: "SYMLINK_NOT_ALLOWED" });

    // 2. saveDecryptedKey preflights profile.json before writing webos_rsa.key
    const keyStoreDir = path.join(tmpDir, "key-rollback");
    const store = new TvProfileStore(keyStoreDir);
    const kp1 = crypto.generateKeyPairSync("rsa", { modulusLength: 2048 });
    const kp2 = crypto.generateKeyPairSync("rsa", { modulusLength: 2048 });
    const pem1 = kp1.privateKey.export({ type: "pkcs8", format: "pem" });
    const pem2 = kp2.privateKey.export({ type: "pkcs8", format: "pem" });
    await store.saveDecryptedKey("tv", pem1);
    const tvDir = path.join(keyStoreDir, "tvs", "tv");
    fs.renameSync(path.join(tvDir, "profile.json"), path.join(tvDir, "profile.real"));
    fs.symlinkSync(path.join(tvDir, "profile.real"), path.join(tvDir, "profile.json"));
    await assert.rejects(() => store.saveDecryptedKey("tv", pem2), { code: "SYMLINK_NOT_ALLOWED" });
    assert.equal(fs.readFileSync(path.join(tvDir, "webos_rsa.key"), "utf8"), pem1);
    fs.unlinkSync(path.join(tvDir, "profile.json"));
    fs.renameSync(path.join(tvDir, "profile.real"), path.join(tvDir, "profile.json"));

    // 3. Stale .lock directory is rejected immediately (never infinite loops)
    const lockPath = path.join(tvDir, ".lock");
    fs.mkdirSync(lockPath);
    const staleDate = new Date(Date.now() - 45_000);
    fs.utimesSync(lockPath, staleDate, staleDate);
    await assert.rejects(() => store.upsertTv("tv", { name: "x" }), { code: "LOCK_INVALID" });
    fs.rmdirSync(lockPath);

    // 4. Cross-process stale-lock race preserves ALL patches from concurrent writers
    const workerScript = path.join(tmpDir, "worker.mjs");
    fs.writeFileSync(
      workerScript,
      `import { TvProfileStore } from ${JSON.stringify(KEY_STORE_MODULE_URL)};
const [,, dataDir, field] = process.argv;
const store = new TvProfileStore(dataDir);
await store.upsertTv("tv", { [field]: "val-" + field });
`,
    );
    fs.writeFileSync(lockPath, '{"pid":99999}', { mode: 0o600 });
    fs.utimesSync(lockPath, staleDate, staleDate);
    const fields = ["name", "host", "modelName", "sshUser", "authMode"];
    await Promise.all(
      fields.map((f) => execFileAsync(process.execPath, [workerScript, keyStoreDir, f], { timeout: 8000 })),
    );
    const merged = store.getTv("tv");
    for (const f of fields) {
      assert.equal(merged[f], `val-${f}`);
    }
    assert.equal(fs.existsSync(lockPath), false);
    assert.equal(fs.existsSync(path.join(tvDir, ".lock.reap")), false);

    // 5. Malformed devmode_session.json never leaks unquoted token; invalid remainTimeText/lastStatus rejected
    const secretTok = `tok_${crypto.randomBytes(6).toString("hex")}`;
    await store.upsertTv("a", { mode: "devmode" });
    await store.upsertTv("b", { mode: "devmode" });
    await store.saveDevModeSession("b", { sessionToken: secretTok });
    fs.writeFileSync(
      path.join(keyStoreDir, "tvs", "a", "devmode_session.json"),
      `{"sessionToken":${secretTok}}`,
      { mode: 0o600 },
    );
    assert.throws(
      () => store.getPublicDevModeStatus("a"),
      (err) => err.code === "CORRUPT_SESSION" && !err.message.includes(secretTok),
    );
    await assert.rejects(
      () => store.saveDevModeSession("b", { remainTimeText: secretTok }),
      { code: "INVALID_REMAIN_TIME" },
    );
    await assert.rejects(
      () => store.saveDevModeSession("b", { lastStatus: secretTok }),
      { code: "INVALID_SESSION_STATUS" },
    );
    assert.equal(JSON.stringify(store.getPublicDevModeStatus("b")).includes(secretTok), false);

    // 6. Corrupt profile.json on TV 'a' does not stop TV 'b' from renewing; reflected errorCode is redacted
    fs.writeFileSync(path.join(keyStoreDir, "tvs", "a", "profile.json"), "{");
    const events = [];
    const mockSrv = http.createServer((_req, res) => {
      res.writeHead(200, { "Content-Type": "application/json" });
      res.end(JSON.stringify({ result: "failure", errorCode: secretTok, errorMsg: "denied" }));
    });
    const mockPort = await listenServer(mockSrv);
    try {
      const client = new DevModeSessionClient({
        checkUrl: `http://127.0.0.1:${mockPort}/check`,
        resetUrl: `http://127.0.0.1:${mockPort}/reset`,
        allowLoopbackHttp: true,
      });
      const sched = new DevModeRenewalScheduler({ store, client, onEvent: (e) => events.push(e) });
      const sweep = await sched.runSweep();
      const health = sched.getHealthSummary();
      assert.equal(JSON.stringify({ sweep, events, health }).includes(secretTok), false);
      assert.equal(store.getPublicDevModeStatus("b").lastStatus, "error");
    } finally {
      await closeServer(mockSrv);
    }

    // 7. In-flight renewal does not overwrite a replacement token or recreate a deleted TV
    const raceStore = new TvProfileStore(path.join(tmpDir, "race"));
    await raceStore.upsertTv("one", { mode: "devmode" });
    await raceStore.saveDevModeSession("one", { sessionToken: "oldToken123456" });
    let gateHit;
    const hitPromise = new Promise((r) => { gateHit = r; });
    let releaseCall;
    const releasePromise = new Promise((r) => { releaseCall = r; });
    const slowSched = new DevModeRenewalScheduler({
      store: raceStore,
      client: {
        async renewSession() {
          gateHit();
          await releasePromise;
          return { ok: true, remainTimeText: "999:58:40", remainSeconds: 3599920 };
        },
      },
    });
    const inflight1 = slowSched.runSweep();
    await hitPromise;
    await raceStore.saveDevModeSession("one", { sessionToken: "newToken654321", lastStatus: null, lastRenewedUtc: null });
    releaseCall();
    await inflight1;
    assert.equal(raceStore.getDevModeSessionSecret("one").sessionToken, "newToken654321");
    assert.equal(raceStore.getPublicDevModeStatus("one").lastStatus, null);

    let hit2;
    const hit2P = new Promise((r) => { hit2 = r; });
    let rel2;
    const rel2P = new Promise((r) => { rel2 = r; });
    const delSched = new DevModeRenewalScheduler({
      store: raceStore,
      client: {
        async renewSession() {
          hit2();
          await rel2P;
          return { ok: true, remainTimeText: "999:58:40", remainSeconds: 3599920 };
        },
      },
    });
    const inflight2 = delSched.runSweep();
    await hit2P;
    await raceStore.deleteTv("one");
    rel2();
    await inflight2;
    assert.equal(fs.existsSync(path.join(tmpDir, "race", "tvs", "one")), false);

    // 8. mDNS zero-length PTR RDATA must not read into the next record
    const header = Buffer.alloc(12);
    header.writeUInt16BE(0x8400, 2);
    header.writeUInt16BE(2, 6);
    const owner = buildMdnsPtrQuery().subarray(12, -4);
    const emptyPtr = Buffer.from([0, 12, 0, 1, 0, 0, 0, 60, 0, 0]);
    const extraRec = Buffer.from([2, 116, 118, 0, 0, 1, 0, 1, 0, 0, 0, 60, 0, 4, 127, 0, 0, 1]);
    const parsedMdns = parseMdnsPacket(Buffer.concat([header, owner, emptyPtr, extraRec]));
    assert.equal(parsedMdns?.services.length ?? 0, 0);

    // 9. upsertTv queued behind deleteTv recreates profile cleanly in mutex order
    const lifecycleStore = new TvProfileStore(path.join(tmpDir, "lifecycle"));
    await lifecycleStore.upsertTv("tv", { name: "initial" });
    const [delRes, upRes] = await Promise.allSettled([
      lifecycleStore.deleteTv("tv"),
      lifecycleStore.upsertTv("tv", { name: "paired-again" }),
    ]);
    assert.equal(delRes.status, "fulfilled");
    assert.equal(upRes.status, "fulfilled");
    assert.equal(lifecycleStore.getTv("tv")?.name, "paired-again");

    // 10. Token-only replacement clears prior renewal status/timers so next sweep renews new token
    await lifecycleStore.upsertTv("tv", { mode: "devmode" });
    await lifecycleStore.saveDevModeSession("tv", {
      sessionToken: "tokenAlpha123456",
      lastStatus: "ok",
      remainTimeText: "999:58:40",
      remainSeconds: 3599920,
      lastRenewedUtc: new Date().toISOString(),
    });
    const replacedStatus = await lifecycleStore.saveDevModeSession("tv", {
      sessionToken: "tokenBeta654321",
    });
    assert.equal(replacedStatus.lastStatus, null);
    assert.equal(replacedStatus.remainSeconds, null);
    assert.equal(replacedStatus.remainTimeText, null);
    assert.equal(replacedStatus.lastRenewedUtc, null);

    // 11. Abandoned .lock + .lock.reap artifacts are serialized cleanly across concurrent OS processes
    const tvLockDir = path.join(tmpDir, "lifecycle", "tvs", "tv");
    fs.writeFileSync(path.join(tvLockDir, ".lock"), "{}", { mode: 0o600 });
    fs.writeFileSync(path.join(tvLockDir, ".lock.reap"), "{}", { mode: 0o600 });
    fs.utimesSync(path.join(tvLockDir, ".lock"), staleDate, staleDate);
    fs.utimesSync(path.join(tvLockDir, ".lock.reap"), staleDate, staleDate);
    await Promise.all([
      execFileAsync(process.execPath, [workerScript, path.join(tmpDir, "lifecycle"), "name"], { timeout: 8000 }),
      execFileAsync(process.execPath, [workerScript, path.join(tmpDir, "lifecycle"), "modelName"], { timeout: 8000 }),
    ]);
    assert.equal(lifecycleStore.getTv("tv").name, "val-name");
    assert.equal(lifecycleStore.getTv("tv").modelName, "val-modelName");
    assert.equal(fs.existsSync(path.join(tvLockDir, ".lock")), false);
    assert.equal(fs.existsSync(path.join(tvLockDir, ".lock.reap")), false);
  } finally {
    fs.rmSync(tmpDir, { recursive: true, force: true });
  }
});

test("a stalled TLS listener is distinct from an unreachable receiver", async () => {
  const sockets = new Set();
  const server = net.createServer(socket => sockets.add(socket));
  const port = await listenServer(server);
  try {
    const result = await probeHeraldReceiver("127.0.0.1", {port, timeoutMs:250});
    assert.equal(sockets.size, 1);
    assert.equal(result.error, "LISTENER_TIMEOUT");
  } finally {
    for (const socket of sockets) socket.destroy();
    await closeServer(server);
  }
});
