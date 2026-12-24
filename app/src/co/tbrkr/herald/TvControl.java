package co.tbrkr.herald;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.function.ToIntFunction;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Pure-Java protocol constants, request validation, bounds, and state diffing
 * for TV state and control v1. Zero Android SDK imports.
 */
final class TvControl {
    static final int ARTWORK_MAX_DIM = 512;
    static final int ARTWORK_MAX_BYTES = 131072;
    static final int ARTWORK_CONTENT_MAX_READ = 4 * 1024 * 1024;
    static final int POLL_INTERVAL_MS = 2000;
    static final long USAGE_COLD_LOOKBACK_MS = 600_000L;
    static final long USAGE_OVERLAP_MS = 1_000L;
    static final long MEDIA_EVENT_DEBOUNCE_MS = 500L;
    static final int MAX_APPS = 200;
    static final int MAX_PACKAGE_LEN = 160;
    static final int MAX_URI_LEN = 2048;
    static final int MAX_LABEL_LEN = 120;
    static final int MAX_META_LEN = 240;

    static final Set<String> COMMANDS = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            "play", "pause", "play_pause", "stop", "next", "previous",
            "volume_up", "volume_down", "volume_set", "mute", "seek", "wake", "home", "back")));
    static final int MAX_POSITION_MS = 86_400_000;

    private static final Set<String> BLOCKED_URI_SCHEMES = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            "file", "content", "javascript", "data", "intent")));

    private static final Pattern PACKAGE_PATTERN = Pattern.compile("^[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)+$");
    private static final Pattern URI_SCHEME_PREFIX = Pattern.compile("^[A-Za-z][A-Za-z0-9+.-]{0,31}:");

    private static final String[] SIGNIFICANT_MEDIA_KEYS = {
            "package", "state", "title", "artist", "album",
            "duration_ms", "artwork_hash", "artwork_url", "playback_speed"
    };

    private TvControl() {}

    static final class LaunchRequest {
        final String pkg;
        final String uri;

        LaunchRequest(String pkg, String uri) {
            this.pkg = pkg;
            this.uri = uri;
        }
    }

    static final class MediaRequest {
        final String command;
        final String pkg;
        /** position_ms of seek or level (0-100) of volume_set, else 0. */
        final int value;

        MediaRequest(String command, String pkg, int value) {
            this.command = command;
            this.pkg = pkg;
            this.value = value;
        }
    }

    static final class Artwork {
        final byte[] bytes;
        final String contentType;
        final String hash;

        Artwork(byte[] bytes, String contentType, String hash) {
            if (bytes == null || bytes.length == 0 || bytes.length > ARTWORK_MAX_BYTES) {
                throw new IllegalArgumentException("invalid artwork byte length");
            }
            if (contentType == null || contentType.isEmpty()) {
                throw new IllegalArgumentException("missing contentType");
            }
            if (hash == null || hash.isEmpty()) {
                throw new IllegalArgumentException("missing hash");
            }
            this.bytes = bytes;
            this.contentType = contentType;
            this.hash = hash;
        }
    }

    static boolean validPackage(String pkg) {
        return pkg != null && pkg.length() <= MAX_PACKAGE_LEN && PACKAGE_PATTERN.matcher(pkg).matches();
    }

    static boolean validUri(String uri) {
        if (uri == null || uri.isEmpty() || uri.length() > MAX_URI_LEN) return false;
        for (int i = 0; i < uri.length(); i++) {
            char c = uri.charAt(i);
            if (c <= 0x1F || c == 0x7F || Character.isWhitespace(c)) return false;
        }
        if (!URI_SCHEME_PREFIX.matcher(uri).find()) return false;
        int colon = uri.indexOf(':');
        if (colon <= 0) return false;
        String scheme = uri.substring(0, colon).toLowerCase(java.util.Locale.ROOT);
        return !BLOCKED_URI_SCHEMES.contains(scheme);
    }

    static LaunchRequest parseLaunch(Map<String, Object> body) {
        if (body == null) throw new Api.Failure(400, "bad request");
        for (String key : body.keySet()) {
            if (!"package".equals(key) && !"uri".equals(key)) {
                throw new Api.Failure(400, "bad request");
            }
        }
        Object rawPkg = body.get("package");
        Object rawUri = body.get("uri");
        if (rawPkg == null && rawUri == null) {
            throw new Api.Failure(400, "bad request");
        }
        String pkg = null;
        if (rawPkg != null) {
            if (!(rawPkg instanceof String) || !validPackage((String) rawPkg)) {
                throw new Api.Failure(400, "bad package");
            }
            pkg = (String) rawPkg;
        }
        String uri = null;
        if (rawUri != null) {
            if (!(rawUri instanceof String) || !validUri((String) rawUri)) {
                throw new Api.Failure(400, "bad uri");
            }
            uri = (String) rawUri;
        }
        return new LaunchRequest(pkg, uri);
    }

    static MediaRequest parseMedia(Map<String, Object> body) {
        if (body == null) throw new Api.Failure(400, "bad request");
        Object rawCmd = body.get("command");
        String number = "seek".equals(rawCmd) ? "position_ms" : "volume_set".equals(rawCmd) ? "level" : null;
        for (String key : body.keySet()) {
            if (!"command".equals(key) && !"package".equals(key) && !key.equals(number)) {
                throw new Api.Failure(400, "bad request");
            }
        }
        if (!(rawCmd instanceof String) || !COMMANDS.contains(rawCmd)) {
            throw new Api.Failure(400, "bad command");
        }
        Object rawPkg = body.get("package");
        String pkg = null;
        if (rawPkg != null) {
            if (!(rawPkg instanceof String) || !validPackage((String) rawPkg)) {
                throw new Api.Failure(400, "bad package");
            }
            pkg = (String) rawPkg;
        }
        int value = 0;
        if (number != null) {
            try { value = Settings.integer(body.get(number), number, 0, "seek".equals(rawCmd) ? MAX_POSITION_MS : 100); }
            catch (Settings.Invalid invalid) { throw new Api.Failure(400, "bad " + number); }
        }
        return new MediaRequest((String) rawCmd, pkg, value);
    }

    /** The step of the TV's own scale nearest to a level of 0-100, and back. */
    static int volumeStep(int level, int max) { return Math.round(level * max / 100f); }
    static int volumeLevel(int step, int max) { return Math.round(100f * Math.max(0, Math.min(max, step)) / max); }

    static String sanitizeSingleLine(String raw, int maxLen) {
        if (raw == null || maxLen <= 0) return null;
        StringBuilder sb = new StringBuilder(raw.length());
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c < 0x20 || c == 0x7F) {
                if (c == '\r' || c == '\n' || c == '\t') sb.append(' ');
                continue;
            }
            sb.append(c);
        }
        String trimmed = sb.toString().trim();
        if (trimmed.isEmpty()) return null;
        if (trimmed.length() > maxLen) {
            trimmed = trimmed.substring(0, maxLen).trim();
            if (trimmed.isEmpty()) return null;
        }
        return trimmed;
    }

    // Preserve Android's session order for ties. An active background session
    // wins over an idle foreground one. A paused session is useful only when
    // it belongs to the foreground app or usage access is unavailable.
    static <T> T selectSession(List<T> sessions, String foreground, String target,
                               Function<T, String> packageOf, ToIntFunction<T> stateOf) {
        T selected = null;
        int best = 0;
        for (T session : sessions) {
            try {
                String pkg = packageOf.apply(session);
                if (pkg == null || target != null && !target.equals(pkg)) continue;
                boolean visible = pkg.equals(foreground);
                int state = stateOf.applyAsInt(session);
                int score;
                if (state == 3 || state == 6) score = 6; // playing, buffering
                else if (state == 4 || state == 5 || state >= 8 && state <= 11) score = 4;
                else if (state == 2 && (target != null || visible || foreground == null)) score = 2;
                else if (target != null && (state == 0 || state == 1)) score = 1; // explicit play
                else continue;
                if (visible) score++;
                if (score > best) {
                    selected = session;
                    best = score;
                }
            } catch (RuntimeException ignored) {
                // A dead binder must not mask the next working controller.
            }
        }
        return selected;
    }

    static String playbackStateName(int state) {
        switch (state) {
            case 0: return "none";
            case 1: return "stopped";
            case 2: return "paused";
            case 3: return "playing";
            case 4: return "fast_forwarding";
            case 5: return "rewinding";
            case 6: return "buffering";
            case 7: return "error";
            case 8: return "connecting";
            case 9: return "skipping_to_previous";
            case 10: return "skipping_to_next";
            case 11: return "skipping_to_queue_item";
            default: return "none";
        }
    }

    static boolean mediaSignificantlyChanged(Map<String, Object> prev, Map<String, Object> next) {
        if (prev == next) return false;
        if (prev == null || next == null) return true;
        for (String key : SIGNIFICANT_MEDIA_KEYS) {
            if (!Objects.equals(prev.get(key), next.get(key))) return true;
        }
        return false;
    }

    static boolean appChanged(Map<String, Object> prev, Map<String, Object> next) {
        if (prev == next) return false;
        if (prev == null || next == null) return true;
        return !Objects.equals(prev.get("package"), next.get("package"))
                || !Objects.equals(prev.get("label"), next.get("label"));
    }

    static Map<String, Object> musicVolumeStatus(int volume, int max, boolean muted) {
        Map<String, Object> out = new java.util.LinkedHashMap<>();
        if (max > 0) {
            int clamped = Math.max(0, Math.min(max, volume));
            out.put("stream_music_volume", clamped);
            out.put("stream_music_max", max);
        }
        out.put("stream_music_muted", muted);
        return out;
    }

    /** What the media player in Home Assistant may offer. A fixed volume has no level. */
    static Map<String, Object> controlStatus(boolean canSeek, boolean fixed, int volume, int max, boolean muted) {
        boolean exact = !fixed && max > 0;
        Map<String, Object> out = new java.util.LinkedHashMap<>();
        out.put("can_seek", canSeek);
        out.put("volume_set_supported", exact);
        out.put("volume_level", exact ? (Object) volumeLevel(volume, max) : null);
        out.put("muted", muted);
        return out;
    }

    static String sha256Hex16(byte[] data) {
        if (data == null) throw new IllegalArgumentException("data must not be null");
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(data);
            char[] hex = new char[16];
            final char[] digits = "0123456789abcdef".toCharArray();
            for (int i = 0; i < 8; i++) {
                int v = digest[i] & 0xFF;
                hex[i * 2] = digits[v >>> 4];
                hex[i * 2 + 1] = digits[v & 0x0F];
            }
            return new String(hex);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }
}
