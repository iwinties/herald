(() => {
  "use strict";

  const state = {
    info: null,
    tvs: [],
    selectedTv: null,
    pendingUninstallTvIp: null,
    uninstallInFlight: false,
    reinstallChoice: null,
    oauthFlowId: null,
    oauthFlowSeq: 0,
    oauthStartInFlight: false,
    oauthCompleteInFlight: 0,
    oauthPollTimer: null,
    jobPollTimer: null,
  };

  const $ = (id) => document.getElementById(id);

  function apiFetch(relPath, options = {}) {
    const headers = Object.assign({}, options.headers || {});
    if ((options.method || "GET").toUpperCase() === "POST") {
      headers["X-Herald-Wizard"] = "1";
    }
    return fetch(relPath, Object.assign({}, options, { headers }));
  }

  const ROTATION_WARNING = "The author certificate of this profile has expired or cannot be read.\n\n" +
    "Herald on your TV only accepts updates signed with that certificate. With a new one you have to remove Herald " +
    "from the TV first, which erases its pairings, settings and original Free limits.\n\n" +
    "If you have a backup ZIP with a valid certificate, choose Cancel and import it. Create a new certificate?";

  async function apiJson(relPath, method = "GET", body = null) {
    const opts = { method, headers: {} };
    if (body !== null) {
      opts.headers["Content-Type"] = "application/json";
      opts.body = JSON.stringify(body);
    }
    const resp = await apiFetch(relPath, opts);
    const data = await resp.json().catch(() => ({}));
    if (!resp.ok) {
      throw Object.assign(new Error(data.error || `HTTP ${resp.status}`), { code: data.code });
    }
    return data;
  }

  function escapeHtml(text) {
    return String(text ?? "")
      .replace(/&/g, "&amp;")
      .replace(/</g, "&lt;")
      .replace(/>/g, "&gt;")
      .replace(/"/g, "&quot;");
  }

  function readinessBadgeClass(code) {
    if (code === "Ready") return "badge-ok";
    if (code === "Unreachable" || code === "UnsupportedTizenVersion") return "badge-err";
    return "badge-warn";
  }

  function renderTvList() {
    const list = $("tvList");
    if (!state.tvs.length) {
      list.innerHTML = "";
      return;
    }
    list.innerHTML = state.tvs.map((tv) => {
      const selected = state.selectedTv && state.selectedTv.ip === tv.ip ? "selected" : "";
      const name = escapeHtml(tv.displayName || tv.ip);
      const stateName = escapeHtml(tv.readiness?.state || "Unknown");
      const meta = [
        tv.ip,
        tv.platformVersion ? `Tizen ${tv.platformVersion}` : null,
        tv.duid ? `DUID ${tv.duid}` : null,
      ].filter(Boolean).join(" · ");
      return `<div class="tv-item ${selected}" data-ip="${escapeHtml(tv.ip)}">
        <div><strong>${name}</strong><div class="muted">${escapeHtml(meta)}</div></div>
        <span class="badge ${readinessBadgeClass(tv.readiness?.state)}">${stateName}</span>
      </div>`;
    }).join("");

    list.querySelectorAll(".tv-item").forEach((el) => {
      el.addEventListener("click", () => {
        const ip = el.getAttribute("data-ip");
        const found = state.tvs.find((t) => t.ip === ip);
        if (found) selectTv(found);
      });
    });
  }

  function selectTv(tv) {
    if ($("manualIp").value.trim() !== tv.ip) $("reinstallMismatch").checked = false;
    if (state.pendingUninstallTvIp && state.pendingUninstallTvIp !== tv.ip) {
      closeUninstallConfirm();
    }
    state.selectedTv = tv;
    $("manualIp").value = tv.ip;
    showUpdateChoice();
    renderTvList();
    renderReadiness(tv);
    renderPairing(tv.heraldInfo, tv.ip);
    refreshCerts();
  }

  function renderReadiness(tv) {
    const panel = $("readinessPanel");
    if (!tv || !tv.readiness) {
      panel.classList.add("hidden");
      return;
    }
    panel.classList.remove("hidden", "ok", "warn", "err");
    const st = tv.readiness.state;
    panel.classList.add(st === "Ready" ? "ok" : (st === "Unreachable" || st === "UnsupportedTizenVersion" ? "err" : "warn"));

    const steps = (tv.readiness.instructions || [])
      .map((s) => `<li>${escapeHtml(s)}</li>`)
      .join("");
    const extra = [
      tv.duid ? `<code>DUID: ${escapeHtml(tv.duid)}</code>` : null,
      tv.platformVersion ? `<code>Tizen ${escapeHtml(tv.platformVersion)}</code>` : null,
    ].filter(Boolean).join(" ");

    panel.innerHTML = `<strong>${escapeHtml(tv.displayName || tv.ip)} — ${escapeHtml(st)}</strong>
      <p>${escapeHtml(tv.readiness.summary)} ${extra}</p>
      ${steps ? `<ol>${steps}</ol>` : ""}`;
  }

  function renderPairing(heraldInfo, tvIp) {
    const panel = $("pairPanel");
    const isHa = Boolean(state.info && state.info.ingressMode);
    if (!heraldInfo) {
      panel.className = "callout";
      panel.innerHTML = `<p class="muted">Herald is not yet responding on <code>https://${escapeHtml(tvIp || "<tv-ip>")}:7979/v1/info</code>. Install and launch Herald first.</p>`;
      return;
    }

    panel.className = "callout ok";
    const handoff = isHa
      ? `<p><strong>Home Assistant:</strong> Open <em>Settings → Devices &amp; Services → Add Integration → Herald</em> (or accept the discovered <code>_herald._tcp.local</code> TV) and verify the TLS fingerprint above.</p>`
      : `<p><strong>Standalone / Herald TV Companion:</strong> Open the Herald TV Companion app on iOS/Android, scan the QR code shown on your TV, and verify the TLS fingerprint above.</p>`;

    panel.innerHTML = `<strong>Herald ${escapeHtml(heraldInfo.version || "receiver")} is live on ${escapeHtml(tvIp || "")}</strong>
      <div class="fingerprint">${escapeHtml(heraldInfo.groupedFingerprint || heraldInfo.certSha256)}</div>
      ${handoff}`;
  }

  async function loadInfo() {
    const info = await apiJson("./api/info");
    state.info = info;
    $("modeBadge").textContent = info.ingressMode ? "Home Assistant Ingress" : "Standalone Desktop";
    $("hostIpBadge").textContent = `Host PC IP: ${(info.hostIps && info.hostIps.length) ? info.hostIps.join(", ") : "(not detected)"}`;
    if (info.defaultRepo) {
      $("releaseRepo").value = info.defaultRepo;
      showUpdateChoice();
    }
    if (info.authorizeUrl) {
      $("oauthLink").href = info.authorizeUrl;
    }
    await refreshCerts();
  }

  async function refreshCerts() {
    const duid = state.selectedTv?.duid || "";
    const qs = duid ? `?duid=${encodeURIComponent(duid)}` : "";
    const data = await apiJson(`./api/certs${qs}`);
    const profileName = ($("profileName").value || "default").trim();
    const box = $("certStatusBox");
    const match = (data.profiles || []).find((p) => p.profile?.name === profileName);

    box.classList.remove("hidden", "ok", "warn", "err");
    if (!match) {
      box.classList.add("warn");
      box.innerHTML = `<strong>No Samsung certificate profile '${escapeHtml(profileName)}' yet.</strong>
        <p class="muted">Click <em>Sign in with Samsung Account</em> below to mint a local Author &amp; Distributor certificate.</p>`;
      return;
    }

    const st = match.status;
    const p = match.profile;
    const expires = [p.authorNotAfterUtc, p.distributorNotAfterUtc].map((v) => Date.parse(v)).filter(Number.isFinite);
    const day = expires.length ? new Date(Math.min(...expires)).toLocaleDateString(undefined, { dateStyle: "medium" }) : "";
    box.classList.add(st === "Valid" ? "ok" : (st === "Expired" ? "err" : "warn"));
    box.innerHTML = `<strong>Profile '${escapeHtml(p.name)}' — ${escapeHtml(st)}</strong>
      <p class="muted">Covers ${(p.duids || []).length}/50 TVs (${escapeHtml((p.duids || []).join(", "))})${day ? ` · Expires ${escapeHtml(day)}` : ""}</p>
      ${st === "Expired" || st === "ExpiringSoon" ? "<p>Sign in with your Samsung account again to renew it.</p>" : ""}`;
  }

  async function onScan() {
    $("scanBtn").disabled = true;
    try {
      const data = await apiJson("./api/scan", "POST", { timeoutSeconds: 4 });
      if (data.hostIps?.length) {
        $("hostIpBadge").textContent = `Host PC IP: ${data.hostIps.join(", ")}`;
      }
      state.tvs = data.tvs || [];
      renderTvList();
      if (state.tvs.length) {
        selectTv(state.tvs[0]);
      } else {
        $("readinessPanel").classList.remove("hidden", "ok", "err");
        $("readinessPanel").classList.add("warn");
        $("readinessPanel").innerHTML = "<strong>No TVs auto-discovered.</strong><p class=\"muted\">Enter your Samsung TV's IP address above and click <em>Check TV</em>.</p>";
      }
    } catch (err) {
      alert(`Scan failed: ${err.message}`);
    } finally {
      $("scanBtn").disabled = false;
    }
  }

  async function onProbe() {
    const ip = $("manualIp").value.trim();
    if (!ip) return;
    $("probeBtn").disabled = true;
    try {
      const data = await apiJson("./api/probe", "POST", { ip, probeSdb: true });
      const tv = data.tv;
      const idx = state.tvs.findIndex((t) => t.ip === tv.ip);
      if (idx >= 0) state.tvs[idx] = tv;
      else state.tvs.unshift(tv);
      selectTv(tv);
    } catch (err) {
      alert(`Probe failed: ${err.message}`);
    } finally {
      $("probeBtn").disabled = false;
    }
  }

  function isCurrentOAuthFlow(flowSeq, flowId = state.oauthFlowId) {
    return flowSeq === state.oauthFlowSeq && flowId === state.oauthFlowId;
  }

  function stopOAuthPolling(expectedSeq) {
    if (expectedSeq !== undefined && expectedSeq !== state.oauthFlowSeq) {
      return;
    }
    if (state.oauthPollTimer) {
      clearInterval(state.oauthPollTimer);
      state.oauthPollTimer = null;
    }
  }

  async function onOAuthStart() {
    if (state.oauthStartInFlight) return;
    state.oauthStartInFlight = true;
    const startBtn = $("oauthStartBtn");
    if (startBtn) startBtn.disabled = true;
    stopOAuthPolling();
    const flowSeq = ++state.oauthFlowSeq;
    state.oauthFlowId = null;
    try {
      const isIngress = Boolean(state.info?.ingressMode);
      const res = await apiJson("./api/oauth/start", "POST", {
        mode: "loopback",
        email: $("accountEmail").value.trim() || null,
      });
      if (flowSeq !== state.oauthFlowSeq) return;
      state.oauthFlowId = res.flowId || null;
      $("oauthLink").href = res.authorizeUrl;
      $("oauthLink").classList.remove("hidden");
      $("oauthManualBox").classList.remove("hidden");

      if (res.loopbackListening) {
        $("oauthStatusMsg").textContent = isIngress
          ? "Sign in with Samsung, then paste the sign-in response below (automatic capture also works on this host or with SSH port 4794)."
          : "Listening on localhost:4794 for Samsung sign-in (or paste the sign-in response below)…";
        if (!isIngress) {
          window.open(res.authorizeUrl, "_blank", "noopener");
        }
        const polledFlowSeq = flowSeq;
        const polledFlowId = state.oauthFlowId;
        let pollInFlight = false;
        let timerId = null;
        timerId = setInterval(async () => {
          if (!isCurrentOAuthFlow(polledFlowSeq, polledFlowId)) {
            clearInterval(timerId);
            return;
          }
          if (pollInFlight) return;
          pollInFlight = true;
          try {
            const qs = polledFlowId ? `?flowId=${encodeURIComponent(polledFlowId)}` : "";
            const st = await apiJson(`./api/oauth/status${qs}`);
            if (!isCurrentOAuthFlow(polledFlowSeq, polledFlowId)) {
              clearInterval(timerId);
              return;
            }
            if (st.state === "captured") {
              stopOAuthPolling(polledFlowSeq);
              $("oauthStatusMsg").textContent = `Captured Samsung sign-in for ${st.email || st.userId}. Minting certificate…`;
              await completeOAuth(true, false, polledFlowSeq, polledFlowId);
            } else if (st.state === "completed" || st.state === "idle") {
              stopOAuthPolling(polledFlowSeq);
            } else if (st.state === "expired" || st.state === "stale") {
              stopOAuthPolling(polledFlowSeq);
              $("oauthStatusMsg").textContent = "OAuth session expired. Click 'Sign in with Samsung Account' to retry.";
            } else if (st.state === "error") {
              stopOAuthPolling(polledFlowSeq);
              $("oauthStatusMsg").textContent = `OAuth error: ${st.error || "failed"}`;
            }
          } catch (_) { /* ignore transient poll errors */ }
          finally {
            pollInFlight = false;
          }
        }, 1000);
        state.oauthPollTimer = timerId;
      } else {
        $("oauthStatusMsg").textContent = "Follow the steps below to copy Samsung's sign-in response, paste it, and choose Provision Certificate.";
      }
    } finally {
      state.oauthStartInFlight = false;
      if (startBtn) startBtn.disabled = false;
    }
  }

  // Without a pasted address, use the sign-in the installer caught itself.
  async function completeOAuth(
    useCaptured = !$("callbackInput").value.trim(),
    allowAuthorRotation = false,
    expectedFlowSeq = state.oauthFlowSeq,
    expectedFlowId = state.oauthFlowId
  ) {
    if (!isCurrentOAuthFlow(expectedFlowSeq, expectedFlowId)) {
      return;
    }
    const manualIp = $("manualIp").value.trim();
    const tvIp = manualIp || state.selectedTv?.ip || null;
    if (!tvIp) {
      $("oauthStatusMsg").textContent = "Select your TV in step 1, then choose Provision Certificate.";
      return;
    }
    const duid = (state.selectedTv && state.selectedTv.ip === tvIp) ? (state.selectedTv.duid || null) : null;
    const submittedInput = useCaptured ? null : $("callbackInput").value.trim();
    const body = {
      profile: ($("profileName").value || "default").trim(),
      authorName: ($("authorName").value || "Herald").trim(),
      privilege: $("privilegeLevel").value,
      email: $("accountEmail").value.trim() || null,
      tvIp,
      duid,
      flowId: expectedFlowId,
      useCaptured,
      callbackInput: submittedInput,
      allowAuthorRotation,
    };
    state.oauthCompleteInFlight += 1;
    $("oauthCompleteBtn").disabled = true;
    try {
      const res = await apiJson("./api/oauth/complete", "POST", body);
      if (isCurrentOAuthFlow(expectedFlowSeq, expectedFlowId)) {
        stopOAuthPolling(expectedFlowSeq);
        $("callbackInput").value = "";
        $("oauthStatusMsg").textContent = `Certificate profile '${res.profile.name}' ready (${res.status}) covering ${res.profile.duids.length}/50 TVs.`;
      }
      await refreshCerts();
    } catch (err) {
      if (isCurrentOAuthFlow(expectedFlowSeq, expectedFlowId)) {
        if (err.code === "author_rotation_required" && !allowAuthorRotation && confirm(ROTATION_WARNING)) {
          return await completeOAuth(useCaptured, true, expectedFlowSeq, expectedFlowId);
        }
        $("oauthStatusMsg").textContent = `Certificate provisioning failed: ${err.message}`;
      }
    } finally {
      state.oauthCompleteInFlight = Math.max(0, state.oauthCompleteInFlight - 1);
      $("oauthCompleteBtn").disabled = state.oauthCompleteInFlight > 0;
    }
  }

  function startJobPolling(jobId) {
    if (state.jobPollTimer) clearInterval(state.jobPollTimer);
    $("progressWrap").classList.remove("hidden");
    const poll = async () => {
      try {
        const snap = await apiJson(`./api/jobs/${encodeURIComponent(jobId)}`);
        $("progressBar").style.width = `${snap.progressPercent || 0}%`;
        $("progressLabel").textContent = `${snap.status.toUpperCase()} — ${snap.stage} (${snap.progressPercent || 0}%)`;
        $("progressLog").textContent = (snap.events || [])
          .map((e) => `[${String(e.percent).padStart(3, " ")}%] (${e.stage}) ${e.message}`)
          .join("\n");
        if (snap.status === "done" || snap.status === "failed") {
          clearInterval(state.jobPollTimer);
          state.jobPollTimer = null;
          if (snap.status === "done") {
            $("progressLabel").textContent += updateMessage(snap.result?.updateStatus);
            refreshAutomaticUpdates();
          }
          if (snap.result?.heraldInfo) {
            renderPairing(snap.result.heraldInfo, snap.tvIp);
          }
          if (snap.status === "failed" && snap.guidance) {
            $("progressLabel").textContent = `FAILED (${snap.blocker || "Error"}): ${snap.guidance}`;
          }
        }
      } catch (err) {
        clearInterval(state.jobPollTimer);
        $("progressLabel").textContent = `Job polling error: ${err.message}`;
      }
    };
    poll();
    state.jobPollTimer = setInterval(poll, 700);
  }

  // An author mismatch can erase local data. A prior opt-in belongs only to the
  // specific TV and signing profile, even if autofill did not dispatch input.
  function allowReinstall(tvIp) {
    const choice = state.reinstallChoice;
    const box = $("reinstallMismatch");
    if (!choice || choice.ip !== tvIp || choice.profile !== $("profileName").value.trim()) {
      box.checked = false;
    }
    return box.checked;
  }

  async function onInstallRelease() {
    closeUninstallConfirm();
    const tvIp = $("manualIp").value.trim();
    if (!tvIp) return alert("Enter or select a TV IP in Step 1 first.");
    const res = await apiJson("./api/install", "POST", {
      tvIp,
      profile: ($("profileName").value || "default").trim(),
      repo: ($("releaseRepo").value || "iwinties/herald").trim(),
      tag: $("releaseTag").value.trim() || null,
      autoUpdates: $("autoUpdates").checked,
      noLaunch: $("noLaunch").checked,
      reinstallOnAuthorMismatch: allowReinstall(tvIp),
    });
    startJobPolling(res.jobId);
  }

  async function onUploadLocalTpk(file) {
    closeUninstallConfirm();
    const tvIp = $("manualIp").value.trim();
    if (!tvIp) return alert("Enter or select a TV IP in Step 1 first.");
    const qs = new URLSearchParams({
      tvIp,
      profile: ($("profileName").value || "default").trim(),
      noLaunch: String($("noLaunch").checked),
      reinstallOnAuthorMismatch: String(allowReinstall(tvIp)),
    });
    const resp = await apiFetch(`./api/install?${qs.toString()}`, {
      method: "POST",
      headers: { "Content-Type": "application/octet-stream" },
      body: file,
    });
    const data = await resp.json().catch(() => ({}));
    if (!resp.ok) return alert(`Upload failed: ${data.error || resp.status}`);
    startJobPolling(data.jobId);
  }

  async function onImportCert(file) {
    const overwrite = $("importOverwrite").checked ? "true" : "false";
    const resp = await apiFetch(`./api/certs/import?overwrite=${overwrite}`, {
      method: "POST",
      headers: { "Content-Type": "application/octet-stream" },
      body: file,
    });
    const data = await resp.json().catch(() => ({}));
    if (!resp.ok) return alert(`Import failed: ${data.error || resp.status}`);
    $("oauthStatusMsg").textContent = `Imported certificate profile '${data.profile.name}' (${data.status}).`;
    await refreshCerts();
  }

  async function onLaunch() {
    closeUninstallConfirm();
    const tvIp = $("manualIp").value.trim();
    if (!tvIp) return alert("Select a TV IP first.");
    try {
      const res = await apiJson("./api/tv/launch", "POST", { tvIp });
      alert(res.pid ? `Launched Herald (PID ${res.pid}).` : "Launched Herald on TV.");
    } catch (err) {
      alert(`Launch failed: ${err.message}`);
    }
  }

  function closeUninstallConfirm(restoreFocus = false) {
    state.pendingUninstallTvIp = null;
    const panel = $("uninstallConfirmPanel");
    if (panel) {
      panel.classList.add("hidden");
    }
    if (restoreFocus) {
      $("uninstallBtn")?.focus();
    }
  }

  async function onUninstall() {
    if (state.uninstallInFlight) return;
    const tvIp = $("manualIp").value.trim();
    if (!tvIp) {
      closeUninstallConfirm();
      return alert("Select a TV IP first.");
    }
    const panel = $("uninstallConfirmPanel");
    const title = $("uninstallConfirmTitle");
    const warning = $("uninstallConfirmWarning");
    const cancelBtn = $("uninstallCancelBtn");
    if (!panel || !title || !warning?.textContent.trim() || !cancelBtn) {
      return;
    }
    state.pendingUninstallTvIp = tvIp;
    title.textContent = `Uninstall Herald from ${tvIp}?`;
    panel.classList.remove("hidden");
    cancelBtn.focus();
  }

  async function confirmUninstall() {
    if (state.uninstallInFlight) return;
    const tvIp = state.pendingUninstallTvIp;
    if (!tvIp || tvIp !== $("manualIp").value.trim()) {
      closeUninstallConfirm();
      return;
    }
    const confirmBtn = $("uninstallConfirmBtn");
    const cancelBtn = $("uninstallCancelBtn");
    const uninstallBtn = $("uninstallBtn");
    state.uninstallInFlight = true;
    if (confirmBtn) confirmBtn.disabled = true;
    if (cancelBtn) cancelBtn.disabled = true;
    if (uninstallBtn) uninstallBtn.disabled = true;
    let succeeded = false;
    try {
      await apiJson("./api/tv/uninstall", "POST", { tvIp });
      succeeded = true;
    } catch (err) {
      alert(`Uninstall failed: ${err.message}`);
    } finally {
      state.uninstallInFlight = false;
      if (confirmBtn) confirmBtn.disabled = false;
      if (cancelBtn) cancelBtn.disabled = false;
      if (uninstallBtn) uninstallBtn.disabled = false;
    }
    if (succeeded) {
      closeUninstallConfirm(true);
      refreshAutomaticUpdates();
      alert("Uninstalled Herald from TV.");
    }
  }

  let savedOptOuts = [];
  let refreshAutomaticUpdates = () => {};
  const installChoices = new Map();

  function showUpdateChoice() {
    const input = $("autoUpdates");
    const target = $("manualIp").value.trim();
    const off = savedOptOuts.some(item => item.tv === target || item.host === target);
    const repo = $("releaseRepo").value.trim();
    const pinned = $("releaseTag").value.trim() || (repo && repo !== "iwinties/herald");
    input.disabled = Boolean(off || pinned);
    input.checked = !input.disabled && installChoices.get(target) !== false;
    $("autoUpdateHint").textContent = off
      ? "Off for this TV. Choose Enable for selected TV below to resume."
      : pinned ? "A custom package pauses automatic updates for this TV."
      : "On by default for the latest official release. Local or pinned packages pause automatic updates.";
  }

  function updateMessage(status) {
    if (status === "enabled") return " Daily updates are on.";
    if (status === "off") return " Automatic updates are off.";
    return status ? " Check Automatic TV updates below to verify access." : "";
  }

  function bindAutomaticUpdates() {
    const notice = $("updateNotice");
    const list = $("updateList");
    const enable = $("enableUpdates");
    const refresh = $("refreshUpdates");
    const format = ms => new Date(ms).toLocaleString(undefined, { dateStyle: "short", timeStyle: "short" });
    const states = {
      scheduled: "First check queued", current: "Up to date", updated: "Update installed",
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
          when.textContent = (item.lastCheck ? "Last check " + format(item.lastCheck) + " · " : "") +
            (item.nextCheck <= Date.now() ? "Due shortly" : "Next check " + format(item.nextCheck));
          const off = document.createElement("button");
          off.type = "button";
          off.className = "btn";
          off.textContent = "Turn off";
          off.setAttribute("aria-label", "Turn off automatic updates for " + item.host);
          off.addEventListener("click", () => sync({ tv: item.tv, enabled: false }));
          details.append(name, document.createElement("br"), states[item.status] || "Check status", when);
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
      const tv = $("manualIp").value.trim();
      if (!tv) {
        notice.textContent = "Select a TV in step 1 first.";
        return;
      }
      if (confirm("Enable daily Herald updates, including prereleases, for " + tv + "?")) {
        sync({ tv, enabled: true, profile: $("profileName").value.trim() || "default" });
      }
    });
    refreshAutomaticUpdates = () => sync();
    refresh.addEventListener("click", refreshAutomaticUpdates);
    // Existing installations may be enrolled by the scheduler after this page opens.
    setInterval(() => { if (!document.hidden) sync(); }, 60_000);
    $("autoUpdates").addEventListener("change", () => {
      installChoices.set($("manualIp").value.trim(), $("autoUpdates").checked);
    });
    for (const id of ["manualIp", "releaseRepo", "releaseTag"]) $(id).addEventListener("input", showUpdateChoice);
    sync();
  }

  document.addEventListener("DOMContentLoaded", () => {
    bindAutomaticUpdates();
    $("scanBtn").addEventListener("click", onScan);
    $("probeBtn").addEventListener("click", onProbe);
    $("oauthStartBtn").addEventListener("click", () => onOAuthStart().catch((e) => alert(e.message)));
    $("oauthCompleteBtn").addEventListener("click", () => completeOAuth());
    $("refreshCertsBtn").addEventListener("click", () => refreshCerts().catch((e) => alert(e.message)));
    $("exportCertBtn").addEventListener("click", async () => {
      const profile = ($("profileName").value || "default").trim();
      try {
        const resp = await apiFetch(`./api/certs/export?profile=${encodeURIComponent(profile)}`, {
          method: "POST",
          headers: { "Content-Type": "application/json" },
          body: JSON.stringify({ profile }),
        });
        if (!resp.ok) {
          const data = await resp.json().catch(() => ({}));
          throw new Error(data.error || `HTTP ${resp.status}`);
        }
        const blob = await resp.blob();
        const url = URL.createObjectURL(blob);
        const a = document.createElement("a");
        a.href = url;
        a.download = `herald-tizen-cert-${profile}.zip`;
        document.body.appendChild(a);
        a.click();
        a.remove();
        URL.revokeObjectURL(url);
      } catch (err) {
        alert(`Export failed: ${err.message}`);
      }
    });
    $("reinstallMismatch").checked = false;
    $("reinstallMismatch").addEventListener("change", (event) => {
      state.reinstallChoice = event.target.checked
        ? { ip: $("manualIp").value.trim(), profile: $("profileName").value.trim() } : null;
    });
    $("profileName").addEventListener("input", () => { $("reinstallMismatch").checked = false; });
    $("manualIp").addEventListener("input", () => {
      const typed = $("manualIp").value.trim();
      $("reinstallMismatch").checked = false;
      if (state.pendingUninstallTvIp && state.pendingUninstallTvIp !== typed) {
        closeUninstallConfirm();
      }
      if (state.selectedTv && state.selectedTv.ip !== typed) {
        state.selectedTv = null;
        renderTvList();
        refreshCerts().catch(() => {});
      }
    });
    $("importCertInput").addEventListener("change", (e) => {
      const f = e.target.files?.[0];
      if (f) onImportCert(f);
      e.target.value = "";
    });
    $("installReleaseBtn").addEventListener("click", () => onInstallRelease().catch((e) => alert(e.message)));
    $("localTpkInput").addEventListener("change", (e) => {
      const f = e.target.files?.[0];
      if (f) onUploadLocalTpk(f);
      e.target.value = "";
    });
    $("launchBtn").addEventListener("click", onLaunch);
    $("uninstallBtn").addEventListener("click", onUninstall);
    $("uninstallCancelBtn").addEventListener("click", () => {
      if (!state.uninstallInFlight) closeUninstallConfirm(true);
    });
    $("uninstallConfirmBtn").addEventListener("click", confirmUninstall);
    document.addEventListener("keydown", (e) => {
      if (e.key === "Escape" && state.pendingUninstallTvIp && !state.uninstallInFlight) {
        e.preventDefault();
        closeUninstallConfirm(true);
      }
    });
    loadInfo().catch((e) => { $("modeBadge").textContent = `Error: ${e.message}`; });
  });
})();
