// Runs the reference (away_reference.mjs) through the orders in which things can happen between a phone, the server
// and a TV: lost lines, lost confirmations, a dark screen, retries, answers that arrive late, twice or not at all,
// a server that plays old frames again, a full memory, and time running out.
//
// 1. Every order for a message A, its cancel and a second message B, with a small window. Breadth first, so a
//    problem comes with a shortest way to it.
// 2. Long random runs with many messages and the real limits.
// 3. Broken copies of the reference. The walk must find what goes wrong in each of them.
// Run: node --test tests/fixtures/check_away_orders.mjs
import test from "node:test";
import assert from "node:assert/strict";
import * as reference from "./away_reference.mjs";

const { HOUR, DAY, isFinal } = reference;
const END = 4 * HOUR;

// ---- The world: one phone, the server, one TV and the line between them. All plain data.

const newWorld = (ref) => ({
  now: 0, line: false, breaks: 0, replays: 0, phone: ref.newPhone(), srv: ref.newServer("1"), tv: ref.newTv(),
  lost: false,                      // The server has deleted the box and the TV has not made it again.
  toTv: [], toSrv: [], air: [],     // The two directions of the TV's line, and pushes on their way to the phone.
  pages: [],                        // Answers of `sync` on their way to the phone, with the call each belongs to.
  back: {}, boxes: 1, late: 0,      // Messages whose cancel a server took. Boxes so far, and calls that came after their end.
  known: {}, was: {}, gone: [], fault: "", // Messages the server has heard of. What the TV said about each card. Rows
                                    // whose time was over. A mistake that no state shows.
});
const plain = (o) => ({ ...o });
function copy(w) {
  return {
    ...w, back: { ...w.back }, known: { ...w.known }, was: { ...w.was }, gone: [...w.gone], toTv: [...w.toTv], toSrv: [...w.toSrv], air: [...w.air], pages: [...w.pages],
    phone: { cursor: w.phone.cursor, messages: w.phone.messages.map((m) => ({ ...m, cancel: m.cancel && { ...m.cancel } })) },
    srv: { ...w.srv, rows: w.srv.rows.map(plain) },
    tv: { ...w.tv, entries: w.tv.entries.map(plain) },
  };
}

/** Lets the TV do something, sends its new answers and writes them down for each card. */
function onTv(w, act) {
  const said = w.tv.seq, result = act(w.tv);
  for (const o of w.tv.seq === said ? [] : reference.tvAnswers(w.tv)) {
    if (o.seq <= said) continue;
    if ((w.was[o.ref] ?? "").split(" ").at(-1) !== o.state) w.was[o.ref] = `${w.was[o.ref] ?? ""} ${o.state}`.trim();
    if (w.line) w.toSrv.push(o);
  }
  if (w.line && result?.t === "ack") w.toSrv.push(result);
}

/** A final answer that has reached the phone counts, however late it is and whatever overtook it. */
function counted(w, a) {
  const m = w.phone.messages.find((x) => x.id === a.ref);
  if (m && isFinal(a.state) && !isFinal(m.state)) w.fault = `the phone threw away that the card was ${a.state}`;
}
const moves = (ref, L, air = 1) => ({
  opens(w) {
    if (w.lost) { w.lost = false; w.boxes += 1; w.srv = ref.newServer(String(Number(w.srv.gen) + 1)); }
    w.line = true; w.toTv = ref.serverSends(w.srv, w.now); w.toSrv = ref.tvAnswers(w.tv);
    if (w.toTv.some((f) => w.back[f.id])) w.fault = "a message went to the TV after its cancel";
  },
  breaks(w) { w.breaks += 1; w.line = false; w.toTv = []; w.toSrv = []; },
  tvGets(w) {
    const f = w.toTv.shift(), m = w.phone.messages.find((x) => x.id === f.id || x.cancel?.id === f.id);
    if (f.t === "got") ref.tvGot(w.tv, f.seq);
    else if (m.id === f.id) onTv(w, (tv) => ref.tvMessage(tv, m, w.now, L));
    else {
      onTv(w, (tv) => ref.tvCancel(tv, { ...m.cancel, cancel: { id: m.id, seq: m.seq } }, w.now, L));
      if (w.line && !w.toSrv.at(-1).bad && !isFinal((w.was[m.id] ?? "").split(" ").at(-1))) w.fault = "the TV confirmed a cancel and the card is not over";
    }
  },
  srvGets(w) {
    const f = w.toSrv.shift();
    if (f.t === "ack") { ref.serverAck(w.srv, f, w.now); return; }
    w.toTv.push(ref.serverOut(w.srv, f, w.now, reference.LIMITS));
    if (w.air.length < air) w.air.push(f);
  },
  /** The phone's call for a message or a cancel arrives at the server, at once or long after it was made. */
  sends(w, m, target = null) {
    if (w.lost) { ref.phoneTold(m, "unconfirmed"); return; }
    const rows = w.srv.rows.length, said = ref.serverTakes(w.srv, { id: m.id, exp: m.exp, target }, w.now);
    if (said === "bad_time") w.late += 1;
    if (/^(bad|no)_/.test(said)) { ref.phoneTold(m, "unconfirmed"); return; }
    if (target) w.back[target] = true; else w.known[m.id] = true;
    if (w.line && w.srv.rows.length > rows && w.srv.rows.at(-1).copy) {
      w.toTv.push({ t: "msg", id: m.id });
      if (w.back[m.id]) w.fault = "a message went to the TV after its cancel";
    }
  },
  takesBack(w, m) {
    m.cancel ??= { id: `x${m.id}`, exp: Math.max(m.exp, w.now + HOUR), server: "" };
    this.sends(w, m.cancel, m.id);
  },
  /** The server answers a call of `sync` at once, and the answer is on its way. */
  asks(w) { const ask = ref.phoneAsks(w.phone, w.now); w.pages.push({ ask, page: w.lost ? null : ref.serverSync(w.srv, ask.cursor, { page: 3 }) }); },
  arrives(w, i) {
    const { ask, page } = w.pages.splice(i, 1)[0], open = w.phone.messages.filter((m) => !m.closed), last = Object.fromEntries(open.map((m) => [m.id, Math.max(m.exp, m.cancel?.exp ?? 0, m.heard) + DAY]));
    ref.phoneSync(w.phone, ask, page, w.now);
    for (const r of page?.rows ?? []) if (r.answer) counted(w, r.answer);
    // Whatever reaches the server within a day of the last news must not come too late for the phone.
    if (open.some((m) => m.closed && w.srv.rows.some((r) => r.id === m.id && r.keep - DAY <= last[m.id]))) w.fault = "the phone closed a message that the server still had";
  },
  syncs(w) { do this.asks(w), this.arrives(w, w.pages.length - 1); while (unread(w)); },
  pushed(w, i) { const a = w.air.splice(i, 1)[0]; ref.phoneAnswer(w.phone, a, w.now); counted(w, a); },
  time(w, now) {
    w.now = now;
    onTv(w, (tv) => ref.tvTime(tv, now, L));
    const before = w.srv.rows;
    ref.serverTime(w.srv, now);
    w.gone.push(...before.filter((r) => !w.srv.rows.includes(r)).map((r) => r.id));
    if (ref.serverMayGo(w.srv, now)) { w.gone.push(...w.srv.rows.map((r) => r.id)); w.known = {}; w.lost = true; }
  },
  /** The TV has been away for so long that the box is due. The server deletes it when it may. The TV makes it again with the same
   *  id, key and links when it is back. */
  isDue(w) { if (w.line) this.breaks(w); w.srv.closing = true; },
});
const unread = (w) => { const [gen, n] = (w.phone.cursor ?? "").split("."); return !w.lost && w.srv.rows.some((r) => r.n > (gen === w.srv.gen ? Number(n) : 0)); };

// ---- What must hold

/** Everything has arrived and been read. From every state the walk also gets to such a one. */
const quiet = (w) => w.line && !w.toTv.length && !w.toSrv.length && !w.pages.length && !unread(w);

function problem(w, ref) {
  const settled = quiet(w);
  if (w.fault) return w.fault;
  if (settled && ref.tvAnswers(w.tv).length) return "the TV keeps an answer for good";
  for (const m of w.phone.messages) {
    const was = (w.was[m.id] ?? "").split(" "), first = was.findIndex(isFinal), tv = was.at(-1), phone = ref.says(m, w.now);
    if (was.filter((s) => s === "shown").length > 1) return "a card was shown twice";
    if (first >= 0 && first < was.length - 1) return `a card went on: ${was.join(", ")}`;
    if (isFinal(phone) && phone !== tv) return `the phone says ${phone} and the TV says ${tv || "nothing"}`;
    // What the TV has said it remembers, or the same message could come again and get another answer.
    if (tv && (!isFinal(tv) || m.exp + DAY >= w.now) && !w.tv.entries.some((e) => e.id === m.id)) return `the TV forgot a card that it called ${tv}`;
    if (!settled) continue;
    // What the TV knows the phone knows too. A day later nothing is open.
    const later = copy(w).phone;
    if (w.now > m.exp + DAY) ref.phoneSync(later, ref.phoneAsks(later, w.now), null, w.now);
    const end = later.messages.find((x) => x.id === m.id), word = ref.says(end, w.now);
    if (end.closed || isFinal(word)) continue;
    if (tv && !w.gone.includes(m.id) && (end.state !== tv || (!m.cancel && word !== tv))) return `in the end the phone says ${word} and the TV says ${tv}`;
    if (!tv && w.known[m.id] && !w.gone.includes(m.id) && w.now >= m.exp && end.server !== "unconfirmed") return `in the end the phone says ${word} and the TV has nothing`;
    if (w.now > Math.max(m.exp, m.cancel?.exp ?? 0, m.heard) + DAY) return `a day later the phone still says ${word}`;
  }
  return "";
}

// ---- 1. Every order

const TIMES = [0, END + 1, END + DAY + 1];

function steps(w, ref, L, bounds) {
  const go = moves(ref, L, bounds.air), a = [], [A, B] = w.phone.messages, at = TIMES.indexOf(w.now), open = !isFinal(A.state) && !A.closed;
  if (w.now === 0) {
    if (open) a.push(["the server gets A", (n) => go.sends(n, n.phone.messages[0])]);
    if (B && !w.known.B) a.push(["the server gets B", (n) => go.sends(n, n.phone.messages[1])]);
  }
  // Also before A: the phone has saved A, and its call is late or was lost.
  if (!A.cancel && open) a.push(["the server gets the cancel", (n) => go.takesBack(n, n.phone.messages[0])]);
  if (unread(w) || (w.now > END + DAY && w.phone.messages.some((m) => !isFinal(m.state) && !m.closed))) a.push(["phone reads", (n) => go.syncs(n)]);
  // The same in two steps, so that something can happen while the answer is on its way.
  if (w.pages.length < bounds.slow) a.push(["phone asks", (n) => go.asks(n)]);
  w.pages.forEach((p, i) => a.push([`answer ${i + 1} of ${w.pages.length} arrives`, (n) => go.arrives(n, i)]));
  w.air.forEach((f, i) => a.push([`push ${f.seq} arrives`, (n) => go.pushed(n, i)]));
  if (!w.line) a.push(["line opens", go.opens]);
  else if (w.breaks < bounds.breaks) a.push(["line breaks", go.breaks]);
  if (w.toTv.length) a.push([`TV gets ${w.toTv[0].t} ${w.toTv[0].id ?? w.toTv[0].seq}`, go.tvGets]);
  if (w.toSrv.length) a.push([`server gets ${w.toSrv[0].t} ${w.toSrv[0].id ?? w.toSrv[0].state}`, go.srvGets]);
  if (w.line && !w.toTv.length && w.replays < bounds.replays) {
    for (const id of ["A", A.cancel && "xA"]) if (id && w.srv.rows.some((r) => r.id === id)) a.push([`server plays ${id} again`, (n) => { n.replays += 1; n.toTv.push({ t: "msg", id }); }]);
  }
  const card = w.tv.entries.find((e) => e.id === "A");
  if (card?.state === "waiting") {
    a.push(["A comes up", (n) => onTv(n, (tv) => ref.tvPuts(tv, "A", n.now, () => true))]);
    a.push(["the board refuses A", (n) => onTv(n, (tv) => ref.tvEnds(tv, "A", "dnd"))]);
  }
  if (card?.state === "shown") a.push(["someone answers A", (n) => onTv(n, (tv) => ref.tvEnds(tv, "A", "button", "yes"))]);
  if (at < TIMES.length - 1) a.push(["time passes", (n) => go.time(n, TIMES[at + 1])]);
  return a;
}

/** Everything about a world that can differ, as one text. The number of a row matters only as read or not read. */
const flags = (...all) => all.map(Number).join("");
const frame = (f) => `${f.t ?? ""}${f.id ?? f.ref ?? ""}${f.seq ?? ""}${f.state ?? ""}${f.bad ? "!" : ""}`;
function keyOf(w) {
  const read = Number(w.phone.cursor?.split(".")[1] ?? 0);
  return [
    w.now, flags(w.line, w.breaks, w.replays), w.fault, w.tv.top, w.tv.seq,
    w.phone.messages.map((m) => `${m.at}${m.state}/${m.server}/${m.heard}/${m.cancel ? m.cancel.exp + m.cancel.server : ""}${flags(m.closed)}${w.known[m.id] ?? ""}${w.was[m.id] ?? ""}`).join(),
    w.srv.rows.map((r) => `${r.id}${r.exp}${r.state}${flags(r.copy, r.n > read)}${r.keep}${r.answer ? frame(r.answer) : ""}`).join(),
    w.tv.entries.map((e) => `${e.id}${e.exp}${e.state}${e.at}${flags(e.got)}`).join(), w.toTv.map(frame).join(), w.toSrv.map(frame).join(), w.air.map(frame).join(), w.gone.join(),
    w.pages.map(({ ask, page }) => `${ask.at}${ask.cursor === w.phone.cursor}${page.more}${page.rows.map((r) => r.id + r.state + (r.answer ? frame(r.answer) : ""))}`).join(),
  ].join("|");
}

/** b: the number of message B, 0 for none. With `window` 1 it pushes A out of the window, with 2 it does not. */
function walk(ref, { window = 1, most = 9, b = 0, breaks = 1, replays = 0, air = 1, slow = 0 }) {
  const L = { window, most, waiting: 20 }, first = newWorld(ref);
  first.phone.messages.push(ref.newMessage("A", 1, END, ["yes"]));
  if (b) first.phone.messages.push(ref.newMessage("B", b, END));
  // Reuse the exact key computed when a state was discovered. Only a
  // copy is mutated as we follow an edge, so it remains valid on dequeue.
  const initial = keyOf(first);
  const from = new Map([[initial, null]]);
  let layer = [[first, initial]];
  while (layer.length) {
    const later = [];
    for (const [w, here] of layer) {
      for (const [name, act] of steps(w, ref, L, { breaks, replays, air, slow })) {
        const n = copy(w);
        act(n);
        const key = keyOf(n);
        if (from.has(key)) continue;
        from.set(key, [here, name]);
        const bad = problem(n, ref);
        if (bad) {
          const path = [];
          for (let at = from.get(key); at; at = from.get(at[0])) path.unshift(at[1]);
          return { bad, path, count: from.size };
        }
        later.push([n, key]);
      }
    }
    layer = later;
  }
  return { bad: "", count: from.size };
}

// The numbers are what the walk found when it was written: far fewer mean that it lost some of its steps.
for (const [name, options, least] of [
  ["a lost line", {}, 400_000],
  ["old frames played again", { breaks: 0, replays: 1, air: 0 }, 110_000],
  ["a later message that pushes A out of the window", { b: 2, breaks: 0, air: 0 }, 520_000],
  ["an answer of sync that takes its time", { breaks: 0, air: 0, slow: 1 }, 240_000], // Two at a time: 2.8 million, too slow for every run.
  ["a memory with room for one", { window: 2, most: 1, b: 2, breaks: 0, air: 0 }, 130_000],
]) {
  test(`every order: ${name}`, () => {
    const { bad, path, count } = walk(reference, options);
    if (process.env.AWAY_TRY) console.log(name, count);
    assert.equal(bad, "", path?.join(" > "));
    assert.ok(count >= least, `only ${count} states`);
  });
}

// ---- 2. Many messages

/** Numbers that look random and are the same in every run. */
function dice(seed) {
  let a = seed;
  return (n) => { a = (a + 0x6d2b79f5) | 0; let t = Math.imul(a ^ (a >>> 15), 1 | a); t = (t + Math.imul(t ^ (t >>> 7), 61 | t)) ^ t; return ((t ^ (t >>> 14)) >>> 0) % n; };
}

function manyMessages(ref, seed) {
  const roll = dice(seed), pick = (list) => list[roll(list.length)];
  const L = { window: pick([1, 3, 10, 64]), most: pick([4, 20, 1000]), waiting: pick([1, 4, 20]) };
  const w = newWorld(ref), go = moves(ref, L, 12), log = [];
  const total = 5 + roll(90);
  const check = (what) => { log.push(what); const bad = problem(w, ref); if (bad) throw new Error(`seed ${seed}, ${JSON.stringify(L)}: ${bad}\n${log.slice(-40).join("\n")}`); };
  for (let i = 0; i < total * 14; i++) {
    const open = w.phone.messages.filter((m) => !isFinal(m.state) && !m.closed), cards = w.tv.entries.filter((e) => !isFinal(e.state));
    const what = roll(100);
    if (what < 12 && w.phone.messages.length < total) {
      const seq = w.phone.messages.length + 1;
      w.phone.messages.push(ref.newMessage(`m${seq}`, seq, w.now + HOUR * (1 + roll(24)), ["yes"]));
      check(`new m${seq}`);
    } else if (what < 26) {
      // The calls arrive in any order, and again as long as there is no final answer.
      const m = pick(w.phone.messages.slice(-12).concat(null));
      if (m) { go.sends(w, m); check(`the server gets ${m.id}`); }
    } else if (what < 31 && open.length) { const m = pick(open); go.takesBack(w, m); check(`the server gets the cancel of ${m.id}`); }
    else if (what < 36) { if (w.line) go.breaks(w); check("line breaks"); }
    else if (what < 44) { if (!w.line) go.opens(w); check("line opens"); }
    else if (what < 58) { for (let k = roll(6); k >= 0 && w.toTv.length; k--) go.tvGets(w); check("TV reads"); }
    else if (what < 72) { for (let k = roll(6); k >= 0 && w.toSrv.length; k--) go.srvGets(w); check("server reads"); }
    else if (what < 74) { go.syncs(w); check("phone reads"); }
    else if (what < 76) { if (w.pages.length < 3) go.asks(w); check("phone asks"); }
    else if (what < 78 && w.pages.length) { go.arrives(w, roll(w.pages.length)); check("a page arrives"); }
    else if (what < 80 && w.air.length) { go.pushed(w, roll(w.air.length)); check("push arrives"); }
    else if (what < 81) { w.air.splice(roll(12), 1); check("push lost"); }
    else if (what < 83 && w.line && w.srv.rows.some((r) => w.phone.messages.some((m) => m.cancel?.id === r.id || m.id === r.id))) { w.toTv.push({ t: "msg", id: pick(w.srv.rows).id }); check("server plays one again"); }
    else if (what < 95 && cards.length) {
      const e = pick(cards), reason = pick(e.state === "waiting" ? ["up", "up", "up", "expired", "wait_expired", "dnd"] : ["button", "dismissed", "expired", "replaced"]);
      onTv(w, (tv) => (reason === "up" ? ref.tvPuts(tv, e.id, w.now, () => true) : ref.tvEnds(tv, e.id, reason, reason === "button" ? "yes" : null)));
      check(`${e.id}: ${reason}`);
    } else if (what < 96) {
      if (w.line) go.breaks(w);
      w.tv = JSON.parse(JSON.stringify(w.tv));
      onTv(w, (tv) => ref.tvRestarts(tv));
      check("TV starts again");
    } else if (what < 97) { go.isDue(w); for (let k = roll(5); k > 0; k--) go.time(w, w.now + DAY); check(w.lost ? "the box is gone" : "the box is due"); }
    else { go.time(w, w.now + pick([60, HOUR, 5 * HOUR, pick([HOUR, DAY])])); check("time passes"); }
    if (w.tv.entries.length > L.most) throw new Error(`seed ${seed}: the TV remembers ${w.tv.entries.length}`);
  }
  // Everything arrives, then days go by.
  const drain = () => { while (w.pages.length) go.arrives(w, 0); if (!w.line) go.opens(w); while (w.toTv.length || w.toSrv.length) { if (w.toTv.length) go.tvGets(w); else go.srvGets(w); } go.syncs(w); };
  drain(); check("everything arrives");
  go.time(w, w.now + 3 * DAY); drain(); check("three days later");
  go.time(w, w.now + 3 * DAY); go.syncs(w); check("three more days later");
  if (w.srv.rows.length) throw new Error(`seed ${seed}: the server keeps ${w.srv.rows.length} rows for good`);
  const ends = {};
  ends.boxes = w.boxes - 1; ends.late = w.late;
  for (const m of w.phone.messages) {
    if (!isFinal(m.state) && !m.closed) throw new Error(`seed ${seed}: ${m.id} is still open`);
    ends[ref.says(m, w.now)] = (ends[ref.says(m, w.now)] ?? 0) + 1;
  }
  return ends;
}

test("many messages, 300 random runs", () => {
  const all = {};
  for (let seed = 1; seed <= 300; seed++) for (const [k, v] of Object.entries(manyMessages(reference, seed))) all[k] = (all[k] ?? 0) + v;
  if (process.env.AWAY_TRY) console.log(all);
  // Every end must have happened, or the runs do not test it. Also boxes that were made again, and calls that came too late.
  for (const end of ["boxes", "late", "answered", "dismissed", "timed_out", "taken_back", "refused", "expired", "unconfirmed", "no_final_answer"]) assert.ok(all[end] >= 20, `${end}: ${all[end]}`);
});

// ---- 3. Rules that are not enough

const drop = (text) => [text, ""];
for (const [name, options, expected, ...changes] of [
  ["the server's word for a cancel is taken for the TV's", {}, /the phone says taken_back and the TV says/, ["else m.cancel.server = r.state;", `else { m.cancel.server = r.state; m.state = "taken_back"; }`]],
  ["the end of a cancel is taken for the end of the message", {}, /the phone says expired and the TV says/, ["else m.cancel.server = r.state;", `else if (r.state === "unconfirmed" && !isFinal(m.state)) m.state = "expired";`]],
  ["an unknown target is not remembered", {}, /the TV confirmed a cancel and the card is not over/, ["e = remember(tv, { ...c.cancel, exp: c.exp });", `e = { id: c.cancel.id, state: "" };`]],
  ["a claim about a forgotten target", { b: 2 }, /a card went on/, drop(`if (!usable(tv, c.cancel.seq, L)) return ack(c.id, "target_forgotten");`)],
  ["a final state is replaced", {}, /a card went on/, drop("if (isFinal(e.state)) say(tv, e, e.state, e.reason, e.reply);\n  else ")],
  ["entries dropped by distance only", { b: 2 }, /the TV forgot a card that it called/, [" || e.exp + DAY >= now)", ")"]],
  ["a card that is still up is forgotten", { b: 2 }, /the TV forgot a card that it called/, drop("!isFinal(e.state) || ")],
  ["a full memory refuses for good", { window: 2, most: 1, b: 2 }, /the TV forgot|the TV has nothing|taken and the TV/, [`return ack(m.id, "full");`, "return ack(m.id);"]],
  ["an older answer replaces a newer one", {}, /in the end the phone says/, drop(" || a.seq <= m.at")],
  ["one confirmation clears every answer", {}, /in the end the phone says/, ["if (e.at === seq) e.got = true", "e.got = true"]],
  ["a notice hides a sealed answer", {}, /in the end the phone says/, ["return m.state || word(m, now);", "return m.server || m.state;"]],
  ["the phone waits for good", {}, /a day later the phone still says/, ["m.heard) + DAY < ask.at) m.closed = true", "m.heard) + DAY < ask.at) m.closed = false"]],
  ["the phone closes by its message's end alone", {}, /closed a message that the server still had/, ["Math.max(m.exp, m.cancel?.exp ?? 0, m.heard) + DAY < ask.at", "m.exp + DAY < ask.at"]],
  // good-test: until the fourth version the phone compared with its clock when the page arrived.
  ["the phone closes by the time a page arrives", { slow: 1, breaks: 0, air: 0 }, /closed a message that the server still had/, ["m.heard) + DAY < ask.at", "m.heard) + DAY < now"]],
  ["a cancel that came first leaves the message its copy", { window: 2, most: 1, b: 2 }, /a message went to the TV after its cancel/, ["copy: !cancel,", "copy: true,"]],
  ["the server hides that the TV refused to take it", { window: 2, most: 1, b: 2 }, /in the end the phone says/, [`state: bad ? "unconfirmed" : "taken"`, `state: "taken"`]],
  // good-test: the second version threw such an answer away, and "Taking back" stayed for a day.
  ["an answer without a row is thrown away", {}, /in the end the phone says/, [/ \?\? addRow\(srv, answer.*null\)/, " ?? { answer }"]],
  // good-test: until the fifth version a closed message took no answer, and an old page counted for nothing.
  ["a closed message takes no answer", { slow: 2, breaks: 0, air: 0 }, /the phone threw away/, ["if (!m || isFinal(m.state) || a.seq", "if (!m || isOver(m) || a.seq"]],
  ["an old page counts for nothing", { slow: 2, breaks: 0, air: 0 }, /the phone threw away/, ["  for (const r of rows) if (r.answer) phoneAnswer(phone, r.answer, now);\n  if (ask.cursor !== phone.cursor) return;\n", "  if (ask.cursor !== phone.cursor) return;\n  for (const r of rows) if (r.answer) phoneAnswer(phone, r.answer, now);\n"]],
]) {
  test(`the walk notices: ${name}`, async () => {
    const { bad, path, count } = walk(await reference.withMistakes(...changes), options);
    if (process.env.AWAY_TRY) console.log(name, "->", bad, "|", path?.length, "steps,", count, "states");
    assert.match(bad, expected);
  });
}

// good-test: until the sixth version a box went at once.
test("the random runs notice: a call that was on its way brings a cancelled message back", async () => {
  const ref = await reference.withMistakes(["srv.closing && !srv.rows.length &&", "srv.closing &&"]);
  assert.throws(() => { for (let seed = 1; seed <= 300; seed++) manyMessages(ref, seed); }, /a message went to the TV after its cancel/);
});

/** Eleven cards wait, the phone reads that and goes offline, then all of them are shown and answered. */
function elevenAnswers(ref) {
  const w = newWorld(ref), go = moves(ref, reference.LIMITS, 0);
  const deliver = () => { while (w.toTv.length || w.toSrv.length) { if (w.toTv.length) go.tvGets(w); else go.srvGets(w); } };
  go.opens(w);
  for (let seq = 1; seq <= 11; seq++) { const m = ref.newMessage(`m${seq}`, seq, END, ["yes"]); w.phone.messages.push(m); go.sends(w, m); }
  deliver(); go.syncs(w);
  assert.ok(w.phone.messages.every((m) => ref.says(m, w.now) === "waiting"));
  for (const { id } of [...w.tv.entries]) { onTv(w, (tv) => ref.tvPuts(tv, id, w.now, () => true)); onTv(w, (tv) => ref.tvEnds(tv, id, "button", "yes")); }
  deliver(); go.syncs(w);
  return w.phone.messages.map((m) => ref.says(m, w.now));
}
// good-test: in the first version the server kept the 20 newest answers, and the first card stayed "waiting" for good.
test("eleven answers arrive while the phone is offline", () => assert.deepEqual(elevenAnswers(reference), Array(11).fill("answered")));
