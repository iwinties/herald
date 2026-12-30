package co.tbrkr.herald;

import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.temporal.WeekFields;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * Optional, off-by-default anonymous usage milestone and monthly-feature reporter (Phases 3-4).
 *
 * <p>Persists a small bounded record locally in {@code usage-v1.json}. Never sends device IDs,
 * license keys, pairing tokens, notification text, camera URLs, or exact TV models. When disabled
 * (the default), makes zero network requests.
 */
final class UsageReporter {
    static final String FILENAME = "usage-v1.json";
    static final long DAY = 86400L;
    private static final long MIN = 1704067200L, MAX = 4102444800L;
    private static final int TIMEOUT_MS = 4000;

    static final Set<String> ALLOWED_MANUFACTURERS = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            "google", "amazon", "nvidia", "onn", "sony", "hisense", "tcl",
            "xiaomi", "philips", "samsung", "lg", "mecool", "thomson", "homatics", "other")));

    static final Set<String> ALLOWED_FEATURES = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            "camera_alert", "camera_wall", "tts_announce", "quick_controls", "remote_keys",
            "timers", "phone_forward", "card_reply", "custom_look", "companion_pair",
            "viewing_modes", "camera_tour", "mqtt_ntfy", "ancs_ble")));

    static final Set<String> ALLOWED_EDITIONS = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            "standard", "remote_shortcut", "play")));

    static final Set<String> ALLOWED_PAIRING = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            "none", "ha", "companion", "both", "standalone")));

    static final Set<String> ALLOWED_CAMERA = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            "webrtc", "rtsp", "mjpeg", "none")));

    interface Sender {
        void send(String jsonBody);
    }

    static final class Snapshot {
        final String platform;
        final String version;
        final String edition;
        final String tier;
        final String osMajor;
        final String manufacturer;
        final String pairingMode;
        final String cameraCapability;

        Snapshot(String platform, String version, String edition, String tier,
                 String osMajor, String manufacturer, String pairingMode, String cameraCapability) {
            this.platform = "fire_tv".equals(platform) ? "fire_tv" : "android_tv";
            this.version = validVersion(version) ? version : "0.0.0";
            this.edition = ALLOWED_EDITIONS.contains(edition) ? edition : "standard";
            this.tier = "pro".equals(tier) ? "pro" : "free";
            this.osMajor = validOsMajor(osMajor) ? osMajor : null;
            this.manufacturer = normalizeManufacturer(manufacturer);
            this.pairingMode = ALLOWED_PAIRING.contains(pairingMode) ? pairingMode : "none";
            this.cameraCapability = ALLOWED_CAMERA.contains(cameraCapability) ? cameraCapability : "none";
        }
    }

    private final FreePolicy.Store store;
    private final Sender sender;
    private boolean enabled;
    private boolean setupSent;
    private boolean firstDeliverySent;
    private boolean retained7dSent;
    private boolean retained30dSent;
    private long firstUseSec;
    private String lastVersion = "";
    private String lastWeek = "";
    private String lastMonth = "";
    private String featureMonth = "";
    private final TreeSet<String> usedFeatures = new TreeSet<>();
    private final TreeSet<String> reportedFeatures = new TreeSet<>();

    static UsageReporter open(File directory) {
        return new UsageReporter(FreePolicy.disk(directory, FILENAME, 2048), UsageReporter::postAsync);
    }

    UsageReporter(FreePolicy.Store store, Sender sender) {
        this.store = store;
        this.sender = sender;
        load();
    }

    private void load() {
        try {
            String raw = store.read();
            if (raw == null) return;
            Map<String, Object> m = Json.parse(raw);
            enabled = Boolean.TRUE.equals(m.get("enabled"));
            setupSent = Boolean.TRUE.equals(m.get("setup_sent"));
            firstDeliverySent = Boolean.TRUE.equals(m.get("first_delivery_sent"));
            retained7dSent = Boolean.TRUE.equals(m.get("retained_7d_sent"));
            retained30dSent = Boolean.TRUE.equals(m.get("retained_30d_sent"));
            Object fu = m.get("first_use_s");
            if (fu instanceof Number) {
                long v = ((Number) fu).longValue();
                if (v == 0 || validTime(v)) firstUseSec = v;
            }
            lastVersion = asStr(m.get("last_version"));
            lastWeek = asStr(m.get("last_week"));
            lastMonth = asStr(m.get("last_month"));
            featureMonth = asStr(m.get("feature_month"));
            loadFeatures(m.get("used_features"), usedFeatures);
            loadFeatures(m.get("reported_features"), reportedFeatures);
        } catch (IOException | RuntimeException ignored) {
            enabled = false;
        }
    }

    private static void loadFeatures(Object raw, Set<String> target) {
        if (!(raw instanceof List)) return;
        for (Object item : (List<?>) raw) {
            if (item instanceof String && ALLOWED_FEATURES.contains(item)) target.add((String) item);
        }
    }

    private static String asStr(Object o) { return o instanceof String ? (String) o : ""; }
    private static boolean validTime(long now) { return now >= MIN && now < MAX; }
    static boolean validVersion(String v) { return v != null && v.matches("\\d{1,3}\\.\\d{1,3}\\.\\d{1,3}"); }
    static boolean validOsMajor(String v) { return v != null && v.matches("(android|fireos)_\\d{1,2}"); }

    static String detectPlatform(boolean hasFireFeature, String manufacturer) {
        if (hasFireFeature) return "fire_tv";
        return manufacturer != null && manufacturer.toLowerCase(Locale.ROOT).contains("amazon") ? "fire_tv" : "android_tv";
    }

    static String normalizeManufacturer(String raw) {
        if (raw == null) return "other";
        String lower = raw.trim().toLowerCase(Locale.ROOT);
        if (lower.isEmpty()) return "other";
        if (ALLOWED_MANUFACTURERS.contains(lower)) return lower;
        if (lower.contains("google")) return "google";
        if (lower.contains("amazon")) return "amazon";
        if (lower.contains("nvidia")) return "nvidia";
        if (lower.contains("onn") || lower.contains("walmart")) return "onn";
        if (lower.contains("sony")) return "sony";
        if (lower.contains("hisense")) return "hisense";
        if (lower.contains("tcl")) return "tcl";
        if (lower.contains("xiaomi") || lower.contains("mi ")) return "xiaomi";
        if (lower.contains("philips") || lower.contains("tpv")) return "philips";
        if (lower.contains("samsung")) return "samsung";
        if (lower.contains("lg")) return "lg";
        if (lower.contains("mecool")) return "mecool";
        if (lower.contains("thomson")) return "thomson";
        if (lower.contains("homatics") || lower.contains("sei robotics")) return "homatics";
        return "other";
    }

    static String formatOsMajor(boolean fireTv, int sdkInt, String release) {
        if (fireTv) {
            return sdkInt >= 30 ? "fireos_8" : "fireos_7";
        }
        if (release != null) {
            String trimmed = release.trim();
            int dot = trimmed.indexOf('.');
            String head = dot > 0 ? trimmed.substring(0, dot) : trimmed;
            if (head.matches("\\d{1,2}")) return "android_" + head;
        }
        return null;
    }

    static String detectPairingMode(boolean hasHa, boolean hasCompanion, boolean hasStandalone) {
        if (hasHa && hasCompanion) return "both";
        if (hasHa) return "ha";
        if (hasCompanion) return "companion";
        if (hasStandalone) return "standalone";
        return "none";
    }

    static String utcMonth(long nowSec) {
        LocalDate d = Instant.ofEpochSecond(nowSec).atOffset(ZoneOffset.UTC).toLocalDate();
        return String.format(Locale.ROOT, "%04d-%02d", d.getYear(), d.getMonthValue());
    }

    static String utcIsoWeek(long nowSec) {
        LocalDate d = Instant.ofEpochSecond(nowSec).atOffset(ZoneOffset.UTC).toLocalDate();
        int week = d.get(WeekFields.ISO.weekOfWeekBasedYear());
        int year = d.get(WeekFields.ISO.weekBasedYear());
        return String.format(Locale.ROOT, "%04d-W%02d", year, week);
    }

    synchronized boolean isEnabled() {
        return enabled;
    }

    synchronized boolean setEnabled(boolean on, Snapshot snap, long nowSec) {
        if (enabled == on) return true;
        boolean prevEnabled = enabled;
        List<String> prevUsed = new ArrayList<>(usedFeatures);
        List<String> prevReported = new ArrayList<>(reportedFeatures);
        enabled = on;
        if (!on) {
            usedFeatures.clear();
            reportedFeatures.clear();
            if (!save()) {
                enabled = prevEnabled;
                usedFeatures.addAll(prevUsed);
                reportedFeatures.addAll(prevReported);
                return false;
            }
            return true;
        }
        if (!save()) {
            enabled = prevEnabled;
            return false;
        }
        if (snap != null && validTime(nowSec) && !setupSent) {
            boolean prevSetupSent = setupSent;
            String prevLastVersion = lastVersion;
            setupSent = true;
            lastVersion = snap.version;
            if (save()) sender.send(buildPayload("setup_complete", snap, Collections.emptyList()));
            else {
                setupSent = prevSetupSent;
                lastVersion = prevLastVersion;
            }
        }
        return true;
    }

    synchronized void recordSetupComplete(Snapshot snap, long nowSec) {
        if (!enabled || snap == null || !validTime(nowSec)) return;
        List<String> payloads = new ArrayList<>();
        boolean dirty = false;
        if (!setupSent) {
            setupSent = true;
            lastVersion = snap.version;
            dirty = true;
            payloads.add(buildPayload("setup_complete", snap, Collections.emptyList()));
        } else if (!lastVersion.isEmpty() && !lastVersion.equals(snap.version)) {
            lastVersion = snap.version;
            dirty = true;
            payloads.add(buildPayload("version_updated", snap, Collections.emptyList()));
        }
        if (dirty && save()) {
            for (String p : payloads) sender.send(p);
        }
    }

    synchronized void recordFeature(String feature, long nowSec) {
        if (!enabled || feature == null || !ALLOWED_FEATURES.contains(feature) || !validTime(nowSec)) return;
        String month = utcMonth(nowSec);
        rollMonth(month);
        if (usedFeatures.add(feature)) save();
    }

    synchronized void recordRealActivity(String feature, Snapshot snap, long nowSec) {
        if (!enabled || snap == null || !validTime(nowSec)) return;
        String month = utcMonth(nowSec);
        String week = utcIsoWeek(nowSec);
        boolean dirty = rollMonth(month);
        if (feature != null && ALLOWED_FEATURES.contains(feature) && usedFeatures.add(feature)) {
            dirty = true;
        }
        List<String> payloads = new ArrayList<>();
        if (!firstDeliverySent) {
            firstDeliverySent = true;
            if (firstUseSec == 0) firstUseSec = nowSec;
            dirty = true;
            payloads.add(buildPayload("first_delivery", snap, Collections.emptyList()));
        }
        if (!lastVersion.isEmpty() && !lastVersion.equals(snap.version)) {
            lastVersion = snap.version;
            dirty = true;
            payloads.add(buildPayload("version_updated", snap, Collections.emptyList()));
        } else if (lastVersion.isEmpty()) {
            lastVersion = snap.version;
            dirty = true;
        }
        if (firstUseSec > 0 && !retained7dSent && nowSec >= firstUseSec + 7 * DAY) {
            retained7dSent = true;
            dirty = true;
            payloads.add(buildPayload("retained_7d", snap, Collections.emptyList()));
        }
        if (firstUseSec > 0 && !retained30dSent && nowSec >= firstUseSec + 30 * DAY) {
            retained30dSent = true;
            dirty = true;
            payloads.add(buildPayload("retained_30d", snap, Collections.emptyList()));
        }
        if (!month.equals(lastMonth)) {
            lastMonth = month;
            List<String> delta = pendingMonthFeatures();
            reportedFeatures.addAll(delta);
            dirty = true;
            payloads.add(buildPayload("active_month", snap, delta));
        }
        if (!week.equals(lastWeek)) {
            lastWeek = week;
            List<String> delta = pendingMonthFeatures();
            reportedFeatures.addAll(delta);
            dirty = true;
            payloads.add(buildPayload("active_week", snap, delta));
        }
        if (dirty && save()) {
            for (String p : payloads) sender.send(p);
        }
    }

    private boolean rollMonth(String month) {
        if (month.equals(featureMonth)) return false;
        featureMonth = month;
        usedFeatures.clear();
        reportedFeatures.clear();
        return true;
    }

    private List<String> pendingMonthFeatures() {
        List<String> out = new ArrayList<>();
        for (String f : usedFeatures) {
            if (!reportedFeatures.contains(f)) out.add(f);
        }
        return out;
    }

    static String buildPayload(String event, Snapshot snap, List<String> features) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("v", 1);
        body.put("event", event);
        body.put("platform", snap.platform);
        body.put("version", snap.version);
        body.put("edition", snap.edition);
        body.put("tier", snap.tier);
        if ("setup_complete".equals(event) || "active_month".equals(event)) {
            if (snap.osMajor != null) body.put("os_major", snap.osMajor);
            body.put("manufacturer", snap.manufacturer);
            body.put("pairing_mode", snap.pairingMode);
            body.put("camera_capability", snap.cameraCapability);
        }
        if (features != null && !features.isEmpty()) {
            body.put("features", features);
        }
        return Json.stringify(body);
    }

    private boolean save() {
        try {
            Map<String, Object> rec = new LinkedHashMap<>();
            rec.put("enabled", enabled);
            rec.put("setup_sent", setupSent);
            rec.put("first_delivery_sent", firstDeliverySent);
            rec.put("retained_7d_sent", retained7dSent);
            rec.put("retained_30d_sent", retained30dSent);
            rec.put("first_use_s", firstUseSec);
            rec.put("last_version", lastVersion);
            rec.put("last_week", lastWeek);
            rec.put("last_month", lastMonth);
            rec.put("feature_month", featureMonth);
            rec.put("used_features", new ArrayList<>(usedFeatures));
            rec.put("reported_features", new ArrayList<>(reportedFeatures));
            store.commit(Json.stringify(rec));
            return true;
        } catch (IOException | RuntimeException ignored) {
            return false;
        }
    }

    private static void postAsync(String jsonBody) {
        if (jsonBody == null || jsonBody.isEmpty()) return;
        Thread t = new Thread(() -> {
            HttpURLConnection conn = null;
            try {
                URL url = new URL(Entitlements.PRO_BASE_URL + "/v1/usage");
                conn = (HttpURLConnection) url.openConnection();
                conn.setRequestMethod("POST");
                conn.setInstanceFollowRedirects(false);
                conn.setConnectTimeout(TIMEOUT_MS);
                conn.setReadTimeout(TIMEOUT_MS);
                conn.setDoOutput(true);
                conn.setRequestProperty("Content-Type", "application/json");
                conn.setRequestProperty("User-Agent", "Herald-TV");
                byte[] bytes = jsonBody.getBytes(StandardCharsets.UTF_8);
                conn.setFixedLengthStreamingMode(bytes.length);
                try (OutputStream out = conn.getOutputStream()) {
                    out.write(bytes);
                }
                conn.getResponseCode();
            } catch (IOException | RuntimeException ignored) {
                // Best-effort optional reporting; never retry or surface errors.
            } finally {
                if (conn != null) conn.disconnect();
            }
        }, "herald-usage");
        t.setDaemon(true);
        t.start();
    }
}
