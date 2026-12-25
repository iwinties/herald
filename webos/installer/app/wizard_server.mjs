/**
 * Dual-mode embedded zero-CDN HTTP Web Wizard server for Herald LG webOS Installer.
 *
 * - Standalone mode (`ingress: false`): binds strictly to loopback (`127.0.0.1:8798`),
 *   rejecting non-loopback bind hosts at construction and non-loopback peers with 403.
 * - Home Assistant Ingress mode (`ingress: true`): binds `0.0.0.0:8098` and enforces a
 *   strict `allowedIngressIps` peer IP guard (default `172.30.32.2`, `127.0.0.1`, `::1`),
 *   returning HTTP 403 to all other peers.
 * - Enforces `X-Herald-Wizard: 1` CSRF header on every POST/DELETE, strict CSP/nosniff/no-store
 *   headers, 256 KiB JSON cap, 64 MiB `.ipk` upload cap, strict RFC 7578 multipart parsing,
 *   fail-closed `sha256` validation, canonicalized per-TV 409 conflict locks, and bounded
 *   in-memory job history (64 jobs, 256 events/job).
 *
 * The Samsung Tizen installer add-on keeps Ingress port 8099. Both add-ons use
 * `host_network: true`, so this installer listens on 8098 to run beside it on one host.
 *
 * Pure Node.js (>= 20) ESM using only built-in modules; zero third-party deps.
 */

import crypto from "node:crypto";
import fs from "node:fs";
import { AutomaticUpdates } from "./auto_updates.mjs";
import http from "node:http";
import net from "node:net";
import os from "node:os";
import path from "node:path";
import { fileURLToPath } from "node:url";

import { validateTvId } from "../devmode/key_store.mjs";
import { getLocalLanAddresses } from "../discovery/tv_discovery.mjs";
import { HERALD_APP_ID, HERALD_SERVICE_ID } from "../transport/homebrew_scripts.mjs";
import { MAX_IPK_BYTES } from "../transport/ipk_inspector.mjs";
import { validateBootstrapOptions } from "./workflow.mjs";

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const WWWROOT_DIR = path.join(__dirname, "wwwroot");

/** Default standalone (loopback) Web Wizard port. */
export const DEFAULT_STANDALONE_PORT = 8798;
/** Default Home Assistant Ingress port; the Samsung Tizen installer add-on owns 8099. */
export const DEFAULT_INGRESS_PORT = 8098;

const STANDALONE_ALLOWED_BIND_HOSTS = new Set(["127.0.0.1", "localhost", "::1"]);
const DEFAULT_ALLOWED_INGRESS_IPS = Object.freeze(["172.30.32.2", "127.0.0.1", "::1"]);

const MAX_JSON_BYTES = 262_144; // 256 KiB
const MAX_UPLOAD_BYTES = MAX_IPK_BYTES; // 64 MiB (67_108_864)
const MAX_JOBS = 64;
const MAX_EVENTS_PER_JOB = 256;
const MAX_BOOTSTRAP_SECRET_RETENTION_MS = 600_000; // 10 minutes

const SHA256_HEX_REGEX = /^[0-9a-f]{64}$/i;
const BOUNDARY_VALUE_REGEX = /^[0-9A-Za-z'()+_,\-./:=? ]{1,70}$/;

const CSP_HEADER = "default-src 'self'; img-src 'self' data:; style-src 'self'; script-src 'self'";

const STATIC_FILES = Object.freeze({
  "/": { file: "index.html", contentType: "text/html; charset=utf-8" },
  "/index.html": { file: "index.html", contentType: "text/html; charset=utf-8" },
  "/app.js": { file: "app.js", contentType: "application/javascript; charset=utf-8" },
  "/style.css": { file: "style.css", contentType: "text/css; charset=utf-8" },
});

function createHttpError(statusCode, code, message, extra = {}) {
  const err = new Error(message);
  err.statusCode = statusCode;
  err.code = code;
  Object.assign(err, extra);
  return err;
}

function normalizeRemoteIp(remoteAddress) {
  if (typeof remoteAddress !== "string" || remoteAddress.trim().length === 0) {
    return null;
  }
  let raw = remoteAddress.trim().toLowerCase();
  if (raw.startsWith("[") && raw.endsWith("]")) {
    raw = raw.slice(1, -1);
  }
  const zoneIdx = raw.indexOf("%");
  if (zoneIdx >= 0 && raw.includes(":")) {
    raw = raw.slice(0, zoneIdx);
  }
  if (net.isIPv4(raw)) {
    return raw;
  }
  if (raw.includes(":")) {
    try {
      const parsed = new URL(`http://[${raw}]/`);
      let canonical = parsed.hostname.toLowerCase();
      if (canonical.startsWith("[") && canonical.endsWith("]")) {
        canonical = canonical.slice(1, -1);
      }
      const mappedHex = /^::ffff:([0-9a-f]{1,4}):([0-9a-f]{1,4})$/.exec(canonical);
      if (mappedHex) {
        const hi = Number.parseInt(mappedHex[1], 16);
        const lo = Number.parseInt(mappedHex[2], 16);
        return `${(hi >> 8) & 0xff}.${hi & 0xff}.${(lo >> 8) & 0xff}.${lo & 0xff}`;
      }
      const mappedDotted = /^::ffff:(\d+\.\d+\.\d+\.\d+)$/.exec(canonical);
      if (mappedDotted && net.isIPv4(mappedDotted[1])) {
        return mappedDotted[1];
      }
      return canonical;
    } catch {
      return null;
    }
  }
  return null;
}

/**
 * Check whether a socket `remoteAddress` is a loopback peer (`127.0.0.1`, `::1`, or
 * IPv4-mapped `::ffff:127.0.0.1`).
 *
 * @param {string|null|undefined} remoteAddress
 * @returns {boolean}
 */
export function isLoopbackRemote(remoteAddress) {
  const normalized = normalizeRemoteIp(remoteAddress);
  return normalized === "127.0.0.1" || normalized === "::1";
}

/**
 * Check whether a socket `remoteAddress` is permitted in Home Assistant Ingress mode
 * (defaulting to Supervisor proxy `172.30.32.2` plus loopback `127.0.0.1`/`::1`).
 *
 * @param {string|null|undefined} remoteAddress
 * @param {Iterable<string>} [allowedIps]
 * @returns {boolean}
 */
export function isAllowedIngressRemote(remoteAddress, allowedIps = DEFAULT_ALLOWED_INGRESS_IPS) {
  const normalized = normalizeRemoteIp(remoteAddress);
  if (!normalized) {
    return false;
  }
  for (const candidate of allowedIps) {
    if (normalizeRemoteIp(candidate) === normalized) {
      return true;
    }
  }
  return false;
}

/**
 * Strictly parse `sha256` from a raw URL query string.
 * Fails closed (`code = "INVALID_SHA256"`) on bare `&sha256`, empty `&sha256=`,
 * duplicate `sha256` keys, malformed percent-encoding, or non-64-hex values.
 *
 * @param {string} rawQuery
 * @returns {{ present: boolean, value: string|null }}
 */
export function parseRawQuerySha256(rawQuery) {
  if (rawQuery === null || rawQuery === undefined) {
    return { present: false, value: null };
  }
  if (typeof rawQuery !== "string") {
    throw createHttpError(400, "INVALID_SHA256", "Invalid query string");
  }
  const trimmedQuery = rawQuery.startsWith("?") ? rawQuery.slice(1) : rawQuery;
  if (trimmedQuery.length === 0) {
    return { present: false, value: null };
  }

  const segments = trimmedQuery.split("&");
  const shaMatches = [];

  for (const segment of segments) {
    if (segment.length === 0) {
      continue;
    }
    const eqIdx = segment.indexOf("=");
    const rawKey = eqIdx >= 0 ? segment.slice(0, eqIdx) : segment;
    let decodedKey;
    try {
      decodedKey = decodeURIComponent(rawKey.replace(/\+/g, " "));
    } catch {
      continue;
    }
    if (decodedKey.toLowerCase() === "sha256") {
      shaMatches.push({
        hasEquals: eqIdx >= 0,
        rawValue: eqIdx >= 0 ? segment.slice(eqIdx + 1) : "",
      });
    }
  }

  if (shaMatches.length === 0) {
    return { present: false, value: null };
  }
  if (shaMatches.length > 1) {
    throw createHttpError(400, "INVALID_SHA256", "Duplicate sha256 query parameters are not allowed");
  }

  const match = shaMatches[0];
  if (!match.hasEquals) {
    throw createHttpError(400, "INVALID_SHA256", "Bare sha256 query parameter without value is not allowed");
  }

  let decodedValue;
  try {
    decodedValue = decodeURIComponent(match.rawValue.replace(/\+/g, " "));
  } catch {
    throw createHttpError(400, "INVALID_SHA256", "Malformed percent-encoding in sha256 query parameter");
  }

  const normalized = decodedValue.trim();
  if (normalized.length === 0 || !SHA256_HEX_REGEX.test(normalized)) {
    throw createHttpError(
      400,
      "INVALID_SHA256",
      "sha256 query parameter must be a valid 64-character hex digest",
    );
  }

  return { present: true, value: normalized.toLowerCase() };
}

function parseBoolParam(raw, defaultValue) {
  if (raw === undefined || raw === null || raw === "") {
    return defaultValue;
  }
  if (typeof raw === "boolean") {
    return raw;
  }
  const s = String(raw).trim().toLowerCase();
  if (s === "true" || s === "1" || s === "yes") {
    return true;
  }
  if (s === "false" || s === "0" || s === "no") {
    return false;
  }
  return defaultValue;
}

function parseOptionalIntParam(raw, label) {
  if (raw === undefined || raw === null || raw === "") {
    return null;
  }
  if (typeof raw === "number") {
    if (!Number.isInteger(raw)) {
      throw createHttpError(400, "INVALID_ARGUMENT", `${label} must be an integer`);
    }
    return raw;
  }
  const s = String(raw).trim();
  if (!/^\d+$/.test(s)) {
    throw createHttpError(400, "INVALID_ARGUMENT", `${label} must be an integer`);
  }
  return Number.parseInt(s, 10);
}

/**
 * Check top-level fields before JSON.parse can discard duplicate values. Install
 * requests treat sha256 and expectedSha256 as aliases. Enrollment requires unique fields.
 */
function checkTopLevelKeys(rawJson, uniqueFields) {
  let i = 0;
  const len = rawJson.length;
  const skipWs = () => {
    while (i < len && /\s/.test(rawJson[i])) {
      i += 1;
    }
  };
  const readJsonString = () => {
    if (rawJson[i] !== '"') {
      return null;
    }
    const start = i;
    i += 1;
    while (i < len) {
      const ch = rawJson[i];
      if (ch === "\\") {
        i += 2;
        continue;
      }
      if (ch === '"') {
        i += 1;
        try {
          return JSON.parse(rawJson.slice(start, i));
        } catch {
          return null;
        }
      }
      i += 1;
    }
    return null;
  };
  const skipJsonValue = () => {
    skipWs();
    if (i >= len) {
      return;
    }
    const ch = rawJson[i];
    if (ch === '"') {
      readJsonString();
      return;
    }
    if (ch === "{" || ch === "[") {
      const open = ch;
      const close = ch === "{" ? "}" : "]";
      let depth = 1;
      i += 1;
      while (i < len && depth > 0) {
        if (rawJson[i] === '"') {
          readJsonString();
          continue;
        }
        if (rawJson[i] === open) {
          depth += 1;
        } else if (rawJson[i] === close) {
          depth -= 1;
        }
        i += 1;
      }
      return;
    }
    while (i < len && !/[,}\]\s]/.test(rawJson[i])) {
      i += 1;
    }
  };

  skipWs();
  if (rawJson[i] !== "{") {
    return;
  }
  i += 1;
  const seen = new Set();

  while (i < len) {
    skipWs();
    if (rawJson[i] === "}") {
      break;
    }
    const key = readJsonString();
    if (key === null) {
      break;
    }
    if (uniqueFields) {
      if (seen.has(key)) throw createHttpError(400, "INVALID_ARGUMENT", "Duplicate enrollment field");
      seen.add(key);
    } else if (key === "sha256" || key === "expectedSha256") {
      if (seen.has("sha256")) {
        throw createHttpError(400, "INVALID_SHA256", "Duplicate sha256 keys in JSON body are not allowed");
      }
      seen.add("sha256");
    }
    skipWs();
    if (rawJson[i] !== ":") {
      break;
    }
    i += 1;
    skipJsonValue();
    skipWs();
    if (rawJson[i] === ",") {
      i += 1;
    }
  }
}

function readRequestBodyBounded(req, maxBytes) {
  const declaredLenHeader = req.headers["content-length"];
  if (declaredLenHeader !== undefined) {
    const declared = Number.parseInt(String(declaredLenHeader).trim(), 10);
    if (Number.isFinite(declared) && declared > maxBytes) {
      return Promise.reject(
        createHttpError(
          413,
          "PAYLOAD_TOO_LARGE",
          `Request body exceeds ${maxBytes} byte limit`,
        ),
      );
    }
  }

  return new Promise((resolve, reject) => {
    const chunks = [];
    let totalBytes = 0;
    let settled = false;

    const fail = (err) => {
      if (settled) {
        return;
      }
      settled = true;
      req.pause();
      reject(err);
    };

    req.on("data", (chunk) => {
      if (settled) {
        return;
      }
      totalBytes += chunk.length;
      if (totalBytes > maxBytes) {
        fail(
          createHttpError(
            413,
            "PAYLOAD_TOO_LARGE",
            `Request body exceeds ${maxBytes} byte limit`,
          ),
        );
        return;
      }
      chunks.push(chunk);
    });

    req.on("end", () => {
      if (settled) {
        return;
      }
      settled = true;
      resolve(Buffer.concat(chunks, totalBytes));
    });

    req.on("error", (err) => {
      fail(createHttpError(400, "BODY_READ_ERROR", `Failed reading request body: ${err.message}`));
    });
  });
}

function streamRawUploadToFile(req, destFilePath, maxBytes) {
  const declaredLenHeader = req.headers["content-length"];
  if (declaredLenHeader !== undefined) {
    const declared = Number.parseInt(String(declaredLenHeader).trim(), 10);
    if (Number.isFinite(declared) && declared > maxBytes) {
      return Promise.reject(
        createHttpError(
          413,
          "PAYLOAD_TOO_LARGE",
          `Upload size exceeds ${maxBytes} byte limit`,
        ),
      );
    }
  }

  return new Promise((resolve, reject) => {
    let totalBytes = 0;
    let settled = false;
    let stream;
    try {
      stream = fs.createWriteStream(destFilePath, { flags: "wx", mode: 0o600 });
    } catch (err) {
      reject(createHttpError(500, "UPLOAD_IO_ERROR", `Unable to stage upload: ${err.message}`));
      return;
    }

    const fail = (err) => {
      if (settled) {
        return;
      }
      settled = true;
      req.pause();
      stream.destroy();
      try {
        fs.unlinkSync(destFilePath);
      } catch {
        // Ignore ENOENT during cleanup.
      }
      reject(err);
    };

    stream.on("error", (err) => {
      fail(createHttpError(500, "UPLOAD_IO_ERROR", `Upload write failed: ${err.message}`));
    });

    req.on("data", (chunk) => {
      if (settled) {
        return;
      }
      totalBytes += chunk.length;
      if (totalBytes > maxBytes) {
        fail(
          createHttpError(
            413,
            "PAYLOAD_TOO_LARGE",
            `Upload size exceeds ${maxBytes} byte limit`,
          ),
        );
        return;
      }
      if (!stream.write(chunk)) {
        req.pause();
        stream.once("drain", () => {
          if (!settled) {
            req.resume();
          }
        });
      }
    });

    req.on("end", () => {
      if (settled) {
        return;
      }
      stream.once("close", () => {
        if (settled) {
          return;
        }
        settled = true;
        resolve(totalBytes);
      });
      stream.end();
    });

    req.on("error", (err) => {
      fail(createHttpError(400, "BODY_READ_ERROR", `Upload interrupted: ${err.message}`));
    });
  });
}

function extractMultipartBoundary(contentType) {
  const parts = String(contentType || "").split(";").slice(1);
  let boundary = null;
  for (const param of parts) {
    const eqIdx = param.indexOf("=");
    if (eqIdx <= 0) {
      continue;
    }
    const key = param.slice(0, eqIdx).trim().toLowerCase();
    if (key !== "boundary") {
      continue;
    }
    let val = param.slice(eqIdx + 1).trim();
    if (val.startsWith('"') && val.endsWith('"') && val.length >= 2) {
      val = val.slice(1, -1);
    }
    boundary = val;
    break;
  }
  if (!boundary || boundary.endsWith(" ") || !BOUNDARY_VALUE_REGEX.test(boundary)) {
    throw createHttpError(400, "INVALID_MULTIPART", "Missing or invalid multipart boundary parameter");
  }
  return boundary;
}

function parseContentDisposition(headerValue) {
  if (typeof headerValue !== "string" || !/^form-data\b/i.test(headerValue.trim())) {
    throw createHttpError(400, "INVALID_MULTIPART", "Part missing valid Content-Disposition: form-data header");
  }
  const nameMatch = /;\s*name="([^"]+)"/i.exec(headerValue);
  if (!nameMatch) {
    throw createHttpError(400, "INVALID_MULTIPART", "Multipart part missing name attribute");
  }
  const filenameMatch = /;\s*filename="([^"]*)"/i.exec(headerValue);
  return {
    name: nameMatch[1],
    filename: filenameMatch ? filenameMatch[1] : null,
  };
}

/**
 * Strictly parse RFC 7578 `multipart/form-data` enforcing line-anchored boundary
 * delimiters (`--<boundary>\r\n` at offset 0 and `\r\n--<boundary>(\r\n|--)` thereafter).
 */
function parseMultipartFormDataStrict(bodyBuffer, boundary) {
  const openDelim = Buffer.from(`--${boundary}\r\n`, "ascii");
  const nextDelimPrefix = Buffer.from(`\r\n--${boundary}`, "ascii");
  const headerEndMarker = Buffer.from("\r\n\r\n", "ascii");

  if (bodyBuffer.length < openDelim.length || !bodyBuffer.subarray(0, openDelim.length).equals(openDelim)) {
    throw createHttpError(
      400,
      "INVALID_MULTIPART",
      "Multipart payload does not begin with a valid RFC 7578 boundary delimiter line",
    );
  }

  const parts = [];
  let cursor = openDelim.length;
  let sawClosingBoundary = false;

  while (cursor < bodyBuffer.length) {
    // Locate the next line-anchored delimiter `\r\n--<boundary>` followed by `\r\n` or `--`.
    let delimIdx = -1;
    let isClosing = false;
    let searchFrom = cursor;

    while (searchFrom < bodyBuffer.length) {
      const idx = bodyBuffer.indexOf(nextDelimPrefix, searchFrom);
      if (idx < 0) {
        break;
      }
      const afterBoundary = idx + nextDelimPrefix.length;
      if (
        afterBoundary + 2 <= bodyBuffer.length &&
        bodyBuffer[afterBoundary] === 0x0d &&
        bodyBuffer[afterBoundary + 1] === 0x0a
      ) {
        delimIdx = idx;
        isClosing = false;
        break;
      }
      if (
        afterBoundary + 2 <= bodyBuffer.length &&
        bodyBuffer[afterBoundary] === 0x2d &&
        bodyBuffer[afterBoundary + 1] === 0x2d
      ) {
        const afterClose = afterBoundary + 2;
        if (
          afterClose === bodyBuffer.length ||
          (afterClose + 2 === bodyBuffer.length &&
            bodyBuffer[afterClose] === 0x0d &&
            bodyBuffer[afterClose + 1] === 0x0a)
        ) {
          delimIdx = idx;
          isClosing = true;
          break;
        }
      }
      searchFrom = idx + 1;
    }

    if (delimIdx < 0) {
      throw createHttpError(
        400,
        "INVALID_MULTIPART",
        "Unterminated multipart section or missing closing boundary delimiter",
      );
    }

    const partChunk = bodyBuffer.subarray(cursor, delimIdx);
    const hdrEnd = partChunk.indexOf(headerEndMarker);
    if (hdrEnd < 0) {
      throw createHttpError(400, "INVALID_MULTIPART", "Malformed multipart part headers");
    }

    const headerText = partChunk.subarray(0, hdrEnd).toString("utf8");
    const payload = partChunk.subarray(hdrEnd + headerEndMarker.length);

    const headers = Object.create(null);
    for (const line of headerText.split("\r\n")) {
      const colon = line.indexOf(":");
      if (colon <= 0) {
        throw createHttpError(400, "INVALID_MULTIPART", "Malformed header line inside multipart part");
      }
      const key = line.slice(0, colon).trim().toLowerCase();
      const val = line.slice(colon + 1).trim();
      headers[key] = val;
    }

    const disp = parseContentDisposition(headers["content-disposition"]);
    parts.push({
      name: disp.name,
      filename: disp.filename,
      contentType: headers["content-type"] || null,
      data: payload,
    });

    if (isClosing) {
      sawClosingBoundary = true;
      break;
    }
    cursor = delimIdx + nextDelimPrefix.length + 2;
  }

  if (!sawClosingBoundary) {
    throw createHttpError(400, "INVALID_MULTIPART", "Missing closing RFC 7578 multipart boundary");
  }
  return parts;
}

async function parseJsonRequestBody(req, { checkDuplicateSha256 = false, uniqueFields = false } = {}) {
  const buf = await readRequestBodyBounded(req, MAX_JSON_BYTES);
  if (buf.length === 0) {
    return {};
  }
  const text = buf.toString("utf8");
  let parsed;
  try {
    parsed = JSON.parse(text);
  } catch {
    throw createHttpError(400, "INVALID_JSON", "Request body is not valid JSON");
  }
  if (!parsed || typeof parsed !== "object" || Array.isArray(parsed)) {
    throw createHttpError(400, "INVALID_JSON", "JSON request body must be an object");
  }
  if (checkDuplicateSha256 || uniqueFields) checkTopLevelKeys(text, uniqueFields);
  return parsed;
}

function mapErrorToHttpStatus(err) {
  if (Number.isInteger(err?.statusCode) && err.statusCode >= 400 && err.statusCode < 600) {
    return err.statusCode;
  }
  const code = String(err?.code || "");
  if (code === "TV_JOB_CONFLICT") {
    return 409;
  }
  if (code === "PAYLOAD_TOO_LARGE") {
    return 413;
  }
  if (code === "CSRF_HEADER_REQUIRED" || code === "FORBIDDEN_ORIGIN" || code === "ROOT_REQUIRED") {
    return 403;
  }
  if (code === "TV_NOT_FOUND" || code === "JOB_NOT_FOUND" || code === "NOT_FOUND") {
    return 404;
  }
  if (code === "METHOD_NOT_ALLOWED") {
    return 405;
  }
  if (
    code.startsWith("INVALID_") ||
    code.startsWith("IPK_") ||
    code === "MISSING_CHECKSUM" ||
    code === "CHECKSUM_MISMATCH" ||
    code === "NO_STORED_KEY" ||
    code === "NO_SESSION_TOKEN" ||
    code === "KEY_PEM_INVALID" ||
    code === "KEY_TOO_LARGE" ||
    code === "KEY_SERVER_REDIRECT" ||
    code === "SYMLINK_NOT_ALLOWED" ||
    code === "INSECURE_KEY_PERMISSIONS"
  ) {
    return 400;
  }
  if (
    code === "KEY_SERVER_OFF" ||
    code === "KEY_SERVER_HTTP_ERROR" ||
    code === "CONNECTION_REFUSED" ||
    code === "CONNECTION_TIMEOUT" ||
    code === "HOST_KEY_MISMATCH" ||
    code === "AUTH_FAILED" ||
    code === "LEGACY_SSH_NEGOTIATION_FAILED" ||
    code === "RELEASE_NOT_FOUND" ||
    code === "RELEASE_HTTP_ERROR" ||
    code === "RELEASE_NETWORK_ERROR" ||
    code === "RELEASE_TIMEOUT" ||
    code === "BOOTSTRAP_FAILED"
  ) {
    return 502;
  }
  return 500;
}

export class WebWizardServer {
  /**
   * @param {{
   *   workflow: import("./workflow.mjs").InstallerWorkflow,
   *   ingress?: boolean,
   *   bindHost?: string,
   *   port?: number,
   *   allowedIngressIps?: string[],
   *   wwwrootDir?: string,
   * }} options
   */
  constructor({
    workflow,
    ingress = false,
    bindHost = null,
    port = null,
    allowedIngressIps = DEFAULT_ALLOWED_INGRESS_IPS,
    wwwrootDir = WWWROOT_DIR,
    clockMs = null,
  } = {}) {
    if (!workflow || typeof workflow !== "object") {
      throw createHttpError(500, "INVALID_ARGUMENT", "WebWizardServer requires workflow");
    }

    this.workflow = workflow;
    this.store = workflow.store;
    this.scheduler = workflow.scheduler;
    this.updates = new AutomaticUpdates(workflow);
    this.ingress = ingress === true;
    this.wwwrootDir = path.resolve(wwwrootDir);
    this.allowedIngressIps = Array.from(allowedIngressIps);
    const ingressPeer = (process.env.HERALD_WEBOS_INGRESS_IP ?? "").trim();
    if (this.ingress && ingressPeer && allowedIngressIps === DEFAULT_ALLOWED_INGRESS_IPS) {
      if (!net.isIP(ingressPeer) || ["0.0.0.0", "::"].includes(ingressPeer)) throw createHttpError(400, "INVALID_ARGUMENT", "Expected one Supervisor IP address.");
      this.allowedIngressIps = [ingressPeer, "127.0.0.1", "::1"];
    }
    this.debug = process.env.HERALD_WEBOS_LOG_LEVEL === "debug";
    this._clockMs = typeof clockMs === "function" ? clockMs : () => Date.now();

    const resolvedHost =
      typeof bindHost === "string" && bindHost.trim().length > 0
        ? bindHost.trim()
        : (this.ingress ? "0.0.0.0" : "127.0.0.1");

    if (!this.ingress && !STANDALONE_ALLOWED_BIND_HOSTS.has(resolvedHost.toLowerCase())) {
      throw createHttpError(
        400,
        "INVALID_BIND_HOST",
        `Standalone mode only permits loopback bind hosts (127.0.0.1, localhost, ::1); rejected "${resolvedHost}"`,
      );
    }

    const resolvedPort = port !== null && port !== undefined
      ? port
      : (this.ingress ? DEFAULT_INGRESS_PORT : DEFAULT_STANDALONE_PORT);
    if (!Number.isInteger(resolvedPort) || resolvedPort < 0 || resolvedPort > 65_535) {
      throw createHttpError(400, "INVALID_PORT", `Invalid port "${String(resolvedPort)}"`);
    }

    this.bindHost = resolvedHost;
    this.port = resolvedPort;
    this.jobs = new Map();
    this._bootstrapSecrets = new Map();
    this._server = null;
    this._listeningPort = null;
  }

  _purgeExpiredBootstrapSecrets() {
    const now = this._clockMs();
    for (const [jobId, slot] of this._bootstrapSecrets.entries()) {
      if (!slot || slot.expiresAtMs <= now) {
        this._bootstrapSecrets.delete(jobId);
      }
    }
  }

  _setBaseSecurityHeaders(res, isApi) {
    res.setHeader("X-Content-Type-Options", "nosniff");
    res.setHeader("Referrer-Policy", "no-referrer");
    res.setHeader("X-Frame-Options", "SAMEORIGIN");
    res.setHeader("Content-Security-Policy", CSP_HEADER);
    if (isApi) {
      res.setHeader("Cache-Control", "no-store");
    }
  }

  _sendJson(res, statusCode, payload, extraHeaders = {}, req = null) {
    if (res.headersSent) {
      return;
    }
    this._setBaseSecurityHeaders(res, true);
    if (statusCode === 413 || (req && !req.complete)) {
      res.setHeader("Connection", "close");
    }
    for (const [k, v] of Object.entries(extraHeaders)) {
      res.setHeader(k, v);
    }
    const body = `${JSON.stringify(payload)}\n`;
    res.statusCode = statusCode;
    res.setHeader("Content-Type", "application/json; charset=utf-8");
    res.setHeader("Content-Length", Buffer.byteLength(body));
    res.end(body);
  }

  _sendStatic(res, staticEntry, isHead) {
    const fullPath = path.join(this.wwwrootDir, staticEntry.file);
    let content;
    try {
      content = fs.readFileSync(fullPath);
    } catch {
      this._sendJson(res, 404, { ok: false, code: "NOT_FOUND", error: "Static asset not found" });
      return;
    }
    this._setBaseSecurityHeaders(res, false);
    res.setHeader("Cache-Control", "no-cache");
    res.statusCode = 200;
    res.setHeader("Content-Type", staticEntry.contentType);
    res.setHeader("Content-Length", content.length);
    if (isHead) {
      res.end();
    } else {
      res.end(content);
    }
  }

  _createJobRecord(meta) {
    if (this.jobs.size >= MAX_JOBS) {
      let evictKey = null;
      for (const [id, job] of this.jobs.entries()) {
        if (job.status !== "running") {
          evictKey = id;
          break;
        }
      }
      if (evictKey === null) {
        evictKey = this.jobs.keys().next().value;
      }
      if (evictKey !== undefined) {
        this.jobs.delete(evictKey);
        this._bootstrapSecrets.delete(evictKey);
      }
    }

    const jobId = `job-${crypto.randomBytes(8).toString("hex")}`;
    const record = {
      id: jobId,
      status: "running",
      createdUtc: new Date().toISOString(),
      updatedUtc: new Date().toISOString(),
      completedUtc: null,
      tvId: meta.tvId,
      host: meta.host,
      mode: meta.mode,
      source: meta.source,
      events: [],
      eventsTruncated: false,
      result: null,
      error: null,
      errorCode: null,
    };
    this.jobs.set(jobId, record);
    return record;
  }

  _appendJobEvent(job, event) {
    // Log only stage identifiers, never payloads, addresses, URLs or credentials.
    if (this.debug && /^[a-z_]{1,40}$/.test(event.stage)) console.debug("Herald installer stage", event.stage);
    job.updatedUtc = new Date().toISOString();
    if (job.events.length >= MAX_EVENTS_PER_JOB) {
      job.events.shift();
      job.eventsTruncated = true;
    }
    job.events.push({
      stage: event.stage || "progress",
      message: String(event.message || ""),
      timestampUtc: event.timestampUtc || new Date().toISOString(),
    });
  }

  _matchRoute(pathname) {
    if (Object.hasOwn(STATIC_FILES, pathname)) {
      return { kind: "static", entry: STATIC_FILES[pathname], methods: ["GET", "HEAD"] };
    }
    switch (pathname) {
      case "/api/info":
        return { kind: "api", handler: "info", methods: ["GET"] };
      case "/api/scan":
        return { kind: "api", handler: "scan", methods: ["POST"] };
      case "/api/probe":
        return { kind: "api", handler: "probe", methods: ["POST"] };
      case "/api/tvs":
        return { kind: "api", handler: "tvs", methods: ["GET"] };
      case "/api/tvs/pair-key":
        return { kind: "api", handler: "pairKey", methods: ["POST"] };
      case "/api/tvs/test-root":
        return { kind: "api", handler: "testRoot", methods: ["POST"] };
      case "/api/tvs/enroll-root":
        return { kind: "api", handler: "enrollRoot", methods: ["POST"] };
      case "/api/tvs/reset-host-key":
        return { kind: "api", handler: "resetHostKey", methods: ["POST"] };
      case "/api/devmode/status":
        return { kind: "api", handler: "devmodeStatus", methods: ["GET"] };
      case "/api/devmode/renew":
        return { kind: "api", handler: "devmodeRenew", methods: ["POST"] };
      case "/api/auto-updates":
        return { kind: "api", handler: "autoUpdates", methods: ["GET", "POST"] };
      case "/api/install":
        return { kind: "api", handler: "install", methods: ["POST"] };
      case "/api/tv/elevate":
        return { kind: "api", handler: "elevate", methods: ["POST"] };
      case "/api/tv/launch":
        return { kind: "api", handler: "launch", methods: ["POST"] };
      case "/api/tv/uninstall":
        return { kind: "api", handler: "uninstall", methods: ["POST"] };
      default:
        break;
    }

    if (pathname.startsWith("/api/tvs/")) {
      const rest = pathname.slice("/api/tvs/".length);
      if (rest.length > 0 && !rest.includes("/")) {
        let tvId;
        try {
          tvId = decodeURIComponent(rest);
        } catch {
          return { kind: "bad_request", error: "Malformed TV identifier encoding" };
        }
        return { kind: "api", handler: "deleteTv", params: { tvId }, methods: ["DELETE"] };
      }
    }

    if (pathname.startsWith("/api/jobs/")) {
      const rest = pathname.slice("/api/jobs/".length);
      if (rest.length > 0 && !rest.includes("/")) {
        let jobId;
        try {
          jobId = decodeURIComponent(rest);
        } catch {
          return { kind: "bad_request", error: "Malformed job identifier encoding" };
        }
        return { kind: "api", handler: "getJob", params: { jobId }, methods: ["GET"] };
      }
    }

    return null;
  }

  async _handleInstallRequest(req, res, rawQuery) {
    const querySha = parseRawQuerySha256(rawQuery);
    const searchParams = new URLSearchParams(rawQuery || "");
    const rawContentType = String(req.headers["content-type"] || "").trim();
    const contentTypeLower = rawContentType.split(";")[0].trim().toLowerCase();

    let installOpts;
    let uploadTempDir = null;

    try {
      if (contentTypeLower === "application/json" || contentTypeLower === "") {
        const body = await parseJsonRequestBody(req, { checkDuplicateSha256: true });

        let expectedSha256 = querySha.present ? querySha.value : null;
        const hasBodySha = Object.hasOwn(body, "sha256") || Object.hasOwn(body, "expectedSha256");
        if (hasBodySha) {
          if (Object.hasOwn(body, "sha256") && Object.hasOwn(body, "expectedSha256")) {
            throw createHttpError(400, "INVALID_SHA256", "Duplicate sha256 keys in request body");
          }
          if (querySha.present) {
            throw createHttpError(400, "INVALID_SHA256", "Duplicate sha256 across query and JSON body");
          }
          const rawSha = Object.hasOwn(body, "sha256") ? body.sha256 : body.expectedSha256;
          if (typeof rawSha !== "string" || !SHA256_HEX_REGEX.test(rawSha.trim())) {
            throw createHttpError(
              400,
              "INVALID_SHA256",
              "sha256 in JSON body must be a valid 64-character hex digest",
            );
          }
          expectedSha256 = rawSha.trim().toLowerCase();
        }

        // HTTP API never accepts arbitrary server-side filesystem ipkPath values.
        if (Object.hasOwn(body, "ipkPath") && body.ipkPath !== null && body.ipkPath !== undefined) {
          throw createHttpError(
            400,
            "INVALID_ARGUMENT",
            "Server-side ipkPath is not accepted over HTTP; upload .ipk bytes or use GitHub Release mode",
          );
        }

        let rawBootstrapClient = null;
        if (Object.hasOwn(body, "bootstrapClient") && body.bootstrapClient !== null && body.bootstrapClient !== undefined) {
          rawBootstrapClient = body.bootstrapClient;
        } else {
          const qClient = searchParams.get("bootstrapClient");
          if (qClient !== null && qClient !== "") {
            rawBootstrapClient = qClient;
          }
        }

        if (body.autoUpdates !== undefined && typeof body.autoUpdates !== "boolean") {
          throw createHttpError(400, "INVALID_ARGUMENT", "autoUpdates must be a boolean");
        }
        installOpts = {
          autoUpdates: body.autoUpdates ?? true,
          tv: body.tv || body.tvId || body.host || searchParams.get("tv") || "",
          mode: body.mode || searchParams.get("mode") || null,
          sshPort: parseOptionalIntParam(body.sshPort ?? searchParams.get("sshPort"), "sshPort"),
          ipkPath: null,
          expectedSha256,
          repo: typeof body.repo === "string" && body.repo.trim() ? body.repo.trim() : null,
          tag: typeof body.tag === "string" && body.tag.trim() ? body.tag.trim() : null,
          profile: typeof body.profile === "string" && body.profile.trim() ? body.profile.trim() : "overlay",
          launch: parseBoolParam(body.launch ?? searchParams.get("launch"), true),
          elevate: parseBoolParam(body.elevate ?? searchParams.get("elevate"), false),
          installInitd: parseBoolParam(body.installInitd ?? searchParams.get("installInitd"), false),
          bootstrap: parseBoolParam(body.bootstrap ?? searchParams.get("bootstrap"), false),
          bootstrapClient: rawBootstrapClient,
          source: "release",
        };
      } else if (contentTypeLower === "multipart/form-data") {
        const boundary = extractMultipartBoundary(rawContentType);
        const rawBody = await readRequestBodyBounded(req, MAX_UPLOAD_BYTES);
        const parts = parseMultipartFormDataStrict(rawBody, boundary);

        const fields = Object.create(null);
        let filePart = null;
        let shaPartCount = 0;
        let multipartSha = null;

        for (const part of parts) {
          const fieldName = part.name;
          if (part.filename !== null || fieldName === "ipk" || fieldName === "file") {
            if (filePart !== null) {
              throw createHttpError(400, "INVALID_MULTIPART", "Only one .ipk file part is permitted");
            }
            filePart = part;
            continue;
          }
          const textVal = part.data.toString("utf8");
          if (fieldName.toLowerCase() === "sha256" || fieldName.toLowerCase() === "expectedsha256") {
            shaPartCount += 1;
            if (shaPartCount > 1) {
              throw createHttpError(400, "INVALID_SHA256", "Duplicate sha256 multipart fields are not allowed");
            }
            const trimmed = textVal.trim();
            if (trimmed.length === 0 || !SHA256_HEX_REGEX.test(trimmed)) {
              throw createHttpError(
                400,
                "INVALID_SHA256",
                "sha256 multipart field must be a valid 64-character hex digest",
              );
            }
            multipartSha = trimmed.toLowerCase();
            continue;
          }
          fields[fieldName] = textVal.trim();
        }

        if (querySha.present && multipartSha !== null) {
          throw createHttpError(400, "INVALID_SHA256", "Duplicate sha256 across query and multipart body");
        }
        if (!filePart || filePart.data.length === 0) {
          throw createHttpError(400, "INVALID_MULTIPART", "Missing .ipk file upload part");
        }
        if (filePart.data.length > MAX_UPLOAD_BYTES) {
          throw createHttpError(413, "PAYLOAD_TOO_LARGE", `Uploaded .ipk exceeds ${MAX_UPLOAD_BYTES} bytes`);
        }

        uploadTempDir = fs.mkdtempSync(path.join(os.tmpdir(), "herald-wizard-upload-"));
        fs.chmodSync(uploadTempDir, 0o700);
        const stagedPath = path.join(uploadTempDir, "upload.ipk");
        fs.writeFileSync(stagedPath, filePart.data, { mode: 0o600 });

        installOpts = {
          tv: fields.tv || fields.tvId || fields.host || searchParams.get("tv") || "",
          mode: fields.mode || searchParams.get("mode") || null,
          sshPort: parseOptionalIntParam(fields.sshPort ?? searchParams.get("sshPort"), "sshPort"),
          ipkPath: stagedPath,
          expectedSha256: multipartSha ?? (querySha.present ? querySha.value : null),
          repo: null,
          tag: null,
          profile: fields.profile || searchParams.get("profile") || "overlay",
          launch: parseBoolParam(fields.launch ?? searchParams.get("launch"), true),
          elevate: parseBoolParam(fields.elevate ?? searchParams.get("elevate"), false),
          installInitd: parseBoolParam(fields.installInitd ?? searchParams.get("installInitd"), false),
          bootstrap: parseBoolParam(fields.bootstrap ?? searchParams.get("bootstrap"), false),
          bootstrapClient:
            fields.bootstrapClient !== undefined && fields.bootstrapClient !== ""
              ? fields.bootstrapClient
              : (searchParams.get("bootstrapClient") || null),
          source: "upload_multipart",
        };
      } else if (
        contentTypeLower === "application/octet-stream" ||
        contentTypeLower === "application/vnd.webos.ipk" ||
        contentTypeLower === "application/x-debian-package"
      ) {
        uploadTempDir = fs.mkdtempSync(path.join(os.tmpdir(), "herald-wizard-upload-"));
        fs.chmodSync(uploadTempDir, 0o700);
        const stagedPath = path.join(uploadTempDir, "upload.ipk");
        const bytesWritten = await streamRawUploadToFile(req, stagedPath, MAX_UPLOAD_BYTES);
        if (bytesWritten === 0) {
          throw createHttpError(400, "INVALID_ARGUMENT", "Uploaded .ipk body is empty");
        }

        installOpts = {
          tv: searchParams.get("tv") || searchParams.get("tvId") || searchParams.get("host") || "",
          mode: searchParams.get("mode") || null,
          sshPort: parseOptionalIntParam(searchParams.get("sshPort"), "sshPort"),
          ipkPath: stagedPath,
          expectedSha256: querySha.present ? querySha.value : null,
          repo: null,
          tag: null,
          profile: searchParams.get("profile") || "overlay",
          launch: parseBoolParam(searchParams.get("launch"), true),
          elevate: parseBoolParam(searchParams.get("elevate"), false),
          installInitd: parseBoolParam(searchParams.get("installInitd"), false),
          bootstrap: parseBoolParam(searchParams.get("bootstrap"), false),
          bootstrapClient: searchParams.get("bootstrapClient") || null,
          source: "upload_raw",
        };
      } else {
        throw createHttpError(
          415,
          "UNSUPPORTED_MEDIA_TYPE",
          `Unsupported Content-Type "${contentTypeLower}" for /api/install`,
        );
      }

      const validatedBootstrap = validateBootstrapOptions({
        bootstrap: installOpts.bootstrap,
        bootstrapClient: installOpts.bootstrapClient,
      });
      if (validatedBootstrap.bootstrapClient !== null && !validatedBootstrap.bootstrap) {
        throw createHttpError(400, "INVALID_ARGUMENT", "bootstrapClient requires bootstrap=true");
      }

      // Synchronously validate target & check canonicalized TV lock before creating the job.
      const target = this.workflow.resolveTvTarget({
        tv: installOpts.tv,
        mode: installOpts.mode,
        sshPort: installOpts.sshPort,
      });
      if (this.workflow.isTvLocked(target.host, target.sshPort)) {
        throw createHttpError(
          409,
          "TV_JOB_CONFLICT",
          `Another operation is already in progress for TV ${target.host}`,
        );
      }

      const job = this._createJobRecord({
        tvId: target.tvId,
        host: target.host,
        mode: target.mode,
        source: installOpts.source,
      });

      const dirToCleanup = uploadTempDir;
      uploadTempDir = null; // Ownership transferred to background job finally block.

      // Invoke workflow.install synchronously so activeTvLocks.add(lockKey) runs BEFORE returning 202.
      const prior = target.saved ? this.workflow.store.readUpdateSettings(target.tvId) : null;
      const installPromise = this.workflow.install({
        pauseUpdates: this.updates.pauseForInstall(installOpts),
        onPackageWritten: (installed, version) => this.updates.recordUpgrade(installed, prior, version, false),
        tv: installOpts.tv,
        mode: installOpts.mode,
        preserveSetup: target.saved && target.mode === "homebrew_root" ? "managed" : false,
        sshPort: installOpts.sshPort,
        ipkPath: installOpts.ipkPath,
        expectedSha256: installOpts.expectedSha256,
        repo: installOpts.repo,
        tag: installOpts.tag,
        profile: installOpts.profile,
        launch: installOpts.launch,
        elevate: installOpts.elevate,
        installInitd: installOpts.installInitd,
        bootstrap: validatedBootstrap.bootstrap,
        bootstrapClient: validatedBootstrap.bootstrapClient,
        onProgress: (ev) => this._appendJobEvent(job, ev),
      });

      installPromise
        .then(async (result) => {
          // Complete enrollment on the server even if the browser closes during installation.
          const updateStatus = await this.updates.afterInstall(target, installOpts, result, prior)
            .catch(() => "unavailable");
          this._purgeExpiredBootstrapSecrets();
          const { bootstrapSecret, ...safeResult } = result || {};
          job.status = "done";
          job.completedUtc = new Date().toISOString();
          job.updatedUtc = job.completedUtc;
          job.result = { ...safeResult, updateStatus };
          if (typeof bootstrapSecret === "string" && bootstrapSecret.length > 0) {
            const ttlMs = Math.min(
              MAX_BOOTSTRAP_SECRET_RETENTION_MS,
              Math.max(1000, (safeResult.bootstrapExpiresInSeconds || 600) * 1000),
            );
            this._bootstrapSecrets.set(job.id, {
              secret: bootstrapSecret,
              expiresAtMs: this._clockMs() + ttlMs,
            });
          }
        })
        .catch((err) => {
          job.status = "failed";
          job.completedUtc = new Date().toISOString();
          job.updatedUtc = job.completedUtc;
          job.errorCode = err?.code || "INSTALL_FAILED";
          job.error = String(err?.message || "Installation failed").replace(
            /\bh[bi]_[A-Za-z0-9_-]{43}\b/g,
            "[REDACTED]",
          );
        })
        .finally(() => {
          if (dirToCleanup) {
            fs.rmSync(dirToCleanup, { recursive: true, force: true });
          }
        });

      this._sendJson(res, 202, {
        ok: true,
        jobId: job.id,
        status: job.status,
      });
    } catch (err) {
      if (uploadTempDir) {
        fs.rmSync(uploadTempDir, { recursive: true, force: true });
      }
      throw err;
    }
  }

  async _handleApi(route, req, res, rawQuery) {
    switch (route.handler) {
      case "info": {
        let activeJobCount = 0;
        for (const job of this.jobs.values()) {
          if (job.status === "running") {
            activeJobCount += 1;
          }
        }
        this._sendJson(res, 200, {
          ok: true,
          version: "0.1.10",
          mode: this.ingress ? "ingress" : "standalone",
          ingress: this.ingress,
          defaultRepo: this.workflow.defaultRepo,
          localAddresses: getLocalLanAddresses(),
          devModeRenewal: this.scheduler.getHealthSummary(),
          activeJobCount,
        });
        return;
      }

      case "autoUpdates": {
        if (req.method === "POST") {
          const body = await parseJsonRequestBody(req);
          try {
            await this.updates.configure(body.tv, body.enabled);
          } catch (err) {
            if (err.code === "UPDATE_BLOCKED" || err.code === "TV_JOB_CONFLICT") throw err;
            throw createHttpError(409, "UPDATE_BLOCKED", "Check the saved TV, SSH access and installed Herald app first.");
          }
        }
        this._sendJson(res, 200, { ok: true, updates: this.updates.list(), disabled: this.updates.disabled() });
        return;
      }

      case "scan": {
        const body = await parseJsonRequestBody(req);
        const timeoutMs = parseOptionalIntParam(body.timeoutMs, "timeoutMs") ?? 4000;
        const result = await this.workflow.scan({ timeoutMs });
        this._sendJson(res, 200, { ok: true, ...result });
        return;
      }

      case "probe": {
        const body = await parseJsonRequestBody(req);
        const tv = body.tv || body.host || body.tvId || "";
        const result = await this.workflow.status({ tv });
        this._sendJson(res, 200, { ok: true, ...result });
        return;
      }

      case "tvs": {
        this._sendJson(res, 200, {
          ok: true,
          tvs: this.workflow.listSavedTvs(),
        });
        return;
      }

      case "pairKey": {
        const body = await parseJsonRequestBody(req);
        const result = await this.workflow.pairKey({
          host: body.host,
          passphrase: body.passphrase,
          tvId: body.tvId || null,
          name: body.name || null,
          heraldPort: parseOptionalIntParam(body.heraldPort, "heraldPort"),
          keyServerPort: parseOptionalIntParam(body.keyServerPort, "keyServerPort") ?? 9991,
          sshPort: parseOptionalIntParam(body.sshPort, "sshPort") ?? 9922,
        });
        this._sendJson(res, 200, result);
        return;
      }

      case "testRoot": {
        const body = await parseJsonRequestBody(req, { uniqueFields: true });
        if (typeof body.tv !== "string" || Object.keys(body).length !== 1) {
          throw createHttpError(400, "INVALID_ARGUMENT", "Choose a saved rooted TV.");
        }
        this._sendJson(res, 200, await this.workflow.testRootSsh({ tv: body.tv }));
        return;
      }

      case "enrollRoot": {
        const body = await parseJsonRequestBody(req, { uniqueFields: true });
        const fields = ["host", "tvId", "name", "sshPort", "heraldPort", "authMode", "privateKey"];
        const { authMode = "root_none" } = body;
        if (Object.hasOwn(body, "sshPort") && (body.sshPort === null ||
            !["string", "number"].includes(typeof body.sshPort) || body.sshPort === "")) {
          throw createHttpError(400, "INVALID_ARGUMENT", "Omit sshPort or supply a valid SSH port.");
        }
        if (Object.keys(body).some(k => !fields.includes(k)) ||
            !["key", "root_none", "generate"].includes(authMode) ||
            (authMode === "key" ? typeof body.privateKey !== "string" : Object.hasOwn(body, "privateKey"))) {
          throw createHttpError(400, "INVALID_ARGUMENT", "Choose generate, root_none or key with privateKey file contents. Server paths and passwords are unsupported.");
        }
        const result = await this.workflow.enrollRootedTv({
          host: body.host,
          tvId: body.tvId || null,
          name: body.name || null,
          sshPort: parseOptionalIntParam(body.sshPort, "sshPort") ?? undefined,
          authMode,
          heraldPort: parseOptionalIntParam(body.heraldPort, "heraldPort"),
          privateKey: body.privateKey,
        });
        this._sendJson(res, 200, result);
        return;
      }

      case "resetHostKey": {
        const body = await parseJsonRequestBody(req);
        const tv = body.tv || body.tvId || body.host || "";
        const result = await this.workflow.resetHostKey({ tv });
        this._sendJson(res, 200, result);
        return;
      }

      case "deleteTv": {
        const tvId = validateTvId(route.params.tvId);
        const result = await this.workflow.deleteTv({ tv: tvId });
        this._sendJson(res, 200, result);
        return;
      }

      case "devmodeStatus": {
        this._sendJson(res, 200, {
          ok: true,
          ...this.scheduler.getHealthSummary(),
        });
        return;
      }

      case "devmodeRenew": {
        const body = await parseJsonRequestBody(req);
        const tv = body.tv || body.tvId || body.host || null;
        if (tv) {
          const result = await this.workflow.renewDevMode({
            tv,
            syncTokenFromTv: parseBoolParam(body.syncTokenFromTv, false),
          });
          this._sendJson(res, 200, result);
          return;
        }
        const sweep = await this.scheduler.runSweep();
        this._sendJson(res, 200, { ok: true, sweep });
        return;
      }

      case "install": {
        await this._handleInstallRequest(req, res, rawQuery);
        return;
      }

      case "getJob": {
        this._purgeExpiredBootstrapSecrets();
        const job = this.jobs.get(route.params.jobId);
        if (!job) {
          this._sendJson(res, 404, { ok: false, code: "JOB_NOT_FOUND", error: "Job not found" });
          return;
        }
        let responseJob = job;
        if (job.status === "done" && this._bootstrapSecrets.has(job.id)) {
          const slot = this._bootstrapSecrets.get(job.id);
          this._bootstrapSecrets.delete(job.id);
          if (slot && slot.expiresAtMs > this._clockMs() && job.result && typeof job.result === "object") {
            responseJob = {
              ...job,
              result: {
                ...job.result,
                bootstrapSecret: slot.secret,
              },
            };
          }
        }
        this._sendJson(res, 200, { ok: true, job: responseJob });
        return;
      }

      case "elevate": {
        const body = await parseJsonRequestBody(req);
        const result = await this.workflow.elevate({
          tv: body.tv || body.tvId || body.host || "",
          serviceId: body.serviceId || HERALD_SERVICE_ID,
          installInitd: parseBoolParam(body.installInitd, true),
          sshPort: parseOptionalIntParam(body.sshPort, "sshPort"),
        });
        this._sendJson(res, 200, result);
        return;
      }

      case "launch": {
        const body = await parseJsonRequestBody(req);
        const result = await this.workflow.launch({
          tv: body.tv || body.tvId || body.host || "",
          appId: body.appId || HERALD_APP_ID,
          sshPort: parseOptionalIntParam(body.sshPort, "sshPort"),
        });
        this._sendJson(res, 200, result);
        return;
      }

      case "uninstall": {
        const body = await parseJsonRequestBody(req);
        const result = await this.workflow.uninstall({
          tv: body.tv || body.tvId || body.host || "",
          appId: body.appId || HERALD_APP_ID,
          sshPort: parseOptionalIntParam(body.sshPort, "sshPort"),
        });
        this._sendJson(res, 200, result);
        return;
      }

      default:
        this._sendJson(res, 404, { ok: false, code: "NOT_FOUND", error: "Route not found" });
    }
  }

  async _handleRequest(req, res) {
    // 1. Peer IP trust boundary guard.
    const remoteAddress = req.socket?.remoteAddress || null;
    const allowed = this.ingress
      ? isAllowedIngressRemote(remoteAddress, this.allowedIngressIps)
      : isLoopbackRemote(remoteAddress);

    if (!allowed) {
      this._sendJson(res, 403, {
        ok: false,
        code: "FORBIDDEN_ORIGIN",
        error: this.ingress
          ? "Direct connections outside Home Assistant Ingress proxy are forbidden"
          : "Only loopback connections are permitted in standalone mode",
      }, {}, req);
      return;
    }

    // 2. Parse raw path & query string (preserving raw query for strict sha256 validation).
    const rawUrl = req.url || "/";
    const qIdx = rawUrl.indexOf("?");
    const pathname = qIdx >= 0 ? rawUrl.slice(0, qIdx) : rawUrl;
    const rawQuery = qIdx >= 0 ? rawUrl.slice(qIdx + 1) : "";
    const method = String(req.method || "GET").toUpperCase();

    const route = this._matchRoute(pathname);
    if (!route) {
      this._sendJson(res, 404, { ok: false, code: "NOT_FOUND", error: "Not found" }, {}, req);
      return;
    }
    if (route.kind === "bad_request") {
      this._sendJson(res, 400, { ok: false, code: "INVALID_ARGUMENT", error: route.error }, {}, req);
      return;
    }

    // 3. Method guard (405 Method Not Allowed).
    if (!route.methods.includes(method)) {
      this._sendJson(
        res,
        405,
        {
          ok: false,
          code: "METHOD_NOT_ALLOWED",
          error: `Method ${method} is not allowed on ${pathname}`,
        },
        { Allow: route.methods.join(", ") },
        req,
      );
      return;
    }

    // 4. Static asset serving.
    if (route.kind === "static") {
      this._sendStatic(res, route.entry, method === "HEAD");
      return;
    }

    // 5. CSRF header guard on every POST and DELETE route.
    if (method === "POST" || method === "DELETE") {
      const csrfHeader = req.headers["x-herald-wizard"];
      if (typeof csrfHeader !== "string" || csrfHeader.trim() !== "1") {
        this._sendJson(res, 403, {
          ok: false,
          code: "CSRF_HEADER_REQUIRED",
          error: "Missing required X-Herald-Wizard: 1 header",
        }, {}, req);
        return;
      }
    }

    // 6. Dispatch API handler.
    try {
      await this._handleApi(route, req, res, rawQuery);
    } catch (err) {
      const statusCode = mapErrorToHttpStatus(err);
      this._sendJson(res, statusCode, {
        ok: false,
        code: err?.code || "INTERNAL_ERROR",
        error: err?.message || "Internal server error",
      }, {}, req);
    }
  }

  async start() {
    if (this._server) {
      return this.getAddressInfo();
    }

    this._server = http.createServer((req, res) => {
      this._handleRequest(req, res).catch((err) => {
        if (!res.headersSent) {
          this._sendJson(res, 500, {
            ok: false,
            code: err?.code || "INTERNAL_ERROR",
            error: "Unexpected internal server error",
          });
        } else if (!res.writableEnded) {
          res.end();
        }
      });
    });

    await new Promise((resolve, reject) => {
      const onError = (err) => {
        this._server?.off("listening", onListening);
        this._server = null;
        reject(err);
      };
      const onListening = () => {
        this._server?.off("error", onError);
        const addr = this._server.address();
        this._listeningPort = typeof addr === "object" && addr ? addr.port : this.port;
        resolve();
      };
      this._server.once("error", onError);
      this._server.once("listening", onListening);
      this._server.listen(this.port, this.bindHost);
    });

    this.scheduler.start();
    this.updates.start();
    return this.getAddressInfo();
  }

  getAddressInfo() {
    const port = this._listeningPort ?? this.port;
    const displayHost = net.isIPv6(this.bindHost) ? `[${this.bindHost}]` : this.bindHost;
    return {
      host: this.bindHost,
      port,
      ingress: this.ingress,
      url: `http://${displayHost}:${port}`,
    };
  }

  async close() {
    this.scheduler.stop();
    await this.updates.stop();
    this._bootstrapSecrets.clear();
    if (!this._server) {
      return;
    }
    const server = this._server;
    this._server = null;
    this._listeningPort = null;

    await new Promise((resolve) => {
      server.close(() => resolve());
      if (typeof server.closeIdleConnections === "function") {
        server.closeIdleConnections();
      }
    });
  }
}
