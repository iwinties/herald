package co.tbrkr.herald;

import java.io.IOException;
import java.security.MessageDigest;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.IntSupplier;
import java.util.function.LongSupplier;
import java.util.function.Predicate;

/** Per-TV viewing state. Configuration is durable. Publishers, samples and timers never share a clock with schedules. */
final class ViewingPolicy {
    static final String FILE = "viewing-v1.json";
    static final List<String> MODES = Arrays.asList("normal", "auto", "cinema", "gaming", "guest", "night");
    static final List<String> ALLOW_AUDIO = Arrays.asList("none", "urgent", "all");
    private static final String CLOCK = "(?:[01][0-9]|2[0-3]):[0-5][0-9]";
    private final FreePolicy.Store store;
    private final Entitlements access;
    private final Predicate<String> category;
    private final LongSupplier elapsed;
    private final IntSupplier minute;
    private final EventLog events;
    private String selection = "normal", publisher = "", effective = "normal", source = "default";
    private String nativePlayback, nativeApp, candidate, epoch;
    private int revision, seq;
    private long changedAt, receivedAt, expires;
    private boolean paid, repair;
    private byte[] lastSample;
    private Map<String,Object> sample;
    private List<Map<String,Object>> profiles = defaults(), rules = new ArrayList<>();

    ViewingPolicy(FreePolicy.Store store, Entitlements access, Predicate<String> category,
                  LongSupplier elapsed, IntSupplier minute, EventLog events) {
        this.store = store;
        this.access = access;
        this.category = category;
        this.elapsed = elapsed;
        this.minute = minute;
        this.events = events;
        paid = access.isPro();
        rotate();
        try {
            String raw = store == null ? null : store.read();
            if (raw != null) {
                Map<String,Object> doc = Json.parse(raw);
                closed(doc, "selection revision presets rules publisher");
                int version = number(doc, "revision", 0, Integer.MAX_VALUE);
                String chosen = mode(doc.get("selection"));
                String owner = (String)doc.get("publisher");
                if (owner == null || !owner.matches("([a-f0-9]{16})?")) throw bad();
                List<Map<String,Object>> parsed = presets(doc.get("presets"), false);
                rules = rules(doc.get("rules"));
                revision = version;
                profiles = parsed;
                publisher = owner;
                selection = chosen;
            }
        } catch (RuntimeException | IOException broken) {
            // A damaged preference must not silently unlock a Guest TV. A local Normal reset is Free.
            selection = "guest";
            repair = true;
        }
        refresh();
    }

    static int wallMinute() { return LocalTime.now().toSecondOfDay() / 60; }
    long elapsed() { return elapsed.getAsLong(); }
    private static Api.Failure bad() { return CardSpec.bad("viewing"); }
    private static Api.Failure conflict() { return new Api.Failure(409, "revision conflict"); }
    private static Api.Failure stale() { return new Api.Failure(409, "stale context"); }
    private static Api.Failure denied() { return new Api.Failure(403, "access denied"); }

    static String defaultAllowAudio(String id) {
        return "guest".equals(id) ? "none" : "urgent";
    }

    static Map<String,Object> defaultZone() { return Json.fields("x", 0, "y", 0, "w", 30, "h", 20); }

    static Map<String,Object> defaultPreset(String id) {
        boolean cinema = id.equals("cinema"), gaming = id.equals("gaming");
        List<Object> zones = new ArrayList<>();
        if (gaming) zones.add(defaultZone());
        return Json.fields("id", id, "safe_bottom", cinema ? 18 : 0, "zones", zones,
                "private_categories", new ArrayList<>(), "stack", cinema || gaming,
                "allow_audio", defaultAllowAudio(id));
    }

    private static List<Map<String,Object>> defaults() {
        List<Map<String,Object>> list = new ArrayList<>();
        for (String id : MODES.subList(2, 6)) {
            list.add(defaultPreset(id));
        }
        return list;
    }

    private static List<Map<String,Object>> persistPresets(List<Map<String,Object>> list) {
        List<Map<String,Object>> out = new ArrayList<>(list.size());
        for (Map<String,Object> p : list) {
            Map<String,Object> copy = new LinkedHashMap<>(p);
            String id = (String) copy.get("id");
            if (defaultAllowAudio(id).equals(copy.get("allow_audio"))) copy.remove("allow_audio");
            out.add(copy);
        }
        return out;
    }

    static void closed(Map<String,Object> doc, String names) {
        if (!Arrays.asList(names.split(" ")).containsAll(doc.keySet())) throw bad();
    }
    static int number(Map<String,Object> doc, String field, int min, int max) {
        Object value = doc.get(field);
        if (!(value instanceof Number)) throw bad();
        double n = ((Number)value).doubleValue();
        if (n < min || n > max || n != (int)n) throw bad();
        return (int)n;
    }
    private static String mode(Object value) {
        if (!MODES.contains(value)) throw bad();
        return (String)value;
    }
    private static List<?> list(Object value, int max) {
        if (!(value instanceof List<?>) || ((List<?>)value).size() > max) throw bad();
        return (List<?>)value;
    }
    private static String play(Object value) {
        if (!("playing".equals(value) || "paused".equals(value) || "stopped".equals(value))) throw bad();
        return (String)value;
    }
    private static String key(Object value) {
        if (!CardSpec.key(value)) throw bad();
        return (String)value;
    }
    private List<Map<String,Object>> presets(Object value, boolean verify) {
        List<Map<String,Object>> result = new ArrayList<>();
        Set<String> ids = new HashSet<>();
        for (Object item : list(value, 4)) {
            Map<String,Object> p = CardSpec.object(item, "viewing");
            closed(p, "id safe_bottom zones private_categories stack panel_id allow_audio");
            String id = mode(p.get("id"));
            if (MODES.indexOf(id) < 2 || !ids.add(id) || !(p.get("stack") instanceof Boolean)) throw bad();
            String allowAudio;
            if (p.containsKey("allow_audio")) {
                Object raw = p.get("allow_audio");
                if (!(raw instanceof String) || !ALLOW_AUDIO.contains(raw)) throw bad();
                allowAudio = (String) raw;
                if ("guest".equals(id) && !"none".equals(allowAudio)) throw bad();
            } else {
                allowAudio = defaultAllowAudio(id);
            }
            List<Map<String,Object>> zones = new ArrayList<>();
            for (Object o : list(p.get("zones"), 3)) {
                Map<String,Object> zone = CardSpec.object(o, "viewing");
                closed(zone, "x y w h");
                int x = number(zone, "x", 0, 99), y = number(zone, "y", 0, 99);
                zones.add(Json.fields("x", x, "y", y, "w", number(zone, "w", 1, 100 - x),
                        "h", number(zone, "h", 1, 100 - y)));
            }
            List<String> cats = new ArrayList<>();
            for (Object c : list(p.get("private_categories"), 32)) {
                String name = key(c);
                if (!name.matches("[a-z0-9_]{1,32}") || cats.contains(name) || verify && !category.test(name)) throw bad();
                cats.add(name);
            }
            Map<String,Object> out = Json.fields("id", id, "safe_bottom", number(p, "safe_bottom", 0, 40),
                    "zones", zones, "private_categories", cats, "stack", p.get("stack"),
                    "allow_audio", allowAudio);
            if (p.containsKey("panel_id")) out.put("panel_id", key(p.get("panel_id")));
            result.add(out);
        }
        if (ids.size() != 4) throw bad();
        return result;
    }

    private static List<Map<String,Object>> rules(Object value) {
        List<Map<String,Object>> result = new ArrayList<>();
        for (Object item : list(value, 12)) {
            Map<String,Object> rule = CardSpec.object(item, "viewing");
            closed(rule, "mode kind value");
            String mode = mode(rule.get("mode"));
            if ("guest".equals(mode) || "auto".equals(mode) || !(rule.get("kind") instanceof String)
                    || !(rule.get("value") instanceof String)) throw bad();
            String kind = (String)rule.get("kind"), arg = (String)rule.get("value");
            switch (kind) {
                case "app": if (!arg.matches("[A-Za-z0-9_][A-Za-z0-9_.-]{0,127}")) throw bad(); break;
                case "playback": play(arg); break;
                case "source": case "presence": key(arg); break;
                case "time":
                    if (!arg.matches(CLOCK + "-" + CLOCK) || arg.substring(0, 5).equals(arg.substring(6))) throw bad();
                    break;
                default: throw bad();
            }
            result.add(Json.fields("mode", mode, "kind", kind, "value", arg));
        }
        return result;
    }

    private void commit(int version, String selected, List<Map<String,Object>> presets,
                        List<Map<String,Object>> ordered, String owner) {
        if (version != revision) throw conflict();
        if (!repair && selection.equals(selected) && profiles.equals(presets) && rules.equals(ordered) && publisher.equals(owner)) return;
        if (revision == Integer.MAX_VALUE) throw conflict();
        if (store != null) {
            try {
                store.commit(Json.stringify(Json.fields("revision", version + 1, "selection", selected,
                        "presets", persistPresets(presets), "rules", ordered, "publisher", owner)));
            } catch (IOException | RuntimeException failed) { throw new Api.Failure(500, "store failed"); }
        }
        if (!owner.equals(publisher)) rotate();
        selection = selected;
        profiles = presets;
        rules = ordered;
        publisher = owner;
        revision++;
        repair = false;
        candidate = null;
        refresh();
    }

    synchronized void put(Map<String,Object> doc) {
        closed(doc, "selection revision presets rules");
        int version = number(doc, "revision", 0, Integer.MAX_VALUE);
        String selected = mode(doc.get("selection"));
        List<Map<String,Object>> presets = doc.containsKey("presets") ? presets(doc.get("presets"), true) : profiles;
        List<Map<String,Object>> ordered = doc.containsKey("rules") ? rules(doc.get("rules")) : rules;
        if (!"normal".equals(selected) || !profiles.equals(presets) || !rules.equals(ordered))
            access.requirePro("viewing profiles");
        commit(version, selected, presets, ordered, publisher);
    }

    synchronized void publisher(Map<String,Object> doc, String self, Predicate<String> authorized) {
        closed(doc, "revision id");
        int version = number(doc, "revision", 0, Integer.MAX_VALUE);
        String id = key(doc.get("id"));
        String target = "self".equals(id) ? self : "none".equals(id) ? "" : id;
        if (!target.matches("([a-f0-9]{16})?")) throw bad();
        if (!target.isEmpty()) access.requirePro("viewing profiles");
        if (!target.isEmpty() && !authorized.test(target)) throw new Api.Failure(404, "unknown publisher");
        commit(version, selection, profiles, rules, target);
    }

    synchronized void checkPublisher(Predicate<String> authorized) {
        if (!publisher.isEmpty() && !authorized.test(publisher)) {
            // Revocation must invalidate the live sample even if the disk has failed.
            try { commit(revision, selection, profiles, rules, ""); }
            catch (Api.Failure failed) { publisher = ""; rotate(); refresh(); }
        }
    }

    private void rotate() {
        epoch = UUID.randomUUID().toString().replace("-", "");
        sample = null;
        lastSample = null;
        seq = 0;
        expires = 0;
    }
    private static byte[] digest(Map<String,Object> snapshot) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(Json.stringify(snapshot).getBytes(java.nio.charset.StandardCharsets.UTF_8));
        } catch (java.security.NoSuchAlgorithmException impossible) { throw new AssertionError(impossible); }
    }

    synchronized void context(String owner, Map<String,Object> doc, boolean disconnect) {
        Map<String,Object> next;
        int serial, ttl;
        try {
            closed(doc, disconnect ? "epoch" : "epoch seq ttl_s playback source presence");
            if (!(doc.get("epoch") instanceof String) || !((String)doc.get("epoch")).matches("[0-9a-f]{32}")) throw bad();
            serial = disconnect ? 0 : number(doc, "seq", 1, Integer.MAX_VALUE);
            ttl = disconnect ? 0 : number(doc, "ttl_s", 1, 300);
            next = Json.fields("ttl_s", ttl);
            for (String field : Arrays.asList("playback", "source", "presence"))
                if (doc.containsKey(field)) next.put(field, field.equals("playback") ? play(doc.get(field)) : key(doc.get(field)));
            if (!disconnect && next.size() < 2) throw bad();
        } catch (Api.Failure malformed) { throw CardSpec.bad("context"); }
        if (publisher.isEmpty() || !publisher.equals(owner)) throw denied();
        if (!disconnect) access.requirePro("viewing profiles");
        refresh();
        if (!epoch.equals(doc.get("epoch"))) throw stale();
        if (disconnect) { rotate(); refresh(); return; }
        byte[] stamp = digest(next);
        if (serial == seq && Arrays.equals(lastSample, stamp)) return; // retry, never renew
        if (serial <= seq) throw stale();
        if (serial == Integer.MAX_VALUE) { rotate(); refresh(); return; }
        receivedAt = elapsed();
        expires = receivedAt + 1000L * ttl;
        lastSample = stamp;
        seq = serial;
        sample = next;
        refresh();
    }

    synchronized void nativeState(String app, String playback) {
        nativeApp = app;
        nativePlayback = playback == null ? null : play(playback);
        refresh();
    }
    private String player() {
        return sample != null && sample.containsKey("playback") ? (String)sample.get("playback") : nativePlayback;
    }
    private boolean matches(Map<String,Object> rule) {
        String value = (String)rule.get("value");
        switch ((String)rule.get("kind")) {
            case "app": return value.equals(nativeApp);
            case "playback": return value.equals(player());
            case "time":
                int start = LocalTime.parse(value.substring(0, 5)).toSecondOfDay() / 60;
                int end = LocalTime.parse(value.substring(6)).toSecondOfDay() / 60;
                int current = minute.getAsInt();
                return start < end ? current >= start && current < end : current >= start || current < end;
            default: return sample != null && value.equals(sample.get(rule.get("kind")));
        }
    }

    private void refresh() {
        long now = elapsed();
        if (sample != null && (now < receivedAt || now >= expires)) sample = null;
        boolean current = access.isPro();
        if (paid != current) { paid = current; rotate(); candidate = null; }
        String winner = selection;
        String origin = "manual";
        if ("guest".equals(selection)) origin = "guest";
        else if (!paid) { winner = "normal"; origin = "default"; }
        else if ("auto".equals(selection)) {
            winner = "normal";
            origin = "default";
            for (Map<String,Object> rule : rules) if (matches(rule)) {
                winner = (String)rule.get("mode");
                origin = "rule";
                break;
            }
            if (!winner.equals(effective) && !"guest".equals(effective)) {
                if (!winner.equals(candidate) || now < changedAt) { changedAt = now; candidate = winner; }
                if (now - changedAt < 2000) return;
            }
        }
        candidate = null;
        source = origin;
        if (!effective.equals(winner)) {
            effective = winner;
            if (events != null) events.add("viewing.changed", Json.fields("mode", effective, "revision", revision));
        }
    }

    synchronized boolean linked(String id) { return !publisher.isEmpty() && publisher.equals(id); }
    synchronized boolean guest() { return "guest".equals(selection); }
    synchronized boolean paid() { return access.isPro(); }
    synchronized String selection() { return selection; }
    synchronized String mode() { refresh(); return effective; }
    synchronized String playback() { refresh(); return player(); }
    synchronized Map<String,Object> preset(String id) {
        for (Map<String,Object> p : profiles) if (id.equals(p.get("id"))) return p;
        return null;
    }
    synchronized String allowAudio(String id) {
        if ("guest".equals(id)) return "none";
        Map<String,Object> p = preset(id);
        if (p == null) return "all";
        Object value = p.get("allow_audio");
        return value instanceof String ? (String) value : defaultAllowAudio(id);
    }
    synchronized boolean privateCategory(String id) {
        return ((List<?>)preset("guest").get("private_categories")).contains(id);
    }
    synchronized Map<String,Object> state(String owner) {
        refresh();
        return Json.fields("ok", true, "revision", revision, "selection", selection,
                "presets", profiles, "rules", rules, "mode", effective, "mode_source", source,
                "publisher", publisher.isEmpty() ? "none" : publisher.equals(owner) ? "self" : "other",
                "context_epoch", epoch, "last_seq", seq, "context_active", sample != null,
                "playback", player() == null ? "unknown" : player(),
                "playback_source", sample != null && sample.containsKey("playback") ? "supplied" :
                        nativePlayback == null ? "unavailable" : "native", "repair_required", repair);
    }
}
