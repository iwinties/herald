package co.tbrkr.herald;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/**
 * Manages the TV's single WebSocket line and box creation calls to the Herald Anywhere relay.
 * Dormant when disabled (starts zero threads and opens zero sockets). Never logs credentials,
 * identifiers, passes, tickets, or sealed payloads.
 *
 * Pure Java with no Android dependencies.
 */
final class AwayLink implements AwayInbox.Sender {
    static final int DEFAULT_PING_SECONDS = 60;
    static final String DEFAULT_SERVER = "https://anywhere.tbrkr.co";
    static final long DEFAULT_LINK_TIMEOUT_MS = 10_000L;
    private static final int CONNECT_MS = 10_000, READ_MS = 15_000, MAX_HTTP_BODY = 64 * 1024;
    private static final long MAX_BACKOFF_MS = 300_000L;
    private static final long HOUR_MS = 3_600_000L;
    private static final long DAY_MS = 24L * HOUR_MS;
    private static final long HEALTHY_LINE_NANOS = 60_000_000_000L;
    private static final int MAX_WAITING_LINKS = 2;

    private final AwayInbox inbox;
    private final Supplier<Map<String, Object>> awaySettings;
    private final SSLSocketFactory injectedTlsFactory;
    private volatile SSLSocketFactory resolvedTlsFactory;
    private final LongSupplier clock;
    private final Consumer<String> log;
    private final int pingSeconds;
    private final long linkTimeoutMs;
    private final long writeTimeoutMs;
    private final SecureRandom random = new SecureRandom();

    // Leaf lock guarding thread lifecycle and wakeEpoch (never calls inbox/board/Settings/Auth/socket I/O).
    private final Object stateLock = new Object();
    private Thread thread;
    private long wakeEpoch;
    private long serverChangeEpoch;
    private long passChangeEpoch;
    private volatile boolean linkActive;
    private volatile boolean closed;
    private volatile AwaySocket activeSocket;
    private volatile AwaySocket deliberatelyClosedSocket;
    private volatile String connectedServer;
    private volatile long lastRetrySleepMs = -1L;

    // Serializes POST /v1/companion/away/link (lock order: linkGate -> saveLock -> board).
    private final Object linkGate = new Object();
    private final Set<String> waitingOwners = new HashSet<>();
    private boolean linkOpInFlight;
    private String waitingLinkId;
    private boolean linkedReceived;
    private boolean linkDisconnected;

    AwayLink(AwayInbox inbox, Supplier<Map<String, Object>> awaySettings, LongSupplier clock, Consumer<String> log) {
        this(inbox, awaySettings, null, clock, log, DEFAULT_PING_SECONDS, DEFAULT_LINK_TIMEOUT_MS, AwaySocket.DEFAULT_WRITE_TIMEOUT_MS);
    }

    AwayLink(AwayInbox inbox, Supplier<Map<String, Object>> awaySettings, SSLSocketFactory tlsFactory,
             LongSupplier clock, Consumer<String> log, int pingSeconds, long linkTimeoutMs) {
        this(inbox, awaySettings, tlsFactory, clock, log, pingSeconds, linkTimeoutMs, AwaySocket.DEFAULT_WRITE_TIMEOUT_MS);
    }

    AwayLink(AwayInbox inbox, Supplier<Map<String, Object>> awaySettings, SSLSocketFactory tlsFactory,
             LongSupplier clock, Consumer<String> log, int pingSeconds, long linkTimeoutMs, long writeTimeoutMs) {
        this.inbox = inbox;
        this.awaySettings = awaySettings;
        this.injectedTlsFactory = tlsFactory;
        this.clock = clock;
        this.log = log == null ? msg -> {} : log;
        this.pingSeconds = Math.max(1, pingSeconds);
        this.linkTimeoutMs = Math.max(200L, linkTimeoutMs);
        this.writeTimeoutMs = Math.max(200L, writeTimeoutMs);
        inbox.setSettingsHandler(this::handleSettingsChangedOnWorker);
    }

    /** Test-only check: verifies no SSLSocketFactory/trust store was resolved while dormant. */
    boolean hasTlsFactoryLoadedForTest() {
        return injectedTlsFactory != null || resolvedTlsFactory != null;
    }

    /** Test-only: elapsed milliseconds of the active socket's in-progress write, or 0 if idle. */
    long activeWriteAgeMsForTest() {
        AwaySocket s = activeSocket;
        return s == null ? 0L : s.writeAgeMs();
    }

    /** Test-only: delay (ms) of the most recent retry sleep entered, or -1 if none yet. */
    long lastRetrySleepMsForTest() {
        return lastRetrySleepMs;
    }

    private SSLSocketFactory tlsFactory() {
        if (injectedTlsFactory != null) return injectedTlsFactory;
        SSLSocketFactory cached = resolvedTlsFactory;
        if (cached == null) {
            cached = (SSLSocketFactory) SSLSocketFactory.getDefault();
            resolvedTlsFactory = cached;
        }
        return cached;
    }

    static long capRetryMs(long seconds) {
        if (seconds <= 0) return 0L;
        return Math.min(86_400L, seconds) * 1000L;
    }

    static String serverFrom(Map<String, Object> cfg) {
        Object raw = cfg == null ? null : cfg.get("server");
        if (raw instanceof String && !((String) raw).isEmpty()) {
            try { return canonicalServer((String) raw); }
            catch (Settings.Invalid ignored) { /* fall back to default */ }
        }
        return DEFAULT_SERVER;
    }

    /** Validates and normalizes `away.server`: https origin, or http strictly for private/loopback IP literals. */
    static String canonicalServer(String value) {
        try {
            URI u = URI.create(value);
            String host = u.getHost();
            if (host == null || u.getRawUserInfo() != null || u.getRawQuery() != null || u.getRawFragment() != null
                    || u.getPort() > 65535 || u.getRawAuthority().endsWith(":")
                    || (u.getRawPath() != null && !u.getRawPath().isEmpty())) {
                throw new Settings.Invalid("away.server");
            }
            String scheme = u.getScheme().toLowerCase(Locale.ROOT);
            host = host.toLowerCase(Locale.ROOT);
            if (!"https".equals(scheme) && !("http".equals(scheme) && AwaySocket.isLocalLiteral(host))) {
                throw new Settings.Invalid("away.server");
            }
            return scheme + "://" + host + (u.getPort() < 0 ? "" : ":" + u.getPort());
        } catch (IllegalArgumentException | NullPointerException bad) {
            throw new Settings.Invalid("away.server");
        }
    }

    static long backoffMs(int attempt, int status, double jitter) {
        long base = Ntfy.backoff(Math.min(attempt, 4), status == 401 || status == 403 ? 500 : status, jitter);
        if (attempt > 4) {
            long extended = Math.min(MAX_BACKOFF_MS, 5_000L << Math.min(6, attempt));
            base = (long) (extended * (1.0 + jitter * 0.2));
        }
        return Math.min(MAX_BACKOFF_MS, Math.max(1_000L, base));
    }

    /** Starts the link thread only when Anywhere is enabled or has a pending `off` frame. */
    void start() {
        AwayInbox.BoxSnapshot snap = inbox.boxSnapshot();
        if (snap.enabled || snap.pendingOff) ensureThread();
    }

    boolean running() {
        return linkActive && !closed;
    }

    /**
     * A1: lock-free notification called from Settings.put's persistSettings callback.
     * Takes zero locks and does zero work on the caller's thread; returns immediately when dormant.
     */
    void onSettingsChanged() {
        if (!linkActive && !inbox.hasActiveOrStoredStateFast()) return;
        inbox.notifySettingsChanged();
    }

    /** Runs on the inbox worker thread (never under Settings monitor). */
    void handleSettingsChangedOnWorker() {
        String desired = currentServer();
        if (!inbox.onServerChangedIfDifferent(desired)) return;
        synchronized (stateLock) {
            serverChangeEpoch++;
            wakeEpoch++;
            stateLock.notifyAll();
        }
        AwayInbox.BoxSnapshot snap = inbox.boxSnapshot();
        String cur = connectedServer;
        String needed = (snap.pendingOff && snap.boxServer != null) ? snap.boxServer : desired;
        if (cur != null && !cur.equals(needed)) {
            AwaySocket s = activeSocket;
            if (s != null) s.closeImmediate();
        }
        wakeLink();
    }

    @Override public void askAgain() {
        AwaySocket s = activeSocket;
        if (s != null) s.closeImmediate();
    }

    @Override public void onPassAccepted() {
        synchronized (stateLock) {
            passChangeEpoch++;
            wakeEpoch++;
            stateLock.notifyAll();
        }
    }

    @Override public void wakeLink() {
        if (closed) return;
        AwayInbox.BoxSnapshot snap = inbox.boxSnapshot();
        boolean shouldRun = snap.enabled || snap.pendingOff;
        boolean shouldClose = !shouldRun
                || (!snap.pendingOff && snap.planEnded && !inbox.hasPendingWork()
                    && !inbox.dailyCheckDue(clock.getAsLong()));
        synchronized (stateLock) {
            wakeEpoch++;
            if (shouldRun) ensureThreadLocked();
            stateLock.notifyAll();
        }
        synchronized (linkGate) { linkGate.notifyAll(); }
        AwaySocket s = activeSocket;
        long stallMs = Math.min(250L, writeTimeoutMs);
        if (s != null && (shouldClose || (snap.pendingOff && s.writeAgeMs() >= stallMs))) {
            // D5: break a stalled socket immediately when turning off while a writer is blocked.
            if (shouldClose) deliberatelyClosedSocket = s;
            s.closeImmediate();
        }
    }

    @Override public boolean send(String frameJson) {
        AwaySocket s = activeSocket;
        if (s == null) return false;
        try {
            if ("{\"t\":\"off\"}".equals(frameJson)) {
                // D5: if peer stops reading after accepting `off`, hard-close after writeTimeoutMs.
                s.expectReplyWithin(writeTimeoutMs);
            }
            s.send(frameJson);
            return true;
        } catch (IOException | RuntimeException failed) {
            s.closeImmediate();
            return false;
        }
    }

    /** B8/B9: closes the TCP socket immediately without sending a CLOSE frame (safe on main thread / onDestroy). */
    void close() {
        closed = true;
        AwaySocket s = activeSocket;
        if (s != null) s.closeImmediate();
        Thread t;
        synchronized (stateLock) {
            wakeEpoch++;
            t = thread;
            stateLock.notifyAll();
        }
        synchronized (linkGate) { linkGate.notifyAll(); }
        if (t != null) {
            t.interrupt();
            try { t.join(2000); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        }
    }

    /**
     * Handles POST /v1/companion/away/link.
     * - Bounds concurrency to at most 1 waiting call per phone and 2 across all phones (immediate 503 above that).
     * - Serializes link creation & replacements so no link overtakes a pending unlink (B11).
     * - Persists held-back unlink + link control on disk and sends via inbox worker thread (B10/B11).
     */
    Map<String, Object> requestLink(String ownerId) {
        long deadlineMs = System.currentTimeMillis() + linkTimeoutMs;
        synchronized (linkGate) {
            if (closed || waitingOwners.contains(ownerId) || waitingOwners.size() >= MAX_WAITING_LINKS) {
                throw new Api.Failure(503, "no_connection");
            }
            waitingOwners.add(ownerId);
        }
        boolean acquiredOp = false;
        try {
            synchronized (linkGate) {
                while (linkOpInFlight || inbox.isReplacementUnlinkPending()) {
                    if (!"on".equals(inbox.state())) throw new Api.Failure(409, "off");
                    long left = deadlineMs - System.currentTimeMillis();
                    if (left <= 0 || closed) throw new Api.Failure(503, "no_connection");
                    try { linkGate.wait(Math.min(left, 200)); }
                    catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new Api.Failure(503, "no_connection");
                    }
                }
                linkOpInFlight = true;
                acquiredOp = true;
            }
            AwayInbox.PreparedLink prep = inbox.prepareAndQueueLink(ownerId);
            synchronized (linkGate) {
                waitingLinkId = prep.linkId;
                linkedReceived = false;
                linkDisconnected = false;
            }
            inbox.flushControls();
            boolean ok;
            synchronized (linkGate) {
                while (!linkedReceived && !linkDisconnected && !closed) {
                    if (!"on".equals(inbox.state())) break;
                    long left = deadlineMs - System.currentTimeMillis();
                    if (left <= 0) break;
                    try { linkGate.wait(Math.min(left, 200)); }
                    catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
                ok = linkedReceived;
            }
            if (!ok) {
                inbox.abortNewLink(prep.linkId, prep.box);
                throw new Api.Failure(503, "no_connection");
            }
            try {
                inbox.commitNewLink(ownerId, prep);
            } catch (RuntimeException failed) {
                // D4: if saving the new link fails, immediately take it back on the server in this run.
                inbox.abortNewLink(prep.linkId);
                throw failed;
            }
            return Json.fields(
                    "ok", true,
                    "relay", currentServer(),
                    "box", prep.box,
                    "link", prep.linkId,
                    "secret", prep.secret,
                    "key", prep.keyB64);
        } finally {
            synchronized (linkGate) {
                if (acquiredOp) {
                    linkOpInFlight = false;
                    waitingLinkId = null;
                }
                waitingOwners.remove(ownerId);
                linkGate.notifyAll();
            }
        }
    }

    private void notifyLinked(String linkId) {
        synchronized (linkGate) {
            if (linkId != null && linkId.equals(waitingLinkId)) {
                linkedReceived = true;
                linkGate.notifyAll();
            }
        }
    }

    private void notifyUnlinked() {
        synchronized (linkGate) {
            linkGate.notifyAll();
        }
    }

    private void notifyLinkDisconnected() {
        synchronized (linkGate) {
            if (waitingLinkId != null) {
                linkDisconnected = true;
                linkGate.notifyAll();
            }
        }
    }

    private void ensureThread() {
        synchronized (stateLock) { ensureThreadLocked(); }
    }

    private void ensureThreadLocked() {
        if (closed || thread != null) return;
        Thread t = new Thread(this::runLoop, "herald-away-link");
        t.setDaemon(true);
        thread = t;
        linkActive = true;
        t.start();
    }

    private String currentServer() {
        return serverFrom(awaySettings.get());
    }

    private void runLoop() {
        int attempt = 0;
        int consecutive404 = 0;
        try {
            while (!closed) {
                long epoch;
                long srvEpoch;
                long passEpoch;
                synchronized (stateLock) {
                    epoch = wakeEpoch;
                    srvEpoch = serverChangeEpoch;
                    passEpoch = passChangeEpoch;
                }
                AwayInbox.BoxSnapshot snap = null;
                try {
                    snap = inbox.boxSnapshot();
                    if (!snap.enabled && !snap.pendingOff) {
                        // B13: check wakeEpoch under stateLock before returning so no wake-up is lost.
                        synchronized (stateLock) {
                            if (wakeEpoch != epoch) continue;
                            if (thread == Thread.currentThread()) {
                                thread = null;
                                linkActive = false;
                            }
                        }
                        return;
                    }
                    if (snap.pendingOff && snap.box == null && (!snap.createStarted || snap.offPassExpired)) {
                        inbox.onOffDone();
                        continue;
                    }
                    if (!snap.pendingOff) {
                        if (snap.box == null && snap.storedPassExpired) {
                            inbox.markPassExpiredBeforeCreate();
                            sleepUntilWake(DAY_MS, epoch);
                            continue;
                        }
                        if (snap.planEnded && !inbox.hasPendingWork()) {
                            long now = clock.getAsLong();
                            if (snap.box == null) {
                                sleepUntilWake(DAY_MS, epoch);
                                continue;
                            }
                            if (!inbox.dailyCheckDue(now)) {
                                long waitMs = (snap.nextDailyCheckSec > now && snap.nextDailyCheckSec - now <= AwaySeal.DAY)
                                        ? Math.max(1000L, (snap.nextDailyCheckSec - now) * 1000L)
                                        : DAY_MS;
                                sleepUntilWake(waitMs, epoch);
                                continue;
                            }
                        }
                    }
                    String server = (snap.pendingOff && snap.boxServer != null) ? snap.boxServer : currentServer();
                    String createPass = (snap.pendingOff && snap.offPass != null) ? snap.offPass : snap.pass;
                    String createTicket = (snap.pendingOff && snap.offTicket != null) ? snap.offTicket : snap.ticket;
                    if (snap.box == null) {
                        if (!snap.pendingOff && snap.storedPassExpired) {
                            inbox.markPassExpiredBeforeCreate();
                            sleepUntilWake(DAY_MS, epoch);
                            continue;
                        }
                        if (createPass == null || createTicket == null || snap.boxId == null || snap.boxKey == null) {
                            if (snap.pendingOff) {
                                inbox.onOffDone();
                                continue;
                            }
                            inbox.setUnavailable("no_connection");
                            sleepUntilWake(HOUR_MS, epoch);
                            continue;
                        }
                        if (!inbox.markCreateStarted(server)) {
                            AwayInbox.BoxSnapshot afterMark = inbox.boxSnapshot();
                            if (!afterMark.enabled && !afterMark.pendingOff) continue;
                            sleepForRetry(backoffMs(attempt++, 0, random.nextDouble()), srvEpoch);
                            continue;
                        }
                        HttpResult res;
                        try {
                            res = postBoxCreate(server, snap, createPass, createTicket);
                        } catch (IOException io) {
                            log.accept("away: create io " + io.getClass().getSimpleName());
                            if (!snap.pendingOff) inbox.setUnavailable("no_connection");
                            sleepForRetry(backoffMs(attempt++, 0, random.nextDouble()), srvEpoch);
                            continue;
                        }
                        if (res.status == 200 && res.doc != null && res.doc.get("box") instanceof String) {
                            String returnedBox = (String) res.doc.get("box");
                            if (!AwaySeal.validBox(snap.boxId, returnedBox)) {
                                // B2: refuse malformed box id before storing it on disk.
                                log.accept("away: create invalid box");
                                if (!snap.pendingOff) inbox.setUnavailable("no_connection");
                                sleepForRetry(backoffMs(attempt++, 0, random.nextDouble()), srvEpoch);
                                continue;
                            }
                            Long through = res.doc.get("paid_through") instanceof Number
                                    ? ((Number) res.doc.get("paid_through")).longValue() : null;
                            inbox.setBox(returnedBox, through);
                            continue;
                        }
                        log.accept("away: create http " + res.status);
                        if (res.status == 401) {
                            if (!snap.pendingOff) inbox.setUnavailable("no_connection");
                            sleepForRetry(HOUR_MS, srvEpoch, passEpoch);
                        } else if (res.status == 429) {
                            if (!snap.pendingOff) inbox.setUnavailable("too_many_tvs".equals(res.error) ? "too_many_tvs" : "no_connection");
                            sleepForRetry(res.retryAfter > 0 ? capRetryMs(res.retryAfter)
                                    : backoffMs(attempt++, 429, random.nextDouble()), srvEpoch);
                        } else if (res.status == 503) {
                            if (!snap.pendingOff) inbox.setUnavailable("service_off".equals(res.error) ? "service_off" : "no_connection");
                            sleepForRetry(res.retryAfter > 0 ? capRetryMs(res.retryAfter)
                                    : backoffMs(attempt++, 503, random.nextDouble()), srvEpoch);
                        } else {
                            if (!snap.pendingOff) inbox.setUnavailable("no_connection");
                            sleepForRetry(backoffMs(attempt++, res.status, random.nextDouble()), srvEpoch);
                        }
                        continue;
                    }

                    // Open WebSocket line.
                    String wsUrl = (server.startsWith("https://") ? "wss://" + server.substring(8)
                            : "ws://" + server.substring(7)) + "/v1/socket";
                    String authHeader = "Herald " + snap.box + " " + snap.boxKey;
                    AwaySocket sock;
                    try {
                        sock = wsUrl.startsWith("wss://")
                                ? AwaySocket.open(wsUrl, authHeader, pingSeconds, writeTimeoutMs, tlsFactory())
                                : AwaySocket.openPlain(wsUrl, authHeader, pingSeconds, writeTimeoutMs);
                    } catch (AwaySocket.Refused refused) {
                        log.accept("away: socket refused http " + refused.status);
                        if (refused.status == 401) {
                            if (!snap.pendingOff) inbox.setUnavailable("no_connection");
                            sleepForRetry(HOUR_MS, srvEpoch, passEpoch);
                        } else if (refused.status == 404) {
                            if (snap.pendingOff) {
                                inbox.onOffDone();
                                consecutive404 = 0;
                            } else {
                                inbox.clearBoxForRecreate();
                                consecutive404++;
                                if (consecutive404 >= 2) {
                                    inbox.setUnavailable("no_connection");
                                    sleepForRetry(backoffMs(attempt++, 404, random.nextDouble()), srvEpoch);
                                }
                            }
                        } else if (refused.status == 429 || refused.status == 503) {
                            if (!snap.pendingOff) inbox.setUnavailable(refused.status == 503 ? "service_off" : "no_connection");
                            sleepForRetry(refused.retryAfter > 0 ? capRetryMs(refused.retryAfter)
                                    : backoffMs(attempt++, refused.status, random.nextDouble()), srvEpoch);
                        } else {
                            if (!snap.pendingOff) inbox.setUnavailable("no_connection");
                            sleepForRetry(backoffMs(attempt++, refused.status, random.nextDouble()), srvEpoch);
                        }
                        continue;
                    } catch (IOException io) {
                        log.accept("away: socket io " + io.getClass().getSimpleName());
                        if (!snap.pendingOff) inbox.setUnavailable("no_connection");
                        sleepForRetry(backoffMs(attempt++, 0, random.nextDouble()), srvEpoch);
                        continue;
                    }

                    long retryAfterMs = -1;
                    boolean retryFrame = false;
                    boolean cleanDone = false;
                    boolean healthy = false;
                    long connectedAtNanos = System.nanoTime();
                    try {
                        connectedServer = server;
                        activeSocket = sock;
                        log.accept("away: connected");
                        inbox.onConnected();
                        String text;
                        while (!closed && (text = sock.read()) != null) {
                            Map<String, Object> frame;
                            try { frame = Json.parse(text); }
                            catch (IllegalArgumentException badJson) { continue; }
                            Object typeObj = frame.get("t");
                            if (!(typeObj instanceof String)) continue;
                            String type = (String) typeObj;
                            try {
                                switch (type) {
                                    case "msg":
                                        inbox.onMsg(str(frame, "link"), str(frame, "id"), str(frame, "sealed"));
                                        break;
                                    case "left":
                                        inbox.onLeft(str(frame, "link"));
                                        break;
                                    case "plan":
                                        healthy = true;
                                        attempt = 0;
                                        consecutive404 = 0;
                                        inbox.onServerPlan(str(frame, "sub"), num(frame, "iat"), num(frame, "through"), num(frame, "paid"));
                                        break;
                                    case "ended":
                                        healthy = true;
                                        attempt = 0;
                                        consecutive404 = 0;
                                        inbox.onServerEnded(str(frame, "sub"), num(frame, "iat"));
                                        if (inbox.boxSnapshot().planEnded && !inbox.hasPendingWork()) {
                                            cleanDone = true;
                                        }
                                        break;
                                    case "retry":
                                        // D2: missing, non-numeric, non-whole, or <= 0 `after` falls back to normal backoff (never 0).
                                        retryFrame = true;
                                        long secs = positiveWhole(frame.get("after"));
                                        if (secs > 0) retryAfterMs = capRetryMs(secs);
                                        if (!snap.pendingOff) inbox.setUnavailable("no_connection");
                                        break;
                                    case "linked":
                                        String linkedId = str(frame, "link");
                                        inbox.onLinked(linkedId);
                                        notifyLinked(linkedId);
                                        break;
                                    case "unlinked":
                                        inbox.onUnlinked(str(frame, "link"));
                                        notifyUnlinked();
                                        if (inbox.boxSnapshot().planEnded && !inbox.hasPendingWork()) {
                                            cleanDone = true;
                                        }
                                        break;
                                    case "off_done":
                                        healthy = true;
                                        attempt = 0;
                                        consecutive404 = 0;
                                        inbox.onOffDone();
                                        cleanDone = true;
                                        break;
                                    case "got":
                                        inbox.onGot(str(frame, "link"), num(frame, "seq"));
                                        if (inbox.boxSnapshot().planEnded && !inbox.hasPendingWork()) {
                                            cleanDone = true;
                                        }
                                        break;
                                    default:
                                        break;
                                }
                            } catch (RuntimeException frameErr) {
                                log.accept("away: frame error " + frameErr.getClass().getSimpleName());
                            }
                            if (retryFrame || cleanDone) break;
                        }
                        if (!cleanDone && !retryFrame && sock.closeCode() != 0) {
                            log.accept("away: closed code " + sock.closeCode());
                        }
                    } catch (IOException io) {
                        if (deliberatelyClosedSocket == sock) {
                            cleanDone = true;
                        } else if (!closed) {
                            log.accept("away: line error " + io.getClass().getSimpleName());
                        }
                    } finally {
                        activeSocket = null;
                        if (deliberatelyClosedSocket == sock) deliberatelyClosedSocket = null;
                        connectedServer = null;
                        inbox.onDisconnected();
                        notifyLinkDisconnected();
                        sock.close();
                        if (!healthy && System.nanoTime() - connectedAtNanos >= HEALTHY_LINE_NANOS) {
                            attempt = 0;
                            consecutive404 = 0;
                        }
                    }

                    if (closed) return;
                    if (retryAfterMs > 0) {
                        sleepForRetry(retryAfterMs, srvEpoch);
                    } else if (retryFrame || !cleanDone) {
                        AwayInbox.BoxSnapshot after = inbox.boxSnapshot();
                        if ((after.enabled && (!after.planEnded || inbox.dailyCheckDue(clock.getAsLong()))) || after.pendingOff) {
                            sleepForRetry(backoffMs(attempt++, 0, random.nextDouble()), srvEpoch);
                        }
                    }
                } catch (RuntimeException unexpected) {
                    // B2: never let an uncaught RuntimeException kill the link thread or Herald.
                    log.accept("away: loop error " + unexpected.getClass().getSimpleName());
                    if (snap == null || !snap.pendingOff) inbox.setUnavailable("no_connection");
                    sleepForRetry(backoffMs(attempt++, 0, random.nextDouble()), srvEpoch);
                }
            }
        } finally {
            synchronized (stateLock) {
                if (thread == Thread.currentThread()) {
                    thread = null;
                    linkActive = false;
                }
            }
        }
    }

    long wakeEpochForTest() {
        synchronized (stateLock) { return wakeEpoch; }
    }

    /** B13: sleeps up to ms unless wakeEpoch already moved since expectedEpoch. */
    void sleepUntilWake(long ms, long expectedEpoch) {
        if (ms <= 0 || closed) return;
        synchronized (stateLock) {
            if (closed || wakeEpoch != expectedEpoch) return;
            try { stateLock.wait(ms); }
            catch (InterruptedException ignored) { }
        }
    }

    /**
     * B7 / K7: sleeps until the retry/backoff deadline, ignoring spurious wake-ups.
     * Breaks early on close(), an away.server change, turning fully off, or (for 401 waits only)
     * accepting a newer pass.
     */
    private void sleepForRetry(long delayMs, long expectedServerEpoch) {
        sleepForRetry(delayMs, expectedServerEpoch, -1L);
    }

    private void sleepForRetry(long delayMs, long expectedServerEpoch, long expectedPassEpoch) {
        if (delayMs <= 0 || closed) return;
        long capped = Math.min(DAY_MS, delayMs);
        lastRetrySleepMs = capped;
        long deadlineNanos = System.nanoTime() + capped * 1_000_000L;
        while (!closed) {
            long remNanos = deadlineNanos - System.nanoTime();
            if (remNanos <= 0) return;
            long waitMs = Math.max(1L, (remNanos + 999_999L) / 1_000_000L);
            synchronized (stateLock) {
                if (closed || serverChangeEpoch != expectedServerEpoch
                        || (expectedPassEpoch >= 0L && passChangeEpoch != expectedPassEpoch)) return;
                try { stateLock.wait(Math.min(waitMs, 60_000L)); }
                catch (InterruptedException ignored) { }
                if (closed || serverChangeEpoch != expectedServerEpoch
                        || (expectedPassEpoch >= 0L && passChangeEpoch != expectedPassEpoch)) return;
            }
            AwayInbox.BoxSnapshot snap = inbox.boxSnapshot();
            if ((!snap.enabled && !snap.pendingOff) || (snap.pendingOff && snap.box == null && snap.offPassExpired)) return;
        }
    }

    // ---- Minimal HTTP/1.1 client for POST /v1/box/create (TLS with HTTPS hostname verification, or local-only plain)

    private static final class HttpResult {
        final int status;
        final int retryAfter;
        final Map<String, Object> doc;
        final String error;

        HttpResult(int status, int retryAfter, Map<String, Object> doc) {
            this.status = status;
            this.retryAfter = retryAfter;
            this.doc = doc;
            this.error = doc != null && doc.get("error") instanceof String ? (String) doc.get("error") : null;
        }
    }

    private HttpResult postBoxCreate(String server, AwayInbox.BoxSnapshot snap,
                                     String createPass, String createTicket) throws IOException {
        URI u = URI.create(server);
        boolean tls = "https".equalsIgnoreCase(u.getScheme());
        String rawHost = u.getHost();
        if (!tls && !AwaySocket.isLocalLiteral(rawHost)) throw new IOException("plain refused");
        String host = rawHost.startsWith("[") && rawHost.endsWith("]") ? rawHost.substring(1, rawHost.length() - 1) : rawHost;
        int defaultPort = tls ? 443 : 80;
        int port = u.getPort() < 0 ? defaultPort : u.getPort();
        String hostHeader = rawHost + (port == defaultPort ? "" : ":" + port);

        Map<String, Object> body = Json.fields(
                "box_id", snap.boxId,
                "box_key_hash", AwaySeal.hashOf(snap.boxKey),
                "pass", createPass,
                "ticket", createTicket,
                "links", snap.links);
        byte[] payload = Json.stringify(body).getBytes(StandardCharsets.UTF_8);

        Socket raw = connectTcp(host, port);
        Socket sock = raw;
        try {
            if (tls) {
                SSLSocket ssl = (SSLSocket) tlsFactory().createSocket(raw, host, port, true);
                SSLParameters params = ssl.getSSLParameters();
                params.setEndpointIdentificationAlgorithm("HTTPS");
                ssl.setSSLParameters(params);
                ssl.setSoTimeout(READ_MS);
                ssl.startHandshake();
                sock = ssl;
            } else {
                raw.setSoTimeout(READ_MS);
            }
            OutputStream out = sock.getOutputStream();
            String head = "POST /v1/box/create HTTP/1.1\r\nHost: " + hostHeader
                    + "\r\nContent-Type: application/json\r\nContent-Length: " + payload.length
                    + "\r\nConnection: close\r\nUser-Agent: Herald\r\n\r\n";
            out.write(head.getBytes(StandardCharsets.US_ASCII));
            out.write(payload);
            out.flush();

            BufferedInputStream in = new BufferedInputStream(sock.getInputStream());
            String statusLine = readAsciiLine(in);
            String[] parts = statusLine.split(" ", 3);
            if (parts.length < 2 || !parts[0].startsWith("HTTP/1.") || !parts[1].matches("[1-5][0-9]{2}")) {
                throw new IOException("not http");
            }
            int status = Integer.parseInt(parts[1]);
            Map<String, String> headers = new HashMap<>();
            for (String line; !(line = readAsciiLine(in)).isEmpty(); ) {
                int colon = line.indexOf(':');
                if (colon > 0) {
                    headers.merge(line.substring(0, colon).trim().toLowerCase(Locale.ROOT),
                            line.substring(colon + 1).trim(), (a, b) -> a + "," + b);
                }
            }
            byte[] respBytes = readHttpBody(in, headers);
            Map<String, Object> doc = null;
            if (respBytes.length > 0) {
                try { doc = Json.parse(new String(respBytes, StandardCharsets.UTF_8)); }
                catch (IllegalArgumentException ignored) { }
            }
            return new HttpResult(status, AwaySocket.parseRetryAfter(headers.get("retry-after")), doc);
        } finally {
            try { sock.close(); } catch (IOException ignored) { }
            if (sock != raw) try { raw.close(); } catch (IOException ignored) { }
        }
    }

    private static Socket connectTcp(String host, int port) throws IOException {
        IOException last = null;
        for (InetAddress addr : InetAddress.getAllByName(host)) {
            Socket s = new Socket();
            try {
                s.connect(new InetSocketAddress(addr, port), CONNECT_MS);
                return s;
            } catch (IOException e) {
                last = e;
                try { s.close(); } catch (IOException ignored) { }
            }
        }
        throw last != null ? last : new IOException("no address");
    }

    private static String readAsciiLine(InputStream in) throws IOException {
        StringBuilder sb = new StringBuilder();
        for (int b; (b = in.read()) != '\n'; ) {
            if (b < 0) throw new IOException("eof");
            if (sb.length() >= 16384) throw new IOException("header too long");
            sb.append((char) b);
        }
        int len = sb.length();
        return len > 0 && sb.charAt(len - 1) == '\r' ? sb.substring(0, len - 1) : sb.toString();
    }

    private static byte[] readHttpBody(InputStream in, Map<String, String> headers) throws IOException {
        String te = headers.getOrDefault("transfer-encoding", "").toLowerCase(Locale.ROOT);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        if (te.contains("chunked")) {
            while (true) {
                String sizeLine = readAsciiLine(in).trim();
                int semi = sizeLine.indexOf(';');
                if (semi >= 0) sizeLine = sizeLine.substring(0, semi).trim();
                int size;
                try { size = Integer.parseInt(sizeLine, 16); }
                catch (NumberFormatException bad) { throw new IOException("bad chunk size", bad); }
                if (size == 0) break;
                if (size < 0 || out.size() + size > MAX_HTTP_BODY) throw new IOException("body too large");
                byte[] buf = new byte[size];
                int off = 0;
                while (off < size) {
                    int r = in.read(buf, off, size - off);
                    if (r < 0) throw new IOException("eof");
                    off += r;
                }
                out.write(buf);
                readAsciiLine(in);
            }
            return out.toByteArray();
        }
        String cl = headers.get("content-length");
        if (cl != null && cl.trim().matches("[0-9]{1,9}")) {
            int want = Integer.parseInt(cl.trim());
            if (want > MAX_HTTP_BODY) throw new IOException("body too large");
            byte[] buf = new byte[want];
            int off = 0;
            while (off < want) {
                int r = in.read(buf, off, want - off);
                if (r < 0) break;
                off += r;
            }
            return off == want ? buf : java.util.Arrays.copyOf(buf, off);
        }
        byte[] buf = new byte[4096];
        for (int r; (r = in.read(buf)) >= 0; ) {
            if (out.size() + r > MAX_HTTP_BODY) throw new IOException("body too large");
            out.write(buf, 0, r);
        }
        return out.toByteArray();
    }

    private static String str(Map<String, Object> m, String key) {
        Object v = m.get(key);
        return v instanceof String ? (String) v : null;
    }

    private static long num(Map<String, Object> m, String key) {
        Object v = m.get(key);
        return v instanceof Number ? ((Number) v).longValue() : -1L;
    }

    /** D2: parses a strictly positive whole number of seconds (returns 0 for missing, non-numeric, fractional, or <= 0). */
    private static long positiveWhole(Object raw) {
        if (!(raw instanceof Number)) return 0L;
        if (raw instanceof Long || raw instanceof Integer || raw instanceof Short || raw instanceof Byte) {
            long v = ((Number) raw).longValue();
            return v > 0 ? v : 0L;
        }
        double d = ((Number) raw).doubleValue();
        if (!Double.isFinite(d) || d <= 0.0 || Math.floor(d) != d) return 0L;
        return d >= 86_400.0 ? 86_400L : (long) d;
    }
}
