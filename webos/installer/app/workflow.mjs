/**
 * High-level orchestration workflows for the Herald LG webOS installer.
 *
 * Coordinates LAN discovery, Developer Mode key retrieval & session renewal,
 * rooted webosbrew enrollment/elevation/init.d persistence, SHA-256 verified
 * GitHub Release / local `.ipk` inspection, OpenSSH/SFTP installation, and
 * post-install Herald `:7979/v1/info` pairing verification.
 *
 * Pure Node.js (>= 20) ESM using only built-in modules; zero third-party deps.
 */

import crypto from "node:crypto";
import fs from "node:fs";
import net from "node:net";
import os from "node:os";
import path from "node:path";

import {
  TV_ID_REGEX,
  TvProfileStore,
  decryptWebosRsaPem,
  fetchWebosRsaPem,
  validatePassphrase,
  validateTvId,
} from "../devmode/key_store.mjs";
import {
  DevModeRenewalScheduler,
  DevModeSessionClient,
} from "../devmode/session_renewer.mjs";
import {
  TV_READINESS_STATES,
  probeHeraldReceiver,
  probeTvHost,
  scanNetwork,
} from "../discovery/tv_discovery.mjs";
import {
  HERALD_APP_ID,
  HERALD_SERVICE_ID,
} from "../transport/homebrew_scripts.mjs";
import { inspectIpkFile } from "../transport/ipk_inspector.mjs";
import { generateRootKey, importRootKey } from "../transport/root_key.mjs";
import {
  DEFAULT_RELEASE_REPO,
  HeraldWebosReleaseClient,
} from "../transport/release_client.mjs";
import {
  WebosSshTransport,
  shellQuotePosix,
  stripBenignSshWarnings,
} from "../transport/ssh_transport.mjs";

const HOSTNAME_REGEX = /^[A-Za-z0-9][A-Za-z0-9.-]{0,252}$/;
const SHA256_HEX_REGEX = /^[0-9a-f]{64}$/i;
const REMOTE_DATA_DIR_REGEX = /^\/(?:[A-Za-z0-9._/-]{1,240}\/\.herald-webos|media\/internal\/co\.tbrkr\.herald)$/;
const DEFAULT_BOOTSTRAP_TTL_SECONDS = 600;
const MIN_BOOTSTRAP_TTL_SECONDS = 30;
const MAX_BOOTSTRAP_TTL_SECONDS = 600;
const MAX_BOOTSTRAP_MANIFEST_BYTES = 1024;

function createWorkflowError(code, message, extra = {}) {
  const err = new Error(message);
  err.code = code;
  Object.assign(err, extra);
  return err;
}

function sleep(ms) {
  return new Promise((resolve) => setTimeout(resolve, ms));
}

function validateHostInput(host) {
  if (typeof host !== "string") {
    throw createWorkflowError("INVALID_HOST", "TV host must be a non-empty string");
  }
  const trimmed = host.trim();
  if (trimmed.length === 0 || trimmed.startsWith("-") || /[\0\r\n\s]/.test(trimmed)) {
    throw createWorkflowError("INVALID_HOST", "TV host contains disallowed syntax");
  }
  if (net.isIP(trimmed) !== 0) {
    return trimmed;
  }
  if (HOSTNAME_REGEX.test(trimmed) && !trimmed.includes("..")) {
    return trimmed;
  }
  throw createWorkflowError("INVALID_HOST", `Invalid TV host "${trimmed}"`);
}

function validatePortInput(port, label = "port") {
  if (!Number.isInteger(port) || port < 1 || port > 65_535) {
    throw createWorkflowError(
      "INVALID_PORT",
      `Invalid ${label}: expected integer between 1 and 65535`,
    );
  }
  return port;
}

function receiverPort(value) {
  if (value == null) return undefined;
  if (validatePortInput(value, "heraldPort") < 1024) {
    throw createWorkflowError("INVALID_PORT", "Herald port must be between 1024 and 65535.");
  }
  return value;
}

function deriveTvIdFromHost(host) {
  const sanitized = String(host || "")
    .trim()
    .toLowerCase()
    .replace(/[^a-z0-9_-]+/g, "-")
    .replace(/-+/g, "-")
    .replace(/^-+|-+$/g, "");
  const rawId = `tv-${sanitized || "webos"}`.slice(0, 48).replace(/-+$/, "");
  return validateTvId(rawId);
}

function extractMappedIpv4FromCanonicalIpv6(ipv6) {
  const lower = ipv6.toLowerCase();
  // WHATWG URL normalizes ::ffff:a.b.c.d into ::ffff:xxxx:yyyy
  const hexMatch = /^::ffff:([0-9a-f]{1,4}):([0-9a-f]{1,4})$/.exec(lower);
  if (hexMatch) {
    const hi = Number.parseInt(hexMatch[1], 16);
    const lo = Number.parseInt(hexMatch[2], 16);
    return `${(hi >> 8) & 0xff}.${hi & 0xff}.${(lo >> 8) & 0xff}.${lo & 0xff}`;
  }
  const dottedMatch = /^::ffff:(\d+\.\d+\.\d+\.\d+)$/.exec(lower);
  if (dottedMatch && net.isIPv4(dottedMatch[1])) {
    return dottedMatch[1];
  }
  return null;
}

function canonicalizeHost(host) {
  let raw = String(host || "").trim().toLowerCase();
  if (raw.startsWith("[") && raw.endsWith("]")) {
    raw = raw.slice(1, -1);
  }
  const zoneIdx = raw.indexOf("%");
  if (zoneIdx >= 0 && raw.includes(":")) {
    raw = raw.slice(0, zoneIdx);
  }

  let canonicalHost = raw.replace(/\.$/, "");

  if (canonicalHost === "localhost" || canonicalHost === "::1") {
    canonicalHost = "127.0.0.1";
  } else if (canonicalHost.includes(":")) {
    try {
      const parsed = new URL(`http://[${canonicalHost}]/`);
      let v6 = parsed.hostname.toLowerCase();
      if (v6.startsWith("[") && v6.endsWith("]")) {
        v6 = v6.slice(1, -1);
      }
      if (v6 === "::1") {
        canonicalHost = "127.0.0.1";
      } else {
        const mappedV4 = extractMappedIpv4FromCanonicalIpv6(v6);
        canonicalHost = mappedV4 || v6;
      }
    } catch {
      // Leave raw trimmed IPv6 when URL parsing cannot normalize.
    }
  } else {
    try {
      const parsed = new URL(`http://${canonicalHost}/`);
      const parsedHost = parsed.hostname.toLowerCase().replace(/\.$/, "");
      canonicalHost = parsedHost === "localhost" ? "127.0.0.1" : parsedHost;
    } catch {
      // Fall back to sanitized string.
    }
  }
  return canonicalHost;
}

/**
 * Normalize loopback aliases (`localhost`, `::1`, `::ffff:127.0.0.1`, shorthand `127.1`)
 * and IPv4-mapped IPv6 addresses (`::ffff:a.b.c.d`) into a single canonical
 * `<host>:<port>` lock key so overlapping jobs targeting the same TV collide cleanly.
 *
 * @param {string} host
 * @param {number} port
 * @returns {string}
 */
export function canonicalizeTvLockKey(host, port) {
  if (typeof host !== "string" || host.trim().length === 0) {
    throw createWorkflowError("INVALID_HOST", "host must be a non-empty string");
  }
  const portNum = Number.isInteger(port) ? port : Number.parseInt(String(port), 10);
  validatePortInput(portNum, "port");

  const canonicalHost = canonicalizeHost(host);
  if (canonicalHost.includes(":")) {
    return `[${canonicalHost}]:${portNum}`;
  }
  return `${canonicalHost}:${portNum}`;
}

function sha256FileSync(filePath) {
  const hash = crypto.createHash("sha256");
  const fd = fs.openSync(filePath, "r");
  const chunk = Buffer.allocUnsafe(65_536);
  try {
    for (;;) {
      const bytesRead = fs.readSync(fd, chunk, 0, chunk.length, null);
      if (bytesRead === 0) {
        break;
      }
      hash.update(chunk.subarray(0, bytesRead));
    }
  } finally {
    fs.closeSync(fd);
  }
  return hash.digest("hex").toLowerCase();
}

function validateAndNormalizeSha256(expectedSha256) {
  if (typeof expectedSha256 !== "string" || !SHA256_HEX_REGEX.test(expectedSha256.trim())) {
    throw createWorkflowError(
      "INVALID_SHA256",
      "Expected SHA-256 must be a valid 64-character hexadecimal string",
    );
  }
  return expectedSha256.trim().toLowerCase();
}

export function validateBootstrapOptions({
  bootstrap = false,
  bootstrapClient = null,
  bootstrapTtlSeconds = DEFAULT_BOOTSTRAP_TTL_SECONDS,
} = {}) {
  if (typeof bootstrap !== "boolean") {
    throw createWorkflowError("INVALID_ARGUMENT", "bootstrap must be a boolean");
  }
  if (
    !Number.isInteger(bootstrapTtlSeconds) ||
    bootstrapTtlSeconds < MIN_BOOTSTRAP_TTL_SECONDS ||
    bootstrapTtlSeconds > MAX_BOOTSTRAP_TTL_SECONDS
  ) {
    throw createWorkflowError(
      "INVALID_ARGUMENT",
      `bootstrapTtlSeconds must be an integer between ${MIN_BOOTSTRAP_TTL_SECONDS} and ${MAX_BOOTSTRAP_TTL_SECONDS}`,
    );
  }
  let normalizedClient = null;
  if (bootstrapClient !== null && bootstrapClient !== undefined) {
    if (typeof bootstrapClient !== "string") {
      throw createWorkflowError("INVALID_ARGUMENT", "bootstrapClient must be a string");
    }
    const trimmed = bootstrapClient.trim();
    const codePointLen = [...trimmed].length;
    if (trimmed.length === 0 || codePointLen > 64) {
      throw createWorkflowError(
        "INVALID_ARGUMENT",
        "bootstrapClient must be between 1 and 64 Unicode code points",
      );
    }
    normalizedClient = trimmed;
  }
  return {
    bootstrap,
    bootstrapClient: normalizedClient,
    bootstrapTtlSeconds,
  };
}

function createBootstrapPayload({
  client = null,
  ttlSeconds = DEFAULT_BOOTSTRAP_TTL_SECONDS,
  nowSeconds = Math.floor(Date.now() / 1000),
} = {}) {
  const secret = `hb_${crypto.randomBytes(32).toString("base64url")}`;
  const nonce = crypto.randomBytes(16).toString("hex");
  const hash = crypto
    .createHash("sha256")
    .update(Buffer.from(`bootstrap\0${secret}`, "utf8"))
    .digest("hex")
    .toLowerCase();
  const manifest = {
    v: 1,
    hash,
    nonce,
    issued_at: nowSeconds,
    expires_at: nowSeconds + ttlSeconds,
  };
  if (client !== null) {
    manifest.client = client;
  }
  const manifestJson = `${JSON.stringify(manifest)}\n`;
  if (Buffer.byteLength(manifestJson, "utf8") > MAX_BOOTSTRAP_MANIFEST_BYTES) {
    throw createWorkflowError(
      "INVALID_ARGUMENT",
      `bootstrap.json exceeds ${MAX_BOOTSTRAP_MANIFEST_BYTES}-byte limit`,
    );
  }
  return {
    secret,
    hash,
    nonce,
    ttlSeconds,
    client,
    manifest,
    manifestJson,
  };
}

function redactSecretsFromMessage(message, secrets = []) {
  let out = String(message || "Unexpected error");
  for (const secret of secrets) {
    if (typeof secret === "string" && secret.length > 0) {
      out = out.split(secret).join("[REDACTED]");
      const encoded = encodeURIComponent(secret);
      if (encoded !== secret) {
        out = out.split(encoded).join("[REDACTED]");
      }
    }
  }
  out = out.replace(/\bh[bi]_[A-Za-z0-9_-]{43}\b/g, "[REDACTED]");
  out = out.replace(/sessionToken=[^&\s'"]+/gi, "sessionToken=[REDACTED]");
  out = out.replace(/-----BEGIN [A-Z0-9 ]+-----[\s\S]*?-----END [A-Z0-9 ]+-----/g, "[REDACTED PEM]");
  return out;
}

/**
 * Summarize three separate facts after an install or status check, so a finished install is never
 * mistaken for ongoing Developer Mode upkeep:
 * - `installed`: Herald is present on the TV (the install completed, or the receiver answered on :7979).
 * - `autoRenewalActive`: LG's Developer Mode timer is renewed only while this process keeps the renewal
 *   scheduler running (the Web Wizard `serve` or the Home Assistant add-on) for a TV with an enrolled
 *   Developer Mode session. A one-shot CLI command exits without renewing anything in the background.
 * - `bootPersistenceEnabled`: the rooted `webosbrew` init.d script that starts Herald at boot. It is an
 *   explicit rooted-TV opt-in and off by default; `null` means a rooted TV was not checked over SSH.
 *
 * @param {{
 *   installed?: boolean,
 *   installedDetail?: string|null,
 *   mode?: string|null,
 *   hasSessionToken?: boolean,
 *   renewalRunning?: boolean,
 *   renewalIntervalHours?: number|null,
 *   bootPersistenceEnabled?: boolean|null,
 * }} [state]
 * @returns {{ installed: boolean, autoRenewalActive: boolean, bootPersistenceEnabled: boolean|null, statusLines: string[] }}
 */
export function summarizeInstallerState({
  installed = false,
  installedDetail = null,
  mode = null,
  hasSessionToken = false,
  renewalRunning = false,
  renewalIntervalHours = null,
  bootPersistenceEnabled = false,
} = {}) {
  const isInstalled = installed === true;
  const autoRenewalActive = mode === "devmode" && hasSessionToken === true && renewalRunning === true;
  const bootPersistence = bootPersistenceEnabled === null ? null : bootPersistenceEnabled === true;

  let renewalText;
  if (autoRenewalActive) {
    const hours = Number.isFinite(renewalIntervalHours) && renewalIntervalHours > 0 ? renewalIntervalHours : 24;
    renewalText = `active (every ${hours} h while this Web Wizard or the Home Assistant add-on keeps running)`;
  } else if (mode === "homebrew_root") {
    renewalText = "not needed (rooted Homebrew Channel TVs do not use the Developer Mode timer)";
  } else if (mode !== "devmode" || hasSessionToken !== true) {
    renewalText = "inactive (no enrolled Developer Mode session; pair the TV's Developer Mode key first)";
  } else {
    renewalText =
      "inactive (this one-shot command does not renew; keep `serve` or the Home Assistant add-on running, or schedule `renew-devmode --all`)";
  }

  let bootText;
  if (bootPersistence === true) {
    bootText = "on (rooted webosbrew init.d starts Herald at boot)";
  } else if (bootPersistence === null) {
    bootText = "not checked (rooted webOS opt-in, off by default; `elevate` turns it on)";
  } else if (mode === "homebrew_root") {
    bootText = "off (rooted webOS opt-in; run `elevate` or install with --install-initd)";
  } else {
    bootText = "off (rooted webOS opt-in only)";
  }

  const detail = typeof installedDetail === "string" && installedDetail.length > 0 ? ` (${installedDetail})` : "";
  return {
    installed: isInstalled,
    autoRenewalActive,
    bootPersistenceEnabled: bootPersistence,
    statusLines: [
      `Installed: ${isInstalled ? "yes" : "not detected"}${detail}`,
      `Automatic DevMode renewal: ${renewalText}`,
      `Boot persistence: ${bootText}`,
    ],
  };
}

export class InstallerWorkflow {
  /**
   * @param {{
   *   dataDir?: string,
   *   store?: TvProfileStore,
   *   sessionClient?: DevModeSessionClient,
   *   scheduler?: DevModeRenewalScheduler,
   *   releaseClient?: HeraldWebosReleaseClient,
   *   transportFactory?: (opts: Record<string, any>) => WebosSshTransport,
   *   probeTvHostFn?: typeof probeTvHost,
   *   scanNetworkFn?: typeof scanNetwork,
   *   probeHeraldReceiverFn?: typeof probeHeraldReceiver,
   *   fetchWebosRsaPemFn?: typeof fetchWebosRsaPem,
   *   decryptWebosRsaPemFn?: typeof decryptWebosRsaPem,
   *   defaultRepo?: string,
   *   probeOptions?: Record<string, any>,
   *   heraldProbeRetryAttempts?: number,
   *   heraldProbeRetryDelayMs?: number,
   *   heraldProbeMaxTotalMs?: number,
   * }} [options]
   */
  constructor({
    dataDir = null,
    store = null,
    sessionClient = null,
    scheduler = null,
    releaseClient = null,
    transportFactory = null,
    probeTvHostFn = probeTvHost,
    scanNetworkFn = scanNetwork,
    probeHeraldReceiverFn = probeHeraldReceiver,
    fetchWebosRsaPemFn = fetchWebosRsaPem,
    decryptWebosRsaPemFn = decryptWebosRsaPem,
    defaultRepo = DEFAULT_RELEASE_REPO,
    probeOptions = {},
    heraldProbeRetryAttempts = 11,
    heraldProbeRetryDelayMs = 1500,
    heraldProbeMaxTotalMs = 15000,
  } = {}) {
    if (!store && !dataDir) {
      throw createWorkflowError(
        "INVALID_ARGUMENT",
        "InstallerWorkflow requires either store or dataDir",
      );
    }

    this.store = store || new TvProfileStore(dataDir);
    this.dataDir = this.store.dataDir;
    this.sessionClient = sessionClient || new DevModeSessionClient();
    this.scheduler =
      scheduler ||
      new DevModeRenewalScheduler({
        store: this.store,
        client: this.sessionClient,
      });
    this.releaseClient = releaseClient || new HeraldWebosReleaseClient();
    this.transportFactory =
      typeof transportFactory === "function"
        ? transportFactory
        : (opts) => new WebosSshTransport(opts);
    this.probeTvHostFn = probeTvHostFn;
    this.scanNetworkFn = scanNetworkFn;
    this.probeHeraldReceiverFn = probeHeraldReceiverFn;
    this.fetchWebosRsaPemFn = fetchWebosRsaPemFn;
    this.decryptWebosRsaPemFn = decryptWebosRsaPemFn;
    this.defaultRepo = defaultRepo || DEFAULT_RELEASE_REPO;
    this.probeOptions = probeOptions && typeof probeOptions === "object" ? { ...probeOptions } : {};
    this.heraldProbeRetryAttempts = Math.max(1, Math.min(20, Math.floor(heraldProbeRetryAttempts)));
    this.heraldProbeRetryDelayMs = Math.max(0, Math.min(5000, Math.floor(heraldProbeRetryDelayMs)));
    this.heraldProbeMaxTotalMs = Math.max(250, Math.min(30_000, Math.floor(heraldProbeMaxTotalMs)));

    this.activeTvLocks = new Set();
  }

  _profileForHost(host, mode, port) {
    const canonical = canonicalizeHost(host);
    const matches = this.store.listTvs().filter(p => p.host && canonicalizeHost(p.host) === canonical &&
      (!mode || p.mode === mode));
    if (matches.length < 2) return matches[0] || null;
    const exact = matches.filter(p => port != null && p.sshPort === port);
    if (exact.length === 1) return exact[0];
    throw createWorkflowError("INVALID_KEY_TARGET", "Multiple profiles share this host. Select a saved TV ID.");
  }

  _enrollmentId(tvId, host, mode, port) {
    if (tvId) return validateTvId(tvId);
    const saved = this._profileForHost(host, mode, port);
    if (saved) return saved.id;
    const id = deriveTvIdFromHost(host);
    const existing = this.store.getTv(id);
    if (!existing) return id;
    // Keep the old profile, credentials and host pin when changing modes.
    const suffix = mode === "devmode" ? "-dev" : "-root";
    const nextId = id.slice(0, 48 - suffix.length) + suffix;
    if (this.store.getTv(nextId)) {
      throw createWorkflowError("INVALID_KEY_TARGET", "Choose a distinct TV ID for this host.");
    }
    return nextId;
  }

  _findSavedTv(tv, mode = null, sshPort = null) {
    if (typeof tv !== "string" || tv.trim().length === 0) {
      return null;
    }
    const trimmed = tv.trim();
    if (TV_ID_REGEX.test(trimmed)) {
      const byId = this.store.getTv(trimmed);
      if (byId) {
        return byId;
      }
    }
    return this._profileForHost(trimmed, mode, sshPort);
  }

  /**
   * Resolve target connection details synchronously so locks and errors can be
   * checked before scheduling async background work.
   */
  resolveTvTarget({ tv, mode = null, sshPort = null } = {}) {
    if (typeof tv !== "string" || tv.trim().length === 0) {
      throw createWorkflowError("INVALID_ARGUMENT", "TV identifier or host is required");
    }

    const saved = this._findSavedTv(tv, mode, sshPort);
    const resolvedMode = mode || saved?.mode || "devmode";
    if (resolvedMode !== "devmode" && resolvedMode !== "homebrew_root") {
      throw createWorkflowError(
        "INVALID_ARGUMENT",
        `Invalid mode "${String(resolvedMode)}" (expected "devmode" or "homebrew_root")`,
      );
    }

    const host = validateHostInput(saved ? saved.host : tv);
    const sameModeAsSaved = Boolean(saved && saved.mode === resolvedMode);

    let resolvedPort;
    if (sshPort !== null && sshPort !== undefined) {
      resolvedPort = validatePortInput(sshPort, "sshPort");
    } else if (sameModeAsSaved && Number.isInteger(saved.sshPort)) {
      resolvedPort = saved.sshPort;
    } else {
      resolvedPort = resolvedMode === "homebrew_root" ? 22 : 9922;
    }

    const resolvedUser =
      resolvedMode === "homebrew_root"
        ? (sameModeAsSaved && saved.sshUser ? saved.sshUser : "root")
        : "prisoner";

    const tvId = saved ? saved.id : deriveTvIdFromHost(host);
    if (resolvedMode === "homebrew_root" && (saved ? !sameModeAsSaved : this.store.getTv(tvId))) {
      throw createWorkflowError("INVALID_KEY_TARGET", "Select or enroll a rooted profile for this TV.");
    }
    const authMode =
      resolvedMode === "devmode"
        ? "key"
        : (sameModeAsSaved && saved.authMode ? saved.authMode : "root_none");

    let keyPath = null;
    if (authMode === "key") {
      if (resolvedMode === "homebrew_root" && saved.sshPort !== resolvedPort) {
        throw createWorkflowError("INVALID_KEY_TARGET", "Use the SSH port enrolled for this rooted TV.");
      }
      keyPath = sameModeAsSaved ? this.store.getKeyPath(saved.id) : null;
      if (!keyPath) {
        throw createWorkflowError(
          "NO_STORED_KEY",
          resolvedMode === "devmode"
            ? `No paired Developer Mode SSH key found for "${tv}". Pair the TV's 6-character DevMode passphrase first.`
            : `No SSH private key stored for "${tv}".`,
        );
      }
    }

    const lockKey = canonicalizeTvLockKey(host, resolvedPort);
    return {
      saved,
      tvId,
      host,
      mode: resolvedMode,
      sshPort: resolvedPort,
      heraldPort: receiverPort(saved?.heraldPort),
      sshUser: resolvedUser,
      authMode,
      keyPath,
      lockKey,
    };
  }

  isTvLocked(host, sshPort) {
    const lockKey = canonicalizeTvLockKey(host, sshPort);
    return this.activeTvLocks.has(lockKey);
  }

  _acquireLockOrThrow(lockKey, host) {
    if (this.activeTvLocks.has(lockKey)) {
      throw createWorkflowError(
        "TV_JOB_CONFLICT",
        `Another operation is already in progress for TV ${host}`,
        { lockKey },
      );
    }
    this.activeTvLocks.add(lockKey);
  }

  _createTransport(target) {
    const knownHostsPath = this.store.getKnownHostsPath(target.tvId);
    return this.transportFactory({
      mode: target.mode,
      host: target.host,
      port: target.sshPort,
      user: target.sshUser,
      keyPath: target.keyPath,
      knownHostsPath,
      authMode: target.authMode,
    });
  }

  /**
   * Whether the DevMode renewal scheduler runs in this process (Web Wizard / add-on daemon).
   * A one-shot CLI command never starts it.
   */
  _renewalSchedulerState() {
    const scheduler = this.scheduler;
    if (!scheduler || typeof scheduler.getHealthSummary !== "function") {
      return { running: false, intervalHours: null };
    }
    try {
      const health = scheduler.getHealthSummary();
      return {
        running: health?.running === true,
        intervalHours: typeof health?.intervalHours === "number" ? health.intervalHours : null,
      };
    } catch {
      return { running: false, intervalHours: null };
    }
  }

  listSavedTvs() {
    return this.store.listTvs().map((profile) => ({
      ...profile,
      devMode: this.store.getPublicDevModeStatus(profile.id),
    }));
  }

  async scan({ timeoutMs = 4000, ...extra } = {}) {
    const storedProfiles = this.store.listTvs();
    const scanResult = await this.scanNetworkFn({
      timeoutMs,
      storedProfiles,
      probeOptions: this.probeOptions,
      ...extra,
    });

    const tvs = (scanResult.tvs || []).map((entry) => {
      const matches = storedProfiles.filter(p => p.host === entry.host);
      const profile = matches.length === 1 ? matches[0] : null;
      return {
        ...entry,
        tvId: profile ? profile.id : null,
        profile: profile || null,
        devMode: profile ? this.store.getPublicDevModeStatus(profile.id) : null,
      };
    });

    return {
      ...scanResult,
      tvs,
      savedTvs: this.listSavedTvs(),
    };
  }

  async status({ tv, ...probeOverrides } = {}) {
    if (typeof tv !== "string" || tv.trim().length === 0) {
      throw createWorkflowError("INVALID_ARGUMENT", "TV identifier or host is required");
    }

    const saved = this._findSavedTv(tv);
    const host = validateHostInput(saved ? saved.host : tv);
    const probe = await this.probeTvHostFn(host, {
      ...this.probeOptions,
      heraldPort: receiverPort(saved?.heraldPort) ?? this.probeOptions.heraldPort,
      ...probeOverrides,
      storedProfile: saved || null,
    });

    let profile = saved;
    if (saved) {
      profile = await this.store.upsertTv(saved.id, {
        lastProbeUtc: probe.probedAtUtc,
      });
    }

    const devMode = profile ? this.store.getPublicDevModeStatus(profile.id) : null;
    const port = probe.heraldPort ?? probe.herald?.port ?? saved?.heraldPort ?? 7979;
    const heraldAnswered = probe.readinessState === TV_READINESS_STATES.HERALD_INSTALLED;
    const rooted =
      profile?.mode === "homebrew_root" || probe.transportState === TV_READINESS_STATES.HOMEBREW_ROOT_READY;
    const renewal = this._renewalSchedulerState();
    const summary = summarizeInstallerState({
      installed: heraldAnswered,
      installedDetail: heraldAnswered
        ? `Herald answered on :${port}`
        : `Herald did not answer on :${port}. It may be installed but stopped.`,
      mode: profile?.mode ?? null,
      hasSessionToken: devMode?.hasSessionToken === true,
      renewalRunning: renewal.running,
      renewalIntervalHours: renewal.intervalHours,
      // Checking init.d needs root SSH, which a status probe never opens.
      bootPersistenceEnabled: rooted ? null : false,
    });

    return {
      ...probe,
      tvId: profile ? profile.id : null,
      profile: profile || null,
      devMode,
      ...summary,
    };
  }

  async pairKey({
    host,
    passphrase,
    tvId = null,
    name = null,
    heraldPort,
    keyServerPort = 9991,
    sshPort = 9922,
  } = {}) {
    const validHost = validateHostInput(host);
    validatePassphrase(passphrase);
    validatePortInput(keyServerPort, "keyServerPort");
    validatePortInput(sshPort, "sshPort");

    const resolvedTvId = this._enrollmentId(tvId, validHost, "devmode", sshPort);
    const existing = this.store.getTv(resolvedTvId);

    const encryptedPem = await this.fetchWebosRsaPemFn(validHost, { port: keyServerPort });
    const { pkcs8Pem, keyFingerprintSha256 } = this.decryptWebosRsaPemFn(encryptedPem, passphrase);

    const profile = await this.store.saveDecryptedKey(resolvedTvId, pkcs8Pem, keyFingerprintSha256, {
      name: (typeof name === "string" && name.trim()) || existing?.name || resolvedTvId,
      host: validHost,
      mode: "devmode",
      sshPort,
      sshUser: "prisoner",
      heraldPort: receiverPort(heraldPort),
      authMode: "key",
    });

    // Best-effort: read DevMode session token via SSH and inspect timer so 24 h auto-renewal starts immediately.
    let devMode = this.store.getPublicDevModeStatus(resolvedTvId);
    let tokenSynced = false;
    let tokenSyncWarning = null;
    try {
      const target = this.resolveTvTarget({ tv: resolvedTvId, mode: "devmode", sshPort });
      const transport = this._createTransport(target);
      const token = await transport.readDevModeSessionToken();
      await this.store.saveDevModeSession(resolvedTvId, { sessionToken: token });
      tokenSynced = true;
      const check = await this.sessionClient.checkSession(token);
      devMode = await this.store.saveDevModeSession(resolvedTvId, {
        remainTimeText: check.remainTimeText,
        remainSeconds: check.remainSeconds,
        lastCheckedUtc: check.checkedUtc,
        lastStatus: check.ok ? "ok" : "error",
        lastError: check.ok
          ? null
          : (check.errorMsg || `DevMode session check failed (code ${check.errorCode ?? "unknown"})`),
      });
    } catch (err) {
      tokenSyncWarning = redactSecretsFromMessage(
        err?.message || "Paired SSH key, but could not sync DevMode session token yet",
        [passphrase, encryptedPem, pkcs8Pem],
      );
    }

    return {
      ok: true,
      tvId: resolvedTvId,
      profile,
      keyFingerprintSha256,
      tokenSynced,
      tokenSyncWarning,
      devMode,
    };
  }

  async enrollRootedTv({
    host,
    tvId = null,
    name = null,
    sshPort,
    heraldPort,
    authMode = "root_none",
    keyPath = null,
    privateKey = null,
  } = {}) {
    const validHost = validateHostInput(host);
    if (!["root_none", "key", "generate"].includes(authMode)) {
      throw createWorkflowError("INVALID_ARGUMENT", "Expected root_none, generate or key authentication");
    }

    const resolvedTvId = this._enrollmentId(tvId, validHost, "homebrew_root", sshPort);
    const existing = this.store.getTv(resolvedTvId);

    if (authMode !== "key" && (privateKey !== null || keyPath !== null)) {
      throw createWorkflowError("INVALID_ARGUMENT", "SSH key supplied without key authentication");
    }
    const port = sshPort ?? (existing?.mode === "homebrew_root" ? existing.sshPort : null) ?? 22;
    validatePortInput(port, "sshPort");
    const lock = canonicalizeTvLockKey(validHost, port);
    this._acquireLockOrThrow(lock, validHost);
    try {
      const fields = {
        name: (typeof name === "string" && name.trim()) || existing?.name || resolvedTvId,
        host: validHost,
        mode: "homebrew_root",
        sshPort: port,
        sshUser: "root",
        heraldPort: receiverPort(heraldPort),
        authMode: authMode === "generate" ? "key" : authMode,
      };
      let key;
      if (authMode === "generate") key = await generateRootKey();
      if (authMode === "key") key = await importRootKey({ keyPath, privateKey });
      const profile = key
        ? await this.store.saveDecryptedKey(resolvedTvId, key.text, key.fingerprint, fields, { createOnly: authMode === "generate" })
        : await this.store.upsertTv(resolvedTvId, fields);
      return {
        ok: true,
        tvId: resolvedTvId,
        profile,
        ...(key?.publicKey && { publicKey: key.publicKey }),
        devMode: this.store.getPublicDevModeStatus(resolvedTvId),
      };
    } finally {
      this.activeTvLocks.delete(lock);
    }
  }

  async testRootSsh({ tv } = {}) {
    const target = this.resolveTvTarget({ tv });
    if (!target.saved || target.mode !== "homebrew_root") {
      throw createWorkflowError("ROOT_REQUIRED", "Save a rooted TV before testing SSH.");
    }
    this._acquireLockOrThrow(target.lockKey, target.host);
    try {
      const uid = await this._createTransport(target)._checkedCommand("id -u", "Cannot confirm root SSH access.");
      if (uid !== "0") throw createWorkflowError("ROOT_REQUIRED", "SSH connected without root access.");
      return { ok: true, tvId: target.tvId };
    } finally {
      this.activeTvLocks.delete(target.lockKey);
    }
  }

  async resetHostKey({ tv } = {}) {
    if (typeof tv !== "string" || tv.trim().length === 0) {
      throw createWorkflowError("INVALID_ARGUMENT", "TV identifier or host is required");
    }
    const saved = this._findSavedTv(tv);
    const tvId = saved ? saved.id : (TV_ID_REGEX.test(tv.trim()) ? tv.trim() : deriveTvIdFromHost(tv));
    const result = await this.store.resetKnownHosts(tvId);
    return {
      ok: true,
      tvId,
      ...result,
    };
  }

  async deleteTv({ tv } = {}) {
    if (typeof tv !== "string" || tv.trim().length === 0) {
      throw createWorkflowError("INVALID_ARGUMENT", "TV identifier or host is required");
    }
    const saved = this._findSavedTv(tv);
    const tvId = saved ? saved.id : validateTvId(tv.trim());
    const result = await this.store.deleteTv(tvId);
    return {
      ok: true,
      ...result,
    };
  }

  async renewDevMode({ tv, syncTokenFromTv = false } = {}) {
    if (typeof tv !== "string" || tv.trim().length === 0) {
      throw createWorkflowError("INVALID_ARGUMENT", "TV identifier or host is required");
    }
    const saved = this._findSavedTv(tv, "devmode");
    if (!saved) {
      throw createWorkflowError("TV_NOT_FOUND", `No saved TV profile found for "${tv}"`);
    }

    const currentStatus = this.store.getPublicDevModeStatus(saved.id);
    if (syncTokenFromTv || !currentStatus.hasSessionToken) {
      const target = this.resolveTvTarget({ tv: saved.id, mode: "devmode" });
      const transport = this._createTransport(target);
      const token = await transport.readDevModeSessionToken();
      await this.store.saveDevModeSession(saved.id, { sessionToken: token });
    }

    const status = await this.scheduler.renewTv(saved.id);
    return {
      ok: status.lastStatus === "ok",
      tvId: saved.id,
      host: saved.host,
      status,
    };
  }

  async _probeHeraldWithRetry(host, emit, expectedVersion, port) {
    const heraldPort = port ?? this.probeOptions.heraldPort ?? 7979;
    const deadlineMs = Date.now() + this.heraldProbeMaxTotalMs;
    let lastProbe = null;

    for (let attempt = 1; attempt <= this.heraldProbeRetryAttempts; attempt += 1) {
      const remainingMs = deadlineMs - Date.now();
      if (remainingMs <= 0) {
        break;
      }
      const perAttemptTimeout = Math.min(2500, Math.max(200, remainingMs));
      emit("herald_probe", `Probing Herald receiver on HTTPS :${heraldPort} (attempt ${attempt}/${this.heraldProbeRetryAttempts})`, {
        attempt,
        maxAttempts: this.heraldProbeRetryAttempts,
      });

      lastProbe = await this.probeHeraldReceiverFn(host, {
        port: heraldPort,
        timeoutMs: perAttemptTimeout,
      });
      if (lastProbe?.ok) {
        if (lastProbe.edition === "webos" && lastProbe.version === expectedVersion) return lastProbe;
        lastProbe = { ...lastProbe, ok: false, error: "UNEXPECTED_RECEIVER" };
      }

      if (attempt < this.heraldProbeRetryAttempts) {
        const waitMs = Math.min(this.heraldProbeRetryDelayMs, Math.max(0, deadlineMs - Date.now()));
        if (waitMs <= 0) {
          break;
        }
        await sleep(waitMs);
      }
    }

    return lastProbe || {
      ok: false,
      app: null,
      edition: null,
      version: null,
      id: null,
      name: null,
      certSha256: null,
      pinSha256: null,
      error: "TIMEOUT",
    };
  }

  async _provisionBootstrap(transport, bootstrapPayload, emit) {
    emit("bootstrap", "Provisioning one-time hash-only bootstrap.json over SSH/SFTP");

    const localTmpDir = fs.mkdtempSync(path.join(os.tmpdir(), "herald-webos-boot-"));
    fs.chmodSync(localTmpDir, 0o700);
    const localBootstrapPath = path.join(localTmpDir, "bootstrap.json");

    try {
      fs.writeFileSync(localBootstrapPath, bootstrapPayload.manifestJson, {
        encoding: "utf8",
        mode: 0o600,
      });

      // Match service.js storage selection, including an existing media identity.
      const prepCmd = `set -e
root=""
if [ "$(id -u)" = 0 ] && [ -d /home/root ]; then root=/home/root/.herald-webos; fi
home=""
case "\${HOME:-}" in
  /|"") [ -n "$root" ] || exit 1 ;;
  *..*) exit 1 ;;
  /*) home="\${HOME%/}/.herald-webos" ;;
  *) exit 1 ;;
esac
d=""
d_real=""
for candidate in "$root" "$home" /media/internal/co.tbrkr.herald; do
  [ -n "$candidate" ] || continue
  [ ! -L "$candidate" ] || exit 1
  for marker in tls_identity.json auth.json settings.json chips.json free-policy-v1.json; do
    if [ -e "$candidate/$marker" ]; then
      resolved=$(readlink -f "$candidate")
      [ -n "$resolved" ] || exit 1
      # Compare physical identities but upload through the first allowed path.
      if [ -n "$d_real" ] && [ "$resolved" != "$d_real" ]; then exit 1; fi
      d_real=$resolved
      if [ -z "$d" ]; then d=$candidate; fi
      break
    fi
  done
done
if [ -z "$d" ]; then d="\${root:-$home}"; fi
umask 077
mkdir -p "$d"
chmod 0700 "$d"
rm -f -- "$d/bootstrap.json" "$d/bootstrap.accepted"
printf '%s\\n' "$d"`;
      const prepRes = await transport._runSsh(prepCmd, { timeoutMs: 15_000 });
      if (prepRes.exitCode !== 0) {
        const cleanStderr = stripBenignSshWarnings(prepRes.stderr);
        throw createWorkflowError(
          "BOOTSTRAP_FAILED",
          `Failed preparing remote Herald dataDir: ${(cleanStderr || prepRes.stdout || `exit ${String(prepRes.exitCode)}`).trim()}`,
        );
      }

      const remoteDataDir = String(prepRes.stdout || "").trim();
      if (
        !REMOTE_DATA_DIR_REGEX.test(remoteDataDir) ||
        remoteDataDir.includes("..") ||
        remoteDataDir.length > 255
      ) {
        throw createWorkflowError(
          "BOOTSTRAP_FAILED",
          `Remote Herald dataDir failed safety validation: "${remoteDataDir}"`,
        );
      }

      await transport.uploadFile(localBootstrapPath, remoteDataDir, "bootstrap.json", {
        timeoutMs: 20_000,
      });

      const remoteBootstrapPath = `${remoteDataDir}/bootstrap.json`;
      const chmodRes = await transport._runSsh(
        `chmod 0600 -- ${shellQuotePosix(remoteBootstrapPath)}`,
        { timeoutMs: 10_000 },
      );
      if (chmodRes.exitCode !== 0) {
        const cleanStderr = stripBenignSshWarnings(chmodRes.stderr);
        throw createWorkflowError(
          "BOOTSTRAP_FAILED",
          `Failed setting 0600 permissions on remote bootstrap.json: ${(cleanStderr || chmodRes.stdout || `exit ${String(chmodRes.exitCode)}`).trim()}`,
        );
      }

      return `${remoteDataDir}/bootstrap.accepted`;
    } finally {
      fs.rmSync(localTmpDir, { recursive: true, force: true });
    }
  }

  async install({
    tv,
    automatic = null,
    pauseUpdates = false,
    onPackageWritten = null,
    preserveSetup = false,
    mode = null,
    sshPort = null,
    ipkPath = null,
    expectedSha256 = null,
    repo = null,
    tag = null,
    profile = "overlay",
    launch = true,
    elevate = false,
    installInitd = false,
    bootstrap = false,
    bootstrapClient = null,
    bootstrapTtlSeconds = DEFAULT_BOOTSTRAP_TTL_SECONDS,
    onProgress = null,
  } = {}) {
    const emit = (stage, message, data = null) => {
      if (typeof onProgress === "function") {
        try {
          onProgress({
            stage,
            message,
            timestampUtc: new Date().toISOString(),
            ...(data ? { data } : {}),
          });
        } catch {
          // Never let progress listener errors abort installation.
        }
      }
    };

    const bootOpts = validateBootstrapOptions({
      bootstrap,
      bootstrapClient,
      bootstrapTtlSeconds,
    });

    // Resolve target and acquire per-TV lock SYNCHRONOUSLY before the first await
    // so concurrent requests targeting aliases of the same TV fail immediately with 409.
    const target = this.resolveTvTarget({ tv, mode, sshPort });
    this._acquireLockOrThrow(target.lockKey, target.host);

    let tempDownloadDir = null;
    let bootstrapPayload = null;
    let receiptPath = null;
    let installedVersion = null;

    try {
      emit("resolve_tv", `Resolved ${target.host} (${target.mode} on SSH port ${target.sshPort})`, {
        tvId: target.tvId,
        host: target.host,
        mode: target.mode,
        sshPort: target.sshPort,
      });

      let resolvedIpkPath;
      let releaseInfo = null;

      if (ipkPath !== null && ipkPath !== undefined) {
        if (typeof ipkPath !== "string" || ipkPath.trim().length === 0 || ipkPath.includes("\0")) {
          throw createWorkflowError("INVALID_ARGUMENT", "ipkPath must be a non-empty file path");
        }
        resolvedIpkPath = path.resolve(ipkPath);
        let stat;
        try {
          stat = fs.statSync(resolvedIpkPath);
        } catch (err) {
          throw createWorkflowError("IPK_NOT_FOUND", `Local .ipk file not found: ${err.message}`);
        }
        if (!stat.isFile()) {
          throw createWorkflowError("IPK_NOT_FOUND", "Local .ipk path is not a regular file");
        }

        if (expectedSha256 !== null && expectedSha256 !== undefined) {
          const normalizedExpected = validateAndNormalizeSha256(expectedSha256);
          const actualSha256 = sha256FileSync(resolvedIpkPath);
          if (
            !crypto.timingSafeEqual(
              Buffer.from(actualSha256, "hex"),
              Buffer.from(normalizedExpected, "hex"),
            )
          ) {
            throw createWorkflowError(
              "CHECKSUM_MISMATCH",
              `Local .ipk SHA-256 mismatch (expected ${normalizedExpected}, got ${actualSha256})`,
            );
          }
        }
        emit("resolve_ipk", `Using local package ${path.basename(resolvedIpkPath)}`);
      } else {
        const effectiveRepo = repo || this.defaultRepo;
        if (profile === "store" && effectiveRepo.toLowerCase() === DEFAULT_RELEASE_REPO) {
          throw createWorkflowError("INVALID_PROFILE", "Official releases include only the overlay. Select a local Store preview IPK.");
        }
        if (expectedSha256 !== null && expectedSha256 !== undefined) {
          validateAndNormalizeSha256(expectedSha256);
        }
        emit("resolve_ipk", `Fetching ${profile} release from ${effectiveRepo}${tag ? ` (${tag})` : ""}`);
        releaseInfo = automatic?.release ?? await this.releaseClient.fetchLatestRelease({
          repo: effectiveRepo,
          tag: tag || null,
          profile,
        });
        tempDownloadDir = fs.mkdtempSync(path.join(os.tmpdir(), "herald-webos-ipk-"));
        fs.chmodSync(tempDownloadDir, 0o700);
        const destPath = path.join(tempDownloadDir, releaseInfo.assetName);
        const download = await this.releaseClient.downloadVerifiedIpk({
          ipkUrl: releaseInfo.ipkUrl,
          sha256Url: releaseInfo.sha256Url,
          expectedSha256: expectedSha256 !== null && expectedSha256 !== undefined
            ? expectedSha256.trim().toLowerCase()
            : null,
          destPath,
        });
        resolvedIpkPath = download.path;
        emit("resolve_ipk", `Verified release ${releaseInfo.assetName} (${download.sha256.slice(0, 12)}…)`);
      }

      emit("inspect_ipk", "Inspecting .ipk archive structure and manifest");
      const inspected = inspectIpkFile(resolvedIpkPath);
      emit("inspect_ipk", `Validated ${inspected.id} v${inspected.version} (${inspected.profileKind} profile)`, {
        id: inspected.id,
        version: inspected.version,
        profileKind: inspected.profileKind,
        sha256: inspected.sha256,
        serviceIds: inspected.serviceIds,
      });

      const overlay = inspected.profileKind === "overlay";
      if (inspected.id !== HERALD_APP_ID || inspected.profileKind !== profile ||
          (overlay && (inspected.serviceIds.length !== 1 || inspected.serviceIds[0] !== HERALD_SERVICE_ID))) {
        throw createWorkflowError("INVALID_PROFILE",
          "Package does not match the selected Herald profile. Select Store explicitly for the card-only preview, which replaces the receiver.");
      }
      if (!overlay && (elevate || installInitd || bootstrap || automatic)) {
        throw createWorkflowError("INVALID_PROFILE", "Store preview has no service. Disable elevation, boot setup and bootstrap.");
      }
      const transport = this._createTransport(target);
      emit("preflight", overlay ? "Checking the TV service runtime and existing receiver data" : "Checking for existing receiver data");
      await transport.checkReceiverRuntime({ requireNode: overlay });
      const rooted = target.mode === "homebrew_root";
      const prior = rooted ? await transport.inspectRootedSetup() : null;
      if (prior?.hook && (!overlay || (prior.hook === "custom" && (installInitd || preserveSetup === true)))) {
        throw createWorkflowError("UPDATE_BLOCKED", "Resolve the existing boot script before replacing this receiver. No changes made.");
      }
      // Restore only the privileges and boot behavior present before this update.
      const restore = preserveSetup && rooted && overlay;
      const shouldElevate = elevate || (rooted && prior.elevated && (restore || installInitd || bootOpts.bootstrap));
      const shouldBoot = installInitd || (restore && Boolean(prior.hook) && prior.hook !== "custom");
      if (rooted && bootOpts.bootstrap && !shouldElevate) {
        throw createWorkflowError("UPDATE_BLOCKED", "Rooted bootstrap needs elevation after package replacement. Choose --elevate or pair on screen.");
      }
      if (automatic) await automatic.beforeInstall(target, inspected);
      emit("ssh_install", `Uploading and installing ${inspected.id} on ${target.host}`);
      const installResult = await transport.installIpk(resolvedIpkPath, inspected.id, {
        onProgress: (ev) => {
          const state = ev?.details?.state || ev?.statusText || "installing";
          emit("ssh_install", `Luna install: ${state}`, ev);
        },
      });

      installedVersion = inspected.version;
      // Store and overlay share an app ID. A later wizard sweep must not
      // replace a CLI-installed Store preview with the public receiver.
      // Apply a wizard opt-out or local package pause before any fallible
      // launch, elevation or verification and before releasing the TV lock.
      if (installResult.ok && target.saved && (!overlay || pauseUpdates)) {
        await this.store.writeUpdateSettings(target.tvId, null);
      } else if (installResult.ok && target.saved && overlay && onPackageWritten) {
        try {
          await onPackageWritten(target, inspected.version);
        } catch {
          // Enrollment bookkeeping must not strand a completed manual write.
          // Explicit pauses above remain mandatory.
          emit("ssh_install", "Check automatic update settings after this installation.");
        }
      }
      let elevateResult = null;
      if (rooted && shouldElevate) {
        const serviceId = inspected.serviceIds[0] || HERALD_SERVICE_ID;
        emit("homebrew_elevate", `Elevating ${serviceId} via webosbrew elevate-service`);
        elevateResult = await transport.elevateHeraldService({ serviceId });
      }

      if (bootOpts.bootstrap) {
        bootstrapPayload = createBootstrapPayload({
          client: bootOpts.bootstrapClient,
          ttlSeconds: bootOpts.bootstrapTtlSeconds,
        });
        receiptPath = await this._provisionBootstrap(transport, bootstrapPayload, emit);
      }

      let initdResult = null;
      if (rooted && shouldBoot) {
        emit("homebrew_initd", "Installing /var/lib/webosbrew/init.d/herald-receiver boot script");
        initdResult = await transport.installBootInitScript({ expectedHook: prior.hook });
        if (!shouldElevate && !initdResult.message) {
          initdResult = { ...initdResult, bootUnverified: true,
            message: "Boot script installed without elevation. Check startup after reboot. Some TVs require elevation to run the service." };
        }
      }

      let devMode = target.saved ? this.store.getPublicDevModeStatus(target.tvId) : null;
      if (!automatic && target.mode === "devmode" && target.saved && (!devMode || !devMode.hasSessionToken)) {
        emit("devmode_sync_token", "Syncing Developer Mode session token for automated timer renewal");
        try {
          const token = await transport.readDevModeSessionToken();
          await this.store.saveDevModeSession(target.tvId, { sessionToken: token });
          const check = await this.sessionClient.checkSession(token);
          devMode = await this.store.saveDevModeSession(target.tvId, {
            remainTimeText: check.remainTimeText,
            remainSeconds: check.remainSeconds,
            lastCheckedUtc: check.checkedUtc,
            lastStatus: check.ok ? "ok" : "error",
            lastError: check.ok ? null : (check.errorMsg || null),
          });
        } catch {
          // Best-effort token sync must not fail an otherwise completed install.
        }
      }

      let launchResult = null;
      if (launch === true && !initdResult?.deferred) {
        emit("ssh_launch", `Launching ${inspected.id} on ${target.host}`);
        launchResult = await transport.launchApp(inspected.id);
      }

      let servicePing = null;
      if (
        (automatic || launch === true) && overlay && !initdResult &&
        typeof transport.pingService === "function"
      ) {
        const serviceId = inspected.serviceIds[0] || HERALD_SERVICE_ID;
        emit("service_ping", `Waking background service ${serviceId} over Luna`);
        servicePing = await transport.pingService(serviceId);
        if (servicePing && servicePing.ok) {
          emit("service_ping", `Background service ${serviceId} responded to ping`, {
            serviceId,
            ok: true,
            ready: servicePing.response?.ready === true,
          });
        } else if (servicePing && servicePing.permissionDenied) {
          emit(
            "service_ping",
            `Background service ${serviceId} ping was denied over SSH (private Luna method); probing HTTPS :${target.heraldPort ?? this.probeOptions.heraldPort ?? 7979}`,
            {
              serviceId,
              ok: false,
              permissionDenied: true,
            },
          );
        } else {
          emit(
            "service_ping",
            `Background service ${serviceId} ping did not confirm yet (${(servicePing && servicePing.error) || "no response"}); probing HTTPS :${target.heraldPort ?? this.probeOptions.heraldPort ?? 7979}`,
            {
              serviceId,
              ok: false,
              permissionDenied: false,
            },
          );
        }
      }

      const checkHealth = overlay && Boolean(automatic || launch || initdResult || bootstrapPayload);
      const heraldProbe = checkHealth
        ? await this._probeHeraldWithRetry(target.host, emit, inspected.version, target.heraldPort) : null;
      const receiverStatus = !overlay ? "not_applicable" : !checkHealth ? "not_checked"
        : heraldProbe.ok ? "verified" : "pending";
      let attention = initdResult?.message || null;
      if (receiverStatus === "pending" && !attention) {
        attention = heraldProbe.error === "UNEXPECTED_RECEIVER"
          ? `Expected webOS ${inspected.version}. A different receiver is still answering. Restart Herald and check the TV.`
          : "Package installed. Receiver has not answered over HTTPS. Launch Herald and check the TV.";
      }
      if (bootstrapPayload) {
        const receipt = shellQuotePosix(receiptPath);
        const ack = heraldProbe?.ok && await transport._runSsh(
          `test -f ${receipt} && test ! -L ${receipt} && test "$(cat ${receipt})" = '${bootstrapPayload.nonce}' && rm -f -- ${receipt}`,
          { timeoutMs: 5_000 });
        if (!ack || ack.exitCode !== 0) {
          bootstrapPayload = null;
          attention = [attention, "Receiver did not confirm bootstrap. Use on-screen pairing."].filter(Boolean).join(" ");
        }
      }

      const renewal = this._renewalSchedulerState();
      let bootPersistenceEnabled = false;
      if (target.mode === "homebrew_root") {
        // Without --install-initd this run did not touch init.d, so an earlier opt-in stays unverified.
        bootPersistenceEnabled = initdResult?.ok === true && !initdResult.bootUnverified ? true : null;
      }
      const summary = summarizeInstallerState({
        installed: installResult.ok === true,
        installedDetail: `${inspected.id} v${inspected.version}`,
        mode: target.mode,
        hasSessionToken: devMode?.hasSessionToken === true,
        renewalRunning: renewal.running,
        renewalIntervalHours: renewal.intervalHours,
        bootPersistenceEnabled,
      });

      const finalResult = {
        ok: installResult.ok === true && !attention,
        tvId: target.tvId,
        host: target.host,
        heraldPort: target.heraldPort ?? this.probeOptions.heraldPort ?? 7979,
        mode: target.mode,
        package: {
          id: inspected.id,
          version: inspected.version,
          title: inspected.title,
          profileKind: inspected.profileKind,
          sha256: inspected.sha256,
          sizeBytes: inspected.sizeBytes,
          serviceIds: inspected.serviceIds,
        },
        release: releaseInfo,
        install: {
          ok: installResult.ok,
          appId: installResult.appId,
          state: installResult.state,
        },
        elevate: elevateResult,
        initd: initdResult,
        launch: launchResult,
        servicePing,
        herald: heraldProbe,
        receiverStatus,
        attention,
        devMode,
        ...summary,
      };
      if (bootstrapPayload !== null) {
        finalResult.bootstrapSecret = bootstrapPayload.secret;
        finalResult.bootstrapExpiresInSeconds = bootstrapPayload.ttlSeconds;
        if (bootstrapPayload.client !== null) {
          finalResult.bootstrapClient = bootstrapPayload.client;
        }
      }

      emit("done", attention || `Completed install of ${inspected.id} v${inspected.version}`, {
        heraldOk: Boolean(heraldProbe?.ok),
        certSha256: heraldProbe?.certSha256 || null,
      });

      return finalResult;
    } catch (err) {
      if (automatic && installedVersion) {
        // A package write succeeded but the boot, elevation or verification
        // step failed. A later matching listApps result cannot prove recovery.
        throw createWorkflowError("UPDATE_REPAIR_REQUIRED", "Check the installed receiver and restore its startup settings.", { installedVersion });
      }
      const safeErrMessage = redactSecretsFromMessage(
        err?.message || "Installation failed",
        bootstrapPayload ? [bootstrapPayload.secret] : [],
      );
      emit("failed", safeErrMessage, {
        code: err?.code || "INSTALL_FAILED",
      });
      if (err && typeof err === "object" && err.message !== safeErrMessage) {
        err.message = safeErrMessage;
      }
      throw err;
    } finally {
      this.activeTvLocks.delete(target.lockKey);
      if (tempDownloadDir) {
        fs.rmSync(tempDownloadDir, { recursive: true, force: true });
      }
    }
  }

  async update(options = {}) {
    return this.install({ ...options, preserveSetup: true });
  }

  async elevate({
    tv,
    serviceId = HERALD_SERVICE_ID,
    installInitd = true,
    sshPort = null,
    onProgress = null,
  } = {}) {
    const saved = this._findSavedTv(tv, "homebrew_root", sshPort);
    if (saved?.mode !== "homebrew_root") {
      throw createWorkflowError(
        "ROOT_REQUIRED",
        "Service elevation and init.d persistence require a TV enrolled in homebrew_root mode",
      );
    }
    const target = this.resolveTvTarget({ tv: saved.id, sshPort });
    this._acquireLockOrThrow(target.lockKey, target.host);

    try {
      const transport = this._createTransport(target);
      if (typeof onProgress === "function") {
        onProgress({ stage: "homebrew_elevate", message: `Elevating ${serviceId}` });
      }
      const elevateResult = await transport.elevateHeraldService({ serviceId });

      let initdResult = null;
      if (installInitd) {
        if (typeof onProgress === "function") {
          onProgress({ stage: "homebrew_initd", message: "Installing init.d boot script" });
        }
        initdResult = await transport.installBootInitScript();
      }

      return {
        ok: !initdResult?.deferred && !initdResult?.bootUnverified,
        tvId: target.tvId,
        host: target.host,
        attention: initdResult?.message || (initdResult?.statusOutput?.includes("(Luna)") || !installInitd
          ? "Elevation registered. A running service may still have its previous permissions. Cold restart the TV and check Herald." : null),
        elevate: elevateResult,
        initd: initdResult,
      };
    } finally {
      this.activeTvLocks.delete(target.lockKey);
    }
  }

  async launch({ tv, appId = HERALD_APP_ID, sshPort = null } = {}) {
    const target = this.resolveTvTarget({ tv, sshPort });
    const transport = this._createTransport(target);
    const launchResult = await transport.launchApp(appId);
    return {
      ok: true,
      tvId: target.tvId,
      host: target.host,
      appId,
      launch: launchResult,
    };
  }

  async uninstall({ tv, appId = HERALD_APP_ID, sshPort = null, onProgress = null } = {}) {
    const target = this.resolveTvTarget({ tv, sshPort });
    this._acquireLockOrThrow(target.lockKey, target.host);

    try {
      const transport = this._createTransport(target);
      const setup = target.mode === "homebrew_root" && appId === HERALD_APP_ID
        ? await transport.inspectRootedSetup() : null;
      const removeResult = await transport.uninstallApp(appId, { onProgress });
      if (target.saved && appId === HERALD_APP_ID && removeResult.ok) {
        await this.store.writeUpdateSettings(target.tvId, null);
      }
      let attention = null;
      if (removeResult.ok && setup?.hook) {
        if (setup.hook === "custom") {
          attention = "Package removed. The custom boot script was left untouched.";
        } else {
          try {
            await transport.removeBootInitScript(setup.hook);
          } catch {
            attention = "Package removed. Herald boot cleanup needs attention. Check the boot script before restarting the TV.";
          }
        }
      }
      return {
        ok: removeResult.ok && !attention,
        attention,
        tvId: target.tvId,
        host: target.host,
        appId,
        uninstall: removeResult,
      };
    } finally {
      this.activeTvLocks.delete(target.lockKey);
    }
  }
}
