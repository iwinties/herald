// Apache-2.0 clean-room LG webOS TV LAN discovery, probing, and readiness classification.
// Pure Node.js (>= 20) ESM using only built-in modules; zero third-party dependencies.

import crypto from "node:crypto";
import dgram from "node:dgram";
import http from "node:http";
import https from "node:https";
import net from "node:net";
import os from "node:os";
import { URL } from "node:url";

export const TV_READINESS_STATES = Object.freeze({
  HERALD_INSTALLED: "herald_installed",
  HOMEBREW_ROOT_READY: "homebrew_root_ready",
  DEVMODE_READY: "devmode_ready",
  DEVMODE_KEY_NEEDED: "devmode_key_needed",
  DEVMODE_OFF: "devmode_off",
  UNREACHABLE: "unreachable",
});

const VIRTUAL_INTERFACE_PREFIXES = [
  "docker",
  "podman",
  "tailscale",
  "wg",
  "veth",
  "br-",
  "virbr",
  "cni",
  "flannel",
  "tun",
  "tap",
];

const SSDP_MULTICAST_ADDR = "239.255.255.250";
const SSDP_SEARCH_TARGETS = [
  "urn:lge-com:service:webos-second-screen:1",
  "urn:dial-multiscreen-org:service:dial:1",
];

const MDNS_MULTICAST_ADDR = "224.0.0.251";
const MDNS_HERALD_SERVICE = "_herald._tcp.local";

const MAX_SSAP_HEAD_BYTES = 16_384;
const MAX_KEY_PROBE_BYTES = 32_768;
const MAX_HERALD_INFO_BYTES = 32_768;
const MAX_TCP_BANNER_BYTES = 256;
const MAX_DNS_POINTER_HOPS = 16;

const HOSTNAME_REGEX = /^[A-Za-z0-9.-]{1,253}$/;

function createCodedError(code, message) {
  const err = new Error(message);
  err.code = code;
  return err;
}

function validateHost(host) {
  if (typeof host !== "string" || host.length === 0) {
    throw createCodedError("INVALID_HOST", "TV host must be a non-empty IP address or hostname");
  }
  if (host.startsWith("-") || host.includes("..")) {
    throw createCodedError("INVALID_HOST", "TV host contains disallowed syntax");
  }
  const ipKind = net.isIP(host);
  if (ipKind !== 0) {
    return host;
  }
  if (!HOSTNAME_REGEX.test(host) || host.startsWith(".")) {
    throw createCodedError("INVALID_HOST", "TV host must be a valid IPv4, IPv6, or hostname");
  }
  return host;
}

function validatePort(port, label = "port") {
  if (!Number.isInteger(port) || port < 1 || port > 65535) {
    throw createCodedError("INVALID_PORT", `Invalid ${label}: must be an integer between 1 and 65535`);
  }
  return port;
}

function clampTimeoutMs(timeoutMs, fallback) {
  if (typeof timeoutMs !== "number" || !Number.isFinite(timeoutMs) || timeoutMs <= 0) {
    return fallback;
  }
  return Math.max(50, Math.min(30_000, Math.floor(timeoutMs)));
}

function formatHostHeader(host, port) {
  const formattedHost = net.isIPv6(host) ? `[${host}]` : host;
  return `${formattedHost}:${port}`;
}

export function isPrivateLanIpv4(ip, { allowLoopback = false } = {}) {
  if (typeof ip !== "string" || !net.isIPv4(ip)) {
    return false;
  }
  if (allowLoopback && ip === "127.0.0.1") {
    return true;
  }
  const parts = ip.split(".").map((segment) => Number.parseInt(segment, 10));
  if (parts.length !== 4 || parts.some((n) => !Number.isInteger(n) || n < 0 || n > 255)) {
    return false;
  }
  const [a, b] = parts;
  if (a === 10) {
    return true;
  }
  if (a === 172 && b >= 16 && b <= 31) {
    return true;
  }
  if (a === 192 && b === 168) {
    return true;
  }
  return false;
}

function isVirtualInterfaceName(name) {
  const lower = String(name || "").toLowerCase();
  return VIRTUAL_INTERFACE_PREFIXES.some((prefix) => lower.startsWith(prefix));
}

export function getLocalLanAddresses(networkInterfaces = os.networkInterfaces()) {
  const preferred = [];
  const fallback = [];
  const seenPreferred = new Set();
  const seenFallback = new Set();

  if (!networkInterfaces || typeof networkInterfaces !== "object") {
    return [];
  }

  for (const [ifaceName, entries] of Object.entries(networkInterfaces)) {
    if (!Array.isArray(entries)) {
      continue;
    }
    const isVirtual = isVirtualInterfaceName(ifaceName);
    for (const entry of entries) {
      if (!entry || entry.internal) {
        continue;
      }
      const isIpv4 = entry.family === "IPv4" || entry.family === 4;
      if (!isIpv4 || typeof entry.address !== "string") {
        continue;
      }
      if (!net.isIPv4(entry.address) || entry.address.startsWith("169.254.")) {
        continue;
      }
      if (!seenFallback.has(entry.address)) {
        seenFallback.add(entry.address);
        fallback.push(entry.address);
      }
      if (!isVirtual && !seenPreferred.has(entry.address)) {
        seenPreferred.add(entry.address);
        preferred.push(entry.address);
      }
    }
  }

  return preferred.length > 0 ? preferred : fallback;
}

export function buildSsdpMSearchPacket(st, { host = SSDP_MULTICAST_ADDR, port = 1900, mx = 2 } = {}) {
  return Buffer.from(
    [
      "M-SEARCH * HTTP/1.1",
      `HOST: ${host}:${port}`,
      'MAN: "ssdp:discover"',
      `MX: ${mx}`,
      `ST: ${st}`,
      "",
      "",
    ].join("\r\n"),
    "utf8",
  );
}

export function parseSsdpResponse(rawMessage, remoteAddress = null) {
  const text = Buffer.isBuffer(rawMessage) ? rawMessage.toString("utf8") : String(rawMessage || "");
  if (!text) {
    return null;
  }
  const lines = text.split(/\r?\n/);
  const statusLine = (lines[0] || "").trim();
  const isResponse = /^HTTP\/1\.[01]\s+200\b/i.test(statusLine);
  const isNotify = /^NOTIFY\s+\*\s+HTTP\/1\.[01]/i.test(statusLine);
  if (!isResponse && !isNotify) {
    return null;
  }

  const headers = Object.create(null);
  for (let i = 1; i < lines.length; i += 1) {
    const line = lines[i];
    if (!line || !line.trim()) {
      break;
    }
    const colon = line.indexOf(":");
    if (colon <= 0) {
      continue;
    }
    const key = line.slice(0, colon).trim().toLowerCase();
    const val = line.slice(colon + 1).trim();
    if (key && !(key in headers)) {
      headers[key] = val;
    }
  }

  let locationHost = null;
  const location = headers.location || null;
  if (location) {
    try {
      const parsed = new URL(location);
      if (parsed.protocol === "http:" || parsed.protocol === "https:") {
        locationHost = parsed.hostname;
      }
    } catch {
      locationHost = null;
    }
  }

  const st = headers.st || headers.nt || null;
  const usn = headers.usn || null;
  const server = headers.server || null;
  const combined = `${st || ""} ${usn || ""} ${server || ""}`.toLowerCase();
  const isWebOsHint =
    combined.includes("lge-com:service:webos-second-screen") ||
    combined.includes("webos") ||
    combined.includes("lge");

  const host = net.isIPv4(remoteAddress || "")
    ? remoteAddress
    : net.isIPv4(locationHost || "")
      ? locationHost
      : null;

  if (!host) {
    return null;
  }

  return {
    source: "ssdp",
    host,
    location,
    st,
    usn,
    server,
    isWebOsHint,
  };
}

function encodeDnsName(name) {
  const labels = String(name || "")
    .replace(/\.$/, "")
    .split(".")
    .filter((label) => label.length > 0);
  const chunks = [];
  for (const label of labels) {
    const buf = Buffer.from(label, "utf8");
    if (buf.length > 63) {
      throw createCodedError("INVALID_DNS_NAME", "DNS label exceeds 63 bytes");
    }
    chunks.push(Buffer.from([buf.length]), buf);
  }
  chunks.push(Buffer.from([0]));
  return Buffer.concat(chunks);
}

export function buildMdnsPtrQuery(serviceName = MDNS_HERALD_SERVICE, { unicastResponse = true } = {}) {
  const header = Buffer.alloc(12);
  header.writeUInt16BE(0, 0); // ID
  header.writeUInt16BE(0, 2); // Standard query flags
  header.writeUInt16BE(1, 4); // QDCOUNT = 1
  header.writeUInt16BE(0, 6); // ANCOUNT
  header.writeUInt16BE(0, 8); // NSCOUNT
  header.writeUInt16BE(0, 10); // ARCOUNT

  const qname = encodeDnsName(serviceName);
  const qtail = Buffer.alloc(4);
  qtail.writeUInt16BE(12, 0); // QTYPE = PTR
  qtail.writeUInt16BE(unicastResponse ? 0x8001 : 0x0001, 2); // QCLASS = IN (+ QU bit)

  return Buffer.concat([header, qname, qtail]);
}

function readDnsName(buf, startOffset, maxDirectEnd = buf.length) {
  const labels = [];
  let offset = startOffset;
  let endOffset = null;
  let hops = 0;
  const visitedOffsets = new Set();

  while (true) {
    const limit = endOffset === null ? maxDirectEnd : buf.length;
    if (offset >= limit) {
      return null;
    }
    if (visitedOffsets.has(offset)) {
      return null;
    }
    visitedOffsets.add(offset);

    const len = buf[offset];
    if (len === 0) {
      if (endOffset === null) {
        endOffset = offset + 1;
      }
      return { name: labels.join("."), nextOffset: endOffset };
    }

    if ((len & 0xc0) === 0xc0) {
      if (offset + 1 >= limit) {
        return null;
      }
      hops += 1;
      if (hops > MAX_DNS_POINTER_HOPS) {
        return null;
      }
      const ptr = ((len & 0x3f) << 8) | buf[offset + 1];
      if (ptr >= buf.length) {
        return null;
      }
      if (endOffset === null) {
        endOffset = offset + 2;
      }
      offset = ptr;
      continue;
    }

    if ((len & 0xc0) !== 0) {
      return null;
    }

    offset += 1;
    if (offset + len > limit) {
      return null;
    }
    labels.push(buf.subarray(offset, offset + len).toString("utf8"));
    offset += len;
  }
}

function parseTxtRdata(rdata) {
  const fields = Object.create(null);
  let offset = 0;
  while (offset < rdata.length) {
    const segLen = rdata[offset];
    offset += 1;
    if (offset + segLen > rdata.length) {
      break;
    }
    const entry = rdata.subarray(offset, offset + segLen).toString("utf8");
    offset += segLen;
    if (!entry) {
      continue;
    }
    const eq = entry.indexOf("=");
    if (eq > 0) {
      const k = entry.slice(0, eq).trim().toLowerCase();
      const v = entry.slice(eq + 1);
      if (k && !(k in fields)) {
        fields[k] = v;
      }
    }
  }
  return fields;
}

export function parseMdnsPacket(buf) {
  if (!Buffer.isBuffer(buf) || buf.length < 12) {
    return null;
  }

  const flags = buf.readUInt16BE(2);
  const qdCount = buf.readUInt16BE(4);
  const anCount = buf.readUInt16BE(6);
  const nsCount = buf.readUInt16BE(8);
  const arCount = buf.readUInt16BE(10);

  let offset = 12;
  for (let i = 0; i < qdCount; i += 1) {
    const qname = readDnsName(buf, offset);
    if (!qname || qname.nextOffset + 4 > buf.length) {
      return null;
    }
    offset = qname.nextOffset + 4;
  }

  const totalRecords = anCount + nsCount + arCount;
  if (totalRecords > 512) {
    return null;
  }

  const records = [];
  const ptrInstances = new Set();
  const srvByInstance = new Map();
  const txtByInstance = new Map();
  const aByTarget = new Map();

  for (let i = 0; i < totalRecords; i += 1) {
    const rrName = readDnsName(buf, offset);
    if (!rrName || rrName.nextOffset + 10 > buf.length) {
      break;
    }
    offset = rrName.nextOffset;
    const type = buf.readUInt16BE(offset);
    const rrClass = buf.readUInt16BE(offset + 2) & 0x7fff;
    const ttl = buf.readUInt32BE(offset + 4);
    const rdLength = buf.readUInt16BE(offset + 8);
    const rdataStart = offset + 10;
    const rdataEnd = rdataStart + rdLength;
    if (rdataEnd > buf.length) {
      break;
    }
    offset = rdataEnd;

    const lowerName = rrName.name.toLowerCase();
    const rdata = buf.subarray(rdataStart, rdataEnd);

    if (type === 12 && rdLength > 0) {
      // PTR
      const target = readDnsName(buf, rdataStart, rdataEnd);
      if (target) {
        records.push({ type: "PTR", name: rrName.name, rrClass, ttl, value: target.name });
        if (lowerName === MDNS_HERALD_SERVICE) {
          ptrInstances.add(target.name);
        }
      }
    } else if (type === 33 && rdLength > 6) {
      // SRV
      const priority = buf.readUInt16BE(rdataStart);
      const weight = buf.readUInt16BE(rdataStart + 2);
      const port = buf.readUInt16BE(rdataStart + 4);
      const target = readDnsName(buf, rdataStart + 6, rdataEnd);
      if (target) {
        const srv = { priority, weight, port, target: target.name };
        records.push({ type: "SRV", name: rrName.name, rrClass, ttl, value: srv });
        srvByInstance.set(lowerName, { instance: rrName.name, ...srv });
        if (lowerName.endsWith(`.${MDNS_HERALD_SERVICE}`)) {
          ptrInstances.add(rrName.name);
        }
      }
    } else if (type === 16) {
      // TXT
      const txt = parseTxtRdata(rdata);
      records.push({ type: "TXT", name: rrName.name, rrClass, ttl, value: txt });
      txtByInstance.set(lowerName, txt);
      if (lowerName.endsWith(`.${MDNS_HERALD_SERVICE}`)) {
        ptrInstances.add(rrName.name);
      }
    } else if (type === 1 && rdLength === 4) {
      // A
      const ip = `${rdata[0]}.${rdata[1]}.${rdata[2]}.${rdata[3]}`;
      records.push({ type: "A", name: rrName.name, rrClass, ttl, value: ip });
      if (!aByTarget.has(lowerName)) {
        aByTarget.set(lowerName, []);
      }
      const list = aByTarget.get(lowerName);
      if (!list.includes(ip)) {
        list.push(ip);
      }
    }
  }

  const services = [];
  const seenInstances = new Set();
  for (const instance of ptrInstances) {
    const lowerInstance = instance.toLowerCase();
    if (seenInstances.has(lowerInstance)) {
      continue;
    }
    seenInstances.add(lowerInstance);

    const srv = srvByInstance.get(lowerInstance) || null;
    const rawTxt = txtByInstance.get(lowerInstance) || Object.create(null);
    const targetLower = srv?.target ? srv.target.toLowerCase() : null;
    const hosts = targetLower && aByTarget.has(targetLower) ? [...aByTarget.get(targetLower)] : [];
    const txtPort = rawTxt.port ? Number.parseInt(rawTxt.port, 10) : null;
    const port = srv?.port ?? (Number.isInteger(txtPort) && txtPort > 0 && txtPort <= 65535 ? txtPort : null);

    services.push({
      source: "mdns",
      serviceType: MDNS_HERALD_SERVICE,
      instance,
      target: srv?.target || null,
      host: hosts[0] || null,
      hosts,
      port,
      txt: {
        id: rawTxt.id || null,
        version: rawTxt.version || null,
        edition: rawTxt.edition || null,
        port: Number.isInteger(txtPort) ? txtPort : null,
      },
    });
  }

  return {
    isResponse: (flags & 0x8000) !== 0,
    services,
    records,
  };
}

function probeSingleSsap(host, port, isTls, timeoutMs) {
  return new Promise((resolve) => {
    let settled = false;
    const finish = (reachable, statusCode) => {
      if (settled) {
        return;
      }
      settled = true;
      resolve({ reachable, statusCode });
    };

    const wsKey = crypto.randomBytes(16).toString("base64");
    const mod = isTls ? https : http;
    const reqOpts = {
      host,
      port,
      path: "/",
      method: "GET",
      agent: false,
      timeout: timeoutMs,
      maxHeaderSize: MAX_SSAP_HEAD_BYTES,
      headers: {
        Host: formatHostHeader(host, port),
        Upgrade: "websocket",
        Connection: "Upgrade",
        "Sec-WebSocket-Version": "13",
        "Sec-WebSocket-Key": wsKey,
      },
    };
    if (isTls) {
      reqOpts.rejectUnauthorized = false;
    }

    let req;
    try {
      req = mod.request(reqOpts);
    } catch {
      finish(false, null);
      return;
    }

    const timer = setTimeout(() => {
      req.destroy();
      finish(false, null);
    }, timeoutMs);

    const cleanup = () => {
      clearTimeout(timer);
    };

    req.on("upgrade", (res, socket) => {
      cleanup();
      const statusCode = typeof res.statusCode === "number" ? res.statusCode : 101;
      socket.destroy();
      req.destroy();
      finish(true, statusCode);
    });

    req.on("response", (res) => {
      cleanup();
      const statusCode = typeof res.statusCode === "number" ? res.statusCode : null;
      res.resume();
      req.destroy();
      finish(statusCode !== null && statusCode >= 100 && statusCode < 600, statusCode);
    });

    req.on("timeout", () => {
      cleanup();
      req.destroy();
      finish(false, null);
    });

    req.on("error", () => {
      cleanup();
      req.destroy();
      finish(false, null);
    });

    req.end();
  });
}

export async function probeSsapEndpoint(
  host,
  { httpPort = 3000, httpsPort = 3001, timeoutMs = 2500 } = {},
) {
  const validHost = validateHost(host);
  const timeout = clampTimeoutMs(timeoutMs, 2500);

  const probes = [];
  if (httpPort !== null && httpPort !== undefined) {
    validatePort(httpPort, "httpPort");
    probes.push(probeSingleSsap(validHost, httpPort, false, timeout));
  } else {
    probes.push(Promise.resolve({ reachable: false, statusCode: null }));
  }

  if (httpsPort !== null && httpsPort !== undefined) {
    validatePort(httpsPort, "httpsPort");
    probes.push(probeSingleSsap(validHost, httpsPort, true, timeout));
  } else {
    probes.push(Promise.resolve({ reachable: false, statusCode: null }));
  }

  const [wsRes, wssRes] = await Promise.all(probes);
  const wsPort = wsRes.reachable ? httpPort : null;
  const wssPort = wssRes.reachable ? httpsPort : null;
  const reachable = wsPort !== null || wssPort !== null;

  let statusCode = null;
  if (wsRes.reachable && wsRes.statusCode === 101) {
    statusCode = 101;
  } else if (wssRes.reachable && wssRes.statusCode === 101) {
    statusCode = 101;
  } else if (wsRes.reachable) {
    statusCode = wsRes.statusCode;
  } else if (wssRes.reachable) {
    statusCode = wssRes.statusCode;
  }

  return {
    reachable,
    wsPort,
    wssPort,
    statusCode,
  };
}

export function probeDevModeKeyServer(host, { port = 9991, timeoutMs = 2500 } = {}) {
  const validHost = validateHost(host);
  const validPort = validatePort(port, "port");
  const timeout = clampTimeoutMs(timeoutMs, 2500);

  return new Promise((resolve) => {
    let settled = false;
    const finish = (result) => {
      if (settled) {
        return;
      }
      settled = true;
      resolve(result);
    };

    const req = http.request({
      host: validHost,
      port: validPort,
      path: "/webos_rsa",
      method: "GET",
      agent: false,
      timeout,
      maxHeaderSize: MAX_SSAP_HEAD_BYTES,
      headers: {
        Host: formatHostHeader(validHost, validPort),
        Connection: "close",
      },
    });

    const timer = setTimeout(() => {
      req.destroy();
      finish({ reachable: false, statusCode: null, hasEncryptedPem: false });
    }, timeout);

    req.on("response", (res) => {
      const statusCode = typeof res.statusCode === "number" ? res.statusCode : null;

      // Fail closed on redirects; never follow Location.
      if (statusCode !== null && statusCode >= 300 && statusCode < 400) {
        clearTimeout(timer);
        res.destroy();
        req.destroy();
        finish({ reachable: false, statusCode, hasEncryptedPem: false });
        return;
      }

      if (statusCode !== 200) {
        clearTimeout(timer);
        res.resume();
        req.destroy();
        finish({ reachable: statusCode !== null, statusCode, hasEncryptedPem: false });
        return;
      }

      const contentLengthHeader = res.headers["content-length"];
      if (contentLengthHeader !== undefined) {
        const declared = Number.parseInt(String(contentLengthHeader), 10);
        if (Number.isFinite(declared) && declared > MAX_KEY_PROBE_BYTES) {
          clearTimeout(timer);
          res.destroy();
          req.destroy();
          finish({ reachable: true, statusCode, hasEncryptedPem: false });
          return;
        }
      }

      const chunks = [];
      let totalBytes = 0;

      res.on("data", (chunk) => {
        totalBytes += chunk.length;
        if (totalBytes > MAX_KEY_PROBE_BYTES) {
          clearTimeout(timer);
          res.destroy();
          req.destroy();
          finish({ reachable: true, statusCode, hasEncryptedPem: false });
          return;
        }
        chunks.push(chunk);
      });

      res.on("end", () => {
        clearTimeout(timer);
        const body = Buffer.concat(chunks, totalBytes).toString("utf8");
        const hasEncryptedPem = body.includes("-----BEGIN ");
        // Never leak or return PEM bytes.
        finish({ reachable: true, statusCode, hasEncryptedPem });
      });

      res.on("error", () => {
        clearTimeout(timer);
        finish({ reachable: false, statusCode, hasEncryptedPem: false });
      });
    });

    req.on("timeout", () => {
      clearTimeout(timer);
      req.destroy();
      finish({ reachable: false, statusCode: null, hasEncryptedPem: false });
    });

    req.on("error", () => {
      clearTimeout(timer);
      req.destroy();
      finish({ reachable: false, statusCode: null, hasEncryptedPem: false });
    });

    req.end();
  });
}

export function probeTcpPort(host, port, { timeoutMs = 2000 } = {}) {
  const validHost = validateHost(host);
  const validPort = validatePort(port, "port");
  const timeout = clampTimeoutMs(timeoutMs, 2000);

  return new Promise((resolve) => {
    let settled = false;
    let connected = false;
    const chunks = [];
    let totalBytes = 0;
    let connectTimer = null;
    let bannerTimer = null;

    const socket = net.createConnection({ host: validHost, port: validPort });

    const sanitizeBanner = () => {
      if (totalBytes === 0) {
        return "";
      }
      const raw = Buffer.concat(chunks, totalBytes).subarray(0, MAX_TCP_BANNER_BYTES);
      return raw
        .toString("latin1")
        .replace(/[\r\n]+.*$/s, "")
        .replace(/[^\x20-\x7E]/g, "")
        .trim();
    };

    const finish = (open) => {
      if (settled) {
        return;
      }
      settled = true;
      if (connectTimer) {
        clearTimeout(connectTimer);
      }
      if (bannerTimer) {
        clearTimeout(bannerTimer);
      }
      socket.destroy();
      resolve({
        open,
        banner: open ? sanitizeBanner() : "",
      });
    };

    connectTimer = setTimeout(() => {
      finish(connected);
    }, timeout);

    socket.on("connect", () => {
      connected = true;
      const bannerWaitMs = Math.min(350, Math.max(100, Math.floor(timeout / 2)));
      bannerTimer = setTimeout(() => {
        finish(true);
      }, bannerWaitMs);
    });

    socket.on("data", (chunk) => {
      const remaining = MAX_TCP_BANNER_BYTES - totalBytes;
      if (remaining > 0) {
        const slice = chunk.length > remaining ? chunk.subarray(0, remaining) : chunk;
        chunks.push(slice);
        totalBytes += slice.length;
      }
      if (totalBytes >= MAX_TCP_BANNER_BYTES || chunk.includes(0x0a)) {
        finish(true);
      }
    });

    socket.on("end", () => {
      finish(connected);
    });

    socket.on("close", () => {
      finish(connected);
    });

    socket.on("error", () => {
      finish(connected);
    });
  });
}

export function probeHeraldReceiver(host, { port = 7979, timeoutMs = 2500 } = {}) {
  const validHost = validateHost(host);
  const validPort = validatePort(port, "port");
  const timeout = clampTimeoutMs(timeoutMs, 2500);

  const emptyResult = (error) => ({
    ok: false,
    app: null,
    edition: null,
    version: null,
    id: null,
    name: null,
    certSha256: null,
    pinSha256: null,
    error,
  });

  return new Promise((resolve) => {
    let settled = false;
    const finish = (result) => {
      if (settled) {
        return;
      }
      settled = true;
      resolve(result);
    };

    let connected = false;
    let leafSha256 = null;

    const capturePeerCert = (socket) => {
      if (leafSha256 || !socket || typeof socket.getPeerCertificate !== "function") {
        return;
      }
      try {
        const peerCert = socket.getPeerCertificate(false);
        if (peerCert && Buffer.isBuffer(peerCert.raw) && peerCert.raw.length > 0) {
          leafSha256 = crypto.createHash("sha256").update(peerCert.raw).digest("hex").toLowerCase();
        }
      } catch {
        // Ignore transient read errors; final check enforces presence.
      }
    };

    const req = https.request({
      host: validHost,
      port: validPort,
      path: "/v1/info",
      method: "GET",
      agent: false,
      rejectUnauthorized: false,
      timeout,
      maxHeaderSize: MAX_SSAP_HEAD_BYTES,
      headers: {
        Host: formatHostHeader(validHost, validPort),
        Accept: "application/json",
        Connection: "close",
      },
    });

    req.on("socket", (socket) => {
      socket.once("connect", () => { connected = true; });
      socket.once("secureConnect", () => capturePeerCert(socket));
    });

    const timer = setTimeout(() => {
      req.destroy();
      finish(emptyResult(connected ? "LISTENER_TIMEOUT" : "TIMEOUT"));
    }, timeout);

    req.on("response", (res) => {
      const statusCode = typeof res.statusCode === "number" ? res.statusCode : 0;

      if (statusCode >= 300 && statusCode < 400) {
        clearTimeout(timer);
        res.destroy();
        req.destroy();
        finish(emptyResult("UNEXPECTED_REDIRECT"));
        return;
      }

      if (statusCode !== 200) {
        clearTimeout(timer);
        res.resume();
        req.destroy();
        finish(emptyResult(`HTTP_${statusCode}`));
        return;
      }

      capturePeerCert(res.socket);

      if (!leafSha256) {
        clearTimeout(timer);
        res.destroy();
        req.destroy();
        finish(emptyResult("MISSING_PEER_CERT"));
        return;
      }

      const contentLengthHeader = res.headers["content-length"];
      if (contentLengthHeader !== undefined) {
        const declared = Number.parseInt(String(contentLengthHeader), 10);
        if (Number.isFinite(declared) && declared > MAX_HERALD_INFO_BYTES) {
          clearTimeout(timer);
          res.destroy();
          req.destroy();
          finish(emptyResult("RESPONSE_TOO_LARGE"));
          return;
        }
      }

      const chunks = [];
      let totalBytes = 0;

      res.on("data", (chunk) => {
        totalBytes += chunk.length;
        if (totalBytes > MAX_HERALD_INFO_BYTES) {
          clearTimeout(timer);
          res.destroy();
          req.destroy();
          finish(emptyResult("RESPONSE_TOO_LARGE"));
          return;
        }
        chunks.push(chunk);
      });

      res.on("end", () => {
        clearTimeout(timer);
        let json;
        try {
          json = JSON.parse(Buffer.concat(chunks, totalBytes).toString("utf8"));
        } catch {
          finish(emptyResult("INVALID_JSON"));
          return;
        }

        if (!json || typeof json !== "object" || Array.isArray(json)) {
          finish(emptyResult("INVALID_JSON"));
          return;
        }

        const app = typeof json.app === "string" ? json.app : null;
        const edition = typeof json.edition === "string" ? json.edition : null;
        const version = typeof json.version === "string" ? json.version : null;
        const id = typeof json.id === "string" ? json.id : null;
        const name = typeof json.name === "string" ? json.name : null;
        const reportedCertSha256 =
          typeof json.cert_sha256 === "string" ? json.cert_sha256.trim().toLowerCase() : null;
        const pinSha256 =
          typeof json.pin_sha256 === "string" ? json.pin_sha256.trim() : null;

        if (app !== "herald") {
          finish({
            ok: false,
            app,
            edition,
            version,
            id,
            name,
            certSha256: leafSha256,
            pinSha256,
            error: "NOT_HERALD_RECEIVER",
          });
          return;
        }

        if (!reportedCertSha256 || reportedCertSha256 !== leafSha256) {
          finish({
            ok: false,
            app,
            edition,
            version,
            id,
            name,
            certSha256: leafSha256,
            pinSha256,
            error: "CERT_SHA256_MISMATCH",
          });
          return;
        }

        finish({
          ok: true,
          app,
          edition,
          version,
          id,
          name,
          certSha256: leafSha256,
          pinSha256,
          busy: json.busy === true,
          error: null,
        });
      });

      res.on("error", (err) => {
        clearTimeout(timer);
        finish(emptyResult(err?.code || "STREAM_ERROR"));
      });
    });

    req.on("timeout", () => {
      clearTimeout(timer);
      req.destroy();
      finish(emptyResult(connected ? "LISTENER_TIMEOUT" : "TIMEOUT"));
    });

    req.on("error", (err) => {
      clearTimeout(timer);
      req.destroy();
      finish(emptyResult(connected ? "LISTENER_ERROR" : err?.code || "CONNECTION_ERROR"));
    });

    req.end();
  });
}

function buildGuidanceSteps(readinessState, transportState, keyServerActive) {
  switch (readinessState) {
    case TV_READINESS_STATES.HERALD_INSTALLED: {
      const steps = [
        "Herald for webOS is installed and verified on HTTPS port 7979.",
      ];
      if (transportState === TV_READINESS_STATES.HOMEBREW_ROOT_READY) {
        steps.push("Rooted webosbrew Homebrew Channel SSH (port 22) is ready for 1-click updates and elevation.");
      } else if (transportState === TV_READINESS_STATES.DEVMODE_READY) {
        steps.push("LG Developer Mode SSH (port 9922) is ready for 1-click updates and automated timer renewal.");
      } else if (transportState === TV_READINESS_STATES.DEVMODE_KEY_NEEDED) {
        steps.push(
          keyServerActive
            ? "Developer Mode Key Server (port 9991) is ON. Pair the 6-character TV passphrase to enable updates."
            : "Open the LG Developer Mode app, toggle Key Server ON, and pair the 6-character passphrase to enable updates.",
        );
      } else {
        steps.push("Enable LG Developer Mode (port 9922) or Homebrew Channel SSH (port 22) whenever you want to update Herald.");
      }
      return steps;
    }

    case TV_READINESS_STATES.HOMEBREW_ROOT_READY:
      return [
        "Rooted webosbrew Homebrew Channel SSH (port 22) is reachable.",
        "Enroll this TV in Homebrew Root mode to install Herald, elevate co.tbrkr.herald.service, and enable init.d boot persistence.",
      ];

    case TV_READINESS_STATES.DEVMODE_READY:
      return [
        "LG Developer Mode SSH (port 9922) is open and your decrypted SSH key is stored.",
        "Ready to install or update Herald and renew the 999-hour Developer Mode timer automatically.",
      ];

    case TV_READINESS_STATES.DEVMODE_KEY_NEEDED:
      if (keyServerActive) {
        return [
          "LG Developer Mode SSH (port 9922) and Key Server (port 9991) are active.",
          "Enter the 6-character Passphrase displayed in the LG Developer Mode app on your TV to fetch and decrypt the SSH key.",
        ];
      }
      return [
        "LG Developer Mode SSH (port 9922) is open, but the Key Server (port 9991) is OFF.",
        "Open the Developer Mode app on your LG TV and toggle Key Server ON.",
        "Enter the 6-character Passphrase displayed on the TV to fetch and decrypt the SSH key.",
      ];

    case TV_READINESS_STATES.DEVMODE_OFF:
      return [
        "LG webOS TV detected via SSAP, but Developer Mode SSH (port 9922) and Homebrew SSH (port 22) are closed.",
        "Install and open the 'Developer Mode' app from the LG Content Store using your LG Developer account.",
        "Turn Dev Mode Status ON (the TV will reboot), reopen Developer Mode, and turn Key Server ON.",
        "Alternatively, on a rooted TV, open Homebrew Channel and enable SSH Server on port 22.",
      ];

    case TV_READINESS_STATES.UNREACHABLE:
    default:
      return [
        "Could not reach the TV on SSAP (3000/3001), Developer Mode (9991/9922), Homebrew SSH (22), or Herald (7979).",
        "Confirm the TV is powered on (not in deep standby), on the same LAN/VLAN, and verify its IP address in TV Network Settings.",
      ];
  }
}

export function classifyTvReadiness(probe, storedProfile = null) {
  const sshRootOpen = Boolean(probe?.sshRoot?.open);
  const sshDevModeOpen = Boolean(probe?.sshDevMode?.open);
  const ssapReachable = Boolean(probe?.ssap?.reachable);
  const keyServerActive = Boolean(probe?.keyServer?.reachable && probe?.keyServer?.hasEncryptedPem);
  const isHeraldInstalled = Boolean(probe?.herald?.ok && probe?.herald?.edition === "webos");

  const isStoredRoot = storedProfile?.mode === "homebrew_root";
  const hasStoredKey = !isStoredRoot && storedProfile?.hasKey === true;

  let transportState;
  if (sshRootOpen && (isStoredRoot || !sshDevModeOpen)) {
    transportState = TV_READINESS_STATES.HOMEBREW_ROOT_READY;
  } else if (sshDevModeOpen && hasStoredKey) {
    transportState = TV_READINESS_STATES.DEVMODE_READY;
  } else if (sshDevModeOpen && !hasStoredKey) {
    transportState = TV_READINESS_STATES.DEVMODE_KEY_NEEDED;
  } else if (ssapReachable || keyServerActive) {
    transportState = TV_READINESS_STATES.DEVMODE_OFF;
  } else {
    transportState = TV_READINESS_STATES.UNREACHABLE;
  }

  let readinessState;
  if (isHeraldInstalled) {
    readinessState = TV_READINESS_STATES.HERALD_INSTALLED;
    if (transportState === TV_READINESS_STATES.UNREACHABLE) {
      transportState = TV_READINESS_STATES.DEVMODE_OFF;
    }
  } else {
    readinessState = transportState;
  }

  const guidanceSteps = buildGuidanceSteps(readinessState, transportState, keyServerActive);

  if (sshRootOpen && sshDevModeOpen) {
    guidanceSteps.push("Both SSH ports are open. Choose Homebrew for a rooted TV and check Developer Mode before relying on automatic startup.");
  }

  return {
    readinessState,
    transportState,
    keyServerActive,
    guidanceSteps,
  };
}

export async function probeTvHost(host, opts = {}) {
  const validHost = validateHost(host);
  const timeoutMs = clampTimeoutMs(opts.timeoutMs, 2500);
  const tcpTimeoutMs = clampTimeoutMs(opts.tcpTimeoutMs ?? opts.timeoutMs, 2000);
  const ssapHttpPort = opts.ssapHttpPort ?? 3000;
  const ssapHttpsPort = opts.ssapHttpsPort ?? 3001;
  const keyServerPort = opts.keyServerPort ?? 9991;
  const storedProfile = opts.storedProfile ?? null;
  const devModeSshPort = opts.devModeSshPort ?? (storedProfile?.mode === "devmode" ? storedProfile.sshPort : null) ?? 9922;
  const homebrewSshPort = opts.homebrewSshPort ?? (storedProfile?.mode === "homebrew_root" ? storedProfile.sshPort : null) ?? 22;
  const heraldPort = opts.heraldPort ?? storedProfile?.heraldPort ?? 7979;

  const [ssap, keyServer, sshDevMode, sshRoot, herald] = await Promise.all([
    probeSsapEndpoint(validHost, { httpPort: ssapHttpPort, httpsPort: ssapHttpsPort, timeoutMs }),
    probeDevModeKeyServer(validHost, { port: keyServerPort, timeoutMs }),
    probeTcpPort(validHost, devModeSshPort, { timeoutMs: tcpTimeoutMs }),
    probeTcpPort(validHost, homebrewSshPort, { timeoutMs: tcpTimeoutMs }),
    probeHeraldReceiver(validHost, { port: heraldPort, timeoutMs }),
  ]);

  const classification = classifyTvReadiness(
    { ssap, keyServer, sshDevMode, sshRoot, herald },
    storedProfile,
  );

  return {
    host: validHost,
    probedAtUtc: new Date().toISOString(),
    readinessState: classification.readinessState,
    transportState: classification.transportState,
    keyServerActive: classification.keyServerActive,
    guidanceSteps: classification.guidanceSteps,
    ssap,
    keyServer,
    sshDevMode,
    sshRoot,
    heraldPort,
    dualSsh: Boolean(sshRoot.open && sshDevMode.open),
    herald,
  };
}

function runSsdpDiscovery({
  listenMs,
  ssdpPort,
  multicastAddr,
  localAddresses,
  allowLoopback,
  onCandidate,
}) {
  return new Promise((resolve) => {
    const socket = dgram.createSocket({ type: "udp4", reuseAddr: true });
    let closed = false;
    let timer = null;

    const finish = () => {
      if (closed) {
        return;
      }
      closed = true;
      if (timer) {
        clearTimeout(timer);
      }
      try {
        socket.close();
      } catch {
        // Ignore already-closed socket errors.
      }
      resolve();
    };

    socket.on("error", () => {
      finish();
    });

    socket.on("message", (msg, rinfo) => {
      const parsed = parseSsdpResponse(msg, rinfo?.address);
      if (parsed && isPrivateLanIpv4(parsed.host, { allowLoopback })) {
        onCandidate(parsed.host, { source: "ssdp", ssdp: parsed });
      }
    });

    const sendAllTargets = () => {
      for (const st of SSDP_SEARCH_TARGETS) {
        const pkt = buildSsdpMSearchPacket(st, { host: multicastAddr, port: ssdpPort, mx: 2 });
        try {
          socket.send(pkt, ssdpPort, multicastAddr, () => {});
        } catch {
          // Ignore send errors on interfaces without multicast routing.
        }
      }
    };

    socket.bind(0, () => {
      try {
        socket.setMulticastTTL(2);
      } catch {
        // Non-fatal on restricted environments.
      }
      const isMulticast = multicastAddr !== "127.0.0.1" && Array.isArray(localAddresses) && localAddresses.length > 0;
      if (isMulticast) {
        for (const ifaceAddr of localAddresses) {
          try {
            socket.setMulticastInterface(ifaceAddr);
            sendAllTargets();
          } catch {
            // Fall through to remaining interfaces.
          }
        }
      } else {
        sendAllTargets();
      }
      timer = setTimeout(finish, listenMs);
    });
  });
}

function runMdnsDiscovery({
  listenMs,
  mdnsPort,
  multicastAddr,
  localAddresses,
  allowLoopback,
  onCandidate,
}) {
  return new Promise((resolve) => {
    const socket = dgram.createSocket({ type: "udp4", reuseAddr: true });
    let closed = false;
    let timer = null;

    const finish = () => {
      if (closed) {
        return;
      }
      closed = true;
      if (timer) {
        clearTimeout(timer);
      }
      try {
        socket.close();
      } catch {
        // Ignore already-closed socket errors.
      }
      resolve();
    };

    socket.on("error", () => {
      finish();
    });

    socket.on("message", (msg, rinfo) => {
      const parsed = parseMdnsPacket(msg);
      if (!parsed || !parsed.services.length) {
        return;
      }
      for (const svc of parsed.services) {
        const candidateHosts = svc.hosts.length > 0
          ? svc.hosts
          : rinfo?.address
            ? [rinfo.address]
            : [];
        for (const ip of candidateHosts) {
          if (isPrivateLanIpv4(ip, { allowLoopback })) {
            onCandidate(ip, { source: "mdns", mdns: svc });
          }
        }
      }
    });

    const sendQuery = () => {
      const query = buildMdnsPtrQuery(MDNS_HERALD_SERVICE, { unicastResponse: true });
      try {
        socket.send(query, mdnsPort, multicastAddr, () => {});
      } catch {
        // Ignore send errors on interfaces without multicast routing.
      }
    };

    socket.bind(0, () => {
      try {
        socket.setMulticastTTL(255);
      } catch {
        // Non-fatal on restricted environments.
      }
      const isMulticast = multicastAddr !== "127.0.0.1" && Array.isArray(localAddresses) && localAddresses.length > 0;
      if (isMulticast) {
        for (const ifaceAddr of localAddresses) {
          try {
            socket.setMulticastInterface(ifaceAddr);
            sendQuery();
          } catch {
            // Fall through to remaining interfaces.
          }
        }
      } else {
        sendQuery();
      }
      timer = setTimeout(finish, listenMs);
    });
  });
}

async function runWithConcurrency(items, concurrency, worker) {
  const results = new Array(items.length);
  let nextIndex = 0;

  const runner = async () => {
    while (true) {
      const current = nextIndex;
      nextIndex += 1;
      if (current >= items.length) {
        return;
      }
      results[current] = await worker(items[current], current);
    }
  };

  const workerCount = Math.min(concurrency, items.length);
  const workers = [];
  for (let i = 0; i < workerCount; i += 1) {
    workers.push(runner());
  }
  await Promise.all(workers);
  return results;
}

const STATE_SORT_PRIORITY = Object.freeze({
  [TV_READINESS_STATES.HERALD_INSTALLED]: 0,
  [TV_READINESS_STATES.HOMEBREW_ROOT_READY]: 1,
  [TV_READINESS_STATES.DEVMODE_READY]: 2,
  [TV_READINESS_STATES.DEVMODE_KEY_NEEDED]: 3,
  [TV_READINESS_STATES.DEVMODE_OFF]: 4,
  [TV_READINESS_STATES.UNREACHABLE]: 5,
});

export async function scanNetwork({
  timeoutMs = 4000,
  maxHosts = 64,
  concurrency = 8,
  ssdpPort = 1900,
  mdnsPort = 5353,
  allowLoopback = false,
  storedProfiles = [],
  ssdpMulticastAddr = SSDP_MULTICAST_ADDR,
  mdnsMulticastAddr = MDNS_MULTICAST_ADDR,
  probeOptions = {},
  probeFn = probeTvHost,
} = {}) {
  const effectiveTimeoutMs = clampTimeoutMs(timeoutMs, 4000);
  const effectiveMaxHosts = Math.max(
    1,
    Math.min(64, Number.isFinite(maxHosts) ? Math.floor(maxHosts) : 64),
  );
  const effectiveConcurrency = Math.max(
    1,
    Math.min(8, Number.isFinite(concurrency) ? Math.floor(concurrency) : 8),
  );
  validatePort(ssdpPort, "ssdpPort");
  validatePort(mdnsPort, "mdnsPort");

  const localAddresses = getLocalLanAddresses();
  const storedByHost = new Map();
  const candidates = new Map();
  let truncated = false;

  const addCandidate = (host, meta) => {
    if (!isPrivateLanIpv4(host, { allowLoopback })) {
      return;
    }
    if (!candidates.has(host)) {
      if (candidates.size >= effectiveMaxHosts) {
        truncated = true;
        return;
      }
      candidates.set(host, {
        host,
        discoverySources: new Set(),
        ssdp: null,
        mdns: null,
      });
    }
    const entry = candidates.get(host);
    if (meta.source) {
      entry.discoverySources.add(meta.source);
    }
    if (meta.ssdp && !entry.ssdp) {
      entry.ssdp = meta.ssdp;
    }
    if (meta.mdns && !entry.mdns) {
      entry.mdns = meta.mdns;
    }
  };

  if (Array.isArray(storedProfiles)) {
    for (const profile of storedProfiles) {
      if (!profile || typeof profile.host !== "string") {
        continue;
      }
      const host = profile.host.trim();
      // Discovery is host-level. Do not infer credentials from an arbitrary saved ID.
      storedByHost.set(host, storedByHost.has(host) ? null : profile);
      addCandidate(host, { source: "stored" });
    }
  }

  const listenMs = Math.min(2200, Math.max(100, Math.floor(effectiveTimeoutMs * 0.55)));
  const probeTimeoutMs = Math.min(2500, Math.max(200, effectiveTimeoutMs));

  await Promise.all([
    runSsdpDiscovery({
      listenMs,
      ssdpPort,
      multicastAddr: ssdpMulticastAddr,
      localAddresses,
      allowLoopback,
      onCandidate: addCandidate,
    }),
    runMdnsDiscovery({
      listenMs,
      mdnsPort,
      multicastAddr: mdnsMulticastAddr,
      localAddresses,
      allowLoopback,
      onCandidate: addCandidate,
    }),
  ]);

  const candidateList = Array.from(candidates.values());
  const probed = await runWithConcurrency(
    candidateList,
    effectiveConcurrency,
    async (candidate) => {
      const storedProfile = storedByHost.get(candidate.host) || null;
      const result = await probeFn(candidate.host, {
        timeoutMs: probeTimeoutMs,
        ...probeOptions,
        storedProfile,
      });
      return {
        ...result,
        discoverySources: Array.from(candidate.discoverySources).sort(),
        ssdpDiscovery: candidate.ssdp,
        mdnsDiscovery: candidate.mdns,
      };
    },
  );

  probed.sort((a, b) => {
    const prioA = STATE_SORT_PRIORITY[a.readinessState] ?? 99;
    const prioB = STATE_SORT_PRIORITY[b.readinessState] ?? 99;
    if (prioA !== prioB) {
      return prioA - prioB;
    }
    return a.host.localeCompare(b.host);
  });

  return {
    scannedAtUtc: new Date().toISOString(),
    localAddresses,
    candidateCount: candidateList.length,
    truncated,
    tvs: probed,
  };
}
