package co.tbrkr.herald;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * Named camera tours catalog and single-active runtime state machine (release-1.md C).
 *
 * <p>Persists only revisioned tour definitions referencing saved Companion camera keys. Dynamic
 * HA-owned tours and runtime cursor state stay strictly ephemeral in memory and never restart at boot.
 * All mutations and lifecycle checks run under the owning {@link CardBoard} monitor.
 */
final class CameraTours {
    /** A page can still succeed while any tile is connecting, playing or recovering. */
    static final class WallHealth {
        private final String[] cells;
        private String reported;

        WallHealth(int count) { cells = new String[count]; }

        String update(int index, String state) {
            if (index < 0 || index >= cells.length) return null;
            cells[index] = state;
            boolean live = false, failed = true;
            for (String cell : cells) {
                live |= "playing".equals(cell);
                failed &= "failed".equals(cell);
            }
            String result = live ? "playing" : failed ? "failed" : null;
            if (result == null || result.equals(reported)) return null;
            return reported = result;
        }
    }

    static final String FILE = "tours-v1.json";
    static final int MAX_TOURS = 8;
    static final int MAX_FEEDS = 16;
    static final int MIN_INTERVAL = 5;
    static final int MAX_INTERVAL = 600;
    static final long TEST_DURATION_MS = 12_000L;

    private static final List<String> ACTIONS = Arrays.asList(
            "start", "pause", "resume", "stop", "previous", "next", "test");

    static final class Tour {
        final String id, name, mode, preload, start;
        final List<String> feeds;
        final int interval;
        final Integer max;

        Tour(String id, String name, String mode, List<String> feeds, int interval,
                String preload, Integer max, String start) {
            this.id = id;
            this.name = name;
            this.mode = mode;
            this.feeds = Collections.unmodifiableList(new ArrayList<>(feeds));
            this.interval = interval;
            this.preload = preload;
            this.max = max;
            this.start = start;
        }

        Map<String, Object> toMap() {
            Map<String, Object> m = Json.fields("id", id, "name", name, "mode", mode,
                    "feeds", new ArrayList<>(feeds), "interval", interval, "preload", preload);
            if (max != null) m.put("max", max);
            m.put("start", start);
            return m;
        }

        boolean same(Tour o) {
            return o != null && id.equals(o.id) && name.equals(o.name) && mode.equals(o.mode)
                    && feeds.equals(o.feeds) && interval == o.interval && preload.equals(o.preload)
                    && Objects.equals(max, o.max) && start.equals(o.start);
        }
    }

    private final FreePolicy.Store store;
    private final Entitlements access;
    private final Supplier<CameraProfiles> cameras;
    private final Settings settings;
    private final LongSupplier monotonic;
    private final EventLog events;

    private int revision;
    private List<Tour> items = Collections.emptyList();

    // Ephemeral runtime state: never persisted, never resumed after restart.
    private String activeId = "";
    private String activeLabel = "";
    private String state = "idle";
    private String reason;
    private boolean dynamic;
    private String owner = "";
    private String activeCardId;
    private MonitorSpec activeSpec;
    private List<String> activeFeedKeys = Collections.emptyList();
    private long nextAdvanceAt;
    private boolean[] failedStreams;
    private long runSeq;

    // Separate silent 12s test preview state: never alters the active tour or its cursor.
    private String testCardId;
    private String testTourId;
    private long testExpiresAt;
    private List<String> testFeedKeys = Collections.emptyList();

    CameraTours(FreePolicy.Store store, Entitlements access, Supplier<CameraProfiles> cameras,
            Settings settings, LongSupplier monotonic, EventLog events) {
        this.store = store;
        this.access = access == null ? Entitlements.memory(true) : access;
        this.cameras = cameras;
        this.settings = settings;
        this.monotonic = monotonic;
        this.events = events;
        load();
    }

    private void load() {
        if (store == null) return;
        try {
            String raw = store.read();
            if (raw == null) return;
            Map<String, Object> doc = Json.parse(raw);
            closed(doc, "revision items");
            int version = exactInt(doc.get("revision"), 0, Integer.MAX_VALUE);
            List<Tour> loaded = parseItems(doc.get("items"));
            if (loaded.size() > MAX_TOURS) throw bad();
            revision = version;
            items = Collections.unmodifiableList(loaded);
        } catch (RuntimeException | IOException broken) {
            revision = 0;
            items = Collections.emptyList();
        }
    }

    private static Api.Failure bad() { return CardSpec.bad("tour"); }
    private static Api.Failure conflict() { return new Api.Failure(409, "revision conflict"); }

    private static void closed(Map<String, Object> doc, String names) {
        if (!Arrays.asList(names.split(" ")).containsAll(doc.keySet())) throw bad();
    }

    private static int exactInt(Object value, int min, int max) {
        if (!(value instanceof Number)) throw bad();
        double n = ((Number) value).doubleValue();
        if (!Double.isFinite(n) || n < min || n > max || n != (int) n) throw bad();
        return (int) n;
    }

    static String validName(Object raw) {
        if (!(raw instanceof String)) throw bad();
        String text = (String)raw;
        if (text.length() > 128 || text.codePoints().anyMatch(c -> Character.isISOControl(c)
                || Character.getType(c) == Character.FORMAT || Character.getType(c) == Character.SURROGATE
                || c == 0x2028 || c == 0x2029 || "<>[]{}`*@".indexOf(c) >= 0)) throw bad();
        String trimmed = text.replaceAll("^[\\p{Z}]+|[\\p{Z}]+$", "");
        if (trimmed.isEmpty() || trimmed.length() > 40 || trimmed.matches(
                "(?i).*(://|https?:|rtsps?:|wss?:|bearer\\s+|(?:password|passwd|secret|token|apikey|api_key)\\s*=).*")) throw bad();
        return trimmed;
    }

    private static Tour parseTour(Object raw) {
        Map<String, Object> doc = CardSpec.object(raw, "tour");
        closed(doc, "id name mode feeds interval preload max start");
        Object rawId = doc.get("id");
        if (!CardSpec.key(rawId)) throw bad();
        String id = (String) rawId;
        String name = validName(doc.get("name"));
        Object rawMode = doc.get("mode");
        if (!"rotate".equals(rawMode) && !"wall".equals(rawMode)) throw bad();
        String mode = (String) rawMode;
        Object rawFeeds = doc.get("feeds");
        if (!(rawFeeds instanceof List<?>)) throw bad();
        List<?> feedList = (List<?>) rawFeeds;
        if (feedList.isEmpty() || feedList.size() > MAX_FEEDS) throw bad();
        List<String> feeds = new ArrayList<>(feedList.size());
        Set<String> seenFeeds = new HashSet<>();
        for (Object f : feedList) {
            if (!(f instanceof String) || !((String) f).matches("[a-z0-9_-]{1,32}")) throw bad();
            String key = (String) f;
            if (!seenFeeds.add(key)) throw bad();
            feeds.add(key);
        }
        int interval = exactInt(doc.get("interval"), MIN_INTERVAL, MAX_INTERVAL);
        Object rawPreload = doc.get("preload");
        if ("wall".equals(mode)) {
            if (!"on_demand".equals(rawPreload)) throw bad();
        } else if (!"on_demand".equals(rawPreload) && !"next".equals(rawPreload) && !"all".equals(rawPreload)) {
            throw bad();
        }
        String preload = (String) rawPreload;
        Integer max = null;
        if ("wall".equals(mode)) {
            max = doc.containsKey("max") ? exactInt(doc.get("max"), 1, 9) : 4;
        } else if (doc.containsKey("max")) {
            throw bad();
        }
        Object rawStart = doc.get("start");
        if (!"minimized".equals(rawStart) && !"expanded".equals(rawStart)) throw bad();
        return new Tour(id, name, mode, feeds, interval, preload, max, (String) rawStart);
    }

    private static List<Tour> parseItems(Object raw) {
        if (!(raw instanceof List<?>)) throw bad();
        List<?> list = (List<?>) raw;
        List<Tour> parsed = new ArrayList<>(list.size());
        Set<String> ids = new HashSet<>();
        for (Object entry : list) {
            Tour tour = parseTour(entry);
            if (!ids.add(tour.id)) throw bad();
            parsed.add(tour);
        }
        return parsed;
    }

    private CameraProfiles profileStore() {
        CameraProfiles store = cameras == null ? null : cameras.get();
        if (store == null) throw new Api.Failure(503, "cameras unavailable");
        return store;
    }

    private Tour find(String id) {
        for (Tour t : items) if (t.id.equals(id)) return t;
        return null;
    }

    private boolean isPureDeletionOrSame(List<Tour> next) {
        if (next.size() > items.size()) return false;
        int pos = 0;
        for (Tour candidate : next) {
            while (pos < items.size() && !items.get(pos).id.equals(candidate.id)) pos++;
            if (pos == items.size() || !items.get(pos++).same(candidate)) return false;
        }
        return true;
    }

    private boolean sameCatalog(List<Tour> next) {
        if (next.size() != items.size()) return false;
        for (int i = 0; i < next.size(); i++) {
            if (!next.get(i).same(items.get(i))) return false;
        }
        return true;
    }

    Map<String, Object> put(Map<String, Object> doc, CardBoard board) {
        if (doc == null) throw bad();
        closed(doc, "revision items");
        int version = exactInt(doc.get("revision"), 0, Integer.MAX_VALUE);
        List<Tour> next = parseItems(doc.get("items"));
        if (board.guest()) throw new Api.Failure(409, "privacy");
        boolean pureDeleteOrSame = isPureDeletionOrSame(next);
        if (!pureDeleteOrSame) access.requirePro("named camera tours");
        if (next.size() > MAX_TOURS) throw new Api.Failure(409, "too many tours");
        if (version != revision) throw conflict();
        // An unchanged tour with a since-deleted camera must not block other edits.
        CameraProfiles store = cameras == null ? null : cameras.get();
        for (Tour candidate : next) {
            Tour existing = find(candidate.id);
            boolean feedsChanged = existing == null || !existing.feeds.equals(candidate.feeds);
            if (feedsChanged) {
                if (store == null) throw new Api.Failure(409, "camera missing");
                for (String key : candidate.feeds) {
                    if (!store.has(key)) throw new Api.Failure(409, "camera missing");
                }
            }
        }
        if (sameCatalog(next)) return state(board.guest());
        if (revision == Integer.MAX_VALUE) throw conflict();
        List<Map<String, Object>> serialized = new ArrayList<>(next.size());
        for (Tour t : next) serialized.add(t.toMap());
        if (this.store != null) {
            try {
                this.store.commit(Json.stringify(Json.fields("revision", version + 1, "items", serialized)));
            } catch (IOException | RuntimeException failed) {
                throw new Api.Failure(500, "store failed");
            }
        }
        items = Collections.unmodifiableList(next);
        revision++;
        if (!activeId.isEmpty() && !dynamic && find(activeId) == null) {
            stopActive(board, "deleted");
        }
        if (testCardId != null && find(testTourId) == null) stopTest(board, "deleted");
        return state(board.guest());
    }

    /** Executes POST /v1/tours/run or an equivalent local TV/HUD action. */
    @SuppressWarnings("unchecked")
    Map<String, Object> run(Map<String, Object> doc, Auth.Client client, CardBoard board) {
        if (doc == null) throw bad();
        closed(doc, "id action monitor");
        Object rawId = doc.get("id");
        if (!CardSpec.key(rawId)) throw bad();
        String id = (String) rawId;
        Object rawAction = doc.get("action");
        if (!(rawAction instanceof String) || !ACTIONS.contains(rawAction)) throw bad();
        String action = (String) rawAction;
        boolean hasMonitor = doc.containsKey("monitor");
        if (hasMonitor && (!"start".equals(action) || !(doc.get("monitor") instanceof Map))) throw bad();

        tick(board);
        if (board.guest()) throw new Api.Failure(409, "privacy");
        String actor = client == null ? "" : client.opaqueId();
        boolean localTv = client == null;

        switch (action) {
            case "start":
                if (hasMonitor) {
                    startDynamic(id, (Map<String, Object>) doc.get("monitor"), actor, board);
                } else {
                    startSaved(id, actor, localTv, board);
                }
                return state(board.guest());
            case "test":
                startTest(id, actor, board);
                return state(board.guest());
            case "pause":
                if (activeId.isEmpty() || !activeId.equals(id)) throw new Api.Failure(409, "tour inactive");
                checkOperate(actor, localTv);
                access.requirePro("named camera tours");
                if (!"running".equals(state)) throw new Api.Failure(409, "tour inactive");
                state = "paused";
                nextAdvanceAt = 0L;
                emit("tour.changed", id, null);
                board.tourStateChanged();
                return state(false);
            case "resume":
                if (activeId.isEmpty() || !activeId.equals(id)) throw new Api.Failure(409, "tour inactive");
                checkOperate(actor, localTv);
                access.requirePro("named camera tours");
                if (!"paused".equals(state)) throw new Api.Failure(409, "tour inactive");
                state = "running";
                scheduleNextAdvance();
                emit("tour.changed", id, null);
                board.tourStateChanged();
                return state(false);
            case "previous":
            case "next": {
                if (activeId.isEmpty() || !activeId.equals(id)) throw new Api.Failure(409, "tour inactive");
                checkOperate(actor, localTv);
                if (!"manual".equals(state)) access.requirePro("named camera tours");
                int dir = "next".equals(action) ? 1 : -1;
                board.stepTour(activeCardId, dir);
                if ("running".equals(state)) scheduleNextAdvance();
                return state(false);
            }
            case "stop":
                if (activeId.isEmpty()) throw new Api.Failure(409, "tour inactive");
                if (!activeId.equals(id)) throw new Api.Failure(409, "tour inactive");
                checkOperate(actor, localTv);
                stopActive(board, "stopped");
                return state(board.guest());
            default:
                throw bad();
        }
    }

    private void checkOperate(String actor, boolean localTv) {
        if (localTv) return;
        if (dynamic && !owner.equals(actor)) throw new Api.Failure(409, "tour conflict");
    }

    private void startSaved(String id, String actor, boolean localTv, CardBoard board) {
        Tour tour = find(id);
        if (tour == null) throw new Api.Failure(404, "unknown tour");
        access.requirePro("named camera tours");
        if (!board.screenIsOn()) throw new Api.Failure(409, "screen off");
        if (!board.overlayAllowed()) throw new Api.Failure(409, "overlay not allowed");
        CameraProfiles store = profileStore();
        List<Map<String, Object>> streamDocs = new ArrayList<>(tour.feeds.size());
        for (String key : tour.feeds) {
            CameraProfiles.Profile p = store.find(key);
            if (p == null) throw new Api.Failure(409, "camera missing");
            streamDocs.add(p.tourStream());
        }
        if (!activeId.isEmpty() && dynamic) {
            throw new Api.Failure(409, "tour conflict");
        }
        String cardId = allocateCardId("tour", id, board);
        Map<String, Object> req = Json.fields("id", cardId, "title", tour.name, "mode", tour.mode,
                "streams", streamDocs, "interval", tour.interval, "preload", tour.preload, "start", tour.start);
        if (tour.max != null) req.put("max", tour.max);
        MonitorSpec raw = new MonitorSpec(req, settings);
        setOwner(raw, actor);
        MonitorSpec tourSpec = raw.asTour(id, false, cardId);
        board.checkTourSlot(activeCardId, false);
        board.installTourMonitor(activeCardId, tourSpec);
        activeId = tour.id;
        activeLabel = tour.name;
        dynamic = false;
        owner = actor;
        activeCardId = cardId;
        activeSpec = tourSpec;
        activeFeedKeys = tour.feeds;
        reason = null;
        failedStreams = new boolean[tourSpec.streams.size()];
        state = "running";
        scheduleNextAdvance();
        emit("tour.started", tour.id, null);
    }

    private void startDynamic(String id, Map<String, Object> monitorDoc, String actor, CardBoard board) {
        Map<String, Object> copy = new LinkedHashMap<>(monitorDoc);
        String explicitMonitorId = copy.get("id") instanceof String ? (String) copy.get("id") : null;
        MonitorSpec raw = new MonitorSpec(copy, settings);
        if (!"rotate".equals(raw.mode) && !"wall".equals(raw.mode)) throw bad();
        if (raw.withHud) throw bad();
        for (CardSpec s : raw.rawSources) if (s.replySession != null) throw bad();
        access.requirePro("named camera tours");
        setOwner(raw, actor);
        settings.enforceMonitor(raw);
        if (board.guest()) throw new Api.Failure(409, "privacy");
        if (!board.screenIsOn()) throw new Api.Failure(409, "screen off");
        if (!board.overlayAllowed()) throw new Api.Failure(409, "overlay not allowed");
        if (!activeId.isEmpty()) {
            if (dynamic && !owner.equals(actor)) throw new Api.Failure(409, "tour conflict");
            if (!dynamic) throw new Api.Failure(409, "tour conflict");
        }
        if (explicitMonitorId != null && board.hasOrdinaryEntry(explicitMonitorId)) {
            throw new Api.Failure(409, "monitor conflict");
        }
        String cardId = allocateCardId("tour", id, board);
        MonitorSpec tourSpec = raw.asTour(id, false, cardId);
        board.checkTourSlot(activeCardId, false);
        board.installTourMonitor(activeCardId, tourSpec);
        String label = raw.wallTitle != null ? raw.wallTitle
                : (raw.rawSources.isEmpty() ? id : raw.rawSources.get(0).title);
        if (label == null || label.trim().isEmpty()) label = id;
        activeId = id;
        activeLabel = label;
        dynamic = true;
        owner = actor;
        activeCardId = cardId;
        activeSpec = tourSpec;
        activeFeedKeys = Collections.emptyList();
        reason = null;
        failedStreams = new boolean[tourSpec.streams.size()];
        state = tourSpec.interval > 0 ? "running" : "manual";
        if ("running".equals(state)) scheduleNextAdvance();
        else nextAdvanceAt = 0L;
        emit("tour.started", id, null);
    }

    private void startTest(String id, String actor, CardBoard board) {
        Tour tour = find(id);
        if (tour == null) throw new Api.Failure(404, "unknown tour");
        access.requirePro("named camera tours");
        if (!board.screenIsOn()) throw new Api.Failure(409, "screen off");
        if (!board.overlayAllowed()) throw new Api.Failure(409, "overlay not allowed");
        CameraProfiles store = profileStore();
        List<Map<String, Object>> streamDocs = new ArrayList<>(tour.feeds.size());
        for (String key : tour.feeds) {
            CameraProfiles.Profile p = store.find(key);
            if (p == null) throw new Api.Failure(409, "camera missing");
            streamDocs.add(p.tourStream());
        }
        String cardId = allocateCardId("tour_test", id, board);
        Map<String, Object> req = Json.fields("id", cardId, "title", tour.name + " · Test", "mode", tour.mode,
                "streams", streamDocs, "interval", tour.interval, "preload", "on_demand", "start", tour.start);
        if (tour.max != null) req.put("max", tour.max);
        MonitorSpec raw = new MonitorSpec(req, settings);
        setOwner(raw, actor);
        MonitorSpec testSpec = raw.asTour(id, true, cardId);
        board.checkTourSlot(testCardId, true);
        board.installTourMonitor(testCardId, testSpec);
        testCardId = cardId;
        testTourId = id;
        testExpiresAt = monotonic.getAsLong() + TEST_DURATION_MS;
        testFeedKeys = tour.feeds;
    }

    private static void setOwner(MonitorSpec spec, String owner) {
        for (CardSpec s : spec.rawSources) s.owner = owner;
        for (CardSpec s : spec.streams) {
            s.owner = owner;
            if (s.wall != null) for (CardSpec cell : s.wall) cell.owner = owner;
        }
    }

    private String allocateCardId(String prefix, String tourId, CardBoard board) {
        String reserved = "tour_test".equals(prefix) ? activeCardId : testCardId;
        String candidate = prefix + "_" + tourId;
        if (candidate.length() <= 64 && !candidate.equals(reserved) && !board.hasOrdinaryEntry(candidate)) return candidate;
        String digest = shortHash(prefix + "/" + tourId + "/" + (++runSeq));
        String fallback = prefix + "_" + digest;
        while (fallback.equals(reserved) || board.hasOrdinaryEntry(fallback)) {
            fallback = prefix + "_" + shortHash(prefix + "/" + tourId + "/" + (++runSeq));
        }
        return fallback;
    }

    private static String shortHash(String input) {
        try {
            byte[] bytes = MessageDigest.getInstance("SHA-256").digest(input.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(16);
            for (int i = 0; i < 8; i++) {
                sb.append(Character.forDigit((bytes[i] & 255) >>> 4, 16))
                        .append(Character.forDigit(bytes[i] & 15, 16));
            }
            return sb.toString();
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
    }

    private void scheduleNextAdvance() {
        if ("running".equals(state) && activeSpec != null && activeSpec.interval > 0 && activeSpec.streams.size() > 1) {
            nextAdvanceAt = monotonic.getAsLong() + activeSpec.interval * 1000L;
        } else {
            nextAdvanceAt = 0L;
        }
    }

    void tick(CardBoard board) {
        long now = monotonic.getAsLong();
        if (testCardId != null) {
            if (board.guest() || !board.screenIsOn() || !access.isPro()
                    || now >= testExpiresAt || !board.hasActiveCard(testCardId)) {
                stopTest(board, "expired");
            }
        }
        if (activeId.isEmpty()) return;
        if (activeCardId == null || !board.hasActiveCard(activeCardId)) {
            clearActive("dismissed");
            return;
        }
        if (board.guest()) {
            stopActive(board, "privacy");
            return;
        }
        if (!board.screenIsOn()) {
            stopActive(board, "screen_off");
            return;
        }
        if (dynamic && !owner.isEmpty() && !board.ownerActive(owner)) {
            stopActive(board, "owner_removed");
            return;
        }
        if (!access.isPro()) {
            if (!"pro_expired".equals(reason)) {
                downgradeOnExpiry(board);
            }
            return;
        }
        if ("running".equals(state) && nextAdvanceAt > 0 && now >= nextAdvanceAt
                && activeSpec != null && activeSpec.interval > 0 && activeSpec.streams.size() > 1) {
            board.stepTour(activeCardId, 1);
            nextAdvanceAt = now + activeSpec.interval * 1000L;
        }
    }

    private void downgradeOnExpiry(CardBoard board) {
        int baselineCells = access.policy.existing ? 9 : 4;
        int currentIndex = Math.max(0, board.tourStreamIndex(activeCardId));
        int targetIndex = currentIndex;
        if (activeSpec.wall()) {
            int firstFeed = currentIndex * activeSpec.max;
            int newMax = Math.max(1, Math.min(activeSpec.max, baselineCells));
            targetIndex = firstFeed / newMax;
        }
        MonitorSpec downgraded = activeSpec.downgradeToManual(baselineCells, activeCardId, targetIndex);
        try {
            board.installTourMonitor(activeCardId, downgraded);
        } catch (Api.Failure unavailable) {
            stopActive(board, "pro_expired");
            return;
        }
        activeSpec = downgraded;
        state = "manual";
        reason = "pro_expired";
        nextAdvanceAt = 0L;
        failedStreams = new boolean[downgraded.streams.size()];
        emit("tour.changed", activeId, "pro_expired");
    }

    void stopActive(CardBoard board, String stopReason) {
        String prevId = activeId;
        String prevCard = activeCardId;
        clearActive(stopReason);
        if (prevCard != null) board.removeTourMonitor(prevCard, stopReason == null ? "stopped" : stopReason);
        if (!prevId.isEmpty()) emit("tour.stopped", prevId, stopReason);
    }

    private void clearActive(String stopReason) {
        activeId = "";
        activeLabel = "";
        state = "idle";
        // Only the current Guest state may mark the catalog as hidden.
        reason = "privacy".equals(stopReason) ? null : stopReason;
        dynamic = false;
        owner = "";
        activeCardId = null;
        activeSpec = null;
        activeFeedKeys = Collections.emptyList();
        nextAdvanceAt = 0L;
        failedStreams = null;
    }

    private void stopTest(CardBoard board, String why) {
        String old = testCardId;
        testTourId = testCardId = null;
        testExpiresAt = 0L;
        testFeedKeys = Collections.emptyList();
        if (old != null) board.removeTourMonitor(old, why);
    }

    void onCameraRemoved(CardBoard board, String cameraKey) {
        if (testCardId != null && testFeedKeys.contains(cameraKey)) stopTest(board, "camera_removed");
        if (!activeId.isEmpty() && !dynamic && activeFeedKeys.contains(cameraKey)) {
            stopActive(board, "camera_removed");
        }
    }

    void onRemoteStep(String cardId) {
        if (activeCardId != null && activeCardId.equals(cardId) && "running".equals(state)) {
            scheduleNextAdvance();
        }
    }

    void onTourCardFinished(String cardId, String finishReason) {
        if (testCardId != null && testCardId.equals(cardId)) {
            testTourId = testCardId = null;
            testExpiresAt = 0L;
            testFeedKeys = Collections.emptyList();
        }
        if (activeCardId != null && activeCardId.equals(cardId)) {
            String prevId = activeId;
            clearActive(finishReason);
            if (!prevId.isEmpty()) emit("tour.stopped", prevId, finishReason);
        }
    }

    void onFeedOutcome(CardBoard board, String cardId, int streamIndex, String status) {
        if (activeCardId == null || !activeCardId.equals(cardId) || failedStreams == null) return;
        if (streamIndex < 0 || streamIndex >= failedStreams.length) return;
        if ("playing".equals(status)) {
            failedStreams[streamIndex] = false;
            return;
        }
        if ("failed".equals(status)) {
            failedStreams[streamIndex] = true;
            for (boolean failed : failedStreams) if (!failed) return;
            stopActive(board, "no_usable_feeds");
        }
    }

    private void emit(String type, String id, String why) {
        if (events == null) return;
        Map<String, Object> fields = Json.fields("id", id, "state", state);
        if (why != null && !why.isEmpty()) fields.put("reason", why);
        events.add(type, fields);
    }

    Map<String, Object> state(boolean guest) {
        List<Map<String, Object>> projected = new ArrayList<>();
        if (!guest) {
            for (Tour t : items) projected.add(t.toMap());
        }
        Map<String, Object> out = Json.fields("ok", true, "revision", revision, "items", projected,
                "active", guest ? "" : activeId, "state", guest ? "idle" : state);
        if (!guest && reason != null && !reason.isEmpty()) {
            out.put("reason", reason);
        } else if (guest) {
            out.put("reason", "privacy");
        }
        return out;
    }

    boolean paid() { return access.isPro(); }
    int count() { return items.size(); }
    int revision() { return revision; }
    List<Tour> catalog() { return items; }
    String activeId() { return activeId; }
    String activeLabel() { return activeLabel; }
    String activeState() { return state; }
    boolean activeIsDynamic() { return dynamic; }
    String activeCardId() { return activeCardId; }
    String testCardId() { return testCardId; }
    long nextAdvanceAt() { return nextAdvanceAt; }
    long testExpiresAt() { return testExpiresAt; }
    boolean hasHudContent(boolean guest) {
        if (guest) return false;
        return !activeId.isEmpty() || (access.isPro() && !items.isEmpty());
    }
    CameraProfiles profilesOrNull() {
        return cameras == null ? null : cameras.get();
    }
}
