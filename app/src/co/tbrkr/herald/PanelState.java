package co.tbrkr.herald;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;

/** One durable HA panel in the chip file, one short-lived selector per TV.
 * All transitions hold the card board lock. No network wait holds a UI or storage lock. */
final class PanelState {
    private final CardBoard board;
    private final ChipBoard chips;
    private final Auth auth;
    private final Settings settings;
    private final EventLog events;
    private final Entitlements access;
    private String pending = "", requested = "", requester = "", outcome = "idle";
    private long deadline;
    private boolean choosing, dirty;

    PanelState(CardBoard board, ChipBoard chips, Auth auth, Settings settings, EventLog events, Entitlements access) {
        this.board = board;
        this.chips = chips;
        this.auth = auth;
        this.settings = settings;
        this.events = events;
        this.access = access;
        try { settings.panel(display(doc().get("display"))); }
        catch (RuntimeException badStorage) { settings.panel(Collections.emptyMap()); }
    }
    static Api.Failure denied() { return new Api.Failure(403, "access denied"); }
    static Api.Failure conflict() { return new Api.Failure(409, "panel conflict"); }
    private static Api.Failure bad() { return CardSpec.bad("panel"); }
    private static void closed(Map<String,Object> row, String keys) {
        if (!Arrays.asList(keys.split(" ")).containsAll(row.keySet())) throw bad();
    }
    private static int number(Map<String,Object> row, String key, int min) {
        Object v = row.get(key);
        if (!(v instanceof Number) || ((Number)v).doubleValue() != ((Number)v).intValue()
                || ((Number)v).intValue() < min) throw bad();
        return ((Number)v).intValue();
    }
    private static String key(Object id) {
        if (!CardSpec.key(id)) throw bad();
        return (String)id;
    }
    static String name(Object raw) {
        if (!(raw instanceof String)) throw bad();
        String text = (String)raw;
        if (!text.trim().equals(text) || text.isEmpty() || text.length() > 40 || text.contains("://")
                || text.matches("(?i).*\\b(www\\.|HRLD1\\.|bearer\\s).*")
                || text.codePoints().anyMatch(c -> Character.isISOControl(c) || c == 0x2028 || c == 0x2029
                || c == '<' || c == '>' || Character.getType(c) == Character.SURROGATE)) throw bad();
        return text;
    }
    static Map<String,Object> empty() {
        return Json.fields("revision", 0, "generation", 0, "owner", "", "active", "", "items", new ArrayList<>(),
                "ids", new ArrayList<>(), "display", Json.fields(), "digest", "");
    }
    static boolean scoped(String id) { return id != null && id.matches("qp_[0-9]+_.+"); }
    static boolean owns(Map<String,Object> meta, String id) { return ((List<?>)meta.get("ids")).contains(id); }
    private static List<Map<String,Object>> catalog(Object raw, String active) {
        if (!(raw instanceof List) || ((List<?>)raw).isEmpty()) throw bad();
        if (((List<?>)raw).size() > 8) throw conflict();
        List<Map<String,Object>> items = new ArrayList<>();
        Set<String> ids = new HashSet<>();
        for (Object item : (List<?>)raw) {
            Map<String,Object> row = CardSpec.object(item, "panel");
            closed(row, "id name");
            String id = key(row.get("id"));
            if (!ids.add(id)) throw conflict();
            items.add(Json.fields("id", id, "name", name(row.get("name"))));
        }
        if (!ids.contains(active)) throw new Api.Failure(404, "unknown panel");
        return items;
    }
    static Map<String,Object> restore(Object raw, Map<String,ChipSpec> live) {
        Map<String,Object> p = CardSpec.object(raw, "panel");
        closed(p, "active revision generation owner ids items display digest");
        number(p, "revision", 0);
        int generation = number(p, "generation", 0);
        if (!(p.get("owner") instanceof String) || !((String)p.get("owner")).matches("([a-f0-9]{16})?")
                || !(p.get("digest") instanceof String) || !(p.get("ids") instanceof List)
                || !(p.get("display") instanceof Map) || !(p.get("items") instanceof List)) throw bad();
        if ("".equals(p.get("owner"))) {
            if (!"".equals(p.get("active")) || !((List<?>)p.get("items")).isEmpty() || !((List<?>)p.get("ids")).isEmpty()
                    || !((Map<?,?>)p.get("display")).isEmpty()) throw bad();
        } else p.put("items", catalog(p.get("items"), key(p.get("active"))));
        for (Object id : (List<?>)p.get("ids")) {
            ChipSpec c = live.get(key(id));
            if (c == null || !p.get("owner").equals(c.quickOwner) || !c.id.startsWith("qp_" + generation + "_")) throw bad();
        }
        return p;
    }

    static void validateRow(Map<String,Object> r, String id, int generation) {
        closed(r, "id text icon color position visibility kind source variant icon_animation badge tile_size on_color lit sublabel "
                + "indicator order look style state meter button picture graph");
        if (!id.startsWith("qp_" + generation + "_") || !scoped(id)
                || r.containsKey("id") && !id.equals(r.get("id"))
                || !"quick_controls".equals(r.get("source")) || !"on_demand".equals(r.get("visibility"))
                || !Arrays.asList("control", "status").contains(r.get("kind")) || !(r.get("position") instanceof String)) throw bad();
        if (r.containsKey("button")) closed(CardSpec.object(r.get("button"), "panel"),
                "id label keep step step_hint alt alt_hint confirm confirm_label");
        if (r.containsKey("button") && (!"control".equals(r.get("kind")) ||
                !Boolean.TRUE.equals(CardSpec.object(r.get("button"), "panel").get("keep")))) throw bad();
    }
    private Map<String,Object> display(Object raw) {
        Map<String,Object> patch = CardSpec.object(raw, "panel");
        closed(patch, "chip_layouts chip_docks chip_dock_titles chip_dock_clocks chip_dock_colors chip_dock_opacities "
                + "chip_dock_transitions chip_grid_rows hud_idle_timeout chip_max_visible");
        String position = null;
        for (String k : patch.keySet()) {
            if (k.equals("hud_idle_timeout") || k.equals("chip_max_visible")) { number(patch, k, 0); continue; }
            Map<String,Object> map = CardSpec.object(patch.get(k), "panel");
            for (String pos : map.keySet()) {
                if (position != null && !position.equals(pos)) throw bad();
                position = pos;
                if (k.equals("chip_dock_titles") && map.get(pos) != null) name(map.get(pos));
            }
        }
        try { return settings.validatePanel(patch); }
        catch (Settings.Invalid invalid) { throw bad(); }
    }
    private static Object sorted(Object value) {
        if (value instanceof Map) {
            Map<String,Object> result = new TreeMap<>();
            CardSpec.object(value, "panel").forEach((k,v) -> result.put(k, sorted(v)));
            return result;
        }
        if (value instanceof List) {
            List<Object> result = new ArrayList<>();
            for (Object v : (List<?>)value) result.add(sorted(v));
            return result;
        }
        return value;
    }
    private static String digest(Object value) {
        try {
            byte[] stamp = MessageDigest.getInstance("SHA-256").digest(Json.stringify(sorted(value)).getBytes(StandardCharsets.UTF_8));
            return java.util.Base64.getEncoder().encodeToString(stamp);
        } catch (java.security.NoSuchAlgorithmException impossible) { throw new AssertionError(impossible); }
    }
    private Map<String,Object> doc() { return chips.panel(); }
    private int revision() { return number(doc(), "revision", 0); }
    private int generation() { return number(doc(), "generation", 0); }
    private String owner() { return (String)doc().get("owner"); }
    private String active() { return (String)doc().get("active"); }
    @SuppressWarnings("unchecked")
    private List<Map<String,Object>> items() { return (List<Map<String,Object>>)doc().get("items"); }
    private String label(String id) {
        for (Map<String,Object> item : items()) if (id.equals(item.get("id"))) return (String)item.get("name");
        return null;
    }
    private void check(int rev) { if (revision() != rev) throw new Api.Failure(409, "revision conflict"); }
    private int next() {
        if (revision() == Integer.MAX_VALUE) throw conflict();
        return revision() + 1;
    }
    private void cancel(String reason) {
        outcome = reason;
        pending = requested = requester = "";
        choosing = false;
        dirty = true;
    }
    private void unlink(boolean revoked) {
        Map<String,Object> p = empty();
        p.put("revision", revoked && revision() == Integer.MAX_VALUE ? revision() : next());
        p.put("generation", generation());
        chips.commitPanel(p, Collections.emptyList(), revoked);
        settings.panel(Collections.emptyMap());
        cancel("idle");
    }
    boolean reconcile() {
        if (!owner().isEmpty() && !auth.mayPublish(owner())) unlink(true);
        if (!pending.isEmpty() && (board.guest() || !access.isPro() || !auth.mayPublish(requester)
                || board.viewing().elapsed() >= deadline)) cancel("unavailable");
        if (board.guest() || !access.isPro() || !board.hudOpen()) choosing = false;
        boolean render = dirty;
        dirty = false;
        return render;
    }
    private Map<String,Object> state(String caller) {
        boolean hide = board.guest();
        Map<String,Object> res = Json.fields("ok", true, "revision", revision(), "generation", generation(),
                "active", hide ? "" : active(), "items", hide ? Collections.emptyList() : items(),
                "publisher", owner().isEmpty() ? "none" : caller.equals(owner()) ? "self" : "other",
                "pending", !hide && !pending.isEmpty(), "outcome", hide ? "idle" : outcome);
        if (!hide && !pending.isEmpty()) {
            res.put("requested", requested);
            if (caller.equals(owner()) || caller.equals(requester)) res.put("request_id", pending);
        }
        return res;
    }

    private void select(String id, int rev, String caller) {
        check(rev);
        if (!pending.isEmpty()) throw conflict();
        if (label(id) == null) throw new Api.Failure(404, "unknown panel");
        if (id.equals(active())) { cancel("confirmed"); return; }
        requested = id;
        requester = caller;
        pending = UUID.randomUUID().toString().replace("-", "");
        deadline = board.viewing().elapsed() + 10000;
        outcome = "pending";
        choosing = false;
        dirty = true;
        events.add("panel.requested", Json.fields("id", id, "revision", rev, "request_id", pending), owner());
    }
    private void publish(Map<String,Object> body, String caller) {
        closed(body, "active revision items");
        check(number(body, "revision", 0));
        String id = key(body.get("active"));
        if (!owner().isEmpty() && (!owner().equals(caller) || !id.equals(active()))) throw conflict();
        List<Map<String,Object>> list = catalog(body.get("items"), id);
        if (items().equals(list)) return;
        Map<String,Object> p = new java.util.LinkedHashMap<>(doc());
        p.putAll(Json.fields("items", list, "owner", caller, "active", id, "revision", next(), "digest", ""));
        chips.commitPanel(p, null, false);
        cancel("idle");
    }
    private void activate(Map<String,Object> body) {
        closed(body, "id revision generation request_id display chips");
        int gen = number(body, "generation", 1);
        String stamp = digest(body);
        if (generation() == gen && stamp.equals(doc().get("digest"))) return;
        if (gen <= generation()) throw conflict();
        check(number(body, "revision", 0));
        String id = key(body.get("id"));
        if (label(id) == null) throw new Api.Failure(404, "unknown panel");
        if (pending.isEmpty() ? body.containsKey("request_id")
                : !pending.equals(body.get("request_id")) || !id.equals(requested)) throw conflict();
        Map<String,Object> patch = display(body.get("display"));
        if (!(body.get("chips") instanceof List)) throw bad();
        List<?> list = (List<?>)body.get("chips");
        List<String> ids = new ArrayList<>();
        for (Object row : list) {
            Map<String,Object> r = CardSpec.object(row, "panel");
            String chip = key(r.get("id"));
            validateRow(r, chip, gen);
            ids.add(chip);
        }
        Map<String,Object> p = Json.fields("owner", owner(), "active", id, "revision", next(), "items", items(),
                "generation", gen, "display", patch, "ids", ids, "digest", stamp);
        chips.commitPanel(p, list, false);
        settings.panel(patch);
        cancel("confirmed");
    }
    Map<String,Object> handle(String method, String path, Map<String,Object> body, Auth.Client client) {
        synchronized (board) {
            board.tick();
            if (!auth.active(client) || !client.role.canManage()) throw denied();
            String caller = client.opaqueId();
            if ("GET".equals(method)) return state(caller);
            if ("DELETE".equals(method)) {
                if (!owner().equals(caller)) throw denied();
                closed(body, "revision");
                check(number(body, "revision", 0));
                if (path.endsWith("/select")) cancel("unavailable");
                else unlink(false);
            } else {
                if (board.guest()) throw new Api.Failure(409, "privacy");
                if (!access.isPro()) {
                    number(body, "revision", 0);
                    if (path.endsWith("/select")) { closed(body, "id revision"); key(body.get("id")); }
                    else if (path.endsWith("/active")) {
                        closed(body, "id revision generation request_id display chips");
                        key(body.get("id"));
                        number(body, "generation", 1);
                        display(body.get("display"));
                        if (!(body.get("chips") instanceof List)) throw bad();
                    } else {
                        closed(body, "active revision items");
                        catalog(body.get("items"), key(body.get("active")));
                    }
                    throw new Api.Failure(402, "Herald Pro required for panels");
                }
                if (path.endsWith("/select")) {
                    closed(body, "id revision");
                    select(key(body.get("id")), number(body, "revision", 0), caller);
                } else if (path.endsWith("/active")) {
                    if (!owner().equals(caller)) throw denied();
                    activate(body);
                } else publish(body, caller);
            }
            board.tick();
            return state(caller);
        }
    }

    boolean linked() { return !owner().isEmpty(); }
    void disconnect() { if (linked()) { unlink(false); board.tick(); } }
    boolean visible() { return access.isPro() && !board.guest() && items().size() > 1; }
    boolean rows(List<Map<String,Object>> rows) {
        if (!visible()) return false;
        if (choosing) {
            rows.clear();
            for (Map<String,Object> item : items()) {
                String id = (String)item.get("id");
                rows.add(CardBoard.localRow("@panel." + id + "." + revision(), label(id),
                        active().equals(id) ? "Current panel" : "Choose panel"));
            }
            return true;
        }
        String action = !pending.isEmpty() ? "Waiting for Home Assistant" :
                outcome.equals("unavailable") ? "Unavailable · Try again" :
                outcome.equals("confirmed") ? "Active · Change panel" : "Change panel";
        String prefix = !pending.isEmpty() ? "Waiting" : outcome.equals("unavailable") ? "Unavailable" : "Panel";
        rows.add(CardBoard.localRow("@panels." + revision(), prefix + " · " + label(active()), action));
        return false;
    }
    boolean press(String key) {
        if (!visible() || !pending.isEmpty()) return false;
        if (!choosing && key.equals("@panels." + revision())) {
            choosing = true;
            dirty = true;
            board.tick();
            return true;
        }
        if (choosing) for (Map<String,Object> item : items()) {
            String id = (String)item.get("id");
            if (key.equals("@panel." + id + "." + revision())) {
                select(id, revision(), owner());
                board.tick();
                return true;
            }
        }
        return false;
    }
}
