package co.tbrkr.herald;

import java.net.URI;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/** Owner-managed sources, deliberately separate from settings, snapshots and discovery. */
final class CameraProfiles {
    static final int LIMIT = 16;
    private final Consumer<String> save;
    private volatile Consumer<String> onRemoved;
    private Map<String, Profile> profiles = new LinkedHashMap<>();

    static final class Profile {
        final String id, name, kind;
        private final String source;

        Profile(String id, Map<?,?> doc) {
            this.id = Companion.key(id);
            String label = Companion.text(doc, "name", 48).trim();
            if (label.isEmpty() || label.contains("://") || label.indexOf('@') >= 0
                    || label.codePoints().anyMatch(Character::isISOControl)) throw CardSpec.bad("camera name");
            name = label;
            String k = null;
            for (String field : new String[]{"url","whep","mjpeg","snapshot"})
                if (doc.containsKey(field)) k = field;
            if (k == null || doc.size() != 2) throw CardSpec.bad("camera");
            kind = k;
            source = Companion.text(doc, k, 2048);
            try {
                URI uri = URI.create(source);
                boolean rtsp = "rtsp".equalsIgnoreCase(uri.getScheme()) || "rtsps".equalsIgnoreCase(uri.getScheme());
                boolean http = "http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme());
                if (uri.getHost() == null || !(http || rtsp && kind.equals("url")) || uri.getFragment() != null
                        || uri.getPort() > 65535 || uri.getPort() == 0) throw CardSpec.bad("camera source");
            } catch (IllegalArgumentException invalid) {
                throw CardSpec.bad("camera source");
            }
        }

        Map<String,Object> summary() { return Json.fields("id", id, "name", name); }
        Map<String,Object> detail() { return Json.fields("id", id, "name", name, "kind", kind, "source", source); }
        Map<String,Object> video() { return Json.fields(kind, source, "muted", true); }
        /** Ephemeral monitor stream entry for named tours; never logged or persisted. */
        Map<String,Object> tourStream() { return Json.fields("name", name, kind, source, "muted", true); }
    }

    CameraProfiles(String saved, Consumer<String> save) {
        this.save = save;
        if (saved == null) return;
        try {
            Map<String,Object> doc = Json.parse(saved);
            if (doc.size() > LIMIT) return;
            for (Map.Entry<String,Object> e : doc.entrySet()) {
                if (!(e.getValue() instanceof Map)) throw CardSpec.bad("camera");
                profiles.put(e.getKey(), new Profile(e.getKey(), (Map<?,?>)e.getValue()));
            }
        } catch (Api.Failure | IllegalArgumentException corrupt) {
            // Never include a URL in diagnostics. Unreadable data cannot enable a camera.
            profiles.clear();
        }
    }

    synchronized List<Map<String,Object>> summaries() {
        List<Map<String,Object>> rows = new ArrayList<>();
        for (Profile p : profiles.values()) rows.add(p.summary());
        return rows;
    }

    synchronized List<Map<String,Object>> details() {
        List<Map<String,Object>> rows = new ArrayList<>();
        for (Profile p : profiles.values()) rows.add(p.detail());
        return rows;
    }

    /** Where the saved cameras are. Addresses only, without the rest of their URLs. */
    synchronized List<String> hosts() {
        List<String> hosts = new ArrayList<>();
        for (Profile p : profiles.values()) hosts.add(URI.create(p.source).getHost());
        return hosts;
    }

    void setOnRemoved(Consumer<String> listener) {
        onRemoved = listener;
    }

    synchronized boolean has(String key) {
        return profiles.containsKey(key);
    }

    synchronized Profile find(String key) {
        return profiles.get(key);
    }

    synchronized Profile get(String key) {
        Profile profile = profiles.get(key);
        if (profile == null) throw new Api.Failure(404, "unknown camera");
        return profile;
    }

    synchronized Profile put(String key, Map<String,Object> doc) {
        Profile profile = new Profile(key, doc);
        if (!profiles.containsKey(key) && profiles.size() >= LIMIT) throw new Api.Failure(409, "too many cameras");
        Map<String,Profile> next = new LinkedHashMap<>(profiles);
        next.put(key, profile);
        commit(next);
        return profile;
    }

    void remove(String key) {
        synchronized (this) {
            get(key);
            Map<String,Profile> next = new LinkedHashMap<>(profiles);
            next.remove(key);
            commit(next);
        }
        Consumer<String> listener = onRemoved;
        if (listener != null) listener.accept(key);
    }

    private void commit(Map<String, Profile> next) {
        Map<String,Object> doc = new LinkedHashMap<>();
        for (Profile profile : next.values())
            doc.put(profile.id, Json.fields("name", profile.name, profile.kind, profile.source));
        save.accept(Json.stringify(doc));
        profiles = next;
    }
}
