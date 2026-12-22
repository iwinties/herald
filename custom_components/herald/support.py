"""In-memory support measurements collected during normal operation."""

from collections import Counter, OrderedDict, deque
from copy import deepcopy
from time import monotonic
from weakref import WeakSet, WeakValueDictionary

from .client import RETRYABLE, SAFE_ERRORS
from .diagnostics import CARD_REASONS


class ConnectionHealth:
    def __init__(self):
        self.status_at = self.events_at = None
        self.recovery_at = self.resync_at = None
        self.backoff = 0
        self.counts = Counter()
        self.history = deque(maxlen=20)
        self.last_contact = self.last_latency = None
        self.interrupted = False
        self.screen_on = self.screen_at = self.transition_at = None

    def screen(self, on, age=None):
        """A status poll observes a state, never infer a transition solely from a changed value."""
        if type(on) is not bool:
            return
        now = monotonic()
        self.screen_on, self.screen_at = on, now
        # Even the same value can follow a restart or a missed off/on cycle.
        self.transition_at = now - age if type(age) is int and 0 <= age <= 315360000 else None

    def _screen_context(self, now):
        if self.screen_at is None:
            return {}
        result = {"last_screen_on": self.screen_on, "last_screen_age_s": max(0, int(now - self.screen_at))}
        if self.transition_at is not None:
            result["screen_changed_s"] = max(0, int(now - self.transition_at))
        return result

    def _record(self, now, channel, outcome, elapsed):
        self.history.append((now, channel, outcome, elapsed, self._screen_context(now)))

    def observe(self, path, started, error=None):
        # Never retain paths (they can contain monitor IDs), response bodies or exceptions.
        channel = path if path in ("status", "events") else "action"
        now = monotonic()
        elapsed = max(0, round((now - started) * 1000))
        if error is not None:
            if error.status == 401:
                outcome = "unauthorized"
            elif error.status:
                # A valid HTTP response such as a missing monitor proves reachability.
                self.last_contact = now
                return
            else:
                outcome = error.error if error.error in (*RETRYABLE, "certificate changed", "not https") else "cannot connect"
            self.interrupted = True
            self.counts["connection_failures"] += 1
        else:
            self.last_contact = now
            # The event listener intentionally holds requests open for up to 25 seconds.
            if channel != "events":
                self.last_latency = elapsed
            if not self.interrupted:
                return
            self.interrupted = False
            outcome = "recovered"
        self._record(now, channel, outcome, elapsed)

    def restarted(self):
        self._record(monotonic(), "events", "receiver restarted", None)

    def snapshot(self):
        now = monotonic()
        result = {"listener_backoff_s": self.backoff, "since_load": dict(self.counts)}
        result.update(self._screen_context(now))
        result["recent"] = [
            {"age_s": max(0, int(now - at)), "channel": channel, "outcome": outcome,
             "elapsed_ms": ms, **screen}
            for at, channel, outcome, ms, screen in self.history
        ]
        if self.last_latency is not None:
            result["last_response_ms"] = self.last_latency
        for name, when in (
            ("contact", self.last_contact),
            ("status", self.status_at),
            ("events", self.events_at),
            ("recovery", self.recovery_at),
            ("resync", self.resync_at),
        ):
            if when is not None:
                result[f"last_{name}_age_s"] = max(0, int(now - when))
        return result


class CameraEvents:
    """Join older receivers' partial events until a full receiver summary is available."""

    def __init__(self):
        self.pending = OrderedDict()
        self.last = None
        self.latest_seq = -1

    def record(self, event):
        name = event["type"]
        if name == "card.media" and "stream_index" in event:
            return  # A wall tile cannot supply timing for the whole card.
        card_id, seq = event.get("id"), event.get("seq")
        if not isinstance(card_id, str) or len(card_id) > 64 or type(seq) is not int:
            return
        if name in ("card.ended", "card.skipped"):
            attempt = self.pending.pop(card_id, None)
            if attempt:
                reason = event.get("reason")
                attempt[1].update(
                    state=name[5:], reason=reason if reason in CARD_REASONS else "other"
                )
            return
        if name == "card.updated":
            self.pending.pop(card_id, None)
        if name not in ("card.shown", "card.updated", "card.media"):
            return
        if card_id not in self.pending:
            if len(self.pending) >= 64:
                self.pending.popitem(last=False)
            self.pending[card_id] = (seq, {"state": "showing"})
        start, row = self.pending[card_id]
        ms = event.get("ms")
        if type(ms) is not int or ms < 0:
            return
        if name == "card.shown":
            row.setdefault("display_ms", ms)
        elif event.get("kind") == "image" and event.get("state") == "shown":
            row.setdefault("still_ms", ms)
        elif event.get("kind") == "video":
            if event.get("state") == "playing":
                row.setdefault("first_frame_ms", ms)
                row["playback"] = "playing"
                row.pop("failure", None)
            elif event.get("state") == "failed":
                row.update(
                    failure_ms=ms,
                    playback="failed_after_frame"
                    if event.get("after_first_frame") is True
                    else "failed_before_frame",
                )
                if isinstance(event.get("failure"), str):
                    row["failure"] = event["failure"]
            if start >= self.latest_seq:
                self.latest_seq, self.last = start, row


# Only protocol reasons can become report keys. Exceptions and provider text stay private.
AUDIO_REASONS = SAFE_ERRORS | {
    *RETRYABLE,
    "cannot connect",
    "duplicate",
    "playing",
    "speaker unavailable",
    "speaker failed",
    "no internal url",
    "preparation failed",
    "invalid media size",
    "invalid speech size",
    "media unavailable",
    "media too large",
    "path not allowed",
    "unavailable",
    "unsupported",
}
PLAYBACK = ("played", "stopped", "error")


class Announcement:
    """One action's totals. Correlation is private and scoped to each receiver."""

    def __init__(self, name, tvs, speakers):
        self.name = name
        self.groups = {
            kind: {
                "targeted": count,
                "accepted": 0,
                "skipped": 0,
                "failed": 0,
                "playback": Counter(),
                "reasons": {},
            }
            for kind, count in (("tv", tvs), ("speaker", speakers))
        }

    def record(self, kind, reply):
        group = self.groups[kind]
        duplicate = reply.get("duplicate") is True
        if reply.get("ok") is not True:
            reason = reply.get("error")
            status = (
                "skipped"
                if reason in ("quiet hours", "quiet", "privacy", "dnd")
                else "failed"
            )
        elif duplicate or reply.get("skipped"):
            status, reason = "skipped", "duplicate" if duplicate else reply["skipped"]
        else:
            group["accepted"] += 1
            return
        group[status] += 1
        stage = reply.get("stage")
        if stage not in ("prepare", "check", "upload", "request"):
            stage = "other"
        if not isinstance(reason, str) or reason not in AUDIO_REASONS:
            reason = "other"
        group["reasons"].setdefault(stage, Counter())[reason] += 1

    def speaker_played(self):
        self.groups["speaker"]["playback"]["observed"] += 1

    def snapshot(self):
        return {"action": self.name, **deepcopy(self.groups)}


class AudioReceipts:
    """Match reordered replies and events while an affected entry still shows the action."""

    def __init__(self):
        self.latest = None
        self.waiting = WeakSet()
        self.jobs = WeakValueDictionary()
        self.early = deque(maxlen=32)

    def begin(self, action):
        self.latest = action
        self.waiting.add(action)

    def ended(self, job, result):
        if not isinstance(job, str) or len(job) > 64 or result not in PLAYBACK:
            return
        action = self.jobs.pop(job, None)
        if action is not None:
            action.groups["tv"]["playback"][result] += 1
        elif self.waiting:
            self.early.append((job, result))

    def replied(self, action, reply):
        self.waiting.discard(action)
        job = reply.get("job")
        if (
            reply.get("ok") is True
            and not reply.get("duplicate")
            and isinstance(job, str)
            and len(job) <= 64
        ):
            if len(self.jobs) >= 32:
                self.jobs.pop(next(iter(self.jobs)))
            self.jobs[job] = action
            for early_job, outcome in self.early:
                if job == early_job:
                    self.ended(job, outcome)
                    break
        if not self.waiting:
            self.early.clear()
