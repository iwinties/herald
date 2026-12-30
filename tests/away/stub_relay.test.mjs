// Tests for tests/away/stub_relay.mjs (Herald Anywhere local test bench).
// Run: node --test tests/away/*.test.mjs
import test from "node:test";
import assert from "node:assert/strict";
import http from "node:http";
import https from "node:https";
import tls from "node:tls";
import { randomBytes, X509Certificate } from "node:crypto";
import { spawn } from "node:child_process";
import { existsSync, mkdtempSync, readFileSync, rmSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { createStubRelay } from "./stub_relay.mjs";
import * as ref from "../fixtures/away_reference.mjs";

function listen(server) {
  return new Promise((resolve, reject) => {
    server.once("error", reject);
    server.listen(0, "127.0.0.1", () => {
      server.off("error", reject);
      const { port } = server.address();
      resolve(port);
    });
  });
}

function closeServer(server) {
  return new Promise((resolve) => {
    if (!server || !server.listening) return resolve();
    server.closeAllConnections?.();
    server.close(() => resolve());
  });
}

function httpJson(port, method, path, body = null, opts = {}) {
  const mod = opts.tls ? https : http;
  const raw = body !== null ? JSON.stringify(body) : null;
  const headers = { ...(opts.headers ?? {}) };
  if (raw !== null) {
    headers["Content-Type"] = "application/json";
    headers["Content-Length"] = Buffer.byteLength(raw);
  }
  return new Promise((resolve, reject) => {
    const req = mod.request(
      {
        hostname: "127.0.0.1",
        port,
        method,
        path,
        headers,
        agent: false,
        ca: opts.ca,
        rejectUnauthorized: opts.rejectUnauthorized ?? Boolean(opts.tls),
        servername: opts.servername ?? "localhost",
      },
      (res) => {
        const chunks = [];
        res.on("data", (c) => chunks.push(c));
        res.on("end", () => {
          const text = Buffer.concat(chunks).toString("utf8");
          let json = null;
          try { json = text ? JSON.parse(text) : null; } catch { /* raw text */ }
          resolve({ status: res.statusCode, headers: res.headers, text, json });
        });
      },
    );
    req.on("error", reject);
    if (raw !== null) req.write(raw);
    req.end();
  });
}

// Minimal RFC 6455 client for testing the stub's WebSocket upgrade, frames, pings and close codes.
function maskFrame(opcode, payloadBuf) {
  const mask = randomBytes(4);
  const len = payloadBuf.length;
  let head;
  if (len < 126) {
    head = Buffer.from([0x80 | opcode, 0x80 | len]);
  } else if (len < 65536) {
    head = Buffer.alloc(4);
    head[0] = 0x80 | opcode;
    head[1] = 0x80 | 126;
    head.writeUInt16BE(len, 2);
  } else {
    head = Buffer.alloc(10);
    head[0] = 0x80 | opcode;
    head[1] = 0x80 | 127;
    head.writeBigUInt64BE(BigInt(len), 2);
  }
  const masked = Buffer.from(payloadBuf);
  for (let i = 0; i < masked.length; i++) masked[i] ^= mask[i & 3];
  return Buffer.concat([head, mask, masked]);
}

function connectWs(port, { box, boxKey, path = "/v1/socket", tls: useTls = false, ca = undefined, authHeader = undefined } = {}) {
  const mod = useTls ? https : http;
  const wsKey = randomBytes(16).toString("base64");
  const headers = {
    Connection: "Upgrade",
    Upgrade: "websocket",
    "Sec-WebSocket-Version": "13",
    "Sec-WebSocket-Key": wsKey,
  };
  if (authHeader !== undefined) {
    if (authHeader !== null) headers.Authorization = authHeader;
  } else if (box && boxKey) {
    headers.Authorization = `Herald ${box} ${boxKey}`;
  }

  return new Promise((resolve, reject) => {
    const req = mod.request({
      hostname: "127.0.0.1",
      port,
      method: "GET",
      path,
      headers,
      agent: false,
      ca,
      rejectUnauthorized: Boolean(useTls),
      servername: "localhost",
    });

    req.on("response", (res) => {
      res.resume();
      resolve({ upgraded: false, status: res.statusCode, headers: res.headers });
    });

    req.on("upgrade", (res, socket, head) => {
      const incoming = [];
      const waiters = [];
      let closeInfo = null;
      const closeWaiters = [];
      let pongs = 0;
      const pongWaiters = [];
      let buf = head && head.length ? Buffer.from(head) : Buffer.alloc(0);

      function notifyFrames() {
        while (waiters.length > 0 && incoming.length > 0) {
          waiters.shift()(incoming.shift());
        }
      }

      function markClosed(code) {
        if (closeInfo !== null) return;
        closeInfo = { code };
        while (closeWaiters.length > 0) closeWaiters.shift()(closeInfo);
        while (waiters.length > 0) waiters.shift()(null);
      }

      function parseBuffer() {
        while (true) {
          if (buf.length < 2) return;
          const b0 = buf[0];
          const b1 = buf[1];
          const op = b0 & 0x0f;
          const masked = (b1 & 0x80) !== 0;
          let len = b1 & 0x7f;
          let off = 2;
          if (len === 126) {
            if (buf.length < off + 2) return;
            len = buf.readUInt16BE(off);
            off += 2;
          } else if (len === 127) {
            if (buf.length < off + 8) return;
            len = Number(buf.readBigUInt64BE(off));
            off += 8;
          }
          const maskLen = masked ? 4 : 0;
          if (buf.length < off + maskLen + len) return;
          off += maskLen;
          const payload = Buffer.from(buf.subarray(off, off + len));
          buf = buf.subarray(off + len);
          if (op === 0x1) {
            const text = payload.toString("utf8");
            let json = null;
            try { json = JSON.parse(text); } catch { /* raw text */ }
            incoming.push({ text, json });
            notifyFrames();
          } else if (op === 0x8) {
            const code = payload.length >= 2 ? payload.readUInt16BE(0) : 1005;
            markClosed(code);
          } else if (op === 0xa) {
            pongs += 1;
            while (pongWaiters.length > 0) pongWaiters.shift()(pongs);
          }
        }
      }

      socket.on("data", (chunk) => {
        buf = Buffer.concat([buf, chunk]);
        parseBuffer();
      });
      socket.on("close", () => markClosed(closeInfo?.code ?? 1006));
      socket.on("error", () => markClosed(closeInfo?.code ?? 1006));
      parseBuffer();

      resolve({
        upgraded: true,
        status: res.statusCode,
        headers: res.headers,
        socket,
        sendJson(obj) {
          socket.write(maskFrame(0x1, Buffer.from(JSON.stringify(obj), "utf8")));
        },
        sendPing(payload = "hi") {
          socket.write(maskFrame(0x9, Buffer.from(payload, "utf8")));
        },
        nextFrame(timeoutMs = 2000) {
          if (incoming.length > 0) return Promise.resolve(incoming.shift());
          if (closeInfo !== null) return Promise.resolve(null);
          return new Promise((resFrame, rejFrame) => {
            const timer = setTimeout(() => rejFrame(new Error("timed out waiting for frame")), timeoutMs);
            waiters.push((frame) => {
              clearTimeout(timer);
              resFrame(frame);
            });
          });
        },
        waitPong(timeoutMs = 2000) {
          if (pongs > 0) return Promise.resolve(pongs);
          return new Promise((resPong, rejPong) => {
            const timer = setTimeout(() => rejPong(new Error("timed out waiting for pong")), timeoutMs);
            pongWaiters.push((count) => {
              clearTimeout(timer);
              resPong(count);
            });
          });
        },
        waitClose(timeoutMs = 2000) {
          if (closeInfo !== null) return Promise.resolve(closeInfo);
          return new Promise((resClose, rejClose) => {
            const timer = setTimeout(() => rejClose(new Error("timed out waiting for ws close")), timeoutMs);
            closeWaiters.push((info) => {
              clearTimeout(timer);
              resClose(info);
            });
          });
        },
        close() {
          try { socket.destroy(); } catch { /* ignore */ }
        },
      });
    });

    req.on("error", reject);
    req.end();
  });
}

async function waitUntil(fn, timeoutMs = 2000) {
  const start = Date.now();
  while (Date.now() - start < timeoutMs) {
    const val = await fn();
    if (val) return val;
    await new Promise((r) => setImmediate(r));
  }
  throw new Error("timed out waiting for condition");
}

async function makeBoxAndLink(port, opts = {}) {
  const passResp = await httpJson(port, "POST", "/_stub/pass", {}, opts);
  assert.equal(passResp.status, 200);
  const boxId = randomBytes(16).toString("base64url");
  const boxKey = randomBytes(32).toString("base64url");
  const linkId = randomBytes(8).toString("base64url");
  const secret = randomBytes(32).toString("base64url");
  const linkKey = randomBytes(32).toString("base64url");
  const createResp = await httpJson(
    port,
    "POST",
    "/v1/box/create",
    {
      box_id: boxId,
      box_key_hash: ref.hashOf(boxKey),
      pass: passResp.json.pass,
      ticket: passResp.json.ticket,
      links: [{ link: linkId, secret_hash: ref.hashOf(secret) }],
    },
    opts,
  );
  assert.equal(createResp.status, 200);
  return {
    boxId,
    boxKey,
    box: createResp.json.box,
    linkId,
    secret,
    linkKey,
    pass: passResp.json.pass,
    ticket: passResp.json.ticket,
  };
}

test("additions_are_off_by_default", async () => {
  const { server } = createStubRelay();
  const port = await listen(server);
  let ws;
  try {
    const tlsStatus = await httpJson(port, "GET", "/_stub/tls");
    assert.equal(tlsStatus.status, 200);
    assert.equal(tlsStatus.json.enabled, false);

    const status0 = await httpJson(port, "GET", "/_stub/status");
    assert.equal(status0.status, 200);
    assert.equal(status0.json.ok, true);
    assert.deepEqual(status0.json.boxes, []);
    assert.equal(status0.json.has_box, false);
    assert.equal(status0.json.tv_online, false);
    assert.equal(status0.json.connects, 0);
    assert.equal(status0.json.create_calls, 0);
    assert.equal(status0.json.refused_upgrades, 0);
    assert.equal(status0.json.requests_with_credentials, 0);
    assert.deepEqual(status0.json.held_frames, []);
    assert.deepEqual(status0.json.frames_by_type, {});
    assert.deepEqual(status0.json.acks, []);
    assert.deepEqual(status0.json.dropped_acks, []);
    assert.deepEqual(status0.json.outs, []);
    assert.deepEqual(status0.json.unlinks, []);
    assert.deepEqual(status0.json.lefts, []);
    assert.equal(status0.json.offs, 0);

    // Normal E35 flow works with zero faults active: create -> connect -> plan -> send -> ack -> out -> got -> off -> off_done.
    const ctx = await makeBoxAndLink(port);
    ws = await connectWs(port, { box: ctx.box, boxKey: ctx.boxKey });
    assert.equal(ws.upgraded, true);
    const planFrame = await ws.nextFrame();
    assert.equal(planFrame.json.t, "plan");

    const msgId = "11111111111111111111111111111101";
    const sendResp = await httpJson(port, "POST", "/_stub/send", {
      box: ctx.box,
      link: ctx.linkId,
      secret: ctx.secret,
      key: ctx.linkKey,
      id: msgId,
      seq: 1,
      body: { title: "Check", message: "Plain default", duration: 30 },
    });
    assert.equal(sendResp.status, 200);
    assert.equal(sendResp.json.tv_online, true);

    const msgFrame = await ws.nextFrame();
    assert.equal(msgFrame.json.t, "msg");
    assert.equal(msgFrame.json.id, msgId);

    ws.sendJson({ t: "ack", link: ctx.linkId, id: msgId });
    const answerSealed = ref.seal(
      { k: ctx.linkKey, box_id: ctx.boxId, link: ctx.linkId },
      "down",
      JSON.stringify({ seq: 1, ref: msgId, state: "shown", reply: null, reason: null, tv: "Bench" }),
      randomBytes(12),
    );
    ws.sendJson({ t: "out", link: ctx.linkId, seq: 1, ref: msgId, push: false, sealed: answerSealed });
    const gotFrame = await ws.nextFrame();
    assert.deepEqual(gotFrame.json, { t: "got", link: ctx.linkId, seq: 1 });

    const status1 = await httpJson(port, "GET", "/_stub/status");
    assert.equal(status1.json.has_box, true);
    assert.equal(status1.json.create_calls, 1);
    assert.equal(status1.json.acks.length, 1);
    assert.equal(status1.json.outs.length, 1);
    assert.equal(status1.json.held_frames.length, 0);

    ws.sendJson({ t: "off" });
    const offDone = await ws.nextFrame();
    assert.deepEqual(offDone.json, { t: "off_done" });
    await ws.waitClose();

    const status2 = await httpJson(port, "GET", "/_stub/status");
    assert.equal(status2.json.has_box, false);
    assert.equal(status2.json.offs, 1);
  } finally {
    ws?.close();
    await closeServer(server);
  }
});

test("stub_answers_with_the_status_asked_for", async () => {
  const { server } = createStubRelay();
  const port = await listen(server);
  let ws;
  try {
    // 1. create_status for next N calls, with and without Retry-After.
    await httpJson(port, "POST", "/_stub/fault", {
      create_status: [
        { status: 401 },
        { status: 429, retry_after: 120 },
        { status: 503, retry_after: 30, error: "service_off" },
      ],
    });
    const passResp = await httpJson(port, "POST", "/_stub/pass", {});
    const boxId = randomBytes(16).toString("base64url");
    const boxKey = randomBytes(32).toString("base64url");
    const createBody = {
      box_id: boxId,
      box_key_hash: ref.hashOf(boxKey),
      pass: passResp.json.pass,
      ticket: passResp.json.ticket,
      links: [],
    };

    const r1 = await httpJson(port, "POST", "/v1/box/create", createBody);
    assert.equal(r1.status, 401);
    assert.equal(r1.headers["retry-after"], undefined);

    const r2 = await httpJson(port, "POST", "/v1/box/create", createBody);
    assert.equal(r2.status, 429);
    assert.equal(r2.headers["retry-after"], "120");

    const r3 = await httpJson(port, "POST", "/v1/box/create", createBody);
    assert.equal(r3.status, 503);
    assert.equal(r3.headers["retry-after"], "30");
    assert.equal(r3.json.error, "service_off");

    // Queue exhausted -> next create succeeds normally.
    const r4 = await httpJson(port, "POST", "/v1/box/create", createBody);
    assert.equal(r4.status, 200);
    const box = r4.json.box;

    // 2. socket_status for 401, 404 (twice), 426, 429, 503 with Retry-After.
    await httpJson(port, "POST", "/_stub/fault", {
      socket_status: [
        { status: 401 },
        { status: 404, count: 2 },
        { status: 426 },
        { status: 429, retry_after: 45 },
        { status: 503, retry_after: 90 },
      ],
    });

    for (const [expectedStatus, expectedRetry] of [
      [401, undefined],
      [404, undefined],
      [404, undefined],
      [426, undefined],
      [429, "45"],
      [503, "90"],
    ]) {
      const res = await connectWs(port, { box, boxKey });
      assert.equal(res.upgraded, false);
      assert.equal(res.status, expectedStatus);
      assert.equal(res.headers["retry-after"], expectedRetry);
    }

    // 3. close_code 4000 and 4002 after 101 upgrade (without sending plan).
    await httpJson(port, "POST", "/_stub/fault", { close_code: [4000, 4002] });
    for (const expectedCode of [4000, 4002]) {
      const c = await connectWs(port, { box, boxKey });
      assert.equal(c.upgraded, true);
      const closed = await c.waitClose();
      assert.equal(closed.code, expectedCode);
      c.close();
    }

    // Normal upgrade resumes once faults are drained.
    ws = await connectWs(port, { box, boxKey });
    assert.equal(ws.upgraded, true);
    const plan = await ws.nextFrame();
    assert.equal(plan.json.t, "plan");

    const status = await httpJson(port, "GET", "/_stub/status");
    assert.equal(status.json.create_calls, 4);
    assert.equal(status.json.refused_upgrades, 6);
    assert.deepEqual(status.json.refused_upgrade_statuses, [401, 404, 404, 426, 429, 503]);
  } finally {
    ws?.close();
    await closeServer(server);
  }
});

test("stub_holds_out_until_released", async () => {
  const { server } = createStubRelay();
  const port = await listen(server);
  let ws;
  let ws2;
  try {
    const ctx = await makeBoxAndLink(port);
    ws = await connectWs(port, { box: ctx.box, boxKey: ctx.boxKey });
    assert.equal((await ws.nextFrame()).json.t, "plan");

    await httpJson(port, "POST", "/_stub/fault", { hold_out: true });

    const msgId = "22222222222222222222222222222202";
    await httpJson(port, "POST", "/_stub/send", {
      box: ctx.box,
      link: ctx.linkId,
      secret: ctx.secret,
      key: ctx.linkKey,
      id: msgId,
      seq: 1,
      body: { title: "Hold", message: "Keep unapplied", duration: 30 },
    });
    const delivered = await ws.nextFrame();
    assert.equal(delivered.json.t, "msg");
    assert.equal(delivered.json.id, msgId);

    // Send ack and out while hold_out is enabled.
    ws.sendJson({ t: "ack", link: ctx.linkId, id: msgId });
    const sealedOut = ref.seal(
      { k: ctx.linkKey, box_id: ctx.boxId, link: ctx.linkId },
      "down",
      JSON.stringify({ seq: 1, ref: msgId, state: "shown", reply: null, reason: null, tv: "Bench" }),
      randomBytes(12),
    );
    ws.sendJson({ t: "out", link: ctx.linkId, seq: 1, ref: msgId, push: false, sealed: sealedOut });

    // Both ack and out must stay held and unapplied.
    const heldStatus = await waitUntil(async () => {
      const s = (await httpJson(port, "GET", "/_stub/status")).json;
      return s.held_frames.length === 2 ? s : null;
    });
    assert.equal(heldStatus.acks.length, 0);
    assert.equal(heldStatus.outs.length, 0);
    assert.deepEqual(heldStatus.held_frames.map((h) => h.kind), ["ack", "out"]);

    // Because ack was not applied, closing and reconnecting replays the same msg.
    ws.close();
    ws2 = await connectWs(port, { box: ctx.box, boxKey: ctx.boxKey });
    assert.equal((await ws2.nextFrame()).json.t, "plan");
    const replayed = await ws2.nextFrame();
    assert.equal(replayed.json.t, "msg");
    assert.equal(replayed.json.id, msgId);

    // Releasing applies the held ack and out and delivers got on the live socket.
    const rel = await httpJson(port, "POST", "/_stub/release", {});
    assert.equal(rel.status, 200);
    assert.equal(rel.json.released, 2);
    assert.equal(rel.json.remaining, 0);

    const got = await ws2.nextFrame();
    assert.deepEqual(got.json, { t: "got", link: ctx.linkId, seq: 1 });

    const afterStatus = (await httpJson(port, "GET", "/_stub/status")).json;
    assert.equal(afterStatus.held_frames.length, 0);
    assert.equal(afterStatus.acks.length, 1);
    assert.equal(afterStatus.outs.length, 1);
  } finally {
    ws?.close();
    ws2?.close();
    await closeServer(server);
  }
});

test("stub_end_makes_up_no_left", async () => {
  const { server } = createStubRelay();
  const port = await listen(server);
  let ws;
  let ws2;
  try {
    const ctx = await makeBoxAndLink(port);
    ws = await connectWs(port, { box: ctx.box, boxKey: ctx.boxKey });
    assert.equal((await ws.nextFrame()).json.t, "plan");

    // Queue an unacknowledged message before ending the plan.
    const msgId = "33333333333333333333333333333303";
    await httpJson(port, "POST", "/_stub/send", {
      box: ctx.box,
      link: ctx.linkId,
      secret: ctx.secret,
      key: ctx.linkKey,
      id: msgId,
      seq: 1,
      body: { title: "Pending", message: "Cleared on end", duration: 30 },
    });
    assert.equal((await ws.nextFrame()).json.t, "msg");

    // End the plan via /_stub/plan: must send ended and make up NO left.
    const endResp = await httpJson(port, "POST", "/_stub/plan", { box: ctx.box, ended: true });
    assert.equal(endResp.status, 200);
    const endFrame = await ws.nextFrame();
    assert.equal(endFrame.json.t, "ended");

    const status = (await httpJson(port, "GET", "/_stub/status")).json;
    assert.deepEqual(status.lefts, []);
    assert.deepEqual(status.boxes[0].links, [ctx.linkId]);

    // Reconnecting while ended with no real departures sends ONLY ended (no left, no queued msg).
    ws.close();
    ws2 = await connectWs(port, { box: ctx.box, boxKey: ctx.boxKey });
    const first = await ws2.nextFrame();
    assert.equal(first.json.t, "ended");
    // Send a sentinel frame via /_stub/frame to prove nothing else preceded or followed on connect.
    await httpJson(port, "POST", "/_stub/frame", { box: ctx.box, frame: { t: "sentinel" } });
    const second = await ws2.nextFrame();
    assert.equal(second.json.t, "sentinel");
  } finally {
    ws?.close();
    ws2?.close();
    await closeServer(server);
  }
});

// good-test: caught WsPeer leaving half-open upgraded sockets alive on client TCP close (missing "end" handler).
test("stub_reconnect_while_ended_sends_left_then_ended", async () => {
  const { server } = createStubRelay();
  const port = await listen(server);
  let ws;
  let ws2;
  try {
    const ctx = await makeBoxAndLink(port);
    // Add a second link that will leave before reconnect.
    ws = await connectWs(port, { box: ctx.box, boxKey: ctx.boxKey });
    assert.equal((await ws.nextFrame()).json.t, "plan");

    const leavingLink = randomBytes(8).toString("base64url");
    const leavingSecret = randomBytes(32).toString("base64url");
    ws.sendJson({ t: "link", link: leavingLink, secret_hash: ref.hashOf(leavingSecret) });
    assert.deepEqual((await ws.nextFrame()).json, { t: "linked", link: leavingLink });

    // Queue a message on the staying link (unacked) so we also prove no msg is sent when ended.
    await httpJson(port, "POST", "/_stub/send", {
      box: ctx.box,
      link: ctx.linkId,
      secret: ctx.secret,
      key: ctx.linkKey,
      id: "44444444444444444444444444444404",
      seq: 1,
      body: { title: "Waiting", message: "Must not replay after end", duration: 30 },
    });
    assert.equal((await ws.nextFrame()).json.t, "msg");

    // Disconnect TV before departure and plan end, so the departure stays outstanding on the server.
    ws.close();
    await waitUntil(async () => (await httpJson(port, "GET", "/_stub/status")).json.tv_online === false);

    // Real departure on leavingLink; staying link (ctx.linkId) does NOT leave.
    const leftResp = await httpJson(port, "POST", "/_stub/left", { box: ctx.box, link: leavingLink });
    assert.equal(leftResp.status, 200);

    // Plan ends.
    const endResp = await httpJson(port, "POST", "/_stub/plan", { box: ctx.box, ended: true });
    assert.equal(endResp.status, 200);

    // Reconnect while ended: MUST receive `left` for leavingLink FIRST, then `ended`, and NO `msg` or extra `left`.
    ws2 = await connectWs(port, { box: ctx.box, boxKey: ctx.boxKey });
    const f1 = await ws2.nextFrame();
    const f2 = await ws2.nextFrame();
    assert.deepEqual(f1.json, { t: "left", link: leavingLink });
    assert.equal(f2.json.t, "ended");

    await httpJson(port, "POST", "/_stub/frame", { box: ctx.box, frame: { t: "sentinel" } });
    const f3 = await ws2.nextFrame();
    assert.equal(f3.json.t, "sentinel");
  } finally {
    ws?.close();
    ws2?.close();
    await closeServer(server);
  }
});

test("stub_tls_presents_the_run_root", async () => {
  const { server, wrongServer, tlsMaterial, setWrongUrl } = createStubRelay({ tls: true });
  const port = await listen(server);
  const wrongPort = await listen(wrongServer);
  setWrongUrl(`https://127.0.0.1:${wrongPort}`);
  let ws;
  try {
    assert.ok(tlsMaterial.rootCert.includes("BEGIN CERTIFICATE"));
    assert.ok(tlsMaterial.wrongRootCert.includes("BEGIN CERTIFICATE"));
    assert.notEqual(tlsMaterial.rootCert, tlsMaterial.wrongRootCert);

    const runRoot = new X509Certificate(tlsMaterial.rootCert);
    const wrongRoot = new X509Certificate(tlsMaterial.wrongRootCert);
    assert.notEqual(runRoot.fingerprint256, wrongRoot.fingerprint256);

    // 1. Connecting to the main TLS server verifies cleanly against the run root.
    const peerInfo = await new Promise((resolve, reject) => {
      const sock = tls.connect(
        { host: "127.0.0.1", port, ca: tlsMaterial.rootCert, rejectUnauthorized: true, servername: "localhost" },
        () => {
          const cert = sock.getPeerCertificate(true);
          const authorized = sock.authorized;
          sock.end();
          resolve({ authorized, cert });
        },
      );
      sock.on("error", reject);
    });
    assert.equal(peerInfo.authorized, true);
    const presentedLeaf = new X509Certificate(peerInfo.cert.raw);
    assert.equal(presentedLeaf.verify(runRoot.publicKey), true);
    assert.equal(presentedLeaf.verify(wrongRoot.publicKey), false);

    // 2. Full create + WebSocket + ping works over TLS with the run root.
    const tlsOpts = { tls: true, ca: tlsMaterial.rootCert };
    const tlsEndpoint = await httpJson(port, "GET", "/_stub/tls", null, tlsOpts);
    assert.equal(tlsEndpoint.status, 200);
    assert.equal(tlsEndpoint.json.enabled, true);
    assert.equal(tlsEndpoint.json.root_ca_pem, tlsMaterial.rootCert);
    assert.equal(tlsEndpoint.json.wrong_url, `https://127.0.0.1:${wrongPort}`);

    const ctx = await makeBoxAndLink(port, tlsOpts);
    ws = await connectWs(port, { box: ctx.box, boxKey: ctx.boxKey, tls: true, ca: tlsMaterial.rootCert });
    assert.equal(ws.upgraded, true);
    assert.equal((await ws.nextFrame()).json.t, "plan");
    ws.sendPing("tls-ping");
    await ws.waitPong();

    // 3. Connecting to the wrong-cert server with the run root MUST fail TLS verification before sending credentials.
    const beforeCreds = (await httpJson(port, "GET", "/_stub/status", null, tlsOpts)).json.requests_with_credentials;
    await assert.rejects(
      () => httpJson(wrongPort, "POST", "/v1/box/create", { box_id: "x", box_key_hash: "y", pass: ctx.pass }, tlsOpts),
      (err) => err && (err.code === "UNABLE_TO_VERIFY_LEAF_SIGNATURE" || err.code === "SELF_SIGNED_CERT_IN_CHAIN" || err.code === "CERT_SIGNATURE_FAILURE" || /verify|certificate/i.test(err.message)),
    );
    const afterCreds = (await httpJson(port, "GET", "/_stub/status", null, tlsOpts)).json.requests_with_credentials;
    assert.equal(afterCreds, beforeCreds);
    const st = (await httpJson(port, "GET", "/_stub/status", null, tlsOpts)).json;
    assert.ok(st.frames_by_type.ping >= 1);
  } finally {
    ws?.close();
    await closeServer(wrongServer);
    await closeServer(server);
  }
});

test("stub_counts_requests_with_credentials", async () => {
  const { server, wrongServer, tlsMaterial } = createStubRelay({ tls: true });
  const port = await listen(server);
  const wrongPort = await listen(wrongServer);
  const tlsOpts = { tls: true, ca: tlsMaterial.rootCert };
  let ws;
  try {
    // Control endpoints do NOT count as requests with credentials.
    const s0 = (await httpJson(port, "GET", "/_stub/status", null, tlsOpts)).json;
    assert.equal(s0.requests_with_credentials, 0);
    await httpJson(port, "POST", "/_stub/pass", {}, tlsOpts);
    const s1 = (await httpJson(port, "GET", "/_stub/status", null, tlsOpts)).json;
    assert.equal(s1.requests_with_credentials, 0);

    // Failed TLS handshake against wrong cert must leave count at 0.
    await assert.rejects(() =>
      connectWs(wrongPort, { box: "a.b", boxKey: "k", tls: true, ca: tlsMaterial.rootCert }),
    );
    const s2 = (await httpJson(port, "GET", "/_stub/status", null, tlsOpts)).json;
    assert.equal(s2.requests_with_credentials, 0);

    // Real credential-bearing create (+1) and socket upgrade (+1) increment the counter.
    const ctx = await makeBoxAndLink(port, tlsOpts);
    const s3 = (await httpJson(port, "GET", "/_stub/status", null, tlsOpts)).json;
    assert.equal(s3.requests_with_credentials, 1);

    ws = await connectWs(port, { box: ctx.box, boxKey: ctx.boxKey, tls: true, ca: tlsMaterial.rootCert });
    assert.equal(ws.upgraded, true);
    const s4 = (await httpJson(port, "GET", "/_stub/status", null, tlsOpts)).json;
    assert.equal(s4.requests_with_credentials, 2);

    // Phone endpoint carrying secret (+1).
    await httpJson(port, "POST", "/v1/phone/sync", { box: ctx.box, link: ctx.linkId, secret: ctx.secret }, tlsOpts);
    const s5 = (await httpJson(port, "GET", "/_stub/status", null, tlsOpts)).json;
    assert.equal(s5.requests_with_credentials, 3);
  } finally {
    ws?.close();
    await closeServer(wrongServer);
    await closeServer(server);
  }
});

test("stub_pass_lengths_and_limits", async () => {
  const { server } = createStubRelay();
  const port = await listen(server);
  try {
    for (const [passLen, ticketLen] of [[1024, 4096], [1025, 4097], [300, 128]]) {
      const r = await httpJson(port, "POST", "/_stub/pass", {
        sub: "abcdef0123456789abcdef0123456789",
        plan: "yearly",
        env: "prod",
        iat: 1798500000,
        paid: 1798586400,
        exp: 1798586400,
        pass_length: passLen,
        ticket_length: ticketLen,
      });
      assert.equal(r.status, 200, `passLen=${passLen}, ticketLen=${ticketLen}`);
      assert.equal(r.json.pass.length, passLen);
      assert.equal(r.json.ticket.length, ticketLen);
      assert.ok(r.json.pass.startsWith("HRAP1."));
      assert.ok(r.json.ticket.startsWith("HRAH1."));
      const parts = r.json.pass.split(".");
      assert.equal(parts.length, 3);
      const claims = JSON.parse(ref.fromText(parts[1]).toString("utf8"));
      assert.deepEqual(claims, {
        v: 1,
        env: "prod",
        sub: "abcdef0123456789abcdef0123456789",
        plan: "yearly",
        paid: 1798586400,
        iat: 1798500000,
        exp: 1798586400,
      });
      const sigBytes = ref.fromText(parts[2]);
      assert.ok(sigBytes.length >= 8 && sigBytes.length <= 128);
      const ticketBytes = ref.fromText(r.json.ticket.slice(6));
      assert.ok(ticketBytes.length >= 28);
    }

    // Impossible canonical base64url ticket length (bodyLen % 4 === 1) is rejected cleanly.
    const bad = await httpJson(port, "POST", "/_stub/pass", { ticket_length: 47 });
    assert.equal(bad.status, 400);
  } finally {
    await closeServer(server);
  }
});

test("stub_plan_update_retry_raw_and_batch_frames", async () => {
  const { server } = createStubRelay();
  const port = await listen(server);
  let ws;
  try {
    const ctx = await makeBoxAndLink(port);
    ws = await connectWs(port, { box: ctx.box, boxKey: ctx.boxKey });
    assert.equal((await ws.nextFrame()).json.t, "plan");

    // /_stub/plan with updated through and earlier paid date.
    const planUpd = await httpJson(port, "POST", "/_stub/plan", {
      box: ctx.box,
      through: 1800000000,
      paid: 1799000000,
    });
    assert.equal(planUpd.status, 200);
    const updatedFrame = await ws.nextFrame();
    assert.equal(updatedFrame.json.t, "plan");
    assert.equal(updatedFrame.json.through, 1800000000);
    assert.equal(updatedFrame.json.paid, 1799000000);

    // good-test: caught /_stub/plan marking a newer box plan as ended when injecting a stale ended (iat < plan.iat) in A10.
    const staleIat = updatedFrame.json.iat - 100;
    const staleEnd = await httpJson(port, "POST", "/_stub/plan", {
      box: ctx.box,
      ended: true,
      sub: updatedFrame.json.sub,
      iat: staleIat,
    });
    assert.equal(staleEnd.status, 200);
    const staleFrame = await ws.nextFrame();
    assert.deepEqual(staleFrame.json, { t: "ended", sub: updatedFrame.json.sub, iat: staleIat });
    // TV following design 4.6 re-sends its newer pass after a stale ended; stub must reply `plan`, never `ended`!
    ws.sendJson({ t: "pass", pass: ctx.pass, ticket: ctx.ticket });
    const afterReSend = await ws.nextFrame();
    assert.equal(afterReSend.json.t, "plan");

    // /_stub/retry sends retry { after }.
    await httpJson(port, "POST", "/_stub/retry", { box: ctx.box, after: 120 });
    const retryFrame = await ws.nextFrame();
    assert.deepEqual(retryFrame.json, { t: "retry", after: 120 });

    // /_stub/frame with arbitrary non-JSON text.
    await httpJson(port, "POST", "/_stub/frame", { box: ctx.box, text: "not-json{{{" });
    const badText = await ws.nextFrame();
    assert.equal(badText.text, "not-json{{{");
    assert.equal(badText.json, null);

    // /_stub/frame with many frames in one write.
    const batch = Array.from({ length: 12 }, (_, i) => ({ t: "burst", n: i + 1 }));
    const burstResp = await httpJson(port, "POST", "/_stub/frame", { box: ctx.box, frames: batch });
    assert.equal(burstResp.status, 200);
    assert.equal(burstResp.json.sent, 12);
    for (let i = 1; i <= 12; i++) {
      const f = await ws.nextFrame();
      assert.deepEqual(f.json, { t: "burst", n: i });
    }
  } finally {
    ws?.close();
    await closeServer(server);
  }
});

test("stub_hold_linked_drop_got_and_off_loss_faults", async () => {
  const { server } = createStubRelay();
  const port = await listen(server);
  let ws;
  let ws2;
  try {
    const ctx = await makeBoxAndLink(port);
    ws = await connectWs(port, { box: ctx.box, boxKey: ctx.boxKey });
    assert.equal((await ws.nextFrame()).json.t, "plan");

    // 1. hold_linked stores the link at once and holds only the `linked` reply until /_stub/release.
    await httpJson(port, "POST", "/_stub/fault", { hold_linked: true });
    const newLink = randomBytes(8).toString("base64url");
    const newSecret = randomBytes(32).toString("base64url");
    ws.sendJson({ t: "link", link: newLink, secret_hash: ref.hashOf(newSecret) });
    await waitUntil(async () => {
      const st = (await httpJson(port, "GET", "/_stub/status")).json;
      return st.held_frames.some((h) => h.kind === "linked" && h.link === newLink);
    });
    const stWhileHeld = (await httpJson(port, "GET", "/_stub/status")).json;
    assert.ok(stWhileHeld.boxes[0].links.includes(newLink), "link must be stored when frame arrives");
    const rel = await httpJson(port, "POST", "/_stub/release", { kind: "linked" });
    assert.equal(rel.json.released, 1);
    assert.deepEqual((await ws.nextFrame()).json, { t: "linked", link: newLink });

    // good-test: caught /_stub/release recreating an unlinked link when releasing a late `linked` reply (A03).
    await httpJson(port, "POST", "/_stub/fault", { hold_linked: true });
    const abortedLink = randomBytes(8).toString("base64url");
    const abortedSecret = randomBytes(32).toString("base64url");
    ws.sendJson({ t: "link", link: abortedLink, secret_hash: ref.hashOf(abortedSecret) });
    await waitUntil(async () => {
      const st = (await httpJson(port, "GET", "/_stub/status")).json;
      return st.held_frames.some((h) => h.kind === "linked" && h.link === abortedLink);
    });
    ws.sendJson({ t: "unlink", link: abortedLink });
    assert.deepEqual((await ws.nextFrame()).json, { t: "unlinked", link: abortedLink });
    const relLate = await httpJson(port, "POST", "/_stub/release", { kind: "linked" });
    assert.equal(relLate.json.released, 1);
    assert.deepEqual((await ws.nextFrame()).json, { t: "linked", link: abortedLink });
    const stAfterLate = (await httpJson(port, "GET", "/_stub/status")).json;
    assert.equal(
      stAfterLate.boxes[0].links.includes(abortedLink),
      false,
      "releasing a late linked reply must not recreate a link that was already unlinked",
    );

    // 2. drop_got (boolean) suppresses got until cleared.
    await httpJson(port, "POST", "/_stub/fault", { drop_got: true });
    const sealed = ref.seal(
      { k: ctx.linkKey, box_id: ctx.boxId, link: ctx.linkId },
      "down",
      JSON.stringify({ seq: 1, ref: "55555555555555555555555555555505", state: "answered", reply: "two", reason: null, tv: "Bench" }),
      randomBytes(12),
    );
    ws.sendJson({ t: "out", link: ctx.linkId, seq: 1, ref: "55555555555555555555555555555505", push: true, sealed });
    await waitUntil(async () => (await httpJson(port, "GET", "/_stub/status")).json.outs.length === 1);
    await httpJson(port, "POST", "/_stub/frame", { box: ctx.box, frame: { t: "after_dropped_got" } });
    assert.equal((await ws.nextFrame()).json.t, "after_dropped_got");
    await httpJson(port, "POST", "/_stub/fault", { drop_got: false });

    // 3. drop_next_off loses the off request (box remains, no off_done).
    await httpJson(port, "POST", "/_stub/fault", { drop_next_off: 1 });
    ws.sendJson({ t: "off" });
    await waitUntil(async () => (await httpJson(port, "GET", "/_stub/status")).json.dropped_offs === 1);
    let st = (await httpJson(port, "GET", "/_stub/status")).json;
    assert.equal(st.has_box, true);
    assert.equal(st.offs, 0);
    assert.equal(st.frames_by_type.off, 1);

    // 4. drop_next_off_done deletes the box and drops the reply without sending off_done.
    await httpJson(port, "POST", "/_stub/fault", { drop_next_off_done: 1 });
    ws.sendJson({ t: "off" });
    await ws.waitClose();
    st = (await httpJson(port, "GET", "/_stub/status")).json;
    assert.equal(st.has_box, false);
    assert.equal(st.offs, 1);
    assert.equal(st.dropped_off_dones, 1);
    assert.equal(st.frames_by_type.off, 2);

    // Reconnecting now gets 404 (box was deleted even though reply was lost).
    ws2 = await connectWs(port, { box: ctx.box, boxKey: ctx.boxKey });
    assert.equal(ws2.upgraded, false);
    assert.equal(ws2.status, 404);
  } finally {
    ws?.close?.();
    ws2?.close?.();
    await closeServer(server);
  }
});

test("stub_cli_plain_and_tls_modes", async () => {
  const stubPath = new URL("./stub_relay.mjs", import.meta.url).pathname;

  async function spawnAndReadLines(args, expectedLines) {
    const child = spawn(process.execPath, [stubPath, ...args], { stdio: ["ignore", "pipe", "pipe"] });
    const lines = [];
    let buf = "";
    await new Promise((resolve, reject) => {
      const timer = setTimeout(() => reject(new Error(`timed out waiting for stub lines: ${lines.join("; ")}`)), 5000);
      child.stdout.on("data", (chunk) => {
        buf += chunk.toString("utf8");
        while (buf.includes("\n")) {
          const idx = buf.indexOf("\n");
          lines.push(buf.slice(0, idx).trim());
          buf = buf.slice(idx + 1);
          if (lines.length >= expectedLines) {
            clearTimeout(timer);
            resolve();
          }
        }
      });
      child.once("exit", (code) => {
        clearTimeout(timer);
        if (lines.length < expectedLines) reject(new Error(`stub exited early (${code}): ${lines.join("; ")}`));
      });
    });
    return { child, lines };
  }

  async function stopChild(child) {
    if (child.exitCode !== null) return;
    await new Promise((resolve) => {
      child.once("exit", resolve);
      child.kill("SIGTERM");
    });
  }

  // Default CLI mode is plain HTTP.
  const plain = await spawnAndReadLines(["--host", "127.0.0.1", "--port", "0"], 1);
  try {
    assert.match(plain.lines[0], /^READY http:\/\/127\.0\.0\.1:\d+$/);
    const port = Number(plain.lines[0].split(":").pop());
    const st = await httpJson(port, "GET", "/_stub/status");
    assert.equal(st.status, 200);
    assert.equal(st.json.ok, true);
  } finally {
    await stopChild(plain.child);
  }

  // --tls CLI mode writes run root + wrong root certs and serves both endpoints.
  const certDir = mkdtempSync(join(tmpdir(), "herald-stub-cli-tls-"));
  const secured = await spawnAndReadLines(["--host", "127.0.0.1", "--port", "0", "--tls", "--tls-out", certDir], 3);
  try {
    assert.match(secured.lines[0], /^READY https:\/\/127\.0\.0\.1:\d+$/);
    assert.equal(secured.lines[1], `TLS_ROOT ${join(certDir, "ca.pem")}`);
    assert.match(secured.lines[2], /^TLS_WRONG https:\/\/127\.0\.0\.1:\d+$/);
    assert.ok(existsSync(join(certDir, "ca.pem")));
    assert.ok(existsSync(join(certDir, "wrong-ca.pem")));
    const rootCa = readFileSync(join(certDir, "ca.pem"), "utf8");
    const port = Number(secured.lines[0].split(":").pop());
    const st = await httpJson(port, "GET", "/_stub/status", null, { tls: true, ca: rootCa });
    assert.equal(st.status, 200);
    assert.equal(st.json.ok, true);
  } finally {
    await stopChild(secured.child);
    rmSync(certDir, { recursive: true, force: true });
  }
});
