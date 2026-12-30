package co.tbrkr.herald;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

/** Local, debug-only attempt records. No arbitrary strings cross the diagnostic log boundary. */
final class CameraPerf {
    static final String TAG = "HeraldCameraPerf";
    private static final Set<String> STAGES = words("admit attach arrive create page peer offer gather_ready gather_cap dispatch answer connected track packet received decoded presented playing_estimate first_release timeout failure stall stall_end");
    private static final Set<String> METRICS = words("dt packets bytes received decoded dropped keys lost jitter_us buffer_us decode_us freezes fps width height codec hw efficient origin shown missed released output reset g33 g67 g133 g250 g500 g1000 g4000 glong");
    private static final AtomicLong WINDOWS = new AtomicLong();
    private static final long PROCESS = java.util.concurrent.ThreadLocalRandom.current().nextLong(1, 1L << 48);
    private static Set<String> words(String s) { return new HashSet<>(Arrays.asList(s.split(" "))); }

    /** One visible presentation, including a newly visible page in a reused Android window. */
    static final class Window {
        final long ordinal = WINDOWS.incrementAndGet();
        final LongSupplier clock;
        final Consumer<String> log;
        final MediaDiagnostics diagnostics;
        final long admit;
        long attached;
        boolean attachmentLogged;
        Window(LongSupplier clock, Consumer<String> log) {
            this(clock, log, null);
        }
        Window(LongSupplier clock, Consumer<String> log, MediaDiagnostics diagnostics) {
            this.clock = clock;
            this.log = log;
            this.diagnostics = diagnostics;
            admit = attached = clock.getAsLong();
            windowStage("admit", admit);
        }
        void attach() {
            if (attachmentLogged) return;
            attachmentLogged = true;
            attached = clock.getAsLong();
            windowStage("attach", attached);
        }
        private void windowStage(String stage, long now) {
            if (log == null) return;
            log.accept(Json.stringify(Json.fields("schema", "cam_perf_v1", "kind", "window",
                    "process", PROCESS, "window", ordinal, "stage", stage, "ms", now - admit)));

        }
    }

    static final class Tile {
        final Window window;
        final int page, slot, source;
        final String transport, mode;
        final String diagMode, diagTransport;
        int serial;
        long arrival = -1, retryScheduled = -1;
        Tile(Window window, int page, int slot, int source, String transport, String mode) {
            this(window, page, slot, source, transport, mode, null, null);
        }
        Tile(Window window, int page, int slot, int source, String transport, String mode,
                String diagMode, String diagTransport) {
            this.window = window;
            this.page = page;
            this.slot = slot;
            this.source = source;
            this.mode = Arrays.asList("wall", "rotate", "card").contains(mode) ? mode : "card";
            this.transport = Arrays.asList("broker", "whep", "url").contains(transport) ? transport : "url";
            this.diagMode = diagMode != null ? diagMode : this.mode;
            this.diagTransport = diagTransport != null ? diagTransport
                    : "broker".equals(this.transport) ? "webrtc"
                    : "whep".equals(this.transport) ? "whep" : "direct";
        }
        CameraPerf start() {
            return start(diagTransport, "other");
        }
        CameraPerf start(String transportOverride, String engine) {
            MediaDiagnostics.Attempt attempt = window.diagnostics == null ? null
                    : window.diagnostics.startAttempt(diagMode,
                            transportOverride != null ? transportOverride : diagTransport, engine);
            CameraPerf perf = new CameraPerf(this, ++serial, attempt);
            long now = window.clock.getAsLong();
            if (arrival < 0) arrival = now;
            perf.stageAt("admit", window.admit);
            perf.stageAt("attach", window.attached);
            perf.stageAt("arrive", arrival);
            perf.stage("create");
            retryScheduled = -1;
            return perf;
        }
        void retry() { retryScheduled = window.clock.getAsLong(); }
    }

    private final Tile tile;
    private final int serial;
    private final MediaDiagnostics.Attempt attempt;
    private final Set<String> seen = new HashSet<>();
    private final long start, retryWait;
    private long lastSample = -1;
    private String join;
    private long brokerAttempt;
    private boolean closed;

    private CameraPerf(Tile tile, int serial, MediaDiagnostics.Attempt attempt) {
        this.tile = tile;
        this.serial = serial;
        this.attempt = attempt;
        start = tile.window.clock.getAsLong();
        retryWait = tile.retryScheduled < 0 ? -1 : start - tile.retryScheduled;
    }

    MediaDiagnostics.Attempt attempt() { return attempt; }

    int diagSeq() { return attempt == null ? 0 : attempt.seq; }

    boolean wantsSamples() {
        return !closed && (tile.window.log != null || (attempt != null && attempt.isActive()));
    }

    boolean hasStage(String name) { return seen.contains(name); }

    /** Ends the diagnostics attempt, naming a timeout or stall this window saw as the cause. */
    void outcome(String outcome, String failure) {
        if (attempt == null) return;
        String resolved = outcome;
        String resolvedFailure = failure;
        if ("failed_before_frame".equals(outcome) && hasStage("timeout")) {
            resolved = "timeout";
            if (resolvedFailure == null) resolvedFailure = "no_picture";
        } else if ("failed_after_frame".equals(outcome) && hasStage("stall_end")) {
            resolved = "stall";
            if (resolvedFailure == null) resolvedFailure = "timeout";
        }
        attempt.complete(resolved, resolvedFailure);
    }

    void firstFrame() {
        if (!closed && attempt != null && !attempt.hasFirstFrame()) {
            attempt.stageAt("first_frame", tile.window.clock.getAsLong());
        }
    }

    void bind(String raw, long attempt) {
        if (closed || tile.window.log == null || raw == null || !raw.matches("[A-Za-z0-9_-]{22,64}")) return;
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(("herald.perf.v1/" + raw).getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(16);
            for (int i = 0; i < 8; i++) hex.append(String.format(java.util.Locale.ROOT, "%02x", digest[i]));
            join = hex.toString();
            brokerAttempt = attempt;
        } catch (NoSuchAlgorithmException impossible) { throw new AssertionError(impossible); }
    }

    boolean hasFirst() {
        return seen.contains("first_release") || seen.contains("presented") || seen.contains("playing_estimate");
    }

    void stage(String name) { stageAt(name, tile.window.clock.getAsLong()); }

    private void stageAt(String name, long now) {
        if (closed || !STAGES.contains(name)) return;
        if (attempt != null && !"admit".equals(name) && !"attach".equals(name) && !"arrive".equals(name)) {
            attempt.stageAt(name, now);
        }
        if (seen.add(name)) emit("stage", name, now, null);
    }

    /** Reject malformed input as a whole; never stringify untrusted values or keys. */
    void sample(Map<String, Object> metrics) {
        if (closed || metrics.isEmpty() || !METRICS.containsAll(metrics.keySet())) return;
        for (Object v : metrics.values()) {
            if (v == null) continue;
            if (!(v instanceof Number)) return;
            double n = ((Number) v).doubleValue();
            if (!Double.isFinite(n) || n != Math.rint(n) || Math.abs(n) > 9007199254740991L) return;
        }
        long now = tile.window.clock.getAsLong();
        // Fixed monotonic buckets tolerate normal Handler/bridge delivery jitter.
        if (lastSample >= 0 && now / 1000 == lastSample / 1000) return;
        lastSample = now;
        if (attempt != null) attempt.sample(metrics);
        emit("interval", null, now, metrics);
    }

    void close() {
        if (!closed) {
            emit("end", null, tile.window.clock.getAsLong(), null);
            if (attempt != null) attempt.complete(hasFirst() ? "ended" : "cancelled", null);
        }
        closed = true;
    }

    private void emit(String kind, String stage, long now, Map<String, Object> metrics) {
        if (tile.window.log == null) return;
        Map<String,Object> row = Json.fields("schema", "cam_perf_v1", "kind", kind, "process", PROCESS,
                "window", tile.window.ordinal, "page", tile.page, "slot", tile.slot, "source", tile.source,
                "attempt", serial, "mode", tile.mode, "transport", tile.transport, "ms", now - tile.window.admit);
        if (join != null) { row.put("join", join); row.put("broker_attempt", brokerAttempt); }
        if (stage != null) row.put("stage", stage);
        if ("create".equals(stage) && retryWait >= 0) row.put("retry_wait_ms", retryWait);
        if (metrics != null) row.put("metrics", metrics);
        if ("end".equals(kind)) {
            row.put("duration_ms", now - start);
            row.put("stages", seen.size());
            String boundary = "create";
            for (String name : new String[]{"offer","dispatch","answer","connected","packet","received",
                    "decoded","playing_estimate","first_release","presented"})
                if (seen.contains(name)) boundary = name;
            row.put("furthest", boundary);
            row.put("outcome", seen.contains("timeout") ? "timeout" : seen.contains("failure") ? "failure" :
                    seen.contains("stall_end") ? "stall" : "release");
        }
        String line = Json.stringify(row);
        if (line.length() <= 1024) tile.window.log.accept(line);
    }
}
