package co.tbrkr.herald;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Memory-only, privacy-safe receiver diagnostics (herald_diag_v1).
 * Pure Java: zero android.* imports so PureTest compiles and tests it on the JVM.
 */
final class MediaDiagnostics {
    static final String SCHEMA = "herald_diag_v1";
    static final int MAX_ATTEMPTS = 5;
    static final int MAX_STAGES = 24;
    static final int MAX_SNAPSHOT_BYTES = 16384;
    static final int MAX_SEQ = 10_000_000;
    static final long MAX_AGE_S = 315_360_000L;
    static final long MAX_STAGE_MS = 600_000L;
    static final long MAX_DURATION_MS = 86_400_000L;
    static final long MAX_ELAPSED_MS = 60_000L;

    private static final Pattern OS_VERSION_RE = Pattern.compile("^\\d{1,3}(?:\\.\\d{1,3})?$");
    private static final Pattern ANDROID_RELEASE_RE = Pattern.compile("^(\\d{1,3})(?:\\.(\\d{1,3}))?(?:\\.\\d{1,3})?$");
    private static final Pattern MAJOR_VERSION_RE = Pattern.compile("^(\\d{1,3})(?:\\.|$)");

    private static final Set<String> OS_VALUES = set("android", "tizen", "webos", "host");
    private static final Set<String> ARCH_VALUES = set("arm", "arm64", "x86", "x86_64", "unknown");
    private static final Set<String> EDITION_VALUES = set("standard", "remote_shortcut", "play", "tizen", "webos");
    private static final Set<String> TIZEN_PROFILE_VALUES = set("tizen40", "tizen90", "host");
    private static final Set<String> MODE_VALUES = set("card", "monitor", "wall", "rotate");
    private static final Set<String> TRANSPORT_VALUES = set(
            "direct", "webrtc", "whep", "hls", "rtsp", "rtsps", "push", "mjpeg", "snapshot", "fallback", "other");
    private static final Set<String> ENGINE_VALUES = set(
            "exoplayer", "webview", "webrtc_hls_bridge", "rtsp_hls_bridge", "tizen_player",
            "mjpeg", "snapshot", "push_image", "html_video", "hls_js", "other");
    private static final Set<String> TERMINAL_OUTCOMES = set(
            "ended", "failed_before_frame", "failed_after_frame", "timeout", "stall", "fallback", "cancelled");
    private static final Set<String> FAILURE_REASON_VALUES = set(
            "host", "connect", "timeout", "login", "not_found", "status", "format", "decode",
            "audio", "no_picture", "webrtc", "relay", "certificate", "tls", "unsupported", "busy", "unknown");
    private static final Set<String> SURFACE_PATH_VALUES = set(
            "MediaView", "Window", "EcoreWindow", "EvasImage", "VideoView", "WebView",
            "TextureView", "ImageView", "iframe", "video", "img", "other");
    private static final Set<String> CODEC_VALUES = set(
            "h264", "h265", "vp8", "vp9", "av1", "mjpeg", "jpeg", "other");
    private static final Set<String> RTSP_SETUP_VALUES = set(
            "complete", "cleaned", "profile", "cached", "added", "failed");

    private static final Set<String> CODEC_CAP_KEYS = set(
            "h264", "h265", "vp8", "vp9", "av1",
            "h264_hw", "h264_sw", "h265_hw", "h265_sw",
            "vp8_hw", "vp8_sw", "vp9_hw", "vp9_sw", "av1_hw", "av1_sw",
            "mse", "webrtc", "rvfc");

    private static final Set<String> FIRST_FRAME_STAGES = set(
            "first_frame", "presented", "first_release", "playing_estimate");
    private static final Set<String> NON_MILESTONE_STAGES = set("stall", "stall_end", "timeout", "failure");
    private static final Map<String, Integer> MILESTONE_RANKS = milestoneRanks();
    private static final Set<String> STAGE_KEYS = allStageKeys();

    private static final Set<String> CHECK_DECODER_H264 = set("hw", "sw", "ok", "failed", "unavailable", "skipped");
    private static final Set<String> CHECK_AVAIL = set("ok", "unavailable", "skipped");
    private static final Set<String> CHECK_LOOPBACK = set("ok", "timeout", "failed", "skipped");
    private static final Set<String> CHECK_PREPARE = set("ok", "timeout", "failed", "unavailable", "skipped");
    private static final Set<String> CHECK_WEBRTC_OFFER = set("ok", "unavailable", "failed", "skipped");

    private static final String[] PERF_CODEC_MAP = {null, "h264", "vp8", "vp9", "av1", "h265"};

    private static Set<String> set(String... values) {
        return Collections.unmodifiableSet(new LinkedHashSet<>(Arrays.asList(values)));
    }

    private static Map<String, Integer> milestoneRanks() {
        Map<String, Integer> r = new HashMap<>();
        int rank = 0;
        r.put("start", rank++);
        r.put("create", rank++);
        r.put("page", rank++);
        r.put("peer", rank++);
        r.put("ice_gathering", rank++);
        r.put("offer", rank++);
        int gatherRank = rank++;
        r.put("gather_ready", gatherRank);
        r.put("gather_cap", gatherRank);
        r.put("dispatch", rank++);
        r.put("answer", rank++);
        r.put("ice_connected", rank++);
        r.put("dtls_connected", rank++);
        r.put("connected", rank++);
        r.put("track", rank++);
        r.put("first_rtp", rank++);
        r.put("packet", rank++);
        r.put("first_keyframe", rank++);
        r.put("received", rank++);
        r.put("first_segment", rank++);
        r.put("decoded", rank++);
        r.put("prepared", rank++);
        r.put("playing_estimate", rank++);
        r.put("first_release", rank++);
        r.put("presented", rank++);
        r.put("first_frame", rank);
        return Collections.unmodifiableMap(r);
    }

    private static Set<String> allStageKeys() {
        Set<String> keys = new HashSet<>(MILESTONE_RANKS.keySet());
        keys.addAll(NON_MILESTONE_STAGES);
        return Collections.unmodifiableSet(keys);
    }

    static String sanitizeOsVersion(String raw) {
        if (raw == null) return "unknown";
        String trimmed = raw.trim();
        return OS_VERSION_RE.matcher(trimmed).matches() ? trimmed : "unknown";
    }

    /** Normalizes Android Build.VERSION.RELEASE (e.g. "14", "8.1.0") to major[.minor], rejecting IPv4/text. */
    static String normalizeAndroidRelease(String raw) {
        if (raw == null) return "unknown";
        Matcher m = ANDROID_RELEASE_RE.matcher(raw.trim());
        if (!m.matches()) return "unknown";
        return m.group(2) != null ? m.group(1) + "." + m.group(2) : m.group(1);
    }

    static String normalizeArch(String raw) {
        if (raw == null) return "unknown";
        String lower = raw.trim().toLowerCase(Locale.ROOT);
        if (lower.equals("arm64") || lower.equals("arm64-v8a") || lower.equals("aarch64")) return "arm64";
        if (lower.equals("arm") || lower.equals("armeabi-v7a") || lower.equals("armeabi")) return "arm";
        if (lower.equals("x86_64") || lower.equals("amd64")) return "x86_64";
        if (lower.equals("x86") || lower.equals("i386") || lower.equals("i686")) return "x86";
        return "unknown";
    }

    static Integer parseMajorVersion(String versionName) {
        if (versionName == null) return null;
        Matcher m = MAJOR_VERSION_RE.matcher(versionName.trim());
        if (!m.find()) return null;
        try {
            int v = Integer.parseInt(m.group(1));
            return v >= 0 && v <= 999 ? v : null;
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    static String transportForVideo(Map<String, Object> video) {
        if (video == null) return "other";
        if (video.containsKey("webrtc")) return "webrtc";
        if (video.containsKey("whep")) return "whep";
        if (video.containsKey("mjpeg")) return "mjpeg";
        if (video.containsKey("snapshot")) return "snapshot";
        Object rawUrl = video.get("url");
        if (rawUrl instanceof String) {
            String url = (String) rawUrl;
            if (CameraTls.secure(url)) return "rtsps";
            try {
                URI uri = URI.create(url);
                String scheme = uri.getScheme();
                if ("rtsp".equalsIgnoreCase(scheme)) return "rtsp";
                String path = uri.getPath();
                if (path != null && path.toLowerCase(Locale.ROOT).endsWith(".m3u8")) return "hls";
            } catch (IllegalArgumentException ignored) {
                String lower = url.toLowerCase(Locale.ROOT);
                if (lower.startsWith("rtsp://")) return "rtsp";
            }
            return "direct";
        }
        return "other";
    }

    static Map<String, Object> platform(String os, String osVersion, Integer apiLevel, String arch,
            String edition, boolean webviewAvailable, Integer webviewMajor, List<String> surfacePaths) {
        Map<String, Object> raw = new LinkedHashMap<>();
        raw.put("os", os);
        raw.put("os_version", osVersion);
        if (apiLevel != null) raw.put("api_level", apiLevel);
        raw.put("arch", arch);
        raw.put("edition", edition);
        raw.put("webview_available", webviewAvailable);
        if (webviewMajor != null) raw.put("webview_major", webviewMajor);
        if (surfacePaths != null) raw.put("surface_paths", surfacePaths);
        return sanitizePlatform(raw);
    }

    static Map<String, Object> sanitizePlatform(Map<String, Object> raw) {
        Map<String, Object> src = raw == null ? Collections.emptyMap() : raw;
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("os", enumOr(src.get("os"), OS_VALUES, "android"));
        out.put("os_version", src.get("os_version") instanceof String
                ? sanitizeOsVersion((String) src.get("os_version")) : "unknown");
        out.put("arch", enumOr(src.get("arch"), ARCH_VALUES, "unknown"));
        out.put("edition", enumOr(src.get("edition"), EDITION_VALUES, "standard"));
        out.put("webview_available", Boolean.TRUE.equals(src.get("webview_available")));
        Long api = wholeInRange(src.get("api_level"), 0, 999);
        if (api != null) out.put("api_level", api.intValue());
        String tizenProfile = enumOrNull(src.get("tizen_profile"), TIZEN_PROFILE_VALUES);
        if (tizenProfile != null) out.put("tizen_profile", tizenProfile);
        Long wvMajor = wholeInRange(src.get("webview_major"), 0, 999);
        if (wvMajor != null) out.put("webview_major", wvMajor.intValue());
        if (src.get("openssl_dtls_available") instanceof Boolean) {
            out.put("openssl_dtls_available", src.get("openssl_dtls_available"));
        }
        if (src.get("ui_connected") instanceof Boolean) {
            out.put("ui_connected", src.get("ui_connected"));
        }
        out.put("codecs", sanitizeCodecs(src.get("codecs") instanceof Map ? (Map<?, ?>) src.get("codecs") : null));
        if (src.get("surface_paths") instanceof List) {
            List<String> paths = new ArrayList<>();
            Set<String> seenPaths = new HashSet<>();
            for (Object item : (List<?>) src.get("surface_paths")) {
                if (paths.size() >= 8) break;
                if (item instanceof String && SURFACE_PATH_VALUES.contains(item) && !"other".equals(item)
                        && seenPaths.add((String) item)) {
                    paths.add((String) item);
                }
            }
            if (!paths.isEmpty()) out.put("surface_paths", paths);
        }
        return out;
    }

    static Map<String, Object> sanitizeCodecs(Map<?, ?> raw) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("probed", raw != null && Boolean.TRUE.equals(raw.get("probed")));
        if (raw != null) {
            for (String key : CODEC_CAP_KEYS) {
                Object val = raw.get(key);
                if (val instanceof Boolean) out.put(key, val);
            }
        }
        return out;
    }

    static Map<String, Object> sanitizeProbe(Map<String, Object> raw, long fallbackElapsedMs) {
        Map<String, Object> src = raw == null ? Collections.emptyMap() : raw;
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("age_s", 0L);
        boolean ok = Boolean.TRUE.equals(src.get("ok"));
        out.put("ok", ok);
        Long rawElapsed = wholeNumber(src.get("elapsed_ms"));
        long elapsed = rawElapsed != null ? clamp(rawElapsed, 0L, MAX_ELAPSED_MS)
                : clamp(fallbackElapsedMs, 0L, MAX_ELAPSED_MS);
        out.put("elapsed_ms", elapsed);
        if (src.get("failure_reason") instanceof String) {
            out.put("failure_reason", enumOr(src.get("failure_reason"), FAILURE_REASON_VALUES, "unknown"));
        }
        Map<String, Object> checksOut = new LinkedHashMap<>();
        if (src.get("checks") instanceof Map) {
            Map<?, ?> checks = (Map<?, ?>) src.get("checks");
            putAllowedString(checksOut, "decoder_h264", checks.get("decoder_h264"), CHECK_DECODER_H264);
            putAllowedString(checksOut, "webview", checks.get("webview"), CHECK_AVAIL);
            putAllowedString(checksOut, "openssl_dtls", checks.get("openssl_dtls"), CHECK_AVAIL);
            putAllowedString(checksOut, "loopback_hls", checks.get("loopback_hls"), CHECK_LOOPBACK);
            putAllowedString(checksOut, "player_prepare", checks.get("player_prepare"), CHECK_PREPARE);
            if (checks.get("surface_path") instanceof String) {
                checksOut.put("surface_path", enumOr(checks.get("surface_path"), SURFACE_PATH_VALUES, "other"));
            }
            Long prep = wholeInRange(checks.get("prepare_ms"), 0, 60_000);
            if (prep != null) checksOut.put("prepare_ms", prep.intValue());
            Long pl = wholeInRange(checks.get("playlist_gets"), 0, 100);
            if (pl != null) checksOut.put("playlist_gets", pl.intValue());
            Long seg = wholeInRange(checks.get("segment_gets"), 0, 100);
            if (seg != null) checksOut.put("segment_gets", seg.intValue());
            Long errCode = wholeInRange(checks.get("error_code"), -1_000_000, 1_000_000);
            if (errCode != null) checksOut.put("error_code", errCode.intValue());
            putAllowedString(checksOut, "webrtc_offer", checks.get("webrtc_offer"), CHECK_WEBRTC_OFFER);
            if (checks.get("ui_connected") instanceof Boolean) {
                checksOut.put("ui_connected", checks.get("ui_connected"));
            }
        }
        out.put("checks", checksOut);
        return out;
    }

    private static void putAllowedString(Map<String, Object> into, String key, Object val, Set<String> allowed) {
        if (val instanceof String && allowed.contains(val)) into.put(key, val);
    }

    private static String enumOr(Object value, Set<String> allowed, String fallback) {
        return value instanceof String && allowed.contains(value) ? (String) value : fallback;
    }

    private static String enumOrNull(Object value, Set<String> allowed) {
        return value instanceof String && allowed.contains(value) ? (String) value : null;
    }

    private static Long wholeNumber(Object v) {
        if (v instanceof Integer || v instanceof Long) return ((Number) v).longValue();
        if (v instanceof Number) {
            double d = ((Number) v).doubleValue();
            if (Double.isFinite(d) && d == Math.rint(d) && Math.abs(d) <= 9007199254740991L) return (long) d;
        }
        return null;
    }

    private static Long wholeInRange(Object v, long min, long max) {
        Long n = wholeNumber(v);
        if (n == null || n < min || n > max) return null;
        return n;
    }

    private static long clamp(long v, long min, long max) {
        return v < min ? min : (v > max ? max : v);
    }

    private static long saturatingAdd(long current, long delta, long max) {
        if (delta <= 0) return current;
        if (current >= max || delta >= max - current) return max;
        return current + delta;
    }

    private final Object lock = new Object();
    private final LongSupplier clock;
    private final long processStartMs;
    private final Map<String, Object> platformInfo;
    private final Supplier<Map<String, Object>> codecsSupplier;
    private final Deque<Attempt> attempts = new ArrayDeque<>(MAX_ATTEMPTS + 1);
    private int nextSeq;
    private Map<String, Object> lastProbe;
    private long lastProbeAtMs;

    MediaDiagnostics(LongSupplier clock, Map<String, Object> platformInfo) {
        this(clock, platformInfo, null);
    }

    MediaDiagnostics(LongSupplier clock, Map<String, Object> platformInfo, Supplier<Map<String, Object>> codecsSupplier) {
        this.clock = clock;
        this.processStartMs = clock.getAsLong();
        this.platformInfo = sanitizePlatform(platformInfo);
        this.codecsSupplier = codecsSupplier;
    }

    /** Test-only seam to exercise seq wraparound near MAX_SEQ. */
    void setNextSeqForTest(int value) {
        synchronized (lock) {
            nextSeq = value;
        }
    }

    void updateWebView(boolean available, Integer major) {
        synchronized (lock) {
            platformInfo.put("webview_available", available);
            if (major != null && major >= 0 && major <= 999) platformInfo.put("webview_major", major);
            else platformInfo.remove("webview_major");
        }
    }

    Attempt startAttempt(String mode, String transport, String engine) {
        synchronized (lock) {
            nextSeq = nextSeq >= MAX_SEQ ? 1 : nextSeq + 1;
            Attempt attempt = new Attempt(this, nextSeq, clock.getAsLong(), mode, transport, engine);
            attempts.addLast(attempt);
            while (attempts.size() > MAX_ATTEMPTS) {
                Attempt evicted = attempts.removeFirst();
                evicted.detach();
            }
            return attempt;
        }
    }

    Map<String, Object> recordProbe(Map<String, Object> rawProbe, long fallbackElapsedMs) {
        Map<String, Object> sanitized = sanitizeProbe(rawProbe, fallbackElapsedMs);
        synchronized (lock) {
            lastProbe = sanitized;
            lastProbeAtMs = clock.getAsLong();
            return copyProbe(sanitized, 0L);
        }
    }

    Map<String, Object> probeReply(Map<String, Object> probeCopy) {
        return Json.fields("ok", true, "schema", SCHEMA, "probe", copyProbe(probeCopy, 0L));
    }

    Map<String, Object> snapshot() {
        return snapshot(MAX_SNAPSHOT_BYTES);
    }

    /** Serializes a fresh copy capped at maxBytes UTF-8 bytes by dropping oldest attempts from the copy only. */
    Map<String, Object> snapshot(int maxBytes) {
        Map<String, Object> liveCodecs = codecsSupplier == null ? null : codecsSupplier.get();
        long now = clock.getAsLong();
        Map<String, Object> platformCopy;
        List<Map<String, Object>> attemptCopies = new ArrayList<>(MAX_ATTEMPTS);
        Map<String, Object> probeCopy;
        synchronized (lock) {
            platformCopy = new LinkedHashMap<>(platformInfo);
            if (platformInfo.get("surface_paths") instanceof List) {
                platformCopy.put("surface_paths", new ArrayList<>((List<?>) platformInfo.get("surface_paths")));
            }
            if (liveCodecs != null) {
                platformCopy.put("codecs", sanitizeCodecs(liveCodecs));
            } else if (platformInfo.get("codecs") instanceof Map) {
                platformCopy.put("codecs", sanitizeCodecs((Map<?, ?>) platformInfo.get("codecs")));
            }
            for (Attempt a : attempts) {
                attemptCopies.add(a.serializeLocked(now));
            }
            if (lastProbe != null) {
                long probeAge = clamp((now - lastProbeAtMs) / 1000L, 0L, MAX_AGE_S);
                probeCopy = copyProbe(lastProbe, probeAge);
            } else {
                probeCopy = null;
            }
        }
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("ok", true);
        root.put("schema", SCHEMA);
        root.put("uptime_s", clamp((now - processStartMs) / 1000L, 0L, MAX_AGE_S));
        root.put("platform", platformCopy);
        root.put("media_attempts", attemptCopies);
        root.put("last_probe", probeCopy);
        while (!attemptCopies.isEmpty()
                && Json.stringify(root).getBytes(StandardCharsets.UTF_8).length > maxBytes) {
            attemptCopies.remove(0);
        }
        return root;
    }

    private static Map<String, Object> copyProbe(Map<String, Object> probe, long ageS) {
        if (probe == null) return null;
        Map<String, Object> copy = new LinkedHashMap<>(probe);
        copy.put("age_s", clamp(ageS, 0L, MAX_AGE_S));
        if (probe.get("checks") instanceof Map) {
            copy.put("checks", new LinkedHashMap<>((Map<?, ?>) probe.get("checks")));
        }
        return copy;
    }

    /** One playback candidate / retry attempt tracked inside the bounded FIFO ring buffer. */
    static final class Attempt {
        final int seq;
        private final MediaDiagnostics owner;
        private final long startedMs;
        private volatile boolean detached;
        private volatile boolean terminal;

        private final String mode;
        private String transport;
        private String engine;
        private String outcome = "in_progress";
        private String furthestStage = "start";
        private final Map<String, Long> stagesMs = new LinkedHashMap<>();

        private String failureReason;
        private String fallbackFrom;
        private String surfacePath;
        private boolean softwareRetry;
        private boolean mutedRetry;
        private Long firstFrameMs;
        private Long durationMs;

        private String codec;
        private Boolean hwDecoder;
        private Boolean powerEfficient;
        private Integer width;
        private Integer height;
        private Integer fps;

        private int framesMode; // 0 = unset, 1 = delta accumulation, 2 = absolute latch
        private long framesRendered;
        private boolean hasFramesRendered;
        private long framesDecoded;
        private boolean hasFramesDecoded;
        private long framesDropped;
        private boolean hasFramesDropped;
        private long packetsReceived;
        private boolean hasPacketsReceived;
        private long packetsLost;
        private boolean hasPacketsLost;
        private long keyframes;
        private boolean hasKeyframes;
        private long freezes;
        private boolean hasFreezes;
        private long stalls;
        private boolean hasStalls;

        private Integer jitterMs;
        private Integer decodeAvgMs;
        private Integer bufferAvgMs;
        private long hlsSegments;
        private boolean hasHlsSegments;
        private String rtspSetup;

        Attempt(MediaDiagnostics owner, int seq, long startedMs, String mode, String transport, String engine) {
            this.owner = owner;
            this.seq = seq;
            this.startedMs = startedMs;
            this.mode = enumOr(mode, MODE_VALUES, "card");
            this.transport = enumOr(transport, TRANSPORT_VALUES, "other");
            this.engine = enumOr(engine, ENGINE_VALUES, "other");
            this.stagesMs.put("start", 0L);
        }

        void detach() {
            detached = true;
        }

        boolean isDetached() {
            return detached;
        }

        boolean isActive() {
            return !detached && !terminal;
        }

        boolean hasFirstFrame() {
            synchronized (owner.lock) {
                return firstFrameMs != null;
            }
        }

        void transport(String value) {
            if (detached || terminal) return;
            synchronized (owner.lock) {
                if (detached || terminal) return;
                this.transport = enumOr(value, TRANSPORT_VALUES, "other");
            }
        }

        void engine(String value) {
            if (detached || terminal) return;
            synchronized (owner.lock) {
                if (detached || terminal) return;
                this.engine = enumOr(value, ENGINE_VALUES, "other");
            }
        }

        void surfacePath(String value) {
            if (detached || terminal || value == null) return;
            synchronized (owner.lock) {
                if (detached || terminal) return;
                this.surfacePath = enumOr(value, SURFACE_PATH_VALUES, "other");
            }
        }

        void fallbackFrom(String value) {
            if (detached || terminal || value == null) return;
            synchronized (owner.lock) {
                if (detached || terminal) return;
                this.fallbackFrom = enumOr(value, TRANSPORT_VALUES, "other");
            }
        }

        void softwareRetry(boolean value) {
            if (detached || terminal) return;
            synchronized (owner.lock) {
                if (detached || terminal) return;
                this.softwareRetry = value;
            }
        }

        void mutedRetry(boolean value) {
            if (detached || terminal) return;
            synchronized (owner.lock) {
                if (detached || terminal) return;
                this.mutedRetry = value;
            }
        }

        void codec(String value) {
            if (detached || terminal || value == null) return;
            synchronized (owner.lock) {
                if (detached || terminal) return;
                this.codec = enumOr(value, CODEC_VALUES, "other");
            }
        }

        void hwDecoder(Boolean value) {
            if (detached || terminal || value == null) return;
            synchronized (owner.lock) {
                if (detached || terminal) return;
                this.hwDecoder = value;
            }
        }

        void powerEfficient(Boolean value) {
            if (detached || terminal || value == null) return;
            synchronized (owner.lock) {
                if (detached || terminal) return;
                this.powerEfficient = value;
            }
        }

        void size(int w, int h) {
            if (detached || terminal || w < 1 || w > 7680 || h < 1 || h > 4320) return;
            synchronized (owner.lock) {
                if (detached || terminal) return;
                this.width = w;
                this.height = h;
            }
        }

        void fps(int value) {
            if (detached || terminal || value < 0 || value > 240) return;
            synchronized (owner.lock) {
                if (detached || terminal) return;
                this.fps = value;
            }
        }

        void rtspSetup(String value) {
            if (detached || terminal || value == null) return;
            String valid = enumOrNull(value, RTSP_SETUP_VALUES);
            if (valid == null) return;
            synchronized (owner.lock) {
                if (detached || terminal) return;
                this.rtspSetup = valid;
            }
        }

        void hlsSegments(long count) {
            if (detached || terminal || count < 0) return;
            synchronized (owner.lock) {
                if (detached || terminal) return;
                this.hlsSegments = Math.max(this.hlsSegments, clamp(count, 0L, 1_000_000L));
                this.hasHlsSegments = true;
            }
        }

        /** Absolute frame counter for MJPEG/push/native sources; never mixed with delta accumulation. */
        void frames(long count) {
            if (detached || terminal || count < 0) return;
            synchronized (owner.lock) {
                if (detached || terminal || framesMode == 1) return;
                framesMode = 2;
                long clamped = clamp(count, 0L, 100_000_000L);
                if (!hasFramesRendered || clamped > framesRendered) {
                    framesRendered = clamped;
                    hasFramesRendered = true;
                }
            }
        }

        void stage(String name) {
            if (detached || terminal) return;
            stageAt(name, owner.clock.getAsLong());
        }

        void stageAt(String name, long nowMs) {
            if (detached || terminal || name == null || !STAGE_KEYS.contains(name)) return;
            long offset = nowMs - startedMs;
            stageAtOffset(name, offset < 0 ? 0L : offset);
        }

        /** Records a stage at an explicit non-negative relative offset in ms (negative offsets ignored). */
        void stageAtOffset(String name, long offsetMs) {
            if (detached || terminal || name == null || !STAGE_KEYS.contains(name) || offsetMs < 0) return;
            long clamped = clamp(offsetMs, 0L, MAX_STAGE_MS);
            synchronized (owner.lock) {
                if (detached || terminal) return;
                if ("stall".equals(name)) {
                    stalls = saturatingAdd(stalls, 1L, 100_000L);
                    hasStalls = true;
                }
                if (!stagesMs.containsKey(name) && stagesMs.size() < MAX_STAGES) {
                    stagesMs.put(name, clamped);
                }
                Integer newRank = MILESTONE_RANKS.get(name);
                if (newRank != null) {
                    Integer curRank = MILESTONE_RANKS.get(furthestStage);
                    if (curRank == null || newRank > curRank) {
                        furthestStage = name;
                    }
                }
                if (FIRST_FRAME_STAGES.contains(name)) {
                    if (firstFrameMs == null) firstFrameMs = clamped;
                    if ("in_progress".equals(outcome)) outcome = "playing";
                }
            }
        }

        /** Ingests allowlisted numeric metrics from WebRTC perfSample or ExoPlayer DecoderSample. */
        void sample(Map<String, Object> metrics) {
            if (detached || terminal || metrics == null || metrics.isEmpty()) return;
            synchronized (owner.lock) {
                if (detached || terminal) return;
                Long resetVal = wholeNumber(metrics.get("reset"));
                boolean reset = resetVal != null && resetVal == 1L;
                Long originVal = wholeNumber(metrics.get("origin"));
                int origin = originVal == null ? 0 : originVal.intValue();

                if (!reset) {
                    Long packets = nonNegWhole(metrics.get("packets"));
                    if (packets != null) {
                        packetsReceived = saturatingAdd(packetsReceived, packets, 1_000_000_000L);
                        hasPacketsReceived = true;
                    }
                    Long lost = nonNegWhole(metrics.get("lost"));
                    if (lost != null) {
                        packetsLost = saturatingAdd(packetsLost, lost, 100_000_000L);
                        hasPacketsLost = true;
                    }
                    Long decoded = nonNegWhole(metrics.get("decoded"));
                    if (decoded != null) {
                        framesDecoded = saturatingAdd(framesDecoded, decoded, 100_000_000L);
                        hasFramesDecoded = true;
                    }
                    Long dropped = nonNegWhole(metrics.get("dropped"));
                    if (dropped != null) {
                        framesDropped = saturatingAdd(framesDropped, dropped, 100_000_000L);
                        hasFramesDropped = true;
                    }
                    Long keys = nonNegWhole(metrics.get("keys"));
                    if (keys != null) {
                        keyframes = saturatingAdd(keyframes, keys, 10_000_000L);
                        hasKeyframes = true;
                    }
                    Long frz = nonNegWhole(metrics.get("freezes"));
                    if (frz != null) {
                        freezes = saturatingAdd(freezes, frz, 100_000L);
                        hasFreezes = true;
                    }
                    if (framesMode != 2) {
                        Long renderedDelta = null;
                        if (origin == 1 || origin == 2) {
                            renderedDelta = nonNegWhole(metrics.get("shown"));
                        } else if (origin == 3) {
                            renderedDelta = nonNegWhole(metrics.get("released"));
                            if (renderedDelta == null) renderedDelta = nonNegWhole(metrics.get("output"));
                        }
                        if (renderedDelta != null) {
                            framesMode = 1;
                            framesRendered = saturatingAdd(framesRendered, renderedDelta, 100_000_000L);
                            hasFramesRendered = true;
                        }
                    }
                }

                Object rawCodec = metrics.get("codec");
                if (rawCodec instanceof Number) {
                    Long idx = wholeInRange(rawCodec, 1, 5);
                    if (idx != null) codec = PERF_CODEC_MAP[idx.intValue()];
                } else if (rawCodec instanceof String) {
                    codec = enumOr(rawCodec, CODEC_VALUES, "other");
                }

                Long w = wholeInRange(metrics.get("width"), 1, 7680);
                if (w != null) width = w.intValue();
                Long h = wholeInRange(metrics.get("height"), 1, 4320);
                if (h != null) height = h.intValue();
                Long f = wholeInRange(metrics.get("fps"), 0, 240);
                if (f != null) fps = f.intValue();

                Long hw = wholeInRange(metrics.get("hw"), 0, 1);
                if (hw != null) hwDecoder = hw == 1L;
                else if (metrics.get("hw_decoder") instanceof Boolean) hwDecoder = (Boolean) metrics.get("hw_decoder");

                Long eff = wholeInRange(metrics.get("efficient"), 0, 1);
                if (eff != null) powerEfficient = eff == 1L;
                else if (metrics.get("power_efficient") instanceof Boolean) {
                    powerEfficient = (Boolean) metrics.get("power_efficient");
                }

                Long jitterUs = nonNegWhole(metrics.get("jitter_us"));
                if (jitterUs != null) jitterMs = (int) clamp(jitterUs / 1000L, 0L, 60_000L);
                Long decodeUs = nonNegWhole(metrics.get("decode_us"));
                if (decodeUs != null) decodeAvgMs = (int) clamp(decodeUs / 1000L, 0L, 60_000L);
                Long bufferUs = nonNegWhole(metrics.get("buffer_us"));
                if (bufferUs != null) bufferAvgMs = (int) clamp(bufferUs / 1000L, 0L, 60_000L);
            }
        }

        /** Idempotent terminal completion: first terminal call wins; subsequent calls are no-ops. */
        void complete(String terminalOutcome, String failure) {
            if (detached || terminal) return;
            synchronized (owner.lock) {
                if (detached || terminal) return;
                String normalizedOutcome;
                if (terminalOutcome != null && TERMINAL_OUTCOMES.contains(terminalOutcome)) {
                    normalizedOutcome = terminalOutcome;
                } else if ("in_progress".equals(terminalOutcome) || "playing".equals(terminalOutcome)) {
                    return;
                } else {
                    normalizedOutcome = firstFrameMs != null ? "failed_after_frame" : "failed_before_frame";
                }
                this.outcome = normalizedOutcome;
                if (failure != null) {
                    this.failureReason = enumOr(failure, FAILURE_REASON_VALUES, "unknown");
                }
                long now = owner.clock.getAsLong();
                this.durationMs = clamp(now - startedMs, 0L, MAX_DURATION_MS);
                this.terminal = true;
            }
        }

        private static Long nonNegWhole(Object v) {
            Long n = wholeNumber(v);
            return n != null && n >= 0 ? n : null;
        }

        Map<String, Object> serializeLocked(long now) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("seq", seq);
            row.put("age_s", clamp((now - startedMs) / 1000L, 0L, MAX_AGE_S));
            row.put("mode", mode);
            row.put("transport", transport);
            row.put("engine", engine);
            row.put("outcome", outcome);
            row.put("furthest_stage", furthestStage);
            row.put("stages_ms", new LinkedHashMap<>(stagesMs));
            if (failureReason != null) row.put("failure_reason", failureReason);
            if (fallbackFrom != null) row.put("fallback_from", fallbackFrom);
            if (surfacePath != null) row.put("surface_path", surfacePath);
            if (softwareRetry) row.put("software_retry", true);
            if (mutedRetry) row.put("muted_retry", true);
            if (firstFrameMs != null) row.put("first_frame_ms", firstFrameMs);
            long dur = durationMs != null ? durationMs : clamp(now - startedMs, 0L, MAX_DURATION_MS);
            row.put("duration_ms", dur);
            if (codec != null) row.put("codec", codec);
            if (hwDecoder != null) row.put("hw_decoder", hwDecoder);
            if (powerEfficient != null) row.put("power_efficient", powerEfficient);
            if (width != null) row.put("width", width);
            if (height != null) row.put("height", height);
            if (fps != null) row.put("fps", fps);
            if (hasFramesRendered) row.put("frames_rendered", framesRendered);
            if (hasFramesDecoded) row.put("frames_decoded", framesDecoded);
            if (hasFramesDropped) row.put("frames_dropped", framesDropped);
            if (hasPacketsReceived) row.put("packets_received", packetsReceived);
            if (hasPacketsLost) row.put("packets_lost", packetsLost);
            if (hasKeyframes) row.put("keyframes", keyframes);
            if (hasFreezes) row.put("freezes", freezes);
            if (hasStalls) row.put("stalls", stalls);
            if (jitterMs != null) row.put("jitter_ms", jitterMs);
            if (decodeAvgMs != null) row.put("decode_avg_ms", decodeAvgMs);
            if (bufferAvgMs != null) row.put("buffer_avg_ms", bufferAvgMs);
            if (hasHlsSegments) row.put("hls_segments", hlsSegments);
            if (rtspSetup != null) row.put("rtsp_setup", rtspSetup);
            return row;
        }
    }

    /**
     * Single-flight admission gate for POST /v1/diagnostics/probe:
     * - Admission stays held until the worker thread actually exits (never released early on timeout).
     * - One monotonic deadline bounds the caller wait.
     * - Generation-guarded settlement ensures a timed-out worker can never overwrite the timeout or a newer run.
     * - cancel() wakes waiting callers promptly on service shutdown.
     */
    static final class ProbeGate {
        @FunctionalInterface
        interface Task {
            Map<String, Object> run(long deadlineMs);
        }

        private final MediaDiagnostics diagnostics;
        private final LongSupplier clock;
        private final Object lock = new Object();
        private boolean workerRunning;
        private boolean closed;
        private long generation;
        private long settledGeneration;
        private Map<String, Object> settledProbe;
        private Api.Failure settledFailure;
        private Thread workerThread;

        ProbeGate(MediaDiagnostics diagnostics, LongSupplier clock) {
            this.diagnostics = diagnostics;
            this.clock = clock;
        }

        boolean isRunning() {
            synchronized (lock) {
                return workerRunning;
            }
        }

        void cancel() {
            synchronized (lock) {
                closed = true;
                if (workerThread != null) workerThread.interrupt();
                lock.notifyAll();
            }
        }

        Map<String, Object> run(long timeoutMs, Task task) {
            long gen;
            long startedMs;
            long deadlineMs;
            Thread worker;
            synchronized (lock) {
                if (closed) throw new Api.Failure(503, "service stopped");
                if (workerRunning) throw new Api.Failure(409, "busy");
                workerRunning = true;
                gen = ++generation;
                settledProbe = null;
                settledFailure = null;
                startedMs = clock.getAsLong();
                deadlineMs = startedMs + Math.max(1L, timeoutMs);
                final long runGen = gen;
                final long runStarted = startedMs;
                final long runDeadline = deadlineMs;
                worker = new Thread(() -> {
                    Map<String, Object> raw = null;
                    Api.Failure apiFailure = null;
                    boolean failed = false;
                    try {
                        raw = task.run(runDeadline);
                    } catch (Api.Failure f) {
                        apiFailure = f;
                    } catch (RuntimeException | Error ex) {
                        failed = true;
                    } finally {
                        synchronized (lock) {
                            if (!closed && generation == runGen && settledGeneration < runGen) {
                                if (apiFailure != null) {
                                    settledFailure = apiFailure;
                                } else {
                                    long elapsed = Math.max(0L, clock.getAsLong() - runStarted);
                                    Map<String, Object> probe = (failed || raw == null)
                                            ? Json.fields("ok", false, "elapsed_ms", elapsed,
                                                    "failure_reason", "unknown", "checks", new LinkedHashMap<>())
                                            : raw;
                                    settledProbe = diagnostics.recordProbe(probe, elapsed);
                                }
                                settledGeneration = runGen;
                            }
                            if (workerThread == Thread.currentThread()) workerThread = null;
                            workerRunning = false;
                            lock.notifyAll();
                        }
                    }
                }, "herald-diag-probe");
                worker.setDaemon(true);
                workerThread = worker;
                try {
                    worker.start();
                } catch (RuntimeException | Error startFailed) {
                    workerRunning = false;
                    workerThread = null;
                    throw startFailed;
                }
            }

            Map<String, Object> result;
            Api.Failure failure;
            synchronized (lock) {
                while (settledGeneration < gen && !closed) {
                    long remaining = deadlineMs - clock.getAsLong();
                    if (remaining <= 0) {
                        long elapsed = Math.max(0L, clock.getAsLong() - startedMs);
                        Map<String, Object> timeoutProbe = Json.fields("ok", false, "elapsed_ms", elapsed,
                                "failure_reason", "timeout", "checks", new LinkedHashMap<>());
                        settledProbe = diagnostics.recordProbe(timeoutProbe, elapsed);
                        settledGeneration = gen;
                        if (workerThread != null) workerThread.interrupt();
                        break;
                    }
                    try {
                        lock.wait(Math.min(remaining, 25L));
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        if (settledGeneration < gen) {
                            if (workerThread != null) workerThread.interrupt();
                            throw new Api.Failure(503, "service stopped");
                        }
                        break;
                    }
                }
                if (closed && settledGeneration < gen) {
                    throw new Api.Failure(503, "service stopped");
                }
                result = settledProbe;
                failure = settledFailure;
            }
            if (failure != null) throw failure;
            return diagnostics.probeReply(result);
        }
    }
}
