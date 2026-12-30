/**
 * Pure Node.js Debian/opkg `.ipk` (`ar` + USTAR `tar.gz`) safety inspector
 * for Herald LG webOS packages.
 *
 * Enforces strict archive bounds, member ordering, traversal/symlink bans,
 * and `control` <-> `appinfo.json` manifest consistency before any package
 * reaches a TV.
 *
 * Zero third-party dependencies — Node.js built-ins only (`>= 20`).
 */

import crypto from "node:crypto";
import fs from "node:fs";
import path from "node:path";
import zlib from "node:zlib";

export const MAX_IPK_BYTES = 67_108_864; // 64 MiB
export const MAX_UNCOMPRESSED_BYTES = 134_217_728; // 128 MiB
export const MAX_TAR_ENTRIES = 4096;
export const PACKAGE_ID_REGEX = /^[a-z0-9][a-z0-9._-]{1,127}$/;

const AR_MAGIC = Buffer.from("!<arch>\n", "ascii");
const AR_HEADER_BYTES = 60;
const MAX_AR_MEMBERS = 1024;
const TAR_BLOCK_BYTES = 512;
const MAX_LONGLINK_BYTES = 4096;

const EXPECTED_IPK_MEMBERS = Object.freeze([
  "debian-binary",
  "control.tar.gz",
  "data.tar.gz",
]);

const APPINFO_PATH_REGEX = /^usr\/palm\/applications\/([^/]+)\/appinfo\.json$/;
const SERVICES_PATH_REGEX = /^usr\/palm\/services\/([^/]+)\/services\.json$/;

function createInspectorError(code, message) {
  const err = new Error(message);
  err.code = code;
  return err;
}

function toBuffer(input, errorCode, label) {
  if (Buffer.isBuffer(input)) {
    return input;
  }
  if (input instanceof Uint8Array) {
    return Buffer.from(input.buffer, input.byteOffset, input.byteLength);
  }
  throw createInspectorError(errorCode, `${label} must be a Buffer or Uint8Array`);
}

/**
 * Parse a POSIX/GNU `ar` archive buffer into `{ name, size, data }` members.
 *
 * @param {Buffer|Uint8Array} buffer
 * @returns {Array<{ name: string, size: number, data: Buffer }>}
 */
export function parseArArchive(buffer) {
  const buf = toBuffer(buffer, "IPK_AR_INVALID", "ar archive");
  if (buf.length < AR_MAGIC.length || !buf.subarray(0, AR_MAGIC.length).equals(AR_MAGIC)) {
    throw createInspectorError("IPK_AR_INVALID", "Invalid ar archive magic header");
  }

  const members = [];
  let offset = AR_MAGIC.length;

  while (offset < buf.length) {
    if (members.length >= MAX_AR_MEMBERS) {
      throw createInspectorError("IPK_AR_INVALID", `ar archive exceeds ${MAX_AR_MEMBERS} members`);
    }
    if (offset + AR_HEADER_BYTES > buf.length) {
      throw createInspectorError(
        "IPK_AR_INVALID",
        `Truncated ar member header at byte offset ${offset}`,
      );
    }

    // Verify printable ASCII bytes in header fields [0..57] and "`\n" trailer [58..59].
    if (buf[offset + 58] !== 0x60 || buf[offset + 59] !== 0x0a) {
      throw createInspectorError(
        "IPK_AR_INVALID",
        `Malformed ar header trailer at byte offset ${offset}`,
      );
    }
    for (let i = 0; i < 58; i += 1) {
      const b = buf[offset + i];
      if (b < 0x20 || b > 0x7e) {
        throw createInspectorError(
          "IPK_AR_INVALID",
          `Non-printable byte 0x${b.toString(16)} in ar header at offset ${offset + i}`,
        );
      }
    }

    const rawName = buf.subarray(offset, offset + 16).toString("ascii");
    let name = rawName.replace(/ +$/, "");
    if (name.endsWith("/") && name.length > 1) {
      name = name.slice(0, -1);
    }
    if (
      name.length === 0 ||
      name === "/" ||
      name === "//" ||
      name.startsWith("#1/") ||
      name.includes("/")
    ) {
      throw createInspectorError(
        "IPK_AR_INVALID",
        `Unsupported or empty ar member name "${rawName.trim()}"`,
      );
    }

    const sizeField = buf.subarray(offset + 48, offset + 58).toString("ascii").trim();
    if (!/^\d+$/.test(sizeField)) {
      throw createInspectorError(
        "IPK_AR_INVALID",
        `Invalid ar member size "${sizeField}" for "${name}"`,
      );
    }
    const size = Number.parseInt(sizeField, 10);
    if (!Number.isSafeInteger(size) || size < 0) {
      throw createInspectorError(
        "IPK_AR_INVALID",
        `Out-of-range ar member size for "${name}"`,
      );
    }

    const dataStart = offset + AR_HEADER_BYTES;
    const dataEnd = dataStart + size;
    if (dataEnd > buf.length) {
      throw createInspectorError(
        "IPK_AR_INVALID",
        `Truncated ar member payload for "${name}" (need ${size} bytes)`,
      );
    }

    const data = buf.subarray(dataStart, dataEnd);
    members.push({ name, size, data });

    offset = dataEnd;
    if (size % 2 === 1) {
      if (offset >= buf.length || buf[offset] !== 0x0a) {
        throw createInspectorError(
          "IPK_AR_INVALID",
          `Missing or invalid odd-byte alignment padding after ar member "${name}"`,
        );
      }
      offset += 1;
    }
  }

  return members;
}

function isZeroBlock(buf, offset) {
  for (let i = 0; i < TAR_BLOCK_BYTES; i += 1) {
    if (buf[offset + i] !== 0) {
      return false;
    }
  }
  return true;
}

function readTarCStringStrict(buf, offset, length, fieldLabel) {
  let nulIndex = -1;
  for (let i = 0; i < length; i += 1) {
    const b = buf[offset + i];
    if (b === 0) {
      nulIndex = i;
      break;
    }
  }
  if (nulIndex !== -1) {
    // Reject embedded non-zero bytes hidden after a NUL terminator.
    for (let i = nulIndex + 1; i < length; i += 1) {
      if (buf[offset + i] !== 0) {
        throw createInspectorError(
          "IPK_PATH_TRAVERSAL",
          `Embedded NUL byte detected in tar ${fieldLabel} field`,
        );
      }
    }
    return buf.subarray(offset, offset + nulIndex).toString("utf8");
  }
  return buf.subarray(offset, offset + length).toString("utf8");
}

function parseTarOctal(buf, offset, length, fieldLabel, { allowEmpty = false } = {}) {
  const field = buf.subarray(offset, offset + length).toString("ascii");
  const nulIdx = field.indexOf("\0");
  const raw = (nulIdx >= 0 ? field.slice(0, nulIdx) : field).trim();
  if (raw.length === 0) {
    if (allowEmpty) {
      return 0;
    }
    throw createInspectorError("IPK_TAR_INVALID", `Missing octal tar ${fieldLabel} field`);
  }
  if (!/^[0-7]+$/.test(raw)) {
    throw createInspectorError(
      "IPK_TAR_INVALID",
      `Malformed octal tar ${fieldLabel} field "${raw}"`,
    );
  }
  const value = Number.parseInt(raw, 8);
  if (!Number.isSafeInteger(value) || value < 0) {
    throw createInspectorError("IPK_TAR_INVALID", `Out-of-range tar ${fieldLabel} field`);
  }
  return value;
}

function verifyTarChecksum(buf, offset) {
  const expected = parseTarOctal(buf, offset + 148, 8, "checksum");
  let unsignedSum = 0;
  for (let i = 0; i < TAR_BLOCK_BYTES; i += 1) {
    const b = i >= 148 && i < 156 ? 0x20 : buf[offset + i];
    unsignedSum += b;
  }
  if (unsignedSum !== expected) {
    throw createInspectorError(
      "IPK_TAR_INVALID",
      `Tar header checksum mismatch at offset ${offset} (expected ${expected}, computed ${unsignedSum})`,
    );
  }
}

function validateAndNormalizeTarPath(rawPath, typeflag) {
  if (typeof rawPath !== "string" || rawPath.length === 0) {
    throw createInspectorError("IPK_TAR_INVALID", "Tar entry has empty path");
  }
  if (rawPath.includes("\0")) {
    throw createInspectorError("IPK_PATH_TRAVERSAL", "Tar entry path contains NUL byte");
  }
  if (rawPath.startsWith("/")) {
    throw createInspectorError(
      "IPK_PATH_TRAVERSAL",
      `Tar entry path must not start with "/": "${rawPath}"`,
    );
  }
  if (rawPath.includes("\\")) {
    throw createInspectorError(
      "IPK_PATH_TRAVERSAL",
      `Tar entry path must not contain backslash: "${rawPath}"`,
    );
  }
  if (rawPath.includes("..")) {
    throw createInspectorError(
      "IPK_PATH_TRAVERSAL",
      `Tar entry path contains disallowed ".." traversal sequence: "${rawPath}"`,
    );
  }
  if (/[\x00-\x1f\x7f]/.test(rawPath)) {
    throw createInspectorError(
      "IPK_PATH_TRAVERSAL",
      `Tar entry path contains control characters`,
    );
  }

  let normalized = rawPath;
  while (normalized.startsWith("./")) {
    normalized = normalized.slice(2);
  }
  if (typeflag === "5") {
    normalized = normalized.replace(/\/+$/, "");
    if (normalized === ".") {
      normalized = "";
    }
    return normalized;
  }

  if (normalized.endsWith("/")) {
    throw createInspectorError(
      "IPK_TAR_INVALID",
      `Regular file tar entry must not end with "/": "${rawPath}"`,
    );
  }
  if (normalized.length === 0 || normalized === ".") {
    throw createInspectorError(
      "IPK_TAR_INVALID",
      `Invalid regular file tar entry path: "${rawPath}"`,
    );
  }
  const segments = normalized.split("/");
  for (const seg of segments) {
    if (seg.length === 0 || seg === "." || seg === "..") {
      throw createInspectorError(
        "IPK_PATH_TRAVERSAL",
        `Unsafe tar path segment in "${rawPath}"`,
      );
    }
  }
  return normalized;
}

// The installer and catalog must agree on which path each member represents.
// Accept local paths and ordinary metadata, never link, global path or size overrides.
export function parsePaxRecords(data, typeflag) {
  if (data.length === 0 || data.length > 65_536) {
    throw createInspectorError("IPK_TAR_INVALID", "Invalid PAX header size");
  }
  const records = Object.create(null);
  let bytePos = 0;
  while (bytePos < data.length) {
    const spaceIdx = data.indexOf(0x20, bytePos);
    if (spaceIdx === -1) {
      throw createInspectorError("IPK_TAR_INVALID", "Malformed PAX extended header record");
    }
    const lenStr = data.subarray(bytePos, spaceIdx).toString("latin1");
    if (!/^\d+$/.test(lenStr)) {
      throw createInspectorError("IPK_TAR_INVALID", `Invalid PAX record length: ${lenStr}`);
    }
    const byteLen = Number.parseInt(lenStr, 10);
    if (byteLen <= lenStr.length + 2 || bytePos + byteLen > data.length) {
      throw createInspectorError("IPK_TAR_INVALID", "Invalid or truncated PAX record length");
    }
    if (data[bytePos + byteLen - 1] !== 0x0a) {
      throw createInspectorError("IPK_TAR_INVALID", "PAX record missing trailing newline");
    }
    const body = data.subarray(spaceIdx + 1, bytePos + byteLen - 1).toString("utf8");
    const eqIdx = body.indexOf("=");
    if (eqIdx === -1) {
      throw createInspectorError("IPK_TAR_INVALID", "PAX record missing '=' delimiter");
    }
    const key = body.slice(0, eqIdx);
    const val = body.slice(eqIdx + 1);
    if (Object.hasOwn(records, key) || !/^(?:path|mtime|ctime|atime|uid|gid|uname|gname)$/.test(key) ||
        (key === "path" && (typeflag !== "x" || !val || Buffer.byteLength(val) > MAX_LONGLINK_BYTES)) ||
        /[\0\r\n\ufffd]/.test(val)) {
      throw createInspectorError("IPK_UNSAFE_ENTRY", "Unsupported or ambiguous PAX record");
    }
    records[key] = val;
    bytePos += byteLen;
  }
  return records;
}

/**
 * Parse a USTAR / GNU-LongLink `tar` buffer with strict safety bounds.
 *
 * @param {Buffer|Uint8Array} buffer
 * @param {{ maxEntries?: number, maxUncompressedBytes?: number }} [options]
 * @returns {Array<{ name: string, normalizedPath: string, type: "file"|"directory", typeflag: string, mode: number, size: number, data: Buffer }>}
 */
export function parseTarArchive(buffer, options = {}) {
  const buf = toBuffer(buffer, "IPK_TAR_INVALID", "tar archive");
  const maxEntries = options.maxEntries ?? MAX_TAR_ENTRIES;
  const maxUncompressedBytes = options.maxUncompressedBytes ?? MAX_UNCOMPRESSED_BYTES;

  if (buf.length === 0 || buf.length % TAR_BLOCK_BYTES !== 0) {
    throw createInspectorError(
      "IPK_TAR_INVALID",
      `Tar archive length (${buf.length}) must be a positive multiple of ${TAR_BLOCK_BYTES}`,
    );
  }

  const entries = [];
  const seenFiles = new Set();
  let offset = 0;
  let totalPayloadBytes = 0;
  let pendingLongName = null;
  let pendingPax = null;

  while (offset < buf.length) {
    if (isZeroBlock(buf, offset)) {
      if (pendingLongName !== null || pendingPax !== null) {
        throw createInspectorError(
          "IPK_TAR_INVALID",
          "Dangling tar extended header before end of tar archive",
        );
      }
      // Verify all trailing blocks are zero-filled so no smuggled data follows EOF blocks.
      for (let tail = offset + TAR_BLOCK_BYTES; tail < buf.length; tail += TAR_BLOCK_BYTES) {
        if (!isZeroBlock(buf, tail)) {
          throw createInspectorError(
            "IPK_TAR_INVALID",
            `Unexpected non-zero tar block after EOF marker at offset ${tail}`,
          );
        }
      }
      break;
    }

    verifyTarChecksum(buf, offset);

    const typeflagByte = buf[offset + 156];
    const typeflag = typeflagByte === 0 ? "0" : String.fromCharCode(typeflagByte);
    const mode = parseTarOctal(buf, offset + 100, 8, "mode", { allowEmpty: true });
    const size = parseTarOctal(buf, offset + 124, 12, "size");

    const dataStart = offset + TAR_BLOCK_BYTES;
    const dataEnd = dataStart + size;
    const paddedSize = Math.ceil(size / TAR_BLOCK_BYTES) * TAR_BLOCK_BYTES;
    const nextOffset = dataStart + paddedSize;

    if (dataEnd > buf.length || nextOffset > buf.length) {
      throw createInspectorError(
        "IPK_TAR_INVALID",
        `Truncated tar entry payload at offset ${offset} (need ${size} bytes)`,
      );
    }

    if (typeflag === "x" || typeflag === "g") {
      if (pendingLongName !== null || pendingPax !== null) {
        throw createInspectorError("IPK_TAR_INVALID", "Conflicting tar extended headers");
      }
      const records = parsePaxRecords(buf.subarray(dataStart, dataEnd), typeflag);
      if (typeflag === "x") pendingPax = records;
      offset = nextOffset;
      continue;
    }

    if (typeflag === "L") {
      if (pendingLongName !== null || pendingPax !== null) {
        throw createInspectorError(
          "IPK_TAR_INVALID",
          "Consecutive GNU LongLink headers are not permitted",
        );
      }
      if (size === 0 || size > MAX_LONGLINK_BYTES) {
        throw createInspectorError(
          "IPK_TAR_INVALID",
          `Invalid GNU LongLink path length (${size} bytes)`,
        );
      }
      let longPath = buf.subarray(dataStart, dataEnd).toString("utf8");
      if (longPath.endsWith("\0")) {
        longPath = longPath.slice(0, -1);
      }
      pendingLongName = longPath;
      offset = nextOffset;
      continue;
    }

    if (
      typeflag === "1" ||
      typeflag === "2" ||
      typeflag === "3" ||
      typeflag === "4" ||
      typeflag === "6" ||
      typeflag === "K"
    ) {
      throw createInspectorError(
        "IPK_UNSAFE_ENTRY",
        `Disallowed tar entry typeflag "${typeflag}" (links and device nodes are forbidden)`,
      );
    }

    if (typeflag !== "0" && typeflag !== "5") {
      throw createInspectorError(
        "IPK_UNSAFE_ENTRY",
        `Unsupported tar entry typeflag "${typeflag}"`,
      );
    }

    if (entries.length >= maxEntries) {
      throw createInspectorError(
        "IPK_TOO_MANY_ENTRIES",
        `Tar archive exceeds maximum entry limit (${maxEntries})`,
      );
    }

    if (typeflag === "5" && size !== 0) {
      throw createInspectorError(
        "IPK_TAR_INVALID",
        `Tar directory entry must have size 0 (got ${size})`,
      );
    }

    let rawPath;
    if (pendingLongName !== null) {
      rawPath = pendingLongName;
      pendingLongName = null;
    } else {
      const namePart = readTarCStringStrict(buf, offset, 100, "name");
      const magic = buf.subarray(offset + 257, offset + 263).toString("latin1");
      const prefix =
        magic === "ustar\0"
          ? readTarCStringStrict(buf, offset + 345, 155, "prefix")
          : "";
      rawPath = prefix.length > 0 ? `${prefix}/${namePart}` : namePart;
    }

    if (pendingPax?.path) {
      validateAndNormalizeTarPath(rawPath, typeflag);
      rawPath = pendingPax.path;
    }
    pendingPax = null;
    const normalizedPath = validateAndNormalizeTarPath(rawPath, typeflag);

    if (typeflag === "0") {
      if (seenFiles.has(normalizedPath)) {
        throw createInspectorError(
          "IPK_DUPLICATE_ENTRY",
          `Duplicate regular file entry "${normalizedPath}" in tar archive`,
        );
      }
      seenFiles.add(normalizedPath);
    }

    totalPayloadBytes += size;
    if (totalPayloadBytes > maxUncompressedBytes) {
      throw createInspectorError(
        "IPK_TOO_LARGE",
        `Tar uncompressed payload exceeds limit (${maxUncompressedBytes} bytes)`,
      );
    }

    const data = typeflag === "0" ? buf.subarray(dataStart, dataEnd) : Buffer.alloc(0);
    entries.push({
      name: rawPath,
      normalizedPath,
      type: typeflag === "5" ? "directory" : "file",
      typeflag,
      mode,
      size,
      data,
    });

    offset = nextOffset;
  }

  if (pendingLongName !== null || pendingPax !== null) {
    throw createInspectorError(
      "IPK_TAR_INVALID",
      "Dangling tar extended header at end of tar archive",
    );
  }

  return entries;
}

function readBoundedIpkFile(resolvedPath) {
  let fd;
  try {
    fd = fs.openSync(resolvedPath, "r");
  } catch (err) {
    throw createInspectorError(
      "IPK_NOT_FOUND",
      `Unable to open .ipk file "${resolvedPath}": ${err.message}`,
    );
  }

  try {
    const stat = fs.fstatSync(fd);
    if (!stat.isFile()) {
      throw createInspectorError(
        "IPK_NOT_FOUND",
        `Path is not a regular file: "${resolvedPath}"`,
      );
    }
    if (stat.size > MAX_IPK_BYTES) {
      throw createInspectorError(
        "IPK_TOO_LARGE",
        `.ipk size (${stat.size} bytes) exceeds ${MAX_IPK_BYTES} byte cap`,
      );
    }

    const chunks = [];
    let totalRead = 0;
    const chunkBuf = Buffer.allocUnsafe(65_536);

    for (;;) {
      const remainingCap = MAX_IPK_BYTES + 1 - totalRead;
      const toRead = Math.min(chunkBuf.length, remainingCap);
      const bytesRead = fs.readSync(fd, chunkBuf, 0, toRead, null);
      if (bytesRead === 0) {
        break;
      }
      totalRead += bytesRead;
      if (totalRead > MAX_IPK_BYTES) {
        throw createInspectorError(
          "IPK_TOO_LARGE",
          `.ipk size exceeds ${MAX_IPK_BYTES} byte cap while reading`,
        );
      }
      chunks.push(Buffer.from(chunkBuf.subarray(0, bytesRead)));
    }

    return Buffer.concat(chunks, totalRead);
  } finally {
    fs.closeSync(fd);
  }
}

function gunzipBounded(gzipBuffer, maxOutputLength, memberName) {
  try {
    return zlib.gunzipSync(gzipBuffer, { maxOutputLength });
  } catch (err) {
    if (
      err?.code === "ERR_BUFFER_TOO_LARGE" ||
      /maxOutputLength|Cannot create a Buffer larger/i.test(err?.message || "")
    ) {
      throw createInspectorError(
        "IPK_TOO_LARGE",
        `${memberName} uncompressed output exceeds ${MAX_UNCOMPRESSED_BYTES} byte cap`,
      );
    }
    throw createInspectorError(
      "IPK_GZIP_INVALID",
      `Failed to decompress ${memberName}: ${err?.message || "invalid gzip stream"}`,
    );
  }
}

function parseDebianControl(text) {
  const control = Object.create(null);
  const lines = text.replace(/\r\n/g, "\n").split("\n");
  let currentKey = null;

  for (const line of lines) {
    if (line.trim().length === 0) {
      continue;
    }
    if (/^[ \t]/.test(line)) {
      if (currentKey === null) {
        throw createInspectorError("IPK_CONTROL_INVALID", "Malformed control continuation line");
      }
      control[currentKey] = `${control[currentKey]}\n${line.trim()}`;
      continue;
    }
    const colonIdx = line.indexOf(":");
    if (colonIdx <= 0) {
      throw createInspectorError("IPK_CONTROL_INVALID", `Malformed control header line: "${line}"`);
    }
    const key = line.slice(0, colonIdx).trim();
    const val = line.slice(colonIdx + 1).trim();
    if (!/^[A-Za-z0-9-]+$/.test(key)) {
      throw createInspectorError("IPK_CONTROL_INVALID", `Invalid control field name "${key}"`);
    }
    if (Object.hasOwn(control, key)) {
      throw createInspectorError("IPK_CONTROL_INVALID", `Duplicate control field "${key}"`);
    }
    control[key] = val;
    currentKey = key;
  }

  return control;
}

/**
 * Inspect and validate a Debian/opkg `.ipk` file for LG webOS.
 *
 * @param {string} filePath
 * @returns {{
 *   path: string,
 *   sizeBytes: number,
 *   sha256: string,
 *   id: string,
 *   version: string,
 *   title: string,
 *   vendor: string,
 *   type: string,
 *   defaultWindowType: string,
 *   transparent: boolean,
 *   profileKind: "overlay"|"store",
 *   serviceIds: string[],
 *   requiredPermissions: string[],
 *   requiredACG: string[],
 *   control: Record<string, string>,
 *   entryCount: number,
 *   uncompressedBytes: number
 * }}
 */
export function inspectIpkFile(filePath) {
  if (typeof filePath !== "string" || filePath.length === 0 || filePath.includes("\0")) {
    throw createInspectorError("IPK_NOT_FOUND", "filePath must be a non-empty string");
  }

  const resolvedPath = path.resolve(filePath);
  const rawBuffer = readBoundedIpkFile(resolvedPath);
  const sha256 = crypto.createHash("sha256").update(rawBuffer).digest("hex");

  const members = parseArArchive(rawBuffer);
  if (
    members.length !== EXPECTED_IPK_MEMBERS.length ||
    members[0].name !== EXPECTED_IPK_MEMBERS[0] ||
    members[1].name !== EXPECTED_IPK_MEMBERS[1] ||
    members[2].name !== EXPECTED_IPK_MEMBERS[2]
  ) {
    const actualNames = members.map((m) => m.name).join(", ");
    throw createInspectorError(
      "IPK_INVALID_STRUCTURE",
      `Expected exact ar member order [${EXPECTED_IPK_MEMBERS.join(", ")}], got [${actualNames}]`,
    );
  }

  const expectedDebianBinary = Buffer.from([0x32, 0x2e, 0x30, 0x0a]); // exact ASCII "2.0\n"
  if (!members[0].data.equals(expectedDebianBinary)) {
    throw createInspectorError(
      "IPK_INVALID_DEBIAN_BINARY",
      `Unexpected debian-binary content (expected "2.0\\n")`,
    );
  }

  const controlTarBuf = gunzipBounded(
    members[1].data,
    MAX_UNCOMPRESSED_BYTES,
    "control.tar.gz",
  );
  const remainingGunzipBudget = MAX_UNCOMPRESSED_BYTES - controlTarBuf.length;
  if (remainingGunzipBudget < TAR_BLOCK_BYTES) {
    throw createInspectorError(
      "IPK_TOO_LARGE",
      `Combined decompressed archive size exceeds ${MAX_UNCOMPRESSED_BYTES} byte cap`,
    );
  }
  const dataTarBuf = gunzipBounded(
    members[2].data,
    remainingGunzipBudget,
    "data.tar.gz",
  );

  const controlEntries = parseTarArchive(controlTarBuf, {
    maxEntries: MAX_TAR_ENTRIES,
    maxUncompressedBytes: MAX_UNCOMPRESSED_BYTES,
  });
  const controlPayloadBytes = controlEntries.reduce((acc, e) => acc + e.size, 0);

  const dataEntries = parseTarArchive(dataTarBuf, {
    maxEntries: MAX_TAR_ENTRIES - controlEntries.length,
    maxUncompressedBytes: MAX_UNCOMPRESSED_BYTES - controlPayloadBytes,
  });
  const dataPayloadBytes = dataEntries.reduce((acc, e) => acc + e.size, 0);

  const entryCount = controlEntries.length + dataEntries.length;
  const uncompressedBytes = controlPayloadBytes + dataPayloadBytes;

  const controlEntry = controlEntries.find(
    (entry) => entry.type === "file" && entry.normalizedPath === "control",
  );
  if (!controlEntry) {
    throw createInspectorError(
      "IPK_CONTROL_MISSING",
      "Missing ./control manifest inside control.tar.gz",
    );
  }

  const control = parseDebianControl(controlEntry.data.toString("utf8"));
  if (!control.Package || !PACKAGE_ID_REGEX.test(control.Package)) {
    throw createInspectorError(
      "IPK_CONTROL_INVALID",
      `Invalid or missing Package field in ./control: "${control.Package || ""}"`,
    );
  }
  if (!control.Version || control.Version.length === 0) {
    throw createInspectorError(
      "IPK_CONTROL_INVALID",
      "Missing Version field in ./control",
    );
  }

  const appinfoMatches = [];
  const serviceIdSet = new Set();

  for (const entry of dataEntries) {
    if (entry.type !== "file") {
      continue;
    }

    const appMatch = APPINFO_PATH_REGEX.exec(entry.normalizedPath);
    if (appMatch) {
      appinfoMatches.push({ dirAppId: appMatch[1], entry });
      continue;
    }

    const svcMatch = SERVICES_PATH_REGEX.exec(entry.normalizedPath);
    if (svcMatch) {
      const dirServiceId = svcMatch[1];
      if (!PACKAGE_ID_REGEX.test(dirServiceId)) {
        throw createInspectorError(
          "IPK_SERVICE_INVALID",
          `Invalid bundled service ID "${dirServiceId}"`,
        );
      }
      let svcJson;
      try {
        svcJson = JSON.parse(entry.data.toString("utf8"));
      } catch (err) {
        throw createInspectorError(
          "IPK_SERVICE_INVALID",
          `Malformed services.json for "${dirServiceId}": ${err.message}`,
        );
      }
      if (!svcJson || typeof svcJson !== "object" || Array.isArray(svcJson)) {
        throw createInspectorError(
          "IPK_SERVICE_INVALID",
          `services.json for "${dirServiceId}" must be a JSON object`,
        );
      }
      if (svcJson.id !== undefined && svcJson.id !== dirServiceId) {
        throw createInspectorError(
          "IPK_MANIFEST_MISMATCH",
          `services.json id "${svcJson.id}" does not match directory "${dirServiceId}"`,
        );
      }
      serviceIdSet.add(dirServiceId);
    }
  }

  if (appinfoMatches.length === 0) {
    throw createInspectorError(
      "IPK_APPINFO_MISSING",
      "Missing ./usr/palm/applications/<appId>/appinfo.json inside data.tar.gz",
    );
  }
  if (appinfoMatches.length > 1) {
    throw createInspectorError(
      "IPK_APPINFO_MULTIPLE",
      `Expected unique appinfo.json in data.tar.gz, found ${appinfoMatches.length}`,
    );
  }

  const { dirAppId, entry: appinfoEntry } = appinfoMatches[0];
  let appinfo;
  try {
    appinfo = JSON.parse(appinfoEntry.data.toString("utf8"));
  } catch (err) {
    throw createInspectorError(
      "IPK_APPINFO_INVALID",
      `Malformed appinfo.json: ${err.message}`,
    );
  }
  if (!appinfo || typeof appinfo !== "object" || Array.isArray(appinfo)) {
    throw createInspectorError("IPK_APPINFO_INVALID", "appinfo.json must be a JSON object");
  }

  if (typeof appinfo.id !== "string" || !PACKAGE_ID_REGEX.test(appinfo.id)) {
    throw createInspectorError(
      "IPK_INVALID_APP_ID",
      `Invalid appinfo.json id "${String(appinfo.id ?? "")}"`,
    );
  }
  if (typeof appinfo.version !== "string" || appinfo.version.trim().length === 0) {
    throw createInspectorError("IPK_APPINFO_INVALID", "Missing or invalid appinfo.json version");
  }

  if (control.Package !== appinfo.id) {
    throw createInspectorError(
      "IPK_MANIFEST_MISMATCH",
      `control Package "${control.Package}" does not match appinfo.json id "${appinfo.id}"`,
    );
  }
  if (control.Version !== appinfo.version) {
    throw createInspectorError(
      "IPK_MANIFEST_MISMATCH",
      `control Version "${control.Version}" does not match appinfo.json version "${appinfo.version}"`,
    );
  }
  if (dirAppId !== appinfo.id) {
    throw createInspectorError(
      "IPK_MANIFEST_MISMATCH",
      `Application directory "${dirAppId}" does not match appinfo.json id "${appinfo.id}"`,
    );
  }

  const serviceIds = Array.from(serviceIdSet).sort();
  const defaultWindowType =
    typeof appinfo.defaultWindowType === "string" ? appinfo.defaultWindowType : "";
  const profileKind =
    defaultWindowType === "overlay" || serviceIds.length > 0 ? "overlay" : "store";

  return {
    path: resolvedPath,
    sizeBytes: rawBuffer.length,
    sha256,
    id: appinfo.id,
    version: appinfo.version,
    title: typeof appinfo.title === "string" ? appinfo.title : "",
    vendor: typeof appinfo.vendor === "string" ? appinfo.vendor : "",
    type: typeof appinfo.type === "string" ? appinfo.type : "",
    defaultWindowType,
    transparent: Boolean(appinfo.transparent),
    profileKind,
    serviceIds,
    requiredPermissions: Array.isArray(appinfo.requiredPermissions)
      ? appinfo.requiredPermissions.filter((v) => typeof v === "string")
      : [],
    requiredACG: Array.isArray(appinfo.requiredACG)
      ? appinfo.requiredACG.filter((v) => typeof v === "string")
      : [],
    control,
    entryCount,
    uncompressedBytes,
  };
}
