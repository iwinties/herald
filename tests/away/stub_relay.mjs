#!/usr/bin/env node
// Local stub relay for Herald Anywhere TV and phone tests (including emulator scene E35).
// Uses only Node built-ins and tests/fixtures/away_reference.mjs.
//
// Usage:
//   node tests/away/stub_relay.mjs [--host 127.0.0.1] [--port 0] [--tls] [--tls-out /dir] [--tls-san IP:10.0.2.2]
//   node tests/away/stub_relay.mjs --socket /path/to/relay.sock
import http from "node:http";
import https from "node:https";
import { execFileSync } from "node:child_process";
import { createHash, createHmac, randomBytes } from "node:crypto";
import { chmodSync, mkdirSync, mkdtempSync, readFileSync, rmSync, unlinkSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import * as ref from "../fixtures/away_reference.mjs";

const WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11";
const TAG_SECRET = "herald-stub-relay-box-tag-secret";

function parseArgs(argv) {
  const opts = { host: "127.0.0.1", port: 0, socket: null, tls: false, tlsOut: null, tlsWrongPort: 0, tlsSans: [] };
  for (let i = 0; i < argv.length; i++) {
    const a = argv[i];
    if (a === "--host" && i + 1 < argv.length) opts.host = argv[++i];
    else if (a === "--port" && i + 1 < argv.length) opts.port = Number(argv[++i]);
    else if (a === "--socket" && i + 1 < argv.length) opts.socket = argv[++i];
    else if (a === "--tls") opts.tls = true;
    else if (a === "--tls-out" && i + 1 < argv.length) opts.tlsOut = argv[++i];
    else if (a === "--tls-wrong-port" && i + 1 < argv.length) opts.tlsWrongPort = Number(argv[++i]);
    else if (a === "--tls-san" && i + 1 < argv.length) opts.tlsSans.push(argv[++i]);
  }
  return opts;
}

function isIpLiteral(host) {
  return /^\d{1,3}(\.\d{1,3}){3}$/.test(host) || host.includes(":");
}

function buildSanList(host, extraSans = []) {
  const sans = new Set(["IP:127.0.0.1", "IP:::1", "DNS:localhost"]);
  if (host && host !== "0.0.0.0" && host !== "::") {
    sans.add(isIpLiteral(host) ? `IP:${host}` : `DNS:${host}`);
  }
  for (const raw of extraSans) {
    for (const part of String(raw).split(",")) {
      const s = part.trim();
      if (s) sans.add(s);
    }
  }
  return [...sans].join(",");
}

function makeCaAndLeaf(dir, prefix, cnRoot, cnLeaf, sanLine) {
  const rootKeyPath = join(dir, `${prefix}-root.key`);
  const rootCertPath = join(dir, `${prefix}-root.crt`);
  const rootCfgPath = join(dir, `${prefix}-root.cnf`);
  const leafKeyPath = join(dir, `${prefix}-leaf.key`);
  const leafCsrPath = join(dir, `${prefix}-leaf.csr`);
  const leafCertPath = join(dir, `${prefix}-leaf.crt`);
  const leafExtPath = join(dir, `${prefix}-leaf.ext`);
  const serialPath = join(dir, `${prefix}-root.srl`);

  writeFileSync(
    rootCfgPath,
    [
      "[req]",
      "distinguished_name = dn",
      "x509_extensions = v3_ca",
      "prompt = no",
      "[dn]",
      `CN = ${cnRoot}`,
      "[v3_ca]",
      "basicConstraints = critical,CA:TRUE",
      "keyUsage = critical,keyCertSign,cRLSign",
      "subjectKeyIdentifier = hash",
    ].join("\n") + "\n",
  );
  writeFileSync(
    leafExtPath,
    [
      "basicConstraints = critical,CA:FALSE",
      "keyUsage = critical,digitalSignature",
      "extendedKeyUsage = serverAuth",
      `subjectAltName = ${sanLine}`,
    ].join("\n") + "\n",
  );

  execFileSync("openssl", ["ecparam", "-name", "prime256v1", "-genkey", "-noout", "-out", rootKeyPath], { stdio: "pipe" });
  execFileSync(
    "openssl",
    ["req", "-new", "-x509", "-key", rootKeyPath, "-sha256", "-days", "2", "-config", rootCfgPath, "-out", rootCertPath],
    { stdio: "pipe" },
  );
  execFileSync("openssl", ["ecparam", "-name", "prime256v1", "-genkey", "-noout", "-out", leafKeyPath], { stdio: "pipe" });
  execFileSync(
    "openssl",
    ["req", "-new", "-key", leafKeyPath, "-subj", `/CN=${cnLeaf}`, "-out", leafCsrPath],
    { stdio: "pipe" },
  );
  execFileSync(
    "openssl",
    [
      "x509", "-req", "-in", leafCsrPath, "-CA", rootCertPath, "-CAkey", rootKeyPath,
      "-CAcreateserial", "-CAserial", serialPath, "-out", leafCertPath, "-days", "2",
      "-sha256", "-extfile", leafExtPath,
    ],
    { stdio: "pipe" },
  );

  return {
    rootKey: readFileSync(rootKeyPath, "utf8"),
    rootCert: readFileSync(rootCertPath, "utf8"),
    leafKey: readFileSync(leafKeyPath, "utf8"),
    leafCert: readFileSync(leafCertPath, "utf8"),
  };
}

export function generateTlsMaterial({ host = "127.0.0.1", extraSans = [] } = {}) {
  const dir = mkdtempSync(join(tmpdir(), "herald-stub-tls-"));
  try {
    const sanLine = buildSanList(host, extraSans);
    const run = makeCaAndLeaf(dir, "run", "Herald Stub Run Root", "Herald Stub Run Server", sanLine);
    const wrong = makeCaAndLeaf(dir, "wrong", "Herald Stub Other Root", "Herald Stub Other Server", sanLine);
    return {
      sanLine,
      rootCert: run.rootCert,
      serverKey: run.leafKey,
      serverCert: run.leafCert,
      wrongRootCert: wrong.rootCert,
      wrongKey: wrong.leafKey,
      wrongCert: wrong.leafCert,
    };
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
}

function b64urlLen(byteCount) {
  return Math.ceil((byteCount * 4) / 3);
}

function buildPassAndTicket(doc, now) {
  const sub = typeof doc.sub === "string" ? doc.sub : "0123456789abcdef0123456789abcdef";
  const plan = typeof doc.plan === "string" ? doc.plan : "monthly";
  const env = typeof doc.env === "string" ? doc.env : "test";
  const iat = doc.iat !== undefined ? Number(doc.iat) : now - 60;
  const paid = doc.paid !== undefined ? Number(doc.paid) : now + 86400 * 30;
  const exp = doc.exp !== undefined ? Number(doc.exp) : paid;
  const claims = { v: 1, env, sub, plan, paid, iat, exp };

  let payloadJson = JSON.stringify(claims);
  let sigBytes = Buffer.alloc(64, 0x30);

  if (doc.pass_length !== undefined && doc.pass_length !== null) {
    const targetLen = Number(doc.pass_length);
    if (!Number.isInteger(targetLen) || targetLen < 1) return { error: "bad_pass_length" };
    const baseBytes = Buffer.byteLength(payloadJson, "utf8");
    let chosen = null;
    for (const sigLen of [64, 65, 66]) {
      const sigChars = b64urlLen(sigLen);
      const payloadChars = targetLen - 7 - sigChars; // "HRAP1." (6) + "." (1)
      if (payloadChars < 4 || payloadChars % 4 === 1) continue;
      const payloadBytes = Math.floor((payloadChars * 3) / 4);
      if (b64urlLen(payloadBytes) !== payloadChars || payloadBytes < baseBytes) continue;
      chosen = { sigLen, payloadBytes };
      break;
    }
    if (!chosen) return { error: "pass_length_too_short" };
    const padSpaces = chosen.payloadBytes - baseBytes;
    payloadJson = payloadJson.slice(0, -1) + " ".repeat(padSpaces) + "}";
    sigBytes = Buffer.alloc(chosen.sigLen, 0x30);
  }

  const pass = `HRAP1.${Buffer.from(payloadJson, "utf8").toString("base64url")}.${sigBytes.toString("base64url")}`;

  let ticketBytes = Buffer.alloc(48, 0x5a);
  if (doc.ticket_length !== undefined && doc.ticket_length !== null) {
    const targetLen = Number(doc.ticket_length);
    const bodyChars = targetLen - 6; // "HRAH1."
    if (!Number.isInteger(targetLen) || bodyChars < 38 || bodyChars % 4 === 1) {
      return { error: "bad_ticket_length" };
    }
    const rawLen = Math.floor((bodyChars * 3) / 4);
    if (rawLen < 28 || b64urlLen(rawLen) !== bodyChars) return { error: "bad_ticket_length" };
    ticketBytes = Buffer.alloc(rawLen, 0x5a);
  }
  const ticket = `HRAH1.${ticketBytes.toString("base64url")}`;

  return { pass, ticket, claims };
}

function defaultErrorForStatus(status) {
  if (status === 401) return "not_allowed";
  if (status === 404) return "no_box";
  if (status === 429) return "too_many_tvs";
  if (status === 503) return "try_again";
  return "fault";
}

function normalizeStatusQueue(spec, defaultCount, defaultRetryAfter, defaultError) {
  if (spec === null || spec === false || spec === 0) return [];
  const items = [];
  const pushOne = (entry) => {
    if (typeof entry === "number") {
      const count = Math.max(1, Number(defaultCount ?? 1));
      for (let i = 0; i < count; i++) {
        items.push({
          status: entry,
          retryAfter: defaultRetryAfter ?? null,
          error: defaultError ?? defaultErrorForStatus(entry),
        });
      }
    } else if (entry && typeof entry === "object") {
      const status = Number(entry.status);
      const count = Math.max(1, Number(entry.count ?? defaultCount ?? 1));
      for (let i = 0; i < count; i++) {
        items.push({
          status,
          retryAfter: entry.retry_after ?? defaultRetryAfter ?? null,
          error: entry.error ?? defaultError ?? defaultErrorForStatus(status),
        });
      }
    }
  };
  if (Array.isArray(spec)) {
    for (const entry of spec) pushOne(entry);
  } else {
    pushOne(spec);
  }
  return items;
}

const nowSec = () => Math.floor(Date.now() / 1000);
const boxTag = (boxId) => createHmac("sha256", TAG_SECRET).update(boxId).digest().subarray(0, 16).toString("base64url");
const boxIdOf = (box) => String(box ?? "").split(".")[0];

function parsePassClaims(raw) {
  if (typeof raw !== "string" || !raw.startsWith("HRAP1.")) return null;
  const parts = raw.split(".");
  if (parts.length !== 3) return null;
  try {
    return JSON.parse(ref.fromText(parts[1]).toString("utf8"));
  } catch {
    return null;
  }
}

// ---- Minimal RFC 6455 server connection (text, ping/pong, close, fragmented client frames)

function wsFrame(opcode, payloadBuf) {
  const len = payloadBuf.length;
  let head;
  if (len < 126) {
    head = Buffer.from([0x80 | opcode, len]);
  } else if (len < 65536) {
    head = Buffer.alloc(4);
    head[0] = 0x80 | opcode;
    head[1] = 126;
    head.writeUInt16BE(len, 2);
  } else {
    head = Buffer.alloc(10);
    head[0] = 0x80 | opcode;
    head[1] = 127;
    head.writeBigUInt64BE(BigInt(len), 2);
  }
  return Buffer.concat([head, payloadBuf]);
}

class WsPeer {
  constructor(socket, onText, onClose, onPing = null) {
    this.socket = socket;
    this.onText = onText;
    this.onClose = onClose;
    this.onPing = onPing;
    this.buf = Buffer.alloc(0);
    this.frag = null;
    this.closed = false;
    socket.on("data", (chunk) => this.#onData(chunk));
    socket.on("end", () => this.#finish());
    socket.on("close", () => this.#finish());
    socket.on("error", () => this.#finish());
  }

  sendText(text) {
    if (this.closed || this.socket.destroyed) return false;
    try {
      this.socket.write(wsFrame(0x1, Buffer.from(text, "utf8")));
      return true;
    } catch {
      return false;
    }
  }

  sendRawFrames(texts, opcode = 0x1) {
    if (this.closed || this.socket.destroyed) return false;
    try {
      const bufs = texts.map((t) => wsFrame(opcode, Buffer.from(t, "utf8")));
      this.socket.write(Buffer.concat(bufs));
      return true;
    } catch {
      return false;
    }
  }

  close(code = 1000) {
    if (this.closed) return;
    this.closed = true;
    try {
      const body = Buffer.alloc(2);
      body.writeUInt16BE(code, 0);
      this.socket.write(wsFrame(0x8, body));
    } catch { /* ignore */ }
    try { this.socket.end(); } catch { /* ignore */ }
    this.onClose();
  }

  destroy() {
    if (this.closed) return;
    this.closed = true;
    try { this.socket.destroy(); } catch { /* ignore */ }
    this.onClose();
  }

  #finish() {
    if (this.closed) return;
    this.closed = true;
    try { this.socket.destroy(); } catch { /* ignore */ }
    this.onClose();
  }

  #onData(chunk) {
    this.buf = Buffer.concat([this.buf, chunk]);
    while (!this.closed) {
      if (this.buf.length < 2) return;
      const b0 = this.buf[0];
      const b1 = this.buf[1];
      const fin = (b0 & 0x80) !== 0;
      const op = b0 & 0x0f;
      const masked = (b1 & 0x80) !== 0;
      let len = b1 & 0x7f;
      let off = 2;
      if (len === 126) {
        if (this.buf.length < off + 2) return;
        len = this.buf.readUInt16BE(off);
        off += 2;
      } else if (len === 127) {
        if (this.buf.length < off + 8) return;
        len = Number(this.buf.readBigUInt64BE(off));
        off += 8;
      }
      const maskLen = masked ? 4 : 0;
      if (this.buf.length < off + maskLen + len) return;
      const mask = masked ? this.buf.subarray(off, off + 4) : null;
      off += maskLen;
      const payload = Buffer.from(this.buf.subarray(off, off + len));
      this.buf = this.buf.subarray(off + len);
      if (mask) {
        for (let i = 0; i < payload.length; i++) payload[i] ^= mask[i & 3];
      }
      if (op === 0x8) {
        this.close(payload.length >= 2 ? payload.readUInt16BE(0) : 1000);
        return;
      }
      if (op === 0x9) {
        if (this.onPing) this.onPing(payload);
        try { this.socket.write(wsFrame(0xa, payload)); } catch { /* ignore */ }
        continue;
      }
      if (op === 0xa) continue;
      if (op === 0x1) this.frag = [payload];
      else if (op === 0x0 && this.frag) this.frag.push(payload);
      else continue;
      if (fin && this.frag) {
        const text = Buffer.concat(this.frag).toString("utf8");
        this.frag = null;
        this.onText(text);
      }
    }
  }
}

// ---- Relay state

export function createStubRelay(options = {}) {
  const tlsEnabled = Boolean(options.tls);
  const tlsMaterial = tlsEnabled
    ? generateTlsMaterial({ host: options.host ?? "127.0.0.1", extraSans: options.extraSans ?? [] })
    : null;
  let activeTlsCert = "run";
  let wrongUrl = null;
  let server;
  let wrongServer = null;

  let state;
  function reset() {
    if (state) {
      for (const b of state.boxes.values()) {
        if (b.ws) b.ws.close(1000);
      }
    }
    if (tlsEnabled && server && activeTlsCert !== "run") {
      activeTlsCert = "run";
      server.setSecureContext({
        key: tlsMaterial.serverKey,
        cert: `${tlsMaterial.serverCert}\n${tlsMaterial.rootCert}`,
      });
    }
    state = {
      boxes: new Map(), // box -> boxState
      genCounter: 0,
      connects: 0,
      createCalls: 0,
      refusedUpgrades: 0,
      refusedUpgradeStatuses: [],
      requestsWithCredentials: 0,
      tlsErrors: 0,
      wrongTlsConnections: 0,
      framesByType: {},
      heldFrames: [],
      acks: [],
      droppedAcks: [],
      outs: [],
      unlinks: [],
      lefts: [],
      offs: 0,
      droppedOffs: 0,
      droppedOffDones: 0,
      replayOnConnect: [], // { box, link, id, sealed } replayed on next TV reconnect after a dropped ack
      faults: {
        dropNextAck: 0,
        closeOnDroppedAck: false,
        dropNextGot: 0,
        dropGot: false,
        retryAfterClose: false,
        createStatuses: [],
        socketStatuses: [],
        closeCodes: [],
        holdOut: false,
        holdLinked: false,
        dropNextOff: 0,
        dropNextOffDone: 0,
      },
    };
  }
  reset();

  function makeLinkState(linkId, secretHash) {
    return {
      link: linkId,
      secretHash,
      srv: ref.newServer(`g${++state.genCounter}`),
      copies: new Map(), // id -> sealed string
      push: null,
    };
  }

  function sendJson(boxState, obj) {
    if (!boxState.ws) return false;
    return boxState.ws.sendText(JSON.stringify(obj));
  }

  function countFrame(type) {
    if (typeof type !== "string" || !type) return;
    state.framesByType[type] = (state.framesByType[type] ?? 0) + 1;
  }

  function deliverOnConnect(boxState) {
    const now = nowSec();
    if (boxState.planEnded) {
      for (const ls of boxState.links.values()) {
        if (ls.srv.left) sendJson(boxState, { t: "left", link: ls.link });
      }
      if (boxState.plan) {
        sendJson(boxState, { t: "ended", sub: boxState.plan.sub, iat: boxState.plan.iat });
      }
      return;
    }
    if (boxState.plan) {
      sendJson(boxState, { t: "plan", sub: boxState.plan.sub, iat: boxState.plan.iat, through: boxState.plan.end, paid: boxState.paidThrough });
    }
    const leftLinks = [];
    const cancels = [];
    const msgs = [];
    for (const ls of boxState.links.values()) {
      const frames = ref.serverSends(ls.srv, now);
      for (const f of frames) {
        if (f.t === "left") leftLinks.push({ t: "left", link: ls.link });
        else if (f.t === "msg") {
          const sealed = ls.copies.get(f.id);
          if (!sealed) continue;
          const row = ls.srv.rows.find((r) => r.id === f.id);
          const frame = { t: "msg", link: ls.link, id: f.id, sealed };
          if (row?.target) cancels.push(frame);
          else msgs.push(frame);
        }
      }
    }
    for (const f of [...leftLinks, ...cancels, ...msgs]) sendJson(boxState, f);
    const replays = state.replayOnConnect.filter((r) => r.box === boxState.box);
    state.replayOnConnect = state.replayOnConnect.filter((r) => r.box !== boxState.box);
    for (const r of replays) sendJson(boxState, { t: "msg", link: r.link, id: r.id, sealed: r.sealed });
  }

  function applyAck(boxState, f, now) {
    if (state.faults.dropNextAck > 0) {
      state.faults.dropNextAck -= 1;
      state.droppedAcks.push({ box: boxState.box, ...f, at: now });
      const ls = boxState.links.get(f.link);
      const sealed = ls?.copies.get(f.id);
      if (sealed) state.replayOnConnect.push({ box: boxState.box, link: f.link, id: f.id, sealed });
      if (state.faults.closeOnDroppedAck && boxState.ws) {
        if (state.faults.retryAfterClose) sendJson(boxState, { t: "retry", after: 0 });
        boxState.ws.close(1000);
      }
      return;
    }
    state.acks.push({ box: boxState.box, ...f, at: now });
    const ls = boxState.links.get(f.link);
    if (ls) {
      ref.serverAck(ls.srv, { id: f.id, bad: Boolean(f.bad) }, now);
      ls.copies.delete(f.id);
    }
  }

  function applyOut(boxState, f, now) {
    state.outs.push({ box: boxState.box, ...f, at: now });
    const ls = boxState.links.get(f.link);
    if (ls) {
      ref.serverOut(ls.srv, { t: "out", seq: f.seq, ref: f.ref, push: Boolean(f.push), sealed: f.sealed }, now);
      ls.copies.delete(f.ref);
    }
    if (state.faults.dropGot) return;
    if (state.faults.dropNextGot > 0) {
      state.faults.dropNextGot -= 1;
      return;
    }
    sendJson(boxState, { t: "got", link: f.link, seq: f.seq });
  }

  function storeLink(boxState, link, secretHash) {
    if (!boxState.links.has(link)) {
      boxState.links.set(link, makeLinkState(link, secretHash));
    }
  }

  function applyLinked(boxState, link, secretHash) {
    storeLink(boxState, link, secretHash);
    sendJson(boxState, { t: "linked", link });
  }

  function handleTvFrame(boxState, text) {
    let f;
    try { f = JSON.parse(text); } catch { return; }
    const now = nowSec();
    countFrame(f?.t);
    if (f.t === "pass") {
      const claims = parsePassClaims(f.pass);
      if (claims) {
        const next = { sub: claims.sub, iat: claims.iat, end: claims.exp };
        if (ref.counts(boxState.plan, next, now)) {
          boxState.plan = next;
          boxState.paidThrough = claims.paid;
          boxState.planEnded = false;
        }
      }
      if (boxState.plan && !boxState.planEnded) {
        sendJson(boxState, { t: "plan", sub: boxState.plan.sub, iat: boxState.plan.iat, through: boxState.plan.end, paid: boxState.paidThrough });
      } else if (boxState.plan) {
        sendJson(boxState, { t: "ended", sub: boxState.plan.sub, iat: boxState.plan.iat });
      }
    } else if (f.t === "link") {
      // Real server processes frames in order: store link at once, hold only the `linked` reply.
      storeLink(boxState, f.link, f.secret_hash);
      if (state.faults.holdLinked) {
        state.heldFrames.push({ kind: "linked", box: boxState.box, link: f.link, at: now });
        return;
      }
      sendJson(boxState, { t: "linked", link: f.link });
    } else if (f.t === "unlink") {
      boxState.links.delete(f.link);
      state.unlinks.push({ box: boxState.box, link: f.link, at: now });
      sendJson(boxState, { t: "unlinked", link: f.link });
    } else if (f.t === "off") {
      if (state.faults.dropNextOff > 0) {
        state.faults.dropNextOff -= 1;
        state.droppedOffs += 1;
        return;
      }
      if (state.faults.dropNextOffDone > 0) {
        state.faults.dropNextOffDone -= 1;
        state.droppedOffDones += 1;
        state.offs += 1;
        state.boxes.delete(boxState.box);
        if (boxState.ws) boxState.ws.destroy();
        return;
      }
      state.offs += 1;
      sendJson(boxState, { t: "off_done" });
      if (boxState.ws) boxState.ws.close(1000);
      state.boxes.delete(boxState.box);
    } else if (f.t === "ack") {
      if (state.faults.holdOut) {
        state.heldFrames.push({ kind: "ack", box: boxState.box, frame: f, at: now });
        return;
      }
      applyAck(boxState, f, now);
    } else if (f.t === "out") {
      if (state.faults.holdOut) {
        state.heldFrames.push({ kind: "out", box: boxState.box, frame: f, at: now });
        return;
      }
      applyOut(boxState, f, now);
    }
  }

  function authPhone(doc) {
    const boxState = state.boxes.get(doc.box);
    if (!boxState) return { error: [404, "no_box"] };
    const ls = boxState.links.get(doc.link);
    if (!ls || ls.srv.left) return { error: [404, "link_gone"] };
    let secretHash;
    try { secretHash = ref.hashOf(doc.secret); } catch { return { error: [401, "not_allowed"] }; }
    if (secretHash !== ls.secretHash) return { error: [401, "not_allowed"] };
    return { boxState, ls };
  }

  function phoneSendOrCancel(doc, isCancel) {
    const checked = authPhone(doc);
    if (checked.error) return checked.error;
    const { boxState, ls } = checked;
    const now = nowSec();
    if (boxState.planEnded) return [402, "ended"];
    const target = isCancel ? doc.target : null;
    const beforeLen = ls.srv.rows.length;
    const res = ref.serverTakes(ls.srv, { id: doc.id, exp: doc.exp, target }, now);
    if (res === "link_gone") return [404, "link_gone"];
    if (res === "no_box") return [404, "no_box"];
    if (res === "bad_time") return [400, "bad_time"];
    if (res === "bad_request") return [400, "bad_request"];
    if (ls.srv.rows.length > beforeLen) {
      const added = ls.srv.rows.at(-1);
      if (added.copy) ls.copies.set(doc.id, doc.sealed);
      if (isCancel) ls.copies.delete(target);
      if (boxState.ws && added.copy) {
        sendJson(boxState, { t: "msg", link: ls.link, id: doc.id, sealed: doc.sealed });
      }
    }
    return [200, { ok: true, state: res, tv_online: Boolean(boxState.ws) }];
  }

  function readBody(req) {
    return new Promise((resolve, reject) => {
      const chunks = [];
      req.on("data", (c) => chunks.push(c));
      req.on("end", () => {
        const text = Buffer.concat(chunks).toString("utf8");
        if (!text) return resolve({});
        try { resolve(JSON.parse(text)); } catch { reject(new Error("bad_json")); }
      });
      req.on("error", reject);
    });
  }

  function reply(res, status, body, extraHeaders = {}) {
    const raw = JSON.stringify(body);
    res.writeHead(status, {
      "Content-Type": "application/json",
      "Content-Length": Buffer.byteLength(raw),
      ...extraHeaders,
    });
    res.end(raw);
  }

  function trackCredentials(req, path, doc) {
    if (path.startsWith("/_stub/")) return;
    if (req.headers.authorization) {
      state.requestsWithCredentials += 1;
      return;
    }
    if (path === "/v1/box/create" && (doc?.pass || doc?.ticket || doc?.box_key_hash)) {
      state.requestsWithCredentials += 1;
      return;
    }
    if (path.startsWith("/v1/phone/") && (doc?.secret || doc?.pass || doc?.ticket)) {
      state.requestsWithCredentials += 1;
    }
  }

  function selectTargetBoxes(doc) {
    if (doc.box) {
      const found = state.boxes.get(doc.box);
      return found ? [found] : null;
    }
    return [...state.boxes.values()];
  }

  async function requestHandler(req, res) {
    const path = (req.url ?? "/").split("?")[0];
    let doc;
    try {
      doc = req.method === "GET" ? {} : await readBody(req);
    } catch {
      trackCredentials(req, path, null);
      return reply(res, 400, { ok: false, error: "bad_request" });
    }
    trackCredentials(req, path, doc);

    if (req.method === "POST" && path === "/v1/box/create") {
      state.createCalls += 1;
      if (state.faults.createStatuses.length > 0) {
        const fault = state.faults.createStatuses.shift();
        const headers = fault.retryAfter !== null && fault.retryAfter !== undefined
          ? { "Retry-After": String(fault.retryAfter) }
          : {};
        return reply(res, fault.status, { ok: false, error: fault.error }, headers);
      }
      const { box_id: boxId, box_key_hash: boxKeyHash, pass, links = [] } = doc;
      if (!boxId || !boxKeyHash || !pass) return reply(res, 400, { ok: false, error: "bad_request" });
      const claims = parsePassClaims(pass);
      if (!claims) return reply(res, 401, { ok: false, error: "not_allowed" });
      const box = `${boxId}.${boxTag(boxId)}`;
      let boxState = state.boxes.get(box);
      if (boxState) {
        if (boxState.boxKeyHash !== boxKeyHash) return reply(res, 401, { ok: false, error: "not_allowed" });
      } else {
        boxState = {
          boxId,
          box,
          boxKeyHash,
          plan: { sub: claims.sub, iat: claims.iat, end: claims.exp },
          paidThrough: claims.paid,
          planEnded: false,
          links: new Map(),
          ws: null,
        };
        for (const l of links) {
          boxState.links.set(l.link, makeLinkState(l.link, l.secret_hash));
        }
        state.boxes.set(box, boxState);
      }
      return reply(res, 200, { ok: true, box, paid_through: boxState.paidThrough });
    }

    if (req.method === "GET" && path === "/v1/socket" && state.faults.socketStatuses.length > 0) {
      const fault = state.faults.socketStatuses.shift();
      state.refusedUpgrades += 1;
      state.refusedUpgradeStatuses.push(fault.status);
      const headers = fault.retryAfter !== null && fault.retryAfter !== undefined
        ? { "Retry-After": String(fault.retryAfter) }
        : {};
      return reply(res, fault.status, { ok: false, error: fault.error }, headers);
    }

    if (req.method === "POST" && path === "/v1/phone/send") {
      const [status, body] = phoneSendOrCancel(doc, false);
      return reply(res, status, typeof body === "string" ? { ok: false, error: body } : body);
    }

    if (req.method === "POST" && path === "/v1/phone/cancel") {
      const [status, body] = phoneSendOrCancel(doc, true);
      return reply(res, status, typeof body === "string" ? { ok: false, error: body } : body);
    }

    if (req.method === "POST" && path === "/v1/phone/sync") {
      const checked = authPhone(doc);
      if (checked.error) return reply(res, checked.error[0], { ok: false, error: checked.error[1] });
      const { boxState, ls } = checked;
      ref.serverTime(ls.srv, nowSec());
      const page = ref.serverSync(ls.srv, doc.cursor ?? null);
      return reply(res, 200, {
        ok: true,
        tv_online: Boolean(boxState.ws),
        plan: boxState.planEnded ? "ended" : "on",
        paid_through: boxState.paidThrough,
        push: Boolean(ls.push),
        rows: page.rows.map((r) => ({ id: r.id, state: r.state, ...(r.answer?.sealed ? { sealed: r.answer.sealed } : {}) })),
        next: page.next,
        more: page.more,
      });
    }

    if (req.method === "POST" && path === "/v1/phone/push") {
      const checked = authPhone(doc);
      if (checked.error) return reply(res, checked.error[0], { ok: false, error: checked.error[1] });
      checked.ls.push = doc.platform ? { platform: doc.platform, target: doc.target, env: doc.env } : null;
      return reply(res, 200, { ok: true });
    }

    if (req.method === "POST" && path === "/v1/phone/pass") {
      const checked = authPhone(doc);
      if (checked.error) return reply(res, checked.error[0], { ok: false, error: checked.error[1] });
      const claims = parsePassClaims(doc.pass);
      if (!claims) return reply(res, 400, { ok: false, error: "bad_request" });
      const next = { sub: claims.sub, iat: claims.iat, end: claims.exp };
      if (ref.counts(checked.boxState.plan, next, nowSec())) {
        checked.boxState.plan = next;
        checked.boxState.paidThrough = claims.paid;
        checked.boxState.planEnded = false;
      }
      return reply(res, 200, { ok: true, paid_through: checked.boxState.paidThrough });
    }

    if (req.method === "POST" && path === "/v1/phone/leave") {
      const checked = authPhone(doc);
      if (checked.error) return reply(res, checked.error[0], { ok: false, error: checked.error[1] });
      const { boxState, ls } = checked;
      ref.serverLeaves(ls.srv, nowSec());
      ls.copies.clear();
      state.lefts.push({ box: boxState.box, link: ls.link });
      sendJson(boxState, { t: "left", link: ls.link });
      return reply(res, 200, { ok: true });
    }

    // ---- Test control endpoints

    if (req.method === "GET" && path === "/_stub/status") {
      const boxes = [];
      for (const b of state.boxes.values()) {
        boxes.push({ box: b.box, tv_online: Boolean(b.ws), links: [...b.links.keys()] });
      }
      return reply(res, 200, {
        ok: true,
        boxes,
        has_box: boxes.length > 0,
        tv_online: boxes.some((b) => b.tv_online),
        connects: state.connects,
        create_calls: state.createCalls,
        refused_upgrades: state.refusedUpgrades,
        refused_upgrade_statuses: [...state.refusedUpgradeStatuses],
        requests_with_credentials: state.requestsWithCredentials,
        tls_errors: state.tlsErrors,
        wrong_tls_connections: state.wrongTlsConnections,
        frames_by_type: { ...state.framesByType },
        held_frames: state.heldFrames.map((h) => ({
          kind: h.kind,
          box: h.box,
          link: h.link ?? h.frame?.link ?? null,
          id: h.frame?.id ?? h.frame?.ref ?? null,
          seq: h.frame?.seq ?? null,
          at: h.at,
        })),
        acks: state.acks,
        dropped_acks: state.droppedAcks,
        outs: state.outs,
        unlinks: state.unlinks,
        lefts: state.lefts,
        offs: state.offs,
        dropped_offs: state.droppedOffs,
        dropped_off_dones: state.droppedOffDones,
      });
    }

    if (req.method === "POST" && path === "/_stub/pass") {
      const built = buildPassAndTicket(doc, nowSec());
      if (built.error) return reply(res, 400, { ok: false, error: built.error });
      return reply(res, 200, { ok: true, ...built });
    }

    if (req.method === "POST" && path === "/_stub/plan") {
      const targets = selectTargetBoxes(doc);
      if (targets === null) return reply(res, 404, { ok: false, error: "no_box" });
      for (const b of targets) {
        if (doc.ended === true) {
          const sub = doc.sub ?? b.plan?.sub;
          const iat = doc.iat !== undefined ? Number(doc.iat) : b.plan?.iat;
          const isStaleEnded = Boolean(
            b.plan && (
              (doc.sub !== undefined && doc.sub !== b.plan.sub) ||
              (doc.iat !== undefined && Number(doc.iat) < b.plan.iat)
            ),
          );
          if (!isStaleEnded) {
            b.planEnded = true;
            for (const ls of b.links.values()) {
              ls.copies.clear();
              for (const r of ls.srv.rows) {
                if (r.copy) {
                  r.copy = false;
                  if (r.state === "queued") r.state = "unconfirmed";
                }
              }
            }
            state.replayOnConnect = state.replayOnConnect.filter((r) => r.box !== b.box);
          }
          if (sub !== undefined && iat !== undefined) {
            sendJson(b, { t: "ended", sub, iat });
          }
        } else {
          if (!b.plan) b.plan = { sub: doc.sub ?? "0123456789abcdef0123456789abcdef", iat: nowSec(), end: nowSec() + 86400 };
          if (doc.sub !== undefined) b.plan.sub = doc.sub;
          if (doc.iat !== undefined) b.plan.iat = Number(doc.iat);
          if (doc.through !== undefined) b.plan.end = Number(doc.through);
          if (doc.paid !== undefined) b.paidThrough = Number(doc.paid);
          b.planEnded = false;
          sendJson(b, { t: "plan", sub: b.plan.sub, iat: b.plan.iat, through: b.plan.end, paid: b.paidThrough });
        }
      }
      return reply(res, 200, { ok: true, updated: targets.length });
    }

    if (req.method === "POST" && path === "/_stub/retry") {
      const targets = selectTargetBoxes(doc);
      if (targets === null) return reply(res, 404, { ok: false, error: "no_box" });
      const after = Number(doc.after ?? 0);
      let sent = 0;
      for (const b of targets) {
        if (b.ws) {
          if (sendJson(b, { t: "retry", after })) sent += 1;
          if (doc.close || doc.code !== undefined) b.ws.close(Number(doc.code ?? 1000));
        }
      }
      return reply(res, 200, { ok: true, sent });
    }

    if (req.method === "POST" && path === "/_stub/frame") {
      const targets = selectTargetBoxes(doc);
      if (targets === null) return reply(res, 404, { ok: false, error: "no_box" });
      let payloads = [];
      if (Array.isArray(doc.frames)) {
        payloads = doc.frames.map((item) => (typeof item === "string" ? item : JSON.stringify(item)));
      } else if (typeof doc.text === "string") {
        payloads = [doc.text];
      } else if (doc.frame !== undefined) {
        payloads = [typeof doc.frame === "string" ? doc.frame : JSON.stringify(doc.frame)];
      } else {
        return reply(res, 400, { ok: false, error: "bad_request" });
      }
      const opcode = doc.opcode !== undefined ? Number(doc.opcode) : 0x1;
      let sent = 0;
      for (const b of targets) {
        if (b.ws && b.ws.sendRawFrames(payloads, opcode)) sent += payloads.length;
      }
      return reply(res, 200, { ok: true, sent });
    }

    if (req.method === "POST" && path === "/_stub/release") {
      const kind = doc.kind ?? "all";
      const keepHolding = Boolean(doc.keep_holding);
      const now = nowSec();
      const remaining = [];
      let released = 0;
      const toRelease = [];
      for (const item of state.heldFrames) {
        const matches = kind === "all" || item.kind === kind
          || (kind === "out" && (item.kind === "ack" || item.kind === "out"));
        if (matches) toRelease.push(item);
        else remaining.push(item);
      }
      state.heldFrames = remaining;
      if (!keepHolding) {
        if (kind === "all" || kind === "out" || kind === "ack") state.faults.holdOut = false;
        if (kind === "all" || kind === "linked") state.faults.holdLinked = false;
      }
      for (const item of toRelease) {
        const boxState = state.boxes.get(item.box);
        if (!boxState) continue;
        if (item.kind === "ack") applyAck(boxState, item.frame, now);
        else if (item.kind === "out") applyOut(boxState, item.frame, now);
        else if (item.kind === "linked") sendJson(boxState, { t: "linked", link: item.link });
        released += 1;
      }
      return reply(res, 200, { ok: true, released, remaining: state.heldFrames.length });
    }

    if (req.method === "GET" && path === "/_stub/tls") {
      if (!tlsEnabled) return reply(res, 200, { ok: true, enabled: false });
      return reply(res, 200, {
        ok: true,
        enabled: true,
        active: activeTlsCert,
        san: tlsMaterial.sanLine,
        root_ca_pem: tlsMaterial.rootCert,
        server_cert_pem: tlsMaterial.serverCert,
        wrong_root_ca_pem: tlsMaterial.wrongRootCert,
        wrong_cert_pem: tlsMaterial.wrongCert,
        wrong_url: wrongUrl,
      });
    }

    if (req.method === "POST" && path === "/_stub/tls") {
      if (!tlsEnabled) return reply(res, 400, { ok: false, error: "tls_not_enabled" });
      if (doc.cert !== "run" && doc.cert !== "wrong") return reply(res, 400, { ok: false, error: "bad_request" });
      activeTlsCert = doc.cert;
      if (doc.cert === "run") {
        server.setSecureContext({
          key: tlsMaterial.serverKey,
          cert: `${tlsMaterial.serverCert}\n${tlsMaterial.rootCert}`,
        });
      } else {
        server.setSecureContext({
          key: tlsMaterial.wrongKey,
          cert: `${tlsMaterial.wrongCert}\n${tlsMaterial.wrongRootCert}`,
        });
      }
      return reply(res, 200, { ok: true, active: activeTlsCert });
    }

    if (req.method === "POST" && path === "/_stub/seal") {
      const linkObj = { k: doc.key, box_id: boxIdOf(doc.box), link: doc.link };
      const sealed = ref.seal(linkObj, doc.dir ?? "up", doc.json, randomBytes(12));
      return reply(res, 200, { ok: true, sealed });
    }

    if (req.method === "POST" && path === "/_stub/open") {
      const linkObj = { k: doc.key, box_id: boxIdOf(doc.box), link: doc.link };
      const json = ref.open(linkObj, doc.dir ?? "down", doc.sealed);
      return reply(res, 200, { ok: true, json, data: JSON.parse(json) });
    }

    if (req.method === "POST" && path === "/_stub/send") {
      const linkObj = { k: doc.key, box_id: boxIdOf(doc.box), link: doc.link };
      const exp = doc.exp ?? nowSec() + 3600;
      const plain = JSON.stringify({
        id: doc.id,
        seq: doc.seq,
        exp,
        req: { method: doc.method ?? "POST", path: doc.path ?? "/v1/companion/cards", body: doc.body },
      });
      const sealed = ref.seal(linkObj, "up", plain, randomBytes(12));
      const [status, body] = phoneSendOrCancel({ box: doc.box, link: doc.link, secret: doc.secret, id: doc.id, exp, sealed }, false);
      return reply(res, status, typeof body === "string" ? { ok: false, error: body } : body);
    }

    if (req.method === "POST" && path === "/_stub/cancel") {
      const linkObj = { k: doc.key, box_id: boxIdOf(doc.box), link: doc.link };
      const exp = doc.exp ?? nowSec() + 3600;
      const plain = JSON.stringify({
        id: doc.id,
        exp,
        cancel: { id: doc.target_id, seq: doc.target_seq },
      });
      const sealed = ref.seal(linkObj, "up", plain, randomBytes(12));
      const [status, body] = phoneSendOrCancel(
        { box: doc.box, link: doc.link, secret: doc.secret, id: doc.id, target: doc.target_id, exp, sealed },
        true,
      );
      return reply(res, status, typeof body === "string" ? { ok: false, error: body } : body);
    }

    if (req.method === "POST" && path === "/_stub/answers") {
      const linkObj = { k: doc.key, box_id: boxIdOf(doc.box), link: doc.link };
      const answers = [];
      for (const o of state.outs) {
        if (doc.box && o.box !== doc.box) continue;
        if (doc.link && o.link !== doc.link) continue;
        try {
          const json = ref.open(linkObj, "down", o.sealed);
          answers.push({ ...JSON.parse(json), push: Boolean(o.push), outer_seq: o.seq });
        } catch (err) {
          answers.push({ error: String(err), outer_seq: o.seq, ref: o.ref });
        }
      }
      return reply(res, 200, { ok: true, answers });
    }

    if (req.method === "POST" && path === "/_stub/fault") {
      if (doc.drop_next_ack !== undefined) state.faults.dropNextAck = Number(doc.drop_next_ack);
      if (doc.close_on_dropped_ack !== undefined) state.faults.closeOnDroppedAck = Boolean(doc.close_on_dropped_ack);
      if (doc.retry_after_close !== undefined) state.faults.retryAfterClose = Boolean(doc.retry_after_close);
      if (doc.drop_next_got !== undefined) state.faults.dropNextGot = Number(doc.drop_next_got);
      if (doc.drop_got !== undefined) {
        if (typeof doc.drop_got === "boolean") state.faults.dropGot = doc.drop_got;
        else state.faults.dropNextGot = Number(doc.drop_got);
      }
      if (doc.create_status !== undefined) {
        state.faults.createStatuses = normalizeStatusQueue(
          doc.create_status,
          doc.create_count ?? doc.count,
          doc.create_retry_after ?? doc.retry_after,
          doc.create_error ?? doc.error,
        );
      }
      if (doc.socket_status !== undefined) {
        state.faults.socketStatuses = normalizeStatusQueue(
          doc.socket_status,
          doc.socket_count ?? doc.count,
          doc.socket_retry_after ?? doc.retry_after,
          doc.socket_error ?? doc.error,
        );
      }
      if (doc.close_code !== undefined) {
        if (doc.close_code === null || doc.close_code === false || doc.close_code === 0) {
          state.faults.closeCodes = [];
        } else if (Array.isArray(doc.close_code)) {
          state.faults.closeCodes = doc.close_code.map(Number);
        } else {
          const count = Math.max(1, Number(doc.close_count ?? doc.count ?? 1));
          state.faults.closeCodes = Array.from({ length: count }, () => Number(doc.close_code));
        }
      }
      if (doc.hold_out !== undefined) state.faults.holdOut = Boolean(doc.hold_out);
      if (doc.hold_linked !== undefined) state.faults.holdLinked = Boolean(doc.hold_linked);
      if (doc.drop_next_off !== undefined) {
        state.faults.dropNextOff = typeof doc.drop_next_off === "boolean"
          ? (doc.drop_next_off ? 1 : 0)
          : Number(doc.drop_next_off);
      }
      if (doc.drop_next_off_done !== undefined) {
        state.faults.dropNextOffDone = typeof doc.drop_next_off_done === "boolean"
          ? (doc.drop_next_off_done ? 1 : 0)
          : Number(doc.drop_next_off_done);
      }
      return reply(res, 200, { ok: true, faults: state.faults });
    }

    if (req.method === "POST" && path === "/_stub/close") {
      const targets = doc.box ? [state.boxes.get(doc.box)].filter(Boolean) : [...state.boxes.values()];
      for (const b of targets) {
        if (b.ws) {
          if (doc.retry_now) sendJson(b, { t: "retry", after: 0 });
          b.ws.close(doc.code ?? 1000);
        }
      }
      return reply(res, 200, { ok: true });
    }

    if (req.method === "POST" && path === "/_stub/left") {
      const boxState = state.boxes.get(doc.box);
      if (!boxState) return reply(res, 404, { ok: false, error: "no_box" });
      const ls = boxState.links.get(doc.link);
      if (ls) {
        ref.serverLeaves(ls.srv, nowSec());
        ls.copies.clear();
      }
      state.lefts.push({ box: boxState.box, link: doc.link });
      if (doc.deliver !== false) sendJson(boxState, { t: "left", link: doc.link });
      return reply(res, 200, { ok: true });
    }

    if (req.method === "POST" && path === "/_stub/reset") {
      reset();
      return reply(res, 200, { ok: true });
    }

    return reply(res, 404, { ok: false, error: "not_found" });
  }

  function refuseUpgrade(socket, status, retryAfter = null) {
    state.refusedUpgrades += 1;
    state.refusedUpgradeStatuses.push(status);
    const reason = http.STATUS_CODES[status] ?? "Error";
    const retryLine = retryAfter !== null && retryAfter !== undefined ? `Retry-After: ${retryAfter}\r\n` : "";
    socket.write(`HTTP/1.1 ${status} ${reason}\r\n${retryLine}Content-Length: 0\r\nConnection: close\r\n\r\n`);
    socket.destroy();
  }

  function upgradeHandler(req, socket) {
    const path = (req.url ?? "/").split("?")[0];
    if (req.headers.authorization) state.requestsWithCredentials += 1;
    if (path !== "/v1/socket") return refuseUpgrade(socket, 404);
    if (state.faults.socketStatuses.length > 0) {
      const fault = state.faults.socketStatuses.shift();
      return refuseUpgrade(socket, fault.status, fault.retryAfter);
    }
    const auth = req.headers.authorization ?? "";
    const m = /^Herald (\S+) (\S+)$/.exec(auth);
    if (!m) return refuseUpgrade(socket, 401);
    const [, box, boxKey] = m;
    const boxState = state.boxes.get(box);
    if (!boxState) return refuseUpgrade(socket, 404);
    let keyHash;
    try { keyHash = ref.hashOf(boxKey); } catch { keyHash = ""; }
    if (keyHash !== boxState.boxKeyHash) return refuseUpgrade(socket, 401);
    const wsKey = req.headers["sec-websocket-key"];
    if (!wsKey) return refuseUpgrade(socket, 400);
    const accept = createHash("sha1").update(wsKey + WS_GUID).digest("base64");
    socket.write(
      `HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: ${accept}\r\n\r\n`,
    );
    if (boxState.ws) boxState.ws.close(4000);
    state.connects += 1;
    const peer = new WsPeer(
      socket,
      (text) => handleTvFrame(boxState, text),
      () => { if (boxState.ws === peer) boxState.ws = null; },
      () => countFrame("ping"),
    );
    if (state.faults.closeCodes.length > 0) {
      const closeCode = state.faults.closeCodes.shift();
      peer.close(closeCode);
      return;
    }
    boxState.ws = peer;
    deliverOnConnect(boxState);
  }

  if (tlsEnabled) {
    server = https.createServer(
      { key: tlsMaterial.serverKey, cert: `${tlsMaterial.serverCert}\n${tlsMaterial.rootCert}` },
      requestHandler,
    );
    wrongServer = https.createServer(
      { key: tlsMaterial.wrongKey, cert: `${tlsMaterial.wrongCert}\n${tlsMaterial.wrongRootCert}` },
      requestHandler,
    );
    server.on("tlsClientError", () => { state.tlsErrors += 1; });
    wrongServer.on("connection", () => { state.wrongTlsConnections += 1; });
    wrongServer.on("tlsClientError", () => { state.tlsErrors += 1; });
    wrongServer.on("upgrade", upgradeHandler);
  } else {
    server = http.createServer(requestHandler);
  }
  server.on("upgrade", upgradeHandler);

  function setWrongUrl(url) {
    wrongUrl = url;
  }

  return { server, wrongServer, tlsMaterial, reset, setWrongUrl };
}

if (import.meta.url === `file://${process.argv[1]}`) {
  const opts = parseArgs(process.argv.slice(2));
  const { server, wrongServer, tlsMaterial, setWrongUrl } = createStubRelay({
    tls: opts.tls,
    host: opts.host,
    extraSans: opts.tlsSans,
  });
  let ownedTlsDir = null;
  if (opts.tls) {
    const outDir = opts.tlsOut ?? mkdtempSync(join(tmpdir(), "herald-stub-certs-"));
    if (!opts.tlsOut) ownedTlsDir = outDir;
    mkdirSync(outDir, { recursive: true });
    writeFileSync(join(outDir, "ca.pem"), tlsMaterial.rootCert);
    writeFileSync(join(outDir, "server.pem"), tlsMaterial.serverCert);
    writeFileSync(join(outDir, "wrong-ca.pem"), tlsMaterial.wrongRootCert);
    writeFileSync(join(outDir, "wrong-server.pem"), tlsMaterial.wrongCert);
    server.listen(opts.port, opts.host, () => {
      const addr = server.address();
      wrongServer.listen(opts.tlsWrongPort, opts.host, () => {
        const wAddr = wrongServer.address();
        const wUrl = `https://${opts.host}:${wAddr.port}`;
        setWrongUrl(wUrl);
        console.log(`READY https://${opts.host}:${addr.port}`);
        console.log(`TLS_ROOT ${join(outDir, "ca.pem")}`);
        console.log(`TLS_WRONG ${wUrl}`);
      });
    });
  } else if (opts.socket) {
    try { unlinkSync(opts.socket); } catch { /* ignore */ }
    server.listen(opts.socket, () => {
      try { chmodSync(opts.socket, 0o666); } catch { /* ignore */ }
      console.log(`READY unix://${opts.socket}`);
    });
  } else {
    server.listen(opts.port, opts.host, () => {
      const addr = server.address();
      console.log(`READY http://${opts.host}:${addr.port}`);
    });
  }
  const stop = () => {
    const finish = () => {
      if (ownedTlsDir) {
        try { rmSync(ownedTlsDir, { recursive: true, force: true }); } catch { /* ignore */ }
      }
      process.exit(0);
    };
    if (wrongServer) wrongServer.close(() => server.close(finish));
    else server.close(finish);
  };
  process.on("SIGTERM", stop);
  process.on("SIGINT", stop);
}
