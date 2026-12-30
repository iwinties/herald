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
    static final long MAX_AUDIO_HOLD_MS = 65000L;
    static final long AUDIO_HOLD_GRACE_MS = 3000L;

    interface Away {
        boolean active(String cardId);
        default boolean expired(String cardId, long showBefore, long wallNowSec) { return wallNowSec >= showBefore; }
        /** A clock that never jumps, in ms. */
        default long elapsedMs() { return 0; }
        void shown(String cardId);
        void ended(String cardId, String reason, String button);
    }

    interface Display {
        void changed();
        void loadImage(CardSpec spec);
        default void realCardRendered() {}
        default void settingsInterrupted() {}
        default void scrubPrivate() {}
        default void buttonConfirmed(CardSpec spec, int index, String receipt) {}
    }

    static final class Entry {
        CardSpec spec;
        final long accepted, order;
        /** Its place in line for the remote: the order it arrived with. An update of a camera keeps it. */
        long turn;
        String state, reason;
        long spaceUntil, retryAt;
        /** Monotonic ms until which an away card may hold its place without being on the screen. */
        long revealUntil;
        /** Monotonic ms until which this card waits for the screen it asked for; 0 without a wake. */
        long wakeUntil;
        Style appearance;
        long deadline, position, minimumDurationMs, waitUntil, audioHoldUntil;
        boolean quietFallback;
        boolean attached, expanded, userExpanded, controls;
        /** Parked: it stays on screen without the remote until someone asks for it. */
        boolean parked;
        /** The arrows of the open HUD were on this camera. It asks for nothing, and closing the HUD parks it. */
        boolean visited;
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
            this.position = this.turn = order;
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
            turn = e.turn;
            state = e.state;
            reason = e.reason;
            appearance = e.appearance;
            deadline = e.deadline;
            position = e.position;
            minimumDurationMs = e.minimumDurationMs;
            waitUntil = e.waitUntil;
            audioHoldUntil = e.audioHoldUntil;
            spaceUntil = e.spaceUntil;
            retryAt = e.retryAt;
            wakeUntil = e.wakeUntil;
            revealUntil = e.revealUntil;
            quietFallback = e.quietFallback;
            attached = e.attached;
            expanded = e.expanded;
            userExpanded = e.userExpanded;
            parked = e.parked;
            visited = e.visited;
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
            .thenComparingLong(e -> e.position);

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
    private long lastMonitor = -1;
    // A monitor takes its place in two steps; the HUD looks at the result, not in between.
    private boolean placing;
    private long lastBackMs = -300;
    private boolean interactive, hudOpen, hudPaused, hudPausedExpanded, hudEmpty;
    /** The camera the arrows gave the remote to in the open HUD, and the one that had it when the HUD paused. */
    private String hudCamera, hudPausedCamera;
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
        this.activeDnd = Boolean.TRUE.equals(settings.display().get("dnd"));
        viewing = new ViewingPolicy(null, Entitlements.memory(true), settings::hasCategory, clock, ViewingPolicy::wallMinute, events);
        tours = new CameraTours(null, Entitlements.memory(true), () -> safeProfiles(backend), settings, () -> viewing.elapsed(), events);
    }

    private static CameraProfiles safeProfiles(Backend backend) {
        if (backend == null) return null;
        try { return backend.cameraProfiles(); }
        catch (Api.Failure unavailable) { return null; }
    }

    private ViewingPolicy viewing;
    private CameraTours tours;
    private Auth clients;
    private Away away;
    synchronized void setAway(Away away) { this.away = away; }
    private String activeMode = "normal";
    private boolean activeDnd;
    private boolean modeChoices, tourChoices, suppressingTourFinish;
    PanelState panels;
    private java.util.function.Function<String,String> modeWord = key -> key;
    synchronized void viewingLabels(java.util.function.Function<String,String> word) { modeWord = word; }

    synchronized void configureViewing(Entitlements access, Auth auth) {
        viewing = new ViewingPolicy(null, access, settings::hasCategory, clock, ViewingPolicy::wallMinute, events);
        clients = auth;
    }
    synchronized void installViewing(ViewingPolicy policy, Auth auth) {
        viewing = policy;
        clients = auth;
        refreshViewing();
    }
    synchronized void configureTours(Entitlements access, Backend backend, Auth auth) {
        clients = auth;
        tours = new CameraTours(null, access, () -> safeProfiles(backend), settings, () -> viewing.elapsed(), events);
        CameraProfiles profiles = safeProfiles(backend);
        if (profiles != null) profiles.setOnRemoved(this::onCameraRemoved);
    }
    synchronized void installTours(CameraTours next, Auth auth) {
        tours = next;
        clients = auth;
    }
    synchronized CameraTours tours() { return tours; }
    synchronized void onCameraRemoved(String key) {
        tick();
        if (tours != null) tours.onCameraRemoved(this, key);
    }
    synchronized void tourStateChanged() { changed(); }
    synchronized ViewingPolicy viewing() { return viewing; }
    synchronized boolean guest() { return viewing.guest(); }
    synchronized boolean dndEnabled() {
        return Boolean.TRUE.equals(settings.display().get("dnd"));
    }
    synchronized String audioSilenceReason(boolean urgent) {
        if (guest()) return "privacy";
        if ("cinema".equals(activeMode) || "gaming".equals(activeMode) || "night".equals(activeMode)) {
            String allow = viewing.allowAudio(activeMode);
            if ("none".equals(allow)) return "quiet";
            if ("urgent".equals(allow) && !urgent) return "quiet";
        }
        if (dndEnabled() && !urgent) return "dnd";
        return null;
    }
    synchronized boolean silentAudio(boolean urgent) {
        return audioSilenceReason(urgent) != null;
    }
    synchronized boolean silent(CardSpec spec) {
        return silent(spec, false);
    }
    synchronized boolean silent(CardSpec spec, boolean urgent) {
        return audioSilenceReason(urgent || (spec != null && spec.immediate())) != null;
    }
    private boolean sensitive(CardSpec s) {
        return !s.redacted && (s.privateOrigin || s.image != null || s.video != null || s.wall != null
                || s.web != null || s.voice || "camera".equals(s.category) || "doorbell".equals(s.category)
                || viewing.privateCategory(s.category) || !ShowcasePolicy.realCard(s.id));
    }

    private CardSpec anonymous(CardSpec spec) {
        CardSpec copy = new CardSpec(Json.fields("id", spec.id, "title", "Private alert", "priority", spec.priority, "wake", spec.wake,
                "style", Json.fields("duration", 5, "focus", "never", "sound", "none", "label", "none",
                        "size", "small", "placement", "top_right")), settings, spec.phoneReply);
        copy.redacted = true;
        copy.owner = spec.owner;
        copy.showBefore = spec.showBefore;
        return copy;
    }

    synchronized void checkOwner(CardSpec spec) {
        Entry previous = active.get(spec.id);
        if (previous != null && previous.monitor != null && previous.monitor.isTour())
            throw new Api.Failure(409, "monitor conflict");
        if (previous != null && (previous.waitUntil > 0 || previous.spaceUntil > 0 || groups(previous) || spec.deferred()) && !previous.spec.owner.equals(spec.owner))
            throw new Api.Failure(409, "card owner conflict");
    }

    // Local focus belongs to an entry position, never a remotely supplied button or ID.
    private long reading = -1;
    private Map<String,Object> layoutPreset;
    synchronized Map<String,Object> safeArea() { return layoutPreset; }
    synchronized boolean needsSafePlacement(Entry e) {
        if (e.expanded && e.userExpanded) return false;
        return e.monitor == null && (layoutPreset != null || e.spec.deferred() || e.waitUntil > 0);
    }

    private boolean groups(Entry e) {
        return layoutPreset != null && Boolean.TRUE.equals(layoutPreset.get("stack")) &&
                e.monitor == null && e.spec.holdable() && !e.spec.immediate() && !e.spec.phoneReply &&
                !e.spec.owner.isEmpty() && ShowcasePolicy.realCard(e.spec.id);
    }
    private boolean together(Entry a, Entry b) {
        return groups(a) && groups(b) && a.spec.owner.equals(b.spec.owner) && a.spec.category.equals(b.spec.category);
    }
    private boolean ready(Entry e) {
        if ("showing".equals(e.state)) return true;
        if (!"queued".equals(e.state) || e.retryAt > viewing.elapsed()) return false;
        if (e.waitUntil == 0 || e.attached) return true;
        String p = viewing.playback();
        return "paused".equals(p) || "stopped".equals(p) && !"on_pause".equals(e.spec.delivery);
    }

    synchronized int stackCount(Entry top) {
        int count = 0;
        if (groups(top)) for (Entry e : active.values())
            if (e != top && "queued".equals(e.state) && together(top, e) && ready(e)) count++;
        return count;
    }
    synchronized boolean pill(Entry e) {
        return "gaming".equals(activeMode) && e.monitor == null && e.position != reading;
    }
    synchronized boolean reading(Entry e) { return e.position == reading; }
    synchronized boolean reading() { return reading >= 0; }
    private List<Entry> activity() {
        List<Entry> items = new ArrayList<>();
        for (Entry top : in("showing")) {
            if (top.monitor != null || !(pill(top) || reading(top) || stackCount(top) > 0)) continue;
            items.add(top);
            for (Entry e : in("queued")) if (together(top, e) && ready(e)) items.add(e);
        }
        items.sort(NEXT);
        return items;
    }
    synchronized int blockedCount() {
        int count = 0;
        for (Entry e : active.values()) if ("no_safe_slot".equals(e.reason)) count++;
        return count;
    }
    synchronized String activityLabel() {
        if (!hudOpen || guest()) return null;
        List<Entry> items = activity();
        if (items.isEmpty()) return null;
        for (int i = 0; i < items.size(); i++) if (reading(items.get(i)))
            return "Activity " + (i + 1) + "/" + items.size() + (items.size() > 1 ? " · Next" : " · Back");
        return "Activity · " + items.size();
    }

    // '@' is outside the wire key alphabet. Local rows never enter the chip store or its action queue.
    static Map<String,Object> localRow(String id, String label, String action) {
        Map<String,Object> row = Json.fields("id", id, "text", label, "color", "#FFFFFF", "icon", "none",
                "position", "top", "priority", "high", "visibility", "on_demand");
        if (action != null) row.put("button", Json.fields("id", "open", "label", action));
        return row;
    }
    synchronized List<Map<String,Object>> withLocalRows(List<Map<String,Object>> rows) {
        if (!hudOpen || guest()) return rows;
        List<Map<String,Object>> result = new ArrayList<>(rows);
        if (tourChoices && tours != null) {
            result.clear();
            String activeTourId = tours.activeId();
            if (!activeTourId.isEmpty()) {
                String st = tours.activeState();
                if ("running".equals(st)) result.add(localRow("@tour.pause", "Pause · " + tours.activeLabel(), "Pause"));
                else if ("paused".equals(st) && tours.paid()) result.add(localRow("@tour.resume", "Resume · " + tours.activeLabel(), "Resume"));
                result.add(localRow("@tour.prev", "Previous camera", "Prev"));
                result.add(localRow("@tour.next", "Next camera", "Next"));
                result.add(localRow("@tour.stop", "Stop · " + tours.activeLabel(), "Stop"));
            }
            if (tours.paid() && !tours.activeIsDynamic()) {
                for (CameraTours.Tour t : tours.catalog()) {
                    result.add(localRow("@tour.start." + t.id + "." + tours.revision(), t.name,
                            t.id.equals(activeTourId) ? "Restart" : "Start"));
                    result.add(localRow("@tour.test." + t.id + "." + tours.revision(), t.name + " · Test", "12s"));
                }
            }
            result.add(localRow("@tour.back", "Back", "HUD"));
            return result;
        }
        if (viewing.paid()) {
            Map<String,Object> s = viewing.state("");
            if (modeChoices) {
                result.clear();
                for (String m : java.util.Arrays.asList("normal", "auto", "cinema", "gaming", "night", "guest"))
                    result.add(localRow("@mode." + m + "." + s.get("revision"), modeWord.apply(m),
                            modeWord.apply("guest".equals(m) ? "hide" : "choose")));
                return result;
            }
            if (panels != null && panels.rows(result)) return result;
            result.add(localRow("@viewing", HudNav.modeLabel(modeWord.apply("mode"), modeWord.apply((String)s.get("mode")),
                    (String)s.get("mode_source"), modeWord.apply("auto")), modeWord.apply("choose")));
        }
        if (tours != null && tours.hasHudContent(false)) {
            if (!tours.activeId().isEmpty()) {
                result.add(localRow("@tours", "Tour · " + tours.activeLabel() + " · " + tours.activeState(), "Controls"));
            } else {
                result.add(localRow("@tours", "Tours · " + tours.count(), "Start"));
            }
        }
        String label = activityLabel();
        if (label != null) result.add(localRow("@activity", label, "View one alert at a time · Back to collapse"));
        int count = blockedCount();
        if (count > 0) result.add(localRow("@pending", "Waiting for space · " + count, null));
        return result;
    }
    synchronized boolean localAction(String key) {
        if (!hudOpen || guest()) return false;
        if ("@activity".equals(key)) return nextActivity();
        if (tours != null && (key.equals("@tours") || key.startsWith("@tour."))) {
            return localTourAction(key);
        }
        if (!viewing.paid()) return false;
        if (key.startsWith("@panel") && !modeChoices && panels != null) return panels.press(key);
        if ("@viewing".equals(key) && !modeChoices) {
            tourChoices = false;
            modeChoices = true;
            changed();
            return true;
        }
        if (!modeChoices) return false;
        Object revision = viewing.state("").get("revision");
        modeChoices = false;
        for (String m : ViewingPolicy.MODES) if (("@mode." + m + "." + revision).equals(key)) {
            try {
                viewing.put(Json.fields("selection", m, "revision", revision));
                tick();
                changed();
                return true;
            } catch (Api.Failure failed) { break; }
        }
        changed();
        return false;
    }
    private boolean localTourAction(String key) {
        if ("@tours".equals(key)) {
            if (!tours.hasHudContent(false)) return false;
            modeChoices = false;
            tourChoices = true;
            changed();
            return true;
        }
        if ("@tour.back".equals(key)) {
            tourChoices = false;
            changed();
            return true;
        }
        try {
            if (key.startsWith("@tour.start.") || key.startsWith("@tour.test.")) {
                if (!tourChoices) return false;
                String[] parts = key.split("\\.", -1);
                if (parts.length != 4 || !String.valueOf(tours.revision()).equals(parts[3])) {
                    changed();
                    return false;
                }
                tours.run(Json.fields("id", parts[2], "action", parts[1]), null, this);
                tourChoices = false;
                changed();
                return true;
            }
            String activeId = tours.activeId();
            if (activeId.isEmpty()) { tourChoices = false; changed(); return false; }
            if ("@tour.pause".equals(key)) {
                tours.run(Json.fields("id", activeId, "action", "pause"), null, this);
                changed();
                return true;
            }
            if ("@tour.resume".equals(key)) {
                tours.run(Json.fields("id", activeId, "action", "resume"), null, this);
                changed();
                return true;
            }
            if ("@tour.prev".equals(key)) {
                tours.run(Json.fields("id", activeId, "action", "previous"), null, this);
                changed();
                return true;
            }
            if ("@tour.next".equals(key)) {
                tours.run(Json.fields("id", activeId, "action", "next"), null, this);
                changed();
                return true;
            }
            if ("@tour.stop".equals(key)) {
                tours.run(Json.fields("id", activeId, "action", "stop"), null, this);
                tourChoices = false;
                changed();
                return true;
            }
        } catch (Api.Failure refused) {
            tourChoices = false;
            changed();
            return false;
        }
        return false;
    }

    // Switch without finishing the previous card. Reading does not buy a new display duration.
    private void reveal(Entry target) {
        if (!"queued".equals(target.state) || !ready(target)) return;
        for (Entry top : in("showing")) if (together(top, target)) {
            withdraw(top);
            Decision decision = new Decision();
            decision.admit(target, target, interactive);
            run(decision.changes);
            return;
        }
    }
    synchronized boolean nextActivity() {
        tick();
        if (!hudOpen || guest()) return false;
        List<Entry> items = activity();
        if (items.isEmpty()) return false;
        int i = 0;
        while (i < items.size() && !reading(items.get(i))) i++;
        if (i == 0 && items.size() == 1) return collapseActivity();
        Entry next = items.get(i == items.size() ? 0 : (i + 1) % items.size());
        reveal(next);
        Entry live = active.get(next.spec.id);
        if (live == null || !"showing".equals(live.state)) return false;
        reading = live.position;
        changed();
        return true;
    }
    /** Back in the HUD goes one step back first: from the mode or tour choices, or from the alert being read. */
    synchronized boolean collapseActivity() {
        if (modeChoices || tourChoices) {
            modeChoices = tourChoices = false;
            changed();
            return true;
        }
        if (!reading()) return false;
        List<Entry> items = activity();
        reading = -1;
        for (Entry item : items) {
            if (!groups(item)) continue;
            boolean first = true;
            for (Entry other : items) {
                if (other == item) break;
                if (together(item, other)) { first = false; break; }
            }
            if (first) reveal(item);
        }
        changed();
        return true;
    }

    synchronized void noSafeSlot(CardSpec spec) {
        Entry e = active.get(spec.id);
        if (e == null || e.spec != spec || !"showing".equals(e.state) || !needsSafePlacement(e)) return;
        if (e.spec.showBefore > 0 && !e.attached) {
            // The inbox keeps this card and offers it again within a minute. Cards from home go on meanwhile.
            finish(e, "skipped", "no_safe_slot");
            promote();
            reconcileHud();
            return;
        }
        if (in("queued").size() >= 32) { finish(e, "skipped", "no_safe_slot"); return; }
        if (!e.attached) {
            if (e.spaceUntil == 0) e.spaceUntil = viewing.elapsed() + spec.waitSeconds * 1000L;
            e.deadline = Long.MAX_VALUE;
        }
        if (reading(e)) reading = -1;
        e.reason = "no_safe_slot";
        e.retryAt = viewing.elapsed() + 1000;
        withdraw(e);
    }

    private void refreshViewing() {
        if (clients != null) viewing.checkPublisher(clients::mayPublish);
        backend.refreshViewing(viewing);
        String next = viewing.mode();
        Map<String,Object> preset = viewing.preset(next);
        boolean dnd = dndEnabled();
        boolean dndEnabledNow = dnd && !activeDnd;
        activeDnd = dnd;
        boolean modeChanged = !next.equals(activeMode);
        boolean switched = modeChanged || !java.util.Objects.equals(preset, layoutPreset);
        if (switched) reading = -1;
        layoutPreset = preset;
        activeMode = next;
        if (guest()) {
            if (switched) display.scrubPrivate();
            last = null;
            camera = null;
            cameraOrder = -1;
            details.clear();
            pending.clear();
            if (hudOpen || hudPaused) closeHud();
            if (tours != null) tours.tick(this);
            for (Entry entry : new ArrayList<>(active.values()))
                if (entry.monitor != null || sensitive(entry.spec))
                    finish(entry, "skipped", "privacy");
        }
        if (switched || dndEnabledNow) {
            if (audioSilenceReason(true) != null) backend.silenceForViewing(true);
            else if (audioSilenceReason(false) != null) backend.silenceForViewing(false);
        }
        if (!switched) return;
        for (Entry entry : active.values()) {
            if (modeChanged) {
                entry.userExpanded = false;
                if (needsSafePlacement(entry)) entry.expanded = false;
            }
            if (!"showing".equals(entry.state)) continue;
            appearance(entry);
            if ("night".equals(next) && !entry.spec.sticky()
                    && (entry.spec.showBefore == 0 || entry.attached)
                    && entry.audioHoldUntil == 0 && entry.minimumDurationMs == 0)
                entry.deadline = Math.min(entry.deadline, clock.getAsLong() + 6000L);
        }
        changed();
    }

    private void appearance(Entry e) {
        Map<String,Object> s = e.spec.style.fields;
        boolean night = "night".equals(activeMode)
                || night(settings.display(), clock.getAsLong()) && "dim".equals(s.get("night"));
        boolean gaming = "gaming".equals(activeMode);
        boolean compact = gaming || e.quietFallback || "cinema".equals(activeMode) && "doorbell".equals(e.spec.category);
        Map<String,Object> patch = Json.fields();
        if (night) patch.putAll(Json.fields("opacity", 5 * Math.round((int)s.get("opacity") * .6f / 5),
                "size", smaller(s.get("size")), "text_size", smaller(s.get("text_size"))));
        if (compact) {
            patch.putAll(Json.fields("size", "small", "placement", "top_right", "focus", "never"));
            e.expanded = false;
            e.userExpanded = false;
        }
        if ((night || compact) && !"auto".equals(s.get("width"))) patch.put("width", LookFields.smaller(s.get("width")));
        if (gaming) patch.put("corner", "pill");
        e.spec.forceMute = guest() || pill(e) || silent(e.spec, false) || (e.monitor != null && e.monitor.isTour());
        if (e.spec.forceMute) patch.putAll(Json.fields("audio_focus", "none", "sound", "none",
                "focus_while_shown", false, "video_sound", "off"));
        e.appearance = patch.isEmpty() ? e.spec.style : e.spec.style.merge(patch, "style");
    }

    // Evaluated only after privacy, ownership and the existing screen and quiet guards.
    private boolean waitForPlayer(Entry e, Entry previous) {
        CardSpec s = e.spec;
        if (e.attached || s.immediate() || !s.holdable() || "now".equals(s.delivery)) return false;
        String player = viewing.playback();
        if (e.waitUntil == 0) {
            if (s.delivery == null) {
                if (!"cinema".equals(activeMode)) return false;
                if (player == null) { e.quietFallback = true; appearance(e); return false; }
                if (!"playing".equals(player)) return false;
            } else if (player == null && (previous == null || previous.waitUntil == 0)) {
                throw new Api.Failure(409, "playback unavailable");
            }
            e.waitUntil = viewing.elapsed() + 1000L * s.waitSeconds;
            if (previous != null && previous.waitUntil > 0) {
                e.waitUntil = Math.min(e.waitUntil, previous.waitUntil);
                e.position = previous.position;
            }
            e.deadline = Long.MAX_VALUE;
        }
        return !"paused".equals(player) && ("on_pause".equals(s.delivery) || !"stopped".equals(player));
    }

    private long duration(Entry e) {
        long base = 1000L * (int) e.spec.style.fields.get("duration");
        if ("night".equals(activeMode)) base = Math.min(base, 6000L);
        return Math.max(e.minimumDurationMs, base);
    }

    private int setting(String key) { return (int) settings.display().get(key); }
    private String hudOnCard() { return (String) settings.display().get("hud_on_card"); }

    /** The camera registry's receiver run this board belongs to (WebRtcSessions.reset precedes each board). */
    private final long registry = WebRtcSessions.generation();

    /** Above zero while a multi-step change runs, so a card leaving and re-entering keeps its tokens. */
    private int holding;

    /** Redraws, and tells each paired client which of its camera tokens no card can use any more. */
    private void changed() {
        if (interruptsSettings()) display.settingsInterrupted();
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
            Object mode = e.appearance.fields.get("audio_focus");
            if (Boolean.TRUE.equals(e.appearance.fields.get("focus_while_shown")) && !"none".equals(mode))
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
        if (guest() && sensitive(e.spec)) return "privacy";
        if (!screenOn) {
            // Only a card that would really show may turn the TV on.
            if (e.spec.wake && !e.spec.deferred() && backend.canWake() && "showing".equals(eligibility(e, true))) {
                e.wakeUntil = viewing.elapsed() + WAKE_WAIT_MS;
                return "waiting";
            }
            return e.spec.sticky() ? "waiting" : "screen_off";
        }
        // The screen is on. If someone turns it off now, this card must not turn it on again.
        e.wakeUntil = 0;
        Map<String, Object> s = e.spec.style.fields;
        boolean night = night(settings.display(), clock.getAsLong());
        if (e.spec.rank() < 3) {
            if (Boolean.FALSE.equals(s.get("show_here"))) return "hidden";
            boolean hudMonitorOpen = e.monitor != null && e.monitor.withHud && hudOpen;
            if (Boolean.TRUE.equals(settings.display().get("dnd")) && !hudMonitorOpen) return "dnd";
            if (night && "hide".equals(s.get("night"))) return "night";
            if ("skip".equals(s.get("over_playback")) && backend.soundPlaying()) return "over_playback";
        }
        appearance(e);
        return "showing";
    }

    private static final long WAKE_WAIT_MS = 15_000, WAKE_AGAIN_MS = 10_000, REVEAL_WAIT_MS = 10_000;
    private long awayElapsed() { return away == null ? 0 : away.elapsedMs(); }
    private long lastWake = Long.MIN_VALUE;

    /** One start serves every card that waits for the screen. A start that did nothing is repeated once. */
    private void wake() {
        if (interactive) return;
        long now = viewing.elapsed();
        boolean asked = false;
        for (Entry e : in("waiting")) {
            if (e.wakeUntil == 0) continue;
            if (now < e.wakeUntil) { asked = true; continue; }
            e.wakeUntil = 0;
            // A card that stays open keeps waiting for the screen, as without a wake.
            if (!e.spec.sticky()) finish(e, "skipped", "screen_off");
        }
        if (!asked || lastWake != Long.MIN_VALUE && now - lastWake < WAKE_AGAIN_MS) return;
        lastWake = now;
        backend.wake();
    }

    private static String smaller(Object value) {
        if ("xlarge".equals(value) || "full".equals(value)) return "large";
        if ("large".equals(value)) return "medium";
        return "small";
    }

    private void event(Entry e, String type, Map<String, Object> fields) {
        fields.put("id", e.spec.id);
        cameraEvent(e, "card." + type, fields);
        if (!guest()) last = Json.fields("id", e.spec.id, "category", e.spec.category, "state", e.state);
    }

    private void finish(Entry e, String state, String reason) {
        finish(e, state, reason, clock.getAsLong() + 600000);
    }

    private void finish(Entry e, String state, String reason, long until) {
        active.remove(e.spec.id);
        if (reading(e)) reading = -1;
        e.state = state;
        e.reason = reason;
        e.deadline = until;
        // History carries only public detail, never a retained spec or image payload.
        if (cameraOrder == e.order) {
            camera.put("state", state);
            camera.put("reason", reason);
        }
        if (!guest()) remember(e);
        if (tours != null && !suppressingTourFinish && e.monitor != null && e.monitor.isTour()) {
            tours.onTourCardFinished(e.spec.id, reason);
        }
        if (e.spec.showBefore > 0 && away != null) {
            away.ended(e.spec.id, reason, "button".equals(reason) ? e.button : null);
        }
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

    /** True when the entry is still active, showing, and bound to the exact spec built for its window. */
    synchronized boolean comesUp(Entry e, CardSpec spec) {
        return e != null && spec != null && e.spec == spec
                && active.get(spec.id) == e && "showing".equals(e.state);
    }

    /** Final pre-presentation check for unattached away cards (expiry, link/pairing still active, board holds). */
    synchronized boolean mayPresent(CardSpec spec) {
        if (spec == null || spec.showBefore == 0) return true;
        Entry e = active.get(spec.id);
        if (e == null || e.spec != spec) return false;
        if (e.attached) return true;
        if (!"showing".equals(e.state)) return false;
        if (expiredHold(e)) {
            promote();
            reconcileHud();
            return false;
        }
        return owns(spec) && "showing".equals(e.state);
    }

    /** Drops an away card from the board; used for cancels, expired waits, ended plans, and ended links. */
    synchronized void dropAway(String id, boolean evenIfShown) {
        Entry e = active.get(id);
        if (e == null || e.spec.showBefore == 0) return;
        if (!evenIfShown && e.attached) return;
        finish(e, "ended", "cleared");
        promote();
        reconcileHud();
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
            if (old != null && !reconsider && together(e, old)) {
                e.position = old.position;
                e.spaceUntil = old.spaceUntil;
                e.retryAt = old.retryAt;
                if (e.retryAt > 0) e.reason = old.reason;
            }
            if ("showing".equals(state) && (waitForPlayer(e, old) || e.retryAt > viewing.elapsed()
                    || (e.waitUntil > 0 || e.spaceUntil > 0 || layoutPreset != null && unseen(e))
                    && visible.size() >= setting("max_visible"))) state = "queued";
            if ("showing".equals(state)) {
                Object mode = e.spec.style.fields.get("stacking");
                boolean urgent = layoutPreset != null && e.spec.immediate();
                if (urgent || "queue".equals(mode) && e.spec.immediate()
                        && (e.spec.urgent || e.spec.deferred() || !"normal".equals(activeMode))) mode = "stack";
                // It may find no safe place, and then the card it replaced would be gone for nothing.
                if (layoutPreset != null && e.spec.showBefore > 0 && !e.attached && "replace".equals(mode)) mode = "queue";
                for (Entry v : visible) {
                    if (!v.spec.category.equals(e.spec.category)) continue;
                    if (together(e, v)) { state = "queued"; break; }
                    if (groups(e) && groups(v)) continue;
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
                        Entry weakest = null;
                        boolean isTour = e.monitor != null && e.monitor.isTour();
                        for (Entry candidate : visible) {
                            if (isTour && (candidate.monitor != null || reading(candidate) || candidate.spec.rank() == 3)) continue;
                            if (urgent && (candidate.monitor != null || candidate.spec.immediate()
                                    || reading(candidate) || candidate.spec == focusOwner())) continue;
                            weakest = candidate;
                            break;
                        }
                        if (isTour && weakest == null) throw new Api.Failure(409, "monitor conflict");
                        if (weakest == null || urgent && in(view, "queued").size() >= 32) {
                            e.reason = "no_safe_slot";
                            if (e.spaceUntil == 0) e.spaceUntil = viewing.elapsed() + e.spec.waitSeconds * 1000L;
                            state = "queued";
                            break;
                        }
                        visible.remove(weakest);
                        if (weakest.spec.rank() == 3) {
                            if (isTour) throw new Api.Failure(409, "monitor conflict");
                            state = "queued";
                            break;
                        }
                        victims.add(weakest);
                    }
                }
                if ("showing".equals(state) && unseen(e) && glowOnly(e) && !glowFree(e, visible)) {
                    // Nobody would see it, so nobody makes room for it. The inbox offers it again within a minute.
                    victims.clear();
                    state = "no_safe_slot";
                }
            }
            if ("queued".equals(state) && groups(e) && e.spaceUntil == 0 && !e.attached) {
                e.spaceUntil = viewing.elapsed() + e.spec.waitSeconds * 1000L;
                e.deadline = Long.MAX_VALUE;
            }
            if ("queued".equals(state) || "waiting".equals(state)) {
                List<Entry> peers = in(view, state);
                peers.remove(old);
                if ("queued".equals(state)) for (Entry preparing : visible)
                    if (preparing.waitUntil > 0) peers.add(preparing);
                if (peers.size() >= ("waiting".equals(state) ? 16 : 32)) throw new Api.Failure(429, "too many cards");
                victims.clear();
            }
            boolean update = !reconsider && e.waitUntil == 0 && old != null && "showing".equals(old.state)
                    && "showing".equals(state) && e.spec.category.equals(old.spec.category);
            if (reconsider && "queued".equals(state) && state.equals(old.state)) return;
            String id = e.spec.id;
            view.remove(id);
            changes.add(() -> { active.remove(id); details.remove(id); });
            for (Entry v : victims) {
                if (layoutPreset != null && e.spec.immediate() && !v.spec.immediate() && v.monitor == null
                        && in(view, "queued").size() < 32) {
                    Entry yielded = new Entry(v);
                    yielded.state = "queued";
                    yielded.spec = v.spec.withId(v.spec.id);
                    if (!v.attached && yielded.spaceUntil == 0)
                        yielded.spaceUntil = viewing.elapsed() + v.spec.waitSeconds * 1000L;
                    view.put(v.spec.id, yielded);
                    changes.add(() -> { active.put(v.spec.id, yielded); changed(); });
                } else if (v.monitor == null || !v.monitor.withHud) end(v, "ended", "replaced");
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
                if (e.spec.showBefore > 0 && !e.attached) e.revealUntil = awayElapsed() + REVEAL_WAIT_MS;
                if (!e.spec.sticky() && e.spec.showBefore == 0 && e.waitUntil == 0 && e.spaceUntil == 0 && !e.attached) e.deadline = clock.getAsLong() + duration(e);
                if (update) {
                    e.position = old.position;
                    e.attached = old.attached;
                }
            }
            Entry admitted = e;
            view.put(id, admitted);
            changes.add(() -> {
                active.put(id, admitted);
                wake();
                if ("showing".equals(admitted.state) && (admitted.waitUntil > 0 || admitted.spaceUntil > 0) && admitted.spec.image != null
                        && !admitted.spec.image.containsKey("icon")) display.loadImage(admitted.spec);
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

    synchronized Transition prepare(CardSpec input, long minimumDurationMs) {
        tick();
        checkOwner(input);
        if (input.deferred() && !viewing.paid()) throw new Api.Failure(402, "Herald Pro required for deferred delivery");
        CardSpec spec = guest() && sensitive(input) && input.rank() >= 2 ? anonymous(input) : input;
        if (!backend.overlayAllowed() && !(guest() && sensitive(spec))) throw new Api.Failure(409, "overlay not allowed");
        Entry old = active.get(spec.id);
        Entry e = new Entry(spec, clock.getAsLong(), serial + 1, setting("sticky_cap"));
        e.minimumDurationMs = minimumDurationMs;
        Decision decision = new Decision();
        decision.changes.add(() -> { serial = e.order; pending.remove(spec.id); });
        decision.changes.add(() -> {
            if (spec.video != null && !guest()) {
                cameraOrder = e.order;
                camera = Json.fields("state", e.state, "preview", spec.image == null ? "none" : "offered",
                        "timestamped_preview", spec.previewTimestamp > 0);
            } else if (old != null && old.order == cameraOrder) {
                camera.put("state", "ended");
                camera.put("reason", "replaced");
            }
        });
        decision.admit(e, old, interactive);
        if (e.waitUntil == 0 && e.spaceUntil == 0 && spec.image != null && !spec.image.containsKey("icon") && decision.view.containsKey(spec.id))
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

    synchronized long holdAudio(CardSpec spec, long maxHoldMs) {
        if (spec == null || spec.sticky()) return -1;
        Entry e = active.get(spec.id);
        if (e == null || e.spec != spec || !"showing".equals(e.state)) return -1;
        long bounded = Math.max(0L, Math.min(maxHoldMs, MAX_AUDIO_HOLD_MS));
        e.audioHoldUntil = Math.max(e.audioHoldUntil, clock.getAsLong() + bounded);
        return e.order;
    }

    synchronized void releaseAudioHold(String id, long order, long graceMs) {
        if (id == null || order <= 0) return;
        Entry e = active.get(id);
        if (e == null || e.order != order || !"showing".equals(e.state)) return;
        if (e.audioHoldUntil == 0) return;
        e.audioHoldUntil = 0;
        if (e.spec.sticky()) return;
        long now = clock.getAsLong();
        long next = Math.max(e.deadline, now + Math.max(0L, graceMs));
        if ("night".equals(activeMode)) {
            long remaining = next - now;
            if (remaining > 6000L) next = now + 6000L;
        }
        e.deadline = next;
    }

    synchronized void attached(CardSpec spec, long addedAt) {
        Entry e = active.get(spec.id);
        if (!owns(spec) || !"showing".equals(e.state)) return;
        if (e.attached) { e.reason = null; e.retryAt = 0; return; }
        e.reason = null;
        e.retryAt = 0;
        if (e.waitUntil > 0 || e.spaceUntil > 0) {
            if (spec.showBefore == 0 && expiredHold(e)) return;
            e.spaceUntil = 0;
            e.waitUntil = 0;
            if (!spec.sticky()) e.deadline = clock.getAsLong() + duration(e);
            else {
                Object override = spec.style.fields.get("sticky_cap");
                int cap = override instanceof Integer ? (int)override : setting("sticky_cap");
                if (cap > 0) e.deadline = clock.getAsLong() + cap * 1000L;
            }
        } else if (spec.showBefore > 0 && !spec.sticky()) {
            e.deadline = clock.getAsLong() + duration(e);
        }
        e.attached = true;
        if (spec.showBefore > 0 && away != null) away.shown(spec.id);
        if (!guest() && ShowcasePolicy.realCard(spec.id)) display.realCardRendered();
        changed();
        long ms = Math.max(0, addedAt - e.accepted);
        if (cameraOrder == e.order) camera.putIfAbsent("display_ms", ms);
        event(e, "shown", Json.fields("category", spec.category, "ms", ms));
        String sound = (String) e.appearance.fields.get("sound");
        if (!sound.equals("none")) backend.playCardSound(sound, (int) e.appearance.fields.get("sound_volume"),
                (String) e.appearance.fields.get("audio_focus"), spec.immediate());
        if (spec.showBefore > 0) reconcileHud(); // Only now it can take the remote from the open HUD.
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
        if (tours != null && e.monitor != null && e.monitor.isTour() && !e.monitor.tourTest) {
            tours.onFeedOutcome(this, e.spec.id, e.streamIndex, state);
        }
        return ms;
    }

    /** Records that the visible feed's first frame was served by a warm standby player. */
    synchronized void videoWarmHit(CardSpec spec, boolean wasReady) {
        Entry e = active.get(spec.id);
        if (e == null || e.spec != spec || !"showing".equals(e.state)) return;
        if (cameraOrder == e.order && camera != null) {
            camera.put("warm_hit", true);
            camera.put("warm_ready", wasReady);
        }
    }

    boolean pauseToUseButtons() {
        return Boolean.FALSE.equals(settings.display().get("focus_while_playing")) && backend.soundPlaying();
    }

    synchronized CardSpec focusOwner() { return focusOwner(false); }

    /** Who has the remote, or who would get it with every small camera parked. */
    private CardSpec focusOwner(boolean camerasParked) {
        if (!interactive || pauseToUseButtons()) return null;
        Entry newest = null, selected = null, expanded = null;
        if (reading() && hudOpen) for (Entry e : active.values())
            if (reading(e) && usable(e)) return e.spec;
        for (Entry e : active.values()) {
            if (!usable(e) || e.parked && e.order != selectedOrder || camerasParked && small(e)) continue;
            if (pill(e) || layoutPreset != null && hudOpen && e.monitor == null) continue;
            if ("never".equals(e.appearance.fields.get("focus")) && e.order != selectedOrder) continue;
            // In a safe layout the first active control keeps focus until deliberate navigation or removal.
            if (newest == null || (layoutPreset != null ? e.position < newest.position : e.turn > newest.turn)) newest = e;
            if (e.expanded && !needsSafePlacement(e) && (expanded == null || e.turn > expanded.turn)) expanded = e;
            if (e.order == selectedOrder) selected = e;
        }
        if (expanded != null) {
            if (expanded.monitor != null && expanded.monitor.withHud && "keep".equals(hudOnCard())
                    && newest != null && newest != expanded && newest.turn > newestAtSelection)
                return newest.spec;
            return expanded.spec;
        }
        if (selected != null && (layoutPreset != null || newest.turn <= newestAtSelection)) return selected.spec;
        return newest == null ? null : newest.spec;
    }

    /** A card from away that is not on the screen yet. It takes neither the remote nor a place from the cards there. */
    private static boolean unseen(Entry e) { return e.spec.showBefore > 0 && !e.attached; }

    private static boolean glowOnly(Entry e) { return "edge_glow".equals(e.appearance.fields.get("layout")); }

    /** EdgeGlowOverlay draws one glow, the strongest and then the newest, and none beside the pairing window. */
    private boolean glowFree(Entry e, List<Entry> others) {
        if (backend.pairingVisible()) return false;
        for (Entry v : others) {
            Map<String,Object> look = v.appearance.fields;
            if (!"none".equals(SurfaceStyle.edgeGlowMode((String)look.get("layout"), (String)look.get("edge_glow")))
                    && (v.spec.rank() > e.spec.rank() || v.spec.rank() == e.spec.rank() && v.order > e.order)) return false;
        }
        return true;
    }

    private static boolean usable(Entry entry) {
        // A glow has no window, so nobody can press its buttons.
        return entry != null && !unseen(entry) && !(entry.spec.showBefore > 0 && glowOnly(entry))
                && (entry.shared == null || !entry.shared.busy())
                && "showing".equals(entry.state) && !entry.spec.buttons.isEmpty()
                && "auto".equals(entry.spec.style.fields.get("focus"));
    }

    private Entry hudMonitor() {
        for (Entry e : active.values()) if (e.monitor != null && e.monitor.withHud) return e;
        return null;
    }

    synchronized boolean hudOpen() { return hudOpen; }

    /**
     * The camera or card that has the remote in the open HUD, or null while the chips have it: the arrows reached it,
     * it fills the screen, or it arrived and hud_on_card kept the HUD open beside it.
     */
    synchronized String hudCamera() {
        CardSpec owner = hudOpen ? focusOwner() : null;
        Entry e = owner == null ? null : active.get(owner.id);
        if (e == null || reading(e)) return null;
        return owner.id.equals(hudCamera) || e.expanded || cardHasFocus(hudMonitor()) ? owner.id : null;
    }

    /**
     * The open HUD is on the screen. Without a chip to select (empty) it leaves only its camera to control.
     * True when that gives the camera the remote.
     */
    synchronized boolean hudDrawn(boolean empty) {
        hudEmpty = hudOpen && empty;
        if (!hudEmpty || hudCamera() != null) return false;
        CardSpec owner = focusOwner();
        Entry e = owner == null ? lastCamera() : active.get(owner.id);
        if (e == null || !canFocusMonitor(e.spec.id)) return false;
        reach(e);
        return true;
    }

    /** Arrows in the open HUD can move focus to this camera. */
    synchronized boolean canFocusMonitor(String id) {
        Entry e = active.get(id);
        return e != null && e.monitor != null && !e.monitor.tourTest && !e.expanded && !pill(e) && usable(e);
    }
    synchronized boolean interruptsSettings() {
        if (guest() || hudOpen || hudPaused) return true;
        for (Entry e : active.values()) if (!"hidden".equals(e.state)) return true;
        return false;
    }

    /** An update now would cut off something Herald shows or plays. Public in /v1/info: never other apps or the screen. */
    synchronized boolean busy() {
        if (hudOpen || backend.pairingVisible() || backend.audioBusy()) return true;
        for (Entry e : active.values()) if (!"hidden".equals(e.state)) return true;
        return false;
    }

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
        if (guest()) return java.util.Collections.emptyList();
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
        return panels != null && panels.visible() || !activity().isEmpty() || blockedCount() > 0 || monitor != null
                || Boolean.TRUE.equals(settings.display().get("clock_enabled")) || backend.hasHudChips()
                || (tours != null && tours.hasHudContent(guest())) || lastCamera() != null;
    }

    private String hudHardBlocker(Entry monitor) {
        if (guest()) return "privacy";
        if (!interactive) return "screen off";
        if (!backend.overlayAllowed()) return "overlay not allowed";
        if (backend.pairingVisible() || pauseToUseButtons()) return "HUD focus unavailable";
        return hudContent(monitor) ? null : "HUD is empty";
    }

    private boolean cardHasFocus(Entry monitor) {
        if (hudOpen && monitor != null && monitor.expanded) {
            for (Entry e : active.values()) if (e != monitor && !e.parked && e.turn > newestAtSelection && usable(e))
                return true;
        }
        CardSpec owner = focusOwner();
        Entry e = owner == null ? null : active.get(owner.id);
        return e != null && e != monitor && !reading(e) && !(hudOpen && e.visited && small(e));
    }

    private String hudBlocker(Entry monitor) {
        String hard = hudHardBlocker(monitor);
        if (hard != null) return hard;
        // A small camera only borrows the remote: opening the HUD parks it. A card waits for an answer.
        if (cardHasFocus(monitor) && focusOwner(true) != null) return "another card has focus";
        return null;
    }

    private static boolean small(Entry e) { return e.monitor != null && !e.expanded; }

    /**
     * Leaves every camera on screen without the remote, so the program, the HUD or a card below gets the keys.
     * The camera that had the remote in the HUD before the one to leave arrived keeps its place, and gets it back.
     */
    private void parkCameras(Entry left) {
        CardSpec owner = focusOwner();
        Entry last = owner == null ? null : active.get(owner.id);
        if (last != null && last.monitor != null) lastMonitor = last.order;
        String kept = hudOpen ? hudCamera : hudPaused ? hudPausedCamera : null;
        for (Entry e : active.values()) if (small(e) && (e == left || !e.spec.id.equals(kept))) park(e);
    }

    /** The remote moves on in the open HUD, past every small camera beside it: none of them asks for it any more. */
    private void passCameras() {
        if (hudOpen) for (Entry e : active.values())
            if (small(e) && !e.parked && !e.monitor.withHud) e.visited = true;
    }

    private void park(Entry e) {
        e.parked = true;
        e.visited = e.controls = false;
        if (selectedOrder == e.order) selectedOrder = -1;
    }

    /**
     * The HUD is gone: the small cameras the arrows visited leave the remote to the app below.
     * One that fills the screen keeps it, because nothing else could shrink it.
     */
    private void parkVisited() {
        for (Entry e : active.values()) if (e.visited) {
            if (small(e)) park(e);
            e.visited = false;
        }
    }

    /** The arrows took the remote from the camera back to the chips in the open HUD. */
    synchronized void leaveCamera() {
        String camera = hudCamera();
        hudCamera = null;
        passCameras();
        if (camera != null) changed();
    }

    private void reach(Entry e) {
        lastMonitor = selectedOrder = e.order;
        newestAtSelection = serial;
        passCameras();
        if (hudOpen && !e.monitor.withHud) e.visited = true;
        hudCamera = hudOpen ? e.spec.id : null;
        // Beside the chips its button is selected at once, so every arrow leads on from there.
        if (hudOpen) e.controls = !e.spec.buttons.isEmpty();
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
            leaveHud();
            return false;
        }
        openHud();
        return true;
    }

    private void openHud() {
        String blocked = hudBlocker(hudMonitor());
        if (blocked != null) throw new Api.Failure(409, blocked);
        hudPaused = hudPausedExpanded = hudEmpty = false;
        parkCameras(null);
        hudOpen = true;
        events.add("hud", Json.fields("open", true));
        changed();
    }

    /** Someone closes the HUD. No small camera beside the one that had the remote takes it from the program. */
    private void leaveHud() {
        String camera = hudCamera();
        if (camera == null || camera.equals(hudCamera)) passCameras();
        closeHud();
    }

    synchronized Map<String,Object> hudStatus() {
        tick();
        Entry e = hudMonitor();
        String state = e == null ? "none" : !hudOpen ? "hidden" : "showing".equals(e.state) ? "visible" : "waiting";
        return Json.fields("ok", true, "open", hudOpen, "paused", hudPaused, "monitor_state", state);
    }

    synchronized Map<String,Object> setHud(boolean open) {
        tick();
        if (open && !hudOpen) openHud();
        else if (!open) leaveHud();
        return hudStatus();
    }

    private void closeHud() {
        modeChoices = false;
        tourChoices = false;
        collapseActivity();
        boolean wasOpen = hudOpen;
        boolean was = hudOpen || hudPaused;
        hudOpen = false;
        hudPaused = false;
        hudPausedExpanded = false;
        parkVisited();
        hudCamera = null;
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
        modeChoices = false;
        tourChoices = false;
        collapseActivity();
        Entry e = hudMonitor();
        hudPausedExpanded = hudPausedExpanded || (e != null && "showing".equals(e.state) && e.expanded);
        hudPausedCamera = hudCamera;
        hudOpen = false;
        hudPaused = true;
        hudCamera = null;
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
        e.controls = e.attached = e.expanded = e.userExpanded = false;
        e.spec = e.spec.withId(e.spec.id);
    }

    private boolean canReveal(Entry e) {
        return showing().size() < setting("max_visible") && "showing".equals(eligibility(e, interactive));
    }

    private void reconcileHud() {
        if (placing) return;
        // A camera that lost its place on the screen doesn't take the remote again when it gets one back.
        if (hudCamera != null && (!active.containsKey(hudCamera) || !"showing".equals(active.get(hudCamera).state))) hudCamera = null;
        Entry e = hudMonitor();
        String mode = hudOnCard(), back = null;
        if (hudPaused) {
            if (hudHardBlocker(e) != null || "close".equals(mode)) {
                hudPaused = false;
                hudPausedExpanded = false;
                parkVisited();
                return;
            }
            // A camera enlarged from the HUD is small again, or the card over it left: the HUD returns with the remote where it was.
            CardSpec owner = focusOwner();
            Entry visited = owner == null ? null : active.get(owner.id);
            if (visited != null && !(visited.visited && small(visited))) visited = null;
            if (visited == null && !"keep".equals(mode) && cardHasFocus(e)) return;
            hudOpen = true;
            hudPaused = false;
            if (!cardHasFocus(e)) back = hudPausedCamera;
            if (visited != null && visited.spec.id.equals(back)) hudCamera = back;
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
        boolean returns = e.spec.id.equals(back);
        if (hudPausedExpanded || returns) hudCamera = e.spec.id;
        hudPausedExpanded = false;
        e.position = ++serial;
        if (returns || focusOwner() == null || focusOwner() == e.spec) {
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
        checkOwner(first);
        if (guest()) return post(first);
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
            e.streamIndex = monitor.initialIndex;
            // Re-posting an open HUD monitor (a client switching its mode) keeps it open where it was.
            boolean open = existing != null && "showing".equals(existing.state);
            e.state = open ? "showing" : "hidden";
            e.expanded = open && existing.expanded;
            if (open) {
                e.position = existing.position;
                e.attached = existing.attached;
            }
            // A new one waits until the arrows or the shortcut reach it, like any HUD camera.
            if (existing != null) follow(existing, e);
            else e.parked = true;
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
        tick();
        Entry before = active.get(first.id);
        boolean shown = before != null && before.monitor != null && "showing".equals(before.state);
        boolean unowned = focusOwner() == null;
        Map<String,Object> reply;
        placing = true;
        try { reply = post(first); } finally { placing = false; }
        Entry e = active.get(first.id);
        if (e != null && e.spec == first) {
            e.monitor = monitor;
            // A same-ID re-post (a mode switch) stays expanded if it was.
            if (shown && before.expanded && "showing".equals(e.state)) e.expanded = true;
            if (shown) {
                follow(before, e);
                // Nobody had the remote, so this camera doesn't get it either.
                if (unowned && !e.expanded) e.parked = true;
            } else if ("showing".equals(e.state)) lastMonitor = e.order;
            e.streamIndex = monitor.initialIndex;
            changed();
        }
        reconcileHud();
        // It arrived beside the chips and has the remote, so its button is selected at once. OK must not run an action by accident.
        if (!shown && hudOpen && focusOwner() == first) e.controls = !"event".equals(first.buttons.get(0).get("action"));
        return reply;
    }

    /** An update is not a new arrival: it neither takes the remote nor gives it away. One that fills the screen has it. */
    private void follow(Entry before, Entry e) {
        e.turn = before.turn;
        e.parked = before.parked && !e.expanded;
        e.visited = before.visited;
        e.controls = before.controls;
        if (selectedOrder == before.order) selectedOrder = e.order;
        if (lastMonitor == before.order) lastMonitor = e.order;
    }

    boolean screenIsOn() { return interactive; }
    boolean overlayAllowed() { return backend.overlayAllowed(); }
    boolean hasActiveCard(String id) { return id != null && active.containsKey(id); }
    boolean hasOrdinaryEntry(String id) {
        if (id == null) return false;
        Entry e = active.get(id);
        return pending.containsKey(id) || (e != null && (e.monitor == null || !e.monitor.isTour()));
    }
    boolean ownerActive(String ownerId) {
        return clients == null || clients.localClients().stream().anyMatch(c -> c.opaqueId().equals(ownerId));
    }
    int tourStreamIndex(String id) {
        Entry e = id == null ? null : active.get(id);
        return e == null ? 0 : e.streamIndex;
    }

    void checkTourSlot(String replacingCardId, boolean test) {
        int visible = 0;
        int evictable = 0;
        for (Entry e : active.values()) {
            if (!"showing".equals(e.state)) continue;
            if (replacingCardId != null && replacingCardId.equals(e.spec.id)) continue;
            visible++;
            if (e.monitor == null && e.spec.rank() < 3 && !reading(e)) evictable++;
        }
        if (visible >= setting("max_visible") && evictable == 0) {
            throw new Api.Failure(409, "monitor conflict");
        }
    }

    void installTourMonitor(String replacingCardId, MonitorSpec monitor) {
        holding++;
        try {
            Entry prev = replacingCardId == null ? null : active.get(replacingCardId);
            if (prev != null && (prev.monitor == null || !prev.monitor.isTour()))
                throw new Api.Failure(409, "monitor conflict");
            CardSpec first = monitor.streams.get(monitor.initialIndex);
            Entry e = new Entry(first, clock.getAsLong(), serial + 1, setting("sticky_cap"));
            e.monitor = monitor;
            e.streamIndex = monitor.initialIndex;
            e.parked = true;
            Decision decision = new Decision();
            if (prev != null) decision.view.remove(prev.spec.id);
            decision.changes.add(() -> { serial = e.order; pending.remove(first.id); });
            decision.changes.add(() -> {
                if ((first.video != null || first.wall != null) && !guest()) {
                    cameraOrder = e.order;
                    camera = Json.fields("state", e.state, "preview", first.image == null ? "none" : "offered",
                            "timestamped_preview", first.previewTimestamp > 0);
                }
            });
            decision.admit(e, null, interactive);
            if (!"showing".equals(e.state)) throw new Api.Failure(409, "monitor conflict");
            e.deadline = Long.MAX_VALUE;
            // All checks completed. Only now may the current tour lose its players.
            if (prev != null) {
                suppressingTourFinish = true;
                try {
                    finish(prev, "ended", "replaced");
                } finally {
                    suppressingTourFinish = false;
                }
            }
            if (first.image != null && !first.image.containsKey("icon") && decision.view.containsKey(first.id))
                decision.changes.add(() -> display.loadImage(first));
            run(decision.changes);
            Entry live = active.get(first.id);
            if (live == null || live.spec != first || !"showing".equals(live.state)) {
                throw new Api.Failure(409, "monitor conflict");
            }
            live.monitor = monitor;
            live.streamIndex = monitor.initialIndex;
            live.parked = true;
            if (!monitor.tourTest) lastMonitor = live.order;
            changed();
            reconcileHud();
        } finally {
            if (--holding == 0) settled();
        }
    }

    void removeTourMonitor(String cardId, String stopReason) {
        if (cardId == null) return;
        Entry e = active.get(cardId);
        if (e == null || e.monitor == null || !e.monitor.isTour()) return;
        suppressingTourFinish = true;
        try {
            finish(e, "ended", stopReason);
        } finally {
            suppressingTourFinish = false;
        }
        promote();
        reconcileHud();
    }

    void stepTour(String cardId, int direction) {
        if (cardId == null) return;
        Entry old = active.get(cardId);
        if (old == null || old.monitor == null || !"showing".equals(old.state)) return;
        int count = old.monitor.streams.size();
        if (count <= 1) return;
        int nextIdx = Math.floorMod(old.streamIndex + (direction < 0 ? -1 : 1), count);
        switchFeed(old, nextIdx, direction < 0 ? -1 : 1);
    }

    synchronized Map<String,Object> focusMonitor(String id) {
        return focusMonitor(id, false);
    }

    synchronized Map<String,Object> focusMonitor(String id, boolean showControls) {
        tick();
        Entry e = active.get(id);
        if (id == null) e = lastCamera();
        if (e == null || e.monitor == null) throw new Api.Failure(404, "unknown monitor");
        if (id != null && e.monitor.withHud && "hidden".equals(e.state)) {
            if (!canReveal(e) || !"auto".equals(e.spec.style.fields.get("focus")))
                throw new Api.Failure(409, "monitor unavailable");
            setHud(true);
        }
        if (!interactive || pauseToUseButtons() || !usable(e))
            throw new Api.Failure(409, "monitor unavailable");
        for (Entry other : active.values())
            if (other != e && other.expanded && !needsSafePlacement(other) && usable(other))
                throw new Api.Failure(409, "another card expanded");
        reach(e);
        e.controls = (showControls || hudOpen) && !e.spec.buttons.isEmpty();
        changed();
        return e.answer();
    }

    synchronized CardSpec parkedMonitor() {
        if (!interactive || focusOwner() != null || pauseToUseButtons()) return null;
        Entry e = lastCamera();
        return e == null ? null : e.spec;
    }

    /** The camera a request without an ID means: one that fills the screen, the last one used, or the newest. */
    private Entry lastCamera() {
        Entry best = null;
        for (Entry e : active.values()) {
            if (e.monitor == null || e.monitor.tourTest || pill(e) || !usable(e)) continue;
            if (e.expanded) return e;
            if (best == null || e.order == lastMonitor || best.order != lastMonitor && e.turn > best.turn) best = e;
        }
        return best;
    }

    /** A learned key for the camera: goes to the one on screen. Without one it opens the HUD, so the key always does something. */
    synchronized void cameraKey() {
        tick();
        CardSpec owner = focusOwner();
        // In the open HUD the chips can have the remote while a camera beside them owns the keys.
        if (owner != null && (!hudOpen || hudCamera() != null || reading(active.get(owner.id)))) return;
        Entry camera = lastCamera();
        if (camera != null) focusMonitor(camera.spec.id);
        else setHud(true);
    }

    synchronized boolean monitorDirection(CardSpec spec, int key) {
        Entry old = active.get(spec.id);
        if (old == null || old.monitor == null || focusOwner() != spec) return false;
        // In the open HUD, Up leads out of the camera and the side arrows switch feeds past its buttons, as on every TV.
        boolean leaves = hudOpen && !old.expanded;
        if (key == KeyPolicy.DOWN && !old.controls || key == KeyPolicy.UP && old.controls && !leaves) {
            old.controls = !old.controls;
            changed();
            return true;
        }
        if (old.controls && !leaves || key != KeyPolicy.LEFT && key != KeyPolicy.RIGHT) return false;
        int count = old.monitor.streams.size();
        // With one feed there is nothing to switch, so in the open HUD Left and Right leave the camera.
        if (count == 1) return !hudOpen;
        int direction = key == KeyPolicy.RIGHT ? 1 : -1;
        switchFeed(old, Math.floorMod(old.streamIndex + direction, count), direction);
        if (tours != null && old.monitor.isTour() && !old.monitor.tourTest) tours.onRemoteStep(old.spec.id);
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
        appearance(next);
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
        if (focusOwner() != from || (origin.expanded && !needsSafePlacement(origin)) || !usable(target) || pill(target) || target.spec != to) return false;
        if (target.monitor == null) {
            selectedOrder = target.order;
            newestAtSelection = serial;
        } else {
            reach(target);
            target.controls = true;
            // The arrows left a card that paused the HUD: it comes back with the remote on this camera.
            if (hudPaused) hudPausedCamera = to.id;
        }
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
                boolean effectivelyExpanded = e.expanded && !needsSafePlacement(e);
                if (!effectivelyExpanded) {
                    e.expanded = true;
                    e.userExpanded = true;
                    e.parked = false;
                } else {
                    e.expanded = false;
                    e.userExpanded = false;
                }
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
        // Open choices belong to the chips, so they don't hold up the card or camera that has the remote.
        if (!modeChoices && !tourChoices && collapseActivity()) return;
        Entry e = active.get(spec.id);
        if (e.monitor != null) {
            lastMonitor = e.order;
            boolean shrinks = e.expanded;
            if (shrinks) {
                e.expanded = false;
                e.userExpanded = false;
            } else if (e.monitor.withHud || hudOpen && (e.visited || hudEmpty && hudCamera == null)) {
                passCameras();
                closeHud();
            } else parkCameras(e);
            e.controls = false;
            reconcileHud();
            if (shrinks && hudOpen && spec.id.equals(hudCamera())) e.controls = !e.spec.buttons.isEmpty();
            changed();
            return;
        }
        if (e.expanded && e.userExpanded && e.spec.phoneReply && e.spec.image != null
                && e.spec.video == null && e.spec.wall == null
                && !"fullscreen".equals(e.spec.style.fields.get("placement"))) {
            e.expanded = false;
            e.userExpanded = false;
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
            if (tours != null) tours.tick(this);
            for (Entry e : new ArrayList<>(active.values())) {
                if (e.monitor != null && e.monitor.isTour()) {
                    finish(e, "ended", "screen_off");
                    continue;
                }
                if (e.monitor != null && e.monitor.withHud) continue;
                if (e.waitUntil > 0 || e.spaceUntil > 0) {
                    if ("showing".equals(e.state)) withdraw(e);
                    continue;
                }
                if (!e.spec.sticky()) finish(e, "ended", e.spec.showBefore > 0 ? "screen_off" : "expired");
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

    // Invalidate every callback for a promotion interrupted before the window attached.
    private void withdraw(Entry e) {
        e.state = "queued";
        e.spec = e.spec.withId(e.spec.id);
        changed();
    }

    private boolean expiredHold(Entry e) {
        if (e.spec.showBefore > 0 && !e.attached) {
            long wallNowSec = clock.getAsLong() / 1000L;
            if (away != null ? away.expired(e.spec.id, e.spec.showBefore, wallNowSec) : wallNowSec >= e.spec.showBefore) {
                finish(e, "skipped", "message_expired");
                return true;
            }
            if ((away != null && !away.active(e.spec.id))
                    || (clients != null && !e.spec.owner.isEmpty() && !ownerActive(e.spec.owner))) {
                finish(e, "skipped", "owner_removed");
                return true;
            }
            // Another glow, or the pairing window, can keep it off the screen for hours. The inbox offers it again.
            if ("showing".equals(e.state) && awayElapsed() >= e.revealUntil) {
                finish(e, "skipped", "wait_expired");
                return true;
            }
        }
        if (e.waitUntil == 0 && e.spaceUntil == 0) return false;
        String reason = e.waitUntil > 0 && viewing.elapsed() >= e.waitUntil ? "wait_expired"
                : e.spaceUntil > 0 && viewing.elapsed() >= e.spaceUntil ? (e.reason == null ? "wait_expired" : e.reason)
                : e.waitUntil > 0 && !viewing.paid() ? "pro_required"
                : clients != null && !e.spec.owner.isEmpty() &&
                    clients.localClients().stream().noneMatch(c -> c.opaqueId().equals(e.spec.owner)) ? "owner_removed" : null;
        if (reason == null) {
            if (e.waitUntil == 0 || !"showing".equals(e.state) || !waitForPlayer(e, e)) return false;
            withdraw(e);
            return true;
        }
        finish(e, "skipped", reason);
        return true;
    }

    private void expire() {
        long now = clock.getAsLong();
        for (Entry e : new ArrayList<>(active.values())) {
            if (expiredHold(e)) continue;
            long effectiveDeadline = e.audioHoldUntil > e.deadline ? e.audioHoldUntil : e.deadline;
            if (now >= effectiveDeadline || e.shared != null && e.shared.expired(now))
                finish(e, "ended", e.spec.sticky() ? "capped" : "expired");
            else if (e.shared != null && e.shared.timedOut(now)) changed();
        }
        details.values().removeIf(d -> now >= d.until);
    }

    /** Advances showing monitors that rotate (PLAN-20261201-camera-wall). A manual press resets the timer. */
    private void rotate() {
        long now = clock.getAsLong();
        for (Entry e : new ArrayList<>(active.values())) {
            if (e.monitor == null || e.monitor.isTour() || e.monitor.interval <= 0
                    || e.monitor.streams.size() < 2 || !"showing".equals(e.state))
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
            appearance(next);
            next.rotateAt = now + e.monitor.interval * 1000L;
            active.put(e.spec.id, next);
            if (next.spec.image != null) display.loadImage(next.spec);
            changed();
        }
    }

    synchronized void tick() {
        refreshViewing();
        if (panels != null && panels.reconcile()) changed();
        // A request may reach the service before delivery of the screen broadcast.
        screen(backend.screenOn());
        wake();
        expire();
        if (tours != null) tours.tick(this);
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
        for (Entry e : active.values()) {
            long effectiveDeadline = e.audioHoldUntil > e.deadline ? e.audioHoldUntil : e.deadline;
            rows.add(Json.fields("id", e.spec.id, "category", e.spec.category,
                    "state", e.state, "priority", e.spec.priority, "remaining_s", e.deadline != Long.MAX_VALUE && "showing".equals(e.state)
                            ? Math.max(0, effectiveDeadline - clock.getAsLong() + 999) / 1000 : null));
        }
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
        result.put("no_safe_slot", blockedCount());
        result.put("viewing_v1", true);
        result.put("panels_v1", panels != null);
        result.put("tours_v1", true);
        result.put("viewing_mode", activeMode);
        result.put("viewing_source", viewing.state("").get("mode_source"));
        result.put("viewing_selection", viewing.selection());
        if (camera != null) result.put("last_camera", new LinkedHashMap<>(camera));
        return result;
    }
}
