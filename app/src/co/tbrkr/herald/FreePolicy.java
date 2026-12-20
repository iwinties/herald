package co.tbrkr.herald;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.List;
import java.util.Map;

/** Private, installation-local baseline. A license can change the effective limits but never this record. */
final class FreePolicy {
    static final FreePolicy EXISTING = new FreePolicy(true, false);
    static final FreePolicy CURRENT = new FreePolicy(false, false);
    static final String FILENAME = "free-policy-v1.json";

    final boolean existing;
    final boolean repair;

    private FreePolicy(boolean existing, boolean repair) {
        this.existing = existing;
        this.repair = repair;
    }

    int buttons() { return existing ? 4 : 2; }
    int controls() { return existing ? 3 : 2; }
    int looks() { return existing ? 32 : 3; }
    int chips() { return existing ? 12 : 3; }
    int replies(boolean paid) { return existing || paid ? 4 : 2; }

    Map<String,Object> allowances(boolean paid) {
        boolean wide = paid || existing;
        return Json.fields("baseline", existing ? "existing" : "current",
                "status_chips", paid ? 12 : chips(), "quick_controls", paid ? 10 : controls(),
                "custom_looks", paid ? 32 : looks(), "card_buttons", paid ? 6 : buttons(),
                "phone_replies", replies(paid), "wall_cells", wide ? 9 : 4,
                "rotation", wide, "timed_pages", wide, "preload_all", wide, "panels", paid ? 8 : 1);
    }

    interface Store {
        String read() throws IOException;
        void commit(String marker) throws IOException;
    }
    interface Probe { boolean initialized() throws IOException; }

    static Store disk(File directory) {
        return disk(directory, FILENAME, 256);
    }

    static Store disk(File directory, String filename, int limit) {
        return new Store() {
            final File marker = new File(directory, filename);
            public String read() throws IOException {
                if (Files.notExists(marker.toPath())) return null;
                if (Files.size(marker.toPath()) > limit) throw new IOException("Invalid local record");
                return new String(Files.readAllBytes(marker.toPath()), StandardCharsets.UTF_8);
            }
            public void commit(String value) throws IOException {
                File temp = File.createTempFile(".policy-", ".tmp", directory);
                try {
                    try (FileOutputStream out = new FileOutputStream(temp)) {
                        out.write(value.getBytes(StandardCharsets.UTF_8));
                        out.getFD().sync();
                    }
                    Files.move(temp.toPath(), marker.toPath(), StandardCopyOption.ATOMIC_MOVE);
                } finally { temp.delete(); }
            }
        };
    }

    private String marker() {
        return Json.stringify(Json.fields("v", 1, "baseline", existing ? "existing" : "current"));
    }

    static synchronized FreePolicy resolve(Store store, Probe probe, FreePolicy verified) throws IOException {
        try {
            String value = store.read();
            if (value == null) {
                FreePolicy first = verified != null ? verified : probe.initialized() ? EXISTING : CURRENT;
                store.commit(first.marker());
                value = store.read();
                if (!first.marker().equals(value)) throw new IOException("Allowance write failed");
            }
            if (CURRENT.marker().equals(value)) return CURRENT;
            if (EXISTING.marker().equals(value)) return EXISTING;
            throw new IOException("Unknown allowance record");
        } catch (IOException unavailable) {
            if (verified != null) return new FreePolicy(verified.existing, true);
            if (probe.initialized()) return new FreePolicy(true, true);
            throw unavailable; // No first identity until the baseline is durable.
        }
    }

    /** Validate fallback evidence without repairing or writing any pre-upgrade store. */
    static boolean initialized(String id, String auth, String settings, File chips) throws IOException {
        if (id != null && id.matches("(?i)[a-f0-9]{8}(-[a-f0-9]{4}){3}-[a-f0-9]{12}")) return true;
        if (auth != null) {
            try {
                if (!Auth.fromJson(auth, null, null, System::currentTimeMillis, null).clients().isEmpty()) return true;
            } catch (RuntimeException invalid) { /* Inspect the other stores. */ }
        }
        if (settings != null) {
            try {
                Settings previous = new Settings("Herald", settings, null, null);
                if (!previous.discardedStored() && previous.revision() > 0) return true;
            } catch (RuntimeException invalid) { /* A malformed document proves nothing. */ }
        }
        if (Files.notExists(chips.toPath())) return false;
        if (Files.size(chips.toPath()) > 1572864) throw new IOException("Unreadable stored chips");
        String text = new String(Files.readAllBytes(chips.toPath()), StandardCharsets.UTF_8);
        try {
            Object rows = Json.parse(text).get("chips");
            if (rows instanceof List) for (Object row : (List<?>) rows) {
                Map<String,Object> item = CardSpec.object(row, "chip");
                if (!CardSpec.key(item.get("id"))) continue;
                ChipSpec.parse((String)item.get("id"), item, 0L, true, key -> true);
                return true;
            }
        } catch (RuntimeException invalid) { /* No valid old data. */ }
        return false;
    }
}
