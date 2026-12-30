package co.tbrkr.herald;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.security.KeyStore;
import java.security.cert.Certificate;
import java.util.concurrent.atomic.AtomicInteger;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManagerFactory;
import java.security.SecureRandom;
import java.security.MessageDigest;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.LinkedHashMap;
import java.util.HashSet;
import java.util.Set;
import java.util.List;
import java.util.Map;

/**
 * JVM tests for the pure parts of the Herald app (Http, Json, Api, Auth, EventLog, Backend, ClipStore,
 * Chime). No test framework: each case prints one PASS line; a failed check throws, so the
 * JVM exits with status 1. PLAN-20261125-herald-v1.
 */
public final class PureTest {
    static final String OK = "{\"ok\":true}";

    static File testRoot;
    public static void main(String[] args) throws Exception {
        testRoot = Files.createTempDirectory("herald-fixtures").toFile();
        try { hudFocusTrace(); webCardRules(); lookFieldRules(); liveTextRules(); wakeRules(); focusReachTrace(); panelTrace(); editorTrace(); placementTrace(); viewingTrace(); settingsShowcase(); usageReporter(); runTests(); } finally { deleteTree(testRoot); }
    }

    private static int[] box(Object value) {
        return ((List<?>)value).stream().mapToInt(n -> ((Number)n).intValue()).toArray();
    }

    /** The focus rules the Samsung and LG receivers follow too (tests/fixtures/check_hud_focus.py). */
    @SuppressWarnings("unchecked")
    private static void hudFocusTrace() throws Exception {
        File dir = new File(System.getProperty("herald.fixtures", "tests/fixtures"));
        Map<String,Object> doc = Json.parse(Files.readString(new File(dir, "hud_focus_r1.json").toPath()));
        int width = ((Number)doc.get("width")).intValue(), height = ((Number)doc.get("height")).intValue();
        Map<String,Integer> keys = Map.of("up", KeyPolicy.UP, "down", KeyPolicy.DOWN, "left", KeyPolicy.LEFT, "right", KeyPolicy.RIGHT);
        Map<String,List<HudNav.Target>> layouts = new LinkedHashMap<>();
        Map<String,List<Map<String,Object>>> rows = new LinkedHashMap<>();
        for (Map.Entry<String,Object> layout : ((Map<String,Object>)doc.get("layouts")).entrySet()) {
            List<HudNav.Target> targets = new ArrayList<>();
            List<Map<String,Object>> chips = new ArrayList<>();
            for (Map<String,Object> t : (List<Map<String,Object>>)((Map<String,Object>)layout.getValue()).get("targets")) {
                int[] at = box(t.get("rect"));
                targets.add(new HudNav.Target((String)t.get("id"), (String)t.get("group"), at[0], at[1], at[2], at[3]));
                Object quick = t.get("quick");
                Map<String,Object> row = Json.fields("id", t.get("id"), "variant", quick == null ? "chip" : quick instanceof String ? quick : "quick_control",
                        "button", Json.fields("id", "open", "label", "Open"));
                // On a Free TV a Quick Control is a square tile with this source.
                if (quick instanceof String) row.put("source", "quick_controls");
                chips.add(row);
            }
            layouts.put(layout.getKey(), targets);
            rows.put(layout.getKey(), chips);
        }
        int moves = 0;
        for (Map<String,Object> m : (List<Map<String,Object>>)doc.get("moves")) {
            List<HudNav.Target> targets = layouts.get(m.get("layout"));
            HudNav.Target from = targets.stream().filter(t -> t.id.equals(m.get("from"))).findFirst().get();
            HudNav.Target to = HudNav.move(targets, height, from, keys.get(m.get("key")),
                    (Map<String,String>)m.getOrDefault("remembered", Map.of()));
            eq(m.get("to"), (to == null ? from : to).id, m.get("layout") + " " + from.id + " " + m.get("key"));
            moves++;
        }
        for (Map<String,Object> s : (List<Map<String,Object>>)doc.get("starts")) {
            int first = ChipLayout.firstQuickControl(rows.get(s.get("layout")));
            eq(s.get("to"), first < 0 ? null : rows.get(s.get("layout")).get(first).get("id"), "start " + s.get("layout"));
        }
        for (Map<String,Object> r : (List<Map<String,Object>>)doc.get("rows")) {
            List<int[]> corners = new ArrayList<>(), cameras = new ArrayList<>();
            for (Object corner : (List<?>)r.get("corners")) corners.add(box(corner));
            for (Object camera : (List<?>)r.getOrDefault("cameras", List.of())) cameras.add(box(camera));
            int[] want = ((List<?>)r.get("move")).stream().mapToInt(n -> ((Number)n).intValue()).toArray();
            eq(java.util.Arrays.toString(want), java.util.Arrays.toString(HudNav.rowMove("top".equals(r.get("edge")),
                    box(r.get("center")), corners, cameras, width, height)), "center row " + r);
        }
        for (Map<String,Object> b : (List<Map<String,Object>>)doc.get("bubbles"))
            eq(((Number)b.get("move")).intValue(), HudNav.bubbleMove(box(b.get("bubble")), box(b.get("chip")), box(b.get("center")),
                    width, height), "bubble " + b);
        for (Map<String,Object> l : (List<Map<String,Object>>)doc.get("labels")) {
            String mode = (String)l.get("mode");
            eq(l.get("text"), HudNav.modeLabel("Mode: %1$s", mode.substring(0, 1).toUpperCase(java.util.Locale.ROOT) + mode.substring(1),
                    (String)l.get("source"), "Auto"), "mode label");
        }
        for (Map<String,Object> c : (List<Map<String,Object>>)doc.get("close_hint"))
            eq(c.get("spots"), HudNav.closeSpots((List<String>)c.get("taken"), (List<String>)c.get("rows")), "close hint " + c);

        Fake tv = new Fake();
        tv.settings.put(at("display.clock_enabled", true));
        tv.cards.setHud(true);
        eq(null, tv.cards.hudCamera(), "an opened HUD starts on the chips");
        tv.cards.setHud(false);

        List<Map<String,Object>> column = rows.get("right_column");
        eq(3, ChipLayout.resume(column, (String)column.get(3).get("id"), 1), "a camera that goes away gives focus back to the last chip");
        eq(1, ChipLayout.resume(column, "gone", 1), "or to the start");

        // Closing the HUD parks a camera the arrows visited, so the app below gets its keys back.
        List<Object> feeds = List.of(Json.fields("name", "Gate", "snapshot", "http://10.0.0.5/g.jpg"), Json.fields("name", "Porch", "snapshot", "http://10.0.0.5/p.jpg"));
        java.util.function.Function<String,Boolean> remoteOn = id -> tv.cards.focusOwner() != null && id.equals(tv.cards.focusOwner().id);
        tv.cards.postMonitor(new MonitorSpec(Json.fields("id", "drive", "streams", feeds), tv.settings));
        tv.cards.back(tv.cards.focusOwner(), 1000);
        eq(null, tv.cards.focusOwner(), "a parked camera");
        tv.cards.setHud(true);
        tv.cards.focusMonitor("drive", true);
        check(remoteOn.apply("drive"), "the arrows reach it");
        tv.cards.setHud(false);
        eq(null, tv.cards.focusOwner(), "closing the HUD parks it again");
        tv.cards.setHud(true);
        tv.cards.focusMonitor("drive", true);
        eq("Gate", tv.cards.focusOwner().title, "first feed");
        check(tv.cards.monitorDirection(tv.cards.focusOwner(), KeyPolicy.RIGHT), "past its buttons, Right switches feeds");
        eq("Porch", tv.cards.focusOwner().title, "second feed");
        check(!tv.cards.monitorDirection(tv.cards.focusOwner(), KeyPolicy.UP), "Up leads back out");
        tv.cards.back(tv.cards.focusOwner(), 2000);
        check(!tv.cards.hudOpen() && tv.cards.focusOwner() == null, "Back on a visited camera closes the HUD");

        // One that fills the screen keeps the remote, whatever happens to the HUD: nothing else could shrink it.
        long[] back = {2000};
        for (String mode : List.of("pause", "close", "keep")) {
            tv.settings.put(at("display.hud_on_card", mode));
            tv.cards.setHud(true);
            tv.cards.focusMonitor("drive", true);
            tv.cards.press(tv.cards.focusOwner(), 0);
            tv.cards.setHud(false);
            check(remoteOn.apply("drive") && !tv.cards.canFocusMonitor("drive"), "an enlarged camera keeps the remote: " + mode);
            tv.cards.back(tv.cards.focusOwner(), back[0] += 1000);
            check(remoteOn.apply("drive") && tv.cards.canFocusMonitor("drive"), "Back shrinks it: " + mode);
            tv.cards.back(tv.cards.focusOwner(), back[0] += 1000);
            eq(null, tv.cards.focusOwner(), "and parks it: " + mode);
        }

        // hud_on_card keep: what arrives gets the remote, also right after the HUD opened.
        tv.settings.put(at("display.hud_on_card", "keep"));
        tv.cards.setHud(true);
        tv.cards.postMonitor(new MonitorSpec(Json.fields("id", "bell", "streams", feeds), tv.settings));
        check(tv.cards.hudOpen() && "bell".equals(tv.cards.hudCamera()), "a new camera gets the remote");
        java.util.function.Supplier<Boolean> selected = () -> tv.cards.showing().stream().anyMatch(e -> e.spec.id.equals("bell") && e.controls);
        check(selected.get(), "with its button selected, so the next arrow leads on");
        tv.cards.postMonitor(new MonitorSpec(Json.fields("id", "bell", "streams", feeds), tv.settings));
        check(selected.get(), "also after an update");
        tv.cards.back(tv.cards.focusOwner(), back[0] += 1000);
        check(tv.cards.hudOpen() && tv.cards.focusOwner() == null, "Back parks it beside the open HUD");
        tv.cards.delete("bell");
        tv.cards.postMonitor(new MonitorSpec(Json.fields("id", "bell", "streams", feeds,
                "buttons", List.of(Json.fields("id", "unlock", "label", "Unlock", "action", "event"),
                        Json.fields("id", "dismiss", "label", "Dismiss", "action", "dismiss"))), tv.settings));
        check("bell".equals(tv.cards.hudCamera()) && !selected.get(), "a button that does something in the house is never selected by an arrival");
        tv.cards.back(tv.cards.focusOwner(), back[0] += 1000);
        tv.cards.setHud(false);

        eq(false, tv.settings.chipFocusFill(null, Map.of()), "built-in Looks ring the focused chip");
        eq(false, tv.settings.chipFocusFill("viewport", null), "a built-in Look with a bright on color too");
        eq(true, tv.settings.chipFocusFill(null, Json.fields("chip_focus_background", "#FF0000")), "a chip's own focus fill stays");
        eq("strong", SurfaceStyle.hudFocusRing("normal"), "normal draws as strong in the HUD");
        eq("strong", SurfaceStyle.hudFocusRing(null), "no ring setting");
        eq("large", SurfaceStyle.hudFocusRing("large"), "large stays large");
        pass("HUD focus: " + moves + " shared moves, starts, center rows, mode labels and the focus look");
    }

    /** The web card rules the Samsung and LG receivers follow too (tests/fixtures/check_web_card.py). */
    @SuppressWarnings("unchecked")
    private static void webCardRules() throws Exception {
        File dir = new File(System.getProperty("herald.fixtures", "tests/fixtures"));
        Map<String,Object> doc = Json.parse(Files.readString(new File(dir, "web_card_r1.json").toPath()));
        java.util.function.BiFunction<String,String,List<List<Object>>> cases = (rule, key) ->
                (List<List<Object>>)((Map<String,Object>)doc.get(rule)).get(key);
        int n = 0;
        for (List<Object> c : cases.apply("navigation", "cases")) {
            eq(((String)c.get(3)).toUpperCase(java.util.Locale.ROOT),
                    WebRules.navigate((String)c.get(0), (String)c.get(1), (Boolean)c.get(2)).name(), "navigation " + c);
            n++;
        }
        for (List<Object> c : cases.apply("scale", "cases")) {
            double scale = WebRules.scale(((Number)c.get(0)).intValue(), ((Number)c.get(1)).intValue());
            check(Math.abs(scale - ((Number)c.get(2)).doubleValue()) < .001, "scale " + c + " got " + scale);
            n++;
        }
        for (List<Object> c : cases.apply("height", "start")) {
            eq(((Number)c.get(2)).intValue(), WebRules.startHeight(((Number)c.get(0)).intValue(), ((Number)c.get(1)).intValue()), "start height " + c);
            n++;
        }
        for (List<Object> c : cases.apply("height", "measured")) {
            eq(((Number)c.get(4)).intValue(), WebRules.measuredHeight(((Number)c.get(0)).doubleValue(), ((Number)c.get(1)).doubleValue(),
                    ((Number)c.get(2)).intValue(), ((Number)c.get(3)).intValue()), "measured height " + c);
            n++;
        }
        Map<String,Object> height = (Map<String,Object>)doc.get("height");
        eq(java.util.Arrays.toString(box(height.get("measure_at_ms"))), java.util.Arrays.toString(WebRules.MEASURE_AT_MS), "measuring schedule");
        eq(height.get("script"), WebRules.HEIGHT_SCRIPT, "measuring script");
        for (List<Object> c : cases.apply("live", "cases")) {
            Map<Long,Object> cards = new LinkedHashMap<>();
            for (List<Object> card : (List<List<Object>>)c.get(0)) cards.put(((Number)card.get(1)).longValue(), card.get(0));
            List<Object> live = new ArrayList<>();
            for (long position : WebRules.live(cards.keySet(), ((Number)c.get(1)).intValue())) live.add(cards.get(position));
            eq(c.get(2), live, "live pages " + c);
            n++;
        }
        for (List<Object> c : cases.apply("limit", "cases")) {
            eq(((Number)c.get(1)).intValue(), WebRules.pageLimit(((Number)c.get(0)).longValue()), "page limit " + c);
            n++;
        }
        for (List<Object> c : cases.apply("stopped", "cases")) {
            eq(((Number)c.get(2)).intValue(), WebRules.limitAfterStop(((Number)c.get(0)).intValue(), ((Number)c.get(1)).intValue()),
                    "limit after a stop " + c);
            n++;
        }
        for (List<Object> c : cases.apply("reload", "cases")) {
            // The renderer compares what CardSpec made of the request.
            eq(c.get(2), WebRules.reloads(CardSpec.webSpec(c.get(0)), CardSpec.webSpec(c.get(1))), "reload " + c);
            n++;
        }
        for (List<Object> c : cases.apply("header", "cases")) {
            eq(c.get(6), CardFrame.shouldHideWebHeader(true, (Boolean)c.get(0), c.get(1), (String)c.get(2), (String)c.get(3),
                    (String)c.get(4), (Boolean)c.get(5)), "header " + c);
            n++;
        }
        for (List<Object> c : cases.apply("floating", "cases")) {
            eq(c.get(5), WebRules.floats((Boolean)c.get(0), (Boolean)c.get(1), (Boolean)c.get(2), (Boolean)c.get(3), (Boolean)c.get(4)),
                    "floating " + c);
            n++;
        }
        Map<String,Object> floating = (Map<String,Object>)doc.get("floating");
        eq(floating.get("script"), WebRules.SEE_THROUGH_SCRIPT, "see-through script");
        Map<String,Object> face = new LinkedHashMap<>((Map<String,Object>)floating.get("style"));
        face.computeIfPresent("opacity", (key, value) -> ((Number)value).intValue());
        eq(face, WebRules.FLOATING, "floating style");
        Fake tv = new Fake();
        java.util.function.Function<Map<String,Object>,CardSpec> bare = extra -> {
            Map<String,Object> request = Json.fields("web", Json.fields("url", "http://ha.local/banner"));
            request.putAll(extra);
            return new CardSpec(request, tv.settings);
        };
        for (Object key : (List<Object>)floating.get("asks")) {
            Object value = "opacity".equals(key) ? (Object)50 : key.toString().matches("background|border_color") ? "#101820"
                    : tv.settings.resolve("general", null, Json.fields()).fields.get(key);
            check(WebRules.faceAsked(bare.apply(Json.fields("style", Json.fields(key.toString(), value)))), "asks for a face with " + key);
        }
        check(WebRules.faceAsked(bare.apply(Json.fields("look", "glass"))), "a Look in the request keeps the card");
        check(!WebRules.faceAsked(bare.apply(Json.fields("style", Json.fields("size", "large", "placement", "top")))), "size and place are no face");
        tv.settings.putCategory("general", Json.fields("style", Json.fields("border", "thin", "opacity", 100)));
        eq("thin", bare.apply(Json.fields()).style.fields.get("border"), "the TV's own style has a border");
        check(!WebRules.faceAsked(bare.apply(Json.fields())), "the TV's own style asks for nothing");
        for (List<Object> c : cases.apply("messages", "cases")) {
            eq(((String)c.get(2)).replace("{host}", "example.com"), WebRules.message((String)c.get(0),
                    c.get(1) == null ? 0 : ((Number)c.get(1)).intValue(), WebRules.host("https://Example.com:8443/a?token=x")), "message " + c);
            n++;
        }

        // What browsers send or accept, but java.net.URI does not.
        eq(WebRules.Step.STAY, WebRules.navigate("http://ha.local:8123/", "http://ha.local:8123/a?q={b}|c", false), "an unescaped query");
        eq(WebRules.Step.STAY, WebRules.navigate("http://my_box.lan/", "http://my_box.lan/a", false), "an underscore in a name");
        eq("example.com", WebRules.host("https://user@example.com\\@ha.local/"), "a backslash ends the host, as in a browser");
        eq(WebRules.Step.BLOCK, WebRules.navigate("https://example.com/", "https://nas.lan./", true), "a final dot stays private");
        eq(WebRules.Step.BLOCK, WebRules.navigate("https://example.com/", "https://", true), "no host");
        pass("Web cards: " + n + " shared cases for redirects, size, live pages, reloads, headers, floating cards and messages");
    }

    private static Object byMode(Object value, String mode) { return value instanceof Map ? ((Map<?,?>)value).get(mode) : value; }

    /** Who has the remote, step by step: the same cases run on Samsung and LG. */
    @SuppressWarnings("unchecked")
    private static void focusReachTrace() throws Exception {
        File dir = new File(System.getProperty("herald.fixtures", "tests/fixtures"));
        Map<String,Object> doc = Json.parse(Files.readString(new File(dir, "focus_reach_r1.json").toPath()));
        int steps = 0;
        for (Map<String,Object> c : (List<Map<String,Object>>)doc.get("cases"))
            for (Object mode : (List<?>)c.getOrDefault("modes", List.of("pause", "keep", "close"))) {
                Fake tv = new Fake();
                tv.settings.put(Json.fields("display", Json.fields("clock_enabled", c.get("chips") == null || c.get("clock") != null, "hud_on_card", mode,
                        "max_visible", c.get("max_visible") == null ? 3 : c.get("max_visible"))));
                CardBoard b = tv.cards;
                long now = 0;
                for (List<Object> step : (List<List<Object>>)c.get("steps")) {
                    String action = (String)step.get(0), id = (String)step.get(1);
                    String at = c.get("name") + " (" + mode + "): step " + ++steps + " " + action;
                    now += 1000;
                    switch (action) {
                        case "camera": case "full camera":
                            b.postMonitor(new MonitorSpec(Json.fields("id", id, "start", action.equals("camera") ? "minimized" : "expanded", "streams", List.of(
                                    Json.fields("name", "Gate", "snapshot", "http://10.0.0.5/g.jpg"),
                                    Json.fields("name", "Porch", "snapshot", "http://10.0.0.5/p.jpg"))), tv.settings));
                            break;
                        case "hud camera":
                            b.postMonitor(new MonitorSpec(Json.fields("id", id, "visibility", "hud", "streams", List.of(
                                    Json.fields("name", "Gate", "snapshot", "http://10.0.0.5/g.jpg"))), tv.settings));
                            break;
                        case "card":
                            b.post(new CardSpec(Json.fields("id", id, "title", "Doorbell", "category", "doorbell", "style", Json.fields("stacking", "stack"),
                                    "buttons", List.of(Json.fields("id", "dismiss", "label", "Dismiss", "action", "dismiss"))), tv.settings));
                            break;
                        case "delete": b.delete(id); break;
                        case "feed": b.selectMonitorFeed(id, 1); break;
                        case "open": case "hud key": b.setHud(true); break;
                        case "close": case "chip back": b.setHud(false); break;
                        case "refused":
                            int status = 200;
                            try { b.setHud(true); } catch (Api.Failure refused) { status = refused.status; }
                            eq(409, status, at);
                            break;
                        case "monitor key": b.cameraKey(); break;
                        case "reach":
                            check(b.canFocusMonitor(id), at);
                            // From one camera to the next the window moves the remote itself, not the chips.
                            String from = b.hudCamera();
                            if (from == null) b.focusMonitor(id, true);
                            else check(b.transferFocus(b.focusOwner(), b.showing().stream()
                                    .filter(e -> e.spec.id.equals(id)).findFirst().get().spec), at);
                            break;
                        case "leave": b.leaveCamera(); break;
                        case "expand": case "back":
                            eq(id, b.focusOwner() == null ? null : b.focusOwner().id, at);
                            if (action.equals("back")) b.back(b.focusOwner(), now); else b.press(b.focusOwner(), 0);
                            break;
                        default: throw new AssertionError(at);
                    }
                    b.tick();
                    b.hudDrawn(Boolean.FALSE.equals(c.get("chips")));
                    String owner = b.hudOpen() ? b.hudCamera() == null ? "hud" : b.hudCamera()
                            : b.focusOwner() == null ? "app" : b.focusOwner().id;
                    eq(byMode(step.get(2), (String)mode), owner, at);
                    eq(byMode(step.get(3), (String)mode), b.hudOpen(), at + ": HUD open");
                    boolean camera = !List.of("hud", "app").contains(owner) && b.detail(owner).containsKey("stream_index");
                    eq(step.get(4), camera && !b.canFocusMonitor(owner) ? owner : null, at + ": full screen");
                }
            }
        pass("focus reach: " + steps + " shared steps, who has the remote");
    }

    @SuppressWarnings("unchecked")
    private static void editorTrace() throws Exception {
        File dir = new File(System.getProperty("herald.fixtures", "tests/fixtures"));
        Map<String,Object> steps = Json.parse(Files.readString(new File(dir, "viewing_editor_r1.json").toPath()));
        Fake tv = new Fake();
        Entitlements ent = Entitlements.memory(true);
        tv.cards.configureViewing(ent, tv.auth);
        ViewingPolicy p = tv.cards.viewing();
        ViewingEditor editor = new ViewingEditor(tv.cards, tv.auth, s -> s);
        java.util.function.Consumer<String> run = name -> {
            for (String key : (List<String>)steps.get(name)) {
                check(editor.rows().stream().anyMatch(r -> key.equals(r.key)), "reachable " + key);
                check(editor.press(key, 1), "key " + key);
            }
        };
        run.accept("draft");
        eq(0, p.state("").get("revision"), "cancel");
        eq(18, p.preset("cinema").get("safe_bottom"), "editor isolated");
        run.accept("layout");
        eq(19, p.preset("cinema").get("safe_bottom"), "editor bottom");
        eq(false, p.preset("cinema").get("stack"), "editor stack");
        eq(5, ((List<Map<String,Object>>)p.preset("cinema").get("zones")).get(0).get("x"), "editor preview");
        run.accept("rules");
        eq(List.of("23:00-07:01", "playing", "away", "console"),
                ((List<Map<String,Object>>)p.state("").get("rules")).stream().map(r -> r.get("value")).toList(), "editor rules");
        editor.press("edit.cinema", 1);
        editor.press("bottom", -1);
        p.put(Json.fields("revision", 2, "selection", "gaming"));
        editor.press("save", 1);
        eq(19, p.preset("cinema").get("safe_bottom"), "revision conflict");
        run.accept("reset");
        eq(18, p.preset("cinema").get("safe_bottom"), "editor restore");
        tv.settings.put(at("display.clock_enabled", true));
        tv.cards.setHud(true);
        check(tv.cards.localAction("@viewing"), "HUD mode picker");
        check(tv.cards.collapseActivity() && tv.cards.hudOpen(), "Back leaves the mode choices, not the HUD");
        check(!tv.cards.collapseActivity() && tv.cards.localAction("@viewing"), "the mode picker opens again");
        String pick = (String)tv.cards.withLocalRows(List.of()).stream().filter(r ->
                r.get("id").toString().startsWith("@mode.night.")).findFirst().get().get("id");
        check(tv.cards.localAction(pick) && !tv.cards.localAction(pick), "one local key");
        eq("night", p.mode(), "HUD selected");
        editor.rows();
        run.accept("modes");
        ent.setPlayPro(false);
        check(p.guest() && !tv.cards.hudOpen(), "guest closes HUD");
        eq(1, editor.rows().size(), "only exit");
        editor.press("choose.normal", 1);
        eq("normal", p.mode(), "exit free");
        pass("viewing editor safe drafts, stale edits, rule order, HUD and Guest exit");
    }

    private static void panelSetup(Fake tv, Entitlements access) {
        tv.settings.setEntitlements(access);
        tv.chips.setEntitlements(access);
        tv.api = new Api(tv, tv.auth, tv.events, tv.settings, (r, p) -> {},
                "receiver", "Fixture", "0.10.4", tv.cards, tv.chips, tv.images, tv.requestIds, access);
    }
    @SuppressWarnings("unchecked")
    private static void panelTrace() throws IOException {
        File dir = new File(System.getProperty("herald.fixtures", "tests/fixtures"));
        Map<String,Object> trace = Json.parse(Files.readString(new File(dir, "panels_r1.json").toPath()));
        // The real HA integration produces this complete dock, lock, meter and disabled tile.
        Map<String,Object> example = Json.parse(Files.readString(new File(dir, "panel_ha_r1.json").toPath()));
        Fake ha = new Fake();
        panelSetup(ha, Entitlements.memory(true, FreePolicy.CURRENT));
        String admin = ha.issue("HA");
        eq(200, ha.request("PUT", "/v1/panels", bearer(admin), Json.stringify(example.get("catalog"))).code, "HA catalog");
        Reply applied = ha.request("PUT", "/v1/panels/active", bearer(admin), Json.stringify(example.get("activation")));
        eq(200, applied.code, "HA activation " + applied.body);
        eq(3, ha.chips.rows().size(), "HA tiles");
        Fake tv = new Fake();
        Entitlements access = Entitlements.memory(true, FreePolicy.CURRENT);
        panelSetup(tv, access);
        String owner = tv.issue("owner"), peer = tv.issue("peer"), request = "";
        ChipSpec armed = null;
        int index = 0;
        for (Map<String,Object> row : (List<Map<String,Object>>)trace.get("http")) {
            String label = "panel " + index++ + " " + row;
            if (row.containsKey("method")) {
                String who = "peer".equals(row.get("caller")) ? peer : owner;
                String body = Json.stringify(row.getOrDefault("body", Map.of())).replace("$request", request);
                String path = "/v1/" + row.get("path");
                int before = tv.redraws;
                Reply response = tv.request((String)row.get("method"), path, bearer(who), body);
                Map<String,Object> result = Json.parse(response.body);
                eq(((Number)row.getOrDefault("status", 200)).intValue(), response.code, label + " " + result);
                if (result.containsKey("request_id")) request = (String)result.get("request_id");
                Map<String,Object> expect = (Map<String,Object>)row.getOrDefault("expect", Map.of());
                for (String key : expect.keySet()) eq(expect.get(key), result.get(key), label + " " + key);
                if (path.endsWith("/active") && response.code == 200) {
                    int gen = ((Number)result.get("generation")).intValue();
                    if (tv.redraws != before) {
                        eq(before + 1, tv.redraws, "one panel update");
                        check(!tv.cards.hudOpen(), "no focus");
                        if (armed != null) {
                            check(!tv.chips.press(armed, tv.events), "reject stale press");
                            check(!tv.chips.step(armed, true, tv.events), "reject held step");
                        }
                        Map<String,Object> current = tv.chips.rows().stream()
                                .filter(r -> ("qp_" + gen + "_fixture").equals(r.get("id"))).findFirst().get();
                        armed = tv.chips.capture(current);
                        check(tv.chips.press(armed, tv.events), "current panel press");
                        String privatePress = Json.stringify(tv.events.await(0, 0, tv.auth.authorize("Bearer " + owner)));
                        check(privatePress.contains("\"generation\":" + gen), "callback scoped by active generation");
                        check(!Json.stringify(tv.since(0)).contains("chip.button"), "no press sent to MQTT");
                        check(!tv.settings.display().get("hud_idle_timeout").equals(15), "base display intact");
                        eq(15, tv.settings.hudDisplay().get("hud_idle_timeout"), "derived timeout");
                    }
                }
            } else if (row.containsKey("private")) {
                String event = (String)row.get("private");
                check(request.matches("[a-f0-9]{32}"), "opaque request");
                check(!Json.stringify(tv.since(0)).contains(event), "no public event");
                check(!Json.stringify(tv.events.await(0, 0, tv.auth.authorize("Bearer " + peer))).contains(event), "no peer event");
                check(Json.stringify(tv.events.await(0, 0, tv.auth.authorize("Bearer " + owner))).contains(request), "controller event");
            } else if (row.containsKey("chips")) {
                eq(row.get("chips"), tv.chips.rows().stream().map(c -> c.get("id")).toList(), label);
                check(!Json.stringify(tv.chips.storedRows()).contains("local_owner"), "no owner leak");
            } else {
                if (row.containsKey("lapse")) access.setPlayPro(false);
                tv.now += ((Number)row.getOrDefault("ms", 0)).longValue();
                tv.cards.tick();
            }
        }
        access.setPlayPro(true);
        List<Map<String,Object>> steps = (List<Map<String,Object>>)trace.get("http");
        Map<String,Object> catalog = new LinkedHashMap<>((Map<String,Object>)steps.get(9).get("body"));
        catalog.put("revision", 6);
        ok(tv.settingsRequest("PUT", "/v1/panels", owner, catalog));
        String activation = Json.stringify(steps.get(20).get("body")).replace("\"generation\":1", "\"generation\":3")
                .replace("\"revision\":1", "\"revision\":7").replace("qp_1_", "qp_3_");
        File temp = new File(tv.directory, ".chips.tmp");
        check(temp.mkdir(), "obstruct chip storage");
        eq(500, tv.request("PUT", "/v1/panels/active", bearer(owner), activation).code, "activation rollback");
        eq(7, tv.chips.panel().get("revision"), "staged selection discarded");
        tv.cards.setHud(true);
        check(tv.cards.localAction("@panels.7"), "select with D-pad");
        check(tv.cards.localAction("@panel.movie.7"), "wait for controller");
        check(!tv.cards.localAction("@panel.default.7"), "pending blocks second action");
        check(Json.stringify(tv.cards.withLocalRows(List.of())).contains("Waiting for Home Assistant"), "accessible waiting");
        tv.now += 10000;
        tv.cards.tick();
        check(Json.stringify(tv.cards.withLocalRows(List.of())).contains("Unavailable"), "accessible timeout");
        ok(tv.request("PUT", "/v1/panels/active", bearer(owner), activation));
        tv.restart();
        panelSetup(tv, access);
        int before = tv.redraws;
        ok(tv.request("PUT", "/v1/panels/active", bearer(owner), activation));
        eq(before, tv.redraws, "durable retry no refresh");
        eq(15, tv.settings.hudDisplay().get("hud_idle_timeout"), "durable dock");
        tv.auth.remove(tv.auth.authorize("Bearer " + owner));
        tv.cards.tick();
        check(!tv.cards.panels.linked(), "revocation unlinks publisher");
        eq(2, tv.chips.rows().size(), "revocation keeps only unrelated rows");
        pass("panel HTTP " + index + " transitions, atomic storage, private callbacks, selectors, unpair");
    }

    private static int[] pixels(Object row) {
        return row == null ? null : ((List<?>)row).stream().mapToInt(x -> ((Number)x).intValue()).toArray();
    }

    @SuppressWarnings("unchecked")
    private static void placementTrace() throws IOException {
        File dir = new File(System.getProperty("herald.fixtures", "tests/fixtures"));
        Map<String,Object> trace = Json.parse(Files.readString(new File(dir, "placement_r1.json").toPath()));
        for (Map<String,Object> g : (List<Map<String,Object>>)trace.get("geometry")) {
            String before = Json.stringify(g);
            int[] screen = pixels(g.get("screen"));
            List<int[]> occupied = new ArrayList<>();
            for (Object r : (List<?>)g.get("occupied")) occupied.add(pixels(r));
            SafePlacement area = new SafePlacement(screen[0], screen[1], pixels(g.get("insets")),
                    (Map<String,Object>)g.get("preset"), occupied);
            int[] actual = area.place((String)g.get("corner"), pixels(g.get("size")), pixels(g.get("compact")),
                    pixels(g.get("fixed")), Boolean.TRUE.equals(g.get("urgent")));
            check(Arrays.equals(pixels(g.get("expect")), actual), g.get("name") + " " + screen[0]);
            eq(before, Json.stringify(g), "no geometry side effects");
        }
        pass("safe placement at 720p, 1080p and 4K");
        viewingHttp(Json.fields("http", trace.get("activity")));
    }

    @SuppressWarnings("unchecked")
    private static void viewingTrace() throws Exception {
        class Store implements FreePolicy.Store {
            long ms;
            int minute = 720;
            String raw;
            boolean fail;
            final Entitlements access = Entitlements.memory(true);
            final EventLog log = new EventLog(() -> ms, new SecureRandom());
            ViewingPolicy open() { return new ViewingPolicy(this, access, "people"::equals, () -> ms, () -> minute, log); }
            public String read() { return raw; }
            public void commit(String value) throws IOException {
                if (fail) throw new IOException();
                raw = value;
            }
        }
        File dir = new File(System.getProperty("herald.fixtures", "tests/fixtures"));
        Map<String,Object> contract = Json.parse(Files.readString(new File(dir, "viewing_r1.json").toPath()));
        Store s = new Store();
        ViewingPolicy p = s.open();
        String self = "1111111111111111", old = null;
        eq(18, p.preset("cinema").get("safe_bottom"), "subtitle band");
        eq(List.of(Json.fields("x",0,"y",0,"w",30,"h",20)), p.preset("gaming").get("zones"), "gaming");
        int i = 0;
        for (Map<String,Object> row : (List<Map<String,Object>>)contract.get("steps")) {
            String before = (String)p.state(self).get("context_epoch");
            s.ms += ((Number)row.getOrDefault("ms", 0)).longValue();
            s.minute = ((Number)row.getOrDefault("minute", s.minute)).intValue();
            s.fail = row.containsKey("fail");
            if (row.containsKey("lapse")) s.access.setPlayPro(false);
            if (row.containsKey("broken")) s.raw = "{";
            if (row.containsKey("restart") || row.containsKey("broken")) p = s.open();
            int status = 200;
            try {
                if (row.containsKey("native")) {
                    Map<String,Object> nat = (Map<String,Object>)row.get("native");
                    p.nativeState((String)nat.get("app"), (String)nat.get("playback"));
                }
                if (row.containsKey("put")) p.put((Map<String,Object>)row.get("put"));
                if (row.containsKey("bind")) p.publisher((Map<String,Object>)row.get("bind"), self, self::equals);
                if (row.containsKey("revoke")) p.checkPublisher(id -> false);
                if (row.containsKey("sample") || row.containsKey("disconnect")) {
                    Map<String,Object> doc = new LinkedHashMap<>((Map<String,Object>)row.getOrDefault("sample", Map.of()));
                    doc.put("epoch", row.containsKey("old") ? old : before);
                    p.context(row.containsKey("other") ? "2222222222222222" : self, doc, row.containsKey("disconnect"));
                }
            } catch (Api.Failure failure) { status = failure.status; }
            eq(((Number)row.getOrDefault("status", 200)).intValue(), status, "viewing status " + i);
            Map<String,Object> state = p.state(self);
            String epoch = (String)state.get("context_epoch");
            check(epoch.matches("[0-9a-f]{32}"), "epoch");
            boolean rotated = !epoch.equals(before);
            if (rotated) old = before;
            for (Map.Entry<String,Object> field : ((Map<String,Object>)row.get("expect")).entrySet()) {
                String k = field.getKey();
                Object want = field.getValue();
                eq(want instanceof Number ? ((Number)want).intValue() : want,
                        k.equals("rotated") ? rotated : state.get(k), i + " " + k);
            }
            if (s.raw != null && s.raw.length() > 1)
                eq(Set.of("revision","selection","presets","rules","publisher"), Json.parse(s.raw).keySet(), "no saved context");
            if (s.access.isPro() && (int)state.get("revision") > 0) check(p.privateCategory("people"), "privacy persisted");
            i++;
        }
        check(s.log.latest() >= 10, "mode changes");
        for (Map<String,Object> e : (List<Map<String,Object>>)s.log.await(0, 0).get("events")) {
            eq("viewing.changed", e.get("type"), "event");
            eq(Set.of("time","type","seq","mode","revision"), e.keySet(), "no context in events");
        }
        pass("viewing policy " + i + " transitions");
        viewingHttp(contract);
    }

    @SuppressWarnings("unchecked")
    private static void viewingHttp(Map<String,Object> contract) throws IOException {
        Fake tv = new Fake();
        Entitlements access = Entitlements.memory(true, FreePolicy.CURRENT);
        tv.settings.setEntitlements(access);
        tv.api = new Api(tv, tv.auth, tv.events, tv.settings, (r, p) -> {},
                "receiver", "Fixture", "0.10.3", tv.cards, tv.chips, tv.images, tv.requestIds, access);
        String owner = tv.issue("owner"), peer = tv.issue("peer"), epoch = "";
        int index = 0;
        for (Map<String,Object> row : (List<Map<String,Object>>)contract.get("http")) {
            String label = "viewing HTTP " + index++ + " " + row;
            if (row.containsKey("method")) {
                String who = "peer".equals(row.get("caller")) ? peer : owner;
                Map<String,Object> body = new LinkedHashMap<>((Map<String,Object>)row.getOrDefault("body", Map.of()));
                if (body.containsKey("epoch")) body.put("epoch", epoch);
                Reply response = tv.request((String)row.get("method"), "/v1/" + row.get("resource"),
                        "anonymous".equals(row.get("caller")) ? "" : bearer(who), Json.stringify(body));
                Map<String,Object> result = Json.parse(response.body);
                eq(((Number)row.getOrDefault("status", 200)).intValue(), response.code, label + " " + result.get("error"));
                if (result.containsKey("context_epoch")) epoch = (String)result.get("context_epoch");
                Map<String,Object> expect = (Map<String,Object>)row.getOrDefault("expect", Map.of());
                for (String key : expect.keySet()) eq(expect.get(key), result.get(key), label + " " + key);
                continue;
            }
            if (row.containsKey("fill")) {
                for (int k = 0; k < ((Number)row.get("fill")).intValue(); k++)
                    eq("queued", ok(tv.settingsRequest("POST", "/v1/cards", owner, Json.fields("title", "Held",
                            "id", "held_" + k, "delivery", "on_pause", "wait_s", 30))).get("state"), "slot " + k);
            }
            if (row.containsKey("lapse")) access.setPlayPro(false);
            tv.now += ((Number)row.getOrDefault("ms", 0)).longValue();
            tv.cards.tick();
            if (row.containsKey("next")) check(tv.cards.nextActivity(), label);
            if (row.containsKey("back")) check(tv.cards.collapseActivity(), label);
            if (row.containsKey("block")) {
                CardSpec stale = tv.cards.showing().stream().filter(e -> e.spec.id.equals(row.get("block"))).findFirst().get().spec;
                tv.cards.noSafeSlot(stale);
                tv.cards.attached(stale, tv.now);
            }
            if (row.containsKey("attach")) tv.attach();
            if (row.containsKey("focus")) {
                CardSpec ownerNow = tv.cards.focusOwner();
                eq(row.get("focus"), ownerNow == null ? null : ownerNow.id, label + " focus");
                check(tv.since(0).stream().noneMatch(e -> "card.button".equals(((Map<?,?>)e).get("type"))), label + " no action");
            }
            if (row.containsKey("pending")) eq(((Number)row.get("pending")).intValue(), tv.cards.blockedCount(), label);
            if (row.containsKey("id")) {
                CardBoard.Entry item = tv.cards.showing().stream().filter(e -> e.spec.id.equals(row.get("id"))).findFirst()
                        .orElseThrow(() -> new AssertionError(label + " missing top"));
                eq(((Number)row.get("remaining")).intValue(), tv.cards.stackCount(item), label);
                if (row.containsKey("reading")) eq(row.get("reading"), tv.cards.reading(item), label);
                if (row.containsKey("pill")) eq(row.get("pill"), tv.cards.pill(item), label);
            }
            Map<String,Object> stats = tv.cards.status();
            for (String key : List.of("visible", "queued")) if (row.containsKey(key))
                eq(((Number)row.get(key)).intValue(), stats.get("cards_" + key), label + " " + key);
            if (row.containsKey("shown")) eq(((Number)row.get("shown")).longValue(),
                    tv.since(0).stream().filter(e -> "card.shown".equals(((Map<?,?>)e).get("type"))).count(), label + " shown");
            if (row.containsKey("generic")) {
                CardSpec visible = tv.cards.showing().get(0).spec;
                check(visible.title.equals("Private alert") && visible.video == null && visible.image == null
                        && visible.message.isEmpty() && visible.buttons.isEmpty(), "only generic content");
            }
            if (row.containsKey("night")) {
                Style style = tv.cards.showing().get(0).appearance;
                eq(55, style.fields.get("opacity"), "Night");
                eq("medium", style.fields.get("size"), "one smaller");
            }
            if (row.containsKey("gaming")) check(tv.cards.focusOwner() == null && tv.cardFocus.isEmpty(), "no automatic focus");
            eq(0, tv.sounds, "no quiet or waiting sound");
        }

        Fake free = withPolicy(FreePolicy.CURRENT, false);
        Reply denied = free.route("PUT", "viewing", Json.fields("revision", 0, "selection", "cinema"));
        eq(402, denied.code, "viewing requires Pro");
        check(((String)Json.parse(denied.body).get("error")).startsWith("Herald Pro required for viewing profiles"),
                "edition-specific Pro guidance");
        eq(402, free.route("POST","cards", Json.fields("title","Hello","delivery","on_pause")).code, "paid delivery");
        eq(400, free.route("POST","cards", Json.fields("title","Hello","delivery","on_pause","announce",true)).code, "shape first");
        ok(free.route("POST","cards", Json.fields("title","Hello","delivery","now")));
        pass("viewing HTTP " + index + " transitions, fresh requests, finite queue, privacy, audio and focus");
    }

    private static void settingsShowcase() {
        class Store implements FreePolicy.Store {
            String raw;
            boolean fail;
            int writes;
            public String read() { return raw; }
            public void commit(String text) throws java.io.IOException {
                if (fail) throw new java.io.IOException();
                writes++;
                raw = text;
            }
        }
        Store store = new Store();
        java.time.ZoneId utc = java.time.ZoneOffset.UTC;
        ShowcasePolicy p = new ShowcasePolicy(store, utc, true);
        long day = ShowcasePolicy.DAY, start = java.time.Instant.parse("2025-12-25T12:00:00Z").getEpochSecond();
        p.rendered(5);
        check(store.raw == null, "invalid clock");
        for (String id : new String[]{"check_123", "demo_preview", "diagnostic", "test-card", "replay_42", "gallery_preview_x"})
            check(!ShowcasePolicy.realCard(id), "skip " + id);
        check(ShowcasePolicy.realCard("phone_dinner"), "ordinary card");
        p.rendered(start);
        p.rendered(start + 999);
        p.rendered(start - day);
        eq(1, store.writes, "at most once per local date");
        p.rendered(start + day);
        long launch = start + 7 * day;
        eq(-1, new ShowcasePolicy.Launch(true).take(p, launch, () -> true), "two days");
        p.rendered(start + 2 * day);
        eq(-1, new ShowcasePolicy.Launch(true).take(p, launch - 1, () -> true), "seven full days");
        eq(-1, new ShowcasePolicy.Launch(false).take(p, launch, () -> true), "boot, deep link, shortcut or resume");
        for (int flags = 0; flags < 16; flags++)
            eq(flags == 7, SettingsModel.explicitLaunch((flags & 1) != 0, (flags & 2) != 0,
                    (flags & 4) != 0, (flags & 8) != 0), "only direct fresh launcher intents");
        Store pacific = new Store();
        ShowcasePolicy local = new ShowcasePolicy(pacific, java.time.ZoneId.of("America/Los_Angeles"), true);
        local.rendered(start + 19 * 3600);
        local.rendered(start + 20 * 3600);
        eq(2, pacific.writes, "two local dates in the same UTC day");
        for (String blocked : new String[]{"setup", "pairing", "repair", "payment", "offline", "review",
                "unknown", "playing", "alert", "camera", "controls", "Pro", "Complete"}) {
            ShowcasePolicy.Launch session = new ShowcasePolicy.Launch(true);
            eq(-1, session.take(p, launch, () -> false), blocked);
            eq(-1, session.take(p, launch, () -> true), "no deferred sales prompt");
        }
        eq(-1, new ShowcasePolicy.Launch(true).take(new ShowcasePolicy(store, utc, false), launch, () -> true), "kill switch");
        eq(0, new ShowcasePolicy.Launch(true).take(p, launch, () -> true), "Cinema first");
        check(store.raw.length() < 512, "local bounded state");
        p = new ShowcasePolicy(store, utc, true);
        for (int days : new int[]{-1, 0, 29, 30})
            eq(-1, new ShowcasePolicy.Launch(true).take(p, launch + days * day, () -> true), "same month or rollback");
        long feb = launch + 31 * day;
        eq(1, new ShowcasePolicy.Launch(true).take(p, feb, () -> true), "panels");
        eq(-1, new ShowcasePolicy.Launch(true).take(p, feb + 29 * day, () -> true), "new month with 29 days");
        check(p.setReminders(false), "save opt-out");
        p = new ShowcasePolicy(store, utc, true);
        eq(-1, new ShowcasePolicy.Launch(true).take(p, feb + 30 * day, () -> true), "forever after restart");
        check(p.setReminders(true), "re-enable");
        eq(2, new ShowcasePolicy.Launch(true).take(p, feb + 30 * day, () -> true), "tours after 30 days");
        int[] calls = {0};
        eq(-1, new ShowcasePolicy.Launch(true).take(p, feb + 61 * day, () -> ++calls[0] == 1), "paid during commit");
        eq(2, calls[0], "recheck");
        eq(-1, new ShowcasePolicy.Launch(true).take(p, feb + 62 * day, () -> true), "reservation survives collision");
        store.fail = true;
        eq(-1, new ShowcasePolicy.Launch(true).take(p, feb + 93 * day, () -> true), "disk failure");
        store.raw = "{}";
        check(!new ShowcasePolicy(store, utc, true).reminders(), "corrupt state");
        // showcase-v1.json as Herald 0.14.2 wrote it, byte for byte: printed by that version's code on this
        // timeline (PLAN-20261227-reminder-limits-reviews T04). A TV that updates reads its own record. One that
        // fails to load is never replaced, so reminders on that TV would end for good.
        String qualified = "{\"first_use_s\":1766664000,\"last_day\":\"2025-12-27\",\"days\":3,\"last_prompt_s\":0,"
                + "\"last_month\":\"\",\"dismiss_forever\":false,\"demo_index\":0}";
        String reminded = "{\"first_use_s\":1766664000,\"last_day\":\"2025-12-27\",\"days\":3,\"last_prompt_s\":1767268800,"
                + "\"last_month\":\"2026-01\",\"dismiss_forever\":false,\"demo_index\":1}";
        Store old = new Store();
        old.raw = "{\"first_use_s\":1766664000,\"last_day\":\"2025-12-25\",\"days\":1,\"last_prompt_s\":0,"
                + "\"last_month\":\"\",\"dismiss_forever\":false,\"demo_index\":0}";
        ShowcasePolicy updated = new ShowcasePolicy(old, utc, true);
        check(updated.reminders(), "a 0.14.2 record after one day of cards loads");
        updated.rendered(start + day);
        updated.rendered(start + 2 * day);
        eq(qualified, old.raw, "the days it counted continue, in the same format");
        eq(0, new ShowcasePolicy.Launch(true).take(new ShowcasePolicy(old, utc, true), launch, () -> true),
                "a qualified 0.14.2 record still leads to its reminder");
        eq(reminded, old.raw, "the reminder is recorded as 0.14.2 recorded it");
        old.raw = reminded.replace("\"dismiss_forever\":false", "\"dismiss_forever\":true");
        updated = new ShowcasePolicy(old, utc, true);
        check(!updated.reminders() && updated.setReminders(true), "a 0.14.2 opt-out loads and can be turned back");
        eq(reminded, old.raw, "turned back on in the same format");
        // A launch can lead to a reminder for one second after its screen was created. The Google Play edition
        // must hear from Google Play first and may wait three. {Google Play edition, ms since creation, still open}
        for (Object[] wait : new Object[][]{{false, 0L, true}, {false, 1000L, true}, {false, 1001L, false},
                {true, 1001L, true}, {true, 3000L, true}, {true, 3001L, false}}) {
            Store box = new Store();
            box.raw = qualified;
            ShowcasePolicy.Launch opening = new ShowcasePolicy.Launch(true, 50_000L, (boolean) wait[0]);
            opening.at(50_000L + (long) wait[1]);
            eq((boolean) wait[2] ? 0 : -1, opening.take(new ShowcasePolicy(box, utc, true), launch, () -> true),
                    ((boolean) wait[0] ? "Google Play" : "other") + " edition, " + wait[1] + " ms after the screen was created");
        }
        ShowcasePolicy.Launch pressed = new ShowcasePolicy.Launch(true, 50_000L, true);
        pressed.cancel();
        pressed.at(50_500L);
        old.raw = qualified;
        eq(-1, pressed.take(new ShowcasePolicy(old, utc, true), launch, () -> true), "a key press ends the longer wait too");
        for (int[] boundary : new int[][]{{-1, -1}, {0, 0}, {3299, 0}, {3300, 1},
                {6599, 1}, {6600, 2}, {9999, 2}, {10000, -1}, {18000, -1}})
            eq(boundary[1], ShowcasePolicy.sceneFrame(boundary[0]), "ten-second sample " + boundary[0]);
        Fake tv = new Fake();
        check(!tv.cards.interruptsSettings(), "manual preview available before an alert");
        boolean[] preview = {true};
        tv.onSettingsInterrupted = () -> preview[0] = false;
        tv.post("arrival", "urgent", true);
        check(!preview[0] && tv.cards.interruptsSettings(), "real card closes preview on arrival");
        eq("arrival", tv.cards.showing().get(0).spec.id, "alert stays visible after preview closes");
        System.out.println("PASS settings-only showcase cadence, exclusions, live interruption and durable dismissal");
    }

    /** A clock and countdown in card text, the cases Samsung and LG follow too (tests/fixtures/check_live_text.py). */
    @SuppressWarnings("unchecked")
    private static void liveTextRules() throws Exception {
        File dir = new File(System.getProperty("herald.fixtures", "tests/fixtures"));
        Map<String,Object> doc = Json.parse(Files.readString(new File(dir, "live_text_r1.json").toPath()));
        Fake tv = new Fake();
        int cases = 0;
        for (Map<String,Object> c : (List<Map<String,Object>>)doc.get("parse")) {
            Map<String,Object> card = Json.fields("title", "Left {remaining}");
            card.putAll((Map<String,Object>)c.get("card"));
            Reply reply = tv.route("POST", "cards", card);
            if (Boolean.TRUE.equals(c.get("ok"))) ok(reply);
            else error(reply, 400, (String)c.get("error"));
            cases++;
        }
        for (Map<String,Object> c : (List<Map<String,Object>>)doc.get("remaining")) {
            Object until = c.get("countdown_until"), closes = c.get("closes_ms"), want = c.get("seconds");
            long now = ((Number)c.get("now_ms")).longValue();
            Long end = LiveText.end(until == null ? null : (Long)((Number)until).longValue(), closes == null ? null : (Long)((Number)closes).longValue());
            Long left = LiveText.seconds(now, end);
            eq(want == null ? null : (Long)((Number)want).longValue(), left, "seconds left " + c);
            // The next tick is exactly when the shown number changes.
            long wait = LiveText.next(now, end, true);
            check(wait >= 1 && wait <= 1000, "tick " + c);
            if (left != null && left > 0) {
                eq(left, LiveText.seconds(now + wait - 1, end), "same until the tick " + c);
                eq((Long)(left - 1), LiveText.seconds(now + wait, end), "one less at the tick " + c);
            }
            cases++;
        }
        for (Map<String,Object> c : (List<Map<String,Object>>)doc.get("render")) {
            Long left = c.get("remaining") == null ? null : (Long)((Number)c.get("remaining")).longValue();
            eq(c.get("out"), LiveText.render((String)c.get("text"), (String)c.get("clock"), LiveText.remaining(left)), "live text " + c);
            cases++;
        }
        for (Map<String,Object> c : (List<Map<String,Object>>)doc.get("widest")) {
            Long left = c.get("remaining") == null ? null : (Long)((Number)c.get("remaining")).longValue();
            String digit = (String)c.get("digit");
            eq(c.get("out"), LiveText.render((String)c.get("text"), LiveText.wideClock((String)c.get("clock"), digit),
                    LiveText.wideRemaining(left, digit)), "reserved room " + c);
            cases++;
        }
        for (Map<String,Object> c : (List<Map<String,Object>>)doc.get("spoken")) {
            eq(c.get("out"), LiveText.spoken((String)c.get("text")), "spoken " + c);
            cases++;
        }
        check(cases >= 50, "live text cases " + cases);
        eq(60000L - 123L, LiveText.next(120123L, null, false), "a clock alone waits for the next minute");
        // Line breaks belong to the widest text: "Ready at 88:88 or" + "in 88:88 minutes".
        eq("Ready at {clock} or\nin {remaining} minutes", LiveText.broken("Ready at {clock} or in {remaining} minutes", "88:88", "88:88", new int[]{18}), "a break stays");
        eq("{clock}\nand more", LiveText.broken("{clock} and more", "88:88", "", new int[]{6}), "a break after a token");
        eq("One\nTwo {clock}", LiveText.broken("One\nTwo {clock}", "88:88", "", new int[]{4}), "a written line break is kept once");
        eq("No break {clock}", LiveText.broken("No break {clock}", "88:88", "", new int[0]), "one line");
        // Speech leaves the tokens out, and a card without live_text keeps its braces.
        CardSpec live = new CardSpec(Json.fields("title", "Done at {clock}", "live_text", true), tv.settings);
        CardSpec plain = new CardSpec(Json.fields("title", "Done at {clock}"), tv.settings);
        eq("Done at", live.spoken(live.title), "spoken live title");
        eq("Done at {clock}", plain.spoken(plain.title), "spoken plain title");
    }

    /** A card with wake: true turns the TV on, but only when it would really show. */
    private static void wakeRules() throws Exception {
        Fake f = new Fake();
        f.wakeable = true;
        f.screen = false;
        f.cards.screen(false);
        // Two cards, one start. Both show with their full time once the screen is on.
        f.post("door", "wake", true, "category", "doorbell");
        f.post("wash", "wake", true, "category", "info");
        state(f, "door", "waiting", null);
        state(f, "wash", "waiting", null);
        eq(1, f.wakes, "one start for two cards");
        f.now += 3000;
        f.screen = true;
        f.cards.tick();
        state(f, "door", "showing", null);
        state(f, "wash", "showing", null);
        f.attach();
        eq((long) (int) f.cards.showing().get(0).spec.style.fields.get("duration"), f.cards.rows().get(0).get("remaining_s"), "full time after the wake");
        f.post("on", "wake", true, "category", "media");
        eq(1, f.wakes, "no start while the screen is on");
        f.cards.clear(Json.fields("all", true));

        // The screen stays off: a second try after 10 seconds, the end after 15.
        f = new Fake();
        f.wakeable = true;
        f.screen = false;
        f.cards.screen(false);
        f.post("late", "wake", true);
        f.now += 9999; f.cards.tick();
        eq(1, f.wakes, "no second start yet");
        f.now += 1; f.cards.tick();
        eq(2, f.wakes, "second start");
        f.now += 4999; f.cards.tick();
        state(f, "late", "waiting", null);
        f.now += 1; f.cards.tick();
        state(f, "late", "skipped", "screen_off");
        f.now += 60000; f.cards.tick();
        eq(2, f.wakes, "nothing left to wake for");

        // A card that stays open waits for the screen as before, and never turns it on again after someone turned it off.
        f.post("alarm", "wake", true, "style", Json.fields("duration", 0));
        eq(3, f.wakes, "sticky start");
        f.now += 20000; f.cards.tick(); f.cards.tick();
        state(f, "alarm", "waiting", null);
        int before = f.wakes;
        f.now += 60000; f.cards.tick();
        eq(before, f.wakes, "a sticky card stops asking");
        f.screen = true; f.cards.tick();
        state(f, "alarm", "showing", null);
        f.post("fresh", "wake", true, "category", "media", "style", Json.fields("duration", 0));
        f.screen = false; f.cards.tick();
        f.now += 11000; f.cards.tick();
        eq(before, f.wakes, "turned off by hand stays off");

        // Cards the TV would not show anyway.
        for (Object[] row : new Object[][] {
                {"dnd", Json.fields("display", Json.fields("dnd", true)), Json.fields(), "dnd"},
                {"night", Json.fields("display", Json.fields("night_start", "00:00", "night_end", "23:59")),
                        Json.fields("style", Json.fields("night", "hide")), "night"},
                {"hidden", Json.fields(), Json.fields("style", Json.fields("show_here", false)), "hidden"},
                {"playing", Json.fields(), Json.fields("style", Json.fields("over_playback", "skip")), "over_playback"}}) {
            Fake tv = new Fake();
            tv.wakeable = true;
            tv.playing = "playing".equals(row[0]);
            @SuppressWarnings("unchecked") Map<String,Object> patch = (Map<String,Object>) row[1], card = (Map<String,Object>) row[2];
            if (!patch.isEmpty()) tv.settings.put(patch);
            tv.screen = false;
            tv.cards.screen(false);
            card.putAll(Json.fields("id", "x", "title", "Fixture", "wake", true));
            tv.cards.post(new CardSpec(card, tv.settings));
            check("skipped".equals(tv.cards.detail("x").get("state")), row[0] + " is skipped");
            eq(0, tv.wakes, row[0] + " never turns the TV on");
        }
        Fake guest = new Fake();
        guest.wakeable = true;
        ok(guest.route("PUT", "viewing", Json.fields("revision", 0, "selection", "guest")));
        guest.screen = false;
        guest.cards.screen(false);
        Map<String,Object> secret = guest.post("secret", "wake", true, "category", "camera", "priority", "normal");
        eq("skipped privacy", secret.get("state") + " " + secret.get("reason"), "guest mode");
        eq(0, guest.wakes, "privacy never turns the TV on");

        // Without the overlay permission Home Assistant uses another way.
        Fake plain = new Fake();
        eq(false, ok(plain.route("GET", "status", Json.fields())).get("screen_wake_v1"), "no wake support");
        plain.wakeable = true;
        eq(true, ok(plain.route("GET", "status", Json.fields())).get("screen_wake_v1"), "wake support");
        plain.wakeable = false;
        plain.screen = false;
        plain.cards.screen(false);
        plain.post("late", "wake", true);
        state(plain, "late", "skipped", "screen_off");
        eq(0, plain.wakes, "nothing to start");
        error(plain.route("POST", "cards", Json.fields("title", "x", "wake", "yes")), 400, "bad wake");
        ok(plain.route("POST", "cards", Json.fields("title", "x", "wake", false)));
        check(new MonitorSpec(Json.fields("streams", List.of("rtsp://cam/1"), "wake", true), plain.settings).streams.get(0).wake, "a camera can wake the TV");
    }

    /** Exact width and button borders, the cases Samsung and LG follow too (tests/fixtures/check_look_fields.py). */
    @SuppressWarnings("unchecked")
    private static void lookFieldRules() throws Exception {
        File dir = new File(System.getProperty("herald.fixtures", "tests/fixtures"));
        Map<String,Object> doc = Json.parse(Files.readString(new File(dir, "look_fields_r1.json").toPath()));
        Map<String,Object> errors = (Map<String,Object>)doc.get("errors");
        int cases = 0;
        Fake tv = new Fake();
        for (Map<String,Object> c : (List<Map<String,Object>>)doc.get("parse")) {
            Reply reply = tv.route("POST", "cards", Json.fields("title", "Hello", "style", Json.fields((String)c.get("field"), c.get("value"))));
            if (Boolean.TRUE.equals(c.get("ok"))) ok(reply);
            else error(reply, 400, (String)errors.get("style"));
            cases++;
        }
        for (Map<String,Object> c : (List<Map<String,Object>>)doc.get("parse_button")) {
            Reply reply = tv.route("POST", "cards", Json.fields("title", "Hello", "buttons", List.of(Json.fields("id", "open", "label", "Open",
                    "style", Json.fields((String)c.get("field"), c.get("value"))))));
            if (Boolean.TRUE.equals(c.get("ok"))) ok(reply);
            else error(reply, 400, (String)errors.get("button"));
            cases++;
        }
        Style plain = Style.defaults("none", "#FFFFFF", 10, "queue", "medium", "normal");
        java.util.function.Function<Object,Object> width = v -> plain.merge(Json.fields("width", v), "style").fields.get("width");
        for (Map<String,Object> c : (List<Map<String,Object>>)doc.get("width")) {
            int px = LookFields.cardWidth(width.apply(c.get("width")), (String)c.get("layout"), Boolean.TRUE.equals(c.get("fullscreen")), number(c, "screen"));
            eq(c.get("px") == null ? 0 : number(c, "px"), px, "width " + c);
            cases++;
        }
        for (Map<String,Object> c : (List<Map<String,Object>>)doc.get("smaller")) {
            eq(c.get("to"), LookFields.smaller(width.apply(c.get("width"))), "smaller " + c);
            cases++;
        }
        for (Map<String,Object> c : (List<Map<String,Object>>)doc.get("line")) {
            eq(number(c, "px"), LookFields.line((String)c.get("border"), number(c, "height")), "line " + c);
            cases++;
        }
        for (Map<String,Object> c : (List<Map<String,Object>>)doc.get("card")) {
            Map<String,Object> request = (Map<String,Object>)c.get("request");
            Style look = c.containsKey("look") ? plain.merge((Map<String,Object>)c.get("look"), "look")
                    : tv.settings.resolve("general", (String)c.get("look_id"), null);
            eq(c.get("border"), LookFields.implied(look.merge(request, "style"), request).fields.get("border"), "card " + c);
            cases++;
        }
        for (Map<String,Object> c : (List<Map<String,Object>>)doc.get("button")) {
            Map<String,Object> request = (Map<String,Object>)c.get("request"), own = (Map<String,Object>)c.get("button");
            Map<String,Object> style = LookFields.implied(plain.merge((Map<String,Object>)c.get("look"), "look").merge(request, "style"), request).fields;
            eq(c.get("border"), LookFields.buttonBorder(style, request, own), "button " + c);
            eq(c.get("color"), String.format("#%08X", LookFields.borderColor(style, own)), "border color " + c);
            Integer focus = LookFields.focusColor(style, own);
            eq(c.get("focus_color"), focus == null ? null : String.format("#%08X", focus), "ring color " + c);
            cases++;
        }

        // The request's own colour counts end to end, a stored Look's never does, and night takes a quarter off.
        CardSpec bordered = new CardSpec(Json.fields("title", "Hello", "style", Json.fields("border_color", "#2ECC71")), tv.settings);
        eq("thin", bordered.style.fields.get("border"), "border colour alone");
        CardSpec quiet = new CardSpec(Json.fields("title", "Hello", "look", "sidecar"), tv.settings);
        eq("none", quiet.style.fields.get("border"), "Sidecar keeps no border");
        int[][] origin = new int[1][2];
        CardFrame.place("top_right", 1920, 1080, new int[][]{{1901, 200}}, new boolean[]{false}, 0, new int[][]{{0,0,0,0}}, origin, new int[]{3});
        eq(0, origin[0][0], "a very wide card stays on the screen");
        for (String key : List.of("width", "button_border", "button_border_color", "button_focus_border_color"))
            check(!Entitlements.PRO_STYLE_KEYS.contains(key), key + " is free");
        System.out.println("PASS look fields: " + cases + " shared cases for exact width and button borders");
    }

    private static int number(Map<String,Object> row, String key) { return ((Number)row.get(key)).intValue(); }

    /** Public busy: Herald's own cards, pairing code and audio. Another app's playback must never show there. */
    private static void busyInfo() throws IOException {
        Fake tv = new Fake();
        eq(false, busy(tv), "nothing to cut off");
        tv.playing = true;
        eq(false, busy(tv), "another app's playback stays private");
        tv.playing = false;
        tv.speaking = true;
        eq(true, busy(tv), "Herald speaks");
        tv.speaking = false;
        tv.pairingShown = true;
        eq(true, busy(tv), "pairing code");
        tv.pairingShown = false;
        tv.post("arrival", "urgent", true);
        eq(true, busy(tv), "alert");
        tv.cards.clear(Json.fields("all", true));
        eq(false, busy(tv), "alert closed");
        System.out.println("PASS an update can wait for what Herald shows, without telling what the TV plays");
    }

    private static Object busy(Fake tv) throws IOException {
        return Json.parse(tv.request("GET", "/v1/info", "", "").body).get("busy");
    }

    private static void usageReporter() {
        class MemStore implements FreePolicy.Store {
            String raw;
            public String read() { return raw; }
            public void commit(String text) { raw = text; }
        }
        MemStore store = new MemStore();
        List<Map<String, Object>> sent = new ArrayList<>();
        UsageReporter r = new UsageReporter(store, body -> sent.add(Json.parse(body)));
        check(!r.isEnabled(), "usage reporter starts off by default");
        UsageReporter.Snapshot snap = new UsageReporter.Snapshot(
                UsageReporter.detectPlatform(false, "Google"), "0.11.4", "play", "pro",
                UsageReporter.formatOsMajor(false, 34, "14.1"), "Google LLC",
                UsageReporter.detectPairingMode(true, false, false), "webrtc");
        long t0 = java.time.Instant.parse("2026-12-01T12:00:00Z").getEpochSecond();
        r.recordSetupComplete(snap, t0);
        r.recordRealActivity("camera_alert", snap, t0 + 60);
        eq(0, sent.size(), "disabled reporter sends nothing");
        eq("google", snap.manufacturer, "normalized known maker");
        eq("other", UsageReporter.normalizeManufacturer("ObscureBox999"), "unknown maker bucketed to other");
        eq("fire_tv", UsageReporter.detectPlatform(true, "Amazon"), "fire tv platform");
        eq("fireos_8", UsageReporter.formatOsMajor(true, 30, "11"), "fireos 8 major");

        check(r.setEnabled(true, snap, t0), "opt in succeeds");
        eq(1, sent.size(), "opt in sends setup_complete");
        eq("setup_complete", sent.get(0).get("event"), "setup event");
        eq("google", sent.get(0).get("manufacturer"), "setup includes coarse maker");
        check(!sent.get(0).containsKey("device_id"), "never includes device_id");

        sent.clear();
        r.recordRealActivity("camera_alert", snap, t0 + 120);
        eq(3, sent.size(), "first_delivery + active_month + active_week");
        eq("first_delivery", sent.get(0).get("event"), "first_delivery");
        eq("active_month", sent.get(1).get("event"), "active_month");
        eq(Arrays.asList("camera_alert"), sent.get(1).get("features"), "camera_alert carried once on active_month");
        eq("active_week", sent.get(2).get("event"), "active_week");
        check(!sent.get(2).containsKey("features"), "no duplicate features in same week");

        // Next week, same month: new feature sent once on active_week; camera_alert not repeated; retained_7d triggers
        sent.clear();
        long t8 = t0 + 8 * UsageReporter.DAY;
        r.recordRealActivity("camera_alert", snap, t8);
        r.recordRealActivity("quick_controls", snap, t8 + 60);
        // On t8: retained_7d + active_week (no new feature yet); record quick_controls buffered until next week
        eq(2, sent.size(), "retained_7d + active_week");
        eq("retained_7d", sent.get(0).get("event"), "retained_7d");
        eq("active_week", sent.get(1).get("event"), "active_week week 2");

        sent.clear();
        long t15 = t0 + 15 * UsageReporter.DAY;
        r.recordRealActivity("timers", snap, t15);
        eq(1, sent.size(), "week 3 active_week only");
        eq(Arrays.asList("quick_controls", "timers"), sent.get(0).get("features"), "only new month features sent once");

        // 30+ days later + new month + version bump
        sent.clear();
        UsageReporter.Snapshot snap2 = new UsageReporter.Snapshot(
                "android_tv", "0.11.5", "play", "pro", "android_14", "Google", "ha", "webrtc");
        long t35 = t0 + 35 * UsageReporter.DAY;
        r.recordRealActivity("camera_alert", snap2, t35);
        eq(4, sent.size(), "version_updated + retained_30d + active_month + active_week");
        eq("version_updated", sent.get(0).get("event"), "version_updated");
        eq("retained_30d", sent.get(1).get("event"), "retained_30d");
        eq("active_month", sent.get(2).get("event"), "new month active_month");
        eq(Arrays.asList("camera_alert"), sent.get(2).get("features"), "month reset counts camera_alert once in Jan");

        // Opting out stops sends and clears feature sets
        sent.clear();
        check(r.setEnabled(false, snap2, t35 + 60), "opt out saves");
        UsageReporter reloaded = new UsageReporter(store, body -> sent.add(Json.parse(body)));
        check(!reloaded.isEnabled(), "opt out persists across restart");
        reloaded.recordRealActivity("camera_wall", snap2, t35 + 120);
        eq(0, sent.size(), "zero sends after opt out");
        System.out.println("PASS opt-in UsageReporter milestones, retention, monthly feature dedupe and opt-out");
    }

    /** PLAN-20261209-reliability-pack T01: the remote_shortcut status helpers. */
    static void shortcutStatus() {
        eq("off", KeyPolicy.shortcutModeKey(0), "mode 0");
        eq("mute", KeyPolicy.shortcutModeKey(1), "mode 1");
        eq("hold_back", KeyPolicy.shortcutModeKey(2), "mode 2");
        eq("hold_ok", KeyPolicy.shortcutModeKey(3), "mode 3");
        eq("off", KeyPolicy.shortcutModeKey(7), "unknown mode");
        String pkg = "co.tbrkr.herald";
        eq(false, KeyPolicy.shortcutListed(null, pkg), "no setting");
        eq(false, KeyPolicy.shortcutListed("", pkg), "empty setting");
        eq(true, KeyPolicy.shortcutListed("co.tbrkr.herald/.MonitorShortcut", pkg), "short form");
        eq(true, KeyPolicy.shortcutListed("co.tbrkr.herald/co.tbrkr.herald.MonitorShortcut", pkg), "full form");
        eq(true, KeyPolicy.shortcutListed("com.other/.Svc:co.tbrkr.herald/.MonitorShortcut", pkg), "after another service");
        eq(false, KeyPolicy.shortcutListed("com.other/.MonitorShortcut", pkg), "another package");
        eq(false, KeyPolicy.shortcutListed("co.tbrkr.herald/.MonitorShortcutX", pkg), "longer name");
        // PLAN-20261215-remote-keys-addon T01: the same match for any package and service name.
        String addon = RemoteBridgeContract.ADDON_PACKAGE;
        eq(true, KeyPolicy.shortcutListed("co.tbrkr.herald/.MonitorShortcut", pkg, "MonitorShortcut"), "3-arg built-in");
        eq(true, KeyPolicy.shortcutListed("co.tbrkr.herald.remote/.RemoteKeysService", addon, "RemoteKeysService"), "add-on short form");
        eq(true, KeyPolicy.shortcutListed("co.tbrkr.herald.remote/co.tbrkr.herald.remote.RemoteKeysService", addon,
                "RemoteKeysService"), "add-on full form");
        eq(false, KeyPolicy.shortcutListed("co.tbrkr.herald/.MonitorShortcut", addon, "RemoteKeysService"), "built-in is not the add-on");
        eq(false, KeyPolicy.shortcutListed("co.tbrkr.herald.remote/.RemoteKeysService", pkg), "add-on is not the built-in");
        eq(false, KeyPolicy.shortcutListed("co.tbrkr.herald.remote/.RemoteKeysService", addon, null), "no service name");
        eq(false, KeyPolicy.shortcutListed("co.tbrkr.herald.remote/.", addon, ""), "empty service name");
        eq(false, KeyPolicy.shortcutListed(null, addon, "RemoteKeysService"), "3-arg no setting");
        pass("remote shortcut status: mode names and the enabled-services match");
    }

    /** PLAN-20261226-play-remote-keys-rollout T10: which app runs the remote buttons when both could. */
    static void shortcutHandover() {
        for (int bits = 0; bits < 8; bits++) {
            boolean play = (bits & 4) != 0, on = (bits & 2) != 0, addon = (bits & 1) != 0;
            eq(false, KeyPolicy.builtinInCharge(false, play, on, addon), "not declared " + bits);
        }
        for (int bits = 0; bits < 4; bits++)
            eq(true, KeyPolicy.builtinInCharge(true, false, (bits & 2) != 0, (bits & 1) != 0), "Remote shortcut edition " + bits);
        eq(false, KeyPolicy.builtinInCharge(true, true, false, true), "Play update: the add-on keeps the buttons");
        eq(true, KeyPolicy.builtinInCharge(true, true, true, true), "Play, turned on: Herald takes over");
        eq(true, KeyPolicy.builtinInCharge(true, true, true, false), "Play, turned on, no add-on");
        eq(true, KeyPolicy.builtinInCharge(true, true, false, false), "Play without the add-on: Herald offers it");
        eq(false, KeyPolicy.addonKeeps(false, false, false), "no add-on");
        eq(false, KeyPolicy.addonKeeps(false, true, false), "uninstalled, setting left behind");
        eq(true, KeyPolicy.addonKeeps(true, true, true), "on again after the built-in service");
        eq(true, KeyPolicy.addonKeeps(true, true, false), "on");
        eq(true, KeyPolicy.addonKeeps(true, false, false), "turned off by Android, built-in never used");
        eq(false, KeyPolicy.addonKeeps(true, false, true), "off after a move to the built-in service");
        eq(true, KeyPolicy.builtinDormant(true, false), "Play without consent");
        eq(false, KeyPolicy.builtinDormant(true, true), "Play with consent");
        eq(false, KeyPolicy.builtinDormant(false, false), "Remote shortcut edition needs no consent flag");
        pass("remote shortcut handover: one app in charge, consent gate on Google Play");
    }

    /** PLAN-20261215-remote-keys-addon T02: CardBoard.toggleHud opens or closes under one lock and keeps setHud(true)'s guards. */
    static void shortcutToggleHud() {
        Fake f = new Fake();
        failure(() -> f.cards.toggleHud(), 409, "HUD is empty");
        eq(false, f.cards.hudOpen(), "an empty HUD stays closed");
        f.settings.put(at("display.clock_enabled", true));
        long seq = f.events.latest();
        eq(true, f.cards.toggleHud(), "toggle opens");
        eq(true, f.cards.hudOpen(), "open after the first toggle");
        eq(false, f.cards.toggleHud(), "toggle closes");
        eq(false, f.cards.hudOpen(), "closed after the second toggle");
        java.util.function.LongFunction<String> hudEvents = since -> {
            List<String> open = new ArrayList<>();
            for (Object ev : f.since(since))
                if ("hud".equals(((Map<?, ?>) ev).get("type"))) open.add(String.valueOf(((Map<?, ?>) ev).get("open")));
            return open.toString();
        };
        eq("[true, false]", hudEvents.apply(seq), "one hud open event, then one close event");
        seq = f.events.latest();
        f.pairingShown = true;
        failure(() -> f.cards.toggleHud(), 409, "HUD focus unavailable");
        f.pairingShown = false;
        f.screen = false;
        failure(() -> f.cards.toggleHud(), 409, "screen off");
        f.screen = true;
        f.overlay = false;
        failure(() -> f.cards.toggleHud(), 409, "overlay not allowed");
        f.overlay = true;
        f.cards.post(new CardSpec(Json.fields("id", "door", "title", "Door",
                "buttons", List.of(Json.fields("id", "dismiss", "label", "Dismiss", "action", "dismiss"))), f.settings));
        failure(() -> f.cards.toggleHud(), 409, "another card has focus");
        eq(false, f.cards.hudOpen(), "blocked toggles leave the HUD closed");
        eq("[]", hudEvents.apply(seq), "blocked toggles emit no hud event");
        f.cards.delete("door");
        eq(true, f.cards.toggleHud(), "opens once the focused card is gone");
        f.overlay = false;
        failure(() -> f.cards.toggleHud(), 409, "overlay not allowed");
        eq(false, f.cards.hudOpen(), "an overlay loss closes the HUD before the toggle decides");
        f.overlay = true;
        pass("shortcutToggleHud: toggle opens and closes with symmetric hud events and answers 409 for pairing, screen off, "
                + "a denied overlay and a focused card");
    }

    /** PLAN-20261215-remote-keys-addon T01: ShortcutActivity's action allowlist. */
    static void shortcutIntents() {
        eq(ShortcutIntents.Action.OPEN_HUD, ShortcutIntents.resolve("co.tbrkr.herald.action.OPEN_HUD"), "open");
        eq(ShortcutIntents.Action.TOGGLE_HUD, ShortcutIntents.resolve("co.tbrkr.herald.action.TOGGLE_HUD"), "toggle");
        eq(ShortcutIntents.Action.FOCUS_MONITOR, ShortcutIntents.resolve("co.tbrkr.herald.action.FOCUS_MONITOR"), "focus");
        eq(ShortcutIntents.ACTION_OPEN_HUD, "co.tbrkr.herald.action.OPEN_HUD", "open action string");
        for (String other : Arrays.asList(null, "", "  ", "co.tbrkr.herald.action.DISMISS_CARD", "android.intent.action.MAIN",
                "co.tbrkr.herald.action.open_hud", " co.tbrkr.herald.action.OPEN_HUD", "co.tbrkr.herald.action.ENABLE_RECEIVING"))
            eq(null, ShortcutIntents.resolve(other), "not allowlisted: " + other);
        pass("shortcutIntents: OPEN_HUD, TOGGLE_HUD and FOCUS_MONITOR resolve; null, blank and every other action do not");
    }

    /** PLAN-20261215-remote-keys-addon T01: the bridge protocol constants and validators. */
    static void remoteBridgeContract() {
        eq(1, RemoteBridgeContract.PROTOCOL_VERSION, "protocol");
        eq("co.tbrkr.herald", RemoteBridgeContract.HERALD_PACKAGE, "herald package");
        eq("co.tbrkr.herald.remote", RemoteBridgeContract.ADDON_PACKAGE, "add-on package");
        eq("co.tbrkr.herald.remote.RemoteKeysService", RemoteBridgeContract.ADDON_SERVICE_CLASS, "add-on service");
        eq("co.tbrkr.herald.remote.SetupActivity", RemoteBridgeContract.ADDON_SETUP_ACTIVITY, "add-on setup");
        eq("co.tbrkr.herald.RemoteBridgeService", RemoteBridgeContract.BRIDGE_SERVICE_CLASS, "bridge service");
        eq("co.tbrkr.herald.permission.REMOTE_BRIDGE", RemoteBridgeContract.PERMISSION_BRIDGE, "permission");
        eq("co.tbrkr.herald.action.BRIDGE_WAKE", RemoteBridgeContract.ACTION_BRIDGE_WAKE, "wake action");
        eq(16384, RemoteBridgeContract.MAX_KEYS_JSON_BYTES, "keys limit");
        eq(2000L, RemoteBridgeContract.NAV_TIMEOUT_MS, "nav timeout");
        eq(300L, RemoteBridgeContract.CLASSIC_ACK_TIMEOUT_MS, "classic ack timeout");
        eq("[1, 2, 3, 4, 5, 6, 7, 8]", Arrays.toString(new int[]{RemoteBridgeContract.MSG_HELLO, RemoteBridgeContract.MSG_STATE,
                RemoteBridgeContract.MSG_TRIGGER_CLASSIC, RemoteBridgeContract.MSG_TRIGGER_KEY, RemoteBridgeContract.MSG_LEARN_RESULT,
                RemoteBridgeContract.MSG_NAV_RESULT, RemoteBridgeContract.MSG_BYE, RemoteBridgeContract.MSG_LEARN_REFUSED}),
                "add-on codes");
        eq("[101, 102, 103, 104, 105]", Arrays.toString(new int[]{RemoteBridgeContract.MSG_CONFIG,
                RemoteBridgeContract.MSG_LEARN_START, RemoteBridgeContract.MSG_LEARN_CANCEL, RemoteBridgeContract.MSG_NAVIGATE,
                RemoteBridgeContract.MSG_TRIGGER_CLASSIC_RESULT}), "herald codes");
        eq("none|stopped|builtin_active|consent_required", RemoteBridgeContract.REASON_NONE + "|" + RemoteBridgeContract.REASON_STOPPED
                + "|" + RemoteBridgeContract.REASON_BUILTIN_ACTIVE + "|" + RemoteBridgeContract.REASON_CONSENT_REQUIRED, "reasons");
        for (String reason : Arrays.asList("none", "stopped", "builtin_active", "consent_required"))
            eq(true, RemoteBridgeContract.isValidInactiveReason(reason), "reason " + reason);
        for (String reason : Arrays.asList(null, "", "NONE", "paused"))
            eq(false, RemoteBridgeContract.isValidInactiveReason(reason), "bad reason " + reason);
        eq("protocol_version|session_id|keys_json|took_focus|global_action", RemoteBridgeContract.KEY_PROTOCOL + "|"
                + RemoteBridgeContract.KEY_SESSION_ID + "|" + RemoteBridgeContract.KEY_KEYS_JSON + "|"
                + RemoteBridgeContract.KEY_TOOK_FOCUS + "|" + RemoteBridgeContract.KEY_GLOBAL_ACTION, "bundle keys");
        eq("keys_revision|deadline_elapsed_ms", RemoteBridgeContract.KEY_KEYS_REVISION + "|" + RemoteBridgeContract.KEY_DEADLINE,
                "revision and deadline keys");
        eq(true, RemoteBridgeContract.isAllowedGlobalAction(1), "Back");
        eq(true, RemoteBridgeContract.isAllowedGlobalAction(2), "Home");
        for (int action : new int[]{0, 3, 4, 5, 6, 7, 8, 16, -1})
            eq(false, RemoteBridgeContract.isAllowedGlobalAction(action), "global action " + action);
        for (String gesture : Arrays.asList("single_press", "multi_press", "long_press_start", "long_press_end"))
            eq(true, RemoteBridgeContract.isValidTriggerGesture(gesture), gesture);
        for (String gesture : Arrays.asList(null, "", "press", "hold", "double"))
            eq(false, RemoteBridgeContract.isValidTriggerGesture(gesture), "bad gesture " + gesture);
        for (String action : Arrays.asList("hud", "monitor", "event"))
            eq(true, RemoteBridgeContract.isValidTriggerAction(action), action);
        for (String action : Arrays.asList(null, "none", "launch", "HUD"))
            eq(false, RemoteBridgeContract.isValidTriggerAction(action), "bad action " + action);
        eq("[1, 2, 4, 8, 0, 0]", Arrays.toString(new int[]{RemoteBridgeContract.modeBit(0), RemoteBridgeContract.modeBit(1),
                RemoteBridgeContract.modeBit(2), RemoteBridgeContract.modeBit(3), RemoteBridgeContract.modeBit(4),
                RemoteBridgeContract.modeBit(-1)}), "mode bits");
        eq(true, RemoteBridgeContract.modeSupported(0b0101, 2), "Hold Back in mask");
        eq(false, RemoteBridgeContract.modeSupported(0b0101, 3), "Hold OK not in mask");
        eq(false, RemoteBridgeContract.modeSupported(-1, 4), "unknown mode never supported");
        eq(true, RemoteBridgeContract.isValidKeysJson("[]"), "empty list");
        eq(true, RemoteBridgeContract.isValidKeysJson("[{\"id\":\"red\",\"name\":\"Red\",\"key_code\":183,\"press\":\"hud\"}]"), "one key");
        for (String bad : Arrays.asList(null, "", "{", "{}", "[1]", "[{\"id\":\"red\",\"name\":\"Red\",\"key_code\":3,\"press\":\"hud\"}]"))
            eq(false, RemoteBridgeContract.isValidKeysJson(bad), "bad keys " + bad);
        // Multibyte names: the limit counts UTF-8 bytes, not chars.
        String head = "[{\"id\":\"k\",\"name\":\"\u00e9\u20ac\u20ac\",\"key_code\":183,\"press\":\"hud\"}]";
        StringBuilder exact = new StringBuilder(head);
        while (exact.toString().getBytes(StandardCharsets.UTF_8).length < 16384) exact.append('\n');
        eq(16384, exact.toString().getBytes(StandardCharsets.UTF_8).length, "exactly 16384 bytes");
        eq(true, RemoteBridgeContract.isValidKeysJson(exact.toString()), "16384 bytes accepted");
        eq(false, RemoteBridgeContract.isValidKeysJson(exact + "\n"), "16385 bytes refused though under 16384 chars");
        pass("remoteBridgeContract: protocol v1 codes, keys, reasons, Back/Home allowlist and the 16384-byte UTF-8 key list limit");
    }

    /** PLAN-20261209-remote-key-triggers T09: synthesized volume steps for a held key. */
    /** The release of a held Back that Android passes on after 500 ms must not close the HUD the hold has opened. */
    static void passedOnBack() {
        KeyPolicy.PassedOnBack back = new KeyPolicy.PassedOnBack();
        check(!back.take(5000), "no press before it");
        back.down(true, 1000);
        check(back.take(2500), "the HUD gets the release before the service has seen it");
        back.up(1000, 1900, 2510, 400);
        check(!back.take(2600), "one Back per hold");
        back.down(true, 1000);
        back.up(1000, 1900, 2300, 400);
        check(back.take(2700), "the service saw it 400 ms late, then the HUD gets it");
        back.down(true, 1000);
        back.up(1000, 1900, 2300, 400);
        check(!back.take(7300), "5 s later it is a new Back");
        back.down(true, 1000);
        back.up(1000, 1900, 2299, 400);
        check(!back.take(2400), "answered in time: Android passed nothing on");
        back.down(true, 1000);
        back.up(1000, 1399, 2400, 400);
        check(!back.take(2500), "a short press opens nothing");
        back.down(true, 1000);
        back.up(1000, 1900, 2300, 400);
        back.down(false, 2400);
        check(!back.take(2500), "the next press belongs to the HUD");
    }

    static void volumeRepeat() {
        eq(0L, KeyPolicy.volumeRepeat(1000, 1399, 400, 50, false), "before the repeat timeout");
        eq(1L, KeyPolicy.volumeRepeat(1000, 1400, 400, 50, false), "at the repeat timeout");
        eq(3L, KeyPolicy.volumeRepeat(1000, 1500, 400, 50, false), "two delays later");
        eq(0L, KeyPolicy.volumeRepeat(1000, 3000, 400, 50, true), "real repeats arrived");
        pass("volume repeat: steps only after the repeat timeout and only without real repeats");
    }

    /**
     * PLAN-20261215-remote-keys-addon review finding 10: Herald Free's swap from learned keys to a classic
     * shortcut removes nothing unless the provider still runs the mode and the keys are at the revision
     * the user confirmed; then it clears the keys and stores the mode in one step.
     */
    static void shortcutSwap() {
        final class Store implements ShortcutSwap.Keys {
            int revision = 4;
            boolean cleared;

            @Override public int revision() { return revision; }

            @Override public void clear() {
                cleared = true;
                revision++;
            }
        }
        final class Provider implements ShortcutSwap.Shortcut {
            boolean available = true, supported = true;
            int stored = -1;

            @Override public boolean available() { return available; }

            @Override public boolean supported(int mode) { return supported; }

            @Override public void storeMode(int mode) { stored = mode; }
        }
        Store keys = new Store();
        Provider off = new Provider();
        off.available = false;
        eq(ShortcutSwap.PROVIDER_OFF, ShortcutSwap.apply(keys, off, 4, 2), "provider off");
        eq("false|4|-1", keys.cleared + "|" + keys.revision + "|" + off.stored, "provider off: keys and mode intact");
        Provider unsupported = new Provider();
        unsupported.supported = false;
        eq(ShortcutSwap.PROVIDER_OFF, ShortcutSwap.apply(keys, unsupported, 4, 3), "mode not offered");
        eq("false|4|-1", keys.cleared + "|" + keys.revision + "|" + unsupported.stored, "mode not offered: intact");
        Provider on = new Provider();
        eq(ShortcutSwap.PROVIDER_OFF, ShortcutSwap.apply(keys, on, 4, 0), "Off is not a replacement");
        eq(ShortcutSwap.REVISION_CHANGED, ShortcutSwap.apply(keys, on, 3, 2), "keys changed since the dialog");
        eq("false|4|-1", keys.cleared + "|" + keys.revision + "|" + on.stored, "revision mismatch: keys and mode intact");
        eq(null, ShortcutSwap.apply(keys, on, 4, 2), "confirmed swap");
        eq("true|5|2", keys.cleared + "|" + keys.revision + "|" + on.stored, "swap: keys cleared at the next revision, mode stored");
        pass("remote shortcut swap: a disconnected provider or a changed key revision removes nothing; a confirmed swap clears and stores");
    }

    /** PLAN-20261224-tile-pictures-graphs T10: what the Remote keys screen may be told to show. */
    static void remoteKeyLabels() {
        java.util.function.Function<String, Map<String, Map<String, String>>> parse =
                text -> RemoteKeyLabels.parse(Json.parseValue(text));
        java.util.function.Function<String, String> field = text -> invalidField(() -> parse.apply(text));
        String emoji = "\uD83D\uDCA1", max = emoji.repeat(RemoteKeyLabels.MAX_TEXT);
        Map<String, Map<String, String>> labels = parse.apply("{\"labels\":{\"red\":{\"press\":\"Turn on Porch light\","
                + "\"hold\":\"" + max + "\"},\"not_learned\":{\"double\":\"x\"}}}");
        eq(List.of("red", "not_learned"), new ArrayList<>(labels.keySet()), "ids need not be learned");
        eq("Turn on Porch light", RemoteKeyLabels.of(labels, "red", "press"), "label by key and gesture");
        eq(max, RemoteKeyLabels.of(labels, "red", "hold"), "60 code points, not 60 chars");
        eq(null, RemoteKeyLabels.of(labels, "red", "double"), "no label for a gesture");
        eq(null, RemoteKeyLabels.of(labels, "blue", "press"), "no label for a key");
        for (Runnable write : new Runnable[]{() -> labels.remove("red"), () -> labels.get("red").put("press", "x")}) {
            boolean refused = false;
            try { write.run(); } catch (UnsupportedOperationException e) { refused = true; }
            check(refused, "parsed labels cannot change");
        }
        eq(0, parse.apply("{\"labels\":{}}").size(), "an empty map is valid");
        for (String body : new String[]{"{}", "[]", "null", "{\"labels\":null}", "{\"labels\":[]}",
                "{\"labels\":{},\"revision\":1}", "{\"labels\":{\"Bad Id\":{\"press\":\"x\"}}}",
                "{\"labels\":{\"\":{\"press\":\"x\"}}}", "{\"labels\":{\"" + "k".repeat(33) + "\":{\"press\":\"x\"}}}"})
            eq("labels", field.apply(body), "refused labels " + body);
        for (String value : new String[]{"null", "{}", "\"x\"", "{\"tap\":\"x\"}", "{\"press\":null}", "{\"press\":1}",
                "{\"press\":\"\"}", "{\"press\":\"  \"}", "{\"press\":\"" + max + "x\"}", "{\"press\":\"a\\nb\"}",
                "{\"press\":\"a\\u007fb\"}", "{\"press\":\"a\\u0085b\"}", "{\"press\":\"a\\u2028b\"}", "{\"press\":\"a\\u2029b\"}"})
            eq("labels.red", field.apply("{\"labels\":{\"red\":" + value + "}}"), "refused label " + value);
        for (int count : new int[]{16, 17}) {
            StringBuilder many = new StringBuilder("{\"labels\":{");
            for (int i = 0; i < count; i++) many.append(i == 0 ? "" : ",").append("\"k").append(i).append("\":{\"press\":\"x\"}");
            String body = many.append("}}").toString();
            if (count == 16) eq(16, parse.apply(body).size(), "16 keys");
            else eq("labels", field.apply(body), "17 keys");
        }
        eq("Movie night", RemoteKeyLabels.shorten("Movie night"), "a short label stays whole");
        eq(emoji.repeat(40), RemoteKeyLabels.shorten(emoji.repeat(40)), "40 code points stay whole");
        eq(emoji.repeat(40) + "…", RemoteKeyLabels.shorten(emoji.repeat(41)), "a long label is cut between code points");
        pass("remote key labels: ids, gestures, text limits, unmodifiable result and list shortening");
    }

    /** PLAN-20261209-remote-key-triggers T01: the remote key model, free rule, ids and gestures. */
    static void remoteKeys() {
        remoteKeyLabels();
        java.util.function.Function<String, Object> js = Json::parseValue;
        String twoText = "[{\"id\":\"netflix\",\"name\":\"Netflix\",\"key_code\":191,\"device\":null,"
                + "\"device_name\":\"G20 remote\",\"press\":\"event\",\"hold\":\"hud\",\"double\":\"none\",\"keep_normal\":false},"
                + "{\"id\":\"red\",\"name\":\"Red\",\"key_code\":183,\"device\":\"abc123\",\"device_name\":null,"
                + "\"press\":\"monitor\",\"hold\":\"none\",\"double\":\"event\",\"keep_normal\":true}]";
        List<RemoteKeys.Mapping> keys = RemoteKeys.parse(js.apply(twoText));
        eq(2, keys.size(), "two keys parsed");
        RemoteKeys.KeyIndex index = new RemoteKeys.KeyIndex(keys);
        eq(true, index.contains(191), "unbound mapping indexed");
        eq(false, index.needsDevice(191), "no descriptor lookup for unbound key");
        eq(true, index.needsDevice(183), "bound mapping requires descriptor");
        for (int code : new int[]{-1, 0, 22, 400, 401, Integer.MAX_VALUE})
            eq(false, index.contains(code), "unassigned key " + code);
        List<String> releases = new java.util.ArrayList<>();
        RemoteKeys.Press press = new RemoteKeys.Press(keys.get(0), 500, 300, releases::add);
        press.down(7, 100, 100, 100);
        eq(false, press.matches(8, 100), "another remote cannot finish this hold");
        eq(false, press.matches(7, 90), "stale up cannot finish a new hold");
        press.tick(600);
        press.repeat(9000);
        press.tick(10100);
        eq(List.of("long_press_start"), releases, "repeat extends a real hold");
        press.tick(19000);
        eq(List.of("long_press_start", "long_press_end"), releases, "abandoned hold stops once");
        eq(-1L, press.nextTimer(), "expiry never schedules a tap");
        eq(twoText, Json.stringify(RemoteKeys.toJson(keys)), "round trip");
        eq(twoText, Json.stringify(RemoteKeys.toJson(RemoteKeys.parse(js.apply(Json.stringify(RemoteKeys.toJson(keys)))))),
                "round trip twice");
        for (int code : new int[]{0, 3, 26, 219, 223, 224, 231}) {
            String bad = "[{\"id\":\"k\",\"name\":\"K\",\"key_code\":" + code + ",\"press\":\"hud\"}]";
            eq("keys[0].key_code", invalidField(() -> RemoteKeys.parse(js.apply(bad))), "reserved " + code);
        }
        eq("keys[0].key_code", invalidField(() -> RemoteKeys.parse(js.apply("[{\"id\":\"k\",\"name\":\"K\",\"key_code\":401,\"press\":\"hud\"}]"))), "above 400");
        eq("keys[0].press", invalidField(() -> RemoteKeys.parse(js.apply("[{\"id\":\"k\",\"name\":\"K\",\"key_code\":183}]"))), "all none");
        eq("keys[0].hold", invalidField(() -> RemoteKeys.parse(js.apply("[{\"id\":\"k\",\"name\":\"K\",\"key_code\":183,\"press\":\"hud\",\"hold\":\"launch\"}]"))), "unknown action");
        eq("keys[0].id", invalidField(() -> RemoteKeys.parse(js.apply("[{\"id\":\"Bad Id\",\"name\":\"K\",\"key_code\":183,\"press\":\"hud\"}]"))), "bad id");
        eq("keys[0].name", invalidField(() -> RemoteKeys.parse(js.apply("[{\"id\":\"k\",\"name\":\" \",\"key_code\":183,\"press\":\"hud\"}]"))), "blank name");
        eq("keys[0].colour", invalidField(() -> RemoteKeys.parse(js.apply("[{\"id\":\"k\",\"name\":\"K\",\"key_code\":183,\"press\":\"hud\",\"colour\":1}]"))), "unknown field");
        eq("keys", invalidField(() -> RemoteKeys.parse(js.apply("[{\"id\":\"a\",\"name\":\"A\",\"key_code\":183,\"press\":\"hud\"},"
                + "{\"id\":\"b\",\"name\":\"B\",\"key_code\":183,\"press\":\"event\"}]"))), "same key and device");
        check(RemoteKeys.parse(js.apply("[{\"id\":\"a\",\"name\":\"A\",\"key_code\":183,\"press\":\"hud\"},"
                + "{\"id\":\"b\",\"name\":\"B\",\"key_code\":183,\"device\":\"d1\",\"press\":\"event\"}]")).size() == 2, "same key, other device");
        StringBuilder many = new StringBuilder("[");
        for (int i = 0; i < 17; i++) many.append(i == 0 ? "" : ",").append("{\"id\":\"k").append(i).append("\",\"name\":\"K\",\"key_code\":").append(100 + i).append(",\"press\":\"hud\"}");
        eq("keys", invalidField(() -> RemoteKeys.parse(js.apply(many + "]"))), "17 keys");
        List<RemoteKeys.Mapping> hud = RemoteKeys.parse(js.apply("[{\"id\":\"red\",\"name\":\"Red\",\"key_code\":183,\"press\":\"hud\"}]"));
        eq(false, RemoteKeys.needsPro(hud), "one hud press is free");
        eq(false, RemoteKeys.needsPro(new ArrayList<>()), "no keys is free");
        eq(true, RemoteKeys.needsPro(RemoteKeys.parse(js.apply("[{\"id\":\"red\",\"name\":\"Red\",\"key_code\":183,\"press\":\"event\"}]"))), "event needs Pro");
        eq(true, RemoteKeys.needsPro(keys), "two keys need Pro");
        eq(true, RemoteKeys.needsPro(RemoteKeys.parse(js.apply("[{\"id\":\"red\",\"name\":\"Red\",\"key_code\":183,\"press\":\"hud\",\"hold\":\"monitor\"}]"))), "press and hold need Pro");
        List<RemoteKeys.Mapping> free = RemoteKeys.active(keys, false);
        eq(1, free.size(), "free keeps one mapping");
        eq("netflix|none|hud|none", free.get(0).id + "|" + free.get(0).press + "|" + free.get(0).hold + "|" + free.get(0).dbl, "free keeps the first hud or monitor action");
        eq(2, RemoteKeys.active(keys, true).size(), "Pro keeps all");
        eq(0, RemoteKeys.active(RemoteKeys.parse(js.apply("[{\"id\":\"red\",\"name\":\"Red\",\"key_code\":183,\"press\":\"event\"}]")), false).size(), "free runs no event");
        eq("red", RemoteKeys.match(keys, 183, "abc123").id, "device match");
        eq(null, RemoteKeys.match(keys, 183, "other"), "other device does not match");
        eq("netflix", RemoteKeys.match(keys, 191, "anything").id, "any-remote match");
        eq("netflix", RemoteKeys.newId("Netflix", new java.util.HashSet<>()), "id from name");
        eq("netflix_2", RemoteKeys.newId("Netflix", new java.util.HashSet<>(Arrays.asList("netflix"))), "id clash");
        eq("key", RemoteKeys.newId("!!", new java.util.HashSet<>()), "empty id");
        eq("big_red_button", RemoteKeys.newId("Big Red Button!", new java.util.HashSet<>()), "spaces and punctuation");
        for (int code : new int[]{4, 19, 20, 21, 22, 23, 66, 111, 160}) {
            eq(true, RemoteKeys.testNavigation(code), "keep test dialog usable");
            eq(true, RemoteKeys.learnable(code), "normal learning unaffected");
        }
        eq(false, RemoteKeys.testNavigation(183), "spare button can be tested");
        eq(false, RemoteKeys.testNavigation(164), "mute can be tested without triggering classic shortcut");
        String beforeTest = keys.get(1).id;
        String bound = RemoteKeys.testResult(keys, 183, "abc123", "Prog Red");
        for (String provider : List.of("Remote shortcut", "Herald Remote Keys")) {
            eq("Turn off Pause remote shortcuts to add or test a button.",
                    RemoteKeys.testStartError("shortcuts paused", provider), "paused Test again gives resume guidance");
            eq(provider + " is disconnected.", RemoteKeys.testStartError("shortcut off", provider),
                    "connection failure still names the provider");
            eq("Already waiting for another button.", RemoteKeys.testStartError("learning", provider),
                    "busy capture still explains the wait");
        }
        eq(true, bound.contains("183") && bound.contains(keys.get(1).name) && !bound.contains("abc123"), "test reports assignment without device");
        eq(true, RemoteKeys.testResult(keys, 183, "other", "Prog Red").contains("Add key"), "test respects device scope");
        eq(true, RemoteKeys.testResult(keys, 191, null, "Button 4").contains("unchanged"), "test recognizes any remote");
        eq(beforeTest, keys.get(1).id, "test does not edit mappings");
        eq("Button 4", RemoteKeys.keyName(191, "KEYCODE_BUTTON_4"), "key name");
        eq("Prog Red", RemoteKeys.keyName(183, "KEYCODE_PROG_RED"), "colour key name");
        eq("Key 999", RemoteKeys.keyName(999, "999"), "numeric name");
        eq("Key 5", RemoteKeys.keyName(5, null), "no name");

        RemoteKeys.KeyGesture g = new RemoteKeys.KeyGesture(false, false, 500, 300);
        eq(null, g.down(1000), "plain down");
        eq("single_press", g.up(1100), "plain press");
        g = new RemoteKeys.KeyGesture(false, true, 500, 300);
        eq(null, g.down(1000), "double-capable down");
        eq(null, g.up(1100), "single waits for a second press");
        eq(1400L, g.nextTimer(), "double window timer");
        eq(null, g.timer(1399), "early tick");
        eq("single_press", g.timer(1400), "single after the window");
        eq(null, g.down(2000), "first of two");
        eq(null, g.up(2080), "first up");
        eq(null, g.down(2200), "second press can still be canceled");
        eq("multi_press", g.up(2280), "second up inside the window");
        eq(-1L, g.nextTimer(), "no timer after a double");
        g = new RemoteKeys.KeyGesture(true, false, 500, 300);
        eq(null, g.down(1000), "hold down");
        eq(1500L, g.nextTimer(), "hold timer");
        eq("long_press_start", g.timer(1500), "hold starts");
        eq("long_press_end", g.up(2600), "hold ends");
        eq(null, g.down(3000), "short press with hold configured");
        eq("single_press", g.up(3100), "short press still a press");
        g = new RemoteKeys.KeyGesture(false, false, 500, 300);
        eq(null, g.down(1000), "long press without hold");
        eq(-1L, g.nextTimer(), "no hold timer");
        eq("single_press", g.up(2500), "long press counts as a press");
        List<String> emitted = new java.util.ArrayList<>();
        g = new RemoteKeys.KeyGesture(true, true, 500, 300);
        g.down(1000);
        g.release(1500, true, emitted::add);
        eq(List.of(), emitted, "a canceled overdue hold never starts");
        eq(-1L, g.nextTimer(), "canceled press clears the timer");
        g.down(2000);
        eq("long_press_start", g.timer(2500), "hold started");
        g.release(2600, true, emitted::add);
        eq(List.of("long_press_end"), emitted, "balance an announced hold on cancel");
        g.down(3000);
        g.release(3500, false, emitted::add);
        eq(List.of("long_press_end", "long_press_start", "long_press_end"), emitted, "exact hold deadline");
        eq(-1L, g.nextTimer(), "hold release clears double-tap timer");
        pass("remote keys: model, free rule, ids and gestures");

        // Review fixes (T02, T03): Free moves its one action between gestures; learn takes only codes a mapping may use.
        java.util.function.Function<String, java.util.Map<String, Object>> edit = id -> {
            java.util.Map<String, Object> key = new java.util.LinkedHashMap<>();
            key.put("id", id); key.put("name", "Red"); key.put("key_code", 183);
            key.put("press", "hud"); key.put("hold", "none"); key.put("double", "none");
            return key;
        };
        java.util.Map<String, Object> moved = edit.apply("red");
        RemoteKeys.pick(moved, "hold", "hud", false, hud);
        eq("none|hud|none", moved.get("press") + "|" + moved.get("hold") + "|" + moved.get("double"), "free hold pick moves the action");
        List<RemoteKeys.Mapping> movedList = RemoteKeys.parse(Arrays.asList(moved));
        eq(false, RemoteKeys.needsPro(movedList), "moved action stays free");
        RemoteKeys.pick(moved, "double", "monitor", false, movedList);
        eq("none|none|monitor", moved.get("press") + "|" + moved.get("hold") + "|" + moved.get("double"), "free double pick moves it again");
        java.util.Map<String, Object> cleared = edit.apply("red");
        RemoteKeys.pick(cleared, "press", "none", false, hud);
        eq("keys[0].press", invalidField(() -> RemoteKeys.parse(Arrays.asList(cleared))), "free none on the only action is still all none");
        java.util.Map<String, Object> both = edit.apply("red");
        RemoteKeys.pick(both, "hold", "monitor", true, hud);
        eq("hud|monitor|none", both.get("press") + "|" + both.get("hold") + "|" + both.get("double"), "Pro adds a second action");
        java.util.Map<String, Object> downgraded = edit.apply("netflix");
        RemoteKeys.pick(downgraded, "double", "hud", false, keys);
        eq("hud|none|hud", downgraded.get("press") + "|" + downgraded.get("hold") + "|" + downgraded.get("double"),
                "a list saved under Pro keeps its actions after a downgrade");
        for (int code : new int[]{0, 3, 26, 219, 223, 224, 231, 401, -1}) eq(false, RemoteKeys.learnable(code), "not learnable " + code);
        for (int code : new int[]{1, 183, 400}) eq(true, RemoteKeys.learnable(code), "learnable " + code);
        List<RemoteKeys.Mapping> boundOnly = RemoteKeys.parse(js.apply("[{\"id\":\"red\",\"name\":\"Red\",\"key_code\":183,\"device\":\"remote_a\",\"press\":\"hud\"}]"));
        eq(null, RemoteKeys.match(boundOnly, 183, "remote_b"), "a key bound to remote A leaves the button free on remote B");
        eq("red", RemoteKeys.match(boundOnly, 183, "remote_a").id, "remote A's button is taken");
        pass("remote keys: Free moves its one action between Press, Hold and Double press, and learn takes only codes 1..400 that are not reserved");
    }

    private static String invalidField(Runnable action) {
        try {
            action.run();
        } catch (RemoteKeys.Invalid e) {
            return e.field;
        }
        throw new AssertionError("expected RemoteKeys.Invalid");
    }

    private static void setupTests() {
        for (int mask = 0; mask < 8; mask++) {
            boolean id = (mask & 1) != 0, auth = (mask & 2) != 0, settings = (mask & 4) != 0;
            eq(mask != 0, Setup.resolveReceiving(null, id, auth, settings), "legacy install");
            for (boolean stored : new boolean[]{false, true})
                eq(stored, Setup.resolveReceiving(stored, id, auth, settings), "explicit choice");
        }
        pass("setup: an absent receiving flag is true when device_id, auth or settings exist (each alone) and false on a fresh install");
        eq(Setup.Target.PACKAGE_OVERLAY, Setup.overlayTarget(true, true, true), "package URI");
        eq(Setup.Target.OVERLAY, Setup.overlayTarget(false, true, true), "plain settings");
        eq(Setup.Target.APP_DETAILS, Setup.overlayTarget(false, false, true), "app details");
        eq(Setup.Target.ADB, Setup.overlayTarget(false, false, false), "no settings activity");
        pass("setup: overlay row falls back from the package URI to the plain action, to app details, to the ADB text");
        eq(Setup.Target.BATTERY, Setup.batteryTarget(true), "battery settings");
        eq(Setup.Target.ADB, Setup.batteryTarget(false), "battery fallback");
        pass("setup: battery row falls back to the ADB text when the settings screen does not resolve");
        check(Setup.isFireTv(true, "Other", "X"), "fire_tv feature");
        check(Setup.isFireTv(false, "Amazon", "AFTMM"), "Amazon AFT model");
        check(Setup.isFireTv(false, "amazon", "AFTKA"), "manufacturer case");
        check(!Setup.isFireTv(false, "Amazon", "KFTRWI"), "Fire tablet is not a TV");
        check(!Setup.isFireTv(false, "Google", "onn"), "Google TV");
        eq(Setup.Target.ADB, Setup.overlayTarget(true, false, false, true), "Fire TV skips App Details");
        eq(Setup.Target.PACKAGE_OVERLAY, Setup.overlayTarget(true, true, false, true), "Fire TV with a package overlay screen");
        eq(Setup.Target.ADB, Setup.batteryTarget(true, true), "Fire TV battery");
        eq("adb shell appops set co.tbrkr.herald SYSTEM_ALERT_WINDOW allow", Setup.OVERLAY_COMMAND, "overlay command");
        eq("adb shell dumpsys deviceidle whitelist +co.tbrkr.herald", Setup.BATTERY_COMMAND, "battery command");
        pass("setup: Fire TV detection skips dead-end App Details and uses ADB commands");
        Map<String, Object> access = Json.fields("usage_stats_supported", false, "notification_listener_supported", false);
        check(Setup.trackingStatus(access, false) == null && Setup.trackingStatus(access, true) == null,
                "no tracking controls on unsupported editions");
        access.put("usage_stats_supported", true);
        access.put("usage_stats_allowed", false);
        eq("Off", Setup.trackingStatus(access, false), "usage access off");
        access.put("usage_stats_allowed", true);
        eq("Allowed", Setup.trackingStatus(access, false), "usage access on");
        check(Setup.trackingStatus(access, true) == null, "playback still unsupported");
        access.put("notification_listener_supported", true);
        access.put("notification_listener_connected", false);
        eq("Check access", Setup.trackingStatus(access, true), "older TV reports connection only");
        access.put("notification_listener_allowed", false);
        eq("Off", Setup.trackingStatus(access, true), "notification access off");
        access.put("notification_listener_allowed", true);
        eq("Allowed · waiting", Setup.trackingStatus(access, true), "binding has not completed");
        access.put("notification_listener_connected", true);
        eq("Connected", Setup.trackingStatus(access, true), "ready to observe media sessions");
        pass("setup: optional current app and media status distinguish access from connection");
        for (String section : SettingsModel.SECTIONS) {
            eq(section.equals("Setup") || section.equals("Herald Pro") || section.equals("About"), Setup.available(section, false), section);
            check(Setup.available(section, true), section);
        }
        pass("setup: with receiving off only Setup, Herald Pro and About are available");
        eq("low memory · 00:00 · restarted by watchdog",
                Setup.lastStop(Json.fields("reason", "low memory", "at", 0, "restart", "watchdog"), java.time.ZoneOffset.UTC), "last stop");
        eq(null, Setup.lastStop(null, java.time.ZoneOffset.UTC), "no record");
        eq(null, Setup.lastStop(Json.fields("reason", "crash"), java.time.ZoneOffset.UTC), "incomplete record");
        pass("setup: last stop shows reason, time and restart cause");
        eq(7980, Setup.nextPort(7979, 0, p -> true), "next port");
        eq(7981, Setup.nextPort(7979, 7980, p -> true), "skip compat port");
        eq(7999, Setup.nextPort(7979, 0, p -> p == 7999), "last searched port");
        eq(0, Setup.nextPort(7979, 0, p -> p == 8000), "beyond the search window");
        eq(65531, Setup.nextPort(65530, 0, p -> true), "near the top");
        eq(0, Setup.nextPort(65535, 0, p -> true), "no port above 65535");
        eq("Port 7979 in use", Setup.portInUse(7979), "status text");
        pass("setup: a port conflict suggests the next free port within 20, skipping the compat port");
        for (boolean before : new boolean[]{false, true}) {
            eq(before, Setup.afterStart(before, true), "refused");
            check(Setup.afterStart(before, false), "accepted");
        }
        pass("setup: a refused start keeps the saved choice from before the request (Off stays Off, On stays On)");
        check(Setup.isNewerVersion("0.7.0", "0.8.0"), "minor bump is newer");
        check(Setup.isNewerVersion("0.7.9", "0.7.10"), "numeric patch 10 > 9");
        check(!Setup.isNewerVersion("0.8.0", "0.8.0"), "equal version not newer");
        check(!Setup.isNewerVersion("0.8.0", "0.7.9"), "older version not newer");
        check(!Setup.isNewerVersion("0.7.0", "bad"), "malformed latest rejected");
        try {
            ProClient.LatestRelease rel = ProClient.parseLatestRelease(Json.fields(
                    "version", "0.8.0",
                    "release_url", "https://github.com/iwinties/herald/releases/tag/v0.8.0",
                    "standard_apk_url", "https://github.com/iwinties/herald/releases/download/v0.8.0/herald-0.8.0.apk",
                    "remote_shortcut_apk_url", "https://github.com/iwinties/herald/releases/download/v0.8.0/herald-0.8.0-remote-shortcut.apk"
            ), "remote_shortcut");
            eq("0.8.0", rel.version, "latest release version parsed");
            check(rel.apkUrl.endsWith("-remote-shortcut.apk"), "remote_shortcut edition selects shortcut APK");
        } catch (IOException unexpected) {
            throw new AssertionError(unexpected);
        }
        boolean rejectedBadHost = false;
        try {
            ProClient.parseLatestRelease(Json.fields(
                    "version", "0.8.0",
                    "release_url", "https://evil.example/tag/v0.8.0",
                    "standard_apk_url", "https://evil.example/herald-0.8.0.apk"
            ), "standard");
        } catch (IOException expected) {
            rejectedBadHost = true;
        }
        check(rejectedBadHost, "non-GitHub release URLs rejected");
        pass("setup: semver comparator and latest-release parser validate GitHub release URLs");
        Map<String, Object> playReq = Json.parse(PlayVerify.requestBody("co.tbrkr.herald", "herald_pro", "tok-1234567890abcdef"));
        eq("co.tbrkr.herald", playReq.get("package_name"), "playVerify package_name");
        eq("herald_pro", playReq.get("product_id"), "playVerify product_id");
        eq("tok-1234567890abcdef", playReq.get("purchase_token"), "playVerify purchase_token");
        PlayVerify.Result okPlay = PlayVerify.fromResponse(Json.fields("ok", true, "token", "HRLD1.a.b", "id", "gp_0123"));
        eq(PlayVerify.Outcome.ACTIVATED, okPlay.outcome, "playVerify activated");
        eq("HRLD1.a.b", okPlay.token, "playVerify token");
        eq("gp_0123", okPlay.id, "playVerify id");
        eq(PlayVerify.Outcome.RETRY, PlayVerify.fromResponse(Json.fields("ok", false, "token", "HRLD1.a.b", "id", "gp_0123")).outcome, "playVerify ok false");
        eq(PlayVerify.Outcome.RETRY, PlayVerify.fromResponse(Json.fields("ok", true, "id", "gp_0123")).outcome, "playVerify missing token");
        eq(PlayVerify.Outcome.RETRY, PlayVerify.fromResponse(Json.fields("ok", true, "token", "BAD.a.b", "id", "gp_0123")).outcome, "playVerify bad token prefix");
        eq(PlayVerify.Outcome.RETRY, PlayVerify.fromResponse(Json.fields("ok", true, "token", "HRLD1.a.b", "id", "po_0123")).outcome, "playVerify bad id prefix");
        eq(PlayVerify.Outcome.PENDING, PlayVerify.fromStatus(409).outcome, "playVerify 409");
        eq(PlayVerify.Outcome.REFUNDED, PlayVerify.fromStatus(410).outcome, "playVerify 410");
        eq(PlayVerify.Outcome.UNKNOWN, PlayVerify.fromStatus(400).outcome, "playVerify 400");
        eq(PlayVerify.Outcome.RETRY, PlayVerify.fromStatus(502).outcome, "playVerify 502");
        eq(PlayVerify.Outcome.RETRY, PlayVerify.fromStatus(0).outcome, "playVerify 0");
        eq("Can't reach herald.tbrkr.co. Herald will retry. Select Restore purchase to try now.",
                PlayVerify.message(PlayVerify.Outcome.RETRY), "playVerify retry message");
        pass("play verify: requestBody, response validation, HTTP status mapping and messages");
    }

    static void cameraPerfTests() {
        long[] ms = {100};
        java.util.List<String> lines = new java.util.ArrayList<>();
        CameraPerf.Window window = new CameraPerf.Window(() -> ms[0], lines::add);
        ++ms[0]; window.attach(); window.attach();
        CameraPerf.Tile tile = new CameraPerf.Tile(window, 2, 1, 9, "broker", "wall");
        ms[0] += 200;
        CameraPerf perf = tile.start();
        String raw = "PRIVATE_SENTINEL_random_binding";
        perf.bind(raw, 33);
        perf.stage(raw);
        perf.stage("answer"); perf.stage("answer");
        perf.sample(Json.fields("packets", 1, "decoded", null));
        perf.sample(Json.fields("packets", 1));
        ms[0] += 1000;
        perf.sample(Json.fields("url", raw)); perf.sample(Json.fields("shown", raw));
        perf.sample(Json.fields("shown", null));
        perf.close(); perf.close(); perf.stage("packet"); perf.sample(Json.fields("bytes", 14));
        eq(10, lines.size(), "two window records, four startup stages, answer, two intervals, one terminal");
        check(lines.stream().noneMatch(line -> line.contains(raw) || line.length() > 1024), "no raw strings");
        java.util.Map<String,Object> answer = Json.parse(lines.get(6));
        eq("eea015a7e26a67b9", answer.get("join"), "raw-token hash shared with HA");
        eq(33, ((Number)answer.get("broker_attempt")).intValue(), "actual session attempt");
        check(!perf.hasFirst(), "answer alone is not presentation");
        tile.retry(); ms[0] += 5000;
        CameraPerf retry = tile.start(); retry.stage("first_release"); retry.close();
        check(retry.hasFirst() && lines.get(13).contains("\"retry_wait_ms\":5000"), "new attempt and actual wait");
        pass("camera performance stages, privacy, interval bounds, joins, retries and closure");
    }

    /** A click-through card keeps a solid opacity while other windows are elsewhere on the screen. */
    static void passiveOverlays() {
        float max = .80f;
        int[] general = {58, 32, 672, 212}, alarm = {538, 420, 1382, 660}, laundry = {58, 228, 672, 408};
        List<int[]> apart = List.of(general, alarm, laundry);
        for (int i = 0; i < 3; i++) eq(1, PassiveOverlay.layers(apart, i), "cards side by side never add up");
        eq(1, PassiveOverlay.layers(List.of(new int[]{0, 0, 10, 10}, new int[]{10, 0, 20, 10}), 0), "shared edge");
        int[] leaving = {58, -148, 672, 212};
        List<int[]> replaced = List.of(general, alarm, laundry, leaving);
        eq(2, PassiveOverlay.layers(replaced, 0), "a leaving card crosses its replacement");
        eq(2, PassiveOverlay.layers(replaced, 3), "and shares the limit");
        eq(1, PassiveOverlay.layers(replaced, 1), "the alarm keeps its opacity");
        eq(1, PassiveOverlay.layers(replaced, 2), "so does the next card in the stack");
        // Two windows that each meet a third one, but not each other.
        List<int[]> chain = List.of(new int[]{0, 0, 10, 10}, new int[]{8, 0, 20, 10}, new int[]{18, 0, 30, 10});
        eq(2, PassiveOverlay.layers(chain, 1), "counted per pixel, not per neighbor");
        // The deepest pixel starts at one window's left edge and another's top edge.
        List<int[]> corner = List.of(new int[]{0, 0, 30, 30}, new int[]{20, -5, 40, 25}, new int[]{-5, 20, 25, 40});
        for (int i = 0; i < 3; i++) eq(3, PassiveOverlay.layers(corner, i), "three windows over one pixel");

        // The reported case: the Alarm Look (15% backdrop and a screen edge glow), General and a chip.
        Map<String, Object> look = Look.builtin("alert").style;
        double backdrop = (int) look.get("backdrop_opacity") / 100d;
        eq("0.15 frame", backdrop + " " + look.get("edge_glow"), "the Alarm Look");
        int[][] strips = PassiveOverlay.glowStrips(PassiveOverlay.glowDepths("frame", 1920, 1080, apart), 1920, 1080);
        for (int i = 0; i < 3; i++) {
            for (int[] strip : strips) check(!PassiveOverlay.overlap(strip, apart.get(i)), "card clear of the glow");
            float card = PassiveOverlay.alpha(max, backdrop, PassiveOverlay.layers(apart, i));
            check(card >= .75f && card <= max, "solid card, got " + card);
            check(PassiveOverlay.combined(backdrop, card) <= max, "touches still pass");
        }
        double glow = .35;
        check(PassiveOverlay.alpha(max, PassiveOverlay.combined(backdrop, glow), 3) < .29f, "what the old sum gave");
        float row = PassiveOverlay.alpha(max, PassiveOverlay.combined(backdrop, glow), 1);
        check(row > .63f && PassiveOverlay.combined(backdrop, glow, row) <= max, "a row across the glow, got " + row);

        for (float limit : new float[]{.80f, .5f, .3f}) {
            eq(limit, PassiveOverlay.alpha(limit, 0, 1), "nothing underneath: exactly the limit, so nothing is clamped");
            eq(limit, PassiveOverlay.alpha(limit, 0, 2), "no dip while a card is replaced");
            for (int percent = 1; percent <= 100; percent++) for (int layers = 1; layers <= 6; layers++) {
                double base = percent / 100d;
                float one = PassiveOverlay.alpha(limit, base, layers);
                check(one >= 0 && one <= limit, "window within the limit");
                double[] all = new double[layers + 1];
                Arrays.fill(all, one);
                all[0] = base;
                if (base < limit) check(PassiveOverlay.combined(all) <= limit, layers + " layers over " + base + " stay under " + limit);
                else check(one < .0001f, "nothing left to share over " + base);
            }
        }
        pass("click-through windows: opacity counts only windows that share a pixel and never passes the touch limit");
    }

    /** The screen edge glow is four thin strips that leave the middle of the TV open. */
    static void edgeGlowStrips() {
        List<int[]> none = List.of();
        for (int[] screen : new int[][]{{1920, 1080}, {3840, 2160}, {1280, 720}, {960, 540}}) {
            int w = screen[0], h = screen[1];
            for (String mode : List.of("top", "edges", "frame")) {
                int[] depths = PassiveOverlay.glowDepths(mode, w, h, none);
                int[][] strips = PassiveOverlay.glowStrips(depths, w, h);
                boolean[] wanted = {!mode.equals("top"), !mode.equals("edges"), !mode.equals("top"), mode.equals("frame")};
                int[] open = {Math.round(.06f * h), Math.round(.06f * h), w - Math.round(.06f * h), h - Math.round(.06f * h)};
                for (int i = 0; i < 4; i++) {
                    eq(wanted[i], strips[i] != null, mode + " side " + i);
                    if (strips[i] == null) continue;
                    int[] s = strips[i];
                    check(s[0] >= 0 && s[1] >= 0 && s[2] <= w && s[3] <= h && s[0] < s[2] && s[1] < s[3], "on the screen");
                    int thin = Math.min(s[2] - s[0], s[3] - s[1]);
                    check(thin >= .05f * h && thin <= .06f * h, "about 5.5% deep, got " + thin);
                    check(!PassiveOverlay.overlap(s, open), "nothing over the middle");
                    for (int j = 0; j < i; j++) check(strips[j] == null || !PassiveOverlay.overlap(s, strips[j]), "strips never overlap");
                }
            }
            eq("[0, 0, 0, 0]", Arrays.toString(PassiveOverlay.glowDepths("none", w, h, none)), "no glow");
        }
        // A card at its normal 3% margin: the glow gets thinner beside it. One at the very edge shares its opacity.
        int[] size = {614, 180};
        for (int margin : new int[]{0, 1, 2, 3, 5, 10}) {
            int[][] at = new int[1][2];
            CardFrame.place("top_left", 1920, 1080, new int[][]{size}, new boolean[]{false}, 16, new int[][]{{32, 20, 32, 32}},
                    at, new int[]{margin});
            int[] face = {at[0][0], at[0][1], at[0][0] + size[0], at[0][1] + size[1]};
            int[] depths = PassiveOverlay.glowDepths("frame", 1920, 1080, List.of(face));
            boolean meets = false;
            for (int[] strip : PassiveOverlay.glowStrips(depths, 1920, 1080)) {
                check(strip != null, "every side keeps its glow");
                meets |= PassiveOverlay.overlap(strip, face);
            }
            eq(margin < 2, meets, "margin " + margin);
            if (margin == 3) eq("[58, 32, 59, 59]", Arrays.toString(depths), "only the two near sides get thinner");
        }
        check(PassiveOverlay.combined(.60, .35) <= .80, "the strongest backdrop and the glow still let touches through");
        pass("screen edge glow: separate strips, an open middle, and room for cards at their normal margin");
    }

    static void runTests() throws Exception {
        for (String edition : Arrays.asList("standard", "remote_shortcut", "play")) {
            for (boolean remoteKeys : new boolean[]{false, true}) {
                // PLAN-20261215-remote-keys-addon T03: the Herald Remote Keys add-on brings the Red key to any edition.
                SettingsModel.DemoRoom room = new SettingsModel.DemoRoom(edition, remoteKeys);
                eq(remoteKeys || "remote_shortcut".equals(edition), room.usesKeys(),
                        "demo " + edition + " remote keys " + remoteKeys);
                room.press(3);
                eq(10, room.brightness(), "sample scene");
                check(room.movieOn() && !room.fanOn(), "sample movie without fan");
                room.press(2);
                check(room.fanOn(), "sample fan");
                room.press(1);
                eq(true, room.atDriveway(), "sample motion");
                eq(75, new SettingsModel.DemoRoom(edition, remoteKeys).brightness(), "fresh demo");
            }
        }
        eq(12, SettingsModel.PRO_SHOWCASE.size(), "pro showcase count");
        Settings showcaseSettings = new Settings("Herald", null, null, null);
        List<String> expectedShowcaseIds = Arrays.asList(
                "aperture", "aurora-glass", "index", "porcelain", "stereo", "satsuma", "whisper", "departures", "glass-orchid", "louver", "canopy", "extra-life");
        for (int i = 0; i < SettingsModel.PRO_SHOWCASE.size(); i++) {
            SettingsModel.ProShowcaseItem item = SettingsModel.PRO_SHOWCASE.get(i);
            eq(expectedShowcaseIds.get(i), item.lookId, "pro showcase order " + i);
            Look builtin = Look.builtin(item.lookId);
            check(builtin != null, "pro showcase look resolves: " + item.lookId);
            check(!Entitlements.FREE_LOOKS.contains(item.lookId), "pro showcase look is not free: " + item.lookId);
            check(Entitlements.isProBuiltinLook(item.lookId), "pro showcase look is builtin Pro: " + item.lookId);
            eq(builtin.name, item.lookName, "pro showcase lookName matches builtin: " + item.lookId);
            check(item.highlight != null && !item.highlight.trim().isEmpty(), "pro showcase highlight: " + item.lookId);
            check(item.category != null && !item.category.trim().isEmpty(), "pro showcase category: " + item.lookId);
            check(item.title != null && !item.title.trim().isEmpty(), "pro showcase title: " + item.lookId);
            check(item.message != null && !item.message.trim().isEmpty(), "pro showcase message: " + item.lookId);
            check(item.buttons != null && item.buttons.size() == 2,
                    "pro showcase buttons count: " + item.lookId);
            check(item.localized(new String[0]) == item, "English showcase fallback");
            String[] translated = new String[3 + item.buttons.size()];
            Arrays.fill(translated, "Beispiel");
            SettingsModel.ProShowcaseItem sample = item.localized(translated);
            eq("Beispiel", sample.title, "localized title");
            eq(item.lookName, sample.lookName, "preserve Look name");
            List<Map<String, Object>> specButtons = new ArrayList<>();
            for (int b = 0; b < item.buttons.size(); b++) {
                String label = item.buttons.get(b);
                check(label != null && !label.trim().isEmpty() && label.length() <= 24,
                        "pro showcase button label: " + item.lookId + "#" + b);
                eq("Dismiss".equals(label) ? "dismiss" : "event", sample.buttonAction(b), "localized action");
                specButtons.add(Json.fields("id", "showcase_" + b, "label", label, "action", item.buttonAction(b)));
            }
            CardSpec spec = new CardSpec(Json.fields(
                    "category", item.category,
                    "look", item.lookId,
                    "title", item.title,
                    "message", item.message,
                    "buttons", specButtons), showcaseSettings);
            eq(builtin.style.getOrDefault("background_effect", "none"), spec.style.fields.get("background_effect"),
                    "pro showcase renders full animated effect: " + item.lookId);
        }
        for (int i = 0; i < expectedShowcaseIds.size(); i++) {
            String id = expectedShowcaseIds.get(i);
            eq(id, SettingsModel.proShowcaseAt(i - 12).lookId, "wrap backward");
            eq(id, SettingsModel.proShowcaseAt(i + 12).lookId, "wrap forward");
            eq(i, SettingsModel.proShowcaseIndexForReason("Herald Pro required for the " + id + " look (" +
                    Entitlements.PRO_BASE_URL + ")"), "matches Look ID");
            eq(i, SettingsModel.proShowcaseIndexForReason(Look.builtin(id).name + " is a Herald Pro Look"), "matches Look name");
        }
        eq(0, SettingsModel.proShowcaseIndexForReason(null), "proShowcaseIndexForReason null");
        eq(0, SettingsModel.proShowcaseIndexForReason(""), "proShowcaseIndexForReason empty");
        eq(0, SettingsModel.proShowcaseIndexForReason("Herald Pro required for the terminal look"),
                "proShowcaseIndexForReason non-showcase look defaults to 0");
        eq(0, SettingsModel.proShowcaseIndexForReason("Herald Pro required for advanced visual effects"),
                "proShowcaseIndexForReason generic feature defaults to 0");
        tvControl();
        firstSetMotifs();
        lookMotionAndFocusFidelity();
        fourReceiverVisualParity();
        audioViewingParityTests();
        photoExpandParityTests();
        mediaHeaders();
        animatedGifInspection();
        focusRingStyle();
        cameraPerfTests();
        tlsTests();
        busyInfo();
        cameraTls();
        setupTests();
        shortcutStatus();
        shortcutHandover();
        shortcutIntents();
        remoteBridgeContract();
        shortcutToggleHud();
        co.tbrkr.herald.remote.BridgeContractImportTest.run();
        volumeRepeat();
        passedOnBack();
        remoteKeys();
        shortcutSwap();
        passiveOverlays();
        edgeGlowStrips();
        httpNoBody();
        pass("http reads a request with no body");
        httpBodyInPieces();
        pass("http reads a body that arrives in pieces");
        httpHeadLimit();
        pass("http rejects a header block over 8192 bytes");
        httpBadRequestLine();
        pass("http rejects a malformed request line");
        httpBadContentLength();
        pass("http rejects a bad content length");
        httpWrite();
        pass("http writes the response bytes exactly");
        jsonReads();
        pass("json reads strings with escapes, numbers and booleans");
        File root = Files.createTempDirectory("herald-test").toFile();
        try {
            storeKeys(new File(root, "keys"));
            pass("store accepts good keys and rejects bad ones");
            storePutSize(new File(root, "put"));
            pass("store put then size");
            storeReplace(new File(root, "replace"));
            pass("store put leaves no temporary file and replaces a clip");
            storePrune(new File(root, "prune"));
            pass("store prunes the oldest clips beyond the cap");
            storeTouch(new File(root, "touch"));
            pass("store touch keeps a played clip");
        } finally {
            deleteTree(root);
        }
        short[] chime = Chime.pcm(22050);
        chimeLength(chime);
        pass("chime has the documented length");
        chimePeak(chime);
        pass("chime peaks at a quarter of full scale and starts at zero");
        chimeEnd(chime);
        pass("chime ends near silence");
        jsonNested();
        pass("json reads nested objects and arrays up to depth 16");
        jsonBroken();
        pass("json rejects depth 17, trailing text and broken input");
        jsonRoundTrip();
        pass("json writes maps and lists that read back equal");
        apiInfo();
        pass("api answers info without a token");
        apiUnauthorized();
        pass("api answers 401 without or with an unknown token");
        apiOversize();
        pass("api answers 413 from Content-Length before reading the body or the token");
        apiRoutes();
        pass("api answers 404 and 405");
        apiHeaders();
        pass("api keeps one authorization header and refuses a duplicate");
        CompanionTest.run();
        AwayTest.run();
        TourTest.run();
        allowanceCases();
        CameraDiscoveryTest.run();
        AncsProtocolTest.run();
        authStart();
        pass("auth pairing start shows a code and refuses a second pairing");
        authStartErrors();
        pass("auth pairing start answers 403 when disabled, 409 when the screen is off and 409 at 16 clients");
        authTvPairWithoutOverlay();
        authIssue();
        pass("auth pairing finish issues a token that authorizes and stores only its hash");
        authLockout();
        pass("auth five wrong codes cancel the pairing and lock start for 60 s");
        authExpired();
        pass("auth an expired pairing answers 410");
        authRevoke();
        pass("auth delete self revokes the token");
        authLastUsed();
        pass("auth last_used is exact in memory and saved in the background at most once an hour");
        authStoreBroken();
        pass("auth a broken store refuses pairing and removal but not a request");
        authName();
        pass("auth finish refuses a client name other than the one shown");
        authCapacity();
        pass("auth the 16-client limit holds at issuance on both pairing paths");
        authTv();
        pass("auth a TV-started pairing is refused while a code is active or the lockout runs");
        authRace();
        pass("auth two simultaneous finishes issue at most one token");
        authRestart();
        pass("auth an active code does not survive a restart");
        remotePairing();
        testDiagnostics();
        eventsPoll();
        pass("events long-poll returns newer events at once and waits otherwise");
        eventsGap();
        pass("events report a gap when after is older than the buffer");
        eventsWaiters();
        pass("events refuse a fifth waiter with 429");
        eventsReset();
        pass("events answer reset when after is beyond the latest seq");
        eventsTime();
        pass("events stamp time in epoch milliseconds");
        eventsListener();
        pass("events tell one listener after every add, and MQTT reads what it missed once and in order");
        statusFields();
        tileFields();
        tileMedia();
        remoteKeysApi();
        pass("status lists every documented field");
        settingsDefaults();
        check(Mdi.known("mdi:garage-open") && Mdi.known("mdi:doorbell-video"), "bundled names");
        check(!Mdi.known("mdi:unknown-herald-example") && !Mdi.known("mdi:../door"), "unknown icon");
        check(Mdi.glyph("mdi:garage-open").codePointCount(0, Mdi.glyph("mdi:garage-open").length()) == 1, "MDI glyph");
        pass("settings defaults hold the eight built-in categories with the documented styles");
        settingsPrecedence();
        pass("settings precedence is request over category over built-in");
        settingsMerge();
        pass("settings merge objects by key and replace the category list, restoring missing built-ins");
        settingsBounds();
        pass("settings reject each out-of-bound field with its dotted path");
        settingsStyle();
        pass("settings accept background colors, xlarge text and opacity from 0 to 100 in steps of 5");
        settingsRevision();
        pass("settings revision increments on every change and not on a no-op");
        settingsPassword();
        pass("settings hide the mqtt password, report password_set and keep it when a PUT leaves it empty");
        categoryRoutes();
        pass("categories create, restyle, delete custom and refuse deleting a built-in with 409");
        categoryLimit();
        pass("categories cap at 32");
        settingsRoundTrip();
        pass("settings round-trip through json unchanged");
        cidr();
        pass("cidr parses IPv4 and IPv6 addresses and ranges and rejects /33 and /129");
        cardFields();
        pass("cards validate fields in the documented order");
        cardText();
        pass("cards cut title 120 and message 1000 surrogate-safe");
        cardCategory();
        pass("cards unknown category falls back to general");
        cardUpdate();
        pass("cards same id updates in place and restarts the timer");
        cardStack();
        pass("cards replace, queue and stack per category");
        cardCap();
        pass("cards cap visible at max_visible, ending the lowest-priority oldest");
        cardCriticalCap();
        pass("cards all-critical overflow queues the new critical card first");
        cardQueueBound();
        pass("cards queue at most 32 and wait at most 16, then answer 429");
        cardCritical();
        pass("cards critical ignores show_here, over_playback and night hide");
        cardNight();
        pass("cards night dim lowers opacity and steps size and text down; hide skips");
        cardScreen();
        pass("cards screen off skips timed cards and keeps until-cleared cards waiting");
        cardSticky();
        pass("cards until-cleared cards end at sticky_cap with reason capped");
        cardClear();
        pass("cards clear by id, by category and all, idempotent");
        cardHistory();
        pass("cards ended cards are kept 600 s and at most 64");
        cardLatency();
        pass("cards card.shown carries ms since acceptance");
        chipFields();
        chipFocusLayout();
        chipActions();
        pass("chips validate (empty text needs an icon), cap at 12, expire, delete expired, and order high priority first");
        chipArrows();
        pass("chips: a second pair of arrows acts only while a Pro tile is held, and steps, hints and closed covers stay put");
        chipChanges();
        pass("chips: every writer tells the screen once, after the change is stored, and never for a row that stays the same");
        chipRedraws();
        pass("chips: a change after a quiet moment is drawn at once, a lasting stream with the tick, and always with the last value");
        chipRedrawLocks();
        pass("chips: writers that hold the board locks and a drawing main thread never wait for each other");
        chipBulk();
        pass("chips delete only explicitly and the whole set is replaced with PUT /v1/chips");
        imageCache();
        pass("images validate keys and cap at 64 by last use");
        imageSample();
        pass("images decode within 1920 px and 2073600 pixels");
        imageRoutes();
        pass("images answer PUT and GET with the documented shapes and errors");
        videoFields();
        pass("video accepts rtsp, rtsps, http and https, refuses other schemes, and bounds timeout 3-60");
        webrtcFields();
        rtspsFields();
        cameraReliability071();
        pass("video accepts exactly one of url, whep, webrtc, mjpeg or snapshot with bounded fields and v0.7.1 camera helpers");
        webrtcSessions();
        pass("webrtc tokens are keyed per client, signaling follows the current attempt, and tokens retire once nothing holds or plays them");
        eventOwners();
        pass("owned events reach only their client, never MQTT");
        buttonFields();
        pass("buttons accept at most 6 with ids, labels at most 24 and the three actions");
        buttonDefault();
        focusWhileShown();
        pass("buttons default to the event action");
        buttonIcons();
        buttonConfirmations();
        sharedReplies();
        pass("buttons accept an icon and may then omit the label");
        cardCorners();
        buttonGrid();
        pass("button rows keep horizontal focus, project vertically, and preserve both RTL edges");
        monitorButtons();
        pass("monitors take caller buttons, report their mode, and keep focus when re-posted");
        cornersRetriesAndChipMotion();
        pass("a monitor keeps its corner, failed feeds retry on a schedule, and chips move by their transitions");
        fontNames();
        pass("fonts: built-ins, system families and Google Fonts by name, with weights, for clocks, looks, cards and chips");
        check(!FontNames.needsSyntheticWeight(true, 700), "exact weight 700 skips synthetic weighting");
        check(!FontNames.needsSyntheticWeight(true, 400), "exact weight 400 skips synthetic weighting");
        check(!FontNames.needsSyntheticWeight(false, 400), "fallback weight 400 skips synthetic weighting");
        check(FontNames.needsSyntheticWeight(false, 700), "fallback weight 700 applies synthetic weighting");
        check(FontNames.needsSyntheticWeight(false, 300), "fallback weight 300 applies synthetic weighting");
        pass("fonts: exact-weight Google Font files skip synthetic weighting; weight-400 fallback applies it");
        buttonFocus();
        pass("focus goes to the newest buttoned card only, and never with focus never");
        buttonEvent();
        pass("button event ends the card with reason button and keeps it for GET");
        buttonExpand();
        pass("expand restarts the timer at max(remaining, 60 s); back then ends it as dismissed");
        cameraAttemptReplacements();
        videoTimeout();
        pass("video without a first frame by timeout releases the player, reports failed and keeps the card");
        videoEnded();
        pass("video error after the first frame shows Live view ended and keeps the card");
        playbackFailures();
        rtspSetup();
        mediaFallback();
        pass("a failed feed names its reason: host, connection, timeout, login, missing stream, format, decoder, WebRTC");
        stallWatch();
        pass("video: no new frame for 4 s reports a stall, new frames clear it, 30 s ends it");
        newestFrame();
        pass("MJPEG hand-over: one waiting frame, held back while a picture paints, drained before a reconnect");
        videoLate();
        colorAlpha();
        colorAlphaDraw();
        videoSetupStatus();
        pass("video callbacks from a released player are ignored");
        videoSound();
        pass("video sound follows the category video_sound unless the request sets muted");
        for (String name : new String[]{"OMX.google.h264.decoder", "c2.android.avc.decoder", "c2.google.av1.decoder",
                "OMX.vendor.sw.avc", "x.software.y"})
            check(MediaState.softwareDecoder(name, false), name);
        check(MediaState.softwareDecoder("OMX.MTK.VIDEO.DECODER.AVC", true), "flagged software");
        check(MediaState.softwareDecoder(null, true), "flag without a name");
        check(!MediaState.softwareDecoder("OMX.MTK.VIDEO.DECODER.AVC", false), "vendor hardware");
        check(!MediaState.softwareDecoder("c2.amlogic.avc.decoder", false), "amlogic hardware");
        check(!MediaState.softwareDecoder(null, false), "no name, no flag");
        pass("video software decoders match by flag or by OMX.google/c2.android/c2.google/.sw./.software. name");
        buttonBack();
        pass("back counts one dismissal per press across both paths");
        buttonPaused();
        pass("focus while playing false keeps a buttoned card unfocusable until the sound stops");
        announceSource();
        pass("announce needs exactly one source");
        announceOrder();
        pass("announce validates in the documented order");
        announceVolume();
        pass("announce volume defaults by output and clamps 0-100");
        announceNight();
        pass("announce night rule refuses the speaker with 409 quiet hours unless urgent or always");
        announceErrors();
        pass("announce passes on 404, 409, 429, 503 and 500 from the backend");
        announceText();
        pass("announce text trims and cuts to 500");
        announceAudio();
        pass("announce audio decodes base64 with whitespace up to 2097152 bytes and answers 413 beyond");
        announceCard();
        pass("announce card shows at play start and lasts at least audio length plus 3 s");
        announceDuck();
        pass("announce asks for ducking focus only when duck is true");
        announceRepeat();
        pass("announce request_id repeats within 600 s return the original job without playing");
        announceRace();
        pass("announce request ids are reserved atomically so two simultaneous duplicates play once");
        announceCapacity();
        pass("announce request ids survive a restart and a full table of 256 unexpired ids answers 429");
        announceLast();
        pass("announce last_audio reports the TV Speaker states");
        announceSound();
        pass("announce speak-and-show ignores the nested card's sound");
        announceChime();
        pass("announce chime defaults to the audio.chime setting");
        announceLifetime();
        pass("announce an until-cleared or unknown-length speak-and-show card follows its own duration");
        announcePrecedence();
        pass("announce a known request_id is answered before the output, cache, engine, capacity and table checks");
        announceRecovery();
        pass("announce at start-up a queued record is released and a playing one becomes interrupted and is never replayed");
        announceStore();
        pass("announce a request_id storage failure admits no work");
        announceClips();
        pass("clips keep the 1.1 key rule, size and cap");
        announceStop();
        pass("stop ends the current job, its card and the queue");
        soundTransitions();
        pass("sound turns on after 2 true samples and off after 3 false");
        soundOwnJob();
        pass("sound ignores samples during own playback and 1 s after");
        soundQuietSeconds();
        pass("sound quiet seconds count from the last true sample");
        soundPlayers();
        pass("sound tracks audible players as a set and starts the grace period when the last one stops, in either order");
        mqttTests();
        ntfyTests();
        compatTests();
        compatSenderTests();
        guideTests();
        int frames = chime.length;
        eq(1270L, AudioTiming.remainingMs(5000, frames, 22050, 200, 5000), "whole chime and pause");
        eq(150L, AudioTiming.remainingMs(5000, frames, 22050, 200, 6120), "account for elapsed setup and release");
        eq(0L, AudioTiming.remainingMs(5000, frames, 22050, 200, 6270), "voice due");
        eq(0L, AudioTiming.remainingMs(5000, frames, 22050, 200, 6300), "no negative wait");
        pass("audio voice starts the chime length plus PAUSE_MS after the chime starts");
        check(!AudioTiming.supportsOutputRouting(26), "API 26 skips explicit output routing");
        check(!AudioTiming.supportsOutputRouting(27), "API 27 skips explicit output routing");
        check(AudioTiming.supportsOutputRouting(28), "API 28 supports explicit output routing");
        check(AudioTiming.supportsOutputRouting(36), "API 36 supports explicit output routing");
        pass("audio: explicit output routing needs Android 9+ so chime and speech never split on Android 8");
        Settings settings = new Fake().settings;
        Map<String,Object> video = Json.fields("url", "rtsp://example.invalid/live");
        Map<String,Object> card = Json.fields("video", video);
        eq(true, new CardSpec(card, settings).video.get("tcp"), "default RTP over TCP");
        video.put("tcp", false);
        eq(false, new CardSpec(card, settings).video.get("tcp"), "explicit UDP first");
        pass("video tcp defaults to true and an explicit false is kept");
        motionGeometry();
        builtinLooks();
        pass("looks: the nine built-in looks resolve with the documented values");
        lookPrecedence();
        pass("looks: precedence is base, category look, category overrides, request look, request style, top-level icon");
        lookLifecycle();
        pass("looks: custom looks are saved, replaced at capacity, listed, used and deleted, with categories and the chip look falling back to glass");
        lookErrors();
        pass("looks: built-in looks are read-only and bad look writes, a missing style and unknown looks are refused with the documented errors");
        typography();
        surfaceDetails();
        lightAndButtons();
        visualFields();
        pass("styles: the new visual fields and size full validate");
        iconValues();
        pass("icons: built-in names, emoji and image icons validate on cards and chips");
        schemaLoad();
        pass("settings: nothing stored or a stored document without schema 2 gives the defaults at revision 0 with no write or event, and MQTT starts from the accepted settings");
        schemaPut();
        pass("settings: PUT accepts schema 2 or none atomically, refuses other schemas and dangling look references, never repairs a replaced look list, and keeps the compat category rule");
        mixReset();
        pass("categories: effective styles follow the Mix decision, stored overrides start empty, every built-in category is silent, and reset clears every override");
        chipLooks();
        pass("chips: look and position validate on requests, stale stored looks draw with the display look, and they survive a restart");
        for (int code = -1; code <= 350; code++) {
            boolean belongs = java.util.Arrays.asList(4, 19, 20, 21, 22, 23, 66, 160).contains(code);
            eq(belongs, KeyPolicy.isCardKey(code), "key " + code);
        }
        pass("keys: only D-pad, OK, enter, numeric enter and BACK belong to a focused card");
        java.util.function.IntPredicate unlisted = m -> { throw new AssertionError("system actions consulted for mode " + m); };
        eq(true, KeyPolicy.shortcutSupported(2, 26, unlisted), "Hold Back on Android 8");
        eq(true, KeyPolicy.shortcutSupported(2, 29, unlisted), "Hold Back on Android 10");
        eq(true, KeyPolicy.shortcutSupported(0, 26, unlisted), "Off");
        eq(true, KeyPolicy.shortcutSupported(1, 26, unlisted), "Mute");
        eq(false, KeyPolicy.shortcutSupported(3, 29, unlisted), "Hold OK on Android 10");
        eq(false, KeyPolicy.shortcutSupported(3, 32, unlisted), "Hold OK on Android 12L");
        eq(false, KeyPolicy.shortcutSupported(4, 36, unlisted), "unknown mode");
        eq(true, KeyPolicy.shortcutSupported(2, 30, m -> true), "Hold Back listed on Android 11");
        eq(false, KeyPolicy.shortcutSupported(2, 30, m -> false), "Hold Back withheld on Android 11");
        eq(true, KeyPolicy.shortcutSupported(3, 33, m -> true), "Hold OK listed on Android 13");
        eq(false, KeyPolicy.shortcutSupported(3, 33, m -> false), "Hold OK withheld on Android 13");
        pass("remote shortcut: Hold Back on Android 8+, listed on 11+; Hold OK only on 13+ when listed");
        eq("HH:mm", ChipLayout.clockPattern("24h", false, "h:mm a", "HH:mm"), "24h ignores 12h system");
        eq("HH:mm", ChipLayout.clockPattern("24h", true, "h:mm a", "HH:mm"), "24h with 24h system");
        eq("h:mm a", ChipLayout.clockPattern("12h", false, "h:mm a", "HH:mm"), "12h with 12h system");
        eq("h:mm a", ChipLayout.clockPattern("12h", true, "h:mm a", "HH:mm"), "12h ignores 24h system");
        eq("h:mm a", ChipLayout.clockPattern("system", false, "h:mm a", "HH:mm"), "system 12h");
        eq("HH:mm", ChipLayout.clockPattern("system", true, "h:mm a", "HH:mm"), "system 24h");
        eq("HH:mm", ChipLayout.clockPattern(null, true, "h:mm a", "HH:mm"), "null format follows system");
        pass("clock: detached TextClock seed pattern follows 12h, 24h and system preferences");
        int soft = Math.round(.008f * 1080), offset = Math.round(.004f * 1080), glow = Math.round(.006f * 1080);
        eq("[0, 0, 0, 0]", java.util.Arrays.toString(CardFrame.insets(0, 0, 0)), "classic");
        eq("[9, 5, 9, 13]", java.util.Arrays.toString(CardFrame.insets(soft, offset, 0)), "soft");
        eq("[6, 6, 6, 6]", java.util.Arrays.toString(CardFrame.insets(0, 0, glow)), "glow");
        eq("[9, 6, 9, 13]", java.util.Arrays.toString(CardFrame.insets(soft, offset, glow)), "both");
        pass("cards: decoration insets are zero without effects and follow the shadow offset and the glow");
        for (int border : new int[]{1, 7, 160}) for (int length = 1; length <= 3 * border + 2; length++) {
            int[][] patches = CardFrame.patches(border, length);
            int at = 0;
            for (int i = 0; i < 3; i++) {
                eq(at, patches[i][2], "no gap or overlap");
                at = patches[i][3];
                if (i != 1) eq(patches[i][1] - patches[i][0], at - patches[i][2], "a corner keeps its scale");
            }
            eq(length, at, "the whole length");
            check(patches[0][0] == 0 && patches[2][1] == 2 * border + 1, "both outer edges are the mask's own");
            check(length > 2 * border || patches[1][2] == patches[1][3], "no flat run between cut corners");
        }
        pass("cards: a moving shadow never squeezes its corners, however short the card");
        int[][] sizes = {{600, 100}, {500, 120}, {400, 80}};
        int[] shadow = CardFrame.insets(soft, offset, 0);
        int[][] edges = {shadow, shadow, shadow};
        boolean[] widths = new boolean[3];
        eq("[[1253, 27, 1871, 145], [1353, 143, 1871, 281], [1453, 279, 1871, 377]]",
                java.util.Arrays.deepToString(CardFrame.place("top_right", 1920, 1080, sizes, widths, 16, edges)), "top right");
        eq("[[651, 369, 1269, 487], [701, 485, 1219, 623], [751, 621, 1169, 719]]",
                java.util.Arrays.deepToString(CardFrame.place("center", 1920, 1080, sizes, widths, 16, edges)), "center");
        eq("[[0, 963, 1920, 1061]]", java.util.Arrays.deepToString(CardFrame.place("bottom_left", 1920, 1080,
                new int[][]{{1920, 80}}, new boolean[]{true}, 16, new int[][]{shadow})), "full width strip");
        pass("cards: content is placed first, full-width axes have no margin, and stacks keep their gaps and center as a whole");
        chipGroups();
        pass("chips: rows group by position, at most five per group plus +N");
        chipPulses();
        pass("chips: the pulse fires once on creation as high, promotion and a change while high, never for hidden or normal chips, and other updates do not restart it");
        Fake lookFixture = new Fake();
        lookFixture.settings.putLook("empty", Json.fields("style", Json.fields()));
        Map<String, Object> visual = lookFixture.settings.chipVisual("empty");
        eq(Look.BASE, visual, "empty custom chip look");
        eq(null, ChipLayout.glowColor(visual, "#FEDCBA"), "no steady glow");
        eq("#FEDCBA", ChipLayout.glowColor(Json.fields("glow", "accent"), "#FEDCBA"), "chip accent");
        eq("#FF5C5C", ChipLayout.glowColor(lookFixture.settings.chipVisual("alert"), "#FEDCBA"), "resolved border");
        eq("[12, 2]", Arrays.toString(ChipLayout.room(300, 40)), "pulse room per side");
        pass("chips: sparse chip looks resolve over the base visual defaults, glow colors come from the chip or the border, and the scale room covers both axes");
        spokenTruth();
        pass("spoken cards: the announce truth table uses presence (absent inherits, false silent, true defaults, object overrides, null and other values refused)");
        spokenVectors();
        pass("spoken cards: the spoken text vectors match (cuts, trim, join, 500-unit bound)");
        spokenTiming();
        pass("spoken cards: with_voice answers pending_voice and shows the card at voice start, now posts it at once, silent requests keep the plain card answer");
        spokenDuplicates();
        pass("spoken cards: a repeated request_id returns the original card answer and job without effects, also concurrently and with a changed payload");
        spokenConflict();
        pass("spoken cards: bidirectional request_id conflicts return 409 across audio-only, spoken cards, and skipped receipts");
        spokenRefusal();
        pass("spoken cards: a refused announcement posts the card once, is not journaled, and a retry updates the same card");
        spokenDecision();
        pass("spoken cards: a board refusal or a journal failure leaves no effects, and a prepared now decision is applied as journaled");
        spokenReservations();
        pass("spoken cards: reservations are superseded, kept by a refused post, cleared once per id by delete and clear, and dropped by stop");
        spokenLifecycle();
        pass("spoken cards: one display attempt per job, a failure before the voice shows a current card once with its normal lifetime, no error finalizer, and stop deletes only the card it owns");
        spokenLockOrder();
        pass("spoken cards: a sounding card attaching while a now card is admitted lets both finish (one lock order)");
        spokenRoutes();
        pass("spoken cards: MQTT card, MQTT notify and compat keep their envelopes and report the announcement only for MQTT card");
        spokenErrors();
        pass("spoken cards: structural errors come before any effect, a restart releases queued jobs, and announce still refuses a card id");
        eq("596 072", PairingText.groups("596072"), "groups");
        eq("012 345", PairingText.groups("012345"), "leading zero");
        eq("2:00", PairingText.remaining(120), "start");
        eq("1:05", PairingText.remaining(65), "countdown");
        eq("0:00", PairingText.remaining(0), "expiry");
        pairingLayout(1920, 1080, new int[]{634,350,653,380}, 558, 49, 65,
                new int[]{785,843,901,972,1030,1088});
        pairingLayout(1280, 720, new int[]{423,234,435,253}, 374, 32, 43,
                new int[]{526,564,602,648,686,724});
        pairingWithQr(1920, 1080, 315);
        pairingWithQr(1280, 720, 210);
        pairingWithQr(3840, 2160, 631);
        pass("pairing window: six digits in two groups, an m:ss countdown and the pixel layout at 1920x1080 and 1280x720");
        chooseTtsEngineTests();
        eq(Arrays.asList("Setup", "Pairing & clients", "Looks", "Categories", "Display", "Remote", "Sound & voice",
                "Integrations", "Status", "Herald Pro", "About"), SettingsModel.SECTIONS, "sections");
        eq("mdi:remote", SettingsModel.sectionIcon("Remote"), "remote section icon");
        eq(Arrays.asList("Version  0.2", "Address  host:7979", "Address  [::1]:7979",
                "API  TLS unavailable", "Paired clients  2 · One, Two", "Last card  Unknown", "Last audio  played chime",
                "Last stop  Unknown", "Sound playing  false", "Screen on  true", "MQTT  off", "ntfy  Unknown", "Compatibility  listening",
                "Overlay permission  true", "Battery exemption  Unknown", "Receiving  On"),
                SettingsModel.statusRows(Json.fields("version", "0.2", "api_status", "TLS unavailable", "last_audio", "played chime",
                        "sound_playing", false, "screen_on", true, "mqtt", "off", "compat", "listening",
                        "overlay_allowed", true), Arrays.asList("One", "Two"), Arrays.asList("host:7979", "[::1]:7979"), true), "status");
        eq(Arrays.asList("MQTT", "ntfy", "TvOverlay"), SettingsModel.INTEGRATIONS, "integration destinations");
        eq("Off", SettingsModel.fieldValue("enabled", false), "boolean");
        eq("Chime", SettingsModel.fieldValue("sound", "chime"), "category sound chime");
        eq("None", SettingsModel.fieldValue("sound", "none"), "category sound none");
        eq("clip:bell", SettingsModel.fieldValue("sound", "clip:bell"), "category sound clip");
        eq("60%", SettingsModel.fieldValue("sound_volume", 60), "category sound volume unit");
        eq("3 s", SettingsModel.fieldValue("duration", 3), "duration unit");
        eq("Top left", SettingsModel.fieldValue("chip_placement", "top_left"), "placement");
        eq("Bottom end", SettingsModel.fieldValue("camera_icon_buttons", "bottom_end"), "icon button corner label");
        eq("Bar", SettingsModel.fieldValue("camera_icon_buttons", "bar"), "icon button bar label");
        eq("my_Look", SettingsModel.fieldValue("chip_look", "my_Look"), "literal look id");
        eq(7, SettingsModel.statusRows(Json.fields(), List.of(), List.of(), false).size(), "compact status");
        pass("settings app: the sections and the Status rows, with labels for unknown values");
        Settings tileSettings = new Fake().settings;
        tileSettings.putLook("kids", Json.fields("name", "Kids", "style", Json.fields()));
        tileSettings.putCategory("media", Json.fields("look", "kids"));
        Map<Look,List<String>> tiles = SettingsModel.lookTiles(tileSettings);
        List<String> tileIds = new ArrayList<>();
        for (Look look : tiles.keySet()) tileIds.add(look.id);
        eq(75, tileIds.size(), "all Looks plus one custom design");
        eq(SettingsModel.BROWSE_ORDER, tileIds.subList(0, 74), "display order");
        eq("kids", tileIds.get(74), "custom preserved");
        eq(new java.util.HashSet<>(Look.BUILTIN_IDS), new java.util.HashSet<>(tileIds.subList(0, 74)), "every builtin exactly once");
        eq(Arrays.asList("Doorbell", "Camera"), tiles.get(tileSettings.look("classic")), "classic uses");
        eq(Arrays.asList("Media"), tiles.get(tileSettings.look("kids")), "custom uses");
        eq(Arrays.asList(), tiles.get(tileSettings.look("pill")), "unused look");
        pass("settings app: look tiles list the built-ins then custom looks with the categories using each");
        Set<String> taken = new HashSet<>();
        eq("kids", SettingsModel.newLookId("Kids!", taken), "punctuation");
        eq("night_mode", SettingsModel.newLookId("Night Mode", taken), "space");
        eq("look", SettingsModel.newLookId("!!!", taken), "empty stem");
        String longName = "abcdefghijklmnopqrstuvwxyz0123456789abcd";
        eq(longName.substring(0,32), SettingsModel.newLookId(longName, taken), "32 character stem");
        taken.add(longName.substring(0,32));
        eq(longName.substring(0,30) + "_2", SettingsModel.newLookId(longName, taken), "first suffix");
        for (int n = 2; n <= 9; n++) taken.add(longName.substring(0,30) + "_" + n);
        eq(longName.substring(0,29) + "_10", SettingsModel.newLookId(longName, taken), "two digit suffix");
        pass("settings app: a new look id is normalized, cut to 32 characters, and suffixed within 32 characters");
        quickControlLookTheming();
        pass("quick-controls: built-in quick-controls Look and unified Look theming for dock, OFF/ON tiles, and focus ring");
        mqttCadence();
        pass("mqtt: state on real changes and the 60 s refresh, quiet on connect and then at most every 30 s with coalescing");
        mqttQuietDiscovery();
        pass("mqtt: discovery reads quiet_seconds from the quiet topic");
    }

    private static void quickControlLookTheming() {
        Settings s = new Fake().settings;
        // Built-in quick-controls look exposes exact Material 3 slate + Ice Blue palette.
        Map<String, Object> qb = s.chipVisual("quick-controls");
        eq("#0F1416", qb.get("background"), "quick-controls dock bg");
        eq("#3A4246", qb.get("button_background"), "quick-controls off tile");
        eq("#87D1EB", qb.get("chip_focus_background"), "quick-controls on tile");
        eq(false, SurfaceStyle.usesLookTheme(null, "glass"), "inherit glass keeps classic quick_control defaults");
        eq(true, SurfaceStyle.usesLookTheme("quick-controls", "glass"), "explicit look themes bar");
        eq(true, SurfaceStyle.usesLookTheme(null, "ember"), "non-default TV chip_look themes inherited bar");
        // Dock backdrop follows explicit look unless dockColorHex overrides it.
        Map<String, Object> viewport = s.chipVisual("viewport");
        Map<String, Object> daylight = s.chipVisual("daylight");
        Map<String, Object> ember = s.chipVisual("ember");
        Map<String, Object> terminal = s.chipVisual("terminal");
        eq(0x0B0C0F, SurfaceStyle.dockRgb(null, "panel", true, true, viewport), "viewport dock bg");
        eq(0xF7F7F5, SurfaceStyle.dockRgb(null, "panel", true, true, daylight), "daylight dock bg");
        eq(0x000000, SurfaceStyle.dockRgb(null, "panel", true, true, ember), "ember OLED dock bg");
        eq(0x112233, SurfaceStyle.dockRgb("#112233", "panel", true, true, daylight), "explicit dock color wins");
        // OFF and ON tiles follow the Look when on_color is omitted; explicit on_color still wins.
        int[] vpOff = SurfaceStyle.quickControlTileColors(false, false, null, 0x4FC3F7, true, viewport);
        eq(0xFF23262E, vpOff[0], "viewport off fill");
        eq(0xFFEEF2F7, vpOff[1], "viewport off ink");
        int[] vpOn = SurfaceStyle.quickControlTileColors(true, false, null, 0x4FC3F7, true, viewport);
        eq(0xFFFFFFFF, vpOn[0], "viewport on fill");
        eq(0xFF0B0C0F, vpOn[1], "viewport on ink");
        int[] vpOverride = SurfaceStyle.quickControlTileColors(true, false, "#FFB74D", 0x4FC3F7, true, viewport);
        eq(0xFFFFB74D, vpOverride[0], "explicit on_color overrides look");
        int[] dayOff = SurfaceStyle.quickControlTileColors(false, false, null, 0x4FC3F7, true, daylight);
        eq(0xFFE6E6E1, dayOff[0], "daylight off fill");
        eq(0xFF1D1D20, dayOff[1], "daylight off ink");
        int[] termOn = SurfaceStyle.quickControlTileColors(true, false, null, 0x4FC3F7, true, terminal);
        eq(0xFF2ECC71, termOn[0], "terminal on fill");
        eq(0xFF06110A, termOn[1], "terminal on ink");
        // Contrast guard lifts OFF tile if a custom look matches background == button_background.
        Map<String, Object> flatCustom = Json.fields("background", "#101216", "button_background", "#101216", "button_text_color", "#FFFFFF");
        int[] lifted = SurfaceStyle.quickControlTileColors(false, false, null, 0x4FC3F7, true, flatCustom);
        eq(true, lifted[0] != 0xFF101216, "off tile lifts off identical dock bg");
        // Focus ring stays legible over white-on-dark (viewport) and white-on-light (daylight).
        int vpRing = SurfaceStyle.quickControlFocusRing(0xFFFFFFFF, 0x0B0C0F, true, viewport);
        eq(0xFF38BDF8, vpRing, "white tile on dark dock gets vivid sky focus ring");
        int dayRing = SurfaceStyle.quickControlFocusRing(0xFFFFFFFF, 0xF7F7F5, true, daylight);
        eq(0xFF161618, dayRing, "white tile on light dock uses dark focus ring");
        // Dock header ink flips cleanly if user sets dark dock color under light look.
        eq(0xFFDEE3E6, SurfaceStyle.dockHeaderInk(0x101216, true, daylight), "dark dock under daylight keeps light header");
        // SF7: square/tile card ink preserves dark look text_color with contrast fallback,
        // and cardTileCornerRadius honors rectangle/small/rounded/pill Look shapes.
        eq(0x9E8063, SurfaceStyle.cardTileTextColor(0x000000, 0x9E8063), "ember warm ink preserved on black");
        eq(0xF8FAFC, SurfaceStyle.cardTileTextColor(0x101216, 0x181C22), "low-contrast dark ink falls back to bright");
        eq(0f, SurfaceStyle.cardTileCornerRadius("rectangle", "large", 1080, false, true), "swiss rectangle corner 0");
        eq(0f, SurfaceStyle.cardTileCornerRadius("rounded", "none", 1080, false, true), "none corner 0");
        eq(true, SurfaceStyle.cardTileCornerRadius("pill", "large", 1080, false, true)
                > SurfaceStyle.cardTileCornerRadius("rounded", "large", 1080, false, true), "pill square corner rounder than default");
        eq(true, SurfaceStyle.cardTileCornerRadius("pill", "large", 1080, true, true)
                > SurfaceStyle.cardTileCornerRadius("rounded", "large", 1080, true, true), "pill themed quick_control rounder than default");
        // B3: confirmation key distinguishes label and occurrence changes under the same chip id.
        String kClose = ChipLayout.confirmKey("garage", Json.fields("id", "toggle", "label", "Close Garage"), "occ1");
        String kOpen = ChipLayout.confirmKey("garage", Json.fields("id", "toggle", "label", "Open Garage"), "occ1");
        String kOcc2 = ChipLayout.confirmKey("garage", Json.fields("id", "toggle", "label", "Close Garage"), "occ2");
        eq(false, kClose.equals(kOpen), "label flip invalidates confirmation");
        eq(false, kClose.equals(kOcc2), "occurrence flip invalidates confirmation");
        // SF5: moveGridSpatial returns -1 at outer right edge of a 2-col multirow grid so Overlay hops to an adjacent monitor.
        List<Map<String, Object>> gridRows = Arrays.asList(
                Json.fields("id", "g0", "position", "bottom_left", "button", Json.fields("id", "toggle", "label", "A")),
                Json.fields("id", "g1", "position", "bottom_left", "button", Json.fields("id", "toggle", "label", "B")),
                Json.fields("id", "g2", "position", "bottom_left", "button", Json.fields("id", "toggle", "label", "C")),
                Json.fields("id", "g3", "position", "bottom_left", "text", "Temp"));
        Map<String, ChipLayout.Group> gridGroups = ChipLayout.groups(gridRows, "top_left", 10);
        List<Map<String, Object>> gridActs = ChipLayout.actions(gridGroups);
        eq(1, ChipLayout.moveGridSpatial(gridGroups, gridActs, 0, KeyPolicy.RIGHT), "g0 -> g1 inside grid");
        eq(-1, ChipLayout.moveGridSpatial(gridGroups, gridActs, 1, KeyPolicy.RIGHT), "g1 right edge exits toward monitor");
        eq(-1, ChipLayout.moveGridSpatial(gridGroups, gridActs, 2, KeyPolicy.RIGHT), "g2 next to read-only g3 exits right toward monitor");
        // SF8: PUT settings with replace=true replaces position maps cleanly and migrates colliding custom look ids.
        Settings rs = new Fake().settings;
        rs.put(Json.fields("display", Json.fields("chip_dock_titles", Json.fields("bottom_left", "Living Room"))));
        eq("Living Room", ((Map<?, ?>) rs.display().get("chip_dock_titles")).get("bottom_left"), "set dock title");
        rs.put(Json.fields("replace", true, "display", Json.fields("chip_dock_titles", Json.fields()),
                "looks", List.of(Json.fields("id", "vfd", "name", "My Custom VFD", "style", Json.fields("opacity", 80))),
                "categories", List.of(Json.fields("id", "general", "name", "General", "look", "vfd", "style", Json.fields()))));
        eq(0, ((Map<?, ?>) rs.display().get("chip_dock_titles")).size(), "replace=true clears newer dock titles");
        eq(true, rs.hasLook("vfd_custom"), "replace=true migrates colliding custom vfd look");
        eq("vfd_custom", rs.categories().get(0).get("look"), "category repointed to migrated custom look");
        // SF12: TV Display SettingsModel labels and values for hud_idle_timeout.
        eq("HUD idle auto-close", SettingsModel.fieldLabel("hud_idle_timeout"), "hud_idle_timeout label");
        eq("Never", SettingsModel.fieldValue("hud_idle_timeout", 0), "hud_idle_timeout 0");
        eq("60 s", SettingsModel.fieldValue("hud_idle_timeout", 60), "hud_idle_timeout 60");
        try { proEntitlements(); } catch (Exception e) { throw new RuntimeException(e); }
        try { quickControlChipBudget(); } catch (IOException e) { throw new RuntimeException(e); }
    }

    /** PLAN-20261209-quick-controls-chip-budget T01: Quick Controls chips have their own budget; tiers stay as they were. */
    private static void quickControlChipBudget() throws IOException {
        // Pro: 10 Quick Controls chips and 12 status chips fit together; each budget stops on its own.
        Fake pro = new Fake();
        List<Map<String,Object>> mixed = new ArrayList<>();
        for (int i = 0; i < 10; i++) mixed.add(Json.fields("id", "qc" + i, "text", "Q" + i, "kind", "control", "source", "quick_controls"));
        for (int i = 0; i < 12; i++) mixed.add(Json.fields("id", "s" + i, "text", "S" + i));
        ok(pro.route("PUT", "chips", Json.fields("chips", mixed)));
        eq(22, pro.chips.rows().size(), "Pro: 10 Quick Controls and 12 status chips");
        error(pro.route("PUT", "chips/qc10", Json.fields("text", "Q", "source", "quick_controls")), 409, "too many chips");
        error(pro.route("PUT", "chips/s12", Json.fields("text", "S")), 409, "too many chips");
        error(pro.route("PUT", "chips/s0", Json.fields("text", "S0", "source", "quick_controls")), 409, "too many chips");
        error(pro.route("PUT", "chips/s0", Json.fields("text", "S0", "source", "other")), 400, "bad chip");
        ok(pro.route("PUT", "chips/qc0", Json.fields("text", "Q0", "kind", "control", "state", "on", "source", "quick_controls")));
        List<?> listed = (List<?>) ok(pro.route("GET", "chips", Json.fields())).get("chips");
        eq(10L, listed.stream().filter(r -> "quick_controls".equals(((Map<?, ?>) r).get("source"))).count(), "GET /v1/chips shows source");
        pro.restart();
        eq(22, pro.chips.rows().size(), "both budgets survive a restart");
        error(pro.route("PUT", "chips/s12", Json.fields("text", "S")), 409, "too many chips");
        // Unmarked chips (an older integration) keep the single limit of 12.
        Fake legacy = new Fake();
        for (int i = 0; i < 12; i++) ok(legacy.route("PUT", "chips/c" + i, Json.fields("text", "C" + i, "kind", i < 10 ? "control" : "status")));
        error(legacy.route("PUT", "chips/c12", Json.fields("text", "C")), 409, "too many chips");

        // Free: 3 Quick Controls chips and 12 status chips; a 4th Quick Control needs Pro, as in the integration.
        Fake free = new Fake();
        free.chips.setEntitlements(Entitlements.memory(false));
        for (int i = 0; i < 3; i++) ok(free.route("PUT", "chips/qc" + i, Json.fields("text", "Q" + i, "kind", "control", "variant", "square", "source", "quick_controls")));
        for (int i = 0; i < 12; i++) ok(free.route("PUT", "chips/s" + i, Json.fields("text", "S" + i)));
        eq(15, free.chips.rows().size(), "Free: 3 Quick Controls and 12 status chips");
        eq(402, free.route("PUT", "chips/qc3", Json.fields("text", "Q3", "kind", "status", "source", "quick_controls")).code, "Free: 4th Quick Controls chip needs Pro");
        error(free.route("PUT", "chips/s12", Json.fields("text", "S")), 409, "too many chips");
        ok(free.route("PUT", "chips/qc0", Json.fields("text", "Q0 on", "kind", "control", "variant", "square", "source", "quick_controls")));
        eq(402, free.route("PUT", "chips/qc0", Json.fields("text", "Q0", "kind", "control", "variant", "quick_control", "source", "quick_controls")).code, "Free: quick_control variant still needs Pro");
        // A 4th control still needs Pro whether or not it is marked.
        ok(free.route("DELETE", "chips/s11", Json.fields()));
        eq(402, free.route("PUT", "chips/s11", Json.fields("text", "C", "kind", "control")).code, "Free: 4th control chip still needs Pro");

        // Pro -> Free with 5 Quick Controls: status chips and deletes still work, a new Quick Control does not.
        Fake downgraded = new Fake();
        for (int i = 0; i < 5; i++) ok(downgraded.route("PUT", "chips/qc" + i, Json.fields("text", "Q" + i, "kind", "status", "source", "quick_controls")));
        downgraded.chips.setEntitlements(Entitlements.memory(false));
        ok(downgraded.route("PUT", "chips/door", Json.fields("text", "Front door open", "priority", "high")));
        eq(402, downgraded.route("PUT", "chips/qc5", Json.fields("text", "Q5", "kind", "status", "source", "quick_controls")).code, "downgraded: new Quick Control needs Pro");
        ok(downgraded.route("PUT", "chips/qc0", Json.fields("text","New value","kind","status","source","quick_controls")));
        eq(402, downgraded.route("PUT", "chips/qc4", Json.fields("text","Changed","kind","status","source","quick_controls")).code, "locked tile read only");
        ok(downgraded.route("DELETE", "chips/qc4", Json.fields()));
        eq(5, downgraded.chips.storedRows().size(), "downgraded: status chip kept, Quick Control removed");
        eq(4, downgraded.chips.rows().size(), "only three original controls and a status chip render");
        pass("chips: Quick Controls chips have their own budget (10 Pro, 3 Free) beside 12 status chips; unmarked chips keep one limit of 12; Free and Pro rules unchanged, including after a downgrade");
    }

    static String signTestLicense(java.security.PrivateKey priv, Map<String, Object> claim) throws Exception {
        String payloadB64 = java.util.Base64.getUrlEncoder().withoutPadding()
                .encodeToString(Json.stringify(claim).getBytes(StandardCharsets.UTF_8));
        String input = "HRLD1." + payloadB64;
        java.security.Signature sig = java.security.Signature.getInstance("SHA256withECDSA");
        sig.initSign(priv);
        sig.update(input.getBytes(StandardCharsets.UTF_8));
        String sigB64 = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(sig.sign());
        return input + "." + sigB64;
    }

    /** Which signed licenses also cover the phone app, decided offline from the token alone. */
    private static void companionClaim(java.security.KeyPair kp, byte[] pubDer) throws Exception {
        long cutoff = LicenseToken.COMPANION_GRANDFATHER_CUTOFF;
        eq("2027-01-01T00:00:00Z", java.time.Instant.ofEpochSecond(cutoff).toString(), "launch cutoff");
        File dir = Files.createTempDirectory("herald-companion-pro").toFile();
        int file = 0;
        for (Object[] row : new Object[][]{
                // issued, companion claim, TV and Home Assistant Pro, phone Pro
                {cutoff - 1, "absent", true}, {cutoff - 1, false, true}, {cutoff - 1, null, true}, {cutoff - 1, true, true},
                {cutoff, "absent", false}, {cutoff, false, false}, {cutoff, null, false}, {cutoff, true, true},
                {cutoff + 86400, "absent", false}, {cutoff + 86400, true, true}}) {
            Map<String, Object> claims = Json.fields("v", 1, "tier", "pro", "id", "ord_c", "iat", row[0]);
            if (!"absent".equals(row[1])) claims.put("companion", row[1]);
            String token = signTestLicense(kp.getPrivate(), claims);
            LicenseToken.Claim claim = LicenseToken.verify(token, pubDer, cutoff + 100000);
            eq(Boolean.TRUE.equals(row[1]), claim.companion, "signed claim");
            eq(row[2], claim.hasCompanionPro(), "phone Pro for " + claims);
            File saved = new File(dir, "license" + file++);
            Entitlements tv = new Entitlements(saved, pubDer);
            eq(false, tv.isCompanionPro(), "no license");
            tv.activate(token);
            for (Entitlements live : List.of(tv, new Entitlements(saved, pubDer))) {
                eq(true, live.isPro(), "TV Pro for " + claims);
                eq(row[2], live.isCompanionPro(), "offline and after a restart");
            }
            tv.clearLicense();
            eq(false, tv.isPro() || tv.isCompanionPro(), "deactivated");
        }
        for (Object wrong : new Object[]{"true", 1, 0, List.of(true), Json.fields("pro", true)})
            eq(null, LicenseToken.verify(signTestLicense(kp.getPrivate(), Json.fields("v", 1, "tier", "pro", "id", "ord_c",
                    "iat", cutoff - 1, "companion", wrong)), pubDer, cutoff), "claim must be true or false");

        // A subscription ends for the TV and the phone together, also while the app keeps running.
        long now = System.currentTimeMillis() / 1000L;
        for (long issued : new long[]{cutoff - 1, cutoff + 1}) {
            String over = signTestLicense(kp.getPrivate(), Json.fields("v", 1, "tier", "pro", "id", "sub_c", "iat", issued,
                    "companion", true, "exp", now - 1));
            File saved = new File(dir, "expired" + issued);
            Files.write(saved.toPath(), bytes(over));
            Entitlements ended = new Entitlements(saved, pubDer);
            eq(false, ended.isPro() || ended.isCompanionPro(), "expired subscription");
        }
        Entitlements ending = new Entitlements(new File(dir, "ending"), pubDer);
        ending.activate(signTestLicense(kp.getPrivate(), Json.fields("v", 1, "tier", "pro", "id", "sub_c", "iat", now,
                "companion", true, "exp", now + 2)));
        eq(true, ending.isPro() && ending.isCompanionPro(), "active subscription");
        while (System.currentTimeMillis() / 1000L < now + 2) Thread.sleep(50);
        eq(false, ending.isPro() || ending.isCompanionPro(), "ends without a restart");
        // Play ownership alone carries no signed license.
        Entitlements play = Entitlements.memory(true);
        eq("true false", play.isPro() + " " + play.isCompanionPro(), "Play without a token");
        deleteTree(dir);
        pass("license: companion claim, the 2027 cutoff, wrong types and expiry decide phone Pro offline");
    }

    /** Which license stays when a second one reaches a TV that already has Pro, over HTTP and after a restart. */
    private static void licenseReplacement(java.security.KeyPair kp, byte[] pubDer) throws Exception {
        long now = System.currentTimeMillis() / 1000L, cutoff = LicenseToken.COMPANION_GRANDFATHER_CUTOFF;
        // Household licenses: "full" covers the phone app, "tv" covers the TV and Home Assistant only.
        Map<String, Map<String, Object>> sold = new LinkedHashMap<>();
        sold.put("full", Json.fields("iat", cutoff - 1));
        sold.put("full again", Json.fields("iat", cutoff, "companion", true));
        sold.put("tv", Json.fields("iat", cutoff));
        sold.put("tv again", Json.fields("iat", cutoff + 1));
        sold.put("monthly", Json.fields("iat", cutoff, "companion", true, "exp", now + 1000));
        sold.put("monthly twin", Json.fields("iat", cutoff + 1, "companion", true, "exp", now + 1000));
        sold.put("renewed", Json.fields("iat", cutoff, "companion", true, "exp", now + 2000));
        sold.put("tv subscription", Json.fields("iat", cutoff, "exp", now + 3000));
        Map<String, String> tokens = new LinkedHashMap<>();
        for (Map.Entry<String, Map<String, Object>> e : sold.entrySet()) {
            Map<String, Object> claims = Json.fields("v", 1, "tier", "pro", "id", e.getKey());
            claims.putAll(e.getValue());
            tokens.put(e.getKey(), signTestLicense(kp.getPrivate(), claims));
        }
        File dir = Files.createTempDirectory("herald-license-order").toFile();
        int file = 0;
        for (String[] row : new String[][]{
                // installed, offered, kept
                {"full", "monthly", "full"}, {"full", "tv", "full"}, {"full", "full again", "full again"},
                {"tv", "renewed", "tv"}, {"tv", "full again", "full again"}, {"tv", "tv again", "tv again"},
                {"monthly", "renewed", "renewed"}, {"renewed", "monthly", "renewed"},
                {"monthly", "monthly twin", "monthly twin"}, {"monthly", "monthly", "monthly"},
                {"monthly", "full", "full"}, {"renewed", "tv", "tv"},
                {"tv subscription", "monthly", "monthly"}, {"renewed", "tv subscription", "tv subscription"}}) {
            String label = row[1] + " offered to " + row[0];
            File saved = new File(dir, "license" + file++);
            Entitlements ent = new Entitlements(saved, pubDer);
            Fake tv = new Fake();
            ent.setOnChange(() -> tv.events.add("license.changed", ent.status()));
            tv.api = new Api(tv, tv.auth, tv.events, tv.settings, (r, p) -> {},
                    "box-order", "Fixture", "0.9.0", tv.cards, tv.chips, tv.images, tv.requestIds, ent);
            eq("false false", ok(tv.route("GET", "license", Json.fields())).get("companion_pro") + " "
                    + ok(tv.route("GET", "status", Json.fields())).get("companion_pro"), "no license");
            ok(tv.route("POST", "license", Json.fields("token", tokens.get(row[0]))));
            long cursor = tv.events.latest();
            Map<String, Object> reply = ok(tv.route("POST", "license", Json.fields("token", tokens.get(row[1]))));
            eq(row[2], reply.get("id"), label);
            eq(tokens.get(row[2]), Files.readString(saved.toPath()), label + ", on disk");
            eq(tokens.get(row[2]), new Entitlements(saved, pubDer).rawToken(), label + ", after a restart");
            Map<String, Object> kept = sold.get(row[2]);
            boolean companion = ((Number) kept.get("iat")).longValue() < cutoff || Boolean.TRUE.equals(kept.get("companion"));
            Double expires = kept.containsKey("exp") ? ((Number) kept.get("exp")).doubleValue() : null;
            Map<String, Object> license = ok(tv.route("GET", "license", Json.fields()));
            Map<String, Object> status = ok(tv.route("GET", "status", Json.fields()));
            for (Map<String, Object> seen : List.of(reply, license)) {
                eq("true " + companion, seen.get("pro") + " " + seen.get("companion_pro"), label);
                eq(expires, seen.get("expires_at"), label + ", license expiry");
                eq(expires != null, seen.containsKey("expires_at"), "permanent licenses report no expiry");
            }
            eq("true " + companion, status.get("pro") + " " + status.get("companion_pro"), label + ", status");
            eq(expires, status.get("pro_expires_at"), label + ", status expiry");
            eq(expires != null, status.containsKey("pro_expires_at"), "status omits the expiry of a permanent license");
            List<?> changes = tv.since(cursor);
            eq(row[0].equals(row[2]) ? 0 : 1, changes.size(), label + ", only a replacement is announced");
            for (Object change : changes) {
                Map<?, ?> event = (Map<?, ?>) change;
                eq("license.changed " + companion, event.get("type") + " " + event.get("companion_pro"), label);
                eq(expires, event.get("expires_at") == null ? null : ((Number) event.get("expires_at")).doubleValue(), label);
            }
            // Removing the license on purpose lets the one that was turned down in.
            ok(tv.route("DELETE", "license", Json.fields()));
            eq(row[1], ok(tv.route("POST", "license", Json.fields("token", tokens.get(row[1])))).get("id"), label + " after removal");
        }
        deleteTree(dir);
        pass("license: permanent beats a subscription, Companion Pro is never lost, renewals replace and older copies don't");
    }

    private static void proEntitlements() throws Exception {
        // 1. QrCode produces deterministic Version 4 (33x33) matrix for 47-byte activation URL with finder + timing patterns.
        QrCode qr = QrCode.encodeText("https://herald.tbrkr.co/activate?code=ABCD-2345");
        eq(4, qr.version, "activation url fits QR version 4");
        eq(33, qr.size, "QR v4 size 33x33");
        eq(true, qr.getModule(0, 0), "top-left finder outer");
        eq(false, qr.getModule(1, 1), "top-left finder ring");
        eq(true, qr.getModule(3, 3), "top-left finder center");
        eq(true, qr.getModule(8, qr.size - 8), "always-dark module");

        // 2. ECDSA P-256 LicenseToken verification (valid, tampered, expired, wrong tier).
        java.security.KeyPairGenerator kpg = java.security.KeyPairGenerator.getInstance("EC");
        kpg.initialize(new java.security.spec.ECGenParameterSpec("secp256r1"));
        java.security.KeyPair kp = kpg.generateKeyPair();
        byte[] pubDer = kp.getPublic().getEncoded();
        long now = 1796550000L;
        String goodTok = signTestLicense(kp.getPrivate(), Json.fields("v", 1, "tier", "pro", "id", "ord_test1", "iat", now - 60));
        LicenseToken.Claim claim = LicenseToken.verify(goodTok, pubDer, now);
        check(claim != null && "ord_test1".equals(claim.id), "valid ECDSA license verifies");
        String tampered = "HRLD1." + java.util.Base64.getUrlEncoder().withoutPadding()
                .encodeToString("{\"v\":1,\"tier\":\"pro\",\"id\":\"ord_evil\",\"iat\":1796550000}".getBytes(StandardCharsets.UTF_8))
                + "." + goodTok.substring(goodTok.lastIndexOf('.') + 1);
        eq(null, LicenseToken.verify(tampered, pubDer, now), "tampered payload rejected");
        String expTok = signTestLicense(kp.getPrivate(), Json.fields("v", 1, "tier", "pro", "id", "ord_exp", "iat", now - 100, "exp", now));
        check(LicenseToken.verify(expTok, pubDer, now - 1) != null, "valid before exp");
        eq(null, LicenseToken.verify(expTok, pubDer, now), "expired at now == exp");
        eq(null, LicenseToken.verify(goodTok + "=", pubDer, now), "padded base64url rejected");

        companionClaim(kp, pubDer);
        licenseReplacement(kp, pubDer);

        // The activation request names the TV, its platform and the screen it started from, and Fire TV is told
        // apart from Android TV. The website accepts exactly these three words for the screen and counts them.
        for (String[] screen : new String[][]{{ProClient.SCREEN_PRO_PAGE, "pro_page"},
                {ProClient.SCREEN_REMINDER, "reminder"}, {ProClient.SCREEN_LIMIT, "limit"}})
            eq("{\"device_id\":\"tv-1\",\"platform\":\"fire_tv\",\"screen\":\"" + screen[1] + "\"}",
                    ProClient.startBody("tv-1", UsageReporter.detectPlatform(true, "Amazon"), screen[0]),
                    "ProClient start body from " + screen[1]);

        // Verify ProClient start response validation (origin, poll_token, QR capacity).
        String dummyPoll = "a".repeat(24);
        ProClient.StartResult startOk = ProClient.parseStartResult(Json.fields(
                "code", "ABCD-2345",
                "poll_token", dummyPoll,
                "url", "https://herald.tbrkr.co/activate?code=ABCD-2345",
                "expires_in", 600));
        eq("ABCD-2345", startOk.code, "ProClient start code");
        eq(dummyPoll, startOk.pollToken, "ProClient start poll_token");
        eq(null, startOk.price, "a server that names no price");
        for (String price : new String[]{"$7.99", "$12.50", "7.99", "$7.99 off", ""}) {
            eq(price.matches("\\$[\\d.]+") ? price : null, ProClient.parseStartResult(Json.fields(
                    "code", "ABCD-2345", "poll_token", dummyPoll,
                    "url", "https://herald.tbrkr.co/activate?code=ABCD-2345", "price", price)).price, "price " + price);
        }
        boolean rejectedBadUrl = false;
        try {
            ProClient.parseStartResult(Json.fields(
                    "code", "ABCD-2345",
                    "poll_token", dummyPoll,
                    "url", "https://evil.example/activate?code=ABCD-2345"));
        } catch (java.io.IOException expected) { rejectedBadUrl = true; }
        check(rejectedBadUrl, "ProClient rejects foreign activation origin");

        // 3. Free-tier TV gates vs Pro unlock over Api + persistence across restart.
        File dir = Files.createTempDirectory("herald-pro").toFile();
        // Verify atomic license persistence (failed disk write leaves isPro() false).
        File blockedDir = new File(dir, "blocked-license");
        check(blockedDir.mkdirs() && new File(blockedDir, "child").createNewFile(), "setup non-empty dir");
        Entitlements blockedEnt = new Entitlements(blockedDir, pubDer);
        boolean saveFailed = false;
        try { blockedEnt.activate(goodTok); }
        catch (Api.Failure f) { saveFailed = f.status == 500; }
        check(saveFailed && !blockedEnt.isPro(), "failed license save returns 500 and keeps Free in memory");

        File licFile = new File(dir, "license.token");
        Entitlements ent = new Entitlements(licFile, pubDer);
        Fake freeTv = new Fake();
        ent.setOnChange(() -> freeTv.events.add("license.changed", ent.status()));
        freeTv.settings.setEntitlements(ent);
        freeTv.chips.setEntitlements(ent);
        freeTv.api = new Api(freeTv, freeTv.auth, freeTv.events, freeTv.settings, (r, p) -> {},
                "box-free", "Fixture", "0.7.0", freeTv.cards, freeTv.chips, freeTv.images, freeTv.requestIds, ent);

        Map<String, Object> st0 = ok(freeTv.route("GET", "status", Json.fields()));
        eq(false, st0.get("pro"), "unlicensed TV reports pro=false");
        eq("free", st0.get("pro_source"), "unlicensed TV reports free source");

        eq(4, ((Number)st0.get("free_card_buttons")).intValue(), "separate the free limit from hardware capability");
        eq(6, ((Number)st0.get("max_card_buttons")).intValue(), "six buttons supported");
        List<Object> grid = new ArrayList<>();
        grid.add(Json.fields("id", "dismiss", "action", "dismiss", "label", "Close"));
        grid.add(Json.fields("id", "expand", "action", "expand", "label", "Expand"));
        String front = "rtsp://fixture.invalid/door";
        Map<String,Object> framed = Json.fields("url", front, "crop", Json.fields("x", 0, "zoom", 150));
        for (int n = 3; n <= 6; n++) {
            grid.add(Json.fields("id", "b" + n, "label", "Action " + n));
            int status = n <= 4 ? 200 : 402;
            Map<String,Object> alert = Json.fields("id", "g", "title", "Door", "buttons", grid);
            eq(status, freeTv.route("POST", "cards", alert).code, "Free card with " + n + " buttons");
            for (String mode : List.of("single", "rotate", "wall"))
                eq(status, freeTv.route("POST", "monitors", Json.fields("id","multi","mode",mode,
                        "streams", List.of(framed, front), "buttons", grid)).code, "Free " + mode + " with " + n + " buttons");
            if (n > 4) {
                eq(402, freeTv.route("POST","announce",Json.fields("text","Hello","card",Json.fields("title","Door","buttons",grid))).code, "nested button limit");
                failure(() -> MqttTopics.run("card", Json.stringify(alert).getBytes(StandardCharsets.UTF_8),
                        freeTv, freeTv.settings, freeTv.cards, freeTv.chips, freeTv.requestIds),
                        402, "Herald Pro required for more than four buttons (" + Entitlements.PRO_BASE_URL + ")");
            }
        }
        Map<String,Object> perCamera = Json.fields("streams", List.of(front,
                Json.fields("url", front, "buttons", grid.subList(0,2))));
        eq(402, freeTv.route("POST","monitors",perCamera).code, "individual camera layout needs Pro even with two buttons");
        Fake proTv = new Fake();
        eq(200, proTv.route("POST","monitors",perCamera).code, "per-camera buttons on Pro");
        eq(200, proTv.route("POST","monitors",Json.fields("streams",List.of(front),"buttons",grid)).code, "six buttons on Pro");
        pass("Free accepts four buttons and per-camera framing, Pro adds five, six and per-feed layouts, including nested and MQTT cards");
        freeTv.cards.clear(Json.fields("all",true));

        // Free features work: glass/viewport cards, neutral style resets, 3 quick controls, copying all 0.6.3 presets.
        eq(200, freeTv.route("POST", "cards", Json.fields("title", "Doorbell", "look", "viewport")).code, "free viewport card");
        eq(200, freeTv.route("POST", "monitors", Json.fields("id", "cams",
                "streams", List.of("rtsp://fixture.invalid/a", "rtsp://fixture.invalid/b"))).code, "free monitor");
        Reply freeSelect = freeTv.route("POST", "monitors/cams/select", Json.fields("index", 1));
        eq(402, freeSelect.code, "switching monitor feeds needs Pro");
        eq(402, freeTv.route("POST", "monitors/cams/motion",
                Json.fields("owner", "a".repeat(32), "index", 0)).code, "managed motion needs Pro");
        check(freeSelect.body.contains("Herald Pro required for switching monitor feeds"), "Pro message");
        eq(0, freeTv.cards.detail("cams").get("stream_index"), "a refused select leaves the feed alone");
        eq(200, freeTv.route("POST", "cards",
                Json.fields("title", "Flat", "style", Json.fields("surface", "flat", "blur", "none", "frame_accent", "none", "edge_glow", "none"))).code, "neutral style defaults stay Free");
        eq(402, freeTv.route("POST", "cards", Json.fields("title", "Paid",
                "style", Json.fields("gradient_stops", "auto@0,auto@45,auto@100"))).code, "custom gradient stops require Pro");
        eq(200, freeTv.route("POST", "cards", Json.fields("title", "Reset",
                "style", Json.fields("gradient_stops", "auto"))).code, "reset is Free");
        eq(402, freeTv.route("PUT", "chips/grad", Json.fields("text", "Test",
                "style", Json.fields("gradient_stops", "auto@0,auto@45,auto@100"))).code, "chip gradient stops require Pro");
        for (String preset : new String[]{"classic", "glass", "minimal", "banner", "alert", "pill", "paper-note", "night-shift", "on-air", "viewport"}) {
            String copyId = "copy_" + preset.replace('-', '_');
            Map<String, Object> copied = freeTv.settings.copyBuiltinLook(copyId, "Copy " + preset, preset);
            eq(copyId, copied.get("id"), "Free copy succeeds for " + preset);
        }
        failure(() -> freeTv.settings.copyBuiltinLook("copy_ember", "Copy Ember", "ember"),
                402, "Herald Pro required for the ember look (https://herald.tbrkr.co)");

        for (int i = 0; i < 3; i++) {
            eq(200, freeTv.route("PUT", "chips/qc_l" + i,
                    Json.fields("text", "Light " + i, "kind", "control", "variant", "square")).code, "free qc " + i);
        }
        // Pro features return 402 across HTTP /v1/cards, /v1/announce, /v1/monitors, and MQTT.
        eq(402, freeTv.route("PUT", "chips/qc_l3",
                Json.fields("text", "Light 3", "kind", "control", "variant", "square")).code, "4th quick control requires Pro");
        eq(402, freeTv.route("PUT", "chips/qc_l0",
                Json.fields("text", "Light 0", "kind", "control", "variant", "quick_control")).code, "quick_control variant requires Pro");
        eq(402, freeTv.route("PUT", "chips/qc_l0",
                Json.fields("text", "Light 0", "kind", "control", "button", Json.fields("id", "toggle", "label", "Dim", "keep", true, "step", true))).code, "step requires Pro");
        eq(402, freeTv.route("POST", "cards",
                Json.fields("title", "Metrics", "metrics", List.of(Json.fields("label", "CPU", "progress", 40)))).code, "metrics card requires Pro");
        eq(402, freeTv.route("POST", "cards",
                Json.fields("title", "Web", "web", Json.fields("url", "https://example.com"))).code, "web card requires Pro");
        eq(402, freeTv.route("POST", "cards",
                Json.fields("title", "Ember", "look", "ember")).code, "pro look requires Pro");
        eq(402, freeTv.route("POST", "cards",
                Json.fields("title", "Blur", "style", Json.fields("blur", "soft"))).code, "v3 style override requires Pro");
        eq(402, freeTv.route("POST", "announce", Json.fields(
                "text", "Hello", "card", Json.fields("title", "Pro nested", "look", "ember"))).code, "announce nested Pro look blocked");
        eq(402, freeTv.route("POST", "announce", Json.fields(
                "text", "Hello", "card", Json.fields("title", "Pro nested style", "style", Json.fields("blur", "soft")))).code, "announce nested Pro style blocked");
        eq(200, freeTv.route("POST", "monitors", Json.fields(
                "streams", List.of("rtsp://cam.local/live"))).code, "free camera monitor allowed");
        eq(402, freeTv.route("POST", "monitors", Json.fields(
                "streams", List.of("rtsp://cam.local/live"), "look", "ember")).code, "monitor with Pro look blocked");
        eq(402, freeTv.route("POST", "monitors", Json.fields(
                "streams", List.of("rtsp://cam.local/live"), "style", Json.fields("blur", "soft"))).code, "monitor with Pro style blocked");
        failure(() -> MqttTopics.run("card",
                Json.stringify(Json.fields("title", "MQTT Pro", "look", "ember")).getBytes(StandardCharsets.UTF_8),
                freeTv, freeTv.settings, freeTv.cards, freeTv.chips, freeTv.requestIds),
                402, "Herald Pro required for the ember look (https://herald.tbrkr.co)");
        failure(() -> MqttTopics.run("announce",
                Json.stringify(Json.fields("text", "Hi", "card", Json.fields("title", "MQTT nested", "style", Json.fields("surface", "gradient")))).getBytes(StandardCharsets.UTF_8),
                freeTv, freeTv.settings, freeTv.cards, freeTv.chips, freeTv.requestIds),
                402, "Herald Pro required for advanced visual effects (https://herald.tbrkr.co)");
        eq(402, freeTv.route("PUT", "settings",
                Json.fields("display", Json.fields("chip_layouts", Json.fields("bottom_left", "grid")))).code, "grid layout requires Pro");
        eq(402, freeTv.route("PUT", "settings",
                Json.fields("display", Json.fields("chip_docks", Json.fields("bottom_left", "panel")))).code, "panel dock requires Pro");
        // Clearing settings on Free never fails.
        eq(200, freeTv.route("PUT", "settings",
                Json.fields("display", Json.fields("chip_layouts", Json.fields("bottom_left", null), "hud_idle_timeout", 0))).code, "clear allowed on Free");

        // Invalid license returns 400; valid license unlocks immediately, persists to disk, and exports only on /export.
        eq(400, freeTv.route("POST", "license", Json.fields("token", "invalid")).code, "invalid license rejected");
        Map<String, Object> licRes = ok(freeTv.route("POST", "license", Json.fields("token", goodTok)));
        eq(true, licRes.get("pro"), "POST /v1/license unlocks Pro");
        eq(false, licRes.containsKey("token"), "POST /v1/license never echoes raw token");
        eq(goodTok, ok(freeTv.route("GET", "license/export", Json.fields())).get("token"), "export returns raw token to paired client");
        eq(200, freeTv.route("PUT", "chips/qc_l3",
                Json.fields("text", "Light 3", "kind", "control", "variant", "quick_control")).code, "4th quick_control unlocked");
        eq(200, freeTv.route("POST", "cards",
                Json.fields("title", "Metrics", "metrics", List.of(Json.fields("label", "CPU", "progress", 40)))).code, "metrics unlocked");
        eq(200, freeTv.route("PUT", "settings",
                Json.fields("display", Json.fields("chip_layouts", Json.fields("bottom_left", "grid"), "hud_idle_timeout", 30))).code, "grid+idle unlocked");

        // Pro -> Free downgrade preserves unrelated reminder updates, allows reducing an over-limit board,
        // blocks runtime stepping on stored step chips, and allows unrelated category/settings edits.
        eq(200, freeTv.route("PUT", "chips/qc_step",
                Json.fields("text", "AC", "kind", "control", "variant", "square",
                        "button", Json.fields("id", "toggle", "label", "AC", "keep", true, "step", true))).code, "step chip created on Pro");
        eq(200, freeTv.route("PUT", "categories/general", Json.fields("look", "ember")).code, "category set to ember on Pro");
        // Arm a press before the downgrade, while this row still renders.
        Map<String, Object> stepRow = freeTv.chips.rows().stream()
                .filter(r -> "qc_step".equals(r.get("id"))).findFirst().orElseThrow();
        ChipSpec capturedStep = freeTv.chips.capture(stepRow);
        check(capturedStep != null, "step chip captured");
        ent.clearLicense();
        eq(false, ent.isPro(), "downgraded back to Free");
        eq(null, freeTv.chips.capture(stepRow), "hidden control cannot be captured");
        check(!freeTv.chips.press(capturedStep, freeTv.events), "hidden control ignores a pending press");
        eq(false, freeTv.chips.step(capturedStep, true, freeTv.events), "step blocked at runtime when downgraded to Free");
        // Unrelated category edit (toggling announce) succeeds despite pre-existing Pro look, while changing to another Pro look fails.
        eq(200, freeTv.route("PUT", "categories/general", Json.fields("announce", true)).code, "unrelated edit on downgraded category allowed");
        eq(402, freeTv.route("PUT", "categories/general", Json.fields("look", "terminal")).code, "switching to new Pro look still blocked on Free");
        eq(200, freeTv.route("PUT", "chips/rem_mail", Json.fields("text", "Check mail", "kind", "status")).code, "reminder chip works with >3 persisted controls");
        eq(402, freeTv.route("PUT", "chips/qc_l4", Json.fields("text", "Light 4", "kind", "control", "variant", "square")).code, "adding 5th control blocked");
        eq(200, freeTv.route("DELETE", "chips/qc_step", Json.fields()).code, "deleting step control allowed");
        eq(200, freeTv.route("DELETE", "chips/qc_l3", Json.fields()).code, "deleting excess control allowed");

        // PollResult preserves server-extended expires_in so slow checkouts don't trip local TV timeout.
        ProClient.PollResult pendingExt = ProClient.parsePollResult(Json.fields("status", "pending", "expires_in", 890));
        eq("pending", pendingExt.status, "poll pending");
        eq(890, pendingExt.expiresIn, "poll expires_in parsed");

        // TV UI helpers: every rail section resolves to a bundled MDI icon, and Pro upgrade headlines stay clean & URL-free.
        for (String sec : SettingsModel.SECTIONS) {
            check(Mdi.known(SettingsModel.sectionIcon(sec)), "section icon bundled: " + sec);
        }
        eq("Terminal is a Herald Pro Look",
                SettingsModel.proFeatureHeadline("Herald Pro required for the terminal look (https://herald.tbrkr.co)"),
                "friendly look headline");
        eq("Hi-Fi VFD is a Herald Pro Look",
                SettingsModel.proFeatureHeadline("Herald Pro required for the vfd look (https://herald.tbrkr.co)"),
                "vfd maps to Hi-Fi VFD");
        eq("Quick Controls is a Herald Pro Look",
                SettingsModel.proFeatureHeadline("Herald Pro required for the quick-controls look (https://herald.tbrkr.co)"),
                "quick-controls maps to Quick Controls");
        eq("Visual effects require Herald Pro",
                SettingsModel.proFeatureHeadline("Herald Pro required for advanced visual effects (https://herald.tbrkr.co)"),
                "visual effects headline");
        eq(true, SettingsModel.isProStyleField("blur"), "blur is Pro style field");
        eq(false, SettingsModel.isProStyleField("opacity"), "opacity is free");

        // Persisted license reloads offline across restart.
        ent.activate(goodTok);
        Entitlements reloaded = new Entitlements(licFile, pubDer);
        eq(true, reloaded.isPro(), "persisted license reloads offline");
        pass("pro entitlements: QrCode, ECDSA P-256 verification, unified admission, Free Look copy, downgrade safety, and offline unlock");
    }

    private static void pairingLayout(int sw, int sh, int[] body, int y, int w, int h, int[] xs) {
        PairingText.Layout layout = PairingText.layout(sw, sh);
        eq(Arrays.toString(body), Arrays.toString(layout.body), "pairing body");
        eq(xs.length, layout.boxes.length, "pairing box count");
        for (int i = 0; i < xs.length; i++)
            eq(Arrays.toString(new int[]{xs[i], y, w, h}), Arrays.toString(layout.boxes[i]), "pairing box " + i);
    }

    /** The QR code adds a column on the right and moves nothing in the text column. */
    private static void pairingWithQr(int sw, int sh, int side) {
        PairingText.Layout plain = PairingText.layout(sw, sh), both = PairingText.layout(sw, sh, true);
        eq(null, plain.qr, "no QR column by default");
        eq(plain.body[2], both.column, "text column width");
        eq(side, both.qr[2], "QR size");
        check(both.qr[2] / (37 + 8) >= 4, "at least 4 pixels for each module with its quiet zone");
        check(both.body[0] >= 0 && both.body[1] >= 0 && both.body[0] + both.body[2] <= sw
                && both.body[1] + both.body[3] <= sh, "inside the screen");
        check(both.qr[0] >= both.column && both.qr[0] + both.qr[2] < both.body[2] && both.qr[1] > 0
                && both.qr[3] >= both.qr[1] + both.qr[2]
                && both.qr[3] + PairingText.px(sh, 25) < both.body[3], "QR code and caption inside the window");
        int down = both.badgeY - plain.badgeY;
        for (int i = 0; i < 6; i++) {
            eq(plain.boxes[i][0] - plain.body[0], both.boxes[i][0] - both.body[0], "digit stays in its column");
            eq(plain.boxes[i][1] - plain.body[1] + down, both.boxes[i][1] - both.body[1], "digits move with the text");
            check(both.boxes[i][0] + both.boxes[i][2] < both.body[0] + both.qr[0], "digits clear of the QR code");
        }
        eq(plain.footerY + down, both.footerY, "footer moves with the text");
    }

    static Map<String,Object> speech(String request, String timing) {
        return Json.fields("request_id", request, "timing", timing);
    }

    static Map<String,Object> announcement(Map<String,Object> answer) {
        return Settings.object(answer.get("announce"), "announce");
    }

    static void spokenTruth() {
        Fake f = new Fake();
        check(!f.card("id", "plain").containsKey("announce"), "built-in defaults silent");
        f.settings.putCategory("general", Json.fields("announce", true));
        f.card("id", "inherited");
        check(f.accepted.spokenCard && f.accepted.text.equals("fixture"), "absent inherits");
        check(!f.card("id", "disabled", "announce", false).containsKey("announce"), "false overrides");
        f.settings.putCategory("general", Json.fields("announce", false));
        f.card("announce", true);
        eq("fixture", f.accepted.text, "true derives text");
        f.card("announce", Json.fields("text", "override", "volume", 23, "duck", true,
                "output", "speaker", "urgent", true, "chime", false));
        eq("override", f.accepted.text, "explicit speech");
        check(f.accepted.duck && f.accepted.urgent && !f.accepted.chime, "audio options");
        eq(23, f.accepted.volume("speaker", Json.fields()), "volume");
        eq("speaker", f.accepted.output, "output");
        for (Object invalid : new Object[]{null, 0, "false", List.of(), Json.fields("timing", "later"),
                Json.fields("url", "forbidden"), Json.fields("timing", null)})
            failure(() -> f.card("announce", invalid), 400, "bad announce");
        eq(3, f.admissions, "only requested speech queued");
    }

    static void spokenVectors() {
        String[][] vectors = {
                {"Garage door open", "Open for 20 minutes after dark.", "Garage door open. Open for 20 minutes after dark."},
                {"Open!", "Check now", "Open! Check now"}, {"  Front door  ", "\tunlocked \n", "Front door. unlocked"},
                {"", "Only message", "Only message"}, {"Only title", "   ", "Only title"},
                {"a".repeat(121), "Rest", "a".repeat(120) + ". Rest"},
                {"\u00a0Hi\u00a0", "", "\u00a0Hi\u00a0"},
                {"", "b".repeat(499) + "😀", "b".repeat(499)}, {"T", "c".repeat(1001), "T. " + "c".repeat(497)}};
        for (String[] v : vectors) eq(v[2], SpokenCards.spokenText(v[0], v[1]), "spoken vector");
        Fake f = new Fake();
        failure(() -> f.card("title", "", "image", Json.fields("key", "media"), "announce", true), 400, "text is empty");
        failure(() -> f.card("announce", Json.fields("text", "   ")), 400, "text is empty");
    }

    static void spokenTiming() {
        Fake f = new Fake();
        Map<String,Object> pending = f.card("id", "voice", "style", Json.fields("sound", "chime"), "announce", true);
        eq("pending_voice", pending.get("state"), "pending");
        eq(null, pending.get("reason"), "pending reason");
        eq(0, f.cards.rows().size(), "no early card");
        f.spokenJobs.get(0).show(f.cards, 12000);
        state(f, "voice", "showing", null);
        eq("none", f.cards.showing().get(0).spec.style.fields.get("sound"), "no second chime");
        eq(f.now + 15000, f.cards.showing().get(0).deadline, "voice length plus margin");
        Map<String,Object> immediate = f.card("id", "now", "category", "camera", "announce", Json.fields("timing", "now"));
        eq("showing", immediate.get("state"), "immediate");
        f.cards.delete("now");
        f.spokenJobs.get(1).show(f.cards, 100);
        check(!f.cards.delete("now"), "now job never reposts");
        eq(java.util.Set.of("ok", "id", "category", "state", "reason"), f.card("announce", false).keySet(), "plain keys");
    }

    static void spokenDuplicates() throws Exception {
        Fake f = new Fake();
        CountDownLatch go = new CountDownLatch(1);
        java.util.concurrent.Callable<Map<String,Object>> post = () -> {
            check(go.await(5, TimeUnit.SECONDS), "concurrent start");
            return f.card("announce", speech("once", "now"));
        };
        FutureTask<Map<String,Object>> a = new FutureTask<>(post), b = new FutureTask<>(post);
        daemon(a); daemon(b); go.countDown();
        Map<String,Object> first = a.get(5, TimeUnit.SECONDS), second = b.get(5, TimeUnit.SECONDS);
        check(announcement(first).containsKey("duplicate") != announcement(second).containsKey("duplicate"), "one duplicate");
        eq(announcement(first).get("job"), announcement(second).get("job"), "same job");
        f.attach();
        long before = f.events.latest();
        Map<String,Object> repeat = f.card("id", "other", "category", "media", "title", "changed", "announce", speech("once", "with_voice"));
        eq("once", repeat.get("id"), "original id");
        eq("general", repeat.get("category"), "original category");
        eq("showing", repeat.get("state"), "original decision");
        eq("queued", announcement(repeat).get("outcome"), "current job state");
        eq(before, f.events.latest(), "no update");
        eq(1, f.admissions, "one job"); eq(1, f.cards.rows().size(), "one card");
        eq("fixture", f.cards.showing().get(0).spec.title, "original title kept");
    }

    static Thread daemon(Runnable work) {
        Thread thread = new Thread(work);
        thread.setDaemon(true);
        thread.start();
        return thread;
    }

    static void spokenConflict() {
        Fake f = new Fake();
        f.announce(new AnnounceSpec(Json.fields("text", "audio only", "request_id", "audio"), f.settings));
        failure(() -> f.card("announce", speech("audio", "now")), 409, "request id conflict");
        eq(0, f.cards.rows().size(), "conflict has no card");
        f.card("announce", speech("card", "with_voice"));
        failure(() -> f.announce(new AnnounceSpec(Json.fields("text", "direct", "request_id", "card"), f.settings)),
                409, "request id conflict");
        f.settings.put(at("display.dnd", true));
        f.cards.tick();
        Map<String,Object> skipped = f.card("announce", speech("skipped_card", "with_voice"));
        eq("dnd", announcement(skipped).get("skipped"), "dnd skipped receipt");
        f.settings.put(at("display.dnd", false));
        f.cards.tick();
        failure(() -> f.announce(new AnnounceSpec(Json.fields("text", "direct", "request_id", "skipped_card"), f.settings)),
                409, "request id conflict");
        eq(2, f.admissions, "only originals queued");
    }

    static void spokenRefusal() throws Exception {
        Fake f = new Fake();
        f.quiet = true;
        Map<String,Object> answer = f.card("announce", speech("stable", "with_voice"));
        eq("stable", answer.get("id"), "unsupplied id uses request id");
        eq(Json.fields("ok", false, "status", 409, "error", "quiet hours"), announcement(answer), "audio refusal");
        eq(null, f.requestIds.find("stable"), "refusal not saved");
        eq("showing", answer.get("state"), "silent fallback posted");
        f.quiet = false;
        f.card("title", "retry", "announce", speech("stable", "now"));
        eq(1, f.cards.rows().size(), "retry updates one card");
        eq("retry", f.cards.showing().get(0).spec.title, "updated spec");
        eq("given", f.card("id", "given", "announce", speech("separate", "now")).get("id"), "supplied id wins");

        List<Map<String,Object>> rows = new ArrayList<>();
        for (int i = 0; i < 256; i++) rows.add(Json.fields("id", "r" + i, "job", "j" + i, "at", f.now, "state", "played"));
        Files.writeString(new File(f.directory, "request-ids.json").toPath(), Json.stringify(rows));
        f.restart();
        Map<String,Object> full = f.card("announce", speech("extra", "now"));
        eq(Json.fields("ok", false, "status", 429, "error", "too many request ids"), announcement(full), "full journal");
        eq("showing", full.get("state"), "fallback uses prepared state");
        eq(null, f.requestIds.find("extra"), "no 257th record");
    }

    static void spokenDecision() throws Exception {
        Fake cap = new Fake();
        cap.post("visible");
        for (int i = 0; i < 32; i++) cap.post("queued" + i);
        failure(() -> cap.card("announce", speech("overflow", "now")), 429, "too many cards");
        eq(null, cap.requestIds.find("overflow"), "no overflow record");
        eq(0, cap.admissions, "no overflow job");
        eq(33, cap.cards.rows().size(), "board intact");

        Fake store = new Fake();
        store.post("expired", "style", Json.fields("duration", 3));
        store.now += 3001;
        check(new File(store.directory, "request-ids.json.tmp").mkdir(), "block atomic store");
        failure(() -> store.card("announce", speech("new", "now")), 500, "store failed");
        eq(0, store.cards.showing().size(), "only expiry happened");
        state(store, "expired", "ended", "expired");
        eq(null, store.requestIds.find("new"), "no failed record");
        eq(0, store.admissions, "no failed job");
        check(!store.cards.delete("new"), "no leaked reservation");

        Fake frozen = new Fake();
        frozen.checking = () -> { frozen.screen = false; frozen.overlay = false; frozen.now += 20000; };
        long at = frozen.now;
        Map<String,Object> accepted = frozen.card("style", Json.fields("duration", 3), "announce", speech("frozen", "now"));
        eq("showing", accepted.get("state"), "prepared answer");
        eq(at + 3000, frozen.cards.showing().get(0).deadline, "deadline at prepare");
        eq("frozen", frozen.cards.showing().get(0).spec.id, "applied despite permission and screen changes");
        Map<String,Object> duplicate = frozen.card("announce", speech("frozen", "now"));
        eq("showing", duplicate.get("state"), "stored decision");
        eq(1, frozen.admissions, "one frozen job");

        Fake promotion = new Fake();
        promotion.settings.put(at("display.max_visible", 3));
        Map<String,Object> replace = Json.fields("stacking", "replace");
        promotion.post("X", "priority", "critical", "style", replace);
        promotion.post("Y", "style", replace);
        state(promotion, "Y", "queued", null);
        Map<String,Object> promoted = promotion.card("id", "X", "style", replace, "announce", speech("promotion", "now"));
        eq("ended", promoted.get("state"), "post-promotion state");
        eq("replaced", promoted.get("reason"), "post-promotion reason");
        eq(1, promotion.cards.showing().size(), "one visible before tick");
        eq("Y", promotion.cards.showing().get(0).spec.id, "promoted before tick");
        Map<String,Object> saved = promotion.card("announce", speech("promotion", "now"));
        eq("ended", saved.get("state"), "duplicate includes promotion");
        eq("replaced", saved.get("reason"), "duplicate includes reason");
    }

    static void spokenReservations() {
        Fake f = new Fake();
        f.card("id", "shared", "announce", true);
        f.card("id", "shared", "title", "newer", "announce", true);
        f.spokenJobs.get(0).show(f.cards, 100);
        eq(0, f.cards.showing().size(), "old generation inert");
        f.overlay = false;
        failure(() -> f.post("shared"), 409, "overlay not allowed");
        f.overlay = true;
        f.spokenJobs.get(1).show(f.cards, 100);
        eq("newer", f.cards.showing().get(0).spec.title, "refused post preserved newer reservation");
        f.card("id", "pending", "announce", true);
        check(f.cards.delete("pending") && !f.cards.delete("pending"), "pending-only delete");
        f.card("id", "shared", "announce", true);
        f.card("id", "other", "category", "media", "announce", true);
        eq(1, f.cards.clear(Json.fields("category", "general")), "category counts overlapping id once");
        f.post("both");
        f.card("id", "both", "announce", true);
        eq(2, f.cards.clear(Json.fields("all", true)), "all counts two distinct ids");
        Fake stop = new Fake();
        eq("pending_voice", stop.card("id", "stopping", "announce", true).get("state"), "pending before stop");
        stop.stop();
        check(!stop.cards.delete("stopping"), "stop dropped reservation");
        Fake update = new Fake();
        update.card("id", "same", "announce", true);
        update.post("same");
        update.spokenJobs.get(0).show(update.cards, 1);
        check(!update.cards.owns(update.spokenJobs.get(0).owned), "successful ordinary post superseded reservation");
    }

    static void spokenLifecycle() {
        Fake early = new Fake();
        early.card("id", "early", "style", Json.fields("duration", 3), "announce", true);
        early.failPreparation = true;
        early.playSpoken(0, 20000, false);
        eq(early.now + 3000, early.cards.showing().get(0).deadline, "normal fallback lifetime");
        early.attach();
        long cursor = early.events.latest();
        early.spokenJobs.get(0).end(early.cards, "error");
        early.accepted.endCard(early.cards, "error");
        state(early, "early", "showing", null);
        eq(cursor, early.events.latest(), "no second display or failure finalizer");

        Fake start = new Fake();
        start.card("id", "start", "announce", Json.fields("chime", false));
        start.playSpoken(0, 20000, true);
        eq(start.now + 23000, start.cards.showing().get(0).deadline, "no-chime attempted before start failure");
        eq(0L, start.since(0).stream().filter(row -> "card.updated".equals(((Map<?,?>)row).get("type"))).count(), "no retry");
        Fake denied = new Fake();
        denied.card("id", "denied", "announce", true);
        denied.overlay = false;
        denied.spokenJobs.get(0).show(denied.cards, 10000);
        denied.overlay = true;
        denied.spokenJobs.get(0).end(denied.cards, "error");
        check(!denied.cards.delete("denied"), "display denial consumes without throwing into playback");

        Fake stopped = new Fake();
        stopped.card("id", "now", "announce", Json.fields("timing", "now"));
        stopped.stop();
        state(stopped, "now", "ended", "stopped");
        stopped.card("id", "again", "announce", Json.fields("timing", "now"));
        stopped.post("again");
        stopped.stop();
        state(stopped, "again", "showing", null);

        Fake legacy = new Fake();
        AnnounceSpec direct = new AnnounceSpec(Json.fields("text", "direct", "card", Json.fields("title", "direct")), legacy.settings);
        direct.show(legacy.cards, 500);
        legacy.card("id", direct.card.id, "announce", true);
        direct.endCard(legacy.cards, "stopped");
        legacy.spokenJobs.get(0).show(legacy.cards, 10);
        check(legacy.cards.owns(legacy.spokenJobs.get(0).owned), "ordinary stop preserves a newer spoken reservation");

        Fake race = new Fake();
        race.card("id", "same", "announce", true);
        SpokenCards.JobCard a = race.spokenJobs.get(0);
        a.show(race.cards, 100);
        race.card("id", "same", "title", "B", "announce", true);
        SpokenCards.JobCard b = race.spokenJobs.get(1);
        a.end(race.cards, "stopped");
        eq(0, race.cards.showing().size(), "A removed");
        b.show(race.cards, 100);
        check(race.cards.owns(b.owned), "B reservation survived deferred stop");
        race.attach();
        cursor = race.events.latest();
        b.show(race.cards, 100);
        eq(cursor, race.events.latest(), "B shown only once");
        race.card("id", "cleared", "announce", true);
        race.cards.clear(Json.fields("all", true));
        race.spokenJobs.get(2).end(race.cards, "error");
        check(!race.cards.delete("cleared"), "no stale fallback after clear");
    }

    static void spokenLockOrder() throws Exception {
        Fake f = new Fake();
        f.post("sound", "style", Json.fields("sound", "chime"));
        CountDownLatch attached = new CountDownLatch(1), allowSound = new CountDownLatch(1);
        f.attaching = () -> {
            check(Thread.holdsLock(f.cards), "attach owns board");
            attached.countDown();
            try { check(allowSound.await(5, TimeUnit.SECONDS), "sound released"); }
            catch (InterruptedException e) { throw new AssertionError(e); }
        };
        FutureTask<Void> a = new FutureTask<>(() -> { f.attach(); return null; });
        daemon(a);
        check(attached.await(5, TimeUnit.SECONDS), "attaching");
        FutureTask<Map<String,Object>> b = new FutureTask<>(() -> f.card("id", "now", "category", "camera",
                "announce", Json.fields("timing", "now")));
        Thread poster = daemon(b);
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        try {
            while (poster.getState() != Thread.State.BLOCKED && System.nanoTime() < end) Thread.yield();
            eq(Thread.State.BLOCKED, poster.getState(), "now post waits for board held by attachment");
        } finally { allowSound.countDown(); }
        a.get(5, TimeUnit.SECONDS);
        eq("showing", b.get(5, TimeUnit.SECONDS).get("state"), "now post completed");
        eq(1, f.sounds, "sound admitted"); eq(1, f.admissions, "spoken job queued");
    }

    static void spokenRoutes() throws Exception {
        Fake f = new Fake();
        f.settings.putCategory("general", Json.fields("announce", true));
        Map<String,Object> wire = ok(f.route("POST", "cards", Json.fields("title", "network", "announce", true)));
        eq(java.util.Set.of("ok", "id", "category", "state", "reason", "announce"), wire.keySet(), "HTTP spoken envelope");
        eq(java.util.Set.of("ok", "job"), announcement(wire).keySet(), "accepted speech keys");
        Map<String,Object> cmd = MqttTopics.run("card", bytes("{\"title\":\"mqtt\",\"announce\":{ \"chime\":false }}"),
                f, f.settings, f.cards, f.chips, f.requestIds);
        eq(java.util.Set.of("cmd", "ok", "error", "announce"), cmd.keySet(), "MQTT spoken keys");
        eq(java.util.Set.of("ok", "job"), announcement(cmd).keySet(), "MQTT speech");
        eq(Json.fields("cmd", "notify", "ok", true, "error", null), MqttTopics.run("notify", bytes("notification"),
                f, f.settings, f.cards, f.chips, f.requestIds), "notify keys");
        eq("notification", f.accepted.text, "notify spoke category default");
        eq(Json.fields("cmd", "card", "ok", true, "error", null), MqttTopics.run("card",
                bytes("{\"title\":\"silent\",\"announce\":false}"), f, f.settings, f.cards, f.chips, f.requestIds), "silent MQTT");
        f.settings.put(at("compat.tvoverlay", Json.fields("enabled", true, "allowed", List.of("192.0.2.0/28"))));
        Compat compat = new Compat(f.settings, f.cards, f.chips, () -> f.now, f, f.requestIds, "device", "0.1.0");
        compatPost(compat, "/notify", Json.fields("title", "legacy", "announce", false), 200, "Notification received");
        eq("legacy", f.accepted.text, "compat inherits even if sender included false");
        compatReply(compat, "192.0.2.1", stream("POST /notify HTTP/1.1\r\nContent-Length: 1572865\r\n\r\n"),
                413, "body too large");
        eq(413, run(f.api, stream("POST /v1/cards HTTP/1.1\r\nContent-Length: 1572865\r\n\r\n")).code, "HTTP envelope");
    }

    static void spokenErrors() {
        Fake f = new Fake();
        failure(() -> f.card("title", "", "announce", null), 400, "empty card");
        failure(() -> f.card("announce", Json.fields("timing", "invalid", "text", 1)), 400, "bad announce");
        failure(() -> f.card("announce", Json.fields("text", "hi", "clip", "clip")), 400, "bad source");
        failure(() -> f.card("announce", Json.fields("audio", "")), 400, "bad audio");
        failure(() -> f.card("title", "", "image", Json.fields("key", "media"),
                "announce", Json.fields("request_id", ".")), 400, "bad request id");
        eq(0, f.admissions, "invalid structures never queued");
        eq(0, f.cards.clear(Json.fields("all", true)), "no card or reservation");
        failure(() -> new AnnounceSpec(Json.fields("text", "test", "card", Json.fields("id", "x", "title", "x")), f.settings),
                400, "bad card");
        f.card("announce", speech("queued", "with_voice"));
        Map<String,Object> playing = f.card("announce", speech("playing", "with_voice"));
        String job = (String)announcement(playing).get("job");
        f.requestIds.state("playing", job, "playing");
        f.restart();
        eq(0, f.cards.clear(Json.fields("all", true)), "restart lost reservations");
        eq(null, f.requestIds.find("queued"), "queued journal dropped");
        Map<String,Object> replay = f.card("announce", speech("playing", "now"));
        eq(Json.fields("ok", true, "job", job, "outcome", "interrupted", "duplicate", true),
                announcement(replay), "interrupted duplicate");
        eq("pending_voice", replay.get("state"), "original card answer after restart");
        check(!announcement(f.card("announce", speech("queued", "now"))).containsKey("duplicate"), "queued readmitted");
    }

    static void chipGroups() {
        List<Map<String, Object>> rows = new ArrayList<>();
        for (int i = 0; i < 7; i++) {
            rows.add(Json.fields("id", "left" + i, "position", i == 0 ? null : "top_left"));
            if (i < 2) rows.add(Json.fields("id", "right" + i, "position", "bottom_right"));
        }
        Map<String, ChipLayout.Group> groups = ChipLayout.groups(rows, "top_left");
        eq(List.of("top_left", "bottom_right"), new ArrayList<>(groups.keySet()), "position order");
        ChipLayout.Group left = groups.get("top_left");
        eq(5, left.visible.size(), "left visible");
        for (int i = 0; i < 5; i++) eq("left" + i, left.visible.get(i).get("id"), "row order");
        eq(2, left.hidden, "left overflow");
        eq(2, groups.get("bottom_right").visible.size(), "right visible");
        eq(0, groups.get("bottom_right").hidden, "right overflow");
    }

    static void chipPulses() {
        Fake f = new Fake();
        ChipPulse pulses = new ChipPulse();
        Runnable refresh = () -> pulses.update(ChipLayout.groups(f.chips.rows(), "top_left"), f.now);
        Map<String, Object> high = Json.fields("text", "open", "priority", "high", "expires", 3);
        f.chips.put("a", high);
        refresh.run();
        eq(f.now, pulses.start("a"), "created high");
        long first = f.now++;
        f.chips.put("b", Json.fields("text", "normal"));
        f.settings.putLook("custom", Json.fields("style", Json.fields()));
        refresh.run();
        eq(first, pulses.start("a"), "unrelated row and settings revision");
        eq(-1L, pulses.start("b"), "normal");
        f.chips.put("b", high);
        refresh.run();
        eq(f.now, pulses.start("b"), "promoted");
        for (String field : List.of("text", "icon", "color")) {
            high.put(field, field.equals("text") ? "closed" : field.equals("icon") ? "info" : "#123456");
            f.now++;
            f.chips.put("b", high);
            refresh.run();
            eq(f.now, pulses.start("b"), "high changed " + field);
        }
        long changed = f.now++;
        refresh.run();
        eq(changed, pulses.start("b"), "unchanged refresh");
        f.chips.delete("b");
        refresh.run();
        eq(-1L, pulses.start("b"), "forgot removed");
        f.chips.put("b", high);
        refresh.run();
        eq(f.now, pulses.start("b"), "recreated");
        for (int i = 0; i < 4; i++) f.chips.put("other" + i, high);
        refresh.run();
        eq(-1L, pulses.start("a"), "sixth high hidden");
        f.chips.delete("other3");
        refresh.run();
        eq(f.now, pulses.start("a"), "high newly visible");
        f.now += 4000;
        refresh.run();
        eq(-1L, pulses.start("a"), "forgot expired");
    }

    static void motionGeometry() {
        CardMotion.Frame corner = new CardMotion.Frame(713,37,320,180,1,0);
        CardMotion.Frame full = new CardMotion.Frame(0,0,1280,720,1,1);
        for (String preset : MotionPresets.TRANSITIONS.split(" ")) {
            for (boolean entering : new boolean[]{true,false}) {
                CardMotion.Frame edge = CardMotion.edge(corner,preset,entering,false);
                if (preset.startsWith("slide_left")) eq(393f,edge.x,preset);
                if (preset.startsWith("slide_right")) eq(1033f,edge.x,preset);
                if (preset.startsWith("slide_bottom")) eq(217f,edge.y,preset);
                if (preset.startsWith("slide_top") || preset.startsWith("slide_auto")) eq(-143f,edge.y,preset);
                eq(preset.contains("fade") ? 0f : 1f,edge.opacity,preset);
                if (preset.startsWith("grow")) eq(entering, edge.width < corner.width,preset);
                if (preset.startsWith("shrink")) eq(entering, edge.width > corner.width,preset);
            }
        }
        for (String preset : new String[]{"morph","morph_fade","fade"}) {
            for (float t : new float[]{.25f,.5f,.75f}) {
                CardMotion.Frame mid = CardMotion.resize(corner,full,preset,t);
                CardMotion.Frame reverse = CardMotion.resize(mid,corner,preset,0);
                eq(true,reverse.sameGeometry(mid),"no jump on reversing resize");
                eq(mid.opacity,reverse.opacity,"no brightness jump");
                CardMotion.Frame again = CardMotion.resize(reverse,corner,preset,.25f);
                eq(true,CardMotion.resize(again,full,preset,0).sameGeometry(again),"second reversal");
                eq(true,CardMotion.resize(again,corner,preset,1).sameGeometry(corner),"compact endpoint");
            }
        }
        eq(12f,CardMotion.tickerOffset(150,100,10,1900,CardMotion.tickerEmPerSecond("slow")),"slow ticker");
        eq(27f,CardMotion.tickerOffset(150,100,10,1900,CardMotion.tickerEmPerSecond("fast")),"fast ticker");
        eq(0f,CardMotion.tickerOffset(100,100,10,2000,CardMotion.tickerEmPerSecond("normal")),"exact fit stays still");
        eq(0f,CardMotion.tickerOffset(101,100,10,900,CardMotion.tickerEmPerSecond("normal")),"starts with a reading pause");
        eq(18f,CardMotion.tickerOffset(101,100,10,1900,CardMotion.tickerEmPerSecond("normal")),"one pixel overflow moves at 1.8 em/s");
        eq(0f,CardMotion.tickerOffset(150,100,10,10900,CardMotion.tickerEmPerSecond("normal")),"seamless next copy");
        eq(0f,CardMotion.tickerOffset(101,102,10,1900,CardMotion.tickerEmPerSecond("normal")),"resized viewport fits");
        int[][] origins = new int[2][2];
        CardFrame.place("bottom",1920,1080,new int[][]{{1920,64},{480,80}},
                new boolean[]{true,false},16,new int[][]{{0,0,0,0},{4,4,4,4}},origins,new int[]{0,3});
        eq(1016,origins[0][1],"bottom banner touches the last screen pixel");
        eq(920,origins[1][1],"stack gap is independent of screen edge margin");
        pass("motion directions, opacity, interrupted resize and endpoint geometry");
    }

    static void builtinLooks() throws IOException {
        Fake f = new Fake();
        List<Map<String, Object>> expected = List.of(
                Json.fields("layout", "card", "corner", "small", "border", "none", "border_color", "#FFFFFF",
                        "shadow", "soft", "glow", "none", "accent_style", "bar",
                        "background", "#000000", "opacity", 90, "title_color", "#FFFFFF",
                        "text_color", "#FFFFFF", "title_weight", "bold", "label", "none"),
                Json.fields("layout", "card", "corner", "large", "border", "thin", "border_color", "#646E80",
                        "shadow", "soft", "glow", "none", "accent_style", "badge",
                        "background", "#1B202A", "opacity", 75, "title_color", "#FFFFFF",
                        "text_color", "#FFFFFF", "title_weight", "bold", "label", "none"),
                Json.fields("layout", "text", "corner", "none", "border", "none", "border_color", "#FFFFFF",
                        "shadow", "none", "glow", "none", "accent_style", "dot",
                        "background", "#000000", "opacity", 0, "title_color", "#FFFFFF",
                        "text_color", "#FFFFFF", "title_weight", "bold", "label", "none"),
                Json.fields("layout", "strip", "placement", "top", "size", "full", "edge_margin", 0, "corner", "none",
                        "border", "none", "border_color", "#FFFFFF", "shadow", "soft",
                        "glow", "none", "accent_style", "underline", "background", "#0F131B",
                        "opacity", 90, "title_color", "#FFFFFF", "text_color", "#FFFFFF",
                        "title_weight", "bold", "label", "none"),
                Json.fields("layout", "card", "placement", "center", "size", "large", "text_size", "large",
                        "corner", "medium", "border", "thick", "border_color", "#FF5C5C",
                        "shadow", "strong", "glow", "border", "accent_style", "badge",
                        "background", "#6E1117", "opacity", 95, "title_color", "#FFFFFF",
                        "text_color", "#FFE8E8", "title_weight", "bold", "label", "category"),
                Json.fields("layout", "pill", "placement", "top", "size", "medium", "corner", "pill",
                        "border", "thin", "border_color", "#3C4352", "shadow", "soft",
                        "glow", "none", "accent_style", "badge", "background", "#171A21",
                        "opacity", 85, "title_color", "#FFFFFF", "text_color", "#FFFFFF",
                        "title_weight", "bold", "label", "none"));
        expected.get(1).putAll(Json.fields("blur", "soft", "surface", "gradient",
                "button_background", "#2B3342", "button_text_color", "#E3EAF4",
                "button_focus_background", "#EEF4FF", "button_focus_text_color", "#141923",
                "chip_focus_background", "#2B384B", "chip_focus_text_color", "#F2F7FF", "chip_focus_border_color", "#9EC7FF"));
        expected.get(2).putAll(Json.fields("transition_in", "fade", "transition_out", "fade"));
        expected.get(3).putAll(Json.fields("transition_in", "slide_top", "transition_out", "slide_top",
                "chip_shape", "rectangle", "chip_padding", "compact"));
        expected.get(4).putAll(Json.fields("surface", "radial", "backdrop_color", "#1A0406", "backdrop_opacity", 15,
                "edge_glow", "frame",
                "button_style", "solid", "button_shape", "pill",
                "button_background", "#470B10", "button_text_color", "#FFDCDC",
                "button_focus_background", "#FFF6F6", "button_focus_text_color", "#5C0A11",
                "chip_focus_background", "#FFF2F2", "chip_focus_text_color", "#5C0A11", "chip_focus_border_color", "#FF8080",
                "chip_tooltip_background", "#3D0A0E", "chip_tooltip_text_color", "#FFE8E8"));
        expected.get(5).putAll(Json.fields("surface", "tinted",
                "chip_shape", "pill", "chip_padding", "compact",
                "button_shape", "pill", "button_background", "#282D38", "button_text_color", "#E4E8F0",
                "button_focus_background", "#FFFFFF", "button_focus_text_color", "#14171E",
                "chip_focus_background", "#FFFFFF", "chip_focus_text_color", "#14171E", "chip_focus_border_color", "#FFFFFF"));
        String[] ids = "classic glass minimal banner alert pill paper-note night-shift on-air viewport terminal daylight spotlight turntable ember editorial chyron ambient-glow blueprint swiss terracotta subtitle vfd quick-controls pit-lane pink-press lunar-tide mint-grid northern-lights marquee prism after-rain golden-hour ridgeline soundcheck atlas orbit weave aurora-glass tidal-glass fluted-glass glass-orchid liquid-pearl levitate fanfare porcelain index canopy whisper stereo odeon koi departures aperture bonbon extra-life cutout louver form-club thread sidecar proof lowlight bookmark selvedge mist terrazzo reserve cove sprint cobalt halftone fringe satsuma".split(" ");
        List<?> rows = (List<?>) ok(f.route("GET", "looks", Json.fields())).get("looks");
        eq(ids.length, rows.size(), "all built-in Looks");
        for (int i = 0; i < ids.length; i++) {
            Map<String, Object> row = Settings.object(rows.get(i), "look");
            eq(ids[i], row.get("id"), "built-in order");
            eq(true, row.get("builtin"), "read-only");
            Map<String,Object> overrides = Settings.object(row.get("style"), "style");
            if (i < expected.size()) eq(Json.parse(Json.stringify(expected.get(i))), overrides, "exact original override map");
            else if (ids[i].equals("ambient-glow")) {
                eq("edge_glow", overrides.get("layout"), "ambient-glow layout");
                eq("frame", overrides.get("edge_glow"), "ambient-glow edge_glow");
            } else {
                List<String> nonAmbient = new ArrayList<>();
                for (int j = expected.size(); j < ids.length; j++) if (!ids[j].equals("ambient-glow")) nonAmbient.add(ids[j]);
                int pos = nonAmbient.indexOf(ids[i]);
                eq(List.of("outline", "raised", "underline",
                        "solid", "outline", "solid", "solid", "solid", "outline", "underline", "solid",
                        "outline", "solid", "solid", "outline", "outline", "solid",
                        "solid", "solid", "raised", "solid", "glass", "neon", "cut", "keycap", "ticket",
                        "glass", "neon", "ticket", "keycap", "cut", "glass",
                        "glass", "glass", "glass", "glass", "glass",
                        "solid", "raised", "solid", "solid", "solid", "raised", "outline", "solid",
                        "solid", "solid", "raised", "raised", "solid", "solid", "outline",
                        "outline", "solid", "outline", "outline", "outline", "solid", "solid", "solid",
                        "underline", "solid", "solid", "outline", "outline", "solid", "solid").get(pos),
                        overrides.get("button_style"), "new Look finish for " + ids[i]);
            }
            Map<String, Object> fields = Json.parse(Json.stringify(f.settings.resolve("general", ids[i], null).fields));
            overrides.forEach((key, value) -> eq(value, fields.get(key), key));
        }
        for (String key : MotionPresets.OPTIONS.keySet()) {
            for (String value : MotionPresets.OPTIONS.get(key).toString().split(" "))
                eq(value, f.settings.resolve("general", Json.fields(key, value)).fields.get(key), key);
        }
        eq("normal", f.settings.effective("general").get("ticker_speed"), "previous ticker pace by default");
        f.settings.putLook("slow_news", at("style.ticker_speed", "slow"));
        f.settings.putCategory("general", Json.fields("look", "slow_news"));
        f.restart();
        eq("slow", f.settings.resolve("general", "on-air", null).fields.get("ticker_speed"), "On Air inherits saved pace");
        eq("fast", f.settings.resolve("general", "on-air", Json.fields("ticker_speed","fast")).fields.get("ticker_speed"), "per-card rate override");
        f.settings.putLook("old_motion", at("style.animation", "none"));
        f.settings.putCategory("general", Json.fields("look", "old_motion", "style", Json.fields("transition_in", "grow")));
        f.restart();
        eq("grow", f.settings.effective("general").get("transition_in"), "new category beats legacy Look");
        eq("none", f.settings.resolve("general", "old_motion", null).fields.get("transition_in"), "legacy request Look wins");
        eq("fade", f.settings.resolve("general", Json.fields("animation", "fade")).fields.get("transition_in"), "legacy card wins");
        eq("shrink", f.settings.resolve("general", Json.fields("animation", "none", "transition_in", "shrink")).fields.get("transition_in"), "explicit arrival wins in same layer");
        f.settings.putCategory("general", at("style.transition_in", null));
        eq("none", f.settings.effective("general").get("transition_in"), "cleared override inherits");
        eq(Json.fields("animation", "none"), f.settings.look("old_motion").style, "legacy sparse round trip");
        f.settings.putLook("night_shift", at("style.button_focus_background", "#FFFFFF"));
        f.settings.putCategory("reminder", Json.fields("look", "night_shift"));
        f.settings.put(at("ntfy.topics", List.of(Json.fields("topic", "porch", "look", "night-shift"))));
        f.restart();
        eq("#FFFFFF", f.settings.effective("reminder").get("button_focus_background"), "existing custom palette survives restart");
        eq("raised", f.settings.resolve("reminder", "night-shift", null).fields.get("button_style"), "built-in uses separate id");
        eq("solid", f.settings.resolve("reminder", "night-shift", Json.fields("button_style", "solid")).fields.get("button_style"), "request overrides Look finish");
    }

    static void lookPrecedence() {
        Settings s = new Fake().settings;
        s.putCategory("alarm", Json.fields("style", Json.fields("corner", "pill", "opacity", 20, "accent", "#ABCDEF")));
        Map<String, Object> doc = Json.fields("category", "alarm", "title", "Alarm", "look", "classic",
                "style", Json.fields("icon", "bell"), "icon", "emoji:🔔");
        Map<String, Object> fields = new CardSpec(doc, s).style.fields;
        Map<String, Object> expected = Json.fields("layout", "card", "placement", "center", "size", "large",
                "text_size", "large", "background", "#000000", "opacity", 90, "corner", "small", "border", "none",
                "glow", "none", "label", "none", "accent_style", "bar", "icon", "emoji:🔔", "accent", "#ABCDEF");
        expected.forEach((key, value) -> eq(value, fields.get(key), key));
        eq(20, s.effective("alarm").get("opacity"), "request did not change category");
        doc.put("style", Json.fields("background", "#123456"));
        eq("#123456", new CardSpec(doc, s).style.fields.get("background"), "request style beats request look");
    }

    static void lookLifecycle() throws IOException {
        Fake f = new Fake();
        for (int i = 30; i >= 0; i--) ok(f.route("PUT", "looks/x" + i, Json.fields("style", Json.fields())));
        ok(f.route("PUT", "looks/custom", Json.fields("style", Json.fields("size", "full"))));
        Map<String, Object> patch = Json.fields("name", "Den", "style", Json.fields("border", "thick"));
        Map<String, Object> expected = Json.fields("id", "custom", "name", "Den", "style", patch.get("style"), "builtin", false);
        eq(Json.fields("ok", true, "look", expected), ok(f.route("PUT", "looks/custom", patch)), "replace at capacity");
        ok(f.route("PUT", "categories/general", Json.fields("look", "custom")));
        ok(f.route("PUT", "settings", at("display.chip_look", "custom")));
        f.restart();
        List<?> looks = (List<?>) ok(f.route("GET", "looks", Json.fields())).get("looks");
        eq(32 + Look.BUILTIN_IDS.size(), looks.size(), "capacity");
        eq(expected, looks.get(Look.BUILTIN_IDS.size()), "custom rows sorted after built-ins");
        eq("x10", Settings.object(looks.get(Look.BUILTIN_IDS.size() + 3), "look").get("id"), "lexical order");
        eq("thick", f.settings.effective("general").get("border"), "category uses saved look");
        eq("medium", f.settings.chipVisual(null).get("size"), "replaced style fell back to base");
        eq("thick", f.settings.chipVisual(null).get("border"), "display uses saved look");
        int revision = f.settings.revision();
        long seq = f.events.latest();
        eq(Json.fields("ok", true), ok(f.route("DELETE", "looks/custom", Json.fields())), "delete");
        eq(revision + 1, f.settings.revision(), "atomic repair");
        eq(seq + 1, f.events.latest(), "one repair event");
        f.restart();
        eq("glass", f.settings.categories().get(0).get("look"), "saved category fallback");
        eq("glass", f.settings.display().get("chip_look"), "saved display fallback");
        check(!f.settings.hasLook("custom"), "look removed");
    }

    static void lookField(Fake f, String key, Map<String, Object> patch, String field) throws IOException {
        Reply reply = f.route("PUT", "looks/" + key, patch);
        error(reply, 400, "bad settings");
        eq(field, Json.parse(reply.body).get("field"), "look field");
    }

    static void lookErrors() throws IOException {
        Fake f = new Fake();
        Map<String, Object> empty = Json.fields("style", Json.fields());
        String boundary = "a".repeat(32);
        ok(f.route("PUT", "looks/" + boundary, empty));
        eq(boundary, f.settings.look(boundary).name, "name defaults to id");
        eq(Look.BASE, f.settings.chipVisual(boundary), "empty override");
        lookField(f, boundary + "a", Json.fields(), "id");
        lookField(f, "BAD", Json.fields(), "id");
        for (String id : Look.BUILTIN_IDS) {
            error(f.route("PUT", "looks/" + id, Json.fields()), 409, "built-in look");
            error(f.route("DELETE", "looks/" + id, Json.fields()), 409, "built-in look");
        }
        error(f.route("GET", "looks/foo", empty), 405, "method not allowed");
        error(f.route("PUT", "looks", empty), 405, "method not allowed");
        error(f.route("DELETE", "looks/missing", empty), 404, "unknown look");
        Reply invalid = f.route("DELETE", "looks/.bad", empty);
        error(invalid, 400, "bad settings");
        eq("id", Json.parse(invalid.body).get("field"), "bad delete id");
        lookField(f, "foo", Json.fields("other", true, "name", false), "look.other");
        lookField(f, "foo", Json.fields("name", ""), "look.name");
        lookField(f, "foo", Json.fields("name", "😀".repeat(41)), "look.name");
        ok(f.route("PUT", "looks/foo", Json.fields("name", "😀".repeat(40), "style", Json.fields())));
        lookField(f, "foo", Json.fields(), "look.style");
        lookField(f, "foo", Json.fields("style", null), "look.style");
        lookField(f, "foo", Json.fields("style", List.of()), "look.style");
        lookField(f, "foo", at("style.accent", "#ABCDEF"), "look.style.accent");
        lookField(f, "foo", at("style.corner", "round"), "look.style.corner");
        for (int i = 0; i < 30; i++) f.settings.putLook("cap" + i, empty);
        lookField(f, "extra", Json.fields(), "look.style");
        error(f.route("PUT", "looks/extra", empty), 409, "too many looks");
        error(f.route("POST", "cards", Json.fields("title", "Hi", "look", "absent", "style", false)), 400, "bad look");
        error(f.route("POST", "cards", Json.fields("title", "Hi", "look", "absent", "priority", false)), 400, "bad priority");
        error(f.route("PUT", "chips/new", Json.fields("text", "Hi", "look", "absent")), 400, "bad look");
        Settings failing = new Settings("TV", f.settingsJson, doc -> { throw new Api.Failure(500, "settings store failed"); }, f.events);
        Map<String, Object> before = failing.document();
        failure(() -> failing.deleteLook("foo"), 500, "settings store failed");
        failure(() -> failing.putLook("foo", empty), 500, "settings store failed");
        eq(before, failing.document(), "failed saves preserve full document");
    }

    static void lightAndButtons() throws IOException {
        Fake f = new Fake();
        Entitlements tier = Entitlements.memory(false);
        f.settings.setEntitlements(tier);
        f.chips.setEntitlements(tier);
        eq(0, SurfaceDetails.period("normal", false), "disabled animations");
        eq(0, SurfaceDetails.period("still", true), "static");
        eq(6500, SurfaceDetails.period("normal", true), "normal loop");
        eq(13000, SurfaceDetails.period("slow", true), "slow loop");
        eq("none", f.settings.effective("general").get("background_effect"), "opt in only");
        eq("still", f.settings.effective("general").get("effect_motion"), "defaults to still");
        ok(f.route("POST", "cards", Json.fields("title", "Reset", "style", SurfaceDetails.CARD)));
        for (String s : Style.FREE_BUTTONS.split(" ")) {
            Map<String,Object> face = Json.fields("button_style", s);
            ok(f.route("POST", "cards", Json.fields("title", "A", "style", face)));
            eq(face, Entitlements.stripProStyleKeys(face), "existing buttons remain free");
            eq(face, Entitlements.freeOverrides(face), "preserve Free buttons");
        }
        eq("auto", f.settings.effective("general").get("effect_color"), "original main tones");
        eq("auto", f.settings.effective("general").get("effect_highlight_color"), "original highlights");
        eq(0xffacdef1, SurfaceDetails.color("auto", 0xffacdef1), "default palette");
        eq(0x00112233, SurfaceDetails.color("#00112233", 0xffffffff), "zero alpha is not Auto");
        eq(0x4077ccaa, SurfaceDetails.color("#4077CCAA", 0), "alpha first");
        eq(0xff66aabb, SurfaceDetails.color("#66AaBb", 0), "opaque tint");
        Map<String,Object> one = Json.fields("effect_motion","slow", "effect_strength",70, "background_effect","ripples", "effect_scale",120,
                "effect_color","#0099CC", "effect_highlight_color","#80ABCDEF");
        for (String key : one.keySet()) {
            check(SettingsModel.isProStyleField(key), "marked as Pro " + key);
            Map<String,Object> card = Json.fields(key, one.get(key));
            eq(402, f.route("POST", "cards", Json.fields("title","A","style",card)).code, "paid effect " + key);
            eq(402, f.route("PUT", "categories/general", Json.fields("style",card)).code, "category " + key);
            eq(402, f.route("PUT", "looks/sample", Json.fields("style",card)).code, "paid Look " + key);
            eq(400, f.route("PUT", "chips/x", Json.fields("text","Test","style",card)).code, "card only " + key);
        }
        pass("card-only light defaults, disabled motion, categories and overrides, four existing Free finishes");
        CardSpec blank = new CardSpec(Json.fields("title","Test"), f.settings);
        String[] ids = {"northern-lights","marquee","prism","after-rain","golden-hour",
                "ridgeline","soundcheck","atlas","orbit","weave","aurora-glass",
                "tidal-glass","fluted-glass","glass-orchid","liquid-pearl","levitate"};
        String[] effects = {"aurora","chase","prism","rain","bokeh",
                "landscape","equalizer","contours","orbit","weave","aurora_glass",
                "ripples","fluted","bloom","liquid","layers"};
        String[] shapes = {"glass","neon","cut","keycap","ticket",
                "glass","neon","ticket","keycap","cut","glass",
                "glass","glass","glass","glass","glass"};
        for (int i = 0; i < ids.length; i++) {
            String id = ids[i];
            Look preset = Look.builtin(id);
            check(Entitlements.isProBuiltinLook(id), id + " is Pro");
            Look.validate("copy", Json.fields("style",preset.style), "look");
            eq(effects[i], blank.preview(preset).style.fields.get("background_effect"), id + " effect preview");
            eq(shapes[i], blank.preview(preset).style.fields.get("button_style"), id + " buttons preview");
            eq(402, f.route("POST","cards",Json.fields("title","A","look",id)).code, id + " named");
            eq(402, f.route("PUT","chips/test",Json.fields("text","A","look",id)).code, id + " chip");
            Map<String,Object> face = Json.fields("button_style",shapes[i]);
            eq(402, f.route("POST","cards",Json.fields("title","A","style",face)).code, "button alone");
            // Re-saving an existing paid finish is permitted on Free. Exercise a new Look each time.
            eq(402, f.route("PUT","looks/fresh",Json.fields("style",face)).code, "persisted button");
            eq(402, f.route("PUT","categories/general",Json.fields("style",face)).code, "category button");
            eq(Json.fields(), Entitlements.stripProStyleKeys(face), "remove paid finish");
            tier.setPlayPro(true);
            // Replace the same two previews so this catalog sweep stays below the 32-card limit.
            ok(f.route("POST","cards",Json.fields("id","named","title","A","look",id)));
            ok(f.route("POST","cards",Json.fields("id","finish","title","A","style",face)));
            ok(f.route("PUT","looks/test",Json.fields("style",preset.style)));
            ok(f.route("PUT","categories/general",Json.fields("look","test")));
            eq(shapes[i], f.settings.effective("general").get("button_style"), "paid face");
            tier.setPlayPro(false);
            eq("solid", f.settings.effective("general").get("button_style"), "no paid face");
            eq("none", f.settings.effective("general").get("background_effect"), "no paid light");
            eq(shapes[i], f.settings.look("test").style.get("button_style"), "stored style survives downgrade");
        }
        tier.setPlayPro(true);
        eq("glass", f.settings.effective("general").get("button_style"), "upgrade restores finish");
        eq("layers", f.settings.effective("general").get("background_effect"), "upgrade restores light");
        ok(f.route("PUT", "looks/recolor", Json.fields("style", one)));
        ok(f.route("PUT", "categories/general", Json.fields("look","recolor")));
        for (String key : List.of("effect_color", "effect_highlight_color")) {
            eq(one.get(key), f.settings.effective("general").get(key), "custom ink");
            tier.setPlayPro(false);
            eq("auto", f.settings.effective("general").get(key), "strip paid ink");
            tier.setPlayPro(true);
            eq(one.get(key), f.settings.effective("general").get(key), "restore ink");
            for (String bad : List.of("none", "#fff", "#12xz34", "rgba(1,2,3,1)", "#123456789"))
                lookField(f, "test", at("style." + key, bad), "look.style." + key);
        }
        pass("two independent Pro effect colors, alpha, Auto, invalid overrides and Free fallback");
        for (Object invalid : List.of(10, 21, 55, 99, 110, true, "80", 40.5))
            lookField(f, "test", at("style.effect_strength",invalid), "look.style.effect_strength");
        for (String key : List.of("effect_motion","background_effect","button_style"))
            lookField(f, "test", at("style." + key,"other"), "look.style." + key);
        eq(120, f.settings.effective("general").get("effect_scale"), "restore edited size");
        tier.setPlayPro(false);
        eq(100, f.settings.effective("general").get("effect_scale"), "Free glass size");
        tier.setPlayPro(true);
        for (int size = 40; size <= 600; size += 10) {
            ok(f.route("PUT","looks/size",Json.fields("style",Json.fields("background_effect","layers","effect_scale",size))));
            eq(size, f.settings.look("size").style.get("effect_scale"), "saved glass size");
        }
        for (Object bad : List.of(30, 71, 85, 131, 610, -1, "90", false, 110.5))
            lookField(f, "test", at("style.effect_scale",bad), "look.style.effect_scale");
        for (String key : List.of("effect_x", "effect_y", "pattern_x", "pattern_y")) {
            for (Object bad : List.of(-2, 101, "0", false, 0.5))
                lookField(f, "test", at("style." + key, bad), "look.style." + key);
            eq("Auto", SettingsModel.fieldValue(key, -1), "original pivot");
            eq("0%", SettingsModel.fieldValue(key, 0), "zero is an explicit edge");
        }
        for (Object bad : List.of(-1, 30, 95, 610, true, "80"))
            lookField(f, "test", at("style.pattern_scale", bad), "look.style.pattern_scale");
        lookField(f, "test", at("style.pattern_mode", "invalid"), "look.style.pattern_mode");
        Map<String,Object> layout = Json.fields("background_effect", "orbit", "effect_x", 50, "effect_y", 50,
                "effect_scale", 600, "pattern", "custom", "pattern_mode", "single", "pattern_x", 0,
                "pattern_y", 100, "pattern_scale", 40);
        ok(f.route("PUT", "looks/compose", Json.fields("style", layout)));
        for (String k : layout.keySet()) eq(layout.get(k), f.settings.look("compose").style.get(k), k);
        SurfaceDetails.Placement pos = new SurfaceDetails.Placement(layout, "effect");
        eq(300f, pos.x(600, 516), "center effect");
        eq(100f, pos.y(200, 65), "center effect vertically");
        eq(6f, pos.scale, "largest zoom");
        SurfaceDetails detail = new SurfaceDetails(layout, 1080, -1, 0, 255);
        eq(true, detail.single, "single motif");
        eq(0f, detail.placement.x(600, 18), "left edge");
        eq(200f, detail.placement.y(200, 18), "bottom edge");
        eq(54, detail.step, "scale leaves texture allocation unchanged");
        eq(840f, SurfaceDetails.pivotX("equalizer", 1000), "position the tall bars");
        eq(86f, SurfaceDetails.pivotY("equalizer", 1000, 100), "bars cross the anchor");
        eq(800f, SurfaceDetails.pivotX("prism", 1000), "position the prism facets");
        eq(43f, SurfaceDetails.pivotY("prism", 1000, 100), "prism center");
        eq(620f, SurfaceDetails.pivotX("chase", 1000), "marquee glow at rest");
        eq(0f, SurfaceDetails.pivotY("chase", 1000, 100), "marquee glow at the top");
        eq(51.84f, SurfaceDetails.pivotY("bloom", 480, 300), "automatic natural center");
        eq(75f, SurfaceDetails.pivotY("layers", 900, 150), "short card");
        pos = new SurfaceDetails.Placement(Json.fields("effect_y", -1), "effect");
        eq(false, pos.edited(), "explicit Auto has no transform");
        eq(15f, pos.y(200, 15), "original vertical pivot");
        eq(List.of(-1,0,25,50,71,75,100), SettingsModel.artworkStops("pattern_y",71), "retain current position");
        eq(List.of(-1,0,25,50,75,100), SettingsModel.artworkStops("effect_x",50), "no duplicate center");
        eq(List.of(40,50,100,130,150,200,300,360,400,600),
                SettingsModel.artworkStops("effect_scale",130), "include fill size and current zoom");
        eq(List.of(), SettingsModel.artworkStops("title_text_scale",100), "other settings stay independent");
        pass("moving and resizing artwork, automatic axes, single patterns, restored Pro setting");
    }

    static void surfaceDetails() throws IOException {
        Map<String,Object> paid = Json.fields("pattern", "dots", "pattern_spacing", "wide",
                "pattern_color", "#8055CC99", "pattern_opacity", 20, "stripe", "top",
                "stripe_width", "double", "stripe_color", "#FFAACC");
        String mask = "pt1:" + "1b".repeat(144);
        paid.put("pattern_tile", mask);
        SurfaceDetails tile = new SurfaceDetails(Json.fields("pattern", "custom", "pattern_tile", mask),
                1080, 0xfffedcba, 0xff000000, 255);
        eq(54, tile.step, "normal tile repeat");
        for (int i = 0; i < 24*24; i++) eq(i%4, tile.inkAt(i%24,i/24), "two bits per pixel, high bits first");
        SurfaceDetails sample = new SurfaceDetails(Json.fields("pattern", "custom"), 720, 0, 0, 255);
        eq(2, sample.inkAt(11, 11), "default kite center");
        eq(0, sample.inkAt(0, 0), "clear corners");
        check(!SurfaceDetails.enabled(SurfaceDetails.DEFAULTS), "neutral look allocates no pattern");
        SurfaceDetails d = new SurfaceDetails(paid, 1080, 0xfffedcba, 0xff000000, 255);
        eq(43, d.step, "wide repeat");
        eq(1, d.line, "line weight");
        eq(3, d.stripeWidth, "fine double line");
        check(d.twice, "double line");
        eq(0x1A55CC99, d.patternColor, "pattern opacity multiplies ARGB alpha");
        eq(0xffffaacc, d.stripeColor, "explicit edge color");
        d = new SurfaceDetails(SurfaceDetails.DEFAULTS, 2160, 0xffedddbc, 0xfff2f4f7, 128);
        eq(54, d.step, "4K default pitch");
        eq(3, d.line, "4K line weight");
        eq(0x13000000, d.patternColor, "dark ink on light color");
        eq(0x80edddbc, d.stripeColor, "auto stripe follows accent and opacity");
        eq(0x26ffffff, new SurfaceDetails(SurfaceDetails.DEFAULTS, 720, 0, 0xff121329, 255).patternColor,
                "light ink on dark color");
        pass("surface patterns: TV-relative geometry, auto contrast and alpha composition");

        Fake f = new Fake();
        Entitlements tier = Entitlements.memory(false);
        f.settings.setEntitlements(tier);
        f.chips.setEntitlements(tier);
        eq(74, Look.BUILTIN_IDS.size(), "new Looks added to existing list");
        eq(10, Entitlements.FREE_LOOKS.size(), "preserves all ten Free Looks");
        // Verify all 15 second-set sculpted Pro Looks, DrawLists, Cobalt #B73520 recolor, and collision migration
        List<String> secondSetIds = List.of(
                "thread", "sidecar", "proof", "lowlight", "bookmark",
                "selvedge", "mist", "terrazzo", "reserve", "cove",
                "sprint", "cobalt", "halftone", "fringe", "satsuma");
        for (String sid : secondSetIds) {
            Look sl = Look.builtin(sid);
            check(sl != null, "missing second-set Look " + sid);
            check(Entitlements.isProBuiltinLook(sid), sid + " is Pro");
            check(LookMotif.isActive(sl.style), sid + " has active motif");
            Look.validate("copy_" + sid.replace('-', '_'), Json.fields("style", sl.style), "look");
            eq(402, f.route("POST", "cards", Json.fields("title", "A", "look", sid)).code, "Free refused Pro Look " + sid);
            eq(402, f.route("PUT", "chips/paid_" + sid, Json.fields("text", "A", "look", sid)).code, "Free refused Pro chip Look " + sid);
            LookMotif.DrawList cardDl = LookMotif.buildCard(LookMotif.MotifPalette.resolve(sl.style, "#4FC3F7", false), sl.style, 580f, 240f, new LookMotif.LiveLevel(70, true, false));
            LookMotif.DrawList chipDl = LookMotif.buildChip(LookMotif.MotifPalette.resolve(sl.style, "#4FC3F7", true), sl.style, 220f, 56f, new LookMotif.LiveLevel(70, true, false));
            LookMotif.DrawList dockDl = LookMotif.buildDock(LookMotif.MotifPalette.resolve(sl.style, "#4FC3F7", true), sl.style, 440f, 340f);
            LookMotif.DrawList tileDl = LookMotif.buildTile(LookMotif.MotifPalette.resolve(sl.style, "#4FC3F7", true), sl.style, 240f, 120f, 0, true, new LookMotif.LiveLevel(70, true, false));
            check(cardDl != null && !cardDl.ops.isEmpty(), sid + " card drawlist non-empty");
            check(chipDl != null && !chipDl.ops.isEmpty(), sid + " chip drawlist non-empty");
            check(dockDl != null && !dockDl.ops.isEmpty(), sid + " dock drawlist non-empty");
            check(tileDl != null && !tileDl.ops.isEmpty(), sid + " tile drawlist non-empty");
        }
        // Cobalt #163BBF -> #B73520 independent background recolor
        Map<String, Object> cobaltRecolor = new java.util.LinkedHashMap<>(Look.builtin("cobalt").style);
        cobaltRecolor.put("background", "#B73520");
        LookMotif.SecondPalette cp = LookMotif.resolvePalette(cobaltRecolor, 0x4fc3f7, false);
        eq(0xB73520, cp.bg, "cobalt vermilion bg");
        eq(0xF6F6EC, cp.accent, "cobalt keeps light accent independent");
        check(cp.mid != 0x264BC9, "cobalt mid re-derives from vermilion");
        check(LookMotif.contrastRatio(cp.bg, cp.ink) >= 5.5, "cobalt vermilion legible ink");
        // Controls nav across 1, 3, 4, 10 items + still motion
        eq("column", LookMotif.resolveNav("look", Look.builtin("thread").style).arrangement, "thread look nav");
        eq("grid", LookMotif.resolveNav("look", Look.builtin("cobalt").style).arrangement, "cobalt look nav");
        eq(false, LookMotif.resolveMotion(Json.fields("motif_motion", "still"), false), "still disables motion");
        eq(false, LookMotif.resolveMotion(Json.fields("motif_motion", "auto"), true), "reduced motion disables motion");
        // Existing custom Look ID colliding with newly added built-in 'cobalt' migrates safely on restore
        String savedLegacy = "{\"schema\":2,\"revision\":1,"
                + "\"display\":{\"chip_look\":\"cobalt\"},"
                + "\"categories\":[{\"id\":\"general\",\"name\":\"General\",\"look\":\"cobalt\",\"announce\":false,\"style\":{}}],"
                + "\"looks\":[{\"id\":\"cobalt\",\"name\":\"User Cobalt\",\"style\":{\"background\":\"#223344\",\"title_color\":\"#FFFFFF\"}}]}";
        Settings migratedCobalt = new Settings("TV", savedLegacy, json -> {}, f.events);
        migratedCobalt.setEntitlements(Entitlements.memory(true));
        eq("cobalt_custom", migratedCobalt.migratedLook("cobalt"), "colliding custom cobalt migrated");
        check(migratedCobalt.hasLook("cobalt_custom"), "custom cobalt preserved");
        check(migratedCobalt.hasLook("cobalt"), "builtin cobalt still present");
        eq("cobalt_custom", migratedCobalt.display().get("chip_look"), "chip_look rewritten to migrated custom id");
        CardSpec blank = new CardSpec(Json.fields("title", "Sample"), f.settings);
        for (String id : List.of("pit-lane", "pink-press", "lunar-tide", "mint-grid")) {
            Look built = Look.builtin(id);
            check(Entitlements.isProBuiltinLook(id), id + " is Pro");
            Look.validate("copy", Json.fields("style", built.style), "look");
            eq(402, f.route("POST", "cards", Json.fields("title", "A", "look", id)).code, "Pro Look " + id);
            eq(402, f.route("PUT", "chips/paid", Json.fields("text", "A", "look", id)).code, "Pro chip Look " + id);
            eq(built.style.get("pattern"), blank.preview(built).style.fields.get("pattern"), "local sample " + id);
            check(!SurfaceDetails.enabled(blank.style.fields), "sample never mutates a live design");
            failure(() -> f.settings.copyBuiltinLook("copy", "Custom", id), 402,
                    "Herald Pro required for the " + id + " look (" + Entitlements.PRO_BASE_URL + ")");
        }
        eq(200, f.route("POST", "cards", Json.fields("title", "Reset", "style", SurfaceDetails.DEFAULTS)).code,
                "reset to defaults is Free");
        for (String key : paid.keySet()) {
            Map<String,Object> one = Json.fields(key, paid.get(key));
            check(SettingsModel.isProStyleField(key), "paid badge " + key);
            Reply refused = f.route("POST", "cards", Json.fields("title", "A", "style", one));
            eq(402, refused.code, "Free direct card " + key);
            check(refused.body.contains("patterns and stripes"), "specific Pro reason");
            eq(402, f.route("PUT", "looks/custom", Json.fields("style", one)).code, "Free saved Look " + key);
            eq(402, f.route("PUT", "chips/test", Json.fields("text", "A", "style", one)).code, "Free chip " + key);
            lookField(f, "bad", at("style." + key, "bad"), "look.style." + key);
        }
        for (Object invalid : List.of(0, 6, 20.1, 36, "25", true))
            lookField(f, "bad", at("style.pattern_opacity", invalid), "look.style.pattern_opacity");
        for (Object invalid : List.of("pt1:" + "0".repeat(288), mask.substring(1), mask + "\n",
                mask.toUpperCase(java.util.Locale.ROOT), "pt1:" + "g".repeat(288), "https://test.invalid/a", true))
            lookField(f, "bad", at("style.pattern_tile", invalid), "look.style.pattern_tile");
        check(Entitlements.stripProStyleKeys(paid).isEmpty(), "Free copy strips pattern and stripe properties");
        pass("surface patterns: named Looks, local previews and per-field validation and gating");

        tier.setPlayPro(true);
        Map<String,Object> custom = Json.fields("pattern", "custom", "pattern_tile", mask);
        ok(f.route("POST", "cards", Json.fields("title", "Custom", "style", custom)));
        ok(f.route("PUT", "chips/pattern", Json.fields("text", "Custom", "style", custom)));
        pass("custom pattern tile, high-bit order, Free gating, valid and invalid content");
        ok(f.route("PUT", "looks/paper", Json.fields("style", paid)));
        ok(f.route("PUT", "categories/general", Json.fields("look", "paper")));
        ok(f.route("PUT", "chips/test", Json.fields("text", "A", "style", paid)));
        eq("dots", f.settings.effective("general").get("pattern"), "category uses stored design");
        tier.setPlayPro(false);
        eq("none", f.settings.effective("general").get("pattern"), "Free category fallback");
        eq("none", f.settings.chipVisual("pit-lane", paid).get("stripe"), "Free chip fallback");
        eq(paid, f.settings.look("paper").style, "never destroy the user's design");
        tier.setPlayPro(true);
        eq("dots", f.settings.effective("general").get("pattern"), "restored category");
        eq("left", f.settings.chipVisual("pit-lane").get("stripe"), "restored chip");
        f.settings.copyBuiltinLook("moon", "Moon", "lunar-tide");
        ok(f.route("PUT", "categories/general", Json.fields("look", "moon", "style",
                Json.fields("edge_glow", "top", "frame_accent", "brackets"))));
        tier.setPlayPro(false);
        Map<String,Object> restored = f.settings.effective("general");
        eq("flat", restored.get("surface"), "no saved paid fill on Free");
        eq("auto", restored.get("gradient_stops"), "no saved stops on Free");
        eq("none", restored.get("pattern"), "no saved pattern on Free");
        eq("none", restored.get("edge_glow"), "no saved edge glow on Free");
        eq("none", restored.get("frame_accent"), "no saved brackets on Free");
        eq("#111632", restored.get("background"), "keep Free palette");
        eq("flat", f.settings.chipVisual("moon").get("surface"), "no saved chip gradient on Free");
        eq("gradient", f.settings.chipVisual("glass").get("surface"), "native Free Glass stays intact");
        eq("card", f.settings.chipVisual("moon", Json.fields("layout", "edge_glow")).get("layout"),
                "no saved edge-glow layout on Free");
        tier.setPlayPro(true);
        eq("gradient", f.settings.effective("general").get("surface"), "saved gradient back on Pro");
        eq("rings", f.settings.effective("general").get("pattern"), "saved rings back on Pro");
        eq("top", f.settings.effective("general").get("edge_glow"), "saved effects back on Pro");
        pass("surface patterns: deactivation preserves saved data, reactivation restores it");
    }

    static void typography() throws IOException {
        Fake f = new Fake();
        Entitlements tier = Entitlements.memory(false);
        f.settings.setEntitlements(tier);
        f.chips.setEntitlements(tier);
        Map<String,Object> global = Json.fields("font", "google:Rubik:500", "font_weight", "light",
                "title_weight", "normal", "text_size", "large", "chip_size", "small",
                "chip_tooltip_font", "mono", "chip_tooltip_font_weight", "black");
        Map<String,Object> reset = new LinkedHashMap<>(Style.TYPOGRAPHY_DEFAULTS);
        reset.putAll(global);
        eq(12, Style.TYPOGRAPHY_DEFAULTS.size(), "three independent settings per role");
        // All 24 pre-0.8.0 Looks still inherit each role from the shared font.
        for (String id : Look.BUILTIN_IDS.subList(0, 24))
            for (String key : Style.TYPOGRAPHY_DEFAULTS.keySet())
                check(!Look.builtin(id).style.containsKey(key), id + " leaves " + key + " alone");
        eq(200, f.route("POST", "cards", Json.fields("title", "Привет", "style", reset)).code,
                "global font and numeric reset are Free through JSON");
        eq(200, f.route("PUT", "looks/free", Json.fields("style", global)).code, "Free type settings");
        eq(200, f.route("PUT", "chips/free", Json.fields("text", "玄関", "style",
                Json.fields("font", "system:serif", "chip_font", "inherit", "chip_text_scale", 100))).code,
                "Free direct chip reset");
        for (String role : List.of("title", "body", "button", "chip")) {
            String family = role + "_font", weight = family + "_weight", scale = role + "_text_scale";
            for (String key : List.of(family, weight, scale)) {
                check(SettingsModel.isProStyleField(key), "badge " + key);
                Object value = key.equals(scale) ? 105 : key.equals(weight) ? "medium" : "serif";
                Map<String,Object> one = Json.fields(key, value);
                Reply refused = f.route("POST", "cards", Json.fields("title", "A", "style", one));
                eq(402, refused.code, "free direct card " + key);
                check(refused.body.contains("individual typography"), "specific Pro reason");
                eq(402, f.route("PUT", "looks/custom", Json.fields("style", one)).code, "Free Look " + key);
                eq(402, f.route("PUT", "categories/general", Json.fields("style", one)).code, "Free category " + key);
                eq(role.equals("chip") ? 402 : 400,
                        f.route("PUT", "chips/custom", Json.fields("text", "On", "style", one)).code,
                        "direct chip supports only its own role");
            }
            for (Object invalid : List.of(80, 130, 101, 100.1, "100", true, "inherit", List.of(100)))
                lookField(f, "bad", at("style." + scale, invalid), "look.style." + scale);
            for (Object invalid : List.of("google:../Remote", "system:Sans", "url(x)", "google:Roboto:999", 700))
                lookField(f, "bad", at("style." + family, invalid), "look.style." + family);
            for (Object invalid : List.of("heavy", "500", 500, false))
                lookField(f, "bad", at("style." + weight, invalid), "look.style." + weight);
        }
        check(!SettingsModel.isProStyleField("font") && !SettingsModel.isProStyleField("title_weight")
                && !SettingsModel.isProStyleField("chip_tooltip_font"), "free settings have no Pro badge");
        Map<String,Object> paid = Json.fields("title_font", "google:Outfit:300", "title_font_weight", "normal",
                "title_text_scale", 125, "body_font", "system:serif", "body_text_scale", 85,
                "button_font_weight", "medium", "chip_text_scale", 120, "chip_font", "mono");
        Map<String,Object> card = Json.fields("title", "مرحبا", "message", "玄関 👋", "style", paid);
        eq(402, f.route("POST", "monitors", Json.fields("streams", List.of("rtsp://fixture.invalid/a"), "style", paid)).code,
                "monitor checks typography");
        eq(402, f.route("POST", "announce", Json.fields("text", "Hello", "card", card)).code, "nested card");
        failure(() -> MqttTopics.run("card", Json.stringify(card).getBytes(StandardCharsets.UTF_8),
                        f, f.settings, f.cards, f.chips, f.requestIds),
                402, "Herald Pro required for individual typography (" + Entitlements.PRO_BASE_URL + ")");
        eq(402, f.route("PUT", "settings", Json.fields("looks", List.of(Json.fields("id", "type", "style", paid)))).code,
                "bulk settings enforce the same boundary");
        eq(402, f.route("PUT", "chips", Json.fields("chips", List.of(Json.fields("id", "test", "text", "TV",
                "style", Json.fields("chip_font", "mono"))))).code, "replacement also gated");
        check(f.settings.look("type") == null && f.settings.look("custom") == null, "refused Looks not stored");
        eq(1, f.chips.rows().size(), "refused chips do not replace existing chips");
        pass("typography: inherited defaults stay Free, all 12 overrides gated and bounded across receiver entry points");

        tier.setPlayPro(true);
        eq(200, f.route("POST", "cards", card).code, "Pro direct card");
        eq(200, f.route("PUT", "looks/type", Json.fields("name", "Type", "style", paid)).code, "Pro Look");
        eq(200, f.route("PUT", "categories/general", Json.fields("look", "type", "style", global)).code, "layered Look");
        f.settings.putCategory("general", at("style.body_text_scale", 120));
        eq(120, f.settings.effective("general").get("body_text_scale"), "category overrides Look");
        eq(100, f.settings.resolve("general", Json.fields("body_text_scale", 100)).fields.get("body_text_scale"),
                "single request can return to shared scale");
        f.settings.putCategory("general", at("style.body_text_scale", null));
        eq(85, f.settings.effective("general").get("body_text_scale"), "category reset restores Look");
        Map<String,Object> chip = Json.fields("chip_font_weight", "light", "chip_text_scale", 90);
        eq(200, f.route("PUT", "chips/active", Json.fields("text", "A🌙", "look", "type", "style", chip)).code,
                "Pro chip style");
        Map<String,Object> style = f.settings.resolve("general", "glass", Json.fields("title_weight", "bold")).fields;
        Typography title = new Typography(style, "title", true), body = new Typography(style, "body", false);
        Typography button = new Typography(style, "button", true);
        eq("google:Outfit", title.font, "explicit weight frees pinned family");
        eq(400, title.weight, "explicit normal beats bold title");
        eq(40f, title.size(32), "enlarged heading");
        eq(17f, body.size(20), "body shrinks independently");
        eq("system:serif", body.font, "body family");
        eq(300, body.weight, "body inherits global weight");
        eq("google:Rubik", button.font, "button unpins global suffix");
        eq(500, button.weight, "button can be lighter than bold");
        eq(24f, button.size(24), "unchanged button size");
        check(title.watchFont() && button.watchFont(), "custom and inherited Google families can replace fallback");
        check(!body.watchFont(), "local font needs no download");
        f.settings.putCategory("general", at("style.button_text_scale", 115));
        eq(27.6f, new Typography(f.settings.effective("general"), "button", true).size(24),
                "category can scale the button independently");
        Map<String,Object> cleared = f.settings.resolve("general", Style.TYPOGRAPHY_DEFAULTS).fields;
        Typography inherited = new Typography(cleared, "title", true);
        eq("google:Rubik:500", inherited.font, "inherit preserves global suffix");
        check(inherited.watchFont(), "a Look's own Google font replaces its fallback too");
        check(!inherited.custom && inherited.weight == 700, "inherited bold policy");
        Typography tile = new Typography(f.settings.chipVisual("type", chip), "chip", false);
        eq("mono", tile.font, "chip retains Look font");
        eq(300, tile.weight, "chip weight overrides Look");
        eq(18f, tile.size(20), "chip scale overrides Look");
        eq("Outfit · normal · 125%", SettingsModel.typeSummary(paid, "title"), "TV role summary");
        eq("Shared settings", SettingsModel.typeSummary(reset, "title"), "TV inherited summary");
        eq("Individual typography requires Herald Pro", SettingsModel.proFeatureHeadline(
                "Herald Pro required for individual typography (https://example.invalid)"), "friendly tier prompt");
        Typography pinned = new Typography(Json.fields("chip_font", "google:Rubik:300"), "chip", true);
        check(pinned.custom && pinned.fixedWeight, "chip retains a pinned family over emphasis");
        Typography regular = new Typography(Json.fields("font", "thin", "button_font_weight", "normal"), "button", true);
        check(regular.fixedWeight && regular.weight == 400 && "sans".equals(regular.font), "explicit regular beats thin alias");
        eq(32, Math.round(Typography.baseSize(Json.fields(), "title", 1080)), "1080p shared title");
        eq(24, Math.round(Typography.baseSize(Json.fields(), "button", 1080)), "1080p default button");
        eq(18, Typography.chipSize(global, 1080, false), "1080p small chip");
        eq(16, Typography.chipSize(global, 1080, true), "1080p compact small chip");
        for (int percent = 85; percent <= 125; percent += 5) {
            Map<String,Object> scaled = Json.fields("button_text_scale", percent);
            float label = new Typography(scaled, "button", true).size(24);
            eq(30, Math.round(label * Typography.buttonGlyphScale(scaled, true)), "labeled icon size");
            eq(1.25f, Typography.buttonGlyphScale(scaled, false), "standalone icon size");
        }
        eq("A🌙", Typography.initials("A🌙mar"), "no split surrogate in icon fallback");
        eq("Á日", Typography.initials("Á日本"), "no split combining mark in icon fallback");
        eq("", Typography.initials(""), "empty fallback");
        eq(global, Entitlements.stripProStyleKeys(reset), "Free copy preserves basic type");
        pass("typography: independent families, fixed and inherited weights, scales, inline resets and Unicode fallback");

        f.restart();
        tier.setPlayPro(false);
        f.settings.setEntitlements(tier);
        f.chips.setEntitlements(tier);
        eq(paid, f.settings.look("type").style, "stored sparse Look survives restart");
        eq(100, f.settings.resolve("general", null).fields.get("title_text_scale"), "stored Look renders Free");
        eq(100, f.settings.effective("general").get("button_text_scale"), "stored category renders Free");
        eq(200, f.route("PUT", "categories/general", at("style.title_weight", "bold")).code, "edit a Free setting");
        eq(402, f.route("PUT", "categories/general", at("style.button_text_scale", 110)).code, "cannot alter paid scale");
        Map<String,Object> bulk = Json.fields("categories", List.of(Json.fields("id", "general",
                "style", Json.fields("button_text_scale", 105))));
        eq(402, f.route("PUT", "settings", bulk).code, "bulk categories cannot bypass role gate");
        eq("google:Rubik:500", f.settings.effective("general").get("font"), "retains Free global family");
        eq("inherit", f.settings.chipVisual("type", chip).get("chip_font_weight"), "stored chip renders Free");
        eq(200, f.route("PUT", "looks/type", Json.fields("name", "Renamed", "style", paid)).code, "unrelated edit");
        Map<String,Object> changed = new LinkedHashMap<>(paid);
        changed.put("chip_text_scale", 105);
        eq(402, f.route("PUT", "looks/type", Json.fields("style", changed)).code, "new paid value refused");
        int settingsRevision = f.settings.revision();
        long freeChips = f.settings.chipVisualRevision();
        tier.setPlayPro(true);
        // good-test: 2026-12-13 — a tier change must refresh chips even when their rows stay the same.
        check(freeChips != f.settings.chipVisualRevision(), "refresh unchanged chip rows on activation");
        eq(settingsRevision, f.settings.revision(), "activation does not rewrite settings");
        eq(125, f.settings.resolve("general", null).fields.get("title_text_scale"), "saved Look active again");
        eq(115, f.settings.effective("general").get("button_text_scale"), "saved category active again");
        eq(90, f.settings.chipVisual("type", chip).get("chip_text_scale"), "saved chip active again");
        tier.setPlayPro(false);
        eq(freeChips, f.settings.chipVisualRevision(), "refresh unchanged chip rows on downgrade");
        eq(200, f.route("PUT", "looks/type", Json.fields("style", Style.TYPOGRAPHY_DEFAULTS)).code,
                "Free can reset after downgrade");
        pass("typography: downgrade preserves stored designs, Free rendering, reset and reactivation");
    }

    // good-test: 2026-12-05 — visual settings and the available actions must agree on the new Looks.
    static void visualFields() throws IOException {
        Settings s = new Fake().settings;
        String[][] values = {{"layout","card text strip pill edge_glow"}, {"corner","none small medium large pill"},
                {"border","none thin medium thick"}, {"border_color","#aBcDeF"}, {"shadow","none soft strong"},
                {"glow","none accent border"}, {"accent_style","bar badge dot underline none"},
                {"blur","none soft strong"}, {"surface","flat tinted gradient sweep radial"},
                {"gradient_stops","auto #010203@0,auto@35,#aabbccdd@100"},
                {"frame_accent","none brackets"}, {"edge_glow","none top edges frame"},
                {"title_color","#123456"}, {"text_color","#0123AB"}, {"title_weight","bold normal"},
                {"button_style","solid outline underline raised"}, {"button_shape","square rounded pill"}, {"button_spacing","compact normal roomy"},
                {"button_background","#654321"}, {"button_text_color","#13579A"},
                {"button_focus_background","#ABCDEF"}, {"button_focus_text_color","#010203"},
                {"label","none category"}, {"size","full"},
                {"camera_header","bar overlay brief none"}, {"live_badge","show dot dot_live hide"},
                {"live_badge_color","auto #FF5252"}, {"camera_buttons","always on_focus floating"},
                {"camera_icon_buttons","bottom_end bottom_start top_end bar"},
                {"wall_labels","show top hide"}, {"media_fit","fit crop"},
                {"padding","compact normal roomy"}, {"image_position","bottom left right"},
                {"text_align","start center"}, {"progress_bar","none bottom"},
                {"chip_size","small medium large"}, {"chip_padding","compact normal roomy"},
                {"chip_gap","compact normal roomy"}};
        for (String[] row : values) {
            for (String value : row[1].split(" ")) eq(value, s.resolve("general", Json.fields(row[0], value)).fields.get(row[0]), row[0]);
            try {
                s.resolve("general", Json.fields(row[0], "invalid"));
                throw new AssertionError("accepted invalid " + row[0]);
            } catch (Settings.Invalid invalid) { eq("style." + row[0], invalid.field, "field"); }
        }
        eq(0, s.resolve("general", Json.fields("max_lines", 0)).fields.get("max_lines"), "max_lines 0");
        eq(4, s.resolve("general", Json.fields("max_lines", 4)).fields.get("max_lines"), "max_lines 4");
        try {
            s.resolve("general", Json.fields("max_lines", 11));
            throw new AssertionError("accepted invalid max_lines");
        } catch (Settings.Invalid invalid) { eq("style.max_lines", invalid.field, "max_lines bound"); }
        eq(0, s.resolve("general", Json.fields("camera_icon_opacity", 0)).fields.get("camera_icon_opacity"), "camera_icon_opacity 0");
        eq(100, s.resolve("general", Json.fields("camera_icon_opacity", 100)).fields.get("camera_icon_opacity"), "camera_icon_opacity 100");
        for (int bad : new int[] {101, -1}) {
            try {
                s.resolve("general", Json.fields("camera_icon_opacity", bad));
                throw new AssertionError("accepted camera_icon_opacity " + bad);
            } catch (Settings.Invalid invalid) { eq("style.camera_icon_opacity", invalid.field, "camera_icon_opacity bound"); }
        }
        // Camera, card, chip style & display options propagate Look -> Category -> Card/Monitor/Chip and restore cleanly from legacy JSON.
        Fake f = new Fake();
        f.settings.putLook("clean_cam", Json.fields("name", "Clean Cam", "style", Json.fields(
                "camera_header", "brief", "live_badge", "dot_live", "live_badge_color", "#FF4040",
                "camera_buttons", "on_focus", "wall_labels", "top", "media_fit", "crop",
                "camera_icon_buttons", "top_end", "camera_icon_opacity", 40,
                "padding", "compact", "image_position", "left", "max_lines", 3,
                "text_align", "center", "progress_bar", "bottom",
                "chip_size", "large", "chip_padding", "roomy", "chip_gap", "compact")));
        f.settings.putCategory("camera", Json.fields("look", "clean_cam"));
        f.settings.put(Json.fields("display", Json.fields(
                "hud_close_visibility", "never", "hud_on_card", "keep", "clock_pill", true, "clock_date", "short",
                "clock_seconds", true, "chip_max_visible", 8, "chip_layout", "column")));
        f.restart();
        Map<String, Object> fromCat = new CardSpec(Json.fields("category", "camera",
                "video", Json.fields("url", "rtsp://fixture.invalid/v")), f.settings).style.fields;
        eq("brief", fromCat.get("camera_header"), "look propagates camera_header to card");
        eq("dot_live", fromCat.get("live_badge"), "look propagates live_badge to card");
        eq("#FF4040", fromCat.get("live_badge_color"), "look propagates live_badge_color to card");
        eq("compact", fromCat.get("padding"), "look propagates padding to card");
        eq("on_focus", fromCat.get("camera_buttons"), "look propagates camera_buttons to card");
        eq("top_end", fromCat.get("camera_icon_buttons"), "look propagates camera_icon_buttons to card");
        eq(40, fromCat.get("camera_icon_opacity"), "look propagates camera_icon_opacity to card");
        eq("top", fromCat.get("wall_labels"), "look propagates wall_labels to card");
        eq("crop", fromCat.get("media_fit"), "look propagates media_fit to card");
        eq("left", fromCat.get("image_position"), "look propagates image_position to card");
        String customStops = "#102134@0,auto@45,#80112233@95";
        s.putLook("ramp", Json.fields("name", "Sky", "style", Json.fields("surface", "radial", "gradient_stops", customStops)));
        eq(customStops, s.chipVisual("ramp").get("gradient_stops"), "chip and clock Look inherits custom ramp");
        s.putCategory("sky", Json.fields("look", "ramp"));
        eq(customStops, s.resolve("sky", Json.fields()).fields.get("gradient_stops"), "category inherits ramp");
        eq("auto", s.resolve("sky", Json.fields("gradient_stops", "auto")).fields.get("gradient_stops"), "card can reset inherited ramp");
        int[] preset = SurfaceStyle.fillColors(0x1C202A, 60, 0x4FC3F7, "gradient", "soft", false);
        check(preset == SurfaceStyle.withStops(preset, "auto"), "unchanged gradient");
        int[] ramp = SurfaceStyle.withStops(preset, "#000000@5,auto@35,#80AABBCC@95");
        eq(101, ramp.length, "one sample per percent");
        eq(0xA6000000, ramp[0], "pad before start");
        eq(0xA60E1015, ramp[20], "halfway to automatic middle");
        eq(preset[1], ramp[35], "move automatic stop");
        eq(0x53AABBCC, ramp[100], "stop alpha scales with surface and pads end");
        for (Object bad : new Object[]{null, 42, "auto@0,auto@5", "#abc@0,auto@1,auto@2",
                "auto@-1,auto@10,auto@90", "auto@00,auto@10,auto@90", "auto@0,auto@10,auto@101",
                "auto@0,auto@15,auto@12", "auto@0,auto@0,auto@1", "auto@0,auto@50,auto@100,"})
            check(!SurfaceStyle.validStops(bad), "invalid stops " + bad);
        // Phase 1B: visual primitives pure surface math & edge-glow resolution.
        eq(0x1C202A, SurfaceStyle.rgb("#1C202A"), "rgb parse");
        check(SurfaceStyle.isLight(0xF4F7FB), "daylight is light");
        check(!SurfaceStyle.isLight(0x1C202A), "glass is dark");
        eq(60, SurfaceStyle.effectiveOpacity(60, "none", false), "flat opacity unchanged");
        eq(65, SurfaceStyle.effectiveOpacity(60, "soft", false), "soft blur nudges fallback opacity");
        eq(68, SurfaceStyle.effectiveOpacity(60, "strong", false), "strong blur nudges fallback opacity");
        eq(60, SurfaceStyle.effectiveOpacity(60, "strong", true), "cross-window blur keeps base opacity");
        eq(0, SurfaceStyle.effectiveOpacity(0, "strong", false), "transparent card stays transparent");
        eq(1, SurfaceStyle.fillColors(0x1C202A, 60, 0x4FC3F7, "flat", "none", false).length, "flat fill 1 stop");
        eq(1, SurfaceStyle.fillColors(0x1C202A, 60, 0x4FC3F7, "tinted", "none", false).length, "tinted fill 1 stop");
        eq(3, SurfaceStyle.fillColors(0x1C202A, 60, 0x4FC3F7, "gradient", "soft", false).length, "gradient fill 3 stops");
        eq(3, SurfaceStyle.fillColors(0x201E33, 95, 0x4FC3F7, "sweep", "none", false).length, "sweep fill 3 stops");
        eq(3, SurfaceStyle.fillColors(0x2B1B17, 95, 0x4FC3F7, "radial", "none", false).length, "radial fill 3 stops");
        eq("solid", SurfaceStyle.fillKind("flat"), "flat fillKind");
        eq("top_bottom", SurfaceStyle.fillKind("gradient"), "gradient fillKind");
        eq("left_right", SurfaceStyle.fillKind("sweep"), "sweep fillKind");
        eq("radial", SurfaceStyle.fillKind("radial"), "radial fillKind");
        check(SurfaceStyle.frostSheen(0x1C202A, 60, "none") == null, "no frost sheen when blur=none");
        eq(2, SurfaceStyle.frostSheen(0x1C202A, 60, "soft").length, "frost sheen stops");
        check(SurfaceStyle.frostRim(0xF4F7FB, 90, "soft") != 0, "light frost rim");
        eq("frame", SurfaceStyle.edgeGlowMode("edge_glow", "none"), "edge_glow layout defaults to frame");
        eq("top", SurfaceStyle.edgeGlowMode("edge_glow", "top"), "edge_glow layout honors explicit edge");
        eq("edges", SurfaceStyle.edgeGlowMode("card", "edges"), "regular card can add edge_glow");
        eq("none", SurfaceStyle.edgeGlowMode("card", "none"), "regular card defaults to no edge_glow");
        check(SurfaceStyle.backdropBlurRadius("soft", 1080) >= 12, "soft backdrop blur radius");
        check(SurfaceStyle.backdropBlurRadius("strong", 1080) > SurfaceStyle.backdropBlurRadius("soft", 1080), "strong > soft blur");
        Map<String, Object> glowCard = new CardSpec(Json.fields("title", "Washer done", "look", "ambient-glow"), f.settings).style.fields;
        eq("edge_glow", glowCard.get("layout"), "ambient-glow card layout");
        eq("frame", glowCard.get("edge_glow"), "ambient-glow card edge_glow");
        // Phase 2: timer countdown chips formatting, persistence, and validation.
        eq("14:32", ChipSpec.formatCountdown(872, "auto"), "auto m:ss");
        eq("1:05:09", ChipSpec.formatCountdown(3909, "auto"), "auto h:mm:ss");
        eq("2d 1h", ChipSpec.formatCountdown(49 * 3600, "auto"), "auto days");
        eq("14m", ChipSpec.formatCountdown(872, "short"), "short minutes");
        eq("1h 5m", ChipSpec.formatCountdown(3909, "short"), "short hours+min");
        eq("45s", ChipSpec.formatCountdown(45, "short"), "short seconds");
        eq("0:00", ChipSpec.formatCountdown(-10, "auto"), "clamped zero");
        eq("Oven · 14:32", ChipSpec.displayText("Oven", 2000L, "auto", 1128L), "default countdown separator");
        eq("14:32 left", ChipSpec.displayText("{remaining} left", 2000L, "auto", 1128L), "template placeholder");
        eq("14:32", ChipSpec.displayText("", 2000L, "auto", 1128L), "countdown-only chip text");
        ok(f.route("PUT", "chips/oven", Json.fields("text", "Oven", "icon", "timer",
                "countdown_until", 2000L, "countdown_format", "short")));
        error(f.route("PUT", "chips/bad_cd", Json.fields("text", "Bad", "countdown_format", "short")), 400, "bad chip");
        f.restart();
        List<?> chipList = (List<?>) ok(f.route("GET", "chips", Json.fields())).get("chips");
        Map<String, Object> ovenChip = Settings.object(chipList.get(0), "chip");
        eq(2000.0, ovenChip.get("countdown_until"), "countdown_until persists");
        eq("short", ovenChip.get("countdown_format"), "countdown_format persists");
        // Phase 3: DND suppresses non-urgent cards and routine chips while letting urgent cards and HUD through.
        f.settings.put(at("display.dnd", true));
        Map<String, Object> skipped = f.cards.post(new CardSpec(Json.fields("title", "Routine"), f.settings));
        eq("skipped", skipped.get("state"), "dnd skips routine card");
        eq("dnd", skipped.get("reason"), "dnd skip reason");
        Map<String, Object> urgentRes = f.cards.post(new CardSpec(Json.fields("title", "Fire!", "priority", "critical"), f.settings));
        eq("showing", urgentRes.get("state"), "dnd allows urgent card");
        eq(0, f.cards.visibleChips(List.of(Json.fields("id", "c1", "text", "Low", "priority", "normal")), "always", false).size(),
                "dnd hides routine chips");
        eq(1, f.cards.visibleChips(List.of(Json.fields("id", "c2", "text", "High", "priority", "high")), "always", false).size(),
                "dnd keeps high-priority chips");
        f.settings.put(at("display.dnd", false));
        // Phase 4: audio_focus (none / duck / pause) + legacy duck compatibility.
        AnnounceSpec legacyDuck = new AnnounceSpec(Json.fields("text", "Hi", "duck", true), f.settings);
        eq("duck", legacyDuck.audioFocus, "legacy duck -> duck");
        eq("duck", legacyDuck.focus(m -> m), "focus callback receives duck");
        AnnounceSpec pauseSpec = new AnnounceSpec(Json.fields("text", "Hi", "audio_focus", "pause"), f.settings);
        eq("pause", pauseSpec.audioFocus, "explicit pause");
        eq("pause", pauseSpec.focus(m -> m), "focus callback receives pause");
        eq("pause", AnnounceSpec.cardSound("chime", 60, "pause").audioFocus, "card sound pause focus");
        CardSpec spokenPause = new CardSpec(Json.fields("title", "Doorbell", "style", Json.fields("audio_focus", "pause")), f.settings);
        eq("pause", AnnounceSpec.forCard(Json.fields(), f.settings, spokenPause).audioFocus, "spoken card inherits card audio_focus");
        eq("none", AnnounceSpec.forCard(Json.fields("duck", false), f.settings, spokenPause).audioFocus, "explicit duck:false overrides category audio_focus");
        // RC review regressions: colliding custom look IDs migrate cleanly on restore without crashing boot.
        Map<String, Object> legacyDoc = new LinkedHashMap<>(f.settings.document());
        legacyDoc.put("looks", List.of(
                Json.fields("id", "spotlight", "name", "Spotlight", "style", Json.fields("corner", "large")),
                Json.fields("id", "blueprint", "name", "Blueprint", "style", Json.fields("border", "thin")),
                Json.fields("id", "blueprint_custom", "name", "Existing Custom", "style", Json.fields())));
        legacyDoc.put("categories", List.of(
                Json.fields("id", "general", "name", "General", "look", "spotlight", "announce", false, "style", Json.fields())));
        Map<String, Object> legacyDisplay = new LinkedHashMap<>(Settings.object(legacyDoc.get("display"), "display"));
        legacyDisplay.put("chip_look", "spotlight");
        legacyDoc.put("display", legacyDisplay);
        Map<String, Object> legacyNtfy = new LinkedHashMap<>(Settings.object(legacyDoc.get("ntfy"), "ntfy"));
        legacyNtfy.remove("token_set");
        legacyNtfy.put("token", "");
        legacyNtfy.put("token_server", "");
        legacyNtfy.put("topics", List.of(Json.fields("topic", "alerts", "label", "Alerts", "category", "general", "look", "blueprint", "speak", false)));
        legacyDoc.put("ntfy", legacyNtfy);
        Map<String, Object> legacyMqtt = new LinkedHashMap<>(Settings.object(legacyDoc.get("mqtt"), "mqtt"));
        legacyMqtt.remove("password_set");
        legacyMqtt.put("password", "");
        legacyDoc.put("mqtt", legacyMqtt);
        Settings migrated = new Settings("TV", Json.stringify(legacyDoc), json -> {}, new EventLog(() -> 1000L, new java.security.SecureRandom()));
        eq("spotlight_custom", migrated.migratedLook("spotlight"), "colliding spotlight migrates to spotlight_custom");
        eq("blueprint_custom_2", migrated.migratedLook("blueprint"), "colliding blueprint avoids existing blueprint_custom");
        check(migrated.hasLook("spotlight_custom") && migrated.hasLook("blueprint_custom_2"), "migrated custom looks exist");
        eq("spotlight_custom", migrated.display().get("chip_look"), "display.chip_look repointed");
        eq("spotlight_custom", migrated.categories().stream().filter(c -> "general".equals(c.get("id"))).findFirst().orElseThrow().get("look"), "category look repointed");
        eq("blueprint_custom_2", Settings.topics(migrated.ntfyPrivate()).get(0).get("look"), "ntfy topic look repointed");
        // Stored chips referencing a migrated custom look must be persisted to chips.json so a second restart keeps them.
        File migDir = Files.createTempDirectory("herald-mig-chip").toFile();
        try {
            File chipFile = new File(migDir, "chips.json");
            Files.write(chipFile.toPath(), Json.stringify(Json.fields("chips", List.of(
                    Json.fields("id", "c1", "text", "Note", "icon", "none", "color", "#FFFFFF",
                            "priority", "normal", "look", "spotlight", "position", null, "expires_at", null)
            ))).getBytes(StandardCharsets.UTF_8));
            ChipBoard firstBoot = new ChipBoard(chipFile, () -> 1000L, migrated::hasLook, migrated::migratedLook);
            eq("spotlight_custom", firstBoot.rows().get(0).get("look"), "chip look remapped on first boot");
            ChipBoard secondBoot = new ChipBoard(chipFile, () -> 1000L, migrated::hasLook);
            eq("spotlight_custom", secondBoot.rows().get(0).get("look"), "remapped chip look persisted across second boot");
            // Stored pre-rename quickbar variant & quickbars look migrate cleanly; corrupt rows are skipped rather than crash-looping startup.
            Files.write(chipFile.toPath(), Json.stringify(Json.fields("chips", List.of(
                    Json.fields("id", "qc_1", "text", "Lamp", "icon", "home", "color", "#FFFFFF",
                            "priority", "normal", "kind", "control", "variant", "quickbar", "look", "quickbars",
                            "position", "bottom_left", "expires_at", null),
                    Json.fields("id", "bad_row", "text", "Broken", "icon", "home", "color", "#FFFFFF",
                            "priority", "normal", "variant", "nonexistent_variant", "position", "bottom_left", "expires_at", null)
            ))).getBytes(StandardCharsets.UTF_8));
            ChipBoard legacyBoot = new ChipBoard(chipFile, () -> 1000L, migrated::hasLook, migrated::migratedLook);
            check(legacyBoot.discardedStored(), "invalid stored chip row flagged as discarded");
            eq(1, legacyBoot.rows().size(), "valid legacy chip survives corrupt sibling row");
            eq("quick_control", legacyBoot.rows().get(0).get("variant"), "stored quickbar variant migrated to quick_control");
            eq("quick-controls", legacyBoot.rows().get(0).get("look"), "stored quickbars look migrated to quick-controls");
            ChipBoard legacySecondBoot = new ChipBoard(chipFile, () -> 1000L, migrated::hasLook);
            check(!legacySecondBoot.discardedStored(), "cleaned chips.json reloads cleanly on second boot");
            eq("quick_control", legacySecondBoot.rows().get(0).get("variant"), "migrated variant persisted");
            // Live PUT still rejects legacy quickbar variant.
            try {
                legacySecondBoot.put("qc_2", Json.fields("text", "Lamp 2", "variant", "quickbar"));
                throw new AssertionError("live PUT accepted legacy quickbar variant");
            } catch (Api.Failure expected) {
                eq(400, expected.status, "live PUT rejects legacy quickbar variant");
            }
            // Migration write failure (e.g. read-only directory) keeps valid migrated chips in memory and preserves original file on disk,
            // AND durable look_aliases in persisted Settings still heal chips.json on a subsequent reboot!
            File roDir = Files.createTempDirectory("herald-ro-chip").toFile();
            try {
                File roChipFile = new File(roDir, "chips.json");
                String originalJson = Json.stringify(Json.fields("chips", List.of(
                        Json.fields("id", "qc_ro", "text", "Lamp", "icon", "home", "color", "#FFFFFF",
                                "priority", "normal", "kind", "control", "variant", "quickbar", "look", "spotlight",
                                "position", "bottom_left", "expires_at", null)
                )));
                Files.write(roChipFile.toPath(), originalJson.getBytes(StandardCharsets.UTF_8));
                String[] persistedSettings = new String[1];
                Settings migPersisted = new Settings("TV", Json.stringify(legacyDoc), json -> persistedSettings[0] = json,
                        new EventLog(() -> 1000L, new java.security.SecureRandom()));
                if (roDir.setWritable(false)) {
                    try {
                        ChipBoard roBoot = new ChipBoard(roChipFile, () -> 1000L, migPersisted::hasLook, migPersisted::migratedLook, migPersisted::resolveExternalLookId);
                        eq(1, roBoot.rows().size(), "valid migrated chip kept in memory on save failure");
                        eq("quick_control", roBoot.rows().get(0).get("variant"), "variant migrated in memory");
                        eq("spotlight_custom", roBoot.rows().get(0).get("look"), "look migrated in memory");
                        check(!roBoot.discardedStored(), "save failure not misclassified as corruption");
                        // good-test: 2026-12-13 — a privileged build could write through a read-only settings file.
                        eq(originalJson, new String(Files.readAllBytes(roChipFile.toPath()), StandardCharsets.UTF_8),
                                "original chips.json preserved intact on disk when migration save fails");
                        migPersisted.persistMigration();
                    } finally {
                        roDir.setWritable(true);
                    }
                    // Boot #2 from persisted settings (now with writable chips.json): durable look_aliases still remaps spotlight!
                    Settings rebootSettings = new Settings("TV", persistedSettings[0], json -> {},
                            new EventLog(() -> 1000L, new java.security.SecureRandom()));
                    rebootSettings.setEntitlements(Entitlements.memory(false));
                    ChipBoard rebootChips = new ChipBoard(roChipFile, () -> 1000L, rebootSettings::hasLook,
                            rebootSettings::migratedLook, rebootSettings::resolveExternalLookId);
                    eq("spotlight_custom", rebootChips.rows().get(0).get("look"), "durable look_aliases heals chips.json on reboot #2");
                    // External 0.6.3 automation sending look="spotlight" on a Free TV resolves to spotlight_custom (NO 402!)
                    CardSpec extCard = new CardSpec(Json.fields("title", "Motion", "look", "spotlight"), rebootSettings);
                    eq("spotlight_custom", extCard.requestedLook, "external collided look resolves to custom alias");
                    rebootSettings.enforceCard(extCard);
                    // S3: Bulk PUT chips, display.chip_look, and PUT category also honor look_aliases on Free TVs
                    rebootChips.setEntitlements(Entitlements.memory(false));
                    rebootChips.replace(Json.fields("chips", List.of(
                            Json.fields("id", "bulk1", "text", "Temp", "look", "spotlight"))));
                    eq("spotlight_custom", rebootChips.rows().get(0).get("look"), "bulk PUT /v1/chips honors look_aliases");
                    rebootSettings.put(Json.fields("display", Json.fields("chip_look", "spotlight")));
                    eq("spotlight_custom", rebootSettings.display().get("chip_look"), "PUT /v1/settings display.chip_look honors look_aliases");
                    eq("spotlight_custom", rebootSettings.putCategory("general", Json.fields("look", "spotlight")).get("look"), "PUT /v1/categories honors look_aliases");
                    // Deleting spotlight_custom prunes its alias so "spotlight" resolves to the Pro built-in again
                    rebootSettings.put(Json.fields("display", Json.fields("chip_look", "classic")));
                    rebootSettings.putCategory("general", Json.fields("look", "classic"));
                    rebootSettings.deleteLook("spotlight_custom");
                    CardSpec afterDelete = new CardSpec(Json.fields("title", "Motion", "look", "spotlight"), rebootSettings);
                    eq("spotlight", afterDelete.requestedLook, "deleting custom alias restores built-in look id");
                }
            } finally {
                deleteTree(roDir);
            }
            // Legacy 0.6.3 HA snapshot restore (PUT settings with colliding custom look and WITHOUT replace:true) succeeds!
            Settings snapTarget = new Settings("TV", null, json -> {}, new EventLog(() -> 1000L, new java.security.SecureRandom()));
            snapTarget.setEntitlements(Entitlements.memory(false));
            Map<String, Object> oldHaSnap = new LinkedHashMap<>(legacyDoc);
            oldHaSnap.remove("schema");
            oldHaSnap.remove("revision");
            Map<String, Object> oldHaNtfy = new LinkedHashMap<>(Settings.object(oldHaSnap.get("ntfy"), "ntfy"));
            oldHaNtfy.remove("token_server");
            oldHaSnap.put("ntfy", oldHaNtfy);
            snapTarget.put(oldHaSnap);
            check(snapTarget.hasLook("spotlight_custom"), "legacy snapshot without replace:true migrates colliding custom look");
            // Pro -> Free downgrade never silently drops an ntfy card saved with a Pro Look
            Entitlements ntfyEnt = Entitlements.memory(true);
            Settings ntfySettings = new Settings("TV", null, json -> {}, new EventLog(() -> 1000L, new java.security.SecureRandom()));
            ntfySettings.setEntitlements(ntfyEnt);
            Map<String, Object> ntfyProDoc = Json.fields("id", "nt_1", "category", "general", "title", "Alert", "message", "Hi", "look", "ember");
            CardSpec proNtfy = Ntfy.prepareCard(ntfyProDoc, ntfySettings);
            check(proNtfy != null && "ember".equals(proNtfy.requestedLook), "ntfy uses saved Pro look while Pro");
            ntfyEnt.setPlayPro(false);
            CardSpec freeNtfy = Ntfy.prepareCard(ntfyProDoc, ntfySettings);
            check(freeNtfy != null && freeNtfy.requestedLook == null, "ntfy falls back to Free look instead of dropping on downgrade");
            ntfyEnt.setPlayPro(true);
            CardSpec reProNtfy = Ntfy.prepareCard(ntfyProDoc, ntfySettings);
            check(reProNtfy != null && "ember".equals(reProNtfy.requestedLook), "ntfy restores saved Pro look after reactivation");
            // Corrupt stored settings JSON and unknown schema-2 stored field recover cleanly without crashing startup
            Settings badJsonSettings = new Settings("TV", "{not json", json -> {}, new EventLog(() -> 1000L, new java.security.SecureRandom()));
            check(badJsonSettings.discardedStored(), "corrupt stored settings JSON recovers cleanly");
            Map<String, Object> futureDoc = new LinkedHashMap<>(badJsonSettings.document());
            futureDoc.put("future_root_field", 123);
            Map<String, Object> futureDisp = new LinkedHashMap<>(Settings.object(futureDoc.get("display"), "display"));
            futureDisp.put("future_display_field", "x");
            futureDoc.put("display", futureDisp);
            Map<String, Object> futureNtfy = new LinkedHashMap<>(Settings.object(futureDoc.get("ntfy"), "ntfy"));
            futureNtfy.remove("token_set"); futureNtfy.put("token", ""); futureNtfy.put("token_server", "");
            futureDoc.put("ntfy", futureNtfy);
            Map<String, Object> futureMqtt = new LinkedHashMap<>(Settings.object(futureDoc.get("mqtt"), "mqtt"));
            futureMqtt.remove("password_set"); futureMqtt.put("password", "");
            futureDoc.put("mqtt", futureMqtt);
            Settings futureRecovered = new Settings("TV", Json.stringify(futureDoc), json -> {}, new EventLog(() -> 1000L, new java.security.SecureRandom()));
            check(!futureRecovered.discardedStored(), "unknown schema-2 stored fields preserved without crashing startup");
            // Explicit local deactivation persists across Entitlements reloads until reactivated
            File deactDir = Files.createTempDirectory("herald-deact").toFile();
            try {
                File tokFile = new File(deactDir, "license.token");
                Entitlements e1 = new Entitlements(tokFile);
                check(!e1.isDeactivated(), "fresh install not marked deactivated");
                e1.clearLicense();
                check(e1.isDeactivated(), "clearLicense sets deactivated opt-out");
                Entitlements e2 = new Entitlements(tokFile);
                check(e2.isDeactivated(), "deactivated marker survives reload");
            } finally {
                deleteTree(deactDir);
            }
            // Corrupt chips.json heals to an empty board instead of crashing service startup.
            Files.write(chipFile.toPath(), "{not valid json".getBytes(StandardCharsets.UTF_8));
            ChipBoard corruptBoot = new ChipBoard(chipFile, () -> 1000L, migrated::hasLook);
            check(corruptBoot.discardedStored(), "corrupt chips.json flagged as discarded");
            eq(0, corruptBoot.rows().size(), "corrupt chips.json recovers to empty board");
            // Stored settings with legacy quickbars chip_look migrate to quick-controls on restore.
            Map<String, Object> qbSettingsDoc = new LinkedHashMap<>(new Settings("TV", null, json -> {}, new EventLog(() -> 1000L, new java.security.SecureRandom())).document());
            Map<String, Object> qbDisplay = new LinkedHashMap<>(Settings.object(qbSettingsDoc.get("display"), "display"));
            qbDisplay.put("chip_look", "quickbars");
            qbSettingsDoc.put("display", qbDisplay);
            Map<String, Object> qbNtfy = new LinkedHashMap<>(Settings.object(qbSettingsDoc.get("ntfy"), "ntfy"));
            qbNtfy.remove("token_set"); qbNtfy.put("token", ""); qbNtfy.put("token_server", "");
            qbSettingsDoc.put("ntfy", qbNtfy);
            Map<String, Object> qbMqtt = new LinkedHashMap<>(Settings.object(qbSettingsDoc.get("mqtt"), "mqtt"));
            qbMqtt.remove("password_set"); qbMqtt.put("password", "");
            qbSettingsDoc.put("mqtt", qbMqtt);
            Settings qbMigrated = new Settings("TV", Json.stringify(qbSettingsDoc), json -> {}, new EventLog(() -> 1000L, new java.security.SecureRandom()));
            eq("quick-controls", qbMigrated.display().get("chip_look"), "stored quickbars chip_look migrated to quick-controls");
        } finally {
            deleteTree(migDir);
        }
        // Live PUT still rejects colliding built-in look IDs.
        try {
            migrated.put(Json.fields("looks", List.of(Json.fields("id", "spotlight", "name", "Nope", "style", Json.fields()))));
            throw new AssertionError("live PUT accepted built-in look id");
        } catch (Settings.Invalid expectedErr) {
            eq("looks.0.id", expectedErr.field, "live PUT rejects colliding look id");
        }
        // DND exempts explicitly opened HUD monitor, and HUD pause/resume emit hud events.
        Fake hudDnd = new Fake();
        hudDnd.settings.put(at("display.dnd", true));
        MonitorSpec dndMon = new MonitorSpec(Json.fields("id", "hud_dnd", "category", "camera", "visibility", "hud",
                "streams", List.of("rtsp://fixture.invalid/a")), hudDnd.settings);
        hudDnd.cards.postMonitor(dndMon);
        long hudSeq = hudDnd.events.latest();
        hudDnd.cards.setHud(true);
        eq("visible", hudDnd.cards.hudStatus().get("monitor_state"), "open HUD monitor is visible even during DND");
        CardSpec urgentDnd = new CardSpec(Json.fields("id", "urg", "title", "Urgent", "priority", "critical",
                "buttons", List.of(Json.fields("id", "dismiss", "label", "Dismiss", "action", "dismiss"))), hudDnd.settings);
        hudDnd.cards.post(urgentDnd);
        eq(false, hudDnd.cards.hudStatus().get("open"), "pause mode pauses HUD during urgent card");
        List<?> pauseEvents = hudDnd.since(hudSeq);
        check(pauseEvents.stream().anyMatch(ev -> "hud".equals(((Map<?, ?>) ev).get("type")) && Boolean.FALSE.equals(((Map<?, ?>) ev).get("open"))),
                "pauseHud emits hud open:false event");
        long resumeSeq = hudDnd.events.latest();
        hudDnd.cards.back(urgentDnd, 5000);
        eq(true, hudDnd.cards.hudStatus().get("open"), "HUD resumes after urgent card clears");
        List<?> resumeEvents = hudDnd.since(resumeSeq);
        check(resumeEvents.stream().anyMatch(ev -> "hud".equals(((Map<?, ?>) ev).get("type")) && Boolean.TRUE.equals(((Map<?, ?>) ev).get("open"))),
                "reconcileHud resume emits hud open:true event");
        // Phase 5: stateful quick-control chip fields persist cleanly.
        ok(f.route("PUT", "chips/qc_lamp", Json.fields("text", "Lamp", "icon", "mdi:lightbulb",
                "color", "#FFB74D", "state", "on", "kind", "control",
                "button", Json.fields("id", "toggle", "label", "Turn off Lamp", "keep", true))));
        error(f.route("PUT", "chips/qc_bad", Json.fields("text", "Lamp", "state", "dim")), 400, "bad chip");
        f.restart();
        List<?> qcList = (List<?>) ok(f.route("GET", "chips", Json.fields())).get("chips");
        Map<String, Object> lampRow = qcList.stream().map(x -> Settings.object(x, "chip"))
                .filter(m -> "qc_lamp".equals(m.get("id"))).findFirst().orElseThrow();
        eq("on", lampRow.get("state"), "chip state persists");
        eq("control", lampRow.get("kind"), "chip kind persists");
        // Phase 6: native structured metrics cards and sandboxed web/Lovelace cards.
        CardSpec metricCard = new CardSpec(Json.fields("title", "House Status",
                "metrics", List.of(
                        Json.fields("label", "Washer", "value", "72%", "progress", 72, "color", "#4FC3F7"),
                        Json.fields("label", "Living Room", "value", "71°F"))), f.settings);
        eq(2, metricCard.metrics.size(), "two metric rows");
        eq(72, metricCard.metrics.get(0).get("progress"), "metric progress");
        failure(() -> new CardSpec(Json.fields("title", "Bad", "metrics", List.of(Json.fields("label", "X", "progress", 101))), f.settings), 400, "bad metrics");
        CardSpec webCard = new CardSpec(Json.fields("title", "Weather",
                "web", Json.fields("url", "http://192.0.2.10:8123/lovelace/weather?kiosk", "height", 360, "zoom", 90)), f.settings);
        eq(360, webCard.web.get("height"), "web height");
        eq(90, webCard.web.get("zoom"), "web zoom");
        eq(false, webCard.web.get("interactive"), "web interactive default false");
        CardSpec webAutoCard = new CardSpec(Json.fields("title", "Auto Weather",
                "web", Json.fields("url", "https://example.invalid/widget")), f.settings);
        eq(0, webAutoCard.web.get("height"), "web height defaults to 0 (auto-fit)");
        failure(() -> new CardSpec(Json.fields("title", "Too Short",
                "web", Json.fields("url", "https://example.invalid/", "height", 80)), f.settings), 400, "bad web");
        // Light-surface chip readability math: dark text fallback on Daylight/Paper Note, preserved on dark chips.
        eq(0x161618, SurfaceStyle.chipTextColor(0xF7F7F5, 100, 0xFFFFFF, 0x161618), "white text on light chip falls back to dark");
        eq(0xFFFFFF, SurfaceStyle.chipTextColor(0x1B202A, 75, 0xFFFFFF, 0x161618), "white text preserved on dark chip");
        eq(0x161618, SurfaceStyle.chipIconColor(0xF7F7F5, 100, 0xFFFFFF, 0x161618), "white icon on light chip falls back to dark");
        check(SurfaceStyle.luminance(SurfaceStyle.chipIconColor(0xF7F7F5, 100, 0x4FC3F7, 0x161618)) < SurfaceStyle.luminance(0x4FC3F7),
                "bright colored icon deepened on light chip");
        failure(() -> new CardSpec(Json.fields("title", "Both",
                "video", Json.fields("url", "rtsp://192.0.2.10/cam"),
                "web", Json.fields("url", "https://example.invalid/")), f.settings), 400, "bad web");
        failure(() -> new CardSpec(Json.fields("title", "Bad scheme",
                "web", Json.fields("url", "file:///etc/passwd")), f.settings), 400, "bad web");
        eq(3, fromCat.get("max_lines"), "look propagates max_lines to card");
        eq("center", fromCat.get("text_align"), "look propagates text_align to card");
        eq("bottom", fromCat.get("progress_bar"), "look propagates progress_bar to card");
        MonitorSpec inherited = new MonitorSpec(Json.fields("category", "camera",
                "streams", List.of("rtsp://fixture.invalid/a", "rtsp://fixture.invalid/b")), f.settings);
        eq("brief", inherited.streams.get(0).style.fields.get("camera_header"), "look propagates camera_header to monitor");
        eq("on_focus", inherited.streams.get(1).style.fields.get("camera_buttons"), "look propagates camera_buttons to monitor");
        eq("crop", inherited.streams.get(0).style.fields.get("media_fit"), "look propagates media_fit to monitor");
        MonitorSpec overridden = new MonitorSpec(Json.fields("category", "camera",
                "streams", List.of("rtsp://fixture.invalid/a"),
                "style", Json.fields("camera_header", "overlay", "camera_buttons", "always")), f.settings);
        eq("overlay", overridden.streams.get(0).style.fields.get("camera_header"), "monitor style overrides look camera_header");
        eq("always", overridden.streams.get(0).style.fields.get("camera_buttons"), "monitor style overrides look camera_buttons");
        f.chips.put("sized", Json.fields("text", "Door", "style", Json.fields("chip_size", "small", "chip_padding", "compact")));
        Map<String, Object> chipStyle = Settings.object(f.chips.rows().get(0).get("style"), "style");
        eq("small", chipStyle.get("chip_size"), "per-chip chip_size");
        eq("compact", chipStyle.get("chip_padding"), "per-chip chip_padding");
        failure(() -> f.chips.put("bad_gap", Json.fields("text", "Door", "style", Json.fields("chip_gap", "roomy"))),
                400, "bad chip");
        eq("never", f.settings.display().get("hud_close_visibility"), "display hud_close_visibility never");
        eq("keep", f.settings.display().get("hud_on_card"), "display hud_on_card keep");
        eq(true, f.settings.display().get("clock_pill"), "display clock_pill");
        eq("short", f.settings.display().get("clock_date"), "display clock_date");
        eq(true, f.settings.display().get("clock_seconds"), "display clock_seconds");
        eq(8, f.settings.display().get("chip_max_visible"), "display chip_max_visible");
        eq("column", f.settings.display().get("chip_layout"), "display chip_layout");
        eq("column", f.settings.chipLayout("bottom_left"), "chipLayout inherits global");
        ok(f.route("PUT", "settings", Json.fields("display", Json.fields(
                "chip_layout", "row",
                "chip_layouts", Json.fields("bottom_left", "column")))));
        eq("column", f.settings.chipLayout("bottom_left"), "chipLayout per-position override");
        eq("row", f.settings.chipLayout("top_right"), "chipLayout unoverridden position falls back");
        ok(f.route("PUT", "settings", Json.fields("display", Json.fields(
                "chip_layouts", Json.fields("bottom_left", null)))));
        eq("row", f.settings.chipLayout("bottom_left"), "chipLayout null clears override");
        error(f.route("PUT", "settings", Json.fields("display", Json.fields(
                "chip_layouts", Json.fields("center", "column")))), 400, "bad settings");
        ok(f.route("PUT", "settings", Json.fields("display", Json.fields(
                "chip_layouts", Json.fields("bottom_left", "grid")))));
        eq("grid", f.settings.chipLayout("bottom_left"), "chipLayout per-position grid");
        ok(f.route("PUT", "settings", Json.fields("display", Json.fields(
                "chip_layouts", Json.fields("bottom_left", null)))));
        error(f.route("PUT", "settings", Json.fields("display", Json.fields(
                "chip_layouts", Json.fields("bottom_left", "diagonal")))), 400, "bad settings");
        eq(0, f.settings.display().get("hud_idle_timeout"), "hud_idle_timeout defaults to 0");
        ok(f.route("PUT", "settings", Json.fields("display", Json.fields("hud_idle_timeout", 45))));
        eq(45, f.settings.display().get("hud_idle_timeout"), "hud_idle_timeout updated");
        error(f.route("PUT", "settings", Json.fields("display", Json.fields("hud_idle_timeout", -1))), 400, "bad settings");
        error(f.route("PUT", "settings", Json.fields("display", Json.fields("hud_idle_timeout", 601))), 400, "bad settings");
        ok(f.route("PUT", "settings", Json.fields("display", Json.fields("hud_idle_timeout", 0))));
        eq("none", f.settings.chipDock("bottom_left"), "chipDock defaults to none");
        ok(f.route("PUT", "settings", Json.fields("display", Json.fields(
                "chip_docks", Json.fields("bottom_left", "panel")))));
        eq("panel", f.settings.chipDock("bottom_left"), "chipDock per-position panel");
        eq("none", f.settings.chipDock("top_right"), "chipDock unoverridden stays none");
        ok(f.route("PUT", "settings", Json.fields("display", Json.fields(
                "chip_docks", Json.fields("bottom_left", null)))));
        eq("none", f.settings.chipDock("bottom_left"), "chipDock null clears override");
        error(f.route("PUT", "settings", Json.fields("display", Json.fields(
                "chip_docks", Json.fields("center", "scrim")))), 400, "bad settings");
        error(f.route("PUT", "settings", Json.fields("display", Json.fields(
                "chip_docks", Json.fields("bottom_left", "blur")))), 400, "bad settings");
        ok(f.route("PUT", "settings", Json.fields("display", Json.fields("chip_layout", "column"))));
        List<Map<String, Object>> many = new ArrayList<>();
        for (int i = 0; i < 9; i++) many.add(Json.fields("id", "c" + i, "position", "top_left"));
        ChipLayout.Group wide = ChipLayout.groups(many, "top_left", 8).get("top_left");
        eq(8, wide.visible.size(), "custom chip_max_visible");
        eq(1, wide.hidden, "custom chip_max_visible overflow");
        String legacy = "{\"schema\":2,\"revision\":1,\"categories\":[{\"id\":\"camera\",\"look\":\"classic\",\"style\":{}}],\"looks\":[]}";
        Settings restored = new Settings("TV", legacy, doc -> {}, f.events);
        eq("bar", restored.effective("camera").get("camera_header"), "legacy settings default camera_header");
        eq("show", restored.effective("camera").get("live_badge"), "legacy settings default live_badge");
        eq("auto", restored.effective("camera").get("live_badge_color"), "legacy settings default live_badge_color");
        eq("normal", restored.effective("camera").get("padding"), "legacy settings default padding");
        eq("always", restored.effective("camera").get("camera_buttons"), "legacy settings default camera_buttons");
        eq("bottom_end", restored.effective("camera").get("camera_icon_buttons"), "legacy settings default camera_icon_buttons");
        eq(65, restored.effective("camera").get("camera_icon_opacity"), "legacy settings default camera_icon_opacity");
        eq("show", restored.effective("camera").get("wall_labels"), "legacy settings default wall_labels");
        eq("fit", restored.effective("camera").get("media_fit"), "legacy settings default media_fit");
        eq("bottom", restored.effective("camera").get("image_position"), "legacy settings default image_position");
        eq(0, restored.effective("camera").get("max_lines"), "legacy settings default max_lines");
        eq("start", restored.effective("camera").get("text_align"), "legacy settings default text_align");
        eq("none", restored.effective("camera").get("progress_bar"), "legacy settings default progress_bar");
        eq("medium", restored.effective("camera").get("chip_size"), "legacy settings default chip_size");
        eq(5, restored.display().get("chip_max_visible"), "legacy display default chip_max_visible");
        eq("row", restored.display().get("chip_layout"), "legacy display default chip_layout");
        eq(false, restored.display().get("clock_pill"), "legacy display default clock_pill");
        eq("none", restored.display().get("clock_date"), "legacy display default clock_date");
        eq(false, restored.display().get("clock_seconds"), "legacy display default clock_seconds");
        eq("pause", restored.display().get("hud_on_card"), "legacy display default hud_on_card");
    }

    static void iconValues() {
        Fake f = new Fake();
        for (String icon : ("none info bell door camera alarm warning home media megaphone person package tv timer check "
                + "emoji:🚪 emoji:😀😀😀😀😀😀😀😀 image:-image.1").split(" ")) {
            eq(icon, new CardSpec(Json.fields("title", "Hi", "icon", icon), f.settings).style.fields.get("icon"), "card icon");
            f.chips.put("chip", Json.fields("text", "Hi", "icon", icon));
            eq(icon, f.chips.rows().get(0).get("icon"), "chip icon");
        }
        for (String icon : List.of("emoji:", "emoji:😀".concat("a".repeat(8)), "emoji:a b", "emoji:a\u00a0",
                "emoji:a\u0007", "image:", "image:.bad", "image:" + "x".repeat(65), "unknown")) {
            failure(() -> new CardSpec(Json.fields("title", "Hi", "icon", icon), f.settings), 400, "bad style");
            failure(() -> f.chips.put("chip", Json.fields("icon", icon)), 400, "bad chip");
        }
    }

    static void schemaLoad() {
        Fake f = new Fake();
        int[] saves = {0};
        java.util.function.Consumer<String> count = doc -> saves[0]++;
        Map<String, Object> defaults = f.settings.document();
        String old = "{\"schema\":1,\"revision\":7,\"categories\":[{\"id\":\"general\","
                + "\"style\":{\"background\":\"#ABCDEF\"}}],\"mqtt\":{\"enabled\":true,\"password\":\"fixture-only\"}}";
        for (String stored : Arrays.asList(null, old, "{\"schema\":3}", "{}")) {
            Settings s = new Settings("Living Room", stored, count, f.events);
            eq(defaults, s.document(), "clean defaults");
            eq(0, s.revision(), "initial revision");
            eq(stored != null, s.discardedStored(), "discard flag");
            Map<String, Object> mqtt = s.mqttPrivate();
            eq(false, mqtt.get("enabled"), "MQTT disabled");
            check("".equals(mqtt.get("password")) && !mqtt.containsKey("password_set"), "empty private MQTT");
        }
        String synthetic = java.util.UUID.randomUUID().toString();
        f.settings.put(at("mqtt.password", synthetic));
        long seq = f.events.latest();
        Settings s = new Settings("Living Room", f.settingsJson, count, f.events);
        check(!s.discardedStored(), "accepted schema");
        eq(1, s.revision(), "loaded revision");
        Map<String, Object> privateMqtt = s.mqttPrivate();
        check(synthetic.equals(privateMqtt.get("password")) && !privateMqtt.containsKey("password_set"), "accepted private MQTT");
        privateMqtt.clear();
        check(synthetic.equals(s.mqttPrivate().get("password")), "defensive copy");
        Map<String, Object> publicMqtt = Settings.object(s.document().get("mqtt"), "mqtt");
        check(!publicMqtt.containsKey("password") && Boolean.TRUE.equals(publicMqtt.get("password_set")), "redacted");
        eq(0, saves[0], "no load writes");
        eq(1L, seq, "only explicit change emitted");
        eq(seq, f.events.latest(), "accepted load silent");
        // good-test: 2026-12-06 — a missing chip Look in saved settings must be rejected.
        try {
            new Settings("TV", "{\"schema\":2,\"revision\":1,\"display\":{\"chip_look\":\"missing\"}}", count, f.events);
            throw new AssertionError("invalid schema 2 loaded");
        } catch (Settings.Invalid invalid) { eq("display.chip_look", invalid.field, "invalid stored reference"); }
    }

    static void schemaPut() throws IOException {
        Fake f = new Fake();
        String token = f.issue("settings");
        eq(401, f.settingsRequest("GET", "/v1/hud", "unknown", Json.fields()).code, "HUD requires pairing");
        for (Map<String,Object> invalid : List.of(Json.fields(), Json.fields("open", 1),
                Json.fields("open", false, "extra", true))) {
            eq(400, f.settingsRequest("PUT", "/v1/hud", token, invalid).code, "strict HUD body");
        }
        eq(false, ok(f.settingsRequest("GET", "/v1/hud", token, Json.fields())).get("open"), "initial HUD");
        eq(409, f.settingsRequest("PUT", "/v1/hud", token, Json.fields("open", true)).code, "empty session");
        eq(200, f.settingsRequest("PUT", "/v1/hud", token, Json.fields("open", false)).code, "close empty");
        badSettings(f, token, at("display.chip_visibility", "bad"), "display.chip_visibility");
        badSettings(f, token, at("display.clock_visibility", "bad"), "display.clock_visibility");
        badSettings(f, token, at("display.hud_close_visibility", "with_cards"), "display.hud_close_visibility");
        badSettings(f, token, at("display.hud_on_card", "ignore"), "display.hud_on_card");
        badSettings(f, token, at("display.clock_size", "giant"), "display.clock_size");
        badSettings(f, token, at("display.clock_font", "script"), "display.clock_font");
        ok(f.settingsRequest("PUT", "/v1/settings", token, Json.fields("display", Json.fields("clock_font", "thin", "clock_size", "huge"))));
        eq("thin", f.settings.display().get("clock_font"), "thin clock typeface");
        eq("huge", f.settings.display().get("clock_size"), "huge clock");
        ok(f.settingsRequest("PUT", "/v1/settings", token, Json.fields("display", Json.fields("clock_font", "sans", "clock_size", "small"))));
        Map<String, Object> look = Json.fields("id", "custom", "style", Json.fields("opacity", 5));
        Map<String, Object> cat = Json.fields("id", "demo", "look", "custom", "style", Json.fields("size", "small"));
        ok(f.settingsRequest("PUT", "/v1/settings", token, Json.fields("looks", List.of(look), "categories", List.of(cat),
                "display", Json.fields("chip_look", "custom"), "compat", Json.fields("tvoverlay", Json.fields("category", "demo")))));
        Map<String, Object> before = f.settings.document();
        String saved = f.settingsJson;
        long seq = f.events.latest();
        Map<String, Object> fetched = ok(f.settingsRequest("GET", "/v1/settings", token, Json.fields()));
        eq(2.0, fetched.get("schema"), "GET schema");
        ok(f.settingsRequest("PUT", "/v1/settings", token, fetched));
        ok(f.settingsRequest("PUT", "/v1/settings", token, Json.fields()));
        for (Object schema : Arrays.asList(1, 3, 2.5, "2", null))
            badSettings(f, token, Json.fields("schema", schema, "device", Json.fields("name", "Changed")), "schema");
        badSettings(f, token, Json.fields("looks", List.of()), "categories.0.look");
        badSettings(f, token, Json.fields("looks", List.of(), "categories", List.of()), "display.chip_look");
        badSettings(f, token, Json.fields("categories", List.of(cat, Json.fields("id", "c", "look", "missing"))), "categories.1.look");
        badSettings(f, token, Json.fields("categories", List.of(cat, cat)), "categories.1.id");
        badSettings(f, token, Json.fields("looks", List.of(look, look)), "looks.1.id");
        List<Map<String, Object>> tooMany = new ArrayList<>();
        for (int i = 0; i < 33; i++) tooMany.add(Json.fields("id", "x" + i, "style", Json.fields()));
        badSettings(f, token, Json.fields("looks", tooMany), "looks");
        badSettings(f, token, Json.fields("categories", tooMany), "categories");
        eq(before, f.settings.document(), "no candidate changes published");
        check(saved.equals(f.settingsJson), "no candidate persisted");
        eq(seq, f.events.latest(), "no candidate events");
        f.settings.put(at("device.name", "Updated"));
        eq(before.get("looks"), f.settings.document().get("looks"), "omitted looks unchanged");
        eq(before.get("categories"), f.settings.document().get("categories"), "omitted categories unchanged");
        f.settings.put(Json.fields("categories", List.of()));
        Map<String, Object> compat = Settings.object(f.settings.document().get("compat"), "compat");
        eq("general", Settings.object(compat.get("tvoverlay"), "tv").get("category"), "compat fallback");
    }

    static void mixReset() throws IOException {
        Fake f = new Fake();
        String[] mix = "glass classic classic alert pill glass glass glass".split(" ");
        List<?> rows = (List<?>) ok(f.route("GET", "categories", Json.fields())).get("categories");
        for (int i = 0; i < rows.size(); i++) {
            Map<String, Object> row = Settings.object(rows.get(i), "category");
            eq(mix[i], row.get("look"), "Mix");
            eq(false, row.get("announce"), "silent default");
            eq(Json.fields(), row.get("style"), "no overrides");
            eq(Style.defaults("info", "#4FC3F7", 10, "queue", "medium", "normal").fields.keySet(), Settings.object(row.get("effective"), "effective").keySet(), "full style");
        }
        f.settings.putCategory("extra", Json.fields());
        check(!f.settings.categoryAnnounce("extra"), "custom defaults silent");
        eq("glass", f.settings.categories().get(8).get("look"), "custom default look");
        f.settings.putCategory("alarm", Json.fields("look", "pill", "announce", true, "style", Json.fields("size", "small")));
        f.settings.putCategory("alarm", Json.fields("style", Json.fields("duration", 30)));
        check(f.settings.categoryAnnounce("alarm"), "category opt-in");
        Map<String, Object> reset = Json.fields("look", "alert", "announce", false, "effective", false,
                "style", Json.fields("size", null, "duration", null));
        long seq = f.events.latest();
        ok(f.route("PUT", "categories/alarm", reset));
        eq(seq + 1, f.events.latest(), "one reset");
        Map<String, Object> alarm = f.settings.categories().get(3);
        eq("alert", alarm.get("look"), "default look restored");
        eq(false, alarm.get("announce"), "default announce restored");
        eq(Json.fields(), alarm.get("style"), "all overrides cleared");
        eq("large", f.settings.effective("alarm").get("size"), "inherited again");
        check(!f.settingsJson.contains("\"effective\""), "effective never stored");
    }

    static void chipLooks() throws IOException {
        Fake f = new Fake();
        f.settings.putLook("mine", at("style.background", "#ABCDEF"));
        f.settings.put(at("display.chip_look", "minimal"));
        for (String pos : "top_left top top_right bottom_left bottom bottom_right".split(" "))
            ok(f.route("PUT", "chips/placed", Json.fields("text", "Chip", "position", pos)));
        error(f.route("PUT", "chips/placed", Json.fields("text", "Chip", "position", "center")), 400, "bad chip");
        ok(f.route("PUT", "chips/placed", Json.fields("text", "Chip", "position", null, "look", null)));
        eq(null, f.chips.rows().get(0).get("look"), "inherit look");
        eq(null, f.chips.rows().get(0).get("position"), "inherit position");
        eq(false, f.chips.rows().get(0).containsKey("visibility"), "chip follows the TV by default");
        error(f.route("PUT", "chips/placed", Json.fields("text", "Chip", "visibility", "hud")), 400, "bad chip");
        ok(f.route("PUT", "chips/summary", Json.fields("text", "All closed", "visibility", "on_demand")));
        ok(f.route("PUT", "chips/alert", Json.fields("text", "Door open", "visibility", "always")));
        List<Map<String, Object>> mixed = f.chips.rows();
        List<String> shown = new ArrayList<>();
        for (Map<String, Object> row : f.cards.visibleChips(mixed, "with_cards", false)) shown.add((String) row.get("id"));
        eq(List.of("alert"), shown, "own visibility overrides the TV policy");
        shown.clear();
        for (Map<String, Object> row : f.cards.visibleChips(mixed, "with_cards", true)) shown.add((String) row.get("id"));
        eq(List.of("alert", "placed"), shown, "chips without their own follow the TV with a card");
        f.restart();
        eq("on_demand", f.chips.rows().stream().filter(r -> "summary".equals(r.get("id"))).findFirst().get().get("visibility"),
                "visibility persists");
        f.chips.delete("summary");
        f.chips.delete("alert");
        Map<String, Object> custom = Json.fields("id", "custom", "text", "Keep me", "position", "bottom",
                "look", "mine", "expires", 360, "priority", "high");
        ok(f.route("PUT", "chips", Json.fields("chips", List.of(custom, Json.fields("id", "second", "icon", "bell")))));
        List<Map<String, Object>> before = f.chips.rows();
        eq("custom", before.get(0).get("id"), "priority first");
        eq("bottom", before.get(0).get("position"), "position kept");
        eq("mine", before.get(0).get("look"), "name kept");
        eq("#ABCDEF", f.settings.chipVisual("mine").get("background"), "named look");
        f.settings.deleteLook("mine");
        error(f.route("PUT", "chips", Json.fields("chips", List.of(custom))), 400, "bad look");
        f.restart();
        eq(before, f.chips.rows(), "stale row, content, expiry and order preserved");
        eq(f.settings.chipVisual("minimal"), f.settings.chipVisual("mine"), "display fallback");
        f.settings.putLook("mine", at("style.corner", "large"));
        eq("large", f.settings.chipVisual((String) f.chips.rows().get(0).get("look")).get("corner"), "reattaches");
    }

    private static class Trace implements MqttTopics.Wire<RuntimeException> {
        final List<String> subscriptions = new ArrayList<>();
        final Map<String,String> retained = new LinkedHashMap<>();
        public void subscribe(String topic, int qos) {
            eq(1, qos, "command QoS");
            subscriptions.add(topic);
        }
        public void publish(String topic, String payload, int qos, boolean retain) {
            eq(topic.endsWith("/quiet") ? 0 : 1, qos, "retained QoS for " + topic);
            check(retain, "retained publication");
            retained.put(topic, payload);
        }
    }

    private static void mqttCadence() {
        long[] now = {0};
        MqttTopics topics = new MqttTopics("herald", "device", false, () -> now[0]);
        String state = topics.root + "state", quiet = topics.root + "quiet";
        String idle = "{\"sound_playing\":false}", playing = "{\"sound_playing\":true}";
        class TimedTrace extends Trace {
            boolean failQuiet;
            @Override public void publish(String topic, String payload, int qos, boolean retain) {
                if (topic.equals(quiet)) {
                    if (failQuiet) throw new IllegalStateException("quiet publish failed");
                    now[0] += 5; // Distinguish send time from completion time.
                }
                super.publish(topic, payload, qos, retain);
            }
            void expect(Map<String,String> sent) {
                eq(sent, retained, "publications at " + now[0]);
                retained.clear();
            }
        }
        TimedTrace trace = new TimedTrace();
        long initial = 3_000_000_000L;
        Map<String,String> initialTopics = Map.of(topics.root + "availability", "online", state, idle,
                quiet, "3000000000");
        topics.connected(trace, idle, initial);
        trace.expect(initialTopics);
        now[0] = 2000;
        topics.sample(trace, idle, initial + 2);
        trace.expect(Map.of());
        now[0] = 4000;
        topics.sample(trace, playing, 0);
        trace.expect(Map.of(state, playing));
        now[0] = 6000;
        topics.sample(trace, idle, 2);
        trace.expect(Map.of(state, idle));
        now[0] = 30_004;
        topics.sample(trace, idle, 26);
        trace.expect(Map.of());
        now[0] = 30_005;
        topics.sample(trace, idle, 27);
        trace.expect(Map.of(quiet, "27"));
        now[0] = 65_999;
        topics.sample(trace, idle, 27);
        trace.expect(Map.of());
        now[0] = 66_000;
        topics.sample(trace, idle, 27);
        trace.expect(Map.of(state, idle));

        trace.failQuiet = true;
        try {
            topics.sample(trace, idle, initial);
            throw new AssertionError("expected quiet publish failure");
        } catch (IllegalStateException expected) {
            eq("quiet publish failed", expected.getMessage(), "wire failure");
        }
        trace.failQuiet = false;
        topics.sample(trace, idle, initial);
        trace.expect(Map.of(quiet, "3000000000"));
        now[0] = 70_000;
        topics.connected(trace, idle, initial);
        trace.expect(initialTopics);
        now[0] = 100_004;
        topics.sample(trace, idle, 29);
        trace.expect(Map.of());
        now[0] = 100_005;
        topics.sample(trace, idle, 30);
        trace.expect(Map.of(quiet, "30"));
    }

    private static void mqttQuietDiscovery() {
        MqttTopics topics = new MqttTopics("house/custom", "device", true, () -> 0L);
        Map<String,String> configs = topics.configs("ha", "TV", "Box", "1");
        Map<String,Object> config = Json.parse(configs.get("ha/sensor/herald_device/quiet_seconds/config"));
        eq("house/custom/device/quiet", config.get("state_topic"), "quiet discovery topic");
        eq("{{ value }}", config.get("value_template"), "plain numeric payload");
        eq("s", config.get("unit_of_measurement"), "seconds");
    }

    private static void command(Fake f, String cmd, String text) {
        MqttTopics.run(cmd, text.getBytes(StandardCharsets.UTF_8), f, f.settings, f.cards, f.chips, f.requestIds);
    }

    private static void ntfyTests() throws Exception {
        Fake f = new Fake();
        String auth = f.issue("ntfy settings fixture");
        Settings s = f.settings;
        Map<String,Object> defaults = Json.fields("enabled", false, "server", "https://ntfy.sh",
                "catch_up", 120, "topics", List.of(), "token_set", false);
        eq(defaults, s.document().get("ntfy"), "ntfy defaults");
        Map<String,Object> a = Json.fields("topic", "a"), b = Json.fields("topic", "b"),
                c = Json.fields("topic", "c"), d = Json.fields("topic", "d");
        s.put(at("ntfy.topics", List.of(a, b, c, d)));
        badSettings(f, auth, at("ntfy.topics", List.of(a, b, c, d, a)), "ntfy.topics");
        badSettings(f, auth, at("ntfy.topics", List.of(a, a)), "ntfy.topics.1.topic");
        for (int n : new int[]{-1, 601}) badSettings(f, auth, at("ntfy.catch_up", n), "ntfy.catch_up");
        for (int n : new int[]{0, 600}) s.put(at("ntfy.catch_up", n));
        for (String name : List.of("", "a/b", "a".repeat(65)))
            badSettings(f, auth, at("ntfy.topics", List.of(Json.fields("topic", name))), "ntfy.topics.0.topic");
        badSettings(f, auth, at("ntfy.topics", List.of(Json.fields("topic", "a", "label", "😀".repeat(21)))), "ntfy.topics.0.label");
        Map<String,Object> custom = Json.fields("id", "local", "name", "Local", "style", Json.fields());
        a.put("look", "local");
        badSettings(f, auth, at("ntfy.topics", List.of(a)), "ntfy.topics.0.look");
        b.put("look", "local");
        c.put("look", "glass");
        s.put(Json.fields("looks", List.of(custom), "ntfy", Json.fields("topics", List.of(a,b,c))));
        int revision = s.revision();
        badSettings(f, auth, Json.fields("looks", List.of()), "ntfy.topics.0.look");
        eq(revision, s.revision(), "atomic rejection");
        eq("local", Settings.topics(s.ntfyPrivate()).get(0).get("look"), "retained reference");
        ok(f.request("DELETE", "/v1/looks/local", bearer(auth), ""));
        eq(revision + 1, s.revision(), "single delete revision");
        for (int i = 0; i < 3; i++) eq(i == 2 ? "glass" : null, Settings.topics(s.ntfyPrivate()).get(i).get("look"), "delete references");
        pass("ntfy: settings defaults, four-topic limit, unique names, catch_up bounds and topic look references (a missing look is rejected, deleting a look clears it to null)");

        String secret = java.util.UUID.randomUUID().toString();
        s.put(at("ntfy.token", secret));
        Map<String,Object> pub = Settings.object(ok(f.request("GET", "/v1/settings", bearer(auth), "")).get("ntfy"), "ntfy");
        check(Boolean.TRUE.equals(pub.get("token_set")) && !pub.containsKey("token") && !pub.containsKey("token_server")
                && !Json.stringify(pub).contains(secret), "private fields hidden");
        s.put(at("ntfy", Json.fields("token", "", "token_set", false)));
        f.restart();
        s = f.settings;
        check(secret.equals(s.ntfyPrivate().get("token")), "private value restored");
        s.put(at("ntfy.token", null));
        check("".equals(s.ntfyPrivate().get("token")), "clear");
        for (Object invalid : List.of(2, "two words", "a".repeat(257)))
            badSettings(f, auth, at("ntfy.token", invalid), "ntfy.token");
        pass("ntfy: the token is write-only: token_set on GET, empty keeps, null clears, and the private value survives a reload");

        String server = "https://notify.example";
        s.put(at("ntfy", Json.fields("server", server, "token", secret)));
        s.put(at("ntfy.server", "HTTPS://NOTIFY.EXAMPLE"));
        check(secret.equals(s.ntfyPrivate().get("token")), "canonical address keeps credential");
        s.put(at("ntfy", Json.fields("server", "https://other.example", "token", "")));
        check("".equals(s.ntfyPrivate().get("token")) && "".equals(s.ntfyPrivate().get("token_server")), "changed server clears both");
        s.put(at("ntfy", Json.fields("server", server, "token", secret)));
        check(secret.equals(s.ntfyPrivate().get("token")) && server.equals(s.ntfyPrivate().get("token_server")), "new binding");
        s.put(at("ntfy.server", "https://other.example"));
        f.restart();
        check("".equals(f.settings.ntfyPrivate().get("token")), "no credential follows a restore");
        pass("ntfy: changing the server clears the token unless a new token comes with it");

        Map<String,Object> old = Json.parse(f.settingsJson);
        old.remove("ntfy");
        Settings legacy = new Settings("TV", Json.stringify(old), json -> { throw new AssertionError("unexpected save"); }, f.events);
        eq(defaults, legacy.document().get("ntfy"), "schema 2 without group");
        pass("ntfy: a stored 0.2 settings document without ntfy loads with defaults");

        for (String good : List.of(server, "https://[::1]:8443/path", "http://10.0.0.1", "http://172.16.0.0",
                "http://172.31.255.255", "http://192.168.1.2:8080/base", "http://[fc00::1]", "http://[fdff::1]/base"))
            check(Ntfy.serverAllowed(good), "valid server");
        for (String bad : List.of("http://notify.example", "http://127.0.0.1", "http://172.32.0.0", "http://[fe80::1]",
                "http://010.1.1.1", "https://u@example.org", server + "/p/", server + "?", server + "#", "ftp://example.org", "//example.org"))
            check(!Ntfy.serverAllowed(bad), "rejected server");
        eq("https://notify.example/Prefix", Ntfy.canonical("HTTPS://Notify.Example/Prefix"), "canonical");
        pass("ntfy: server rule accepts https hosts and private http IP literals and refuses the rest");

        Map<String,Object> topic = Json.fields("topic", "events", "label", "Updates", "category", "general", "speak", false, "look", null);
        Map<String,Object> event = Json.fields("topic", "events", "event", "message", "id", "ev01", "time", 1000,
                "title", "A title", "message", "**plain text**");
        Settings mapping = legacy;
        java.util.function.Supplier<Map<String,Object>> card = () -> Ntfy.card(server, topic, event, 120, 1000, List.of(), mapping);
        for (int n = 0; n <= 5; n++) {
            if (n > 0) event.put("priority", n);
            eq(List.of("normal", "low", "low", "normal", "high", "high").get(n), card.get().get("priority"), "priority");
            eq(n == 5 ? "reminder" : "general", card.get().get("category"), "category");
        }
        topic.put("category", "alarm");
        eq("alarm", card.get().get("category"), "explicit category");
        eq(30, new CardSpec(card.get(), mapping).style.fields.get("duration"), "sticky duration capped");
        topic.put("category", "general");
        pass("ntfy: priority maps 1-2 low, 3 normal, 4 high, 5 high reminder");

        event.put("tags", List.of("unknown", "warning", "bell"));
        eq("emoji:⚠️", new CardSpec(card.get(), mapping).style.fields.get("icon"), "first recognized");
        event.put("tags", List.of("other"));
        eq("none", new CardSpec(card.get(), mapping).style.fields.get("icon"), "unknown icon");
        pass("ntfy: the first recognized tag sets an emoji: icon that CardSpec accepts, an unknown tag gives none");

        eq("A title", card.get().get("title"), "publisher title");
        eq("**plain text**", card.get().get("message"), "literal message");
        event.remove("title");
        eq("Updates", card.get().get("title"), "label fallback");
        topic.put("label", "");
        eq("Notification", card.get().get("title"), "default title");
        pass("ntfy: title falls back to the topic label, then Notification");

        event.put("expires", 999);
        eq(null, card.get(), "expired");
        event.remove("expires");
        eq(null, Ntfy.card(server, topic, event, 120, 1000, List.of("ev01"), mapping), "seen");
        pass("ntfy: expired and repeated messages are skipped");

        event.put("time", 1);
        check(Ntfy.card(server, topic, event, 0, 1000, List.of(), mapping) != null, "live has no age test");
        eq("", Ntfy.since(0, "ev01", 1, 1000), "live query omitted");
        pass("ntfy: catch_up 0 subscribes live without an age check");

        eq(null, card.get(), "too old");
        event.put("time", 880);
        check(card.get() != null, "inclusive window");
        pass("ntfy: with catch_up set, messages older than catch_up are skipped");

        eq(false, card.get().get("announce"), "silent by default");
        topic.put("speak", true);
        eq(Json.fields("timing", "now", "urgent", false, "chime", false), card.get().get("announce"), "opted in");
        event.put("priority", 4);
        eq(false, card.get().get("announce"), "lower priority silent");
        pass("ntfy: priority 5 speaks only when the topic opts in");

        eq("nt_ac5ae1acd97a02b183c3d181e3cbe276", card.get().get("id"), "hash tuple");
        pass("ntfy: card ids are nt_ plus 32 hex of the server, topic and id");

        eq("ev01", Ntfy.since(120, "ev01", 881, 1000), "recent cursor");
        eq("120s", Ntfy.since(120, "ev01", 880, 1000), "old cursor");
        eq("120s", Ntfy.since(120, "", 999, 1000), "no cursor");
        pass("ntfy: since uses the stored id inside catch_up and seconds outside it");

        String key = Ntfy.stateKey(server, "events");
        check(key.matches("[0-9a-f]{64}") && !key.equals(Ntfy.stateKey(server, "other"))
                && !key.equals(Ntfy.stateKey("https://other.example", "events")), "separate state");
        eq(key, Ntfy.stateKey("HTTPS://NOTIFY.EXAMPLE", "events"), "canonical state");
        pass("ntfy: state keys differ per server and topic");

        Ntfy.Cursor cursor = new Ntfy.Cursor("{}");
        for (int i = 0; i <= 256; i++) {
            event.put("id", "id" + i);
            cursor = new Ntfy.Cursor(cursor.advance("events", event));
        }
        eq(256, cursor.recent.size(), "persistent bounded history");
        check(!cursor.recent.contains("id0") && cursor.recent.contains("id1"), "oldest evicted");
        for (String type : List.of("open", "keepalive", "message")) {
            event.put("event", type);
            event.put("id", "ignored");
            eq(null, cursor.advance(type.equals("message") ? "another" : "events", event), "ignored event");
            eq("id256", cursor.id, "unchanged cursor");
        }
        for (Object bad : List.of("id/1", "", 5)) {
            event.put("id", bad);
            check(!Ntfy.handles("events", event), "invalid id");
        }
        event.put("id", "valid");
        event.put("time", 12.5);
        check(!Ntfy.handles("events", event), "fractional time");
        pass("ntfy: open and keepalive lines and other topics leave the cursor alone");

        for (int i = 0; i < 6; i++) {
            long base = List.of(5,10,20,40,60,60).get(i) * 1000L;
            eq(base, Ntfy.backoff(i, 0, 0), "retry base");
            eq(base * 12 / 10, Ntfy.backoff(i, 0, 1), "jitter bound");
        }
        for (int code : new int[]{401,403}) {
            eq(-1L, Ntfy.backoff(0, code, 0), "stop retrying");
            eq("unauthorized", Ntfy.httpState(code), "auth status");
        }
        eq(60000L, Ntfy.backoff(0, 429, 1), "rate limit");
        pass("ntfy: backoff runs 5 10 20 40 60 s with jitter and stops on 401 or 403");

        for (int code : new int[]{300,301,302,307,308,399}) {
            eq("error", Ntfy.httpState(code), "redirect state");
            eq(5000L, Ntfy.backoff(0, code, 0), "redirect retry");
        }
        pass("ntfy: a 3xx reply is an error with backoff");

        InputStream lines = new ByteArrayInputStream(bytes("a".repeat(16384) + "\n" + "b".repeat(16385) + "\nok\n"));
        eq(16384, Ntfy.readLine(lines).length(), "limit");
        eq("", Ntfy.readLine(lines), "over limit");
        eq("ok", Ntfy.readLine(lines), "next line");
        eq(null, Ntfy.readLine(lines), "EOF");
        eq("off", Ntfy.worst(List.of()), "no topics");
        eq("connecting", Ntfy.worst(List.of("connected", "connecting")), "waiting");
        eq("error", Ntfy.worst(List.of("error", "connecting")), "error dominates");
        eq("unauthorized", Ntfy.worst(List.of("connected", "unauthorized", "error")), "auth dominates");
        pass("ntfy: lines over 16384 bytes are dropped and status reports the worst topic state");

        String privateName = "topic-" + java.util.UUID.randomUUID(), privateBody = "body-" + java.util.UUID.randomUUID();
        String detail = secret + "/" + privateName + "/" + privateBody;
        String logged = Ntfy.logLine(3, "error", 403, new IOException(detail));
        eq("ntfy 3 error http 403 IOException", logged, "fixed fields");
        for (String privateValue : List.of(secret, privateName, privateBody, detail))
            check(!logged.contains(privateValue), "private text absent");
        eq("ntfy 1 error", Ntfy.logLine(1, detail, 0, null), "unknown event hidden");
        pass("ntfy: log lines carry the topic index and event but never the token, topic name, message text or exception message");
    }


    static void mqttTests() {
        Fake f = new Fake();
        MqttTopics topics = new MqttTopics("herald", "device", true, () -> f.now);
        String commands = topics.root + "cmd/";
        for (String name : List.of("card", "clear", "chip", "announce", "stop", "notify"))
            eq(name, topics.commandName(commands + name, false), "subscribed command " + name);
        eq(null, topics.commandName(commands + "unknown", false), "no such command");
        command(f, "card", "{\"id\":\"test\",\"message\":\"hello\"}");
        eq(1, f.cards.rows().size(), "posted");
        command(f, "clear", "{\"all\":true}");
        eq(0, f.cards.rows().size(), "cleared");
        command(f, "chip", "{\"id\":\"test\",\"text\":\"hello\"}");
        eq(1, f.chips.rows().size(), "chip stored");
        command(f, "announce", "{\"text\":\"hello\"}");
        eq(1, f.admissions, "announced");
        command(f, "stop", "any payload");
        check(!f.jobs.busy(), "stopped");
        command(f, "notify", "hello");
        eq(1, f.cards.rows().size(), "notified");
        pass("mqtt topics map each command to its API call");

        MqttTopics disabled = new MqttTopics("herald", "device", false, () -> f.now);
        Trace off = new Trace();
        disabled.connected(off, "{}", 0);
        check(off.subscriptions.isEmpty(), "commands off leaves no subscriptions");
        for (String name : MqttTopics.COMMANDS) eq(null, disabled.commandName(commands+name, false), "commands off");
        pass("mqtt commands are ignored when commands is off");

        Trace subscribe = new Trace();
        topics.connected(subscribe, "{}", 0);
        for (String topic : subscribe.subscriptions) {
            eq(null, topics.commandName(topic, true), "retained replay " + topic);
            check(topics.commandName(topic, false) != null, "fresh delivery");
        }
        for (String name : MqttTopics.COMMANDS) {
            int limit = name.equals("announce") ? 3145728 : name.equals("card") || name.equals("notify") ? 1572864 : 65536;
            failure(() -> MqttTopics.run(name, new byte[limit+1], f, f.settings, f.cards, f.chips, f.requestIds), 413, "body too large");
            // Exactly the route limit gets to its normal parser.
            if (name.equals("stop")) MqttTopics.run(name, new byte[limit], f, f.settings, f.cards, f.chips, f.requestIds);
            else failure(() -> MqttTopics.run(name, new byte[limit], f, f.settings, f.cards, f.chips, f.requestIds),
                    400, name.equals("notify") ? "message too long" : "bad json");
        }
        failure(() -> MqttTopics.run("notify", new byte[]{(byte)0xff}, f, f.settings, f.cards, f.chips, f.requestIds), 400, "bad json");
        pass("mqtt retained commands (also a retained replay on subscribe) are ignored and payloads keep the HTTP limits");

        for (int i = 0; i < 2; i++) {
            Trace session = new Trace();
            String state = "{\"cards_visible\":" + i + "}";
            topics.connected(session, state, i);
            eq(subscribe.subscriptions, session.subscriptions, "subscriptions on every connect");
            eq(6, session.subscriptions.size(), "one per command");
            eq(Map.of(topics.root+"availability","online",topics.root+"state",state, topics.root+"quiet",String.valueOf(i)), session.retained, "republished state");
        }
        pass("mqtt reconnect restores subscriptions, availability and state");

        String deviceId = "herald_device";
        Map<String,String> configs = topics.configs("homeassistant", "TV", "Box", "1");
        eq(7, configs.size(), "all discovery configs");
        for (String entity : List.of("notify/notify","binary_sensor/screen_on","binary_sensor/sound_playing",
                "binary_sensor/overlay_allowed","sensor/quiet_seconds","sensor/last_card","event/button")) {
            String[] ids = entity.split("/");
            Map<String,Object> config = Json.parse(configs.get("homeassistant/"+ids[0]+"/"+deviceId+"/"+ids[1]+"/config"));
            eq(deviceId+"_"+ids[1], config.get("unique_id"), "stable HA entity");
            eq(Map.of("identifiers",List.of(deviceId),"manufacturer","Herald","model","Box","name","TV","sw_version","1"),
                    config.get("device"), "HA device");
            eq(topics.root+"availability", config.get("availability_topic"), "availability");
            if (ids[1].equals("button")) eq(List.of("button","dismissed"),config.get("event_types"),"event types");
            if (ids[1].equals("overlay_allowed")) eq("diagnostic",config.get("entity_category"),"diagnostic");
        }
        eq(Json.fields("event_type","button","card","a","button","b"),
                MqttTopics.button(Json.fields("type","card.button","id","a","button","b")), "button payload");
        eq(Json.fields("event_type","dismissed","card","a"),
                MqttTopics.button(Json.fields("type","card.ended","reason","dismissed","id","a")), "dismiss payload");
        eq(null,MqttTopics.button(Json.fields("type","card.ended","reason","cleared")), "no synthetic dismissal");
        eq(null,MqttTopics.button(Json.fields("type","chip.button","id","load","button","done")),
                "chip actions stay on the raw event topic");
        pass("mqtt discovery payloads hold the documented entities and device");

        MqttTopics moved = new MqttTopics("house/custom", "device", true, () -> f.now);
        String base = "house/custom/device/";
        Trace trace = new Trace();
        moved.connected(trace, "{}", 0);
        for (String cmd : MqttTopics.COMMANDS) check(trace.subscriptions.contains(base+"cmd/"+cmd), "custom subscription");
        for (String key : trace.retained.keySet()) check(key.startsWith(base), "custom publication");
        for (Map.Entry<String,String> item : moved.configs("new/prefix","TV","Box","1").entrySet()) {
            check(item.getKey().startsWith("new/prefix/"), "discovery prefix");
            Map<String,Object> info = Json.parse(item.getValue());
            for (String field : List.of("command_topic","availability_topic","state_topic"))
                if (info.containsKey(field)) check(((String)info.get(field)).startsWith(base), "discovery data topic");
        }
        for (String next : new String[]{"new/prefix", null}) {
            Trace clear = new Trace();
            moved.clearOld(clear, "homeassistant", next);
            eq(configs.keySet(), clear.retained.keySet(), "old config topics");
            check(clear.retained.values().stream().allMatch(String::isEmpty), "retained tombstones");
        }
        pass("mqtt base topic and discovery prefix are applied to every topic, and old discovery is cleared on change");

        Fake g = new Fake();
        command(g,"notify","{\"text\":\"literal\"}");
        CardSpec spec = g.cards.showing().get(0).spec;
        eq("{\"text\":\"literal\"}", spec.message,"literal UTF-8 text");
        eq("",spec.title,"no title");
        eq("general",spec.category,"general card");
        command(g,"notify","x".repeat(1000));
        failure(() -> command(g,"notify","x".repeat(1001)),400,"message too long");
        command(g,"clear",Json.stringify(Json.fields("id",spec.id)));
        eq(1,g.cards.rows().size(),"delete only selected card");
        command(g,"clear","{\"category\":\"general\"}");
        eq(0,g.cards.rows().size(),"category cleared");
        command(g,"clear","{\"all\":true}");
        failure(() -> command(g,"clear","{\"all\":true,\"id\":\"a\"}"),400,"bad json");
        command(g,"chip","{\"id\":\"x\",\"text\":\"one\",\"delete\":false}");
        failure(() -> command(g,"chip","{\"id\":\"x\",\"delete\":\"true\"}"),400,"bad json");
        eq(1,g.chips.rows().size(),"only literal true deletes");
        command(g,"chip","{\"id\":\"x\",\"delete\":true}");
        eq(0,g.chips.rows().size(),"chip deleted");
        pass("mqtt notify takes plain text, clear takes id, category or all, and chip delete needs delete true");

        eq(Map.of("id","uuid","api","2","version","1.2.3"),MqttTopics.txt("uuid","1.2.3"),"NSD TXT");
        pass("discovery txt holds id, api and version");
    }

    static void compatReply(Compat compat, String peer, InputStream request, int code, String message) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        compat.handle(peer, 5001, request, out);
        Reply reply = parseResponse(out);
        eq(code, reply.code, "compat status");
        eq(Json.fields("success", code == 200, "message", message), Json.parse(reply.body), "compat response");
    }

    static void compatPost(Compat compat, String path, Map<String,Object> doc, int code, String message) throws IOException {
        String body = Json.stringify(doc);
        compatReply(compat, "192.0.2.1", stream("POST " + path + " HTTP/1.1\r\nContent-Length: "
                + bytes(body).length + "\r\n\r\n" + body), code, message);
    }

    static void compatTests() throws Exception {
        Fake f = new Fake();
        String received = "Notification received";
        String fixed = "/notify_fixed";
        f.settings.putCategory("compat_test", Json.fields("style", Json.fields("video_sound", "on")));
        f.settings.put(at("compat.tvoverlay", Json.fields("enabled", true,
                "allowed", List.of("192.0.2.0/28","2001:db8::/64"), "category", "compat_test")));
        Compat compat = new Compat(f.settings, f.cards, f.chips, () -> f.now, f, f.requestIds, "device", "0.1.0");
        for (String peer : List.of("192.0.2.16", "2001:db8:0:1::1")) {
            Counting unread = new Counting(bytes("POST /notify HTTP/1.1\r\nContent-Length: 9999999\r\n\r\n"));
            compatReply(compat, peer, unread, 403, "sender not allowed");
            eq(0, unread.calls, "denial before even the first byte");
        }
        for (String peer : List.of("192.0.2.15", "2001:db8::ffff"))
            compatReply(compat, peer, stream("POST /set/overlay HTTP/1.1\r\n\r\n"), 200, "ignored by Herald");
        pass("compat refuses a sender not on the list before reading the body, for IPv4 and IPv6 ranges");

        String[][] corners = {{"top_start","top_left"}, {"top_end","top_right"},
                {"bottom_start","bottom_left"}, {"bottom_end","bottom_right"}};
        for (String[] corner : corners) {
            compatPost(compat, "/notify", Json.fields("id","door","title","Visitor","message","At the door",
                    "source","Bell","image","https://example.invalid/a","largeIcon","invalid!",
                    "video","rtsp://example.invalid/v","corner",corner[0],"duration",8), 200, received);
            CardSpec card = f.cards.showing().get(0).spec;
            eq("door", card.id, "card id");
            eq("Visitor", card.title, "card title");
            eq("At the door", card.message, "card message");
            eq("Bell", card.from, "source");
            eq("compat_test", card.category, "configured category");
            eq(corner[1], card.style.fields.get("placement"), "mapped corner");
            eq(8, card.style.fields.get("duration"), "duration");
            eq("https://example.invalid/a", card.image.get("url"), "preferred image");
            eq("rtsp://example.invalid/v", card.video.get("url"), "video URL");
            eq(true, card.video.get("tcp"), "compat RTSP uses TCP");
            check(!card.video.containsKey("muted") && !MediaState.muted(card), "category controls video audio");
            f.attach();
        }
        check(Json.stringify(f.since(0)).contains("card.updated"), "shared board emits updates");
        pass("compat maps notify fields, corners and duration to a card, leaving video muted to the category");

        compatPost(compat, "/notify", Json.fields("id","door","message","Hi","image","mdi:bell",
                "smallIcon","https://example.invalid/ignored"), 200, received);
        eq("mdi:bell", f.cards.showing().get(0).spec.image.get("icon"), "MDI main art");
        compatPost(compat, "/notify", Json.fields("id","door","image","mdi:unknown-herald-example","largeIcon","AQI="), 200, received);
        check(Arrays.equals(new byte[]{1,2}, (byte[])f.cards.showing().get(0).spec.image.get("data")), "base64 fallback");
        pass("compat resolves MDI locally and skips unknown legacy artwork");

        compatPost(compat, fixed, Json.fields("id","bell","message","","icon","bell","iconColor","#AABBCC"), 200, received);
        eq(Json.fields("id","bell","text","","icon","bell","color","#AABBCC","priority","normal","expires_at",null,"look",null,"position",null),
                f.chips.rows().get(0), "empty text with an icon");
        compatPost(compat, fixed, Json.fields("id","bell","message",""), 400, "bad chip");
        compatPost(compat, fixed, Json.fields("id","bell","visible","false"), 400, "bad chip");
        eq(1, f.chips.rows().size(), "invalid requests preserve chip");
        compatPost(compat, fixed, Json.fields("id","bell","visible",false), 200, received);
        eq(0, f.chips.rows().size(), "explicit delete");
        pass("compat maps notify_fixed to a chip, empty message with an icon, and visible false deletes it");

        long now = f.now / 1000;
        Object[][] times = {{now + 61,61}, {Long.toString(now + 61),61}, {999999999,604800}, {"999999999",604800},
                {59,59}, {"3600",3600}, {"0059",59}, {"999999999999999999999",604800}, {"1h2m3s",3723},
                {"0y0w1d1s",86401}, {"1y",604800}, {"999999999999999999999s",604800}, {0,0}, {"0",0}, {"-0",0}};
        for (Object[] pair : times) {
            compatPost(compat, fixed, Json.fields("id","bell","message","Hi","expiration",pair[0]), 200, received);
            eq(pair[1].equals(0) ? null : Long.valueOf(now + (int)pair[1]), f.chips.rows().get(0).get("expires_at"), "expiry");
        }
        for (Object invalid : List.of("", "2s1m", "1s2s", "1w!", "1.5", "+1", "-", " 10", 1.5, false))
            compatPost(compat, fixed, Json.fields("id","bell","message","Hi","expiration",invalid), 400, "bad chip");
        pass("compat parses expiration as epoch, seconds, numeric string and duration string, capped at 604800");

        for (Object past : List.of(1000000000L, "1000000000", now - 1, Long.toString(now - 1), now, Long.toString(now), -1, "-1", "-999999999999999999999")) {
            compatPost(compat, fixed, Json.fields("id","bell","message","Hi"), 200, received);
            compatPost(compat, fixed, Json.fields("id","bell","expiration",past), 200, received);
            eq(0, f.chips.rows().size(), "past expiration deletes");
        }
        pass("compat deletes a chip whose expiration is already past");

        for (String path : List.of("/notify", fixed, "/set/settings", "/unknown")) {
            int limit = path.startsWith("/notify") ? 1572864 : 65536;
            String start = "POST " + path + " HTTP/1.1\r\nContent-Length: ";
            String head = start + (limit+1) + "\r\n\r\n";
            Counting oversized = new Counting(bytes(head + "!"));
            compatReply(compat, "192.0.2.1", oversized, 413, "body too large");
            eq(head.length(), oversized.pos, "413 consumes only headers");
            String content = path.equals(fixed) ? "{\"id\":\"bell\",\"visible\":false}" : "{\"message\":\"ok\"}";
            String full = start + limit + "\r\n\r\n" + content + " ".repeat(limit - content.length());
            boolean unknown = path.equals("/unknown");
            compatReply(compat, "192.0.2.1", stream(full), unknown ? 404 : 200,
                    unknown ? "unknown path" : path.startsWith("/set/") ? "ignored by Herald" : received);
        }
        pass("compat keeps the byte limits per route");

        for (String path : List.of("overlay", "notifications", "settings", "mqtt"))
            compatReply(compat, "192.0.2.1", stream("POST /set/" + path + " HTTP/1.1\r\nContent-Length: 1\r\n\r\n!"),
                    200, "ignored by Herald");
        compatReply(compat, "192.0.2.1", stream("GET /notify HTTP/1.1\r\n\r\n"), 405, "method not allowed");
        pass("compat answers the set routes with success and ignored");

        for (String path : List.of("/set/other","/v1/status","/"))
            compatPost(compat, path, Json.fields(), 404, "unknown path");
        pass("compat answers unknown paths with 404 in TvOverlay shape");
    }

    static Compat compatFor(Fake f, String device) {
        f.settings.put(at("compat.tvoverlay", Json.fields("enabled", true, "allowed", List.of("192.0.2.0/28"))));
        return new Compat(f.settings, f.cards, f.chips, () -> f.now, f, f.requestIds, device, "0.1.0");
    }

    /** The result of one GET, after checking the exact start openHAB looks for. */
    static Map<String,Object> compatGet(Compat compat, String path) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        compat.handle("192.0.2.1", 5001, stream("GET " + path + " HTTP/1.1\r\ncontent-length: 0\r\n\r\n"), out);
        Reply reply = parseResponse(out);
        eq(200, reply.code, path);
        check(reply.body.startsWith("{\"success\":true"), "openHAB compares the start of the body");
        Map<String,Object> body = Json.parse(reply.body);
        eq(Set.of("success", "result"), body.keySet(), "status shape");
        return Settings.object(body.get("result"), "result");
    }

    /** The way a map reads after a trip over the wire, with every number a double. */
    static Map<String,Object> wire(Object... fields) { return Json.parse(Json.stringify(Json.fields(fields))); }

    /** Posts a message the sender way, as text, and returns the card on an otherwise empty screen. */
    static CardSpec compatCard(String json) throws IOException {
        Fake f = new Fake();
        compatText(compatFor(f, "device"), "/notify", json, 200, "Notification received");
        return f.cards.showing().get(0).spec;
    }

    static Map<String,Object> compatChip(String json) throws IOException {
        Fake f = new Fake();
        compatText(compatFor(f, "device"), "/notify_fixed", json, 200, "Notification received");
        return f.chips.rows().get(0);
    }

    static void compatText(Compat compat, String path, String json, int code, String message) throws IOException {
        compatReply(compat, "192.0.2.1", stream("POST " + path + " HTTP/1.1\r\nContent-Length: "
                + bytes(json).length + "\r\n\r\n" + json), code, message);
    }

    // Messages in the shape each add-on or recipe sends, written for this test (PLAN-20261214-other-smart-homes).
    static void compatSenderTests() throws Exception {
        String received = "Notification received";
        Fake f = new Fake();
        Compat den = compatFor(f, "3f6f5d0e-0000-4000-8000-000000000001");
        Map<String,Object> all = compatGet(den, "/get");
        eq(wire(
                "status", Json.fields("id", "3f6f5d0e-0000-4000-8000-000000000001", "version", "0.1.0",
                        "isScreenOn", true, "permissionState", "GRANTED"),
                "settings", Json.fields("deviceName", "Living Room", "remotePort", 5001, "pixelShift", true),
                "notifications", Json.fields("displayNotifications", true, "displayFixedNotifications", true,
                        "notificationDuration", 10),
                "overlay", Json.fields("overlayVisibility", 0, "clockOverlayVisibility", 0, "hotCorner", "top_end")),
                all, "the whole status reply");
        for (String section : all.keySet()) eq(all.get(section), compatGet(den, "/get/" + section), section);
        eq(all.get("notifications"), compatGet(den, "/notifications?x=1"), "openHAB discovery");
        Map<String,Object> other = compatGet(compatFor(new Fake(), "3f6f5d0e-0000-4000-8000-000000000002"), "/get/status");
        check(!other.get("id").equals(Settings.object(all.get("status"), "status").get("id")), "two TVs, two ids");
        pass("compat answers GET /get and its sections with this TV's own id, so two TVs stay apart");

        f.screen = f.overlay = false;
        f.settings.put(Json.fields("display", Json.fields("dnd", true, "tint_opacity", 30, "pixel_shift", false,
                "clock_enabled", true, "clock_color", "#80FFFFFF")));
        f.settings.putCategory("general", Json.fields("style", Json.fields("placement", "center", "duration", 25)));
        all = compatGet(den, "/get");
        eq(false, Settings.object(all.get("status"), "status").get("isScreenOn"), "screen off");
        eq("DENIED", Settings.object(all.get("status"), "status").get("permissionState"), "no overlay permission");
        eq(wire("displayNotifications", false, "displayFixedNotifications", false, "notificationDuration", 25),
                all.get("notifications"), "do not disturb hides both");
        eq(wire("overlayVisibility", 30, "clockOverlayVisibility", 50), all.get("overlay"),
                "tint and clock strength; center has no TvOverlay corner");
        f.settings.put(Json.fields("display", Json.fields("dnd", false, "chip_visibility", "on_demand", "clock_color", "#FFFFFF")));
        f.settings.putCategory("general", Json.fields("style", Json.fields("show_here", false)));
        eq(wire("displayNotifications", false, "displayFixedNotifications", false, "notificationDuration", 25),
                compatGet(den, "/get/notifications"), "hidden category and chips on demand");
        eq(95.0, compatGet(den, "/get/overlay").get("clockOverlayVisibility"), "TvOverlay's range ends at 95");
        pass("compat status reports the real screen, permission, display and category values");

        f = new Fake();
        Compat compat = compatFor(f, "device");
        f.settings.put(Json.fields("mqtt", Json.fields("host", "broker.example.invalid", "username", "mqtt-user", "password", "mqtt-pass"),
                "ntfy", Json.fields("token", "ntfy-token")));
        String token = f.issue("Paired phone");
        f.card("id", "cam", "title", "Private title", "video", Json.fields("url", "rtsp://user:pass@camera.example.invalid/a"));
        f.chips.put("secret-chip", Json.fields("text", "Private chip"));
        String status = Json.stringify(compatGet(compat, "/get"));
        for (String secret : List.of(token, "Paired phone", "broker", "mqtt-", "ntfy", "camera", "rtsp", "Private", "secret-chip", "192.0.2"))
            check(!status.contains(secret), "status must not show " + secret);
        for (String path : List.of("/get/mqtt", "/get/fixed_notifications", "/get/", "/get/other", "/getx"))
            compatReply(compat, "192.0.2.1", stream("GET " + path + " HTTP/1.1\r\n\r\n"), 404, "unknown path");
        for (String path : List.of("/get", "/get/overlay", "/notifications"))
            compatText(compat, path, "{}", 405, "method not allowed");
        for (String path : List.of("/notify", "/notify_fixed", "/set/screen_on"))
            compatReply(compat, "192.0.2.1", stream("GET " + path + " HTTP/1.1\r\n\r\n"), 405, "method not allowed");
        Counting unread = new Counting(bytes("GET /get HTTP/1.1\r\n\r\n"));
        compatReply(compat, "192.0.2.16", unread, 403, "sender not allowed");
        eq(0, unread.calls, "status is denied before the first byte");
        compatReply(compat, "192.0.2.1", stream("GET /get HTTP/1.1\r\nContent-Length: 65537\r\n\r\n"), 413, "body too large");
        f.settings.put(at("compat.tvoverlay", Json.fields("enabled", false)));
        compatReply(compat, "192.0.2.1", stream("GET /get HTTP/1.1\r\n\r\n"), 403, "sender not allowed");
        pass("compat status shows no token, pairing, broker, camera or other sender, and keeps the allowlist, size and method checks");

        CardSpec card = compatCard("{\"appTitle\":\"Homey\",\"title\":\"Washer\",\"message\":\"Done\",\"corner\":\"top_start\",\"seconds\":20}");
        eq("Homey", card.from, "appTitle");
        eq(20, card.style.fields.get("duration"), "seconds");
        eq("top_left", card.style.fields.get("placement"), "corner");
        card = compatCard("{\"appTitle\":\"Homey\",\"title\":\"Gate\",\"color\":\"#12AB34\",\"smallIcon\":\"mdi:bell\","
                + "\"largeIcon\":\"mdi:gate\",\"video\":\"rtsp://192.0.2.9/gate\",\"corner\":\"bottom_end\",\"seconds\":45}");
        eq("#12AB34", card.style.fields.get("icon_color"), "color tints the small icon");
        eq("mdi:gate", card.image.get("icon"), "large icon");
        eq("rtsp://192.0.2.9/gate", card.video.get("url"), "video");
        eq(45, card.style.fields.get("duration"), "video duration");
        card = compatCard("{\"title\":\"x\",\"source\":\"Main\",\"appTitle\":\"Second\",\"duration\":8,\"seconds\":90,"
                + "\"smallIconColor\":\"#111111\",\"color\":\"#222222\"}");
        eq("Main", card.from, "the documented name wins");
        eq(8, card.style.fields.get("duration"), "duration wins");
        eq("#111111", card.style.fields.get("icon_color"), "smallIconColor wins");
        for (String path : List.of("/set/screen_on", "/add_notification_layout", "/delete_notification_layout"))
            compatText(compatFor(new Fake(), "device"), path, "not json", 200, "ignored by Herald");
        pass("compat shows Homey's cards with their app name, time and color, and acknowledges its other requests");

        card = compatCard("{\"id\":\"9999\",\"title\":\"Porch\",\"message\":\"Motion\",\"source\":\"openHAB\",\"corner\":\"top_end\","
                + "\"duration\":12,\"smallIcon\":\"mdi:cctv\",\"smallIconColor\":\"#FFFFFF\",\"image\":\"http://192.0.2.9/a.jpg?time=1\"}");
        eq("9999", card.id, "number-like id");
        eq("http://192.0.2.9/a.jpg?time=1", card.image.get("url"), "image URL");
        Map<String,Object> chip = compatChip("{\"id\":\"0\",\"message\":\"19 C\",\"icon\":\"mdi:thermometer\",\"iconColor\":\"A1B2C3\","
                + "\"messageColor\":\"#FFFFFF\",\"backgroundColor\":\"66102030\",\"borderColor\":\"\",\"shape\":\"rounded\",\"expiration\":600}");
        eq("#A1B2C3", chip.get("color"), "a color without #");
        Map<String,Object> chipStyle = Settings.object(chip.get("style"), "style");
        eq("#FFFFFF", chipStyle.get("text_color"), "text color");
        eq("#102030", chipStyle.get("background"), "background");
        eq(40, chipStyle.get("opacity"), "8 digits start with the opacity");
        check(!chipStyle.containsKey("border_color"), "an empty color is not set");
        pass("compat shows openHAB's cards and chips, with or without # in a color");

        for (String icon : List.of("http://192.0.2.9/i.png?time=1", "HTTPS://192.0.2.9/i.png", "iVBORw0KGgo".repeat(12) + "AA==")) {
            chip = compatChip("{\"id\":\"d\",\"message\":\"19 C\",\"icon\":\"" + icon + "\"}");
            eq("none", chip.get("icon"), "a picture icon is left out");
            eq("19 C", chip.get("text"), "its text stays");
            compatText(compatFor(new Fake(), "device"), "/notify_fixed", "{\"id\":\"d\",\"icon\":\"" + icon + "\"}", 400, "bad chip");
        }
        chip = compatChip("{\"id\":7,\"text\":\"On\",\"textColor\":\"00FF00\",\"icon\":\"\",\"visible\":null,\"expiration\":null}");
        eq("7", chip.get("id"), "numeric chip id");
        eq("On", chip.get("text"), "text is a second name for message");
        eq("#00FF00", Settings.object(chip.get("style"), "style").get("text_color"), "textColor");
        eq(null, chip.get("expires_at"), "null means not sent");
        f = new Fake();
        compat = compatFor(f, "device");
        compatText(compat, "/notify_fixed", "{\"id\":7,\"message\":\"On\"}", 200, received);
        compatText(compat, "/notify_fixed", "{\"id\":\"7\",\"visible\":false}", 200, received);
        eq(0, f.chips.rows().size(), "a number and its text are the same chip");
        pass("compat keeps a chip's text when its icon is a picture, and reads the second field names");

        f = new Fake();
        compat = compatFor(f, "device");
        f.settings.putCategory("general", Json.fields("announce", true));
        String ring = "{\"id\":\"Sonnette d'entr\u00e9e\",\"title\":\"On sonne\",\"duration\":";
        compatText(compat, "/notify", ring + "30}", 200, received);
        f.playSpoken(0, 1000, false);
        eq(1, f.cards.showing().size(), "a name with spaces and accents is a valid id");
        String id = f.cards.showing().get(0).spec.id;
        check(CardSpec.key(id), "stored under an id Herald can clear");
        compatText(compat, "/notify", ring + "40}", 200, received);
        f.playSpoken(1, 1000, false);
        eq(1, f.cards.showing().size(), "the same name updates the same card");
        eq(2, f.admissions, "shown and spoken twice");
        compatText(compat, "/notify", ring + "1}", 200, received);
        eq(0, f.cards.showing().size(), "sent again for one second, the card goes away");
        eq(2, f.admissions, "without speaking again");
        check(Json.stringify(f.since(0)).contains("\"cleared\""), "recorded as cleared");
        compatText(compat, "/notify", ring + "30}", 200, received);
        compatText(compat, "/notify", ring + "2}", 200, received);
        f.playSpoken(2, 1000, false);
        eq(0, f.cards.showing().size(), "a card still waiting for its voice is dropped too");
        f.settings.putCategory("general", Json.fields("announce", false));
        compatText(compat, "/notify", ring + "30}", 200, received);
        compatText(compat, "/notify", ring.replace("sonne\"", "sonne\",\"corner\":\"middle\"") + "1}", 400, "bad style");
        eq(1, f.cards.showing().size(), "a refused message changes nothing");
        for (String brief : List.of("1", "2", "\"1\""))
            eq(3, compatCard("{\"id\":\"new\",\"title\":\"x\",\"duration\":" + brief + "}").style.fields.get("duration"), "shortest card");
        pass("compat lets Jeedom take a card away with a one-second update, without a second announcement");

        card = compatCard("{\"id\":5,\"title\":\"x\",\"message\":null,\"source\":null,\"image\":\"\",\"video\":\"\",\"corner\":\"\","
                + "\"duration\":null,\"smallIconColor\":\"#\"}");
        eq("5", card.id, "numeric id");
        eq("top_right", card.style.fields.get("placement"), "the category decides the corner");
        eq(10, card.style.fields.get("duration"), "and the time");
        check(card.video == null && card.image == null, "empty media is not set");
        check(CardSpec.key(compatCard("{\"id\":\"\",\"title\":\"x\"}").id), "an empty id gets a new one");
        eq(0, compatCard("{\"title\":\"x\",\"duration\":\"0\"}").style.fields.get("duration"), "0 stays until cleared");
        pass("compat treats null and empty fields as not sent");

        String[] places = {"top_right", "top_left", "bottom_right", "bottom_left", "center"};
        for (int i = 0; i < places.length; i++) {
            card = compatCard("{\"title\":\"Gate\",\"duration\":30,\"position\":" + i
                    + ",\"media\":{\"video\":{\"uri\":\"rtsp://192.0.2.9:7447/gate\",\"width\":640}}}");
            eq(places[i], card.style.fields.get("placement"), "PiPup position " + i);
            eq("rtsp://192.0.2.9:7447/gate", card.video.get("url"), "PiPup video");
        }
        card = compatCard("{\"duration\":\"30\",\"position\":\"3\",\"title\":\"Hub\",\"titleColor\":\"#\",\"titleSize\":20,"
                + "\"message\":\"Laundry\",\"messageColor\":\"#\",\"messageSize\":20,\"backgroundColor\":\"#\","
                + "\"media\":{\"image\":{\"uri\":\"http://192.0.2.9/a.jpg\",\"width\":480}}}");
        eq(30, card.style.fields.get("duration"), "duration as text");
        eq("bottom_left", card.style.fields.get("placement"), "position as text");
        eq("http://192.0.2.9/a.jpg", card.image.get("url"), "PiPup image");
        card = compatCard("{\"title\":\"Both\",\"corner\":\"top_start\",\"position\":4,\"video\":\"rtsp://192.0.2.9/own\","
                + "\"media\":{\"video\":{\"uri\":\"rtsp://192.0.2.9/nested\"}}}");
        eq("top_left", card.style.fields.get("placement"), "corner wins");
        eq("rtsp://192.0.2.9/own", card.video.get("url"), "the TvOverlay field wins");
        card = compatCard("{\"title\":\"Page\",\"media\":{\"web\":{\"uri\":\"http://192.0.2.9/page\",\"width\":640}}}");
        check(card.web == null && card.video == null && card.image == null, "a web page stays a Pro feature of the native API");
        pass("compat reads the PiPup fields Hubitat recipes send: position, media and duration as text");

        f = new Fake();
        compat = compatFor(f, "device");
        for (String bad : List.of("\"corner\":\"middle\"", "\"corner\":5", "\"duration\":\"soon\"", "\"duration\":\"30 s\"",
                "\"duration\":-1", "\"duration\":1.5", "\"duration\":3601", "\"duration\":\"99999\"", "\"duration\":true",
                "\"position\":5", "\"position\":-1", "\"position\":1.5", "\"position\":\"top\""))
            compatText(compat, "/notify", "{\"id\":\"e\",\"title\":\"x\"," + bad + "}", 400, "bad style");
        for (String bad : List.of("1.5", "true", "{}"))
            for (String path : List.of("/notify", "/notify_fixed"))
                compatText(compat, path, "{\"id\":" + bad + ",\"title\":\"x\",\"message\":\"x\"}", 400, "bad id");
        for (String bad : List.of("\"video\":\"file:///a\"", "\"media\":{\"video\":{\"uri\":\"file:///a\"}}", "\"media\":{\"video\":\"x\"}"))
            compatText(compat, "/notify", "{\"title\":\"x\"," + bad + "}", 400, "bad video");
        compatText(compat, "/notify", "{\"title\":\"x\",\"media\":\"x\"}", 400, "bad json");
        compatText(compat, "/notify", "{\"title\":\"x\",\"image\":5}", 400, "bad image");
        compatText(compat, "/notify", "[]", 400, "bad json");
        // good-test: ha-tvoverlay_ui probes connectivity with POST /notify {} and sends expiration as numeric strings.
        compatText(compat, "/notify", "{}", 200, received);
        compatText(compat, "/notify", "{\"title\":null,\"message\":null}", 200, received);
        eq(0, f.cards.showing().size(), "empty compat probe shows no card");
        compatText(compat, "/notify", "{\"title\":\"\"}", 400, "empty card");
        f.settings.putCategory("general", Json.fields("style", Json.fields("sound", "chime")));
        compatText(compat, "/notify", "{\"id\":\"front_door\",\"title\":\"Front door\",\"message\":\"Motion\","
                + "\"corner\":\"top_start\",\"duration\":15,\"video\":\"rtsp://192.0.2.9/front\"}", 200, received);
        eq(1, f.cards.showing().size(), "tvoverlay_ui camera card shown");
        eq("chime", f.cards.showing().get(0).spec.style.fields.get("sound"), "compat card inherits category chime");
        f.cards.delete("front_door");
        for (String bad : List.of("\"iconColor\":\"red\"", "\"iconColor\":\"12345\"", "\"iconColor\":5", "\"icon\":\"mdi:not-an-icon\"",
                "\"icon\":\"file:///a.png\"", "\"visible\":\"True\"", "\"expiration\":\"\""))
            compatText(compat, "/notify_fixed", "{\"id\":\"c\",\"message\":\"x\"," + bad + "}", 400, "bad chip");
        for (String missing : List.of("{\"message\":\"x\"}", "{\"id\":\"\",\"message\":\"x\"}", "{\"id\":null,\"message\":\"x\"}"))
            compatText(compat, "/notify_fixed", missing, 400, "bad id");
        eq(0, f.cards.showing().size() + f.chips.rows().size(), "no refused message shows anything");
        pass("compat still refuses an unknown corner, position, duration, color, icon, id or video");
    }

    static void soundTransitions() {
        SoundDecision s = new SoundDecision(0);
        check(!s.playing(), "starts off");
        check(!s.sample(true, 0) && !s.sample(false, 2000), "an interrupted positive run is discarded");
        check(!s.sample(true, 4000) && s.sample(true, 6000) && s.playing(), "second consecutive true turns on");
        check(!s.sample(false, 8000) && !s.sample(false, 10000) && !s.sample(true, 12000), "still playing");
        check(!s.sample(false, 14000) && !s.sample(false, 16000), "two negatives after the reset");
        check(s.sample(false, 18000) && !s.playing() && !s.sample(false, 20000), "one falling transition");
    }

    static void soundOwnJob() {
        SoundDecision s = new SoundDecision(0);
        s.sample(true, 1000);
        s.ownJob(true, 1100);
        check(!s.sample(true, 2000) && !s.sample(false, 4000), "own samples ignored");
        s.ownJob(false, 4500);
        s.ownJob(false, 5000);
        check(!s.sample(true, 5499) && !s.playing(), "grace excludes true");
        check(s.sample(true, 5500) && s.playing(), "first eligible sample resumes the prior streak");
        s.ownJob(true, 6000);
        for (int time = 6000; time <= 10000; time += 2000)
            check(!s.sample(false, time) && s.playing(), "own samples cannot turn off an active signal");
    }

    static void soundQuietSeconds() {
        SoundDecision s = new SoundDecision(8000);
        eq(3L, s.quietSeconds(11999), "initial quiet uses service age in whole seconds");
        s.sample(true, 12000);
        eq(0L, s.quietSeconds(12999), "first positive resets quiet before turning on");
        s.sample(true, 14000);
        s.sample(true, 16000);
        s.sample(false, 18000);
        s.ownJob(true, 18100);
        s.sample(true, 20000);
        s.ownJob(false, 20100);
        s.sample(true, 21000);
        eq(5L, s.quietSeconds(21000), "ignored positives leave the last eligible true intact");
    }

    static void soundPlayers() {
        for (long first : new long[] {7, 8}) {
            long last = first == 7 ? 8 : 7;
            SoundDecision s = new SoundDecision(0);
            s.sample(true, 0);
            s.ownVideoAudio(7, true, 100);
            s.ownVideoAudio(8, true, 200);
            s.ownVideoAudio(last, true, 300);
            s.ownVideoAudio(first, false, 500);
            s.ownVideoAudio(first, false, 1000);
            check(!s.sample(true, 2000), "remaining generation owns audio");
            s.ownVideoAudio(last, false, 2100);
            s.ownVideoAudio(last, false, 2800);
            check(!s.sample(true, 3099) && s.sample(true, 3100), "only the last valid stop starts grace");
        }
        for (boolean jobLast : new boolean[] {false, true}) {
            SoundDecision s = new SoundDecision(0);
            s.sample(true, 0);
            s.ownJob(true, 100);
            s.ownVideoAudio(7, true, 200);
            if (jobLast) s.ownVideoAudio(7, false, 300);
            else s.ownJob(false, 300);
            check(!s.sample(true, 2000), "overlapping job and player suppress samples");
            if (jobLast) s.ownJob(false, 3000);
            else s.ownVideoAudio(7, false, 3000);
            check(!s.sample(true, 3999) && s.sample(true, 4000), "last source starts grace");
        }
    }

    // ---- http ----

    static void httpNoBody() throws IOException {
        ByteArrayInputStream in = stream("GET /status HTTP/1.1\r\nHost: 10.0.0.90:5002\r\nAccept: */*\r\n\r\nNEXT");
        Http.Request r = Http.readHead(in);
        eq("GET", r.method, "method");
        eq("/status", r.target, "target");
        eq("HTTP/1.1", r.version, "version");
        eq(0L, r.contentLength, "no Content-Length is 0");
        eq(4, in.available(), "nothing after the empty line is read");
        r = Http.readHead(stream("POST /stop HTTP/1.0\ncontent-length: 0\n\n"));
        eq("POST", r.method, "bare LF lines");
        eq(0L, r.contentLength, "lower-case header name");
    }

    static void httpBodyInPieces() throws IOException {
        Pieces in = new Pieces(bytes("PUT /clip/a HTTP/1.1\r\nContent-Length: 10\r\n\r\n0123456789"), 3);
        Http.Request r = Http.readHead(in);
        eq(10L, r.contentLength, "Content-Length");
        eq("0123456789", new String(Http.readBody(in, 10), StandardCharsets.UTF_8), "body");
        check(in.calls > 4, "the body came in several reads");
        Pieces shortBody = new Pieces(bytes("PUT /clip/a HTTP/1.1\r\nContent-Length: 10\r\n\r\n0123"), 2);
        Http.Request s = Http.readHead(shortBody);
        badRequest(() -> Http.readBody(shortBody, (int) s.contentLength), "a body that ends early");
    }

    static void httpHeadLimit() throws IOException {
        String prefix = "GET /status HTTP/1.1\r\nX-Pad: ";
        String suffix = "\r\n\r\n";
        int pad = Http.MAX_HEAD - prefix.length() - suffix.length();
        String exact = prefix + "p".repeat(pad) + suffix;
        eq(8192, exact.length(), "test head length");
        eq("GET", Http.readHead(stream(exact)).method, "a header block of exactly 8192 bytes is read");
        Counting over = new Counting(bytes(prefix + "p".repeat(pad + 1) + suffix + "more"));
        badRequest(() -> Http.readHead(over), "a header block of 8193 bytes");
        eq(8192L, over.bytes, "no more than 8192 bytes are read");
        badRequest(() -> Http.readHead(stream("GET /status HTTP/1.1\r\nHost: x\r\n")), "a stream that ends inside the head");
    }

    static void httpBadRequestLine() {
        for (String line : new String[] {"GET /status", "GET  /status HTTP/1.1", "GET /a b HTTP/1.1",
                " GET /status HTTP/1.1", "GET /status HTTP/1.1 ", "", "GET"}) {
            badRequest(() -> Http.readHead(stream(line + "\r\n\r\n")), "request line [" + line + "]");
        }
        for (String header : new String[] {"no colon here", ": empty name", "Bad Name: x", " folded: x"}) {
            badRequest(() -> Http.readHead(stream("GET /status HTTP/1.1\r\n" + header + "\r\n\r\n")),
                    "header line [" + header + "]");
        }
    }

    static void httpBadContentLength() throws IOException {
        for (String v : new String[] {"-1", "abc", "1.5", "", "+5", "5 5", "0x10", "1e3", "5,5"}) {
            badRequest(() -> Http.readHead(stream("PUT /clip/a HTTP/1.1\r\nContent-Length: " + v + "\r\n\r\n")),
                    "Content-Length [" + v + "]");
        }
        badRequest(() -> Http.readHead(stream("PUT /clip/a HTTP/1.1\r\nContent-Length: 1\r\nContent-Length: 2\r\n\r\n")),
                "two different Content-Length headers");
        eq(7L, Http.readHead(stream("PUT /clip/a HTTP/1.1\r\nContent-Length: 7\r\nContent-Length: 7\r\n\r\n")).contentLength,
                "the same Content-Length twice");
        eq(42L, Http.readHead(stream("PUT /clip/a HTTP/1.1\r\nContent-Length:  42 \r\n\r\n")).contentLength, "spaces around");
        eq(7L, Http.readHead(stream("PUT /clip/a HTTP/1.1\r\nContent-Length: 007\r\n\r\n")).contentLength, "leading zeros");
        eq(Long.MAX_VALUE, Http.readHead(stream("PUT /clip/a HTTP/1.1\r\nContent-Length: 99999999999999999999\r\n\r\n")).contentLength,
                "a huge length stays huge");
    }

    static void httpWrite() throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        Http.write(out, 200, OK);
        eq("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: 11\r\nConnection: close\r\n\r\n{\"ok\":true}",
                out.toString(StandardCharsets.ISO_8859_1), "200 response");
        out.reset();
        Http.write(out, 404, "{\"e\":\"\u00e9\"}");
        byte[] want = concat(bytes("HTTP/1.1 404 Not Found\r\nContent-Type: application/json\r\nContent-Length: 10\r\nConnection: close\r\n\r\n"),
                "{\"e\":\"\u00e9\"}".getBytes(StandardCharsets.UTF_8));
        check(Arrays.equals(want, out.toByteArray()), "404 response with a UTF-8 body counts bytes");
        for (int code : new int[] {400, 403, 405, 409, 413, 429, 500, 503}) {
            out.reset();
            Http.write(out, code, OK);
            check(out.toString(StandardCharsets.ISO_8859_1).startsWith("HTTP/1.1 " + code + " " + Http.reason(code) + "\r\n"),
                    "status line " + code);
            check(!Http.reason(code).equals("Status"), "reason phrase for " + code);
        }
    }

    // ---- json ----

    static void jsonReads() {
        Map<String, Object> m = Json.parse(" {\n \"s\" : \"q\\\" b\\\\ s\\/ \\b\\f\\n\\r\\t \\u00e9\\ud83d\\ude00\","
                + "\"n\":-1.5e2, \"i\":0, \"f\":0.25, \"e\":1E+2, \"t\":true, \"no\":false, \"z\":null, \"empty\":\"\" } ");
        eq("q\" b\\ s/ \b\f\n\r\t \u00e9\ud83d\ude00", m.get("s"), "escapes");
        eq(-150.0, m.get("n"), "negative exponent number");
        eq(0.0, m.get("i"), "zero");
        eq(0.25, m.get("f"), "fraction");
        eq(100.0, m.get("e"), "exponent with sign");
        eq(Boolean.TRUE, m.get("t"), "true");
        eq(Boolean.FALSE, m.get("no"), "false");
        check(m.containsKey("z") && m.get("z") == null, "null");
        eq("", m.get("empty"), "empty string");
        eq(9, m.size(), "all keys");
        eq(0, Json.parse("{}").size(), "empty object");
        eq("\"a\\\"b\\\\c\\n\\t\\u0001\\u00e9\"", Json.quote("a\"b\\c\n\t\u0001\u00e9"), "quote");
        String tricky = "line\nnext \"quoted\" back\\slash \u0000 \u001f caf\u00e9 \ud83d\ude00 /";
        eq(tricky, Json.parse("{\"k\":" + Json.quote(tricky) + "}").get("k"), "quote then parse");
    }

    static void jsonBroken() {
        for (String s : new String[] {"{\"a\":" + "[".repeat(16) + "]".repeat(16) + "}", "[1]", "{\"a\":1} x", "{\"a\":1}{}", "{\"a\":1,}",
                "{\"a\"}", "{a:1}", "{\"a\":tru}", "{\"a\":\"\\x\"}", "{\"a\":\"\\u12\"}", "{\"a\":\"\\u12g4\"}",
                "{\"a\":01}", "{\"a\":1.}", "{\"a\":-}", "{\"a\":.5}", "{\"a\":1e}", "\"a\"", "", "   ",
                "{\"a\":\"open", "{\"a\":\"ctrl\u0001\"}", "{\"a\" 1}", "{,}", "{\"a\":1 \"b\":2}", "nul",
                "{\"a\":nul}", "{\"a\":}", "{", "{\"a\":1", "{'a':1}", "{\"a\":+1}"}) {
            try {
                Json.parse(s);
            } catch (IllegalArgumentException e) {
                continue;
            }
            throw new AssertionError("json accepted [" + s + "]");
        }
        try {
            Json.parse(null);
            throw new AssertionError("json accepted null");
        } catch (IllegalArgumentException e) {
            // expected
        }
    }

    // ---- store ----

    static void storeKeys(File dir) throws IOException {
        ClipStore s = new ClipStore(dir, 10);
        for (String k : new String[] {"a", "A-z_9", "abc.wav", "_x", "-x", "a..", "x".repeat(160),
                "5b3c1e8f0c6a4d2e9f7b_en-us_8a1b2c3d4e_tts.piper.wav"}) {
            check(ClipStore.validKey(k), "good key " + k);
            eq(-1L, s.size(k), "size of an absent clip");
        }
        String[] bad = {"", "x".repeat(161), ".a", "a/b", "..", "a b", ".", "a\\b", "a%2Fb", "\u00e9", "a\n", null};
        for (String k : bad) {
            check(!ClipStore.validKey(k), "bad key " + k);
            rejects(() -> s.size(k), "size " + k);
            rejects(() -> s.touch(k), "touch " + k);
            rejects(() -> s.file(k), "file " + k);
            rejects(() -> {
                try {
                    s.put(k, new byte[] {1});
                } catch (IOException e) {
                    throw new AssertionError(e);
                }
            }, "put " + k);
        }
        check(!dir.exists() || dir.list().length == 0, "nothing was written for bad keys");
    }

    static void storePutSize(File dir) throws IOException {
        ClipStore s = new ClipStore(dir, 10);
        eq(0, s.count(), "empty store");
        s.put("k.wav", new byte[] {1, 2, 3, 4, 5});
        eq(5L, s.size("k.wav"), "size after put");
        eq(-1L, s.size("other"), "size of another key");
        eq(new File(dir, "k.wav"), s.file("k.wav"), "file");
        check(Arrays.equals(new byte[] {1, 2, 3, 4, 5}, Files.readAllBytes(s.file("k.wav").toPath())), "content");
        eq(1, s.count(), "count");
    }

    static void storeReplace(File dir) throws IOException {
        ClipStore s = new ClipStore(dir, 10);
        s.put("k", new byte[] {1, 2, 3, 4, 5});
        s.put("k", new byte[] {9, 8, 7});
        eq(3L, s.size("k"), "size after replacing");
        check(Arrays.equals(new byte[] {9, 8, 7}, Files.readAllBytes(s.file("k").toPath())), "replaced content");
        eq(List.of("k"), sorted(dir.list()), "only the clip is left in the directory");
        eq(1, s.count(), "count");
    }

    static void storePrune(File dir) throws IOException {
        ClipStore s = new ClipStore(dir, 3);
        long now = System.currentTimeMillis();
        s.put("a", new byte[] {1});
        s.put("b", new byte[] {1});
        s.put("c", new byte[] {1});
        age(s, "a", now - 3000000);
        age(s, "b", now - 2000000);
        age(s, "c", now - 1000000);
        File stale = new File(dir, "x" + ClipStore.TMP + "1");
        File fresh = new File(dir, "y" + ClipStore.TMP + "2");
        Files.write(stale.toPath(), new byte[] {1});
        Files.write(fresh.toPath(), new byte[] {1});
        check(stale.setLastModified(now - 120000), "age the stale temporary file");
        eq(3, s.count(), "temporary files are not clips");
        s.put("d", new byte[] {1});
        eq(List.of("b", "c", "d", fresh.getName()), sorted(dir.list()), "the oldest clip and the stale temporary file are gone");
        eq(3, s.count(), "count is the cap");
        age(s, "d", now - 4000000);
        s.put("e", new byte[] {1});
        eq(List.of("b", "c", "e", fresh.getName()), sorted(dir.list()), "age decides, not the order of puts");
        age(s, "e", now - 5000000);
        s.put("e", new byte[] {2});
        eq(List.of("b", "c", "e", fresh.getName()), sorted(dir.list()), "replacing a clip keeps the others");
        eq(3, s.count(), "count after replacing");
    }

    static void storeTouch(File dir) throws IOException {
        ClipStore s = new ClipStore(dir, 3);
        long now = System.currentTimeMillis();
        s.put("a", new byte[] {1});
        s.put("b", new byte[] {1});
        s.put("c", new byte[] {1});
        age(s, "a", now - 3000000);
        age(s, "b", now - 2000000);
        age(s, "c", now - 1000000);
        s.touch("a");
        check(s.file("a").lastModified() >= now - 1000, "touch sets last-modified to now");
        s.put("d", new byte[] {1});
        eq(List.of("a", "c", "d"), sorted(dir.list()), "the played clip stays, the oldest other goes");
        s.touch("missing");
        eq(-1L, s.size("missing"), "touching an absent clip creates nothing");
    }

    // ---- chime ----

    static void chimeLength(short[] pcm) {
        eq((int) (22050 * 0.32) + (int) (22050 * 0.75), pcm.length, "samples");
        eq((int) (44100 * 0.32) + (int) (44100 * 0.75), Chime.pcm(44100).length, "samples at 44100");
    }

    static void chimePeak(short[] pcm) {
        int peak = 0;
        for (short v : pcm) peak = Math.max(peak, Math.abs(v));
        check(peak >= 0.24 * 32767 && peak <= 0.26 * 32767, "peak " + peak);
        eq((short) 0, pcm[0], "first sample");
        eq((short) 0, pcm[(int) (22050 * 0.32)], "first sample of the second note");
    }

    static void chimeEnd(short[] pcm) {
        int lastSample = Math.abs(pcm[pcm.length - 1]);
        check(lastSample < 0.02 * 32767, "last sample " + lastSample);
    }

    /** Runs every example in docs/WITHOUT_HOME_ASSISTANT.md, so the page can't promise what the app refuses. */
    static void guideTests() throws Exception {
        String guide = Files.readString(java.nio.file.Path.of(System.getProperty("herald.docs"), "WITHOUT_HOME_ASSISTANT.md"));
        String tv = "3f6f5d0e-0000-4000-8000-000000000001";
        MqttTopics topics = new MqttTopics("herald", tv, true, () -> 0);
        Map<String,Integer> commands = new LinkedHashMap<>();
        List<String> replies = new ArrayList<>();
        Fake f = null;
        CardSpec doorbell = null, basic = null;
        java.util.regex.Matcher fence = java.util.regex.Pattern.compile("(?ms)^```(\\S+) ?(\\S*)\\n(.*?)^```$").matcher(guide);
        while (fence.find()) {
            String language = fence.group(1), use = fence.group(2), text = fence.group(3);
            boolean original = use.equals("original-free");
            if (original || use.startsWith("cmd/")) {
                String command = topics.commandName("herald/" + tv + "/" + (original ? "cmd/card" : use), false);
                check(command != null, "a topic the TV listens on: " + use);
                if (f == null || !command.equals("clear")) f = freeTv(original ? FreePolicy.EXISTING : FreePolicy.CURRENT);
                else check(!f.cards.showing().isEmpty(), "a card to clear");
                if (original) {
                    Fake fresh = freeTv(FreePolicy.CURRENT);
                    fresh.cards.post(basic);
                    try {
                        command(fresh, "card", text.strip());
                        throw new AssertionError("legacy layout on a new Free TV");
                    } catch (Api.Failure limit) { eq(402, limit.status, "legacy example requires four"); }
                    eq(basic, fresh.cards.showing().get(0).spec, "a rejected layout preserves the two-button card");
                }
                eq(Json.fields("cmd", command, "ok", true, "error", null), MqttTopics.run(command, bytes(text.strip()),
                        f, f.settings, f.cards, f.chips, f.requestIds), "accepted on Free: " + text);
                if (command.equals("clear")) check(f.cards.showing().isEmpty(), "cleared");
                else {
                    CardSpec card = f.cards.showing().get(0).spec;
                    if (original) doorbell = card;
                    else if (card.id.equals("doorbell")) basic = card;
                    if (command.equals("notify")) eq(text.strip(), card.message, "plain text");
                }
                commands.merge(command, 1, Integer::sum);
            } else if (use.equals("button")) {
                replies.add(text.strip());
            } else {
                check(List.of("java", "js").contains(language), "an example nobody runs: " + language);
                java.util.regex.Matcher card = java.util.regex.Pattern.compile("(?m)va?l card = '(\\{.*})'$|const card = (\\{.*});$").matcher(text);
                int found = 0;
                for (; card.find(); found++) {
                    f = freeTv(FreePolicy.CURRENT);
                    command(f, "card", card.group(1) != null ? card.group(1) : card.group(2));
                    CardSpec shown = f.cards.showing().get(0).spec;
                    eq("doorbell/coming", shown.id + "/" + shown.buttons.get(0).get("id"), "the reply the script waits for");
                }
                eq(text.contains("cmd/card") ? 1 : 0, found, "a script that sends a card holds one we can read");
                commands.merge("script", found, Integer::sum);
            }
        }
        eq(Map.of("card", 3, "notify", 1, "clear", 1, "script", 2), commands, "every example ran");
        eq(2, basic.buttons.size(), "new Free doorbell");
        eq("coming", basic.buttons.get(0).get("id"), "reply action on new Free");
        eq("dismiss", basic.buttons.get(1).get("action"), "dismiss action on new Free");
        pass("guide: card, text and clear examples respect New and Original Free");

        eq(List.of("rtsp://192.0.2.20:554/front", 60, 4), List.of(doorbell.video.get("url"), doorbell.style.fields.get("duration"),
                doorbell.buttons.size()), "the doorbell card");
        List<String> sent = new ArrayList<>();
        for (int button : new int[]{0, 3}) {
            f = freeTv();
            f.cards.post(doorbell);
            f.attach();
            long cursor = f.events.latest();
            f.cards.press(doorbell, 2);
            eq(1, f.cards.showing().size(), "Expand keeps the card");
            f.cards.press(doorbell, button);
            check(f.cards.showing().isEmpty(), "a reply closes the card");
            for (Object event : f.since(cursor)) {
                Map<String,Object> reply = MqttTopics.button(Settings.object(event, "event"));
                if (reply != null) sent.add(Json.stringify(reply));
            }
        }
        eq(sent, replies, "the replies on the page are what the TV sends, and Expand sends none");
        check(guide.contains("is exactly `" + sent.get(0) + "`"), "Hubitat compares the whole text");
        for (String key : List.of("card", "button"))
            check(sent.get(0).contains(Json.stringify(Json.fields(key, key.equals("card") ? "doorbell" : "coming"))
                    .replaceAll("[{}]", "")), "openHAB and Homey look for this text");
        List<Map<String,Object>> five = new ArrayList<>(doorbell.buttons);
        five.add(Json.fields("id", "fifth", "label", "Fifth"));
        Fake free = freeTv();
        String tooMany = Json.stringify(Json.fields("title", "Front door", "buttons", five));
        try {
            command(free, "card", tooMany);
            throw new AssertionError("five buttons on Free");
        } catch (Api.Failure limit) { eq(402, limit.status, "Free stops at four buttons"); }
        pass("guide: pressing the doorbell's buttons sends exactly the replies on the page, and Original Free stops at four buttons");

        Set<String> published = Set.of("availability", "result", "button");
        java.util.regex.Matcher topic = java.util.regex.Pattern.compile("herald/(?:<TV ID>|\\$\\{tv})/([a-z/]+)").matcher(guide);
        int count = 0;
        for (; topic.find(); count++) {
            String name = topic.group(1), full = "herald/" + tv + "/" + name;
            check(published.contains(name) || topics.commandName(full, false) != null, "unknown topic " + name);
            eq(null, topics.commandName(full, true), "a retained command is ignored");
        }
        check(count > 10, "topics found");
        pass("guide: every topic on the page exists, and a retained command is ignored");
    }

    static Fake freeTv() { return freeTv(FreePolicy.EXISTING); }

    static Fake freeTv(FreePolicy policy) {
        Fake f = new Fake();
        f.settings.setEntitlements(Entitlements.memory(false, policy));
        return f;
    }

    static TlsIdentity fixtureIdentity;

    // Serve exactly one connection. Surface exceptions from the server thread to the test.
    static byte[] exchange(ServerSocket server, Socket client, Fake f, String request) throws Exception {
        FutureTask<Void> served = new FutureTask<>(() -> {
            try (Socket socket = server.accept()) {
                socket.setSoTimeout(3000);
                if (socket instanceof SSLSocket) {
                    if (TlsIdentity.handshake((SSLSocket) socket, f.failures))
                        f.api.handle(socket.getInputStream(), socket.getOutputStream());
                } else {
                    Compat compat = new Compat(f.settings, f.cards, f.chips, () -> f.now, f, f.requestIds, "device", "0.1.0");
                    compat.handle(socket.getInetAddress().getHostAddress(), socket.getLocalPort(),
                            socket.getInputStream(), socket.getOutputStream());
                }
            }
            return null;
        });
        new Thread(served, "fixture-listener").start();
        try (Socket c = client) {
            c.setSoTimeout(5000);
            c.getOutputStream().write(bytes(request + "\r\n\r\n"));
            return c.getInputStream().readAllBytes();
        } finally {
            served.get(5, TimeUnit.SECONDS);
        }
    }

    static Map<String,Object> tlsGet(SSLContext client, ServerSocket server, Fake f, String request) throws Exception {
        Socket socket = client.getSocketFactory().createSocket(server.getInetAddress(), server.getLocalPort());
        ByteArrayOutputStream reply = new ByteArrayOutputStream();
        reply.write(exchange(server, socket, f, request));
        return ok(parseResponse(reply));
    }

    static void tlsTests() throws Exception {
        char[] password = "herald-test".toCharArray();
        KeyStore store = KeyStore.getInstance("PKCS12");
        try (InputStream in = Files.newInputStream(new File(System.getProperty("herald.tls.fixture")).toPath())) {
            store.load(in, password);
        }
        fixtureIdentity = new TlsIdentity(store, "test", password);
        Certificate cert = store.getCertificate("test");
        KeyStore trust = KeyStore.getInstance("PKCS12");
        trust.load(null, null);
        trust.setCertificateEntry("peer", cert);
        TrustManagerFactory managers = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        managers.init(trust);
        SSLContext client = SSLContext.getInstance("TLS");
        client.init(null, managers.getTrustManagers(), null);
        InetAddress addr = InetAddress.getByName("127.0.0.1");
        Fake f = new Fake();
        try (SSLServerSocket server = (SSLServerSocket) fixtureIdentity.sslContext().getServerSocketFactory()
                    .createServerSocket(0, 1, addr);
                ServerSocket compat = new ServerSocket(0, 1, addr)) {
            TlsIdentity.configure(server);
            Map<String,Object> info = tlsGet(client, server, f, "GET /v1/info HTTP/1.1");
            eq(2.0, info.get("api"), "api");
            eq(true, info.get("tls"), "tls");
            MessageDigest sha = MessageDigest.getInstance("SHA-256");
            String hex = String.format("%064x", new java.math.BigInteger(1, sha.digest(cert.getEncoded())));
            eq(hex, info.get("cert_sha256"), "cert digest");
            eq(fixtureIdentity.pin(), info.get("pin_sha256"), "info pin");
            pass("tls: info over TLS reports api 2, tls true, the fixture fingerprint and pin");
            eq(Base64.getEncoder().encodeToString(sha.digest(cert.getPublicKey().getEncoded())),
                    info.get("pin_sha256"), "SPKI digest");
            pass("tls: pin_sha256 is the base64 SHA-256 of the public key");

            byte[] rejected = exchange(server, new Socket(addr, server.getLocalPort()), f, "GET /v1/info HTTP/1.1");
            check(!new String(rejected, StandardCharsets.ISO_8859_1).contains("HTTP/"), "plaintext rejected");
            pass("tls: a plain HTTP request on the TLS port gets no HTTP reply");
            f.settings.put(at("compat.tvoverlay", Json.fields("enabled", true,
                    "port", compat.getLocalPort(), "allowed", List.of("127.0.0.1"))));
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            out.write(exchange(compat, new Socket(addr, compat.getLocalPort()), f, "POST /set/overlay HTTP/1.1"));
            eq(true, Json.parse(parseResponse(out).body).get("success"), "plain compat");
            pass("tls: a plain compat request still works while the native port is TLS");
            eq("AB12 CD34 EF56 7890", TlsIdentity.grouped("ab12cd34ef567890" + hex.substring(16)), "TV groups");
            pass("tls: the fingerprint shows as four groups of four upper-case hex digits");
            Map<String,Object> status = tlsGet(client, server, f, "GET /v1/status HTTP/1.1\r\n"
                    + bearer(f.issue("TLS fixture")).trim());
            eq(2.0, status.get("api"), "status api");
            eq(1.0, status.get("tls_failures"), "closed handshake counted once");
            pass("tls: a failed handshake closes the socket and counts tls_failures");
            eq("2", MqttTopics.txt("box", "fixture").get("api"), "TXT version");
            pass("tls: DNS-SD TXT advertises api 2");
        }
    }

    static final class Fake implements Backend {
        int redraws;
        final AtomicInteger failures = new AtomicInteger();
        public String certSha256() { return fixtureIdentity.fingerprint(); }
        public String pinSha256() { return fixtureIdentity.pin(); }
        public int tlsFailures() { return failures.get(); }
        public EventLog events() { return events; }
        String fakeEdition = "standard";
        @Override public String edition() { return fakeEdition; }
        /** null: the edition decides (Backend default); true/false: the Herald Remote Keys add-on is or is not installed. */
        Boolean fakeRemoteKeysSupported;
        @Override public boolean remoteKeysSupported() {
            return fakeRemoteKeysSupported == null ? Backend.super.remoteKeysSupported() : fakeRemoteKeysSupported;
        }
        boolean fakeAnimatedGif = true;
        @Override public boolean animatedGifSupported() { return fakeAnimatedGif; }
        boolean fakeWebView = true;
        @Override public boolean webViewAvailable() { return fakeWebView; }
        @Override public int webPages() { return fakeWebView ? 3 : 0; }
        boolean fakeTvState = false;
        List<Map<String, Object>> fakeTvApps = new ArrayList<>();
        TvControl.Artwork fakeTvArtwork = null;
        TvControl.LaunchRequest lastTvLaunch = null;
        TvControl.MediaRequest lastTvMedia = null;
        @Override public boolean tvStateSupported() { return fakeTvState; }
        @Override public List<Map<String, Object>> tvApps() { return fakeTvApps; }
        @Override public TvControl.Artwork tvArtwork() { return fakeTvArtwork; }
        @Override public Map<String, Object> tvLaunch(TvControl.LaunchRequest req) {
            lastTvLaunch = req;
            return Json.fields("package", req.pkg != null ? req.pkg : "com.example.stream",
                    "component", "com.example.stream/.MainActivity", "uri", req.uri);
        }
        @Override public Map<String, Object> tvMedia(TvControl.MediaRequest req) {
            lastTvMedia = req;
            return Json.fields("command", req.command, "method", "transport", "package", req.pkg);
        }
        List<String> outputs = List.of("speaker");
        @Override public List<String> availableOutputs() { return outputs; }
        LookGallery gallery;
        @Override public LookGallery lookGallery() { return gallery == null ? Backend.super.lookGallery() : gallery; }
        CameraDiscovery discovery;
        @Override public CameraDiscovery cameraDiscovery() {
            return discovery == null ? Backend.super.cameraDiscovery() : discovery;
        }
        Map<String, Object> ancs;
        @Override public Map<String, Object> ancsStatus() { return ancs == null ? Backend.super.ancsStatus() : ancs; }
        MediaDiagnostics diagnostics;
        MediaDiagnostics.ProbeGate probeGate;
        MediaDiagnostics.ProbeGate.Task probeTask;
        long probeTimeoutMs = 5000L;
        @Override public Map<String, Object> diagnostics() {
            return diagnostics == null ? Backend.super.diagnostics() : diagnostics.snapshot();
        }
        @Override public Map<String, Object> runDiagnosticsProbe() {
            if (probeGate == null || probeTask == null) return Backend.super.runDiagnosticsProbe();
            return probeGate.run(probeTimeoutMs, probeTask);
        }
        boolean enabled = true, screen = true, overlay = true, show = true, pairingShown;
        @Override public boolean pairingVisible() { return pairingShown; }
        boolean speaking;
        @Override public boolean audioBusy() { return speaking; }
        int paintedConfirmations;
        long now = 1800000000123L;
        String saved, displayed, shownName, paired;
        final SecureRandom random = new SecureRandom();
        EventLog events;
        Auth auth;
        Api api;
        String settingsJson;
        Settings settings;
        int reboundPort;
        final AudioQueue<AnnounceSpec> jobs = new AudioQueue<>();
        RequestIds requestIds;
        ClipStore clips;
        String lastAudio = "none";
        boolean hasOutput = true, ready = true;
        AnnounceSpec accepted;
        int admissions;
        final Object admission = new Object();
        final List<SpokenCards.JobCard> spokenJobs = new ArrayList<>();
        Runnable checking = () -> {}, attaching = () -> {};
        boolean quiet, failPreparation;

        Map<String,Object> card(Object... fields) {
            Map<String,Object> doc = Json.fields("title", "fixture");
            doc.putAll(Json.fields(fields));
            return SpokenCards.post(new CardSpec(doc, settings), doc.containsKey("announce"), doc.get("announce"),
                    settings, this, cards, requestIds);
        }

        public Object admissionLock() { return admission; }

        // Remote keys (PLAN-20261209-remote-key-triggers T02): a fixed document; PUT validates like the TV.
        Map<String,Object> remoteKeysDoc = Json.fields("revision", 0, "keys", List.of(), "learning", false, "pro_required", false);
        final List<Map<String,Object>> remoteKeyPuts = new ArrayList<>();
        int learnSeconds;
        boolean remotePaused;
        public void pauseRemoteKeys(boolean paused) { remotePaused = paused; }
        public Map<String,Object> remoteKeys() { return remoteKeysDoc; }
        public Map<String,Object> putRemoteKeys(Map<String,Object> body) {
            RemoteKeys.parse(body.get("keys"));
            remoteKeyPuts.add(body);
            return remoteKeysDoc;
        }
        Map<String, Map<String, String>> keyLabels = Map.of();
        public Map<String,Object> remoteKeyLabels() { return Json.fields("labels", keyLabels); }
        public Map<String,Object> putRemoteKeyLabels(Map<String,Object> body) {
            keyLabels = RemoteKeyLabels.parse(body);
            return remoteKeyLabels();
        }
        public Map<String,Object> learnRemoteKey(int timeoutSeconds) {
            learnSeconds = timeoutSeconds;
            throw new Api.Failure(408, "no key");
        }
        public Object checkSpeech(AnnounceSpec spec, boolean full) {
            check(Thread.holdsLock(cards) && Thread.holdsLock(admission), "board then admission held");
            checking.run();
            spec.checkOutput(key -> clipSize(key) >= 0, out -> hasOutput, false, AnnounceSpec.audioSettings(settings), () -> ready);
            if (quiet) throw new Api.Failure(409, "quiet hours");
            if (full) throw new Api.Failure(429, "too many request ids");
            if (jobs.full()) throw new Api.Failure(429, "busy");
            return spec;
        }
        public void queueSpeech(Object checked, String id, CardSpec owned, long generation) {
            check(Thread.holdsLock(cards) && Thread.holdsLock(admission), "apply under both locks");
            accepted = (AnnounceSpec)checked;
            jobs.add(accepted);
            spokenJobs.add(new SpokenCards.JobCard(owned, generation));
            admissions++;
        }

        void playSpoken(int i, int duration, boolean startFails) {
            SpokenCards.JobCard job = spokenJobs.get(i);
            AnnounceSpec playing = jobs.start();
            if (!failPreparation && (!playing.chime || !startFails)) job.show(cards, duration);
            job.end(cards, failPreparation || startFails ? "error" : "played");
            jobs.finished();
        }
        final File directory = new File(testRoot, java.util.UUID.randomUUID().toString());
        CardBoard cards;
        ChipBoard chips;
        ImageStore images;
        boolean playing;
        final List<CardSpec> imageAttempts = new ArrayList<>();
        int sounds;
        String token;

        Map<String,Object> post(String id, Object... patch) {
            Map<String,Object> doc = Json.fields("id", id, "message", "fixture");
            doc.putAll(Json.fields(patch));
            return cards.post(new CardSpec(doc, settings));
        }

        void attach() {
            for (CardBoard.Entry e : cards.showing()) cards.attached(e.spec, now);
        }

        Reply route(String method, String resource, Map<String,Object> doc) throws IOException {
            if (token == null) token = issue("test");
            return settingsRequest(method, "/v1/" + resource, token, doc);
        }

        /** route() for a change that must succeed, where no IOException can come up. */
        void send(String method, String resource, Map<String,Object> doc) {
            try { ok(route(method, resource, doc)); } catch (IOException e) { throw new AssertionError(e); }
        }

        List<?> since(long cursor) { return (List<?>) events.await(cursor, 0).get("events"); }

        Reply settingsRequest(String method, String path, String token, Map<String, Object> patch) throws IOException {
            return request(method, path, bearer(token), Json.stringify(patch));
        }

        Runnable onSettingsInterrupted;
        Fake() { restart(); }

        void restart() {
            WebRtcSessions.reset();
            spokenJobs.clear();
            silenceCalls.clear();
            cancelledActive.clear();
            drainedWaiting.clear();
            jobs.stop(job -> {});
            jobs.finished();
            events = new EventLog(() -> now, random);
            auth = Auth.fromJson(saved, this, events, () -> now, random);
            settings = new Settings("Living Room", settingsJson, json -> settingsJson = json, events);
            directory.mkdirs();
            requestIds = new RequestIds(new File(directory, "request-ids.json"), () -> now);
            clips = new ClipStore(new File(directory, "clips"), 200);
            chips = new ChipBoard(new File(directory, "chips.json"), () -> now, settings::hasLook);
            images = new ImageStore(new File(directory, "images"), data -> decoded(data) != null);
            cards = new CardBoard(settings, events, this, new CardBoard.Display() {
                public void changed() { redraws++; }
                public void settingsInterrupted() {
                    if (onSettingsInterrupted != null) onSettingsInterrupted.run();
                }
                public void buttonConfirmed(CardSpec spec, int index, String receipt) { paintedConfirmations++; }
                public void loadImage(CardSpec spec) {
                    imageAttempts.add(spec);
                    try {
                        images.load(spec, url -> { throw new IOException("fixture offline"); }, PureTest::decoded);
                    } catch (IOException | Api.Failure e) { cards.media(spec, "failed"); }
                }
            }, () -> now);
            api = new Api(this, auth, events, settings, (revision, port) -> reboundPort = port,
                    "device", "model", "0.1.0", cards, chips, images, requestIds);
        }

        Reply request(String method, String path, String headers, String body) throws IOException {
            return run(api, stream(method + " " + path + " HTTP/1.1\r\n" + headers
                    + "Content-Length: " + bytes(body).length + "\r\n\r\n" + body));
        }

        Reply start(String client) throws IOException {
            return request("POST", "/v1/pair/start", "", Json.stringify(Json.fields("client", client)));
        }

        Reply finish(String client, String code) throws IOException {
            return request("POST", "/v1/pair/finish", "", Json.stringify(Json.fields("client", client, "code", code)));
        }

        String issue(String name) throws IOException {
            eq(200, start(name).code, "start");
            return (String) ok(finish(name, displayed)).get("token");
        }

        public Map<String, Object> statusFields() {
            return Json.fields("battery_exempt", true, "tts_ready", false, "outputs", List.of("speaker"),
                    "audio_busy", jobs.busy(), "last_audio", lastAudio, "temp_files", 0, "clips", clips.count());
        }
        public boolean soundPlaying() { return playing; }
        final List<String> videoAudio = new ArrayList<>();
        public void ownVideoAudio(long generation, boolean playing) { videoAudio.add(generation + ":" + playing); }
        final List<String> cardFocus = new ArrayList<>();
        @Override public void holdCardFocus(String id, String mode) { cardFocus.add("hold:" + id + ":" + mode); }
        @Override public void releaseCardFocus(String id) { cardFocus.add("release:" + id); }
        public void testChime(int volume) { announce(AnnounceSpec.cardSound("chime", volume)); }
        boolean lastCardSoundUrgent;
        public void playCardSound(String sound, int volume) {
            attaching.run();
            synchronized (admission) { sounds++; }
        }
        @Override public void playCardSound(String sound, int volume, String audioFocus, boolean urgent) {
            lastCardSoundUrgent = urgent;
            playCardSound(sound, volume);
        }
        final List<Boolean> silenceCalls = new ArrayList<>();
        final List<AnnounceSpec> cancelledActive = new ArrayList<>();
        final List<AnnounceSpec> drainedWaiting = new ArrayList<>();
        @Override public void silenceForViewing(boolean cancelAll) {
            silenceCalls.add(cancelAll);
            synchronized (admission) {
                List<AnnounceSpec> drained = jobs.stopWhere(
                        spec -> cancelAll || !spec.urgent,
                        current -> {
                            current.endCard(cards, "stopped");
                            cancelledActive.add(current);
                        });
                for (AnnounceSpec spec : drained) {
                    spec.endCard(cards, "stopped");
                    drainedWaiting.add(spec);
                }
            }
        }
        public boolean screenOn() { return screen; }
        public boolean overlayAllowed() { return overlay; }
        boolean wakeable;
        int wakes;
        @Override public boolean canWake() { return wakeable; }
        @Override public void wake() { wakes++; }
        public boolean pairingAllowed() { return enabled && settings.pairingAllowed(); }
        final CameraProfiles cameraProfiles = new CameraProfiles(null, json -> {});
        public CameraProfiles cameraProfiles() { return cameraProfiles; }
        Auth.Role shownRole;
        public boolean showPairingCode(String client, String code, int seconds, Auth.Role role) {
            shownRole = role;
            if (!show) return false;
            eq(120, seconds, "overlay lifetime");
            displayed = code;
            shownName = client;
            return true;
        }
        public void hidePairingCode() { displayed = null; }
        public void showPaired(String name) { paired = name; }
        boolean storeBroken;
        int savedNow, savedLater;
        // Like the preferences: a change stays in memory when its write fails.
        public void persistAuth(String json) {
            saved = json;
            if (storeBroken) throw new Api.Failure(500, "credential store failed");
            savedNow++;
        }
        public void persistAuthLater(String json) { saved = json; savedLater++; }
        public long clipSize(String key) { return clips.size(key); }
        public boolean putClip(String key, byte[] body) {
            try { clips.put(key, body); return true; } catch (IOException e) { return false; }
        }
        public Map<String,Object> announce(AnnounceSpec spec) {
            return requestIds.admit(spec.requestId, () -> {
                        String silence = cards.audioSilenceReason(spec.urgent);
                        if (silence != null) throw new Api.Failure(409, silence);
                        spec.checkOutput(key -> clipSize(key) >= 0,
                                out -> hasOutput, false, AnnounceSpec.audioSettings(settings), () -> ready);
                    }, jobs::full, id -> {
                        accepted = spec;
                        jobs.add(spec);
                        admissions++;
                    });
        }
        public void stop() {
            for (SpokenCards.JobCard job : spokenJobs) job.end(cards, "stopped");
            spokenJobs.clear();
            jobs.stop(job -> job.endCard(cards, "stopped"));
            jobs.finished();
        }
    }

    static Map<String, Object> ok(Reply r) {
        eq(200, r.code, "success");
        return Json.parse(r.body);
    }

    static void illegal(Runnable action, String what) {
        try {
            action.run();
        } catch (IllegalArgumentException expected) {
            return;
        }
        throw new AssertionError(what + ": no IllegalArgumentException");
    }

    static void failure(Runnable action, int status, String message) {
        try {
            action.run();
        } catch (Api.Failure e) {
            eq(status, e.status, "failure status");
            eq(message, e.getMessage(), "failure reason");
            return;
        }
        throw new AssertionError("expected " + status);
    }

    static String bearer(String token) { return "Authorization: Bearer " + token + "\r\n"; }

    static void jsonNested() {
        String value = "{\"k\":" + "[".repeat(15) + "true" + "]".repeat(15) + "}";
        Object leaf = Json.parse(value).get("k");
        for (int i = 0; i < 15; i++) leaf = ((List<?>) leaf).get(0);
        eq(true, leaf, "depth 16");
        eq(value, Json.stringify(Json.parse(value)), "depth 16 serialization");
    }

    static void jsonRoundTrip() {
        Map<String, Object> original = Json.fields("nested", List.of(Json.fields("quote\"", "x\\", "n", 2.5)),
                "array", Arrays.asList(false, null, List.of()));
        eq(original, Json.parse(Json.stringify(original)), "nested round trip");
        Object list = original.get("array");
        eq(list, Json.parseValue(Json.stringify(list)), "array root round trip");
    }

    static void apiInfo() throws IOException {
        Fake f = new Fake();
        eq(Json.fields("ok", true, "app", "herald", "version", "0.1.0", "edition", "standard", "api", 2.0,
                "tls", true, "cert_sha256", f.certSha256(), "pin_sha256", f.pinSha256(),
                "id", "device", "name", "Living Room", "model", "model", "pairing", true, "companion_v1", true,
                "remote_pairing_v1", true, "busy", false),
                ok(f.request("GET", "/v1/info", "", "")), "public info");
    }

    static void apiUnauthorized() throws IOException {
        Fake f = new Fake();
        for (String header : List.of("", bearer("unknown"))) {
            for (String path : List.of("/v1/status", "/missing", "/v1/pair/start"))
                error(f.request("GET", path, header, ""), 401, "unauthorized");
        }
    }

    static void apiOversize() throws IOException {
        Fake f = new Fake();
        for (String[] route : new String[][] {{"GET /v1/status","65536"}, {"POST /v1/cards","1572864"},
                {"POST /v1/announce","3145728"}, {"PUT /v1/clips/k","4194304"}, {"PUT /v1/images/k","2097152"}}) {
            int limit = Integer.parseInt(route[1]);
            String prefix = route[0] + " HTTP/1.1\r\nContent-Length: ";
            String head = prefix + (limit + 1) + "\r\n\r\n";
            Counting wire = new Counting(bytes(head + "unread"));
            error(run(f.api, wire), 413, "body too large");
            eq((long) head.length(), wire.bytes, "rejected at end of headers");
            error(run(f.api, stream(prefix + limit + "\r\n\r\n")), 401, "unauthorized");
        }
    }

    static void apiRoutes() throws IOException {
        Fake f = new Fake();
        String auth = bearer(f.issue("test"));
        error(f.request("GET", "/v1/missing", auth, ""), 404, "unknown path");
        error(f.request("POST", "/v1/status", auth, "{"), 405, "method not allowed");
    }

    static void apiHeaders() throws IOException {
        Fake f = new Fake();
        String token = f.issue("test");
        String header = "aUthORization: bEaReR " + token + "\r\n";
        ok(f.request("GET", "/v1/status", header, ""));
        error(f.request("GET", "/v1/info", "Authorization:\r\n" + header, ""), 400, "bad request");
        error(f.request("GET", "/v1/status", bearer(token) + header, ""), 400, "bad request");
        error(f.request("GET", "/v1/status", bearer(" " + token), ""), 401, "unauthorized");
        error(run(f.api, stream("GET /v1/info invalid\r\n\r\n")), 400, "bad request");
        error(run(f.api, stream("GET /v1/info HTTP/1.1\r\nInvalid@Name: value\r\n\r\n")), 400, "bad request");
    }

    static void authStart() throws IOException {
        Fake f = new Fake();
        eq(Json.fields("ok", true, "expires_in", 120.0), ok(f.start(" phone ")), "start reply");
        check(f.displayed.matches("[0-9]{6}"), "six digit code");
        eq("phone", f.shownName, "bound trimmed name");
        error(f.start("other"), 409, "pairing in progress");
    }

    static void authStartErrors() throws IOException {
        Fake f = new Fake();
        f.enabled = false;
        f.screen = false;
        error(f.request("POST", "/v1/pair/start", "", "{"), 400, "bad json");
        error(f.start("  "), 400, "bad client");
        error(f.start("test"), 403, "pairing disabled");
        f.enabled = true;
        error(f.start("test"), 409, "screen off");
        f.screen = true;
        f.overlay = false;
        error(f.start("test"), 409, "overlay not allowed");
        f.overlay = true;
        f.show = false;
        error(f.start("test"), 409, "overlay not allowed");
        f.show = true;
        for (int i = 0; i < 16; i++) f.issue("client" + i);
        f.screen = false;
        error(f.start("test"), 409, "too many clients");
    }

    static void authTvPairWithoutOverlay() throws IOException {
        Fake f = new Fake();
        f.overlay = false;
        String code = f.auth.startTv();
        check(code != null && code.matches("[0-9]{6}"), "TV code");
        error(f.start("Home Assistant"), 409, "pairing in progress");
        Map<String, Object> paired = ok(f.finish("Home Assistant", code));
        check(paired.get("token") instanceof String && !((String) paired.get("token")).isEmpty(), "token");
        eq(null, f.displayed, "no overlay window");
        pass("auth: TV-initiated pairing completes over the API even when overlay permission is missing");
    }

    static void authIssue() throws Exception {
        Fake f = new Fake();
        String token = f.issue("test");
        check(Base64.getUrlDecoder().decode(token).length == 32 && token.matches("[A-Za-z0-9_-]{43}"), "token format");
        check(!f.saved.contains(token), "no raw credential persisted");
        StringBuilder digest = new StringBuilder();
        for (byte b : MessageDigest.getInstance("SHA-256").digest(bytes(token))) digest.append(String.format("%02x", b));
        check(f.saved.contains(digest), "stored digest");
        eq(null, f.displayed, "overlay hidden");
        eq("test", f.paired, "pairing confirmation");
        String state = f.saved;
        f.restart();
        long created = f.now / 1000;
        f.now += 59000;
        ok(f.request("GET", "/v1/status", bearer(token), ""));
        check(state.equals(f.saved), "last used writes throttled");
        f.now += 1000;
        Object clients = ok(f.request("GET", "/v1/clients", bearer(token), "")).get("clients");
        eq(List.of(Json.fields("client", "test", "created", (double) created, "last_used", (double) created + 60)),
                clients, "client metadata");
    }

    static void lock(Fake f) throws IOException {
        ok(f.start("phone"));
        for (int i = 0; i < 5; i++) error(f.finish("phone", "invalid"), 403, "wrong code");
    }

    static void authLockout() throws IOException {
        Fake f = new Fake();
        lock(f);
        eq(null, f.displayed, "cancel hides overlay");
        error(f.finish("phone", "invalid"), 404, "no pairing");
        f.now += 59999;
        error(f.start("phone"), 429, "try later");
        f.now++;
        ok(f.start("phone"));
    }

    static void authExpired() throws IOException {
        Fake f = new Fake();
        ok(f.start("phone"));
        f.now += 120000;
        error(f.finish("phone", f.displayed), 410, "pairing expired");
        eq(null, f.displayed, "expired overlay removed");
    }

    static void authRevoke() throws IOException {
        Fake f = new Fake();
        String header = bearer(f.issue("phone"));
        ok(f.request("DELETE", "/v1/clients/self", header, ""));
        error(f.request("GET", "/v1/status", header, ""), 401, "unauthorized");
        eq(2L, f.events.latest(), "pair and remove events");
        f.restart();
        error(f.request("GET", "/v1/status", header, ""), 401, "unauthorized");
    }

    static void authLastUsed() throws IOException {
        Fake f = new Fake();
        String admin = f.issue("Home Assistant");
        f.auth.startNetwork("phone", Auth.Role.MANAGER);
        String phone = f.auth.finish("phone", f.displayed, Auth.Role.MANAGER);
        eq(2, f.savedNow, "each pairing is in storage before its answer");
        String paired = f.saved;
        long start = f.now / 1000;
        for (int s = 25; s < 3600; s += 25) {
            f.now += 25000;
            ok(f.request("GET", "/v1/status", bearer(admin), ""));
            ok(f.request("GET", "/v1/status", bearer(phone), ""));
            eq((double) start + s, lastUsed(f, admin), "last use in memory");
        }
        check(paired.equals(f.saved) && f.savedLater == 0, "nothing saved within the hour");
        f.now += 25000;
        ok(f.request("GET", "/v1/status", bearer(admin), ""));
        ok(f.request("GET", "/v1/status", bearer(phone), ""));
        eq(1, f.savedLater, "one save covers every client");
        eq(2, f.savedNow, "no request waits for the save");
        f.now += 3599000;
        ok(f.request("GET", "/v1/status", bearer(admin), ""));
        eq(1, f.savedLater, "the hour counts from the save");
        eq((double) start + 3600, storedUse(f, "clients"), "a crash loses less than an hour");
        // A client that comes back after days is saved with its first request, not an hour later.
        f.now += 86400000;
        ok(f.request("GET", "/v1/status", bearer(phone), ""));
        eq((double) (f.now / 1000), storedUse(f, "companions"), "a rare client's use is saved at once");
        eq(2, f.savedNow, "still in the background");
        ok(f.request("DELETE", "/v1/clients/self", bearer(phone), ""));
        eq(3, f.savedNow, "the removal is in storage before its answer");
    }

    /** last_used as GET /v1/clients shows it. The request itself is a use of the token's client. */
    private static Object lastUsed(Fake f, String token) throws IOException {
        List<?> clients = (List<?>) ok(f.request("GET", "/v1/clients", bearer(token), "")).get("clients");
        return ((Map<?, ?>) clients.get(0)).get("last_used");
    }

    private static Object storedUse(Fake f, String group) {
        return ((Map<?, ?>) ((List<?>) Json.parse(f.saved).get(group)).get(0)).get("last_used");
    }

    static void authStoreBroken() throws IOException {
        Fake f = new Fake();
        String admin = bearer(f.issue("Home Assistant")), phone = bearer(f.issue("phone"));
        f.storeBroken = true;
        f.now += 7200000;
        ok(f.request("GET", "/v1/status", admin, ""));
        error(f.request("DELETE", "/v1/clients/self", phone, ""), 500, "credential store failed");
        // The refused removal is still in the preferences' memory, where any other save would write it out.
        check(!f.saved.contains("phone"), "refused removal");
        ok(f.request("GET", "/v1/status", admin, ""));
        check(f.saved.contains("phone"), "the next request takes a refused removal back");
        ok(f.start("other"));
        error(f.finish("other", f.displayed), 500, "credential store failed");
        ok(f.request("GET", "/v1/status", admin, ""));
        check(!f.saved.contains("other"), "the next request takes a refused pairing back");
        int saves = f.savedLater;
        ok(f.request("GET", "/v1/status", admin, ""));
        eq(saves, f.savedLater, "taken back once");
        f.storeBroken = false;
        ok(f.request("DELETE", "/v1/clients/self", phone, ""));
        ok(f.request("GET", "/v1/status", admin, ""));
        eq(saves, f.savedLater, "a stored change needs no second save");
        f.restart();
        error(f.request("GET", "/v1/status", phone, ""), 401, "unauthorized");
    }

    static void authName() throws IOException {
        Fake f = new Fake();
        ok(f.start("phone"));
        error(f.finish("other", f.displayed), 403, "wrong code");
        ok(f.finish("phone", f.displayed));
    }
    @SuppressWarnings("unchecked")
    static void authCapacity() throws Exception {
        for (boolean tv : new boolean[]{false, true}) {
            Fake f = new Fake();
            String token = f.issue("first");
            for (int i = 1; i < 15; i++) f.issue("client" + i);
            String code;
            if (tv) code = f.auth.startTv();
            else {
                ok(f.start("last"));
                code = f.displayed;
            }
            // Seed the boundary after start. Normal serialization prevents a second real
            // pairing from filling that slot while this code is active.
            java.lang.reflect.Field field = Auth.class.getDeclaredField("clients");
            field.setAccessible(true);
            List<Auth.Client> clients = (List<Auth.Client>) field.get(f.auth);
            Auth.Client extra = f.auth.authorize("Bearer " + token);
            clients.add(extra);
            error(f.finish("last", code), 409, "too many clients");
            clients.remove(15);
            ok(f.finish("last", code));
            eq(16, f.auth.clients().size(), "last available slot");
            failure(f.auth::startTv, 409, "too many clients");
        }
    }

    static void authTv() throws IOException {
        Fake f = new Fake();
        ok(f.start("phone"));
        failure(f.auth::startTv, 409, "pairing in progress");
        for (int i = 0; i < 5; i++) error(f.finish("phone", "invalid"), 403, "wrong code");
        failure(f.auth::startTv, 429, "try later");
        f.now += 60000;
        f.screen = f.overlay = false;
        String code = f.auth.startTv();
        check(code.matches("[0-9]{6}") && f.displayed == null, "local code only");
        check(code.equals(f.auth.tvCode()), "settings can display local code");
        ok(f.finish("tablet", code));
        eq(null, f.auth.tvCode(), "local code cleared");
        eq("tablet", f.auth.pairedName(), "settings confirmation");
        f.now += 5000;
        eq(null, f.auth.pairedName(), "confirmation ends");
    }

    static void authRace() throws Exception {
        Fake f = new Fake();
        String code = f.auth.startTv();
        CountDownLatch go = new CountDownLatch(1);
        List<FutureTask<Reply>> results = new ArrayList<>();
        for (int i = 0; i < 2; i++) {
            FutureTask<Reply> task = new FutureTask<>(() -> {
                check(go.await(200, TimeUnit.MILLISECONDS), "start race");
                return f.finish("phone", code);
            });
            results.add(task);
            new Thread(task).start();
        }
        go.countDown();
        List<Integer> status = new ArrayList<>();
        for (FutureTask<Reply> task : results) status.add(task.get(200, TimeUnit.MILLISECONDS).code);
        status.sort(null);
        eq(List.of(200, 404), status, "single issuance");
        eq(1, f.auth.clients().size(), "one stored credential");
    }

    static void authRestart() throws IOException {
        Fake f = new Fake();
        f.issue("existing");
        ok(f.start("phone"));
        String code = f.displayed, stream = f.events.stream;
        f.restart();
        error(f.finish("phone", code), 404, "no pairing");
        check(!stream.equals(f.events.stream) && f.events.stream.matches("[a-f0-9]{16}"), "new stream");
    }

    static void waitUntilParked(Thread thread) {
        long end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(150);
        while (thread.getState() != Thread.State.TIMED_WAITING && System.nanoTime() < end) Thread.yield();
        eq(Thread.State.TIMED_WAITING, thread.getState(), "event waiter parked");
    }

    static void eventsPoll() throws Exception {
        Fake f = new Fake();
        f.events.add("screen", Json.fields("on", false));
        Map<String, Object> ready = f.events.await(0, 150);
        eq(1, ((List<?>) ready.get("events")).size(), "immediate backlog");
        FutureTask<Map<String, Object>> task = new FutureTask<>(() -> f.events.await(1, 180));
        Thread thread = new Thread(task);
        thread.start();
        waitUntilParked(thread);
        f.events.add("screen", Json.fields("on", true));
        Map<String, Object> result = task.get(200, TimeUnit.MILLISECONDS);
        eq(2L, result.get("seq"), "woken by new event");
        eq(1, ((List<?>) result.get("events")).size(), "only newer events");
        eq(List.of(), f.events.await(2, 5).get("events"), "timeout returns empty");
    }

    static void eventsGap() {
        Fake f = new Fake();
        for (int i = 0; i < 257; i++) f.events.add("screen", Json.fields("on", true));
        Map<String, Object> oldest = f.events.await(0, 0);
        eq(true, oldest.get("gap"), "cursor too old");
        List<?> events = (List<?>) oldest.get("events");
        eq(256, events.size(), "ring capacity");
        eq(2L, ((Map<?,?>) events.get(0)).get("seq"), "oldest retained");
        eq(false, f.events.await(1, 0).get("gap"), "cursor at oldest minus one");
    }

    static void eventsWaiters() throws Exception {
        Fake f = new Fake();
        String header = bearer(f.issue("client"));
        List<FutureTask<Map<String,Object>>> tasks = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            FutureTask<Map<String,Object>> task = new FutureTask<>(() -> f.events.await(1, 190));
            tasks.add(task);
            Thread thread = new Thread(task);
            thread.start();
            waitUntilParked(thread);
        }
        error(f.request("GET", "/v1/events?after=1&wait=1", header, ""), 429, "too many waiters");
        f.events.add("screen", Json.fields("on", true));
        for (FutureTask<Map<String,Object>> task : tasks)
            eq(2L, task.get(200, TimeUnit.MILLISECONDS).get("seq"), "waiter got event");
        f.events.await(2, 2);
    }

    static void eventsReset() throws IOException {
        Fake f = new Fake();
        String header = bearer(f.issue("client"));
        Map<String, Object> result = ok(f.request("GET", "/v1/events?after=2&wait=0", header, ""));
        eq(Json.fields("ok", true, "stream", f.events.stream, "seq", 1.0, "events", List.of(),
                "gap", false, "reset", true), result, "cursor beyond latest");
    }

    static void eventsTime() {
        Fake f = new Fake();
        f.events.add("screen", Json.fields("on", true));
        List<?> events = (List<?>) f.events.await(0, 0).get("events");
        eq(Json.fields("time", f.now, "type", "screen", "on", true, "seq", 1L), events.get(0), "event wire fields");
    }

    /** What MqttLink does with it: a signal without content, then one read from its own cursor. */
    static void eventsListener() {
        EventLog log = new EventLog(() -> 0, new SecureRandom());
        List<Long> told = new ArrayList<>();
        Thread caller = Thread.currentThread();
        log.onAdded(() -> {
            eq(caller, Thread.currentThread(), "told on the adding thread");
            told.add(log.latest());
        });
        log.add("card.button", Json.fields("id", "door", "button", "open"));
        log.add("video.offer", Json.fields("token", "secret"), new Object());
        log.add("card.ended", Json.fields("id", "door", "reason", "dismissed"));
        eq(List.of(1L, 2L, 3L), told, "told after each event is stored, private ones too");
        List<Object> sent = new ArrayList<>();
        long cursor = 0;
        for (int pass = 0; pass < 2; pass++) {
            for (Object row : (List<?>) log.await(cursor, 0).get("events")) {
                Map<String, Object> event = Settings.object(row, "event");
                sent.add(MqttTopics.button(event));
                cursor = ((Number) event.get("seq")).longValue();
            }
        }
        eq(List.of(Json.fields("event_type", "button", "card", "door", "button", "open"),
                Json.fields("event_type", "dismissed", "card", "door")), sent, "one read sends both in order, the next nothing");
        List<Long> next = new ArrayList<>();
        log.onAdded(() -> next.add(log.latest()));
        log.add("screen", Json.fields("on", true));
        eq(List.of(4L), next, "a new listener takes over");
        eq(3, told.size(), "the replaced listener hears nothing");
    }

    static Fake withPolicy(FreePolicy policy, boolean paid) {
        Fake tv = new Fake();
        Entitlements access = Entitlements.memory(paid, policy);
        tv.settings.setEntitlements(access);
        tv.chips.setEntitlements(access);
        tv.api = new Api(tv, tv.auth, tv.events, tv.settings, (r, p) -> {},
                "receiver", "Fixture", "0.10.3", tv.cards, tv.chips, tv.images, tv.requestIds, access);
        return tv;
    }

    static Map<String,Object> paidFixtures() throws IOException {
        File root = new File(System.getProperty("herald.fixtures", "tests/fixtures"));
        return Json.parse(Files.readString(new File(root, "paid_r1.json").toPath()));
    }

    static void allowanceCases() throws IOException {
        File root = Files.createTempDirectory(testRoot.toPath(), "baseline").toFile();
        File marker = new File(root, FreePolicy.FILENAME);
        FreePolicy.Store disk = FreePolicy.disk(root);
        check(FreePolicy.resolve(disk, () -> false, null) == FreePolicy.CURRENT, "new on first start");
        check(FreePolicy.resolve(disk, () -> true, null) == FreePolicy.CURRENT, "new stays new after ID creation");
        check(marker.delete(), "clear isolated fixture");
        check(FreePolicy.resolve(disk, () -> true, null) == FreePolicy.EXISTING, "direct legacy update");
        check(FreePolicy.resolve(disk, () -> false, null) == FreePolicy.EXISTING, "unpair retains baseline");
        for (String bad : List.of("", "?", "x".repeat(257), "{\"v\":2,\"baseline\":\"current\"}")) {
            Files.writeString(marker.toPath(), bad);
            FreePolicy safe = FreePolicy.resolve(disk, () -> true, FreePolicy.CURRENT);
            check(safe.repair && !safe.existing, "preserve verified new baseline");
            check(FreePolicy.resolve(disk, () -> true, null).repair, "old fallback marked");
            try { FreePolicy.resolve(disk, () -> false, null); throw new AssertionError("unreadable marker"); }
            catch (IOException expected) { eq(bad, Files.readString(marker.toPath()), "no marker overwrite"); }
        }
        FreePolicy.Store failed = new FreePolicy.Store() {
            public String read() { return null; }
            public void commit(String value) throws IOException { throw new IOException("full"); }
        };
        try { FreePolicy.resolve(failed, () -> false, null); throw new AssertionError("identity before commit"); }
        catch (IOException expected) { eq("full", expected.getMessage(), "new setup retry"); }
        check(FreePolicy.resolve(failed, () -> true, null).repair, "existing fallback after failed write");
        File chips = new File(root, "chips.json");
        check(!FreePolicy.initialized("bad", "{}", "{\"schema\":2,\"revision\":0}", chips), "no default proof");
        check(FreePolicy.initialized(java.util.UUID.randomUUID().toString(), null, null, chips), "installed identity");
        Fake prior = new Fake();
        prior.issue("controller");
        check(FreePolicy.initialized(null, prior.saved, null, chips), "old pairing");
        prior.settings.putLook("sample", Json.fields("style", Json.fields()));
        check(FreePolicy.initialized(null, null, Json.stringify(prior.settings.document()), chips), "old settings");
        Files.writeString(chips.toPath(), "{\"chips\":[{\"id\":\"kept\",\"text\":\"Here\"}]}");
        check(FreePolicy.initialized(null, null, null, chips), "old chips");
        pass("Free baseline survives direct and skipped updates, settings recovery, unpairing and storage errors");

        Map<String,Object> fixtures = paidFixtures();
        int count = 0;
        for (Object row : (List<?>)fixtures.get("cases")) {
            Map<?,?> sample = (Map<?,?>)row;
            if (!List.of("android_tv", "fire_tv").contains(sample.get("platform"))) continue;
            Map<?,?> expect = (Map<?,?>)sample.get("expect");
            FreePolicy policy = "current".equals(sample.get("baseline")) ? FreePolicy.CURRENT : FreePolicy.EXISTING;
            boolean paid = List.of("pro","complete").contains(sample.get("license"));
            Fake tv = withPolicy(policy, paid);
            Map<String,Object> status = ok(tv.route("GET","status", Json.fields()));
            eq(expect.get("allowances_v1"), status.get("allowances_v1"), "complete allowance object");
            eq(expect.get("free_card_buttons"), status.get("free_card_buttons"), "Free baseline");
            check(!ok(tv.request("GET", "/v1/info", "", "")).containsKey("allowances_v1"), "private allowances");
            for (Object item : (List<?>)fixtures.get("scenarios")) {
                Map<?,?> scene = (Map<?,?>)item;
                if (!"POST /v1/monitors".equals(scene.get("route"))) continue;
                Object result = scene.get("expect");
                int code = ((Number)(result instanceof String ? expect.get(result) : result)).intValue();
                eq(code, tv.route("POST", "monitors", CardSpec.object(scene.get("body"),"monitor")).code,
                        "monitor vector " + scene.get("id"));
            }
            count++;
        }
        eq(20,count,"all Android and Fire matrix cases");
        Fake tv = withPolicy(FreePolicy.CURRENT, false);
        String feed = "rtsp://fixture.invalid/door";
        List<String> feeds = java.util.Collections.nCopies(16,feed);
        ok(tv.route("POST", "monitors", Json.fields("id","wall","mode","wall","max",4,"streams",feeds)));
        for (Map<String,Object> config : List.of(Json.fields("mode","rotate"), Json.fields("mode","wall","max",5),
                Json.fields("mode","wall","interval",60), Json.fields("preload","all"))) {
            config.put("id","wall");
            config.put("streams",feeds);
            eq(402,tv.route("POST","monitors",config).code,"gated monitor setting");
            eq(0,tv.cards.detail("wall").get("stream_index"),"refusal kept manual wall");
        }
        ok(tv.route("POST","monitors",Json.fields("id","next","streams",feeds,"preload","next")));
        List<Object> actions = List.of(Json.fields("id","a","label","A"),Json.fields("id","b","label","B"),
                Json.fields("id","c","label","C"));
        Map<String,Object> alert = Json.fields("title","Three","buttons",actions);
        eq(402,tv.route("POST","cards", alert).code, "third action");
        eq(402,tv.route("POST","announce",Json.fields("text","Alert","card",alert)).code, "nested action");
        failure(() -> MqttTopics.run("card", Json.stringify(alert).getBytes(StandardCharsets.UTF_8), tv,
                tv.settings,tv.cards,tv.chips,tv.requestIds),402,
                "Herald Pro required for more than two buttons (" + Entitlements.PRO_BASE_URL + ")");
        for (int i=0; i<3; i++) ok(tv.route("PUT","chips/s"+i,Json.fields("text","S"+i)));
        for (int i=0; i<2; i++) ok(tv.route("PUT","chips/q"+i,Json.fields("text","Q"+i,"source","quick_controls","kind","control")));
        ok(tv.route("PUT","chips/s0",Json.fields("text","Updated")));
        eq(402,tv.route("PUT","chips/q2",Json.fields("text","C","source","quick_controls")).code,"third tile");
        eq(402,tv.route("PUT","chips/s3",Json.fields("text","S")).code,"fourth status");
        List<Map<String,Object>> all = tv.chips.storedRows();
        all.add(Json.fields("id","s3","text","S"));
        eq(402,tv.route("PUT","chips",Json.fields("chips",all)).code,"bulk overflow");
        eq(5,tv.chips.storedRows().size(),"unchanged board");
        Map<String,Object> look = Json.fields("style",Json.fields("background","#123456"));
        for (String id : List.of("z","x","w")) ok(tv.route("PUT","looks/"+id,look));
        eq(402,tv.route("PUT","looks/a",look).code,"fourth local design");
        ok(tv.route("PUT","looks/x",look));
        List<Object> candidates = new ArrayList<>((List<?>)tv.settings.document().get("looks"));
        candidates.add(Json.fields("id","a","style",Json.fields()));
        eq(402,tv.route("PUT","settings",Json.fields("looks",candidates)).code,"fourth bulk design");
        tv.settings.setEntitlements(Entitlements.memory(true,FreePolicy.CURRENT));
        tv.settings.putLook("a",look);
        tv.settings.setEntitlements(Entitlements.memory(false,FreePolicy.CURRENT));
        check(!tv.settings.availableLook("a") && tv.settings.availableLook("z"),"preserve original saved order");
        check(tv.settings.look("a") != null,"downgrade preserved overflow");
        eq(Look.builtin("classic").style.get("background"),tv.settings.resolve("general","a",null).fields.get("background"),
                "overflow falls back to Classic");
        eq(402,tv.route("PUT","looks/a",look).code,"overflow read only");
        List<Object> reordered = new ArrayList<>((List<?>)tv.settings.document().get("looks"));
        java.util.Collections.reverse(reordered);
        eq(402,tv.route("PUT","settings",Json.fields("looks",reordered)).code,"locked designs cannot be activated via reorder");
        check(!tv.settings.availableLook("a"), "locked design remains inactive");
        ok(tv.route("DELETE","looks/z",Json.fields()));
        check(tv.settings.availableLook("a"),"deleting frees a local slot");
        Fake concurrent = withPolicy(FreePolicy.CURRENT, false);
        concurrent.settings.putLook("z",look);
        concurrent.settings.putLook("y",look);
        PhoneLooks.Offer offer = new PhoneLooks.Offer(null, PhoneLooks.parse(Json.fields("v",1,"kind","look",
                "name","Spring","style",Json.fields("background","#ffffff"))),1);
        PhoneLooks.Review draft = concurrent.settings.reviewPhoneLook(offer,1);
        eq(PhoneLooks.Rule.FREE,draft.rule,"import eligible before a simultaneous save");
        java.util.concurrent.CyclicBarrier start = new java.util.concurrent.CyclicBarrier(2);
        java.util.concurrent.ExecutorService workers = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            List<java.util.concurrent.Future<Integer>> attempts = new ArrayList<>();
            for (String id : List.of("last1","last2")) attempts.add(workers.submit(() -> {
                start.await(5,java.util.concurrent.TimeUnit.SECONDS);
                try { concurrent.settings.putLook(id,look); return 200; }
                catch (Api.Failure denied) { return denied.status; }
            }));
            eq(java.util.Set.of(200,402),java.util.Set.of(attempts.get(0).get(),attempts.get(1).get()),"single winner");
        } catch (Exception failure) { throw new AssertionError(failure); }
        finally { workers.shutdownNow(); }
        failure(() -> concurrent.settings.savePhoneLook(draft,2),409,"This Look or your access changed. Review it again.");
        eq(PhoneLooks.Rule.CAPACITY,concurrent.settings.reviewPhoneLook(offer,2).rule,"full before receipt");
        concurrent.settings.deleteLook("z");
        eq(PhoneLooks.Rule.FREE,concurrent.settings.reviewPhoneLook(offer,2).rule,"denial consumed no receipt");
        pass("Release 1 Android and Fire fixtures, quotas, camera modes, nested messages and recoverable downgrade");
    }

    /** PLAN-20261224-tile-pictures-graphs T01: picture and graph on a chip. */
    static void tileFields() throws IOException {
        Fake f = new Fake();
        f.chips.setEntitlements(Entitlements.memory(true));
        ok(f.route("PUT", "chips/plain", Json.fields("text", "Plain", "order", 0)));
        ok(f.route("PUT", "chips/media", Json.fields("text", "Media", "order", 1,
                "picture", Json.fields("key", "tile-porch-a"),
                "graph", Json.fields("points", java.util.Arrays.asList(0, null, 5.0, 1000)))));
        f.restart();
        List<Map<String, Object>> rows = f.chips.rows();
        check(!rows.get(0).containsKey("picture") && !rows.get(0).containsKey("graph"), "a plain chip has neither field");
        eq(Json.fields("key", "tile-porch-a", "fit", "icon", "shape", "circle"), rows.get(1).get("picture"),
                "picture defaults");
        eq(Json.fields("points", java.util.Arrays.asList(0, null, 5, 1000)), rows.get(1).get("graph"), "graph with a gap");
        List<Object> many = new ArrayList<>(java.util.Collections.nCopies(49, 1));
        for (Object picture : new Object[]{"porch", Json.fields(), Json.fields("key", "a/b"), Json.fields("key", "porch", "fit", "cover"),
                Json.fields("key", "porch", "shape", "star"), Json.fields("key", "porch", "url", "x")})
            error(f.route("PUT", "chips/bad", Json.fields("text", "Bad", "picture", picture)), 400, "bad chip");
        for (Object points : new Object[]{"1,2", List.of(), List.of(1), many, List.of(1, 1.5), List.of(1, true), List.of(1, -1),
                List.of(1, 1001), java.util.Arrays.asList(1, null)})
            error(f.route("PUT", "chips/bad", Json.fields("text", "Bad", "graph", Json.fields("points", points))), 400, "bad chip");
        error(f.route("PUT", "chips/bad", Json.fields("text", "Bad", "graph", Json.fields("points", List.of(1, 2), "min", 0))),
                400, "bad chip");
        f.chips.setEntitlements(Entitlements.memory(false));
        error(f.route("PUT", "chips/paid", Json.fields("text", "Paid", "picture", Json.fields("key", "porch"))),
                402, "Herald Pro required for tile pictures (https://herald.tbrkr.co)");
        error(f.route("PUT", "chips/paid", Json.fields("text", "Paid", "graph", Json.fields("points", List.of(1, 2)))),
                402, "Herald Pro required for sensor graphs (https://herald.tbrkr.co)");
        pass("tile picture and graph fields");
    }

    /** PLAN-20261224-tile-pictures-graphs T02: tile pictures and graphs follow the shared golden geometry. */
    @SuppressWarnings("unchecked")
    static void tileMedia() throws IOException {
        Map<String, Object> golden = Json.parse(Files.readString(
                new File(System.getProperty("herald.fixtures", "tests/fixtures"), "tile_media_r1.json").toPath()));
        near(golden.get("graph_top"), TileMedia.GRAPH_TOP, "graph top");
        for (String group : List.of("mode", "side", "radius", "graph", "runs", "line")) {
            for (Map<String, Object> row : (List<Map<String, Object>>) golden.get(group)) {
                Map<String, Object> c = (Map<String, Object>) row.get("in");
                String label = group + " " + c, variant = (String) c.get("variant");
                boolean compact = Boolean.TRUE.equals(c.get("compact")), sculpted = Boolean.TRUE.equals(c.get("sculpted"));
                Object want = row.get("out");
                if (group.equals("mode")) eq(want, TileMedia.mode(variant, compact, sculpted, (String) c.get("fit")), label);
                else if (group.equals("graph"))
                    eq(want, TileMedia.showsGraph(variant, compact, sculpted, (Boolean) c.get("meter")), label);
                else if (group.equals("side")) eq(((Number) want).intValue(), TileMedia.side(variant, compact, sculpted,
                        ((Number) c.get("icon")).doubleValue(), ((Number) c.get("height")).doubleValue()), label);
                else if (group.equals("radius")) near(want, TileMedia.radius((String) c.get("shape"),
                        ((Number) c.get("side")).intValue()), label);
                else if (group.equals("line")) near(want, TileMedia.lineWidth(((Number) c.get("height")).floatValue()), label);
                else {
                    List<List<List<Object>>> lines = (List<List<List<Object>>>) want;
                    List<float[]> runs = TileMedia.runs((List<?>) c.get("points"), ((Number) c.get("width")).floatValue(),
                            ((Number) c.get("height")).floatValue());
                    eq(lines.size(), runs.size(), label);
                    for (int r = 0; r < runs.size(); r++) {
                        eq(lines.get(r).size() * 2, runs.get(r).length, label);
                        for (int i = 0; i < runs.get(r).length; i++)
                            near(lines.get(r).get(i / 2).get(i % 2), runs.get(r)[i], label);
                    }
                }
            }
        }
        pass("tile picture and graph geometry");
    }

    private static void near(Object want, float got, String label) {
        check(Math.abs(((Number) want).doubleValue() - got) <= 0.0101, label + ": want " + want + " got " + got);
    }

    static void statusFields() throws IOException {
        Fake f = new Fake();
        Map<String, Object> status = ok(f.request("GET", "/v1/status", bearer(f.issue("client")), ""));
        String keys = "ok version api tls_failures id name stream screen_on overlay_allowed battery_exempt tts_ready outputs "
                + "audio_busy last_audio temp_files sound_playing quiet_seconds cards_visible cards_queued hud_open last_card "
                + "chips chip_actions_v1 panels_v1 viewing_v1 tours_v1 viewing_mode viewing_source viewing_selection no_safe_slot style_v2 style_v3 gradient_stops_v1 typography_v1 surface_detail_v1 look_motifs_v1 style_v4 floating_icons_v1 button_receipts_v1 shared_replies_v1 style_v5 focus_hold_v1 monitor_select_v1 monitor_motion_v1 max_card_buttons free_card_buttons allowances_v1 monitor_buttons_v1 camera_crop_v1 media_target_v1 active_monitors shortcut_status_v1 media_headers_v1 animated_gif_v1 web_cards_v2 webview_available web_pages focus_ring_v1 button_border_v1 card_width_v1 live_text_v1 screen_wake_v1 chip_alt_v1 chip_lit_v1 chip_picture_v1 chip_graph_v1 chip_grid_rows_v1 tv_state_v1 tv_control_v1 remote_pairing_v1 diagnostics_v1 pro pro_source pro_deactivated companion_pro edition video_schemes video_transports clips images settings_revision mqtt ntfy compat event_seq";
        eq(java.util.Set.of(keys.split(" ")), status.keySet(), "all documented keys");
        eq("normal", status.get("viewing_selection"), "default viewing selection");
        eq(6, ((Number) status.get("max_card_buttons")).intValue(), "receiver button capacity");
        eq(true, status.get("monitor_buttons_v1"), "per-feed button support");
        eq(true, status.get("camera_crop_v1"), "framing support");
        eq(true, status.get("media_target_v1"), "package-scoped playback");
        eq(List.of("direct", "webrtc", "whep", "mjpeg", "snapshot", "fallback"), status.get("video_transports"), "video_transports");
        eq("standard", status.get("edition"), "default status edition");
        eq("standard", ok(f.request("GET", "/v1/info", "", "")).get("edition"), "default info edition");
        for (String ed : List.of("remote_shortcut", "play")) {
            f.fakeEdition = ed;
            eq(ed, ok(f.request("GET", "/v1/info", "", "")).get("edition"), "info reports " + ed);
            Map<String, Object> edStatus = ok(f.request("GET", "/v1/status", bearer(f.issue("c-" + ed)), ""));
            eq(ed, edStatus.get("edition"), "status reports " + ed);
            // Learned remote keys need MonitorShortcut: only the remote-shortcut edition offers them.
            java.util.Set<String> expected = new java.util.HashSet<>(java.util.Set.of(keys.split(" ")));
            if (ed.equals("remote_shortcut")) expected.addAll(List.of("remote_keys_v1", "remote_key_labels_v1"));
            eq(expected, edStatus.keySet(), "all documented keys (" + ed + ")");
            if (ed.equals("remote_shortcut")) eq(true, edStatus.get("remote_keys_v1"), "remote keys capability");
        }
        // PLAN-20261215-remote-keys-addon T03: Play (or Standard) with the Herald Remote Keys add-on offers remote keys.
        f.fakeEdition = "play";
        for (boolean addon : new boolean[]{true, false}) {
            f.fakeRemoteKeysSupported = addon;
            Map<String, Object> addonStatus = ok(f.request("GET", "/v1/status", bearer(f.issue("addon-" + addon)), ""));
            eq("play", addonStatus.get("edition"), "add-on keeps the play edition");
            java.util.Set<String> expected = new java.util.HashSet<>(java.util.Set.of(keys.split(" ")));
            if (addon) expected.addAll(List.of("remote_keys_v1", "remote_key_labels_v1"));
            eq(expected, addonStatus.keySet(), "all documented keys (play, add-on " + addon + ")");
            eq(addon ? Boolean.TRUE : null, addonStatus.get("remote_keys_v1"), "remote keys capability with add-on " + addon);
        }
        f.fakeRemoteKeysSupported = null;
        f.fakeEdition = "standard";
        eq(true, status.get("chip_actions_v1"), "actionable chip capability");
        eq(true, status.get("style_v2"), "style v2 capability");
        eq(true, status.get("typography_v1"), "role typography capability");
        eq(true, status.get("surface_detail_v1"), "pattern and stripe capability");
        eq(true, status.get("look_motifs_v1"), "sculpted look motifs capability");
        eq(true, status.get("style_v3"), "style v3 capability");
        eq(List.of("http", "https", "rtsp", "rtsps"), status.get("video_schemes"), "playable video schemes");
        eq(1.0, status.get("event_seq"), "current cursor");
        eq(f.events.stream, status.get("stream"), "same stream as events");
    }

    static void remoteKeysApi() throws IOException {
        Fake f = new Fake();
        String auth = bearer(f.issue("client"));
        for (String[] route : new String[][]{{"GET", "/v1/remote_keys", ""}, {"PUT", "/v1/remote_keys", "{}"},
                {"POST", "/v1/remote_keys/learn", "{}"}, {"PUT", "/v1/remote_keys/pause", "{}"},
                {"GET", "/v1/remote_keys/labels", ""}, {"PUT", "/v1/remote_keys/labels", "{\"labels\":{}}"}}) {
            error(f.request(route[0], route[1], auth, route[2]), 404, "not available");
        }
        f.fakeEdition = "remote_shortcut";
        String pause = "/v1/remote_keys/pause";
        error(f.request("PUT", pause, "", "{}"), 401, "unauthorized");
        error(f.request("POST", pause, auth, "{}"), 405, "method not allowed");
        for (String body : List.of("{}", "{\"paused\":null}", "{\"paused\":0}", "{\"paused\":\"true\"}",
                "{\"paused\":true,\"keys\":[]}")) {
            error(f.request("PUT", pause, auth, body), 400, "bad json");
        }
        eq(false, f.remotePaused, "malformed pause never changes the setting");
        for (boolean paused : new boolean[]{true, true, false}) {
            eq(Json.fields("ok", true, "paused", paused),
                    ok(f.request("PUT", pause, auth, "{\"paused\":" + paused + "}")), "pause response");
            eq(paused, f.remotePaused, "pause reaches receiver");
        }
        eq(Json.fields("ok", true, "revision", 0.0, "keys", List.of(), "learning", false, "pro_required", false),
                ok(f.request("GET", "/v1/remote_keys", auth, "")), "GET remote keys document");
        String key = "{\"id\":\"netflix\",\"name\":\"Netflix\",\"key_code\":191,\"press\":\"event\"}";
        ok(f.request("PUT", "/v1/remote_keys", auth, "{\"revision\":0,\"keys\":[" + key + "]}"));
        eq(1, f.remoteKeyPuts.size(), "PUT reaches the backend");
        Reply bad = f.request("PUT", "/v1/remote_keys", auth, "{\"revision\":0,\"keys\":[{\"id\":\"x\",\"name\":\"X\",\"key_code\":3,\"press\":\"hud\"}]}");
        error(bad, 400, "bad remote key");
        eq("keys[0].key_code", Json.parse(bad.body).get("field"), "bad remote key names its field");
        error(f.request("POST", "/v1/remote_keys", auth, "{}"), 405, "method not allowed");
        error(f.request("GET", "/v1/remote_keys/learn", auth, ""), 405, "method not allowed");
        error(f.request("POST", "/v1/remote_keys/learn", auth, ""), 408, "no key");
        eq(20, f.learnSeconds, "learn waits 20 seconds by default");
        error(f.request("POST", "/v1/remote_keys/learn", auth, "{\"timeout\":5}"), 408, "no key");
        eq(5, f.learnSeconds, "learn timeout from the body");
        for (String body : new String[]{"{\"timeout\":0}", "{\"timeout\":31}", "{\"timeout\":2.5}", "{\"timeout\":\"5\"}"}) {
            Reply r = f.request("POST", "/v1/remote_keys/learn", auth, body);
            error(r, 400, "bad remote key");
            eq("timeout", Json.parse(r.body).get("field"), "learn timeout field " + body);
        }
        // PLAN-20261224-tile-pictures-graphs T10: labels are their own document, apart from the keys.
        String labels = "/v1/remote_keys/labels";
        error(f.request("GET", labels, "", ""), 401, "unauthorized");
        error(f.request("POST", labels, auth, "{}"), 405, "method not allowed");
        eq(Json.fields("ok", true, "labels", Json.fields()), ok(f.request("GET", labels, auth, "")), "no labels at first");
        Map<String, Object> keysBefore = ok(f.request("GET", "/v1/remote_keys", auth, ""));
        int putsBefore = f.remoteKeyPuts.size();
        Object cursor = ok(f.request("GET", "/v1/status", auth, "")).get("event_seq");
        Map<String, Object> named = Json.fields("ok", true, "labels", Json.fields("netflix",
                Json.fields("press", "Turn on Porch light", "double", "Movie night")));
        eq(named, ok(f.request("PUT", labels, auth, "{\"labels\":{\"netflix\":{\"press\":\"Turn on Porch light\","
                + "\"double\":\"Movie night\"}}}")), "PUT answers with the labels");
        eq(named, ok(f.request("GET", labels, auth, "")), "labels round trip");
        Reply badLabel = f.request("PUT", labels, auth, "{\"labels\":{\"netflix\":{\"tap\":\"x\"}}}");
        error(badLabel, 400, "bad remote key");
        eq("labels.netflix", Json.parse(badLabel.body).get("field"), "a bad label names its key");
        eq(named, ok(f.request("GET", labels, auth, "")), "a refused PUT keeps the labels");
        eq(keysBefore, ok(f.request("GET", "/v1/remote_keys", auth, "")), "labels leave the keys and revision alone");
        eq(putsBefore, f.remoteKeyPuts.size(), "labels never save the keys");
        eq(cursor, ok(f.request("GET", "/v1/status", auth, "")).get("event_seq"), "labels emit no event");
        ok(f.request("PUT", labels, auth, "{\"labels\":{}}"));
        eq(Json.fields("ok", true, "labels", Json.fields()), ok(f.request("GET", labels, auth, "")), "an empty map clears");
        Reply extra = f.request("POST", "/v1/remote_keys/learn", auth, "{\"wait\":5}");
        error(extra, 400, "bad remote key");
        eq("wait", Json.parse(extra.body).get("field"), "unknown learn field");
        // PLAN-20261215-remote-keys-addon T03: Play with the add-on answers like the Remote shortcut edition.
        f.fakeEdition = "play";
        f.fakeRemoteKeysSupported = true;
        eq(Json.fields("ok", true, "revision", 0.0, "keys", List.of(), "learning", false, "pro_required", false),
                ok(f.request("GET", "/v1/remote_keys", auth, "")), "play + add-on GET");
        ok(f.request("PUT", "/v1/remote_keys", auth, "{\"revision\":0,\"keys\":[" + key + "]}"));
        eq(2, f.remoteKeyPuts.size(), "play + add-on PUT reaches the backend");
        error(f.request("POST", "/v1/remote_keys/learn", auth, "{}"), 408, "no key");
        f.fakeRemoteKeysSupported = false;
        for (String[] route : new String[][]{{"GET", "/v1/remote_keys", ""}, {"PUT", "/v1/remote_keys", "{}"},
                {"POST", "/v1/remote_keys/learn", "{}"}, {"PUT", "/v1/remote_keys/pause", "{}"},
                {"GET", "/v1/remote_keys/labels", ""}, {"PUT", "/v1/remote_keys/labels", "{\"labels\":{}}"}}) {
            error(f.request(route[0], route[1], auth, route[2]), 404, "not available");
        }
        eq(2, f.remoteKeyPuts.size(), "play without the add-on never reaches the backend");
        pass("remote keys API: edition gate, document, PUT validation and learn timeout; Play answers 200 with the "
                + "Herald Remote Keys add-on and 404 without it");
    }

    static void settingsDefaults() {
        Settings s = new Fake().settings;
        String[] ids = "general doorbell camera alarm media announcement reminder system".split(" ");
        List<Map<String, Object>> expected = List.of(
                Json.fields("placement", "top_right", "size", "medium", "text_size", "medium",
                        "accent", "#4FC3F7", "background", "#1C202A", "opacity", 60,
                        "icon", "info", "duration", 10, "stacking", "queue", "sound", "none",
                        "sound_volume", 60, "video_sound", "off", "show_here", true,
                        "over_playback", "show", "night", "normal", "focus", "auto",
                        "animation", "slide", "layout", "card", "corner", "large",
                        "border", "thin", "border_color", "#5A6272", "shadow", "soft",
                        "glow", "none", "accent_style", "badge", "title_color", "#FFFFFF",
                        "text_color", "#FFFFFF", "title_weight", "bold", "label", "none"),
                Json.fields("placement", "top_right", "size", "medium", "text_size", "medium",
                        "accent", "#FFB74D", "background", "#000000", "opacity", 90,
                        "icon", "door", "duration", 30, "stacking", "replace",
                        "sound", "none", "sound_volume", 60, "video_sound", "off",
                        "show_here", true, "over_playback", "show", "night", "normal",
                        "focus", "auto", "animation", "slide", "layout", "card",
                        "corner", "small", "border", "none", "border_color", "#FFFFFF",
                        "shadow", "soft", "glow", "none", "accent_style", "bar",
                        "title_color", "#FFFFFF", "text_color", "#FFFFFF",
                        "title_weight", "bold", "label", "none"),
                Json.fields("placement", "top_right", "size", "medium", "text_size", "medium",
                        "accent", "#81C784", "background", "#000000", "opacity", 90,
                        "icon", "camera", "duration", 30, "stacking", "replace",
                        "sound", "none", "sound_volume", 60, "video_sound", "off",
                        "show_here", true, "over_playback", "show", "night", "normal",
                        "focus", "auto", "animation", "slide", "layout", "card",
                        "corner", "small", "border", "none", "border_color", "#FFFFFF",
                        "shadow", "soft", "glow", "none", "accent_style", "bar",
                        "title_color", "#FFFFFF", "text_color", "#FFFFFF",
                        "title_weight", "bold", "label", "none"),
                Json.fields("placement", "center", "size", "large", "text_size", "large",
                        "accent", "#E57373", "background", "#781218", "opacity", 85,
                        "icon", "alarm", "duration", 0, "stacking", "replace",
                        "sound", "none", "sound_volume", 60, "video_sound", "off",
                        "show_here", true, "over_playback", "show", "night", "normal",
                        "focus", "auto", "animation", "slide", "layout", "card",
                        "corner", "medium", "border", "thick", "border_color", "#FF6B6B",
                        "shadow", "strong", "glow", "border", "accent_style", "badge",
                        "title_color", "#FFFFFF", "text_color", "#FFE3E3",
                        "title_weight", "bold", "label", "category"),
                Json.fields("placement", "top", "size", "medium", "text_size", "medium", "accent", "#BA68C8",
                        "background", "#181C24", "opacity", 80, "icon", "media",
                        "duration", 12, "stacking", "queue", "sound", "none",
                        "sound_volume", 60, "video_sound", "off", "show_here", true,
                        "over_playback", "show", "night", "normal", "focus", "auto",
                        "animation", "slide", "layout", "pill", "corner", "pill",
                        "border", "thin", "border_color", "#3A404C", "shadow", "soft",
                        "glow", "none", "accent_style", "badge", "title_color", "#FFFFFF",
                        "text_color", "#FFFFFF", "title_weight", "bold", "label", "none"),
                Json.fields("placement", "top_right", "size", "medium", "text_size", "medium",
                        "accent", "#FFF176", "background", "#1C202A", "opacity", 60,
                        "icon", "megaphone", "duration", 15, "stacking", "queue",
                        "sound", "none", "sound_volume", 60, "video_sound", "off",
                        "show_here", true, "over_playback", "show", "night", "normal",
                        "focus", "auto", "animation", "slide", "layout", "card",
                        "corner", "large", "border", "thin", "border_color", "#5A6272",
                        "shadow", "soft", "glow", "none", "accent_style", "badge",
                        "title_color", "#FFFFFF", "text_color", "#FFFFFF",
                        "title_weight", "bold", "label", "none"),
                Json.fields("placement", "top_right", "size", "medium", "text_size", "medium",
                        "accent", "#90A4AE", "background", "#1C202A", "opacity", 60,
                        "icon", "bell", "duration", 12, "stacking", "queue", "sound", "none",
                        "sound_volume", 60, "video_sound", "off", "show_here", true,
                        "over_playback", "show", "night", "dim", "focus", "auto",
                        "animation", "slide", "layout", "card", "corner", "large",
                        "border", "thin", "border_color", "#5A6272", "shadow", "soft",
                        "glow", "none", "accent_style", "badge", "title_color", "#FFFFFF",
                        "text_color", "#FFFFFF", "title_weight", "bold", "label", "none"),
                Json.fields("placement", "top_right", "size", "medium", "text_size", "medium",
                        "accent", "#B0BEC5", "background", "#1C202A", "opacity", 60,
                        "icon", "tv", "duration", 30, "stacking", "replace", "sound", "none",
                        "sound_volume", 60, "video_sound", "off", "show_here", true,
                        "over_playback", "show", "night", "normal", "focus", "auto",
                        "animation", "slide", "layout", "card", "corner", "large",
                        "border", "thin", "border_color", "#5A6272", "shadow", "soft",
                        "glow", "none", "accent_style", "badge", "title_color", "#FFFFFF",
                        "text_color", "#FFFFFF", "title_weight", "bold", "label", "none"));
        eq(8, s.categories().size(), "eight defaults");
        for (int i = 0; i < ids.length; i++) {
            Map<String, Object> row = s.categories().get(i);
            eq(ids[i], row.get("id"), "category id");
            eq(Character.toUpperCase(ids[i].charAt(0)) + ids[i].substring(1), row.get("name"), "name");
            eq(true, row.get("builtin"), "built-in flag");
            expected.get(i).put("sticky_cap","inherit");
            expected.get(i).put("audio_focus", "none");
            expected.get(i).put("focus_while_shown", false);
            expected.get(i).putAll(Json.fields("font", "sans", "font_weight", "normal"));
            expected.get(i).putAll(Json.fields("icon_color","auto","chip_shape","auto",
                    "backdrop_color","#000000","backdrop_opacity",0,"edge_margin",3));
            expected.get(i).putAll(MotionPresets.DEFAULTS);
            expected.get(i).putAll(Json.fields("button_style", "solid", "button_shape", "rounded", "button_spacing", "normal",
                    "button_background", "#303A46", "button_text_color", "#DCE3EA",
                    "button_focus_background", "#526579", "button_focus_text_color", "#F3F6F8",
                    "focus_ring", "normal", "button_border", "none", "button_border_color", "auto",
                    "button_focus_border_color", "auto", "width", "auto"));
            expected.get(i).putAll(Style.CHIP_FOCUS_DEFAULTS);
            expected.get(i).putAll(Style.CAMERA_DEFAULTS);
            expected.get(i).putAll(Style.CARD_STYLE_DEFAULTS);
            expected.get(i).putAll(Style.CHIP_STYLE_DEFAULTS);
            expected.get(i).putAll(Style.TYPOGRAPHY_DEFAULTS);
            expected.get(i).putAll(Style.VISUAL_PRIMITIVES_DEFAULTS);
            expected.get(i).putAll(SurfaceDetails.DEFAULTS);
            expected.get(i).putAll(SurfaceDetails.CARD);
            expected.get(i).putAll(Style.MOTIF_DEFAULTS);
            expected.get(i).putAll(Look.builtin(Category.base(ids[i]).look).style);
            eq(expected.get(i), row.get("effective"), "resolved " + ids[i]);
            eq(Json.fields(), row.get("style"), "sparse " + ids[i]);
        }
    }

    static void settingsPrecedence() {
        Settings s = new Fake().settings;
        s.putCategory("alarm", Json.fields("style", Json.fields("text_size", "xlarge", "duration", 15)));
        Style style = s.resolve("alarm", Json.fields("duration", 3));
        eq(3, style.fields.get("duration"), "request");
        eq("xlarge", style.fields.get("text_size"), "category");
        eq("large", style.fields.get("size"), "built-in");
        eq(15, s.resolve("alarm", null).fields.get("duration"), "request does not mutate");
        s.putCategory("general", Json.fields("style", Json.fields("icon", "package")));
        eq("package", s.resolve("missing", null).fields.get("icon"), "unknown uses current general");
    }

    static void settingsMerge() {
        Settings s = new Fake().settings;
        s.put(Json.fields("device", Json.fields("port", 7980), "display", Json.fields("pixel_shift", false)));
        s.putCategory("alarm", Json.fields("style", Json.fields("duration", 60)));
        s.putCategory("garage", Json.fields("name", "Garage"));
        s.put(Json.fields("device", Json.fields("name", "Study"), "categories", List.of(Json.fields(
                "id", "camera", "builtin", false, "style", Json.fields("opacity", 75)))));
        eq(7980, s.port(), "sibling preserved");
        eq("Study", s.name(), "name updated");
        eq(false, Settings.object(s.document().get("display"), "display").get("pixel_shift"), "section preserved");
        eq(8, s.categories().size(), "list replaced");
        eq(75, s.resolve("camera", null).fields.get("opacity"), "provided style");
        eq(0, s.resolve("alarm", null).fields.get("duration"), "missing built-in reset");
        eq(true, s.categories().get(0).get("builtin"), "read-only flag ignored");
    }

    static Map<String, Object> at(String path, Object value) {
        String[] keys = path.split("\\.");
        for (int i = keys.length - 1; i >= 0; i--) value = Json.fields(keys[i], value);
        return Settings.object(value, path);
    }

    static void badSettings(Fake f, String token, Map<String, Object> patch, String path) throws IOException {
        Reply reply = f.settingsRequest("PUT", "/v1/settings", token, patch);
        error(reply, 400, "bad settings");
        eq(path, Json.parse(reply.body).get("field"), "first bad field");
    }

    static void settingsBounds() throws IOException {
        Fake f = new Fake();
        String token = f.issue("client");
        Object[][] cases = {
                {"device.port", 1023}, {"device.name", ""}, {"pairing.allowed", "true"},
                {"display.max_visible", 7}, {"display.sticky_cap", 59}, {"display.night_start", "24:00"},
                {"display.clock_stroke","wide"}, {"display.clock_shadow","light"}, {"display.status_edge_inset",-1}, {"display.status_edge_inset",97},
                {"display.clock_size","giant"}, {"display.clock_font","missing"}, {"display.clock_enabled","yes"},
                {"display.clock_weight","heavy"}, {"display.clock_placement","center"}, {"display.clock_format",24},
                {"display.clock_color","#FF0"}, {"display.tint_color","blue"}, {"display.tint_opacity",7},
                {"display.tint_opacity",65}, {"display.focus_while_playing", "yes"}, {"audio.volume_tv", 101}, {"mqtt.base_topic", "a/#"},
                {"mqtt.base_topic", "/base"}, {"mqtt.port", 0}, {"compat.tvoverlay.port", 7979},
                {"compat.tvoverlay.allowed", List.of("10.0.0.0/33")}, {"compat.tvoverlay.category", "nope"}
        };
        for (Object[] c : cases) badSettings(f, token, at((String) c[0], c[1]), (String) c[0]);
        badSettings(f, token, at("compat.tvoverlay.enabled", true), "compat.tvoverlay.allowed");
        Object[][] styles = {{"accent","red"}, {"background","#12345"}, {"opacity",37}, {"opacity",105},
                {"text_size","huge"}, {"backdrop_opacity",7}, {"backdrop_color","red"}, {"icon_color","#FFF"}, {"chip_shape","square"},
                {"video_sound","loud"}, {"duration",3601}, {"surprise",false}};
        for (Object[] c : styles) {
            Map<String, Object> row = Json.fields("id", "general", "style", Json.fields(c[0], c[1]));
            badSettings(f, token, Json.fields("categories", List.of(row)), "categories.0.style." + c[0]);
        }
        badSettings(f, token, Json.fields("categories", 0, "mqtt", false, "device", Json.fields("port", 1, "name", "")),
                "device.name");
        badSettings(f, token, Json.fields("categories", false, "compat", Json.fields("tvoverlay", Json.fields("category", "bad"))),
                "compat.tvoverlay.category");
        eq(0, f.settings.revision(), "no invalid edit published");
        eq(null, f.settingsJson, "no invalid edit persisted");
    }

    static void settingsStyle() {
        CameraCrop crop = CameraCrop.parse(Json.fields("x",100,"y",0,"zoom",200));
        eq("[-300.0, 0.0, 400.0, 200.0]", java.util.Arrays.toString(crop.rect(100,100,2,0)), "upper right zoom");
        eq("[0.0, 25.0, 100.0, 50.0]", java.util.Arrays.toString(crop.rect(100,100,2,1)), "expand reveals full wide image");
        CameraCrop vertical = CameraCrop.parse(Json.fields("y",100));
        eq("[0.0, -100.0, 100.0, 200.0]", java.util.Arrays.toString(vertical.rect(100,100,.5f,0)), "portrait anchor");
        for (Object bad : List.of(Json.fields(), Json.fields("x", -1), Json.fields("x",true),
                Json.fields("zoom", 99), Json.fields("zoom", 301), Json.fields("z", 50), Json.fields("y",55.5)))
            failure(() -> CameraCrop.parse(bad),400,"bad video");
        eq("[540, 540]", java.util.Arrays.toString(CardFrame.cameraSize(614,1080,1)), "square camera");
        eq("[614, 345]", java.util.Arrays.toString(CardFrame.cameraSize(614,1080,16f/9)), "wide camera");
        eq("[304, 540]", java.util.Arrays.toString(CardFrame.cameraSize(614,1080,9f/16)), "portrait camera");
        Settings s = new Fake().settings;
        for (int percent = 0; percent <= 100; percent += 5) {
            Map<String, Object> patch = Json.fields("background", "#aBc123", "opacity", percent, "text_size", "xlarge",
                    "video_sound", "on");
            s.putCategory("doorbell", Json.fields("style", patch));
            Map<String, Object> fields = s.resolve("doorbell", null).fields;
            for (String key : patch.keySet()) eq(patch.get(key), fields.get(key), key);
        }
    }

    static void settingsRevision() throws IOException {
        Fake f = new Fake();
        String token = f.issue("client");
        long seq = f.events.latest();
        Map<String, Object> patch = Json.fields("device", Json.fields("port", 7990, "name", "Den"), "revision", 500);
        String body = Json.stringify(patch);
        ByteArrayOutputStream output = new ByteArrayOutputStream() {
            @Override public void flush() {
                eq(0, f.reboundPort, "listener still on original port at flush");
            }
        };
        f.api.handle(stream("PUT /v1/settings HTTP/1.1\r\n" + bearer(token) + "Content-Length: " + bytes(body).length
                + "\r\n\r\n" + body), output);
        String response = output.toString("UTF-8");
        check(response.startsWith("HTTP/1.1 200 OK"), "port change answered");
        eq(1.0, Json.parse(response.substring(response.indexOf("\r\n\r\n") + 4)).get("revision"), "first edit");
        eq(7990, f.reboundPort, "new listener port");
        eq("Den", ok(f.request("GET", "/v1/info", "", "")).get("name"), "info reads new name");
        eq(1.0, ok(f.settingsRequest("PUT", "/v1/settings", token, patch)).get("revision"), "no-op");
        eq(seq + 1, f.events.latest(), "no no-op event");
        Settings failing = new Settings("Den", f.settingsJson, json -> { throw new Api.Failure(500, "settings store failed"); }, f.events);
        failure(() -> failing.put(at("device.port", 8000)), 500, "settings store failed");
        eq(1, failing.revision(), "failed write preserves revision");
        eq(7990, failing.port(), "failed write preserves port");
        eq(seq + 1, f.events.latest(), "failed write emits no event");
        f.settings.putCategory("garage", Json.fields("name", "Garage"));
        eq(2.0, ok(f.request("GET", "/v1/status", bearer(token), "")).get("settings_revision"), "status revision");
    }

    static void settingsPassword() throws IOException {
        Fake f = new Fake();
        String token = f.issue("client");
        String value = java.util.UUID.randomUUID().toString();
        Reply put = f.settingsRequest("PUT", "/v1/settings", token, at("mqtt.password", value));
        eq(200, put.code, "password update");
        check(!put.body.contains(value), "PUT redacted");
        f.settings.put(at("mqtt.password", ""));
        f.settings.put(at("mqtt.password_set", false));
        eq(1, f.settings.revision(), "empty and read-only updates ignored");
        f.restart();
        Map<String, Object> mqtt = Settings.object(ok(f.request("GET", "/v1/settings", bearer(token), "")).get("mqtt"), "mqtt");
        eq(true, mqtt.get("password_set"), "password survives restart");
        check(!mqtt.containsKey("password") && !Json.stringify(mqtt).contains(value), "GET redacted");
        check(value.equals(Settings.object(Json.parse(f.settingsJson).get("mqtt"), "mqtt").get("password")), "stored value kept");
        check(!Json.stringify(f.events.await(0, 0)).contains(value), "events redacted");
    }

    static void categoryRoutes() throws IOException {
        Fake f = new Fake();
        String token = f.issue("client");
        String path = "/v1/categories/garage";
        for (boolean delete : new boolean[]{true, false}) {
            Map<String, Object> row = Json.fields("name", "Garage", "style", Json.fields("background", "#123456"));
            Map<String, Object> saved = Settings.object(ok(f.settingsRequest("PUT", path, token, row)).get("category"), "category");
            eq(false, saved.get("builtin"), "custom");
            ok(f.settingsRequest("PUT", path, token, at("style.opacity", 35)));
            eq("#123456", f.settings.resolve("garage", null).fields.get("background"), "partial style merge");
            eq(35, f.settings.resolve("garage", null).fields.get("opacity"), "restyle");
            ok(f.settingsRequest("PUT", "/v1/settings", token, at("compat.tvoverlay.category", "garage")));
            long seq = f.events.latest();
            int rev = f.settings.revision();
            if (delete) ok(f.request("DELETE", path, bearer(token), ""));
            else ok(f.settingsRequest("PUT", "/v1/settings", token, Json.fields("categories", List.of())));
            Map<String, Object> doc = ok(f.request("GET", "/v1/settings", bearer(token), ""));
            Map<String, Object> compat = Settings.object(doc.get("compat"), "compat");
            eq("general", Settings.object(compat.get("tvoverlay"), "tvoverlay").get("category"), "compat fallback");
            eq(rev + 1, f.settings.revision(), "one revision");
            List<?> list = (List<?>) f.events.await(seq, 0).get("events");
            eq(1, list.size(), "one event");
            Map<String, Object> event = Settings.object(list.get(0), "event");
            eq("settings.changed", event.get("type"), "event type");
            eq(rev + 1, event.get("revision"), "event revision");
            eq(8, ((List<?>) ok(f.request("GET", "/v1/categories", bearer(token), "")).get("categories")).size(), "custom removed");
        }
        error(f.request("DELETE", path, bearer(token), ""), 404, "unknown category");
        error(f.request("DELETE", "/v1/categories/alarm", bearer(token), ""), 409, "built-in category");
    }

    static void categoryLimit() throws IOException {
        Fake f = new Fake();
        String token = f.issue("client");
        for (int i = 0; i < 24; i++) ok(f.settingsRequest("PUT", "/v1/categories/c" + i, token, Json.fields("name", "Chips")));
        ok(f.settingsRequest("PUT", "/v1/categories/c0", token, Json.fields("name", "Updated")));
        error(f.settingsRequest("PUT", "/v1/categories/extra", token, Json.fields("name", "Extra")), 409, "too many categories");
        eq(32, f.settings.categories().size(), "32 including built-ins");
    }

    static void settingsRoundTrip() {
        Fake f = new Fake();
        f.settings.put(Json.fields("compat", Json.fields("tvoverlay", Json.fields("enabled", true, "allowed", List.of("::1"),
                "category", "custom")), "categories", List.of(Json.fields("id", "custom", "style", Json.fields("opacity", 0)))));
        Map<String, Object> expected = f.settings.document();
        f.restart();
        eq(expected, f.settings.document(), "restored full document");
        eq(expected, f.settings.put(Json.parse(Json.stringify(expected))), "JSON read-back PUT is a no-op");
        eq(0L, f.events.latest(), "restore and no-op are silent");
    }

    static void cidr() {
        check(Cidr.parse("192.0.2.129/25").matches("192.0.2.255"), "IPv4 partial byte");
        check(!Cidr.parse("192.0.2.129/25").matches("192.0.2.127"), "IPv4 outside prefix");
        check(!Cidr.parse("192.0.2.1").matches("192.0.2.2"), "IPv4 literal is exact");
        check(Cidr.parse("2001:db8:abcd::1/49").matches("2001:db8:abcd:7fff::abcd"), "IPv6 partial byte");
        check(!Cidr.parse("2001:db8:abcd::1/49").matches("2001:db8:abcd:8000::"), "IPv6 outside prefix");
        check(Cidr.parse("::ffff:192.0.2.1").matches("0:0:0:0:0:ffff:c000:201"), "embedded IPv4");
        check(!Cidr.parse("::/0").matches("127.0.0.1"), "different families");
        for (String bad : List.of("10.0.0.0/33", "::1/129", "localhost", "127.1", "1::2::3", "fe80::1%lo",
                "1:2:3:4:5:6:7:8::", "1.2.3.256", "[::1]", "::1/", "1.2.3.4/-1")) {
            rejects(() -> Cidr.parse(bad), "invalid numeric address or range");
        }
    }

    static void cardFields() throws Exception {
        Fake f = new Fake();
        f.token = f.issue("test");
        Map<String,Object> doc = Json.fields("title", false, "id", ".", "category", "BAD", "image", false,
                "video", false, "buttons", false, "priority", false, "icon", "unknown");
        f.overlay = false;
        for (String field : List.of("title","id","category","image","video","buttons","priority","icon")) {
            String error = field.equals("icon") ? "bad style" : field.equals("title") ? "bad json" : "bad " + field;
            error(f.route("POST","cards",doc), 400, error);
            doc.remove(field);
            if (field.equals("id")) doc.put("message","x");
        }
        error(f.route("POST","cards",doc), 409, "overlay not allowed");
        for (String field : List.of("title","message","from"))
            error(f.route("POST","cards", Json.fields(field, 5)),400,"bad json");
        error(f.route("POST","cards",Json.fields("title","  ","message"," ","buttons",false)),400,"empty card");
        error(f.route("POST","cards",Json.fields("video",Json.fields("url","rtmp://fixture.invalid/v"))),400,"bad video");
        Map<String,Object> b = Json.fields("id","action","label","x");
        for (Object invalid : List.of(List.of(b,b), List.of(Json.fields("id","action","label","")),
                List.of(Json.fields("id","action","label","a".repeat(23) + "😀")), List.of(Json.fields("id","action","label",1))))
            error(f.route("POST","cards",Json.fields("title","x","buttons",invalid)),400,"bad buttons");
        CardSpec spec = new CardSpec(Json.fields("video",Json.fields("url","rtsp://fixture.invalid/v"),"icon","bell",
                "style",Json.fields("icon","home"),"buttons",List.of(b)),f.settings);
        eq("bell", spec.style.fields.get("icon"),"top-level icon wins");
        eq("event",spec.buttons.get(0).get("action"),"default action");
        Map<String,Object> colors = Json.fields("background", "#abC123", "text_color", "#012345",
                "focus_background", "#fedcba", "focus_text_color", "#102030");
        Map<String,Object> action = Json.fields("id", "action", "label", "Go", "style", colors);
        f.settings.putLook("actions", at("style.button_shape", "pill"));
        f.settings.putCategory("general", Json.fields("look", "actions", "style", Json.fields("button_spacing", "roomy")));
        CardSpec styled = new CardSpec(Json.fields("title", "Test", "buttons", List.of(action),
                "style", Json.fields("button_background", "#112233")), f.settings);
        eq(colors, styled.buttons.get(0).get("style"), "action palette");
        eq("pill", styled.style.fields.get("button_shape"), "custom look shape");
        eq("roomy", styled.style.fields.get("button_spacing"), "category spacing");
        eq("#112233", styled.style.fields.get("button_background"), "request fill");
        Settings restored = new Settings("TV", f.settingsJson, doc2 -> {}, f.events);
        eq("pill", restored.resolve("general", null).fields.get("button_shape"), "saved look after restart");
        for (Object invalid : List.of("red", Json.fields("background", "red"), Json.fields("icon", "#010203"),
                Json.fields("focus_background", null))) {
            action.put("style", invalid);
            error(f.route("POST","cards",Json.fields("title","Test","buttons",List.of(action))),400,"bad buttons");
        }
        check(!spec.video.containsKey("muted") && spec.video.get("timeout").equals(12),"video defaults");
        check(spec.id.matches("[a-f0-9]{16}"),"generated id");
    }

    static void cardText() {
        Fake f = new Fake();
        CardSpec s = new CardSpec(Json.fields("title","a".repeat(119)+"😀","message","b".repeat(999)+"😀",
                "from","c".repeat(39)+"😀"),f.settings);
        check(s.title.length()==119 && s.message.length()==999 && s.from.length()==39,"safe text limits");
        s = new CardSpec(Json.fields("title","a".repeat(118)+"😀x","message","b".repeat(1001),
                "from","c".repeat(41)),f.settings);
        check(s.title.endsWith("😀") && s.title.length()==120 && s.message.length()==1000 && s.from.length()==40,
                "inclusive UTF-16 bounds");
    }

    static void cardCategory() {
        Fake f = new Fake();
        eq("general", f.post("a","category","unknown").get("category"), "resolved category");
    }

    static void state(Fake f, String id, String state, String reason) {
        Map<String,Object> row = f.cards.detail(id);
        eq(state,row.get("state"),"card state");
        eq(reason,row.get("reason"),"card reason");
    }

    static void cardUpdate() {
        Fake f = new Fake();
        f.post("a","priority","high","style",Json.fields("duration",3));
        f.attach();
        long cursor = f.events.latest();
        f.now += 2200;
        f.post("a");
        eq("card.updated", ((Map<?,?>) f.since(cursor).get(0)).get("type"),"updated event");
        eq(1, f.since(cursor).size(), "no extra lifecycle event");
        f.now += 1000;
        Map<String,Object> row = f.cards.rows().get(0);
        eq(9L,row.get("remaining_s"),"new timer");
        eq("normal",row.get("priority"),"defaults replace old spec");
        f.post("other","category","media");
        f.post("first","category","media");
        f.post("a","category","media");
        state(f,"a","queued",null);
        f.post("first","category","media");
        f.cards.delete("other");
        state(f,"a","showing",null);
        state(f,"first","queued",null);
        f.screen = false;
        f.cards.screen(false);
        f.post("wait","category","alarm");
        cursor = f.events.latest();
        f.post("wait");
        state(f,"wait","skipped","screen_off");
        eq(1, f.since(cursor).size(),"waiting update readmitted without end");
    }

    static void cardStack() {
        Fake f = new Fake();
        f.post("a","category","alarm","priority","critical");
        f.post("b","category","alarm");
        state(f,"b","queued",null);
        f.post("c","category","alarm","priority","critical");
        state(f,"a","ended","replaced");
        state(f,"c","showing",null);
        f.post("d","style",Json.fields("stacking","stack"));
        f.post("e","style",Json.fields("stacking","stack"));
        eq(3,f.cards.showing().size(),"stack alongside");
        f.post("later");
        state(f,"later","queued",null);
        f.cards.delete("d");
        state(f,"later","queued",null);
        f.cards.delete("e");
        state(f,"later","showing",null);
        f.cards.delete("c");
        state(f,"b","showing",null);
    }

    static void stack(Fake f,String id,String priority) {
        f.post(id,"priority",priority,"style",Json.fields("stacking","stack"));
    }

    static void cardCap() {
        Fake f = new Fake();
        stack(f,"one","low"); stack(f,"two","low"); stack(f,"three","high"); stack(f,"four","normal");
        state(f,"one","ended","replaced");
        eq(3,f.cards.showing().size(),"visible cap");
    }

    static void cardCriticalCap() {
        Fake f = new Fake();
        f.settings.put(at("display.max_visible",1));
        stack(f,"a","critical"); stack(f,"normal","normal"); stack(f,"b","critical");
        state(f,"a","showing",null);
        state(f,"b","queued",null);
        f.cards.delete("a");
        state(f,"b","showing",null);
        state(f,"normal","queued",null);
        f.post("replace","priority","critical","style",Json.fields("stacking","replace"));
        state(f,"b","ended","replaced");
        state(f,"replace","showing",null);
    }

    static void cardQueueBound() {
        Fake f = new Fake();
        f.post("shown");
        for (int i=0; i<32; i++) f.post("q"+i);
        failure(() -> f.post("overflow"),429,"too many cards");
        f.screen=false; f.cards.screen(false);
        for (int i=0; i<16; i++) f.post("w"+i,"category","alarm");
        failure(() -> f.post("overflow","category","alarm"),429,"too many cards");
        eq(16,f.cards.status().get("cards_queued"),"waiting counted");
        for (Map<String,Object> row : f.cards.rows()) eq(null,row.get("remaining_s"),"waiting remaining");
    }

    static void midnight(Fake f) {
        f.now = java.time.LocalDate.of(2026,1,1).atStartOfDay(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli();
    }

    static void cardCritical() {
        Fake f = new Fake(); midnight(f); f.playing=true;
        f.post("urgent","priority","critical","style",Json.fields("show_here",false,"over_playback","skip","night","hide"));
        state(f,"urgent","showing",null);
    }

    static void cardNight() {
        Fake f = new Fake(); midnight(f);
        f.post("dim","style",Json.fields("night","dim","opacity",90,"size","large","text_size","xlarge"));
        Map<String,Object> s = f.cards.showing().get(0).appearance.fields;
        eq(55,s.get("opacity"),"opacity rounded to five");
        eq("medium",s.get("size"),"size down"); eq("large",s.get("text_size"),"text down");
        f.post("hide","style",Json.fields("night","hide")); state(f,"hide","skipped","night");
    }

    static void cardScreen() {
        Fake f = new Fake();
        f.post("timer","category","camera");
        f.post("old","style",Json.fields("duration",0));
        for (int i=0; i<16; i++) f.post("q"+i,"style",Json.fields("duration",0),"priority",i==15?"high":"normal");
        f.screen=false; f.cards.screen(false);
        state(f,"timer","ended","expired"); state(f,"old","ended","capped");
        f.post("late"); state(f,"late","skipped","screen_off");
        eq(16,f.cards.status().get("cards_queued"),"all sticky wait");
        f.screen=true; f.cards.screen(true);
        state(f,"q15","showing",null);
        state(f,"q0","queued",null);
    }

    static void cardSticky() {
        Fake f = new Fake();
        f.settings.put(at("display.sticky_cap",60));
        f.screen=false;
        f.post("a","category","alarm");
        f.now+=45000;
        f.screen=true; f.cards.screen(true);
        eq(15L,f.cards.rows().get(0).get("remaining_s"),"wall time while waiting");
        f.now+=15000;
        state(f,"a","ended","capped");
        f.post("override","style",Json.fields("duration",0,"sticky_cap",120,"stacking","stack"));
        f.post("unlimited","style",Json.fields("duration",0,"sticky_cap",0,"stacking","stack"));
        f.now += 120001;
        state(f,"override","ended","capped");
        state(f,"unlimited","showing",null);
        eq(null,f.cards.rows().get(0).get("remaining_s"),"uncapped card has no expiry");
        f.settings.put(at("display.sticky_cap",0));
        f.post("inherit","style",Json.fields("duration",0,"stacking","stack"));
        f.now += 2L*86400000;
        state(f,"inherit","showing",null);
    }

    static void cardClear() throws Exception {
        Fake f = new Fake();
        f.post("c1"); f.post("c2"); f.post("other","category","alarm");
        String path="cards/clear";
        for (Map<String,Object> patch : List.of(Json.fields(),Json.fields("all",false),Json.fields("category","general","all",true)))
            error(f.route("POST",path,patch),400,"bad json");
        eq(true,ok(f.route("DELETE","cards/c1",Json.fields())).get("found"),"id cleared");
        eq(false,ok(f.route("DELETE","cards/c1",Json.fields())).get("found"),"idempotent");
        eq(1.0,ok(f.route("POST",path,Json.fields("category","general"))).get("cleared"),"category cleared");
        eq(1.0,ok(f.route("POST",path,Json.fields("all",true))).get("cleared"),"all cleared");
        eq(0.0,ok(f.route("POST",path,Json.fields("all",true))).get("cleared"),"empty");
    }

    static void cardHistory() {
        Fake f = new Fake(); midnight(f); f.playing=true; f.screen=false;
        Map<String,Object> style = Json.fields("show_here",false,"night","hide","over_playback","skip");
        f.post("s","style",style); state(f,"s","skipped","screen_off");
        f.screen=true;
        f.post("s1","style",style); state(f,"s1","skipped","hidden");
        style.put("show_here",true);
        f.post("s2","style",style); state(f,"s2","skipped","night");
        style.put("night","normal");
        f.post("s3","style",style); state(f,"s3","skipped","over_playback");
        eq(Json.fields("id","s3","category","general","state","skipped"),f.cards.status().get("last_card"),"last skip");
        for (int i=0; i<61; i++) { f.post("a"+i); f.cards.delete("a"+i); }
        failure(() -> f.cards.detail("s"),404,"unknown card"); state(f,"s1","skipped","hidden");
        eq(Json.fields("id","a60","category","general","state","ended"),f.cards.status().get("last_card"),"last end");
        f.now+=599999; state(f,"a60","ended","cleared");
        f.now++; failure(() -> f.cards.detail("a60"),404,"unknown card");
        failure(() -> f.cards.detail("s3"),404,"unknown card");
    }

    static void cardLatency() {
        Fake f = new Fake(); long cursor = f.events.latest();
        f.post("a","style",Json.fields("sound","chime","sound_volume",35));
        eq(0,f.since(cursor).size(),"no shown before attachment");
        f.now+=37; f.attach(); f.attach();
        List<?> events=f.since(cursor);
        eq(1,events.size(),"one shown");
        Map<?,?> event=(Map<?,?>) events.get(0);
        eq("card.shown",event.get("type"),"type"); eq(37L,event.get("ms"),"latency");
        eq("general",event.get("category"),"category"); eq(1,f.sounds,"sound once");
        eq(Json.fields("id","a","category","general","state","showing"),f.cards.status().get("last_card"),"last shown");
    }

    static void chipFields() throws Exception {
        Fake f = new Fake();
        String id = f.issue("settings");
        for (String value : List.of("top_left","top","top_right","bottom_left","bottom","bottom_right"))
            ok(f.settingsRequest("PUT","/v1/settings",id,at("display.chip_placement",value)));
        badSettings(f,id,at("display.chip_placement","left"),"display.chip_placement");
        error(f.route("PUT","chips/.bad",Json.fields("text",false)),400,"bad id");
        error(f.route("PUT","chips/x",Json.fields("text","","icon","none")),400,"bad chip");
        ok(f.route("PUT","chips/x",Json.fields("text","x")));
        eq(Json.fields("id","x","text","x","color","#FFFFFF","icon","none","priority","normal","expires_at",null,"look",null,"position",null),
                f.chips.rows().get(0),"minimal chip defaults");
        for (int i=1; i<12; i++) f.chips.put("n"+i,Json.fields("icon","alarm","priority",i==5?"high":"normal","expires",1));
        eq("n5",f.chips.rows().get(0).get("id"),"priority before recency");
        eq("n11",f.chips.rows().get(1).get("id"),"newest first");
        for (Map<String,Object> invalid : List.of(Json.fields("text","a".repeat(39)+"😀"),
                Json.fields("icon","unknown"),Json.fields("text","x","color","#fff"),
                Json.fields("text","x","expires",604801),Json.fields("text","x","priority","critical")))
            error(f.route("PUT","chips/overflow",invalid),400,"bad chip");
        error(f.route("PUT","chips/overflow",Json.fields("text","x")),409,"too many chips");
        f.now += 1000;
        eq(1,f.chips.rows().size(),"expired removed");
        check(!Files.readString(new File(f.directory,"chips.json").toPath()).contains("n11"),"expiration persisted");
        eq(false,ok(f.route("DELETE","chips/n11",Json.fields())).get("found"),"delete expired");
        f.restart();
        eq("x",f.chips.rows().get(0).get("id"),"survives restart");
        Map<String,Object> style = Json.fields("chip_shape","circle","icon_color","#124678","border","thin");
        ok(f.route("PUT","chips/x",Json.fields("icon","mdi:doorbell","style",style)));
        error(f.route("PUT","chips/x",Json.fields("text","discard","style",Json.fields("duration",5))),400,"bad chip");
        f.restart();
        eq(style, f.chips.rows().get(0).get("style"), "chip appearance restored after a rejected edit and restart");
    }

    /** Runs one writer and returns what the board answered each time it told the screen. */
    private static List<String> told(Fake f, Runnable writer) {
        List<String> seen = new ArrayList<>();
        f.chips.onChanged(() -> {
            // What render() would read now, and what a restart would load.
            String rows = Json.stringify(f.chips.storedRows());
            try { check(Files.readString(new File(f.directory, "chips.json").toPath()).contains("\"chips\":"), "stored first"); }
            catch (IOException e) { throw new AssertionError(e); }
            seen.add(rows);
        });
        writer.run();
        f.chips.onChanged(() -> {});
        return seen;
    }

    private static void toldOnce(Fake f, String what, String shows, Runnable writer) {
        List<String> seen = told(f, writer);
        eq(1, seen.size(), what + " tells the screen once");
        check(shows == null ? !seen.get(0).contains("\"id\":\"a\"") : seen.get(0).contains(shows), what + ": told before stored, " + seen);
    }

    @SuppressWarnings("unchecked")
    static void chipChanges() throws Exception {
        Fake f = new Fake();
        Compat compat = new Compat(f.settings, f.cards, f.chips, () -> f.now, f, f.requestIds, "device", "0.1.0");
        f.settings.put(at("compat.tvoverlay", Json.fields("enabled", true, "allowed", List.of("192.0.2.0/28"))));
        Map<String,Object> button = Json.fields("id", "done", "label", "Done");
        toldOnce(f, "HTTP PUT", "one", () -> f.send("PUT", "chips/a", Json.fields("text", "one")));
        toldOnce(f, "HTTP PUT of a new text", "two", () -> f.send("PUT", "chips/a", Json.fields("text", "two")));
        toldOnce(f, "a renewed expiry", "expires_at", () -> f.send("PUT", "chips/a", Json.fields("text", "two", "expires", 60)));
        toldOnce(f, "HTTP DELETE", null, () -> f.send("DELETE", "chips/a", Json.fields()));
        toldOnce(f, "HTTP PUT of the whole set", "three",
                () -> f.send("PUT", "chips", Json.fields("chips", List.of(Json.fields("id", "a", "text", "three")))));
        toldOnce(f, "MQTT", "four", () -> command(f, "chip", "{\"id\":\"a\",\"text\":\"four\"}"));
        toldOnce(f, "MQTT delete", null, () -> command(f, "chip", "{\"id\":\"a\",\"delete\":true}"));
        toldOnce(f, "TvOverlay", "five", () -> fixed(compat, Json.fields("id", "a", "message", "five")));
        toldOnce(f, "TvOverlay hide", null, () -> fixed(compat, Json.fields("id", "a", "visible", false)));
        f.chips.put("a", Json.fields("text", "six", "button", button));
        ChipSpec armed = f.chips.capture(f.chips.rows().get(0));
        toldOnce(f, "a press that dismisses", null, () -> check(f.chips.press(armed, f.events), "pressed"));
        f.chips.put("a", Json.fields("text", "seven", "expires", 1));
        f.now += 1000;
        toldOnce(f, "an expiry", null, () -> f.chips.rows());

        // A tile whose text stays: only its picture or its graph is new.
        toldOnce(f, "a picture", "\"porch-a\"", () -> f.send("PUT", "chips/a", tile("porch-a", "icon", 0, 500)));
        toldOnce(f, "another picture", "\"porch-b\"", () -> f.send("PUT", "chips/a", tile("porch-b", "icon", 0, 500)));
        toldOnce(f, "a picture behind the tile", "\"background\"", () -> f.send("PUT", "chips/a", tile("porch-b", "background", 0, 500)));
        toldOnce(f, "a new graph point", "[0,500,900]", () -> f.send("PUT", "chips/a", tile("porch-b", "background", 0, 500, 900)));
        eq(0, told(f, () -> f.send("PUT", "chips/a", tile("porch-b", "background", 0, 500, 900))).size(), "the same picture and graph");

        f.chips.put("a", Json.fields("text", "same", "color", "#112233"));
        f.chips.put("b", Json.fields("text", "other"));
        eq(0, told(f, () -> {
            f.send("PUT", "chips/a", Json.fields("text", "same", "color", "#112233"));
            f.send("GET", "chips", Json.fields());
            f.send("DELETE", "chips/unknown", Json.fields());
            failure(() -> f.chips.put("a", Json.fields("text", "")), 400, "bad chip");
            f.chips.rows();
        }).size(), "nothing new to draw");
        toldOnce(f, "the same chips in another order", "same", () -> f.send("PUT", "chips", Json.fields("chips",
                List.of(Json.fields("id", "b", "text", "other"), Json.fields("id", "a", "text", "same", "color", "#112233")))));
        File temp = new File(f.directory, ".chips.tmp");
        check(temp.mkdir(), "obstruct chip storage");
        eq(0, told(f, () -> failure(() -> f.chips.put("a", Json.fields("text", "lost")), 500, "store failed")).size(), "a change that was not stored");

        // A Home Assistant panel, and the one change that holds without storage: a removed owner loses its tiles at once.
        Map<String,Object> example = Json.parse(Files.readString(
                new File(System.getProperty("herald.fixtures", "tests/fixtures"), "panel_ha_r1.json").toPath()));
        Fake ha = new Fake();
        panelSetup(ha, Entitlements.memory(true, FreePolicy.CURRENT));
        toldOnce(ha, "a panel list", "[]", () -> ha.send("PUT", "panels", (Map<String,Object>)example.get("catalog")));
        toldOnce(ha, "an active panel", "qp_1_", () -> ha.send("PUT", "panels/active", (Map<String,Object>)example.get("activation")));
        eq(0, told(ha, () -> ha.send("PUT", "panels/active", (Map<String,Object>)example.get("activation"))).size(), "a repeated activation");
        check(new File(ha.directory, ".chips.tmp").mkdir(), "obstruct chip storage");
        ha.auth.removeById(ha.auth.localClients().get(0).opaqueId());
        eq(List.of("[]"), told(ha, ha.cards::tick), "a removed owner");
    }

    private static Map<String,Object> tile(String picture, String fit, Object... points) {
        return Json.fields("text", "Porch", "picture", Json.fields("key", picture, "fit", fit),
                "graph", Json.fields("points", List.of(points)));
    }

    private static void fixed(Compat compat, Map<String,Object> doc) {
        try { compatPost(compat, "/notify_fixed", doc, 200, "Notification received"); }
        catch (IOException e) { throw new AssertionError(e); }
    }

    /** Overlay's side of a chip change on a clock the test moves: its message queue and render(). */
    private static final class Screen {
        final ChipRedraw redraw;
        final java.util.PriorityQueue<Long> queue = new java.util.PriorityQueue<>();
        final List<Long> drawn = new ArrayList<>();
        long now = 10000;
        int stored, shown;
        Runnable reading = () -> {};
        Screen() { redraw = new ChipRedraw(() -> now, queue::add, queue::clear); }
        void store() { stored++; redraw.changed(); }
        void render() {
            redraw.drawing();
            shown = stored;
            reading.run();
        }
        /** Moves the clock and runs what is due on the way. */
        void to(long time) {
            while (!queue.isEmpty() && queue.peek() <= time) {
                now = Math.max(now, queue.poll());
                drawn.add(now);
                render();
            }
            now = time;
        }
    }

    static void chipRedraws() {
        long follow = ChipRedraw.FOLLOW_MS, stream = ChipRedraw.STREAM_MS;
        Screen tv = new Screen();
        tv.store();
        tv.to(10000);
        eq(List.of(10000L), tv.drawn, "the first change is drawn at once");
        for (int i = 1; i <= 22; i++) { tv.to(10000 + i); tv.store(); }
        eq(1, tv.queue.size(), "a burst shares one redraw");
        tv.to(10000 + follow - 1);
        eq(1, tv.shown, "which waits for the rest of it");
        tv.to(10000 + follow);
        eq(23, tv.shown, "and draws the last value");
        tv.store();
        eq(10000 + follow + stream, tv.queue.peek(), "changes that go on wait longer");
        tv.to(100000);
        eq(3, tv.drawn.size(), "nothing is drawn while nothing changes");
        eq(tv.stored, tv.shown, "and nothing is left out");
        tv.store();
        tv.to(100000);
        eq(100000L, tv.drawn.get(3), "after a quiet moment a change is drawn at once again");

        // The tick or a card draws the change first: its own redraw is dropped, and the distance counts from there.
        tv.to(100001);
        tv.store();
        tv.to(100200);
        tv.render();
        check(tv.queue.isEmpty() && tv.shown == tv.stored, "a render takes over the waiting change");
        tv.store();
        eq(100200 + stream, tv.queue.peek(), "distance from the render that drew it");
        tv.to(200000);
        tv.render();
        tv.store();
        eq(200000L, tv.queue.peek(), "a render without a new chip delays nothing");

        // A chip stored while a render already reads the board has to get a render of its own.
        tv.to(300000);
        tv.reading = () -> { tv.reading = () -> {}; tv.store(); };
        tv.store();
        tv.to(300000);
        check(tv.shown < tv.stored, "too late for this render");
        tv.to(300000 + follow);
        eq(tv.stored, tv.shown, "drawn by the next");

        // Twelve chips that change every second on a slow TV: the tick carries them, with no redraws on top.
        for (int cost : new int[]{16, 60, 150}) {
            Screen slow = new Screen();
            slow.to(20000);
            long tick = slow.now + 300;
            for (int i = 0; i < 720; i++) {
                slow.to(slow.now + 83);
                if (slow.now >= tick) { slow.render(); tick = slow.now + cost + 500; }
                slow.store();
            }
            check(slow.drawn.size() <= 2, "a stream adds no redraws to the tick at " + cost + " ms: " + slow.drawn);
        }

        // Changes at any distance and no tick at all: never close together, never more than two a second, never late.
        java.util.Random random = new java.util.Random(4);
        Screen busy = new Screen();
        for (long end = busy.now + 60000; busy.now < end; ) {
            busy.store();
            int stored = busy.stored;
            long at = busy.now;
            busy.to(at + random.nextInt(random.nextInt(8) == 0 ? 900 : 40));
            if (busy.now >= at + stream) check(busy.shown >= stored, "drawn within " + stream + " ms");
        }
        busy.to(busy.now + stream);
        eq(busy.stored, busy.shown, "the last value of a stream is drawn");
        for (int i = 1; i < busy.drawn.size(); i++)
            check(busy.drawn.get(i) - busy.drawn.get(i - 1) >= follow, "redraws keep their distance");
        for (int i = 2; i < busy.drawn.size(); i++)
            check(busy.drawn.get(i) - busy.drawn.get(i - 2) >= follow + stream, "at most two a second");
    }

    /**
     * Real threads and the real boards. One writer holds the card board like a panel request does, one has only the chip
     * board, and the main thread draws under both locks. A listener that asked for the card board would hang here.
     */
    static void chipRedrawLocks() throws Exception {
        Fake f = new Fake();
        java.util.concurrent.ScheduledExecutorService main = java.util.concurrent.Executors.newSingleThreadScheduledExecutor();
        java.util.concurrent.ExecutorService writers = java.util.concurrent.Executors.newFixedThreadPool(2);
        java.util.concurrent.ConcurrentHashMap<Object,Object> shown = new java.util.concurrent.ConcurrentHashMap<>();
        Set<java.util.concurrent.Future<?>> posted = java.util.concurrent.ConcurrentHashMap.newKeySet();
        // A clock a hundred times too fast keeps the waits under 8 ms.
        java.util.function.LongSupplier clock = () -> System.nanoTime() / 10000;
        ChipRedraw[] redraw = new ChipRedraw[1];
        Runnable render = () -> {
            redraw[0].drawing();
            synchronized (f.cards) {
                for (Map<String,Object> row : f.cards.withLocalRows(f.chips.rows())) shown.put(row.get("id"), row.get("text"));
            }
        };
        redraw[0] = new ChipRedraw(clock,
                at -> posted.add(main.schedule(render, Math.max(0, at - clock.getAsLong()) * 10, TimeUnit.MICROSECONDS)),
                () -> posted.removeIf(message -> message.cancel(false) || message.isDone()));
        f.chips.onChanged(redraw[0]::changed);
        try {
            List<java.util.concurrent.Future<?>> done = new ArrayList<>();
            for (String id : List.of("held", "free")) done.add(writers.submit(() -> {
                for (int i = 0; i <= 300; i++) {
                    Map<String,Object> doc = Json.fields("text", "v" + i);
                    if (id.equals("free")) f.chips.put(id, doc);
                    else synchronized (f.cards) { f.chips.put(id, doc); f.cards.tick(); }
                }
            }));
            for (java.util.concurrent.Future<?> writer : done) writer.get(60, TimeUnit.SECONDS);
            // No tick here, so only the board's own word can bring the last values to the screen.
            for (int i = 0; i < 3000 && !(Map.of("held", "v300", "free", "v300").equals(shown)); i++) Thread.sleep(10);
            eq(Map.of("held", "v300", "free", "v300"), new java.util.HashMap<>(shown), "last values drawn without a tick");
        } finally {
            writers.shutdownNow();
            main.shutdownNow();
        }
    }

    static void chipFocusLayout() throws Exception {
        List<Map<String,Object>> rows = new ArrayList<>();
        for (int i = 0; i < 7; i++) {
            Map<String,Object> row = Json.fields("id","item-"+i);
            if (i > 3) row.put("button",Json.fields("id","finish","label","Finish"));
            rows.add(row);
        }
        Map<String,ChipLayout.Group> groups = ChipLayout.groups(rows,"bottom_right");
        ChipLayout.Group group = groups.get("bottom_right");
        eq(3,ChipLayout.actions(groups).size(),"overflow actions remain reachable");
        group.reveal("item-6",0);
        eq(2,group.offset,"page only far enough to show selected item");
        eq(2,group.hidden,"one count for all off-page rows");
        group.reveal(null,0);
        eq(rows.subList(0,5),group.visible,"restore the idle page");
        eq(0,ChipLayout.tooltipX(10,90,500),"clamp a tip near the left edge");
        eq(410,ChipLayout.tooltipX(480,90,500),"clamp a tip near the right edge");
        eq(4,ChipLayout.inkX(30,1,21),"OK keycap centers the glyph ink, not the advance width");
        int inkX = ChipLayout.inkX(31,2,20);
        eq(true,Math.abs((inkX+2) - (31-(inkX+20))) <= 1,"an odd remainder leaves at most 1 px between the keycap gaps");
        eq(6,ChipLayout.inkX(30,-1,19),"a glyph overhanging its origin still centers");
        Map<String,ChipLayout.Group> hiddenRow = ChipLayout.groups(rows,"bottom_right",3);
        ChipLayout.Group scrolled = hiddenRow.get("bottom_right");
        eq(4,ChipLayout.hiddenNeighbor(scrolled,"item-2",KeyPolicy.RIGHT,false,1),"Right scrolls to the next hidden action");
        eq(-1,ChipLayout.hiddenNeighbor(scrolled,"item-2",KeyPolicy.DOWN,false,1),"a row does not scroll with Down");
        eq(-1,ChipLayout.hiddenNeighbor(scrolled,"item-2",KeyPolicy.LEFT,false,1),"nothing hides before the first page");
        scrolled.reveal("item-6",0,3);
        eq(-1,ChipLayout.hiddenNeighbor(scrolled,"item-6",KeyPolicy.RIGHT,false,1),"the last page has no next action");
        eq(-1,ChipLayout.hiddenNeighbor(scrolled,"item-4",KeyPolicy.LEFT,false,1),"hidden read-only chips are skipped");
        rows.get(6).put("position","top_left");
        groups = ChipLayout.groups(rows,"bottom_right");
        List<Map<String,Object>> ordered = ChipLayout.actions(groups);
        eq(Arrays.asList(rows.get(6),rows.get(4),rows.get(5)),ordered,"placement order omits passive chips");
        eq(2,ChipLayout.move(groups,ordered,1,KeyPolicy.RIGHT),"next chip");
        eq(1,ChipLayout.move(groups,ordered,2,KeyPolicy.LEFT),"previous chip");
        eq(2,ChipLayout.move(groups,ordered,2,KeyPolicy.RIGHT),"right edge stays put");
        eq(0,ChipLayout.move(groups,ordered,0,KeyPolicy.LEFT),"left edge stays put");
        eq(0,ChipLayout.move(groups,ordered,1,KeyPolicy.DOWN),"down wraps to next group");
        eq(1,ChipLayout.move(groups,ordered,0,KeyPolicy.DOWN),"down enters first chip of next group");
        Map<String,Object> captured = new java.util.LinkedHashMap<>(rows.get(4));
        eq(true,ChipLayout.keepsPress(ordered,1,captured),"unrelated redraw preserves the held OK");
        Map<String,Object> changed = new java.util.LinkedHashMap<>(captured);
        changed.put("occurrence","next-cycle");
        eq(false,ChipLayout.keepsPress(ordered,1,changed),"another occurrence cancels the held OK");
        eq(false,ChipLayout.keepsPress(ordered,-1,captured),"empty strip cancels the held OK");
        ordered.remove(1);
        eq(1,ChipLayout.survivor(ordered,rows.get(4),1),"selection passes to next surviving chip");
        eq(0,ChipLayout.survivor(ordered,rows.get(6),1),"retained chip keeps selection");
        ordered.clear();
        eq(-1,ChipLayout.survivor(ordered,rows.get(4),1),"empty strip returns to owner");
        Fake receiver = new Fake();
        Settings settings = receiver.settings;
        settings.putLook("chores",Json.fields("name","Chores","style",Json.fields(
                "chip_focus_text_color","#FF9911","chip_tooltip_background","#173321","chip_tooltip_font","mono")));
        ChipSpec chip = ChipSpec.parse("task",Json.fields("text","Laundry","look","chores",
                "style",Json.fields("chip_tooltip_corner","pill")),0,false,settings::hasLook);
        Map<String,Object> visual = settings.chipVisual(chip.look);
        visual.putAll(chip.style);
        eq("#173321",visual.get("chip_tooltip_background"),"look controls tooltip fill");
        eq("mono",visual.get("chip_tooltip_font"),"chip inherits the look font");
        eq("pill",visual.get("chip_tooltip_corner"),"individual chip controls its tooltip corner");
        eq("small",settings.chipVisual("chores").get("chip_tooltip_corner"),"sibling keeps subtle default corner");
        eq("#FF9911",visual.get("chip_focus_text_color"),"partial tooltip override preserves look focus text");
        for (Map<String,Object> invalid : List.of(Json.fields("chip_focus_background","#FFF"),
                Json.fields("chip_focus_text_color","orange"), Json.fields("chip_tooltip_opacity",94),
                Json.fields("chip_tooltip_size","full"), Json.fields("chip_tooltip_padding","wide"),
                Json.fields("chip_tooltip_shadow","bright"), Json.fields("chip_tooltip_corner",12))) {
            error(receiver.route("PUT","chips/task",Json.fields("text","Task","style",invalid)),400,"bad chip");
        }
        Map<String,Object> task = Json.fields("text","Laundry","button",Json.fields("id","done","label","Done"));
        receiver.chips.put("earlier",task);
        receiver.chips.put("later",Json.fields("text","Delivery"));
        receiver.chips.put("earlier",task);
        eq("later",receiver.chips.rows().get(0).get("id"),"renewal preserves neighbor order");
    }

    static void chipActions() throws Exception {
        Fake f = new Fake();
        Map<String,Object> action = Json.fields("id","check","label","Check the status");
        long until = f.now / 1000 + 300;
        Map<String,Object> request = Json.fields("text","Ready","button",action,"occurrence","round1",
                "visibility","on_demand","outside_until",until);
        f.chips.put("item",request);
        f.restart();
        Map<String,Object> row = f.chips.rows().get(0);
        eq(action,row.get("button"),"restored custom action");
        eq(until,row.get("outside_until"),"restored promotion");
        eq(1,f.cards.visibleChips(List.of(row),"always",false).size(),"outside window");
        f.now = until * 1000;
        eq(0,f.cards.visibleChips(List.of(row),"always",false).size(),"outside deadline is exclusive");
        ChipSpec stale = f.chips.capture(row);
        f.chips.put("item",request);
        check(!f.chips.press(stale,f.events),"identical replacement invalidates an armed key");
        ChipSpec current = f.chips.capture(row);
        long cursor = f.events.latest();
        check(f.chips.press(current,f.events) && !f.chips.press(current,f.events),"one dismiss");
        Map<?,?> event = (Map<?,?>)f.since(cursor).get(0);
        eq("chip.button",event.get("type"),"receiver action");
        eq("round1",event.get("occurrence"),"specific occurrence");
        eq("check",event.get("button"),"stable button id");
        eq(0,f.chips.rows().size(),"dismissed locally");

        action.put("keep",true);
        f.chips.put("item",Json.fields("text","Keep","button",action,"expires",1));
        current = f.chips.capture(f.chips.rows().get(0));
        check(f.chips.press(current,f.events) && f.chips.press(current,f.events),"separate presses on retained chip");
        check(!f.chips.step(current,true,f.events),"non-steppable chip ignores step");
        check(!((Map<?,?>)f.since(cursor).get(1)).containsKey("occurrence"),"occurrence optional");
        f.now += 1000;
        check(!f.chips.press(current,f.events),"expired chip cannot fire");

        Map<String,Object> stepBtn = Json.fields("id","toggle","label","Turn off Lamp","keep",true,"step",true,"step_hint","Brightness");
        f.chips.put("dimmer",Json.fields("text","Lamp 50%","button",stepBtn,"kind","control","state","on"));
        f.restart();
        Map<String,Object> stepRow = f.chips.rows().get(0);
        eq(stepBtn,stepRow.get("button"),"restored steppable button");
        ChipSpec stepSpec = f.chips.capture(stepRow);
        long stepCursor = f.events.latest();
        check(f.chips.step(stepSpec,true,f.events) && f.chips.step(stepSpec,false,f.events),"step up and down retain chip");
        List<?> stepEvents = f.since(stepCursor);
        eq(2,stepEvents.size(),"two step events");
        eq("step_up",((Map<?,?>)stepEvents.get(0)).get("button"),"step_up button event");
        eq("step_down",((Map<?,?>)stepEvents.get(1)).get("button"),"step_down button event");
        eq(1,f.chips.rows().size(),"stepped chip stays on board");
        check(!f.chips.alt(stepSpec,true,f.events),"a chip without alt has no second pair of arrows");
        Map<String,Object> altBtn = Json.fields("id","toggle","label","Pause Speaker","keep",true,"step",true,"step_hint","Volume",
                "alt",true,"alt_hint","Track");
        f.chips.put("speaker",Json.fields("text","Speaker","button",altBtn,"kind","control","state","on"));
        f.restart();
        Map<String,Object> altRow = f.chips.rows().stream().filter(r -> "speaker".equals(r.get("id"))).findFirst().get();
        eq(altBtn,altRow.get("button"),"restored second pair of arrows");
        ChipSpec altSpec = f.chips.capture(altRow);
        long altCursor = f.events.latest();
        check(f.chips.alt(altSpec,true,f.events) && f.chips.alt(altSpec,false,f.events),"alt up and down retain chip");
        List<?> altEvents = f.since(altCursor);
        eq(2,altEvents.size(),"two alt events");
        eq("alt_up",((Map<?,?>)altEvents.get(0)).get("button"),"alt_up button event");
        eq("alt_down",((Map<?,?>)altEvents.get(1)).get("button"),"alt_down button event");
        eq("speaker",((Map<?,?>)altEvents.get(0)).get("id"),"alt event names its chip");
        f.chips.delete("speaker");
        check(!f.chips.alt(altSpec,true,f.events),"a removed chip cannot fire alt");
        // Vertical ChipLayout navigation: UP/DOWN moves within column, LEFT/RIGHT crosses groups.
        List<Map<String,Object>> vRows = List.of(
                Json.fields("id","a","position","bottom_left","button",stepBtn),
                Json.fields("id","b","position","bottom_left","button",stepBtn),
                Json.fields("id","c","position","top_right","button",stepBtn));
        Map<String,ChipLayout.Group> vGroups = ChipLayout.groups(vRows,"top_left");
        List<Map<String,Object>> vActions = ChipLayout.actions(vGroups);
        // top_right is index 0 in POSITIONS order, bottom_left has indices 1 ("a") and 2 ("b").
        eq(2,ChipLayout.move(vGroups,vActions,1,KeyPolicy.DOWN,true),"vertical DOWN moves to next chip in column");
        eq(1,ChipLayout.move(vGroups,vActions,2,KeyPolicy.UP,true),"vertical UP moves to previous chip in column");
        eq(0,ChipLayout.move(vGroups,vActions,1,KeyPolicy.RIGHT,true),"vertical RIGHT jumps to other group");
        f.chips.delete("dimmer");
        // Meter, tile variant, indicator, sublabel, confirm, order sorting, and ID-based survivor tracking.
        Map<String,Object> tileMeter = Json.fields("value", 65.0, "min", 0.0, "max", 100.0, "step", 10.0, "unit", "%", "style", "ticks");
        Map<String,Object> confirmBtn = Json.fields("id","toggle","label","Turn off Lamps","keep",true,"step",true,"step_hint","Brightness",
                "confirm",true,"confirm_label","Press OK again");
        f.chips.put("tile_b", Json.fields("text","Second","sublabel","Heat · now 68°","variant","tile","indicator","level",
                "order",1,"meter",tileMeter,"button",confirmBtn));
        f.chips.put("tile_a", Json.fields("text","First","sublabel","On","variant","tile","indicator","toggle",
                "order",0,"button",Json.fields("id","toggle","label","Turn off","keep",true)));
        f.restart();
        List<Map<String,Object>> orderedRows = f.chips.rows();
        eq("tile_a", orderedRows.get(0).get("id"), "explicit order 0 sorts before order 1");
        eq("tile_b", orderedRows.get(1).get("id"), "explicit order 1 sorts second");
        eq("tile", orderedRows.get(1).get("variant"), "restored tile variant");
        eq("level", orderedRows.get(1).get("indicator"), "restored level indicator");
        eq("Heat · now 68°", orderedRows.get(1).get("sublabel"), "restored sublabel");
        eq(tileMeter, orderedRows.get(1).get("meter"), "restored meter");
        eq(confirmBtn, orderedRows.get(1).get("button"), "restored confirm button");
        eq(0.65f, ChipSpec.meterFraction(tileMeter, 65.0), "meterFraction");
        eq(75.0, ChipSpec.stepMeterValue(tileMeter, 65.0, true), "stepMeterValue up");
        eq(0.0, ChipSpec.stepMeterValue(tileMeter, 5.0, false), "stepMeterValue clamps at min");
        eq("65%", ChipSpec.formatMeterValue(65.0, "%"), "formatMeterValue percent");
        eq("70.5°", ChipSpec.formatMeterValue(70.5, "°"), "formatMeterValue half-degree");
        Map<String,Object> fracMeter = Json.fields("value", 0.5, "min", 0.5, "max", 5.0, "step", 0.25, "unit", "W");
        eq(0.75, ChipSpec.stepMeterValue(fracMeter, 0.5, true), "stepMeterValue 0.25 step up");
        eq(0.5, ChipSpec.stepMeterValue(fracMeter, 0.5, false), "stepMeterValue rounds before clamp at fractional min");
        eq("0.75 W", ChipSpec.formatMeterValue(0.75, "W"), "formatMeterValue two decimals with spaced unit");
        f.chips.put("sq_chip", Json.fields("text","Square","sublabel","On","variant","square","indicator","toggle",
                "order",2,"button",Json.fields("id","toggle","label","Toggle","keep",true)));
        f.chips.put("ic_chip", Json.fields("text","Icon","icon","mdi:lamp","variant","icon",
                "order",3,"button",Json.fields("id","toggle","label","Toggle Lamp","keep",true)));
        f.chips.put("qb_chip", Json.fields("text","AC","sublabel","Cool","icon","mdi:air-conditioner",
                "variant","quick_control","tile_size","tall","badge","75°","icon_animation","pulse","on_color","#87D1EB",
                "state","on","lit",false,"order",4,"button",Json.fields("id","toggle","label","Toggle AC","keep",true)));
        error(f.route("PUT","chips/bad_lit",Json.fields("text","Bad","variant","quick_control","lit","no")),400,"bad chip");
        ok(f.route("PUT","settings",Json.fields("display",Json.fields(
                "chip_dock_titles",Json.fields("bottom_right","Living Room"),
                "chip_dock_clocks",Json.fields("bottom_right",true),
                "chip_dock_colors",Json.fields("bottom_right","#0F1416"),
                "chip_dock_opacities",Json.fields("bottom_right",90),
                "chip_dock_transitions",Json.fields("bottom_right","slide"),
                "chip_grid_rows",Json.fields("bottom_right","even","top_left","staggered")))));
        error(f.route("PUT","settings",Json.fields("display",Json.fields(
                "chip_grid_rows",Json.fields("top_left","odd")))),400,"bad settings");
        ok(f.route("PUT","settings",Json.fields("display",Json.fields(
                "chip_dock_titles",Json.fields("top_left","A".repeat(40))))));
        error(f.route("PUT","settings",Json.fields("display",Json.fields(
                "chip_dock_titles",Json.fields("top_left","A".repeat(41))))),400,"bad settings");
        ok(f.route("PUT","settings",Json.fields("display",Json.fields(
                "chip_dock_titles",Json.fields("top_left",null)))));
        error(f.route("PUT","settings",Json.fields("display",Json.fields(
                "chip_dock_opacities",Json.fields("bottom_right",93)))),400,"bad settings");
        error(f.route("PUT","settings",Json.fields("display",Json.fields(
                "chip_dock_colors",Json.fields("bottom_right","not-hex")))),400,"bad settings");
        error(f.route("PUT","chips/bad_qb",Json.fields("text","Bad","icon_animation","bounce")),400,"bad chip");
        // B1, S2, S3: auto-select guard under fullscreen camera, quick_control preference, and grid stride reveal.
        eq(false, ChipLayout.canAutoSelect(true, false, true, false, true, "never", true), "fullscreen camera blocks auto-select");
        eq(false, ChipLayout.canAutoSelect(true, false, false, true, true, "never", true), "already selected skips auto-select");
        eq(false, ChipLayout.canAutoSelect(true, false, false, false, true, "always", false), "non-quick_control always-close skips auto-select");
        eq(true, ChipLayout.canAutoSelect(true, false, false, false, true, "always", true), "quick_control auto-selects on focused HUD");
        eq(true, ChipLayout.canAutoSelect(true, false, false, false, true, "never", false), "never-close auto-selects on focused HUD");
        eq(1, ChipLayout.preferredAutoSelect(List.of(
                Json.fields("id","rem","position","top_left","button",Json.fields("id","a","label","Done")),
                Json.fields("id","qb0","position","bottom_right","variant","quick_control","button",Json.fields("id","a","label","Light")))),
                "auto-select prefers quick_control tile over top_left reminder");
        List<Map<String,Object>> sixGrid = new ArrayList<>();
        for (int i = 0; i < 6; i++) sixGrid.add(Json.fields("id","m"+i,"position","bottom_right","button",Json.fields("id","a","label","M"+i)));
        ChipLayout.Group strideGrp = ChipLayout.groups(sixGrid, "bottom_right", 4).get("bottom_right");
        strideGrp.reveal("m4", 0, 4, 2);
        eq(2, strideGrp.offset, "grid overflow scrolls by column stride so tiles keep columns");
        eq("m4", strideGrp.visible.get(2).get("id"), "m4 stays in even column 0");
        f.restart();
        List<Map<String,Object>> afterVariants = f.chips.rows();
        eq("square", afterVariants.get(2).get("variant"), "restored square variant");
        eq("icon", afterVariants.get(3).get("variant"), "restored icon variant");
        eq("quick_control", afterVariants.get(4).get("variant"), "restored quick_control variant");
        eq("tall", afterVariants.get(4).get("tile_size"), "restored quick_control tile_size");
        eq("75°", afterVariants.get(4).get("badge"), "restored quick_control badge");
        eq("pulse", afterVariants.get(4).get("icon_animation"), "restored quick_control icon_animation");
        eq("#87D1EB", afterVariants.get(4).get("on_color"), "restored quick_control on_color");
        eq(false, afterVariants.get(4).get("lit"), "restored quick_control lit");
        eq(false, afterVariants.get(3).containsKey("lit"), "a chip without lit has none");
        // An idle thermostat is on, but its tile rests like one that is off.
        eq("off", ChipSpec.fillState(afterVariants.get(4), "on"), "unlit tile takes the resting fill");
        eq("off", ChipSpec.fillState(afterVariants.get(4), "off"), "unlit tile that is off stays off");
        eq(null, ChipSpec.fillState(afterVariants.get(4), null), "unlit tile without a state");
        for (Object lit : new Object[]{true, null})
            eq("on", ChipSpec.fillState(Json.fields("variant","quick_control","lit",lit), "on"), "lit " + lit + " keeps the fill");
        eq("on", ChipSpec.fillState(Json.fields("variant","square","lit",false), "on"), "lit applies to quick_control tiles only");
        eq("72°", ChipSpec.levelText("on", "Cool · Idle", 72.0, "°"), "an unlit tile still shows its target");
        eq("Living Room", f.settings.chipDockTitle("bottom_right"), "restored chip_dock_titles");
        eq(true, f.settings.chipDockClock("bottom_right"), "restored chip_dock_clocks");
        eq("#0F1416", f.settings.chipDockColor("bottom_right"), "restored chip_dock_colors");
        eq(90, f.settings.chipDockOpacity("bottom_right"), "restored chip_dock_opacities");
        eq("slide", f.settings.chipDockTransition("bottom_right"), "restored chip_dock_transitions");
        eq(true, f.settings.chipGridEven("bottom_right"), "restored chip_grid_rows");
        eq(false, f.settings.chipGridEven("top_left"), "a staggered grid");
        eq(false, f.settings.chipGridEven("bottom_left"), "a grid is staggered by default");
        eq(2, ChipLayout.gridColumns("bottom_left", 6), "side grid uses 2 columns");
        eq(3, ChipLayout.gridColumns("bottom", 6), "center grid uses 2 rows (3 cols for 6 items)");
        eq(4, ChipLayout.gridColumns("bottom", 8), "center grid uses 2 rows (4 cols for 8 items)");
        Map<String,ChipLayout.Group> gGroups = ChipLayout.groups(List.of(
                Json.fields("id","g0","position","bottom_left","button",Json.fields("id","a","label","0")),
                Json.fields("id","g1","position","bottom_left","button",Json.fields("id","a","label","1")),
                Json.fields("id","g2","position","bottom_left","button",Json.fields("id","a","label","2")),
                Json.fields("id","g3","position","bottom_left","button",Json.fields("id","a","label","3"))), "top_left");
        List<Map<String,Object>> gActions = ChipLayout.actions(gGroups);
        eq(1, ChipLayout.move(gGroups, gActions, 0, KeyPolicy.RIGHT, "grid"), "grid RIGHT moves across row");
        eq(2, ChipLayout.move(gGroups, gActions, 0, KeyPolicy.DOWN, "grid"), "grid DOWN moves to next row same col");
        eq(2, ChipLayout.move(gGroups, gActions, 3, KeyPolicy.LEFT, "grid"), "grid LEFT moves across row");
        eq(1, ChipLayout.move(gGroups, gActions, 3, KeyPolicy.UP, "grid"), "grid UP moves to prev row same col");
        eq(1, ChipLayout.move(gGroups, gActions, 1, KeyPolicy.UP, "grid"), "grid UP from top-right row stays at index to exit chip focus");
        // S1: overflow +N slot included in gridColumns for both drawing and navigation.
        List<Map<String,Object>> fiveTop = new ArrayList<>();
        for (int i = 0; i < 5; i++) fiveTop.add(Json.fields("id", "t" + i, "position", "top", "button", Json.fields("id", "a", "label", "T" + i)));
        ChipLayout.Group topOverflow = ChipLayout.groups(fiveTop, "top", 4).get("top");
        eq(3, ChipLayout.gridColumns("top", topOverflow), "gridColumns includes +N overflow slot");
        // B1: ragged/mixed sensor grids and overflowing grids remain 100% reachable from every action.
        Map<String,ChipLayout.Group> mixedGrid = ChipLayout.groups(List.of(
                Json.fields("id","s0","position","bottom_left"),
                Json.fields("id","a0","position","bottom_left","button",Json.fields("id","a","label","Light")),
                Json.fields("id","a1","position","bottom_left","button",Json.fields("id","a","label","Lock"))), "bottom_left");
        List<Map<String,Object>> mixedActs = ChipLayout.actions(mixedGrid);
        eq(1, ChipLayout.move(mixedGrid, mixedActs, 0, KeyPolicy.DOWN, "grid"), "ragged mixed grid DOWN reaches lock");
        eq(0, ChipLayout.move(mixedGrid, mixedActs, 1, KeyPolicy.UP, "grid"), "ragged mixed grid UP reaches light past sensor");
        eq(0, ChipLayout.move(mixedGrid, mixedActs, 0, KeyPolicy.UP, "grid"), "topmost action UP stays at index so Overlay exits focus");
        for (String pos : new String[]{"bottom_left", "bottom"}) {
            for (int n : new int[]{6, 8}) {
                List<Map<String,Object>> rows = new ArrayList<>();
                for (int i = 0; i < n; i++) rows.add(Json.fields("id", "ov" + i, "position", pos, "button", Json.fields("id", "a", "label", "C" + i)));
                Map<String,ChipLayout.Group> ovGroups = ChipLayout.groups(rows, pos, 5);
                List<Map<String,Object>> ovActs = ChipLayout.actions(ovGroups);
                java.util.Set<Integer> visited = new java.util.HashSet<>();
                int cur = 0;
                visited.add(cur);
                for (int step = 0; step < n + 2; step++) {
                    int nxt = ChipLayout.move(ovGroups, ovActs, cur, KeyPolicy.RIGHT, "grid");
                    ovGroups.get(pos).reveal((String) ovActs.get(nxt).get("id"), ovGroups.get(pos).offset, 5);
                    cur = nxt;
                    visited.add(cur);
                }
                eq(n, visited.size(), "overflowing grid reaches every control in " + pos + " n=" + n);
            }
        }
        // N1: Square/tile sizing floor & non-doubling width, plus textless web card header collapse across expand/collapse.
        eq(Math.round(1080 * .142f), ChipLayout.squareNaturalWidth(80, 24, 60, 1080), "square enforces .142h min width");
        eq(244, ChipLayout.squareNaturalWidth(80, 24, 220, 1080), "square honors intrinsic label width");
        eq(Math.round(1080 * .128f), ChipLayout.slotMinHeight(true, false, null, false, false, 1080), "square enforces .128h min height");
        eq(0, ChipLayout.slotMinHeight(false, false, null, false, false, 1080), "plain tile has 0 min height override");
        eq(300, ChipLayout.tileNaturalWidth(300, 24, 150, 20, 1080), "tile does not double-count measuredW + textW");
        eq(Math.round(1080 * .185f), ChipLayout.tileNaturalWidth(60, 20, 40, 16, 1080), "tile enforces .185h min width");
        check(CardFrame.shouldHideWebHeader(true, false, "none", "", "", "", false), "textless web card collapses empty header");
        check(!CardFrame.shouldHideWebHeader(true, false, "category", "", "", "", false), "category label keeps web header");
        check(!CardFrame.shouldHideWebHeader(true, false, "none", "Solar", "", "", false), "titled web card keeps header");
        check(!CardFrame.shouldAttachCopyOnToggle(true, true, false), "expanding textless web card keeps header detached");
        check(!CardFrame.shouldAttachCopyOnToggle(true, false, false), "collapsing textless web card keeps header detached");
        check(CardFrame.shouldAttachCopyOnToggle(false, true, false), "expanding titled web card attaches overlay header");
        check(CardFrame.shouldAttachCopyOnToggle(false, false, false), "collapsing titled web card reattaches header");
        f.chips.delete("sq_chip");
        f.chips.delete("ic_chip");
        f.chips.delete("qb_chip");
        Map<String,Object> updatedTileB = new java.util.LinkedHashMap<>(orderedRows.get(1));
        updatedTileB.put("sublabel", "75%");
        eq(1, ChipLayout.survivor(List.of(orderedRows.get(0), updatedTileB), orderedRows.get(1), 0), "survivor matches updated chip by id");
        f.chips.delete("tile_a");
        f.chips.delete("tile_b");

        for (Map<String,Object> invalid : List.of(Json.fields("button",Json.fields("id","bad key","label","X")),
                Json.fields("occurrence","orphan"),Json.fields("button",Json.fields("id","a","label","X","url","anything")),
                Json.fields("button",Json.fields("id","a","label","x\ny")),Json.fields("outside_until",1.5),
                Json.fields("outside_until",253402300800L),
                Json.fields("button",Json.fields("id","a","label","X","step",true)),
                Json.fields("button",Json.fields("id","a","label","X","keep",true,"step_hint","Bright")),
                Json.fields("button",Json.fields("id","a","label","X","keep",true,"step",true,"step_hint","a\nb")),
                Json.fields("button",Json.fields("id","a","label","X","keep",true,"step",true,"step_hint","x".repeat(25))),
                Json.fields("button",Json.fields("id","a","label","X","alt",true)),
                Json.fields("button",Json.fields("id","a","label","X","keep",true,"alt","yes")),
                Json.fields("button",Json.fields("id","a","label","X","keep",true,"alt_hint","Track")),
                Json.fields("button",Json.fields("id","a","label","X","keep",true,"alt",true,"alt_hint","a\nb")),
                Json.fields("button",Json.fields("id","a","label","X","keep",true,"alt",true,"alt_hint","x".repeat(25))),
                Json.fields("button",Json.fields("id","a","label","X","confirm_label","Sure?")),
                Json.fields("variant","card"),
                Json.fields("indicator","slider"),
                Json.fields("order",1000),
                Json.fields("meter",Json.fields("value",50,"min",100,"max",50)),
                Json.fields("meter",Json.fields("value",50,"style","wave")))) {
            invalid.put("text","X");
            error(f.route("PUT","chips/x",invalid),400,"bad chip");
        }
        action.remove("keep");
        f.chips.put("item",request);
        ChipSpec failing = f.chips.capture(f.chips.rows().get(0));
        java.io.File store = new java.io.File(f.directory,"chips.json");
        check(store.delete() && store.mkdir(),"inject failure");
        cursor = f.events.latest();
        failure(() -> f.chips.press(failing,f.events),500,"store failed");
        eq(cursor,f.events.latest(),"no action event on failed removal");
        check(store.delete(),"remove failure");
    }

    /** Which arrows step a tile, reach its second action or move focus, and the hints that say so. */
    static void chipArrows() throws Exception {
        int up = KeyPolicy.UP, down = KeyPolicy.DOWN, left = KeyPolicy.LEFT, right = KeyPolicy.RIGHT;
        // Not held: rows and columns step directly, as before; grids and second actions only move focus.
        for (boolean alt : new boolean[]{false, true}) {
            eq("step_up", ChipLayout.arrow(up, false, false, true, alt, false), "row UP steps");
            eq("step_down", ChipLayout.arrow(down, false, false, true, alt, false), "row DOWN steps");
            eq(null, ChipLayout.arrow(right, false, false, true, alt, false), "row RIGHT moves focus");
            eq("step_up", ChipLayout.arrow(right, false, true, true, alt, false), "column RIGHT steps");
            eq("step_down", ChipLayout.arrow(left, false, true, true, alt, false), "column LEFT steps");
            eq(null, ChipLayout.arrow(down, false, true, true, alt, false), "column DOWN moves focus");
            for (int key : new int[]{up, down, left, right}) {
                eq(null, ChipLayout.arrow(key, true, true, true, alt, false), "grid arrows move focus");
                eq(null, ChipLayout.arrow(key, false, false, false, alt, false), "a tile without steps moves focus");
            }
        }
        // Held with both pairs: the step axis of the layout keeps stepping, the other one does the second action.
        eq("step_up", ChipLayout.arrow(up, false, false, true, true, true), "held row UP steps");
        eq("alt_up", ChipLayout.arrow(right, false, false, true, true, true), "held row RIGHT is alt");
        eq("alt_down", ChipLayout.arrow(left, false, false, true, true, true), "held row LEFT is alt");
        for (boolean grid : new boolean[]{false, true}) {
            eq("step_up", ChipLayout.arrow(right, grid, true, true, true, true), "held column or grid RIGHT steps");
            eq("step_down", ChipLayout.arrow(left, grid, true, true, true, true), "held column or grid LEFT steps");
            eq("alt_up", ChipLayout.arrow(up, grid, true, true, true, true), "held column or grid UP is alt");
            eq("alt_down", ChipLayout.arrow(down, grid, true, true, true, true), "held column or grid DOWN is alt");
        }
        // Held with only one of the two: every arrow does it. A held grid tile without alt is the 0.8 behavior.
        eq("step_up", ChipLayout.arrow(up, true, true, true, false, true), "held grid UP still steps");
        eq("step_down", ChipLayout.arrow(left, true, true, true, false, true), "held grid LEFT still steps");
        eq("alt_up", ChipLayout.arrow(up, false, false, false, true, true), "alt only UP");
        eq("alt_down", ChipLayout.arrow(left, true, true, false, true, true), "alt only LEFT");

        eq(List.of("↑↓", "Hold OK"), java.util.Arrays.asList(ChipLayout.arrowCaps(false, false, true, true, false, false)), "row hints");
        eq(List.of("↑↓", "←→"), java.util.Arrays.asList(ChipLayout.arrowCaps(false, false, true, true, false, true)), "held row hints");
        eq(List.of("←→", "↑↓"), java.util.Arrays.asList(ChipLayout.arrowCaps(false, true, true, true, true, true)), "held column hints");
        eq(List.of("←→", "↑↓"), java.util.Arrays.asList(ChipLayout.arrowCaps(true, true, true, true, false, true)), "held grid hints");
        eq(java.util.Arrays.asList("Hold OK", null), java.util.Arrays.asList(ChipLayout.arrowCaps(true, true, true, true, false, false)), "grid says Hold OK once");
        eq(java.util.Arrays.asList(null, null), java.util.Arrays.asList(ChipLayout.arrowCaps(true, true, true, true, true, false)), "grid tile whose OK adjusts");
        eq(java.util.Arrays.asList(null, "Hold OK"), java.util.Arrays.asList(ChipLayout.arrowCaps(true, true, false, true, false, false)), "alt only hint");
        eq(java.util.Arrays.asList("↑↓", null), java.util.Arrays.asList(ChipLayout.arrowCaps(false, false, true, false, false, false)), "step only hint is unchanged");
        eq(java.util.Arrays.asList("Hold OK", null), java.util.Arrays.asList(ChipLayout.arrowCaps(true, true, true, false, false, false)), "step only grid hint is unchanged");

        eq("Off", ChipSpec.levelText("off", "Off", 65, "%"), "an off light reads Off");
        eq("Off", ChipSpec.levelText("off", null, 65, "%"), "an off tile without a sublabel reads Off");
        eq("0%", ChipSpec.levelText("off", "Closed", 0, "%"), "a closed cover keeps its position");
        eq("70°F", ChipSpec.levelText("on", "Heating", 70, "°F"), "Fahrenheit target");
        eq("21.5°C", ChipSpec.levelText("on", "Heating", 21.5, "°C"), "Celsius target");

        eq(java.util.Arrays.asList("Open · 60%", null), java.util.Arrays.asList(ChipSpec.stateText("on", "Open", "60%", false)), "the line has state and level");
        eq(java.util.Arrays.asList("Playing", "40%"), java.util.Arrays.asList(ChipSpec.stateText("on", "Playing", "40%", true)), "the level stands in the corner");
        eq(java.util.Arrays.asList("70%", null), java.util.Arrays.asList(ChipSpec.stateText("on", "70%", "70%", true)), "a level is never shown twice");
        eq(java.util.Arrays.asList("Off", null), java.util.Arrays.asList(ChipSpec.stateText("off", "Off", "Off", true)), "an off tile only reads Off");
        eq(java.util.Arrays.asList("40%", null), java.util.Arrays.asList(ChipSpec.stateText("on", null, "40%", false)), "a tile without a state reads its level");
        eq(java.util.Arrays.asList("9:41", null), java.util.Arrays.asList(ChipSpec.stateText("on", "9:41", null, false)), "a running timer reads its time");
        check(ChipSpec.plainState("off", null) && ChipSpec.plainState("70%", "70%") && ChipSpec.plainState(null, null)
                && !ChipSpec.plainState("Open", "60%"), "only a plain state is predicted after a press");

        eq(10, ChipSpec.meterSteps(Json.fields("value", 5)), "ten steps by default");
        eq(13, ChipSpec.meterSteps(Json.fields("min", 0, "max", 100, "step", 1)), "many steps stop at 13");
        float[][] bar = ChipLayout.levelParts("bar", .5f, 10, 200f, 5f);
        eq(2, bar.length, "a bar has its track and its fill");
        eq(100f, bar[1][2], "the fill ends at the value");
        eq(1, ChipLayout.levelParts("bar", 0f, 10, 200f, 5f).length, "an empty bar has no fill");
        eq(2 + 9, ChipLayout.levelParts("ticks", .5f, 10, 200f, 5f).length, "ticks stand between the steps");
        eq(2, ChipLayout.levelParts("ticks", .5f, 13, 200f, 5f).length, "more than 12 steps have no ticks");
        float[][] segments = ChipLayout.levelParts("segmented", .02f, 10, 200f, 5f);
        eq(10, segments.length, "one segment for each step");
        eq((float) ChipLayout.LEVEL_FILL, segments[0][5], "a low level lights the first segment");
        eq((float) ChipLayout.LEVEL_TRACK, segments[1][5], "the rest stays unlit");
        eq(200f, (float) Math.round(segments[9][0] + segments[9][2]), "the segments fill the width");

        Fake f = new Fake();
        f.chips.setEntitlements(Entitlements.memory(false));
        Map<String,Object> button = Json.fields("id","toggle","label","Pause","keep",true,"alt",true,"alt_hint","Track");
        error(f.route("PUT","chips/media",Json.fields("text","Media","button",button)), 402,
                "Herald Pro required for a second pair of remote arrows on one tile (" + Entitlements.PRO_BASE_URL + ")");
        f.chips.setEntitlements(Entitlements.memory(true));
        ok(f.route("PUT","chips/media",Json.fields("text","Media","button",button)));
        ChipSpec held = f.chips.capture(f.chips.rows().get(0));
        f.chips.setEntitlements(Entitlements.memory(false));
        long cursor = f.events.latest();
        check(!f.chips.alt(held,true,f.events) && cursor == f.events.latest(), "the second pair of arrows stops with Pro");
    }

    static void chipBulk() throws Exception {
        Fake f = new Fake();
        f.chips.put("keep",Json.fields("text","one"));
        error(f.route("PUT","chips/keep",Json.fields("text","")),400,"bad chip");
        Map<String,Object> chip = Json.fields("id","new","icon","bell");
        for (List<?> rows : List.of(List.of(chip,chip),List.of(chip,Json.fields("id",".")),List.of(chip,Json.fields("id","bad")))) {
            error(f.route("PUT","chips",Json.fields("chips",rows)),400,"bad chip");
            eq("keep",f.chips.rows().get(0).get("id"),"failed bulk preserved old set");
        }
        List<Map<String,Object>> many = new ArrayList<>();
        for (int i=0; i<13; i++) many.add(Json.fields("id","a"+i,"text","x"));
        error(f.route("PUT","chips",Json.fields("chips",many)),409,"too many chips");
        ok(f.route("PUT","chips",Json.fields("chips",List.of(chip))));
        eq(List.of(f.chips.rows().get(0)),ok(f.route("GET","chips",Json.fields())).get("chips"),"collection shape");
        eq("new",f.chips.rows().get(0).get("id"),"replaced");
        File path = new File(f.directory,"chips.json");
        check(path.delete() && path.mkdir(),"inject save failure");
        error(f.route("DELETE","chips/new",Json.fields()),500,"store failed");
        eq("new",f.chips.rows().get(0).get("id"),"failed delete preserved");
        error(f.route("PUT","chips",Json.fields("chips",List.of())),500,"store failed");
        eq(1,f.chips.rows().size(),"failed replace preserved");
        check(path.delete(),"remove injected failure");
        eq(true,ok(f.route("DELETE","chips/new",Json.fields())).get("found"),"explicit delete");
    }

    static byte[] bitmap() throws IOException { return bitmap("png"); }

    static byte[] bitmap(String format) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        check(javax.imageio.ImageIO.write(new java.awt.image.BufferedImage(2,2,java.awt.image.BufferedImage.TYPE_INT_RGB),format,out),
                "the JDK writes " + format);
        return out.toByteArray();
    }

    /** Stands in for Android's decoder. The JDK can't read WebP, so a lossy WebP header counts as a picture. */
    static Object decoded(byte[] data) {
        if (data.length > 16 && new String(data, 8, 8, StandardCharsets.ISO_8859_1).equals("WEBPVP8 ")) return "webp";
        try { return javax.imageio.ImageIO.read(new ByteArrayInputStream(data)); }
        catch (IOException invalid) { return null; }
    }

    static void imageCache() throws IOException {
        Fake f = new Fake();
        byte[] data = bitmap();
        for (String bad : List.of(".x","a/b","x".repeat(65),""))
            failure(() -> f.images.put(bad,data),400,"bad key");
        for (int i=0;i<64;i++) f.images.put("k.tmp-"+i,data);
        f.images.size("k.tmp-0");
        f.images.put("_final",data);
        eq(64,f.images.count(),"cache cap");
        failure(() -> f.images.size("k.tmp-1"),404,"not cached");
        check(Arrays.equals(data,f.images.read("k.tmp-0")),"get refreshes LRU");
        f.restart(); eq(64,f.images.count(),"persisted cache");
    }

    static void imageSample() {
        for (int[] bounds : new int[][]{{1920,1080,1},{1921,1,2},{1920,1081,2},{3841,2160,4},
                {1,Integer.MAX_VALUE,2097152},{0,1,0}}) {
            if (bounds[2]==0) failure(() -> ImageStore.sampleSize(bounds[0],bounds[1]),400,"bad image");
            else eq(bounds[2],ImageStore.sampleSize(bounds[0],bounds[1]),"decode sample");
        }
    }

    static Reply rawImage(Fake f,String id,byte[] bytes) throws IOException {
        byte[] head = bytes("PUT /v1/images/"+id+" HTTP/1.1\r\n"+bearer(f.token)+"Content-Length: "+bytes.length+"\r\n\r\n");
        return run(f.api,new ByteArrayInputStream(concat(head,bytes)));
    }

    static CardSpec videoSpec(Fake f, Map<String, Object> video) {
        return new CardSpec(Json.fields("id", "cam", "category", "camera", "video", video), f.settings);
    }

    static void videoFields() {
        Fake f = new Fake();
        for (String scheme : List.of("rtsp","rtsps","http","https")) {
            for (int seconds : List.of(3,60)) {
                Map<String,Object> video = Json.fields("url",scheme + "://fixture.invalid/live","timeout",seconds,"tcp",true);
                eq(video, videoSpec(f, video).video, "accepted video");
            }
        }
        for (String scheme : List.of("rtmp","ftp","file"))
            failure(() -> videoSpec(f, Json.fields("url", scheme + "://fixture.invalid/live")),400,"bad video");
        for (Object seconds : List.of(2,61,3.5,"12"))
            failure(() -> videoSpec(f, Json.fields("url","http://fixture.invalid","timeout",seconds)),400,"bad video");
    }

    static void stallWatch() {
        StallWatch w = new StallWatch(4000, 30000);
        eq(-1, w.sample(0, 5), "first sample sets the baseline");
        eq(-1, w.sample(3999, 5), "quiet under 4 s");
        eq(StallWatch.STALLED, w.sample(4000, 5), "4 s without a frame");
        eq(-1, w.sample(5000, 5), "stall reported once");
        eq(StallWatch.LIVE, w.sample(6000, 9), "new frames clear it");
        eq(-1, w.sample(9999, 9), "quiet under 4 s again");
        eq(StallWatch.STALLED, w.sample(10000, 9), "second stall");
        eq(StallWatch.ENDED, w.sample(36000, 9), "30 s without a frame ends");
        eq(-1, w.sample(37000, 12), "ended is final");
        eq(StallWatch.ENDED, w.state(), "ended state");
        StallWatch quiet = new StallWatch(4000, 30000);
        eq(-1, quiet.sample(0, 1), "baseline");
        eq(StallWatch.ENDED, quiet.sample(30000, 1), "end without a prior stall sample");
        // WebRTC/WHEP uses a longer 7 s stall threshold so 4-6 s GOP keyframe waits do not flash Reconnecting…
        StallWatch web = new StallWatch(StallWatch.WEB_SHOW_MS, StallWatch.END_MS);
        eq(7000L, StallWatch.WEB_SHOW_MS, "WebRTC stall threshold is 7 s");
        eq(-1, web.sample(0, 10), "web baseline");
        eq(-1, web.sample(6999, 10), "web quiet under 7 s");
        eq(StallWatch.STALLED, web.sample(7000, 10), "web stalls at 7 s");
        eq(StallWatch.LIVE, web.sample(8000, 11), "web clears on next frame");
    }

    static void newestFrame() throws Exception {
        byte[] a = {1}, b = {2}, c = {3}, d = {4};
        NewestFrame hand = new NewestFrame();
        hand.drain(); // nothing offered yet
        hand.offer(a);
        hand.offer(b);
        check(hand.take() == b, "a newer frame replaces the waiting one");

        // The reader waits for a decode only before a reconnect, and for the waiting frame too.
        Thread reader = new Thread(hand::drain, "newest-frame-reader");
        reader.start();
        waiting(reader);
        hand.offer(c);
        check(hand.take() == c, "the frame offered during a decode is next");
        waiting(reader);

        // A frame offered during a decode waits for the paint as well, then goes to the decoder.
        hand.painting(true);
        hand.offer(a);
        byte[][] got = new byte[1][];
        Thread decoder = taking(hand, got);
        waiting(decoder);
        check(got[0] == null, "nothing to decode while a picture waits to paint");
        hand.painting(false);
        decoder.join(10_000);
        check(got[0] == a, "the waiting frame once the picture has painted");

        // Frames that arrive while the main thread is behind are dropped with the one that waited.
        hand.painting(true);
        hand.offer(b);
        got[0] = null;
        decoder = taking(hand, got);
        waiting(decoder);
        hand.offer(c);
        reader.join(10_000);
        check(!reader.isAlive(), "drained once the last decode ends and nothing waits, painted or not");
        hand.painting(false);
        waiting(decoder);
        check(got[0] == null, "no old frame after a late paint");
        hand.offer(d);
        decoder.join(10_000);
        check(got[0] == d, "the first frame after the paint");

        // close() ends both sides, whatever they wait for, and drops the frame.
        hand.offer(a);
        reader = new Thread(hand::drain, "newest-frame-reader");
        reader.start();
        waiting(reader);
        hand.close();
        reader.join(10_000);
        check(!reader.isAlive(), "close ends a drain");
        eq(null, hand.take(), "no frame after close");
        hand.offer(b);
        eq(null, hand.take(), "an offer after close is ignored");
        hand.drain();
    }

    private static Thread taking(NewestFrame hand, byte[][] got) {
        Thread t = new Thread(() -> {
            try { got[0] = hand.take(); } catch (InterruptedException e) { throw new AssertionError(e); }
        }, "newest-frame-decoder");
        t.start();
        return t;
    }

    /** Returns once the thread waits on a monitor, or fails after 10 s. */
    private static void waiting(Thread t) throws InterruptedException {
        for (long end = System.nanoTime() + 10_000_000_000L; t.getState() != Thread.State.WAITING; Thread.sleep(1))
            check(t.isAlive() && System.nanoTime() < end, t.getName() + " does not wait");
    }

    static void rtspsFields() {
        Fake f = new Fake();
        String pin = "ab".repeat(32);
        CardSpec spec = videoSpec(f, Json.fields("url", "rtsps://192.0.2.10:7441/abc", "cert_sha256", pin));
        eq("rtsps://192.0.2.10:7441/abc", spec.video.get("url"), "rtsps URL kept");
        eq(pin, spec.video.get("cert_sha256"), "certificate pin kept");
        check(!videoSpec(f, Json.fields("url", "rtsps://camera.example/abc")).video.containsKey("cert_sha256"), "no pin");
        failure(() -> videoSpec(f, Json.fields("url", "rtsp://192.0.2.10/abc", "cert_sha256", pin)), 400, "bad video");
        failure(() -> videoSpec(f, Json.fields("url", "rtsps://192.0.2.10/abc", "cert_sha256", "AB".repeat(32))), 400, "bad video");
        failure(() -> videoSpec(f, Json.fields("url", "rtsps://192.0.2.10/abc", "cert_sha256", 5)), 400, "bad video");
        failure(() -> videoSpec(f, Json.fields("url", "rtsps:///abc")), 400, "bad video");
        MonitorSpec monitor = new MonitorSpec(Json.fields("streams", List.of(
                Json.fields("url", "rtsps://192.0.2.10:7441/abc", "cert_sha256", pin))), f.settings);
        eq(pin, monitor.streams.get(0).video.get("cert_sha256"), "monitor stream pin");
        eq("rtsp://192.0.2.10:7441/abc?x=1", CameraTls.sessionUrl("rtsps://192.0.2.10:7441/abc?x=1"), "explicit port");
        eq("rtsp://camera.example:322/live", CameraTls.sessionUrl("rtsps://camera.example/live"), "default rtsps port");
        eq("rtsp://u:p%40ss@[fe80::1]:322/a", CameraTls.sessionUrl("RTSPS://u:p%40ss@[fe80::1]/a"), "user info and IPv6");
        illegal(() -> CameraTls.sessionUrl("rtsp://camera.example/live"), "rtsp is not rewritten");
        pass("rtsps: cards and monitors accept rtsps with an optional certificate pin; Media3 gets rtsp://host:port");
    }

    static void webrtcFields() {
        Fake f = new Fake();
        String token = "1~abcdefghijklmnopqrstuv";
        failure(() -> videoSpec(f, Json.fields("webrtc", Json.fields("token", "abcdefghijklmnopqrstuv"))), 400, "bad video");
        check(CardSpec.web(videoSpec(f, Json.fields("whep", "https://fixture.invalid/api/webrtc?src=a"))), "whep accepted");
        failure(() -> videoSpec(f, Json.fields("whep", "rtsp://fixture.invalid/a")), 400, "bad video");
        Map<String,Object> brokered = Json.fields("token", token, "ice_servers", List.of(Json.fields("urls", List.of("stun:x"))));
        eq(brokered, videoSpec(f, Json.fields("webrtc", brokered)).video.get("webrtc"), "webrtc accepted");
        failure(() -> videoSpec(f, Json.fields("webrtc", Json.fields("token", "1~" + token.substring(3)))), 400, "bad video");
        failure(() -> videoSpec(f, Json.fields("url", "rtsp://fixture.invalid/a", "whep", "https://fixture.invalid/w")), 400, "bad video");
        List<Object> nine = new ArrayList<>();
        for (int i = 0; i < 9; i++) nine.add(Json.fields("urls", "stun:x"));
        failure(() -> videoSpec(f, Json.fields("webrtc", Json.fields("token", token, "ice_servers", nine))), 400, "bad video");
        failure(() -> videoSpec(f, Json.fields("webrtc", Json.fields("token", token, "extra", 1))), 400, "bad video");
    }

    static void webrtcSessions() throws IOException {
        Fake f = new Fake();
        String a = f.issue("a"), b = f.issue("b");
        String token = "tokentokentokentokento";
        java.util.function.BiFunction<String, String, Reply> get = (who, path) -> {
            try { return f.request("GET", path, bearer(who), ""); } catch (IOException e) { throw new AssertionError(e); }
        };
        java.util.function.Function<String, String> key = raw -> WebRtcSessions.keys().stream()
                .filter(k -> k.endsWith("~" + raw)).findFirst().orElse(null);
        failure(() -> WebRtcSessions.offer(token, null), 404, "unknown token");
        check(WebRtcSessions.register(token, s -> {}) == null, "no player for a token no client sent");
        Map<String,Object> card = Json.fields("id","cam","title","Cam","video",Json.fields("webrtc",Json.fields("token",token)));
        eq(200, f.settingsRequest("POST", "/v1/cards", a, card).code, "card accepted");
        String mine = key.apply(token);
        check(mine != null && mine.matches("[0-9]+~" + token), "the TV keys the token by its client");
        check(WebRtcSessions.register("9" + mine, s -> {}) == null, "a key no client holds opens no player");
        List<String> scripts = new ArrayList<>();
        WebRtcSessions.Session session = WebRtcSessions.register(mine, scripts::add);
        check(session != null && token.equals(session.token), "player opens for the owner");
        eq(409, get.apply(a, "/v1/webrtc/" + token).code, "try later before the offer");
        eq(404, get.apply(b, "/v1/webrtc/" + token).code, "another client cannot read the offer");
        eq(Json.fields(token, null), ok(get.apply(a, "/v1/webrtc")).get("tokens"), "an attempt without an offer lists null");
        session.offer = "v=0";
        Map<String,Object> offer = ok(get.apply(a, "/v1/webrtc/" + token));
        eq("v=0", offer.get("sdp"), "offer served");
        eq((double) session.attempt, offer.get("attempt"), "offer names its attempt");
        eq(Boolean.FALSE, offer.get("muted"), "default 2-arg register reports muted=false");
        WebRtcSessions.Session mutedSession = WebRtcSessions.register(mine, scripts::add, true);
        mutedSession.offer = "v=0-muted";
        Map<String,Object> mutedOffer = ok(get.apply(a, "/v1/webrtc/" + token));
        eq("v=0-muted", mutedOffer.get("sdp"), "muted offer served");
        eq(Boolean.TRUE, mutedOffer.get("muted"), "3-arg register reports muted=true");
        // Restore original session for the remaining answer/candidate checks below.
        WebRtcSessions.remove(mutedSession);
        session = WebRtcSessions.register(mine, scripts::add);
        session.offer = "v=0";
        eq(200, f.settingsRequest("POST", "/v1/webrtc/" + token, a, Json.fields("answer", "v=1", "attempt", session.attempt)).code, "answer");
        eq(200, f.settingsRequest("POST", "/v1/webrtc/" + token, a, Json.fields("candidate", "candidate:1", "sdpMid", "0",
                "sdpMLineIndex", 0, "attempt", session.attempt)).code, "candidate");
        eq("answer(\"v=1\")", scripts.get(0), "answer forwarded first");
        check(scripts.get(1).startsWith("candidate(") && !scripts.get(1).contains("attempt"), "candidate forwarded second");
        eq(200, f.settingsRequest("POST", "/v1/webrtc/" + token, a, Json.fields("answer", "v=1", "attempt", session.attempt)).code,
                "a resent answer (lost acknowledgement) is accepted");
        eq(2, scripts.size(), "but not applied to the page twice");
        eq(409, f.settingsRequest("POST", "/v1/webrtc/" + token, a, Json.fields("answer", "v=1", "attempt", session.attempt - 1)).code,
                "an older attempt's answer is refused");
        eq(400, f.settingsRequest("POST", "/v1/webrtc/" + token, a, Json.fields("answer", "v=1")).code, "attempt required");
        eq(400, f.settingsRequest("POST", "/v1/webrtc/" + token, a, Json.fields("answer", "v=1", "extra", 1, "attempt", session.attempt)).code,
                "bad webrtc");
        eq(404, f.settingsRequest("POST", "/v1/webrtc/" + token, b, Json.fields("answer", "v=1", "attempt", session.attempt)).code,
                "another client cannot answer");
        eq(Json.fields(token, (double) session.attempt), ok(get.apply(a, "/v1/webrtc")).get("tokens"), "owner lists the ready attempt");
        eq(Json.fields(), ok(get.apply(b, "/v1/webrtc")).get("tokens"), "other clients list nothing");
        // The same value from another client is that client's own token: no conflict, nothing revealed.
        eq(200, f.settingsRequest("POST", "/v1/cards", b, Json.fields("id","other","title","Cam",
                "video",Json.fields("webrtc",Json.fields("token",token)))).code, "another client's equal token is its own");
        eq(404, get.apply(b, "/v1/webrtc/" + token).code, "and it still cannot reach the first client's player");
        long cursor = f.events.latest();
        f.events.add("video.offer", Json.fields("id", "cam", "token", token, "attempt", session.attempt), session.owner);
        java.util.function.Function<String, String> seen = who -> get.apply(who, "/v1/events?after=" + cursor).body;
        check(seen.apply(a).contains("video.offer"), "owner sees the offer event");
        check(!seen.apply(b).contains("video.offer") && f.since(cursor).isEmpty(), "other clients and MQTT do not");
        WebRtcSessions.remove(session);
        eq(Json.fields(token, null), ok(get.apply(a, "/v1/webrtc")).get("tokens"), "closed player leaves the token live");
        check(f.cards.delete("cam"), "card cleared");
        check(seen.apply(a).contains("video.retired"), "clearing retires the token");
        check(!seen.apply(b).contains("video.retired"), "retirement goes only to the owner");
        check(WebRtcSessions.register(mine, s -> {}) == null, "a retired token opens no player");
        eq(Json.fields(), ok(get.apply(a, "/v1/webrtc")).get("tokens"), "retired token no longer listed");
        check(f.cards.delete("other"), "other client's card cleared");

        String one = "monitortokenmonitortok1", two = "monitortokenmonitortok2";
        Map<String,Object> cams = Json.fields("id", "cams", "mode", "rotate", "interval", 5,
                "streams", List.of(Json.fields("webrtc", Json.fields("token", one)), Json.fields("webrtc", Json.fields("token", two))));
        eq(200, f.settingsRequest("POST", "/v1/monitors", a, cams).code, "monitor accepted");
        long before = f.events.latest();
        f.cards.tick();
        f.now += 5000;
        f.cards.tick();
        eq(1, f.cards.detail("cams").get("stream_index"), "monitor advanced");
        check(!get.apply(a, "/v1/events?after=" + before).body.contains("video.retired"), "rotation keeps every source's token");
        eq(200, f.settingsRequest("POST", "/v1/monitors", a, Json.parse(Json.stringify(cams))).code, "same monitor posted again");
        check(!get.apply(a, "/v1/events?after=" + before).body.contains("video.retired"), "replacing a monitor keeps the tokens both share");
        eq(2, ((Map<?,?>) ok(get.apply(a, "/v1/webrtc")).get("tokens")).size(), "both monitor tokens live");
        check(f.cards.delete("cams"), "monitor cleared");
        String retired = get.apply(a, "/v1/events?after=" + before).body;
        check(retired.contains(one) && retired.contains(two), "ending the monitor retires all its tokens");

        // A request the TV refuses or skips never leaves a token behind.
        String refused = "refusedtokenrefusedtok1", skipped = "skippedtokenskippedtok1";
        before = f.events.latest();
        eq(400, f.settingsRequest("POST", "/v1/cards", a, Json.fields("id","bad","category","Bad!","title","Cam",
                "video",Json.fields("webrtc",Json.fields("token",refused)))).code, "invalid card refused");
        f.screen = false; f.cards.screen(false);
        Map<String,Object> late = ok(f.settingsRequest("POST", "/v1/cards", a, Json.fields("id","late","title","Cam",
                "video",Json.fields("webrtc",Json.fields("token",skipped)))));
        f.screen = true; f.cards.screen(true);
        eq("skipped", late.get("state"), "a nonsticky camera card skips with the screen off");
        retired = get.apply(a, "/v1/events?after=" + before).body;
        check(retired.contains(refused) && retired.contains(skipped), "refused and skipped requests retire their tokens");
        check(key.apply(refused) == null && key.apply(skipped) == null, "and the TV forgets them");

        // A spoken card's reservation and a queued announcement keep their tokens until they end.
        Object client = new Object();
        String spoken = "spokentokenspokentoken1";
        Map<String,Object> doc = Json.fields("id","spoken","title","Cam","video",Json.fields("webrtc",Json.fields("token",spoken)));
        WebRtcSessions.Claim request = WebRtcSessions.claim(doc, client);
        CardSpec reserved = new CardSpec(doc, f.settings);
        long generation = f.cards.reserve(reserved);
        f.cards.settle(request);
        check(key.apply(spoken) != null, "a reservation keeps its token after the request");
        f.cards.release("spoken", generation);
        check(key.apply(spoken) == null, "releasing the reservation retires it");
        String queued = "queuedtokenqueuedtoken1";
        request = WebRtcSessions.claim(Json.fields("card", Json.fields("video", Json.fields("webrtc", Json.fields("token", queued)))), client);
        WebRtcSessions.Claim job = request.hold();
        f.cards.settle(request);
        check(key.apply(queued) != null, "a queued announcement holds its card's token");
        f.cards.settle(job);
        f.cards.settle(job);
        check(key.apply(queued) == null, "the job's end retires it, once");

        check(WebRtcSessions.sameOrigin("https://whep.invalid:8443/s/1", "https://whep.invalid:8443/api/whep?src=a"), "same origin");
        check(WebRtcSessions.sameOrigin("http://whep.invalid/s/1", "http://WHEP.invalid:80/w"), "default port and host case");
        check(!WebRtcSessions.sameOrigin("https://other.invalid/s/1", "https://whep.invalid/w"), "another host");
        check(!WebRtcSessions.sameOrigin("http://whep.invalid/s/1", "https://whep.invalid/w"), "another scheme");
        check(!WebRtcSessions.sameOrigin("https://whep.invalid:9/s/1", "https://whep.invalid/w"), "another port");
        check(!WebRtcSessions.sameOrigin("javascript:alert(1)", "https://whep.invalid/w"), "not http");
        check(!WebRtcSessions.sameOrigin(null, "https://whep.invalid/w"), "missing");

        // MQTT is not a paired client: it can name neither a token nor the TV's internal key for one.
        eq(200, f.settingsRequest("POST", "/v1/cards", a, Json.fields("id", "held", "title", "Cam",
                "video", Json.fields("webrtc", Json.fields("token", token)))).code, "HTTP card holds the token");
        for (String named : List.of(token, "1~" + token, "2~" + token))
            failure(() -> MqttTopics.run("card", bytes(Json.stringify(Json.fields("title", "mqtt", "announce", false,
                    "video", Json.fields("webrtc", Json.fields("token", named))))), f, f.settings, f.cards, f.chips,
                    f.requestIds), 400, "bad video");
        failure(() -> MqttTopics.run("announce", bytes(Json.stringify(Json.fields("text", "hi", "card",
                Json.fields("video", Json.fields("webrtc", Json.fields("token", "1~" + token)))))), f, f.settings,
                f.cards, f.chips, f.requestIds), 400, "bad card");
        check(f.cards.delete("held"), "held card cleared");

        // A client with no keys left is forgotten; returning, it gets a fresh prefix, never a reused one.
        Object first = new Object(), second = new Object();
        java.util.function.BiFunction<Object, String, String> keyFor = (holder, value) -> {
            Map<String, Object> asked = Json.fields("video", Json.fields("webrtc", Json.fields("token", value)));
            WebRtcSessions.Claim claim = WebRtcSessions.claim(asked, holder);
            claim.release();
            @SuppressWarnings("unchecked") Map<String, Object> video = (Map<String, Object>) asked.get("video");
            @SuppressWarnings("unchecked") Map<String, Object> webrtc = (Map<String, Object>) video.get("webrtc");
            return (String) webrtc.get("token");
        };
        String once = keyFor.apply(first, "prefixtokenprefixtoken1");
        java.util.Set<String> others = new java.util.HashSet<>(WebRtcSessions.keys());
        others.remove(once);
        eq(List.of("prefixtokenprefixtoken1"), WebRtcSessions.retire(others).get(first), "unheld key retired to its owner");
        String again = keyFor.apply(first, "prefixtokenprefixtoken1");
        String other = keyFor.apply(second, "prefixtokenprefixtoken1");
        String prefixOnce = once.split("~")[0], prefixAgain = again.split("~")[0], prefixOther = other.split("~")[0];
        check(!prefixOnce.equals(prefixAgain) && !prefixOther.equals(prefixOnce) && !prefixOther.equals(prefixAgain),
                "a forgotten client returns with a new prefix and no prefix is reused");
        others = new java.util.HashSet<>(WebRtcSessions.keys());
        others.remove(again);
        others.remove(other);
        WebRtcSessions.retire(others);

        // A client whose keys retired while its player was open is forgotten when the player closes.
        Object lingering = new Object();
        String lateKey = keyFor.apply(lingering, "latetokenlatetokenlate1");
        WebRtcSessions.Session open = WebRtcSessions.register(lateKey, s -> {});
        others = new java.util.HashSet<>(WebRtcSessions.keys());
        others.remove(lateKey);
        WebRtcSessions.retire(others);
        String still = keyFor.apply(lingering, "latetokenlatetokenlate2");
        eq(lateKey.split("~")[0], still.split("~")[0], "a client with an open player keeps its prefix");
        others = new java.util.HashSet<>(WebRtcSessions.keys());
        others.remove(still);
        WebRtcSessions.retire(others);
        WebRtcSessions.remove(open);
        check(!keyFor.apply(lingering, "latetokenlatetokenlate3").split("~")[0].equals(lateKey.split("~")[0]),
                "closing its last player forgets the client");

        // Screen wake admits waiting cards as one step: the card that replaces another keeps its token.
        f.screen = false;
        f.cards.tick();
        for (String[] waiting : new String[][]{{"wake1", "waketokenwaketokenwake1"}, {"wake2", "waketokenwaketokenwake2"}})
            eq(200, f.settingsRequest("POST", "/v1/cards", a, Json.fields("id", waiting[0], "title", "Cam",
                    "style", Json.fields("duration", 0, "stacking", "replace"),
                    "video", Json.fields("webrtc", Json.fields("token", waiting[1])))).code, "a camera card waits for the screen");
        long beforeWake = f.events.latest();
        f.screen = true;
        f.cards.tick();
        String shown = "showing".equals(f.cards.detail("wake2").get("state")) ? "waketokenwaketokenwake2" : "waketokenwaketokenwake1";
        check("showing".equals(f.cards.detail("wake1").get("state")) != "showing".equals(f.cards.detail("wake2").get("state")),
                "one of the two cards shows after wake");
        check(((Map<?, ?>) ok(get.apply(a, "/v1/webrtc")).get("tokens")).containsKey(shown), "the shown card keeps its token");
        check(!get.apply(a, "/v1/events?after=" + beforeWake).body.contains(shown), "and it is not retired");
        f.cards.delete("wake1");
        f.cards.delete("wake2");

        // A new receiver run starts with an empty registry.
        WebRtcSessions.reset();
        eq(Json.fields(), ok(get.apply(a, "/v1/webrtc")).get("tokens"), "reset forgets every key");
        eq(f.events.stream, ok(get.apply(a, "/v1/webrtc")).get("stream"), "the list names its receiver run");

        // A request from the previous run settling late cannot retire the new run's camera tokens.
        CardBoard oldBoard = f.cards;
        WebRtcSessions.Claim oldClaim = WebRtcSessions.claim(Json.fields("video", Json.fields("webrtc",
                Json.fields("token", "oldrunoldrunoldrunoldr1"))), new Object());
        f.restart();
        String b2 = f.issue("b2");
        eq(200, f.settingsRequest("POST", "/v1/cards", b2, Json.fields("id", "newrun", "title", "Cam",
                "style", Json.fields("duration", 0), "video", Json.fields("webrtc",
                Json.fields("token", "newrunnewrunnewrunnew1")))).code, "a card in the new run");
        oldBoard.settle(oldClaim);
        oldBoard.delete("wake1");
        check(((Map<?, ?>) ok(get.apply(b2, "/v1/webrtc")).get("tokens")).containsKey("newrunnewrunnewrunnew1"),
                "the old board retires nothing of the new run");
        f.cards.delete("newrun");
    }

    static void eventOwners() {
        EventLog log = new EventLog(() -> 0, new java.security.SecureRandom());
        Object alice = new Object(), bob = new Object();
        log.add("screen", Json.fields("on", true));
        log.add("video.offer", Json.fields("token", "t"), alice);
        eq(2, ((List<?>) log.await(0, 0, alice).get("events")).size(), "owner sees shared and own events");
        eq(1, ((List<?>) log.await(0, 0, bob).get("events")).size(), "another client sees shared events only");
        eq(1, ((List<?>) log.await(0, 0).get("events")).size(), "MQTT and Setup see shared events only");
        eq(2L, log.await(0, 0, bob).get("seq"), "the cursor still advances past hidden events");
    }

    static void buttonFields() {
        Fake f = new Fake();
        List<Object> buttons = new ArrayList<>();
        for (String action : List.of("event","expand","dismiss"))
            buttons.add(Json.fields("id",action,"label","a".repeat(24),"action",action));
        f.post("a","buttons",buttons);
        for (int n = 4; n <= 6; n++) {
            buttons.add(Json.fields("id", "button_" + n, "label", "Test " + n));
            f.post("a", "buttons", buttons);
        }
        buttons.add(Json.fields("id", "seven", "label", "Seven"));
        failure(() -> f.post("a","buttons",buttons),400,"bad buttons");
        for (Map<String,Object> b : List.of(Json.fields("label","x"),Json.fields("id","x","label","x".repeat(25)),
                Json.fields("id","x","label","x","action","open")))
            failure(() -> f.post("a","buttons",List.of(b)),400,"bad buttons");
    }

    static String keepPress(Fake f, CardSpec card) {
        long cursor = f.events.latest();
        check(f.cards.press(card, 0), "accepted press");
        Object event = f.since(cursor).get(0);
        String receipt = (String) ((Map<?, ?>) event).get("receipt");
        check(receipt != null && receipt.matches("h_[0-9a-f]{32}"), "opaque press receipt");
        return receipt;
    }

    static void sharedReplies() throws IOException {
        String route = "buttons/reply", session = "r_" + "a".repeat(32), again = "r_" + "b".repeat(32);
        String video = "rtsp://fixture.invalid/front";
        List<Map<String,Object>> actions = List.of(Json.fields("id","reply_1","label","Later","keep",true),
                Json.fields("id","dismiss","label","Dismiss","action","dismiss"));
        Map<String,Object> doc = Json.fields("id","visit","video",Json.fields("url",video),"buttons",actions,
                "reply_session",session,"style",Json.fields("duration",0));
        Map<String,Object> wall = Json.fields("id","visit","mode","wall","streams",List.of(video,video),
                "buttons",actions,"reply_session",session);
        Fake f = new Fake();
        eq(true, ok(f.route("GET","status",Json.fields())).get("shared_replies_v1"), "advertised");
        eq(401, f.request("POST","/v1/" + route, "", "{}").code, "paired feedback only");
        eq(405, f.route("GET",route,Json.fields()).code, "post feedback");
        eq(400, f.route("POST",route,Json.fields("id","visit")).code, "invalid update");
        eq(400, f.route("POST","cards",Json.fields("title","plain","reply_session",session)).code, "camera only");
        eq(400, f.route("POST","cards",Json.fields("video",Json.fields("url",video),"reply_session",session)).code,
                "explicit ID");
        Fake free = new Fake();
        Entitlements tier = Entitlements.memory(false);
        free.settings.setEntitlements(tier);
        free.api = new Api(free, free.auth, free.events, free.settings, (r,p) -> {},
                "free", "fixture", "0.8.0", free.cards, free.chips, free.images, free.requestIds, tier);
        eq(402, free.route("POST","cards",doc).code, "paid on TV");
        eq(402, free.route("POST","monitors",wall).code, "wall also paid");
        eq(402, free.route("POST",route,Json.fields()).code, "paid feedback");
        ok(f.route("POST","cards",doc));
        CardSpec card = f.cards.focusOwner();
        long before = f.events.latest();
        String receipt = keepPress(f,card);
        eq(session, ((Map<?,?>) f.since(before).get(0)).get("reply_session"), "exact delivery");
        check(!Json.stringify(f.cards.rows()).contains(session), "no session in state");
        check(f.cards.focusOwner() == null && !f.cards.press(card,0), "release focus on press");
        check(!f.cards.confirmButton(receipt), "generic feedback cannot claim");
        Map<String,Object> update = Json.fields("id","visit","reply_session",session,"phase","confirmed","receipt",receipt);
        eq(false, ok(f.route("POST",route,update)).get("applied"), "no early success");
        update.put("phase","claim");
        update.put("receipt","h_" + "0".repeat(32));
        eq(false, ok(f.route("POST",route,update)).get("applied"), "wrong receipt");
        update.put("receipt",receipt);
        eq(true, ok(f.route("POST",route,update)).get("applied"), "one live claim");
        eq(false, ok(f.route("POST",route,update)).get("applied"), "duplicate claim");
        eq(SharedReply.Phase.REPLYING, f.cards.replyLabel(card).phase, "local pending label");
        update.put("phase","confirmed");
        eq(true, ok(f.route("POST",route,update)).get("applied"), "local confirmation");
        eq(SharedReply.Phase.HANDLED, f.cards.replyLabel(card).phase, "action handled");
        eq(false, ok(f.route("POST",route,update)).get("applied"), "no duplicate success");
        f.now += 3500;
        f.cards.tick();
        check(f.cards.showing().isEmpty(), "close result");
        ok(f.route("POST","monitors",wall));
        CardSpec page = f.cards.focusOwner();
        String lost = keepPress(f,page);
        Map<String,Object> peer = Json.fields("id","visit","reply_session",session,"phase","pending","room","Den\nBad");
        eq(400, f.route("POST",route,peer).code, "single line");
        peer.put("room","Den");
        eq(true, ok(f.route("POST",route,peer)).get("applied"), "concurrent press loses");
        eq(SharedReply.Phase.PEER_REPLYING, f.cards.replyLabel(page).phase, "progress in other room");
        eq("Den", f.cards.replyLabel(page).room, "peer room preserved");
        update.put("receipt",lost);
        update.put("phase","claim");
        eq(false, ok(f.route("POST",route,update)).get("applied"), "cannot take over");
        peer.put("phase","confirmed");
        eq(true, ok(f.route("POST",route,peer)).get("applied"), "peer confirmation");
        eq(SharedReply.Phase.PEER_ANSWERED, f.cards.replyLabel(page).phase, "peer label");
        eq("Den", f.cards.replyLabel(page).room, "peer room preserved");
        doc.put("reply_session",again);
        ok(f.route("POST","cards",doc));
        eq(false, ok(f.route("POST",route,peer)).get("applied"), "do not clear next visit");
        card = f.cards.focusOwner();
        update.put("reply_session",again);
        update.put("receipt",keepPress(f,card));
        f.now += 15000;
        eq(false, ok(f.route("POST",route,update)).get("applied"), "timeout");
        eq(SharedReply.Phase.UNCONFIRMED, f.cards.replyLabel(card).phase, "no false success");
        f.now += 3500;
        f.cards.tick();
        check(f.cards.showing().isEmpty(),"close timeout");
        ok(f.route("POST","cards",doc));
        update.put("receipt",keepPress(f,f.cards.focusOwner()));
        f.cards.screen(false);
        f.cards.screen(true);
        eq(false, ok(f.route("POST",route,update)).get("applied"), "wake invalidates press");
        f.cards.delete("visit");
        eq(false, ok(f.route("POST",route,update)).get("applied"), "closed");
        ok(f.route("POST","cards",doc));
        f.now += 90000;
        f.cards.tick();
        check(f.cards.showing().isEmpty(), "bounded unanswered visit");
    }

    static void buttonConfirmations() throws IOException {
        Fake f = new Fake();
        List<Map<String, Object>> icons = List.of(Json.fields("id", "light", "icon", "mdi:lightbulb", "keep", true),
                Json.fields("id", "dismiss", "action", "dismiss", "icon", "mdi:close"));
        for (String corner : List.of("top_end", "bottom_end", "bottom_start")) {
            check(ButtonGrid.compactIcons("floating", corner, icons), "floating icons");
            check(ButtonGrid.compactIcons("on_focus", corner, icons), "focus-only icons");
            check(!ButtonGrid.compactIcons("always", corner, icons), "existing bar");
        }
        eq("mdi:fullscreen-exit", ButtonGrid.icon("mdi:fullscreen", "expand", true), "exit fullscreen");
        check(CardSpec.buttonIcon("mdi:fullscreen-exit"), "matching font glyph");
        eq("mdi:fullscreen", ButtonGrid.icon("mdi:fullscreen", "event", true), "event icon preserved");
        eq("mdi:fullscreen", ButtonGrid.icon("mdi:fullscreen", "expand", false), "restore fullscreen");
        eq("mdi:camera", ButtonGrid.icon("mdi:camera", "expand", true), "custom icon preserved");
        check(!ButtonGrid.compactIcons("floating", "bar", icons), "explicit bar");
        check(!ButtonGrid.compactIcons("floating", "top_end", List.of(icons.get(0),
                Json.fields("icon", "mdi:close", "label", "Close"))), "mixed labels retain bar");
        String path = "buttons/confirm";
        eq(401, f.request("POST", "/v1/" + path, "", "{}").code, "paired clients only");
        eq(405, f.route("GET", path, Json.fields()).code, "only POST");
        eq(400, f.route("POST", path, Json.fields("receipt", "no")).code, "receipt shape");
        String url = "rtsp://fixture.invalid/test";
        Map<String, Object> doc = Json.fields("id", "porch", "video", Json.fields("url", url),
                "style", Json.fields("duration", 0, "camera_buttons", "floating"), "buttons", icons);
        eq(200, f.route("POST", "cards", doc).code, "floating controls on Free");
        CardSpec card = f.cards.focusOwner();
        String first = keepPress(f, card), second = keepPress(f, card);
        check(!first.equals(second), "same button, different press");
        check(!f.cards.confirmButton(first), "superseded");
        eq(400, f.route("POST", path, Json.fields("receipt", second, "id", "porch")).code, "no other fields");
        long cursor = f.events.latest();
        f.now += 14999;
        eq(true, ok(f.route("POST", path, Json.fields("receipt", second))).get("applied"), "confirmed");
        eq(false, ok(f.route("POST", path, Json.fields("receipt", second))).get("applied"), "once");
        eq(1, f.paintedConfirmations, "one mark");
        eq(cursor, f.events.latest(), "feedback cannot trigger another event");
        check(f.cards.currentConfirmation(card, second), "pending visible callback");
        String late = keepPress(f, card);
        check(!f.cards.currentConfirmation(card, second), "prior callback invalidated");
        f.now += 15000;
        check(!f.cards.confirmButton(late), "expired");
        String sleep = keepPress(f, card);
        f.cards.screen(false);
        f.cards.screen(true);
        check(!f.cards.confirmButton(sleep), "screen cycle");
        String previous = keepPress(f, f.cards.focusOwner());
        f.cards.post(new CardSpec(doc, f.settings));
        check(!f.cards.confirmButton(previous), "replacement");
        String cleared = keepPress(f, f.cards.focusOwner());
        f.cards.clear(Json.fields("all", true));
        check(!f.cards.confirmButton(cleared), "removal");
        f.cards.postMonitor(new MonitorSpec(Json.fields("streams", List.of(url, url), "buttons", icons), f.settings));
        CardSpec feed = f.cards.focusOwner();
        String old = keepPress(f, feed);
        f.cards.monitorDirection(feed, KeyPolicy.RIGHT);
        check(!f.cards.confirmButton(old), "feed changed");
    }

    static void buttonIcons() {
        Fake f = new Fake();
        f.post("icons", "buttons", List.of(Json.fields("id", "grid", "icon", "mdi:view-grid"),
                Json.fields("id", "both", "icon", "emoji:🔁", "label", "Cycle"),
                Json.fields("id", "stay", "label", "Mark", "keep", true)));
        for (Map<String,Object> b : List.of(Json.fields("id", "bare"), Json.fields("id", "x", "icon", "mdi:no-such-icon-x"),
                Json.fields("id", "x", "icon", "camera"), Json.fields("id", "x", "label", "x", "keep", true, "action", "dismiss"),
                Json.fields("id", "x", "label", "x", "keep", "yes"), Json.fields("id", "x", "label", "x", "extra", 1)))
            failure(() -> f.post("bad", "buttons", List.of(b)), 400, "bad buttons");
        f.cards.clear(Json.fields("all", true));
        CardSpec kept = new CardSpec(Json.fields("id", "kept", "title", "t", "style", Json.fields("stacking", "stack"),
                "buttons", List.of(Json.fields("id", "stay", "label", "Mark", "keep", true))), f.settings);
        long beforeOffer = f.events.latest();
        Map<String,Object> offer = f.cards.post(kept);
        eq(beforeOffer, offer.get("event_seq"), "button receipt marks the event cursor at admission");
        eq(kept, f.cards.focusOwner(), "the kept-button card has focus");
        long cursor = f.events.latest();
        check(f.cards.press(kept, 0), "kept event is acknowledged");
        check(!f.cards.press(kept, 1), "bad button cannot appear pressed");
        check(f.cards.owns(kept), "a kept event button leaves the card up");
        check(f.since(cursor).toString().contains("card.button"), "and reports the press");
        eq(f.events.latest(), f.cards.post(kept).get("event_seq"), "replacement excludes presses from the old offer");
    }

    static void cardCorners() {
        Settings settings = new Fake().settings;
        CardSpec plain = new CardSpec(Json.fields("title", "Ready", "look", "pill"), settings);
        CardSpec still = new CardSpec(Json.fields("image", Json.fields("url", "https://fixture.invalid/p.jpg")), settings);
        CardSpec camera = new CardSpec(Json.fields("video", Json.fields("url", "rtsp://fixture.invalid/live")), settings);
        CardSpec web = new CardSpec(Json.fields("web", Json.fields("url", "https://fixture.invalid/view")), settings);
        CardSpec metrics = new CardSpec(Json.fields("metrics", List.of(Json.fields("label", "Lights", "value", "Off"))), settings);
        eq("pill", SurfaceStyle.cardCorner("pill", plain.requiresCardLayout()), "plain Pill keeps capsule");
        for (CardSpec card : List.of(still, camera, plain.asWall(List.of(camera, still), "Cameras"), web, metrics)) {
            eq("large", SurfaceStyle.cardCorner("pill", card.requiresCardLayout()), "media and metrics clear the corners");
            eq("none", SurfaceStyle.cardCorner("none", card.requiresCardLayout()), "square corners preserved");
        }
        pass("Pill preserves text and protects images, video, walls, web and metric cards without buttons");
        List<Map<String, Object>> choices = new ArrayList<>();
        for (int n = 1; n <= 6; n++) {
            choices.add(Json.fields("id", "action_" + n, "label", "Choice " + n));
            for (Map<String, Object> doc : List.of(Json.fields("title", "Pick", "buttons", choices),
                    Json.fields("video", camera.video, "buttons", choices))) {
                CardSpec card = new CardSpec(doc, settings);
                eq("large", SurfaceStyle.cardCorner("pill", card.requiresCardLayout()), "Pill buttons " + n);
                eq("none", SurfaceStyle.cardCorner("none", card.requiresCardLayout()), "square buttons " + n);
            }
        }
        pass("Pill keeps camera headers and action buttons inside the frame");
    }

    static void buttonGrid() {
        for (boolean rtl : new boolean[]{false, true}) {
            int forward = rtl ? KeyPolicy.LEFT : KeyPolicy.RIGHT;
            int back = rtl ? KeyPolicy.RIGHT : KeyPolicy.LEFT;
            for (int n=1; n<=6; n++) {
                int cols = n == 4 ? 2 : Math.min(n, 3);
                for (int i=0; i<n; i++) {
                    int first = i<cols ? 0 : cols, last = (i<cols ? cols : n) - 1;
                    eq(i == first ? -1 : i-1, ButtonGrid.next(n,i,back,rtl), "start edge");
                    eq(i == last ? -1 : i+1, ButtonGrid.next(n,i,forward,rtl), "end edge");
                    eq(first, ButtonGrid.edge(n,i,forward,rtl), "re-enter from start");
                    eq(last, ButtonGrid.edge(n,i,back,rtl), "re-enter from end");
                    eq(-1, ButtonGrid.next(n,i,i<cols ? KeyPolicy.UP : KeyPolicy.DOWN,rtl), "exit row");
                    if (n <= 3) eq(-1, ButtonGrid.next(n,i,KeyPolicy.DOWN,rtl), "one row");
                    else {
                        int to = ButtonGrid.next(n,i,i<cols ? KeyPolicy.DOWN : KeyPolicy.UP,rtl);
                        check(to>=0 && to<n && (to<cols)!=(i<cols), "moves to other row");
                        if (n!=5) eq(i%cols, to%cols, "same column");
                    }
                }
            }
            eq(2, ButtonGrid.next(5,4,KeyPolicy.UP,rtl), "last button reaches third column");
        }
        Fake f = new Fake();
        String url = "rtsp://fixture.invalid/front";
        List<Object> custom = List.of(Json.fields("id","porch","label","Light"),
                Json.fields("id","close","label","Close","action","dismiss"));
        Map<String,Object> camera = Json.fields("url",url,"buttons",custom,"crop",Json.fields("x",0,"zoom",175));
        MonitorSpec monitor = new MonitorSpec(Json.fields("streams",List.of(camera,url)), f.settings);
        eq(175,CameraCrop.of(monitor.streams.get(0)).zoom,"per-feed zoom survives validation");
        eq(null,CameraCrop.of(monitor.streams.get(1)),"no framing leaks to other cameras");
        eq("porch",monitor.streams.get(0).buttons.get(0).get("id"),"custom buttons on feed one");
        eq("expand",monitor.streams.get(1).buttons.get(0).get("id"),"other feeds keep default controls");
        failure(() -> new MonitorSpec(Json.fields("mode","wall","streams",List.of(camera,url)),f.settings),400,"bad streams");
        f.cards.postMonitor(monitor);
        CardSpec old = f.cards.focusOwner();
        f.cards.monitorDirection(old, KeyPolicy.RIGHT);
        check(!f.cards.press(old,0), "key release cannot activate a replaced camera");
    }

    static void monitorButtons() {
        Fake f = new Fake();
        String url = "rtsp://fixture.invalid/synthetic";
        List<Object> custom = List.of(Json.fields("id", "expand", "label", "Expand", "action", "expand"),
                Json.fields("id", "dismiss", "label", "Dismiss", "action", "dismiss"),
                Json.fields("id", "cycle_mode", "icon", "mdi:view-grid"));
        for (List<Object> bad : List.of(List.<Object>of(Json.fields("id", "c", "icon", "mdi:view-grid")),
                List.<Object>of(Json.fields("id", "d1", "label", "A", "action", "dismiss"), Json.fields("id", "d2", "label", "B", "action", "dismiss"))))
            failure(() -> new MonitorSpec(Json.fields("streams", List.of(url, url), "buttons", bad), f.settings), 400, "bad monitor");
        f.cards.postMonitor(new MonitorSpec(Json.fields("id", "cams", "mode", "wall", "max", 2,
                "streams", List.of(url, url, url), "buttons", custom), f.settings));
        CardSpec wall = f.cards.focusOwner();
        eq("cams", wall.id, "monitor focused");
        eq(3, wall.buttons.size(), "caller buttons");
        long cursor = f.events.latest();
        f.cards.press(wall, 2);
        String pressed = f.since(cursor).toString();
        check(pressed.contains("button=cycle_mode") && pressed.contains("mode=wall") && pressed.contains("stream_index=0"),
                "the press names the monitor's mode and page: " + pressed);
        check(f.cards.owns(wall), "a cycle press leaves the monitor up");
        f.cards.press(wall, 0); // expand
        f.cards.postMonitor(new MonitorSpec(Json.fields("id", "cams", "mode", "rotate",
                "streams", List.of(url, url, url), "buttons", custom), f.settings));
        CardSpec rotate = f.cards.focusOwner();
        eq("cams", rotate.id, "the re-posted monitor keeps focus");
        check(f.cards.showing().stream().anyMatch(e -> e.spec == rotate && e.expanded), "and stays expanded");

        Fake hud = new Fake();
        hud.cards.postMonitor(new MonitorSpec(Json.fields("id", "entry", "visibility", "hud",
                "streams", List.of(url, url), "buttons", custom), hud.settings));
        hud.cards.setHud(true);
        eq("visible", hud.cards.hudStatus().get("monitor_state"), "HUD monitor open");
        hud.cards.postMonitor(new MonitorSpec(Json.fields("id", "entry", "visibility", "hud", "mode", "wall",
                "streams", List.of(url, url), "buttons", custom), hud.settings));
        eq("visible", hud.cards.hudStatus().get("monitor_state"), "a re-posted open HUD monitor stays open");
        eq("entry", hud.cards.focusOwner().id, "and keeps focus");
    }

    static void cornersRetriesAndChipMotion() throws IOException {
        Fake f = new Fake();
        String url = "rtsp://fixture.invalid/synthetic";
        f.cards.postMonitor(new MonitorSpec(Json.fields("id", "cams", "streams", List.of(url)), f.settings));
        f.cards.post(new CardSpec(Json.fields("id", "battery", "title", "Low battery",
                "style", Json.fields("stacking", "stack")), f.settings));
        List<CardBoard.Entry> corner = f.cards.showing();
        corner.sort(CardBoard.STACK_ORDER);
        List<String> order = new ArrayList<>();
        for (CardBoard.Entry e : corner) order.add(e.spec.id);
        eq(List.of("cams", "battery"), order, "a later card stacks beyond the monitor instead of moving it");
        check(f.cards.showingMonitor(corner.get(0).spec) && !f.cards.showingMonitor(corner.get(1).spec),
                "only a showing monitor's feed retries");

        eq(List.of(5000L, 15000L, 30000L, 60000L, 60000L),
                List.of(StallWatch.retryMs(0), StallWatch.retryMs(1), StallWatch.retryMs(2), StallWatch.retryMs(3),
                        StallWatch.retryMs(9)), "retry waits 5 s, 15 s, 30 s, then every minute");

        check(CardMotion.chip("none", true, false) == null && CardMotion.chip("none", false, false) == null, "none");
        eq(List.of(0f, -.5f, 1f, 1f), floats(CardMotion.chip("slide_auto", true, false)), "top rows arrive from above");
        eq(List.of(0f, .5f, 1f, 1f), floats(CardMotion.chip("slide_auto", true, true)), "bottom rows from below");
        eq(List.of(-.5f, 0f, 1f, 1f), floats(CardMotion.chip("slide_left_fade", false, false)), "leave to the left");
        eq(List.of(0f, 0f, .8f, 0f), floats(CardMotion.chip("grow", true, false)), "grow without fade");
        eq(List.of(0f, 0f, 1.15f, 1f), floats(CardMotion.chip("grow", false, false)), "a leaving chip always fades");
        eq(List.of(0f, 0f, 1f, 1f), floats(CardMotion.chip(null, false, false)), "default leave fades");

        ok(f.route("PUT", "chips/moving", Json.fields("text", "Moving",
                "style", Json.fields("transition_in", "slide_left_fade", "transition_out", "shrink"))));
        eq("slide_left_fade", ((Map<?, ?>) f.chips.rows().get(0).get("style")).get("transition_in"), "chip transition kept");
        error(f.route("PUT", "chips/moving", Json.fields("text", "Moving", "style", Json.fields("transition_in", "spin"))),
                400, "bad chip");
    }

    static void fontNames() throws IOException {
        for (String ok : List.of("sans", "thin", "google:Rubik", "google:Rubik:500", "google:Plus Jakarta Sans:600", "system:sans-serif-medium"))
            eq(ok, FontNames.validate(ok, "font"), "valid font " + ok);
        for (Object bad : new Object[]{"comic", "google:", "google:Rubik:450", "google:Ru/bik", "system:Sans", "system:", 5}) {
            boolean refused = false;
            try { FontNames.validate(bad, "font"); } catch (Settings.Invalid expected) { refused = true; }
            check(refused, "font rejects " + bad);
        }
        eq("https://fonts.googleapis.com/css2?family=Plus%20Jakarta%20Sans:wght@600", FontNames.cssUrl("Plus Jakarta Sans", 600), "css url");
        eq("https://fonts.gstatic.com/s/rubik/v1/abc.ttf", FontNames.ttfUrl("@font-face {\n  src: url(https://fonts.gstatic.com/s/rubik/v1/abc.ttf) format('truetype');\n}"),
                "TrueType url from the CSS");
        eq(null, FontNames.ttfUrl("src: url(https://evil.invalid/x.ttf)"), "only Google's font host");
        check(FontNames.fontData(new byte[]{0, 1, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0}) && FontNames.fontData("OTTO........".getBytes(StandardCharsets.US_ASCII))
                && !FontNames.fontData("<html>.......".getBytes(StandardCharsets.US_ASCII)), "font file magic");
        eq("plus-jakarta-sans-600.ttf", FontNames.fileName("Plus Jakarta Sans", 600), "cache file name");
        eq(List.of("sans-serif", "sans-serif-medium", "serif"), FontNames.families("<familyset><family name=\"sans-serif\"><font>x</font></family>"
                + "<alias name=\"sans-serif-medium\" to=\"sans-serif\" weight=\"500\"/><family lang=\"und-Arab\"/><family name=\"serif\"/></familyset>"),
                "families and aliases from fonts.xml");
        eq(List.of(100, 400, 500, 700, 900, 400), List.of(FontNames.weightValue("thin"), FontNames.weightValue("normal"),
                FontNames.weightValue("medium"), FontNames.weightValue("bold"), FontNames.weightValue("black"), FontNames.weightValue(null)), "weights");
        Fake f = new Fake();
        f.settings.putLook("rubik", Json.fields("style", Json.fields("font", "google:Rubik", "font_weight", "medium")));
        eq("google:Rubik", f.settings.chipVisual("rubik").get("font"), "a look sets the font for its chips and cards");
        CardSpec card = new CardSpec(Json.fields("id", "f", "title", "Hi", "look", "rubik", "style", Json.fields("font_weight", "bold")), f.settings);
        eq(List.of("google:Rubik", "bold"), List.of(card.style.fields.get("font"), card.style.fields.get("font_weight")), "card font from its look, weight overridden");
        failure(() -> new CardSpec(Json.fields("id", "g", "title", "Hi", "style", Json.fields("font", "papyrus")), f.settings), 400, "bad style");
        ok(f.route("PUT", "chips/styled", Json.fields("text", "Font", "style", Json.fields("font", "system:serif", "font_weight", "light"))));
        eq("system:serif", ((Map<?, ?>) f.chips.rows().get(0).get("style")).get("font"), "chip font kept");
        f.settings.put(at("display.clock_font", "google:Rubik:500"));
        f.settings.put(at("display.clock_weight", "medium"));
        eq("google:Rubik:500", f.settings.display().get("clock_font"), "clock Google Font");
    }

    static List<Float> floats(float[] values) {
        List<Float> list = new ArrayList<>();
        for (float v : values) list.add(v);
        return list;
    }

    static CardSpec buttonCard(Fake f, String id, String action, Object... styleFields) {
        Map<String,Object> button = Json.fields("id","go","label","Go");
        if (action != null) button.put("action",action);
        Map<String,Object> style = Json.fields("stacking","stack");
        style.putAll(Json.fields(styleFields));
        CardSpec spec = new CardSpec(Json.fields("id",id,"title","test","style",style,"buttons",List.of(button)),f.settings);
        f.cards.post(spec);
        return spec;
    }

    /** Doorbell answer mode T01: focus_while_shown holds audio focus exactly while the card is on screen. */
    static void focusWhileShown() {
        Fake f = new Fake();
        java.util.function.BiFunction<String, Object[], CardSpec> card = (id, style) -> new CardSpec(Json.fields("id", id,
                "title", "Door", "style", Json.fields(style),
                "buttons", List.of(Json.fields("id", "x", "label", "Dismiss", "action", "dismiss"))), f.settings);
        CardSpec door = card.apply("door", new Object[]{"focus_while_shown", true, "audio_focus", "pause", "duration", 0});
        f.cards.post(door);
        eq(List.of(), f.cardFocus, "no hold before the card is on screen");
        f.cards.attached(door, f.now);
        f.cards.attached(door, f.now);
        eq(List.of("hold:door:pause"), f.cardFocus, "one hold on attach");
        f.cards.press(door, 0);
        eq(List.of("hold:door:pause", "release:door"), f.cardFocus, "dismiss releases");

        f.cardFocus.clear();
        CardSpec timed = card.apply("timed", new Object[]{"focus_while_shown", true, "audio_focus", "duck", "duration", 5});
        f.cards.post(timed);
        f.cards.attached(timed, f.now);
        f.now += 6000;
        f.cards.tick();
        eq(List.of("hold:timed:duck", "release:timed"), f.cardFocus, "expiry releases");

        f.cardFocus.clear();
        CardSpec cleared = card.apply("cleared", new Object[]{"focus_while_shown", true, "audio_focus", "pause", "duration", 0});
        f.cards.post(cleared);
        f.cards.attached(cleared, f.now);
        f.cards.clear(Json.fields("all", true));
        eq(List.of("hold:cleared:pause", "release:cleared"), f.cardFocus, "clear releases");

        f.cardFocus.clear();
        f.cards.post(door);
        f.cards.attached(door, f.now);
        CardSpec again = card.apply("door", new Object[]{"focus_while_shown", true, "audio_focus", "pause", "duration", 0});
        f.cards.post(again);
        f.cards.attached(again, f.now);
        eq(List.of("hold:door:pause"), f.cardFocus, "same-id replacement with the flag keeps one hold, no release");
        CardSpec plain = card.apply("door", new Object[]{"audio_focus", "pause", "duration", 0});
        f.cards.post(plain);
        f.cards.attached(plain, f.now);
        eq(List.of("hold:door:pause", "release:door"), f.cardFocus, "replacement without the flag releases");
        f.cards.clear(Json.fields("all", true));

        f.cardFocus.clear();
        CardSpec none = card.apply("none", new Object[]{"focus_while_shown", true, "audio_focus", "none", "duration", 0});
        f.cards.post(none);
        f.cards.attached(none, f.now);
        eq(List.of(), f.cardFocus, "audio_focus none holds nothing");
        f.cards.clear(Json.fields("all", true));

        // A card pushed off the screen by another (stacking replace, reason "replaced") releases too.
        f.cardFocus.clear();
        CardSpec first = card.apply("first", new Object[]{"focus_while_shown", true, "audio_focus", "pause", "duration", 0,
                "stacking", "replace"});
        f.cards.post(first);
        f.cards.attached(first, f.now);
        f.cards.post(card.apply("second", new Object[]{"stacking", "replace", "duration", 0}));
        eq(List.of("hold:first:pause", "release:first"), f.cardFocus, "a card replaced by another releases");
        f.cards.clear(Json.fields("all", true));

        // Screen off parks a sticky card as waiting: release; screen on and attach again: hold again.
        f.cardFocus.clear();
        f.cards.post(door);
        f.cards.attached(door, f.now);
        f.cards.screen(false);
        eq(List.of("hold:door:pause", "release:door"), f.cardFocus, "screen off releases");
        f.cards.screen(true);
        f.cards.attached(f.cards.showing().get(0).spec, f.now);
        eq(List.of("hold:door:pause", "release:door", "hold:door:pause"), f.cardFocus, "screen on holds again");
        f.cards.clear(Json.fields("all", true));

        failure(() -> new CardSpec(Json.fields("title", "Hi", "style", Json.fields("focus_while_shown", "yes")), f.settings),
                400, "bad style");
        eq(false, Style.defaults("info", "#2196F3", 8, "replace", "medium", "normal").fields.get("focus_while_shown"),
                "off by default");
        pass("focus_while_shown: holds audio focus while the card is on screen and releases it on dismiss, expiry, clear, "
                + "replacement without the flag, a card replacing it and screen off; same-id replacement keeps one hold");
    }

    static void buttonDefault() {
        eq("event",buttonCard(new Fake(),"a",null).buttons.get(0).get("action"),"default");
    }

    static void testMonitor() throws RuntimeException {
        Fake f = new Fake();
        buttonCard(f,"other","event");
        String url = "rtsp://fixture.invalid/secret";
        Fake timed = new Fake();
        MonitorSpec event = new MonitorSpec(Json.fields("id", "wall_test", "mode", "wall", "max", 2,
                "streams", List.of(url, url), "title", "Doorbell", "category", "doorbell",
                "style", Json.fields("duration", 20, "sound", "chime", "audio_focus", "pause",
                        "focus_while_shown", true)), timed.settings);
        timed.cards.postMonitor(event);
        timed.now += 15000;
        timed.cards.tick();
        timed.cards.postMonitor(event);
        timed.now += 5001;
        timed.cards.tick();
        eq(1, timed.cards.showing().size(), "wall was renewed");
        timed.now += 15000;
        timed.cards.tick();
        eq(0, timed.cards.showing().size(), "renewed wall expired without a clear request");
        pass("timed wall renews and expires locally");
        MonitorSpec playlist = new MonitorSpec(Json.fields("streams", List.of(url, Json.fields("url",url,"name","Second"))), f.settings);
        eq("on_demand",playlist.preload,"existing monitors open only selected source");
        check(!playlist.wantsWarm(0,1,1),"on demand does not warm");
        for (String preload : List.of("next","all")) {
            MonitorSpec m = new MonitorSpec(Json.fields("streams",List.of(url,url,url),"preload",preload),f.settings);
            check(!m.wantsWarm(0,1,0),"current source is never a standby");
            check(m.wantsWarm(0,-1,2),"previous wraps to end");
            eq(preload.equals("all"),m.wantsWarm(0,1,2),"all includes non-neighbor");
        }
        failure(()->new MonitorSpec(Json.fields("streams",url,"preload",true),f.settings),400,"bad monitor");
        MonitorSpec rotating = new MonitorSpec(Json.fields("streams",List.of(url,url),"mode","rotate"),f.settings);
        eq(15,rotating.interval,"rotate default interval");
        eq("next",rotating.preload,"rotate warms the next feed");
        MonitorSpec wall = new MonitorSpec(Json.fields("streams",List.of(url,url,url,url,url,url),"mode","wall","max",4),f.settings);
        eq(2,wall.streams.size(),"six feeds in pages of four");
        eq(4,wall.streams.get(0).wall.size(),"first page");
        eq(2,wall.streams.get(1).wall.size(),"second page");
        eq(null,wall.streams.get(0).video,"a page has no video of its own");
        eq("Cameras",wall.streams.get(0).title,"page title");
        eq("large",wall.streams.get(0).style.fields.get("size"),"wall default size");
        eq(0,wall.interval,"wall pages manually by default");
        MonitorSpec expanded = new MonitorSpec(Json.fields("streams",List.of(url,url),"mode","wall","start","expanded"),f.settings);
        eq("fullscreen",expanded.streams.get(0).style.fields.get("placement"),"start expanded");
        for (Map<String,Object> bad : List.of(Json.fields("mode","grid"), Json.fields("mode","rotate","interval",4),
                Json.fields("mode","rotate","interval",601), Json.fields("interval",10), Json.fields("mode","wall","max",10),
                Json.fields("mode","rotate","max",2), Json.fields("start","big"), Json.fields("mode","wall","preload","next"))) {
            Map<String,Object> request = new java.util.LinkedHashMap<>(bad);
            request.put("streams", List.of(url,url));
            failure(()->new MonitorSpec(request,f.settings),400,"bad monitor");
        }
        MonitorSpec parsed = new MonitorSpec(Json.parse("{\"mode\":\"wall\",\"max\":2,\"start\":\"expanded\",\"streams\":[\""
                + url + "\",\"" + url + "\",\"" + url + "\"]}"), f.settings);
        eq(2, parsed.max, "JSON max (a Double) accepted");
        eq(2, parsed.streams.size(), "three feeds in pages of two");
        eq(10, new MonitorSpec(Json.parse("{\"mode\":\"rotate\",\"interval\":10,\"streams\":[\"" + url + "\",\"" + url + "\"]}"),
                f.settings).interval, "JSON interval accepted");
        failure(()->new MonitorSpec(Json.parse("{\"mode\":\"wall\",\"max\":2.5,\"streams\":[\"" + url + "\"]}"),f.settings),400,"bad monitor");
        pass("monitor modes: rotate defaults, wall pages of max cells, start expanded, and bad monitor for invalid combinations");
        eq("slide",playlist.streams.get(0).style.fields.get("transition_stream"),"default camera motion");
        f.cards.delete("other"); // Back would give the remote back to a card below the camera.
        f.cards.postMonitor(playlist);
        CardSpec first = f.cards.focusOwner();
        check(first.sticky(), "monitor stays");
        failure(() -> new MonitorSpec(Json.fields("streams",List.of(url,"file:///bad")),f.settings),400,"bad video");
        eq(first, f.cards.focusOwner(),"invalid update preserved current monitor");
        check(f.cards.monitorDirection(first,KeyPolicy.RIGHT),"next camera");
        CardSpec second = f.cards.focusOwner();
        eq("Second",second.title,"second shown");
        check(!f.cards.owns(first),"previous callbacks stale");
        f.cards.monitorDirection(second,KeyPolicy.RIGHT);
        check(f.cards.focusOwner() != first,"loop creates a fresh playback generation");
        CardSpec current = f.cards.focusOwner();
        f.cards.press(current,0);
        f.cards.back(current,500);
        check(!f.cards.showing().stream().filter(e->e.spec==current).findFirst().get().expanded,"Back minimizes");
        f.cards.back(current,900);
        eq(null,f.cards.focusOwner(),"Back releases remote to program");
        Fake r = new Fake();
        r.cards.postMonitor(new MonitorSpec(Json.fields("id","rot","mode","rotate","interval",5,"streams",List.of(url,url,url)),r.settings));
        r.cards.tick();
        r.now += 4999; r.cards.tick();
        eq(0, r.cards.detail("rot").get("stream_index"), "not yet");
        r.now += 1; r.cards.tick();
        eq(1, r.cards.detail("rot").get("stream_index"), "first advance");
        r.now += 5000; r.cards.tick();
        eq(2, r.cards.detail("rot").get("stream_index"), "second advance");
        r.now += 5000; r.cards.tick();
        eq(0, r.cards.detail("rot").get("stream_index"), "wraps");
        pass("monitor rotation advances every interval and wraps");
        eq(current,f.cards.parkedMonitor(),"shortcut targets exactly the parked stream");
        f.cards.focusMonitor(null);
        eq(null,f.cards.parkedMonitor(),"focused monitor does not intercept the shortcut");
        eq(current,f.cards.focusOwner(),"Focus leaves stream intact");
        f.cards.postMonitor(new MonitorSpec(Json.fields("id","other-camera","streams",url),f.settings));
        f.cards.focusMonitor("monitor");
        f.cards.back(current,1400);
        f.cards.focusMonitor(null);
        eq(current,f.cards.focusOwner(),"ID-free focus restores the named monitor just parked");
        f.cards.back(current,1800);
        f.cards.focusMonitor("monitor", true);
        eq(current,f.cards.focusOwner(),"HUD hop focuses parked monitor");
        check(f.cards.showing().stream().anyMatch(e -> e.spec == current && e.controls), "HUD hop opens monitor controls immediately");
        // B3: HUD arrow-hop to an unexpanded parked monitor under default hud_on_card="pause" keeps HUD open across tick()
        f.cards.back(current,2200);
        f.settings.put(Json.fields("display", Json.fields("clock_enabled", true, "hud_on_card", "pause")));
        f.cards.setHud(true);
        check(f.cards.hudOpen(), "HUD opens with parked independent monitor on screen");
        f.cards.focusMonitor("monitor", true);
        f.now += 600; f.cards.tick();
        check(f.cards.hudOpen(), "HUD stays open after arrow-hop to unexpanded parked monitor");
        eq(current, f.cards.focusOwner(), "parked monitor stays focused while HUD stays open");
        // Enlarging the monitor hides the HUD. Back shrinks it and the HUD returns in the same frame; the next Back leaves both.
        f.cards.press(current, 0);
        f.now += 600; f.cards.tick();
        check(!f.cards.hudOpen(), "expanding monitor pauses HUD");
        f.cards.back(current, 2600);
        check(f.cards.hudOpen(), "Back shrinks the monitor and the HUD returns without waiting for tick");
        eq(current, f.cards.focusOwner(), "the monitor is still selected in the HUD");
        f.cards.back(current, 3000);
        check(!f.cards.hudOpen(), "the next Back closes the HUD");
        eq(null, f.cards.focusOwner(), "and leaves the monitor without the remote");
        f.settings.put(Json.fields("display", Json.fields("clock_enabled", false)));
        f.cards.delete("other-camera");
        check(!f.cards.detail("monitor").toString().contains("secret"),"safe details");
        f.cards.postMonitor(new MonitorSpec(Json.fields("streams",url),f.settings));
        eq(null,f.cards.focusOwner(),"updating a parked monitor leaves the remote with the program");
        f.cards.focusMonitor("monitor");
        CardSpec single = f.cards.focusOwner();
        f.cards.monitorDirection(single,KeyPolicy.LEFT);
        eq(single,f.cards.focusOwner(),"single feed does not restart");
        f.cards.press(single,1);
        failure(()->f.cards.focusMonitor("monitor"),404,"unknown monitor");
    }

    static void monitorSelect() {
        String url = "rtsp://fixture.invalid/synthetic";
        Fake f = new Fake();
        f.cards.postMonitor(new MonitorSpec(Json.fields("id", "door", "streams",
                List.of(url, Json.fields("url", url, "name", "Second"), Json.fields("url", url, "name", "Third"))), f.settings));
        CardSpec first = f.cards.focusOwner();
        Map<String, Object> answer = f.cards.selectMonitorFeed("door", 2);
        eq(2, answer.get("stream_index"), "select answers with the new feed");
        eq("door", answer.get("id"), "select keeps the monitor id");
        eq("Third", f.cards.focusOwner().title, "third feed shown");
        check(!f.cards.owns(first), "select gives the feed a fresh playback generation");
        CardSpec third = f.cards.focusOwner();
        eq(2, f.cards.selectMonitorFeed("door", 2).get("stream_index"), "same feed answers");
        eq(third, f.cards.focusOwner(), "selecting the current feed does not restart it");
        failure(() -> f.cards.selectMonitorFeed("door", 3), 400, "bad index");
        failure(() -> f.cards.selectMonitorFeed("door", -1), 400, "bad index");
        failure(() -> f.cards.selectMonitorFeed("nope", 0), 404, "unknown monitor");
        f.cards.monitorDirection(f.cards.focusOwner(), KeyPolicy.RIGHT);
        eq(0, f.cards.detail("door").get("stream_index"), "Right still wraps after a select");
        f.cards.monitorDirection(f.cards.focusOwner(), KeyPolicy.LEFT);
        eq(2, f.cards.detail("door").get("stream_index"), "Left still wraps after a select");
        buttonCard(f, "plain", "event");
        failure(() -> f.cards.selectMonitorFeed("plain", 0), 404, "unknown monitor");
        Fake w = new Fake();
        w.cards.postMonitor(new MonitorSpec(Json.fields("id", "wall", "mode", "wall", "max", 2,
                "streams", List.of(url, url, url)), w.settings));
        failure(() -> w.cards.selectMonitorFeed("wall", 1), 409, "wall monitor");
        Fake r = new Fake();
        r.cards.postMonitor(new MonitorSpec(Json.fields("id", "rot", "mode", "rotate", "interval", 5,
                "streams", List.of(url, url, url)), r.settings));
        r.cards.tick();
        r.now += 3000; r.cards.tick();
        r.cards.selectMonitorFeed("rot", 2);
        r.now += 3000; r.cards.tick();
        eq(2, r.cards.detail("rot").get("stream_index"), "select restarts the rotation timer");
        r.now += 2000; r.cards.tick();
        eq(0, r.cards.detail("rot").get("stream_index"), "rotation resumes from the selected feed");
        Fake h = new Fake();
        h.cards.postMonitor(new MonitorSpec(Json.fields("id", "hud", "visibility", "hud",
                "streams", List.of(url, Json.fields("url", url, "name", "Second"))), h.settings));
        eq("hidden", h.cards.hudStatus().get("monitor_state"), "HUD monitor starts hidden");
        eq(1, h.cards.selectMonitorFeed("hud", 1).get("stream_index"), "hidden monitor accepts select");
        eq("hidden", h.cards.hudStatus().get("monitor_state"), "select does not reveal a hidden monitor");
        eq(1, h.cards.detail("hud").get("stream_index"), "hidden monitor remembers the feed");
        Fake api = new Fake();
        api.cards.postMonitor(new MonitorSpec(Json.fields("id", "cams", "streams", List.of(url, url)), api.settings));
        try {
            eq(200, api.route("POST", "monitors/cams/select", Json.fields("index", 1)).code, "route selects with Pro");
            eq(1, api.cards.detail("cams").get("stream_index"), "route switched the feed");
            for (Map<String, Object> bad : List.of(Json.fields(), Json.fields("index", 1.5), Json.fields("index", "1"),
                    Json.fields("index", 1, "extra", true), Json.fields("index", 2)))
                eq(400, api.route("POST", "monitors/cams/select", bad).code, "bad select body " + bad);
            eq(404, api.route("POST", "monitors/none/select", Json.fields("index", 0)).code, "unknown monitor route");
            String path = "monitors/yard/motion", owner = "a".repeat(32), other = "b".repeat(32);
            Map<String, Object> open = Json.fields("owner", owner, "index", 1, "streams", List.of(url, url));
            Map<String, Object> close = Json.fields("owner", owner, "close", true);
            eq(404, api.route("POST", path, Json.fields("owner", owner, "index", 1)).code, "absent managed monitor");
            eq(409, api.route("POST", "monitors/cams/motion", open).code, "no manual replacement");
            eq(409, api.route("POST", "monitors/cams/motion", close).code, "no manual deletion");
            for (Map<String, Object> bad : List.of(Json.fields("owner", owner, "index", 1.5),
                    Json.fields("owner", "bad", "index", 0), Json.fields("owner", owner, "index", 2, "streams", List.of(url)),
                    Json.fields("owner", owner, "index", 1, "close", true), Json.fields("owner", owner, "index", 0, "title", "bad")))
                eq(400, api.route("POST", path, bad).code, "invalid motion request");
            eq(200, api.route("POST", path, open).code, "create only if absent");
            eq(1, api.cards.detail("yard").get("stream_index"), "first frame targets motion feed");
            eq("Camera 2", api.cards.focusOwner().title, "no flash of home feed");
            eq(409, api.route("POST", path, open).code, "late creation cannot replace");
            eq(409, api.route("POST", path, Json.fields("owner", other, "index", 0)).code, "no takeover");
            eq(409, api.route("POST", path, Json.fields("owner", other, "close", true)).code, "no foreign clear");
            String report = Json.stringify(api.cards.status().get("active_monitors"));
            check(report.contains("yard") && !report.contains(owner) && !report.contains(url), "local monitor status");
            eq(200, api.route("POST", path, Json.fields("owner", owner, "index", 0)).code, "return home");
            eq(0, api.cards.detail("yard").get("stream_index"), "returned home");
            eq(200, api.route("POST", path, close).code, "close owned monitor");
            eq(200, api.route("POST", path, close).code, "repeat close is harmless");
            eq(1, api.cards.detail("cams").get("stream_index"), "manual monitor retained");
            Map<String, Object> renewal = Json.fields("owner", owner, "hold_seconds", 100);
            eq(400, api.route("POST", path, Json.fields("owner", owner, "hold_seconds", 99)).code, "invalid timer");
            open.put("hold_seconds", 100);
            eq(200, api.route("POST", path, open).code, "timed motion");
            api.now += 60000;
            eq(200, api.route("POST", path, renewal).code, "positive heartbeat");
            api.now += 50000;
            eq(1, api.cards.detail("yard").get("stream_index"), "renewal leaves feed alone");
            api.now += 50001;
            eq(404, api.route("POST", path, Json.fields("owner", owner, "index", 0)).code, "offline timer expired");
            eq(false, ok(api.route("POST", path, renewal)).get("renewed"), "heartbeat never recreates");
            eq(1, api.cards.detail("cams").get("stream_index"), "independent monitor survives expiration");
            Fake defaults = new Fake();
            defaults.cards.postMonitor(new MonitorSpec(Json.fields("streams", List.of(url, url)), defaults.settings));
            failure(() -> defaults.cards.selectMonitorFeed("follow", 1), 404, "unknown monitor");
            eq(1, defaults.cards.selectMonitorFeed("monitor", 1).get("stream_index"), "default motion");
            eq(0, defaults.cards.selectMonitorFeed("monitor", 0).get("stream_index"), "default quiet");
            pass("managed motion: create on selected camera, conflicts, owner-only return and close, sanitized status");
        } catch (java.io.IOException e) {
            throw new AssertionError(e);
        }
        pass("monitor select: switches to an index, answers stream_index, no-op on the current feed, 400 out of range, "
                + "404 unknown, 409 wall, restarts rotation, works on a hidden HUD monitor, Left/Right still wrap");
    }

    static void buttonFocus() {
        testMonitor();
        monitorSelect();
        Fake hudFake = new Fake();
        String url = "rtsp://fixture.invalid/synthetic";
        eq("always", hudFake.settings.display().get("chip_visibility"), "existing chip policy");
        eq("always", hudFake.settings.display().get("hud_close_visibility"), "Close HUD hint shown by default");
        hudFake.settings.put(at("display.hud_close_visibility", "briefly"));
        eq("briefly", hudFake.settings.display().get("hud_close_visibility"), "Close HUD hint may fade");
        hudFake.settings.put(at("display.hud_close_visibility", "always"));
        failure(() -> hudFake.cards.setHud(true), 409, "HUD is empty");
        check(!hudFake.cards.showIndicator("with_cards", false), "queue cannot reveal indicators");
        check(hudFake.cards.showIndicator("with_cards", true), "attached card reveals indicators");
        hudFake.settings.put(at("display.max_visible", 1));
        MonitorSpec hud = new MonitorSpec(Json.fields("streams", List.of(url, url), "visibility", "hud"), hudFake.settings);
        hudFake.cards.postMonitor(hud);
        eq(0, hudFake.cards.showing().size(), "armed monitor consumes no slot");
        eq("hidden", hudFake.cards.hudStatus().get("monitor_state"), "armed");
        failure(() -> hudFake.cards.focusMonitor(null), 404, "unknown monitor");
        hudFake.card("id", "ordinary");
        failure(() -> hudFake.cards.focusMonitor("monitor"), 409, "monitor unavailable");
        eq(false, hudFake.cards.hudOpen(), "failed named focus leaves session closed");
        eq("waiting", hudFake.cards.setHud(true).get("monitor_state"), "no eviction");
        hudFake.cards.delete("ordinary");
        eq("visible", hudFake.cards.hudStatus().get("monitor_state"), "slot released");
        CardSpec firstHud = hudFake.cards.focusOwner();
        hudFake.cards.monitorDirection(firstHud, KeyPolicy.RIGHT);
        CardSpec secondHud = hudFake.cards.focusOwner();
        hudFake.cards.back(secondHud, 500);
        check(!hudFake.cards.owns(secondHud), "hide invalidates callbacks");
        eq("hidden", hudFake.cards.hudStatus().get("monitor_state"), "Back hides");
        hudFake.cards.focusMonitor("monitor");
        eq(secondHud.title, hudFake.cards.focusOwner().title, "reopen preserves feed");
        hudFake.screen = false;
        eq(false, hudFake.cards.hudStatus().get("open"), "sleep closes");
        hudFake.screen = true;
        eq("hidden", hudFake.cards.hudStatus().get("monitor_state"), "wake stays hidden");
        hudFake.cards.delete("monitor");
        eq("none", hudFake.cards.setHud(false).get("monitor_state"), "clear forgets");
        hudFake.cards.postMonitor(new MonitorSpec(Json.fields("streams", url, "visibility", "hud",
                "style", Json.fields("sticky_cap", 60)), hudFake.settings));
        failure(() -> hudFake.cards.postMonitor(new MonitorSpec(Json.fields("id", "different", "streams", url,
                "visibility", "hud"), hudFake.settings)), 409, "clear the current HUD monitor or reuse its ID");
        hudFake.now += 61000;
        eq("none", hudFake.cards.hudStatus().get("monitor_state"), "hidden monitor expires on time");
        hudFake.settings.put(at("display.clock_enabled", true));
        eq(true, hudFake.cards.setHud(true).get("open"), "clock-only HUD");
        check(hudFake.cards.showIndicator("on_demand", false), "manual status reveal");
        hudFake.cards.setHud(false);
        // HUD behavior when an interactive card arrives (pause / keep / close) and monitor protection from same-category replace.
        Fake hudCard = new Fake();
        hudCard.settings.put(at("display.clock_enabled", true));
        eq("pause", hudCard.settings.display().get("hud_on_card"), "hud_on_card defaults to pause");
        hudCard.cards.postMonitor(new MonitorSpec(Json.fields("id", "hud_cam", "category", "camera",
                "visibility", "hud", "streams", List.of(
                        Json.fields("url", url, "name", "Front"),
                        Json.fields("url", url, "name", "Back"))), hudCard.settings));
        hudCard.cards.setHud(true);
        eq("visible", hudCard.cards.hudStatus().get("monitor_state"), "HUD monitor visible");
        hudCard.cards.monitorDirection(hudCard.cards.focusOwner(), KeyPolicy.RIGHT);
        eq("Back", hudCard.cards.focusOwner().title, "switched HUD monitor to second feed");
        // Non-focusable same-category replace card must not evict or pause the HUD monitor, while queue still waits behind it.
        hudCard.post("cam_note", "category", "camera", "style", Json.fields("stacking", "replace"));
        eq(true, hudCard.cards.hudStatus().get("open"), "non-focusable camera card keeps HUD open");
        eq("visible", hudCard.cards.hudStatus().get("monitor_state"), "same-category replace does not evict monitor");
        hudCard.cards.delete("cam_note");
        hudCard.post("cam_q", "category", "camera", "style", Json.fields("stacking", "queue"));
        state(hudCard, "cam_q", "queued", null);
        hudCard.cards.delete("cam_q");
        // Expand HUD monitor, then deliver an interactive camera card in pause mode.
        hudCard.cards.press(hudCard.cards.focusOwner(), 0);
        check(hudCard.cards.showing().stream().filter(e -> "hud_cam".equals(e.spec.id)).findFirst().get().expanded, "expanded HUD monitor");
        CardSpec alertCam = new CardSpec(Json.fields("id", "door_cam", "category", "camera", "title", "Front",
                "style", Json.fields("stacking", "replace"),
                "buttons", List.of(Json.fields("id", "dismiss", "label", "Dismiss", "action", "dismiss"))), hudCard.settings);
        hudCard.cards.post(alertCam);
        eq(false, hudCard.cards.hudStatus().get("open"), "pause mode hides HUD during interactive card");
        eq(true, hudCard.cards.hudStatus().get("paused"), "pause mode reports paused");
        eq("hidden", hudCard.cards.hudStatus().get("monitor_state"), "pause mode hides HUD monitor");
        eq(alertCam, hudCard.cards.focusOwner(), "incoming card owns focus");
        hudCard.cards.back(alertCam, 2000);
        eq(true, hudCard.cards.hudStatus().get("open"), "pause mode restores HUD after card clears");
        eq(false, hudCard.cards.hudStatus().get("paused"), "pause flag cleared on restore");
        eq("visible", hudCard.cards.hudStatus().get("monitor_state"), "HUD monitor restored");
        eq("Back", hudCard.cards.focusOwner().title, "restored HUD monitor preserves feed");
        check(hudCard.cards.showing().stream().filter(e -> "hud_cam".equals(e.spec.id)).findFirst().get().expanded,
                "restored HUD monitor preserves expanded state");
        // Cancel pause via setHud(false) and via screen sleep.
        CardSpec alert2 = new CardSpec(Json.fields("id", "door_cam2", "category", "camera", "title", "Front",
                "style", Json.fields("stacking", "replace"),
                "buttons", List.of(Json.fields("id", "dismiss", "label", "Dismiss", "action", "dismiss"))), hudCard.settings);
        hudCard.cards.post(alert2);
        eq(true, hudCard.cards.hudStatus().get("paused"), "paused again");
        hudCard.cards.setHud(false);
        eq(false, hudCard.cards.hudStatus().get("paused"), "explicit close cancels pause");
        hudCard.cards.delete(alert2.id);
        eq(false, hudCard.cards.hudStatus().get("open"), "stays closed after cancelled pause");
        hudCard.cards.setHud(true);
        CardSpec alertSleep = new CardSpec(Json.fields("id", "door_sleep", "category", "camera", "title", "Front",
                "style", Json.fields("stacking", "replace"),
                "buttons", List.of(Json.fields("id", "dismiss", "label", "Dismiss", "action", "dismiss"))), hudCard.settings);
        hudCard.cards.post(alertSleep);
        eq(true, hudCard.cards.hudStatus().get("paused"), "paused before sleep");
        hudCard.cards.screen(false);
        eq(false, hudCard.cards.hudStatus().get("paused"), "sleep cancels paused HUD");
        hudCard.cards.screen(true);
        hudCard.cards.delete(alertSleep.id);
        eq(false, hudCard.cards.hudStatus().get("open"), "HUD stays closed after sleep cancelled pause");
        // Keep mode: HUD and monitor stay visible alongside the incoming card; Back dismisses card first.
        hudCard.settings.put(at("display.hud_on_card", "keep"));
        hudCard.cards.setHud(true);
        eq("visible", hudCard.cards.hudStatus().get("monitor_state"), "reopened for keep mode");
        CardSpec keepAlert = new CardSpec(Json.fields("id", "door_keep", "category", "camera", "title", "Front",
                "style", Json.fields("stacking", "replace"),
                "buttons", List.of(Json.fields("id", "dismiss", "label", "Dismiss", "action", "dismiss"))), hudCard.settings);
        hudCard.cards.post(keepAlert);
        eq(true, hudCard.cards.hudStatus().get("open"), "keep mode leaves HUD open");
        eq(false, hudCard.cards.hudStatus().get("paused"), "keep mode never pauses");
        eq("visible", hudCard.cards.hudStatus().get("monitor_state"), "keep mode keeps HUD monitor visible");
        eq(2, hudCard.cards.showing().size(), "both monitor and incoming card visible");
        eq(keepAlert, hudCard.cards.focusOwner(), "incoming card takes focus in keep mode");
        hudCard.cards.back(keepAlert, 3000);
        eq(true, hudCard.cards.hudStatus().get("open"), "Back dismissed incoming card without closing HUD");
        eq("hud_cam", hudCard.cards.focusOwner().id, "focus returned to HUD monitor");
        // Close mode: HUD closes permanently when an interactive card arrives.
        hudCard.settings.put(at("display.hud_on_card", "close"));
        CardSpec closeAlert = new CardSpec(Json.fields("id", "door_close", "category", "camera", "title", "Front",
                "style", Json.fields("stacking", "replace"),
                "buttons", List.of(Json.fields("id", "dismiss", "label", "Dismiss", "action", "dismiss"))), hudCard.settings);
        hudCard.cards.post(closeAlert);
        eq(false, hudCard.cards.hudStatus().get("open"), "close mode closes HUD");
        eq(false, hudCard.cards.hudStatus().get("paused"), "close mode does not pause");
        hudCard.cards.delete(closeAlert.id);
        eq(false, hudCard.cards.hudStatus().get("open"), "close mode stays closed after card clears");
        check(KeyPolicy.focusDistance(100,0,true,22) < KeyPolicy.focusDistance(12,20,false,22),"aligned right target first");
        check(Double.isInfinite(KeyPolicy.focusDistance(100,0,true,21)), "no target behind arrow");
        check(KeyPolicy.focusDistance(0,-20,true,19) < KeyPolicy.focusDistance(0,-80,true,19),"nearest upward target");
        Fake f = new Fake();
        f.settings.put(Json.fields("display",Json.fields("max_visible",4)));
        CardSpec a = buttonCard(f,"a",null);
        CardSpec b = buttonCard(f,"b",null);
        buttonCard(f,"c",null,"focus","never");
        f.post("plain","style",Json.fields("stacking","stack"));
        eq(b,f.cards.focusOwner(),"newest eligible");
        f.cards.press(a,0);
        state(f,"a","showing",null);
        check(f.cards.transferFocus(b,a),"navigate to older card");
        eq(a,f.cards.focusOwner(),"preferred card retains focus");
        check(!f.cards.transferFocus(b,a),"stale owner cannot move focus");
        check(f.cards.transferFocus(a,b),"navigate back");
        f.cards.delete("b");
        eq(a,f.cards.focusOwner(),"older regains focus");
        f.cards.delete("a");
        eq(null,f.cards.focusOwner(),"never remains passive");
    }

    static void buttonEvent() throws IOException {
        Fake f = new Fake();
        CardSpec card = buttonCard(f,"a",null);
        long start = f.events.latest();
        f.cards.press(card,0);
        f.cards.press(card,0);
        List<?> events = f.since(start);
        eq(2,events.size(),"one button and one end");
        Map<?,?> first = (Map<?,?>) events.get(0);
        eq("card.button",first.get("type"),"button first");
        eq("go",first.get("button"),"button id");
        eq("card.ended",((Map<?,?>)events.get(1)).get("type"),"then ended");
        f.now += 599999;
        Map<?,?> detail = ok(f.route("GET","cards/a",Json.fields()));
        eq("button",detail.get("reason"),"reason");
        eq("go",detail.get("button"),"remembered choice");
        f.now++;
        failure(() -> f.cards.detail("a"),404,"unknown card");
        f.cards.press(buttonCard(f,"b","dismiss"),0);
        state(f,"b","ended","dismissed");
    }

    static void buttonExpand() {
        Fake f = new Fake();
        for (int duration : List.of(3,80,0)) {
            CardSpec card = buttonCard(f,"a","expand","duration",duration);
            CardBoard.Entry e = f.cards.showing().get(0);
            long deadline = e.deadline;
            f.now += 1000;
            f.cards.press(card,0);
            check(e.expanded && f.cards.focusOwner() == card,"fullscreen and focused");
            eq(Math.max(deadline,f.now+60000),e.deadline,"expanded timer");
            long expandedDeadline = e.deadline;
            f.now += 1000;
            f.cards.press(card,0);
            check(!e.expanded && f.cards.focusOwner() == card,"minimized and still focused");
            eq(expandedDeadline,e.deadline,"minimize preserves timer");
            f.cards.press(card,0);
            check(e.expanded,"can expand again");
            f.cards.back(card,f.now);
            state(f,"a","ended","dismissed");
        }
        CardSpec initialFull = buttonCard(f, "full", "expand", "placement", "fullscreen");
        CardBoard.Entry initial = f.cards.showing().get(0);
        check(initial.expanded, "fullscreen request starts expanded");
        f.cards.press(initialFull, 0);
        check(!initial.expanded && f.cards.focusOwner() == initialFull, "fullscreen request can minimize");
    }

    static final class Playback implements MediaState.Output {
        final Fake f;
        final CardSpec spec;
        final MediaState state;
        final long token;
        int releases;
        String caption = "";
        boolean playing;
        final List<String> fallbackStarts = new ArrayList<>();
        Playback(Fake f, boolean muted) {
            this(f, Json.fields("url","rtsp://fixture.invalid/live","muted",muted));
        }
        Playback(Fake f, Map<String, Object> video) {
            this.f = f;
            spec = videoSpec(f,video);
            f.cards.post(spec);
            state = new MediaState(spec,f,this);
            token = state.generation;
        }
        public void show(boolean live, String text) { playing = live; caption = text; }
        public void releasePlayer() { releases++; }
        public void receipt(String value, boolean after, String failure, String fallback) {
            f.cards.videoMedia(spec,value,after,failure,fallback);
        }
        @Override public boolean canFallBack() { return true; }
        @Override public void startFallback(String url) { fallbackStarts.add(url); }
    }

    static void mediaFallback() {
        // PLAN-20261209-camera-icons-and-rtsp-setup T05: a card whose url fails before its first frame
        // switches once to its backup MJPEG view, which says so.
        String backup = "http://fixture.invalid/backup.mjpg";
        Map<String, Object> withBackup = Json.fields("url", "rtsp://fixture.invalid/live", "fallback", Json.fields("mjpeg", backup));
        PlaybackFailure refused = PlaybackFailure.of(2001, new java.net.ConnectException("refused"), "rtsp://fixture.invalid/live");
        eq("connect", refused.reason, "fixture failure is connect");
        // (1) Switch, then the backup plays with the caption Backup view.
        Fake f = new Fake();
        Playback p = new Playback(f, withBackup);
        long start = f.events.latest();
        p.state.failed(p.token, refused);
        eq(List.of(backup), p.fallbackStarts, "backup started once with its URL");
        eq(1, p.releases, "primary released before the backup");
        eq(0, f.since(start).size(), "no failed receipt before the backup");
        p.state.firstFrame(p.token);
        eq("Backup view", p.caption, "backup caption");
        Map<?, ?> event = (Map<?, ?>) f.since(start).get(0);
        eq("playing", event.get("state"), "backup playing");
        eq("connect", event.get("fallback"), "event carries the primary's reason");
        eq("connect", ((Map<?, ?>) f.cards.status().get("last_camera")).get("fallback"), "camera status carries fallback");
        eq("connect", p.state.fallback(), "MediaState.fallback");
        // (2) A failure of the backup ends the card as today, once.
        Fake g = new Fake();
        Playback q = new Playback(g, withBackup);
        long gs = g.events.latest();
        q.state.failed(q.token, refused);
        q.state.timeout(q.token);
        eq(List.of(backup), q.fallbackStarts, "only one switch");
        eq("Live view unavailable\nNo picture from the camera", q.caption, "backup failure caption");
        eq(1, g.since(gs).size(), "one failed receipt");
        Map<?, ?> failed = (Map<?, ?>) g.since(gs).get(0);
        eq("failed", failed.get("state"), "backup failure ends");
        eq("no_picture", failed.get("failure"), "backup failure reason");
        eq("connect", failed.get("fallback"), "failed event names the primary's reason");
        // (3) After a first frame there is no switch.
        Fake h = new Fake();
        Playback r = new Playback(h, withBackup);
        r.state.firstFrame(r.token);
        eq("", r.caption, "primary playing shows no caption");
        r.state.failed(r.token, refused);
        eq(List.of(), r.fallbackStarts, "no switch after a frame");
        // (4) Without fallback in the spec nothing changes.
        Fake k = new Fake();
        Playback plain = new Playback(k, false);
        long ks = k.events.latest();
        plain.state.failed(plain.token, refused);
        eq(List.of(), plain.fallbackStarts, "no backup without fallback");
        eq("failed", ((Map<?, ?>) k.since(ks).get(0)).get("state"), "fails as today");
        check(!((Map<?, ?>) k.since(ks).get(0)).containsKey("fallback"), "no fallback field without a backup");
        check(!((Map<?, ?>) k.cards.status().get("last_camera")).containsKey("fallback"), "no fallback in the camera status");
        // (5) CardSpec accepts fallback only as {mjpeg: http(s) URL} next to url.
        eq(Json.fields("mjpeg", backup), videoSpec(k, withBackup).video.get("fallback"), "fallback accepted next to url");
        for (Map<String, Object> bad : List.of(
                Json.fields("mjpeg", "http://h/a", "fallback", Json.fields("mjpeg", backup)),
                Json.fields("whep", "http://h/whep", "fallback", Json.fields("mjpeg", backup)),
                Json.fields("url", "rtsp://h/x", "fallback", Json.fields("snapshot", backup)),
                Json.fields("url", "rtsp://h/x", "fallback", Json.fields("mjpeg", "ftp://x")),
                Json.fields("url", "rtsp://h/x", "fallback", Json.fields("mjpeg", backup, "snapshot", backup)),
                Json.fields("url", "rtsp://h/x", "fallback", "http://h/a"))) {
            failure(() -> videoSpec(k, bad), 400, "bad video");
        }
        pass("media fallback: one switch before the first frame, Backup view caption, fallback in events and camera status, strict video.fallback");
    }

    static void cameraAttemptReplacements() {
        Fake receiver = new Fake();
        Playback last = null;
        for (int i = 0; i < 30; i++) {
            Playback current = new Playback(receiver, true);
            if (last != null) {
                last.state.firstFrame(last.token);
                last.state.failed(last.token);
                current.state.firstFrame(last.token);
                check(!current.playing && !last.playing, "a late frame cannot paint the next occurrence");
            }
            current.state.release();
            current.state.release();
            eq(1, current.releases, "one decoder release per occurrence");
            last = current;
        }
        pass("camera replacement rejects late frames and releases exactly once across 30 cycles");
    }

    static void videoTimeout() {
        Fake f = new Fake();
        Playback p = new Playback(f,false);
        long start = f.events.latest(), deadline = f.cards.showing().get(0).deadline;
        p.state.audioAdvancing(p.token);
        p.state.timeout(p.token);
        p.state.firstFrame(p.token);
        eq("failed_before_frame", ((Map<?,?>)f.cards.status().get("last_camera")).get("playback"), "timeout phase");
        eq(1,p.releases,"released");
        eq("Live view unavailable\nNo picture from the camera",p.caption,"still with unavailable caption and reason");
        eq(deadline,f.cards.showing().get(0).deadline,"card and duration kept");
        eq(1,f.since(start).size(),"one failure");
        Map<?,?> event = (Map<?,?>) f.since(start).get(0);
        eq("failed",event.get("state"),"failure");
        eq("no_picture",event.get("failure"),"timeout reason in the event");
        eq("no_picture",((Map<?,?>)f.cards.status().get("last_camera")).get("failure"),"timeout reason in the camera status");
        check(!event.containsKey("after_first_frame"),"no after-frame flag");
        eq(List.of(p.token+":true",p.token+":false"),f.videoAudio,"audio balanced");
    }

    // PLAN-20261209-camera-icons-and-rtsp-setup T04: RtspSetup repairs the SDP Media3 reads.
    static final byte[] SPS = {0x67, 0x42, (byte) 0xC0, 0x1E, (byte) 0xDA, 0x01, 0x40, 0x16, (byte) 0xE8};
    static final byte[] PPS = {0x68, (byte) 0xCE, 0x38, (byte) 0x80};
    static final byte[] IDR = {0x65, (byte) 0x88, (byte) 0x84, 0x00, 0x33};
    static final byte[] VPS5 = {0x40, 0x01, 0x0C, 0x01, (byte) 0xFF, 0x01};
    static final byte[] SPS5 = {0x42, 0x01, 0x01, 0x01, 0x60, 0x00};
    static final byte[] PPS5 = {0x44, 0x01, (byte) 0xC1, 0x72, (byte) 0xB0, 0x62};
    static final byte[] IDR5 = {0x26, 0x01, (byte) 0xAF, 0x09};

    static String sdp264(String fmtp) {
        return "v=0\r\no=- 0 0 IN IP4 127.0.0.1\r\ns=Herald\r\nt=0 0\r\nm=video 0 RTP/AVP 96\r\na=rtpmap:96 H264/90000\r\n"
                + (fmtp == null ? "" : "a=fmtp:96 " + fmtp + "\r\n") + "a=control:trackID=1\r\n";
    }

    static String sdp265(String fmtp) {
        return "v=0\r\no=- 0 0 IN IP4 127.0.0.1\r\ns=Herald\r\nt=0 0\r\nm=video 0 RTP/AVP 96\r\na=rtpmap:96 H265/90000\r\n"
                + (fmtp == null ? "" : "a=fmtp:96 " + fmtp + "\r\n") + "a=control:trackID=1\r\n";
    }

    static byte[] cat(byte[]... parts) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte[] p : parts) out.write(p, 0, p.length);
        return out.toByteArray();
    }

    static byte[] size16(byte[] nal) {
        return cat(new byte[] {(byte) (nal.length >> 8), (byte) nal.length}, nal);
    }

    /** A small RTSP server: answers OPTIONS/DESCRIBE/SETUP/PLAY/TEARDOWN and streams RTP payloads after PLAY. */
    static final class FakeRtsp implements AutoCloseable {
        final ServerSocket server = new ServerSocket(0, 16, InetAddress.getLoopbackAddress());
        final AtomicInteger connections = new AtomicInteger();
        final AtomicInteger setups = new AtomicInteger();
        final List<String> lines = java.util.Collections.synchronizedList(new ArrayList<>());
        final List<String> authorizations = java.util.Collections.synchronizedList(new ArrayList<>());
        volatile String sdp;
        volatile List<byte[]> payloads = new ArrayList<>();
        volatile List<String> challenges = null;
        volatile byte[] afterDescribe = null;
        volatile byte[] lastDescribe = null;
        volatile boolean stall;
        volatile boolean closed;
        /** Digest nonce; rotateOn issues a fresh one (stale=true) on the first request of that method. */
        volatile String nonce = "n";
        volatile String rotateOn = null;
        /** Reply to TEARDOWN but keep the connection (and its RTP) open, as most servers do. */
        volatile boolean keepAfterTeardown;

        FakeRtsp(String sdp) throws IOException {
            this.sdp = sdp;
            Thread accept = new Thread(() -> {
                while (!closed) {
                    try {
                        Socket s = server.accept();
                        Thread t = new Thread(() -> serve(s));
                        t.setDaemon(true);
                        t.start();
                    } catch (IOException e) {
                        return;
                    }
                }
            });
            accept.setDaemon(true);
            accept.start();
        }

        int port() { return server.getLocalPort(); }

        String url(String path) { return "rtsp://u:p@127.0.0.1:" + port() + path; }

        private boolean authorized(String request, String method, String uri) {
            if (challenges == null) return true;
            String header = RtspSetup.header(request, "Authorization");
            if (header == null) return false;
            authorizations.add(header.split(" ")[0]);
            if (header.startsWith("Basic ")) {
                return header.equals("Basic " + Base64.getEncoder().encodeToString("u:p".getBytes(StandardCharsets.UTF_8)));
            }
            Map<String, String> a = RtspSetup.Auth.authParams(header.substring(7));
            String n = nonce;
            if (!n.equals(a.get("nonce"))) return false;
            String ha1 = RtspSetup.md5("u:r:p");
            String ha2 = RtspSetup.md5(method + ":" + a.get("uri"));
            String want = a.containsKey("qop")
                    ? RtspSetup.md5(ha1 + ":" + n + ":" + a.get("nc") + ":" + a.get("cnonce") + ":auth:" + ha2)
                    : RtspSetup.md5(ha1 + ":" + n + ":" + ha2);
            return "u".equals(a.get("username")) && uri.equals(a.get("uri")) && want.equals(a.get("response"));
        }

        private void serve(Socket s) {
            connections.incrementAndGet();
            try (Socket socket = s) {
                InputStream in = socket.getInputStream();
                java.io.OutputStream out = socket.getOutputStream();
                while (true) {
                    ByteArrayOutputStream head = new ByteArrayOutputStream();
                    if (RtspSetup.readHeaders(in, head, 16384) < 0) return;
                    String request = new String(head.toByteArray(), StandardCharsets.ISO_8859_1);
                    String line = request.split("\r\n")[0];
                    lines.add(line);
                    String[] parts = line.split(" ");
                    String method = parts[0];
                    String cseq = RtspSetup.header(request, "CSeq");
                    StringBuilder reply = new StringBuilder();
                    if (method.equals(rotateOn) && "n".equals(nonce)) {
                        nonce = "n2";
                        challenges = List.of("Digest realm=\"r\", nonce=\"n2\", stale=true");
                    }
                    if (!authorized(request, method, parts[1])) {
                        reply.append("RTSP/1.0 401 Unauthorized\r\nCSeq: ").append(cseq).append("\r\n");
                        for (String c : challenges) reply.append("WWW-Authenticate: ").append(c).append("\r\n");
                        reply.append("\r\n");
                        write(out, reply.toString().getBytes(StandardCharsets.ISO_8859_1));
                        continue;
                    }
                    reply.append("RTSP/1.0 200 OK\r\nCSeq: ").append(cseq).append("\r\n");
                    switch (method) {
                        case "DESCRIBE": {
                            byte[] body = sdp.getBytes(StandardCharsets.ISO_8859_1);
                            reply.append("Content-Type: application/sdp\r\nContent-Length: ").append(body.length).append("\r\n\r\n");
                            byte[] message = cat(reply.toString().getBytes(StandardCharsets.ISO_8859_1), body);
                            if (lastDescribe == null) lastDescribe = message;
                            write(out, afterDescribe == null ? message : cat(message, afterDescribe));
                            continue;
                        }
                        case "SETUP":
                            setups.incrementAndGet();
                            reply.append("Session: 1234;timeout=60\r\nTransport: RTP/AVP/TCP;unicast;interleaved=0-1\r\n");
                            break;
                        case "PLAY":
                            reply.append("Session: 1234\r\n");
                            write(out, (reply + "\r\n").getBytes(StandardCharsets.ISO_8859_1));
                            Thread sender = new Thread(() -> stream(socket, out));
                            sender.setDaemon(true);
                            sender.start();
                            continue;
                        case "TEARDOWN":
                            write(out, (reply + "\r\n").getBytes(StandardCharsets.ISO_8859_1));
                            if (keepAfterTeardown) continue;
                            return;
                        default:
                            reply.append("Public: OPTIONS, DESCRIBE, SETUP, PLAY, TEARDOWN\r\n");
                    }
                    write(out, (reply + "\r\n").getBytes(StandardCharsets.ISO_8859_1));
                }
            } catch (IOException ignored) {
                // client went away
            }
        }

        private void stream(Socket socket, java.io.OutputStream out) {
            int seq = 0;
            try {
                while (!socket.isClosed() && !closed) {
                    if (!stall) {
                        for (byte[] payload : payloads) {
                            byte[] rtp = cat(new byte[] {(byte) 0x80, 96, (byte) (seq >> 8), (byte) seq++, 0, 0, 0, 0, 0, 0, 0, 1}, payload);
                            write(out, cat(new byte[] {'$', 0, (byte) (rtp.length >> 8), (byte) rtp.length}, rtp));
                        }
                    }
                    Thread.sleep(20);
                }
            } catch (IOException | InterruptedException ignored) {
                // closed
            }
        }

        private void write(java.io.OutputStream out, byte[] bytes) throws IOException {
            synchronized (out) {
                out.write(bytes);
                out.flush();
            }
        }

        @Override public void close() throws IOException {
            closed = true;
            server.close();
        }
    }

    /** Media3's side: DESCRIBE through the wrapper, then read one whole response through it. */
    static String[] describe(RtspSetup setup, FakeRtsp fake, String path, Socket[] keep) throws IOException {
        Socket socket = setup.createSocket("127.0.0.1", fake.port());
        if (keep != null) keep[0] = socket;
        String uri = "rtsp://127.0.0.1:" + fake.port() + path;
        StringBuilder request = new StringBuilder("DESCRIBE ").append(uri).append(" RTSP/1.0\r\nCSeq: 2\r\nAccept: application/sdp\r\n");
        if (fake.challenges != null) {
            RtspSetup.Auth auth = RtspSetup.Auth.from(List.of("Digest realm=\"r\", nonce=\"n\""), new String[] {"u", "p"});
            request.append("Authorization: ").append(auth.header("DESCRIBE", uri)).append("\r\n");
        }
        socket.getOutputStream().write((request + "\r\n").getBytes(StandardCharsets.ISO_8859_1));
        InputStream in = socket.getInputStream();
        ByteArrayOutputStream head = new ByteArrayOutputStream();
        check(RtspSetup.readHeaders(in, head, 65536) > 0, "describe headers");
        String headers = new String(head.toByteArray(), StandardCharsets.ISO_8859_1);
        byte[] body = new byte[RtspSetup.contentLength(headers)];
        eq(body.length, RtspSetup.readFully(in, body), "describe body read to Content-Length");
        if (keep == null) socket.close();
        return new String[] {headers, new String(body, StandardCharsets.ISO_8859_1)};
    }

    static String fmtpOf(String sdp) {
        for (String line : sdp.split("\r\n")) if (line.startsWith("a=fmtp:96")) return line;
        return null;
    }

    static void rtspSetup() throws Exception {
        String sprop = RtspSetup.b64(SPS) + "," + RtspSetup.b64(PPS);
        List<byte[]> plain = List.of(SPS, PPS, IDR);
        // Pure helpers.
        eq(RtspSetup.Need.NOTHING, RtspSetup.needs(sdp264("packetization-mode=1;profile-level-id=42c01e;sprop-parameter-sets=" + sprop)), "needs: complete");
        eq(RtspSetup.Need.PROFILE, RtspSetup.needs(sdp264("packetization-mode=1;sprop-parameter-sets=" + sprop)), "needs: profile only");
        eq(RtspSetup.Need.SETS, RtspSetup.needs(sdp264("packetization-mode=1")), "needs: no sprop");
        eq(RtspSetup.Need.SETS, RtspSetup.needs(sdp264(null)), "needs: no fmtp");
        eq(RtspSetup.Need.SETS, RtspSetup.needs(sdp264("sprop-parameter-sets=," + RtspSetup.b64(PPS))), "needs: empty sps part");
        eq(RtspSetup.Need.SETS, RtspSetup.needs(sdp265("sprop-vps=" + RtspSetup.b64(VPS5) + ";sprop-sps=" + RtspSetup.b64(SPS5))), "needs: h265 without pps");
        eq(RtspSetup.Need.NOTHING, RtspSetup.needs("v=0\r\nm=video 0 RTP/AVP 26\r\na=rtpmap:26 JPEG/90000\r\n"), "needs: not h264/h265");
        String repaired = RtspSetup.repair(sdp264(null), new byte[][] {SPS, PPS});
        eq("a=fmtp:96 packetization-mode=1;profile-level-id=42c01e;sprop-parameter-sets=" + sprop, fmtpOf(repaired), "repair inserts fmtp");
        check(repaired.indexOf("a=rtpmap:96") < repaired.indexOf("a=fmtp:96") && repaired.indexOf("a=fmtp:96") < repaired.indexOf("a=control"), "fmtp after rtpmap");
        eq("a=fmtp:96 packetization-mode=1;profile-level-id=42c01e;sprop-parameter-sets=" + sprop,
                fmtpOf(RtspSetup.repair(sdp264("packetization-mode=1"), new byte[][] {SPS, PPS})), "repair appends to fmtp");
        check(RtspSetup.repair(sdp264("x=1").replace("\r\n", "\n"), new byte[][] {SPS, PPS}).indexOf('\r') < 0, "repair keeps LF line endings");
        eq("rtsp://h/live/trackID=1?channel=1", RtspSetup.control("rtsp://h/live?channel=1", "trackID=1"), "control before query");
        eq("rtsp://h/live/trackID=1", RtspSetup.control("rtsp://h/live/", "trackID=1"), "control after slash");
        eq("rtsp://x/y", RtspSetup.control("rtsp://h/live", "rtsp://x/y"), "absolute control");
        eq("rtsp://h/live", RtspSetup.control("rtsp://h/live", "*"), "star control");
        eq("rtsp://h:554/a?b", RtspSetup.withoutUserInfo("rtsp://us%40er:p%3Aw@h:554/a?b"), "user info removed");
        check(Arrays.equals(new String[] {"us@er", "p:w"}, RtspSetup.userInfo("rtsp://us%40er:p%3Aw@h/a")), "user info percent-decoded");

        // (1) Complete SDP: byte-identical, one connection.
        RtspSetup.clearCache();
        List<String> notes = java.util.Collections.synchronizedList(new ArrayList<>());
        try (FakeRtsp fake = new FakeRtsp(sdp264("packetization-mode=1;profile-level-id=42c01e;sprop-parameter-sets=" + sprop))) {
            String[] r = describe(new RtspSetup(javax.net.SocketFactory.getDefault(), fake.url("/live"), notes::add), fake, "/live", null);
            check(Arrays.equals(fake.lastDescribe, (r[0] + r[1]).getBytes(StandardCharsets.ISO_8859_1)), "complete SDP byte-identical");
            eq(1, fake.connections.get(), "complete SDP opens one connection");
            eq(List.of("rtsp setup: complete"), notes, "complete note");
        }
        // (2) No sprop: sets added from the stream.
        RtspSetup.clearCache();
        notes.clear();
        try (FakeRtsp fake = new FakeRtsp(sdp264("packetization-mode=1"))) {
            fake.payloads = plain;
            String[] r = describe(new RtspSetup(javax.net.SocketFactory.getDefault(), fake.url("/live"), notes::add), fake, "/live", null);
            eq("a=fmtp:96 packetization-mode=1;profile-level-id=42c01e;sprop-parameter-sets=" + sprop, fmtpOf(r[1]), "sets added to fmtp");
            eq(String.valueOf(r[1].getBytes(StandardCharsets.ISO_8859_1).length), RtspSetup.header(r[0], "Content-Length"), "Content-Length rewritten");
            check(notes.size() == 1 && notes.get(0).startsWith("rtsp setup: sets added ("), "sets added note: " + notes);
            eq(1, fake.setups.get(), "one probe SETUP");
        }
        // (3) No fmtp line: inserted after rtpmap.
        RtspSetup.clearCache();
        try (FakeRtsp fake = new FakeRtsp(sdp264(null))) {
            fake.payloads = plain;
            String[] r = describe(new RtspSetup(javax.net.SocketFactory.getDefault(), fake.url("/live"), null), fake, "/live", null);
            check(r[1].contains("a=rtpmap:96 H264/90000\r\na=fmtp:96 packetization-mode=1;profile-level-id=42c01e;sprop-parameter-sets=" + sprop + "\r\n"),
                    "fmtp line inserted after rtpmap");
        }
        // (4) SPS inside STAP-A, PPS split over FU-A.
        RtspSetup.clearCache();
        try (FakeRtsp fake = new FakeRtsp(sdp264("packetization-mode=1"))) {
            fake.payloads = List.of(cat(new byte[] {0x78}, size16(SPS), size16(IDR)),
                    cat(new byte[] {0x7C, (byte) 0x88}, Arrays.copyOfRange(PPS, 1, 2)),
                    cat(new byte[] {0x7C, 0x48}, Arrays.copyOfRange(PPS, 2, PPS.length)), IDR);
            String[] r = describe(new RtspSetup(javax.net.SocketFactory.getDefault(), fake.url("/live"), null), fake, "/live", null);
            eq("a=fmtp:96 packetization-mode=1;profile-level-id=42c01e;sprop-parameter-sets=" + sprop, fmtpOf(r[1]), "STAP-A and FU-A harvest");
        }
        // (5) Digest on every request.
        RtspSetup.clearCache();
        try (FakeRtsp fake = new FakeRtsp(sdp264("packetization-mode=1"))) {
            fake.payloads = plain;
            fake.challenges = List.of("Digest realm=\"r\", nonce=\"n\"");
            String[] r = describe(new RtspSetup(javax.net.SocketFactory.getDefault(), fake.url("/live"), null), fake, "/live", null);
            eq("a=fmtp:96 packetization-mode=1;profile-level-id=42c01e;sprop-parameter-sets=" + sprop, fmtpOf(r[1]), "digest probe repaired");
            eq(1, fake.setups.get(), "digest probe SETUP authorized");
        }
        // (6) A stream that never sends SPS/PPS: original bytes within 7 s, probe failed.
        RtspSetup.clearCache();
        notes.clear();
        try (FakeRtsp fake = new FakeRtsp(sdp264("packetization-mode=1"))) {
            fake.payloads = List.of(IDR);
            long start = System.nanoTime();
            String[] r = describe(new RtspSetup(javax.net.SocketFactory.getDefault(), fake.url("/live"), notes::add), fake, "/live", null);
            check((System.nanoTime() - start) / 1_000_000L < 7000, "never: returned within 7 s");
            check(Arrays.equals(fake.lastDescribe, (r[0] + r[1]).getBytes(StandardCharsets.ISO_8859_1)), "never: original bytes");
            eq(List.of("rtsp setup: probe failed (timeout)"), notes, "never: probe failed note");
        }
        // (7) H.265 without sprop: AP + FU harvest.
        RtspSetup.clearCache();
        try (FakeRtsp fake = new FakeRtsp(sdp265(null))) {
            fake.payloads = List.of(cat(new byte[] {0x60, 0x01}, size16(VPS5), size16(SPS5)),
                    cat(new byte[] {0x62, 0x01, (byte) 0xA2}, Arrays.copyOfRange(PPS5, 2, 4)),
                    cat(new byte[] {0x62, 0x01, 0x62}, Arrays.copyOfRange(PPS5, 4, PPS5.length)), IDR5);
            String[] r = describe(new RtspSetup(javax.net.SocketFactory.getDefault(), fake.url("/live"), null), fake, "/live", null);
            eq("a=fmtp:96 sprop-vps=" + RtspSetup.b64(VPS5) + ";sprop-sps=" + RtspSetup.b64(SPS5) + ";sprop-pps=" + RtspSetup.b64(PPS5),
                    fmtpOf(r[1]), "h265 sets added");
        }
        // (8) A 70000-byte SDP passes unchanged.
        RtspSetup.clearCache();
        try (FakeRtsp fake = new FakeRtsp(sdp264("packetization-mode=1") + "a=x-pad:" + "x".repeat(70000) + "\r\n")) {
            fake.payloads = plain;
            String[] r = describe(new RtspSetup(javax.net.SocketFactory.getDefault(), fake.url("/live"), null), fake, "/live", null);
            check(Arrays.equals(fake.lastDescribe, (r[0] + r[1]).getBytes(StandardCharsets.ISO_8859_1)), "oversized SDP unchanged");
            eq(1, fake.connections.get(), "oversized SDP: no probe");
        }
        // (9) After the repaired response, an interleaved frame and an RTSP reply pass through unchanged.
        RtspSetup.clearCache();
        try (FakeRtsp fake = new FakeRtsp(sdp264("packetization-mode=1"))) {
            fake.payloads = plain;
            byte[] after = cat(new byte[] {'$', 0, 0, 3, 1, 2, 3}, "RTSP/1.0 200 OK\r\nCSeq: 9\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
            fake.afterDescribe = after;
            Socket[] keep = new Socket[1];
            String[] r = describe(new RtspSetup(javax.net.SocketFactory.getDefault(), fake.url("/live"), null), fake, "/live", keep);
            check(r[1].contains("sprop-parameter-sets=" + sprop), "pipe case repaired");
            byte[] rest = new byte[after.length];
            eq(after.length, RtspSetup.readFully(keep[0].getInputStream(), rest), "pipe bytes read");
            check(Arrays.equals(after, rest), "frame and reply pass through unchanged");
            keep[0].close();
        }
        // (10) Complete video plus AAC audio without fmtp: the audio section is dropped, no probe.
        RtspSetup.clearCache();
        notes.clear();
        String video = sdp264("packetization-mode=1;profile-level-id=42c01e;sprop-parameter-sets=" + sprop);
        try (FakeRtsp fake = new FakeRtsp(video + "m=audio 0 RTP/AVP 97\r\na=rtpmap:97 MPEG4-GENERIC/16000\r\na=control:trackID=2\r\n")) {
            String[] r = describe(new RtspSetup(javax.net.SocketFactory.getDefault(), fake.url("/live"), notes::add), fake, "/live", null);
            eq(video, r[1], "bad AAC audio dropped, video lines identical");
            eq(String.valueOf(video.length()), RtspSetup.header(r[0], "Content-Length"), "Content-Length after audio drop");
            eq(1, fake.connections.get(), "audio drop: no probe");
            eq(List.of("rtsp setup: audio dropped"), notes, "audio dropped note");
        }
        // (11) LATM cpresent=1 dropped; Opus and a valid LATM pass.
        String latmBad = "m=audio 0 RTP/AVP 98\r\na=rtpmap:98 MP4A-LATM/16000\r\na=fmtp:98 cpresent=1\r\n";
        String latmOk = "m=audio 0 RTP/AVP 99\r\na=rtpmap:99 MP4A-LATM/16000\r\na=fmtp:99 cpresent=0;config=400028103fc0\r\n";
        String opus = "m=audio 0 RTP/AVP 111\r\na=rtpmap:111 opus/48000/2\r\n";
        eq(video + latmOk + opus, RtspSetup.clean(video + latmBad + latmOk + opus), "LATM cpresent=1 dropped, valid LATM and Opus kept");
        String genericOk = "m=audio 0 RTP/AVP 97\r\na=rtpmap:97 mpeg4-generic/16000\r\na=fmtp:97 profile-level-id=1;mode=AAC-hbr;config=1408\r\n";
        eq(video + genericOk, RtspSetup.clean(video + genericOk), "valid MPEG4-GENERIC kept");
        // (12) sprop with Annex-B start codes: cleaned, no probe.
        RtspSetup.clearCache();
        notes.clear();
        String annexB = Base64.getEncoder().encodeToString(cat(new byte[] {0, 0, 0, 1}, SPS, new byte[] {0, 0, 0, 1}, PPS));
        try (FakeRtsp fake = new FakeRtsp(sdp264("packetization-mode=1;profile-level-id=42c01e;sprop-parameter-sets=" + annexB))) {
            String[] r = describe(new RtspSetup(javax.net.SocketFactory.getDefault(), fake.url("/live"), notes::add), fake, "/live", null);
            eq("a=fmtp:96 packetization-mode=1;profile-level-id=42c01e;sprop-parameter-sets=" + sprop, fmtpOf(r[1]), "Annex-B sprop cleaned");
            eq(1, fake.connections.get(), "Annex-B clean: no probe");
            eq(List.of("rtsp setup: sprop cleaned"), notes, "sprop cleaned note");
        }
        // (13) Cache: a second start of the same stream skips the probe.
        RtspSetup.clearCache();
        notes.clear();
        try (FakeRtsp fake = new FakeRtsp(sdp264("packetization-mode=1"))) {
            fake.payloads = plain;
            RtspSetup setup = new RtspSetup(javax.net.SocketFactory.getDefault(), fake.url("/live"), notes::add);
            describe(setup, fake, "/live", null);
            String[] again = describe(setup, fake, "/live", null);
            check(again[1].contains("sprop-parameter-sets=" + sprop), "cached sets applied");
            eq(1, fake.setups.get(), "cache: one probe");
            eq("rtsp setup: sets cached", notes.get(notes.size() - 1), "sets cached note");
        }
        // (14) The probe follows Media3's DESCRIBE target, keeping its query; control goes before the query.
        RtspSetup.clearCache();
        try (FakeRtsp fake = new FakeRtsp(sdp264("packetization-mode=1"))) {
            fake.payloads = plain;
            describe(new RtspSetup(javax.net.SocketFactory.getDefault(), fake.url("/other"), null), fake, "/live?channel=1", null);
            String base = "rtsp://127.0.0.1:" + fake.port();
            check(fake.lines.contains("DESCRIBE " + base + "/live?channel=1 RTSP/1.0"), "probe DESCRIBE keeps query: " + fake.lines);
            check(fake.lines.contains("SETUP " + base + "/live/trackID=1?channel=1 RTSP/1.0"), "probe SETUP control before query: " + fake.lines);
        }
        // (15) A 401 offering Basic then Digest is answered with Digest.
        RtspSetup.clearCache();
        try (FakeRtsp fake = new FakeRtsp(sdp264("packetization-mode=1"))) {
            fake.payloads = plain;
            fake.challenges = List.of("Basic realm=\"r\"", "Digest realm=\"r\", nonce=\"n\", qop=\"auth\"");
            String[] r = describe(new RtspSetup(javax.net.SocketFactory.getDefault(), fake.url("/live"), null), fake, "/live", null);
            check(r[1].contains("sprop-parameter-sets=" + sprop), "Basic+Digest probe repaired");
            check(!fake.authorizations.contains("Basic"), "Digest preferred over Basic: " + fake.authorizations);
        }
        // (16) Closing the socket during a probe ends it at once.
        RtspSetup.clearCache();
        try (FakeRtsp fake = new FakeRtsp(sdp264("packetization-mode=1"))) {
            fake.stall = true;
            Socket[] keep = new Socket[1];
            long[] closedAt = new long[1];
            Thread closer = new Thread(() -> {
                try {
                    Thread.sleep(800);
                    closedAt[0] = System.nanoTime();
                    keep[0].close();
                } catch (Exception ignored) {
                    // the read below reports
                }
            });
            RtspSetup setup = new RtspSetup(javax.net.SocketFactory.getDefault(), fake.url("/live"), null);
            closer.start();
            try {
                describe(setup, fake, "/live", keep);
            } catch (IOException expected) {
                // the socket was closed under the read
            }
            long after = (System.nanoTime() - closedAt[0]) / 1_000_000L;
            check(closedAt[0] != 0 && after < 1000, "probe ended " + after + " ms after close");
            closer.join();
        }
        // Review fixes (Neon 4, 2026-12-09).
        // (17) A complete SDP with mixed line endings passes byte-identical.
        RtspSetup.clearCache();
        notes.clear();
        String mixed = sdp264("packetization-mode=1;profile-level-id=42c01e;sprop-parameter-sets=" + sprop).replaceFirst("\r\n", "\n");
        try (FakeRtsp fake = new FakeRtsp(mixed)) {
            String[] r = describe(new RtspSetup(javax.net.SocketFactory.getDefault(), fake.url("/live"), notes::add), fake, "/live", null);
            check(Arrays.equals(fake.lastDescribe, (r[0] + r[1]).getBytes(StandardCharsets.ISO_8859_1)), "mixed line endings byte-identical");
            eq(List.of("rtsp setup: complete"), notes, "mixed line endings: complete");
        }
        // (18) MPEG4-GENERIC without a mode Media3's AAC reader takes is dropped; AAC-lbr is kept.
        String noMode = "m=audio 0 RTP/AVP 97\r\na=rtpmap:97 MPEG4-GENERIC/16000\r\na=fmtp:97 profile-level-id=1;config=1408\r\n";
        String oddMode = "m=audio 0 RTP/AVP 97\r\na=rtpmap:97 MPEG4-GENERIC/16000\r\na=fmtp:97 profile-level-id=1;mode=generic;config=1408\r\n";
        String lbr = "m=audio 0 RTP/AVP 97\r\na=rtpmap:97 MPEG4-GENERIC/8000\r\na=fmtp:97 profile-level-id=1;mode=AAC-lbr;config=1588\r\n";
        eq(video, RtspSetup.clean(video + noMode), "MPEG4-GENERIC without mode dropped");
        eq(video, RtspSetup.clean(video + oddMode), "MPEG4-GENERIC with an unsupported mode dropped");
        eq(video + lbr, RtspSetup.clean(video + lbr), "MPEG4-GENERIC AAC-lbr kept");
        // Media3 looks fmtp keys up as written, so capitalized keys count as missing; values stay case-blind.
        String capMode = "m=audio 0 RTP/AVP 97\r\na=rtpmap:97 MPEG4-GENERIC/16000\r\na=fmtp:97 profile-level-id=1;Mode=AAC-hbr;config=1408\r\n";
        String capLevel = "m=audio 0 RTP/AVP 97\r\na=rtpmap:97 MPEG4-GENERIC/16000\r\na=fmtp:97 PROFILE-LEVEL-ID=1;mode=AAC-hbr;config=1408\r\n";
        String lowerValue = "m=audio 0 RTP/AVP 97\r\na=rtpmap:97 MPEG4-GENERIC/16000\r\na=fmtp:97 profile-level-id=1;mode=aac-HBR;config=1408\r\n";
        String capLatm = "m=audio 0 RTP/AVP 96\r\na=rtpmap:96 MP4A-LATM/16000\r\na=fmtp:96 CPresent=0;config=400028103fc0\r\n";
        eq(video, RtspSetup.clean(video + capMode), "MPEG4-GENERIC with Mode= dropped");
        eq(video, RtspSetup.clean(video + capLevel), "MPEG4-GENERIC with PROFILE-LEVEL-ID= dropped");
        eq(video + lowerValue, RtspSetup.clean(video + lowerValue), "MPEG4-GENERIC mode value in any case kept");
        eq(video, RtspSetup.clean(video + capLatm), "MP4A-LATM with CPresent= dropped");
        // (19) A fresh Digest nonce on the probe's SETUP is answered once.
        RtspSetup.clearCache();
        try (FakeRtsp fake = new FakeRtsp(sdp264("packetization-mode=1"))) {
            fake.payloads = plain;
            fake.challenges = List.of("Digest realm=\"r\", nonce=\"n\"");
            fake.rotateOn = "SETUP";
            String[] r = describe(new RtspSetup(javax.net.SocketFactory.getDefault(), fake.url("/live"), null), fake, "/live", null);
            check(r[1].contains("sprop-parameter-sets=" + sprop), "probe repaired after a fresh nonce");
            eq("n2", fake.nonce, "nonce rotated on SETUP");
            eq(1, fake.setups.get(), "SETUP authorized with the fresh nonce");
        }
        // (20) A server that keeps the connection after TEARDOWN does not hold Media3's SETUP to the deadline.
        RtspSetup.clearCache();
        try (FakeRtsp fake = new FakeRtsp(sdp264("packetization-mode=1"))) {
            fake.payloads = plain;
            fake.keepAfterTeardown = true;
            Socket[] keep = new Socket[1];
            describe(new RtspSetup(javax.net.SocketFactory.getDefault(), fake.url("/live"), null), fake, "/live", keep);
            String base = "rtsp://127.0.0.1:" + fake.port();
            long start = System.nanoTime();
            keep[0].getOutputStream().write(("SETUP " + base + "/live/trackID=1 RTSP/1.0\r\nCSeq: 3\r\n\r\n")
                    .getBytes(StandardCharsets.ISO_8859_1));
            long waited = (System.nanoTime() - start) / 1_000_000L;
            check(waited < 300, "Media3 SETUP waited " + waited + " ms for the probe's TEARDOWN");
            check(fake.lines.stream().anyMatch(l -> l.startsWith("TEARDOWN ")), "probe sent TEARDOWN first: " + fake.lines);
            keep[0].close();
        }
        // (21) replied(): the reply with our CSeq, after interleaved frames and another reply.
        check(RtspSetup.replied("$\0\0\3abcRTSP/1.0 200 OK\r\nCSeq: 4\r\n\r\n", 4), "reply after a frame");
        check(!RtspSetup.replied("RTSP/1.0 200 OK\r\nCSeq: 3\r\n\r\n", 4), "another CSeq");
        check(!RtspSetup.replied("RTSP/1.0 200 OK\r\nCSeq: 4\r\n", 4), "headers not complete");
        check(RtspSetup.replied("RTSP/1.0 200 OK\r\nCSeq: 3\r\n\r\nRTSP/1.0 200 OK\ncseq: 4\n\n", 4), "second reply, LF only");
        // (22) PLAN-20261209-rtsp-slow-keyframes: the setup result for status, a per-card probe window, forget().
        final class Recorder implements RtspSetup.Listener {
            final java.util.concurrent.atomic.AtomicInteger probes = new java.util.concurrent.atomic.AtomicInteger();
            final List<RtspSetup.Result> results = java.util.Collections.synchronizedList(new ArrayList<>());
            @Override public void probing() { probes.incrementAndGet(); }
            @Override public void finished(RtspSetup.Result result) { results.add(result); }
            RtspSetup.Result last() { return results.get(results.size() - 1); }
        }
        RtspSetup.clearCache();
        Recorder complete = new Recorder();
        try (FakeRtsp fake = new FakeRtsp(video)) {
            describe(new RtspSetup(javax.net.SocketFactory.getDefault(), fake.url("/live"), null, RtspSetup.CARD_PROBE_MS, complete),
                    fake, "/live", null);
            eq("complete", complete.last().outcome, "result: complete");
            eq(-1L, complete.last().probeMs, "complete: no probe time");
            eq(null, complete.last().failure, "complete: no failure");
            check(!complete.last().audioDropped, "complete: no audio dropped");
            eq(0, complete.probes.get(), "complete: probing not called");
        }
        RtspSetup.clearCache();
        Recorder twice = new Recorder();
        try (FakeRtsp fake = new FakeRtsp(sdp264("packetization-mode=1"))) {
            fake.payloads = plain;
            RtspSetup setup = new RtspSetup(javax.net.SocketFactory.getDefault(), fake.url("/live"), null, RtspSetup.CARD_PROBE_MS, twice);
            describe(setup, fake, "/live", null);
            describe(setup, fake, "/live", null);
            eq(2, twice.results.size(), "one result per repaired response");
            eq("added", twice.results.get(0).outcome, "result: added");
            check(twice.results.get(0).probeMs >= 0, "added: probe time " + twice.results.get(0).probeMs);
            eq("cached", twice.results.get(1).outcome, "result: cached");
            eq(-1L, twice.results.get(1).probeMs, "cached: no probe time");
            eq(1, twice.probes.get(), "probing once, not on the cache hit");
        }
        RtspSetup.clearCache();
        Recorder profile = new Recorder();
        try (FakeRtsp fake = new FakeRtsp(sdp264("packetization-mode=1;sprop-parameter-sets=" + sprop))) {
            describe(new RtspSetup(javax.net.SocketFactory.getDefault(), fake.url("/live"), null, RtspSetup.CARD_PROBE_MS, profile),
                    fake, "/live", null);
            eq("profile", profile.last().outcome, "result: profile");
            eq(0, profile.probes.get(), "profile: no probe");
        }
        RtspSetup.clearCache();
        Recorder audio = new Recorder();
        try (FakeRtsp fake = new FakeRtsp(video + "m=audio 0 RTP/AVP 97\r\na=rtpmap:97 MPEG4-GENERIC/16000\r\na=control:trackID=2\r\n")) {
            describe(new RtspSetup(javax.net.SocketFactory.getDefault(), fake.url("/live"), null, RtspSetup.CARD_PROBE_MS, audio),
                    fake, "/live", null);
            eq("complete", audio.last().outcome, "bad audio: video complete");
            check(audio.last().audioDropped, "bad audio: audioDropped");
        }
        RtspSetup.clearCache();
        Recorder slow = new Recorder();
        try (FakeRtsp fake = new FakeRtsp(sdp264("packetization-mode=1"))) {
            fake.payloads = List.of(IDR);
            long start = System.nanoTime();
            describe(new RtspSetup(javax.net.SocketFactory.getDefault(), fake.url("/live"), null, 1500, slow), fake, "/live", null);
            long took = (System.nanoTime() - start) / 1_000_000L;
            check(took < 3000, "probe window 1500 ms: returned in " + took + " ms");
            eq("failed", slow.last().outcome, "result: failed");
            eq("timeout", slow.last().failure, "failed: timeout");
            check(slow.last().probeMs >= 1400, "failed: probe time " + slow.last().probeMs);
            eq(1, slow.probes.get(), "failed: probing called once");
        }
        RtspSetup.clearCache();
        try (FakeRtsp a = new FakeRtsp(sdp264("packetization-mode=1")); FakeRtsp b = new FakeRtsp(sdp264("packetization-mode=1"))) {
            a.payloads = plain;
            b.payloads = plain;
            Recorder ra = new Recorder(), rb = new Recorder();
            RtspSetup sa = new RtspSetup(javax.net.SocketFactory.getDefault(), a.url("/live"), null, RtspSetup.CARD_PROBE_MS, ra);
            RtspSetup sb = new RtspSetup(javax.net.SocketFactory.getDefault(), b.url("/live"), null, RtspSetup.CARD_PROBE_MS, rb);
            describe(sa, a, "/live", null);
            describe(sb, b, "/live", null);
            RtspSetup.forget(a.url("/live"));
            RtspSetup.forget(null);
            describe(sa, a, "/live", null);
            describe(sb, b, "/live", null);
            eq("added", ra.last().outcome, "forget: A probes again");
            eq(2, a.setups.get(), "forget: A probed twice");
            eq("cached", rb.last().outcome, "forget: B still cached");
            eq(1, b.setups.get(), "forget: B probed once");
        }
        eq("timeout", RtspSetup.failureOf(new RtspSetup.ProbeFailure("timeout")), "failureOf timeout");
        eq("closed", RtspSetup.failureOf(new RtspSetup.ProbeFailure("closed")), "failureOf closed");
        eq("login", RtspSetup.failureOf(new RtspSetup.ProbeFailure("401")), "failureOf 401");
        eq("other", RtspSetup.failureOf(new RtspSetup.ProbeFailure("no session")), "failureOf no session");
        eq("other", RtspSetup.failureOf(new java.net.ConnectException()), "failureOf connect");
        System.out.println("PASS rtsp setup: complete SDP untouched, sets harvested (plain, STAP-A/FU-A, H.265 AP/FU, Digest), "
                + "bad AAC dropped, Annex-B sprop cleaned, cache, query-preserving probe, Digest preferred, close ends probe, "
                + "mixed line endings untouched, AAC mode, fresh nonce, TEARDOWN ends at its reply, setup result for status, "
                + "per-card probe window, forget");
    }

    static void playbackFailures() {
        String frigate = "rtsp://user:secret@ccab4aaf-frigate:8554/front";
        PlaybackFailure f = PlaybackFailure.of(2000, new IOException("x", new java.net.UnknownHostException("Unable to resolve host")), frigate);
        eq("host", f.reason, "unknown host");
        eq("Live view unavailable\nCan't find ccab4aaf-frigate", f.caption(false), "host caption drops the port and user info");
        f = PlaybackFailure.of(2001, new IOException("open", new java.net.ConnectException("refused")), "rtsp://192.0.2.10:8554/x");
        eq("connect", f.reason, "refused port");
        eq("Live view ended\nCan't connect to 192.0.2.10:8554", f.caption(true), "connect caption after a frame");
        eq("connect", PlaybackFailure.of(2001, null, null).reason, "connection code alone");
        eq("Can't connect to the camera", PlaybackFailure.of(2001, null, null).detail, "no URL");
        eq("timeout", PlaybackFailure.of(2000, new java.net.SocketTimeoutException(), "http://cam.example:81/a.m3u8").reason, "socket timeout");
        eq("No answer from cam.example:81", PlaybackFailure.of(2002, null, "http://cam.example:81/a.m3u8").detail, "timeout code");
        // Media3 RTSP: onSessionTimelineRequestFailed wraps RtspPlaybackException("DESCRIBE 404") in an IOException.
        f = PlaybackFailure.of(2000, new IOException("DESCRIBE 404", new IOException("DESCRIBE 404")), "rtsp://h/x");
        eq("not_found", f.reason, "RTSP 404"); eq("Stream not found", f.detail, "RTSP 404 text");
        eq("login", PlaybackFailure.of(2000, new IOException("DESCRIBE 401"), "rtsp://h/x").reason, "RTSP 401");
        eq("login", PlaybackFailure.of(2004, new IOException("Response code: 403"), "http://h/x.m3u8").reason, "HTTP 403");
        f = PlaybackFailure.of(2004, new IOException("Response code: 500"), "http://h/x.m3u8");
        eq("status", f.reason, "HTTP 500"); eq("The camera replied 500", f.detail, "status text");
        eq("format", PlaybackFailure.of(2000, new IOException("No playable track."), "rtsp://h/x").reason, "no playable RTSP track");
        // PLAN-20261209-camera-icons-and-rtsp-setup T03: Media3's parameter-set refusals get their own detail.
        for (String m : new String[] {"missing sprop parameter", "empty sprop value", "missing profile-level-id param",
                "missing sprop-vps parameter", "missing sprop-sps parameter", "missing sprop-pps parameter", "missing attribute fmtp"}) {
            PlaybackFailure setup = PlaybackFailure.of(2000,
                    new IOException("java.lang.IllegalArgumentException: " + m, new IllegalArgumentException(m)), "rtsp://h/x");
            eq("format", setup.reason, "setup reason " + m);
            eq("Stream is missing its video setup", setup.detail, "setup detail " + m);
            eq("Live view unavailable\nStream is missing its video setup", setup.caption(false), "setup caption " + m);
        }
        eq("Unsupported video format", PlaybackFailure.of(2000, new IOException("SDP format error."), "rtsp://h/x").detail,
                "SDP format error keeps its detail");
        eq("format", PlaybackFailure.of(3003, null, "http://h/x").reason, "unsupported container");
        eq("format", PlaybackFailure.of(4005, null, "http://h/x").reason, "unsupported video format");
        eq("decode", PlaybackFailure.of(4003, null, "http://h/x").reason, "decoder failure");
        f = PlaybackFailure.of(2000, new IOException("something else"), "rtsp://h/x");
        check(f.reason == null, "an unknown cause has no reason");
        eq("Live view unavailable", f.caption(false), "unknown cause keeps the plain caption");
        eq("Can't find [fe80::1]", PlaybackFailure.of(2000, new java.net.UnknownHostException(), "rtsp://[fe80::1]:8554/x").detail, "IPv6 host");
        String longHost = "rtsp://" + "a".repeat(70) + ".example/x";
        String where = PlaybackFailure.where(longHost);
        check(where.length() == 64 && where.endsWith("…"), "a long host is shortened: " + where);
        check(PlaybackFailure.where("not a url") == null && PlaybackFailure.where(null) == null, "no host, no place");
        eq("webrtc", PlaybackFailure.web("connection failed", null).reason, "ICE failure");
        PlaybackFailure lost = PlaybackFailure.web("connection disconnected", null);
        eq("webrtc", lost.reason, "ICE disconnected reason");
        eq("WebRTC connection lost", lost.detail, "ICE disconnected detail");
        eq("not_found", PlaybackFailure.web("whep 404", "https://h/whep").reason, "WHEP 404");
        eq("login", PlaybackFailure.web("whep 401", "https://h/whep").reason, "WHEP 401");
        f = PlaybackFailure.web("remote go2rtc_webrtc_offer_failed", null);
        eq("relay", f.reason, "HA relay error"); eq("Home Assistant could not open the camera", f.detail, "relay text");
        eq("webrtc", PlaybackFailure.web("TypeError: Failed to fetch", "https://h/whep").reason, "script error");
        eq("Stream not found", PlaybackFailure.detailOf("Live view unavailable\nStream not found"), "detail line");
        eq("", PlaybackFailure.detailOf("Live view unavailable"), "no detail line");
        eq("", PlaybackFailure.detailOf(null), "no caption");
    }

    /** CameraTls against a fixture camera (SAN 127.0.0.1): pinned, wrong pin, system trust, and a trusted certificate's host. */
    static void cameraTls() throws Exception {
        char[] password = "herald-test".toCharArray();
        KeyStore store = KeyStore.getInstance("PKCS12");
        try (InputStream in = Files.newInputStream(new File(System.getProperty("herald.camera.fixture")).toPath())) {
            store.load(in, password);
        }
        javax.net.ssl.KeyManagerFactory keys = javax.net.ssl.KeyManagerFactory.getInstance(
                javax.net.ssl.KeyManagerFactory.getDefaultAlgorithm());
        keys.init(store, password);
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(keys.getKeyManagers(), null, null);
        String pin = CameraTls.sha256(store.getCertificate("test").getEncoded());
        InetAddress addr = InetAddress.getByName("127.0.0.1");
        try (SSLServerSocket server = (SSLServerSocket) context.getServerSocketFactory().createServerSocket(0, 4, addr)) {
            Thread camera = new Thread(() -> {
                while (!server.isClosed()) {
                    try (Socket peer = server.accept()) {
                        peer.setSoTimeout(5000);
                        int b = peer.getInputStream().read();
                        if (b >= 0) peer.getOutputStream().write(b + 1);
                    } catch (IOException closedOrRefused) { /* a refused handshake ends that peer */ }
                }
            });
            camera.setDaemon(true);
            camera.start();
            String url = "rtsps://127.0.0.1:" + server.getLocalPort() + "/front";
            try (Socket s = new CameraTls(pin).createSocket("127.0.0.1", server.getLocalPort())) {
                check(((SSLSocket) s).getSession().isValid(), "pinned handshake done before the player writes");
                s.getOutputStream().write(41);
                eq(42, s.getInputStream().read(), "data through the pinned socket");
            }
            for (String wrong : new String[] {"0".repeat(64), null}) {
                try {
                    new CameraTls(wrong).createSocket("127.0.0.1", server.getLocalPort()).close();
                    throw new AssertionError("a camera certificate was accepted without its pin");
                } catch (javax.net.ssl.SSLException refused) {
                    PlaybackFailure why = PlaybackFailure.of(2000, new IOException("open", refused), url);
                    eq("certificate", why.reason, wrong == null ? "self-signed under system trust" : "wrong pin");
                    eq("Live view unavailable\nCamera certificate not trusted", why.caption(false), "certificate caption");
                }
            }
            illegal(() -> new CameraTls("AB".repeat(32)), "upper-case pin");
            // Without a pin a trusted certificate must also name the host the TV dialled.
            KeyStore anchors = KeyStore.getInstance("PKCS12");
            anchors.load(null, null);
            anchors.setCertificateEntry("camera", store.getCertificate("test"));
            TrustManagerFactory managers = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            managers.init(anchors);
            SSLContext trusting = SSLContext.getInstance("TLS");
            trusting.init(null, managers.getTrustManagers(), null);
            try (Socket s = new CameraTls(null, trusting.getSocketFactory()).createSocket("127.0.0.1", server.getLocalPort())) {
                s.getOutputStream().write(1);
                eq(2, s.getInputStream().read(), "trusted certificate naming 127.0.0.1");
            }
            try {
                new CameraTls(null, trusting.getSocketFactory()).createSocket("localhost", server.getLocalPort()).close();
                throw new AssertionError("a trusted certificate for another host was accepted");
            } catch (javax.net.ssl.SSLException refused) {
                eq("certificate", PlaybackFailure.of(2000, refused, "rtsps://localhost/front").reason, "host mismatch");
            }
        }
        eq("tls", PlaybackFailure.of(2000, new IOException("x", new javax.net.ssl.SSLException("Unsupported or unrecognized SSL message")), "rtsps://h/x").reason, "plain RTSP on a TLS URL");
        eq("Secure connection failed", PlaybackFailure.TLS.detail, "tls caption");
        pass("rtsps: CameraTls accepts the pinned certificate, refuses another, and without a pin checks trust and the host name");
    }

    static void videoEnded() throws IOException {
        Fake f = new Fake();
        Playback p = new Playback(f,false);
        long cursor = f.events.latest();
        f.now += 47;
        p.state.firstFrame(p.token);
        p.state.firstFrame(p.token);
        p.state.timeout(p.token);
        check(p.playing && p.releases == 0,"playing despite old timeout");
        p.state.failed(p.token);  // Both onPlayerError and STATE_ENDED take this transition.
        check(!p.playing && p.releases == 1,"still restored and decoder released");
        eq("Live view ended",p.caption,"ended caption");
        List<?> events = f.since(cursor);
        eq(2,events.size(),"one playing then failed");
        Map<?,?> first = (Map<?,?>) events.get(0), last = (Map<?,?>) events.get(1);
        eq("video",first.get("kind"),"kind"); eq("playing",first.get("state"),"first frame");
        eq(47L,first.get("ms"),"time since acceptance");
        eq("failed",last.get("state"),"failed"); eq(true,last.get("after_first_frame"),"after frame");
        check(!last.containsKey("failure"),"an unknown cause adds no failure key");
        state(f,"cam","showing",null);
        f.now += 1000000;
        f.post("unrelated");
        Map<?,?> report = (Map<?,?>)f.cards.status().get("last_camera");
        eq("expired",report.get("reason"),"expiration survives unrelated card");
        eq(47L,report.get("first_frame_ms"),"first frame survives expiry");
        eq("failed_after_frame",report.get("playback"),"failure phase survives expiry");
        check(!report.containsKey("id") && !report.containsKey("url"),"camera summary excludes identifiers");

        f.images.put("sample", bitmap());
        for (boolean liveFirst : List.of(true,false)) {
            Map<String,Object> video = Json.fields("url","rtsp://fixture.invalid/live",
                    "preview",Json.fields("key","sample","timestamp",1));
            CardSpec next = videoSpec(f,video);
            f.cards.post(next);
            f.now += 20;
            f.attach();
            if (!liveFirst) f.cards.media(next,"shown");
            f.now += 70;
            f.cards.videoMedia(next,"playing",false);
            f.cards.delete(next.id);
            report = (Map<?,?>)f.cards.status().get("last_camera");
            eq(liveFirst ? "live_first" : "displayed",report.get("preview"),"preview race");
            eq(20L,report.get("display_ms"),"attach time");
            eq(liveFirst ? null : Long.valueOf(20),report.get("still_ms"),"actual still");
            eq(90L,report.get("first_frame_ms"),"first frame time");
            eq(report,((Map<?,?>)f.since(f.events.latest()-1).get(0)).get("camera"),"final event agrees with poll");
        }
    }

    static void colorAlpha() throws IOException {
        // PLAN-20261209-button-color-alpha T01: every colour takes #AARRGGBB; paired colours turn the alpha into opacity.
        check(Style.validColor("#303A46") && Style.validColor("#99303A46") && Style.validColor("#00000000"), "6 and 8 digits");
        check(!Style.validColor("303A46") && !Style.validColor("#303A4") && !Style.validColor("#1234567")
                && !Style.validColor("#GG000000") && !Style.validColor(null), "bad colours");
        eq(255, Style.alpha("#303A46"), "6 digits are solid");
        eq(128, Style.alpha("#80303A46"), "alpha first");
        eq(0x80123456, Style.scaleAlpha(0xFF123456, 128), "scaleAlpha halves a solid colour");
        eq(0x88123456, Style.scaleAlpha(0x88123456, 255), "scaleAlpha by 255 is exact");
        eq(0x112233, SurfaceStyle.rgb("#80112233"), "rgb reads the last six digits");

        Fake f = new Fake();
        Map<String, Object> drawn = Json.fields("text_color", "#80FFFFFF", "accent", "#CC4FC3F7", "border_color", "#40FFFFFF",
                "button_focus_background", "#66FFFFFF", "chip_focus_background", "#99112233", "title_color", "#B3FFFFFF");
        ok(f.route("POST", "cards", Json.fields("id", "a", "title", "Alpha", "style", drawn, "buttons", List.of(
                Json.fields("id", "x", "label", "X", "style", Json.fields("focus_background", "#4D000000"))))));
        Map<String, Object> look = f.cards.showing().get(0).appearance.fields;
        for (Map.Entry<String, Object> e : drawn.entrySet()) eq(e.getValue(), look.get(e.getKey()), "kept as written: " + e.getKey());
        eq("#4D000000", Settings.object(f.cards.showing().get(0).spec.buttons.get(0).get("style"), "buttons").get("focus_background"),
                "button style kept as written");
        eq(400, f.route("POST", "cards", Json.fields("id", "b", "title", "Bad", "style", Json.fields("text_color", "#FFFFFFF"))).code,
                "7 digits are refused");

        Fake pf = new Fake();
        ok(pf.route("POST", "cards", Json.fields("id", "p", "title", "Paired", "style", Json.fields(
                "background", "#80112233", "opacity", 90, "backdrop_color", "#CC000000", "chip_tooltip_background", "#33000000"))));
        Map<String, Object> paired = pf.cards.showing().get(0).appearance.fields;
        eq("#112233", paired.get("background"), "paired colour stored as #RRGGBB");
        eq(50, paired.get("opacity"), "alpha wins over opacity in the same style");
        eq("#000000", paired.get("backdrop_color"), "backdrop colour");
        eq(60, paired.get("backdrop_opacity"), "backdrop alpha capped at 60");
        eq(20, paired.get("chip_tooltip_opacity"), "tooltip alpha 0x33 is 20%");

        Fake lf = new Fake();
        Map<String, Object> saved = Settings.object(ok(lf.route("PUT", "looks/den", Json.fields("style", Json.fields("background", "#80112233")))).get("look"), "look");
        Map<String, Object> savedStyle = Settings.object(saved.get("style"), "style");
        eq(java.util.Set.of("background", "opacity"), savedStyle.keySet(), "a Look keeps the opacity its alpha set");
        eq("#112233", savedStyle.get("background"), "Look colour as #RRGGBB");
        eq(50, ((Number) savedStyle.get("opacity")).intValue(), "Look opacity from the alpha");
        ok(lf.route("POST", "cards", Json.fields("id", "l", "title", "Layered", "look", "den", "style", Json.fields("opacity", 80))));
        Map<String, Object> layered = lf.cards.showing().get(0).appearance.fields;
        eq(80, layered.get("opacity"), "a card's own opacity still beats its Look's alpha");
        eq("#112233", layered.get("background"), "the Look's colour");

        ok(f.route("PUT", "chips/c", Json.fields("text", "C", "color", "#80FF0000", "on_color", "#66FFB74D",
                "meter", Json.fields("value", 5, "color", "#CC00FF00"))));
        Map<String, Object> chip = f.chips.rows().get(0);
        eq("#80FF0000", chip.get("color"), "chip colour kept");
        eq("#66FFB74D", chip.get("on_color"), "on colour kept");
        eq("#CC00FF00", Settings.object(chip.get("meter"), "meter").get("color"), "meter colour kept");

        ok(f.route("PUT", "settings", at("display.tint_color", "#4D000000")));
        ok(f.route("PUT", "settings", at("display.chip_dock_colors", Json.fields("bottom_right", "#80112233"))));
        eq("#4D000000", f.settings.display().get("tint_color"), "tint colour kept");
        eq("#80112233", f.settings.chipDockColor("bottom_right"), "dock colour kept");
        eq(true, ok(f.route("GET", "status", Json.fields())).get("style_v5"), "style_v5");
        pass("colours: #AARRGGBB on every colour key; background, backdrop and tooltip alpha become their opacity (rounded to 5, backdrop at most 60), layering kept; style_v5");
    }

    static void colorAlphaDraw() {
        // PLAN-20261209-button-color-alpha T02: a colour's alpha multiplies what is drawn in it; 6 digits draw as before
        // (the #RRGGBB results are pinned by the dock and Quick Controls checks above).
        eq(0xFFFFFF, SurfaceStyle.over(0x000000, 0xFFFFFF, 255), "over: solid is the colour");
        eq(0x808080, SurfaceStyle.over(0x000000, 0xFFFFFF, 128), "over: half white on black");
        // The tooltip's adjusting accent: black (any alpha) still falls back to the default blue, as #000000 did before.
        eq(0xFF0284C7, SurfaceStyle.adjustingAccent(0xFF000000, true), "adjusting: solid black accent falls back (light)");
        eq(0xFF4FC3F7, SurfaceStyle.adjustingAccent(0xFF000000, false), "adjusting: solid black accent falls back (dark)");
        eq(0xFF0284C7, SurfaceStyle.adjustingAccent(0x80000000, true), "adjusting: see-through black falls back too");
        eq(0xFF4FC3F7, SurfaceStyle.adjustingAccent(0xFF4FC3F7, true), "adjusting: a solid accent is kept");
        eq(0x804FC3F7, SurfaceStyle.adjustingAccent(0x804FC3F7, false), "adjusting: the accent keeps its alpha");
        eq(0x112233, SurfaceStyle.dockRgb("#80112233", "panel", true, true, null), "dock colour RGB; its alpha is the opacity");
        Map<String, Object> look = Json.fields("border", "thin", "border_color", "#80FFFFFF", "title_color", "#80FFFFFF",
                "background", "#0B0C0F", "button_background", "#80303A46", "button_text_color", "#CCDCE3EA",
                "chip_focus_background", "#4D526579", "chip_focus_border_color", "#80FFFFFF");
        eq(0x3CFFFFFF, SurfaceStyle.dockStrokeColor(0x101216, "panel", true, true, look), "dock stroke 120 * 128/255");
        eq(0x80FFFFFF, SurfaceStyle.dockHeaderInk(0x101216, true, look), "dock title keeps its alpha");
        int[] off = SurfaceStyle.quickControlTileColors(false, false, null, 0x4FC3F7, true, look);
        eq(0x80303A46, off[0], "off tile fill alpha");
        eq(0xCCDCE3EA, off[1], "off tile ink alpha");
        eq(0x4D526579, SurfaceStyle.quickControlTileColors(true, false, null, 0x4FC3F7, true, look)[0], "lit tile Look fill alpha");
        eq(0x66FFB74D, SurfaceStyle.quickControlTileColors(true, false, "#66FFB74D", 0x4FC3F7, true, look)[0], "on_color alpha");
        eq(0x804FC3F7, SurfaceStyle.quickControlTileColors(true, false, null, 0x4FC3F7, 0x80, false, null)[0], "chip colour alpha");
        eq(0xFF4FC3F7, SurfaceStyle.quickControlTileColors(true, false, null, 0x4FC3F7, false, null)[0], "#RRGGBB chip colour solid");
        eq(0x80FFFFFF, SurfaceStyle.quickControlFocusRing(0xFF000000, 0x0B0C0F, true, look), "focus ring alpha");
        eq(0xFF38BDF8, SurfaceStyle.quickControlFocusRing(0xFFFFFFFF, 0x0B0C0F, true, Json.fields("chip_focus_border_color", "#80FFFFFF")),
                "a ring replaced for contrast is solid");
        pass("colour drawing: dock stroke and title, Quick Controls fills, inks and focus ring keep each colour's alpha; over() mixes a see-through tint");
    }

    static void videoLate() {
        Fake f = new Fake();
        Playback old = new Playback(f,false);
        old.state.audioAdvancing(old.token);
        old.state.release();
        Playback fresh = new Playback(f,false);
        fresh.state.audioAdvancing(fresh.token);
        fresh.state.audioAdvancing(fresh.token);
        long start = f.events.latest();
        for (Playback p : List.of(old,fresh)) {
            p.state.firstFrame(old.token);
            p.state.timeout(old.token);
            p.state.audioAdvancing(old.token);
            p.state.failed(old.token);
        }
        old.state.release();
        eq(1,old.releases,"old release once");
        eq(0,fresh.releases,"new decoder untouched");
        eq(0,f.since(start).size(),"no stale receipts");
        fresh.state.failed(fresh.token);
        eq(List.of(old.token+":true",old.token+":false",fresh.token+":true",fresh.token+":false"),f.videoAudio,"balanced distinct owners");
    }

    // PLAN-20261209-rtsp-slow-keyframes: how a card's RTSP setup went reaches last_camera; the first result stays.
    static void videoSetupStatus() {
        Fake f = new Fake();
        CardSpec first = videoSpec(f,Json.fields("url","rtsp://fixture.invalid/live"));
        f.cards.post(first);
        f.attach();
        f.cards.videoSetup(first,new RtspSetup.Result("added",4800,null,true));
        f.cards.videoSetup(first,new RtspSetup.Result("cached",-1,null,false));
        Map<?,?> report = (Map<?,?>)f.cards.status().get("last_camera");
        eq("added",report.get("rtsp_setup"),"setup outcome");
        eq(4800L,report.get("rtsp_setup_ms"),"setup probe time");
        eq(true,report.get("rtsp_audio_dropped"),"setup audio dropped");
        check(!report.containsKey("rtsp_setup_failure"),"no failure for added: " + report);
        f.cards.delete(first.id);
        CardSpec second = new CardSpec(Json.fields("id","cam2","category","camera",
                "video",Json.fields("url","rtsp://fixture.invalid/live")),f.settings);
        f.cards.post(second);
        f.attach();
        f.cards.videoSetup(second,new RtspSetup.Result("failed",10000,"timeout",false));
        report = (Map<?,?>)f.cards.status().get("last_camera");
        eq("failed",report.get("rtsp_setup"),"failed setup outcome");
        eq(10000L,report.get("rtsp_setup_ms"),"failed probe time");
        eq("timeout",report.get("rtsp_setup_failure"),"failed setup reason");
        check(!report.containsKey("rtsp_audio_dropped"),"no audio flag: " + report);
        f.cards.videoSetup(first,new RtspSetup.Result("complete",-1,null,false));
        eq(report,f.cards.status().get("last_camera"),"a deleted card's setup changes nothing");
        System.out.println("PASS camera status: rtsp_setup, its probe time and failure reach last_camera; the first result stays");
    }

    static void videoSound() {
        Fake f = new Fake();
        for (String sound : List.of("on","off")) {
            f.settings.putCategory("camera",Json.fields("style",Json.fields("video_sound",sound)));
            Map<String,Object> video = Json.fields("url","rtsp://fixture.invalid/live");
            eq("off".equals(sound),MediaState.muted(videoSpec(f,video)),"effective category");
            for (boolean muted : List.of(true,false)) {
                video.put("muted",muted);
                eq(muted,MediaState.muted(videoSpec(f,video)),"explicit override");
            }
        }
        Playback p = new Playback(f,true);
        p.state.audioAdvancing(p.token);
        p.state.release();
        check(f.videoAudio.isEmpty(),"muted owns no audio");
    }

    static void buttonBack() {
        Fake f = new Fake();
        CardSpec a = buttonCard(f,"old",null), b = buttonCard(f,"new",null);
        f.cards.back(b,1000);
        f.cards.back(a,1299);
        eq(a,f.cards.focusOwner(),"second path ignored after focus transfers");
        f.cards.back(a,1300);
        state(f,"old","ended","dismissed"); state(f,"new","ended","dismissed");
    }

    static void buttonPaused() {
        Fake f = new Fake();
        CardSpec card = buttonCard(f,"a",null);
        f.playing = true;
        eq(card,f.cards.focusOwner(),"default while playing");
        f.settings.put(Json.fields("display",Json.fields("focus_while_playing",false)));
        check(f.cards.pauseToUseButtons() && f.cards.focusOwner() == null,"restricted");
        f.cards.press(card,0);
        f.playing = false;
        eq(card,f.cards.focusOwner(),"eligible as soon as quiet");
    }

    static void cameraPreview() throws Exception {
        Fake f = new Fake(); f.token=f.issue("test");
        long now = 1800000000;
        Map<String,Object> preview = Json.fields("timestamp", now, "key", "door");
        Map<String,Object> video = Json.fields("url", "rtsp://fixture/live", "preview", preview);
        CardSpec spec = new CardSpec(Json.parse(Json.stringify(Json.fields("video", video))), f.settings);
        eq(now, spec.previewTimestamp, "preview uses source timestamp over JSON");
        eq("door",spec.withId("test").image.get("key"),"key survives instance copy");
        eq(now,spec.silent().previewTimestamp,"stamp survives quiet admission");
        eq(0L,new CardSpec(Json.fields("video",Json.fields("url","rtsp://fixture/live")),f.settings).previewTimestamp,"legacy video");
        check(CardSpec.freshPreview(now-120,now) && CardSpec.freshPreview(now+2,now),"fresh preview boundaries");
        check(!CardSpec.freshPreview(now-121,now) && !CardSpec.freshPreview(now+3,now),"stale and future omitted");
        for (Object invalid : List.of("123",1.5,0,-1,253402300800L))
            error(f.route("POST","cards",Json.fields("video",Json.fields("url","rtsp://fixture/live",
                    "preview",Json.fields("key","door","timestamp",invalid)))),400,"bad video");
        error(f.route("POST","cards",Json.fields("image", Json.fields("key","other"),"video",video)),400,"bad video");
        eq("showing",ok(f.route("POST","cards",Json.fields("video",Json.fields("url","rtsp://fixture/live",
                "preview",Json.fields("url","http://fixture/still","timestamp",now))))).get("state"),"timestamped URL card accepted");
    }

    static void imageRoutes() throws Exception {
        cameraPreview();
        Fake f = new Fake(); f.token=f.issue("test");
        error(run(f.api,stream("PUT /v1/images/.bad HTTP/1.1\r\nContent-Length: 2097153\r\n\r\n")),413,"body too large");
        error(rawImage(f,".bad",new byte[0]),400,"bad key");
        error(rawImage(f,"valid",new byte[0]),400,"empty body");
        error(rawImage(f,"valid",new byte[]{1}),400,"bad image");
        error(f.route("GET","images/.bad",Json.fields()),400,"bad key");
        error(f.route("GET","images/valid",Json.fields()),404,"not cached");
        byte[] png=bitmap();
        Map<String,Object> shape=Json.fields("ok",true,"size",(double) png.length);
        eq(shape,ok(rawImage(f,"valid",png)),"put shape");
        eq(shape,ok(f.route("GET","images/valid",Json.fields())),"get shape");
        long revision=f.images.revision("valid");
        ok(rawImage(f,"valid",png)); check(f.images.revision("valid")>revision,"a new image under the same key counts as changed");
        eq(-1L,f.images.revision("missing"),"no image, no revision");
        f.images.remove("valid");
        eq(-1L,f.images.revision("valid"),"a removed image counts as changed");
        File dir=new File(f.directory,"images");
        deleteTree(dir); check(dir.createNewFile(),"inject cache write failure");
        error(rawImage(f,"another",png),500,"store failed");
        for (Map<String,Object> image : List.of(Json.fields("key",".bad"),Json.fields("url","file:///fixture"),
                Json.fields("data","!"),Json.fields("data",Base64.getEncoder().encodeToString(new byte[1048577])),
                Json.fields("key","valid","url","http://fixture.invalid"), Json.fields("icon","mdi:not-a-herald-icon"),
                Json.fields("icon","mdi:garage-open","key","valid")))
            error(f.route("POST","cards",Json.fields("image",image)),400,"bad image");
        for (Map<String,Object> image : List.of(Json.fields("key","missing"),Json.fields("data","AQ=="))) {
            long cursor=f.events.latest();
            eq("showing",ok(f.route("POST","cards",Json.fields("id","media","image",image))).get("state"),"valid reference admitted");
            List<?> received = f.since(cursor);
            Map<?,?> event = (Map<?,?>) received.get(received.size() - 1);
            eq("card.media",event.get("type"),"async media result");
            eq("image",event.get("kind"),"image result"); eq("failed",event.get("state"),"failed image");
        }
        f.screen=false; f.cards.screen(false);
        long cursor=f.events.latest();
        int attempts=f.imageAttempts.size();
        eq("waiting",ok(f.route("POST","cards",Json.fields("category","alarm","id","wait","image",
                Json.fields("url","https://fixture.invalid/image")))).get("state"),"URL card waits");
        eq(attempts+1,f.imageAttempts.size(),"fetch scheduled at acceptance");
        eq("failed",((Map<?,?>) f.since(cursor).get(0)).get("state"),"fetch fails while waiting");
        f.screen=true; f.cards.screen(true);
        eq(attempts+1,f.imageAttempts.size(),"no retry on wake");
        CardSpec spec=f.cards.showing().get(0).spec;
        f.overlay=false; f.cards.failed(spec);
        state(f,spec.id,"ended","failed");
        error(f.route("POST","cards",Json.fields("title","fixture")),409,"overlay not allowed");
    }

    static AnnounceSpec spec(Fake f, Object... fields) {
        return new AnnounceSpec(Json.fields(fields), f.settings);
    }

    static void announceSource() {
        Fake f = new Fake();
        failure(() -> spec(f), 400, "bad source");
        failure(() -> spec(f, "audio", null, "url", null), 400, "bad source");
        check(spec(f, "url", "https://example.invalid/a").url != null, "URL source");
    }

    static void announceOrder() {
        Fake f = new Fake();
        failure(() -> spec(f, "volume", "loud"), 400, "bad json");
        failure(() -> spec(f, "output", "other"), 400, "bad source");
        failure(() -> spec(f, "clip", "/", "output", "other"), 400, "bad output");
        failure(() -> spec(f, "text", " ", "chime", "clip:/"), 400, "bad key");
        failure(() -> spec(f, "text", " ", "card", null), 400, "text is empty");
        failure(() -> spec(f, "audio", "!abc", "card", null), 400, "bad audio");
        failure(() -> spec(f, "url", "file:///bad", "card", null), 400, "bad url");
        failure(() -> spec(f, "clip", "missing", "card", Json.fields("id", "caller"), "request_id", "/"), 400, "bad card");
        String big = Base64.getEncoder().encodeToString(new byte[2097153]);
        failure(() -> spec(f, "audio", big, "request_id", "/"), 400, "bad request id");
    }

    static void announceVolume() {
        Fake f = new Fake();
        Map<String,Object> config = AnnounceSpec.audioSettings(f.settings);
        eq(70, spec(f,"text","a").volume("tv",config), "TV default");
        eq(50, spec(f,"text","a").volume("speaker",config), "speaker default");
        eq(0, spec(f,"text","a","volume",-2).volume("tv",config), "clamped low");
        eq(100, spec(f,"text","a","volume",101).volume("tv",config), "clamped high");
    }

    static void announceNight() {
        Fake f = new Fake();
        Map<String,Object> config = new LinkedHashMap<>(AnnounceSpec.audioSettings(f.settings));
        AnnounceSpec ordinary = spec(f,"text","a"), urgent = spec(f,"text","a","urgent",true);
        failure(() -> ordinary.checkNight("speaker",true,config), 409, "quiet hours");
        ordinary.checkNight("speaker",false,config);
        ordinary.checkNight("tv",true,config);
        urgent.checkNight("speaker",true,config);
        config.put("speaker_at_night","never");
        failure(() -> urgent.checkNight("speaker",true,config), 409, "quiet hours");
        config.put("speaker_at_night","always");
        ordinary.checkNight("speaker",true,config);
    }

    static void announceErrors() throws Exception {
        Fake f = new Fake();
        Map<String,Object> voice = Json.fields("text","a","request_id","retry");
        f.hasOutput = f.ready = false;
        error(f.route("POST","announce",Json.fields("clip","missing")),404,"not cached");
        error(f.route("POST","announce",voice),409,"output not available");
        f.hasOutput = true;
        error(f.route("POST","announce",voice),503,"speech engine not ready");
        f.ready = true;
        for (int i=0; i<6; i++) ok(f.route("POST","announce",Json.fields("text","a")));
        error(f.route("POST","announce",voice),429,"busy");
        ok(f.route("POST","stop",Json.fields()));
        File tmp = new File(f.directory,"request-ids.json.tmp");
        check(tmp.mkdir(), "block store");
        error(f.route("POST","announce",voice),500,"store failed");
        check(!ok(f.route("POST","announce",voice)).containsKey("duplicate"), "rejections never reserve");
    }

    static void announceText() {
        Fake f = new Fake();
        eq("word", spec(f,"text"," word ").text,"trim");
        eq("x".repeat(500), spec(f,"text","x".repeat(501)).text,"cut");
        eq(499, spec(f,"text","x".repeat(499) + "😀").text.length(),"intact code point");
    }

    static void announceAudio() {
        Fake f = new Fake();
        String exact = Base64.getEncoder().encodeToString(new byte[2097152]);
        eq(2097152,spec(f,"audio",exact.substring(0,8) + " \r\n" + exact.substring(8)).audio.length,"limit inclusive");
        failure(() -> spec(f,"audio",Base64.getEncoder().encodeToString(new byte[2097153])),413,"audio too large");
        failure(() -> spec(f,"audio"," "),400,"bad audio");
    }

    static AnnounceSpec withCard(Fake f, Object... style) {
        return spec(f,"text","a","card",Json.fields("message","shown","style",Json.fields(style)));
    }

    static void announceCard() {
        Fake f = new Fake();
        AnnounceSpec job = withCard(f,"duration",3);
        f.announce(job);
        check(f.cards.rows().isEmpty(), "card hidden on admission");
        f.jobs.start().show(f.cards, 4040);
        f.now += 7039;
        state(f,job.card.id,"showing",null);
        f.now++;
        state(f,job.card.id,"ended","expired");
        AnnounceSpec failed = withCard(f,"duration",10);
        failed.show(f.cards,100);
        failed.endCard(f.cards,"error");
        state(f,failed.card.id,"ended","failed");
    }

    static void announceDuck() {
        Fake f = new Fake();
        eq(null, spec(f,"text","a").focus(() -> { throw new AssertionError(); }),"no focus by default");
        eq("asked",spec(f,"text","a","duck",true).focus(() -> "asked"),"requests focus");
    }

    static Map<String,Object> admit(Fake f, String id) {
        return f.requestIds.admit(id, () -> {}, () -> false, job -> f.admissions++);
    }

    static void announceRepeat() {
        Fake f = new Fake();
        Map<String,Object> initial = admit(f,"retry");
        String job = (String) initial.get("job");
        f.requestIds.state("retry",job,"played");
        f.now += 599999;
        Map<String,Object> repeat = admit(f,"retry");
        eq(job,repeat.get("job"),"original job");
        eq("played",repeat.get("outcome"),"original outcome");
        eq(true,repeat.get("duplicate"),"repeat");
        eq(1,f.admissions,"once");
        f.now++;
        check(!admit(f,"retry").containsKey("duplicate"),"expires at 600 seconds");
    }

    static void announceRace() throws Exception {
        Fake f = new Fake();
        CountDownLatch go = new CountDownLatch(1);
        java.util.concurrent.Callable<Map<String,Object>> send = () -> { go.await(); return admit(f,"race"); };
        FutureTask<Map<String,Object>> one = new FutureTask<>(send), two = new FutureTask<>(send);
        new Thread(one).start();
        new Thread(two).start();
        go.countDown();
        Map<String,Object> a = one.get(5,TimeUnit.SECONDS), b = two.get(5,TimeUnit.SECONDS);
        eq(a.get("job"),b.get("job"),"one reservation");
        check(a.containsKey("duplicate") != b.containsKey("duplicate"),"one duplicate");
        eq(1,f.admissions,"one job");
    }

    static void announceCapacity() {
        Fake f = new Fake();
        for (int i=0; i<256; i++) {
            String id = "id"+i, job = (String) admit(f,id).get("job");
            f.requestIds.state(id,job,"played");
        }
        f.restart();
        failure(() -> admit(f,"full"),429,"too many request ids");
        eq("played",admit(f,"id255").get("outcome"),"persisted outcome");
        admit(f,null);
        f.now += 600000;
        admit(f,"full");
    }

    static void announceLast() throws Exception {
        Fake f = new Fake();
        eq("none",ok(f.route("GET","status",Json.fields())).get("last_audio"),"initial");
        AnnounceSpec clip = spec(f,"clip","sample");
        for (String value : new String[]{"playing sample", clip.played(), spec(f,"text","a").played(),
                spec(f,"audio","YQ==").played(), spec(f,"audio","YQ==").failure("play"),clip.failure("stopped")}) {
            f.lastAudio = value;
            eq(value,ok(f.route("GET","status",Json.fields())).get("last_audio"),"status passthrough");
        }
        eq("played sample",clip.played(),"clip outcome");
        eq("said",spec(f,"text","a").played(),"speech outcome");
        eq("played voice",spec(f,"audio","YQ==").played(),"voice outcome");
        eq("error voice",spec(f,"audio","YQ==").failure("stopped"),"voice error");
    }

    static void announceSound() {
        Fake f = new Fake();
        withCard(f,"sound","invalid but ignored").show(f.cards,1000);
        f.attach();
        eq(0,f.sounds,"no recursive sound");
        check(AnnounceSpec.cardSound("chime",40).chime,"internal chime");
        AnnounceSpec internal = AnnounceSpec.cardSound("clip:note",40);
        eq("note",internal.clip,"internal clip");
        check(!internal.chime,"no extra chime");
    }

    static void announceChime() {
        Fake f = new Fake();
        check(spec(f,"text","a").chime,"default on");
        f.settings.put(Json.fields("audio",Json.fields("chime",false)));
        check(!spec(f,"text","a").chime,"settings default off");
        eq("tone",spec(f,"text","a","chime","clip:tone").chimeKey,"explicit cached chime");
    }

    static void announceLifetime() {
        Fake f = new Fake();
        AnnounceSpec sticky = withCard(f,"duration",0);
        sticky.show(f.cards,1000);
        sticky.endCard(f.cards,"played");
        f.now += 60000;
        state(f,sticky.card.id,"showing",null);
        f.cards.delete(sticky.card.id);
        AnnounceSpec timed = withCard(f,"duration",7);
        timed.show(f.cards,-1);
        f.now += 6999;
        state(f,timed.card.id,"showing",null);
        f.now++;
        state(f,timed.card.id,"ended","expired");
    }

    static void announcePrecedence() throws Exception {
        Fake f = new Fake();
        Map<String,Object> doc = Json.fields("text","a","request_id","one");
        String job = (String) ok(f.route("POST","announce",doc)).get("job");
        for (int i=1; i<256; i++) admit(f,"id"+i);
        while (!f.jobs.full()) f.jobs.add(spec(f,"text","b"));
        f.hasOutput = f.ready = false;
        for (String source : List.of("clip","text"))
            eq(job,ok(f.route("POST","announce",Json.fields(source,"missing","request_id","one"))).get("job"),"known id first");
        f.hasOutput = f.ready = true;
        error(f.route("POST","announce",Json.fields("text","a","request_id","new")),429,"too many request ids");
    }

    static void announceRecovery() {
        Fake f = new Fake();
        String queued = (String) admit(f,"queued").get("job"), playing = (String) admit(f,"playing").get("job");
        f.requestIds.state("playing",playing,"playing");
        eq("playing",admit(f,"playing").get("outcome"),"in progress");
        f.restart();
        check(!queued.equals(admit(f,"queued").get("job")),"queued released");
        Map<String,Object> duplicate = admit(f,"playing");
        eq(playing,duplicate.get("job"),"same interrupted job");
        eq("interrupted",duplicate.get("outcome"),"interrupted on restart");
        f.restart();
        eq("interrupted",admit(f,"playing").get("outcome"),"durable recovery");
        eq(3,f.admissions,"no replay");
    }

    static void announceStore() throws Exception {
        Fake f = new Fake();
        File journal = new File(f.directory,"request-ids.json");
        check(journal.mkdir(), "rename must fail");
        failure(() -> admit(f,"new"),500,"store failed");
        eq(0,f.admissions,"no admission");
        check(!new File(f.directory,"request-ids.json.tmp").exists(), "temporary journal removed");
        check(journal.delete(),"repair destination");
        Map<String,Object> reply = f.requestIds.admit("new", () -> {}, () -> false, job -> {
            try { check(Files.readString(journal.toPath()).contains(job), "committed before enqueue"); }
            catch (IOException e) { throw new AssertionError(e); }
        });
        check(!reply.containsKey("duplicate"),"failed reservation rolled back");
    }

    static void announceClips() throws Exception {
        Fake f = new Fake();
        String token = bearer(f.issue("fixture"));
        String path = "/v1/clips/" + "a".repeat(154) + ".tmp-1";
        error(f.request("GET",path+"x",token,""),400,"bad key");
        error(f.request("GET",path,token,""),404,"not cached");
        error(f.request("PUT",path,token,""),400,"empty body");
        eq(4.0,ok(f.request("PUT",path,token,"data")).get("size"),"put size");
        eq(4.0,ok(f.request("GET",path,token,"")).get("size"),"get size");
        eq(1,f.clips.count(),"valid key with old temporary marker counts");
        for (int i=0; i<200; i++) f.clips.put("clip"+i,new byte[]{1});
        eq(200,f.clips.count(),"200 clip cap");
    }

    static void announceStop() throws Exception {
        Fake f = new Fake();
        AnnounceSpec current = withCard(f,"duration",0);
        f.announce(current);
        f.jobs.start().show(f.cards,0);
        f.announce(spec(f,"text","queued"));
        ok(f.route("POST","stop",Json.fields()));
        state(f,current.card.id,"ended","cleared");
        check(!f.jobs.busy() && f.jobs.start() == null,"queue drained");
    }

    static final class Reply {
        int code;
        String body;
    }

    /** Runs Api.handle and checks the response's form: status line, three headers, a JSON body. */
    static Reply run(Api api, InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        api.handle(in, out);
        Reply r = parseResponse(out);
        Map<String, Object> json = Json.parse(r.body);
        eq(r.code == 200, json.get("ok"), "ok matches the status");
        if (r.code != 200) check(json.get("error") instanceof String, "an error string");
        return r;
    }

    static Reply parseResponse(ByteArrayOutputStream out) {
        byte[] all = out.toByteArray();
        String text = new String(all, StandardCharsets.ISO_8859_1);
        int split = text.indexOf("\r\n\r\n");
        check(split > 0, "a response head");
        String[] head = text.substring(0, split).split("\r\n");
        byte[] body = Arrays.copyOfRange(all, split + 4, all.length);
        Map<String, String> headers = new LinkedHashMap<>();
        for (int i = 1; i < head.length; i++) {
            int colon = head[i].indexOf(": ");
            headers.put(head[i].substring(0, colon), head[i].substring(colon + 2));
        }
        Reply r = new Reply();
        String[] status = head[0].split(" ", 3);
        eq("HTTP/1.1", status[0], "status line");
        r.code = Integer.parseInt(status[1]);
        eq(Http.reason(r.code), status[2], "reason phrase");
        eq("application/json", headers.get("Content-Type"), "Content-Type");
        eq(String.valueOf(body.length), headers.get("Content-Length"), "Content-Length");
        eq("close", headers.get("Connection"), "Connection");
        r.body = new String(body, StandardCharsets.UTF_8);
        return r;
    }

    static void error(Reply r, int code, String error) {
        eq(code, r.code, "error status");
        eq(error, Json.parse(r.body).get("error"), "error message");
    }

    /** Counts what is read. */
    static class Counting extends InputStream {
        final byte[] data;
        int pos;
        long bytes;
        int calls;

        Counting(byte[] data) {
            this.data = data;
        }

        @Override public int read() {
            calls++;
            if (pos >= data.length) return -1;
            bytes++;
            return data[pos++] & 0xff;
        }

        @Override public int read(byte[] b, int off, int len) {
            calls++;
            if (len == 0) return 0;
            if (pos >= data.length) return -1;
            int n = Math.min(len, Math.min(chunk(), data.length - pos));
            System.arraycopy(data, pos, b, off, n);
            pos += n;
            bytes += n;
            return n;
        }

        int chunk() {
            return Integer.MAX_VALUE;
        }
    }

    /** Delivers at most size bytes per read, as a slow network does. */
    static final class Pieces extends Counting {
        final int size;

        Pieces(byte[] data, int size) {
            super(data);
            this.size = size;
        }

        @Override int chunk() {
            return size;
        }
    }

    interface Action {
        void run() throws IOException;
    }

    static void badRequest(Action a, String what) {
        try {
            a.run();
        } catch (Http.BadRequest e) {
            return;
        } catch (IOException e) {
            throw new AssertionError(what + ": wrong exception " + e);
        }
        throw new AssertionError(what + ": accepted");
    }

    static void rejects(Runnable r, String what) {
        try {
            r.run();
        } catch (IllegalArgumentException e) {
            return;
        }
        throw new AssertionError(what + ": accepted");
    }

    static void age(ClipStore s, String key, long when) {
        check(s.file(key).setLastModified(when), "set last-modified of " + key);
    }

    static List<String> sorted(String[] names) {
        List<String> l = new ArrayList<>(Arrays.asList(names));
        l.sort(null);
        return l;
    }

    static void cameraReliability071() {
        // Audio error classification & video decoder error classification
        check(MediaState.isAudioError(5001, null), "audio track init error");
        check(MediaState.isAudioError(5004, null), "audio offload init error");
        check(MediaState.isAudioError(4003, "MediaCodecAudioRenderer"), "audio renderer decoding error");
        check(!MediaState.isAudioError(4003, "MediaCodecVideoRenderer"), "video renderer is not audio");
        check(MediaState.isVideoDecoderError(4001, null), "decoder init error");
        check(MediaState.isVideoDecoderError(4002, null), "decoder query error");
        check(MediaState.isVideoDecoderError(4005, null), "decoder format unsupported");
        check(MediaState.isVideoDecoderError(7000, null), "frame processor init error");
        check(MediaState.isVideoDecoderError(7001, null), "frame processor error");
        check(MediaState.isVideoDecoderError(1003, "androidx.media3.exoplayer.mediacodec.MediaCodecRenderer$DecoderInitializationException"), "timeout with mediacodec cause");
        check(!MediaState.isVideoDecoderError(1003, "java.net.SocketTimeoutException"), "network timeout is not decoder error");
        check(!MediaState.isVideoDecoderError(2001, null), "network error is not decoder error");
        check(MediaState.fallbackSoftwareCodecNames("video/avc").contains("OMX.google.h264.decoder"), "h264 software fallback");
        check(MediaState.fallbackSoftwareCodecNames("video/hevc").contains("c2.android.hevc.decoder"), "hevc software fallback");
        check(MediaState.fallbackSoftwareCodecNames("audio/mp4a-latm").isEmpty(), "non-video has no sw video fallback");

        // Buffer durations & decoder policy resolution
        int[] defBuf = MediaState.bufferDurations(null);
        check(defBuf[0] == 500 && defBuf[1] == 2000 && defBuf[2] == 250 && defBuf[3] == 500, "default low-latency buffer");
        int[] customBuf = MediaState.bufferDurations(500);
        check(customBuf[2] == 500 && customBuf[3] == 1000 && customBuf[0] >= customBuf[3] && customBuf[1] >= customBuf[0], "500ms buffer invariant");
        int[] clampedLo = MediaState.bufferDurations(10);
        check(clampedLo[2] == 100 && clampedLo[0] >= clampedLo[3] && clampedLo[1] >= clampedLo[0], "clamped low buffer");
        int[] clampedHi = MediaState.bufferDurations(99999);
        check(clampedHi[2] == 10000 && clampedHi[0] >= clampedHi[3] && clampedHi[1] >= clampedHi[0], "clamped high buffer");
        eq("software", MediaState.resolveDecoder(Json.fields("decoder", "software"), "hardware"), "video decoder overrides tv");
        eq("hardware", MediaState.resolveDecoder(Json.fields("url", "rtsp://a/b"), "hardware"), "tv decoder fallback");
        eq("auto", MediaState.resolveDecoder(null, null), "auto default decoder");

        // PlaybackFailure Reolink NVR fmtp & frame processor & audio codes
        PlaybackFailure fmtp = PlaybackFailure.of(3001, new IllegalArgumentException("missing attribute fmtp"), "rtsp://nvr/sub");
        eq("format", fmtp.reason, "fmtp reason");
        eq("Stream is missing its video setup", fmtp.detail, "fmtp detail");
        eq("decode", PlaybackFailure.of(7000, new RuntimeException("vfp"), "rtsp://a/b").reason, "vfp decode failure");
        eq("audio", PlaybackFailure.of(5001, new RuntimeException("sink"), "rtsp://a/b").reason, "audio failure");

        // Settings display.video_decoder validation
        Fake f = new Fake();
        eq("auto", f.settings.videoDecoder(), "default video_decoder");
        f.settings.put(Json.fields("display", Json.fields("video_decoder", "software")));
        eq("software", f.settings.videoDecoder(), "set software video_decoder");
        boolean rejectedDecoder = false;
        try { f.settings.put(Json.fields("display", Json.fields("video_decoder", "gpu"))); }
        catch (Settings.Invalid invalid) { rejectedDecoder = true; }
        check(rejectedDecoder, "invalid video_decoder rejected");

        // CardSpec & MonitorSpec mjpeg, snapshot, decoder, buffer_ms
        CardSpec mjpegSpec = videoSpec(f, Json.fields("mjpeg", "http://cam.local/mjpg", "decoder", "software", "buffer_ms", 500));
        check(CardSpec.imageStream(mjpegSpec) && !CardSpec.web(mjpegSpec), "mjpeg spec recognized");
        eq("software", mjpegSpec.video.get("decoder"), "decoder preserved");
        eq(500, mjpegSpec.video.get("buffer_ms"), "buffer_ms preserved");
        CardSpec snapSpec = videoSpec(f, Json.fields("snapshot", "https://cam.local/snap.jpg"));
        check(CardSpec.imageStream(snapSpec), "snapshot spec recognized");
        failure(() -> videoSpec(f, Json.fields("mjpeg", "rtsp://cam.local/mjpg")), 400, "bad video");
        failure(() -> videoSpec(f, Json.fields("mjpeg", "http://cam.local/a", "url", "rtsp://cam.local/b")), 400, "bad video");
        failure(() -> videoSpec(f, Json.fields("url", "rtsp://cam.local/a", "buffer_ms", 50)), 400, "bad video");
        failure(() -> videoSpec(f, Json.fields("url", "rtsp://cam.local/a", "decoder", "bogus")), 400, "bad video");
        MonitorSpec mon = new MonitorSpec(Json.fields("preload", "all", "streams", List.of(
                Json.fields("url", "rtsp://cam.local/1"),
                Json.fields("mjpeg", "http://cam.local/2"),
                Json.fields("snapshot", "http://cam.local/3"))), f.settings);
        check(!mon.wantsWarm(0, 1, 1) && !mon.wantsWarm(0, 1, 2), "mjpeg and snapshot are not preloaded");

        // MonitorSpec stream field allowlist parity: fallback, tls_insecure, push, and unknown field rejection.
        String monBackup = "http://cam.local/backup.mjpg";
        MonitorSpec monFallback = new MonitorSpec(Json.fields("streams", List.of(
                Json.fields("url", "rtsp://cam.local/1", "fallback", Json.fields("mjpeg", monBackup)),
                Json.fields("url", "rtsp://cam.local/2", "tls_insecure", true),
                Json.fields("url", "rtsp://cam.local/3", "push", Json.fields("key", "cam3")))), f.settings);
        eq(Json.fields("mjpeg", monBackup), monFallback.streams.get(0).video.get("fallback"),
                "MonitorSpec preserves stream fallback object");
        eq("rtsp://cam.local/2", monFallback.streams.get(1).video.get("url"),
                "MonitorSpec passes tls_insecure through to CardSpec");
        eq("rtsp://cam.local/3", monFallback.streams.get(2).video.get("url"),
                "MonitorSpec passes push through to CardSpec consistently with CardSpec");
        MonitorSpec wallFallback = new MonitorSpec(Json.fields("mode", "wall", "streams", List.of(
                Json.fields("url", "rtsp://cam.local/1", "fallback", Json.fields("mjpeg", monBackup)),
                Json.fields("url", "rtsp://cam.local/2"))), f.settings);
        eq(Json.fields("mjpeg", monBackup), wallFallback.streams.get(0).wall.get(0).video.get("fallback"),
                "MonitorSpec wall preserves cell stream fallback");
        failure(() -> new MonitorSpec(Json.fields("streams", List.of(
                Json.fields("url", "rtsp://cam.local/1", "fallback", Json.fields("snapshot", monBackup)))), f.settings),
                400, "bad video");
        failure(() -> new MonitorSpec(Json.fields("streams", List.of(
                Json.fields("push", Json.fields("key", "cam1")))), f.settings),
                400, "bad video");
        failure(() -> new MonitorSpec(Json.fields("streams", List.of(
                Json.fields("url", "rtsp://cam.local/1", "unknown_field", true))), f.settings),
                400, "bad streams");

        // WebRtcSessions credential splitting, origin, Basic auth, shared wall origin, slot routing
        String[] split = WebRtcSessions.splitUrlCredentials("http://admin:p%40ss+1@192.0.2.5:1984/api/webrtc?src=front");
        eq("http://192.0.2.5:1984/api/webrtc?src=front", split[0], "stripped whep url");
        eq("admin:p@ss+1", split[1], "decoded whep creds keeping +");
        eq("http://192.0.2.5:1984/", WebRtcSessions.originOf("http://admin:pw@192.0.2.5:1984/api/webrtc?src=front"), "whep origin without creds");
        eq("http://herald.invalid/", WebRtcSessions.originOf("rtsp://192.0.2.5/live"), "non-http origin fallback");
        check(WebRtcSessions.basicAuth("user:pass").equals("Basic dXNlcjpwYXNz"), "basic auth header");
        eq("", WebRtcSessions.basicAuth(null), "null basic auth");
        check(WebRtcSessions.sameOrigin("http://192.0.2.5:1984/session/1", "http://u:p@192.0.2.5:1984/api/webrtc?src=a"), "sameOrigin ignores creds");
        String tok1 = "1~abcdefghijklmnopqrstuv", tok2 = "1~wxyzabcdefghijklmnopqr";
        CardSpec w1 = videoSpec(f, Json.fields("webrtc", Json.fields("token", tok1)));
        CardSpec w2 = videoSpec(f, Json.fields("webrtc", Json.fields("token", tok2)));
        CardSpec whepA1 = videoSpec(f, Json.fields("whep", "http://u:p@192.0.2.5:1984/api/webrtc?src=a"));
        CardSpec whepA2 = videoSpec(f, Json.fields("whep", "http://192.0.2.5:1984/api/webrtc?src=b"));
        CardSpec whepB = videoSpec(f, Json.fields("whep", "http://192.0.2.6:1984/api/webrtc?src=c"));
        CardSpec rtsp = videoSpec(f, Json.fields("url", "rtsp://192.0.2.5/a"));
        eq(null, WebRtcSessions.sharedWallOrigin(List.of(w1)), "single cell not shared");
        eq(null, WebRtcSessions.sharedWallOrigin(List.of(w1, rtsp)), "mixed rtsp+webrtc not shared");
        eq(null, WebRtcSessions.sharedWallOrigin(List.of(whepA1, whepB)), "two whep origins not shared");
        eq("http://herald.invalid/", WebRtcSessions.sharedWallOrigin(List.of(w1, w2)), "all brokered shares herald.invalid");
        eq("http://192.0.2.5:1984/", WebRtcSessions.sharedWallOrigin(List.of(whepA1, whepA2)), "same whep origin shared");
        eq("http://192.0.2.5:1984/", WebRtcSessions.sharedWallOrigin(List.of(w1, whepA1)), "brokered+whep shares whep origin");
        eq("answerSlot(2,7,\"v=0\")", WebRtcSessions.routeSlot(2, 7, "answer(\"v=0\")"), "routeSlot answer");
        eq("candidateSlot(1,9,{\"candidate\":\"x\"})", WebRtcSessions.routeSlot(1, 9, "candidate({\"candidate\":\"x\"})"), "routeSlot candidate");
        eq("remoteErrorSlot(0,3,\"fail\")", WebRtcSessions.routeSlot(0, 3, "remoteError(\"fail\")"), "routeSlot remoteError");

        // MjpegParser: content-type classification, surelyVideoUrl, boundary extraction, EXIF FF D9 safety, raw fallback
        eq(MjpegParser.Kind.MJPEG, MjpegParser.kindOf("multipart/x-mixed-replace; boundary=--frame"), "mjpeg kind");
        eq(MjpegParser.Kind.IMAGE, MjpegParser.kindOf("image/jpeg; charset=binary"), "image kind");
        eq(MjpegParser.Kind.VIDEO, MjpegParser.kindOf("application/vnd.apple.mpegurl"), "hls video kind");
        check(MjpegParser.surelyVideoUrl("rtsp://1.2.3.4/a") && MjpegParser.surelyVideoUrl("http://ha:8123/api/hls/1/master_playlist.m3u8?x=1"), "video urls skip probe");
        check(!MjpegParser.surelyVideoUrl("http://192.0.2.10:81/mjpg/front") && !MjpegParser.surelyVideoUrl("http://ha:8123/api/camera_proxy_stream/camera.a"), "mjpeg urls probed");
        eq("frame", MjpegParser.extractBoundary("multipart/x-mixed-replace; boundary=\"--frame\""), "boundary normalized");
        // Multipart with Content-Length containing embedded FF D9 (EXIF thumbnail end) fed 1 byte at a time
        byte[] jpegWithExif = new byte[]{(byte) 0xFF, (byte) 0xD8, 0x01, (byte) 0xFF, (byte) 0xD9, 0x02, (byte) 0xFF, (byte) 0xD9};
        byte[] hdr = ("--frame\r\nContent-Type: image/jpeg\r\nContent-Length: " + jpegWithExif.length + "\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1);
        byte[] stream1 = concat(hdr, jpegWithExif);
        MjpegParser clParser = new MjpegParser("frame");
        List<byte[]> out1 = new ArrayList<>();
        for (int i = 0; i < stream1.length; i++) out1.addAll(clParser.feed(new byte[]{stream1[i]}, 1));
        eq(1, out1.size(), "content-length parsed 1 frame");
        check(Arrays.equals(jpegWithExif, out1.get(0)), "content-length kept embedded FF D9 intact");
        // Multipart without Content-Length (boundary-delimited) also preserves embedded FF D9
        byte[] noCl = concat(concat("--b\r\nContent-Type: image/jpeg\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1), jpegWithExif),
                "\r\n--b\r\n".getBytes(StandardCharsets.ISO_8859_1));
        List<byte[]> out2 = new MjpegParser("b").feed(noCl, noCl.length);
        eq(1, out2.size(), "boundary-delimited parsed 1 frame");
        check(Arrays.equals(jpegWithExif, out2.get(0)), "boundary-delimited kept embedded FF D9 intact");
        // Raw SOI/EOI fallback when no boundary
        byte[] rawJpeg = new byte[]{0x00, (byte) 0xFF, (byte) 0xD8, 0x11, 0x22, (byte) 0xFF, (byte) 0xD9, 0x00};
        List<byte[]> out3 = new MjpegParser(null).feed(rawJpeg, rawJpeg.length);
        eq(1, out3.size(), "raw jpeg parsed 1 frame");
        check(out3.get(0).length == 6 && (out3.get(0)[0] & 0xFF) == 0xFF && (out3.get(0)[5] & 0xFF) == 0xD9, "raw jpeg bytes");

        // MjpegParser edge cases: >8KB first chunk valid multipart stays multipart & keeps embedded FF D9
        byte[] bigPayload = new byte[10_000];
        bigPayload[0] = (byte) 0xFF; bigPayload[1] = (byte) 0xD8;
        bigPayload[500] = (byte) 0xFF; bigPayload[501] = (byte) 0xD9; // embedded EXIF EOI
        bigPayload[9998] = (byte) 0xFF; bigPayload[9999] = (byte) 0xD9;
        byte[] bigStream = concat(("--frame\r\nContent-Type: image/jpeg\r\nContent-Length: " + bigPayload.length + "\r\n\r\n")
                .getBytes(StandardCharsets.ISO_8859_1), bigPayload);
        List<byte[]> outBig = new MjpegParser("frame").feed(bigStream, bigStream.length);
        eq(1, outBig.size(), ">8KB first chunk multipart yields 1 frame");
        check(Arrays.equals(bigPayload, outBig.get(0)), ">8KB first chunk preserves embedded FF D9");

        // MjpegParser edge case: declared boundary omitted "--" (>8KB without "--frame") falls back to raw SOI/EOI
        byte[] noDashHeader = ("frame\r\nContent-Type: image/jpeg\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1);
        byte[] noDashJpeg = new byte[9_000];
        noDashJpeg[0] = (byte) 0xFF; noDashJpeg[1] = (byte) 0xD8;
        noDashJpeg[8998] = (byte) 0xFF; noDashJpeg[8999] = (byte) 0xD9;
        byte[] noDashStream = concat(noDashHeader, noDashJpeg);
        List<byte[]> outNoDash = new MjpegParser("frame").feed(noDashStream, noDashStream.length);
        eq(1, outNoDash.size(), "missing -- boundary falls back to SOI/EOI");
        eq(9_000, outNoDash.get(0).length, "missing -- boundary frame length");

        // MjpegParser edge case: parts with empty headers (--b\r\n\r\n<JPEG>) and headerless (--b\r\n<JPEG>)
        byte[] tinyJpeg = new byte[]{(byte) 0xFF, (byte) 0xD8, 0x33, (byte) 0xFF, (byte) 0xD9};
        byte[] emptyHdrs = concat(concat(concat("--b\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1), tinyJpeg),
                concat("\r\n--b\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1), tinyJpeg)),
                concat(concat("\r\n--b\r\n".getBytes(StandardCharsets.ISO_8859_1), tinyJpeg),
                        "\r\n--b\r\n".getBytes(StandardCharsets.ISO_8859_1)));
        List<byte[]> outEmptyHdrs = new MjpegParser("b").feed(emptyHdrs, emptyHdrs.length);
        eq(3, outEmptyHdrs.size(), "empty-header and headerless parts yield all 3 frames");

        // MjpegParser edge case: Content-Length overstated by +3..+14 bytes (including straddling
        // --myboundary across 1-byte, 7-byte, and full-buffer reads) recovers all 10 frames exact.
        for (int overBy : new int[] {3, 5, 11, 12, 13, 14, 20}) {
            java.io.ByteArrayOutputStream overStream = new java.io.ByteArrayOutputStream();
            for (int i = 0; i < 10; i++) {
                byte[] h = ("--myboundary\r\nContent-Type: image/jpeg\r\nContent-Length: " + (tinyJpeg.length + overBy) + "\r\n\r\n")
                        .getBytes(StandardCharsets.ISO_8859_1);
                overStream.write(h, 0, h.length);
                overStream.write(tinyJpeg, 0, tinyJpeg.length);
                byte[] crlf = "\r\n".getBytes(StandardCharsets.ISO_8859_1);
                overStream.write(crlf, 0, crlf.length);
            }
            byte[] tail = "--myboundary\r\n".getBytes(StandardCharsets.ISO_8859_1);
            overStream.write(tail, 0, tail.length);
            byte[] overBytes = overStream.toByteArray();
            for (int step : new int[] {1, 7, overBytes.length}) {
                MjpegParser p = new MjpegParser("myboundary");
                List<byte[]> got = new ArrayList<>();
                for (int off = 0; off < overBytes.length; off += step) {
                    int n = Math.min(step, overBytes.length - off);
                    byte[] chunk = new byte[n];
                    System.arraycopy(overBytes, off, chunk, 0, n);
                    got.addAll(p.feed(chunk, n));
                }
                eq(10, got.size(), "overstated CL +" + overBy + " step=" + step + " recovers all 10 frames");
                for (int i = 0; i < got.size(); i++) {
                    check(java.util.Arrays.equals(tinyJpeg, got.get(i)),
                            "overstated CL +" + overBy + " step=" + step + " frame " + i + " exact");
                }
            }
        }

        // MediaState.releaseAudio releases held audio claim on mutedRetry without affecting newer generations
        Fake af = new Fake();
        Playback pb = new Playback(af, false);
        pb.state.audioAdvancing(pb.token);
        eq(List.of(pb.token + ":true"), af.videoAudio, "unmuted audioAdvancing claims audio");
        pb.state.releaseAudio(pb.token + 99);
        eq(List.of(pb.token + ":true"), af.videoAudio, "stale token does not release audio");
        pb.state.releaseAudio(pb.token);
        eq(List.of(pb.token + ":true", pb.token + ":false"), af.videoAudio, "matching token releases audio");
        pb.state.releaseAudio(pb.token);
        eq(2, af.videoAudio.size(), "second releaseAudio is idempotent");
        pb.state.release();
        eq(2, af.videoAudio.size(), "final release does not double-release audio");

        // Shared WebRTC wall geometry: every tile lands squarely on its laid-out native WallGrid cell
        // across all n=1..9 in compact (cols*16 : rows*9), fullscreen (1920x1080), and non-16:9 grids.
        int screenW = 1920, screenH = 1080;
        for (int n = 1; n <= 9; n++) {
            int cols = CardFrame.wallColumns(n), rows = CardFrame.wallRows(n);
            int compactW = cols <= 2 ? 614 : 920;
            int compactH = Math.max(1, Math.round(compactW * (rows * 9f) / (cols * 16f)));
            int[][] sizes = {{compactW, compactH}, {screenW, screenH}, {1000, 400}, {400, 1000}};
            for (int[] sz : sizes) {
                int gw = sz[0], gh = sz[1];
                int gap = Math.round(Math.min(gw, gh) * .01f);
                int[] box = CardFrame.wallBox(n, gw, gh);
                int slotW = (gw - gap * (cols - 1)) / cols;
                int slotH = (gh - gap * (rows - 1)) / rows;
                float scale = CardFrame.wallSharedScale(gw, gh, screenW, screenH);
                List<double[]> fracs = CardFrame.wallSharedTileFractions(n, gw, gh, screenW, screenH);
                eq(n, fracs.size(), "wall tile fraction count for n=" + n);
                for (int i = 0; i < n; i++) {
                    int col = i % cols, row = i / cols;
                    int expectX = col * (slotW + gap) + (slotW - box[0]) / 2;
                    int expectY = row * (slotH + gap) + (slotH - box[1]) / 2;
                    double[] r = fracs.get(i);
                    double gotX = r[0] * scale * screenW;
                    double gotY = r[1] * scale * screenH;
                    double gotW = r[2] * scale * screenW;
                    double gotH = r[3] * scale * screenH;
                    check(Math.abs(gotX - expectX) < 0.01 && Math.abs(gotY - expectY) < 0.01,
                            "shared wall tile origin matches cell n=" + n + " i=" + i + " grid=" + gw + "x" + gh);
                    check(Math.abs(gotW - box[0]) < 0.01 && Math.abs(gotH - box[1]) < 0.01,
                            "shared wall tile size matches 16:9 cell n=" + n + " i=" + i + " grid=" + gw + "x" + gh);
                    check(r[0] >= 0 && r[1] >= 0 && r[0] + r[2] <= 1.0001 && r[1] + r[3] <= 1.0001,
                            "shared wall tile within WebView bounds n=" + n + " i=" + i + " grid=" + gw + "x" + gh);
                }
            }
        }
    }

    static void mediaHeaders() throws Exception {
        Settings settings = new Fake().settings;
        Map<String, Object> validHeaders = Json.fields("Authorization", "Bearer tok-123", "X-API-Key", "k-456");

        // (a) Valid bearer and custom headers accepted on image.url, video.mjpeg, video.snapshot, video.preview.url, and MonitorSpec single/wall.
        CardSpec imgCard = new CardSpec(Json.fields("title", "Img",
                "image", Json.fields("url", "http://cam.invalid/pic.jpg", "headers", validHeaders)), settings);
        eq("Bearer tok-123", RequestHeaders.of(imgCard.image).get("Authorization"), "image.url Authorization");
        eq("k-456", RequestHeaders.of(imgCard.image).get("X-API-Key"), "image.url X-API-Key");

        CardSpec mjpegCard = new CardSpec(Json.fields("title", "Mjpeg",
                "video", Json.fields("mjpeg", "http://cam.invalid/stream", "headers", validHeaders)), settings);
        eq("Bearer tok-123", RequestHeaders.of(mjpegCard.video).get("Authorization"), "video.mjpeg Authorization");

        CardSpec snapCard = new CardSpec(Json.fields("title", "Snap",
                "video", Json.fields("snapshot", "http://cam.invalid/snap.jpg", "headers", validHeaders)), settings);
        eq("k-456", RequestHeaders.of(snapCard.video).get("X-API-Key"), "video.snapshot X-API-Key");

        long now = System.currentTimeMillis() / 1000;
        CardSpec previewCard = new CardSpec(Json.fields("title", "Preview",
                "video", Json.fields("mjpeg", "http://cam.invalid/stream",
                        "preview", Json.fields("timestamp", now, "url", "http://cam.invalid/prev.jpg", "headers", validHeaders))),
                settings);
        eq("Bearer tok-123", RequestHeaders.of(previewCard.image).get("Authorization"), "video.preview.url Authorization");

        MonitorSpec singleMon = new MonitorSpec(Json.fields("id", "m1",
                "streams", List.of(Json.fields("mjpeg", "http://cam.invalid/m1", "headers", validHeaders))), settings);
        eq("Bearer tok-123", RequestHeaders.of(singleMon.streams.get(0).video).get("Authorization"), "monitor single mjpeg headers");

        MonitorSpec wallMon = new MonitorSpec(Json.fields("id", "w1", "mode", "wall",
                "streams", List.of(
                        Json.fields("mjpeg", "http://cam.invalid/a", "headers", validHeaders),
                        Json.fields("snapshot", "http://cam.invalid/b", "headers", Json.fields("X-API-Key", "wall-k")))),
                settings);
        eq("Bearer tok-123", RequestHeaders.of(wallMon.streams.get(0).wall.get(0).video).get("Authorization"), "monitor wall cell 0 headers");
        eq("wall-k", RequestHeaders.of(wallMon.streams.get(0).wall.get(1).video).get("X-API-Key"), "monitor wall cell 1 headers");

        // (b) Headers rejected on non-URL image sources and non-mjpeg/snapshot video sources.
        for (Map<String, Object> badImg : List.of(
                Json.fields("key", "snap1", "headers", validHeaders),
                Json.fields("data", Base64.getEncoder().encodeToString(new byte[]{1, 2, 3}), "headers", validHeaders),
                Json.fields("icon", "mdi:bell", "headers", validHeaders))) {
            try {
                new CardSpec(Json.fields("title", "Bad", "image", badImg), settings);
                check(false, "expected bad image for " + badImg.keySet());
            } catch (Api.Failure f) {
                eq(400, f.status, "bad image code");
                eq("bad image", f.getMessage(), "bad image reason");
            }
        }
        for (Map<String, Object> badVid : List.of(
                Json.fields("url", "rtsp://cam.invalid/stream", "headers", validHeaders),
                Json.fields("whep", "http://cam.invalid/whep", "headers", validHeaders),
                Json.fields("webrtc", Json.fields("token", "1~abcdefghijklmnopqrstuvwxyz"), "headers", validHeaders),
                Json.fields("mjpeg", "http://cam.invalid/m", "preview", Json.fields("timestamp", now, "key", "k1", "headers", validHeaders)))) {
            try {
                new CardSpec(Json.fields("title", "BadVid", "video", badVid), settings);
                check(false, "expected bad video for " + badVid.keySet());
            } catch (Api.Failure f) {
                eq(400, f.status, "bad video code");
                eq("bad video", f.getMessage(), "bad video reason");
            }
        }

        // (c) Bounds, case-insensitive duplicates, forbidden names, and control/non-ASCII values.
        Map<String, Object> nine = new LinkedHashMap<>();
        for (int i = 0; i < 9; i++) nine.put("X-H-" + i, "v");
        for (Object badHeaders : List.of(
                "not-a-map",
                nine,
                Json.fields("A".repeat(65), "v"),
                Json.fields("Bad Name", "v"),
                Json.fields("X-Long", "v".repeat(2049)),
                Json.fields("X-A", "a".repeat(2048), "X-B", "b".repeat(2048)), // total > 4096
                Json.fields("Authorization", "Bearer a", "authorization", "Bearer b"),
                Json.fields("X-CR", "abc\rdef"),
                Json.fields("X-LF", "abc\ndef"),
                Json.fields("X-NUL", "abc\0def"),
                Json.fields("X-DEL", "abc\u007fdef"),
                Json.fields("X-UTF", "caf\u00e9"))) {
            try {
                RequestHeaders.parse(badHeaders, "image");
                check(false, "expected bad image for invalid headers");
            } catch (Api.Failure f) {
                eq(400, f.status, "invalid headers code");
                eq("bad image", f.getMessage(), "invalid headers reason");
            }
        }
        for (String forbidden : List.of("Host", "Content-Length", "Transfer-Encoding", "Connection",
                "Keep-Alive", "Upgrade", "TE", "Trailer", "Proxy-Connection", "Expect")) {
            try {
                RequestHeaders.parse(Json.fields(forbidden, "val"), "video");
                check(false, "expected forbidden header rejected: " + forbidden);
            } catch (Api.Failure f) {
                eq(400, f.status, "forbidden header code");
                eq("bad video", f.getMessage(), "forbidden header reason");
            }
        }

        // (d) applyForOrigin: Basic auth fallback, explicit Authorization precedence, and cross-origin stripping.
        Map<String, String> applied = new LinkedHashMap<>();
        RequestHeaders.applyForOrigin("http://cam.invalid:8080/a", "http://cam.invalid:8080/b",
                "Basic dXNlcjpwYXNz", Map.of("X-API-Key", "k1"), applied::put);
        eq("Basic dXNlcjpwYXNz", applied.get("Authorization"), "same-origin basic auth applied");
        eq("k1", applied.get("X-API-Key"), "same-origin custom header applied");

        applied.clear();
        RequestHeaders.applyForOrigin("http://cam.invalid/a", "http://cam.invalid/b",
                "Basic dXNlcjpwYXNz", Map.of("authorization", "Bearer custom"), applied::put);
        eq(1, applied.size(), "explicit lowercase authorization suppresses basic auth");
        eq("Bearer custom", applied.get("authorization"), "explicit authorization preserved");

        for (String otherOrigin : List.of("http://other.invalid/a", "http://cam.invalid:8081/a", "https://cam.invalid/a")) {
            applied.clear();
            RequestHeaders.applyForOrigin(otherOrigin, "http://cam.invalid/b",
                    "Basic dXNlcjpwYXNz", Map.of("Authorization", "Bearer tok", "X-API-Key", "k1"), applied::put);
            eq(0, applied.size(), "cross-origin redirect sends zero headers for " + otherOrigin);
        }

        // (e) Api status flag and secret redaction across status, cards, card detail, and events.
        Fake api = new Fake();
        String auth = bearer(api.issue("client"));
        Map<String, Object> status = ok(api.request("GET", "/v1/status", auth, ""));
        eq(true, status.get("media_headers_v1"), "status reports media_headers_v1");
        String secret = "s3cr3t-tok-999";
        Reply posted = api.request("POST", "/v1/cards", auth, Json.stringify(Json.fields(
                "id", "hdr-card", "title", "Secret Test",
                "image", Json.fields("url", "http://cam.invalid/pic.jpg",
                        "headers", Json.fields("Authorization", "Bearer " + secret)))));
        eq(200, posted.code, "card with headers accepted");
        for (String path : List.of("/v1/status", "/v1/cards", "/v1/cards/hdr-card", "/v1/events?after=0&wait=0")) {
            Reply r = api.request("GET", path, auth, "");
            eq(200, r.code, "GET " + path);
            check(!r.body.contains(secret), "secret must not appear in " + path);
        }
        pass("media_headers: bounds, forbidden names, redirect stripping, and redaction");
    }

    private static byte[] syntheticGif(int width, int height, int frames, boolean withExtensions) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        // GIF89a header + Logical Screen Descriptor (with 2-color Global Color Table)
        out.write('G'); out.write('I'); out.write('F'); out.write('8'); out.write('9'); out.write('a');
        out.write(width & 0xFF); out.write((width >> 8) & 0xFF);
        out.write(height & 0xFF); out.write((height >> 8) & 0xFF);
        out.write(0x80); // GCT flag set, size = 2^(0+1) = 2 entries (6 bytes)
        out.write(0); out.write(0);
        for (int i = 0; i < 6; i++) out.write(0);
        if (withExtensions) {
            // NETSCAPE2.0 application extension
            byte[] netscape = new byte[]{
                    0x21, (byte) 0xFF, 0x0B,
                    'N', 'E', 'T', 'S', 'C', 'A', 'P', 'E', '2', '.', '0',
                    0x03, 0x01, 0x00, 0x00, 0x00
            };
            out.write(netscape, 0, netscape.length);
        }
        for (int f = 0; f < frames; f++) {
            if (withExtensions) {
                // Graphic Control Extension (4-byte sub-block + terminator)
                byte[] gce = new byte[]{0x21, (byte) 0xF9, 0x04, 0x00, 0x19, 0x00, 0x00, 0x00};
                out.write(gce, 0, gce.length);
            }
            // Image Descriptor (9 bytes, no local color table)
            out.write(0x2C);
            out.write(0); out.write(0); out.write(0); out.write(0);
            out.write(1); out.write(0); out.write(1); out.write(0);
            out.write(0x00);
            // LZW min code size + 1 sub-block of 2 bytes + terminator
            out.write(0x02);
            out.write(0x02); out.write(0x4C); out.write(0x01);
            out.write(0x00);
        }
        out.write(0x3B);
        return out.toByteArray();
    }

    static void animatedGifInspection() throws Exception {
        // (a) non-GIF PNG header
        GifInspector.Result png = GifInspector.inspect(new byte[]{(byte) 0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A, 0, 0, 0, 0, 0, 0, 0, 0});
        check(!png.isGif && !png.animatable(), "non-GIF PNG not animatable");

        // (b) 1-frame 64x64 GIF
        GifInspector.Result single = GifInspector.inspect(syntheticGif(64, 64, 1, false));
        check(single.isGif, "1-frame isGif");
        eq(1, single.frames, "1-frame count");
        check(!single.animatable(), "1-frame not animatable");

        // (c) 2-frame 320x240 GIF with GCE + NETSCAPE2.0
        GifInspector.Result two = GifInspector.inspect(syntheticGif(320, 240, 2, true));
        check(two.isGif && two.animatable(), "2-frame 320x240 animatable");
        eq(2, two.frames, "2-frame count");
        int[] sz320 = GifInspector.targetSize(two.width, two.height);
        eq(320, sz320[0], "320x240 width unchanged");
        eq(240, sz320[1], "320x240 height unchanged");

        // (d) 121-frame GIF
        GifInspector.Result many = GifInspector.inspect(syntheticGif(64, 64, 121, false));
        check(many.isGif && many.frames > GifInspector.MAX_ANIMATED_FRAMES && !many.animatable(), "121-frame rejected");

        // (e) 2-frame 2000x1000 GIF exceeds MAX_CANVAS_EDGE
        GifInspector.Result wide = GifInspector.inspect(syntheticGif(2000, 1000, 2, false));
        check(wide.isGif && !wide.animatable(), "2000x1000 exceeds MAX_CANVAS_EDGE");

        // (f) 2-frame 1920x1080 GIF downscales to 720x405
        GifInspector.Result hd = GifInspector.inspect(syntheticGif(1920, 1080, 2, true));
        check(hd.isGif && hd.animatable(), "1920x1080 2-frame animatable");
        int[] szHd = GifInspector.targetSize(hd.width, hd.height);
        eq(720, szHd[0], "1920x1080 target width");
        eq(405, szHd[1], "1920x1080 target height");
        check((long) szHd[0] * szHd[1] <= GifInspector.MAX_ANIMATED_PIXELS, "target pixels within cap");

        // (g) truncated GIF does not throw
        byte[] full = syntheticGif(120, 90, 2, true);
        for (int len : new int[]{0, 6, 13, 14, 20, full.length - 5}) {
            GifInspector.Result trunc = GifInspector.inspect(Arrays.copyOf(full, len));
            check(trunc != null, "truncated gif returns result len=" + len);
        }

        // (h) /v1/status animated_gif_v1 matches Backend.animatedGifSupported()
        Fake api = new Fake();
        String auth = bearer(api.issue("client"));
        api.fakeAnimatedGif = true;
        eq(true, ok(api.request("GET", "/v1/status", auth, "")).get("animated_gif_v1"), "status animated_gif_v1 true");
        api.fakeAnimatedGif = false;
        eq(false, ok(api.request("GET", "/v1/status", auth, "")).get("animated_gif_v1"), "status animated_gif_v1 false");
        eq(true, ok(api.request("GET", "/v1/status", auth, "")).get("webview_available"), "status webview_available true");
        eq(3, ((Number)ok(api.request("GET", "/v1/status", auth, "")).get("web_pages")).intValue(), "status web_pages");
        api.fakeWebView = false;
        Map<String,Object> noBrowser = ok(api.request("GET", "/v1/status", auth, ""));
        eq(false, noBrowser.get("webview_available"), "status webview_available false");
        eq(0, ((Number)noBrowser.get("web_pages")).intValue(), "status web_pages without a browser");
        eq(true, noBrowser.get("web_cards_v2"), "status web_cards_v2");

        pass("animated_gif: inspector bounds, target size, and status flag");
    }

    static void focusRingStyle() throws Exception {
        // (a) Style default, valid choices, and invalid rejection.
        Style def = Style.defaults("none", "#FFFFFF", 10, "queue", "medium", "normal");
        eq("normal", def.fields.get("focus_ring"), "default focus_ring is normal");
        for (String v : List.of("normal", "strong", "large")) {
            eq(v, def.merge(Json.fields("focus_ring", v), "style").fields.get("focus_ring"), "accepts focus_ring " + v);
        }
        try {
            def.merge(Json.fields("focus_ring", "huge"), "style");
            check(false, "expected Settings.Invalid for focus_ring=huge");
        } catch (Settings.Invalid expected) {
            // ok
        }

        // (b) Free feature: not in PRO_STYLE_KEYS and Free-tier cards/looks accept focus_ring: large without 402.
        check(!Entitlements.PRO_STYLE_KEYS.contains("focus_ring"), "focus_ring is not Pro-gated");
        Entitlements freeEnt = Entitlements.memory(false);
        Fake freeTv = new Fake();
        freeTv.settings.setEntitlements(freeEnt);
        freeTv.chips.setEntitlements(freeEnt);
        freeTv.api = new Api(freeTv, freeTv.auth, freeTv.events, freeTv.settings, (r, p) -> {},
                "box-free-focus", "Fixture", "0.7.5", freeTv.cards, freeTv.chips, freeTv.images, freeTv.requestIds, freeEnt);
        eq(200, freeTv.route("POST", "cards", Json.fields("title", "Focus", "style", Json.fields("focus_ring", "large"))).code,
                "Free TV accepts card focus_ring=large");
        eq(200, freeTv.route("PUT", "looks/high_focus",
                Json.fields("name", "High Focus", "style", Json.fields("focus_ring", "large"))).code,
                "Free TV accepts look focus_ring=large");

        // (c) ChipSpec accepts style.focus_ring="large" and rejects invalid value with 400 bad chip.
        ChipSpec goodChip = ChipSpec.parse("c1", Json.fields("text", "Lamp", "style", Json.fields("focus_ring", "large")),
                1000L, false, l -> true);
        eq("large", goodChip.style.get("focus_ring"), "chip accepts focus_ring=large");
        try {
            ChipSpec.parse("c2", Json.fields("text", "Lamp", "style", Json.fields("focus_ring", "huge")),
                    1000L, false, l -> true);
            check(false, "expected 400 bad chip for invalid focus_ring");
        } catch (Api.Failure f) {
            eq(400, f.status, "bad chip status");
            eq("bad chip", f.getMessage(), "bad chip message");
        }

        // (d) Look.VISUAL_KEYS includes focus_ring and built-in looks do not override focus_ring away from normal.
        check(Look.VISUAL_KEYS.contains("focus_ring"), "Look.VISUAL_KEYS contains focus_ring");
        for (String bid : Look.BUILTIN_IDS) {
            Look builtin = Look.builtin(bid);
            Object fr = builtin.style.get("focus_ring");
            check(fr == null || "normal".equals(fr), "built-in look " + builtin.id + " keeps normal focus_ring");
        }

        // (e) SurfaceStyle helpers.
        eq(3, SurfaceStyle.focusStrokePx("normal", 1080, 3), "focusStrokePx normal");
        eq(5, SurfaceStyle.focusStrokePx("strong", 1080, 3), "focusStrokePx strong");
        eq(8, SurfaceStyle.focusStrokePx("large", 1080, 3), "focusStrokePx large");
        eq(1f, SurfaceStyle.focusScale("normal", false), "focusScale normal card");
        eq(1f, SurfaceStyle.focusScale("normal", true), "focusScale normal chip");
        check(SurfaceStyle.focusScale("strong", false) > 1f && SurfaceStyle.focusScale("large", false) > SurfaceStyle.focusScale("strong", false),
                "focusScale strong/large card > 1");
        check(SurfaceStyle.focusScale("strong", true) > 1f && SurfaceStyle.focusScale("large", true) > SurfaceStyle.focusScale("strong", true),
                "focusScale strong/large chip > 1");
        eq(0xCC000000, SurfaceStyle.focusBackingColor(0xFFFFFFFF), "focusBackingColor light ring -> dark backing");
        eq(0xCCFFFFFF, SurfaceStyle.focusBackingColor(0xFF000000), "focusBackingColor dark ring -> light backing");

        // (f) /v1/status reports focus_ring_v1=true.
        Fake api = new Fake();
        String auth = bearer(api.issue("client"));
        eq(true, ok(api.request("GET", "/v1/status", auth, "")).get("focus_ring_v1"), "status focus_ring_v1");

        pass("focus_ring: free style key, chip support, metrics, and status flag");
    }

    static void tvControl() throws Exception {
        // (a) parseLaunch valid inputs and 400 rejections.
        TvControl.LaunchRequest byPkg = TvControl.parseLaunch(Json.fields("package", "com.example.stream"));
        eq("com.example.stream", byPkg.pkg, "launch pkg");
        eq(null, byPkg.uri, "launch pkg uri null");

        TvControl.LaunchRequest byHttps = TvControl.parseLaunch(Json.fields("uri", "https://example.com/watch?v=1"));
        eq(null, byHttps.pkg, "launch https pkg null");
        eq("https://example.com/watch?v=1", byHttps.uri, "launch https uri");

        TvControl.LaunchRequest byCustom = TvControl.parseLaunch(Json.fields("uri", "netflix://title/1"));
        eq("netflix://title/1", byCustom.uri, "launch custom scheme");

        TvControl.LaunchRequest byBoth = TvControl.parseLaunch(Json.fields(
                "package", "com.example.stream", "uri", "https://example.com/show/2"));
        eq("com.example.stream", byBoth.pkg, "launch both pkg");
        eq("https://example.com/show/2", byBoth.uri, "launch both uri");

        for (Object[] tc : new Object[][]{
                {Json.fields(), "bad request"},
                {Json.fields("package", "com.example.app", "extra", 1), "bad request"},
                {Json.fields("package", "singleword"), "bad package"},
                {Json.fields("package", "1bad.pkg"), "bad package"},
                {Json.fields("package", "com." + "a".repeat(160)), "bad package"},
                {Json.fields("uri", "file:///etc/hosts"), "bad uri"},
                {Json.fields("uri", "content://media/external/1"), "bad uri"},
                {Json.fields("uri", "javascript:alert(1)"), "bad uri"},
                {Json.fields("uri", "data:text/plain,hi"), "bad uri"},
                {Json.fields("uri", "intent:#Intent;end"), "bad uri"},
                {Json.fields("uri", "https://example.com/" + "a".repeat(2040)), "bad uri"},
                {Json.fields("uri", "https://example.com/has space"), "bad uri"},
                {Json.fields("uri", "noscheme"), "bad uri"}
        }) {
            @SuppressWarnings("unchecked")
            Map<String, Object> body = (Map<String, Object>) tc[0];
            String expectedErr = (String) tc[1];
            try {
                TvControl.parseLaunch(body);
                check(false, "expected parseLaunch 400 " + expectedErr + " for " + body);
            } catch (Api.Failure f) {
                eq(400, f.status, "parseLaunch status");
                eq(expectedErr, f.getMessage(), "parseLaunch error for " + body);
            }
        }

        // Watch Next: the newest row of the app in front, at most a day old, with whatever columns the TV has.
        long day = WatchNext.MAX_AGE_MS, engaged = 1_800_000_000_000L;
        List<Map<String, Object>> rows = List.of(
                Json.fields("package_name", "tv.other", "last_engagement_time_utc_millis", "" + engaged, "title", "Other"),
                Json.fields("package_name", "tv.show", "last_engagement_time_utc_millis", "" + (engaged - 5000), "title", "Older"),
                Json.fields("package_name", "tv.show", "last_engagement_time_utc_millis", "" + (engaged - 1000), "type", "3",
                        "title", "The Series", "episode_title", "Pilot\nPart 1", "season_display_number", "2", "episode_display_number", "5",
                        "duration_millis", "1800000", "last_playback_position_millis", "60000", "poster_art_uri", "https://img.example/p.jpg"),
                Json.fields("package_name", "tv.film", "last_engagement_time_utc_millis", "" + (engaged - day), "title", "A Film",
                        "season_display_number", "Extras", "duration_millis", "0", "poster_art_uri", "content://tv.film/p"),
                Json.fields("package_name", "tv.old", "last_engagement_time_utc_millis", "" + (engaged - day - 1), "title", "Yesterday"),
                Json.fields("package_name", "tv.bare", "title", "No time"),
                Json.fields("package_name", "tv.empty", "last_engagement_time_utc_millis", "" + engaged));
        eq(Json.fields("package", "tv.show", "title", "Pilot Part 1", "series", "The Series", "season", 2, "episode", 5,
                "duration_ms", 1800000L, "position_ms", 60000L, "artwork_url", "https://img.example/p.jpg"),
                WatchNext.pick(rows, "tv.show", engaged), "newest episode");
        eq(Json.fields("package", "tv.film", "title", "A Film"), WatchNext.pick(rows, "tv.film", engaged), "a film without a season or picture");
        for (String app : new String[] {"tv.old", "tv.bare", "tv.empty", "tv.none", null})
            eq(null, WatchNext.pick(rows, app, engaged), "nothing for " + app);

        // (b) parseMedia all 14 valid commands and 400 rejections.
        String[] allCommands = {
                "play", "pause", "play_pause", "stop", "next", "previous",
                "volume_up", "volume_down", "mute", "wake", "home", "back"
        };
        eq(14, TvControl.COMMANDS.size(), "14 media commands");
        for (Object[] row : new Object[][] {{"seek", "position_ms", 86400000}, {"volume_set", "level", 100}}) {
            String command = (String) row[0], field = (String) row[1];
            int max = (int) row[2];
            for (Object value : new Object[] {0, max, (double) max})
                eq(((Number) value).intValue(), TvControl.parseMedia(Json.fields("command", command, field, value)).value, field + " " + value);
            for (Object value : new Object[] {-1, max + 1, 1.5, "5", true, null}) {
                try {
                    TvControl.parseMedia(Json.fields("command", command, field, value));
                    check(false, "expected bad " + field + " for " + value);
                } catch (Api.Failure f) {
                    eq(400, f.status, field + " status");
                    eq("bad " + field, f.getMessage(), field + " error for " + value);
                }
            }
        }
        // 0-100 to the TV's own steps and back.
        eq(0, TvControl.volumeStep(0, 15), "volume off");
        eq(15, TvControl.volumeStep(100, 15), "full volume");
        eq(5, TvControl.volumeStep(30, 15), "4.5 rounds up");
        eq(4, TvControl.volumeStep(29, 15), "4.35 rounds down");
        for (int step = 0; step <= 25; step++)
            eq(step, TvControl.volumeStep(TvControl.volumeLevel(step, 25), 25), "a reported level sets the same step");
        eq(Json.fields("can_seek", true, "volume_set_supported", true, "volume_level", 60, "muted", false),
                TvControl.controlStatus(true, false, 9, 15, false), "exact volume");
        eq(Json.fields("can_seek", false, "volume_set_supported", false, "volume_level", null, "muted", false),
                TvControl.controlStatus(false, true, 9, 15, false), "a fixed volume has no level");
        for (String cmd : allCommands) {
            TvControl.MediaRequest r1 = TvControl.parseMedia(Json.fields("command", cmd));
            eq(cmd, r1.command, "media cmd " + cmd);
            eq(null, r1.pkg, "media cmd no pkg");
            TvControl.MediaRequest r2 = TvControl.parseMedia(Json.fields("command", cmd, "package", "com.example.player"));
            eq("com.example.player", r2.pkg, "media cmd with pkg");
        }
        for (Object[] tc : new Object[][]{
                {Json.fields("command", "bogus"), "bad command"},
                {Json.fields(), "bad command"},
                {Json.fields("command", "play", "package", "badpkg"), "bad package"},
                {Json.fields("command", "play", "extra", true), "bad request"},
                {Json.fields("command", "seek"), "bad position_ms"},
                {Json.fields("command", "volume_set"), "bad level"},
                {Json.fields("command", "play", "position_ms", 5), "bad request"},
                {Json.fields("command", "seek", "position_ms", 5, "level", 5), "bad request"}
        }) {
            @SuppressWarnings("unchecked")
            Map<String, Object> body = (Map<String, Object>) tc[0];
            String expectedErr = (String) tc[1];
            try {
                TvControl.parseMedia(body);
                check(false, "expected parseMedia 400 " + expectedErr);
            } catch (Api.Failure f) {
                eq(400, f.status, "parseMedia status");
                eq(expectedErr, f.getMessage(), "parseMedia error");
            }
        }

        // (c) mediaSignificantlyChanged, appChanged, playbackStateName, sanitizeSingleLine, Artwork bounds.
        Map<String, Object> m1 = Json.fields("package", "com.ex.app", "state", "playing",
                "title", "Ep 1", "artist", "Show", "album", null, "duration_ms", 60000L,
                "position_ms", 1000L, "updated_at_ms", 100L, "playback_speed", 1.0,
                "artwork_hash", "0123456789abcdef", "artwork_url", null);
        Map<String, Object> m2 = new LinkedHashMap<>(m1);
        m2.put("position_ms", 5000L);
        m2.put("updated_at_ms", 500L);
        eq(false, TvControl.mediaSignificantlyChanged(m1, m2), "position/updated_at ignored");
        Map<String, Object> m3 = new LinkedHashMap<>(m1);
        m3.put("title", "Ep 2");
        eq(true, TvControl.mediaSignificantlyChanged(m1, m3), "title change detected");
        Map<String, Object> m4 = new LinkedHashMap<>(m1);
        m4.put("state", "paused");
        eq(true, TvControl.mediaSignificantlyChanged(m1, m4), "state change detected");
        Map<String, Object> m5 = new LinkedHashMap<>(m1);
        m5.put("artwork_hash", "fedcba9876543210");
        eq(true, TvControl.mediaSignificantlyChanged(m1, m5), "artwork_hash change detected");

        eq(false, TvControl.appChanged(Json.fields("package", "com.a.b", "label", "App"),
                Json.fields("package", "com.a.b", "label", "App")), "same app");
        eq(true, TvControl.appChanged(Json.fields("package", "com.a.b", "label", "App"),
                Json.fields("package", "com.a.c", "label", "App")), "package changed");
        List<String> sessions = Arrays.asList("dead", "old", "visible", "music");
        Map<String, Integer> states = new LinkedHashMap<>();
        states.put("old", 2);
        states.put("visible", 1);
        states.put("music", 0);
        java.util.function.BiFunction<String, String, String> pick = (fg, pkg) ->
                TvControl.selectSession(sessions, fg, pkg, s -> s, s -> {
                    if ("dead".equals(s)) throw new IllegalStateException("binder");
                    return states.get(s);
                });
        eq(null, pick.apply("visible", null), "do not resurrect background paused or stopped media");
        eq("old", pick.apply(null, null), "preserve paused state without usage access");
        eq("old", pick.apply("visible", "old"), "explicit package targets a background app");
        eq(null, pick.apply("visible", "unknown"), "missing package does not select another app");
        states.put("visible", 2);
        eq("visible", pick.apply("visible", null), "prefer foreground among two paused apps");
        states.put("music", 3);
        eq("music", pick.apply("visible", null), "preserve genuine background playback");
        states.put("visible", 6);
        eq("visible", pick.apply("visible", null), "foreground buffering among active apps");
        states.put("visible", 7);
        eq("music", pick.apply("visible", null), "skip failed sessions");
        eq("playing", TvControl.playbackStateName(3), "state 3 playing");
        eq("none", TvControl.playbackStateName(99), "unknown state none");
        eq("Hello World", TvControl.sanitizeSingleLine("  Hello\nWorld\u0000  ", 20), "sanitize control chars");
        eq(16, TvControl.sha256Hex16(new byte[]{1, 2, 3}).length(), "sha256Hex16 length");

        boolean rejectedOver = false;
        try {
            new TvControl.Artwork(new byte[TvControl.ARTWORK_MAX_BYTES + 1], "image/jpeg", "0123456789abcdef");
        } catch (IllegalArgumentException expected) {
            rejectedOver = true;
        }
        check(rejectedOver, "Artwork rejects bytes > ARTWORK_MAX_BYTES");

        // (d) & (e) & (f): Free vs Pro 402 gating, binary artwork, apps, and /v1/status flags.
        Entitlements freeEnt = Entitlements.memory(false);
        Fake freeTv = new Fake();
        freeTv.fakeTvState = true;
        freeTv.fakeTvApps = List.of(Json.fields("package", "com.example.stream", "label", "Stream", "leanback", true));
        freeTv.api = new Api(freeTv, freeTv.auth, freeTv.events, freeTv.settings, (r, p) -> {},
                "box-tv-free", "Fixture", "0.7.5", freeTv.cards, freeTv.chips, freeTv.images, freeTv.requestIds, freeEnt);
        String freeAuth = bearer(freeTv.issue("ha"));

        Map<String, Object> st = ok(freeTv.request("GET", "/v1/status", freeAuth, ""));
        eq(true, st.get("tv_state_v1"), "status tv_state_v1 true");
        eq(true, st.get("tv_control_v1"), "status tv_control_v1 true");
        freeTv.fakeTvState = false;
        eq(false, ok(freeTv.request("GET", "/v1/status", freeAuth, "")).get("tv_state_v1"), "status tv_state_v1 false");

        Map<String, Object> appsResp = ok(freeTv.request("GET", "/v1/tv/apps", freeAuth, ""));
        @SuppressWarnings("unchecked")
        List<Object> appsList = (List<Object>) appsResp.get("apps");
        eq(1, appsList.size(), "GET /v1/tv/apps works on Free");

        // Artwork 404 when empty.
        Reply noArt = freeTv.request("GET", "/v1/tv/artwork", freeAuth, "");
        eq(404, noArt.code, "GET /v1/tv/artwork 404");
        eq("no artwork", Json.parse(noArt.body).get("error"), "GET /v1/tv/artwork error");

        // Artwork 200 binary image/jpeg on Free.
        byte[] jpeg = new byte[]{(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xE0, 1, 2, 3, (byte) 0xFF, (byte) 0xD9};
        freeTv.fakeTvArtwork = new TvControl.Artwork(jpeg, "image/jpeg", TvControl.sha256Hex16(jpeg));
        ByteArrayOutputStream artOut = new ByteArrayOutputStream();
        freeTv.api.handle(stream("GET /v1/tv/artwork HTTP/1.1\r\n" + freeAuth + "Content-Length: 0\r\n\r\n"), artOut);
        byte[] rawArtResp = artOut.toByteArray();
        String artText = new String(rawArtResp, StandardCharsets.ISO_8859_1);
        int artSplit = artText.indexOf("\r\n\r\n");
        check(artSplit > 0, "binary artwork response head");
        String artHead = artText.substring(0, artSplit);
        check(artHead.startsWith("HTTP/1.1 200 OK\r\n"), "artwork 200 status");
        check(artHead.contains("Content-Type: image/jpeg\r\n"), "artwork content-type");
        check(artHead.contains("Cache-Control: no-store\r\n"), "artwork no-store");
        byte[] artBody = Arrays.copyOfRange(rawArtResp, artSplit + 4, rawArtResp.length);
        check(Arrays.equals(jpeg, artBody), "artwork binary bytes match");

        // Validation runs before requirePro (malformed returns 400 on Free).
        eq(400, freeTv.request("POST", "/v1/tv/launch", freeAuth, "{}").code, "launch {} -> 400 before Pro check");
        eq(400, freeTv.request("POST", "/v1/tv/media", freeAuth, "{\"command\":\"bogus\"}").code, "media bogus -> 400 before Pro check");

        // Free sideload -> 402 with URL.
        Reply launch402 = freeTv.request("POST", "/v1/tv/launch", freeAuth, "{\"package\":\"com.example.stream\"}");
        eq(402, launch402.code, "launch 402 on sideload Free");
        eq("Herald Pro required for TV app launch (https://herald.tbrkr.co)",
                Json.parse(launch402.body).get("error"), "launch 402 sideload msg");
        Reply media402 = freeTv.request("POST", "/v1/tv/media", freeAuth, "{\"command\":\"play\"}");
        eq(402, media402.code, "media 402 on sideload Free");
        eq("Herald Pro required for TV media control (https://herald.tbrkr.co)",
                Json.parse(media402.body).get("error"), "media 402 sideload msg");

        // Free Play build -> 402 omits URL.
        Entitlements.setPlayBuild(true);
        try {
            Reply playLaunch402 = freeTv.request("POST", "/v1/tv/launch", freeAuth, "{\"package\":\"com.example.stream\"}");
            eq(402, playLaunch402.code, "launch 402 on Play Free");
            eq("Herald Pro required for TV app launch",
                    Json.parse(playLaunch402.body).get("error"), "launch 402 play msg");
            Reply playMedia402 = freeTv.request("POST", "/v1/tv/media", freeAuth, "{\"command\":\"pause\"}");
            eq(402, playMedia402.code, "media 402 on Play Free");
            eq("Herald Pro required for TV media control",
                    Json.parse(playMedia402.body).get("error"), "media 402 play msg");
        } finally {
            Entitlements.setPlayBuild(false);
        }

        // Pro -> 200 on launch and media.
        Fake proTv = new Fake();
        String proAuth = bearer(proTv.issue("ha"));
        Map<String, Object> launchOk = ok(proTv.request("POST", "/v1/tv/launch", proAuth,
                "{\"package\":\"com.example.stream\",\"uri\":\"https://example.com/1\"}"));
        eq("com.example.stream", launchOk.get("package"), "pro launch response");
        eq("https://example.com/1", proTv.lastTvLaunch.uri, "pro launch reached backend");
        Map<String, Object> mediaOk = ok(proTv.request("POST", "/v1/tv/media", proAuth,
                "{\"command\":\"play_pause\",\"package\":\"com.example.stream\"}"));
        eq("play_pause", mediaOk.get("command"), "pro media response");
        eq("com.example.stream", proTv.lastTvMedia.pkg, "pro media reached backend");

        pass("tvControl");
    }

    /** PLAN-20261216-settings-polish-fireos-fixes T02: automatic TTS engine fallback and rotation. */
    private static void chooseTtsEngineTests() {
        Set<String> none = java.util.Collections.emptySet();
        // (a) Fire OS 8 com.ivona.tts.oem default falls back to preinstalled com.svox.pico regardless of order.
        eq("com.svox.pico", AnnounceSpec.chooseTtsEngine("com.ivona.tts.oem",
                Arrays.asList("com.ivona.tts.oem", "com.svox.pico"), none), "ivona -> pico");
        eq("com.svox.pico", AnnounceSpec.chooseTtsEngine("com.ivona.tts.oem",
                Arrays.asList("com.svox.pico", "com.ivona.tts.oem"), none), "ivona -> pico reversed");

        // (b) Prefer com.google.android.tts over com.svox.pico when both are installed.
        eq("com.google.android.tts", AnnounceSpec.chooseTtsEngine("com.ivona.tts.oem",
                Arrays.asList("com.ivona.tts.oem", "com.svox.pico", "com.google.android.tts"), none), "ivona -> google");

        // (c) Healthy non-failed default keeps Android's platform default (returns null).
        eq(null, AnnounceSpec.chooseTtsEngine("com.google.android.tts",
                Arrays.asList("com.google.android.tts", "com.svox.pico"), none), "healthy google default");
        eq(null, AnnounceSpec.chooseTtsEngine("  com.google.android.tts  ",
                Arrays.asList("com.google.android.tts", "com.svox.pico"), null), "trimmed healthy default, null failed");
        eq(null, AnnounceSpec.chooseTtsEngine("com.example.tts",
                Arrays.asList("com.example.tts", "com.google.android.tts"), none), "healthy custom default kept");

        // (d) Failed default rotates to next eligible engine in preference order, then first remaining.
        eq("com.svox.pico", AnnounceSpec.chooseTtsEngine("com.google.android.tts",
                Arrays.asList("com.google.android.tts", "com.svox.pico", "com.example.tts"),
                java.util.Collections.singleton("com.google.android.tts")), "failed google -> pico");
        eq("com.example.tts", AnnounceSpec.chooseTtsEngine("com.google.android.tts",
                Arrays.asList("com.google.android.tts", "com.svox.pico", "com.example.tts"),
                new HashSet<>(Arrays.asList("com.google.android.tts", "com.svox.pico"))), "failed google+pico -> first remaining");
        eq(null, AnnounceSpec.chooseTtsEngine("com.google.android.tts",
                Arrays.asList("com.google.android.tts", "com.svox.pico"),
                new HashSet<>(Arrays.asList("com.google.android.tts", "com.svox.pico"))), "all failed -> null");

        // (e) Only com.ivona.tts.oem installed, empty list, or null list returns null.
        eq(null, AnnounceSpec.chooseTtsEngine("com.ivona.tts.oem",
                java.util.Collections.singletonList("com.ivona.tts.oem"), none), "only ivona installed");
        eq(null, AnnounceSpec.chooseTtsEngine("com.ivona.tts.oem",
                java.util.Collections.emptyList(), none), "empty installed list");
        eq(null, AnnounceSpec.chooseTtsEngine("com.ivona.tts.oem", null, null), "null installed list");

        // (f) Null/blank default with non-empty failed rotates cleanly and filters/trims/deduplicates installed.
        eq("com.svox.pico", AnnounceSpec.chooseTtsEngine(null,
                Arrays.asList("com.google.android.tts", "com.svox.pico"),
                java.util.Collections.singleton("com.google.android.tts")), "null default with failed google -> pico");
        eq("com.other.tts", AnnounceSpec.chooseTtsEngine("  ",
                Arrays.asList(null, "", "  ", " com.ivona.tts.oem ", " com.other.tts ", "com.other.tts"),
                java.util.Collections.singleton(" com.missing.tts ")), "null/blank/trimmed/dedup installed");
        eq(true, AnnounceSpec.isBrokenTtsEngine("com.ivona.tts.oem"), "ivona broken");
        eq(false, AnnounceSpec.isBrokenTtsEngine("com.svox.pico"), "pico not broken");
        eq(false, AnnounceSpec.isBrokenTtsEngine(null), "null not broken");

        pass("chooseTtsEngine: skips com.ivona.tts.oem, keeps healthy default, prefers Google then Pico, rotates on failure");
    }

    private static String sha256Hex(String input) throws Exception {
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(bytes(input));
        StringBuilder hex = new StringBuilder(64);
        for (byte b : digest) hex.append(String.format(java.util.Locale.ROOT, "%02x", b));
        return hex.toString();
    }

    private static String randomBootstrapSecret(SecureRandom random) {
        byte[] raw = new byte[32];
        random.nextBytes(raw);
        return "hb_" + Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
    }

    private static String randomHex16(SecureRandom random) {
        byte[] raw = new byte[16];
        random.nextBytes(raw);
        StringBuilder hex = new StringBuilder(32);
        for (byte b : raw) hex.append(String.format(java.util.Locale.ROOT, "%02x", b));
        return hex.toString();
    }

    /** PLAN-20261218-remote-pairing T03: remote_pairing_v1 bootstrap and admin-delegated invites. */
    static void remotePairing() throws Exception {
        Fake f = new Fake();
        SecureRandom rng = new SecureRandom();

        // (a) Capability flags on /v1/info (without leaking armed state) and route method guards.
        Map<String, Object> infoBefore = ok(f.request("GET", "/v1/info", "", ""));
        eq(true, infoBefore.get("remote_pairing_v1"), "info advertises remote_pairing_v1");
        error(f.request("GET", "/v1/pair/redeem", "", ""), 401, "unauthorized");

        // (b) armBootstrap validation bounds.
        String secret1 = randomBootstrapSecret(rng);
        String hash1 = sha256Hex("bootstrap\0" + secret1);
        String nonce1 = randomHex16(rng);
        eq(false, f.auth.armBootstrap(null, nonce1, 600, null), "null hash rejected");
        eq(false, f.auth.armBootstrap(hash1.toUpperCase(java.util.Locale.ROOT), nonce1, 600, null), "uppercase hash rejected");
        eq(false, f.auth.armBootstrap(hash1.substring(0, 63), nonce1, 600, null), "short hash rejected");
        eq(false, f.auth.armBootstrap(hash1, null, 600, null), "null nonce rejected");
        eq(false, f.auth.armBootstrap(hash1, nonce1.toUpperCase(java.util.Locale.ROOT), 600, null), "uppercase nonce rejected");
        eq(false, f.auth.armBootstrap(hash1, nonce1.substring(0, 31), 600, null), "short nonce rejected");
        eq(false, f.auth.armBootstrap(hash1, nonce1, 29, null), "ttl < 30 rejected");
        eq(false, f.auth.armBootstrap(hash1, nonce1, 601, null), "ttl > 600 rejected");
        eq(false, f.auth.armBootstrap(hash1, nonce1, 600, "   "), "blank bound client rejected");
        eq(false, f.auth.armBootstrap(hash1, nonce1, 600, "a".repeat(65)), "overlong bound client rejected");

        // (c) /v1/pair/redeem validation & error precedence before any bootstrap is armed.
        error(f.request("POST", "/v1/pair/redeem", "", Json.stringify(Json.fields("client", "  ", "secret", secret1))),
                400, "bad client");
        error(f.request("POST", "/v1/pair/redeem", "", Json.stringify(Json.fields("client", "HA", "secret", "hx_" + secret1.substring(3)))),
                400, "bad secret");
        error(f.request("POST", "/v1/pair/redeem", "", Json.stringify(Json.fields("client", "HA", "secret", "hb_short"))),
                400, "bad secret");
        error(f.request("POST", "/v1/pair/redeem", "", Json.stringify(Json.fields("client", "HA", "secret", secret1, "role", "owner"))),
                400, "bad role");
        error(f.request("POST", "/v1/pair/redeem", "", Json.stringify(Json.fields("client", "HA", "secret", secret1, "role", null))),
                400, "bad role");
        f.enabled = false;
        error(f.request("POST", "/v1/pair/redeem", "", Json.stringify(Json.fields("client", "HA", "secret", secret1))),
                403, "pairing disabled");
        f.enabled = true;
        error(f.request("POST", "/v1/pair/redeem", "", Json.stringify(Json.fields("client", "HA", "secret", secret1))),
                404, "no pairing");

        // (d) Bootstrap happy path (headless: screen off, overlay disallowed), bound client & role checks.
        f.screen = false;
        f.overlay = false;
        eq(true, f.auth.armBootstrap(hash1, nonce1, 600, "  Home Assistant  "), "arm bootstrap");
        eq(infoBefore, ok(f.request("GET", "/v1/info", "", "")), "info does not leak armed bootstrap");
        String wrongHb = randomBootstrapSecret(rng);
        error(f.request("POST", "/v1/pair/redeem", "", Json.stringify(Json.fields("client", "Home Assistant", "secret", wrongHb))),
                403, "wrong secret");
        error(f.request("POST", "/v1/pair/redeem", "", Json.stringify(Json.fields("client", "Other", "secret", secret1))),
                403, "wrong secret");
        error(f.request("POST", "/v1/pair/redeem", "", Json.stringify(Json.fields("client", "Home Assistant", "secret", secret1, "role", "sender"))),
                403, "wrong secret");

        long cursor = f.events.latest();
        Map<String, Object> bootReply = ok(f.request("POST", "/v1/pair/redeem", "",
                Json.stringify(Json.fields("client", "  Home Assistant  ", "secret", secret1))));
        String adminToken = (String) bootReply.get("token");
        check(adminToken != null && adminToken.matches("[A-Za-z0-9_-]{43}"), "bootstrap token format");
        eq("device", bootReply.get("id"), "bootstrap reply device id");
        eq("bootstrap", bootReply.get("method"), "bootstrap reply method");
        eq(null, bootReply.get("role"), "admin bootstrap omits role");
        eq("Home Assistant", f.paired, "headless showPaired called");
        check(!f.saved.contains(secret1) && !f.saved.contains(adminToken), "no plaintext bootstrap or bearer token on disk");
        List<?> bootEvents = f.since(cursor);
        eq(1, bootEvents.size(), "bootstrap emitted one paired event");
        Map<?, ?> bootEv = (Map<?, ?>) bootEvents.get(0);
        eq("client.paired", bootEv.get("type"), "bootstrap event type");
        eq("Home Assistant", bootEv.get("client"), "bootstrap event client");
        eq("bootstrap", bootEv.get("method"), "bootstrap event method");
        check(!Json.stringify(bootEvents).contains(secret1), "no bootstrap secret in events");

        // Verify /v1/status remote_pairing_v1 and method guards on authenticated admin.
        String adminAuth = bearer(adminToken);
        eq(true, ok(f.request("GET", "/v1/status", adminAuth, "")).get("remote_pairing_v1"), "status remote_pairing_v1");
        error(f.request("GET", "/v1/pair/redeem", adminAuth, ""), 405, "method not allowed");
        error(f.request("GET", "/v1/clients/invite", adminAuth, ""), 405, "method not allowed");
        error(f.request("POST", "/v1/clients/invites", adminAuth, "{}"), 405, "method not allowed");
        error(f.request("GET", "/v1/clients/invites/deadbeef", adminAuth, ""), 405, "method not allowed");

        // Already-paired TV rejects armBootstrap and hb_ redemption with 409 already paired.
        String secret2 = randomBootstrapSecret(rng);
        String hash2 = sha256Hex("bootstrap\0" + secret2);
        String nonce2 = randomHex16(rng);
        eq(false, f.auth.armBootstrap(hash2, nonce2, 600, null), "armBootstrap refused when already paired");
        error(f.request("POST", "/v1/pair/redeem", "", Json.stringify(Json.fields("client", "Other", "secret", secret2))),
                409, "already paired");

        // (e) auth.json round-trip & consumed nonce replay 410 after client unpairs and service restarts.
        Map<String, Object> savedDoc = Json.parse(f.saved);
        eq(List.of(nonce1), savedDoc.get("consumed_bootstrap_nonces"), "consumed nonce persisted in auth.json");
        ok(f.request("DELETE", "/v1/clients/self", adminAuth, ""));
        f.restart();
        eq(false, f.auth.armBootstrap(hash1, nonce1, 600, null), "consumed nonce cannot re-arm after restart");
        error(f.request("POST", "/v1/pair/redeem", "", Json.stringify(Json.fields("client", "Home Assistant", "secret", secret1))),
                410, "pairing expired");
        error(f.request("POST", "/v1/pair/redeem", "", Json.stringify(Json.fields("client", "Home Assistant", "secret", secret1))),
                404, "no pairing");

        // Bootstrap TTL expiry -> 410 pairing expired, then 404 no pairing.
        eq(true, f.auth.armBootstrap(hash2, nonce2, 30, null), "arm fresh bootstrap");
        f.now += 30000L;
        error(f.request("POST", "/v1/pair/redeem", "", Json.stringify(Json.fields("client", "HA", "secret", secret2))),
                410, "pairing expired");
        error(f.request("POST", "/v1/pair/redeem", "", Json.stringify(Json.fields("client", "HA", "secret", secret2))),
                404, "no pairing");

        // Malformed consumed_bootstrap_nonces in auth.json is ignored without breaking clients.
        f.screen = true;
        f.overlay = true;
        adminToken = f.issue("Admin");
        adminAuth = bearer(adminToken);
        Map<String, Object> corrupted = Json.parse(f.saved);
        corrupted.put("consumed_bootstrap_nonces", "not-a-list");
        f.saved = Json.stringify(corrupted);
        f.restart();
        ok(f.request("GET", "/v1/status", adminAuth, ""));

        // (f) Admin-delegated invites: validation, creation, list, revoke, max-4, all 4 roles, non-escalation.
        error(f.request("POST", "/v1/clients/invite", "", Json.stringify(Json.fields("role", "sender"))), 401, "unauthorized");
        error(f.request("POST", "/v1/clients/invite", adminAuth, "{}"), 400, "bad role");
        error(f.request("POST", "/v1/clients/invite", adminAuth, Json.stringify(Json.fields("role", "root"))), 400, "bad role");
        error(f.request("POST", "/v1/clients/invite", adminAuth, Json.stringify(Json.fields("role", "sender", "ttl", 29))), 400, "bad request");
        error(f.request("POST", "/v1/clients/invite", adminAuth, Json.stringify(Json.fields("role", "sender", "ttl", 601))), 400, "bad request");
        error(f.request("POST", "/v1/clients/invite", adminAuth, Json.stringify(Json.fields("role", "sender", "ttl", 60.5))), 400, "bad request");
        error(f.request("POST", "/v1/clients/invite", adminAuth, Json.stringify(Json.fields("role", "sender", "ttl", "300"))), 400, "bad request");
        error(f.request("POST", "/v1/clients/invite", adminAuth, Json.stringify(Json.fields("role", "sender", "client", "  "))), 400, "bad client");

        cursor = f.events.latest();
        Map<String, Object> inv1 = ok(f.request("POST", "/v1/clients/invite", adminAuth,
                Json.stringify(Json.fields("role", "manager", "client", "  Phone Mgr  ", "ttl", 120))));
        String inv1Id = (String) inv1.get("id");
        String inv1Secret = (String) inv1.get("invite");
        check(inv1Id != null && inv1Id.matches("[0-9a-f]{8}"), "invite id 8-hex");
        check(inv1Secret != null && inv1Secret.matches("hi_[A-Za-z0-9_-]{43}"), "invite secret format");
        eq("manager", inv1.get("role"), "invite role");
        eq(120.0, inv1.get("expires_in"), "invite ttl");
        eq("Phone Mgr", inv1.get("client"), "invite bound client");
        eq(f.certSha256(), inv1.get("cert_sha256"), "invite cert_sha256");
        eq(TlsIdentity.grouped(f.certSha256()), inv1.get("fingerprint"), "invite grouped fingerprint");
        check(!f.saved.contains(inv1Secret) && !f.saved.contains(inv1Id), "invites stay memory-only");
        List<?> invEvents = f.since(cursor);
        eq(1, invEvents.size(), "invite created event emitted");
        Map<?, ?> invEv = (Map<?, ?>) invEvents.get(0);
        eq("client.invite_created", invEv.get("type"), "invite event type");
        eq(inv1Id, invEv.get("id"), "invite event id");
        eq("manager", invEv.get("role"), "invite event role");
        eq("Admin", invEv.get("by"), "invite event creator");
        eq(120, invEv.get("expires_in"), "invite event ttl");
        check(!Json.stringify(invEvents).contains(inv1Secret), "no invite secret in events");

        // Max 4 active invites -> 5th returns 409 too many invites.
        Map<String, Object> inv2 = ok(f.request("POST", "/v1/clients/invite", adminAuth, Json.stringify(Json.fields("role", "sender"))));
        Map<String, Object> inv3 = ok(f.request("POST", "/v1/clients/invite", adminAuth, Json.stringify(Json.fields("role", "household"))));
        Map<String, Object> inv4 = ok(f.request("POST", "/v1/clients/invite", adminAuth, Json.stringify(Json.fields("role", "admin"))));
        error(f.request("POST", "/v1/clients/invite", adminAuth, Json.stringify(Json.fields("role", "sender"))), 409, "too many invites");

        // GET /v1/clients/invites returns metadata without secrets.
        Map<String, Object> listed = ok(f.request("GET", "/v1/clients/invites", adminAuth, ""));
        List<?> inviteRows = (List<?>) listed.get("invites");
        eq(4, inviteRows.size(), "4 active invites listed");
        String listedJson = Json.stringify(listed);
        for (Object secret : List.of(inv1Secret, inv2.get("invite"), inv3.get("invite"), inv4.get("invite"))) {
            check(!listedJson.contains((String) secret), "list invites never leaks secret");
        }
        eq(inv1Id, ((Map<?, ?>) inviteRows.get(0)).get("id"), "first listed invite id");
        eq("Admin", ((Map<?, ?>) inviteRows.get(0)).get("created_by"), "created_by");
        eq("Phone Mgr", ((Map<?, ?>) inviteRows.get(0)).get("client"), "bound client in list");
        eq(null, ((Map<?, ?>) inviteRows.get(1)).get("client"), "unbound invite omits client");

        // Revoke single invite by ID, unknown invite 404, bad ID format 404.
        ok(f.request("DELETE", "/v1/clients/invites/" + inv2.get("id"), adminAuth, ""));
        error(f.request("DELETE", "/v1/clients/invites/" + inv2.get("id"), adminAuth, ""), 404, "unknown invite");
        error(f.request("DELETE", "/v1/clients/invites/not8hex", adminAuth, ""), 404, "unknown path");
        eq(3, ((List<?>) ok(f.request("GET", "/v1/clients/invites", adminAuth, "")).get("invites")).size(), "3 invites left");

        // Redeem manager invite (headless, checking bound client & role mismatch first).
        f.screen = false;
        f.overlay = false;
        error(f.request("POST", "/v1/pair/redeem", "", Json.stringify(Json.fields("client", "Wrong", "secret", inv1Secret))),
                403, "wrong secret");
        error(f.request("POST", "/v1/pair/redeem", "", Json.stringify(Json.fields("client", "Phone Mgr", "secret", inv1Secret, "role", "admin"))),
                403, "wrong secret");
        cursor = f.events.latest();
        Map<String, Object> mgrPaired = ok(f.request("POST", "/v1/pair/redeem", "",
                Json.stringify(Json.fields("client", "Phone Mgr", "secret", inv1Secret, "role", "manager"))));
        String mgrToken = (String) mgrPaired.get("token");
        eq("invite", mgrPaired.get("method"), "invite redeem method");
        eq("manager", mgrPaired.get("role"), "invite redeem role");
        eq("device", mgrPaired.get("id"), "invite redeem id");
        Map<?, ?> mgrEv = (Map<?, ?>) f.since(cursor).get(0);
        eq("client.paired", mgrEv.get("type"), "invite paired event");
        eq("invite", mgrEv.get("method"), "invite paired event method");
        eq("manager", mgrEv.get("role"), "invite paired event role");

        // Redeem household & admin invites; single-use replay fails.
        Map<String, Object> housePaired = ok(f.request("POST", "/v1/pair/redeem", "",
                Json.stringify(Json.fields("client", "Tablet", "secret", inv3.get("invite")))));
        eq("household", housePaired.get("role"), "household role");
        String houseToken = (String) housePaired.get("token");
        Map<String, Object> admin2Paired = ok(f.request("POST", "/v1/pair/redeem", "",
                Json.stringify(Json.fields("client", "Admin2", "secret", inv4.get("invite")))));
        eq(null, admin2Paired.get("role"), "admin invite omits role in reply");
        eq("invite", admin2Paired.get("method"), "admin invite method");
        error(f.request("POST", "/v1/pair/redeem", "", Json.stringify(Json.fields("client", "Replay", "secret", inv4.get("invite")))),
                404, "no pairing");

        // (g) Manager non-escalation & Sender/Household 403 access denied.
        String mgrAuth = bearer(mgrToken);
        error(f.request("POST", "/v1/clients/invite", mgrAuth, Json.stringify(Json.fields("role", "admin"))),
                403, "access denied");
        Map<String, Object> mgrSenderInv = ok(f.request("POST", "/v1/clients/invite", mgrAuth,
                Json.stringify(Json.fields("role", "sender", "ttl", 30))));
        String senderToken = (String) ok(f.request("POST", "/v1/pair/redeem", "",
                Json.stringify(Json.fields("client", "Phone Sender", "secret", mgrSenderInv.get("invite"))))).get("token");
        for (String lowAuth : List.of(bearer(senderToken), bearer(houseToken))) {
            error(f.request("POST", "/v1/clients/invite", lowAuth, Json.stringify(Json.fields("role", "sender"))), 403, "access denied");
            error(f.request("GET", "/v1/clients/invites", lowAuth, ""), 403, "access denied");
            error(f.request("DELETE", "/v1/clients/invites", lowAuth, ""), 403, "access denied");
            error(f.request("DELETE", "/v1/clients/invites/deadbeef", lowAuth, ""), 403, "access denied");
        }

        // Manager can create, list, and bulk-revoke invites.
        ok(f.request("POST", "/v1/clients/invite", mgrAuth, Json.stringify(Json.fields("role", "manager"))));
        ok(f.request("POST", "/v1/clients/invite", mgrAuth, Json.stringify(Json.fields("role", "household"))));
        eq(2.0, ok(f.request("DELETE", "/v1/clients/invites", mgrAuth, "")).get("revoked"), "bulk revoke count");
        eq(0, ((List<?>) ok(f.request("GET", "/v1/clients/invites", mgrAuth, "")).get("invites")).size(), "empty after revoke all");

        // Invite expiry -> 410 pairing expired, then 404 no pairing.
        Map<String, Object> shortInv = ok(f.request("POST", "/v1/clients/invite", adminAuth,
                Json.stringify(Json.fields("role", "sender", "ttl", 30))));
        f.now += 30000L;
        error(f.request("POST", "/v1/pair/redeem", "", Json.stringify(Json.fields("client", "Late", "secret", shortInv.get("invite")))),
                410, "pairing expired");
        error(f.request("POST", "/v1/pair/redeem", "", Json.stringify(Json.fields("client", "Late", "secret", shortInv.get("invite")))),
                404, "no pairing");

        // (h) Shared lockout: 5 wrong remote attempts clear pending invites + interactive code and lock for 60s.
        f.screen = true;
        f.overlay = true;
        ok(f.start("Interactive"));
        ok(f.request("POST", "/v1/clients/invite", adminAuth, Json.stringify(Json.fields("role", "sender"))));
        String badHi = "hi_" + secret1.substring(3);
        for (int i = 0; i < 5; i++) {
            error(f.request("POST", "/v1/pair/redeem", "", Json.stringify(Json.fields("client", "Attacker", "secret", badHi))),
                    403, "wrong secret");
        }
        eq(null, f.displayed, "lockout clears pending interactive code");
        eq(0, ((List<?>) ok(f.request("GET", "/v1/clients/invites", adminAuth, "")).get("invites")).size(), "lockout clears pending invites");
        f.now += 59999L;
        error(f.request("POST", "/v1/pair/redeem", "", Json.stringify(Json.fields("client", "Attacker", "secret", badHi))),
                429, "try later");
        error(f.request("POST", "/v1/clients/invite", adminAuth, Json.stringify(Json.fields("role", "sender"))),
                429, "try later");
        error(f.start("Interactive"), 429, "try later");
        f.now += 1L;
        ok(f.request("POST", "/v1/clients/invite", adminAuth, Json.stringify(Json.fields("role", "sender"))));

        // (i) Atomic persist rollback for bootstrap and invite; removing all clients clears invites; closed -> 503.
        boolean[] failPersist = {false};
        Fake rollbackFake = new Fake();
        EventLog rbEvents = new EventLog(() -> rollbackFake.now, rng);
        Backend rbBackend = new Backend() {
            public String certSha256() { return rollbackFake.certSha256(); }
            public String pinSha256() { return rollbackFake.pinSha256(); }
            public int tlsFailures() { return 0; }
            public Map<String, Object> statusFields() { return rollbackFake.statusFields(); }
            public EventLog events() { return rbEvents; }
            public boolean soundPlaying() { return false; }
            public void ownVideoAudio(long generation, boolean playing) {}
            public void playCardSound(String sound, int volume) {}
            public void testChime(int volume) {}
            public boolean screenOn() { return false; }
            public boolean overlayAllowed() { return false; }
            public boolean pairingAllowed() { return true; }
            public Map<String, Object> remoteKeys() { return rollbackFake.remoteKeys(); }
            public void pauseRemoteKeys(boolean paused) {}
            public Map<String, Object> putRemoteKeys(Map<String, Object> body) { return body; }
            public Map<String, Object> remoteKeyLabels() { return rollbackFake.remoteKeyLabels(); }
            public Map<String, Object> putRemoteKeyLabels(Map<String, Object> body) { return body; }
            public Map<String, Object> learnRemoteKey(int timeoutSeconds) { throw new Api.Failure(408, "no key"); }
            public boolean showPairingCode(String client, String code, int seconds, Auth.Role role) { return false; }
            public void hidePairingCode() {}
            public void showPaired(String client) { rollbackFake.paired = client; }
            public void persistAuth(String json) {
                if (failPersist[0]) throw new Api.Failure(500, "credential store failed");
                rollbackFake.saved = json;
            }
            public void persistAuthLater(String json) { rollbackFake.saved = json; }
            public long clipSize(String key) { return -1; }
            public boolean putClip(String key, byte[] body) { return false; }
            public Map<String, Object> announce(AnnounceSpec spec) { return Json.fields("ok", true); }
            public Object admissionLock() { return rollbackFake.admission; }
            public Object checkSpeech(AnnounceSpec spec, boolean journalFull) { return spec; }
            public void queueSpeech(Object checked, String job, CardSpec owned, long generation) {}
            public void stop() {}
        };
        Auth rbAuth = new Auth(rbBackend, rbEvents, () -> rollbackFake.now, rng);
        String rbSecret = randomBootstrapSecret(rng);
        String rbNonce = randomHex16(rng);
        eq(true, rbAuth.armBootstrap(sha256Hex("bootstrap\0" + rbSecret), rbNonce, 600, null), "rollback arm");
        failPersist[0] = true;
        failure(() -> rbAuth.redeemRemoteSecret("HA", rbSecret, null), 500, "credential store failed");
        eq(0, rbAuth.clients().size(), "bootstrap persist failure rolls back client");
        failPersist[0] = false;
        Auth.RedemptionResult rbOk = rbAuth.redeemRemoteSecret("HA", rbSecret, null);
        eq("bootstrap", rbOk.method, "bootstrap succeeds after rollback");
        Auth.Client rbAdmin = rbAuth.authorize("Bearer " + rbOk.token);
        Map<String, Object> rbInv = rbAuth.createInvite(rbAdmin, "sender", null, 300);
        failPersist[0] = true;
        failure(() -> rbAuth.redeemRemoteSecret("Phone", rbInv.get("invite"), null), 500, "credential store failed");
        eq(1, rbAuth.clients().size(), "invite persist failure rolls back client");
        eq(1, rbAuth.listInvites().size(), "invite persist failure restores invite");
        failPersist[0] = false;
        // Removing all clients clears active invites.
        rbAuth.remove(rbAdmin);
        eq(0, rbAuth.listInvites().size(), "removing last client clears active invites");
        // FIFO cap 16 for consumed_bootstrap_nonces.
        String firstNonce = rbNonce;
        String latestNonce = rbNonce;
        for (int i = 0; i < 16; i++) {
            String s = randomBootstrapSecret(rng);
            latestNonce = randomHex16(rng);
            eq(true, rbAuth.armBootstrap(sha256Hex("bootstrap\0" + s), latestNonce, 600, null), "fifo arm " + i);
            Auth.RedemptionResult res = rbAuth.redeemRemoteSecret("HA" + i, s, null);
            rbAuth.remove(rbAuth.authorize("Bearer " + res.token));
        }
        List<?> nonces = (List<?>) Json.parse(rollbackFake.saved).get("consumed_bootstrap_nonces");
        eq(16, nonces.size(), "consumed_bootstrap_nonces capped at 16");
        check(!nonces.contains(firstNonce) && nonces.contains(latestNonce), "oldest nonce evicted FIFO");
        // Closed Auth returns 503 service stopped.
        rbAuth.close();
        failure(() -> rbAuth.redeemRemoteSecret("HA", rbSecret, null), 503, "service stopped");

        // (j) Capacity 16 -> 409 too many clients (takes precedence over already paired on hb_).
        Fake full = new Fake();
        String fullAdmin = bearer(full.issue("admin0"));
        for (int i = 1; i < 16; i++) full.issue("client" + i);
        error(full.request("POST", "/v1/clients/invite", fullAdmin, Json.stringify(Json.fields("role", "sender"))),
                409, "too many clients");
        error(full.request("POST", "/v1/pair/redeem", "", Json.stringify(Json.fields("client", "Extra", "secret", secret1))),
                409, "too many clients");
        error(full.request("POST", "/v1/pair/redeem", "", Json.stringify(Json.fields("client", "Extra", "secret", badHi))),
                409, "too many clients");

        pass("remotePairing: remote_pairing_v1 bootstrap, invites, non-escalation, replay, lockout, rollback and auth.json round-trip");
    }

    /** PLAN-20261218-cross-platform-diagnostics T01: herald_diag_v1 Android TV receiver diagnostics. */
    @SuppressWarnings("unchecked")
    static void testDiagnostics() throws Exception {
        // (1) Canonical golden privacy fixture & strict allowlist normalization.
        long[] clock = {1_000_000L};
        Map<String, Object> hostilePlatform = new LinkedHashMap<>();
        hostilePlatform.put("os", "android");
        hostilePlatform.put("os_version", "192.0.2.1");
        hostilePlatform.put("arch", "arm64");
        hostilePlatform.put("edition", "standard");
        hostilePlatform.put("api_level", 34);
        hostilePlatform.put("webview_available", true);
        hostilePlatform.put("webview_major", 131);
        hostilePlatform.put("surface_paths", Arrays.asList("TextureView", "WebView", "ImageView", "other", "evil"));
        hostilePlatform.put("card_id", "front_door");
        hostilePlatform.put("url", "rtsp://user:pass@10.0.0.5/live");
        hostilePlatform.put("extra_secret", "tok_123");
        MediaDiagnostics goldenDiag = new MediaDiagnostics(() -> clock[0], hostilePlatform,
                () -> Json.fields("probed", true, "h264", true, "h264_hw", true, "h264_sw", true,
                        "extra_secret", "tok_123", "card_id", "front_door"));
        MediaDiagnostics.Attempt goldenAttempt = goldenDiag.startAttempt("card", "rtsp", "exoplayer");
        goldenAttempt.surfacePath("TextureView");
        goldenAttempt.stageAtOffset("start", 0);
        goldenAttempt.stageAtOffset("offer", 42);
        goldenAttempt.stageAtOffset("first_frame", 1250);
        goldenAttempt.stageAtOffset("evil_stage", 5);
        goldenAttempt.stageAtOffset("offer_neg", -1);
        goldenAttempt.stageAtOffset("answer", -1);
        goldenAttempt.sample(Json.fields(
                "codec", "h264", "hw_decoder", true, "width", 1280, "height", 720, "fps", 25,
                "card_id", "front_door", "url", "rtsp://user:pass@10.0.0.5/live", "extra_secret", "tok_123"));
        goldenAttempt.complete("failed_after_frame", "rtsp://10.0.0.5 refused");

        Map<String, Object> goldenSnap = goldenDiag.snapshot();
        String goldenJson = Json.stringify(goldenSnap);
        for (String forbidden : Arrays.asList("192.0.2.1", "front_door", "rtsp://", "user:pass",
                "10.0.0.5", "evil_stage", "offer_neg", "tok_123")) {
            check(!goldenJson.contains(forbidden), "golden fixture leaks " + forbidden + ": " + goldenJson);
        }
        eq("herald_diag_v1", goldenSnap.get("schema"), "golden schema");
        eq(true, goldenSnap.get("ok"), "golden ok");
        Map<String, Object> gPlatform = (Map<String, Object>) goldenSnap.get("platform");
        eq("unknown", gPlatform.get("os_version"), "golden hostile os_version normalized");
        eq(List.of("TextureView", "WebView", "ImageView"), gPlatform.get("surface_paths"), "surface_paths excludes other/evil");
        List<Map<String, Object>> gAttempts = (List<Map<String, Object>>) goldenSnap.get("media_attempts");
        eq(1, gAttempts.size(), "one golden attempt");
        Map<String, Object> gAtt = gAttempts.get(0);
        eq("unknown", gAtt.get("failure_reason"), "golden hostile failure_reason normalized");
        eq(Json.fields("start", 0L, "offer", 42L, "first_frame", 1250L), gAtt.get("stages_ms"), "golden stages_ms");
        eq("first_frame", gAtt.get("furthest_stage"), "golden furthest_stage");
        eq(1250L, gAtt.get("first_frame_ms"), "golden first_frame_ms");
        eq("h264", gAtt.get("codec"), "golden codec");
        eq(true, gAtt.get("hw_decoder"), "golden hw_decoder");
        eq(1280, gAtt.get("width"), "golden width");
        eq(720, gAtt.get("height"), "golden height");
        eq(25, gAtt.get("fps"), "golden fps");
        eq(null, goldenSnap.get("last_probe"), "last_probe initially null");

        // Helper normalizers.
        eq("14", MediaDiagnostics.normalizeAndroidRelease("14"), "android release major");
        eq("8.1", MediaDiagnostics.normalizeAndroidRelease("8.1.0"), "android release major.minor.patch");
        eq("unknown", MediaDiagnostics.normalizeAndroidRelease("192.0.2.1"), "android release rejects ipv4");
        eq("unknown", MediaDiagnostics.normalizeAndroidRelease("14-beta"), "android release rejects suffix");
        eq("arm64", MediaDiagnostics.normalizeArch("arm64-v8a"), "arch arm64-v8a");
        eq("arm", MediaDiagnostics.normalizeArch("armeabi-v7a"), "arch armeabi-v7a");
        eq("x86_64", MediaDiagnostics.normalizeArch("x86_64"), "arch x86_64");
        eq("unknown", MediaDiagnostics.normalizeArch("mips"), "arch unknown");
        eq(131, MediaDiagnostics.parseMajorVersion("131.0.6778.200"), "webview major");
        eq(null, MediaDiagnostics.parseMajorVersion("bad"), "webview bad version");
        eq(null, MediaDiagnostics.parseMajorVersion(null), "webview null version");
        eq("rtsps", MediaDiagnostics.transportForVideo(Json.fields("url", "rtsps://10.0.0.5:7441/s")), "transport rtsps");
        eq("rtsp", MediaDiagnostics.transportForVideo(Json.fields("url", "rtsp://10.0.0.5:554/s")), "transport rtsp");
        eq("hls", MediaDiagnostics.transportForVideo(Json.fields("url", "https://cam.local/live/index.m3u8?k=1")), "transport hls");
        eq("direct", MediaDiagnostics.transportForVideo(Json.fields("url", "http://cam.local/stream.mp4")), "transport direct");
        eq("webrtc", MediaDiagnostics.transportForVideo(Json.fields("webrtc", Json.fields("token", "1~abc"))), "transport webrtc");
        eq("whep", MediaDiagnostics.transportForVideo(Json.fields("whep", "http://cam.local/whep")), "transport whep");

        // (2) CameraPerf log==null (zero logcat/JSON/SHA-256 work), pre-attempt exclusion, milestone ladder,
        //     stall counting before dedup, delta accumulation (reset==1 ignored, no hw/efficient inference,
        //     no delta/absolute mixing), stage cap <= 24, and idempotent terminal complete().
        clock[0] = 5_000L;
        MediaDiagnostics lifeDiag = new MediaDiagnostics(() -> clock[0],
                MediaDiagnostics.platform("android", "14", 34, "arm64", "standard", true, 130,
                        List.of("TextureView", "WebView", "ImageView")));
        CameraPerf.Window silentWindow = new CameraPerf.Window(() -> clock[0], null, lifeDiag);
        clock[0] += 50;
        silentWindow.attach();
        CameraPerf.Tile silentTile = new CameraPerf.Tile(silentWindow, 0, 0, 0, "broker", "card", "monitor", "webrtc");
        clock[0] += 100;
        CameraPerf perf = silentTile.start();
        perf.bind("SECRET_TOKEN_should_not_be_hashed_123456", 9);
        MediaDiagnostics.Attempt att = perf.attempt();
        att.engine("webview");
        att.surfacePath("WebView");
        clock[0] += 30; perf.stage("offer");
        clock[0] += 20; perf.stage("gather_ready");
        clock[0] += 10; perf.stage("gather_cap"); // equal rank: must not overwrite gather_ready
        clock[0] += 40; perf.stage("answer");
        clock[0] += 10; perf.stage("page"); // earlier rank: must not regress furthest_stage
        clock[0] += 100; perf.stage("stall");
        clock[0] += 200; perf.stage("stall"); // second stall increments counter before stages_ms dedup
        // Reset interval: deltas ignored, instantaneous fields still applied; hw_decoder NOT inferred from efficient.
        perf.sample(Json.fields("origin", 1, "reset", 1, "packets", 99, "lost", 9, "decoded", 50,
                "dropped", 5, "keys", 3, "freezes", 2, "shown", 40, "codec", 1, "efficient", 1,
                "width", 1920, "height", 1080, "fps", 30, "jitter_us", 12000, "decode_us", 3500, "buffer_us", 21000));
        clock[0] += 1000;
        perf.sample(Json.fields("origin", 1, "reset", 0, "packets", 10, "lost", 2, "decoded", 8,
                "dropped", 1, "keys", 1, "freezes", 1, "shown", 7, "jitter_us", 15000, "decode_us", 4500, "buffer_us", 32000));
        clock[0] += 1000;
        perf.sample(Json.fields("origin", 1, "reset", 0, "packets", 20, "lost", 1, "decoded", 12,
                "dropped", 0, "keys", 2, "freezes", 0, "shown", 11));
        att.frames(9999); // Must NOT mix absolute count into delta mode!
        clock[0] += 50; perf.stage("presented");
        clock[0] += 50; perf.stage("failure"); // Must NOT overwrite furthest_stage!
        att.complete("ended", null);
        att.complete("timeout", "connect"); // Idempotent: ignored after terminal outcome
        att.stage("first_frame"); // Ignored after terminal outcome

        Map<String, Object> attRow = ((List<Map<String, Object>>) lifeDiag.snapshot().get("media_attempts")).get(0);
        eq("monitor", attRow.get("mode"), "monitor mode normalized");
        eq("webrtc", attRow.get("transport"), "webrtc transport");
        eq("webview", attRow.get("engine"), "webview engine");
        eq("ended", attRow.get("outcome"), "idempotent terminal ended");
        eq(null, attRow.get("failure_reason"), "no failure reason after ended");
        eq("presented", attRow.get("furthest_stage"), "furthest_stage monotonic and not overwritten by failure");
        Map<String, Object> attStages = (Map<String, Object>) attRow.get("stages_ms");
        check(!attStages.containsKey("admit") && !attStages.containsKey("attach") && !attStages.containsKey("arrive"),
                "pre-attempt stages excluded from stages_ms");
        eq(0L, attStages.get("start"), "start offset 0");
        eq(0L, attStages.get("create"), "create offset 0");
        eq(210L, attStages.get("stall"), "first stall offset kept");
        eq(2L, attRow.get("stalls"), "stall counter incremented before dedup");
        eq(30L, attRow.get("packets_received"), "reset==1 ignored, deltas accumulated");
        eq(3L, attRow.get("packets_lost"), "packets_lost accumulated");
        eq(20L, attRow.get("frames_decoded"), "frames_decoded accumulated");
        eq(1L, attRow.get("frames_dropped"), "frames_dropped accumulated");
        eq(3L, attRow.get("keyframes"), "keyframes accumulated");
        eq(1L, attRow.get("freezes"), "freezes accumulated");
        eq(18L, attRow.get("frames_rendered"), "WebRTC shown deltas accumulated without absolute mixing");
        eq("h264", attRow.get("codec"), "codec 1 -> h264");
        eq(null, attRow.get("hw_decoder"), "hw_decoder never inferred from power_efficient");
        eq(true, attRow.get("power_efficient"), "power_efficient recorded independently");
        eq(15, attRow.get("jitter_ms"), "jitter_us -> ms");
        eq(4, attRow.get("decode_avg_ms"), "decode_us -> ms");
        eq(32, attRow.get("buffer_avg_ms"), "buffer_us -> ms");

        // ExoPlayer origin==3 released + fallback to output, and MJPEG absolute frames isolation.
        MediaDiagnostics.Attempt exoAtt = lifeDiag.startAttempt("card", "rtsp", "exoplayer");
        exoAtt.sample(Json.fields("origin", 3, "reset", 0, "released", 12, "output", 15, "dropped", 2, "codec", 5, "hw", 1));
        exoAtt.sample(Json.fields("origin", 3, "reset", 0, "released", null, "output", 5, "dropped", 1));
        exoAtt.rtspSetup("added");
        exoAtt.softwareRetry(true);
        exoAtt.mutedRetry(true);
        exoAtt.complete("ended", null);
        Map<String, Object> exoRow = ((List<Map<String, Object>>) lifeDiag.snapshot().get("media_attempts")).get(1);
        eq(17L, exoRow.get("frames_rendered"), "exo released + fallback output");
        eq(3L, exoRow.get("frames_dropped"), "exo dropped");
        eq("h265", exoRow.get("codec"), "codec 5 -> h265");
        eq(true, exoRow.get("hw_decoder"), "hw 1 -> true");
        eq("added", exoRow.get("rtsp_setup"), "rtsp_setup");
        eq(true, exoRow.get("software_retry"), "software_retry");
        eq(true, exoRow.get("muted_retry"), "muted_retry");

        MediaDiagnostics.Attempt mjpegAtt = lifeDiag.startAttempt("card", "fallback", "mjpeg");
        mjpegAtt.fallbackFrom("rtsp");
        mjpegAtt.frames(5);
        mjpegAtt.frames(3);
        mjpegAtt.frames(10);
        mjpegAtt.sample(Json.fields("origin", 3, "reset", 0, "released", 50)); // must not mix delta into absolute
        mjpegAtt.complete("ended", null);
        Map<String, Object> mjpegRow = ((List<Map<String, Object>>) lifeDiag.snapshot().get("media_attempts")).get(2);
        eq("rtsp", mjpegRow.get("fallback_from"), "fallback_from");
        eq(10L, mjpegRow.get("frames_rendered"), "absolute latch without delta mixing");

        // stages_ms <= 24 cap even when all 29 stage names are fed.
        MediaDiagnostics.Attempt manyStages = lifeDiag.startAttempt("wall", "webrtc", "webview");
        String[] all29 = {"start", "create", "page", "peer", "ice_gathering", "offer", "gather_ready", "gather_cap",
                "dispatch", "answer", "ice_connected", "dtls_connected", "connected", "track", "first_rtp", "packet",
                "first_keyframe", "received", "first_segment", "decoded", "prepared", "playing_estimate",
                "first_release", "presented", "first_frame", "stall", "stall_end", "timeout", "failure"};
        for (int i = 0; i < all29.length; i++) manyStages.stageAtOffset(all29[i], i * 10L);
        List<Map<String, Object>> lifeList = (List<Map<String, Object>>) lifeDiag.snapshot().get("media_attempts");
        Map<String, Object> manyRow = lifeList.get(lifeList.size() - 1);
        eq(24, ((Map<?, ?>) manyRow.get("stages_ms")).size(), "stages_ms capped at 24");
        eq("first_frame", manyRow.get("furthest_stage"), "furthest_stage still advances past 24-stage map cap");
        eq(1L, manyRow.get("stalls"), "stall counter still increments even when stages_ms is full");

        // (3) FIFO 5-attempt eviction + detached handle no-op + seq wraparound (10_000_000 -> 1).
        MediaDiagnostics ringDiag = new MediaDiagnostics(() -> clock[0],
                MediaDiagnostics.platform("android", "14", 34, "arm64", "standard", true, 130,
                        List.of("TextureView", "WebView", "ImageView")));
        List<MediaDiagnostics.Attempt> created = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            clock[0] += 1000;
            MediaDiagnostics.Attempt a = ringDiag.startAttempt("card", "direct", "exoplayer");
            for (int s = 0; s < 15; s++) a.stageAtOffset(all29[s], s * 10L);
            a.sample(Json.fields("origin", 3, "reset", 0, "released", 100, "dropped", 2,
                    "width", 1920, "height", 1080, "fps", 30, "codec", 1, "hw", 1, "efficient", 1,
                    "jitter_us", 8000, "decode_us", 2000, "buffer_us", 15000));
            created.add(a);
        }
        MediaDiagnostics.Attempt evicted = created.get(0);
        eq(true, evicted.isDetached(), "oldest attempt marked detached on 6th start");
        eq(false, evicted.isActive(), "detached attempt is not active");
        evicted.stage("first_frame");
        evicted.complete("timeout", "connect"); // no-op on detached handle

        List<Map<String, Object>> ringRows = (List<Map<String, Object>>) ringDiag.snapshot().get("media_attempts");
        eq(5, ringRows.size(), "FIFO ring capped at 5 attempts");
        eq(2, ringRows.get(0).get("seq"), "oldest remaining seq is 2");
        eq(6, ringRows.get(4).get("seq"), "newest seq is 6");

        // (4) Full snapshot <= 16384 bytes AND maxBytes serializer cap drops oldest copy entries without mutating live ring.
        ringDiag.recordProbe(Json.fields("ok", true, "elapsed_ms", 120,
                "checks", Json.fields("decoder_h264", "hw", "webview", "ok")), 120);
        Map<String, Object> fullSnap = ringDiag.snapshot();
        byte[] fullBytes = Json.stringify(fullSnap).getBytes(StandardCharsets.UTF_8);
        check(fullBytes.length <= MediaDiagnostics.MAX_SNAPSHOT_BYTES,
                "full 5-attempt snapshot fits <= 16384 bytes, got " + fullBytes.length);
        eq(5, ((List<?>) fullSnap.get("media_attempts")).size(), "all 5 attempts present at 16384 budget");

        int tightBudget = fullBytes.length - 100;
        Map<String, Object> trimmedSnap = ringDiag.snapshot(tightBudget);
        byte[] trimmedBytes = Json.stringify(trimmedSnap).getBytes(StandardCharsets.UTF_8);
        check(trimmedBytes.length <= tightBudget, "trimmed snapshot respects maxBytes");
        List<Map<String, Object>> trimmedRows = (List<Map<String, Object>>) trimmedSnap.get("media_attempts");
        check(trimmedRows.size() < 5 && !trimmedRows.isEmpty(), "oldest attempts dropped from copy");
        eq(6, trimmedRows.get(trimmedRows.size() - 1).get("seq"), "newest attempt retained after maxBytes trim");
        eq(5, ((List<?>) ringDiag.snapshot().get("media_attempts")).size(),
                "maxBytes trim never mutates live ring buffer");

        // seq wraparound from MAX_SEQ -> 1.
        ringDiag.setNextSeqForTest(MediaDiagnostics.MAX_SEQ);
        MediaDiagnostics.Attempt wrapped = ringDiag.startAttempt("card", "direct", "exoplayer");
        eq(1, wrapped.seq, "seq wraps from 10000000 to 1");

        // (5) GET /v1/status diagnostics_v1=true + unified 8-step route precedence on /v1/diagnostics & /v1/diagnostics/probe.
        Fake f = new Fake();
        f.diagnostics = new MediaDiagnostics(() -> f.now,
                MediaDiagnostics.platform("android", "14", 34, "arm64", "standard", true, 130,
                        List.of("TextureView", "WebView", "ImageView")),
                () -> Json.fields("probed", true, "h264", true, "h264_hw", true, "h264_sw", true));
        f.probeGate = new MediaDiagnostics.ProbeGate(f.diagnostics, System::currentTimeMillis);
        f.probeTask = deadlineMs -> Json.fields("ok", true, "elapsed_ms", 12,
                "checks", Json.fields("decoder_h264", "hw", "webview", "ok"));

        String adminToken = f.issue("Admin");
        String adminAuth = bearer(adminToken);
        Map<String, Object> mgrInv = ok(f.request("POST", "/v1/clients/invite", adminAuth, Json.stringify(Json.fields("role", "manager"))));
        Map<String, Object> sndInv = ok(f.request("POST", "/v1/clients/invite", adminAuth, Json.stringify(Json.fields("role", "sender"))));
        Map<String, Object> hhdInv = ok(f.request("POST", "/v1/clients/invite", adminAuth, Json.stringify(Json.fields("role", "household"))));
        String mgrAuth = bearer((String) ok(f.request("POST", "/v1/pair/redeem", "",
                Json.stringify(Json.fields("client", "Mgr", "secret", mgrInv.get("invite"))))).get("token"));
        String senderAuth = bearer((String) ok(f.request("POST", "/v1/pair/redeem", "",
                Json.stringify(Json.fields("client", "Snd", "secret", sndInv.get("invite"))))).get("token"));
        String houseAuth = bearer((String) ok(f.request("POST", "/v1/pair/redeem", "",
                Json.stringify(Json.fields("client", "Hhd", "secret", hhdInv.get("invite"))))).get("token"));

        eq(true, ok(f.request("GET", "/v1/status", adminAuth, "")).get("diagnostics_v1"), "status advertises diagnostics_v1");
        check(!ok(f.request("GET", "/v1/info", "", "")).containsKey("diagnostics_v1"), "/v1/info stays unauthenticated/unchanged");

        // Precedence 1: bad HTTP head -> 400 bad request
        error(run(f.api, stream("BADLINE\r\n\r\n")), 400, "bad request");
        // Precedence 2: 65537 body -> 413 body too large EVEN WITH bad auth (on both routes)
        String big65537 = "x".repeat(65537);
        String exact65536 = " ".repeat(65534) + "{}";
        error(f.request("GET", "/v1/diagnostics", bearer("invalid"), big65537), 413, "body too large");
        error(f.request("POST", "/v1/diagnostics/probe", bearer("invalid"), big65537), 413, "body too large");
        // Exact 65536 body passes size gate and hits 401 unauthorized when auth is invalid
        error(f.request("POST", "/v1/diagnostics/probe", bearer("invalid"), exact65536), 401, "unauthorized");
        // Precedence 3: missing/bad bearer -> 401 unauthorized
        error(f.request("GET", "/v1/diagnostics", "", ""), 401, "unauthorized");
        error(f.request("POST", "/v1/diagnostics/probe", "", ""), 401, "unauthorized");
        // Precedence 4: sender & household -> 403 access denied (before 405 method check!)
        for (String lowAuth : List.of(senderAuth, houseAuth)) {
            error(f.request("GET", "/v1/diagnostics", lowAuth, ""), 403, "access denied");
            error(f.request("POST", "/v1/diagnostics", lowAuth, ""), 403, "access denied");
            error(f.request("POST", "/v1/diagnostics/probe", lowAuth, ""), 403, "access denied");
            error(f.request("GET", "/v1/diagnostics/probe", lowAuth, ""), 403, "access denied");
        }
        // Admin and manager both succeed on GET /v1/diagnostics and POST /v1/diagnostics/probe
        for (String okAuth : List.of(adminAuth, mgrAuth)) {
            Map<String, Object> d = ok(f.request("GET", "/v1/diagnostics", okAuth, ""));
            eq("herald_diag_v1", d.get("schema"), "GET /v1/diagnostics schema");
            Map<String, Object> p = ok(f.request("POST", "/v1/diagnostics/probe", okAuth, ""));
            eq("herald_diag_v1", p.get("schema"), "POST /v1/diagnostics/probe empty body schema");
            Map<String, Object> inner = (Map<String, Object>) p.get("probe");
            eq(true, inner.get("ok"), "probe.ok true");
            eq(0.0, inner.get("age_s"), "direct POST probe age_s is 0");
            ok(f.request("POST", "/v1/diagnostics/probe", okAuth, "{}"));
        }
        // Precedence 5: wrong method -> 405 method not allowed
        error(f.request("POST", "/v1/diagnostics", adminAuth, "{}"), 405, "method not allowed");
        error(f.request("GET", "/v1/diagnostics/probe", adminAuth, ""), 405, "method not allowed");
        error(f.request("DELETE", "/v1/diagnostics/probe", adminAuth, ""), 405, "method not allowed");
        // Precedence 6: body validation on POST /v1/diagnostics/probe
        error(f.request("POST", "/v1/diagnostics/probe", adminAuth, "{"), 400, "bad json");
        error(f.request("POST", "/v1/diagnostics/probe", adminAuth, "[]"), 400, "bad json");
        error(f.request("POST", "/v1/diagnostics/probe", adminAuth, "123"), 400, "bad json");
        error(f.request("POST", "/v1/diagnostics/probe", adminAuth, "null"), 400, "bad json");
        error(f.request("POST", "/v1/diagnostics/probe", adminAuth, "{\"extra\":true}"), 400, "bad request");

        // Precedence 7: active video guard (409 busy) — and verify 405/400 precede 409!
        f.post("plain", "title", "Text only");
        eq(false, f.cards.hasActiveVideo(), "text card is not active video");
        ok(f.request("POST", "/v1/diagnostics/probe", adminAuth, ""));
        CardSpec liveVideo = videoSpec(f, Json.fields("url", "rtsp://fixture.invalid/live"));
        f.cards.post(liveVideo);
        eq(true, f.cards.hasActiveVideo(), "showing video card is active video");
        error(f.request("GET", "/v1/diagnostics/probe", adminAuth, ""), 405, "method not allowed");
        error(f.request("POST", "/v1/diagnostics/probe", adminAuth, "{\"k\":1}"), 400, "bad request");
        error(f.request("POST", "/v1/diagnostics/probe", adminAuth, "{"), 400, "bad json");
        error(f.request("POST", "/v1/diagnostics/probe", adminAuth, ""), 409, "busy");
        error(f.request("POST", "/v1/diagnostics/probe", adminAuth, "{}"), 409, "busy");
        // Screen off -> video card not showing -> hasActiveVideo false
        f.screen = false;
        eq(false, f.cards.hasActiveVideo(), "screen off means no showing video");
        f.screen = true;
        f.cards.delete(liveVideo.id);
        eq(false, f.cards.hasActiveVideo(), "deleted video clears active video");
        // Wall monitor counts as active video
        MonitorSpec wallMon = new MonitorSpec(Json.fields("id", "wall1", "mode", "wall",
                "streams", List.of(Json.fields("url", "rtsp://fixture.invalid/a"), Json.fields("url", "rtsp://fixture.invalid/b"))),
                f.settings);
        f.cards.postMonitor(wallMon);
        eq(true, f.cards.hasActiveVideo(), "showing wall monitor is active video");
        error(f.request("POST", "/v1/diagnostics/probe", adminAuth, ""), 409, "busy");
        f.cards.delete("wall1");
        eq(false, f.cards.hasActiveVideo(), "deleted wall clears active video");

        // (6) ProbeGate concurrency, timeout, late-worker non-overwrite, admission held until worker exit, and cancel().
        MediaDiagnostics gateDiag = new MediaDiagnostics(System::currentTimeMillis,
                MediaDiagnostics.platform("android", "14", 34, "arm64", "standard", true, 130,
                        List.of("TextureView", "WebView", "ImageView")));
        MediaDiagnostics.ProbeGate gate = new MediaDiagnostics.ProbeGate(gateDiag, System::currentTimeMillis);
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch releaseWorker = new CountDownLatch(1);
        CountDownLatch workerDone = new CountDownLatch(1);

        f.diagnostics = gateDiag;
        f.probeGate = gate;
        f.probeTimeoutMs = 120L;
        f.probeTask = deadlineMs -> {
            entered.countDown();
            try {
                while (releaseWorker.getCount() > 0) {
                    try { releaseWorker.await(5, TimeUnit.SECONDS); }
                    catch (InterruptedException ignored) { /* Stay blocked until test explicitly releases. */ }
                }
                return Json.fields("ok", true, "elapsed_ms", 25,
                        "checks", Json.fields("decoder_h264", "hw", "webview", "ok"));
            } finally {
                workerDone.countDown();
            }
        };

        FutureTask<Reply> slowHttp = new FutureTask<>(() -> f.request("POST", "/v1/diagnostics/probe", adminAuth, ""));
        Thread callerThread = new Thread(slowHttp, "test-probe-caller");
        callerThread.start();
        check(entered.await(3, TimeUnit.SECONDS), "probe worker started");
        // Precedence 8: concurrent POST /v1/diagnostics/probe returns 409 busy while worker runs
        error(f.request("POST", "/v1/diagnostics/probe", adminAuth, ""), 409, "busy");

        // Wait for caller 1 to hit the 120 ms timeout
        Reply timedOutReply = slowHttp.get(3, TimeUnit.SECONDS);
        Map<String, Object> timedOutBody = ok(timedOutReply);
        Map<String, Object> timedOutProbe = (Map<String, Object>) timedOutBody.get("probe");
        eq(false, timedOutProbe.get("ok"), "timeout probe.ok is false");
        eq("timeout", timedOutProbe.get("failure_reason"), "timeout failure_reason");
        eq(0.0, timedOutProbe.get("age_s"), "timeout reply age_s is 0");

        // Admission MUST STILL be held until the timed-out worker actually exits!
        error(f.request("POST", "/v1/diagnostics/probe", adminAuth, ""), 409, "busy");

        // Now release the stuck worker and wait for it to exit
        releaseWorker.countDown();
        check(workerDone.await(3, TimeUnit.SECONDS), "slow worker finished");
        long waitUntil = System.currentTimeMillis() + 2000L;
        while (gate.isRunning() && System.currentTimeMillis() < waitUntil) Thread.sleep(5);
        check(!gate.isRunning(), "gate released once worker exited");

        // Late worker MUST NOT have overwritten the timeout last_probe!
        Map<String, Object> afterLateSnap = gateDiag.snapshot();
        Map<String, Object> keptProbe = (Map<String, Object>) afterLateSnap.get("last_probe");
        eq(false, keptProbe.get("ok"), "late worker did not overwrite timeout probe.ok");
        eq("timeout", keptProbe.get("failure_reason"), "late worker did not overwrite timeout failure_reason");

        // Subsequent probe now succeeds cleanly and replaces last_probe
        f.probeTimeoutMs = 5000L;
        f.probeTask = deadlineMs -> Json.fields("ok", true, "elapsed_ms", 18,
                "checks", Json.fields("decoder_h264", "hw", "webview", "ok"));
        Map<String, Object> freshReply = ok(f.request("POST", "/v1/diagnostics/probe", adminAuth, ""));
        eq(true, ((Map<?, ?>) freshReply.get("probe")).get("ok"), "fresh probe after exit succeeds");
        eq("hw", ((Map<?, ?>) ((Map<?, ?>) gateDiag.snapshot().get("last_probe")).get("checks")).get("decoder_h264"),
                "fresh probe cached as last_probe");

        // ProbeGate cancel() wakes blocked caller promptly with 503 service stopped
        MediaDiagnostics.ProbeGate cancelGate = new MediaDiagnostics.ProbeGate(gateDiag, System::currentTimeMillis);
        CountDownLatch cancelEntered = new CountDownLatch(1);
        CountDownLatch cancelRelease = new CountDownLatch(1);
        FutureTask<Integer> cancelCaller = new FutureTask<>(() -> {
            try {
                cancelGate.run(5000L, deadlineMs -> {
                    cancelEntered.countDown();
                    try { cancelRelease.await(5, TimeUnit.SECONDS); } catch (InterruptedException ignored) {}
                    return Json.fields("ok", true, "checks", Json.fields());
                });
                return 200;
            } catch (Api.Failure ex) {
                eq("service stopped", ex.getMessage(), "cancel error message");
                return ex.status;
            }
        });
        new Thread(cancelCaller, "test-probe-cancel").start();
        check(cancelEntered.await(3, TimeUnit.SECONDS), "cancel worker entered");
        cancelGate.cancel();
        eq(503, cancelCaller.get(3, TimeUnit.SECONDS), "cancel wakes caller with 503");
        cancelRelease.countDown();

        // (7) MediaState pre-release diagOutcome() ordering (before releasePlayer(), no duplicate on failed->release).
        String backupUrl = "http://fixture.invalid/backup.mjpg";
        Map<String, Object> backupVideo = Json.fields("url", "rtsp://fixture.invalid/live",
                "fallback", Json.fields("mjpeg", backupUrl));
        PlaybackFailure connectErr = PlaybackFailure.of(2001, new java.net.ConnectException("refused"),
                "rtsp://fixture.invalid/live");
        final class TraceOutput implements MediaState.Output {
            final List<String> trace = new ArrayList<>();
            @Override public void diagOutcome(String outcome, String failure, String fallback) {
                trace.add("diag:" + outcome + ":" + failure + ":" + fallback);
            }
            @Override public void releasePlayer() { trace.add("releasePlayer"); }
            @Override public void show(boolean playing, String caption) {}
            @Override public void receipt(String state, boolean afterFirstFrame, String failure, String fallback) {
                trace.add("receipt:" + state + ":" + afterFirstFrame + ":" + failure + ":" + fallback);
            }
            @Override public boolean canFallBack() { return true; }
            @Override public void startFallback(String url) { trace.add("startFallback"); }
        }
        TraceOutput t1 = new TraceOutput();
        MediaState ms1 = new MediaState(videoSpec(f, backupVideo), f, t1);
        ms1.failed(ms1.generation, connectErr);
        eq(List.of("diag:fallback:connect:null", "releasePlayer", "startFallback"), t1.trace,
                "primary->fallback calls diagOutcome before releasePlayer without public receipt");
        t1.trace.clear();
        ms1.timeout(ms1.generation);
        eq(List.of("diag:failed_before_frame:no_picture:connect", "releasePlayer",
                "receipt:failed:false:no_picture:connect"), t1.trace,
                "backup failure calls diagOutcome once before releasePlayer, then receipt");

        TraceOutput t2 = new TraceOutput();
        MediaState ms2 = new MediaState(videoSpec(f, backupVideo), f, t2);
        ms2.firstFrame(ms2.generation);
        t2.trace.clear();
        ms2.failed(ms2.generation, connectErr);
        eq(List.of("diag:failed_after_frame:connect:null", "releasePlayer",
                "receipt:failed:true:connect:null"), t2.trace,
                "post-frame failure emits failed_after_frame before releasePlayer");

        TraceOutput t3 = new TraceOutput();
        MediaState ms3 = new MediaState(videoSpec(f, backupVideo), f, t3);
        ms3.firstFrame(ms3.generation);
        t3.trace.clear();
        ms3.release();
        ms3.release();
        eq(List.of("diag:ended:null:null", "releasePlayer"), t3.trace,
                "clean release after frame emits ended once before releasePlayer");

        TraceOutput t4 = new TraceOutput();
        MediaState ms4 = new MediaState(videoSpec(f, backupVideo), f, t4);
        ms4.release();
        eq(List.of("diag:cancelled:null:null", "releasePlayer"), t4.trace,
                "release before frame emits cancelled before releasePlayer");

        // (8) CardBoard video card.media diagnostic_seq emission.
        Fake g = new Fake();
        CardSpec seqSpec = videoSpec(g, Json.fields("url", "rtsp://fixture.invalid/seq"));
        g.cards.post(seqSpec);
        long evCursor = g.events.latest();
        check(g.cards.videoMedia(seqSpec, "playing", false, null, null, 42) >= 0, "videoMedia playing with seq");
        check(g.cards.videoMedia(seqSpec, "failed", false, "connect", null, 0) >= 0, "videoMedia failed with seq 0");
        check(g.cards.videoMedia(seqSpec, "playing", false, null, "connect", 43) >= 0, "videoMedia backup playing with seq");
        List<?> seqEvents = g.since(evCursor);
        eq(3, seqEvents.size(), "three video card.media events");
        Map<?, ?> ev1 = (Map<?, ?>) seqEvents.get(0);
        eq(42, ev1.get("diagnostic_seq"), "diagnostic_seq emitted as integer");
        Map<?, ?> ev2 = (Map<?, ?>) seqEvents.get(1);
        check(!ev2.containsKey("diagnostic_seq"), "diagnostic_seq omitted when <= 0");
        Map<?, ?> ev3 = (Map<?, ?>) seqEvents.get(2);
        eq(43, ev3.get("diagnostic_seq"), "backup event emits its own diagnostic_seq");
        eq("connect", ev3.get("fallback"), "backup event keeps fallback reason");

        pass("diagnostics: herald_diag_v1 golden privacy, lifecycle, FIFO/maxBytes, route precedence, ProbeGate, MediaState ordering, and diagnostic_seq");
    }

    static void firstSetMotifs() throws IOException {
        eq(74, Look.BUILTIN_IDS.size(), "74 built-in Looks");
        eq(10, Entitlements.FREE_LOOKS.size(), "10 Free Looks unchanged");
        List<String> firstIds = List.of("fanfare", "porcelain", "index", "canopy", "whisper", "stereo", "odeon",
                "koi", "departures", "aperture", "bonbon", "extra-life", "cutout", "louver", "form-club");
        for (String id : firstIds) {
            Look look = Look.builtin(id);
            check(look != null, "built-in exists: " + id);
            check(Entitlements.isProBuiltinLook(id), id + " is Pro");
            check(LookMotif.isActive(look.style), id + " has active motif");
            LookMotif.MotifPalette pal = LookMotif.MotifPalette.resolve(look.style, (String) look.style.get("icon_color"), true);
            LookMotif.LiveLevel lv = LookMotif.LiveLevel.fromMeterOrState(70.0, 0.0, 100.0, "on");
            check(!LookMotif.buildCard(pal, look.style, 560, 244, lv).ops.isEmpty(), id + " card draw ops");
            check(!LookMotif.buildChip(pal, look.style, 288, 84, lv).ops.isEmpty(), id + " chip draw ops");
            check(!LookMotif.buildTile(pal, look.style, 200, 96, 0, true, lv).ops.isEmpty(), id + " tile draw ops");
            LookMotif.DrawList dock = LookMotif.buildDock(pal, look.style, 414, 414);
            if ("whisper".equals(id) || "cutout".equals(id)) check(dock.ops.isEmpty(), id + " transparent dock");
            else check(!dock.ops.isEmpty(), id + " sculpted dock");
        }
        // Index #803AA6 plum recolor acceptance
        Map<String, Object> idxPlum = new LinkedHashMap<>(Look.builtin("index").style);
        idxPlum.put("motif_color", "#803AA6");
        idxPlum.put("chip_focus_background", "#803AA6");
        idxPlum.put("button_focus_background", "#803AA6");
        LookMotif.MotifPalette pIdx = LookMotif.MotifPalette.resolve(idxPlum, "#803AA6", true);
        eq("#803AA6", LookMotif.rgbHex(pIdx.primary), "Index plum primary");
        check(LookMotif.contrastRgb(pIdx.primary, pIdx.onPrimary) >= 4.2, "Index plum legible foreground");
        check(!LookMotif.rgbHex(pIdx.caseBg).equals("#132865"), "Index plum case re-derived");

        // Whisper #153732 pine recolor & separate 85% opacity acceptance
        Map<String, Object> wPine = new LinkedHashMap<>(Look.builtin("whisper").style);
        wPine.put("background", "#153732");
        LookMotif.MotifPalette pPine = LookMotif.MotifPalette.resolve(wPine, "#D9CEFF", true);
        eq("#153732", LookMotif.rgbHex(pPine.bg), "Whisper pine bg");
        check(pPine.bgChanged, "Whisper pine bgChanged");
        check(!LookMotif.rgbHex(pPine.surface).equals("#14131F"), "Whisper pine drops charcoal");
        eq(95, pPine.opacityPct, "Whisper pine keeps default 95% opacity");

        Map<String, Object> w85 = new LinkedHashMap<>(Look.builtin("whisper").style);
        w85.put("opacity", 85);
        LookMotif.MotifPalette p85 = LookMotif.MotifPalette.resolve(w85, "#D9CEFF", true);
        eq(85, p85.opacityPct, "Whisper separate 85% opacity");

        // Odeon stillness and reduced-motion override
        Map<String, Object> idxPlumSynced = LookMotif.applyStyleSync(new java.util.LinkedHashMap<String, Object>(Look.builtin("index").style) {{ put("motif_color", "#803AA6"); }});
        eq("#803AA6", idxPlumSynced.get("button_focus_background"), "Index plum sync updates default button_focus_background");
        eq("#803AA6", idxPlumSynced.get("chip_focus_background"), "Index plum sync updates default chip_focus_background");
        check(!"#172B66".equals(idxPlumSynced.get("chip_tooltip_background")), "Index plum sync updates default navy tooltip bg");
        Map<String, Object> whPineSynced = LookMotif.applyStyleSync(new java.util.LinkedHashMap<String, Object>(Look.builtin("whisper").style) {{ put("background", "#153732"); }});
        eq("#153732", whPineSynced.get("button_background"), "Whisper pine sync updates default charcoal button_background");
        eq("#153732", whPineSynced.get("chip_tooltip_background"), "Whisper pine sync updates default charcoal tooltip_background");
        eq(true, LookMotif.resolveMotion(Look.builtin("fanfare").style, false), "Fanfare animates by default");
        eq(false, LookMotif.resolveMotion(Look.builtin("fanfare").style, true), "Reduced motion silences motifs");

        // Four destinations per starting tile, in up/right/down/left order.
        String[] navCases = {
            "0010012112322333 fanfare index whisper odeon koi departures cutout louver thread sidecar proof lowlight bookmark reserve sprint halftone fringe",
            "0100121023213332 stereo extra-life form-club",
            "0120113003221332 porcelain canopy bonbon selvedge mist terrazzo cove cobalt satsuma",
            "0123012301230123 aperture",
        };
        int[] directions = {KeyPolicy.UP, KeyPolicy.RIGHT, KeyPolicy.DOWN, KeyPolicy.LEFT};
        ChipLayout.Group studioPanel = new ChipLayout.Group();
        Map<String, Object> shared = Json.fields("motif", "extra_life", "background", "#153732", "opacity", 85);
        Map<String, Object> studioRow = Json.fields("source", "quick_controls", "variant", "quick_control",
                "look", "extra-life", "style", shared);
        Map<String, Object> local = Json.fields("background", "#803AA6");
        studioPanel.all.add(Json.fields("source", "quick_controls", "variant", "quick_control", "look", "extra-life", "style", local));
        studioPanel.all.add(studioRow);
        check(LookMotif.sharesPanelPalette(studioRow, shared), "shared Studio colors keep illustrated controls");
        check(!LookMotif.sharesPanelPalette(studioPanel.all.get(0), local), "local background wins");
        eq("#153732", studioPanel.panelOptions().get("background"), "first local tile cannot recolor the dock");
        eq(85, studioPanel.panelOptions().get("opacity"), "Studio dock opacity");
        ChipLayout.Group four = new ChipLayout.Group();
        for (int k = 0; k < 4; k++) four.all.add(Json.fields("id", "qc" + k, "button", Json.fields("id", "toggle")));
        Map<String, ChipLayout.Group> layoutGroups = new LinkedHashMap<>();
        layoutGroups.put("bottom_right", four);
        for (String entry : navCases) {
            for (String name : entry.substring(17).split(" ")) {
                for (int k = 0; k < 16; k++) {
                    int result = ChipLayout.moveWithNav(layoutGroups, four.all, k / 4, directions[k % 4],
                            "look", Look.builtin(name).style);
                    eq(entry.charAt(k) - '0', result, "D-pad " + name + " step " + k);
                }
            }
        }
        ChipLayout.Group pages = new ChipLayout.Group();
        for (int i = 0; i < 10; i++) pages.all.add(Json.fields("id", "qc" + i));
        pages.revealPage("qc7", 4);
        eq(4, pages.offset, "Middle panel page starts at 4");
        pages.revealPage("qc9", 4);
        eq(8, pages.offset, "Short panel page starts at 8");
        eq(2, pages.visible.size(), "Only two visible controls on last page");
        eq(3, ChipLayout.compassSlot(2, 0), "First of two targets is west");
        eq(1, ChipLayout.compassSlot(2, 1), "Second of two targets is east");
        eq(3, ChipLayout.compassSlot(3, 2), "Third of three targets is west");

        List<String> states = Files.readAllLines(java.nio.file.Path.of(System.getProperty("herald.docs"),
                "..", "tests", "fixtures", "look_states.csv"));
        eq(75, states.size(), "all built-in state pairs");
        int stateIndex = 0;
        for (String id : Look.BUILTIN_IDS) {
            String[] expected = states.get(++stateIndex).split(",");
            eq(id, expected[0], "catalog state coverage");
            Settings preview = Settings.forLookPreview(Look.builtin(id));
            Map<String,Object> style = preview.chipVisual(null);
            eq(preview.chipVisual(id), style, id + " inherits display chip Look without row overrides");
            int bg = SurfaceStyle.rgb((String) style.get("chip_focus_background"));
            int text = LookMotif.opaque(SurfaceStyle.rgb((String) style.get("chip_focus_text_color")));
            int chosen = SurfaceStyle.stateInk(bg, text);
            eq(expected[1], LookMotif.rgbHex(bg).toUpperCase(java.util.Locale.ROOT), id + " focus fill");
            eq(expected[2], LookMotif.rgbHex(chosen).toUpperCase(java.util.Locale.ROOT), id + " focus text");
            eq(true, LookMotif.contrastRatio(bg, chosen) >= 4.5, id + " focused chip contrast");
            int plateRgb = SurfaceStyle.rgb((String) style.get("background"));
            int labelRgb = SurfaceStyle.rgb((String) style.get("text_color"));
            for (int tint : new int[]{0xffb300, plateRgb, 0xffffff, 0x10151c}) {
                int rest = SurfaceStyle.chipTextColor(plateRgb, 90, tint, labelRgb);
                int glyph = SurfaceStyle.chipIconColor(plateRgb, 90, tint, labelRgb);
                check(LookMotif.contrastRatio(plateRgb, rest) >= 4.5
                    && LookMotif.contrastRatio(plateRgb, glyph) >= 4.5, id + " resting action label and glyph");
            }
            int hint = SurfaceStyle.rgb((String) style.get("chip_tooltip_background"));
            for (int tint : new int[]{0xffffffff, 0xff10151c, 0xffffb300, hint,
                    SurfaceStyle.rgb((String) style.get("chip_tooltip_text_color"))}) {
                int actual = SurfaceStyle.stateInk(hint, LookMotif.opaque(tint));
                eq(true, LookMotif.contrastRatio(hint, actual) >= 4.5, id + " tooltip and meter");
            }
            for (boolean on : new boolean[]{false, true}) {
                int[] colors = SurfaceStyle.quickControlTileColors(on, false, null, 0xffdd65, true, style);
                eq(true, LookMotif.contrastRatio(colors[0], colors[1]) >= 4.5, id + " Quick Controls " + on);
                eq(expected[on ? 3 : 5], LookMotif.rgbHex(colors[0]).toUpperCase(java.util.Locale.ROOT), id + " fill " + on);
                eq(expected[on ? 4 : 6], LookMotif.rgbHex(colors[1]).toUpperCase(java.util.Locale.ROOT), id + " ink " + on);
            }
            if (!LookMotif.isActive(style)) continue;
            LookMotif.MotifPalette pal = LookMotif.MotifPalette.resolve(style, "#4FC3F7", true);
            int plate = "index".equals(id) ? pal.caseBg : "satsuma".equals(id)
                    ? LookMotif.resolvePalette(style, pal.primary, true).accent : pal.bg;
            int headerInk = SurfaceStyle.dockHeaderInk(pal.bg, true, style);
            eq(true, LookMotif.contrastRatio(plate, headerInk) >= 4.5, id + " header contrast on actual plate");
            if ("odeon".equals(id)) {
                eq(3, LookMotif.buildDock(pal, style, 400, 360).ops.size(),
                        "Odeon dock contains only the plate and two borders behind the heading");
            }
            LookMotif.Face chip = LookMotif.statusFace(style, "#4FC3F7");
            eq(true, chip.ix > 0 && chip.x < chip.end && (chip.end < chip.vx || chip.y + chip.size <= chip.vy) && chip.vx < chip.right && chip.right < chip.w, id + " chip text bounds");
            String layout = LookMotif.resolveNav("look", style).arrangement;
            for (int n = 0; n < 4; n++) for (boolean focus : new boolean[]{false, true}) {
                LookMotif.Face b = LookMotif.controlFace(style, "#4FC3F7", n, focus, n == 0 || n == 3, layout);
                eq(true, b.ix <= b.w && b.iy < b.h && b.x < b.end && b.end <= b.w, id + " control bounds");
                eq(true, !b.showValue || b.vx < b.right && b.right <= b.w && b.vy < b.h, id + " state bounds");
            }
        }
        eq(0xffffffff, SurfaceStyle.stateInk(0xff163bbf, 0xff01293c), "dark ink on dark blue gets a readable fallback");
        eq(0xff01293c, SurfaceStyle.stateInk(0xff78e8ff, 0xff01293c), "readable custom focus pair retained");

        Settings gallery = Settings.forLookPreview(Look.builtin("aperture"));
        eq("look", gallery.chipLayout("bottom_left"), "preview uses the Look navigation");
        eq("row", gallery.chipLayout("top_left"), "passive preview stays outside the panel");
        eq("aperture", gallery.chipVisual("aperture").get("motif"), "preview uses the real Look");
        eq("panel", gallery.chipDock("bottom_left"), "preview contains a Quick Controls dock");
        eq("none", gallery.chipDock("top_left"), "passive preview has no dock");
        eq("row", new Settings("TV", null, null, null).chipLayout("bottom_left"), "preview leaves defaults unchanged");

        // Optional navigation: default untouched vs radial/paged/look for 1, 3, 4, 10 controls
        LookMotif.ControlsNav defNav = LookMotif.resolveNav("row", Look.builtin("aperture").style);
        eq(false, defNav.optedIn, "default navigation preserved when not opted in");
        LookMotif.ControlsNav rad = LookMotif.resolveNav("radial", Look.builtin("aperture").style);
        eq(true, rad.optedIn, "radial opted in");
        eq(1, LookMotif.stepNav(rad, 4, 0, "right", true).index, "radial East -> 1");
        eq(2, LookMotif.stepNav(rad, 4, 1, "down", true).index, "radial South -> 2");
        eq(3, LookMotif.stepNav(rad, 4, 2, "left", true).index, "radial West -> 3");
        eq(0, LookMotif.stepNav(rad, 4, 3, "up", true).index, "radial North -> 0");
        eq(4, LookMotif.stepNav(rad, 10, 1, "right", true).index, "radial 10-control page flip");
        eq(2, LookMotif.stepNav(rad, 3, 0, "left", true).index, "radial 3-control West -> 2");
        eq(0, LookMotif.stepNav(rad, 1, 0, "right", true).index, "radial 1-control clamps");

        // Free tier downgrade & custom Look ID collision migration (e.g. pre-existing custom "fanfare")
        Fake f = new Fake();
        f.settings.setEntitlements(Entitlements.memory(false));
        eq(402, f.route("PUT", "settings", Json.fields("display", Json.fields("chip_layout", "radial"))).code, "Free rejects radial layout");
        eq(402, f.route("PUT", "looks/custom_m", Json.fields("style", Json.fields("motif", "fanfare"))).code, "Free rejects motif field");
        Map<String, Object> legacyDoc = Json.fields("schema", 2, "revision", 1,
                "looks", List.of(Json.fields("id", "fanfare", "name", "My Fanfare", "style", Json.fields("background", "#223344"))));
        Settings migrated = new Settings("TV", Json.stringify(legacyDoc), json -> {},
                new EventLog(() -> 1000L, new java.security.SecureRandom()));
        String resolvedId = migrated.resolveExternalLookId("fanfare");
        eq("fanfare_custom", resolvedId, "pre-existing custom 'fanfare' migrated off built-in ID");
        check(migrated.look(resolvedId) != null, "migrated custom Look preserved");
        pass("first-set motifs: 74 Looks, Index plum, Whisper pine & 85%, motion, radial/paged nav, Free gating & collision migration");
    }

    static void lookMotionAndFocusFidelity() throws IOException {
        // 1. Easing curves match CSS cubic-bezier(0.2, 0.75, 0.25, 1) and ease-out.
        check(Math.abs(LookMotif.easeMotif(0f)) < 1e-4f, "easeMotif(0) == 0");
        check(Math.abs(LookMotif.easeMotif(1f) - 1f) < 1e-4f, "easeMotif(1) == 1");
        float emMid = LookMotif.easeMotif(0.5f);
        check(Math.abs(emMid - 0.9295f) < 0.002f, "easeMotif(0.5) exact CSS cubic-bezier(0.2,0.75,0.25,1): " + emMid);
        check(LookMotif.easeMotif(0.25f) < emMid && emMid < LookMotif.easeMotif(0.75f), "easeMotif monotonic");
        check(Math.abs(LookMotif.easeOut(0f)) < 1e-4f && Math.abs(LookMotif.easeOut(1f) - 1f) < 1e-4f, "easeOut endpoints");
        float eoMid = LookMotif.easeOut(0.5f);
        check(Math.abs(eoMid - 0.6845f) < 0.005f, "easeOut(0.5) exact CSS ease-out: " + eoMid);

        LookMotif.LiveLevel lv70 = new LookMotif.LiveLevel(70, true, false);

        // 2. First-set per-Look triggers, durations, part tags, origins, and evaluated keyframes.
        // Fanfare: 230ms rays pop on focus & value; rays tagged only when focused.
        Map<String, Object> fanfare = Look.builtin("fanfare").style;
        eq(230, LookMotif.tileMotionDurationMs(fanfare, false, true, false), "fanfare focus 230ms");
        eq(230, LookMotif.tileMotionDurationMs(fanfare, false, false, true), "fanfare value 230ms");
        LookMotif.MotionPose f0 = LookMotif.evaluateTileMotion("fanfare", 0, 0f);
        eq("rays", f0.part, "fanfare targets rays part");
        check(Math.abs(f0.scaleX - 0.4f) < 1e-3f && Math.abs(f0.rotationDeg + 17f) < 1e-2f, "fanfare start pose");
        check(Math.abs(f0.originX) < 1e-3f && Math.abs(f0.originY - 0.5f) < 1e-3f, "fanfare left-center origin");
        LookMotif.MotionPose fPeak = LookMotif.evaluateTileMotion("fanfare", 0, 0.14f);
        check(fPeak.scaleX > 1.02f && fPeak.rotationDeg > 0.5f, "fanfare ray fan overshoot peak: sc=" + fPeak.scaleX + " rot=" + fPeak.rotationDeg);
        check(LookMotif.evaluateTileMotion("fanfare", 0, 1f).isIdentity(), "fanfare settles to identity");
        LookMotif.MotifPalette fPal = LookMotif.MotifPalette.resolve(fanfare, "#FF6458", true);
        check(LookMotif.buildTile(fPal, fanfare, 374, 74, 0, true, lv70).hasPart("rays"), "fanfare focused tile tags rays");
        check(!LookMotif.buildTile(fPal, fanfare, 374, 74, 0, false, lv70).hasPart("rays"), "fanfare unfocused tile has no rays");

        // Porcelain: 235ms cap settle with overshoot.
        Map<String, Object> porcelain = Look.builtin("porcelain").style;
        eq(235, LookMotif.tileMotionDurationMs(porcelain, false, true, false), "porcelain focus 235ms");
        eq(235, LookMotif.tileMotionDurationMs(porcelain, false, false, true), "porcelain value 235ms");
        LookMotif.MotionPose p0 = LookMotif.evaluateTileMotion("porcelain", 0, 0f);
        eq(null, p0.part, "porcelain whole tile");
        check(Math.abs(p0.scaleX - 0.964f) < 1e-3f, "porcelain starts at 0.964");
        check(LookMotif.evaluateTileMotion("porcelain", 0, 0.14f).scaleX > 1.003f, "porcelain overshoot > 1.0");
        check(LookMotif.evaluateTileMotion("porcelain", 0, 1f).isIdentity(), "porcelain ends at 1.0");

        // Index: resting +-7.5px offset in look panel + 235ms 15px pull.
        Map<String, Object> index = Look.builtin("index").style;
        eq(235, LookMotif.tileMotionDurationMs(index, false, true, false), "index focus 235ms");
        eq(235, LookMotif.tileMotionDurationMs(index, false, false, true), "index value 235ms");
        check(Math.abs(LookMotif.restingTilePose("index", 0, true, true).tx + 7.5f) < 1e-3f, "index focused resting -7.5");
        check(Math.abs(LookMotif.restingTilePose("index", 0, false, true).tx - 7.5f) < 1e-3f, "index unfocused resting +7.5");
        check(LookMotif.restingTilePose("index", 0, true, false).isIdentity(), "index ordinary layout stays centered");
        check(Math.abs(LookMotif.evaluateTileMotion("index", 0, 0f).tx - 15f) < 1e-3f, "index pull starts at +15");
        check(LookMotif.evaluateTileMotion("index", 0, 1f).isIdentity(), "index pull settles at 0");

        // Canopy: 230ms leaf unfurl from each quadrant's stem corner.
        Map<String, Object> canopy = Look.builtin("canopy").style;
        eq(230, LookMotif.tileMotionDurationMs(canopy, false, true, false), "canopy focus 230ms");
        eq(230, LookMotif.tileMotionDurationMs(canopy, false, false, true), "canopy value 230ms");
        float[][] stemOrigins = {{1f, 1f}, {0f, 1f}, {1f, 0f}, {0f, 0f}};
        for (int q = 0; q < 4; q++) {
            LookMotif.MotionPose c0 = LookMotif.evaluateTileMotion("canopy", q, 0f);
            check(Math.abs(c0.originX - stemOrigins[q][0]) < 1e-3f && Math.abs(c0.originY - stemOrigins[q][1]) < 1e-3f,
                    "canopy quadrant " + q + " stem origin");
            check(Math.abs(c0.scaleX - 0.91f) < 1e-3f && Math.abs(c0.rotationDeg + 2f) < 1e-2f, "canopy start pose");
        }

        // Whisper: 220ms rail open on focus ONLY (0ms on value change); rail tagged separately from right icon circle.
        Map<String, Object> whisper = Look.builtin("whisper").style;
        eq(220, LookMotif.tileMotionDurationMs(whisper, false, true, false), "whisper focus 220ms");
        eq(0, LookMotif.tileMotionDurationMs(whisper, false, false, true), "whisper still on value-only");
        LookMotif.MotionPose w0 = LookMotif.evaluateTileMotion("whisper", 0, 0f);
        eq("rail", w0.part, "whisper targets rail part");
        check(Math.abs(w0.scaleX - 0.26f) < 1e-3f && Math.abs(w0.scaleY - 1f) < 1e-3f, "whisper rail starts 0.26x1");
        check(Math.abs(w0.originX - 1f) < 1e-3f && Math.abs(w0.originY - 0.5f) < 1e-3f, "whisper right-center origin");
        LookMotif.MotifPalette wPal = LookMotif.MotifPalette.resolve(whisper, "#AFA0EF", true);
        LookMotif.DrawList wFocused = LookMotif.buildTile(wPal, whisper, 374, 74, 0, true, lv70);
        check(wFocused.hasPart("rail"), "whisper focused tile tags rail");
        check(wFocused.ops.get(wFocused.ops.size() - 1).part == null, "whisper right icon circle stays outside rail part");
        check(!LookMotif.buildTile(wPal, whisper, 374, 74, 0, false, lv70).hasPart("rail"), "whisper unfocused has no rail");

        // Stereo: 360ms ease-out VU needle with 5% overshoot on level change only.
        Map<String, Object> stereo = Look.builtin("stereo").style;
        eq(true, LookMotif.hasHero("stereo"), "stereo has hero");
        eq(true, LookMotif.heroShowsCaption("stereo"), "stereo hero shows caption");
        eq(0, LookMotif.tileMotionDurationMs(stereo, false, true, true), "stereo tiles do not tile-animate");
        eq(360, LookMotif.heroMotionDurationMs(stereo, false, false, true, false), "stereo hero animates on level change");
        eq(0, LookMotif.heroMotionDurationMs(stereo, false, true, false, false), "stereo hero stays still when level unchanged");
        eq(360, LookMotif.statusChipPartDurationMs(stereo, false, true, false), "stereo chip needle animates on level change");
        eq(0, LookMotif.statusChipPartDurationMs(stereo, false, false, true), "stereo chip needle still when level unchanged");
        check(Math.abs(LookMotif.vuNeedleAngleDeg(70) - LookMotif.vuNeedleAngleDeg(100) + 27.3f) < .001f,
                "stereo 70% -> open starts at -27.3 degrees");
        LookMotif.MotionPose sn0 = LookMotif.evaluateHeroMotion("stereo", 0f, 40f, 0f);
        eq("needle", sn0.part, "stereo targets needle");
        check(Math.abs(sn0.rotationDeg - 40f) < 1e-2f, "stereo needle starts at delta");
        LookMotif.MotionPose snLate = LookMotif.evaluateHeroMotion("stereo", 0.45f, 40f, 0f);
        check(snLate.rotationDeg < 0f && snLate.rotationDeg >= -2.1f, "stereo needle overshoots past target: " + snLate.rotationDeg);
        check(LookMotif.evaluateHeroMotion("stereo", 1f, 40f, 0f).isIdentity(), "stereo needle settles at 0");
        LookMotif.MotifPalette sPal = LookMotif.MotifPalette.resolve(stereo, "#C78745", true);
        check(LookMotif.buildHero(sPal, stereo, 374, 150, 0, lv70, 0, 1, 4).hasPart("needle"), "stereo hero tags needle");
        check(LookMotif.buildChip(sPal, stereo, 288, 84, lv70).hasPart("needle"), "stereo chip tags needle");

        // Odeon: completely still across every trigger and surface.
        Map<String, Object> odeon = Look.builtin("odeon").style;
        eq(false, LookMotif.resolveMotion(odeon, false), "odeon resolveMotion false");
        eq(0, LookMotif.tileMotionDurationMs(odeon, false, true, true), "odeon tile 0ms");
        eq(0, LookMotif.heroMotionDurationMs(odeon, false, true, true, true), "odeon hero 0ms");
        eq(0, LookMotif.louverMotionDurationMs(odeon, false, true), "odeon louver 0ms");
        eq(0, LookMotif.cardActionMotionDurationMs(odeon, false), "odeon card action 0ms");
        eq(0, LookMotif.statusChipPulseDurationMs(odeon, false), "odeon status pulse 0ms");
        eq(0, LookMotif.statusChipPartDurationMs(odeon, false, true, true), "odeon status part 0ms");

        // Koi: header ornament hero (no caption) + 370ms tail flick on hero & status chip.
        Map<String, Object> koi = Look.builtin("koi").style;
        eq(true, LookMotif.hasHero("koi"), "koi has hero ornament");
        eq(false, LookMotif.heroShowsCaption("koi"), "koi hero has no duplicate caption");
        eq(370, LookMotif.heroMotionDurationMs(koi, false, true, false, false), "koi hero flicks on focus");
        eq(370, LookMotif.heroMotionDurationMs(koi, false, false, true, false), "koi hero flicks on level");
        eq(370, LookMotif.statusChipPartDurationMs(koi, false, false, true), "koi chip flicks on value");
        LookMotif.MotionPose k0 = LookMotif.evaluateHeroMotion("koi", 0f, 0f, 0f);
        eq("tail", k0.part, "koi targets tail");
        check(Math.abs(k0.rotationDeg + 13f) < 1e-2f, "koi tail starts -13deg");
        check(LookMotif.evaluateHeroMotion("koi", 1f, 0f, 0f).isIdentity(), "koi tail ends at 0");
        LookMotif.MotifPalette kPal = LookMotif.MotifPalette.resolve(koi, "#52758A", true);
        check(LookMotif.buildHero(kPal, koi, 374, 56, 0, lv70, 0, 1, 4).hasPart("tail"), "koi hero tags tail");
        check(LookMotif.buildChip(kPal, koi, 288, 84, lv70).hasPart("tail"), "koi chip tags tail");

        // Departures: value-only split-flap cells (<=6 chars), right-aligned diff, focus-only stillness, >6 fallback.
        Map<String, Object> departures = Look.builtin("departures").style;
        eq(0, LookMotif.tileMotionDurationMs(departures, false, true, true), "departures uses cell flap, not whole tile");
        LookMotif.Face depFace = LookMotif.controlFace(departures, "#CD6831", 0, true, true, "column");
        eq(212, depFace.vx, "departures wider cell strip vx");
        eq(357, depFace.right, "departures cell strip right");
        eq(3, LookMotif.splitFlapValueCells("70%").length, "departures 3-char cells");
        eq(6, LookMotif.splitFlapValueCells("Closed").length, "departures 6-char max cells");
        eq(null, LookMotif.splitFlapValueCells("Charging"), "departures >6 chars falls back to plain text");
        eq(null, LookMotif.splitFlapValueCells("   "), "departures blank returns null");
        eq(0, LookMotif.splitFlapTotalDurationMs(LookMotif.splitFlapDiffRightAligned("70%", "70%")),
                "departures focus-only / unchanged value stays still");
        boolean[] d70to65 = LookMotif.splitFlapDiffRightAligned("70%", "65%");
        eq("[true, true, false]", Arrays.toString(d70to65), "departures 70%->65% keeps % still");
        eq(209, LookMotif.splitFlapTotalDurationMs(d70to65), "departures 70%->65% 170ms + 39ms stagger");
        boolean[] d70to40 = LookMotif.splitFlapDiffRightAligned("70%", "40%");
        eq("[true, false, false]", Arrays.toString(d70to40), "departures 70%->40% flips only 7->4");
        eq(209, LookMotif.splitFlapTotalDurationMs(d70to40), "departures leading cell staggered by three places");
        boolean[] d100to70 = LookMotif.splitFlapDiffRightAligned("100%", "70%");
        eq("[true, false, false]", Arrays.toString(d100to70), "departures right-aligned 100%->70% keeps 0% still");
        LookMotif.SplitFlapFrame sfWait = LookMotif.evaluateSplitFlapCell(38L, 3, true);
        check(sfWait == LookMotif.SplitFlapFrame.REST, "stagger before the leading cell opens");
        LookMotif.SplitFlapFrame sfStart = LookMotif.evaluateSplitFlapCell(39L, 3, true);
        check(Math.abs(sfStart.scaleY - .18f) < .001f && sfStart.alpha == .4f, "cell opens from 18% at 39ms");
        LookMotif.SplitFlapFrame sfMid = LookMotif.evaluateSplitFlapCell(39L + 85L, 3, true);
        check(Math.abs(sfMid.scaleY - .59f) < .001f && Math.abs(sfMid.alpha - .7f) < .001f, "half-open linear flap");
        LookMotif.SplitFlapFrame sfDone = LookMotif.evaluateSplitFlapCell(209L, 3, true);
        check(sfDone == LookMotif.SplitFlapFrame.REST, "cell finishes");
        LookMotif.SplitFlapFrame sfUnchanged = LookMotif.evaluateSplitFlapCell(85L, 2, false);
        check(Math.abs(sfUnchanged.scaleY - 1f) < 1e-3f, "unchanged cell never flaps");

        // Aperture: 280ms iris blades step (+/-13deg, scale 0.92->1) on hero & status chip.
        Map<String, Object> aperture = Look.builtin("aperture").style;
        eq(true, LookMotif.hasHero("aperture"), "aperture has hero");
        eq(280, LookMotif.heroMotionDurationMs(aperture, false, true, false, false), "aperture hero focus 280ms");
        eq(280, LookMotif.heroMotionDurationMs(aperture, false, false, true, false), "aperture hero level 280ms");
        eq(280, LookMotif.statusChipPartDurationMs(aperture, false, true, false), "aperture chip blades 280ms");
        LookMotif.MotionPose aOpen = LookMotif.evaluateHeroMotion("aperture", 0f, -13f, 0f);
        eq("blades", aOpen.part, "aperture targets blades");
        check(Math.abs(aOpen.rotationDeg + 13f) < 1e-2f && Math.abs(aOpen.scaleX - 0.92f) < 1e-3f, "aperture opening start");
        LookMotif.MotifPalette aPal = LookMotif.MotifPalette.resolve(aperture, "#C793FF", true);
        check(LookMotif.buildHero(aPal, aperture, 140, 140, 0, lv70, 0, 1, 4).hasPart("blades"), "aperture hero tags blades");
        check(LookMotif.buildChip(aPal, aperture, 288, 84, lv70).hasPart("blades"), "aperture chip tags blades");

        // Bonbon: 310ms candy bounce squash-stretch.
        Map<String, Object> bonbon = Look.builtin("bonbon").style;
        eq(310, LookMotif.tileMotionDurationMs(bonbon, false, true, false), "bonbon focus 310ms");
        eq(310, LookMotif.tileMotionDurationMs(bonbon, false, false, true), "bonbon value 310ms");
        LookMotif.MotionPose b0 = LookMotif.evaluateTileMotion("bonbon", 0, 0f);
        check(Math.abs(b0.scaleX - 1.035f) < 1e-3f && Math.abs(b0.scaleY - 0.92f) < 1e-3f, "bonbon start squash");
        check(LookMotif.evaluateTileMotion("bonbon", 0, 1f).isIdentity(), "bonbon end identity");

        // Extra Life: 240ms sprite hop on focus ONLY.
        Map<String, Object> extraLife = Look.builtin("extra-life").style;
        eq(true, LookMotif.hasHero("extra_life"), "extra_life has hero");
        eq(240, LookMotif.heroMotionDurationMs(extraLife, false, true, false, false), "extra_life focus 240ms");
        eq(0, LookMotif.heroMotionDurationMs(extraLife, false, false, true, true), "extra_life still on level/value-only");
        LookMotif.MotionPose el0 = LookMotif.evaluateHeroMotion("extra_life", 0f, -90f, 16f);
        eq("sprite", el0.part, "extra_life targets sprite");
        check(Math.abs(el0.tx + 90f) < 1e-2f && Math.abs(el0.ty) < 1e-2f, "extra_life starts at previous slot X");
        LookMotif.MotionPose elArc = LookMotif.evaluateHeroMotion("extra_life", 0.25f, -90f, 16f);
        check(elArc.ty < -5f, "extra_life hops upward mid-flight: " + elArc.ty);
        LookMotif.MotifPalette elPal = LookMotif.MotifPalette.resolve(extraLife, "#74E9AE", true);
        check(LookMotif.buildHero(elPal, extraLife, 374, 140, 1, lv70, 0, 1, 4).hasPart("sprite"), "extra_life hero tags sprite");

        // Cutout: resting +-1.5deg tilt unfocused, 0deg focused + 190ms straighten.
        Map<String, Object> cutout = Look.builtin("cutout").style;
        eq(190, LookMotif.tileMotionDurationMs(cutout, false, true, false), "cutout focus 190ms");
        eq(190, LookMotif.tileMotionDurationMs(cutout, false, false, true), "cutout value 190ms");
        check(Math.abs(LookMotif.restingTilePose("cutout", 0, false, true).rotationDeg - 1.5f) < 1e-3f, "cutout even +1.5deg");
        check(Math.abs(LookMotif.restingTilePose("cutout", 1, false, true).rotationDeg + 1.5f) < 1e-3f, "cutout odd -1.5deg");
        check(LookMotif.restingTilePose("cutout", 1, true, true).isIdentity(), "cutout focused straight");
        LookMotif.MotionPose cu0 = LookMotif.evaluateTileMotion("cutout", 1, 0f);
        check(Math.abs(cu0.tx + 3f) < 1e-3f && Math.abs(cu0.ty - 2f) < 1e-3f && Math.abs(cu0.rotationDeg + 3f) < 1e-2f, "cutout start pose");

        List<String> cards = Files.readAllLines(java.nio.file.Path.of(System.getProperty("herald.docs"),
                "..", "tests", "fixtures", "look_card_insets.csv"));
        eq(31, cards.size(), "all 30 card references");
        for (String row : cards.subList(1, cards.size())) {
            String[] ref = row.split(",");
            String motif = LookMotif.motifOf(Look.builtin(ref[0]).style);
            int[] insets = LookMotif.cardInsets(motif, 520, 19, 19, 1);
            for (int i = 0; i < 3; i++) eq(Integer.parseInt(ref[i+1]), insets[i], ref[0] + " card inset " + i);
            int[] narrow = LookMotif.cardInsets(motif, 300, 27, 24, 1);
            check(narrow[0] >= 27 && narrow[1] >= 24 && narrow[2] >= 27
                    && 300 - narrow[0] - narrow[2] >= 150, ref[0] + " narrow card");
        }

        List<String> panels = Files.readAllLines(java.nio.file.Path.of(System.getProperty("herald.docs"),
                "..", "tests", "fixtures", "look_panels.csv"));
        eq(31, panels.size(), "all 30 reference panels");
        for (String row : panels.subList(1, panels.size())) {
            String[] ref = row.split(",");
            Map<String,Object> visual = Settings.forLookPreview(Look.builtin(ref[0])).chipVisual(null);
            String arrangement = LookMotif.resolveNav("look", visual).arrangement;
            eq(ref[1], arrangement, ref[0] + " arrangement");
            String motif = LookMotif.motifOf(visual);
            int[] normal = LookMotif.panelMetrics(motif, arrangement, false);
            eq(Integer.parseInt(ref[2]), normal[0], ref[0] + " width");
            eq(Integer.parseInt(ref[3]), normal[1], ref[0] + " height");
            eq(Integer.parseInt(ref[4]), LookMotif.panelMetrics(motif, arrangement, true)[1], ref[0] + " focus height");
            eq(Integer.parseInt(ref[5]), normal[2], ref[0] + " gap");
        }

        // Louver: 66/141 focus reveal + 220ms zero-gap FLIP + mid-flight rapid D-pad interruption continuity.
        Map<String, Object> louver = Look.builtin("louver").style;
        eq(220, LookMotif.louverMotionDurationMs(louver, false, true), "louver focus 220ms");
        eq(0, LookMotif.louverMotionDurationMs(louver, false, false), "louver still on non-focus");
        eq(66, LookMotif.panelMetrics("louver", "column", false)[1], "louver closed slat 66");
        eq(141, LookMotif.panelMetrics("louver", "column", true)[1], "louver open slat 141");
        LookMotif.Face lvClosed = LookMotif.controlFace(louver, "#82A1AB", 0, false, true, "column");
        LookMotif.Face lvOpen = LookMotif.controlFace(louver, "#82A1AB", 0, true, true, "column");
        eq(66, lvClosed.h, "louver closed face h=66");
        eq(false, lvClosed.showValue, "louver closed hides value");
        eq(141, lvOpen.h, "louver open face h=141");
        eq(true, lvOpen.showValue, "louver open reveals value");
        eq(30, lvOpen.size, "louver open larger title");
        float gap = 2f;
        float[] startH = {141f, 66f, 66f, 66f};
        float[] startTops = {0f, 143f, 211f, 279f};
        float[] targetH = {66f, 66f, 141f, 66f};
        LookMotif.LouverSlatTransition[] plan1 = LookMotif.planLouverTransition(startTops, startH, targetH, gap);
        float[] layoutTops1 = {0f, 68f, 136f, 279f};
        for (float t : new float[]{0f, 0.25f, 0.5f, 0.75f, 1f}) {
            float expectedY = 0f;
            for (int i = 0; i < 4; i++) {
                float visTop = layoutTops1[i] + plan1[i].offsetYAt(t);
                float visH = plan1[i].heightAt(t);
                check(Math.abs(visTop - expectedY) < 0.05f, "louver zero-gap stack at t=" + t + " slot=" + i);
                expectedY += visH + gap;
            }
        }
        // Rapid mid-flight interruption at t=0.4 from (0->2) to focus slot 1: zero visual jump at t=0.
        float[] midTops = new float[4], midH = new float[4];
        for (int i = 0; i < 4; i++) {
            midTops[i] = layoutTops1[i] + plan1[i].offsetYAt(0.4f);
            midH[i] = plan1[i].heightAt(0.4f);
        }
        float[] targetH2 = {66f, 141f, 66f, 66f};
        float[] layoutTops2 = {0f, 68f, 211f, 279f};
        LookMotif.LouverSlatTransition[] plan2 = LookMotif.planLouverTransition(midTops, midH, targetH2, gap);
        for (int i = 0; i < 4; i++) {
            float resumedTop = layoutTops2[i] + plan2[i].offsetYAt(0f);
            float resumedH = plan2[i].heightAt(0f);
            check(Math.abs(resumedTop - midTops[i]) < 0.05f && Math.abs(resumedH - midH[i]) < 0.05f,
                    "louver mid-flight interruption preserves exact visual position slot=" + i);
            check(Math.abs((layoutTops2[i] + plan2[i].offsetYAt(1f)) - layoutTops2[i]) < 0.05f
                    && Math.abs(plan2[i].heightAt(1f) - targetH2[i]) < 0.05f, "louver interruption lands on target");
        }

        // Form Club: 230ms hero shape banner on focus ONLY.
        Map<String, Object> formClub = Look.builtin("form-club").style;
        eq(true, LookMotif.hasHero("form_club"), "form_club has hero");
        eq(230, LookMotif.heroMotionDurationMs(formClub, false, true, false, false), "form_club focus 230ms");
        eq(0, LookMotif.heroMotionDurationMs(formClub, false, false, true, true), "form_club still on level/value-only");
        LookMotif.MotionPose fc0 = LookMotif.evaluateHeroMotion("form_club", 0f, 0f, 0f);
        eq("hero", fc0.part, "form_club targets hero");
        check(Math.abs(fc0.scaleX - 0.36f) < 1e-3f && Math.abs(fc0.rotationDeg + 8f) < 1e-2f, "form_club start pose");
        LookMotif.MotifPalette fcPal = LookMotif.MotifPalette.resolve(formClub, "#EC5134", true);
        check(LookMotif.buildHero(fcPal, formClub, 374, 140, 2, lv70, 0, 1, 4).hasPart("hero"), "form_club hero tags hero");

        // 3. All 15 Second-Set Looks: 145ms settle (scale 0.976->1, alpha 0.88->1) + Mist icon well alignment.
        List<String> secondSetIds = List.of(
                "thread", "sidecar", "proof", "lowlight", "bookmark",
                "selvedge", "mist", "terrazzo", "reserve", "cove",
                "sprint", "cobalt", "halftone", "fringe", "satsuma");
        for (String sid : secondSetIds) {
            Map<String, Object> st = Look.builtin(sid).style;
            check(LookMotif.isSecondSet(sid), sid + " isSecondSet");
            eq(false, LookMotif.hasHero(sid), sid + " has no hero");
            eq(145, LookMotif.tileMotionDurationMs(st, false, true, false), sid + " focus 145ms");
            eq(145, LookMotif.tileMotionDurationMs(st, false, false, true), sid + " value 145ms");
            eq(130, LookMotif.cardActionMotionDurationMs(st, false), sid + " card action 130ms");
            eq(320, LookMotif.statusChipPulseDurationMs(st, false), sid + " status pulse 320ms");
            LookMotif.MotionPose sp0 = LookMotif.evaluateTileMotion(sid, 0, 0f);
            check(sp0.part == null && Math.abs(sp0.scaleX - 0.976f) < 1e-3f && Math.abs(sp0.alpha - 0.88f) < 1e-3f,
                    sid + " settle start");
            check(LookMotif.evaluateTileMotion(sid, 0, 1f).isIdentity(), sid + " settle end");
        }
        for (String paper : new String[] {"proof", "reserve"}) {
            Map<String, Object> paperStyle = Look.builtin(paper).style;
            LookMotif.MotifPalette paperPal = LookMotif.MotifPalette.resolve(paperStyle, "#4FC3F7", true);
            for (int header : new int[] {0, 55, 72}) {
                LookMotif.DrawList plate = LookMotif.buildDock(paperPal, paperStyle, 400, 360, header);
                boolean rule = false;
                for (LookMotif.Op op : plate.ops)
                    if (op.kind == LookMotif.OpKind.LINE && op.y == header && op.h == header) rule = true;
                eq(header > 0, rule, paper + " rule follows measured header " + header);
                if (header == 0) check(plate.ops.stream().noneMatch(op -> op.kind == LookMotif.OpKind.LINE),
                        paper + " no rule without a header");
            }
        }
        Map<String, Object> dialStyle = Look.builtin("lowlight").style;
        LookMotif.MotifPalette dial = LookMotif.MotifPalette.resolve(dialStyle, "#4FC3F7", true);
        for (String state : new String[] {"on", "off", "unavailable"}) {
            LookMotif.LiveLevel toggle = LookMotif.LiveLevel.fromMeterOrState(null, null, null, state);
            check(!toggle.hasMeter && LookMotif.controlFace(dialStyle, "#4FC3F7", 0, false, false, "column").ix > 0,
                    "Lowlight unmetered row retains glyph " + state);
            check(LookMotif.buildTile(dial, dialStyle, 364, 74, 0, false, toggle).ops.isEmpty(),
                    "Lowlight never paints an arc over the icon " + state);
        }
        for (int pct : new int[] {0, 50, 100}) {
            LookMotif.LiveLevel reading = LookMotif.LiveLevel.fromMeterOrState((double)pct, 0d, 100d, "on");
            LookMotif.DrawList gauge = LookMotif.buildTile(dial, dialStyle, 364, 74, 0, false, reading);
            check(reading.hasMeter && gauge.ops.get(0).sweepAngle == 180 &&
                    gauge.ops.get(gauge.ops.size()-1).kind == LookMotif.OpKind.LINE, "Lowlight semicircle and needle " + pct);
        }
        for (int width : new int[] {300, 414, 640}) {
            check(LookMotif.headerInset("halftone", width, true) >= Math.max(10f, Math.min(14f, width * .028f)) * 8 + 8,
                    "Halftone clock clears dots " + width);
            eq(0, LookMotif.headerInset("classic", width, true), "No header inset on Classic");
        }
        check(LookMotif.hasHero("odeon") && !LookMotif.heroShowsCaption("odeon"), "Odeon sun has its own artwork band");
        Map<String, Object> mistStyle = Look.builtin("mist").style;
        LookMotif.Face mistFace = LookMotif.controlFace(mistStyle, "#4FC3F7", 0, false, false, "grid");
        eq(42, mistFace.ix, "mist icon x=42");
        eq(45, mistFace.iy, "mist icon y=45");
        LookMotif.DrawList mistTile = LookMotif.buildTile(
                LookMotif.MotifPalette.resolve(mistStyle, "#4FC3F7", true), mistStyle, 180, 148, 0, false, lv70);
        boolean mistWellAligned = false;
        for (LookMotif.Op op : mistTile.ops) {
            if (op.kind == LookMotif.OpKind.FILL_CIRCLE && Math.abs(op.x - 42f) < 0.5f && Math.abs(op.y - 45f) < 0.5f) {
                mistWellAligned = true;
                break;
            }
        }
        check(mistWellAligned, "mist frosted bubble well centered at (42, 45) to match glyph");

        // 4. Card action scale & status chip pulse curves.
        check(Math.abs(LookMotif.evaluateCardActionScale(0f) - 0.965f) < 1e-3f, "card action scale start 0.965");
        check(Math.abs(LookMotif.evaluateCardActionScale(1f) - 1f) < 1e-3f, "card action scale end 1.0");
        check(Math.abs(LookMotif.evaluateStatusChipPulseScale(0f) - 1f) < 1e-3f, "status pulse start 1.0");
        check(LookMotif.evaluateStatusChipPulseScale(0.25f) > 1.01f, "status pulse rises toward 1.035");
        check(Math.abs(LookMotif.evaluateStatusChipPulseScale(1f) - 1f) < 1e-3f, "status pulse ends 1.0");

        // 5. All 74 built-in Looks: 30 active motifs (29 animated + Odeon still) honor reduced motion & still;
        //    all 44 existing Looks stay completely untouched (0ms motion, identity resting pose).
        int activeMotifs = 0, existingLooks = 0;
        for (String id : Look.BUILTIN_IDS) {
            Map<String, Object> st = Look.builtin(id).style;
            if (LookMotif.isActive(st)) {
                activeMotifs++;
                boolean isOdeon = "odeon".equals(LookMotif.motifOf(st));
                eq(isOdeon ? 0 : 130, LookMotif.cardActionMotionDurationMs(st, false), id + " card action duration");
                eq(isOdeon ? 0 : 320, LookMotif.statusChipPulseDurationMs(st, false), id + " chip pulse duration");
                // Reduced motion silences everything.
                eq(0, LookMotif.tileMotionDurationMs(st, true, true, true), id + " reduced tile 0");
                eq(0, LookMotif.heroMotionDurationMs(st, true, true, true, true), id + " reduced hero 0");
                eq(0, LookMotif.louverMotionDurationMs(st, true, true), id + " reduced louver 0");
                eq(0, LookMotif.cardActionMotionDurationMs(st, true), id + " reduced card action 0");
                eq(0, LookMotif.statusChipPulseDurationMs(st, true), id + " reduced chip pulse 0");
                eq(0, LookMotif.statusChipPartDurationMs(st, true, true, true), id + " reduced chip part 0");
                // motif_motion: "still" silences everything.
                Map<String, Object> still = new LinkedHashMap<>(st);
                still.put("motif_motion", "still");
                eq(0, LookMotif.tileMotionDurationMs(still, false, true, true), id + " still tile 0");
                eq(0, LookMotif.heroMotionDurationMs(still, false, true, true, true), id + " still hero 0");
                eq(0, LookMotif.louverMotionDurationMs(still, false, true), id + " still louver 0");
                eq(0, LookMotif.cardActionMotionDurationMs(still, false), id + " still card action 0");
                eq(0, LookMotif.statusChipPulseDurationMs(still, false), id + " still chip pulse 0");
                eq(0, LookMotif.statusChipPartDurationMs(still, false, true, true), id + " still chip part 0");
            } else {
                existingLooks++;
                eq(0, LookMotif.tileMotionDurationMs(st, false, true, true), id + " existing tile 0");
                eq(0, LookMotif.heroMotionDurationMs(st, false, true, true, true), id + " existing hero 0");
                eq(0, LookMotif.louverMotionDurationMs(st, false, true), id + " existing louver 0");
                eq(0, LookMotif.cardActionMotionDurationMs(st, false), id + " existing card action 0");
                eq(0, LookMotif.statusChipPulseDurationMs(st, false), id + " existing chip pulse 0");
                eq(0, LookMotif.statusChipPartDurationMs(st, false, true, true), id + " existing chip part 0");
                check(LookMotif.restingTilePose(LookMotif.motifOf(st), 0, true, true).isIdentity(), id + " existing resting identity");
            }
        }
        eq(30, activeMotifs, "30 sculpted Pro Looks");
        eq(44, existingLooks, "44 existing Looks preserved untouched");
        pass("lookMotionAndFocusFidelity: all 30 sculpted Looks, heroes, Louver FLIP, Departures cells, Odeon/still/reduced, 44 existing Looks");
    }

    static void fourReceiverVisualParity() {
        // 1. Aperture compass & low-inset docked HUD bounds at 1920x1080 (inset 0..24, none..strong shadows, Louver extras).
        final int W = 1920, H = 1080;
        final int dockPad = Math.max(9, (int) Math.ceil(H * 0.015f) + 1);
        final float exactPad = H * 0.015f;
        int[][] shadowCases = {
                {0, 0, 0, 0, 15, 4, 15, 4},       // shadow=none
                {22, 18, 22, 26, 36, 24, 36, 42}, // shadow=soft
                {34, 28, 34, 44, 48, 34, 48, 58}  // shadow=strong
        };
        for (int inset : new int[]{0, 8, 16, 24}) {
            for (int[] sc : shadowCases) {
                int pL = sc[0], pT = sc[1], pR = sc[2], pB = sc[3];
                int stL = sc[4], stT = sc[5], stR = sc[6], stB = sc[7];
                int[] cm = ChipLayout.compassMargins(H, pL, pT, pR, pB);
                check(cm[0] >= Math.max(pL, 18) && cm[2] >= Math.max(pR, 18) && cm[1] == pT && cm[3] == pB,
                        "Aperture compassMargins reserve slot overhang and 18px side pad");
                for (boolean topLeft : new boolean[]{false, true}) {
                    for (boolean hasHeader : new boolean[]{false, true}) {
                        int eT = hasHeader ? 0 : cm[1];
                        int[] bi = ChipLayout.barInsets(inset, topLeft, !topLeft, topLeft,
                                stL, stT, stR, stB, cm[0], eT, cm[2], cm[3],
                                dockPad, dockPad, dockPad, dockPad, 40);
                        int outX = bi[0], outY = bi[1], bpL = bi[2], bpT = bi[3], bpR = bi[4], bpB = bi[5];
                        check(bpL >= 0 && bpT >= 0 && bpR >= 0 && bpB >= 0, "non-negative bar padding");
                        check(outX <= 0 && outY <= 0, "outsets are non-positive");
                        // Dock rect never clips inside ChipBar [1..W-1, 1..H-1]
                        check(bpL + cm[0] - exactPad >= 1f && bpR + cm[2] - exactPad >= 1f
                                && bpT + eT - exactPad >= 1f && bpB + cm[3] - exactPad >= 1f,
                                "Aperture dockRect stays inside ChipBar at inset=" + inset);
                        // Dock rect stays within screen [inset .. 1920-inset, inset .. 1080-inset]
                        float anchoredDistX = (topLeft ? (bpL + cm[0]) : (bpR + cm[2])) - exactPad + outX;
                        float anchoredDistY = (topLeft ? (bpT + eT) : (bpB + cm[3])) - exactPad + outY;
                        check(anchoredDistX >= inset && anchoredDistY >= inset,
                                "Aperture dockRect never clips off 1920x1080 screen at inset=" + inset
                                        + " got (" + anchoredDistX + "," + anchoredDistY + ")");
                    }
                    // Louver extra top (+19) and bottom (+14) bounds expansion
                    int louverT = dockPad + Math.round(19f * H / 1080f);
                    int louverB = dockPad + Math.round(14f * H / 1080f);
                    int[] lbi = ChipLayout.barInsets(inset, topLeft, !topLeft, topLeft,
                            stL, stT, stR, stB, pL, 0, pR, pB,
                            dockPad, louverT, dockPad, louverB, 40);
                    float lDistY = (topLeft ? (lbi[3] - (exactPad + 19f)) : (lbi[5] + pB - (exactPad + 14f))) + lbi[1];
                    check(lDistY >= inset, "Louver dockRect stays on screen at inset=" + inset);
                    check(lbi[3] - (exactPad + 19f) >= 1f && lbi[5] + pB - (exactPad + 14f) >= 1f,
                            "Louver dockRect stays inside ChipBar at inset=" + inset);
                }
            }
        }

        // 2. All 15 Second-Set default palettes match Look.java verbatim (card & HUD), plus Fringe HUD cyan/pink preservation.
        String[] secondIds = {
                "thread", "sidecar", "proof", "lowlight", "bookmark",
                "selvedge", "mist", "terrazzo", "reserve", "cove",
                "sprint", "cobalt", "halftone", "fringe", "satsuma"
        };
        for (String id : secondIds) {
            Map<String, Object> style = Look.builtin(id).style;
            for (boolean hud : new boolean[]{false, true}) {
                LookMotif.SecondPalette sp = LookMotif.resolvePalette(style, 0x4FC3F7, hud);
                check(!sp.bgChanged, id + " default bg matches Look.java (hud=" + hud + ")");
                check(!sp.accentChanged, id + " default accent matches Look.java (hud=" + hud + ")");
            }
        }
        eq(0xF4F3FD, LookMotif.resolvePalette(Look.builtin("mist").style, 0x4FC3F7, true).mid, "mist defaultMid == #F4F3FD");
        eq(0xFFE15F, LookMotif.resolvePalette(Look.builtin("halftone").style, 0x4FC3F7, true).mid, "halftone defaultMid == #FFE15F");
        LookMotif.SecondPalette fringeHud = LookMotif.resolvePalette(Look.builtin("fringe").style, 0x4FC3F7, true);
        eq(0x91F3FF, fringeHud.accent, "fringe HUD preserves cyan accent when chip_focus_background is #FFFAFF");
        eq(0xFF73AB, fringeHud.alt, "fringe HUD preserves pink alt when chip_focus_background is #FFFAFF");

        // Second-set Studio artwork details & multi-stop diagonal gradients
        LookMotif.LiveLevel lv70 = new LookMotif.LiveLevel(70, true, false);
        Map<String, Object> mistSt = Look.builtin("mist").style;
        LookMotif.DrawList mistCard = LookMotif.buildCard(LookMotif.MotifPalette.resolve(mistSt, "#4FC3F7", false), mistSt, 480, 220, lv70);
        check(mistCard.ops.get(0).kind == LookMotif.OpKind.LINEAR_GRAD && mistCard.ops.get(0).gradColors != null
                && mistCard.ops.get(0).gradColors.length == 4, "mist card uses 4-stop diagonal gradient");
        check(mistCard.ops.get(0).points != null && mistCard.ops.get(0).points[2] > mistCard.ops.get(0).points[0]
                && mistCard.ops.get(0).points[3] > mistCard.ops.get(0).points[1], "mist gradient vector is diagonal");

        Map<String, Object> selvSt = Look.builtin("selvedge").style;
        LookMotif.MotifPalette selvPal = LookMotif.MotifPalette.resolve(selvSt, "#4FC3F7", true);
        LookMotif.DrawList selvDock = LookMotif.buildDock(selvPal, selvSt, 400, 360, 56);
        long selvRivets = selvDock.ops.stream().filter(o -> o.kind == LookMotif.OpKind.FILL_CIRCLE).count();
        check(selvRivets >= 2, "selvedge dock draws 2 brass rivets");
        LookMotif.DrawList selvChip = LookMotif.buildChip(selvPal, selvSt, 288, 84, lv70);
        check(selvChip.ops.stream().anyMatch(o -> o.kind == LookMotif.OpKind.STROKE_DASH_ROUND_RECT),
                "selvedge chip draws inner dashed patch stitch");

        Map<String, Object> proofSt = Look.builtin("proof").style;
        LookMotif.MotifPalette proofPal = LookMotif.MotifPalette.resolve(proofSt, "#4FC3F7", true);
        LookMotif.DrawList proofDock = LookMotif.buildDock(proofPal, proofSt, 400, 360, 56);
        long stampBars = proofDock.ops.stream().filter(o -> o.kind == LookMotif.OpKind.FILL_ROUND_RECT
                && o.w < 5f && o.h > 10f && o.x > 350f).count();
        eq(3L, stampBars, "proof dock draws 3-bar stamp mark");

        Map<String, Object> lowSt = Look.builtin("lowlight").style;
        LookMotif.DrawList lowTile = LookMotif.buildTile(
                LookMotif.MotifPalette.resolve(lowSt, "#4FC3F7", true), lowSt, 364, 74, 0, true,
                LookMotif.LiveLevel.fromMeterOrState(null, null, null, "on"));
        eq(2L, lowTile.ops.stream().filter(o -> o.kind == LookMotif.OpKind.STROKE_PATH).count(),
                "lowlight focused tile draws 2 diagonal corner marks");

        Map<String, Object> resSt = Look.builtin("reserve").style;
        LookMotif.DrawList resChip = LookMotif.buildChip(
                LookMotif.MotifPalette.resolve(resSt, "#4FC3F7", true), resSt, 288, 84, lv70);
        check(resChip.ops.stream().anyMatch(o -> o.kind == LookMotif.OpKind.FILL_ROUND_RECT && Math.abs(o.rx - 42f) < 0.5f),
                "reserve chip uses full h/2 pill radius");
        eq(2L, resChip.ops.stream().filter(o -> o.kind == LookMotif.OpKind.STROKE_ELLIPSE).count(),
                "reserve chip draws inner double oval");

        Map<String, Object> bmSt = Look.builtin("bookmark").style;
        LookMotif.DrawList bmDock = LookMotif.buildDock(
                LookMotif.MotifPalette.resolve(bmSt, "#4FC3F7", true), bmSt, 400, 360, 56);
        check(bmDock.ops.stream().anyMatch(o -> o.kind == LookMotif.OpKind.LINE && Math.abs(o.y - 56f) < 0.5f),
                "bookmark dock draws header rule");

        Map<String, Object> cobaltSt = Look.builtin("cobalt").style;
        LookMotif.Face cobaltFace = LookMotif.controlFace(cobaltSt, "#4FC3F7", 0, false, false, "grid");
        eq(44, cobaltFace.ix, "cobalt grid icon x=44");
        eq(43, cobaltFace.iy, "cobalt grid icon y=43");
        LookMotif.DrawList cobaltTile = LookMotif.buildTile(
                LookMotif.MotifPalette.resolve(cobaltSt, "#4FC3F7", true), cobaltSt, 180, 148, 0, false, lv70);
        check(cobaltTile.ops.stream().anyMatch(o -> o.kind == LookMotif.OpKind.FILL_CIRCLE
                && Math.abs(o.x - 44f) < 0.5f && Math.abs(o.y - 43f) < 0.5f && Math.abs(o.rx - 27f) < 0.5f),
                "cobalt tile well centered at (44, 43) r=27");

        // 3. applyStyleSync: Index #132865 tooltip & second-set Cobalt recolor sync
        Map<String, Object> idxDarkTip = new LinkedHashMap<>(Look.builtin("index").style);
        idxDarkTip.put("chip_tooltip_background", "#132865");
        idxDarkTip.put("motif_color", "#803AA6");
        Map<String, Object> idxSynced = LookMotif.applyStyleSync(idxDarkTip);
        check(!"#132865".equals(idxSynced.get("chip_tooltip_background")),
                "Index sync updates #132865 default navy tooltip bg");
        Map<String, Object> cobaltRecolor = new LinkedHashMap<>(cobaltSt);
        cobaltRecolor.put("background", "#B73520");
        Map<String, Object> cobaltSynced = LookMotif.applyStyleSync(cobaltRecolor);
        check(!cobaltSt.get("button_background").equals(cobaltSynced.get("button_background")),
                "Second-set sync updates button_background on Cobalt recolor");
        check(LookMotif.contrastRatio(0xB73520, LookMotif.parseRgb(cobaltSynced.get("title_color"), 0)) >= 4.5,
                "Second-set sync keeps title_color readable on Cobalt recolor");
        eq(cobaltSt, LookMotif.applyStyleSync(cobaltSt),
                "Unmodified second-set Cobalt stays unchanged by applyStyleSync");

        // 4. First-Set Studio geometry: Index, Porcelain, Stereo, Whisper, Extra Life, and non-fallback docks
        Map<String, Object> idxSt = Look.builtin("index").style;
        LookMotif.Face idxFace = LookMotif.statusFace(idxSt, "#4FC3F7");
        eq(54, idxFace.y, "index statusFace aligned to y=54");
        LookMotif.DrawList idxChip = LookMotif.buildChip(
                LookMotif.MotifPalette.resolve(idxSt, "#4FC3F7", true), idxSt, 288, 84, lv70);
        eq(2L, idxChip.ops.stream().filter(o -> o.kind == LookMotif.OpKind.FILL_PATH).count(),
                "index chip draws protruding backing + front folder paths");
        eq(3L, idxChip.ops.stream().filter(o -> o.kind == LookMotif.OpKind.FILL_ROUND_RECT
                && Math.abs(o.y - 12f) < 0.5f && Math.abs(o.w - 5f) < 0.5f).count(),
                "index chip draws 3 vertical ||| tab ticks");

        Map<String, Object> porcSt = Look.builtin("porcelain").style;
        LookMotif.Face porcFace = LookMotif.statusFace(porcSt, "#4FC3F7");
        eq(true, porcFace.inlineMeter, "porcelain statusFace sets inlineMeter=true (no duplicate bar)");
        LookMotif.MotifPalette porcPal = LookMotif.MotifPalette.resolve(porcSt, "#4FC3F7", true);
        LookMotif.DrawList porc0 = LookMotif.buildChip(porcPal, porcSt, 288, 84, new LookMotif.LiveLevel(0, true, false));
        LookMotif.DrawList porc50 = LookMotif.buildChip(porcPal, porcSt, 288, 84, new LookMotif.LiveLevel(50, true, false));
        LookMotif.DrawList porc100 = LookMotif.buildChip(porcPal, porcSt, 288, 84, new LookMotif.LiveLevel(100, true, false));
        LookMotif.Op ptr0 = porc0.ops.stream().filter(o -> o.kind == LookMotif.OpKind.LINE).findFirst().orElse(null);
        LookMotif.Op ptr50 = porc50.ops.stream().filter(o -> o.kind == LookMotif.OpKind.LINE).findFirst().orElse(null);
        LookMotif.Op ptr100 = porc100.ops.stream().filter(o -> o.kind == LookMotif.OpKind.LINE).findFirst().orElse(null);
        check(ptr0 != null && ptr50 != null && ptr100 != null, "porcelain chip knob emits pointer tick");
        float knobCx = 84f * 0.52f;
        check(ptr0.x < knobCx && Math.abs(ptr50.x - knobCx) < 0.5f && ptr100.x > knobCx,
                "porcelain knob pointer rotates from left (0) -> top (50) -> right (100)");
        LookMotif.DrawList porcDock = LookMotif.buildDock(porcPal, porcSt, 400, 360);
        eq(9L, porcDock.ops.stream().filter(o -> o.kind == LookMotif.OpKind.FILL_ROUND_RECT
                && Math.abs(o.w - 4.5f) < 0.5f && Math.abs(o.h - 20f) < 0.5f).count(),
                "porcelain dock draws 9 ceramic vent slots");

        Map<String, Object> stereoSt = Look.builtin("stereo").style;
        LookMotif.MotifPalette stereoPal = LookMotif.MotifPalette.resolve(stereoSt, "#4FC3F7", true);
        LookMotif.DrawList stereoHero = LookMotif.buildHero(stereoPal, stereoSt, 440, 150, 0, lv70, 0, 1);
        eq(14L, stereoHero.ops.stream().filter(o -> o.kind == LookMotif.OpKind.FILL_ROUND_RECT
                && Math.abs(o.y - 12f) < 0.5f && Math.abs(o.w - 4f) < 0.5f && Math.abs(o.h - 16f) < 0.5f).count(),
                "stereo hero draws 14 vertical grill slits");
        check(stereoHero.ops.stream().filter(o -> o.kind == LookMotif.OpKind.FILL_CIRCLE
                && Math.abs(o.y - 20f) < 0.5f).count() == 2L, "stereo hero draws power LED bezel + orange dot");
        check(stereoHero.hasPart("needle"), "stereo hero preserves animated needle part");

        Map<String, Object> whSt = Look.builtin("whisper").style;
        LookMotif.MotifPalette whPal = LookMotif.MotifPalette.resolve(whSt, "#4FC3F7", false);
        eq(1, LookMotif.buildCard(whPal, whSt, 480, 220, lv70).ops.size(),
                "whisper card has clean backdrop with no extraneous wave bars");
        eq(14L, LookMotif.buildChip(LookMotif.MotifPalette.resolve(whSt, "#4FC3F7", true), whSt, 288, 84, lv70)
                .ops.stream().filter(o -> o.kind == LookMotif.OpKind.FILL_ROUND_RECT && o.w < 10f).count(),
                "whisper chip draws 14 wave bars");

        Map<String, Object> depSt = Look.builtin("departures").style;
        LookMotif.DrawList depDock = LookMotif.buildDock(
                LookMotif.MotifPalette.resolve(depSt, "#4FC3F7", true), depSt, 400, 360);
        eq(8L, depDock.ops.stream().filter(o -> o.kind == LookMotif.OpKind.FILL_PATH).count(),
                "departures dock draws 8 caution chevrons");

        Map<String, Object> exSt = Look.builtin("extra-life").style;
        LookMotif.MotifPalette exPal = LookMotif.MotifPalette.resolve(exSt, "#4FC3F7", true);
        LookMotif.DrawList exBar = LookMotif.buildExtraLifePowerBar(exPal, 320f, 12f, lv70);
        eq(10, exBar.ops.size(), "extra_life power bar draws 10 segments");
        eq(7L, exBar.ops.stream().filter(o -> (o.color & 0xffffff) == exPal.secondary).count(),
                "extra_life power bar lights 7 of 10 segments at 70%");

        // 5. Meter-label deduplication
        eq("Lamps", ChipSpec.stripRedundantValueSuffix("Lamps · 70%", "70"), "strip trailing · 70% against 70");
        eq("Lamps", ChipSpec.stripRedundantValueSuffix("Lamps · 70%", "70%"), "strip trailing · 70% against 70%");
        eq("Lamps", ChipSpec.stripRedundantValueSuffix("Lamps · 70", "70%"), "strip trailing · 70 against 70%");
        eq("Porch", ChipSpec.stripRedundantValueSuffix("Porch · On", "On"), "strip trailing · On against On");
        eq("Kitchen · 4:05", ChipSpec.stripRedundantValueSuffix("Kitchen · 4:05", "On"), "keep unrelated suffix");
        eq("Lamps", ChipSpec.stripRedundantValueSuffix("Lamps", "70%"), "unchanged without separator");

        pass("fourReceiverVisualParity: Aperture/Louver bounds, 15 Second-Set palettes, gradients, StyleSync, First-Set art, meter dedup");
    }

    @SuppressWarnings("unchecked")
    static void audioViewingParityTests() throws Exception {
        // ---- Contract A: ViewingPolicy allow_audio, persistence default-omission, reload, panel_id, ViewingEditor ----
        class MemStore implements FreePolicy.Store {
            long ms;
            int minute = 720;
            String raw;
            final Entitlements access = Entitlements.memory(true);
            final EventLog log = new EventLog(() -> ms, new SecureRandom());
            ViewingPolicy open() { return new ViewingPolicy(this, access, "people"::equals, () -> ms, () -> minute, log); }
            public String read() { return raw; }
            public void commit(String value) { raw = value; }
        }
        MemStore ms = new MemStore();
        ViewingPolicy vp = ms.open();
        eq("urgent", vp.allowAudio("cinema"), "default cinema allow_audio");
        eq("urgent", vp.allowAudio("gaming"), "default gaming allow_audio");
        eq("urgent", vp.allowAudio("night"), "default night allow_audio");
        eq("none", vp.allowAudio("guest"), "default guest allow_audio");
        eq("all", vp.allowAudio("normal"), "default normal allow_audio");
        eq("normal", vp.selection(), "default selection");
        eq(List.of("id", "safe_bottom", "zones", "private_categories", "stack", "allow_audio"),
                new ArrayList<>(vp.preset("cinema").keySet()), "canonical preset key order");

        // Selection-only PUT with defaults omits allow_audio on disk (downgrade-safe).
        vp.put(Json.fields("revision", 0, "selection", "cinema"));
        Map<String,Object> diskDefault = Json.parse(ms.raw);
        for (Map<String,Object> preset : (List<Map<String,Object>>) diskDefault.get("presets")) {
            check(!preset.containsKey("allow_audio"), "default allow_audio omitted on disk for " + preset.get("id"));
        }
        eq("cinema", vp.selection(), "selection updated");

        // Validation: invalid values & guest lock.
        java.util.function.Function<Map<String,Object>, List<Map<String,Object>>> withOverride = patch -> {
            List<Map<String,Object>> copy = (List<Map<String,Object>>) Json.parseValue(Json.stringify(vp.state("").get("presets")));
            for (Map<String,Object> p : copy) {
                if (patch.get("id").equals(p.get("id"))) p.putAll(patch);
            }
            return copy;
        };
        for (Object bad : new Object[]{"always", "", "loud", true, 1, null, List.of()}) {
            failure(() -> vp.put(Json.fields("revision", 1, "selection", "cinema",
                    "presets", withOverride.apply(Json.fields("id", "cinema", "allow_audio", bad)))), 400, "bad viewing");
        }
        for (String forbidden : List.of("urgent", "all")) {
            failure(() -> vp.put(Json.fields("revision", 1, "selection", "cinema",
                    "presets", withOverride.apply(Json.fields("id", "guest", "allow_audio", forbidden)))), 400, "bad viewing");
        }

        // Custom allow_audio + panel_id: persisted ONLY on customized presets, preserved across selection-only PUT and reload.
        List<Map<String,Object>> customPresets = withOverride.apply(Json.fields("id", "cinema", "allow_audio", "all", "panel_id", "movie"));
        for (Map<String,Object> p : customPresets) {
            if ("night".equals(p.get("id"))) p.put("allow_audio", "none");
            if ("guest".equals(p.get("id"))) p.put("allow_audio", "none");
        }
        vp.put(Json.fields("revision", 1, "selection", "cinema", "presets", customPresets));
        eq(2, vp.state("").get("revision"), "custom allow_audio bumped revision");
        eq(List.of("id", "safe_bottom", "zones", "private_categories", "stack", "allow_audio", "panel_id"),
                new ArrayList<>(vp.preset("cinema").keySet()), "canonical preset order with panel_id");
        // Idempotent repeat PUT does not bump revision.
        vp.put(Json.fields("revision", 2, "selection", "cinema", "presets", customPresets));
        eq(2, vp.state("").get("revision"), "idempotent custom PUT");
        // Selection-only PUT preserves custom allow_audio.
        vp.put(Json.fields("revision", 2, "selection", "night"));
        eq(3, vp.state("").get("revision"), "selection-only PUT bumped revision");
        eq("all", vp.allowAudio("cinema"), "cinema custom allow_audio preserved");
        eq("none", vp.allowAudio("night"), "night custom allow_audio preserved");
        // Verify disk writes allow_audio ONLY for non-default presets (cinema=all, night=none) and omits gaming/guest.
        Map<String,Object> diskCustom = Json.parse(ms.raw);
        for (Map<String,Object> preset : (List<Map<String,Object>>) diskCustom.get("presets")) {
            String pid = (String) preset.get("id");
            if ("cinema".equals(pid)) { eq("all", preset.get("allow_audio"), "disk cinema all"); eq("movie", preset.get("panel_id"), "disk panel_id"); }
            else if ("night".equals(pid)) eq("none", preset.get("allow_audio"), "disk night none");
            else check(!preset.containsKey("allow_audio"), "disk omits default allow_audio for " + pid);
        }
        // Reload restores custom allow_audio and defaults.
        ViewingPolicy reloaded = ms.open();
        eq("all", reloaded.allowAudio("cinema"), "reloaded cinema all");
        eq("urgent", reloaded.allowAudio("gaming"), "reloaded gaming default urgent");
        eq("none", reloaded.allowAudio("night"), "reloaded night none");
        eq("none", reloaded.allowAudio("guest"), "reloaded guest none");
        eq("movie", reloaded.preset("cinema").get("panel_id"), "reloaded panel_id");
        // Corrupt allow_audio on disk fails closed to guest repair_required.
        ms.raw = ms.raw.replace("\"allow_audio\":\"all\"", "\"allow_audio\":\"bogus\"");
        ViewingPolicy corrupt = ms.open();
        eq("guest", corrupt.mode(), "corrupt allow_audio fails closed to guest");
        eq(true, corrupt.state("").get("repair_required"), "repair_required on corrupt allow_audio");

        // ViewingEditor audio row on non-guest pages, absent on guest, cycling + reset.
        Fake edFake = new Fake();
        edFake.cards.configureViewing(Entitlements.memory(true), edFake.auth);
        ViewingEditor editor = new ViewingEditor(edFake.cards, edFake.auth, s -> s);
        editor.press("edit.guest", 1);
        check(editor.rows().stream().noneMatch(r -> "audio".equals(r.key)), "no audio row on guest preset");
        editor.press("back", 1);
        editor.press("edit.cinema", 1);
        ViewingEditor.Row audioRow = editor.rows().stream().filter(r -> "audio".equals(r.key)).findFirst().orElseThrow();
        check(audioRow.adjustable(), "audio row is adjustable");
        eq("audio", audioRow.label, "audio label key");
        eq("audio_urgent", audioRow.value, "audio initial value key");
        editor.press("audio", 1);
        eq("audio_all", editor.rows().stream().filter(r -> "audio".equals(r.key)).findFirst().orElseThrow().value, "cycle urgent -> all");
        editor.press("audio", 1);
        eq("audio_none", editor.rows().stream().filter(r -> "audio".equals(r.key)).findFirst().orElseThrow().value, "cycle all -> none");
        editor.press("audio", -1);
        eq("audio_all", editor.rows().stream().filter(r -> "audio".equals(r.key)).findFirst().orElseThrow().value, "reverse all");
        editor.press("save", 1);
        eq("all", edFake.cards.viewing().allowAudio("cinema"), "editor saved allow_audio");
        editor.press("edit.cinema", 1);
        editor.press("reset", 1);
        eq("audio_urgent", editor.rows().stream().filter(r -> "audio".equals(r.key)).findFirst().orElseThrow().value, "reset restores urgent");
        editor.press("save", 1);
        eq("urgent", edFake.cards.viewing().allowAudio("cinema"), "editor reset persisted urgent");

        // /v1/status viewing_selection vs viewing_mode (Auto selecting Cinema via rule), viewing.changed strictly mode+revision.
        Fake statusFake = new Fake();
        String tok = statusFake.issue("admin");
        eq("normal", ok(statusFake.settingsRequest("GET", "/v1/status", tok, Json.fields())).get("viewing_selection"), "initial viewing_selection");
        ok(statusFake.settingsRequest("PUT", "/v1/viewing", tok, Json.fields("revision", 0, "selection", "auto",
                "rules", List.of(Json.fields("mode", "cinema", "kind", "playback", "value", "playing")))));
        statusFake.cards.viewing().nativeState(null, "playing");
        statusFake.now += 2000;
        statusFake.cards.tick();
        Map<String,Object> stAuto = ok(statusFake.settingsRequest("GET", "/v1/status", tok, Json.fields()));
        eq("auto", stAuto.get("viewing_selection"), "status reports viewing_selection=auto");
        eq("cinema", stAuto.get("viewing_mode"), "status reports effective viewing_mode=cinema");
        eq("rule", stAuto.get("viewing_source"), "status reports viewing_source=rule");
        for (Object evObj : statusFake.since(0)) {
            Map<String,Object> ev = (Map<String,Object>) evObj;
            if ("viewing.changed".equals(ev.get("type"))) {
                eq(Set.of("time", "type", "seq", "mode", "revision"), ev.keySet(), "viewing.changed strictly mode+revision");
            }
        }

        // ---- Contract B: Full urgency matrix, effectiveUrgent, card sounds, selective cancellation ----
        Fake mat = new Fake();
        String matTok = mat.issue("admin");
        // Verify effectiveUrgent on AnnounceSpec.forCard + speaker_at_night consistency.
        Map<String,Object> nightAudioCfg = Json.fields("speaker_at_night", "urgent");
        AnnounceSpec ordSpoken = AnnounceSpec.forCard(Json.fields("output", "speaker"), mat.settings,
                new CardSpec(Json.fields("title", "Plain"), mat.settings));
        check(!ordSpoken.urgent, "ordinary spoken card not urgent");
        failure(() -> ordSpoken.checkNight("speaker", true, nightAudioCfg), 409, "quiet hours");
        for (CardSpec urgentCard : List.of(
                new CardSpec(Json.fields("title", "High", "priority", "high"), mat.settings),
                new CardSpec(Json.fields("title", "Door", "category", "doorbell"), mat.settings),
                new CardSpec(Json.fields("title", "Flag", "urgent", true), mat.settings))) {
            AnnounceSpec uSpec = AnnounceSpec.forCard(Json.fields("output", "speaker"), mat.settings, urgentCard);
            check(uSpec.urgent, "effectiveUrgent set for " + urgentCard.title);
            uSpec.checkNight("speaker", true, nightAudioCfg); // allowed at night under speaker_at_night=urgent
        }
        AnnounceSpec nestedUrgent = AnnounceSpec.forCard(Json.fields("output", "speaker", "urgent", true), mat.settings,
                new CardSpec(Json.fields("title", "Nested"), mat.settings));
        check(nestedUrgent.urgent, "nested announce.urgent=true sets spec.urgent");
        nestedUrgent.checkNight("speaker", true, nightAudioCfg);

        // Helper to set mode + optional preset allow_audio + DND.
        int[] rev = {0};
        java.util.function.BiConsumer<String, String> setModeAudio = (mode, allow) -> {
            try {
                if (allow != null && !"normal".equals(mode) && !"guest".equals(mode)) {
                    List<Map<String,Object>> ps = (List<Map<String,Object>>) Json.parseValue(
                            Json.stringify(mat.cards.viewing().state("").get("presets")));
                    for (Map<String,Object> p : ps) if (mode.equals(p.get("id"))) p.put("allow_audio", allow);
                    ok(mat.settingsRequest("PUT", "/v1/viewing", matTok, Json.fields("revision", rev[0], "selection", mode, "presets", ps)));
                    rev[0] = ((Number) mat.cards.viewing().state("").get("revision")).intValue();
                } else {
                    ok(mat.settingsRequest("PUT", "/v1/viewing", matTok, Json.fields("revision", rev[0], "selection", mode)));
                    rev[0] = ((Number) mat.cards.viewing().state("").get("revision")).intValue();
                }
            } catch (IOException e) { throw new AssertionError(e); }
        };
        java.util.function.Consumer<Boolean> setDnd = dnd -> {
            try { ok(mat.settingsRequest("PUT", "/v1/settings", matTok, Json.fields("display", Json.fields("dnd", dnd)))); }
            catch (IOException e) { throw new AssertionError(e); }
        };

        // Matrix rows: {mode, allowAudio, dnd, expectNonUrgentReason, expectUrgentReason}
        Object[][] matrix = {
                {"normal", null, false, null, null},
                {"normal", null, true, "dnd", null},
                {"cinema", "urgent", false, "quiet", null},
                {"cinema", "all", false, null, null},
                {"cinema", "all", true, "dnd", null},
                {"cinema", "none", false, "quiet", "quiet"},
                {"gaming", "urgent", false, "quiet", null},
                {"gaming", "all", false, null, null},
                {"gaming", "none", false, "quiet", "quiet"},
                {"night", "urgent", false, "quiet", null},
                {"night", "all", false, null, null},
                {"night", "none", false, "quiet", "quiet"},
                {"guest", null, false, "privacy", "privacy"},
        };
        int seqId = 0;
        Map<String,Object> once = Json.fields("text", "Hi", "request_id", "once", "card", Json.fields("title", "Hi"));
        Object firstJob = ok(mat.settingsRequest("POST", "/v1/announce", matTok, once)).get("job");
        check(!mat.accepted.card.owner.isEmpty(), "an announcement's card belongs to the app that sent it");
        for (Object[] row : matrix) {
            String mode = (String) row[0], allow = (String) row[1];
            boolean dnd = (Boolean) row[2];
            String wantNon = (String) row[3], wantUrg = (String) row[4];
            setDnd.accept(false);
            setModeAudio.accept("normal", null);
            setModeAudio.accept(mode, allow);
            setDnd.accept(dnd);
            mat.stop();
            mat.cards.clear(Json.fields("all", true));

            String ctx = mode + "/" + allow + "/dnd=" + dnd;
            eq(wantNon, mat.cards.audioSilenceReason(false), ctx + " non-urgent reason");
            eq(wantUrg, mat.cards.audioSilenceReason(true), ctx + " urgent reason");

            // Plain /v1/announce non-urgent & urgent.
            Reply aNon = mat.settingsRequest("POST", "/v1/announce", matTok, Json.fields("text", "Hi"));
            if (wantNon == null) eq(200, aNon.code, ctx + " announce non-urgent allowed");
            else error(aNon, 409, wantNon);
            Map<String,Object> again = ok(mat.settingsRequest("POST", "/v1/announce", matTok, once));
            check(Boolean.TRUE.equals(again.get("duplicate")) && firstJob.equals(again.get("job")), ctx + " a repeated request keeps its answer");
            mat.stop();
            Reply aUrg = mat.settingsRequest("POST", "/v1/announce", matTok, Json.fields("text", "Urg", "urgent", true));
            if (wantUrg == null) eq(200, aUrg.code, ctx + " announce urgent allowed");
            else error(aUrg, 409, wantUrg);
            mat.stop();

            // Spoken cards: ordinary, high, doorbell, card.urgent=true, nested announce.urgent=true.
            Object[][] cardCases = {
                    {"ordinary", Json.fields("id", "m_" + (seqId++), "title", "Ord", "announce", true), wantNon},
                    {"high", Json.fields("id", "m_" + (seqId++), "title", "Hi", "priority", "high", "announce", true), wantUrg},
                    {"doorbell", Json.fields("id", "m_" + (seqId++), "title", "Bell", "category", "doorbell", "announce", true), wantUrg},
                    {"urgent_card", Json.fields("id", "m_" + (seqId++), "title", "Urg", "urgent", true, "announce", true), wantUrg},
                    {"nested_urgent", Json.fields("id", "m_" + (seqId++), "title", "Nest", "announce", Json.fields("urgent", true)), wantUrg},
            };
            for (Object[] cc : cardCases) {
                mat.stop();
                mat.cards.clear(Json.fields("all", true));
                Map<String,Object> res = ok(mat.settingsRequest("POST", "/v1/cards", matTok, (Map<String,Object>) cc[1]));
                Map<String,Object> ann = announcement(res);
                String expectSkip = (String) cc[2];
                eq(true, ann.get("ok"), ctx + " " + cc[0] + " announce.ok");
                if (expectSkip == null) {
                    check(ann.get("job") instanceof String && !ann.containsKey("skipped"), ctx + " " + cc[0] + " admitted");
                } else {
                    eq(expectSkip, ann.get("skipped"), ctx + " " + cc[0] + " skipped");
                    check(!ann.containsKey("job"), ctx + " " + cc[0] + " no job");
                }
            }
        }

        // Card-sound urgency & non-pill allow_audio="all" card sounds.
        check(!AnnounceSpec.cardSound("chime", 50).urgent, "2-arg cardSound not urgent");
        check(!AnnounceSpec.cardSound("chime", 50, "duck").urgent, "3-arg cardSound not urgent");
        check(AnnounceSpec.cardSound("chime", 50, "duck", true).urgent, "4-arg cardSound urgent");
        Fake snd = new Fake();
        String sndTok = snd.issue("admin");
        ok(snd.settingsRequest("PUT", "/v1/viewing", sndTok, Json.fields("revision", 0, "selection", "cinema")));
        snd.post("ord_cin", "style", Json.fields("sound", "chime"));
        snd.attach();
        eq(0, snd.sounds, "Cinema default allow_audio=urgent mutes ordinary card sound");
        snd.cards.clear(Json.fields("all", true));
        snd.post("bell_cin", "category", "doorbell", "style", Json.fields("sound", "chime"));
        snd.attach();
        eq(1, snd.sounds, "Cinema default allow_audio=urgent plays doorbell card sound");
        check(snd.lastCardSoundUrgent, "doorbell card sound carries urgent=true");
        snd.cards.clear(Json.fields("all", true));
        List<Map<String,Object>> allPresets = (List<Map<String,Object>>) Json.parseValue(
                Json.stringify(snd.cards.viewing().state("").get("presets")));
        for (Map<String,Object> p : allPresets) {
            if ("cinema".equals(p.get("id")) || "gaming".equals(p.get("id"))) p.put("allow_audio", "all");
        }
        ok(snd.settingsRequest("PUT", "/v1/viewing", sndTok, Json.fields("revision", 1, "selection", "cinema", "presets", allPresets)));
        snd.post("ord_all", "style", Json.fields("sound", "chime"));
        snd.attach();
        eq(2, snd.sounds, "Cinema allow_audio=all permits non-pill ordinary card sound");
        check(!snd.lastCardSoundUrgent, "ordinary card sound carries urgent=false");
        snd.cards.clear(Json.fields("all", true));
        ok(snd.settingsRequest("PUT", "/v1/viewing", sndTok, Json.fields("revision", 2, "selection", "gaming")));
        snd.post("pill_game", "style", Json.fields("sound", "chime"));
        snd.attach();
        eq(2, snd.sounds, "Gaming glance pill remains force-muted even under allow_audio=all");

        // Selective cancellation in BOTH urgency orders + cancelAll.
        // Order 1: active=non-urgent, queued=[urgent, non-urgent2]; enable DND via PUT /v1/settings.
        Fake sel1 = new Fake();
        String sel1Tok = sel1.issue("admin");
        AnnounceSpec n1 = new AnnounceSpec(Json.fields("text", "n1"), sel1.settings);
        AnnounceSpec u1 = new AnnounceSpec(Json.fields("text", "u1", "urgent", true), sel1.settings);
        AnnounceSpec n2 = new AnnounceSpec(Json.fields("text", "n2"), sel1.settings);
        sel1.jobs.add(n1); sel1.jobs.add(u1); sel1.jobs.add(n2);
        eq(n1, sel1.jobs.start(), "active is non-urgent");
        ok(sel1.settingsRequest("PUT", "/v1/settings", sel1Tok, Json.fields("display", Json.fields("dnd", true))));
        eq(List.of(false), sel1.silenceCalls, "DND enable triggered selective silenceForViewing(false)");
        eq(List.of(n1), sel1.cancelledActive, "active non-urgent cancelled");
        eq(List.of(n2), sel1.drainedWaiting, "queued non-urgent drained");
        sel1.jobs.finished();
        eq(u1, sel1.jobs.start(), "queued urgent survived DND transition");
        sel1.jobs.finished();
        check(!sel1.jobs.busy(), "queue now empty");

        // Order 2: active=urgent, queued=[non-urgent, urgent2]; enter Cinema (allow_audio=urgent).
        Fake sel2 = new Fake();
        String sel2Tok = sel2.issue("admin");
        AnnounceSpec uActive = new AnnounceSpec(Json.fields("text", "ua", "urgent", true), sel2.settings);
        AnnounceSpec nQueued = new AnnounceSpec(Json.fields("text", "nq"), sel2.settings);
        AnnounceSpec uQueued = new AnnounceSpec(Json.fields("text", "uq", "urgent", true), sel2.settings);
        sel2.jobs.add(uActive); sel2.jobs.add(nQueued); sel2.jobs.add(uQueued);
        eq(uActive, sel2.jobs.start(), "active is urgent");
        ok(sel2.settingsRequest("PUT", "/v1/viewing", sel2Tok, Json.fields("revision", 0, "selection", "cinema")));
        eq(List.of(false), sel2.silenceCalls, "Cinema(urgent) triggered silenceForViewing(false)");
        eq(List.of(), sel2.cancelledActive, "active urgent NOT cancelled");
        eq(List.of(nQueued), sel2.drainedWaiting, "queued non-urgent drained");
        // Now edit Cinema preset to allow_audio="none" -> cancelAll=true cancels BOTH active and queued urgent!
        List<Map<String,Object>> nonePresets = (List<Map<String,Object>>) Json.parseValue(
                Json.stringify(sel2.cards.viewing().state("").get("presets")));
        for (Map<String,Object> p : nonePresets) if ("cinema".equals(p.get("id"))) p.put("allow_audio", "none");
        ok(sel2.settingsRequest("PUT", "/v1/viewing", sel2Tok, Json.fields("revision", 1, "selection", "cinema", "presets", nonePresets)));
        eq(List.of(false, true), sel2.silenceCalls, "allow_audio=none triggered silenceForViewing(true)");
        eq(List.of(uActive), sel2.cancelledActive, "active urgent cancelled under allow_audio=none");
        eq(List.of(nQueued, uQueued), sel2.drainedWaiting, "queued urgent drained under allow_audio=none");

        // ---- Contract C: Durable skipped spoken receipts, capacity 429, failed write 500, TTL & downgrade safety ----
        // 1. Full 256-entry store -> 429 BEFORE mutating board; without request_id still posts with skipped receipt.
        Fake cap = new Fake();
        String capTok = cap.issue("admin");
        List<Map<String,Object>> fullRows = new ArrayList<>();
        for (int i = 0; i < 256; i++) fullRows.add(Json.fields("id", "k" + i, "job", "j" + i, "at", cap.now, "state", "played"));
        Files.writeString(new File(cap.directory, "request-ids.json").toPath(), Json.stringify(fullRows));
        cap.restart();
        capTok = cap.issue("admin");
        ok(cap.settingsRequest("PUT", "/v1/viewing", capTok, Json.fields("revision", 0, "selection", "night")));
        error(cap.settingsRequest("POST", "/v1/cards", capTok,
                Json.fields("id", "c_full", "title", "Blocked", "announce", Json.fields("request_id", "r_full"))),
                429, "too many request ids");
        eq(0, cap.cards.rows().size(), "full store 429 did not post card");
        Map<String,Object> noIdSkipped = ok(cap.settingsRequest("POST", "/v1/cards", capTok,
                Json.fields("id", "c_noid", "title", "NoId", "announce", true)));
        eq("quiet", announcement(noIdSkipped).get("skipped"), "no request_id succeeds when store full");
        eq(1, cap.cards.rows().size(), "no-id silenced card posted");

        // 2. Failed write -> 500 store failed and card NEVER posted.
        Fake failStore = new Fake();
        failStore.settings.put(at("display.dnd", true));
        failStore.cards.tick();
        check(new File(failStore.directory, "request-ids.json.tmp").mkdir(), "obstruct skipped receipt write");
        failure(() -> failStore.card("id", "c_fail", "priority", "critical", "title", "Secret",
                "announce", Json.fields("request_id", "r_fail")), 500, "store failed");
        eq(0, failStore.cards.rows().size(), "failed skipped receipt write never posted card");
        eq(null, failStore.requestIds.find("r_fail"), "failed skipped receipt not cached in memory");

        // 3. Restart persistence within TTL, lost-reply replay after DND clears, Guest privacy, downgrade readability.
        Fake dur = new Fake();
        String durTok = dur.issue("admin");
        ok(dur.settingsRequest("PUT", "/v1/settings", durTok, Json.fields("display", Json.fields("dnd", true))));
        Map<String,Object> dndFirst = ok(dur.settingsRequest("POST", "/v1/cards", durTok,
                Json.fields("id", "dnd_c", "title", "Laundry", "message", "Done",
                        "announce", Json.fields("request_id", "req_dnd_1"))));
        eq("skipped", dndFirst.get("state"), "dnd card skipped");
        eq("dnd", dndFirst.get("reason"), "dnd card reason");
        eq(Json.fields("ok", true, "skipped", "dnd"), announcement(dndFirst), "dnd skipped announce");

        // Guest privacy: skipped receipt never persists title/message text on disk.
        ok(dur.settingsRequest("PUT", "/v1/viewing", durTok, Json.fields("revision", 0, "selection", "guest")));
        Map<String,Object> guestFirst = ok(dur.settingsRequest("POST", "/v1/cards", durTok,
                Json.fields("id", "guest_c", "title", "PrivateSecretTitle", "message", "PrivateSecretMsg",
                        "category", "camera", "announce", Json.fields("request_id", "req_guest_1"))));
        eq("privacy", announcement(guestFirst).get("skipped"), "guest skipped privacy");
        File journalFile = new File(dur.directory, "request-ids.json");
        String rawJournal = Files.readString(journalFile.toPath());
        check(!rawJournal.contains("PrivateSecretTitle") && !rawJournal.contains("PrivateSecretMsg"),
                "skipped receipt never persists raw title or message");

        // Verify exact legacy-compatible on-disk format (fresh AND expired 600,001 ms).
        List<Map<String,Object>> diskRows = (List<Map<String,Object>>) Json.parseValue(rawJournal);
        eq(2, diskRows.size(), "two durable skipped receipts");
        for (Map<String,Object> row : diskRows) {
            check(CardSpec.key(row.get("id")), "legacy key valid");
            eq("", row.get("job"), "legacy string job=''");
            eq("stopped", row.get("state"), "legacy terminal state='stopped'");
            check(((String) row.get("state")).matches("queued|playing|played|stopped|error|interrupted"),
                    "matches unchanged legacy STATE_REGEX");
            check(List.of("privacy", "quiet", "dnd").contains(row.get("skipped")), "valid skipped reason");
            eq(Set.of("id", "category", "state", "reason"), ((Map<?,?>) row.get("card")).keySet(), "cardFields only");
        }

        // Restart + clear DND & Guest -> lost-reply replay at +599,999 ms returns duplicate skipped WITHOUT reposting/speaking.
        dur.restart();
        durTok = dur.issue("admin");
        ok(dur.settingsRequest("PUT", "/v1/settings", durTok, Json.fields("display", Json.fields("dnd", false))));
        dur.now += 599999;
        Map<String,Object> dndReplay = ok(dur.settingsRequest("POST", "/v1/cards", durTok,
                Json.fields("id", "other_id", "title", "Retry", "announce", Json.fields("request_id", "req_dnd_1"))));
        eq("dnd_c", dndReplay.get("id"), "replayed original card id");
        eq("skipped", dndReplay.get("state"), "replayed original card state");
        eq(Json.fields("ok", true, "duplicate", true, "skipped", "dnd"), announcement(dndReplay), "duplicate skipped receipt");
        eq(0, dur.admissions, "no speech after DND cleared on replay");
        eq(0, dur.cards.rows().size(), "no card reposted after DND cleared on replay");

        // Expired (600,001 ms) skipped receipt prunes cleanly on reload (both legacy check & new loader).
        dur.now += 2; // total +600,001 ms
        dur.restart();
        eq(null, dur.requestIds.find("req_dnd_1"), "expired skipped receipt pruned on reload");
        eq(null, dur.requestIds.find("req_guest_1"), "expired guest receipt pruned on reload");
        // Corrupt skipped value on disk fails load with 500 store failed.
        Files.writeString(journalFile.toPath(), Json.stringify(List.of(
                Json.fields("id", "bad1", "job", "", "state", "stopped", "skipped", "bogus", "at", dur.now))));
        RequestIds corruptIds = new RequestIds(journalFile, () -> dur.now);
        failure(() -> corruptIds.find("bad1"), 500, "store failed");

        // ---- Contract D: Night urgent spoken card vs 6s Night cap & generation-owned active-audio hold ----
        Fake hold = new Fake();
        String holdTok = hold.issue("admin");
        ok(hold.settingsRequest("PUT", "/v1/viewing", holdTok, Json.fields("revision", 0, "selection", "night")));
        // Ordinary silent Night card still caps at 6s.
        hold.post("night_ord", "style", Json.fields("duration", 25));
        hold.now += 5999;
        state(hold, "night_ord", "showing", null);
        hold.now += 1;
        state(hold, "night_ord", "ended", "expired");
        // Allowed urgent spoken card in Night mode with 12s voice keeps full 15s (12s + 3s).
        hold.card("id", "night_urg", "category", "doorbell", "style", Json.fields("duration", 10), "announce", true);
        hold.spokenJobs.get(0).show(hold.cards, 12000);
        hold.now += 6000;
        state(hold, "night_urg", "showing", null);
        hold.now += 8999;
        state(hold, "night_urg", "showing", null);
        hold.now += 1;
        state(hold, "night_urg", "ended", "expired");

        // Active audio hold: 3s card with unknown (-1) duration held for 20s, then 3s grace on release.
        ok(hold.settingsRequest("PUT", "/v1/viewing", holdTok, Json.fields("revision", 1, "selection", "normal")));
        hold.post("short_voice", "style", Json.fields("duration", 3));
        CardSpec shortSpec = hold.cards.showing().get(0).spec;
        long order1 = hold.cards.holdAudio(shortSpec, CardBoard.MAX_AUDIO_HOLD_MS);
        check(order1 > 0, "audio hold acquired");
        hold.now += 20000;
        state(hold, "short_voice", "showing", null);
        hold.cards.releaseAudioHold("short_voice", order1, CardBoard.AUDIO_HOLD_GRACE_MS);
        hold.now += 2999;
        state(hold, "short_voice", "showing", null);
        hold.now += 1;
        state(hold, "short_voice", "ended", "expired");

        // Dismissal / replacement supersedes hold; stale release never resurrects or extends newer card.
        hold.post("replace_me", "style", Json.fields("duration", 3));
        long staleOrder = hold.cards.holdAudio(hold.cards.showing().get(0).spec, CardBoard.MAX_AUDIO_HOLD_MS);
        hold.cards.delete("replace_me");
        state(hold, "replace_me", "ended", "cleared");
        hold.cards.releaseAudioHold("replace_me", staleOrder, CardBoard.AUDIO_HOLD_GRACE_MS);
        eq(0, hold.cards.rows().size(), "stale release never resurrects dismissed card");
        hold.post("replace_me", "style", Json.fields("duration", 3));
        long newDeadline = hold.cards.showing().get(0).deadline;
        hold.cards.releaseAudioHold("replace_me", staleOrder, 30000);
        eq(newDeadline, hold.cards.showing().get(0).deadline, "stale release never mutates replacement card");
        hold.cards.clear(Json.fields("all", true));

        // Night post-speech grace caps remaining lifetime to <= 6s; unbounded hold still caps at 65s.
        ok(hold.settingsRequest("PUT", "/v1/viewing", holdTok, Json.fields("revision", 2, "selection", "night")));
        hold.post("night_hold", "category", "doorbell", "style", Json.fields("duration", 30));
        long nightOrder = hold.cards.holdAudio(hold.cards.showing().get(0).spec, 999999L);
        hold.now += 64999;
        state(hold, "night_hold", "showing", null);
        hold.now += 1;
        state(hold, "night_hold", "ended", "expired");
        hold.post("night_grace", "category", "doorbell", "style", Json.fields("duration", 30));
        long ngOrder = hold.cards.holdAudio(hold.cards.showing().get(0).spec, CardBoard.MAX_AUDIO_HOLD_MS);
        hold.now += 2000;
        hold.cards.releaseAudioHold("night_grace", ngOrder, 10000);
        eq(hold.now + 6000L, hold.cards.showing().get(0).deadline, "Night post-speech grace capped to 6s");

        // ---- TvControl.musicVolumeStatus ----
        eq(Json.fields("stream_music_volume", 12, "stream_music_max", 25, "stream_music_muted", false),
                TvControl.musicVolumeStatus(12, 25, false), "valid music volume");
        eq(Json.fields("stream_music_volume", 0, "stream_music_max", 15, "stream_music_muted", true),
                TvControl.musicVolumeStatus(0, 15, true), "zero muted music volume");
        eq(Json.fields("stream_music_volume", 0, "stream_music_max", 25, "stream_music_muted", false),
                TvControl.musicVolumeStatus(-3, 25, false), "clamp negative volume");
        eq(Json.fields("stream_music_volume", 25, "stream_music_max", 25, "stream_music_muted", false),
                TvControl.musicVolumeStatus(99, 25, false), "clamp above-max volume");
        eq(Json.fields("stream_music_muted", true),
                TvControl.musicVolumeStatus(5, 0, true), "omit volume/max when max <= 0");

        pass("audioViewingParityTests: Contract A-D allow_audio, urgency matrix, selective cancel, durable skipped receipts, Night hold, TvControl.musicVolumeStatus");
    }

    static void photoExpandParityTests() throws Exception {
        // ---- CardSpec.localPhotoControlsOnly() and holdable() ----
        Fake f = new Fake();
        CardSpec passivePhoto = new CardSpec(Json.fields(
                "id", "p_passive", "title", "Photo", "image", Json.fields("photo", "phone_img1"),
                "buttons", List.of(
                        Json.fields("id", "expand", "label", "Expand", "action", "expand", "icon", "mdi:fullscreen"),
                        Json.fields("id", "dismiss", "label", "Dismiss", "action", "dismiss"))), f.settings, true);
        check(passivePhoto.localPhotoControlsOnly(), "passive phone photo has local controls only");
        check(passivePhoto.holdable(), "passive phone photo is holdable");

        CardSpec replyPhoto = new CardSpec(Json.fields(
                "id", "p_reply", "title", "Photo", "image", Json.fields("photo", "phone_img2"),
                "buttons", List.of(
                        Json.fields("id", "yes", "label", "Yes", "action", "event"),
                        Json.fields("id", "expand", "label", "Expand", "action", "expand", "icon", "mdi:fullscreen"))), f.settings, true);
        check(!replyPhoto.localPhotoControlsOnly(), "reply phone photo has event button");
        check(!replyPhoto.holdable(), "reply phone photo is not holdable");

        CardSpec nonPhonePhoto = new CardSpec(Json.fields(
                "id", "ha_photo", "title", "Door", "image", Json.fields("key", "snap1"),
                "buttons", List.of(
                        Json.fields("id", "expand", "label", "Expand", "action", "expand"),
                        Json.fields("id", "dismiss", "label", "Dismiss", "action", "dismiss"))), f.settings, false);
        check(!nonPhonePhoto.localPhotoControlsOnly(), "non-phone photo is not localPhotoControlsOnly");
        check(!nonPhonePhoto.holdable(), "non-phone photo with buttons is not holdable");

        CardSpec phoneCam = new CardSpec(Json.fields(
                "id", "p_cam", "title", "Porch", "video", Json.fields("url", "rtsp://nvr.invalid/cam"),
                "buttons", List.of(
                        Json.fields("id", "expand", "label", "Expand", "action", "expand"),
                        Json.fields("id", "dismiss", "label", "Dismiss", "action", "dismiss"))), f.settings, true);
        check(!phoneCam.localPhotoControlsOnly() && !phoneCam.holdable(), "phone camera is not holdable");

        // ---- Entitlements.enforceCard(): event-only count on phoneReply, full count on non-phone ----
        Entitlements freeCurrent = Entitlements.memory(false, FreePolicy.CURRENT);
        CardSpec phoneTwoRepliesPlusExpand = new CardSpec(Json.fields(
                "id", "p_free2", "image", Json.fields("photo", "phone_img3"),
                "buttons", List.of(
                        Json.fields("id", "a", "label", "A", "action", "event"),
                        Json.fields("id", "b", "label", "B", "action", "event"),
                        Json.fields("id", "expand", "label", "Expand", "action", "expand", "icon", "mdi:fullscreen"))), f.settings, true);
        freeCurrent.enforceCard(phoneTwoRepliesPlusExpand);
        CardSpec phoneThreeRepliesPlusExpand = new CardSpec(Json.fields(
                "id", "p_free3", "image", Json.fields("photo", "phone_img4"),
                "buttons", List.of(
                        Json.fields("id", "a", "label", "A", "action", "event"),
                        Json.fields("id", "b", "label", "B", "action", "event"),
                        Json.fields("id", "c", "label", "C", "action", "event"),
                        Json.fields("id", "expand", "label", "Expand", "action", "expand", "icon", "mdi:fullscreen"))), f.settings, true);
        String needTwo = "Herald Pro required for more than two buttons (" + Entitlements.PRO_BASE_URL + ")";
        failure(() -> freeCurrent.enforceCard(phoneThreeRepliesPlusExpand), 402, needTwo);
        CardSpec nonPhoneThreeBtns = new CardSpec(Json.fields(
                "id", "ha_3", "title", "HA",
                "buttons", List.of(
                        Json.fields("id", "a", "label", "A", "action", "event"),
                        Json.fields("id", "expand", "label", "Expand", "action", "expand"),
                        Json.fields("id", "dismiss", "label", "Dismiss", "action", "dismiss"))), f.settings, false);
        failure(() -> freeCurrent.enforceCard(nonPhoneThreeBtns), 402, needTwo);

        // ---- Initially fullscreen card under Cinema safe placement: stays safe, expands on 1st press, minimizes back to safe ----
        String admin = f.issue("admin");
        ok(f.settingsRequest("PUT", "/v1/viewing", admin, Json.fields("revision", 0, "selection", "cinema")));
        CardSpec fullCard = buttonCard(f, "cin_full", "expand", "placement", "fullscreen", "duration", 10);
        CardBoard.Entry fullEntry = f.cards.showing().get(0);
        check(fullEntry.expanded && !fullEntry.userExpanded, "fullscreen placement starts expanded=true, userExpanded=false");
        check(f.cards.needsSafePlacement(fullEntry), "initially fullscreen card stays safely placed in Cinema");
        long initialDeadline = fullEntry.deadline;
        f.now += 1000;
        // VERY FIRST Expand press toggles against effective displayed state (compact) -> expands fullscreen!
        f.cards.press(fullCard, 0);
        check(fullEntry.expanded && fullEntry.userExpanded, "first Expand press sets userExpanded=true");
        check(!f.cards.needsSafePlacement(fullEntry), "deliberate Expand clears safe placement");
        eq(Math.max(initialDeadline, f.now + 60000), fullEntry.deadline, "first Expand press extends timer to >= 60s");
        long expandedDeadline = fullEntry.deadline;
        // Second press (Minimize) restores safe placement cleanly.
        f.now += 1000;
        f.cards.press(fullCard, 0);
        check(!fullEntry.expanded && !fullEntry.userExpanded, "Minimize clears expanded and userExpanded");
        check(f.cards.needsSafePlacement(fullEntry), "Minimize restores safe placement in Cinema");
        eq(expandedDeadline, fullEntry.deadline, "Minimize preserves timer");
        // Third press re-expands cleanly.
        f.cards.press(fullCard, 0);
        check(fullEntry.expanded && fullEntry.userExpanded && !f.cards.needsSafePlacement(fullEntry), "re-expand clears safe placement");
        f.cards.delete("cin_full");

        // ---- Same-mode preset edit does NOT clear userExpanded; active viewing-mode transitions DO; DND-only tick does NOT ----
        // Test in Cinema: deliberate Expand survives same-mode allow_audio edit.
        f.cards.post(replyPhoto);
        CardBoard.Entry cinPhoto = f.cards.showing().get(0);
        check(f.cards.needsSafePlacement(cinPhoto), "compact reply photo safely placed in Cinema");
        f.cards.press(replyPhoto, 1); // Expand
        check(cinPhoto.expanded && cinPhoto.userExpanded && !f.cards.needsSafePlacement(cinPhoto), "photo deliberately expanded in Cinema");
        @SuppressWarnings("unchecked")
        List<Map<String,Object>> presets = (List<Map<String,Object>>) ok(f.settingsRequest("GET", "/v1/viewing", admin, null)).get("presets");
        for (Map<String,Object> p : presets) if ("cinema".equals(p.get("id"))) p.put("allow_audio", "all");
        ok(f.settingsRequest("PUT", "/v1/viewing", admin, Json.fields("revision", 1, "selection", "cinema", "presets", presets)));
        f.cards.tick();
        check(cinPhoto.expanded && cinPhoto.userExpanded && !f.cards.needsSafePlacement(cinPhoto),
                "same-mode preset edit preserves userExpanded");
        // Scoped Back-to-minimize in Cinema restores safe placement.
        f.cards.back(replyPhoto, 5000);
        check(!cinPhoto.expanded && !cinPhoto.userExpanded && f.cards.needsSafePlacement(cinPhoto),
                "Back-to-minimize restores safe placement in Cinema");
        f.cards.back(replyPhoto, 5200);
        eq("showing", f.cards.detail("p_reply", true).get("state"), "Back within 300ms debounced in Cinema");
        f.cards.back(replyPhoto, 5300);
        Map<String,Object> replyEnded = f.cards.detail("p_reply", true);
        eq("ended", replyEnded.get("state"), "second Back dismisses in Cinema");
        eq("dismissed", replyEnded.get("reason"), "second Back reason in Cinema");

        // Normal mode: DND-only tick must NOT clear userExpanded; Normal -> Cinema and Normal -> Night MUST clear it.
        ok(f.settingsRequest("PUT", "/v1/viewing", admin, Json.fields("revision", 2, "selection", "normal")));
        f.cards.post(passivePhoto);
        CardBoard.Entry normPhoto = f.cards.showing().get(0);
        f.cards.press(passivePhoto, 0); // Expand in Normal
        check(normPhoto.expanded && normPhoto.userExpanded && !f.cards.needsSafePlacement(normPhoto), "expanded in Normal");
        // Wave 1 landmine guard: DND-only toggle in Normal must NOT clear userExpanded.
        ok(f.settingsRequest("PUT", "/v1/settings", admin, Json.fields("display", Json.fields("dnd", true))));
        f.cards.tick();
        check(normPhoto.expanded && normPhoto.userExpanded, "DND-only tick never clears userExpanded");
        ok(f.settingsRequest("PUT", "/v1/settings", admin, Json.fields("display", Json.fields("dnd", false))));
        f.cards.tick();
        check(normPhoto.expanded && normPhoto.userExpanded, "DND clear tick never clears userExpanded");
        // Normal -> Cinema clears userExpanded and expanded so Cinema safe zones apply immediately.
        ok(f.settingsRequest("PUT", "/v1/viewing", admin, Json.fields("revision", 3, "selection", "cinema")));
        f.cards.tick();
        check(!normPhoto.userExpanded && !normPhoto.expanded && f.cards.needsSafePlacement(normPhoto),
                "Normal -> Cinema clears userExpanded and activates safe placement");
        // Normal -> Night clears userExpanded and expanded so Night safe zones apply immediately.
        ok(f.settingsRequest("PUT", "/v1/viewing", admin, Json.fields("revision", 4, "selection", "normal")));
        f.cards.tick();
        f.cards.press(passivePhoto, 0); // Expand in Normal again
        check(normPhoto.expanded && normPhoto.userExpanded, "re-expanded in Normal");
        ok(f.settingsRequest("PUT", "/v1/viewing", admin, Json.fields("revision", 5, "selection", "night")));
        f.cards.tick();
        check(!normPhoto.userExpanded && !normPhoto.expanded && f.cards.needsSafePlacement(normPhoto),
                "Normal -> Night clears userExpanded and activates safe placement");
        f.cards.delete("p_passive");

        // Non-phone photo card with Expand still dismisses on first Back (scoped Back-to-minimize is phoneReply-only).
        ok(f.settingsRequest("PUT", "/v1/viewing", admin, Json.fields("revision", 6, "selection", "normal")));
        f.cards.post(nonPhonePhoto);
        CardBoard.Entry haEntry = f.cards.showing().get(0);
        f.cards.press(nonPhonePhoto, 0);
        check(haEntry.expanded && haEntry.userExpanded, "non-phone photo expanded");
        f.cards.back(nonPhonePhoto, 8000);
        state(f, "ha_photo", "ended", "dismissed");

        // Entry(Entry) copy preserves both userExpanded and audioHoldUntil.
        CardBoard.Entry src = new CardBoard.Entry(passivePhoto, 1000L, 1L, 0);
        src.expanded = true;
        src.userExpanded = true;
        src.audioHoldUntil = 25000L;
        CardBoard.Entry copy = new CardBoard.Entry(src);
        check(copy.expanded && copy.userExpanded && copy.audioHoldUntil == 25000L,
                "Entry copy constructor preserves expanded, userExpanded, and audioHoldUntil");

        pass("photoExpandParityTests: Contract E localPhotoControlsOnly, Free enforceCard, userExpanded safe-area override, mode transitions, scoped Back-to-minimize");
    }

    static void deleteTree(File f) {
        File[] children = f.listFiles();
        if (children != null) for (File c : children) deleteTree(c);
        f.delete();
    }

    static ByteArrayInputStream stream(String s) {
        return new ByteArrayInputStream(bytes(s));
    }

    static byte[] bytes(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    static byte[] concat(byte[] a, byte[] b) {
        byte[] all = Arrays.copyOf(a, a.length + b.length);
        System.arraycopy(b, 0, all, a.length, b.length);
        return all;
    }

    static void check(boolean ok, String what) {
        if (!ok) throw new AssertionError(what);
    }

    static void eq(Object want, Object got, String what) {
        if (want == null ? got != null : !want.equals(got)) {
            throw new AssertionError(what + ": want [" + want + "] got [" + got + "]");
        }
    }

    static void pass(String name) {
        System.out.println("PASS " + name);
    }
}
