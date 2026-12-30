package co.tbrkr.herald;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

/** Mutations are validated on a candidate, then persisted and published under one lock. */
final class Settings {
    static final class Invalid extends RuntimeException {
        final String field;
        Invalid(String field) { super("bad settings"); this.field = field; }
    }

    private final Consumer<String> save;
    private final EventLog events;
    private Entitlements entitlements = Entitlements.memory(true);
    private Map<String, Object> groups;
    private Map<String, Category> categories = Category.defaults();
    private Map<String, Look> customLooks = new LinkedHashMap<>();
    private Map<String, String> migratedLookIds = Collections.emptyMap();
    private Map<String, String> lookAliases = Collections.emptyMap();
    private boolean discardedStored;
    private int revision;
    // Persist alongside the Look in one write. Omit from GET, backup and restore documents.
    private Map<String,Object> phoneImport = Collections.emptyMap();

    Settings(String name, String stored, Consumer<String> save, EventLog events) {
        this.save = save;
        this.events = events;
        if (name == null || name.isEmpty()) name = "Herald";
        if (name.codePointCount(0, name.length()) > 40) name = name.substring(0, name.offsetByCodePoints(0, 40));
        groups = Json.fields("device", Json.fields("name", name, "port", 7979),
                "pairing", Json.fields("allowed", true),
                "display", Json.fields("max_visible", 3, "night_start", "22:00", "night_end", "07:00",
                        "clock_visibility", "always", "chip_visibility", "always", "hud_close_visibility", "always", "hud_on_card", "pause", "clock_enabled", false, "clock_format", "system", "clock_placement", "top_right",
                        "clock_font", "sans", "clock_weight", "normal", "clock_size", "small", "clock_stroke", "none", "clock_shadow", "soft", "clock_pill", false, "clock_date", "none", "clock_seconds", false,
                        "status_edge_inset", 16, "clock_color", "#FFFFFF", "tint_color", "#000000", "tint_opacity", 0,
                        "chip_look", "glass", "chip_placement", "top_left", "chip_max_visible", 5, "chip_layout", "row",
                        "chip_layouts", Collections.emptyMap(), "chip_docks", Collections.emptyMap(),
                        "chip_dock_titles", Collections.emptyMap(), "chip_dock_clocks", Collections.emptyMap(),
                        "chip_dock_colors", Collections.emptyMap(), "chip_dock_opacities", Collections.emptyMap(),
                        "chip_dock_transitions", Collections.emptyMap(), "chip_grid_rows", Collections.emptyMap(), "hud_idle_timeout", 0,
                        "dnd", false, "pixel_shift", true, "sticky_cap", 3600, "focus_while_playing", true,
                        "video_decoder", "auto"),
                "audio", Json.fields("volume_tv", 70, "volume_speaker", 50, "speaker_at_night", "urgent", "chime", true),
                "mqtt", Json.fields("enabled", false, "host", "", "port", 1883, "tls", false, "username", "",
                        "password", "", "base_topic", "herald", "discovery", true, "discovery_prefix", "homeassistant", "commands", true),
                "compat", Json.fields("tvoverlay", Json.fields("enabled", false, "port", 5001,
                        "allowed", Collections.emptyList(), "category", "general")),
                "ntfy", Json.fields("enabled", false, "server", "https://ntfy.sh", "token", "", "token_server", "",
                        "catch_up", 120, "topics", Collections.emptyList()),
                "ancs", Json.fields("enabled", false, "mode", "allowlist", "allow_apps", Collections.emptyList(),
                        "blocked_apps", Collections.emptyList(), "app_categories", Collections.emptyMap(),
                        "default_category", "general", "skip_otp", true, "quiet_hours", true, "auto_pause_calls", false),
                "away", Json.fields("server", AwayLink.DEFAULT_SERVER));
        Map<String, Object> doc = Collections.emptyMap();
        boolean unreadable = false;
        if (stored != null) {
            try {
                doc = Json.parse(stored);
            } catch (RuntimeException badJson) {
                unreadable = true;
            }
        }
        Object schema = doc.get("schema");
        discardedStored = stored != null && (unreadable || !(schema instanceof Number && ((Number) schema).doubleValue() == 2));
        if (stored == null || discardedStored) {
            apply(Collections.emptyMap(), true);
        } else {
            apply(doc, true);
            if (doc.containsKey("_phone_import")) {
                Object record = doc.get("_phone_import");
                phoneImport = record instanceof Map ? object(record, "_phone_import") : Json.fields("invalid", true);
                if (phoneImport.isEmpty()) phoneImport = Json.fields("invalid", true);
            }
            revision = integer(doc.get("revision"), "revision", 0, Integer.MAX_VALUE);
        }
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> object(Object value, String path) {
        if (!(value instanceof Map)) throw new Invalid(path);
        return (Map<String, Object>) value;
    }

    static int stickyCap(Object value, String field) {
        int seconds = integer(value, field, 0, 86400);
        if (seconds != 0 && seconds < 60) throw new Invalid(field);
        return seconds;
    }

    static int integer(Object value, String path, int min, int max) {
        if (!(value instanceof Number)) throw new Invalid(path);
        double n = ((Number) value).doubleValue();
        if (n != (int) n || n < min || n > max) throw new Invalid(path);
        return (int) n;
    }

    static String choice(Object value, String path, String choices) {
        if (!Arrays.asList(choices.split(" ")).contains(value)) throw new Invalid(path);
        return (String) value;
    }

    static void rejectUnknown(Map<String, Object> patch, Map<String, ?> known, String path) {
        for (String key : patch.keySet()) {
            if (!known.containsKey(key)) throw new Invalid(path.isEmpty() ? key : path + "." + key);
        }
    }

    synchronized void setEntitlements(Entitlements entitlements) {
        this.entitlements = entitlements == null ? Entitlements.memory(true) : entitlements;
    }

    synchronized void enforceMonitor(MonitorSpec spec) {
        entitlements.enforceMonitor(spec);
    }

    synchronized void enforceCard(CardSpec spec) {
        entitlements.enforceCard(spec);
    }

    boolean discardedStored() { return discardedStored; }

    synchronized Map<String, String> migratedLookIds() { return migratedLookIds; }

    synchronized Map<String, String> lookAliases() { return lookAliases; }

    synchronized String resolveExternalLookId(String id) {
        if (id == null) return null;
        String alias = lookAliases.get(id);
        if (alias != null && customLooks.containsKey(alias)) return alias;
        return id;
    }

    synchronized String migratedLook(String id) {
        if (id == null) return null;
        String mapped = migratedLookIds.get(id);
        if (mapped != null) return mapped;
        String alias = lookAliases.get(id);
        if (alias != null && customLooks.containsKey(alias)) return alias;
        if ("quickbars".equals(id) && !customLooks.containsKey(id)) return "quick-controls";
        return id;
    }

    synchronized void persistMigration() {
        if (migratedLookIds.isEmpty()) return;
        int updated = Math.incrementExact(revision);
        persist(document(updated, groups, categories, customLooks, lookAliases), phoneImport);
        revision = updated;
    }

    synchronized Map<String, Object> mqttPrivate() { return new LinkedHashMap<>(object(groups.get("mqtt"), "mqtt")); }

    synchronized Map<String,Object> ntfyPrivate() { return new LinkedHashMap<>(object(groups.get("ntfy"), "ntfy")); }

    synchronized Map<String, Object> ancs() { return object(groups.get("ancs"), "ancs"); }

    synchronized Map<String, Object> away() { return object(groups.get("away"), "away"); }

    synchronized Map<String, Object> companionSecrets() {
        Object mqttPass = mqttPrivate().get("password");
        Object ntfyTok = ntfyPrivate().get("token");
        return Json.fields(
                "mqtt_password", mqttPass instanceof String ? mqttPass : "",
                "ntfy_token", ntfyTok instanceof String ? ntfyTok : "");
    }

    @SuppressWarnings("unchecked")
    static List<Map<String,Object>> topics(Map<String,Object> group) {
        return (List<Map<String,Object>>)group.get("topics");
    }

    synchronized int revision() { return revision; }

    // Saved chip text can change on activation or expiry without a settings write.
    synchronized long chipVisualRevision() {
        return 2L * revision + (entitlements.isPro() ? 1 : 0);
    }

    synchronized int port() { return (int) object(groups.get("device"), "device").get("port"); }
    synchronized String name() { return (String) object(groups.get("device"), "device").get("name"); }
    synchronized boolean pairingAllowed() { return (boolean) object(groups.get("pairing"), "pairing").get("allowed"); }

    synchronized String categoryId(String id) { return categories.containsKey(id) ? id : "general"; }
    synchronized boolean hasCategory(String id) { return id != null && categories.containsKey(id); }
    synchronized Map<String, Object> display() { return object(groups.get("display"), "display"); }
    // An active panel overlays only these rendering choices. Saving or exporting unrelated TV
    // settings must not copy the transient dock into the user's ordinary display defaults.
    private volatile Map<String,Object> panel = Collections.emptyMap();
    void panel(Map<String,Object> patch) { panel = patch; }
    synchronized Map<String,Object> hudDisplay() {
        Map<String,Object> current = display();
        Map<String,Object> applied = panel;
        if (applied.isEmpty() || !entitlements.isPro()) return current;
        return mergeGroup("display", current, applied, groups, Json.fields(), false, false);
    }
    synchronized Map<String,Object> validatePanel(Map<String,Object> patch) {
        mergeGroup("display", display(), patch, groups, Json.fields(), false, true);
        return Collections.unmodifiableMap(patch);
    }
    synchronized String videoDecoder() { return (String) display().get("video_decoder"); }

    static boolean isProChipLayout(Object value) {
        return "grid".equals(value) || "look".equals(value) || "radial".equals(value) || "paged".equals(value);
    }

    synchronized String chipLayout(String position) {
        Map<String, Object> d = hudDisplay();
        Object raw = d.get("chip_layouts");
        String resolved = (String) d.get("chip_layout");
        if (raw instanceof Map && position != null) {
            Object perPos = ((Map<?, ?>) raw).get(position);
            if (perPos instanceof String) resolved = (String) perPos;
        }
        if (!entitlements.isPro() && isProChipLayout(resolved)) return "row";
        return resolved;
    }

    synchronized String chipDock(String position) {
        Map<String, Object> d = hudDisplay();
        Object raw = d.get("chip_docks");
        if (raw instanceof Map && position != null) {
            Object perPos = ((Map<?, ?>) raw).get(position);
            if (perPos instanceof String) return (String) perPos;
        }
        return "none";
    }

    synchronized String chipDockTitle(String position) {
        Map<String, Object> d = hudDisplay();
        Object raw = d.get("chip_dock_titles");
        if (raw instanceof Map && position != null) {
            Object perPos = ((Map<?, ?>) raw).get(position);
            if (perPos instanceof String && !((String) perPos).isEmpty()) return (String) perPos;
        }
        return null;
    }

    synchronized boolean chipDockClock(String position) {
        Map<String, Object> d = hudDisplay();
        Object raw = d.get("chip_dock_clocks");
        if (raw instanceof Map && position != null) {
            return Boolean.TRUE.equals(((Map<?, ?>) raw).get(position));
        }
        return false;
    }

    synchronized String chipDockColor(String position) {
        Map<String, Object> d = hudDisplay();
        Object raw = d.get("chip_dock_colors");
        if (raw instanceof Map && position != null) {
            Object perPos = ((Map<?, ?>) raw).get(position);
            if (perPos instanceof String) return (String) perPos;
        }
        return null;
    }

    synchronized Integer chipDockOpacity(String position) {
        Map<String, Object> d = hudDisplay();
        Object raw = d.get("chip_dock_opacities");
        if (raw instanceof Map && position != null) {
            Object perPos = ((Map<?, ?>) raw).get(position);
            if (perPos instanceof Number) return ((Number) perPos).intValue();
        }
        return null;
    }

    /** Whether the cards next to each other in a Quick Controls grid have one height, instead of columns that run on by themselves. */
    synchronized boolean chipGridEven(String position) {
        Object rows = hudDisplay().get("chip_grid_rows");
        return rows instanceof Map && "even".equals(((Map<?, ?>) rows).get(position));
    }

    synchronized String chipDockTransition(String position) {
        Map<String, Object> d = hudDisplay();
        Object raw = d.get("chip_dock_transitions");
        if (raw instanceof Map && position != null) {
            Object perPos = ((Map<?, ?>) raw).get(position);
            if (perPos instanceof String) return (String) perPos;
        }
        return null;
    }

    synchronized Style resolve(String categoryId, Map<String, Object> requestStyle) {
        return resolve(categoryId, null, requestStyle);
    }

    synchronized String lookCapacity() {
        int total = entitlements.isPro() ? 32 : entitlements.policy.looks();
        return customLooks.size() + " of " + total + " saved custom Looks"
                + (entitlements.isPro() ? "" : "  ·  " + (phoneImport.isEmpty() ? "Phone import available" : "Phone import used"));
    }

    synchronized boolean availableLook(String id) {
        if (entitlements.isPro() || !customLooks.containsKey(id)) return true;
        int slots = entitlements.policy.looks();
        for (String stored : customLooks.keySet()) {
            if (--slots < 0) break;
            if (stored.equals(id)) return true;
        }
        return false;
    }

    private boolean blockedLook(String id) {
        return !entitlements.isPro() && (customLooks.containsKey(id)
                ? !availableLook(id) : customLooks.size() >= entitlements.policy.looks());
    }

    private void enforceSavedLooks(Map<String,Look> next) {
        if (entitlements.isPro() || next.size() <= entitlements.policy.looks()) return;
        List<String> retained = new ArrayList<>(customLooks.keySet());
        retained.retainAll(next.keySet());
        if (!retained.equals(new ArrayList<>(next.keySet())))
            entitlements.requirePro("more than three saved Looks");
        for (Look look : next.values()) {
            Look prior = customLooks.get(look.id);
            if (prior == null || (!availableLook(look.id) && !prior.document().equals(look.document())))
                entitlements.requirePro("more than three saved Looks");
        }
    }

    private Map<String, Object> renderedLook(Look look, boolean paid) {
        if (!paid && !availableLook(look.id)) return Look.builtin("classic").style;
        if (paid || Entitlements.isFreeLook(look.id)) return look.style;
        return Entitlements.isProBuiltinLook(look.id)
                ? Look.builtin("classic").style : Entitlements.freeOverrides(look.style);
    }

    synchronized Style resolve(String categoryId, String requestLook, Map<String, Object> requestStyle) {
        Category category = categories.get(categoryId(categoryId));
        boolean paid = entitlements.isPro();
        Style style = category.style.merge(renderedLook(look(category.look), paid), "look")
                .merge(paid ? category.overrides : Entitlements.freeOverrides(category.overrides), "style");
        if (requestLook != null) {
            Look look = look(requestLook);
            if (look == null) throw CardSpec.bad("look");
            style = style.merge(renderedLook(look, paid), "look");
        }
        // Validate the full request. CardSpec retains it separately so an
        // explicit paid change still gets a 402, even when already saved.
        return requestStyle == null ? style : style.merge(requestStyle, "style");
    }

    synchronized Map<String, Object> effective(String categoryId) { return resolve(categoryId, null).fields; }

    synchronized Object inheritedMotion(String id, String key) {
        Category category = categories.get(categoryId(id));
        Map<String,Object> overrides = new LinkedHashMap<>(category.overrides);
        overrides.remove(key);
        return category.style.merge(look(category.look).style,"look").merge(overrides,"style").fields.get(key);
    }

    synchronized boolean categoryAnnounce(String id) { return categories.get(categoryId(id)).announce; }

    synchronized Look look(String id) {
        Look builtin = Look.builtin(id);
        return builtin != null || id == null ? builtin : customLooks.get(id);
    }

    synchronized boolean hasLook(String id) { return look(id) != null; }

    /** A gallery scene owns its own display settings. It cannot persist or dispatch an action. */
    static Settings forLookPreview(Look look) {
        Settings scene = new Settings("Herald", null, null, null);
        if (Look.builtin(look.id) == null) scene.customLooks = Collections.singletonMap(look.id, look);
        Map<String, Object> display = new LinkedHashMap<>(scene.display());
        display.put("chip_look", look.id);
        display.put("chip_layouts", Json.fields("bottom_left", "look"));
        display.put("chip_docks", Json.fields("bottom_left", "panel"));
        display.put("chip_dock_titles", Json.fields("bottom_left", "Living room"));
        display.put("chip_dock_clocks", Json.fields("bottom_left", true));
        scene.groups = new LinkedHashMap<>(scene.groups);
        scene.groups.put("display", Collections.unmodifiableMap(display));
        return scene;
    }

    synchronized Map<String, Object> chipVisual(String lookOrNull) {
        return chipVisual(lookOrNull, null);
    }

    synchronized Map<String, Object> chipVisual(String lookOrNull, Map<String, Object> overrides) {
        Look chosen = look(lookOrNull);
        if (chosen == null) chosen = look((String) display().get("chip_look"));
        boolean paid = entitlements.isPro();
        Map<String, Object> result = new LinkedHashMap<>(Look.BASE);
        result.putAll(renderedLook(chosen, paid));
        if (overrides != null) result.putAll(paid ? overrides : Entitlements.freeOverrides(overrides));
        return result;
    }

    /** A focused chip keeps its own colors unless its style or a custom Look asks for a focus fill. */
    synchronized boolean chipFocusFill(String lookOrNull, Map<String, Object> overrides) {
        Look chosen = look(lookOrNull);
        if (chosen == null) chosen = look((String) display().get("chip_look"));
        boolean paid = entitlements.isPro();
        Map<String, Object> own = new LinkedHashMap<>();
        if (Look.builtin(chosen.id) == null) own.putAll(renderedLook(chosen, paid));
        if (overrides != null) own.putAll(paid ? overrides : Entitlements.freeOverrides(overrides));
        return own.containsKey("chip_focus_background") || own.containsKey("chip_focus_text_color");
    }

    synchronized List<Map<String, Object>> looks() {
        List<Map<String, Object>> rows = new ArrayList<>();
        for (String id : Look.BUILTIN_IDS) rows.add(Look.builtin(id).row());
        // Preserve the documented API sort without changing which saved IDs survive a downgrade.
        for (Look look : new java.util.TreeMap<>(customLooks).values()) rows.add(look.row());
        return rows;
    }

    static void writableLookId(String key) {
        if (Look.builtin(key) != null) throw new Api.Failure(409, "built-in look");
        id(key, "id");
    }

    synchronized PhoneLooks.Review reviewPhoneLook(PhoneLooks.Offer offer, long now) {
        Look look = offer.look;
        Look existing = customLooks.get(look.id);
        PhoneLooks.Rule rule;
        if (existing != null && !existing.name.equals(look.name)) rule = PhoneLooks.Rule.CONFLICT;
        else if (existing == null && customLooks.size() >= 32) rule = PhoneLooks.Rule.FULL;
        else if (entitlements.isPro()) rule = PhoneLooks.Rule.PRO;
        else if (blockedLook(look.id)) rule = PhoneLooks.Rule.CAPACITY;
        else {
            try {
                entitlements.enforceStyle(null, look.style, "this Look");
            } catch (Api.Failure blocked) {
                if (blocked.status != 402) throw blocked;
                return new PhoneLooks.Review(offer, PhoneLooks.Rule.PAID_STYLE, existing);
            }
            Object at = phoneImport.get("saved_at");
            long start = at instanceof Number ? ((Number)at).longValue() : -1;
            if (phoneImport.isEmpty()) rule = PhoneLooks.Rule.FREE;
            else if (look.id.equals(phoneImport.get("id")) && start >= 0 && now >= start
                    && now - start < PhoneLooks.ADJUST_MS) rule = PhoneLooks.Rule.ADJUST;
            else rule = PhoneLooks.Rule.SPENT;
        }
        return new PhoneLooks.Review(offer, rule, existing);
    }

    synchronized void savePhoneLook(PhoneLooks.Review shown, long now) {
        PhoneLooks.Review current = reviewPhoneLook(shown.offer, now);
        if (current.rule != shown.rule || current.existing != shown.existing)
            throw new Api.Failure(409, "This Look or your access changed. Review it again.");
        if (current.rule == PhoneLooks.Rule.CAPACITY) entitlements.requirePro("more than three saved Looks");
        if (!current.rule.canSave()) throw new Api.Failure(409, current.rule.description);
        Look look = current.offer.look;
        writableLookId(look.id);
        entitlements.enforceStyle(null, look.style, "this Look");
        Map<String, Look> next = new LinkedHashMap<>(customLooks);
        next.put(look.id, look);
        Map<String,Object> receipt = current.rule == PhoneLooks.Rule.FREE
                ? Json.fields("saved_at", now, "id", look.id) : phoneImport;
        commit(groups, categories, next, lookAliases, receipt);
    }

    synchronized Map<String, Object> putLook(String key, Map<String, Object> patch) {
        writableLookId(key);
        Look updated = Look.validate(key, patch, "look");
        Look existing = customLooks.get(key);
        entitlements.enforceStyle(existing == null ? null : existing.style, updated.style, "advanced visual effects");
        if (customLooks.size() == 32 && !customLooks.containsKey(key)) throw new Api.Failure(409, "too many looks");
        if (blockedLook(key)) entitlements.requirePro("more than three saved Looks");
        Map<String, Look> next = new LinkedHashMap<>(customLooks);
        next.put(key, updated);
        commit(groups, categories, next, lookAliases);
        return updated.row();
    }

    synchronized Map<String, Object> copyBuiltinLook(String key, String name, String builtinId) {
        Look source = Look.builtin(builtinId);
        if (source == null) throw new Api.Failure(404, "unknown look");
        if (!entitlements.isPro() && Entitlements.isProBuiltinLook(builtinId)) {
            entitlements.requirePro("the " + builtinId + " look");
        }
        Map<String, Object> style = entitlements.isPro()
                ? source.style
                : Entitlements.stripProStyleKeys(source.style);
        return putLook(key, Json.fields("name", name, "style", style));
    }

    synchronized void deleteLook(String key) {
        writableLookId(key);
        if (!customLooks.containsKey(key)) throw new Api.Failure(404, "unknown look");
        Map<String, Look> remaining = new LinkedHashMap<>(customLooks);
        remaining.remove(key);
        Map<String, Category> entries = new LinkedHashMap<>(categories);
        entries.replaceAll((id, c) -> key.equals(c.look) ? c.merge(Json.fields("look", "glass"), "category", true) : c);
        Map<String, Object> next = new LinkedHashMap<>(groups);
        if (key.equals(display().get("chip_look"))) {
            Map<String, Object> display = new LinkedHashMap<>(display());
            display.put("chip_look", "glass");
            next.put("display", Collections.unmodifiableMap(display));
        }
        Map<String,Object> ntfy = ntfyPrivate();
        List<Map<String,Object>> topics = new ArrayList<>();
        for (Map<String,Object> row : topics(ntfy)) {
            if (key.equals(row.get("look"))) {
                row = new LinkedHashMap<>(row);
                row.put("look", null);
            }
            topics.add(Collections.unmodifiableMap(row));
        }
        ntfy.put("topics", Collections.unmodifiableList(topics));
        next.put("ntfy", Collections.unmodifiableMap(ntfy));
        Map<String, String> nextAliases = pruneAliases(lookAliases, remaining);
        commit(next, entries, remaining, nextAliases);
    }

    private static List<Map<String, Object>> rows(Map<String, Category> entries) {
        List<Map<String, Object>> result = new ArrayList<>();
        for (Category entry : entries.values()) result.add(entry.document());
        return result;
    }

    synchronized List<Map<String, Object>> categories() {
        List<Map<String, Object>> result = rows(categories);
        for (Map<String, Object> row : result) row.put("effective", effective((String) row.get("id")));
        return result;
    }

    private static List<Map<String, Object>> lookDocuments(Map<String, Look> looks) {
        List<Map<String, Object>> result = new ArrayList<>();
        for (Look look : looks.values()) result.add(look.document());
        return result;
    }

    private static Map<String, String> pruneAliases(Map<String, String> aliases, Map<String, Look> looks) {
        if (aliases.isEmpty()) return Collections.emptyMap();
        Map<String, String> next = new LinkedHashMap<>();
        for (Map.Entry<String, String> e : aliases.entrySet()) {
            if (looks.containsKey(e.getValue())) next.put(e.getKey(), e.getValue());
        }
        return next.isEmpty() ? Collections.emptyMap() : Collections.unmodifiableMap(next);
    }

    private static Map<String, Object> document(int revision, Map<String, Object> groups,
            Map<String, Category> categories, Map<String, Look> looks, Map<String, String> aliases) {
        Map<String, Object> result = Json.fields("schema", 2, "revision", revision);
        result.putAll(groups);
        Object away = result.get("away");
        if (away instanceof Map && AwayLink.DEFAULT_SERVER.equals(((Map<?, ?>) away).get("server"))) {
            result.remove("away");
        }
        result.put("categories", rows(categories));
        result.put("looks", lookDocuments(looks));
        if (aliases != null && !aliases.isEmpty()) {
            result.put("look_aliases", new LinkedHashMap<>(aliases));
        }
        return result;
    }

    synchronized Map<String, Object> document() {
        Map<String, Object> result = document(revision, groups, categories, customLooks, lookAliases);
        Map<String, Object> mqtt = new LinkedHashMap<>(object(result.get("mqtt"), "mqtt"));
        mqtt.put("password_set", !"".equals(mqtt.remove("password")));
        result.put("mqtt", mqtt);
        Map<String,Object> ntfy = ntfyPrivate();
        ntfy.put("token_set", !"".equals(ntfy.remove("token")));
        ntfy.remove("token_server");
        result.put("ntfy", ntfy);
        return result;
    }

    synchronized Map<String, Object> put(Map<String, Object> patch) {
        apply(patch, false);
        return document();
    }

    private void apply(Map<String, Object> patch, boolean restoring) {
        boolean replaceFull = restoring;
        if (!restoring && patch.containsKey("replace")) {
            Object rawReplace = patch.get("replace");
            if (!(rawReplace instanceof Boolean)) throw new Invalid("replace");
            replaceFull = (Boolean) rawReplace;
            patch = new LinkedHashMap<>(patch);
            patch.remove("replace");
        }
        if (patch.containsKey("schema")) integer(patch.get("schema"), "schema", 2, 2);
        boolean legacySnapshot = !restoring && !replaceFull && patch.containsKey("looks")
                && patch.containsKey("categories") && patch.containsKey("display") && patch.containsKey("device");
        Map<String, String> newlyMigrated = Collections.emptyMap();
        if ((replaceFull || legacySnapshot) && patch.containsKey("looks")) {
            Map<String, String> captured = new LinkedHashMap<>();
            patch = migrateCollidingLooks(patch, restoring, captured);
            newlyMigrated = captured;
        } else if (restoring) {
            Map<String, String> captured = new LinkedHashMap<>();
            patch = migrateRenamedLooks(patch, Collections.emptySet(), captured);
            newlyMigrated = captured;
        }
        Map<String, Look> looks = patch.containsKey("looks") ? replaceLooks(patch.get("looks")) : customLooks;
        Map<String, String> nextAliases = new LinkedHashMap<>(replaceFull && !patch.containsKey("look_aliases") ? Collections.emptyMap() : lookAliases);
        if (patch.containsKey("look_aliases")) {
            Object rawAliases = patch.get("look_aliases");
            if (rawAliases != null) {
                Map<String, Object> aliasMap = object(rawAliases, "look_aliases");
                if (replaceFull || restoring) nextAliases.clear();
                for (Map.Entry<String, Object> entry : aliasMap.entrySet()) {
                    if (entry.getValue() instanceof String) {
                        nextAliases.put(entry.getKey(), (String) entry.getValue());
                    } else if (!restoring) {
                        throw new Invalid("look_aliases." + entry.getKey());
                    }
                }
            }
        }
        for (Map.Entry<String, String> entry : newlyMigrated.entrySet()) {
            if (!"quickbars".equals(entry.getKey()) && looks.containsKey(entry.getValue())) {
                nextAliases.put(entry.getKey(), entry.getValue());
            }
        }
        Map<String, String> finalAliases = pruneAliases(nextAliases, looks);
        if (!restoring && !replaceFull && !legacySnapshot && !finalAliases.isEmpty()
                && patch.get("display") instanceof Map) {
            Map<String, Object> dispPatch = object(patch.get("display"), "display");
            if (dispPatch.get("chip_look") instanceof String) {
                String rawChipLook = (String) dispPatch.get("chip_look");
                String aliased = finalAliases.get(rawChipLook);
                if (aliased != null && !aliased.equals(rawChipLook) && looks.containsKey(aliased)) {
                    Map<String, Object> copiedRoot = new LinkedHashMap<>(patch);
                    Map<String, Object> copiedDisp = new LinkedHashMap<>(dispPatch);
                    copiedDisp.put("chip_look", aliased);
                    copiedRoot.put("display", copiedDisp);
                    patch = copiedRoot;
                }
            }
        }
        Map<String, Object> next = new LinkedHashMap<>();
        for (String key : groups.keySet()) {
            Map<String, Object> current = object(groups.get(key), key);
            Map<String, Object> edit = object(patch.getOrDefault(key, Collections.emptyMap()), key);
            next.put(key, mergeGroup(key, current, edit, next, patch, restoring, replaceFull));
        }
        Map<String, Category> entries = categories;
        if (patch.containsKey("categories")) entries = replaceCategories(patch.get("categories"));
        int index = 0;
        for (Category category : entries.values()) {
            if (Look.builtin(category.look) == null && !looks.containsKey(category.look)) throw new Invalid("categories." + index + ".look");
            index++;
        }
        int topicIndex = 0;
        for (Map<String,Object> topic : topics(object(next.get("ntfy"), "ntfy"))) {
            String look = (String)topic.get("look");
            if (look != null && Look.builtin(look) == null && !looks.containsKey(look))
                throw new Invalid("ntfy.topics." + topicIndex + ".look");
            topicIndex++;
        }
        String chipLook = (String) object(next.get("display"), "display").get("chip_look");
        if (Look.builtin(chipLook) == null && !looks.containsKey(chipLook)) throw new Invalid("display.chip_look");
        if (!restoring) {
            Map<String, Object> allowedRoot = new LinkedHashMap<>(document(revision, next, entries, looks, finalAliases));
            allowedRoot.put("look_aliases", Collections.emptyMap());
            allowedRoot.put("away", Collections.emptyMap());
            rejectUnknown(patch, allowedRoot, "");
        }
        if (!restoring && !entitlements.isPro()) {
            enforceProSettings(patch, next, entries, looks);
        }
        if (restoring) {
            groups = next;
            categories = entries;
            customLooks = looks;
            lookAliases = finalAliases;
        } else {
            commit(next, entries, looks, finalAliases);
        }
    }

    private Map<String, Object> mergeGroup(String path, Map<String, Object> current, Map<String, Object> patch,
            Map<String, Object> candidate, Map<String, Object> rootPatch, boolean restoring, boolean replaceFull) {
        Map<String, Object> next = new LinkedHashMap<>();
        for (String key : current.keySet()) {
            String field = path + "." + key;
            Object old = current.get(key);
            Object v = patch.getOrDefault(key, old);
            if (field.equals("ntfy.token")) {
                boolean moved = !next.get("server").equals(current.get("server"));
                if (v == null) v = "";
                else if (!(v instanceof String)) throw new Invalid(field);
                else if (!patch.containsKey(key) || "".equals(v)) v = moved ? "" : old;
                else if (((String)v).length() > 256 || ((String)v).codePoints().anyMatch(c ->
                        Character.isWhitespace(c) || Character.isSpaceChar(c) || c == 0x85)) throw new Invalid(field);
                if (restoring && !next.get("server").equals(patch.get("token_server"))) v = "";
            } else if (field.equals("ntfy.token_server")) {
                if (!restoring && patch.containsKey(key)) throw new Invalid(field);
                v = "".equals(next.get("token")) ? "" : next.get("server");
            } else if (field.equals("display.chip_layouts")) {
                Map<String, Object> base = replaceFull ? Collections.emptyMap() : object(old, field);
                v = patch.containsKey(key) ? validatePositionMap(base, patch.get(key), field, "row column grid look radial paged") : base;
            } else if (field.equals("display.chip_docks")) {
                Map<String, Object> base = replaceFull ? Collections.emptyMap() : object(old, field);
                v = patch.containsKey(key) ? validatePositionMap(base, patch.get(key), field, "none scrim panel") : base;
            } else if (field.equals("display.chip_dock_titles")) {
                Map<String, Object> base = replaceFull ? Collections.emptyMap() : object(old, field);
                v = patch.containsKey(key) ? validatePositionTitleMap(base, patch.get(key), field) : base;
            } else if (field.equals("display.chip_dock_clocks")) {
                Map<String, Object> base = replaceFull ? Collections.emptyMap() : object(old, field);
                v = patch.containsKey(key) ? validatePositionBoolMap(base, patch.get(key), field) : base;
            } else if (field.equals("display.chip_dock_colors")) {
                Map<String, Object> base = replaceFull ? Collections.emptyMap() : object(old, field);
                v = patch.containsKey(key) ? validatePositionColorMap(base, patch.get(key), field) : base;
            } else if (field.equals("display.chip_dock_opacities")) {
                Map<String, Object> base = replaceFull ? Collections.emptyMap() : object(old, field);
                v = patch.containsKey(key) ? validatePositionOpacityMap(base, patch.get(key), field) : base;
            } else if (field.equals("display.chip_dock_transitions")) {
                Map<String, Object> base = replaceFull ? Collections.emptyMap() : object(old, field);
                v = patch.containsKey(key) ? validatePositionMap(base, patch.get(key), field, "slide fade none") : base;
            } else if (field.equals("display.chip_grid_rows")) {
                Map<String, Object> base = replaceFull ? Collections.emptyMap() : object(old, field);
                v = patch.containsKey(key) ? validatePositionMap(base, patch.get(key), field, "staggered even") : base;
            } else if (field.equals("ancs.app_categories")) {
                // Like a list, a supplied map replaces the saved one, so leaving an app out removes it.
                v = validateAppCategories(object(old, field), object(v, field), field, rootPatch);
            } else if (old instanceof Map) {
                Map<String, Object> nested = object(patch.getOrDefault(key, Collections.emptyMap()), field);
                v = mergeGroup(field, object(old, field), nested, candidate, rootPatch, restoring, replaceFull);
            } else {
                if (old instanceof String && !(v instanceof String) || old instanceof Boolean && !(v instanceof Boolean)) {
                    throw new Invalid(field);
                }
                switch (field) {
                    case "device.name":
                        String name = (String) v;
                        if (name.isEmpty() || name.codePointCount(0, name.length()) > 40) throw new Invalid(field);
                        break;
                    case "device.port": v = integer(v, field, 1024, 65535); break;
                    case "display.max_visible": v = integer(v, field, 1, 6); break;
                    case "display.clock_color": case "display.tint_color":
                        if (!Style.validColor(v)) throw new Invalid(field);
                        break;
                    case "display.clock_visibility": case "display.chip_visibility":
                        v = choice(v, field, "always with_cards on_demand"); break;
                    case "display.video_decoder":
                        v = choice(v, field, "auto hardware software"); break;
                    case "display.hud_close_visibility": v = choice(v, field, "always briefly never"); break;
                    case "display.hud_on_card": v = choice(v, field, "pause keep close"); break;
                    case "display.clock_format": v = choice(v, field, "system 12h 24h"); break;
                    case "display.clock_date": v = choice(v, field, "none short full"); break;
                    case "display.chip_max_visible": v = integer(v, field, 1, 10); break;
                    case "display.chip_layout": v = choice(v, field, "row column grid look radial paged"); break;
                    case "display.hud_idle_timeout": v = integer(v, field, 0, 600); break;
                    case "display.clock_font": v = FontNames.validate(v, field); break;
                    case "display.clock_weight": v = FontNames.weight(v, field); break;
                    case "display.clock_stroke": v = choice(v, field, "none thin thick"); break;
                    case "display.clock_shadow": v = choice(v, field, "none soft strong"); break;
                    case "display.status_edge_inset": v = integer(v, field, 0, 96); break;
                    case "display.clock_size": v = choice(v, field, "small medium large xlarge huge"); break;
                    case "display.tint_opacity": v = Style.tintOpacity(v, field); break;
                    case "display.clock_placement": case "display.chip_placement": v = choice(v, field, ChipSpec.POSITIONS); break;
                    case "display.night_start": case "display.night_end":
                        if (!((String) v).matches("([01][0-9]|2[0-3]):[0-5][0-9]")) throw new Invalid(field);
                        break;
                    case "display.sticky_cap": v = stickyCap(v, field); break;
                    case "audio.volume_tv": case "audio.volume_speaker": v = integer(v, field, 0, 100); break;
                    case "audio.speaker_at_night": v = choice(v, field, "urgent always never"); break;
                    case "ntfy.server": v = Ntfy.canonical((String)v); break;
                    case "ntfy.catch_up": v = integer(v, field, 0, 600); break;
                    case "ntfy.topics": v = validateTopics(v, rootPatch); break;
                    case "mqtt.port": v = integer(v, field, 1, 65535); break;
                    case "mqtt.password": if ("".equals(v)) v = old; break;
                    case "mqtt.base_topic":
                        if (!((String) v).matches("[A-Za-z0-9_-][A-Za-z0-9_/-]{0,63}")) throw new Invalid(field);
                        break;
                    case "compat.tvoverlay.port":
                        v = integer(v, field, 1024, 65535);
                        if (v.equals(object(candidate.get("device"), "device").get("port"))) throw new Invalid(field);
                        break;
                    case "compat.tvoverlay.allowed": v = allowed(v, field, (boolean) next.get("enabled")); break;
                    case "compat.tvoverlay.category":
                        id(v, field);
                        if (!willExist(v, rootPatch)) {
                            if (!old.equals(v) || !categories.containsKey(v)) throw new Invalid(field);
                            v = "general";
                        }
                        break;
                    case "ancs.mode": v = choice(v, field, "allowlist all_except_blocked"); break;
                    case "ancs.allow_apps": case "ancs.blocked_apps": v = appIds(v, field); break;
                    case "ancs.default_category": v = appCategory(old, v, field, rootPatch); break;
                    case "away.server": v = AwayLink.canonicalServer((String) v); break;
                }
            }
            next.put(key, v);
        }
        Map<String, Object> writable = new LinkedHashMap<>(patch);
        if (path.equals("ntfy")) writable.remove("token_set");
        if (path.equals("mqtt")) writable.remove("password_set");
        if (!restoring) rejectUnknown(writable, current, path);
        return Collections.unmodifiableMap(next);
    }

    private static Map<String, Object> validatePositionMap(Map<String, Object> current, Object raw, String field, String allowedValues) {
        Map<String, Object> patch = object(raw, field);
        Set<String> validPositions = new HashSet<>(Arrays.asList(ChipSpec.POSITIONS.split(" ")));
        Map<String, Object> next = new LinkedHashMap<>(current);
        for (Map.Entry<String, Object> entry : patch.entrySet()) {
            String pos = entry.getKey();
            if (!validPositions.contains(pos)) throw new Invalid(field + "." + pos);
            Object val = entry.getValue();
            if (val == null) next.remove(pos);
            else next.put(pos, choice(val, field + "." + pos, allowedValues));
        }
        return Collections.unmodifiableMap(next);
    }

    private static Map<String, Object> validatePositionTitleMap(Map<String, Object> current, Object raw, String field) {
        Map<String, Object> patch = object(raw, field);
        Set<String> validPositions = new HashSet<>(Arrays.asList(ChipSpec.POSITIONS.split(" ")));
        Map<String, Object> next = new LinkedHashMap<>(current);
        for (Map.Entry<String, Object> entry : patch.entrySet()) {
            String pos = entry.getKey();
            if (!validPositions.contains(pos)) throw new Invalid(field + "." + pos);
            Object val = entry.getValue();
            if (val == null || "".equals(val)) next.remove(pos);
            else if (!(val instanceof String)) throw new Invalid(field + "." + pos);
            else {
                String s = ((String) val).trim();
                if (s.isEmpty()) next.remove(pos);
                else if (s.codePointCount(0, s.length()) > 40
                        || s.codePoints().anyMatch(ch -> Character.isISOControl(ch) || ch == 0x2028 || ch == 0x2029))
                    throw new Invalid(field + "." + pos);
                else next.put(pos, s);
            }
        }
        return Collections.unmodifiableMap(next);
    }

    private static Map<String, Object> validatePositionBoolMap(Map<String, Object> current, Object raw, String field) {
        Map<String, Object> patch = object(raw, field);
        Set<String> validPositions = new HashSet<>(Arrays.asList(ChipSpec.POSITIONS.split(" ")));
        Map<String, Object> next = new LinkedHashMap<>(current);
        for (Map.Entry<String, Object> entry : patch.entrySet()) {
            String pos = entry.getKey();
            if (!validPositions.contains(pos)) throw new Invalid(field + "." + pos);
            Object val = entry.getValue();
            if (val == null) next.remove(pos);
            else if (!(val instanceof Boolean)) throw new Invalid(field + "." + pos);
            else next.put(pos, val);
        }
        return Collections.unmodifiableMap(next);
    }

    private static Map<String, Object> validatePositionColorMap(Map<String, Object> current, Object raw, String field) {
        Map<String, Object> patch = object(raw, field);
        Set<String> validPositions = new HashSet<>(Arrays.asList(ChipSpec.POSITIONS.split(" ")));
        Map<String, Object> next = new LinkedHashMap<>(current);
        for (Map.Entry<String, Object> entry : patch.entrySet()) {
            String pos = entry.getKey();
            if (!validPositions.contains(pos)) throw new Invalid(field + "." + pos);
            Object val = entry.getValue();
            if (val == null || "".equals(val)) next.remove(pos);
            else if (!Style.validColor(val)) throw new Invalid(field + "." + pos);
            else next.put(pos, ((String) val).toUpperCase(java.util.Locale.ROOT));
        }
        return Collections.unmodifiableMap(next);
    }

    private static Map<String, Object> validatePositionOpacityMap(Map<String, Object> current, Object raw, String field) {
        Map<String, Object> patch = object(raw, field);
        Set<String> validPositions = new HashSet<>(Arrays.asList(ChipSpec.POSITIONS.split(" ")));
        Map<String, Object> next = new LinkedHashMap<>(current);
        for (Map.Entry<String, Object> entry : patch.entrySet()) {
            String pos = entry.getKey();
            if (!validPositions.contains(pos)) throw new Invalid(field + "." + pos);
            Object val = entry.getValue();
            if (val == null) next.remove(pos);
            else {
                int op = integer(val, field + "." + pos, 0, 100);
                if (op % 5 != 0) throw new Invalid(field + "." + pos);
                next.put(pos, op);
            }
        }
        return Collections.unmodifiableMap(next);
    }

    private List<Map<String,Object>> validateTopics(Object value, Map<String,Object> rootPatch) {
        if (!(value instanceof List) || ((List<?>)value).size() > 4) throw new Invalid("ntfy.topics");
        List<Map<String,Object>> result = new ArrayList<>();
        Set<String> names = new HashSet<>();
        for (Object item : (List<?>)value) {
            String path = "ntfy.topics." + result.size();
            Map<String,Object> input = object(item, path);
            Map<String,Object> row = Json.fields("topic", "", "label", "", "category", "general", "look", null, "speak", false);
            rejectUnknown(input, row, path);
            row.putAll(input);
            Object name = row.get("topic"), label = row.get("label"), look = row.get("look");
            if (!(name instanceof String) || !((String)name).matches("[A-Za-z0-9_-]{1,64}") || !names.add((String)name))
                throw new Invalid(path + ".topic");
            if (!(label instanceof String) || ((String)label).length() > 40) throw new Invalid(path + ".label");
            if (!(row.get("speak") instanceof Boolean)) throw new Invalid(path + ".speak");
            if (look != null && !Look.BUILTIN_IDS.contains(look)) id(look, path + ".look");
            String category = id(row.get("category"), path + ".category");
            if (!willExist(category, rootPatch)) {
                boolean retained = topics(ntfyPrivate()).stream().anyMatch(previous ->
                        name.equals(previous.get("topic")) && category.equals(previous.get("category")));
                if (!retained || !categories.containsKey(category)) throw new Invalid(path + ".category");
                row.put("category", "general");
            }
            result.add(Collections.unmodifiableMap(row));
        }
        return Collections.unmodifiableList(result);
    }

    private static List<String> appIds(Object value, String field) {
        if (!(value instanceof List) || ((List<?>) value).size() > AncsProtocol.MAX_APPS) throw new Invalid(field);
        List<String> copy = new ArrayList<>();
        for (Object item : (List<?>) value) {
            if (!AncsProtocol.validApp(item)) throw new Invalid(field);
            copy.add((String) item);
        }
        return Collections.unmodifiableList(copy);
    }

    /** A category an iPhone app's cards use. One whose category is being deleted moves to General. */
    private String appCategory(Object old, Object value, String field, Map<String, Object> rootPatch) {
        String category = id(value, field);
        if (willExist(category, rootPatch)) return category;
        if (!category.equals(old) || !categories.containsKey(category)) throw new Invalid(field);
        return "general";
    }

    private Map<String, Object> validateAppCategories(Map<String, Object> old, Map<String, Object> value, String field,
            Map<String, Object> rootPatch) {
        if (value.size() > AncsProtocol.MAX_APPS) throw new Invalid(field);
        Map<String, Object> next = new LinkedHashMap<>();
        for (Map.Entry<String, Object> entry : value.entrySet()) {
            String app = entry.getKey();
            // Name the group, not the entry: an unvalidated key does not belong in an error.
            if (!AncsProtocol.validApp(app)) throw new Invalid(field);
            next.put(app, appCategory(old.get(app), entry.getValue(), field + "." + app, rootPatch));
        }
        return Collections.unmodifiableMap(next);
    }

    private static List<String> allowed(Object value, String field, boolean enabled) {
        if (!(value instanceof List)) throw new Invalid(field);
        List<?> list = (List<?>) value;
        if (list.size() > 16 || enabled && list.isEmpty()) throw new Invalid(field);
        List<String> copy = new ArrayList<>();
        for (Object item : list) {
            if (!(item instanceof String)) throw new Invalid(field);
            try { Cidr.parse((String) item); }
            catch (IllegalArgumentException e) { throw new Invalid(field); }
            copy.add((String) item);
        }
        return Collections.unmodifiableList(copy);
    }

    // Check references before reporting category-row errors, in document order.
    private boolean willExist(Object id, Map<String, Object> patch) {
        if (Category.isBuiltin(id)) return true;
        if (!patch.containsKey("categories")) return categories.containsKey(id);
        Object list = patch.get("categories");
        if (list instanceof List) {
            for (Object row : (List<?>) list) {
                if (row instanceof Map && id.equals(((Map<?, ?>) row).get("id"))) return true;
            }
        }
        return false;
    }

    private static String id(Object value, String path) {
        if (!(value instanceof String) || !((String) value).matches("[a-z0-9_]{1,32}")) throw new Invalid(path);
        return (String) value;
    }

    private Map<String, Object> migrateCollidingLooks(Map<String, Object> doc, boolean restoring, Map<String, String> captured) {
        Object rawLooks = doc.get("looks");
        if (!(rawLooks instanceof List)) return restoring ? migrateRenamedLooks(doc, Collections.emptySet(), captured) : doc;
        List<?> list = (List<?>) rawLooks;
        Set<String> customIds = new HashSet<>();
        Set<String> taken = new HashSet<>(Look.BUILTIN_IDS);
        for (Object item : list) {
            if (item instanceof Map && ((Map<?, ?>) item).get("id") instanceof String) {
                String id = (String) ((Map<?, ?>) item).get("id");
                taken.add(id);
                customIds.add(id);
            }
        }
        Map<String, String> renamed = new LinkedHashMap<>();
        List<Object> nextLooks = new ArrayList<>(list.size());
        for (Object item : list) {
            if (item instanceof Map) {
                @SuppressWarnings("unchecked")
                Map<String, Object> row = new LinkedHashMap<>((Map<String, Object>) item);
                Object rawId = row.get("id");
                if (rawId instanceof String && ((String) rawId).matches("[a-z0-9_]{1,32}")
                        && Look.builtin((String) rawId) != null && !renamed.containsKey(rawId)) {
                    String oldId = (String) rawId;
                    String stem = oldId.substring(0, Math.min(oldId.length(), 25)) + "_custom";
                    String candidate = stem;
                    for (int n = 2; taken.contains(candidate) || Look.builtin(candidate) != null; n++) {
                        String suffix = "_custom_" + n;
                        candidate = oldId.substring(0, Math.min(oldId.length(), 32 - suffix.length())) + suffix;
                    }
                    taken.add(candidate);
                    customIds.remove(oldId);
                    customIds.add(candidate);
                    renamed.put(oldId, candidate);
                    row.put("id", candidate);
                    nextLooks.add(row);
                    continue;
                }
            }
            nextLooks.add(item);
        }
        if (restoring && !customIds.contains("quickbars") && referencesLook(doc, "quickbars")) {
            renamed.put("quickbars", "quick-controls");
        }
        if (renamed.isEmpty()) return doc;
        captured.putAll(renamed);
        return applyLookRenames(doc, nextLooks, renamed, restoring);
    }

    private Map<String, Object> migrateRenamedLooks(Map<String, Object> doc, Set<String> customIds, Map<String, String> captured) {
        if (customIds.contains("quickbars") || !referencesLook(doc, "quickbars")) return doc;
        Map<String, String> renamed = new LinkedHashMap<>();
        renamed.put("quickbars", "quick-controls");
        captured.putAll(renamed);
        return applyLookRenames(doc, null, renamed, true);
    }

    private static boolean referencesLook(Map<String, Object> doc, String lookId) {
        if (doc.get("display") instanceof Map && lookId.equals(((Map<?, ?>) doc.get("display")).get("chip_look"))) {
            return true;
        }
        if (doc.get("categories") instanceof List) {
            for (Object item : (List<?>) doc.get("categories")) {
                if (item instanceof Map && lookId.equals(((Map<?, ?>) item).get("look"))) return true;
            }
        }
        if (doc.get("ntfy") instanceof Map && ((Map<?, ?>) doc.get("ntfy")).get("topics") instanceof List) {
            for (Object item : (List<?>) ((Map<?, ?>) doc.get("ntfy")).get("topics")) {
                if (item instanceof Map && lookId.equals(((Map<?, ?>) item).get("look"))) return true;
            }
        }
        return false;
    }

    private Map<String, Object> applyLookRenames(Map<String, Object> doc, List<Object> nextLooks, Map<String, String> renamed, boolean restoring) {
        if (restoring) migratedLookIds = Collections.unmodifiableMap(renamed);
        Map<String, Object> migrated = new LinkedHashMap<>(doc);
        if (nextLooks != null) migrated.put("looks", nextLooks);
        if (migrated.get("categories") instanceof List) {
            List<?> cats = (List<?>) migrated.get("categories");
            List<Object> nextCats = new ArrayList<>(cats.size());
            for (Object item : cats) {
                if (item instanceof Map && renamed.containsKey(((Map<?, ?>) item).get("look"))) {
                    @SuppressWarnings("unchecked")
                    Map<String, Object> row = new LinkedHashMap<>((Map<String, Object>) item);
                    row.put("look", renamed.get(row.get("look")));
                    nextCats.add(row);
                } else {
                    nextCats.add(item);
                }
            }
            migrated.put("categories", nextCats);
        }
        if (migrated.get("display") instanceof Map && renamed.containsKey(((Map<?, ?>) migrated.get("display")).get("chip_look"))) {
            @SuppressWarnings("unchecked")
            Map<String, Object> display = new LinkedHashMap<>((Map<String, Object>) migrated.get("display"));
            display.put("chip_look", renamed.get(display.get("chip_look")));
            migrated.put("display", display);
        }
        if (migrated.get("ntfy") instanceof Map && ((Map<?, ?>) migrated.get("ntfy")).get("topics") instanceof List) {
            @SuppressWarnings("unchecked")
            Map<String, Object> ntfy = new LinkedHashMap<>((Map<String, Object>) migrated.get("ntfy"));
            List<?> topicsList = (List<?>) ntfy.get("topics");
            List<Object> nextTopics = new ArrayList<>(topicsList.size());
            for (Object item : topicsList) {
                if (item instanceof Map && renamed.containsKey(((Map<?, ?>) item).get("look"))) {
                    @SuppressWarnings("unchecked")
                    Map<String, Object> row = new LinkedHashMap<>((Map<String, Object>) item);
                    row.put("look", renamed.get(row.get("look")));
                    nextTopics.add(row);
                } else {
                    nextTopics.add(item);
                }
            }
            ntfy.put("topics", nextTopics);
            migrated.put("ntfy", ntfy);
        }
        return migrated;
    }

    private static Map<String, Look> replaceLooks(Object value) {
        if (!(value instanceof List) || ((List<?>) value).size() > 32) throw new Invalid("looks");
        Map<String, Look> result = new LinkedHashMap<>();
        for (Object item : (List<?>) value) {
            String path = "looks." + result.size();
            Map<String, Object> row = new LinkedHashMap<>(object(item, path));
            String key = id(row.remove("id"), path + ".id");
            if (Look.builtin(key) != null || result.containsKey(key)) throw new Invalid(path + ".id");
            result.put(key, Look.validate(key, row, path));
        }
        return result;
    }

    private static Map<String, Category> replaceCategories(Object value) {
        if (!(value instanceof List)) throw new Invalid("categories");
        Map<String, Category> entries = new LinkedHashMap<>();
        for (Object item : (List<?>) value) {
            String path = "categories." + entries.size();
            Map<String, Object> row = object(item, path);
            String id = id(row.get("id"), path + ".id");
            if (entries.containsKey(id)) throw new Invalid(path + ".id");
            entries.put(id, Category.base(id).merge(row, path, false));
        }
        for (Category builtin : Category.defaults().values()) entries.putIfAbsent(builtin.id, builtin);
        if (entries.size() > 32) throw new Invalid("categories");
        return entries;
    }

    synchronized Map<String, Object> putCategory(String key, Map<String, Object> patch) {
        String id = id(key, "id");
        if (!categories.containsKey(id) && categories.size() == 32) throw new Api.Failure(409, "too many categories");
        Category existing = categories.get(id);
        Map<String, Object> effectivePatch = patch;
        if (patch != null && patch.get("look") instanceof String) {
            String rawLook = (String) patch.get("look");
            String mappedLook = resolveExternalLookId(rawLook);
            if (mappedLook != null && !mappedLook.equals(rawLook)) {
                effectivePatch = new LinkedHashMap<>(patch);
                effectivePatch.put("look", mappedLook);
            }
        }
        Category updated = (existing == null ? Category.base(id) : existing).merge(effectivePatch, "category", true);
        if (!hasLook(updated.look)) throw new Invalid("category.look");
        if (!entitlements.isPro()) {
            if (Entitlements.isProBuiltinLook(updated.look)
                    && (existing == null || !updated.look.equals(existing.look))) {
                entitlements.requirePro("the " + updated.look + " look");
            }
            entitlements.enforceStyle(existing == null ? null : existing.overrides, updated.overrides, "advanced visual effects");
        }
        Map<String, Category> next = new LinkedHashMap<>(categories);
        next.put(id, updated);
        commit(groups, next, customLooks);
        return updated.document();
    }

    synchronized void deleteCategory(String key) {
        String id = id(key, "id");
        if (Category.isBuiltin(id)) throw new Api.Failure(409, "built-in category");
        if (!categories.containsKey(id)) throw new Api.Failure(404, "unknown category");
        Map<String, Category> next = new LinkedHashMap<>(categories);
        next.remove(id);
        apply(Json.fields("categories", rows(next)), false);
    }

    private void enforceProSettings(Map<String, Object> patch, Map<String, Object> next,
            Map<String, Category> entries, Map<String, Look> looks) {
        if (patch.containsKey("looks")) {
            for (Look l : looks.values()) {
                Look prev = customLooks.get(l.id);
                entitlements.enforceStyle(prev == null ? null : prev.style, l.style, "advanced visual effects");
            }
        }
        if (patch.containsKey("categories")) {
            for (Category c : entries.values()) {
                Category prev = categories.get(c.id);
                if (Entitlements.isProBuiltinLook(c.look) && (prev == null || !c.look.equals(prev.look))) {
                    entitlements.requirePro("the " + c.look + " look");
                }
                entitlements.enforceStyle(prev == null ? null : prev.overrides, c.overrides, "advanced visual effects");
            }
        }
        if (patch.get("ntfy") instanceof Map && ((Map<?, ?>) patch.get("ntfy")).containsKey("topics")) {
            Map<String, String> prevTopicLooks = new LinkedHashMap<>();
            for (Map<String, Object> prevTopic : topics(object(groups.get("ntfy"), "ntfy"))) {
                if (prevTopic.get("topic") instanceof String && prevTopic.get("look") instanceof String) {
                    prevTopicLooks.put((String) prevTopic.get("topic"), (String) prevTopic.get("look"));
                }
            }
            for (Map<String, Object> topic : topics(object(next.get("ntfy"), "ntfy"))) {
                String look = (String) topic.get("look");
                String prevLook = topic.get("topic") instanceof String ? prevTopicLooks.get(topic.get("topic")) : null;
                if (Entitlements.isProBuiltinLook(look) && !look.equals(prevLook)) {
                    entitlements.requirePro("the " + look + " look");
                }
            }
        }
        if (patch.get("display") instanceof Map) {
            Map<String, Object> dp = object(patch.get("display"), "display");
            Map<String, Object> curDisp = display();
            if (dp.containsKey("chip_look")) {
                String cl = (String) object(next.get("display"), "display").get("chip_look");
                if (Entitlements.isProBuiltinLook(cl) && !cl.equals(curDisp.get("chip_look"))) {
                    entitlements.requirePro("the " + cl + " look");
                }
            }
            if (isProChipLayout(dp.get("chip_layout")) && !dp.get("chip_layout").equals(curDisp.get("chip_layout"))) {
                entitlements.requirePro("grid".equals(dp.get("chip_layout")) ? "grid layout" : dp.get("chip_layout") + " navigation");
            }
            if (dp.get("chip_layouts") instanceof Map) {
                Map<?, ?> curMap = curDisp.get("chip_layouts") instanceof Map ? (Map<?, ?>) curDisp.get("chip_layouts") : Collections.emptyMap();
                for (Map.Entry<?, ?> e : ((Map<?, ?>) dp.get("chip_layouts")).entrySet()) {
                    if (isProChipLayout(e.getValue()) && !e.getValue().equals(curMap.get(e.getKey()))) {
                        entitlements.requirePro("grid".equals(e.getValue()) ? "grid layout" : e.getValue() + " navigation");
                    }
                }
            }
            if (dp.get("chip_docks") instanceof Map) {
                Map<?, ?> curMap = curDisp.get("chip_docks") instanceof Map ? (Map<?, ?>) curDisp.get("chip_docks") : Collections.emptyMap();
                for (Map.Entry<?, ?> e : ((Map<?, ?>) dp.get("chip_docks")).entrySet()) {
                    if ("panel".equals(e.getValue()) && !"panel".equals(curMap.get(e.getKey()))) {
                        entitlements.requirePro("Quick Controls panel dock");
                    }
                }
            }
            if (dp.get("chip_dock_titles") instanceof Map) {
                Map<?, ?> curMap = curDisp.get("chip_dock_titles") instanceof Map ? (Map<?, ?>) curDisp.get("chip_dock_titles") : Collections.emptyMap();
                for (Map.Entry<?, ?> e : ((Map<?, ?>) dp.get("chip_dock_titles")).entrySet()) {
                    Object v = e.getValue();
                    if (v instanceof String && !((String) v).trim().isEmpty() && !v.equals(curMap.get(e.getKey()))) {
                        entitlements.requirePro("Quick Controls panel styling");
                    }
                }
            }
            if (dp.get("chip_dock_clocks") instanceof Map) {
                Map<?, ?> curMap = curDisp.get("chip_dock_clocks") instanceof Map ? (Map<?, ?>) curDisp.get("chip_dock_clocks") : Collections.emptyMap();
                for (Map.Entry<?, ?> e : ((Map<?, ?>) dp.get("chip_dock_clocks")).entrySet()) {
                    if (Boolean.TRUE.equals(e.getValue()) && !Boolean.TRUE.equals(curMap.get(e.getKey()))) {
                        entitlements.requirePro("Quick Controls panel styling");
                    }
                }
            }
            if (dp.get("chip_dock_colors") instanceof Map) {
                Map<?, ?> curMap = curDisp.get("chip_dock_colors") instanceof Map ? (Map<?, ?>) curDisp.get("chip_dock_colors") : Collections.emptyMap();
                for (Map.Entry<?, ?> e : ((Map<?, ?>) dp.get("chip_dock_colors")).entrySet()) {
                    Object v = e.getValue();
                    if (v instanceof String && !((String) v).isEmpty() && !v.equals(curMap.get(e.getKey()))) {
                        entitlements.requirePro("Quick Controls panel styling");
                    }
                }
            }
            if (dp.get("chip_dock_opacities") instanceof Map) {
                Map<?, ?> curMap = curDisp.get("chip_dock_opacities") instanceof Map ? (Map<?, ?>) curDisp.get("chip_dock_opacities") : Collections.emptyMap();
                for (Map.Entry<?, ?> e : ((Map<?, ?>) dp.get("chip_dock_opacities")).entrySet()) {
                    Object v = e.getValue();
                    if (v instanceof Number && !v.equals(curMap.get(e.getKey()))) {
                        entitlements.requirePro("Quick Controls panel styling");
                    }
                }
            }
            if (dp.get("chip_dock_transitions") instanceof Map) {
                Map<?, ?> curMap = curDisp.get("chip_dock_transitions") instanceof Map ? (Map<?, ?>) curDisp.get("chip_dock_transitions") : Collections.emptyMap();
                for (Map.Entry<?, ?> e : ((Map<?, ?>) dp.get("chip_dock_transitions")).entrySet()) {
                    if ("slide".equals(e.getValue()) && !"slide".equals(curMap.get(e.getKey()))) {
                        entitlements.requirePro("Quick Controls panel styling");
                    }
                }
            }
            if (dp.get("hud_idle_timeout") instanceof Number && ((Number) dp.get("hud_idle_timeout")).intValue() > 0) {
                Object curTimeout = curDisp.get("hud_idle_timeout");
                int curVal = curTimeout instanceof Number ? ((Number) curTimeout).intValue() : 0;
                if (((Number) dp.get("hud_idle_timeout")).intValue() != curVal) {
                    entitlements.requirePro("HUD idle auto-close");
                }
            }
        }
    }

    private void commit(Map<String, Object> next, Map<String, Category> entries, Map<String, Look> looks) {
        commit(next, entries, looks, lookAliases);
    }

    private void commit(Map<String, Object> next, Map<String, Category> entries, Map<String, Look> looks, Map<String, String> nextAliases) {
        commit(next, entries, looks, nextAliases, phoneImport);
    }

    private void persist(Map<String,Object> doc, Map<String,Object> receipt) {
        if (!receipt.isEmpty()) doc.put("_phone_import", receipt);
        save.accept(Json.stringify(doc));
    }

    private void commit(Map<String, Object> next, Map<String, Category> entries, Map<String, Look> looks,
            Map<String, String> nextAliases, Map<String,Object> receipt) {
        enforceSavedLooks(looks);
        if (groups.equals(next) && rows(categories).equals(rows(entries))
                && lookDocuments(customLooks).equals(lookDocuments(looks))
                && lookAliases.equals(nextAliases)) return;
        int updated = Math.incrementExact(revision);
        persist(document(updated, next, entries, looks, nextAliases), receipt);
        phoneImport = receipt;
        groups = next;
        categories = entries;
        customLooks = looks;
        lookAliases = nextAliases;
        revision = updated;
        events.add("settings.changed", Json.fields("revision", revision));
    }
}
