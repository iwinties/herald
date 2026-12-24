// Apache-2.0 clean-room LG webOS Developer Mode key retrieval, decryption, and 0600 profile storage.
// Pure Node.js (>= 20) ESM using only built-in modules; zero third-party dependencies.

import crypto from "node:crypto";
import fs from "node:fs";
import http from "node:http";
import net from "node:net";
import path from "node:path";

export const TV_ID_REGEX = /^[a-z0-9][a-z0-9_-]{0,47}$/;

const PASSPHRASE_REGEX = /^[\x21-\x7E]{4,64}$/;
const HOSTNAME_REGEX = /^[A-Za-z0-9.-]{1,253}$/;
const SHA256_HEX_REGEX = /^[0-9a-f]{64}$/i;

const MAX_HEADER_BYTES = 16_384;
const DEFAULT_FETCH_TIMEOUT_MS = 5000;
const DEFAULT_MAX_KEY_BYTES = 32_768;

const LOCK_STALE_MS = 30_000;
const LOCK_WAIT_TIMEOUT_MS = 5000;
const LOCK_RETRY_DELAY_MS = 25;

const PROFILE_FILE = "profile.json";
const KEY_FILE = "webos_rsa.key";
const UPDATES_FILE = "auto_updates.json";
const KNOWN_HOSTS_FILE = "known_hosts";
const DEVMODE_SESSION_FILE = "devmode_session.json";
const LOCK_FILE = ".lock";
const LOCK_REAP_FILE = ".lock.reap";

const VALID_DEVMODE_STATUSES = new Set(["ok", "expired", "error"]);
const VALID_REMAIN_TIME_REGEX = /^(?:GNL|\d{1,5}:[0-5]\d:[0-5]\d)$/;
const ISO_UTC_REGEX = /^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(?:\.\d{1,3})?Z$/;

const PROFILE_ALLOWED_KEYS = Object.freeze([
  "id",
  "name",
  "host",
  "mode",
  "sshPort",
  "heraldPort",
  "sshUser",
  "authMode",
  "modelName",
  "keyFingerprintSha256",
  "createdUtc",
  "updatedUtc",
  "lastProbeUtc",
]);

// Process-wide in-memory mutex keyed by canonical TV directory path.
const IN_PROCESS_MUTEXES = new Map();

function createCodedError(code, message) {
  const err = new Error(message);
  err.code = code;
  return err;
}

function sleep(ms) {
  return new Promise((resolve) => setTimeout(resolve, ms));
}

function validateHost(host) {
  if (typeof host !== "string" || host.length === 0) {
    throw createCodedError("INVALID_HOST", "TV host must be a non-empty IP address or hostname");
  }
  if (host.startsWith("-") || host.includes("..")) {
    throw createCodedError("INVALID_HOST", "TV host contains disallowed syntax");
  }
  if (net.isIP(host) !== 0) {
    return host;
  }
  if (!HOSTNAME_REGEX.test(host) || host.startsWith(".")) {
    throw createCodedError("INVALID_HOST", "TV host must be a valid IPv4, IPv6, or hostname");
  }
  return host;
}

function validatePort(port) {
  if (!Number.isInteger(port) || port < 1 || port > 65535) {
    throw createCodedError("INVALID_PORT", "Port must be an integer between 1 and 65535");
  }
  return port;
}

function formatHostHeader(host, port) {
  const formattedHost = net.isIPv6(host) ? `[${host}]` : host;
  return `${formattedHost}:${port}`;
}

export function validateTvId(tvId) {
  if (typeof tvId !== "string" || !TV_ID_REGEX.test(tvId)) {
    throw createCodedError(
      "INVALID_TV_ID",
      "Invalid TV identifier: expected 1-48 lowercase alphanumeric, '_' or '-' characters starting with alphanumeric",
    );
  }
  return tvId;
}

export function validatePassphrase(passphrase) {
  if (typeof passphrase !== "string" || !PASSPHRASE_REGEX.test(passphrase)) {
    throw createCodedError(
      "INVALID_PASSPHRASE_FORMAT",
      "Invalid DevMode passphrase format: expected 4-64 printable ASCII characters with no whitespace",
    );
  }
  return passphrase;
}

function hasPemBoundaries(text) {
  if (typeof text !== "string" || text.includes("\0")) {
    return false;
  }
  const beginIdx = text.indexOf("-----BEGIN ");
  if (beginIdx < 0) {
    return false;
  }
  const endIdx = text.indexOf("-----END ", beginIdx + 11);
  return endIdx > beginIdx;
}

export function fetchWebosRsaPem(
  host,
  { port = 9991, timeoutMs = DEFAULT_FETCH_TIMEOUT_MS, maxBytes = DEFAULT_MAX_KEY_BYTES } = {},
) {
  const validHost = validateHost(host);
  const validPort = validatePort(port);
  const effectiveTimeoutMs =
    typeof timeoutMs === "number" && Number.isFinite(timeoutMs) && timeoutMs > 0
      ? Math.max(50, Math.min(30_000, Math.floor(timeoutMs)))
      : DEFAULT_FETCH_TIMEOUT_MS;
  const effectiveMaxBytes =
    typeof maxBytes === "number" && Number.isFinite(maxBytes) && maxBytes > 0
      ? Math.min(DEFAULT_MAX_KEY_BYTES, Math.floor(maxBytes))
      : DEFAULT_MAX_KEY_BYTES;

  return new Promise((resolve, reject) => {
    let settled = false;
    const finishResolve = (pem) => {
      if (settled) {
        return;
      }
      settled = true;
      resolve(pem);
    };
    const finishReject = (err) => {
      if (settled) {
        return;
      }
      settled = true;
      reject(err);
    };

    const req = http.request({
      host: validHost,
      port: validPort,
      path: "/webos_rsa",
      method: "GET",
      agent: false,
      timeout: effectiveTimeoutMs,
      maxHeaderSize: MAX_HEADER_BYTES,
      headers: {
        Host: formatHostHeader(validHost, validPort),
        Connection: "close",
      },
    });

    const timer = setTimeout(() => {
      req.destroy();
      finishReject(
        createCodedError(
          "KEY_SERVER_OFF",
          "Timed out contacting LG Developer Mode Key Server on /webos_rsa",
        ),
      );
    }, effectiveTimeoutMs);

    req.on("response", (res) => {
      const statusCode = typeof res.statusCode === "number" ? res.statusCode : 0;

      if (statusCode >= 300 && statusCode < 400) {
        clearTimeout(timer);
        res.destroy();
        req.destroy();
        finishReject(
          createCodedError(
            "KEY_SERVER_REDIRECT",
            `Refusing HTTP ${statusCode} redirect from Developer Mode Key Server`,
          ),
        );
        return;
      }

      if (statusCode !== 200) {
        clearTimeout(timer);
        res.resume();
        req.destroy();
        finishReject(
          createCodedError(
            "KEY_SERVER_HTTP_ERROR",
            `Developer Mode Key Server returned HTTP ${statusCode}`,
          ),
        );
        return;
      }

      const contentLengthHeader = res.headers["content-length"];
      if (contentLengthHeader !== undefined) {
        const declared = Number.parseInt(String(contentLengthHeader), 10);
        if (Number.isFinite(declared) && declared > effectiveMaxBytes) {
          clearTimeout(timer);
          res.destroy();
          req.destroy();
          finishReject(
            createCodedError(
              "KEY_TOO_LARGE",
              `Developer Mode key payload exceeds ${effectiveMaxBytes} bytes`,
            ),
          );
          return;
        }
      }

      const chunks = [];
      let totalBytes = 0;

      res.on("data", (chunk) => {
        totalBytes += chunk.length;
        if (totalBytes > effectiveMaxBytes) {
          clearTimeout(timer);
          res.destroy();
          req.destroy();
          finishReject(
            createCodedError(
              "KEY_TOO_LARGE",
              `Developer Mode key payload exceeds ${effectiveMaxBytes} bytes`,
            ),
          );
          return;
        }
        chunks.push(chunk);
      });

      res.on("end", () => {
        clearTimeout(timer);
        const body = Buffer.concat(chunks, totalBytes).toString("utf8");
        if (!hasPemBoundaries(body)) {
          finishReject(
            createCodedError(
              "KEY_PEM_INVALID",
              "Developer Mode Key Server response does not contain valid PEM boundaries",
            ),
          );
          return;
        }
        finishResolve(body);
      });

      res.on("error", () => {
        clearTimeout(timer);
        finishReject(
          createCodedError(
            "KEY_SERVER_OFF",
            "Connection interrupted while reading from Developer Mode Key Server",
          ),
        );
      });
    });

    req.on("timeout", () => {
      clearTimeout(timer);
      req.destroy();
      finishReject(
        createCodedError(
          "KEY_SERVER_OFF",
          "Timed out contacting LG Developer Mode Key Server on /webos_rsa",
        ),
      );
    });

    req.on("error", (err) => {
      clearTimeout(timer);
      req.destroy();
      const code = err?.code || "";
      if (
        code === "ECONNREFUSED" ||
        code === "ETIMEDOUT" ||
        code === "EHOSTUNREACH" ||
        code === "ENETUNREACH" ||
        code === "ECONNRESET" ||
        code === "EPIPE" ||
        code === "ENOTFOUND"
      ) {
        finishReject(
          createCodedError(
            "KEY_SERVER_OFF",
            "LG Developer Mode Key Server is unreachable (ensure Key Server is toggled ON)",
          ),
        );
        return;
      }
      finishReject(
        createCodedError(
          "KEY_SERVER_OFF",
          "Failed to contact LG Developer Mode Key Server",
        ),
      );
    });

    req.end();
  });
}

export function decryptWebosRsaPem(encryptedPem, passphrase) {
  validatePassphrase(passphrase);

  if (!hasPemBoundaries(encryptedPem)) {
    throw createCodedError(
      "KEY_PEM_INVALID",
      "Supplied webOS key material does not contain valid PEM boundaries",
    );
  }

  let keyObj;
  try {
    keyObj = crypto.createPrivateKey({
      key: encryptedPem,
      format: "pem",
      passphrase,
    });
  } catch {
    throw createCodedError(
      "INVALID_PASSPHRASE",
      "Failed to decrypt webOS RSA private key with the supplied passphrase",
    );
  }

  if (keyObj.asymmetricKeyType !== "rsa") {
    throw createCodedError(
      "KEY_PEM_INVALID",
      "Decrypted webOS key is not an RSA private key",
    );
  }

  const pkcs8Pem = keyObj.export({ type: "pkcs8", format: "pem" });
  const spkiDer = crypto.createPublicKey(keyObj).export({ type: "spki", format: "der" });
  const keyFingerprintSha256 = crypto
    .createHash("sha256")
    .update(spkiDer)
    .digest("hex")
    .toLowerCase();

  return {
    pkcs8Pem,
    keyFingerprintSha256,
  };
}

function lstatOrNull(targetPath) {
  try {
    return fs.lstatSync(targetPath);
  } catch (err) {
    if (err && err.code === "ENOENT") {
      return null;
    }
    throw err;
  }
}

function assertNotSymlink(targetPath, label = "path") {
  const stat = lstatOrNull(targetPath);
  if (stat && stat.isSymbolicLink()) {
    throw createCodedError("SYMLINK_NOT_ALLOWED", `Refusing symbolic link at ${label}`);
  }
  return stat;
}

function assertRegularFileIfExists(targetPath, label = "file") {
  const stat = assertNotSymlink(targetPath, label);
  if (stat && !stat.isFile()) {
    throw createCodedError("INVALID_FILE_TYPE", `Expected regular file at ${label}`);
  }
  return stat;
}

function assertDirectoryIfExists(targetPath, label = "directory") {
  const stat = assertNotSymlink(targetPath, label);
  if (stat && !stat.isDirectory()) {
    throw createCodedError("INVALID_DIRECTORY", `Expected directory at ${label}`);
  }
  return stat;
}

function writeFileAtomic(targetPath, content, mode = 0o600) {
  assertRegularFileIfExists(targetPath, path.basename(targetPath));

  const dir = path.dirname(targetPath);
  const base = path.basename(targetPath);
  const tmpName = `.${base}.${process.pid}.${crypto.randomBytes(6).toString("hex")}.tmp`;
  const tmpPath = path.join(dir, tmpName);

  let fd = null;
  try {
    fd = fs.openSync(tmpPath, "wx", mode);
    fs.writeFileSync(fd, content, { encoding: "utf8" });
    try {
      fs.fsyncSync(fd);
    } catch {
      // fsync may fail on virtual filesystems; ignore best-effort sync errors.
    }
    fs.closeSync(fd);
    fd = null;
    fs.chmodSync(tmpPath, mode);
    fs.renameSync(tmpPath, targetPath);
  } catch (err) {
    if (fd !== null) {
      try {
        fs.closeSync(fd);
      } catch {
        // Ignore close error on cleanup path.
      }
    }
    try {
      fs.unlinkSync(tmpPath);
    } catch {
      // Ignore cleanup error if temp file was never created.
    }
    throw err;
  }
}

function redactSecretInText(text, secret) {
  if (text === null || text === undefined) {
    return null;
  }
  let out = String(text);
  if (typeof secret === "string" && secret.length > 0) {
    out = out.split(secret).join("[REDACTED]");
    const encoded = encodeURIComponent(secret);
    if (encoded !== secret) {
      out = out.split(encoded).join("[REDACTED]");
    }
  }
  out = out.replace(/sessionToken=[^&\s'"]+/gi, "sessionToken=[REDACTED]");
  return out;
}

// Each profile owns a single identity and a pinned host. Enforce the binding under
// the store lock, including when a legacy wizard submits root_none a second time.
function checkKeyTarget(existing, next) {
  if (!existing || (existing.mode !== "homebrew_root" && next.mode !== "homebrew_root")) return;
  if ((existing.host && normalizeHostForComparison(existing.host) !== normalizeHostForComparison(next.host)) ||
      (existing.mode && existing.mode !== next.mode) ||
      (existing.authMode === "key" && existing.sshPort && existing.sshPort !== next.sshPort)) {
    throw createCodedError("INVALID_KEY_TARGET", "This TV ID already belongs to another SSH target. Use a separate TV ID.");
  }
}

function sanitizeProfileFields(tvId, existing, patch, nowIso) {
  const base = {
    id: tvId,
    name: tvId,
    host: null,
    mode: null,
    sshPort: null,
    sshUser: null,
    authMode: null,
    modelName: null,
    keyFingerprintSha256: null,
    createdUtc: nowIso,
    updatedUtc: nowIso,
    lastProbeUtc: null,
  };

  if (existing && typeof existing === "object") {
    for (const key of PROFILE_ALLOWED_KEYS) {
      if (Object.hasOwn(existing, key) && existing[key] !== undefined) {
        base[key] = existing[key];
      }
    }
  }

  if (patch && typeof patch === "object") {
    for (const key of PROFILE_ALLOWED_KEYS) {
      if (key === "id" || key === "createdUtc") {
        continue;
      }
      if (Object.hasOwn(patch, key) && patch[key] !== undefined) {
        base[key] = patch[key];
      }
    }
  }

  base.id = tvId;
  if (!base.createdUtc) {
    base.createdUtc = nowIso;
  }
  base.updatedUtc = nowIso;

  return base;
}

function normalizeHostForComparison(host) {
  if (typeof host !== "string") {
    return "";
  }
  const trimmed = host.trim().toLowerCase();
  if (trimmed.startsWith("::ffff:")) {
    const v4 = trimmed.slice(7);
    if (net.isIPv4(v4)) {
      return v4;
    }
  }
  return trimmed;
}

function canonicalizePathForLock(targetPath) {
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

function tryBindAbstractLock(abstractAddress) {
  if (process.platform !== "linux") {
    return Promise.resolve({ ok: false, unsupported: true });
  }
  return new Promise((resolve) => {
    const server = net.createServer();
    let settled = false;
    const done = (result) => {
      if (settled) {
        return;
      }
      settled = true;
      resolve(result);
    };
    server.once("error", (err) => {
      try {
        server.close();
      } catch {
        // Ignore close error on failed bind.
      }
      if (err && err.code === "EADDRINUSE") {
        done({ ok: false, busy: true });
      } else {
        done({ ok: false, unsupported: true });
      }
    });
    server.once("listening", () => {
      done({ ok: true, server });
    });
    try {
      server.listen(abstractAddress);
    } catch (err) {
      if (err && err.code === "EADDRINUSE") {
        done({ ok: false, busy: true });
      } else {
        done({ ok: false, unsupported: true });
      }
    }
  });
}

function closeAbstractLock(server) {
  if (!server) {
    return Promise.resolve();
  }
  return new Promise((resolve) => {
    try {
      server.close(() => resolve());
    } catch {
      resolve();
    }
  });
}

function isPidAlive(pid) {
  if (!Number.isInteger(pid) || pid <= 0) {
    return null;
  }
  try {
    process.kill(pid, 0);
    return true;
  } catch (err) {
    if (err && err.code === "ESRCH") {
      return false;
    }
    return true;
  }
}

function readLockHolderPid(lockPath) {
  try {
    const raw = fs.readFileSync(lockPath, "utf8");
    const parsed = JSON.parse(raw);
    if (parsed && typeof parsed === "object" && Number.isInteger(parsed.pid) && parsed.pid > 0) {
      return parsed.pid;
    }
  } catch {
    // Non-JSON or unreadable lock payload (e.g. external marker).
  }
  return null;
}

export class TvProfileStore {
  constructor(dataDir) {
    if (typeof dataDir !== "string" || dataDir.trim().length === 0) {
      throw createCodedError("INVALID_DATA_DIR", "TvProfileStore requires a non-empty dataDir path");
    }
    this.dataDir = path.resolve(dataDir);
    this.tvsDir = path.join(this.dataDir, "tvs");
  }

  _resolveTvDir(tvId) {
    const validId = validateTvId(tvId);
    const tvDir = path.resolve(this.tvsDir, validId);
    const expectedPrefix = `${this.tvsDir}${path.sep}`;
    if (!tvDir.startsWith(expectedPrefix)) {
      throw createCodedError("INVALID_TV_ID", "TV identifier resolved outside profile store");
    }
    return tvDir;
  }

  _assertDataDirSafe() {
    assertDirectoryIfExists(this.dataDir, "dataDir");
  }

  _ensureTvsDir() {
    this._assertDataDirSafe();
    fs.mkdirSync(this.dataDir, { recursive: true, mode: 0o700 });
    assertDirectoryIfExists(this.tvsDir, "tvs");
    fs.mkdirSync(this.tvsDir, { recursive: true, mode: 0o700 });
    fs.chmodSync(this.tvsDir, 0o700);
  }

  _ensureTvDir(tvId) {
    this._ensureTvsDir();
    const tvDir = this._resolveTvDir(tvId);
    assertDirectoryIfExists(tvDir, `tvs/${tvId}`);
    fs.mkdirSync(tvDir, { recursive: true, mode: 0o700 });
    fs.chmodSync(tvDir, 0o700);
    return tvDir;
  }

  _tryCreateLockFile(lockPath, lockToken) {
    const fd = fs.openSync(lockPath, "wx", 0o600);
    let ino = null;
    try {
      fs.writeFileSync(
        fd,
        JSON.stringify({ pid: process.pid, token: lockToken, acquiredAt: Date.now() }),
        "utf8",
      );
      ino = fs.fstatSync(fd).ino;
    } finally {
      fs.closeSync(fd);
    }
    return ino;
  }

  _cleanAbandonedReapFile(tvDir) {
    const reapPath = path.join(tvDir, LOCK_REAP_FILE);
    const reapStat = lstatOrNull(reapPath);
    if (reapStat && reapStat.isFile() && Date.now() - reapStat.mtimeMs > LOCK_STALE_MS) {
      try {
        fs.unlinkSync(reapPath);
      } catch {
        // Ignore ENOENT if already removed.
      }
    }
  }

  async _withTvLock(tvId, fn, { createDir = true } = {}) {
    const validId = validateTvId(tvId);
    const tvDir = this._resolveTvDir(validId);

    // Preflight symlink safety before queueing so invalid roots fail immediately.
    this._assertDataDirSafe();
    assertDirectoryIfExists(this.tvsDir, "tvs");
    assertDirectoryIfExists(tvDir, `tvs/${validId}`);

    const previous = IN_PROCESS_MUTEXES.get(tvDir) ?? Promise.resolve();
    let releaseInProcess;
    const current = new Promise((resolve) => {
      releaseInProcess = resolve;
    });
    const chained = previous.then(() => current);
    IN_PROCESS_MUTEXES.set(tvDir, chained);

    await previous;

    const lockPath = path.join(tvDir, LOCK_FILE);
    const lockToken = crypto.randomBytes(12).toString("hex");
    let kernelLockServer = null;
    let acquiredLock = false;
    let lockIno = null;

    try {
      this._assertDataDirSafe();
      assertDirectoryIfExists(this.tvsDir, "tvs");
      const initialDirStat = assertDirectoryIfExists(tvDir, `tvs/${validId}`);
      if (!createDir && !initialDirStat) {
        return await fn(null);
      }

      const canonicalTvDir = canonicalizePathForLock(tvDir);
      const abstractAddr = `\0herald-tvstore-v1-${crypto
        .createHash("sha256")
        .update(canonicalTvDir)
        .digest("hex")}`;

      const deadline = Date.now() + LOCK_WAIT_TIMEOUT_MS;
      while (true) {
        // Step 1: Acquire process-lifetime kernel lock (Linux abstract Unix socket).
        // The kernel guarantees atomic exclusivity and automatic release on process exit/crash,
        // and never evicts a live suspended writer.
        let useKernelLock = false;
        const bindRes = await tryBindAbstractLock(abstractAddr);
        if (bindRes.ok) {
          kernelLockServer = bindRes.server;
          useKernelLock = true;
        } else if (bindRes.busy) {
          if (Date.now() >= deadline) {
            throw createCodedError(
              "LOCK_TIMEOUT",
              `Timed out waiting for lock on TV profile ${validId}`,
            );
          }
          await sleep(LOCK_RETRY_DELAY_MS);
          continue;
        }

        // Step 2: Inside the kernel lock (or fallback on non-Linux), ensure/verify TV dir
        // AFTER acquiring mutex & OS lock so upsertTv queued behind deleteTv recreates cleanly.
        if (createDir) {
          this._ensureTvDir(validId);
        } else {
          this._assertDataDirSafe();
          assertDirectoryIfExists(this.tvsDir, "tvs");
          const dirStat = assertDirectoryIfExists(tvDir, `tvs/${validId}`);
          if (!dirStat) {
            return await fn(null);
          }
        }

        // Step 3: Honor external .lock files and clean up abandoned crash artifacts.
        const lockStat = lstatOrNull(lockPath);
        if (lockStat) {
          if (lockStat.isSymbolicLink()) {
            throw createCodedError("SYMLINK_NOT_ALLOWED", "Refusing symbolic link at .lock");
          }
          if (!lockStat.isFile()) {
            throw createCodedError("LOCK_INVALID", "Refusing non-regular file at .lock");
          }

          const holderPid = readLockHolderPid(lockPath);
          const holderAlive = holderPid !== null ? isPidAlive(holderPid) : null;
          let canCleanAbandoned = false;

          if (holderAlive === false) {
            // Recorded PID no longer exists (crashed writer).
            canCleanAbandoned = true;
          } else if (useKernelLock) {
            // We hold the exclusive kernel abstract socket, so no live TvProfileStore writer
            // holds this lock; only evict if older than LOCK_STALE_MS (preserves fresh external locks).
            if (Date.now() - lockStat.mtimeMs > LOCK_STALE_MS) {
              canCleanAbandoned = true;
            }
          } else if (holderAlive !== true && Date.now() - lockStat.mtimeMs > LOCK_STALE_MS) {
            // Non-Linux fallback: never evict a live PID; evict stale anonymous lock only.
            canCleanAbandoned = true;
          }

          if (canCleanAbandoned) {
            try {
              fs.unlinkSync(lockPath);
            } catch (unlinkErr) {
              if (!unlinkErr || unlinkErr.code !== "ENOENT") {
                throw unlinkErr;
              }
            }
            this._cleanAbandonedReapFile(tvDir);
          } else {
            await closeAbstractLock(kernelLockServer);
            kernelLockServer = null;
            if (Date.now() >= deadline) {
              throw createCodedError(
                "LOCK_TIMEOUT",
                `Timed out waiting for lock on TV profile ${validId}`,
              );
            }
            await sleep(LOCK_RETRY_DELAY_MS);
            continue;
          }
        } else if (useKernelLock) {
          this._cleanAbandonedReapFile(tvDir);
        }

        try {
          lockIno = this._tryCreateLockFile(lockPath, lockToken);
          acquiredLock = true;
          break;
        } catch (err) {
          await closeAbstractLock(kernelLockServer);
          kernelLockServer = null;
          if (!err || err.code !== "EEXIST") {
            if (!createDir && err && err.code === "ENOENT") {
              return await fn(null);
            }
            throw err;
          }
          if (Date.now() >= deadline) {
            throw createCodedError(
              "LOCK_TIMEOUT",
              `Timed out waiting for lock on TV profile ${validId}`,
            );
          }
          await sleep(LOCK_RETRY_DELAY_MS);
        }
      }

      if (!createDir && !assertDirectoryIfExists(tvDir, `tvs/${validId}`)) {
        return await fn(null);
      }
      return await fn(tvDir);
    } finally {
      if (acquiredLock) {
        try {
          const currentStat = lstatOrNull(lockPath);
          if (currentStat && currentStat.isFile() && currentStat.ino === lockIno) {
            let owned = true;
            try {
              const content = fs.readFileSync(lockPath, "utf8");
              owned = content.includes(lockToken);
            } catch {
              owned = false;
            }
            if (owned) {
              fs.unlinkSync(lockPath);
            }
          }
        } catch {
          // Ignore ENOENT if deleteTv removed the TV directory.
        }
      }
      if (kernelLockServer) {
        await closeAbstractLock(kernelLockServer);
        kernelLockServer = null;
      }
      releaseInProcess();
      if (IN_PROCESS_MUTEXES.get(tvDir) === chained) {
        IN_PROCESS_MUTEXES.delete(tvDir);
      }
    }
  }

  _readProfileRaw(tvDir) {
    const profilePath = path.join(tvDir, PROFILE_FILE);
    const stat = assertRegularFileIfExists(profilePath, PROFILE_FILE);
    if (!stat) {
      return null;
    }
    const raw = fs.readFileSync(profilePath, "utf8");
    let parsed;
    try {
      parsed = JSON.parse(raw);
    } catch {
      throw createCodedError("CORRUPT_PROFILE", "TV profile JSON is malformed");
    }
    if (!parsed || typeof parsed !== "object" || Array.isArray(parsed)) {
      throw createCodedError("CORRUPT_PROFILE", "TV profile JSON is malformed");
    }
    return parsed;
  }

  _hasValidKeyFile(tvDir) {
    const keyPath = path.join(tvDir, KEY_FILE);
    const stat = assertRegularFileIfExists(keyPath, KEY_FILE);
    return Boolean(stat && stat.size > 0);
  }

  _formatPublicProfile(tvId, tvDir, raw) {
    const sanitized = Object.create(null);
    for (const key of PROFILE_ALLOWED_KEYS) {
      sanitized[key] = Object.hasOwn(raw, key) ? raw[key] : null;
    }
    sanitized.id = tvId;
    return {
      ...sanitized,
      hasKey: this._hasValidKeyFile(tvDir),
    };
  }

  listTvs() {
    this._assertDataDirSafe();
    const tvsStat = assertDirectoryIfExists(this.tvsDir, "tvs");
    if (!tvsStat) {
      return [];
    }

    const entries = fs.readdirSync(this.tvsDir, { withFileTypes: true });
    const profiles = [];

    for (const entry of entries) {
      if (entry.isSymbolicLink() || !entry.isDirectory()) {
        continue;
      }
      if (!TV_ID_REGEX.test(entry.name)) {
        continue;
      }
      const profile = this.getTv(entry.name);
      if (profile) {
        profiles.push(profile);
      }
    }

    profiles.sort((a, b) => a.id.localeCompare(b.id));
    return profiles;
  }

  listTvsWithErrors() {
    this._assertDataDirSafe();
    const tvsStat = assertDirectoryIfExists(this.tvsDir, "tvs");
    if (!tvsStat) {
      return { profiles: [], errors: [] };
    }

    const entries = fs.readdirSync(this.tvsDir, { withFileTypes: true });
    const profiles = [];
    const errors = [];

    for (const entry of entries) {
      if (entry.isSymbolicLink() || !entry.isDirectory()) {
        continue;
      }
      if (!TV_ID_REGEX.test(entry.name)) {
        continue;
      }
      try {
        const profile = this.getTv(entry.name);
        if (profile) {
          profiles.push(profile);
        }
      } catch (err) {
        errors.push({
          tvId: entry.name,
          code: err?.code || "CORRUPT_PROFILE",
          message: err?.code === "CORRUPT_PROFILE" ? "TV profile JSON is malformed" : (err?.message || "Failed reading TV profile"),
        });
      }
    }

    profiles.sort((a, b) => a.id.localeCompare(b.id));
    errors.sort((a, b) => a.tvId.localeCompare(b.tvId));
    return { profiles, errors };
  }

  getTv(tvId) {
    const validId = validateTvId(tvId);
    this._assertDataDirSafe();
    assertDirectoryIfExists(this.tvsDir, "tvs");
    const tvDir = this._resolveTvDir(validId);
    const dirStat = assertDirectoryIfExists(tvDir, `tvs/${validId}`);
    if (!dirStat) {
      return null;
    }
    const raw = this._readProfileRaw(tvDir);
    if (!raw) {
      return null;
    }
    return this._formatPublicProfile(validId, tvDir, raw);
  }

  findByHost(host) {
    const target = normalizeHostForComparison(host);
    if (!target) {
      return null;
    }
    const tvs = this.listTvs();
    for (const tv of tvs) {
      if (normalizeHostForComparison(tv.host) === target) {
        return tv;
      }
    }
    return null;
  }

  async upsertTv(tvId, patch = {}) {
    const validId = validateTvId(tvId);
    return this._withTvLock(validId, (tvDir) => {
      const existing = this._readProfileRaw(tvDir);
      if (patch.mode === "homebrew_root" && existing?.authMode === "key" && patch.authMode === "root_none") {
        patch = { ...patch, authMode: "key" };
      }
      const nowIso = new Date().toISOString();
      const next = sanitizeProfileFields(validId, existing, patch, nowIso);
      checkKeyTarget(existing, next);
      const profilePath = path.join(tvDir, PROFILE_FILE);
      writeFileAtomic(profilePath, `${JSON.stringify(next, null, 2)}\n`, 0o600);
      return this._formatPublicProfile(validId, tvDir, next);
    });
  }

  async saveDecryptedKey(tvId, pkcs8Pem, keyFingerprintSha256 = null, profilePatch = {}, { createOnly = false } = {}) {
    const validId = validateTvId(tvId);
    if (!hasPemBoundaries(pkcs8Pem)) {
      throw createCodedError("KEY_PEM_INVALID", "Decrypted key is not valid PEM");
    }

    let fingerprint = null;
    if (keyFingerprintSha256 !== null && keyFingerprintSha256 !== undefined) {
      if (typeof keyFingerprintSha256 !== "string" || !SHA256_HEX_REGEX.test(keyFingerprintSha256)) {
        throw createCodedError("INVALID_FINGERPRINT", "keyFingerprintSha256 must be a 64-character hex string");
      }
      fingerprint = keyFingerprintSha256.toLowerCase();
    } else {
      const keyObj = crypto.createPrivateKey({ key: pkcs8Pem, format: "pem" });
      const spkiDer = crypto.createPublicKey(keyObj).export({ type: "spki", format: "der" });
      fingerprint = crypto.createHash("sha256").update(spkiDer).digest("hex").toLowerCase();
    }

    return this._withTvLock(validId, (tvDir) => {
      const keyPath = path.join(tvDir, KEY_FILE);
      const profilePath = path.join(tvDir, PROFILE_FILE);
      // Preflight-validate both target files and parse existing profile BEFORE writing the key!
      const priorKeyStat = assertRegularFileIfExists(keyPath, KEY_FILE);
      if (createOnly && priorKeyStat) {
        throw createCodedError("INVALID_KEY_TARGET", "A key is already saved. Generation cannot replace an existing SSH key.");
      }
      const priorKeyBytes = priorKeyStat ? fs.readFileSync(keyPath) : null;
      const existing = this._readProfileRaw(tvDir);

      const nowIso = new Date().toISOString();
      const defaults = existing
        ? { keyFingerprintSha256: fingerprint }
        : {
            mode: "devmode",
            sshPort: 9922,
            sshUser: "prisoner",
            authMode: "key",
            keyFingerprintSha256: fingerprint,
          };
      const next = sanitizeProfileFields(validId, existing, { ...defaults, ...profilePatch }, nowIso);
      checkKeyTarget(existing, next);
      const normalizedPem = pkcs8Pem.endsWith("\n") ? pkcs8Pem : `${pkcs8Pem}\n`;
      const profileJson = `${JSON.stringify(next, null, 2)}\n`;

      writeFileAtomic(keyPath, normalizedPem, 0o600);
      try {
        writeFileAtomic(profilePath, profileJson, 0o600);
      } catch (err) {
        try {
          if (priorKeyBytes !== null) {
            writeFileAtomic(keyPath, priorKeyBytes, 0o600);
          } else {
            fs.rmSync(keyPath, { force: true });
          }
        } catch {
          // Best-effort rollback of key file.
        }
        throw err;
      }
      return this._formatPublicProfile(validId, tvDir, next);
    });
  }

  getKeyPath(tvId) {
    const validId = validateTvId(tvId);
    this._assertDataDirSafe();
    assertDirectoryIfExists(this.tvsDir, "tvs");
    const tvDir = this._resolveTvDir(validId);
    const dirStat = assertDirectoryIfExists(tvDir, `tvs/${validId}`);
    if (!dirStat) {
      return null;
    }

    const keyPath = path.join(tvDir, KEY_FILE);
    const stat = assertRegularFileIfExists(keyPath, KEY_FILE);
    if (!stat) {
      return null;
    }

    if ((stat.mode & 0o077) !== 0) {
      fs.chmodSync(keyPath, 0o600);
      const tightened = assertRegularFileIfExists(keyPath, KEY_FILE);
      if (!tightened || (tightened.mode & 0o077) !== 0) {
        throw createCodedError(
          "INSECURE_KEY_PERMISSIONS",
          "Private key file permissions could not be tightened to 0600",
        );
      }
    }

    return keyPath;
  }

  getKnownHostsPath(tvId) {
    const validId = validateTvId(tvId);
    const tvDir = this._ensureTvDir(validId);
    const knownHostsPath = path.join(tvDir, KNOWN_HOSTS_FILE);
    const stat = assertRegularFileIfExists(knownHostsPath, KNOWN_HOSTS_FILE);
    if (stat && (stat.mode & 0o077) !== 0) {
      fs.chmodSync(knownHostsPath, 0o600);
    }
    return knownHostsPath;
  }

  async resetKnownHosts(tvId) {
    const validId = validateTvId(tvId);
    return this._withTvLock(
      validId,
      (tvDir) => {
        if (!tvDir) {
          return { reset: false, knownHostsPath: path.join(this._resolveTvDir(validId), KNOWN_HOSTS_FILE) };
        }
        const updates = path.join(tvDir, UPDATES_FILE);
        // A reset invalidates the pin. Never auto-enroll again with a replacement key.
        if (assertRegularFileIfExists(updates, UPDATES_FILE)) writeFileAtomic(updates, '{"enabled":false}\n', 0o600);
        const knownHostsPath = path.join(tvDir, KNOWN_HOSTS_FILE);
        const stat = assertRegularFileIfExists(knownHostsPath, KNOWN_HOSTS_FILE);
        if (stat) {
          fs.unlinkSync(knownHostsPath);
          return { reset: true, knownHostsPath };
        }
        return { reset: false, knownHostsPath };
      },
      { createDir: false },
    );
  }

  // Missing means an older installation. Explicitly disabled or damaged settings
  // must never be treated as permission to apply the default again.
  hasUpdateChoice(tvId) {
    const dir = this._resolveTvDir(validateTvId(tvId));
    this._assertDataDirSafe();
    return Boolean(assertDirectoryIfExists(this.tvsDir) && assertDirectoryIfExists(dir) &&
      assertRegularFileIfExists(path.join(dir, UPDATES_FILE), UPDATES_FILE));
  }

  readUpdateSettings(tvId) {
    const dir = this._resolveTvDir(validateTvId(tvId));
    this._assertDataDirSafe();
    if (!assertDirectoryIfExists(this.tvsDir) || !assertDirectoryIfExists(dir)) return null;
    const file = path.join(dir, UPDATES_FILE);
    const stat = assertRegularFileIfExists(file, UPDATES_FILE);
    if (!stat || stat.size > 4096) return null;
    try {
      const r = JSON.parse(fs.readFileSync(file, "utf8"));
      if (r?.enabled === false) return null;
      if (/^[a-f0-9]{64}$/.test(r?.pin) && /^[a-f0-9]{32}$/.test(r.consent) &&
          typeof r.host === "string" && typeof r.version === "string" && Number.isSafeInteger(r.nextCheck) &&
          ["scheduled", "current", "updated", "boot_staged", "boot_attention", "retry", "waiting", "attention", "pending", "repair"].includes(r.status) &&
          (r.waitingSince === undefined || Number.isSafeInteger(r.waitingSince)) &&
          (r.lastCheck === null || Number.isSafeInteger(r.lastCheck))) return r;
    } catch { /* Damaged settings never authorize a background installation. */ }
    return null;
  }

  async writeUpdateSettings(tvId, value, expected = null, onlyIfMissing = false) {
    return this._withTvLock(validateTvId(tvId), dir => {
      if (!dir) return;
      const file = path.join(dir, UPDATES_FILE);
      const stat = assertRegularFileIfExists(file, UPDATES_FILE);
      if (onlyIfMissing && stat) return false;
      // A completed check must not undo a concurrent opt-out or a new enrollment.
      if (expected) {
        const current = this.readUpdateSettings(tvId);
        if (!current || current.consent !== expected.consent || current.version !== expected.version ||
            current.status !== expected.status) return false;
      }
      writeFileAtomic(file, JSON.stringify(value ?? { enabled: false }) + "\n", 0o600);
      return true;
    }, { createDir: false });
  }

  _readDevModeSessionRaw(tvDir) {
    const sessionPath = path.join(tvDir, DEVMODE_SESSION_FILE);
    const stat = assertRegularFileIfExists(sessionPath, DEVMODE_SESSION_FILE);
    if (!stat) {
      return null;
    }
    let parsed;
    try {
      parsed = JSON.parse(fs.readFileSync(sessionPath, "utf8"));
    } catch {
      // Never rethrow raw SyntaxError: V8 embeds unparsed token text in JSON syntax errors.
      throw createCodedError("CORRUPT_SESSION", "DevMode session JSON is malformed");
    }
    if (!parsed || typeof parsed !== "object" || Array.isArray(parsed)) {
      throw createCodedError("CORRUPT_SESSION", "DevMode session JSON is malformed");
    }
    return {
      sessionToken: typeof parsed.sessionToken === "string" && parsed.sessionToken.length > 0
        ? parsed.sessionToken
        : null,
      remainTimeText: typeof parsed.remainTimeText === "string" ? parsed.remainTimeText : null,
      remainSeconds:
        typeof parsed.remainSeconds === "number" && Number.isFinite(parsed.remainSeconds)
          ? parsed.remainSeconds
          : null,
      lastCheckedUtc: typeof parsed.lastCheckedUtc === "string" ? parsed.lastCheckedUtc : null,
      lastRenewedUtc: typeof parsed.lastRenewedUtc === "string" ? parsed.lastRenewedUtc : null,
      lastStatus: typeof parsed.lastStatus === "string" ? parsed.lastStatus : null,
      lastError: typeof parsed.lastError === "string" ? parsed.lastError : null,
    };
  }

  _redactDevModeSession(tvId, raw) {
    const token = raw?.sessionToken ?? null;
    const rawRemain = typeof raw?.remainTimeText === "string" ? raw.remainTimeText.trim() : null;
    const safeRemainTimeText =
      rawRemain && VALID_REMAIN_TIME_REGEX.test(rawRemain) ? rawRemain : null;
    const safeLastStatus =
      typeof raw?.lastStatus === "string" && VALID_DEVMODE_STATUSES.has(raw.lastStatus)
        ? raw.lastStatus
        : null;
    const safeLastCheckedUtc =
      typeof raw?.lastCheckedUtc === "string" && ISO_UTC_REGEX.test(raw.lastCheckedUtc)
        ? raw.lastCheckedUtc
        : null;
    const safeLastRenewedUtc =
      typeof raw?.lastRenewedUtc === "string" && ISO_UTC_REGEX.test(raw.lastRenewedUtc)
        ? raw.lastRenewedUtc
        : null;
    return {
      tvId,
      hasSessionToken: Boolean(token),
      remainTimeText: safeRemainTimeText,
      remainSeconds:
        typeof raw?.remainSeconds === "number" && Number.isFinite(raw.remainSeconds)
          ? raw.remainSeconds
          : null,
      lastCheckedUtc: safeLastCheckedUtc,
      lastRenewedUtc: safeLastRenewedUtc,
      lastStatus: safeLastStatus,
      lastError: redactSecretInText(raw?.lastError ?? null, token),
    };
  }

  async saveDevModeSession(
    tvId,
    patch = {},
    { requireExistingTv = false, expectedSessionToken = undefined } = {},
  ) {
    const validId = validateTvId(tvId);
    return this._withTvLock(
      validId,
      (tvDir) => {
        if (!tvDir) {
          return null;
        }
        const existing = this._readDevModeSessionRaw(tvDir) || {
          sessionToken: null,
          remainTimeText: null,
          remainSeconds: null,
          lastCheckedUtc: null,
          lastRenewedUtc: null,
          lastStatus: null,
          lastError: null,
        };

        if (
          expectedSessionToken !== undefined &&
          existing.sessionToken !== expectedSessionToken
        ) {
          return null;
        }

        const next = { ...existing };
        const previousToken = existing.sessionToken;
        let tokenChanged = false;

        if (Object.hasOwn(patch, "sessionToken")) {
          let nextToken;
          if (patch.sessionToken === null || patch.sessionToken === "") {
            nextToken = null;
          } else if (typeof patch.sessionToken === "string") {
            nextToken = patch.sessionToken.trim() || null;
          } else {
            throw createCodedError("INVALID_SESSION_TOKEN", "sessionToken must be a string or null");
          }
          tokenChanged = nextToken !== previousToken;
          next.sessionToken = nextToken;
          if (tokenChanged) {
            // A replaced or cleared session token must not inherit prior session status/timers.
            next.remainTimeText = null;
            next.remainSeconds = null;
            next.lastCheckedUtc = null;
            next.lastRenewedUtc = null;
            next.lastStatus = null;
            next.lastError = null;
          }
        }
        if (Object.hasOwn(patch, "remainTimeText")) {
          if (patch.remainTimeText === null || patch.remainTimeText === undefined) {
            next.remainTimeText = null;
          } else if (
            typeof patch.remainTimeText === "string" &&
            VALID_REMAIN_TIME_REGEX.test(patch.remainTimeText.trim())
          ) {
            next.remainTimeText = patch.remainTimeText.trim();
          } else {
            throw createCodedError("INVALID_REMAIN_TIME", "remainTimeText must be HH:MM:SS, GNL, or null");
          }
        }
        if (Object.hasOwn(patch, "remainSeconds")) {
          next.remainSeconds =
            typeof patch.remainSeconds === "number" && Number.isFinite(patch.remainSeconds)
              ? patch.remainSeconds
              : null;
        }
        if (Object.hasOwn(patch, "lastCheckedUtc")) {
          next.lastCheckedUtc = patch.lastCheckedUtc ?? null;
        }
        if (Object.hasOwn(patch, "lastRenewedUtc")) {
          next.lastRenewedUtc = patch.lastRenewedUtc ?? null;
        }
        if (Object.hasOwn(patch, "lastStatus")) {
          if (patch.lastStatus === null || patch.lastStatus === undefined) {
            next.lastStatus = null;
          } else if (
            typeof patch.lastStatus === "string" &&
            VALID_DEVMODE_STATUSES.has(patch.lastStatus)
          ) {
            next.lastStatus = patch.lastStatus;
          } else {
            throw createCodedError(
              "INVALID_SESSION_STATUS",
              "lastStatus must be one of ok, expired, error, or null",
            );
          }
        }
        if (Object.hasOwn(patch, "lastError")) {
          let cleaned = redactSecretInText(patch.lastError, previousToken);
          cleaned = redactSecretInText(cleaned, next.sessionToken);
          next.lastError = cleaned;
        }

        const sessionPath = path.join(tvDir, DEVMODE_SESSION_FILE);
        writeFileAtomic(sessionPath, `${JSON.stringify(next, null, 2)}\n`, 0o600);
        return this._redactDevModeSession(validId, next);
      },
      { createDir: !requireExistingTv },
    );
  }

  getDevModeSessionSecret(tvId) {
    const validId = validateTvId(tvId);
    this._assertDataDirSafe();
    assertDirectoryIfExists(this.tvsDir, "tvs");
    const tvDir = this._resolveTvDir(validId);
    const dirStat = assertDirectoryIfExists(tvDir, `tvs/${validId}`);
    if (!dirStat) {
      return null;
    }
    return this._readDevModeSessionRaw(tvDir);
  }

  getPublicDevModeStatus(tvId) {
    const validId = validateTvId(tvId);
    this._assertDataDirSafe();
    assertDirectoryIfExists(this.tvsDir, "tvs");
    const tvDir = this._resolveTvDir(validId);
    const dirStat = assertDirectoryIfExists(tvDir, `tvs/${validId}`);
    if (!dirStat) {
      return this._redactDevModeSession(validId, null);
    }
    const raw = this._readDevModeSessionRaw(tvDir);
    return this._redactDevModeSession(validId, raw);
  }

  async deleteTv(tvId) {
    const validId = validateTvId(tvId);
    return this._withTvLock(
      validId,
      (tvDir) => {
        if (!tvDir) {
          return { deleted: false, id: validId };
        }
        const knownFiles = [
          PROFILE_FILE,
          KEY_FILE,
          KNOWN_HOSTS_FILE,
          UPDATES_FILE,
          DEVMODE_SESSION_FILE,
        ];
        for (const name of knownFiles) {
          const p = path.join(tvDir, name);
          const stat = lstatOrNull(p);
          if (stat) {
            fs.unlinkSync(p);
          }
        }
        const lockPath = path.join(tvDir, LOCK_FILE);
        try {
          fs.unlinkSync(lockPath);
        } catch {
          // Ignore if already removed.
        }
        fs.rmSync(tvDir, { recursive: true, force: true });
        return { deleted: true, id: validId };
      },
      { createDir: false },
    );
  }
}
