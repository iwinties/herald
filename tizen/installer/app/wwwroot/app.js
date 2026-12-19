(() => {
  "use strict";

  const state = {
    info: null,
    tvs: [],
    selectedTv: null,
    oauthFlowId: null,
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

  async function apiJson(relPath, method = "GET", body = null) {
    const opts = { method, headers: {} };
    if (body !== null) {
      opts.headers["Content-Type"] = "application/json";
      opts.body = JSON.stringify(body);
    }
    const resp = await apiFetch(relPath, opts);
    const data = await resp.json().catch(() => ({}));
    if (!resp.ok) {
      throw new Error(data.error || `HTTP ${resp.status}`);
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
    state.selectedTv = tv;
    $("manualIp").value = tv.ip;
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
    box.classList.add(st === "Valid" ? "ok" : (st === "Expired" ? "err" : "warn"));
    box.innerHTML = `<strong>Profile '${escapeHtml(p.name)}' — ${escapeHtml(st)}</strong>
      <p class="muted">Covers ${(p.duids || []).length}/50 TVs (${escapeHtml((p.duids || []).join(", "))}) · Expires ${escapeHtml(p.distributorNotAfterUtc || "")}</p>`;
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

  async function onOAuthStart() {
    if (state.oauthPollTimer) clearInterval(state.oauthPollTimer);
    const mode = state.info?.ingressMode ? "manual" : "loopback";
    const res = await apiJson("./api/oauth/start", "POST", {
      mode,
      email: $("accountEmail").value.trim() || null,
    });
    state.oauthFlowId = res.flowId || null;
    $("oauthLink").href = res.authorizeUrl;
    $("oauthLink").classList.remove("hidden");
    $("oauthManualBox").classList.remove("hidden");

    if (res.loopbackListening) {
      $("oauthStatusMsg").textContent = "Listening on localhost:4794 for Samsung sign-in callback (or paste the redirected URL below)…";
      window.open(res.authorizeUrl, "_blank", "noopener");
      state.oauthPollTimer = setInterval(async () => {
        try {
          const qs = state.oauthFlowId ? `?flowId=${encodeURIComponent(state.oauthFlowId)}` : "";
          const st = await apiJson(`./api/oauth/status${qs}`);
          if (st.state === "captured") {
            clearInterval(state.oauthPollTimer);
            $("oauthStatusMsg").textContent = `Captured Samsung sign-in for ${st.email || st.userId}. Minting certificate…`;
            await completeOAuth(true);
          } else if (st.state === "expired" || st.state === "stale") {
            clearInterval(state.oauthPollTimer);
            $("oauthStatusMsg").textContent = "OAuth session expired. Click 'Sign in with Samsung Account' to retry.";
          } else if (st.state === "error") {
            clearInterval(state.oauthPollTimer);
            $("oauthStatusMsg").textContent = `OAuth error: ${st.error || "failed"}`;
          }
        } catch (_) { /* ignore transient poll errors */ }
      }, 1000);
    } else {
      $("oauthStatusMsg").textContent = "Click 'Open Samsung Sign-In', sign in, then paste the redirected localhost:4794 URL below.";
      window.open(res.authorizeUrl, "_blank", "noopener");
    }
  }

  async function completeOAuth(useCaptured) {
    const manualIp = $("manualIp").value.trim();
    const tvIp = manualIp || state.selectedTv?.ip || null;
    const duid = (state.selectedTv && state.selectedTv.ip === tvIp) ? (state.selectedTv.duid || null) : null;
    const body = {
      profile: ($("profileName").value || "default").trim(),
      authorName: ($("authorName").value || "Herald").trim(),
      privilege: $("privilegeLevel").value,
      email: $("accountEmail").value.trim() || null,
      tvIp,
      duid,
      flowId: state.oauthFlowId,
      useCaptured,
      callbackInput: useCaptured ? null : $("callbackInput").value.trim(),
    };
    $("oauthCompleteBtn").disabled = true;
    try {
      const res = await apiJson("./api/oauth/complete", "POST", body);
      $("callbackInput").value = "";
      $("oauthStatusMsg").textContent = `Certificate profile '${res.profile.name}' ready (${res.status}) covering ${res.profile.duids.length}/50 TVs.`;
      await refreshCerts();
    } catch (err) {
      $("oauthStatusMsg").textContent = `Certificate provisioning failed: ${err.message}`;
    } finally {
      $("oauthCompleteBtn").disabled = false;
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

  async function onInstallRelease() {
    const tvIp = $("manualIp").value.trim();
    if (!tvIp) return alert("Enter or select a TV IP in Step 1 first.");
    const res = await apiJson("./api/install", "POST", {
      tvIp,
      profile: ($("profileName").value || "default").trim(),
      repo: ($("releaseRepo").value || "iwinties/herald").trim(),
      tag: $("releaseTag").value.trim() || null,
      noLaunch: $("noLaunch").checked,
      reinstallOnAuthorMismatch: $("reinstallMismatch").checked,
    });
    startJobPolling(res.jobId);
  }

  async function onUploadLocalTpk(file) {
    const tvIp = $("manualIp").value.trim();
    if (!tvIp) return alert("Enter or select a TV IP in Step 1 first.");
    const qs = new URLSearchParams({
      tvIp,
      profile: ($("profileName").value || "default").trim(),
      noLaunch: String($("noLaunch").checked),
      reinstallOnAuthorMismatch: String($("reinstallMismatch").checked),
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
    const tvIp = $("manualIp").value.trim();
    if (!tvIp) return alert("Select a TV IP first.");
    try {
      const res = await apiJson("./api/tv/launch", "POST", { tvIp });
      alert(res.pid ? `Launched Herald (PID ${res.pid}).` : "Launched Herald on TV.");
    } catch (err) {
      alert(`Launch failed: ${err.message}`);
    }
  }

  async function onUninstall() {
    const tvIp = $("manualIp").value.trim();
    if (!tvIp) return alert("Select a TV IP first.");
    if (!confirm(`Uninstall Herald from ${tvIp}?`)) return;
    try {
      await apiJson("./api/tv/uninstall", "POST", { tvIp });
      alert("Uninstalled Herald from TV.");
    } catch (err) {
      alert(`Uninstall failed: ${err.message}`);
    }
  }

  document.addEventListener("DOMContentLoaded", () => {
    $("scanBtn").addEventListener("click", onScan);
    $("probeBtn").addEventListener("click", onProbe);
    $("oauthStartBtn").addEventListener("click", () => onOAuthStart().catch((e) => alert(e.message)));
    $("oauthCompleteBtn").addEventListener("click", () => completeOAuth(false));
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
    $("manualIp").addEventListener("input", () => {
      const typed = $("manualIp").value.trim();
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
    loadInfo().catch((e) => { $("modeBadge").textContent = `Error: ${e.message}`; });
  });
})();
