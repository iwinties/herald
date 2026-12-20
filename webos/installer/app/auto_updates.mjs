// Only verified, already installed receivers qualify for the default in the running wizard.
import { createHash, randomBytes } from "node:crypto";
import fs from "node:fs";
import { validateTvId } from "../devmode/key_store.mjs";
import { HERALD_APP_ID } from "../transport/homebrew_scripts.mjs";
import { isPreviousHeraldHook } from "../transport/ssh_transport.mjs";
import { DEFAULT_RELEASE_REPO } from "../transport/release_client.mjs";

const HOUR = 3_600_000;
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
function identity(workflow, target) {
  if (!target.saved) blocked("Select a saved TV with Herald installed.");
  const file = workflow.store.getKnownHostsPath(target.tvId);
  if (!fs.existsSync(file) || !fs.statSync(file).size) {
    blocked("Connect to this TV with the manual installer first to verify its SSH host key.");
  }
  if (target.mode === "devmode") {
    const s = workflow.store.getPublicDevModeStatus(target.tvId);
    if (s?.lastStatus === "expired" || s?.remainSeconds === 0) blocked("Renew Developer Mode first.");
  }
  return createHash("sha256").update(JSON.stringify([target.host, target.mode, target.sshPort, target.sshUser]))
    .update(fs.readFileSync(file)).digest("hex");
}

async function installed(workflow, target, pin) {
  if (identity(workflow, target) !== pin) blocked("TV or host key changed. Turn off automatic updates and verify the TV.");
  const result = await workflow._createTransport(target).listApps();
  const apps = result.ok && result.apps?.filter(a => a.id === HERALD_APP_ID);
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
  }
  list() {
    const items = [];
    for (const { id } of this.workflow.store.listTvsWithErrors().profiles) {
      const r = this.workflow.store.readUpdateSettings(id);
      if (r) items.push({ tv: id, host: r.host, version: r.version, status: r.status,
        lastCheck: r.lastCheck, nextCheck: r.nextCheck });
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

  async afterInstall(target, opts, result) {
    if (!target.saved || !result?.install?.ok || result.package?.id !== HERALD_APP_ID) return "unavailable";
    const { store, defaultRepo } = this.workflow;
    const tv = target.tvId;
    // A manual upload or deliberately pinned package must not be replaced on the next sweep.
    if (!opts.autoUpdates || opts.source !== "release" || opts.tag || opts.expectedSha256 ||
        !isOfficialRepo(opts.repo || defaultRepo) || result.package.profileKind !== "overlay") {
      await this.configure(tv, false);
      return "off";
    }
    if (!store.hasUpdateChoice(tv)) {
      await this.configure(tv, true, { useDefault: true, expectedVersion: result.package.version });
    }
    const saved = store.readUpdateSettings(tv);
    if (!saved) return "off";
    if (saved.pin !== identity(this.workflow, target)) return "attention";
    // Even a verified HTTPS response cannot confirm repair of boot or elevation.
    return saved.status === "repair" ? "repair" : "enabled";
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

  async check(tv, r) {
    const w = this.workflow;
    if (!isOfficialRepo(w.defaultRepo) || !versionOK(r.version)) blocked("Verify update settings.");
    const target = w.resolveTvTarget({ tv });
    if (w.isTvLocked(target.host, target.sshPort)) throw new Error("TV busy");
    const current = await installed(w, target, r.pin);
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

    // install() holds the manual job lock while downloading, validating and writing.
    // Allow an offline opt-out even while a fetch is in flight.
    const result = await w.update({ tv, launch: false, automatic: {
      release,
      beforeInstall: async (resolved, pkg) => {
        if (this.stopping || pkg.id !== HERALD_APP_ID || pkg.profileKind !== "overlay" || pkg.version !== candidate ||
            (await installed(w, resolved, r.pin)) !== current || w.store.readUpdateSettings(tv)?.consent !== r.consent ||
            this.stopping || identity(w, resolved) !== r.pin) blocked("TV, consent or package changed during update.");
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
      await store.writeUpdateSettings(tv, { ...r, ...outcome, lastCheck: now, verifyPending,
        nextCheck: now + (outcome.status === "retry" ? HOUR : 24 * HOUR) }, r);
    }
  }

  runDue() {
    if (!this.pending) this.pending = this.sweep().finally(() => { this.pending = null; });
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
