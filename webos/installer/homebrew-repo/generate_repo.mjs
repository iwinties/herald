#!/usr/bin/env node
/**
 * Clean-room, zero-dependency webosbrew Homebrew Channel repository generator,
 * Ed25519 signer, and offline verifier for Herald on LG webOS.
 *
 * Pure Node.js (>= 20) ESM using built-in modules only — zero third-party npm
 * packages and zero external openssl/ar/tar CLI dependencies.
 */

import crypto from "node:crypto";
import fs from "node:fs";
import net from "node:net";
import path from "node:path";
import { pathToFileURL } from "node:url";
import zlib from "node:zlib";

export const MAX_IPK_BYTES = 67_108_864; // 64 MiB
export const MAX_UNCOMPRESSED_BYTES = 134_217_728; // 128 MiB
export const MAX_TAR_ENTRIES = 4096;
export const MAX_MANIFEST_BYTES = 8 * 1024 * 1024; // 8 MiB
export const MAX_SHA256SUMS_BYTES = 65_536; // 64 KiB
export const MAX_PEM_BYTES = 16_384; // 16 KiB
export const MAX_SIG_BYTES = 4096;
export const MAX_URL_LENGTH = 2048;

export const PACKAGE_ID_REGEX = /^[a-z0-9][a-z0-9._-]{1,127}$/;
export const SHA256_HEX_REGEX = /^[0-9a-f]{64}$/;
export const VALID_APP_TYPES = Object.freeze(["web", "native", "qml"]);
export const VALID_CATEGORIES = Object.freeze([
  "homemedia",
  "streaming",
  "multimedia",
  "game",
  "system",
  "utility",
  "screensaver",
  "launcher",
  "amblight",
  "internet",
]);
export const VALID_POOLS = Object.freeze(["main", "non-free"]);
export const MAX_SHORT_DESCRIPTION_LEN = 80;
export const RESERVED_NON_PUBLIC_TLDS = Object.freeze([
  "local",
  "localhost",
  "internal",
  "lan",
  "home",
  "arpa",
  "localdomain",
  "invalid",
  "test",
  "example",
]);

const RESERVED_TLD_SET = new Set(RESERVED_NON_PUBLIC_TLDS);
const DNS_LABEL_REGEX = /^[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?$/;
const SAFE_BASENAME_REGEX = /^[A-Za-z0-9][A-Za-z0-9._-]{0,127}$/;
const VERSION_REGEX = /^[0-9A-Za-z][0-9A-Za-z.+_~-]{0,63}$/;
const AR_MAGIC = Buffer.from("!<arch>\n", "ascii");
const MAX_LONGLINK_BYTES = 4096;

const DEFAULT_SOURCE_URL = "https://github.com/iwinties/herald";
const DEFAULT_CATEGORY = "utility";
const DEFAULT_POOL = "main";
const DEFAULT_SHORT_DESCRIPTION =
  "Local notifications, live cameras, and Quick Controls for LG webOS TVs.";
const DEFAULT_FULL_DESCRIPTION =
  "Herald displays rich local smart-home notifications, live camera previews, and remote Quick Controls on LG webOS TVs via Home Assistant or Herald TV Companion, with zero cloud dependency.";

export class RepoValidationError extends Error {
  constructor(code, message) {
    super(`[${code}] ${message}`);
    this.name = "RepoValidationError";
    this.code = code;
  }
}

function isPlainObject(value) {
  return value !== null && typeof value === "object" && !Array.isArray(value);
}

function assertNonEmptyString(value, fieldName, { singleLine = false, maxLen = 16_384 } = {}) {
  if (typeof value !== "string" || value.trim().length === 0) {
    throw new RepoValidationError(
      "INVALID_FIELD",
      `${fieldName} must be a non-empty string`,
    );
  }
  if (value.length > maxLen) {
    throw new RepoValidationError(
      "INVALID_FIELD",
      `${fieldName} exceeds maximum length (${maxLen})`,
    );
  }
  if (value.includes("\0")) {
    throw new RepoValidationError(
      "INVALID_FIELD",
      `${fieldName} must not contain NUL bytes`,
    );
  }
  if (singleLine && /[\r\n]/.test(value)) {
    throw new RepoValidationError(
      "INVALID_FIELD",
      `${fieldName} must be a single line`,
    );
  }
  return value;
}

function pathExistsLstat(filePath) {
  try {
    fs.lstatSync(filePath);
    return true;
  } catch (err) {
    if (err && err.code === "ENOENT") {
      return false;
    }
    throw err;
  }
}

function assertNotSymlinkAndRegularFile(filePath, label) {
  let lstat;
  try {
    lstat = fs.lstatSync(filePath);
  } catch (err) {
    if (err && err.code === "ENOENT") {
      throw new RepoValidationError("FILE_NOT_FOUND", `${label} does not exist: ${filePath}`);
    }
    throw new RepoValidationError("IO_ERROR", `Unable to inspect ${label}: ${err.message}`);
  }
  if (lstat.isSymbolicLink()) {
    throw new RepoValidationError("UNSAFE_SYMLINK", `${label} must not be a symbolic link: ${filePath}`);
  }
  if (!lstat.isFile()) {
    throw new RepoValidationError("INVALID_FILE", `${label} must be a regular file: ${filePath}`);
  }
  return lstat;
}

function readRegularFileBounded(filePath, maxBytes, label) {
  const stat = assertNotSymlinkAndRegularFile(filePath, label);
  if (stat.size > maxBytes) {
    throw new RepoValidationError(
      "FILE_TOO_LARGE",
      `${label} size (${stat.size} B) exceeds limit (${maxBytes} B)`,
    );
  }
  const buf = fs.readFileSync(filePath);
  if (buf.length > maxBytes) {
    throw new RepoValidationError(
      "FILE_TOO_LARGE",
      `${label} size (${buf.length} B) exceeds limit (${maxBytes} B)`,
    );
  }
  return buf;
}

function sha256Hex(data) {
  return crypto.createHash("sha256").update(data).digest("hex");
}

function timingSafeHexEqual(a, b) {
  if (typeof a !== "string" || typeof b !== "string") {
    return false;
  }
  if (!SHA256_HEX_REGEX.test(a) || !SHA256_HEX_REGEX.test(b)) {
    return false;
  }
  return crypto.timingSafeEqual(Buffer.from(a, "ascii"), Buffer.from(b, "ascii"));
}

function writeStagedTempFile(targetPath, data, mode) {
  const parentDir = path.dirname(targetPath);
  fs.mkdirSync(parentDir, { recursive: true });
  const base = path.basename(targetPath);
  const tmpPath = path.join(
    parentDir,
    `.${base}.${process.pid}.${crypto.randomBytes(6).toString("hex")}.tmp`,
  );
  const buf = Buffer.isBuffer(data) ? data : Buffer.from(data, "utf8");
  let fd = null;
  try {
    fd = fs.openSync(
      tmpPath,
      fs.constants.O_WRONLY | fs.constants.O_CREAT | fs.constants.O_EXCL,
      mode,
    );
    fs.fchmodSync(fd, mode);
    fs.writeFileSync(fd, buf);
    fs.fsyncSync(fd);
    fs.closeSync(fd);
    fd = null;
    fs.chmodSync(tmpPath, mode);
    return tmpPath;
  } catch (err) {
    if (fd !== null) {
      try {
        fs.closeSync(fd);
      } catch {
        // ignore close failure on cleanup
      }
    }
    try {
      fs.rmSync(tmpPath, { force: true });
    } catch {
      // ignore temp cleanup failure
    }
    throw err;
  }
}

function writeAtomicFile(targetPath, data, mode) {
  const tmpPath = writeStagedTempFile(targetPath, data, mode);
  try {
    fs.renameSync(tmpPath, targetPath);
  } catch (err) {
    try {
      fs.rmSync(tmpPath, { force: true });
    } catch {
      // ignore temp cleanup failure
    }
    throw err;
  }
}

/**
 * Validate that a URL is a strict public HTTPS FQDN URL:
 * - WHATWG URL with protocol === "https:"
 * - No embedded username/password (or empty userinfo "@")
 * - No IPv4 or IPv6 literals
 * - Dotted public FQDN hostname (no trailing dot, valid DNS labels)
 * - Rejects "localhost" and every TLD in RESERVED_NON_PUBLIC_TLDS
 */
export function validatePublicHttpsUrl(urlStr) {
  if (typeof urlStr !== "string" || urlStr.length === 0) {
    throw new RepoValidationError("INVALID_URL", "URL must be a non-empty string");
  }
  if (urlStr.length > MAX_URL_LENGTH) {
    throw new RepoValidationError("INVALID_URL", `URL exceeds maximum length (${MAX_URL_LENGTH})`);
  }
  if (/[\s\x00-\x1f\x7f]/.test(urlStr)) {
    throw new RepoValidationError("INVALID_URL", "URL must not contain whitespace or control characters");
  }

  let parsed;
  try {
    parsed = new URL(urlStr);
  } catch {
    throw new RepoValidationError("INVALID_URL", `Malformed URL: ${urlStr}`);
  }

  if (parsed.protocol !== "https:") {
    throw new RepoValidationError("INVALID_URL", `URL must use https: scheme (got ${parsed.protocol})`);
  }

  // Reject any userinfo including empty "@host" authority form
  if (parsed.username !== "" || parsed.password !== "") {
    throw new RepoValidationError("INVALID_URL", "URL must not contain embedded username or password");
  }
  const schemeEnd = urlStr.indexOf("://");
  if (schemeEnd === -1) {
    throw new RepoValidationError("INVALID_URL", `URL missing authority delimiter: ${urlStr}`);
  }
  const afterScheme = urlStr.slice(schemeEnd + 3);
  const authorityEnd = afterScheme.search(/[/?#]/);
  const rawAuthority = authorityEnd === -1 ? afterScheme : afterScheme.slice(0, authorityEnd);
  if (rawAuthority.includes("@")) {
    throw new RepoValidationError("INVALID_URL", "URL must not contain embedded userinfo (@)");
  }

  const host = parsed.hostname.toLowerCase();
  if (!host) {
    throw new RepoValidationError("INVALID_URL", "URL must include a hostname");
  }

  if (parsed.port !== "") {
    const portNum = Number(parsed.port);
    if (!Number.isInteger(portNum) || portNum < 1 || portNum > 65535) {
      throw new RepoValidationError("INVALID_URL", `Invalid URL port: ${parsed.port}`);
    }
  }

  // Reject IPv4/IPv6 literals (strip brackets for IPv6 check)
  const bareHost = host.startsWith("[") && host.endsWith("]") ? host.slice(1, -1) : host;
  if (host.includes("[") || host.includes("]") || net.isIP(bareHost) !== 0) {
    throw new RepoValidationError("INVALID_URL", `IP literal hostnames are not permitted: ${host}`);
  }

  if (host === "localhost") {
    throw new RepoValidationError("INVALID_URL", "localhost URLs are not permitted");
  }

  if (host.endsWith(".")) {
    throw new RepoValidationError("INVALID_URL", `Trailing-dot hostnames are not permitted: ${host}`);
  }

  if (!host.includes(".")) {
    throw new RepoValidationError("INVALID_URL", `Hostname must be a dotted public FQDN: ${host}`);
  }

  if (host.length > 253) {
    throw new RepoValidationError("INVALID_URL", `Hostname exceeds 253 characters: ${host}`);
  }

  const labels = host.split(".");
  if (labels.length < 2) {
    throw new RepoValidationError("INVALID_URL", `Hostname must be a dotted public FQDN: ${host}`);
  }
  for (const label of labels) {
    if (!DNS_LABEL_REGEX.test(label)) {
      throw new RepoValidationError("INVALID_URL", `Invalid DNS label '${label}' in hostname: ${host}`);
    }
  }

  const tld = labels[labels.length - 1];
  if (/^\d+$/.test(tld)) {
    throw new RepoValidationError("INVALID_URL", `Numeric TLD is not permitted: ${host}`);
  }
  if (RESERVED_TLD_SET.has(tld)) {
    throw new RepoValidationError("INVALID_URL", `Reserved non-public TLD '.${tld}' is not permitted: ${host}`);
  }

  return urlStr;
}

// ---------------------------------------------------------------------------
// Self-contained pure-Node .ipk (ar + USTAR tar.gz) reader
// ---------------------------------------------------------------------------

function parseArArchive(buffer) {
  if (!Buffer.isBuffer(buffer) || buffer.length < AR_MAGIC.length) {
    throw new RepoValidationError("IPK_AR_INVALID", "File is too small to be an ar archive");
  }
  if (!buffer.subarray(0, AR_MAGIC.length).equals(AR_MAGIC)) {
    throw new RepoValidationError("IPK_AR_INVALID", "Missing ar archive magic header '!<arch>\\n'");
  }

  const members = [];
  let offset = AR_MAGIC.length;

  while (offset < buffer.length) {
    if (offset + 60 > buffer.length) {
      throw new RepoValidationError("IPK_AR_INVALID", `Truncated ar member header at offset ${offset}`);
    }
    const header = buffer.subarray(offset, offset + 60);
    if (header[58] !== 0x60 || header[59] !== 0x0a) {
      throw new RepoValidationError("IPK_AR_INVALID", `Invalid ar header trailer at offset ${offset}`);
    }

    const rawName = header.subarray(0, 16).toString("ascii").replace(/ +$/, "");
    const name = rawName.endsWith("/") && rawName.length > 1 ? rawName.slice(0, -1) : rawName;
    if (!name || name.startsWith("/")) {
      throw new RepoValidationError("IPK_AR_INVALID", `Unsupported ar member name: ${JSON.stringify(rawName)}`);
    }

    const sizeStr = header.subarray(48, 58).toString("ascii").trim();
    if (!/^\d+$/.test(sizeStr)) {
      throw new RepoValidationError("IPK_AR_INVALID", `Invalid ar member size '${sizeStr}' for ${name}`);
    }
    const size = Number.parseInt(sizeStr, 10);
    if (!Number.isSafeInteger(size) || size < 0 || size > MAX_IPK_BYTES) {
      throw new RepoValidationError("IPK_AR_INVALID", `Out-of-range ar member size (${size}) for ${name}`);
    }

    const dataStart = offset + 60;
    const dataEnd = dataStart + size;
    if (dataEnd > buffer.length) {
      throw new RepoValidationError("IPK_AR_INVALID", `Truncated ar member payload for ${name}`);
    }

    members.push({
      name,
      size,
      data: buffer.subarray(dataStart, dataEnd),
    });

    offset = dataEnd;
    if (size % 2 === 1 && offset < buffer.length) {
      if (buffer[offset] !== 0x0a) {
        throw new RepoValidationError("IPK_AR_INVALID", `Invalid ar alignment padding byte after ${name}`);
      }
      offset += 1;
    }
  }

  return members;
}

function isZeroBlock(buf) {
  for (let i = 0; i < buf.length; i += 1) {
    if (buf[i] !== 0) {
      return false;
    }
  }
  return true;
}

function readNullTerminatedAscii(buf) {
  const nul = buf.indexOf(0);
  const slice = nul === -1 ? buf : buf.subarray(0, nul);
  return slice.toString("utf8");
}

function parseOctalField(buf, fieldName) {
  const raw = readNullTerminatedAscii(buf).trim();
  if (raw.length === 0) {
    return 0;
  }
  if (!/^[0-7]+$/.test(raw)) {
    throw new RepoValidationError("IPK_TAR_INVALID", `Invalid octal ${fieldName} field: ${JSON.stringify(raw)}`);
  }
  const value = Number.parseInt(raw, 8);
  if (!Number.isSafeInteger(value) || value < 0) {
    throw new RepoValidationError("IPK_TAR_INVALID", `Out-of-range octal ${fieldName} field`);
  }
  return value;
}

function verifyTarHeaderChecksum(block) {
  const expected = parseOctalField(block.subarray(148, 156), "checksum");
  let unsignedSum = 0;
  for (let i = 0; i < 512; i += 1) {
    unsignedSum += i >= 148 && i < 156 ? 0x20 : block[i];
  }
  if (unsignedSum !== expected) {
    throw new RepoValidationError(
      "IPK_TAR_INVALID",
      `Tar header checksum mismatch (expected ${expected}, computed ${unsignedSum})`,
    );
  }
}

function parsePaxRecords(data) {
  const records = Object.create(null);
  let bytePos = 0;
  while (bytePos < data.length) {
    const spaceIdx = data.indexOf(0x20, bytePos);
    if (spaceIdx === -1) {
      throw new RepoValidationError("IPK_TAR_INVALID", "Malformed PAX extended header record");
    }
    const lenStr = data.subarray(bytePos, spaceIdx).toString("ascii");
    if (!/^\d+$/.test(lenStr)) {
      throw new RepoValidationError("IPK_TAR_INVALID", `Invalid PAX record length: ${lenStr}`);
    }
    const byteLen = Number.parseInt(lenStr, 10);
    if (byteLen <= lenStr.length + 2 || bytePos + byteLen > data.length) {
      throw new RepoValidationError("IPK_TAR_INVALID", "Invalid or truncated PAX record length");
    }
    if (data[bytePos + byteLen - 1] !== 0x0a) {
      throw new RepoValidationError("IPK_TAR_INVALID", "PAX record missing trailing newline");
    }
    const body = data.subarray(spaceIdx + 1, bytePos + byteLen - 1).toString("utf8");
    const eqIdx = body.indexOf("=");
    if (eqIdx === -1) {
      throw new RepoValidationError("IPK_TAR_INVALID", "PAX record missing '=' delimiter");
    }
    const key = body.slice(0, eqIdx);
    const val = body.slice(eqIdx + 1);
    records[key] = val;
    bytePos += byteLen;
  }
  return records;
}

function validateAndNormalizeTarPath(rawName, isDir) {
  if (typeof rawName !== "string" || rawName.length === 0) {
    throw new RepoValidationError("IPK_UNSAFE_ENTRY", "Tar entry has empty path");
  }
  if (rawName.includes("\0") || rawName.includes("\\")) {
    throw new RepoValidationError("IPK_UNSAFE_ENTRY", `Unsafe characters in tar path: ${JSON.stringify(rawName)}`);
  }
  if (rawName.startsWith("/")) {
    throw new RepoValidationError("IPK_UNSAFE_ENTRY", `Absolute tar path rejected: ${rawName}`);
  }
  const rawSegments = rawName.split("/");
  for (const seg of rawSegments) {
    if (seg === "..") {
      throw new RepoValidationError("IPK_UNSAFE_ENTRY", `Path traversal rejected in tar entry: ${rawName}`);
    }
  }

  let normalized = rawName;
  while (normalized.startsWith("./")) {
    normalized = normalized.slice(2);
  }
  if (normalized.endsWith("/")) {
    normalized = normalized.replace(/\/+$/, "");
  }
  if (normalized === "" || normalized === ".") {
    if (isDir) {
      return ".";
    }
    throw new RepoValidationError("IPK_UNSAFE_ENTRY", `Invalid regular file tar path: ${rawName}`);
  }

  const cleanSegments = normalized.split("/");
  for (const seg of cleanSegments) {
    if (seg === "" || seg === "." || seg === "..") {
      throw new RepoValidationError("IPK_UNSAFE_ENTRY", `Malformed tar path segment in: ${rawName}`);
    }
  }
  return cleanSegments.join("/");
}

function parseTarArchive(tarBuffer, state) {
  if (tarBuffer.length === 0 || tarBuffer.length % 512 !== 0) {
    throw new RepoValidationError("IPK_TAR_INVALID", "Tar stream length must be a positive multiple of 512 bytes");
  }

  const entries = [];
  let offset = 0;
  let pendingLongName = null;
  let pendingPax = null;
  let globalPax = Object.create(null);

  while (offset < tarBuffer.length) {
    const block = tarBuffer.subarray(offset, offset + 512);
    if (isZeroBlock(block)) {
      if (!isZeroBlock(tarBuffer.subarray(offset))) {
        throw new RepoValidationError("IPK_TAR_INVALID", "Non-zero data found after tar end-of-archive marker");
      }
      break;
    }

    verifyTarHeaderChecksum(block);

    const typeByte = block[156];
    const typeflag = typeByte === 0 ? "0" : String.fromCharCode(typeByte);
    const size = parseOctalField(block.subarray(124, 136), "size");

    if (size > MAX_UNCOMPRESSED_BYTES) {
      throw new RepoValidationError("IPK_TOO_LARGE", `Tar entry size (${size} B) exceeds 128 MiB limit`);
    }

    const dataStart = offset + 512;
    const dataEnd = dataStart + size;
    const paddedSize = Math.ceil(size / 512) * 512;
    const nextOffset = dataStart + paddedSize;

    if (dataEnd > tarBuffer.length || nextOffset > tarBuffer.length) {
      throw new RepoValidationError("IPK_TAR_INVALID", "Truncated tar entry payload");
    }

    const payload = tarBuffer.subarray(dataStart, dataEnd);
    offset = nextOffset;

    if (typeflag === "L") {
      if (pendingLongName !== null) {
        throw new RepoValidationError("IPK_TAR_INVALID", "Consecutive GNU LongLink headers are not permitted");
      }
      if (size === 0 || size > MAX_LONGLINK_BYTES) {
        throw new RepoValidationError("IPK_TAR_INVALID", `Invalid GNU LongLink size (${size})`);
      }
      const rawLong = payload.toString("utf8").replace(/\0+$/, "");
      if (rawLong.includes("\0")) {
        throw new RepoValidationError("IPK_UNSAFE_ENTRY", "Embedded NUL byte in GNU LongLink path");
      }
      pendingLongName = rawLong;
      continue;
    }

    if (typeflag === "x" || typeflag === "g") {
      if (size > 65_536) {
        throw new RepoValidationError("IPK_TAR_INVALID", `PAX header too large (${size} B)`);
      }
      const recs = parsePaxRecords(payload);
      if (Object.prototype.hasOwnProperty.call(recs, "linkpath")) {
        throw new RepoValidationError("IPK_UNSAFE_ENTRY", "PAX linkpath entries are not permitted in .ipk");
      }
      if (typeflag === "x") {
        pendingPax = recs;
      } else {
        Object.assign(globalPax, recs);
      }
      continue;
    }

    if (typeflag === "1" || typeflag === "2" || typeflag === "3" || typeflag === "4" || typeflag === "6" || typeflag === "K") {
      throw new RepoValidationError(
        "IPK_UNSAFE_ENTRY",
        `Disallowed tar entry type '${typeflag}' (links and special device files are forbidden)`,
      );
    }

    if (typeflag !== "0" && typeflag !== "5") {
      throw new RepoValidationError("IPK_UNSAFE_ENTRY", `Unsupported tar entry type '${typeflag}'`);
    }

    state.entryCount += 1;
    if (state.entryCount > MAX_TAR_ENTRIES) {
      throw new RepoValidationError(
        "IPK_TOO_MANY_ENTRIES",
        `Archive exceeds maximum tar entry count (${MAX_TAR_ENTRIES})`,
      );
    }

    state.uncompressedBytes += size;
    if (state.uncompressedBytes > MAX_UNCOMPRESSED_BYTES) {
      throw new RepoValidationError(
        "IPK_TOO_LARGE",
        `Cumulative uncompressed tar payload exceeds ${MAX_UNCOMPRESSED_BYTES} bytes`,
      );
    }

    const magic = block.subarray(257, 263).toString("ascii");
    const baseName = readNullTerminatedAscii(block.subarray(0, 100));
    const prefix = magic.startsWith("ustar") ? readNullTerminatedAscii(block.subarray(345, 500)) : "";

    let rawName;
    if (pendingLongName !== null) {
      rawName = pendingLongName;
    } else if (pendingPax && typeof pendingPax.path === "string") {
      rawName = pendingPax.path;
    } else if (typeof globalPax.path === "string") {
      rawName = globalPax.path;
    } else {
      rawName = prefix ? `${prefix}/${baseName}` : baseName;
    }
    pendingLongName = null;
    pendingPax = null;

    const isDir = typeflag === "5";
    const normalizedPath = validateAndNormalizeTarPath(rawName, isDir);

    entries.push({
      path: normalizedPath,
      type: isDir ? "dir" : "file",
      size,
      data: isDir ? Buffer.alloc(0) : payload,
    });
  }

  if (pendingLongName !== null || pendingPax !== null) {
    throw new RepoValidationError("IPK_TAR_INVALID", "Dangling GNU LongLink or PAX header at end of tar archive");
  }

  return entries;
}

function gunzipBounded(gzBuffer, maxOutputLength, memberName) {
  if (maxOutputLength <= 0) {
    throw new RepoValidationError(
      "IPK_TOO_LARGE",
      `Uncompressed archive size exceeds ${MAX_UNCOMPRESSED_BYTES} bytes before ${memberName}`,
    );
  }
  try {
    return zlib.gunzipSync(gzBuffer, { maxOutputLength });
  } catch (err) {
    if (err && (err.code === "ERR_BUFFER_TOO_LARGE" || err instanceof RangeError)) {
      throw new RepoValidationError(
        "IPK_TOO_LARGE",
        `Decompressing ${memberName} exceeded ${MAX_UNCOMPRESSED_BYTES} byte limit`,
      );
    }
    throw new RepoValidationError("IPK_GZIP_INVALID", `Failed to decompress ${memberName}: ${err.message}`);
  }
}

function parseDebianControl(text) {
  const fields = Object.create(null);
  let lastKey = null;
  const lines = text.split(/\r?\n/);
  for (const line of lines) {
    if (line.trim() === "") {
      continue;
    }
    if ((line.startsWith(" ") || line.startsWith("\t")) && lastKey !== null) {
      fields[lastKey] = `${fields[lastKey]}\n${line.trim()}`;
      continue;
    }
    const colon = line.indexOf(":");
    if (colon <= 0) {
      throw new RepoValidationError("IPK_CONTROL_INVALID", `Malformed control line: ${line}`);
    }
    const key = line.slice(0, colon).trim();
    const value = line.slice(colon + 1).trim();
    if (Object.prototype.hasOwnProperty.call(fields, key)) {
      throw new RepoValidationError("IPK_CONTROL_INVALID", `Duplicate control field: ${key}`);
    }
    fields[key] = value;
    lastKey = key;
  }
  return fields;
}

/**
 * Self-contained pure-Node .ipk inspector enforcing size/entry/order/safety bounds
 * and extracting { id, version, title, type, ipkSize, sha256 }.
 */
export function inspectIpkMetadata(ipkPath) {
  if (typeof ipkPath !== "string" || ipkPath.length === 0) {
    throw new RepoValidationError("INVALID_ARGUMENT", "ipkPath must be a non-empty string");
  }
  let stat;
  try {
    stat = fs.statSync(ipkPath);
  } catch (err) {
    throw new RepoValidationError("FILE_NOT_FOUND", `Unable to stat .ipk file '${ipkPath}': ${err.message}`);
  }
  if (!stat.isFile()) {
    throw new RepoValidationError("INVALID_FILE", `.ipk path is not a regular file: ${ipkPath}`);
  }
  if (stat.size <= 0) {
    throw new RepoValidationError("IPK_AR_INVALID", `.ipk file is empty: ${ipkPath}`);
  }
  if (stat.size > MAX_IPK_BYTES) {
    throw new RepoValidationError(
      "IPK_TOO_LARGE",
      `.ipk file size (${stat.size} B) exceeds maximum (${MAX_IPK_BYTES} B)`,
    );
  }

  const rawBuf = fs.readFileSync(ipkPath);
  if (rawBuf.length <= 0 || rawBuf.length > MAX_IPK_BYTES) {
    throw new RepoValidationError(
      "IPK_TOO_LARGE",
      `.ipk file size (${rawBuf.length} B) exceeds maximum (${MAX_IPK_BYTES} B)`,
    );
  }

  const ipkSize = rawBuf.length;
  const sha256 = sha256Hex(rawBuf);

  const members = parseArArchive(rawBuf);
  const expectedOrder = ["debian-binary", "control.tar.gz", "data.tar.gz"];
  if (
    members.length !== expectedOrder.length ||
    members.some((m, idx) => m.name !== expectedOrder[idx])
  ) {
    throw new RepoValidationError(
      "IPK_AR_INVALID",
      `Expected exact ar member order [${expectedOrder.join(", ")}], got [${members.map((m) => m.name).join(", ")}]`,
    );
  }

  const debianBinary = members[0].data.toString("utf8");
  if (debianBinary !== "2.0\n") {
    throw new RepoValidationError(
      "IPK_AR_INVALID",
      `debian-binary must equal '2.0\\n' (got ${JSON.stringify(debianBinary)})`,
    );
  }

  const controlTar = gunzipBounded(members[1].data, MAX_UNCOMPRESSED_BYTES, "control.tar.gz");
  const remainingTarBudget = MAX_UNCOMPRESSED_BYTES - controlTar.length;
  const dataTar = gunzipBounded(members[2].data, remainingTarBudget, "data.tar.gz");

  const state = { entryCount: 0, uncompressedBytes: 0 };
  const controlEntries = parseTarArchive(controlTar, state);
  const dataEntries = parseTarArchive(dataTar, state);

  const controlFiles = controlEntries.filter((e) => e.type === "file" && e.path === "control");
  if (controlFiles.length !== 1) {
    throw new RepoValidationError(
      "IPK_CONTROL_INVALID",
      `Expected exactly 1 control file in control.tar.gz (found ${controlFiles.length})`,
    );
  }
  const control = parseDebianControl(controlFiles[0].data.toString("utf8"));
  if (!control.Package || !control.Version) {
    throw new RepoValidationError(
      "IPK_CONTROL_INVALID",
      "control file must define Package and Version fields",
    );
  }

  const appInfoRegex = /^usr\/palm\/applications\/([^/]+)\/appinfo\.json$/;
  const appInfoMatches = [];
  for (const entry of dataEntries) {
    if (entry.type !== "file") {
      continue;
    }
    const match = appInfoRegex.exec(entry.path);
    if (match) {
      appInfoMatches.push({ dirAppId: match[1], entry });
    }
  }
  if (appInfoMatches.length !== 1) {
    throw new RepoValidationError(
      "IPK_APPINFO_INVALID",
      `Expected exactly 1 usr/palm/applications/<id>/appinfo.json entry (found ${appInfoMatches.length})`,
    );
  }

  const { dirAppId, entry: appInfoEntry } = appInfoMatches[0];
  let appinfo;
  try {
    appinfo = JSON.parse(appInfoEntry.data.toString("utf8"));
  } catch (err) {
    throw new RepoValidationError("IPK_APPINFO_INVALID", `Malformed appinfo.json: ${err.message}`);
  }
  if (!isPlainObject(appinfo)) {
    throw new RepoValidationError("IPK_APPINFO_INVALID", "appinfo.json must be a JSON object");
  }

  if (typeof appinfo.id !== "string" || !PACKAGE_ID_REGEX.test(appinfo.id)) {
    throw new RepoValidationError(
      "INVALID_PACKAGE_ID",
      `appinfo.json id '${String(appinfo.id)}' does not match ${PACKAGE_ID_REGEX}`,
    );
  }
  if (dirAppId !== appinfo.id) {
    throw new RepoValidationError(
      "IPK_APPINFO_INVALID",
      `appinfo.json directory '${dirAppId}' does not match appinfo.id '${appinfo.id}'`,
    );
  }
  if (control.Package !== appinfo.id) {
    throw new RepoValidationError(
      "IPK_APPINFO_INVALID",
      `control Package '${control.Package}' does not match appinfo.id '${appinfo.id}'`,
    );
  }

  if (typeof appinfo.version !== "string" || !VERSION_REGEX.test(appinfo.version)) {
    throw new RepoValidationError(
      "IPK_APPINFO_INVALID",
      `Invalid appinfo.json version: ${JSON.stringify(appinfo.version)}`,
    );
  }
  if (control.Version !== appinfo.version) {
    throw new RepoValidationError(
      "IPK_APPINFO_INVALID",
      `control Version '${control.Version}' does not match appinfo.version '${appinfo.version}'`,
    );
  }

  const title = assertNonEmptyString(appinfo.title, "appinfo.title", { singleLine: true, maxLen: 256 });
  if (typeof appinfo.type !== "string" || !VALID_APP_TYPES.includes(appinfo.type)) {
    throw new RepoValidationError(
      "IPK_APPINFO_INVALID",
      `appinfo.type '${String(appinfo.type)}' must be one of: ${VALID_APP_TYPES.join(", ")}`,
    );
  }

  return {
    id: appinfo.id,
    version: appinfo.version,
    title,
    type: appinfo.type,
    ipkSize,
    sha256,
    vendor: typeof appinfo.vendor === "string" ? appinfo.vendor : "",
    defaultWindowType: typeof appinfo.defaultWindowType === "string" ? appinfo.defaultWindowType : "",
    entryCount: state.entryCount,
    uncompressedBytes: state.uncompressedBytes,
  };
}

// ---------------------------------------------------------------------------
// Manifest & Repo Index builders + schema validators
// ---------------------------------------------------------------------------

function validatePackageManifestObject(manifest, contextLabel = "package manifest") {
  if (!isPlainObject(manifest)) {
    throw new RepoValidationError("INVALID_SCHEMA", `${contextLabel} must be a JSON object`);
  }

  if (typeof manifest.id !== "string" || !PACKAGE_ID_REGEX.test(manifest.id)) {
    throw new RepoValidationError(
      "INVALID_PACKAGE_ID",
      `${contextLabel}.id '${String(manifest.id)}' must match ${PACKAGE_ID_REGEX}`,
    );
  }

  assertNonEmptyString(manifest.title, `${contextLabel}.title`, { singleLine: true, maxLen: 256 });

  if (typeof manifest.version !== "string" || !VERSION_REGEX.test(manifest.version)) {
    throw new RepoValidationError(
      "INVALID_SCHEMA",
      `${contextLabel}.version '${String(manifest.version)}' is invalid`,
    );
  }

  if (typeof manifest.type !== "string" || !VALID_APP_TYPES.includes(manifest.type)) {
    throw new RepoValidationError(
      "INVALID_SCHEMA",
      `${contextLabel}.type '${String(manifest.type)}' must be one of: ${VALID_APP_TYPES.join(", ")}`,
    );
  }

  validatePublicHttpsUrl(manifest.iconUri);
  validatePublicHttpsUrl(manifest.ipkUrl);
  validatePublicHttpsUrl(manifest.sourceUrl);

  if (!isPlainObject(manifest.ipkHash)) {
    throw new RepoValidationError("INVALID_SCHEMA", `${contextLabel}.ipkHash must be an object`);
  }
  const ipkHashKeys = Object.keys(manifest.ipkHash);
  if (
    ipkHashKeys.length !== 1 ||
    ipkHashKeys[0] !== "sha256" ||
    typeof manifest.ipkHash.sha256 !== "string"
  ) {
    throw new RepoValidationError(
      "INVALID_SCHEMA",
      `${contextLabel}.ipkHash must contain only the 'sha256' string property`,
    );
  }
  if (!SHA256_HEX_REGEX.test(manifest.ipkHash.sha256)) {
    throw new RepoValidationError(
      "INVALID_SCHEMA",
      `${contextLabel}.ipkHash.sha256 must be 64 lowercase hex characters`,
    );
  }

  if (
    !Number.isInteger(manifest.ipkSize) ||
    manifest.ipkSize <= 0 ||
    manifest.ipkSize > MAX_IPK_BYTES
  ) {
    throw new RepoValidationError(
      "INVALID_SCHEMA",
      `${contextLabel}.ipkSize must be a positive integer <= ${MAX_IPK_BYTES}`,
    );
  }

  if (typeof manifest.rootRequired !== "boolean") {
    throw new RepoValidationError("INVALID_SCHEMA", `${contextLabel}.rootRequired must be a boolean`);
  }

  assertNonEmptyString(manifest.appDescription, `${contextLabel}.appDescription`, { maxLen: 4096 });
  assertNonEmptyString(manifest.shortDescription, `${contextLabel}.shortDescription`, {
    singleLine: true,
    maxLen: MAX_SHORT_DESCRIPTION_LEN,
  });
  assertNonEmptyString(manifest.fullDescription, `${contextLabel}.fullDescription`, { maxLen: 16_384 });
}

/**
 * Emit a standalone Homebrew Channel package manifest (<id>.json).
 */
export function buildPackageManifest({
  id,
  title,
  version,
  type,
  iconUri,
  ipkUrl,
  sha256,
  ipkHash,
  ipkSize,
  rootRequired = false,
  sourceUrl = DEFAULT_SOURCE_URL,
  appDescription,
  shortDescription = DEFAULT_SHORT_DESCRIPTION,
  fullDescription = DEFAULT_FULL_DESCRIPTION,
} = {}) {
  const resolvedSha256 = typeof sha256 === "string" ? sha256 : ipkHash?.sha256;
  const resolvedAppDescription = appDescription !== undefined ? appDescription : shortDescription;

  const manifest = {
    id,
    title,
    version,
    type,
    iconUri,
    ipkUrl,
    ipkHash: { sha256: resolvedSha256 },
    ipkSize,
    rootRequired,
    sourceUrl,
    appDescription: resolvedAppDescription,
    shortDescription,
    fullDescription,
  };

  validatePackageManifestObject(manifest, "manifest");
  return manifest;
}

/**
 * Emit repo.json compatible with org.webosbrew.hbchannel / repo.webosbrew.org/api/apps.json.
 */
export function buildRepoIndex({
  manifest,
  manifestUrl,
  pool = DEFAULT_POOL,
  category = DEFAULT_CATEGORY,
  shortDescription,
  fullDescription,
} = {}) {
  validatePackageManifestObject(manifest, "manifest");
  validatePublicHttpsUrl(manifestUrl);

  if (typeof pool !== "string" || !VALID_POOLS.includes(pool)) {
    throw new RepoValidationError(
      "INVALID_SCHEMA",
      `Invalid pool '${String(pool)}' (must be one of: ${VALID_POOLS.join(", ")})`,
    );
  }
  if (typeof category !== "string" || !VALID_CATEGORIES.includes(category)) {
    throw new RepoValidationError(
      "INVALID_SCHEMA",
      `Invalid category '${String(category)}' (must be one of: ${VALID_CATEGORIES.join(", ")})`,
    );
  }

  const resolvedShort = shortDescription !== undefined ? shortDescription : manifest.shortDescription;
  const resolvedFull = fullDescription !== undefined ? fullDescription : manifest.fullDescription;
  assertNonEmptyString(resolvedShort, "shortDescription", {
    singleLine: true,
    maxLen: MAX_SHORT_DESCRIPTION_LEN,
  });
  assertNonEmptyString(resolvedFull, "fullDescription", { maxLen: 16_384 });

  const manifestCopy = {
    id: manifest.id,
    title: manifest.title,
    version: manifest.version,
    type: manifest.type,
    iconUri: manifest.iconUri,
    ipkUrl: manifest.ipkUrl,
    ipkHash: { sha256: manifest.ipkHash.sha256 },
    ipkSize: manifest.ipkSize,
    rootRequired: manifest.rootRequired,
    sourceUrl: manifest.sourceUrl,
    appDescription: manifest.appDescription,
    shortDescription: manifest.shortDescription,
    fullDescription: manifest.fullDescription,
  };

  return {
    paging: {
      page: 1,
      count: 1,
      maxPage: 1,
      itemsTotal: 1,
      prevUrl: null,
      nextUrl: null,
    },
    packages: [
      {
        id: manifestCopy.id,
        title: manifestCopy.title,
        iconUri: manifestCopy.iconUri,
        manifestUrl,
        manifest: manifestCopy,
        pool,
        category,
        shortDescription: resolvedShort,
        fullDescription: resolvedFull,
      },
    ],
  };
}

// ---------------------------------------------------------------------------
// Native Node.js Ed25519 keygen, signing, and verification (zero openssl CLI)
// ---------------------------------------------------------------------------

function parseEd25519PrivateKey(privateKeyInput) {
  let keyObj;
  try {
    keyObj =
      privateKeyInput instanceof crypto.KeyObject
        ? privateKeyInput
        : crypto.createPrivateKey(privateKeyInput);
  } catch (err) {
    throw new RepoValidationError("INVALID_PRIVATE_KEY", `Unable to parse Ed25519 private key: ${err.message}`);
  }
  if (keyObj.type !== "private" || keyObj.asymmetricKeyType !== "ed25519") {
    throw new RepoValidationError(
      "INVALID_PRIVATE_KEY",
      `Expected Ed25519 private key (got ${keyObj.type}/${keyObj.asymmetricKeyType || "unknown"})`,
    );
  }
  return keyObj;
}

function parseEd25519PublicKey(publicKeyInput) {
  let keyObj;
  try {
    keyObj =
      publicKeyInput instanceof crypto.KeyObject
        ? publicKeyInput
        : crypto.createPublicKey(publicKeyInput);
  } catch (err) {
    throw new RepoValidationError("INVALID_PUBLIC_KEY", `Unable to parse Ed25519 public key: ${err.message}`);
  }
  if (keyObj.type !== "public" || keyObj.asymmetricKeyType !== "ed25519") {
    throw new RepoValidationError(
      "INVALID_PUBLIC_KEY",
      `Expected Ed25519 public key (got ${keyObj.type}/${keyObj.asymmetricKeyType || "unknown"})`,
    );
  }
  return keyObj;
}

function spkiFingerprintSha256(publicKeyObj) {
  const der = publicKeyObj.export({ type: "spki", format: "der" });
  return sha256Hex(der);
}

/**
 * Generate an Ed25519 keypair via node:crypto.
 * When outKeyPath and outPubPath are supplied, writes private key (0o600) and
 * SPKI public key (0o644) atomically, refusing overwrite unless force === true.
 */
function canonicalizeTargetPath(targetPath) {
  const abs = path.resolve(targetPath);
  const tail = [];
  let cursor = abs;
  while (true) {
    try {
      const real = fs.realpathSync(cursor);
      return tail.length > 0 ? path.join(real, ...tail.reverse()) : real;
    } catch {
      const parent = path.dirname(cursor);
      if (parent === cursor) {
        return abs;
      }
      tail.push(path.basename(cursor));
      cursor = parent;
    }
  }
}

export function generateEd25519Keypair(optionsOrKeyPath, maybePubPath, maybeOpts) {
  let outKeyPath = null;
  let outPubPath = null;
  let force = false;

  if (typeof optionsOrKeyPath === "string") {
    outKeyPath = optionsOrKeyPath;
    outPubPath = maybePubPath ?? null;
    force = Boolean(maybeOpts?.force);
  } else if (isPlainObject(optionsOrKeyPath)) {
    outKeyPath = optionsOrKeyPath.outKeyPath ?? optionsOrKeyPath.outKey ?? null;
    outPubPath = optionsOrKeyPath.outPubPath ?? optionsOrKeyPath.outPub ?? null;
    force = Boolean(optionsOrKeyPath.force);
  }

  if ((outKeyPath && !outPubPath) || (!outKeyPath && outPubPath)) {
    throw new RepoValidationError(
      "INVALID_ARGUMENT",
      "Both outKeyPath and outPubPath must be provided together",
    );
  }

  if (outKeyPath && outPubPath) {
    if (
      path.resolve(outKeyPath) === path.resolve(outPubPath) ||
      canonicalizeTargetPath(outKeyPath) === canonicalizeTargetPath(outPubPath)
    ) {
      throw new RepoValidationError(
        "INVALID_ARGUMENT",
        "Private key and public key output paths must be different",
      );
    }
    for (const [label, target] of [
      ["private key", outKeyPath],
      ["public key", outPubPath],
    ]) {
      let existing = null;
      try {
        existing = fs.lstatSync(target);
      } catch (err) {
        if (!err || err.code !== "ENOENT") {
          throw new RepoValidationError("IO_ERROR", `Unable to inspect ${label} path: ${err.message}`);
        }
      }
      if (existing) {
        if (existing.isSymbolicLink()) {
          throw new RepoValidationError("UNSAFE_SYMLINK", `Refusing to write ${label} through symlink: ${target}`);
        }
        if (!existing.isFile()) {
          throw new RepoValidationError("INVALID_FILE", `Target ${label} path is not a regular file: ${target}`);
        }
        if (!force) {
          throw new RepoValidationError(
            "FILE_EXISTS",
            `Target ${label} already exists (pass --force to overwrite): ${target}`,
          );
        }
      }
    }
  }

  const { privateKey, publicKey } = crypto.generateKeyPairSync("ed25519");
  const privateKeyPem = privateKey.export({ type: "pkcs8", format: "pem" });
  const publicKeyPem = publicKey.export({ type: "spki", format: "pem" });
  const fingerprintSha256 = spkiFingerprintSha256(publicKey);

  if (outKeyPath && outPubPath) {
    let privTmp = null;
    let pubTmp = null;
    let privBackup = null;
    let preservePrivBackup = false;
    let privRenamed = false;
    try {
      // Stage both key files in their respective destination directories before touching either target.
      privTmp = writeStagedTempFile(outKeyPath, privateKeyPem, 0o600);
      pubTmp = writeStagedTempFile(outPubPath, publicKeyPem, 0o644);
      if (force) {
        let existingPriv = null;
        try {
          existingPriv = fs.lstatSync(outKeyPath);
        } catch (err) {
          if (!err || err.code !== "ENOENT") {
            throw err;
          }
        }
        if (existingPriv && existingPriv.isFile()) {
          privBackup = writeStagedTempFile(
            outKeyPath,
            fs.readFileSync(outKeyPath),
            (existingPriv.mode & 0o777) || 0o600,
          );
        }
      }
      fs.renameSync(privTmp, outKeyPath);
      privTmp = null;
      privRenamed = true;
      fs.renameSync(pubTmp, outPubPath);
      pubTmp = null;
    } catch (err) {
      if (privRenamed) {
        try {
          if (privBackup) {
            fs.renameSync(privBackup, outKeyPath);
            privBackup = null;
          } else {
            fs.rmSync(outKeyPath, { force: true });
          }
        } catch (rbErr) {
          if (privBackup) {
            preservePrivBackup = true;
            const combined = new RepoValidationError(
              "KEYGEN_ROLLBACK_FAILED",
              `Keypair rotation failed (${err.message}) AND private key rollback failed (${rbErr.message}); original private key backup preserved at '${privBackup}' — restore it manually to '${outKeyPath}'`,
            );
            combined.cause = err;
            throw combined;
          }
          const combined = new RepoValidationError(
            "KEYGEN_ROLLBACK_FAILED",
            `Keypair creation failed (${err.message}) AND cleanup of '${outKeyPath}' failed (${rbErr.message})`,
          );
          combined.cause = err;
          throw combined;
        }
      }
      throw err;
    } finally {
      const toClean = preservePrivBackup ? [privTmp, pubTmp] : [privTmp, pubTmp, privBackup];
      for (const tempFile of toClean) {
        if (tempFile) {
          try {
            fs.rmSync(tempFile, { force: true });
          } catch {
            // ignore temp cleanup failure
          }
        }
      }
    }
  }

  return {
    privateKeyPem,
    publicKeyPem,
    fingerprintSha256,
    ...(outKeyPath ? { outKeyPath, outPubPath } : {}),
  };
}

/**
 * Sign UTF-8 string or Buffer payload with an Ed25519 private key.
 * Returns canonical base64 encoding of the 64-byte raw Ed25519 signature.
 */
export function signPayloadEd25519(payload, privateKeyInput) {
  const payloadBuf = Buffer.isBuffer(payload)
    ? payload
    : payload instanceof Uint8Array
      ? Buffer.from(payload)
      : Buffer.from(String(payload), "utf8");
  const keyObj = parseEd25519PrivateKey(privateKeyInput);
  const sig = crypto.sign(null, payloadBuf, keyObj);
  if (sig.length !== 64) {
    throw new RepoValidationError("SIGNATURE_ERROR", `Unexpected Ed25519 signature length: ${sig.length}`);
  }
  return sig.toString("base64");
}

/**
 * Verify a canonical base64 Ed25519 detached signature against raw payload bytes.
 * Returns true ONLY for a strictly canonical 64-byte base64 signature valid under publicKeyInput.
 */
export function verifyPayloadEd25519(payload, signatureBase64, publicKeyInput) {
  const payloadBuf = Buffer.isBuffer(payload)
    ? payload
    : payload instanceof Uint8Array
      ? Buffer.from(payload)
      : Buffer.from(String(payload), "utf8");
  const pubKeyObj = parseEd25519PublicKey(publicKeyInput);

  const rawSigStr = Buffer.isBuffer(signatureBase64)
    ? signatureBase64.toString("utf8")
    : typeof signatureBase64 === "string"
      ? signatureBase64
      : null;
  if (rawSigStr === null) {
    return false;
  }
  const trimmed = rawSigStr.trim();
  // Canonical base64 for 64 bytes is always 88 chars ending in "=="
  if (!/^[A-Za-z0-9+/]{86}==$/.test(trimmed)) {
    return false;
  }
  const sigBuf = Buffer.from(trimmed, "base64");
  if (sigBuf.length !== 64 || sigBuf.toString("base64") !== trimmed) {
    return false;
  }
  return crypto.verify(null, payloadBuf, pubKeyObj, sigBuf);
}

// ---------------------------------------------------------------------------
// Atomic multi-file staging & rollback publisher
// ---------------------------------------------------------------------------

function normalizeFileEntries(fileEntries) {
  const normalized = [];
  const seen = new Set();

  const pushEntry = (name, content, mode = 0o644) => {
    if (typeof name !== "string" || !SAFE_BASENAME_REGEX.test(name) || name === "." || name === "..") {
      throw new RepoValidationError("INVALID_FILENAME", `Unsafe repository output filename: ${JSON.stringify(name)}`);
    }
    if (seen.has(name)) {
      throw new RepoValidationError("INVALID_FILENAME", `Duplicate repository output filename: ${name}`);
    }
    seen.add(name);
    const buf = Buffer.isBuffer(content)
      ? content
      : content instanceof Uint8Array
        ? Buffer.from(content)
        : Buffer.from(String(content), "utf8");
    normalized.push({ name, content: buf, mode });
  };

  if (Array.isArray(fileEntries)) {
    for (const item of fileEntries) {
      if (!isPlainObject(item)) {
        throw new RepoValidationError("INVALID_ARGUMENT", "Each file entry must be an object { name, content }");
      }
      pushEntry(item.name, item.content, item.mode ?? 0o644);
    }
  } else if (fileEntries instanceof Map) {
    for (const [name, content] of fileEntries.entries()) {
      pushEntry(name, content, 0o644);
    }
  } else if (isPlainObject(fileEntries)) {
    for (const [name, content] of Object.entries(fileEntries)) {
      pushEntry(name, content, 0o644);
    }
  } else {
    throw new RepoValidationError("INVALID_ARGUMENT", "fileEntries must be an array, Map, or object");
  }

  if (normalized.length === 0) {
    throw new RepoValidationError("INVALID_ARGUMENT", "fileEntries must contain at least one file");
  }
  return normalized;
}

/**
 * Publish a generation of repository files atomically into outDir:
 * 1. Stage sibling temp files inside an isolated temp dir on the same filesystem.
 * 2. Run optional options.beforePublish(stageDir) pre-publish self-check.
 * 3. Back up any existing target files before touching any target.
 * 4. Rename staged files into place; if ANY rename fails, roll back all
 *    previously renamed targets from backups (and remove newly created files).
 */
export function publishRepoFilesAtomically(outDir, fileEntries, options = {}) {
  if (typeof outDir !== "string" || outDir.length === 0) {
    throw new RepoValidationError("INVALID_ARGUMENT", "outDir must be a non-empty directory path");
  }
  const entries = normalizeFileEntries(fileEntries);
  const renameFn = typeof options.renameFn === "function" ? options.renameFn : fs.renameSync;
  const rollbackRenameFn =
    typeof options.rollbackRenameFn === "function" ? options.rollbackRenameFn : fs.renameSync;
  const beforePublish = typeof options.beforePublish === "function" ? options.beforePublish : null;
  const afterPublish = typeof options.afterPublish === "function" ? options.afterPublish : null;

  fs.mkdirSync(outDir, { recursive: true });
  const dirStat = fs.statSync(outDir);
  if (!dirStat.isDirectory()) {
    throw new RepoValidationError("INVALID_FILE", `outDir is not a directory: ${outDir}`);
  }

  // Validate existing target files are never symlinks or directories
  for (const entry of entries) {
    const destPath = path.join(outDir, entry.name);
    let existing = null;
    try {
      existing = fs.lstatSync(destPath);
    } catch (err) {
      if (!err || err.code !== "ENOENT") {
        throw new RepoValidationError("IO_ERROR", `Unable to inspect destination ${destPath}: ${err.message}`);
      }
    }
    if (existing) {
      if (existing.isSymbolicLink()) {
        throw new RepoValidationError("UNSAFE_SYMLINK", `Destination file is a symbolic link: ${destPath}`);
      }
      if (!existing.isFile()) {
        throw new RepoValidationError("INVALID_FILE", `Destination path is not a regular file: ${destPath}`);
      }
    }
  }

  const stageDir = fs.mkdtempSync(path.join(outDir, ".herald-repo-stage-"));
  const backupDir = path.join(stageDir, ".backups");
  fs.mkdirSync(backupDir, { mode: 0o700 });

  try {
    const stagedPlan = [];
    for (const entry of entries) {
      const stagedPath = path.join(stageDir, entry.name);
      const destPath = path.join(outDir, entry.name);
      writeAtomicFile(stagedPath, entry.content, entry.mode);
      stagedPlan.push({ name: entry.name, stagedPath, destPath, mode: entry.mode });
    }

    if (beforePublish) {
      beforePublish(stageDir);
    }

    // Snapshot every existing target file into backupDir before renaming anything
    const backups = new Map();
    for (let i = 0; i < stagedPlan.length; i += 1) {
      const { name, destPath } = stagedPlan[i];
      let existing = null;
      try {
        existing = fs.lstatSync(destPath);
      } catch (err) {
        if (!err || err.code !== "ENOENT") {
          throw err;
        }
      }
      if (existing && existing.isFile()) {
        const backupPath = path.join(backupDir, `${i}-${name}`);
        const prevMode = existing.mode & 0o777;
        writeAtomicFile(backupPath, fs.readFileSync(destPath), prevMode || 0o644);
        backups.set(destPath, { existed: true, backupPath, name });
      } else {
        backups.set(destPath, { existed: false, backupPath: null, name });
      }
    }

    const replaced = [];
    let afterResult;
    try {
      for (const item of stagedPlan) {
        renameFn(item.stagedPath, item.destPath);
        replaced.push(item.destPath);
      }
      if (afterPublish) {
        afterResult = afterPublish(outDir);
      }
    } catch (publishErr) {
      const rollbackErrors = [];
      const unrestored = [];

      for (let i = replaced.length - 1; i >= 0; i -= 1) {
        const destPath = replaced[i];
        const backup = backups.get(destPath);
        try {
          if (backup && backup.existed && backup.backupPath && fs.existsSync(backup.backupPath)) {
            rollbackRenameFn(backup.backupPath, destPath);
          } else {
            fs.rmSync(destPath, { force: true });
          }
        } catch (rbErr) {
          rollbackErrors.push(`${path.basename(destPath)}: ${rbErr.message}`);
          if (backup && backup.existed && backup.backupPath && fs.existsSync(backup.backupPath)) {
            unrestored.push({ name: backup.name, backupPath: backup.backupPath });
          }
        }
      }

      if (rollbackErrors.length > 0) {
        let recoveryNote = "";
        if (unrestored.length > 0) {
          const recoveryDir = path.join(
            outDir,
            `.herald-repo-recovery-${crypto.randomBytes(6).toString("hex")}`,
          );
          try {
            fs.mkdirSync(recoveryDir, { mode: 0o700, recursive: true });
            for (const item of unrestored) {
              fs.copyFileSync(item.backupPath, path.join(recoveryDir, item.name));
            }
            recoveryNote = ` Preserved prior backups in '${recoveryDir}'.`;
          } catch (recErr) {
            rollbackErrors.push(`recovery backup failed: ${recErr.message}`);
          }
        }
        const combined = new RepoValidationError(
          "PUBLISH_ROLLBACK_FAILED",
          `Repository publish failed (${publishErr.message}) AND rollback was incomplete (${rollbackErrors.join("; ")}).${recoveryNote}`,
        );
        combined.cause = publishErr;
        throw combined;
      }

      throw publishErr;
    }

    return afterResult !== undefined ? afterResult : stagedPlan.map((item) => item.destPath);
  } finally {
    try {
      fs.rmSync(stageDir, { recursive: true, force: true });
    } catch {
      // ignore stage cleanup error
    }
  }
}

// ---------------------------------------------------------------------------
// Independent repository verifier
// ---------------------------------------------------------------------------

function parseSha256Sums(content) {
  const lines = content.split(/\r?\n/);
  const entries = new Map();
  let sawAny = false;

  for (let i = 0; i < lines.length; i += 1) {
    const line = lines[i];
    if (line === "") {
      // Allow a single trailing empty line after final newline
      if (i === lines.length - 1) {
        continue;
      }
      throw new RepoValidationError("SHA256SUMS_INVALID", `Unexpected blank line in SHA256SUMS at line ${i + 1}`);
    }
    sawAny = true;
    const match = /^([0-9a-f]{64})  ([^\s/\\]+)$/.exec(line);
    if (!match) {
      throw new RepoValidationError("SHA256SUMS_INVALID", `Malformed SHA256SUMS line ${i + 1}: ${line}`);
    }
    const [, digest, filename] = match;
    if (!SAFE_BASENAME_REGEX.test(filename)) {
      throw new RepoValidationError("SHA256SUMS_INVALID", `Unsafe filename in SHA256SUMS: ${filename}`);
    }
    if (entries.has(filename)) {
      throw new RepoValidationError("SHA256SUMS_INVALID", `Duplicate filename in SHA256SUMS: ${filename}`);
    }
    entries.set(filename, digest);
  }

  if (!sawAny) {
    throw new RepoValidationError("SHA256SUMS_INVALID", "SHA256SUMS is empty");
  }
  return entries;
}

function isDeepJsonEqual(a, b) {
  if (a === b) {
    return true;
  }
  if (a === null || b === null || typeof a !== "object" || typeof b !== "object") {
    return false;
  }
  if (Array.isArray(a) !== Array.isArray(b)) {
    return false;
  }
  if (Array.isArray(a)) {
    if (a.length !== b.length) {
      return false;
    }
    for (let i = 0; i < a.length; i += 1) {
      if (!isDeepJsonEqual(a[i], b[i])) {
        return false;
      }
    }
    return true;
  }
  const keysA = Object.keys(a).sort();
  const keysB = Object.keys(b).sort();
  if (keysA.length !== keysB.length) {
    return false;
  }
  for (let i = 0; i < keysA.length; i += 1) {
    if (keysA[i] !== keysB[i] || !isDeepJsonEqual(a[keysA[i]], b[keysB[i]])) {
      return false;
    }
  }
  return true;
}

function assertExactManifestMatch(a, b) {
  const keysA = Object.keys(a).sort();
  const keysB = Object.keys(b).sort();
  if (keysA.length !== keysB.length || keysA.some((k, idx) => k !== keysB[idx])) {
    throw new RepoValidationError(
      "MANIFEST_MISMATCH",
      "repo.json packages[0].manifest keys do not match standalone <id>.json keys",
    );
  }
  for (const key of keysA) {
    if (!isDeepJsonEqual(a[key], b[key])) {
      throw new RepoValidationError(
        "MANIFEST_MISMATCH",
        `repo.json packages[0].manifest.${key} does not match standalone <id>.json`,
      );
    }
  }
}

/**
 * Verify a published Homebrew Channel repository directory:
 * - Strict JSON schema & types on repo.json and <id>.json
 * - Exact field equality between repo.json packages[0].manifest and <id>.json
 * - Public HTTPS FQDN validation on all URLs
 * - SHA256SUMS integrity across repo.json, <id>.json, and <ipkBasename>
 * - Optional --ipk raw SHA-256, byte size, and archive metadata verification
 * - Cryptographic Ed25519 verification of repo.json.sig and <id>.json.sig when
 *   --pub or repo.pub.pem (or any .sig file) is present
 */
export function verifyRepoDirectory(dirOrOpts, maybeOpts = {}) {
  const dir = typeof dirOrOpts === "string" ? dirOrOpts : dirOrOpts?.dir;
  const opts = typeof dirOrOpts === "string" ? maybeOpts : dirOrOpts || {};
  const ipkPath = opts.ipkPath ?? opts.ipk ?? null;
  const pubPath = opts.pubPath ?? opts.pub ?? null;

  if (typeof dir !== "string" || dir.length === 0) {
    throw new RepoValidationError("INVALID_ARGUMENT", "dir must be a non-empty directory path");
  }
  let dirStat;
  try {
    dirStat = fs.statSync(dir);
  } catch (err) {
    throw new RepoValidationError("FILE_NOT_FOUND", `Repository directory not found '${dir}': ${err.message}`);
  }
  if (!dirStat.isDirectory()) {
    throw new RepoValidationError("INVALID_FILE", `Repository path is not a directory: ${dir}`);
  }

  const repoJsonPath = path.join(dir, "repo.json");
  const repoJsonBuf = readRegularFileBounded(repoJsonPath, MAX_MANIFEST_BYTES, "repo.json");
  let repo;
  try {
    repo = JSON.parse(repoJsonBuf.toString("utf8"));
  } catch (err) {
    throw new RepoValidationError("INVALID_JSON", `Malformed repo.json: ${err.message}`);
  }

  if (!isPlainObject(repo)) {
    throw new RepoValidationError("INVALID_SCHEMA", "repo.json root must be a JSON object");
  }
  const extraRootKeys = Object.keys(repo).filter((k) => k !== "paging" && k !== "packages");
  if (extraRootKeys.length > 0) {
    throw new RepoValidationError(
      "INVALID_SCHEMA",
      `repo.json contains unexpected root property: ${extraRootKeys.join(", ")}`,
    );
  }
  if (!isPlainObject(repo.paging)) {
    throw new RepoValidationError("INVALID_SCHEMA", "repo.json.paging must be an object");
  }
  if (!Array.isArray(repo.packages) || repo.packages.length !== 1) {
    throw new RepoValidationError("INVALID_SCHEMA", "repo.json.packages must contain exactly one package entry");
  }

  const { page, count, maxPage, itemsTotal, prevUrl, nextUrl } = repo.paging;
  if (
    !Number.isInteger(page) ||
    page < 1 ||
    !Number.isInteger(count) ||
    count !== repo.packages.length ||
    !Number.isInteger(maxPage) ||
    maxPage < page ||
    !Number.isInteger(itemsTotal) ||
    itemsTotal < count ||
    !Object.prototype.hasOwnProperty.call(repo.paging, "prevUrl") ||
    (prevUrl !== null && typeof prevUrl !== "string") ||
    !Object.prototype.hasOwnProperty.call(repo.paging, "nextUrl") ||
    (nextUrl !== null && typeof nextUrl !== "string")
  ) {
    throw new RepoValidationError("INVALID_SCHEMA", "repo.json.paging fields are invalid");
  }
  if (prevUrl !== null) {
    validatePublicHttpsUrl(prevUrl);
  }
  if (nextUrl !== null) {
    validatePublicHttpsUrl(nextUrl);
  }

  const pkg = repo.packages[0];
  if (!isPlainObject(pkg)) {
    throw new RepoValidationError("INVALID_SCHEMA", "repo.json.packages[0] must be an object");
  }
  if (typeof pkg.id !== "string" || !PACKAGE_ID_REGEX.test(pkg.id)) {
    throw new RepoValidationError(
      "INVALID_PACKAGE_ID",
      `repo.json packages[0].id '${String(pkg.id)}' must match ${PACKAGE_ID_REGEX}`,
    );
  }
  assertNonEmptyString(pkg.title, "repo.json packages[0].title", { singleLine: true, maxLen: 256 });
  validatePublicHttpsUrl(pkg.iconUri);
  validatePublicHttpsUrl(pkg.manifestUrl);
  if (typeof pkg.pool !== "string" || !VALID_POOLS.includes(pkg.pool)) {
    throw new RepoValidationError("INVALID_SCHEMA", `Invalid repo.json packages[0].pool: ${String(pkg.pool)}`);
  }
  if (typeof pkg.category !== "string" || !VALID_CATEGORIES.includes(pkg.category)) {
    throw new RepoValidationError(
      "INVALID_SCHEMA",
      `Invalid repo.json packages[0].category: ${String(pkg.category)}`,
    );
  }
  assertNonEmptyString(pkg.shortDescription, "repo.json packages[0].shortDescription", {
    singleLine: true,
    maxLen: MAX_SHORT_DESCRIPTION_LEN,
  });
  assertNonEmptyString(pkg.fullDescription, "repo.json packages[0].fullDescription", { maxLen: 16_384 });

  validatePackageManifestObject(pkg.manifest, "repo.json packages[0].manifest");

  if (pkg.id !== pkg.manifest.id) {
    throw new RepoValidationError("MANIFEST_MISMATCH", "packages[0].id does not match packages[0].manifest.id");
  }
  if (pkg.title !== pkg.manifest.title) {
    throw new RepoValidationError("MANIFEST_MISMATCH", "packages[0].title does not match packages[0].manifest.title");
  }
  if (pkg.iconUri !== pkg.manifest.iconUri) {
    throw new RepoValidationError(
      "MANIFEST_MISMATCH",
      "packages[0].iconUri does not match packages[0].manifest.iconUri",
    );
  }

  const manifestFileName = `${pkg.id}.json`;
  const manifestJsonPath = path.join(dir, manifestFileName);
  const manifestJsonBuf = readRegularFileBounded(manifestJsonPath, MAX_MANIFEST_BYTES, manifestFileName);
  let standaloneManifest;
  try {
    standaloneManifest = JSON.parse(manifestJsonBuf.toString("utf8"));
  } catch (err) {
    throw new RepoValidationError("INVALID_JSON", `Malformed ${manifestFileName}: ${err.message}`);
  }
  validatePackageManifestObject(standaloneManifest, manifestFileName);
  assertExactManifestMatch(pkg.manifest, standaloneManifest);

  // Verify SHA256SUMS
  const sha256SumsPath = path.join(dir, "SHA256SUMS");
  const sha256SumsBuf = readRegularFileBounded(sha256SumsPath, MAX_SHA256SUMS_BYTES, "SHA256SUMS");
  const sums = parseSha256Sums(sha256SumsBuf.toString("utf8"));

  const actualRepoSha = sha256Hex(repoJsonBuf);
  const actualManifestSha = sha256Hex(manifestJsonBuf);

  if (!sums.has("repo.json")) {
    throw new RepoValidationError("SHA256SUMS_MISMATCH", "SHA256SUMS is missing entry for repo.json");
  }
  if (!timingSafeHexEqual(sums.get("repo.json"), actualRepoSha)) {
    throw new RepoValidationError("SHA256SUMS_MISMATCH", "SHA256SUMS digest mismatch for repo.json");
  }

  if (!sums.has(manifestFileName)) {
    throw new RepoValidationError("SHA256SUMS_MISMATCH", `SHA256SUMS is missing entry for ${manifestFileName}`);
  }
  if (!timingSafeHexEqual(sums.get(manifestFileName), actualManifestSha)) {
    throw new RepoValidationError("SHA256SUMS_MISMATCH", `SHA256SUMS digest mismatch for ${manifestFileName}`);
  }

  const ipkSumEntries = [...sums.entries()].filter(
    ([name]) => name !== "repo.json" && name !== manifestFileName,
  );
  if (ipkSumEntries.length !== 1 || !ipkSumEntries[0][0].endsWith(".ipk")) {
    throw new RepoValidationError(
      "SHA256SUMS_INVALID",
      `SHA256SUMS must cover repo.json, ${manifestFileName}, and exactly one .ipk file`,
    );
  }
  const [ipkSumFilename, ipkSumDigest] = ipkSumEntries[0];
  if (!timingSafeHexEqual(ipkSumDigest, standaloneManifest.ipkHash.sha256)) {
    throw new RepoValidationError(
      "SHA256SUMS_MISMATCH",
      `SHA256SUMS digest for ${ipkSumFilename} does not match manifest ipkHash.sha256`,
    );
  }

  // If the referenced .ipk file also sits inside dir, verify its bytes too
  const localIpkInDir = path.join(dir, ipkSumFilename);
  if (pathExistsLstat(localIpkInDir)) {
    const localIpkBuf = readRegularFileBounded(localIpkInDir, MAX_IPK_BYTES, ipkSumFilename);
    if (localIpkBuf.length !== standaloneManifest.ipkSize) {
      throw new RepoValidationError(
        "IPK_SIZE_MISMATCH",
        `${ipkSumFilename} size (${localIpkBuf.length} B) does not match manifest ipkSize (${standaloneManifest.ipkSize} B)`,
      );
    }
    if (!timingSafeHexEqual(sha256Hex(localIpkBuf), standaloneManifest.ipkHash.sha256)) {
      throw new RepoValidationError("IPK_SHA256_MISMATCH", `${ipkSumFilename} SHA-256 mismatch`);
    }
  }

  // Optional explicit --ipk verification
  if (ipkPath !== null) {
    let ipkStat;
    try {
      ipkStat = fs.statSync(ipkPath);
    } catch (err) {
      throw new RepoValidationError("FILE_NOT_FOUND", `Unable to stat --ipk '${ipkPath}': ${err.message}`);
    }
    if (!ipkStat.isFile()) {
      throw new RepoValidationError("INVALID_FILE", `--ipk is not a regular file: ${ipkPath}`);
    }
    if (ipkStat.size !== standaloneManifest.ipkSize) {
      throw new RepoValidationError(
        "IPK_SIZE_MISMATCH",
        `--ipk size (${ipkStat.size} B) does not match manifest ipkSize (${standaloneManifest.ipkSize} B)`,
      );
    }
    const ipkBuf = fs.readFileSync(ipkPath);
    if (ipkBuf.length !== standaloneManifest.ipkSize) {
      throw new RepoValidationError(
        "IPK_SIZE_MISMATCH",
        `--ipk size (${ipkBuf.length} B) does not match manifest ipkSize (${standaloneManifest.ipkSize} B)`,
      );
    }
    const actualIpkSha = sha256Hex(ipkBuf);
    if (!timingSafeHexEqual(actualIpkSha, standaloneManifest.ipkHash.sha256)) {
      throw new RepoValidationError(
        "IPK_SHA256_MISMATCH",
        `--ipk SHA-256 (${actualIpkSha}) does not match manifest ipkHash.sha256 (${standaloneManifest.ipkHash.sha256})`,
      );
    }
    const providedIpkBasename = path.basename(ipkPath);
    if (providedIpkBasename !== ipkSumFilename) {
      throw new RepoValidationError(
        "SHA256SUMS_MISMATCH",
        `SHA256SUMS entry '${ipkSumFilename}' does not match --ipk filename '${providedIpkBasename}'`,
      );
    }
    const meta = inspectIpkMetadata(ipkPath);
    if (
      meta.id !== standaloneManifest.id ||
      meta.version !== standaloneManifest.version ||
      meta.title !== standaloneManifest.title ||
      meta.type !== standaloneManifest.type
    ) {
      throw new RepoValidationError(
        "MANIFEST_MISMATCH",
        "--ipk internal appinfo.json metadata does not match manifest",
      );
    }
  }

  // Ed25519 signature verification (mandatory when --pub, repo.pub.pem, or any .sig exists)
  const dirPubPath = path.join(dir, "repo.pub.pem");
  const repoSigPath = path.join(dir, "repo.json.sig");
  const manifestSigPath = path.join(dir, `${manifestFileName}.sig`);
  const hasDirPub = pathExistsLstat(dirPubPath);
  const hasAnySig = pathExistsLstat(repoSigPath) || pathExistsLstat(manifestSigPath);

  let signed = false;
  let fingerprintSha256 = null;

  if (pubPath !== null || hasDirPub || hasAnySig) {
    const resolvedPubPath = pubPath !== null ? pubPath : dirPubPath;
    if (!pathExistsLstat(resolvedPubPath)) {
      throw new RepoValidationError(
        "MISSING_PUBLIC_KEY",
        `Signature verification required, but public key is missing: ${resolvedPubPath}`,
      );
    }
    const pubPem = readRegularFileBounded(resolvedPubPath, MAX_PEM_BYTES, "Ed25519 public key");
    const pubKeyObj = parseEd25519PublicKey(pubPem);
    fingerprintSha256 = spkiFingerprintSha256(pubKeyObj);

    if (pubPath !== null && hasDirPub && path.resolve(pubPath) !== path.resolve(dirPubPath)) {
      const dirPubPem = readRegularFileBounded(dirPubPath, MAX_PEM_BYTES, "repo.pub.pem");
      const dirPubKeyObj = parseEd25519PublicKey(dirPubPem);
      const dirFp = spkiFingerprintSha256(dirPubKeyObj);
      if (!timingSafeHexEqual(fingerprintSha256, dirFp)) {
        throw new RepoValidationError(
          "PUBLIC_KEY_MISMATCH",
          `repo.pub.pem fingerprint (${dirFp}) does not match --pub fingerprint (${fingerprintSha256})`,
        );
      }
    }

    for (const [label, sigPath, payloadBuf] of [
      ["repo.json.sig", repoSigPath, repoJsonBuf],
      [`${manifestFileName}.sig`, manifestSigPath, manifestJsonBuf],
    ]) {
      if (!pathExistsLstat(sigPath)) {
        throw new RepoValidationError("MISSING_SIGNATURE", `Missing required detached signature: ${label}`);
      }
      const sigBuf = readRegularFileBounded(sigPath, MAX_SIG_BYTES, label);
      const valid = verifyPayloadEd25519(payloadBuf, sigBuf, pubKeyObj);
      if (!valid) {
        throw new RepoValidationError("INVALID_SIGNATURE", `Ed25519 signature verification failed for ${label}`);
      }
    }

    signed = true;
  }

  return {
    ok: true,
    dir,
    id: standaloneManifest.id,
    version: standaloneManifest.version,
    ipkSha256: standaloneManifest.ipkHash.sha256,
    ipkSize: standaloneManifest.ipkSize,
    signed,
    fingerprintSha256,
  };
}

// ---------------------------------------------------------------------------
// CLI argument parser & subcommands
// ---------------------------------------------------------------------------

function parseBooleanFlag(value, flagName) {
  if (value === "true") {
    return true;
  }
  if (value === "false") {
    return false;
  }
  throw new RepoValidationError(
    "INVALID_ARGUMENT",
    `${flagName} must be 'true' or 'false' (got ${JSON.stringify(value)})`,
  );
}

function parseFlagArgs(argv, spec) {
  const values = Object.create(null);
  const seen = new Set();

  for (let i = 0; i < argv.length; i += 1) {
    const token = argv[i];
    if (token === "--help" || token === "-h") {
      return { help: true, values };
    }
    if (!token.startsWith("--")) {
      throw new RepoValidationError("INVALID_ARGUMENT", `Unexpected positional argument: ${token}`);
    }

    let flagName;
    let inlineValue = null;
    const eqIdx = token.indexOf("=");
    if (eqIdx !== -1) {
      flagName = token.slice(0, eqIdx);
      inlineValue = token.slice(eqIdx + 1);
    } else {
      flagName = token;
    }

    const def = spec[flagName];
    if (!def) {
      throw new RepoValidationError("INVALID_ARGUMENT", `Unknown option: ${flagName}`);
    }
    if (seen.has(flagName)) {
      throw new RepoValidationError("INVALID_ARGUMENT", `Duplicate option: ${flagName}`);
    }
    seen.add(flagName);

    if (def.type === "flag") {
      if (inlineValue !== null) {
        throw new RepoValidationError("INVALID_ARGUMENT", `Flag ${flagName} does not take a value`);
      }
      values[def.key] = true;
      continue;
    }

    let rawVal;
    if (inlineValue !== null) {
      rawVal = inlineValue;
    } else {
      if (i + 1 >= argv.length) {
        throw new RepoValidationError("INVALID_ARGUMENT", `Missing value for option ${flagName}`);
      }
      rawVal = argv[i + 1];
      if (rawVal.startsWith("--")) {
        throw new RepoValidationError("INVALID_ARGUMENT", `Missing value for option ${flagName}`);
      }
      i += 1;
    }

    if (rawVal.length === 0) {
      throw new RepoValidationError("INVALID_ARGUMENT", `Option ${flagName} must not be empty`);
    }
    values[def.key] = rawVal;
  }

  for (const [flagName, def] of Object.entries(spec)) {
    if (def.required && values[def.key] === undefined) {
      throw new RepoValidationError("INVALID_ARGUMENT", `Missing required option: ${flagName}`);
    }
  }

  return { help: false, values };
}

function formatUsage() {
  return [
    "Usage:",
    "  generate_repo.mjs keygen --out-key <priv.pem> --out-pub <repo.pub.pem> [--force]",
    "  generate_repo.mjs build --ipk <path> --ipk-url <https://...> --icon-url <https://...> \\",
    "    --manifest-url <https://...> --out-dir <dir> [--root-required false|true] \\",
    "    [--source-url <https://...>] [--category utility] [--pool main] \\",
    "    [--short-description <str>] [--full-description <str>] [--app-description <str>] \\",
    "    [--sign-key <priv.pem>]",
    "  generate_repo.mjs verify --dir <out-dir> [--ipk <path>] [--pub <repo.pub.pem>]",
  ].join("\n");
}

function runKeygenCommand(argv, io) {
  const { help, values } = parseFlagArgs(argv, {
    "--out-key": { key: "outKey", required: true },
    "--out-pub": { key: "outPub", required: true },
    "--force": { key: "force", type: "flag" },
  });
  if (help) {
    io.stdout(`${formatUsage()}\n`);
    return 0;
  }
  const result = generateEd25519Keypair({
    outKeyPath: values.outKey,
    outPubPath: values.outPub,
    force: Boolean(values.force),
  });
  io.stdout(`${result.fingerprintSha256}\n`);
  return 0;
}

function runBuildCommand(argv, io) {
  const { help, values } = parseFlagArgs(argv, {
    "--ipk": { key: "ipk", required: true },
    "--ipk-url": { key: "ipkUrl", required: true },
    "--icon-url": { key: "iconUrl", required: true },
    "--manifest-url": { key: "manifestUrl", required: true },
    "--out-dir": { key: "outDir", required: true },
    "--root-required": { key: "rootRequired" },
    "--source-url": { key: "sourceUrl" },
    "--category": { key: "category" },
    "--pool": { key: "pool" },
    "--short-description": { key: "shortDescription" },
    "--full-description": { key: "fullDescription" },
    "--app-description": { key: "appDescription" },
    "--sign-key": { key: "signKey" },
  });
  if (help) {
    io.stdout(`${formatUsage()}\n`);
    return 0;
  }

  const rootRequired =
    values.rootRequired !== undefined
      ? parseBooleanFlag(values.rootRequired, "--root-required")
      : false;
  const sourceUrl = values.sourceUrl ?? DEFAULT_SOURCE_URL;
  const category = values.category ?? DEFAULT_CATEGORY;
  const pool = values.pool ?? DEFAULT_POOL;
  const shortDescription = values.shortDescription ?? DEFAULT_SHORT_DESCRIPTION;
  const fullDescription = values.fullDescription ?? DEFAULT_FULL_DESCRIPTION;
  const appDescription = values.appDescription ?? shortDescription;

  // Validate all public HTTPS URLs fail-closed before touching filesystem
  validatePublicHttpsUrl(values.ipkUrl);
  validatePublicHttpsUrl(values.iconUrl);
  validatePublicHttpsUrl(values.manifestUrl);
  validatePublicHttpsUrl(sourceUrl);

  const ipkBasename = path.basename(values.ipk);
  if (!SAFE_BASENAME_REGEX.test(ipkBasename) || !ipkBasename.endsWith(".ipk")) {
    throw new RepoValidationError(
      "INVALID_FILENAME",
      `--ipk filename must be a safe basename ending in .ipk (got ${JSON.stringify(ipkBasename)})`,
    );
  }

  const meta = inspectIpkMetadata(values.ipk);
  const manifest = buildPackageManifest({
    id: meta.id,
    title: meta.title,
    version: meta.version,
    type: meta.type,
    iconUri: values.iconUrl,
    ipkUrl: values.ipkUrl,
    sha256: meta.sha256,
    ipkSize: meta.ipkSize,
    rootRequired,
    sourceUrl,
    appDescription,
    shortDescription,
    fullDescription,
  });

  const repoIndex = buildRepoIndex({
    manifest,
    manifestUrl: values.manifestUrl,
    pool,
    category,
    shortDescription,
    fullDescription,
  });

  const manifestFileName = `${manifest.id}.json`;
  const repoJsonBytes = Buffer.from(`${JSON.stringify(repoIndex, null, 2)}\n`, "utf8");
  const manifestJsonBytes = Buffer.from(`${JSON.stringify(manifest, null, 2)}\n`, "utf8");

  const sha256SumsContent = [
    `${sha256Hex(repoJsonBytes)}  repo.json`,
    `${sha256Hex(manifestJsonBytes)}  ${manifestFileName}`,
    `${meta.sha256}  ${ipkBasename}`,
    "",
  ].join("\n");

  const fileEntries = [
    { name: "repo.json", content: repoJsonBytes, mode: 0o644 },
    { name: manifestFileName, content: manifestJsonBytes, mode: 0o644 },
    { name: "SHA256SUMS", content: Buffer.from(sha256SumsContent, "utf8"), mode: 0o644 },
  ];

  let fingerprintSha256 = null;
  if (values.signKey !== undefined) {
    const privPem = readRegularFileBounded(values.signKey, MAX_PEM_BYTES, "--sign-key");
    const privKeyObj = parseEd25519PrivateKey(privPem);
    const pubKeyObj = crypto.createPublicKey(privKeyObj);
    const pubPem = pubKeyObj.export({ type: "spki", format: "pem" });
    fingerprintSha256 = spkiFingerprintSha256(pubKeyObj);

    const repoSig = signPayloadEd25519(repoJsonBytes, privKeyObj);
    const manifestSig = signPayloadEd25519(manifestJsonBytes, privKeyObj);

    fileEntries.push(
      { name: "repo.pub.pem", content: Buffer.from(pubPem, "utf8"), mode: 0o644 },
      { name: "repo.json.sig", content: Buffer.from(`${repoSig}\n`, "utf8"), mode: 0o644 },
      { name: `${manifestFileName}.sig`, content: Buffer.from(`${manifestSig}\n`, "utf8"), mode: 0o644 },
    );
  } else {
    // Refuse unsigned overwrite into a directory containing existing signature artifacts
    const staleSigFiles = ["repo.pub.pem", "repo.json.sig", `${manifestFileName}.sig`].filter(
      (name) => pathExistsLstat(path.join(values.outDir, name)),
    );
    if (staleSigFiles.length > 0) {
      throw new RepoValidationError(
        "STALE_SIGNATURES",
        `Output directory already contains signature files (${staleSigFiles.join(", ")}); supply --sign-key or publish to a clean directory`,
      );
    }
  }

  // Stage, self-verify staged directory, publish atomically, and verify the published
  // output directory BEFORE discarding backups so any post-publish failure rolls back cleanly.
  const verified = publishRepoFilesAtomically(values.outDir, fileEntries, {
    beforePublish(stageDir) {
      verifyRepoDirectory(stageDir, {
        ipkPath: values.ipk,
        pubPath: values.signKey !== undefined ? path.join(stageDir, "repo.pub.pem") : null,
      });
    },
    afterPublish(publishedDir) {
      return verifyRepoDirectory(publishedDir, {
        ipkPath: values.ipk,
        pubPath: values.signKey !== undefined ? path.join(publishedDir, "repo.pub.pem") : null,
      });
    },
  });

  io.stdout(`Built Homebrew repository in ${values.outDir}\n`);
  io.stdout(`id: ${verified.id}\n`);
  io.stdout(`version: ${verified.version}\n`);
  io.stdout(`ipkSize: ${verified.ipkSize}\n`);
  io.stdout(`sha256: ${verified.ipkSha256}\n`);
  if (fingerprintSha256) {
    io.stdout(`fingerprint: ${fingerprintSha256}\n`);
  }
  return 0;
}

function runVerifyCommand(argv, io) {
  const { help, values } = parseFlagArgs(argv, {
    "--dir": { key: "dir", required: true },
    "--ipk": { key: "ipk" },
    "--pub": { key: "pub" },
  });
  if (help) {
    io.stdout(`${formatUsage()}\n`);
    return 0;
  }

  const verified = verifyRepoDirectory(values.dir, {
    ipkPath: values.ipk ?? null,
    pubPath: values.pub ?? null,
  });

  if (verified.fingerprintSha256) {
    io.stdout(`VERIFIED ${verified.id} ${verified.version} sha256=${verified.ipkSha256} fingerprint=${verified.fingerprintSha256}\n`);
  } else {
    io.stdout(`VERIFIED ${verified.id} ${verified.version} sha256=${verified.ipkSha256} unsigned\n`);
  }
  return 0;
}

/**
 * CLI entrypoint for keygen, build, and verify subcommands.
 * Returns numeric exit code (0 on success, 1 on failure) without calling process.exit.
 */
export function main(argv = process.argv.slice(2), io = null) {
  const streams = io ?? {
    stdout: (chunk) => process.stdout.write(chunk),
    stderr: (chunk) => process.stderr.write(chunk),
  };

  if (!Array.isArray(argv) || argv.length === 0 || argv[0] === "--help" || argv[0] === "-h") {
    streams.stdout(`${formatUsage()}\n`);
    return argv && argv.length > 0 ? 0 : 1;
  }

  const [subcommand, ...rest] = argv;
  try {
    switch (subcommand) {
      case "keygen":
        return runKeygenCommand(rest, streams);
      case "build":
        return runBuildCommand(rest, streams);
      case "verify":
        return runVerifyCommand(rest, streams);
      default:
        throw new RepoValidationError(
          "UNKNOWN_COMMAND",
          `Unknown subcommand '${subcommand}'. Expected keygen, build, or verify.`,
        );
    }
  } catch (err) {
    const message = err instanceof Error ? err.message : String(err);
    streams.stderr(`ERROR: ${message}\n`);
    return 1;
  }
}

function isExecutedDirectly() {
  if (!process.argv[1]) {
    return false;
  }
  try {
    const resolvedEntry = fs.realpathSync(process.argv[1]);
    return import.meta.url === pathToFileURL(resolvedEntry).href;
  } catch {
    return import.meta.url === pathToFileURL(path.resolve(process.argv[1])).href;
  }
}

if (isExecutedDirectly()) {
  process.exitCode = main(process.argv.slice(2));
}
