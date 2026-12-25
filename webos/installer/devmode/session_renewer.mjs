// Apache-2.0 clean-room LG Developer Mode session status checker and automated renewal scheduler.
// Pure Node.js (>= 20) ESM using only built-in modules; zero third-party dependencies.

import crypto from "node:crypto";
import http from "node:http";
import https from "node:https";
import { URL } from "node:url";

export const DEVMODE_SESSION_ENDPOINTS = Object.freeze({
  checkUrl: "https://developer.lge.com/secure/CheckDevModeSession.dev",
  resetUrl: "https://developer.lge.com/secure/ResetDevModeSession.dev",
});

const SESSION_TOKEN_REGEX = /^[A-Za-z0-9._+/=-]{8,256}$/;
const REMAIN_TIME_REGEX = /^(\d{1,5}):([0-5]\d):([0-5]\d)$/;

const DEFAULT_TIMEOUT_MS = 10_000;
const DEFAULT_MAX_BYTES = 16_384;
const MAX_HEADER_BYTES = 16_384;

const DEFAULT_INTERVAL_MS = 86_400_000; // 24 hours
const MIN_INTERVAL_MS = 3_600_000; // 1 hour
const MAX_INTERVAL_MS = 604_800_000; // 168 hours (7 days)
const DEFAULT_MAX_JITTER_MS = 300_000; // 5 minutes
const FIRST_SWEEP_MS = 60_000;
const LOW_REMAINING_THRESHOLD_SECONDS = 172_800; // 48 hours

function createCodedError(code, message) {
  const err = new Error(message);
  err.code = code;
  return err;
}

function redactToken(text, token) {
  if (text === null || text === undefined) {
    return null;
  }
  let out = String(text);
  if (typeof token === "string" && token.length > 0) {
    out = out.split(token).join("[REDACTED]");
    const encoded = encodeURIComponent(token);
    if (encoded !== token) {
      out = out.split(encoded).join("[REDACTED]");
    }
  }
  out = out.replace(/sessionToken=[^&\s'"]+/gi, "sessionToken=[REDACTED]");
  return out;
}

export function validateSessionToken(token) {
  if (typeof token !== "string") {
    throw createCodedError(
      "INVALID_SESSION_TOKEN",
      "Invalid DevMode session token format",
    );
  }
  const trimmed = token.trim();
  if (!SESSION_TOKEN_REGEX.test(trimmed)) {
    throw createCodedError(
      "INVALID_SESSION_TOKEN",
      "Invalid DevMode session token format",
    );
  }
  return trimmed;
}

export function parseRemainTime(text) {
  if (typeof text !== "string") {
    return null;
  }
  const trimmed = text.trim();
  const match = REMAIN_TIME_REGEX.exec(trimmed);
  if (!match) {
    return null;
  }
  const hours = Number.parseInt(match[1], 10);
  const minutes = Number.parseInt(match[2], 10);
  const seconds = Number.parseInt(match[3], 10);
  return {
    hours,
    minutes,
    seconds,
    totalSeconds: hours * 3600 + minutes * 60 + seconds,
  };
}

function isLoopbackLiteralHost(hostname) {
  return hostname === "127.0.0.1" || hostname === "[::1]" || hostname === "::1";
}

function validateEndpointUrl(rawUrl, allowLoopbackHttp, label) {
  if (typeof rawUrl !== "string" || rawUrl.trim().length === 0) {
    throw createCodedError("INVALID_ENDPOINT_URL", `${label} must be a non-empty URL`);
  }
  let parsed;
  try {
    parsed = new URL(rawUrl);
  } catch {
    throw createCodedError("INVALID_ENDPOINT_URL", `${label} is not a valid URL`);
  }
  if (parsed.username || parsed.password) {
    throw createCodedError("INVALID_ENDPOINT_URL", `${label} must not contain embedded credentials`);
  }
  if (parsed.protocol === "https:") {
    return parsed;
  }
  if (allowLoopbackHttp === true && parsed.protocol === "http:" && isLoopbackLiteralHost(parsed.hostname)) {
    return parsed;
  }
  throw createCodedError(
    "INVALID_ENDPOINT_URL",
    `${label} must use https: (http: is restricted to 127.0.0.1 or [::1] when allowLoopbackHttp is enabled)`,
  );
}

export class DevModeSessionClient {
  constructor({
    checkUrl = DEVMODE_SESSION_ENDPOINTS.checkUrl,
    resetUrl = DEVMODE_SESSION_ENDPOINTS.resetUrl,
    allowLoopbackHttp = false,
    timeoutMs = DEFAULT_TIMEOUT_MS,
    maxBytes = DEFAULT_MAX_BYTES,
  } = {}) {
    this._allowLoopbackHttp = allowLoopbackHttp === true;
    this._checkUrl = validateEndpointUrl(checkUrl, this._allowLoopbackHttp, "checkUrl");
    this._resetUrl = validateEndpointUrl(resetUrl, this._allowLoopbackHttp, "resetUrl");
    this._timeoutMs =
      typeof timeoutMs === "number" && Number.isFinite(timeoutMs) && timeoutMs > 0
        ? Math.max(50, Math.min(60_000, Math.floor(timeoutMs)))
        : DEFAULT_TIMEOUT_MS;
    this._maxBytes =
      typeof maxBytes === "number" && Number.isFinite(maxBytes) && maxBytes > 0
        ? Math.min(DEFAULT_MAX_BYTES, Math.floor(maxBytes))
        : DEFAULT_MAX_BYTES;
  }

  _callEndpoint(baseUrl, validToken) {
    const mod = baseUrl.protocol === "https:" ? https : http;
    const querySep = baseUrl.search ? "&" : "?";
    const pathWithQuery = `${baseUrl.pathname}${baseUrl.search}${querySep}sessionToken=${encodeURIComponent(validToken)}`;
    const hostname = baseUrl.hostname.startsWith("[") && baseUrl.hostname.endsWith("]")
      ? baseUrl.hostname.slice(1, -1)
      : baseUrl.hostname;
    const port = baseUrl.port
      ? Number.parseInt(baseUrl.port, 10)
      : baseUrl.protocol === "https:"
        ? 443
        : 80;

    return new Promise((resolve, reject) => {
      let settled = false;
      const finishResolve = (json) => {
        if (settled) {
          return;
        }
        settled = true;
        resolve(json);
      };
      const finishReject = (code, rawMessage) => {
        if (settled) {
          return;
        }
        settled = true;
        const safeMsg = redactToken(rawMessage, validToken);
        reject(createCodedError(code, safeMsg));
      };

      const req = mod.request({
        hostname,
        port,
        path: pathWithQuery,
        method: "GET",
        agent: false,
        timeout: this._timeoutMs,
        maxHeaderSize: MAX_HEADER_BYTES,
        headers: {
          Host: baseUrl.host,
          Accept: "application/json",
          "User-Agent": "Herald-webOS-Installer",
          Connection: "close",
        },
      });

      const timer = setTimeout(() => {
        req.destroy();
        finishReject("REQUEST_TIMEOUT", "DevMode session request timed out");
      }, this._timeoutMs);

      req.on("response", (res) => {
        const statusCode = typeof res.statusCode === "number" ? res.statusCode : 0;

        // Fail closed on redirects so sessionToken is never forwarded to another location.
        if (statusCode >= 300 && statusCode < 400) {
          clearTimeout(timer);
          res.destroy();
          req.destroy();
          finishReject(
            "UNEXPECTED_REDIRECT",
            `Refusing HTTP ${statusCode} redirect on DevMode session endpoint`,
          );
          return;
        }

        if (statusCode !== 200) {
          clearTimeout(timer);
          res.resume();
          req.destroy();
          finishReject(
            "HTTP_ERROR",
            `DevMode session endpoint returned HTTP ${statusCode}`,
          );
          return;
        }

        const contentLengthHeader = res.headers["content-length"];
        if (contentLengthHeader !== undefined) {
          const declared = Number.parseInt(String(contentLengthHeader), 10);
          if (Number.isFinite(declared) && declared > this._maxBytes) {
            clearTimeout(timer);
            res.destroy();
            req.destroy();
            finishReject(
              "RESPONSE_TOO_LARGE",
              `DevMode session response exceeds ${this._maxBytes} bytes`,
            );
            return;
          }
        }

        const chunks = [];
        let totalBytes = 0;

        res.on("data", (chunk) => {
          totalBytes += chunk.length;
          if (totalBytes > this._maxBytes) {
            clearTimeout(timer);
            res.destroy();
            req.destroy();
            finishReject(
              "RESPONSE_TOO_LARGE",
              `DevMode session response exceeds ${this._maxBytes} bytes`,
            );
            return;
          }
          chunks.push(chunk);
        });

        res.on("end", () => {
          clearTimeout(timer);
          const rawText = Buffer.concat(chunks, totalBytes).toString("utf8");
          let parsed;
          try {
            parsed = JSON.parse(rawText);
          } catch {
            finishReject(
              "INVALID_JSON_RESPONSE",
              "DevMode session endpoint returned non-JSON payload",
            );
            return;
          }
          if (!parsed || typeof parsed !== "object" || Array.isArray(parsed)) {
            finishReject(
              "INVALID_JSON_RESPONSE",
              "DevMode session endpoint returned unexpected JSON structure",
            );
            return;
          }
          finishResolve(parsed);
        });

        res.on("error", (err) => {
          clearTimeout(timer);
          finishReject(
            err?.code || "NETWORK_ERROR",
            `DevMode session stream failed: ${err?.message || "unknown error"}`,
          );
        });
      });

      req.on("timeout", () => {
        clearTimeout(timer);
        req.destroy();
        finishReject("REQUEST_TIMEOUT", "DevMode session request timed out");
      });

      req.on("error", (err) => {
        clearTimeout(timer);
        req.destroy();
        finishReject(
          err?.code || "NETWORK_ERROR",
          `DevMode session request failed: ${err?.message || "unknown error"}`,
        );
      });

      req.end();
    });
  }

  async checkSession(token) {
    const validToken = validateSessionToken(token);
    const json = await this._callEndpoint(this._checkUrl, validToken);
    const checkedUtc = new Date().toISOString();

    const result = typeof json.result === "string" ? redactToken(json.result, validToken) : null;
    const errorCode =
      json.errorCode !== undefined && json.errorCode !== null
        ? redactToken(String(json.errorCode), validToken)
        : null;
    const errorMsg =
      typeof json.errorMsg === "string" ? redactToken(json.errorMsg, validToken) : null;
    const ok = result === "success" && [null, "200", "0"].includes(errorCode);

    const parsedRemain = ok ? parseRemainTime(errorMsg) : null;
    const remainTimeText = parsedRemain ? errorMsg.trim() : null;
    const remainSeconds = parsedRemain ? parsedRemain.totalSeconds : null;

    return {
      ok,
      result,
      errorCode,
      errorMsg,
      remainTimeText,
      remainSeconds,
      checkedUtc,
    };
  }

  async renewSession(token) {
    const validToken = validateSessionToken(token);
    const json = await this._callEndpoint(this._resetUrl, validToken);
    const renewedUtc = new Date().toISOString();

    const result = typeof json.result === "string" ? redactToken(json.result, validToken) : null;
    const errorCode =
      json.errorCode !== undefined && json.errorCode !== null
        ? redactToken(String(json.errorCode), validToken)
        : null;
    const errorMsg =
      typeof json.errorMsg === "string" ? redactToken(json.errorMsg, validToken) : null;
    const ok = result === "success" && [null, "200", "0"].includes(errorCode);

    let remainTimeText = null;
    let remainSeconds = null;

    if (ok) {
      try {
        const refreshed = await this.checkSession(validToken);
        if (refreshed.ok) {
          remainTimeText = refreshed.remainTimeText;
          remainSeconds = refreshed.remainSeconds;
        }
      } catch {
        // Best-effort refresh; keep successful reset result even if follow-up check fails.
      }
      if (remainTimeText === null) {
        const parsedInline = parseRemainTime(errorMsg);
        if (parsedInline) {
          remainTimeText = errorMsg.trim();
          remainSeconds = parsedInline.totalSeconds;
        }
      }
    }

    return {
      ok,
      renewedUtc,
      remainTimeText,
      remainSeconds,
      errorCode,
      errorMsg,
    };
  }
}

function classifyFailureStatus(errorCode, errorMsg) {
  const codeStr = errorCode !== null && errorCode !== undefined ? String(errorCode) : "";
  const msgStr = typeof errorMsg === "string" ? errorMsg : "";
  if (
    codeStr === "400" ||
    codeStr === "401" ||
    codeStr === "403" ||
    codeStr === "404" ||
    /expir|invalid|session|token|unauth|not\s*found/i.test(msgStr)
  ) {
    return "expired";
  }
  return "error";
}

export class DevModeRenewalScheduler {
  constructor({
    store,
    client,
    intervalMs = DEFAULT_INTERVAL_MS,
    maxJitterMs = DEFAULT_MAX_JITTER_MS,
    allowShortIntervalForTest = false,
    nowFn = () => Date.now(),
    onEvent = null,
  } = {}) {
    if (!store || typeof store !== "object") {
      throw createCodedError("INVALID_ARGUMENT", "DevModeRenewalScheduler requires store");
    }
    if (!client || typeof client !== "object") {
      throw createCodedError("INVALID_ARGUMENT", "DevModeRenewalScheduler requires client");
    }

    this._store = store;
    this._client = client;
    this._nowFn = typeof nowFn === "function" ? nowFn : () => Date.now();
    this._onEvent = typeof onEvent === "function" ? onEvent : null;

    const rawInterval =
      typeof intervalMs === "number" && Number.isFinite(intervalMs)
        ? Math.floor(intervalMs)
        : DEFAULT_INTERVAL_MS;
    if (allowShortIntervalForTest === true) {
      this._intervalMs = Math.max(10, Math.min(MAX_INTERVAL_MS, rawInterval));
    } else {
      this._intervalMs = Math.max(MIN_INTERVAL_MS, Math.min(MAX_INTERVAL_MS, rawInterval));
    }

    const rawJitter =
      typeof maxJitterMs === "number" && Number.isFinite(maxJitterMs)
        ? Math.floor(maxJitterMs)
        : DEFAULT_MAX_JITTER_MS;
    this._maxJitterMs = Math.max(0, Math.min(DEFAULT_MAX_JITTER_MS, rawJitter));

    this._running = false;
    this._generation = 0;
    this._timer = null;
    this._nextSweepUtc = null;
    this._sweepChain = Promise.resolve();
  }

  _emit(event) {
    if (!this._onEvent) {
      return;
    }
    try {
      this._onEvent(event);
    } catch {
      // Listener errors must never disrupt scheduled renewals.
    }
  }

  async renewTv(tvId) {
    const secret = await this._store.getDevModeSessionSecret(tvId);
    const token = secret?.sessionToken ?? null;
    if (!token) {
      throw createCodedError("NO_SESSION_TOKEN", `No DevMode session token stored for TV ${tvId}`);
    }

    const nowIso = new Date(this._nowFn()).toISOString();

    const persistOpts = { requireExistingTv: true, expectedSessionToken: token };

    try {
      const result = await this._client.renewSession(token);
      if (result.ok) {
        const status = await this._store.saveDevModeSession(
          tvId,
          {
            lastStatus: "ok",
            lastRenewedUtc: nowIso,
            lastCheckedUtc: nowIso,
            remainTimeText: result.remainTimeText,
            remainSeconds: result.remainSeconds,
            lastError: null,
          },
          persistOpts,
        );
        if (!status) {
          return { tvId, skipped: true, reason: "stale_inflight", lastStatus: null };
        }
        this._emit({
          type: "renew_ok",
          tvId,
          timestampUtc: nowIso,
          status,
        });
        return status;
      }

      const safeErrorCode =
        result.errorCode !== undefined && result.errorCode !== null
          ? redactToken(String(result.errorCode), token)
          : null;
      const failStatus = classifyFailureStatus(safeErrorCode, result.errorMsg);
      const safeError = redactToken(
        result.errorMsg || `DevMode renewal rejected (code ${safeErrorCode ?? "unknown"})`,
        token,
      );
      const status = await this._store.saveDevModeSession(
        tvId,
        {
          lastStatus: failStatus,
          lastCheckedUtc: nowIso,
          lastError: safeError,
        },
        persistOpts,
      );
      if (!status) {
        return { tvId, skipped: true, reason: "stale_inflight", lastStatus: null };
      }
      this._emit({
        type: failStatus === "expired" ? "renew_expired" : "renew_error",
        tvId,
        timestampUtc: nowIso,
        errorCode: safeErrorCode,
        status,
      });
      return status;
    } catch (err) {
      const safeErrCode =
        err?.code !== undefined && err?.code !== null ? redactToken(String(err.code), token) : null;
      const rawErrMsg = safeErrCode
        ? `${safeErrCode}: ${err.message || "DevMode renewal failed"}`
        : err?.message || "DevMode renewal failed";
      const safeError = redactToken(rawErrMsg, token);
      const status = await this._store.saveDevModeSession(
        tvId,
        {
          lastStatus: "error",
          lastCheckedUtc: nowIso,
          lastError: safeError,
        },
        persistOpts,
      );
      if (!status) {
        return { tvId, skipped: true, reason: "stale_inflight", lastStatus: null };
      }
      this._emit({
        type: "renew_error",
        tvId,
        timestampUtc: nowIso,
        errorCode: safeErrCode,
        status,
      });
      return status;
    }
  }

  async _executeSweep() {
    const nowMs = this._nowFn();
    const sweptAtUtc = new Date(nowMs).toISOString();

    let tvs = [];
    const failed = [];
    const results = [];
    if (typeof this._store.listTvsWithErrors === "function") {
      const listed = await this._store.listTvsWithErrors();
      tvs = listed.profiles;
      for (const loadErr of listed.errors) {
        const safeErr = redactToken(loadErr.message || "Failed reading TV profile", null);
        failed.push({ tvId: loadErr.tvId, error: safeErr });
        results.push({ tvId: loadErr.tvId, action: "error", error: safeErr });
      }
    } else {
      tvs = await this._store.listTvs();
    }

    const renewed = [];
    const skipped = [];

    for (const tv of tvs) {
      if (!tv || tv.mode !== "devmode") {
        continue;
      }

      let pubStatus;
      try {
        pubStatus = await this._store.getPublicDevModeStatus(tv.id);
      } catch (err) {
        const safeErr = redactToken(err?.message || "Failed reading DevMode status", null);
        failed.push({ tvId: tv.id, error: safeErr });
        results.push({ tvId: tv.id, action: "error", error: safeErr });
        continue;
      }

      if (!pubStatus || !pubStatus.hasSessionToken) {
        skipped.push({ tvId: tv.id, reason: "no_token" });
        continue;
      }

      const lastRenewedMs = pubStatus.lastRenewedUtc ? Date.parse(pubStatus.lastRenewedUtc) : Number.NaN;
      const missingOrStale =
        !Number.isFinite(lastRenewedMs) || nowMs - lastRenewedMs >= this._intervalMs;
      const lowRemaining =
        typeof pubStatus.remainSeconds === "number" &&
        pubStatus.remainSeconds < LOW_REMAINING_THRESHOLD_SECONDS;

      if (!missingOrStale && !lowRemaining) {
        skipped.push({ tvId: tv.id, reason: "fresh" });
        continue;
      }

      try {
        const updatedStatus = await this.renewTv(tv.id);
        if (updatedStatus.skipped) {
          skipped.push({ tvId: tv.id, reason: updatedStatus.reason || "stale_inflight" });
          results.push({ tvId: tv.id, action: "skipped", reason: updatedStatus.reason || "stale_inflight" });
        } else if (updatedStatus.lastStatus === "ok") {
          renewed.push(tv.id);
          results.push({ tvId: tv.id, action: "renewed", status: updatedStatus });
        } else {
          failed.push({ tvId: tv.id, status: updatedStatus.lastStatus, error: updatedStatus.lastError });
          results.push({ tvId: tv.id, action: updatedStatus.lastStatus, status: updatedStatus });
        }
      } catch (err) {
        const safeErr = redactToken(err?.message || "Unexpected renewal failure", null);
        failed.push({ tvId: tv.id, error: safeErr });
        results.push({ tvId: tv.id, action: "error", error: safeErr });
      }
    }

    const summary = {
      sweptAtUtc,
      renewed,
      skipped,
      failed,
      results,
    };

    this._emit({
      type: "sweep_complete",
      timestampUtc: sweptAtUtc,
      summary,
    });

    return summary;
  }

  runSweep() {
    const run = this._sweepChain.then(() => this._executeSweep());
    // Keep the chain settled even if a future refactor throws unexpectedly.
    this._sweepChain = run.catch(() => {});
    return run;
  }

  _scheduleNext(gen = this._generation, first = false) {
    if (!this._running || gen !== this._generation) {
      return;
    }
    const jitter = this._maxJitterMs > 0 ? crypto.randomInt(0, this._maxJitterMs + 1) : 0;
    const delayMs = first ? Math.min(FIRST_SWEEP_MS, this._intervalMs) : this._intervalMs + jitter;
    this._nextSweepUtc = new Date(this._nowFn() + delayMs).toISOString();

    this._timer = setTimeout(async () => {
      if (!this._running || gen !== this._generation) {
        return;
      }
      this._timer = null;
      try {
        await this.runSweep();
      } catch {
        // Isolated inside sweep; keep scheduler alive.
      }
      if (this._running && gen === this._generation) {
        this._scheduleNext(gen);
      }
    }, delayMs);
  }

  start() {
    if (this._running) {
      return;
    }
    this._running = true;
    this._generation += 1;
    // A computer that is on for only a few hours a day never reaches the interval. The first sweep
    // renews only the TVs that are due, so a restart asks LG for nothing new.
    this._scheduleNext(this._generation, true);
  }

  stop() {
    this._running = false;
    this._generation += 1;
    if (this._timer !== null) {
      clearTimeout(this._timer);
      this._timer = null;
    }
    this._nextSweepUtc = null;
  }

  getHealthSummary() {
    const listed =
      typeof this._store.listTvsWithErrors === "function"
        ? this._store.listTvsWithErrors()
        : { profiles: this._store.listTvs(), errors: [] };

    const tvs = listed.profiles.map((tv) => {
      let devMode;
      try {
        devMode = this._store.getPublicDevModeStatus(tv.id);
      } catch (err) {
        devMode = {
          tvId: tv.id,
          hasSessionToken: false,
          remainTimeText: null,
          remainSeconds: null,
          lastCheckedUtc: null,
          lastRenewedUtc: null,
          lastStatus: "error",
          lastError: redactToken(err?.message || "Failed reading DevMode status", null),
        };
      }
      return {
        id: tv.id,
        name: tv.name,
        host: tv.host,
        mode: tv.mode,
        devMode,
      };
    });

    return {
      running: this._running,
      intervalHours: Number((this._intervalMs / 3_600_000).toFixed(4)),
      nextSweepUtc: this._nextSweepUtc,
      tvs,
    };
  }
}
