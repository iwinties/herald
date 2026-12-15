package co.tbrkr.herald;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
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
                    loaded = parse(Json.parse(json), true, remapped);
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
                result.put((String) id, ChipSpec.parse((String) id, row, clock.getAsLong() / 1000, stored, knownLook));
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
    /** Quick Controls chips (source quick_controls) a TV keeps with Pro; Free stops at FREE_QUICK_CONTROLS_LIMIT. */
    static final int QUICK_CONTROL_CHIP_LIMIT = 10;

    private void save(Map<String, ChipSpec> next) {
        int quickControls = countQuickControls(next);
        if (next.size() - quickControls > STATUS_CHIP_LIMIT || quickControls > QUICK_CONTROL_CHIP_LIMIT)
            throw new Api.Failure(409, "too many chips");
        List<Map<String, Object>> rows = new ArrayList<>();
        for (ChipSpec chip : next.values()) rows.add(chip.row());
        File tmp = new File(file.getParentFile(), ".chips.tmp");
        try {
            Files.write(tmp.toPath(), Json.stringify(Json.fields("chips", rows)).getBytes(StandardCharsets.UTF_8));
            Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) { throw storeFailed(); }
        finally { tmp.delete(); }
        chips = next;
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

    /** Free keeps the integration's three Quick Controls; the marker never buys more without Pro. */
    private void enforceProQuickControlCount(Map<String, ChipSpec> previous, Map<String, ChipSpec> next, ChipSpec incoming) {
        if (entitlements.isPro()) return;
        int nextCount = countQuickControls(next);
        if (nextCount <= Entitlements.FREE_QUICK_CONTROLS_LIMIT) return;
        // As with controls: an over-limit board (after Pro -> Free) never blocks status chips or a write that lowers the count.
        if (incoming != null && !quickControl(incoming)) return;
        if (nextCount < countQuickControls(previous)) return;
        entitlements.requirePro("more than " + Entitlements.FREE_QUICK_CONTROLS_LIMIT + " quick controls");
    }

    private static int countControls(Map<String, ChipSpec> board) {
        int controls = 0;
        for (ChipSpec c : board.values()) {
            if ("control".equals(c.kind)) controls++;
        }
        return controls;
    }

    private void enforceProControlCount(Map<String, ChipSpec> previous, Map<String, ChipSpec> next, ChipSpec incoming) {
        if (entitlements.isPro()) return;
        int nextControls = countControls(next);
        if (nextControls <= Entitlements.FREE_QUICK_CONTROLS_LIMIT) return;
        // On an already over-limit board (e.g., after Pro -> Free downgrade), never block unrelated
        // non-control chips (reminders/status), and allow any write that reduces the control count.
        if (incoming != null && !"control".equals(incoming.kind)) return;
        if (nextControls < countControls(previous)) return;
        entitlements.requirePro("more than " + Entitlements.FREE_QUICK_CONTROLS_LIMIT + " quick controls");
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

    synchronized void put(String id, Map<String, Object> doc) {
        checkId(id);
        ChipSpec chip = ChipSpec.parse(id, applyExternalAlias(doc), clock.getAsLong() / 1000, false, knownLook);
        enforceProChip(chip);
        Map<String, ChipSpec> current = live();
        Map<String, ChipSpec> next = new LinkedHashMap<>(current);
        // Renewing a reminder lease preserves its place while still invalidating any armed press.
        ChipSpec previous = next.get(id);
        if (previous != null && (!previous.text.equals(chip.text)
                || !java.util.Objects.equals(previous.occurrence, chip.occurrence))) next.remove(id);
        next.put(id, chip);
        enforceProControlCount(current, next, chip);
        enforceProQuickControlCount(current, next, chip);
        save(next);
    }

    synchronized void replace(Map<String, Object> doc) {
        Map<String, ChipSpec> current = live();
        Map<String, ChipSpec> next = parse(doc, false);
        for (ChipSpec chip : next.values()) enforceProChip(chip);
        enforceProControlCount(current, next, null);
        enforceProQuickControlCount(current, next, null);
        save(next);
    }

    synchronized boolean delete(String id) {
        checkId(id);
        Map<String, ChipSpec> next = live();
        boolean found = next.remove(id) != null;
        if (next.size() != chips.size()) save(next);
        return found;
    }

    /** Capture the actual stored instance on key-down. A later upsert can reuse even an identical ID and label. */
    synchronized ChipSpec capture(Map<String,Object> displayed) {
        ChipSpec chip = chips.get(displayed.get("id"));
        return chip != null && chip.button != null && chip.row().equals(displayed) ? chip : null;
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
        if (selected == null || selected.button == null || chips.get(selected.id) != selected
                || selected.expiresAt != 0 && selected.expiresAt <= clock.getAsLong() / 1000) return false;
        if (!keep && !delete(selected.id)) return false;
        Map<String,Object> fields = Json.fields("id", selected.id, "button", buttonId);
        if (selected.occurrence != null) fields.put("occurrence", selected.occurrence);
        events.add("chip.button", fields);
        return true;
    }

    synchronized List<Map<String, Object>> rows() {
        Map<String, ChipSpec> next = live();
        if (next.size() != chips.size()) save(next);
        List<ChipSpec> sorted = new ArrayList<>(next.values());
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
