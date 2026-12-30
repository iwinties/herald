import test from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import vm from "node:vm";
import { fileURLToPath } from "node:url";

const here = path.dirname(fileURLToPath(import.meta.url));
const appJsPath = path.resolve(here, "../app/wwwroot/app.js");
const appJsSource = fs.readFileSync(appJsPath, "utf8");

function deferred() {
  let resolve;
  let reject;
  const promise = new Promise((res, rej) => {
    resolve = res;
    reject = rej;
  });
  return { promise, resolve, reject };
}

function jsonResponse(data, status = 200) {
  return {
    ok: status >= 200 && status < 300,
    status,
    json: async () => data,
  };
}

async function flushMicrotasks(turns = 10) {
  for (let i = 0; i < turns; i += 1) {
    await Promise.resolve();
  }
}

function createHarness(fetchHandler) {
  const elements = new Map();
  const docListeners = new Map();
  const intervals = new Map();
  let nextTimerId = 1;
  const alerts = [];
  const openedUrls = [];

  function makeElement(id) {
    const listeners = new Map();
    const classes = new Set();
    return {
      id,
      value: "",
      textContent: "",
      innerHTML: "",
      href: "",
      disabled: false,
      checked: false,
      style: {},
      className: "",
      classList: {
        add(...names) {
          for (const n of names) classes.add(n);
        },
        remove(...names) {
          for (const n of names) classes.delete(n);
        },
        contains(n) {
          return classes.has(n);
        },
      },
      addEventListener(type, fn) {
        if (!listeners.has(type)) listeners.set(type, []);
        listeners.get(type).push(fn);
      },
      click() {
        for (const fn of listeners.get("click") || []) {
          fn({ target: this, preventDefault() {} });
        }
      },
      querySelectorAll() {
        return [];
      },
      appendChild() {},
      remove() {},
    };
  }

  function getEl(id) {
    if (!elements.has(id)) {
      elements.set(id, makeElement(id));
    }
    return elements.get(id);
  }

  const document = {
    hidden: false,
    body: makeElement("body"),
    getElementById: getEl,
    createElement: (tag) => makeElement(`tag:${tag}`),
    addEventListener(type, fn) {
      if (!docListeners.has(type)) docListeners.set(type, []);
      docListeners.get(type).push(fn);
    },
  };

  const sandbox = {
    document,
    window: {
      open(url) {
        openedUrls.push(url);
      },
    },
    fetch: (url, opts = {}) => fetchHandler(String(url), opts),
    setInterval(fn, ms) {
      const id = nextTimerId++;
      intervals.set(id, { id, fn, ms, active: true });
      return id;
    },
    clearInterval(id) {
      const entry = intervals.get(id);
      if (entry) entry.active = false;
    },
    alert(msg) {
      alerts.push(String(msg));
    },
    confirm() {
      return false;
    },
    URL: {
      createObjectURL: () => "blob:mock",
      revokeObjectURL: () => {},
    },
    encodeURIComponent,
    Date,
    Math,
    Map,
    Set,
    Promise,
    Error,
    Object,
    Array,
    String,
    Number,
    Boolean,
    JSON,
  };

  vm.runInNewContext(appJsSource, sandbox, { filename: appJsPath });

  // Seed required fields before triggering DOMContentLoaded.
  getEl("manualIp").value = "192.0.2.10";
  getEl("profileName").value = "default";
  getEl("authorName").value = "Herald";
  getEl("privilegeLevel").value = "public";
  getEl("accountEmail").value = "";

  for (const fn of docListeners.get("DOMContentLoaded") || []) {
    fn();
  }

  return {
    el: getEl,
    alerts,
    openedUrls,
    activeOAuthTimers() {
      return [...intervals.values()].filter((t) => t.active && t.ms === 1000);
    },
    async tickOAuthTimer(timer) {
      await timer.fn();
      await flushMicrotasks();
    },
  };
}

function baseRoutes(url) {
  if (url === "./api/info") {
    return jsonResponse({
      ingressMode: true,
      hostIps: ["192.0.2.5"],
      defaultRepo: "iwinties/herald",
      authorizeUrl: "https://account.samsung.com/authorize",
    });
  }
  if (url.startsWith("./api/certs")) {
    return jsonResponse({ profiles: [] });
  }
  if (url.startsWith("./api/auto-updates")) {
    return jsonResponse({ enabled: false, tv: null, recent: [] });
  }
  return null;
}

// good-test: Ingress mode starts loopback polling; manual completion and completed status must stop it.
test("manual completion and completed status stop Ingress OAuth polling", async () => {
  const statusCalls = [];
  const harness = createHarness(async (url) => {
    const base = baseRoutes(url);
    if (base) return base;
    if (url === "./api/oauth/start") {
      return jsonResponse({
        flowId: "flow-A",
        authorizeUrl: "https://account.samsung.com/authorize",
        loopbackListening: true,
      });
    }
    if (url.startsWith("./api/oauth/status")) {
      statusCalls.push(url);
      return jsonResponse({ state: "waiting" });
    }
    if (url === "./api/oauth/complete") {
      return jsonResponse({
        status: "Valid",
        profile: { name: "default", duids: ["DUID1"] },
      });
    }
    throw new Error(`Unexpected fetch: ${url}`);
  });
  await flushMicrotasks();

  harness.el("oauthStartBtn").click();
  await flushMicrotasks();
  assert.equal(harness.activeOAuthTimers().length, 1);

  harness.el("callbackInput").value = '{"access_token":"tok","userId":"u1"}';
  harness.el("oauthCompleteBtn").click();
  await flushMicrotasks();

  assert.equal(harness.activeOAuthTimers().length, 0, "manual completion must clear polling timer");
  assert.equal(harness.el("callbackInput").value, "", "manual completion clears current flow input");
  assert.equal(statusCalls.length, 0);

  // Also verify server-reported `completed` status stops polling.
  const harness2 = createHarness(async (url) => {
    const base = baseRoutes(url);
    if (base) return base;
    if (url === "./api/oauth/start") {
      return jsonResponse({
        flowId: "flow-C",
        authorizeUrl: "https://account.samsung.com/authorize",
        loopbackListening: true,
      });
    }
    if (url === "./api/oauth/status?flowId=flow-C") {
      return jsonResponse({ state: "completed" });
    }
    throw new Error(`Unexpected fetch: ${url}`);
  });
  await flushMicrotasks();

  harness2.el("oauthStartBtn").click();
  await flushMicrotasks();
  const [timer] = harness2.activeOAuthTimers();
  assert.ok(timer);
  await harness2.tickOAuthTimer(timer);
  assert.equal(harness2.activeOAuthTimers().length, 0, "completed poll state must clear polling timer");
});

// good-test: Completing a superseded flow A must never cancel flow B's polling timer or clear flow B's input.
test("stale manual completion from flow A preserves flow B timer and pasted input", async () => {
  let startCount = 0;
  const completeA = deferred();

  const harness = createHarness(async (url) => {
    const base = baseRoutes(url);
    if (base) return base;
    if (url === "./api/oauth/start") {
      startCount += 1;
      return jsonResponse({
        flowId: startCount === 1 ? "flow-A" : "flow-B",
        authorizeUrl: "https://account.samsung.com/authorize",
        loopbackListening: true,
      });
    }
    if (url === "./api/oauth/complete") {
      return completeA.promise;
    }
    if (url.startsWith("./api/oauth/status")) {
      return jsonResponse({ state: "waiting" });
    }
    throw new Error(`Unexpected fetch: ${url}`);
  });
  await flushMicrotasks();

  // Start flow A and submit manual completion (stays pending).
  harness.el("oauthStartBtn").click();
  await flushMicrotasks();
  harness.el("callbackInput").value = "payload-for-A";
  harness.el("oauthCompleteBtn").click();
  await flushMicrotasks();

  // Restart sign-in -> flow B starts and user pastes payload for B.
  harness.el("oauthStartBtn").click();
  await flushMicrotasks();
  const timersForB = harness.activeOAuthTimers();
  assert.equal(timersForB.length, 1, "flow B should have one active polling timer");
  harness.el("callbackInput").value = "payload-for-B";
  const statusForB = harness.el("oauthStatusMsg").textContent;

  // Now flow A's earlier completion resolves.
  completeA.resolve(
    jsonResponse({
      status: "Valid",
      profile: { name: "default", duids: ["DUID1"] },
    })
  );
  await flushMicrotasks();

  assert.equal(harness.activeOAuthTimers().length, 1, "flow B polling timer must remain active");
  assert.equal(harness.activeOAuthTimers()[0].id, timersForB[0].id);
  assert.equal(harness.el("callbackInput").value, "payload-for-B", "flow B pasted input must remain intact");
  assert.equal(harness.el("oauthStatusMsg").textContent, statusForB, "flow B status must not be overwritten");
});

// good-test: Double-clicking sign-in before /api/oauth/start returns must not create overlapping starts or orphaned timers.
test("overlapping sign-in clicks are prevented and leave exactly one active timer", async () => {
  const startRequests = [];
  const firstStart = deferred();

  const harness = createHarness(async (url) => {
    const base = baseRoutes(url);
    if (base) return base;
    if (url === "./api/oauth/start") {
      startRequests.push(url);
      return firstStart.promise;
    }
    throw new Error(`Unexpected fetch: ${url}`);
  });
  await flushMicrotasks();

  harness.el("oauthStartBtn").click();
  assert.equal(harness.el("oauthStartBtn").disabled, true, "start button disabled while start is in flight");
  // Second click before first /api/oauth/start resolves.
  harness.el("oauthStartBtn").click();
  await flushMicrotasks();

  assert.equal(startRequests.length, 1, "second click while in flight must not issue another /api/oauth/start");

  firstStart.resolve(
    jsonResponse({
      flowId: "flow-1",
      authorizeUrl: "https://account.samsung.com/authorize",
      loopbackListening: true,
    })
  );
  await flushMicrotasks();

  assert.equal(harness.el("oauthStartBtn").disabled, false, "start button re-enabled after start settles");
  assert.equal(harness.activeOAuthTimers().length, 1, "exactly one polling timer active");
});

// good-test: A delayed `captured` poll response from flow A must never complete flow B or stop flow B's timer.
test("delayed captured status from flow A does not complete flow B or cancel flow B polling", async () => {
  let startCount = 0;
  const pollA = deferred();
  const completeBodies = [];

  const harness = createHarness(async (url, opts) => {
    const base = baseRoutes(url);
    if (base) return base;
    if (url === "./api/oauth/start") {
      startCount += 1;
      return jsonResponse({
        flowId: startCount === 1 ? "flow-A" : "flow-B",
        authorizeUrl: "https://account.samsung.com/authorize",
        loopbackListening: true,
      });
    }
    if (url === "./api/oauth/status?flowId=flow-A") {
      return pollA.promise;
    }
    if (url === "./api/oauth/status?flowId=flow-B") {
      return jsonResponse({ state: "waiting" });
    }
    if (url === "./api/oauth/complete") {
      completeBodies.push(JSON.parse(opts.body));
      return jsonResponse({
        status: "Valid",
        profile: { name: "default", duids: ["DUID1"] },
      });
    }
    throw new Error(`Unexpected fetch: ${url}`);
  });
  await flushMicrotasks();

  // Start flow A and begin a poll that stays in flight.
  harness.el("oauthStartBtn").click();
  await flushMicrotasks();
  const [timerA] = harness.activeOAuthTimers();
  assert.ok(timerA);
  const tickAPromise = timerA.fn();
  await flushMicrotasks();

  // Start flow B while flow A's status request is still pending.
  harness.el("oauthStartBtn").click();
  await flushMicrotasks();
  const timersForB = harness.activeOAuthTimers();
  assert.equal(timersForB.length, 1);
  assert.notEqual(timersForB[0].id, timerA.id);
  const statusForB = harness.el("oauthStatusMsg").textContent;

  // Now flow A's delayed poll returns `captured`.
  pollA.resolve(jsonResponse({ state: "captured", email: "old@example.com", userId: "uid-old" }));
  await tickAPromise;
  await flushMicrotasks();

  assert.equal(completeBodies.length, 0, "stale captured response from flow A must not submit /api/oauth/complete");
  assert.equal(harness.activeOAuthTimers().length, 1, "flow B polling timer must stay active");
  assert.equal(harness.activeOAuthTimers()[0].id, timersForB[0].id);
  assert.equal(harness.el("oauthStatusMsg").textContent, statusForB, "flow B status message must remain unchanged");
});
