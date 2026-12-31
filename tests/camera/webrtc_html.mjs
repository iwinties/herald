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

function makeHarness({ fetchImpl, wall = false, videoOpts = {}, pcOpts = {} } = {}) {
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
    const listeners = new Map();
    const v = {
      tagName: 'VIDEO',
      className: '',
      style: {},
      muted: false,
      autoplay: false,
      playsInline: false,
      videoWidth: videoOpts.videoWidth !== undefined ? videoOpts.videoWidth : 1920,
      videoHeight: videoOpts.videoHeight !== undefined ? videoOpts.videoHeight : 1080,
      srcObject: null,
      paused: true,
      error: null,
      _frames: videoOpts.initialFrames || 0,
      _dropped: videoOpts.initialDropped || 0,
      play() {
        if (typeof videoOpts.play === 'function') return videoOpts.play(this);
        this.paused = false;
        return Promise.resolve();
      },
      pause() { this.paused = true; },
      removeAttribute() {},
      load() {},
      addEventListener(ev, fn) {
        if (!listeners.has(ev)) listeners.set(ev, new Set());
        listeners.get(ev).add(fn);
      },
      removeEventListener(ev, fn) {
        if (listeners.has(ev)) listeners.get(ev).delete(fn);
      },
      dispatchEvent(ev) {
        const type = typeof ev === 'string' ? ev : ev.type;
        if (type === 'playing' && typeof this.onplaying === 'function') this.onplaying();
        if (type === 'error' && typeof this.onerror === 'function') this.onerror();
        const set = listeners.get(type);
        if (set) {
          for (const fn of [...set]) fn(typeof ev === 'string' ? { type: ev } : ev);
        }
      },
      emitFrame() {
        this._frames += 1;
        const cbs = [...frameCbs.values()];
        frameCbs.clear();
        for (const cb of cbs) cb(nowMs, { presentedFrames: this._frames });
      },
      remove() {},
    };
    if (videoOpts.withRvfc !== false) {
      v.requestVideoFrameCallback = function (cb) {
        const id = rafId++;
        if (!videoOpts.silentRvfc) frameCbs.set(id, cb);
        return id;
      };
      v.cancelVideoFrameCallback = function (id) { frameCbs.delete(id); };
    }
    if (videoOpts.withPlaybackQuality !== false) {
      v.getVideoPlaybackQuality = function () {
        if (videoOpts.includeDropped) {
          return { totalVideoFrames: this._frames, droppedVideoFrames: this._dropped };
        }
        return { totalVideoFrames: this._frames };
      };
    }
    if (videoOpts.withWebkitDecoded) {
      v.webkitDecodedFrameCount = videoOpts.initialWebkitDecoded || 0;
      v.webkitDroppedFrameCount = videoOpts.initialWebkitDropped || 0;
    }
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
      this.getStatsCalls = 0;
      pcs.push(this);
    }
    addTransceiver() {}
    createDataChannel() {}
    async createOffer() { return { type: 'offer', sdp: 'v=0\r\nm=video 9 UDP/TLS/RTP/SAVPF 96\r\n' }; }
    async setLocalDescription(d) { this.localDescription = d; }
    async setRemoteDescription(d) { this.remoteDescription = d; }
    async addIceCandidate(c) { this.addedCandidates.push(c); }
    async getStats() {
      this.getStatsCalls += 1;
      if (typeof pcOpts.getStats === 'function') return pcOpts.getStats(this);
      return new Map();
    }
    close() { this.closed = true; }
  }
  if (pcOpts.withoutGetStats) {
    FakePC.prototype.getStats = undefined;
  }

  const singleBridge = {};
  const wallBridge = {};
  for (const name of ['perfStage', 'perfSample', 'firstFrame', 'failed', 'offer', 'posting', 'session', 'frames', 'still', 'size', 'log', 'audible']) {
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
    Map,
    Set,
    Array,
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
      addEventListener() {},
      removeEventListener() {},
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

  return { sandbox, events, pcs, videos, singleVideo, tiles, wallRoot, timers, advance, flushMicrotasks };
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

// Test 4: webOS opt-in probeFrames handles silent/absent rVFC with DOM counters & bounded getStats fallback,
// while preserving legacy Android/Tizen default behavior when opts is omitted.
{
  // 4a. Exposed but silent rVFC + getVideoPlaybackQuality advancing -> firstFrame & frames without getStats loop
  const hSilent = makeHarness({
    videoOpts: { withRvfc: true, silentRvfc: true, withPlaybackQuality: true, includeDropped: true },
  });
  await hSilent.sandbox.start('webrtc', '', [], '', true, false, '', { probeFrames: true });
  await hSilent.flushMicrotasks();
  const pcSilent = hSilent.pcs[0];
  pcSilent.ontrack({ track: { kind: 'video' } });
  await hSilent.flushMicrotasks();

  // Before any decoded frames -> firstFrame must NOT fire
  await hSilent.advance(300);
  assert.equal(hSilent.events.some((e) => e.name === 'firstFrame'), false, 'no firstFrame while decoded frames=0');

  // Playback quality advances (2 total, 0 dropped) -> firstFrame fires even though rVFC stayed silent!
  hSilent.singleVideo._frames = 2;
  await hSilent.advance(250);
  assert.equal(hSilent.events.filter((e) => e.name === 'firstFrame').length, 1, 'firstFrame fires from playback quality despite silent rVFC');
  const statsBeforeSteady = pcSilent.getStatsCalls;
  hSilent.singleVideo._frames = 5;
  await hSilent.advance(1000);
  hSilent.singleVideo._frames = 9;
  await hSilent.advance(1000);
  const frameVals = hSilent.events.filter((e) => e.name === 'frames').map((e) => e.args[0]);
  assert.ok(frameVals.includes(2) && frameVals.includes(5) && frameVals.includes(9), 'frames track real DOM progress');
  assert.equal(pcSilent.getStatsCalls, statsBeforeSteady, 'no extra getStats calls while DOM counters advance');
  hSilent.sandbox.stop();

  // 4b. Absent rVFC + reused webkitDecodedFrameCount baseline -> ignores pre-existing count, credits delta > 0
  const hWebkit = makeHarness({
    videoOpts: { withRvfc: false, withPlaybackQuality: false, withWebkitDecoded: true, initialWebkitDecoded: 10 },
  });
  await hWebkit.sandbox.start('webrtc', '', [], '', true, false, '', { probeFrames: true });
  await hWebkit.flushMicrotasks();
  hWebkit.pcs[0].ontrack({ track: { kind: 'video' } });
  hWebkit.singleVideo.dispatchEvent('playing');
  await hWebkit.advance(450);
  assert.equal(hWebkit.events.some((e) => e.name === 'firstFrame'), false, 'playing alone and static baseline must not credit firstFrame');
  hWebkit.singleVideo.webkitDecodedFrameCount = 12;
  await hWebkit.advance(250);
  assert.equal(hWebkit.events.filter((e) => e.name === 'firstFrame').length, 1, 'webkitDecodedFrameCount delta credits firstFrame');
  assert.ok(hWebkit.events.some((e) => e.name === 'frames' && e.args[0] === 2), 'reports delta above baseline');
  hWebkit.sandbox.stop();

  // 4c. Silent rVFC + absent DOM counters -> bounded getStats framesDecoded fallback (including hung getStats bound)
  let statsDecoded = 0;
  let hangNextStats = false;
  const hStats = makeHarness({
    videoOpts: { withRvfc: true, silentRvfc: true, withPlaybackQuality: false },
    pcOpts: {
      getStats() {
        if (hangNextStats) return new Promise(() => {});
        const m = new Map();
        m.set('c1', { id: 'c1', type: 'codec', mimeType: 'video/H264' });
        m.set('v1', {
          id: 'v1', type: 'inbound-rtp', kind: 'video', ssrc: 111, codecId: 'c1',
          packetsReceived: 40, framesReceived: 10, framesDecoded: statsDecoded, frameWidth: 1280, frameHeight: 720,
        });
        return Promise.resolve(m);
      },
    },
  });
  await hStats.sandbox.start('webrtc', '', [], '', true, false, '', { probeFrames: true });
  await hStats.flushMicrotasks();
  const pcStats = hStats.pcs[0];
  pcStats.ontrack({ track: { kind: 'video' } });
  await hStats.advance(1000);
  assert.equal(hStats.events.some((e) => e.name === 'firstFrame'), false, 'packets/framesReceived with framesDecoded=0 must not credit');
  assert.ok(pcStats.getStatsCalls <= 3, `getStats polling must be bounded (got ${pcStats.getStatsCalls})`);
  statsDecoded = 3;
  await hStats.advance(600);
  assert.equal(hStats.events.filter((e) => e.name === 'firstFrame').length, 1, 'getStats framesDecoded > 0 credits firstFrame');
  statsDecoded = 12;
  await hStats.advance(1100);
  assert.ok(hStats.events.some((e) => e.name === 'frames' && e.args[0] === 12), 'steady-state getStats fallback reports frame progress');
  // Verify hung getStats stays bounded (max 1 in-flight per 2s window, disables after 3 failures)
  const callsBeforeHang = pcStats.getStatsCalls;
  hangNextStats = true;
  await hStats.advance(12000);
  assert.ok(pcStats.getStatsCalls - callsBeforeHang <= 4, 'hung getStats must be bounded and disable after consecutive timeouts');
  hStats.sandbox.stop();

  // 4d. Default legacy mode (no opts -> Android/Tizen) preserves playing_estimate when rVFC is absent
  const hLegacy = makeHarness({ videoOpts: { withRvfc: false, withPlaybackQuality: false } });
  await hLegacy.sandbox.start('webrtc', '', [], '', true, true, '');
  await hLegacy.flushMicrotasks();
  hLegacy.pcs[0].ontrack({ track: { kind: 'video' } });
  hLegacy.singleVideo.dispatchEvent('playing');
  await hLegacy.flushMicrotasks();
  assert.ok(hLegacy.events.some((e) => e.name === 'perfStage' && e.args[0] === 'playing_estimate'));
  assert.equal(hLegacy.events.filter((e) => e.name === 'firstFrame').length, 1);
  hLegacy.sandbox.stop();
  console.log('PASS webrtc.html opt-in probeFrames (silent/absent rVFC, DOM counters, bounded getStats) & legacy Android/Tizen parity');
}

// Test 5: Connected with zero decoded frames (playing + packets + audio advancing) NEVER credits firstFrame
{
  let audioSamples = 16000;
  let packets = 50;
  const hZero = makeHarness({
    videoOpts: { withRvfc: true, silentRvfc: true, withPlaybackQuality: true, includeDropped: true },
    pcOpts: {
      getStats() {
        packets += 30;
        audioSamples += 16000;
        const m = new Map();
        m.set('v1', {
          id: 'v1', type: 'inbound-rtp', kind: 'video', ssrc: 1,
          packetsReceived: packets, bytesReceived: packets * 1200, framesReceived: 40, framesDecoded: 0,
        });
        m.set('a1', {
          id: 'a1', type: 'inbound-rtp', kind: 'audio', ssrc: 2,
          packetsReceived: packets, totalSamplesReceived: audioSamples,
        });
        return Promise.resolve(m);
      },
    },
  });
  await hZero.sandbox.start('webrtc', '', [], '', false, false, '', { probeFrames: true });
  await hZero.flushMicrotasks();
  const pcZero = hZero.pcs[0];
  pcZero.connectionState = 'connected';
  pcZero.onconnectionstatechange();
  pcZero.ontrack({ track: { kind: 'audio' } });
  pcZero.ontrack({ track: { kind: 'video' } });
  hZero.singleVideo.dispatchEvent('playing');
  await hZero.advance(5000);
  assert.ok(hZero.events.some((e) => e.name === 'audible'), 'audio progress still reported independently');
  assert.equal(hZero.events.some((e) => e.name === 'firstFrame'), false, 'connected + playing + packets + audio with 0 decoded frames must NOT fire firstFrame');
  assert.equal(hZero.events.some((e) => e.name === 'frames'), false, 'no frames emitted with 0 decoded frames');
  hZero.sandbox.stop();
  assert.equal(hZero.timers.size, 0, 'stop() cleans up all probe and audio timers');
  console.log('PASS webrtc.html connected with zero frames rejects playing, packets, and audio-only false positives');
}

// Test 6: Post-start freeze (frames 1..3 then freeze while packets/audio keep climbing) + disconnect grace
{
  let packets = 10;
  let audioSamples = 8000;
  const hFreeze = makeHarness({
    videoOpts: { withRvfc: true, silentRvfc: true, withPlaybackQuality: true, includeDropped: true },
    pcOpts: {
      getStats() {
        packets += 50;
        audioSamples += 16000;
        const m = new Map();
        m.set('v1', { id: 'v1', type: 'inbound-rtp', kind: 'video', ssrc: 1, packetsReceived: packets, framesDecoded: 3 });
        m.set('a1', { id: 'a1', type: 'inbound-rtp', kind: 'audio', ssrc: 2, totalSamplesReceived: audioSamples });
        return Promise.resolve(m);
      },
    },
  });
  await hFreeze.sandbox.start('webrtc', '', [], '', false, false, '', { probeFrames: true });
  await hFreeze.flushMicrotasks();
  const pcF = hFreeze.pcs[0];
  pcF.ontrack({ track: { kind: 'video' } });
  hFreeze.singleVideo._frames = 1;
  await hFreeze.advance(250);
  assert.equal(hFreeze.events.filter((e) => e.name === 'firstFrame').length, 1);
  hFreeze.singleVideo._frames = 3;
  await hFreeze.advance(1000);
  // Freeze at frame 3 while packets & audio continue
  const countBefore = hFreeze.events.filter((e) => e.name === 'frames').length;
  await hFreeze.advance(4000);
  const laterFrames = hFreeze.events.filter((e) => e.name === 'frames').slice(countBefore).map((e) => e.args[0]);
  assert.ok(laterFrames.length >= 3, 'periodic frame reports continue during freeze');
  assert.ok(laterFrames.every((n) => n === 3), 'reported frame count stays frozen at 3 despite audio/packet growth');

  // Disconnected state with frozen frames triggers failed('connection disconnected') after grace period
  pcF.connectionState = 'disconnected';
  pcF.onconnectionstatechange();
  await hFreeze.advance(10500);
  assert.ok(hFreeze.events.some((e) => e.name === 'failed' && e.args[0] === 'connection disconnected'));
  hFreeze.sandbox.stop();
  console.log('PASS webrtc.html post-start freeze halts frame advancement and honors disconnect grace');
}

// Test 7: Play promise rejections, superseded ontrack AbortError guard, and <video> decoder error
{
  // 7a. NotAllowedError -> failOnce('play_not_allowed')
  const hNotAllowed = makeHarness({
    videoOpts: {
      play() {
        const err = new Error('Autoplay blocked');
        err.name = 'NotAllowedError';
        return Promise.reject(err);
      },
    },
  });
  await hNotAllowed.sandbox.start('webrtc', '', [], '', true, false, '', { probeFrames: true });
  await hNotAllowed.flushMicrotasks();
  hNotAllowed.pcs[0].ontrack({ track: { kind: 'video' } });
  await hNotAllowed.flushMicrotasks();
  assert.deepEqual(
    hNotAllowed.events.filter((e) => e.name === 'failed').map((e) => e.args[0]),
    ['play_not_allowed']
  );
  hNotAllowed.sandbox.stop();

  // 7b. NotSupportedError -> failOnce('play_unsupported')
  const hNotSupp = makeHarness({
    videoOpts: {
      play() {
        const err = new Error('Codec unsupported');
        err.name = 'NotSupportedError';
        return Promise.reject(err);
      },
    },
  });
  await hNotSupp.sandbox.start('webrtc', '', [], '', true, false, '', { probeFrames: true });
  await hNotSupp.flushMicrotasks();
  hNotSupp.pcs[0].ontrack({ track: { kind: 'video' } });
  await hNotSupp.flushMicrotasks();
  assert.deepEqual(
    hNotSupp.events.filter((e) => e.name === 'failed').map((e) => e.args[0]),
    ['play_unsupported']
  );
  hNotSupp.sandbox.stop();

  // 7c. Superseded first ontrack AbortError must NOT fail healthy second track
  let rejectFirstPlay = null;
  let playCalls = 0;
  const hRace = makeHarness({
    videoOpts: {
      play(v) {
        playCalls += 1;
        if (playCalls === 1) {
          return new Promise((_, rej) => { rejectFirstPlay = rej; });
        }
        v.paused = false;
        return Promise.resolve();
      },
    },
  });
  await hRace.sandbox.start('webrtc', '', [], '', true, false, '', { probeFrames: true });
  await hRace.flushMicrotasks();
  hRace.pcs[0].ontrack({ track: { kind: 'audio' } });
  hRace.pcs[0].ontrack({ track: { kind: 'video' } });
  const abortErr = new Error('interrupted by new load');
  abortErr.name = 'AbortError';
  rejectFirstPlay(abortErr);
  await hRace.flushMicrotasks();
  assert.equal(hRace.events.some((e) => e.name === 'failed'), false, 'superseded ontrack AbortError must be ignored');
  hRace.singleVideo.emitFrame();
  await hRace.flushMicrotasks();
  assert.equal(hRace.events.filter((e) => e.name === 'firstFrame').length, 1);
  hRace.sandbox.stop();

  // 7d. <video> MEDIA_ERR_DECODE (code 3) -> failOnce('decode')
  const hDecode = makeHarness();
  await hDecode.sandbox.start('webrtc', '', [], '', true, false, '', { probeFrames: true });
  await hDecode.flushMicrotasks();
  hDecode.singleVideo.error = { code: 3 };
  hDecode.singleVideo.dispatchEvent('error');
  assert.deepEqual(
    hDecode.events.filter((e) => e.name === 'failed').map((e) => e.args[0]),
    ['decode']
  );
  hDecode.sandbox.stop();
  console.log('PASS webrtc.html play() rejection handling, superseded ontrack guard, and video decode errors');
}

// Test 8: WHEP non-OK Location ignored; late 201 Location after stop() still delivered for cleanup
{
  const hErr = makeHarness({
    fetchImpl: async (url) => ({
      ok: false,
      status: 500,
      url,
      redirected: false,
      headers: { get: () => '/sessions/should-not-report' },
      text: async () => 'server error',
    }),
  });
  await hErr.sandbox.start('whep', 'http://192.0.2.5:1984/api/webrtc?src=front', [], '', true, false, '', { probeFrames: true });
  await hErr.flushMicrotasks();
  assert.equal(hErr.events.find((e) => e.name === 'session')?.args[0], '', 'non-OK WHEP response must not report Location');
  assert.ok(hErr.events.some((e) => e.name === 'failed' && e.args[0] === 'whep 500'));
  hErr.sandbox.stop();

  let resolveLateFetch = null;
  const hLate = makeHarness({
    fetchImpl: () => new Promise((res) => { resolveLateFetch = res; }),
  });
  const startPromise = hLate.sandbox.start('whep', 'http://192.0.2.5:1984/api/webrtc?src=front', [], '', true, false, '', { probeFrames: true });
  await hLate.flushMicrotasks();
  assert.ok(hLate.events.some((e) => e.name === 'posting'));
  hLate.sandbox.stop();
  resolveLateFetch({
    ok: true,
    status: 201,
    url: 'http://192.0.2.5:1984/api/webrtc?src=front',
    redirected: false,
    headers: { get: (k) => (k.toLowerCase() === 'location' ? '/api/webrtc/session/late-99' : null) },
    text: async () => 'v=0\r\na=late\r\n',
  });
  await startPromise;
  await hLate.flushMicrotasks();
  assert.equal(
    hLate.events.find((e) => e.name === 'session')?.args[0],
    'http://192.0.2.5:1984/api/webrtc/session/late-99',
    'late 201 Location after stop() must still be reported for DELETE cleanup'
  );
  assert.equal(hLate.pcs[0].remoteDescription, null, 'stopped peer must not apply late SDP answer');
  console.log('PASS webrtc.html WHEP non-OK guard and late post-stop Location delivery');
}

// Test 9: Software video (opts.soft). The encoded frames go to the host page's player; the browser's own decoder and
// the <video> are not used.
{
  const H264 = { mimeType: 'video/H264', sdpFmtpLine: 'packetization-mode=1' };
  const VP8 = { mimeType: 'video/VP8' };

  function softHarness({ codecs = [VP8, H264, { mimeType: 'video/rtx' }], encoded = true, wall = false, videoOpts } = {}) {
    const h = makeHarness({ wall, videoOpts });
    h.preferences = [];
    h.offered = [];
    h.body = [];
    h.players = [];
    h.reads = [];
    h.cancelled = 0;
    h.written = 0;
    Object.assign(h.sandbox, { Uint8Array });
    h.sandbox.RTCPeerConnection.prototype.addTransceiver = (kind, init) => {
      h.offered.push(`${kind} ${init.direction}`);
      return { setCodecPreferences: (list) => h.preferences.push([kind, list]) };
    };
    h.sandbox.RTCRtpReceiver = class {};
    if (encoded) h.sandbox.RTCRtpReceiver.prototype.createEncodedStreams = () => {};
    h.sandbox.RTCRtpReceiver.getCapabilities = () => ({ codecs });
    h.sandbox.document.body = { appendChild(el) { h.body.push(el); } };
    const createElement = h.sandbox.document.createElement;
    h.sandbox.document.createElement = (tag) => (tag !== 'canvas' ? createElement(tag) : {
      tagName: 'CANVAS',
      remove() { h.body.splice(h.body.indexOf(this), 1); },
    });
    for (const target of [h.sandbox.herald, h.sandbox.heraldWall]) {
      if (target) target.softMode = (...args) => h.events.push({ name: 'softMode', args });
    }
    h.sandbox.heraldSoft = {
      createPlayer(opts) {
        const player = { opts, units: [], drawn: 0, closed: false, modes: [opts.mode] };
        h.players.push(player);
        return {
          push: (unit) => player.units.push(unit),
          setMode: (mode) => player.modes.push(mode),
          stats: () => ({ drawn: player.drawn }),
          close: () => { player.closed = true; },
        };
      },
    };
    h.track = (kind) => ({
      track: { kind },
      receiver: {
        getParameters: () => ({ codecs: [{ payloadType: 96, mimeType: 'video/H264' }, { payloadType: 97, mimeType: 'video/VP8' }] }),
        createEncodedStreams: () => ({
          readable: {
            getReader: () => ({
              read: () => new Promise((resolve, reject) => h.reads.push({ resolve, reject })),
              cancel: () => { h.cancelled += 1; return Promise.resolve(); },
            }),
          },
          get writable() { h.written += 1; return {}; },
        }),
      },
    });
    h.frame = async (fields) => {
      h.reads.shift().resolve({ done: false, value: Object.assign({ type: 'delta', timestamp: 0, data: new ArrayBuffer(4) }, fields) });
      await h.flushMicrotasks();
    };
    h.start = async (opts) => {
      await h.sandbox.start('webrtc', '', [], '', true, false, '', Object.assign({ probeFrames: true }, opts));
      await h.flushMicrotasks();
    };
    h.named = (name) => h.events.filter((e) => e.name === name).map((e) => e.args);
    return h;
  }

  // Without opts.soft nothing changes, also when the host has a player.
  const plain = softHarness();
  await plain.start({});
  assert.deepEqual(Object.keys(plain.pcs[0].cfg), ['iceServers', 'sdpSemantics']);
  assert.deepEqual(plain.preferences, []);
  assert.deepEqual(plain.offered, ['video recvonly', 'audio recvonly']);
  plain.pcs[0].ontrack(plain.track('video'));
  assert.ok(plain.singleVideo.srcObject);
  assert.equal(plain.players.length, 0);
  assert.equal(plain.body.length, 0);
  plain.sandbox.stop();

  // The host controls which frames reach the video, with one unmodified audio pipe.
  const mixed = softHarness();
  const forwarded = [], presented = [];
  let first, timeout, draws = 0;
  mixed.sandbox.TransformStream = class { constructor({ transform }) { this.transform = transform; } };
  function preview(video, receiver, ready, expired) {
    first = ready;
    timeout = expired;
    return {
      forward: (frame) => frame.large,
      drawn: () => draws,
      close: () => presented.push(draws),
    };
  }
  await mixed.start({ preview });
  assert.equal(mixed.pcs[0].cfg.encodedInsertableStreams, true);
  assert.deepEqual(mixed.preferences, []);
  let send;
  function incoming(kind, target = mixed) {
    const event = target.track(kind);
    event.receiver.createEncodedStreams = () => ({
      readable: {
        pipeThrough(stream) {
          send = (frame) => stream.transform(frame, { enqueue: (f) => forwarded.push(f) });
          return this;
        },
        pipeTo: async (dest) => { forwarded.push(dest); },
      },
      writable: kind,
    });
    target.pcs[0].ontrack(event);
  }
  incoming('audio');
  incoming('video');
  send({ large: false });
  assert.deepEqual(forwarded, ['audio', 'video']);
  mixed.singleVideo.videoWidth = mixed.singleVideo.videoHeight = 0;
  draws = 1;
  first({ width: 384, height: 512 });
  const large = { large: true };
  send(large);
  assert.equal(forwarded[2], large);
  draws = 20;
  mixed.singleVideo.videoWidth = 960;
  mixed.singleVideo.videoHeight = 1280;
  mixed.singleVideo._frames = 17;
  await mixed.advance(1000);
  assert.deepEqual(mixed.named('frames').at(-1), [20]);
  assert.deepEqual(presented, []);
  mixed.singleVideo.emitFrame();
  await mixed.advance(1000);
  assert.deepEqual(presented, [20]);
  assert.deepEqual(mixed.named('size'), [[384, 512], [960, 1280]]);
  assert.deepEqual(mixed.named('frames').at(-1), [21]);
  assert.equal(mixed.named('firstFrame').length, 1);
  mixed.sandbox.stop();
  send(large);
  timeout();
  assert.equal(forwarded.length, 3);
  assert.deepEqual(mixed.named('failed'), []);

  // Dismiss between forwarding the first large key and native presentation.
  presented.length = 0;
  const stopping = softHarness();
  stopping.sandbox.TransformStream = mixed.sandbox.TransformStream;
  await stopping.start({ preview });
  incoming('video', stopping);
  draws = 1;
  first({ width: 384, height: 512 });
  send(large);
  stopping.sandbox.stop();
  assert.deepEqual(presented, [1]);
  const count = forwarded.length;
  send(large);
  timeout();
  assert.equal(forwarded.length, count);
  assert.deepEqual(stopping.named('failed'), []);

  const unsupported = softHarness({ encoded: false });
  await unsupported.start({ preview });
  assert.equal(unsupported.pcs[0].cfg.encodedInsertableStreams, undefined);
  unsupported.sandbox.stop();

  const h = softHarness();
  let plays = 0;
  h.singleVideo.play = () => { plays += 1; return Promise.resolve(); };
  await h.start({ soft: true });
  assert.equal(h.pcs[0].cfg.encodedInsertableStreams, true);
  assert.deepEqual(h.preferences, [['video', [H264]]]);
  assert.equal(h.singleVideo.style.display, 'none');
  assert.equal(h.named('offer').length, 1);
  h.pcs[0].ontrack(h.track('audio'));
  assert.equal(h.players.length, 0, 'the sound is ignored');
  h.pcs[0].ontrack(h.track('video'));
  assert.equal(h.players[0].opts.canvas, h.body[0]);
  await h.frame({ type: 'key', timestamp: 4294967295, getMetadata: () => ({ payloadType: 96 }) });
  await h.frame({ timestamp: 9000 });
  const [player] = h.players;
  assert.deepEqual(player.units.map((u) => [u.key, u.ptsMs, u.data.length]), [[true, 47721858, 4], [false, 100, 4]]);
  assert.equal(h.written, 0, 'nothing goes back to the browser\'s decoder');
  assert.equal(h.singleVideo.srcObject, null);
  assert.equal(plays, 0);

  // Frame reports come from drawn pictures.
  await h.advance(5000);
  assert.equal(h.named('firstFrame').length, 0);
  h.singleVideo.videoWidth = h.singleVideo.videoHeight = 0;
  player.drawn = 1;
  player.opts.onFirstFrame({ width: 1280, height: 720 });
  assert.deepEqual(h.named('size'), [[1280, 720]]);
  assert.equal(h.named('firstFrame').length, 1);
  player.drawn = 26;
  await h.advance(1000);
  player.drawn = 51;
  await h.advance(1000);
  assert.deepEqual(h.named('frames'), [[26], [51]]);
  player.opts.onOverload();
  assert.deepEqual(player.modes, [undefined, 'keyframes']);
  assert.deepEqual(h.named('softMode'), [['keyframes']]);
  player.drawn = 54;
  player.opts.onMotion('limited');
  player.opts.onMotion('limited');
  player.opts.onMotion('reduced');
  player.opts.onMotion('full');
  assert.deepEqual(h.named('frames'), [[26], [51], [54]]);
  assert.deepEqual(h.named('softMode'), [['keyframes'], ['limited'], ['reduced'], ['full']]);

  h.sandbox.stop();
  player.opts.onMotion('limited');
  assert.equal(h.named('softMode').length, 4);
  assert.equal(h.cancelled, 1);
  assert.equal(player.closed, true);
  assert.equal(h.body.length, 0);
  assert.equal(h.singleVideo.style.display, '');
  assert.deepEqual(h.named('failed'), []);

  // Reasons to give up. The host page then goes on to its next player.
  const failing = {
    soft_decode: (t) => t.players[0].opts.onFail('decode'),
    soft_unsupported: (t) => t.frame({ type: 'key', getMetadata: () => ({ payloadType: 97 }) }),
  };
  for (const [reason, cause] of Object.entries(failing)) {
    const t = softHarness();
    await t.start({ soft: true });
    t.pcs[0].ontrack(t.track('video'));
    await cause(t);
    assert.deepEqual(t.named('failed'), [[reason]]);
    t.sandbox.stop();
  }
  const broken = softHarness();
  await broken.start({ soft: true });
  broken.pcs[0].ontrack(broken.track('video'));
  broken.reads.shift().reject(new Error('stream broke'));
  await broken.flushMicrotasks();
  assert.deepEqual(broken.named('failed'), [['soft_decode']]);
  for (const missing of [{ codecs: [VP8] }, { encoded: false }]) {
    const t = softHarness(missing);
    await t.start({ soft: true });
    assert.deepEqual(t.named('failed'), [['soft_unsupported']]);
    assert.deepEqual(t.named('offer'), [], 'no session is opened that nobody can watch');
  }

  // R13 The page plays no sound here, so it asks for none.
  const silent = softHarness();
  await silent.start({ soft: true });
  assert.deepEqual(silent.offered, ['video recvonly']);
  // R13 A second picture in the same session has nowhere to go. The first one plays on, and its reader is the one that stops.
  silent.pcs[0].ontrack(silent.track('video'));
  silent.pcs[0].ontrack(silent.track('video'));
  assert.equal(silent.players.length, 1);
  assert.equal(silent.reads.length, 1);
  silent.sandbox.stop();
  assert.equal(silent.players[0].closed, true);

  // A wall keeps its own videos.
  const wall = softHarness({ wall: true });
  wall.sandbox.initWall([[0, 0, 1, 1]]);
  await wall.sandbox.startSlot(0, 1, 'webrtc', '', [], '', true, false, '', { probeFrames: true, soft: true });
  assert.equal(wall.pcs[0].cfg.encodedInsertableStreams, undefined);
  assert.equal(wall.body.length, 0);
  console.log('PASS webrtc.html software video: H.264 only, frames to the host player, drawn frames reported, clean stop');

  // Test 10: Data-channel cameras (Nest SDM) order audio -> video -> application on normal,
  // software and wall paths, while cameras without a data channel keep video -> audio (or video-only in soft mode).
  {
    function orderHarness({ wall: isWall = false, codecs = [VP8, H264], encoded = true } = {}) {
      const th = softHarness({ wall: isWall, codecs, encoded });
      th.setupOps = [];
      th.sandbox.RTCPeerConnection.prototype.addTransceiver = (kind, init) => {
        th.setupOps.push(`transceiver:${kind}:${init.direction}`);
        th.offered.push(`${kind} ${init.direction}`);
        return { kind, setCodecPreferences: (list) => th.preferences.push([kind, list]) };
      };
      th.sandbox.RTCPeerConnection.prototype.createDataChannel = (name) => {
        th.setupOps.push(`datachannel:${name}`);
      };
      return th;
    }

    // 10a. Normal path with data channel (Nest): audio recvonly -> video recvonly -> data channel.
    const nestNormal = orderHarness();
    await nestNormal.sandbox.start('webrtc', '', [], 'dataSendChannel', true, false, '', { probeFrames: true });
    await nestNormal.flushMicrotasks();
    assert.deepEqual(nestNormal.setupOps, [
      'transceiver:audio:recvonly',
      'transceiver:video:recvonly',
      'datachannel:dataSendChannel',
    ]);
    nestNormal.sandbox.stop();

    // 10b. Software path with data channel (Nest on LG soft mode): audio -> video (H.264 limited) -> data channel,
    // encodedInsertableStreams enabled, and ontrack ignores audio while video goes to heraldSoft.
    const nestSoft = orderHarness();
    let softVideoPlays = 0;
    nestSoft.singleVideo.play = () => { softVideoPlays += 1; return Promise.resolve(); };
    await nestSoft.sandbox.start('webrtc', '', [], 'dataSendChannel', true, false, '', { probeFrames: true, soft: true });
    await nestSoft.flushMicrotasks();
    assert.equal(nestSoft.pcs[0].cfg.encodedInsertableStreams, true);
    assert.deepEqual(nestSoft.setupOps, [
      'transceiver:audio:recvonly',
      'transceiver:video:recvonly',
      'datachannel:dataSendChannel',
    ]);
    assert.deepEqual(nestSoft.preferences, [['video', [H264]]], 'only the video transceiver is limited to H.264');
    nestSoft.pcs[0].ontrack(nestSoft.track('audio'));
    assert.equal(nestSoft.players.length, 0, 'software mode ignores incoming audio track');
    assert.equal(nestSoft.singleVideo.srcObject, null);
    assert.equal(softVideoPlays, 0);
    nestSoft.pcs[0].ontrack(nestSoft.track('video'));
    assert.equal(nestSoft.players.length, 1);
    assert.equal(nestSoft.singleVideo.srcObject, null);
    assert.equal(softVideoPlays, 0);
    nestSoft.sandbox.stop();

    // 10c. Software path without H.264 still fails fast with soft_unsupported before creating data channel or offer.
    const nestSoftNoH264 = orderHarness({ codecs: [VP8] });
    await nestSoftNoH264.sandbox.start('webrtc', '', [], 'dataSendChannel', true, false, '', { probeFrames: true, soft: true });
    await nestSoftNoH264.flushMicrotasks();
    assert.deepEqual(nestSoftNoH264.named('failed'), [['soft_unsupported']]);
    assert.deepEqual(nestSoftNoH264.named('offer'), []);
    assert.equal(nestSoftNoH264.setupOps.includes('datachannel:dataSendChannel'), false);

    // 10d. Wall with mixed Nest (data channel) and go2rtc (no data channel) tiles: each tile gets its exact order.
    const mixedWall = orderHarness({ wall: true });
    mixedWall.sandbox.initWall([[0, 0, 0.5, 1], [0.5, 0, 0.5, 1]]);
    await mixedWall.sandbox.startSlot(0, 1, 'webrtc', '', [], 'dataSendChannel', true, false, '');
    await mixedWall.sandbox.startSlot(1, 2, 'webrtc', '', [], '', true, false, '');
    await mixedWall.flushMicrotasks();
    assert.deepEqual(mixedWall.setupOps, [
      'transceiver:audio:recvonly',
      'transceiver:video:recvonly',
      'datachannel:dataSendChannel',
      'transceiver:video:recvonly',
      'transceiver:audio:recvonly',
    ]);
    mixedWall.sandbox.stop();

    // 10e. WHEP without data channel keeps video -> audio unchanged.
    const whepPlain = orderHarness();
    await whepPlain.sandbox.start('whep', 'http://192.0.2.5:1984/api/webrtc?src=front', [], '', true, false, '');
    await whepPlain.flushMicrotasks();
    assert.deepEqual(whepPlain.setupOps, [
      'transceiver:video:recvonly',
      'transceiver:audio:recvonly',
    ]);
    whepPlain.sandbox.stop();
    console.log('PASS webrtc.html data-channel transceiver ordering (normal, software, wall) and non-data-channel parity');
  }

  // An idle hidden video must never claim the canvas's rendered-frame counter.
  {
    const h = softHarness({ videoOpts: { withRvfc: false } });
    await h.sandbox.start('webrtc', '', [], '', true, true, '', { probeFrames: true, soft: true });
    await h.advance(2000);
    const samples = h.named('perfSample').map(([raw]) => JSON.parse(raw));
    assert.ok(samples.length >= 2);
    assert.ok(samples.every((s) => s.shown === null));
    h.sandbox.stop();
  }

  // Test 11: Software overload boundary flushes unseen full draws before softMode, guards repeated/stale/post-stop callbacks,
  // preserves disconnect grace across mode switches, and works for both WebRTC and WHEP.
  {
    for (const kind of ['webrtc', 'whep']) {
      const h = softHarness();
      const url = kind === 'whep' ? 'http://192.0.2.5:1984/api/webrtc?src=front' : '';
      await h.sandbox.start(kind, url, [], '', true, false, '', { probeFrames: true, soft: true });
      await h.flushMicrotasks();
      h.pcs[0].ontrack(h.track('video'));
      const [player] = h.players;

      player.drawn = 1;
      player.opts.onFirstFrame({ width: 1280, height: 720 });
      player.drawn = 120;
      await h.advance(1000);
      assert.deepEqual(h.named('frames'), [[120]]);

      // 30 unseen full draws happen between timer ticks, then overload fires.
      player.drawn = 150;
      player.opts.onOverload();
      // Duplicate overload notification is ignored (no double flush, no second setMode/softMode).
      player.opts.onOverload();

      const ordered = h.events.filter((e) => e.name === 'frames' || e.name === 'softMode').map((e) => [e.name, ...e.args]);
      assert.deepEqual(ordered, [
        ['frames', 120],
        ['frames', 150],
        ['softMode', 'keyframes'],
      ], `${kind}: unseen final full draws flush synchronously before softMode`);
      assert.deepEqual(player.modes, [undefined, 'keyframes']);

      // Disconnect grace stays alive when draws advance across overload.
      h.pcs[0].connectionState = 'disconnected';
      h.pcs[0].onconnectionstatechange();

      // Next tick with no new draw reports 150; then two keyframe draws report 151 and 152.
      await h.advance(1000);
      player.drawn = 151;
      await h.advance(1000);
      player.drawn = 152;
      await h.advance(1000);
      assert.deepEqual(h.named('frames'), [[120], [150], [150], [151], [152]]);
      await h.advance(8000);
      assert.deepEqual(h.named('failed'), [], `${kind}: advancing draws across overload keep disconnect grace alive`);

      // Stopping while a timer is pending clears timers and rejects late player callbacks.
      player.drawn = 155;
      h.sandbox.stop();
      assert.equal(h.timers.size, 0, `${kind}: stop clears all software timers`);
      const countAfterStop = h.events.length;
      player.opts.onOverload();
      player.opts.onFirstFrame({ width: 640, height: 360 });
      player.opts.onFail('decode');
      await h.advance(5000);
      assert.equal(h.events.length, countAfterStop, `${kind}: late callbacks and timers after stop emit nothing`);
    }

    // Failure after unseen draws flushes final draws once before failed, then stops reporting.
    const hf = softHarness();
    await hf.start({ soft: true });
    hf.pcs[0].ontrack(hf.track('video'));
    const [failPlayer] = hf.players;
    failPlayer.drawn = 1;
    failPlayer.opts.onFirstFrame({ width: 1280, height: 720 });
    failPlayer.drawn = 40;
    await hf.advance(1000);
    failPlayer.drawn = 55;
    failPlayer.opts.onFail('decode');
    failPlayer.drawn = 60;
    failPlayer.opts.onOverload();
    await hf.advance(3000);
    const failSeq = hf.events.filter((e) => e.name === 'frames' || e.name === 'failed' || e.name === 'softMode').map((e) => [e.name, ...e.args]);
    assert.deepEqual(failSeq, [
      ['frames', 40],
      ['frames', 55],
      ['failed', 'soft_decode'],
    ]);
    hf.sandbox.stop();

    // Reset / new generation: restarting the slot ignores late callbacks from the prior player.
    const hr = softHarness();
    await hr.start({ soft: true });
    hr.pcs[0].ontrack(hr.track('video'));
    const oldPlayer = hr.players[0];
    oldPlayer.drawn = 1;
    oldPlayer.opts.onFirstFrame({ width: 1280, height: 720 });
    oldPlayer.drawn = 80;
    await hr.advance(1000);

    await hr.start({ soft: true });
    hr.pcs[1].ontrack(hr.track('video'));
    const newPlayer = hr.players[1];
    assert.equal(oldPlayer.closed, true);

    // Late callbacks from oldPlayer must not affect newPlayer or emit events.
    oldPlayer.drawn = 99;
    oldPlayer.opts.onOverload();
    oldPlayer.opts.onFail('decode');
    assert.deepEqual(hr.named('softMode'), []);
    assert.deepEqual(hr.named('failed'), []);

    newPlayer.drawn = 1;
    newPlayer.opts.onFirstFrame({ width: 1280, height: 720 });
    newPlayer.drawn = 12;
    newPlayer.opts.onOverload();
    assert.deepEqual(hr.named('frames'), [[80], [12]]);
    assert.deepEqual(hr.named('softMode'), [['keyframes']]);
    hr.sandbox.stop();
    console.log('PASS webrtc.html software overload boundary flush, duplicate/stale/post-stop guards, and WHEP parity');
  }
}
