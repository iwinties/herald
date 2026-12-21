package co.tbrkr.herald;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * Single source of truth for Herald Free vs. Pro feature entitlements.
 *
 * <p>Combines offline ECDSA P-256 household licenses (activated via QR phone checkout or Home Assistant)
 * with a clean hook for Google Play Billing ({@link #setPlayPro(boolean)}) when Play Store builds ship.
 */
final class Entitlements {
    /**
     * False for GitHub/direct APKs (shows QR phone activation). Set true via manifest meta-data
     * ({@code co.tbrkr.herald.PLAY_BUILD}) in Play Store AAB builds so external checkout links/QR
     * codes are omitted.
     */
    static final String PLAY_BUILD_META = "co.tbrkr.herald.PLAY_BUILD";
    private static volatile boolean playBuild = false;
    static final String PRO_BASE_URL = "https://herald.tbrkr.co";
    static final String PRO_PRICE = "$5.99";
    final FreePolicy policy;

    static boolean isPlayBuild() { return playBuild; }

    static void setPlayBuild(boolean value) { playBuild = value; }

    /** All 9 built-in Looks from 0.6.3 plus Cinema PiP (viewport) remain free forever. */
    static final Set<String> FREE_LOOKS = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            "classic", "glass", "minimal", "banner", "alert", "pill",
            "paper-note", "night-shift", "on-air", "viewport")));

    /** Only explicit changes from these defaults require Pro. Built-in Looks stay sparse. */
    private static final Map<String, Object> PRO_DEFAULTS;
    static {
        Map<String, Object> values = new java.util.LinkedHashMap<>(Style.VISUAL_PRIMITIVES_DEFAULTS);
        values.putAll(Style.TYPOGRAPHY_DEFAULTS);
        values.putAll(SurfaceDetails.DEFAULTS);
        values.putAll(SurfaceDetails.CARD);
        values.putAll(Style.MOTIF_DEFAULTS);
        PRO_DEFAULTS = Collections.unmodifiableMap(values);
    }
    static final Set<String> PRO_STYLE_KEYS = PRO_DEFAULTS.keySet();

    private final File file;
    private final File deactivatedFile;
    private final byte[] publicKey;
    private volatile Runnable onChange;
    private LicenseToken.Claim claim;
    private boolean playPro;
    private boolean deactivated;

    Entitlements(File file) {
        this(file, null);
    }

    Entitlements(File file, byte[] customPublicKey) {
        this(file, customPublicKey, FreePolicy.EXISTING);
    }

    Entitlements(File file, byte[] customPublicKey, FreePolicy policy) {
        this.policy = policy;
        this.file = file;
        this.deactivatedFile = file == null ? null : new File(file.getParentFile(), file.getName() + ".deactivated");
        this.publicKey = customPublicKey;
        load();
    }

    /** Test/helper constructor for an in-memory entitlement state with no disk backing. */
    static Entitlements memory(boolean pro) {
        return memory(pro, FreePolicy.EXISTING);
    }

    static Entitlements memory(boolean pro, FreePolicy policy) {
        Entitlements e = new Entitlements(null, null, policy);
        e.playPro = pro;
        return e;
    }

    void setOnChange(Runnable listener) {
        this.onChange = listener;
    }

    /** An unreadable or rejected token must never trigger an upgrade reminder. */
    synchronized boolean knownFree() {
        return !isPro() && (claim != null || file == null || java.nio.file.Files.notExists(file.toPath()));
    }

    synchronized boolean isPro() {
        if (playPro) return true;
        return claim != null && claim.isActive(System.currentTimeMillis() / 1000L);
    }

    /**
     * True while an active signed license also covers Herald Companion on phones. A Google Play purchase gets its
     * own signed token from Herald's service, so Play ownership without that token doesn't answer this.
     */
    synchronized boolean isCompanionPro() {
        return isPro() && claim != null && claim.isActive(System.currentTimeMillis() / 1000L) && claim.hasCompanionPro();
    }

    synchronized void setPlayPro(boolean owned) {
        boolean before = isPro();
        playPro = owned;
        if (before != isPro()) notifyChanged();
    }

    synchronized LicenseToken.Claim activate(String token) {
        LicenseToken.Claim verified = publicKey == null
                ? LicenseToken.verify(token)
                : LicenseToken.verify(token, publicKey, System.currentTimeMillis() / 1000L);
        if (verified == null) throw new Api.Failure(400, "invalid license");
        // Keep the better license already in use. This is a success for the caller, because Pro stays active.
        // Deactivating on the TV clears the claim first, so any license can be installed after that.
        if (claim != null && claim.isActive(System.currentTimeMillis() / 1000L) && !replaces(claim, verified)) {
            return claim;
        }
        boolean changed = claim == null || !verified.rawToken.equals(claim.rawToken);
        // Commit durable storage before mutating memory or notifying listeners.
        save(verified.rawToken);
        if (deactivatedFile != null && deactivatedFile.exists()) {
            deactivatedFile.delete();
        }
        claim = verified;
        deactivated = false;
        if (changed) notifyChanged();
        return verified;
    }

    /**
     * Whether a newly verified license may replace the active one. A permanent license never gives way to a
     * subscription or loses Companion Pro, and a renewed subscription never gives way to an older one.
     * {@code _token_should_replace} in the integration's pro.py follows the same rule.
     */
    private static boolean replaces(LicenseToken.Claim current, LicenseToken.Claim next) {
        if (current.expiresAt == null) {
            return next.expiresAt == null && (next.hasCompanionPro() || !current.hasCompanionPro());
        }
        return next.expiresAt == null
                || next.expiresAt >= current.expiresAt
                || (next.hasCompanionPro() && !current.hasCompanionPro());
    }

    synchronized boolean clearLicense() {
        boolean had = claim != null;
        if (file != null && file.exists() && !file.delete()) {
            throw new Api.Failure(500, "license store failed");
        }
        claim = null;
        deactivated = true;
        if (deactivatedFile != null) {
            try {
                File dir = deactivatedFile.getParentFile();
                if (dir != null) dir.mkdirs();
                try (FileOutputStream out = new FileOutputStream(deactivatedFile)) {
                    out.write("1\n".getBytes(StandardCharsets.UTF_8));
                    out.getFD().sync();
                }
            } catch (IOException ignored) { /* best effort opt-out marker */ }
        }
        if (had) notifyChanged();
        return had;
    }

    synchronized boolean isDeactivated() {
        return !isPro() && deactivated;
    }

    synchronized String rawToken() {
        if (claim == null || !claim.isActive(System.currentTimeMillis() / 1000L)) return null;
        return claim.rawToken;
    }

    synchronized Map<String, Object> status() {
        boolean active = isPro();
        String source = playPro ? "play" : (active ? "license" : "free");
        Map<String, Object> m = Json.fields(
                "pro", active,
                "companion_pro", isCompanionPro(),
                "source", source,
                "deactivated", !active && deactivated,
                "play_build", isPlayBuild());
        if (claim != null && claim.isActive(System.currentTimeMillis() / 1000L)) {
            m.put("id", claim.id);
            m.put("issued_at", claim.issuedAt);
            if (claim.expiresAt != null) m.put("expires_at", claim.expiresAt);
        }
        return m;
    }

    static boolean isFreeLook(String lookId) {
        return lookId == null || FREE_LOOKS.contains(lookId);
    }

    static boolean isProBuiltinLook(String lookId) {
        return lookId != null && Look.builtin(lookId) != null && !FREE_LOOKS.contains(lookId);
    }

    private static boolean same(Object a, Object b) {
        // Json reads numbers as doubles. Validated styles hold integers.
        if (a instanceof Number && b instanceof Number)
            return ((Number) a).doubleValue() == ((Number) b).doubleValue();
        return java.util.Objects.equals(a, b);
    }

    void enforceStyle(Map<String, Object> existing, Map<String, Object> next, String feature) {
        if (next == null || next.isEmpty() || isPro()) return;
        if ("edge_glow".equals(next.get("layout")) && (existing == null || !"edge_glow".equals(existing.get("layout"))))
            requirePro(feature);
        if (Style.proButton(next.get("button_style")) &&
                (existing == null || !same(existing.get("button_style"), next.get("button_style"))))
            requirePro("premium button styles");
        for (Map.Entry<String, Object> def : PRO_DEFAULTS.entrySet()) {
            String key = def.getKey();
            Object value = next.get(key);
            if (value == null || same(def.getValue(), value)) continue;
            if (existing != null && same(existing.get(key), value)) continue;
            requirePro(Style.TYPOGRAPHY_DEFAULTS.containsKey(key) ? "individual typography"
                    : Style.MOTIF_DEFAULTS.containsKey(key) ? "sculpted look motifs"
                    : SurfaceDetails.CARD.containsKey(key) ? "background effects"
                    : SurfaceDetails.DEFAULTS.containsKey(key) ? "patterns and stripes" : feature);
        }
    }

    // Render paid overrides at their default values on Free, without changing
    // stored settings. An included Look (e.g. Glass) keeps its native effects.
    static Map<String, Object> freeOverrides(Map<String, Object> style) {
        Map<String, Object> copy = null;
        for (Map.Entry<String, Object> e : style.entrySet()) {
            String key = e.getKey();
            Object reset = PRO_DEFAULTS.get(key);
            if ("button_style".equals(key) && Style.proButton(e.getValue())) reset = "solid";
            if ("layout".equals(key) && "edge_glow".equals(e.getValue())) reset = "card";
            if (reset == null || same(reset, e.getValue())) continue;
            if (copy == null) copy = new java.util.LinkedHashMap<>(style);
            copy.put(key, reset);
        }
        return copy == null ? style : copy;
    }

    static Map<String, Object> stripProStyleKeys(Map<String, Object> style) {
        java.util.LinkedHashMap<String, Object> cleaned = new java.util.LinkedHashMap<>();
        if (style == null) return cleaned;
        for (Map.Entry<String, Object> entry : style.entrySet()) {
            String key = entry.getKey();
            if (PRO_STYLE_KEYS.contains(key)) continue;
            if ("button_style".equals(key) && Style.proButton(entry.getValue())) continue;
            if ("layout".equals(key) && "edge_glow".equals(entry.getValue())) continue;
            cleaned.put(key, entry.getValue());
        }
        return cleaned;
    }

    synchronized void enforceMonitor(MonitorSpec monitor) {
        if (!policy.existing && !isPro()) {
            if ("rotate".equals(monitor.mode)) requirePro("automatic camera rotation");
            if (monitor.wall() && monitor.interval > 0) requirePro("automatic wall paging");
            if (monitor.wall() && Math.min(monitor.max, monitor.streams.size()) > 4)
                requirePro("more than four wall feeds");
            if ("all".equals(monitor.preload)) requirePro("preloading all cameras");
        }
        if (monitor.hasFeedButtons) requirePro("different buttons for each camera");
        for (CardSpec stream : monitor.streams) enforceCard(stream);
    }

    synchronized void enforceCard(CardSpec spec) {
        if (isPro() || spec == null) return;
        if (spec.deferred()) requirePro("deferred delivery");
        if (spec.replySession != null) requirePro("shared camera replies");
        int buttonCount = spec.buttons.size();
        if (spec.phoneReply) {
            buttonCount = 0;
            for (Map<String, Object> button : spec.buttons) {
                if ("event".equals(button.get("action"))) buttonCount++;
            }
        }
        if (buttonCount > policy.buttons())
            requirePro(policy.existing ? "more than four buttons" : "more than two buttons");
        if (!spec.metrics.isEmpty()) requirePro("metrics cards");
        if (spec.web != null) requirePro("web cards");
        if (isProBuiltinLook(spec.requestedLook)) requirePro("the " + spec.requestedLook + " look");
        enforceStyle(null, spec.requestedStyle, "advanced visual effects");
        if (spec.wall != null) {
            if (!policy.existing && spec.wall.size() > 4) requirePro("more than four wall feeds");
            for (CardSpec cell : spec.wall) enforceCard(cell);
        }
    }

    void requirePro(String feature) {
        if (!isPro()) {
            String msg = isPlayBuild()
                    ? "Herald Pro required for " + feature
                    : "Herald Pro required for " + feature + " (" + PRO_BASE_URL + ")";
            throw new Api.Failure(402, msg);
        }
    }

    private void load() {
        if (deactivatedFile != null && deactivatedFile.isFile()) {
            deactivated = true;
        }
        if (file == null || !file.isFile()) return;
        try (FileInputStream in = new FileInputStream(file)) {
            byte[] buf = new byte[LicenseToken.MAX_LENGTH + 16];
            int n = in.read(buf);
            if (n <= 0) return;
            String raw = new String(buf, 0, n, StandardCharsets.UTF_8).trim();
            LicenseToken.Claim verified = publicKey == null
                    ? LicenseToken.verify(raw)
                    : LicenseToken.verify(raw, publicKey, System.currentTimeMillis() / 1000L);
            if (verified != null) {
                claim = verified;
                deactivated = false;
            }
        } catch (IOException ignored) {
            // Treat unreadable license file as free tier until reactivated.
        }
    }

    private void save(String token) {
        if (file == null) return;
        File parent = file.getParentFile();
        if (parent != null && !parent.exists()) {
            //noinspection ResultOfMethodCallIgnored
            parent.mkdirs();
        }
        File tmp = new File(file.getPath() + ".tmp");
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            out.write(token.getBytes(StandardCharsets.UTF_8));
            out.getFD().sync();
        } catch (IOException e) {
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
            throw new Api.Failure(500, "license store failed");
        }
        if (!tmp.renameTo(file)) {
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
            throw new Api.Failure(500, "license store failed");
        }
    }

    private void notifyChanged() {
        Runnable r = onChange;
        if (r != null) r.run();
    }
}
