#!/usr/bin/env node
// Local stub relay for Herald Anywhere TV and phone tests (including emulator scene E35).
// Uses only Node built-ins and tests/fixtures/away_reference.mjs.
//
// Usage:
//   node tests/away/stub_relay.mjs [--host 127.0.0.1] [--port 0]
//   node tests/away/stub_relay.mjs --socket /path/to/relay.sock
import http from "node:http";
import { createHash, createHmac, randomBytes } from "node:crypto";
import { chmodSync, unlinkSync } from "node:fs";
import * as ref from "../fixtures/away_reference.mjs";

const WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11";
const TAG_SECRET = "herald-stub-relay-box-tag-secret";

function parseArgs(argv) {
  const opts = { host: "127.0.0.1", port: 0, socket: null };
  for (let i = 0; i < argv.length; i++) {
    const a = argv[i];
    if (a === "--host" && i + 1 < argv.length) opts.host = argv[++i];
    else if (a === "--port" && i + 1 < argv.length) opts.port = Number(argv[++i]);
    else if (a === "--socket" && i + 1 < argv.length) opts.socket = argv[++i];
  }
  return opts;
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
  constructor(socket, onText, onClose) {
    this.socket = socket;
    this.onText = onText;
    this.onClose = onClose;
    this.buf = Buffer.alloc(0);
    this.frag = null;
    this.closed = false;
    socket.on("data", (chunk) => this.#onData(chunk));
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

  #finish() {
    if (this.closed) return;
    this.closed = true;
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

export function createStubRelay() {
  let state;
  function reset() {
    if (state) {
      for (const b of state.boxes.values()) {
        if (b.ws) b.ws.close(1000);
      }
    }
    state = {
      boxes: new Map(), // box -> boxState
      genCounter: 0,
      connects: 0,
      acks: [],
      droppedAcks: [],
      outs: [],
      unlinks: [],
      lefts: [],
      offs: 0,
      replayOnConnect: [], // { box, link, id, sealed } replayed on next TV reconnect after a dropped ack
      faults: { dropNextAck: 0, closeOnDroppedAck: false, dropNextGot: 0, retryAfterClose: false },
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

  function deliverOnConnect(boxState) {
    const now = nowSec();
    if (boxState.plan) {
      if (boxState.planEnded) {
        sendJson(boxState, { t: "ended", sub: boxState.plan.sub, iat: boxState.plan.iat });
      } else {
        sendJson(boxState, { t: "plan", sub: boxState.plan.sub, iat: boxState.plan.iat, through: boxState.plan.end, paid: boxState.paidThrough });
      }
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

  function handleTvFrame(boxState, text) {
    let f;
    try { f = JSON.parse(text); } catch { return; }
    const now = nowSec();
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
      if (!boxState.links.has(f.link)) {
        boxState.links.set(f.link, makeLinkState(f.link, f.secret_hash));
      }
      sendJson(boxState, { t: "linked", link: f.link });
    } else if (f.t === "unlink") {
      boxState.links.delete(f.link);
      state.unlinks.push({ box: boxState.box, link: f.link, at: now });
      sendJson(boxState, { t: "unlinked", link: f.link });
    } else if (f.t === "off") {
      state.offs += 1;
      sendJson(boxState, { t: "off_done" });
      if (boxState.ws) boxState.ws.close(1000);
      state.boxes.delete(boxState.box);
    } else if (f.t === "ack") {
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
    } else if (f.t === "out") {
      state.outs.push({ box: boxState.box, ...f, at: now });
      const ls = boxState.links.get(f.link);
      if (ls) {
        ref.serverOut(ls.srv, { t: "out", seq: f.seq, ref: f.ref, push: Boolean(f.push), sealed: f.sealed }, now);
        ls.copies.delete(f.ref);
      }
      if (state.faults.dropNextGot > 0) {
        state.faults.dropNextGot -= 1;
        return;
      }
      sendJson(boxState, { t: "got", link: f.link, seq: f.seq });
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

  function reply(res, status, body) {
    const raw = JSON.stringify(body);
    res.writeHead(status, { "Content-Type": "application/json", "Content-Length": Buffer.byteLength(raw) });
    res.end(raw);
  }

  const server = http.createServer(async (req, res) => {
    const path = (req.url ?? "/").split("?")[0];
    let doc;
    try {
      doc = req.method === "GET" ? {} : await readBody(req);
    } catch {
      return reply(res, 400, { ok: false, error: "bad_request" });
    }

    if (req.method === "POST" && path === "/v1/box/create") {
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
        tv_online: boxes.some((b) => b.tv_online),
        connects: state.connects,
        acks: state.acks,
        dropped_acks: state.droppedAcks,
        outs: state.outs,
        unlinks: state.unlinks,
        lefts: state.lefts,
        offs: state.offs,
      });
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
      sendJson(boxState, { t: "left", link: doc.link });
      return reply(res, 200, { ok: true });
    }

    if (req.method === "POST" && path === "/_stub/reset") {
      reset();
      return reply(res, 200, { ok: true });
    }

    return reply(res, 404, { ok: false, error: "not_found" });
  });

  server.on("upgrade", (req, socket) => {
    const path = (req.url ?? "/").split("?")[0];
    if (path !== "/v1/socket") {
      socket.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n");
      socket.destroy();
      return;
    }
    const auth = req.headers.authorization ?? "";
    const m = /^Herald (\S+) (\S+)$/.exec(auth);
    if (!m) {
      socket.write("HTTP/1.1 401 Unauthorized\r\nContent-Length: 0\r\nConnection: close\r\n\r\n");
      socket.destroy();
      return;
    }
    const [, box, boxKey] = m;
    const boxState = state.boxes.get(box);
    if (!boxState) {
      socket.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n");
      socket.destroy();
      return;
    }
    let keyHash;
    try { keyHash = ref.hashOf(boxKey); } catch { keyHash = ""; }
    if (keyHash !== boxState.boxKeyHash) {
      socket.write("HTTP/1.1 401 Unauthorized\r\nContent-Length: 0\r\nConnection: close\r\n\r\n");
      socket.destroy();
      return;
    }
    const wsKey = req.headers["sec-websocket-key"];
    if (!wsKey) {
      socket.write("HTTP/1.1 400 Bad Request\r\nContent-Length: 0\r\nConnection: close\r\n\r\n");
      socket.destroy();
      return;
    }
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
    );
    boxState.ws = peer;
    deliverOnConnect(boxState);
  });

  return { server, reset };
}

if (import.meta.url === `file://${process.argv[1]}`) {
  const opts = parseArgs(process.argv.slice(2));
  const { server } = createStubRelay();
  if (opts.socket) {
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
  const stop = () => server.close(() => process.exit(0));
  process.on("SIGTERM", stop);
  process.on("SIGINT", stop);
}
