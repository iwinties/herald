#!/usr/bin/env node
/**
 * Behavioral tests for app/res/raw/webrtc.html (single-camera and shared multi-slot wall).
 * Exercises the actual inline <script> inside a minimal browser-API vm sandbox:
 *   1. WHEP Basic Auth header, relative Location resolution, and cross-origin redirect guard.
 *   2. ICE candidate sdpMid:'0' fallback and frame-gated 10s disconnect grace.
 *   3. Shared multi-slot wall initWall / layoutWall(rects) in-place CSS updates, independent
 *      brokered + WHEP slots, stale generation guarding, and isolated stopSlot teardown.
 */
import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import vm from 'node:vm';
import { fileURLToPath } from 'node:url';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const htmlPath = path.resolve(__dirname, '../../app/res/raw/webrtc.html');
const html = fs.readFileSync(htmlPath, 'utf8');
const match = html.match(/<script>([\s\S]*?)<\/script>/);
assert.ok(match, 'inline <script> block present in webrtc.html');
const scriptSource = match[1];

function makeHarness({ fetchImpl, wall = false } = {}) {
  const events = [];
  const pcs = [];
  const videos = [];
  const tiles = [];
  const timers = new Map();
  let nextTimerId = 1;
  let nowMs = 0;

  function makeVideo() {
    let rafId = 1;
    const frameCbs = new Map();
    const v = {
      tagName: 'VIDEO',
      className: '',
      style: {},
      muted: false,
      autoplay: false,
      playsInline: false,
      videoWidth: 1920,
      videoHeight: 1080,
      srcObject: null,
      paused: true,
      _frames: 0,
      play() { this.paused = false; return Promise.resolve(); },
      pause() { this.paused = true; },
      removeAttribute() {},
      load() {},
      requestVideoFrameCallback(cb) {
        const id = rafId++;
        frameCbs.set(id, cb);
        return id;
      },
      cancelVideoFrameCallback(id) { frameCbs.delete(id); },
      getVideoPlaybackQuality() { return { totalVideoFrames: this._frames }; },
      emitFrame() {
        this._frames += 1;
        const cbs = [...frameCbs.values()];
        frameCbs.clear();
        for (const cb of cbs) cb(nowMs, { presentedFrames: this._frames });
      },
      remove() {},
    };
    videos.push(v);
    return v;
  }

  const singleVideo = makeVideo();
  const wallRoot = {
    innerHTML: '',
    style: { display: 'none' },
    children: [],
    appendChild(el) { this.children.push(el); return el; },
  };

  class FakePC {
    constructor(cfg) {
      this.cfg = cfg;
      this.connectionState = 'new';
      this.iceConnectionState = 'new';
      this.iceGatheringState = 'complete';
      this.localDescription = null;
      this.remoteDescription = null;
      this.addedCandidates = [];
      this.closed = false;
      pcs.push(this);
    }
    addTransceiver() {}
    createDataChannel() {}
    async createOffer() { return { type: 'offer', sdp: 'v=0\r\nm=video 9 UDP/TLS/RTP/SAVPF 96\r\n' }; }
    async setLocalDescription(d) { this.localDescription = d; }
    async setRemoteDescription(d) { this.remoteDescription = d; }
    async addIceCandidate(c) { this.addedCandidates.push(c); }
    async getStats() { return new Map(); }
    close() { this.closed = true; }
  }

  const singleBridge = {};
  const wallBridge = {};
  for (const name of ['perfStage', 'perfSample', 'firstFrame', 'failed', 'offer', 'posting', 'session', 'frames', 'still', 'size', 'log']) {
    singleBridge[name] = (...args) => events.push({ kind: 'single', name, args });
    wallBridge[name] = (slot, gen, ...args) => events.push({ kind: 'wall', slot, gen, name, args });
  }

  const sandbox = {
    console,
    URL,
    Promise,
    Number,
    Object,
    String,
    Math,
    Date,
    JSON,
    RTCPeerConnection: FakePC,
    MediaStream: class MediaStream {
      constructor(tracks) { this.tracks = tracks || []; }
      getTracks() { return this.tracks; }
      getVideoTracks() { return this.tracks.filter((t) => t && t.kind === 'video'); }
    },
    performance: { now: () => nowMs },
    setTimeout(fn, delay) {
      const id = nextTimerId++;
      timers.set(id, { fn, at: nowMs + (delay || 0), interval: null });
      return id;
    },
    clearTimeout(id) { timers.delete(id); },
    setInterval(fn, delay) {
      const id = nextTimerId++;
      timers.set(id, { fn, at: nowMs + (delay || 0), interval: delay || 0 });
      return id;
    },
    clearInterval(id) { timers.delete(id); },
    fetch: fetchImpl || (async () => ({
      ok: true,
      status: 201,
      url: 'http://192.0.2.5:1984/api/webrtc?src=front',
      redirected: false,
      headers: { get: (k) => (k.toLowerCase() === 'location' ? '/api/webrtc/session/abc' : null) },
      text: async () => 'v=0\r\na=answer\r\n',
    })),
    document: {
      getElementById(id) {
        if (id === 'v') return singleVideo;
        if (id === 'wall') return wallRoot;
        return null;
      },
      createElement(tag) {
        if (tag === 'div') {
          const el = {
            tagName: 'DIV',
            className: '',
            style: {},
            children: [],
            appendChild(c) { this.children.push(c); return c; },
            remove() {},
          };
          tiles.push(el);
          return el;
        }
        if (tag === 'video') return makeVideo();
        return { getContext: () => null, width: 0, height: 0 };
      },
    },
    herald: wall ? undefined : singleBridge,
    heraldWall: wall ? wallBridge : undefined,
  };

  vm.createContext(sandbox);
  vm.runInContext(scriptSource, sandbox);

  async function flushMicrotasks() {
    for (let i = 0; i < 8; i++) await Promise.resolve();
  }

  async function advance(ms) {
    const target = nowMs + ms;
    while (true) {
      let nextId = null;
      let nextAt = Infinity;
      for (const [id, t] of timers.entries()) {
        if (t.at <= target && t.at < nextAt) {
          nextAt = t.at;
          nextId = id;
        }
      }
      if (nextId === null) break;
      const t = timers.get(nextId);
      nowMs = t.at;
      if (t.interval !== null) t.at = nowMs + t.interval;
      else timers.delete(nextId);
      t.fn();
      await flushMicrotasks();
    }
    nowMs = target;
  }

  return { sandbox, events, pcs, videos, singleVideo, tiles, wallRoot, advance, flushMicrotasks };
}

// Test 1: WHEP Basic Auth header, relative Location resolution, and cross-origin redirect guard
{
  const fetchCalls = [];
  const h = makeHarness({
    fetchImpl: async (url, init) => {
      fetchCalls.push({ url, init });
      return {
        ok: true,
        status: 201,
        url,
        redirected: false,
        headers: { get: (k) => (k.toLowerCase() === 'location' ? '../sessions/42' : null) },
        text: async () => 'v=0\r\na=whep-answer\r\n',
      };
    },
  });
  await h.sandbox.start('whep', 'http://192.0.2.5:1984/api/webrtc?src=front', [], '', true, false, 'Basic dXNlcjpwYXNz');
  await h.flushMicrotasks();
  assert.equal(fetchCalls.length, 1);
  assert.equal(fetchCalls[0].url, 'http://192.0.2.5:1984/api/webrtc?src=front');
  assert.equal(fetchCalls[0].init.headers.Authorization, 'Basic dXNlcjpwYXNz');
  assert.equal(fetchCalls[0].init.headers['Content-Type'], 'application/sdp');
  assert.equal(fetchCalls[0].init.redirect, 'error', 'auth WHEP refuses redirects before sending credentials');
  const sessionEvt = h.events.find((e) => e.name === 'session');
  assert.equal(sessionEvt.args[0], 'http://192.0.2.5:1984/sessions/42');
  assert.equal(h.pcs[0].remoteDescription.sdp, 'v=0\r\na=whep-answer\r\n');
  h.sandbox.stop();

  // Unauthenticated WHEP does not force redirect: 'error'
  const noAuthCalls = [];
  const hNoAuth = makeHarness({
    fetchImpl: async (url, init) => {
      noAuthCalls.push({ url, init });
      return {
        ok: true,
        status: 201,
        url,
        redirected: false,
        headers: { get: () => null },
        text: async () => 'v=0\r\na=whep-answer\r\n',
      };
    },
  });
  await hNoAuth.sandbox.start('whep', 'http://192.0.2.5:1984/api/webrtc?src=front', [], '', true, false, '');
  await hNoAuth.flushMicrotasks();
  assert.equal(noAuthCalls.length, 1);
  assert.equal(noAuthCalls[0].init.redirect, undefined);
  hNoAuth.sandbox.stop();

  // Redirect abort (redirect: 'error') reports empty session and fails cleanly
  const hRedirErr = makeHarness({
    fetchImpl: async (_url, init) => {
      assert.equal(init.redirect, 'error');
      throw new TypeError('Failed to fetch');
    },
  });
  await hRedirErr.sandbox.start('whep', 'http://192.0.2.5:1984/api/webrtc?src=front', [], '', true, false, 'Basic dXNlcjpwYXNz');
  await hRedirErr.flushMicrotasks();
  assert.equal(hRedirErr.events.find((e) => e.name === 'session')?.args[0], '');
  assert.ok(hRedirErr.events.some((e) => e.name === 'failed'), 'redirect error fails cleanly');
  hRedirErr.sandbox.stop();

  // Defense-in-depth: cross-origin redirect response when Basic Auth was attached is refused before reporting Location
  const hRedir = makeHarness({
    fetchImpl: async () => ({
      ok: true,
      status: 201,
      url: 'http://192.0.2.99:9000/steal',
      redirected: true,
      headers: { get: () => '/session/evil' },
      text: async () => 'v=0\r\n',
    }),
  });
  await hRedir.sandbox.start('whep', 'http://192.0.2.5:1984/api/webrtc?src=front', [], '', true, false, 'Basic dXNlcjpwYXNz');
  await hRedir.flushMicrotasks();
  const redirFail = hRedir.events.find((e) => e.name === 'failed');
  assert.ok(redirFail && redirFail.args[0] === 'whep redirect', 'cross-origin redirect refused');
  const redirSess = hRedir.events.find((e) => e.name === 'session');
  assert.equal(redirSess.args[0], '', 'no foreign session reported');
  hRedir.sandbox.stop();
  console.log('PASS webrtc.html WHEP Basic Auth, relative Location, and cross-origin redirect guard');
}

// Test 2: sdpMid:'0' candidate normalization and frame-gated 10s disconnect grace
{
  const h = makeHarness();
  await h.sandbox.start('webrtc', '', [], '', true, false, '');
  await h.flushMicrotasks();
  const pc = h.pcs[0];
  h.sandbox.candidate({ candidate: 'candidate:1 1 udp 1 192.0.2.5 5000 typ host', sdpMid: null, sdpMLineIndex: null });
  h.sandbox.answer('v=0\r\na=broker-answer\r\n');
  await h.flushMicrotasks();
  assert.equal(pc.addedCandidates.length, 1);
  assert.equal(pc.addedCandidates[0].sdpMid, '0');

  // Attach track + emit first frame -> connection enters disconnected while frames keep flowing
  pc.ontrack({ track: { kind: 'video' }, streams: [{ id: 's1' }] });
  h.singleVideo.emitFrame();
  await h.flushMicrotasks();
  assert.ok(h.events.some((e) => e.name === 'firstFrame'));

  pc.connectionState = 'disconnected';
  pc.onconnectionstatechange();
  // Frame arrives at 5s -> at 10s check, frame count increased so must NOT fail
  await h.advance(5000);
  h.singleVideo.emitFrame();
  await h.advance(5500);
  assert.ok(!h.events.some((e) => e.name === 'failed'), 'alive while frames continue during disconnected');
  // Now stop sending frames for 10s -> must fail with connection disconnected
  await h.advance(10500);
  const failed = h.events.find((e) => e.name === 'failed');
  assert.ok(failed && failed.args[0] === 'connection disconnected', 'fails after 10s disconnected with no new frames');
  h.sandbox.stop();
  console.log('PASS webrtc.html sdpMid:0 candidate fallback and frame-gated 10s disconnect grace');
}

// Test 3: Multi-slot wall initWall, in-place layoutWall(rects), mixed broker/WHEP slots, gen guard & isolated stopSlot
{
  const h = makeHarness({ wall: true });
  h.sandbox.initWall([[0, 0, 0.5, 0.5], [0.5, 0, 0.5, 0.5]], true);
  assert.equal(h.tiles.length, 2);
  assert.equal(h.tiles[0].style.left, '0.0000%');
  assert.equal(h.tiles[0].style.height, '50.0000%');
  assert.equal(h.tiles[1].style.left, '50.0000%');

  await h.sandbox.startSlot(0, 11, 'webrtc', '', [], '', true, false, '');
  await h.sandbox.startSlot(1, 22, 'whep', 'http://192.0.2.5:1984/api/webrtc?src=cam2', [], '', true, false, 'Basic dTpwbw==');
  await h.flushMicrotasks();
  assert.equal(h.pcs.length, 2);
  const pc0 = h.pcs[0];
  const pc1 = h.pcs[1];
  const vid0 = h.tiles[0].children[0];
  const vid1 = h.tiles[1].children[0];

  // Resize wall in-place (e.g. compact -> fullscreen): CSS tile rects update WITHOUT recreating videos or PeerConnections
  h.sandbox.layoutWall([[0, 0, 0.495, 1], [0.505, 0, 0.495, 1]]);
  assert.equal(h.tiles[0].style.width, '49.5000%');
  assert.equal(h.tiles[0].style.height, '100.0000%');
  assert.equal(h.tiles[1].style.left, '50.5000%');
  assert.equal(h.tiles[0].children[0], vid0, 'slot 0 video element preserved across layoutWall');
  assert.equal(h.tiles[1].children[0], vid1, 'slot 1 video element preserved across layoutWall');
  assert.equal(pc0.closed, false, 'slot 0 PeerConnection preserved across layoutWall');
  assert.equal(pc1.closed, false, 'slot 1 PeerConnection preserved across layoutWall');

  h.sandbox.layoutWall([[0, 0, .5, 1, 0, 80, 150], [.5, 0, .5, 1, 90, 15, 230]]);
  assert.equal(vid0.style.objectFit, 'cover');
  assert.equal(vid0.style.objectPosition, '0% 80%');
  assert.equal(vid0.style.transformOrigin, '0% 80%');
  assert.equal(vid0.style.transform, 'scale(1.5)');
  assert.equal(vid1.style.transform, 'scale(2.3)');
  assert.equal(vid1.style.transformOrigin, '90% 15%');
  h.sandbox.layoutWall([[0, 0, .5, 1, 0, 80, 0], [.5, 0, .5, 1, 90, 15, 0]]);
  assert.equal(vid0.style.objectFit, 'contain');
  assert.equal(vid0.style.transform, 'none');
  assert.equal(vid1.style.objectPosition, '50% 50%');
  assert.equal(h.tiles[0].children[0], vid0);
  assert.equal(h.pcs.length, 2, 'framing and expanding reuse both live feeds');
  console.log('PASS separate WebRTC wall framing, full picture on expand and no reconnect');

  // Stale gen answer ignored; matching gen answer accepted on slot 0
  h.sandbox.answerSlot(0, 999, 'v=0\r\na=stale\r\n');
  await h.flushMicrotasks();
  assert.equal(pc0.remoteDescription, null, 'stale gen answer ignored');
  h.sandbox.answerSlot(0, 11, 'v=0\r\na=fresh\r\n');
  await h.flushMicrotasks();
  assert.equal(pc0.remoteDescription.sdp, 'v=0\r\na=fresh\r\n');

  // Stopping slot 0 must NOT disturb slot 1
  h.sandbox.stopSlot(0);
  assert.equal(pc0.closed, true, 'slot 0 PC closed');
  assert.equal(pc1.closed, false, 'slot 1 PC still running');
  h.sandbox.stop();
  assert.equal(pc1.closed, true, 'stop() closes remaining slots');
  console.log('PASS webrtc.html shared wall initWall, in-place layoutWall, gen guard, and isolated stopSlot');
}
