(function () {
  "use strict";

  const state = {
    ingress: false,
    defaultRepo: "iwinties/herald",
    savedTvs: [],
    discoveredTvs: [],
    selectedHost: "",
    selectedTvId: "",
    selectedMode: "devmode",
    lastProbe: null,
    devModeHealth: null,
    activeJobTimer: null,
    activeJobPollGen: 0,
    bootstrapClearTimer: null,
  };

  const UNINSTALL_WARNING =
    "Removing Herald can erase this TV's original Free limits, settings and pairings. Update in place to keep them.";

  let uninstallConfirmPanel = null;
  let pendingUninstallTarget = null;
  let uninstallInFlight = false;

  const $ = (id) => document.getElementById(id);

  function setStatus(el, text, cls) {
    el.textContent = text || "";
    el.className = cls ? `status-line ${cls}` : "status-line";
  }

  function clearChildren(node) {
    while (node.firstChild) {
      node.removeChild(node.firstChild);
    }
  }

  async function apiRequest(relPath, options) {
    const opts = options || {};
    const method = (opts.method || "GET").toUpperCase();
    const headers = Object.assign({}, opts.headers || {});
    if (method === "POST" || method === "DELETE") {
      headers["X-Herald-Wizard"] = "1";
    }
    const resp = await fetch(relPath, {
      method,
      headers,
      body: opts.body,
    });
    const text = await resp.text();
    let payload = null;
    try {
      payload = text ? JSON.parse(text) : {};
    } catch {
      payload = { ok: false, error: text || `HTTP ${resp.status}` };
    }
    if (!resp.ok) {
      const err = new Error(payload.error || `Request failed (HTTP ${resp.status})`);
      err.code = payload.code || `HTTP_${resp.status}`;
      err.status = resp.status;
      throw err;
    }
    return payload;
  }

  function apiJson(relPath, method, bodyObj) {
    const opts = { method };
    if (bodyObj !== undefined) {
      opts.headers = { "Content-Type": "application/json" };
      opts.body = JSON.stringify(bodyObj);
    }
    return apiRequest(relPath, opts);
  }

  function formatDurationHms(totalSeconds) {
    if (typeof totalSeconds !== "number" || !Number.isFinite(totalSeconds) || totalSeconds < 0) {
      return "--:--:--";
    }
    const clamped = Math.max(0, Math.floor(totalSeconds));
    const hours = Math.floor(clamped / 3600);
    const minutes = Math.floor((clamped % 3600) / 60);
    const seconds = clamped % 60;
    const pad2 = (n) => String(n).padStart(2, "0");
    return `${String(hours).padStart(2, "0")}:${pad2(minutes)}:${pad2(seconds)}`;
  }

  function readinessBadgeInfo(readinessState) {
    switch (readinessState) {
      case "herald_installed":
        return { label: "Herald Installed", cls: "badge badge-ok" };
      case "homebrew_root_ready":
        return { label: "Homebrew Root Ready", cls: "badge badge-ok" };
      case "devmode_ready":
        return { label: "DevMode Ready", cls: "badge badge-ok" };
      case "devmode_key_needed":
        return { label: "DevMode Key Needed", cls: "badge badge-warn" };
      case "devmode_off":
        return { label: "DevMode Off", cls: "badge badge-warn" };
      default:
        return { label: "Unreachable", cls: "badge badge-err" };
    }
  }

  // The same three lines the CLI prints after `status`, `install` and `update`, so a finished
  // install is never mistaken for ongoing Developer Mode upkeep. Older servers that return only the
  // booleans get the same labels without the details.
  function statusSummaryLines(result) {
    if (!result || typeof result !== "object") {
      return [];
    }
    if (Array.isArray(result.statusLines)) {
      const lines = result.statusLines.filter((line) => typeof line === "string" && line.length > 0);
      if (lines.length > 0) {
        return lines;
      }
    }
    if (
      typeof result.installed !== "boolean" &&
      typeof result.autoRenewalActive !== "boolean" &&
      !Object.prototype.hasOwnProperty.call(result, "bootPersistenceEnabled")
    ) {
      return [];
    }
    const mode = result.mode || (result.profile && result.profile.mode) || null;
    let renewal = "inactive";
    if (result.autoRenewalActive === true) {
      renewal = "active";
    } else if (mode === "homebrew_root") {
      renewal = "not needed";
    }
    let boot = "off";
    if (result.bootPersistenceEnabled === true) {
      boot = "on";
    } else if (result.bootPersistenceEnabled === null) {
      boot = "not checked";
    }
    return [
      `Installed: ${result.installed === true ? "yes" : "not detected"}`,
      `Automatic DevMode renewal: ${renewal}`,
      `Boot persistence: ${boot}`,
    ];
  }

  function renderStatusSummary(container, result) {
    clearChildren(container);
    const lines = statusSummaryLines(result);
    container.classList.toggle("hidden", lines.length === 0);
    for (const line of lines) {
      const row = document.createElement("div");
      row.className = "status-line";
      row.textContent = line;
      container.appendChild(row);
    }
    return lines;
  }

  function clearPublicKey() {
    $("publicKeyPanel").classList.add("hidden");
    $("rootPublicKey").value = "";
  }

  function switchAccessTab(mode) {
    closeUninstallConfirm(false);
    $("rootKey").value = "";
    state.selectedMode = mode === "homebrew_root" ? "homebrew_root" : "devmode";
    const isRoot = state.selectedMode === "homebrew_root";
    $("tabDevMode").classList.toggle("active", !isRoot);
    $("tabDevMode").setAttribute("aria-selected", String(!isRoot));
    $("tabRooted").classList.toggle("active", isRoot);
    $("tabRooted").setAttribute("aria-selected", String(isRoot));
    $("panelDevMode").classList.toggle("hidden", isRoot);
    $("panelRooted").classList.toggle("hidden", !isRoot);
    $("elevateAfterInstall").checked = false;
    $("installInitdAfterInstall").checked = false;
    clearPublicKey();
    showUpdateChoice();
  }

  function selectTv(entry) {
    closeUninstallConfirm(false);
    const host = entry.host || (entry.profile && entry.profile.host) || "";
    const tvId = entry.tvId || entry.id || (entry.profile && entry.profile.id) || "";
    const mode = entry.mode || (entry.profile && entry.profile.mode) ||
      (entry.readinessState === "homebrew_root_ready" || entry.transportState === "homebrew_root_ready"
        ? "homebrew_root"
        : "devmode");

    const prevHost = state.selectedHost;
    state.selectedHost = host;
    state.selectedTvId = tvId;
    if (prevHost && prevHost !== host) {
      clearBootstrapSecretTimer();
      const pairEl = $("pairPanel");
      if (pairEl) {
        clearChildren(pairEl);
      }
    }
    if (host) {
      $("manualIp").value = host;
      $("devModeHost").value = host;
      $("rootHost").value = host;
    }
    $("heraldPort").value = String(entry.profile?.heraldPort || entry.heraldPort || 7979);
    $("rootSshPort").value = String((mode === "homebrew_root" && entry.profile?.sshPort) || 22);
    $("devModeSshPort").value = String((mode === "devmode" && entry.profile?.sshPort) || 9922);
    switchAccessTab(mode);
    showUpdateChoice();
    renderTvList();
    updateDevModeCountdown();
    if (entry.readinessState) {
      state.lastProbe = entry;
      renderReadiness(entry);
      renderPairPanel(entry.herald, host, { heraldPort: entry.heraldPort });
    }
  }

  function selectedEnrollmentId(host, mode) {
    return state.savedTvs.find(tv => tv.id === state.selectedTvId && tv.host === host && tv.mode === mode)?.id;
  }

  function readyForInstall() {
    const rooted = state.selectedMode === "homebrew_root";
    const saved = state.savedTvs.find(tv => tv.id === state.selectedTvId);
    const input = $(rooted ? "rootSshPort" : "devModeSshPort");
    const host = $(rooted ? "rootHost" : "devModeHost").value.trim();
    const expectedPort = saved?.sshPort || (rooted ? 22 : 9922);
    if ((saved && saved.mode !== state.selectedMode) ||
        (host && host !== (saved?.host || getSelectedTarget())) ||
        input.validity?.badInput || (input.value && Number(input.value) !== expectedPort) ||
        Number($("heraldPort").value || 7979) !== (saved?.heraldPort || 7979) ||
        (rooted && $("rootKey").files?.length)) {
      showProgress(0, "Save the TV, SSH port and key in Step 2 before installing.", [], "err");
      return false;
    }
    return true;
  }

  function getSelectedTarget() {
    if (state.selectedTvId) {
      return state.selectedTvId;
    }
    const manual = $("manualIp").value.trim();
    if (manual) {
      return manual;
    }
    return state.selectedMode === "homebrew_root"
      ? $("rootHost").value.trim()
      : $("devModeHost").value.trim();
  }

  function renderTvList() {
    const container = $("tvList");
    clearChildren(container);

    const byHost = new Map();
    for (const tv of state.discoveredTvs) {
      if (tv && tv.host) {
        byHost.set(tv.host, tv);
      }
    }
    const items = [];
    const savedHosts = new Set();
    for (const saved of state.savedTvs) {
      if (!saved || !saved.host) {
        continue;
      }
      savedHosts.add(saved.host);
      items.push({
        ...byHost.get(saved.host), host: saved.host, tvId: saved.id,
        profile: saved, devMode: saved.devMode, mode: saved.mode,
      });
    }

    for (const tv of byHost.values()) if (!savedHosts.has(tv.host)) items.push(tv);
    if (items.length === 0) {
      const empty = document.createElement("p");
      empty.className = "muted";
      empty.textContent = "No LG TVs discovered or saved yet. Click 'Scan LAN for LG TVs' or enter an IP above.";
      container.appendChild(empty);
      return;
    }

    for (const item of items) {
      const row = document.createElement("div");
      const isSelected = state.selectedTvId ? item.tvId === state.selectedTvId : item.host === state.selectedHost;
      row.className = isSelected ? "tv-item selected" : "tv-item";

      const main = document.createElement("div");
      main.className = "tv-item-main";
      const title = document.createElement("strong");
      const displayName = (item.profile && item.profile.name) || item.host;
      title.textContent = displayName === item.host ? item.host : `${displayName} (${item.host})`;
      main.appendChild(title);

      const meta = document.createElement("span");
      meta.className = "muted";
      const parts = [];
      if (item.tvId) {
        parts.push(`ID: ${item.tvId}`);
      }
      if (item.profile && item.profile.mode) {
        parts.push(`Mode: ${item.profile.mode}`);
      }
      if (item.profile && item.profile.hasKey) {
        parts.push("SSH Key Stored");
      }
      if (item.devMode && item.devMode.remainTimeText) {
        parts.push(`DevMode Timer: ${item.devMode.remainTimeText}`);
      }
      meta.textContent = parts.join(" • ") || "Discovered on LAN";
      main.appendChild(meta);

      const actions = document.createElement("div");
      actions.className = "tv-item-actions";

      if (item.readinessState) {
        const badgeInfo = readinessBadgeInfo(item.readinessState);
        const badge = document.createElement("span");
        badge.className = badgeInfo.cls;
        badge.textContent = badgeInfo.label;
        actions.appendChild(badge);
      } else if (item.profile) {
        const badge = document.createElement("span");
        badge.className = "badge badge-muted";
        badge.textContent = "Saved";
        actions.appendChild(badge);
      }

      if (item.tvId) {
        const delBtn = document.createElement("button");
        delBtn.type = "button";
        delBtn.className = "btn btn-danger btn-small";
        delBtn.textContent = "Forget";
        delBtn.addEventListener("click", async (ev) => {
          ev.stopPropagation();
          closeUninstallConfirm(false);
          try {
            await apiRequest(`./api/tvs/${encodeURIComponent(item.tvId)}`, { method: "DELETE" });
            if (state.selectedTvId === item.tvId) {
              state.selectedTvId = "";
            }
            await refreshSavedTvs();
            await refreshDevModeStatus();
            refreshAutomaticUpdates();
          } catch (err) {
            setStatus($("actionStatusMsg"), err.message, "err");
          }
        });
        actions.appendChild(delBtn);
      }

      row.appendChild(main);
      row.appendChild(actions);
      row.addEventListener("click", () => selectTv(item));
      container.appendChild(row);
    }
  }

  function renderReadiness(probe) {
    const panel = $("readinessPanel");
    if (!probe) {
      panel.classList.add("hidden");
      return;
    }
    clearChildren(panel);
    panel.classList.remove("hidden", "ok", "warn", "err");

    if (
      probe.readinessState === "herald_installed" ||
      probe.readinessState === "devmode_ready" ||
      probe.readinessState === "homebrew_root_ready"
    ) {
      panel.classList.add("ok");
    } else if (probe.readinessState === "unreachable") {
      panel.classList.add("err");
    } else {
      panel.classList.add("warn");
    }

    const heading = document.createElement("strong");
    heading.textContent = `${probe.host} · ${readinessBadgeInfo(probe.readinessState).label}`;
    panel.appendChild(heading);

    const ports = document.createElement("div");
    ports.className = "port-grid";
    const portItems = [
      ["SSAP 3000/3001", Boolean(probe.ssap && probe.ssap.reachable)],
      ["Key Server 9991", Boolean(probe.keyServer && probe.keyServer.hasEncryptedPem)],
      ["DevMode SSH 9922", Boolean(probe.sshDevMode && probe.sshDevMode.open)],
      ["Homebrew SSH 22", Boolean(probe.sshRoot && probe.sshRoot.open)],
      ["Herald " + (probe.heraldPort || 7979), Boolean(probe.herald && probe.herald.ok)],
    ];
    for (const [label, open] of portItems) {
      const chip = document.createElement("span");
      chip.className = open ? "badge badge-ok" : "badge badge-muted";
      chip.textContent = `${label}: ${open ? "OPEN" : "closed"}`;
      ports.appendChild(chip);
    }
    panel.appendChild(ports);

    const summary = document.createElement("div");
    summary.className = "status-summary";
    summary.setAttribute("aria-label", "Installer status");
    if (renderStatusSummary(summary, probe).length > 0) {
      panel.appendChild(summary);
    }

    if (Array.isArray(probe.guidanceSteps) && probe.guidanceSteps.length > 0) {
      const list = document.createElement("ol");
      for (const step of probe.guidanceSteps) {
        const li = document.createElement("li");
        li.textContent = step;
        list.appendChild(li);
      }
      panel.appendChild(list);
    }
  }

  function formatShortFingerprint(sha256) {
    if (typeof sha256 !== "string" || sha256.length < 16) {
      return "";
    }
    const upper = sha256.slice(0, 16).toUpperCase();
    return `${upper.slice(0, 4)}-${upper.slice(4, 8)}-${upper.slice(8, 12)}-${upper.slice(12, 16)}`;
  }

  function clearBootstrapSecretTimer() {
    if (state.bootstrapClearTimer !== null) {
      if (typeof clearTimeout === "function") {
        clearTimeout(state.bootstrapClearTimer);
      }
      state.bootstrapClearTimer = null;
    }
  }

  function renderPairPanel(herald, host, extra) {
    const panel = $("pairPanel");
    clearBootstrapSecretTimer();
    clearChildren(panel);
    panel.classList.remove("ok", "warn", "err");
    const info = extra && typeof extra === "object" ? extra : {};
    if (info.receiverStatus === "not_applicable") {
      const message = document.createElement("p");
      message.textContent = "The Store preview has no receiver or pairing step.";
      panel.appendChild(message);
      return;
    }

    if (typeof info.bootstrapSecret === "string" && info.bootstrapSecret.length > 0) {
      const bootBox = document.createElement("div");
      bootBox.className = "fingerprint";
      const ttlSec = typeof info.bootstrapExpiresInSeconds === "number" && info.bootstrapExpiresInSeconds > 0
        ? Math.floor(info.bootstrapExpiresInSeconds)
        : 600;
      const ttlMin = Math.max(1, Math.round(ttlSec / 60));
      bootBox.textContent = `One-time Home Assistant pairing secret (shown once, expires in ~${ttlMin} min): ${info.bootstrapSecret}`;
      panel.appendChild(bootBox);
      if (typeof setTimeout === "function") {
        state.bootstrapClearTimer = setTimeout(() => {
          state.bootstrapClearTimer = null;
          if (bootBox.parentNode === panel) {
            bootBox.textContent = "One-time Home Assistant pairing secret expired and was cleared.";
          }
        }, ttlSec * 1000);
      }
    }

    const receiverPort = info.heraldPort || herald?.port || 7979;
    if (!herald || !herald.ok) {
      panel.classList.add("warn");
      const p = document.createElement("p");
      p.className = "muted";
      let pingDetail = "";
      if (info.servicePing && !info.servicePing.ok) {
        if (info.servicePing.permissionDenied) {
          pingDetail = " SSH service ping was denied by Developer Mode (normal for private Luna methods).";
        } else if (info.servicePing.error) {
          pingDetail = ` Service ping: ${info.servicePing.error}.`;
        }
      }
      p.textContent = host
        ? `Herald on ${host}:${receiverPort} has not verified yet (${(herald && herald.error) || "not running"}).${pingDetail} Launch Herald on the TV (or click Launch Herald on TV below) and click Check TV.`
        : "Install or check a TV running Herald for webOS to inspect its verified TLS SHA-256 fingerprint here.";
      panel.appendChild(p);
      return;
    }

    panel.classList.add("ok");
    const title = document.createElement("strong");
    title.textContent = `Verified Herald Receiver (${herald.edition || "webos"} v${herald.version || "?"}) on ${host}:${receiverPort}`;
    panel.appendChild(title);

    const shortFp = formatShortFingerprint(herald.certSha256);
    const fp = document.createElement("div");
    fp.className = "fingerprint";
    fp.textContent = shortFp
      ? `TLS Fingerprint: ${shortFp}  (SHA-256: ${herald.certSha256})`
      : `TLS SHA-256: ${herald.certSha256 || "n/a"}`;
    panel.appendChild(fp);

    const haHandoff = document.createElement("p");
    haHandoff.className = "muted";
    haHandoff.textContent = state.ingress
      ? `Home Assistant: make sure the Herald integration (separate from this installer add-on) is installed, then open Settings -> Devices & Services to accept the discovered TV or choose Add Integration -> Herald -> Add a TV with host ${host} (port ${receiverPort}) and verify the TLS fingerprint above.`
      : `Home Assistant: install the Herald integration, then open Settings -> Devices & Services -> Add Integration -> Herald -> Add a TV with host ${host} (port ${receiverPort}) and verify the TLS fingerprint above.`;
    panel.appendChild(haHandoff);

    const phoneHandoff = document.createElement("p");
    phoneHandoff.className = "muted";
    phoneHandoff.textContent =
      `Phone (Herald Companion): open Herald Companion on your phone on the same network, choose Add TV, and enter host ${host} (port ${receiverPort}). Your phone starts pairing and displays the QR code and 6-digit code on the TV.`;
    panel.appendChild(phoneHandoff);
  }

  function findDevModeRecordForSelected() {
    const tvs = (state.devModeHealth && Array.isArray(state.devModeHealth.tvs))
      ? state.devModeHealth.tvs
      : [];
    if (state.selectedTvId) {
      const byId = tvs.find((t) => t.id === state.selectedTvId);
      if (byId) {
        return byId;
      }
    }
    if (state.selectedHost) {
      const byHost = tvs.find((t) => t.host === state.selectedHost);
      if (byHost) {
        return byHost;
      }
    }
    return tvs.find((t) => t.mode === "devmode") || null;
  }

  function updateDevModeCountdown() {
    const valueEl = $("devModeCountdown");
    const metaEl = $("devModeMeta");
    const rec = findDevModeRecordForSelected();

    valueEl.classList.remove("warn", "err");
    if (!rec || !rec.devMode) {
      valueEl.textContent = "--:--:--";
      metaEl.textContent = "Pair an LG TV in Developer Mode to track and automatically renew its 999-hour timer.";
      return;
    }

    const dm = rec.devMode;
    let liveRemaining = null;
    if (typeof dm.remainSeconds === "number" && Number.isFinite(dm.remainSeconds)) {
      let elapsed = 0;
      if (dm.lastCheckedUtc) {
        const checkedMs = Date.parse(dm.lastCheckedUtc);
        if (Number.isFinite(checkedMs)) {
          elapsed = Math.max(0, Math.floor((Date.now() - checkedMs) / 1000));
        }
      }
      liveRemaining = Math.max(0, dm.remainSeconds - elapsed);
    }

    valueEl.textContent = liveRemaining !== null
      ? formatDurationHms(liveRemaining)
      : (dm.remainTimeText || "--:--:--");

    if (dm.lastStatus === "expired" || dm.lastStatus === "error") {
      valueEl.classList.add("err");
    } else if (liveRemaining !== null && liveRemaining < 172800) {
      valueEl.classList.add("warn");
    }

    const details = [`TV: ${rec.name || rec.id} (${rec.host})`];
    details.push(`Token: ${dm.hasSessionToken ? "Stored" : "Not synced"}`);
    if (dm.lastStatus) {
      details.push(`Status: ${dm.lastStatus}`);
    }
    if (dm.lastRenewedUtc) {
      details.push(`Last renewed: ${dm.lastRenewedUtc}`);
    }
    if (state.devModeHealth && state.devModeHealth.intervalHours) {
      details.push(`Auto-renew every ${state.devModeHealth.intervalHours}h`);
    }
    if (dm.lastError) {
      details.push(`Error: ${dm.lastError}`);
    }
    metaEl.textContent = details.join(" • ");
  }

  async function refreshInfo() {
    const info = await apiRequest("./api/info");
    state.ingress = Boolean(info.ingress);
    state.defaultRepo = info.defaultRepo || "iwinties/herald";
    state.devModeHealth = info.devModeRenewal || null;

    $("modeBadge").textContent = state.ingress ? "Home Assistant Ingress" : "Standalone Local";
    $("hostIpBadge").textContent = `Host IP: ${(info.localAddresses && info.localAddresses[0]) || "local"}`;
    const renewBadge = $("renewBadge");
    if (info.devModeRenewal && info.devModeRenewal.running) {
      renewBadge.className = "badge badge-ok";
      renewBadge.textContent = `Auto-Renew: Every ${info.devModeRenewal.intervalHours}h`;
    } else {
      renewBadge.className = "badge badge-muted";
      renewBadge.textContent = "Auto-Renew: Idle";
    }
    if (!$("releaseRepo").value.trim()) {
      $("releaseRepo").value = state.defaultRepo;
    }
    updateDevModeCountdown();
  }

  async function refreshSavedTvs() {
    const data = await apiRequest("./api/tvs");
    state.savedTvs = Array.isArray(data.tvs) ? data.tvs : [];
    if (!state.selectedTvId && state.savedTvs.length > 0) {
      selectTv({
        tvId: state.savedTvs[0].id,
        host: state.savedTvs[0].host,
        profile: state.savedTvs[0],
        devMode: state.savedTvs[0].devMode,
      });
    } else {
      renderTvList();
    }
    showUpdateChoice();
  }

  async function refreshDevModeStatus() {
    const health = await apiRequest("./api/devmode/status");
    state.devModeHealth = health;
    updateDevModeCountdown();
  }

  function showProgress(pct, label, events, statusKind) {
    $("progressWrap").classList.remove("hidden");
    const bar = $("progressBar");
    bar.style.width = `${Math.max(0, Math.min(100, pct))}%`;
    bar.classList.remove("ok", "err");
    if (statusKind === "ok") {
      bar.classList.add("ok");
    } else if (statusKind === "err") {
      bar.classList.add("err");
    }
    $("progressLabel").textContent = label || "";
    if (statusKind !== "ok") {
      // A new, running or failed job never shows the status of an earlier install.
      renderStatusSummary($("installStatusLines"), null);
    }
    const lines = (events || []).map((e) => `[${e.stage}] ${e.message}`);
    $("progressLog").textContent = lines.join("\n");
  }

  function stopJobPolling() {
    state.activeJobPollGen += 1;
    if (state.activeJobTimer !== null) {
      clearInterval(state.activeJobTimer);
      state.activeJobTimer = null;
    }
  }

  function pollJob(jobId) {
    stopJobPolling();
    const myGen = state.activeJobPollGen;
    let pollInFlight = false;
    const stageProgress = {
      resolve_tv: 10,
      resolve_ipk: 25,
      inspect_ipk: 40,
      ssh_install: 65,
      homebrew_elevate: 75,
      homebrew_initd: 82,
      devmode_sync_token: 85,
      ssh_launch: 90,
      service_ping: 92,
      herald_probe: 95,
      done: 100,
    };

    const tick = async () => {
      if (pollInFlight || myGen !== state.activeJobPollGen) {
        return;
      }
      pollInFlight = true;
      try {
        const data = await apiRequest(`./api/jobs/${encodeURIComponent(jobId)}`);
        if (myGen !== state.activeJobPollGen) {
          return;
        }
        const job = data.job;
        const lastEv = job.events && job.events.length > 0 ? job.events[job.events.length - 1] : null;
        const pct = job.status === "done"
          ? 100
          : (lastEv && stageProgress[lastEv.stage]) || 20;

        if (job.status === "done") {
          stopJobPolling();
          const result = job.result;
          const message = result?.attention || ({
            verified: "Receiver installed and verified over HTTPS.",
            not_applicable: "Store preview installed. This profile has no receiver.",
            not_checked: "Package installed. Receiver startup was not requested.",
            pending: "Package installed. Check receiver startup.",
          }[result?.receiverStatus] || "Package installed.");
          const needsAttention = result?.attention || ["attention", "repair"].includes(result?.updateStatus);
          showProgress(100, message + updateMessage(result?.updateStatus), job.events, needsAttention ? "warn" : "ok");
          refreshAutomaticUpdates();
          renderStatusSummary($("installStatusLines"), job.result);
          if (job.result && (job.result.receiverStatus || job.result.herald || job.result.bootstrapSecret)) {
            renderPairPanel(job.result.herald, job.result.host, {
              receiverStatus: job.result.receiverStatus,
              servicePing: job.result.servicePing || null,
              bootstrapSecret: job.result.bootstrapSecret || null,
              bootstrapExpiresInSeconds: job.result.bootstrapExpiresInSeconds || null,
            });
          }
          await refreshSavedTvs();
          await refreshDevModeStatus();
        } else if (job.status === "failed") {
          stopJobPolling();
          showProgress(pct, `Install failed (${job.errorCode || "ERROR"}): ${job.error || "Unknown error"}`, job.events, "err");
        } else {
          showProgress(pct, (lastEv && lastEv.message) || "Installing Herald…", job.events, null);
        }
      } catch (err) {
        if (myGen !== state.activeJobPollGen) {
          return;
        }
        stopJobPolling();
        showProgress(0, `Lost job status: ${err.message}`, [], "err");
      } finally {
        pollInFlight = false;
      }
    };

    tick();
    state.activeJobTimer = setInterval(tick, 900);
  }

  function bindEvents() {
    if (!window.isSecureContext) {
      $("rootKey").disabled = true;
      $("rootKeyHelp").textContent = "Private key upload needs HTTPS or localhost. Choose Create TV key to generate a key inside this installer and copy only the public line to your TV.";
    }
    $("tabDevMode").addEventListener("click", () => switchAccessTab("devmode"));
    $("tabRooted").addEventListener("click", () => switchAccessTab("homebrew_root"));
    $("ipkProfile").addEventListener("change", showUpdateChoice);

    $("scanBtn").addEventListener("click", async () => {
      $("scanBtn").disabled = true;
      try {
        const res = await apiJson("./api/scan", "POST", { timeoutMs: 4000 });
        state.discoveredTvs = Array.isArray(res.tvs) ? res.tvs : [];
        if (Array.isArray(res.savedTvs)) {
          state.savedTvs = res.savedTvs;
        }
        renderTvList();
        if (state.discoveredTvs.length > 0) {
          selectTv(state.discoveredTvs[0]);
        }
      } catch (err) {
        setStatus($("pairStatusMsg"), err.message, "err");
      } finally {
        $("scanBtn").disabled = false;
      }
    });

    $("probeBtn").addEventListener("click", async () => {
      const host = $("manualIp").value.trim();
      if (!host) {
        return;
      }
      $("probeBtn").disabled = true;
      try {
        const tv = (state.selectedHost === host && state.selectedTvId) || host;
        const res = await apiJson("./api/probe", "POST", { tv });
        const existingIdx = state.discoveredTvs.findIndex((t) => t.host === res.host);
        if (existingIdx >= 0) {
          state.discoveredTvs[existingIdx] = res;
        } else {
          state.discoveredTvs.unshift(res);
        }
        selectTv(res);
      } catch (err) {
        setStatus($("pairStatusMsg"), err.message, "err");
      } finally {
        $("probeBtn").disabled = false;
      }
    });

    $("refreshTvsBtn").addEventListener("click", async () => {
      try {
        await refreshSavedTvs();
        await refreshDevModeStatus();
      } catch (err) {
        setStatus($("pairStatusMsg"), err.message, "err");
      }
    });

    $("pairKeyBtn").addEventListener("click", async () => {
      const host = $("devModeHost").value.trim() || $("manualIp").value.trim();
      const passphrase = $("devModePassphrase").value;
      const name = $("devModeName").value.trim() || undefined;
      const portField = $("devModeSshPort");
      const sshPort = Number(portField.value || 9922);
      if (portField.validity?.badInput || !Number.isInteger(sshPort) || sshPort < 1 || sshPort > 65535) {
        setStatus($("pairStatusMsg"), "Enter an SSH port between 1 and 65535.", "err");
        return;
      }
      if (!host || !passphrase) {
        setStatus($("pairStatusMsg"), "Enter both TV IP and the 6-character DevMode passphrase.", "err");
        return;
      }
      $("pairKeyBtn").disabled = true;
      setStatus($("pairStatusMsg"), "Fetching /webos_rsa and decrypting key locally…");
      try {
        const tvId = selectedEnrollmentId(host, "devmode");
        const res = await apiJson("./api/tvs/pair-key", "POST", { host, passphrase, name, sshPort, tvId, heraldPort: Number($("heraldPort").value || 7979) });
        $("devModePassphrase").value = "";
        state.selectedTvId = res.tvId;
        state.selectedHost = res.profile.host;
        setStatus(
          $("pairStatusMsg"),
          res.tokenSynced
            ? `Paired SSH key (${res.keyFingerprintSha256.slice(0, 12)}…) and synced DevMode session token.`
            : `Paired SSH key (${res.keyFingerprintSha256.slice(0, 12)}…). ${res.tokenSyncWarning || ""}`,
          "ok",
        );
        await refreshSavedTvs();
        await refreshDevModeStatus();
      } catch (err) {
        setStatus($("pairStatusMsg"), err.message, "err");
      } finally {
        $("pairKeyBtn").disabled = false;
      }
    });

    $("resetHostKeyBtn").addEventListener("click", async () => {
      const tv = getSelectedTarget();
      if (!tv) {
        setStatus($("pairStatusMsg"), "Select or enter a TV first.", "err");
        return;
      }
      try {
        const res = await apiJson("./api/tvs/reset-host-key", "POST", { tv });
        setStatus(
          $("pairStatusMsg"),
          res.reset ? `Cleared pinned SSH host key for ${res.tvId}.` : `No pinned host key found for ${res.tvId}.`,
          "ok",
        );
      } catch (err) {
        setStatus($("pairStatusMsg"), err.message, "err");
      }
    });

    $("renewNowBtn").addEventListener("click", async () => {
      const tv = getSelectedTarget();
      $("renewNowBtn").disabled = true;
      setStatus($("renewStatusMsg"), "Renewing LG Developer Mode session timer…");
      try {
        const body = tv
          ? { tv, syncTokenFromTv: $("syncTokenBeforeRenew").checked }
          : {};
        const res = await apiJson("./api/devmode/renew", "POST", body);
        if (res.status) {
          setStatus(
            $("renewStatusMsg"),
            res.ok
              ? `Timer renewed (${res.status.remainTimeText || "ok"}).`
              : `Renewal error: ${res.status.lastError || res.status.lastStatus}`,
            res.ok ? "ok" : "err",
          );
        } else if (res.sweep) {
          setStatus(
            $("renewStatusMsg"),
            `Sweep complete: renewed=${res.sweep.renewed.length}, skipped=${res.sweep.skipped.length}, failed=${res.sweep.failed.length}.`,
            res.sweep.failed.length === 0 ? "ok" : "err",
          );
        }
        await refreshDevModeStatus();
      } catch (err) {
        setStatus($("renewStatusMsg"), err.message, "err");
      } finally {
        $("renewNowBtn").disabled = false;
      }
    });

    $("refreshDevModeBtn").addEventListener("click", async () => {
      try {
        await refreshDevModeStatus();
        setStatus($("renewStatusMsg"), "Refreshed DevMode renewal status.", "ok");
      } catch (err) {
        setStatus($("renewStatusMsg"), err.message, "err");
      }
    });

    for (const id of ["rootHost", "manualIp", "rootSshPort"]) {
      $(id).addEventListener("input", () => {
        $("rootKey").value = "";
        clearPublicKey();
        closeUninstallConfirm(false);
      });
    }
    $("devModeHost").addEventListener("input", () => {
      closeUninstallConfirm(false);
    });
    $("testRootBtn").addEventListener("click", async () => {
      const tv = selectedEnrollmentId($("rootHost").value.trim(), "homebrew_root");
      const saved = state.savedTvs.find(item => item.id === tv);
      if (saved && ($("rootKey").files?.length || ($("rootSshPort").value &&
          Number($("rootSshPort").value) !== saved.sshPort))) {
        return setStatus($("rootStatusMsg"), "Save SSH changes before testing access.", "err");
      }
      if (!tv) return setStatus($("rootStatusMsg"), "Select or enroll a rooted TV first.", "err");
      $("testRootBtn").disabled = true;
      try {
        await apiJson("./api/tvs/test-root", "POST", { tv });
        setStatus($("rootStatusMsg"), "Root SSH verified for " + tv + ".", "ok");
      } catch (err) {
        setStatus($("rootStatusMsg"), err.message, "err");
      } finally {
        $("testRootBtn").disabled = false;
      }
    });
    $("generateRootBtn").addEventListener("click", () => enrollRoot(true));
    $("enrollRootBtn").addEventListener("click", () => enrollRoot(false));
    async function enrollRoot(generate) {
      const host = $("rootHost").value.trim() || $("manualIp").value.trim();
      const name = $("rootName").value.trim() || undefined;
      const input = $("rootSshPort");
      const sshPort = input.value === "" ? undefined : Number(input.value);
      if (input.validity?.badInput || (sshPort !== undefined && (!Number.isInteger(sshPort) || sshPort < 1 || sshPort > 65535))) {
        setStatus($("rootStatusMsg"), "Enter an SSH port between 1 and 65535.", "err");
        return;
      }
      if (!host) {
        setStatus($("rootStatusMsg"), "Enter the rooted TV IP address.", "err");
        return;
      }
      $("enrollRootBtn").disabled = $("generateRootBtn").disabled = true;
      try {
        const file = $("rootKey").files?.[0];
        if (file && generate) throw new Error("Clear the selected file before creating a new key.");
        const body = { host, name, sshPort, tvId: selectedEnrollmentId(host, "homebrew_root"),
          heraldPort: Number($("heraldPort").value || 7979), authMode: generate ? "generate" : "root_none" };
        if (file) {
          if (!window.isSecureContext) throw new Error("Use HTTPS or localhost to upload a private key.");
          if (file.size > 32768) throw new Error("SSH private key exceeds 32 KiB.");
          body.authMode = "key";
          body.privateKey = await file.text();
        }
        const res = await apiJson("./api/tvs/enroll-root", "POST", body);
        state.selectedTvId = res.tvId;
        state.selectedHost = res.profile.host;
        $("rootHost").value = res.profile.host;
        $("rootPublicKey").value = res.publicKey || "";
        $("publicKeyPanel").classList.toggle("hidden", !res.publicKey);
        $("rootSshPort").value = String(res.profile.sshPort);
        setStatus($("rootStatusMsg"), `Saved rooted TV ${res.tvId} (${res.profile.host}:${res.profile.sshPort})${res.profile.authMode === "key" ? " with SSH key" : ""}. Choose Test Root SSH to verify access.`, "warn");
        await refreshSavedTvs();
      } catch (err) {
        setStatus($("rootStatusMsg"), err.message, "err");
      } finally {
        $("rootKey").value = "";
        $("enrollRootBtn").disabled = $("generateRootBtn").disabled = false;
      }
    }

    $("elevateNowBtn").addEventListener("click", async () => {
      const tv = getSelectedTarget();
      if (!tv) {
        setStatus($("rootStatusMsg"), "Select or enroll a rooted TV first.", "err");
        return;
      }
      $("elevateNowBtn").disabled = true;
      setStatus($("rootStatusMsg"), "Running elevate-service and installing init.d boot script…");
      try {
        const res = await apiJson("./api/tv/elevate", "POST", { tv, installInitd: true });
        setStatus($("rootStatusMsg"), res.attention || res.initd?.message ||
          `Service elevated on ${res.host}. ${res.initd?.statusOutput || "Boot status unknown"}.`, res.attention ? "warn" : "ok");
      } catch (err) {
        setStatus($("rootStatusMsg"), err.message, "err");
      } finally {
        $("elevateNowBtn").disabled = false;
      }
    });

    $("installReleaseBtn").addEventListener("click", async () => {
      closeUninstallConfirm(false);
      if (!readyForInstall()) return;
      const tv = getSelectedTarget();
      if (!tv) {
        showProgress(0, "Select or enter a target TV in Step 1 or Step 2 first.", [], "err");
        return;
      }
      const payload = {
        tv,
        mode: state.selectedMode,
        profile: $("ipkProfile").value,
        repo: $("releaseRepo").value.trim() || state.defaultRepo,
        autoUpdates: $("autoUpdates").checked,
        launch: $("launchAfterInstall").checked,
        elevate: $("elevateAfterInstall").checked,
        installInitd: $("installInitdAfterInstall").checked,
      };
      const tag = $("releaseTag").value.trim();
      if (tag) {
        payload.tag = tag;
      }
      const sha256 = $("expectedSha256").value.trim();
      if (sha256) {
        payload.sha256 = sha256;
      }
      try {
        showProgress(5, "Starting GitHub Release install job…", [], null);
        const res = await apiJson("./api/install", "POST", payload);
        pollJob(res.jobId);
      } catch (err) {
        showProgress(0, err.message, [], "err");
      }
    });

    $("localIpkInput").addEventListener("change", async (ev) => {
      closeUninstallConfirm(false);
      const file = ev.target.files && ev.target.files[0];
      ev.target.value = "";
      if (!file) {
        return;
      }
      const tv = getSelectedTarget();
      if (!tv) {
        showProgress(0, "Select or enter a target TV before uploading an .ipk.", [], "err");
        return;
      }
      if (!readyForInstall()) return;
      const form = new FormData();
      form.append("profile", $("ipkProfile").value);
      form.append("tv", tv);
      form.append("mode", state.selectedMode);
      form.append("launch", String($("launchAfterInstall").checked));
      form.append("elevate", String($("elevateAfterInstall").checked));
      form.append("installInitd", String($("installInitdAfterInstall").checked));
      const sha256 = $("expectedSha256").value.trim();
      if (sha256) {
        form.append("sha256", sha256);
      }
      form.append("ipk", file, file.name);

      try {
        showProgress(5, `Uploading ${file.name}…`, [], null);
        const res = await apiRequest("./api/install", { method: "POST", body: form });
        pollJob(res.jobId);
      } catch (err) {
        showProgress(0, err.message, [], "err");
      }
    });

    $("launchBtn").addEventListener("click", async () => {
      closeUninstallConfirm(false);
      const tv = getSelectedTarget();
      if (!tv) {
        setStatus($("actionStatusMsg"), "Select or enter a TV first.", "err");
        return;
      }
      try {
        const res = await apiJson("./api/tv/launch", "POST", { tv });
        setStatus($("actionStatusMsg"), `Launched ${res.appId} on ${res.host}.`, "ok");
      } catch (err) {
        setStatus($("actionStatusMsg"), err.message, "err");
      }
    });

    $("actionStatusMsg").setAttribute("role", "status");
    $("uninstallBtn").setAttribute("aria-expanded", "false");
    $("uninstallBtn").addEventListener("click", () => {
      if (uninstallInFlight) {
        return;
      }
      const tv = getSelectedTarget();
      if (!tv) {
        closeUninstallConfirm(false);
        setStatus($("actionStatusMsg"), "Select or enter a TV first.", "err");
        return;
      }
      openUninstallConfirm(tv);
    });
  }

  function describeUninstallTarget(tv) {
    const byId = state.savedTvs.find((item) => item && item.id === tv);
    const hostMatches = byId ? [] : state.savedTvs.filter((item) => item && item.host === tv);
    const saved = byId || (hostMatches.length === 1 ? hostMatches[0] : null);
    if (saved && saved.name && saved.host) {
      return `${saved.name} (${saved.host})`;
    }
    if (saved && saved.host && saved.host !== tv) {
      return `${tv} (${saved.host})`;
    }
    return tv;
  }

  function closeUninstallConfirm(restoreFocus) {
    pendingUninstallTarget = null;
    if (!uninstallConfirmPanel) {
      return;
    }
    const wasOpen = !uninstallConfirmPanel.panel.classList.contains("hidden");
    uninstallConfirmPanel.panel.classList.add("hidden");
    const trigger = $("uninstallBtn");
    if (trigger) {
      trigger.setAttribute("aria-expanded", "false");
      if (restoreFocus && wasOpen && typeof trigger.focus === "function") {
        trigger.focus();
      }
    }
  }

  function cancelUninstall() {
    closeUninstallConfirm(true);
    setStatus($("actionStatusMsg"), "Uninstall canceled.");
  }

  async function executeConfirmedUninstall() {
    if (uninstallInFlight) {
      return;
    }
    const pending = pendingUninstallTarget;
    if (!pending) return;
    const tv = getSelectedTarget();
    // A profile may have been refreshed in place while its confirmation was open.
    if (tv !== pending.tv || describeUninstallTarget(tv) !== pending.label) {
      closeUninstallConfirm(true);
      setStatus($("actionStatusMsg"), "The selected TV changed. Check the TV before removing Herald.", "warn");
      return;
    }
    uninstallInFlight = true;
    closeUninstallConfirm(false);
    const trigger = $("uninstallBtn");
    if (trigger) {
      trigger.disabled = true;
    }
    setStatus($("actionStatusMsg"), "Uninstalling Herald…");
    try {
      const res = await apiJson("./api/tv/uninstall", "POST", { tv });
      setStatus($("actionStatusMsg"), res.attention || `Uninstalled ${res.appId} from ${res.host}.`, res.attention ? "warn" : "ok");
      refreshAutomaticUpdates();
    } catch (err) {
      setStatus($("actionStatusMsg"), err.message, "err");
    } finally {
      uninstallInFlight = false;
      if (trigger) {
        trigger.disabled = false;
      }
    }
  }

  function ensureUninstallConfirmPanel() {
    if (uninstallConfirmPanel) {
      return uninstallConfirmPanel;
    }
    const panel = document.createElement("div");
    panel.id = "uninstallConfirmPanel";
    panel.className = "callout warn hidden";
    panel.setAttribute("role", "alertdialog");
    panel.setAttribute("aria-labelledby", "uninstallConfirmTitle");
    panel.setAttribute("aria-describedby", "uninstallConfirmMessage");

    const title = document.createElement("strong");
    title.id = "uninstallConfirmTitle";
    panel.appendChild(title);

    const message = document.createElement("p");
    message.id = "uninstallConfirmMessage";
    message.textContent = UNINSTALL_WARNING;
    panel.appendChild(message);

    const actions = document.createElement("div");
    actions.className = "row row-wrap";

    const cancelBtn = document.createElement("button");
    cancelBtn.id = "cancelUninstallBtn";
    cancelBtn.type = "button";
    cancelBtn.className = "btn btn-primary";
    cancelBtn.textContent = "Cancel";
    cancelBtn.addEventListener("click", cancelUninstall);
    actions.appendChild(cancelBtn);

    const confirmBtn = document.createElement("button");
    confirmBtn.id = "confirmUninstallBtn";
    confirmBtn.type = "button";
    confirmBtn.className = "btn btn-danger";
    confirmBtn.textContent = "Remove Herald";
    confirmBtn.addEventListener("click", executeConfirmedUninstall);
    actions.appendChild(confirmBtn);

    panel.appendChild(actions);
    panel.addEventListener("keydown", (ev) => {
      if (ev && ev.key === "Escape") {
        if (typeof ev.preventDefault === "function") {
          ev.preventDefault();
        }
        cancelUninstall();
      }
    });

    const statusEl = $("actionStatusMsg");
    if (statusEl && statusEl.parentNode && typeof statusEl.parentNode.insertBefore === "function") {
      statusEl.parentNode.insertBefore(panel, statusEl);
    } else {
      const step4 = $("step4");
      if (step4 && typeof step4.appendChild === "function") {
        step4.appendChild(panel);
      }
    }

    uninstallConfirmPanel = { panel, title, message, cancelBtn, confirmBtn };
    return uninstallConfirmPanel;
  }

  function openUninstallConfirm(tv) {
    const ui = ensureUninstallConfirmPanel();
    const label = describeUninstallTarget(tv);
    pendingUninstallTarget = { tv, label };
    ui.title.textContent = `Uninstall Herald from ${label}?`;
    ui.message.textContent = UNINSTALL_WARNING;
    ui.panel.classList.remove("hidden");
    setStatus($("actionStatusMsg"), "");
    const trigger = $("uninstallBtn");
    if (trigger) {
      trigger.setAttribute("aria-controls", "uninstallConfirmPanel");
      trigger.setAttribute("aria-expanded", "true");
    }
    if (typeof ui.cancelBtn.focus === "function") {
      ui.cancelBtn.focus();
    }
  }

  let savedOptOuts = [];
  let refreshAutomaticUpdates = () => {};
  const installChoices = new Map();

  function showUpdateChoice() {
    const input = $("autoUpdates");
    const target = getSelectedTarget();
    const off = savedOptOuts.some(item => item.tv === target || item.host === target);
    const repo = ($("releaseRepo").value.trim() || state.defaultRepo).toLowerCase();
    const store = $("ipkProfile").value === "store";
    $("installReleaseBtn").disabled = store && repo === "iwinties/herald";
    for (const id of ["elevateAfterInstall", "installInitdAfterInstall"]) {
      $(id).disabled = store || state.selectedMode !== "homebrew_root";
      if ($(id).disabled) $(id).checked = false;
    }
    const pinned = $("releaseTag").value.trim() || repo !== "iwinties/herald" || $("expectedSha256").value.trim() || store;
    input.disabled = Boolean(off || pinned);
    input.checked = !input.disabled && installChoices.get(target) !== false;
    $("autoUpdateHint").textContent = off
      ? "Off for this TV. Choose Enable for selected TV below to resume."
      : pinned ? "A custom package pauses automatic updates for this TV."
      : "On by default for official releases. Checks Developer Mode TVs every minute and can start the background receiver. Local or pinned packages pause both.";
  }

  function updateMessage(status) {
    if (status === "enabled") return " Daily updates are on.";
    if (status === "repair") return " Updates remain paused. Check startup and boot settings before re-enabling them.";
    if (status === "off") return " Automatic updates are off.";
    return status ? " Check Automatic TV updates below to verify access." : "";
  }

  function bindAutomaticUpdates() {
    const notice = $("updateNotice");
    const list = $("updateList");
    const enable = $("enableUpdates");
    const refresh = $("refreshUpdates");
    const format = ms => new Date(ms).toLocaleString(undefined, { dateStyle: "short", timeStyle: "short" });
    const recovery = {
      online: "Receiver online", recovered: "Receiver started and verified",
      waiting: "Waiting for TV and Developer Mode", retry: "Retrying background startup",
      cooldown: "Startup unconfirmed. Retrying in 30 minutes.",
      check: "Check Developer Mode, the installed app and receiver port."
    };
    const states = {
      scheduled: "First check queued", current: "Up to date", updated: "Update installed",
      boot_attention: "Open Homebrew Channel on the TV and check startup or failsafe mode. Cold restart and check Herald.",
      boot_staged: "Boot script updated. Cold restart the TV, then check Herald before opening it.",
      repair: "Updates paused. Check startup and boot settings, then turn updates off and on again.",
      pending: "Package installed. Verify receiver startup and boot settings.",
      retry: "Could not connect. Retrying later.", attention: "Check the TV and installer access.",
      waiting: "Update ready. Waiting until Herald shows nothing on the TV."
    };
    let busy = false;
    async function sync(change) {
      if (busy) return;
      busy = enable.disabled = refresh.disabled = true;
      notice.textContent = change ? "Saving…" : "Checking status…";
      try {
        const { updates, disabled = [] } = await apiJson("./api/auto-updates", change ? "POST" : "GET", change);
        savedOptOuts = disabled;
        if (change?.enabled) installChoices.delete(change.tv);
        showUpdateChoice();
        list.replaceChildren();
        notice.textContent = disabled.length
          ? "Off for " + disabled.map(item => item.host).join(", ") + ". Select a TV above to resume."
          : updates.length ? "" : "No scheduled TVs yet. Eligible TVs are added automatically.";
        for (const item of updates) {
          const row = document.createElement("div");
          row.className = "update-row";
          const details = document.createElement("div");
          const name = document.createElement("strong");
          name.textContent = item.host + " · Herald " + item.version + (item.profile ? " · " + item.profile : "");
          const when = document.createElement("div");
          when.className = "muted";
          when.textContent = item.status === "repair" ? "No check scheduled" :
            (item.lastCheck ? "Last check " + format(item.lastCheck) + " · " : "") +
              (item.nextCheck <= Date.now() ? "Due shortly" : "Next check " + format(item.nextCheck));
          const off = document.createElement("button");
          off.type = "button";
          off.className = "btn";
          off.textContent = "Turn off";
          off.setAttribute("aria-label", "Turn off automatic updates for " + item.host);
          off.addEventListener("click", () => sync({ tv: item.tv, enabled: false }));
          const verified = item.recovery === "recovered" || item.recovery === "online";
          const status = item.status === "pending" && verified ? "Package installed." : states[item.status];
          details.append(name, document.createElement("br"), status || "Check status", when);
          if (recovery[item.recovery]) details.append(document.createElement("br"), recovery[item.recovery]);
          row.append(details, off);
          list.append(row);
        }
      } catch (err) {
        notice.textContent = err.message;
      } finally {
        busy = enable.disabled = refresh.disabled = false;
      }
    }
    enable.addEventListener("click", () => {
      const tv = getSelectedTarget();
      if (!tv) {
        notice.textContent = "Select a TV in step 1 first.";
        return;
      }
      if (confirm("Enable daily Herald updates, including prereleases, for " + tv + "? On Developer Mode TVs the installer also checks every minute and can start the background receiver.")) {
        sync({ tv, enabled: true });
      }
    });
    refreshAutomaticUpdates = () => sync();
    refresh.addEventListener("click", refreshAutomaticUpdates);
    // Existing installations may be enrolled by the scheduler after this page opens.
    setInterval(() => { if (!document.hidden) sync(); }, 60_000);
    $("autoUpdates").addEventListener("change", () => {
      installChoices.set(getSelectedTarget(), $("autoUpdates").checked);
    });
    $("manualIp").addEventListener("input", () => {
      const host = $("manualIp").value.trim();
      if (host !== state.selectedHost) {
        state.selectedHost = host;
        // Step 2 must not keep the address of the TV that was selected before.
        $("devModeHost").value = host;
        $("rootHost").value = host;
        const matches = state.savedTvs.filter(tv => tv.host === host);
        state.selectedTvId = matches.length === 1 ? matches[0].id : "";
      }
    });
    for (const id of ["manualIp", "releaseRepo", "releaseTag", "ipkProfile", "expectedSha256"]) $(id).addEventListener("input", showUpdateChoice);
    sync();
  }

  async function init() {
    bindAutomaticUpdates();
    bindEvents();
    try {
      await refreshInfo();
      await refreshSavedTvs();
      await refreshDevModeStatus();
    } catch (err) {
      setStatus($("pairStatusMsg"), `Initialization error: ${err.message}`, "err");
    }
    setInterval(updateDevModeCountdown, 1000);
  }

  if (typeof document !== "undefined") {
    document.addEventListener("DOMContentLoaded", init);
  }

  // Node tests load this file in a sandbox; browsers have no `module`.
  if (typeof module === "object" && module !== null && module.exports) {
    module.exports = { bindAutomaticUpdates, bindEvents, statusSummaryLines, renderStatusSummary, renderReadiness, renderPairPanel, pollJob };
  }
})();
