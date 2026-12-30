// The Herald Anywhere rules as running code: the seal, and what the TV, the server and the
// phone do with a message. The two checks beside this file run it. It is the reference and not product code: every
// function works on plain data and returns the frames that go out.
import { createCipheriv, createDecipheriv, createHash, createHmac } from "node:crypto";
import { readFileSync } from "node:fs";

export const HOUR = 3600;
export const DAY = 24 * HOUR;
export const LIMITS = Object.freeze({
  window: Number(process.env.AWAY_WINDOW ?? 64), // The variable lets a check show that the fixture notices 63 and 65.
  most: 1000,
  waiting: 20, // Over all phones. The reference has one.
  page: 100,
  rows: 2000, // Per phone, for answers without a row. What a phone may send in three days is below it.
  plain: 2048,
});
const STATES = ["waiting", "shown", "answered", "dismissed", "timed_out", "taken_back", "refused", "expired"];
export const isFinal = (state) => STATES.indexOf(state) > 1;
/** Worth a push. The server learns this and not the state. */
export const pushes = (state) => isFinal(state) && state !== "dismissed";

// ---- The seal

export function fromText(text) {
  const raw = Buffer.from(text, "base64url");
  if (raw.toString("base64url") !== text) throw new Error("base64url");
  return raw;
}
const workingKey = (link, dir) => createHmac("sha256", fromText(link.k)).update(`herald-away-v1 ${dir === "up" ? "phone->tv" : "tv->phone"}`).digest();
const boundData = (link, dir) => Buffer.from(`herald-away-v1|${dir}|${link.box_id}|${link.link}`);
export const hashOf = (text) => createHash("sha256").update(fromText(text)).digest("base64url");

export function pad(json) {
  const text = Buffer.from(json, "utf8");
  const out = Buffer.alloc(Math.ceil((text.length + 1) / 256) * 256);
  text.copy(out);
  out[text.length] = 0x80;
  return out;
}

export function unpad(plain) {
  const end = plain.lastIndexOf(0x80);
  if (plain.length % 256 !== 0 || end < plain.length - 256 || plain.subarray(end + 1).some((b) => b !== 0)) throw new Error("padding");
  return new TextDecoder("utf-8", { fatal: true, ignoreBOM: true }).decode(plain.subarray(0, end));
}

export function seal(link, dir, json, nonce) {
  const cipher = createCipheriv("aes-256-gcm", workingKey(link, dir), nonce);
  cipher.setAAD(boundData(link, dir));
  return Buffer.concat([nonce, cipher.update(pad(json)), cipher.final(), cipher.getAuthTag()]).toString("base64url");
}

export function open(link, dir, sealed) {
  const all = fromText(sealed);
  if (all.length < 12 + 256 + 16) throw new Error("too short");
  const decipher = createDecipheriv("aes-256-gcm", workingKey(link, dir), all.subarray(0, 12));
  decipher.setAAD(boundData(link, dir));
  decipher.setAuthTag(all.subarray(-16));
  return unpad(Buffer.concat([decipher.update(all.subarray(12, -16)), decipher.final()]));
}

// ---- The form of what is sealed

const isId = (v) => typeof v === "string" && /^[0-9a-f]{32}$/.test(v);
const isNumber = (v) => Number.isSafeInteger(v) && v > 0;
const isObject = (v) => v !== null && typeof v === "object" && !Array.isArray(v);
const has = (v, ...fields) => isObject(v) && Object.keys(v).length === fields.length && fields.every((f) => Object.hasOwn(v, f));
function fromJson(json) { try { return JSON.parse(json); } catch { return null; } }

/** Phone to TV: the message, or null when it has another form. */
export function parse(json) {
  if (Buffer.byteLength(json) > LIMITS.plain) return null;
  const m = fromJson(json);
  if (has(m, "id", "exp", "cancel")) return isId(m.id) && isNumber(m.exp) && has(m.cancel, "id", "seq") && isId(m.cancel.id) && isNumber(m.cancel.seq) ? m : null;
  if (!has(m, "id", "seq", "exp", "req") || !isId(m.id) || !isNumber(m.seq) || !isNumber(m.exp)) return null;
  return has(m.req, "method", "path", "body") && typeof m.req.method === "string" && typeof m.req.path === "string" && isObject(m.req.body) ? m : null;
}
/** TV to phone: the answer, or null when it has another form. Only `answered` has a reply. */
export function parseAnswer(json) {
  if (Buffer.byteLength(json) > LIMITS.plain) return null;
  const a = fromJson(json);
  if (!has(a, "seq", "ref", "state", "reply", "reason", "tv") || !isNumber(a.seq) || !isId(a.ref) || !STATES.includes(a.state)) return null;
  if (a.state === "answered" ? typeof a.reply !== "string" : a.reply !== null) return null;
  return (a.reason === null || typeof a.reason === "string") && typeof a.tv === "string" ? a : null;
}

const CARD_FIELDS = ["title", "message", "buttons", "duration", "look", "category"];
/** Only a text card. The TV adds the message id as the card's id. */
export const allowed = ({ method, path, body }) => method === "POST" && path === "/v1/companion/cards" && Object.keys(body).every((f) => CARD_FIELDS.includes(f));

/** The board had no place or no time for a card. Nobody saw it, so it waits on and is offered again. */
const AGAIN = ["expired", "screen_off", "wait_expired", "no_safe_slot", "too many cards"];
/** How a card's end on the TV's board, or an error of Companion.handle, is told to the phone. `shown`: it was on the screen
 *  before. `message_expired` is the board's word for the message's own end. */
export function ending({ reason, shown }) {
  if (reason === "button") return { state: "answered", reason: null };
  if (!shown && AGAIN.includes(reason)) return { state: "waiting", reason: null };
  if (!shown) return reason === "message_expired" ? { state: "expired", reason: null } : { state: "refused", reason };
  if (reason === "dismissed") return { state: "dismissed", reason: null };
  if (["expired", "capped"].includes(reason)) return { state: "timed_out", reason: null };
  if (["screen_off", "restart"].includes(reason)) return { state: "timed_out", reason };
  return { state: "dismissed", reason };
}

/** Whether a pass replaces the one that is stored. Both are {sub, iat, end}. */
export function counts(stored, next, now) {
  if (next.end <= now) return false;
  if (!stored) return true;
  if (stored.sub === next.sub) return next.iat > stored.iat;
  return next.end > stored.end; // Always so when the stored one has ended.
}

// ---- The TV: one phone. Everything in here is on disk before anything is sent.

export const newTv = () => ({ top: 0, seq: 0, entries: [] });
const entryOf = (tv, id) => tv.entries.find((e) => e.id === id);
const usable = (tv, seq, L) => seq > tv.top - L.window && !tv.entries.some((e) => e.seq === seq);

/** An entry goes only when its card is over, the server has its answer, it is far behind, and it is a day past its end. */
function forget(tv, now, L) { tv.entries = tv.entries.filter((e) => !isFinal(e.state) || !e.got || e.seq > tv.top - L.window || e.exp + DAY >= now); }

/** Sets a state and numbers the answer. It is the only one about this message that the TV keeps. */
function say(tv, e, state, reason = null, reply = null) {
  tv.seq += 1;
  Object.assign(e, { state, reason, reply, at: tv.seq, got: false });
}
function remember(tv, { id, seq, exp }) {
  const e = { id, seq, exp };
  tv.top = Math.max(tv.top, seq);
  tv.entries.push(e);
  return e;
}
const ack = (id, bad = "") => (bad ? { t: "ack", id, bad: true, why: bad } : { t: "ack", id });

/** The answers without a `got`, oldest first. They are sent when they are made and after every connect. */
export const tvAnswers = (tv) => tv.entries.filter((e) => !e.got).sort((a, b) => a.at - b.at)
  .map((e) => ({ t: "out", seq: e.at, ref: e.id, state: e.state, reply: e.reply, reason: e.reason, push: pushes(e.state) }));

/** m: {id, seq, exp, refused}. `refused` is a reason: `allowed` says no, or the plan is over. Every other card first waits. */
export function tvMessage(tv, m, now, L = LIMITS) {
  tvTime(tv, now, L);
  if (entryOf(tv, m.id)) return ack(m.id);
  if (!usable(tv, m.seq, L)) return ack(m.id, "replayed");
  if (tv.entries.length >= L.most) return ack(m.id, "full");
  const waiting = tv.entries.filter((e) => e.state === "waiting").length;
  const e = remember(tv, m);
  if (m.exp <= now) say(tv, e, "expired");
  else if (m.refused) say(tv, e, "refused", m.refused);
  else if (waiting >= L.waiting) say(tv, e, "refused", "too_many_waiting");
  else say(tv, e, "waiting");
  return ack(m.id);
}

/** c: {id, exp, cancel: {id, seq}}. It has no number of its own: a repeated one changes nothing. */
export function tvCancel(tv, c, now, L = LIMITS) {
  tvTime(tv, now, L);
  let e = entryOf(tv, c.cancel.id);
  if (!e) {
    // Outside the window the TV may have forgotten the card, so it claims nothing about it.
    if (!usable(tv, c.cancel.seq, L)) return ack(c.id, "target_forgotten");
    if (tv.entries.length >= L.most) return ack(c.id, "full");
    e = remember(tv, { ...c.cancel, exp: c.exp });
  }
  if (isFinal(e.state)) say(tv, e, e.state, e.reason, e.reply);
  else say(tv, e, "taken_back");
  return ack(c.id);
}

/** A card comes up: the last look at the time, putting it up, and writing down how that went. This is one step: no message, no
 *  cancel, no `tvTime` and no end of the plan may come in between. `put` puts it up and gives true when it can be seen, false when
 *  something else keeps it back, or the board's reason when it failed. Gives whether the card is up. */
export function tvPuts(tv, id, now, put) {
  const e = entryOf(tv, id);
  if (e.state === "waiting" && e.exp <= now) say(tv, e, "expired");
  if (isFinal(e.state)) return false;
  const went = put();
  if (went === true && e.state === "waiting") say(tv, e, "shown");
  if (typeof went === "string") tvEnds(tv, id, went);
  return e.state === "shown";
}
/** Companion.handle refused a card, or the board ended it. */
export function tvEnds(tv, id, reason, button = null) {
  const e = entryOf(tv, id), end = ending({ reason, shown: e.state === "shown" });
  if (!isFinal(e.state) && end.state !== e.state) say(tv, e, end.state, end.reason, button);
}
/** What is due. Before every message and cancel too, over all phones, so that cards whose time is over take no place. */
export function tvTime(tv, now, L = LIMITS) {
  for (const e of tv.entries) if (e.state === "waiting" && e.exp <= now) say(tv, e, "expired");
  forget(tv, now, L);
}
/** The plan is over: what waits is not shown any more. */
export function tvPlanEnds(tv) { for (const e of tv.entries) if (e.state === "waiting") say(tv, e, "refused", "plan_ended"); }
/** Herald starts again: what was on the screen is gone, what waited still waits. */
export function tvRestarts(tv) { for (const e of tv.entries) if (e.state === "shown") tvEnds(tv, e.id, "restart"); }
export function tvGot(tv, seq) { for (const e of tv.entries) if (e.at === seq) e.got = true; }

// ---- The server: one phone on one TV. One row per message or cancel, with the newest answer about it.

/** `gen` is random and new whenever the server starts a new store for this link. `left` is when the phone left. `closing`: the
 *  box is due to be deleted (section 9). */
export const newServer = (gen) => ({ gen, n: 0, rows: [], left: 0, closing: false });
const rowOf = (srv, id) => srv.rows.find((r) => r.id === id);
/** The id of the cancel for this message, from the row of either: one can go before the other. */
const cancelOf = (srv, id) => srv.rows.find((r) => r.target === id)?.id ?? rowOf(srv, id)?.cancel ?? null;
function addRow(srv, id, exp, target) {
  const cancel = cancelOf(srv, id), row = { id, exp, target, cancel, copy: !cancel, state: "queued", answer: null, n: 0, keep: 0 };
  srv.rows.push(row);
  return row;
}
/** A changed row gets the next number, and stays until a day after its end or its last change. */
function touch(srv, r, now) { srv.n += 1; r.n = srv.n; r.keep = Math.max(r.exp, now) + DAY; }

/** m: {id, exp} and for a cancel also {target}. An id it knows is stored once. A message with a cancel has no copy, whichever
 *  of the two came first, and gets no second cancel as long as there is a row of either. */
export function serverTakes(srv, m, now) {
  if (srv.left) return "link_gone";
  const known = rowOf(srv, m.id);
  if (known) return known.state;
  if (m.exp <= now || m.exp > now + DAY) return "bad_time";
  if (srv.closing && !rowOf(srv, m.target)) return "no_box"; // Only the cancel of a message it still has.
  if (m.target && cancelOf(srv, m.target)) return "bad_request";
  const row = addRow(srv, m.id, m.exp, m.target ?? null);
  touch(srv, row, now);
  const target = rowOf(srv, m.target);
  if (target) Object.assign(target, { copy: false, cancel: m.id });
  return row.state;
}
/** The phone leaves. The TV hears it after every connect until it has sent its `unlink`. */
export function serverLeaves(srv, now) { Object.assign(srv, { rows: [], left: now }); }
/** Whether a box that is due may be deleted. Its TV can make it again with the same links, and then the server knows nothing of
 *  what was taken back or who left. So it stays until no call from before can count: without a row every cancelled message is
 *  past its end, and a day after the phone left none of its calls is still on its way, whatever its clock says. */
export const serverMayGo = (srv, now) => srv.closing && !srv.rows.length && (!srv.left || srv.left + DAY <= now);
/** What goes to the TV after a connect: cancels first, then messages, oldest first. A box that was due because its
 *  TV was away is not due any more. */
export function serverSends(srv, now) {
  srv.closing = false;
  if (srv.left) return [{ t: "left" }];
  const due = srv.rows.filter((r) => r.copy && r.exp > now);
  return [...due.filter((r) => r.target), ...due.filter((r) => !r.target)].map((r) => ({ t: "msg", id: r.id }));
}
export function serverAck(srv, { id, bad }, now) {
  const r = rowOf(srv, id);
  if (!r || r.state === "taken" || (bad && r.state === "unconfirmed")) return;
  Object.assign(r, { copy: false, state: bad ? "unconfirmed" : "taken" });
  touch(srv, r, now);
}
/** An answer also proves that the TV has the message. Without a row (the cancel came first, or the box is new) it makes one,
 *  with the end of the cancel if there is one. */
export function serverOut(srv, { t, push, ...answer }, now, L = LIMITS) {
  if (srv.left || (!rowOf(srv, answer.ref) && srv.rows.length >= L.rows)) return { t: "got", seq: answer.seq };
  const r = rowOf(srv, answer.ref) ?? addRow(srv, answer.ref, srv.rows.find((c) => c.target === answer.ref)?.exp ?? now, null);
  if (answer.seq > (r.answer?.seq ?? 0)) { Object.assign(r, { copy: false, state: "taken", answer }); touch(srv, r, now); }
  return { t: "got", seq: answer.seq };
}
export function serverTime(srv, now) {
  for (const r of srv.rows) if (r.state === "queued" && r.exp <= now) { r.copy = false; r.state = "unconfirmed"; touch(srv, r, now); }
  srv.rows = srv.rows.filter((r) => r.keep >= now);
}
/** `cursor` is the `next` of the phone's last page, or null. Any other text than
 *  `<gen>.<a number up to n>` means the beginning. */
export function serverSync(srv, cursor, L = LIMITS) {
  const [, gen, n] = /^(.+)\.(0|[1-9][0-9]{0,14})$/.exec(cursor ?? "") ?? [], after = gen === srv.gen && Number(n) <= srv.n ? Number(n) : 0;
  const all = srv.rows.filter((r) => r.n > after).sort((a, b) => a.n - b.n), page = all.slice(0, L.page);
  return { rows: page.map(({ id, state, answer }) => ({ id, state, answer })), next: `${srv.gen}.${page.at(-1)?.n ?? after}`, more: all.length > page.length };
}

// ---- The phone

export const newPhone = () => ({ cursor: null, messages: [] });
export const newMessage = (id, seq, exp, buttons = []) => ({ id, seq, exp, buttons, at: 0, state: "", reply: null, server: "", heard: 0, cancel: null, closed: false });
const isOver = (m) => m.closed || isFinal(m.state);

/** Whether the phone still has to send `x`, a message or its cancel: until the server has answered or its end comes. Once there
 *  is a cancel, only that. The same bytes every time. The phone never makes a second message of one by itself. */
export const phoneSends = (m, x, now) => !x.server && x.exp > now && !isOver(m) && (x !== m || !m.cancel);
/** The server's answer to `send` or `cancel`: the state it gives, or `unconfirmed` for an error that ends the sending. The TV
 *  may have it all the same, so that is no end. It counts only as the first word: `sync` knows better. */
export function phoneTold(x, word) { if (!x.server) x.server = word; }

/** An opened answer, from `sync` or from a push, in any order, any number of times and however late. A closed message takes it
 *  too: closing only ends the waiting. True when it is news. */
export function phoneAnswer(phone, a, now) {
  const m = phone.messages.find((x) => x.id === a.ref);
  if (!m || isFinal(m.state) || a.seq <= m.at || (a.state === "answered" && !m.buttons.includes(a.reply))) return false;
  const news = a.state !== m.state;
  Object.assign(m, { at: a.seq, state: a.state, reply: a.reply, heard: now });
  return news;
}
/** A call of `sync` begins. The phone saves this until its answer comes. */
export const phoneAsks = (phone, now) => ({ cursor: phone.cursor, at: now });
/** The answer to that call: one page, or null when the box is gone and its TV may make it again. The cursor moves over every
 *  row, also over those of messages the phone does not have. Calls may overlap: of a page for a cursor that is no longer the
 *  phone's only the sealed answers count. They have numbers, and what the server says itself has none. */
export function phoneSync(phone, ask, page, now) {
  const { rows, next, more } = page ?? { rows: [], next: phone.cursor, more: false };
  for (const r of rows) if (r.answer) phoneAnswer(phone, r.answer, now);
  if (ask.cursor !== phone.cursor) return;
  for (const r of rows) {
    const m = phone.messages.find((x) => x.id === r.id || x.cancel?.id === r.id);
    if (!m) continue;
    m.heard = now;
    if (m.id === r.id) m.server = r.state; else m.cancel.server = r.state;
  }
  phone.cursor = next;
  // When the phone asked, the server had dropped the rows of the message and of its cancel.
  if (!more) for (const m of phone.messages) if (!isOver(m) && Math.max(m.exp, m.cancel?.exp ?? 0, m.heard) + DAY < ask.at) m.closed = true;
}
/** The link is gone or replaced. */
export function phoneLeaves(phone) { for (const m of phone.messages) if (!isOver(m)) m.closed = true; }
/** The server's word for `x`, a message or its cancel. After its end nothing is on its way any more, whoever is silent. */
const word = (x, now) => (x.server !== "taken" && x.exp <= now ? "unconfirmed" : x.server || "sending");
/** What the phone says about a message. It is worked out from the time each time, so no moment can be missed. */
export function says(m, now) {
  if (isFinal(m.state)) return m.state;
  if (m.closed) return m.state ? "no_final_answer" : "unconfirmed";
  if (m.cancel) return word(m.cancel, now) === "unconfirmed" ? "taking_back_unconfirmed" : "taking_back";
  return m.state || word(m, now);
}

// ---- For the two checks beside this file

/** A copy of the reference with mistakes in it: [[text, other text], ...]. Each text or pattern must stand in it once. */
export async function withMistakes(...changes) {
  let text = readFileSync(new URL(import.meta.url), "utf8");
  for (const [from, to] of changes) {
    if (text.split(from).length !== 2) throw new Error(`${from} must stand once in the reference`);
    text = text.replace(from, () => to);
  }
  return import(`data:text/javascript;base64,${Buffer.from(text).toString("base64")}`);
}
