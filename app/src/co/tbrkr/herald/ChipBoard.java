package co.tbrkr.herald;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.LongSupplier;
import java.util.function.Predicate;
import java.util.function.UnaryOperator;

final class ChipBoard {
    private Map<String, ChipSpec> chips = new LinkedHashMap<>();
    private final File file;
    private final LongSupplier clock;

    private final Predicate<String> knownLook;
    private final UnaryOperator<String> remapLook;
    private final UnaryOperator<String> externalAlias;
    private Entitlements entitlements = Entitlements.memory(true);
    private boolean discardedStored;
    private Map<String,Object> panel = PanelState.empty();
    private Runnable changed = () -> {};

    ChipBoard(File file, LongSupplier clock, Predicate<String> knownLook) {
        this(file, clock, knownLook, UnaryOperator.identity(), UnaryOperator.identity());
    }

    ChipBoard(File file, LongSupplier clock, Predicate<String> knownLook, UnaryOperator<String> remapLook) {
        this(file, clock, knownLook, remapLook, UnaryOperator.identity());
    }

    ChipBoard(File file, LongSupplier clock, Predicate<String> knownLook, UnaryOperator<String> remapLook,
            UnaryOperator<String> externalAlias) {
        this.knownLook = knownLook;
        this.remapLook = remapLook == null ? UnaryOperator.identity() : remapLook;
        this.externalAlias = externalAlias == null ? UnaryOperator.identity() : externalAlias;
        this.file = file;
        this.clock = clock;
        if (file.isFile()) {
            String json = null;
            boolean readFailed = false;
            try {
                json = new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
            } catch (IOException e) {
                discardedStored = true;
                readFailed = true;
            }
            if (!readFailed) {
                boolean[] remapped = new boolean[1];
                Map<String, ChipSpec> loaded;
                try {
                    Map<String,Object> source = Json.parse(json);
                    loaded = parse(source, true, remapped);
                    if (source.containsKey("panel")) {
                        try { panel = PanelState.restore(source.get("panel"), loaded); }
                        catch (RuntimeException damaged) {
                            discardedStored = true;
                            loaded.keySet().removeIf(PanelState::scoped);
                        }
                    }
                } catch (RuntimeException e) {
                    discardedStored = true;
                    backupCorrupt(file);
                    loaded = new LinkedHashMap<>();
                    remapped[0] = true;
                }
                chips = loaded;
                if (remapped[0]) {
                    try {
                        save(chips);
                    } catch (Api.Failure ignored) {
                        // Preserve valid loaded chips in memory and leave the original file intact on
                        // disk when migration persistence fails, so it retries on the next write/restart.
                    }
                }
            }
        }
    }

    private static void backupCorrupt(File src) {
        try {
            File backup = new File(src.getParentFile(), src.getName() + ".corrupt");
            Files.copy(src.toPath(), backup.toPath(), StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException ignored) { /* best-effort recovery backup */ }
    }

    boolean discardedStored() { return discardedStored; }

    /** Told after each stored change, on the writer's thread and inside this lock: only hand work to another thread. */
    synchronized void onChanged(Runnable listener) { changed = listener; }

    private static Api.Failure storeFailed() { return new Api.Failure(500, "store failed"); }

    static void checkId(String id) { if (!CardSpec.key(id)) throw CardSpec.bad("id"); }

    private Map<String, ChipSpec> live() {
        Map<String, ChipSpec> result = new LinkedHashMap<>(chips);
        long now = clock.getAsLong() / 1000;
        result.values().removeIf(c -> c.expiresAt != 0 && c.expiresAt <= now);
        return result;
    }

    private Map<String, ChipSpec> parse(Map<String, Object> doc, boolean stored) {
        return parse(doc, stored, null);
    }

    private Map<String, ChipSpec> parse(Map<String, Object> doc, boolean stored, boolean[] remapped) {
        Object rows = doc.get("chips");
        if (!(rows instanceof List)) throw CardSpec.bad("chip");
        Map<String, ChipSpec> result = new LinkedHashMap<>();
        for (Object item : (List<?>) rows) {
            try {
                Map<String, Object> row = CardSpec.object(item, "chip");
                if (stored) {
                    Map<String, Object> copy = null;
                    if (row.get("look") instanceof String) {
                        String original = (String) row.get("look");
                        String mapped = remapLook.apply(original);
                        if (!original.equals(mapped)) {
                            copy = new LinkedHashMap<>(row);
                            copy.put("look", mapped);
                        }
                    }
                    if ("quickbar".equals(row.get("variant"))) {
                        if (copy == null) copy = new LinkedHashMap<>(row);
                        copy.put("variant", "quick_control");
                    }
                    if (copy != null) {
                        row = copy;
                        if (remapped != null) remapped[0] = true;
                    }
                } else {
                    row = applyExternalAlias(row);
                }
                Object id = row.get("id");
                if (!CardSpec.key(id) || result.containsKey(id)) throw CardSpec.bad("chip");
                ChipSpec parsed = ChipSpec.parse((String) id, row, clock.getAsLong() / 1000, stored, knownLook);
                if (stored && quickControl(parsed) && row.get("local_owner") instanceof String
                        && ((String)row.get("local_owner")).matches("[a-f0-9]{16}")) parsed.quickOwner = (String)row.get("local_owner");
                result.put((String)id, parsed);
            } catch (RuntimeException e) {
                if (!stored) throw e;
                discardedStored = true;
                if (remapped != null) remapped[0] = true;
            }
        }
        return result;
    }

    /** Status chips a TV keeps, whatever its Quick Controls use. */
    static final int STATUS_CHIP_LIMIT = 12;
    /** Protocol ceiling for chips with source quick_controls. */
    static final int QUICK_CONTROL_CHIP_LIMIT = 10;

    private void save(Map<String, ChipSpec> next) { save(next, panel); }

    private void save(Map<String, ChipSpec> next, Map<String,Object> meta) {
        int quickControls = countQuickControls(next);
        if (next.size() - quickControls > STATUS_CHIP_LIMIT || quickControls > QUICK_CONTROL_CHIP_LIMIT)
            throw new Api.Failure(409, "too many chips");
        List<Map<String, Object>> rows = new ArrayList<>();
        for (ChipSpec chip : next.values()) {
            Map<String,Object> row = chip.row();
            if (chip.quickOwner != null) row.put("local_owner", chip.quickOwner);
            rows.add(row);
        }
        Map<String,Object> document = Json.fields("chips", rows);
        if (((Number)meta.get("revision")).intValue() > 0) document.put("panel", meta);
        File tmp = new File(file.getParentFile(), ".chips.tmp");
        try {
            Files.write(tmp.toPath(), Json.stringify(document).getBytes(StandardCharsets.UTF_8));
            Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) { throw storeFailed(); }
        finally { tmp.delete(); }
        use(next, meta);
    }

    /** Every writer ends here. The listener hears of it last, when the board already answers with the new rows. */
    private void use(Map<String, ChipSpec> next, Map<String,Object> meta) {
        boolean same = meta == panel && sameRows(chips, next);
        chips = next;
        panel = meta;
        if (!same) changed.run();
    }

    private static boolean sameRows(Map<String, ChipSpec> before, Map<String, ChipSpec> after) {
        if (before.size() != after.size()) return false;
        Iterator<ChipSpec> old = before.values().iterator();
        for (ChipSpec chip : after.values()) {
            ChipSpec was = old.next();
            if (chip != was && !chip.row().equals(was.row())) return false;
        }
        return true;
    }

    synchronized Map<String,Object> panel() { return panel; }

    // The same rename commits the active pointer, revision, owned controls and whitelisted dock.
    synchronized void commitPanel(Map<String,Object> meta, List<?> rows, boolean revoked) {
        Map<String,ChipSpec> next = live();
        if (rows != null) {
            String owner = (String)panel.get("owner");
            next.values().removeIf(c -> quickControl(c) && owner.equals(c.quickOwner)
                    && (PanelState.owns(panel, c.id) || !meta.get("owner").equals("") && c.id.startsWith("qc_")));
            Map<String,ChipSpec> added = parse(Json.fields("chips", rows), false);
            for (ChipSpec item : added.values()) {
                if (next.containsKey(item.id)) throw PanelState.conflict();
                item.quickOwner = (String)meta.get("owner");
                next.put(item.id, item);
            }
        }
        try { save(next, meta); }
        catch (Api.Failure failure) {
            if (!revoked) throw failure;
            // Revocation takes effect now. The next write repairs storage.
            use(next, meta);
        }
    }

    synchronized void setEntitlements(Entitlements entitlements) {
        this.entitlements = entitlements == null ? Entitlements.memory(true) : entitlements;
    }

    private void enforceProChip(ChipSpec chip) {
        if (entitlements.isPro()) return;
        if ("quick_control".equals(chip.variant)) entitlements.requirePro("Quick Controls cards");
        if (chip.button != null && Boolean.TRUE.equals(chip.button.get("step"))) {
            entitlements.requirePro("live dimmer and thermostat stepping");
        }
        if (chip.button != null && Boolean.TRUE.equals(chip.button.get("alt"))) {
            entitlements.requirePro("a second pair of remote arrows on one tile");
        }
        if (chip.picture != null) entitlements.requirePro("tile pictures");
        if (chip.graph != null) entitlements.requirePro("sensor graphs");
        if (Entitlements.isProBuiltinLook(chip.look)) {
            entitlements.requirePro("the " + chip.look + " look");
        }
        entitlements.enforceStyle(null, chip.style, "advanced chip visual effects");
    }

    private static boolean quickControl(ChipSpec chip) {
        return chip != null && "quick_controls".equals(chip.source);
    }

    private static int countQuickControls(Map<String, ChipSpec> board) {
        int count = 0;
        for (ChipSpec c : board.values()) if (quickControl(c)) count++;
        return count;
    }

    private static boolean control(ChipSpec c) { return "control".equals(c.kind); }

    private void checkBudget(Map<String,ChipSpec> previous, Map<String,ChipSpec> next,
            Predicate<ChipSpec> counts, int limit, String feature) {
        long proposed = next.values().stream().filter(counts).count();
        if (proposed <= limit || proposed < previous.values().stream().filter(counts).count()) return;
        // A downgraded board must still permit unrelated changes and removal of excess rows.
        List<ChipSpec> active = available(previous);
        List<ChipSpec> proposedActive = available(next);
        for (ChipSpec item : next.values()) {
            if (!counts.test(item)) continue;
            ChipSpec old = previous.get(item.id);
            if (old == null || !counts.test(old) || active.contains(old) != proposedActive.contains(item)
                    || (!active.contains(old) && !item.row().equals(old.row()))) {
                entitlements.requirePro(feature);
                return;
            }
        }
    }

    private void saveChecked(Map<String,ChipSpec> current, Map<String,ChipSpec> next) {
        synchronized (entitlements) {
            if (!entitlements.isPro()) {
                int limit = entitlements.policy.controls();
                String reason = "more than " + limit + " quick controls";
                checkBudget(current, next, ChipBoard::quickControl, limit, reason);
                checkBudget(current, next, ChipBoard::control, limit, reason);
                if (!entitlements.policy.existing)
                    checkBudget(current, next, c -> !quickControl(c), 3, "more than three status chips");
                for (ChipSpec item : next.values()) {
                    ChipSpec old = current.get(item.id);
                    if (old == null || !old.row().equals(item.row())) enforceProChip(item);
                }
            }
            save(next);
        }
    }

    /** Decide visibility in configured order before the normal newest-first display sort. */
    private List<ChipSpec> available(Map<String,ChipSpec> live) {
        List<ChipSpec> result = new ArrayList<>(live.values());
        if (entitlements.isPro()) return result;
        List<ChipSpec> ordered = new ArrayList<>(result);
        ordered.sort(Comparator.comparing(c -> c.order, Comparator.nullsLast(Comparator.naturalOrder())));
        int status = entitlements.policy.chips(), quick = entitlements.policy.controls(), buttons = quick;
        for (ChipSpec c : ordered) {
            boolean q = quickControl(c);
            if ((q ? quick : status) == 0 || (control(c) && buttons == 0)) {
                result.remove(c);
                continue;
            }
            if (q) quick--; else status--;
            if (control(c)) buttons--;
        }
        return result;
    }

    private Map<String, Object> applyExternalAlias(Map<String, Object> doc) {
        Object look = doc.get("look");
        if (!(look instanceof String)) return doc;
        String mapped = externalAlias.apply((String) look);
        if (mapped == null || mapped.equals(look)) return doc;
        Map<String, Object> copy = new LinkedHashMap<>(doc);
        copy.put("look", mapped);
        return copy;
    }

    synchronized void put(String id, Map<String, Object> doc) { put(id, doc, null); }

    synchronized void put(String id, Map<String,Object> doc, String actor) {
        checkId(id);
        if (PanelState.scoped(id)) {
            if (!PanelState.owns(panel, id)) throw PanelState.conflict();
            if (!panel.get("owner").equals(actor)) throw PanelState.denied();
            PanelState.validateRow(doc, id, ((Number)panel.get("generation")).intValue());
        }
        ChipSpec chip = ChipSpec.parse(id, applyExternalAlias(doc), clock.getAsLong() / 1000, false, knownLook);
        if (quickControl(chip)) chip.quickOwner = actor;
        enforceProChip(chip);
        Map<String, ChipSpec> current = live();
        Map<String, ChipSpec> next = new LinkedHashMap<>(current);
        // Renewing a reminder lease preserves its place while still invalidating any armed press.
        ChipSpec previous = next.get(id);
        if (previous != null && available(current).size() == current.size() && (!previous.text.equals(chip.text)
                || !java.util.Objects.equals(previous.occurrence, chip.occurrence))) next.remove(id);
        next.put(id, chip);
        saveChecked(current, next);
    }

    synchronized void replace(Map<String, Object> doc) {
        Map<String, ChipSpec> current = live();
        Map<String, ChipSpec> next = parse(doc, false);
        for (String id : next.keySet()) if (PanelState.scoped(id)) throw PanelState.conflict();
        for (ChipSpec prior : current.values()) if (PanelState.owns(panel, prior.id)) next.put(prior.id, prior);
        saveChecked(current, next);
    }

    synchronized boolean delete(String id) {
        checkId(id);
        if (PanelState.owns(panel, id)) throw PanelState.conflict();
        Map<String, ChipSpec> next = live();
        boolean found = next.remove(id) != null;
        if (next.size() != chips.size()) save(next);
        return found;
    }

    /** Capture the actual stored instance on key-down. A later upsert can reuse even an identical ID and label. */
    synchronized ChipSpec capture(Map<String,Object> displayed) {
        ChipSpec chip = chips.get(displayed.get("id"));
        return chip != null && chip.button != null && chip.row().equals(displayed)
                && available(live()).contains(chip) ? chip : null;
    }

    synchronized boolean press(ChipSpec selected, EventLog events) {
        if (selected == null || selected.button == null) return false;
        return pressAction(selected, (String) selected.button.get("id"), Boolean.TRUE.equals(selected.button.get("keep")), events);
    }

    synchronized boolean step(ChipSpec selected, boolean up, EventLog events) {
        if (!entitlements.isPro()) return false;
        if (selected == null || selected.button == null || !Boolean.TRUE.equals(selected.button.get("step"))) return false;
        return pressAction(selected, up ? "step_up" : "step_down", true, events);
    }

    /** The second pair of arrows on a held tile, such as next track or HVAC mode. */
    synchronized boolean alt(ChipSpec selected, boolean up, EventLog events) {
        if (!entitlements.isPro()) return false;
        if (selected == null || selected.button == null || !Boolean.TRUE.equals(selected.button.get("alt"))) return false;
        return pressAction(selected, up ? "alt_up" : "alt_down", true, events);
    }

    private boolean pressAction(ChipSpec selected, String buttonId, boolean keep, EventLog events) {
        if (selected == null || selected.button == null || chips.get(selected.id) != selected || !available(live()).contains(selected)
                || selected.expiresAt != 0 && selected.expiresAt <= clock.getAsLong() / 1000) return false;
        if (!keep && !delete(selected.id)) return false;
        Map<String,Object> fields = Json.fields("id", selected.id, "button", buttonId);
        if (selected.occurrence != null) fields.put("occurrence", selected.occurrence);
        if (PanelState.owns(panel, selected.id)) {
            fields.put("generation", panel.get("generation"));
            events.add("chip.button", fields, panel.get("owner"));
        } else events.add("chip.button", fields);
        return true;
    }

    synchronized List<Map<String, Object>> rows() { return rows(true); }

    synchronized List<Map<String, Object>> storedRows() { return rows(false); }

    private List<Map<String,Object>> rows(boolean visibleOnly) {
        Map<String, ChipSpec> next = live();
        if (next.size() != chips.size()) save(next);
        List<ChipSpec> sorted = visibleOnly ? available(next) : new ArrayList<>(next.values());
        Collections.reverse(sorted);
        sorted.sort((a, b) -> {
            int p = Boolean.compare(!a.priority.equals("high"), !b.priority.equals("high"));
            if (p != 0) return p;
            if (a.order != null && b.order != null) return Integer.compare(a.order, b.order);
            if (a.order != null) return -1;
            if (b.order != null) return 1;
            return 0;
        });
        List<Map<String, Object>> rows = new ArrayList<>();
        for (ChipSpec chip : sorted) rows.add(chip.row());
        return rows;
    }
}
