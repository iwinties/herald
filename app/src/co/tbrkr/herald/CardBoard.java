package co.tbrkr.herald;

import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.LongSupplier;

final class CardBoard {
    interface Display {
        void changed();
        void loadImage(CardSpec spec);
        default void buttonConfirmed(CardSpec spec, int index, String receipt) {}
    }

    static final class Entry {
        CardSpec spec;
        final long accepted, order;
        String state, reason;
        Style appearance;
        long deadline, position, minimumDurationMs;
        boolean attached, expanded, controls;
        MonitorSpec monitor;
        int streamIndex, streamDirection = 1;
        /** Epoch ms of the next automatic advance for a rotating monitor; 0 until first shown. */
        long rotateAt;
        String button;

        // Belongs to this live presentation only. Replacements and feed changes start empty.
        String receipt;
        int receiptIndex;
        long pressedAt;
        boolean confirmed;
        final SharedReply shared;

        Entry(CardSpec spec, long accepted, long order, int stickyCap) {
            this.spec = spec;
            this.accepted = accepted;
            this.order = order;
            this.position = order;
            this.appearance = spec.style;
            shared = spec.replySession == null ? null : new SharedReply(accepted);
            expanded = "fullscreen".equals(spec.style.fields.get("placement"));
            Object override = spec.style.fields.get("sticky_cap");
            int cap = override instanceof Integer ? (int)override : stickyCap;
            deadline = spec.sticky() && cap > 0 ? accepted + cap * 1000L : Long.MAX_VALUE;
        }
        Entry(Entry e) {
            spec = e.spec;
            monitor = e.monitor;
            controls = e.controls;
            streamIndex = e.streamIndex;
            streamDirection = e.streamDirection;
            rotateAt = e.rotateAt;
            accepted = e.accepted;
            order = e.order;
            state = e.state;
            reason = e.reason;
            appearance = e.appearance;
            deadline = e.deadline;
            position = e.position;
            minimumDurationMs = e.minimumDurationMs;
            attached = e.attached;
            expanded = e.expanded;
            button = e.button;
            shared = e.shared;
        }

        Map<String, Object> answer() {
            Map<String, Object> row = Json.fields("ok", true, "id", spec.id, "category", spec.category, "state", state, "reason", reason);
            // Admission can precede window attachment. Preserve that distinction in the private receipt.
            if (spec.phoneReply) row.put("shown", attached);
            return row;
        }
    }

    private static final Comparator<Entry> WEAKEST = Comparator.comparingInt((Entry e) -> e.spec.rank())
            .thenComparingLong(e -> e.order);
    private static final Comparator<Entry> NEXT = Comparator.comparingInt((Entry e) -> -e.spec.rank())
            .thenComparingLong(e -> e.order);

    private final Map<String, Entry> active = new LinkedHashMap<>();
    private final Settings settings;
    private final EventLog events;
    private final Backend backend;
    private final Display display;
    private final LongSupplier clock;
    private long serial, generation;
    private static final class Reservation {
        final CardSpec spec;
        final long generation;
        Reservation(CardSpec spec, long generation) { this.spec = spec; this.generation = generation; }
    }
    private final Map<String, Reservation> pending = new LinkedHashMap<>();
    private long selectedOrder = -1, newestAtSelection = -1;
    private long releasedThrough = -1, lastMonitor = -1, hudFocusOrder = -1;
    private long lastBackMs = -300;
    private boolean interactive, hudOpen, hudPaused, hudPausedExpanded;
    private Map<String, Object> last;

    // Keep measurements after expiry without retaining a card, its media or its identifier.
    private long cameraOrder = -1;
    private Map<String, Object> camera;

    private void cameraEvent(Entry entry, String type, Map<String, Object> fields) {
        if (cameraOrder == entry.order) fields.put("camera", new LinkedHashMap<>(camera));
        events.add(type, fields);
    }

    CardBoard(Settings settings, EventLog events, Backend backend, Display display, LongSupplier clock) {
        this.settings = settings;
        this.events = events;
        this.backend = backend;
        this.interactive = backend.screenOn();
        this.display = display;
        this.clock = clock;
    }

    private int setting(String key) { return (int) settings.display().get(key); }
    private String hudOnCard() { return (String) settings.display().get("hud_on_card"); }

    /** The camera registry's receiver run this board belongs to (WebRtcSessions.reset precedes each board). */
    private final long registry = WebRtcSessions.generation();

    /** Above zero while a multi-step change runs, so a card leaving and re-entering keeps its tokens. */
    private int holding;

    /** Redraws, and tells each paired client which of its camera tokens no card can use any more. */
    private void changed() {
        if (holding == 0) settled();
        display.changed();
    }

    /** Card ids holding audio focus for focus_while_shown, with their mode (PLAN-20261209-doorbell-answer-mode T01). */
    private final Map<String, String> focusHeld = new LinkedHashMap<>();

    /** Runs once a change has fully applied: retires camera keys and brings focus holds up to date. */
    private void settled() {
        retire();
        syncFocus();
    }

    /**
     * Holds audio focus for each attached card that asks for it (focus_while_shown with an audio_focus other than
     * none) and releases it as soon as the card is no longer on screen: ended for any reason, hidden in the HUD,
     * waiting for the screen, or changed to a style without it. A holding card keeps its hold while a same-id
     * replacement waits to attach, so playback does not resume for a moment in between.
     */
    private void syncFocus() {
        Map<String, String> want = new LinkedHashMap<>();
        for (Entry e : active.values()) {
            if (!"showing".equals(e.state) || !(e.attached || focusHeld.containsKey(e.spec.id))) continue;
            Object mode = e.spec.style.fields.get("audio_focus");
            if (Boolean.TRUE.equals(e.spec.style.fields.get("focus_while_shown")) && !"none".equals(mode))
                want.put(e.spec.id, (String) mode);
        }
        for (Map.Entry<String, String> held : new ArrayList<>(focusHeld.entrySet())) {
            if (held.getValue().equals(want.get(held.getKey()))) continue;
            focusHeld.remove(held.getKey());
            backend.releaseCardFocus(held.getKey());
        }
        for (Map.Entry<String, String> next : want.entrySet()) {
            if (focusHeld.containsKey(next.getKey())) continue;
            focusHeld.put(next.getKey(), next.getValue());
            backend.holdCardFocus(next.getKey(), next.getValue());
        }
    }

    /**
     * Retires every camera key that no request holds and no card can still play: showing, queued or
     * HUD-hidden cards, every monitor source (on screen or not) and spoken-card reservations.
     */
    private void retire() {
        java.util.Set<String> live = new java.util.HashSet<>();
        for (Entry e : active.values()) {
            tokens(e.spec, live);
            if (e.monitor != null) for (CardSpec page : e.monitor.streams) tokens(page, live);
        }
        for (Reservation r : pending.values()) tokens(r.spec, live);
        for (Map.Entry<Object, List<String>> owner : WebRtcSessions.retire(live, registry).entrySet())
            events.add("video.retired", Json.fields("tokens", owner.getValue()), owner.getKey());
    }

    /** Ends a request's or announcement's hold on its camera keys; keys no card took are retired now. */
    synchronized void settle(WebRtcSessions.Claim claim) {
        claim.release();
        if (holding == 0) settled();
    }

    static void tokens(CardSpec spec, java.util.Set<String> into) {
        if (spec == null) return;
        Object webrtc = spec.video == null ? null : spec.video.get("webrtc");
        if (webrtc instanceof Map && ((Map<?, ?>) webrtc).get("token") instanceof String)
            into.add((String) ((Map<?, ?>) webrtc).get("token"));
        if (spec.wall != null) for (CardSpec cell : spec.wall) tokens(cell, into);
    }

    static boolean night(Map<String, Object> config, long now) {
        LocalTime time = Instant.ofEpochMilli(now).atZone(ZoneId.systemDefault()).toLocalTime();
        LocalTime start = LocalTime.parse((String) config.get("night_start"));
        LocalTime end = LocalTime.parse((String) config.get("night_end"));
        return start.isAfter(end) ? !time.isBefore(start) || time.isBefore(end)
                : !time.isBefore(start) && time.isBefore(end);
    }

    private String eligibility(Entry e, boolean screenOn) {
        if (!screenOn) return e.spec.sticky() ? "waiting" : "screen_off";
        Map<String, Object> s = e.spec.style.fields;
        boolean night = night(settings.display(), clock.getAsLong());
        if (e.spec.rank() < 3) {
            if (Boolean.FALSE.equals(s.get("show_here"))) return "hidden";
            boolean hudMonitorOpen = e.monitor != null && e.monitor.withHud && hudOpen;
            if (Boolean.TRUE.equals(settings.display().get("dnd")) && !hudMonitorOpen) return "dnd";
            if (night && "hide".equals(s.get("night"))) return "night";
            if ("skip".equals(s.get("over_playback")) && backend.soundPlaying()) return "over_playback";
        }
        e.appearance = e.spec.style;
        if (night && "dim".equals(s.get("night"))) {
            int opacity = 5 * Math.round((int) s.get("opacity") * .6f / 5);
            e.appearance = e.spec.style.merge(Json.fields("opacity", opacity, "size", smaller(s.get("size")),
                    "text_size", smaller(s.get("text_size"))), "style");
        }
        return "showing";
    }

    private static String smaller(Object value) {
        if ("xlarge".equals(value)) return "large";
        if ("large".equals(value)) return "medium";
        return "small";
    }

    private void event(Entry e, String type, Map<String, Object> fields) {
        fields.put("id", e.spec.id);
        cameraEvent(e, "card." + type, fields);
        last = Json.fields("id", e.spec.id, "category", e.spec.category, "state", e.state);
    }

    private void finish(Entry e, String state, String reason) {
        finish(e, state, reason, clock.getAsLong() + 600000);
    }

    private void finish(Entry e, String state, String reason, long until) {
        active.remove(e.spec.id);
        e.state = state;
        e.reason = reason;
        e.deadline = until;
        // History carries only public detail, never a retained spec or image payload.
        if (cameraOrder == e.order) {
            camera.put("state", state);
            camera.put("reason", reason);
        }
        remember(e);
        event(e, state, Json.fields("reason", reason));
        changed();
    }

    private static final class Detail {
        final long until;
        final Map<String, Object> row;
        final boolean phone;
        Detail(Entry e) {
            until = e.deadline;
            phone = e.spec.phoneReply;
            row = e.answer();
            row.put("button", e.button);
        }
    }
    private final Map<String, Detail> details = new LinkedHashMap<>();
    private void remember(Entry e) {
        details.remove(e.spec.id);
        details.put(e.spec.id, new Detail(e));
        if (details.size() > 64) details.remove(details.keySet().iterator().next());
    }

    private List<Entry> in(String state) {
        return in(active, state);
    }
    private static List<Entry> in(Map<String,Entry> entries, String state) {
        List<Entry> result = new ArrayList<>();
        for (Entry e : entries.values()) if (state.equals(e.state)) result.add(e);
        return result;
    }

    synchronized List<Entry> showing() { return in("showing"); }
    synchronized boolean owns(CardSpec spec) {
        Entry e = active.get(spec.id);
        return e != null && e.spec == spec;
    }

    static final class Transition {
        final Map<String,Object> answer;
        private final List<Runnable> changes;
        private final long order;
        private Transition(long order, Map<String,Object> answer, List<Runnable> changes) {
            this.order = order;
            this.answer = java.util.Collections.unmodifiableMap(answer);
            this.changes = java.util.Collections.unmodifiableList(new ArrayList<>(changes));
        }
    }

    // Unchanged entries are shared read-only. All writes, including promotion of an
    // existing entry, target private copies until the board applies the ordered changes.
    private final class Decision {
        final Map<String,Entry> view = new LinkedHashMap<>(active);
        final List<Runnable> changes = new ArrayList<>();
        final Map<String,Entry> finished = new LinkedHashMap<>();

        void end(Entry e, String state, String reason) {
            Entry ended = new Entry(e);
            ended.state = state;
            ended.reason = reason;
            long until = clock.getAsLong() + 600000;
            view.remove(e.spec.id);
            finished.put(e.spec.id, ended);
            changes.add(() -> finish(e, state, reason, until));
        }

        void admit(Entry e, Entry old, boolean screenOn) {
            boolean reconsider = e == old;
            if (reconsider) e = new Entry(old);
            String state = eligibility(e, screenOn);
            List<Entry> victims = new ArrayList<>();
            List<Entry> visible = in(view, "showing");
            visible.remove(old);
            if ("showing".equals(state)) {
                Object mode = e.spec.style.fields.get("stacking");
                for (Entry v : visible) {
                    if (!v.spec.category.equals(e.spec.category)) continue;
                    if ("queue".equals(mode) || "replace".equals(mode) && v.spec.rank() == 3 && e.spec.rank() < 3) {
                        state = "queued";
                        break;
                    }
                    if ("replace".equals(mode) && v.monitor == null) victims.add(v);
                }
                if ("showing".equals(state)) {
                    visible.removeAll(victims);
                    visible.sort(WEAKEST);
                    while (visible.size() >= setting("max_visible")) {
                        Entry weakest = visible.remove(0);
                        if (weakest.spec.rank() == 3) { state = "queued"; break; }
                        victims.add(weakest);
                    }
                }
            }
            if ("queued".equals(state) || "waiting".equals(state)) {
                List<Entry> peers = in(view, state);
                peers.remove(old);
                if (peers.size() >= ("waiting".equals(state) ? 16 : 32)) throw new Api.Failure(429, "too many cards");
                victims.clear();
            }
            boolean update = !reconsider && old != null && "showing".equals(old.state)
                    && "showing".equals(state) && e.spec.category.equals(old.spec.category);
            if (reconsider && "queued".equals(state) && state.equals(old.state)) return;
            String id = e.spec.id;
            view.remove(id);
            changes.add(() -> { active.remove(id); details.remove(id); });
            for (Entry v : victims) {
                if (v.monitor == null || !v.monitor.withHud) end(v, "ended", "replaced");
                else {
                    Entry hidden = new Entry(v);
                    boolean wasExpanded = v.expanded;
                    hideMonitor(hidden);
                    view.put(hidden.spec.id, hidden);
                    changes.add(() -> {
                        if (hudOpen && "pause".equals(hudOnCard()) && wasExpanded) hudPausedExpanded = true;
                        active.put(hidden.spec.id, hidden);
                    });
                }
            }
            if (!("showing".equals(state) || "queued".equals(state) || "waiting".equals(state))) {
                end(e, "skipped", state);
                return;
            }
            e.state = state;
            if ("showing".equals(state)) {
                if (!e.spec.sticky()) e.deadline = clock.getAsLong() + Math.max(e.minimumDurationMs,
                        1000L * (int)e.spec.style.fields.get("duration"));
                if (update) {
                    e.position = old.position;
                    e.attached = old.attached;
                }
            }
            Entry admitted = e;
            view.put(id, admitted);
            changes.add(() -> {
                active.put(id, admitted);
                if (cameraOrder == admitted.order) {
                    camera.put("state", admitted.state);
                    if (update && admitted.attached) camera.put("reused_window", true);
                }
                if (update) event(admitted, "updated", Json.fields());
                changed();
            });
        }

        void promoteQueued() {
            if (!interactive) return;
            List<Entry> queued = in(view, "queued");
            queued.sort(NEXT);
            for (Entry e : queued) {
                if (in(view, "showing").size() >= setting("max_visible")) break;
                admit(e, e, true);
            }
        }
    }

    Map<String, Object> post(CardSpec spec) { return post(spec, 0); }

    synchronized Map<String, Object> post(CardSpec spec, long minimumDurationMs) {
        Transition transition = prepare(spec, minimumDurationMs);
        apply(transition);
        return new LinkedHashMap<>(transition.answer);
    }

    synchronized Transition prepare(CardSpec spec, long minimumDurationMs) {
        tick();
        if (!backend.overlayAllowed()) throw new Api.Failure(409, "overlay not allowed");
        Entry old = active.get(spec.id);
        Entry e = new Entry(spec, clock.getAsLong(), serial + 1, setting("sticky_cap"));
        e.minimumDurationMs = minimumDurationMs;
        Decision decision = new Decision();
        decision.changes.add(() -> { serial = e.order; pending.remove(spec.id); });
        decision.changes.add(() -> {
            if (spec.video != null) {
                cameraOrder = e.order;
                camera = Json.fields("state", e.state, "preview", spec.image == null ? "none" : "offered",
                        "timestamped_preview", spec.previewTimestamp > 0);
            } else if (old != null && old.order == cameraOrder) {
                camera.put("state", "ended");
                camera.put("reason", "replaced");
            }
        });
        decision.admit(e, old, interactive);
        if (spec.image != null && !spec.image.containsKey("icon") && decision.view.containsKey(spec.id))
            decision.changes.add(() -> display.loadImage(spec));
        if (old != null && "showing".equals(old.state)) decision.promoteQueued();
        Entry result = decision.view.get(spec.id);
        if (result == null) result = decision.finished.get(spec.id);
        Map<String,Object> answer = result.answer();
        // Taken while holding the board lock, before this offer can be pressed.
        // HA can ignore a late event for an earlier card reusing this ID.
        if (!spec.buttons.isEmpty()) answer.put("event_seq", events.latest());
        return new Transition(e.order, answer, decision.changes);
    }

    synchronized void apply(Transition transition) {
        if (serial >= transition.order) return; // Already applied under the prepare/apply monitor.
        run(transition.changes);
        reconcileHud();
    }

    /**
     * Runs a decision's changes as one step: an admitted card may leave the board and return within
     * them (a replacement takes its victim's place), so retirement waits until all have run.
     */
    private void run(List<Runnable> changes) {
        holding++;
        try { changes.forEach(Runnable::run); }
        finally { if (--holding == 0) settled(); }
    }

    synchronized long reserve(CardSpec spec) {
        pending.put(spec.id, new Reservation(spec, ++generation));
        return generation;
    }
    synchronized void consume(String id, long gen, long minimumMs) {
        Reservation r = pending.get(id);
        if (r == null || r.generation != gen) return;
        holding++;
        try {
            pending.remove(id);
            try { post(r.spec, minimumMs); } catch (Api.Failure refused) { /* speech continues */ }
        } finally { if (--holding == 0) settled(); }
    }
    synchronized void release(String id, long gen) {
        Reservation r = pending.get(id);
        if (r != null && r.generation == gen) pending.remove(id);
        if (holding == 0) settled();
    }
    synchronized void removeOwned(CardSpec owned, long gen) {
        release(owned.id, gen);
        if (!owns(owned)) return;
        finish(active.get(owned.id), "ended", "stopped");
        promote();
        reconcileHud();
    }

    synchronized void attached(CardSpec spec, long addedAt) {
        Entry e = active.get(spec.id);
        if (!owns(spec) || !"showing".equals(e.state) || e.attached) return;
        e.attached = true;
        changed();
        long ms = Math.max(0, addedAt - e.accepted);
        if (cameraOrder == e.order) camera.putIfAbsent("display_ms", ms);
        event(e, "shown", Json.fields("category", spec.category, "ms", ms));
        String sound = (String) spec.style.fields.get("sound");
        if (!sound.equals("none")) backend.playCardSound(sound, (int) spec.style.fields.get("sound_volume"),
                (String) spec.style.fields.get("audio_focus"));
    }

    synchronized void failed(CardSpec spec) {
        if (!owns(spec)) return;
        finish(active.get(spec.id), "ended", "failed");
        promote();
        reconcileHud();
    }

    synchronized void media(CardSpec spec, String state) {
        if (!owns(spec)) return;
        Entry e = active.get(spec.id);
        long ms = Math.max(0, clock.getAsLong() - e.accepted);
        if (cameraOrder == e.order) {
            if ("shown".equals(state)) {
                camera.putIfAbsent("still_ms", ms);
                if (!"live_first".equals(camera.get("preview"))) camera.put("preview", "displayed");
            } else if ("offered".equals(camera.get("preview"))) camera.put("preview", "failed");
        }
        cameraEvent(e, "card.media", Json.fields("id", spec.id, "kind", "image", "state", state, "ms", ms));
    }

    synchronized long videoMedia(CardSpec spec, String state, boolean afterFirstFrame) {
        return videoMedia(spec, state, afterFirstFrame, null);
    }

    synchronized long videoMedia(CardSpec spec, String state, boolean afterFirstFrame, String failure) {
        return videoMedia(spec, state, afterFirstFrame, failure, null);
    }

    /** How the latest camera card's RTSP setup went (PLAN-20261209-rtsp-slow-keyframes); the first result stays. */
    synchronized void videoSetup(CardSpec spec, RtspSetup.Result result) {
        if (result == null) return;
        Entry e = active.get(spec.id);
        if (e == null || e.spec != spec || !"showing".equals(e.state)) return;
        if (cameraOrder != e.order || camera.containsKey("rtsp_setup")) return;
        camera.put("rtsp_setup", result.outcome);
        if (result.probeMs >= 0) camera.put("rtsp_setup_ms", result.probeMs);
        if (result.failure != null) camera.put("rtsp_setup_failure", result.failure);
        if (result.audioDropped) camera.put("rtsp_audio_dropped", true);
    }

    /** failure: a PlaybackFailure reason key for a failed video, or null; fallback: the primary's failure
     *  once the backup view took over (T05), or null. */
    synchronized long videoMedia(CardSpec spec, String state, boolean afterFirstFrame, String failure,
            String fallback) {
        return videoMedia(spec, state, afterFirstFrame, failure, fallback, 0);
    }

    /** Emits optional non-identifying diagnostic_seq (> 0) for exact herald_diag_v1 correlation. */
    synchronized long videoMedia(CardSpec spec, String state, boolean afterFirstFrame, String failure,
            String fallback, int diagnosticSeq) {
        Entry e = active.get(spec.id);
        if (e == null || e.spec != spec || !"showing".equals(e.state)) return -1;
        long ms = Math.max(0, clock.getAsLong() - e.accepted);
        Map<String, Object> fields = Json.fields("id", spec.id, "kind", "video", "state", state, "ms", ms);
        if (afterFirstFrame) fields.put("after_first_frame", true);
        if (failure != null && !"playing".equals(state)) fields.put("failure", failure);
        if (fallback != null) fields.put("fallback", fallback);
        if (diagnosticSeq > 0) fields.put("diagnostic_seq", diagnosticSeq);
        if (cameraOrder == e.order) {
            if (fallback != null) camera.put("fallback", fallback);
            else camera.remove("fallback");
            if ("playing".equals(state)) {
                camera.remove("failure");
                camera.putIfAbsent("first_frame_ms", ms);
                camera.put("playback", "playing");
                if ("offered".equals(camera.get("preview"))) camera.put("preview", "live_first");
            } else {
                camera.put("failure_ms", ms);
                camera.put("playback", afterFirstFrame ? "failed_after_frame" : "failed_before_frame");
                if (failure != null) camera.put("failure", failure);
                else camera.remove("failure");
            }
        }
        cameraEvent(e, "card.media", fields);
        return ms;
    }

    boolean pauseToUseButtons() {
        return Boolean.FALSE.equals(settings.display().get("focus_while_playing")) && backend.soundPlaying();
    }

    synchronized CardSpec focusOwner() {
        if (!interactive || pauseToUseButtons()) return null;
        Entry newest = null, selected = null, expanded = null;
        for (Entry e : active.values()) {
            if (!usable(e) || e.order <= releasedThrough && e.order != selectedOrder) continue;
            if (newest == null || e.order > newest.order) newest = e;
            if (e.expanded && (expanded == null || e.order > expanded.order)) expanded = e;
            if (e.order == selectedOrder) selected = e;
        }
        if (expanded != null) {
            if (expanded.monitor != null && expanded.monitor.withHud && "keep".equals(hudOnCard())
                    && newest != null && newest != expanded && newest.order > newestAtSelection)
                return newest.spec;
            return expanded.spec;
        }
        if (selected != null && newest.order <= newestAtSelection) return selected.spec;
        return newest == null ? null : newest.spec;
    }

    private static boolean usable(Entry entry) {
        return entry != null && (entry.shared == null || !entry.shared.busy())
                && "showing".equals(entry.state) && !entry.spec.buttons.isEmpty()
                && "auto".equals(entry.spec.style.fields.get("focus"));
    }

    private Entry hudMonitor() {
        for (Entry e : active.values()) if (e.monitor != null && e.monitor.withHud) return e;
        return null;
    }

    synchronized boolean hudOpen() { return hudOpen; }

    /** This spec is a monitor's card on screen now: its failed feed retries instead of staying ended. */
    synchronized boolean showingMonitor(CardSpec spec) {
        Entry e = active.get(spec.id);
        return e != null && e.spec == spec && e.monitor != null && "showing".equals(e.state);
    }

    /** Stack order in a corner: monitors keep the corner slot and later cards stack beyond them, newest first. */
    static final Comparator<Entry> STACK_ORDER = Comparator.comparing((Entry e) -> e.monitor == null)
            .thenComparing(Comparator.comparingLong((Entry e) -> e.position).reversed());

    synchronized boolean showIndicator(String policy, boolean attachedCard) {
        return hudOpen || "always".equals(policy) || attachedCard && "with_cards".equals(policy);
    }

    /** The chips to draw now: each chip's own visibility, or the TV's chip policy when it has none. */
    synchronized List<Map<String,Object>> visibleChips(List<Map<String,Object>> rows, String policy, boolean attachedCard) {
        boolean dnd = !hudOpen && Boolean.TRUE.equals(settings.display().get("dnd"));
        List<Map<String,Object>> shown = new ArrayList<>();
        for (Map<String,Object> row : rows) {
            Object own = row.get("visibility");
            String visibility = own == null ? policy : (String)own;
            Number until = (Number)row.get("outside_until");
            boolean promoted = "on_demand".equals(visibility) && until != null && until.longValue() > clock.getAsLong() / 1000;
            if (dnd && !promoted && !"high".equals(row.get("priority"))) continue;
            if (promoted || showIndicator(visibility, attachedCard)) shown.add(row);
        }
        return shown;
    }

    private boolean hudContent(Entry monitor) {
        return monitor != null || Boolean.TRUE.equals(settings.display().get("clock_enabled")) || backend.hasHudChips();
    }

    private String hudHardBlocker(Entry monitor) {
        if (!interactive) return "screen off";
        if (!backend.overlayAllowed()) return "overlay not allowed";
        if (backend.pairingVisible() || pauseToUseButtons()) return "HUD focus unavailable";
        return hudContent(monitor) ? null : "HUD is empty";
    }

    private boolean cardHasFocus(Entry monitor) {
        if (hudOpen && monitor != null && monitor.expanded) {
            for (Entry e : active.values()) if (e != monitor && e.order > newestAtSelection && usable(e))
                return true;
        }
        CardSpec owner = focusOwner();
        if (owner == null || (monitor != null && monitor.spec == owner)) return false;
        if (hudOpen && hudFocusOrder >= 0) {
            Entry focused = active.get(owner.id);
            if (focused != null && focused.order == hudFocusOrder && focused.monitor != null && !focused.expanded) {
                return false;
            }
        }
        return true;
    }

    private String hudBlocker(Entry monitor) {
        String hard = hudHardBlocker(monitor);
        if (hard != null) return hard;
        if (cardHasFocus(monitor)) return "another card has focus";
        return null;
    }

    synchronized boolean canOpenHud() { return !hudOpen && hudBlocker(hudMonitor()) == null; }

    /**
     * Closes an open HUD (false) or opens a closed one (true) under one board lock, so a racing
     * PUT /v1/hud never sees a half-applied toggle. Opening keeps every setHud(true) guard and
     * throws the same 409. PLAN-20261215-remote-keys-addon T02.
     */
    synchronized boolean toggleHud() {
        tick();
        if (hudOpen) {
            closeHud();
            return false;
        }
        String blocked = hudBlocker(hudMonitor());
        if (blocked != null) throw new Api.Failure(409, blocked);
        hudOpen = true;
        hudPaused = false;
        hudPausedExpanded = false;
        events.add("hud", Json.fields("open", true));
        changed();
        return true;
    }

    synchronized Map<String,Object> hudStatus() {
        tick();
        Entry e = hudMonitor();
        String state = e == null ? "none" : !hudOpen ? "hidden" : "showing".equals(e.state) ? "visible" : "waiting";
        return Json.fields("ok", true, "open", hudOpen, "paused", hudPaused, "monitor_state", state);
    }

    synchronized Map<String,Object> setHud(boolean open) {
        tick();
        if (open && !hudOpen) {
            String blocked = hudBlocker(hudMonitor());
            if (blocked != null) throw new Api.Failure(409, blocked);
            hudOpen = true;
            hudPaused = false;
            hudPausedExpanded = false;
            events.add("hud", Json.fields("open", true));
            changed();
        } else if (!open) closeHud();
        return hudStatus();
    }

    private void closeHud() {
        boolean wasOpen = hudOpen;
        boolean was = hudOpen || hudPaused;
        hudOpen = false;
        hudPaused = false;
        hudPausedExpanded = false;
        hudFocusOrder = -1;
        if (!was) return;
        Entry e = hudMonitor();
        if (e != null && !"hidden".equals(e.state)) {
            hideMonitor(e);
            if (selectedOrder == e.order) selectedOrder = -1;
        }
        if (wasOpen) events.add("hud", Json.fields("open", false));
        changed();
    }

    private void pauseHud() {
        if (!hudOpen) return;
        Entry e = hudMonitor();
        hudPausedExpanded = hudPausedExpanded || (e != null && "showing".equals(e.state) && e.expanded);
        hudOpen = false;
        hudPaused = true;
        hudFocusOrder = -1;
        if (e != null && !"hidden".equals(e.state)) {
            hideMonitor(e);
            if (selectedOrder == e.order) selectedOrder = -1;
        }
        events.add("hud", Json.fields("open", false));
        changed();
    }

    private static void hideMonitor(Entry e) {
        e.state = "hidden";
        e.receipt = null;
        e.controls = e.attached = e.expanded = false;
        e.spec = e.spec.withId(e.spec.id);
    }

    private boolean canReveal(Entry e) {
        return showing().size() < setting("max_visible") && "showing".equals(eligibility(e, interactive));
    }

    private void reconcileHud() {
        Entry e = hudMonitor();
        String mode = hudOnCard();
        if (hudPaused) {
            if (hudHardBlocker(e) != null || "close".equals(mode)) {
                hudPaused = false;
                hudPausedExpanded = false;
                return;
            }
            if (!"keep".equals(mode) && cardHasFocus(e)) return;
            hudOpen = true;
            hudPaused = false;
            events.add("hud", Json.fields("open", true));
            changed();
        }
        if (!hudOpen) return;
        if (hudHardBlocker(e) != null) { closeHud(); return; }
        if (cardHasFocus(e)) {
            if ("close".equals(mode)) { closeHud(); return; }
            if ("pause".equals(mode)) { pauseHud(); return; }
        }
        if (e == null || !"hidden".equals(e.state) || !canReveal(e)) return;
        e.state = "showing";
        e.expanded = hudPausedExpanded;
        hudPausedExpanded = false;
        e.position = ++serial;
        if (focusOwner() == null || focusOwner() == e.spec) {
            selectedOrder = lastMonitor = e.order;
            newestAtSelection = serial;
        }
        if (e.spec.image != null) display.loadImage(e.spec);
        changed();
    }

    synchronized Map<String,Object> postMonitor(MonitorSpec monitor) {
        // Replacing a monitor with the same ID keeps the tokens both versions share.
        holding++;
        try { return placeMonitor(monitor); }
        finally { if (--holding == 0) settled(); }
    }

    private Map<String,Object> placeMonitor(MonitorSpec monitor) {
        CardSpec first = monitor.streams.get(monitor.initialIndex);
        if (monitor.motionOwner != null) {
            tick();
            // Even a concurrent manual post after an HA lookup wins over automatic creation.
            if (active.containsKey(first.id) || pending.containsKey(first.id))
                throw new Api.Failure(409, "monitor conflict");
        }
        if (monitor.withHud) {
            tick();
            if (!backend.overlayAllowed()) throw new Api.Failure(409, "overlay not allowed");
            Entry existing = hudMonitor();
            if (existing != null && !first.id.equals(existing.spec.id))
                throw new Api.Failure(409, "clear the current HUD monitor or reuse its ID");
            Entry e = new Entry(first, clock.getAsLong(), ++serial, setting("sticky_cap"));
            if (!first.sticky()) e.deadline = e.accepted + 1000L * (int)first.style.fields.get("duration");
            e.monitor = monitor;
            // Re-posting an open HUD monitor (a client switching its mode) keeps it open where it was.
            boolean open = existing != null && "showing".equals(existing.state);
            e.state = open ? "showing" : "hidden";
            e.expanded = open && existing.expanded;
            if (open) {
                e.position = existing.position;
                e.attached = existing.attached;
                if (selectedOrder == existing.order) {
                    selectedOrder = e.order;
                    newestAtSelection = serial;
                }
            }
            pending.remove(first.id);
            details.remove(first.id);
            active.put(first.id, e);
            promote();
            reconcileHud();
            changed();
            Map<String,Object> answer = e.answer();
            answer.put("event_seq", events.latest());
            return answer;
        }
        Entry before = active.get(first.id);
        boolean wasExpanded = before != null && before.monitor != null && "showing".equals(before.state) && before.expanded;
        Map<String,Object> reply = post(first);
        Entry e = active.get(first.id);
        if (e != null && e.spec == first) {
            e.monitor = monitor;
            e.streamIndex = monitor.initialIndex;
            // A same-ID re-post (a mode switch) stays expanded if it was.
            if (wasExpanded && "showing".equals(e.state)) e.expanded = true;
            if ("showing".equals(e.state)) lastMonitor = e.order;
            changed();
        }
        return reply;
    }

    synchronized Map<String,Object> focusMonitor(String id) {
        return focusMonitor(id, false);
    }

    synchronized Map<String,Object> focusMonitor(String id, boolean showControls) {
        tick();
        Entry e = active.get(id);
        if (id == null) {
            for (Entry candidate : active.values()) {
                if (candidate.monitor == null || !usable(candidate)) continue;
                if (candidate.expanded) { e = candidate; break; }
                if (e == null || candidate.order == lastMonitor
                        || e.order != lastMonitor && candidate.order > e.order) e = candidate;
            }
        }
        if (e == null || e.monitor == null) throw new Api.Failure(404, "unknown monitor");
        if (id != null && e.monitor.withHud && "hidden".equals(e.state)) {
            if (!canReveal(e) || !"auto".equals(e.spec.style.fields.get("focus")))
                throw new Api.Failure(409, "monitor unavailable");
            setHud(true);
        }
        if (!interactive || pauseToUseButtons() || !usable(e))
            throw new Api.Failure(409, "monitor unavailable");
        for (Entry other : active.values())
            if (other != e && other.expanded && usable(other))
                throw new Api.Failure(409, "another card expanded");
        lastMonitor = e.order;
        selectedOrder = e.order;
        newestAtSelection = serial;
        hudFocusOrder = hudOpen && !e.monitor.withHud && !e.expanded ? e.order : -1;
        e.controls = showControls && !e.spec.buttons.isEmpty();
        changed();
        return e.answer();
    }

    synchronized CardSpec parkedMonitor() {
        if (!interactive || focusOwner() != null || pauseToUseButtons()) return null;
        for (Entry e : active.values()) {
            if (e.order == lastMonitor && e.order <= releasedThrough && e.monitor != null && usable(e))
                return e.spec;
        }
        return null;
    }

    synchronized boolean monitorDirection(CardSpec spec, int key) {
        Entry old = active.get(spec.id);
        if (old == null || old.monitor == null || focusOwner() != spec) return false;
        if (key == KeyPolicy.DOWN && !old.controls || key == KeyPolicy.UP && old.controls) {
            old.controls = !old.controls;
            changed();
            return true;
        }
        if (old.controls || key != KeyPolicy.LEFT && key != KeyPolicy.RIGHT) return false;
        int count = old.monitor.streams.size();
        if (count == 1) return true;
        int direction = key == KeyPolicy.RIGHT ? 1 : -1;
        switchFeed(old, Math.floorMod(old.streamIndex + direction, count), direction);
        return true;
    }

    /** Shows feed {@code index} on a monitor; a manual switch resets a rotating monitor's timer. */
    private void switchFeed(Entry old, int index, int direction) {
        Entry next = new Entry(old);
        if (old.monitor.interval > 0) next.rotateAt = clock.getAsLong() + old.monitor.interval * 1000L;
        next.streamDirection = direction;
        next.streamIndex = index;
        // Give each visit its own identity so late player and still callbacks cannot win a round trip.
        next.spec = old.monitor.streams.get(index).withId(old.spec.id);
        active.put(old.spec.id, next);
        if (next.spec.image != null) display.loadImage(next.spec);
        changed();
    }

    /**
     * POST /v1/monitors/{id}/select (doorbell answer mode T02): switches a monitor to a feed without the remote,
     * whether it is on screen, waiting or hidden in the HUD (a hidden one opens at that feed).
     */
    synchronized Map<String, Object> selectMonitorFeed(String id, int index) {
        return selectMonitorFeed(id, index, null, 0);
    }

    synchronized Map<String, Object> selectMonitorFeed(String id, int index, String owner, int hold) {
        tick();
        Entry old = active.get(id);
        if (old == null) throw new Api.Failure(404, "unknown monitor");
        if (owner != null && (old.monitor == null || !owner.equals(old.monitor.motionOwner)))
            throw new Api.Failure(409, "monitor conflict");
        if (old.monitor == null) throw new Api.Failure(404, "unknown monitor");
        if (old.monitor.wall()) throw new Api.Failure(409, "wall monitor");
        if (old.shared != null && old.shared.busy()) throw new Api.Failure(409, "monitor conflict");
        if (index < 0 || index >= old.monitor.streams.size()) throw new Api.Failure(400, "bad index");
        if (owner != null)
            old.deadline = hold > 0 ? clock.getAsLong() + hold * 1000L : Long.MAX_VALUE;
        if (index != old.streamIndex) switchFeed(old, index, index > old.streamIndex ? 1 : -1);
        Map<String, Object> answer = active.get(id).answer();
        answer.put("stream_index", index);
        return answer;
    }

    /** Renew the local timer without changing the feed or recreating a dismissed view. */
    synchronized Map<String, Object> renewMotionMonitor(String id, String owner, int hold) {
        tick();
        Entry e = active.get(id);
        if (e == null) return Json.fields("ok", true, "renewed", false);
        if (e.monitor == null || !owner.equals(e.monitor.motionOwner) || e.deadline == Long.MAX_VALUE)
            throw new Api.Failure(409, "monitor conflict");
        e.deadline = clock.getAsLong() + hold * 1000L;
        return Json.fields("ok", true, "renewed", true);
    }

    synchronized Map<String, Object> closeMotionMonitor(String id, String owner) {
        tick();
        Entry e = active.get(id);
        if (e == null) return Json.fields("ok", true, "closed", false);
        if (e.monitor == null || !owner.equals(e.monitor.motionOwner) || pending.containsKey(id))
            throw new Api.Failure(409, "monitor conflict");
        return Json.fields("ok", true, "closed", delete(id));
    }

    synchronized boolean transferFocus(CardSpec from, CardSpec to) {
        Entry origin = active.get(from.id), target = active.get(to.id);
        if (focusOwner() != from || origin.expanded || !usable(target) || target.spec != to) return false;
        if (target.monitor != null) target.controls = true;
        selectedOrder = target.order;
        newestAtSelection = serial;
        changed();
        return true;
    }

    synchronized SharedReply.Label replyLabel(CardSpec spec) {
        Entry e = active.get(spec.id);
        return e != null && e.spec == spec && e.shared != null ? e.shared.label() : null;
    }

    synchronized boolean reply(SharedReply.Update update) {
        tick();
        Entry e = active.get(update.id);
        if (!interactive || e == null || e.shared == null || !"showing".equals(e.state)
                || !update.session.equals(e.spec.replySession)) return false;
        long now = clock.getAsLong();
        if (now < e.accepted || now >= e.deadline || update.receipt != null && now < e.pressedAt
                || !e.shared.apply(update, e.receipt, now)) return false;
        changed();
        return true;
    }

    private boolean livePress(Entry e, String receipt) {
        if (!interactive || !usable(e) || receipt == null || !receipt.equals(e.receipt)) return false;
        long now = clock.getAsLong();
        return now >= e.pressedAt && now - e.pressedAt < 15000 && now < e.deadline;
    }

    /** A receipt paints feedback only. It never selects a button, emits an event or extends a card. */
    synchronized boolean confirmButton(String receipt) {
        for (Entry e : active.values()) {
            if (!e.confirmed && livePress(e, receipt)) {
                e.confirmed = true;
                display.buttonConfirmed(e.spec, e.receiptIndex, receipt);
                return true;
            }
        }
        return false;
    }

    synchronized boolean currentConfirmation(CardSpec spec, String receipt) {
        Entry e = active.get(spec.id);
        return e != null && e.spec == spec && e.confirmed && livePress(e, receipt);
    }

    /** True only when a kept event was actually accepted for the current focused card. */
    synchronized boolean press(CardSpec spec, int index) {
        tick();
        if (focusOwner() != spec || index < 0 || index >= spec.buttons.size()) return false;
        Entry e = active.get(spec.id);
        Map<String, Object> button = spec.buttons.get(index);
        switch ((String) button.get("action")) {
            case "expand":
                e.expanded = !e.expanded;
                if (e.expanded && !spec.sticky()) e.deadline = Math.max(e.deadline, clock.getAsLong() + 60000);
                changed();
                return false;
            case "event":
                e.button = (String) button.get("id");
                Map<String, Object> pressed = Json.fields("id", spec.id, "button", e.button);
                if (e.monitor != null) {
                    pressed.put("mode", e.monitor.mode);
                    pressed.put("stream_index", e.streamIndex);
                }
                boolean keep = Boolean.TRUE.equals(button.get("keep"));
                if (keep) {
                    e.receipt = "h_" + java.util.UUID.randomUUID().toString().replace("-", "");
                    e.receiptIndex = index;
                    e.pressedAt = clock.getAsLong();
                    e.confirmed = false;
                    pressed.put("receipt", e.receipt);
                    if (e.shared != null) {
                        e.shared.pressed(e.pressedAt);
                        pressed.put("reply_session", spec.replySession);
                        changed();
                    }
                }
                // A phone reply is a receipt for its sender, never a hub or MQTT action.
                if (!spec.phoneReply) events.add("card.button", pressed);
                if (keep) return true;
                finish(e, "ended", "button");
                break;
            case "dismiss":
                finish(e, "ended", "dismissed");
                break;
        }
        promote();
        reconcileHud();
        return false;
    }

    synchronized void back(CardSpec spec, long uptimeMs) {
        tick();
        if (focusOwner() != spec || uptimeMs - lastBackMs < 300) return;
        lastBackMs = uptimeMs;
        Entry e = active.get(spec.id);
        if (e.monitor != null) {
            lastMonitor = e.order;
            if (e.expanded) e.expanded = false;
            else if (e.monitor.withHud) closeHud();
            else {
                releasedThrough = serial;
                selectedOrder = -1;
                if (hudFocusOrder == e.order) hudFocusOrder = -1;
            }
            e.controls = false;
            reconcileHud();
            changed();
            return;
        }
        finish(e, "ended", "dismissed");
        promote();
        reconcileHud();
    }

    private void promote() {
        if (!interactive) return;
        if (in("queued").isEmpty()) return;
        Decision decision = new Decision();
        decision.promoteQueued();
        run(decision.changes);
    }

    synchronized void screen(boolean on) {
        if (interactive == on) return;
        interactive = on;
        if (!on) for (Entry e : active.values()) e.receipt = null;
        expire();
        if (on) {
            List<Entry> waiting = in("waiting");
            waiting.sort(NEXT);
            // Wake admits each waiting card as one step (PLAN-20261201-camera-link-lifecycle review fix).
            holding++;
            try {
                for (Entry e : waiting) {
                    Decision decision = new Decision();
                    decision.admit(e, e, true);
                    run(decision.changes);
                }
                promote();
            } finally { if (--holding == 0) settled(); }
        } else {
            closeHud();
            for (Entry e : new ArrayList<>(active.values())) {
                if (e.monitor != null && e.monitor.withHud) continue;
                if (!e.spec.sticky()) finish(e, "ended", "expired");
                else {
                    e.state = "waiting";
                    if (cameraOrder == e.order) camera.put("state", "waiting");
                    e.attached = false;
                    e.position = ++serial;
                }
            }
            List<Entry> wait = in("waiting");
            wait.sort(WEAKEST);
            for (int i = 0; i < wait.size() - 16; i++) finish(wait.get(i), "ended", "capped");
        }
        changed();
    }

    private void expire() {
        long now = clock.getAsLong();
        for (Entry e : new ArrayList<>(active.values())) {
            if (now >= e.deadline || e.shared != null && e.shared.expired(now))
                finish(e, "ended", e.spec.sticky() ? "capped" : "expired");
            else if (e.shared != null && e.shared.timedOut(now)) changed();
        }
        details.values().removeIf(d -> now >= d.until);
    }

    /** Advances showing monitors that rotate (PLAN-20261201-camera-wall). A manual press resets the timer. */
    private void rotate() {
        long now = clock.getAsLong();
        for (Entry e : new ArrayList<>(active.values())) {
            if (e.monitor == null || e.monitor.interval <= 0 || e.monitor.streams.size() < 2 || !"showing".equals(e.state))
                continue;
            if (e.shared != null && e.shared.busy()) continue;
            if (e.rotateAt == 0) {
                e.rotateAt = now + e.monitor.interval * 1000L;
                continue;
            }
            if (now < e.rotateAt) continue;
            Entry next = new Entry(e);
            next.streamDirection = 1;
            next.streamIndex = Math.floorMod(e.streamIndex + 1, e.monitor.streams.size());
            next.spec = e.monitor.streams.get(next.streamIndex).withId(e.spec.id);
            next.rotateAt = now + e.monitor.interval * 1000L;
            active.put(e.spec.id, next);
            if (next.spec.image != null) display.loadImage(next.spec);
            changed();
        }
    }

    synchronized void tick() {
        // A request may reach the service before delivery of the screen broadcast.
        screen(backend.screenOn());
        expire();
        rotate();
        promote();
        reconcileHud();
    }

    // Ordinary /announce cards keep their existing stopped outcome (cleared), but their
    // stop only owns the active spec. A separate spoken reservation may share its id.
    synchronized void clearOwned(CardSpec spec) {
        if (!owns(spec)) return;
        tick();
        if (!owns(spec)) return;
        finish(active.get(spec.id), "ended", "cleared");
        promote();
        reconcileHud();
    }

    synchronized boolean delete(String id) {
        tick();
        Entry e = active.get(id);
        boolean reserved = pending.remove(id) != null;
        if (e == null) {
            if (reserved && holding == 0) settled();
            return reserved;
        }
        finish(e, "ended", "cleared");
        promote();
        reconcileHud();
        return true;
    }

    synchronized int clear(Map<String, Object> doc) {
        boolean category = doc.containsKey("category");
        if (category == doc.containsKey("all") || !(category ? doc.get("category") instanceof String
                && ((String) doc.get("category")).matches("[a-z0-9_]{1,32}") : Boolean.TRUE.equals(doc.get("all"))))
            throw CardSpec.bad("json");
        tick();
        java.util.Set<String> cleared = new java.util.HashSet<>();
        pending.values().removeIf(r -> {
            if (category && !r.spec.category.equals(doc.get("category"))) return false;
            cleared.add(r.spec.id);
            return true;
        });
        for (Entry e : new ArrayList<>(active.values())) {
            if (!category || e.spec.category.equals(doc.get("category"))) {
                finish(e, "ended", "cleared");
                cleared.add(e.spec.id);
            }
        }
        promote();
        reconcileHud();
        if (holding == 0) settled(); // Cleared reservations change nothing on screen.
        return cleared.size();
    }

    Map<String, Object> detail(String id) { return detail(id, false); }

    // A legacy client may know an internal card ID from status. It never receives a phone answer.
    synchronized Map<String, Object> detail(String id, boolean phone) {
        tick();
        Entry e = active.get(id);
        if (e == null) {
            Detail d = details.get(id);
            if (d == null || d.phone != phone) throw new Api.Failure(404, "unknown card");
            return d.row;
        }
        if (e.spec.phoneReply != phone) throw new Api.Failure(404, "unknown card");
        Map<String, Object> row = e.answer();
        row.put("button", e.button);
        if (e.monitor != null) {
            row.put("stream_index", e.streamIndex);
            row.put("stream_count", e.monitor.streams.size());
            row.put("focused", focusOwner() == e.spec);
        }
        return row;
    }

    synchronized List<Map<String, Object>> rows() {
        tick();
        List<Map<String, Object>> rows = new ArrayList<>();
        for (Entry e : active.values()) rows.add(Json.fields("id", e.spec.id, "category", e.spec.category,
                "state", e.state, "priority", e.spec.priority, "remaining_s", e.deadline != Long.MAX_VALUE && "showing".equals(e.state)
                        ? Math.max(0, e.deadline - clock.getAsLong() + 999) / 1000 : null));
        return rows;
    }

    /** True iff any currently showing card carries a live video or camera wall. */
    synchronized boolean hasActiveVideo() {
        tick();
        for (Entry e : active.values()) {
            if ("showing".equals(e.state) && (e.spec.video != null || e.spec.wall != null)) return true;
        }
        return false;
    }

    synchronized Map<String, Object> status() {
        tick();
        int visible = showing().size();
        Map<String, Object> result = Json.fields("cards_visible", visible, "cards_queued", active.size() - visible,
                "hud_open", hudOpen, "last_card", last);
        List<Map<String, Object>> monitors = new ArrayList<>();
        for (Entry e : active.values()) {
            if (e.monitor != null) monitors.add(Json.fields("id", e.spec.id, "state", e.state,
                    "mode", e.monitor.mode, "managed", e.monitor.motionOwner != null,
                    "stream_index", e.streamIndex, "stream_count", e.monitor.streams.size()));
        }
        result.put("active_monitors", monitors);
        if (camera != null) result.put("last_camera", new LinkedHashMap<>(camera));
        return result;
    }
}
