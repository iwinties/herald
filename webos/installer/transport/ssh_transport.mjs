/**
 * Hardened OpenSSH (`ssh` / `sftp`) argv-only transport for LG webOS
 * Developer Mode (`prisoner@<tv>:9922`) and rooted `webosbrew` Homebrew
 * Channel (`root@<tv>:22`).
 *
 * Strictly invokes `child_process.spawn` with `{ shell: false }`, enforces
 * `0600` non-symlink private keys, per-TV TOFU `known_hosts` pinning,
 * `"--"` option termination before `${user}@${host}`, strict input allowlists,
 * POSIX single-quoting of every dynamic remote argument, streaming Luna
 * `dev/install` / `dev/remove` early termination, and `finally`-guaranteed
 * remote temp cleanup.
 *
 * Zero third-party dependencies — Node.js built-ins only (`>= 20`).
 */

import { spawn } from "node:child_process";
import crypto from "node:crypto";
import fs from "node:fs";
import net from "node:net";
import os from "node:os";
import path from "node:path";

import {
  HERALD_APP_ID,
  HERALD_SERVICE_ID,
  INITD_HERALD_RECEIVER_SCRIPT,
  WEBOSBREW_ELEVATE_BIN,
  WEBOSBREW_INITD_PATH,
} from "./homebrew_scripts.mjs";
import { PACKAGE_ID_REGEX } from "./ipk_inspector.mjs";

export const SSH_ERROR_CODES = Object.freeze({
  HOST_KEY_MISMATCH: "HOST_KEY_MISMATCH",
  AUTH_FAILED: "AUTH_FAILED",
  CONNECTION_REFUSED: "CONNECTION_REFUSED",
  CONNECTION_TIMEOUT: "CONNECTION_TIMEOUT",
  LEGACY_SSH_NEGOTIATION_FAILED: "LEGACY_SSH_NEGOTIATION_FAILED",
  IPKG_INSTALL_FAILED: "IPKG_INSTALL_FAILED",
  INSUFFICIENT_STORAGE: "INSUFFICIENT_STORAGE",
  DEVMODE_PERMISSION_DENIED: "DEVMODE_PERMISSION_DENIED",
  INSTALL_FAILED: "INSTALL_FAILED",
  REMOVE_FAILED: "REMOVE_FAILED",
  LAUNCH_FAILED: "LAUNCH_FAILED",
  ROOT_REQUIRED: "ROOT_REQUIRED",
  INVALID_ARGUMENT: "INVALID_ARGUMENT",
});

const HOSTNAME_REGEX = /^[A-Za-z0-9][A-Za-z0-9.-]{0,252}$/;
const USER_REGEX = /^[a-z_][a-z0-9_-]{0,31}$/;
const REMOTE_FILENAME_REGEX = /^[A-Za-z0-9._-]{1,128}$/;
const REMOTE_DIR_REGEX = /^\/[A-Za-z0-9._/-]{0,255}$/;
const SESSION_TOKEN_REGEX = /^[A-Za-z0-9._+/=-]{8,256}$/;

const MAX_CAPTURE_BYTES = 1024 * 1024; // 1 MiB cap per stream
const TERMINATE_EOF_GRACE_MS = 250;
const SIGKILL_GRACE_MS = 2000;

// Exact hashes of the previous public manual and installer hooks, plus the
// preceding tracked-PID revisions. Never run or remove a user-edited script.
const CURRENT_HOOK = crypto.createHash("sha256").update(INITD_HERALD_RECEIVER_SCRIPT).digest("hex");
const HERALD_HOOKS = new Set([
  "5b3e238b7b8f398d533d17741381c6b6b566edc29ca8029f9491671159de746f",
  "211eb6cd1cd018dd7829b84b4259fe4603484d17ab7e21236928d9fae743a46c",
  "08f449ad3c6d0b1c84a6f64634c763689d11d45a28b3475c8113cbd80c0a4c86",
  "81d705110572f9ca1841d3a4c9e869ae42d194862d125e69cbead18977b353f5",
  "9c6f53a7eb93cc74ec93d663c79c7e84866c926500b82bc2277afbb7f89930d8",
  "a3aab4513cae34b11a9757e6f2cfb2f9ab06f5afc904ddc028e4858a7a227943", // 0.10.4 and 0.11.0
  "e8adc5e6e654849a273f641c33d864bbc794b5b650df8415425df0ac4a269b65", // pre-release 0.1.6
  CURRENT_HOOK,
]);
export function isPreviousHeraldHook(digest) {
  return digest !== CURRENT_HOOK && HERALD_HOOKS.has(digest);
}
const HOOK_CHECK = `hook=${WEBOSBREW_INITD_PATH}
hook_digest() {
  if [ -L "$hook" ]; then echo custom
  elif [ ! -e "$hook" ]; then echo absent
  elif [ -f "$hook" ]; then
    case "$(stat -c '%u:%a' "$hook")" in
      0:700|0:750|0:755) sha256sum "$hook" | awk '{ print $1 }' ;;
      *) echo custom ;;
    esac
  else echo custom
  fi
}`;
const ELEVATION_CHECK = `if [ ! -x /var/lib/webosbrew/startup.sh ]; then echo missing
elif [ -e /var/luna/preferences/webosbrew_failsafe ]; then echo failsafe
else echo ready
fi
for f in /var/luna-service2-dev/services.d/${HERALD_SERVICE_ID}.service /var/luna-service2/services.d/${HERALD_SERVICE_ID}.service; do
  if [ -f "$f" ] && grep -Eq '^Exec=/media/(developer|cryptofs)/apps/usr/palm/services/org[.]webosbrew[.]hbchannel[.]service/run-js-service ' "$f"; then echo elevated; exit 0; fi
done
echo standard`;

const LIST_APPS_URIS = Object.freeze([
  "luna://com.webos.applicationManager/dev/listApps",
  "luna://com.webos.service.applicationmanager/dev/listApps",
  "luna://com.webos.applicationManager/listLaunchPoints",
]);

function createSshError(code, message, extra = {}) {
  const err = new Error(message);
  err.code = code;
  Object.assign(err, extra);
  return err;
}

function validateHost(host) {
  if (typeof host !== "string" || host.length === 0) {
    throw createSshError(SSH_ERROR_CODES.INVALID_ARGUMENT, "host must be a non-empty string");
  }
  if (host.startsWith("-")) {
    throw createSshError(
      SSH_ERROR_CODES.INVALID_ARGUMENT,
      `host must not start with "-": "${host}"`,
    );
  }
  if (/[\0\r\n\s]/.test(host)) {
    throw createSshError(
      SSH_ERROR_CODES.INVALID_ARGUMENT,
      "host must not contain whitespace or control characters",
    );
  }
  if (net.isIP(host) !== 0) {
    return host;
  }
  if (HOSTNAME_REGEX.test(host) && !host.includes("..")) {
    return host;
  }
  throw createSshError(SSH_ERROR_CODES.INVALID_ARGUMENT, `Invalid host "${host}"`);
}

function validateUser(user) {
  if (typeof user !== "string" || !USER_REGEX.test(user)) {
    throw createSshError(SSH_ERROR_CODES.INVALID_ARGUMENT, `Invalid SSH username "${String(user)}"`);
  }
  return user;
}

function validatePort(port) {
  if (!Number.isInteger(port) || port < 1 || port > 65_535) {
    throw createSshError(
      SSH_ERROR_CODES.INVALID_ARGUMENT,
      `Invalid SSH port "${String(port)}" (expected integer 1..65535)`,
    );
  }
  return port;
}

function validatePackageId(id, label) {
  if (typeof id !== "string" || !PACKAGE_ID_REGEX.test(id)) {
    throw createSshError(
      SSH_ERROR_CODES.INVALID_ARGUMENT,
      `Invalid ${label} "${String(id)}"`,
    );
  }
  return id;
}

function validateRemoteFilename(remoteFilename) {
  if (
    typeof remoteFilename !== "string" ||
    !REMOTE_FILENAME_REGEX.test(remoteFilename) ||
    remoteFilename === "." ||
    remoteFilename === ".."
  ) {
    throw createSshError(
      SSH_ERROR_CODES.INVALID_ARGUMENT,
      `Invalid remoteFilename "${String(remoteFilename)}"`,
    );
  }
  return remoteFilename;
}

function validateRemoteDir(remoteDir) {
  if (
    typeof remoteDir !== "string" ||
    !REMOTE_DIR_REGEX.test(remoteDir) ||
    remoteDir.includes("..")
  ) {
    throw createSshError(
      SSH_ERROR_CODES.INVALID_ARGUMENT,
      `Invalid remoteDir "${String(remoteDir)}"`,
    );
  }
  return remoteDir;
}

function validateSafeLocalPath(filePath, label) {
  if (typeof filePath !== "string" || filePath.length === 0 || /[\0\r\n]/.test(filePath)) {
    throw createSshError(
      SSH_ERROR_CODES.INVALID_ARGUMENT,
      `Invalid ${label}: must be a non-empty path without control characters`,
    );
  }
  return filePath;
}

/**
 * Safely wrap a string as a single POSIX `/bin/sh` argument.
 *
 * @param {string} value
 * @returns {string}
 */
export function shellQuotePosix(value) {
  if (typeof value !== "string") {
    throw createSshError(SSH_ERROR_CODES.INVALID_ARGUMENT, "shellQuotePosix requires a string");
  }
  if (value.includes("\0")) {
    throw createSshError(
      SSH_ERROR_CODES.INVALID_ARGUMENT,
      "shellQuotePosix rejects strings containing NUL bytes",
    );
  }
  return `'${value.replace(/'/g, `'"'"'`)}'`;
}

/**
 * Escape a local or remote file path for OpenSSH `sftp -b -` batch mode.
 * Rejects NUL/CR/LF and escapes `\` and `"` inside double quotes.
 *
 * @param {string} value
 * @returns {string}
 */
export function escapeSftpPath(value) {
  if (typeof value !== "string" || value.length === 0) {
    throw createSshError(
      SSH_ERROR_CODES.INVALID_ARGUMENT,
      "escapeSftpPath requires a non-empty string",
    );
  }
  if (/[\0\r\n]/.test(value)) {
    throw createSshError(
      SSH_ERROR_CODES.INVALID_ARGUMENT,
      "escapeSftpPath rejects NUL, CR, and LF characters",
    );
  }
  const escaped = value.replace(/\\/g, "\\\\").replace(/"/g, '\\"');
  return `"${escaped}"`;
}

/**
 * Construct hardened OpenSSH argv options for `ssh` or `sftp`.
 *
 * @param {{
 *   port: number,
 *   keyPath?: string|null,
 *   knownHostsPath: string,
 *   authMode?: "key"|"root_none",
 *   connectTimeoutSec?: number,
 *   forSftp?: boolean
 * }} options
 * @returns {string[]}
 */
export function buildSshBaseArgs({
  port,
  keyPath = null,
  knownHostsPath,
  authMode = "key",
  connectTimeoutSec = 10,
  forSftp = false,
} = {}) {
  validatePort(port);

  if (
    !Number.isInteger(connectTimeoutSec) ||
    connectTimeoutSec < 1 ||
    connectTimeoutSec > 300
  ) {
    throw createSshError(
      SSH_ERROR_CODES.INVALID_ARGUMENT,
      `Invalid connectTimeoutSec "${String(connectTimeoutSec)}"`,
    );
  }

  if (authMode !== "key" && authMode !== "root_none") {
    throw createSshError(
      SSH_ERROR_CODES.INVALID_ARGUMENT,
      `Invalid authMode "${String(authMode)}" (expected "key" or "root_none")`,
    );
  }

  validateSafeLocalPath(knownHostsPath, "knownHostsPath");
  if (knownHostsPath.includes('"')) {
    throw createSshError(
      SSH_ERROR_CODES.INVALID_ARGUMENT,
      "knownHostsPath must not contain double-quote characters",
    );
  }

  let strictHostKeyChecking = "accept-new";
  try {
    const khStat = fs.lstatSync(knownHostsPath);
    if (khStat.isSymbolicLink()) {
      throw createSshError(
        SSH_ERROR_CODES.INVALID_ARGUMENT,
        `Refusing symlinked knownHostsPath "${knownHostsPath}"`,
      );
    }
    if (!khStat.isFile()) {
      throw createSshError(
        SSH_ERROR_CODES.INVALID_ARGUMENT,
        `knownHostsPath is not a regular file: "${knownHostsPath}"`,
      );
    }
    if (khStat.size > 0) {
      strictHostKeyChecking = "yes";
    }
  } catch (err) {
    if (err?.code === SSH_ERROR_CODES.INVALID_ARGUMENT) {
      throw err;
    }
    if (err?.code !== "ENOENT") {
      throw createSshError(
        SSH_ERROR_CODES.INVALID_ARGUMENT,
        `Unable to inspect knownHostsPath "${knownHostsPath}": ${err.message}`,
      );
    }
  }

  const args = forSftp ? ["-P", String(port)] : ["-p", String(port)];

  if (authMode === "key") {
    validateSafeLocalPath(keyPath, "keyPath");
    let keyStat;
    try {
      keyStat = fs.lstatSync(keyPath);
    } catch (err) {
      throw createSshError(
        SSH_ERROR_CODES.INVALID_ARGUMENT,
        `Unable to inspect SSH private key "${keyPath}": ${err.message}`,
      );
    }
    if (keyStat.isSymbolicLink()) {
      throw createSshError(
        SSH_ERROR_CODES.INVALID_ARGUMENT,
        `Refusing symlinked SSH private key "${keyPath}"`,
      );
    }
    if (!keyStat.isFile()) {
      throw createSshError(
        SSH_ERROR_CODES.INVALID_ARGUMENT,
        `SSH private key is not a regular file: "${keyPath}"`,
      );
    }
    if ((keyStat.mode & 0o077) !== 0) {
      throw createSshError(
        SSH_ERROR_CODES.INVALID_ARGUMENT,
        `SSH private key "${keyPath}" must not be accessible by group or others (expected 0600)`,
      );
    }

    args.push(
      "-i",
      keyPath,
      "-o",
      "IdentitiesOnly=yes",
      "-o",
      "PreferredAuthentications=publickey",
    );
  } else {
    args.push("-o", "PreferredAuthentications=none,publickey");
  }

  const formattedKnownHosts = /\s/.test(knownHostsPath)
    ? `UserKnownHostsFile="${knownHostsPath}"`
    : `UserKnownHostsFile=${knownHostsPath}`;

  args.push(
    "-o",
    "GlobalKnownHostsFile=/dev/null",
    "-o",
    formattedKnownHosts,
    "-o",
    `StrictHostKeyChecking=${strictHostKeyChecking}`,
    "-o",
    "BatchMode=yes",
    "-o",
    `ConnectTimeout=${connectTimeoutSec}`,
    "-o",
    "ServerAliveInterval=15",
    "-o",
    "ServerAliveCountMax=2",
    "-o",
    "HostKeyAlgorithms=+ssh-rsa",
    "-o",
    "PubkeyAcceptedAlgorithms=+ssh-rsa",
    "-o",
    "IgnoreUnknown=WarnWeakCrypto",
    "-o",
    "WarnWeakCrypto=no-pq-kex",
  );

  return args;
}

/**
 * Incrementally extract complete top-level JSON objects from a text stream
 * starting at `fromIndex`. Handles nested braces, JSON string literals, and
 * backslash escapes across multi-line pretty-printed or NDJSON Luna output.
 */
function extractLunaJsonObjects(rawText, fromIndex = 0) {
  const events = [];
  let depth = 0;
  let start = -1;
  let inString = false;
  let escaped = false;
  let lastConsumed = fromIndex;

  for (let i = fromIndex; i < rawText.length; i += 1) {
    const ch = rawText[i];

    if (depth === 0) {
      if (ch === "{") {
        start = i;
        depth = 1;
        inString = false;
        escaped = false;
      } else {
        lastConsumed = i + 1;
      }
      continue;
    }

    if (inString) {
      if (escaped) {
        escaped = false;
      } else if (ch === "\\") {
        escaped = true;
      } else if (ch === '"') {
        inString = false;
      }
      continue;
    }

    if (ch === '"') {
      inString = true;
    } else if (ch === "{") {
      depth += 1;
    } else if (ch === "}") {
      depth -= 1;
      if (depth === 0) {
        const slice = rawText.slice(start, i + 1);
        try {
          const parsed = JSON.parse(slice);
          if (parsed && typeof parsed === "object" && !Array.isArray(parsed)) {
            events.push(parsed);
          }
        } catch {
          // Ignore malformed non-JSON braced noise.
        }
        start = -1;
        lastConsumed = i + 1;
      }
    }
  }

  const nextIndex = depth > 0 && start >= 0 ? start : lastConsumed;
  return { events, nextIndex };
}

/**
 * Parse a stream of one or more pretty-printed or NDJSON Luna JSON messages.
 *
 * @param {string} rawText
 * @returns {Array<Record<string, any>>}
 */
export function parseLunaJsonStream(rawText) {
  if (typeof rawText !== "string" || rawText.length === 0) {
    return [];
  }
  return extractLunaJsonObjects(rawText, 0).events;
}

function classifySshStderr(stderr) {
  const text = String(stderr || "");
  if (/REMOTE HOST IDENTIFICATION HAS CHANGED|Host key verification failed|Offending .* key in/i.test(text)) {
    return {
      code: SSH_ERROR_CODES.HOST_KEY_MISMATCH,
      message: "SSH host key mismatch detected (possible TV re-key or MITM)",
    };
  }
  if (
    /no matching (host key type|key exchange method|cipher|mac)|Unable to negotiate|no mutual signature algorithm|offer.*ssh-rsa/i.test(
      text,
    )
  ) {
    return {
      code: SSH_ERROR_CODES.LEGACY_SSH_NEGOTIATION_FAILED,
      message: "Legacy SSH algorithm negotiation failed with TV",
    };
  }
  if (
    /Permission denied|Authentication failed|Too many authentication failures|No more authentication methods/i.test(
      text,
    )
  ) {
    return {
      code: SSH_ERROR_CODES.AUTH_FAILED,
      message: "SSH authentication failed on TV. Pair Developer Mode or enroll an authorized rooted SSH key. Password prompts are unsupported.",
    };
  }
  if (/Connection refused/i.test(text)) {
    return {
      code: SSH_ERROR_CODES.CONNECTION_REFUSED,
      message: "SSH connection refused by TV",
    };
  }
  if (/Connection timed out|Operation timed out|timed out/i.test(text)) {
    return {
      code: SSH_ERROR_CODES.CONNECTION_TIMEOUT,
      message: "SSH connection timed out",
    };
  }
  return null;
}

function isLunaFailureEvent(ev, operation) {
  if (!ev || typeof ev !== "object") {
    return false;
  }
  if (ev.returnValue === false) {
    return true;
  }
  if (typeof ev.errorCode === "number" && ev.errorCode !== 0) {
    return true;
  }
  if (ev.details && typeof ev.details.errorCode === "number" && ev.details.errorCode !== 0) {
    return true;
  }
  const status = ev.statusValue;
  if ((operation === "remove" ? status === 25 : [22, 23, 24].includes(status)) ||
      (typeof status === "number" && status < 0)) {
    return true;
  }
  if (
    ev.details &&
    typeof ev.details.state === "string" &&
    /fail|error|abort|cancel/i.test(ev.details.state)
  ) {
    return true;
  }
  if (typeof ev.statusText === "string" && /fail|error/i.test(ev.statusText)) {
    return true;
  }
  return false;
}

/**
 * Remove benign OpenSSH informational advisories from stderr so they never
 * mask real failure diagnostics (such as OpenSSH 10.1+ post-quantum KEX
 * notices or first-contact TOFU `known_hosts` messages).
 *
 * @param {string} stderr
 * @returns {string}
 */
export function stripBenignSshWarnings(stderr) {
  if (typeof stderr !== "string" || stderr.length === 0) {
    return "";
  }
  const kept = [];
  for (const rawLine of stderr.split(/\r?\n/)) {
    const trimmed = rawLine.trim();
    if (!trimmed) {
      continue;
    }
    if (/^Warning:\s+Permanently added\b.*to the list of known hosts\.?$/i.test(trimmed)) {
      continue;
    }
    if (
      /^\*{2}\s*WARNING:\s*connection is not using a post-quantum key exchange algorithm\.?$/i.test(
        trimmed,
      ) ||
      /^\*{2}\s*This session may be vulnerable to "store now, decrypt later" attacks\.?$/i.test(
        trimmed,
      ) ||
      /^\*{2}\s*The server may need to be upgraded\.\s*See https:\/\/openssh\.com\/pq\.html\.?$/i.test(
        trimmed,
      )
    ) {
      continue;
    }
    kept.push(rawLine);
  }
  return kept.join("\n").trim();
}

function isSftpUnavailableFailure(result) {
  if (!result || result.exitCode === 0) {
    return false;
  }
  if (result.exitCode === 127) {
    return true;
  }
  return /subsystem request failed|sftp-server.*not found|cannot execute.*sftp-server|request for subsystem ['"]?sftp['"]? failed/i.test(
    String(result.stderr || ""),
  );
}

function extractEventDiagnostics(ev, stderr) {
  const parts = [];
  if (ev && typeof ev === "object") {
    if (typeof ev.errorText === "string" && ev.errorText.trim()) {
      parts.push(ev.errorText.trim());
    }
    if (ev.details && typeof ev.details === "object") {
      if (typeof ev.details.reason === "string" && ev.details.reason.trim()) {
        parts.push(ev.details.reason.trim());
      }
      if (typeof ev.details.errorMessage === "string" && ev.details.errorMessage.trim()) {
        parts.push(ev.details.errorMessage.trim());
      }
      if (typeof ev.details.state === "string" && ev.details.state.trim()) {
        parts.push(ev.details.state.trim());
      }
    }
    if (typeof ev.statusText === "string" && ev.statusText.trim()) {
      parts.push(ev.statusText.trim());
    }
  }
  const cleanStderr = stripBenignSshWarnings(stderr);
  if (cleanStderr) {
    parts.push(cleanStderr);
  }
  return parts.join("; ");
}

function mapInstallFailureCode(diagText) {
  if (/insufficient.*storage|no space left|not enough space|disk full|enospc/i.test(diagText)) {
    return SSH_ERROR_CODES.INSUFFICIENT_STORAGE;
  }
  if (
    /permission denied|access denied|not allowed|denied method call|developer mode|devmode|unauthorized/i.test(
      diagText,
    )
  ) {
    return SSH_ERROR_CODES.DEVMODE_PERMISSION_DENIED;
  }
  if (/ipkg|opkg|failed_ipkg|invalid ipk|corrupt.*package/i.test(diagText)) {
    return SSH_ERROR_CODES.IPKG_INSTALL_FAILED;
  }
  return SSH_ERROR_CODES.INSTALL_FAILED;
}

/**
 * Classify streaming Luna `dev/install` JSON events and SSH stderr/exitCode.
 * Fails closed whenever no terminal success message was observed.
 *
 * @param {Array<Record<string, any>>} events
 * @param {string} [stderr]
 * @param {number|null} [exitCode]
 * @returns {{
 *   ok: boolean,
 *   terminal: boolean,
 *   state: string,
 *   code: string|null,
 *   message: string,
 *   event: Record<string, any>|null
 * }}
 */
export function classifyLunaInstallOutput(events = [], stderr = "", exitCode = null) {
  const list = Array.isArray(events) ? events : [];
  let failureEvent = null;
  let successEvent = null;

  for (const ev of list) {
    if (!ev || typeof ev !== "object") {
      continue;
    }
    if (isLunaFailureEvent(ev, "install")) {
      failureEvent = ev;
      break;
    }
    const stateLower =
      ev.details && typeof ev.details.state === "string"
        ? ev.details.state.trim().toLowerCase()
        : "";
    if (stateLower === "installed" || stateLower.startsWith("success") || ev.statusValue === 30) {
      successEvent = ev;
    }
  }

  if (failureEvent) {
    const diagText = extractEventDiagnostics(failureEvent, stderr);
    const code = failureEvent.details?.errorCode === -5 && failureEvent.details.reason === "FAILED_IPKG_INSTALL"
      ? SSH_ERROR_CODES.INSUFFICIENT_STORAGE : mapInstallFailureCode(diagText);
    return {
      ok: false,
      terminal: true,
      state:
        failureEvent.details && typeof failureEvent.details.state === "string"
          ? failureEvent.details.state
          : "install failed",
      code,
      message: diagText || "webOS dev/install reported failure",
      event: failureEvent,
    };
  }

  if (successEvent) {
    return {
      ok: true,
      terminal: true,
      state:
        successEvent.details && typeof successEvent.details.state === "string"
          ? successEvent.details.state
          : "installed",
      code: null,
      message: "Package installed",
      event: successEvent,
    };
  }

  const sshFailure = classifySshStderr(stderr);
  const lastEvent = list.length > 0 ? list[list.length - 1] : null;
  const lastState =
    lastEvent?.details && typeof lastEvent.details.state === "string"
      ? lastEvent.details.state
      : "incomplete";

  if (sshFailure) {
    return {
      ok: false,
      terminal: false,
      state: lastState,
      code: sshFailure.code,
      message: sshFailure.message,
      event: lastEvent,
    };
  }

  const diagText = extractEventDiagnostics(lastEvent, stderr);
  const fallbackCode = diagText
    ? mapInstallFailureCode(diagText)
    : SSH_ERROR_CODES.INSTALL_FAILED;
  const baseMessage = `webOS dev/install ended without a terminal installed event (exit code ${String(exitCode)})`;

  return {
    ok: false,
    terminal: false,
    state: lastState,
    code: fallbackCode,
    message: diagText ? `${baseMessage}: ${diagText}` : baseMessage,
    event: lastEvent,
  };
}

export function classifyLunaRemoveOutput(events = [], stderr = "", exitCode = null) {
  const list = Array.isArray(events) ? events : [];
  let failureEvent = null;
  let successEvent = null;

  for (const ev of list) {
    if (!ev || typeof ev !== "object") {
      continue;
    }
    if (isLunaFailureEvent(ev, "remove")) {
      failureEvent = ev;
      break;
    }
    const stateLower =
      ev.details && typeof ev.details.state === "string"
        ? ev.details.state.trim().toLowerCase()
        : "";
    if (stateLower === "removed" || stateLower.startsWith("success") || ev.statusValue === 31) {
      successEvent = ev;
    }
  }

  if (failureEvent) {
    const diagText = extractEventDiagnostics(failureEvent, stderr);
    const code = /permission denied|access denied|denied method call|devmode/i.test(diagText)
      ? SSH_ERROR_CODES.DEVMODE_PERMISSION_DENIED
      : SSH_ERROR_CODES.REMOVE_FAILED;
    return {
      ok: false,
      terminal: true,
      state:
        failureEvent.details && typeof failureEvent.details.state === "string"
          ? failureEvent.details.state
          : "remove failed",
      code,
      message: diagText || "webOS dev/remove reported failure",
      event: failureEvent,
    };
  }

  if (successEvent) {
    return {
      ok: true,
      terminal: true,
      state:
        successEvent.details && typeof successEvent.details.state === "string"
          ? successEvent.details.state
          : "removed",
      code: null,
      message: "Package removed",
      event: successEvent,
    };
  }

  const sshFailure = classifySshStderr(stderr);
  if (sshFailure) {
    return {
      ok: false,
      terminal: false,
      state: "incomplete",
      code: sshFailure.code,
      message: sshFailure.message,
      event: list.length > 0 ? list[list.length - 1] : null,
    };
  }

  const diagText = extractEventDiagnostics(list[list.length - 1] || null, stderr);
  const baseMessage = `webOS dev/remove ended without a terminal removed event (exit code ${String(exitCode)})`;
  return {
    ok: false,
    terminal: false,
    state: "incomplete",
    code: SSH_ERROR_CODES.REMOVE_FAILED,
    message: diagText ? `${baseMessage}: ${diagText}` : baseMessage,
    event: list.length > 0 ? list[list.length - 1] : null,
  };
}

export class WebosSshTransport {
  /**
   * @param {{
   *   mode?: "devmode"|"homebrew_root",
   *   host: string,
   *   port?: number,
   *   user?: string,
   *   keyPath?: string|null,
   *   knownHostsPath: string,
   *   authMode?: "key"|"root_none",
   *   sshBin?: string,
   *   sftpBin?: string,
   *   connectTimeoutSec?: number
   * }} options
   */
  constructor({
    mode = "devmode",
    host,
    port,
    user,
    keyPath = null,
    knownHostsPath,
    authMode,
    sshBin = "ssh",
    sftpBin = "sftp",
    connectTimeoutSec = 10,
  } = {}) {
    if (mode !== "devmode" && mode !== "homebrew_root") {
      throw createSshError(
        SSH_ERROR_CODES.INVALID_ARGUMENT,
        `Invalid transport mode "${String(mode)}" (expected "devmode" or "homebrew_root")`,
      );
    }

    const resolvedPort = port ?? (mode === "homebrew_root" ? 22 : 9922);
    const resolvedUser = user ?? (mode === "homebrew_root" ? "root" : "prisoner");
    const resolvedAuthMode = authMode ?? (mode === "homebrew_root" && !keyPath ? "root_none" : "key");

    this.mode = mode;
    this.host = validateHost(host);
    this.port = validatePort(resolvedPort);
    this.user = validateUser(resolvedUser);
    this.authMode = resolvedAuthMode;
    this.keyPath = keyPath === null || keyPath === undefined ? null : validateSafeLocalPath(keyPath, "keyPath");
    this.knownHostsPath = validateSafeLocalPath(knownHostsPath, "knownHostsPath");
    this.sshBin = validateSafeLocalPath(sshBin, "sshBin");
    this.sftpBin = validateSafeLocalPath(sftpBin, "sftpBin");

    if (
      !Number.isInteger(connectTimeoutSec) ||
      connectTimeoutSec < 1 ||
      connectTimeoutSec > 300
    ) {
      throw createSshError(
        SSH_ERROR_CODES.INVALID_ARGUMENT,
        `Invalid connectTimeoutSec "${String(connectTimeoutSec)}"`,
      );
    }
    this.connectTimeoutSec = connectTimeoutSec;

    if (this.authMode !== "key" && this.authMode !== "root_none") {
      throw createSshError(
        SSH_ERROR_CODES.INVALID_ARGUMENT,
        `Invalid authMode "${String(this.authMode)}"`,
      );
    }
    if (this.authMode === "key" && !this.keyPath) {
      throw createSshError(
        SSH_ERROR_CODES.INVALID_ARGUMENT,
        'keyPath is required when authMode is "key"',
      );
    }
  }

  _buildBaseArgs(forSftp) {
    return buildSshBaseArgs({
      port: this.port,
      keyPath: this.keyPath,
      knownHostsPath: this.knownHostsPath,
      authMode: this.authMode,
      connectTimeoutSec: this.connectTimeoutSec,
      forSftp,
    });
  }

  _spawnProcess(
    bin,
    argv,
    {
      stdinText = null,
      stdinFilePath = null,
      keepStdinOpen = false,
      timeoutMs = 15_000,
      onStdout = null,
      redactOutput = false,
    } = {},
  ) {
    return new Promise((resolve, reject) => {
      let child;
      try {
        child = spawn(bin, argv, {
          shell: false,
          stdio: ["pipe", "pipe", "pipe"],
        });
      } catch (err) {
        reject(
          createSshError(
            SSH_ERROR_CODES.CONNECTION_REFUSED,
            `Failed to spawn "${bin}": ${err.message}`,
          ),
        );
        return;
      }

      let stdout = "";
      let stderr = "";
      let settled = false;
      let timedOut = false;
      let terminatedEarly = false;
      let hasCallbackError = false;
      let callbackError;
      let stdinStream = null;
      let termFallbackTimer = null;
      let killEscalationTimer = null;

      const closeStdinQuietly = () => {
        if (stdinStream) {
          stdinStream.destroy();
          stdinStream = null;
        }
        try {
          if (!child.stdin.destroyed && !child.stdin.writableEnded) {
            child.stdin.end();
          }
        } catch {
          // Stdin already closed.
        }
      };

      const scheduleSigkill = () => {
        if (killEscalationTimer !== null) {
          return;
        }
        killEscalationTimer = setTimeout(() => {
          try {
            child.kill("SIGKILL");
          } catch {
            // Process already exited.
          }
        }, SIGKILL_GRACE_MS);
        killEscalationTimer.unref?.();
      };

      const sendSigterm = () => {
        try {
          child.kill("SIGTERM");
        } catch {
          // Process already exited.
        }
        scheduleSigkill();
      };

      const terminateEarly = () => {
        if (terminatedEarly || settled) {
          return;
        }
        terminatedEarly = true;
        if (keepStdinOpen && !child.stdin.destroyed && !child.stdin.writableEnded) {
          // Sending EOF over stdin lets remote `luna-send -i` exit cleanly via
          // its G_IO_HUP watch instead of lingering after ssh disconnects.
          try {
            child.stdin.end();
          } catch {
            // Stdin already closed.
          }
          termFallbackTimer = setTimeout(() => {
            termFallbackTimer = null;
            if (!settled) {
              sendSigterm();
            }
          }, TERMINATE_EOF_GRACE_MS);
          termFallbackTimer.unref?.();
        } else {
          closeStdinQuietly();
          sendSigterm();
        }
      };

      const timer = setTimeout(() => {
        if (settled) {
          return;
        }
        timedOut = true;
        closeStdinQuietly();
        sendSigterm();
      }, timeoutMs);
      timer.unref?.();

      const clearAllTimers = () => {
        clearTimeout(timer);
        if (termFallbackTimer !== null) {
          clearTimeout(termFallbackTimer);
          termFallbackTimer = null;
        }
        if (killEscalationTimer !== null) {
          clearTimeout(killEscalationTimer);
          killEscalationTimer = null;
        }
      };

      child.stdin.on("error", () => {
        // Ignore EPIPE if child exits before consuming stdin.
        if (stdinStream) {
          stdinStream.destroy();
          stdinStream = null;
        }
      });

      if (stdinFilePath !== null) {
        stdinStream = fs.createReadStream(stdinFilePath);
        stdinStream.on("error", (streamErr) => {
          if (!hasCallbackError && !settled) {
            hasCallbackError = true;
            callbackError = createSshError(
              SSH_ERROR_CODES.INSTALL_FAILED,
              `Failed reading local file "${stdinFilePath}" during SSH upload: ${streamErr.message}`,
            );
            closeStdinQuietly();
            sendSigterm();
          }
        });
        stdinStream.pipe(child.stdin);
      } else if (stdinText !== null) {
        child.stdin.write(stdinText);
        child.stdin.end();
      } else if (!keepStdinOpen) {
        child.stdin.end();
      }

      child.stdout.on("data", (chunk) => {
        const text = chunk.toString("utf8");
        if (stdout.length < MAX_CAPTURE_BYTES) {
          stdout += text.slice(0, MAX_CAPTURE_BYTES - stdout.length);
        }
        if (typeof onStdout === "function" && !hasCallbackError && !settled) {
          try {
            onStdout(text, terminateEarly);
          } catch (cbErr) {
            hasCallbackError = true;
            callbackError = cbErr;
            closeStdinQuietly();
            sendSigterm();
          }
        }
      });

      child.stderr.on("data", (chunk) => {
        const text = chunk.toString("utf8");
        if (stderr.length < MAX_CAPTURE_BYTES) {
          stderr += text.slice(0, MAX_CAPTURE_BYTES - stderr.length);
        }
      });

      child.on("error", (err) => {
        if (settled) {
          return;
        }
        settled = true;
        clearAllTimers();
        if (stdinStream) {
          stdinStream.destroy();
          stdinStream = null;
        }
        if (!child.stdin.destroyed) {
          child.stdin.destroy();
        }
        reject(
          createSshError(
            SSH_ERROR_CODES.CONNECTION_REFUSED,
            `Error launching "${bin}": ${err.message}`,
          ),
        );
      });

      child.on("close", (code, signal) => {
        if (settled) {
          return;
        }
        settled = true;
        clearAllTimers();
        if (stdinStream) {
          stdinStream.destroy();
          stdinStream = null;
        }
        if (!child.stdin.destroyed) {
          child.stdin.destroy();
        }
        if (hasCallbackError) {
          reject(callbackError);
          return;
        }
        if (timedOut) {
          const timeoutDetails = redactOutput
            ? { exitCode: code, signal }
            : { stdout, stderr, exitCode: code, signal };
          reject(
            createSshError(
              SSH_ERROR_CODES.CONNECTION_TIMEOUT,
              `SSH/SFTP command timed out after ${timeoutMs} ms`,
              timeoutDetails,
            ),
          );
          return;
        }
        resolve({
          exitCode: code,
          signal,
          stdout,
          stderr,
          terminatedEarly,
        });
      });
    });
  }

  async _runSsh(
    remoteCommand,
    {
      timeoutMs = 15_000,
      onStdout = null,
      redactOutput = false,
      keepStdinOpen = false,
      stdinFilePath = null,
    } = {},
  ) {
    const baseArgs = this._buildBaseArgs(false);
    const argv = [...baseArgs, "--", `${this.user}@${this.host}`, remoteCommand];
    return this._spawnProcess(this.sshBin, argv, {
      timeoutMs,
      onStdout,
      redactOutput,
      keepStdinOpen,
      stdinFilePath,
    });
  }

  _lunaBinPair() {
    if (this.mode === "homebrew_root") {
      return ["luna-send", "luna-send-pub"];
    }
    return ["luna-send-pub", "luna-send"];
  }

  async _runLunaSingleShot(uri, payloadObj, { timeoutMs = 15_000 } = {}) {
    const payloadJson = JSON.stringify(payloadObj);
    const [primaryBin, fallbackBin] = this._lunaBinPair();

    // `luna-send -n 1` sets interactive mode and quits immediately with empty
    // stdout if stdin is an SSH pipe already at EOF; `</dev/null` avoids HUP.
    const executeWith = (bin) =>
      this._runSsh(`${bin} -n 1 ${shellQuotePosix(uri)} ${shellQuotePosix(payloadJson)} </dev/null`, {
        timeoutMs,
      });

    let result = await executeWith(primaryBin);
    if (result.exitCode === 127 && result.stdout.trim().length === 0) {
      result = await executeWith(fallbackBin);
    }
    return {
      ...result,
      events: parseLunaJsonStream(result.stdout),
    };
  }

  async _runLunaStreaming(uri, payloadObj, { timeoutMs = 120_000, onProgress = null, isTerminal } = {}) {
    const payloadJson = JSON.stringify(payloadObj);
    const [primaryBin, fallbackBin] = this._lunaBinPair();

    const executeWith = async (bin) => {
      let buffer = "";
      let cursor = 0;
      const events = [];

      const result = await this._runSsh(
        `${bin} -i -f ${shellQuotePosix(uri)} ${shellQuotePosix(payloadJson)}`,
        {
          timeoutMs,
          keepStdinOpen: true,
          onStdout: (chunk, terminateEarly) => {
            if (buffer.length < MAX_CAPTURE_BYTES) {
              buffer += chunk.slice(0, MAX_CAPTURE_BYTES - buffer.length);
            }
            const extracted = extractLunaJsonObjects(buffer, cursor);
            cursor = extracted.nextIndex;
            for (const ev of extracted.events) {
              events.push(ev);
              if (typeof onProgress === "function") {
                onProgress(ev);
              }
              if (typeof isTerminal === "function" && isTerminal(ev)) {
                terminateEarly();
              }
            }
          },
        },
      );

      // Final flush in case trailing bytes completed at close.
      if (cursor < buffer.length) {
        const trailing = extractLunaJsonObjects(buffer, cursor);
        for (const ev of trailing.events) {
          events.push(ev);
          if (typeof onProgress === "function") {
            onProgress(ev);
          }
        }
      }

      return { ...result, events, binUsed: bin };
    };

    let result = await executeWith(primaryBin);
    if (!result.terminatedEarly && result.exitCode === 127 && result.events.length === 0) {
      result = await executeWith(fallbackBin);
    }
    return result;
  }

  async _cleanupRemoteFile(remotePath, timeoutMs = 10_000) {
    try {
      await this._runSsh(`rm -f -- ${shellQuotePosix(remotePath)}`, { timeoutMs });
    } catch {
      // Best-effort cleanup inside finally must not mask primary errors.
    }
  }

  async _checkedCommand(command, message, timeoutMs = 10_000) {
    const result = await this._runSsh(command, { timeoutMs });
    if (result.exitCode !== 0) {
      const failed = classifySshStderr(result.stderr);
      throw createSshError(failed?.code || SSH_ERROR_CODES.INSTALL_FAILED, failed?.message || message);
    }
    return result.stdout.trim();
  }

  /**
   * Upload a local regular file over OpenSSH `sftp -b -`.
   *
   * @param {string} localPath
   * @param {string} remoteDir
   * @param {string} remoteFilename
   * @param {{ timeoutMs?: number }} [options]
   */
  async uploadFile(localPath, remoteDir, remoteFilename, { timeoutMs = 60_000 } = {}) {
    validateSafeLocalPath(localPath, "localPath");
    validateRemoteDir(remoteDir);
    validateRemoteFilename(remoteFilename);

    const resolvedLocalPath = path.resolve(localPath);
    let localStat;
    try {
      localStat = fs.statSync(resolvedLocalPath);
    } catch (err) {
      throw createSshError(
        SSH_ERROR_CODES.INVALID_ARGUMENT,
        `Local file not found "${resolvedLocalPath}": ${err.message}`,
      );
    }
    if (!localStat.isFile()) {
      throw createSshError(
        SSH_ERROR_CODES.INVALID_ARGUMENT,
        `Local upload path is not a regular file: "${resolvedLocalPath}"`,
      );
    }

    const normalizedDir = remoteDir === "/" ? "" : remoteDir.replace(/\/+$/, "");
    const remotePath = `${normalizedDir}/${remoteFilename}`;
    const baseArgs = this._buildBaseArgs(true);
    const sftpDestination = net.isIPv6(this.host)
      ? `${this.user}@[${this.host}]`
      : `${this.user}@${this.host}`;

    const argv = [...baseArgs, "-b", "-", "--", sftpDestination];
    // SFTP mkdir is not recursive. Ignore existing parents, require put to succeed.
    const parents = normalizedDir.split("/").slice(1);
    const mkdir = parents.map((_, i) => "-mkdir " + escapeSftpPath("/" + parents.slice(0, i + 1).join("/")));
    const batchScript = mkdir.join("\n") + `\nput ${escapeSftpPath(resolvedLocalPath)} ${escapeSftpPath(remotePath)}\n`;

    const result = await this._spawnProcess(this.sftpBin, argv, {
      stdinText: batchScript,
      timeoutMs,
    });

    if (result.exitCode !== 0) {
      const sshFailure = classifySshStderr(result.stderr);
      if (sshFailure) {
        throw createSshError(sshFailure.code, sshFailure.message, {
          stderr: result.stderr,
          exitCode: result.exitCode,
        });
      }
      if (isSftpUnavailableFailure(result)) {
        const streamCmd = `mkdir -p -- ${shellQuotePosix(remoteDir)} && cat > ${shellQuotePosix(remotePath)}`;
        const streamRes = await this._runSsh(streamCmd, {
          stdinFilePath: resolvedLocalPath,
          timeoutMs,
        });
        if (streamRes.exitCode === 0) {
          return {
            localPath,
            remoteDir,
            remoteFilename,
            remotePath,
          };
        }
        const fallbackSshFailure = classifySshStderr(streamRes.stderr);
        if (fallbackSshFailure) {
          throw createSshError(fallbackSshFailure.code, fallbackSshFailure.message, {
            stderr: streamRes.stderr,
            exitCode: streamRes.exitCode,
          });
        }
        const cleanFallbackStderr = stripBenignSshWarnings(streamRes.stderr);
        if (/no space left|disk full|enospc/i.test(cleanFallbackStderr)) {
          throw createSshError(
            SSH_ERROR_CODES.INSUFFICIENT_STORAGE,
            `SSH stream upload failed due to insufficient storage: ${cleanFallbackStderr}`,
            { stderr: streamRes.stderr, exitCode: streamRes.exitCode },
          );
        }
        throw createSshError(
          SSH_ERROR_CODES.INSTALL_FAILED,
          `SSH stream upload failed (exit ${String(streamRes.exitCode)})${cleanFallbackStderr ? `: ${cleanFallbackStderr}` : ""}`,
          { stderr: streamRes.stderr, exitCode: streamRes.exitCode },
        );
      }
      const cleanStderr = stripBenignSshWarnings(result.stderr);
      if (/no space left|disk full|enospc/i.test(cleanStderr)) {
        throw createSshError(
          SSH_ERROR_CODES.INSUFFICIENT_STORAGE,
          `SFTP upload failed due to insufficient storage: ${cleanStderr}`,
          { stderr: result.stderr, exitCode: result.exitCode },
        );
      }
      throw createSshError(
        SSH_ERROR_CODES.INSTALL_FAILED,
        `SFTP upload failed (exit ${String(result.exitCode)})${cleanStderr ? `: ${cleanStderr}` : ""}`,
        { stderr: result.stderr, exitCode: result.exitCode },
      );
    }

    return {
      localPath,
      remoteDir,
      remoteFilename,
      remotePath,
    };
  }

  /**
   * Stage an `.ipk` via SFTP, install via streaming Luna `dev/install`,
   * terminate immediately on terminal state, and always clean up the staged
   * remote `.ipk` in `finally`.
   *
   * @param {string} localIpkPath
   * @param {string} appId
   * @param {{ onProgress?: (event: Record<string, any>) => void, timeoutMs?: number }} [options]
   */
  async installIpk(localIpkPath, appId, { onProgress = null, timeoutMs = 120_000 } = {}) {
    validateSafeLocalPath(localIpkPath, "localIpkPath");
    validatePackageId(appId, "appId");

    const remoteDir = "/media/developer/temp";
    const remoteFilename = `herald-${crypto.randomBytes(16).toString("hex")}.ipk`;
    const remotePath = `${remoteDir}/${remoteFilename}`;

    const deadlineMs = Date.now() + timeoutMs;

    try {
      if (this.mode === "homebrew_root") {
        // appinstalld must traverse this shared staging area. A root-created
        // directory must still allow later Developer Mode uploads.
        await this._checkedCommand(`set -e
d=/media/developer/temp
test ! -L "$d"
mkdir -p "$d"
test -d "$d" && test ! -L "$d" || exit 1
if [ "$(stat -c %u "$d")" = 0 ]; then chmod 1777 "$d"; fi
test -x "$d"`, "Cannot prepare the shared webOS package staging directory.");
      }
      await this.uploadFile(localIpkPath, remoteDir, remoteFilename, {
        timeoutMs: Math.max(1000, Math.min(timeoutMs, 60_000)),
      });

      // Only the public package needs to be readable by appinstalld's UID.
      const staged = shellQuotePosix(remotePath);
      await this._checkedCommand(`test -f ${staged} && test ! -L ${staged} && chmod 0644 ${staged}`,
        "Cannot prepare staged IPK for the TV installer", Math.max(1000, Math.min(10000, deadlineMs - Date.now())));
      const remainingTimeoutMs = Math.max(1000, deadlineMs - Date.now());
      const streamResult = await this._runLunaStreaming(
        "luna://com.webos.appInstallService/dev/install",
        {
          id: appId,
          ipkUrl: remotePath,
          subscribe: true,
        },
        {
          timeoutMs: remainingTimeoutMs,
          onProgress,
          isTerminal: (ev) => classifyLunaInstallOutput([ev], "", null).terminal,
        },
      );

      const classification = classifyLunaInstallOutput(
        streamResult.events,
        streamResult.stderr,
        streamResult.terminatedEarly ? 0 : streamResult.exitCode,
      );

      if (!classification.ok) {
        throw createSshError(
          classification.code || SSH_ERROR_CODES.INSTALL_FAILED,
          classification.message,
          {
            events: streamResult.events,
            stderr: streamResult.stderr,
            exitCode: streamResult.exitCode,
          },
        );
      }

      return {
        ok: true,
        appId,
        remotePath,
        state: classification.state,
        events: streamResult.events,
      };
    } finally {
      await this._cleanupRemoteFile(remotePath, 10_000);
    }
  }

  /**
   * Uninstall an app via streaming Luna `dev/remove`.
   *
   * @param {string} appId
   * @param {{ onProgress?: (event: Record<string, any>) => void, timeoutMs?: number }} [options]
   */
  async uninstallApp(appId, { onProgress = null, timeoutMs = 60_000 } = {}) {
    validatePackageId(appId, "appId");

    const streamResult = await this._runLunaStreaming(
      "luna://com.webos.appInstallService/dev/remove",
      {
        id: appId,
        subscribe: true,
      },
      {
        timeoutMs,
        onProgress,
        isTerminal: (ev) => classifyLunaRemoveOutput([ev], "", null).terminal,
      },
    );

    const classification = classifyLunaRemoveOutput(
      streamResult.events,
      streamResult.stderr,
      streamResult.terminatedEarly ? 0 : streamResult.exitCode,
    );

    if (!classification.ok) {
      throw createSshError(
        classification.code || SSH_ERROR_CODES.REMOVE_FAILED,
        classification.message,
        {
          events: streamResult.events,
          stderr: streamResult.stderr,
          exitCode: streamResult.exitCode,
        },
      );
    }

    return {
      ok: true,
      appId,
      state: classification.state,
      events: streamResult.events,
    };
  }

  /**
   * Launch an installed webOS app via `applicationManager/launch`.
   * Succeeds ONLY when JSON `returnValue === true`.
   *
   * Optional `params` reach the app as its launch parameters.
   *
   * @param {string} appId
   * @param {{ timeoutMs?: number, params?: object }} [options]
   */
  async launchApp(appId, { timeoutMs = 15_000, params } = {}) {
    validatePackageId(appId, "appId");
    const request = { id: appId };
    if (params !== undefined) {
      if (params === null || typeof params !== "object" || Array.isArray(params) ||
          JSON.stringify(params).length > 1024) {
        throw new TypeError("launch params must be a small plain object");
      }
      request.params = params;
    }

    const result = await this._runLunaSingleShot(
      "luna://com.webos.applicationManager/launch",
      request,
      { timeoutMs },
    );

    const okEvent = result.events.find((ev) => ev && ev.returnValue === true);
    if (okEvent) {
      return {
        ok: true,
        appId,
        response: okEvent,
      };
    }

    const sshFailure = classifySshStderr(result.stderr);
    if (sshFailure) {
      throw createSshError(sshFailure.code, sshFailure.message, {
        stderr: result.stderr,
        exitCode: result.exitCode,
      });
    }

    const lastEvent = result.events[result.events.length - 1] || null;
    const diagText = extractEventDiagnostics(lastEvent, result.stderr);
    throw createSshError(
      SSH_ERROR_CODES.LAUNCH_FAILED,
      diagText || `Failed to launch "${appId}" (no returnValue: true response)`,
      { events: result.events, stderr: result.stderr, exitCode: result.exitCode },
    );
  }

  /**
   * Best-effort Luna ping against the bundled Herald JS service
   * (`luna://<serviceId>/ping`) to wake it via ls-hubd and capture
   * startup diagnostics without failing installation.
   *
   * @param {string} [serviceId]
   * @param {{ timeoutMs?: number }} [options]
   */
  async pingService(serviceId = HERALD_SERVICE_ID, { timeoutMs = 8_000 } = {}) {
    validatePackageId(serviceId, "serviceId");

    try {
      const result = await this._runLunaSingleShot(
        `luna://${serviceId}/ping`,
        {},
        { timeoutMs },
      );

      const okEvent = result.events.find((ev) => ev && ev.returnValue === true);
      if (okEvent) {
        return {
          ok: true,
          serviceId,
          response: okEvent,
          permissionDenied: false,
          error: null,
        };
      }

      const sshFailure = classifySshStderr(result.stderr);
      if (sshFailure) {
        return {
          ok: false,
          serviceId,
          response: null,
          permissionDenied: false,
          error: sshFailure.message,
        };
      }

      const lastEvent = result.events[result.events.length - 1] || null;
      const diagText = extractEventDiagnostics(lastEvent, result.stderr);
      const permissionDenied = Boolean(
        (lastEvent && (lastEvent.errorCode === 401 || lastEvent.errorCode === 403)) ||
        (diagText && /permission denied|access denied|denied method call|not allowed/i.test(diagText))
      );
      return {
        ok: false,
        serviceId,
        response: lastEvent,
        permissionDenied,
        error: diagText || `Service "${serviceId}" did not respond to ping`,
      };
    } catch (err) {
      return {
        ok: false,
        serviceId,
        response: null,
        permissionDenied: false,
        error: err?.message || `Failed to ping "${serviceId}"`,
      };
    }
  }

  /**
   * List installed apps via `dev/listApps` with fallback to
   * `com.webos.service.applicationmanager/dev/listApps` and
   * `com.webos.applicationManager/listLaunchPoints`.
   *
   * @param {{ timeoutMs?: number }} [options]
   */
  async listApps({ timeoutMs = 15_000 } = {}) {
    let lastErrorMessage = "No Luna app-listing method succeeded";
    let sawPermissionDenied = false;

    let versionless = null;
    const uris = [...LIST_APPS_URIS];
    uris.splice(-1, 0, "luna://com.webos.applicationManager/listApps",
      "luna://com.webos.service.applicationmanager/listApps");
    for (const uri of uris) {
      const result = await this._runLunaSingleShot(uri, {}, { timeoutMs });

      const sshFailure = classifySshStderr(result.stderr);
      if (sshFailure) {
        throw createSshError(sshFailure.code, sshFailure.message, {
          stderr: result.stderr,
          exitCode: result.exitCode,
        });
      }

      const validEvent = result.events.find(
        (ev) =>
          ev &&
          ev.returnValue === true &&
          (Array.isArray(ev.apps) || Array.isArray(ev.launchPoints)),
      );

      if (validEvent) {
        const rawItems = Array.isArray(validEvent.apps)
          ? validEvent.apps
          : validEvent.launchPoints;
        const apps = rawItems
          .filter((item) => item && typeof item === "object" && typeof item.id === "string")
          .map((item) => ({
            id: item.id,
            title: typeof item.title === "string" ? item.title : "",
            version: typeof item.version === "string" ? item.version : "",
            type: typeof item.type === "string" ? item.type : "",
            raw: item,
          }));
        const listing = { ok: true, source: uri, apps };
        if (apps.some(app => app.id === HERALD_APP_ID && !app.version)) {
          versionless ??= listing;
          continue;
        }
        if (versionless && !apps.some(app => app.id === HERALD_APP_ID)) continue;
        return listing;
      }

      const lastEv = result.events[result.events.length - 1] || null;
      const diag = extractEventDiagnostics(lastEv, result.stderr);
      if (diag) {
        lastErrorMessage = diag;
        if (/permission denied|access denied|denied method call/i.test(diag)) {
          sawPermissionDenied = true;
        }
      }
    }

    if (versionless) return versionless;
    throw createSshError(
      sawPermissionDenied
        ? SSH_ERROR_CODES.DEVMODE_PERMISSION_DENIED
        : SSH_ERROR_CODES.INSTALL_FAILED,
      lastErrorMessage,
    );
  }

  /**
   * Read the LG Developer Mode session token from
   * `/var/luna/preferences/devmode_enabled` without logging or leaking it.
   *
   * @param {{ timeoutMs?: number }} [options]
   * @returns {Promise<string>}
   */
  async readDevModeSessionToken({ timeoutMs = 10_000 } = {}) {
    let result;
    try {
      result = await this._runSsh("cat /var/luna/preferences/devmode_enabled", {
        timeoutMs,
        redactOutput: true,
      });
    } catch (err) {
      const code = err?.code || SSH_ERROR_CODES.CONNECTION_REFUSED;
      const message =
        code === SSH_ERROR_CODES.CONNECTION_TIMEOUT
          ? `Timed out reading /var/luna/preferences/devmode_enabled after ${timeoutMs} ms`
          : "Unable to read /var/luna/preferences/devmode_enabled from TV";
      throw createSshError(code, message, {
        exitCode: err?.exitCode,
        signal: err?.signal,
      });
    }

    if (result.exitCode !== 0) {
      const sshFailure = classifySshStderr(result.stderr);
      if (sshFailure) {
        throw createSshError(sshFailure.code, sshFailure.message, {
          exitCode: result.exitCode,
        });
      }
      throw createSshError(
        SSH_ERROR_CODES.DEVMODE_PERMISSION_DENIED,
        "Unable to read /var/luna/preferences/devmode_enabled from TV",
        { exitCode: result.exitCode },
      );
    }

    const token = result.stdout.trim();
    if (!SESSION_TOKEN_REGEX.test(token)) {
      throw createSshError(
        SSH_ERROR_CODES.INVALID_ARGUMENT,
        "DevMode session token read from TV failed format validation",
      );
    }

    return token;
  }

  async checkReceiverRuntime({ requireNode = true } = {}) {
    // Both profiles replace the package tree, including any legacy data.
    const output = await this._checkedCommand(
      `d=/media/developer/apps/usr/palm/services/${HERALD_SERVICE_ID}/data
for file in tls_identity.json auth.json settings.json chips.json free-policy-v1.json; do
  if [ -e "$d/$file" ]; then echo legacy-storage; exit 0; fi
done
${requireNode ? "node --version" : "echo storage-ok"}`, requireNode
        ? "Cannot determine the TV Node.js version. The full receiver requires webOS TV 22 or later."
        : "Cannot check for existing Herald data.");
    const version = output.split(/\r?\n/).at(-1);
    if (version === "legacy-storage") {
      throw createSshError("UPDATE_BLOCKED", "Back up and move existing Herald data outside the service directory before updating.");
    }
    if (!requireNode) {
      if (version !== "storage-ok") throw createSshError("UPDATE_BLOCKED", "Cannot check for existing Herald data.");
      return null;
    }
    const match = /^v?(\d+)\.(\d+)\.(\d+)(?:[-+][\w.+-]+)?$/.exec(version);
    if (!match || +match[1] < 12 || (+match[1] === 12 && +match[2] < 21)) {
      throw createSshError("UNSUPPORTED_RUNTIME", "Herald requires Node.js 12.21 or later (webOS TV 22+). No package was installed.");
    }
    return version;
  }

  async inspectRootedSetup() {
    if (this.mode !== "homebrew_root") throw createSshError(SSH_ERROR_CODES.ROOT_REQUIRED, "Root SSH required");
    const state = await this._checkedCommand(
      `${HOOK_CHECK}\nhook_digest\n${ELEVATION_CHECK}`, "Cannot verify the existing Homebrew setup.");
    const parts = state.split(/\r?\n/);
    const elevation = parts.pop();
    const startup = parts.length === 2 ? parts.pop() : "ready";
    const [digest] = parts;
    const bootWarning = startup === "missing"
      ? "Homebrew startup is missing. Open Homebrew Channel on the TV, then cold restart and check Herald."
      : startup === "failsafe" ? "Homebrew startup is in progress or in failsafe mode. Check Homebrew Channel before relying on automatic startup." : null;
    if (parts.length !== 1 || !digest || !["ready", "missing", "failsafe"].includes(startup) ||
        !["elevated", "standard"].includes(elevation)) {
      throw createSshError(SSH_ERROR_CODES.INSTALL_FAILED, "Could not verify the existing Herald boot hook.");
    }
    return { hook: HERALD_HOOKS.has(digest) ? digest : (digest === "absent" ? null : "custom"),
      elevated: elevation === "elevated", ...(bootWarning && { bootWarning }) };
  }

  async removeBootInitScript(digest) {
    if (this.mode !== "homebrew_root" || !HERALD_HOOKS.has(digest)) {
      throw createSshError(SSH_ERROR_CODES.ROOT_REQUIRED, "Refusing to remove an unverified boot hook.");
    }
    await this._checkedCommand(`${HOOK_CHECK}
test "$(hook_digest)" = ${digest} && "$hook" stop &&
test "$(hook_digest)" = ${digest} && rm -f -- "$hook"`,
      "Package removed. Could not safely stop and remove the Herald boot hook.", 25_000);
  }

  /**
   * Elevate Herald's bundled JS service using `webosbrew` `elevate-service`.
   * Fails closed with `ROOT_REQUIRED` outside `homebrew_root` mode.
   *
   * @param {{ serviceId?: string, timeoutMs?: number }} [options]
   */
  async elevateHeraldService({ serviceId = HERALD_SERVICE_ID, timeoutMs = 90_000 } = {}) {
    if (this.mode !== "homebrew_root") {
      throw createSshError(
        SSH_ERROR_CODES.ROOT_REQUIRED,
        "Service elevation requires homebrew_root SSH mode",
      );
    }
    validatePackageId(serviceId, "serviceId");

    const binQ = shellQuotePosix(WEBOSBREW_ELEVATE_BIN);
    const svcQ = shellQuotePosix(serviceId);
    const alternate = shellQuotePosix(WEBOSBREW_ELEVATE_BIN.replace("/developer/", "/cryptofs/"));
    const remoteCmd = `bin=${binQ}
if [ ! -e "$bin" ] && [ ! -L "$bin" ]; then bin=${alternate}; fi
if [ ! -x "$bin" ] || [ -L "$bin" ] || [ ! -f "$bin" ]; then printf 'elevate-service binary missing or not executable\\n' >&2; exit 127; fi
"$bin" ${svcQ}`;
    let result;
    try {
      result = await this._runSsh(remoteCmd, { timeoutMs });
    } catch (err) {
      if (err.code !== SSH_ERROR_CODES.CONNECTION_TIMEOUT || serviceId !== HERALD_SERVICE_ID ||
          !(await this.inspectRootedSetup()).elevated) throw err;
      return { ok: true, serviceId, verifiedAfterTimeout: true, stdout: "", stderr: "" };
    }
    if (result.exitCode !== 0) {
      const sshFailure = classifySshStderr(result.stderr);
      if (sshFailure) {
        throw createSshError(sshFailure.code, sshFailure.message, {
          stderr: result.stderr,
          exitCode: result.exitCode,
        });
      }
      const cleanStderr = stripBenignSshWarnings(result.stderr);
      throw createSshError(
        SSH_ERROR_CODES.INSTALL_FAILED,
        `elevate-service failed (exit ${String(result.exitCode)}): ${cleanStderr || result.stdout.trim()}`,
        { stdout: result.stdout, stderr: result.stderr, exitCode: result.exitCode },
      );
    }

    if (serviceId === HERALD_SERVICE_ID && !(await this.inspectRootedSetup()).elevated) {
      throw createSshError(SSH_ERROR_CODES.INSTALL_FAILED,
        "Homebrew returned without configuring the Herald service launcher. Verify the overlay IPK and Homebrew version.");
    }
    return {
      ok: true,
      serviceId,
      stdout: result.stdout.trim(),
      stderr: result.stderr.trim(),
    };
  }

  /**
   * Install `/var/lib/webosbrew/init.d/herald-receiver`, mark executable `0755`,
   * run `restart`, and verify `status` exits 0 with `"running"`.
   * Fails closed with `ROOT_REQUIRED` outside `homebrew_root` mode.
   *
   * A same-version automatic refresh may only replace a known old script,
   * without stopping the receiver or changing the TV's elevation.
   */
  async installBootInitScript({
    scriptContent = INITD_HERALD_RECEIVER_SCRIPT,
    expectedHook = undefined,
    stageOnly = false,
    beforeReplace = null,
    timeoutMs = 45_000,
  } = {}) {
    if (this.mode !== "homebrew_root") {
      throw createSshError(
        SSH_ERROR_CODES.ROOT_REQUIRED,
        "Installing webosbrew init.d boot script requires homebrew_root SSH mode",
      );
    }
    if (
      typeof scriptContent !== "string" ||
      scriptContent.length === 0 ||
      scriptContent.includes("\0") ||
      scriptContent.includes("\r")
    ) {
      throw createSshError(
        SSH_ERROR_CODES.INVALID_ARGUMENT,
        "scriptContent must be a non-empty LF-only POSIX shell script",
      );
    }

    if (stageOnly && (!isPreviousHeraldHook(expectedHook) || scriptContent !== INITD_HERALD_RECEIVER_SCRIPT ||
        typeof beforeReplace !== "function")) {
      throw createSshError(SSH_ERROR_CODES.INVALID_ARGUMENT, "Staging requires a verified previous boot script and update consent.");
    }
    const { hook, bootWarning } = await this.inspectRootedSetup();
    if (hook === "custom" || (expectedHook !== undefined && hook !== expectedHook)) {
      throw createSshError(SSH_ERROR_CODES.INSTALL_FAILED, "Existing boot script is modified or has changed. It was left untouched.");
    }
    const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), "herald-initd-"));
    fs.chmodSync(tmpDir, 0o700);
    const localScriptPath = path.join(tmpDir, "herald-receiver");
    const pending = `${path.posix.dirname(WEBOSBREW_INITD_PATH)}/.herald-receiver.tmp-${crypto.randomBytes(12).toString("hex")}`;

    try {
      fs.writeFileSync(localScriptPath, scriptContent, { encoding: "utf8", mode: 0o600 });

      const remoteDir = path.posix.dirname(WEBOSBREW_INITD_PATH);
      const remoteFilename = path.posix.basename(pending);

      await this.uploadFile(localScriptPath, remoteDir, remoteFilename, {
        timeoutMs: Math.min(timeoutMs, 20_000),
      });

      const initdQ = shellQuotePosix(WEBOSBREW_INITD_PATH);
      const digest = crypto.createHash("sha256").update(scriptContent).digest("hex");
      if (stageOnly) await beforeReplace();
      const restartRes = await this._runSsh(`${HOOK_CHECK}
mode=755
if [ -f "$hook" ]; then mode="$(stat -c %a "$hook")" || exit 1; fi
case "$mode" in 700|750|755) ;; *) exit 1 ;; esac
test "$(hook_digest)" = ${hook || "absent"} &&
test ! -L ${pending} && test "$(sha256sum ${pending} | awk '{print $1}')" = ${digest} &&
chmod "$mode" ${pending} && mv -f ${pending} ${initdQ} && ${stageOnly ? 'test "$(hook_digest)" = ' + digest : initdQ + " restart"}`, {
        timeoutMs,
      });
      if (stageOnly && restartRes.exitCode === 0) {
        return { ok: true, staged: true, remotePath: WEBOSBREW_INITD_PATH, message: bootWarning };
      }
      if (!stageOnly && restartRes.exitCode === 4 && restartRes.stderr.includes("startup deferred until reboot")) {
        return { ok: false, deferred: true, remotePath: WEBOSBREW_INITD_PATH,
          message: "Boot hook installed. An existing listener was left running. Reboot the TV and check the receiver." };
      }
      if (restartRes.exitCode !== 0) {
        const sshFailure = classifySshStderr(restartRes.stderr);
        if (sshFailure) {
          throw createSshError(sshFailure.code, sshFailure.message, {
            stderr: restartRes.stderr,
            exitCode: restartRes.exitCode,
          });
        }
        if (stageOnly) {
          throw createSshError(SSH_ERROR_CODES.INSTALL_FAILED, "Could not verify boot script replacement. Check the existing hook.");
        }
        const cleanRestartStderr = stripBenignSshWarnings(restartRes.stderr);
        throw createSshError(
          SSH_ERROR_CODES.INSTALL_FAILED,
          `init.d restart failed (exit ${String(restartRes.exitCode)}): ${cleanRestartStderr || restartRes.stdout.trim()}`,
          { stdout: restartRes.stdout, stderr: restartRes.stderr, exitCode: restartRes.exitCode },
        );
      }

      const statusRes = await this._runSsh(`${initdQ} status`, {
        timeoutMs: Math.min(timeoutMs, 10_000),
      });
      if (statusRes.exitCode !== 0 || !/^herald-receiver: running \((?:pid [1-9]\d*|Luna)\)$/.test(statusRes.stdout.trim())) {
        const sshFailure = classifySshStderr(statusRes.stderr);
        if (sshFailure) {
          throw createSshError(sshFailure.code, sshFailure.message, {
            stderr: statusRes.stderr,
            exitCode: statusRes.exitCode,
          });
        }
        const cleanStatusStderr = stripBenignSshWarnings(statusRes.stderr);
        throw createSshError(
          SSH_ERROR_CODES.INSTALL_FAILED,
          `init.d status check did not report running (exit ${String(statusRes.exitCode)}): ${statusRes.stdout.trim() || cleanStatusStderr}`,
          { stdout: statusRes.stdout, stderr: statusRes.stderr, exitCode: statusRes.exitCode },
        );
      }

      return {
        ok: true,
        remotePath: WEBOSBREW_INITD_PATH,
        statusOutput: statusRes.stdout.trim(),
        ...(bootWarning && { message: bootWarning, bootUnverified: true }),
      };
    } finally {
      fs.rmSync(tmpDir, { recursive: true, force: true });
      await this._cleanupRemoteFile(pending, 10_000);
    }
  }
}
