// Runs away_envelope_r1.json against the reference, and then against broken copies of it: every one of those must fail.
// Every implementation (server, Android TV, both phone apps, later Samsung and LG) must give the results of the fixture.
// Run: node --test tests/fixtures/check_away_envelope.mjs
import test from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import * as reference from "./away_reference.mjs";

const fixture = JSON.parse(readFileSync(new URL("./away_envelope_r1.json", import.meta.url), "utf8"));
const { link } = fixture;

function* checks(ref) {
  yield ["the limits", () => assert.deepEqual(ref.LIMITS, fixture.limits)];
  yield ["a hash is taken over the raw bytes", () => assert.equal(ref.hashOf(link.k), link.hash)];
  yield ["the text's length shows only in steps of 256 bytes", () => {
    assert.deepEqual([0, 255, 256, 511, 512].map((n) => ref.pad("x".repeat(n)).length), [256, 256, 512, 512, 768]);
  }];
  for (const dir of ["up", "down"]) for (const v of fixture[dir]) yield [`${dir}: ${v.name}`, () => {
    assert.equal(ref.seal(link, dir, v.json, Buffer.from(v.nonce, "base64url")), v.sealed);
    assert.equal(ref.open(link, dir, v.sealed), v.json);
    const inside = dir === "up" ? ref.parse(v.json) : ref.parseAnswer(v.json);
    assert.deepEqual(inside, JSON.parse(v.json));
    assert.equal(dir === "up" ? inside.id : inside.ref, v.id);
    if (inside.req) assert.ok(ref.allowed(inside.req));
  }];
  for (const v of fixture.refuse) yield [`refuse: ${v.name}`, () => assert.deepEqual(take(ref, v), v.expect === "bad" ? { bad: v.why } : { state: v.expect })];
  for (const v of fixture.asks) yield [`asks: ${v.name}`, () => assert.equal(ref.allowed(v.req), v.allowed)];
  for (const v of fixture.ends) yield [`ends: ${v.reason}, ${v.shown ? "" : "never "}shown`, () => assert.deepEqual(ref.ending(v), { state: v.state, reason: v.says })];
  for (const v of fixture.states) yield [`states: ${v.state}`, () => assert.deepEqual([ref.isFinal(v.state), ref.pushes(v.state)], [v.final, v.push])];
  for (const v of fixture.passes) yield [`passes: ${v.name}`, () => assert.equal(ref.counts(v.stored, v.next, v.now), v.takes)];
  for (const [list, run] of [["window", onTv], ["server", onServer], ["phone", onPhone]]) {
    for (const v of fixture[list]) yield [`${list}: ${v.name}`, () => {
      const step = run(ref, v);
      v.steps.forEach((s, i) => step({ exp: v.exp, ...s }, `step ${i + 1} ${JSON.stringify(s)}`));
    }];
  }
}

/** What a TV or a phone does with one sealed text. The first check that fails names the reason. */
function take(ref, v) {
  let json;
  try { json = ref.open(link, v.dir, v.sealed); } catch { return { bad: "seal" }; }
  const m = v.dir === "up" ? ref.parse(json) : ref.parseAnswer(json);
  if (!m) return { bad: "form" };
  if (m.id !== v.id) return { bad: "id_mismatch" };
  const entries = structuredClone(v.before ?? []);
  const tv = { ...ref.newTv(), entries, top: Math.max(0, ...entries.map((e) => e.seq)) };
  const ack = ref.tvMessage(tv, m, v.now);
  return ack.bad ? { bad: ack.why } : { state: tv.entries.find((e) => e.id === m.id).state };
}

function onTv(ref, { now }) {
  let tv = ref.newTv();
  const entry = (id) => tv.entries.find((e) => e.id === id);
  const told = (e) => e && [e.state, e.reply, e.reason];
  function takes(s, label) {
    const before = tv.seq, others = s.also ?? 0, about = s.target?.id ?? s.id;
    const ack = s.op === "cancel"
      ? ref.tvCancel(tv, { id: s.id, exp: s.exp, cancel: s.target }, now)
      : ref.tvMessage(tv, { id: s.id, seq: s.seq, exp: s.exp, refused: s.refused }, now);
    assert.deepEqual([ack.t, ack.id], ["ack", s.id], label);
    assert.equal(ack.why, s.why, label);
    assert.equal(Boolean(ack.bad), s.expect === "bad", label);
    if (s.expect === "bad" || s.expect === "known") { assert.equal(tv.seq, before, `${label}, says nothing`); return; }
    assert.deepEqual(told(entry(about)), [s.expect, s.reply ?? null, s.reason ?? null], label);
    assert.deepEqual(ref.tvAnswers(tv).at(-1), { t: "out", seq: before + others + 1, ref: about, state: s.expect, reply: s.reply ?? null, reason: s.reason ?? null, push: ref.pushes(s.expect) }, label);
  }
  return (s, label) => {
    if (s.op === "clock") { now = s.now; if (!s.silent) ref.tvTime(tv, now); }
    else if (s.op === "restart") { tv = JSON.parse(JSON.stringify(tv)); ref.tvRestarts(tv); }
    else if (s.op === "up") {
      let tried = false;
      assert.equal(ref.tvPuts(tv, s.id, now, () => { tried = true; return s.put ?? true; }), s.expect, label);
      assert.equal(tried, s.expect || "put" in s, `${label}, whether it was tried`);
    }
    else if (s.op === "ends") ref.tvEnds(tv, s.id, s.reason, s.button);
    else if (s.op === "plan_ends") ref.tvPlanEnds(tv);
    else if (s.op === "got") for (const { seq } of ref.tvAnswers(tv).filter((a) => !s.seq || a.seq === s.seq)) ref.tvGot(tv, seq);
    else if (s.op === "answers") assert.deepEqual(ref.tvAnswers(tv).map((a) => [a.ref, a.seq, a.state]), s.expect, label);
    else if (s.op === "state") assert.deepEqual(told(entry(s.id)), s.state === null ? undefined : [s.state, s.reply ?? null, s.reason ?? null], label);
    else if (s.op === "messages") {
      const by = s.from <= s.to ? 1 : -1;
      for (let seq = s.from; seq !== s.to + by; seq += by) {
        takes({ ...s, op: "message", id: `m${seq}`, seq }, `${label}, seq ${seq}`);
        if (s.up) ref.tvPuts(tv, `m${seq}`, now, () => true);
        if (s.ends) ref.tvEnds(tv, `m${seq}`, s.ends);
      }
    } else takes(s, label);
  };
}

function onServer(ref, { now, limits }) {
  let srv = ref.newServer("g1"), last = null;
  const L = { ...ref.LIMITS, ...limits };
  return (s, label) => {
    if (s.op === "clock") { now = s.now; if (!s.silent) ref.serverTime(srv, now); }
    else if (s.op === "send" || s.op === "cancel") assert.equal(ref.serverTakes(srv, s, now), s.expect, label);
    else if (s.op === "connect") assert.deepEqual(ref.serverSends(srv, now), s.left ? [{ t: "left" }] : s.expect.map((id) => ({ t: "msg", id })), label);
    else if (s.op === "leave") ref.serverLeaves(srv, now);
    else if (s.op === "due") srv.closing = true;
    else if (s.op === "may_go") assert.equal(ref.serverMayGo(srv, now), s.expect, label);
    else if (s.op === "ack") ref.serverAck(srv, s, now);
    else if (s.op === "out") assert.deepEqual(ref.serverOut(srv, { t: "out", seq: s.seq, ref: s.ref, state: s.state, reply: s.reply ?? null }, now, L), { t: "got", seq: s.seq }, label);
    else if (s.op === "outs") for (let seq = s.from; seq <= s.to; seq++) assert.equal(ref.serverOut(srv, { t: "out", seq, ref: `m${seq}`, state: "waiting", reply: null }, now, L).seq, seq);
    else if (s.op === "count") {
      let rows = 0, pages = 0;
      for (let cursor = null, more = true; more; pages++) { const got = ref.serverSync(srv, cursor, L); rows += got.rows.length; ({ next: cursor, more } = got); }
      assert.deepEqual({ rows, pages }, { rows: s.rows, pages: s.pages }, label);
    }
    else if (s.op === "new_store") srv = ref.newServer("g2");
    else {
      const got = ref.serverSync(srv, { start: null, last }[s.cursor] === undefined ? s.cursor : { start: null, last }[s.cursor], L);
      const row = ([id, state, answer, reply]) => [id, state, answer, reply ?? null];
      assert.deepEqual([got.rows.map((r) => row([r.id, r.state, r.answer?.state ?? null, r.answer?.reply])), got.more], [s.expect.map(row), s.more], label);
      last = got.next;
    }
  };
}

function onPhone(ref, { now }) {
  const phone = ref.newPhone(), find = (id) => phone.messages.find((m) => m.id === id);
  const asked = {};
  let page = 0;
  return (s, label) => {
    if (s.op === "clock") now = s.now;
    else if (s.op === "message") phone.messages.push(ref.newMessage(s.id, s.seq, s.exp, s.buttons));
    else if (s.op === "cancel") find(s.target).cancel = { id: s.id, exp: s.exp, server: "" };
    else if (s.op === "leaves") ref.phoneLeaves(phone);
    else if (s.op === "told") ref.phoneTold(s.cancel ? find(s.id).cancel : find(s.id), s.word);
    else if (s.op === "sends") assert.equal(ref.phoneSends(find(s.id), s.cancel ? find(s.id).cancel : find(s.id), now), s.expect, label);
    else if (s.op === "asks") asked[s.as] = ref.phoneAsks(phone, now);
    else if (s.op === "no_box") {
      const before = phone.cursor;
      ref.phoneSync(phone, asked[s.to] ?? ref.phoneAsks(phone, now), null, now);
      assert.equal(phone.cursor, before, label);
    }
    else if (s.op === "push") assert.equal(ref.phoneAnswer(phone, s, now), s.news, label);
    else if (s.op === "says") assert.deepEqual([ref.says(find(s.id), now), find(s.id).reply], [s.expect, s.reply], label);
    else {
      const before = phone.cursor;
      page += 1;
      ref.phoneSync(phone, asked[s.to] ?? ref.phoneAsks(phone, now), { rows: s.rows.map(([id, state, a]) => ({ id, state, answer: a && { ref: id, seq: a[0], state: a[1], reply: a[2] } })), next: `g1.${page}`, more: s.more }, now);
      assert.equal(phone.cursor, s.dropped ? before : `g1.${page}`, label);
    }
  };
}

for (const [name, check] of checks(reference)) test(name, check);

// Mistakes that are easy to make. good-test: twelve of them went unnoticed in the first version of this fixture and
// eighteen others in the second.
const drop = (text) => [text, ""];
for (const [name, ...changes] of [
  // The seal and the forms
  ["any base64 is taken", drop(`if (raw.toString("base64url") !== text) throw new Error("base64url");`)],
  ["any length of padding is taken", drop("plain.length % 256 !== 0 || end < plain.length - 256 ||")],
  ["a length that is no step of 256 is taken", drop("plain.length % 256 !== 0 ||")],
  ["other bytes than zero are taken as padding", drop("|| plain.subarray(end + 1).some((b) => b !== 0)")],
  ["a mark before the text is dropped", ["ignoreBOM: true", "ignoreBOM: false"]],
  ["the byte after the mark is not looked at", ["plain.subarray(end + 1)", "plain.subarray(end + 2)"]],
  ["bytes that are no UTF-8 are replaced", ["fatal: true", "fatal: false"]],
  ["Latin-1 instead of UTF-8", ["Buffer.from(json, \"utf8\")", "Buffer.from(json, \"latin1\")"]],
  ["one key for both directions", [`dir === "up" ? "phone->tv" : "tv->phone"`, `"phone->tv"`]],
  ["the TV is not bound", ["|${dir}|${link.box_id}|", "|${dir}||"]],
  ["the phone is not bound", ["${link.box_id}|${link.link}`", "${link.box_id}|`"]],
  ["the hash of the text instead of the bytes", [".update(fromText(text)).digest(\"base64url\")", ".update(text).digest(\"base64url\")"]],
  ["ids with capital letters", ["/^[0-9a-f]{32}$/", "/^[0-9a-f]{32}$/i"]],
  ["ids with other letters", ["/^[0-9a-f]{32}$/", "/^[0-9a-z]{32}$/"]],
  ["ids of another length", ["/^[0-9a-f]{32}$/", "/^[0-9a-f]{31,}$/"]],
  ["ids with something behind them", ["/^[0-9a-f]{32}$/", "/^[0-9a-f]{32}/"]],
  ["a number as text", ["Number.isSafeInteger(v) && v > 0", "Number(v) > 0"]],
  ["a number below 0", ["Number.isSafeInteger(v) && v > 0", "Number.isSafeInteger(v) && v !== 0"]],
  ["a number above 2^53", ["Number.isSafeInteger(v)", "Number.isInteger(v)"]],
  ["unknown fields", ["Object.keys(v).length === fields.length &&", ""]],
  ["any length of a message", [/(?<=parse\(json\) \{\n) .*/, ""]],
  ["any length of an answer", [/(?<=parseAnswer\(json\) \{\n) .*/, ""]],
  ["one byte less than the longest", [/(?<=parse\(json\) \{\n.*)> LIMITS/, ">= LIMITS"]],
  ["characters are counted and not bytes", [/(?<=parse\(json\) \{\n.*)Buffer.byteLength\(json\)/, "json.length"]],
  ["a cancel without a look at its end", [`"cancel")) return isId(m.id) && isNumber(m.exp) && has`, `"cancel")) return isId(m.id) && has`]],
  ["a cancel for any id", ["isId(m.cancel.id) && ", ""]],
  ["a cancel for any number", ["&& isNumber(m.cancel.seq) ?", "?"]],
  ["any method", ["typeof m.req.method === \"string\" &&", ""]],
  ["any kind of path", ["&& typeof m.req.path === \"string\"", ""]],
  ["any kind of card", ["&& isObject(m.req.body) ?", "?"]],
  ["a cancel whose number may be text", ["&& isNumber(m.cancel.seq) ?", "&& isNumber(Number(m.cancel.seq)) ?"]],
  ["an answer with any state", drop(" || !STATES.includes(a.state)")],
  ["an answer with any number", ["!isNumber(a.seq) || ", ""]],
  ["an answer about anything", ["!isId(a.ref) || ", ""]],
  ["an answer with any reply", ["typeof a.reply !== \"string\"", "a.reply === null"]],
  ["answered without a reply", ["typeof a.reply !== \"string\"", "false"]],
  ["a reply without answered", [": a.reply !== null) return null", ": false) return null"]],
  ["an answer with any reason", ["(a.reason === null || typeof a.reason === \"string\") && ", ""]],
  ["an answer with any name", [" && typeof a.tv === \"string\" ?", " ?"]],
  // What may be asked, and how an end is told
  ["fields nobody knows", [".every((f) => CARD_FIELDS.includes(f))", ".some((f) => CARD_FIELDS.includes(f))"]],
  ["any path", drop(` && path === "/v1/companion/cards"`)],
  ["any verb", [`method === "POST" &&`, `method !== "GET" && method !== "DELETE" &&`]],
  ["PUT for POST", [`method === "POST" &&`, `["POST", "PUT"].includes(method) &&`]],
  ["a verb in small letters", [`method === "POST" &&`, `method.toUpperCase() === "POST" &&`]],
  ["a card nobody saw timed out", ["if (!shown) return", "if (false) return"]],
  ["a card nobody saw and that ran out was refused", [`reason === "message_expired" ? { state: "expired", reason: null } : `, ""]],
  ["a dark screen ends a card nobody saw", drop(`  if (!shown && AGAIN.includes(reason)) return { state: "waiting", reason: null };\n`)],
  ["the end of the board's own waiting time ends the message", [`"wait_expired", `, ""]],
  ["a card that waits again says so again", [" && end.state !== e.state) say", ") say"]],
  ["a push for a closed card", [`isFinal(state) && state !== "dismissed"`, "isFinal(state)"]],
  // Passes
  ["a pass that has ended", drop("if (next.end <= now) return false;")],
  ["a pass of the same plan by its end", ["return next.iat > stored.iat;", "return next.end > stored.end;"]],
  ["a pass of another plan by its date", ["return next.end > stored.end;", "return next.iat > stored.iat;"]],
  // What the TV remembers
  ["entries dropped by distance only", drop(" || e.exp + DAY >= now)"), ["e.seq > tv.top - L.window;", "e.seq > tv.top - L.window);"]],
  ["entries dropped by time only", drop("e.seq > tv.top - L.window || ")],
  ["entries dropped a second early", ["e.exp + DAY >= now)", "e.exp + DAY > now)"]],
  ["a card that is still up is forgotten", drop("!isFinal(e.state) || ")],
  ["an answer the server does not have is forgotten", drop("!e.got || ")],
  ["a used number is taken", drop(" && !tv.entries.some((e) => e.seq === seq)")],
  ["64 behind is taken", ["seq > tv.top - L.window && !", "seq >= tv.top - L.window && !"]],
  ["a message past its end is not remembered", [`if (m.exp <= now) say(tv, e, "expired");`, `if (m.exp <= now) { say(tv, e, "expired"); tv.entries.pop(); }`]],
  ["a refused one is not remembered", [`say(tv, e, "refused", m.refused);`, `{ say(tv, e, "refused", m.refused); tv.entries.pop(); }`]],
  ["a message taken in the second it ends", ["if (m.exp <= now) say", "if (m.exp < now) say"]],
  ["a full memory refuses for good", [`return ack(m.id, "full");`, `{ say(tv, { id: m.id }, "refused", "too_many"); return ack(m.id); }`]],
  ["a cancel grows a full memory", drop(`if (tv.entries.length >= L.most) return ack(c.id, "full");`)],
  ["a card counts as shown when it arrives", [`else say(tv, e, "waiting");`, `else say(tv, e, "shown");`]],
  ["one more card waits than may", ["waiting >= L.waiting", "waiting > L.waiting"]],
  ["a repeated message makes a new answer", ["if (entryOf(tv, m.id)) return ack(m.id);", "if (entryOf(tv, m.id)) { const e = entryOf(tv, m.id); say(tv, e, e.state, e.reason, e.reply); return ack(m.id); }"]],
  // Taking back
  ["a dismissed card is taken back", ["  if (isFinal(e.state)) say(tv, e, e.state,", `  if (isFinal(e.state) && e.state !== "dismissed") say(tv, e, e.state,`]],
  ["a timed out card is taken back", ["  if (isFinal(e.state)) say(tv, e, e.state,", `  if (isFinal(e.state) && e.state !== "timed_out") say(tv, e, e.state,`]],
  ["a refused card is taken back", ["  if (isFinal(e.state)) say(tv, e, e.state,", `  if (isFinal(e.state) && e.state !== "refused") say(tv, e, e.state,`]],
  ["an expired card is taken back", ["  if (isFinal(e.state)) say(tv, e, e.state,", `  if (isFinal(e.state) && e.state !== "expired") say(tv, e, e.state,`]],
  ["a cancel past its end is refused", ["let e = entryOf(tv, c.cancel.id);", `if (c.exp <= now) return ack(c.id, "expired"); let e = entryOf(tv, c.cancel.id);`]],
  ["a cancel is answered under the message's id", ["  return ack(c.id);\n", "  return ack(c.cancel.id);\n"]],
  ["an unknown target is not remembered", ["e = remember(tv, { ...c.cancel, exp: c.exp });", `e = { id: c.cancel.id, state: "" };`]],
  ["an unknown target is forgotten too early", ["{ ...c.cancel, exp: c.exp }", "{ ...c.cancel, exp: now }"]],
  ["a claim about a forgotten target", drop(`if (!usable(tv, c.cancel.seq, L)) return ack(c.id, "target_forgotten");`)],
  ["the target's number is off by one", ["usable(tv, c.cancel.seq, L)", "usable(tv, c.cancel.seq + 1, L)"]],
  ["the reply is lost", ["say(tv, e, e.state, e.reason, e.reply)", "say(tv, e, e.state, e.reason)"]],
  ["the reason is lost", ["say(tv, e, e.state, e.reason, e.reply)", "say(tv, e, e.state, null, e.reply)"]],
  // The screen
  ["a waiting card is shown after its end", drop(`  if (e.state === "waiting" && e.exp <= now) say(tv, e, "expired");\n`)],
  ["shown is said before the card is up", ["const went = put();", `say(tv, e, "shown"); const went = put();`]],
  ["a card that is over comes up", ["  if (isFinal(e.state)) return false;\n  const went", "  const went"]],
  ["a card that something keeps back is shown", ["if (went === true &&", "if ("]],
  ["a card that fails to come up waits for good", [`  if (typeof went === "string") tvEnds(tv, id, went);\n`, ""]],
  ["a card that is up is told twice", [`if (went === true && e.state === "waiting") say`, `if (went === true) say`]],
  ["a card that is up goes at the message's end", [`\n  if (e.state === "waiting" && e.exp <= now) say`, "\n  if (!isFinal(e.state) && e.exp <= now) say"]],
  ["cards whose time is over take the places", ["export function tvMessage(tv, m, now, L = LIMITS) {\n  tvTime(", "export function tvMessage(tv, m, now, L = LIMITS) {\n  forget("]],
  ["a card is taken back after its end", ["export function tvCancel(tv, c, now, L = LIMITS) {\n  tvTime(", "export function tvCancel(tv, c, now, L = LIMITS) {\n  forget("]],
  ["a restart ends what waits", [`if (e.state === "shown") tvEnds(tv, e.id, "restart")`, `tvEnds(tv, e.id, "restart")`]],
  ["the plan's end leaves cards waiting", [`if (e.state === "waiting") say(tv, e, "refused", "plan_ended")`, ""]],
  ["the plan's end takes a card down", [`if (e.state === "waiting") say(tv, e, "refused", "plan_ended")`, `if (!isFinal(e.state)) say(tv, e, "refused", "plan_ended")`]],
  ["any confirmation counts for any answer", ["if (e.at === seq) e.got = true", "e.got = true"]],
  ["answers go out in the order of the messages", [".sort((a, b) => a.at - b.at)\n", "\n"]],
  // The server
  ["messages before cancels", ["[...due.filter((r) => r.target), ...due.filter((r) => !r.target)]", "[...due.filter((r) => !r.target), ...due.filter((r) => r.target)]"]],
  ["a cancelled message keeps its copy", ["if (target) Object.assign(target, { copy: false, cancel: m.id });", "if (target) target.cancel = m.id;"]],
  ["a cancel that came first leaves the message its copy", ["copy: !cancel,", "copy: true,"]],
  ["a second cancel for a message", drop(`  if (m.target && cancelOf(srv, m.target)) return "bad_request";\n`)],
  ["a second cancel once the first one's row is gone", ["{ copy: false, cancel: m.id }", "{ copy: false }"]],
  ["the same when the cancel came first", ["row = { id, exp, target, cancel, copy", "row = { id, exp, target, copy"]],
  ["a message past its end is taken", ["if (m.exp <= now || m.exp > now + DAY)", "if (m.exp > now + DAY)"]],
  ["a message for longer than a day is taken", ["if (m.exp <= now || m.exp > now + DAY)", "if (m.exp <= now)"]],
  ["a phone that left can go on", drop(`  if (srv.left) return "link_gone";\n`)],
  ["the TV is not told that a phone left", drop(`  if (srv.left) return [{ t: "left" }];\n`)],
  ["an answer brings a phone back that left", ["if (srv.left || (!rowOf", "if ((!rowOf"]],
  ["a box that is due takes messages", [`if (srv.closing && !rowOf(srv, m.target)) return "no_box";`, ""]],
  ["a box that is due takes any cancel", ["if (srv.closing && !rowOf(srv, m.target))", "if (srv.closing && !m.target)"]],
  ["a box that is due takes no cancel", ["if (srv.closing && !rowOf(srv, m.target))", "if (srv.closing)"]],
  // good-test: until the sixth version a box went at once, and a call that was on its way brought a cancelled message back.
  ["a box goes with its rows", ["srv.closing && !srv.rows.length &&", "srv.closing &&"]],
  ["a box goes right after a phone left", [" && (!srv.left || srv.left + DAY <= now)", ""]],
  ["a box goes although its TV is back", drop("  srv.closing = false;\n")],
  ["an ended message still goes out", [".filter((r) => r.copy && r.exp > now)", ".filter((r) => r.copy)"]],
  ["an older answer replaces a newer one in the row", ["if (answer.seq > (r.answer?.seq ?? 0))", "if (true)"]],
  ["an answer without a row is thrown away", [/ \?\? addRow\(srv, answer.*null\)/, " ?? { answer }"]],
  ["answers make rows without a limit", ["srv.left || (!rowOf(srv, answer.ref) && srv.rows.length >= L.rows)", "srv.left"]],
  ["at the limit no answer counts", ["!rowOf(srv, answer.ref) && srv.rows.length >= L.rows", "srv.rows.length >= L.rows"]],
  ["such a row ends at once", ["srv.rows.find((c) => c.target === answer.ref)?.exp ?? now", "now"]],
  ["an answer is no receipt", [`{ copy: false, state: "taken", answer }`, "{ answer }"]],
  ["a receipt after a refusal is ignored", [`r.state === "taken" || (bad`, `r.state !== "queued" || (bad`], ["Object.assign(r, { copy: false, state: \"taken\", answer })", "Object.assign(r, { copy: false, state: r.state === \"queued\" ? \"taken\" : r.state, answer })"]],
  ["a row goes a day after its end, whatever changed", ["r.keep = Math.max(r.exp, now) + DAY", "r.keep = r.exp + DAY"]],
  ["a row goes a second early", ["r.keep >= now", "r.keep > now"]],
  ["the last row is read again and again", ["r.n > after", "r.n >= after"]],
  ["the cursor is ignored", ["r.n > after", "r.n > 0"]],
  ["a cursor of an old store is used", ["gen === srv.gen && Number(n) <= srv.n ? Number(n) : 0", "Number(n ?? 0)"]],
  ["a cursor this store has not given is used", [" && Number(n) <= srv.n ?", " ?"]],
  ["any spelling of a cursor", ["(0|[1-9][0-9]{0,14})$", "(.*?)$"]],
  ["a cursor with something behind it", ["{0,14})$/", "{0,14})/"]],
  ["101 rows on a page", ["page: 100", "page: 101"]],
  ["2,001 rows", ["rows: 2000", "rows: 2001"]],
  ["the reply is lost on the way", ["answer })), next", "answer: answer && { ...answer, reply: null } })), next"]],
  ["more is never said", ["more: all.length > page.length", "more: false"]],
  // The phone
  ["a final answer is replaced on the phone", ["if (!m || isFinal(m.state) || a.seq", "if (!m || a.seq"]],
  ["a closed message takes no answer", ["if (!m || isFinal(m.state) || a.seq", "if (!m || isOver(m) || a.seq"]],
  ["a late word opens a closed message", ["{ at: a.seq,", "{ closed: false, at: a.seq,"]],
  ["an older answer replaces a newer one on the phone", drop(" || a.seq <= m.at")],
  ["any reply is taken", drop(` || (a.state === "answered" && !m.buttons.includes(a.reply))`)],
  ["the phone loses the reply", ["state: a.state, reply: a.reply, heard", "state: a.state, heard"]],
  ["a message is closed before the last page", ["if (!more) for", "for"]],
  ["a message is closed whatever was heard of it", [", m.heard) + DAY < ask.at", ") + DAY < ask.at"]],
  ["a message is closed while its cancel is under way", ["Math.max(m.exp, m.cancel?.exp ?? 0, m.heard)", "Math.max(m.exp, m.heard)"]],
  ["a row is no news", ["    m.heard = now;\n", ""]],
  ["an old page counts for nothing", ["  for (const r of rows) if (r.answer) phoneAnswer(phone, r.answer, now);\n  if (ask.cursor !== phone.cursor) return;\n", "  if (ask.cursor !== phone.cursor) return;\n  for (const r of rows) if (r.answer) phoneAnswer(phone, r.answer, now);\n"]],
  ["a message is closed by the time a page arrives", ["m.heard) + DAY < ask.at", "m.heard) + DAY < now"]],
  ["a message is never closed", ["m.heard) + DAY < ask.at) m.closed = true", "m.heard) + DAY < ask.at) m.closed = false"]],
  ["an old page counts like a new one", drop("  if (ask.cursor !== phone.cursor) return;\n")],
  ["a box that is gone starts the pages again", ["next: phone.cursor, more: false", "next: null, more: false"]],
  ["a message nobody took is sending for good", ["if (!x.server) x.server = word;", ""]],
  ["the phone goes on after the server's word", ["=> !x.server && x.exp > now", "=> x.exp > now"]],
  ["the phone goes on after the end", ["!x.server && x.exp > now && !isOver(m)", "!x.server && !isOver(m)"]],
  ["the phone goes on after the TV's word", ["x.exp > now && !isOver(m)", "x.exp > now"]],
  ["the phone sends what it takes back", drop(" && (x !== m || !m.cancel)")],
  ["what nobody answered is sending for good", [`x.server !== "taken" && x.exp <= now ? "unconfirmed" : `, ""]],
  ["what was queued is on its way for good", [`x.server !== "taken" && x.exp <= now`, "!x.server && x.exp <= now"]],
  ["what the TV has is not confirmed after its end", [`x.server !== "taken" && x.exp <= now`, "x.exp <= now"]],
  ["the phone forgets that the TV has it", [`if (!x.server) x.server`, "x.server"]],
  ["the server's word for a cancel is enough", [`return word(m.cancel, now) === "unconfirmed" ?`, `return m.cancel.server === "taken" ? "taken_back" : word(m.cancel, now) === "unconfirmed" ?`]],
  ["the server's word hides a sealed one", ["return m.state || word(m, now);", "return m.server || m.state || word(m, now);"]],
]) {
  test(`the fixture notices: ${name}`, async () => {
    const ref = await reference.withMistakes(...changes);
    assert.throws(() => { for (const [, check] of checks(ref)) check(); });
  });
}
