package co.tbrkr.herald;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import static co.tbrkr.herald.Json.fields;
import static co.tbrkr.herald.PureTest.*;

/**
 * Deterministic JVM suite for Release 1 T14 named camera tours, dynamic HA tours,
 * fake monotonic clocks, bounded warm-player pool, stale callbacks, expiry downgrade,
 * Guest privacy, TV remote editor and HUD controls.
 */
final class TourTest {
    private static final String BASE_CAM = "rtsp://cam.invalid/";
    private static final String TOKEN_A = "tourTokenAlpha123456789012";
    private static final String TOKEN_B = "tourTokenBeta1234567890123";

    static void run() throws Exception {
        CameraTours.WallHealth wall = new CameraTours.WallHealth(2);
        eq(null, wall.update(0, "failed"), "one connecting cell");
        eq(null, wall.update(0, "failed"), "same failure twice");
        eq("playing", wall.update(1, "playing"), "other camera succeeded");
        eq("failed", wall.update(1, "failed"), "all cameras lost after first frame");
        eq("playing", wall.update(0, "playing"), "recovered cell");
        sharedContract();
        wireContractAndRoles();
        persistenceAndStoreFailures();
        monotonicTimingAndStateMachine();
        testSampleSeparateFromRunning();
        dynamicHaToursAndWebRtc();
        ordinaryMonitorAndOwnerIsolation();
        feedLossAndLifecycle();
        guestPrivacy();
        entitlementExpiryAndManualPageFive();
        warmPoolSessionsAndStaleCallbacks();
        editorAndHudControls();
    }

    private static final class Rig {
        final Fake f;
        final Entitlements entitlements;
        final AtomicLong mono = new AtomicLong(10_000L);
        final String admin;
        final String manager;
        final String household;
        final String sender;
        final MemoryStore store;

        Rig(boolean pro, FreePolicy policy, MemoryStore existingStore) throws IOException {
            this.entitlements = Entitlements.memory(pro, policy);
            this.store = existingStore != null ? existingStore : new MemoryStore();
            this.f = new Fake();
            this.f.settings.setEntitlements(entitlements);
            this.f.chips.setEntitlements(entitlements);
            this.f.api = new Api(f, f.auth, f.events, f.settings, (revision, port) -> f.reboundPort = port,
                    "device", "model", "0.1.0", f.cards, f.chips, f.images, f.requestIds, entitlements);
            this.f.cards.installViewing(new ViewingPolicy(null, entitlements, f.settings::hasCategory,
                    mono::get, () -> 720, f.events), f.auth);
            this.f.cards.installTours(new CameraTours(this.store, entitlements,
                    () -> f.cameraProfiles, f.settings, mono::get, f.events), f.auth);
            this.f.cameraProfiles.setOnRemoved(f.cards::onCameraRemoved);
            this.admin = f.issue("Home Assistant");
            this.manager = pair(Auth.Role.MANAGER, "Manager Phone");
            this.household = pair(Auth.Role.HOUSEHOLD, "Household Phone");
            this.sender = pair(Auth.Role.SENDER, "Sender Phone");
        }

        private String pair(Auth.Role role, String name) throws IOException {
            ok(f.request("POST", "/v1/pair/start", "", Json.stringify(fields("client", name, "role", role.key))));
            return (String) ok(f.request("POST", "/v1/pair/finish", "",
                    Json.stringify(fields("client", name, "code", f.displayed, "role", role.key)))).get("token");
        }

        void addCameras(String... keys) {
            for (String k : keys) {
                f.cameraProfiles.put(k, fields("name", "Cam " + k.toUpperCase(java.util.Locale.ROOT),
                        "url", BASE_CAM + "wm-" + k));
            }
        }

        Reply call(String token, String method, String path, Map<String, Object> body) throws IOException {
            return f.request(method, path, token == null ? "" : bearer(token),
                    body == null ? "" : Json.stringify(body));
        }

        void advanceMono(long ms) {
            mono.addAndGet(ms);
            f.cards.tick();
        }
    }

    private static final class MemoryStore implements FreePolicy.Store {
        String data;
        boolean failWrite;
        int writes;

        @Override public String read() { return data; }

        @Override public void commit(String marker) throws IOException {
            if (failWrite) throw new IOException("disk full");
            data = marker;
            writes++;
        }
    }

    private static Map<String, Object> tourDoc(String id, String name, String mode, List<String> feeds,
            int interval, String preload, Integer max, String start) {
        Map<String, Object> m = fields("id", id, "name", name, "mode", mode,
                "feeds", feeds, "interval", interval, "preload", preload, "start", start);
        if (max != null) m.put("max", max);
        return m;
    }

    @SuppressWarnings("unchecked")
    private static void sharedContract() throws IOException {
        Rig tv = new Rig(true, FreePolicy.CURRENT, null);
        tv.addCameras("cam1", "cam2", "cam3", "cam4", "cam5");
        var source = java.nio.file.Path.of(System.getProperty("herald.fixtures", "tests/fixtures"), "tours_r1.json");
        Map<String,String> actors = Map.of("admin", tv.admin, "manager", tv.manager, "household", tv.household, "sender", tv.sender);
        int i = 0;
        for (Map<String,Object> row : (List<Map<String,Object>>)Json.parse(java.nio.file.Files.readString(source)).get("http")) {
            String label = "tour contract " + (i++) + " " + row;
            if (row.containsKey("ms")) { tv.advanceMono(((Number)row.get("ms")).longValue()); continue; }
            if (row.containsKey("lapse")) { tv.entitlements.setPlayPro(false); tv.advanceMono(1); continue; }
            Reply res = tv.call(actors.get(row.getOrDefault("actor", "admin")), (String)row.get("method"),
                    "/v1/" + row.get("path"), (Map<String,Object>)row.get("body"));
            Map<String,Object> received = Json.parse(res.body);
            eq(((Number)row.get("status")).intValue(), res.code, label + " " + received.get("error"));
            Map<String,Object> expect = (Map<String,Object>)row.getOrDefault("expect", Map.of());
            for (String k : expect.keySet()) eq(expect.get(k), received.get(k), label + " " + k);
            check(!res.body.contains("camera.invalid") && !res.body.contains("cam.invalid"), "source-free state");
        }
        pass("tour contract across Android, Samsung and LG: " + i + " steps");
    }

    private static void wireContractAndRoles() throws IOException {
        Rig r = new Rig(true, FreePolicy.CURRENT, null);
        r.addCameras("front", "back", "side");

        // Capabilities advertised only on authenticated status and managing /v1/companion.
        Map<String, Object> info = ok(r.call(null, "GET", "/v1/info", null));
        check(!info.containsKey("tours_v1"), "info omits tours_v1");
        Map<String, Object> status = ok(r.call(r.admin, "GET", "/v1/status", null));
        eq(true, status.get("tours_v1"), "status advertises tours_v1");
        eq(true, ok(r.call(r.manager, "GET", "/v1/companion", null)).get("tours_v1"), "manager companion tours_v1");
        check(!ok(r.call(r.household, "GET", "/v1/companion", null)).containsKey("tours_v1"), "household omits tours_v1");
        check(!ok(r.call(r.sender, "GET", "/v1/companion", null)).containsKey("tours_v1"), "sender omits tours_v1");

        // Unauthenticated and non-managing roles denied.
        eq(401, r.call(null, "GET", "/v1/tours", null).code, "unauth GET tours");
        eq(401, r.call(null, "PUT", "/v1/tours", fields("revision", 0, "items", List.of())).code, "unauth PUT tours");
        eq(401, r.call(null, "POST", "/v1/tours/run", fields("id", "t1", "action", "start")).code, "unauth run");
        for (String nonMgr : List.of(r.sender, r.household)) {
            error(r.call(nonMgr, "GET", "/v1/tours", null), 403, "access denied");
            error(r.call(nonMgr, "PUT", "/v1/tours", fields("revision", 0, "items", List.of())), 403, "access denied");
            error(r.call(nonMgr, "POST", "/v1/tours/run", fields("id", "t1", "action", "start")), 403, "access denied");
        }

        // Method and query validation.
        error(r.call(r.admin, "GET", "/v1/tours?foo=1", null), 400, "bad query");
        error(r.call(r.admin, "POST", "/v1/tours/run?foo=1", fields("id", "t1", "action", "stop")), 400, "bad query");
        error(r.call(r.admin, "DELETE", "/v1/tours", null), 405, "method not allowed");
        error(r.call(r.admin, "POST", "/v1/tours", fields("revision", 0, "items", List.of())), 405, "method not allowed");
        error(r.call(r.admin, "GET", "/v1/tours/run", null), 405, "method not allowed");

        // Initial response shape.
        Map<String, Object> init = ok(r.call(r.manager, "GET", "/v1/tours", null));
        eq(java.util.Set.of("ok", "revision", "items", "active", "state"), init.keySet(), "exact initial keys");
        eq(0, ((Number) init.get("revision")).intValue(), "initial revision");
        eq(List.of(), init.get("items"), "initial items");
        eq("", init.get("active"), "initial active");
        eq("idle", init.get("state"), "initial state");

        // Structural validation rejections (400 bad tour).
        error(r.call(r.admin, "PUT", "/v1/tours", fields("revision", 0, "items", List.of(), "extra", 1)), 400, "bad tour");
        error(r.call(r.admin, "PUT", "/v1/tours", fields("revision", 0.5, "items", List.of())), 400, "bad tour");
        error(r.call(r.admin, "PUT", "/v1/tours", fields("revision", true, "items", List.of())), 400, "bad tour");
        error(r.call(r.admin, "PUT", "/v1/tours", fields("revision", 0, "items", List.of(
                tourDoc("t1", "Bad <script>", "rotate", List.of("front"), 15, "next", null, "minimized")))), 400, "bad tour");
        error(r.call(r.admin, "PUT", "/v1/tours", fields("revision", 0, "items", List.of(
                tourDoc("t1", "rtsp://leak", "rotate", List.of("front"), 15, "next", null, "minimized")))), 400, "bad tour");
        error(r.call(r.admin, "PUT", "/v1/tours", fields("revision", 0, "items", List.of(
                tourDoc("t1", "user@host", "rotate", List.of("front"), 15, "next", null, "minimized")))), 400, "bad tour");
        error(r.call(r.admin, "PUT", "/v1/tours", fields("revision", 0, "items", List.of(
                tourDoc("t1", "A".repeat(41), "rotate", List.of("front"), 15, "next", null, "minimized")))), 400, "bad tour");
        error(r.call(r.admin, "PUT", "/v1/tours", fields("revision", 0, "items", List.of(
                tourDoc("t1", "Single", "single", List.of("front"), 15, "next", null, "minimized")))), 400, "bad tour");
        error(r.call(r.admin, "PUT", "/v1/tours", fields("revision", 0, "items", List.of(
                tourDoc("t1", "Dup feed", "rotate", List.of("front", "front"), 15, "next", null, "minimized")))), 400, "bad tour");
        error(r.call(r.admin, "PUT", "/v1/tours", fields("revision", 0, "items", List.of(
                tourDoc("t1", "Short", "rotate", List.of("front"), 4, "next", null, "minimized")))), 400, "bad tour");
        error(r.call(r.admin, "PUT", "/v1/tours", fields("revision", 0, "items", List.of(
                tourDoc("t1", "Long", "rotate", List.of("front"), 601, "next", null, "minimized")))), 400, "bad tour");
        error(r.call(r.admin, "PUT", "/v1/tours", fields("revision", 0, "items", List.of(
                tourDoc("t1", "RotateMax", "rotate", List.of("front"), 15, "next", 4, "minimized")))), 400, "bad tour");
        error(r.call(r.admin, "PUT", "/v1/tours", fields("revision", 0, "items", List.of(
                tourDoc("t1", "WallPreload", "wall", List.of("front"), 15, "next", 4, "minimized")))), 400, "bad tour");
        error(r.call(r.admin, "PUT", "/v1/tours", fields("revision", 0, "items", List.of(
                tourDoc("t1", "WallMax10", "wall", List.of("front"), 15, "on_demand", 10, "minimized")))), 400, "bad tour");
        error(r.call(r.admin, "PUT", "/v1/tours", fields("revision", 0, "items", List.of(
                tourDoc("t1", "BadStart", "rotate", List.of("front"), 15, "next", null, "fullscreen")))), 400, "bad tour");
        // Duplicate tour IDs rejected.
        error(r.call(r.admin, "PUT", "/v1/tours", fields("revision", 0, "items", List.of(
                tourDoc("dup", "One", "rotate", List.of("front"), 15, "next", null, "minimized"),
                tourDoc("dup", "Two", "rotate", List.of("back"), 15, "next", null, "minimized")))), 400, "bad tour");
        // 16 distinct feeds accepted; 17 feeds rejected.
        List<String> sixteen = new ArrayList<>(List.of("front", "back", "side"));
        for (int i = 4; i <= 16; i++) {
            String k = "cam" + i;
            r.addCameras(k);
            sixteen.add(k);
        }
        List<String> seventeen = new ArrayList<>(sixteen);
        seventeen.add("cam17");
        error(r.call(r.admin, "PUT", "/v1/tours", fields("revision", 0, "items", List.of(
                tourDoc("t17", "Too Many", "rotate", seventeen, 15, "next", null, "minimized")))), 400, "bad tour");
        // Missing camera reference rejected with 409 camera missing.
        error(r.call(r.admin, "PUT", "/v1/tours", fields("revision", 0, "items", List.of(
                tourDoc("t1", "Missing", "rotate", List.of("ghost"), 15, "next", null, "minimized")))), 409, "camera missing");

        // 8 tours succeed; 9th fails with 409 too many tours.
        List<Map<String, Object>> eight = new ArrayList<>();
        for (int i = 1; i <= 8; i++) {
            eight.add(tourDoc("tour_" + i, "Tour " + i, i % 2 == 0 ? "wall" : "rotate",
                    i == 1 ? sixteen : List.of("front", "back"), 15, i % 2 == 0 ? "on_demand" : "next",
                    i % 2 == 0 ? 4 : null, "minimized"));
        }
        Map<String, Object> saved = ok(r.call(r.manager, "PUT", "/v1/tours", fields("revision", 0, "items", eight)));
        eq(1, ((Number) saved.get("revision")).intValue(), "revision incremented to 1");
        eq(8, ((List<?>) saved.get("items")).size(), "8 saved tours");
        check(!Json.stringify(saved).contains(BASE_CAM), "response never leaks camera URLs");
        check(!r.store.data.contains(BASE_CAM), "disk store never persists camera URLs");

        // Stale revision fails cleanly without altering catalog.
        error(r.call(r.admin, "PUT", "/v1/tours", fields("revision", 0, "items", List.of())), 409, "revision conflict");
        // 9th tour fails with 409 too many tours.
        List<Map<String, Object>> nine = new ArrayList<>(eight);
        nine.add(tourDoc("tour_9", "Tour 9", "rotate", List.of("side"), 15, "next", null, "minimized"));
        error(r.call(r.admin, "PUT", "/v1/tours", fields("revision", 1, "items", nine)), 409, "too many tours");
        // No-op write leaves revision unchanged.
        Map<String, Object> noop = ok(r.call(r.admin, "PUT", "/v1/tours", fields("revision", 1, "items", eight)));
        eq(1, ((Number) noop.get("revision")).intValue(), "no-op does not bump revision");

        pass("tours wire contract, capabilities, roles, closed schema, capacity and revision checks");
    }

    private static void persistenceAndStoreFailures() throws IOException {
        MemoryStore sharedStore = new MemoryStore();
        Rig r = new Rig(true, FreePolicy.CURRENT, sharedStore);
        r.addCameras("front", "back");
        ok(r.call(r.admin, "PUT", "/v1/tours", fields("revision", 0, "items", List.of(
                tourDoc("patrol", "Patrol", "rotate", List.of("front", "back"), 15, "next", null, "minimized")))));
        ok(r.call(r.admin, "POST", "/v1/tours/run", fields("id", "patrol", "action", "start")));
        eq("patrol", r.f.cards.tours().activeId(), "running before store failure");

        // Disk failure returns 500 and preserves both catalog and active tour.
        sharedStore.failWrite = true;
        error(r.call(r.admin, "PUT", "/v1/tours", fields("revision", 1, "items", List.of())), 500, "store failed");
        eq(1, ((Number) ok(r.call(r.admin, "GET", "/v1/tours", null)).get("revision")).intValue(), "revision preserved on 500");
        eq("patrol", r.f.cards.tours().activeId(), "active tour preserved on 500");
        sharedStore.failWrite = false;

        // Restart reloads saved catalog and revision, and NEVER silently restarts the active tour.
        Rig rebooted = new Rig(true, FreePolicy.CURRENT, sharedStore);
        rebooted.addCameras("front", "back");
        Map<String, Object> afterBoot = ok(rebooted.call(rebooted.admin, "GET", "/v1/tours", null));
        eq(1, ((Number) afterBoot.get("revision")).intValue(), "revision survived restart");
        eq(1, ((List<?>) afterBoot.get("items")).size(), "saved tour survived restart");
        eq("", afterBoot.get("active"), "no silent restart at boot");
        eq("idle", afterBoot.get("state"), "idle after boot");
        eq(0, rebooted.f.cards.showing().size(), "no monitor card on boot");

        // Corrupt disk file falls back safely to empty catalog without crashing.
        MemoryStore corrupt = new MemoryStore();
        corrupt.data = "{not valid json";
        Rig recovered = new Rig(true, FreePolicy.CURRENT, corrupt);
        eq(0, ((List<?>) ok(recovered.call(recovered.admin, "GET", "/v1/tours", null)).get("items")).size(), "corrupt fallback");

        pass("tours atomic persistence, 500 store rollback, corrupt fallback and no boot auto-restart");
    }

    private static void monotonicTimingAndStateMachine() throws IOException {
        Rig r = new Rig(true, FreePolicy.CURRENT, null);
        r.addCameras("a", "b", "c", "d", "e", "f");
        ok(r.call(r.admin, "PUT", "/v1/tours", fields("revision", 0, "items", List.of(
                tourDoc("fast", "Fast 5s", "rotate", List.of("a", "b", "c"), 5, "next", null, "minimized"),
                tourDoc("std", "Standard 15s", "rotate", List.of("a", "b", "c"), 15, "all", null, "expanded"),
                tourDoc("slow_wall", "Slow Wall", "wall", List.of("a", "b", "c", "d", "e", "f"), 600, "on_demand", 4, "minimized")
        ))));

        // Wrong states while idle.
        error(r.call(r.admin, "POST", "/v1/tours/run", fields("id", "fast", "action", "pause")), 409, "tour inactive");
        error(r.call(r.admin, "POST", "/v1/tours/run", fields("id", "fast", "action", "resume")), 409, "tour inactive");
        error(r.call(r.admin, "POST", "/v1/tours/run", fields("id", "fast", "action", "stop")), 409, "tour inactive");
        error(r.call(r.admin, "POST", "/v1/tours/run", fields("id", "fast", "action", "next")), 409, "tour inactive");
        error(r.call(r.admin, "POST", "/v1/tours/run", fields("id", "missing", "action", "start")), 404, "unknown tour");

        // 5-second rotation, muted, no new focus, immune to wall-clock jumps.
        Map<String, Object> started = ok(r.call(r.admin, "POST", "/v1/tours/run", fields("id", "fast", "action", "start")));
        eq("fast", started.get("active"), "fast active");
        eq("running", started.get("state"), "fast running");
        eq(1, r.f.cards.showing().size(), "tour card showing");
        CardBoard.Entry entry = r.f.cards.showing().get(0);
        // good-test: 2026-12-20 — camera tours must start muted.
        check(entry.spec.forceMute, "tour starts muted");
        eq(true, entry.spec.video.get("muted"), "video muted");
        eq("none", entry.appearance.fields.get("sound"), "sound none");
        eq(null, r.f.cards.focusOwner(), "tour takes no new focus");
        eq(0, entry.streamIndex, "starts on feed 0");
        eq(BASE_CAM + "wm-a", entry.spec.video.get("url"), "feed 0 watermark");

        // Jump wall clock forward 2 hours: monotonic interval does not fire early!
        r.f.now += 7_200_000L;
        r.f.cards.tick();
        eq(0, r.f.cards.showing().get(0).streamIndex, "wall clock jump does not advance tour");

        r.advanceMono(4999);
        eq(0, r.f.cards.showing().get(0).streamIndex, "still feed 0 at 4999ms");
        r.advanceMono(1);
        eq(1, r.f.cards.showing().get(0).streamIndex, "advanced to feed 1 at 5000ms");
        eq(BASE_CAM + "wm-b", r.f.cards.showing().get(0).spec.video.get("url"), "feed 1 watermark");

        // Switch to 15s tour (expanded, still no new focus!) and test pause/resume/step dwell reset.
        ok(r.call(r.manager, "POST", "/v1/tours/run", fields("id", "std", "action", "start")));
        eq("std", r.f.cards.tours().activeId(), "manager replaced saved tour");
        eq(true, r.f.cards.showing().get(0).expanded, "expanded start honored");
        eq(null, r.f.cards.focusOwner(), "expanded tour still takes no automatic focus");
        r.f.cards.cameraKey();
        eq(r.f.cards.showing().get(0).spec, r.f.cards.focusOwner(), "the camera key gives it the remote");
        r.advanceMono(12_000);
        eq(0, r.f.cards.showing().get(0).streamIndex, "still feed 0 at 12s");

        // Pause freezes advancement only.
        Map<String, Object> paused = ok(r.call(r.admin, "POST", "/v1/tours/run", fields("id", "std", "action", "pause")));
        eq("paused", paused.get("state"), "paused state");
        error(r.call(r.admin, "POST", "/v1/tours/run", fields("id", "std", "action", "pause")), 409, "tour inactive");
        r.advanceMono(60_000);
        eq(0, r.f.cards.showing().get(0).streamIndex, "pause froze advancement");

        // Manual step while paused works and stays paused.
        ok(r.call(r.admin, "POST", "/v1/tours/run", fields("id", "std", "action", "next")));
        eq(1, r.f.cards.showing().get(0).streamIndex, "step next while paused");
        eq("paused", r.f.cards.tours().activeState(), "remains paused after step");
        ok(r.call(r.admin, "POST", "/v1/tours/run", fields("id", "std", "action", "previous")));
        eq(0, r.f.cards.showing().get(0).streamIndex, "step previous wraps/backs while paused");
        r.advanceMono(30_000);
        eq(0, r.f.cards.showing().get(0).streamIndex, "still paused");

        // Resume starts a FULL 15-second interval.
        Map<String, Object> resumed = ok(r.call(r.admin, "POST", "/v1/tours/run", fields("id", "std", "action", "resume")));
        eq("running", resumed.get("state"), "resumed");
        error(r.call(r.admin, "POST", "/v1/tours/run", fields("id", "std", "action", "resume")), 409, "tour inactive");
        r.advanceMono(14_999);
        eq(0, r.f.cards.showing().get(0).streamIndex, "full interval: still 0 at 14999ms");
        r.advanceMono(1);
        eq(1, r.f.cards.showing().get(0).streamIndex, "full interval: advances to 1 at 15000ms");

        // Manual step while running resets dwell to full 15s.
        r.advanceMono(13_000);
        ok(r.call(r.admin, "POST", "/v1/tours/run", fields("id", "std", "action", "next")));
        eq(2, r.f.cards.showing().get(0).streamIndex, "manual next to 2");
        r.advanceMono(14_999);
        eq(2, r.f.cards.showing().get(0).streamIndex, "dwell reset: still 2 at 14999ms");
        r.advanceMono(1);
        eq(0, r.f.cards.showing().get(0).streamIndex, "wrapped to 0 after full 15s");

        // Deliberate TV remote focus + RIGHT resets dwell too.
        r.advanceMono(13_000);
        r.f.cards.focusMonitor(r.f.cards.showing().get(0).spec.id);
        check(r.f.cards.monitorDirection(r.f.cards.showing().get(0).spec, KeyPolicy.RIGHT), "remote right steps tour");
        eq(1, r.f.cards.showing().get(0).streamIndex, "remote stepped to 1");
        r.advanceMono(14_999);
        eq(1, r.f.cards.showing().get(0).streamIndex, "remote step reset dwell");
        r.advanceMono(1);
        eq(2, r.f.cards.showing().get(0).streamIndex, "advances after remote dwell");

        // 600-second wall paging.
        ok(r.call(r.admin, "POST", "/v1/tours/run", fields("id", "slow_wall", "action", "start")));
        eq(4, r.f.cards.showing().get(0).spec.wall.size(), "wall page 0 has 4 cells");
        r.advanceMono(599_999);
        eq(0, r.f.cards.showing().get(0).streamIndex, "wall still page 0 at 599999ms");
        r.advanceMono(1);
        eq(1, r.f.cards.showing().get(0).streamIndex, "wall page 1 at 600000ms");
        eq(2, r.f.cards.showing().get(0).spec.wall.size(), "wall page 1 has 2 cells");

        // Stop cleans up.
        error(r.call(r.admin, "POST", "/v1/tours/run", fields("id", "fast", "action", "stop")), 409, "tour inactive");
        Map<String, Object> stopped = ok(r.call(r.admin, "POST", "/v1/tours/run", fields("id", "slow_wall", "action", "stop")));
        eq("", stopped.get("active"), "idle active after stop");
        eq("idle", stopped.get("state"), "idle state after stop");
        eq(0, r.f.cards.showing().size(), "card removed on stop");

        pass("tours monotonic 5/15/600s timing, pause/resume/step dwell reset, no auto-focus and wall paging");
    }

    private static void testSampleSeparateFromRunning() throws IOException {
        Rig r = new Rig(true, FreePolicy.CURRENT, null);
        r.addCameras("a", "b", "c");
        ok(r.call(r.admin, "PUT", "/v1/tours", fields("revision", 0, "items", List.of(
                tourDoc("running_t", "Running", "rotate", List.of("a", "b"), 15, "next", null, "minimized"),
                tourDoc("sample_t", "Sample", "rotate", List.of("c"), 15, "all", null, "minimized")
        ))));

        ok(r.call(r.admin, "POST", "/v1/tours/run", fields("id", "running_t", "action", "start")));
        r.advanceMono(15_000);
        eq(1, r.f.cards.showing().get(0).streamIndex, "running tour at index 1");
        long dwellBefore = r.f.cards.tours().nextAdvanceAt();

        // Trigger silent 12s test of sample_t while running_t is active.
        Map<String, Object> testReply = ok(r.call(r.manager, "POST", "/v1/tours/run",
                fields("id", "sample_t", "action", "test")));
        eq("running_t", testReply.get("active"), "test does not change active tour");
        eq("running", testReply.get("state"), "test does not change active state");
        eq(dwellBefore, r.f.cards.tours().nextAdvanceAt(), "test does not disturb dwell timer");
        eq(2, r.f.cards.showing().size(), "both running tour and 12s test visible");

        CardBoard.Entry testEntry = null;
        for (CardBoard.Entry e : r.f.cards.showing()) if (e.monitor.tourTest) testEntry = e;
        check(testEntry != null, "test monitor entry present");
        check(testEntry.spec.forceMute, "test sample is silent");
        eq("never", testEntry.spec.style.fields.get("focus"), "test sample takes no focus");
        eq("on_demand", testEntry.monitor.preload, "test sample does not warm spares");

        r.advanceMono(11_999);
        eq(2, r.f.cards.showing().size(), "test still open at 11999ms");
        r.advanceMono(1);
        eq(1, r.f.cards.showing().size(), "test expired at 12000ms");
        eq("running_t", r.f.cards.tours().activeId(), "running tour still active after test expiry");
        eq(1, r.f.cards.showing().get(0).streamIndex, "running tour cursor preserved across test");

        ok(r.call(r.admin, "POST", "/v1/tours/run", fields("id", "sample_t", "action", "test")));
        ok(r.call(r.admin, "PUT", "/v1/tours", fields("revision", 1, "items", List.of(
                tourDoc("running_t", "Running", "rotate", List.of("a", "b"), 15, "next", null, "minimized")))));
        eq(1, r.f.cards.showing().size(), "delete releases only the test monitor");
        eq("running_t", r.f.cards.tours().activeId(), "sample deletion leaves running tour alone");
        pass("tours silent 12s test preview stays separate from running tour and cursor");
    }

    @SuppressWarnings("unchecked")
    private static void dynamicHaToursAndWebRtc() throws IOException {
        Rig r = new Rig(true, FreePolicy.CURRENT, null);
        String admin2 = r.f.issue("Second HA");

        // Dynamic tour with WebRTC token + direct URL, never persisted or returned.
        Map<String, Object> monitor = fields("mode", "rotate", "interval", 15, "preload", "next",
                "start", "minimized", "title", "HA Patrol", "streams", List.of(
                        fields("name", "Ring Front", "webrtc", fields("token", TOKEN_A), "muted", false),
                        fields("name", "Driveway", "url", BASE_CAM + "secret-driveway")));
        Map<String, Object> res = ok(r.call(r.admin, "POST", "/v1/tours/run",
                fields("id", "ha_patrol", "action", "start", "monitor", monitor)));
        eq("ha_patrol", res.get("active"), "dynamic active id");
        eq("running", res.get("state"), "dynamic state running");
        eq(List.of(), res.get("items"), "dynamic tour never added to saved catalog");
        check(!Json.stringify(res).contains("secret-driveway") && !Json.stringify(res).contains(TOKEN_A),
                "dynamic response leaks no source or token");
        check(r.store.data == null, "dynamic tour never persisted");

        // WebRTC token claimed for HA client, muted enforced even though monitor sent muted:false!
        Map<String, Object> tokens = (Map<String, Object>) ok(r.call(r.admin, "GET", "/v1/webrtc", null)).get("tokens");
        check(tokens.containsKey(TOKEN_A), "WebRTC token claimed for dynamic tour");
        CardBoard.Entry live = r.f.cards.showing().get(0);
        check(live.spec.forceMute && Boolean.TRUE.equals(live.spec.video.get("muted")), "dynamic tour forced muted");

        // Another client cannot replace or operate HA's dynamic tour.
        error(r.call(admin2, "POST", "/v1/tours/run", fields("id", "ha_patrol", "action", "pause")), 409, "tour conflict");
        error(r.call(r.manager, "POST", "/v1/tours/run", fields("id", "ha_patrol", "action", "stop")), 409, "tour conflict");
        Map<String, Object> rivalMon = fields("mode", "rotate", "interval", 15, "preload", "next",
                "streams", List.of(fields("name", "Rival", "webrtc", fields("token", TOKEN_B))));
        error(r.call(admin2, "POST", "/v1/tours/run",
                fields("id", "rival", "action", "start", "monitor", rivalMon)), 409, "tour conflict");
        // Rejected rival WebRTC token was immediately retired!
        Map<String, Object> rivalTokens = (Map<String, Object>) ok(r.call(admin2, "GET", "/v1/webrtc", null)).get("tokens");
        check(rivalTokens.isEmpty(), "rejected dynamic tour retired its WebRTC token");

        // Same owner can pause, step, resume, and replace its own dynamic tour keeping shared tokens and retiring dropped ones.
        ok(r.call(r.admin, "POST", "/v1/tours/run", fields("id", "ha_patrol", "action", "pause")));
        eq("paused", r.f.cards.tours().activeState(), "owner paused dynamic tour");
        ok(r.call(r.admin, "POST", "/v1/tours/run", fields("id", "ha_patrol", "action", "next")));
        eq(1, r.f.cards.showing().get(0).streamIndex, "owner stepped dynamic tour");
        ok(r.call(r.admin, "POST", "/v1/tours/run", fields("id", "ha_patrol", "action", "resume")));
        Map<String, Object> replacementMon = fields("mode", "rotate", "interval", 15, "preload", "next",
                "streams", List.of(fields("name", "Keep", "webrtc", fields("token", TOKEN_B))));
        ok(r.call(r.admin, "POST", "/v1/tours/run",
                fields("id", "ha_patrol_2", "action", "start", "monitor", replacementMon)));
        eq("ha_patrol_2", r.f.cards.tours().activeId(), "same owner replaced dynamic tour");
        Map<String, Object> afterReplaceTokens = (Map<String, Object>) ok(r.call(r.admin, "GET", "/v1/webrtc", null)).get("tokens");
        check(!afterReplaceTokens.containsKey(TOKEN_A) && afterReplaceTokens.containsKey(TOKEN_B),
                "dynamic replacement retired old token and kept new token");

        // Invalid dynamic mode ("single") and monitor on non-start action rejected and retire tokens.
        String tokenC = "tourTokenGamma123456789012";
        Map<String, Object> badSingle = fields("mode", "single",
                "streams", List.of(fields("name", "Bad", "webrtc", fields("token", tokenC))));
        error(r.call(r.admin, "POST", "/v1/tours/run",
                fields("id", "bad_single", "action", "start", "monitor", badSingle)), 400, "bad tour");
        error(r.call(r.admin, "POST", "/v1/tours/run",
                fields("id", "ha_patrol_2", "action", "stop", "monitor", badSingle)), 400, "bad tour");
        Map<String, Object> stillTokens = (Map<String, Object>) ok(r.call(r.admin, "GET", "/v1/webrtc", null)).get("tokens");
        check(!stillTokens.containsKey(tokenC) && stillTokens.containsKey(TOKEN_B), "rejected monitor retired its token only");

        // Manager revoking the dynamic owner client via /v1/companion/clients/<id> also revokes the dynamic tour!
        String adminOpaque = null;
        for (Auth.Client c : r.f.auth.localClients()) if ("Home Assistant".equals(c.name)) adminOpaque = c.opaqueId();
        check(adminOpaque != null, "admin opaque id");
        ok(r.call(r.manager, "DELETE", "/v1/companion/clients/" + adminOpaque, null));
        eq("", r.f.cards.tours().activeId(), "client revocation stopped dynamic tour");
        eq("idle", r.f.cards.tours().activeState(), "idle after client revocation");
        eq("owner_removed", r.f.cards.tours().state(false).get("reason"), "owner_removed reason");
        eq(0, r.f.cards.showing().size(), "dynamic tour card closed on client revocation");
        check(WebRtcSessions.keys().isEmpty(), "all dynamic WebRTC tokens retired on client revocation");

        // Also verify DELETE /v1/clients/self revokes a dynamic tour.
        ok(r.call(admin2, "POST", "/v1/tours/run", fields("id", "self_dyn", "action", "start", "monitor", replacementMon)));
        eq("self_dyn", r.f.cards.tours().activeId(), "admin2 dynamic tour active");
        ok(r.call(admin2, "DELETE", "/v1/clients/self", null));
        eq("", r.f.cards.tours().activeId(), "self unpair revoked dynamic tour");
        check(WebRtcSessions.keys().isEmpty(), "all dynamic WebRTC tokens retired on self unpair");

        pass("dynamic HA tours ephemeral sources, WebRTC claim/retire, owner lock and unpair revocation");
    }

    private static void ordinaryMonitorAndOwnerIsolation() throws IOException {
        Rig r = new Rig(true, FreePolicy.CURRENT, null);
        r.addCameras("a", "b");
        ok(r.call(r.admin, "PUT", "/v1/tours", fields("revision", 0, "items", List.of(
                tourDoc("patrol", "Patrol", "rotate", List.of("a", "b"), 15, "next", null, "minimized")))));

        // Open an ordinary monitor with id "monitor".
        ok(r.call(r.admin, "POST", "/v1/monitors", fields("id", "monitor", "mode", "single",
                "streams", List.of(BASE_CAM + "ordinary"))));
        eq(1, r.f.cards.showing().size(), "ordinary monitor active");

        // Dynamic tour explicitly naming that ordinary monitor ID is rejected without replacing it.
        Map<String, Object> sameIdMon = fields("id", "monitor", "mode", "rotate", "interval", 15,
                "streams", List.of(BASE_CAM + "tour1"));
        error(r.call(r.admin, "POST", "/v1/tours/run",
                fields("id", "ha1", "action", "start", "monitor", sameIdMon)), 409, "monitor conflict");
        eq(BASE_CAM + "ordinary", r.f.cards.showing().get(0).spec.video.get("url"), "ordinary monitor intact");

        // With max_visible = 1, a tour refuses rather than evicting an ordinary monitor!
        r.f.settings.put(at("display.max_visible", 1));
        error(r.call(r.admin, "POST", "/v1/tours/run", fields("id", "patrol", "action", "start")), 409, "monitor conflict");
        eq(1, r.f.cards.showing().size(), "ordinary monitor not evicted");
        eq("monitor", r.f.cards.showing().get(0).spec.id, "ordinary monitor still visible");

        // Restore max_visible = 3: saved tour coexists in its own isolated slot without touching "monitor".
        r.f.settings.put(at("display.max_visible", 3));
        ok(r.call(r.admin, "POST", "/v1/tours/run", fields("id", "patrol", "action", "start")));
        eq(2, r.f.cards.showing().size(), "ordinary monitor and tour coexist");
        String tourCardId = r.f.cards.tours().activeCardId();
        check(!"monitor".equals(tourCardId), "tour uses isolated card ID");
        // Ordinary monitor POST cannot overwrite the active tour's card ID either.
        error(r.call(r.admin, "POST", "/v1/monitors", fields("id", tourCardId, "streams", List.of(BASE_CAM + "hijack"))),
                409, "monitor conflict");

        pass("ordinary monitors are never replaced or evicted by tours");
    }

    private static void feedLossAndLifecycle() throws IOException {
        Rig r = new Rig(true, FreePolicy.CURRENT, null);
        r.addCameras("a", "b");
        ok(r.call(r.admin, "PUT", "/v1/tours", fields("revision", 0, "items", List.of(
                tourDoc("p", "Porch", "rotate", List.of("a", "b"), 15, "next", null, "minimized")))));

        // Feed 0 fails -> stays running until next advance; feed 1 plays -> keeps running!
        ok(r.call(r.admin, "POST", "/v1/tours/run", fields("id", "p", "action", "start")));
        r.f.cards.videoMedia(r.f.cards.showing().get(0).spec, "failed", false, "timeout");
        eq("running", r.f.cards.tours().activeState(), "single lost feed keeps tour alive until advance");
        r.advanceMono(15_000);
        eq(1, r.f.cards.showing().get(0).streamIndex, "advanced to healthy feed 1");
        r.f.cards.videoMedia(r.f.cards.showing().get(0).spec, "playing", false);
        eq("running", r.f.cards.tours().activeState(), "healthy feed keeps tour running");

        // Now feed 1 ALSO fails while feed 0 is still marked failed -> no feed usable -> stops with local reason!
        r.f.cards.videoMedia(r.f.cards.showing().get(0).spec, "failed", true, "timeout");
        eq("idle", r.f.cards.tours().activeState(), "all feeds unusable stops tour");
        eq("no_usable_feeds", r.f.cards.tours().state(false).get("reason"), "local reason recorded");
        eq(0, r.f.cards.showing().size(), "card removed when no feed usable");

        // Screen off stops tour and test, and screen on does NOT silently restart!
        ok(r.call(r.admin, "POST", "/v1/tours/run", fields("id", "p", "action", "start")));
        ok(r.call(r.admin, "POST", "/v1/tours/run", fields("id", "p", "action", "test")));
        eq(2, r.f.cards.showing().size(), "tour and test showing");
        r.f.screen = false;
        r.f.cards.screen(false);
        eq("idle", r.f.cards.tours().activeState(), "screen off stopped tour");
        eq("screen_off", r.f.cards.tours().state(false).get("reason"), "screen_off reason");
        eq(0, r.f.cards.showing().size(), "both tour and test removed on sleep");
        r.f.screen = true;
        r.f.cards.screen(true);
        eq("idle", r.f.cards.tours().activeState(), "screen on does not silently restart tour");

        // Deleting a referenced camera stops running tour and blocks subsequent start with 409 camera missing!
        ok(r.call(r.admin, "POST", "/v1/tours/run", fields("id", "p", "action", "start")));
        ok(r.call(r.manager, "DELETE", "/v1/companion/cameras/b", null));
        eq("idle", r.f.cards.tours().activeState(), "camera removal stopped tour");
        eq("camera_removed", r.f.cards.tours().state(false).get("reason"), "camera_removed reason");
        error(r.call(r.admin, "POST", "/v1/tours/run", fields("id", "p", "action", "start")), 409, "camera missing");

        // Re-add camera, start, then verify pressing Dismiss on focused tour card stops tour cleanly!
        r.addCameras("b");
        ok(r.call(r.admin, "POST", "/v1/tours/run", fields("id", "p", "action", "start")));
        CardSpec tourSpec = r.f.cards.showing().get(0).spec;
        r.f.cards.focusMonitor(tourSpec.id, true);
        int dismissIdx = -1;
        for (int i = 0; i < tourSpec.buttons.size(); i++) {
            if ("dismiss".equals(tourSpec.buttons.get(i).get("action"))) dismissIdx = i;
        }
        check(dismissIdx >= 0, "tour has dismiss button");
        r.f.cards.press(tourSpec, dismissIdx);
        eq("idle", r.f.cards.tours().activeState(), "dismissing tour card stops tour");
        eq("dismissed", r.f.cards.tours().state(false).get("reason"), "dismissed reason recorded");

        // Warm-hit telemetry hook records warm handoff cleanly on CardBoard status.
        ok(r.call(r.admin, "POST", "/v1/tours/run", fields("id", "p", "action", "start")));
        r.f.cards.videoWarmHit(r.f.cards.showing().get(0).spec, true);
        @SuppressWarnings("unchecked")
        Map<String, Object> lastCam = (Map<String, Object>) r.f.cards.status().get("last_camera");
        eq(true, lastCam.get("warm_hit"), "warm_hit recorded");
        eq(true, lastCam.get("warm_ready"), "warm_ready recorded");

        // Delete the tour via PUT /v1/tours -> stops immediately!
        Map<String, Object> afterDel = ok(r.call(r.admin, "PUT", "/v1/tours", fields("revision", 1, "items", List.of())));
        eq("idle", afterDel.get("state"), "deleting active tour stops it");
        eq("deleted", afterDel.get("reason"), "deleted reason");

        pass("tours feed loss stop, screen-off cancellation, camera removal and tour deletion lifecycle");
    }

    private static void guestPrivacy() throws IOException {
        Rig r = new Rig(true, FreePolicy.CURRENT, null);
        r.addCameras("nursery", "porch");
        ok(r.call(r.admin, "PUT", "/v1/tours", fields("revision", 0, "items", List.of(
                tourDoc("private_tour", "Nursery Watch", "rotate", List.of("nursery", "porch"), 15, "next", null, "minimized")))));
        ok(r.call(r.admin, "POST", "/v1/tours/run", fields("id", "private_tour", "action", "start")));
        eq("running", r.f.cards.tours().activeState(), "running before Guest");

        // Enter Guest mode -> immediately stops tour, scrubs names from GET /v1/tours, HUD and editor!
        ok(r.call(r.admin, "PUT", "/v1/viewing", fields("revision", 0, "selection", "guest")));
        Map<String, Object> inGuest = ok(r.call(r.admin, "GET", "/v1/tours", null));
        eq(List.of(), inGuest.get("items"), "Guest hides tour items and names");
        eq("", inGuest.get("active"), "Guest active empty");
        eq("idle", inGuest.get("state"), "Guest state idle");
        eq("privacy", inGuest.get("reason"), "only Guest reports a hidden tour catalog");
        check(!Json.stringify(inGuest).contains("Nursery") && !Json.stringify(inGuest).contains("nursery"),
                "no tour or camera name leaked in Guest");
        eq(0, r.f.cards.showing().size(), "tour card scrubbed in Guest");
        error(r.call(r.admin, "POST", "/v1/tours/run", fields("id", "private_tour", "action", "start")), 409, "privacy");
        error(r.call(r.admin, "POST", "/v1/tours/run", fields("id", "private_tour", "action", "test")), 409, "privacy");

        TourEditor ed = new TourEditor(r.f.cards);
        check(!ed.status().contains("Nursery") && ed.rows().size() == 1, "TourEditor hides names in Guest");

        // Exit Guest -> catalog returns intact, stopped tour does NOT auto-resume!
        ok(r.call(r.admin, "PUT", "/v1/viewing", fields("revision", 1, "selection", "normal")));
        Map<String, Object> afterExit = ok(r.call(r.admin, "GET", "/v1/tours", null));
        eq(1, ((List<?>) afterExit.get("items")).size(), "saved tours preserved after Guest exit");
        eq("idle", afterExit.get("state"), "stopped tour does not resurrect on Guest exit");
        check(!afterExit.containsKey("reason"), "Guest exit clears the privacy marker for Companion");

        pass("tours Guest privacy stops playback, hides names and preserves catalog on exit");
    }

    private static void entitlementExpiryAndManualPageFive() throws IOException {
        // 1. Named tours require Pro on BOTH FreePolicy.CURRENT and FreePolicy.EXISTING.
        for (FreePolicy policy : List.of(FreePolicy.CURRENT, FreePolicy.EXISTING)) {
            Rig free = new Rig(false, policy, null);
            free.addCameras("a", "b", "c", "d", "e");
            eq(200, free.call(free.admin, "GET", "/v1/tours", null).code, "Free can read GET /v1/tours");
            eq(402, free.call(free.admin, "PUT", "/v1/tours", fields("revision", 0, "items", List.of(
                    tourDoc("t1", "Tour", "rotate", List.of("a"), 15, "next", null, "minimized")))).code,
                    "Free PUT tour blocked on " + (policy.existing ? "existing" : "current"));
            eq(404, free.call(free.admin, "POST", "/v1/tours/run", fields("id", "t1", "action", "start")).code,
                    "Rejected Free save did not create a tour");
        }

        // 2. Manual page-five sources remain Free on New Free (CURRENT), while 5 concurrent cells cost Pro.
        Rig newFree = new Rig(false, FreePolicy.CURRENT, null);
        List<String> fiveUrls = List.of(BASE_CAM + "1", BASE_CAM + "2", BASE_CAM + "3", BASE_CAM + "4", BASE_CAM + "5");
        ok(newFree.call(newFree.admin, "POST", "/v1/monitors", fields("id", "wall5", "mode", "wall",
                "max", 4, "preload", "on_demand", "streams", fiveUrls)));
        eq(2, newFree.f.cards.showing().get(0).monitor.streams.size(), "5 sources paginated into 4+1 pages on New Free");
        eq(4, newFree.f.cards.showing().get(0).spec.wall.size(), "page 0 has 4 cells");
        eq(402, newFree.call(newFree.admin, "POST", "/v1/monitors", fields("id", "wall5over", "mode", "wall",
                "max", 5, "preload", "on_demand", "streams", fiveUrls)).code, "5 concurrent wall cells need Pro on New Free");

        for (FreePolicy policy : List.of(FreePolicy.CURRENT, FreePolicy.EXISTING)) {
            Rig manual = new Rig(true, policy, null);
            Map<String, Object> request = Json.parse("{\"id\":\"patrol\",\"action\":\"start\",\"monitor\":{\"id\":\"patrol\",\"title\":\"Patrol\",\"mode\":\"wall\",\"max\":5,\"preload\":\"on_demand\",\"streams\":[\"rtsp://camera.invalid/feed1\",\"rtsp://camera.invalid/feed2\",\"rtsp://camera.invalid/feed3\",\"rtsp://camera.invalid/feed4\",\"rtsp://camera.invalid/feed5\"]}}");
            eq("manual", ok(manual.call(manual.admin, "POST", "/v1/tours/run", request)).get("state"),
                    "HA wall without interval starts in manual mode");
            manual.entitlements.setPlayPro(false);
            manual.advanceMono(100);
            eq(policy.existing ? 5 : 4, manual.f.cards.showing().get(0).spec.wall.size(),
                    "manual wall also observes its original limits on expiry");
            eq("pro_expired", manual.f.cards.tours().state(false).get("reason"), "expiry on manual request");
        }

        // 3. Historical rotation request on Existing Free continues to work including after restart!
        Rig existingFree = new Rig(false, FreePolicy.EXISTING, null);
        ok(existingFree.call(existingFree.admin, "POST", "/v1/monitors", fields("id", "legacy_rot", "mode", "rotate",
                "interval", 15, "preload", "all", "streams", fiveUrls)));
        eq("rotate", existingFree.f.cards.showing().get(0).monitor.mode, "existing Free keeps legacy rotation");

        // 4. Paid expiry on New Free: 6-feed wall tour (max 9, 15s) downgrades to muted manual 4-cell pages!
        Rig cur = new Rig(true, FreePolicy.CURRENT, null);
        cur.addCameras("c1", "c2", "c3", "c4", "c5", "c6");
        ok(cur.call(cur.admin, "PUT", "/v1/tours", fields("revision", 0, "items", List.of(
                tourDoc("w6", "Six Wall", "wall", List.of("c1", "c2", "c3", "c4", "c5", "c6"), 15, "on_demand", 9, "minimized"),
                tourDoc("r2", "Two Rot", "rotate", List.of("c1", "c2"), 15, "all", null, "minimized")
        ))));
        ok(cur.call(cur.admin, "POST", "/v1/tours/run", fields("id", "w6", "action", "start")));
        eq(1, cur.f.cards.showing().get(0).monitor.streams.size(), "Pro wall has 1 page of 6");
        eq(6, cur.f.cards.showing().get(0).spec.wall.size(), "6 live cells while Pro");

        // Expire Pro!
        cur.entitlements.setPlayPro(false);
        cur.advanceMono(1_000);
        Map<String, Object> expiredState = ok(cur.call(cur.admin, "GET", "/v1/tours", null));
        eq("w6", expiredState.get("active"), "downgraded tour keeps active id");
        eq("manual", expiredState.get("state"), "downgraded tour enters manual state");
        eq("pro_expired", expiredState.get("reason"), "pro_expired reason");
        CardBoard.Entry downgraded = cur.f.cards.showing().get(0);
        eq(0, downgraded.monitor.interval, "advancement stopped on expiry");
        eq("on_demand", downgraded.monitor.preload, "preloads shed on expiry");
        eq(4, downgraded.monitor.max, "New Free baseline caps wall cells at 4");
        eq(2, downgraded.monitor.streams.size(), "6 feeds split into manual pages 4+2");
        eq(4, downgraded.spec.wall.size(), "page 0 capped at 4 cells");
        check(downgraded.spec.forceMute, "remains muted after expiry");

        // Clock advance does NOT auto-page; manual stepping and stop work on Free!
        cur.advanceMono(60_000);
        eq(0, cur.f.cards.showing().get(0).streamIndex, "manual downgraded tour does not auto-advance");
        ok(cur.call(cur.admin, "POST", "/v1/tours/run", fields("id", "w6", "action", "next")));
        eq(1, cur.f.cards.showing().get(0).streamIndex, "manual page 2 (sources 5-6) reachable on Free");
        eq(2, cur.f.cards.showing().get(0).spec.wall.size(), "page 1 has remaining 2 cells");
        eq(402, cur.call(cur.admin, "POST", "/v1/tours/run", fields("id", "w6", "action", "resume")).code, "resume requires Pro");

        // Re-activating Pro does NOT silently resurrect auto-advancement!
        cur.entitlements.setPlayPro(true);
        cur.advanceMono(60_000);
        eq("manual", cur.f.cards.tours().activeState(), "Pro restore does not resurrect auto-advance");
        eq(1, cur.f.cards.showing().get(0).streamIndex, "cursor unchanged after Pro restore");

        // Expire again and verify read-only export + delete work on Free, while editing returns 402.
        cur.entitlements.setPlayPro(false);
        ok(cur.call(cur.admin, "POST", "/v1/tours/run", fields("id", "w6", "action", "stop")));
        eq("idle", cur.f.cards.tours().activeState(), "Free can stop downgraded tour");
        Map<String, Object> ro = ok(cur.call(cur.admin, "GET", "/v1/tours", null));
        eq(2, ((List<?>) ro.get("items")).size(), "saved originals preserved read-only");
        // Deleting one saved tour succeeds on Free!
        List<?> kept = List.of(((List<?>) ro.get("items")).get(0));
        ok(cur.call(cur.admin, "PUT", "/v1/tours", fields("revision", 1, "items", kept)));
        eq(1, ((List<?>) ok(cur.call(cur.admin, "GET", "/v1/tours", null)).get("items")).size(), "Free can delete saved tours");
        // Adding a new tour still needs Pro.
        eq(402, cur.call(cur.admin, "PUT", "/v1/tours", fields("revision", 2, "items", List.of(
                tourDoc("new_t", "New", "rotate", List.of("c1"), 15, "next", null, "minimized")))).code, "Free cannot add");

        // 5. Existing Free expiry keeps baseline max=9 wall cells while stopping advancement.
        Rig ex = new Rig(true, FreePolicy.EXISTING, null);
        ex.addCameras("c1", "c2", "c3", "c4", "c5", "c6");
        ok(ex.call(ex.admin, "PUT", "/v1/tours", fields("revision", 0, "items", List.of(
                tourDoc("w6", "Six Wall", "wall", List.of("c1", "c2", "c3", "c4", "c5", "c6"), 15, "on_demand", 9, "minimized")))));
        ok(ex.call(ex.admin, "POST", "/v1/tours/run", fields("id", "w6", "action", "start")));
        ex.entitlements.setPlayPro(false);
        ex.advanceMono(1_000);
        eq("manual", ex.f.cards.tours().activeState(), "existing baseline downgrades to manual");
        eq(9, ex.f.cards.showing().get(0).monitor.max, "existing baseline retains 9 wall cells");
        eq(6, ex.f.cards.showing().get(0).spec.wall.size(), "all 6 cells remain on page 0");

        pass("entitlement expiry downgrades to baseline manual pages, keeps delete, preserves manual page-five & legacy rotation");
    }

    private static final class FakeTimer implements WarmPool.Scheduler {
        static final class Task implements Comparable<Task> {
            final long due, seq;
            final Runnable run;
            boolean cancelled;
            Task(long due, long seq, Runnable run) { this.due = due; this.seq = seq; this.run = run; }
            @Override public int compareTo(Task o) {
                int c = Long.compare(due, o.due);
                return c != 0 ? c : Long.compare(seq, o.seq);
            }
        }
        long now;
        long seq;
        final PriorityQueue<Task> queue = new PriorityQueue<>();

        @Override public Object postDelayed(Runnable task, long delayMs) {
            Task t = new Task(now + Math.max(0L, delayMs), ++seq, task);
            queue.add(t);
            return t;
        }

        @Override public void cancel(Object handle) {
            if (handle instanceof Task) ((Task) handle).cancelled = true;
        }

        void advance(long deltaMs) {
            long target = now + deltaMs;
            while (!queue.isEmpty() && queue.peek().due <= target) {
                Task t = queue.poll();
                if (t.cancelled) continue;
                now = t.due;
                t.run.run();
            }
            now = target;
        }

        int pendingCount() {
            int n = 0;
            for (Task t : queue) if (!t.cancelled) n++;
            return n;
        }
    }

    private static final class FakePlayer {
        final int index;
        final long token;
        final String watermark;
        boolean muted, released, unwatched;
        int releaseCalls;

        FakePlayer(int index, long token, String watermark) {
            this.index = index;
            this.token = token;
            this.watermark = watermark;
        }
    }

    @SuppressWarnings("unchecked")
    private static void warmPoolSessionsAndStaleCallbacks() {
        Settings settings = new Settings("TV", null, null, null);
        List<Object> sixStreams = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            sixStreams.add(fields("name", "Cam " + i, "url", BASE_CAM + "wm-" + i, "timeout", 5));
        }
        MonitorSpec allMon = new MonitorSpec(fields("mode", "rotate", "interval", 15, "preload", "all",
                "streams", sixStreams), settings);

        FakeTimer timer = new FakeTimer();
        List<FakePlayer> created = new ArrayList<>();
        WarmPool.Factory<FakePlayer> factory = new WarmPool.Factory<FakePlayer>() {
            @Override public FakePlayer create(int index, CardSpec stream, long token) {
                FakePlayer p = new FakePlayer(index, token, (String) stream.video.get("url"));
                created.add(p);
                return p;
            }
            @Override public void unwatch(FakePlayer player) { player.unwatched = true; }
            @Override public void mute(FakePlayer player) { player.muted = true; }
            @Override public void release(FakePlayer player) { player.released = true; player.releaseCalls++; }
        };

        // 1. Foreground-first, one spare at a time, bounded budget (3), muted-only, real spare handoff.
        WarmPool<FakePlayer> pool = new WarmPool<>(allMon, factory, timer, 3);
        pool.select(0, 1);
        timer.advance(5_000);
        eq(0, created.size(), "foreground-first: no spare before ready()");

        pool.ready();
        timer.advance(99);
        eq(0, created.size(), "respects 100ms settle delay");
        timer.advance(1);
        eq(1, created.size(), "creates first spare (index 1)");
        FakePlayer spare1 = created.get(0);
        eq(1, spare1.index, "travel order index 1");
        check(spare1.muted, "spare 1 is muted");
        eq(1, pool.stats().preparingSpares, "one spare preparing");

        // While spare 1 is preparing, no second spare starts!
        timer.advance(1_000);
        eq(1, created.size(), "strictly one preparing spare at a time");

        // Spare 1 ready -> spare 2 starts -> spare 2 ready -> spare 3 starts -> budget cap 3 reached!
        pool.onReady(spare1.token);
        timer.advance(100);
        eq(2, created.size(), "spare 2 created after spare 1 ready");
        FakePlayer spare2 = created.get(1);
        eq(2, spare2.index, "travel order index 2");
        pool.onReady(spare2.token);
        timer.advance(100);
        eq(3, created.size(), "spare 3 created after spare 2 ready");
        FakePlayer spare3 = created.get(2);
        eq(3, spare3.index, "travel order index 3");
        pool.onReady(spare3.token);
        timer.advance(2_000);
        eq(3, created.size(), "bounded budget caps spares at 3");
        eq(3, pool.stats().activeSpares, "3 active spares");

        // Visible selection takes the EXACT real spare for index 1 with matching watermark!
        pool.select(1, 1);
        WarmPool.Take<FakePlayer> taken = pool.take(1);
        check(taken != null && taken.player == spare1 && taken.wasReady, "visible handoff reused exact ready spare");
        eq(BASE_CAM + "wm-1", taken.player.watermark, "watermarked frame came from real spare");
        check(spare1.unwatched && !spare1.released, "taken spare unwatched, not released");
        eq(1L, pool.stats().hitCount, "hit recorded");
        eq(1L, pool.stats().readyHitCount, "ready hit recorded");

        // Stale callbacks for taken spare1 are ignored safely!
        pool.onReady(spare1.token);
        pool.onError(spare1.token, true);
        pool.onTimeout(spare1.token);
        eq(3L, pool.stats().staleCallbackCount, "stale callbacks ignored");
        eq(2, pool.stats().activeSpares, "remaining warm spares (2, 3) unaffected by stale callbacks");

        // Parking previous live player (index 0) enforces mute & budget, and parked errors drop cleanly!
        FakePlayer prevLive = new FakePlayer(0, 999, BASE_CAM + "wm-0");
        AtomicLong parkedToken = new AtomicLong();
        WarmPool.Factory<FakePlayer> parkedFactory = new WarmPool.Factory<FakePlayer>() {
            @Override public FakePlayer create(int index, CardSpec stream, long token) { return factory.create(index, stream, token); }
            @Override public void watchParked(FakePlayer player, int index, long token) { parkedToken.set(token); }
            @Override public void unwatch(FakePlayer player) { factory.unwatch(player); }
            @Override public void mute(FakePlayer player) { factory.mute(player); }
            @Override public void release(FakePlayer player) { factory.release(player); }
        };
        WarmPool<FakePlayer> parkedPool = new WarmPool<>(allMon, parkedFactory, timer, 2);
        parkedPool.select(1, 1);
        FakePlayer parkedPlayer = new FakePlayer(0, 777, BASE_CAM + "wm-0");
        parkedPool.keep(0, parkedPlayer);
        check(parkedPlayer.muted && !parkedPlayer.released && parkedToken.get() > 0, "parked player watched and muted");
        parkedPool.onError(parkedToken.get(), false);
        check(parkedPlayer.released && parkedPool.stats().activeSpares == 0, "parked player error drops and releases cleanly");
        parkedPool.close();

        pool.keep(0, prevLive);
        check(prevLive.muted && !prevLive.released, "parked player muted and kept within budget");
        eq(3, pool.stats().activeSpares, "spares at budget 3");
        FakePlayer overBudget = new FakePlayer(5, 1000, BASE_CAM + "wm-5");
        pool.keep(5, overBudget);
        check(overBudget.released, "over-budget park immediately released");

        // Synchronous onReady inside Factory.start() registers cleanly without race!
        WarmPool<FakePlayer>[] syncRef = new WarmPool[1];
        WarmPool.Factory<FakePlayer> syncFactory = new WarmPool.Factory<FakePlayer>() {
            @Override public FakePlayer create(int index, CardSpec stream, long token) { return factory.create(index, stream, token); }
            @Override public void start(FakePlayer player, int index, long token) { syncRef[0].onReady(token); }
            @Override public void unwatch(FakePlayer player) { factory.unwatch(player); }
            @Override public void mute(FakePlayer player) { factory.mute(player); }
            @Override public void release(FakePlayer player) { factory.release(player); }
        };
        syncRef[0] = new WarmPool<>(allMon, syncFactory, timer, 1);
        syncRef[0].select(0, 1);
        syncRef[0].ready();
        timer.advance(100);
        eq(1L, syncRef[0].stats().readyCount, "synchronous onReady inside start() succeeded");
        eq(0, syncRef[0].stats().preparingSpares, "sync ready spare not stuck preparing");
        syncRef[0].close();

        // Pressure shedding drops every spare immediately!
        check(pool.shed(), "shed returns true when spares released");
        eq(0, pool.stats().activeSpares, "zero active spares after shed");
        check(spare2.released && spare3.released && prevLive.released, "all spares released on shed");
        eq(0, timer.pendingCount(), "all timers cancelled on shed");

        // 2. Timeout once-per-round and decoder pressure cap.
        WarmPool<FakePlayer> pressurePool = new WarmPool<>(allMon, factory, timer, 3);
        int baseCreated = created.size();
        pressurePool.select(0, 1);
        pressurePool.ready();
        timer.advance(100);
        FakePlayer p1 = created.get(baseCreated);
        // Let p1 time out at 5000ms -> drops p1, moves to index 2, never retries index 1 this round!
        timer.advance(5_000);
        check(p1.released, "timed-out spare released");
        timer.advance(100);
        FakePlayer p2 = created.get(baseCreated + 1);
        eq(2, p2.index, "moved on to index 2 after timeout");
        // Decoder pressure on p2 stops further warming in this round!
        pressurePool.onError(p2.token, true);
        check(p2.released, "pressure-failed spare released");
        eq(1L, pressurePool.stats().pressureEvents, "pressure event recorded");
        eq(0, pressurePool.effectiveBudget(), "pressure capped budget");
        timer.advance(5_000);
        eq(baseCreated + 2, created.size(), "no new spares opened after decoder pressure");

        // 3. Travel direction (next forward vs backward) and unsupported sources never preloaded!
        MonitorSpec mixed = new MonitorSpec(fields("mode", "rotate", "interval", 15, "preload", "all",
                "streams", List.of(
                        fields("url", BASE_CAM + "d0", "timeout", 5),
                        fields("whep", "http://cam.invalid/whep", "timeout", 5),
                        fields("mjpeg", "http://cam.invalid/mjpeg", "timeout", 5),
                        fields("snapshot", "http://cam.invalid/snap.jpg", "timeout", 5),
                        fields("url", "http://cam.invalid/ambiguous", "timeout", 5),
                        fields("url", BASE_CAM + "d5", "timeout", 5))), settings);
        WarmPool<FakePlayer> mixedPool = new WarmPool<>(mixed, factory, timer, 3);
        int mixedBase = created.size();
        mixedPool.select(0, 1);
        mixedPool.ready();
        timer.advance(100);
        eq(mixedBase + 1, created.size(), "only compatible direct stream warmed");
        eq(5, created.get(mixedBase).index, "skipped whep, mjpeg, snapshot and ambiguous HTTP");
        mixedPool.onReady(created.get(mixedBase).token);
        timer.advance(2_000);
        eq(mixedBase + 1, created.size(), "no unsupported streams ever warmed");
        mixedPool.close();
        check(created.get(mixedBase).released, "close released spare");
        eq(0, timer.pendingCount(), "close cancelled all timers");

        // Backward travel direction with preload: "next".
        MonitorSpec nextMon = new MonitorSpec(fields("mode", "rotate", "interval", 15, "preload", "next",
                "streams", sixStreams), settings);
        WarmPool<FakePlayer> nextPool = new WarmPool<>(nextMon, factory, timer, 3);
        int nextBase = created.size();
        nextPool.select(0, -1);
        nextPool.ready();
        timer.advance(100);
        eq(5, created.get(nextBase).index, "preload next backward warms index 5");
        nextPool.onReady(created.get(nextBase).token);
        timer.advance(1_000);
        eq(nextBase + 1, created.size(), "preload next caps at 1 spare");
        nextPool.close();
        check(created.get(nextBase).released, "nextPool close released spare");

        // Wall stays on_demand (0 spares).
        MonitorSpec wallMon = new MonitorSpec(fields("mode", "wall", "max", 4, "preload", "on_demand",
                "streams", sixStreams), settings);
        WarmPool<FakePlayer> wallPool = new WarmPool<>(wallMon, factory, timer, 3);
        int wallBase = created.size();
        wallPool.select(0, 1);
        wallPool.ready();
        timer.advance(2_000);
        eq(wallBase, created.size(), "wall never warms spares");
        wallPool.close();

        pass("WarmPool foreground-first, bounded budget, muted spares, real watermarked handoff, pressure shed, stale callbacks and cleanup");
    }

    private static void editorAndHudControls() throws IOException {
        Rig r = new Rig(true, FreePolicy.CURRENT, null);
        r.addCameras("front", "back", "garage");

        // 1. TV remote editor: isolated draft discard, edit/reorder, save, revision conflict, run/test, Free delete.
        TourEditor ed = new TourEditor(r.f.cards);
        check(ed.rows().stream().anyMatch(row -> "new".equals(row.key)), "new tour row reachable");
        check(ed.press("new", 1), "open new draft");
        eq("edit", ed.page(), "on edit page");
        check(ed.setDraftName("Evening Check"), "set valid draft name");
        check(!ed.setDraftName("Bad <tag>"), "reject markup in draft name");
        check(ed.press("edit.mode", 1), "toggle mode to wall");
        check(ed.rows().stream().anyMatch(row -> "edit.max".equals(row.key)), "wall exposes max cells");
        check(ed.press("edit.max", 1), "increase wall max to 5");
        check(ed.press("edit.mode", -1), "toggle back to rotate");
        check(ed.rows().stream().noneMatch(row -> "edit.max".equals(row.key)), "rotate hides wall max");
        check(ed.press("edit.interval", 1), "adjust interval to 30s");
        check(ed.press("edit.preload", 1), "adjust preload to all");
        check(ed.press("edit.start", 1), "adjust start to expanded");
        check(ed.press("feed.add.back", 1), "add second camera");
        check(ed.press("feed.1.up", 1), "reorder second camera to first");

        // Back discards unsaved draft!
        check(ed.press("back", 1), "discard draft");
        eq("home", ed.page(), "returned home");
        eq(0, r.f.cards.tours().count(), "discarded draft committed nothing");

        // Create and save properly.
        ed.press("new", 1);
        ed.setDraftName("Patrol");
        ed.press("feed.add.back", 1);
        ed.press("feed.1.up", 1);
        ed.press("save", 1);
        eq(1, r.f.cards.tours().count(), "tour saved from remote editor");
        eq(List.of("back", "front"), r.f.cards.tours().catalog().get(0).feeds, "reordered feeds persisted");

        // Concurrent remote edit while TV editor has draft open -> revision conflict handled safely!
        ed.press("tour.edit", 1);
        ed.setDraftName("Local Edit");
        ok(r.call(r.admin, "PUT", "/v1/tours", fields("revision", 1, "items", List.of(
                tourDoc("tour_1", "Remote Edit", "rotate", List.of("front", "garage"), 15, "next", null, "minimized")))));
        ed.press("save", 1);
        eq("Remote Edit", r.f.cards.tours().catalog().get(0).name, "concurrent remote edit not clobbered");
        eq("home", ed.page(), "returned home on conflict");

        // Start, test, pause, resume, step and stop from TourEditor!
        ed.press("open.tour_1", 1);
        ed.press("run.start", 1);
        eq("running", r.f.cards.tours().activeState(), "started via TV editor");
        ed.press("run.test", 1);
        eq(2, r.f.cards.showing().size(), "test started alongside running tour via TV editor");
        ed.press("back", 1);
        ed.press("active.pause", 1);
        eq("paused", r.f.cards.tours().activeState(), "paused via TV editor");
        ed.press("active.next", 1);
        eq(1, r.f.cards.showing().get(0).streamIndex, "stepped next via TV editor");
        ed.press("active.resume", 1);
        eq("running", r.f.cards.tours().activeState(), "resumed via TV editor");
        ed.press("active.stop", 1);
        eq("idle", r.f.cards.tours().activeState(), "stopped via TV editor");

        // 2. HUD single-panel tour start, controls and return to same HUD panel!
        r.f.cards.setHud(true);
        check(r.f.cards.hudOpen(), "HUD opened with saved tour content");
        List<Map<String, Object>> hudRows = r.f.cards.withLocalRows(List.of());
        check(hudRows.stream().anyMatch(row -> "@tours".equals(row.get("id"))), "HUD shows @tours entry");
        check(r.f.cards.localAction("@tours"), "open HUD tour menu");
        List<Map<String, Object>> tourRows = r.f.cards.withLocalRows(List.of());
        check(tourRows.stream().anyMatch(row -> "@tour.start.tour_1.2".equals(row.get("id"))), "HUD lists saved tour");
        check(!r.f.cards.localAction("@tour.start.tour_1.1"), "stale HUD selection refused");
        check(r.f.cards.localAction("@tour.start.tour_1.2"), "start saved tour from HUD");
        check(r.f.cards.hudOpen(), "HUD stays open on same panel after starting tour");
        eq("running", r.f.cards.tours().activeState(), "tour running from HUD");
        // Main HUD panel is back immediately (not stuck in submenu).
        check(r.f.cards.withLocalRows(List.of()).stream().anyMatch(row -> "@tours".equals(row.get("id"))),
                "returned to main HUD panel after starting tour");
        check(r.f.cards.localAction("@tours"), "re-open HUD controls");
        check(r.f.cards.localAction("@tour.pause"), "HUD pause");
        eq("paused", r.f.cards.tours().activeState(), "HUD paused tour");
        check(r.f.cards.localAction("@tour.resume"), "HUD resume");
        eq("running", r.f.cards.tours().activeState(), "HUD resumed tour");
        check(r.f.cards.localAction("@tour.next"), "HUD next");
        check(r.f.cards.localAction("@tour.prev"), "HUD prev");
        check(r.f.cards.localAction("@tour.stop"), "HUD stop");
        eq("idle", r.f.cards.tours().activeState(), "HUD stopped tour");
        r.f.cards.setHud(false);

        // 3. Expired Free TV editor still allows deleting saved tours, and shows non-empty row when 0 tours!
        r.entitlements.setPlayPro(false);
        TourEditor freeEd = new TourEditor(r.f.cards);
        check(freeEd.rows().stream().noneMatch(row -> "new".equals(row.key)), "Free hides new tour");
        freeEd.press("open.tour_1", 1);
        check(freeEd.rows().stream().noneMatch(row -> "run.start".equals(row.key)), "Free hides start");
        check(freeEd.rows().stream().anyMatch(row -> "tour.delete".equals(row.key)), "Free allows delete");
        freeEd.press("tour.delete", 1);
        eq(0, r.f.cards.tours().count(), "Free deleted saved tour via TV editor");
        check(!freeEd.rows().isEmpty(), "Free TV editor always has a focusable row");

        pass("TourEditor drafts, conflict safety, controls, HUD integration and Free delete");
    }
}
