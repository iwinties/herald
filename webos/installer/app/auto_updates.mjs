// Only verified, already installed receivers qualify for the default in the running wizard.
import { createHash, randomBytes } from "node:crypto";
import fs from "node:fs";
import { validateTvId } from "../devmode/key_store.mjs";
import { probeTcpPort } from "../discovery/tv_discovery.mjs";
import { HERALD_APP_ID, HERALD_SERVICE_ID } from "../transport/homebrew_scripts.mjs";
import { isPreviousHeraldHook } from "../transport/ssh_transport.mjs";
import { DEFAULT_RELEASE_REPO } from "../transport/release_client.mjs";

const HOUR = 3_600_000;
// An update waits while Herald shows or plays something, but a page or card that never closes can't hold it forever.
const BUSY_RETRY = HOUR / 6;
const BUSY_LIMIT = 24 * HOUR;
// Waits after startup attempts one to four. The fifth starts the cooldown.
const RECOVERY_DELAYS = [60_000, 60_000, 120_000, 240_000];
// Older receivers treat every launch as a press of the Home icon and open Settings.
const QUIET_WAKE_VERSION = "0.2.5";
const ATTENTION_ERRORS = new Set([
  "UPDATE_BLOCKED", "UNSUPPORTED_RUNTIME", "INVALID_PROFILE",
  "HOST_KEY_MISMATCH", "NO_STORED_KEY", "AUTH_FAILED", "DEVMODE_PERMISSION_DENIED", "LEGACY_SSH_NEGOTIATION_FAILED",
]);
const isOfficialRepo = repo => typeof repo === "string" && repo.toLowerCase() === DEFAULT_RELEASE_REPO;
const versionPattern = /^(?:0|[1-9]\d{0,8})\.(?:0|[1-9]\d{0,8})\.(?:0|[1-9]\d{0,8})$/;
const versionOK = v => typeof v === "string" && versionPattern.test(v);
function newer(a, b) {
  const before = b.split(".").map(Number);
  for (const [i, n] of a.split(".").map(Number).entries()) {
    if (n !== before[i]) return n > before[i];
  }
  return false;
}
function blocked(message) {
  throw Object.assign(new Error(message), { code: "UPDATE_BLOCKED", statusCode: 409 });
}
function waitForIdle() {
  throw Object.assign(new Error("Herald is showing or playing something on this TV."), { code: "TV_SHOWING" });
}
function hostIdentity(workflow, target) {
  if (!target.saved) blocked("Select a saved TV with Herald installed.");
  const file = workflow.store.getKnownHostsPath(target.tvId);
  if (!fs.existsSync(file) || !fs.statSync(file).size) {
    blocked("Connect to this TV with the manual installer first to verify its SSH host key.");
  }
  return createHash("sha256").update(JSON.stringify([target.host, target.mode, target.sshPort, target.sshUser]))
    .update(fs.readFileSync(file)).digest("hex");
}

function identity(workflow, target) {
  if (target.mode === "devmode") {
    const s = workflow.store.getPublicDevModeStatus(target.tvId);
    if (s?.lastStatus === "expired" || s?.remainSeconds === 0) blocked("Renew Developer Mode first.");
  }
  return hostIdentity(workflow, target);
}

async function installed(workflow, target, pin, duringCheck = false) {
  if (identity(workflow, target) !== pin) blocked("TV or host key changed. Turn off automatic updates and verify the TV.");
  const result = await workflow._createTransport(target).listApps();
  const apps = result.ok && result.apps?.filter(a => a.id === HERALD_APP_ID);
  // Boot inventories may be empty or incomplete. Fresh recovery checks
  // still require a unique installed app and share the normal retry budget.
  if (duringCheck && target.mode === "devmode" &&
      (apps?.length === 0 || (apps?.length === 1 && !apps[0].version)))
    throw new Error("Waiting for the TV app inventory.");
  if (apps?.length !== 1 || !versionOK(apps[0].version)) blocked("Cannot verify an installed Herald version on this TV.");
  return apps[0].version;
}

export class AutomaticUpdates {
  constructor(workflow, now = Date.now) {
    this.workflow = workflow;
    this.now = now;
    this.stopping = false;
    this.timer = null;
    this.pending = null;
    this.nextDiscovery = 0;
    this.recovery = new Map();
    this.probePort = probeTcpPort;
  }
  list() {
    const items = [];
    for (const { id } of this.workflow.store.listTvsWithErrors().profiles) {
      const r = this.workflow.store.readUpdateSettings(id);
      if (r) items.push({ tv: id, host: r.host, version: r.version, status: r.status,
        lastCheck: r.lastCheck, nextCheck: r.nextCheck,
        recovery: this.recovery.get(r.consent)?.status });
    }
    return items;
  }

  disabled() {
    const { store } = this.workflow;
    return store.listTvsWithErrors().profiles.filter(({ id }) =>
      store.hasUpdateChoice(id) && !store.readUpdateSettings(id)
    ).map(({ id, host }) => ({ tv: id, host }));
  }

  async configure(tv, enabled, { useDefault = false, expectedVersion = null } = {}) {
    if (typeof enabled !== "boolean" || typeof tv !== "string" || !tv.trim()) blocked("Choose a TV and an update preference.");
    const w = this.workflow;
    if (!enabled) {
      await w.store.writeUpdateSettings(validateTvId(tv), null);
      return;
    }
    if (!isOfficialRepo(w.defaultRepo)) blocked("Automatic updates require the official Herald repository.");
    const target = w.resolveTvTarget({ tv });
    w._acquireLockOrThrow(target.lockKey, target.host);
    try {
      if (useDefault && w.store.hasUpdateChoice(target.tvId)) return false;
      if (w.store.readUpdateSettings(target.tvId)) blocked("This TV is already enrolled.");
      const pin = identity(w, target);
      const version = await installed(w, target, pin);
      if ((expectedVersion && version !== expectedVersion) || identity(w, target) !== pin || this.stopping)
        blocked("Verify the installed TV and version.");
      if (this.list().length >= 50) blocked("Up to 50 TVs can receive automatic updates.");
      return await w.store.writeUpdateSettings(target.tvId, { host: target.host, pin, version, consent: randomBytes(16).toString("hex"),
        status: "scheduled", lastCheck: null, nextCheck: this.now() }, null, useDefault);
    } finally {
      w.activeTvLocks.delete(target.lockKey);
    }
  }

  pauseForInstall(opts) {
    return !opts.autoUpdates || opts.source !== "release" || Boolean(opts.tag || opts.expectedSha256) ||
      !isOfficialRepo(opts.repo || this.workflow.defaultRepo);
  }

  async recordUpgrade(target, prior, version, verified) {
    if (!prior || target.mode !== "devmode" || !versionOK(version)) return;
    const { store } = this.workflow;
    const saved = store.readUpdateSettings(target.tvId);
    if (!saved || saved.consent !== prior.consent || saved.pin !== prior.pin ||
        saved.status === "repair" || !versionOK(saved.version) || newer(saved.version, version)) return;
    const upgrade = newer(version, saved.version);
    if (!upgrade && !(verified && (saved.status === "pending" || saved.verifyPending))) return;
    // A manual SSH write can succeed before the cached renewal status refreshes.
    // This only records the package. All automatic operations still require identity().
    if (hostIdentity(this.workflow, target) !== saved.pin) return;
    // A successful write establishes the installed version. The receiver
    // still needs fresh inventory and HTTPS checks before it can be verified.
    const changed = await store.writeUpdateSettings(target.tvId, { ...saved, version,
      status: verified ? "scheduled" : "pending", verifyPending: !verified, nextCheck: this.now() }, saved);
    if (changed) this.recovery.delete(saved.consent);
  }

  async afterInstall(target, opts, result, prior) {
    if (!target.saved || !result?.install?.ok || result.package?.id !== HERALD_APP_ID) return "unavailable";
    const { store } = this.workflow;
    const tv = target.tvId;
    // Pauses have already been persisted under the installation lock.
    if (this.pauseForInstall(opts) || result.package.profileKind !== "overlay") return "off";
    if (!store.hasUpdateChoice(tv)) {
      await this.configure(tv, true, { useDefault: true, expectedVersion: result.package.version });
    }
    const saved = store.readUpdateSettings(tv);
    if (!saved) return "off";
    if (saved.pin !== identity(this.workflow, target)) return "attention";
    if (prior === undefined) prior = saved;
    // Even a verified HTTPS response cannot confirm repair of boot or elevation.
    if (saved.status === "repair") return "repair";
    await this.recordUpgrade(target, prior, result.package.version, result.receiverStatus === "verified");
    if (!store.readUpdateSettings(tv)) return "off";
    return "enabled";
  }

  async discover() {
    const w = this.workflow;
    if (this.now() < this.nextDiscovery || !isOfficialRepo(w.defaultRepo)) return;
    this.nextDiscovery = this.now() + HOUR;
    for (const { id } of w.store.listTvsWithErrors().profiles) {
      if (this.stopping) return;
      try {
        if (!w.store.hasUpdateChoice(id)) await this.configure(id, true, { useDefault: true });
      } catch {
        // An offline TV, missing app, unverified host key or expired session is not eligible.
        // Retry independently of other TVs without saving an unverified identity.
      }
    }
  }

  // The boot script is shipped by the installer, independently of the TV IPK.
  // Only refresh an existing opt-in, never launch, stop or elevate the receiver.
  async refreshBootScript(tv, target, r, current) {
    const w = this.workflow;
    const stillEnrolled = () => {
      const saved = w.store.readUpdateSettings(tv);
      if (this.stopping || saved?.consent !== r.consent || saved.status === "repair" ||
          identity(w, w.resolveTvTarget({ tv })) !== r.pin) blocked("TV or automatic update settings changed.");
    };
    w._acquireLockOrThrow(target.lockKey, target.host);
    try {
      stillEnrolled();
      const transport = w._createTransport(target);
      const { hook, bootWarning } = await transport.inspectRootedSetup();
      if (!isPreviousHeraldHook(hook)) return hook && hook !== "custom" && bootWarning ? "boot_attention" : null;
      await transport.checkReceiverRuntime({ requireNode: true });
      const result = await transport.installBootInitScript({
        expectedHook: hook,
        stageOnly: true,
        beforeReplace: async () => {
          stillEnrolled();
          if (await installed(w, target, r.pin) !== current) blocked("Installed version changed.");
          stillEnrolled();
        },
      });
      return result?.message || bootWarning ? "boot_attention" : "boot_staged";
    } finally {
      w.activeTvLocks.delete(target.lockKey);
    }
  }

  // Older receivers don't report busy, and an unreachable one shows nothing that can be cut off.
  async waitWhileBusy(target, r) {
    if (r.waitingSince && this.now() - r.waitingSince >= BUSY_LIMIT) return;
    const w = this.workflow;
    const port = target.heraldPort ?? w.probeOptions.heraldPort ?? 7979;
    const probe = await w.probeHeraldReceiverFn(target.host, { port, timeoutMs: 1500 });
    if (probe.ok && probe.busy === true) waitForIdle();
  }

  async check(tv, r) {
    const w = this.workflow;
    if (!isOfficialRepo(w.defaultRepo) || !versionOK(r.version)) blocked("Verify update settings.");
    const target = w.resolveTvTarget({ tv });
    if (w.isTvLocked(target.host, target.sshPort)) throw new Error("TV busy");
    const current = await installed(w, target, r.pin, true);
    const release = await w.releaseClient.fetchLatestRelease({ repo: DEFAULT_RELEASE_REPO, profile: "overlay" });
    const candidate = /^co\.tbrkr\.herald_(\d+\.\d+\.\d+)_all\.ipk$/.exec(release.assetName)?.[1];
    if (!versionOK(candidate) || !release.sha256Url ||
        release.sha256AssetName !== release.assetName + ".sha256") blocked("No verified LG package.");
    if (!newer(candidate, current) || !newer(candidate, r.version)) {
      const staged = target.mode === "homebrew_root" && current === candidate && !newer(r.version, current) &&
        await this.refreshBootScript(tv, target, r, current);
      if (r.status === "pending" || r.verifyPending) {
        const probe = await w._probeHeraldWithRetry(target.host, () => {}, current, target.heraldPort);
        // A manual upgrade can supersede the pending version. Never accept a rollback.
        if (!probe.ok || newer(r.version, current)) {
          const hint = staged || (r.status === "boot_staged" && r.verifyPending ? r.status : null);
          return hint ? { status: hint, verifyPending: true } : { status: "pending" };
        }
      }
      return { status: staged || "current", version: newer(current, r.version) ? current : r.version };
    }

    if (this.stopping || w.store.readUpdateSettings(tv)?.consent !== r.consent) blocked("Update cancelled.");

    await this.waitWhileBusy(target, r);
    // install() holds the manual job lock while downloading, validating and writing.
    // Allow an offline opt-out even while a fetch is in flight.
    const result = await w.update({ tv, launch: false, automatic: {
      release,
      beforeInstall: async (resolved, pkg) => {
        if (this.stopping || pkg.id !== HERALD_APP_ID || pkg.profileKind !== "overlay" || pkg.version !== candidate ||
            (await installed(w, resolved, r.pin)) !== current || w.store.readUpdateSettings(tv)?.consent !== r.consent ||
            this.stopping || identity(w, resolved) !== r.pin) blocked("TV, consent or package changed during update.");
        await this.waitWhileBusy(target, r);
      },
    } });
    if (!result.install.ok) blocked("Installation did not complete.");
    if (result.initd?.deferred) return { status: "repair", version: candidate };
    if (result.initd?.bootUnverified) {
      return { status: "boot_attention", version: candidate, verifyPending: result.receiverStatus !== "verified" };
    }
    if (result.attention || result.receiverStatus !== "verified") {
      return { status: "pending", version: candidate };
    }
    return { status: "updated", version: candidate };
  }

  // Wake the service first. If that fails, a quiet app launch starts it the way
  // opening Herald does, without Settings. This never installs a package.
  async recoverReceiver(tv, r) {
    const w = this.workflow;
    const target = w.resolveTvTarget({ tv });
    if (target.mode !== "devmode" || w.isTvLocked(target.host, target.sshPort)) return;
    const state = this.recovery.get(r.consent) || { attempts: 0, next: 0 };
    this.recovery.set(r.consent, state);
    const port = target.heraldPort ?? w.probeOptions.heraldPort ?? 7979;
    const checkEnrollment = () => {
      const saved = w.store.readUpdateSettings(tv);
      const current = w.resolveTvTarget({ tv });
      if (this.stopping || saved?.consent !== r.consent || saved.version !== r.version || saved.status === "repair" ||
          saved.status === "attention" || saved.pin !== r.pin || current.heraldPort !== target.heraldPort ||
          identity(w, current) !== r.pin) blocked("Receiver recovery paused.");
    };
    checkEnrollment();
    const probe = await w.probeHeraldReceiverFn(target.host, { port, timeoutMs: 1500 });
    if (probe.ok) {
      const matches = probe.edition === "webos" && probe.version === r.version;
      state.status = matches ? "online" : "check";
      if (matches) state.attempts = state.next = 0;
      return;
    }
    // Never wake behind a conflicting listener, bad certificate or HTTP error.
    if (!["ECONNREFUSED", "TIMEOUT", "ETIMEDOUT", "EHOSTUNREACH", "ENETUNREACH"].includes(probe.error)) {
      state.status = "check";
      return;
    }
    if (this.stopping) return;
    const ssh = await this.probePort(target.host, target.sshPort, { timeoutMs: 1200 });
    if (!ssh.open) {
      // The TV is off or still starting. Its next start gets a full budget.
      state.status = "waiting";
      state.attempts = state.next = 0;
      return;
    }
    if (this.stopping || this.now() < state.next || w.isTvLocked(target.host, target.sshPort)) return;
    w._acquireLockOrThrow(target.lockKey, target.host);
    try {
      checkEnrollment();
      // A listening port is not proof that Developer Mode is ready. Count
      // failed app queries too, and never retry in a tight loop during boot.
      state.attempts++;
      state.status = "retry";
      state.next = this.now() + RECOVERY_DELAYS[state.attempts - 1];
      if (state.attempts > RECOVERY_DELAYS.length) {
        state.attempts = 0;
        state.status = "cooldown";
        state.next = this.now() + HOUR / 2;
      }
      const version = await installed(w, target, r.pin);
      checkEnrollment();
      if (version !== r.version) {
        state.status = "check";
        return;
      }
      const transport = w._createTransport(target);
      await transport.pingService(HERALD_SERVICE_ID);
      // Luna may deny the caller even when the receiver did start.
      if (this.stopping) return;
      let verified = await w._probeHeraldWithRetry(target.host, () => {}, version, port);
      if (!verified.ok && !this.stopping && (version === QUIET_WAKE_VERSION || newer(version, QUIET_WAKE_VERSION))) {
        checkEnrollment();
        try {
          await transport.launchApp(HERALD_APP_ID, { params: { wake: true } });
        } catch {
          // A denied launch leaves the result to the HTTPS check below.
        }
        if (this.stopping) return;
        verified = await w._probeHeraldWithRetry(target.host, () => {}, version, port);
      }
      if (verified.ok) {
        state.status = "recovered";
        state.attempts = state.next = 0;
      }
    } finally {
      w.activeTvLocks.delete(target.lockKey);
    }
  }

  async recoverEnrolled() {
    const w = this.workflow;
    if (!isOfficialRepo(w.defaultRepo)) return;
    const active = new Set();
    for (const { tv } of this.list()) {
      if (this.stopping) return;
      const r = w.store.readUpdateSettings(tv);
      if (!r || !versionOK(r.version) || r.status === "repair" || r.status === "attention") continue;
      active.add(r.consent);
      try {
        await this.recoverReceiver(tv, r);
      } catch {
        const state = this.recovery.get(r.consent);
        if (state && state.status !== "cooldown") state.status = "check";
      }
    }
    for (const key of this.recovery.keys()) if (!active.has(key)) this.recovery.delete(key);
  }

  async sweep() {
    await this.discover();
    for (const { tv } of this.list()) {
      if (this.stopping) return;
      const store = this.workflow.store;
      const r = store.readUpdateSettings(tv);
      if (!r || r.status === "repair" || this.now() < r.nextCheck) continue;
      let outcome;
      try {
        outcome = await this.check(tv, r);
      } catch (err) {
        // Never persist raw transport errors, credentials, download URLs or console output.
        if (err.code === "UPDATE_REPAIR_REQUIRED") {
          outcome = { status: "repair", version: err.installedVersion };
        } else if (err.code === "TV_SHOWING") {
          outcome = { status: "waiting", verifyPending: r.status === "pending" || r.verifyPending === true };
        } else if (ATTENTION_ERRORS.has(err.code)) {
          outcome = { status: "attention" };
        } else if (r.status === "pending" || r.verifyPending) {
          outcome = { status: "pending" };
        } else {
          outcome = { status: "retry" };
        }
      }
      const now = this.now();
      // An access failure can interrupt verification. Resume it after access returns.
      const verifyPending = outcome.verifyPending === true ||
        (outcome.status === "attention" && (r.status === "pending" || r.verifyPending === true));
      const waitingSince = outcome.status === "waiting" ? r.waitingSince ?? now
        : outcome.status === "retry" ? r.waitingSince : undefined;
      const wait = { waiting: BUSY_RETRY, retry: HOUR }[outcome.status] ?? 24 * HOUR;
      await store.writeUpdateSettings(tv, { ...r, ...outcome, lastCheck: now, verifyPending, waitingSince,
        nextCheck: now + wait }, r);
    }
  }

  runDue() {
    if (!this.pending) this.pending = this.sweep().then(() => this.recoverEnrolled()).finally(() => { this.pending = null; });
    return this.pending;
  }
  start() {
    this.stopping = false;
    if (!this.timer) {
      this.timer = setInterval(() => this.runDue().catch(() => console.warn("Herald TV update schedule unavailable.")), 60_000);
      this.timer.unref();
    }
  }
  async stop() {
    this.stopping = true;
    clearInterval(this.timer);
    this.timer = null;
    await this.pending;
  }
}
